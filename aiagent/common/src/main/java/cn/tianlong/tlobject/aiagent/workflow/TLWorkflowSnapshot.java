package cn.tianlong.tlobject.aiagent.workflow;

import cn.tianlong.tlobject.base.TLMsg;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工作流**全量状态快照**（checkpoint 的数据载体）。
 *
 * <p>每份快照独立完整：恢复只读最新一份，**不重放事件**。快照在引擎的原子转移
 * 边界（一次节点终态转移的全部变更完成后）采集，因此「已完成节点的全部出边必然
 * 已判定」在每份快照中恒成立，不存在「DONE 已落、出边未落」的崩溃悬挂窗口。
 *
 * <p>字段语义与 {@link TLWorkflowEngine} 的运行期状态一一对应（详见设计文档 §2.1）。
 * {@code seq} 由宿主 checkpointer 分配，引擎侧为 0。
 *
 * @author tianlong
 * @since 2026/12/5
 */
public class TLWorkflowSnapshot {

    /** 快照序号（宿主分配；引擎侧采集时为 0） */
    public int seq;

    /** 转移原因：NODE_STARTED/NODE_DONE/NODE_FAILED/RETRY/FALLBACK_ACTIVATED/
     *  BUILTIN_DONE/WORKFLOW_STARTED/INTERRUPTED/WORKFLOW_TIMEOUT/WORKFLOW_ERROR/
     *  WORKFLOW_TERMINAL */
    public String reason;

    /** 触发本快照的节点 id（_workflow 表示工作流级） */
    public String nodeId;

    /** 采集时刻 */
    public long createdAt = System.currentTimeMillis();

    public final List<String> completed = new ArrayList<>();
    public final List<String> skipped = new ArrayList<>();
    public final List<String> failed = new ArrayList<>();

    /** 已被 fallback 激活的节点（粘性：激活后死边不得再跳过它） */
    public final List<String> fallbackActivated = new ArrayList<>();

    /** 采集时刻仍在执行的任务名（用于恢复时 UNCERTAIN 推导） */
    public final List<String> runningNodes = new ArrayList<>();

    public final Map<String, Integer> inDegree = new LinkedHashMap<>();
    public final Map<String, Integer> liveIncoming = new LinkedHashMap<>();
    public final Map<String, Integer> decidedIn = new LinkedHashMap<>();
    public final Map<String, Integer> retryCounts = new LinkedHashMap<>();

    /** 边判定记录：key=from->to[condition]，value=LIVE/DEAD */
    public final Map<String, String> edgeDecisions = new LinkedHashMap<>();

    public final Map<String, String> nodeStatus = new LinkedHashMap<>();
    public final Map<String, Long> nodeDuration = new LinkedHashMap<>();
    public final List<String> warnings = new ArrayList<>();
    public final Map<String, TLMsg> nodeOutputs = new LinkedHashMap<>();

    /**
     * 崩溃时正在执行、且未落终态的节点：resume 后必须重跑（at-least-once），
     * 其副作用可能重复——上层据此告警。
     */
    public List<String> uncertainNodes() {
        List<String> out = new ArrayList<>();
        for (String nid : runningNodes) {
            if (!completed.contains(nid) && !skipped.contains(nid) && !failed.contains(nid)) {
                out.add(nid);
            }
        }
        return out;
    }

    /** 用快照重建运行上下文（input 来自 runs 表，不随每份快照重复）。 */
    public TLWorkflowContext toContext(TLMsg input) {
        TLWorkflowContext ctx = new TLWorkflowContext(input);
        for (Map.Entry<String, TLMsg> e : nodeOutputs.entrySet()) {
            ctx.putOutput(e.getKey(), e.getValue());
        }
        for (Map.Entry<String, String> e : nodeStatus.entrySet()) {
            ctx.putStatus(e.getKey(), e.getValue());
        }
        for (Map.Entry<String, Long> e : nodeDuration.entrySet()) {
            ctx.putDuration(e.getKey(), e.getValue());
        }
        return ctx;
    }

    // ==================== JSON 编解码（checkpoints.payload） ====================

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    /** 快照 JSON 格式版本（M-W2：旧快照缺 v 按 v0 兼容读取，未来不兼容变更递增并迁移/拒绝）。 */
    public static final int FORMAT_VERSION = 1;

    /** 编码为完整快照 JSON（nodeOutputs 走 TLMsgCodec 类型保真）。 */
    public String toJson(List<String> degraded) {
        JsonObject root = new JsonObject();
        root.addProperty("v", FORMAT_VERSION);   // M-W2：格式版本号
        root.addProperty("seq", seq);
        if (reason != null) root.addProperty("reason", reason);
        if (nodeId != null) root.addProperty("nodeId", nodeId);
        root.addProperty("createdAt", createdAt);

        root.add("completed", strings(completed));
        root.add("skipped", strings(skipped));
        root.add("failed", strings(failed));
        root.add("fallbackActivated", strings(fallbackActivated));
        root.add("runningNodes", strings(runningNodes));
        root.add("warnings", strings(warnings));

        root.add("inDegree", ints(inDegree));
        root.add("liveIncoming", ints(liveIncoming));
        root.add("decidedIn", ints(decidedIn));
        root.add("retryCounts", ints(retryCounts));

        JsonObject edge = new JsonObject();
        for (Map.Entry<String, String> e : edgeDecisions.entrySet()) {
            if (e.getValue() != null) edge.addProperty(e.getKey(), e.getValue());
        }
        root.add("edgeDecisions", edge);

        JsonObject status = new JsonObject();
        for (Map.Entry<String, String> e : nodeStatus.entrySet()) {
            if (e.getValue() != null) status.addProperty(e.getKey(), e.getValue());
        }
        root.add("nodeStatus", status);

        JsonObject duration = new JsonObject();
        for (Map.Entry<String, Long> e : nodeDuration.entrySet()) {
            if (e.getValue() != null) duration.addProperty(e.getKey(), e.getValue());
        }
        root.add("nodeDuration", duration);

        JsonObject outputs = new JsonObject();
        for (Map.Entry<String, TLMsg> e : nodeOutputs.entrySet()) {
            List<String> tmp = new ArrayList<>();
            outputs.add(e.getKey(), TLMsgCodec.encode(e.getValue(), tmp));
            if (degraded != null) {
                for (String d : tmp) degraded.add("nodeOutputs." + e.getKey() + " → " + d);
            }
        }
        root.add("nodeOutputs", outputs);
        return GSON.toJson(root);
    }

    /** 解码快照；空/非法 JSON 抛 IllegalArgumentException（resume 拒绝恢复）。 */
    public static TLWorkflowSnapshot fromJson(String json) {
        if (json == null || json.trim().isEmpty()) {
            throw new IllegalArgumentException("snapshot payload 为空");
        }
        JsonObject root;
        try {
            root = JsonParser.parseString(json).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("snapshot payload 非法 JSON: " + e.getMessage(), e);
        }
        if (root.has("v") && !root.get("v").isJsonNull()) {
            int v;
            try { v = root.get("v").getAsInt(); }
            catch (RuntimeException e) { throw new IllegalArgumentException("snapshot 版本号非法", e); }
            if (v != FORMAT_VERSION)
                throw new IllegalArgumentException("不支持的 snapshot 格式版本: " + v
                        + "（当前支持 " + FORMAT_VERSION + "）");
        }
        try {
            return parseSnapshot(root);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("snapshot 解码失败: " + e.getMessage(), e);
        }
    }

    private static TLWorkflowSnapshot parseSnapshot(JsonObject root) {
        TLWorkflowSnapshot s = new TLWorkflowSnapshot();
        if (root.has("seq") && !root.get("seq").isJsonNull()) s.seq = root.get("seq").getAsInt();
        if (root.has("reason") && !root.get("reason").isJsonNull()) s.reason = root.get("reason").getAsString();
        if (root.has("nodeId") && !root.get("nodeId").isJsonNull()) s.nodeId = root.get("nodeId").getAsString();
        if (root.has("createdAt") && !root.get("createdAt").isJsonNull()) s.createdAt = root.get("createdAt").getAsLong();

        readStrings(root, "completed", s.completed);
        readStrings(root, "skipped", s.skipped);
        readStrings(root, "failed", s.failed);
        readStrings(root, "fallbackActivated", s.fallbackActivated);
        readStrings(root, "runningNodes", s.runningNodes);
        readStrings(root, "warnings", s.warnings);

        readInts(root, "inDegree", s.inDegree);
        readInts(root, "liveIncoming", s.liveIncoming);
        readInts(root, "decidedIn", s.decidedIn);
        readInts(root, "retryCounts", s.retryCounts);

        if (root.has("edgeDecisions") && root.get("edgeDecisions").isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : root.getAsJsonObject("edgeDecisions").entrySet()) {
                if (!e.getValue().isJsonNull()) s.edgeDecisions.put(e.getKey(), e.getValue().getAsString());
            }
        }
        if (root.has("nodeStatus") && root.get("nodeStatus").isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : root.getAsJsonObject("nodeStatus").entrySet()) {
                if (!e.getValue().isJsonNull()) s.nodeStatus.put(e.getKey(), e.getValue().getAsString());
            }
        }
        if (root.has("nodeDuration") && root.get("nodeDuration").isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : root.getAsJsonObject("nodeDuration").entrySet()) {
                if (!e.getValue().isJsonNull()) s.nodeDuration.put(e.getKey(), e.getValue().getAsLong());
            }
        }
        if (root.has("nodeOutputs") && root.get("nodeOutputs").isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : root.getAsJsonObject("nodeOutputs").entrySet()) {
                if (!e.getValue().isJsonNull()) {
                    s.nodeOutputs.put(e.getKey(), TLMsgCodec.decode(e.getValue().getAsJsonObject()));
                }
            }
        }
        return s;
    }

    private static JsonArray strings(List<String> list) {
        JsonArray arr = new JsonArray();
        for (String v : list) if (v != null) arr.add(v);
        return arr;
    }

    private static JsonObject ints(Map<String, Integer> map) {
        JsonObject o = new JsonObject();
        for (Map.Entry<String, Integer> e : map.entrySet()) {
            if (e.getValue() != null) o.addProperty(e.getKey(), e.getValue());
        }
        return o;
    }

    private static void readStrings(JsonObject root, String key, List<String> target) {
        if (!root.has(key) || !root.get(key).isJsonArray()) return;
        for (JsonElement el : root.getAsJsonArray(key)) {
            if (el != null && !el.isJsonNull()) target.add(el.getAsString());
        }
    }

    private static void readInts(JsonObject root, String key, Map<String, Integer> target) {
        if (!root.has(key) || !root.get(key).isJsonObject()) return;
        for (Map.Entry<String, JsonElement> e : root.getAsJsonObject(key).entrySet()) {
            if (!e.getValue().isJsonNull()) target.put(e.getKey(), e.getValue().getAsInt());
        }
    }

    @Override
    public String toString() {
        return "Snapshot[seq=" + seq + ", reason=" + reason + ", node=" + nodeId
                + ", completed=" + completed.size() + ", skipped=" + skipped.size()
                + ", failed=" + failed.size() + ", running=" + runningNodes + "]";
    }
}
