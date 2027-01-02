package cn.tianlong.tlobject.aiagent;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 一轮对话的结构化文件变更归集器（后端权威判定，前端不再从文本猜文件）。
 *
 * <p>数据来源（按可靠度）：
 * <ol>
 *   <li>工具任务参数 + 成功结果（file_operation 的 write/edit/delete、word 写动作、MCP 写/删工具）；</li>
 *   <li>子 agent 作为工具返回的结构化 {@code files}/{@code deletedFiles}（executeAsTool 透传）；</li>
 *   <li>未知/脚本类工具的输出文本兜底解析（在服务端完成，前端只消费结构化字段）。</li>
 * </ol>
 *
 * <p>最终产出 {@link Report}：{@code files}（下载框可展示的生成文件）与 {@code deletedFiles}
 * （本轮已删除路径，用于过滤与行内下载链接跳过）。选择规则与原前端一致：
 * 仅用户 workspace 内、排除脚本/备份/_tmp/_build/通配符/uploads/输入图/已删除，
 * 终答点名文件优先、未点名回退全部候选。
 */
final class TLTurnFileTracker implements TLAiAgentParamString {

    /** 结构化字段名：历史消息 metadata / 工具结果 / 终态 JSON 共用 */
    static final String META_FILES = "files";
    static final String META_DELETED_FILES = "deletedFiles";

    private final LinkedHashMap<String, String> produced = new LinkedHashMap<>();
    private final LinkedHashMap<String, String> deleted = new LinkedHashMap<>();
    private final LinkedHashMap<String, String> inputs = new LinkedHashMap<>();

    static final class Report {
        final List<String> files;
        final List<String> deletedFiles;

        Report(List<String> files, List<String> deletedFiles) {
            this.files = files == null ? Collections.emptyList() : files;
            this.deletedFiles = deletedFiles == null ? Collections.emptyList() : deletedFiles;
        }

        static Report empty() {
            return new Report(Collections.emptyList(), Collections.emptyList());
        }
    }

    // ======================== 记录 ========================

    void recordBatch(List<TLToolExecutor.ToolTask> tasks,
                     List<TLToolExecutor.ToolResult> results, String userId) {
        if (results == null || results.isEmpty()) return;
        Map<String, TLToolExecutor.ToolTask> byId = new HashMap<>();
        if (tasks != null) {
            for (TLToolExecutor.ToolTask t : tasks) {
                if (t != null && t.toolCallId != null) byId.putIfAbsent(t.toolCallId, t);
            }
        }
        for (int i = 0; i < results.size(); i++) {
            TLToolExecutor.ToolResult r = results.get(i);
            if (!isSuccess(r)) continue;
            TLToolExecutor.ToolTask task = r.toolCallId != null ? byId.get(r.toolCallId) : null;
            if (task == null && tasks != null && i < tasks.size()) task = tasks.get(i);
            if (task == null) continue;
            recordTool(task, r, userId);
        }
    }

    /**
     * 记录异步工具终态事件带来的结构化文件报告（{@link TLAgentEvent} data 里的 files/deletedFiles）：
     * 与子 agent 透传的 files/deletedFiles 同口径（路径规范化后直接入账，报告时统一做边界/噪音过滤）。
     */
    void recordExternalFiles(List<String> files, List<String> deletedFiles) {
        if (files != null) {
            for (String p : files) {
                if (p != null && !p.trim().isEmpty()) addProduced(normAbs(p.trim()));
            }
        }
        if (deletedFiles != null) {
            for (String p : deletedFiles) {
                if (p != null && !p.trim().isEmpty()) addDeleted(normAbs(p.trim()));
            }
        }
    }

    private static boolean isSuccess(TLToolExecutor.ToolResult r) {
        if (r == null) return false;
        if (r.state != null && !"final".equals(r.state)) return false;
        return r.finalStatus == null || TOOL_STATUS_DONE.equals(r.finalStatus);
    }

    private void recordTool(TLToolExecutor.ToolTask task,
                            TLToolExecutor.ToolResult result, String userId) {
        String uid = usableUid(userId);
        // 子 agent 透传的结构化结果：直接采用，不再回退文本解析
        if (result.files != null || result.deletedFiles != null) {
            if (result.files != null) {
                for (String p : result.files) {
                    if (p != null && !p.trim().isEmpty()) addProduced(normAbs(p.trim()));
                }
            }
            if (result.deletedFiles != null) {
                for (String p : result.deletedFiles) {
                    if (p != null && !p.trim().isEmpty()) addDeleted(normAbs(p.trim()));
                }
            }
            return;
        }

        String fn = task.functionName != null && !task.functionName.isEmpty()
                ? task.functionName
                : (task.moduleName != null ? task.moduleName : "");
        Map<String, Object> args = task.args != null ? task.args : Collections.emptyMap();
        String output = result.output != null ? result.output : "";

        // 看图 / 工具声明给模型看的图片 → 输入文件，不进生成文件
        String declared = declaredImagePath(output);
        if (declared != null) {
            String p = resolvePathForWrite(declared, uid, false);
            if (p != null) addInput(p);
            return;
        }
        if ("view_image".equals(fn)) {
            String raw = str(args.get("path"));
            if (!raw.isEmpty()) {
                String p = resolvePathForWrite(raw, uid, false);
                if (p != null) addInput(p);
            }
            return;
        }

        if ("file_operation".equals(fn)) {
            recordFileOperation(args, output, uid);
            return;
        }
        if ("word".equals(fn)) {
            recordWord(args, output, uid);
            return;
        }
        if (MCP_CALLTOOL.equals(task.action) || (task.nativeName != null && !task.nativeName.isEmpty())) {
            String nativeName = task.nativeName != null && !task.nativeName.isEmpty()
                    ? task.nativeName : fn;
            if (recordMcp(nativeName, args, output, uid)) return;
        }
        // 未知/脚本类工具：服务端从输出文本兜底提取（前端不再做）
        parseOutputLines(output, uid);
    }

    private void recordFileOperation(Map<String, Object> args, String output, String uid) {
        String op = str(args.get("operation")).trim().toLowerCase(Locale.ROOT);
        if (op.isEmpty()) op = "read";
        if (!"write".equals(op) && !"edit".equals(op) && !"delete".equals(op)) return;
        String raw = null;
        if ("delete".equals(op)) {
            raw = extractAfterPrefix(output, "File deleted:");
        } else if ("write".equals(op)) {
            raw = extractAfterPrefix(output, "File written successfully:", " (", "；");
            if (raw == null) raw = extractAfterPrefix(output, "Edited:", "——");
        } else {
            raw = extractAfterPrefix(output, "Edited:", "——");
            if (raw == null) raw = extractAfterPrefix(output, "File written successfully:", " (", "；");
        }
        if (raw == null || raw.isEmpty()) raw = str(args.get("path"));
        String resolved = resolvePathForWrite(raw, uid, false);
        if (resolved == null) return;
        if ("delete".equals(op)) addDeleted(resolved);
        else addProduced(resolved);
    }

    private void recordWord(Map<String, Object> args, String output, String uid) {
        String action = str(args.get("action")).trim().toLowerCase(Locale.ROOT);
        if (action.isEmpty() || "read".equals(action) || "outline".equals(action)
                || "tables".equals(action) || "info".equals(action)) return;
        String path = null;
        String trimmed = output.trim();
        if (trimmed.startsWith("{")) {
            try {
                JsonObject jo = JsonParser.parseString(trimmed).getAsJsonObject();
                if (jo.has("ok") && jo.get("ok").isJsonPrimitive()
                        && !jo.get("ok").getAsBoolean()) return;
                if (jo.has("path") && !jo.get("path").isJsonNull()) path = jo.get("path").getAsString();
            } catch (Exception ignored) { }
        }
        if (path == null || path.isEmpty()) path = str(args.get("path"));
        String resolved = resolvePathForWrite(path, uid, false);
        if (resolved != null) addProduced(resolved);
    }

    /** @return true = 已知 MCP 工具语义已处理；false = 未知工具交给输出兜底 */
    private boolean recordMcp(String nativeName, Map<String, Object> args,
                              String output, String uid) {
        String ln = nativeName == null ? "" : nativeName.toLowerCase(Locale.ROOT);
        if (ln.isEmpty()) return false;
        boolean del = ln.contains("delete") || ln.contains("remove") || ln.contains("unlink");
        boolean move = ln.contains("move") || ln.contains("rename");
        boolean write = ln.contains("write") || ln.contains("edit") || ln.contains("create")
                || ln.contains("append") || ln.contains("save") || ln.contains("copy") || move;
        boolean readOnly = ln.contains("read") || ln.contains("list") || ln.contains("search")
                || ln.contains("get") || ln.contains("info") || ln.contains("exists")
                || ln.contains("directory") || ln.contains("tree") || ln.contains("allowed")
                || ln.contains("help");
        if (del) {
            String raw = str(args.get("path"));
            String resolved = resolvePathForWrite(raw, uid, false);
            if (resolved != null) addDeleted(resolved);
            return true;
        }
        if (move) {
            String dst = str(args.get("destination"));
            if (dst.isEmpty()) dst = str(args.get("path"));
            String resolvedDst = resolvePathForWrite(dst, uid, false);
            if (resolvedDst != null) addProduced(resolvedDst);
            String src = str(args.get("source"));
            if (src.isEmpty()) src = str(args.get("path"));
            String resolvedSrc = resolvePathForWrite(src, uid, false);
            if (resolvedSrc != null && !resolvedSrc.equals(resolvedDst)) addDeleted(resolvedSrc);
            return true;
        }
        if (write) {
            // filesystem MCP 输出形如 "Successfully wrote to <相对 MCP 根的路径>"
            String rel = extractAfterPrefix(output, "Successfully wrote to");
            String raw = rel != null && !rel.isEmpty() ? rel : str(args.get("path"));
            String resolved = resolvePathForWrite(raw, uid, rel != null);
            if (resolved != null) addProduced(resolved);
            return true;
        }
        return !readOnly;
    }

    // ======================== 路径与文本解析 ========================

    // 2026-12-28：路径前缀补 POSIX 绝对路径（/...）——Linux 上脚本输出/旧历史里的绝对路径
    // 以前匹配不到（只认盘符与 workspace/ 相对路径）；负向后顾已排除 : / . 字母数字，
    // URL 里的 /x.png 不会误命中
    private static final Pattern OUTPUT_PATH_RE = Pattern.compile(
            "(?<![A-Za-z0-9_./:\\\\-])((?:[A-Za-z]:[\\\\/]|workspace[\\\\/]|/)"
                    + "[^\\s\"'<>，。；：、（）()]+?\\.(?:html?|png|jpe?g|gif|webp|svg|pdf|"
                    + "docx?|xlsx?|pptx?|md|txt|csv|json|zip|rar|7z))"
                    + "(?=[\\s\"'`，。；：、（）()]|$)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DELETED_LINE_RE = Pattern.compile(
            "(?:已删除|删除成功|已成功删除|成功删除|删除完成|已移除|移除成功|File deleted|Deleted file|"
                    + "Successfully deleted|successfully deleted|deleted successfully|has been deleted|was deleted)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern ALLOWED_EXT_RE = Pattern.compile(
            "\\.(?:html?|png|jpe?g|gif|webp|svg|pdf|docx?|xlsx?|pptx?|md|txt|csv|json|zip|rar|7z)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern MENTION_NAME_RE = Pattern.compile(
            "([^\\s，。；：、（）()\"'`<>]+\\.(?:html?|png|jpe?g|gif|webp|svg|pdf|"
                    + "docx?|xlsx?|pptx?|md|txt|csv|json|zip|rar|7z))",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern PRODUCED_LINE_RE = Pattern.compile(
            "(?:生成|写入|保存|创建|输出|已生成|已写入|已保存|已创建|created|wrote|written|saved|generated|written to)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    /**
     * H-38：按"路径就近的动词"判定删除/产出，不再整行粒度——旧实现一行里出现任一删除词，
     * 该行所有路径都被标成删除（"已删除 old.txt，生成 new.txt" 会把新产物静默丢掉）。
     */
    private void parseOutputLines(String text, String uid) {
        if (text == null || text.isEmpty()) return;
        for (String line : text.split("\r?\n")) {
            List<int[]> spans = new ArrayList<>();
            Matcher pm = OUTPUT_PATH_RE.matcher(line);
            while (pm.find()) {
                if (pm.group(1) != null && !pm.group(1).isEmpty())
                    spans.add(new int[]{pm.start(1), pm.end(1)});
            }
            if (spans.isEmpty()) continue;
            List<int[]> delSpans = keywordSpans(line, DELETED_LINE_RE);
            List<int[]> prodSpans = keywordSpans(line, PRODUCED_LINE_RE);
            for (int[] sp : spans) {
                String raw = line.substring(sp[0], sp[1]);
                String resolved = resolveOutputPath(raw, uid);
                if (resolved == null) continue;
                int dDel = minDistance(sp, delSpans);
                int dProd = minDistance(sp, prodSpans);
                boolean del = dDel != Integer.MAX_VALUE && (dProd == Integer.MAX_VALUE || dDel <= dProd);
                if (del) addDeleted(resolved);
                else addProduced(resolved);
            }
        }
    }

    private static List<int[]> keywordSpans(String line, Pattern p) {
        List<int[]> out = new ArrayList<>();
        Matcher m = p.matcher(line);
        while (m.find()) out.add(new int[]{m.start(), m.end()});
        return out;
    }

    private static int minDistance(int[] span, List<int[]> kw) {
        int best = Integer.MAX_VALUE;
        for (int[] k : kw) {
            int d = span[0] >= k[1] ? span[0] - k[1] : (k[0] >= span[1] ? k[0] - span[1] : 0);
            if (d < best) best = d;
        }
        return best;
    }

    private static List<String> extractOutputPaths(String line) {
        List<String> out = new ArrayList<>();
        if (line == null || line.isEmpty()) return out;
        Matcher m = OUTPUT_PATH_RE.matcher(line);
        while (m.find()) {
            String p = m.group(1);
            if (p != null && !p.isEmpty()) out.add(p);
        }
        return out;
    }

    private static String declaredImagePath(String text) {
        if (text == null) return null;
        String t = text.trim();
        if (!t.startsWith("{") || !t.contains("image_for_model")) return null;
        try {
            JsonElement e = JsonParser.parseString(t);
            if (!e.isJsonObject()) return null;
            JsonObject o = e.getAsJsonObject();
            if (o.has("image_for_model") && o.get("image_for_model").isJsonPrimitive()
                    && o.get("image_for_model").getAsBoolean()
                    && o.has("image_path") && !o.get("image_path").isJsonNull()) {
                String p = o.get("image_path").getAsString();
                return p == null || p.trim().isEmpty() ? null : p.trim();
            }
        } catch (Exception ignored) { }
        return null;
    }

    private static String extractAfterPrefix(String output, String prefix, String... cutMarkers) {
        if (output == null || output.isEmpty()) return null;
        for (String line : output.split("\\r?\\n")) {
            String t = line.trim();
            if (!t.startsWith(prefix)) continue;
            String v = t.substring(prefix.length()).trim();
            for (String marker : cutMarkers) {
                if (marker == null || marker.isEmpty()) continue;
                int idx = v.indexOf(marker);
                if (idx > 0) v = v.substring(0, idx).trim();
            }
            // 去除 markdown 反引号包裹
            if (v.length() >= 2 && v.startsWith("`") && v.endsWith("`"))
                v = v.substring(1, v.length() - 1).trim();
            if (!v.isEmpty()) return v;
        }
        return null;
    }

    private static String normAbs(String p) {
        try {
            return Paths.get(p).toAbsolutePath().normalize().toString();
        } catch (Exception e) {
            return p;
        }
    }

    private String resolvePathForWrite(String raw, String uid, boolean baseRootFirst) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty() || s.contains("*") || s.contains("?")) return null;
        try {
            Path p = Paths.get(s);
            if (p.isAbsolute()) return p.normalize().toString();
            List<Path> candidates = new ArrayList<>();
            Path base = TLUserWorkspace.baseRoot();
            Path user = TLUserWorkspace.userRoot(uid);
            if (s.startsWith("workspace/") || s.startsWith("workspace\\"))
                candidates.add(Paths.get(s).toAbsolutePath().normalize());
            if (baseRootFirst) {
                candidates.add(base.resolve(s).normalize());
                candidates.add(user.resolve(s).normalize());
            } else {
                candidates.add(user.resolve(s).normalize());
                candidates.add(base.resolve(s).normalize());
            }
            candidates.add(Paths.get(s).toAbsolutePath().normalize());
            for (Path c : candidates) if (Files.exists(c)) return c.toAbsolutePath().normalize().toString();
            for (Path c : candidates) if (isInsideWorkspace(c, uid)) return c.toAbsolutePath().normalize().toString();
            return candidates.get(0).toAbsolutePath().normalize().toString();
        } catch (Exception e) {
            return null;
        }
    }

    private String resolveOutputPath(String raw, String uid) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        try {
            Path p = Paths.get(s);
            if (p.isAbsolute()) return p.normalize().toString();
            if (s.startsWith("workspace/") || s.startsWith("workspace\\"))
                return Paths.get(s).toAbsolutePath().normalize().toString();
            Path user = TLUserWorkspace.userRoot(uid);
            Path base = TLUserWorkspace.baseRoot();
            List<Path> candidates = List.of(user.resolve(s).normalize(), base.resolve(s).normalize());
            for (Path c : candidates) if (Files.exists(c)) return c.toAbsolutePath().normalize().toString();
            for (Path c : candidates) if (isInsideWorkspace(c, uid)) return c.toAbsolutePath().normalize().toString();
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isInsideWorkspace(Path p, String uid) {
        try {
            String pn = p.toAbsolutePath().normalize().toString().replace('\\', '/').toLowerCase(Locale.ROOT);
            String rn = TLUserWorkspace.userRoot(uid).toAbsolutePath().normalize()
                    .toString().replace('\\', '/').toLowerCase(Locale.ROOT);
            if (!rn.endsWith("/")) rn = rn + "/";
            return pn.startsWith(rn);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isNoise(String path) {
        String base = path;
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        if (slash >= 0) base = path.substring(slash + 1);
        String lower = path.toLowerCase(Locale.ROOT);
        String baseLower = base.toLowerCase(Locale.ROOT);
        if (lower.matches(".*\\.(py|js|bat|cmd|sh|bak|broken)$")) return true;
        if (baseLower.startsWith("_tmp") || baseLower.startsWith("_build")) return true;
        if (path.contains("*") || path.contains("?")) return true;
        return path.replace('\\', '/').toLowerCase(Locale.ROOT).contains("/uploads/");
    }

    private void addProduced(String path) {
        if (path == null || path.isEmpty()) return;
        String key = normKey(path);
        deleted.remove(key);
        inputs.remove(key);
        produced.put(key, path);
    }

    private void addDeleted(String path) {
        if (path == null || path.isEmpty()) return;
        String key = normKey(path);
        produced.remove(key);
        inputs.remove(key);
        deleted.put(key, path);
    }

    private void addInput(String path) {
        if (path == null || path.isEmpty()) return;
        String key = normKey(path);
        inputs.put(key, path);
    }

    static String normKey(String p) {
        return String.valueOf(p == null ? "" : p).replace('\\', '/').toLowerCase(Locale.ROOT);
    }

    private static String usableUid(String uid) {
        return uid == null || uid.trim().isEmpty() ? "default" : uid;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    // ======================== 产出 ========================

    Report report(String finalAnswer, String userId) {
        String uid = usableUid(userId);
        // H-37：deletedFiles 与 produced 同口径做边界/噪音过滤（旧实现直接返回 collected 全部值，
        // 越界路径或临时噪音会外泄到前端/LLM）
        List<String> deletedList = new ArrayList<>();
        for (Map.Entry<String, String> e : deleted.entrySet()) {
            String path = e.getValue();
            if (path == null || path.isEmpty()) continue;
            try {
                if (!isInsideWorkspace(Paths.get(path), uid)) continue;
            } catch (Exception ex) { continue; }
            if (isNoise(path)) continue;
            deletedList.add(path);
        }

        LinkedHashMap<String, String> candidates = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : produced.entrySet()) {
            String key = e.getKey();
            String path = e.getValue();
            if (deleted.containsKey(key) || inputs.containsKey(key)) continue;
            if (!isInsideWorkspace(Paths.get(path), uid)) continue;
            if (!ALLOWED_EXT_RE.matcher(path).find()) continue;
            if (isNoise(path)) continue;
            candidates.putIfAbsent(key, path);
        }

        Set<String> mentioned = new HashSet<>();
        Map<String, Integer> mentionOrder = new HashMap<>();
        if (finalAnswer != null && !finalAnswer.isEmpty()) {
            Matcher m = MENTION_NAME_RE.matcher(finalAnswer);
            while (m.find()) {
                // 终答里的文件名常带完整路径（D:/.../x.md）或 markdown 强调符：统一取 basename 再比对。
                // 否则"带路径的提及"匹配不上候选的 basename → 真正交付的新文件被漏掉，只命中其它裸名旧文件
                String raw = m.group(1);
                int slash = Math.max(raw.lastIndexOf('/'), raw.lastIndexOf('\\'));
                if (slash >= 0) raw = raw.substring(slash + 1);
                raw = raw.replaceAll("^[*_`]+", "").replaceAll("[*_`]+$", "");
                if (raw.isEmpty()) continue;
                String lower = raw.toLowerCase(Locale.ROOT);
                mentioned.add(lower);
                mentionOrder.putIfAbsent(lower, mentionOrder.size());
            }
        }
        List<String> out = new ArrayList<>();
        if (!mentioned.isEmpty()) {
            List<String> matched = new ArrayList<>();
            for (String p : candidates.values()) {
                String base = p;
                int slash = Math.max(p.lastIndexOf('/'), p.lastIndexOf('\\'));
                if (slash >= 0) base = p.substring(slash + 1);
                if (mentioned.contains(base.toLowerCase(Locale.ROOT))) matched.add(p);
            }
            // 按终答提及先后排序（主交付物通常先被点名，下载框排前；同序保持候选原序）
            matched.sort((a, b) -> Integer.compare(mentionIndex(a, mentionOrder),
                    mentionIndex(b, mentionOrder)));
            out.addAll(matched);
        }
        if (out.isEmpty()) out.addAll(candidates.values());
        return new Report(out, deletedList);
    }

    private static int mentionIndex(String path, Map<String, Integer> order) {
        String base = path;
        int slash = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
        if (slash >= 0) base = base.substring(slash + 1);
        Integer idx = order.get(base.toLowerCase(Locale.ROOT));
        return idx == null ? Integer.MAX_VALUE : idx;
    }

    // ======================== 旧历史兼容（服务端补齐结构化字段） ========================

    /**
     * 老会话历史没有工具参数、也没有落盘结构化字段：在会话加载返回给前端前，由服务端
     * 按工具消息/终答文本归集一轮的报告并写入末条 assistant 的 metadata。
     * 已有结构化字段（新轮次）直接跳过。
     */
    static void enrichLegacyHistory(List<TLConversationHistory> history, String userId) {
        if (history == null || history.isEmpty()) return;
        String uid = usableUid(userId);
        TLTurnFileTracker turn = new TLTurnFileTracker();
        TLConversationHistory lastAssistant = null;
        for (TLConversationHistory ch : history) {
            if (ch == null) continue;
            TLConversationHistory.Role role = ch.getRole();
            if (role == null || role == TLConversationHistory.Role.system
                    || role == TLConversationHistory.Role.reasoning) continue;
            if (role == TLConversationHistory.Role.user) {
                String c = String.valueOf(ch.getContent());
                if (!c.startsWith("[工具结果：图片]")) {
                    finishLegacyTurn(turn, lastAssistant, uid);
                    turn = new TLTurnFileTracker();
                    lastAssistant = null;
                }
                continue;
            }
            if (role == TLConversationHistory.Role.tool) {
                recordLegacyTool(ch, turn, uid);
                continue;
            }
            if (role == TLConversationHistory.Role.assistant) {
                if (ch.isAssistantWithToolCalls()) continue;
                lastAssistant = ch;
                turn.parseOutputLines(ch.getContent(), uid);
            }
        }
        finishLegacyTurn(turn, lastAssistant, uid);
    }

    private static void finishLegacyTurn(TLTurnFileTracker turn,
                                         TLConversationHistory lastAssistant, String uid) {
        if (turn == null || lastAssistant == null) return;
        Map<String, Object> meta = lastAssistant.getMetadata();
        if (meta != null && (meta.containsKey(META_FILES) || meta.containsKey(META_DELETED_FILES))) return;
        Report rep = turn.report(lastAssistant.getContent(), uid);
        attachReportMetadata(lastAssistant, rep);
    }

    private static void recordLegacyTool(TLConversationHistory tool,
                                         TLTurnFileTracker turn, String uid) {
        String name = tool.getName() == null ? "" : tool.getName();
        String content = tool.getContent() == null ? "" : tool.getContent();
        String declared = declaredImagePath(content);
        if (declared != null) {
            String p = turn.resolvePathForWrite(declared, uid, false);
            if (p != null) turn.addInput(p);
            return;
        }
        if ("view_image".equals(name)) {
            for (String raw : extractOutputPaths(content)) {
                String p = turn.resolveOutputPath(raw, uid);
                if (p != null) turn.addInput(p);
            }
            return;
        }
        if ("file_operation".equals(name)) {
            String del = extractAfterPrefix(content, "File deleted:");
            if (del != null) {
                String p = turn.resolvePathForWrite(del, uid, false);
                if (p != null) turn.addDeleted(p);
                return;
            }
            String w = extractAfterPrefix(content, "File written successfully:", " (", "；");
            if (w == null) w = extractAfterPrefix(content, "Edited:", "——");
            if (w != null) {
                String p = turn.resolvePathForWrite(w, uid, false);
                if (p != null) turn.addProduced(p);
            }
            return;   // read/list 等旧输出不产生文件
        }
        if ("word".equals(name)) {
            try {
                String trimmed = content.trim();
                if (trimmed.startsWith("{")) {
                    JsonObject jo = JsonParser.parseString(trimmed).getAsJsonObject();
                    String action = jo.has("action") && !jo.get("action").isJsonNull()
                            ? jo.get("action").getAsString().toLowerCase(Locale.ROOT) : "";
                    if ("read".equals(action) || "outline".equals(action)
                            || "tables".equals(action) || "info".equals(action)) return;
                    if (jo.has("path") && !jo.get("path").isJsonNull()) {
                        String p = turn.resolvePathForWrite(jo.get("path").getAsString(), uid, false);
                        if (p != null) turn.addProduced(p);
                    }
                    return;
                }
            } catch (Exception ignored) { }
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.contains("write_file") || lower.contains("edit_file")) {
            String rel = extractAfterPrefix(content, "Successfully wrote to");
            String raw = rel != null ? rel : null;
            if (raw != null) {
                String p = turn.resolvePathForWrite(raw, uid, true);
                if (p != null) {
                    turn.addProduced(p);
                    return;
                }
            }
        }
        turn.parseOutputLines(content, uid);
    }

    static void attachReportMetadata(TLConversationHistory assistant, Report rep) {
        if (assistant == null || rep == null) return;
        Map<String, Object> meta = assistant.getMetadata();
        if (meta == null) {
            meta = new LinkedHashMap<>();
            assistant.setMetadata(meta);
        }
        meta.put(META_FILES, new ArrayList<>(rep.files));
        meta.put(META_DELETED_FILES, new ArrayList<>(rep.deletedFiles));
    }
}
