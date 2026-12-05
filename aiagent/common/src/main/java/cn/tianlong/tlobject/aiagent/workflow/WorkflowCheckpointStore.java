package cn.tianlong.tlobject.aiagent.workflow;

import java.util.List;
import java.util.Map;

/**
 * 工作流 checkpoint 存储接口：生产实现是 {@link TLWorkflowCheckpointer}（DB 表），
 * 自测用内存实现。宿主 {@code TLAgentWorkflow} 只依赖本接口。
 *
 * @author tianlong
 * @since 2026/12/5
 */
public interface WorkflowCheckpointStore {

    /** 运行记录 */
    final class RunRecord {
        public String threadId;
        public String workflowName;
        public String ownerUserId;
        public String sessionId;
        public String rootSessionId;
        public String roundId;
        public String graphHash;
        public String graphSnapshot;
        public String inputJson;
        public String status;
        public int lastSeq;
        public boolean degraded;
        public int maxParallel;
        public long workflowTimeout;
        public long createdAt;
        public long updatedAt;
    }

    /** beginRun 结果 */
    final class BeginResult {
        public final boolean ok;
        public final String error;

        public BeginResult(boolean ok, String error) {
            this.ok = ok;
            this.error = error;
        }

        public static BeginResult ok() { return new BeginResult(true, ""); }
        public static BeginResult fail(String error) { return new BeginResult(false, error); }
    }

    /** 登记一次运行（status=RUNNING）；threadId 已存在时按状态拒绝。 */
    BeginResult beginRun(String threadId, String workflowName, String ownerUserId,
                         String sessionId, String rootSessionId, String roundId,
                         String graphSnapshot, String graphHash, String inputJson,
                         int maxParallel, long workflowTimeout);

    /** 追加一份全量快照（seq 由实现分配）；失败返回 false 并标 degraded。 */
    boolean appendSnapshot(String threadId, TLWorkflowSnapshot snapshot);

    /** 收尾：更新运行状态。 */
    void finishRun(String threadId, String status, String message);

    /** 放弃：status=ABORTED。 */
    boolean abort(String threadId);

    /** 启动清扫：上个进程遗留的 RUNNING 收口为 INTERRUPTED。 */
    void sweepStaleRuns();

    RunRecord loadRun(String threadId);

    /** 最新一份全量快照（恢复不重放）。 */
    TLWorkflowSnapshot loadLatestSnapshot(String threadId);

    /** 状态演进序列（摘要；full=true 附 payload）。 */
    List<Map<String, Object>> trace(String threadId, int fromSeq, int toSeq, boolean full);

    /** 本用户的运行列表。 */
    List<Map<String, Object>> listRuns(String ownerUserId, String status, int limit);

    /**
     * 按轮次查询运行明细（会话断点恢复联动用）：owner + round_id 过滤，按 created_at 升序，
     * SELECT 含 round_id 与 input_json（调用方自行解码 toolId/skillInput）。
     */
    default List<Map<String, Object>> listRunsForRound(String ownerUserId, String roundId, int limit) {
        return java.util.Collections.emptyList();
    }

    /** 读取指定 seq 的全量快照（Fork 用）；不存在返回 null。 */
    default TLWorkflowSnapshot loadSnapshotAt(String threadId, int seq) {
        return null;
    }

    /** 彻底删除用户数据。 */
    void purgeUser(String ownerUserId);
}
