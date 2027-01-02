package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一轮 chat 的执行主体（瞬态 TLBaseModule：new，不 start/不注册/不读配置）。
 *
 * <p>职责：LLM 调用（同步/流式）→ tool_calls 解析/执行 → 结果入史 → 终态判定，
 * 然后交 TurnCommitter 做 checkpoint/commit。会话锁/取消/运行计数仍在 Agent/SessionRegistry。</p>
 *
 * <p>名字：{@code turn:<agent>:<roundId>}，不注册；工具执行消息显式带 AI_P_AGENTNAME，
 * 工具进度回到本实例后透传父 Agent。</p>
 */
final class ChatTurn extends TLBaseModule implements TLAiAgentParamString {

    private static final boolean STREAM_TOOL_ROUNDS = false;

    enum Phase { CREATED, RUNNING, COMMITTED, CLOSED }

    private final TurnSeed seed;
    private final TurnDeps deps;

    private final List<TLConversationHistory> history;
    private final int msgStartIdx;
    private final String memoryContext;
    private final List<TLFunctionDefinition> toolDefs;

    private Phase phase = Phase.CREATED;
    private int iteration;
    private final long[] turnTokens = {0, 0, 0};
    private final long[] cacheTurn = {0, 0, 0};
    private final StringBuilder allReasoning = new StringBuilder();
    private boolean finalAnswerStreamed;
    private boolean streamFinished;
    private int finalAssistantIdx = -1;
    /** 本轮因"清单未完成"被强制续跑的次数（上限 seed.todoGateMaxRetries） */
    private int todoGateRetries;
    /** 最后一次终答 LLM 的 finish_reason 与是否仍被输出长度截断（→ TurnRecord → 信封 meta） */
    private String lastFinishReason = "";
    private boolean outputTruncated;
    /** 截断续写拼接（finish_reason=length/incomplete）：已续写次数 + 已收集段落 */
    private int lengthContinueCount;
    private final List<String> lengthSegments = new ArrayList<>();
    /** 清单门（mid-loop stale todo gate，借鉴龙小智 todo-gate）：自上次 todo 更新后操作数 / 本轮提醒/拒绝计数 */
    private int todoStaleExecuted;
    private int todoStaleFrom;
    private int todoStaleReminded;
    private int todoStaleRefused;
    private int todoStaleRemindStep = -1;
    private int todoStaleRefuseStep = -1;
    /** 本轮是否调用过文件类工具（fileAgent/word 等）：文件交付门禁用 */
    private boolean fileToolCalled;
    /** 文件交付门禁：用户要求文件但直出/终答未生成文件时的续跑次数 */
    private int fileDeliverableGateRetries;
    /**
     * 文件交付门禁上限：directOutput 工具（如 poemWorkflow）会让本轮立即收尾，
     * 系统提示里"返回后继续委托 fileAgent"在机制上不可能执行；用户明确要文件时
     * 最多强制续跑两次，仍无文件工具就如实标注未生成（2026-11-28 Word 事故）。
     */
    private static final int FILE_DELIVERABLE_GATE_MAX_RETRIES = 2;
    /** 视为"能产出文件"的工具名（小写；另含任何名称里带 file 的工具） */
    private static final Set<String> FILE_DELIVERABLE_TOOL_NAMES = new HashSet<>(Arrays.asList(
            "fileagent", "word", "file_operation", "codeagent", "codingagent"));
    /** 本轮开始时间/工具错误计数：供 turnResult 输出契约（耗时、toolErrorCount） */
    private final long turnStartTs = System.currentTimeMillis();
    private int toolErrorCount;
    private int toolCallCount;
    /** 收敛门禁：相同 tool+args+result 连续重复 → 先提醒、再 no_progress 收尾 */
    private boolean convergenceGateEnabled = true;
    private int convergenceRepeatThreshold = 3;
    private int convergenceMaxRepeats = 5;
    private String lastBatchSignature;
    private int convergenceRepeats;
    private boolean convergenceReminded;
    /** schema 失败预算：同一工具连续参数不合法 → 提醒 / no_progress */
    private boolean schemaFailureGateEnabled = true;
    private int schemaFailureWarnThreshold = 2;
    private int schemaFailureMax = 3;
    /** 单轮 token 预算状态（seed.maxTurnTokens>0 时生效）：80% 提醒 / 用尽后停工具 */
    private boolean budgetNearNotified;
    private boolean budgetOverNotified;
    private boolean budgetExhausted;
    /** 预算耗尽后是否已放行一次「最终报告写入」（file_operation write/edit）；用完后再调工具即截断 */
    private boolean budgetWriteGraceUsed;
    /** 本轮累计「工具调用参数 JSON 非法/畸形」次数（seed.invalidArgsMax 上限，防白耗步数） */
    private int invalidArgsCount;
    /** 本轮结构化文件变更归集（后端权威判定，前端只消费结构化字段） */
    private final TLTurnFileTracker fileTracker = new TLTurnFileTracker();
    private final Map<String, Integer> schemaFailureCounts = new HashMap<>();
    private final Set<String> schemaWarnedTools = new HashSet<>();
    /** 本轮瞬态 system 提醒（todo 收尾门禁）；只进发送视图，不落 history/会话存储 */
    private final List<TLConversationHistory> transientSystems = new ArrayList<>();
    /** history 有新增但尚未落 checkpoint（如文件门禁草稿入史后 continue）：顶部安全点补写 */
    private boolean historyDirty;
    /** submit_result 提交载荷（本轮）；未调用为 null */
    private Map<String, Object> submitPayload;
    /** required 模式：普通文本收尾未调用 submit_result 的提醒次数 */
    private int submitMissingRetries;
    /** submit_result 参数非法/混批的重试次数 */
    private int submitInvalidRetries;
    /** 本轮所有 agent 类工具返回的子信封（{callId, tool, result}） */
    private final List<Map<String, Object>> childEntries = new ArrayList<>();
    /** 自动委托是否已注入（仅普通用户轮首轮一次） */
    private boolean autoDelegated;

    /** 异步工具（返回 asyncHandle 的工具）：handle → 发起任务（轮内未完成时等待事件；终态/取消时发取消消息） */
    private static final class AsyncPending {
        final String handle;
        final TLToolExecutor.ToolTask task;
        final String cancelAction;

        AsyncPending(String handle, TLToolExecutor.ToolTask task, String cancelAction) {
            this.handle = handle;
            this.task = task;
            this.cancelAction = cancelAction;
        }
    }
    private final Map<String, AsyncPending> pendingAsync = new LinkedHashMap<>();
    /** 异步事件/等待带来的额外迭代预算：每注入一个事件批次 +1（封顶），不挤占原步数预算 */
    private int asyncBonusIterations;
    private static final int ASYNC_BONUS_MAX = 100;

    /** 生产构造器：带 factory（putLog 走日志模块）。 */
    ChatTurn(String name, TLObjectFactory factory, TurnSeed seed, TurnDeps deps) {
        super(name, factory);
        this.seed = seed;
        this.deps = deps;
        this.history = new ArrayList<>(seed.history);
        this.msgStartIdx = seed.msgStartIdx;
        this.memoryContext = seed.memoryContext;
        this.toolDefs = seed.toolDefs == null ? new ArrayList<>() : new ArrayList<>(seed.toolDefs);
    }

    /** 单测构造器：不带 factory（putLog 不落日志模块）。 */
    ChatTurn(String name, TurnSeed seed, TurnDeps deps) {
        super(name);
        this.seed = seed;
        this.deps = deps;
        this.history = new ArrayList<>(seed.history);
        this.msgStartIdx = seed.msgStartIdx;
        this.memoryContext = seed.memoryContext;
        this.toolDefs = seed.toolDefs == null ? new ArrayList<>() : new ArrayList<>(seed.toolDefs);
    }

    @Override
    protected TLBaseModule init() {
        // 瞬态对象：不从工厂/配置初始化；构造器已完成状态装配
        return this;
    }

    /** 由 Agent 在 run 前注入收敛门禁参数（测试可用默认值）。 */
    void setConvergenceConfig(boolean enabled, int threshold, int maxRepeats) {
        convergenceGateEnabled = enabled;
        convergenceRepeatThreshold = Math.max(2, threshold);
        convergenceMaxRepeats = Math.max(0, maxRepeats);
        if (convergenceMaxRepeats > 0 && convergenceMaxRepeats < convergenceRepeatThreshold)
            convergenceMaxRepeats = convergenceRepeatThreshold;
    }

    /** 工具参数连续校验失败预算（0 = 只提醒不硬停）。 */
    void setSchemaFailureConfig(boolean enabled, int warnThreshold, int maxFailures) {
        schemaFailureGateEnabled = enabled;
        schemaFailureWarnThreshold = Math.max(1, warnThreshold);
        schemaFailureMax = Math.max(0, maxFailures);
        if (schemaFailureMax > 0 && schemaFailureMax < schemaFailureWarnThreshold)
            schemaFailureMax = schemaFailureWarnThreshold;
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        // 工具执行器把进度回推给 fromWho（本 Turn 实例）；无状态透传给父 Agent。
        if (TOOL_PROGRESS.equals(msg.getAction()) && deps.parentAgent != null) {
            return putMsg(deps.parentAgent, msg);
        }
        return null;
    }

    TLMsg run() {
        if (phase != Phase.CREATED)
            throw new IllegalStateException("ChatTurn.run called twice: " + seed.roundId);
        phase = Phase.RUNNING;
        try {
            return runLoop();
        } catch (RuntimeException | Error e) {
            // 异常逃出主循环：不留孤儿后台异步任务
            cancelPendingAsync();
            throw e;
        }
    }

    private TLMsg runLoop() {
        int maxIterations = seed.maxToolCallIterations > 0 ? seed.maxToolCallIterations : 10;
        while (iteration < maxIterations + asyncBonusIterations) {
            ThreadTask.checkPauseHere();
            if (isCancelled() || ThreadTask.isCurrentCancelled()) {
                boolean byUser = isCancelled();
                return finish(new TurnOutcome.Aborted(byUser ? "user" : "threadTaskCancelled",
                        byUser, tokens(), iteration));
            }
            iteration++;

            // 迭代预算将尽（最后 2 次 LLM 调用前）：瞬态提醒模型先落盘已有发现再收尾，
            // 避免跑满上限只留一句"已达最大迭代次数"而文件未写。
            if (maxIterations >= 4 && iteration >= maxIterations - 1) {
                transientSystems.removeIf(h -> h != null && h.getContent() != null
                        && h.getContent().contains("[步数预算收尾]"));
                transientSystems.add(new TLConversationHistory(TLConversationHistory.Role.system,
                        "[步数预算收尾] 本轮工具调用即将达到上限（含本次还可调用 "
                                + (maxIterations - iteration + 1) + " 次模型）。请立刻停止新的探索："
                                + "若任务要求产出文件/报告，先用 write 把已确认的结论写入目标文件（哪怕不完整），"
                                + "再用简洁文本汇总已完成发现、未覆盖部分与原因。"));
            }
            // 单轮 token 预算（可选，seed.maxTurnTokens>0）：80% 提醒收尾；用尽后模型仍要调工具则直接截断
            if (seed.maxTurnTokens > 0) {
                long usedTokens = turnTokens[2] > 0 ? turnTokens[2] : turnTokens[0] + turnTokens[1];
                if (usedTokens >= seed.maxTurnTokens) {
                    budgetExhausted = true;
                    if (!budgetOverNotified) {
                        budgetOverNotified = true;
                        transientSystems.removeIf(h -> h != null && h.getContent() != null
                                && h.getContent().contains("[token 预算耗尽]"));
                        transientSystems.add(new TLConversationHistory(TLConversationHistory.Role.system,
                                "[token 预算耗尽] 本轮累计已用约 " + usedTokens + " tokens（预算 "
                                        + seed.maxTurnTokens + "）。禁止再调用其他工具：若报告文件尚未写入/未更新，"
                                        + "仅允许再用一次 file_operation 的 write/edit 把当前已确认内容写入目标报告文件；"
                                        + "之后直接输出最终结论（不要编造未读内容）。"));
                    }
                } else if (usedTokens >= seed.maxTurnTokens * 4 / 5 && !budgetNearNotified) {
                    budgetNearNotified = true;
                    transientSystems.removeIf(h -> h != null && h.getContent() != null
                            && h.getContent().contains("[token 预算提醒]"));
                    transientSystems.add(new TLConversationHistory(TLConversationHistory.Role.system,
                            "[token 预算提醒] 本轮已用约 " + usedTokens + " tokens（预算的 80%）。请收尾："
                                    + "先把已确认结论写入目标报告文件（若要求），不要再开始新的大文件阅读或重复调用。"));
                }
            }

            // 安全点 1：上一次工具批次已完整落史，下一次 LLM 请求前。checkpoint 只为持久化
            // 本安全点新到的插话/上一步新增但未落盘的消息；无条件写会让 iter2+ 顶部把工具
            // 批次后刚写的整轮原样再写一遍（同 roundId last-wins，纯浪费）。
            int drainedTop = drainSteeringIntoHistory();
            int drainedAsyncTop = drainAsyncEventsIntoHistory();
            if (drainedTop > 0 || drainedAsyncTop > 0 || historyDirty) {
                deps.committer.checkpoint(record());
                historyDirty = false;
            }
            // 自动委托（如 dialogAgent → aiagent_master）：普通用户轮首轮不经 LLM 路由——
            // 直接以用户原话构造一次 agent 工具调用（与正常 tool_calls 同一条执行/审批/结果
            // 处理链路），随后再让 LLM 读取返回的标准结果信封写人读回复。
            String autoTool = autoDelegateToolName();
            TLMsg llmResponse;
            long llmStartTs = System.currentTimeMillis();
            boolean autoDelegateTurn = false;
            if (iteration == 1 && !autoDelegated && seed.plan == TurnPlan.NORMAL
                    && !autoTool.isEmpty() && hasFunctionDef(autoTool)) {
                llmResponse = buildAutoDelegateResponse(autoTool);
                autoDelegated = true;
                autoDelegateTurn = true;
                putLog("[turn:" + seed.roundId + "] auto-delegate → " + autoTool
                        + "（跳过输入侧 LLM 路由轮）", LogLevel.INFO);
            } else {
                List<TLConversationHistory> sendList =
                        deps.viewBuilder.build(history, memoryContext, msgStartIdx, transientSystems);
                TLMsg llmMsg = buildLlmMsg(sendList);
                deps.observer.traceStage(seed.sessionId, seed.rootSessionId, seed.roundId, seed.userId,
                        "llmRequest", "iter=" + iteration + " model=" + seed.model, 0,
                        deps.observer.formatHistory(sendList));
                llmStartTs = System.currentTimeMillis();
                llmResponse = invokeLlm(llmMsg);
            }

            if (llmResponse == null) {
                if (isCancelled())
                    return finish(new TurnOutcome.Aborted("user", true, tokens(), iteration));
                return finish(new TurnOutcome.Failed(
                        "LLM Provider 无响应（provider 内部错误或提交失败）"));
            }
            if (isCancelled() || llmResponse.parseBoolean(AI_P_CANCELLED, false)) {
                boolean byUser = isCancelled();
                return finish(new TurnOutcome.Aborted(byUser ? "user" : "llmCancelled",
                        byUser, tokens(), iteration));
            }
            if (!llmResponse.parseBoolean(RESULT, false)) {
                String errMsg = llmResponse.getStringParam(AI_P_RESPONSE, null);
                if (errMsg == null || errMsg.isEmpty())
                    errMsg = "LLM 返回错误：HTTP " + llmResponse.getIntParam(AI_P_HTTPSTATUS, 0);
                return finish(new TurnOutcome.Failed(errMsg));
            }

            if (!autoDelegateTurn) {
                accumulateTokens(llmResponse);
                deps.observer.reportTokenUsage(seed.sessionId, seed.rootSessionId, seed.userId,
                        lastUsage, lastCache);
                deps.observer.traceStage(seed.sessionId, seed.rootSessionId, seed.roundId, seed.userId,
                        "llmResponse",
                        "tokens=" + turnTokens[1] + "/" + turnTokens[2]
                                + " cache=" + cacheTurn[1] + "/" + cacheTurn[0],
                        System.currentTimeMillis() - llmStartTs,
                        deps.observer.formatResponse(
                                llmResponse.getStringParam(AI_P_RESPONSE, ""),
                                llmResponse.parseBoolean("hasToolCalls", false)
                                        ? (List<TLToolCall>) llmResponse.getListParam(AI_P_TOOLCALLS, null) : null,
                                llmResponse.getStringParam(AI_P_REASONING, "")));
            } else {
                // 框架代发委托不是 LLM 返回：记独立环节（避免 trace 里被当成「LLM返回」且 tokens=0/0）
                deps.observer.traceStage(seed.sessionId, seed.rootSessionId, seed.roundId, seed.userId,
                        "autoDelegate",
                        "框架直接委托 → " + autoTool + "（用户原话直传，跳过输入侧 LLM）",
                        0,
                        deps.observer.formatResponse("",
                                (List<TLToolCall>) llmResponse.getListParam(AI_P_TOOLCALLS, null), ""));
            }

            // 推理文本要挂到 assistant 消息上回传（DeepSeek thinking 模式要求），
            // 与"是否展示给用户"无关——off 模式也要保留，只是不打印/不注入独立 reasoning 条目。
            int historySizeBeforeReasoning = history.size();
            String assistantReasoning = extractReasoning(llmResponse);
            boolean reasoningEntryAdded = history.size() > historySizeBeforeReasoning;
            boolean hasToolCalls = llmResponse.parseBoolean("hasToolCalls", false);
            @SuppressWarnings("unchecked")
            List<TLToolCall> toolCalls =
                    (List<TLToolCall>) llmResponse.getListParam(AI_P_TOOLCALLS, null);

            // token 预算已用尽但模型仍要调用工具：默认截断收尾；例外放行两类「收尾调用」——
            // ① submit_result（内置结果提交，不执行工具，让模型把已写好的结果交回）；
            // ② 一次最终报告写入（file_operation write/edit），避免耗尽即死、连草稿都来不及落盘。
            if (budgetExhausted && hasToolCalls && toolCalls != null && !toolCalls.isEmpty()) {
                if (isSubmitResultOnly(toolCalls)) {
                    // 放行到下方 submit_result 处理块（会以 Completed/Failed 收尾，不执行工具）
                } else if (!budgetWriteGraceUsed && allReportWriteCalls(toolCalls)) {
                    budgetWriteGraceUsed = true;
                    putLog("[turn:" + seed.roundId + "] token budget exhausted -> allow one final report write",
                            LogLevel.INFO);
                } else {
                    putLog("[turn:" + seed.roundId + "] token budget exhausted -> stop before tool execution",
                            LogLevel.WARN);
                    return finish(new TurnOutcome.Truncated(
                            "（已达单轮 token 预算 " + seed.maxTurnTokens + "，超过后仍尝试调用工具，已停止）",
                            iteration, tokens()));
                }
            }

            if (!hasToolCalls || toolCalls == null || toolCalls.isEmpty()) {
                String turnFinish = llmResponse.getStringParam(AI_P_FINISH_REASON, "");
                String rawResponse = llmResponse.getStringParam(AI_P_RESPONSE, "");
                // 轮内插话：用户最新指令优先于即将输出的终答 → 本轮继续，不在这里收尾。
                if (drainSteeringIntoHistory() > 0) {
                    if (isStreaming() && seed.sink != null) {
                        String seal = rawResponse.isEmpty() ? seed.sink.collectedText() : rawResponse;
                        if (seal != null && !seal.isEmpty())
                            seed.sink.onNarration(seal, true, iteration);
                    }
                    deps.committer.checkpoint(record());
                    continue;
                }
                // 异步工具仍在后台执行：模型此刻的"终答"只是暂时没有其他可做——不落终答，
                // 把文字当过程旁白，等待事件（进展/终态事件到达后注入历史并继续下一轮 LLM；
                // 取消/等待超时则收口）。
                if (!pendingAsync.isEmpty()) {
                    if (drainAsyncEventsIntoHistory() > 0) {
                        deps.committer.checkpoint(record());
                        continue;
                    }
                    String interim = rawResponse == null ? "" : rawResponse.trim();
                    if (!interim.isEmpty()) {
                        if (seed.sink != null && !seed.sink.isNull())
                            seed.sink.onNarration(interim, isStreaming(), iteration);
                        else
                            emitAgentReport(TLAgentReport.KIND_NARRATION, interim, false);
                    }
                    TurnOutcome waited = waitForAsyncCompletion();
                    if (waited != null) return finish(waited);
                    deps.committer.checkpoint(record());
                    continue;
                }
                finalAnswerStreamed = isStreaming();
                if (rawResponse.isEmpty() && seed.streaming() && seed.sink != null) {
                    // Provider 的 done 契约未强制携带完整正文：缺失时回退到 UI 已收到的 chunk，
                    // 否则历史落「（无输出）」且 streamReplace 会把 UI 正文整体覆盖成占位符。
                    String collected = seed.sink.collectedText();
                    if (collected != null && !collected.isEmpty()) {
                        rawResponse = collected;
                        putLog("Stream done missing response; fallback to sink buffer ("
                                + collected.length() + " chars)", LogLevel.WARN);
                    }
                }
                // 截断续写拼接（finish_reason=length/incomplete）：开启 autoContinueOnLength 时，把本段
                // 原样入史 + hidden user 续写指令并继续循环，最后拼接全文；续写用尽/未开启保持原行为
                // （withTruncationNotice 加提示 + outputTruncated 标记，动态节点按失败处理）。
                boolean lengthCut = isLengthCut(turnFinish);
                if (lengthCut && seed.autoContinueOnLength
                        && lengthContinueCount < seed.continueOnLengthMax) {
                    lengthContinueCount++;
                    if (rawResponse != null && !rawResponse.isEmpty()) lengthSegments.add(rawResponse);
                    TLConversationHistory partial = new TLConversationHistory(
                            TLConversationHistory.Role.assistant,
                            rawResponse == null ? "" : rawResponse);
                    if (assistantReasoning != null && !assistantReasoning.isEmpty())
                        partial.setReasoningContent(assistantReasoning);
                    copyThinkingBlocks(llmResponse, partial);
                    history.add(partial);
                    history.add(new TLConversationHistory(TLConversationHistory.Role.user,
                            "继续，从上次截断处接着写，不要重复已写内容。"));
                    historyDirty = true;
                    putLog("[turn:" + seed.roundId + "] length truncation → auto continue ("
                            + lengthContinueCount + "/" + seed.continueOnLengthMax + ")", LogLevel.INFO);
                    continue;
                }
                String finalResponse;
                if (lengthSegments.isEmpty()) {
                    finalResponse = deps.observer.withTruncationNotice(rawResponse, turnFinish);
                    outputTruncated = lengthCut;
                } else {
                    if (rawResponse != null && !rawResponse.isEmpty()) lengthSegments.add(rawResponse);
                    String joined = joinLengthSegments(lengthSegments);
                    if (lengthCut) {
                        finalResponse = deps.observer.withTruncationNotice(joined, turnFinish);
                        outputTruncated = true;
                    } else {
                        finalResponse = joined;
                        outputTruncated = false;
                    }
                }
                lastFinishReason = turnFinish == null ? "" : turnFinish;
                if (finalResponse.isEmpty())
                    finalResponse = deps.observer.emptyHistoryPlaceholder(turnFinish);
                // 清单门禁：本轮写过 todo 且仍有 pending/in_progress → 不接收尾，提醒继续。
                // 只在正文未流式发出时拦截（迭代轮默认非流式；首轮流式终答没有清单可谈）。
                // 澄清问句例外：模型需要用户拍板（如"用哪版"）时是合法收尾，硬续跑只会
                // 反复问同一句并追加"清单未完成"（2026-11-14 肺癌转 Word 轮）。
                String todoReminder = unfinishedTodoReminder();
                boolean clarification = looksLikeClarification(finalResponse);
                if (todoReminder != null && !finalAnswerStreamed && !clarification
                        && todoGateRetries < seed.todoGateMaxRetries) {
                    todoGateRetries++;
                    // 只进本轮发送视图：落 history 会跨轮累积，旧"清单未完成"会把后续提问带偏
                    transientSystems.clear();
                    transientSystems.add(new TLConversationHistory(
                            TLConversationHistory.Role.system, todoReminder));
                    putLog("[turn:" + seed.roundId + "] todo gate 触发：清单未完成，继续执行 ("
                            + todoGateRetries + "/" + seed.todoGateMaxRetries + ")", LogLevel.INFO);
                    continue;
                }
                // 文件交付门禁：用户明确要文件、但本轮还没调用过文件工具 → 草稿入史后续跑。
                // 典型：directOutput 工具刚结束一轮后模型直接写"已生成"却没有文件工具调用。
                // 清单未完成时由 todo 门禁优先（清单里通常已含文件项），避免两套门禁叠加续跑。
                String fileReminder = fileDeliverableReminder();
                boolean fileGateApplies = fileReminder != null && todoReminder == null
                        && !finalAnswerStreamed && !clarification;
                if (fileGateApplies && fileDeliverableGateRetries < FILE_DELIVERABLE_GATE_MAX_RETRIES) {
                    fileDeliverableGateRetries++;
                    // 草稿必须进 history：续跑后模型要在它的基础上生成文件，不能丢内容
                    history.add(new TLConversationHistory(
                            TLConversationHistory.Role.assistant, finalResponse));
                    historyDirty = true;   // 顶部安全点补写（没有 checkpoint 跟进就从这里 continue）
                    transientSystems.clear();
                    transientSystems.add(new TLConversationHistory(
                            TLConversationHistory.Role.system, fileReminder));
                    putLog("[turn:" + seed.roundId + "] file gate 触发：要求文件但未调用文件工具，继续执行 ("
                            + fileDeliverableGateRetries + "/" + FILE_DELIVERABLE_GATE_MAX_RETRIES + ")", LogLevel.INFO);
                    continue;
                }
                // submit_result 门禁（required 模式）：业务 Agent 必须调用 submit_result 提交结果，
                // 不能拿普通 assistant 文本充数。先提醒续跑；重试用尽 → Failed（submit_result_missing）。
                if (deps.submitResult != null && deps.submitResult.enabled && deps.submitResult.required
                        && submitPayload == null) {
                    if (submitMissingRetries < deps.submitResult.maxRetries) {
                        submitMissingRetries++;
                        history.add(new TLConversationHistory(
                                TLConversationHistory.Role.assistant, finalResponse));
                        historyDirty = true;
                        transientSystems.clear();
                        transientSystems.add(new TLConversationHistory(
                                TLConversationHistory.Role.system,
                                "【结果未提交】你必须调用 submit_result 工具提交最终结果（summary 必填，"
                                        + "可带 content / data）；不要直接用普通回复文本收尾。"));
                        putLog("[turn:" + seed.roundId + "] submit_result gate 触发：未调用 submit_result，继续 ("
                                + submitMissingRetries + "/" + deps.submitResult.maxRetries + ")",
                                LogLevel.INFO);
                        continue;
                    }
                    String fail = "未调用 submit_result 提交最终结果（已提醒 " + submitMissingRetries + " 次）";
                    putLog("[turn:" + seed.roundId + "] submit_result gate 重试用尽，判定失败", LogLevel.WARN);
                    return finish(new TurnOutcome.Failed(fail, ERRORCODE_SUBMIT_RESULT_MISSING));
                }
                if (todoReminder != null && !finalAnswerStreamed && !clarification) {
                    // 重试用尽：不伪装完成，终答明确标注仍有未完成项
                    finalResponse = finalResponse + "\n\n（注意：任务清单仍有未完成项，详见任务清单。）";
                    putLog("[turn:" + seed.roundId + "] todo gate 重试用尽，收尾但标注未完成", LogLevel.WARN);
                }
                if (fileGateApplies) {
                    // 重试用尽：不把纯文本伪装成已交付文件
                    finalResponse = finalResponse + "\n\n（注意：用户要求输出文件，但本轮未生成文件。）";
                    putLog("[turn:" + seed.roundId + "] file gate 重试用尽，收尾但标注未生成文件", LogLevel.WARN);
                }
                // 流式/非流式统一存带截断提示的 finalResponse：否则非流式的下一轮 LLM
                // 不知道自己上一答被截断，与流式上下文语义分叉（返回给调用方的已是 finalResponse）。
                String stored = finalResponse;
                TLConversationHistory finalMsg = new TLConversationHistory(
                        TLConversationHistory.Role.assistant,
                        stored.isEmpty() ? deps.observer.emptyHistoryPlaceholder(turnFinish) : stored);
                if (assistantReasoning != null && !assistantReasoning.isEmpty())
                    finalMsg.setReasoningContent(assistantReasoning);
                copyThinkingBlocks(llmResponse, finalMsg);
                history.add(finalMsg);
                finalAssistantIdx = history.size() - 1;
                return finish(new TurnOutcome.Completed(finalResponse, iteration, tokens(),
                        reasoningOut(), finalAssistantIdx));
            }

            putLog("[turn:" + seed.roundId + "] Tool calls: " + toolCalls.size()
                    + " (iter " + iteration + ")", LogLevel.DEBUG);
            // 续写后模型改走工具调用：之前的截断文本已在 history 中，不再参与最终拼接
            if (!lengthSegments.isEmpty()) {
                lengthSegments.clear();
                lengthContinueCount = 0;
            }
            TLConversationHistory aMsg = new TLConversationHistory(
                    TLConversationHistory.Role.assistant, new ArrayList<>(toolCalls));
            if (llmResponse.containsParam(AI_P_RESPONSE))
                aMsg.setContent(llmResponse.getStringParam(AI_P_RESPONSE, null));
            if (assistantReasoning != null && !assistantReasoning.isEmpty())
                aMsg.setReasoningContent(assistantReasoning);
            copyThinkingBlocks(llmResponse, aMsg);
            if (autoDelegateTurn) {
                Map<String, Object> autoMeta = new HashMap<>();
                autoMeta.put("autoDelegate", true);
                aMsg.setMetadata(autoMeta);
            }
            history.add(aMsg);
            int aMsgIdx = history.size() - 1;

            // ===== 内置结果处理函数 submit_result（Agent 内部拦截，不交给工具执行器）=====
            if (deps.submitResult != null && deps.submitResult.enabled) {
                TLToolCall submitCall = findSubmitResultCall(toolCalls);
                if (submitCall != null) {
                    TurnOutcome submitOutcome = handleSubmitResultCall(toolCalls, aMsg);
                    if (submitOutcome != null) return finish(submitOutcome);
                    // 2026-12-31 审计1231-3 N3：非法回喂/插话续跑往 history 追加了消息——
                    // 置 historyDirty 让顶部安全点补写 checkpoint（否则本轮随后 Failed 时
                    // 断点里缺这段反馈，恢复后模型看不到）
                    historyDirty = true;
                    continue;
                }
            }

            // 过程旁白要在工具执行前发出：首轮流式的正文已流进 UI 气泡，旁白事件让前端
            // 把它"封印"为过程气泡，终答另起气泡，不再混在一条里。
            emitNarration(llmResponse, toolCalls);

            TLMsg resolveMsg = createMsg().setAction(AGENT_RESOLVETOOLCALLS)
                    .setParam(AI_P_TOOLCALLS, toolCalls)
                    .setParam("userId", seed.userId)
                    .setParam(AI_P_SESSIONID, seed.sessionId)
                    .setParam("rootSessionId", seed.rootSessionId)
                    .setParam(AI_P_ROUNDID, seed.roundId)
                    .setParam("agentName", seed.agentName);
            resolveMsg.setSource(seed.agentName);
            TLMsg frResolveMsg = putMsg(deps.toolManager, resolveMsg);
            if (frResolveMsg == null)
                putLog("Resolve toolCalls returned null, no tool executed", LogLevel.WARN);
            @SuppressWarnings("unchecked")
            List<TLToolExecutor.ToolTask> tasks = frResolveMsg != null
                    ? (List<TLToolExecutor.ToolTask>) frResolveMsg.getListParam("tasks", new ArrayList<>())
                    : new ArrayList<>();
            if (tasks.isEmpty()) {
                removeAssistantForFailure(history, aMsgIdx, reasoningEntryAdded);
                String fail = "（工具解析失败：本轮未执行任何工具）";
                history.add(new TLConversationHistory(TLConversationHistory.Role.assistant, fail));
                finalAssistantIdx = history.size() - 1;
                return finish(new TurnOutcome.Completed(fail, iteration, tokens(),
                        reasoningOut(), finalAssistantIdx));
            }
            // 清单门（mid-loop，before-batch）：清单未完成且连续多步提醒不理 → 整步拒绝本批工具调用
            // （不执行、无审批/幂等/副作用；整步拒防半执行）
            String staleRefusal = todoStaleRejectBeforeBatch(tasks);
            if (staleRefusal != null) {
                List<TLToolExecutor.ToolResult> refusals = new ArrayList<>();
                for (TLToolExecutor.ToolTask t : tasks) {
                    TLToolExecutor.ToolResult rr = new TLToolExecutor.ToolResult(
                            t == null ? "unknown" : t.toolCallId, staleRefusal);
                    rr.finalStatus = "skipped";
                    refusals.add(rr);
                }
                deps.appender.appendAll(history, tasks, refusals, seed.sessionId, seed.userId, null);
                historyDirty = true;
                putLog("[turn:" + seed.roundId + "] todo stale gate refuse ("
                        + todoStaleRefused + "/" + seed.todoStaleMaxRefusals + ")", LogLevel.INFO);
                deps.committer.checkpoint(record());
                continue;
            }
            // 文件交付门禁：记录本轮是否已调用文件类工具（跨迭代累计）
            for (TLToolExecutor.ToolTask t : tasks) {
                if (t != null && isFileDeliverableTool(t.functionName)) {
                    fileToolCalled = true;
                    break;
                }
            }

            TLMsg execResult = executeTasks(tasks);
            if (execResult != null) {
                toolErrorCount += countToolErrors(execResult);
                toolCallCount += countToolCalls(execResult);
            }
            if (execResult == null) {
                putLog("toolExecutor returned null, no tool executed", LogLevel.ERROR);
                removeAssistantForFailure(history, aMsgIdx, reasoningEntryAdded);
                String fail = "（工具执行器无响应，本轮未完成）";
                history.add(new TLConversationHistory(TLConversationHistory.Role.assistant, fail));
                finalAssistantIdx = history.size() - 1;
                return finish(new TurnOutcome.Completed(fail, iteration, tokens(),
                        reasoningOut(), finalAssistantIdx));
            }
            // 异步工具契约：带 asyncHandle 的结果=后台仍在执行——立即登记（先于控制态分支/
            // 终态判定，保证任何收尾路径都能发出取消消息，不留孤儿后台任务）
            registerAsyncHandles(tasks, resultsOf(execResult));

            // 畸形工具调用预算：模型输出格式劣化（参数 JSON 被截断/混入 DSML 残片等）时反复回喂错误
            // 只会白耗步数——按「连续」计数达上限直接 NoProgress 收尾；中间有正常批次即清零
            //（改累计会误杀长任务里偶发分散的畸形调用）。
            int invalidArgsNow = 0;
            for (TLToolExecutor.ToolTask t : tasks) {
                if (t != null && t.invalidArgs) invalidArgsNow++;
            }
            if (invalidArgsNow > 0) {
                invalidArgsCount += invalidArgsNow;
                if (seed.invalidArgsMax > 0 && invalidArgsCount >= seed.invalidArgsMax) {
                    // M-C1：与 schemaStop 同口径——同批有 pending/rejected/clarified 控制态时先走
                    // 下方控制态门禁收口（pending 必须 checkpointPending 落审批断点，否则审批记录孤儿化）；
                    // invalidArgs 预算已计数，留待后续继续生效
                    boolean hasControlState = execResult.parseBoolean("pendingApproval", false)
                            || execResult.parseBoolean("rejected", false)
                            || execResult.parseBoolean("clarified", false);
                    if (!hasControlState) {
                        appendToolResults(tasks, resultsOf(execResult));
                        String stopMsg = "（工具调用参数非法连续 " + invalidArgsCount
                                + " 次（JSON 不完整/格式损坏），已提前停止本轮；请重试或换一种工具调用方式）";
                        putLog("[turn:" + seed.roundId + "] invalid tool args stop at "
                                + invalidArgsCount + "/" + seed.invalidArgsMax, LogLevel.WARN);
                        return finish(new TurnOutcome.NoProgress(stopMsg, iteration, tokens()));
                    }
                }
            } else if (invalidArgsCount > 0) {
                invalidArgsCount = 0;
            }

            // 参数失败预算：同一工具连续 schema 不合法（模型换非法参数也能绕开收敛签名时兜底）
            TurnOutcome schemaStop = checkSchemaFailures(execResult, tasks);
            if (schemaStop != null) {
                // 2026-12-31 审计1231-3 N4：混批里同时有 pending/rejected/clarified 时先走下方
                // 控制态门禁收口——pending 必须 checkpointPending 落审批断点（否则审批记录被
                // 孤儿化）；schema 预算已计数，留待下轮继续生效
                boolean hasControlState = execResult.parseBoolean("pendingApproval", false)
                        || execResult.parseBoolean("rejected", false)
                        || execResult.parseBoolean("clarified", false);
                if (!hasControlState) {
                    appendToolResults(tasks, resultsOf(execResult));
                    return finish(schemaStop);
                }
            }

            // 收敛门禁：同一批 tool+args+result 连续重复，说明模型在原地打转。
            // 到阈值先注入提醒；到上限直接 no_progress 收尾。maxRepeats=0 只提醒不硬停。
            if (convergenceGateEnabled && tasks != null && !tasks.isEmpty()) {
                String batchSig = toolBatchSignature(tasks, execResult);
                if (batchSig.equals(lastBatchSignature)) {
                    convergenceRepeats++;
                } else {
                    lastBatchSignature = batchSig;
                    convergenceRepeats = 1;
                    convergenceReminded = false;
                    // 行为已变化：撤掉上一条"无进展"提醒，避免旧提示继续误导模型
                    transientSystems.removeIf(h -> h != null && h.getContent() != null
                            && h.getContent().startsWith("【工具循环无进展】"));
                }
                if (convergenceRepeats >= convergenceRepeatThreshold && !convergenceReminded) {
                    convergenceReminded = true;
                    transientSystems.add(new TLConversationHistory(
                            TLConversationHistory.Role.system,
                            "【工具循环无进展】连续 " + convergenceRepeats
                                    + " 次用相同参数调用相同工具且结果无变化。"
                                    + "请停止重复：换参数/换工具，或基于已有信息作答。"));
                    putLog("[turn:" + seed.roundId + "] convergence reminder at "
                            + convergenceRepeats, LogLevel.INFO);
                }
                if (convergenceMaxRepeats > 0 && convergenceRepeats >= convergenceMaxRepeats) {
                    String msg = "（检测到工具循环无进展：连续 " + convergenceRepeats
                            + " 次相同参数调用相同工具且结果无变化，已停止。"
                            + "请换一种方法或补充信息后重试。）";
                    putLog("[turn:" + seed.roundId + "] convergence stop at "
                            + convergenceRepeats, LogLevel.WARN);
                    appendToolResults(tasks, resultsOf(execResult));
                    return finish(new TurnOutcome.NoProgress(msg, iteration, tokens()));
                }
            }

            boolean execAborted = execResult.parseBoolean("aborted", false);
            boolean execRejected = execResult.parseBoolean("rejected", false);
            boolean execPending = execResult.parseBoolean("pendingApproval", false);
            boolean execClarified = execResult.parseBoolean("clarified", false);
            boolean execTimeout = execResult.parseBoolean("hasTimeout", false);
            boolean execFinal = execResult.parseBoolean(AI_P_FINALANSWER, false);
            String execAbortReason = execResult.getStringParam("abortReason", null);
            // 批次级超时（executionTimeoutMs）在执行器里表现为 aborted + abortReason=executionTimeout(Ns)，
            // 语义是超时而非用户中断：路由到下方超时分支（保留已执行结果 + 超时占位 + Timeout 终态），
            // 否则整轮被记成「⏹ 已中断」并通知 chatAborted，部分成功的结果也随 assistant(tool_calls)
            // 一起被 sanitizeToolPairs 净化。与审批/拒绝/澄清同批出现时维持旧的 Aborted 归口。
            boolean batchTimeout = execAborted && !execRejected && !execPending && !execClarified
                    && execAbortReason != null && execAbortReason.startsWith("executionTimeout");
            if (batchTimeout) execTimeout = true;

            if ((execAborted && !batchTimeout) || isCancelled()) {
                boolean byUser = isCancelled();
                String reason = byUser ? "user"
                        : (execAbortReason != null && !execAbortReason.isEmpty()
                                ? execAbortReason : "toolExecutorAborted");
                return finish(new TurnOutcome.Aborted(reason, byUser, tokens(), iteration));
            }
            // 超时但已有工具任务时保留 assistant(tool_calls)：部分工具可能已成功，
            // 删掉会让模型下一轮重做并产生重复副作用；结果配平后落史（见下方 timeout 分支）
            if (execRejected || execPending || execClarified
                    || (execTimeout && (tasks == null || tasks.isEmpty()))) {
                // 混合批次：审批待批/被拒/澄清时同批其他工具往往已执行并产生副作用（执行器
                // 逐任务独立过审批门，不因一个 pending 停下）。删除整条 assistant(tool_calls)
                // 会把这些结果一起丢掉，恢复/下一轮模型看不到已做的调用，可能重新执行（重复
                // 副作用）。先把已执行工具的**结果配平成独立的 assistant(tool_calls 子集)+tool
                // 对**保留，再走原控制分支。
                List<TLToolExecutor.ToolResult> executed = resultsOf(execResult);
                removeAssistantForFailure(history, aMsgIdx, reasoningEntryAdded);
                keepExecutedSubset(aMsg, toolCalls, tasks, executed);
            }
            if (execRejected) {
                String rejectedReason = execResult.getStringParam("rejectReason", "");
                history.add(new TLConversationHistory(TLConversationHistory.Role.user,
                        "（操作已被用户拒绝：" + rejectedReason + "。不要重试此操作。）"));
                String finalResponse = execResult.getStringParam("finalResponse", "");
                if (finalResponse.isEmpty()) {
                    finalResponse = "（操作已被用户拒绝"
                            + (rejectedReason.isEmpty() ? "" : "：" + rejectedReason) + "）";
                }
                history.add(new TLConversationHistory(TLConversationHistory.Role.assistant,
                        finalResponse));
                finalAssistantIdx = history.size() - 1;
                return finish(new TurnOutcome.Rejected(rejectedReason, finalResponse, iteration,
                        tokens(), finalAssistantIdx));
            }
            if (execPending) {
                String approvalId = execResult.getStringParam(AI_P_APPROVAL_ID, "");
                TLToolCall pendingTc = pickPendingToolCall(toolCalls, execResult);
                if (pendingTc == null) {
                    // 无法定位具体工具：仍落待批断点（供 UI 丢弃/审批），但恢复时不能执行
                    putLog("Pending approval without locatable toolCall: approvalId=" + approvalId,
                            LogLevel.ERROR);
                }
                // N-02：待批暂停会取消在飞异步计划（finish）——先写入历史说明，随断点持久化，
                // 恢复后的模型才知道计划已取消、可用 resume=true 续跑（否则以为还在后台跑）
                annotateAsyncCancelled("等待人工审批");
                deps.committer.checkpointPending(record(),
                        new PendingInfo(approvalId, pendingTc));
                String finalResponse = execResult.getStringParam("finalResponse", "");
                return finish(new TurnOutcome.PendingApproval(approvalId,
                        execResult.getStringParam("pendingToolCallId", ""),
                        finalResponse, iteration, tokens()));
            }
            if (execClarified) {
                String finalResponse = execResult.getStringParam("finalResponse", "");
                if (finalResponse.isEmpty()) finalResponse = "（需要澄清，请回答上述问题）";
                // N-02：澄清收口同样会取消在飞异步计划——在终答前写入取消说明
                annotateAsyncCancelled("需要用户澄清");
                history.add(new TLConversationHistory(TLConversationHistory.Role.assistant,
                        finalResponse));
                finalAssistantIdx = history.size() - 1;
                return finish(new TurnOutcome.Clarified(
                        execResult.getStringParam("clarificationQuestion", ""),
                        finalResponse, iteration, tokens(), finalAssistantIdx));
            }
            if (execTimeout) {
                String finalResponse = execResult.getStringParam("finalResponse", "");
                if (finalResponse.isEmpty() && batchTimeout && execAbortReason != null)
                    finalResponse = "整批工具超过执行上限（" + execAbortReason + "）";
                if (tasks != null && !tasks.isEmpty()) {
                    // 部分结果可能已成功（文件已写/请求已发）：配平到每个 toolCallId 后落史，
                    // 缺失的用超时占位，否则下一轮模型不知道调用发生过、会重做。
                    List<TLToolExecutor.ToolResult> partial = resultsOf(execResult);
                    List<TLToolExecutor.ToolResult> complete = new ArrayList<>();
                    for (TLToolExecutor.ToolTask task : tasks) {
                        TLToolExecutor.ToolResult found = null;
                        if (partial != null) {
                            for (TLToolExecutor.ToolResult r : partial) {
                                if (r != null && task.toolCallId != null
                                        && task.toolCallId.equals(r.toolCallId)) {
                                    found = r;
                                    break;
                                }
                            }
                        }
                        if (found == null) {
                            found = new TLToolExecutor.ToolResult(task.toolCallId,
                                    "[工具执行超时] " + task.functionName + " 未返回结果");
                            found.finalStatus = "timeout";
                        }
                        complete.add(found);
                    }
                    appendToolResults(tasks, complete);
                    history.add(new TLConversationHistory(TLConversationHistory.Role.user,
                            "（工具执行超时：" + finalResponse + "。以上是已返回/超时占位结果，"
                                    + "请基于已有信息继续，不要重复执行已完成的部分。）"));
                    history.add(new TLConversationHistory(TLConversationHistory.Role.assistant,
                            "（工具执行超时，本轮未完成。）"));
                    finalAssistantIdx = history.size() - 1;
                } else {
                    history.add(new TLConversationHistory(TLConversationHistory.Role.user,
                            "（工具执行超时：" + finalResponse + "，请根据已有信息继续或重试。）"));
                }
                return finish(new TurnOutcome.Timeout(finalResponse, iteration, tokens()));
            }
            if (execFinal && toolCalls.size() == 1) {
                @SuppressWarnings("unchecked")
                List<TLToolExecutor.ToolResult> execResultsF =
                        (List<TLToolExecutor.ToolResult>) execResult.getListParam("results", null);
                String finalResponse = execResult.getStringParam("finalResponse", "");
                // 轮内插话：直出也不能吞掉用户刚发的新要求 → 回注工具结果后继续。
                if (drainSteeringIntoHistory() > 0) {
                    appendToolResults(tasks, execResultsF);
                    deps.committer.checkpoint(record());
                    continue;
                }
                // 清单门禁：directOutput 工具/子工作流（如 poemWorkflow）不能在清单未完成时
                // 把整轮短路成直出——否则 master 计划里的后续步骤（如生成 docx）永远不会执行。
                // 2026-11-22 webchat_tianlong_1795259265324：写诗直出后停在第 1 项，Word 未生成。
                String todoReminder = unfinishedTodoReminder();
                boolean clarification = looksLikeClarification(finalResponse);
                if (todoReminder != null && !clarification
                        && todoGateRetries < seed.todoGateMaxRetries) {
                    todoGateRetries++;
                    transientSystems.clear();
                    transientSystems.add(new TLConversationHistory(
                            TLConversationHistory.Role.system, todoReminder));
                    appendToolResults(tasks, execResultsF);
                    deps.committer.checkpoint(record());
                    putLog("[turn:" + seed.roundId + "] todo gate 拦截直出：清单未完成，继续执行 ("
                            + todoGateRetries + "/" + seed.todoGateMaxRetries + ")", LogLevel.INFO);
                    continue;
                }
                // 文件交付门禁：即使用户没建清单，直出也不能吞掉"输出到 Word/文件"的第二步。
                // directOutput 让本轮立即结束，模型没机会再调 fileAgent；这里回注直出结果并续跑。
                // 清单未完成时由 todo 门禁优先（清单里通常已含文件项），避免两套门禁叠加续跑。
                // 2026-11-28 webchat_tianlong_1795439788398：poemWorkflow 直出诗，Word 未生成。
                String fileReminder = fileDeliverableReminder();
                boolean fileGateApplies = fileReminder != null && todoReminder == null && !clarification;
                if (fileGateApplies && fileDeliverableGateRetries < FILE_DELIVERABLE_GATE_MAX_RETRIES) {
                    fileDeliverableGateRetries++;
                    transientSystems.clear();
                    transientSystems.add(new TLConversationHistory(
                            TLConversationHistory.Role.system, fileReminder));
                    appendToolResults(tasks, execResultsF);
                    deps.committer.checkpoint(record());
                    putLog("[turn:" + seed.roundId + "] file gate 拦截直出：要求文件但未调用文件工具，继续执行 ("
                            + fileDeliverableGateRetries + "/" + FILE_DELIVERABLE_GATE_MAX_RETRIES + ")", LogLevel.INFO);
                    continue;
                }
                if (todoReminder != null && !clarification) {
                    finalResponse = finalResponse
                            + "\n\n（注意：任务清单仍有未完成项，详见任务清单。）";
                    putLog("[turn:" + seed.roundId + "] todo gate 重试用尽，直出但标注未完成",
                            LogLevel.WARN);
                }
                if (fileGateApplies) {
                    // 重试用尽：不能把纯文本伪装成已交付文件
                    finalResponse = finalResponse
                            + "\n\n（注意：用户要求输出文件，但本轮未生成文件。）";
                    putLog("[turn:" + seed.roundId + "] file gate 重试用尽，直出但标注未生成文件",
                            LogLevel.WARN);
                }
                appendToolResults(tasks, execResultsF);
                history.add(new TLConversationHistory(TLConversationHistory.Role.assistant,
                        finalResponse.isEmpty() ? "（无输出）" : finalResponse));
                finalAssistantIdx = history.size() - 1;
                lastFinishReason = "";
                outputTruncated = false;
                return finish(new TurnOutcome.DirectAnswer(finalResponse, iteration, tokens(),
                        finalAssistantIdx));
            }

            @SuppressWarnings("unchecked")
            List<TLToolExecutor.ToolResult> execResults =
                    (List<TLToolExecutor.ToolResult>) execResult.getListParam("results", null);
            appendToolResults(tasks, execResults);
            // 图级 HITL：工作流暂停等待人工批准——本轮立即收口，不再让模型继续调工具。
            // 之前不作为终态时，模型会把"暂停"当未完成，在同一轮再次调用工作流，
            // 造成批准弹窗还没处理就出现第二个 run（2026-12-05 实测）。
            String workflowPausedAt = firstPausedNode(execResults);
            if (workflowPausedAt != null) {
                String note = "（工作流已暂停在节点 " + workflowPausedAt
                        + "，等待人工批准。请在「🧩 工作流」审批弹框中批准或放弃后再继续；"
                        + "本轮不再重复调用工作流。）";
                history.add(new TLConversationHistory(TLConversationHistory.Role.assistant, note));
                finalAssistantIdx = history.size() - 1;
                putLog("[turn:" + seed.roundId + "] workflow paused at " + workflowPausedAt
                        + ", stop tool loop", LogLevel.INFO);
                return finish(new TurnOutcome.Completed(note, iteration, tokens(),
                        reasoningOut(), finalAssistantIdx));
            }
            deps.committer.checkpoint(record());
        }

        return finish(new TurnOutcome.Truncated(
                "（已达最大迭代次数 " + maxIterations + "，可能未完成）", iteration, tokens()));
    }

    /** 工具批次里第一个"工作流暂停等待批准"的节点 id；无则 null（供本轮立即收口）。 */
    static String firstPausedNode(List<TLToolExecutor.ToolResult> results) {
        if (results == null) return null;
        for (TLToolExecutor.ToolResult r : results) {
            if (r != null && r.pausedNode != null && !r.pausedNode.isEmpty()) return r.pausedNode;
        }
        return null;
    }

    // ==================== 单步 ====================

    // ==================== 自动委托（跳过输入侧 LLM 路由轮） ====================

    private String autoDelegateToolName() {
        if (deps != null && deps.parentAgent instanceof TLAiAgent pa) {
            String t = pa.autoDelegateToolInternal();
            if (t != null && !t.isEmpty()) return t;
        }
        if (seed.msg != null) return seed.msg.getStringParam("_autoDelegateTool", "");
        return "";
    }

    private boolean hasFunctionDef(String name) {
        if (toolDefs == null || name == null) return false;
        for (TLFunctionDefinition d : toolDefs) {
            if (d != null && name.equals(d.getName())) return true;
        }
        return false;
    }

    /** 构造首轮"系统代发"的 agent 工具调用（用户原话作为 task；与模型自发 tool_calls 同构）。 */
    private TLMsg buildAutoDelegateResponse(String functionName) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("task", seed.userMessage == null ? "" : seed.userMessage);
        TLToolCall tc = new TLToolCall("auto_" + seed.roundId, functionName, args);
        List<TLToolCall> calls = new ArrayList<>();
        calls.add(tc);
        return createMsg().setParam(RESULT, true)
                .setParam("hasToolCalls", true)
                .setParam(AI_P_TOOLCALLS, calls);
    }

    /** 内置 submit_result 调用拦截：返回 null 表示本轮继续（参数非法/混批，已回喂错误）；返回终态表示收尾/失败。 */
    private TurnOutcome handleSubmitResultCall(List<TLToolCall> toolCalls, TLConversationHistory aMsg) {
        SubmitResultController ctl = deps.submitResult;
        if (toolCalls.size() > 1) {
            for (TLToolCall tc : toolCalls) {
                if (tc == null) continue;
                boolean isSubmit = SubmitResultController.FUNCTION_NAME.equals(tc.getFunctionName());
                appendSubmitToolMessage(tc, isSubmit
                        ? "submit_result 必须单独调用，不能与其他工具同批；本批未执行，请单独调用 submit_result 提交最终结果。"
                        : "未执行：同批包含 submit_result，提交结果必须单独调用。");
            }
            return bumpSubmitInvalid("submit_result 必须单独调用，不能与其他工具同批");
        }
        TLToolCall tc = toolCalls.get(0);
        if (tc.isArgumentsInvalid() || tc.getArguments() == null) {
            appendSubmitToolMessage(tc,
                    "submit_result 参数 JSON 不完整，请重新调用并提交完整参数（summary 必填）。");
            return bumpSubmitInvalid("submit_result 参数 JSON 不完整");
        }
        SubmitResultController.Validation v = ctl.validate(tc.getArguments());
        if (v == null || !v.ok) {
            String err = v == null ? "校验器无返回" : v.error;
            appendSubmitToolMessage(tc,
                    "submit_result 参数不合法：" + err + "。请修正后重新调用 submit_result。");
            return bumpSubmitInvalid("submit_result 参数不合法：" + err);
        }
        // 收尾前看有没有用户插话：有则本轮不结束，把插话带入下一轮，让模型确认后再提交
        if (drainSteeringIntoHistory() > 0) {
            appendSubmitToolMessage(tc,
                    "已收到用户插话，请结合新指令确认/修正结果后再调用 submit_result。");
            return null;
        }
        // 异步工具仍在执行：不能提前提交最终结果（后台结果尚未汇总）
        if (!pendingAsync.isEmpty()) {
            appendSubmitToolMessage(tc,
                    "还有异步任务在后台执行（handle=" + pendingAsync.keySet()
                            + "），暂不能提交最终结果；请等待【异步任务完成】/【异步任务失败】事件后再调用 submit_result 汇总提交。");
            return null;
        }
        submitPayload = v.payload;
        appendSubmitToolMessage(tc, "结果已接收并提交。");
        String response = TLAgentResult.strOrNull(v.payload.get("content"));
        if (response == null) response = TLAgentResult.str(v.payload.get("summary"));
        if (response.isEmpty()) response = "（无输出）";
        history.add(new TLConversationHistory(TLConversationHistory.Role.assistant, response));
        finalAssistantIdx = history.size() - 1;
        finalAnswerStreamed = false;
        putLog("[turn:" + seed.roundId + "] submit_result accepted", LogLevel.INFO);
        return new TurnOutcome.Completed(response, iteration, tokens(), reasoningOut(),
                finalAssistantIdx);
    }

    private TurnOutcome bumpSubmitInvalid(String reason) {
        submitInvalidRetries++;
        if (deps.submitResult.maxRetries > 0 && submitInvalidRetries > deps.submitResult.maxRetries) {
            putLog("[turn:" + seed.roundId + "] submit_result invalid retries exhausted: " + reason,
                    LogLevel.WARN);
            return new TurnOutcome.Failed("submit_result 提交失败（重试 "
                    + deps.submitResult.maxRetries + " 次）：" + reason,
                    ERRORCODE_SUBMIT_RESULT_INVALID);
        }
        return null;
    }

    private static TLToolCall findSubmitResultCall(List<TLToolCall> toolCalls) {
        if (toolCalls == null) return null;
        for (TLToolCall tc : toolCalls) {
            if (tc != null && SubmitResultController.FUNCTION_NAME.equals(tc.getFunctionName()))
                return tc;
        }
        return null;
    }

    private void appendSubmitToolMessage(TLToolCall tc, String content) {
        // 2026-12-31 审计1231-3 N5：tool 消息 name 用该 tool_call 自己的函数名——混批时
        // 非 submit 的调用此前也被写成 submit_result（provider 按 id 配对不受影响，但 trace/回放语义被污染）
        String fn = tc.getFunctionName() != null && !tc.getFunctionName().isEmpty()
                ? tc.getFunctionName() : SubmitResultController.FUNCTION_NAME;
        history.add(new TLConversationHistory(
                tc.getId() != null ? tc.getId() : "", fn, content));
    }

    private TLMsg buildLlmMsg(List<TLConversationHistory> sendList) {
        TLMsg llmMsg = createMsg().setAction(LLM_COMPLETION)
                .setParam(AI_P_MESSAGEHISTORY, sendList)
                .setParam(AI_P_MODEL, seed.model)
                .setParam(AI_P_TEMPERATURE, seed.temperature)
                .setParam(AI_P_MAXTOKENS, seed.maxTokens)
                .setParam(AI_P_SESSIONID, seed.sessionId)
                .setParam("userId", seed.userId)
                .setParam(AI_P_ROUNDID, seed.roundId);
        llmMsg.setSource(seed.agentName);
        if (!seed.intentCacheEnabled) llmMsg.setParam(AI_P_NOCACHE, true);
        if (toolDefs != null && !toolDefs.isEmpty()) {
            llmMsg.setParam(AI_P_FUNCTIONDEFS, new ArrayList<>(toolDefs));
        }
        if (seed.msg.containsParam(AI_P_RESPONSEFORMAT)) {
            llmMsg.setParam(AI_P_RESPONSEFORMAT, seed.msg.getParam(AI_P_RESPONSEFORMAT));
        }
        if (!"off".equals(seed.reasoningMode)) {
            llmMsg.setParam(AI_P_REASONING_MODE, seed.reasoningMode);
            llmMsg.setParam(AI_P_THINKING_BUDGET,
                    seed.msg.getIntParam(AI_P_THINKING_BUDGET, seed.thinkingBudget));
        }
        return llmMsg;
    }

    private TLMsg invokeLlm(TLMsg llmMsg) {
        if (!isStreaming()) return putMsg(deps.llmProvider, llmMsg);

        TLAiAgent owner = deps.parentAgent instanceof TLAiAgent ? (TLAiAgent) deps.parentAgent : null;
        if (owner == null) return putMsg(deps.llmProvider, llmMsg);
        StreamHandle handle = new StreamHandle(owner, seed.sessionId, seed.roundId, seed.sink);
        deps.streams.set(seed.sessionId, handle);
        llmMsg.setAction(LLM_COMPLETIONSTREAM)
                .setParam(RESULTFOR, seed.agentName)
                .setParam(RESULTACTION, "onStreamResult")
                .setParam(AI_P_ROUNDID, seed.roundId);
        llmMsg.setSource(seed.agentName);
        putMsg(deps.llmProvider, llmMsg);
        try {
            TLMsg done = handle.await();
            if (done != null && done.parseBoolean("timedOut", false)) {
                putMsg(deps.llmProvider, createMsg().setAction(LLM_CANCEL)
                        .setParam(AI_P_SESSIONID, seed.sessionId)
                        .setParam("userId", seed.userId));
            }
            return done;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_CANCELLED, true)
                    .setParam(AI_P_RESPONSE, TurnOutcome.ABORTED_TEXT);
        } finally {
            // H-58：请求结束即按"当前句柄仍是我"清理登记（CAS 语义，不误清后来的新句柄）——
            // 旧实现全模块零调用 clear，句柄滞留到会话级清理，hasStreamHandle 长期为 true
            deps.streams.clear(seed.sessionId, handle);
        }
    }

    private TLMsg executeTasks(List<TLToolExecutor.ToolTask> tasks) {
        String execId = seed.sessionId + "_" + System.nanoTime();
        TLMsg execMsg = createMsg().setAction(TODOOLEXECUTE)
                .setParam("tasks", tasks)
                .setSystemParam("executionId", execId)
                .setSystemParam(AI_P_SESSIONID, seed.sessionId)
                .setSystemParam("rootSessionId", seed.rootSessionId)
                .setSystemParam("userId", seed.userId)
                .setSystemParam(AI_P_ROUNDID, seed.roundId)
                .setSystemParam(AI_P_AGENTNAME, seed.agentName);
        // 过程汇报路由（TLAgentReport）：子 agent 调用（agent 工具/技能/工作流）据此把汇报回传给本 agent
        if (seed.selfReportEndpoint != null && !seed.selfReportEndpoint.isEmpty()) {
            execMsg.setSystemParam(TLAgentReport.P_REPORT_TO, seed.selfReportEndpoint);
            execMsg.setSystemParam(TLAgentReport.P_REPORT_PATH, seed.reportPath);
            execMsg.setSystemParam(TLAgentReport.P_REPORT_DEPTH, String.valueOf(seed.reportDepth));
        }
        // 副作用幂等作用域（workflow 节点/Agent 组派发时注入在入口消息上）：透传到工具执行消息
        Object idemScope = seed.msg != null ? seed.msg.getSystemParam(AI_P_IDEMPOTENCY_SCOPE, null) : null;
        if (idemScope != null && !String.valueOf(idemScope).trim().isEmpty()) {
            execMsg.setSystemParam(AI_P_IDEMPOTENCY_SCOPE, String.valueOf(idemScope));
            // 调用序号维度：迭代轮次（每轮一个工具批次）+ 批内下标 → 区分同 scope 内参数
            // 完全相同的多次合法调用；重跑时轮次从 1 重新递增，已成功调用仍能命中重放
            execMsg.setSystemParam(AI_P_IDEMPOTENCY_SEQ, String.valueOf(iteration));
        }
        // 递归动态编排上下文（节点 agent 内再调 dynamic_agent）：深度/父计划链接透传到工具执行消息
        if (seed.msg != null) {
            for (String k : new String[]{AI_P_DYNAMIC_DEPTH, AI_P_PARENT_PLAN_ID, AI_P_PARENT_TASK_ID}) {
                Object v = seed.msg.getSystemParam(k, null);
                if (v != null) execMsg.setSystemParam(k, v);
            }
        }
        execMsg.setSource(seed.agentName);
        return putMsg(deps.toolExecutor, execMsg);
    }

    private void appendToolResults(List<TLToolExecutor.ToolTask> tasks,
                                   List<TLToolExecutor.ToolResult> results) {
        // 模型更新过清单后，上一轮的"清单未完成"瞬态提醒立即失效，避免它继续误导本轮
        if (hasTodoTask(tasks)) transientSystems.clear();
        fileTracker.recordBatch(tasks, results, seed.userId);
        deps.appender.appendAll(history, tasks, results, seed.sessionId, seed.userId,
                seed.sink == null ? null
                        : (name, displayName, output) ->
                                seed.sink.onToolEvent(name, displayName, output));
        recordChildEnvelopes(tasks, results);
        todoStaleAfterBatch(tasks, results);   // 清单门（mid-loop）：计数/提醒
    }

    /**
     * 多子结果聚合：收集本批 agent 类工具的子信封进本轮 children；同批 ≥2 个时生成
     * 框架聚合摘要（status/summary/error/artifacts）作为瞬态 system 给父 LLM，避免模型
     * 自行拼凑多结果；各子完整信封仍在对应工具结果中。
     */
    private void recordChildEnvelopes(List<TLToolExecutor.ToolTask> tasks,
                                      List<TLToolExecutor.ToolResult> results) {
        if (results == null || results.isEmpty()) return;
        Map<String, TLToolExecutor.ToolTask> taskById = new HashMap<>();
        if (tasks != null) {
            for (TLToolExecutor.ToolTask t : tasks) {
                if (t != null && t.toolCallId != null) taskById.putIfAbsent(t.toolCallId, t);
            }
        }
        List<Map<String, Object>> batch = new ArrayList<>();
        for (int i = 0; i < results.size(); i++) {
            TLToolExecutor.ToolResult r = results.get(i);
            if (r == null || r.envelope == null) continue;
            TLToolExecutor.ToolTask task = r.toolCallId != null ? taskById.get(r.toolCallId) : null;
            if (task == null && tasks != null && i < tasks.size()) task = tasks.get(i);
            String tool = task == null ? "" : (task.functionName != null && !task.functionName.isEmpty()
                    ? task.functionName : (task.moduleName != null ? task.moduleName : ""));
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("callId", r.toolCallId == null ? "" : r.toolCallId);
            entry.put("tool", tool);
            entry.put("result", r.envelope);
            childEntries.add(entry);
            batch.add(entry);
        }
        if (batch.size() >= 2) {
            Map<String, Object> agg = TLAgentResult.aggregate(batch);
            Map<String, Object> view = new LinkedHashMap<>();
            view.put(TLAgentResult.F_STATUS, agg.get(TLAgentResult.F_STATUS));
            view.put(TLAgentResult.F_SUMMARY, agg.get(TLAgentResult.F_SUMMARY));
            if (agg.get(TLAgentResult.F_ERROR) != null)
                view.put(TLAgentResult.F_ERROR, agg.get(TLAgentResult.F_ERROR));
            if (agg.get(TLAgentResult.F_ARTIFACTS) != null)
                view.put(TLAgentResult.F_ARTIFACTS, agg.get(TLAgentResult.F_ARTIFACTS));
            transientSystems.removeIf(h -> h != null && h.getContent() != null
                    && h.getContent().startsWith("【子任务结果汇总（框架生成"));
            transientSystems.add(new TLConversationHistory(TLConversationHistory.Role.system,
                    "【子任务结果汇总（框架生成，共 " + batch.size() + " 个子结果）】\n"
                            + TLAgentResult.toJson(view)
                            + "\n（各子结果的完整信封在对应工具结果中，按信封字段处理。）"));
        }
    }

    /**
     * 混合批次收口：部分工具 pending/rejected/clarified、同批其他工具已执行时，把已执行
     * 工具的结果以独立的 assistant(tool_calls 子集) + tool 消息对保留进 history（原批次
     * assistant 已被移除）。保留原 assistant 的正文/推理/思考块，保证 DeepSeek thinking
     * 的 reasoning_content 回传约束不受影响。无法与 toolCalls 配对时宁可不写（不留孤儿
     * tool 消息——那会被 sanitizeToolPairs 整簇删除）。
     */
    private void keepExecutedSubset(TLConversationHistory original, List<TLToolCall> toolCalls,
                                    List<TLToolExecutor.ToolTask> tasks,
                                    List<TLToolExecutor.ToolResult> executed) {
        if (executed == null || executed.isEmpty() || toolCalls == null) return;
        Set<String> doneIds = new HashSet<>();
        for (TLToolExecutor.ToolResult r : executed)
            if (r != null && r.toolCallId != null) doneIds.add(r.toolCallId);
        List<TLToolCall> subset = new ArrayList<>();
        for (TLToolCall tc : toolCalls)
            if (tc != null && tc.getId() != null && doneIds.contains(tc.getId())) subset.add(tc);
        if (subset.isEmpty()) return;
        TLConversationHistory kept = new TLConversationHistory(
                TLConversationHistory.Role.assistant, subset);
        if (original.getContent() != null) kept.setContent(original.getContent());
        if (original.getReasoningContent() != null)
            kept.setReasoningContent(original.getReasoningContent());
        if (original.getMetadata() != null
                && original.getMetadata().containsKey(AI_P_THINKINGBLOCKS))
            kept.setMetadata(new HashMap<>(original.getMetadata()));
        history.add(kept);
        appendToolResults(tasks, executed);
    }

    /**
     * 失败分支撤掉本轮 assistant 消息时，连同 extractReasoning 刚插入的独立 reasoning
     * 条目一起移除（否则 history 遗留孤立 reasoning）。执行成功时 reasoning 已在
     * keepExecutedSubset 中随原 assistant 的 reasoningContent 保留，这里移除也不丢。
     */
    private static void removeAssistantForFailure(List<TLConversationHistory> history,
                                                  int aMsgIdx, boolean reasoningEntryAdded) {
        if (aMsgIdx < 0 || aMsgIdx >= history.size()) return;
        history.remove(aMsgIdx);
        if (reasoningEntryAdded && aMsgIdx - 1 >= 0 && aMsgIdx - 1 < history.size()
                && history.get(aMsgIdx - 1).getRole() == TLConversationHistory.Role.reasoning) {
            history.remove(aMsgIdx - 1);
        }
    }

    private static boolean hasTodoTask(List<TLToolExecutor.ToolTask> tasks) {
        if (tasks == null) return false;
        for (TLToolExecutor.ToolTask t : tasks) {
            if (t != null && t.functionName != null
                    && t.functionName.toLowerCase(java.util.Locale.ROOT).contains("todo"))
                return true;
        }
        return false;
    }

    // ==================== 清单门（mid-loop stale todo gate，借鉴龙小智 todo-gate） ====================

    /** 清单门 SKIP 工具：不计操作数、不参与拒绝（逗号分隔，functionName contains 匹配、大小写不敏感）。 */
    private boolean isTodoStaleSkip(String functionName) {
        if (functionName == null || functionName.isEmpty()) return false;
        String fn = functionName.toLowerCase(java.util.Locale.ROOT);
        String skip = seed.todoStaleSkipTools == null ? "" : seed.todoStaleSkipTools;
        for (String s : skip.split(",")) {
            String k = s.trim().toLowerCase(java.util.Locale.ROOT);
            if (!k.isEmpty() && fn.contains(k)) return true;
        }
        return false;
    }

    /** 本批非 SKIP 操作数（每个非 SKIP 工具调用计 1；todo 自身在 SKIP 里）。 */
    private int countTodoStaleOps(List<TLToolExecutor.ToolTask> tasks) {
        if (tasks == null) return 0;
        int n = 0;
        for (TLToolExecutor.ToolTask t : tasks) {
            if (t == null) continue;
            String fn = t.functionName != null && !t.functionName.isEmpty()
                    ? t.functionName : (t.moduleName == null ? "" : t.moduleName);
            if (isTodoStaleSkip(fn)) continue;
            n++;
        }
        return n;
    }

    /** 本批 todo 工具是否有成功结果（成功才视为清单已更新并重置计数）。 */
    private static boolean todoResultSuccess(List<TLToolExecutor.ToolTask> tasks,
                                             List<TLToolExecutor.ToolResult> results) {
        if (tasks == null || results == null || results.isEmpty()) return false;
        for (int i = 0; i < tasks.size(); i++) {
            TLToolExecutor.ToolTask t = tasks.get(i);
            if (t == null || t.functionName == null
                    || !t.functionName.toLowerCase(java.util.Locale.ROOT).contains("todo")) continue;
            TLToolExecutor.ToolResult r = null;
            if (t.toolCallId != null) {
                for (TLToolExecutor.ToolResult x : results)
                    if (x != null && t.toolCallId.equals(x.toolCallId)) { r = x; break; }
            }
            if (r == null && i < results.size()) r = results.get(i);
            if (r == null) continue;
            String fs = r.finalStatus == null ? "" : r.finalStatus;
            String st = r.state == null ? "" : r.state;
            if ("error".equals(fs) || "timeout".equals(fs) || "aborted".equals(fs)
                    || "skipped".equals(fs) || "rejected".equals(fs) || "pending".equals(fs)) continue;
            if ("error".equals(st) || "pending".equals(st) || "rejected".equals(st)
                    || "clarified".equals(st)) continue;
            return true;
        }
        return false;
    }

    /**
     * 清单门（before-batch）：清单有未完成项且连续多步提醒不理 → 返回拒绝文案（整批不执行）。
     * 返回 null=放行。每轮最多拒 todoStaleMaxRefusals 步后重置放行（不堵死长任务）。
     */
    private String todoStaleRejectBeforeBatch(List<TLToolExecutor.ToolTask> tasks) {
        if (!seed.todoStaleGateEnabled || seed.todoStaleEvery <= 0) return null;
        if (tasks == null || tasks.isEmpty()) return null;
        if (hasTodoTask(tasks)) return null;              // 本批含 todo：更新清单，放行
        if (countTodoStaleOps(tasks) <= 0) return null;   // 全是 SKIP 工具
        String unfinished = TLTodoReminder.latestUnfinishedItems(history, msgStartIdx);
        if (unfinished == null) return null;              // 无未完成清单
        if (todoStaleReminded < seed.todoStaleReminds) return null;
        if (todoStaleRemindStep == iteration) return null; // 与提醒同一步：模型还没看到提醒
        if (todoStaleRefused >= seed.todoStaleMaxRefusals) {
            // 每轮上限：重置放行（再做满 EVERY 次重新开始提醒）
            todoStaleFrom = todoStaleExecuted;
            todoStaleReminded = 0;
            todoStaleRefused = 0;
            todoStaleRemindStep = -1;
            todoStaleRefuseStep = -1;
            return null;
        }
        todoStaleRefused++;
        todoStaleRefuseStep = iteration;
        String head = unfinished.trim();
        int nl = head.indexOf('\n');
        if (nl > 0) head = head.substring(0, nl);
        if (head.length() > 80) head = head.substring(0, 80) + "…";
        return "[清单门] 这次调用没有执行：任务清单上还有未完成项（" + head + "），自上次更新清单以来已经做了 "
                + Math.max(0, todoStaleExecuted - todoStaleFrom)
                + " 次操作。请先调用 todo(operation=write) 对照实际进度更新清单"
                + "（做完的标 completed / 正在做的标 in_progress），然后再重新调用刚才的工具。";
    }

    /** 清单门（after-batch）：todo 成功 → 重置计数；否则按操作数决定是否注入瞬态提醒（每步一次）。 */
    private void todoStaleAfterBatch(List<TLToolExecutor.ToolTask> tasks,
                                     List<TLToolExecutor.ToolResult> results) {
        if (!seed.todoStaleGateEnabled || seed.todoStaleEvery <= 0) return;
        if (hasTodoTask(tasks)) {
            if (todoResultSuccess(tasks, results)) {
                todoStaleExecuted = 0;
                todoStaleFrom = 0;
                todoStaleReminded = 0;
                todoStaleRefused = 0;
                todoStaleRemindStep = -1;
                todoStaleRefuseStep = -1;
            }
            return;
        }
        int ops = countTodoStaleOps(tasks);
        if (ops <= 0) return;
        todoStaleExecuted += ops;
        String unfinished = TLTodoReminder.latestUnfinishedItems(history, msgStartIdx);
        if (unfinished == null) return;
        if (todoStaleExecuted - todoStaleFrom < seed.todoStaleEvery) return;
        if (todoStaleReminded >= seed.todoStaleReminds) return;
        if (todoStaleRemindStep == iteration) return;     // 每步只提醒一次
        todoStaleReminded++;
        todoStaleRemindStep = iteration;
        transientSystems.removeIf(h -> h != null && h.getContent() != null
                && h.getContent().startsWith("[清单提醒]"));
        transientSystems.add(new TLConversationHistory(TLConversationHistory.Role.system,
                "[清单提醒] 自上次更新清单以来已做 " + (todoStaleExecuted - todoStaleFrom)
                        + " 次操作。任务清单上还有未完成项：\n" + unfinished
                        + "下一步先调用 todo(operation=write) 对照实际进度更新清单"
                        + "（做完的标 completed，正在做的标 in_progress），再接着做；"
                        + "一直不更新的话，后面的操作会被拒绝。更新清单可以和接下来的操作放在同一步里一起调用（todo 写在前面）。"));
        putLog("[turn:" + seed.roundId + "] todo stale gate remind ("
                + todoStaleReminded + "/" + seed.todoStaleReminds
                + ", ops=" + (todoStaleExecuted - todoStaleFrom) + ")", LogLevel.INFO);
    }

    /** 输出长度截断（finish_reason=length/incomplete）判定。 */
    private static boolean isLengthCut(String finishReason) {
        return "length".equals(finishReason) || "incomplete".equals(finishReason);
    }

    /** 截断续写各段拼接（段间换行；空段跳过）。 */
    private static String joinLengthSegments(List<String> segs) {
        StringBuilder sb = new StringBuilder();
        for (String s : segs) {
            if (s == null || s.isEmpty()) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(s);
        }
        return sb.toString();
    }

    /**
     * 本轮（msgStartIdx 之后）最新 todo 工具结果里的未完成项；没有/全部完成返回 null。
     * 只认本轮，避免上一轮遗留清单干扰当前话题。
     */
    /**
     * 终答是否在向用户请求确认（而不是任务完成）。用于清单门禁豁免：
     * 模型需要用户拍板时是合法收尾，硬续跑只会重复问句并追加"清单未完成"。
     * 只认强信号，避免把"要不要删你说"这类完成后的顺带建议误判。
     */
    static boolean looksLikeClarification(String text) {
        if (text == null) return false;
        String t = text.trim();
        if (t.isEmpty()) return false;
        if (t.endsWith("？") || t.endsWith("?")) return true;
        String[] cues = {"请你回一句", "请你确认", "请确认", "等你确认", "需要你确认",
                "用哪版", "哪一版", "请回", "你说一句", "告诉我用哪"};
        for (String c : cues) if (t.contains(c)) return true;
        return false;
    }

    private String unfinishedTodoReminder() {
        if (!seed.todoGateEnabled || seed.todoGateMaxRetries <= 0) return null;
        String items = TLTodoReminder.latestUnfinishedItems(history, msgStartIdx);
        if (items == null) return null;
        return "【任务清单未完成】\n" + items
                + "请继续执行，不要现在收尾。若确实无法完成，请把对应项标为 failed 并在最终答复里说明原因。";
    }

    /**
     * 本轮用户是否明确要求把内容交付成文件（"输出/导出/保存/写到…" + word/docx/excel/pdf/文件等）。
     * 只认强信号：普通的"读取这个 word 文件"不算；明确的否定（不要文件）也不算。
     * 用于文件交付门禁——directOutput 工具收尾时检查是否漏了文件步骤。
     */
    static boolean looksLikeFileDeliverableRequest(String text) {
        if (text == null || text.isEmpty()) return false;
        String t = text.toLowerCase();
        if (t.contains("不要文件") || t.contains("不用文件") || t.contains("无需文件")
                || t.contains("不需要文件") || t.contains("不要输出到文件")
                || t.contains("别生成文件")) return false;
        return java.util.regex.Pattern.compile(
                "(输出|导出|保存|写入|写到|放到|存到|生成|做成|转成|整理成|汇总成|总结成|另存为|下载)"
                        + "[^。！？\\n]{0,15}(word|docx|excel|xlsx|ppt|pptx|pdf|txt|md|csv|文档|文件)"
                        + "|(save|export|write|output|generate|convert)[^.!?\\n]{0,30}"
                        + "(word|docx|excel|xlsx|ppt|pptx|pdf|txt|file|document)")
                .matcher(t).find();
    }

    /** 是否文件类工具（fileAgent / word / file_operation / codeAgent / 任何名字带 file 的工具）。 */
    private static boolean isFileDeliverableTool(String functionName) {
        if (functionName == null || functionName.isEmpty()) return false;
        String n = functionName.toLowerCase();
        return FILE_DELIVERABLE_TOOL_NAMES.contains(n) || n.contains("file");
    }

    /** 文件交付门禁提醒：仅在"用户要文件 + 本轮没调过文件工具 + 本 agent 有文件工具"时有值。 */
    private String fileDeliverableReminder() {
        if (fileToolCalled) return null;
        // 组监理/投票评审等内部汇总输入不是用户请求：输入里会引用成员"已写入订单文件"之类的
        // 汇报，命中 keywords 正则会被误判成"用户要文件"（与语言无关，调用方显式标记跳过）。
        if (seed.msg != null && seed.msg.parseBoolean(AI_P_FILEGATESKIP, false)) return null;
        if (!looksLikeFileDeliverableRequest(seed.userMessage)) return null;
        if (!hasFileDeliverableTool()) return null;   // 无文件工具的子 agent 不硬续跑
        return "【文件交付未完成】用户本轮明确要求输出文件（Word/Excel/文档等），"
                + "但还没有调用任何文件工具。请立即使用 fileAgent（或 word 技能）把上面的内容"
                + "写成用户要求的文件；生成成功后再终答，并在终答中给出文件路径。"
                + "不要把纯文本当作已交付文件。";
    }

    /** 本 agent 的可用工具里是否有文件类工具（避免在无文件能力的子 agent 里空转两次）。 */
    private boolean hasFileDeliverableTool() {
        for (TLFunctionDefinition def : toolDefs) {
            if (def != null && isFileDeliverableTool(def.getName())) return true;
        }
        return false;
    }

    /** 预算耗尽时是否放行：唯一调用是内置 submit_result（收尾提交，不执行工具）。 */
    private boolean isSubmitResultOnly(List<TLToolCall> calls) {
        if (deps.submitResult == null || !deps.submitResult.enabled) return false;
        if (calls == null || calls.size() != 1 || calls.get(0) == null) return false;
        return SubmitResultController.FUNCTION_NAME.equals(calls.get(0).getFunctionName());
    }

    /** 预算耗尽时是否放行：本批调用全部是「最终报告写入」（file_operation write/edit）。 */
    private static boolean allReportWriteCalls(List<TLToolCall> calls) {
        if (calls == null || calls.isEmpty()) return false;
        for (TLToolCall tc : calls) {
            if (!isReportWriteCall(tc)) return false;
        }
        return true;
    }

    private static boolean isReportWriteCall(TLToolCall tc) {
        if (tc == null || tc.isArgumentsInvalid()) return false;
        String fn = tc.getFunctionName();
        if (fn == null || !"file_operation".equalsIgnoreCase(fn)) return false;
        Map<String, Object> args = tc.getArguments();
        if (args == null) return false;
        Object op = args.get("operation");
        if (op == null) return false;
        String opStr = String.valueOf(op).trim().toLowerCase();
        if (!"write".equals(opStr) && !"edit".equals(opStr)) return false;
        Object path = args.get("path");
        return path != null && !String.valueOf(path).trim().isEmpty();
    }

    private long[] lastUsage = new long[3];
    private long[] lastCache = new long[3];

    private void accumulateTokens(TLMsg resp) {
        long p = resp.getIntParam(AI_P_PROMPTTOKENS, 0);
        long c = resp.getIntParam(AI_P_COMPLETIONTOKENS, 0);
        long t = resp.getIntParam(AI_P_TOTALTOKENS, 0);
        turnTokens[0] += p; turnTokens[1] += c; turnTokens[2] += t;
        long cc = resp.getLongParam(AI_P_CACHECREATIONTOKENS, 0L);
        long ch = resp.getLongParam(AI_P_CACHEHITTOKENS, 0L);
        long cm = resp.getLongParam(AI_P_CACHEMISSTOKENS, 0L);
        cacheTurn[0] += cc; cacheTurn[1] += ch; cacheTurn[2] += cm;
        lastUsage = new long[]{p, c, t};
        lastCache = new long[]{cc, ch, cm};
    }

    /**
     * 捕获 LLM 推理文本。
     *
     * @return 需要回传给 API 的 reasoning_content（挂到 assistant 消息上）；
     *         prompt 模式返回 null（推理在正文里，不是原生 reasoning_content）。
     *
     * <p>⚠ off 模式也必须捕获并回传：off 只是"不主动开关 thinking"，DeepSeek 推理模型
     * 仍会思考并返回 reasoning_content；下一次请求不回传它 → HTTP 400
     * "The reasoning_content in the thinking mode must be passed back"（2026-11-14 事故）。
     * off 模式不注入独立 reasoning 条目（发送窗口/展示保持原样），只在 assistant 消息上带回。
     */
    private String extractReasoning(TLMsg resp) {
        String reasoningText = null;
        if (resp.containsParam(AI_P_REASONING)) {
            reasoningText = resp.getStringParam(AI_P_REASONING, "");
        }
        boolean promptMode = "prompt".equals(seed.reasoningMode);
        if (promptMode && reasoningText == null) {
            String respText = resp.getStringParam(AI_P_RESPONSE, "");
            if (respText != null && respText.startsWith("💭")) {
                int endIdx = respText.indexOf('\n');
                if (endIdx > 0) {
                    reasoningText = respText.substring(0, endIdx).trim();
                    resp.setParam(AI_P_RESPONSE, respText.substring(endIdx).trim());
                } else {
                    // 整条只有一行 💭（无换行）：原实现 endIdx<=0 直接跳过，
                    // 推理原文会被当成终答返回给用户。整条归入推理，正文置空。
                    reasoningText = respText.trim();
                    resp.setParam(AI_P_RESPONSE, "");
                }
            }
        }
        if (reasoningText != null && !reasoningText.isEmpty()
                && !"off".equals(seed.reasoningMode)) {
            history.add(TLConversationHistory.createReasoning(reasoningText));
            allReasoning.append(reasoningText).append("\n");
            putLog("Reasoning captured: "
                            + reasoningText.substring(0, Math.min(80, reasoningText.length())),
                    LogLevel.DEBUG);
        }
        return promptMode ? null : reasoningText;
    }

    /**
     * Anthropic extended thinking 原始块（thinking+signature / redacted_thinking+data）
     * 随 assistant 消息入史：开了 thinking 的工具回合，下一轮请求必须原样回传这些块。
     */
    private void copyThinkingBlocks(TLMsg resp, TLConversationHistory target) {
        Object v = resp.getParam(AI_P_THINKINGBLOCKS);
        if (!(v instanceof List) || ((List<?>) v).isEmpty()) return;
        Map<String, Object> meta = target.getMetadata();
        if (meta == null) meta = new HashMap<>();
        meta.put(AI_P_THINKINGBLOCKS, v);
        target.setMetadata(meta);
    }

    /**
     * 定位被审批拦截的那条 tool call。定位不到时不猜：猜 first 会让“批准 A”在恢复时
     * 重放 B（且恢复路径带免复批标志）。只有批次仅一条工具时，缺 id 才允许兜底。
     * 包级可见，供 ChatTurnPendingPickSelfTest 直接验证。
     */
    TLToolCall pickPendingToolCall(List<TLToolCall> toolCalls, TLMsg execResult) {
        if (toolCalls == null || toolCalls.isEmpty()) return null;
        String pendingId = execResult != null
                ? execResult.getStringParam("pendingToolCallId", "") : "";
        if (!pendingId.isEmpty()) {
            for (TLToolCall tc : toolCalls) {
                if (tc != null && pendingId.equals(tc.getId())) return tc;
            }
            putLog("pendingToolCallId not found in batch; refusing to guess: " + pendingId,
                    LogLevel.WARN);
            return null;
        }
        if (toolCalls.size() == 1) {
            putLog("pendingToolCallId missing; single-tool batch, using the only tool",
                    LogLevel.WARN);
            return toolCalls.get(0);
        }
        putLog("pendingToolCallId missing; multi-tool batch cannot locate pending tool",
                LogLevel.WARN);
        return null;
    }

    // ==================== 终态 ====================

    private TLMsg finish(TurnOutcome outcome) {
        phase = Phase.COMMITTED;
        // 兜底：任何终态都不留孤儿后台异步任务（正常完成时 pendingAsync 已为空，此调用无操作）
        cancelPendingAsync();
        CommitResult cr = deps.committer.commit(record(), outcome);
        sendFinalFrame(outcome, cr);
        phase = Phase.CLOSED;
        return cr.returnMsg;
    }

    private void sendFinalFrame(TurnOutcome outcome, CommitResult cr) {
        if (seed.sink == null || streamFinished) return;
        if (outcome instanceof TurnOutcome.Failed f) {
            streamFinished = true;
            seed.sink.onError(f.error());
            return;
        }
        if (outcome instanceof TurnOutcome.EarlyReturn) return;
        streamFinished = true;
        try {
            seed.sink.onTurnFiles(cr.files, cr.deletedFiles);
            seed.sink.onFinalText(cr.finalText, finalAnswerStreamed);
        } finally {
            seed.sink.onDone();
        }
    }

    private TurnRecord record() {
        TurnRecord rec = new TurnRecord(seed.identity(), seed.plan, seed.userMessage, history, msgStartIdx,
                seed.resumeRoundMessages, seed.noHistory, seed.model, seed.temperature,
                seed.maxTokens, seed.reasoningMode, seed.reasoningVisible,
                iteration, tokens(), finalAssistantIdx, reasoningOut(),
                System.currentTimeMillis() - turnStartTs, toolErrorCount, toolCallCount,
                fileTracker, submitPayload, childEntries);
        rec.finishReason = lastFinishReason;
        rec.outputTruncated = outputTruncated;
        return rec;
    }

    /**
     * 一轮工具批次的稳定签名：每个 tool 的 function+args+结果（终态/长度/hash）。
     * 简单重复检测用它；结果内容变化（如轮询到新内容）会改变签名，不会被误判无进展。
     */
    private static String toolBatchSignature(List<TLToolExecutor.ToolTask> tasks, TLMsg execResult) {
        Map<String, String> byCall = new HashMap<>();
        Object resObj = execResult.getListParam("results", null);
        if (resObj instanceof List) {
            for (Object o : (List<?>) resObj) {
                if (!(o instanceof TLToolExecutor.ToolResult)) continue;
                TLToolExecutor.ToolResult tr = (TLToolExecutor.ToolResult) o;
                String out = tr.output == null ? "" : tr.output;
                byCall.put(tr.toolCallId,
                        tr.finalStatus + "|" + out.length() + "|" + out.hashCode());
            }
        }
        List<String> parts = new ArrayList<>();
        for (TLToolExecutor.ToolTask t : tasks) {
            String name = t.functionName != null && !t.functionName.isEmpty()
                    ? t.functionName : (t.moduleName == null ? "" : t.moduleName);
            parts.add(name + "|" + argSignature(t.args) + "|"
                    + byCall.getOrDefault(t.toolCallId, "missing"));
        }
        Collections.sort(parts);
        return String.join(";;", parts);
    }

    /** 参数规范化签名：Map 按 key 排序，避免键顺序不同导致相同调用漏检。 */
    private static String argSignature(Object v) {
        if (v == null) return "null";
        if (v instanceof Map) {
            List<String> parts = new ArrayList<>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet())
                parts.add(String.valueOf(e.getKey()) + "=" + argSignature(e.getValue()));
            Collections.sort(parts);
            return "{" + String.join(",", parts) + "}";
        }
        if (v instanceof List) {
            List<String> parts = new ArrayList<>();
            for (Object o : (List<?>) v) parts.add(argSignature(o));
            return "[" + String.join(",", parts) + "]";
        }
        return String.valueOf(v);
    }

    /**
     * 工具参数连续 schema 失败预算。与收敛门禁互补：模型换不同非法参数时签名会变，
     * 但同一工具连续被 schema 拒绝仍是无效循环——2 次提醒，3 次（默认）no_progress。
     * 工具成功/业务失败会清零该工具计数。
     */
    private TurnOutcome checkSchemaFailures(TLMsg execResult,
                                            List<TLToolExecutor.ToolTask> tasks) {
        if (!schemaFailureGateEnabled || tasks == null || tasks.isEmpty()) return null;
        Map<String, String> fnByCall = new HashMap<>();
        for (TLToolExecutor.ToolTask t : tasks) {
            if (t == null || t.toolCallId == null) continue;
            String fn = t.functionName != null && !t.functionName.isEmpty()
                    ? t.functionName : t.moduleName;
            if (fn != null && !fn.isEmpty()) fnByCall.put(t.toolCallId, fn);
        }
        for (TLToolExecutor.ToolResult tr : resultsOf(execResult)) {
            if (tr == null) continue;
            String fn = fnByCall.get(tr.toolCallId);
            if (fn == null || fn.isEmpty()) continue;
            if (ERRORCODE_INVALID_ARGUMENTS.equals(tr.errorCode)) {
                int n = schemaFailureCounts.merge(fn, 1, Integer::sum);
                if (n >= schemaFailureWarnThreshold && schemaWarnedTools.add(fn)) {
                    transientSystems.add(new TLConversationHistory(
                            TLConversationHistory.Role.system,
                            "【工具参数无效】工具 " + fn + " 已连续 " + n
                                    + " 次参数校验失败。请不要再用相同/类似的错误参数重试；"
                                    + "换工具、换方法，或基于已有信息作答。"));
                    putLog("[turn:" + seed.roundId + "] schema failure reminder: "
                            + fn + " x" + n, LogLevel.INFO);
                }
                if (schemaFailureMax > 0 && n >= schemaFailureMax) {
                    String msg = "（工具 " + fn + " 的参数连续 " + n
                            + " 次校验失败，已停止本轮。请修正工具选择/参数后重试。）";
                    putLog("[turn:" + seed.roundId + "] schema failure stop: "
                            + fn + " x" + n, LogLevel.WARN);
                    return new TurnOutcome.NoProgress(msg, iteration, tokens());
                }
            } else {
                schemaFailureCounts.remove(fn);
                if (schemaWarnedTools.remove(fn)) {
                    transientSystems.removeIf(h -> h != null && h.getContent() != null
                            && h.getContent().startsWith("【工具参数无效】工具 " + fn));
                }
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static List<TLToolExecutor.ToolResult> resultsOf(TLMsg execResult) {
        Object v = execResult.getListParam("results", null);
        return v instanceof List ? (List<TLToolExecutor.ToolResult>) v : new ArrayList<>();
    }

    /** 本轮实际产生的工具结果条数（成功率分母；不含 pending/rejected 等控制态）。 */
    private static int countToolCalls(TLMsg execResult) {
        Object v = execResult.getListParam("results", null);
        return v instanceof List ? ((List<?>) v).size() : 0;
    }

    /** 统计本轮工具结果里的错误/超时/中断条数（成功、待批、拒绝、跳过不计）。 */
    private static int countToolErrors(TLMsg execResult) {
        Object v = execResult.getListParam("results", null);
        if (!(v instanceof List)) return 0;
        int n = 0;
        for (Object o : (List<?>) v) {
            if (!(o instanceof TLToolExecutor.ToolResult)) continue;
            String st = ((TLToolExecutor.ToolResult) o).finalStatus;
            if (TOOL_STATUS_ERROR.equals(st) || TOOL_STATUS_TIMEOUT.equals(st)
                    || TOOL_STATUS_ABORTED.equals(st)) n++;
        }
        return n;
    }

    private TurnOutcome.Tokens tokens() {
        return new TurnOutcome.Tokens((int) turnTokens[0], (int) turnTokens[1],
                (int) turnTokens[2], (int) cacheTurn[0], (int) cacheTurn[1],
                (int) cacheTurn[2]);
    }

    private String reasoningOut() {
        if ("off".equals(seed.reasoningMode) || !seed.reasoningVisible
                || allReasoning.length() == 0) return null;
        return allReasoning.toString().trim();
    }

    /**
     * 工具轮过程解说：模型写了正文就用模型的，没写按工具名 + 白名单参数合成。
     * 不写额外 metadata——toolCalls 已随 assistant 消息持久化，回放按同规则重算。
     *
     * <p>有流式 sink（人类入口/会话 agent）走原 onNarration；无 sink 的子 agent（master /
     * 工作流节点等）把过程说明作为 {@link TLAgentReport} 汇报沿调用链逐级上传到会话 agent，
     * 由会话 agent 推到界面——阻塞期间也能看到"正在做什么"。</p>
     */
    private void emitNarration(TLMsg llmResponse, List<TLToolCall> toolCalls) {
        String content = llmResponse != null ? llmResponse.getStringParam(AI_P_RESPONSE, "") : "";
        String narration = content == null ? "" : content.trim();
        if (narration.isEmpty()) narration = TLProcessNarration.forToolCalls(toolCalls);
        if (narration.isEmpty()) return;
        narration = TLProcessNarration.clip(narration, TLProcessNarration.MAX_NARRATION_CHARS);
        if (seed.sink != null && !seed.sink.isNull()) {
            seed.sink.onNarration(narration, isStreaming(), iteration);
            return;
        }
        emitAgentReport(TLAgentReport.KIND_NARRATION, narration, false);
    }

    /** 发一份过程汇报给上级 agent（seed.reportTo 为父端点 id；空=根，无上级，不发）。异常全吞。 */
    private void emitAgentReport(String kind, String text, boolean speak) {
        try {
            if (seed == null || text == null || text.trim().isEmpty()) return;
            String to = seed.reportTo;
            if (to == null || to.isEmpty() || to.equals(seed.selfReportEndpoint)) return;
            cn.tianlong.tlobject.base.IObject target = TLAgentReport.resolveEndpoint(to);
            if (target == null || target == this) return;
            TLMsg report = TLAgentReport.build(kind, text, seed.agentName, seed.reportPath,
                    seed.reportDepth, speak, seed.sessionId, seed.rootSessionId,
                    seed.roundId, seed.userId);
            putMsg(target, report);
        } catch (Throwable t) {
            try { putLog("agent report emit failed: " + t, LogLevel.DEBUG); } catch (Throwable ignored) {}
        }
    }

    private boolean isCancelled() {
        return seed.cancel != null && seed.cancel.isCancelled();
    }

    /**
     * 取会话插话队列，逐条以 user 消息追加到本轮 history。
     * 只在安全点调用（迭代顶部 / 终答收尾前 / 直出收尾前），保证 tool_calls 与 tool 结果配对不被拆开。
     * @return 注入条数（0=无插话）
     */
    private int drainSteeringIntoHistory() {
        if (deps.steering == null) return 0;
        List<SteerMessage> items;
        try {
            items = deps.steering.drainSteering(seed.sessionId);
        } catch (Exception e) {
            putLog("[turn:" + seed.roundId + "] drainSteering failed: " + e, LogLevel.WARN);
            return 0;
        }
        if (items == null || items.isEmpty()) return 0;
        int n = 0;
        for (SteerMessage s : items) {
            if (s == null || s.text == null || s.text.trim().isEmpty()) continue;
            history.add(new TLConversationHistory(
                    TLConversationHistory.Role.user, wrapSteering(s.text)));
            n++;
            putLog("[turn:" + seed.roundId + "] steering applied: " + s.steerId, LogLevel.INFO);
        }
        return n;
    }

    // ==================== 异步工具（asyncHandle 协议） ====================

    /** 登记本批工具结果里的异步句柄（ToolResult.asyncHandle 非空=后台仍在执行）。 */
    private void registerAsyncHandles(List<TLToolExecutor.ToolTask> tasks,
                                      List<TLToolExecutor.ToolResult> results) {
        if (results == null || results.isEmpty()) return;
        for (TLToolExecutor.ToolResult r : results) {
            if (r == null || r.asyncHandle == null || r.asyncHandle.isEmpty()) continue;
            TLToolExecutor.ToolTask task = null;
            if (tasks != null) {
                for (TLToolExecutor.ToolTask t : tasks) {
                    if (t != null && t.toolCallId != null && t.toolCallId.equals(r.toolCallId)) {
                        task = t;
                        break;
                    }
                }
            }
            pendingAsync.put(r.asyncHandle, new AsyncPending(r.asyncHandle, task, r.asyncCancelAction));
            String tool = task == null ? "" : (task.functionName != null && !task.functionName.isEmpty()
                    ? task.functionName : task.moduleName);
            putLog("[turn:" + seed.roundId + "] async tool dispatched: handle=" + r.asyncHandle
                    + " tool=" + tool, LogLevel.INFO);
        }
    }

    /**
     * 取走会话异步事件并把本轮的 pending handle 事件注入历史（user 消息：明确事件头/终态提示）；
     * 终态事件解除 handle 并归集结构化文件报告（files/deletedFiles → 下载框）。未知/旧轮事件丢弃。
     * 每次注入至少 1 条则给本轮追加 1 次迭代预算（事件驱动的 LLM 回复不挤占原步数预算）。
     * @return 注入条数
     */
    private int drainAsyncEventsIntoHistory() {
        if (deps.asyncEvents == null) return 0;
        List<TLAgentEvent.Event> events;
        try {
            events = deps.asyncEvents.drain(seed.sessionId);
        } catch (Exception e) {
            putLog("[turn:" + seed.roundId + "] drain async events failed: " + e, LogLevel.WARN);
            return 0;
        }
        if (events == null || events.isEmpty()) return 0;
        if (pendingAsync.isEmpty()) {
            // N-02/N-11：无 pending 时不再静默吞掉——打 WARN 留痕（旧轮/暂停恢复后的迟到事件）
            putLog("[turn:" + seed.roundId + "] async events dropped (no pending handles): count="
                    + events.size() + " events=" + describeEvents(events), LogLevel.WARN);
            return 0;
        }
        int n = 0;
        boolean anyTerminal = false;
        StringBuilder unknown = null;
        for (TLAgentEvent.Event e : events) {
            if (e == null || e.handle == null) continue;
            if (!pendingAsync.containsKey(e.handle)) {
                if (unknown == null) unknown = new StringBuilder();
                else unknown.append(",");
                unknown.append(e.handle).append(":").append(e.kind);
                continue;
            }
            history.add(new TLConversationHistory(TLConversationHistory.Role.user,
                    formatAsyncEvent(e)));
            n++;
            putLog("[turn:" + seed.roundId + "] async event applied: handle=" + e.handle
                    + " kind=" + e.kind + " terminal=" + e.terminal, LogLevel.INFO);
            if (e.terminal || TLAgentEvent.isTerminalKind(e.kind)) {
                pendingAsync.remove(e.handle);
                recordAsyncFiles(e);
                anyTerminal = true;
            }
        }
        if (unknown != null)
            putLog("[turn:" + seed.roundId + "] async events dropped (unknown/already-terminal handle): "
                    + unknown, LogLevel.WARN);
        if (n > 0) {
            historyDirty = true;
            // N-08：只有终态事件会触发下一轮 LLM 回复，才追加迭代预算；纯进展批次（等待期静默注入）
            // 不对应 LLM 调用，不虚增预算
            if (anyTerminal && asyncBonusIterations < ASYNC_BONUS_MAX) asyncBonusIterations++;
        }
        return n;
    }

    private static String describeEvents(List<TLAgentEvent.Event> events) {
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (TLAgentEvent.Event e : events) {
            if (e == null) continue;
            if (shown >= 8) { sb.append("..."); break; }
            if (shown > 0) sb.append(",");
            sb.append(e.handle).append(":").append(e.kind);
            shown++;
        }
        return sb.toString();
    }

    /** 异步事件 → 注入历史的消息文本（user 角色）：事件头 + handle + 终态/进展处理提示。 */
    static String formatAsyncEvent(TLAgentEvent.Event e) {
        String kind = e.kind == null ? "" : e.kind;
        String head;
        if (TLAgentEvent.KIND_DONE.equals(kind)) head = "【异步任务完成】";
        else if (TLAgentEvent.KIND_FAILED.equals(kind)) head = "【异步任务失败】";
        else if (TLAgentEvent.KIND_CANCELLED.equals(kind)) head = "【异步任务已取消】";
        else head = "【异步任务进展】";
        StringBuilder sb = new StringBuilder(head).append(" handle=").append(e.handle).append("\n");
        if (e.text != null && !e.text.isEmpty()) sb.append(e.text);
        if (e.terminal || TLAgentEvent.isTerminalKind(kind)) {
            sb.append("\n（这是后台异步任务的终态事件，对应异步工具调用已结束。请基于以上结果继续：")
                    .append("若还有其他待完成的工作先完成；全部完成后向用户汇总结果")
                    .append("（如需 submit_result 提交则现在提交）。）");
        } else {
            sb.append("\n（这是后台异步任务的进展事件，任务尚未结束，仅作进度记录：不要为它轮询或检查产物文件，也不需调用工具；系统会继续等待后续终态事件。）");
        }
        return sb.toString();
    }

    /** 终态事件里的结构化文件报告（files/deletedFiles）计入本轮文件归集（下载框）。 */
    private void recordAsyncFiles(TLAgentEvent.Event e) {
        if (e.data == null || e.data.isEmpty()) return;
        fileTracker.recordExternalFiles(asStringList(e.data.get("files")),
                asStringList(e.data.get("deletedFiles")));
    }

    private static List<String> asStringList(Object v) {
        if (!(v instanceof List)) return null;
        List<String> out = new ArrayList<>();
        for (Object o : (List<?>) v) if (o != null) out.add(String.valueOf(o));
        return out;
    }

    /**
     * 模型暂无工具可调（打算终答）但仍有 pending 异步 handle 时进入等待：
     * 阻塞等事件/插话/取消/等待超时；事件注入历史后返回 null（主循环 continue，下一轮 LLM 处理）。
     * @return 非 null=需要立即终态（取消/线程中断）
     */
    private TurnOutcome waitForAsyncCompletion() {
        long waitStart = System.currentTimeMillis();
        long maxWait = seed.asyncWaitTimeoutMs;
        putLog("[turn:" + seed.roundId + "] waiting async events, pending=" + pendingAsync.keySet(),
                LogLevel.INFO);
        while (!pendingAsync.isEmpty()) {
            if (isCancelled() || Thread.currentThread().isInterrupted()) {
                Thread.interrupted();
                boolean byUser = isCancelled();
                return new TurnOutcome.Aborted(byUser ? "user" : "threadTaskCancelled",
                        byUser, tokens(), iteration);
            }
            int pendingBefore = pendingAsync.size();
            if (drainAsyncEventsIntoHistory() > 0) {
                // 只注入了进展事件（没有 handle 结束）：记入历史后继续等待，不唤醒 LLM——
                // 否则模型会把进展当行动信号，在没有其他工作时反复轮询/检查产物文件（真机实测
                // 一次进展唤醒后连续 15 次工具调用查总报告是否已生成）；只有终态事件（pending 变少）
                // 或用户插话/取消/超时才返回主循环。
                if (pendingAsync.size() < pendingBefore) return null;
                deps.committer.checkpoint(record());
                historyDirty = false;
                continue;
            }
            if (drainSteeringIntoHistory() > 0) return null;
            if (deps.asyncEvents == null) {
                // 无事件通道（旧测试/嵌入调用）：不能干等——取消并让模型基于已有结果收尾
                cancelPendingAsync();
                return null;
            }
            if (maxWait > 0 && System.currentTimeMillis() - waitStart >= maxWait) {
                putLog("[turn:" + seed.roundId + "] async wait timeout after " + maxWait
                        + "ms, pending=" + pendingAsync.keySet(), LogLevel.WARN);
                Set<String> hs = new LinkedHashSet<>(pendingAsync.keySet());
                cancelAsyncHandles(hs);
                pendingAsync.clear();
                try { deps.asyncEvents.discard(seed.sessionId, hs); } catch (Throwable ignored) {}
                history.add(new TLConversationHistory(TLConversationHistory.Role.user,
                        "（等待异步任务超时（" + (maxWait / 1000) + "s），已取消未完成的异步任务："
                                + hs + "。请基于已有结果向用户说明当前状态。）"));
                historyDirty = true;
                return null;
            }
            try {
                deps.asyncEvents.await(seed.sessionId, 200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                boolean byUser = isCancelled();
                return new TurnOutcome.Aborted(byUser ? "user" : "threadTaskCancelled",
                        byUser, tokens(), iteration);
            }
        }
        return null;
    }

    /**
     * N-02：可恢复暂停（待批/澄清）收口会取消在飞异步计划（见 finish/cancelPendingAsync）。
     * 在落断点/终答前向历史写入明确说明，使恢复后的模型知道计划已取消、可用 resume=true 续跑
     * （否则恢复后的新轮次 pending 为空，取消事件会被当未知 handle 丢弃，模型以为任务仍在后台跑）。
     */
    private void annotateAsyncCancelled(String reason) {
        if (pendingAsync.isEmpty()) return;
        String hs = String.join(", ", new LinkedHashSet<>(pendingAsync.keySet()));
        history.add(new TLConversationHistory(TLConversationHistory.Role.user,
                "【异步任务已取消】本轮因" + reason + "暂停/收口，后台异步计划（" + hs
                        + "）已取消（已完成子任务的结果保留在计划文件）。"
                        + "后续如需继续，请调用 dynamic_agent(resume=true) 续跑未完成任务。"));
        historyDirty = true;
        putLog("[turn:" + seed.roundId + "] async plans cancelled for pause (" + reason + "): " + hs,
                LogLevel.INFO);
    }

    /** 兜底：本轮任何终态都不留孤儿后台异步任务——发取消并丢弃其排队事件。 */
    private void cancelPendingAsync() {
        if (pendingAsync.isEmpty()) return;
        Set<String> hs = new LinkedHashSet<>(pendingAsync.keySet());
        cancelAsyncHandles(hs);
        pendingAsync.clear();
        if (deps.asyncEvents != null) {
            try { deps.asyncEvents.discard(seed.sessionId, hs); } catch (Throwable ignored) {}
        }
    }

    /** 向异步工具模块发取消消息（默认动作 cancelAsync，参数 asyncHandle；结果可带 asyncCancelAction 覆盖）。 */
    private void cancelAsyncHandles(Set<String> handles) {
        if (handles == null || handles.isEmpty()) return;
        boolean wasInterrupted = Thread.interrupted();   // 发送取消时暂清中断标志，发完恢复
        try {
            for (String h : handles) {
                AsyncPending ap = pendingAsync.get(h);
                if (ap == null || ap.task == null || ap.task.module == null) continue;
                try {
                    String action = ap.cancelAction != null && !ap.cancelAction.isEmpty()
                            ? ap.cancelAction : "cancelAsync";
                    TLMsg m = createMsg().setAction(action)
                            .setParam("asyncHandle", h)
                            .setParam(AI_P_TOOLID, ap.task.toolCallId == null ? "" : ap.task.toolCallId);
                    m.setSystemParam(AI_P_SESSIONID, seed.sessionId);
                    m.setSystemParam("rootSessionId", seed.rootSessionId);
                    m.setSystemParam("userId", seed.userId);
                    m.setSystemParam(AI_P_ROUNDID, seed.roundId);
                    m.setSystemParam(AI_P_AGENTNAME, seed.agentName);
                    putMsg(ap.task.module, m);
                    putLog("[turn:" + seed.roundId + "] async cancel sent: handle=" + h
                            + " action=" + action, LogLevel.INFO);
                } catch (Throwable t) {
                    putLog("[turn:" + seed.roundId + "] async cancel failed: handle=" + h
                            + " err=" + t, LogLevel.WARN);
                }
            }
        } finally {
            if (wasInterrupted) Thread.currentThread().interrupt();
        }
    }

    /** 插话包装：明确"不是新任务、不重做、先更新清单"；包级可见供自测。 */
    static String wrapSteering(String text) {
        return "【用户插话·当前任务执行中】\n" + text.trim() + "\n\n"
                + "（这是用户在本轮执行过程中的补充/修改，不是新任务。不要重做已完成步骤；"
                + "按新要求调整后续计划；如涉及任务清单，先调用 todo(operation=write) "
                + "更新对应项（其余项状态保持不变），再继续执行。）";
    }

    private boolean isStreaming() {
        return seed.streaming() && (iteration == 1 || STREAM_TOOL_ROUNDS);
    }
}
