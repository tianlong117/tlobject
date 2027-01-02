package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLMsg;

import java.util.ArrayList;
import java.util.List;

/**
 * 一轮的内容快照：由 Agent 在轮开始前准备并注入。
 * Turn 不从这里之外读取 context / memory / 会话历史。
 */
final class TurnSeed {

    // 身份与请求
    final TLMsg msg;
    final String sessionId;
    final String rootSessionId;
    final String roundId;
    final String userId;
    final String agentName;
    final String userMessage;
    final TurnPlan plan;

    // 内容
    final List<TLConversationHistory> history;
    final int msgStartIdx;
    final List<TLConversationHistory> resumeRoundMessages;
    final String memoryContext;
    final List<TLFunctionDefinition> toolDefs;

    // 请求参数快照
    final String model;
    final double temperature;
    final int maxTokens;
    final String reasoningMode;
    final boolean reasoningVisible;
    final boolean noHistory;
    final boolean intentCacheEnabled;
    final int maxToolCallIterations;
    final int thinkingBudget;
    final boolean todoGateEnabled;
    final int todoGateMaxRetries;

    // 运行时出口
    final StreamSink sink;
    final CancelSignal cancel;
    /** 历史设计占位（H-51：从未被构造/读取；审批 decision 已折算进 TLToolCall.arguments） */
    final ApprovalResume approvalResume;

    // 清单门（mid-loop stale todo gate，借鉴龙小智 todo-gate）：默认关闭——TLAiAgent 按配置设置；
    // 测试直接构造 seed 不受影响（旧行为不变）。
    boolean todoStaleGateEnabled = false;
    int todoStaleEvery = 6;
    int todoStaleReminds = 3;
    int todoStaleMaxRefusals = 3;
    String todoStaleSkipTools = "todo,request_clarification";
    // 截断续写拼接（finish_reason=length/incomplete）：默认关闭，节点/子代理按配置开启
    boolean autoContinueOnLength = false;
    int continueOnLengthMax = 1;

    // 单轮累计 token 预算（0=不限）与非法/畸形工具参数累计上限（0=不限）：TLAiAgent 按配置写入（可变字段兼容旧测试）
    long maxTurnTokens = 0;
    int invalidArgsMax = 5;
    /** 异步工具等待上限（ms；0=一直等直到事件/取消）：超过后取消未完成 handle 并让模型基于已有结果收尾 */
    long asyncWaitTimeoutMs = 0;

    // 过程汇报路由（TLAgentReport）：由 TLAiAgent.runChat 按本轮入口消息计算后写入（可变字段兼容旧测试）。
    // reportTo=父级汇报端点 id（空=会话根）；reportPath=本 agent 完整路径；selfReportEndpoint=本 agent 本轮端点（缺省不下发）。
    String reportTo = "";
    String reportPath = "";
    String selfReportEndpoint = "";
    int reportDepth = 0;

    TurnSeed(TLMsg msg,
             String sessionId, String rootSessionId, String roundId, String userId, String agentName,
             String userMessage, TurnPlan plan,
             List<TLConversationHistory> history, int msgStartIdx,
             List<TLConversationHistory> resumeRoundMessages,
             String memoryContext, List<TLFunctionDefinition> toolDefs,
             String model, double temperature, int maxTokens,
             String reasoningMode, boolean reasoningVisible,
             boolean noHistory, boolean intentCacheEnabled, int maxToolCallIterations,
             int thinkingBudget, boolean todoGateEnabled, int todoGateMaxRetries,
             StreamSink sink, CancelSignal cancel, ApprovalResume approvalResume) {
        this.msg = msg;
        this.sessionId = sessionId;
        this.rootSessionId = rootSessionId;
        this.roundId = roundId;
        this.userId = userId;
        this.agentName = agentName;
        this.userMessage = userMessage;
        this.plan = plan;
        this.history = new ArrayList<>(history);
        this.msgStartIdx = msgStartIdx;
        this.resumeRoundMessages = resumeRoundMessages == null
                ? null : new ArrayList<>(resumeRoundMessages);
        this.memoryContext = memoryContext;
        this.toolDefs = toolDefs == null ? new ArrayList<>() : new ArrayList<>(toolDefs);
        this.model = model;
        this.temperature = temperature;
        this.maxTokens = maxTokens;
        this.reasoningMode = reasoningMode;
        this.reasoningVisible = reasoningVisible;
        this.noHistory = noHistory;
        this.intentCacheEnabled = intentCacheEnabled;
        this.maxToolCallIterations = maxToolCallIterations;
        this.thinkingBudget = thinkingBudget;
        this.todoGateEnabled = todoGateEnabled;
        this.todoGateMaxRetries = todoGateMaxRetries;
        this.sink = sink;
        this.cancel = cancel;
        this.approvalResume = approvalResume;
    }

    TurnIdentity identity() {
        return new TurnIdentity(sessionId, rootSessionId, roundId, userId, agentName);
    }

    boolean streaming() {
        return sink != null && !sink.isNull();
    }
}
