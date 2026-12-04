package cn.tianlong.tlobject.aiagent.evals;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.LinkedHashMap;

/**
 * 评测失败不得假 PASS 自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P1-13/17）：旧逻辑只在 {@code RESULT=false 且 response 为空}
 * 时置 error；失败但带错误文案时 error 保持 null，无判据用例按
 * {@code passed = error == null} 判为 PASS——基线对比也不会标红。
 *
 * <p>失败退出码 1。
 */
public class TLEvalsFailureNotPassSelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        TestEvals ev = new TestEvals();

        ev.fake = new TLMsg().setParam(RESULT, false)
                .setParam(AI_P_SKILLOUTPUT, "boom: skill failed");
        TLEvalRunResult skill = ev.runSingleCase(skillCase());
        check("skill RESULT=false 带错误文案：不得判 PASS", !skill.passed);
        check("skill RESULT=false 带错误文案：记录 error", skill.error != null);

        ev.fake = new TLMsg().setParam(RESULT, false)
                .setParam(AI_P_RESPONSE, "boom: agent failed");
        TLEvalRunResult chat = ev.runSingleCase(chatCase());
        check("agent chat RESULT=false 带错误文案：不得判 PASS", !chat.passed);
        check("agent chat RESULT=false 带错误文案：记录 error", chat.error != null);

        // 回归：成功且无判据仍按通过
        ev.fake = new TLMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, "ok");
        TLEvalRunResult ok = ev.runSingleCase(chatCase());
        check("成功 + 无判据仍判 PASS", ok.passed && ok.error == null);

        System.out.println("[TLEvalsFailureNotPassSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static TLEvalCase skillCase() {
        TLEvalCase c = new TLEvalCase();
        c.id = "skill-fail";
        c.name = "skill 失败带文案";
        c.callType = "skill_execute";
        c.input = new LinkedHashMap<>();
        return c;
    }

    static TLEvalCase chatCase() {
        TLEvalCase c = new TLEvalCase();
        c.id = "chat-fail";
        c.name = "chat 失败带文案";
        c.callType = "agent_chat";
        c.input = "hi";
        return c;
    }

    static class TestEvals extends TLEvalsModule {
        TLMsg fake;
        TestEvals() { super("evalsFailureTest"); }
        @Override protected TLMsg sendToTarget(String targetName, TLMsg msg) { return fake; }
        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
