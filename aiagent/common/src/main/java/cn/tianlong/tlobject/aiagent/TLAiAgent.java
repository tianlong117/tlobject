package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.aiagent.group.TLGroupResumeInjector;
import cn.tianlong.tlobject.aiagent.group.TLGroupRunSupport;
import cn.tianlong.tlobject.aiagent.workflow.TLWorkflowRunSupport;
import cn.tianlong.tlobject.base.*;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.utils.TLDataUtils;
import cn.tianlong.tlobject.utils.TLMsgUtils;
import org.xmlpull.v1.XmlPullParser;

import java.io.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * AI Agent主控模块——智能体框架的核心编排器。
 * 接收用户输入，通过LLM分析意图，调用Skill执行任务，管理上下文和记忆。
 *
 * 核心职责：
 * 1. 管理LLM Provider、Context、Skill、Memory等子模块
 * 2. 实现chat()主循环：用户输入 -> LLM分析 -> Skill调用 -> 结果返回
 * 3. 支持tool-call多轮迭代（maxToolCallIterations限制）
 * 4. 管理会话生命周期
 *
 * 创建日期：2026/7/4
 * 作者:tianlong
 */
public class TLAiAgent extends TLBaseModule
        implements TLAiAgentParamString, IAgentCapable, IUserDataPurgeable {

    // ======================== 配置字段 ========================

    /** 默认LLM Provider模块名 */
    protected String defaultLlmProvider;

    /** 默认长期记忆存储模块名 */
    protected String defaultMemoryStore = M_LONGTERMMEMORY;

    /** 当前活跃的Provider模块引用（通用模块类型，经消息协议使用，不约束具体实现类） */
    protected TLBaseModule llmProvider;

    /** 工具执行模块（工厂共享单例，盲执行解析好的 ToolTask；通用模块类型） */
    protected TLBaseModule toolExecutor;

    /** 工具管理器（每 agent 私有实例；通用模块类型，经消息协议交互，不约束具体实现类） */
    protected TLBaseModule toolManager;

    /** 工具管理器实现（sameClassAs 注册名或含 '.' 的全类名）；默认通用 toolManager */
    protected String toolManagerClass = "toolManager";

    /** 是否借用公共工具注册中心（agent 参数 borrowPublicTools，默认 true） */
    protected boolean borrowPublicTools = true;
    /** 公共工具注册中心模块名（agent 参数 publicToolRegistry，默认 publicToolRegistry） */
    protected String publicToolRegistryName = "publicToolRegistry";

    /** 上下文模块名 */
    protected String contextModuleName = M_AICONTEXT;

    /** 审批门禁模块名（断点恢复查决策用）。需与 toolExecutor 的 approvalModule 配置一致；
     *  默认 approvalGate，改名部署时在 agent <params> 里同步配置 approvalModule */
    protected String approvalModuleName = "approvalGate";

    /** 本Agent描述（XML description 参数 + md frontmatter 合并），master 生成 delegate_to 时读取 */
    protected String agentDescription;

    /** Agent md 文件路径（XML 显式配置 agentMd，未配则自动发现 {configDir}md/{name}.md） */
    protected String agentMdPath;

    /** 最大tool-call迭代次数 */
    protected int maxToolCallIterations = 10;

    /** 单轮累计 token 预算（prompt+completion，含本轮多次 LLM 调用；0=不限）。
     *  用至 80% 注入收尾提醒；用尽后若模型仍要调工具则直接截断收尾（防单个任务烧掉数百万 tokens）。 */
    protected long maxTurnTokens = 0;

    /** 单轮累计「工具调用参数 JSON 非法/畸形」上限（0=不限）：达到后本轮以 NoProgress 提前收尾
     *  （worker 长上下文下模型输出劣化出现 DSML 残片等非法参数时，避免反复白耗步数）。 */
    protected int invalidArgsMax = 5;

    /** 异步工具（返回 asyncHandle 的工具）等待上限（ms；0=一直等直到事件/取消）。
     *  超过后本轮取消未完成的异步 handle 并把超时说明注入历史，让模型基于已有结果收尾。 */
    protected long asyncWaitTimeoutMs = 30L * 60 * 1000;

    /** Skill包名前缀（用于类名解析） */
    protected String defaultSkillPackageName;

    /** Memory包名前缀 */
    protected String defaultMemoryPackageName;

    // ======================== 运行时字段 ========================

    /** 从XML <providers> 解析出的配置 */
    protected HashMap<String, HashMap<String, String>> providersConfig;

    /** 已注册的Memory：storeName → memoryModule */
    protected Map<String, TLBaseMemory> memoryStores;

    /** 默认模型 */
    protected String defaultModel = "gpt-4o";

    /** 默认temperature */
    protected double defaultTemperature = 0.7;

    /** 无历史模式：不向 context 载入/保存会话消息（每次白纸）。
     *  会话链（sid/rootSessionId/级联停止）不受影响；适合无记忆召回的独立任务子 agent */
    protected boolean noHistory = false;
    /** 直出选项：作为工具被调用时，结果不需上游 LLM 再加工，原样直达最终用户（配置 directOutput，默认 false） */
    protected boolean directOutput = false;

    // ======================== 标准结果信封 / 内置结果处理函数 ========================
    /** 结果处理模式（resultMode）：required（业务 Agent，必须调 submit_result）/ optional（默认，兼容）/ reply（对话 Agent，流式文本直接回人） */
    public static final String RESULT_MODE_REQUIRED = "required";
    public static final String RESULT_MODE_OPTIONAL = "optional";
    public static final String RESULT_MODE_REPLY = "reply";
    protected String resultMode = RESULT_MODE_OPTIONAL;
    /** required 模式下未调用 submit_result 的提醒次数上限 */
    protected int submitResultMaxRetries = 2;
    /** 个性化 submit_result：自定义工具描述 */
    protected String submitResultDescription;
    /** 个性化 submit_result：自定义 data 字段 JSON Schema（内联 JSON 或相对 configDir 的文件） */
    protected String submitResultSchema;
    /** 个性化 submit_result：自定义处理器模块名（消息动作 submitResult） */
    protected String submitResultHandler;
    /** 自动委托工具（如 dialogAgent 配 aiagent_master）：普通用户轮首轮不经 LLM 路由，
     *  直接以用户原话调用该 agent 工具，再让 LLM 处理返回信封（省一次输入侧 LLM 调用）。 */
    protected String autoDelegateTool;
    /** 非 chat/chatStream 入口（如作为工具被上层以 SKILL_EXECUTE 调用）自动召回长期记忆：
     *  这类入口不经过 beforeMsgTable 钩子，配置 true 的 Agent 在 prepareChat 兜底召回。 */
    protected boolean autoRecallMemory = false;

    /** 中断轮的终态文案：既回 UI，也作为 assistant 消息落盘（重登视图/下一轮上下文都能看到本轮已中断） */
    private static final String ABORTED_FINAL = "⏹ 已中断";

    /** 模板变量正则（{{var}}）：Pattern 线程安全，静态复用 */
    private static final java.util.regex.Pattern VAR_PATTERN =
            java.util.regex.Pattern.compile("\\{\\{(\\w+)\\}\\}");
    /** 模板变量 {{now}} 的日期格式：DateTimeFormatter 线程安全，可静态复用 */
    private static final java.time.format.DateTimeFormatter VAR_DATE_FMT =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 是否把工具进度状态发布到 msgBus（UI 订阅）；默认关闭，主 agent 配 true，子 agent 不配 */
    protected boolean toolProgressToBus = false;

    /** 过程汇报（TLAgentReport）：过程说明上聊天流的最大深度。0=只会话 agent 自己；1=再加直接委托的业务 agent（如 master）；更深层只进会话工作态/计划面板 */
    protected int reportSpeakMaxDepth = 1;

    /** 一轮汇报路由登记：rootSessionId|roundId → 路由（子 agent 汇报的中继转发/根判定用） */
    private final Map<String, TLAgentReport.Route> reportRoutes = new ConcurrentHashMap<>();
    /** 活跃流式轮次：会话 id → 输出 sink（会话 agent 把子 agent 的过程汇报转成 narration 帧推给界面） */
    private final Map<String, ActiveStream> activeStreams = new ConcurrentHashMap<>();
    /** 会话工作态：rootSessionId → 最近的过程汇报（有界；"会话 agent 知道在做什么"） */
    private final Map<String, java.util.Deque<TLMsg>> sessionReports = new ConcurrentHashMap<>();
    private static final int SESSION_REPORTS_MAX = 100;

    private static final class ActiveStream {
        final StreamSink sink;
        final String roundId;
        final String owner;

        ActiveStream(StreamSink sink, String roundId, String owner) {
            this.sink = sink;
            this.roundId = roundId == null ? "" : roundId;
            this.owner = owner == null ? "" : owner;
        }
    }

    /** 是否走意图缓存（TLIntentCacheProvider）。带审批门禁工具的 agent 配置 intentCache=false，
     *  防止被拒/危险操作的轮次被学习并在重复请求时命中缓存 */
    protected boolean intentCacheEnabled = true;

    /** 默认maxTokens */
    protected int defaultMaxTokens = 4096;

    /** 记忆召回默认条数（contains 粗筛后注入上下文，LLM 自行判断相关性） */
    protected int defaultMemoryTopK = 50;
    /** 单条记忆注入最大字符数（0=不限）：旧答案全文（诗/报告）会挤占上下文并盖过当前任务 */
    protected int memoryEntryMaxChars = 600;
    /** 记忆块总字符上限（0=不限） */
    protected int memoryMaxChars = 4000;
    /** 召回时过滤"工作流暂停等待人工批准"这类悬挂状态摘要（旧回合未决审批，易被当成本轮任务） */
    protected boolean memoryFilterPaused = true;

    /** 组装视图大小：发送给 LLM 的 context 原始消息条数（摘要 coverSeq 衔接后取尾部） */
    protected int contextViewSize = 40;

    /** 收尾门禁：本轮 todo 清单仍有 pending/in_progress 时提醒模型继续（默认开） */
    protected boolean todoGateEnabled = true;
    /** 同一轮最多强制续跑次数（0=关闭），防止模型反复空转 */
    protected int todoGateMaxRetries = 2;
    /** 清单门（mid-loop stale todo gate，借鉴龙小智 todo-gate）：自上次 todo 更新后做满 N 次操作提醒、
     *  连续 M 步提醒不理拒绝整步、每轮最多拒 K 次后重置放行；todoStaleEvery<=0 关闭。 */
    protected int todoStaleEvery = 6;
    protected int todoStaleReminds = 3;
    protected int todoStaleMaxRefusals = 3;
    /** 不计数/不拦截的工具（逗号分隔，functionName contains 匹配，大小写不敏感） */
    protected String todoStaleSkipTools = "todo,request_clarification";
    /** 输出长度截断（finish_reason=length/incomplete）自动续写拼接（节点/子代理开启；主控默认关） */
    protected boolean autoContinueOnLength = false;
    protected int continueOnLengthMax = 1;
    /** 收敛门禁：相同 tool+args+result 连续重复 → 先提醒、再 no_progress 收尾 */
    protected boolean convergenceGateEnabled = true;
    protected int convergenceRepeatThreshold = 3;
    /** 0 = 只提醒不硬停 */
    protected int convergenceMaxRepeats = 5;
    /** 工具参数连续 schema 失败预算 */
    protected boolean schemaFailureGateEnabled = true;
    protected int schemaFailureWarnThreshold = 2;
    /** 0 = 只提醒不硬停 */
    protected int schemaFailureMax = 3;

    /** 轮次级指标（进程内累计，重启清零） */
    private final TLAgentMetrics turnMetrics = new TLAgentMetrics();

    /** 发送视图 token 预算（0=不限制）。消息按条数裁剪不按体量，超大单条/恢复巨量历史会超模型
     *  上下文 → 400 "maximum context length"；buildSendList 据此做发送视图级裁剪（不落 context）。
     *  默认 1048576（DeepSeek 1M），小上下文模型按 agent <params> contextTokenLimit 调小。 */
    protected long contextTokenLimit = 1048576L;

    // ======================== 推理/思考链 (ReAct) ========================

    /** 推理模式：off | prompt | native | auto */
    protected String reasoningMode = "off";
    /** 推理内容是否暴露给调用方（capture 后仍可控制可见性） */
    protected boolean reasoningVisible = true;
    /** Claude Extended Thinking token 预算（仅 native 模式生效） */
    protected int thinkingBudget = 4000;

    // ======================== Agent管理（主控模式） ========================

    /**
     * 会话级 token 累计（sessionId → {prompt, completion, total}）。
     * agent 自身维护的一份，与 agentMonitor 的进程级/会话级统计独立。
     * <p><b>已知取舍</b>：本 map 以 sessionId 为键且从不删除——每个聊过天的会话永久留一条
     * （约 100 字节：三个 long）。同类 map 里 {@code chatThreads} 等 9 个都在终态清理里 remove，
     * 只有本 map 与 {@code cancelFlags} 没有。按当前规模（万级会话 ≈ 2MB）接受不处理；
     * 若将来单进程要服务百万级会话，再按 agentMonitor.evictOldest 的思路加界。</p>
     */
    private final Map<String, long[]> sessionTokenUsage = new ConcurrentHashMap<>();

    /**
     * 会话级取消标志（sessionId → cancelled）：/stop 置 true，chat 循环协作式退出。
     * 本 map 同样从不删除（见上面 sessionTokenUsage 的取舍说明）——一条 AtomicBoolean
     * 约 80 字节，万级会话无感；百万级会话时再按 evictOldest 的思路加界。
     */
    private final Map<String, java.util.concurrent.atomic.AtomicBoolean> cancelFlags = new ConcurrentHashMap<>();

    /** 会话级 worker 线程：sessionId → 执行 doChat 的线程；stopChat 用于 interrupt + 定位其派生进程 */
    private final Map<String, Thread> chatThreads = new ConcurrentHashMap<>();

    /** 当前 chat 的 userId（供 sessionUpdated 等消息传给 SessionManager，实现用户隔离） */
    private final ThreadLocal<String> currentChatUserId = new ThreadLocal<>();

    /** 会话 → 本轮流句柄（同一会话互斥，一次只有一个活跃流）。回调线程据此转发/唤醒。 */
    private final Map<String, StreamHandle> streamHandles = new ConcurrentHashMap<>();

    /**
     * 会话运行轮次计数（doChat + chatStream 统一登记；0=空闲）。多会话并行/后台任务注入排队的基础。
     * 与 sessionRoundLocks 配合：计数变更与"空闲判定+注入写 context"在同一把会话锁内，防 saveContextHistory
     * 的 REPLACE 语义互相覆盖。计数归零即从 map 移除；锁对象在轮末归零（sessionRoundEnd）/clearSessionRuntime/
     * purgeSessionRuntime 持锁并确认无其他使用者后清理（清理在表锁内校验 users<=1，有等待者时保留）。
     */
    private final Map<String, java.util.concurrent.atomic.AtomicInteger> sessionRunCounts = new ConcurrentHashMap<>();
    /**
     * 会话级互斥锁（轮次开始/结束 vs 注入写入互斥；空闲清理见 clear/purgeSessionRuntime）。
     * 条目带使用计数：acquire 在表锁内登记使用者在先，清理仅当没有其他使用者/等待者（users<=1）
     * 才摘除，避免"线程已拿到旧锁对象、清理摘掉 map 条目、新线程建新锁"的双锁竞态。
     */
    private static final class SessionLockEntry {
        final Object monitor = new Object();
        int users;
    }
    private final Map<String, Object> sessionRoundLocks = new ConcurrentHashMap<>();
    /** 会话锁获取/释放/摘除的表级锁（短临界区，不包裹业务逻辑） */
    private final Object sessionLockTable = new Object();
    /** 待注入父会话的任务结果（父会话忙时排队，轮末 flush）；key=父会话 sessionId */
    private final Map<String, List<TLMsg>> pendingTaskInjections = new ConcurrentHashMap<>();

    /** 轮内插话队列：ChatTurn 安全点取走；轮末未消费留到下一轮。 */
    private static final int STEER_QUEUE_MAX = 20;
    private static final int STEER_TEXT_MAX = 8000;
    private final Map<String, List<SteerMessage>> pendingSteering = new ConcurrentHashMap<>();

    /**
     * 异步工具事件队列（{@link TLAgentEvent}）：后台工具/技能把进展/终态事件发到本 agent 实例，
     * 按会话排队；本会话的运行中 ChatTurn 在安全点/等待循环取走并注入历史。
     * 队列读写与等待唤醒统一由 {@link #agentEventLock} 保护。
     */
    private static final int AGENT_EVENT_QUEUE_MAX = 200;
    private final Map<String, List<TLAgentEvent.Event>> pendingAgentEvents = new ConcurrentHashMap<>();
    private final Object agentEventLock = new Object();
    /** 插话 steerId 唯一序号（防同毫秒重复） */
    private final java.util.concurrent.atomic.AtomicLong steerSeq =
            new java.util.concurrent.atomic.AtomicLong();

    /** 注入轮 roundId 唯一序号（防同毫秒两条互相覆盖） */
    private final java.util.concurrent.atomic.AtomicLong injectSeq = new java.util.concurrent.atomic.AtomicLong();

    /** 获取会话锁条目：在表锁内登记使用者（先登记后等 monitor，清理方看到 users>1 不会摘锁） */
    private SessionLockEntry acquireSessionLock(String sessionId) {
        synchronized (sessionLockTable) {
            Object cur = sessionRoundLocks.get(sessionId);
            SessionLockEntry e;
            if (cur instanceof SessionLockEntry) {
                e = (SessionLockEntry) cur;
            } else {
                // 兼容外部/测试直接往 map 里放的占位对象：替换为受管锁条目
                e = new SessionLockEntry();
                sessionRoundLocks.put(sessionId, e);
            }
            e.users++;
            return e;
        }
    }

    private void releaseSessionLock(String sessionId, SessionLockEntry e) {
        synchronized (sessionLockTable) {
            if (e.users > 0) e.users--;
        }
    }

    /** 持 e.monitor 且确认空闲后尝试摘除：仍有等待者/使用者（users>1）时保留，避免出现两把锁 */
    private void removeSessionLockIfUnused(String sessionId, SessionLockEntry e) {
        synchronized (sessionLockTable) {
            if (e.users <= 1)   // 只剩当前持有者
                sessionRoundLocks.remove(sessionId, e);
        }
    }

    /** 当前会话是否仍有活着的 worker 线程（仅看 chatThreads 登记的线程） */
    private boolean hasActiveChatThread(String sessionId) {
        Thread t = chatThreads.get(sessionId);
        return t != null && t.isAlive();
    }

    /** 轮次开始：计数 +1（持锁——与注入的"空闲判定+写入"原子化） */
    private void sessionRoundBegin(String sessionId) {
        SessionLockEntry e = acquireSessionLock(sessionId);
        try {
            synchronized (e.monitor) {
                sessionRunCounts.computeIfAbsent(sessionId,
                        k -> new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet();
            }
        } finally {
            releaseSessionLock(sessionId, e);
        }
    }

    /**
     * 轮次结束：计数 -1；归零时 flush 待注入的任务结果（仍持锁——与注入写入互斥，防 REPLACE 覆盖）。
     * 已知限制：同会话并发两条流属"上层已防"的假设（webui 按 user:session 加锁）；若被击穿，
     * 该会话的 per-session 状态（roundId/forwardMap 等）本就会错乱，计数残留偏大（fail-safe 方向）。
     */
    private void sessionRoundEnd(String sessionId) {
        SessionLockEntry e = acquireSessionLock(sessionId);
        try {
            synchronized (e.monitor) {
                java.util.concurrent.atomic.AtomicInteger c = sessionRunCounts.get(sessionId);
                if (c != null && c.decrementAndGet() <= 0) {
                    sessionRunCounts.remove(sessionId);
                }
                // 只在真正归零时 flush：count>0 说明同会话还有在跑轮次（上层已防，但这里保持 fail-safe）
                if (getSessionRunCount(sessionId) == 0) {
                    flushPendingInjections(sessionId);
                    // 2026-12-31 审计1231-3 N6：空闲且无其他使用者时摘除会话锁条目——旧实现只在
                    // 删会话/删用户清，普通轮次结束后每会话留一个小对象长期累积（users 协议保证
                    // 有其他使用者/等待者时不摘除，不产生双锁竞态）
                    removeSessionLockIfUnused(sessionId, e);
                }
            }
        } finally {
            releaseSessionLock(sessionId, e);
        }
    }

    /** 轮末 flush 待注入结果（调用方须持 sessionLock）；返回是否有注入发生 */
    private boolean flushPendingInjections(String sessionId) {
        List<TLMsg> queued = pendingTaskInjections.remove(sessionId);
        if (queued == null || queued.isEmpty()) return false;
        for (TLMsg item : queued) doInjectTaskResult(sessionId, item);
        return true;
    }

    /**
     * 后台任务结果注入（任务模块终态调用）：父会话空闲 → 立即写入 context；
     * 忙 → 入队，轮末由 sessionRoundEnd 自动 flush。
     * 消息 role=user 系统通知包装（与"（上一操作已被拒绝：…）"注入风格一致），后续 LLM 轮次可见。
     *
     * 锁语义：持会话锁做"空闲判定 + 写入"——与 sessionRoundBegin 互斥，保证新轮开始时
     * 一定看得到已注入的消息；写入内含 putMsg（context/sessionManager），锁序单向（本文件不回调），无环。
     */
    protected TLMsg injectTaskResult(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID,
                String.valueOf(msg.getSystemParam(AI_P_SESSIONID, "")));
        if (sessionId.isEmpty())
            return createMsg().setParam(RESULT, false).setParam("error", "missing sessionId");
        TLMsg item = createMsg()
                .setParam("taskId", msg.getStringParam("taskId", ""))
                .setParam("name", msg.getStringParam("name", msg.getStringParam("taskId", "")))
                .setParam("text", msg.getStringParam("text", ""))
                .setParam("userId", msg.getStringParam(AI_P_USERID, "default"));
        SessionLockEntry e = acquireSessionLock(sessionId);
        try {
            synchronized (e.monitor) {
                if (getSessionRunCount(sessionId) == 0) {
                    doInjectTaskResult(sessionId, item);
                    return createMsg().setParam(RESULT, true).setParam("injected", true);
                }
                // 所有增删都在会话锁内，无须 COW；每会话上限 50，超限丢最旧
                List<TLMsg> q = pendingTaskInjections.computeIfAbsent(sessionId, k -> new ArrayList<>());
                if (q.size() >= 50) {
                    q.remove(0);
                    putLog("注入队列超限，丢弃最旧一条: sessionId=" + sessionId, LogLevel.WARN);
                }
                q.add(item);
                return createMsg().setParam(RESULT, true).setParam("queued", true);
            }
        } finally {
            releaseSessionLock(sessionId, e);
        }
    }

    /** 真正写入：追加 context + 持久化（调用方须持 sessionLock） */
    private void doInjectTaskResult(String sessionId, TLMsg item) {
        try {
            String taskName = item.getStringParam("name", item.getStringParam("taskId", ""));
            String wrapped = "【后台任务·" + taskName + "】已完成，结果如下：\n"
                    + item.getStringParam("text", "");
            TLConversationHistory entry =
                    new TLConversationHistory(TLConversationHistory.Role.user, wrapped);
            List<TLConversationHistory> history = getContextHistory(sessionId);
            history.add(entry);
            saveContextHistory(sessionId, history);
            String roundId = "taskinject_" + System.currentTimeMillis() + "_" + injectSeq.incrementAndGet();
            notifySessionManager(createMsg()
                    .setAction("sessionUpdated")
                    .setParam("sessionId", sessionId)
                    .setParam(AI_P_USERID, item.getStringParam("userId", "default"))
                    .setParam("agentName", name)
                    .setParam("roundId", roundId)
                    .setParam("messages", new ArrayList<>(List.of(entry)))
                    .setParam("userMessage", wrapped));
            // 同 roundId 立即标记 completed：注入轮不是断点，防止下次登录/恢复弹假 checkpoint 告警
            notifySessionManager(createMsg()
                    .setAction("chatFinished")
                    .setParam("sessionId", sessionId)
                    .setParam(AI_P_USERID, item.getStringParam("userId", "default"))
                    .setParam("agentName", name)
                    .setParam("roundId", roundId)
                    .setParam("messages", new ArrayList<>(List.of(entry)))
                    .setParam("userMessage", wrapped));
            putLog("Injected task result into session " + sessionId
                    + " taskId=" + item.getStringParam("taskId", ""), LogLevel.DEBUG);
        } catch (Exception e) {
            putLog("注入任务结果失败: " + e, LogLevel.WARN);
        }
    }

    /**
     * 轮内插话：会话运行中才接受，入队等 ChatTurn 在安全点注入；空闲返回 not_running。
     * 队列与 runCount 判定同锁，避免"刚入队轮已结束"的可见性缝隙（即便漏检，消息也在下一轮生效）。
     */
    protected TLMsg steerChat(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID,
                String.valueOf(msg.getSystemParam(AI_P_SESSIONID, "")));
        String text = msg.getStringParam("steerText", "");
        if (sessionId.isEmpty())
            return createMsg().setParam(RESULT, false).setParam("errorCode", "missing_session")
                    .setParam("error", "missing sessionId");
        if (text == null || text.trim().isEmpty())
            return createMsg().setParam(RESULT, false).setParam("errorCode", "empty_message")
                    .setParam("error", "插话内容不能为空");
        if (text.length() > STEER_TEXT_MAX)
            return createMsg().setParam(RESULT, false).setParam("errorCode", "too_long")
                    .setParam("error", "插话内容过长（上限 " + STEER_TEXT_MAX + " 字）");
        String steerId = "steer_" + System.currentTimeMillis() + "_" + steerSeq.incrementAndGet();
        SteerMessage item = new SteerMessage(steerId, text.trim(),
                msg.getStringParam(AI_P_USERID, "default"),
                msg.getStringParam("loginId", ""));
        SessionLockEntry steerLock = acquireSessionLock(sessionId);
        try {
            synchronized (steerLock.monitor) {
                if (getSessionRunCount(sessionId) == 0)
                    return createMsg().setParam(RESULT, true).setParam("accepted", false)
                            .setParam("errorCode", "not_running");
                List<SteerMessage> q = pendingSteering.computeIfAbsent(sessionId, k -> new ArrayList<>());
                if (q.size() >= STEER_QUEUE_MAX) {
                    q.remove(0);
                    putLog("插话队列超限，丢弃最旧一条: sessionId=" + sessionId, LogLevel.WARN);
                }
                q.add(item);
            }
        } finally {
            releaseSessionLock(sessionId, steerLock);
        }
        putLog("Steering queued: sessionId=" + sessionId + " steerId=" + steerId, LogLevel.INFO);
        return createMsg().setParam(RESULT, true).setParam("accepted", true).setParam("steerId", steerId);
    }

    /** ChatTurn 安全点取走全部插话（持会话锁，与 runCount 变更互斥）。 */
    List<SteerMessage> drainSteering(String sessionId) {
        SessionLockEntry e = acquireSessionLock(sessionId);
        try {
            synchronized (e.monitor) {
                List<SteerMessage> q = pendingSteering.remove(sessionId);
                return q == null ? new ArrayList<>() : q;
            }
        } finally {
            releaseSessionLock(sessionId, e);
        }
    }

    /** 本会话在跑几轮（0=空闲；供 /sessions running、注入判定） */
    public int getSessionRunCount(String sessionId) {
        java.util.concurrent.atomic.AtomicInteger c = sessionRunCounts.get(sessionId);
        return c == null ? 0 : Math.max(0, c.get());
    }

    // ======================== 异步工具事件队列（TLAgentEvent） ========================

    /**
     * 接收异步工具事件（后台工具/技能发到本 agent 实例的 {@link TLAgentEvent#ACTION} 消息）。
     * 入队并唤醒等待中的 ChatTurn；队列按会话上限 {@link #AGENT_EVENT_QUEUE_MAX}，超限丢最旧。
     */
    protected TLMsg handleAgentEvent(Object fromWho, TLMsg msg) {
        try {
            TLAgentEvent.Event evt = TLAgentEvent.parse(msg);
            if (evt == null)
                return createMsg().setParam(RESULT, false).setParam("error", "invalid agentEvent");
            String sid = TLMsgUtils.getSystemParamNonEmpty(msg, AI_P_SESSIONID, null);
            if (sid == null) sid = msg.getStringParam(AI_P_SESSIONID, "");
            if (sid == null || sid.trim().isEmpty())
                return createMsg().setParam(RESULT, false).setParam("error", "missing sessionId");
            sid = sid.trim();
            // N-06：归属/活动校验——只接收"本会话正在运行中轮次"的事件（与过程汇报路由同样口径），
            // 空闲/已结束会话（含暂停恢复后的迟到/泄漏事件）拒收并留痕，防任意模块向任意会话注入历史
            String rootSid = TLMsgUtils.getSystemParamNonEmpty(msg, "rootSessionId", sid);
            if (rootSid == null || rootSid.trim().isEmpty()) rootSid = sid;
            String rid = TLMsgUtils.getSystemParamNonEmpty(msg, AI_P_ROUNDID, "");
            boolean activeTurn = getSessionRunCount(sid) > 0
                    || (rid != null && !rid.isEmpty()
                        && reportRoutes.containsKey(reportRouteKey(rootSid.trim(), rid.trim())));
            if (!activeTurn) {
                putLog("异步事件被拒收（会话无运行中轮次）: sessionId=" + sid + " roundId=" + rid
                        + " handle=" + evt.handle + " kind=" + evt.kind, LogLevel.WARN);
                return createMsg().setParam(RESULT, false)
                        .setParam("error", "session_not_running");
            }
            synchronized (agentEventLock) {
                List<TLAgentEvent.Event> q = pendingAgentEvents.computeIfAbsent(sid, k -> new ArrayList<>());
                if (q.size() >= AGENT_EVENT_QUEUE_MAX) {
                    // N-05：淘汰优先丢非终态进展事件，保留终态；全为终态才丢最旧并打 ERROR
                    int victim = -1;
                    for (int i = 0; i < q.size(); i++) {
                        TLAgentEvent.Event old = q.get(i);
                        if (old != null && !old.terminal) { victim = i; break; }
                    }
                    if (victim >= 0) {
                        TLAgentEvent.Event dropped = q.remove(victim);
                        putLog("异步事件队列超限，丢弃最旧进展事件: sessionId=" + sid
                                + " handle=" + (dropped == null ? "" : dropped.handle), LogLevel.WARN);
                    } else {
                        TLAgentEvent.Event dropped = q.remove(0);
                        putLog("异步事件队列超限且全为终态事件，被迫丢弃终态: sessionId=" + sid
                                + " handle=" + (dropped == null ? "" : dropped.handle), LogLevel.ERROR);
                    }
                }
                q.add(evt);
                agentEventLock.notifyAll();
            }
            putLog("Agent event queued: sessionId=" + sid + " handle=" + evt.handle
                    + " kind=" + evt.kind + " terminal=" + evt.terminal, LogLevel.DEBUG);
            return createMsg().setParam(RESULT, true).setParam("accepted", true);
        } catch (Throwable t) {
            try { putLog("handleAgentEvent failed: " + t, LogLevel.WARN); } catch (Throwable ignored) { }
            return createMsg().setParam(RESULT, false).setParam("error", "agentEvent error");
        }
    }

    /** 取走本会话当前排队的全部异步事件（非阻塞；无则空列表）。 */
    List<TLAgentEvent.Event> drainAgentEvents(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return new ArrayList<>();
        synchronized (agentEventLock) {
            List<TLAgentEvent.Event> q = pendingAgentEvents.remove(sessionId);
            return q == null ? new ArrayList<>() : q;
        }
    }

    /**
     * 等待本会话出现异步事件（带超时切片）。调用方交替检查取消/超时后再调用。
     * @return true=队列已有事件
     */
    boolean awaitAgentEvent(String sessionId, long timeoutMs) throws InterruptedException {
        if (sessionId == null || sessionId.isEmpty()) return false;
        synchronized (agentEventLock) {
            List<TLAgentEvent.Event> q = pendingAgentEvents.get(sessionId);
            if (q != null && !q.isEmpty()) return true;
            long waitMs = timeoutMs > 0 ? timeoutMs : 100L;
            agentEventLock.wait(waitMs);
            q = pendingAgentEvents.get(sessionId);
            return q != null && !q.isEmpty();
        }
    }

    /** 丢弃指定 handle 的排队异步事件（轮次终态/取消后清理，防旧轮事件泄漏到后续轮）。 */
    void discardAgentEvents(String sessionId, Set<String> handles) {
        if (sessionId == null || sessionId.isEmpty() || handles == null || handles.isEmpty()) return;
        synchronized (agentEventLock) {
            List<TLAgentEvent.Event> q = pendingAgentEvents.get(sessionId);
            if (q == null) return;
            q.removeIf(e -> e != null && handles.contains(e.handle));
            if (q.isEmpty()) pendingAgentEvents.remove(sessionId, q);
        }
    }

    private boolean clearAgentEvents(String sessionId) {
        synchronized (agentEventLock) {
            return pendingAgentEvents.remove(sessionId) != null;
        }
    }

    // ======================== Session 管理 ========================

    /** 会话管理模块名（SessionManager），Agent 通过发消息报告会话状态 */
    protected String sessionManagerName = "sessionManager";
    /** SessionManager 缺失只告警一次，避免每个 checkpoint 刷屏 */
    private volatile boolean sessionManagerWarned = false;

    /** 是否启用会话通知（发 sessionUpdated/chatFinished/chatAborted 给 SessionManager） */
    protected boolean enableCheckpoint = false;

    /** 首轮完成后是否自动请 LLM 生成会话标题（配置 autoSessionTitle=false 关闭） */
    private boolean autoSessionTitle = true;


    /** 数据存储基础路径（供 context/memory 等使用） */
    protected String dataBasePath = "./data/";

    /** 清单最多列几条附件 */
    protected int manifestMaxEntries = 20;
    /** 发送视图保留最近 K 条带图消息 */
    protected int maxImagesInContext = 1;
    /** 单条消息最多接受几条附件 */
    protected int maxAttachmentsPerMessage = 10;

    /** 工具产图安全阀：false = 任何工具产图都不注入（判断权在技能，这里只是兜底全禁） */
    protected boolean feedToolImages = true;
    /** 技能输出 JSON 里的表态键：值为 true 才投喂 */
    protected String imageDeclareKey = "image_for_model";
    /** 图数据 key 白名单：以 _path 结尾的按路径引用，其余按 base64 正文 */
    protected List<String> imageDataKeys =
            new ArrayList<>(Arrays.asList("screenshot_base64", "image_base64", "image_path"));
    /** 超过此 KB 数的输出不做图片解析 */
    protected int maxParseKB = 8192;

    /** JSON 序列化（复用 Gson，aiagent 已依赖） */
    protected com.google.gson.Gson gson;

    /** Phase 1：附件领域（归一化/清单/图片/白名单）与工具结果写入 */
    private final AttachmentPipeline attachments = new AttachmentPipeline(this);
    private final ToolResultAppender toolResultAppender = new ToolResultAppender(attachments);

    // ======================== 编排上下文 ========================

    /** 一轮聊天的编排上下文：跨阶段状态集中存放；回调线程不直接访问。 */
    private static final class ChatRunContext {
        final Object fromWho;
        final TLMsg msg;
        final String sessionId;
        final String rootSid;
        final String roundId;
        final String userId;
        String userMessage;   // prepareChat 会前置配置的 task 指令

        String model;
        double temperature;
        int maxTokens;
        String reasoningMode;
        boolean reasoningVisible;

        boolean resume;
        boolean resumedFromCheckpoint;
        boolean noHistory;

        List<TLConversationHistory> history;
        int msgStartIdx;
        /**
         * resume 时状态轮（待批/检查点）在 loadSession 里的已有消息块。
         * 落盘时作为本轮前缀（原轮消息 + 新增量）：同 roundId 写入是 last-wins，
         * 只写新增量会把原轮 messages 覆盖成"恢复后的部分"。
         */
        List<TLConversationHistory> resumeRoundMessages;
        String memoryContext;
        List<TLFunctionDefinition> toolDefs;
        /** 本轮标准输入信封（agentInput 归一化结果）；旧 userMessage 路径也归一化一份供内部使用 */
        Map<String, Object> agentInput;

        // 生命周期标志：cleanup 只清理本上下文真正建立过的资源
        boolean lockAcquired;
        boolean monitorRegistered;
        boolean roundBegan;
        java.util.concurrent.atomic.AtomicBoolean cancelled;

        // 流式（Task 4 使用；非流式路径为 NullStreamSink）
        final StreamSink sink;
        final boolean preBegan;   // true = 入口已同步 sessionRoundBegin，prepareChat 不得重复 begin
        boolean streamFinished;
        boolean finalAnswerStreamed;

        // 预处理提前返回
        TLMsg terminalResult;
        boolean terminalAsFinal;

        // 过程汇报路由（TLAgentReport）：newContext 按入口消息 systemArgs 计算后写入
        String reportTo = "";
        String agentPath = "";
        int reportDepth = 0;
        String selfEndpoint = "";

        boolean cancelled() {
            return cancelled != null && cancelled.get();
        }

        ChatRunContext(Object fromWho, TLMsg msg, String sessionId, String rootSid,
                       String roundId, StreamSink sink, boolean preBegan) {
            this.fromWho = fromWho;
            this.msg = msg;
            this.sessionId = sessionId;
            this.rootSid = rootSid;
            this.roundId = roundId;
            this.userId = TLMsgUtils.getSystemParamNonEmpty(msg, "userId", sessionId);
            this.userMessage = msg.getStringParam(AI_P_USERMESSAGE, "");
            this.sink = sink;
            this.preBegan = preBegan;
            this.roundBegan = preBegan;
        }
    }


    /** 把流事件转发给最终调用方：私有实例优先，否则按名投递。 */
    private final class ForwardStreamSink implements StreamSink {
        private final IObject forwardInstance;
        private final String resultFor;
        private final String resultAction;
        private final String sessionId;
        /** 帧必须自带 userId：webui 按 userId+sessionId 找 SSE 通道，不能依赖 sessionOwner 旁路状态 */
        private final String userId;
        /**
         * UI 实际收到的流式文本（chunk 累积）。不能依赖 Provider 的 done 消息是否带完整响应。
         * 前提：onChunk 之间串行（SSE 是串行字节流，Provider 在同一回调线程顺序 putMsg）；
         * 所有 onChunk 完成 → handle.complete → latch → worker 才读 buffer/发 onDone（happens-before）。
         * StringBuffer 只保证单次 append 原子，不保证跨 chunk 的 forward/append 顺序；
         * 若未来 Provider 改成并发回调，需把 forward + append 包进 synchronized(this)。
         */
        private final StringBuffer streamedBuffer = new StringBuffer();
        /** 本轮结构化文件报告（由 ChatTurn 在收尾时提供，随 done 帧带给前端） */
        private java.util.List<String> turnFiles;
        private java.util.List<String> turnDeletedFiles;

        ForwardStreamSink(IObject forwardInstance, String resultFor,
                          String resultAction, String sessionId, String userId) {
            this.forwardInstance = forwardInstance;
            this.resultFor = resultFor;
            this.resultAction = resultAction;
            this.sessionId = sessionId;
            this.userId = userId;
        }

        /**
         * @return true = putMsg 调用未抛异常（目标模块内部静默失败无法感知；
         *         那种情况下 UI 已不可用，补发也无意义）
         */
        private boolean forward(TLMsg evt) {
            evt.setAction(resultAction);
            // 流式 UI 目标不可达属于可降级场景：静默丢弃，不能让 putMsg 关停整个应用
            evt.setSystemParam(IGNOREMODULEISNULL, true);
            if (userId != null && !userId.isEmpty()) {
                evt.setParam(AI_P_USERID, userId);
            }
            try {
                if (forwardInstance != null) putMsg(forwardInstance, evt);
                else putMsg(resultFor, evt);
                return true;
            } catch (Throwable t) {
                // UI 目标/路由异常不能杀死流式回调线程，更不能冒泡进框架异常链。
                // 用 System.err：putLog 本身走 putMsg，出错路径上再调用它可能二次抛。
                System.err.println("[ForwardStreamSink] forward failed: " + t);
                return false;
            }
        }

        @Override
        public String collectedText() {
            return streamedBuffer.toString();
        }

        public void onChunk(String text) {
            if (text == null || text.isEmpty()) return;
            // 顺序依赖 onChunk 串行前提（见 streamedBuffer 注释）：forward 与 append 必须同序
            boolean delivered = forward(createMsg().setParam(AI_P_CHUNK, text)
                    .setParam(AI_P_SESSIONID, sessionId));
            // 只有 putMsg 未抛异常才计入"UI 已收到"；失败时不记，让 onFinalText 补发
            //（宁重复勿缺失——失败却记下来会让 UI 永久少一段）。
            if (delivered) {
                streamedBuffer.append(text);
            }
        }

        public void onToolEvent(String toolName, String output) {
            onToolEvent(toolName, null, output);
        }

        @Override
        public void onToolEvent(String toolName, String toolDisplayName, String output) {
            if (output == null) return;
            forward(createMsg().setParam("toolEvent", true)
                    .setParam("toolName", toolName != null ? toolName : "tool")
                    .setParam("toolDisplayName", toolDisplayName != null ? toolDisplayName : "")
                    .setParam("toolOutput", output)
                    .setParam(AI_P_SESSIONID, sessionId));
        }

        @Override
        public void onNarration(String text, boolean alreadyStreamed, int round) {
            if (text == null || text.isEmpty()) return;
            forward(createMsg().setParam(AI_P_NARRATION, text)
                    .setParam(AI_P_NARRATION_STREAMED, alreadyStreamed)
                    .setParam(AI_P_NARRATION_ROUND, round)
                    .setParam(AI_P_SESSIONID, sessionId));
            // 旁白已从 UI 气泡中"封印"出去：清空累积，避免将来工具轮也流式时
            // 终答前缀比较把旁白算进去、误发 AI_P_STREAMREPLACE。
            if (alreadyStreamed) streamedBuffer.setLength(0);
        }

        public void onFinalText(String answer, boolean alreadyStreamed) {
            if (answer == null || answer.isEmpty()) return;
            if (!alreadyStreamed) {
                forward(createMsg().setParam(AI_P_CHUNK, answer)
                        .setParam(AI_P_SESSIONID, sessionId));
                return;
            }
            // 用自身累积，而不是 Provider done 消息里的正文：
            // 流式终答的增量判断应该以"UI 到底收到了什么"为准。
            String seen = streamedBuffer.toString();
            if (answer.startsWith(seen)) {
                if (answer.length() == seen.length()) return;
                forward(createMsg().setParam(AI_P_CHUNK, answer.substring(seen.length()))
                        .setParam(AI_P_SESSIONID, sessionId));
                return;
            }
            // guardOutput 替换/截断/追加导致前缀关系不成立：
            // 不能按长度差做增量（会静默丢弃净化文本），发 replace 让 UI 用净化后的全文替换。
            forward(createMsg().setParam(AI_P_STREAMREPLACE, answer)
                    .setParam(AI_P_SESSIONID, sessionId));
        }

        @Override
        public void onTurnFiles(java.util.List<String> files, java.util.List<String> deletedFiles) {
            this.turnFiles = files;
            this.turnDeletedFiles = deletedFiles;
        }

        public void onDone() {
            TLMsg doneMsg = createMsg().setParam(AI_P_STREAMDONE, true)
                    .setParam(AI_P_SESSIONID, sessionId);
            if (turnFiles != null) doneMsg.setParam(AI_P_TURN_FILES, turnFiles);
            if (turnDeletedFiles != null) doneMsg.setParam(AI_P_TURN_DELETED_FILES, turnDeletedFiles);
            forward(doneMsg);
        }

        public void onError(String message) {
            forward(createMsg().setParam(AI_P_STREAMERROR, message)
                    .setParam(AI_P_SESSIONID, sessionId));
        }
    }

    // ======================== 构造函数 ========================

    public TLAiAgent() {
        super();
    }

    public TLAiAgent(String name) {
        super(name);
    }

    public TLAiAgent(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }

    // ======================== 生命周期 ========================

    @Override
    protected Object setConfig() {
        myConfig config = new myConfig(configFile, moduleFactory.getConfigDir());
        mconfig = config;
        super.setConfig();
        // super.setConfig() 可能会用 TLModuleConfig 覆盖 mconfig（自动配置），
        // 如果没配 configFile 且 autoConfig 失败，mconfig 会是 null/TLModuleConfig。
        // 这里始终从我们自己的 myConfig 取 providers（可能为空，但不会崩）。
        // skills/agents/msgTools 段由私有 toolManager 自行解析（同款解析类），agent 不存
        providersConfig = config.getProviders();
        return config;
    }

    /**
     * 将一组配置注入 modulesClass 和 modulesParams，供 getMyModule 自动使用。
     * @param configs  配置 map（name → 属性）
     * @param namespace Agent 命名空间（仅 memoryStores 需要）
     * @param isMemory 是否为 memoryStores（需要注入 namespace）
     */
    private void injectConfigs(HashMap<String, HashMap<String, String>> configs,
                               String namespace, boolean isMemory) {
        if (configs == null) return;
        for (String name : configs.keySet()) {
            HashMap<String, String> cfg = configs.get(name);
            if (isMemory && namespace != null && !namespace.isEmpty()) {
                cfg.putIfAbsent("agentNamespace", namespace);
            }
            modulesClass.putIfAbsent(name, cfg);
            modulesParams.putIfAbsent(name, cfg);
        }
    }

    /** 工厂 commonParams 中的控制中心名；未配置为 null（启动时解析一次） */
    private String controlCenterName;

    @Override
    protected void setModuleParams() {
        if (params != null) {
            controlCenterName = getParamNonEmpty(CONTROLCENTER_NAME);
            defaultLlmProvider = getParamNonEmpty("defaultLlmProvider", defaultLlmProvider);
            defaultMemoryStore = getParamNonEmpty("defaultMemoryStore", defaultMemoryStore);
            contextModuleName = getParamNonEmpty("contextModuleName", contextModuleName);
            approvalModuleName = getParamNonEmpty("approvalModule", approvalModuleName);
            String tmClass = getParamNonEmpty("toolManagerClass", getParamNonEmpty("toolManager", toolManagerClass));
            if (tmClass != null) toolManagerClass = tmClass;
            if (params.get(BORROW_PUBLIC_TOOLS) != null)
                borrowPublicTools = TLDataUtils.parseBoolean(params.get(BORROW_PUBLIC_TOOLS), true);
            String pubReg = getParamNonEmpty(PUBLIC_TOOL_REGISTRY);
            if (pubReg != null) publicToolRegistryName = pubReg;
            agentDescription = getParamNonEmpty("description", agentDescription);
            agentMdPath = getParamNonEmpty("agentMd", agentMdPath);
            if (params.get("maxToolCallIterations") != null) {
                try {
                    int v = Integer.parseInt(params.get("maxToolCallIterations").trim());
                    // 0/负数会让 ChatTurn 的 while 一次都不进，直接返回"已达上限 0"；
                    // 视为配置错误，保留默认值并留痕。
                    if (v > 0)
                        maxToolCallIterations = v;
                    else
                        putLog("maxToolCallIterations must be > 0, keep default "
                                + maxToolCallIterations + " (got " + v + ")", LogLevel.WARN);
                } catch (NumberFormatException ignored) {
                }
            }
            if (params.get("maxTurnTokens") != null) {
                try {
                    long v = Long.parseLong(params.get("maxTurnTokens").trim());
                    if (v >= 0) maxTurnTokens = v;
                } catch (NumberFormatException ignored) {}
            }
            if (params.get("invalidArgsMax") != null) {
                try {
                    int v = Integer.parseInt(params.get("invalidArgsMax").trim());
                    if (v >= 0) invalidArgsMax = v;
                } catch (NumberFormatException ignored) {}
            }
            if (params.get("asyncWaitTimeoutMs") != null) {
                try {
                    long v = Long.parseLong(params.get("asyncWaitTimeoutMs").trim());
                    if (v >= 0) asyncWaitTimeoutMs = v;
                } catch (NumberFormatException ignored) {}
            }
            defaultSkillPackageName = getParamNonEmpty("defaultSkillPackageName", defaultSkillPackageName);
            defaultMemoryPackageName = getParamNonEmpty("defaultMemoryPackageName", defaultMemoryPackageName);
            defaultModel = getParamNonEmpty("defaultModel", defaultModel);
            if (params.get("noHistory") != null)
                noHistory = "true".equals(params.get("noHistory"));
            if (params.get("directOutput") != null)
                directOutput = "true".equals(params.get("directOutput"));
            String rm = getParamNonEmpty("resultMode");
            if (rm != null) {
                String v = rm.trim().toLowerCase(Locale.ROOT);
                if (RESULT_MODE_REQUIRED.equals(v) || RESULT_MODE_OPTIONAL.equals(v)
                        || RESULT_MODE_REPLY.equals(v)) {
                    resultMode = v;
                } else {
                    putLog("resultMode 配置无效（" + rm + "），回落 optional", LogLevel.WARN);
                }
            }
            if (params.get("submitResultMaxRetries") != null) {
                try {
                    int v = Integer.parseInt(params.get("submitResultMaxRetries").trim());
                    if (v >= 0) submitResultMaxRetries = v;
                } catch (NumberFormatException ignored) {}
            }
            submitResultDescription = getParamNonEmpty("submitResultDescription", submitResultDescription);
            submitResultSchema = getParamNonEmpty("submitResultSchema", submitResultSchema);
            submitResultHandler = getParamNonEmpty("submitResultHandler", submitResultHandler);
            autoDelegateTool = getParamNonEmpty("autoDelegateTool", autoDelegateTool);
            if (params.get("autoRecallMemory") != null)
                autoRecallMemory = TLDataUtils.parseBoolean(params.get("autoRecallMemory"), false);
            if (params.get("toolProgressToBus") != null)
                toolProgressToBus = "true".equals(params.get("toolProgressToBus"));
            if (params.get("reportSpeakMaxDepth") != null) {
                try {
                    int v = Integer.parseInt(params.get("reportSpeakMaxDepth").trim());
                    if (v >= 0) reportSpeakMaxDepth = v;
                } catch (NumberFormatException ignored) {}
            }
            if (params.get("intentCache") != null)
                intentCacheEnabled = "true".equals(params.get("intentCache"));
            if (params.get("defaultTemperature") != null) {
                try { defaultTemperature = Double.parseDouble(params.get("defaultTemperature")); }
                catch (NumberFormatException ignored) {}
            } else if (params.get("temperature") != null) {
                // temperature 别名（工作流 <modules> 条目等场景的常用写法）
                try { defaultTemperature = Double.parseDouble(params.get("temperature")); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("defaultMaxTokens") != null) {
                try { defaultMaxTokens = Integer.parseInt(params.get("defaultMaxTokens")); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("defaultMemoryTopK") != null) {
                try { defaultMemoryTopK = Integer.parseInt(params.get("defaultMemoryTopK")); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("memoryEntryMaxChars") != null) {
                try {
                    int v = Integer.parseInt(params.get("memoryEntryMaxChars").trim());
                    if (v >= 0) memoryEntryMaxChars = v;
                } catch (NumberFormatException ignored) {}
            }
            if (params.get("memoryMaxChars") != null) {
                try {
                    int v = Integer.parseInt(params.get("memoryMaxChars").trim());
                    if (v >= 0) memoryMaxChars = v;
                } catch (NumberFormatException ignored) {}
            }
            if (params.get("memoryFilterPaused") != null)
                memoryFilterPaused = Boolean.parseBoolean(params.get("memoryFilterPaused").trim());
            if (params.get("contextViewSize") != null) {
                try { contextViewSize = Integer.parseInt(params.get("contextViewSize")); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("convergenceGateEnabled") != null) {
                convergenceGateEnabled = Boolean.parseBoolean(params.get("convergenceGateEnabled"));
            }
            if (params.get("convergenceRepeatThreshold") != null) {
                try {
                    int v = Integer.parseInt(params.get("convergenceRepeatThreshold").trim());
                    if (v >= 2) convergenceRepeatThreshold = v;
                } catch (NumberFormatException ignored) {}
            }
            if (params.get("convergenceMaxRepeats") != null) {
                try {
                    int v = Integer.parseInt(params.get("convergenceMaxRepeats").trim());
                    if (v >= 0) convergenceMaxRepeats = v;
                } catch (NumberFormatException ignored) {}
            }
            if (convergenceMaxRepeats > 0 && convergenceMaxRepeats < convergenceRepeatThreshold)
                convergenceMaxRepeats = convergenceRepeatThreshold;
            if (params.get("schemaFailureGateEnabled") != null) {
                schemaFailureGateEnabled = Boolean.parseBoolean(params.get("schemaFailureGateEnabled"));
            }
            if (params.get("schemaFailureWarnThreshold") != null) {
                try {
                    int v = Integer.parseInt(params.get("schemaFailureWarnThreshold").trim());
                    if (v >= 1) schemaFailureWarnThreshold = v;
                } catch (NumberFormatException ignored) {}
            }
            if (params.get("schemaFailureMax") != null) {
                try {
                    int v = Integer.parseInt(params.get("schemaFailureMax").trim());
                    if (v >= 0) schemaFailureMax = v;
                } catch (NumberFormatException ignored) {}
            }
            if (schemaFailureMax > 0 && schemaFailureMax < schemaFailureWarnThreshold)
                schemaFailureMax = schemaFailureWarnThreshold;
            if (params.get("contextTokenLimit") != null) {
                try { contextTokenLimit = Long.parseLong(params.get("contextTokenLimit")); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("todoGateEnabled") != null)
                todoGateEnabled = !"false".equals(params.get("todoGateEnabled"));
            if (params.get("todoGateMaxRetries") != null) {
                try { todoGateMaxRetries = Integer.parseInt(params.get("todoGateMaxRetries").trim()); }
                catch (NumberFormatException ignored) {}
                if (todoGateMaxRetries < 0) todoGateMaxRetries = 0;
            }
            if (params.get("todoStaleEvery") != null) {
                try { todoStaleEvery = Integer.parseInt(params.get("todoStaleEvery").trim()); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("todoStaleReminds") != null) {
                try { todoStaleReminds = Math.max(0, Integer.parseInt(params.get("todoStaleReminds").trim())); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("todoStaleMaxRefusals") != null) {
                try { todoStaleMaxRefusals = Math.max(0, Integer.parseInt(params.get("todoStaleMaxRefusals").trim())); }
                catch (NumberFormatException ignored) {}
            }
            todoStaleSkipTools = getParamNonEmpty("todoStaleSkipTools", todoStaleSkipTools);
            if (params.get("autoContinueOnLength") != null) {
                String av = params.get("autoContinueOnLength").trim();
                autoContinueOnLength = "true".equalsIgnoreCase(av) || "1".equals(av);
            }
            if (params.get("continueOnLengthMax") != null) {
                try { continueOnLengthMax = Math.max(0, Integer.parseInt(params.get("continueOnLengthMax").trim())); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("enableCheckpoint") != null)
                enableCheckpoint = "true".equals(params.get("enableCheckpoint"));
            if (params.get("autoSessionTitle") != null)
                autoSessionTitle = !"false".equals(params.get("autoSessionTitle"));
            sessionManagerName = getParamNonEmpty("sessionManagerName", sessionManagerName);
            String dbPath = getParamNonEmpty("dataBasePath");
            if (dbPath != null)
                dataBasePath = dbPath;
            else {
                String legacyPath = getParamNonEmpty("sessionStorePath");
                if (legacyPath != null) dataBasePath = legacyPath; // 兼容旧配置
            }
            if (params.get("manifestMaxEntries") != null) {
                try { manifestMaxEntries = Integer.parseInt(params.get("manifestMaxEntries")); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("maxImagesInContext") != null) {
                try { maxImagesInContext = Integer.parseInt(params.get("maxImagesInContext")); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("maxAttachmentsPerMessage") != null) {
                try { maxAttachmentsPerMessage = Integer.parseInt(params.get("maxAttachmentsPerMessage")); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("feedToolImages") != null)
                feedToolImages = !"false".equals(params.get("feedToolImages"));
            imageDeclareKey = getParamNonEmpty("imageDeclareKey", imageDeclareKey);
            if (params.get("imageDataKeys") != null) {
                imageDataKeys = new ArrayList<>();
                for (String k : params.get("imageDataKeys").split(";"))
                    if (!k.trim().isEmpty()) imageDataKeys.add(k.trim());
            }
            if (params.get("maxParseKB") != null) {
                try { maxParseKB = Integer.parseInt(params.get("maxParseKB")); }
                catch (NumberFormatException ignored) {}
            }
            // 推理/思考链参数
            reasoningMode = getParamNonEmpty("reasoningMode", reasoningMode);
            if (params.get("reasoningVisible") != null)
                reasoningVisible = "true".equals(params.get("reasoningVisible"));
            if (params.get("thinkingBudget") != null) {
                try { thinkingBudget = Integer.parseInt(params.get("thinkingBudget")); }
                catch (NumberFormatException ignored) {}
            }
        }

        // 把 providers/agents/skills/memoryStores 注入 modulesClass + modulesParams
        // 必须放在 setModuleParams() 而非 setConfig()，因为 initProperty() 会覆盖
        // 没有配置文件时（mconfig 非 myConfig 实例）跳过——作为子模块从父级继承 provider 等
        if (mconfig instanceof myConfig) {
            myConfig config = (myConfig) mconfig;
            String namespace = getParamNonEmpty("agentNamespace");
            // skills/agents 归工具管理模块（toolManager）注入其自己的 modulesClass，
            // agent 只注入 providers 与 memoryStores
            injectConfigs(config.getProviders(), namespace, false);
            injectConfigs(config.getMemoryStores(), namespace, true);
        }

        // 自动加载本 Agent 的 md 文件（须在最后：依赖 contextModuleName 和 modulesParams 已就位）
        loadAgentMd();
        // XML systemMessage 配置注入 context 的 defaultSystemMessage（显式配置优先于 md 正文）
        injectConfigSystemMessage();
        // Phase 1：附件配置快照；AttachmentPipeline 只读自己的副本，后续调用不再回读父字段
        attachments.refreshConfig(manifestMaxEntries, maxAttachmentsPerMessage,
                feedToolImages, imageDeclareKey, imageDataKeys, maxParseKB);
    }

    /**
     * XML/模块条目 systemMessage 配置注入：与 loadAgentMd 同机制，
     * 写入 context 模块的 defaultSystemMessage（context 懒加载，此时改 modulesParams 即生效）。
     * 显式配置为主提示，md 正文追加其后。
     */
    private void injectConfigSystemMessage() {
        String sm = getParamNonEmpty("systemMessage");
        if (sm == null) return;
        HashMap<String, String> ctxParams =
                modulesParams.computeIfAbsent(contextModuleName, k -> new HashMap<>());
        String existing = ctxParams.get("defaultSystemMessage");
        if (existing == null || existing.isEmpty()) {
            ctxParams.put("defaultSystemMessage", sm);
        } else if (!existing.startsWith(sm)) {
            ctxParams.put("defaultSystemMessage", sm + "\n\n" + existing);
        }
        putLog("Agent systemMessage injected: " + name, LogLevel.DEBUG);
    }

    // ======================== 标准结果信封 / submit_result（内置结果处理函数） ========================

    /** 内置结果处理函数是否启用：reply 模式整体覆盖为「文本直出给人」，不注册 submit_result。 */
    private boolean submitResultEnabled() {
        return !RESULT_MODE_REPLY.equals(resultMode);
    }

    /** required 模式：模型必须调用 submit_result 提交结果，否则门禁重试/判失败。 */
    private boolean submitResultRequired() {
        return RESULT_MODE_REQUIRED.equals(resultMode);
    }

    /** 自动委托工具名（包内 ChatTurn 读取：普通用户轮首轮直接委托，跳过 LLM 路由）。 */
    String autoDelegateToolInternal() {
        return autoDelegateTool == null ? "" : autoDelegateTool.trim();
    }

    /** 内置 submit_result 函数定义注入（保留函数名：同名自定义工具会被覆盖并 WARN）。 */
    private void injectSubmitResultToolDef(List<TLFunctionDefinition> defs) {
        if (defs == null || !submitResultEnabled()) return;
        boolean removed = defs.removeIf(d -> d != null
                && SubmitResultController.FUNCTION_NAME.equals(d.getName()));
        if (removed) {
            putLog("内置 submit_result 为保留函数名，已覆盖同名自定义工具", LogLevel.WARN);
        }
        defs.add(new TLFunctionDefinition(SubmitResultController.FUNCTION_NAME,
                submitResultToolDescription(), buildSubmitResultParameters()));
    }

    private SubmitResultController buildSubmitResultController(ChatRunContext ctx) {
        if (!submitResultEnabled()) return null;
        return new SubmitResultController(true, submitResultRequired(), submitResultMaxRetries,
                submitResultToolDescription(), buildSubmitResultParameters(),
                args -> validateSubmitResultPayload(ctx, args));
    }

    private String submitResultToolDescription() {
        if (submitResultDescription != null && !submitResultDescription.isEmpty())
            return submitResultDescription;
        return "提交本次任务的最终结果（必须调用一次，且只能在所有工作完成后单独调用）。"
                + "参数：summary 必填，事实性结果摘要（给调用方/上层 Agent 看，不是给最终用户的寒暄文案）；"
                + "content 可选，交付正文；data 可选，结构化结果数据（JSON 对象）。";
    }

    private Map<String, Object> buildSubmitResultParameters() {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("type", "string");
        summary.put("description", "事实性结果摘要（必填）");
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("type", "string");
        content.put("description", "交付正文（可选，如诗/报告/最终文本）");
        Map<String, Object> data = buildSubmitResultDataSchema();
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("summary", summary);
        props.put("content", content);
        props.put("data", data);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        schema.put("required", Collections.singletonList("summary"));
        return schema;
    }

    private Map<String, Object> buildSubmitResultDataSchema() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("type", "object");
        data.put("description", "结构化结果数据（JSON 对象，可选）");
        Map<String, Object> custom = loadSubmitResultSchema();
        if (custom != null) {
            for (Map.Entry<String, Object> e : custom.entrySet()) {
                if ("type".equals(e.getKey())) continue; // data 外层固定 object
                data.put(e.getKey(), e.getValue());
            }
            data.put("type", "object");
        }
        return data;
    }

    /** 加载个性化 submitResultSchema（内联 JSON 字符串，或相对 configDir 的文件路径）。 */
    private Map<String, Object> loadSubmitResultSchema() {
        if (submitResultSchema == null || submitResultSchema.trim().isEmpty()) return null;
        String s = submitResultSchema.trim();
        Map<String, Object> parsed = null;
        if (s.startsWith("{")) {
            parsed = TLAgentResult.parseJsonMap(s);
        } else {
            try {
                java.io.File f = new java.io.File(s);
                if (!f.isAbsolute() && moduleFactory != null
                        && moduleFactory.getConfigDir() != null) {
                    f = new java.io.File(moduleFactory.getConfigDir(), s);
                }
                if (f.isFile()) {
                    parsed = TLAgentResult.parseJsonMap(new String(
                            java.nio.file.Files.readAllBytes(f.toPath()),
                            java.nio.charset.StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                putLog("load submitResultSchema failed: " + e, LogLevel.WARN);
            }
        }
        if (parsed == null) putLog("submitResultSchema 解析失败，忽略个性化 schema", LogLevel.WARN);
        return parsed;
    }

    /**
     * submit_result 参数校验（默认校验 + 个性化 schema + 子类钩子 + 自定义处理器模块）。
     * 校验失败 → 回喂模型重试；成功 → 规范化载荷（summary/content/data）成为本轮信封内容。
     */
    @SuppressWarnings("unchecked")
    protected SubmitResultController.Validation validateSubmitResultPayload(ChatRunContext ctx,
                                                                            Map<String, Object> args) {
        if (args == null) return SubmitResultController.Validation.fail("参数为空");
        Object rawSummary = args.get("summary");
        if (!(rawSummary instanceof String) || ((String) rawSummary).trim().isEmpty())
            return SubmitResultController.Validation.fail("缺少必填字段 summary（非空字符串）");
        String summary = ((String) rawSummary).trim();
        String content = null;
        if (args.containsKey("content") && args.get("content") != null) {
            if (!(args.get("content") instanceof String))
                return SubmitResultController.Validation.fail("content 必须是字符串");
            content = (String) args.get("content");
        }
        Map<String, Object> data = null;
        if (args.containsKey("data") && args.get("data") != null) {
            if (!(args.get("data") instanceof Map))
                return SubmitResultController.Validation.fail("data 必须是 JSON 对象（不能是数组/字符串）");
            data = new LinkedHashMap<>((Map<String, Object>) args.get("data"));
        }
        Map<String, Object> schema = loadSubmitResultSchema();
        if (schema != null) {
            String err = validateSchemaValue(data, schema, "data");
            if (err != null)
                return SubmitResultController.Validation.fail("data 不符合 submitResultSchema：" + err);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("summary", summary);
        if (content != null && !content.isEmpty()) payload.put("content", content);
        if (data != null) payload.put("data", data);
        Map<String, Object> turnInfo = new LinkedHashMap<>();
        turnInfo.put("agentName", name);
        if (ctx != null) {
            turnInfo.put("sessionId", ctx.sessionId);
            turnInfo.put("rootSessionId", ctx.rootSid);
            turnInfo.put("roundId", ctx.roundId);
            turnInfo.put("userId", ctx.userId);
        }
        String hookErr = handleSubmitResult(payload, turnInfo);
        if (hookErr != null && !hookErr.isEmpty())
            return SubmitResultController.Validation.fail(hookErr);
        if (submitResultHandler != null && !submitResultHandler.isEmpty()) {
            TLMsg hmsg = createMsg().setAction(ACTION_SUBMITRESULT).setParam("payload", payload)
                    .setParam("agentName", name);
            if (ctx != null) {
                hmsg.setParam(AI_P_SESSIONID, ctx.sessionId);
                hmsg.setParam("rootSessionId", ctx.rootSid);
                hmsg.setParam(AI_P_ROUNDID, ctx.roundId);
                hmsg.setParam("userId", ctx.userId);
            }
            hmsg.setSystemParam(IGNOREMODULEISNULL, true);
            TLMsg hret = putMsg(submitResultHandler, hmsg);
            if (hret == null)
                return SubmitResultController.Validation.fail(
                        "submitResultHandler 无响应：" + submitResultHandler);
            if (!hret.parseBoolean(RESULT, true)) {
                String em = hret.getStringParam("error",
                        hret.getStringParam(AI_P_RESPONSE, "处理器拒绝"));
                return SubmitResultController.Validation.fail(em);
            }
            Object replaced = hret.getParam("payload");
            if (replaced instanceof Map)
                payload = new LinkedHashMap<>((Map<String, Object>) replaced);
        }
        return SubmitResultController.Validation.ok(payload);
    }

    /**
     * 个性化 submit_result 的子类钩子：返回 null/空串 = 接受；返回非空字符串 = 拒绝原因（回喂模型重试）。
     * 与 submitResultHandler 模块二选一/可叠加；模块处理器在钩子之后执行。
     */
    protected String handleSubmitResult(Map<String, Object> payload, Map<String, Object> turnInfo) {
        return null;
    }

    /** 轻量 JSON Schema 校验（object/array/string/integer/number/boolean/enum/required/properties）。 */
    @SuppressWarnings("unchecked")
    protected String validateSchemaValue(Object value, Map<String, Object> schema, String path) {
        if (schema == null || schema.isEmpty()) return null;
        String type = schema.get("type") instanceof String ? (String) schema.get("type") : null;
        if (type != null) {
            if ("object".equals(type)) {
                if (!(value instanceof Map)) return path + " 必须是 object";
                Map<String, Object> m = (Map<String, Object>) value;
                Object req = schema.get("required");
                if (req instanceof List) {
                    for (Object r : (List<?>) req) {
                        String k = String.valueOf(r);
                        if (!m.containsKey(k) || m.get(k) == null)
                            return path + " 缺必填字段 " + k;
                    }
                }
                Object props = schema.get("properties");
                if (props instanceof Map) {
                    for (Map.Entry<?, ?> pe : ((Map<?, ?>) props).entrySet()) {
                        String k = String.valueOf(pe.getKey());
                        if (m.get(k) == null) continue;
                        Map<String, Object> ps = pe.getValue() instanceof Map
                                ? (Map<String, Object>) pe.getValue() : null;
                        String err = validateSchemaValue(m.get(k), ps, path + "." + k);
                        if (err != null) return err;
                    }
                }
                return null;
            } else if ("array".equals(type)) {
                if (!(value instanceof List)) return path + " 必须是 array";
                return null;
            } else if ("string".equals(type)) {
                if (!(value instanceof String)) return path + " 必须是 string";
            } else if ("integer".equals(type)) {
                if (!(value instanceof Number)
                        || ((Number) value).doubleValue() != Math.floor(((Number) value).doubleValue()))
                    return path + " 必须是 integer";
            } else if ("number".equals(type)) {
                if (!(value instanceof Number)) return path + " 必须是 number";
            } else if ("boolean".equals(type)) {
                if (!(value instanceof Boolean)) return path + " 必须是 boolean";
            }
        }
        Object en = schema.get("enum");
        if (en instanceof List && !((List<?>) en).isEmpty()) {
            boolean found = false;
            for (Object o : (List<?>) en) {
                if (Objects.equals(o, value) || String.valueOf(o).equals(String.valueOf(value))) {
                    found = true;
                    break;
                }
            }
            if (!found) return path + " 取值不在枚举范围内";
        }
        return null;
    }

    /** 把标准信封挂到 Agent 返回消息（agentResult）；原字段（aiResponse/RESULT/files/turnResult 等）保持不变。 */
    private void attachAgentResult(TLMsg ret, TurnOutcome outcome, String response, TurnRecord r,
                                   TLTurnFileTracker.Report fileReport) {
        if (ret == null || outcome == null) return;
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("agent", name);
        if (r != null) {
            meta.put("roundId", r.id.roundId());
            meta.put("sessionId", r.id.sessionId());
            meta.put("durationMs", r.durationMs);
            meta.put("iterations", r.iterations);
            meta.put("toolCallCount", r.toolCallCount);
            meta.put("toolErrorCount", r.toolErrorCount);
        }
        if (r != null && r.finishReason != null && !r.finishReason.isEmpty()) {
            meta.put("finishReason", r.finishReason);
            if (r.outputTruncated) meta.put("outputTruncated", true);
        }
        TurnOutcome.Tokens t = outcome.tokens();
        if (t != null) {
            Map<String, Object> tk = new LinkedHashMap<>();
            tk.put("prompt", t.prompt());
            tk.put("completion", t.completion());
            tk.put("total", t.total());
            tk.put("cacheCreate", t.cacheCreate());
            tk.put("cacheHit", t.cacheHit());
            tk.put("cacheMiss", t.cacheMiss());
            meta.put("tokens", tk);
        }
        if (outcome instanceof TurnOutcome.DirectAnswer) meta.put("directAnswer", true);
        if (outcome instanceof TurnOutcome.Truncated) meta.put("truncated", true);
        if (outcome instanceof TurnOutcome.PendingApproval p) {
            if (p.approvalId() != null && !p.approvalId().isEmpty())
                meta.put(AI_P_APPROVAL_ID, p.approvalId());
            if (p.pendingToolCallId() != null && !p.pendingToolCallId().isEmpty())
                meta.put("pendingToolCallId", p.pendingToolCallId());
        }
        meta.put("legacyStatus", TLTurnResult.statusOf(outcome));
        meta.put("legacyErrorCode", TLTurnResult.errorCodeOf(outcome));
        Map<String, Object> submitPayload = r == null ? null : r.submitPayload;
        List<String> files = fileReport == null ? null : fileReport.files;
        List<String> deleted = fileReport == null ? null : fileReport.deletedFiles;
        List<Map<String, Object>> children = r == null ? null : r.children;
        Map<String, Object> env = null;
        boolean passthrough = false;
        // 直出（directAnswer）且只有一个子信封：父层信封直接沿用子信封（content/data/artifacts/status
        // 原样保留，不经过父 LLM 改写），只合并父层 meta。
        if (outcome instanceof TurnOutcome.DirectAnswer && children != null && children.size() == 1) {
            Map<String, Object> childEnv = TLAgentResult.asMap(children.get(0).get("result"));
            if (childEnv != null) {
                env = new LinkedHashMap<>(childEnv);
                Map<String, Object> mergedMeta = new LinkedHashMap<>();
                Map<String, Object> cm = TLAgentResult.asMap(childEnv.get(TLAgentResult.F_META));
                if (cm != null) mergedMeta.putAll(cm);
                mergedMeta.putAll(meta);
                env.put(TLAgentResult.F_META, mergedMeta);
                if (!env.containsKey(TLAgentResult.F_CONTENT)
                        && response != null && !response.isEmpty()) {
                    env.put(TLAgentResult.F_CONTENT,
                            TLAgentResult.truncate(response, TLAgentResult.MAX_CONTENT_CHARS));
                }
                passthrough = true;
            }
        }
        if (env == null) {
            env = TLAgentResult.buildForTurn(outcome, response, submitPayload,
                    files, deleted, meta);
        }
        if (!passthrough && children != null && !children.isEmpty()) {
            env = TLAgentResult.withChildren(env, children);
        }
        ret.setParam(AI_P_AGENTRESULT, env);
    }

    /** 入口早退/异常路径的标准失败信封。 */
    private void attachFailureEnvelope(TLMsg ret, String errorCode, String message, ChatRunContext ctx) {
        if (ret == null) return;
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("agent", name);
        if (ctx != null) {
            meta.put("roundId", ctx.roundId);
            meta.put("sessionId", ctx.sessionId);
        }
        meta.put("legacyStatus", "failed");
        Map<String, Object> env = TLAgentResult.build(TLAgentResult.STATUS_FAILED,
                message == null ? "" : message, null, null, null,
                TLAgentResult.error(errorCode == null ? ERRORCODE_AGENT : errorCode,
                        message == null ? "" : message, false),
                meta, null);
        ret.setParam(AI_P_AGENTRESULT, env);
    }

    /** 已有返回消息缺信封时补一个失败信封（入口早退统一收口）。 */
    private TLMsg ensureFailureEnvelope(TLMsg ret, ChatRunContext ctx) {
        if (ret == null || ret.containsParam(AI_P_AGENTRESULT)) return ret;
        String code = ret.getStringParam(AI_P_ERRORCODE, ERRORCODE_AGENT);
        if (code == null || code.isEmpty()) code = ERRORCODE_AGENT;
        String msg = ret.getStringParam(AI_P_RESPONSE, "Agent error");
        attachFailureEnvelope(ret, code, msg, ctx);
        return ret;
    }

    /**
     * 自动加载本 Agent 的 md 文件（与 TLBaseSkill.loadSkillMd 同构，每个 agent 只读自己的 md）。
     * 查找顺序：
     * 1. XML 显式配置 agentMd 路径
     * 2. 配置目录下默认 md/ 文件夹：{configDir}md/{agentName}.md
     * 内容映射：frontmatter description → agentDescription（master 生成 delegate_to 用）；
     * 正文 → 注入 contextModuleName 的 defaultSystemMessage（等价于 XML modulesParams 配置）。
     * XML 已配置时 md 内容追加在后面（contains 去重）——XML 描述只是简单说明，详细内容以 md 为主。
     */
    protected void loadAgentMd() {
        String content = null;

        // 1. XML 显式配置
        if (agentMdPath != null && !agentMdPath.isEmpty())
            content = TLMdFileLoader.readFileOrResource(agentMdPath, this.getClass());

        // 2. 配置目录下默认 md/ 文件夹（configDir 已带尾分隔符）
        if (content == null)
            content = TLMdFileLoader.readFileOrResource(
                    moduleFactory.getConfigDir() + "md/" + name + ".md", this.getClass());

        if (content == null || content.trim().isEmpty()) return;

        String fmDescription = TLMdFileLoader.parseFrontmatterDescription(content);
        String body = TLMdFileLoader.parseBody(content);

        // frontmatter description → agentDescription（md 追加到 XML 之后，contains 去重）
        if (fmDescription != null && !fmDescription.isEmpty()) {
            if (agentDescription == null || agentDescription.isEmpty())
                agentDescription = fmDescription;
            else if (!agentDescription.contains(fmDescription))
                agentDescription = agentDescription + "\n" + fmDescription;
        }

        // 正文 → 注入 context 模块的 defaultSystemMessage（context 懒加载，此时改 modulesParams 即生效）
        if (body != null && !body.isEmpty()) {
            HashMap<String, String> ctxParams =
                    modulesParams.computeIfAbsent(contextModuleName, k -> new HashMap<>());
            String existing = ctxParams.get("defaultSystemMessage");
            if (existing == null || existing.isEmpty())
                ctxParams.put("defaultSystemMessage", body);
            else if (!existing.contains(body))
                ctxParams.put("defaultSystemMessage", existing + "\n\n" + body);
            putLog("Agent md loaded: " + name + " (systemMessage " + body.length() + " chars)", LogLevel.DEBUG);
        }
    }

    /** 本 Agent 描述（XML description + md frontmatter 合并），master 经 AGENT_GETDESCRIPTION 消息读取 */
    public String getAgentDescription() {
        return agentDescription;
    }

    @Override
    protected TLBaseModule init() {
        memoryStores = new ConcurrentHashMap<>();
        gson = new com.google.gson.GsonBuilder().setPrettyPrinting().create();
        return this;
    }

    @Override
    public void runStartMsg() {
        putLog("=== [TLAiAgent] runStartMsg name=" + name + " configFile=" + configFile + " ===", LogLevel.INFO);

        // attachmentStore 是懒加载模块：不能只靠它的 runStartMsg 做旧上传件迁移。
        // agent 启动阶段触发一次（默认 data/ 根，每 JVM 一次；幂等）——否则首次上传前
        // data/{uid}/uploads 永远留在原处，部署方看不到迁移结果。
        TLUploadMigration.Result uploadMigration = TLUploadMigration.migrateOnce();
        if (uploadMigration.moved > 0)
            putLog("=== [TLAiAgent] 已迁移 " + uploadMigration.moved + " 个旧上传件到 workspace ===",
                    LogLevel.INFO);
        for (String warning : uploadMigration.warnings)
            putLog("=== [TLAiAgent] 上传件迁移 " + warning + " ===", LogLevel.WARN);

        // 统一初始化所有模块（配置段 = 类型，不走 instanceof 检查）
        if (mconfig instanceof myConfig) {
            myConfig config = (myConfig) mconfig;
            initModules(config.getProviders(), "provider");

            // Provider 必须先就绪 —— skill/memory/agent 可能通过 owner:name 借引用
            resolveLlmProvider();

            initModules(config.getMemoryStores(), "memory");
        }

        // 无配置文件的子 agent（mconfig==null）也需要 resolve
        resolveLlmProvider();

        // 后处理：每类模块独有的逻辑
        postInitMemories();

        // 私有 context 实例
        initContext();

        // 工具执行模块：工厂共享单例。审批为全局公共门禁（执行器自身配置 approvalModule），
        // 会话/用户隔离由每次执行的 TODOOLEXECUTE 消息携带的 sessionId/userId 保证
        try {
            Object te = getModule("toolExecutor");
            if (te instanceof TLBaseModule) toolExecutor = (TLBaseModule) te;
            else if (te != null)
                putLog("toolExecutor 不是基础模块实例: " + te.getClass().getName(), LogLevel.WARN);
        } catch (Exception e) {
            putLog("Failed to init toolExecutor: " + e.toString(), LogLevel.WARN);
        }

        // 工具管理最后创建：子工具（skill/agent）可能依赖 agent 已就绪的参数（如 provider 借引用）。
        // 配置文件经模块配置传入，registry 在创建时由框架自动解析（setConfig，与 agent 同款
        // 解析类）；attachOwner 绑定 owner 后自初始化各工具
        initToolManager();

        super.runStartMsg();
        registerToRegistry(name, this, "agent");
    }

    /**
     * 统一模块初始化：statup 门控 → factoryShared 路径 → getModule/getMyModule → registerToRegistry。
     * 配置段本身就是类型声明——放进 &lt;skills&gt; 的就是 skill，放进 &lt;providers&gt; 的就是 provider，
     * 不需要 instanceof 判断。
     */
    private void initModules(HashMap<String, HashMap<String, String>> configs, String registryType) {
        if (configs == null) return;
        for (String moduleName : configs.keySet()) {
            HashMap<String, String> cfg = configs.get(moduleName);
            if (!TLDataUtils.parseBoolean(cfg.get("statup"), true)) continue;
            try {
                boolean factoryShared = "true".equals(cfg.get("factoryShared"));
                TLBaseModule module = (TLBaseModule) (factoryShared ? getModule(moduleName) : getMyModule(moduleName));
                registerToRegistry(moduleName, module, registryType);
                putLog(registryType + " initialized: " + moduleName, LogLevel.DEBUG);
            } catch (Exception e) {
                putLog("Failed to init " + registryType + ": " + moduleName + " error: " + e.toString(), LogLevel.ERROR);
            }
        }
    }

    /** 从已创建的 provider 中匹配 defaultLlmProvider，设为 llmProvider */
    protected void resolveLlmProvider() {
        if (defaultLlmProvider == null || defaultLlmProvider.isEmpty()) return;
        try {
            int colon = defaultLlmProvider.indexOf(':');
            if (colon > 0) {
                // owner:name → 借引用
                String ownerName = defaultLlmProvider.substring(0, colon);
                String provName = defaultLlmProvider.substring(colon + 1);
                // 缺模块必须静默：默认 putMsg 会 moduleFactory.shutdown(-1)，
                // owner 名拼错就把整个应用退掉，borrow 失败应走下面的 fallback。
                TLMsg borrowMsg = createMsg().setAction("getLlmProvider").setParam("provName", provName);
                borrowMsg.setSystemParam(IGNOREMODULEISNULL, true);
                TLMsg refResult = putMsg(ownerName, borrowMsg);
                Object ref = refResult != null ? refResult.getParam("provider") : null;
                if (ref instanceof TLBaseModule) {
                    llmProvider = (TLBaseModule) ref;
                    putLog("LLM Provider borrowed: " + defaultLlmProvider, LogLevel.DEBUG);
                    return;
                }
                // borrow 失败 → fallback 用冒号后的名字自建
                putLog("Failed to borrow: " + defaultLlmProvider + ", fallback to create " + provName, LogLevel.WARN);
                Object modFallback = getModule(provName);
                if (modFallback instanceof TLBaseModule) {
                    llmProvider = (TLBaseModule) modFallback;
                }
                return;
            }
            // 无冒号 → 直接取
            Object modObj = getModule(defaultLlmProvider);
            if (modObj instanceof TLBaseModule) {
                llmProvider = (TLBaseModule) modObj;
                putLog("LLM Provider resolved: " + defaultLlmProvider, LogLevel.DEBUG);
            } else {
                putLog("Provider not a module: " + defaultLlmProvider, LogLevel.ERROR);
            }
        } catch (Exception e) {
            putLog("Failed to resolve provider: " + e.toString(), LogLevel.ERROR);
        }
    }

    /** 创建本 agent 私有的函数表管理模块（家族名 = agent:toolManager），并绑定 owner 引用。
     *  agent 的配置文件经 configfile 属性传入——工厂注入后，框架在创建 registry 时自动调用
     *  其 setConfig 解析（与 agent 同款解析类），attachOwner 时 registry 自初始化各工具。 */
    private void initToolManager() {
        try {
            HashMap<String, String> frCfg = new HashMap<>();
            String cls = toolManagerClass == null || toolManagerClass.trim().isEmpty()
                    ? "toolManager" : toolManagerClass.trim();
            if (cls.contains(".")) frCfg.put(MODULE_CLASSFILE, cls);
            else frCfg.put(MODULE_SameClassAs, cls);
            if (configFile != null && !configFile.isEmpty()) {
                frCfg.put(MODULE_CONFIGFILE, configFile);
            }
            // 公共工具借用配置（agent 参数 → 工具管理器；默认借用 publicToolRegistry）
            frCfg.put(BORROW_PUBLIC_TOOLS, String.valueOf(borrowPublicTools));
            if (publicToolRegistryName != null && !publicToolRegistryName.trim().isEmpty())
                frCfg.put(PUBLIC_TOOL_REGISTRY, publicToolRegistryName.trim());
            modulesClass.put("toolManager", frCfg);
            modulesParams.put("toolManager", new HashMap<>(frCfg));
            Object tm = getMyModule("toolManager");
            if (!(tm instanceof TLBaseModule)) {
                toolManager = null;
                putLog("工具管理器初始化失败（不是基础模块）: " + cls, LogLevel.ERROR);
                return;
            }
            toolManager = (TLBaseModule) tm;
            // 以消息方式绑定 owner；基础模块实现（不关心该消息的）可安全忽略
            putMsg(toolManager, createMsg().setAction(AGENT_TOOLMANAGER_ATTACHOWNER)
                    .setParam("owner", this));
            putLog("Private toolManager initialized: " + cls, LogLevel.DEBUG);
        } catch (Exception e) {
            putLog("Failed to init toolManager: " + e.toString(), LogLevel.WARN);
        }
    }

    /** 将已创建的 memory 模块放入 memoryStores map，注入 embedding provider。 */
    @SuppressWarnings("unchecked")
    protected void postInitMemories() {
        if (!(mconfig instanceof myConfig)) return;
        myConfig config = (myConfig) mconfig;
        HashMap<String, HashMap<String, String>> memCfgs = config.getMemoryStores();
        if (memCfgs == null) return;
        for (String storeName : memCfgs.keySet()) {
            HashMap<String, String> storeParams = memCfgs.get(storeName);
            if (!TLDataUtils.parseBoolean(storeParams.get("statup"), true)) continue;
            try {
                TLBaseMemory memory = (TLBaseMemory) getModule(storeName);
                if (memory != null) {
                    memoryStores.put(storeName, memory);
                    String embName = storeParams.get(AI_P_EMBEDDINGPROVIDER);
                    if (embName != null && config.getProviders() != null) {
                        HashMap<String, String> embCfg = config.getProviders().get(embName);
                        if (embCfg != null) {
                            Object embObj = getModule(embName);
                            if (embObj instanceof TLBaseModule)
                                putMsg(memory, createMsg().setAction("setEmbeddingProvider")
                                        .setParam("provider", embObj));
                        }
                    }
                }
            } catch (Exception e) { putLog("postInit memory failed: " + storeName, LogLevel.ERROR); }
        }
    }

    /**
     * 初始化私有 context 实例。
     * getMyModule = 新建实例（不注册工厂）+ 存入本地 modules map。
     */
    protected void initContext() {
        try {
            TLBaseModule module = (TLBaseModule) getMyModule(contextModuleName);
            registerToRegistry(contextModuleName, module, "context");
            if (module != null)
                putLog("Private context initialized: " + contextModuleName, LogLevel.DEBUG);
        } catch (Exception e) {
            putLog("Failed to init context: " + contextModuleName + " error: " + e.toString(), LogLevel.WARN);
        }
    }

    // ======================== 消息分发 ========================

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        // 通用投递：消息带子模块实例引用（systemArgs: targetInstance）→ 直接投给该实例。
        // 私有子模块外部按名够不着，实例由发起方自备；动作名原样保留（子模块自行分发）。
        Object dispatchTarget = msg.getSystemParam(AI_P_TARGETINSTANCE, null);
        if (dispatchTarget != null) return dispatchToInstance(msg);
        TLMsg returnMsg = null;
        switch (msg.getAction()) {
            case AGENT_CHAT:
                returnMsg = chat(fromWho, msg);
                break;
            case AGENT_CHATSTREAM:
                returnMsg = chatStream(fromWho, msg);
                break;
            case "getSessionRunState":
                returnMsg = getSessionRunState(fromWho, msg);
                break;
            case "injectTaskResult":
                returnMsg = injectTaskResult(fromWho, msg);
                break;
            case AGENT_HOTLOADSKILL:
            case AGENT_HOTUNLOADSKILL:
            case AGENT_RELOADSKILL:
            case AGENT_REGISTERSKILL:
            case AGENT_UNREGISTERSKILL:
            case AGENT_LISTSKILLS:
                // 工具管理内脏：薄转发给私有 toolManager，外部消息协议不变
                returnMsg = forwardToToolManager(msg);
                break;
            case AGENT_GETCONTEXT:
                returnMsg = getAgentContext(fromWho, msg);
                break;
            case AGENT_CLEARCONTEXT:
                returnMsg = clearAgentContext(fromWho, msg);
                break;
            case AGENT_CLEARSESSIONRUNTIME:
                returnMsg = clearSessionRuntime(fromWho, msg);
                break;
            case "loadHistory":
                returnMsg = loadHistory(fromWho, msg);
                break;
            // resumeSession / findLatestSession / findIncompleteCheckpoints / listSessions
            // 已移到 TLSessionManager，通过 agentService 路由
            case AGENT_SAVEMEMORY:
                returnMsg = saveAgentMemory(fromWho, msg);
                break;
            case AGENT_RECALLMEMORY:
                returnMsg = recallAgentMemory(fromWho, msg);
                break;
            case AGENT_SETSYSTEMMSG:
                returnMsg = setSystemMsg(fromWho, msg);
                break;
            case AGENT_SETPROVIDER:
                returnMsg = setLlmProvider(fromWho, msg);
                break;
            case AGENT_CHECKPROVIDER:
                returnMsg = llmProvider != null
                        ? putMsg(llmProvider, msg)
                        : createMsg().setParam(RESULT, false).setParam("error", "No LLM Provider configured");
                break;
            case "getLlmProvider":
                returnMsg = createMsg().setParam(RESULT, llmProvider != null)
                        .setParam("provider", llmProvider);
                break;
            case AGENT_GETTOKENUSAGE:
                returnMsg = getTokenUsage(fromWho, msg);
                break;
            case AGENT_GETTURNMETRICS:
                returnMsg = createMsg().setParam(RESULT, true)
                        .setParam("metrics", turnMetrics.snapshot())
                        .setParam(AI_P_AGENTNAME, name);
                break;
            case "getPromptCacheStats":
                returnMsg = getPromptCacheStats(fromWho, msg);
                break;
            case AGENT_SETSKILLENABLED:
            case AGENT_UPDATESKILL:
            case AGENT_UPDATEAGENT:
            case AGENT_REGISTERAGENT:
            case AGENT_UNREGISTERAGENT:
            case AGENT_RELOADAGENT:
            case AGENT_LISTAGENTS:
                // 工具管理内脏：薄转发给私有 toolManager，外部消息协议不变
                returnMsg = forwardToToolManager(msg);
                break;
            case AGENT_GETPUBLICTOOLCATALOG:
            case AGENT_GETTOOLCATALOG:
                // 公共/当前工具目录查询：同样由已配置的工具管理器处理（通用管理器可不实现）
                returnMsg = forwardToToolManager(msg);
                break;
            case AGENT_GETDESCRIPTION:
                returnMsg = createMsg().setParam(RESULT, true)
                        .setParam(AI_P_AGENTDESCRIPTION, agentDescription != null ? agentDescription : "");
                break;
            case "onStreamResult":
                returnMsg = onStreamResult(fromWho, msg);
                break;
            case "runChatEngineAsync":
                returnMsg = runChatEngineAsync(fromWho, msg);
                break;
            case SKILL_EXECUTE:
                // agent 作为工具被调用：提取 task → 内部 chat → 结果放入 AI_P_SKILLOUTPUT
                returnMsg = executeAsTool(fromWho, msg);
                break;
            case AGENT_STOPCHAT:
                returnMsg = stopChat(fromWho, msg);
                break;
            case AGENT_STEERCHAT:
                returnMsg = steerChat(fromWho, msg);
                break;
            case "msgTool":
                returnMsg = executeMsgTool(fromWho, msg);
                break;
            case TOOL_PROGRESS:
                returnMsg = handleToolProgress(fromWho, msg);
                break;
            case TLAgentReport.ACTION:
                // 子 agent（或技能/工作流）上报的过程汇报：中间层转发上级，会话 agent 推界面/记工作态
                returnMsg = handleAgentReport(fromWho, msg);
                break;
            case TLAgentEvent.ACTION:
                // 异步工具（返回 asyncHandle 的工具）的进展/终态事件：入会话事件队列，轮内 ChatTurn 取走
                returnMsg = handleAgentEvent(fromWho, msg);
                break;
            case "getAgentReports":
                returnMsg = getAgentReports(msg);
                break;
            default:
                returnMsg = null;
        }
        return returnMsg;
    }

    /**
     * 工具管理消息转发：toolManager 未初始化时返回结构化错误。
     * 不能直接 putMsg(null, msg)——同步路径会 NPE，框架异常链最终可能 shutdown(-1)
     * （与 runChat 里的 toolManager 守卫保持同一契约）。
     */
    private TLMsg forwardToToolManager(TLMsg msg) {
        if (toolManager == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "toolManager not initialized for agent " + name);
        }
        return putMsg(toolManager, msg);
    }

    // ======================== 核心：Chat循环 ========================

    /**
     * 中断指定 session 正在进行的 chat（协作式取消）。
     * 置会话取消标志 + 取消在途 HTTP 请求。可被控制台的 /stop、外部模块调用。
     * 在与 doChat 不同的线程上执行，靠线程安全的 cancelFlags / OkHttp dispatcher 衔接。
     */
    /**
     * 执行 msgTool：从 AI_P_TOOLNAME 取 msgId → checkMsgId → 结果包成 AI_P_SKILLOUTPUT。
     * 解决 msgId 路由返回的 RESULT 不符合 ToolExecutor 的 AI_P_SKILLOUTPUT 约定问题。
     */
    protected TLMsg executeMsgTool(Object fromWho, TLMsg msg) {
        String msgId = msg.getStringParam(AI_P_TOOLNAME, "");
        if (msgId.isEmpty()) {
            return createMsg().setParam(AI_P_SKILLOUTPUT, "Error: msgId missing");
        }
        // 身份参数已在 systemArgs 里（执行器传入，msgTable 路由时 doMsgList 的 addSystemArgs 会继续传播），
        // 无需再"存在则取原值 set 回原键"——那是空操作
        TLMsg result = checkMsgId(msgId, fromWho, msg);
        String output;
        if (result == null) {
            output = "done";
        } else if (result.containsParam(RESULT)) {
            output = TLMsgUtils.formatMsgToolResult(result.getParam(RESULT));
        } else {
            output = TLMsgUtils.msgToSimpleStr(result);
        }
        return createMsg().setParam(AI_P_SKILLOUTPUT, output);
    }

    /** agent 作为工具被调用：提取输入 → 跑一次 chat → 结果放入 AI_P_SKILLOUTPUT */
    @SuppressWarnings("unchecked")
    protected TLMsg executeAsTool(Object fromWho, TLMsg msg) {
        Map<String, Object> args = (Map<String, Object>) msg.getParam(AI_P_SKILLINPUT, Map.class);
        String task = null;
        if (args != null && args.containsKey("task")) {
            task = args.get("task") != null ? args.get("task").toString() : "";
        }
        if (task == null || task.isEmpty()) {
            task = msg.getStringParam(AI_P_USERMESSAGE, "");
        }
        TLMsg chatMsg = createMsg().setAction(AGENT_CHAT).setParam(AI_P_USERMESSAGE, task);
        // 标准输入信封透传（由工具执行器按 agent 工具入参构造：task + data/artifacts + meta）
        Object agentInputEnv = msg.getParam(AI_P_AGENTINPUT);
        if (agentInputEnv instanceof Map) {
            chatMsg.setParam(AI_P_AGENTINPUT, agentInputEnv);
        } else if (args != null && (args.containsKey("data") || args.containsKey("artifacts")
                || args.containsKey("content"))) {
            // 直接调用（未走执行器）也支持结构化载荷：按 task + data/artifacts 构造输入信封
            Map<String, Object> raw = new LinkedHashMap<>();
            raw.put(TLAgentInput.F_SCHEMA_VERSION, TLAgentInput.SCHEMA_VERSION);
            raw.put(TLAgentInput.F_TASK, task);
            if (args.get("content") != null) raw.put(TLAgentInput.F_CONTENT, args.get("content"));
            if (args.containsKey("data")) raw.put(TLAgentInput.F_DATA, args.get("data"));
            if (args.containsKey("artifacts") && args.get("artifacts") != null) {
                Object ra = args.get("artifacts");
                raw.put(TLAgentInput.F_ARTIFACTS, ra);
            }
            Map<String, Object> inMeta = new LinkedHashMap<>();
            inMeta.put(TLAgentInput.M_FROM, TLAgentInput.FROM_AGENT);
            inMeta.put(TLAgentInput.M_SESSIONID,
                    String.valueOf(msg.getSystemParam(AI_P_SESSIONID, "")));
            inMeta.put(TLAgentInput.M_ROUNDID,
                    String.valueOf(msg.getSystemParam(AI_P_ROUNDID, "")));
            raw.put(TLAgentInput.F_META, inMeta);
            chatMsg.setParam(AI_P_AGENTINPUT, raw);
        }
        // 转发会话上下文（框架系统参数区）：保持级联停止、用户数据隔离、会话追踪，
        // 与工具业务参数分层——上游经执行器以 systemArgs 传来，此处原样透传。
        // 只在值非空时复制：present-but-empty 会让下游把 "" 当会话 id（跳过"缺省生成"）。
        TLMsgUtils.copySystemParamIfNotEmpty(msg, chatMsg, AI_P_SESSIONID);
        TLMsgUtils.copySystemParamIfNotEmpty(msg, chatMsg, "rootSessionId");
        TLMsgUtils.copySystemParamIfNotEmpty(msg, chatMsg, "userId");
        // 全链追踪：上游 roundId 透传——子 agent 的一轮就是上游的一轮
        TLMsgUtils.copySystemParamIfNotEmpty(msg, chatMsg, AI_P_ROUNDID);
        // 副作用幂等作用域透传（workflow 节点/Agent 组内的嵌套 agent 工具调用共享同一 scope）
        TLMsgUtils.copySystemParamIfNotEmpty(msg, chatMsg, AI_P_IDEMPOTENCY_SCOPE);
        // 递归动态编排上下文：深度/父计划链接透传（子 Agent 内再调 dynamic_agent 时用于深度守卫与计划归属）
        TLMsgUtils.copySystemParamIfNotEmpty(msg, chatMsg, AI_P_DYNAMIC_DEPTH);
        TLMsgUtils.copySystemParamIfNotEmpty(msg, chatMsg, AI_P_PARENT_PLAN_ID);
        TLMsgUtils.copySystemParamIfNotEmpty(msg, chatMsg, AI_P_PARENT_TASK_ID);
        // 过程汇报路由：调用方端点/路径/深度透传——子 agent 据此把过程汇报 putMsg 回调用方
        // （调用方端点由 ChatTurn.executeTasks 写在工具执行消息 systemArgs 上）
        TLMsgUtils.copySystemParamIfNotEmpty(msg, chatMsg, TLAgentReport.P_REPORT_TO);
        TLMsgUtils.copySystemParamIfNotEmpty(msg, chatMsg, TLAgentReport.P_REPORT_PATH);
        TLMsgUtils.copySystemParamIfNotEmpty(msg, chatMsg, TLAgentReport.P_REPORT_DEPTH);
        // 嵌套审批恢复：对话 Agent 恢复其 pending 工具调用（本 Agent 的 SKILL_EXECUTE）时，
        // 执行器带 approvalDecision=approved。本 Agent 自己的会话里可能存着待批断点
        // （pending_approval）——加载自身会话断点并走标准 pending_approval 恢复路径。
        String approvalDecision = String.valueOf(msg.getSystemParam(AI_P_APPROVAL_DECISION, ""));
        if ("approved".equals(approvalDecision) && enableCheckpoint
                && sessionManagerName != null && !sessionManagerName.isEmpty()) {
            String rsid = TLMsgUtils.getSystemParamNonEmpty(msg, AI_P_SESSIONID, "");
            if (!rsid.isEmpty()) {
                try {
                    TLMsg loaded = putMsg(sessionManagerName, createMsg().setAction("loadSession")
                            .setParam("sessionId", rsid)
                            .setParam("userId", TLMsgUtils.getSystemParamNonEmpty(msg, "userId", null))
                            .setParam("rootSessionId",
                                    TLMsgUtils.getSystemParamNonEmpty(msg, "rootSessionId", null)));
                    if (loaded != null && loaded.parseBoolean(RESULT, false)
                            && SESSION_STATE_PENDING_APPROVAL.equals(
                                    loaded.getStringParam("state", ""))) {
                        String owner = loaded.getStringParam("agentName", "");
                        if (owner.isEmpty() || name.equals(owner)) {
                            chatMsg.setParam("resume", true)
                                    .setParam("resumeState", SESSION_STATE_PENDING_APPROVAL)
                                    .setParam("history", loaded.getParam("history"))
                                    .setParam("resumeRoundId", loaded.getStringParam("roundId", ""))
                                    .setParam("resumeRoundMessages", loaded.getParam("stateRoundMessages"))
                                    .setParam("pendingToolCall", loaded.getParam("pendingToolCall"))
                                    .setParam(AI_P_APPROVAL_ID,
                                            loaded.getStringParam(AI_P_APPROVAL_ID, ""));
                            putLog("Nested approval resume: session=" + rsid
                                    + " approvalId=" + loaded.getStringParam(AI_P_APPROVAL_ID, ""),
                                    LogLevel.INFO);
                        }
                    }
                } catch (Exception e) {
                    putLog("Nested approval resume load failed: " + e, LogLevel.WARN);
                }
            }
        }
        TLMsg result = chat(fromWho, chatMsg);
        String output = result != null ? result.getStringParam(AI_P_RESPONSE, "") : "";
        TLMsg ret = createMsg().setParam(AI_P_SKILLOUTPUT, output);
        // 结构化结果契约：子 agent 失败不能只表现为一段文本——把 RESULT/errorCode
        // 带回工具边界，执行器才能标记错误供编排/排障使用（输出文本保持不变）。
        TLResultContract.apply(result, ret, ERRORCODE_AGENT);
        // 子 agent 的结构化文件报告透传给父级工具结果（父级据此归集下载框/删除排除，不再靠文本猜）
        if (result != null) {
            if (result.containsParam(AI_P_TURN_FILES))
                ret.setParam(AI_P_TURN_FILES, result.getParam(AI_P_TURN_FILES));
            if (result.containsParam(AI_P_TURN_DELETED_FILES))
                ret.setParam(AI_P_TURN_DELETED_FILES, result.getParam(AI_P_TURN_DELETED_FILES));
            // 标准结果信封原样透传：工具执行器只校验/透传，不做转换
            if (result.containsParam(AI_P_AGENTRESULT))
                ret.setParam(AI_P_AGENTRESULT, result.getParam(AI_P_AGENTRESULT));
        }
        // 直出标志：自身配置 directOutput，或下游已传 finalAnswer（链式传播——a→b→c 委托链中 c 的直出意图逐层上递）
        if (directOutput || (result != null && result.parseBoolean(AI_P_FINALANSWER, false))) {
            ret.setParam(AI_P_FINALANSWER, true);
        }
        return ret;
    }

    protected TLMsg stopChat(Object fromWho, TLMsg msg) {
        String sid = resolveSessionId(msg, "default");
        boolean cascade = msg.parseBoolean("cascade", false);
        cancelFlags.computeIfAbsent(sid, k -> new java.util.concurrent.atomic.AtomicBoolean()).set(true);
        // 1) 取消在途 LLM HTTP。cascade 也发：provider 的 cancel 已按 sessionId tag 精确匹配
        //    （TLLlmProvider.cancel），按各 sid 逐个取消不会再误杀其他会话；跳过反而会让
        //    组/工作流派生 sid 的非流式调用只能等 interrupt——interrupt 打不断 OkHttp 阻塞读，
        //    停止要等到本次 HTTP 返回/超时。
        if (llmProvider != null) {
            String cancelUid = msg.getStringParam("userId", msg.getStringParam(AI_P_USERID, null));
            // 对话 Agent 的 stop 级联到派生业务会话（biz:<sid>）的在途 LLM 调用（先发派生，再发自身）
            if (!TLAiAgentParamString.isInternalSessionId(sid)) {
                TLMsg cancelDerived = createMsg().setAction(LLM_CANCEL)
                        .setParam(AI_P_SESSIONID, INTERNAL_SESSION_PREFIX + sid);
                if (cancelUid != null && !cancelUid.isEmpty())
                    cancelDerived.setParam("userId", cancelUid);
                putMsg(llmProvider, cancelDerived);
            }
            TLMsg cancelMsg = createMsg().setAction(LLM_CANCEL).setParam(AI_P_SESSIONID, sid);
            if (cancelUid != null && !cancelUid.isEmpty()) cancelMsg.setParam("userId", cancelUid);
            putMsg(llmProvider, cancelMsg);
        }
        // 2) C：杀掉该会话 worker 线程派生的外部进程。
        //    并行工具跑在工具线程（ThreadTask）而非 chat worker 线程，按线程 kill 命中不了 →
        //    同时按会话 scope kill（工具执行时以 sessionId 登记）。对话 Agent 级联派生会话。
        Thread worker = chatThreads.get(sid);
        int killed = TLProcessRegistry.killByThread(worker);
        killed += TLProcessRegistry.killByScope(sid);
        if (!TLAiAgentParamString.isInternalSessionId(sid))
            killed += TLProcessRegistry.killByScope(INTERNAL_SESSION_PREFIX + sid);
        if (killed > 0) {
            putLog("stopChat killed " + killed + " process(es): sessionId=" + sid, LogLevel.INFO);
        }
        // 3) B：中断 worker 线程。复核登记仍是同一个线程再打断：cleanup 摘除登记后
        //    迟到的 interrupt 会落到线程池的下一个任务上（线程复用，中断标志不自动清）。
        if (worker != null && chatThreads.get(sid) == worker) {
            worker.interrupt();
        }
        // 4) 取消并行工具线程（委托给 ToolExecutor）
        if (toolExecutor != null) {
            TLMsg cancelMsg = createMsg().setAction(TODOOLECANCEL)
                    .setParam(AI_P_SESSIONID, sid);
            String usr = msg.getStringParam("userId", null);
            if (usr != null) cancelMsg.setParam("userId", usr);
            putMsg(toolExecutor, cancelMsg);
        }
        putLog("stopChat requested: sessionId=" + sid + " cascade=" + cascade, LogLevel.INFO);
        return createMsg().setParam(RESULT, true).setParam(AI_P_SESSIONID, sid);
    }

    /**
     * 完整的chat循环：
     * 1. 获取/构建上下文
     * 2. 收集skill function定义
     * 3. 发送到LLM
     * 4. 如果有tool_calls → 执行skills → 结果送回LLM（循环）
     * 5. 返回最终文本响应
     */
    @SuppressWarnings("unchecked")
    protected TLMsg chat(Object fromWho, TLMsg msg) {
        return doChat(fromWho, msg);
    }

    /** 一轮聊天的上下文工厂：ID 一次算定（上游透传 > resumeRoundId > 新生成）。 */
    private ChatRunContext newContext(Object fromWho, TLMsg msg,
                                      StreamSink sink, boolean preBegan) {
        // 防御：调用方漏带 _chatRequest 时构造器里的 msg.getSystemParam 会 NPE。异常若逃出
        // try/finally，chatStream 已 sessionRoundBegin 的计数就永远漏掉（会话永久"忙"，
        // 后台任务结果再也不会 flush）。空 msg 交给 prepareChat 的 "missing userMessage" 出口收尾。
        if (msg == null) {
            putLog("runChat: null chat request (missing _chatRequest), treated as empty message",
                    LogLevel.WARN);
            msg = createMsg();
        }
        String sessionId = resolveSessionId(msg, "default");
        String rootSid = TLMsgUtils.getSystemParamNonEmpty(msg, "rootSessionId", sessionId);
        String upstreamRoundId = TLMsgUtils.getSystemParamNonEmpty(msg, AI_P_ROUNDID, "");
        // resumeRoundId 为空串（老数据无 roundId）不能直接当本轮 id：空 roundId 会让该会话
        // 所有轮次按 roundId="" 落盘，assembleSession 的 last-wins 把它们覆盖成一轮
        String resumeRoundId = msg.getStringParam("resumeRoundId", "");
        if ("null".equals(resumeRoundId)) resumeRoundId = "";
        String roundId = !upstreamRoundId.isEmpty() ? upstreamRoundId
                : (!resumeRoundId.isEmpty() ? resumeRoundId : "r_" + System.currentTimeMillis());
        ChatRunContext ctx = new ChatRunContext(fromWho, msg, sessionId, rootSid, roundId,
                sink, preBegan);
        ctx.noHistory = noHistory;
        // 过程汇报路由：父端点/路径/深度由调用方经入口消息 systemArgs 注入（executeAsTool / 工作流节点）；
        // 缺省=根（会话 agent），自己的端点登记进弱引用注册表，供子 agent 直接 putMsg 回来。
        TLAgentReport.Route route = TLAgentReport.routeFor(name, msg);
        ctx.reportTo = route.reportTo;
        ctx.agentPath = route.agentPath;
        ctx.reportDepth = route.depth;
        ctx.selfEndpoint = name + "#" + sessionId + "#" + roundId + "#" + System.nanoTime();
        TLAgentReport.registerEndpoint(ctx.selfEndpoint, this);
        return ctx;
    }

    /** 可空字符串参数回落：null/空串视为未配置 */
    private static String nonEmpty(String v, String def) {
        return (v == null || v.isEmpty()) ? def : v;
    }

    /**
     * 统一 sessionId 取值：systemArgs 优先（chat 的既有契约），缺失/空串再回落 args
     * （stopChat 的既有契约），最后用默认值。避免 doChat/chatStream 用 getSystemParam、
     * stopChat 用 getStringParam 时，同一消息在两条路径算出不同 key。
     */
    static String resolveSessionId(TLMsg msg, String defaultValue) {
        if (msg == null) return defaultValue;
        String sid = TLMsgUtils.getSystemParamNonEmpty(msg, AI_P_SESSIONID, null);
        if (sid == null || sid.isEmpty()) sid = msg.getStringParam(AI_P_SESSIONID, null);
        if (sid == null || sid.isEmpty() || "null".equals(sid)) return defaultValue;
        return sid;
    }

    /**
     * 预处理：会话/锁/监控/记忆召回/断点恢复/模板替换/toolDefs/推理 prompt。
     * 流式与非流式共用；只把结果写进 ctx，不执行 LLM 循环。
     */
    private void prepareChat(ChatRunContext ctx) {
        TLMsg msg = ctx.msg;
        String sessionId = ctx.sessionId;

        if (llmProvider == null) {
            ctx.terminalResult = createMsg().setParam(RESULT, false)
                    .setParam(AI_P_RESPONSE, "LLM Provider 未就绪，请检查 API Key 和余额后重启");
            return;
        }
        // 标准输入信封：显式 agentInput（人入口/上层 Agent 传递）走归一化+确定性渲染；
        // 旧 userMessage 路径不改模型看到的文本（兼容），仅内部归一化一份供框架使用。
        Object rawInput = msg.getParam(AI_P_AGENTINPUT);
        if (rawInput instanceof Map) {
            List<String> inputErrors = new ArrayList<>();
            @SuppressWarnings("unchecked")
            Map<String, Object> normalized =
                    TLAgentInput.normalize((Map<String, Object>) rawInput, inputErrors);
            if (normalized == null || !inputErrors.isEmpty()) {
                String err = "invalid agentInput: " + String.join("; ", inputErrors);
                ctx.terminalResult = createMsg().setParam(RESULT, false)
                        .setParam(AI_P_ERRORCODE, ERRORCODE_INVALID_AGENT_INPUT)
                        .setParam(AI_P_RESPONSE, err);
                return;
            }
            ctx.agentInput = normalized;
            ctx.userMessage = TLAgentInput.renderForPrompt(normalized);
        } else if (rawInput != null) {
            String err = "invalid agentInput: must be object";
            ctx.terminalResult = createMsg().setParam(RESULT, false)
                    .setParam(AI_P_ERRORCODE, ERRORCODE_INVALID_AGENT_INPUT)
                    .setParam(AI_P_RESPONSE, err);
            return;
        }
        // 固定任务前缀：普通 agent / 工作流下游节点都经此生效
        if (params != null && params.get("task") != null && !params.get("task").trim().isEmpty()) {
            ctx.userMessage = params.get("task").trim() + "\n\n" + ctx.userMessage;
        }
        // getStringParam 对 present-but-empty 返回空串：空 model 会让请求体 model="" 直接 400，
        // 空 reasoningMode 会绕过下面的 "off" 判定。空值一律按"未配置"回落默认。
        ctx.model = nonEmpty(msg.getStringParam(AI_P_MODEL, ""), providerDefaultModel());
        ctx.temperature = msg.getDoubleParam(AI_P_TEMPERATURE, defaultTemperature);
        ctx.maxTokens = msg.getIntParam(AI_P_MAXTOKENS, defaultMaxTokens);
        ctx.reasoningMode = nonEmpty(msg.getStringParam(AI_P_REASONING_MODE, ""), reasoningMode);
        ctx.reasoningVisible = msg.parseBoolean(AI_P_REASONING_VISIBLE, reasoningVisible);
        if ("auto".equals(ctx.reasoningMode)) {
            ctx.reasoningMode = resolveAutoMode(ctx.model);
        }
        if (ctx.userMessage.isEmpty()) {
            ctx.terminalResult = createMsg().setParam(RESULT, false)
                    .setParam(AI_P_RESPONSE, "Error: missing userMessage");
            return;
        }
        if (ctx.agentInput == null) {
            ctx.agentInput = TLAgentInput.fromLegacy(ctx.userMessage, ctx.userId,
                    sessionId, ctx.roundId);
        }

        putLog("Chat start: sessionId=" + sessionId
                + " reasoningMode=" + ctx.reasoningMode, LogLevel.DEBUG);

        // 同会话锁：先拿锁，再写任何会话状态（防止锁失败的并发方覆盖活跃方）。
        // 原实现 putIfAbsent + 发现死线程后 put 覆盖不是原子的：两个并发方都看到同一个
        // 死线程时会各自 put 成功，双双认为自己拿到锁，同会话被两条流水线同时处理。
        // compute 把"判活 + 抢占"压成一个原子操作。
        final Thread me = Thread.currentThread();
        // 同线程重入（如 msgTool 路由回自身 chat、自引用 executeAsTool）：锁已被本线程持有，
        // compute 会返回 me。此时本层是"继承"外层锁而非真正获取，收尾时不得释放——否则内层
        // chatThreads.remove 会把外层还在使用的锁删掉，其他线程即可并发进入同一会话。
        boolean alreadyOwned = chatThreads.get(sessionId) == me;
        Thread winner;
        // 线程登记与取消标志取引用必须和 sessionRoundBegin 同用一把会话锁：
        // clearSessionRuntime 的"判空闲 + 清 map"只有与这些状态变更互斥，才不会在两步
        // 之间把新轮的运行态删掉（count/锁对象被删 → 同会话两把锁，轮次互斥失效）。
        SessionLockEntry prepLock = acquireSessionLock(sessionId);
        try {
            synchronized (prepLock.monitor) {
                winner = chatThreads.compute(sessionId, (k, cur) ->
                        (cur == null || !cur.isAlive()) ? me : cur);
                if (winner == me) {
                    // 取消标志：异步入口（preBegan）已由 chatStream 在提交 worker 前复位，
                    // 这里再复位会抹掉该窗口内到达的 /stop（worker 启动晚于入口返回，interrupt
                    // 因 chatThreads 尚未登记而落空）。同步入口在拿到锁之后才复位——忙拒绝的
                    // 并发请求不能清掉正在运行轮次的停止信号。
                    ctx.cancelled = cancelFlags.computeIfAbsent(sessionId,
                            k -> new java.util.concurrent.atomic.AtomicBoolean());
                    if (!ctx.preBegan) ctx.cancelled.set(false);
                }
            }
        } finally {
            releaseSessionLock(sessionId, prepLock);
        }
        if (winner != me) {
            ctx.terminalResult = createMsg().setParam(RESULT, false)
                    .setParam(AI_P_RESPONSE, "会话使用中：该会话已有对话正在进行，请等待其完成")
                    .setParam(AI_P_SESSIONID, sessionId);
            return;
        }
        ctx.lockAcquired = !alreadyOwned;

        currentChatUserId.set(ctx.userId);

        // IGNOREMODULEISNULL：监控是可选模块，未配置时不能走 putMsg 的默认
        // "模块不存在即 shutdown(-1)" 分支把整个应用带走
        putMsg(M_AGENTMONITOR, createMsg().setAction("register")
                .setParam(AI_P_SESSIONID, sessionId)
                .setParam("rootSessionId", ctx.rootSid)
                .setParam(AI_P_USERID, ctx.userId)
                .setParam("agentName", getName())
                .setSystemParam(IGNOREMODULEISNULL, true));
        ctx.monitorRegistered = true;

        traceStage(sessionId, ctx.rootSid, ctx.roundId, "roundStart",
                ctx.userMessage, 0, ctx.userMessage, null);
        if (!ctx.preBegan) {
            sessionRoundBegin(sessionId);   // preBegan=true 时由入口（chatStream）已登记
        }
        ctx.roundBegan = true;

        // ==== 记忆召回 ====
        TLMsg beforeResult = (TLMsg) msg.getSystemParam(PRERESULT);
        if (beforeResult != null && beforeResult.containsParam(AI_P_MEMORYRESULT)) {
            List<TLMemoryEntry> entries = (List<TLMemoryEntry>)
                    beforeResult.getListParam(AI_P_MEMORYRESULT, null);
            if (entries != null && !entries.isEmpty()) {
                ctx.memoryContext = buildMemoryContext(entries);
            }
        }
        // 作为工具被上层 Agent 调用（SKILL_EXECUTE）时不会触发 beforeMsgTable 的
        // recallAgentMemory 钩子：配置 autoRecallMemory 的 Agent 在此兜底召回长期记忆
        //（直接 chat/chatStream 已由钩子注入 PRERESULT，不会重复召回）。
        if (ctx.memoryContext == null && autoRecallMemory && memoryStores != null
                && !memoryStores.isEmpty()) {
            try {
                TLMsg recallReq = createMsg()
                        .setParam(AI_P_USERMESSAGE, ctx.userMessage)
                        .setSystemParam(AI_P_SESSIONID, sessionId)
                        .setSystemParam("userId", ctx.userId);
                TLMsg rr = recallAgentMemory(ctx.fromWho, recallReq);
                @SuppressWarnings("unchecked")
                List<TLMemoryEntry> entries = rr != null
                        ? (List<TLMemoryEntry>) rr.getListParam(AI_P_MEMORYRESULT, null) : null;
                if (entries != null && !entries.isEmpty()) {
                    ctx.memoryContext = buildMemoryContext(entries);
                }
            } catch (Exception e) {
                putLog("autoRecallMemory failed: " + e, LogLevel.WARN);
            }
        }

        prepareHistory(ctx);
        if (ctx.terminalResult != null) return;

        // 上一轮被用户主动停止：把 stopped 断点状态注入本轮发送视图，让模型自行判断
        // 用户是否在"继续"（对话语义，不靠命令）；注入后消费该断点（只服务紧接的下一轮）。
        appendStoppedResumeContext(ctx);

        // 对话开始即保存 checkpoint 轮（含用户消息）
        notifySessionManager(createMsg()
                .setAction("sessionUpdated")
                .setParam("sessionId", sessionId)
                .setParam("userId", ctx.userId)
                .setParam("agentName", name)
                .setParam("roundId", ctx.roundId)
                .setParam("messages", roundMessages(ctx))
                .setParam("model", ctx.model)
                .setParam("temperature", ctx.temperature)
                .setParam("maxTokens", ctx.maxTokens)
                .setParam("userMessage", ctx.userMessage));

        // 模板变量替换（LLMINPUT 分支也覆盖）；日期/正则静态复用（均线程安全）。
        // 只替换 system 与本轮增量：历史轮次里的用户文本/工具输出不做二次替换——否则历史
        // 会被改写并随 saveContextHistory 回存（{{task}}/{{model}} 之类还会把 agent 参数
        // 值带进上下文）。system prompt 的 {{userWorkspace}} 等模板不受影响。
        String nowStr = java.time.LocalDateTime.now().format(VAR_DATE_FMT);
        applyTemplateVars(ctx.history, ctx.msgStartIdx,
                key -> resolveVar(key, msg, sessionId, nowStr));

        // 黑盒消息接口之一：向工具模块索取 LLM 函数定义列表。
        // putMsg 在异常/模块不可用时可能返回 null——空工具集也比 NPE 收尾好。
        TLMsg frDefsMsg = putMsg(toolManager, createMsg().setAction(AGENT_GETFUNCTIONDEFS)
                .setParam("userId", ctx.userId)
                .setParam(AI_P_SESSIONID, sessionId)
                .setParam("rootSessionId", ctx.rootSid)
                .setParam(AI_P_ROUNDID, ctx.roundId)
                .setParam("agentName", name));
        if (frDefsMsg == null)
            putLog("AGENT_GETFUNCTIONDEFS returned null, proceed without tools", LogLevel.WARN);
        List<TLFunctionDefinition> fetchedDefs = frDefsMsg != null
                ? (List<TLFunctionDefinition>) frDefsMsg.getListParam(AI_P_FUNCTIONDEFS, new ArrayList<>())
                : new ArrayList<>();
        // 拷贝一份再追加内置 submit_result：不能改 toolManager 返回的（可能是其缓存）列表
        ctx.toolDefs = fetchedDefs == null ? new ArrayList<>() : new ArrayList<>(fetchedDefs);
        injectSubmitResultToolDef(ctx.toolDefs);

        // ==== prompt 模式：注入 💭 推理引导到 system prompt ====
        // head 插入时同步后移本轮增量起点（否则本轮落盘多取一条上一轮消息/首轮含 system）
        ctx.msgStartIdx = injectReasoningPrompt(
                ctx.history, ctx.reasoningMode, ctx.toolDefs, ctx.msgStartIdx);
    }

    /**
     * 用户主动停止后：把 stopped 断点状态注入本轮发送视图（瞬态，不落 history/会话存储），
     * 由模型自行判断用户是否在"继续"上一轮未完成的工作（对话语义，不靠命令/按钮）。
     * 注入后立即消费该 stopped 轮（只服务紧接的下一轮；新任务也视为已放弃）。
     * 仅对参与会话记录的 agent（enableCheckpoint）且非断点恢复的普通新轮生效——
     * 工作流节点等 noHistory 子 agent 不读、不消费父会话的 stopped 断点。
     */
    private void appendStoppedResumeContext(ChatRunContext ctx) {
        if (!enableCheckpoint || sessionManagerName == null || sessionManagerName.isEmpty()) return;
        if (ctx.resumedFromCheckpoint) return;
        try {
            TLMsg req = createMsg().setAction("findStoppedRound")
                    .setParam("sessionId", ctx.sessionId)
                    .setParam("userId", ctx.userId);
            req.setSystemParam(IGNOREMODULEISNULL, true);
            TLMsg r = putMsg(sessionManagerName, req);
            if (r == null || !r.parseBoolean(RESULT, false)) return;
            String stoppedRoundId = r.getStringParam("roundId", "");
            if (stoppedRoundId.isEmpty()) return;

            // "继续"是明确续跑意图：直接自动恢复该停止轮里被中断的组/工作流 run，
            // 不再依赖模型是否记得传 resumeStoppedRound（2026-12-12 用户反馈：
            // "重新发起"被模型当新任务，导致新 run 重跑已完成成员）。
            if (isContinueIntent(ctx.userMessage)) {
                TLConversationHistory userEntry = ctx.msgStartIdx < ctx.history.size()
                        ? ctx.history.get(ctx.msgStartIdx) : null;
                long baseSeq = maxSeqOf(ctx.history);
                List<TLConversationHistory> injected = autoResumeStoppedRound(ctx, stoppedRoundId);
                if (ctx.terminalResult != null) return;
                if (!injected.isEmpty()) {
                    int insertAt = userEntry != null
                            ? indexOfIdentity(ctx.history, userEntry, 1) : ctx.history.size();
                    long seq = baseSeq;
                    for (TLConversationHistory h : injected) h.setSeq(++seq);
                    ctx.history.addAll(insertAt, injected);
                    ctx.msgStartIdx = insertAt;
                    String note = "【上一轮被用户停止，已自动从断点继续】\n"
                            + "已完成的节点/成员没有重跑；续跑结果已作为工具结果注入上下文。"
                            + "请基于该结果继续回答用户，不要重复调用或重跑。\n";
                    ctx.memoryContext = ctx.memoryContext == null || ctx.memoryContext.isEmpty()
                            ? note : note + "\n\n" + ctx.memoryContext;
                    consumeStoppedRound(ctx, stoppedRoundId);
                    putLog("Stopped round auto-resumed: sessionId=" + ctx.sessionId
                            + " stoppedRound=" + stoppedRoundId
                            + " injected=" + injected.size(), LogLevel.INFO);
                    return;
                }
            }

            // 未完成任务清单（扫描全量历史的最新 todo 结果，含上一轮）
            String unfinished = TLTodoReminder.latestUnfinishedItems(ctx.history, -1);
            String block = buildStoppedResumeBlock(stoppedRoundId, unfinished);
            ctx.memoryContext = ctx.memoryContext == null || ctx.memoryContext.isEmpty()
                    ? block : block + "\n\n" + ctx.memoryContext;
            putLog("Stopped-resume context injected: sessionId=" + ctx.sessionId
                    + " stoppedRound=" + stoppedRoundId, LogLevel.DEBUG);
            // 消费：本轮无论被判定为继续还是新任务，stopped 断点只服务紧接的下一轮
            consumeStoppedRound(ctx, stoppedRoundId);
        } catch (Exception e) {
            putLog("Stopped-resume context build failed: " + e, LogLevel.WARN);
        }
    }

    /** 消费停止轮（只服务紧接的下一轮）。 */
    private void consumeStoppedRound(ChatRunContext ctx, String stoppedRoundId) {
        TLMsg consume = createMsg().setAction("consumeStoppedRound")
                .setParam("sessionId", ctx.sessionId)
                .setParam("userId", ctx.userId)
                .setParam("roundId", stoppedRoundId);
        consume.setSystemParam(IGNOREMODULEISNULL, true);
        putMsg(sessionManagerName, consume);
    }

    /** 自动恢复停止轮里的组/工作流 run；返回待注入的 assistant(tool_calls)+tool 消息。 */
    private List<TLConversationHistory> autoResumeStoppedRound(ChatRunContext ctx,
                                                              String stoppedRoundId) {
        List<TLConversationHistory> out = new ArrayList<>();
        if (controlCenterName == null || controlCenterName.isEmpty()) return out;
        out.addAll(recoverInterruptedWorkflows(ctx, ctx.history, stoppedRoundId, true));
        if (ctx.terminalResult != null) return new ArrayList<>();
        out.addAll(recoverInterruptedGroups(ctx, ctx.history, out, stoppedRoundId, true));
        if (ctx.terminalResult != null) return new ArrayList<>();
        return out;
    }

    /**
     * "继续"意图识别（保守）：明确的新任务/重做词直接否决；短句含继续/接着/断点/
     * 上一轮/刚才/未完成才认定。长句或含糊表述交回模型判断（保留原停止提示）。
     */
    static boolean isContinueIntent(String message) {
        if (message == null) return false;
        String m = message.trim().toLowerCase();
        if (m.isEmpty()) return false;
        if (m.contains("不要继续") || m.contains("别继续") || m.contains("不用继续")
                || m.contains("重新") || m.contains("重做") || m.contains("重来")
                || m.contains("新任务") || m.contains("换成")) return false;
        String[] exact = {"继续", "继续吧", "接着", "接着吧", "接着来",
                "continue", "resume", "go on", "keep going"};
        for (String e : exact) if (m.equals(e)) return true;
        return m.length() <= 30 && (m.contains("继续") || m.contains("接着")
                || m.contains("断点") || m.contains("上一轮") || m.contains("刚才")
                || m.contains("未完成") || m.contains("where we left")
                || m.contains("from where"));
    }

    /** 删除历史里指定 toolCallId 的 assistant(tool_calls) 调用与 tool 结果（停止轮的旧交换）。 */
    static void removeToolExchange(List<TLConversationHistory> history, String toolCallId) {
        if (history == null || toolCallId == null || toolCallId.isEmpty()) return;
        for (int i = history.size() - 1; i >= 0; i--) {
            TLConversationHistory h = history.get(i);
            if (h != null && h.getRole() == TLConversationHistory.Role.tool
                    && toolCallId.equals(h.getToolCallId())) history.remove(i);
        }
        for (int i = history.size() - 1; i >= 0; i--) {
            TLConversationHistory h = history.get(i);
            if (h == null || h.getRole() != TLConversationHistory.Role.assistant
                    || h.getToolCalls() == null) continue;
            List<TLToolCall> remaining = new ArrayList<>();
            boolean removed = false;
            for (TLToolCall tc : h.getToolCalls()) {
                if (tc != null && toolCallId.equals(tc.getId())) removed = true;
                else remaining.add(tc);
            }
            if (!removed) continue;
            if (remaining.isEmpty()) history.remove(i);
            else h.setToolCalls(remaining);
        }
    }

    private static long maxSeqOf(List<TLConversationHistory> history) {
        long seq = 0;
        if (history == null) return seq;
        for (TLConversationHistory h : history) {
            if (h != null && h.getSeq() > seq) seq = h.getSeq();
        }
        return seq;
    }

    /**
     * "上一轮被用户停止"断点状态 system 段（包级可见供自测直接验证）。
     * 只描述事实与继续方式，是否继续由模型结合用户消息自行判断。
     */
    static String buildStoppedResumeBlock(String stoppedRoundId, String unfinishedTodo) {
        StringBuilder sb = new StringBuilder("【上一轮被用户停止（可继续）】\n");
        sb.append("上一轮已执行的内容都在上下文中。若用户是在要求继续上一轮未完成的工作：")
                .append("请从断点继续，不要重做已完成的部分。\n");
        sb.append("· 需要继续工作流时：重新调用相应的工作流工具，并在参数里带上 resumeStoppedRound=\"")
                .append(stoppedRoundId)
                .append("\"——宿主会用同一 run 从快照续跑（已完成节点不重跑），不会新建 run；")
                .append("若该工作流停在审批节点，请提示用户先在「🧩 工作流」面板批准。\n");
        sb.append("· 需要继续 Agent 组时：重新调用对应的组工具，并在参数里带上 resumeStoppedRound=\"")
                .append(stoppedRoundId)
                .append("\"——宿主会用同一 run 从最后完成的成员继续（已完成成员不重跑）；")
                .append("组未启用 checkpoint 时该参数无效。\n");
        if (unfinishedTodo != null && !unfinishedTodo.isEmpty()) {
            sb.append("· 任务清单未完成项：\n").append(unfinishedTodo).append('\n');
        }
        sb.append("若用户开始的是新任务，请忽略本提示，按新任务处理。");
        return sb.toString();
    }

    /**
     * 构建本轮 history：断点恢复 / LLM 直入 / 正常三分支。
     * 审批恢复的重工具执行仍在这里（与非流式语义一致）。
     */
    @SuppressWarnings("unchecked")
    private void prepareHistory(ChatRunContext ctx) {
        TLMsg msg = ctx.msg;
        String sessionId = ctx.sessionId;
        List<TLConversationHistory> history;
        int msgStartIdx = 0;
        boolean resumedFromCheckpoint = false;
        String model = ctx.model;
        double temperature = ctx.temperature;
        int maxTokens = ctx.maxTokens;

        boolean resume = msg.parseBoolean("resume", false);
        ctx.resume = resume;

        // resume 语义成立的前提：调用方已把断点历史载入。TLAgentService 在 loadSession
        // 失败时不设置 history——此前会静默落入正常分支（context 为空 → 当新对话跑），
        // 恢复失败被伪装成成功。llmInput 直入是另一条独立通道，不在此守卫内。
        if (resume && !msg.containsParam("history") && !msg.containsParam(AI_P_LLMINPUT)) {
            ctx.terminalResult = createMsg().setParam(RESULT, false)
                    .setParam(AI_P_RESPONSE, "断点恢复失败：会话数据不可用");
            return;
        }

        // 原轮已有消息块（service 从 loadSession 透传）：恢复轮的落盘前缀，防 last-wins 丢历史
        if (msg.containsParam("resumeRoundMessages")) {
            Object rm = msg.getParam("resumeRoundMessages");
            if (rm instanceof List) ctx.resumeRoundMessages = (List<TLConversationHistory>) rm;
        }

        if (resume && msg.containsParam("history")) {
            // resume=true 且调用方已传入 history → 从断点/历史会话恢复
            @SuppressWarnings("unchecked")
            List<TLConversationHistory> loadedHistory =
                    (List<TLConversationHistory>) msg.getParam("history");
            // containsParam 只看 key 是否存在：调用方可能显式传 history=null。
            // withContextSystem(null) 返回 null，后续 history.size() 会 NPE 成 "Agent error: null"。
            if (loadedHistory == null) {
                ctx.terminalResult = createMsg().setParam(RESULT, false)
                        .setParam(AI_P_RESPONSE, "断点恢复失败：history 为空");
                return;
            }
            String resumeState = msg.getStringParam("resumeState", SESSION_STATE_CHECKPOINT);
            if (SESSION_STATE_PENDING_APPROVAL.equals(resumeState)) {
                // ==== pending_approval 断点恢复 ====
                history = withContextSystem(loadedHistory);
                msgStartIdx = history.size();
                model = nonEmpty(msg.getStringParam("resumeModel", ""), model);
                temperature = msg.getDoubleParam("resumeTemperature", temperature);
                maxTokens = msg.getIntParam("resumeMaxTokens", maxTokens);
                resumedFromCheckpoint = true;

                TLToolCall savedTc = msg.containsParam("pendingToolCall")
                        ? (TLToolCall) msg.getParam("pendingToolCall") : null;
                String savedApprovalId = msg.getStringParam(AI_P_APPROVAL_ID, "");

                // 决策只信审批模块终态（不再接受调用方消息里的 approvalDecision 覆盖）：
                // 否则任何能发 resume 消息的调用方只要带 approvalDecision=approved 就能跳过
                // 静态审批并执行 pendingToolCall。同时校验审批记录所属会话与工具调用，
                // 防止拿同用户其他会话的 approvalId / 伪造 pendingToolCall 重放。
                TLMsg approvalState = queryApproval(savedApprovalId);
                String decision;
                if (approvalState == null) {
                    decision = "pending";
                } else {
                    String verifyFail = verifyApprovalResume(approvalState, savedTc,
                            sessionId, ctx.rootSid, ctx.userId);
                    if (verifyFail != null) {
                        putLog("Approval resume verification failed: approvalId=" + savedApprovalId
                                + " " + verifyFail, LogLevel.WARN);
                        ctx.terminalResult = createMsg().setParam(RESULT, false)
                                .setParam(AI_P_RESPONSE, "审批记录校验失败：与当前会话或待执行工具调用不匹配，拒绝恢复")
                                .setParam(AI_P_SESSIONID, sessionId);
                        return;
                    }
                    decision = approvalState.getStringParam("decision", "pending");
                }
                // 免复批来源按审批记录 ruleId 三分支回填：path_access / policy_unclassified / static。
                // 旧实现只认 path_access，其余一律 static——policy_unclassified 批准后恢复既会再触发
                // 一次 policy 审批（死循环），又会误跳过静态审批门禁。查询失败/gate 不可用按 static 兼容。
                String approvalOrigin = approvalResumeOrigin(approvalState);
                if ("approved".equals(decision) && savedTc != null) {
                    @SuppressWarnings("unchecked")
                    java.util.Map<String, Object> modifiedArgs = approvalState != null
                            ? approvalState.getMapParam(AI_P_APPROVAL_MODIFIEDARGS, null) : null;
                    if (modifiedArgs != null && !modifiedArgs.isEmpty()) {
                        savedTc.setArguments(modifiedArgs);
                    }
                    java.util.List<TLToolCall> singleTc = new java.util.ArrayList<>();
                    singleTc.add(savedTc);
                    history.add(new TLConversationHistory(
                            TLConversationHistory.Role.assistant, singleTc));
                    TLMsg frResolveMsg = putMsg(toolManager, createMsg().setAction(AGENT_RESOLVETOOLCALLS)
                            .setParam(AI_P_TOOLCALLS, singleTc)
                            .setParam("userId", ctx.userId)
                            .setParam(AI_P_SESSIONID, sessionId)
                            .setParam("rootSessionId", ctx.rootSid)
                            .setParam(AI_P_ROUNDID, ctx.roundId)
                            .setParam("agentName", name));
                    if (frResolveMsg == null)
                        putLog("Approval resume resolveToolCalls returned null", LogLevel.WARN);
                    List<TLToolExecutor.ToolTask> singleTask = frResolveMsg != null
                            ? (List<TLToolExecutor.ToolTask>) frResolveMsg.getListParam("tasks", new ArrayList<>())
                            : new ArrayList<>();
                    if (singleTask.size() > 1) {
                        putLog("Approval resume resolved to " + singleTask.size()
                                + " tasks; 免复批 bypass covers single-task batches only", LogLevel.WARN);
                    }
                    String execId2 = sessionId + "_resume_" + System.nanoTime();
                    Object resumeIdemScope = msg.getSystemParam(AI_P_IDEMPOTENCY_SCOPE, null);
                    TLMsg resumeExecMsg = createMsg().setAction(TODOOLEXECUTE)
                            .setParam("tasks", singleTask)
                            .setSystemParam("executionId", execId2)
                            .setSystemParam(AI_P_SESSIONID, sessionId)
                            .setSystemParam("userId", ctx.userId)
                            .setSystemParam("rootSessionId", ctx.rootSid)
                            .setSystemParam(AI_P_ROUNDID, ctx.roundId)
                            .setSystemParam(AI_P_APPROVAL_DECISION, "approved")   // 免复批
                            .setSystemParam(AI_P_APPROVAL_ORIGIN, approvalOrigin);  // 只跳过来源门禁
                    if (resumeIdemScope != null && !String.valueOf(resumeIdemScope).trim().isEmpty())
                        resumeExecMsg.setSystemParam(AI_P_IDEMPOTENCY_SCOPE, String.valueOf(resumeIdemScope));
                    for (String dk : new String[]{AI_P_DYNAMIC_DEPTH, AI_P_PARENT_PLAN_ID, AI_P_PARENT_TASK_ID}) {
                        Object dv = msg.getSystemParam(dk, null);
                        if (dv != null) resumeExecMsg.setSystemParam(dk, dv);
                    }
                    TLMsg singleExecResult = singleTask.isEmpty() ? null
                            : putMsg(toolExecutor, resumeExecMsg);
                    List<TLAttachmentRef> pendingImages = new ArrayList<>();
                    TLToolExecutor.ToolResult singleResult = null;
                    if (singleExecResult != null) {
                        @SuppressWarnings("unchecked")
                        List<TLToolExecutor.ToolResult> singleResults =
                                (List<TLToolExecutor.ToolResult>) singleExecResult.getListParam("results", null);
                        if (singleResults != null && !singleResults.isEmpty())
                            singleResult = singleResults.get(0);
                    }
                    TLToolExecutor.ToolResult restoreResult = singleResult;
                    if (restoreResult == null) {
                        // 空 output 会让模型以为"工具成功但没内容"；给明确失败原因，
                        // 至少能判断是执行器无响应/任务被取消，而不是继续编造结果
                        restoreResult = new TLToolExecutor.ToolResult(savedTc.getId(),
                                "[审批恢复] 工具 " + savedTc.getFunctionName()
                                        + " 执行未返回结果（执行器无响应或任务被取消）");
                    }
                    toolResultAppender.appendOne(history, savedTc.getFunctionName(), restoreResult,
                            sessionId, ctx.userId, pendingImages);
                    attachments.flushToolImages(history, pendingImages);
                    putLog("Approval resumed: approved → tool executed: " + savedTc.getFunctionName(),
                            LogLevel.INFO);
                } else if ("approved".equals(decision)) {
                    putLog("Approval resumed but pendingToolCall missing: approvalId=" + savedApprovalId, LogLevel.ERROR);
                    history.add(new TLConversationHistory(
                            TLConversationHistory.Role.user,
                            "（上一操作无法恢复：审批已通过但断点工具调用缺失。如需执行请重新发起。）"));
                } else if ("rejected".equals(decision)) {
                    // 拒绝原因以审批记录为准（调用方入参可伪造展示文案），记录缺失才回落消息参数
                    String reason = approvalState != null
                            ? approvalState.getStringParam(AI_P_APPROVAL_REJECTREASON, "") : "";
                    if (reason == null || reason.isEmpty()) {
                        reason = msg.getStringParam(AI_P_APPROVAL_REJECTREASON, "用户拒绝");
                    }
                    history.add(new TLConversationHistory(
                            TLConversationHistory.Role.user,
                            "（上一操作已被拒绝：" + reason + "。请寻找替代方案。）"));
                    // 嵌套审批被拒：清理主控派生会话里残留的 pending_approval 开态轮
                    discardDerivedPendingApproval(ctx);
                    putLog("Approval resumed: rejected → reason=" + reason, LogLevel.INFO);
                } else if ("lost".equals(decision)) {
                    String reason = approvalState != null
                            ? approvalState.getStringParam(AI_P_APPROVAL_REJECTREASON, "审批已失效") : "审批已失效";
                    history.add(new TLConversationHistory(
                            TLConversationHistory.Role.user,
                            "（上一操作未执行：审批已失效——" + reason + "。如需执行请重新发起。）"));
                    discardDerivedPendingApproval(ctx);
                    putLog("Approval resumed: lost → reason=" + reason, LogLevel.WARN);
                } else {
                    putLog("Approval still pending on resume: approvalId=" + savedApprovalId, LogLevel.WARN);
                    ctx.terminalResult = createMsg().setParam(RESULT, false)
                            .setParam(AI_P_RESPONSE, "审批请求仍在等待中，approvalId=" + savedApprovalId);
                    ctx.terminalAsFinal = true;
                    return;
                }
            } else {
                // L2: mid-loop checkpoint 恢复 / L1: completed 会话恢复
                // 会话断点恢复并入工作流恢复：本轮若有一个被中断的工作流工具调用，
                // 先用同一 threadId 续跑（已完成节点不重跑），把产出补成
                // assistant(tool_calls)+tool 消息对；它们进入本轮 delta，随 checkpoint 自然落盘。
                List<TLConversationHistory> injected = new ArrayList<>(
                        recoverInterruptedWorkflows(ctx, loadedHistory, ctx.roundId, false));
                if (ctx.terminalResult != null) return;   // 恢复被阻断（如该轮工作流仍在运行）
                // 组级 checkpoint 与工作流并列：两份注入合并后统一计算 msgStartIdx
                injected.addAll(recoverInterruptedGroups(
                        ctx, loadedHistory, injected, ctx.roundId, false));
                if (ctx.terminalResult != null) return;
                history = withContextSystem(loadedHistory);
                // 追加到副本（withContextSystem 返回的新列表），不改调用方传入的 history
                if (!injected.isEmpty()) history.addAll(injected);
                msgStartIdx = injected.isEmpty() ? history.size()
                        : indexOfIdentity(history, injected.get(0), injected.size());
                model = nonEmpty(msg.getStringParam("resumeModel", ""), model);
                temperature = msg.getDoubleParam("resumeTemperature", temperature);
                maxTokens = msg.getIntParam("resumeMaxTokens", maxTokens);
                resumedFromCheckpoint = true;
                putLog("Resumed from checkpoint: sessionId=" + sessionId
                        + " iter=0 historySize=" + history.size()
                        + (injected.isEmpty() ? "" : " injectedResumeMessages=" + injected.size()),
                        LogLevel.INFO);
            }
        } else if (msg.containsParam(AI_P_LLMINPUT)) {
            // LLM 消息直入：调用方已提供完整 messages（如 trace 定点重放）。
            // 输入是"重放起点的消息前缀"；本轮落盘只应记重放新产生的消息——
            // 从 0 记会把前缀整段当成新一轮增量，下次 continue 时与原轮重复膨胀。
            @SuppressWarnings("unchecked")
            List<TLConversationHistory> input =
                    (List<TLConversationHistory>) msg.getParam(AI_P_LLMINPUT);
            history = withContextSystem(input);
            msgStartIdx = history.size();
        } else {
            // 正常流程：从 context 构建历史（全量，摘要模式不 trim）。
            // noHistory 模式：不载入会话历史（每次白纸），但 context 的默认 system 提示词
            // （systemMessage / agent md 注入的 defaultSystemMessage）仍须带上——
            // 旧实现直接给空列表，工作流节点（poemWorkflow 等）的 systemMessage 从未发给模型
            history = ctx.noHistory ? withContextSystem(new ArrayList<>()) : getContextHistory(sessionId);
            // 派生业务会话（biz:<sid>，如对话 Agent 下的主控）：进程重启/内存上下文为空时
            // 从 sessionManager 自动恢复该会话历史，保持跨重启业务上下文连续（仅普通轮；
            // pending_approval 状态的断点轮由恢复路径处理，不在普通上下文里加载）。
            if (!ctx.noHistory && history != null && history.isEmpty()
                    && TLAiAgentParamString.isInternalSessionId(sessionId)) {
                List<TLConversationHistory> restored = loadDerivedSessionHistory(ctx);
                if (restored != null && !restored.isEmpty()) {
                    history = withContextSystem(restored);
                    saveContextHistory(sessionId, history);
                    putLog("Derived session history restored: sessionId=" + sessionId
                            + " messages=" + history.size(), LogLevel.INFO);
                }
            }
            msgStartIdx = history.size();
            // 附件归一化只在此处做：只有本分支才真正构建用户条目
            List<TLAttachmentRef> roundAttachments = attachments.normalize(msg, sessionId, ctx.userId);
            history.add(attachments.buildUserEntry(ctx.userMessage, roundAttachments));
        }

        ctx.history = history;
        ctx.msgStartIdx = msgStartIdx;
        ctx.model = model;
        ctx.temperature = temperature;
        ctx.maxTokens = maxTokens;
        ctx.resumedFromCheckpoint = resumedFromCheckpoint;
    }

    /** 从 sessionManager 读取派生业务会话（biz:<sid>）的持久历史，用于重启后恢复上下文。 */
    private List<TLConversationHistory> loadDerivedSessionHistory(ChatRunContext ctx) {
        if (sessionManagerName == null || sessionManagerName.isEmpty()) return null;
        try {
            TLMsg req = createMsg().setAction("loadSession")
                    .setParam("sessionId", ctx.sessionId)
                    .setParam("userId", ctx.userId);
            req.setSystemParam(IGNOREMODULEISNULL, true);
            TLMsg r = putMsg(sessionManagerName, req);
            if (r == null || !r.parseBoolean(RESULT, false)) return null;
            // 待批断点轮不走普通上下文加载（由 pending_approval 恢复路径处理）
            if (SESSION_STATE_PENDING_APPROVAL.equals(r.getStringParam("state", ""))) return null;
            Object h = r.getParam("history");
            if (!(h instanceof List)) return null;
            List<TLConversationHistory> out = new ArrayList<>();
            for (Object o : (List<?>) h) {
                if (o instanceof TLConversationHistory mh) out.add(mh);
            }
            return out;
        } catch (Exception e) {
            putLog("Derived session history load failed: " + e, LogLevel.WARN);
            return null;
        }
    }

    /** 嵌套审批被拒绝/失效：清理派生业务会话（biz:<sid>）残留的 pending_approval 开态轮。 */
    private void discardDerivedPendingApproval(ChatRunContext ctx) {
        if (ctx == null || sessionManagerName == null || sessionManagerName.isEmpty()) return;
        if (TLAiAgentParamString.isInternalSessionId(ctx.sessionId)) return;
        try {
            TLMsg d = createMsg().setAction("discardOpenRound")
                    .setParam("sessionId", INTERNAL_SESSION_PREFIX + ctx.sessionId)
                    .setParam("userId", ctx.userId)
                    .setParam("state", SESSION_STATE_PENDING_APPROVAL);
            d.setSystemParam(IGNOREMODULEISNULL, true);
            putMsg(sessionManagerName, d);
        } catch (Exception e) {
            putLog("discard derived pending approval round failed: " + e, LogLevel.DEBUG);
        }
    }

    /**
     * 会话断点恢复联动：按 (userId, roundId) 找回本轮被中断的工作流 run，
     * 续跑（或从快照重建已完成产出），返回待注入的 assistant(tool_calls)+tool 消息对。
     *
     * <p>依赖 run.input_json 里的原始 toolId 精确配对（崩溃时断点里通常没有这次
     * assistant(tool_calls)，只补 tool 会被 sanitizeToolPairs 当孤儿删除）。
     * 返回消息由调用方追加进 loadedHistory 并置于 msgStartIdx 之后，随本轮 checkpoint 落盘。</p>
     */
    private List<TLConversationHistory> recoverInterruptedWorkflows(
            ChatRunContext ctx, List<TLConversationHistory> loadedHistory,
            String roundId, boolean removeStoppedExchange) {
        List<TLConversationHistory> out = new ArrayList<>();
        if (roundId == null || roundId.isEmpty()) return out;
        if (controlCenterName == null || controlCenterName.isEmpty()) {
            putLog("Workflow resume skipped: controlCenterName not configured", LogLevel.DEBUG);
            return out;
        }
        TLWorkflowRunSupport.FindResult found =
                TLWorkflowRunSupport.findRuns(this, controlCenterName, ctx.userId, roundId);
        if (!found.ok || found.runs.isEmpty()) {
            if (!found.ok) putLog("Workflow run query failed: " + found.error, LogLevel.DEBUG);
            return out;
        }
        // 停止轮自动续跑：先删掉停止时的旧 tool 交换（其结果是"已中断"），
        // 否则 plan 会按"结果已记录"跳过，无法注入续跑产出。
        if (removeStoppedExchange) {
            for (Map<String, Object> m : found.runs) {
                Object id = m == null ? null : m.get("toolCallId");
                if (id != null) removeToolExchange(loadedHistory, String.valueOf(id));
            }
        }
        TLWorkflowResumeInjector.PlanResult pr =
                TLWorkflowResumeInjector.plan(found.runs, loadedHistory, name);
        if (pr.blockingError != null) {
            ctx.terminalResult = createMsg().setParam(RESULT, false)
                    .setParam(AI_P_RESPONSE, pr.blockingError);
            ctx.terminalAsFinal = true;
            return out;
        }
        for (TLWorkflowResumeInjector.Plan p : pr.plans) {
            if (p.mode == TLWorkflowResumeInjector.Mode.SKIP) continue;
            if (ctx.cancelled() || Thread.currentThread().isInterrupted()) {
                ctx.terminalResult = createMsg().setParam(RESULT, false)
                        .setParam(AI_P_RESPONSE, "已中断");
                ctx.terminalAsFinal = true;
                return out;
            }
            boolean ok = false;
            String message = "";
            String response = "";
            Object uncertain = null;
            String st = p.run.status == null ? "" : p.run.status;
            if ("COMPLETED".equals(st)) {
                // 工作流已完成但结果没来得及写进会话（崩溃窗口）：从快照重建产出，不重跑
                TLMsg oc = TLWorkflowRunSupport.outcome(this, controlCenterName, ctx.userId,
                        p.run.workflowName, p.run.threadId);
                if (oc != null && oc.parseBoolean(RESULT, false)) {
                    ok = true;
                    message = "completed";
                    response = oc.getStringParam(AI_P_RESPONSE, "");
                } else {
                    message = "工作流已完成但读取产出失败: "
                            + (oc == null ? "no response" : oc.getStringParam("error", "unknown"));
                }
            } else if (TLWorkflowResumeInjector.isResumable(st)) {
                TLMsg rr = TLWorkflowRunSupport.resume(this, controlCenterName, ctx.userId,
                        p.run.workflowName, p.run.threadId);
                if (rr == null) {
                    message = "工作流恢复无响应（" + p.run.workflowName + "）";
                } else {
                    boolean res = rr.parseBoolean(RESULT, false);
                    String err = rr.getStringParam("error", "");
                    if (!res && err.contains("workflowApprove")) {
                        // 审批节点待人工决定：不自动恢复（resume 已被拒绝，无副作用），
                        // 注入说明保留该轮断点；用户可在工作流面板批准/拒绝
                        String content = TLWorkflowResumeInjector.buildContent(p.run, false,
                                "工作流在审批节点等待人工批准，请在「🧩 工作流」面板批准/拒绝",
                                "", null);
                        out.addAll(TLWorkflowResumeInjector.buildMessages(p, content));
                        continue;
                    }
                    if (!res && isWorkflowInProgressError(err)) {
                        // 别处正在恢复该 run：本次恢复失败，不能注入错误结果污染同一轮
                        ctx.terminalResult = createMsg().setParam(RESULT, false)
                                .setParam(AI_P_RESPONSE, "工作流正在运行/恢复中，请稍后重试: " + err);
                        ctx.terminalAsFinal = true;
                        return out;
                    }
                    ok = res;
                    message = res ? rr.getStringParam("message", "") : err;
                    // 部分节点成功时 RESULT=false 但仍有正文：保留产出，别退化成纯错误
                    response = rr.getStringParam(AI_P_RESPONSE, "");
                    uncertain = rr.getParam("uncertainNodes");
                }
            } else if ("ABORTED".equals(st) || "EXPIRED".equals(st)) {
                message = "工作流已" + st + "，不再恢复";
            } else {
                putLog("Workflow resume skip [" + p.run.threadId + "] unexpected status=" + st,
                        LogLevel.WARN);
                continue;
            }
            String content = TLWorkflowResumeInjector.buildContent(p.run, ok, message, response, uncertain);
            out.addAll(TLWorkflowResumeInjector.buildMessages(p, content));
        }
        if (!out.isEmpty()) {
            // seq 递增到历史末尾之后：摘要 coverSeq 按 seq 过滤视图，seq=0 会被当成"更早"而丢出视图
            long seq = 0;
            for (TLConversationHistory h : loadedHistory) {
                if (h != null && h.getSeq() > seq) seq = h.getSeq();
            }
            for (TLConversationHistory h : out) h.setSeq(++seq);
            putLog("Workflow resume injected " + out.size() + " message(s) for round " + roundId,
                    LogLevel.INFO);
        }
        return out;
    }

    /**
     * 会话断点恢复联动：按 (userId, roundId) 找回本轮被中断的 Agent 组 run，
     * 续跑/取终答并补成 assistant(tool_calls)+tool 消息对。
     * 与工作流注入并列；历史已有该 toolId 结果时跳过（幂等）。
     */
    private List<TLConversationHistory> recoverInterruptedGroups(
            ChatRunContext ctx, List<TLConversationHistory> loadedHistory,
            List<TLConversationHistory> alreadyInjected,
            String roundId, boolean removeStoppedExchange) {
        List<TLConversationHistory> out = new ArrayList<>();
        if (roundId == null || roundId.isEmpty()) return out;
        if (controlCenterName == null || controlCenterName.isEmpty()) return out;
        TLGroupRunSupport.FindResult found = TLGroupRunSupport.findRuns(
                this, controlCenterName, ctx.userId, roundId);
        if (!found.ok || found.runs.isEmpty()) {
            if (!found.ok) putLog("Group run query failed: " + found.error, LogLevel.DEBUG);
            return out;
        }
        // 停止轮自动续跑：先删掉停止时的旧 tool 交换（其结果是"已中断"），
        // 否则 plan 会按"结果已记录"跳过，无法注入续跑产出。
        if (removeStoppedExchange) {
            for (Map<String, Object> m : found.runs) {
                Object id = m == null ? null : m.get("toolCallId");
                if (id != null) removeToolExchange(loadedHistory, String.valueOf(id));
            }
        }
        TLGroupResumeInjector.PlanResult pr =
                TLGroupResumeInjector.plan(found.runs, loadedHistory, name);
        for (TLGroupResumeInjector.Plan p : pr.plans) {
            if (p.mode == TLGroupResumeInjector.Mode.SKIP) continue;
            if (ctx.cancelled() || Thread.currentThread().isInterrupted()) {
                ctx.terminalResult = createMsg().setParam(RESULT, false)
                        .setParam(AI_P_RESPONSE, "已中断");
                ctx.terminalAsFinal = true;
                return out;
            }
            boolean ok = false;
            String message = "";
            String response = "";
            Object uncertain = null;
            String st = p.run.status == null ? "" : p.run.status;
            if ("COMPLETED".equals(st)) {
                TLMsg oc = TLGroupRunSupport.outcome(this, controlCenterName, ctx.userId,
                        ctx.sessionId, p.run.groupName, p.run.threadId);
                if (oc != null && oc.parseBoolean(RESULT, false)) {
                    ok = true;
                    response = oc.getStringParam(AI_P_RESPONSE, "");
                } else {
                    message = oc != null ? oc.getStringParam(AI_P_RESPONSE, "取终答失败")
                            : "groupOutcome 无响应";
                }
            } else if (TLGroupResumeInjector.isResumable(st)) {
                TLMsg rr = TLGroupRunSupport.resume(this, controlCenterName, ctx.userId,
                        ctx.sessionId, p.run.groupName, p.run.threadId);
                if (rr != null) {
                    String code = rr.getStringParam("errorCode", "");
                    if ("group_run_running".equals(code)) {
                        ctx.terminalResult = createMsg().setParam(RESULT, false)
                                .setParam(AI_P_RESPONSE, "该轮有一个 Agent 组正在运行/恢复中（"
                                        + p.run.groupName + "），请等待其结束或稍后重试");
                        ctx.terminalAsFinal = true;
                        return out;
                    }
                    ok = rr.parseBoolean(RESULT, false);
                    response = rr.getStringParam(AI_P_RESPONSE, "");
                    uncertain = rr.getParam("uncertainMembers");
                    if (!ok) message = response;
                } else {
                    message = "groupResume 无响应";
                }
            } else {
                message = "组运行状态 " + st + " 不可恢复";
            }
            String content = TLGroupResumeInjector.buildContent(p.run, ok, message, response, uncertain);
            out.addAll(TLGroupResumeInjector.buildMessages(p, content));
        }
        if (!out.isEmpty()) {
            // seq 递增到历史与已注入消息之后（摘要 coverSeq 过滤不能把这些看成"更早"）
            long seq = 0;
            for (TLConversationHistory h : loadedHistory) {
                if (h != null && h.getSeq() > seq) seq = h.getSeq();
            }
            for (TLConversationHistory h : alreadyInjected) {
                if (h != null && h.getSeq() > seq) seq = h.getSeq();
            }
            for (TLConversationHistory h : out) h.setSeq(++seq);
            putLog("Group resume injected " + out.size() + " message(s) for round " + roundId,
                    LogLevel.INFO);
        }
        return out;
    }

    /** 在 history 中按对象同一性定位注入起点；找不到时回退到"末尾前 injectedCount 条"。 */
    private static int indexOfIdentity(List<TLConversationHistory> history,
                                       TLConversationHistory first, int injectedCount) {
        for (int i = 0; i < history.size(); i++) {
            if (history.get(i) == first) return i;
        }
        return Math.max(0, history.size() - injectedCount);
    }

    private static boolean isWorkflowInProgressError(String err) {
        if (err == null) return false;
        return err.contains("resume already in progress")
                || err.contains("run is running")
                || err.contains("正在运行")
                || err.contains("正在执行");
    }

    /**
     * prompt 模式：把 💭 推理引导注入 system prompt。
     *
     * <p>若 history 没有 system，则在头部插入一条；插入会让列表整体后移一位，
     * 因此本轮增量起点（msgStartIdx）必须同步 +1，否则本轮落盘会多取一条上一轮消息
     * （首轮则把 system 算入增量），buildSendList 的 roundQuestionAt 也会失去本轮提问锚点。</p>
     *
     * @return 调整后的本轮增量起点
     */
    static int injectReasoningPrompt(List<TLConversationHistory> history, String reasoningMode,
                                     List<TLFunctionDefinition> toolDefs, int msgStartIdx) {
        if (!"prompt".equals(reasoningMode) || toolDefs == null || toolDefs.isEmpty()) return msgStartIdx;
        String reasoningPrompt = "\n\n## 推理规则\n"
                + "当需要调用工具时，请先用 💭 开头写一行简短推理，说明你为什么要调用这个工具。\n"
                + "格式: 💭 <一句话推理>\n"
                + "然后正常调用工具。不需要在最终回复中保留 💭 内容。";
        for (TLConversationHistory h : history) {
            if (h.getRole() == TLConversationHistory.Role.system && h.getContent() != null) {
                // 幂等：正常分支的 history 来自 context，轮末会把注入后的 system 存回去；
                // 下一轮再追加会在会话里堆出 N 份「## 推理规则」。按内容判重，不能只判 role。
                if (h.getContent().contains("## 推理规则")) return msgStartIdx;
                h.setContent(h.getContent() + reasoningPrompt);
                return msgStartIdx;
            }
        }
        history.add(0, new TLConversationHistory(TLConversationHistory.Role.system, reasoningPrompt));
        return msgStartIdx + 1;   // 头部插入使列表整体后移，本轮起点同步 +1
    }

    /** 生命周期收尾：只清理本上下文真正建立过的资源。 */
    private void cleanupChatRun(ChatRunContext ctx) {
        // 过程汇报：注销本轮端点；按端点匹配清理路由/活跃流（忙拒绝/重入层不能删在跑轮次的）
        TLAgentReport.unregisterEndpoint(ctx.selfEndpoint);
        if (!ctx.rootSid.isEmpty() && !ctx.roundId.isEmpty()) {
            String rk = reportRouteKey(ctx.rootSid, ctx.roundId);
            TLAgentReport.Route cur = reportRoutes.get(rk);
            if (cur != null && ctx.selfEndpoint.equals(cur.endpoint)) reportRoutes.remove(rk, cur);
        }
        ActiveStream curStream = activeStreams.get(ctx.sessionId);
        if (curStream != null && ctx.selfEndpoint.equals(curStream.owner)) {
            activeStreams.remove(ctx.sessionId, curStream);
        }
        if (ctx.lockAcquired) {
            // 只删仍属于本线程的锁：重入层（lockAcquired=false）不会走到这里，外层锁得以保留
            chatThreads.compute(ctx.sessionId,
                    (k, cur) -> (cur == Thread.currentThread()) ? null : cur);
            // 只有拿到锁的 worker 才拥有这些会话状态；锁失败的并发方不能删活跃方的 map
            // 放锁守卫内：块外会让锁失败的并发方删掉活跃方的 handle，直接打断对方的流。
            // 按 roundId 原子删除：旧轮收尾不能误删恰好在放锁后注册的新轮 handle。
            StreamHandle currentHandle = streamHandles.get(ctx.sessionId);
            if (currentHandle != null && ctx.roundId.equals(currentHandle.roundId)) {
                streamHandles.remove(ctx.sessionId, currentHandle);
            }
            // monitor 注册、ThreadLocal 上下文同样属于"持锁的这一层"：重入层不能替外层注销，
            // 否则外层后续的 trace 拿不到 userId、监控也提前消失
            if (ctx.monitorRegistered) {
                putMsg(M_AGENTMONITOR, createMsg().setAction("unregister")
                        .setParam(AI_P_SESSIONID, ctx.sessionId)
                        .setSystemParam(IGNOREMODULEISNULL, true));
            }
            // 同一线程还嵌套着别的会话（本线程仍持有其他会话锁）时，ThreadLocal 归最外层清理，
            // 内层提前 remove 会让外层后半程的 trace 读不到 userId
            if (!chatThreads.containsValue(Thread.currentThread())) {
                currentChatUserId.remove();
            }
        }
        while (Thread.interrupted()) { /* drain all pending interrupt flags */ }
        if (ctx.roundBegan) sessionRoundEnd(ctx.sessionId);
        if (ctx.lockAcquired) clearAgentEvents(ctx.sessionId);   // N-11：轮末（计数归零后）清掉未消费的迟到事件
    }

    /**
     * 统一chat实现：非流式 tool-call 多轮迭代。
     * 记忆召回、上下文、长期记忆保存等生命周期处理在 chatStream 中复用（见 runChat）。
     */
    protected TLMsg doChat(Object fromWho, TLMsg msg) {
        // 中断标志可能是上一个轮次 stopChat 的迟到信号（线程池复用，标志不会被自动清）：
        // 不清会让本轮的流式等待立刻抛 InterruptedException、误报「已中断」。
        Thread.interrupted();
        // 取消标志在拿到会话锁之后才复位（见 prepareChat）：入口复位会把"锁被占用、
        // 随即被忙拒绝"的并发请求当成新一轮开始，抹掉正在运行轮次的 /stop——interrupt
        // 打不断阻塞中的 LLM 读，标志才是主要停止信号。异步入口（chatStream）仍必须在
        // 提交 worker 前复位（worker 启动晚于入口返回，该窗口内到达的 /stop 只能靠标志），
        // 由 ctx.preBegan 区分两条路径。
        return runChat(fromWho, msg, StreamSink.NullStreamSink.INSTANCE, false);
    }

    /** 一轮聊天的唯一生命周期外壳：准备 → ChatTurn 执行 → 收尾。 */
    private TLMsg runChat(Object fromWho, TLMsg msg,
                          StreamSink sink, boolean preBegan) {
        ChatRunContext ctx = null;
        try {
            // newContext 放进 try：流式入口（chatStream）已同步 sessionRoundBegin，若这里在
            // try 外抛异常，finally 覆盖不到 → 会话计数永久 >0，后台任务结果永远不进 context
            ctx = newContext(fromWho, msg, sink, preBegan);
            // initToolManager 失败时只打 WARN、toolManager 保持 null；继续跑会在
            // putMsg(toolManager, ...) 处 NPE（prepareHistory 恢复分支 / prepareChat 取函数定义）。
            // 放在 try 内：cleanupChatRun 负责释放会话轮次，streamError 负责给流式前端发终帧。
            if (toolManager == null) {
                String error = "Agent [" + name + "] 的工具管理模块未初始化（initToolManager 失败），拒绝执行 chat";
                putLog(error, LogLevel.ERROR);
                streamError(ctx, error);
                TLMsg fail = createMsg().setParam(RESULT, false).setParam(AI_P_RESPONSE, error);
                attachFailureEnvelope(fail, ERRORCODE_AGENT, error, ctx);
                return fail;
            }
            if (toolExecutor == null) {
                String error = "Agent [" + name + "] 的工具执行模块未初始化（toolExecutor 未配置），拒绝执行 chat";
                putLog(error, LogLevel.ERROR);
                streamError(ctx, error);
                TLMsg fail = createMsg().setParam(RESULT, false).setParam(AI_P_RESPONSE, error);
                attachFailureEnvelope(fail, ERRORCODE_AGENT, error, ctx);
                return fail;
            }
            prepareChat(ctx);
            if (ctx.terminalResult != null) {
                if (ctx.terminalAsFinal)
                    streamFinal(ctx, ctx.terminalResult.getStringParam(AI_P_RESPONSE, ""));
                else
                    streamError(ctx, ctx.terminalResult.getStringParam(AI_P_RESPONSE, "Agent error"));
                return ensureFailureEnvelope(ctx.terminalResult, ctx);
            }
            // 真正开始执行本轮才登记汇报路由 / 流式输出 sink：并发忙拒绝的上下文不能覆盖在跑轮次的路由/流
            if (!ctx.rootSid.isEmpty() && !ctx.roundId.isEmpty()) {
                reportRoutes.put(reportRouteKey(ctx.rootSid, ctx.roundId),
                        new TLAgentReport.Route(ctx.reportTo, ctx.agentPath, ctx.reportDepth, ctx.selfEndpoint));
            }
            if (sink != null && !sink.isNull()) {
                activeStreams.put(ctx.sessionId, new ActiveStream(sink, ctx.roundId, ctx.selfEndpoint));
            }
            final ChatRunContext runCtx = ctx;
            TurnPlan plan;
            if (msg != null && msg.containsParam(AI_P_LLMINPUT)) {
                plan = TurnPlan.LLM_INPUT;
            } else if (ctx.resume) {
                plan = SESSION_STATE_PENDING_APPROVAL.equals(
                        msg.getStringParam("resumeState", SESSION_STATE_CHECKPOINT))
                        ? TurnPlan.RESUME_PENDING : TurnPlan.RESUME_CHECKPOINT;
            } else {
                plan = TurnPlan.NORMAL;
            }
            int reqMax = msg.getIntParam(AI_P_MAXTOOLCALLITERATIONS, 0);
            int turnMax = reqMax > 0 ? reqMax : maxToolCallIterations;
            TurnSeed seed = new TurnSeed(msg, ctx.sessionId, ctx.rootSid, ctx.roundId,
                    ctx.userId, name, ctx.userMessage, plan,
                    ctx.history, ctx.msgStartIdx, ctx.resumeRoundMessages,
                    ctx.memoryContext, ctx.toolDefs,
                    ctx.model, ctx.temperature, ctx.maxTokens,
                    ctx.reasoningMode, ctx.reasoningVisible,
                    ctx.noHistory, intentCacheEnabled, turnMax, thinkingBudget,
                    todoGateEnabled, todoGateMaxRetries,
                    sink, () -> runCtx.cancelled.get(), null);
            // 清单门（mid-loop）/ 截断续写拼接：经 TurnSeed 可变字段传给 ChatTurn（不改构造签名兼容测试）
            seed.todoStaleGateEnabled = todoGateEnabled && todoStaleEvery > 0;
            seed.todoStaleEvery = todoStaleEvery;
            seed.todoStaleReminds = todoStaleReminds;
            seed.todoStaleMaxRefusals = todoStaleMaxRefusals;
            seed.todoStaleSkipTools = todoStaleSkipTools;
            seed.autoContinueOnLength = autoContinueOnLength;
            seed.continueOnLengthMax = continueOnLengthMax;
            seed.maxTurnTokens = maxTurnTokens;
            seed.invalidArgsMax = invalidArgsMax;
            seed.asyncWaitTimeoutMs = asyncWaitTimeoutMs;
            // 过程汇报路由（TLAgentReport）：ChatTurn 发自家过程汇报/向下透传给子 agent 用
            seed.reportTo = ctx.reportTo;
            seed.reportPath = ctx.agentPath;
            seed.reportDepth = ctx.reportDepth;
            seed.selfReportEndpoint = ctx.selfEndpoint;
            TurnRoles roles = new TurnRoles(ctx);
            TurnDeps turnDeps = new TurnDeps(getFactory(), this, llmProvider,
                    toolManager, toolExecutor, roles, roles, roles,
                    attachments, toolResultAppender, roles, roles,
                    buildSubmitResultController(ctx), roles);
            ChatTurn turn = new ChatTurn("turn:" + name + ":" + ctx.roundId,
                    getFactory(), seed, turnDeps);
            turn.setConvergenceConfig(convergenceGateEnabled,
                    convergenceRepeatThreshold, convergenceMaxRepeats);
            turn.setSchemaFailureConfig(schemaFailureGateEnabled,
                    schemaFailureWarnThreshold, schemaFailureMax);
            return turn.run();
        } catch (Exception e) {
            if (ctx == null) {
                // 上下文构造失败（ctx 尚未建立）：没有会话状态可清理，错误按入口约定告知前端
                String error = "Agent error: " + e.getMessage();
                putLog("Chat context init error: " + e, LogLevel.ERROR);
                if (sink != null) {
                    try { sink.onError(error); } catch (Throwable ignored) { /* sink 自带兜底 */ }
                }
                TLMsg fail = createMsg().setParam(RESULT, false)
                        .setParam(AI_P_ERRORCODE, ERRORCODE_AGENT)
                        .setParam(AI_P_RESPONSE, error);
                attachFailureEnvelope(fail, ERRORCODE_AGENT, error, null);
                return fail;
            }
            if (ctx.cancelled() || e instanceof InterruptedException) {
                Thread.interrupted();
                putLog("Chat aborted (exception path): sessionId=" + ctx.sessionId, LogLevel.INFO);
                streamFinal(ctx, "⏹ 已中断");
                TLMsg abort = createMsg().setParam(RESULT, true).setParam(AI_P_CANCELLED, true)
                        .setParam(AI_P_RESPONSE, "⏹ 已中断").setParam(AI_P_SESSIONID, ctx.sessionId);
                attachFailureEnvelope(abort, "aborted", "⏹ 已中断", ctx);
                return abort;
            }
            putLog("Chat error: " + e.toString(), LogLevel.ERROR);
            handleRunError(ctx, "Agent error: " + e.getMessage());
            TLMsg fail = createMsg().setParam(RESULT, false)
                    .setParam(AI_P_ERRORCODE, ERRORCODE_AGENT)
                    .setParam(AI_P_RESPONSE, "Agent error: " + e.getMessage());
            attachFailureEnvelope(fail, ERRORCODE_AGENT, "Agent error: " + e.getMessage(), ctx);
            return fail;
        } finally {
            if (ctx != null) {
                cleanupChatRun(ctx);
            } else if (preBegan) {
                // newContext 抛异常（ctx 未建立）时 chatStream 已登记轮次，本 finally 必须归还，
                // 否则会话计数永久 >0，后台任务结果永远不进 context。
                // 与入口同口径解析（systemArgs 优先、args 回落）：只读 systemParam 时，
                // 以普通参数传入的 sessionId 会归还到 "default"，原会话计数永久泄漏（永久"忙"）。
                sessionRoundEnd(resolveSessionId(msg, "default"));
            }
        }
    }

    /**
     * 一轮的 Agent 侧角色：把 checkpoint/commit、trace、发送视图接到现有实现上。
     * 只服务当前这一轮（持有 ChatRunContext，用于 fromWho 等上下文）。
     */
    private final class TurnRoles implements TurnCommitter, TurnObserver,
            TurnViewBuilder, StreamHandleRegistry, TurnSteering, TurnAsyncEvents {

        private final ChatRunContext ctx;

        TurnRoles(ChatRunContext ctx) {
            this.ctx = ctx;
        }

        // ===== TurnViewBuilder =====
        @Override
        public List<TLConversationHistory> build(List<TLConversationHistory> history,
                                                 String memoryContext, int roundStartIdx) {
            return buildSendList(history, memoryContext, roundStartIdx, null);
        }

        @Override
        public List<TLConversationHistory> build(List<TLConversationHistory> history,
                                                 String memoryContext, int roundStartIdx,
                                                 List<TLConversationHistory> transientSystem) {
            return buildSendList(history, memoryContext, roundStartIdx, transientSystem);
        }

        // ===== TurnObserver =====
        @Override
        public void traceStage(String sessionId, String rootSid, String roundId, String userId,
                               String stage, String detail, long durationMs, String payload) {
            TLAiAgent.this.traceStage(sessionId, rootSid, roundId, stage, detail,
                    durationMs, payload, userId);
        }

        @Override
        public String formatHistory(List<TLConversationHistory> history) {
            return formatHistoryForTrace(history);
        }

        @Override
        public String formatResponse(String content, List<TLToolCall> toolCalls, String reasoning) {
            return formatResponseForTrace(content, toolCalls, reasoning);
        }

        @Override
        public String withTruncationNotice(String text, String finishReason) {
            return TLAiAgent.this.withTruncationNotice(text, finishReason);
        }

        @Override
        public String emptyHistoryPlaceholder(String finishReason) {
            return TLAiAgent.this.emptyHistoryPlaceholder(finishReason);
        }

        @Override
        public void reportTokenUsage(String sessionId, String rootSid, String userId,
                                     long[] usage, long[] cache) {
            reportProcessTokenUsage(usage, cache, sessionId, rootSid, userId);
        }

        // ===== TurnSteering =====
        @Override
        public List<SteerMessage> drainSteering(String sessionId) {
            return TLAiAgent.this.drainSteering(sessionId);
        }

        // ===== TurnAsyncEvents =====
        @Override
        public List<TLAgentEvent.Event> drain(String sessionId) {
            return TLAiAgent.this.drainAgentEvents(sessionId);
        }

        @Override
        public boolean await(String sessionId, long timeoutMs) throws InterruptedException {
            return TLAiAgent.this.awaitAgentEvent(sessionId, timeoutMs);
        }

        @Override
        public void discard(String sessionId, Set<String> handles) {
            TLAiAgent.this.discardAgentEvents(sessionId, handles);
        }

        // ===== StreamHandleRegistry =====
        @Override
        public void set(String sessionId, StreamHandle handle) {
            streamHandles.put(sessionId, handle);
        }

        @Override
        public void clear(String sessionId, StreamHandle expect) {
            streamHandles.remove(sessionId, expect);
        }

        // ===== TurnCommitter =====
        @Override
        public void checkpoint(TurnRecord record) {
            sendCheckpoint(record, null);
        }

        @Override
        public void checkpointPending(TurnRecord record, PendingInfo pending) {
            sendCheckpoint(record, pending);
        }

        @Override
        public CommitResult commit(TurnRecord record, TurnOutcome outcome) {
            return commitTurn(ctx, record, outcome);
        }

        private void sendCheckpoint(TurnRecord record, PendingInfo pending) {
            TLMsg m = createMsg().setAction("sessionUpdated")
                    .setParam("sessionId", record.id.sessionId())
                    .setParam("userId", record.id.userId())
                    .setParam("agentName", name)
                    .setParam("roundId", record.id.roundId())
                    .setParam("messages", record.roundMessages())
                    .setParam("model", record.model)
                    .setParam("temperature", record.temperature)
                    .setParam("maxTokens", record.maxTokens)
                    .setParam("userMessage", record.userMessage);
            if (pending != null) {
                m.setParam("pendingToolCall", pending.pendingToolCall());
                m.setParam(AI_P_APPROVAL_ID, pending.approvalId());
            }
            notifySessionManager(m);
        }
    }

    /** 终态收敛：Aborted/Failed/Pending/其他四类策略见 spec §5.6/§6.5。 */
    private CommitResult commitTurn(ChatRunContext ctx, TurnRecord r, TurnOutcome outcome) {
        String sid = r.id.sessionId();
        String rid = r.id.roundId();
        turnMetrics.record(outcome, r.iterations, r.durationMs,
                r.toolErrorCount, r.toolCallCount);

        if (outcome instanceof TurnOutcome.Aborted a) {
            // 先清除中断标志，防止 log4j 在中断线程上写日志报错
            Thread.interrupted();
            List<TLConversationHistory> abortedMsgs = r.roundMessages();
            sanitizeToolPairs(abortedMsgs);
            abortedMsgs.add(new TLConversationHistory(
                    TLConversationHistory.Role.assistant, TurnOutcome.ABORTED_TEXT));
            if (!r.noHistory) {
                int end = Math.min(r.msgStartIdx, r.history.size());
                List<TLConversationHistory> ctxMsgs = new ArrayList<>(r.history.subList(0, end));
                List<TLConversationHistory> ctxRound =
                        new ArrayList<>(r.history.subList(end, r.history.size()));
                sanitizeToolPairs(ctxRound);
                ctxRound.add(new TLConversationHistory(
                        TLConversationHistory.Role.assistant, TurnOutcome.ABORTED_TEXT));
                ctxMsgs.addAll(ctxRound);
                saveContextHistory(sid, ctxMsgs);
            }
            // 用户主动停止 → stopped 状态（不是未完成断点，不弹崩溃框；下一轮"继续"时
            // 由 appendStoppedResumeContext 读取注入并消费）。非人为中断仍按 chatAborted 关闭。
            notifySessionManager(createMsg()
                    .setAction(a.byUser() ? "chatStopped" : "chatAborted")
                    .setParam("sessionId", sid)
                    .setParam("userId", r.id.userId())
                    .setParam("agentName", name)
                    .setParam("roundId", rid)
                    .setParam("messages", abortedMsgs)
                    .setParam("userMessage", r.userMessage));
            if (a.byUser())
                putLog("Chat aborted by user: sessionId=" + sid, LogLevel.INFO);
            else
                putLog("Chat aborted (" + a.reason() + "): sessionId=" + sid, LogLevel.WARN);
            traceStage(sid, r.id.rootSessionId(), rid, "roundEnd",
                    "aborted: " + a.reason(), 0);
            long[] tk = tokensToLong(a.tokens());
            long[] acc = accumulateTokenUsage(sid, tk);
            TLMsg ret = createMsg().setParam(RESULT, true).setParam(AI_P_CANCELLED, true)
                    .setParam(AI_P_RESPONSE, TurnOutcome.ABORTED_TEXT)
                    .setParam(AI_P_SESSIONID, sid)
                    .setParam("abortReason", a.reason())
                    .setParam("iterations", a.iterations())
                    .setParam(AI_P_TOTALTOKENS, (int) tk[2])
                    .setParam(AI_P_TOTALTOKENS_TOTAL, (int) acc[2]);
            ret.setParam("turnResult", TLTurnResult.build(a, rid, a.iterations(),
                    r.durationMs, r.toolErrorCount, r.toolCallCount));
            attachAgentResult(ret, a, TurnOutcome.ABORTED_TEXT, r, null);
            return new CommitResult(ret, TurnOutcome.ABORTED_TEXT);
        }

        if (outcome instanceof TurnOutcome.Failed f) {
            putLog("LLM error kept as checkpoint: sessionId=" + sid + " err=" + f.error(),
                    LogLevel.WARN);
            // 失败轮此前只留 SessionManager 断点、不写 aiContext：用户不走恢复而是直接发新消息时，
            // 本轮已执行工具（可能已写文件/发请求）的 assistant(tool_calls)+tool 结果不在上下文里，
            // 模型会重复执行。保留已完成的往返消息进上下文（sanitize 清残缺配对），断点机制不变。
            if (!r.noHistory && r.history != null)
                saveContextHistory(sid, r.history);
            traceStage(sid, r.id.rootSessionId(), rid, "roundEnd", "error", 0);
            TLMsg ret = createMsg().setParam(RESULT, false)
                    .setParam(AI_P_RESPONSE, f.error());
            ret.setParam("turnResult", TLTurnResult.build(f, rid, r.iterations,
                    r.durationMs, r.toolErrorCount, r.toolCallCount));
            attachAgentResult(ret, f, f.error(), r, null);
            return new CommitResult(ret, f.error());
        }

        if (outcome instanceof TurnOutcome.EarlyReturn e) {
            TLMsg ret = createMsg().setParam(RESULT, false)
                    .setParam(AI_P_RESPONSE, e.response());
            ret.setParam("turnResult", TLTurnResult.build(e, rid, r.iterations,
                    r.durationMs, r.toolErrorCount, r.toolCallCount));
            attachAgentResult(ret, e, e.response(), r, null);
            return new CommitResult(ret, e.response());
        }

        // ==== 非中断/失败：guard → context → chatFinished → 记忆 → trace → 返回 ====
        String raw = outcome.response();
        String guarded = guardOutput(raw);
        if (guarded == null) guarded = raw;
        if (guarded != null && !guarded.equals(raw)
                && r.finalAssistantIdx >= 0 && r.finalAssistantIdx < r.history.size()
                && r.history.get(r.finalAssistantIdx).getRole() == TLConversationHistory.Role.assistant) {
            r.history.get(r.finalAssistantIdx).setContent(guarded);
        }
        if (outcome instanceof TurnOutcome.Truncated
                || outcome instanceof TurnOutcome.NoProgress) {
            appendTruncatedFinalToHistory(r.history, guarded);
        }

        // 结构化文件报告（后端权威判定）：生成文件下载列表 + 已删除文件。
        // 写入终答 assistant 的 metadata（随会话持久化/历史回放），并放进返回消息与 done 帧。
        TLTurnFileTracker.Report fileReport = r.fileTracker == null
                ? TLTurnFileTracker.Report.empty()
                : r.fileTracker.report(guarded, r.id.userId());
        attachTurnFileReport(r, fileReport);

        if (!r.noHistory) saveContextHistory(sid, r.history);

        boolean pending = outcome instanceof TurnOutcome.PendingApproval;
        if (!pending) {
            notifySessionManager(createMsg().setAction("chatFinished")
                    .setParam("sessionId", sid)
                    .setParam("userId", r.id.userId())
                    .setParam("agentName", name)
                    .setParam("roundId", rid)
                    .setParam("messages", r.roundMessages())
                    .setParam("userMessage", r.userMessage)
                    .setParam("response", guarded));
        }

        String roundOutcome = "completed";
        if (outcome instanceof TurnOutcome.Rejected) roundOutcome = "rejected";
        else if (pending) roundOutcome = "pendingApproval";
        else if (outcome instanceof TurnOutcome.Clarified) roundOutcome = "clarified";
        else if (outcome instanceof TurnOutcome.Truncated) roundOutcome = "truncated";
        else if (outcome instanceof TurnOutcome.NoProgress) roundOutcome = "noProgress";
        traceStage(sid, r.id.rootSessionId(), rid, "roundEnd", roundOutcome, 0,
                raw != null ? raw : "", null);

        // noHistory 任务（工作流节点/独立任务子 agent）不写长期记忆：它们每次白纸执行，
        // 产出的“提问 → 回答”碎片对用户记忆无价值；且派生 sid 与父会话不同，
        // 下次父会话召回时会被当成“过往记忆”注入（嵌套子 agent 共享父 sid 时会被
        // isCurrentSessionChatHistory 过滤，但工作流节点不会）。
        if (!pending && !r.noHistory) {
            try {
                TLMsg saveMsg = createMsg().setAction(AGENT_SAVEMEMORY)
                        .setParam(AI_P_SESSIONID, sid)
                        .setParam("storeName", defaultMemoryStore)
                        .setParam("userId", r.id.userId())
                        .setParam("agentName", name)
                        .setParam(AI_P_MEMORYKEY, "chat_" + System.currentTimeMillis())
                        .setParam(AI_P_MEMORYVALUE, r.userMessage + " → " + guarded)
                        .setParam(AI_P_MEMORYTAG, "chat_history")
                        .setParam("maxSeq", getMaxSeq(sid));
                saveAgentMemory(ctx.fromWho, saveMsg);
            } catch (Exception e) {
                putLog("Save memory failed: " + e.toString(), LogLevel.ERROR);
            }
        }

        long[] tk = tokensToLong(outcome.tokens());
        long[] acc = accumulateTokenUsage(sid, tk);
        TLMsg ret = createMsg().setParam(RESULT, true)
                .setParam(AI_P_RESPONSE, guarded)
                .setParam(AI_P_SESSIONID, sid)
                .setParam("iterations", r.iterations)
                .setParam(AI_P_NEEDSCLARIFICATION, outcome instanceof TurnOutcome.Clarified)
                .setParam("rejected", outcome instanceof TurnOutcome.Rejected)
                .setParam("rejectReason", outcome instanceof TurnOutcome.Rejected rej
                        && rej.reason() != null ? rej.reason() : "")
                .setParam(AI_P_PROMPTTOKENS, (int) tk[0])
                .setParam(AI_P_COMPLETIONTOKENS, (int) tk[1])
                .setParam(AI_P_TOTALTOKENS, (int) tk[2])
                .setParam(AI_P_PROMPTTOKENS_TOTAL, (int) acc[0])
                .setParam(AI_P_COMPLETIONTOKENS_TOTAL, (int) acc[1])
                .setParam(AI_P_TOTALTOKENS_TOTAL, (int) acc[2])
                .setParam(AI_P_CACHECREATIONTOKENS, (int) tk[3])
                .setParam(AI_P_CACHEHITTOKENS, (int) tk[4])
                .setParam(AI_P_CACHEMISSTOKENS, (int) tk[5])
                .setParam(AI_P_ROUNDID, rid);
        if (llmProvider != null) {
            long[] sessionCache = providerSessionCacheStats(sid);
            ret.setParam(AI_P_CACHECREATIONTOKENS_TOTAL, (int) sessionCache[0])
                    .setParam(AI_P_CACHEHITTOKENS_TOTAL, (int) sessionCache[1])
                    .setParam(AI_P_CACHEMISSTOKENS_TOTAL, (int) sessionCache[2]);
        }
        if (outcome instanceof TurnOutcome.Truncated) ret.setParam(AI_P_TRUNCATED, true);
        if (outcome instanceof TurnOutcome.DirectAnswer) ret.setParam(AI_P_FINALANSWER, true);
        if (r.finishReason != null && !r.finishReason.isEmpty())
            ret.setParam(AI_P_FINISH_REASON, r.finishReason);
        if (r.outputTruncated) ret.setParam("outputTruncated", true);
        if (r.reasoning != null && !r.reasoning.isEmpty())
            ret.setParam(AI_P_REASONING, r.reasoning);
        ret.setParam(AI_P_TURN_FILES, fileReport.files);
        ret.setParam(AI_P_TURN_DELETED_FILES, fileReport.deletedFiles);

        // 统一输出契约：不改用户可见正文，只给 API/评测/UI 一个稳定的结构化结果。
        ret.setParam("turnResult", TLTurnResult.build(outcome, rid, r.iterations,
                r.durationMs, r.toolErrorCount, r.toolCallCount));
        // 标准结果信封（agentResult）：所有 Agent 边界的统一返回格式。
        attachAgentResult(ret, outcome, guarded, r, fileReport);

        maybeGenerateSessionTitle(sid, r.id.userId(), r.userMessage,
                !r.noHistory && r.plan == TurnPlan.NORMAL && r.msgStartIdx <= 1);
        return new CommitResult(ret, guarded, fileReport.files, fileReport.deletedFiles);
    }

    /** 把结构化文件报告写到本轮终答 assistant 的 metadata（持久化 + 历史回放用） */
    private void attachTurnFileReport(TurnRecord r, TLTurnFileTracker.Report rep) {
        if (r == null || r.history == null || r.history.isEmpty()) return;
        int idx = -1;
        if (r.finalAssistantIdx >= 0 && r.finalAssistantIdx < r.history.size()) {
            TLConversationHistory m = r.history.get(r.finalAssistantIdx);
            if (m.getRole() == TLConversationHistory.Role.assistant && !m.isAssistantWithToolCalls())
                idx = r.finalAssistantIdx;
        }
        if (idx < 0) {
            for (int i = r.history.size() - 1; i >= 0; i--) {
                TLConversationHistory m = r.history.get(i);
                if (m.getRole() == TLConversationHistory.Role.assistant && !m.isAssistantWithToolCalls()) {
                    idx = i;
                    break;
                }
            }
        }
        if (idx < 0) return;
        TLTurnFileTracker.attachReportMetadata(r.history.get(idx), rep);
    }

    private static long[] tokensToLong(TurnOutcome.Tokens t) {
        if (t == null) return new long[]{0, 0, 0, 0, 0, 0};
        return new long[]{t.prompt(), t.completion(), t.total(),
                t.cacheCreate(), t.cacheHit(), t.cacheMiss()};
    }


    /** 成功/待批/拒绝/直出/中断的统一终帧：文本增量 + done。幂等。 */
    private void streamFinal(ChatRunContext ctx, String answer) {
        if (ctx.sink == null || ctx.streamFinished) return;
        ctx.streamFinished = true;   // 先置位：onFinalText 抛异常也不会被重入/双发
        try {
            ctx.sink.onFinalText(answer, ctx.finalAnswerStreamed);
        } finally {
            // 终帧必须发：onFinalText 抛异常时前端 busy 指示也要能结束
            ctx.sink.onDone();
        }
    }

    /** 错误终帧：只发 error，不发 done（与当前流式语义一致）。幂等。 */
    private void streamError(ChatRunContext ctx, String message) {
        if (ctx.sink == null || ctx.streamFinished) return;
        ctx.streamFinished = true;
        ctx.sink.onError(message);
    }

    /**
     * LLM 错误收尾：人为停止不留断点；非人为错误（流式/非流式同语义）保持 checkpoint，
     * 交给 findIncomplete 恢复。此前非流式发 chatFinished 把轮次收成 completed，
     * 控制台默认路径反而丢断点，与流式自相矛盾。
     */
    private void handleRunError(ChatRunContext ctx, String errMsg) {
        if (ctx.cancelled()) {
            // 防御性短路：正常路径在 LLM 错误分支之前已检查 cancelled
            if (ctx.history != null) {
                // 与中断分支同一收尾：净化悬空 tool 对 + 终态标记 + context/会话同口径
                persistAbortedRound(ctx, ctx.history, ctx.msgStartIdx, ctx.noHistory);
            }
            streamFinal(ctx, ABORTED_FINAL);
            return;
        }
        putLog("LLM error kept as checkpoint: sessionId=" + ctx.sessionId
                + " err=" + errMsg, LogLevel.WARN);
        traceStage(ctx.sessionId, ctx.rootSid, ctx.roundId, "roundEnd", "error", 0);
        streamError(ctx, errMsg);
    }

    /**
     * 中断轮收尾：净化悬空 tool 对 + 补「⏹ 已中断」终态，然后 context 与 SessionManager 同口径落盘。
     * <p>此前只写会话不写 context：进程内下一轮看不到被中断的这一轮，重登 continue 又会把它
     * 载入 context——同一个"下一轮"两套历史。中断轮不再"完全丢弃"，而是以合法终态结束；
     * 长期记忆仍不保存（"已中断"不是可记忆的回复）。</p>
     * <p>noHistory 只跳过 context；会话通知由 enableCheckpoint 控制（notifySessionManager 内判）。</p>
     */
    private void persistAbortedRound(ChatRunContext ctx, List<TLConversationHistory> history,
                                     int msgStartIdx, boolean noHistory) {
        // 先清除中断标志，防止后续 putLog → log4j RollingFileManager 因线程中断而报错
        Thread.interrupted();
        // 会话落盘：同 roundId last-wins，messages 必须是"本轮完整块"（resume 前缀 + 增量）
        List<TLConversationHistory> abortedMsgs = roundMessages(ctx);
        sanitizeToolPairs(abortedMsgs);
        abortedMsgs.add(new TLConversationHistory(TLConversationHistory.Role.assistant, ABORTED_FINAL));
        if (!noHistory && history != null) {
            // context 用"本轮起点之前的全量 + 净化后的本轮增量"重建：resumeRoundMessages
            // 已包含在 ctx.history 的前缀里，直接拿 roundMessages 会重复原轮块。
            int end = Math.min(msgStartIdx, history.size());
            List<TLConversationHistory> ctxMsgs = new ArrayList<>(history.subList(0, end));
            List<TLConversationHistory> ctxRound = deltaMessages(history, msgStartIdx);
            sanitizeToolPairs(ctxRound);
            ctxRound.add(new TLConversationHistory(TLConversationHistory.Role.assistant, ABORTED_FINAL));
            ctxMsgs.addAll(ctxRound);
            saveContextHistory(ctx.sessionId, ctxMsgs);
        }
        // 通知 SessionManager 会话中断，存为 completed 避免残留 checkpoint
        notifySessionManager(createMsg()
                .setAction("chatAborted")
                .setParam("sessionId", ctx.sessionId)
                .setParam("userId", ctx.userId)
                .setParam("agentName", name)
                .setParam("roundId", ctx.roundId)
                .setParam("messages", abortedMsgs)
                .setParam("userMessage", ctx.userMessage));
    }

    /**
     * 异步流式入口：创建转发 sink → 把统一的 runChat 丢到工作线程 → 立即返回 null。
     * 编排、审批、断点、保存全部在 runChat 里；本方法不再做预处理。
     */
    protected TLMsg chatStream(Object fromWho, TLMsg msg) {
        String sessionId = resolveSessionId(msg, "default");
        // 仅空闲会话可复位取消标志：同会话已有在跑轮次时，并发到达的 chatStream（稍后会被
        // 忙拒绝）不能清掉运行轮的 /stop 信号；保持入口复位以守住 stop-before-start 窗口
        // （worker 的 preBegan 不再二次复位）。
        SessionLockEntry streamLock = acquireSessionLock(sessionId);
        try {
            synchronized (streamLock.monitor) {
                if (getSessionRunCount(sessionId) == 0 && !hasActiveChatThread(sessionId)
                        && !chatThreads.containsKey(sessionId)) {
                    cancelFlags.computeIfAbsent(sessionId,
                            k -> new java.util.concurrent.atomic.AtomicBoolean()).set(false);
                }
            }
        } finally {
            releaseSessionLock(sessionId, streamLock);
        }

        // 兜底目标 "caller"：同名模块不存在时由 ForwardStreamSink.forward 的
        // IGNOREMODULEISNULL 静默丢弃事件（调用方配置错误，不应关停应用）
        String resultFor = msg.getStringParam(RESULTFOR,
                fromWho instanceof String ? (String) fromWho : "caller");
        String resultAction = msg.getStringParam(RESULTACTION, "onStreamChunk");
        String fwdTarget = msg.getStringParam("_streamResultFor", resultFor);
        String fwdAction = msg.getStringParam("_streamResultAction", resultAction);
        Object fwdInst = msg.getSystemParam(AI_P_STREAMFORWARDINSTANCE, null);
        IObject forwardInstance = fwdInst instanceof IObject ? (IObject) fwdInst : null;

        // 防自转发死循环：目标就是本 agent 且没有显式实例时，丢弃事件（调用方配置错误）
        if (forwardInstance == null && getName().equals(fwdTarget)) {
            putLog("chatStream: forward target is the agent itself, events dropped", LogLevel.WARN);
            return null;
        }

        // sink 不依赖轮次状态，先构造：这样 begin 之后的任何异常都能用它通知 UI。
        // userId 随每一帧下发：webui 按 userId+sessionId 定位 SSE 通道，不依赖 sessionOwner 旁路状态。
        String userId = String.valueOf(msg.getSystemParam("userId", sessionId));
        StreamSink sink = new ForwardStreamSink(forwardInstance, fwdTarget, fwdAction, sessionId, userId);

        // P0-1：同步登记轮次，关闭 "chatStream 已返回、worker 尚未 begin" 的窗口。
        // 否则 injectTaskResult 会看到 count==0 立即写入 context，而 worker 随后
        // 读快照 + save 会把注入覆盖掉（后台任务结果永久丢失）。
        //
        // 边界：putMsgNoWait 内部 Thread.start() 成功、但返回前 createMsg() 抛 OOM 级异常时，
        // worker 已启动 + 入口 catch 会双重 end；后果仅是 count 短暂为负，
        // sessionRoundEnd 的 remove/flush 都幂等，可忽略。
        sessionRoundBegin(sessionId);
        try {
            TLMsg task = createMsg().setAction("runChatEngineAsync")
                    // 注意：_chatRequest 是调用时的快照引用；调用方在本方法返回后不得再改 msg
                    .setParam("_chatRequest", msg)
                    .setParam("_chatFromWho", fromWho)   // 保留原调用方：saveAgentMemory/委托链语义一致
                    .setParam("_streamSink", sink)
                    .setParam("_preBegan", true);
            TLMsg submitted = putMsgNoWait(this, task);
            if (submitted == null || submitted.getParam(THREADPOOL_TASK) == null) {
                // P0-6：线程池拒绝/未配置/提交失败——worker 根本没启动，必须自己收尾并通知 UI
                putLog("chatStream: failed to submit worker task", LogLevel.ERROR);
                sessionRoundEnd(sessionId);
                sink.onError("Agent error: worker submit failed");
            }
        } catch (Throwable t) {
            putLog("chatStream: worker submit exception: " + t, LogLevel.ERROR);
            sessionRoundEnd(sessionId);
            sink.onError("Agent error: worker submit failed: " + t.getMessage());
        }
        return null;
    }

    /**
     * 工作线程上的统一编排入口。所有终帧由 runChat 内部的 streamFinal/streamError 负责；
     * 这里只兜底 runChat 之外的意外 Throwable。
     */
    protected TLMsg runChatEngineAsync(Object fromWho, TLMsg msg) {
        // 线程池复用：上一轮 stopChat 的迟到 interrupt 可能落在本任务上（cleanup 先摘
        // chatThreads 登记、后 drain 标志），不清会让本轮的流式等待立刻返回「已中断」。
        Thread.interrupted();
        TLMsg chatMsg = (TLMsg) msg.getParam("_chatRequest");
        StreamSink sink = (StreamSink) msg.getParam("_streamSink");
        Object chatFromWho = msg.getParam("_chatFromWho");
        if (chatFromWho == null) chatFromWho = fromWho;
        boolean preBegan = msg.parseBoolean("_preBegan", false);
        try {
            return runChat(chatFromWho, chatMsg, sink, preBegan);
        } catch (Throwable t) {
            // 兜底路径本身不能再抛：否则异常逃出 worker，回到框架的 exception()/shutdown 链
            try { putLog("Async chat engine failed: " + t, LogLevel.ERROR); }
            catch (Throwable ignored) { System.err.println("[runChatEngineAsync] " + t); }
            if (sink != null) {
                try { sink.onError("Agent error: " + t.getMessage()); }
                catch (Throwable ignored) { /* sink 自己的 forward 已有兜底 */ }
            }
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_RESPONSE, "Agent error: " + t.getMessage());
        }
    }

    /**
     * 执行器回调：按配置决定是否把工具进度发布到 msgBus。
     * 默认丢弃（子 agent 不配 toolProgressToBus 就不外发）。
     */
    protected TLMsg handleToolProgress(Object fromWho, TLMsg msg) {
        // 子 agent：把工具活动汇报给上级 agent（逐级上传 → 会话 agent 工作态/界面）
        emitOwnToolReport(msg);
        if (!toolProgressToBus) return null;
        try {
            Object bus = getModuleInFactory("msgBus");
            if (!(bus instanceof IObject)) return null;
            TLMsg evt = createMsg()
                    .setAction(TOOL_PROGRESS_TOPIC)
                    .setParam("agentName", getName())
                    .setParam("agentFamilyName", getFamilyName())
                    .setParam("executionId", msg.getStringParam("executionId", ""))
                    .setParam("roundId", msg.getStringParam("roundId", ""))
                    .setParam("sessionId", String.valueOf(msg.getSystemParam(AI_P_SESSIONID, "")))
                    .setParam("userId", String.valueOf(msg.getSystemParam("userId", "")))
                    .setParam("rootSessionId", String.valueOf(msg.getSystemParam("rootSessionId", "")))
                    .setParam("toolCallId", msg.getStringParam("toolCallId", ""))
                    .setParam("toolName", msg.getStringParam("toolName", ""))
                    .setParam("toolDisplayName", msg.getStringParam("toolDisplayName", ""))
                    .setParam("moduleName", msg.getStringParam("moduleName", ""))
                    .setParam("index", msg.getIntParam("index", 0))
                    .setParam("total", msg.getIntParam("total", 0))
                    .setParam("status", msg.getStringParam("status", ""))
                    .setParam("durationMs", msg.getLongParam("durationMs", 0L))
                    .setParam("message", msg.getStringParam("message", ""));
            evt.setDestination(TOOL_PROGRESS_TOPIC);
            putMsg((IObject) bus, evt);
        } catch (Throwable t) {
            try { putLog("toolProgress publish failed: " + t, LogLevel.DEBUG); } catch (Throwable ignored) {}
        }
        return null;
    }

    // ======================== 过程汇报（TLAgentReport：逐级上传到会话 agent / 界面） ========================

    /** 汇报路由 key：rootSessionId|roundId（一轮内全链一致）。 */
    private static String reportRouteKey(String rootSid, String roundId) {
        return (rootSid == null ? "" : rootSid) + "|" + (roundId == null ? "" : roundId);
    }

    private static String cleanSysStr(Object v) {
        if (v == null) return "";
        String s = String.valueOf(v).trim();
        return "null".equals(s) ? "" : s;
    }

    /**
     * 子 agent 的一步工具活动 → 汇报给上级 agent（kind=tool）。根 agent（会话 agent）不发：
     * 它的工具进度走既有 toolProgressToBus / 计划面板。异常全吞，不影响工具执行。
     */
    private void emitOwnToolReport(TLMsg msg) {
        try {
            if (msg == null || name == null || name.isEmpty()) return;
            String sid = cleanSysStr(msg.getSystemParam(AI_P_SESSIONID, ""));
            String rootSid = cleanSysStr(msg.getSystemParam("rootSessionId", ""));
            if (rootSid.isEmpty()) rootSid = sid;
            String roundId = cleanSysStr(msg.getStringParam("roundId", ""));
            TLAgentReport.Route route = reportRoutes.get(reportRouteKey(rootSid, roundId));
            if (route == null || route.reportTo.isEmpty()) return;
            IObject target = TLAgentReport.resolveEndpoint(route.reportTo);
            if (target == null || target == this) return;
            String tool = cleanSysStr(msg.getStringParam("toolDisplayName", ""));
            if (tool.isEmpty()) {
                tool = cleanSysStr(msg.getStringParam("toolName", ""));
                if (tool.isEmpty()) tool = "工具";
            }
            String status = cleanSysStr(msg.getStringParam("status", ""));
            long dur = msg.getLongParam("durationMs", 0L);
            String text = TOOL_STATUS_STARTING.equals(status) || status.isEmpty()
                    ? "正在调用 " + tool
                    : tool + " " + statusTextOf(status) + (dur > 0 ? "（" + dur + "ms）" : "");
            TLMsg report = TLAgentReport.build(TLAgentReport.KIND_TOOL, text, name,
                    route.agentPath, route.depth, false,
                    sid, rootSid, roundId, cleanSysStr(msg.getSystemParam("userId", "")));
            putMsg(target, report);
        } catch (Throwable t) {
            try { putLog("agent tool report failed: " + t, LogLevel.DEBUG); } catch (Throwable ignored) {}
        }
    }

    private static String statusTextOf(String status) {
        if (TOOL_STATUS_DONE.equals(status)) return "完成";
        if (TOOL_STATUS_ERROR.equals(status)) return "失败";
        if (TOOL_STATUS_TIMEOUT.equals(status)) return "超时";
        if (TOOL_STATUS_ABORTED.equals(status)) return "已中断";
        if (TOOL_STATUS_SKIPPED.equals(status)) return "跳过";
        if (TOOL_STATUS_REJECTED.equals(status)) return "被拒绝";
        if (TOOL_STATUS_PENDING.equals(status)) return "待批准";
        if (TOOL_STATUS_CLARIFIED.equals(status)) return "待澄清";
        return status;
    }

    /**
     * 过程汇报处理（agentReport 动作）：
     * 有上级（本轮路由 reportTo 非空）→ 原样转发给上级 agent 的输入接口（加 hop，防环）；
     * 会话 agent（根）→ 记入会话工作态，并按策略把过程说明转成当前轮次的 narration 帧推给界面。
     * 全程非阻塞、异常全吞，绝不进入 LLM/工具循环。
     */
    protected TLMsg handleAgentReport(Object fromWho, TLMsg msg) {
        try {
            if (msg == null) return null;
            if (msg.getIntParam(TLAgentReport.F_HOP, 0) > TLAgentReport.MAX_HOP) return null;
            String sid = cleanSysStr(msg.getSystemParam(AI_P_SESSIONID, ""));
            String rootSid = cleanSysStr(msg.getSystemParam("rootSessionId", ""));
            if (rootSid.isEmpty()) rootSid = sid;
            String roundId = cleanSysStr(msg.getSystemParam(AI_P_ROUNDID, ""));
            TLAgentReport.Route route = reportRoutes.get(reportRouteKey(rootSid, roundId));
            if (route != null && !route.reportTo.isEmpty()) {
                IObject parent = TLAgentReport.resolveEndpoint(route.reportTo);
                if (parent == null || parent == this) return null;
                putMsg(parent, TLAgentReport.relayCopy(msg));
                return null;
            }
            ActiveStream as = activeStreams.get(rootSid);
            if (route == null && as == null) return null; // 未知归属且非活跃会话：静默丢弃
            recordSessionReport(rootSid, msg);
            if (as != null && TLAgentReport.isSpeakable(msg, reportSpeakMaxDepth)) {
                String text = msg.getStringParam(TLAgentReport.F_TEXT, "");
                if (text != null && !text.trim().isEmpty()) {
                    as.sink.onNarration(text, false, 0);
                }
            }
        } catch (Throwable t) {
            try { putLog("agent report handle failed: " + t, LogLevel.DEBUG); } catch (Throwable ignored) {}
        }
        return null;
    }

    /** 记一条过程汇报进会话工作态（有界，按 rootSessionId 归集；会话 agent / 外部查询用）。 */
    private void recordSessionReport(String rootSid, TLMsg msg) {
        if (rootSid == null || rootSid.isEmpty()) return;
        java.util.Deque<TLMsg> q = sessionReports.computeIfAbsent(rootSid,
                k -> new java.util.concurrent.ConcurrentLinkedDeque<>());
        TLMsg copy = new TLMsg();
        copy.setAction(TLAgentReport.ACTION);
        copy.addArgs(msg.getArgs());
        copy.addSystemArgs(msg.getSystemArgs());
        q.addLast(copy);
        while (q.size() > SESSION_REPORTS_MAX) q.pollFirst();
    }

    /** 查询会话工作态（getAgentReports 动作）：参数 sessionId / systemArgs sessionId（身份只信 systemArgs）。 */
    protected TLMsg getAgentReports(TLMsg msg) {
        // H-17：与 resolveSessionId 同口径（systemArgs 优先）；带调用方身份时做会话归属校验
        String sid = msg == null ? "" : resolveSessionId(msg, "");
        if (msg != null && !sid.isEmpty()) {
            TLMsg deny = denyReportAccess(msg, sid);
            if (deny != null) return deny;
        }
        java.util.Deque<TLMsg> q = sid.isEmpty() ? null : sessionReports.get(sid);
        java.util.List<Map<String, Object>> out = new ArrayList<>();
        if (q != null) {
            for (TLMsg r : q) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("kind", r.getStringParam(TLAgentReport.F_KIND, ""));
                m.put("text", r.getStringParam(TLAgentReport.F_TEXT, ""));
                m.put("agent", r.getStringParam(TLAgentReport.F_AGENT, ""));
                m.put("agentPath", r.getStringParam(TLAgentReport.F_AGENT_PATH, ""));
                m.put("depth", r.getIntParam(TLAgentReport.F_DEPTH, 0));
                out.add(m);
            }
        }
        return createMsg().setParam(RESULT, true).setParam("reports", out);
    }

    /**
     * getAgentReports 归属校验（H-17）：带调用方身份（systemArgs userId 优先，args 兜底）时
     * 查 sessionManager 属主——已登记属主且不匹配则拒绝；无身份（内部/测试）或属主未知放行。
     */
    private TLMsg denyReportAccess(TLMsg msg, String sid) {
        Object su = msg.getSystemParam("userId", null);
        String caller = su != null ? String.valueOf(su) : msg.getStringParam("userId", "");
        if (caller == null || caller.isEmpty() || "null".equals(caller)) return null;
        if (sessionManagerName == null || sessionManagerName.isEmpty()) return null;
        try {
            TLMsg q = createMsg().setAction("sessionOwner").setParam(AI_P_SESSIONID, sid);
            q.setSystemParam(IGNOREMODULEISNULL, true);
            TLMsg r = putMsg(sessionManagerName, q);
            if (r == null) return null;
            if (Boolean.FALSE.equals(r.getParam(IGNOREMODULEISNULL))) return null;
            if (!r.parseBoolean(RESULT, false)) return null;
            if (r.parseBoolean("found", false)) {
                String owner = r.getStringParam("owner", "");
                if (!owner.isEmpty() && !owner.equals(caller))
                    return createMsg().setParam(RESULT, false)
                            .setParam("error", "无权访问该会话: " + sid);
            }
        } catch (Exception ignored) { }
        return null;
    }

    /**
     * Provider 流式回调入口（跑在 OkHttp 回调线程）：
     * 只做三件事——chunk 转发给 sink、done 唤醒等待线程、error 唤醒并带错误。
     * 不再执行任何工具循环/审批/保存逻辑。
     */
    protected TLMsg onStreamResult(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        StreamHandle handle = streamHandles.get(sessionId);
        if (handle == null) return null;   // 已收尾/迟到事件：丢弃
        // 事件带 roundId 时按 roundId 过滤：/stop 后旧请求若仍在途，迟到的 chunk/done
        // 不能命中同会话新轮次的 handle（handle 在 cleanup 时已按旧 roundId 移除）。
        String eventRound = msg.getStringParam(AI_P_ROUNDID, null);
        if (eventRound != null && !eventRound.isEmpty()
                && !eventRound.equals(handle.roundId)) {
            putLog("Dropped stale stream event: session=" + sessionId
                    + " eventRound=" + eventRound + " handleRound=" + handle.roundId,
                    LogLevel.DEBUG);
            return null;
        }
        if (msg.parseBoolean(AI_P_STREAMDONE, false)) {
            handle.complete(msg);
        } else if (msg.containsParam(AI_P_STREAMERROR)) {
            handle.fail(msg.getStringParam(AI_P_STREAMERROR, "流式错误"));
        } else if (msg.containsParam(AI_P_CHUNK) && !handle.isCompleted()) {
            // done 之后、streamHandles.remove 之前的迟到 chunk 不能推给 UI
            handle.sink.onChunk(msg.getStringParam(AI_P_CHUNK, ""));
        }
        // reasoning chunk 保持现状：不推 UI；推理内容随 done 消息进入 history/trace
        return null;
    }

    /**
     * 向注册表（控制中心/旧 moduleRegistry）注册子模块，以家族名字为 key。
     * registry 未配置时静默跳过（IGNOREMODULEISNULL）。
     * public：TLToolManager（工具管理内脏）经此注册 skill/agent。
     */
    public void registerToRegistry(String subName, Object module, String moduleType) {
        if (module == null) return;
        String familyName = module instanceof TLBaseModule
                ? ((TLBaseModule) module).getFamilyName() : getName() + ":" + subName;
        TLMsg msg = createMsg().setAction(REGISTRY_REGISTER)
                .setParam(REGISTRY_P_KEY, familyName)
                .setParam(MODULENAME, subName)
                .setParam(INSTANCE, module);
        // owner 由 familyName 自描述，type 由 instanceof 判断，无需额外存储
        msg.setSystemParam(IGNOREMODULEISNULL, true);
        if (controlCenterName != null)
            putMsg(controlCenterName, msg);
    }

    /**
     * 通用实例投递：消息 systemArgs 里带目标实例引用时，直接投给该实例
     * （用于 agent 私有子模块的外部事件回调——按名寻址够不着，实例由发起方自备）。
     * 消息原样透传（含动作名与参数），子模块自行分发。
     */
    private TLMsg dispatchToInstance(TLMsg msg) {
        Object target = msg.getSystemParam(AI_P_TARGETINSTANCE, null);
        if (!(target instanceof IObject)) return null;
        TLMsg m = createMsg().setAction(msg.getAction());
        m.addArgs(msg.getArgs());
        m.addSystemArgs(msg.getSystemArgs());
        m.removeSystemParam(AI_P_TARGETINSTANCE);   // 防止再转投
        return putMsg((IObject) target, m);
    }

    // ======================== Context操作 ========================

    protected TLMsg getAgentContext(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        TLMsg ctxMsg = createMsg()
                .setAction(CONTEXT_GETMESSAGES)
                .setParam(AI_P_SESSIONID, sessionId);
        return putMsg(contextModuleName, ctxMsg);
    }

    protected TLMsg clearAgentContext(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        TLMsg ctxMsg = createMsg()
                .setAction(CONTEXT_CLEAR)
                .setParam(AI_P_SESSIONID, sessionId);
        // 清除缓存统计
        if (llmProvider != null) {
            providerClearSessionCacheStats(sessionId);
        }
        return putMsg(contextModuleName, ctxMsg);
    }

    /**
     * 会话运行态快照：running 之外带各会话 map 的残留标志（/runstate 诊断用，排障/验收
     * deleteSession 清理是否生效）。只读，不创建任何条目。
     */
    protected TLMsg getSessionRunState(Object fromWho, TLMsg msg) {
        String runSid = resolveSessionId(msg, "default");
        java.util.concurrent.atomic.AtomicBoolean flag = cancelFlags.get(runSid);
        return createMsg().setParam(RESULT, true)
                .setParam("running", getSessionRunCount(runSid))
                // 活跃 chat 线程（runCount 之外的独立判据：chatStream 提交前登记的窗口）
                .setParam("hasChatThread", hasActiveChatThread(runSid))
                .setParam("hasCancelFlag", flag != null)
                // 取消标志的"值"：每轮 doChat 会把值复位为 false 但保留 map 条目，
                // 只看 hasCancelFlag（containsKey）会把正常新一轮误判成"仍在停止"。
                .setParam("cancelled", flag != null && flag.get())
                .setParam("hasTokenUsage", sessionTokenUsage.containsKey(runSid))
                .setParam("hasRoundLock", sessionRoundLocks.containsKey(runSid))
                .setParam("hasPendingInjection", pendingTaskInjections.containsKey(runSid))
                .setParam("hasPendingSteering", pendingSteering.containsKey(runSid))
                .setParam("hasPendingAgentEvents", pendingAgentEvents.containsKey(runSid))
                .setParam("hasStreamHandle", streamHandles.containsKey(runSid));
    }

    /**
     * 删除会话后的运行态清理（agentService.deleteSession 广播给所有已注册 agent）。
     * 只清空闲会话：在跑（runCount>0 或仍持有 chat 线程）返回 busy，避免误删活跃状态。
     * 与彻底删用户的 purgeSessionRuntime 同口径：判空闲+清 map 必须在会话锁内一次完成
     * （prepareChat 的线程登记/取消标志取引用/sessionRoundBegin 也用同一把锁）。拆成
     * "先判空闲再删锁对象"两步的旧实现与并发的 sessionRoundBegin 竞态：两步之间起的新轮
     * 会被清掉运行态，同会话出现两把锁，轮次与结果注入的互斥失效。
     */
    protected TLMsg clearSessionRuntime(Object fromWho, TLMsg msg) {
        String sessionId = resolveSessionId(msg, "");
        if (sessionId.isEmpty())
            return createMsg().setParam(RESULT, false).setParam("error", "missing sessionId");
        boolean cleared = false;
        SessionLockEntry e = acquireSessionLock(sessionId);
        try {
            synchronized (e.monitor) {
                if (getSessionRunCount(sessionId) > 0 || chatThreads.containsKey(sessionId))
                    return createMsg().setParam(RESULT, false)
                            .setParam("error", "busy").setParam(AI_P_SESSIONID, sessionId);
                if (cancelFlags.remove(sessionId) != null) cleared = true;
                if (sessionTokenUsage.remove(sessionId) != null) cleared = true;
                if (pendingTaskInjections.remove(sessionId) != null) cleared = true;
                if (pendingSteering.remove(sessionId) != null) cleared = true;
                if (clearAgentEvents(sessionId)) cleared = true;
                if (streamHandles.remove(sessionId) != null) cleared = true;
                // H-16：过程汇报队列同样属于运行态/用户数据——旧实现两处清理都漏了它
                if (sessionReports.remove(sessionId) != null) cleared = true;
                if (sessionRunCounts.remove(sessionId) != null) cleared = true;
                // 锁条目在持锁且确认空闲、且没有其他使用者/等待者时才摘除（acquire 先登记 users）：
                // 已在旧锁上等待的线程继续使用旧锁，新线程不会拿到另一把新锁。
                // 不计入 cleared：它是内部同步对象，不是用户可见的"有残留状态"。
                removeSessionLockIfUnused(sessionId, e);
            }
        } finally {
            releaseSessionLock(sessionId, e);
        }
        if (llmProvider != null) {
            try { providerClearSessionCacheStats(sessionId); } catch (Exception ignored) { }
        }
        return createMsg().setParam(RESULT, true)
                .setParam(AI_P_SESSIONID, sessionId).setParam("cleared", cleared);
    }

    // ======================== 彻底删除用户：运行态清理 ========================

    @Override
    public TLMsg purgeUserData(TLMsg request) {
        if (!"runtime".equals(request.getStringParam("phase", "")))
            return createMsg().setParam(RESULT, true).setParam("skipped", true);
        return purgeSessionRuntime(
                request.getStringParam("userId", ""),
                request.getListParam("sessionIds", new java.util.ArrayList<>()),
                request.getLongParam("waitMs", 5000L));
    }

    /**
     * 停止并清理指定会话的运行态：stopChat → 等待 runCount 归零/线程退出 → 清 map/context。
     * 等待超时返回 still_running 且不改动任何状态（数据删除必须等运行真正结束）。
     */
    private TLMsg purgeSessionRuntime(String userId, java.util.List<String> sessionIds, long waitMs) {
        java.util.Set<String> targets = new java.util.LinkedHashSet<>();
        for (String sid : sessionIds) if (sid != null && !sid.isEmpty()) targets.add(sid);
        // 只对本实例真正持有运行态的会话调用 stopChat：否则每个 Agent 实例都会给别人的会话
        // 写一个 cancelFlag（计数也会按"实例数×会话数"虚高）。
        java.util.List<String> local = new java.util.ArrayList<>();
        for (String sid : targets) {
            if (getSessionRunCount(sid) > 0 || chatThreads.containsKey(sid)
                    || cancelFlags.containsKey(sid) || sessionTokenUsage.containsKey(sid)
                    || streamHandles.containsKey(sid) || pendingTaskInjections.containsKey(sid)
                    || pendingAgentEvents.containsKey(sid))
                local.add(sid);
        }
        int stopped = 0;
        for (String sid : local) {
            try {
                TLMsg stop = createMsg().setAction(AGENT_STOPCHAT).setParam(AI_P_SESSIONID, sid);
                stopChat(this, stop);
                stopped++;
            } catch (Exception e) {
                putLog("purge stopChat failed: " + sid + " " + e, LogLevel.WARN, "purge");
            }
        }
        java.util.Set<String> waitSet = new java.util.LinkedHashSet<>(local);
        long deadline = System.currentTimeMillis() + Math.max(0L, waitMs);
        java.util.List<String> running = runningSessions(waitSet);
        while (!running.isEmpty() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            running = runningSessions(waitSet);
        }
        if (!running.isEmpty()) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "still_running")
                    .setParam("stillRunning", running);
        }
        int cleared = 0;
        java.util.List<String> reappeared = new ArrayList<>();
        for (String sid : targets) {
            boolean any = false;
            boolean stillActive = false;
            // 与 sessionRoundBegin/End、clearSessionRuntime 同锁：计数与状态删除原子完成
            // （摘登记/清 map 与并发 begin 不再交错，锁条目仅在无其他使用者时摘除）。
            SessionLockEntry e = acquireSessionLock(sid);
            try {
                synchronized (e.monitor) {
                    // 等待期间可能已有新一轮开始（sessionRoundBegin 抢到锁先于 purge）：锁内复查，
                    // 不能删掉新轮的计数/锁/运行态（否则同会话出现两把锁且任务注入覆盖）
                    if (getSessionRunCount(sid) > 0 || hasActiveChatThread(sid)) {
                        stillActive = true;
                    } else {
                        if (cancelFlags.remove(sid) != null) any = true;
                        if (sessionTokenUsage.remove(sid) != null) any = true;
                        if (pendingTaskInjections.remove(sid) != null) any = true;
                        if (pendingSteering.remove(sid) != null) any = true;
                        if (clearAgentEvents(sid)) any = true;
                        if (streamHandles.remove(sid) != null) any = true;
                        // H-16：过程汇报队列（含 agent 路径/工具文案）彻底删除时一并清
                        if (sessionReports.remove(sid) != null) any = true;
                        Thread th = chatThreads.get(sid);
                        if (th != null && !th.isAlive()) {
                            chatThreads.remove(sid);
                            any = true;
                        }
                        if (sessionRunCounts.remove(sid) != null) any = true;
                        // 锁条目仅在没有其他使用者/等待者时摘除（不计入 any）
                        removeSessionLockIfUnused(sid, e);
                    }
                }
            } finally {
                releaseSessionLock(sid, e);
            }
            if (stillActive) {
                reappeared.add(sid);
                continue;
            }
            if (llmProvider != null) {
                try { providerClearSessionCacheStats(sid); } catch (Exception ignored) { }
            }
            putMsg(contextModuleName, createMsg().setAction(CONTEXT_CLEAR)
                    .setParam(AI_P_SESSIONID, sid));
            if (any) cleared++;
        }
        if (!reappeared.isEmpty()) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "still_running")
                    .setParam("stillRunning", reappeared);
        }
        putLog("Agent runtime purged: user=" + userId + " sessions=" + cleared, LogLevel.INFO, "purge");
        return createMsg().setParam(RESULT, true)
                .setParam("sessionsStopped", stopped)
                .setParam("stateCleared", cleared);
    }

    private java.util.List<String> runningSessions(java.util.Set<String> targets) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String sid : targets) {
            if (getSessionRunCount(sid) > 0) {
                out.add(sid);
                continue;
            }
            Thread th = chatThreads.get(sid);
            if (th != null && th.isAlive()) out.add(sid);
        }
        return out;
    }

    /**
     * 断点恢复时向审批模块查本次审批的终态（approved/rejected/pending/lost）。
     * 返回审批响应 TLMsg；无审批模块（未启用审批）或查询失败返回 null（调用方按 pending 处理）。
     */
    private TLMsg queryApproval(String approvalId) {
        if (approvalId == null || approvalId.isEmpty()) return null;
        try {
            TLMsg q = createMsg().setAction(APPROVAL_QUERY).setParam(AI_P_APPROVAL_ID, approvalId);
            q.setSystemParam(IGNOREMODULEISNULL, true);   // 缺模块静默（默认行为会关停整个应用）
            TLMsg r = putMsg(approvalModuleName, q);
            // 缺模块时 putMsg 返回的是带 IGNOREMODULEISNULL 的空壳（非 null）——按"无 decision 即无 gate"兜住
            if (r == null || r.getStringParam("decision", "").isEmpty()) return null;   // 无 gate / 非审批响应
            return r;
        } catch (Exception e) {
            putLog("query approval decision failed: " + e, LogLevel.WARN);
            return null;
        }
    }

    /**
     * 审批断点恢复校验：审批记录必须属于当前会话（或根会话）、待执行工具调用、同一用户。
     * 通过返回 null；失败返回诊断串（调用方拒绝恢复）。
     *
     * <p>path_access 路径审批的审批记录 toolName 是占位串（"path_access"），不是模型真实
     * 调用的函数名——不能用 toolName 相等来校验，改靠 toolCallId + sessionId + userId；
     * 审批来源以 ruleId 为准（旧记录无 ruleId 时回落 toolName 判断兼容）。</p>
     */
    static String verifyApprovalResume(TLMsg approvalState, TLToolCall savedTc,
                                       String sessionId, String rootSid, String userId) {
        String approvalSid = approvalState.getStringParam("sessionId", "");
        String approvalRootSid = approvalState.getStringParam("rootSessionId", "");
        boolean sidOk = approvalSid.isEmpty()
                || approvalSid.equals(sessionId)
                || (!approvalRootSid.isEmpty()
                        && (approvalRootSid.equals(sessionId)
                                || approvalRootSid.equals(rootSid)));
        String approvalTcId = approvalState.getStringParam("toolCallId", "");
        // 嵌套审批（派生业务会话内的审批上浮到对话 Agent）：审批记录属于子会话
        // （sessionId=派生会话，rootSessionId=当前人类会话），父层待执行工具是委派 Agent 调用，
        // 其 toolCallId/toolName 与审批记录里的内层工具天然不同——由子 Agent 恢复时再严格校验。
        boolean derivedApproval = !approvalSid.isEmpty() && !approvalSid.equals(sessionId)
                && !approvalRootSid.isEmpty()
                && (approvalRootSid.equals(sessionId) || approvalRootSid.equals(rootSid));
        boolean tcOk = derivedApproval || approvalTcId.isEmpty() || savedTc == null
                || savedTc.getId() == null || approvalTcId.equals(savedTc.getId());
        // 审批归属用户校验：防拿到同会话/同 rootSessionId 其他用户的 approvalId 重放
        String approvalUserId = approvalState.getStringParam("userId", "");
        boolean uidOk = approvalUserId.isEmpty() || approvalUserId.equals(userId);
        boolean pathAccess = isPathAccessApproval(approvalState);
        boolean policyUnclassified = isPolicyUnclassifiedApproval(approvalState);
        String approvalTool = approvalState.getStringParam(AI_P_APPROVAL_TOOLNAME, "");
        boolean toolOk = derivedApproval || pathAccess || policyUnclassified
                || approvalTool.isEmpty() || savedTc == null
                || approvalTool.equals(savedTc.getFunctionName());
        if (sidOk && tcOk && toolOk && uidOk) return null;
        return "sidOk=" + sidOk + " tcOk=" + tcOk + " toolOk=" + toolOk + " uidOk=" + uidOk;
    }

    /** 审批来源是否为路径守卫（ruleId 优先；旧记录无 ruleId 回落 toolName=="path_access"） */
    static boolean isPathAccessApproval(TLMsg approvalState) {
        if (approvalState == null) return false;
        String ruleId = approvalState.getStringParam("ruleId", "");
        if (ruleId != null && !ruleId.isEmpty()) return "path_access".equals(ruleId);
        return "path_access".equals(approvalState.getStringParam(AI_P_APPROVAL_TOOLNAME, ""));
    }

    /** 审批来源是否为"未声明策略+敏感参数"门禁（ruleId=policy_unclassified 或 policy_unclassified:<tool>） */
    static boolean isPolicyUnclassifiedApproval(TLMsg approvalState) {
        if (approvalState == null) return false;
        String ruleId = approvalState.getStringParam("ruleId", "");
        return ruleId != null && (ruleId.equals("policy_unclassified")
                || ruleId.startsWith("policy_unclassified:"));
    }

    /** 断点恢复时的免复批来源：path_access / policy_unclassified / static（分支只跳过来源门禁） */
    static String approvalResumeOrigin(TLMsg approvalState) {
        if (isPathAccessApproval(approvalState)) return "path_access";
        if (isPolicyUnclassifiedApproval(approvalState)) return "policy_unclassified";
        return "static";
    }

    /**
     * 恢复历史构造：context 默认 system 置顶 + 历史。
     * DB 增量保存不含 index 0 的 context system，恢复必须显式补（每次从 DB 历史重新构造
     * 且 REPLACE 全量替换，不会累积重复）。
     * 始终返回调用方独占的新列表：resume/llmInput 之后 history 会被就地增删（工具结果、
     * 模板替换），直接返回调用方列表会让调用方持有的数据被污染。
     * 历史首条已是 system 时替换而非再插一条（llmInput 可能自带 system，否则双 system 发给模型）。
     */
    private List<TLConversationHistory> withContextSystem(List<TLConversationHistory> loadedHistory) {
        if (loadedHistory == null) return null;
        HashMap<String, String> ctxParams = modulesParams.get(contextModuleName);
        String sysTpl = ctxParams != null ? ctxParams.get("defaultSystemMessage") : null;
        boolean hasSys = sysTpl != null && !sysTpl.trim().isEmpty();
        List<TLConversationHistory> h = new ArrayList<>(loadedHistory.size() + 1);
        if (hasSys) {
            h.add(new TLConversationHistory(TLConversationHistory.Role.system, sysTpl));
            if (!loadedHistory.isEmpty()
                    && loadedHistory.get(0).getRole() == TLConversationHistory.Role.system) {
                h.addAll(loadedHistory.subList(1, loadedHistory.size()));
                return h;
            }
        }
        h.addAll(loadedHistory);
        return h;
    }

    /**
     * 加载历史到上下文（供 agentService 在 /continue 时调用）。
     * Agent 负责转发给内部的 context 模块，外部不需要知道 context 模块名。
     */
    @SuppressWarnings("unchecked")
    protected TLMsg loadHistory(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        List<TLConversationHistory> history =
                (List<TLConversationHistory>) msg.getParam(AI_P_MESSAGEHISTORY);
        if (history == null || history.isEmpty()) {
            return createMsg().setParam(RESULT, false).setParam("error", "Empty history");
        }
        // context system 置顶 + DB 历史（DB 不含 context system，直接替换会永久丢失）
        history = withContextSystem(history);
        // 恢复的历史可能含中断产生的残缺 tool 对（旧版本保存的）——先净化再入 context
        sanitizeToolPairs(history);
        TLMsg ctxMsg = createMsg()
                .setAction(CONTEXT_REPLACE)
                .setParam(AI_P_SESSIONID, sessionId)
                .setParam(AI_P_MESSAGEHISTORY, history);
        putMsg(contextModuleName, ctxMsg);
        putLog("History loaded: sessionId=" + sessionId + " msgs=" + history.size(), LogLevel.DEBUG);
        return createMsg().setParam(RESULT, true).setParam("count", history.size());
    }

    // resumeSession / findLatestSession / listIncompleteCheckpoints / findIncompleteCheckpoints
    // / listSessions / logIncompleteCheckpoints 已移到 TLSessionManager

    protected TLMsg setSystemMsg(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        String systemMsg = msg.getStringParam(AI_P_SYSTEMMESSAGE, "");
        TLMsg ctxMsg = createMsg()
                .setAction(CONTEXT_SETSYSTEM)
                .setParam(AI_P_SESSIONID, sessionId)
                .setParam(AI_P_SYSTEMMESSAGE, systemMsg);
        return putMsg(contextModuleName, ctxMsg);
    }

    // ======================== Memory操作 ========================

    protected TLMsg saveAgentMemory(Object fromWho, TLMsg msg) {
        // 任务执行会话（task_*，定时/后台任务的机器触发轮次）不写长期记忆：
        // 其"提问 → 回答"碎片对用户记忆无价值，且会被下一轮召回，形成"坏输出回流"闭环
        //（2026-10-06 事故：一次复读记忆的输出被存为碎片，后续每轮召回再喂回，越滚越坏）
        String sid = msg.getStringParam(AI_P_SESSIONID, "");
        if (sid != null && sid.startsWith("task_")) {
            return createMsg().setParam(RESULT, true).setParam("skipped", true);
        }
        // 防"摘要器思考文本"回流：这类脏内容入库后会被反复召回、模型再复读，形成闭环（2026-10-06 复读事故）
        Object mvObj = msg.getParam(AI_P_MEMORYVALUE);
        String mv = mvObj == null ? "" : String.valueOf(mvObj);
        if (mv.contains("压缩为一段简洁的中文摘要") || mv.contains("我们需要回答用户")
                || mv.contains("对话历史碎片")) {
            putLog("Skip polluted memory fragment", LogLevel.WARN);
            return createMsg().setParam(RESULT, true).setParam("skipped", true);
        }
        String storeName = msg.getStringParam("storeName", defaultMemoryStore);
        TLBaseMemory memory = memoryStores.get(storeName);
        if (memory == null) {
            return createMsg().setParam(RESULT, false).setParam("error", "Memory store not found: " + storeName);
        }
        TLMsg memMsg = createMsg()
                .setAction(MEMORY_STORE)
                .setParam(AI_P_SESSIONID, msg.getStringParam(AI_P_SESSIONID, "default"))
                .setParam("userId", msg.getStringParam("userId", msg.getStringParam(AI_P_SESSIONID, "default")))
                .setParam(AI_P_MEMORYKEY, msg.getStringParam(AI_P_MEMORYKEY, ""))
                .setParam(AI_P_MEMORYVALUE, msg.getParam(AI_P_MEMORYVALUE))
                .setParam(AI_P_MEMORYTAG, msg.getStringParam(AI_P_MEMORYTAG, null))
                .setParam(AI_P_MEMORYEXPTIME, msg.getIntParam(AI_P_MEMORYEXPTIME, -1))
                // 透传：agentName（摘要 LLM 借用目标）与 maxSeq（摘要 coverSeq 衔接）
                .setParam("agentName", msg.getStringParam("agentName", null))
                .setParam("maxSeq", msg.getIntParam("maxSeq", 0));
        return putMsg(memory, memMsg);
    }

    @SuppressWarnings("unchecked")
    protected TLMsg recallAgentMemory(Object fromWho, TLMsg msg) {
        // beforeMsgTable 钩子消息：doMsgList 会复制原 AGENT_CHAT 的 systemArgs，框架 ID 从系统参数区提
        String sessionId = String.valueOf(msg.getSystemParam(AI_P_SESSIONID, "default"));
        String userId = String.valueOf(msg.getSystemParam("userId", sessionId));
        String userMessage = msg.getStringParam(AI_P_MEMORYQUERY,
                msg.getStringParam(AI_P_USERMESSAGE, ""));
        int topK = msg.getIntParam(AI_P_TOPK, defaultMemoryTopK);
        String tag = msg.getStringParam(AI_P_MEMORYTAG, null);
        Set<String> seenKeys = new java.util.HashSet<>();
        // 关键词命中单独标记：合并截断时给它们优先权（见下方排序），否则较旧的关键词
        // 匹配会被大量最近的记忆按时间挤掉。
        Set<String> keywordKeys = new java.util.HashSet<>();
        List<TLMemoryEntry> allEntries = new ArrayList<>();

        for (String storeName : memoryStores.keySet()) {
            TLBaseMemory memory = memoryStores.get(storeName);
            if (memory == null) continue;

            // 路1: contains() 关键词精准匹配，搜索范围放大，关键词本身已做过滤
            if (!userMessage.isEmpty()) {
                collectSearch(memory, sessionId, userId, userMessage, tag, 100,
                        allEntries, seenKeys, keywordKeys);
                // 完整问句 LIKE 对旧记忆常匹配不到（如「你还记得我的喜好么」）：
                // 对「喜好/身份」类问题追加通用关键词召回（喜欢/偏好/称呼…），旧偏好摘要能命中
                for (String kw : extendMemoryQueryKeywords(userMessage)) {
                    collectSearch(memory, sessionId, userId, kw, tag, 100,
                            allEntries, seenKeys, keywordKeys);
                }
            }

            // 路2: 最近记忆（无关键词过滤），补上 contains() 漏掉的语义相关记忆
            collectSearch(memory, sessionId, userId, "", tag, topK, allEntries, seenKeys, null);
        }

        // 关键：当前会话的 chat_history 不能当"过往记忆"注入——它已经在对话上下文里，
        // 重复注入会让上一轮用户指令变成一条 system 记忆，模型可能误当成本轮任务
        // （2026-11-14 会话 11 轮：上一轮"图例错位"记忆 + 6 条旧门禁提示，模型答非所问）。
        // 当前会话的 session_summary 保留（长会话上下文裁剪后仍需要摘要衔接）。
        final String currentSessionId = sessionId;
        allEntries.removeIf(e -> isCurrentSessionChatHistory(e, currentSessionId));

        // 旧回合"工作流已暂停在节点 X，等待人工批准"的悬挂状态：未决审批看起来像待办，
        // 召回后极易被模型当成当前任务（2026-12-13 真机：汉堡询价完成后被旧"再来两首
        // 爱情诗…工作流已暂停"带偏，同轮又调 poemWorkflow）。默认过滤，可用参数关闭。
        if (memoryFilterPaused) {
            int beforeFilter = allEntries.size();
            allEntries.removeIf(TLAiAgent::isDanglingPausedWorkflowMemory);
            if (beforeFilter != allEntries.size())
                putLog("Memory recall: filtered " + (beforeFilter - allEntries.size())
                        + " paused-workflow entries", LogLevel.DEBUG);
        }

        // 按时间倒序；超 topK 时关键词命中优先保留（组内仍按时间倒序），其余按时间补足。
        // 纯时间排序会让较旧的关键词命中被最近记忆挤掉。
        allEntries.sort((a, b) -> Long.compare(b.getCreatedAt(), a.getCreatedAt()));
        if (allEntries.size() > topK) {
            List<TLMemoryEntry> hits = new ArrayList<>();
            List<TLMemoryEntry> rest = new ArrayList<>();
            for (TLMemoryEntry e : allEntries)
                (keywordKeys.contains(e.getKey()) ? hits : rest).add(e);
            List<TLMemoryEntry> merged = new ArrayList<>(topK);
            for (TLMemoryEntry e : hits) {
                if (merged.size() >= topK) break;
                merged.add(e);
            }
            for (TLMemoryEntry e : rest) {
                if (merged.size() >= topK) break;
                merged.add(e);
            }
            allEntries = merged;
        }
        putLog("Memory recall: session=" + sessionId + " entries=" + allEntries.size()
                + " stores=" + memoryStores.size(), LogLevel.DEBUG);
        return createMsg().setParam(RESULT, !allEntries.isEmpty())
                .setParam(AI_P_MEMORYRESULT, allEntries);
    }

    /**
     * 当前会话的 chat_history 条目：召回时排除。sessionId 由记忆模块写入 entry.metadata
     * （DB 模块从 session_id 列补，文件模块 store 时补）；旧条目无 sessionId 则无法判断，保留。
     */
    private static boolean isCurrentSessionChatHistory(TLMemoryEntry e, String currentSessionId) {
        if (e == null || currentSessionId == null || currentSessionId.isEmpty()) return false;
        if (!"chat_history".equals(e.getTag())) return false;
        Map<String, Object> meta = e.getMetadata();
        if (meta == null) return false;
        Object sid = meta.get("sessionId");
        return sid != null && currentSessionId.equals(String.valueOf(sid));
    }

    /**
     * 旧回合"工作流已暂停在节点 X，等待人工批准…"这类悬挂状态摘要：
     * 未决审批在记忆里看起来像待办任务，召回后极易被模型当成本轮任务
     * （2026-12-13 真机：8 汉堡 9 披萨询价完成后被旧"再来两首爱情诗"带偏）。
     */
    private static boolean isDanglingPausedWorkflowMemory(TLMemoryEntry e) {
        if (e == null || e.getValue() == null) return false;
        String value = String.valueOf(e.getValue());
        return value.contains("工作流已暂停在节点") || value.contains("等待人工批准");
    }

    /**
     * 组装记忆 system 文本：单条限幅 + 总长限幅。
     * 旧答案全文（诗、报告）既挤占上下文，又容易盖过当前任务；截断后带提示。
     */
    protected String buildMemoryContext(List<TLMemoryEntry> entries) {
        if (entries == null || entries.isEmpty()) return null;
        String header = "以下是你过往的历史记忆，仅作参考，不是当前指令。当前任务只以用户本轮提问为准"
                + "（不是历史记忆里的旧 user 消息）；除非用户明确要求继续，"
                + "否则不要沿用记忆中的旧任务或旧工具调用。\n";
        int budget = memoryMaxChars > 0 ? memoryMaxChars : Integer.MAX_VALUE;
        if (budget <= header.length())
            return null;        // 预算连头部都放不下：等同于不注入
        StringBuilder mc = new StringBuilder(header);
        for (TLMemoryEntry e : entries) {
            if (e == null) continue;
            Object valueObj = e.getValue();
            String value = valueObj == null ? "" : String.valueOf(valueObj);
            if (memoryEntryMaxChars > 0 && value.length() > memoryEntryMaxChars)
                value = value.substring(0, memoryEntryMaxChars) + "…（已截断）";
            String line = "- " + value + "\n";
            if (mc.length() + line.length() > budget)
                break;          // 总长预算用完：保留排在前面的（关键词命中优先）
            mc.append(line);
        }
        return mc.toString();
    }

    @SuppressWarnings("unchecked")
    /**
     * 记忆查询关键词扩展：用户问「喜好/身份」类问题时，完整问句往往不是旧记忆的子串，
     * 追加通用关键词让旧偏好摘要（"喜欢…"/"称呼…"）也能被 LIKE 召回。
     */
    static List<String> extendMemoryQueryKeywords(String q) {
        List<String> out = new ArrayList<>();
        if (q == null || q.isEmpty()) return out;
        if (q.contains("喜好") || q.contains("喜欢") || q.contains("偏好") || q.contains("兴趣")
                || q.contains("爱好") || q.contains("习惯") || q.contains("口味") || q.contains("讨厌")) {
            out.add("喜欢");
            out.add("偏好");
            out.add("喜好");
            out.add("习惯");
        }
        if (q.contains("我是谁") || q.contains("我叫") || q.contains("名字") || q.contains("称呼")
                || q.contains("身份") || q.contains("昵称")) {
            out.add("称呼");
            out.add("名字");
            out.add("我叫");
            out.add("身份");
        }
        return out;
    }

    private void collectSearch(TLBaseMemory memory, String sessionId, String userId,
                                String query, String tag, int topK,
                                List<TLMemoryEntry> allEntries, Set<String> seenKeys,
                                Set<String> keywordKeys) {
        TLMsg memMsg = createMsg()
                .setAction(MEMORY_SEARCH)
                .setParam(AI_P_SESSIONID, sessionId)
                .setParam("userId", userId)
                .setParam(AI_P_MEMORYQUERY, query)
                .setParam(AI_P_MEMORYTAG, tag)
                .setParam(AI_P_TOPK, topK);
        TLMsg result = putMsg(memory, memMsg);
        if (result == null) return;   // 记忆模块无响应：跳过该路召回，不能 NPE 掉整轮聊天
        List<TLMemoryEntry> entries = (List<TLMemoryEntry>)
                result.getListParam(AI_P_MEMORYRESULT, null);
        if (entries != null) {
            for (TLMemoryEntry e : entries) {
                if (e == null) continue;
                if (seenKeys.add(e.getKey())) {
                    allEntries.add(e);
                    if (keywordKeys != null) keywordKeys.add(e.getKey());
                }
            }
        }
    }

    // ======================== Provider管理 ========================

    protected TLMsg setLlmProvider(Object fromWho, TLMsg msg) {
        String providerName = msg.getStringParam(AI_P_PROVIDER, "");
        if (providerName.isEmpty()) {
            return createMsg().setParam(RESULT, false).setParam("error", "provider name required");
        }
        // getModule 有创建副作用：取一次即可，instanceof 与强转用同一个实例
        Object providerModule = getModule(providerName);
        if (providerModule instanceof TLBaseModule) {
            TLBaseModule module = (TLBaseModule) providerModule;
            llmProvider = module;
            defaultLlmProvider = providerName;

            // 从providersConfig注入参数（消息方式，不直接依赖具体 Provider 类）
            if (providersConfig != null) {
                HashMap<String, String> pConf = providersConfig.get(providerName);
                if (pConf != null) {
                    TLMsg cfgMsg = createMsg().setAction(LLM_SETPROVIDERPARAMS);
                    boolean any = false;
                    if (pConf.get("apiKey") != null) {
                        cfgMsg.setParam(AI_P_APIKEY, pConf.get("apiKey")); any = true;
                    }
                    if (pConf.get("apiBaseUrl") != null) {
                        cfgMsg.setParam(AI_P_APIBASEURL, pConf.get("apiBaseUrl")); any = true;
                    }
                    if (pConf.get("defaultModel") != null) {
                        cfgMsg.setParam(AI_P_MODEL, pConf.get("defaultModel")); any = true;
                    }
                    if (any) putMsg(module, cfgMsg);
                }
            }

            modules.put(providerName, llmProvider);
            putLog("LLM Provider switched to: " + providerName, LogLevel.DEBUG);
            return createMsg().setParam(RESULT, true);
        }
        return createMsg().setParam(RESULT, false).setParam("error", "Provider not found: " + providerName);
    }

    // ======================== 内部辅助方法 ========================

    /**
     * 获取会话上下文历史
     */
    @SuppressWarnings("unchecked")
    /** 发送会话通知给 SessionManager。由 Agent 的 enableCheckpoint 决定是否通知。返回应答（未发送时为 null） */
    private TLMsg notifySessionManager(TLMsg notificationMsg) {
        if (!enableCheckpoint) return null;
        // 可选基础设施：模块名写错/模块创建失败时静默降级，不能按框架默认 shutdown(-1)
        // 把整个应用退掉（一次 sessionUpdated 就足以杀死进程）。
        notificationMsg.setSystemParam(IGNOREMODULEISNULL, true);
        TLMsg r = putMsg(sessionManagerName, notificationMsg);
        // 缺模块分支返回 IGNOREMODULEISNULL=false；正常应答不含该键。
        boolean missing = r != null && r.containsParam(IGNOREMODULEISNULL)
                && !r.parseBoolean(IGNOREMODULEISNULL, true);
        if (missing && !sessionManagerWarned) {
            sessionManagerWarned = true;
            putLog("SessionManager [" + sessionManagerName + "] 不可用：会话不会落盘/恢复，"
                    + "请检查 enableCheckpoint 与 sessionManagerName 配置", LogLevel.WARN);
        } else if (!missing) {
            sessionManagerWarned = false;
        }
        return r;
    }

    // ======================== 会话标题 ========================

    /** 会话标题：首轮完成后异步请 LLM 起名（失败静默、不阻塞收尾）；结果落库 + 事件推前端 */
    private void maybeGenerateSessionTitle(String sessionId, String userId,
                                           String userMessage, boolean firstRound) {
        if (!autoSessionTitle || !firstRound) return;
        // 与落库通道同门禁：子 agent（executeAsTool 共享父 sid，会用子任务文案给父会话起名）/
        // 工作流节点/group 成员默认 enableCheckpoint=false，天然豁免；noHistory 节点也不会每轮空转
        if (!enableCheckpoint) return;
        if (sessionId == null || sessionId.startsWith("task_")) return;   // 任务执行会话不参与
        if (userMessage == null || userMessage.trim().isEmpty()) return;
        final String um = userMessage;
        final String uid = userId == null ? "default" : userId;
        Thread t = new Thread(() -> {
            try {
                String title = generateSessionTitle(um);
                if (title == null || title.isEmpty()) return;
                // 落库：仅当为空时写（不覆盖用户手动改名）；事件只在真的写库后发，
                // 否则前端显示与下次列表拉取会不一致（评审 I3）
                TLMsg stored = notifySessionManager(createMsg().setAction("setSessionTitle")
                        .setParam("sessionId", sessionId)
                        .setParam("userId", uid)
                        .setParam("title", title)
                        .setParam("onlyIfEmpty", true));
                if (stored == null || !stored.parseBoolean("updated", false)) {
                    putLog("Session title not stored (updated=false), skip event: " + sessionId, LogLevel.DEBUG);
                    return;
                }
                // 事件：webui 即时刷新侧栏
                try {
                    Object bus = getModuleInFactory("msgBus");
                    if (bus instanceof IObject) {
                        TLMsg evt = createMsg().setAction("sessionTitle")
                                .setParam("userId", uid)
                                .setParam("sessionId", sessionId)
                                .setParam("title", title);
                        evt.setDestination("sessionTitle");
                        putMsg((IObject) bus, evt);
                    }
                } catch (Exception ignored) { }
                putLog("Session title generated: " + sessionId + " -> " + title, LogLevel.DEBUG);
            } catch (Exception e) {
                putLog("会话起名失败（忽略）: " + e, LogLevel.DEBUG);
            }
        }, "session-title-" + sessionId);
        t.setDaemon(true);
        t.start();
    }

    /** 直接调 provider 生成标题（同摘要器模式：非流式 completion，不经过会话） */
    private String generateSessionTitle(String firstUserMessage) {
        try {
            if (llmProvider == null) return null;
            List<TLConversationHistory> input = new ArrayList<>();
            input.add(new TLConversationHistory(TLConversationHistory.Role.system,
                    "你是会话标题生成器。根据用户的第一条消息生成 6~12 个字的中文会话标题，概括主题；"
                            + "只输出标题本身，不要引号、标点、序号或任何解释。"));
            String um = firstUserMessage.length() > 300 ? firstUserMessage.substring(0, 300) : firstUserMessage;
            input.add(new TLConversationHistory(TLConversationHistory.Role.user, um));
            TLMsg llmMsg = createMsg().setAction(LLM_COMPLETION)
                    .setParam(AI_P_MESSAGEHISTORY, input)
                    // 推理模型（deepseek-v4-flash）的 reasoning 会吃光小 max_tokens，导致 content 为空、
                    // 被"reasoning 提升为正文"兜底成残片标题（真机 trace：21/25 finish_reason=length）。
                    // 与 evals 内部调用同款处理：关推理 + 放宽 maxTokens（评审 I1）
                    .setParam(AI_P_REASONING_MODE, AI_P_REASONING_MODE_DISABLED)
                    .setParam(AI_P_MAXTOKENS, 128);
            TLMsg r = putMsg(llmProvider, llmMsg);
            if (r == null) return null;
            String title = r.getStringParam(AI_P_RESPONSE, null);
            if (title == null) return null;
            title = title.trim().replaceAll("[\\r\\n]+", " ");
            title = title.replaceAll("^[\"“”'‘’《》【】#\\s]+", "").replaceAll("[\"“”'‘’《》【】#\\s]+$", "");
            if (title.length() > 20) title = title.substring(0, 20);
            // 防模型输出英文思考文本（如 "The user wants a title..." 曾被截成 20 字存进标题）：
            // 标题至少含 2 个汉字，否则按失败处理——上层不写库、前端回退显示首句
            int cjk = 0;
            for (int i = 0; i < title.length(); i++) {
                char c = title.charAt(i);
                if (c >= 0x4E00 && c <= 0x9FFF) cjk++;
            }
            if (cjk < 2) return null;
            return title;
        } catch (Exception e) {
            putLog("会话起名 LLM 调用失败（忽略）: " + e, LogLevel.DEBUG);
            return null;
        }
    }

    /** 轮次环节打点：发 recordStage 给监控模块（未配监控时静默忽略，IGNOREMODULEISNULL） */
    private void traceStage(String sessionId, String rootSid, String roundId,
                            String stage, String detail, long durationMs) {
        traceStage(sessionId, rootSid, roundId, stage, detail, durationMs, null, null);
    }

    /**
     * 轮次环节打点（带完整内容载荷）。payload 为多行可读文本（发送给 LLM 的 messages / LLM 返回等），
     * 不经 sanitizeDetail 截断，仅做防御性上限；userId 显式传入——流式回调线程无 ThreadLocal。
     */
    private void traceStage(String sessionId, String rootSid, String roundId,
                            String stage, String detail, long durationMs,
                            String payload, String userId) {
        try {
            TLMsg traceMsg = createMsg().setAction("recordStage")
                    .setParam("agentName", name)
                    .setParam(AI_P_SESSIONID, sessionId)
                    .setParam(AI_P_USERID, userId != null ? userId : currentChatUserId.get())
                    .setParam("rootSessionId", rootSid != null ? rootSid : sessionId)
                    .setParam(AI_P_ROUNDID, roundId)
                    .setParam("stage", stage)
                    .setParam("detail", TLAgentMonitor.sanitizeDetail(detail))
                    .setParam("durationMs", durationMs);
            // payload 非空才挂参（防空消息膨胀）；防御性再截断
            if (payload != null && !payload.isEmpty()) {
                traceMsg.setParam("payload",
                        payload.length() > 8000 ? payload.substring(0, 8000) + "…(已截断)" : payload);
            }
            traceMsg.setSystemParam(IGNOREMODULEISNULL, true);
            putMsg(M_AGENTMONITOR, traceMsg);
        } catch (Exception ignored) {}
    }

    // ======================== /trace llm 完整链路内容格式化 ========================

    /** 单条消息 content 展示上限（字符） */
    private static final int TRACE_MSG_MAX = 500;
    /** 单条 payload 总量上限（字符） */
    private static final int TRACE_TOTAL_MAX = 6000;

    private static String truncateText(String s, int max) {
        if (s == null || s.isEmpty()) return "";
        return s.length() > max ? s.substring(0, max) + "…(已截断)" : s;
    }

    /** 把发送给 LLM 的 messages 渲染为多行可读文本（/trace llm 的 llmRequest payload） */
    private String formatHistoryForTrace(List<TLConversationHistory> history) {
        if (history == null || history.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (TLConversationHistory h : history) {
            if (h == null) continue;
            String line;
            switch (h.getRole()) {
                case system:
                    line = "[system] " + truncateText(h.getContent(), TRACE_MSG_MAX);
                    break;
                case user:
                    line = "[user] " + truncateText(h.getContent(), TRACE_MSG_MAX);
                    break;
                case assistant:
                    if (h.isAssistantWithToolCalls()) {
                        boolean autoDelegate = h.getMetadata() != null
                                && Boolean.TRUE.equals(h.getMetadata().get("autoDelegate"));
                        StringBuilder b = new StringBuilder(
                                autoDelegate ? "[assistant·框架自动委托]" : "[assistant]");
                        if (h.getContent() != null && !h.getContent().isEmpty()) {
                            b.append(" ").append(truncateText(h.getContent(), TRACE_MSG_MAX));
                        }
                        b.append("\n");
                        appendToolCalls(b, h.getToolCalls(), "    ");
                        line = b.toString();
                    } else {
                        line = "[assistant] " + truncateText(h.getContent(), TRACE_MSG_MAX);
                    }
                    break;
                case tool:
                    line = "[tool:" + (h.getName() != null && !h.getName().isEmpty() ? h.getName() : h.getToolCallId())
                            + "] " + truncateText(h.getContent(), TRACE_MSG_MAX);
                    break;
                case reasoning:
                    line = "[reasoning] " + truncateText(h.getReasoningContent(), TRACE_MSG_MAX);
                    break;
                default:
                    continue;
            }
            sb.append(line).append("\n");
            if (sb.length() > TRACE_TOTAL_MAX) {
                sb.setLength(TRACE_TOTAL_MAX);
                sb.append("\n…(已截断，完整消息共 ").append(history.size()).append(" 条)");
                break;
            }
        }
        int len = sb.length();
        if (len > 0 && sb.charAt(len - 1) == '\n') sb.setLength(len - 1);
        return sb.toString();
    }

    /** 把 LLM 返回（content + tool_calls + reasoning）渲染为多行可读文本（/trace llm 的 llmResponse payload） */
    private String formatResponseForTrace(String content, List<TLToolCall> toolCalls, String reasoning) {
        StringBuilder sb = new StringBuilder();
        if (content != null && !content.isEmpty()) {
            sb.append("[response] ").append(truncateText(content, TRACE_MSG_MAX)).append("\n");
        }
        if (toolCalls != null && !toolCalls.isEmpty()) {
            sb.append("[tool_calls]\n");
            appendToolCalls(sb, toolCalls, "  ");
        }
        if (reasoning != null && !reasoning.isEmpty()) {
            sb.append("[reasoning] ").append(truncateText(reasoning, TRACE_MSG_MAX));
        }
        if (sb.length() > TRACE_TOTAL_MAX) {
            sb.setLength(TRACE_TOTAL_MAX);
            sb.append("\n…(已截断)");
        }
        int len = sb.length();
        if (len > 0 && sb.charAt(len - 1) == '\n') sb.setLength(len - 1);
        return sb.toString();
    }

    private static void appendToolCalls(StringBuilder sb, List<TLToolCall> toolCalls, String indent) {
        for (TLToolCall tc : toolCalls) {
            if (tc == null) continue;
            sb.append(indent).append("tool_call ")
                    .append(tc.getFunctionName() != null ? tc.getFunctionName() : "?");
            if (tc.getArguments() != null && !tc.getArguments().isEmpty()) {
                sb.append(" ").append(truncateText(String.valueOf(tc.getArguments()), 200));
            }
            sb.append("\n");
        }
    }

    /** 进程级+会话级 token 上报：每次真实 LLM 响应调用一次；全 0（意图缓存命中/mock fallback）视为非 LLM 调用，跳过 */
    private void reportProcessTokenUsage(long[] usage, long[] cache, String sessionId, String rootSid, String userId) {
        if (usage[0] + usage[1] + usage[2] + cache[0] + cache[1] + cache[2] <= 0) return;
        try {
            TLMsg m = createMsg().setAction(MONITOR_RECORDTOKENUSAGE)
                    .setParam(AI_P_PROMPTTOKENS, usage[0])
                    .setParam(AI_P_COMPLETIONTOKENS, usage[1])
                    .setParam(AI_P_TOTALTOKENS, usage[2])
                    .setParam(AI_P_CACHECREATIONTOKENS, cache[0])
                    .setParam(AI_P_CACHEHITTOKENS, cache[1])
                    .setParam(AI_P_CACHEMISSTOKENS, cache[2])
                    .setParam(AI_P_SESSIONID, sessionId)
                    .setParam(AI_P_ROOTSESSIONID, rootSid != null ? rootSid : sessionId)
                    .setParam(AI_P_USERID, userId != null ? userId : "");
            m.setSystemParam(IGNOREMODULEISNULL, true);
            putMsg(M_AGENTMONITOR, m);
        } catch (Exception ignored) {}
    }

    /** 从 fullHistory 中截取本轮增量消息（从 startIdx 开始到末尾） */
    private List<TLConversationHistory> deltaMessages(List<TLConversationHistory> fullHistory, int startIdx) {
        if (fullHistory == null) return new ArrayList<>();
        // H-18：startIdx<0（异常/未初始化）直接 subList 会抛 IOOBE 打断收尾——夹到 0
        int from = Math.max(0, startIdx);
        if (from >= fullHistory.size()) return new ArrayList<>();
        return new ArrayList<>(fullHistory.subList(from, fullHistory.size()));
    }

    /**
     * 本轮要落盘的完整消息 = 恢复轮原消息前缀 + 本轮新增量。
     * 同 roundId 的写入是 last-wins（文件版追加覆盖、DB 版删后插）：resume 只写新增量
     * 会把原轮 messages（含 assistant(tool_calls) 等）永久覆盖丢——断点恢复后历史残缺。
     * 返回新列表，调用方可安全增删。
     */
    private List<TLConversationHistory> roundMessages(ChatRunContext ctx) {
        List<TLConversationHistory> delta = ctx.history == null
                ? new ArrayList<>() : deltaMessages(ctx.history, ctx.msgStartIdx);
        if (ctx.resumeRoundMessages == null || ctx.resumeRoundMessages.isEmpty()) return delta;
        List<TLConversationHistory> out =
                new ArrayList<>(ctx.resumeRoundMessages.size() + delta.size());
        out.addAll(ctx.resumeRoundMessages);
        out.addAll(delta);
        return out;
    }

    protected List<TLConversationHistory> getContextHistory(String sessionId) {
        TLMsg ctxMsg = createMsg()
                .setAction(CONTEXT_GETMESSAGES)
                .setParam(AI_P_SESSIONID, sessionId);
        TLMsg response = putMsg(contextModuleName, ctxMsg);
        if (response != null && response.containsParam(AI_P_MESSAGEHISTORY)) {
            return (List<TLConversationHistory>) response.getListParam(AI_P_MESSAGEHISTORY, new ArrayList<>());
        }
        return new ArrayList<>();
    }

    /**
     * 保存上下文历史（批量替换，O(1)次消息传递）。
     * 保存前净化残缺 tool 对（stop 中断等产生的孤儿 assistant(tool_calls)/tool 消息）——
     * 从 context 源头清除，避免每轮发送时反复净化、且污染后续恢复。
     */
    protected void saveContextHistory(String sessionId, List<TLConversationHistory> history) {
        List<TLConversationHistory> clean = new ArrayList<>(history);
        sanitizeToolPairs(clean);
        TLMsg replaceMsg = createMsg()
                .setAction(CONTEXT_REPLACE)
                .setParam(AI_P_SESSIONID, sessionId)
                .setParam(AI_P_MESSAGEHISTORY, clean);
        putMsg(contextModuleName, replaceMsg);
    }

    protected List<TLConversationHistory> buildSendList(List<TLConversationHistory> full,
                                                        String memoryContext) {
        return buildSendList(full, memoryContext, -1);
    }

    /**
     * 构建发送给 LLM 的视图列表：
     * system 区（默认 system + 记忆 system）恒保留；其余取尾部 contextViewSize 条原样。
     * 历史未超视图 → 直接全量（兼容现状）。
     * 孤儿 tool 修正：视图开头是 tool 消息时向前补其 assistant(tool_calls)，保证 OpenAI 消息顺序约束。
     *
     * <p>roundStartIdx != -1 时，本轮用户提问恒定保留（窗口外则提到头部，窗口内则上移去重）——
     * 长工具循环（搜索/浏览器/代码）会把 40 条窗口全部冲掉，模型丢掉任务目标后会跑偏，
     * 甚至在清单未完成时自报"办妥了"（2026-11-14 webchat_tianlong_1794627998443 事故）。
     * 同时把本轮最新的 todo 结果提炼成一条 system 提醒注入（不占 tool 配对约束），
     * 避免清单随窗口一起消失。
     */
    protected List<TLConversationHistory> buildSendList(List<TLConversationHistory> full,
                                                        String memoryContext,
                                                        int roundStartIdx) {
        return buildSendList(full, memoryContext, roundStartIdx, null);
    }

    /**
     * @param transientSystem 只进本次发送视图的 system 消息（本轮 todo 收尾门禁），
     *                        不落 history/会话存储；null/空 = 无。
     */
    protected List<TLConversationHistory> buildSendList(List<TLConversationHistory> full,
                                                        String memoryContext,
                                                        int roundStartIdx,
                                                        List<TLConversationHistory> transientSystem) {
        TLConversationHistory roundQuestion = roundQuestionAt(full, roundStartIdx);
        String todoReminder = buildTodoReminder(full, roundStartIdx);
        if (full.size() <= contextViewSize) {
            // 逐条 copy 并记住本轮提问的拷贝：memory/todo system 插入后位置会变，用 identity 找回
            List<TLConversationHistory> all = new ArrayList<>(full.size() + 4);
            TLConversationHistory questionCopy = null;
            for (int i = 0; i < full.size(); i++) {
                TLConversationHistory h = full.get(i);
                if (isLegacyGateSystem(h)) continue;   // 旧轮门禁提示已落盘：不再带给模型
                TLConversationHistory c = h.copy();
                if (i == roundStartIdx) questionCopy = c;
                all.add(c);
            }
            insertTransientSystems(all, transientSystem);
            if (memoryContext != null && !memoryContext.isEmpty()) {
                insertMemorySystem(all, memoryContext);
            }
            if (todoReminder != null) {
                insertSystemAfterLeadingSystems(all, todoReminder);
            }
            attachments.applyManifest(all);
            attachments.applyImageRetention(all);
            sanitizeToolPairs(all);
            attachments.stripImagePayloads(all);
            trimToContextBudget(all, questionCopy == null ? -1 : indexOfIdentity(all, questionCopy));
            return all;
        }
        List<TLConversationHistory> systems = new ArrayList<>();
        List<TLConversationHistory> rest = new ArrayList<>();
        List<Integer> restOrigIdx = new ArrayList<>();     // rest[i] 对应 full 里的下标
        for (int i = 0; i < full.size(); i++) {
            TLConversationHistory h = full.get(i);
            if (h.getRole() == TLConversationHistory.Role.system) {
                if (!isLegacyGateSystem(h)) systems.add(h.copy());   // 旧轮门禁提示不带给模型
            } else {
                rest.add(h.copy());
                restOrigIdx.add(i);
            }
        }
        if (memoryContext != null && !memoryContext.isEmpty()) {
            systems.add(new TLConversationHistory(TLConversationHistory.Role.system, memoryContext));
        }
        if (todoReminder != null) {
            systems.add(new TLConversationHistory(TLConversationHistory.Role.system, todoReminder));
        }
        if (transientSystem != null) {
            for (TLConversationHistory h : transientSystem)
                if (h != null) systems.add(h.copy());
        }
        int startIdx = Math.max(0, rest.size() - contextViewSize);
        // 孤儿 tool 修正（单次补簇）：尾部截取把窗口边界切在 tool 簇中间时，窗口头是 tool、
        // 其 assistant(tool_calls) 在窗外——向 full 借回 [assistant..簇起点) 段，插到该 tool 前。
        // 簇内其余 tool 随前置段一并覆盖，只需补一次；助手更早被裁丢时下方 sanitizeToolPairs 兜底删除。
        // ⚠ 勿改回循环补：addAll(0,prefix)+startIdx 同幅前进会使 startIdx 永远停在同一个 tool 上，
        // 同一前缀无限插入 → 死循环（线程 100% CPU，round 卡在 roundStart 后无任何输出）。
        if (startIdx < rest.size()
                && rest.get(startIdx).getRole() == TLConversationHistory.Role.tool) {
            int idxInFull = restOrigIdx.get(startIdx);     // ← 记下的原始下标（拷贝后 indexOf 按身份找不到了）
            if (idxInFull > 0) {
                for (int i = idxInFull - 1; i >= 0; i--) {
                    TLConversationHistory h = full.get(i);
                    if (h.isAssistantWithToolCalls()) {
                        List<TLConversationHistory> prefix = copyList(full.subList(i, idxInFull));
                        rest.addAll(startIdx, prefix);
                        // 与 rest 同位置一次性插入整段下标；逐项 add(startIdx+k) 会
                        // 把已有元素不断后移，导致 restOrigIdx 与 rest 错位。
                        List<Integer> prefixIdx = new ArrayList<>(prefix.size());
                        for (int k = 0; k < prefix.size(); k++) prefixIdx.add(i + k);
                        restOrigIdx.addAll(startIdx, prefixIdx);
                        // ⚠ 不推进 startIdx：补回的前缀必须留在窗口内——推进会把刚借回的 assistant
                        //   又切出视图，孤儿 tool 被下方 sanitizeToolPairs 删掉，等于白补。
                        //   单次 if（非循环）不存在补簇死循环，安全。
                        break;
                    }
                }
            }
        }
        List<TLConversationHistory> result = new ArrayList<>(systems);
        int roundRestIdx = roundStartIdx < 0 ? -1 : restOrigIdx.indexOf(roundStartIdx);
        // ⚠ 提问在窗口内时不要搬到头部：那会变成 [system][本轮提问][上一轮 messages...]，
        // 模型按最后一条 assistant/tool 继续旧任务（2026-11-14 第 12 轮真机：
        // 用户问肝癌/酒，请求末尾是上一轮"肺癌走 B"的 assistant，答成了旧任务）。
        // 只有提问被窗口裁掉（长工具循环，窗口内全是本轮工具结果）才补到窗口前。
        boolean questionInWindow = roundQuestion != null && roundRestIdx >= startIdx;
        TLConversationHistory questionRef = null;
        if (roundQuestion != null && !questionInWindow) {
            questionRef = roundQuestion.copy();
            result.add(questionRef);
        }
        for (int i = Math.max(0, startIdx); i < rest.size(); i++) {
            result.add(rest.get(i));
            if (i == roundRestIdx) questionRef = rest.get(i);   // 窗口内：保持原时间顺序
        }
        attachments.applyManifest(result);
        attachments.applyImageRetention(result);
        sanitizeToolPairs(result);
        attachments.stripImagePayloads(result);
        trimToContextBudget(result, questionRef == null ? -1 : indexOfIdentity(result, questionRef));
        return result;
    }

    /** 本轮用户提问（roundStartIdx 指向的 user 消息）；未知/越界/非 user 返回 null */
    private static TLConversationHistory roundQuestionAt(List<TLConversationHistory> full,
                                                         int roundStartIdx) {
        if (full == null || roundStartIdx < 0 || roundStartIdx >= full.size()) return null;
        TLConversationHistory h = full.get(roundStartIdx);
        return h != null && h.getRole() == TLConversationHistory.Role.user ? h : null;
    }

    /** 把一条 system 提醒插到头部连续 system 块之后（main system / memory 之后，首个非 system 之前） */
    private static void insertSystemAfterLeadingSystems(List<TLConversationHistory> list, String content) {
        int idx = leadingSystemEnd(list);
        list.add(idx, new TLConversationHistory(TLConversationHistory.Role.system, content));
    }

    /** 把本轮瞬态 system 提醒插到头部连续 system 块之后（只进发送视图，不落 history） */
    private static void insertTransientSystems(List<TLConversationHistory> list,
                                               List<TLConversationHistory> transientSystem) {
        if (transientSystem == null || transientSystem.isEmpty()) return;
        int idx = leadingSystemEnd(list);
        int k = 0;
        for (TLConversationHistory h : transientSystem) {
            if (h == null) continue;
            list.add(idx + k++, h.copy());
        }
    }

    private static int leadingSystemEnd(List<TLConversationHistory> list) {
        int idx = 0;
        while (idx < list.size() && list.get(idx).getRole() == TLConversationHistory.Role.system) idx++;
        return idx;
    }

    /**
     * 旧版本把 todo 收尾门禁提醒作为普通 system 消息落进了 history；跨轮累积后，
     * 后续提问会同时看到多条旧"清单未完成"，被带回到旧任务（2026-11-14 会话 11 轮）。
     * 发送视图过滤掉这些遗留消息；新代码只把门禁提醒放 transientSystem，不再落盘。
     */
    private static boolean isLegacyGateSystem(TLConversationHistory h) {
        if (h == null || h.getRole() != TLConversationHistory.Role.system) return false;
        String c = h.getContent();
        return c != null && (c.startsWith("【任务清单未完成】")
                || c.startsWith("【当前任务清单：仍有未完成项】"));
    }

    /** 按对象身份找下标（copy 后 content/seq 都可能重复，identity 唯一可靠） */
    private static int indexOfIdentity(List<TLConversationHistory> list,
                                       TLConversationHistory target) {
        for (int i = 0; i < list.size(); i++)
            if (list.get(i) == target) return i;
        return -1;
    }

    /**
     * 从本轮最新 todo 工具结果提炼"未完成项" system 提醒。
     * 只认本轮（roundStartIdx 之后）的 todo 结果——上一轮遗留的清单可能与当前话题无关，
     * 不注入；找不到或全部完成返回 null。
     */
    private static String buildTodoReminder(List<TLConversationHistory> full, int roundStartIdx) {
        if (full == null || roundStartIdx < 0 || roundStartIdx >= full.size()) return null;
        String items = TLTodoReminder.latestUnfinishedItems(full, roundStartIdx);
        if (items == null) return null;
        return "【当前任务清单：仍有未完成项】\n" + items
                + "每完成一步请用 todo 工具更新清单；全部完成前不要收尾。";
    }

    /**
     * 记忆 system 的注入位置：若最后一条是 user（非流式 doChat 先入列了用户消息），插到它之前——
     * 记忆 dump 落在提问之后会被小模型当作续写目标：记忆碎片是"提示 → 回答"格式，
     * 模型直接复读其中旧答案（2026-10-06 定时任务把记忆摘要当提醒内容输出的事故根因）。
     * 否则追加到末尾：流式路径 buildSendList 先于本轮用户消息入列，末尾即"用户消息之前"，语义一致。
     */
    private void insertMemorySystem(List<TLConversationHistory> list, String memoryContext) {
        // 记忆是"参考上下文"，不是当前指令：必须放在头部 system 块（主 system 之后、历史之前）。
        // 原实现放在列表末尾（仅最后一条是 user 时插到它前面）——工具循环中末尾是 tool 结果，
        // 记忆成了"最后一条 system"，模型把它当指令、沿旧任务继续。
        // 2026-12-13 真机：8 汉堡 9 披萨询价完成（43 元）后，记忆里旧的"再来两首爱情诗"
        // 被当成新指令，主控在同轮又调 poemWorkflow，最终答非所问。
        // 与长历史分支（memory 放头部 systems）口径统一。
        insertSystemAfterLeadingSystems(list, memoryContext);
    }

    private static List<TLConversationHistory> copyList(List<TLConversationHistory> src) {
        List<TLConversationHistory> out = new ArrayList<>(src.size());
        for (TLConversationHistory h : src) out.add(h.copy());
        return out;
    }

    /** 兼容旧调用：userId 缺省按 sessionId（框架约定）。 */
    protected List<TLAttachmentRef> normalizeAttachments(TLMsg msg, String sessionId) {
        return attachments.normalize(msg, sessionId);
    }

    /** 把调用方传的 AI_P_ATTACHMENTS（List<Map> 四形态）归一化成 ref 列表；解析失败逐条忽略 */
    protected List<TLAttachmentRef> normalizeAttachments(TLMsg msg, String sessionId, String userId) {
        return attachments.normalize(msg, sessionId, userId);
    }

    /**
     * 从工具输出里提取"技能表态要给模型看"的图片。
     * 缺省不给（保守默认）——技能必须在输出 JSON 里写 "image_for_model": true。
     * 返回 null 表示"未声明或解析不可用"，调用方保持原文本不动。
     */
    protected List<TLAttachmentRef> extractDeclaredImages(String output, String userId,
                                                          List<TLConversationHistory> history) {
        return attachments.extractDeclaredImages(output, userId, history);
    }

    /** 把已提取的图数据 key 从文本里换成占位符（避免同一份 base64 在上下文重复占位） */
    protected String stripImageKeys(String output) {
        return attachments.stripImageKeys(output);
    }

    /**
     * 发送视图 token 预算裁剪（只作用本次发送拷贝，不写回 context，不影响保存/恢复）：
     * 超预算时从最旧的非 system 消息开始丢（工具链完整性交给 sanitizeToolPairs 兜底——
     * 被丢的 assistant(tool_calls) 其后续 tool 响应会成为孤儿被一并清理）；
     * 最后一条 user（本轮提问）永不整条删除——删掉后模型只能看到 system，
     * 旧实现还会被下方 size&lt;=1 跳过截断，等于静默丢问题；
     * 单条消息自身超预算（如大文件读取/整段粘贴）则按 0.8 比例循环截断内容。
     * token 为无 tokenizer 粗估（CJK≈1.25/字、ASCII≈0.35/字符 + 结构开销），预算已留 10% 裕量。
     */
    private void trimToContextBudget(List<TLConversationHistory> list) {
        trimToContextBudget(list, -1);
    }

    /**
     * @param protectedIdx 本轮提问在 list 里的下标（-1=未知，退回"最后一条 user"旧语义）。
     *                     该条永不整条删除；它是首条非 system 时跳过它删下一条。
     */
    private void trimToContextBudget(List<TLConversationHistory> list, int protectedIdx) {
        if (contextTokenLimit <= 0) return;
        long budget = (long) (contextTokenLimit * 0.9) - defaultMaxTokens;
        if (budget < 2000) budget = 2000;
        int protectedUser = protectedIdx;
        if (protectedUser < 0 || protectedUser >= list.size()
                || list.get(protectedUser).getRole() != TLConversationHistory.Role.user) {
            protectedUser = lastUserIndex(list);
        }
        while (estimateTokens(list) > budget) {
            int idx = firstNonSystemIndex(list);
            // 首条非 system 恰是本轮提问：它前面已无更旧消息——不要再删更"新"的工具结果，
            // 交给下方 0.8 比例截断（删掉工具结果会丢任务上下文，截断只丢字数）。
            if (idx < 0 || idx == protectedUser || countNonSystem(list) <= 1) break;
            list.remove(idx);
            if (protectedUser > idx) protectedUser--;
        }
        sanitizeToolPairs(list);
        // 单条消息自身超预算：循环按 0.8 比例截断最长的非 system 消息（下限 200 字符防死循环）
        int guard = 0;
        while (estimateTokens(list) > budget && guard++ < 8) {
            int maxI = -1;
            long maxLen = -1;
            for (int i = 0; i < list.size(); i++) {
                TLConversationHistory h = list.get(i);
                if (h.getRole() == TLConversationHistory.Role.system) continue;
                long l = h.getContent() == null ? 0 : h.getContent().length();
                // H-19：tool_calls 的 arguments 也计入长度（旧实现只看 content：大参数工具消息
                // 占满预算却裁不掉 → 预算裁剪静默失效）
                if (h.getToolCalls() != null) {
                    for (TLToolCall tc : h.getToolCalls()) {
                        if (tc.getArguments() != null)
                            l += String.valueOf(tc.getArguments()).length();
                    }
                }
                if (l > maxLen) { maxLen = l; maxI = i; }
            }
            if (maxI < 0 || maxLen <= 0) break;
            TLConversationHistory h = list.get(maxI);
            boolean trimmed = false;
            // H-19：先截 tool_calls arguments（超长参数替换为截断标记，避免占满预算且裁不动）
            if (h.getToolCalls() != null) {
                for (TLToolCall tc : h.getToolCalls()) {
                    Map<String, Object> a = tc.getArguments();
                    if (a == null || a.isEmpty()) continue;
                    String s = String.valueOf(a);
                    if (s.length() > 400) {
                        Map<String, Object> small = new LinkedHashMap<>();
                        small.put("_truncated", s.substring(0, 200) + "…(参数过长，发送时已截断)");
                        tc.setArguments(small);
                        trimmed = true;
                    }
                }
            }
            String content = h.getContent();
            if (content != null && content.length() > 400) {
                int keep = Math.max(200, (int) (content.length() * 0.8));
                h.setContent(content.substring(0, keep) + "\n…(内容过长，发送时已截断)");
                trimmed = true;
            }
            if (!trimmed) break;   // 没有可截的（如纯短文本+空参数）→ 退出防死循环
        }
    }

    /** 第一条非 system 消息的下标；全是 system 返回 -1（system 不整条删，也不参与截断） */
    private static int firstNonSystemIndex(List<TLConversationHistory> list) {
        for (int i = 0; i < list.size(); i++)
            if (list.get(i).getRole() != TLConversationHistory.Role.system) return i;
        return -1;
    }

    /** 最后一条 user 消息的下标；没有 user 返回 -1（llmInput/回放等消息序列） */
    private static int lastUserIndex(List<TLConversationHistory> list) {
        for (int i = list.size() - 1; i >= 0; i--)
            if (list.get(i).getRole() == TLConversationHistory.Role.user) return i;
        return -1;
    }

    private static int countNonSystem(List<TLConversationHistory> list) {
        int n = 0;
        for (TLConversationHistory h : list)
            if (h.getRole() != TLConversationHistory.Role.system) n++;
        return n;
    }

    /** 无 tokenizer 的粗估：CJK≈1.25 token/字、ASCII≈0.35 token/字符，外加每条消息/工具调用结构开销 */
    private long estimateTokens(List<TLConversationHistory> list) {
        long toks = 0;
        for (TLConversationHistory h : list) {
            toks += 6;
            String c = h.getContent();
            if (c != null) {
                long cjk = 0;
                for (int i = 0; i < c.length(); i++) {
                    if (c.charAt(i) > 127) cjk++;
                }
                toks += (long) ((c.length() - cjk) * 0.35 + cjk * 1.25) + 2;
            }
            if (h.hasImages()) {
                // 手册：每张图折算封顶 1024 token，按上限保守计
                toks += (long) h.getImages().size() * 1024L;
            }
            if (h.getName() != null) toks += h.getName().length() / 4 + 2;
            if (h.getToolCalls() != null) {
                for (TLToolCall tc : h.getToolCalls()) {
                    toks += 10;
                    if (tc.getFunctionName() != null) toks += tc.getFunctionName().length() / 4;
                    if (tc.getArguments() != null) {
                        toks += tc.getArguments().toString().length() / 4;
                    }
                }
            }
            if (h.getToolCallId() != null) toks += 8;
        }
        return toks;
    }

    /**
     * 发送前净化残缺的 tool 对（stop 中断等可能产生）：
     * ① 孤立 tool 消息（其 assistant(tool_calls) 不在列表内）→ 删除
     * ② assistant(tool_calls) 未被后续 tool 消息完整响应（工具执行被打断）→ 删除该 assistant 及其 tool 响应
     * 否则 LLM 报 400 "assistant message with tool_calls must be followed by tool messages"。
     */
    private static void sanitizeToolPairs(List<TLConversationHistory> list) {
        for (int i = 0; i < list.size(); i++) {
            TLConversationHistory h = list.get(i);
            if (h.getRole() == TLConversationHistory.Role.tool) {
                // 孤立 tool：向前找不到覆盖其 toolCallId 的 assistant(tool_calls)
                boolean covered = false;
                for (int j = i - 1; j >= 0; j--) {
                    TLConversationHistory a = list.get(j);
                    if (a.getRole() == TLConversationHistory.Role.user) break;
                    if (a.isAssistantWithToolCalls()) {
                        for (TLToolCall tc : a.getToolCalls()) {
                            if (tc.getId() != null && tc.getId().equals(h.getToolCallId())) {
                                covered = true;
                                break;
                            }
                        }
                        break;
                    }
                }
                if (!covered) {
                    list.remove(i);
                    i--;
                }
            } else if (h.isAssistantWithToolCalls()) {
                // 未被完整响应：检查其后 tool 消息是否覆盖全部 tool_call_id
                java.util.Set<String> need = new java.util.HashSet<>();
                for (TLToolCall tc : h.getToolCalls()) {
                    if (tc.getId() != null) need.add(tc.getId());
                }
                for (int j = i + 1; j < list.size(); j++) {
                    TLConversationHistory t = list.get(j);
                    if (t.getRole() == TLConversationHistory.Role.tool && t.getToolCallId() != null) {
                        need.remove(t.getToolCallId());
                    } else if (t.getRole() == TLConversationHistory.Role.user
                            || t.getRole() == TLConversationHistory.Role.assistant) {
                        break;
                    }
                }
                if (!need.isEmpty()) {
                    // 删除该 assistant 及其 tool 响应
                    java.util.Set<String> ids = new java.util.HashSet<>();
                    for (TLToolCall tc : h.getToolCalls()) {
                        if (tc.getId() != null) ids.add(tc.getId());
                    }
                    int k = i + 1;
                    while (k < list.size() && list.get(k).getRole() == TLConversationHistory.Role.tool
                            && ids.contains(list.get(k).getToolCallId())) {
                        list.remove(k);
                    }
                    list.remove(i);
                    i--;
                }
            }
        }
    }

    /** 获取会话当前最大 seq（记忆摘要 coverSeq 用；失败返回 0） */
    protected long getMaxSeq(String sessionId) {
        try {
            TLMsg resp = putMsg(contextModuleName, createMsg()
                    .setAction(CONTEXT_GETMAXSEQ).setParam(AI_P_SESSIONID, sessionId));
            if (resp == null || !resp.containsParam("maxSeq")) return 0L;
            Object v = resp.getParam("maxSeq");
            return v instanceof Number ? ((Number) v).longValue() : 0L;
        } catch (Exception e) {
            return 0L;
        }
    }

    // ======================== 截断如实告知 ========================

    /** 终答被 max_tokens 截断（finish_reason=length）时的告知后缀。此前截断是静默的：用户只能看到半句话 */
    private static final String TRUNCATED_NOTICE =
            "\n\n（⚠ 本条回复因长度上限被截断，未写完——可回复「继续」让我接着写；"
                    + "长任务可调大该 agent 的 maxTokens 或关闭其推理）";

    /** finish_reason=length 时给终答/入史文本补截断提示；其余原样返回（幂等：已含提示不重复追加） */
    /** 流式响应 EOF 未收到 [DONE]/message_stop（provider 标记 finish_reason=incomplete）时的告知后缀 */
    private static final String INCOMPLETE_NOTICE =
            "\n\n（⚠ 流式响应未收到正常结束标记，内容可能不完整——可回复「继续」让我接着写）";

    /** 截断/中断如实告知（包级可见 static：自测直接验证，不启动 Agent）。 */
    static String withTruncationNoticeText(String text, String finishReason) {
        String t = text == null ? "" : text;
        if ("length".equals(finishReason))
            return t.contains(TRUNCATED_NOTICE) ? t : t + TRUNCATED_NOTICE;
        if ("incomplete".equals(finishReason))
            return t.contains(INCOMPLETE_NOTICE) ? t : t + INCOMPLETE_NOTICE;
        return t;
    }

    private String withTruncationNotice(String text, String finishReason) {
        return withTruncationNoticeText(text, finishReason);
    }

    /**
     * 空响应入史占位符。finish_reason=length 与普通空响应要分开：
     * 前者是"推理吃光预算、正文一个字没写出来"（配了推理的 agent 常见），如实说明比"（无输出）"可操作
     */
    private String emptyHistoryPlaceholder(String finishReason) {
        return "length".equals(finishReason)
                ? "（⚠ 推理占满长度上限，正文未写出——可回复「继续」重试，或调大该 agent 的 maxTokens / 关闭其推理）"
                : "（无输出）";
    }

    /**
     * 输出护栏：若 params 中配置了 outputGuard 模块名，校验并净化 LLM 回复。
     */
    private String guardOutput(String response) {
        if (response == null || response.isEmpty()) return response;
        String guardModuleName = params != null ? params.get("outputGuard") : null;
        if (guardModuleName == null || guardModuleName.isEmpty()) return response;
        Object found = getModule(guardModuleName);
        TLBaseModule guard = found instanceof TLBaseModule ? (TLBaseModule) found : null;
        if (guard == null) return response;
        try {
            TLMsg guardMsg = createMsg().setAction("validateOutput")
                    .setParam(AI_P_RESPONSE, response);
            // llmJudge 的 apiKey 在 agent 的 <providers> 段，按名字 getMyModule 只能拿到
            // 工厂层声明（无 apiKey）。把本 agent 已解析的 provider 实例带过去，避免静默失效。
            if (llmProvider != null)
                guardMsg.setSystemParam("llmProviderInstance", llmProvider);
            TLMsg result = putMsg(guard, guardMsg);
            if (result != null && result.containsParam(AI_P_RESPONSE)) {
                return result.getStringParam(AI_P_RESPONSE, response);
            }
        } catch (Exception e) {
            putLog("Output guard error: " + e.toString(), LogLevel.WARN);
        }
        return response;
    }

    /**
     * 迭代上限截断提示落 history（assistant 消息）。
     * 安全性：末条若是带 tool_calls 的 assistant（没有对应 tool 结果），直接追加 assistant
     * 会破坏 tool 配对（下轮 400），此时放弃追加，保历史可发送。
     * @return 追加后的终答在 history 中的下标；未追加（空文本/悬空 tool_calls）返回 -1
     */
    private int appendTruncatedFinalToHistory(List<TLConversationHistory> history, String text) {
        if (text == null || text.isEmpty()) return -1;
        if (!history.isEmpty()) {
            TLConversationHistory last = history.get(history.size() - 1);
            if (last.getRole() == TLConversationHistory.Role.assistant
                    && last.getToolCalls() != null && !last.getToolCalls().isEmpty()) {
                putLog("Skip truncation notice in history: dangling assistant tool_calls", LogLevel.WARN);
                return -1;
            }
        }
        history.add(new TLConversationHistory(TLConversationHistory.Role.assistant, text));
        return history.size() - 1;
    }

    /**
     * 模板变量替换：只作用于 system 消息与 index &gt;= fromIdx 的本轮增量（历史轮次不重写；
     * 历史改写会被 saveContextHistory 回存，还把 agent 参数值带进上下文）。
     * 抽成包级静态方法供自测直接验证（TLAiAgentVarSelfTest）。
     */
    static void applyTemplateVars(List<TLConversationHistory> history, int fromIdx,
                                  java.util.function.Function<String, String> resolver) {
        if (history == null || resolver == null) return;
        for (int i = 0; i < history.size(); i++) {
            TLConversationHistory h = history.get(i);
            if (h == null || h.getContent() == null || h.getContent().isEmpty()) continue;
            if (h.getRole() != TLConversationHistory.Role.system && i < fromIdx) continue;
            java.util.regex.Matcher m = VAR_PATTERN.matcher(h.getContent());
            StringBuffer sb = new StringBuffer();
            while (m.find()) {
                String value = resolver.apply(m.group(1));
                if (value == null) value = "";
                m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(value));
            }
            m.appendTail(sb);
            h.setContent(sb.toString());
        }
    }

    /** 解析模板变量 {{key}}：msg 参数 → agent params → 内置值 → 原样保留 */
    private String resolveVar(String key, TLMsg msg, String sessionId, String nowStr) {
        // 1. 从消息参数查找
        if (msg != null && msg.containsParam(key)) {
            Object v = msg.getParam(key);
            return v != null ? v.toString() : "";
        }
        // 2. 从 agent 自身 params 查找
        if (params != null && params.containsKey(key))
            return params.get(key);
        // 3. 内置变量
        switch (key) {
            case "date": case "time": return nowStr;
            case "sessionId": return sessionId;
            case "agentName": return name;
            case "agentDescription": return agentDescription != null ? agentDescription : "";
            case "userId": return TLUserWorkspace.userId(msg);
            case "userWorkspace":
                return TLUserWorkspace.userRoot(msg).toString().replace('\\', '/');
        }
        // 4. 未匹配 → 原样保留，不破坏模板
        return "{{" + key + "}}";
    }

    /**
     * 添加包名前缀（与TLDatabase.addPackage相同的模式）
     */
    protected String addPackage(String name, String packageName) {
        if (packageName == null || packageName.isEmpty())
            return name;
        if (name == null || name.isEmpty())
            return name;
        String firstCha = name.substring(0, 1);
        if (firstCha.equals(".")) {
            return packageName + name;
        }
        return name;
    }

    // ======================== 推理模式自动判断 ========================

    /**
     * auto 模式：根据模型名自动判断走原生 reasoning 还是 prompt 引导。
     * @return "native" 或 "prompt"
     */
    protected String resolveAutoMode(String model) {
        if (model == null) return "prompt";
        String m = model.toLowerCase();
        // DeepSeek-R1 / Reasoner / V3.1+ / V4+ (支持原生 reasoning_content)
        if (m.contains("r1") || m.contains("reasoner")) return "native";
        if ((m.contains("v3") || m.contains("v4") || m.contains("v5")) && m.contains("deepseek"))
            return "native";
        // Claude Extended Thinking 模型：按家族名匹配（曾写死 fable-5/opus-4，新版本号会漏判）
        if (m.contains("fable") || m.contains("opus")) return "native";
        // OpenAI o-series
        if (m.contains("o1") || m.contains("o3") || m.contains("o4")) return "native";
        // 其余模型走 prompt 引导
        return "prompt";
    }

    /** 把本次 turn 用量累加进 session 累计，返回累计后的 {prompt, completion, total} */
    private long[] accumulateTokenUsage(String sessionId, long[] turn) {
        return sessionTokenUsage.compute(sessionId, (k, v) -> {
            long[] a = (v == null) ? new long[3] : v;
            a[0] += turn[0]; a[1] += turn[1]; a[2] += turn[2];
            return a;
        }).clone();
    }

    /** 查询指定 session 的累计 token 用量 */
    protected TLMsg getTokenUsage(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        // getOrDefault 返回 map 内部数组；clone 后再读，避免与 accumulate 就地累加并发时读到混合快照
        long[] a = sessionTokenUsage.getOrDefault(sessionId, new long[3]).clone();
        return createMsg().setParam(RESULT, true).setParam(AI_P_SESSIONID, sessionId)
                .setParam(AI_P_PROMPTTOKENS_TOTAL, (int) a[0])
                .setParam(AI_P_COMPLETIONTOKENS_TOTAL, (int) a[1])
                .setParam(AI_P_TOTALTOKENS_TOTAL, (int) a[2]);
    }

    /**
     * 查询指定 session 的 prompt caching 统计。
     * 返回累计 cache creation tokens、cache hit tokens、cache miss tokens 和命中率。
     */
    protected TLMsg getPromptCacheStats(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        if (llmProvider == null) {
            return createMsg().setParam(RESULT, false).setParam("error", "No LLM Provider configured");
        }
        long[] stats = providerSessionCacheStats(sessionId);
        long totalHitMiss = stats[1] + stats[2];
        double hitRate = totalHitMiss > 0 ? (100.0 * stats[1] / totalHitMiss) : 0.0;
        return createMsg().setParam(RESULT, true)
                .setParam(AI_P_SESSIONID, sessionId)
                .setParam(AI_P_CACHECREATIONTOKENS_TOTAL, (int) stats[0])
                .setParam(AI_P_CACHEHITTOKENS_TOTAL, (int) stats[1])
                .setParam(AI_P_CACHEMISSTOKENS_TOTAL, (int) stats[2])
                .setParam("cacheHitRate", String.format("%.1f%%", hitRate));
    }

    // persistSession / persistSessionWithApproval / loadSessionCheckpoint / deleteSessionFile
    // / autoResumeCheckpoints / sanitizeFileName / getSessionStorePath 已移到 TLSessionManager

    // ======================== Provider 消息辅助（不直接依赖具体 Provider 类） ========================

    /** 询问当前 Provider 默认模型；无响应/未实现回退 agent 配置默认模型。 */
    private String providerDefaultModel() {
        if (llmProvider == null) return defaultModel;
        try {
            TLMsg r = putMsg(llmProvider, createMsg().setAction(LLM_GETDEFAULTMODEL));
            if (r != null && r.parseBoolean(RESULT, false)) {
                String m = r.getStringParam(AI_P_MODEL, null);
                if (m != null && !m.trim().isEmpty()) return m.trim();
            }
        } catch (Exception ignored) { }
        return defaultModel;
    }

    String providerDefaultModelInternal() { return providerDefaultModel(); }

    private long[] providerSessionCacheStats(String sessionId) {
        long[] zero = new long[]{0L, 0L, 0L};
        if (llmProvider == null) return zero;
        try {
            TLMsg r = putMsg(llmProvider, createMsg().setAction(LLM_GETSESSIONCACHESTATS)
                    .setParam(AI_P_SESSIONID, sessionId));
            if (r == null) return zero;
            return new long[]{
                    r.getLongParam(AI_P_CACHECREATIONTOKENS, 0L),
                    r.getLongParam(AI_P_CACHEHITTOKENS, 0L),
                    r.getLongParam(AI_P_CACHEMISSTOKENS, 0L)};
        } catch (Exception e) {
            return zero;
        }
    }

    private void providerClearSessionCacheStats(String sessionId) {
        if (llmProvider == null) return;
        try {
            putMsg(llmProvider, createMsg().setAction(LLM_CLEARSESSIONCACHESTATS)
                    .setParam(AI_P_SESSIONID, sessionId));
        } catch (Exception ignored) { }
    }

    // ======================== 包内访问器（通用受限子轮次 runner 使用，无个性化语义） ========================

    TLBaseModule getLlmProviderInternal() { return llmProvider; }
    TLBaseModule getToolExecutorInternal() { return toolExecutor; }
    AttachmentPipeline attachmentPipelineInternal() { return attachments; }
    ToolResultAppender toolResultAppenderInternal() { return toolResultAppender; }
    boolean isSessionCancelledInternal(String sid) {
        java.util.concurrent.atomic.AtomicBoolean cf = cancelFlags.get(sid);
        return (cf != null && cf.get()) || Thread.currentThread().isInterrupted();
    }

    // ======================== 内部配置解析类 ========================

    /**
     * 解析AI Agent自定义XML配置段：providers, skills, memoryStores。
     * 遵循TLDatabase.myConfig模式。
     */
    protected class myConfig extends TLModuleConfig {
        protected HashMap<String, HashMap<String, String>> providers;
        protected HashMap<String, HashMap<String, String>> skills;
        protected HashMap<String, HashMap<String, String>> memoryStores;
        protected HashMap<String, HashMap<String, String>> agents;
        protected ArrayList<TLMsg> msgTools;

        public myConfig() {}

        public myConfig(String configFile, String configDir) {
            super(configFile, configDir);
        }

        public HashMap<String, HashMap<String, String>> getProviders() { return providers; }
        public HashMap<String, HashMap<String, String>> getSkills() { return skills; }
        public HashMap<String, HashMap<String, String>> getMemoryStores() { return memoryStores; }
        public HashMap<String, HashMap<String, String>> getAgents() { return agents; }
        public ArrayList<TLMsg> getMsgTools() { return msgTools; }

        @Override
        protected void myConfig(XmlPullParser xpp) {
            super.myConfig(xpp);
            try {
                if (xpp.getName().equals("providers")) {
                    providers = getHashMap(xpp, "providers", "provider");
                }
                if (xpp.getName().equals("skills")) {
                    skills = getHashMap(xpp, "skills", "skill");
                }
                if (xpp.getName().equals("memoryStores")) {
                    memoryStores = getHashMap(xpp, "memoryStores", "memoryStore");
                }
                if (xpp.getName().equals("agents")) {
                    agents = getHashMap(xpp, "agents", "agent");
                }
                if (xpp.getName().equals("msgTools")) {
                    msgTools = getMsgList(xpp, "msgTools");
                }
            } catch (Throwable t) {
                putLog("TLAiAgent config parse error: " + t.toString(), LogLevel.WARN);
            }
        }
    }

}
