package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLMsg;
import okhttp3.Callback;
import okhttp3.Request;

import java.util.List;

/**
 * 非流式 completion 请求的会话 tag 自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P1-5）：TLLlmProvider.cancel 只按 request.tag() == sessionId
 * 匹配；非流式 completion 走三参 buildHttpRequest(..., null) 不打 tag → /stop 取消不了
 * 正在阻塞读的同步调用（interrupt 打不断 OkHttp 阻塞读）。
 *
 * <p>失败以退出码 1 结束。
 */
public class TLLlmProviderNonStreamCancelTagSelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        FakeProvider p = new FakeProvider("tagTest");
        p.setApiBaseUrl("http://127.0.0.1:9");

        Request tagged = p.buildCompletionRequest("{}",
                new TLMsg().setParam(AI_P_SESSIONID, "sess-42"));
        Object tag = tagged.tag();
        check("非流式 completion 请求带 session tag",
                tag != null && "sess-42".equals(tag.toString()));

        Request noSid = p.buildCompletionRequest("{}", new TLMsg());
        check("无 sessionId 时不打 tag（避免误杀全局）", noSid.tag() == null);

        // 带 userId：tag 区分 (sessionId,userId)，同 sessionId 不同用户互不误取消
        Request taggedUser = p.buildCompletionRequest("{}",
                new TLMsg().setParam(AI_P_SESSIONID, "sess-42").setParam("userId", "u1"));
        Object utag = taggedUser.tag();
        check("带 userId 时 tag 含 sessionId+userId",
                utag != null && "sess-42|u1".equals(utag.toString()));
        check("取消匹配：同用户命中、异用户不命中",
                TLLlmProvider.matchesRequestTag(utag, "sess-42", "u1")
                        && !TLLlmProvider.matchesRequestTag(utag, "sess-42", "u2")
                        && !TLLlmProvider.matchesRequestTag(utag, "other", "u1"));
        check("取消方未带 userId 退化为按 sessionId 匹配",
                TLLlmProvider.matchesRequestTag(utag, "sess-42", null));
        check("旧的无 userId tag 兼容按 sessionId 匹配",
                TLLlmProvider.matchesRequestTag(tag, "sess-42", "u1")
                        && !TLLlmProvider.matchesRequestTag(tag, "sess-other", "u1"));

        System.out.println("[TLLlmProviderNonStreamCancelTagSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static class FakeProvider extends TLLlmProvider {
        FakeProvider(String name) { super(name); }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) { return null; }
        @Override protected TLMsg completion(Object fromWho, TLMsg msg) { return null; }
        @Override protected TLMsg completionStream(Object fromWho, TLMsg msg) { return null; }
        @Override protected TLMsg listModels(Object fromWho, TLMsg msg) { return createMsg(); }
        @Override protected Callback createStreamCallback(String resultFor, String resultAction,
                                                           String sessionId, TLMsg msg) { return null; }
        @Override public String buildRequestBody(TLMsg msg, List<TLConversationHistory> messages,
                                                 List<TLFunctionDefinition> tools, boolean stream) { return "{}"; }
        @Override public TLMsg parseResponse(String responseBody, TLMsg originalMsg) { return originalMsg; }
        @Override protected String getCompletionsPath() { return "/v1/chat/completions"; }
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
