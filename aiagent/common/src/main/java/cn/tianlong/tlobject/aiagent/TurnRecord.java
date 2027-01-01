package cn.tianlong.tlobject.aiagent;

import java.util.ArrayList;
import java.util.List;

/**
 * checkpoint/commit 所需的轮次快照；ChatTurn 在调用时构造。
 * history 是快照副本，外部不会在提交期间被 Turn 继续修改。
 */
final class TurnRecord {

    final TurnIdentity id;
    final TurnPlan plan;
    final String userMessage;
    final List<TLConversationHistory> history;
    final int msgStartIdx;
    final List<TLConversationHistory> resumeRoundMessages;
    final boolean noHistory;
    final String model;
    final double temperature;
    final int maxTokens;
    final String reasoningMode;
    final boolean reasoningVisible;
    final int iterations;
    final TurnOutcome.Tokens tokens;
    final int finalAssistantIdx;
    final String reasoning;
    /** 本轮端到端耗时（ChatTurn 开始 → 本次快照） */
    final long durationMs;
    /** 本轮工具执行终态为 error/timeout/aborted 的条数（供 turnResult 契约） */
    final int toolErrorCount;
    /** 本轮实际执行的工具结果条数（成功率分母） */
    final int toolCallCount;
    /** 本轮结构化文件变更归集器（工具写/删/输入） */
    final TLTurnFileTracker fileTracker;
    /** 本轮 submit_result 提交的载荷（summary/content/data）；未调用为 null */
    final java.util.Map<String, Object> submitPayload;
    /** 本轮所有 agent 类工具返回的子信封（{callId, tool, result}，供聚合 children） */
    final List<java.util.Map<String, Object>> children;
    /** 最后一次终答 LLM 的 finish_reason（stop/length/incomplete…；ChatTurn 写入，用于截断标记） */
    String finishReason = "";
    /** 终答仍被输出长度限制截断（length/incomplete；自动续写后仍未完整时为 true） */
    boolean outputTruncated = false;

    TurnRecord(TurnIdentity id, TurnPlan plan, String userMessage,
               List<TLConversationHistory> history, int msgStartIdx,
               List<TLConversationHistory> resumeRoundMessages, boolean noHistory,
               String model, double temperature, int maxTokens,
               String reasoningMode, boolean reasoningVisible,
               int iterations, TurnOutcome.Tokens tokens, int finalAssistantIdx,
               String reasoning, long durationMs, int toolErrorCount,
               int toolCallCount, TLTurnFileTracker fileTracker,
               java.util.Map<String, Object> submitPayload,
               List<java.util.Map<String, Object>> children) {
        this.id = id;
        this.plan = plan;
        this.userMessage = userMessage;
        this.history = new ArrayList<>(history);
        this.msgStartIdx = msgStartIdx;
        this.resumeRoundMessages = resumeRoundMessages == null
                ? null : new ArrayList<>(resumeRoundMessages);
        this.noHistory = noHistory;
        this.model = model;
        this.temperature = temperature;
        this.maxTokens = maxTokens;
        this.reasoningMode = reasoningMode;
        this.reasoningVisible = reasoningVisible;
        this.iterations = iterations;
        this.tokens = tokens;
        this.finalAssistantIdx = finalAssistantIdx;
        this.reasoning = reasoning;
        this.durationMs = durationMs;
        this.toolErrorCount = toolErrorCount;
        this.toolCallCount = toolCallCount;
        this.fileTracker = fileTracker;
        this.submitPayload = submitPayload;
        this.children = children == null ? new ArrayList<>() : new ArrayList<>(children);
    }

    /** 本轮落盘消息 = 恢复轮原消息前缀 + 本轮增量；同一 roundId last-wins。 */
    List<TLConversationHistory> roundMessages() {
        List<TLConversationHistory> delta = new ArrayList<>();
        if (msgStartIdx < history.size()) {
            delta.addAll(history.subList(msgStartIdx, history.size()));
        }
        if (resumeRoundMessages == null || resumeRoundMessages.isEmpty()) return delta;
        List<TLConversationHistory> out = new ArrayList<>(
                resumeRoundMessages.size() + delta.size());
        out.addAll(resumeRoundMessages);
        out.addAll(delta);
        return out;
    }
}
