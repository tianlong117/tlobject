package cn.tianlong.tlobject.aiagent.approval;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.aiagent.test.TLTestApprovalReviewer;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 审批审查人异常/空响应自测（2026-12-28 审计修复，runnable main，无 JUnit）。
 *
 * <p>旧实现 reviewer.requestApproval 无 try/catch 也不判 null：审查人抛异常/返回 null 时
 * 请求永久停在 PENDING（并占住 500 容量，满了之后整个审批瘫痪）。现异常按系统错误收口
 * （state=unavailable，移出 pending 进 decided，RESULT=false 且提示可重试，不当成用户拒绝）。
 */
public class ApprovalReviewerFailureSelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    static class TestGate extends TLApprovalModule {
        TestGate() { super("reviewerFailureSelfTest"); }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
        @Override public void putLog(TLMsg msg, LogLevel logLevel, String tag) { }

        @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
            return createMsg().setParam(IGNOREMODULEISNULL, false);
        }

        TestGate boot() {
            params = new HashMap<>();
            params.put("reviewerClass", TLTestApprovalReviewer.class.getName());
            params.put("reviewerStrategy", "sync");
            params.put("approvalTimeoutMs", "0");
            params.put("approvalPendingTtlMs", "0");
            setModuleParams();
            init();
            return this;
        }
    }

    static void setReviewer(TLApprovalModule gate, IApprovalReviewer r) throws Exception {
        Field f = TLApprovalModule.class.getDeclaredField("reviewer");
        f.setAccessible(true);
        f.set(gate, r);
    }

    @SuppressWarnings("unchecked")
    static int pendingSize(TLApprovalModule gate) throws Exception {
        Field f = TLApprovalModule.class.getDeclaredField("pendingApprovals");
        f.setAccessible(true);
        return ((Map<String, ?>) f.get(gate)).size();
    }

    static TLMsg request(String toolName, String sessionId) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("operation", "delete");
        args.put("path", "/tmp/x");
        return new TLMsg().setAction(APPROVAL_REQUEST)
                .setParam("toolName", toolName)
                .setParam("toolArgs", args)
                .setParam("toolCallId", "call-rf-1")
                .setParam("forceApproval", true)
                .setParam("ruleId", "path_access")
                .setParam("operation", "delete")
                .setParam("description", "reviewer failure test")
                .setSystemParam(AI_P_SESSIONID, sessionId)
                .setSystemParam("rootSessionId", sessionId)
                .setSystemParam(AI_P_ROUNDID, "round1");
    }

    public static void main(String[] args) throws Exception {
        // 1) 审查人抛异常 → 不抛给上层、不滞留 PENDING，按 UNAVAILABLE 收口
        TestGate gate = new TestGate().boot();
        setReviewer(gate, req -> { throw new RuntimeException("reviewer boom"); });
        TLMsg r1 = gate.getMsg(null, request("path_access", "sess-rf1"));
        check("1a 审查人异常不抛出", r1 != null);
        check("1b 结果 RESULT=false 且 state=unavailable",
                r1 != null && !r1.parseBoolean(RESULT, true)
                        && TLApprovalRequest.UNAVAILABLE.equals(r1.getStringParam(AI_P_APPROVAL_STATE, "")));
        check("1c 提示不是用户拒绝（可重试）",
                r1 != null && r1.getStringParam(AI_P_SKILLOUTPUT, "").contains("请稍后重试"));
        check("1d 请求已移出 pendingApprovals（不占容量）", pendingSize(gate) == 0);
        TLMsg q1 = gate.getMsg(null, new TLMsg().setAction(APPROVAL_QUERY)
                .setParam(AI_P_APPROVAL_ID, r1.getStringParam(AI_P_APPROVAL_ID, "")));
        check("1e UNAVAILABLE 查询 decision=lost（旧实现落 default=pending 被当未决重等）",
                q1 != null && "lost".equals(q1.getStringParam("decision", "")));

        // 2) 审查人返回 null → 同样收口（旧实现 NPE）
        TestGate gate2 = new TestGate().boot();
        setReviewer(gate2, req -> null);
        TLMsg r2 = gate2.getMsg(null, request("path_access", "sess-rf2"));
        check("2a 审查人返回 null 不 NPE 且收口为 unavailable",
                r2 != null && !r2.parseBoolean(RESULT, true)
                        && TLApprovalRequest.UNAVAILABLE.equals(r2.getStringParam(AI_P_APPROVAL_STATE, "")));
        check("2b 不做成用户拒绝（REJECTED 会让 agent 放弃调用）",
                !TLApprovalRequest.REJECTED.equals(r2.getStringParam(AI_P_APPROVAL_STATE, "")));
        check("2c 请求已移出 pendingApprovals", pendingSize(gate2) == 0);

        // 3) 正常审查人（返回 pending）不受影响
        TestGate gate3 = new TestGate().boot();
        setReviewer(gate3, req -> gate3.createMsg().setParam(AI_P_APPROVAL_STATE, TLApprovalRequest.PENDING));
        TLMsg r3 = gate3.getMsg(null, request("path_access", "sess-rf3"));
        check("3 正常 pending 仍走原路径",
                r3 != null && TLApprovalRequest.PENDING.equals(r3.getStringParam(AI_P_APPROVAL_STATE, ""))
                        && pendingSize(gate3) == 1);

        System.out.println("[ApprovalReviewerFailureSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
