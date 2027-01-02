package cn.tianlong.tlobject.aiagent;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 后端结构化文件报告自测（runnable main，无 JUnit——仓库惯例）。
 *
 * <p>验证 TLTurnFileTracker 按工具参数/结果/子 agent 透传计算本轮 files/deletedFiles，
 * 前端只消费结构化字段：生成文件/删除文件/输入图/噪声/终答点名优先/旧历史服务端补齐。
 * 失败退出码 1。
 */
public class TLTurnFileTrackerSelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;
    static Path ws;

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("tl-file-tracker-test");
        String old = System.getProperty(TLUserWorkspace.P_WORKSPACE_ROOT);
        System.setProperty(TLUserWorkspace.P_WORKSPACE_ROOT, tmp.toString());
        ws = tmp.resolve("alice");
        Files.createDirectories(ws);
        try {
            testFileOperationWriteDelete();
            testOrderingAndReadIgnored();
            testWord();
            testMcp();
            testScriptFallback();
            testPosixPathExtraction();
            testViewImageAndNoise();
            testAnswerMentionPreference();
            testAnswerMentionFullPathAndOrder();
            testSubagentStructuredPassThrough();
            testLegacyEnrichDeleteTurn();
            testLegacyEnrichWriteTurn();
        } finally {
            if (old == null) System.clearProperty(TLUserWorkspace.P_WORKSPACE_ROOT);
            else System.setProperty(TLUserWorkspace.P_WORKSPACE_ROOT, old);
        }
        System.out.println("[TLTurnFileTrackerSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    // ==================== 用例 ====================

    static void testFileOperationWriteDelete() throws Exception {
        Path a = ws.resolve("a.txt");
        Files.write(a, "hi".getBytes(StandardCharsets.UTF_8));
        String abs = a.toAbsolutePath().toString();

        TLTurnFileTracker t = new TLTurnFileTracker();
        t.recordBatch(
                List.of(task("c1", "file_operation", Map.of("operation", "write", "path", abs))),
                List.of(ok("c1", "File written successfully: " + abs + " (2 bytes)")), "alice");
        TLTurnFileTracker.Report r1 = t.report("文件：a.txt", "alice");
        check("1 file_operation write → files 含 a.txt", r1.files.size() == 1 && r1.files.get(0).equals(abs));

        TLTurnFileTracker t2 = new TLTurnFileTracker();
        t2.recordBatch(
                List.of(task("c2", "file_operation", Map.of("operation", "delete", "path", abs))),
                List.of(ok("c2", "File deleted: " + abs)), "alice");
        TLTurnFileTracker.Report r2 = t2.report("已删除文件：`" + abs + "`", "alice");
        check("2 file_operation delete → files 空、deletedFiles 含路径",
                r2.files.isEmpty() && r2.deletedFiles.size() == 1
                        && TLTurnFileTracker.normKey(r2.deletedFiles.get(0))
                        .equals(TLTurnFileTracker.normKey(abs)));
    }

    static void testOrderingAndReadIgnored() throws Exception {
        Path f = ws.resolve("order.txt");
        String abs = f.toAbsolutePath().toString();
        TLTurnFileTracker t = new TLTurnFileTracker();
        t.recordBatch(
                List.of(task("a", "file_operation", Map.of("operation", "write", "path", abs)),
                        task("b", "file_operation", Map.of("operation", "delete", "path", abs))),
                List.of(ok("a", "File written successfully: " + abs + " (1 bytes)"),
                        ok("b", "File deleted: " + abs)), "alice");
        check("3 同轮先写后删 → 不进下载框", t.report("order.txt", "alice").files.isEmpty());

        TLTurnFileTracker t2 = new TLTurnFileTracker();
        t2.recordBatch(
                List.of(task("a", "file_operation", Map.of("operation", "delete", "path", abs)),
                        task("b", "file_operation", Map.of("operation", "write", "path", abs))),
                List.of(ok("a", "File deleted: " + abs),
                        ok("b", "File written successfully: " + abs + " (1 bytes)")), "alice");
        check("4 同轮先删后写 → 重新生成可见", t2.report("order.txt", "alice").files.size() == 1);

        TLTurnFileTracker t3 = new TLTurnFileTracker();
        String out = "File written successfully: " + abs + " (1 bytes)";
        t3.recordBatch(
                List.of(task("r", "file_operation", Map.of("operation", "read", "path", abs))),
                List.of(ok("r", out)), "alice");
        check("5 file_operation read 输出含路径也不当生成文件",
                t3.report("a.txt", "alice").files.isEmpty());
    }

    static void testWord() throws Exception {
        Path doc = ws.resolve("doc.docx");
        String abs = doc.toAbsolutePath().toString().replace("\\", "/");
        String out = "{\"ok\":true,\"action\":\"create\",\"path\":\"" + abs + "\",\"bytes\":10}";
        TLTurnFileTracker t = new TLTurnFileTracker();
        t.recordBatch(
                List.of(task("w1", "word", Map.of("action", "create", "path", abs))),
                List.of(ok("w1", out)), "alice");
        check("6 word create 回执 path → 生成文件",
                t.report("doc.docx", "alice").files.size() == 1);

        TLTurnFileTracker t2 = new TLTurnFileTracker();
        t2.recordBatch(
                List.of(task("w2", "word", Map.of("action", "read", "path", abs))),
                List.of(ok("w2", out)), "alice");
        check("7 word read 不算生成文件", t2.report("doc.docx", "alice").files.isEmpty());
    }

    static void testMcp() throws Exception {
        Path f = ws.resolve("mcp.txt");
        Files.write(f, "x".getBytes(StandardCharsets.UTF_8));
        TLToolExecutor.ToolTask wt = task("m1", "fsMcp_write_file",
                Map.of("path", "alice/mcp.txt"));
        wt.action = MCP_CALLTOOL;
        wt.nativeName = "write_file";
        TLTurnFileTracker t = new TLTurnFileTracker();
        t.recordBatch(List.of(wt),
                List.of(ok("m1", "Successfully wrote to alice/mcp.txt")), "alice");
        TLTurnFileTracker.Report r = t.report("mcp.txt", "alice");
        check("8 MCP write_file 输出相对路径 → 解析为用户 workspace 文件",
                r.files.size() == 1
                        && TLTurnFileTracker.normKey(r.files.get(0))
                        .equals(TLTurnFileTracker.normKey(f.toAbsolutePath().toString())));

        TLToolExecutor.ToolTask rt = task("m2", "fsMcp_read_file", Map.of("path", "alice/mcp.txt"));
        rt.action = MCP_CALLTOOL;
        rt.nativeName = "read_file";
        TLTurnFileTracker t2 = new TLTurnFileTracker();
        t2.recordBatch(List.of(rt),
                List.of(ok("m2", "文件内容：<" + f.toAbsolutePath() + ">")), "alice");
        check("9 MCP read_file 不产生生成文件", t2.report("mcp.txt", "alice").files.isEmpty());
    }

    /** 2026-12-28：Linux 兼容——POSIX 绝对路径必须能从输出文本兜底提取；URL 不误命中。 */
    @SuppressWarnings("unchecked")
    static void testPosixPathExtraction() throws Exception {
        java.lang.reflect.Method ex = TLTurnFileTracker.class.getDeclaredMethod(
                "extractOutputPaths", String.class);
        ex.setAccessible(true);
        List<String> posix = (List<String>) ex.invoke(null,
                "实际：/home/runner/work/tlobject/tlobject/ws/chart.png");
        check("20 POSIX 绝对路径（Linux）被兜底识别",
                posix.size() == 1 && posix.get(0).equals(
                        "/home/runner/work/tlobject/tlobject/ws/chart.png"));
        List<String> url = (List<String>) ex.invoke(null,
                "下载 https://example.com/a/b.png 与 http://host/x.txt");
        check("21 URL 中的路径不被误识别为本地文件", url.isEmpty());
        List<String> win = (List<String>) ex.invoke(null,
                "输出：D:\\work\\a\\out.png");
        check("22 Windows 盘符路径仍被识别",
                win.size() == 1 && win.get(0).equals("D:\\work\\a\\out.png"));
    }

    static void testScriptFallback() {
        Path chart = ws.resolve("chart.png");
        Path old = ws.resolve("old.png");
        String out = "渲染完成\n输出：D:/not/workspace/x.png\n实际：" + chart.toAbsolutePath() + "\n已删除文件：" + old.toAbsolutePath();
        TLTurnFileTracker t = new TLTurnFileTracker();
        t.recordBatch(
                List.of(task("s1", "mermaid-flowchart", Map.of("script_path", "mermaid_render.py"))),
                List.of(ok("s1", out)), "alice");
        TLTurnFileTracker.Report r = t.report("chart.png", "alice");
        check("10 脚本输出兜底：生成文件识别", r.files.size() == 1
                && TLTurnFileTracker.normKey(r.files.get(0))
                .equals(TLTurnFileTracker.normKey(chart.toAbsolutePath().toString())));
        check("11 脚本输出兜底：删除行识别进 deletedFiles", r.deletedFiles.size() == 1
                && TLTurnFileTracker.normKey(r.deletedFiles.get(0))
                .equals(TLTurnFileTracker.normKey(old.toAbsolutePath().toString())));
    }

    static void testViewImageAndNoise() throws Exception {
        Path img = ws.resolve("img.JPG");
        Files.write(img, new byte[]{1});
        String abs = img.toAbsolutePath().toString();
        String out = "{\"image_path\":\"" + abs.replace("\\", "\\\\") + "\",\"image_for_model\":true}";
        TLTurnFileTracker t = new TLTurnFileTracker();
        t.recordBatch(
                List.of(task("v1", "view_image", Map.of("path", abs))),
                List.of(ok("v1", out)), "alice");
        check("12 view_image 输出识别为输入图（不进生成文件）",
                t.report("图片 img.JPG", "alice").files.isEmpty());

        TLTurnFileTracker t2 = new TLTurnFileTracker();
        t2.recordBatch(
                List.of(task("n1", "word", Map.of("action", "create", "path", "x"))),
                List.of(ok("n1", "{\"ok\":true,\"action\":\"create\",\"path\":\""
                        + ws.resolve("_tmp_chart.png").toAbsolutePath().toString().replace("\\", "/")
                        + "\"}")), "alice");
        check("13 _tmp 文件被噪声过滤", t2.report("_tmp_chart.png", "alice").files.isEmpty());

        TLTurnFileTracker t3 = new TLTurnFileTracker();
        String py = ws.resolve("_build.py").toAbsolutePath().toString();
        t3.recordBatch(
                List.of(task("n2", "file_operation", Map.of("operation", "write", "path", py))),
                List.of(ok("n2", "File written successfully: " + py + " (1 bytes)")), "alice");
        check("14 .py 脚本被噪声过滤", t3.report("_build.py", "alice").files.isEmpty());
    }

    static void testAnswerMentionPreference() throws Exception {
        Path a = ws.resolve("a.docx"), b = ws.resolve("b.docx");
        String absA = a.toAbsolutePath().toString(), absB = b.toAbsolutePath().toString();
        TLTurnFileTracker t = new TLTurnFileTracker();
        t.recordBatch(
                List.of(task("x1", "word", Map.of("action", "create", "path", absA)),
                        task("x2", "word", Map.of("action", "create", "path", absB))),
                List.of(ok("x1", "{\"ok\":true,\"action\":\"create\",\"path\":\""
                                + absA.replace("\\", "/") + "\"}"),
                        ok("x2", "{\"ok\":true,\"action\":\"create\",\"path\":\""
                                + absB.replace("\\", "/") + "\"}")), "alice");
        TLTurnFileTracker.Report pref = t.report("文件：b.docx", "alice");
        check("15 终答点名优先：只留 b.docx",
                pref.files.size() == 1 && TLTurnFileTracker.normKey(pref.files.get(0))
                        .equals(TLTurnFileTracker.normKey(absB)));
        TLTurnFileTracker.Report fallback = t.report("已完成", "alice");
        check("16 未点名回退全部候选（2 个）", fallback.files.size() == 2);
    }

    /** 2027-01-02 真机复现：终答用完整路径（D:/.../new.md）提及新文件、裸名提及旧文件时，
     *  修复前只命中旧文件（下载框提示下载的是老版本报告，带日期的新报告被漏掉）。 */
    static void testAnswerMentionFullPathAndOrder() throws Exception {
        Path oldF = ws.resolve("aiagent_common_代码审计报告.md");
        Path newF = ws.resolve("aiagent_common_代码审计报告_20270101.md");
        String absOld = oldF.toAbsolutePath().toString();
        String absNew = newF.toAbsolutePath().toString();
        String fullNew = absNew.replace("\\", "/");
        TLTurnFileTracker t = new TLTurnFileTracker();
        TLToolExecutor.ToolResult r = ok("sa2", "done");
        r.files = List.of(absOld, absNew);
        t.recordBatch(List.of(task("sa2", "dynamic_agent", Map.of("task", "x"))), List.of(r), "alice");
        String answer = "**最终报告**：`" + fullNew + "`（1035 行）\n"
                + "旧版报告 `aiagent_common_代码审计报告.md` 保留未覆盖。";
        TLTurnFileTracker.Report rep = t.report(answer, "alice");
        check("23 终答带完整路径提及的新文件被命中（basename 归一化 + 按提及序排前）",
                rep.files.size() == 2
                        && TLTurnFileTracker.normKey(rep.files.get(0)).equals(TLTurnFileTracker.normKey(absNew)));
        String answerOnlyNew = "**最终报告**：`" + absNew + "`（Windows 反斜杠路径）";
        TLTurnFileTracker.Report rep2 = t.report(answerOnlyNew, "alice");
        check("24 仅带路径提及新文件 → 只留新文件（旧文件不误入）",
                rep2.files.size() == 1
                        && TLTurnFileTracker.normKey(rep2.files.get(0)).equals(TLTurnFileTracker.normKey(absNew)));
    }

    static void testSubagentStructuredPassThrough() {
        Path out = ws.resolve("agent_out.docx");
        Path gone = ws.resolve("agent_del.txt");
        String absOut = out.toAbsolutePath().toString();
        String absGone = gone.toAbsolutePath().toString();
        TLToolExecutor.ToolResult r = ok("sa1", "删除完成；文件: " + absGone);
        r.files = List.of(absOut);
        r.deletedFiles = List.of(absGone);
        TLTurnFileTracker t = new TLTurnFileTracker();
        t.recordBatch(List.of(task("sa1", "fileAgent", Map.of("task", "x"))), List.of(r), "alice");
        TLTurnFileTracker.Report rep = t.report("文件：agent_out.docx；已删除 agent_del.txt", "alice");
        check("17 子 agent 结构化 files/deletedFiles 透传（输出文本不参与猜测）",
                rep.files.size() == 1 && rep.deletedFiles.size() == 1
                        && TLTurnFileTracker.normKey(rep.files.get(0))
                        .equals(TLTurnFileTracker.normKey(absOut)));
    }

    static void testLegacyEnrichDeleteTurn() {
        Path joke = ws.resolve("joke.txt");
        String abs = joke.toAbsolutePath().toString();
        List<TLConversationHistory> h = new ArrayList<>();
        h.add(new TLConversationHistory(TLConversationHistory.Role.user, "删除 joke.txt"));
        List<TLToolCall> calls = new ArrayList<>();
        calls.add(new TLToolCall("c1", "fileAgent", new HashMap<>()));
        h.add(new TLConversationHistory(TLConversationHistory.Role.assistant, calls));
        h.add(new TLConversationHistory("c1", "fileAgent",
                "删除完成。\n\n- 删除结果：" + abs + " 已确认存在，并且已成功删除；本次只删除了这一个文件"));
        TLConversationHistory finalMsg = new TLConversationHistory(TLConversationHistory.Role.assistant,
                "### 删除结果\n\n- 已删除文件：`" + abs + "`\n- 仅删除该文件");
        h.add(finalMsg);
        TLTurnFileTracker.enrichLegacyHistory(h, "alice");
        Object files = finalMsg.getMetadata() == null ? null : finalMsg.getMetadata().get("files");
        Object deleted = finalMsg.getMetadata() == null ? null : finalMsg.getMetadata().get("deletedFiles");
        check("18 旧历史删除轮服务端补齐：files 空、deletedFiles 含路径",
                files instanceof List && ((List<?>) files).isEmpty()
                        && deleted instanceof List && ((List<?>) deleted).size() == 1
                        && TLTurnFileTracker.normKey(String.valueOf(((List<?>) deleted).get(0)))
                        .equals(TLTurnFileTracker.normKey(abs)));
    }

    static void testLegacyEnrichWriteTurn() {
        Path out = ws.resolve("legacy.txt");
        String abs = out.toAbsolutePath().toString();
        List<TLConversationHistory> h = new ArrayList<>();
        h.add(new TLConversationHistory(TLConversationHistory.Role.user, "写文件"));
        h.add(new TLConversationHistory("c2", "file_operation",
                "File written successfully: " + abs + " (5 bytes)"));
        TLConversationHistory finalMsg = new TLConversationHistory(TLConversationHistory.Role.assistant,
                "文件：legacy.txt");
        h.add(finalMsg);
        TLTurnFileTracker.enrichLegacyHistory(h, "alice");
        Object files = finalMsg.getMetadata() == null ? null : finalMsg.getMetadata().get("files");
        check("19 旧历史写入轮服务端补齐 files",
                files instanceof List && ((List<?>) files).size() == 1
                        && TLTurnFileTracker.normKey(String.valueOf(((List<?>) files).get(0)))
                        .equals(TLTurnFileTracker.normKey(abs)));
    }

    // ==================== 辅助 ====================

    static TLToolExecutor.ToolTask task(String id, String fn, Map<String, Object> args) {
        TLToolExecutor.ToolTask t = new TLToolExecutor.ToolTask();
        t.toolCallId = id;
        t.functionName = fn;
        t.moduleName = fn;
        t.action = SKILL_EXECUTE;
        t.args = new HashMap<>(args);
        return t;
    }

    static TLToolExecutor.ToolResult ok(String id, String output) {
        TLToolExecutor.ToolResult r = new TLToolExecutor.ToolResult(id, output);
        r.finalStatus = TOOL_STATUS_DONE;
        return r;
    }

    static void check(String name, boolean ok) {
        if (ok) {
            pass++;
            System.out.println("[PASS] " + name);
        } else {
            fail++;
            System.out.println("[FAIL] " + name);
        }
    }
}
