package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

/**
 * stopChat 级联停止的 LLM_CANCEL 自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-11-30）：cascade 模式曾跳过 LLM_CANCEL（担心子 agent 共享 Provider 误杀
 * 其他会话）。但 {@code TLLlmProvider.cancel} 已按 sessionId tag 精确匹配（每会话单独打 tag），
 * 跳过反而让组/工作流派生 sid 的成员在非流式调用中只能靠 interrupt——interrupt 打不断
 * OkHttp 阻塞读，停止要等到本次 HTTP 返回/超时。
 *
 * <p>本测试只验证消息契约：stopChat 在 cascade=true / false 两种模式下都必须向 provider
 * 发送带 sessionId 的 LLM_CANCEL。失败以退出码 1 结束。
 */
public class TLAiAgentStopChatCascadeSelfTest implements TLAiAgentParamString {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        // 不启动工厂：日志全部丢弃（与 TLAiAgentSteerChatSelfTest 同款）
        TLAiAgent agent = new TLAiAgent("stopCascadeSelftest") {
            @Override public void putLog(String content, LogLevel logLevel) { }
            @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        };
        TLLlmProviderDecoratorCancelSelfTest.FakeProvider provider =
                new TLLlmProviderDecoratorCancelSelfTest.FakeProvider("fakeProvider");
        agent.llmProvider = provider;

        // 1) cascade=true：级联停止仍要发 LLM_CANCEL（本修复的契约）
        TLMsg r1 = agent.stopChat(agent, new TLMsg().setAction("stopChat")
                .setParam(AI_P_SESSIONID, "cascadeSid").setParam("cascade", true));
        check("cascade stop 返回 RESULT", r1.parseBoolean(RESULT, false));
        check("cascade stop 发送 LLM_CANCEL", provider.cancelCalled);
        check("cascade cancel 带 sessionId", "cascadeSid".equals(provider.lastCancelSessionId));

        // 2) 非 cascade：回归不破坏
        provider.cancelCalled = false;
        provider.lastCancelSessionId = null;
        TLMsg r2 = agent.stopChat(agent, new TLMsg().setAction("stopChat")
                .setParam(AI_P_SESSIONID, "plainSid"));
        check("普通 stop 返回 RESULT", r2.parseBoolean(RESULT, false));
        check("普通 stop 仍发送 LLM_CANCEL", provider.cancelCalled);
        check("普通 cancel 带 sessionId", "plainSid".equals(provider.lastCancelSessionId));

        // 3) 无 provider 时不 NPE（toolExecutor 也缺省为 null，走跳过分支）
        TLAiAgent bare = new TLAiAgent("stopCascadeBareSelftest") {
            @Override public void putLog(String content, LogLevel logLevel) { }
            @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        };
        TLMsg r3 = bare.stopChat(bare, new TLMsg().setAction("stopChat")
                .setParam(AI_P_SESSIONID, "bareSid"));
        check("无 provider 时 stopChat 不抛异常且返回 RESULT", r3.parseBoolean(RESULT, false));

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("[PASS] " + name);
        } else {
            failed++;
            System.out.println("[FAIL] " + name);
        }
    }
}
