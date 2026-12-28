package cn.tianlong.tlobject.aiagent.policy;

/**
 * 工具副作用幂等存储（2026-12-28）。用于 workflow 节点 / Agent 组重跑（恢复、停止后继续）
 * 或重试时对"相同作用域 + 工具 + 参数"的写类工具调用去重：
 * <ul>
 *   <li>{@link BeginStatus#REPLAY}：上次已成功，直接返回缓存结果；</li>
 *   <li>{@link BeginStatus#IN_PROGRESS}：同一调用正在执行，拒绝重复执行；</li>
 *   <li>{@link BeginStatus#NEW}：首个执行者，执行完调用 {@link #complete} / {@link #fail}。</li>
 * </ul>
 * 语义边界：只有成功完成后才重放；失败/中断调用 {@link #fail} 删除占位允许重试
 * （不做"恰好一次"承诺——失败时副作用可能已发生，属已知边界）。
 */
public interface TLToolIdempotencyStore {

    enum BeginStatus { NEW, REPLAY, IN_PROGRESS }

    final class BeginResult {
        public final BeginStatus status;
        public final String output;

        public BeginResult(BeginStatus status, String output) {
            this.status = status;
            this.output = output == null ? "" : output;
        }
    }

    /** 执行前登记：NEW=首次执行；REPLAY=返回缓存结果；IN_PROGRESS=同 key 正在执行 */
    BeginResult begin(String key, String toolName, long ttlMs);

    /** 执行成功：记录结果供重放 */
    void complete(String key, String output);

    /** 执行失败/被拒绝/超时：删除占位，允许下次重试 */
    void fail(String key);

    int size();
}
