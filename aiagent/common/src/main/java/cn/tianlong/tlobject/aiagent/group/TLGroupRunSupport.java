package cn.tianlong.tlobject.aiagent.group;

import cn.tianlong.tlobject.aiagent.TLAgentGroup;
import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLParamString;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Agent 组 run 的跨模块查询/恢复支持（会话断点恢复联动用）。
 *
 * <p>通过控制中心注册表找到任一启用了 checkpoint 的 {@link TLAgentGroup} 实例，
 * 再按实例直投 {@code groupFindRuns / groupResume / groupOutcome}。所有实例共享
 * 同一张 runs 表，因此 findRuns 只需某一个启用实例查询成功即可拿到全部行。</p>
 *
 * @author tianlong
 * @since 2026/12/12
 */
public final class TLGroupRunSupport implements TLParamString, TLAiAgentParamString {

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

    private TLGroupRunSupport() {}

    /** 注册表里的全部组实例（去重、保持注册顺序）。 */
    public static List<TLAgentGroup> instances(TLBaseModule caller, String controlCenterName) {
        List<TLAgentGroup> out = new ArrayList<>();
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
                if (inst instanceof TLAgentGroup && !out.contains(inst)) {
                    out.add((TLAgentGroup) inst);
                }
            }
        }
        return out;
    }

    /** 按 owner+roundId 查 run（共享表；只接受启用 checkpoint 的实例查询）。 */
    public static FindResult findRuns(TLBaseModule caller, String controlCenterName,
                                      String ownerUserId, String roundId) {
        if (roundId == null || roundId.isEmpty()) {
            return new FindResult(false, Collections.emptyList(), "roundId required");
        }
        List<TLAgentGroup> groups = instances(caller, controlCenterName);
        String lastErr = "no group checkpoint instance registered (controlCenter=" + controlCenterName + ")";
        for (TLAgentGroup g : groups) {
            if (!g.isCheckpointEnabled()) continue;
            TLMsg req = caller.createMsg().setAction(TLAgentGroup.GROUP_FINDRUNS)
                    .setParam("roundId", roundId)
                    .setSystemParam(AI_P_USERID, ownerUserId == null ? "" : ownerUserId);
            TLMsg r;
            try {
                r = caller.putMsg(g, req);
            } catch (Exception e) {
                lastErr = "query failed: " + e;
                continue;
            }
            if (r != null && r.parseBoolean(RESULT, false)) {
                List<Map<String, Object>> runs =
                        (List<Map<String, Object>>) r.getListParam("runs", new ArrayList<>());
                return new FindResult(true, runs, "");
            }
            lastErr = r == null ? "group no response" : r.getStringParam("error", "query failed");
        }
        return new FindResult(false, Collections.emptyList(), lastErr);
    }

    /** 按组的实例名或家族名找实例；同名多实例返回 null。 */
    public static TLAgentGroup findByGroupName(List<TLAgentGroup> groups, String groupName) {
        if (groups == null || groupName == null || groupName.isEmpty()) return null;
        TLAgentGroup found = null;
        for (TLAgentGroup g : groups) {
            if (groupName.equals(g.getName())) {
                if (found != null && found != g) return null;
                found = g;
            }
        }
        if (found != null) return found;
        for (TLAgentGroup g : groups) {
            if (groupName.equals(g.getFamilyName())) return g;
        }
        return null;
    }

    public static TLMsg resume(TLBaseModule caller, String controlCenterName,
                               String ownerUserId, String sessionId,
                               String groupName, String threadId) {
        return callRunAction(caller, controlCenterName, ownerUserId, sessionId, groupName, threadId,
                TLAgentGroup.GROUP_RESUME);
    }

    public static TLMsg outcome(TLBaseModule caller, String controlCenterName,
                                String ownerUserId, String sessionId,
                                String groupName, String threadId) {
        return callRunAction(caller, controlCenterName, ownerUserId, sessionId, groupName, threadId,
                TLAgentGroup.GROUP_OUTCOME);
    }

    private static TLMsg callRunAction(TLBaseModule caller, String controlCenterName,
                                       String ownerUserId, String sessionId,
                                       String groupName, String threadId, String action) {
        TLAgentGroup g = findByGroupName(instances(caller, controlCenterName), groupName);
        if (g == null) return null;
        TLMsg req = caller.createMsg().setAction(action)
                .setParam("threadId", threadId)
                .setSystemParam(AI_P_USERID, ownerUserId == null ? "" : ownerUserId)
                .setSystemParam(AI_P_SESSIONID, sessionId == null ? "" : sessionId);
        try {
            return caller.putMsg(g, req);
        } catch (Exception e) {
            return null;
        }
    }
}
