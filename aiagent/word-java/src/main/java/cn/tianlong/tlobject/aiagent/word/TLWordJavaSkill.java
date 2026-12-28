package cn.tianlong.tlobject.aiagent.word;

import cn.tianlong.tlobject.aiagent.TLBaseSkill;
import cn.tianlong.tlobject.aiagent.TLUserWorkspace;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Word 文档处理 Skill（Java 版）。函数名默认 word。
 * 读/写/改 .docx：正文、标题层级、表格、模板占位符填充。仅支持 .docx（.doc 请先另存）。
 *
 * 配置参数（XML params）：
 *   allowedRootPath  允许操作的根目录（默认 "."，按进程 CWD 解析）；workspaceMode=true 时被忽略
 *   workDir          裸文件名落到的工作目录（默认 data/documents）；workspaceMode=true 时被忽略
 *   workspaceMode    true = 改用每用户 workspace/{userId}（TLUserWorkspace）作为 allowedRoot 与
 *                    workDir，并放开 allowedRoot 硬校验（绝对路径交给执行器路径守卫→审批）；
 *                    false（默认）= 上面的旧行为不变
 *   backup           true = 每个改内容的动作前留一份 xxx.bak.docx（默认 false）
 *   layout           排版默认值 chinese|plain（默认 chinese = H1 居中 + 正文首行缩进 2 字符；
 *                    plain = 不加对齐/缩进，适合英文文档/诗歌）；单次调用可覆盖
 *
 * 创建日期：2026/10/07 作者:tianlong
 */
public class TLWordJavaSkill extends TLBaseSkill {
    /** 工具策略声明（守卫集中化；配置 pathArgs/networkArgs/risk/domain 可覆盖） */
    @Override
    protected cn.tianlong.tlobject.aiagent.policy.ToolPolicySpec declaredToolPolicy() {
        return cn.tianlong.tlobject.aiagent.policy.ToolPolicySpec.of(
                cn.tianlong.tlobject.aiagent.policy.ToolPolicySpec.RISK_WRITE,
                java.util.List.of("path", "output"), null);
    }


    private String allowedRootPath = ".";
    private String workDir = "data/documents";
    /** true = allowedRoot/workDir 切到每用户 workspace/{userId}，并放开 allowedRoot 硬校验 */
    private boolean workspaceMode = false;
    /** 改动前是否留 .bak.docx：XML params 配默认值，单次调用可用 backup 参数覆盖 */
    private boolean backup = false;
    /** 排版默认值：chinese = H1 居中 + 正文首行缩进 2 字符；plain = 不加任何对齐/缩进 */
    private String layout = "chinese";

    public TLWordJavaSkill() { super(); }
    public TLWordJavaSkill(String name) { super(name); }
    public TLWordJavaSkill(String name, TLObjectFactory factory) { super(name, factory); }

    @Override
    protected void setModuleParams() {
        if (params != null) {
            if (params.get("allowedRootPath") != null) allowedRootPath = params.get("allowedRootPath");
            if (params.get("workDir") != null) workDir = params.get("workDir");
            if (params.get("workspaceMode") != null)
                workspaceMode = Boolean.parseBoolean(params.get("workspaceMode"));
            if (params.get("backup") != null) backup = Boolean.parseBoolean(params.get("backup"));
            String rawLayout = params.get("layout");
            if (rawLayout == null || rawLayout.trim().isEmpty()) {
                layout = "chinese";                        // XML 未配/空 → 默认（与调用级"空串视为未传"同语义，不 WARN）
            } else {
                String lv = normalizeLayout(rawLayout);
                if (lv != null) {
                    layout = lv;
                } else {
                    // 配置错误不该让调用崩：回退默认值 chinese 并告警。
                    // 注意是"回退"不是"保持旧值"——setModuleParams 会被 reloadConfig/setParam 重入，
                    // 旧值可能是此前生效的 plain，保持不动会与 WARN 文案不符（评审实测）。
                    layout = "chinese";
                    try {
                        putLog("word skill: unknown layout \"" + rawLayout
                                + "\" in XML params, fallback to chinese", LogLevel.WARN);
                    } catch (Throwable ignored) {
                        // 告警路径不能反过来把链路搞崩（与 TLBaseSkill.effectiveSkillDescription 同款约定；
                        // 无工厂的自测环境里 putLog 会 NPE）
                    }
                }
            }
        }
        super.setModuleParams();

        if (skillName == null || skillName.isEmpty()) skillName = "word";
        if (skillDescription == null || skillDescription.isEmpty())
            skillDescription = "Read, create and modify Microsoft Word .docx documents. "
                    + "Actions: read (structured text with paragraph numbers and styles), outline "
                    + "(headings only — use this FIRST on a long document), tables, info, "
                    + "create/append (content is Markdown: # headings, - bullets, |a|b| tables, "
                    + "**bold**, --- page break), replace (find/replace, preserves formatting by "
                    + "default), format (set font/size/bold/italic/alignment/line spacing/"
                    + "first-line indent/space before/after on a paragraph range), "
                    + "copy_format (copy direct formatting from a source paragraph to a target range), "
                    + "set_page (page margins in cm), set_paragraph, "
                    + "insert_paragraph, delete_paragraph, set_table_cell, add_table_row, "
                    + "fill_template (replaces ${key}/{{key}} placeholders in body and tables). "
                    + "ONLY .docx is supported — .doc must be re-saved as .docx first. "
                    + "WORKFLOW: call outline or read first to get PARAGRAPH NUMBERS, then use "
                    + "those numbers with the modify actions — never guess. Paragraph numbers "
                    + "SHIFT after insert_paragraph/delete_paragraph, so re-read before the next "
                    + "edit. The writing actions (set_paragraph, insert_paragraph, set_table_cell, "
                    + "add_table_row) require an explicit text argument — never omit it. "
                    + "replace reports a skipped count when a paragraph cannot be edited in place "
                    + "without damage (hyperlinks, field codes, embedded breaks). Those paragraphs "
                    + "are LEFT UNTOUCHED - do not try to force them; tell the user which paragraph "
                    + "number could not be changed. "
                    + "CREATE/APPEND/INSERT apply a layout automatically: with layout=\"chinese\" "
                    + "level-1 headings are centered and body paragraphs get a 2-character "
                    + "first-line indent - do NOT add leading spaces or indent characters yourself. "
                    + "Pass layout=\"plain\" for English documents, poetry, or content where no "
                    + "formatting is wanted. For poetry or any line-per-paragraph content, pass "
                    + "lineMode=\"lines\" (default markdown joins consecutive lines into one paragraph). "
                    + "TO KEEP AN EXISTING DOCUMENT'S STYLE: read/outline first to get paragraph numbers, "
                    + "then pass bodyFormatFrom/headingFormatFrom (or matchFormatFrom) to append, or use "
                    + "copy_format on existing paragraphs — this copies direct formatting from a source "
                    + "paragraph instead of guessing font sizes/margins. Paragraph numbers are 0-based "
                    + "and refer to the document BEFORE the operation. copy_format/format do not change "
                    + "text and do not copy pStyle/numbering/section properties. Use python-docx only "
                    + "for unsupported complex content (fields, headers/footers, columns, arbitrary XML). ";

        if (parameterSchema == null || parameterSchema.isEmpty()) {
            parameterSchema = new LinkedHashMap<>();
            parameterSchema.put("action", prop("string",
                    "read(from?,to?) | outline | tables(index?) | info | create(path,content,overwrite?) | "
                    + "append(path,content,bodyFormatFrom?,headingFormatFrom?,matchFormatFrom?) | "
                    + "replace(path,find,replace,index?,mode?) | format(path,from,to,"
                    + "fontName?,fontSize?,bold?,italic?,alignment?,lineSpacing?,"
                    + "firstLineIndentChars?,spaceBefore?,spaceAfter?) | "
                    + "copy_format(path,source,from,to) | set_page(path,"
                    + "marginTop?,marginBottom?,marginLeft?,marginRight?) | "
                    + "set_paragraph(path,index,text) | insert_paragraph(path,index,text,style?,position?,matchFormatFrom?) | "
                    + "delete_paragraph(path,index) | set_table_cell(path,table,row,col,text) | "
                    + "add_table_row(path,table,values?) | fill_template(path,data,output?)", true));
            // workspaceMode 在 params 解析后已确定：schema 只建一次，描述必须按生效模式给出
            parameterSchema.put("path", prop("string", pathDescription()));
            parameterSchema.put("content", prop("string", "Markdown content for create/append"));
            parameterSchema.put("find", prop("string", "Text to find (literal) for replace"));
            parameterSchema.put("replace", prop("string", "Replacement text"));
            parameterSchema.put("index", prop("number", "Paragraph number from read/outline; for `tables` = table number (-1 = all)"));
            parameterSchema.put("mode", prop("string", "replace mode: preserve (default, keeps formatting) | rewrite"));
            parameterSchema.put("text", prop("string", "Text for set_paragraph / insert_paragraph / set_table_cell"));
            parameterSchema.put("style", prop("string", "Paragraph style for insert_paragraph, e.g. Heading1"));
            parameterSchema.put("position", prop("string", "insert_paragraph: before (default) | after"));
            parameterSchema.put("table", prop("number", "Table number from read/tables"));
            parameterSchema.put("row", prop("number", "0-based row index"));
            parameterSchema.put("col", prop("number", "0-based column index"));
            parameterSchema.put("values", prop("string", "Comma-separated cell values for add_table_row"));
            parameterSchema.put("data", prop("object", "Key→value map for fill_template placeholders"));
            parameterSchema.put("output", prop("string", "fill_template output path (default: overwrite input)"));
            parameterSchema.put("overwrite", prop("boolean", "create: allow overwriting an existing file"));
            parameterSchema.put("lineMode", prop("string", "create/append: markdown (default; consecutive lines join one paragraph) | lines (each non-empty line becomes its own paragraph; use for poetry/line-per-paragraph content)"));
            parameterSchema.put("backup", prop("boolean", "write a .bak.docx before modifying (default from config)"));
            parameterSchema.put("from", prop("number", "read: first paragraph number (default 0); format/copy_format: first target paragraph (0-based)"));
            parameterSchema.put("to", prop("number", "read: last paragraph number (-1 = end); format/copy_format: last target paragraph (default: from)"));
            parameterSchema.put("source", prop("number", "copy_format: source paragraph number (0-based)"));
            parameterSchema.put("matchFormatFrom", prop("number", "append/insert_paragraph: copy formatting from this paragraph (0-based, document state before the operation)"));
            parameterSchema.put("bodyFormatFrom", prop("number", "append: body/list paragraphs copy formatting from this paragraph (0-based)"));
            parameterSchema.put("headingFormatFrom", prop("number", "append: heading blocks copy formatting from this paragraph (0-based)"));
            parameterSchema.put("fontName", prop("string", "format: font name applied to ascii/hAnsi/eastAsia/cs (e.g. 宋体)"));
            parameterSchema.put("fontSize", prop("number", "format: font size in points"));
            parameterSchema.put("bold", prop("boolean", "format: bold"));
            parameterSchema.put("italic", prop("boolean", "format: italic"));
            parameterSchema.put("alignment", prop("string", "format: left | center | right | justify"));
            parameterSchema.put("lineSpacing", prop("number", "format: line spacing multiplier (e.g. 1.5)"));
            parameterSchema.put("firstLineIndentChars", prop("number", "format: first-line indent in characters (0 = clear)"));
            parameterSchema.put("spaceBefore", prop("number", "format: space before paragraph in points"));
            parameterSchema.put("spaceAfter", prop("number", "format: space after paragraph in points"));
            parameterSchema.put("marginTop", prop("number", "set_page: top margin in cm"));
            parameterSchema.put("marginBottom", prop("number", "set_page: bottom margin in cm"));
            parameterSchema.put("marginLeft", prop("number", "set_page: left margin in cm"));
            parameterSchema.put("marginRight", prop("number", "set_page: right margin in cm"));
        }

        // path 描述随 workspaceMode 变化：parameterSchema 只在首建，而 setModuleParams 会被
        // setParam/reloadConfig 重入——每次重入刷新，否则运行期改配置后模型看到的路径语义
        // （裸名/相对/绝对各自落到哪）与实际相反。
        parameterSchema.put("path", prop("string", pathDescription()));

        // layout 描述里插了动态默认值（Current default: <layout>）：parameterSchema 只在首建，
        // 而 setModuleParams 会被 setParam/reloadConfig 重入——每次重入刷新这一条，
        // 否则运行期改配置后模型看到的默认值提示与实际相反（对抗性评审 M1 实测）。
        parameterSchema.put("layout", prop("string", "Document layout: chinese = H1 headings "
                + "centered + 2-character first-line indent on body paragraphs; plain = no "
                + "alignment/indent added (use for English documents, poetry, code blocks, or "
                + "inserting into a document you did not create). Current default: " + layout));
    }

    /** path 参数描述：随 workspaceMode 变化（schema 只首建，setModuleParams 可重入，每次刷新） */
    private String pathDescription() {
        return workspaceMode
                ? "File path: bare name or relative → current user workspace; absolute paths allowed (outside workspace requires approval)"
                : "File path: bare name → work dir; relative → allowed root; absolute must be inside allowed root";
    }

    private Map<String, Object> prop(String type, String desc) { return prop(type, desc, false); }

    private Map<String, Object> prop(String type, String desc, boolean required) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("description", desc);
        if (required) m.put("required", true);
        return m;
    }

    @Override
    @SuppressWarnings("unchecked")
    protected TLMsg execute(Object fromWho, TLMsg msg) {
        Map<String, Object> input = (Map<String, Object>) msg.getMapParam(AI_P_SKILLINPUT, new LinkedHashMap<>());
        if (input.isEmpty()) {
            input = new LinkedHashMap<>();
            for (String k : new String[]{"action", "path", "content", "find", "replace", "index",
                    "mode", "text", "style", "position", "table", "row", "col", "values", "data",
                    "output", "overwrite", "lineMode", "from", "to", "backup", "layout",
                    "source", "matchFormatFrom", "bodyFormatFrom", "headingFormatFrom",
                    "fontName", "fontSize", "bold", "italic", "alignment", "lineSpacing",
                    "firstLineIndentChars", "spaceBefore", "spaceAfter",
                    "marginTop", "marginBottom", "marginLeft", "marginRight"}) {
                if (msg.containsParam(k)) input.put(k, msg.getParam(k));
            }
        }
        String action = input.get("action") != null ? String.valueOf(input.get("action")) : "";
        if (action.isEmpty())
            return createMsg().setParam(RESULT, false).setParam(AI_P_SKILLOUTPUT,
                    "Error: action is required");

        boolean chineseLayout;
        try {
            chineseLayout = resolveLayout(input);
        } catch (IllegalArgumentException e) {
            // 参数错误是"模型的锅"：与引擎层 Result.fail 同口径，干净回执、不落 WARN 日志，
            // 模型读得到就能自纠。若走下面通用 catch 会先 putLog——无工厂的自测环境还会 NPE。
            return createMsg().setParam(RESULT, false).setParam(AI_P_SKILLOUTPUT,
                    "{\"ok\":false,\"error\":\"" + esc(e.getMessage()) + "\"}");
        }

        try {
            // ensureEngine 在 try 内：classpath 手接线缺失时引擎构造抛的是 LinkageError，
            // 框架工具执行器不兜 Error——放 try 外工具结果会凭空消失（与 browser-java/desktop-java 同款防护）
            JavaWordEngine eng = ensureEngine(msg, input, chineseLayout);
            String lowerAction = action.toLowerCase();
            // 同一 .docx 的操作串行化：模型常在同一批并行发多个 format/append 写同一文件，
            // 而 word 技能是"读整本→改→重写整本"，并发会撞 Windows 文件锁（IOException: file is locked）
            // 或互相覆盖丢修改。按引擎解析后的规范路径加进程内文件锁，不同文件仍可并行。
            List<String> lockKeys = eng.lockKeys(lowerAction, input);
            List<HeldWordLock> held = new ArrayList<>(lockKeys.size());
            try {
                for (String key : lockKeys) held.add(acquireWordLock(key));
                JavaWordEngine.Result r = eng.execute(lowerAction, input);
                if (r.textMode)
                    return createMsg().setParam(RESULT, r.ok).setParam(AI_P_SKILLOUTPUT, r.text);
                return createMsg().setParam(RESULT, r.ok).setParam(AI_P_SKILLOUTPUT, GSON.toJson(r.json));
            } finally {
                for (int i = held.size() - 1; i >= 0; i--)
                    releaseWordLock(held.get(i));
            }
        } catch (Exception e) {
            putLog("Word action failed: " + e, LogLevel.WARN);
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "{\"ok\":false,\"error\":\"" + esc(String.valueOf(e)) + "\"}");
        } catch (LinkageError e) {
            putLog("Word action failed (linkage): " + e, LogLevel.WARN);
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "{\"ok\":false,\"error\":\"missing classes (POI not on classpath?): "
                            + esc(String.valueOf(e)) + "\"}");
        }
    }

    /** 单次调用 layout 覆盖 XML 默认；空/空白视为未传；非法值抛（execute 转成 JSON 错误）。
     *  对所有 action（含 read/info）都校验：非法值一律 fail-fast，宁可让模型自纠，不静默忽略。 */
    private boolean resolveLayout(Map<String, Object> input) {
        Object v = (input == null) ? null : input.get("layout");
        String s = (v == null) ? null : String.valueOf(v).trim();
        if (s == null || s.isEmpty()) return !"plain".equals(layout);
        String n = normalizeLayout(s);
        if (n == null)
            throw new IllegalArgumentException(
                    "unknown layout: \"" + s + "\" (expected chinese | plain)");
        return "chinese".equals(n);
    }

    /** 归一化 layout 取值（大小写不敏感、去空白）；null = 非法 */
    static String normalizeLayout(String v) {
        if (v == null) return null;
        String s = v.trim().toLowerCase(java.util.Locale.ROOT);
        if (s.equals("chinese")) return "chinese";
        if (s.equals("plain")) return "plain";
        return null;
    }

    /** 每用户独立工作目录。userId 只信 systemArgs（执行器注入），args 仅作命令/测试路径兜底，
     *  sessionId 最后兜底。工具执行器已用 sanitizeIdentityArgs 净化 LLM 参数；这里再保证
     *  "模型可控参数不能覆盖执行身份"（2026-10-22 越权评估）。
     *  backup 同理：XML 配默认值，单次调用显式传 backup 时以调用为准（传了就用传的，含 false）。
     *  chineseLayout 由 execute 解析后传入（不在本方法内解析）：校验要能在主 try 之前抛出、
     *  被局部 catch 转成干净 JSON 回执，见 execute。 */
    private JavaWordEngine ensureEngine(TLMsg msg, Map<String, Object> input, boolean chineseLayout) {
        JavaWordEngine.Config cfg = new JavaWordEngine.Config();
        if (workspaceMode) {
            // 每用户 workspace：allowedRoot 与 workDir 同一个根，裸名/相对路径都落用户区内。
            // 绝对路径不再在这里硬拒（allowOutsideRoot）——越界由执行器路径守卫判定（跨用户硬拒、
            // 其余走审批）。workspace 目录按需创建；建不出来不在这里报错，真正写文件时会给出准确错误。
            Path ws = TLUserWorkspace.ensureUserRoot(msg);
            cfg.allowedRoot = ws;
            cfg.workDir = ws;
            cfg.allowOutsideRoot = true;
        } else {
            cfg.allowedRoot = Paths.get(allowedRootPath);
            Object sysUser = msg.getSystemParam(AI_P_USERID, null);
            String userId = (sysUser != null && !String.valueOf(sysUser).isEmpty())
                    ? String.valueOf(sysUser) : msg.getStringParam(AI_P_USERID, null);
            if (userId == null || userId.isEmpty()) {
                userId = String.valueOf(msg.getSystemParam(AI_P_SESSIONID, "default"));
            }
            cfg.workDir = Paths.get(workDir).resolve(userId);
        }
        cfg.chineseLayout = chineseLayout;
        cfg.backup = (input != null && input.containsKey("backup"))
                ? Boolean.parseBoolean(String.valueOf(input.get("backup")))
                : backup;
        return new JavaWordEngine(cfg);
    }

    /** 手拼 JSON 字符串转义：反斜杠、引号、换行/制表及所有 <0x20 控制字符（否则回执 JSON 结构被破坏） */
    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '"': sb.append("\\\""); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.toString();
    }

    // ================= 同文件操作串行化 =================

    private static final class WordFileLockEntry {
        final ReentrantLock lock = new ReentrantLock(true);
        int refs;
    }

    private static final class HeldWordLock {
        final String key;
        final WordFileLockEntry entry;
        HeldWordLock(String key, WordFileLockEntry entry) {
            this.key = key;
            this.entry = entry;
        }
    }

    private static final ConcurrentHashMap<String, WordFileLockEntry> WORD_FILE_LOCKS = new ConcurrentHashMap<>();

    private static HeldWordLock acquireWordLock(String key) {
        WordFileLockEntry entry;
        synchronized (WORD_FILE_LOCKS) {
            entry = WORD_FILE_LOCKS.get(key);
            if (entry == null) {
                entry = new WordFileLockEntry();
                WORD_FILE_LOCKS.put(key, entry);
            }
            entry.refs++;
        }
        entry.lock.lock();
        return new HeldWordLock(key, entry);
    }

    private static void releaseWordLock(HeldWordLock held) {
        if (held == null)
            return;
        held.entry.lock.unlock();
        synchronized (WORD_FILE_LOCKS) {
            if (--held.entry.refs == 0)
                WORD_FILE_LOCKS.remove(held.key, held.entry);
        }
    }

    /** 与 browser-java/desktop-java 同款：base64 的 "=" 不能被 HTML 转义 */
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
}
