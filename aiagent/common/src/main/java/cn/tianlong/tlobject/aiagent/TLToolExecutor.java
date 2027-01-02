package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.aiagent.approval.TLApprovalRequest;
import cn.tianlong.tlobject.aiagent.policy.TLDatabaseIdempotencyStore;
import cn.tianlong.tlobject.aiagent.policy.TLMemoryIdempotencyStore;
import cn.tianlong.tlobject.aiagent.policy.TLSsrfPolicy;
import cn.tianlong.tlobject.aiagent.policy.TLToolIdempotencyStore;
import cn.tianlong.tlobject.aiagent.policy.ToolPolicySpec;
import cn.tianlong.tlobject.base.*;
import cn.tianlong.tlobject.db.TLDatabase;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.utils.TLMsgUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 工具执行模块——接收解析好的任务清单，并行执行并返回结果。
 *
 * 职责边界：
 * - Agent 负责：查 functions 表 → 解析 ToolCall → 构建 ToolTask（{module, action, args}）
 * - ToolExecutor 负责：并行 fire → 审批门禁 → latch 等待 → 返回 ToolResult[]
 * - ToolExecutor 不持有 functions 表，不关心 tool 是 skill 还是 agent
 *
 * 线程安全：
 * - 工厂共享单例，所有 Agent 共用（工具执行无状态，任务随消息传入）
 * - executionId 隔离同一实例内的并发/嵌套调用（master → sub-agent → 同一 ToolExecutor），互不覆盖
 * - TODOOLECANCEL 按 sessionId 批量匹配，遍历 states 取消所有匹配的执行
 * - 审批为全局公共门禁：审批模块名来自执行器自身配置，规则按工具名匹配（危险工具只在
 *   子 agent，天然审批下沉）；会话/用户隔离由审批请求消息携带的 sessionId/userId 保证
 *
 * 创建日期：2026/8/8
 * 作者:tianlong
 */
public class TLToolExecutor extends TLBaseModule implements TLAiAgentParamString {

    /** 单次工具执行超时（毫秒），0 = 一直等待。可通过 XML params 的 executionTimeoutMs 配置 */
    private long executionTimeoutMs = 0;
    /**
     * 残留状态清理阈值（毫秒），0 = 禁用。只清理"等待线程已消失"的泄漏状态：超过此时间
     * 且调用 executeTools 的线程已结束（调用方线程被异常终止、finally 未执行等），才在
     * 下次 executeTools 入口扫描时强制终止（abort + latch 排空 + 取消执行任务）。
     * 调用线程仍存活 = 正在合法等待，绝不清理——委派子 agent 的长任务可以远超 10 分钟
     * （2026-10-22：codingAgent 委派 601s 被按年龄误杀，主 agent 误判为"用户中断"）。
     * 单次工具执行时长上限由 executionTimeoutMs 控制（0 = 不限）。可通过 XML params
     * 的 staleStateTimeoutMs 覆盖（0 = 禁用）。
     */
    private long staleStateTimeoutMs = 600000;

    /** 路径守卫：workspace 外读写需审批、跨用户直接拒绝（2026-11-07） */
    private boolean pathGuard = false;
    /** "pathGuard 已启用但未配置审批模块"的 WARN 只打一次（未配置审批模块 = NEED_APPROVAL 放行，跨用户仍硬拒绝） */
    private boolean pathGuardWarned = false;

    // ======================== 工具策略守卫（2026-12-28 守卫集中化） ========================
    /** toolPolicyMode：0=off（默认，行为与旧版完全一致） 1=warn（未声明告警） 2=enforce（敏感参数默认审批/路径+网络兜底） */
    private static final int TOOL_POLICY_OFF = 0;
    private static final int TOOL_POLICY_WARN = 1;
    private static final int TOOL_POLICY_ENFORCE = 2;
    private int toolPolicyMode = TOOL_POLICY_OFF;
    /** 同一 (工具|敏感参数) 的 policy_missing 告警只打一次 */
    private final java.util.Set<String> policyWarnedFns = ConcurrentHashMap.newKeySet();
    /** enforce 模式下"未声明策略的工具"含这些参数键即视为敏感（默认审批）。
     *  比较前统一归一化（小写 + 去下划线/连字符）：camelCase 变体（outputPath/scriptPath）同样命中。 */
    private static final java.util.Set<String> POLICY_SENSITIVE_ARGS = Set.of(
            "path", "file", "filepath", "filename", "scriptpath", "output",
            "outputpath", "dir", "directory", "folder", "url", "uri", "endpoint",
            "host", "command", "cmd", "script", "targetpath", "savepath");

    // ======================== 副作用幂等（2026-12-28；2027-01-01 可落库） ========================
    /** 是否启用工具副作用幂等（默认关）。开启后仅对注入了 idempotencyScope 的调用生效
     *  （workflow 节点 / Agent 组重跑重放）；普通聊天轮不注入 scope → 不启用。 */
    private boolean idempotencyEnabled = false;
    private long idempotencyTtlMs = 24L * 3600 * 1000;
    /** 幂等存储类型：memory（默认，进程内 LRU）| db（数据库表 ai_tool_idempotency，跨重启/多实例共享） */
    private String idempotencyStoreType = "memory";
    /** db 模式下使用的数据库表配置名（database_config.xml 的 <table name=...>） */
    private String idempotencyTableName = TLDatabaseIdempotencyStore.TABLE_DEFAULT;
    private int idempotencyMaxEntries = 2000;
    /** M-A6：idempotencyStore=db 时 DB 故障是否 fail-closed（默认 false=fail-open 放行） */
    private boolean idempotencyDbFailClosed = false;
    /** M-C4：enforce 网络守卫 DNS 解析后是否允许私网/环回（默认 false=严格，仅公网；显式配置可放宽） */
    private boolean toolPolicyAllowPrivateNetwork = false;
    /** 生效的幂等存储（懒初始化：db 模式首次使用时解析数据库表；不可用回落内存） */
    private volatile TLToolIdempotencyStore idempotencyStore;

    // ======================== 健康度/熔断 ========================
    /** 是否启用跨轮工具健康度（默认关闭，行为与现状完全一致） */
    private boolean healthEnabled = false;
    /** 连续传输级失败达到该次数后 OPEN */
    private int healthFailureThreshold = 3;
    /** OPEN 后的冷却时间（毫秒），到期后放行一个半开探针 */
    private long healthCooldownMs = 60000;
    /** 可选提示：healthFallback.<moduleOrFunction>=<备用工具名>（只提示，不自动改派） */
    private final Map<String, String> healthFallbacks = new HashMap<>();
    /** 工具 key（moduleName，空则 functionName）→ 健康状态 */
    private final Map<String, ToolHealth> healthStates = new ConcurrentHashMap<>();

    /**
     * 框架注入到 execMsg 的保留参数键。LLM arguments 里的同名键必须在注入前剥离：
     * 执行器最后会逐项 setParam(args)，后写覆盖前写——审批看顶层 args、技能/MCP 读被覆盖值，
     * 会让"顶层 operation=read + 内层 skillInput.operation=write"这类参数绕过操作级审批。
     */
    private static final List<String> RESERVED_TOOL_ARG_KEYS = List.of(
            AI_P_SKILLINPUT, AI_P_TOOLNAME, AI_P_TOOLARGUMENTS, AI_P_TOOLID, AI_P_AGENTINPUT);
    /** 递归动态编排上下文系统参数：消息→工具执行消息透传（depth 守卫 / 嵌套计划父链接）。 */
    private static final String[] DYNAMIC_CTX_SYS_KEYS = {
            AI_P_DYNAMIC_DEPTH, AI_P_PARENT_PLAN_ID, AI_P_PARENT_TASK_ID};
    /** 过程汇报路由（TLAgentReport）：调用方端点/路径/深度透传到工具执行消息（技能/子 agent 回传汇报用）。 */
    private static final String[] REPORT_CTX_SYS_KEYS = {
            TLAgentReport.P_REPORT_TO, TLAgentReport.P_REPORT_PATH, TLAgentReport.P_REPORT_DEPTH};

    // ======================== 数据结构 ========================

    /** Agent 解析好的单条执行任务 */
    public static class ToolTask {
        public String toolCallId;           // LLM 的 tool_call id
        public String moduleName;           // 目标模块名
        /** LLM 函数名（如 file_operation）。审批规则按此匹配，与模块名（fileOperationSkill）不同 */
        public String functionName;
        /** 工具类型（agent / skill / msgTool / mcp；由 TLToolManager 解析时填）。
         *  agent 类型工具返回必须是标准信封，执行器只校验/透传（不转换不兜底）。 */
        public String type;
        /** 会话隔离：isolated = 使用内部派生会话（biz:<sid>，rootSessionId 仍为原会话） */
        public String sessionScope;
        public TLBaseModule module;         // 目标模块引用（Agent 已解析，null = 内建/错误）
        public String action;               // SKILL_EXECUTE / MCP_CALLTOOL / 自定义
        public Map<String, Object> args;    // LLM 传入的参数
        public String nativeName;           // MCP 原生工具名（非 MCP 时为 null，与 LLM 函数名可能不同）
        /** 单次执行超时（毫秒），0 = 不限时。通过 ThreadTask 的 taskTimeout 系统参数传递给执行线程 */
        public long timeoutMs = 0;
        /** 预设输出（非 null 时 ToolExecutor 直接返回，不执行。用于 error/clarification 等已处理的 tool） */
        public String precomputedOutput;
        /** 工具调用参数 JSON 非法/畸形（解析失败/被截断/混入异常标记）：用于 ChatTurn 累计早停（防白耗步数） */
        public boolean invalidArgs;
        /** request_clarification 内建工具：按 clarified 控制态收口（TurnOutcome.Clarified → input-required 信封，
         *  把问题交回调用方/用户；不是失败，也不走 submit_result 门禁） */
        public boolean clarify;
        /** 澄清问题原文（clarify=true 时填——控制态 stateExtra/信封 question 用它） */
        public String clarifyQuestion;
        /** 通用执行提示：工具管理器要求本任务执行前强制审批（ruleId 隔离授权，description 展示） */
        public boolean requiresApproval;
        public String approvalRuleId;
        public String approvalDescription;
        /** 通用执行提示：工具管理器已完成本任务授权（按模块名的通用授权钩子跳过本任务） */
        public boolean authExempt;
        /** 工具策略声明（由工具管理器按技能/工具类型汇总；null=未分类）。仅供安全守卫，不进 LLM schema */
        public ToolPolicySpec policy;
        /** 副作用幂等键（执行前由执行器按 scope+function+args 计算；null=不参与幂等） */
        public volatile String idempotencyKey;
        /** 幂等执行代次 token（begin NEW 返回；complete/fail 必须带回，防旧执行覆盖新执行） */
        public volatile String idempotencyToken;
        /** 人读显示名（供进度/结果卡片展示）；未设置时按 module.displayName → functionName 回退 */
        public String displayName;
        /** 人读显示名解析：显式 displayName > 模块配置 displayName > 函数名 */
        public String resolveDisplayName() {
            if (displayName != null) {
                String s = displayName.trim();
                if (!s.isEmpty()) return s;
            }
            if (module != null) {
                try {
                    String dn = module.getDisplayName();
                    if (dn != null && !dn.trim().isEmpty()
                            && !dn.trim().equals(module.getName()))
                        return dn.trim();
                } catch (Throwable ignored) {}
            }
            if (functionName != null && !functionName.trim().isEmpty())
                return functionName.trim();
            if (moduleName != null && !moduleName.trim().isEmpty())
                return moduleName.trim();
            return "";
        }

        public ToolTask() {}
        /** userId 不经 ToolTask 携带——一批任务同一用户，执行/授权都从 TODOOLEXECUTE 消息读取 */
        public ToolTask(String toolCallId, TLBaseModule module, String action,
                        Map<String, Object> args) {
            this.toolCallId = toolCallId;
            this.module = module;
            this.moduleName = module != null ? module.getName() : "";
            this.action = action;
            this.args = args;
        }
    }

    /** 单条工具执行结果 */
    public static class ToolResult {
        public String toolCallId;
        public String output;               // AI_P_SKILLOUTPUT / AI_P_RESPONSE
        public String state;                // null=正常, "pending", "rejected", "clarified"
        public String stateExtra;           // rejectReason / clarificationQuestion
        public String approvalId;           // 审批请求 ID（pending 状态）
        /** 执行终态（done/skipped/error/aborted/timeout/rejected/pending/unknown），供编排与 trace；
         *  state 只表达控制态（pending/rejected/final 等），二者不是一回事 */
        public String finalStatus;
        /** 结构化错误码：RESULT=false 时由边界/执行器填充（tool_error/agent_error/...），成功为 null */
        public String errorCode;
        /** 图级 HITL：工作流暂停在节点 X 等待人工批准（非失败；Agent 本轮据此立即收口） */
        public String pausedNode;
        public String pauseReason;
        /** 子 agent 工具透传的结构化文件报告（TLAiAgent.executeAsTool 返回的 files/deletedFiles） */
        public List<String> files;
        public List<String> deletedFiles;
        /** agent 类型工具的标准结果信封（校验通过的原样信封；非 agent 工具为 null） */
        public Map<String, Object> envelope;
        /** 异步工具句柄（技能/工具结果里带 asyncHandle 时透传；非空=后台仍在执行，ChatTurn 据此等待事件） */
        public String asyncHandle;
        /** 异步取消动作名（可选；为空时默认 cancelAsync），发到同一工具模块并带参数 asyncHandle */
        public String asyncCancelAction;

        public ToolResult() {}
        public ToolResult(String toolCallId, String output) {
            this.toolCallId = toolCallId;
            this.output = output;
        }
        public ToolResult(String toolCallId, String output, String state, String stateExtra) {
            this.toolCallId = toolCallId;
            this.output = output;
            this.state = state;
            this.stateExtra = stateExtra;
        }
    }

    // ======================== 运行时状态 ========================

    /** 单次执行的上下文（key = executionId） */
    private static class ExecutionState {
        final String executionId;
        final String sessionId;
        final CountDownLatch latch;
        final Map<Integer, ToolResult> results = new ConcurrentHashMap<>();
        /** 每个任务的**进度终态**（done/skipped/error/...），供 traceStage 使用。
         *  正常结果的 ToolResult.state 为 null（历史上按 "ok" 记），会把"参数校验不过、
         *  根本没执行"的 skipped 任务也显示成 ok，排查时误导。 */
        final Map<Integer, String> finalStatuses = new ConcurrentHashMap<>();
        volatile boolean aborted;
        /** 中断原因（staleStateCleanup / executionTimeout / callerInterrupted / sessionCancel），
         *  随结果带回 Agent——不能只靠布尔 aborted 让上层一律记成"用户中断" */
        volatile String abortReason;
        // add 在 executeTools 的 fire 循环里（worker 线程），遍历在 cancelSession（用户按停止的线程）
        // 与 cleanupStaleStates（别的会话线程）—— 普通 ArrayList 会 CME 或静默丢元素
        final List<ThreadTask> activeTasks = new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile long createdAt;
        /** 正在等人工审批的任务数（>0 = 合法长跑，cleanupStaleStates 不得按超龄强杀）。原子计数：
         *  同批次多个任务并发进门禁时，++/-- 丢更新会让本已非零的计数瞬时归零 */
        final java.util.concurrent.atomic.AtomicInteger approvalWaiters = new java.util.concurrent.atomic.AtomicInteger();
        /** 创建本状态、正阻塞在 latch 上的调用线程。存活 = 合法等待（不是孤儿）。 */
        final Thread callerThread;

        // 进度事件上下文（executeTools 构造后填充；不参与并发控制）
        Object fromWho;
        /** 调用方 Agent 名：优先取 AI_P_AGENTNAME（Turn 显式传），缺省回退 fromWho.getName() */
        String agentName;
        String userId;
        String rootSessionId;
        String roundId;
        int total;

        ExecutionState(String executionId, String sessionId, CountDownLatch latch) {
            this.executionId = executionId;
            this.sessionId = sessionId;
            this.latch = latch;
            this.createdAt = System.currentTimeMillis();
            this.callerThread = Thread.currentThread();
        }
    }

    /** executionId → 执行上下文 */
    private final Map<String, ExecutionState> states = new ConcurrentHashMap<>();

    // ======================== 审批 ========================

    /** 审批模块引用（null = 未启用审批；按名懒解析，approvalGate 为工厂单例故可缓存） */
    private volatile IObject approvalModule;
    /** 审批模块名（共享执行器自身 XML 配置的全局默认，未配置 = 全 app 不启用审批） */
    private String approvalModuleName;

    // ======================== 输出校验 ========================

    /** 输出校验模块名（未配置 = 不校验；配置了才懒解析） */
    private String outputValidatorName;
    private volatile IObject outputValidator;

    // ======================== 构造函数 ========================

    public TLToolExecutor() { super(); }
    public TLToolExecutor(String name) { super(name); }
    public TLToolExecutor(String name, TLObjectFactory modulefactory) { super(name, modulefactory); }

    @Override
    protected void setModuleParams() {
        if (params != null) {
            if (params.get("approvalModule") != null)
                approvalModuleName = params.get("approvalModule");
            if (params.get("outputValidator") != null)
                outputValidatorName = params.get("outputValidator");
            if (params.get("executionTimeoutMs") != null)
                executionTimeoutMs = Long.parseLong(params.get("executionTimeoutMs"));
            if (params.get("staleStateTimeoutMs") != null)
                staleStateTimeoutMs = Long.parseLong(params.get("staleStateTimeoutMs"));
            if (params.get("pathGuard") != null)
                pathGuard = Boolean.parseBoolean(params.get("pathGuard"));
            if (params.get("toolPolicyMode") != null) {
                String mode = params.get("toolPolicyMode").trim().toLowerCase(Locale.ROOT);
                if ("warn".equals(mode)) toolPolicyMode = TOOL_POLICY_WARN;
                else if ("enforce".equals(mode)) toolPolicyMode = TOOL_POLICY_ENFORCE;
                else if ("off".equals(mode) || mode.isEmpty()) toolPolicyMode = TOOL_POLICY_OFF;
                else putLog("invalid toolPolicyMode: " + params.get("toolPolicyMode")
                        + "（可用 off|warn|enforce，保持 off）", LogLevel.WARN);
            }
            if (params.get("idempotencyEnabled") != null)
                idempotencyEnabled = Boolean.parseBoolean(params.get("idempotencyEnabled"));
            if (params.get("idempotencyTtlMs") != null) {
                try { idempotencyTtlMs = Math.max(1000L, Long.parseLong(params.get("idempotencyTtlMs"))); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("idempotencyMaxEntries") != null) {
                try {
                    int n = Integer.parseInt(params.get("idempotencyMaxEntries"));
                    if (n > 0) idempotencyMaxEntries = n;
                } catch (NumberFormatException ignored) {}
            }
            if (params.get("idempotencyStore") != null) {
                String mode = params.get("idempotencyStore").trim().toLowerCase(Locale.ROOT);
                if ("db".equals(mode)) idempotencyStoreType = "db";
                else if ("memory".equals(mode) || mode.isEmpty()) idempotencyStoreType = "memory";
                else putLog("invalid idempotencyStore: " + params.get("idempotencyStore")
                        + "（可用 memory|db，保持 memory）", LogLevel.WARN);
            }
            if (params.get("toolPolicyAllowPrivateNetwork") != null)
                toolPolicyAllowPrivateNetwork = Boolean.parseBoolean(
                        String.valueOf(params.get("toolPolicyAllowPrivateNetwork")));
            if (params.get("idempotencyDbFailClosed") != null)
                idempotencyDbFailClosed = Boolean.parseBoolean(
                        String.valueOf(params.get("idempotencyDbFailClosed")));
            if (params.get("idempotencyTable") != null) {
                String t = params.get("idempotencyTable").trim();
                if (!t.isEmpty()) idempotencyTableName = t;
            }
            if (params.get("healthEnabled") != null)
                healthEnabled = Boolean.parseBoolean(params.get("healthEnabled"));
            if (params.get("healthFailureThreshold") != null) {
                try {
                    healthFailureThreshold = Math.max(1,
                            Integer.parseInt(params.get("healthFailureThreshold")));
                } catch (NumberFormatException e) {
                    putLog("invalid healthFailureThreshold: " + params.get("healthFailureThreshold")
                            + ", keep " + healthFailureThreshold, LogLevel.WARN);
                }
            }
            if (params.get("healthCooldownMs") != null) {
                try {
                    healthCooldownMs = Math.max(1, Long.parseLong(params.get("healthCooldownMs")));
                } catch (NumberFormatException e) {
                    putLog("invalid healthCooldownMs: " + params.get("healthCooldownMs")
                            + ", keep " + healthCooldownMs, LogLevel.WARN);
                }
            }
            for (Map.Entry<String, String> e : params.entrySet()) {
                if (e.getKey() != null && e.getKey().startsWith("healthFallback.")) {
                    String key = e.getKey().substring("healthFallback.".length());
                    if (!key.isEmpty() && e.getValue() != null)
                        healthFallbacks.put(key, e.getValue());
                }
            }
        }
    }

    @Override
    protected TLBaseModule init() { return this; }

    /**
     * 生效的幂等存储（懒初始化）。
     *
     * <p>默认内存实现（进程内 LRU）；{@code idempotencyStore=db} 时解析数据库表
     * （默认 {@code aiToolIdempotency}，需已在 database_config.xml 声明 DDL）装配
     * {@link TLDatabaseIdempotencyStore}——幂等结果跨进程重启/多实例共享。
     * database 模块未启动、表未声明或初始化失败 → WARN 回落内存实现（不阻断工具执行）。</p>
     */
    private TLToolIdempotencyStore getIdempotencyStore() {
        TLToolIdempotencyStore s = idempotencyStore;
        if (s != null) return s;
        synchronized (this) {
            if (idempotencyStore != null) return idempotencyStore;
            TLToolIdempotencyStore created = null;
            if ("db".equals(idempotencyStoreType)) {
                try {
                    // 先确认 database 模块已存在：putMsg 到不存在模块会触发模块缺失错误
                    // （框架默认 shutdown(-1)），幂等存储是可选增强，不能因此拖垮应用
                    Object db = getExistintModule(DEFAULTDATABASE);
                    if (db == null) {
                        putLog("idempotencyStore=db: database 模块未启动，回落内存幂等存储", LogLevel.WARN);
                    } else {
                        String dbtable = TLDatabase.getTableDbName(idempotencyTableName, this);
                        if (dbtable == null || dbtable.trim().isEmpty()) {
                            putLog("idempotencyStore=db: 表 " + idempotencyTableName
                                    + " 未在 database_config.xml 声明，回落内存幂等存储", LogLevel.WARN);
                        } else {
                            IObject table = TLDatabase.getTable(idempotencyTableName, this);
                            if (table == null) {
                                putLog("idempotencyStore=db: 无法获取表 " + idempotencyTableName
                                        + "，回落内存幂等存储", LogLevel.WARN);
                            } else {
                                created = new TLDatabaseIdempotencyStore(this, table,
                                        ToolResult.class, idempotencyMaxEntries, idempotencyDbFailClosed);
                            }
                        }
                    }
                } catch (Throwable t) {
                    putLog("idempotencyStore=db 初始化失败: " + t + "，回落内存幂等存储", LogLevel.WARN);
                }
            }
            if (created == null) created = new TLMemoryIdempotencyStore(idempotencyMaxEntries);
            idempotencyStore = created;
            return created;
        }
    }

    /** 未声明策略的工具：参数键里命中的敏感键（用于 warn 告警与 enforce 默认审批）。
     *  支持 camelCase/snake_case（统一归一化匹配），并递归扫描嵌套 Map/List/Object[]
     *  （如 {"params":{"path":...}} → params.path；{"files":[{"path":...}]} → files[0].path）。
     *  2026-12-30 审计：旧实现只扫一层 Map；2026-12-31 审计：深度上限 4 直接 return 且无环保护——
     *  第 5 层嵌套即可绕过 policy_unclassified，自引用 Map 会栈溢出。现改为：
     *  全量遍历（IdentityHashMap 防环，共享引用只扫一次）+ 总节点预算，预算耗尽按
     *  "存在未完全扫描的敏感参数" 处理（fail-closed，照样触发审批）。 */
    private static List<String> sensitiveArgKeys(Map<String, Object> args) {
        if (args == null || args.isEmpty()) return Collections.emptyList();
        List<String> hits = new ArrayList<>();
        java.util.IdentityHashMap<Object, Boolean> seen = new java.util.IdentityHashMap<>();
        int[] budget = {SENSITIVE_ARGS_NODE_BUDGET};
        collectSensitiveArgKeys(args, "", seen, budget, hits);
        return hits;
    }

    /** 嵌套容器扫描预算：超过即 fail-closed 加截断标记（真实工具参数远小于此） */
    private static final int SENSITIVE_ARGS_NODE_BUDGET = 5000;
    private static final String SENSITIVE_ARGS_TRUNCATED = "<嵌套过深/过大，未完全扫描>";

    private static void collectSensitiveArgKeys(Object node, String prefix,
            java.util.IdentityHashMap<Object, Boolean> seen, int[] budget, List<String> hits) {
        if (node == null) return;
        if (seen.put(node, Boolean.TRUE) != null) return;   // 自引用/共享引用：不重复递归
        if (--budget[0] < 0) {
            if (!hits.contains(SENSITIVE_ARGS_TRUNCATED)) hits.add(SENSITIVE_ARGS_TRUNCATED);
            return;
        }
        if (node instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) node).entrySet()) {
                if (e.getKey() == null) continue;
                String k = String.valueOf(e.getKey());
                Object v = e.getValue();
                if (v == null) continue;
                String norm = k.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
                if (POLICY_SENSITIVE_ARGS.contains(norm)) {
                    if (!(v instanceof String) || !((String) v).trim().isEmpty()) {
                        String display = prefix.isEmpty() ? k : prefix + "." + k;
                        if (!hits.contains(display)) hits.add(display);
                    }
                }
                if (v instanceof Map || v instanceof List || v instanceof Object[]) {
                    String p = prefix.isEmpty() ? k : prefix + "." + k;
                    collectSensitiveArgKeys(v, p, seen, budget, hits);
                }
            }
        } else if (node instanceof List || node instanceof Object[]) {
            Iterable<?> items = node instanceof List
                    ? (List<?>) node : java.util.Arrays.asList((Object[]) node);
            int i = 0;
            for (Object item : items) {
                if (item instanceof Map || item instanceof List || item instanceof Object[]) {
                    collectSensitiveArgKeys(item, prefix + "[" + i + "]", seen, budget, hits);
                    if (budget[0] < 0) break;
                }
                i++;
            }
        }
    }

    /** 懒解析输出校验模块（按名；模块不存在时记录 ERROR 并跳过） */
    private IObject resolveOutputValidator() {
        if (outputValidator != null) return outputValidator;
        if (outputValidatorName == null || outputValidatorName.isEmpty()) return null;
        synchronized (this) {
            if (outputValidator == null) {
                Object m = moduleFactory != null ? moduleFactory.getModule(outputValidatorName) : null;
                if (m instanceof IObject) {
                    outputValidator = (IObject) m;
                    putLog("Output validator resolved: " + outputValidatorName, LogLevel.INFO);
                } else {
                    putLog("Output validator not found: " + outputValidatorName
                            + " → 跳过输出校验", LogLevel.ERROR);
                    return null;
                }
            }
        }
        return outputValidator;
    }

    private static class OutputCheck {
        boolean valid = true;
        String reason = "";
        boolean retryable = false;
        String correctedOutput;
    }

    // ======================== 健康度：状态机 ========================

    /** 一次调用拿到的健康许可：CLOSED=正常，PROBE=冷却后的半开探针，OPEN=熔断中 */
    private enum HealthAcquire { CLOSED, PROBE, OPEN }

    /**
     * 单工具的跨轮健康状态。只统计传输级失败（无响应/异常/超时），
     * 业务 RESULT=false、审批拒绝、校验失败都不算——否则一个正常的坏参数
     * 会把好工具熔断掉。
     */
    private static final class ToolHealth {
        private int consecutiveFailures;
        private long openUntil;          // 0 = CLOSED
        private boolean probeInFlight;   // 冷却到期后只放行一个探针

        synchronized HealthAcquire tryAcquire() {
            long now = System.currentTimeMillis();
            if (openUntil == 0) return HealthAcquire.CLOSED;
            if (now < openUntil) return HealthAcquire.OPEN;
            if (probeInFlight) return HealthAcquire.OPEN;
            probeInFlight = true;
            return HealthAcquire.PROBE;
        }

        /** @return true = 本次失败触发了 OPEN（用于日志） */
        synchronized boolean recordFailure(int threshold, long cooldownMs) {
            boolean wasProbe = probeInFlight;
            probeInFlight = false;
            consecutiveFailures++;
            if (wasProbe || consecutiveFailures >= threshold) {
                openUntil = System.currentTimeMillis() + cooldownMs;
                consecutiveFailures = 0;
                return true;
            }
            return false;
        }

        /** @return true = 本次成功把非 CLOSED 状态复位（用于日志） */
        synchronized boolean recordSuccess() {
            boolean wasUnhealthy = openUntil != 0 || consecutiveFailures > 0 || probeInFlight;
            consecutiveFailures = 0;
            openUntil = 0;
            probeInFlight = false;
            return wasUnhealthy;
        }

        /** 未真正执行（审批拦截/预校验/模块缺失）：释放探针，不计成功失败 */
        synchronized void releaseProbe() {
            probeInFlight = false;
        }

        synchronized String state(long now) {
            if (openUntil == 0) return "closed";
            return now < openUntil ? "open" : "half_open";
        }

        synchronized int failures() { return consecutiveFailures; }
        synchronized long openUntil() { return openUntil; }
        synchronized long remainingMs(long now) {
            return openUntil > now ? openUntil - now : 0;
        }
    }

    private String healthKey(ToolTask task) {
        if (task == null) return "";
        if (task.moduleName != null && !task.moduleName.isEmpty()) return task.moduleName;
        return task.functionName != null ? task.functionName : "";
    }

    private String healthDisplay(ToolTask task) {
        if (task == null) return "tool";
        if (task.functionName != null && !task.functionName.isEmpty()) return task.functionName;
        return task.moduleName != null && !task.moduleName.isEmpty() ? task.moduleName : "tool";
    }

    private String healthFallbackHint(String key, ToolTask task) {
        String fb = healthFallbacks.get(key);
        if ((fb == null || fb.isEmpty()) && task != null && task.functionName != null)
            fb = healthFallbacks.get(task.functionName);
        return fb;
    }

    private TLMsg getToolHealthMsg() {
        long now = System.currentTimeMillis();
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map.Entry<String, ToolHealth> e : healthStates.entrySet()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tool", e.getKey());
            m.put("state", e.getValue().state(now));
            m.put("failures", e.getValue().failures());
            m.put("openUntil", e.getValue().openUntil());
            m.put("remainingMs", e.getValue().remainingMs(now));
            m.put("fallback", healthFallbacks.get(e.getKey()));
            list.add(m);
        }
        return createMsg().setParam(RESULT, true)
                .setParam("enabled", healthEnabled)
                .setParam("threshold", healthFailureThreshold)
                .setParam("cooldownMs", healthCooldownMs)
                .setParam("health", list);
    }

    private TLMsg resetToolHealth(TLMsg msg) {
        String tool = msg.getStringParam("tool", "");
        if (tool == null || tool.isEmpty()) {
            int count = healthStates.size();
            healthStates.clear();
            return createMsg().setParam(RESULT, true).setParam("reset", count);
        }
        ToolHealth removed = healthStates.remove(tool);
        return createMsg().setParam(RESULT, true).setParam("reset", removed != null ? 1 : 0)
                .setParam("tool", tool);
    }

    /**
     * 工具结果客观校验：把完整 result TLMsg + 任务元数据交给 outputValidator。
     * 校验器缺失/异常返回 null（fail-open，保持原行为）。
     */
    private OutputCheck validateToolOutput(ExecutionState state, ToolTask task, TLMsg result) {
        // 执行失败（RESULT=false）已有明确错误语义，不再用校验规则覆盖它
        if (result.containsParam(RESULT) && !result.parseBoolean(RESULT, true)) return null;
        IObject validator = resolveOutputValidator();
        if (validator == null) return null;
        try {
            String agentName = state.agentName != null ? state.agentName : "";
            TLMsg req = createMsg().setAction(OUTPUT_VALIDATE_ACTION)
                    .setParam("functionName", task.functionName != null ? task.functionName : "")
                    .setParam("moduleName", task.moduleName != null ? task.moduleName : "")
                    .setParam("toolCallId", task.toolCallId)
                    .setParam("args", task.args)
                    .setParam("result", result)
                    .setParam("agentName", agentName)
                    .setParam("targetModule", task.module);
            TLMsg resp = putMsg(validator, req);
            if (resp == null) return null;
            OutputCheck c = new OutputCheck();
            if (resp.containsParam("valid")) c.valid = resp.parseBoolean("valid", true);
            else if (resp.containsParam(RESULT)) c.valid = resp.parseBoolean(RESULT, true);
            c.reason = resp.getStringParam("reason", "");
            c.retryable = resp.parseBoolean("retryable", false);
            c.correctedOutput = resp.getStringParam("correctedOutput", null);
            return c;
        } catch (Throwable t) {
            putLog("output validator exception: " + t, LogLevel.ERROR);
            return null;
        }
    }

    // ======================== 消息分发 ========================

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        switch (msg.getAction()) {
            case TODOOLEXECUTE:
                return executeTools(fromWho, msg);
            case TODOOLECANCEL:
                return cancelSession(fromWho, msg);
            case "getToolHealth":
                return getToolHealthMsg();
            case "resetToolHealth":
                return resetToolHealth(msg);
            case "_toolExecInternal":
                return doToolExec(fromWho, msg);
            default:
                return null;
        }
    }

    // ======================== 核心：批量执行 ========================

    /**
     * 批量执行工具调用。同步阻塞，全部完成后返回。
     */
    @SuppressWarnings("unchecked")
    private TLMsg executeTools(Object fromWho, TLMsg msg) {
        List<ToolTask> tasks = (List<ToolTask>) msg.getListParam("tasks", null);
        // 身份类参数空串/null 一律按未提供回落（present-but-empty 会生成空 sid/空 executionId，
        // 让不同调用方共享同一个运行态 key）
        String sessionId = TLMsgUtils.getSystemParamNonEmpty(msg, AI_P_SESSIONID, "default");
        String userId = TLMsgUtils.getSystemParamNonEmpty(msg, "userId", "default");
        String executionId = TLMsgUtils.getSystemParamNonEmpty(msg, "executionId",
                sessionId + "_" + System.nanoTime());
        String rootSessionId = TLMsgUtils.getSystemParamNonEmpty(msg, "rootSessionId", sessionId);
        String roundId = String.valueOf(msg.getSystemParam(AI_P_ROUNDID, ""));
        // 副作用幂等作用域/调用序号：必须透传到内部 _toolExecInternal 消息——computeIdempotencyKey
        // 读的是内部消息的 systemParam。旧实现只拷了身份字段，scope 在此丢失 → 幂等恒不生效。
        String idemScope = TLMsgUtils.getSystemParamNonEmpty(msg, AI_P_IDEMPOTENCY_SCOPE, null);
        String idemSeqBase = TLMsgUtils.getSystemParamNonEmpty(msg, AI_P_IDEMPOTENCY_SEQ, null);
        // 递归动态编排上下文（嵌套深度/父计划链接）：透传到 _toolExecInternal 再透传到工具执行消息
        Map<String, Object> dynCtxSys = new HashMap<>();
        for (String k : DYNAMIC_CTX_SYS_KEYS) {
            Object v = msg.getSystemParam(k, null);
            if (v != null) dynCtxSys.put(k, v);
        }
        for (String k : REPORT_CTX_SYS_KEYS) {
            Object v = msg.getSystemParam(k, null);
            if (v != null) dynCtxSys.put(k, v);
        }

        if (tasks == null || tasks.isEmpty()) {
            return createMsg().setParam(RESULT, true)
                    .setParam("results", Collections.emptyList());
        }

        // 防御性清理：扫描并移除残留的孤儿状态
        cleanupStaleStates();

        int n = tasks.size();
        CountDownLatch latch = new CountDownLatch(n);
        ExecutionState state = new ExecutionState(executionId, sessionId, latch);
        state.fromWho = fromWho;
        state.agentName = TLMsgUtils.getSystemParamNonEmpty(msg, AI_P_AGENTNAME,
                fromWho instanceof IObject ? ((IObject) fromWho).getName() : "toolExecutor");
        state.userId = userId;
        state.rootSessionId = rootSessionId;
        state.roundId = roundId;
        state.total = n;
        states.put(executionId, state);

        try {
            // 并行 fire ThreadTask
            Map<Integer, Long> taskStartTs = new HashMap<>();
            for (int i = 0; i < n; i++) {
                final int idx = i;
                final ToolTask task = tasks.get(i);
                if (task == null) {
                    // 外部直接构造的 tasks 列表可能含 null（上游 resolveToolCalls 不会产生）。
                    // 派发前判空：否则 task.timeoutMs 处 NPE 会让整批中断；占位任务保证
                    // finishTask/进度事件有 toolCallId 可用，且下标与任务一一对应。
                    String failText = "工具任务列表包含 null 条目（数据畸形）";
                    putLog(failText + ", executionId=" + executionId + " idx=" + idx, LogLevel.ERROR);
                    ToolTask placeholder = new ToolTask();
                    placeholder.toolCallId = "missing_" + idx;
                    placeholder.functionName = "(missing)";
                    finishTask(state, placeholder, idx,
                            new ToolResult(placeholder.toolCallId, failText),
                            TOOL_STATUS_ERROR, 0L, failText);
                    state.latch.countDown();
                    continue;
                }
                TLMsg execMsg = createMsg().setAction("_toolExecInternal")
                        .setParam("_task", task).setParam("_idx", idx)
                        .setParam("_fromWho", fromWho)
                        .setSystemParam("executionId", executionId)
                        .setSystemParam(AI_P_SESSIONID, sessionId)
                        .setSystemParam("userId", userId)
                        .setSystemParam("rootSessionId", rootSessionId)
                        .setSystemParam(AI_P_ROUNDID, roundId);
                // 无工厂的单测/嵌入环境没有 threadPool 模块：走 ThreadTask 直启（生产保持线程池）
                if (moduleFactory == null) execMsg.setSystemParam(INTHREADPOOL, false);
                if (idemScope != null) {
                    execMsg.setSystemParam(AI_P_IDEMPOTENCY_SCOPE, idemScope);
                    // 批次序号 + 批内下标：区分同 scope 内参数完全相同的多次合法调用
                    String seq = idemSeqBase == null ? String.valueOf(idx) : idemSeqBase + ":" + idx;
                    execMsg.setSystemParam(AI_P_IDEMPOTENCY_SEQ, seq);
                }
                for (Map.Entry<String, Object> e : dynCtxSys.entrySet())
                    execMsg.setSystemParam(e.getKey(), e.getValue());
                // 每个 task 可单独设超时，传给 ThreadTask
                if (task.timeoutMs > 0)
                    execMsg.setSystemParam(TASKTIMEOUT, task.timeoutMs);
                // 断点恢复的"已批准"执行：人工已就本次调用做过决策，不得再次过门禁。
                // 仅单任务批次生效——多任务批次里"批准一个"不等于"批准全部"（T7 的恢复路径就是单任务）。
                // 来源决定跳过哪道门禁：path_access 跳过路径门禁、static（或空）跳过静态门禁。
                if (tasks.size() <= 1
                        && TLApprovalRequest.APPROVED.equals(String.valueOf(msg.getSystemParam(AI_P_APPROVAL_DECISION, "")))) {
                    execMsg.setSystemParam(AI_P_APPROVAL_DECISION, TLApprovalRequest.APPROVED);
                    Object origin = msg.getSystemParam(AI_P_APPROVAL_ORIGIN, null);
                    if (origin != null) execMsg.setSystemParam(AI_P_APPROVAL_ORIGIN, origin);
                }
                TLMsg taskResult = putMsgNoWait(this, execMsg);
                Object ttObj = taskResult == null ? null : taskResult.getParam(THREADPOOL_TASK);
                if (ttObj instanceof ThreadTask) {
                    state.activeTasks.add((ThreadTask) ttObj);
                } else {
                    // 线程池拒绝/销毁竞态时 TLThreadPool.execute 显式 return null。
                    // 不兜底会 NPE，且该任务的 latch 永远不会 countDown → 整批挂到执行超时。
                    String failText = "工具任务提交失败（线程池不可用，应用可能正在关闭）";
                    putLog(failText + ", executionId=" + executionId + " idx=" + idx
                            + " tool=" + task.functionName, LogLevel.ERROR, "executeTools");
                    // 走 finishTask：除写结果外还要记 finalStatus（trace 用）并发终态进度事件——
                    // 直接 results.put 会让 toolEnd 状态变成 unknown、UI 进度卡在无终态
                    finishTask(state, task, idx, new ToolResult(task.toolCallId, failText),
                            TOOL_STATUS_ERROR, 0L, "工具任务提交失败");
                    state.latch.countDown();
                }
                // 全链追踪：工具开始执行（内建/预计算任务可能两个名字都为空，别拼出 "null execId="）
                taskStartTs.put(idx, System.currentTimeMillis());
                String toolDisplay = task.functionName != null && !task.functionName.isEmpty()
                        ? task.functionName
                        : (task.moduleName != null && !task.moduleName.isEmpty()
                                ? task.moduleName : "(internal)");
                traceStage(state.agentName, sessionId, rootSessionId, roundId, "toolStart",
                        toolDisplay + " execId=" + executionId, 0);
            }

            // 等待全部完成（executionTimeoutMs=0 则一直等待，>0 超时后中断剩余任务）
            if (executionTimeoutMs > 0) {
                boolean completed = latch.await(executionTimeoutMs, TimeUnit.MILLISECONDS);
                if (!completed) {
                    putLog("Tool execution timeout after " + (executionTimeoutMs / 1000)
                            + "s, executionId=" + executionId + ", aborting " + latch.getCount()
                            + " remaining task(s)", LogLevel.WARN);
                    state.aborted = true;
                    state.abortReason = "executionTimeout(" + (executionTimeoutMs / 1000) + "s)";
                    while (state.latch.getCount() > 0) state.latch.countDown();
                    for (ThreadTask t : state.activeTasks) {
                        t.cancelTask();
                        t.interrupt();
                    }
                }
            } else {
                latch.await();
            }

            // 收集结果
            TLMsg response = createMsg().setParam(RESULT, true);
            List<ToolResult> results = new ArrayList<>();
            boolean hasPending = false, hasRejected = false, hasClarified = false, hasTimeout = false;
            boolean hasFinal = false;
            String finalResponse = null, rejectReason = null, clarificationQuestion = null;
            String pendingApprovalId = null, pendingToolCallId = null;

            for (int i = 0; i < n; i++) {
                ToolResult tr = state.results.get(i);
                if (tr == null) {
                    // 超时强制唤醒 / Error 级异常等路径可能没写结果。缺一条会让上层按 index 配对整体错位，
                    // 下一次请求还会被 sanitizeToolPairs 把整轮工具消息丢弃。补一条**普通结果**
                    //（state 留空，不能标 "timeout"——那会让上层把整轮当超时分支丢弃）。
                    ToolTask missTask = tasks.get(i);
                    String missName = missTask.functionName != null && !missTask.functionName.isEmpty()
                            ? missTask.functionName
                            : (missTask.moduleName != null && !missTask.moduleName.isEmpty()
                                    ? missTask.moduleName : "tool");
                    String missReason = state.aborted
                            ? (state.abortReason != null && !state.abortReason.isEmpty()
                                    ? state.abortReason : "执行中断")
                            : "执行未返回结果";
                    ToolResult fallback = new ToolResult(missTask.toolCallId,
                            "[未完成] " + missName + " 未返回结果（" + missReason + "）");
                    fallback.finalStatus = TOOL_STATUS_ERROR;
                    // 与 worker 的迟到结果并发：谁先写入谁收口，输的一方不再发第二条终态事件
                    ToolResult raced = state.results.putIfAbsent(i, fallback);
                    if (raced != null) {
                        tr = raced;
                    } else {
                        state.finalStatuses.put(i, TOOL_STATUS_ERROR);
                        notifyProgress(state, missTask, i, TOOL_STATUS_ERROR, 0L, "未返回结果");
                        // 超时兜底也释放幂等占位（记失败墓碑，允许重试；真实 worker 稍后成功时
                        // 其 finishTask 仍会带同一 token complete 恢复 DONE）
                        recordIdempotency(missTask, TOOL_STATUS_ERROR, fallback);
                        tr = fallback;
                    }
                }
                if (tr.state == null) {
                    results.add(tr);
                } else if ("pending".equals(tr.state)) {
                    hasPending = true;
                    finalResponse = tr.output;
                    pendingApprovalId = tr.approvalId;
                    pendingToolCallId = tr.toolCallId;
                } else if ("rejected".equals(tr.state)) {
                    hasRejected = true;
                    finalResponse = tr.output;
                    rejectReason = tr.stateExtra;
                } else if ("clarified".equals(tr.state)) {
                    hasClarified = true;
                    finalResponse = tr.output;
                    clarificationQuestion = tr.stateExtra;
                } else if ("timeout".equals(tr.state)) {
                    hasTimeout = true;
                    finalResponse = tr.output;
                } else if ("final".equals(tr.state)) {
                    hasFinal = true;
                    finalResponse = tr.output;
                    results.add(tr);   // 直出结果也要进 results（history 写入/会话恢复依赖完整结果列表）
                } else {
                    // 未知控制态（如审批模块的 unavailable/expired）：不是"整轮取消"类控制态，
                    // 而是"该工具未执行"的错误结果。必须收进 results：少一条会让 assistant 的
                    // tool_calls 缺少对应 tool 响应，发送前 sanitizeToolPairs 会整簇丢弃本轮
                    // 所有工具结果（已成功的也白做），LLM 也永远看不到失败原因。
                    if (tr.output == null || tr.output.isEmpty())
                        tr.output = "[未执行] 工具未执行（状态：" + tr.state + "）";
                    results.add(tr);
                }
                // 全链追踪：工具执行结束（含工具名/状态与耗时）
                // tr.state 只覆盖 pending/rejected/clarified/timeout/final 等控制态；
                // 正常完成/预校验跳过/执行报错都在 finalStatus（done/skipped/error）。
                // 不能因为 tr.state==null 就一律记 ok——skipped 的任务从未执行；
                // finalStatus 缺失同样不是正常路径（提交失败/超时清理后 worker 迟到），记 unknown。
                String finalStatus = state.finalStatuses.get(i);
                String toolState = tr.state != null
                        ? tr.state
                        : (finalStatus == null ? "unknown"
                            : (TOOL_STATUS_DONE.equals(finalStatus) ? "ok" : finalStatus));
                long startTs = taskStartTs.getOrDefault(i, System.currentTimeMillis());
                ToolTask doneTask = i < tasks.size() ? tasks.get(i) : null;
                String doneTool = "?";
                if (doneTask != null) {
                    if (doneTask.functionName != null && !doneTask.functionName.isEmpty())
                        doneTool = doneTask.functionName;
                    else if (doneTask.moduleName != null && !doneTask.moduleName.isEmpty())
                        doneTool = doneTask.moduleName;
                }
                String traceText = "tool=" + doneTool + " state=" + toolState;
                if (tr.errorCode != null && !tr.errorCode.isEmpty())
                    traceText += " code=" + tr.errorCode;
                traceStage(state.agentName, sessionId, rootSessionId, roundId, "toolEnd",
                        traceText, System.currentTimeMillis() - startTs);
            }

            response.setParam("results", results);
            response.setParam("aborted", state.aborted);
            if (state.abortReason != null) response.setParam("abortReason", state.abortReason);
            response.setParam("pendingApproval", hasPending);
            response.setParam("rejected", hasRejected);
            response.setParam("clarified", hasClarified);
            response.setParam("hasTimeout", hasTimeout);
            response.setParam(AI_P_FINALANSWER, hasFinal);
            if (finalResponse != null) response.setParam("finalResponse", finalResponse);
            if (rejectReason != null) response.setParam("rejectReason", rejectReason);
            if (clarificationQuestion != null) response.setParam("clarificationQuestion", clarificationQuestion);
            if (pendingApprovalId != null) response.setParam(AI_P_APPROVAL_ID, pendingApprovalId);
            // 被审批拦截的那一个 tool 的 id：多工具批次里批准恢复必须按 id 定位，
            // 否则会错拿批次首个 tool 重放（审批属于哪个工具，只有执行器知道）
            if (pendingToolCallId != null) response.setParam("pendingToolCallId", pendingToolCallId);

            return response;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            // 确保 latch 被释放，防止活跃任务永远等待
            state.aborted = true;
            state.abortReason = "callerInterrupted";
            while (state.latch.getCount() > 0) state.latch.countDown();
            for (ThreadTask t : state.activeTasks) { t.cancelTask(); t.interrupt(); }
            return createMsg().setParam(RESULT, false).setParam("aborted", true)
                    .setParam("error", "Interrupted");
        } finally {
            states.remove(executionId);
        }
    }

    /**
     * 剥离 LLM 提供的框架保留参数（返回新表，不改原始 args）。
     * 业务参数 `operation`/`action` 等不在此列——word 等技能本身就用 action 当业务参数。
     */
    static Map<String, Object> stripReservedToolArgs(Map<String, Object> args) {
        Map<String, Object> safe = args == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(args);
        for (String key : RESERVED_TOOL_ARG_KEYS) safe.remove(key);
        return safe;
    }

    /**
     * 工具参数的身份字段净化：userId/sessionId/rootSessionId 只允许来自执行器注入的
     * systemArgs，LLM 工具参数里的同名字段一律覆盖（systemArgs 缺失则剔除）。
     *
     * <p>背景（2026-10-22）：LLM 的 function arguments 原样透传给技能；schedule_task 等
     * 技能又优先读 args 里的 userId。用户只要让模型在参数里带上别人的 userId，就能越权
     * list/create/remove 对方任务（confused deputy）。身份必须只信框架注入的通道。
     *
     * <p>只处理调用方确实带了的身份字段：覆盖为可信值或剔除，不凭空注入——避免改变
     * 普通业务参数/MCP 工具参数的形状（MCP 的 userId 是工具自己的业务参数，不在此列）。
     *
     * @return 防御性副本（不改 LLM 原始 args，便于日志/追踪保留原文）
     */
    static Map<String, Object> sanitizeIdentityArgs(Map<String, Object> args, TLMsg execMsg) {
        Map<String, Object> safe = args == null ? new LinkedHashMap<>() : new LinkedHashMap<>(args);
        scrubIdentity(safe, AI_P_USERID, execMsg.getSystemParam("userId", null));
        scrubIdentity(safe, AI_P_SESSIONID, execMsg.getSystemParam(AI_P_SESSIONID, null));
        scrubIdentity(safe, "rootSessionId", execMsg.getSystemParam("rootSessionId", null));
        return safe;
    }

    /** 仅当 args 里存在该身份字段时才处理：有可信值则覆盖，无可信值则剔除；不凭空注入 */
    private static void scrubIdentity(Map<String, Object> args, String key, Object trusted) {
        if (!args.containsKey(key)) return;
        if (trusted == null || String.valueOf(trusted).isEmpty()) args.remove(key);
        else args.put(key, trusted);
    }

    /**
     * 向调用方 Agent 实例回推一条工具进度。进度是旁路：
     * 任何异常都必须吞掉，不能影响工具执行结果。
     */
    private void notifyProgress(ExecutionState st, ToolTask task, int idx,
                                String status, long durationMs, String message) {
        try {
            if (st == null || st.fromWho == null) return;
            String toolName = task.functionName != null && !task.functionName.isEmpty()
                    ? task.functionName
                    : (task.moduleName != null ? task.moduleName : "");
            TLMsg evt = createMsg()
                    .setAction(TOOL_PROGRESS)
                    .setParam("executionId", st.executionId)
                    .setParam("roundId", st.roundId)
                    .setParam("toolCallId", task.toolCallId)
                    .setParam("toolName", toolName)
                    .setParam("toolDisplayName", task.resolveDisplayName())
                    .setParam("moduleName", task.moduleName != null ? task.moduleName : "")
                    .setParam("index", idx)
                    .setParam("total", st.total)
                    .setParam("status", status)
                    .setParam("durationMs", durationMs)
                    .setParam("message", message != null
                            ? (message.length() > 200 ? message.substring(0, 200) : message) : "")
                    .setSystemParam(AI_P_SESSIONID, st.sessionId)
                    .setSystemParam("userId", st.userId)
                    .setSystemParam("rootSessionId", st.rootSessionId)
                    .setSystemParam(AI_P_ROUNDID, st.roundId);
            evt.setSystemParam(IGNOREMODULEISNULL, true);
            if (st.fromWho instanceof IObject) putMsg((IObject) st.fromWho, evt);
            else if (st.fromWho instanceof String) putMsg((String) st.fromWho, evt);
        } catch (Throwable t) {
            try { putLog("tool progress notify failed: " + t, LogLevel.DEBUG); } catch (Throwable ignored) {}
        }
    }

    /** 写结果 + 发终态事件（同一入口，保证不会漏发/重发）。
     *  幂等收口独立于 UI 结果：超时兜底已占位时迟到的真实 worker 结果仍要 complete/fail
     *  （否则真实成功被 fallback 吞掉、幂等占位挂到 TTL）。 */
    private void finishTask(ExecutionState st, ToolTask task, int idx, ToolResult result,
                            String status, long durationMs, String message) {
        // 同一 idx 只收口一次：超时兜底与 worker 迟到结果可能并发，二次 put + notifyProgress
        // 会让 UI 收到两条互相矛盾的终态事件（先兜底 error，后真实结果/超时）
        ToolResult existing = st.results.putIfAbsent(idx, result);
        if (result != null && status != null) result.finalStatus = status;
        recordIdempotency(task, status, result);
        if (existing != null) {
            putLog("late tool result ignored (idx already finalized): idx=" + idx, LogLevel.DEBUG);
            return;
        }
        if (status != null) st.finalStatuses.put(idx, status);
        notifyProgress(st, task, idx, status, durationMs, message);
    }

    /** 幂等收口：仅真正成功（status=DONE 且非 HITL 暂停等控制态）记 DONE 供重放；其余 fail 释放占位。
     *  store 侧按执行代次 token 校验：旧执行迟到回调不会覆盖新执行的状态。 */
    private void recordIdempotency(ToolTask task, String status, ToolResult result) {
        if (task == null || task.idempotencyKey == null || !idempotencyEnabled) return;
        String token = task.idempotencyToken;
        if (token == null) return;
        TLToolIdempotencyStore store = getIdempotencyStore();
        if (store == null) return;
        boolean cacheable = TOOL_STATUS_DONE.equals(status) && result != null
                && (result.pausedNode == null || result.pausedNode.isEmpty())
                && (result.asyncHandle == null || result.asyncHandle.isEmpty())
                && (result.state == null || "final".equals(result.state));
        if (cacheable) {
            store.complete(task.idempotencyKey, token,
                    snapshotToolResult(result), result.output == null ? "" : result.output);
        } else {
            store.fail(task.idempotencyKey, token);
        }
    }

    /** 深拷贝可重放的 ToolResult（不含 toolCallId；列表/信封浅拷贝防复用串改） */
    private static ToolResult snapshotToolResult(ToolResult r) {
        if (r == null) return null;
        ToolResult c = new ToolResult();
        c.output = r.output;
        c.state = r.state;
        c.stateExtra = r.stateExtra;
        c.approvalId = r.approvalId;
        c.finalStatus = r.finalStatus;
        c.errorCode = r.errorCode;
        c.pausedNode = r.pausedNode;
        c.pauseReason = r.pauseReason;
        c.files = r.files == null ? null : new ArrayList<>(r.files);
        c.deletedFiles = r.deletedFiles == null ? null : new ArrayList<>(r.deletedFiles);
        c.envelope = r.envelope;
        c.asyncHandle = r.asyncHandle;
        c.asyncCancelAction = r.asyncCancelAction;
        return c;
    }

    /** 重放：优先用缓存的结构化 ToolResult 载荷（保留 files/deletedFiles/envelope/final 态），
     *  旧格式/无载荷时退回纯文本输出；toolCallId 用本次调用的 ID。 */
    private static ToolResult restoreToolResult(Object payload, String toolCallId, String fallbackOutput) {
        if (payload instanceof ToolResult) {
            ToolResult c = snapshotToolResult((ToolResult) payload);
            c.toolCallId = toolCallId;
            if (c.output == null) c.output = fallbackOutput == null ? "" : fallbackOutput;
            if (c.finalStatus == null) c.finalStatus = TOOL_STATUS_DONE;
            return c;
        }
        ToolResult tr = new ToolResult(toolCallId, fallbackOutput == null ? "" : fallbackOutput);
        tr.finalStatus = TOOL_STATUS_DONE;
        return tr;
    }

    /** 幂等键：scope|function|callSeq|sha256(canonical(args))；
     *  scope 由 workflow 节点/Agent 组框架注入；callSeq=批次序号:批内下标（ChatTurn 注入，
     *  区分同 scope 内参数完全相同的合法重复调用；重跑时序号一致仍能命中重放）。 */
    private String computeIdempotencyKey(ToolTask task, TLMsg msg) {
        Object scopeObj = msg.getSystemParam(AI_P_IDEMPOTENCY_SCOPE, null);
        if (scopeObj == null) return null;
        String scope = String.valueOf(scopeObj).trim();
        if (scope.isEmpty() || "null".equals(scope)) return null;
        if (!isWriteLikeCall(task)) return null;
        String fn = task.functionName != null && !task.functionName.isEmpty()
                ? task.functionName : task.moduleName;
        Object seqObj = msg.getSystemParam(AI_P_IDEMPOTENCY_SEQ, null);
        String seq = seqObj == null ? "" : String.valueOf(seqObj).trim();
        return scope + "|" + fn + "|" + seq + "|" + sha256Hex(canonicalObject(task.args));
    }

    /** 只有写/删/执行类（有副作用）调用参与幂等；读写混合工具按动作参数排除只读动作 */
    private static boolean isWriteLikeCall(ToolTask task) {
        ToolPolicySpec p = task.policy != null ? task.policy : ToolPolicySpec.unclassified();
        String risk = p.risk == null ? "" : p.risk;
        if (!(ToolPolicySpec.RISK_WRITE.equals(risk) || ToolPolicySpec.RISK_DELETE.equals(risk)
                || ToolPolicySpec.RISK_EXEC.equals(risk))) return false;
        Map<String, Object> a = task.args != null ? task.args : Collections.emptyMap();
        String fn = task.functionName != null && !task.functionName.isEmpty()
                ? task.functionName : task.moduleName;
        if ("file_operation".equals(fn)) {
            String op = String.valueOf(a.getOrDefault("operation", "")).toLowerCase(Locale.ROOT);
            return !(op.isEmpty() || "read".equals(op) || "list".equals(op)
                    || "exists".equals(op) || "info".equals(op) || "search".equals(op)
                    || "glob".equals(op));
        }
        if ("word".equals(fn)) {
            String act = String.valueOf(a.getOrDefault("action", "")).toLowerCase(Locale.ROOT);
            return !(act.isEmpty() || "read".equals(act) || "outline".equals(act)
                    || "tables".equals(act) || "info".equals(act));
        }
        if ("http_request".equals(fn)) {
            String m = String.valueOf(a.getOrDefault("method", "GET")).toUpperCase(Locale.ROOT);
            return !("GET".equals(m) || "HEAD".equals(m) || "OPTIONS".equals(m));
        }
        if ("mcp".equals(task.type)) {
            // M-C2：按词元判断写动作（旧子串匹配让 reset/offset/settings 误中 "set"，
            // truncate/purge/drop/destroy 漏判）。驼峰拆开、非字母数字作分隔符后逐 token 精确匹配。
            String nat = task.nativeName == null ? "" : task.nativeName;
            String tokens = nat.replaceAll("([a-z0-9])([A-Z])", "$1_$2")
                    .toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
            if (tokens.isEmpty()) return false;
            java.util.Set<String> writeVerbs = java.util.Set.of(
                    "write", "edit", "delete", "create", "move", "remove", "update", "append",
                    "insert", "mkdir", "rename", "copy", "set", "post", "upload", "save",
                    "patch", "put", "export", "truncate", "purge", "drop", "destroy", "clear",
                    "clean", "unlink", "rm", "mv", "cp", "del", "modify", "replace", "reset",
                    "mkdir", "rmdir", "chmod", "chown", "touch", "store");
            for (String tk : tokens.split(" ")) {
                if (writeVerbs.contains(tk)) return true;
            }
            return false;
        }
        if ("agent".equals(task.type)) return false;
        return true;
    }

    /**
     * 参数确定性规范序列化（键排序递归 + 类型标记 + 字符串转义）——幂等 hash 输入。
     * 旧实现直接拼接（{a=x,b=y}）无转义/无类型标记：{"a":"x,b=y"} 与 {"a":"x","b":"y"}、
     * ["a,b"] 与 ["a","b"]、null 与 "null"、1 与 "1" 都会碰撞成同一幂等键（2026-12-29 审计）。
     */
    private static String canonicalObject(Object o) {
        if (o == null) return "null";
        if (o instanceof String) return quoteJson((String) o);
        if (o instanceof Boolean) return ((Boolean) o) ? "true" : "false";
        if (o instanceof Number) {
            if (o instanceof Double || o instanceof Float) {
                double d = ((Number) o).doubleValue();
                if (Double.isNaN(d) || Double.isInfinite(d)) return "n:" + quoteJson(String.valueOf(o));
            }
            return "n:" + o.toString();
        }
        if (o instanceof Map) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet())
                sorted.put(String.valueOf(e.getKey()), e.getValue());
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<String, Object> e : sorted.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append(quoteJson(e.getKey())).append(':').append(canonicalObject(e.getValue()));
            }
            return sb.append('}').toString();
        }
        if (o instanceof Iterable) {
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (Object x : (Iterable<?>) o) {
                if (!first) sb.append(',');
                first = false;
                sb.append(canonicalObject(x));
            }
            return sb.append(']').toString();
        }
        if (o instanceof Object[]) {
            StringBuilder sb = new StringBuilder("[");
            Object[] arr = (Object[]) o;
            for (int i = 0; i < arr.length; i++) {
                if (i > 0) sb.append(',');
                sb.append(canonicalObject(arr[i]));
            }
            return sb.append(']').toString();
        }
        return "o:" + quoteJson(String.valueOf(o));
    }

    private static String quoteJson(String s) {
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    private static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    /**
     * 单个工具执行回调（ThreadTask 上运行）。
     */
    private TLMsg doToolExec(Object fromWho, TLMsg msg) {
        ToolTask task = (ToolTask) msg.getParam("_task");
        int idx = msg.getIntParam("_idx", -1);
        String executionId = String.valueOf(msg.getSystemParam("executionId", ""));
        ExecutionState state = states.get(executionId);
        if (state == null) {
            // 超时/中断收尾会先 states.remove，线程池排队的 worker 可能晚到：批次已收尾，
            // 这里已无处写结果（收集循环用兜底结果补齐），但必须留痕——否则 trace 里
            // 只看到"该工具无结果"，排查时分不清是没执行还是结果被清理。
            putLog("doToolExec: execution state gone (executionId=" + executionId
                    + ", idx=" + idx + ", tool="
                    + (task != null && task.functionName != null ? task.functionName : "?")
                    + ") —— 批次已收尾（超时/中断），本次结果丢弃", LogLevel.WARN);
            return null;
        }
        if (task == null) {
            // 外部直接构造的消息可能没有 _task：state 还在时 latch 永远不归零，
            // executionTimeoutMs=0（默认）会让整批永久挂起。补 countDown 让批次照常收尾。
            putLog("doToolExec: null task (executionId=" + executionId + ", idx=" + idx + ")",
                    LogLevel.WARN);
            state.latch.countDown();
            return null;
        }

        // 先剥离框架保留参数：execMsg 最后会用 args 逐项 setParam，模型若在 arguments 里带
        // skillInput/toolName/toolArguments/toolId，会覆盖框架注入值——审批看的是 task.args 顶层、
        // 技能/MCP 执行读的是被覆盖后的值，可绕过操作级审批（2026-11-05 核实）。
        Map<String, Object> cleanedArgs = stripReservedToolArgs(task.args);
        if (task.args != null && cleanedArgs.size() != task.args.size()) {
            List<String> dropped = new ArrayList<>();
            for (String key : RESERVED_TOOL_ARG_KEYS) {
                if (task.args.containsKey(key)) dropped.add(key);
            }
            putLog("Dropped LLM-supplied reserved tool args: " + dropped
                    + " (tool=" + task.functionName + ")", LogLevel.WARN);
        }
        task.args = cleanedArgs;
        if (!MCP_CALLTOOL.equals(task.action)) {
            task.args = sanitizeIdentityArgs(task.args, msg);
        }

        if (state.aborted) {
            // 中断也要留一条结果：保证 results 与 tasks 一一对应。
            // 控制态留空（超时/中断由批次级 aborted 标志收口），否则调用方可能把整轮当超时丢弃。
            String abortedName = task.functionName != null && !task.functionName.isEmpty()
                    ? task.functionName
                    : (task.moduleName != null && !task.moduleName.isEmpty() ? task.moduleName : "tool");
            finishTask(state, task, idx,
                    new ToolResult(task.toolCallId, "[未完成] " + abortedName + " 未执行（已中断）"),
                    TOOL_STATUS_ABORTED, 0L, "已中断");
            state.latch.countDown();
            return null;
        }

        // 健康度状态只在本任务执行内变更；跨任务共享在 healthStates
        ToolHealth health = null;
        String healthToolKey = null;
        boolean healthProbe = false;
        boolean healthExecutionStarted = false;
        boolean healthTransportFailure = false;
        boolean started = false;
        long startTs = System.currentTimeMillis();
        try {
            // 预计算任务（澄清/非法调用/参数不完整/未知函数/校验失败）不执行任何模块，
            // 也不应过审批门禁——否则"全部工具需审批"的兜底规则会要求用户批准一次澄清请求。
            if (task.precomputedOutput != null) {
                if (task.clarify) {
                    // request_clarification：clarified 控制态（input-required 终态）。
                    // 不能当普通工具结果回喂——模型会继续循环/反复提问；required 模式还会被
                    // submit_result 门禁判 submit_result_missing 失败（2027-01-01 真机）。
                    ToolResult cr = new ToolResult(task.toolCallId, task.precomputedOutput);
                    cr.state = "clarified";
                    cr.stateExtra = task.clarifyQuestion != null && !task.clarifyQuestion.isEmpty()
                            ? task.clarifyQuestion : task.precomputedOutput;
                    finishTask(state, task, idx, cr, TOOL_STATUS_CLARIFIED, 0L, "");
                    return null;
                }
                finishTask(state, task, idx,
                        new ToolResult(task.toolCallId, task.precomputedOutput),
                        TOOL_STATUS_SKIPPED, 0L, "未执行（预校验）");
                return null;
            }

            // 入参声明式校验：required/type/enum/范围不合法时直接回喂模型修正，
            // 不弹审批、不执行、不计传输级健康失败（但计入 turnResult.toolErrorCount）。
            if (task.module instanceof TLBaseSkill && SKILL_EXECUTE.equals(task.action)) {
                String inputError = ((TLBaseSkill) task.module).validateInput(task.args);
                if (inputError != null) {
                    String toolLabel = task.functionName != null && !task.functionName.isEmpty()
                            ? task.functionName : task.moduleName;
                    putLog("<<< [Function] " + toolLabel + " 参数校验失败: " + inputError,
                            LogLevel.WARN);
                    ToolResult schemaError = new ToolResult(task.toolCallId,
                            "[参数错误] " + inputError + "（请修正参数后重试）");
                    schemaError.errorCode = ERRORCODE_INVALID_ARGUMENTS;
                    finishTask(state, task, idx, schemaError,
                            TOOL_STATUS_ERROR, 0L, "参数校验失败");
                    return null;
                }
            }

            // 健康度门禁：在审批之前短路，避免为已知坏工具反复弹审批。
            // 业务结果（RESULT=false/校验失败/审批拒绝）不计失败，见 finally 的记账条件。
            if (healthEnabled) {
                healthToolKey = healthKey(task);
                if (!healthToolKey.isEmpty()) {
                    health = healthStates.computeIfAbsent(healthToolKey, k -> new ToolHealth());
                    HealthAcquire acquire = health.tryAcquire();
                    if (acquire == HealthAcquire.OPEN) {
                        long remaining = health.remainingMs(System.currentTimeMillis());
                        String fb = healthFallbackHint(healthToolKey, task);
                        String text = "工具 " + healthDisplay(task) + " 连续失败，已临时熔断"
                                + "（约 " + Math.max(1, (remaining + 999) / 1000) + " 秒后重试）。"
                                + (fb != null && !fb.isEmpty()
                                    ? "可改用 " + fb + "。" : "请改用其他工具或稍后再试。");
                        putLog("<<< [Function] " + healthDisplay(task) + " 熔断中，跳过执行 (key="
                                + healthToolKey + ", remaining=" + remaining + "ms)", LogLevel.WARN);
                        // state 留空：普通工具结果，不能走 timeout/aborted 控制分支
                        finishTask(state, task, idx,
                                new ToolResult(task.toolCallId, text),
                                TOOL_STATUS_ERROR, 0L, "熔断中");
                        return null;
                    }
                    healthProbe = acquire == HealthAcquire.PROBE;
                }
            }

            // 归一化：外部驱动可能传枚举/Boolean 等非 String，直接 equals 永远不命中
            boolean preApproved = TLApprovalRequest.APPROVED.equals(
                    String.valueOf(msg.getSystemParam(AI_P_APPROVAL_DECISION, "")));
            // 免复批只跳过"发起断点的那道门禁"：路径审批断点恢复后静态规则仍须评估，
            // 静态审批断点恢复后路径守卫仍须评估（路径门禁先于静态门禁）。
            // 空 origin（旧调用方）按 static 处理：跳过静态门禁，路径门禁照常评估。
            String approvalOrigin = String.valueOf(msg.getSystemParam(AI_P_APPROVAL_ORIGIN, ""));
            boolean preApprovedPath = preApproved && "path_access".equals(approvalOrigin);
            boolean preApprovedPolicy = preApproved && "policy_unclassified".equals(approvalOrigin);
            boolean preApprovedStatic = preApproved && !preApprovedPath && !preApprovedPolicy;
            String approvalToolName = task.functionName != null && !task.functionName.isEmpty()
                    ? task.functionName : task.moduleName;

            // ==== 工具策略守卫（2026-12-28 集中化：路径 + 网络 + 未声明收紧；legacy pathGuard 语义兼容）====
            ToolPolicySpec policy = task.policy != null ? task.policy : ToolPolicySpec.unclassified();
            List<String> policyPathArgs = (policy.classified && !policy.pathArgs.isEmpty())
                    ? policy.pathArgs : TLUserWorkspace.legacyPathArgs(task.functionName);
            boolean policyEnforce = toolPolicyMode >= TOOL_POLICY_ENFORCE;
            boolean pathCheckOn = pathGuard || (policyEnforce && policy.classified
                    && policyPathArgs != null && !policyPathArgs.isEmpty());
            if (toolPolicyMode >= TOOL_POLICY_WARN && !policy.classified) {
                List<String> susWarn = sensitiveArgKeys(task.args);
                String warnKey = approvalToolName + "|" + susWarn;
                if (policyWarnedFns.add(warnKey)) {
                    putLog("tool policy missing: function=" + approvalToolName
                            + (susWarn.isEmpty() ? "" : " suspiciousArgs=" + susWarn)
                            + "（未声明 ToolPolicySpec；toolPolicyMode="
                            + (policyEnforce ? "enforce" : "warn") + "）", LogLevel.WARN);
                }
            }

            // ==== 路径守卫（先于静态审批）====
            if (pathCheckOn && policyPathArgs != null && !policyPathArgs.isEmpty()) {
                if (pathGuard && !pathGuardWarned && approvalModule == null
                        && (approvalModuleName == null || approvalModuleName.isEmpty())) {
                    pathGuardWarned = true;
                    putLog("pathGuard 已启用但未配置 approvalModule：越界路径 NEED_APPROVAL 将 fail-closed 拒绝"
                            + "（请配置 approvalModule 或关闭 pathGuard）", LogLevel.ERROR);
                }
                TLUserWorkspace.Decision pd =
                        TLUserWorkspace.evaluatePaths(policyPathArgs, task.args, msg);
                if (pd.kind == TLUserWorkspace.Decision.Kind.DENY) {
                    putLog("Path guard DENY: tool=" + approvalToolName + " paths=" + pd.outsidePaths
                            + " reason=" + pd.error, LogLevel.INFO);
                    // ToolResult.state 是控制态字符串域（pending/rejected/...），与执行器进度状态
                    // TOOL_STATUS_ERROR 不是同一域，这里保留字面量 "error"
                    finishTask(state, task, idx,
                            new ToolResult(task.toolCallId,
                                    "⚠️ 路径访问被拒绝：" + pd.error, "error", "路径跨用户"),
                            TOOL_STATUS_ERROR, 0L, "路径越权");
                    return null;
                }
                if (pd.kind == TLUserWorkspace.Decision.Kind.NEED_APPROVAL && preApprovedPath) {
                    putLog("Path approval bypassed (pre-approved resume, origin=path_access): "
                            + approvalToolName + " toolCallId=" + task.toolCallId, LogLevel.INFO);
                }
                if (pd.kind == TLUserWorkspace.Decision.Kind.NEED_APPROVAL && !preApprovedPath) {
                    // M-C3：审批门禁未配置（approvalModule 与名字都空）= 无法走审批，按 fail-closed 拒绝
                    // 越界路径（旧实现直接放行）；跨用户仍由上方 DENY 硬拒绝
                    if ((approvalModule == null)
                            && (approvalModuleName == null || approvalModuleName.isEmpty())) {
                        putLog("Path guard DENY (no approvalModule): tool=" + approvalToolName
                                + " paths=" + pd.outsidePaths, LogLevel.ERROR);
                        finishTask(state, task, idx,
                                new ToolResult(task.toolCallId,
                                        "⚠️ 路径访问被拒绝：访问工作目录之外需要审批，但未配置审批模块",
                                        "error", "路径越权"),
                                TOOL_STATUS_ERROR, 0L, "路径越权");
                        return null;
                    }
                    state.approvalWaiters.incrementAndGet();
                    try {
                        String op = pathOperation(task);
                        String outsideText = pd.outsidePaths.toString();

                        // 强制审批的元数据走 extra；toolArgs 传真实工具参数——断点恢复时
                        // TLAiAgent 会把 approvalModifiedArguments 写回原 tool_call，合成参数
                        // （{operation,path}）会让真实调用丢字段（如 file_operation 丢 content）
                        Map<String, Object> extra = new LinkedHashMap<>();
                        extra.put(AI_P_APPROVAL_FORCE, true);
                        extra.put(AI_P_APPROVAL_RULEID, "path_access");
                        extra.put("operation", op);
                        extra.put("description", "访问工作目录之外的文件/目录需要审批: "
                                + outsideText + " (工具: " + approvalToolName + ")");

                        putLog("Path guard NEED_APPROVAL: tool=" + approvalToolName
                                + " paths=" + outsideText + " op=" + op, LogLevel.INFO);
                        TLMsg pathApproval = checkApprovalGate(
                                task.toolCallId, task.args, "path_access",
                                String.valueOf(msg.getSystemParam(AI_P_SESSIONID, "default")),
                                String.valueOf(msg.getSystemParam("userId", "default")),
                                String.valueOf(msg.getSystemParam(AI_P_ROUNDID, "")),
                                String.valueOf(msg.getSystemParam("rootSessionId",
                                        String.valueOf(msg.getSystemParam(AI_P_SESSIONID, "default")))),
                                extra);
                        if (blockedByApproval(state, task, idx, pathApproval)) return null;
                    } finally {
                        state.approvalWaiters.decrementAndGet();
                    }
                }
            }

            // ==== 网络守卫（enforce 模式）：声明了 networkArgs 的工具按统一 SSRF 策略兜底 ====
            // M-C4：框架层统一做字面 + DNS 解析后检查（不再依赖各工具自觉做 Dns 守卫）；默认严格模式
            // （私网/环回也拒绝），内网工具可配 toolPolicyAllowPrivateNetwork=true 放宽私网仍拒元数据段。
            if (policyEnforce && policy.classified && !policy.networkArgs.isEmpty()) {
                for (String netKey : policy.networkArgs) {
                    Object nv = task.args == null ? null : task.args.get(netKey);
                    if (!(nv instanceof String)) continue;
                    String nvRaw = ((String) nv).trim();
                    if (nvRaw.isEmpty()) continue;
                    String netErr = TLSsrfPolicy.checkUrlResolved(nvRaw, toolPolicyAllowPrivateNetwork);
                    if (netErr != null) {
                        putLog("Tool policy network DENY: tool=" + approvalToolName + " " + netErr, LogLevel.INFO);
                        finishTask(state, task, idx,
                                new ToolResult(task.toolCallId, "⚠️ 网络访问被拒绝：" + netErr, "error", "网络策略拒绝"),
                                TOOL_STATUS_ERROR, 0L, "网络策略拒绝");
                        return null;
                    }
                }
            }

            // ==== 未声明策略 + 敏感参数（enforce 模式）：默认走审批（policy_unclassified）====
            if (policyEnforce && !policy.classified) {
                List<String> sus = sensitiveArgKeys(task.args);
                if (!sus.isEmpty()) {
                    if (preApprovedPolicy) {
                        putLog("Policy approval bypassed (pre-approved resume, origin=policy_unclassified): "
                                + approvalToolName + " toolCallId=" + task.toolCallId, LogLevel.INFO);
                    } else {
                        state.approvalWaiters.incrementAndGet();
                        try {
                            Map<String, Object> extra = new LinkedHashMap<>();
                            extra.put(AI_P_APPROVAL_FORCE, true);
                            // ruleId 按工具成键（policy_unclassified:<tool>）：授权"本会话免审"不跨工具
                            // 放行（固定 ruleId + operation=* + matchesGrant 不比较 toolName 会跨工具超发）
                            extra.put(AI_P_APPROVAL_RULEID, "policy_unclassified:" + approvalToolName);
                            extra.put("operation", "*");
                            extra.put("description", "工具未声明策略且含敏感参数 " + sus
                                    + "，执行需要审批: " + approvalToolName);
                            putLog("Tool policy NEED_APPROVAL (unclassified): tool=" + approvalToolName
                                    + " args=" + sus, LogLevel.INFO);
                            // toolName 传真实工具名（不是占位串）：审批记录校验/恢复靠它匹配
                            TLMsg polApproval = checkApprovalGate(
                                    task.toolCallId, task.args, approvalToolName,
                                    String.valueOf(msg.getSystemParam(AI_P_SESSIONID, "default")),
                                    String.valueOf(msg.getSystemParam("userId", "default")),
                                    String.valueOf(msg.getSystemParam(AI_P_ROUNDID, "")),
                                    String.valueOf(msg.getSystemParam("rootSessionId",
                                            String.valueOf(msg.getSystemParam(AI_P_SESSIONID, "default")))),
                                    extra);
                            if (blockedByApproval(state, task, idx, polApproval)) return null;
                        } finally {
                            state.approvalWaiters.decrementAndGet();
                        }
                    }
                }
            }

            TLMsg approvalResult = null;
            if (!preApprovedStatic) {
                Map<String, Object> approvalExtra = null;
                if (task.requiresApproval) {
                    approvalExtra = new LinkedHashMap<>();
                    approvalExtra.put(AI_P_APPROVAL_FORCE, true);
                    approvalExtra.put(AI_P_APPROVAL_RULEID,
                            task.approvalRuleId != null && !task.approvalRuleId.isEmpty()
                                    ? task.approvalRuleId : approvalToolName);
                    approvalExtra.put("operation", "*");
                    approvalExtra.put("description",
                            task.approvalDescription != null && !task.approvalDescription.isEmpty()
                                    ? task.approvalDescription : "工具执行需要审批: " + approvalToolName);
                }
                state.approvalWaiters.incrementAndGet();
                try {
                    approvalResult = checkApprovalGate(task.toolCallId, task.args, approvalToolName,
                            String.valueOf(msg.getSystemParam(AI_P_SESSIONID, "default")),
                            String.valueOf(msg.getSystemParam("userId", "default")),
                            String.valueOf(msg.getSystemParam(AI_P_ROUNDID, "")),
                            String.valueOf(msg.getSystemParam("rootSessionId",
                                    String.valueOf(msg.getSystemParam(AI_P_SESSIONID, "default")))),
                            approvalExtra);
                } finally {
                    state.approvalWaiters.decrementAndGet();
                }
            } else {
                putLog("Static approval bypassed (pre-approved resume, origin="
                        + (approvalOrigin.isEmpty() ? "legacy/empty" : approvalOrigin) + "): "
                        + approvalToolName + " toolCallId=" + task.toolCallId, LogLevel.INFO);
            }
            if (blockedByApproval(state, task, idx, approvalResult)) return null;

            if (task.module == null) {
                finishTask(state, task, idx,
                        new ToolResult(task.toolCallId,
                                "Internal error: no module for " + task.moduleName),
                        TOOL_STATUS_ERROR, 0L, "无执行模块");
                return null;
            }

            String functionName = task.moduleName;
            String toolName = MCP_CALLTOOL.equals(task.action) && task.nativeName != null
                    ? task.nativeName : functionName;
            putLog(">>> [Function] " + functionName + " → " + task.module.getName(), LogLevel.DEBUG);

            // ==== 副作用幂等（2026-12-28）：workflow 节点/Agent 组重跑重放 ====
            // 同 scope + function + args 的写类调用：上次已成功 → 直接返回缓存结果；正在执行 → 拒绝重复。
            if (idempotencyEnabled) {
                String idemKey = computeIdempotencyKey(task, msg);
                if (idemKey != null) {
                    TLToolIdempotencyStore idemStore = getIdempotencyStore();
                    TLToolIdempotencyStore.BeginResult ib =
                            idemStore.begin(idemKey, approvalToolName, idempotencyTtlMs);
                    if (ib.status == TLToolIdempotencyStore.BeginStatus.REPLAY) {
                        putLog("<<< [Function] " + approvalToolName
                                + " 幂等重放（相同调用已成功执行过，返回缓存结果）", LogLevel.INFO);
                        ToolResult replayed = restoreToolResult(ib.payload, task.toolCallId, ib.output);
                        finishTask(state, task, idx, replayed,
                                TOOL_STATUS_DONE, 0L, "幂等重放");
                        return null;
                    }
                    if (ib.status == TLToolIdempotencyStore.BeginStatus.IN_PROGRESS) {
                        String detail = ib.output != null && !ib.output.isEmpty()
                                ? ib.output : "相同操作正在执行中，已拒绝重复执行: " + approvalToolName;
                        putLog("<<< [Function] " + approvalToolName
                                + " 幂等冲突（相同调用正在执行，拒绝重复执行）", LogLevel.WARN);
                        finishTask(state, task, idx,
                                new ToolResult(task.toolCallId,
                                        "[重复调用] " + detail,
                                        "error", "幂等冲突"),
                                TOOL_STATUS_ERROR, 0L, "幂等冲突");
                        return null;
                    }
                    task.idempotencyKey = idemKey;
                    task.idempotencyToken = ib.token;
                }
            }

            // ==== 真正开始执行：先发 starting ====
            startTs = System.currentTimeMillis();
            started = true;
            notifyProgress(state, task, idx, TOOL_STATUS_STARTING, 0L, "");

            TLMsg execMsg = createMsg();
            execMsg.setAction(task.action);
            execMsg.setParam(AI_P_TOOLNAME, toolName);
            if (MCP_CALLTOOL.equals(task.action)) {
                execMsg.setParam(AI_P_TOOLARGUMENTS, task.args);
            }
            execMsg.setParam(AI_P_SKILLINPUT, task.args).setParam(AI_P_TOOLID, task.toolCallId);
            for (Map.Entry<String, Object> entry : task.args.entrySet()) {
                execMsg.setParam(entry.getKey(), entry.getValue());
            }
            Object toolUserId = msg.getSystemParam("userId", null);
            if (toolUserId != null) execMsg.setSystemParam("userId", toolUserId);
            Object parentSidObj = msg.getSystemParam(AI_P_SESSIONID, "default");
            String parentSid = String.valueOf(parentSidObj);
            String toolSid = parentSid;
            // sessionScope=isolated：业务 Agent 使用内部派生会话（rootSessionId 仍为人类会话），
            // 其 checkpoint/断点/审批记录不与对话 Agent 的人类会话冲突
            if ("isolated".equals(task.sessionScope) && !TLAiAgentParamString.isInternalSessionId(parentSid)) {
                toolSid = INTERNAL_SESSION_PREFIX + parentSid;
            }
            execMsg.setSystemParam(AI_P_SESSIONID, toolSid);
            execMsg.setSystemParam("rootSessionId", msg.getSystemParam("rootSessionId", parentSid));
            execMsg.setSystemParam(AI_P_ROUNDID, msg.getSystemParam(AI_P_ROUNDID, ""));
            // 嵌套 agent 工具共享幂等 scope（子 Agent 作为工具时按同一 scope 重放/防重）
            Object execIdemScope = msg.getSystemParam(AI_P_IDEMPOTENCY_SCOPE, null);
            if (execIdemScope != null) execMsg.setSystemParam(AI_P_IDEMPOTENCY_SCOPE, execIdemScope);
            // 递归动态编排上下文：嵌套深度/父计划链接透传给技能（dynamic_agent 递归分解守卫与计划归属）
            for (String k : DYNAMIC_CTX_SYS_KEYS) {
                Object v = msg.getSystemParam(k, null);
                if (v != null) execMsg.setSystemParam(k, v);
            }
            for (String k : REPORT_CTX_SYS_KEYS) {
                Object v = msg.getSystemParam(k, null);
                if (v != null) execMsg.setSystemParam(k, v);
            }
            // 调用方 Agent 名：共享黑板等技能用于记录 producer（身份只信 systemArgs）
            if (state.agentName != null && !state.agentName.isEmpty())
                execMsg.setSystemParam(AI_P_AGENTNAME, state.agentName);
            // agent 类型工具：把入参包成标准输入信封（task 指令 + data/artifacts 载荷 + meta）
            if ("agent".equals(task.type)) {
                Map<String, Object> agentInput = buildAgentInputForToolTask(task, msg);
                if (agentInput != null) execMsg.setParam(AI_P_AGENTINPUT, agentInput);
                // 审批恢复：把"已批准"系统参数透传给 agent 工具（嵌套 pending 断点由子 Agent 自己加载恢复）
                Object apprDec = msg.getSystemParam(AI_P_APPROVAL_DECISION, null);
                if (apprDec != null) {
                    execMsg.setSystemParam(AI_P_APPROVAL_DECISION, apprDec);
                    Object origin = msg.getSystemParam(AI_P_APPROVAL_ORIGIN, null);
                    if (origin != null) execMsg.setSystemParam(AI_P_APPROVAL_ORIGIN, origin);
                }
            }

            healthExecutionStarted = true;
            TLMsg result = putMsg(task.module, execMsg);
            long elapsed = System.currentTimeMillis() - startTs;

            // 工具线程被中断时，若工具已正常返回成功结果（RESULT=true），不得把成功结果
            // 丢弃成 [超时] 占位（文件已写/请求已发却被模型当失败重做）。仅在无成功结果时
            // 按中断/超时收口；成功结果保留后中断标志仍原样保留，由轮次取消逻辑决定终态。
            if (Thread.currentThread().isInterrupted()
                    && (result == null || !result.parseBoolean(RESULT, false))) {
                Thread.currentThread().interrupt();
                healthTransportFailure = true;
                String st = state.aborted ? TOOL_STATUS_ABORTED : TOOL_STATUS_TIMEOUT;
                finishTask(state, task, idx,
                        new ToolResult(task.toolCallId,
                                "[超时] " + task.moduleName + " 执行超时", "timeout", "执行超时"),
                        st, elapsed, state.aborted ? "已中断" : "执行超时");
                return null;
            }
            if (Thread.currentThread().isInterrupted())
                Thread.currentThread().interrupt();   // 恢复中断标志，结果仍按成功继续收口
            // parseBoolean 兼容 Boolean 与 String（Mock/外部技能可能传 "true"）
            if (result != null && result.parseBoolean(TASKTIMEOUT, false)) {
                healthTransportFailure = true;
                String st = state.aborted ? TOOL_STATUS_ABORTED : TOOL_STATUS_TIMEOUT;
                finishTask(state, task, idx,
                        new ToolResult(task.toolCallId,
                                "[超时] " + task.moduleName + " 执行超时", "timeout", "执行超时"),
                        st, elapsed, state.aborted ? "已中断" : "执行超时");
                return null;
            }

            if (result == null) {
                // 目标模块无响应（崩溃/超时/不可达）不能记成 "done"：LLM 会以为操作成功
                healthTransportFailure = true;
                String target = task.moduleName != null && !task.moduleName.isEmpty()
                        ? task.moduleName : task.module.getName();
                String noResp = "[无响应] " + target + " 未返回结果（模块可能崩溃/不可用）";
                putLog("<<< [Function] " + functionName + " 无响应: " + target, LogLevel.ERROR);
                finishTask(state, task, idx,
                        new ToolResult(task.toolCallId, noResp, "error", "no response"),
                        TOOL_STATUS_ERROR, elapsed, "工具模块无响应");
                return null;
            }

            // Agent 类型工具（type=agent）：返回必须是标准信封；执行器只校验/透传，
            // 不转换也不从旧字段合成兜底；不合规则判定该 Agent 执行失败。
            if ("agent".equals(task.type)) {
                finishAgentToolResult(state, task, idx, result, elapsed);
                return null;
            }

            String output;
            if (result.containsParam(AI_P_SKILLOUTPUT)) {
                output = result.getStringParam(AI_P_SKILLOUTPUT, "");
            } else {
                output = result.getStringParam(AI_P_RESPONSE, "");
            }
            if (output.isEmpty()) output = TLMsgUtils.msgToSimpleStr(result);

            if (result != null && result.parseBoolean("rejected", false)) {
                String reason = result.getStringParam("rejectReason", "用户拒绝");
                putLog("<<< [Function] " + functionName + " 返回: REJECTED (" + reason + ")", LogLevel.WARN);
                finishTask(state, task, idx,
                        new ToolResult(task.toolCallId, output, "rejected", reason),
                        TOOL_STATUS_REJECTED, elapsed, reason);
                return null;
            }
            // 结构化结果契约：业务失败（RESULT=false）不再记为 done。LLM 看到的文本照旧，
            // 但 ToolResult.finalStatus/errorCode 如实标记，供编排/排障/trace 识别；
            // 业务失败不是传输级故障，不参与工具健康度熔断计数。
            if (!TLResultContract.succeeded(result)) {
                String code = TLResultContract.errorCode(result, ERRORCODE_TOOL);
                ToolResult tr = new ToolResult(task.toolCallId, output);
                tr.errorCode = code;
                putLog("<<< [Function] " + functionName + " 返回失败: " + code, LogLevel.WARN);
                finishTask(state, task, idx, tr, TOOL_STATUS_ERROR, elapsed, "工具返回失败");
                return null;
            }
            boolean finalResult = result != null
                    && result.parseBoolean(AI_P_FINALANSWER, false);

            OutputCheck check = validateToolOutput(state, task, result);
            if (check != null && !check.valid) {
                String reason = check.reason != null && !check.reason.isEmpty()
                        ? check.reason : "未知原因";
                String failure = "输出校验失败：" + reason
                        + (check.retryable
                            ? "（可修正后重试）"
                            : "（不可重试；请检查输入或实现，不要用相同参数重试）");
                putLog("<<< [Function] " + functionName + " 输出校验失败: " + reason, LogLevel.WARN);
                // final 也要校验：失败时仍按直出短路，把明确错误作为终答给用户，不再调 LLM
                ToolResult tr = finalResult
                        ? new ToolResult(task.toolCallId, failure, "final", null)
                        : new ToolResult(task.toolCallId, failure);
                finishTask(state, task, idx, tr, TOOL_STATUS_ERROR, elapsed, "输出校验失败");
                return null;
            }
            if (check != null && check.correctedOutput != null
                    && !check.correctedOutput.isEmpty()) {
                output = check.correctedOutput;
                putLog("<<< [Function] " + functionName + " 输出已被校验器修正", LogLevel.WARN);
            }

            if (finalResult) {
                putLog("<<< [Function] " + functionName + " 返回: FINAL(直出)", LogLevel.DEBUG);
                ToolResult finalTr = new ToolResult(task.toolCallId, output, "final", null);
                copyStructuredFileReport(result, finalTr);
                copyAsyncFields(result, finalTr);
                finishTask(state, task, idx, finalTr, TOOL_STATUS_DONE, elapsed, "");
                return null;
            }

            putLog("<<< [Function] " + functionName + " 返回 (前200字): "
                    + (output.length() > 200 ? output.substring(0, 200) : output), LogLevel.DEBUG);
            ToolResult okResult = new ToolResult(task.toolCallId, output);
            copyStructuredFileReport(result, okResult);
            copyAsyncFields(result, okResult);
            // 图级 HITL：工作流暂停等待人工批准——保留标记，Agent 本轮立即收口，禁止模型重试
            String pausedNode = result.getStringParam("pausedNode", null);
            if (pausedNode != null && !pausedNode.isEmpty()) {
                okResult.pausedNode = pausedNode;
                okResult.pauseReason = result.getStringParam("pauseReason", "");
            }
            finishTask(state, task, idx, okResult, TOOL_STATUS_DONE, elapsed, "");
        } catch (Exception e) {
            boolean isTimeout = Thread.currentThread().isInterrupted()
                    || e instanceof InterruptedException
                    || e.getClass().getName().contains("Interrupted");
            long elapsed = System.currentTimeMillis() - startTs;
            if (isTimeout) {
                Thread.currentThread().interrupt();
                healthTransportFailure = true;
                putLog("Tool execution timeout: " + task.moduleName, LogLevel.WARN);
                String st = state.aborted ? TOOL_STATUS_ABORTED : TOOL_STATUS_TIMEOUT;
                finishTask(state, task, idx,
                        new ToolResult(task.toolCallId,
                                "[超时] " + task.moduleName + " 执行超时", "timeout", "执行超时"),
                        st, elapsed, state.aborted ? "已中断" : "执行超时");
            } else {
                healthTransportFailure = true;
                putLog("Tool execution error: " + task.moduleName + " -> " + e.toString(), LogLevel.ERROR);
                finishTask(state, task, idx,
                        new ToolResult(task.toolCallId,
                                "Error executing " + task.moduleName + ": " + e.getMessage()),
                        TOOL_STATUS_ERROR, elapsed, e.getMessage());
            }
        } finally {
            // 健康度记账：只在真正执行过且非用户/批次中断时计数；
            // 审批拦截、预校验、模块缺失等未执行路径只释放半开探针。
            if (health != null) {
                if (healthExecutionStarted && !state.aborted) {
                    if (healthTransportFailure) {
                        if (health.recordFailure(healthFailureThreshold, healthCooldownMs)) {
                            putLog("Tool circuit OPEN: " + healthToolKey
                                    + " (cooldown " + healthCooldownMs + "ms)", LogLevel.WARN);
                        }
                    } else if (health.recordSuccess()) {
                        putLog("Tool circuit CLOSED: " + healthToolKey, LogLevel.INFO);
                    }
                } else if (healthProbe) {
                    health.releaseProbe();
                }
            }
            if (started && !state.results.containsKey(idx)) {
                notifyProgress(state, task, idx,
                        state.aborted ? TOOL_STATUS_ABORTED : TOOL_STATUS_ERROR,
                        System.currentTimeMillis() - startTs,
                        state.aborted ? "已中断" : "执行异常结束");
            }
            state.latch.countDown();
        }
        return null;
    }

    // ======================== Agent 边界：标准信封校验/透传 ========================

    /** agent 类型工具入参 → 标准输入信封（task 指令 + content/data/artifacts 载荷 + meta）。 */
    private Map<String, Object> buildAgentInputForToolTask(ToolTask task, TLMsg msg) {
        if (task == null || task.args == null) return null;
        Object t = task.args.get("task");
        String taskText = t == null ? "" : String.valueOf(t);
        boolean hasPayload = task.args.containsKey("data") || task.args.containsKey("artifacts")
                || task.args.containsKey("content");
        if (taskText.isEmpty() && !hasPayload) return null;
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put(TLAgentInput.M_FROM, TLAgentInput.FROM_AGENT);
        Object an = msg != null ? msg.getSystemParam(AI_P_AGENTNAME, null) : null;
        if (an != null && !String.valueOf(an).isEmpty())
            meta.put(TLAgentInput.M_FROM_AGENT, String.valueOf(an));
        Object uid = msg != null ? msg.getSystemParam("userId", null) : null;
        if (uid != null) meta.put(TLAgentInput.M_USERID, String.valueOf(uid));
        Object sid = msg != null ? msg.getSystemParam(AI_P_SESSIONID, null) : null;
        if (sid != null) meta.put(TLAgentInput.M_SESSIONID, String.valueOf(sid));
        Object rid = msg != null ? msg.getSystemParam(AI_P_ROUNDID, null) : null;
        if (rid != null) meta.put(TLAgentInput.M_ROUNDID, String.valueOf(rid));
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put(TLAgentInput.F_SCHEMA_VERSION, TLAgentInput.SCHEMA_VERSION);
        raw.put(TLAgentInput.F_TASK, taskText);
        if (task.args.containsKey("content") && task.args.get("content") != null)
            raw.put(TLAgentInput.F_CONTENT, task.args.get("content"));
        if (task.args.containsKey("data") && task.args.get("data") != null)
            raw.put(TLAgentInput.F_DATA, task.args.get("data"));
        if (task.args.containsKey("artifacts") && task.args.get("artifacts") != null) {
            Object rawArts = task.args.get("artifacts");
            List<Map<String, Object>> conv = toInputArtifacts(rawArts);
            // 非数组原样传下去，让 Agent 侧校验拒绝（invalid_agent_input），不静默丢弃
            raw.put(TLAgentInput.F_ARTIFACTS, conv != null ? conv : rawArts);
        }
        raw.put(TLAgentInput.F_META, meta);
        return raw;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> toInputArtifacts(Object raw) {
        if (!(raw instanceof List)) return null;
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : (List<?>) raw) {
            if (o instanceof String) {
                String p = (String) o;
                if (p.isEmpty()) continue;
                Map<String, Object> a = TLAgentResult.artifact(p, TLAgentInput.OP_INPUT);
                a.put(TLAgentResult.A_OP, TLAgentInput.OP_INPUT);
                out.add(a);
            } else if (o instanceof Map) {
                out.add(new LinkedHashMap<>((Map<String, Object>) o));
            }
        }
        return out;
    }

    /**
     * agent 类型工具结果收口：只校验/透传标准信封，不转换不兜底合成。
     * 非法/缺失信封 → 判定该 Agent 执行失败（errorCode=invalid_agent_result）。
     */
    @SuppressWarnings("unchecked")
    private void finishAgentToolResult(ExecutionState state, ToolTask task, int idx,
                                       TLMsg result, long elapsed) {
        String functionName = task.functionName != null && !task.functionName.isEmpty()
                ? task.functionName : task.moduleName;
        Object envObj = result == null ? null : result.getParam(AI_P_AGENTRESULT);
        Map<String, Object> env = envObj instanceof Map ? (Map<String, Object>) envObj : null;
        List<String> errors = new ArrayList<>();
        if (env == null) errors.add("missing agentResult envelope");
        else if (!TLAgentResult.validate(env, errors)) { /* errors 已收集 */ }
        if (!errors.isEmpty()) {
            String detail = String.join("; ", errors);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("agent", functionName == null ? "" : functionName);
            meta.put("legacyStatus", "failed");
            Map<String, Object> failEnv = TLAgentResult.build(TLAgentResult.STATUS_FAILED,
                    "Agent 结果不符合标准信封：" + detail, null, null, null,
                    TLAgentResult.error(ERRORCODE_INVALID_AGENT_RESULT, detail, false), meta, null);
            ToolResult tr = new ToolResult(task.toolCallId, TLAgentResult.toJson(failEnv));
            tr.envelope = failEnv;
            tr.errorCode = ERRORCODE_INVALID_AGENT_RESULT;
            putLog("<<< [Function] " + functionName + " 返回非标准信封: " + detail, LogLevel.WARN);
            finishTask(state, task, idx, tr, TOOL_STATUS_ERROR, elapsed, "Agent 结果不符合标准信封");
            return;
        }
        String status = TLAgentResult.str(env.get(TLAgentResult.F_STATUS));
        Map<String, Object> meta = TLAgentResult.asMap(env.get(TLAgentResult.F_META));
        Map<String, Object> error = TLAgentResult.asMap(env.get(TLAgentResult.F_ERROR));
        boolean direct = meta != null && Boolean.TRUE.equals(meta.get("directAnswer"));
        String llmView = TLAgentResult.toJson(TLAgentResult.toLlmView(env));
        ToolResult tr = new ToolResult(task.toolCallId, llmView);
        tr.envelope = env;
        // artifacts → files / deletedFiles（供父级文件归集/下载框）
        Object artsObj = env.get(TLAgentResult.F_ARTIFACTS);
        if (artsObj instanceof List) {
            for (Object o : (List<?>) artsObj) {
                Map<String, Object> a = TLAgentResult.asMap(o);
                if (a == null) continue;
                String path = TLAgentResult.str(a.get(TLAgentResult.A_PATH));
                if (path.isEmpty()) continue;
                if (TLAgentResult.OP_DELETED.equals(TLAgentResult.str(a.get(TLAgentResult.A_OP)))) {
                    if (tr.deletedFiles == null) tr.deletedFiles = new ArrayList<>();
                    tr.deletedFiles.add(path);
                } else {
                    if (tr.files == null) tr.files = new ArrayList<>();
                    tr.files.add(path);
                }
            }
        }
        String pausedNode = result.getStringParam("pausedNode", null);
        Map<String, Object> data = TLAgentResult.asMap(env.get(TLAgentResult.F_DATA));
        if ((pausedNode == null || pausedNode.isEmpty()) && data != null)
            pausedNode = TLAgentResult.strOrNull(data.get("pausedNode"));
        if (pausedNode != null && !pausedNode.isEmpty()) {
            tr.pausedNode = pausedNode;
            String pauseReason = result.getStringParam("pauseReason", "");
            if (pauseReason.isEmpty() && data != null)
                pauseReason = TLAgentResult.str(data.get("pauseReason"));
            tr.pauseReason = pauseReason;
            finishTask(state, task, idx, tr, TOOL_STATUS_DONE, elapsed, "");
            return;
        }
        if (TLAgentResult.STATUS_COMPLETED.equals(status)
                || TLAgentResult.STATUS_PARTIAL.equals(status)
                || TLAgentResult.STATUS_SKIPPED.equals(status)) {
            if (direct) {
                tr.state = "final";
                String content = TLAgentResult.strOrNull(env.get(TLAgentResult.F_CONTENT));
                if (content == null) content = TLAgentResult.str(env.get(TLAgentResult.F_SUMMARY));
                tr.output = content;
            }
            String st = TLAgentResult.STATUS_SKIPPED.equals(status)
                    ? TOOL_STATUS_SKIPPED : TOOL_STATUS_DONE;
            finishTask(state, task, idx, tr, st, elapsed, "");
            return;
        }
        if (TLAgentResult.STATUS_INPUT_REQUIRED.equals(status)) {
            tr.state = "clarified";
            Object q = data != null ? data.get("question") : null;
            String question = q != null && !String.valueOf(q).isEmpty() ? String.valueOf(q)
                    : TLAgentResult.str(env.get(TLAgentResult.F_SUMMARY));
            tr.stateExtra = question;
            // 父级的澄清收口会把 tr.output 当终答展示（ChatTurn execClarified 的 finalResponse）：
            // 用可读的问题文本，不把 LLM-view JSON 甩给用户（信封仍完整保存在 tr.envelope）。
            if (question != null && !question.isEmpty()) tr.output = question;
            finishTask(state, task, idx, tr, TOOL_STATUS_CLARIFIED, elapsed, "");
            return;
        }
        if (TLAgentResult.STATUS_PENDING_APPROVAL.equals(status)) {
            tr.state = "pending";
            tr.approvalId = findApprovalId(env);
            finishTask(state, task, idx, tr, TOOL_STATUS_PENDING, elapsed, "等待审批");
            return;
        }
        if (TLAgentResult.STATUS_REJECTED.equals(status)) {
            tr.state = "rejected";
            tr.stateExtra = error != null
                    ? TLAgentResult.str(error.get(TLAgentResult.E_MESSAGE))
                    : TLAgentResult.str(env.get(TLAgentResult.F_SUMMARY));
            finishTask(state, task, idx, tr, TOOL_STATUS_REJECTED, elapsed, tr.stateExtra);
            return;
        }
        // failed / timeout / canceled
        String code = error != null ? TLAgentResult.str(error.get(TLAgentResult.E_CODE)) : "";
        if (code.isEmpty()) {
            code = TLAgentResult.STATUS_TIMEOUT.equals(status) ? TLAgentResult.ERR_TIMEOUT
                    : TLAgentResult.STATUS_CANCELED.equals(status) ? "canceled" : ERRORCODE_AGENT;
        }
        tr.errorCode = code;
        String st = TLAgentResult.STATUS_TIMEOUT.equals(status) ? TOOL_STATUS_TIMEOUT : TOOL_STATUS_ERROR;
        putLog("<<< [Function] " + functionName + " 返回 (" + status + ") code=" + code,
                LogLevel.WARN);
        finishTask(state, task, idx, tr, st, elapsed, "Agent 返回 " + status);
    }

    private static String findApprovalId(Map<String, Object> env) {
        Map<String, Object> data = TLAgentResult.asMap(env.get(TLAgentResult.F_DATA));
        if (data != null) {
            Object v = data.get(AI_P_APPROVAL_ID);
            if (v != null && !String.valueOf(v).isEmpty()) return String.valueOf(v);
        }
        Map<String, Object> meta = TLAgentResult.asMap(env.get(TLAgentResult.F_META));
        if (meta != null) {
            Object v = meta.get(AI_P_APPROVAL_ID);
            if (v != null && !String.valueOf(v).isEmpty()) return String.valueOf(v);
        }
        return "";
    }

    // ======================== 审批门禁 ========================

    /**
     * 审批门禁：在执行工具前发送审批请求到审批模块。
     * @return null = 放行；非 null = 被拦截（pending/rejected）
     *
     * <p>安全默认（fail-closed）：未配置审批模块（功能未启用）→ 放行；
     * 配置了但模块解析不到 / 无应答 / 抛异常 → 一律拒绝执行，不放行——否则审批形同虚设。
     */
    private TLMsg checkApprovalGate(String toolCallId, Map<String, Object> toolArgs,
                                     String toolName, String sessionId, String userId, String roundId,
                                     String rootSessionId, Map<String, Object> extraParams) {
        if (approvalModule == null && approvalModuleName != null && !approvalModuleName.isEmpty()) {
            // 模块创建（getModule 触发构造/init）本身可能抛异常——与请求/putMsg 一样按 fail-closed
            // 收口，否则异常逃到 doToolExec 外层 catch，会变成不具 rejected 形状的通用执行错误
            try {
                synchronized (this) {
                    if (approvalModule == null) {
                        Object m = moduleFactory != null ? moduleFactory.getModule(approvalModuleName) : null;
                        if (m == null && modules != null) m = modules.get(approvalModuleName);
                        if (m instanceof IObject) {
                            approvalModule = (IObject) m;
                            putLog("Approval module resolved: " + approvalModuleName, LogLevel.INFO);
                        } else {
                            // 配置了审批却解析不到模块：拒绝执行（fail-closed）。
                            // 原实现是"置 approvalModuleName=null 并放行"——审批静默失效，比报错危险。
                            // 不置 null（保留名字，模块稍后就绪时下次调用可自愈重试）。
                            putLog("Approval module not found: " + approvalModuleName + " → 拒绝执行（安全默认）", LogLevel.ERROR);
                            return buildApprovalUnavailable("审批服务不可用（模块 " + approvalModuleName + " 未找到）（非用户拒绝，可稍后重试）");
                        }
                    }
                }
            } catch (Exception e) {
                putLog("Approval module resolve error: " + e + " → 拒绝执行（安全默认）", LogLevel.ERROR);
                return buildApprovalUnavailable("审批服务不可用（非用户拒绝，可稍后重试）");
            }
        }
        if (approvalModule == null) return null;   // 未配置审批模块 = 功能未启用（与"配置了但不可用"区分）

        try {
            TLMsg req = createMsg().setAction(APPROVAL_REQUEST)
                    .setParam("toolName", toolName)
                    .setParam("toolArgs", toolArgs != null
                            ? new LinkedHashMap<>(toolArgs) : new LinkedHashMap<>())
                    .setSystemParam(AI_P_SESSIONID, sessionId)
                    .setSystemParam("userId", userId)
                    .setParam("toolCallId", toolCallId)
                    .setSystemParam(AI_P_ROUNDID, roundId)
                    .setSystemParam("rootSessionId", rootSessionId);
            if (extraParams != null) {
                for (Map.Entry<String, Object> e : extraParams.entrySet())
                    req.setParam(e.getKey(), e.getValue());
            }
            TLMsg result = putMsg(approvalModule, req);

            if (result == null) {
                putLog("Approval gate no response → 拒绝执行（安全默认）", LogLevel.ERROR);
                return buildApprovalUnavailable("审批服务无应答（非用户拒绝，可稍后重试）");
            }
            String state = result.getStringParam(AI_P_APPROVAL_STATE, "");
            if ("approved".equals(state)) return null;
            return result;
        } catch (Exception e) {
            putLog("checkApprovalGate error: " + e.toString() + " → 拒绝执行（安全默认）", LogLevel.ERROR);
            return buildApprovalUnavailable("审批门禁异常（非用户拒绝，可稍后重试）");
        }
    }

    /** 复制子 agent/工具返回的结构化文件报告（files/deletedFiles）到 ToolResult */
    @SuppressWarnings("unchecked")
    private static void copyStructuredFileReport(TLMsg result, ToolResult tr) {
        if (result == null || tr == null) return;
        Object f = result.getParam(AI_P_TURN_FILES);
        if (f instanceof List) {
            List<String> out = new ArrayList<>();
            for (Object o : (List<?>) f) if (o != null) out.add(String.valueOf(o));
            tr.files = out;
        }
        Object d = result.getParam(AI_P_TURN_DELETED_FILES);
        if (d instanceof List) {
            List<String> out = new ArrayList<>();
            for (Object o : (List<?>) d) if (o != null) out.add(String.valueOf(o));
            tr.deletedFiles = out;
        }
    }

    /**
     * 复制异步工具契约字段：技能结果里的 {@code asyncHandle}（非空=后台仍在执行）与可选
     * {@code asyncCancelAction}（取消动作名，默认 cancelAsync）透传到 {@code ToolResult}。
     */
    private static void copyAsyncFields(TLMsg result, ToolResult tr) {
        if (result == null || tr == null) return;
        String h = result.getStringParam("asyncHandle", null);
        if (h != null && !h.trim().isEmpty()) {
            tr.asyncHandle = h.trim();
            String ca = result.getStringParam("asyncCancelAction", null);
            if (ca != null && !ca.trim().isEmpty()) tr.asyncCancelAction = ca.trim();
        }
    }

    /** file_operation/word 的操作归类：read / write / delete */
    private static String pathOperation(ToolTask task) {
        String fn = task.functionName == null ? "" : task.functionName;
        Map<String, Object> args = task.args == null ? Collections.emptyMap() : task.args;
        if ("file_operation".equals(fn)) {
            Object op = args.get("operation");
            String s = op == null ? "read" : String.valueOf(op).toLowerCase();
            switch (s) {
                case "read": case "list": case "exists": case "search": case "glob":
                    return "read";
                case "delete":
                    return "delete";
                default:
                    return "write";
            }
        }
        if ("word".equals(fn)) {
            Object action = args.get("action");
            String s = action == null ? "" : String.valueOf(action).toLowerCase();
            switch (s) {
                case "read": case "outline": case "tables": case "info":
                    return "read";
                default:
                    return "write";
            }
        }
        return "write";
    }

    /** 审批拦截结果统一收口：路径审批与静态审批共用 */
    private boolean blockedByApproval(ExecutionState st, ToolTask task, int idx, TLMsg approvalResult) {
        if (approvalResult == null) return false;
        String approvalState = approvalResult.getStringParam(AI_P_APPROVAL_STATE, "");
        ToolResult tr = new ToolResult(task.toolCallId,
                approvalResult.getStringParam(AI_P_SKILLOUTPUT, ""));
        tr.state = approvalState;
        if ("rejected".equals(approvalState))
            tr.stateExtra = approvalResult.getStringParam(AI_P_APPROVAL_REJECTREASON, "用户拒绝");
        if ("pending".equals(approvalState))
            tr.approvalId = approvalResult.getStringParam(AI_P_APPROVAL_ID, "");
        String status = "pending".equals(approvalState) ? TOOL_STATUS_PENDING
                : ("rejected".equals(approvalState) ? TOOL_STATUS_REJECTED : TOOL_STATUS_ERROR);
        String text = "pending".equals(approvalState) ? "等待审批"
                : ("rejected".equals(approvalState) ? tr.stateExtra : approvalState);
        finishTask(st, task, idx, tr, status, 0L, text);
        return true;
    }

    /** 审批不可用时的 fail-closed 结果：工具不执行，但状态必须是 UNAVAILABLE 而不是 REJECTED——
     *  后者会让上层把系统故障当成"用户拒绝，不要重试"写进 history，永久放弃本可重试的调用 */
    private TLMsg buildApprovalUnavailable(String reason) {
        return createMsg().setParam(RESULT, false)
                .setParam(AI_P_APPROVAL_STATE, TLApprovalRequest.UNAVAILABLE)
                .setParam(AI_P_APPROVAL_REJECTREASON, reason)
                .setParam(AI_P_SKILLOUTPUT, "⚠️ 操作未执行：" + reason
                        + "（审批服务不可用，不是用户拒绝，可稍后重试）");
    }

    // ======================== 全链追踪打点 ========================

    /** 发 recordStage 给监控模块（未配监控时静默忽略，IGNOREMODULEISNULL） */
    private void traceStage(String agentName, String sessionId, String rootSessionId, String roundId,
                            String stage, String detail, long durationMs) {
        try {
            TLMsg traceMsg = createMsg().setAction("recordStage")
                    .setParam("agentName", agentName)
                    .setParam(AI_P_SESSIONID, sessionId)
                    .setParam("rootSessionId", rootSessionId)
                    .setParam(AI_P_ROUNDID, roundId)
                    .setParam("stage", stage)
                    .setParam("detail", TLAgentMonitor.sanitizeDetail(detail))
                    .setParam("durationMs", durationMs);
            traceMsg.setSystemParam(IGNOREMODULEISNULL, true);
            putMsg(M_AGENTMONITOR, traceMsg);
        } catch (Exception ignored) {}
    }

    // ======================== 残留状态清理 ========================

    /**
     * 防御性清理：扫描并移除超时的孤儿 ExecutionState。
     * 在每次 executeTools 前调用，确保即使 finally 因极端情况未执行也不会永久泄漏。
     */
    private void cleanupStaleStates() {
        if (staleStateTimeoutMs <= 0) return; // 未配置则不启用
        long now = System.currentTimeMillis();
        List<String> stale = new ArrayList<>();
        for (Map.Entry<String, ExecutionState> entry : states.entrySet()) {
            ExecutionState s = entry.getValue();
            if (now - s.createdAt > staleStateTimeoutMs) {
                // 调用线程仍活着 = 正在合法等待本次执行，不是孤儿。长工具/委派子 agent 没有
                // 框架内的时长上限（executionTimeoutMs=0 时本就不限时），按年龄强杀会误中断
                // 正在正常工作的一轮（2026-10-22 codingAgent 委派 601s 被误杀事故）。
                // 真要限制单次工具时长，配 executionTimeoutMs，而不是靠残留清理。
                if (s.callerThread != null && s.callerThread.isAlive()) continue;
                // 有人正等人工审批：审批等待是设计语义内的合法长跑（approvalTimeoutMs=0 可无限），
                // 按超龄强杀会把"一直等"变成 600 秒后"审批被中断"（与 2026-10-14 修复同一故障类）
                if (s.approvalWaiters.get() > 0) continue;
                stale.add(entry.getKey());
            }
        }
        for (String id : stale) {
            ExecutionState s = states.remove(id);
            if (s != null) {
                s.aborted = true;
                s.abortReason = "staleStateCleanup(age=" + ((now - s.createdAt) / 1000) + "s)";
                while (s.latch.getCount() > 0) s.latch.countDown();
                for (ThreadTask t : s.activeTasks) { t.cancelTask(); t.interrupt(); }
                putLog("Cleaned up stale ExecutionState: " + id + " (age="
                        + ((now - s.createdAt) / 1000) + "s)", LogLevel.WARN);
            }
        }
    }

    // ======================== 取消 ========================

    /**
     * 取消指定 session 的所有进行中工具执行。
     */
    private TLMsg cancelSession(Object fromWho, TLMsg msg) {
        // H-65：与 TODOOLEXECUTE（executeTools）同口径取 sessionId（systemArgs 优先，args 兜底）——
        // 上游以 systemParam 传 sessionId 时旧实现恒匹配 "default"，会话取消全部失效
        String sid = TLMsgUtils.getSystemParamNonEmpty(msg, AI_P_SESSIONID, null);
        if (sid == null || sid.isEmpty()) sid = msg.getStringParam(AI_P_SESSIONID, "default");
        int cancelled = 0;
        // 用副本迭代，避免在遍历中 remove 的并发问题
        List<String> toRemove = new ArrayList<>();
        for (Map.Entry<String, ExecutionState> entry : states.entrySet()) {
            ExecutionState state = entry.getValue();
            if (sid.equals(state.sessionId)) {
                state.aborted = true;
                state.abortReason = "sessionCancel";
                while (state.latch.getCount() > 0) state.latch.countDown();
                for (ThreadTask t : state.activeTasks) { t.cancelTask(); t.interrupt(); }
                toRemove.add(entry.getKey());
                cancelled++;
            }
        }
        for (String id : toRemove) states.remove(id);
        if (cancelled > 0) {
            putLog("cancelSession: cancelled " + cancelled + " execution(s) for sessionId=" + sid,
                    LogLevel.INFO);
        }
        return createMsg().setParam(RESULT, true).setParam("cancelled", cancelled);
    }
}
