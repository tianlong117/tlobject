package cn.tianlong.tlobject.aiagent.provider.claude;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.aiagent.TLConversationHistory;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Claude Provider 分析 1225-1 修复自测（runnable main，无 JUnit）。
 *
 * <p>覆盖：
 * <ul>
 *   <li>#1 多条 system 消息按顺序拼接为单一顶层 system（此前只保留最后一条，主 system prompt 丢失）；</li>
 *   <li>轻微 #5 流式 error 事件终止读取并标记终态（不再继续读到 EOF 补发 done）；</li>
 *   <li>轻微 #4 流式非成功响应把错误体片段带入 streamError（不再只有 "HTTP code"）。</li>
 * </ul>
 * 失败退出码 1。
 */
public class TLClaudeProviderAudit1225SelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        testMultiSystemJoined();
        testErrorEventTerminatesWithoutDone();
        testHttpErrorBodySnippet();
        System.out.println("[TLClaudeProviderAudit1225SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    /** #1：主 system + 记忆 + todo 多条 system 必须全部按顺序出现在顶层 system 字段。 */
    static void testMultiSystemJoined() {
        TestProvider p = new TestProvider();
        p.setDefaultModel("claude-sonnet-5-5");
        List<TLConversationHistory> history = List.of(
                new TLConversationHistory(TLConversationHistory.Role.system, "MAIN_PROMPT"),
                new TLConversationHistory(TLConversationHistory.Role.system, "MEMORY_BLOCK"),
                new TLConversationHistory(TLConversationHistory.Role.user, "hi"),
                new TLConversationHistory(TLConversationHistory.Role.system, "TODO_REMINDER"));
        String body = p.buildRequestBody(new TLMsg().setParam(AI_P_SESSIONID, "s-multi")
                        .setParam(AI_P_ENABLEPROMPTCACHING, false),
                new java.util.ArrayList<>(history), null, false);
        String sys = com.google.gson.JsonParser.parseString(body).getAsJsonObject()
                .get("system").getAsString();
        int iMain = sys.indexOf("MAIN_PROMPT");
        int iMem = sys.indexOf("MEMORY_BLOCK");
        int iTodo = sys.indexOf("TODO_REMINDER");
        check("多条 system 全部保留", iMain >= 0 && iMem >= 0 && iTodo >= 0);
        check("多条 system 按顺序拼接", iMain < iMem && iMem < iTodo);
    }

    /** 轻微 #5：error 事件后 streamError 已终态，不再补发 done。 */
    static void testErrorEventTerminatesWithoutDone() throws Exception {
        String sse = "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":1}}}\n\n"
                + "data: {\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}\n\n"
                + "data: {\"type\":\"message_stop\"}\n\n";
        TestProvider p = run(200, "OK", "text/event-stream", sse);
        TLMsg err = p.errorEvent();
        check("error 事件发出 streamError", err != null
                && "Overloaded".equals(err.getStringParam(AI_P_STREAMERROR, "")));
        check("error 后不再补发 done", p.doneEvent() == null);
    }

    /** 轻微 #4：HTTP 401 响应体带原因片段。 */
    static void testHttpErrorBodySnippet() throws Exception {
        String body = "{\"type\":\"error\",\"error\":{\"type\":\"authentication_error\","
                + "\"message\":\"invalid x-api-key\"}}";
        TestProvider p = run(401, "Unauthorized", "application/json", body);
        TLMsg err = p.errorEvent();
        String msg = err == null ? "" : err.getStringParam(AI_P_STREAMERROR, "");
        check("HTTP 401 错误信息保留状态码", msg.contains("HTTP 401"));
        check("HTTP 401 错误信息带入响应体原因", msg.contains("invalid x-api-key"));
    }

    static TestProvider run(int status, String reason, String contentType, String body) throws Exception {
        int port = serveOnce(status, reason, contentType, body);
        TestProvider p = new TestProvider();
        p.setApiBaseUrl("http://127.0.0.1:" + port);
        p.setDefaultModel("claude-sonnet-5-5");
        p.boot();
        p.completionStream("tester", msg());
        p.terminalLatch.await(3, TimeUnit.SECONDS);
        return p;
    }

    static TLMsg msg() {
        return new TLMsg()
                .setParam(AI_P_SESSIONID, "sess-claude-audit")
                .setParam(RESULTFOR, "sink")
                .setParam(RESULTACTION, "onStreamChunk")
                .setParam(AI_P_MESSAGEHISTORY, List.of(
                        new TLConversationHistory(TLConversationHistory.Role.user, "hi")));
    }

    static int serveOnce(int status, String reason, String contentType, String body) throws Exception {
        ServerSocket ss = new ServerSocket(0);
        Thread t = new Thread(() -> {
            try (ServerSocket server = ss; Socket s = server.accept()) {
                BufferedReader in = new BufferedReader(new InputStreamReader(
                        s.getInputStream(), StandardCharsets.US_ASCII));
                String line;
                while ((line = in.readLine()) != null && !line.isEmpty()) { /* drain headers */ }
                OutputStream out = s.getOutputStream();
                byte[] payload = body.getBytes(StandardCharsets.UTF_8);
                String head = "HTTP/1.1 " + status + " " + reason + "\r\n"
                        + "Content-Type: " + contentType + "\r\n"
                        + "Content-Length: " + payload.length + "\r\nConnection: close\r\n\r\n";
                out.write(head.getBytes(StandardCharsets.US_ASCII));
                out.write(payload);
                out.flush();
            } catch (Exception ignored) {
            }
        }, "claude-audit-test-server");
        t.setDaemon(true);
        t.start();
        return ss.getLocalPort();
    }

    static class TestProvider extends TLClaudeProvider {
        final List<TLMsg> events = new CopyOnWriteArrayList<>();
        final CountDownLatch terminalLatch = new CountDownLatch(1);

        TestProvider() { super("claudeAuditTest"); }

        void boot() { init(); }

        @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
            events.add(msg);
            if (msg != null && (msg.parseBoolean(AI_P_STREAMDONE, false)
                    || msg.containsParam(AI_P_STREAMERROR))) terminalLatch.countDown();
            return createMsg().setParam(RESULT, true);
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }

        TLMsg doneEvent() {
            for (TLMsg m : events)
                if (m != null && m.parseBoolean(AI_P_STREAMDONE, false)) return m;
            return null;
        }

        TLMsg errorEvent() {
            for (TLMsg m : events)
                if (m != null && m.containsParam(AI_P_STREAMERROR)) return m;
            return null;
        }
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
