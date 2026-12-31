package cn.tianlong.tlobject.aiagent.skill.builtin;

import cn.tianlong.tlobject.aiagent.TLBaseSkill;
import cn.tianlong.tlobject.aiagent.TLProcessRegistry;
import cn.tianlong.tlobject.aiagent.TLSubprocessEnv;
import cn.tianlong.tlobject.aiagent.TLUserWorkspace;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * 外部脚本执行 Skill。允许 LLM 调用 Python / Shell / 任意解释器脚本。
 * 函数名: 由配置 skillName 决定（未配置时=模块名；热加载默认=脚本目录名）
 *
 * 与 TLCodeExecutionSkill 的区别：
 * - TLCodeExecutionSkill 执行内联代码片段
 * - TLScriptExecutionSkill 执行已有的外部脚本文件（如 .py / .sh）
 *
 * 配置参数（XML params）：
 * - interpreter: 解释器命令，默认 "python"
 * - allowedScriptDir: 允许的脚本目录，默认 "."（当前工作目录）
 * - maxExecutionTime: 超时秒数，默认 60
 * - maxOutputSize: 最大输出字节数，默认 1MB
 * - workspaceMode: 默认 false。true 时若脚本位于 workspace/{userId} 内，子进程 CWD 切到该
 *   workspace（脚本的相对路径读写落在用户工作区）；脚本在 workspace 外（内置技能脚本）保持原 CWD。
 *
 * 创建日期：2026/7/7
 * 作者:tianlong
 */
public class TLScriptExecutionSkill extends TLBaseSkill {
    /** 工具策略声明（守卫集中化；配置 pathArgs/networkArgs/risk/domain 可覆盖） */
    @Override
    protected cn.tianlong.tlobject.aiagent.policy.ToolPolicySpec declaredToolPolicy() {
        return cn.tianlong.tlobject.aiagent.policy.ToolPolicySpec.of(
                cn.tianlong.tlobject.aiagent.policy.ToolPolicySpec.RISK_EXEC,
                java.util.List.of("script_path"), null);
    }


    /** 解释器命令（如 python, python3, bash, node） */
    private String interpreter = "python";

    /** 允许的脚本目录（配置值，相对路径基于 configDir） */
    private String allowedScriptDir = ".";

    /**
     * 解析 allowedScriptDir 为绝对路径。绝对路径原样返回；相对路径直接拼在
     * moduleFactory.getConfigDir() 后面（工厂启动时已是绝对路径，无需再解析）。
     */
    private String resolveScriptDir() {
        java.nio.file.Path p = java.nio.file.Paths.get(allowedScriptDir);
        if (p.isAbsolute()) return p.toString();
        String base = moduleFactory != null ? moduleFactory.getConfigDir() : ".";
        if (base.startsWith("CLASSPATH/"))
            base = base.substring("CLASSPATH/".length());
        else if (base.startsWith("CLASSPATH\\"))
            base = base.substring("CLASSPATH\\".length());
        // 去掉前导斜杠（如 /D:/ → D:/），Windows 的 Paths.get 才不报 InvalidPathException
        if (base.startsWith("/") && base.length() > 3 && base.charAt(2) == ':')
            base = base.substring(1);
        // 归一化多余斜杠
        base = base.replaceAll("[/\\\\]+", "/");
        String resolved = base + allowedScriptDir;
        putLog("[ScriptSkill] resolved: " + resolved, LogLevel.DEBUG);
        return resolved;
    }

    /** 子进程额外保留的环境变量（分号分隔；默认只保留 OS 必需项与 locale，见 TLSubprocessEnv） */
    private String envWhitelist = "";

    /** 最大执行时间（秒） */
    private int maxExecutionTime = 60;

    /** 最大输出大小 */
    private int maxOutputSize = 1024 * 1024; // 1MB

    /**
     * workspaceMode=true：脚本位于 workspace/{userId} 内时子进程 CWD 切到该 workspace；
     * 脚本在 workspace 外保持原 CWD（内置技能脚本如 browser/desktop 依赖它）。
     * 默认 false = 旧行为。
     */
    private boolean workspaceMode = false;

    public TLScriptExecutionSkill() { super(); }
    public TLScriptExecutionSkill(String name) { super(name); }
    public TLScriptExecutionSkill(String name, TLObjectFactory factory) { super(name, factory); }

    @Override
    protected void setModuleParams() {
        // 先读脚本相关参数：super.setModuleParams() 会触发 loadSkillMd()，
        // 需要 allowedScriptDir 已就绪才能自动发现 SKILL.md
        if (params != null) {
            if (params.get("interpreter") != null)
                interpreter = params.get("interpreter");
            if (params.get("allowedScriptDir") != null)
                allowedScriptDir = params.get("allowedScriptDir");
            if (params.get("maxExecutionTime") != null) {
                try { maxExecutionTime = Integer.parseInt(params.get("maxExecutionTime")); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("maxOutputSize") != null) {
                try { maxOutputSize = Integer.parseInt(params.get("maxOutputSize")); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("workspaceMode") != null)
                workspaceMode = Boolean.parseBoolean(params.get("workspaceMode"));
            if (params.get("envWhitelist") != null)
                envWhitelist = params.get("envWhitelist");
        }

        super.setModuleParams();

        if (skillName == null || skillName.isEmpty())
            skillName = name;  // 默认用模块名，避免多个脚本 skill 共用同一函数名
        if (skillDescription == null || skillDescription.isEmpty())
            skillDescription = "Execute an existing script file (.py, .sh, .js, etc.) and return its output. IMPORTANT: script_path must be a relative filename (e.g. 'process.py'), NOT a shell command.";

        if (parameterSchema == null || parameterSchema.isEmpty()) {
            parameterSchema = new LinkedHashMap<>();
            Map<String, Object> pathProp = new LinkedHashMap<>();
            pathProp.put("type", "string");
            pathProp.put("description", "Script file name or relative path (e.g. 'process.py', 'scripts/run.sh'), NOT a shell command like 'dir' or 'ls'");
            pathProp.put("required", true);
            parameterSchema.put("script_path", pathProp);

            Map<String, Object> argsProp = new LinkedHashMap<>();
            argsProp.put("type", "string");
            argsProp.put("description", "Optional arguments to pass to the script (space-separated), e.g. '--months 1-5'");
            parameterSchema.put("arguments", argsProp);
        }

        // 把可用脚本清单直接写进 description，LLM 无需用 dir/ls 探索目录（contains 守卫幂等）
        String scriptsHint = availableScriptsHint();
        if (!scriptsHint.isEmpty() && !skillDescription.contains(scriptsHint))
            skillDescription = skillDescription + "\n\n" + scriptsHint;
    }

    /** 列出 allowedScriptDir 下的可用脚本文件，供 description 与错误提示引用 */
    private String availableScriptsHint() {
        try {
            Path dir = Paths.get(resolveScriptDir());
            if (!Files.isDirectory(dir)) return "";
            List<String> scripts = new ArrayList<>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
                for (Path p : stream) {
                    String fn = p.getFileName().toString();
                    if (Files.isRegularFile(p) && fn.matches(".*\\.(py|sh|js|bat|cmd|ps1)$"))
                        scripts.add(fn);
                }
            }
            if (scripts.isEmpty()) return "";
            Collections.sort(scripts);
            if (scripts.size() > 20)
                scripts = scripts.subList(0, 20);
            return "Available scripts (pass file name as script_path): " + String.join(", ", scripts);
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 扩展 SKILL.md 发现：在 allowedScriptDir 父目录查找 {skillName}.md。
     * 脚本 skill 通常不放在 classpath 中，需要在部署目录查找。
     */
    @Override
    protected void loadSkillMd() {
        // 显式配置优先；未配置时在 allowedScriptDir 父目录（技能目录）按优先级自动发现。
        // SKILL.md 是第三方技能的标准元数据文件；<目录名>.md 兼容旧式 <技能名>.md 写法；
        // <skillName>.md 保留旧行为。installer 生成的 SKILL.md 从这里真正进入 skillDescription。
        if (skillMdPath == null && allowedScriptDir != null && !allowedScriptDir.isEmpty()) {
            try {
                Path md = discoverSkillMd(Paths.get(resolveScriptDir()), name, skillName);
                if (md != null) skillMdPath = md.toString();
            } catch (Exception ignored) {}
        }
        super.loadSkillMd();
    }

    /**
     * 技能目录（scripts 的父目录）里的描述文件发现：
     * SKILL.md → &lt;模块名&gt;.md → &lt;skillName&gt;.md。包可见静态方法便于自测。
     */
    static Path discoverSkillMd(Path scriptsDir, String moduleName, String skillName) {
        if (scriptsDir == null) return null;
        Path parent = scriptsDir.getParent();
        if (parent == null) return null;
        List<Path> candidates = new ArrayList<>();
        candidates.add(parent.resolve("SKILL.md"));
        if (moduleName != null && !moduleName.isEmpty())
            candidates.add(parent.resolve(moduleName + ".md"));
        if (skillName != null && !skillName.isEmpty() && !skillName.equals(moduleName))
            candidates.add(parent.resolve(skillName + ".md"));
        for (Path p : candidates) {
            if (Files.isRegularFile(p)) return p;
        }
        return null;
    }

    @Override
    @SuppressWarnings("unchecked")
    protected TLMsg execute(Object fromWho, TLMsg msg) {
        Map<String, Object> input = (Map<String, Object>) msg.getMapParam(AI_P_SKILLINPUT, new LinkedHashMap<>());
        if (input.isEmpty()) {
            input = new LinkedHashMap<>();
            if (msg.containsParam("script_path"))
                input.put("script_path", msg.getStringParam("script_path", ""));
            if (msg.containsParam("arguments"))
                input.put("arguments", msg.getStringParam("arguments", ""));
        }

        // asString（非 (String) 强转）：LLM 发数字/布尔时 Gson 解析为 Double/Boolean，强转 CCE 会逃出
        // execute 经框架异常链（无 exceptionHandler 时 moduleFactory.shutdown(-1)）终止整个应用
        String scriptPath = asString(input.getOrDefault("script_path", ""), "");
        String arguments = asString(input.getOrDefault("arguments", ""), "");

        if (scriptPath.isEmpty()) {
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "Error: script_path is required");
        }

        // LLM 常见误用：把 shell 命令当 script_path 传入（含空格/引号必非合法脚本名），
        // 提前拦截并回可用脚本清单，让 LLM 下一轮自纠，而不是 InvalidPathException 干耗迭代
        if (scriptPath.contains(" ") || scriptPath.contains("\"") || scriptPath.contains("'")) {
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "Error: script_path must be a script file name, NOT a shell command. "
                            + availableScriptsHint());
        }

        try {
            // 安全检查：解析脚本路径，确保在 allowedScriptDir 内。
            // 用真实路径比较：目录内的 symlink 可指向外部脚本，纯词法 startsWith 会放行并执行。
            Path allowedRoot = Paths.get(resolveScriptDir());
            Path realRoot = TLUserWorkspace.realPath(allowedRoot);
            Path resolvedScript = TLUserWorkspace.realPath(
                    allowedRoot.resolve(scriptPath).normalize().toAbsolutePath());
            if (!resolvedScript.startsWith(realRoot)) {
                return createMsg().setParam(RESULT, false)
                        .setParam(AI_P_SKILLOUTPUT, "Error: script path is outside allowed directory: " + realRoot);
            }

            // 跨用户硬拒绝：codeAgent 的 allowedScriptDir 是共享 workspace 根，仅有目录白名单时
            // 用户 A 可通过一次会话级授权执行 bob/x.py。此检查与 workspaceMode 无关——workspace
            // 外的内置脚本不属于任何用户，不会被判跨用户。
            String uid = TLUserWorkspace.userId(msg);
            if (TLUserWorkspace.isCrossUser(resolvedScript, uid)) {
                return createMsg().setParam(RESULT, false)
                        .setParam(AI_P_SKILLOUTPUT, "Error: 无权访问其他用户目录: " + resolvedScript);
            }

            if (!Files.exists(resolvedScript)) {
                return createMsg().setParam(RESULT, false)
                        .setParam(AI_P_SKILLOUTPUT, "Error: script not found: " + resolvedScript
                                + ". " + availableScriptsHint());
            }

            if (!Files.isRegularFile(resolvedScript)) {
                return createMsg().setParam(RESULT, false)
                        .setParam(AI_P_SKILLOUTPUT, "Error: not a file: " + resolvedScript);
            }

            return executeScript(resolvedScript, arguments, msg);

        } catch (InvalidPathException e) {
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "Error: invalid script_path '" + scriptPath
                            + "'. allowedDir=" + resolveScriptDir()
                            + ". Must be a script file name. " + availableScriptsHint());
        } catch (Exception | java.io.IOError e) {
            // IOError 是 Error 族（盘符相对路径如 "a:b.py"：WindowsPath.toAbsolutePath 取不到 A: 的
            // 工作目录即抛），catch(Exception) 接不住，会逃出 execute 经框架链（无 exceptionHandler
            // 时 moduleFactory.shutdown(-1)）杀死应用；getMessage() 为 null 时退化为类名
            putLog("Script Execution error: " + e.toString(), LogLevel.ERROR);
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "Execution error: "
                            + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
        }
    }

    /**
     * 通过子进程执行脚本文件。
     * workspaceMode=true 时：不主动创建 workspace（脚本能位于其中即说明目录已存在）；
     * 仅当脚本位于该 workspace 内时才把子进程 CWD 切过去，workspace 外的脚本
     * （内置技能脚本）保持原 CWD。
     */
    /** 引号感知的参数切分：`"a b" c` → [a b, c]；未闭合引号按到结尾处理。 */
    static List<String> splitArguments(String s) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
                else cur.append(c);
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (Character.isWhitespace(c)) {
                if (cur.length() > 0) { out.add(cur.toString()); cur.setLength(0); }
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    /** 子进程登记用的会话 scope（优先 systemArgs；缺省空 = 不按会话登记） */
    private static String sessionScopeOf(TLMsg msg) {
        if (msg == null) return "";
        Object v = msg.getSystemParam("sessionId", null);
        if (v == null) v = msg.getParam("sessionId");
        String s = v == null ? "" : String.valueOf(v).trim();
        return "null".equals(s) ? "" : s;
    }

    private TLMsg executeScript(Path scriptPath, String arguments, TLMsg msg) {
        try {
            Path ws = null;
            if (workspaceMode) {
                try { ws = TLUserWorkspace.realPath(TLUserWorkspace.userRoot(msg)); }
                catch (IOException ignored) { /* 解析失败不切 CWD，脚本路径本身已校验 */ }
            }
            // 构建命令：interpreter + script + args
            // 2026-12-30 审计：与 code_execution / 个人 Skill 对齐隔离口径——
            // 环境变量白名单（父进程 API Key/token 不再被脚本读走）+ Python -I -X utf8
            boolean python = TLSubprocessEnv.isPythonCommand(interpreter);
            List<String> cmdList = new ArrayList<>();
            cmdList.add(interpreter);
            if (python) {
                // -I：隔离模式（忽略 PYTHON* 环境变量与用户 site；也忽略 PYTHONIOENCODING）
                // -X utf8：强制 UTF-8 stdio（Windows 下 python 默认 GBK 会中文乱码）
                cmdList.add("-I");
                cmdList.add("-X");
                cmdList.add("utf8");
            }
            cmdList.add(scriptPath.toString());
            if (arguments != null && !arguments.trim().isEmpty()) {
                cmdList.addAll(splitArguments(arguments.trim()));
            }

            ProcessBuilder pb = new ProcessBuilder(cmdList);
            pb.redirectErrorStream(true); // stderr 合并到 stdout
            TLSubprocessEnv.applyWhitelist(pb, envWhitelist);
            // 保留 PYTHONIOENCODING：-I 下对主进程无效，给脚本派生出的普通 python 子进程继承
            if (python) pb.environment().put("PYTHONIOENCODING", "utf-8");
            if (ws != null && TLUserWorkspace.isInside(scriptPath, ws))
                pb.directory(ws.toFile());   // 脚本在用户工作区：相对路径读写落 workspace

            putLog("Executing script: " + String.join(" ", cmdList), LogLevel.DEBUG);

            String scope = sessionScopeOf(msg);
            long scopeEpoch = TLProcessRegistry.scopeEpoch(scope);   // 2026-12-31：start 前捕获代次
            Process process = pb.start();
            Thread owner = Thread.currentThread();
            TLProcessRegistry.register(owner, process);
            TLProcessRegistry.register(scope, process, scopeEpoch);
            try {
                StringBuffer output = new StringBuffer();   // drainer/主线程共享，StringBuilder 非线程安全

                // 死锁防护：后台线程持续排空 stdout，防止子进程输出超过管道缓冲(Windows 64KB)
                // 时阻塞在 write() 上——waitFor 等不到进程退出，进程等不到管道被读。
                // （如 browser navigate 返回 base64 截图，单次输出可达 90KB+）
                Thread drainer = new Thread(() -> {
                    try (BufferedReader reader = new BufferedReader(
                            new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        int totalBytes = 0;
                        boolean truncated = false;
                        while ((line = reader.readLine()) != null) {
                            if (truncated) continue; // 超上限后继续排空管道，但不再累积内存
                            totalBytes += line.getBytes(StandardCharsets.UTF_8).length + 1;
                            if (totalBytes > maxOutputSize) {
                                truncated = true;
                                output.append("\n...(output truncated)");
                            } else {
                                output.append(line).append("\n");
                            }
                        }
                    } catch (IOException ignored) {
                    }
                }, "script-output-drainer");
                drainer.setDaemon(true);
                drainer.start();

                boolean finished = process.waitFor(maxExecutionTime, TimeUnit.SECONDS);
                if (!finished) {
                    // 先杀整棵树再收尾：只杀直接子进程会留下脚本 fork 出去的孤儿；
                    // descendants 必须在父进程死之前枚举。
                    TLProcessRegistry.destroyTree(process);
                    drainer.join(2000); // 给排空线程收尾时间，避免管道残留
                    return createMsg().setParam(RESULT, false)
                            .setParam(AI_P_SKILLOUTPUT, "Script execution timeout (" + maxExecutionTime + "s)");
                }
                drainer.join(2000); // 等排空线程读完剩余输出（进程已退出，管道会 EOF，不会死等）

                int exitCode = process.exitValue();

                String result = output.length() > 0 ? output.toString() : "(no output)";
                putLog("Script exited with code: " + exitCode, LogLevel.DEBUG);

                TLMsg resultMsg = createMsg()
                        .setParam(RESULT, exitCode == 0)
                        .setParam(AI_P_SKILLOUTPUT, result)
                        .setParam("exitCode", exitCode)
                        .setParam("script", scriptPath.toString());

                if (exitCode != 0) {
                    resultMsg.setParam(AI_P_SKILLOUTPUT,
                            "Script failed with exit code " + exitCode + "\n" + result);
                }

                return resultMsg;
            } finally {
                // 超时 / 被 /stop interrupt（ThreadTask interrupt 打断 waitFor）/ 任意异常：
                // 进程仍存活则强杀整棵树，避免脚本及其子进程变孤儿继续跑
                // （与 TLCodeExecutionSkill 同款兜底）。
                if (process.isAlive()) TLProcessRegistry.destroyTree(process);
                TLProcessRegistry.unregister(owner, process);
                TLProcessRegistry.unregister(scope, process);
            }

        } catch (IOException e) {
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "Script execution failed: " + e.getMessage()
                            + "\nMake sure '" + interpreter + "' is installed and available in PATH.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "Execution interrupted");
        }
    }
}
