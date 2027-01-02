package cn.tianlong.tlobject.aiagent;

import java.util.List;
import java.util.Set;

/**
 * ChatTurn 的异步工具事件出入口（生产实现由 TLAiAgent.TurnRoles 提供；null=不支持，旧测试兼容）。
 *
 * <p>与 {@link TurnSteering} 平行：ChatTurn 在安全点（迭代顶部 / 等待循环）取走本会话排队的
 * 异步事件（{@link TLAgentEvent}），把终态/进展注入历史并继续主循环；等待期间阻塞在
 * {@link #await(String, long)} 上（带超时切片以便检查取消）。</p>
 */
interface TurnAsyncEvents {

    /** 取走本会话当前排队的全部异步事件（非阻塞；无则返回空列表）。 */
    List<TLAgentEvent.Event> drain(String sessionId);

    /**
     * 阻塞等待本会话出现新事件或超时（毫秒，&lt;=0 按短切片处理）。
     * @return true=已有可取事件；false=超时仍无事件
     */
    boolean await(String sessionId, long timeoutMs) throws InterruptedException;

    /** 丢弃指定 handle 的排队事件（轮次终态/取消时清理，防旧轮事件泄漏到后续轮）。 */
    void discard(String sessionId, Set<String> handles);
}
