package cn.tianlong.tlobject.aiagent.skill.builtin;

import cn.tianlong.tlobject.aiagent.TLBaseSkill;
import cn.tianlong.tlobject.aiagent.TLUserWorkspace;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 文件操作Skill。允许LLM读写本地文件系统上的文件。
 * 函数名: file_operation
 *
 * 创建日期：2026/7/4
 * 作者:tianlong
 */
public class TLFileOperationSkill extends TLBaseSkill {
    /** 工具策略声明（守卫集中化；配置 pathArgs/networkArgs/risk/domain 可覆盖） */
    @Override
    protected cn.tianlong.tlobject.aiagent.policy.ToolPolicySpec declaredToolPolicy() {
        return cn.tianlong.tlobject.aiagent.policy.ToolPolicySpec.of(
                cn.tianlong.tlobject.aiagent.policy.ToolPolicySpec.RISK_WRITE,
                java.util.List.of("path"), null);
    }


    /** 允许操作的根目录（安全限制；M-S1：未显式配置且 workspaceMode=false 时拒绝执行，不再默认进程 CWD "."） */
    private String allowedRootPath = "";
    /** workspaceMode=true：相对路径与 search/glob 根解析到 workspace/{userId}，绝对路径原样使用 */
    private boolean workspaceMode = false;
    /** 最大文件读取大小 */
    private int maxReadSize = 1024 * 1024; // 1MB
    /** 区间读（offset/limit）允许的最大文件大小——再大只能先 search 定位内容 */
    private int maxRangedReadSize = 16 * 1024 * 1024; // 16MB
    /** 区间读单行输出截断阈值（字符数） */
    private static final int MAX_LINE_CHARS = 4000;
    /** 区间读/glob 列表输出总长预算（字符数，默认 20000）——超出即截断并给续读提示。
     *  可用技能参数 maxRangeOutputChars 调大（需与 aiContext.toolResultCharLimit 同档放大才生效，
     *  否则写历史时仍会被 toolResultCharLimit 截断）。 */
    private int maxRangeOutputChars = 20000;
    /** search/glob 默认排除的目录（逗号分隔；可用 params 的 excludeDirs 覆盖） */
    private static final String DEFAULT_EXCLUDE_DIRS = ".git,node_modules,target,.idea,.vscode,data";
    /** 病态正则逐行消化后的提示（整次搜索只要发生过跳过就附一次） */
    private static final String REGEX_SKIP_NOTE = "…(部分行因正则复杂度过高跳过)";

    public TLFileOperationSkill() {
        super();
    }

    public TLFileOperationSkill(String name) {
        super(name);
    }

    public TLFileOperationSkill(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }

    @Override
    protected void setModuleParams() {
        super.setModuleParams();
        if (skillName == null || skillName.isEmpty())
            skillName = "file_operation";
        if (skillDescription == null || skillDescription.isEmpty())
            skillDescription = "Read, write and edit files on the local filesystem. Operations: read (pass offset/limit to read a RANGE of a large file, output has line numbers; the 'N| ' prefix is display-only - do not copy it into old_string), write, edit (exact old_string->new_string replace; add context if not unique; set replace_all; prefer edit over write for existing files - never rewrite a whole file for a small change), list, exists, delete, search (regex content search, optional glob filter, default skips .git/node_modules/target dirs), glob (find files by pattern like **/*.py). search/glob accept an optional path (directory) as the scan root; if path is given results are absolute paths (default root is the user workspace). Set backup=true on write/edit to keep a <file>.bak. After changing code, run it to verify.";

        if (params != null) {
            if (params.get("allowedRootPath") != null)
                allowedRootPath = params.get("allowedRootPath");
            if (params.get("workspaceMode") != null)
                workspaceMode = parseBoolParam(params.get("workspaceMode"));
            if (params.get("maxReadSize") != null) {
                try { maxReadSize = Integer.parseInt(params.get("maxReadSize")); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("maxRangedReadSize") != null) {
                try { maxRangedReadSize = Integer.parseInt(params.get("maxRangedReadSize")); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("maxRangeOutputChars") != null) {
                try {
                    int v = Integer.parseInt(params.get("maxRangeOutputChars").trim());
                    if (v > 0) maxRangeOutputChars = v;
                } catch (NumberFormatException ignored) {}
            }
        }

        if (parameterSchema == null || parameterSchema.isEmpty()) {
            parameterSchema = new LinkedHashMap<>();
            Map<String, Object> opProp = new LinkedHashMap<>();
            opProp.put("type", "string");
            opProp.put("description", "Operation to perform: read, write, edit, list, exists, delete, search, glob");
            opProp.put("enum", new String[]{"read", "write", "edit", "list", "exists", "delete", "search", "glob"});
            opProp.put("required", true);
            parameterSchema.put("operation", opProp);

            // workspaceMode 在 params 解析后已确定；末尾还会整体刷新一次描述
            parameterSchema.put("path", pathProp());

            Map<String, Object> contentProp = new LinkedHashMap<>();
            contentProp.put("type", "string");
            contentProp.put("description", "Content to write (required for write operation)");
            parameterSchema.put("content", contentProp);

            parameterSchema.put("offset", prop("number", "read: first line to return, 1-based. Use with limit to read part of a large file."));
            parameterSchema.put("limit", prop("number", "read: max lines to return (default 500 when offset is given)."));
            parameterSchema.put("old_string", prop("string", "edit: exact existing text to replace (copy from a read; do not include the 'N| ' line-number prefix; must be unique unless replace_all)."));
            parameterSchema.put("new_string", prop("string", "edit: replacement text (pass empty string to delete)."));
            parameterSchema.put("replace_all", prop("boolean", "edit: replace every occurrence (default false)."));
            parameterSchema.put("backup", prop("boolean", "write/edit: copy the original to <file>.bak before modifying."));
            parameterSchema.put("pattern", prop("string", "search: Java regex. glob: path pattern like **/*.py (also accepts *.py)."));
            parameterSchema.put("glob", prop("string", "search: only search files matching this glob (default *)."));
            parameterSchema.put("max_results", prop("number", "search/glob: result cap (defaults 50 / 200)."));
        }

        // path 描述随 workspaceMode 变化：parameterSchema 只在首建，而 setModuleParams 会被
        // setParam/reloadConfig 重入——每次重入刷新，否则运行期改配置后模型看到的路径语义
        // 与实际相反（与 TLWordJavaSkill 同一模式）。
        parameterSchema.put("path", pathProp());
    }

    /** path 参数描述：随 workspaceMode 变化（schema 只首建，setModuleParams 可重入，每次刷新） */
    private String pathDescription() {
        return workspaceMode
                ? "File or directory path (relative to the current user workspace); for search/glob: optional directory to scan (default = workspace root)"
                : "File or directory path (relative to allowed root); for search/glob: optional directory to scan (default = allowed root)";
    }

    /** path 参数属性（保留 required；描述按当前 workspaceMode 刷新） */
    private Map<String, Object> pathProp() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "string");
        m.put("description", pathDescription());
        m.put("required", true);
        return m;
    }

    /** schema 属性小工厂：parameterSchema 里除 operation/path/content 外的单层 {type, description} 属性 */
    private static Map<String, Object> prop(String type, String desc) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("description", desc);
        return m;
    }

    @Override
    @SuppressWarnings("unchecked")
    protected TLMsg execute(Object fromWho, TLMsg msg) {
        Map<String, Object> input = (Map<String, Object>) msg.getMapParam(AI_P_SKILLINPUT, new LinkedHashMap<>());
        if (input.isEmpty()) {
            input = new LinkedHashMap<>();
            if (msg.containsParam("operation")) input.put("operation", msg.getStringParam("operation", "read"));
            if (msg.containsParam("path")) input.put("path", msg.getStringParam("path", ""));
            if (msg.containsParam("content")) input.put("content", msg.getStringParam("content", ""));
        }

        // 三字段先取原始 Object 再字符串化：显式 JSON null / 非字符串（Gson 把 JSON 数字解析为 Double）若直接
        // (String) 强转，NPE/CCE 会逃出 execute，经框架异常链（无 exceptionHandler 时 moduleFactory.shutdown(-1)）
        // shutdown 整个应用。语义：缺键 operation→默认 "read"；显式 null→""（走"未知操作"优雅报错）；
        // 非字符串→String.valueOf 字符串化后走各自既有报错/正常路径
        Object opRaw = input.get("operation");
        String operation = (opRaw == null)
                ? (input.containsKey("operation") ? "" : "read")
                : String.valueOf(opRaw);
        Object pathRaw = input.get("path");
        String path = pathRaw == null ? "" : String.valueOf(pathRaw);            // 显式 null→""，走后端 "path is required" 优雅报错（path.isEmpty() 对 null 直接 NPE）
        Object contentRaw = input.get("content");
        String content = contentRaw == null ? "" : String.valueOf(contentRaw);   // 显式 null→""，防 getBytes NPE 把 JVM 内部文案泄给 LLM

        String op = operation.toLowerCase();
        boolean rootScoped = op.equals("search") || op.equals("glob");   // 导航类：path 可选——给了就以 path 为搜索根，不给则遍历 allowedRoot（workspaceMode 时为用户 workspace）
        boolean explicitSearchRoot = rootScoped && !path.trim().isEmpty();
        if (path.isEmpty() && !rootScoped) {
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "Error: path is required");
        }

        // 路径解析：workspaceMode=true 时相对路径按 workspace/{userId} 解析、绝对路径原样使用，
        // 不在此处做 allowedRoot 硬校验（越界交给执行器的路径守卫→审批）；false 时保持旧行为
        try {
            Path allowedRoot;
            Path resolvedPath;
            if (workspaceMode) {
                // 按需建用户 workspace；建不出来不在这里报错——真正读/写时会给出准确错误
                allowedRoot = TLUserWorkspace.ensureUserRoot(msg);
                // 真实路径解析：workspace 内 symlink 指向外部时，实际读写目标必须与
                // 执行器路径守卫（evaluate）看到的一致，否则审批展示与实际操作脱节。
                resolvedPath = TLUserWorkspace.resolveInputReal(msg, path);
            } else {
                // M-S1：未配置 allowedRootPath 且未开 workspaceMode——旧默认 "." 会把进程启动目录
                // （源码/.env/配置/其他用户数据）整个暴露给 LLM file_operation；改为显式拒绝
                if (allowedRootPath == null || allowedRootPath.trim().isEmpty()) {
                    return createMsg().setParam(RESULT, false)
                            .setParam(AI_P_SKILLOUTPUT, "Error: file_operation 未配置 allowedRootPath 且 workspaceMode=false，"
                                    + "已拒绝访问（安全默认）。请配置 allowedRootPath 或启用 workspaceMode=true。");
                }
                allowedRoot = Paths.get(allowedRootPath).toAbsolutePath().normalize();
                Path realRoot = TLUserWorkspace.realPath(allowedRoot);
                resolvedPath = TLUserWorkspace.realPath(
                        allowedRoot.resolve(path).normalize().toAbsolutePath());
                // 越界必须显式失败：绝不能"改用文件名"静默改投——那会让 write/edit/delete
                // 操作到用户以为之外的另一个文件，而且回执看起来成功（比直接报错更危险）。
                // 用真实路径比较：根内 symlink 指向根外同样按越界拒绝。
                if (!resolvedPath.startsWith(realRoot)) {
                    return createMsg().setParam(RESULT, false)
                            .setParam(AI_P_SKILLOUTPUT, "Error: path is outside allowed root: " + resolvedPath
                                    + " (allowed root: " + realRoot
                                    + "). Pass a path relative to the allowed root.");
                }
            }
            Path realAllowedRoot = TLUserWorkspace.realPath(allowedRoot);

            // search/glob：显式给了 path 时以它作为搜索根（解析/越界判定与 read/list 同口径：workspaceMode 下
            // 相对路径按 workspace 解析、绝对路径原样使用；越界仍由执行器路径守卫→审批）；
            // 未给 path 保持旧行为（从 allowedRoot / 用户 workspace 根扫描）。命中路径在显式指定根时输出
            // 绝对路径，避免模型再猜相对前缀（旧实现忽略 path，worker 只能逐层 list，迭代步数被耗尽）。
            Path searchRoot = realAllowedRoot;
            if (explicitSearchRoot) {
                if (resolvedPath == null || !Files.exists(resolvedPath))
                    return err("Path not found: " + resolvedPath);
                if (!Files.isDirectory(resolvedPath))
                    return err("Path is not a directory: " + resolvedPath);
                searchRoot = resolvedPath;
            }

            switch (op) {
                case "search":
                    return doSearch(searchRoot,
                            asString(input.getOrDefault("pattern", ""), ""),
                            asString(input.getOrDefault("glob", "*"), "*"),
                            Math.min(Math.max(1, toInt(input.get("max_results"), 50)), 200), explicitSearchRoot);
                case "glob":
                    return doGlob(searchRoot,
                            asString(input.getOrDefault("pattern", ""), ""),
                            Math.min(Math.max(1, toInt(input.get("max_results"), 200)), 500), explicitSearchRoot);
                case "read": {
                    // 区分"没传"与"传了但非法"——非法值显式报错，不静默回落整文件读
                    Integer off = parseIntParam(input.get("offset"));
                    Integer lim = parseIntParam(input.get("limit"));
                    if (input.get("offset") != null && (off == null || off < 1))
                        return err("offset must be a positive integer (1-based line number), got '" + input.get("offset") + "'");
                    if (input.get("limit") != null && (lim == null || lim < 1))
                        return err("limit must be a positive integer, got '" + input.get("limit") + "'");
                    return doRead(resolvedPath,
                            off == null ? 0 : off,
                            lim == null ? 0 : lim);
                }
                case "write":
                    return doWrite(resolvedPath, content, parseBoolParam(input.get("backup")));
                case "edit":
                    return doEdit(resolvedPath,
                            asString(input.getOrDefault("old_string", ""), ""),
                            asString(input.get("new_string"), null),   // null=没传（不是删除）；非字符串→字符串化，显式 null 仍为 null 走 require 报错
                            parseBoolParam(input.get("replace_all")),
                            parseBoolParam(input.get("backup")));
                case "list":
                    return doList(resolvedPath);
                case "exists":
                    return doExists(resolvedPath);
                case "delete":
                    return doDelete(resolvedPath);
                default:
                    return createMsg().setParam(RESULT, false)
                            .setParam(AI_P_SKILLOUTPUT, "Unknown operation: " + operation);
            }
        } catch (Exception | IOError e) {
            // IOError 是 Error（父子句：path="a:b.py" 这类盘符相对路径，WindowsPath.toAbsolutePath 取不到 A: 的
            // 工作目录即抛 IOError），catch(Exception) 接不住，会逃出 execute 经框架链杀死应用。
            // getMessage() 为 null 时退化为类名，不把 "null" 泄给 LLM
            putLog("File Skill error: " + e.toString(), LogLevel.ERROR);
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "File operation failed: "
                            + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
        }
    }

    private TLMsg doRead(Path path, int offset, int limit) {
        try {
            if (!Files.exists(path))
                return err("File not found: " + path);
            if (Files.isDirectory(path))
                return err("Path is a directory, use list operation: " + path);
            long fileSize = Files.size(path);
            boolean ranged = offset > 0 || limit > 0;
            if (!ranged && fileSize > maxReadSize)
                return err("File too large: " + fileSize + " bytes (max: " + maxReadSize
                        + "), use offset/limit to read in ranges");
            // 区间读同样要挡——readAllBytes 物化整个文件，超大文件会让 OOM 逃逸技能层 Exception 捕获
            if (ranged && fileSize > maxRangedReadSize)
                return err("File too large even for a ranged read: " + fileSize + " bytes (max: "
                        + maxRangedReadSize + "); use search to locate content first");
            String text = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
            if (!ranged) {
                putLog("File read: " + path + " (" + fileSize + " bytes)", LogLevel.DEBUG);
                return ok(text);                                // 旧行为原样
            }
            String[] lines = text.split("\n", -1);
            int total = lines.length;
            if (total > 0 && lines[total - 1].isEmpty()) total--;  // 尾换行不额外算一行（120 行文件=共 120 行）
            int start = Math.max(1, offset > 0 ? offset : 1);
            if (start > total)
                return err("offset " + start + " beyond end of file " + path + " (total " + total + " lines)");
            int cnt = limit > 0 ? limit : 500;                  // 默认 500 行（≈2 万字符内，配合入史截断）
            int end = (int) Math.min((long) total, (long) start + cnt - 1);   // long 防 limit=MAX_VALUE 溢出倒挂
            StringBuilder sb = new StringBuilder();
            int shownTo = start - 1;
            for (int i = start; i <= end; i++) {
                String line = lines[i - 1];
                if (line.endsWith("\r"))                        // 只剥行尾 \r（CRLF），不碰行中间的 \r
                    line = line.substring(0, line.length() - 1);
                if (line.length() > MAX_LINE_CHARS)
                    line = line.substring(0, MAX_LINE_CHARS) + "…(行内容截断)";
                String entry = String.format(Locale.ROOT, "%5d| %s\n", i, line);
                if (sb.length() + entry.length() > maxRangeOutputChars) break;  // 输出预算，单行 entry ≤ ~4016 必然放得下
                sb.append(entry);
                shownTo = i;
            }
            sb.append(String.format(Locale.ROOT, "…(第 %d-%d 行，共 %d 行%s)", start, shownTo, total,
                    shownTo < total ? "；继续读用 offset=" + (shownTo + 1) : ""));
            putLog("File read: " + path + " (" + fileSize + " bytes, lines " + start + "-" + shownTo + "/" + total + ")", LogLevel.DEBUG);
            return ok(sb.toString());
        } catch (IOException e) {
            return err("Read error: " + e.getMessage());
        }
    }

    private TLMsg doEdit(Path path, String oldStr, String newStr, boolean replaceAll, boolean backup) {
        try {
            if (!Files.exists(path)) return err("File not found: " + path);
            if (Files.isDirectory(path)) return err("Path is a directory: " + path);
            if (oldStr == null || oldStr.isEmpty()) return err("old_string is required for edit");
            if (newStr == null) return err("new_string is required (pass an empty string to delete text)");
            long fileSize = Files.size(path);
            if (fileSize > maxRangedReadSize)
                return err("File too large to edit: " + fileSize + " bytes (max: " + maxRangedReadSize + ")");
            // 严格解码：非 UTF-8（GBK/GB18030 等）一律拒改——宽容解码会把整个文件转成 U+FFFD 写回，静默毁文件
            String text;
            try {
                text = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(Files.readAllBytes(path))).toString();
            } catch (CharacterCodingException e) {
                return err("File is not valid UTF-8 (GBK/GB18030?): " + path + " —— convert it to UTF-8 first, nothing was written.");
            }
            // 行尾：混合（CRLF + 裸 LF）拒改；纯 CRLF 保持 CRLF，纯 LF 保持 LF
            boolean hasCrlf = text.contains("\r\n");
            boolean hasBareLf = text.replace("\r\n", "").contains("\n");
            if (hasCrlf && hasBareLf)
                return err("Mixed line endings (CRLF + LF) detected in " + path + "; normalize the file first, nothing was written.");
            String norm = text.replace("\r\n", "\n");           // 匹配按 LF 归一化
            String normOld = oldStr.replace("\r\n", "\n");
            String normNew = newStr.replace("\r\n", "\n");
            int count = countOccurrences(norm, normOld);
            if (count == 0)
                return err("old_string not found. Read the file first (read with offset) and copy the exact text, including indentation.");
            if (count > 1 && !replaceAll)
                return err("old_string appears " + count + " times (not unique). Add more surrounding context to make it unique, or set replace_all=true.");
            String replaced;
            if (replaceAll) {
                replaced = norm.replace(normOld, normNew);
            } else {
                int idx = norm.indexOf(normOld);
                replaced = norm.substring(0, idx) + normNew + norm.substring(idx + normOld.length());
            }
            String outText = hasCrlf ? replaced.replace("\n", "\r\n") : replaced;
            if (outText.equals(text))   // 行尾-only 编辑 / old==new：不是替换成功，绝不写盘
                return err("No change: old_string and new_string are identical after line-ending normalization; nothing was written.");
            boolean madeBackup = backup && Files.exists(path);   // 本次是否真备份（回执据此，不受盘上 stale .bak 影响）
            if (madeBackup) backupFile(path);
            atomicWrite(path, outText);
            putLog("File edited: " + path + " (" + count + " occurrence(s))", LogLevel.DEBUG);
            return ok("Edited: " + path + " —— 替换 " + (replaceAll ? count : 1) + " 处"
                    + (newStr.isEmpty() ? "（删除文本）" : "")
                    + (madeBackup ? "；backup: " + bakPath(path) : "")
                    + "；如改了代码，记得运行验证。");
        } catch (NoSuchFileException e) {
            return err("File not found: " + path);
        } catch (FileSystemException e) {
            // Windows 锁定/只读：原始消息会把 .editXXXX.tmp 内部临时名泄给 LLM 且无原因，换成可行动指令
            return err(fsError("Edit error", path, e, true));
        } catch (IOException e) {
            return err("Edit error: " + e.getMessage());
        }
    }

    private static int countOccurrences(String s, String sub) {
        // 空 needle 会让 indexOf 永远返回 i、i 不前进 → 死循环（调用方目前有前置守卫，仍要防守）
        if (s == null || sub == null || sub.isEmpty()) return 0;
        int n = 0, i = 0;
        while ((i = s.indexOf(sub, i)) >= 0) { n++; i += sub.length(); }
        return n;
    }

    /** 同目录临时文件 + 原子替换（word 技能 save 的同款模式；纯文本场景更简单） */
    private static void atomicWrite(Path target, String content) throws IOException {
        Path dir = target.toAbsolutePath().getParent();
        Path tmp = Files.createTempFile(dir, ".edit", ".tmp");
        try {
            Files.write(tmp, content.getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) { }   // 清理异常不得吞掉 move 的原始异常
        }
    }

    /** 写类操作的 IOException 翻译：可行动文案 + 目标未被改动安抚；不得泄内部临时文件名 */
    private static String fsError(String op, Path path, IOException e, boolean targetUnchanged) {
        String msg;
        if (e instanceof FileSystemException)
            msg = op + ": file is locked or read-only (open in another program?), close it and retry: " + path;
        else
            msg = op + ": " + e.getMessage();
        if (targetUnchanged) msg += " (target was not modified)";
        return msg;
    }

    /** 备份目标路径：<file>.bak */
    private static Path bakPath(Path target) {
        return target.resolveSibling(target.getFileName() + ".bak");
    }

    /** 写前备份：<file>.bak 同名覆盖（单份快照，语义同 word 技能 backup） */
    private static void backupFile(Path target) throws IOException {
        Files.copy(target, bakPath(target), StandardCopyOption.REPLACE_EXISTING);
    }

    private TLMsg ok(String s) { return createMsg().setParam(RESULT, true).setParam(AI_P_SKILLOUTPUT, s); }

    private TLMsg err(String s) { return createMsg().setParam(RESULT, false).setParam(AI_P_SKILLOUTPUT, s); }

    private static int toInt(Object v, int def) {
        if (v == null) return def;
        if (v instanceof Number) return ((Number) v).intValue();
        try { return Integer.parseInt(v.toString().trim()); } catch (NumberFormatException e) { return def; }
    }

    /** null 安全解析：Number/String 都认，解析失败或 null 返回 null（用于区分"没传"与"非法"） */
    private static Integer parseIntParam(Object v) {
        if (v == null) return null;
        if (v instanceof Number) return ((Number) v).intValue();
        try { return Integer.parseInt(v.toString().trim()); } catch (NumberFormatException e) { return null; }
    }

    /** 字符串 "true"/数字布尔也认（LLM 常把布尔参数写成字符串，直接 Boolean.TRUE.equals 会静默当 false） */
    private static boolean parseBoolParam(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof Number) return ((Number) v).intValue() != 0;
        return "true".equalsIgnoreCase(v.toString().trim());
    }

    private TLMsg doWrite(Path path, String content, boolean backup) {
        try {
            if (Files.isDirectory(path))
                return err("Path is a directory: " + path);
            Path parent = path.getParent();
            if (parent != null) Files.createDirectories(parent);
            boolean madeBackup = backup && Files.exists(path);   // 本次是否真备份（回执据此，不受盘上 stale .bak 影响）
            if (madeBackup) backupFile(path);
            atomicWrite(path, content);
            byte[] contentBytes = content.getBytes(StandardCharsets.UTF_8);
            putLog("File written: " + path + " (" + contentBytes.length + " bytes)", LogLevel.DEBUG);
            return ok("File written successfully: " + path + " (" + contentBytes.length + " bytes)"
                    + (madeBackup ? "；backup: " + bakPath(path) : ""));
        } catch (NoSuchFileException e) {                 // 子类须先于 FileSystemException
            return err("File not found: " + path);
        } catch (FileSystemException e) {                 // 原子替换失败 ⇒ 目标必然未动；原始消息会泄 .edit*.tmp 名，禁直传
            return err(fsError("Write error", path, e, true));
        } catch (IOException e) {
            return err(fsError("Write error", path, e, false));
        }
    }

    private TLMsg doList(Path path) {
        try {
            if (!Files.exists(path)) {
                return createMsg().setParam(RESULT, false)
                        .setParam(AI_P_SKILLOUTPUT, "Directory not found: " + path);
            }
            if (!Files.isDirectory(path)) {
                return doRead(path, 0, 0); // 如果是文件就读取
            }
            StringBuilder listing = new StringBuilder();
            listing.append("Directory listing for: ").append(path).append("\n");
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(path)) {
                for (Path entry : stream) {
                    String type = Files.isDirectory(entry) ? "[DIR] " : "[FILE] ";
                    listing.append(type).append(entry.getFileName()).append("\n");
                }
            }
            return createMsg().setParam(RESULT, true).setParam(AI_P_SKILLOUTPUT, listing.toString());
        } catch (IOException e) {
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "List error: " + e.getMessage());
        }
    }

    private TLMsg doExists(Path path) {
        boolean exists = Files.exists(path);
        return createMsg().setParam(RESULT, true)
                .setParam(AI_P_SKILLOUTPUT, exists ? "File/directory exists: " + path : "File/directory does NOT exist: " + path);
    }

    private TLMsg doDelete(Path path) {
        try {
            if (!Files.exists(path)) {
                return createMsg().setParam(RESULT, false)
                        .setParam(AI_P_SKILLOUTPUT, "File not found: " + path);
            }
            Files.delete(path);
            putLog("File deleted: " + path, LogLevel.DEBUG);
            return createMsg().setParam(RESULT, true)
                    .setParam(AI_P_SKILLOUTPUT, "File deleted: " + path);
        } catch (IOException e) {
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "Delete error: " + e.getMessage());
        }
    }

    // ---- search / glob：代码库导航。根 = 显式 path（若传）或 allowedRoot/用户 workspace ----
    // absoluteOut=true（显式指定了 path）时输出绝对路径：模型可直接拿去 read/edit，不用猜相对前缀。

    private static String outputPath(Path rootDir, Path p, boolean absoluteOut) {
        String s = absoluteOut
                ? p.toAbsolutePath().normalize().toString()
                : rootDir.relativize(p).toString();
        return s.replace('\\', '/');
    }

    private TLMsg doSearch(Path rootDir, String pattern, String globFilter, int maxResults, boolean absoluteOut) {
        if (pattern.length() > 512) return err("pattern too long (max 512 chars)");
        final int cap = Math.min(Math.max(1, maxResults), 200);
        final List<String> excludes = excludeSet();
        final PathMatcher pm;
        final Pattern re;
        try {
            if (pattern.isEmpty()) return err("pattern is required for search");
            re = Pattern.compile(pattern);
            String gf = (globFilter == null || globFilter.isEmpty()) ? "*" : globFilter;
            pm = FileSystems.getDefault().getPathMatcher("glob:" + gf);
        } catch (Exception e) {
            return err("Search error: " + e.getMessage());
        }
        final Path realRoot;
        try { realRoot = TLUserWorkspace.realPath(rootDir); }
        catch (Exception e) { return err("Search error: " + e.getMessage()); }
        final StringBuilder sb = new StringBuilder();
        final int[] hits = new int[]{0};
        final boolean[] skipped = new boolean[]{false};
        final boolean[] budgetHit = new boolean[]{false};
        final long[] regexTimeout = new long[]{0};
        // M-S2：单线程正则匹配器 + 逐行超时（防 (a+)+$ 类指数回溯把工具线程卡死到执行器超时）
        final java.util.concurrent.ExecutorService regexExec =
                java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "file-search-regex");
                    t.setDaemon(true);
                    return t;
                });
        try {
            Files.walkFileTree(rootDir, new java.nio.file.SimpleFileVisitor<Path>() {
                @Override
                public java.nio.file.FileVisitResult preVisitDirectory(Path dir, java.nio.file.attribute.BasicFileAttributes attrs) {
                    // M-S2：排除目录剪枝（旧实现只跳过命中文件、仍完整遍历 node_modules/target 子树）
                    if (!dir.equals(rootDir)) {
                        Path fn = dir.getFileName();
                        if (fn != null && excludes.contains(fn.toString()))
                            return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                    }
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override
                public java.nio.file.FileVisitResult visitFile(Path p, java.nio.file.attribute.BasicFileAttributes attrs) {
                    if (hits[0] >= cap || budgetHit[0] || regexTimeout[0] > 0)
                        return java.nio.file.FileVisitResult.TERMINATE;
                    if (!attrs.isRegularFile()) return java.nio.file.FileVisitResult.CONTINUE;
                    if (p.getFileName().toString().endsWith(".bak")) return java.nio.file.FileVisitResult.CONTINUE;
                    Path realP;
                    try { realP = TLUserWorkspace.realPath(p); }
                    catch (Exception e) { return java.nio.file.FileVisitResult.CONTINUE; }
                    if (!realP.startsWith(realRoot)) return java.nio.file.FileVisitResult.CONTINUE;
                    for (Path seg : rootDir.relativize(p))
                        if (excludes.contains(seg.toString())) return java.nio.file.FileVisitResult.CONTINUE;
                    if (!pm.matches(p.getFileName())) return java.nio.file.FileVisitResult.CONTINUE;
                    try {
                        if (Files.size(p) > maxRangedReadSize) return java.nio.file.FileVisitResult.CONTINUE;
                        if (!looksText(p)) return java.nio.file.FileVisitResult.CONTINUE;
                        List<String> lines = Files.readAllLines(p, StandardCharsets.UTF_8);
                        for (int i = 0; i < lines.size(); i++) {
                            String lineText = lines.get(i);
                            final String scanText = lineText.length() > 4000
                                    ? lineText.substring(0, 4000) : lineText;
                            boolean matched;
                            try {
                                java.util.concurrent.Future<Boolean> fut = regexExec.submit(
                                        () -> re.matcher(scanText).find());
                                try {
                                    matched = Boolean.TRUE.equals(fut.get(300, java.util.concurrent.TimeUnit.MILLISECONDS));
                                } catch (java.util.concurrent.TimeoutException te) {
                                    fut.cancel(true);
                                    regexTimeout[0] = 500;
                                    skipped[0] = true;
                                    return java.nio.file.FileVisitResult.TERMINATE;
                                }
                            } catch (StackOverflowError ignored) {
                                skipped[0] = true;
                                continue;
                            } catch (Exception ex) {
                                skipped[0] = true;
                                continue;
                            }
                            if (matched) {
                                String line = scanText.trim();
                                if (line.length() > 120) line = line.substring(0, 120) + "…";
                                String outLine = outputPath(rootDir, p, absoluteOut)
                                        + ":" + (i + 1) + ": " + line + "\n";
                                if (sb.length() + outLine.length() > maxRangeOutputChars) {
                                    budgetHit[0] = true;
                                    return java.nio.file.FileVisitResult.TERMINATE;
                                }
                                sb.append(outLine);
                                if (++hits[0] >= cap) {
                                    sb.append("…(已达上限 ").append(cap)
                                            .append(" 条；缩小 pattern/glob 或调大 max_results)");
                                    return java.nio.file.FileVisitResult.TERMINATE;
                                }
                            }
                        }
                    } catch (Exception ignored) { }
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override
                public java.nio.file.FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
        } catch (Exception e) {
            return err("Search error: " + e.getMessage());
        } finally {
            regexExec.shutdownNow();
        }
        if (budgetHit[0]) sb.append("…(输出达长度上限，缩小 pattern 或调大 maxRangeOutputChars)\n");
        if (regexTimeout[0] > 0) sb.append("…(正则匹配超时，搜索已中止；请简化 pattern)\n");
        if (hits[0] == 0)
            return ok("(无命中) pattern=" + pattern + (skipped[0] ? "\n" + REGEX_SKIP_NOTE : ""));
        if (skipped[0]) {
            if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
            sb.append(REGEX_SKIP_NOTE).append('\n');
        }
        return ok(sb.toString());
    }

    private TLMsg doGlob(Path rootDir, String pattern, int maxResults, boolean absoluteOut) {
        try {
            if (pattern.isEmpty()) return err("pattern is required for glob");
            PathMatcher pm = FileSystems.getDefault().getPathMatcher("glob:" + pattern);
            List<String> excludes = excludeSet();
            Path realRoot = TLUserWorkspace.realPath(rootDir);
            StringBuilder sb = new StringBuilder();
            int n = 0;
            boolean budgetHit = false;
            try (java.util.stream.Stream<Path> walk = Files.walk(rootDir)) {
                java.util.Iterator<Path> it = walk.iterator();
                outer:
                while (it.hasNext()) {
                    Path p = it.next();
                    if (!Files.isRegularFile(p)) continue;
                    if (p.getFileName().toString().endsWith(".bak")) continue;
                    // 根内 symlink 指向根外：跳过（与 doSearch 同口径，避免列出根外文件）
                    try { if (!TLUserWorkspace.realPath(p).startsWith(realRoot)) continue; }
                    catch (Exception e) { continue; }
                    for (Path seg : rootDir.relativize(p))
                        if (excludes.contains(seg.toString())) continue outer;
                    if (!pm.matches(p) && !pm.matches(p.getFileName())) continue;   // **/*.py 与 *.py 都可用
                    String rel = outputPath(rootDir, p, absoluteOut);
                    if (sb.length() + rel.length() + 1 > maxRangeOutputChars) { budgetHit = true; break; }
                    sb.append(rel).append('\n');
                    if (++n >= maxResults) { sb.append("…(已达上限 ").append(maxResults).append(" 条)"); break; }
                }
            }
            if (n == 0 && !budgetHit) return ok("(无命中) pattern=" + pattern);
            if (budgetHit) sb.append("…(输出达长度上限，缩小 pattern)");
            return ok(sb.toString());
        } catch (Exception e) {
            return err("Glob error: " + e.getMessage());
        }
    }

    private List<String> excludeSet() {
        List<String> l = new ArrayList<>();
        String cfgEx = params != null ? params.get("excludeDirs") : null;
        for (String s : (cfgEx == null || cfgEx.isEmpty() ? DEFAULT_EXCLUDE_DIRS : cfgEx).split(","))
            if (!s.trim().isEmpty()) l.add(s.trim());
        return l;
    }

    /** 文本判定：前 8KB 无 \0 视为文本 */
    private static boolean looksText(Path p) {
        try (java.io.InputStream in = Files.newInputStream(p)) {
            byte[] buf = new byte[8192];
            int n = in.read(buf);
            for (int i = 0; i < n; i++) if (buf[i] == 0) return false;
            return true;
        } catch (java.io.IOException e) { return false; }
    }
}
