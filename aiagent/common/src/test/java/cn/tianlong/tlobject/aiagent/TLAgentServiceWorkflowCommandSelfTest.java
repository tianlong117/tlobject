package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.aiagent.workflow.TLAgentWorkflow;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * agentService `/wf`（工作流断点管理）命令层自测（runnable main，无 JUnit）。
 *
 * <p>覆盖：工作流实例解析（显式家族名 / 注册表唯一自动选择 / 多个需指定 / 未找到）、
 * 子命令到 workflowResume|Trace|ListRuns|Abort 的映射与参数透传（userId 走 systemArgs）、
 * 响应包装（success/message/data）与错误透传。
 */
public class TLAgentServiceWorkflowCommandSelfTest implements TLAiAgentParamString {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        listAutoSelectsUniqueWorkflow();
        listRequiresModuleWhenAmbiguous();
        explicitModuleResolvedByKey();
        moduleResolvedByInstanceName();
        ambiguousInstanceNameFails();
        unknownModuleFails();
        unknownSubcommandFails();
        resumeRequiresThreadId();
        resumeMapsRequestAndResponse();
        approveMapsRequestAndWaiting();
        approveManualPersistsResultToSession();
        rejectMapsRequestAndWaiting();
        resumeErrorPassthrough();
        resumeFailureNotWaitingFails();
        pausedAtApprovalIsSuccess();
        fileVersionDeletedSessionNotPersisted();
        traceMapsRequest();
        tracePassesRange();
        abortMapsRequest();
        abortFailurePropagated();
        forkMapsRequest();
        modulesListsRegisteredWorkflows();

        System.out.println("\n结果: 通过=" + passed + ", 失败=" + failed);
        if (failed > 0) System.exit(1);
    }

    // ======================== 解析 ========================

    private static void listAutoSelectsUniqueWorkflow() {
        TestService svc = new TestService();
        FakeWorkflow wf = new FakeWorkflow("poemWorkflow");
        wf.response = new TLMsg().setParam(RESULT, true)
                .setParam("runs", List.of(Map.of("thread_id", "t1", "status", "COMPLETED")));
        svc.registryEntries.add(entry("aiagent_master:poemWorkflow", wf));

        TLMsg r = svc.checkMsgAction(null, cmd("list").setSystemParam(AI_P_USERID, "u1"));
        check("唯一工作流自动选择成功", r.parseBoolean("success", false));
        check("转发 action=workflowListRuns", wf.request != null
                && "workflowListRuns".equals(wf.request.getAction()));
        check("userId 走 systemArgs", wf.request != null
                && "u1".equals(wf.request.getSystemParam(AI_P_USERID, "")));
        @SuppressWarnings("unchecked")
        List<Object> data = (List<Object>) r.getParam("data");
        check("data 透传 runs", data != null && data.size() == 1);
    }

    private static void listRequiresModuleWhenAmbiguous() {
        TestService svc = new TestService();
        svc.registryEntries.add(entry("a:w1", new FakeWorkflow("w1")));
        svc.registryEntries.add(entry("a:w2", new FakeWorkflow("w2")));
        TLMsg r = svc.checkMsgAction(null, cmd("list"));
        check("多个工作流需显式指定", !r.parseBoolean("success", true)
                && r.getStringParam("error", "").contains("指定"));
    }

    private static void explicitModuleResolvedByKey() {
        TestService svc = new TestService();
        FakeWorkflow wf = new FakeWorkflow("poemWorkflow");
        wf.response = new TLMsg().setParam(RESULT, true).setParam("runs", List.of());
        svc.byKey.put("aiagent_master:poemWorkflow", wf);

        TLMsg r = svc.checkMsgAction(null, cmd("list").setParam("module", "aiagent_master:poemWorkflow"));
        check("显式模块按家族名解析", r.parseBoolean("success", false) && wf.request != null);
    }

    private static void moduleResolvedByInstanceName() {
        // WebUI 列表行用 run.workflow_name（实例名 poemWorkflow）当模块参数：
        // 注册表 key 是家族名 aiagent_master:poemWorkflow → 必须按实例名兜底命中
        TestService svc = new TestService();
        FakeWorkflow wf = new FakeWorkflow("poemWorkflow", "aiagent_master:poemWorkflow");
        wf.response = new TLMsg().setParam(RESULT, true).setParam("runs", List.of());
        svc.registryEntries.add(entry("aiagent_master:poemWorkflow", wf));
        TLMsg r = svc.checkMsgAction(null, cmd("list").setParam("module", "poemWorkflow"));
        check("实例名解析到对应工作流", r.parseBoolean("success", false) && wf.request != null);
    }

    private static void ambiguousInstanceNameFails() {
        TestService svc = new TestService();
        svc.registryEntries.add(entry("a:same", new FakeWorkflow("same", "a:same")));
        svc.registryEntries.add(entry("b:same", new FakeWorkflow("same", "b:same")));
        TLMsg r = svc.checkMsgAction(null, cmd("list").setParam("module", "same"));
        check("同名实例歧义时拒绝（要求家族名）", !r.parseBoolean("success", true)
                && r.getStringParam("error", "").contains("未找到工作流模块"));
    }

    private static void unknownModuleFails() {
        TestService svc = new TestService();
        TLMsg r = svc.checkMsgAction(null, cmd("list").setParam("module", "nobody:nothing"));
        check("模块不存在失败", !r.parseBoolean("success", true)
                && r.getStringParam("error", "").contains("未找到工作流模块"));
    }

    private static void unknownSubcommandFails() {
        TestService svc = new TestService();
        TLMsg r = svc.checkMsgAction(null, cmd("explode"));
        check("未知子命令失败", !r.parseBoolean("success", true)
                && r.getStringParam("error", "").contains("未知子命令"));
    }

    // ======================== 转发 ========================

    private static void resumeRequiresThreadId() {
        TestService svc = new TestService();
        svc.registryEntries.add(entry("a:w", new FakeWorkflow("w")));
        TLMsg r = svc.checkMsgAction(null, cmd("resume"));
        check("resume 缺 threadId 失败", !r.parseBoolean("success", true)
                && r.getStringParam("error", "").contains("threadId"));
    }

    private static void resumeMapsRequestAndResponse() {
        TestService svc = new TestService();
        FakeWorkflow wf = new FakeWorkflow("poemWorkflow");
        wf.response = new TLMsg().setParam(RESULT, true)
                .setParam("message", "completed")
                .setParam("resumed", true)
                .setParam("aiResponse", "【poetA】床前明月光……")
                .setParam("elapsed", 1234L)
                .setParam("uncertainNodes", List.of("poetB"))
                .setParam("nodeStatus", Map.of("poetA", "DONE", "poetB", "DONE"))
                .setParam("threadId", "th-1");
        svc.registryEntries.add(entry("aiagent_master:poemWorkflow", wf));

        TLMsg r = svc.checkMsgAction(null, cmd("resume").setParam("threadId", "th-1")
                .setSystemParam(AI_P_USERID, "u1"));
        check("resume 成功", r.parseBoolean("success", false));
        check("转发 workflowResume + threadId", wf.request != null
                && "workflowResume".equals(wf.request.getAction())
                && "th-1".equals(wf.request.getStringParam("workflowThreadId", "")));
        check("提示含恢复状态", r.getStringParam("message", "").contains("completed"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) r.getParam("data");
        check("data 带 threadId/uncertain", data != null
                && "th-1".equals(data.get("threadId"))
                && data.get("uncertainNodes") instanceof List);
        check("data 带工作流正文与耗时（恢复后能看到诗）", data != null
                && String.valueOf(data.get("response")).contains("床前明月光")
                && data.get("elapsed") != null);
    }

    private static void approveMapsRequestAndWaiting() {
        TestService svc = new TestService();
        FakeWorkflow wf = new FakeWorkflow("poemWorkflow");
        wf.response = new TLMsg().setParam(RESULT, true)
                .setParam("waiting", true).setParam("threadId", "th-1");
        svc.registryEntries.add(entry("aiagent_master:poemWorkflow", wf));

        TLMsg r = svc.checkMsgAction(null, cmd("approve").setParam("threadId", "th-1")
                .setSystemParam(AI_P_USERID, "u1"));
        check("approve 转发 workflowApprove", r.parseBoolean("success", false)
                && wf.request != null && "workflowApprove".equals(wf.request.getAction()));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) r.getParam("data");
        check("approve data 带 waiting（工具内等待）",
                data != null && Boolean.TRUE.equals(data.get("waiting")));
    }

    private static void approveManualPersistsResultToSession() {
        TestService svc = new TestService();
        FakeWorkflow wf = new FakeWorkflow("poemWorkflow");
        wf.response = new TLMsg().setParam(RESULT, true)
                .setParam("waiting", false).setParam("threadId", "th-1")
                .setParam("aiResponse", "【poetc】总结正文").setParam("message", "completed")
                .setParam("sessionId", "s1").setParam("rootSessionId", "s1")
                .setParam("agentName", "aiagent_master").setParam("userId", "u1")
                .setParam("workflowName", "poemWorkflow");
        svc.registryEntries.add(entry("aiagent_master:poemWorkflow", wf));

        TLMsg r = svc.checkMsgAction(null, cmd("approve").setParam("threadId", "th-1")
                .setSystemParam(AI_P_USERID, "u1"));
        // 2026-12-30：写回前多一次 sessionOwner 存在性查询（防写回已删会话）；只看写回动作
        List<TLMsg> writeMsgs = new ArrayList<>();
        for (TLMsg m : svc.sessionMsgs) {
            if ("sessionUpdated".equals(m.getAction()) || "chatFinished".equals(m.getAction()))
                writeMsgs.add(m);
        }
        check("manual approve 写回会话（成功）", r.parseBoolean("success", false)
                && writeMsgs.size() == 2);
        if (writeMsgs.size() < 2) return;
        TLMsg up = writeMsgs.get(0);
        TLMsg fin = writeMsgs.get(1);
        check("写回用 sessionUpdated + chatFinished 同 roundId", "sessionUpdated".equals(up.getAction())
                && "chatFinished".equals(fin.getAction())
                && up.getStringParam("roundId", "").startsWith("wfresult_")
                && up.getStringParam("roundId", "").equals(fin.getStringParam("roundId", "")));
        check("结果轮 userMessage 为空（不产生用户气泡）",
                up.getStringParam("userMessage", "").isEmpty());
        Object msgs = up.getParam("messages");
        boolean hasAssistant = false;
        if (msgs instanceof List) {
            for (Object o : (List<?>) msgs) {
                if (o instanceof TLConversationHistory h
                        && h.getRole() == TLConversationHistory.Role.assistant
                        && String.valueOf(h.getContent()).contains("总结正文")) {
                    hasAssistant = true;
                }
            }
        }
        check("写回内容是 assistant 结果", hasAssistant);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) r.getParam("data");
        check("data 标 sessionPersisted/sessionContent", data != null
                && Boolean.TRUE.equals(data.get("sessionPersisted"))
                && String.valueOf(data.get("sessionContent")).contains("总结正文"));

        // 2026-12-30 审计 M3：会话已被删除（sessionOwner supported=true found=false）时不得写回复活
        TestService svcDeleted = new TestService() {
            @Override
            public TLMsg putMsg(String moduleName, TLMsg msg) {
                if ("sessionManager".equals(moduleName) && "sessionOwner".equals(msg.getAction())) {
                    sessionMsgs.add(msg);
                    return new TLMsg().setParam(RESULT, true)
                            .setParam("supported", true).setParam("found", false);
                }
                return super.putMsg(moduleName, msg);
            }
        };
        FakeWorkflow wfDeleted = new FakeWorkflow("poemWorkflow");
        wfDeleted.response = new TLMsg().setParam(RESULT, true)
                .setParam("waiting", false).setParam("threadId", "th-2")
                .setParam("aiResponse", "【poetc】总结正文").setParam("message", "completed")
                .setParam("sessionId", "s1").setParam("rootSessionId", "s1")
                .setParam("agentName", "aiagent_master").setParam("userId", "u1")
                .setParam("workflowName", "poemWorkflow");
        svcDeleted.registryEntries.add(entry("aiagent_master:poemWorkflow", wfDeleted));
        TLMsg rDel = svcDeleted.checkMsgAction(null, cmd("approve").setParam("threadId", "th-2")
                .setSystemParam(AI_P_USERID, "u1"));
        check("已删会话不写回（只查一次存在性，不发 sessionUpdated/chatFinished）",
                rDel.parseBoolean("success", false) && svcDeleted.sessionMsgs.size() == 1
                        && "sessionOwner".equals(svcDeleted.sessionMsgs.get(0).getAction()));
    }

    private static void rejectMapsRequestAndWaiting() {
        TestService svc = new TestService();
        FakeWorkflow wf = new FakeWorkflow("poemWorkflow");
        wf.response = new TLMsg().setParam(RESULT, true)
                .setParam("waiting", true).setParam("threadId", "th-1")
                .setParam("pausedNode", "gate");
        svc.registryEntries.add(entry("aiagent_master:poemWorkflow", wf));

        TLMsg r = svc.checkMsgAction(null, cmd("reject").setParam("threadId", "th-1")
                .setSystemParam(AI_P_USERID, "u1"));
        check("reject 转发 workflowReject", r.parseBoolean("success", false)
                && wf.request != null && "workflowReject".equals(wf.request.getAction()));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) r.getParam("data");
        check("reject data 带 rejected/pausedNode", data != null
                && Boolean.TRUE.equals(data.get("rejected"))
                && "gate".equals(data.get("pausedNode")));
    }

    private static void resumeErrorPassthrough() {
        TestService svc = new TestService();
        FakeWorkflow wf = new FakeWorkflow("poemWorkflow");
        wf.response = new TLMsg().setParam(RESULT, false)
                .setParam("error", "run is terminal: COMPLETED");
        svc.registryEntries.add(entry("aiagent_master:poemWorkflow", wf));
        TLMsg r = svc.checkMsgAction(null, cmd("resume").setParam("threadId", "th-2"));
        check("resume 错误透传", !r.parseBoolean("success", true)
                && r.getStringParam("error", "").contains("terminal"));
    }

    /** 2026-12-31 审计 N2：resume/approve 运行期失败（RESULT=false 且非审批暂停 waiting）顶层不报成功 */
    private static void resumeFailureNotWaitingFails() {
        TestService svc = new TestService();
        FakeWorkflow wf = new FakeWorkflow("poemWorkflow");
        wf.response = new TLMsg().setParam(RESULT, false).setParam("message", "node failed");
        svc.registryEntries.add(entry("aiagent_master:poemWorkflow", wf));
        TLMsg r = svc.checkMsgAction(null, cmd("resume").setParam("threadId", "th-f")
                .setSystemParam(AI_P_USERID, "u1"));
        check("N2 resume 运行期失败（RESULT=false 非 waiting）顶层不报 success",
                !r.parseBoolean("success", true)
                        && r.getStringParam("error", "").contains("node failed"));

        // waiting=true 的审批暂停合法地 RESULT=false，仍按成功返回
        TestService svc2 = new TestService();
        FakeWorkflow wf2 = new FakeWorkflow("poemWorkflow");
        wf2.response = new TLMsg().setParam(RESULT, false).setParam("waiting", true)
                .setParam("message", "approval required");
        svc2.registryEntries.add(entry("aiagent_master:poemWorkflow", wf2));
        TLMsg r2 = svc2.checkMsgAction(null, cmd("resume").setParam("threadId", "th-w")
                .setSystemParam(AI_P_USERID, "u1"));
        check("N2 waiting=true 的审批暂停仍返回 success", r2.parseBoolean("success", false));
    }

    /** 2026-12-31 审计1231-3 N1：手动 resume/approve 合法停在审批点（RESULT=false、waiting=false，
     *  但 pauseReason=APPROVAL_REQUIRED）时顶层必须按成功返回（旧实现报"…失败: partial"）。 */
    private static void pausedAtApprovalIsSuccess() {
        TestService svc = new TestService();
        FakeWorkflow wf = new FakeWorkflow("poemWorkflow");
        wf.response = new TLMsg().setParam(RESULT, false).setParam("waiting", false)
                .setParam("pauseReason", "APPROVAL_REQUIRED").setParam("pausedNode", "gate2")
                .setParam("message", "partial").setParam("threadId", "th-pause");
        svc.registryEntries.add(entry("aiagent_master:poemWorkflow", wf));
        TLMsg r = svc.checkMsgAction(null, cmd("approve").setParam("threadId", "th-pause")
                .setSystemParam(AI_P_USERID, "u1"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) r.getParam("data");
        check("N1 手动 approve 停在下一个审批点 → 顶层成功 + pauseReason 透传",
                r.parseBoolean("success", false)
                        && data != null && "APPROVAL_REQUIRED".equals(data.get("pauseReason")));
        TLMsg r2 = svc.checkMsgAction(null, cmd("resume").setParam("threadId", "th-pause")
                .setSystemParam(AI_P_USERID, "u1"));
        check("N1 手动 resume 停在审批点 → 顶层成功", r2.parseBoolean("success", false));
        // 真失败（RESULT=false 且无 APPROVAL_REQUIRED pauseReason）仍顶层失败
        TestService svc2 = new TestService();
        FakeWorkflow wfFail = new FakeWorkflow("poemWorkflow");
        wfFail.response = new TLMsg().setParam(RESULT, false).setParam("message", "node failed")
                .setParam("pauseReason", "");
        svc2.registryEntries.add(entry("aiagent_master:poemWorkflow", wfFail));
        TLMsg rf = svc2.checkMsgAction(null, cmd("resume").setParam("threadId", "th-fail")
                .setSystemParam(AI_P_USERID, "u1"));
        check("N1 真失败（无 pauseReason）仍顶层失败", !rf.parseBoolean("success", true));
    }

    /** 2026-12-31 审计 M5：文件版会话管理器（supported=false）走 sessionExists，已删会话不得写回复活 */
    private static void fileVersionDeletedSessionNotPersisted() {
        TestService svc = new TestService() {
            @Override
            public TLMsg putMsg(String moduleName, TLMsg msg) {
                if ("sessionManager".equals(moduleName) && "sessionExists".equals(msg.getAction())) {
                    sessionMsgs.add(msg);
                    return new TLMsg().setParam(RESULT, true).setParam("exists", false);
                }
                return super.putMsg(moduleName, msg);
            }
        };
        FakeWorkflow wf = new FakeWorkflow("poemWorkflow");
        wf.response = new TLMsg().setParam(RESULT, true)
                .setParam("waiting", false).setParam("threadId", "th-file")
                .setParam("aiResponse", "最终产出").setParam("message", "completed")
                .setParam("sessionId", "s-file").setParam("rootSessionId", "s-file")
                .setParam("agentName", "aiagent_master").setParam("userId", "u1")
                .setParam("workflowName", "poemWorkflow");
        svc.registryEntries.add(entry("aiagent_master:poemWorkflow", wf));
        TLMsg r = svc.checkMsgAction(null, cmd("approve").setParam("threadId", "th-file")
                .setSystemParam(AI_P_USERID, "u1"));
        boolean wrote = false, askedExists = false;
        for (TLMsg m : svc.sessionMsgs) {
            if ("sessionExists".equals(m.getAction())) askedExists = true;
            if ("sessionUpdated".equals(m.getAction()) || "chatFinished".equals(m.getAction())) wrote = true;
        }
        check("M5 文件版已删会话按 sessionExists 判定，不写回复活",
                r.parseBoolean("success", false) && askedExists && !wrote);
    }

    private static void traceMapsRequest() {
        TestService svc = new TestService();
        FakeWorkflow wf = new FakeWorkflow("poemWorkflow");
        wf.response = new TLMsg().setParam(RESULT, true).setParam("entries", List.of(Map.of("seq", 1)));
        svc.registryEntries.add(entry("aiagent_master:poemWorkflow", wf));
        TLMsg r = svc.checkMsgAction(null, cmd("trace").setParam("threadId", "th-3")
                .setParam("full", true));
        check("trace 转发参数", wf.request != null
                && "workflowTrace".equals(wf.request.getAction())
                && "th-3".equals(wf.request.getStringParam("workflowThreadId", ""))
                && wf.request.parseBoolean("full", false));
        check("trace 成功返回 entries", r.parseBoolean("success", false)
                && r.getParam("data") instanceof List);
    }

    private static void tracePassesRange() {
        TestService svc = new TestService();
        FakeWorkflow wf = new FakeWorkflow("poemWorkflow");
        wf.response = new TLMsg().setParam(RESULT, true).setParam("entries", List.of());
        svc.registryEntries.add(entry("aiagent_master:poemWorkflow", wf));
        svc.checkMsgAction(null, cmd("trace").setParam("threadId", "th-r")
                .setParam("fromSeq", 2).setParam("toSeq", 5));
        check("trace 透传 fromSeq/toSeq", wf.request != null
                && wf.request.getIntParam("fromSeq", -1) == 2
                && wf.request.getIntParam("toSeq", -1) == 5);
    }

    private static void abortFailurePropagated() {
        TestService svc = new TestService();
        FakeWorkflow wf = new FakeWorkflow("poemWorkflow");
        wf.response = new TLMsg().setParam(RESULT, false);   // 无 error，仅 RESULT=false
        svc.registryEntries.add(entry("aiagent_master:poemWorkflow", wf));
        TLMsg r = svc.checkMsgAction(null, cmd("abort").setParam("threadId", "th-5"));
        check("abort 失败不再伪成功", !r.parseBoolean("success", true)
                && !r.getStringParam("error", "").isEmpty());
    }

    private static void forkMapsRequest() {
        TestService svc = new TestService();
        FakeWorkflow wf = new FakeWorkflow("poemWorkflow");
        wf.response = new TLMsg().setParam(RESULT, true)
                .setParam("threadId", "new-1")
                .setParam("sourceThreadId", "th-1")
                .setParam("seq", 5)
                .setParam("status", "INTERRUPTED");
        svc.registryEntries.add(entry("aiagent_master:poemWorkflow", wf));
        TLMsg r = svc.checkMsgAction(null, cmd("fork").setParam("threadId", "th-1").setParam("seq", 5));
        check("fork 转发 workflowFork/threadId/seq", wf.request != null
                && "workflowFork".equals(wf.request.getAction())
                && "th-1".equals(wf.request.getStringParam("workflowThreadId", ""))
                && wf.request.getIntParam("seq", 0) == 5);
        check("fork 失败/成功映射", r.parseBoolean("success", true)
                && r.getStringParam("message", "").contains("new-1"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) r.getParam("data");
        check("fork data 带新 threadId/seq", data != null && "new-1".equals(data.get("threadId"))
                && Integer.valueOf(5).equals(data.get("seq")));
    }

    private static void modulesListsRegisteredWorkflows() {
        TestService svc = new TestService();
        svc.registryEntries.add(entry("aiagent_master:poemWorkflow", new FakeWorkflow("poemWorkflow")));
        svc.registryEntries.add(entry("demoWorkflow", new FakeWorkflow("demoWorkflow")));
        svc.registryEntries.add(entry("notWorkflow", new Object()));
        TLMsg r = svc.checkMsgAction(null, cmd("modules"));
        check("modules 成功", r.parseBoolean("success", false));
        @SuppressWarnings("unchecked")
        List<Object> data = (List<Object>) r.getParam("data");
        check("modules 只列工作流实例（2 个）", data != null && data.size() == 2);
        boolean found = false;
        if (data != null) {
            for (Object o : data) {
                if (o instanceof Map && "poemWorkflow".equals(((Map<?, ?>) o).get("name"))) found = true;
            }
        }
        check("modules 含 name 字段", found);
    }

    private static void abortMapsRequest() {
        TestService svc = new TestService();
        FakeWorkflow wf = new FakeWorkflow("poemWorkflow");
        wf.response = new TLMsg().setParam(RESULT, true).setParam("status", "ABORTED");
        svc.registryEntries.add(entry("aiagent_master:poemWorkflow", wf));
        TLMsg r = svc.checkMsgAction(null, cmd("abort").setParam("threadId", "th-4"));
        check("abort 转发", wf.request != null
                && "workflowAbort".equals(wf.request.getAction()));
        check("abort 成功", r.parseBoolean("success", false));
    }

    // ======================== 测试替身 ========================

    static class TestService extends TLAgentService {
        final List<Map<String, Object>> registryEntries = new ArrayList<>();
        final Map<String, Object> byKey = new LinkedHashMap<>();
        final List<TLMsg> sessionMsgs = new ArrayList<>();

        TestService() { super("workflowCmdTest"); }

        @Override
        public TLMsg putMsg(String moduleName, TLMsg msg) {
            if ("sessionManager".equals(moduleName)) {
                sessionMsgs.add(msg);
                // 2026-12-31：写回前存在性三态查询——文件版（supported=false）走 sessionExists
                if (msg != null && "sessionExists".equals(msg.getAction()))
                    return new TLMsg().setParam(RESULT, true).setParam("exists", true);
                return new TLMsg().setParam(RESULT, true);
            }
            return super.putMsg(moduleName, msg);
        }

        @Override protected TLMsg registryListForWorkflow() {
            return new TLMsg().setParam(RESULT, registryEntries);
        }

        @Override protected TLMsg registryGetForWorkflow(String key) {
            return new TLMsg().setParam(INSTANCE, byKey.get(key));
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
    }

    static class FakeWorkflow extends TLAgentWorkflow {
        private final String family;
        TLMsg request;
        TLMsg response;

        FakeWorkflow(String name) { this(name, name); }

        FakeWorkflow(String name, String family) {
            super(name);
            this.family = family;
        }

        @Override public String getFamilyName() { return family; }

        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            request = msg;
            return response;
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
    }

    private static Map<String, Object> entry(String key, Object instance) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(REGISTRY_P_KEY, key);
        m.put(INSTANCE, instance);
        return m;
    }

    private static TLMsg cmd(String sub) {
        return new TLMsg().setAction("workflow").setParam("sub", sub);
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("  ✓ " + name);
        } else {
            failed++;
            System.out.println("  ✗ " + name);
        }
    }
}
