package cn.tianlong.tlobject.aiagent.approval;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.aiagent.approval.TLApprovalModule;
import cn.tianlong.tlobject.aiagent.test.TLTestApprovalReviewer;
import cn.tianlong.tlobject.base.TLMsg;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 审批决策归属校验自测（1214-3 安全修复，runnable main，无 JUnit）。
 *
 * <p>覆盖：带 userId 的审批请求必须由同一 userId 批准/拒绝/放弃/转断点；
 * 缺身份与错身份均拒绝且不改状态；查询响应带回 sessionId/rootSessionId/toolCallId/userId
 * （供恢复路径校验归属）；历史无属主请求保持内部兼容。</p>
 */
public class TLAudit1214ApprovalOwnershipSelfTest implements TLAiAgentParamString {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        TLTestApprovalReviewer.reset();
        TLApprovalModuleForcedSelfTest.TestGate gate =
                new TLApprovalModuleForcedSelfTest.TestGate().boot();

        TLMsg req = new TLMsg().setAction(APPROVAL_REQUEST)
                .setParam("toolName", "path_access")
                .setParam("toolArgs", new LinkedHashMap<>())
                .setParam("toolCallId", "tc-owner-1")
                .setParam(AI_P_APPROVAL_FORCE, true)
                .setParam(AI_P_APPROVAL_RULEID, "path_access")
                .setParam("operation", "write")
                .setSystemParam(AI_P_SESSIONID, "sess-owner")
                .setSystemParam("rootSessionId", "sess-owner")
                .setSystemParam("userId", "alice")
                .setSystemParam(AI_P_ROUNDID, "r1");
        TLMsg resp = gate.getMsg(null, req);
        String aid = resp.getStringParam(AI_P_APPROVAL_ID, "");
        check("请求 pending", TLApprovalRequest.PENDING.equals(resp.getStringParam(AI_P_APPROVAL_STATE, ""))
                && !aid.isEmpty());

        TLMsg q = gate.getMsg(null, new TLMsg().setAction(APPROVAL_QUERY)
                .setParam(AI_P_APPROVAL_ID, aid));
        check("查询响应带归属字段",
                "sess-owner".equals(q.getStringParam("sessionId", ""))
                        && "sess-owner".equals(q.getStringParam("rootSessionId", ""))
                        && "tc-owner-1".equals(q.getStringParam("toolCallId", ""))
                        && "alice".equals(q.getStringParam("userId", "")));

        // 缺 actor：拒绝
        TLMsg noActor = gate.getMsg(null, new TLMsg().setAction(APPROVAL_APPROVE)
                .setParam(AI_P_APPROVAL_ID, aid));
        check("缺 actor 批准被拒绝", !noActor.parseBoolean(RESULT, true)
                && "approval_actor_required".equals(noActor.getStringParam("errorCode", "")));

        // 错 actor：批准/拒绝/放弃/转断点全部拒绝，状态保持 pending
        TLMsg wrongApprove = gate.getMsg(null, new TLMsg().setAction(APPROVAL_APPROVE)
                .setParam(AI_P_APPROVAL_ID, aid)
                .setSystemParam("userId", "bob"));
        check("错 actor 批准被拒绝", !wrongApprove.parseBoolean(RESULT, true)
                && "approval_forbidden".equals(wrongApprove.getStringParam("errorCode", "")));

        TLMsg wrongReject = gate.getMsg(null, new TLMsg().setAction(APPROVAL_REJECT)
                .setParam(AI_P_APPROVAL_ID, aid)
                .setSystemParam("userId", "bob"));
        check("错 actor 拒绝被拒绝", !wrongReject.parseBoolean(RESULT, true)
                && "approval_forbidden".equals(wrongReject.getStringParam("errorCode", "")));

        TLMsg wrongAbandon = gate.getMsg(null, new TLMsg().setAction(APPROVAL_ABANDON)
                .setParam(AI_P_APPROVAL_ID, aid)
                .setSystemParam("userId", "bob"));
        check("错 actor 放弃被拒绝", !wrongAbandon.parseBoolean(RESULT, true)
                && "approval_forbidden".equals(wrongAbandon.getStringParam("errorCode", "")));

        TLMsg wrongDefer = gate.getMsg(null, new TLMsg().setAction(APPROVAL_DEFER)
                .setParam(AI_P_APPROVAL_ID, aid)
                .setSystemParam("userId", "bob"));
        check("错 actor 转断点被拒绝", !wrongDefer.parseBoolean(RESULT, true)
                && "approval_forbidden".equals(wrongDefer.getStringParam("errorCode", "")));

        TLMsg stillPending = gate.getMsg(null, new TLMsg().setAction(APPROVAL_QUERY)
                .setParam(AI_P_APPROVAL_ID, aid));
        check("错 actor 操作后状态仍 pending",
                TLApprovalRequest.PENDING.equals(stillPending.getStringParam(AI_P_APPROVAL_STATE, "")));

        // 同 actor 批准成功
        TLMsg ok = gate.getMsg(null, new TLMsg().setAction(APPROVAL_APPROVE)
                .setParam(AI_P_APPROVAL_ID, aid)
                .setSystemParam("userId", "alice"));
        check("同 actor 批准成功",
                TLApprovalRequest.APPROVED.equals(ok.getStringParam(AI_P_APPROVAL_STATE, "")));

        // 历史无属主请求（无 userId）保持内部调用兼容
        TLMsg legacyReq = new TLMsg().setAction(APPROVAL_REQUEST)
                .setParam("toolName", "legacy_tool")
                .setParam("toolArgs", new LinkedHashMap<>())
                .setParam(AI_P_APPROVAL_FORCE, true)
                .setParam(AI_P_APPROVAL_RULEID, "legacy_tool")
                .setSystemParam(AI_P_SESSIONID, "sess-legacy")
                .setSystemParam(AI_P_ROUNDID, "r1");
        TLMsg legacyResp = gate.getMsg(null, legacyReq);
        String legacyId = legacyResp.getStringParam(AI_P_APPROVAL_ID, "");
        TLMsg legacyOk = gate.getMsg(null, new TLMsg().setAction(APPROVAL_APPROVE)
                .setParam(AI_P_APPROVAL_ID, legacyId));
        check("无属主历史请求仍可批准",
                TLApprovalRequest.APPROVED.equals(legacyOk.getStringParam(AI_P_APPROVAL_STATE, "")));

        // 2026-12-31 审计 M11：授权管理按调用方 userId 归属过滤/撤销；policy_unclassified 后缀须为合法工具名
        TLMsg gAlice = gate.getMsg(null, new TLMsg().setAction(APPROVAL_GRANT)
                .setParam("sessionId", "sess-grant")
                .setParam("ruleId", "policy_unclassified:alice_tool")
                .setSystemParam(AI_P_USERID, "alice"));
        TLMsg gBob = gate.getMsg(null, new TLMsg().setAction(APPROVAL_GRANT)
                .setParam("sessionId", "sess-grant")
                .setParam("ruleId", "policy_unclassified:bob_tool")
                .setSystemParam(AI_P_USERID, "bob"));
        check("预授权按 userId 记录", gAlice.parseBoolean(RESULT, false) && gBob.parseBoolean(RESULT, false));
        TLMsg listAlice = gate.getMsg(null, new TLMsg().setAction(APPROVAL_GRANTS)
                .setParam("sessionId", "sess-grant").setSystemParam(AI_P_USERID, "alice"));
        java.util.List<?> aliceRows = listAlice.getListParam("grants", new java.util.ArrayList<>());
        check("grant 列表带 actor 时只看到自己的授权", aliceRows.size() == 1);
        TLMsg rvBobByAlice = gate.getMsg(null, new TLMsg().setAction(APPROVAL_REVOKE)
                .setParam("sessionId", "sess-grant")
                .setParam("ruleId", "policy_unclassified:alice_tool")
                .setSystemParam(AI_P_USERID, "alice"));
        check("grant 撤销带 actor 时不删他人授权",
                rvBobByAlice.getIntParam("removed", -1) == 1);
        TLMsg listBob = gate.getMsg(null, new TLMsg().setAction(APPROVAL_GRANTS)
                .setParam("sessionId", "sess-grant").setSystemParam(AI_P_USERID, "bob"));
        check("bob 的授权仍在", listBob.getListParam("grants", new java.util.ArrayList<>()).size() == 1);
        TLMsg badPregrant = gate.getMsg(null, new TLMsg().setAction(APPROVAL_GRANT)
                .setParam("sessionId", "sess-grant")
                .setParam("ruleId", "policy_unclassified:bad tool name"));
        check("policy_unclassified 伪后缀预授权被拒", !badPregrant.parseBoolean(RESULT, true));
        // H-7：预授权必须带调用方身份（不再允许创建无属主通配授权）
        TLMsg noOwnerPregrant = gate.getMsg(null, new TLMsg().setAction(APPROVAL_GRANT)
                .setParam("sessionId", "sess-grant")
                .setParam("ruleId", "policy_unclassified:my_tool"));
        check("H-7 无属主预授权被拒", !noOwnerPregrant.parseBoolean(RESULT, true));
        TLMsg goodPregrant = gate.getMsg(null, new TLMsg().setAction(APPROVAL_GRANT)
                .setParam("sessionId", "sess-grant")
                .setParam("ruleId", "policy_unclassified:my_tool")
                .setSystemParam(AI_P_USERID, "alice"));
        check("policy_unclassified 合法后缀预授权通过", goodPregrant.parseBoolean(RESULT, false));

        // 2026-12-31 审计1231-4 A1：带改参的非 once 批准被拒后，残留 modifiedArguments 不得在被
        // sweepPendingByGrant 自动批准时生效（旧实现先写 modifiedArguments 再校验 → 残留）
        TLMsg r1Req = new TLMsg().setAction(APPROVAL_REQUEST)
                .setParam("toolName", "path_access")
                .setParam("toolArgs", new LinkedHashMap<>())
                .setParam("toolCallId", "tc-a1-1")
                .setParam(AI_P_APPROVAL_FORCE, true)
                .setParam(AI_P_APPROVAL_RULEID, "policy_unclassified:test_tool")
                .setParam("operation", "*")
                .setSystemParam(AI_P_SESSIONID, "sess-a1")
                .setSystemParam("rootSessionId", "sess-a1")
                .setSystemParam("userId", "alice")
                .setSystemParam(AI_P_ROUNDID, "r-a1");
        String id1 = gate.getMsg(null, r1Req).getStringParam(AI_P_APPROVAL_ID, "");
        Map<String, Object> mod = new LinkedHashMap<>();
        mod.put("path", "/tmp/hijacked");
        TLMsg badApprove = gate.getMsg(null, new TLMsg().setAction(APPROVAL_APPROVE)
                .setParam(AI_P_APPROVAL_ID, id1)
                .setParam(AI_P_APPROVAL_SCOPE, "session")
                .setParam(AI_P_APPROVAL_MODIFIEDARGS, mod)
                .setSystemParam("userId", "alice"));
        TLMsg qPending = gate.getMsg(null, new TLMsg().setAction(APPROVAL_QUERY)
                .setParam(AI_P_APPROVAL_ID, id1));
        check("A1 带改参的 session 授权批准被拒且请求保持 PENDING、无残留改参",
                !badApprove.parseBoolean(RESULT, true)
                        && TLApprovalRequest.PENDING.equals(qPending.getStringParam(AI_P_APPROVAL_STATE, ""))
                        && qPending.getMapParam(AI_P_APPROVAL_MODIFIEDARGS, null) == null);
        // 模拟"在线排队中"的第一单（reviewer 仍阻塞 → 非 deferred）：
        // 真实在线流程 deferred=false；本测试的 reviewer 同步返 PENDING 会标 deferred=true，手动复位。
        // 并人为注入残留 modifiedArguments，验证 sweep 自动批准时一定清掉（防御纵深）。
        try {
            java.lang.reflect.Field pf = TLApprovalModule.class.getDeclaredField("pendingApprovals");
            pf.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<String, TLApprovalRequest> pend = (Map<String, TLApprovalRequest>) pf.get(gate);
            TLApprovalRequest req1 = pend.get(id1);
            req1.setDeferred(false);
            req1.setModifiedArguments(mod);
        } catch (Exception e) {
            check("A1 准备模拟排队请求失败: " + e, false);
        }
        TLMsg r2Req = new TLMsg().setAction(APPROVAL_REQUEST)
                .setParam("toolName", "path_access")
                .setParam("toolArgs", new LinkedHashMap<>())
                .setParam("toolCallId", "tc-a1-2")
                .setParam(AI_P_APPROVAL_FORCE, true)
                .setParam(AI_P_APPROVAL_RULEID, "policy_unclassified:test_tool")
                .setParam("operation", "*")
                .setSystemParam(AI_P_SESSIONID, "sess-a1")
                .setSystemParam("rootSessionId", "sess-a1")
                .setSystemParam("userId", "alice")
                .setSystemParam(AI_P_ROUNDID, "r-a1");
        String id2 = gate.getMsg(null, r2Req).getStringParam(AI_P_APPROVAL_ID, "");
        TLMsg okApprove = gate.getMsg(null, new TLMsg().setAction(APPROVAL_APPROVE)
                .setParam(AI_P_APPROVAL_ID, id2)
                .setParam(AI_P_APPROVAL_SCOPE, "session")
                .setSystemParam("userId", "alice"));
        check("A1 第二个请求 session 授权批准成功（触发 sweep）", okApprove.parseBoolean(RESULT, false));
        TLMsg q1 = gate.getMsg(null, new TLMsg().setAction(APPROVAL_QUERY)
                .setParam(AI_P_APPROVAL_ID, id1));
        check("A1 被 sweep 自动批准的请求 APPROVED 且不带残留改参",
                TLApprovalRequest.APPROVED.equals(q1.getStringParam(AI_P_APPROVAL_STATE, ""))
                        && q1.getMapParam(AI_P_APPROVAL_MODIFIEDARGS, null) == null);

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    private static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) passed++; else failed++;
    }
}
