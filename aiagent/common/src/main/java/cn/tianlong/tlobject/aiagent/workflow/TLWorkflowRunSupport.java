package cn.tianlong.tlobject.aiagent.workflow;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLParamString;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 工作流 run 的跨模块查询/恢复支持（会话断点恢复联动用）。
 *
 * <p>通过控制中心注册表找到已注册的 {@link TLAgentWorkflow} 实例，再按实例直投
 * {@code workflowFindRuns / workflowResume / workflowOutcome / workflowAbort}。
 * 所有实例共享同一张 runs 表，因此 findRuns 只需某一个实例查询成功即可拿到全部行；
 * 选中 checkpointEnabled=false 的实例会失败，需继续尝试下一个实例。
 *
 * @author tianlong
 * @since 2026/12/5
 */
public final class TLWorkflowRunSupport implements TLParamString, TLAiAgentParamString {

    /** findRuns 结果 */
    public static final class FindResult {
        public final boolean ok;
        public final List<Map<String, Object>> runs;
        public final String error;

        public FindResult(boolean ok, List<Map<String, Object>> runs, String error) {
            this.ok = ok;
            this.runs = runs == null ? Collections.emptyList() : runs;
            this.error = error == null ? "" : error;
        }
    }

    private TLWorkflowRunSupport() {}

    /** 注册表里的全部工作流实例（去重、保持注册顺序）。 */
    public static List<TLAgentWorkflow> instances(TLBaseModule caller, String controlCenterName) {
        List<TLAgentWorkflow> out = new ArrayList<>();
        if (caller == null || controlCenterName == null || controlCenterName.isEmpty()) return out;
        TLMsg r;
        try {
            r = caller.putMsg(controlCenterName,
                    caller.createMsg().setAction(REGISTRY_LIST)
                            .setSystemParam(IGNOREMODULEISNULL, true));
        } catch (Exception e) {
            return out;
        }
        Object entries = r == null ? null : r.getParam(RESULT);
        if (entries instanceof List) {
            for (Object o : (List<?>) entries) {
                if (!(o instanceof Map)) continue;
                Object inst = ((Map<?, ?>) o).get(INSTANCE);
                if (inst instanceof TLAgentWorkflow && !out.contains(inst)) {
                    out.add((TLAgentWorkflow) inst);
                }
            }
        }
        return out;
    }

    /** 按 owner+roundId 查 run（含原始 toolId/skillInput/callerAgent 解码）。 */
    public static FindResult findRuns(TLBaseModule caller, String controlCenterName,
                                      String ownerUserId, String roundId) {
        if (roundId == null || roundId.isEmpty()) {
            return new FindResult(false, Collections.emptyList(), "roundId required");
        }
        List<TLAgentWorkflow> wfs = instances(caller, controlCenterName);
        String lastErr = "no workflow instance registered (controlCenter=" + controlCenterName + ")";
        for (TLAgentWorkflow wf : wfs) {
            TLMsg req = caller.createMsg().setAction(TLAgentWorkflow.WORKFLOW_FINDRUNS)
                    .setParam("roundId", roundId)
                    .setSystemParam(AI_P_USERID, ownerUserId == null ? "" : ownerUserId);
            TLMsg r;
            try {
                r = caller.putMsg(wf, req);
            } catch (Exception e) {
                lastErr = "query failed: " + e;
                continue;
            }
            if (r != null && r.parseBoolean(RESULT, false)) {
                List<Map<String, Object>> runs =
                        (List<Map<String, Object>>) r.getListParam("runs", new ArrayList<>());
                return new FindResult(true, runs, "");
            }
            lastErr = r == null ? "workflow no response" : r.getStringParam("error", "query failed");
        }
        return new FindResult(false, Collections.emptyList(), lastErr);
    }

    /** 按实例名（唯一）或家族名找实例；同名多实例返回 null。 */
    public static TLAgentWorkflow findByWorkflowName(List<TLAgentWorkflow> wfs, String workflowName) {
        if (wfs == null || workflowName == null || workflowName.isEmpty()) return null;
        TLAgentWorkflow found = null;
        for (TLAgentWorkflow wf : wfs) {
            if (workflowName.equals(wf.getName())) {
                if (found != null && found != wf) return null;
                found = wf;
            }
        }
        if (found != null) return found;
        for (TLAgentWorkflow wf : wfs) {
            if (workflowName.equals(wf.getFamilyName())) return wf;
        }
        return null;
    }

    public static TLMsg resume(TLBaseModule caller, String controlCenterName,
                               String ownerUserId, String workflowName, String threadId) {
        return callRunAction(caller, controlCenterName, ownerUserId, workflowName, threadId,
                TLAgentWorkflow.WORKFLOW_RESUME);
    }

    public static TLMsg outcome(TLBaseModule caller, String controlCenterName,
                                String ownerUserId, String workflowName, String threadId) {
        return callRunAction(caller, controlCenterName, ownerUserId, workflowName, threadId,
                TLAgentWorkflow.WORKFLOW_OUTCOME);
    }

    public static boolean abort(TLBaseModule caller, String controlCenterName,
                                String ownerUserId, String workflowName, String threadId) {
        TLMsg r = callRunAction(caller, controlCenterName, ownerUserId, workflowName, threadId,
                TLAgentWorkflow.WORKFLOW_ABORT);
        return r != null && r.parseBoolean(RESULT, false);
    }

    private static TLMsg callRunAction(TLBaseModule caller, String controlCenterName,
                                       String ownerUserId, String workflowName, String threadId,
                                       String action) {
        TLAgentWorkflow wf = findByWorkflowName(instances(caller, controlCenterName), workflowName);
        if (wf == null) return null;
        TLMsg req = caller.createMsg().setAction(action)
                .setParam("workflowThreadId", threadId)
                .setSystemParam(AI_P_USERID, ownerUserId == null ? "" : ownerUserId);
        try {
            return caller.putMsg(wf, req);
        } catch (Exception e) {
            return null;
        }
    }
}
