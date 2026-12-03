package cn.tianlong.tlobject.aiagent.provider.claude;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.aiagent.TLConversationHistory;
import cn.tianlong.tlobject.aiagent.TLToolCall;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Claude 流式 SSE 解析自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P1-9/10 + P1-6 Claude 侧）：
 * <ul>
 *   <li>缺 message_delta 分支 → stop_reason/usage.output_tokens 全丢，max_tokens 截断当正常完成；</li>
 *   <li>content_block_stop 的 input_json 解析失败静默置空参数（无 argumentsInvalid）；</li>
 *   <li>EOF 未收到 message_stop 时不发 done，StreamHandle 等满 600s。</li>
 * </ul>
 * 用本机 ServerSocket 喂 SSE。失败退出码 1。
 */
public class TLClaudeProviderStreamSelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        testMessageDeltaAndUsage();
        testToolUseInvalidArgs();
        testEofWithoutMessageStop();
        testThinkingSignatureRoundTrip();
        System.out.println("[TLClaudeProviderStreamSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testMessageDeltaAndUsage() throws Exception {
        String sse = "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10}}}\n\n"
                + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"hello\"}}\n\n"
                + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"max_tokens\"},\"usage\":{\"output_tokens\":5}}\n\n"
                + "data: {\"type\":\"message_stop\"}\n\n";
        TestProvider p = run(sse);
        TLMsg done = p.doneEvent();
        check("message_stop 发 done", done != null);
        check("stop_reason=max_tokens 映射为 length",
                done != null && "length".equals(done.getStringParam(AI_P_FINISH_REASON, "")));
        check("done 携带累积正文", done != null && "hello".equals(done.getStringParam(AI_P_RESPONSE, "")));
        check("usage.output_tokens 回填 completionTokens",
                done != null && done.getIntParam(AI_P_COMPLETIONTOKENS, -1) == 5);
        check("usage.input_tokens 回填 promptTokens",
                done != null && done.getIntParam(AI_P_PROMPTTOKENS, -1) == 10);
    }

    static void testToolUseInvalidArgs() throws Exception {
        String sse = "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":1}}}\n\n"
                + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"t1\",\"name\":\"todo\"}}\n\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"a\\\":\"}}\n\n"
                + "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":2}}\n\n"
                + "data: {\"type\":\"message_stop\"}\n\n";
        TestProvider p = run(sse);
        TLMsg done = p.doneEvent();
        check("tool_use stop_reason 映射为 tool_calls",
                done != null && "tool_calls".equals(done.getStringParam(AI_P_FINISH_REASON, "")));
        List<TLToolCall> calls = done != null
                ? (List<TLToolCall>) done.getListParam(AI_P_TOOLCALLS, null) : null;
        check("tool_use 块进入 done", calls != null && calls.size() == 1);
        check("截断/非法 input_json 标记 argumentsInvalid（不当空参数执行）",
                calls != null && calls.size() == 1 && calls.get(0).isArgumentsInvalid());
    }

    static void testEofWithoutMessageStop() throws Exception {
        String sse = "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":1}}}\n\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"partial\"}}\n\n";
        TestProvider p = run(sse);
        boolean got = p.doneLatch.await(3, TimeUnit.SECONDS);
        TLMsg done = p.doneEvent();
        check("EOF 未收到 message_stop 仍发 done", got && done != null);
        check("EOF done 标记 finish_reason=incomplete",
                done != null && "incomplete".equals(done.getStringParam(AI_P_FINISH_REASON, "")));
        check("EOF done 保留已收到正文",
                done != null && "partial".equals(done.getStringParam(AI_P_RESPONSE, "")));
    }

    /** 流式 thinking：thinking_delta + signature_delta 必须作为原始块随 done 返回（P1-11）。 */
    static void testThinkingSignatureRoundTrip() throws Exception {
        String sse = "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":1}}}\n\n"
                + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}\n\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"plan\"}}\n\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"signature_delta\",\"signature\":\"sig-abc\"}}\n\n"
                + "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":2}}\n\n"
                + "data: {\"type\":\"message_stop\"}\n\n";
        TestProvider p = run(sse);
        TLMsg done = p.doneEvent();
        Object raw = done != null ? done.getParam(AI_P_THINKINGBLOCKS) : null;
        List<Map<String, Object>> blocks = raw instanceof List
                ? (List<Map<String, Object>>) raw : null;
        check("done 带回 thinking 原始块", blocks != null && blocks.size() == 1);
        check("thinking 块含 text+signature",
                blocks != null && blocks.size() == 1
                        && "plan".equals(blocks.get(0).get("thinking"))
                        && "sig-abc".equals(blocks.get(0).get("signature")));
    }

    static TestProvider run(String sse) throws Exception {
        int port = serveOnce(sse);
        TestProvider p = new TestProvider();
        p.setApiBaseUrl("http://127.0.0.1:" + port);
        p.setDefaultModel("claude-sonnet-5-5");
        p.boot();
        p.completionStream("tester", msg());
        p.doneLatch.await(3, TimeUnit.SECONDS);
        return p;
    }

    static TLMsg msg() {
        return new TLMsg()
                .setParam(AI_P_SESSIONID, "sess-claude")
                .setParam(RESULTFOR, "sink")
                .setParam(RESULTACTION, "onStreamChunk")
                .setParam(AI_P_MESSAGEHISTORY, List.of(
                        new TLConversationHistory(TLConversationHistory.Role.user, "hi")));
    }

    static int serveOnce(String body) throws Exception {
        ServerSocket ss = new ServerSocket(0);
        Thread t = new Thread(() -> {
            try (ServerSocket server = ss; Socket s = server.accept()) {
                BufferedReader in = new BufferedReader(new InputStreamReader(
                        s.getInputStream(), StandardCharsets.US_ASCII));
                String line;
                while ((line = in.readLine()) != null && !line.isEmpty()) { /* drain headers */ }
                OutputStream out = s.getOutputStream();
                byte[] payload = body.getBytes(StandardCharsets.UTF_8);
                String head = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n"
                        + "Content-Length: " + payload.length + "\r\nConnection: close\r\n\r\n";
                out.write(head.getBytes(StandardCharsets.US_ASCII));
                out.write(payload);
                out.flush();
            } catch (Exception ignored) {
            }
        }, "claude-sse-test-server");
        t.setDaemon(true);
        t.start();
        return ss.getLocalPort();
    }

    static class TestProvider extends TLClaudeProvider {
        final List<TLMsg> events = new CopyOnWriteArrayList<>();
        final CountDownLatch doneLatch = new CountDownLatch(1);

        TestProvider() { super("claudeStreamTest"); }

        void boot() { init(); }

        @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
            events.add(msg);
            if (msg != null && msg.parseBoolean(AI_P_STREAMDONE, false)) doneLatch.countDown();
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
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
