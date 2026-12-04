package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.HashMap;

/**
 * 输出护栏配置重载残留自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P1-3）：setModuleParams 只对存在的 key 赋值、parseRules 无规则时
 * 直接 return —— 配置里删掉 rules/llmJudge 后旧阈值/禁词/审查开关继续生效。
 *
 * <p>失败退出码 1。
 */
public class TLOutputGuardReloadSelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        TestGuard g = new TestGuard();
        HashMap<String, String> cfg = new HashMap<>();
        cfg.put("rules", "amountLimit:100;forbiddenTerms:secret;maxLength:20");
        g.boot(cfg);

        String out1 = validate(g, "价格200元 secret 这段文字很长很长很长");
        check("旧配置生效：金额超限告警", out1.contains("超限"));
        check("旧配置生效：禁词被替换", out1.contains("***"));
        check("旧配置生效：超长截断", out1.contains("已截断"));

        // 模拟重载后配置删除（params 为空）
        g.boot(new HashMap<>());
        String out2 = validate(g, "价格200元 secret 这段文字很长很长很长");
        check("重载后旧金额规则不再生效", !out2.contains("超限"));
        check("重载后旧禁词不再生效", !out2.contains("***") && out2.contains("secret"));
        check("重载后旧截断不再生效", !out2.contains("已截断"));

        System.out.println("[TLOutputGuardReloadSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static String validate(TestGuard g, String text) {
        TLMsg r = g.checkMsgAction(null, new TLMsg().setAction("validateOutput")
                .setParam(AI_P_RESPONSE, text));
        return r.getStringParam(AI_P_RESPONSE, "");
    }

    static class TestGuard extends TLOutputGuard {
        TestGuard() { super("outputGuardReloadTest"); }
        void boot(HashMap<String, String> p) {
            params = p;
            setModuleParams();
        }
        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
