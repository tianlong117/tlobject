package cn.tianlong.tlobject.aiagent.word;

import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Word .docx 引擎（纯 POI，不依赖框架）。
 * 技能壳 TLWordJavaSkill 负责把消息翻成 (action, input)，本类只做文档操作。
 *
 * 两类动作、两种回执：
 *   读（read/outline/tables）→ Result.text（textMode=true，原文交给技能壳直出）；
 *   写（其余）→ JSON 回执 map（ok/action/path/bytes，replace 系另带 replaced/skipped）。
 *
 * 路径规则：裸文件名（不含 / 与 \）落 workDir；含分隔符的相对路径按 allowedRoot 解析；
 * 绝对路径原样使用。默认越出 allowedRoot 一律报错（不像旧 fileOperationSkill 那样悄悄改投
 * 裸名——那不可预测）；{@link Config#allowOutsideRoot}=true 时跳过该判定，越界交给调用方的
 * 路径守卫（workspaceMode 用：绝对路径经审批，不再在这里硬拒）。
 * 扩展名白名单只有 .docx，.doc/.docm 等给出明确提示。
 *
 * 创建日期：2026/10/07 作者:tianlong
 */
public class JavaWordEngine {

    public static class Config {
        public Path allowedRoot;
        public Path workDir;
        /** true = 不做 startsWith(allowedRoot) 拒绝（绝对/相对越界路径原样使用，交给外部路径守卫） */
        public boolean allowOutsideRoot = false;
        public boolean backup;            // 改动前是否留 .bak.docx（默认关，原子写已够安全）
        /** 中文排版（layout="chinese"，默认）：H1 居中 + 正文段落首行缩进 2 字符；false = plain */
        public boolean chineseLayout = true;
    }

    public static class Result {
        public boolean ok;
        public boolean textMode;          // true=读类，输出原始文本
        public String text;
        public Map<String, Object> json = new LinkedHashMap<>();

        public static Result text(String t) {
            Result r = new Result();
            r.ok = true; r.textMode = true; r.text = t;
            return r;
        }
        public static Result fail(String msg) {
            Result r = new Result();
            r.ok = false;
            r.json.put("ok", false);
            r.json.put("error", msg);
            return r;
        }
    }

    private final Config cfg;

    public JavaWordEngine(Config cfg) { this.cfg = cfg; }

    // ================= 分发 =================

    public Result execute(String action, Map<String, Object> input) {
        try {
            switch (action) {
                case "read":  return doRead(input);
                case "outline": return doText(input, "outline");
                case "tables":  return doText(input, "tables");
                case "info":    return doInfo(input);
                case "create":  return doCreate(input);
                case "append":  return doAppend(input);
                case "replace": return doReplace(input);
                case "set_paragraph":    return doSetParagraph(input);
                case "insert_paragraph": return doInsertParagraph(input);
                case "delete_paragraph": return doDeleteParagraph(input);
                case "set_table_cell":   return doSetTableCell(input);
                case "add_table_row":    return doAddTableRow(input);
                case "fill_template":    return doFillTemplate(input);
                case "format":           return doFormat(input);
                case "copy_format":      return doCopyFormat(input);
                case "set_page":         return doSetPage(input);
                default: return Result.fail("unknown action: " + action);
            }
        } catch (Exception e) {
            // 越界/校验失败/文件锁……一律翻成带类型的错误文案：模型读得到，就能自己改（例如换段落号）
            return Result.fail(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    // ================= 路径安全 =================

    private Path resolve(String raw, boolean mustExist) throws IOException {
        if (raw == null || raw.trim().isEmpty()) throw new IOException("path is required");
        String s = raw.trim();
        boolean bare = s.indexOf('/') < 0 && s.indexOf('\\') < 0;
        boolean absoluteInput = java.nio.file.Paths.get(s).isAbsolute();
        // Path.resolve(绝对路径) 原样返回绝对路径，故绝对路径不需要单独分支
        Path p = bare ? cfg.workDir.resolve(s) : cfg.allowedRoot.resolve(s);
        p = p.normalize().toAbsolutePath();
        Path rootAbs = cfg.allowedRoot.toAbsolutePath().normalize();
        // M-U10：相对路径即使 allowOutsideRoot=true（workspaceMode）也必须在 allowedRoot 内——
        // 只有绝对路径才放行给外部路径守卫/审批（旧实现 workspaceMode 下 ../ 相对越界完全不校验）
        if ((!cfg.allowOutsideRoot || !absoluteInput) && !p.startsWith(rootAbs))
            throw new IOException("path outside allowed root (" + cfg.allowedRoot + "): " + raw);
        String lower = p.getFileName().toString().toLowerCase();
        if (!lower.endsWith(".docx"))
            throw new IOException("only .docx is supported: " + p.getFileName()
                    + (lower.endsWith(".doc") ? " — please save as .docx first" : ""));
        if (mustExist && !Files.isRegularFile(p))
            throw new IOException("file not found: " + p);
        return p;
    }

    /**
     * 技能壳用于同文件串行化的锁键：按引擎同一套路径规则解析成规范绝对路径
     * （裸名/相对/绝对、正反斜杠都落到同一个 key；Windows 大小写不敏感统一小写）。
     * fill_template 同时涉及输入 path 与输出 output，两个 key 都返回并按字典序排序，
     * 多线程按固定顺序加锁避免死锁。
     */
    public List<String> lockKeys(String action, Map<String, Object> input) {
        Set<String> keys = new LinkedHashSet<>();
        addLockKey(keys, od(input, "path"));
        if ("fill_template".equals(action))
            addLockKey(keys, od(input, "output"));
        List<String> list = new ArrayList<>(keys);
        if (list.size() > 1)
            Collections.sort(list);
        return list;
    }

    private void addLockKey(Set<String> keys, String raw) {
        if (raw == null || raw.trim().isEmpty())
            return;
        String key;
        try {
            key = resolve(raw, false).toString();
        } catch (Exception e) {
            try {
                key = Paths.get(raw.trim()).toAbsolutePath().normalize().toString();
            } catch (Exception ignored) {
                key = raw.trim();
            }
        }
        if (isWindows())
            key = key.toLowerCase(Locale.ROOT);
        keys.add(key);
    }

    private static Boolean windowsFlag;
    private static synchronized boolean isWindows() {
        if (windowsFlag == null)
            windowsFlag = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        return windowsFlag;
    }

    private static String od(Map<String, Object> in, String k) {
        Object v = in.get(k);
        return v == null ? null : String.valueOf(v);
    }

    private static int oi(Map<String, Object> in, String k, int def) {
        Object v = in.get(k);
        if (v == null) return def;
        if (v instanceof Number) return ((Number) v).intValue();
        try { return Integer.parseInt(String.valueOf(v).trim()); } catch (Exception e) { return def; }
    }

    /** 取必填文本参数。缺 key 视为调用错误——静默按空串处理会毁掉段落/单元格内容。
     *  显式传空串是允许的（清空是合法意图）。
     *  取值一律经 {@link #toDocString}：JSON 整数到这里已是 Double，String.valueOf 会写出 "100.0"。 */
    private static String requiredText(Map<String, Object> in) {
        if (!in.containsKey("text") || in.get("text") == null)
            throw new IllegalArgumentException(
                    "text is required (to clear the paragraph, pass text=\"\")");
        return toDocString(in.get("text"));
    }

    /**
     * 把入参值转成写入文档的字符串。
     *
     * 坑：provider 用 gson.fromJson(args, Map.class) 解析工具参数，JSON 整数一律变 Double，
     * 直接 String.valueOf 会往文档里写出 "100.0"。整值必须还原成 "100"。
     * 凡"会进文档"的入参一律经此：text / replace / values / data / content（少一处就是一条漏网）。
     */
    static String toDocString(Object v) {
        if (v == null) return "";
        if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) return String.valueOf(d);
            if (d == Math.rint(d) && Math.abs(d) < 1e15) return String.valueOf((long) d);
            return java.math.BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
        }
        return String.valueOf(v);
    }

    // ================= 读类动作 =================

    private Result doRead(Map<String, Object> in) throws IOException {
        Path p = resolve(od(in, "path"), true);
        try (XWPFDocument doc = open(p)) {
            return Result.text(WordTextExtractor.read(doc, oi(in, "from", 0), oi(in, "to", -1)));
        }
    }

    private Result doText(Map<String, Object> in, String kind) throws IOException {
        Path p = resolve(od(in, "path"), true);
        try (XWPFDocument doc = open(p)) {
            if ("outline".equals(kind)) return Result.text(WordTextExtractor.outline(doc));
            return Result.text(WordTextExtractor.tables(doc, oi(in, "index", -1)));
        }
    }

    private Result doInfo(Map<String, Object> in) throws IOException {
        Path p = resolve(od(in, "path"), true);
        try (XWPFDocument doc = open(p)) {
            Result r = new Result();
            r.ok = true;
            r.json.putAll(WordTextExtractor.info(doc));
            r.json.put("ok", true);
            r.json.put("path", p.toString());
            return r;
        }
    }

    // ================= 写类动作 =================

    private Result doCreate(Map<String, Object> in) throws IOException {
        Path p = resolve(od(in, "path"), false);
        boolean overwrite = Boolean.parseBoolean(String.valueOf(in.getOrDefault("overwrite", "false")));
        if (Files.exists(p) && !overwrite)
            return Result.fail("file exists (pass overwrite=true): " + p);
        Files.createDirectories(p.getParent());
        String content = toDocString(in.getOrDefault("content", ""));
        try (XWPFDocument doc = new XWPFDocument()) {
            WordMarkdownWriter.writeBlocks(doc,
                    WordMarkdown.parse(content, linesMode(in)), cfg.chineseLayout);
            save(doc, p);
        }
        return receipt("create", p, null);
    }

    private Result doAppend(Map<String, Object> in) throws IOException {
        Path p = resolve(od(in, "path"), true);
        String content = toDocString(in.getOrDefault("content", ""));
        try (XWPFDocument doc = open(p)) {
            // 格式来源段号指“操作前”的文档状态：先解析/校验，再写入
            XWPFParagraph bodySrc = null, headSrc = null;
            List<XWPFParagraph> ps = doc.getParagraphs();
            if (in.containsKey("bodyFormatFrom"))
                bodySrc = WordFormatter.paragraphAt(ps, requiredIndex(in, "bodyFormatFrom", ps.size()));
            if (in.containsKey("headingFormatFrom"))
                headSrc = WordFormatter.paragraphAt(ps, requiredIndex(in, "headingFormatFrom", ps.size()));
            if (in.containsKey("matchFormatFrom")) {
                XWPFParagraph any = WordFormatter.paragraphAt(ps,
                        requiredIndex(in, "matchFormatFrom", ps.size()));
                if (bodySrc == null) bodySrc = any;
                if (headSrc == null) headSrc = any;
            }
            WordMarkdownWriter.writeBlocks(doc,
                    WordMarkdown.parse(content, linesMode(in)), cfg.chineseLayout,
                    bodySrc, headSrc);
            save(doc, p);
        }
        return receipt("append", p, null);
    }

    /**
     * create/append 的换行语义：markdown（默认，同段连续行用空格接）|
     * lines（每个非空行独立成段，诗歌/逐行内容用）。非法值 fail-fast 回喂模型自纠。
     */
    private boolean linesMode(Map<String, Object> in) {
        Object v = in.get("lineMode");
        if (v == null) return false;
        String s = String.valueOf(v).trim().toLowerCase(java.util.Locale.ROOT);
        if (s.isEmpty() || "markdown".equals(s)) return false;
        if ("lines".equals(s)) return true;
        throw new IllegalArgumentException(
                "unknown lineMode: \"" + v + "\" (expected markdown | lines)");
    }

    private Result doReplace(Map<String, Object> in) throws IOException {
        Path p = resolve(od(in, "path"), true);
        String find = od(in, "find");
        if (find == null || find.isEmpty()) return Result.fail("find is required");
        // replace 是必填 key：getOrDefault("replace","") 会把"模型漏参数"和"显式删掉这段文字"
        // 当成同一件事——实测漏参数时 {"ok":true,"replaced":1} 而匹配处已被删空（F2 同类）。
        // 显式传空串仍然合法（删除是正常意图）。
        if (!in.containsKey("replace") || in.get("replace") == null)
            return Result.fail("replace is required (to delete the match, pass replace=\"\")");
        String repl = toDocString(in.get("replace"));
        try (XWPFDocument doc = open(p)) {
            WordTextEditor.ReplaceReport rep = WordTextEditor.replaceInDocument(
                    doc, find, repl, oi(in, "index", -1),
                    od(in, "mode") == null ? "preserve" : od(in, "mode"));
            if (rep.replaced == 0 && rep.skipped == 0)
                return Result.fail("no match for: " + find);
            save(doc, p);
            return receipt("replace", p, rep);
        }
    }

    private Result doSetParagraph(Map<String, Object> in) throws IOException {
        Path p = resolve(od(in, "path"), true);
        try (XWPFDocument doc = open(p)) {
            WordTextEditor.setParagraphText(doc, oi(in, "index", -1),
                    requiredText(in));
            save(doc, p);
        }
        return receipt("set_paragraph", p, null);
    }

    private Result doInsertParagraph(Map<String, Object> in) throws IOException {
        Path p = resolve(od(in, "path"), true);
        boolean before = !"after".equalsIgnoreCase(String.valueOf(in.getOrDefault("position", "before")));
        try (XWPFDocument doc = open(p)) {
            int index = oi(in, "index", -1);
            XWPFParagraph src = null;
            if (in.containsKey("matchFormatFrom")) {
                List<XWPFParagraph> ps0 = doc.getParagraphs();
                src = WordFormatter.paragraphAt(ps0,
                        requiredIndex(in, "matchFormatFrom", ps0.size()));
            }
            WordTextEditor.insertParagraph(doc, index,
                    requiredText(in), od(in, "style"), before, cfg.chineseLayout);
            if (src != null) {
                List<XWPFParagraph> ps = doc.getParagraphs();
                int newIdx = before ? index : index + 1;
                if (newIdx >= 0 && newIdx < ps.size())
                    WordFormatter.copyFormat(src, ps.get(newIdx));
            }
            save(doc, p);
        }
        return receipt("insert_paragraph", p, null);
    }

    // ================= 格式动作 =================

    private Result doFormat(Map<String, Object> in) throws IOException {
        Path p = resolve(od(in, "path"), true);
        WordFormatter.FormatSpec spec = WordFormatter.FormatSpec.from(in);
        if (!spec.any) return Result.fail("format: at least one format field is required");
        try (XWPFDocument doc = open(p)) {
            List<XWPFParagraph> ps = doc.getParagraphs();
            int from = requiredIndex(in, "from", ps.size());
            int to = in.containsKey("to") ? oi(in, "to", from) : from;
            WordFormatter.checkRange(from, to, ps.size());
            int runs = 0;
            for (int i = from; i <= to; i++) runs += WordFormatter.apply(ps.get(i), spec);
            save(doc, p);
            Result r = receipt("format", p, null);
            r.json.put("paragraphs", to - from + 1);
            r.json.put("runs", runs);
            return r;
        }
    }

    private Result doCopyFormat(Map<String, Object> in) throws IOException {
        Path p = resolve(od(in, "path"), true);
        try (XWPFDocument doc = open(p)) {
            List<XWPFParagraph> ps = doc.getParagraphs();
            int source = requiredIndex(in, "source", ps.size());
            int from = requiredIndex(in, "from", ps.size());
            int to = in.containsKey("to") ? oi(in, "to", from) : from;
            WordFormatter.checkRange(from, to, ps.size());
            XWPFParagraph src = WordFormatter.paragraphAt(ps, source);
            int runs = 0;
            for (int i = from; i <= to; i++) runs += WordFormatter.copyFormat(src, ps.get(i));
            save(doc, p);
            Result r = receipt("copy_format", p, null);
            r.json.put("source", source);
            r.json.put("paragraphs", to - from + 1);
            r.json.put("runs", runs);
            return r;
        }
    }

    private Result doSetPage(Map<String, Object> in) throws IOException {
        Path p = resolve(od(in, "path"), true);
        Double top = optionalCm(in, "marginTop");
        Double bottom = optionalCm(in, "marginBottom");
        Double left = optionalCm(in, "marginLeft");
        Double right = optionalCm(in, "marginRight");
        if (top == null && bottom == null && left == null && right == null)
            return Result.fail("set_page: at least one margin is required");
        try (XWPFDocument doc = open(p)) {
            WordFormatter.setMargins(doc, top, bottom, left, right);
            save(doc, p);
            Result r = receipt("set_page", p, null);
            Map<String, Object> margins = new LinkedHashMap<>();
            if (top != null) margins.put("top", WordFormatter.cmToTwips(top));
            if (bottom != null) margins.put("bottom", WordFormatter.cmToTwips(bottom));
            if (left != null) margins.put("left", WordFormatter.cmToTwips(left));
            if (right != null) margins.put("right", WordFormatter.cmToTwips(right));
            r.json.put("margins", margins);
            return r;
        }
    }

    private static Double optionalCm(Map<String, Object> in, String key) {
        if (!in.containsKey(key) || in.get(key) == null) return null;
        try { return Double.parseDouble(String.valueOf(in.get(key)).trim()); }
        catch (Exception e) {
            throw new IllegalArgumentException(key + " must be a number (cm)");
        }
    }

    /** 必填段落号（0 基）；缺 key/负数一律在写盘前失败。 */
    private static int requiredIndex(Map<String, Object> in, String key, int size) {
        if (!in.containsKey(key) || in.get(key) == null)
            throw new IllegalArgumentException(key + " is required (0-based paragraph number)");
        int idx = oi(in, key, -1);
        if (idx < 0) throw new IllegalArgumentException(key + " must be >= 0");
        return idx;
    }

    private Result doDeleteParagraph(Map<String, Object> in) throws IOException {
        Path p = resolve(od(in, "path"), true);
        try (XWPFDocument doc = open(p)) {
            WordTextEditor.deleteParagraph(doc, oi(in, "index", -1));
            save(doc, p);
        }
        return receipt("delete_paragraph", p, null);
    }

    private Result doSetTableCell(Map<String, Object> in) throws IOException {
        Path p = resolve(od(in, "path"), true);
        try (XWPFDocument doc = open(p)) {
            WordTextEditor.setTableCell(doc, oi(in, "table", -1), oi(in, "row", -1),
                    oi(in, "col", -1), requiredText(in));
            save(doc, p);
        }
        return receipt("set_table_cell", p, null);
    }

    private Result doAddTableRow(Map<String, Object> in) throws IOException {
        Path p = resolve(od(in, "path"), true);
        Object v = in.get("values");
        String[] vals = null;
        if (v instanceof List) {
            List<?> l = (List<?>) v;
            vals = new String[l.size()];
            for (int i = 0; i < l.size(); i++) vals[i] = toDocString(l.get(i));
        } else if (v != null && !String.valueOf(v).trim().isEmpty()) {
            vals = String.valueOf(v).split(",", -1);
        }
        try (XWPFDocument doc = open(p)) {
            WordTextEditor.addTableRow(doc, oi(in, "table", -1), vals);
            save(doc, p);
        }
        return receipt("add_table_row", p, null);
    }

    @SuppressWarnings("unchecked")
    private Result doFillTemplate(Map<String, Object> in) throws IOException {
        Path src = resolve(od(in, "path"), true);
        Path dst = od(in, "output") == null ? src : resolve(od(in, "output"), false);
        Map<String, String> data = new LinkedHashMap<>();
        Object raw = in.get("data");
        // M-U11：data 缺失/类型错误必须明确报错，不能静默按空数据重写文件返回假阳性 ok=true
        if (raw == null) throw new IOException("data is required (key-value map for placeholders)");
        if (!(raw instanceof Map)) throw new IOException("data must be a JSON object (key-value map)");
        for (Map.Entry<String, Object> e : ((Map<String, Object>) raw).entrySet())
            data.put(e.getKey(), toDocString(e.getValue()));
        try (XWPFDocument doc = open(src)) {
            WordTextEditor.ReplaceReport rep = WordTextEditor.fillTemplate(doc, data);
            save(doc, dst);
            return receipt("fill_template", dst, rep);
        }
    }

    // ================= 文件生命周期 =================

    /** 单文档读取上限：整文件读入内存 + POI 解析会放大数倍，超限直接拒绝防 OOM */
    private static final long MAX_DOC_BYTES = 100L * 1024 * 1024;

    private XWPFDocument open(Path p) throws IOException {
        long size = Files.size(p);
        if (size > MAX_DOC_BYTES) {
            throw new IOException("document too large (" + size + " bytes, limit "
                    + MAX_DOC_BYTES + "): " + p);
        }
        try {
            return new XWPFDocument(new ByteArrayInputStream(Files.readAllBytes(p)));
        } catch (org.apache.poi.openxml4j.exceptions.NotOfficeXmlFileException e) {
            throw new IOException("not a .docx file (corrupt, or a .doc renamed?): " + p);
        } catch (org.apache.poi.ooxml.POIXMLException e) {
            throw new IOException("document is corrupt: " + p + " (" + e.getMessage() + ")");
        }
    }

    /** 原子写：先写 .tmp 再 move，保证要么改成功要么原文件不动 */
    private void save(XWPFDocument doc, Path p) throws IOException {
        Path tmp = p.resolveSibling(p.getFileName() + ".tmp");
        try {
            if (cfg.backup && Files.isRegularFile(p)) {
                String n = p.getFileName().toString();
                Path bak = p.resolveSibling(n.substring(0, n.length() - 5) + ".bak.docx");
                Files.copy(p, bak, StandardCopyOption.REPLACE_EXISTING);
            }
            try (OutputStream o = Files.newOutputStream(tmp)) { doc.write(o); }
            try {
                Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (FileSystemException e) {
            // Word 打开着文件时持有写锁（共享冲突/拒绝访问）；其他 FileSystemException（磁盘满/
            // 路径过长/只读介质）不能一律报成"被 Word 锁定"，否则模型/用户按错误方向排查
            String emsg = e.getMessage() == null ? "" : e.getMessage();
            String lower = emsg.toLowerCase(java.util.Locale.ROOT);
            boolean likelyLocked = lower.contains("being used by another process")
                    || lower.contains("used by another process")
                    || lower.contains("sharing violation")
                    || (e instanceof java.nio.file.AccessDeniedException
                        && System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win"));
            if (likelyLocked) {
                throw new IOException("cannot write " + p + " — the file is locked (is it open in Word?), "
                        + "please close it and retry");
            }
            throw new IOException("cannot write " + p + " — " + (emsg.isEmpty() ? e.getClass().getSimpleName() : emsg));
        } finally {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
        }
    }

    private Result receipt(String action, Path p, WordTextEditor.ReplaceReport rep) {
        Result r = new Result();
        r.ok = true;
        r.json.put("ok", true);
        r.json.put("action", action);
        r.json.put("path", p.toString());
        try { r.json.put("bytes", Files.size(p)); } catch (IOException ignored) {}
        if (rep != null) {
            r.json.put("replaced", rep.replaced);
            r.json.put("skipped", rep.skipped);
            if (!rep.skippedReasons.isEmpty()) r.json.put("skippedReasons", rep.skippedReasons);
        }
        return r;
    }
}
