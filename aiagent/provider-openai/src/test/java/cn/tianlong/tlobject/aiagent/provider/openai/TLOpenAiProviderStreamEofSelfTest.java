package cn.tianlong.tlobject.aiagent.provider.openai;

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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * OpenAI 流式 SSE 收尾自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P1-6）：doneMsg 只在收到 {@code data: [DONE]} 时发送；
 * 服务端/网关正常 EOF 但没发终止标记时，既不 done 也不 error，ChatTurn 侧
 * StreamHandle.await 只能等满 600s，且累积正文/tool_calls 全丢。
 *
 * <p>用本机 ServerSocket 喂一段 SSE（无第三方依赖）。失败退出码 1。
 */
public class TLOpenAiProviderStreamEofSelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        testEofWithoutDoneSendsDone();
        testDoneSendsExactlyOnce();
        testSseDataWithoutSpaceAndMultiline();
        testStreamUsage();
        testToolCallIndexJumpPlaceholder();
        testMidStreamReaderFailureSendsStreamError();
        System.out.println("[TLOpenAiProviderStreamEofSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testEofWithoutDoneSendsDone() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"hello\"},\"finish_reason\":null}]}\n\n";
        int port = serveOnce(sse);
        TestProvider p = provider(port);
        p.completionStream("tester", msg());
        boolean got = p.doneLatch.await(3, TimeUnit.SECONDS);

        check("EOF 未收到 [DONE] 时仍发 done（不再等 600s）", got);
        TLMsg done = p.doneEvent();
        check("done 携带累积正文 hello",
                done != null && "hello".equals(done.getStringParam(AI_P_RESPONSE, "")));
        check("done 标记 finish_reason=incomplete",
                done != null && "incomplete".equals(done.getStringParam(AI_P_FINISH_REASON, "")));
    }

    static void testDoneSendsExactlyOnce() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
        int port = serveOnce(sse);
        TestProvider p = provider(port);
        p.completionStream("tester", msg());
        boolean got = p.doneLatch.await(3, TimeUnit.SECONDS);
        Thread.sleep(200);   // 给 EOF 收尾留时间：doneSent 必须防重复

        check("[DONE] 路径发 done", got);
        check("[DONE] 后 EOF 不再重复发 done", p.doneCount() == 1);
        TLMsg done = p.doneEvent();
        check("[DONE] 路径保留 finish_reason=stop",
                done != null && "stop".equals(done.getStringParam(AI_P_FINISH_REASON, "")));
        check("[DONE] 路径正文完整",
                done != null && "hi".equals(done.getStringParam(AI_P_RESPONSE, "")));
    }

    /** P1-8：data: 后无空格 / 多行 data 事件 / event: 行混排都必须正确解析。 */
    static void testSseDataWithoutSpaceAndMultiline() throws Exception {
        String sse = "event: message\n"
                + "data:{\"choices\":[{\"delta\":{\"content\":\"A\"},\"finish_reason\":null}]}\n\n"
                + "data: {\"choices\":\n"
                + "data: [{\"delta\":{\"content\":\"B\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
        int port = serveOnce(sse);
        TestProvider p = provider(port);
        p.completionStream("tester", msg());
        boolean got = p.doneLatch.await(3, TimeUnit.SECONDS);

        check("无空格 data: 事件被解析", got);
        TLMsg done = p.doneEvent();
        check("多行 data 事件被拼接解析",
                done != null && "AB".equals(done.getStringParam(AI_P_RESPONSE, "")));
        check("多行事件保留 finish_reason",
                done != null && "stop".equals(done.getStringParam(AI_P_FINISH_REASON, "")));
    }

    /** P2：include_usage 的流式 usage 块要回填 token/缓存统计。 */
    static void testStreamUsage() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":7,"
                + "\"total_tokens\":18,\"prompt_cache_hit_tokens\":3}}\n\n"
                + "data: [DONE]\n\n";
        TestProvider p = provider(serveOnce(sse));
        p.completionStream("tester", msg());
        p.doneLatch.await(3, TimeUnit.SECONDS);
        TLMsg done = p.doneEvent();
        check("流式 usage promptTokens", done != null
                && done.getIntParam(AI_P_PROMPTTOKENS, -1) == 11);
        check("流式 usage completionTokens", done != null
                && done.getIntParam(AI_P_COMPLETIONTOKENS, -1) == 7);
        check("流式 usage totalTokens", done != null
                && done.getIntParam(AI_P_TOTALTOKENS, -1) == 18);
        check("流式 usage cacheHitTokens", done != null
                && done.getIntParam(AI_P_CACHEHITTOKENS, -1) == 3);
    }

    /** P2：tool_calls index 跳跃产生的空占位不得作为假工具调用下发。 */
    @SuppressWarnings("unchecked")
    static void testToolCallIndexJumpPlaceholder() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":1,"
                + "\"id\":\"t1\",\"type\":\"function\",\"function\":{\"name\":\"todo\","
                + "\"arguments\":\"{}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: [DONE]\n\n";
        TestProvider p = provider(serveOnce(sse));
        p.completionStream("tester", msg());
        p.doneLatch.await(3, TimeUnit.SECONDS);
        TLMsg done = p.doneEvent();
        List<?> calls = done != null ? (List<?>) done.getParam(AI_P_TOOLCALLS) : null;
        check("index 跳跃只保留真实 tool call", calls != null && calls.size() == 1);
        check("保留的 tool call 名称正确",
                calls != null && calls.size() == 1
                        && "todo".equals(((TLToolCall) calls.get(0)).getFunctionName()));
    }

    /**
     * 2026-12-12：进入 onResponse 后 OkHttp 不再回调 onFailure（4.x completedNormally 语义），
     * 读流中途断连若被吞掉，Agent 侧 StreamHandle 只能等满 600s。现在读循环 catch 后主动
     * 补一帧 streamError。用"声明比实际发送更多字节后关闭"制造 unexpected end of stream。
     */
    static void testMidStreamReaderFailureSendsStreamError() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"par\"},\"finish_reason\":null}]}\n\n";
        TestProvider p = provider(serveTruncated(sse));
        p.completionStream("tester", msg());
        boolean got = p.errorLatch.await(5, TimeUnit.SECONDS);
        check("读流中途断连时发 streamError（不再等 600s）", got);
        TLMsg err = p.errorEvent();
        check("streamError 带非空错误信息", err != null
                && err.getStringParam(AI_P_STREAMERROR, null) != null
                && !err.getStringParam(AI_P_STREAMERROR, "").isEmpty());
        check("streamError 后不再补发 done", !p.doneLatch.await(300, TimeUnit.MILLISECONDS));
    }

    static TLMsg msg() {
        return new TLMsg()
                .setParam(AI_P_SESSIONID, "sess-eof")
                .setParam(RESULTFOR, "sink")
                .setParam(RESULTACTION, "onStreamChunk")
                .setParam(AI_P_MESSAGEHISTORY, List.of(
                        new TLConversationHistory(TLConversationHistory.Role.user, "hi")));
    }

    static TestProvider provider(int port) {
        TestProvider p = new TestProvider();
        p.setApiBaseUrl("http://127.0.0.1:" + port);
        p.setDefaultModel("test-model");
        p.boot();
        return p;
    }

    /** 接受一个连接，读掉请求头，回一段 SSE 后关闭（EOF）。 */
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
        }, "sse-test-server");
        t.setDaemon(true);
        t.start();
        return ss.getLocalPort();
    }

    /** 声明比实际发送更多字节后关闭：客户端读到流尾抛 IOException（模拟网关中途断连）。 */
    static int serveTruncated(String body) throws Exception {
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
                        + "Content-Length: " + (payload.length + 64) + "\r\nConnection: close\r\n\r\n";
                out.write(head.getBytes(StandardCharsets.US_ASCII));
                out.write(payload);
                out.flush();
                // 不发满 Content-Length 就关闭 → 客户端 read 抛 unexpected end of stream
            } catch (Exception ignored) {
            }
        }, "sse-test-truncated");
        t.setDaemon(true);
        t.start();
        return ss.getLocalPort();
    }

    static class TestProvider extends TLOpenAiProvider {
        final List<TLMsg> events = new CopyOnWriteArrayList<>();
        final CountDownLatch doneLatch = new CountDownLatch(1);
        final CountDownLatch errorLatch = new CountDownLatch(1);

        TestProvider() { super("streamEofTest"); }

        void boot() { init(); }

        @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
            events.add(msg);
            if (msg != null && msg.parseBoolean(AI_P_STREAMDONE, false)) doneLatch.countDown();
            if (msg != null && msg.containsParam(AI_P_STREAMERROR)) errorLatch.countDown();
            return createMsg().setParam(RESULT, true);
        }

        TLMsg errorEvent() {
            for (TLMsg m : events)
                if (m != null && m.containsParam(AI_P_STREAMERROR)) return m;
            return null;
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }

        TLMsg doneEvent() {
            for (TLMsg m : events)
                if (m != null && m.parseBoolean(AI_P_STREAMDONE, false)) return m;
            return null;
        }

        long doneCount() {
            return events.stream()
                    .filter(m -> m != null && m.parseBoolean(AI_P_STREAMDONE, false)).count();
        }
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
