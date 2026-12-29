package cn.tianlong.tlobject.aiagent.policy;

/**
 * 工具副作用幂等存储（2026-12-28；2026-12-29 增加执行代次 token / 结构化结果载荷）。
 * 用于 workflow 节点 / Agent 组重跑（恢复、停止后继续）或重试时对
 * "相同作用域 + 工具 + 调用序号 + 参数"的写类工具调用去重：
 * <ul>
 *   <li>{@link BeginStatus#REPLAY}：上次已成功，直接返回缓存结果（含完整 ToolResult 载荷）；</li>
 *   <li>{@link BeginStatus#IN_PROGRESS}：同一调用正在执行，拒绝重复执行；</li>
 *   <li>{@link BeginStatus#NEW}：首个执行者，执行完调用 {@link #complete} / {@link #fail}。</li>
 * </ul>
 *
 * <p><strong>代次防护</strong>：{@link #begin} 为 NEW 生成唯一 {@code token}；之后
 * {@code complete}/{@code fail} 必须带同一 token 才生效——旧执行超时/租约过期后新执行
 * 已创建新记录，旧执行迟到的 complete/fail 不会覆盖新执行的状态或删除它的占位。</p>
 *
 * <p>语义边界：只有成功完成后才重放；失败/中断调用 {@link #fail} 记录失败墓碑（允许下次
 * 重试；同一 token 的真实结果迟到成功时仍可恢复为 DONE，除非已开始新执行）。
 * 不做"恰好一次"承诺——失败时副作用可能已发生，属已知边界。</p>
 */
public interface TLToolIdempotencyStore {

    enum BeginStatus { NEW, REPLAY, IN_PROGRESS }

    final class BeginResult {
        public final BeginStatus status;
        public final String output;
        /** NEW 时的执行代次 token（complete/fail 必须带回）；REPLAY/IN_PROGRESS 为 null */
        public final String token;
        /** REPLAY 时的完整结构化结果载荷（由调用方定义，如 ToolResult 快照）；可为 null */
        public final Object payload;

        public BeginResult(BeginStatus status, String output) {
            this(status, output, null, null);
        }

        public BeginResult(BeginStatus status, String output, String token, Object payload) {
            this.status = status;
            this.output = output == null ? "" : output;
            this.token = token;
            this.payload = payload;
        }
    }

    /** 执行前登记：NEW（带 token）=首次执行；REPLAY=返回缓存结果；IN_PROGRESS=同 key 正在执行 */
    BeginResult begin(String key, String toolName, long ttlMs);

    /**
     * 执行成功：记录结果供重放。仅当当前记录（或失败墓碑）token 匹配时生效。
     *
     * @param payload 完整结构化结果（可为 null；REPLAY 时原样返回给调用方）
     * @param output  纯文本输出（兼容旧调用方）
     * @return true=已记录；false=token 不匹配/已被新执行取代/已是 DONE
     */
    boolean complete(String key, String token, Object payload, String output);

    /**
     * 执行失败/被拒绝/超时：删除 RUNNING 占位（记失败墓碑，允许下次重试；同一 token 的
     * 真实成功结果迟到时仍可转 DONE）。仅当 token 匹配当前 RUNNING 记录时生效。
     *
     * @return true=已释放占位
     */
    boolean fail(String key, String token);

    int size();
}
