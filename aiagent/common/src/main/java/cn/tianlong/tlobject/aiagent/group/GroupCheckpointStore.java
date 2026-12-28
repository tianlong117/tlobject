package cn.tianlong.tlobject.aiagent.group;

import java.util.List;
import java.util.Map;

/**
 * Agent 组 checkpoint 存储接口：生产实现是 {@link TLGroupCheckpointer}（DB 表），
 * 自测用内存实现。{@code TLAgentGroup} 只依赖本接口。
 *
 * <p>与 {@code WorkflowCheckpointStore} 同一取舍：全量快照、恢复只读最新一份、
 * 写入失败不拖垮业务（degraded）。</p>
 *
 * @author tianlong
 * @since 2026/12/12
 */
public interface GroupCheckpointStore {

    /** 运行主记录 */
    final class RunRecord {
        public String threadId;
        public String groupName;
        public String ownerUserId;
        public String sessionId;
        public String rootSessionId;
        public String roundId;
        public String toolId;
        public String toolName;
        public String callerAgent;
        public String mode;
        public String memberNames;
        public String inputJson;
        public String status;
        public String finalOutput;
        public int lastSeq;
        public boolean degraded;
        public int version;
        public long createdAt;
        public long updatedAt;
    }

    /** beginRun 结果 */
    final class BeginResult {
        public final boolean ok;
        public final String error;

        public BeginResult(boolean ok, String error) {
            this.ok = ok;
            this.error = error == null ? "" : error;
        }

        public static BeginResult ok() { return new BeginResult(true, ""); }
        public static BeginResult fail(String error) { return new BeginResult(false, error); }
    }

    /** 登记一次运行（status=RUNNING）；threadId 已存在时按状态拒绝。 */
    BeginResult beginRun(RunRecord rec);

    /** 追加一份全量快照（seq 由实现分配）；失败返回 false 并标 degraded。 */
    boolean appendSnapshot(String threadId, TLGroupSnapshot snapshot);

    /** 收尾：更新运行状态与终答。 */
    void finishRun(String threadId, String status, String finalOutput);

    /**
     * 状态迁移 CAS（2026-12-28）：仅当当前状态属于 fromStatuses（为空=不限）时原子置 toStatus；
     * 返回 false = 状态已被并发修改（另一实例已抢占/已终态/行不存在）。
     * 默认实现退化为 {@link #finishRun}（内存 fake store 保持旧行为）。
     */
    default boolean casStatus(String threadId, String toStatus, String finalOutput, String... fromStatuses) {
        finishRun(threadId, toStatus, finalOutput);
        return true;
    }

    RunRecord loadRun(String threadId);

    /** 最新一份全量快照（恢复不重放）。 */
    TLGroupSnapshot loadLatestSnapshot(String threadId);

    /** 按 owner + roundId 查运行明细（会话断点恢复联动用），created_at 升序。 */
    List<Map<String, Object>> listRunsForRound(String ownerUserId, String roundId, int limit);

    /** 启动清扫：上个进程遗留的 RUNNING 收口为 INTERRUPTED。 */
    void sweepStaleRuns();

    /** 彻底删除用户数据。 */
    void purgeUser(String ownerUserId);
}
