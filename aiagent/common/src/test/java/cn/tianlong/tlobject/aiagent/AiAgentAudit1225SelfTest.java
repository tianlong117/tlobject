package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.aiagent.approval.TLApprovalModule;
import cn.tianlong.tlobject.aiagent.approval.TLApprovalRequest;
import cn.tianlong.tlobject.aiagent.test.TLTestApprovalReviewer;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Agent 分析 1225-1 核实修复自测（runnable main，无 JUnit）。
 *
 * <p>覆盖：
 * <ul>
 *   <li>#2 path_access 审批断点恢复校验：审批记录 toolName 是占位串，不能与真实工具名比对；
 *       来源由 ruleId 判定（旧记录回落 toolName）；静态审批工具名不符仍拒绝；</li>
 *   <li>#6 恢复校验比对 userId（跨用户重放拒绝）；</li>
 *   <li>#7 含冒号的自定义 sessionId 归一化：已登记根会话不再被截断（tenantA/tenantB 不串台），
 *       派生会话按精确映射归到根会话；未登记的旧调用方保留冒号兜底；</li>
 *   <li>#8 授权按 userId 隔离：alice 的会话级授权不自动批准同会话 bob 的排队请求；</li>
 *   <li>#2 审批响应回传 ruleId。</li>
 * </ul>
 * 失败退出码 1。
 */
public class AiAgentAudit1225SelfTest implements TLAiAgentParamString {

    static int passed = 0, failed = 0;

    /** 工厂无关的独立审批模块（同 TLApprovalModuleForcedSelfTest 的 TestGate 模式） */
    static class TestGate extends TLApprovalModule {
        TestGate() { super("audit1225ApprovalTest"); }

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

    public static void main(String[] args) {
        testVerifyApprovalResume();
        testRuleIdInQuery();
        testGrantUserIdIsolation();
        testColonSessionResolution();
        System.out.println("[AiAgentAudit1225SelfTest] 通过=" + passed + " 失败=" + failed);
        if (failed > 0) System.exit(1);
    }

    // ==================== #2/#6 恢复校验 ====================

    static void testVerifyApprovalResume() {
        TLToolCall realCall = new TLToolCall("tc-1", "file_operation", new LinkedHashMap<>());

        TLMsg pathApproval = new TLMsg()
                .setParam("sessionId", "s1").setParam("rootSessionId", "s1")
                .setParam("toolCallId", "tc-1").setParam("userId", "alice")
                .setParam(AI_P_APPROVAL_TOOLNAME, "path_access").setParam("ruleId", "path_access");
        check("path_access（ruleId）不因 toolName 占位失败",
                TLAiAgent.verifyApprovalResume(pathApproval, realCall, "s1", "s1", "alice") == null);

        TLMsg legacyPath = new TLMsg()
                .setParam("sessionId", "s1").setParam("toolCallId", "tc-1")
                .setParam(AI_P_APPROVAL_TOOLNAME, "path_access");   // 旧记录没有 ruleId 字段
        check("path_access 旧记录（无 ruleId，回落 toolName）仍放行",
                TLAiAgent.verifyApprovalResume(legacyPath, realCall, "s1", "s1", "") == null);

        TLMsg staticApproval = new TLMsg()
                .setParam("sessionId", "s1").setParam("toolCallId", "tc-1")
                .setParam(AI_P_APPROVAL_TOOLNAME, "word").setParam("ruleId", "file_operation:delete");
        check("静态审批 toolName 与真实调用不符 → 拒绝",
                TLAiAgent.verifyApprovalResume(staticApproval, realCall, "s1", "s1", "") != null);

        TLMsg sameTool = new TLMsg()
                .setParam("sessionId", "s1").setParam("toolCallId", "tc-1")
                .setParam(AI_P_APPROVAL_TOOLNAME, "file_operation").setParam("ruleId", "file_operation:delete");
        check("静态审批 toolName 相符 → 通过",
                TLAiAgent.verifyApprovalResume(sameTool, realCall, "s1", "s1", "") == null);

        TLMsg otherUser = new TLMsg()
                .setParam("sessionId", "s1").setParam("toolCallId", "tc-1")
                .setParam(AI_P_APPROVAL_TOOLNAME, "file_operation").setParam("userId", "alice");
        check("userId 不符（跨用户重放）→ 拒绝",
                TLAiAgent.verifyApprovalResume(otherUser, realCall, "s1", "s1", "bob") != null);
        check("userId 相符 → 通过",
                TLAiAgent.verifyApprovalResume(otherUser, realCall, "s1", "s1", "alice") == null);

        TLMsg otherSid = new TLMsg()
                .setParam("sessionId", "s2").setParam("toolCallId", "tc-1")
                .setParam(AI_P_APPROVAL_TOOLNAME, "file_operation");
        check("sessionId 不符 → 拒绝",
                TLAiAgent.verifyApprovalResume(otherSid, realCall, "s1", "s1", "") != null);

        TLMsg otherTc = new TLMsg()
                .setParam("sessionId", "s1").setParam("toolCallId", "tc-other")
                .setParam(AI_P_APPROVAL_TOOLNAME, "file_operation");
        check("toolCallId 不符 → 拒绝",
                TLAiAgent.verifyApprovalResume(otherTc, realCall, "s1", "s1", "") != null);

        check("isPathAccessApproval 以 ruleId 为准",
                TLAiAgent.isPathAccessApproval(new TLMsg().setParam("ruleId", "path_access")
                        .setParam(AI_P_APPROVAL_TOOLNAME, "file_operation"))
                        && !TLAiAgent.isPathAccessApproval(new TLMsg()
                                .setParam("ruleId", "file_operation:delete")
                                .setParam(AI_P_APPROVAL_TOOLNAME, "path_access"))
                        && TLAiAgent.isPathAccessApproval(new TLMsg().setParam(AI_P_APPROVAL_TOOLNAME, "path_access")));
    }

    // ==================== #2 响应回传 ruleId ====================

    static void testRuleIdInQuery() {
        TLTestApprovalReviewer.reset();
        TestGate gate = new TestGate().boot();
        TLMsg req = request(true, "path_access", args("operation", "write", "path", "/tmp/x"),
                "path_access", "write", "sess-rule", "userA");
        TLMsg r = gate.getMsg(null, req);
        String aid = r.getStringParam(AI_P_APPROVAL_ID, "");
        TLMsg q = gate.getMsg(null, new TLMsg().setAction(APPROVAL_QUERY)
                .setParam(AI_P_APPROVAL_ID, aid));
        check("审批查询响应带 ruleId=path_access",
                "path_access".equals(q.getStringParam("ruleId", "")));
        check("审批查询响应带 userId",
                "userA".equals(q.getStringParam("userId", "")));
    }

    // ==================== #8 授权按 userId 隔离 ====================

    static void testGrantUserIdIsolation() {
        TLTestApprovalReviewer.reset();
        TestGate gate = new TestGate().boot();
        TLMsg r = gate.getMsg(null, request(true, "path_access",
                args("operation", "write", "path", "/tmp/alice1.txt"),
                "path_access", "write", "sess-ugrant", "alice"));
        String aid = r.getStringParam(AI_P_APPROVAL_ID, "");
        TLMsg ap = gate.getMsg(null, new TLMsg().setAction(APPROVAL_APPROVE)
                .setParam(AI_P_APPROVAL_ID, aid).setParam(AI_P_APPROVAL_SCOPE, "session")
                .setParam("userId", "alice"));
        check("alice 批准成功", ap.parseBoolean(RESULT, false));

        TLMsg bobReq = gate.getMsg(null, request(true, "path_access",
                args("operation", "write", "path", "/tmp/bob1.txt"),
                "path_access", "write", "sess-ugrant", "bob"));
        check("同会话 bob 的请求不被 alice 授权自动批准",
                TLApprovalRequest.PENDING.equals(bobReq.getStringParam(AI_P_APPROVAL_STATE, "")));

        TLMsg aliceReq = gate.getMsg(null, request(true, "path_access",
                args("operation", "write", "path", "/tmp/alice2.txt"),
                "path_access", "write", "sess-ugrant", "alice"));
        check("同会话 alice 的后续请求被自动批准",
                TLApprovalRequest.APPROVED.equals(aliceReq.getStringParam(AI_P_APPROVAL_STATE, "")));
    }

    // ==================== #7 含冒号 sessionId 归一化 ====================

    static void testColonSessionResolution() {
        TLTestApprovalReviewer.reset();
        TestGate gate = new TestGate().boot();
        String sidA = "tenantA:user:sess1";
        String sidB = "tenantB:user:sess1";
        TLMsg r = gate.getMsg(null, request(true, "path_access",
                args("operation", "write", "path", "/tmp/ta.txt"),
                "path_access", "write", sidA, ""));
        String aid = r.getStringParam(AI_P_APPROVAL_ID, "");
        gate.getMsg(null, new TLMsg().setAction(APPROVAL_APPROVE)
                .setParam(AI_P_APPROVAL_ID, aid).setParam(AI_P_APPROVAL_SCOPE, "session"));

        TLMsg same = gate.getMsg(null, request(true, "path_access",
                args("operation", "write", "path", "/tmp/ta2.txt"),
                "path_access", "write", sidA, ""));
        check("含冒号会话本会话授权命中（不被截成 sess1）",
                TLApprovalRequest.APPROVED.equals(same.getStringParam(AI_P_APPROVAL_STATE, "")));

        TLMsg otherTenant = gate.getMsg(null, request(true, "path_access",
                args("operation", "write", "path", "/tmp/tb.txt"),
                "path_access", "write", sidB, ""));
        check("不同租户同名后缀会话不串台（tenantB 仍需审批）",
                TLApprovalRequest.PENDING.equals(otherTenant.getStringParam(AI_P_APPROVAL_STATE, "")));

        // 派生会话（组/工作流成员）：精确映射归到根会话
        TLMsg realDerived = gate.getMsg(null, requestWithRoot(true, "path_access",
                args("operation", "write", "path", "/tmp/td2.txt"),
                "path_access", "write", "grp_member:" + sidA, sidA, ""));
        check("派生会话按 rootSessionId 精确归到含冒号根会话 → 授权命中",
                TLApprovalRequest.APPROVED.equals(realDerived.getStringParam(AI_P_APPROVAL_STATE, "")));

        // 未登记过 rootSessionId 的历史调用方：保留最后一个冒号兜底
        TestGate gate2 = new TestGate().boot();
        TLMsg legacy = gate2.getMsg(null, requestNoRoot(true, "path_access",
                args("operation", "write", "path", "/tmp/lg.txt"),
                "path_access", "write", "member:root-legacy", ""));
        String legacyId = legacy.getStringParam(AI_P_APPROVAL_ID, "");
        gate2.getMsg(null, new TLMsg().setAction(APPROVAL_APPROVE)
                .setParam(AI_P_APPROVAL_ID, legacyId).setParam(AI_P_APPROVAL_SCOPE, "session"));
        TLMsg legacyRootReq = gate2.getMsg(null, requestNoRoot(true, "path_access",
                args("operation", "write", "path", "/tmp/lg2.txt"),
                "path_access", "write", "root-legacy", ""));
        // M-A1：去掉冒号截断兜底——未登记派生会话不再归并到冒号后根会话（防跨租户串台）
        check("M-A1 未登记派生会话不作冒号截断归并（不再命中 root-legacy 授权）",
                !TLApprovalRequest.APPROVED.equals(legacyRootReq.getStringParam(AI_P_APPROVAL_STATE, "")));
    }

    // ==================== 夹具 ====================

    private static TLMsg request(boolean forced, String toolName, Map<String, Object> args,
                                 String ruleId, String operation, String sessionId, String userId) {
        return requestWithRoot(forced, toolName, args, ruleId, operation, sessionId, sessionId, userId);
    }

    private static TLMsg requestWithRoot(boolean forced, String toolName, Map<String, Object> args,
                                         String ruleId, String operation, String sessionId,
                                         String rootSessionId, String userId) {
        TLMsg m = new TLMsg().setAction(APPROVAL_REQUEST)
                .setParam(AI_P_APPROVAL_TOOLNAME, toolName)
                .setParam("toolArgs", args)
                .setParam("toolCallId", "call-" + Math.abs(java.util.Objects.hash(
                        toolName, args, sessionId, userId)))
                .setSystemParam(AI_P_SESSIONID, sessionId)
                .setSystemParam("rootSessionId", rootSessionId)
                .setSystemParam(AI_P_ROUNDID, "round1");
        if (forced) m.setParam(AI_P_APPROVAL_FORCE, true);
        if (ruleId != null) m.setParam(AI_P_APPROVAL_RULEID, ruleId);
        if (operation != null) m.setParam("operation", operation);
        if (userId != null && !userId.isEmpty()) m.setSystemParam("userId", userId);
        return m;
    }

    private static TLMsg requestNoRoot(boolean forced, String toolName, Map<String, Object> args,
                                       String ruleId, String operation, String sessionId, String userId) {
        TLMsg m = new TLMsg().setAction(APPROVAL_REQUEST)
                .setParam(AI_P_APPROVAL_TOOLNAME, toolName)
                .setParam("toolArgs", args)
                .setParam("toolCallId", "call-" + Math.abs(java.util.Objects.hash(
                        toolName, args, sessionId, userId)))
                .setSystemParam(AI_P_SESSIONID, sessionId)
                .setSystemParam(AI_P_ROUNDID, "round1");
        if (forced) m.setParam(AI_P_APPROVAL_FORCE, true);
        if (ruleId != null) m.setParam(AI_P_APPROVAL_RULEID, ruleId);
        if (operation != null) m.setParam("operation", operation);
        if (userId != null && !userId.isEmpty()) m.setSystemParam("userId", userId);
        return m;
    }

    private static Map<String, Object> args(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("[PASS] " + name); }
        else { failed++; System.out.println("[FAIL] " + name); }
    }
}
