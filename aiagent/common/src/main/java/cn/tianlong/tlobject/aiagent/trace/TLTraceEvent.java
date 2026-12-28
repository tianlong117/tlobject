package cn.tianlong.tlobject.aiagent.trace;

/**
 * 可观测导出用的标准 trace 事件（2026-12-28）：由 agentMonitor.recordStage 的环节记录
 * 转换而来（roundStart/llmRequest/llmResponse/toolStart/toolEnd/approvalRequested/approvalDecided/roundEnd/autoDelegate）。
 * 只含元数据（不含 messages 原文 payload——payload 可能很大也含用户内容）。
 */
public final class TLTraceEvent {
    public long ts;
    public String agentName;
    public String sessionId;
    public String rootSessionId;
    public String roundId;
    public String userId;
    public String stage;
    public String detail;
    public long durationMs;
}
