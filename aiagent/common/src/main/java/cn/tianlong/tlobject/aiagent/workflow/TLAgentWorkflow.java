package cn.tianlong.tlobject.aiagent.workflow;

import cn.tianlong.tlobject.aiagent.IAgentCapable;
import cn.tianlong.tlobject.aiagent.IUserDataPurgeable;
import cn.tianlong.tlobject.aiagent.TLAgentReport;
import cn.tianlong.tlobject.aiagent.TLAgentResult;
import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.aiagent.TLResultContract;
import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLModuleConfig;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.db.TLDatabase;
import cn.tianlong.tlobject.modules.LogLevel;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParser;
import org.xmlpull.v1.XmlPullParser;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Agent 工作流编排模块——用 DAG 描述多 Agent 协作流程。
 *
 * 支持节点类型：
 * - agent:     调用指定 Agent/Skill
 * - condition: 条件分支（表达式求值）
 * - join:      汇聚等待（多上游合并）
 * - fanout:    扇出（一份输入 → 多下游并行）
 * - approval:  人工审批控制节点（暂停/批准/拒绝，不调 LLM）
 *
 * 配置方式：
 * 1. XML 配置文件（{name}_config.xml）：图定义在顶层 &lt;workflow&gt;；
 *    合并/审批控制节点在 &lt;modules&gt; 用 mergeNode/approvalNode 声明
 * 2. 编程式：doWorkflow msg 中传入 nodes + edges 参数动态构建
 * 3. 表达式式：msg 参数 expression 或 &lt;workflow&gt;&lt;expression value="..."/&gt;，
 *    经 {@link TLWorkflowExprParser} 编译成 DAG（如 "A && B -> C"、"if(c) X else Y"）
 *
 * 节点/边来源优先级：msg.expression &gt; msg.nodes/edges &gt; workflow expression &gt; workflow nodes/edges
 *
 * 与 TLAgentGroup 互补：Group 是"一个团队"，Workflow 是"一条流水线"。
 * 流水线的每个工位可以是 Agent，也可以是 Group（对 Workflow 透明）。
 *
 * @author tianlong
 * @since 2026/7/26
 */
public class TLAgentWorkflow extends TLBaseModule
        implements TLAiAgentParamString, TLWorkflowEngine.NodeRunner, IAgentCapable,
        IUserDataPurgeable {

    /** 工作流控制参数：只作用于引擎，透传给节点 agent 会把调度配置当业务参数 */
    private static final Set<String> WORKFLOW_CONTROL_PARAMS = Set.of(
            "timeout", "onTimeout", "onFailure", "maxRetries", "fallbackNodeId");

    /** 静态配置的节点（XML 解析） */
    private Map<String, TLWorkflowNode> configuredNodes = new LinkedHashMap<>();

    /** 静态配置的边（XML 解析） */
    private List<TLWorkflowEdge> configuredEdges = new ArrayList<>();

    /** XML &lt;param name="expression"/&gt; 编译缓存（null = 未配置） */
    private Map<String, TLWorkflowNode> xmlExprNodes;
    private List<TLWorkflowEdge> xmlExprEdges;

    /** 最大并行节点数 */
    private int maxParallel = 5;

    /** 动态节点线程池隔离（dynamic_agent 递归防嵌套饥饿）：偶数层 planDepth 用 nodeThreadPool、
     *  奇数层用 nodeThreadPoolOdd（空=默认池）；仅当工厂存在该线程池模块时生效。 */
    private String nodeThreadPool = "";
    private String nodeThreadPoolOdd = "";
    private final java.util.Set<String> missingPoolWarned = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** 工作流总超时（毫秒，0=不限制） */
    private long workflowTimeout;

    /** 工作流描述（作为子agent时返回给master） */
    private String description;

    /** 直出选项：作为工具被调用时，结果不需上游 LLM 再加工，原样直达最终用户（配置 directOutput，默认 false） */
    private boolean directOutput = false;

    /**
     * 节点级进度是否发布到 msgBus（配置 progressToBus，默认 true）。
     * 纯旁路：没有 UI 订阅时 msgBus 直接丢弃，不影响执行；需要静默时配 false。
     */
    private boolean progressToBus = true;

    /** 工作流控制节点模块（配置声明，宿主标成 JOIN/APPROVAL，永不执行 Agent） */
    static final String MERGE_NODE_ALIAS = "mergeNode";
    static final String APPROVAL_NODE_ALIAS = "approvalNode";
    static final String MERGE_NODE_CLASS_SUFFIX = "TLWorkflowMergeNode";
    static final String APPROVAL_NODE_CLASS_SUFFIX = "TLWorkflowApprovalNode";

    /** <modules> 中 mergeNode 模块：节点 id → 字段 → 策略 */
    private Map<String, Map<String, TLStateReducer>> moduleMergeReducers = new LinkedHashMap<>();
    /** <modules> 中 approvalNode 模块：节点 id → 非框架属性（message 等） */
    private Map<String, Map<String, String>> moduleApprovalParams = new LinkedHashMap<>();
    /** <workflow><expression value="..."/> 原文（启动期编译） */
    private String workflowExpression;
    private boolean legacyConfigDetected;
    private boolean expressionCompileFailed;

    // ======================== Checkpoint（图级断点恢复） ========================

    public static final String WORKFLOW_RESUME = "workflowResume";
    /** 审批节点：显式批准（有工具等待者 → 交付续跑结果；无等待者 → 同步恢复） */
    public static final String WORKFLOW_APPROVE = "workflowApprove";
    /** 审批节点：拒绝（不推进、不标失败；run 保持 INTERRUPTED，可再次批准） */
    public static final String WORKFLOW_REJECT = "workflowReject";
    public static final String WORKFLOW_TRACE = "workflowTrace";
    public static final String WORKFLOW_LISTRUNS = "workflowListRuns";
    public static final String WORKFLOW_ABORT = "workflowAbort";
    /** 会话断点恢复联动：按轮次查 run（含原始 toolId/skillInput/callerAgent 解码） */
    public static final String WORKFLOW_FINDRUNS = "workflowFindRuns";
    /** 从最新快照重建产出（COMPLETED 崩溃窗口用，不重跑） */
    public static final String WORKFLOW_OUTCOME = "workflowOutcome";
    /** 从指定 seq 的快照分叉出新 run（P3 Fork） */
    public static final String WORKFLOW_FORK = "workflowFork";
    /** 单 run 轻量信息（按 threadId 精确查，不做列表截断）：sessionId/rootSessionId/status/workflowName。
     *  2026-12-31 审计 N3：删会话守卫此前用 workflowListRuns limit=200 扫描，老 run 漏登记。 */
    public static final String WORKFLOW_RUNINFO = "workflowRunInfo";
    public static final String P_WORKFLOW_THREADID = "workflowThreadId";

    /**
     * checkpoint 开关（配置 checkpointEnabled，默认 true；显式 false 可关闭）。
     * 显式关闭时引擎无 sink、行为与改造前**完全一致**（零回归）；
     * 默认开启但数据库表不可用时自动降级为不启用（WARN，不阻断业务）。
     */
    protected boolean checkpointEnabled = true;

    /** 暂停态（INTERRUPTED）的恢复 TTL，毫秒（配置 checkpointTtlMs，默认 24h）。 */
    protected long checkpointTtlMs = 86_400_000L;
    /** 启动清扫开关（配置 sweepStaleRunsOnStart，默认 true=单实例前提；多实例共享检查点库设为 false） */
    protected boolean sweepStaleRunsOnStart = true;

    /** 审批节点暂停原因 */
    public static final String PAUSE_APPROVAL_REQUIRED = "APPROVAL_REQUIRED";

    /**
     * 可选：本次运行额外的节点状态回调（编程式/技能调用，如 dynamic_agent 异步投递需要把节点
     * 结束事件转成异步事件）。值为 {@link TLWorkflowEngine.NodeProgressListener} 实例，仅进程内
     * 消息参数使用——不进入 checkpoint 序列化、不传给节点。
     */
    public static final String P_NODE_STATUS_HOOK = "_nodeStatusHook";
    /** 工具路径等待审批的上限，毫秒（配置 approvalWaitMs；0=有接收者时一直等） */
    protected long approvalWaitMs = 0L;

    /** 工具调用内的审批等待者：threadId → waiter（approve/reject 唤醒并把续跑结果交回工具线程） */
    private final Map<String, ApprovalWaiter> approvalWaiters = new ConcurrentHashMap<>();

    /** 审批决策互斥（2026-12-31 审计1231-3 C）：approve 的 CAS 抢占（+rejected 前置检查）、
     *  reject/abort 的状态检查与唤醒 waiter 在同一锁内完成——否则 reject 先看到 INTERRUPTED、
     *  approve 随后 CAS RUNNING 并交付结果时，迟到的 rejected 会把已批准结果翻成"用户拒绝"。 */
    private final Object approvalDecisionLock = new Object();

    /** 节点线程异常回调动作（ThreadTask 的 exceptionMsg 发给本模块） */
    static final String NODE_ERROR_ACTION = "_workflowNodeError";

    /**
     * 节点异常原因（nodeId → 异常文本）：节点线程抛异常时 ThreadTask 只会把异常交给
     * exceptionMsg，任务结果是 null；由 NodeTaskAdapter.getResult 在无结果时补成失败结果，
     * 否则引擎只看到空结果——FAILED:fail 无原因、下游也收不到"失败占位"。
     */
    private final Map<String, String> nodeErrors = new ConcurrentHashMap<>();
    /** nodeErrors 条目上限（2026-12-31 审计1231-3 F）：节点超时/取消后迟到的异常回调其 errToken
     *  再也不会被 getResult 消费，无界累积 → 超限按任意旧条目淘汰（正常在途节点远小于此值）。 */
    private static final int NODE_ERRORS_MAX = 2048;

    /** 节点线程异常回调（ThreadTask.exceptionMsg）：记录原因，供 getResult 补全失败结果。
     *  优先按每次节点调用的唯一 errToken 记录（per-run：同 nid 并发多 run 不会串/残留）。 */
    TLMsg handleNodeException(TLMsg msg) {
        String token = msg != null ? msg.getStringParam("errToken", "") : "";
        String nid = msg != null ? msg.getStringParam("nodeId", "") : "";
        String key = (token != null && !token.isEmpty()) ? token : nid;
        Object ex = msg != null ? msg.getParam("exception") : null;
        if (key != null && !key.isEmpty()) {
            nodeErrors.put(key, ex == null ? "unknown" : String.valueOf(ex));
            while (nodeErrors.size() > NODE_ERRORS_MAX) {
                String victim = null;
                for (String k : nodeErrors.keySet()) {
                    if (!k.equals(key)) { victim = k; break; }
                }
                if (victim == null) break;
                nodeErrors.remove(victim);
            }
        }
        return createMsg().setParam(RESULT, true);
    }

    /** 任务无结果但有异常记录 → 返回带原因与占位正文的失败结果；否则原样返回（包级可见供自测）。
     *  errKey：runAgentNode 传入的唯一 errToken（旧调用/自测可传 nodeId）。 */
    TLMsg nodeResultOrError(TLMsg taskResult, String errKey) {
        if (taskResult != null || errKey == null) return taskResult;
        String error = nodeErrors.remove(errKey);
        if (error == null) return null;
        return createMsg().setParam(RESULT, false)
                .setParam(AI_P_RESPONSE, "（节点异常：" + error + "）")
                .setParam("aiResponse", "（节点异常：" + error + "）");
    }

    private static final class ApprovalWaiter {
        final String nodeId;
        final java.util.concurrent.CountDownLatch latch =
                new java.util.concurrent.CountDownLatch(1);
        volatile boolean rejected;
        /** workflowApprove 同步续跑后的结果（工具线程据此继续/收尾） */
        volatile TLMsg result;

        ApprovalWaiter(String nodeId) { this.nodeId = nodeId; }
    }

    private static final Gson CHECKPOINT_GSON = new GsonBuilder().disableHtmlEscaping().create();

    private volatile WorkflowCheckpointStore checkpointStore;
    private volatile boolean checkpointStoreInitFailed;

    /** 进程内 resume 防并发（同一 threadId 只允许一个恢复在跑；双击/多标签兜底） */
    private final java.util.Set<String> resumingThreadIds = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public TLAgentWorkflow() { super(); }
    public TLAgentWorkflow(String name) { super(name); }
    public TLAgentWorkflow(String name, TLObjectFactory factory) { super(name, factory); }

    @Override
    protected TLMsg destroy(Object fromWho, TLMsg msg) {
        // 模块卸载/热重载：唤醒工具路径的审批等待者（按拒绝收口），避免线程永久挂起
        for (ApprovalWaiter waiter : approvalWaiters.values()) {
            waiter.rejected = true;
            waiter.latch.countDown();
        }
        approvalWaiters.clear();
        return super.destroy(fromWho, msg);
    }

    @Override
    protected Object setConfig() {
        myConfig config = new myConfig(configFile, moduleFactory.getConfigDir());
        mconfig = config;
        super.setConfig();
        return config;
    }

    /** 工厂 commonParams 中的控制中心名；未配置为 null（启动时解析一次） */
    private String controlCenterName;

    // 包级只读探针（自测检查解析/控制模块应用；不改变运行语义）
    Map<String, TLWorkflowNode> exprNodesView() { return xmlExprNodes; }
    List<TLWorkflowEdge> exprEdgesView() { return xmlExprEdges; }
    Map<String, Map<String, TLStateReducer>> moduleMergeReducersView() {
        return moduleMergeReducers;
    }
    Map<String, Map<String, String>> moduleApprovalParamsView() {
        return moduleApprovalParams;
    }
    boolean legacyConfigDetectedView() { return legacyConfigDetected; }
    void initNodeModulesForTest() { initNodeModules(); }
    void initExprNodeModulesForTest() { initExprNodeModules(); }

    @Override
    protected void setModuleParams() {
        boolean legacyParams = false;
        if (params != null) {
            controlCenterName = getParamNonEmpty(CONTROLCENTER_NAME);
            if (params.get("maxParallel") != null) {
                try { maxParallel = Integer.parseInt(params.get("maxParallel")); }
                catch (NumberFormatException ignored) {}
            }
            nodeThreadPool = getParamNonEmpty("nodeThreadPool", nodeThreadPool);
            nodeThreadPoolOdd = getParamNonEmpty("nodeThreadPoolOdd", nodeThreadPoolOdd);
            if (params.get("workflowTimeout") != null) {
                try { workflowTimeout = Long.parseLong(params.get("workflowTimeout")); }
                catch (NumberFormatException ignored) {}
            }
            description = getParamNonEmpty("description", description);
            if (params.get("directOutput") != null) {
                directOutput = "true".equals(params.get("directOutput"));
            }
            if (params.get("progressToBus") != null) {
                progressToBus = "true".equals(params.get("progressToBus"));
            }
            if (params.get("checkpointEnabled") != null) {
                checkpointEnabled = "true".equals(params.get("checkpointEnabled"));
            }
            if (params.get("checkpointTtlMs") != null) {
                try { checkpointTtlMs = Long.parseLong(params.get("checkpointTtlMs").trim()); }
                catch (NumberFormatException ignored) {}
            }
            // 多实例共享检查点库时设 false：启动清扫按"本进程启动前的 RUNNING"启发式会误杀
            // 其它实例上的活运行（低频快照的长节点），与其 CAS 目标矛盾
            if (params.get("sweepStaleRunsOnStart") != null)
                sweepStaleRunsOnStart = "true".equalsIgnoreCase(params.get("sweepStaleRunsOnStart").trim());
            if (params.get("approvalWaitMs") != null) {
                try { approvalWaitMs = Long.parseLong(params.get("approvalWaitMs").trim()); }
                catch (NumberFormatException ignored) {}
            }
            // 旧写法：<params><expression> / <merge.xxx> 已迁移到 <workflow>/<modules>
            if (params.containsKey("expression")) {
                putLog("Workflow [" + name + "] <params><expression> 已废弃，请使用"
                        + " <workflow><expression value=\"...\"/>；本次已忽略", LogLevel.WARN);
                legacyParams = true;
            }
            for (String key : params.keySet()) {
                if (key != null && key.startsWith(TLWorkflowNode.MERGE_KEY_PREFIX)) {
                    putLog("Workflow [" + name + "] <params> 中的 " + key
                            + " 已废弃，请改为 <modules> 中 mergeNode 模块的"
                            + " mergeFields 属性；本次已忽略", LogLevel.WARN);
                    legacyParams = true;
                }
            }
        }
        // 每次重算派生状态（reload/setParam 可重入，不能残留旧图/旧策略）
        configuredNodes = new LinkedHashMap<>();
        configuredEdges = new ArrayList<>();
        xmlExprNodes = null;
        xmlExprEdges = null;
        workflowExpression = null;
        moduleMergeReducers = new LinkedHashMap<>();
        moduleApprovalParams = new LinkedHashMap<>();
        legacyConfigDetected = legacyParams;
        expressionCompileFailed = false;

        myConfig cfg = mconfig instanceof myConfig ? (myConfig) mconfig : null;
        if (cfg != null) {
            configuredNodes = cfg.getNodes();
            configuredEdges = cfg.getEdges();
            workflowExpression = cfg.getExpression();
            legacyConfigDetected = legacyConfigDetected || cfg.hasLegacyConfig();
            collectControlModules(cfg.getModulesClass());
        }

        // 启动期编译 <workflow><expression>（params 块外，允许无 <params> 段）
        if (workflowExpression != null && !workflowExpression.trim().isEmpty()) {
            try {
                TLWorkflowExprParser.Compiled compiled =
                        TLWorkflowExprParser.compile(workflowExpression.trim());
                xmlExprNodes = compiled.nodes;
                xmlExprEdges = compiled.edges;
                applyControlModules(xmlExprNodes, compiled.namedByUser, true);
                putLog("Workflow [" + name + "] expression compiled: "
                        + workflowExpression, LogLevel.DEBUG);
            } catch (RuntimeException e) {
                expressionCompileFailed = true;
                putLog("Workflow [" + name + "] expression parse failed: " + e.getMessage()
                        + " (fallback to <workflow><nodes>/<edges>)", LogLevel.ERROR);
            }
            if (!configuredNodes.isEmpty() && xmlExprNodes != null) {
                putLog("Workflow [" + name + "] <workflow> 同时配置 expression 与"
                        + " nodes/edges，按 expression 执行", LogLevel.WARN);
            }
        }

        if (!configuredNodes.isEmpty()) {
            applyControlModules(configuredNodes, java.util.Collections.emptySet(), true);
            putLog("Workflow [" + name + "] loaded: " + configuredNodes.size()
                    + " nodes, " + configuredEdges.size() + " edges", LogLevel.DEBUG);
        }
    }

    /** <modules> 中框架保留属性：不并入审批节点 params */
    private static final java.util.Set<String> MODULE_RESERVED_KEYS = java.util.Set.of(
            "name", "classfile", "sameClassAs", "configfile", "singleton",
            "onFactory", "toModule");

    /**
     * 从 &lt;modules&gt; 收集控制节点模块：
     * mergeNode（或 classfile 以 TLWorkflowMergeNode 结尾）→ JOIN + mergeFields；
     * approvalNode（或 classfile 以 TLWorkflowApprovalNode 结尾）→ APPROVAL + message 等。
     */
    private void collectControlModules(Map<String, ? extends Map<String, String>> modules) {
        if (modules == null || modules.isEmpty()) return;
        for (Map.Entry<String, ? extends Map<String, String>> e : modules.entrySet()) {
            String id = e.getKey();
            Map<String, String> attrs = e.getValue();
            if (id == null || attrs == null) continue;
            String same = attrs.get("sameClassAs");
            String classfile = attrs.get("classfile");
            boolean merge = MERGE_NODE_ALIAS.equals(same)
                    || (classfile != null && classfile.endsWith("." + MERGE_NODE_CLASS_SUFFIX));
            boolean approval = APPROVAL_NODE_ALIAS.equals(same) || isApprovalNodeClass(classfile);
            if (!merge && !approval) continue;
            if (merge && approval) {
                putLog("Workflow [" + name + "] module " + id
                        + " 同时像 mergeNode/approvalNode，按 approvalNode 处理", LogLevel.WARN);
                merge = false;
            }
            if (merge) {
                moduleMergeReducers.put(id,
                        parseMergeFields(id, attrs.get("mergeFields")));
            } else {
                Map<String, String> params = new LinkedHashMap<>();
                for (Map.Entry<String, String> a : attrs.entrySet()) {
                    if (a.getKey() == null || MODULE_RESERVED_KEYS.contains(a.getKey())) continue;
                    if (a.getValue() != null) params.put(a.getKey(), a.getValue());
                }
                moduleApprovalParams.put(id, params);
            }
        }
    }

    /** 审批模块允许继承定制：classfile 必须可赋值给 TLWorkflowApprovalNode。 */
    private boolean isApprovalNodeClass(String classfile) {
        if (classfile == null || classfile.trim().isEmpty()) return false;
        try {
            Class<?> cls = Class.forName(classfile.trim(), false, getClass().getClassLoader());
            return TLWorkflowApprovalNode.class.isAssignableFrom(cls);
        } catch (Throwable t) {
            boolean suffix = classfile.endsWith("." + APPROVAL_NODE_CLASS_SUFFIX);
            if (!suffix) {
                putLog("Workflow [" + name + "] approval classfile 无法加载或不是"
                        + " TLWorkflowApprovalNode 子类: " + classfile, LogLevel.WARN);
            }
            return suffix;
        }
    }

    /** 解析 mergeNode 模块的 {@code mergeFields="字段:策略, 字段:策略"}。 */
    private Map<String, TLStateReducer> parseMergeFields(String pointId, String spec) {
        Map<String, TLStateReducer> reducers = new LinkedHashMap<>();
        if (spec == null || spec.trim().isEmpty()) return reducers;
        for (String pair : spec.split(",")) {
            int colon = pair.indexOf(':');
            if (colon <= 0) {
                if (!pair.trim().isEmpty()) {
                    putLog("Workflow [" + name + "] mergeNode " + pointId
                            + " 的 mergeFields 格式应为 <字段>:<策略>，忽略: "
                            + pair.trim(), LogLevel.WARN);
                }
                continue;
            }
            putMergeField(reducers, pointId,
                    pair.substring(0, colon).trim(), pair.substring(colon + 1).trim());
        }
        return reducers;
    }

    /** 单个字段策略校验 + 解析（mergeNode.mergeFields 与动态 JOIN 共用）。 */
    private void putMergeField(Map<String, TLStateReducer> reducers, String pointId,
                               String field, String strategy) {
        if (field.isEmpty() || strategy.isEmpty()) {
            putLog("Workflow [" + name + "] mergeNode " + pointId
                    + " 字段/策略为空，忽略", LogLevel.WARN);
            return;
        }
        if ("aiResponse".equals(field)) {
            putLog("Workflow [" + name + "] mergeNode " + pointId + " 字段 'aiResponse'"
                    + " 是节点正文（由 upstreamResponses 收集，字段级策略不生效）；"
                    + "正文投票/择优请用 Agent 组 mode=vote", LogLevel.WARN);
            return;
        }
        if (TLWorkflowEngine.RESERVED_MERGE_FIELDS.contains(field)) {
            putLog("Workflow [" + name + "] mergeNode " + pointId + " 字段 '" + field
                    + "' 由框架独占（正文收集逻辑覆盖），配置无效已忽略", LogLevel.WARN);
            return;
        }
        TLStateReducer reducer = resolveReducer(strategy);
        if (reducer == null) {
            putLog("Workflow [" + name + "] mergeNode " + pointId + " 字段 '" + field
                    + "' 的策略 '" + strategy + "' 未知，回落默认策略。可用内置: "
                    + TLReducers.knownNames() + "，或自定义类的全限定名（须实现 TLStateReducer）",
                    LogLevel.WARN);
            return;
        }
        if (reducers.put(field, reducer) != null) {
            putLog("Workflow [" + name + "] mergeNode " + pointId + " field=" + field
                    + " 重复配置，后者覆盖", LogLevel.WARN);
        }
    }

    /**
     * 解析一个策略配置值：内置策略名，或自定义 Reducer 类的全限定名。
     *
     * <p>区分依据是<b>有没有点号</b>——内置名不含 {@code .}，类名必然含。这样
     * 「把 append 拼成 appendd」仍走内置报错分支并提示可用内置名，不会被误当成类名加载。</p>
     */
    private TLStateReducer resolveReducer(String strategy) {
        TLStateReducer builtin = TLReducers.byName(strategy);
        if (builtin != null) return builtin;
        if (strategy.indexOf('.') > 0) {
            return loadCustomReducer(strategy);
        }
        return null;
    }

    /**
     * 按类名加载自定义 Reducer：须实现 {@link TLStateReducer}、public 且有无参构造。
     * 失败只告警不中断（与其它配置错误一致，由调用方回落默认策略）。
     * 实现须无状态（见接口契约），故各合并点共用一个实例即可。
     */
    private TLStateReducer loadCustomReducer(String className) {
        try {
            Class<?> cls = Class.forName(className, false, getClass().getClassLoader());   // H-8：先类型检查再实例化
            if (!TLStateReducer.class.isAssignableFrom(cls)) {
                putLog("Workflow [" + name + "] 自定义 Reducer " + className
                        + " 未实现 TLStateReducer 接口", LogLevel.WARN);
                return null;
            }
            return (TLStateReducer) cls.getDeclaredConstructor().newInstance();
        } catch (ClassNotFoundException e) {
            putLog("Workflow [" + name + "] 自定义 Reducer 类不存在: " + className, LogLevel.WARN);
        } catch (NoSuchMethodException e) {
            putLog("Workflow [" + name + "] 自定义 Reducer " + className
                    + " 缺少 public 无参构造函数", LogLevel.WARN);
        } catch (ReflectiveOperationException | LinkageError e) {
            putLog("Workflow [" + name + "] 自定义 Reducer " + className
                    + " 实例化失败: " + e, LogLevel.WARN);
        }
        return null;
    }

    /**
     * 把 &lt;modules&gt; 的控制节点声明应用到图：
     * mergeNode → JOIN + fieldReducers；approvalNode → APPROVAL + params。
     * 同时解析静态/动态 JOIN 节点自带的 {@code mergeFields} 属性。
     *
     * @param namedByUser 用户用 {@code as} 显式命名的合并点；没有对应 mergeNode 模块时提示走默认
     * @param warnMissing true=模块声明了但图中没有同名节点时告警（启动期/运行时 expression）
     */
    private void applyControlModules(Map<String, TLWorkflowNode> target,
                                     Set<String> namedByUser, boolean warnMissing) {
        if (target == null) return;
        for (Map.Entry<String, Map<String, TLStateReducer>> e : moduleMergeReducers.entrySet()) {
            TLWorkflowNode node = target.get(e.getKey());
            if (node == null) {
                if (warnMissing) {
                    putLog("Workflow [" + name + "] mergeNode 模块 " + e.getKey()
                            + " 未出现在图中，已忽略", LogLevel.WARN);
                }
                continue;
            }
            node.setType(TLWorkflowNodeType.JOIN);
            node.getFieldReducers().putAll(e.getValue());
        }
        for (Map.Entry<String, Map<String, String>> e : moduleApprovalParams.entrySet()) {
            TLWorkflowNode node = target.get(e.getKey());
            if (node == null) {
                if (warnMissing) {
                    putLog("Workflow [" + name + "] approvalNode 模块 " + e.getKey()
                            + " 未出现在图中，已忽略", LogLevel.WARN);
                }
                continue;
            }
            node.setType(TLWorkflowNodeType.APPROVAL);
            if (e.getValue() != null) node.getParams().putAll(e.getValue());
        }
        // 动态/静态 JOIN 节点自带的 mergeFields（例如 msg.nodes 的属性或 <param>）
        for (TLWorkflowNode node : target.values()) {
            if (node.getType() != TLWorkflowNodeType.JOIN || node.getParams() == null) continue;
            String spec = node.getParams().get("mergeFields");
            if (spec == null || spec.trim().isEmpty()) continue;
            node.getFieldReducers().putAll(parseMergeFields(node.getId(), spec));
        }
        if (namedByUser != null && !namedByUser.isEmpty()) {
            for (String nid : namedByUser) {
                if (!moduleMergeReducers.containsKey(nid)) {
                    putLog("Workflow [" + name + "] as 命名的合并点 " + nid
                            + " 没有对应的 mergeNode 模块，使用默认合并（列表追加/标量覆盖）",
                            LogLevel.WARN);
                }
            }
        }
    }

    @Override
    public void runStartMsg() {
        initNodeModules();
        initExprNodeModules();
        super.runStartMsg();
        if (configuredNodes.isEmpty() && xmlExprNodes == null) {
            if (legacyConfigDetected) {
                putLog("Workflow [" + name + "] 检测到旧版工作流配置（<params><expression> /"
                        + " <merge.*> / 顶层 nodes|edges|approvals），已不再支持；"
                        + "请迁移到 <workflow> 与 <modules>（approvalNode/mergeNode）",
                        LogLevel.ERROR);
            } else {
                putLog("Workflow [" + name + "] has no statically configured nodes, "
                        + "will use dynamic nodes from doWorkflow message", LogLevel.DEBUG);
            }
        }
    }

    /**
     * 初始化阶段创建表达式节点的私有模块实例（与静态节点 initNodeModules 同模式）。
     * 启动期建好处：失败当场报错（fail-fast），执行时直接命中缓存，
     * 避免任务中途才拉起节点（msg 级动态表达式仍在执行期惰性创建，无法预知）。
     */
    private void initExprNodeModules() {
        if (xmlExprNodes == null) return;
        for (TLWorkflowNode node : xmlExprNodes.values()) {
            if (node.getType() != TLWorkflowNodeType.AGENT) continue;
            String nid = node.getId();
            try {
                Object inst = getMyModule(nid);
                if (inst != null) {
                    putLog("Workflow expr node [" + nid + "] initialized", LogLevel.DEBUG);
                } else {
                    putLog("Workflow expr node [" + nid + "] failed to create", LogLevel.ERROR);
                }
            } catch (Exception e) {
                putLog("Workflow expr node [" + nid + "] init error: " + e, LogLevel.ERROR);
            }
        }
    }

    /**
     * 只挂 module= 的节点：显式指定了目标工厂模块，且自身没有 sameClassAs/classfile、
     * 工作流 &lt;modules&gt; 里也没声明同名模块。这类节点直接用工厂模块（单例），
     * 不建私有实例——否则 getMyModule(nid) 会为每个这样的节点尝试创建同名模块并打 ERROR。
     */
    private boolean isModuleOnlyNode(TLWorkflowNode node) {
        String module = node.getModule();
        if (module == null || module.isEmpty()) return false;
        String sameClassAs = node.getSameClassAs();
        if (sameClassAs != null && !sameClassAs.isEmpty()) return false;
        String classfile = node.getClassfile();
        if (classfile != null && !classfile.isEmpty()) return false;
        return modulesClass == null || !modulesClass.containsKey(node.getId());
    }

    /** 初始化阶段创建所有 agent 节点的私有模块实例，失败当场报错 */
    private void initNodeModules() {
        for (TLWorkflowNode node : configuredNodes.values()) {
            if (node.getType() != TLWorkflowNodeType.AGENT) continue;
            String nid = node.getId();
            // module= 节点不需要私有实例：运行时直接投给工厂模块（见 runAgentNode 兜底分支）
            if (isModuleOnlyNode(node)) continue;
            try {
                Object inst = getMyModule(nid);
                if (inst != null) {
                    putLog("Workflow node [" + nid + "] initialized", LogLevel.DEBUG);
                } else {
                    putLog("Workflow node [" + nid + "] failed to create", LogLevel.ERROR);
                }
            } catch (Exception e) {
                putLog("Workflow node [" + nid + "] init error: " + e, LogLevel.ERROR);
            }
        }
    }

    @Override
    protected TLBaseModule init() { return this; }

    /** 本工作流描述；AGENT_GETDESCRIPTION 与列表展示共用同一来源。 */
    public String getAgentDescription() {
        return description != null ? description
                : "Workflow: " + name + " (" + configuredNodes.size() + " nodes, "
                + configuredEdges.size() + " edges)";
    }


    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        switch (msg.getAction()) {
            case WORKFLOW_EXECUTE:
                return doWorkflow(msg);
            case AGENT_CHAT:
                return doWorkflow(msg);
            case SKILL_EXECUTE:
                return doWorkflowAsTool(msg);
            case AGENT_GETDESCRIPTION:
                return createMsg().setParam(RESULT, true)
                        .setParam(AI_P_AGENTDESCRIPTION, getAgentDescription());
            case AGENT_STOPCHAT:
                putLog("Workflow [" + name + "] stop requested", LogLevel.INFO);
                return createMsg().setParam(RESULT, true);
            case AGENT_RELOADAGENT:
                return reloadNodeModule(fromWho, msg);
            case WORKFLOW_RESUME:
                return doWorkflowResume(msg);
            case WORKFLOW_APPROVE:
                return doWorkflowApprove(msg);
            case WORKFLOW_REJECT:
                return doWorkflowReject(msg);
            case WORKFLOW_TRACE:
                return doWorkflowTrace(msg);
            case WORKFLOW_LISTRUNS:
                return doWorkflowListRuns(msg);
            case WORKFLOW_ABORT:
                return doWorkflowAbort(msg);
            case WORKFLOW_FINDRUNS:
                return doWorkflowFindRuns(msg);
            case WORKFLOW_OUTCOME:
                return doWorkflowOutcome(msg);
            case WORKFLOW_FORK:
                return doWorkflowFork(msg);
            case WORKFLOW_RUNINFO:
                return doWorkflowRunInfo(msg);
            case NODE_ERROR_ACTION:
                return handleNodeException(msg);
            default:
                return null;
        }
    }

    /**
     * 重载工作流的私有节点模块（AI_P_AGENTNAME = 节点id/模块名）。
     * 节点模块是 workflow 自身 &lt;modules&gt; 声明的私有实例（与 TLAgentGroup 成员同模式），
     * 重载 = 按 modulesClass 保留的配置重建新实例 → modules 换入 → registry 重注册。
     * 仅支持配置条目齐全的模块节点；msg 级动态节点（无 modulesClass 条目）拒绝。
     */
    protected TLMsg reloadNodeModule(Object fromWho, TLMsg msg) {
        String nid = msg.getStringParam(AI_P_AGENTNAME, "");
        if (nid.isEmpty()) {
            return createMsg().setParam(RESULT, false).setParam("error", "agentName required");
        }
        if (modules.get(nid) == null
                || modulesClass == null || modulesClass.get(nid) == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "node module not found: " + nid);
        }
        try {
            TLBaseModule newModule = (TLBaseModule) getNewModule(nid);
            if (newModule == null) {
                return createMsg().setParam(RESULT, false).setParam("error", "reload failed: " + nid);
            }
            modules.put(nid, newModule);
            // 显式重注册（与 TLAgentGroup.registerToRegistry 同构：key = 模块自身家族名）
            String familyName = newModule.getFamilyName();
            if (familyName != null && !familyName.isEmpty()) {
                if (controlCenterName != null)
                    putMsg(controlCenterName, createMsg().setAction(REGISTRY_REGISTER)
                            .setParam(REGISTRY_P_KEY, familyName)
                            .setParam(MODULENAME, nid)
                            .setParam(INSTANCE, newModule)
                            .setSystemParam(IGNOREMODULEISNULL, true));
            }
            putLog("Workflow node module reloaded: " + nid + " (workflow " + name + ")", LogLevel.DEBUG);
            return createMsg().setParam(RESULT, true).setParam(AI_P_AGENTNAME, nid);
        } catch (Exception e) {
            putLog("Failed to reload workflow node module: " + nid + " error: " + e, LogLevel.ERROR);
            return createMsg().setParam(RESULT, false).setParam("error", "reload failed: " + e);
        }
    }

    /**
     * 执行工作流。
     * 节点和边来源优先级：msg 中动态传入 > XML 静态配置。
     * msg 参数：
     * - workflowInput / userMessage: 初始输入
     * - nodes: Map&lt;String, Map&lt;String, String&gt;&gt;  动态节点（可选，覆盖XML）
     * - edges: List&lt;Map&lt;String, String&gt;&gt;          动态边（可选，覆盖XML）
     */
    /** 作为 function 被调用：执行工作流 → AI_P_SKILLOUTPUT（包级可见供自测） */
    TLMsg doWorkflowAsTool(TLMsg msg) {
        applyToolTask(msg);
        TLMsg result = doWorkflow(msg, true);
        // 审批被拒绝：按工具拒绝语义收口（ChatTurn 走"用户拒绝"分支）
        if (result != null && result.parseBoolean("approvalRejected", false)) {
            String reason = result.getStringParam("approvalRejectReason", "用户拒绝工作流审批");
            TLMsg rej = createMsg().setParam("rejected", true).setParam("rejectReason", reason);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("agent", name);
            meta.put("roundId", String.valueOf(msg.getSystemParam(AI_P_ROUNDID, "")));
            meta.put("sessionId", String.valueOf(msg.getSystemParam(AI_P_SESSIONID, "")));
            rej.setParam(AI_P_AGENTRESULT, TLAgentResult.build(TLAgentResult.STATUS_REJECTED,
                    reason, null, null, null,
                    TLAgentResult.error(TLAgentResult.ERR_REJECTED, reason, false), meta, null));
            return rej;
        }
        String output = result != null ? result.getStringParam(AI_P_RESPONSE, "") : "";
        // 无接收者/超时/中断时仍可能返回 paused partial：保持"非失败"语义并提示面板恢复
        boolean paused = result != null && result.getParam("pausedNode") != null;
        String pauseNote = paused
                ? "\n\n[工作流已暂停在节点 " + result.getParam("pausedNode")
                  + "，等待人工批准；请在「🧩 工作流」面板批准执行，不要重复调用该工作流]"
                : "";
        TLMsg ret = createMsg().setParam(AI_P_SKILLOUTPUT, output + pauseNote);
        if (paused) {
            ret.setParam(RESULT, true);
            ret.setParam("pausedNode", result.getParam("pausedNode"));
            ret.setParam("pauseReason", result.getParam("pauseReason"));
        } else {
            // 结构化结果契约：doWorkflow 的 RESULT 只在全部完成时为 true——
            // 此前无条件写 true，失败工作流在父 agent 侧被当成成功文本。
            TLResultContract.apply(result, ret, ERRORCODE_WORKFLOW);
            if (directOutput) ret.setParam(AI_P_FINALANSWER, true);
        }
        // 标准结果信封（含节点 children/artifacts 聚合、会话 meta、直出标记）
        ret.setParam(AI_P_AGENTRESULT, ensureWorkflowEnvelope(result, msg, paused,
                paused ? String.valueOf(result.getParam("pausedNode")) : null,
                paused ? String.valueOf(result.getParam("pauseReason")) : null, output));
        return ret;
    }

    /**
     * 按"被用户停止的轮次 roundId"续跑本工作流在该轮被中断的 run（resumeStoppedRound 参数）。
     * 校验：caller owner、会话（run.sessionId 非空时须与当前会话一致）、工作流名；fail-closed。
     * <ul>
     *   <li>普通可续状态（INTERRUPTED/TIMEOUT/PARTIAL/FAILED）→ {@code resumeInternal(false)}：
     *       同一 run、快照恢复、已完成节点不重跑；</li>
     *   <li>停在审批节点（快照 reason=APPROVAL_REQUIRED）→ 不自动 passApproval：合成 paused
     *       结果，工具路径按既有等待循环发布审批事件（面板批准后同一 run 继续）；</li>
     *   <li>找不到可续 run → 如实报错（不静默新建 run，避免"继续"被当成重跑）。</li>
     * </ul>
     */
    private TLMsg resumeFromStoppedRound(TLMsg msg, String stoppedRoundId, boolean toolWait) {
        WorkflowCheckpointStore store = getCheckpointStore();
        if (store == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "workflow_resume_unavailable")
                    .setParam(AI_P_RESPONSE, "工作流断点不可用（checkpointEnabled=false 或数据库表缺失），"
                            + "无法继续上次中断的运行；如需重做，请不要带 resumeStoppedRound 重新调用。");
        }
        String owner = stringSystemParam(msg, "userId");
        String sessionId = stringSystemParam(msg, AI_P_SESSIONID);
        String tid = null;
        for (Map<String, Object> row : store.listRunsForRound(owner, stoppedRoundId, 200)) {
            if (!name.equals(rowStr(row, "workflow_name"))) continue;
            String runSid = rowStr(row, "session_id");
            if (!sessionId.isEmpty() && !runSid.isEmpty() && !sessionId.equals(runSid)) continue;
            String st = rowStr(row, "status");
            if ("INTERRUPTED".equals(st) || "TIMEOUT".equals(st)
                    || "PARTIAL".equals(st) || "FAILED".equals(st)) {
                tid = rowStr(row, "thread_id");
                break;
            }
        }
        if (tid == null || tid.isEmpty()) {
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "workflow_resume_not_found")
                    .setParam(AI_P_RESPONSE, "该轮没有本工作流的可续运行（可能已完成/已过期/已放弃）。"
                            + "如需重做，请不要带 resumeStoppedRound 重新调用。");
        }
        TLWorkflowSnapshot snap = store.loadLatestSnapshot(tid);
        if (snap != null && PAUSE_APPROVAL_REQUIRED.equals(snap.reason)) {
            // 停在审批节点：不能自动批准；工具路径交给既有等待循环（发布审批事件，面板批准后续跑）
            TLMsg paused = createMsg().setParam(RESULT, false)
                    .setParam("threadId", tid)
                    .setParam("pausedNode", snap.nodeId == null ? "" : snap.nodeId)
                    .setParam("pauseReason", PAUSE_APPROVAL_REQUIRED)
                    .setParam("partial", true)
                    .setParam(AI_P_RESPONSE, "工作流已暂停在审批节点 " + snap.nodeId
                            + "，等待人工批准；请在「🧩 工作流」面板批准执行。");
            return toolWait ? awaitApprovalsForTool(paused, buildWorkflowInput(msg)) : paused;
        }
        TLMsg resumeMsg = createMsg().setParam(P_WORKFLOW_THREADID, tid);
        copyResumeSystemArgs(msg, resumeMsg);
        TLMsg ret = resumeInternal(resumeMsg, false);
        if (ret != null && toolWait
                && PAUSE_APPROVAL_REQUIRED.equals(ret.getStringParam("pauseReason", ""))) {
            ret = awaitApprovalsForTool(ret, buildWorkflowInput(msg));
        }
        return ret;
    }

    /** 续跑消息沿用调用方的会话/身份 systemArgs（resumeInternal 的属主校验读 userId）。 */
    private static void copyResumeSystemArgs(TLMsg from, TLMsg to) {
        for (String key : new String[]{"userId", AI_P_SESSIONID, "rootSessionId",
                AI_P_ROUNDID, AI_P_AGENTNAME}) {
            Object v = from.getSystemParam(key, null);
            if (v != null && !String.valueOf(v).isEmpty()) to.setSystemParam(key, v);
        }
    }

    /**
     * 工具调用入口：把 SKILLINPUT.task 提为 userMessage。
     * task 缺失/为 null/空串时不落值——否则 {@code String.valueOf(null)} 的字符串 "null"
     * 或空串都会占住 userMessage，把 {@link #AI_P_USERMESSAGE} 兜底挡掉
     *（判存在用 getStringParam().isEmpty()，不能用 containsParam——它只看 key 在不在）。
     */
    @SuppressWarnings("unchecked")
    void applyToolTask(TLMsg msg) {
        Map<String, Object> args = (Map<String, Object>) msg.getParam(AI_P_SKILLINPUT, Map.class);
        Object taskObj = args != null ? args.get("task") : null;
        String task = taskObj != null ? String.valueOf(taskObj) : "";
        if (!task.isEmpty()) msg.setParam("userMessage", task);
        if (msg.getStringParam("userMessage", "").isEmpty()) {
            msg.setParam("userMessage", msg.getStringParam(AI_P_USERMESSAGE, ""));
        }
    }

    /** 包级可见：自测直接驱动（与 buildWorkflowInput 同约定）。 */
    TLMsg doWorkflow(TLMsg msg) {
        return doWorkflow(msg, false);
    }

    /**
     * @param toolWait true=工具调用路径：审批节点暂停时在本次调用内等待 approve/reject，
     *                 批准后继续执行到完成（结果回到原聊天轮）；false=直调/面板路径。
     */
    @SuppressWarnings("unchecked")
    TLMsg doWorkflow(TLMsg msg, boolean toolWait) {
        // 继续被用户停止的工作流：模型带 resumeStoppedRound=<停止轮 roundId> 重新调用本工具时，
        // 找回该轮本工作流的可续 run，用同一 run 从快照续跑（已完成节点不重跑），绝不静默新建。
        String resumeStoppedRound = msg.getStringParam("resumeStoppedRound", "");
        if (!resumeStoppedRound.isEmpty()) {
            return resumeFromStoppedRound(msg, resumeStoppedRound, toolWait);
        }
        // 图来源优先级：msg.expression > msg.nodes/edges > workflow expression > workflow nodes/edges，
        // 按来源整体选取（不再把动态 nodes 与配置 edges 混搭）
        Map<String, TLWorkflowNode> workflowNodes = null;
        List<TLWorkflowEdge> workflowEdges = null;
        Set<String> namedByUser = java.util.Collections.emptySet();
        Object exprParam = msg.getParam("expression");
        boolean runtimeExpr = exprParam instanceof String && !((String) exprParam).trim().isEmpty();
        Object dynamicNodes = msg.getParam("nodes");
        boolean runtimeNodes = dynamicNodes instanceof Map;

        if (runtimeExpr) {
            if (runtimeNodes) {
                putLog("Workflow [" + name + "] msg.expression 与 msg.nodes 同时提供，"
                        + "expression 优先", LogLevel.WARN);
            }
            try {
                TLWorkflowExprParser.Compiled compiled =
                        TLWorkflowExprParser.compile((String) exprParam);
                workflowNodes = compiled.nodes;
                workflowEdges = compiled.edges;
                namedByUser = compiled.namedByUser;
                applyControlModules(workflowNodes, namedByUser, true);
                putLog("Workflow [" + name + "] expression run: "
                        + ((String) exprParam).trim(), LogLevel.DEBUG);
            } catch (RuntimeException e) {
                String msgText = "expression parse failed: " + e.getMessage();
                return createMsg().setParam(RESULT, false)
                        .setParam("error", msgText)
                        .setParam(AI_P_RESPONSE, msgText)
                        .setParam("errorCode", "workflow_config_invalid");
            }
        } else if (runtimeNodes) {
            workflowNodes = parseDynamicNodes((Map<String, Map<String, String>>) dynamicNodes);
            Object dynamicEdges = msg.getParam("edges");
            if (dynamicEdges instanceof List) {
                workflowEdges = parseDynamicEdges((List<Map<String, String>>) dynamicEdges);
            } else {
                workflowEdges = new ArrayList<>();
                putLog("Workflow [" + name + "] msg.nodes 未提供 msg.edges，按无边图执行",
                        LogLevel.WARN);
            }
            applyControlModules(workflowNodes, java.util.Collections.emptySet(), false);
        } else if (xmlExprNodes != null) {
            // M-W1：每次运行用独立节点/边副本——applyControlModules 会就地 setType/putAll，
            // 并发运行共享同一批节点对象会竞态（CME/丢更新）
            workflowNodes = copyNodesForRun(xmlExprNodes);
            workflowEdges = copyEdgesForRun(xmlExprEdges);
        } else if (!configuredNodes.isEmpty()) {
            workflowNodes = copyNodesForRun(configuredNodes);
            workflowEdges = copyEdgesForRun(configuredEdges);
        } else {
            String code = legacyConfigDetected ? "workflow_config_legacy"
                    : expressionCompileFailed ? "workflow_config_invalid"
                    : "workflow_config_empty";
            String msgText = legacyConfigDetected
                    ? "检测到旧版工作流配置（<params><expression>/<merge.*>/顶层 nodes|edges|approvals），"
                      + "已不再支持；请迁移到 <workflow> 与 <modules>"
                    : expressionCompileFailed
                    ? "<workflow><expression> 编译失败且未配置静态图"
                    : "工作流未定义：请在 <workflow> 中配置 <expression> 或 <nodes>/<edges>";
            return createMsg().setParam(RESULT, false)
                    .setParam("error", msgText)
                    .setParam(AI_P_RESPONSE, msgText)
                    .setParam("errorCode", code);
        }
        if (workflowNodes.isEmpty()) {
            String msgText = "工作流图为空：请在 <workflow> 中配置 <expression> 或 <nodes>/<edges>";
            return createMsg().setParam(RESULT, false)
                    .setParam("error", msgText)
                    .setParam(AI_P_RESPONSE, msgText)
                    .setParam("errorCode", "workflow_config_empty");
        }
        // 配置图在启动期已应用；这里再跑一次保证运行时 expression/动态图也拿到控制模块声明
        applyControlModules(workflowNodes, namedByUser, false);

        TLMsg input = buildWorkflowInput(msg);
        // 同一轮已有待批准的 run → 拒绝重复发起（模型把暂停当未完成会重试出第二个 run）
        TLMsg pending = rejectIfPendingApproval(input);
        if (pending != null) return pending;
        if (hasApprovalNode(workflowNodes) && getCheckpointStore() == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "工作流包含审批节点，需要 checkpointEnabled=true（否则审批无法恢复）");
        }
        TLMsg ret = executeWorkflow(workflowNodes, workflowEdges, input, resolveThreadId(msg),
                resolveNodeStatusHook(msg));
        if (ret != null && PAUSE_APPROVAL_REQUIRED.equals(ret.getStringParam("pauseReason", ""))) {
            if (toolWait) {
                ret = awaitApprovalsForTool(ret, input);
            } else {
                publishWorkflowApproval(input, ret, ret.getStringParam("threadId", ""), false);
            }
        }
        return ret;
    }

    /**
     * 工具路径：在本次工具调用内等待审批。有接收者才等（ack），approve 的同步续跑结果
     * 由 waiter 交回；多审批点循环注册/发布。无接收者/超时/中断 → 保持 paused partial。
     */
    private TLMsg awaitApprovalsForTool(TLMsg result, TLMsg input) {
        while (result != null
                && PAUSE_APPROVAL_REQUIRED.equals(result.getStringParam("pauseReason", ""))) {
            String threadId = result.getStringParam("threadId", "");
            String nodeId = result.getStringParam("pausedNode", "");
            if (threadId.isEmpty() || nodeId.isEmpty()) break;
            ApprovalWaiter waiter = new ApprovalWaiter(nodeId);
            ApprovalWaiter prev = approvalWaiters.put(threadId, waiter);
            if (prev != null && prev != waiter) {
                // 同 threadId 已有等待者（重复调用/异常并发）：唤醒旧等待线程（按拒绝收口），
                // 否则旧线程永远挂在 latch 上
                prev.rejected = true;
                prev.latch.countDown();
            }
            boolean ack = publishWorkflowApproval(input, result, threadId, true);
            if (!ack) {                       // 无人在线：不阻塞，保持 partial（面板可稍后再批）
                approvalWaiters.remove(threadId, waiter);
                break;
            }
            boolean decided;
            try {
                if (approvalWaitMs > 0) {
                    decided = waiter.latch.await(approvalWaitMs,
                            java.util.concurrent.TimeUnit.MILLISECONDS);
                } else {
                    waiter.latch.await();     // 0=一直等（stop/中断可退出）
                    decided = true;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                approvalWaiters.remove(threadId, waiter);
                break;
            }
            approvalWaiters.remove(threadId, waiter);
            if (!decided) break;              // 超时
            if (waiter.rejected) {
                return createMsg().setParam(RESULT, false)
                        .setParam("approvalRejected", true)
                        .setParam("approvalRejectReason", "用户拒绝工作流审批")
                        .setParam("threadId", threadId)
                        .setParam("pausedNode", nodeId)
                        .setParam("pauseReason", "APPROVAL_REJECTED")
                        .setParam("message", "paused");
            }
            if (waiter.result != null) result = waiter.result;
        }
        return result;
    }

    /**
     * 同一轮（userId + roundId）已有 INTERRUPTED 的同名工作流 → 说明上次调用正等待人工批准，
     * 拒绝再起新 run；返回 paused 形态（pausedNode=pending-approval），调用链按"暂停"收口。
     */
    private TLMsg rejectIfPendingApproval(TLMsg input) {
        if (!checkpointEnabled) return null;
        String owner = stringSystemParam(input, "userId");
        String roundId = stringSystemParam(input, AI_P_ROUNDID);
        if (owner.isEmpty() || roundId.isEmpty()) return null;
        try {
            WorkflowCheckpointStore store = getCheckpointStore();
            if (store == null) return null;
            for (Map<String, Object> row : store.listRunsForRound(owner, roundId, 50)) {
                if (!name.equals(String.valueOf(row.get("workflow_name")))) continue;
                if (!"INTERRUPTED".equals(String.valueOf(row.get("status")))) continue;
                String tid = String.valueOf(row.get("thread_id"));
                return createMsg().setParam(RESULT, false)
                        .setParam("message", "paused")
                        .setParam(AI_P_RESPONSE, "本轮已有等待人工批准的工作流运行（threadId="
                                + tid + "），请先在工作流审批弹框中批准或拒绝，不要重复发起。")
                        .setParam("pausedNode", "pending-approval")
                        .setParam("pauseReason", "PENDING_APPROVAL")
                        .setParam("existingThreadId", tid);
            }
        } catch (Throwable t) {
            putLog("Workflow [" + name + "] pending approval check failed: " + t, LogLevel.WARN);
        }
        return null;
    }

    /** 图中是否存在审批节点（APPROVAL 必须启用 checkpoint 才能恢复）。 */
    private boolean hasApprovalNode(Map<String, TLWorkflowNode> nodes) {
        for (TLWorkflowNode n : nodes.values()) {
            if (n.getType() == TLWorkflowNodeType.APPROVAL) return true;
        }
        return false;
    }

    /**
     * 图级 HITL 暂停 → msgBus {@code workflowApproval} 事件：
     * WebUI 弹「批准执行/放弃」浮层、控制台打印提示。progressToBus=false 时静默。
     */
    private boolean publishWorkflowApproval(TLMsg input, TLMsg result, String threadId,
                                            boolean waiting) {
        if (!progressToBus || result == null || result.getParam("pausedNode") == null) return false;
        Object bus = getModuleInFactory("msgBus");
        if (!(bus instanceof IObject)) return false;
        String sid = stringSystemParam(input, AI_P_SESSIONID);
        String root = stringSystemParam(input, "rootSessionId");
        String pausedNodeId = String.valueOf(result.getParam("pausedNode"));
        TLMsg evt = createMsg().setAction(WORKFLOW_APPROVAL_TOPIC)
                .setDestination(WORKFLOW_APPROVAL_TOPIC)
                .setParam("source", "workflow")
                .setParam("workflowName", name)
                .setParam("workflowDisplayName", workflowDisplayLabel())
                .setParam("workflowFamilyName", getFamilyName())
                .setParam("threadId", threadId == null ? "" : threadId)
                .setParam("nodeId", pausedNodeId)
                .setParam("nodeDisplayName", resolveNodeDisplayLabel(pausedNodeId, null))
                .setParam("pauseReason", result.getStringParam("pauseReason", ""))
                .setParam("approvalMessage", result.getStringParam("approvalMessage", ""))
                .setParam("waiting", waiting)
                .setParam("sessionId", sid)
                .setParam("rootSessionId", root.isEmpty() ? sid : root)
                .setParam("userId", stringSystemParam(input, "userId"))
                .setParam("roundId", stringSystemParam(input, AI_P_ROUNDID));
        Object approvalContext = result.getParam("approvalContext");
        if (approvalContext instanceof List && !((List<?>) approvalContext).isEmpty()) {
            evt.setParam("approvalContext", approvalContext);
        }
        try {
            // 任一订阅者 ack 即认为"有人能审批"（TLMsgBus：非 null 即 ack）
            return putMsg((IObject) bus, evt) != null;
        } catch (Throwable t) {
            putLog("Workflow [" + name + "] publish approval event failed: " + t, LogLevel.WARN);
            return false;
        }
    }

    /**
     * 构建工作流初始输入：调用方 args + 有效 userMessage + 会话上下文（systemArgs）。
     *
     * <p>顺序是关键：<b>先</b> {@code addArgs}（里面可能带着空 userMessage），<b>再</b>把
     * "userMessage 为空则回落 workflowInput" 算出的有效值写回去。反过来时，
     * {@code getStringParam("userMessage", 默认值)} 遇到"key 存在但值为空"会返回空串
     * （默认值只在 key 缺失时生效），回落值会先被跳过、再被 addArgs 的空串覆盖。</p>
     *
     * <p>包级可见：自测直接验证回落与顺序，不需要起工厂。</p>
     */
    TLMsg buildWorkflowInput(TLMsg msg) {
        TLMsg input = createMsg();
        String userMessage = msg.getStringParam("userMessage", "");
        if (userMessage.isEmpty()) userMessage = msg.getStringParam(WORKFLOW_INPUT, "");
        input.addArgs(msg.getArgs());
        // 节点状态回调只是本进程内部编程式钩子：绝不透传给节点/进 checkpoint
        input.removeParam(P_NODE_STATUS_HOOK);
        if (!userMessage.isEmpty()) input.setParam("userMessage", userMessage);
        // 转发会话上下文（框架系统参数区），保持级联停止、用户数据隔离（与 executeAsTool 同款）
        if (msg.containsSystemParam(AI_P_SESSIONID))
            input.setSystemParam(AI_P_SESSIONID, msg.getSystemParam(AI_P_SESSIONID, ""));
        if (msg.containsSystemParam("rootSessionId"))
            input.setSystemParam("rootSessionId", msg.getSystemParam("rootSessionId", ""));
        if (msg.containsSystemParam("userId"))
            input.setSystemParam("userId", msg.getSystemParam("userId", ""));
        // 全链追踪：上游 roundId 透传——工作流节点的一轮就是上游（控制台）的一轮。
        // 缺了它节点各自生成 roundId，追踪记录会互相清空（截断）
        if (msg.containsSystemParam(AI_P_ROUNDID))
            input.setSystemParam(AI_P_ROUNDID, msg.getSystemParam(AI_P_ROUNDID, ""));
        // 调用方 Agent 身份：会话断点恢复时判断该 run 是否属于当前恢复的 Agent
        // （工作流作为工具调用时 TLToolExecutor 已在工具消息 systemArgs 里注入 agentName）
        if (msg.containsSystemParam(AI_P_AGENTNAME))
            input.setSystemParam(AI_P_AGENTNAME, msg.getSystemParam(AI_P_AGENTNAME, ""));
        // 直接调 WORKFLOW_EXECUTE（不经过 master）时通常只有 sessionId：rootSessionId
        // 回落到它，节点进度才有父会话可路由（UI 按 rootSessionId 兜底）
        if (!input.containsSystemParam("rootSessionId") && input.containsSystemParam(AI_P_SESSIONID))
            input.setSystemParam("rootSessionId", input.getSystemParam(AI_P_SESSIONID, ""));
        // 动态编排：递归深度 + 计划/分组进度元数据（dynamic_agent 层级/嵌套计划，publisher 读 input）
        String[] extraSys = {AI_P_DYNAMIC_DEPTH, AI_P_PLAN_ID, AI_P_PLAN_REVISION,
                AI_P_PLAN_DEPTH, AI_P_PARENT_PLAN_ID, AI_P_PARENT_TASK_ID,
                // 过程汇报路由（TLAgentReport）：节点 worker 据此把过程汇报回传给调用方 agent
                TLAgentReport.P_REPORT_TO, TLAgentReport.P_REPORT_PATH, TLAgentReport.P_REPORT_DEPTH};
        for (String k : extraSys) {
            if (msg.containsSystemParam(k))
                input.setSystemParam(k, msg.getSystemParam(k, ""));
        }

        return input;
    }

    /** 取本次运行的可选节点状态回调（消息参数 {@link #P_NODE_STATUS_HOOK}；非监听器实例忽略）。 */
    private static TLWorkflowEngine.NodeProgressListener resolveNodeStatusHook(TLMsg msg) {
        if (msg == null) return null;
        Object h = msg.getParam(P_NODE_STATUS_HOOK);
        return h instanceof TLWorkflowEngine.NodeProgressListener
                ? (TLWorkflowEngine.NodeProgressListener) h : null;
    }

    /**
     * 核心执行逻辑：验证 → 构建上下文 → 执行引擎 → 构建返回。
     * doWorkflow 和 doWorkflowMd 的公共部分。
     */
    private TLMsg executeWorkflow(Map<String, TLWorkflowNode> workflowNodes,
                                   List<TLWorkflowEdge> workflowEdges,
                                   TLMsg input, String requestedThreadId,
                                   TLWorkflowEngine.NodeProgressListener statusHook) {
        if (workflowNodes.isEmpty()) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "No nodes configured for workflow [" + name + "]");
        }

        // 验证边引用的节点存在
        for (TLWorkflowEdge edge : workflowEdges) {
            if (!workflowNodes.containsKey(edge.getFrom())) {
                return createMsg().setParam(RESULT, false)
                        .setParam("error", "Edge references unknown node: " + edge.getFrom());
            }
            if (!workflowNodes.containsKey(edge.getTo())) {
                return createMsg().setParam(RESULT, false)
                        .setParam("error", "Edge references unknown node: " + edge.getTo());
            }
        }
        // H-3：fallbackNodeId 必须指向图中存在的节点（配置笔误直接拒绝，不得运行期造幻影节点 NPE）
        for (TLWorkflowNode n : workflowNodes.values()) {
            String fb = n == null ? null : n.getFallbackNodeId();
            if (fb != null && !fb.isEmpty() && !workflowNodes.containsKey(fb)) {
                String msgText = "fallbackNodeId references unknown node: " + fb
                        + "（节点 " + n.getId() + "）";
                return createMsg().setParam(RESULT, false).setParam("error", msgText)
                        .setParam(AI_P_RESPONSE, msgText).setParam("errorCode", "workflow_config_invalid");
            }
        }

        ensureNodeModules(workflowNodes);

        // 构建上下文并执行
        TLWorkflowContext context = new TLWorkflowContext(input);
        TLWorkflowEngine engine = new TLWorkflowEngine(workflowNodes, workflowEdges, context, this);
        // 运行时并发覆盖（dynamic_agent 嵌套层传 nestedMaxParallel）：调用方 args 的 maxParallel 优先
        int effectiveMaxParallel = maxParallel;
        if (input != null) {
            Object mpObj = input.getParam("maxParallel");
            if (mpObj != null) {
                try {
                    int v = Integer.parseInt(String.valueOf(mpObj).trim());
                    if (v > 0) effectiveMaxParallel = v;
                } catch (NumberFormatException ignored) { }
                input.removeParam("maxParallel");   // 不把运行时控制参数透传给节点
            }
        }
        engine.setMaxParallel(effectiveMaxParallel);
        engine.setWorkflowTimeout(workflowTimeout);

        // checkpoint：登记运行 + 挂全量快照 sink。未启用/不可用时 store=null，
        // 引擎行为与改造前完全一致。
        WorkflowCheckpointStore store = getCheckpointStore();
        String threadId = null;
        if (store != null) {
            threadId = requestedThreadId != null && !requestedThreadId.isEmpty()
                    ? requestedThreadId
                    : "wf_" + name + "_" + userIdOf(input) + "_" + System.currentTimeMillis();
        }
        if (progressToBus || statusHook != null) {
            // 每次运行一个 publisher：runId/input/节点表快照，并发工作流互不串。
            // checkpoint run 用 threadId 作 runId：审批/断点恢复（resumeInternal）沿用同一 runId，
            // 否则 WebUI 按 runId 分的进度面板收到恢复后 DONE 事件会落到另一个面板，
            // 原面板审批节点行永远停在 READY（2026-12-29 真机「确认评审 READY 不变绿」）。
            String progressRunId = (threadId != null && !threadId.isEmpty())
                    ? threadId : name + "_" + System.nanoTime();
            final TLWorkflowEngine.NodeProgressListener busListener =
                    progressToBus ? new NodeProgressPublisher(input, workflowNodes, progressRunId) : null;
            final TLWorkflowEngine.NodeProgressListener extraHook = statusHook;
            engine.setProgressListener((nodeId, status, durationMs, detail) -> {
                if (busListener != null) busListener.onNodeStatus(nodeId, status, durationMs, detail);
                if (extraHook != null) {
                    try {
                        extraHook.onNodeStatus(nodeId, status, durationMs, detail);
                    } catch (Throwable ignored) {
                        // 外部钩子是旁路：异常不影响工作流执行
                    }
                }
            });
        }
        // 副作用幂等作用域：同一 run（threadId；无 checkpoint 时用匿名 run scope）内的节点重跑
        // 共用同一 scope，TLToolExecutor 据此对工具调用重放/防重（见 AI_P_IDEMPOTENCY_SCOPE）。
        // 必须在 inputJson 编码之前设置：旧实现编码后才设 → 持久化 input 不含 scope，
        // resume/fork 解码后丢失 → 重跑节点拿不到 scope（幂等失效）。
        String idemRunScope = (threadId != null && !threadId.isEmpty())
                ? threadId : ("wf_" + name + "_" + System.nanoTime());
        input.setSystemParam(AI_P_IDEMPOTENCY_SCOPE, idemRunScope);

        if (store != null) {
            String graphJson = TLWorkflowGraphCodec.encode(workflowNodes, workflowEdges);
            String graphHash = TLWorkflowGraphCodec.hashJson(graphJson);
            List<String> degraded = new ArrayList<>();
            String inputJson;
            try {
                inputJson = CHECKPOINT_GSON.toJson(TLMsgCodec.encode(input, degraded));
            } catch (RuntimeException e) {
                inputJson = "{}";
                degraded.add("input 编码失败: " + e);
            }
            WorkflowCheckpointStore.BeginResult br = store.beginRun(
                    threadId, name, userIdOf(input),
                    stringSystemParam(input, AI_P_SESSIONID),
                    stringSystemParam(input, "rootSessionId"),
                    stringSystemParam(input, AI_P_ROUNDID),
                    graphJson, graphHash, inputJson, effectiveMaxParallel, workflowTimeout);
            if (!br.ok) {
                return createMsg().setParam(RESULT, false)
                        .setParam("error", "workflow checkpoint: " + br.error);
            }
            for (String d : degraded) {
                putLog("Workflow [" + name + "] checkpoint degraded: " + d, LogLevel.WARN);
            }
            final String tid = threadId;
            engine.setCheckpointSink(snapshot -> store.appendSnapshot(tid, snapshot));
        }

        putLog("Workflow [" + name + "] starting: " + workflowNodes.size()
                + " nodes, " + workflowEdges.size() + " edges", LogLevel.INFO);

        long t0 = System.currentTimeMillis();
        TLMsg result;
        try {
            result = engine.execute();
        } catch (RuntimeException e) {
            if (store != null) store.casStatus(threadId, "FAILED", String.valueOf(e), "RUNNING");
            for (String w : engine.drainWarnings()) {
                putLog("Workflow [" + name + "] " + w, LogLevel.WARN);
            }
            throw e;   // 保持原有异常传播语义（D1 的取消/终态快照已在引擎侧完成）
        }
        long elapsed = System.currentTimeMillis() - t0;

        // 引擎是纯算法类不打日志，运行期告警在这里统一输出
        for (String w : engine.drainWarnings()) {
            putLog("Workflow [" + name + "] " + w, LogLevel.WARN);
        }

        TLMsg ret = buildWorkflowRet(result, context, workflowNodes, elapsed);
        if (store != null) {
            ret.setParam("threadId", threadId);
            // 终态 CAS：仅 RUNNING → 终态（防与超时/暂停收口/并发收尾互相覆盖）
            // 2026-12-31 审计 M6②：未命中不再只打 WARN——在返回里带 checkpointWarning 标记，
            // 调用方可感知"结果已产出但 run 状态未被本次收口"（例如表实现不回 DB_R_RESULT）
            if (!store.casStatus(threadId, runStatusOf(result),
                    result.getStringParam("message", ""), "RUNNING")) {
                putLog("Workflow [" + name + "] finish CAS 未命中（run 已被并发收口）: " + threadId,
                        LogLevel.WARN);
                ret.setParam("checkpointWarning",
                        "finish CAS 未命中：run 状态未能由本次收口（已被并发收口或 checkpoint 表未返回影响行数）");
            }
        }

        putLog("Workflow [" + name + "] done in " + elapsed + "ms: "
                + result.getParam("completedCount") + "/" + result.getParam("totalNodes")
                + " completed, " + result.getParam("failedCount") + " failed",
                result.parseBoolean(RESULT, false) ? LogLevel.INFO : LogLevel.WARN);

        return ret;
    }

    /** 为动态节点创建私有模块实例（静态节点由 initNodeModules 在启动时处理）。 */
    private void ensureNodeModules(Map<String, TLWorkflowNode> workflowNodes) {
        for (TLWorkflowNode node : workflowNodes.values()) {
            if (node.getType() != TLWorkflowNodeType.AGENT) continue;
            String nid = node.getId();
            // 只依赖 module= 的节点用工厂模块本身（文档语义"工厂同名模块兜底"），
            // 不能拿 getMyModule 当存在性检查——那会给每个 module= 节点尝试创建同名模块并打 ERROR
            if (isModuleOnlyNode(node)) continue;
            // 只查本地缓存：不能拿 getMyModule 当存在性检查——动态节点未配置同名类时
            // 它会先触发一次必然失败的建模块尝试（ClassNotFoundException/ERROR 堆栈），
            // 随后下面才按 sameClassAs/configfile 正确创建。静态/之前创建过的节点都在 modules 里。
            if (modules.get(nid) != null) continue;

            if (node.getSameClassAs() != null) {
                HashMap<String, String> nodeParams = new HashMap<>(node.getParams());
                nodeParams.keySet().removeIf(k -> k.startsWith(TLWorkflowNode.MERGE_KEY_PREFIX));
                // 用 5 参 getModule（ifSaveModule=true）落本地缓存，
                // 避免 runAgentNode 的 getMyModule 再建一个实例（首轮双实例）
                Object inst = getModule(nid, node.getSameClassAs(), false, true, nodeParams);
                if (inst != null) {
                    putLog("Workflow dynamic node [" + nid + "] created (sameClassAs="
                            + node.getSameClassAs() + ")", LogLevel.DEBUG);
                } else {
                    putLog("Workflow dynamic node [" + nid + "] create failed (sameClassAs="
                            + node.getSameClassAs() + ")", LogLevel.ERROR);
                }
            } else if (node.getClassfile() != null) {
                Object inst = getModule(nid, node.getClassfile(), false, true, null);
                if (inst != null) {
                    putLog("Workflow dynamic node [" + nid + "] created (classfile="
                            + node.getClassfile() + ")", LogLevel.DEBUG);
                } else {
                    putLog("Workflow dynamic node [" + nid + "] create failed (classfile="
                            + node.getClassfile() + ")", LogLevel.ERROR);
                }
            }
            // 无 sameClassAs 无 classfile：使用 module 字段指向工厂单例，runAgentNode 回退分支处理
        }
    }

    /**
     * 构建工作流返回值（executeWorkflow / resume 共用）。
     * 汇总文本按节点声明顺序拼接 AGENT 节点产出：JOIN/FANOUT/CONDITION 是管线节点，
     * 混入会产生【__eN】冗余段；nodeOutputs 是 ConcurrentHashMap，迭代顺序随机；
     * 失败/超时/未执行节点不能混进终答（错误文案会被当成节点产出）。
     */
    private TLMsg buildWorkflowRet(TLMsg result, TLWorkflowContext context,
                                   Map<String, TLWorkflowNode> workflowNodes, long elapsed) {
        TLMsg ret = createMsg()
                .setParam(RESULT, result.parseBoolean(RESULT, false))
                .setParam("elapsed", elapsed)
                .setParam(WORKFLOW_OUTPUT, context.getNodeOutputs())
                .setParam("completedNodes", result.getParam("completedCount"))
                .setParam("failedNodes", result.getParam("failedCount"))
                .setParam("skippedNodes", result.getParam("skippedCount"))
                .setParam("message", result.getStringParam("message", ""));

        ret.setParam(COMPLETEDMSGLIST, result.getParam(COMPLETEDMSGLIST));
        ret.setParam(UNCOMPLETEDMSGLIST, result.getParam(UNCOMPLETEDMSGLIST));
        ret.setParam("nodeOutputs", result.getParam("nodeOutputs"));
        ret.setParam("nodeStatus", result.getParam("nodeStatus"));
        if (result.getParam("pausedNode") != null) {
            // 审批节点暂停：把暂停点与节点上配置的提示文案带给宿主/UI
            ret.setParam("pausedNode", result.getParam("pausedNode"));
            ret.setParam("pauseReason", result.getParam("pauseReason"));
            String approvalMessage = result.getStringParam("approvalMessage", null);
            if (approvalMessage == null) {
                TLWorkflowNode paused = workflowNodes != null
                        ? workflowNodes.get(String.valueOf(result.getParam("pausedNode"))) : null;
                if (paused != null && paused.getParams() != null) {
                    approvalMessage = paused.getParams().get("message");
                }
            }
            if (approvalMessage != null && !approvalMessage.isEmpty()) {
                ret.setParam("approvalMessage", approvalMessage);
            }
            Object approvalContext = result.getParam("approvalContext");
            if (approvalContext != null) {
                ret.setParam("approvalContext", approvalContext);
            }
        }

        Set<String> uncompleted = new HashSet<>();
        Object uncompletedObj = result.getParam(UNCOMPLETEDMSGLIST);
        if (uncompletedObj instanceof List) {
            for (Object o : (List<?>) uncompletedObj) if (o != null) uncompleted.add(o.toString());
        }
        ret.setParam(AI_P_RESPONSE, buildAgentSummary(workflowNodes, context.getNodeOutputs(), uncompleted));
        ret.setParam(AI_P_AGENTRESULT, buildWorkflowEnvelope(ret, result, context, workflowNodes, elapsed));
        return ret;
    }

    /**
     * 工作流结果 → 标准信封：status（completed/partial/failed/pending-approval）、
     * summary/content=工作流汇总文本、children=各节点输出的子信封（按节点声明顺序）、
     * artifacts 合并、data=节点计数/暂停信息、meta=agent/elapsed/计数值。
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> buildWorkflowEnvelope(TLMsg ret, TLMsg result,
                                                      TLWorkflowContext context,
                                                      Map<String, TLWorkflowNode> workflowNodes,
                                                      long elapsed) {
        boolean paused = ret != null && ret.getParam("pausedNode") != null;
        boolean ok = ret != null && ret.parseBoolean(RESULT, false);
        int completed = intParam(result, "completedCount");
        int failed = intParam(result, "failedCount");
        int skipped = intParam(result, "skippedCount");
        String status;
        if (paused) status = TLAgentResult.STATUS_PENDING_APPROVAL;
        // 2026-12-31 审计1231-3 E：引擎 RESULT=true 即"整体成功"（条件分支未命中/回退成功的
        // skip 是正常图语义）——旧实现 skipped>0 一律标 partial + partial_failure 错误，与引擎层
        // "回退成功=completed" 矛盾，条件分支工作流会把正常跳过上报成部分失败
        else if (ok) status = TLAgentResult.STATUS_COMPLETED;
        else if (completed > 0) status = TLAgentResult.STATUS_PARTIAL;
        else status = TLAgentResult.STATUS_FAILED;
        String response = ret == null ? "" : ret.getStringParam(AI_P_RESPONSE, "");
        List<Map<String, Object>> children = new ArrayList<>();
        Map<String, TLMsg> outputs = context == null ? null : context.getNodeOutputs();
        if (outputs != null && workflowNodes != null) {
            for (String nid : workflowNodes.keySet()) {
                TLWorkflowNode node = workflowNodes.get(nid);
                if (node == null || node.getType() != TLWorkflowNodeType.AGENT) continue;
                TLMsg out = outputs.get(nid);
                if (out == null) continue;
                Map<String, Object> env = TLAgentResult.asMap(out.getParam(AI_P_AGENTRESULT));
                if (env == null) continue;
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("callId", nid);
                entry.put("tool", nid);
                entry.put("result", env);
                children.add(entry);
            }
        }
        List<Map<String, Object>> artifacts = null;
        if (!children.isEmpty()) {
            Map<String, Object> agg = TLAgentResult.aggregate(children);
            Object arts = agg.get(TLAgentResult.F_ARTIFACTS);
            if (arts instanceof List) artifacts = (List<Map<String, Object>>) arts;
        }
        Map<String, Object> error = null;
        if (TLAgentResult.STATUS_PENDING_APPROVAL.equals(status)) {
            error = TLAgentResult.error("pending_approval",
                    "等待人工批准: " + String.valueOf(ret.getParam("pausedNode")), false);
        } else if (TLAgentResult.STATUS_FAILED.equals(status)) {
            String code = ret != null ? TLResultContract.errorCode(ret, ERRORCODE_WORKFLOW)
                    : ERRORCODE_WORKFLOW;
            error = TLAgentResult.error(code, response, false);
        } else if (TLAgentResult.STATUS_PARTIAL.equals(status)) {
            error = TLAgentResult.error(TLAgentResult.ERR_PARTIAL_FAILURE, response, false);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("completedNodes", completed);
        data.put("failedNodes", failed);
        data.put("skippedNodes", skipped);
        if (paused) {
            data.put("pausedNode", ret.getParam("pausedNode"));
            if (ret.getParam("pauseReason") != null)
                data.put("pauseReason", ret.getParam("pauseReason"));
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("agent", name);
        meta.put("elapsed", elapsed);
        meta.put("completedNodes", completed);
        meta.put("failedNodes", failed);
        meta.put("skippedNodes", skipped);
        if (directOutput) meta.put("directAnswer", true);
        return TLAgentResult.build(status, response, response, data, artifacts, error, meta, children);
    }

    private static int intParam(TLMsg msg, String key) {
        if (msg == null) return 0;
        try { return msg.getIntParam(key, 0); } catch (Exception e) { return 0; }
    }

    /** 取/补工作流标准信封，合并宿主 msg 的会话/轮次信息与直出标记。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> ensureWorkflowEnvelope(TLMsg result, TLMsg msg,
                                                       boolean paused, String pausedNode,
                                                       String pauseReason, String output) {
        Map<String, Object> env = result != null
                ? TLAgentResult.asMap(result.getParam(AI_P_AGENTRESULT)) : null;
        if (env == null) {
            // 早退路径兜底：按 result 字段构一个合法信封（保持统一格式，不丢语义）
            boolean cancelled = result != null && result.parseBoolean(AI_P_CANCELLED, false);
            boolean ok = result != null && result.parseBoolean(RESULT, false);
            String status = paused ? TLAgentResult.STATUS_PENDING_APPROVAL
                    : cancelled ? TLAgentResult.STATUS_CANCELED
                    : ok ? TLAgentResult.STATUS_COMPLETED : TLAgentResult.STATUS_FAILED;
            Map<String, Object> error = null;
            if (TLAgentResult.STATUS_FAILED.equals(status)) {
                String code = result != null ? TLResultContract.errorCode(result, ERRORCODE_WORKFLOW)
                        : ERRORCODE_WORKFLOW;
                error = TLAgentResult.error(code, output, false);
            } else if (TLAgentResult.STATUS_CANCELED.equals(status)) {
                error = TLAgentResult.error("aborted", output, false);
            } else if (TLAgentResult.STATUS_PENDING_APPROVAL.equals(status)) {
                error = TLAgentResult.error("pending_approval",
                        "等待人工批准: " + (pausedNode == null ? "" : pausedNode), false);
            }
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("agent", name);
            if (directOutput) meta.put("directAnswer", true);
            env = TLAgentResult.build(status, output, output, null, null, error, meta, null);
        } else {
            env = new LinkedHashMap<>(env);
        }
        if (paused) {
            env.put(TLAgentResult.F_STATUS, TLAgentResult.STATUS_PENDING_APPROVAL);
            if (env.get(TLAgentResult.F_ERROR) == null) {
                env.put(TLAgentResult.F_ERROR, TLAgentResult.error("pending_approval",
                        "等待人工批准: " + (pausedNode == null ? "" : pausedNode), false));
            }
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        Map<String, Object> baseMeta = TLAgentResult.asMap(env.get(TLAgentResult.F_META));
        if (baseMeta != null) meta.putAll(baseMeta);
        if (msg != null) {
            if (!meta.containsKey("roundId"))
                meta.put("roundId", String.valueOf(msg.getSystemParam(AI_P_ROUNDID, "")));
            if (!meta.containsKey("sessionId"))
                meta.put("sessionId", String.valueOf(msg.getSystemParam(AI_P_SESSIONID, "")));
            Object uid = msg.getSystemParam("userId", null);
            if (uid != null && !meta.containsKey("userId")) meta.put("userId", String.valueOf(uid));
        }
        if (directOutput) meta.put("directAnswer", true);
        env.put(TLAgentResult.F_META, meta);
        return env;
    }

    /** 按节点声明顺序拼接 AGENT 节点产出（buildWorkflowRet / workflowOutcome 共用）。 */
    static String buildAgentSummary(Map<String, TLWorkflowNode> workflowNodes,
                                    Map<String, TLMsg> outputs, Set<String> uncompleted) {
        StringBuilder summary = new StringBuilder();
        if (workflowNodes == null || outputs == null) return "";
        for (String nid : workflowNodes.keySet()) {
            TLWorkflowNode node = workflowNodes.get(nid);
            if (node == null || node.getType() != TLWorkflowNodeType.AGENT) continue;
            if (uncompleted != null && uncompleted.contains(nid)) continue;
            TLMsg v = outputs.get(nid);
            if (v != null) {
                String resp = v.getStringParam("aiResponse", "");
                if (resp != null && !resp.isEmpty()) {
                    summary.append("【").append(nid).append("】\n").append(resp).append("\n\n");
                }
            }
        }
        return summary.toString().trim();
    }

    // ======================== Checkpoint：存储与恢复 ========================

    /** 生产实现：DB 表；自测覆盖为内存实现。返回 null 表示存储不可用。 */
    protected WorkflowCheckpointStore createCheckpointStore() {
        IObject runs = TLDatabase.getTable("aiWorkflowRuns", this);
        IObject checkpoints = TLDatabase.getTable("aiWorkflowCheckpoints", this);
        if (runs == null || checkpoints == null) return null;
        return new TLWorkflowCheckpointer(this, runs, checkpoints);
    }

    /** 惰性初始化（未启用返回 null）。初始化失败 = 告警 + 本次及以后按未启用运行。 */
    private WorkflowCheckpointStore getCheckpointStore() {
        if (!checkpointEnabled) return null;
        WorkflowCheckpointStore s = checkpointStore;
        if (s != null) return s;
        if (checkpointStoreInitFailed) return null;
        synchronized (this) {
            if (checkpointStore != null) return checkpointStore;
            if (checkpointStoreInitFailed) return null;
            try {
                WorkflowCheckpointStore created = createCheckpointStore();
                if (created == null) {
                    checkpointStoreInitFailed = true;
                    putLog("Workflow [" + name + "] checkpoint enabled but database tables unavailable"
                            + " (aiWorkflowRuns/aiWorkflowCheckpoints); running WITHOUT checkpoint",
                            LogLevel.WARN);
                    return null;
                }
                if (sweepStaleRunsOnStart) created.sweepStaleRuns();
                checkpointStore = created;
                return created;
            } catch (Throwable t) {
                checkpointStoreInitFailed = true;
                putLog("Workflow [" + name + "] checkpoint init failed: " + t, LogLevel.WARN);
                return null;
            }
        }
    }

    /** resume 入口（包级可见供自测驱动）：从最新全量快照重建并续跑。审批暂停必须走 approve。 */
    TLMsg doWorkflowResume(TLMsg msg) {
        return resumeInternal(msg, false);
    }

    /** 审批 approve 入口：显式放行 APPROVAL_REQUIRED 快照节点后续跑。 */
    TLMsg doWorkflowApprove(TLMsg msg) {
        return resumeInternal(msg, true);
    }

    private TLMsg resumeInternal(TLMsg msg, boolean explicitApproval) {
        WorkflowCheckpointStore store = getCheckpointStore();
        if (store == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "checkpoint 不可用（检查 checkpointEnabled 与 ai_workflow_runs/ai_workflow_checkpoints 表）");
        }
        String threadId = resolveThreadId(msg);
        if (threadId == null) {
            return createMsg().setParam(RESULT, false).setParam("error", "workflowThreadId required");
        }
        WorkflowCheckpointStore.RunRecord run = store.loadRun(threadId);
        if (run == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "no checkpoint for threadId=" + threadId);
        }
        if (!ownerMatches(run, msg)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "forbidden: thread '" + threadId + "' belongs to another user");
        }
        // 用错工作流实例恢复会用错节点模块/图：fail-closed（错误里给出正确模块名）
        if (run.workflowName != null && !run.workflowName.isEmpty() && !run.workflowName.equals(name)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "run belongs to workflow '" + run.workflowName
                            + "'; use module " + run.workflowName);
        }
        String st = run.status == null ? "" : run.status;
        // RUNNING = 本进程正在执行（跨进程遗留已由启动清扫收口为 INTERRUPTED）；
        // 此时恢复会并行起第二套引擎、快照/状态互相覆盖 → 拒绝
        if ("RUNNING".equals(st)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "run is running; wait for it to finish (workflowListRuns)");
        }
        if ("COMPLETED".equals(st) || "ABORTED".equals(st) || "EXPIRED".equals(st)) {
            return createMsg().setParam(RESULT, false).setParam("error", "run is terminal: " + st);
        }
        if ("INTERRUPTED".equals(st) && checkpointTtlMs > 0
                && System.currentTimeMillis() - run.updatedAt > checkpointTtlMs) {
            // 2026-12-31 审计1231-2：检查 CAS 结果——未命中说明状态已被并发改动（如另一实例已恢复成
            // RUNNING），不能一律回"已过期"与实际状态不符；CAS 本身已保证不会误写 EXPIRED
            boolean expired = store.casStatus(threadId, "EXPIRED", "ttl expired", st);
            String nowSt = expired ? "EXPIRED" : st;
            if (!expired) {
                WorkflowCheckpointStore.RunRecord cur = store.loadRun(threadId);
                if (cur != null && cur.status != null) nowSt = cur.status;
            }
            if ("EXPIRED".equals(nowSt)) {
                return createMsg().setParam(RESULT, false).setParam("error", "暂停已过期（EXPIRED）");
            }
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "run status changed concurrently (resume conflict): " + threadId
                            + " (was " + st + ", now " + nowSt + ")");
        }

        // 图以快照为权威；哈希只做完整性校验（防 DB 篡改/截断）
        // H-46：先校验 graphHash 再 decode——被篡改的快照不得进入解码（解码会按自定义 reducer
        // 类名反射实例化）
        if (run.graphHash != null
                && !run.graphHash.equals(TLWorkflowGraphCodec.hashJson(run.graphSnapshot))) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "checkpoint 损坏（graph hash 不一致），拒绝恢复");
        }
        TLWorkflowGraphCodec.Graph graph;
        try {
            graph = TLWorkflowGraphCodec.decode(run.graphSnapshot);
        } catch (IllegalArgumentException e) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "checkpoint 损坏: " + e.getMessage());
        }
        if (!configuredNodes.isEmpty()) {
            String current = TLWorkflowGraphCodec.hash(configuredNodes, configuredEdges);
            if (!current.equals(run.graphHash)) {
                putLog("Workflow [" + name + "] resume: 当前配置图与快照不一致，按快照执行",
                        LogLevel.WARN);
            }
        }

        TLWorkflowSnapshot snapshot = store.loadLatestSnapshot(threadId);
        if (snapshot == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "no snapshot for threadId=" + threadId);
        }
        boolean approvalPause = PAUSE_APPROVAL_REQUIRED.equals(snapshot.reason);
        if (explicitApproval && !approvalPause) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "run is not waiting for approval: " + threadId);
        }
        if (!explicitApproval && approvalPause) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "该运行在审批节点等待人工批准，请使用 workflowApprove"
                            + "（批准）或 workflowReject（拒绝）");
        }
        TLMsg input;
        try {
            input = TLMsgCodec.decode(JsonParser.parseString(run.inputJson).getAsJsonObject());
        } catch (RuntimeException e) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "checkpoint 输入损坏: " + e.getMessage());
        }
        // 续跑/fork 后按当前 threadId 重注入幂等 scope（旧快照 input 里可能没有 scope；
        // fork 新 run 必须用新 threadId 的 scope，不能沿用源 run 的）
        input.setSystemParam(AI_P_IDEMPOTENCY_SCOPE, threadId);

        // 进程内防并发：双击/多标签同时恢复同一 threadId 只允许一个
        if (!resumingThreadIds.add(threadId)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "resume already in progress: " + threadId);
        }
        // 续跑异常时交回工具等待者的失败结果（finally 兜底唤醒，防 approvalWaitMs=0 永久等待）
        TLMsg waiterFailure = null;
        boolean waiterDelivered = false;
        try {
            // 进行中状态对外可见（列表/其他标签页）；跨进程/并发恢复由 CAS 抢占
            // （仅观察到的状态 st 可转 RUNNING；另一实例已抢占/终态时影响 0 行 → 冲突拒绝）
            // 2026-12-31 审计1231-3 C：CAS 抢占与 reject/abort 的决策在同一锁内互斥——
            // explicitApproval 时若 waiter 已被 reject 先标拒绝，则不再执行审批续跑（reject 胜出）。
            synchronized (approvalDecisionLock) {
                if (explicitApproval) {
                    ApprovalWaiter w = approvalWaiters.get(threadId);
                    if (w != null && w.rejected) {
                        resumingThreadIds.remove(threadId);
                        return createMsg().setParam(RESULT, false)
                                .setParam("error", "approval already rejected (reject arrived first): " + threadId);
                    }
                }
                if (!store.casStatus(threadId, "RUNNING", "resume started", st)) {
                    resumingThreadIds.remove(threadId);
                    return createMsg().setParam(RESULT, false)
                            .setParam("error", "run status changed concurrently (resume conflict): "
                                    + threadId + " (was " + st + ")");
                }
            }
            TLWorkflowContext context;
            TLWorkflowEngine engine;
            try {
                ensureNodeModules(graph.nodes);
                context = snapshot.toContext(input);
                engine = new TLWorkflowEngine(graph.nodes, graph.edges, context, this);
                engine.setMaxParallel(run.maxParallel > 0 ? run.maxParallel : maxParallel);
                engine.setWorkflowTimeout(run.workflowTimeout);
                if (progressToBus) {
                    // 恢复沿用首轮 runId（=threadId）：WebUI 进度面板按 runId 分组，换了 runId
                    // 恢复后的节点 DONE 事件会建/落到另一个面板，原面板审批节点行永远停在 READY
                    engine.setProgressListener(new NodeProgressPublisher(input, graph.nodes, threadId));
                }
                WorkflowCheckpointStore finalStore = store;
                engine.setCheckpointSink(s -> finalStore.appendSnapshot(threadId, s));
                engine.restore(snapshot);
                // 显式批准：只放行本次审批节点；未经批准的恢复不允许通过审批节点
                if (explicitApproval) engine.passApproval(snapshot.nodeId);
            } catch (RuntimeException setupErr) {
                // 抢占成功但引擎初始化失败：回退到观察状态（否则 RUNNING 会阻塞后续恢复）
                try { store.casStatus(threadId, st, "", "RUNNING"); } catch (Throwable ignored) { }
                throw setupErr;
            }

            long t0 = System.currentTimeMillis();
            TLMsg result;
            try {
                result = engine.execute();
            } catch (RuntimeException e) {
                store.casStatus(threadId, "FAILED", String.valueOf(e), "RUNNING");
                for (String w : engine.drainWarnings()) {
                    putLog("Workflow [" + name + "] resume " + w, LogLevel.WARN);
                }
                // 交回工具等待者：续跑异常时不能让 approvalWaitMs=0 的工具线程永久等下去
                waiterFailure = createMsg().setParam(RESULT, false)
                        .setParam(AI_P_RESPONSE, "工作流审批续跑失败: " + e)
                        .setParam(AI_P_SESSIONID, run.sessionId == null ? "" : run.sessionId)
                        .setParam("workflowName", name)
                        .setParam("threadId", threadId);
                throw e;
            }
            long elapsed = System.currentTimeMillis() - t0;
            for (String w : engine.drainWarnings()) {
                putLog("Workflow [" + name + "] resume " + w, LogLevel.WARN);
            }

            TLMsg ret = buildWorkflowRet(result, context, graph.nodes, elapsed);
            ret.setParam("threadId", threadId);
            ret.setParam("resumed", true);
            ret.setParam("uncertainNodes", result.getParam("uncertainNodes"));
            // 会话定位（manual approve 后把最终产出写回会话用）
            ret.setParam(AI_P_SESSIONID, run.sessionId == null ? "" : run.sessionId)
                    .setParam("rootSessionId", run.rootSessionId == null ? "" : run.rootSessionId)
                    .setParam(AI_P_ROUNDID, run.roundId == null ? "" : run.roundId)
                    .setParam(AI_P_AGENTNAME, stringSystemParam(input, AI_P_AGENTNAME))
                    .setParam(AI_P_USERID, run.ownerUserId == null ? "" : run.ownerUserId)
                    .setParam("workflowName", name)
                    .setParam("workflowFamilyName", getFamilyName());
            if (!store.casStatus(threadId, runStatusOf(result),
                    result.getStringParam("message", ""), "RUNNING")) {
                putLog("Workflow [" + name + "] resume finish CAS 未命中（run 已被并发收口）: " + threadId,
                        LogLevel.WARN);
                ret.setParam("checkpointWarning",
                        "resume finish CAS 未命中：run 状态未能由本次收口（已被并发收口或 checkpoint 表未返回影响行数）");
            }
            // 有工具等待者：把续跑结果交回（工具线程负责唤醒后继续/发布下一个审批点）；
            // 手动路径若又停在下一个审批点，由本方法发布事件。
            ApprovalWaiter waiter = explicitApproval ? approvalWaiters.get(threadId) : null;
            if (waiter != null) {
                ret.setParam("waiting", true).setParam("delivered", true);
                waiter.result = ret;
                waiter.latch.countDown();
                // 2026-12-31 审计1231-3 B：交付完立即标记——工具线程被唤醒后可能马上为下一个
                // 审批点注册新 waiter 并替换 map 里的条目；finally 若重取 waiter 会把新 waiter
                // 当成"未交付"兜底标 rejected → 第二个审批点未经用户操作就被自动拒绝
                waiterDelivered = true;
            } else if (PAUSE_APPROVAL_REQUIRED.equals(ret.getStringParam("pauseReason", ""))) {
                publishWorkflowApproval(input, ret, threadId, false);
            }
            return ret;
        } finally {
            // 异常路径兜底：工具线程注册的等待者必须被唤醒（否则 approvalWaitMs=0 永久挂起）。
            // 正常交付路径 waiterDelivered=true 跳过（不能重取 map——可能已是下一个审批点的新 waiter）。
            ApprovalWaiter waiter = explicitApproval && !waiterDelivered
                    ? approvalWaiters.get(threadId) : null;
            if (waiter != null && waiter.result == null && !waiter.rejected) {
                if (waiterFailure != null) {
                    waiter.result = waiterFailure;
                } else {
                    waiter.rejected = true;   // 防御：其他未交付路径也按拒绝唤醒（与 destroy 同口径）
                }
                waiter.latch.countDown();
            }
            resumingThreadIds.remove(threadId);
        }
    }

    /**
     * 审批拒绝：不执行、不推进状态（上一节点 completed 不变，审批节点仍 READY）；
     * 有工具等待者则唤醒，工具调用按"用户拒绝"收口。
     */
    TLMsg doWorkflowReject(TLMsg msg) {
        WorkflowCheckpointStore store = getCheckpointStore();
        if (store == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "checkpoint 不可用（检查 checkpointEnabled 与 ai_workflow_runs/ai_workflow_checkpoints 表）");
        }
        String threadId = resolveThreadId(msg);
        if (threadId == null) {
            return createMsg().setParam(RESULT, false).setParam("error", "workflowThreadId required");
        }
        WorkflowCheckpointStore.RunRecord run = store.loadRun(threadId);
        if (run == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "no checkpoint for threadId=" + threadId);
        }
        if (!ownerMatches(run, msg)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "forbidden: thread '" + threadId + "' belongs to another user");
        }
        if (run.workflowName != null && !run.workflowName.isEmpty() && !run.workflowName.equals(name)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "run belongs to workflow '" + run.workflowName
                            + "'; use module " + run.workflowName);
        }
        // 2026-12-31 审计1231-2：reject 只对"审批暂停"态有效。旧实现有 waiter 时跳过一切校验：
        // approve 已交付/已续跑（RUNNING 或终态）而工具线程尚未摘掉 waiter 的窗口里，迟到的 reject
        // 仍被接受并把 waiter.rejected 置真——awaitApprovalsForTool 先看 rejected 再看 result，
        // 已批准的结果会被翻成拒绝；run 已终态也会回"已拒绝"。现统一先校验 run 状态与最新快照。
        // 2026-12-31 审计1231-3 C：检查与唤醒决策放进 approvalDecisionLock（与 resumeInternal 的
        // CAS 抢占互斥，锁内重读状态作决策基准）——消除 approve/reject 并发时"approve 已 CAS
        // RUNNING 并续跑、reject 仍按旧 INTERRUPTED 接受"的窗口。
        synchronized (approvalDecisionLock) {
            WorkflowCheckpointStore.RunRecord cur = store.loadRun(threadId);
            if (cur == null) {
                return createMsg().setParam(RESULT, false)
                        .setParam("error", "no checkpoint for threadId=" + threadId);
            }
            String st = cur.status == null ? "" : cur.status;
            if ("RUNNING".equals(st) || "COMPLETED".equals(st)
                    || "ABORTED".equals(st) || "EXPIRED".equals(st)) {
                return createMsg().setParam(RESULT, false)
                        .setParam("error", "run is not waiting for approval: " + threadId + " (status=" + st + ")");
            }
            TLWorkflowSnapshot snapshot = store.loadLatestSnapshot(threadId);
            if (snapshot == null || !PAUSE_APPROVAL_REQUIRED.equals(snapshot.reason)) {
                return createMsg().setParam(RESULT, false)
                        .setParam("error", "run is not waiting for approval: " + threadId);
            }
            String nodeId = snapshot.nodeId == null ? "" : snapshot.nodeId;
            ApprovalWaiter waiter = approvalWaiters.get(threadId);
            if (waiter != null) {
                // 2026-12-31 审计1231-3 N2：waiter 属于已批准的上一个审批点（nodeId 对不上当前
                // 暂停节点）时不能静默走"已拒绝"成功——既没唤醒也没记拒绝，用户以为拒绝了而
                // 工具线程随后会为新节点注册 waiter 无限等待。回可重试错误让 UI 刷新后重试。
                if (waiter.nodeId != null && !waiter.nodeId.isEmpty()
                        && !waiter.nodeId.equals(nodeId)) {
                    return createMsg().setParam(RESULT, false)
                            .setParam("error", "审批点已变化（当前暂停节点 " + nodeId
                                    + "，等待者属于 " + waiter.nodeId + "），请刷新后重试")
                            .setParam("retryable", true);
                }
                waiter.rejected = true;
                waiter.latch.countDown();
                return createMsg().setParam(RESULT, true)
                        .setParam("rejected", true).setParam("waiting", true)
                        .setParam("threadId", threadId).setParam("pausedNode", nodeId)
                        .setParam("pauseReason", "APPROVAL_REJECTED");
            }
            return createMsg().setParam(RESULT, true)
                    .setParam("rejected", true).setParam("waiting", false)
                    .setParam("threadId", threadId).setParam("pausedNode", nodeId)
                    .setParam("pauseReason", "APPROVAL_REJECTED").setParam("message", "paused");
        }
    }

    /** 状态演进序列（包级可见供自测驱动）。 */
    TLMsg doWorkflowTrace(TLMsg msg) {
        WorkflowCheckpointStore store = getCheckpointStore();
        if (store == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "checkpoint 不可用（检查 checkpointEnabled 与 ai_workflow_runs/ai_workflow_checkpoints 表）");
        }
        String threadId = resolveThreadId(msg);
        if (threadId == null) {
            return createMsg().setParam(RESULT, false).setParam("error", "workflowThreadId required");
        }
        WorkflowCheckpointStore.RunRecord run = store.loadRun(threadId);
        if (run == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "no checkpoint for threadId=" + threadId);
        }
        if (!ownerMatches(run, msg)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "forbidden: thread '" + threadId + "' belongs to another user");
        }
        if (run.workflowName != null && !run.workflowName.isEmpty() && !run.workflowName.equals(name)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "run belongs to workflow '" + run.workflowName
                            + "'; use module " + run.workflowName);
        }
        int from = msg.getIntParam("fromSeq", 0);
        int to = msg.getIntParam("toSeq", Integer.MAX_VALUE);
        boolean full = msg.parseBoolean("full", false);
        return createMsg().setParam(RESULT, true)
                .setParam("entries", store.trace(threadId, from, to, full));
    }

    /** 单 run 轻量信息（按 threadId 精确查，owner fail-closed；供删会话守卫登记目标会话）。 */
    TLMsg doWorkflowRunInfo(TLMsg msg) {
        WorkflowCheckpointStore store = getCheckpointStore();
        if (store == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "checkpoint 不可用（检查 checkpointEnabled 与 ai_workflow_runs/ai_workflow_checkpoints 表）");
        }
        String threadId = resolveThreadId(msg);
        if (threadId == null) {
            return createMsg().setParam(RESULT, false).setParam("error", "workflowThreadId required");
        }
        WorkflowCheckpointStore.RunRecord run = store.loadRun(threadId);
        if (run == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "no checkpoint for threadId=" + threadId);
        }
        if (!ownerMatches(run, msg)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "forbidden: thread '" + threadId + "' belongs to another user");
        }
        return createMsg().setParam(RESULT, true)
                .setParam("threadId", threadId)
                .setParam("sessionId", run.sessionId == null ? "" : run.sessionId)
                .setParam("rootSessionId", run.rootSessionId == null ? "" : run.rootSessionId)
                .setParam("status", run.status == null ? "" : run.status)
                .setParam("workflowName", run.workflowName == null ? "" : run.workflowName);
    }

    /** 本用户的运行列表（包级可见供自测驱动）。 */
    TLMsg doWorkflowListRuns(TLMsg msg) {
        WorkflowCheckpointStore store = getCheckpointStore();
        if (store == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "checkpoint 不可用（检查 checkpointEnabled 与 ai_workflow_runs/ai_workflow_checkpoints 表）");
        }
        String owner = String.valueOf(msg.getSystemParam("userId", ""));
        String status = msg.getStringParam("status", "");
        int limit = msg.getIntParam("limit", 50);
        return createMsg().setParam(RESULT, true)
                .setParam("runs", store.listRuns(owner, status, limit));
    }

    // ======================== 会话断点恢复联动 ========================

    /** 按轮次查 run 并解码原始工具调用信息（供会话断点恢复精确配对）。 */
    TLMsg doWorkflowFindRuns(TLMsg msg) {
        WorkflowCheckpointStore store = getCheckpointStore();
        if (store == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "checkpoint 不可用（检查 checkpointEnabled 与 ai_workflow_runs/ai_workflow_checkpoints 表）");
        }
        String owner = String.valueOf(msg.getSystemParam("userId", ""));
        String roundId = msg.getStringParam("roundId", "");
        if (roundId == null || roundId.isEmpty()) {
            return createMsg().setParam(RESULT, false).setParam("error", "roundId required");
        }
        List<Map<String, Object>> rows = store.listRunsForRound(owner, roundId, 200);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("threadId", rowStr(row, "thread_id"));
            item.put("workflowName", rowStr(row, "workflow_name"));
            item.put("status", rowStr(row, "status"));
            item.put("roundId", rowStr(row, "round_id"));
            item.put("sessionId", rowStr(row, "session_id"));
            item.put("createdAt", rowLong(row, "created_at"));
            String toolCallId = "";
            Object toolArgs = null;
            String callerAgent = "";
            String inputJson = rowStr(row, "input_json");
            if (inputJson != null && !inputJson.isEmpty()) {
                try {
                    TLMsg input = TLMsgCodec.decode(JsonParser.parseString(inputJson).getAsJsonObject());
                    Object tid = input.getParam(AI_P_TOOLID);
                    if (tid != null) toolCallId = String.valueOf(tid);
                    Object si = input.getParam(AI_P_SKILLINPUT);
                    if (si instanceof Map) toolArgs = si;
                    callerAgent = String.valueOf(input.getSystemParam(AI_P_AGENTNAME, ""));
                } catch (RuntimeException e) {
                    putLog("Workflow [" + name + "] findRuns decode input failed: " + e, LogLevel.WARN);
                }
            }
            item.put("toolCallId", toolCallId);
            item.put("toolArgs", toolArgs);
            item.put("callerAgent", callerAgent);
            out.add(item);
        }
        return createMsg().setParam(RESULT, true).setParam("runs", out);
    }

    /** 从最新快照重建工作流产出（不重跑；COMPLETED 崩溃窗口用）。 */
    TLMsg doWorkflowOutcome(TLMsg msg) {
        WorkflowCheckpointStore store = getCheckpointStore();
        if (store == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "checkpoint 不可用（检查 checkpointEnabled 与 ai_workflow_runs/ai_workflow_checkpoints 表）");
        }
        String threadId = resolveThreadId(msg);
        if (threadId == null) {
            return createMsg().setParam(RESULT, false).setParam("error", "workflowThreadId required");
        }
        WorkflowCheckpointStore.RunRecord run = store.loadRun(threadId);
        if (run == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "no checkpoint for threadId=" + threadId);
        }
        if (!ownerMatches(run, msg)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "forbidden: thread '" + threadId + "' belongs to another user");
        }
        if (run.workflowName != null && !run.workflowName.isEmpty() && !run.workflowName.equals(name)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "run belongs to workflow '" + run.workflowName
                            + "'; use module " + run.workflowName);
        }
        TLWorkflowSnapshot snapshot = store.loadLatestSnapshot(threadId);
        if (snapshot == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "no snapshot for threadId=" + threadId);
        }
        // H-46：同 resume——先校验哈希再 decode
        if (run.graphHash != null
                && !run.graphHash.equals(TLWorkflowGraphCodec.hashJson(run.graphSnapshot))) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "checkpoint 损坏（graph hash 不一致），拒绝恢复");
        }
        TLWorkflowGraphCodec.Graph graph;
        try {
            graph = TLWorkflowGraphCodec.decode(run.graphSnapshot);
        } catch (IllegalArgumentException e) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "checkpoint 损坏: " + e.getMessage());
        }
        Set<String> uncompleted = new HashSet<>();
        for (String nid : graph.nodes.keySet()) {
            if (!snapshot.completed.contains(nid)) uncompleted.add(nid);
        }
        String summary = buildAgentSummary(graph.nodes, snapshot.nodeOutputs, uncompleted);
        return createMsg().setParam(RESULT, true)
                .setParam(AI_P_RESPONSE, summary)
                .setParam("message", run.status == null ? "" : run.status)
                .setParam("status", run.status)
                .setParam("threadId", threadId)
                .setParam("nodeStatus", snapshot.nodeStatus);
    }

    /** 从指定 seq 的全量快照分叉出新 run（P3 Fork；新 run 以 INTERRUPTED 落，之后用 workflowResume 继续）。 */
    TLMsg doWorkflowFork(TLMsg msg) {
        WorkflowCheckpointStore store = getCheckpointStore();
        if (store == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "checkpoint 不可用（检查 checkpointEnabled 与 ai_workflow_runs/ai_workflow_checkpoints 表）");
        }
        String threadId = resolveThreadId(msg);
        if (threadId == null) {
            return createMsg().setParam(RESULT, false).setParam("error", "workflowThreadId required");
        }
        WorkflowCheckpointStore.RunRecord run = store.loadRun(threadId);
        if (run == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "no checkpoint for threadId=" + threadId);
        }
        if (!ownerMatches(run, msg)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "forbidden: thread '" + threadId + "' belongs to another user");
        }
        if (run.workflowName != null && !run.workflowName.isEmpty() && !run.workflowName.equals(name)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "run belongs to workflow '" + run.workflowName
                            + "'; use module " + run.workflowName);
        }
        int seq = msg.getIntParam("seq", run.lastSeq);
        if (seq <= 0) {
            return createMsg().setParam(RESULT, false).setParam("error", "seq 无效: " + seq);
        }
        TLWorkflowSnapshot snap = store.loadSnapshotAt(threadId, seq);
        if (snap == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "no snapshot at seq=" + seq + " (threadId=" + threadId + ")");
        }
        String newId = msg.getStringParam("newThreadId", "").trim();
        if (newId.isEmpty()) newId = threadId + "_f" + System.currentTimeMillis();
        String owner = String.valueOf(msg.getSystemParam("userId", ""));
        WorkflowCheckpointStore.BeginResult br = store.beginRun(newId, name, owner,
                run.sessionId, run.rootSessionId, run.roundId,
                run.graphSnapshot, run.graphHash, run.inputJson,
                run.maxParallel, run.workflowTimeout);
        if (!br.ok) {
            return createMsg().setParam(RESULT, false).setParam("error", "fork failed: " + br.error);
        }
        // 复制该 seq 的完整状态为新 run 的第 1 份快照；reason=FORKED（避免被误判为 HITL 暂停）
        snap.reason = "FORKED";
        snap.nodeId = null;
        if (!store.appendSnapshot(newId, snap)) {
            store.finishRun(newId, "FAILED", "fork snapshot copy failed");
            return createMsg().setParam(RESULT, false).setParam("error", "fork snapshot copy failed");
        }
        store.finishRun(newId, "INTERRUPTED", "forked from " + threadId + "@" + seq);
        putLog("Workflow [" + name + "] forked " + threadId + "@" + seq + " -> " + newId,
                LogLevel.INFO);
        return createMsg().setParam(RESULT, true)
                .setParam("threadId", newId)
                .setParam("sourceThreadId", threadId)
                .setParam("seq", seq)
                .setParam("status", "INTERRUPTED");
    }

    private static String rowStr(Map<String, Object> row, String key) {
        Object v = row == null ? null : row.get(key);
        return v == null ? "" : String.valueOf(v);
    }

    private static long rowLong(Map<String, Object> row, String key) {
        Object v = row == null ? null : row.get(key);
        if (v instanceof Number) return ((Number) v).longValue();
        try { return v == null ? 0L : Long.parseLong(String.valueOf(v)); }
        catch (NumberFormatException e) { return 0L; }
    }

    /** 放弃运行（包级可见供自测驱动）：标记 ABORTED，不再允许 resume。 */
    TLMsg doWorkflowAbort(TLMsg msg) {
        WorkflowCheckpointStore store = getCheckpointStore();
        if (store == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "checkpoint 不可用（检查 checkpointEnabled 与 ai_workflow_runs/ai_workflow_checkpoints 表）");
        }
        String threadId = resolveThreadId(msg);
        if (threadId == null) {
            return createMsg().setParam(RESULT, false).setParam("error", "workflowThreadId required");
        }
        WorkflowCheckpointStore.RunRecord run = store.loadRun(threadId);
        if (run == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "no checkpoint for threadId=" + threadId);
        }
        if (!ownerMatches(run, msg)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "forbidden: thread '" + threadId + "' belongs to another user");
        }
        if (run.workflowName != null && !run.workflowName.isEmpty() && !run.workflowName.equals(name)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "run belongs to workflow '" + run.workflowName
                            + "'; use module " + run.workflowName);
        }
        // 2026-12-31 审计1231-3 C：与 resumeInternal 的 CAS 抢占互斥（锁内重读状态 → abort CAS →
        // 成功后才唤醒 waiter；abort 失败不再先把 waiter 误标拒绝）
        synchronized (approvalDecisionLock) {
            WorkflowCheckpointStore.RunRecord cur = store.loadRun(threadId);
            if (cur == null) {
                return createMsg().setParam(RESULT, false)
                        .setParam("error", "no checkpoint for threadId=" + threadId);
            }
            String st = cur.status == null ? "" : cur.status;
            // abort 只改状态、不终止引擎：对 RUNNING 无意义且会被 finishRun 覆盖
            if ("RUNNING".equals(st)) {
                return createMsg().setParam(RESULT, false)
                        .setParam("error", "run is running; abort 不会终止正在执行的任务");
            }
            if ("COMPLETED".equals(st) || "ABORTED".equals(st) || "EXPIRED".equals(st)) {
                return createMsg().setParam(RESULT, false).setParam("error", "run is terminal: " + st);
            }
            boolean ok = store.abort(threadId);
            if (!ok) {
                return createMsg().setParam(RESULT, false)
                        .setParam("error", "abort failed: " + threadId);
            }
            // 工具路径正在等审批：abort 成功后再唤醒（按拒绝收口），避免面板 abort 后线程仍挂着
            ApprovalWaiter waiter = approvalWaiters.get(threadId);
            if (waiter != null) {
                waiter.rejected = true;
                waiter.latch.countDown();
            }
            return createMsg().setParam(RESULT, true)
                    .setParam("threadId", threadId)
                    .setParam("status", "ABORTED");
        }
    }

    /** 彻底删除用户数据（编排器经控制中心注册表发现本模块后按 phase 调用）。 */
    @Override
    public TLMsg purgeUserData(TLMsg request) {
        if (!"runtime".equals(request.getStringParam("phase", ""))) {
            return createMsg().setParam(RESULT, true).setParam("skipped", true);
        }
        WorkflowCheckpointStore store = getCheckpointStore();
        // 编排器（TLUserDataPurger）用 args 传 userId；直接调用可能走 systemArgs
        String userId = request.getStringParam("userId", "");
        if (userId.isEmpty()) userId = String.valueOf(request.getSystemParam("userId", ""));
        int purged = 0;
        if (store != null && !userId.isEmpty()) {
            store.purgeUser(userId);
            purged = 1;
        }
        // stateCleared 是编排器 runtime 阶段认识的计数字段（见 TLUserDataPurger.registryPhase）
        return createMsg().setParam(RESULT, true)
                .setParam("stateCleared", purged)
                .setParam("workflowRunsPurged", purged);
    }

    // ======================== Checkpoint：辅助 ========================

    /** threadId 来源：systemArgs 的 workflowThreadId/threadId 优先，再 args 同名参数。 */
    String resolveThreadId(TLMsg msg) {
        if (msg == null) return null;
        Object v = msg.getSystemParam(P_WORKFLOW_THREADID, null);
        if (v == null) v = msg.getSystemParam("threadId", null);
        if (v == null) v = msg.getParam(P_WORKFLOW_THREADID);
        if (v == null) v = msg.getParam("threadId");
        if (v == null) return null;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : s;
    }

    /**
     * 归属校验（fail-closed）：run 的 owner 与调用者 systemArgs.userId 必须一致。
     * 无用户标识创建的 run（编程式调用）不能"空对空全放行"——退化为会话绑定：
     * 双方 sessionId 必须非空且一致；owner 为空而调用方带用户标识同样拒绝。
     */
    private static boolean ownerMatches(WorkflowCheckpointStore.RunRecord run, TLMsg msg) {
        String caller = String.valueOf(msg.getSystemParam("userId", ""));
        String owner = run.ownerUserId == null ? "" : run.ownerUserId;
        if (!owner.isEmpty()) return owner.equals(caller);
        if (!caller.isEmpty()) return false;
        String ownerSid = run.sessionId == null ? "" : run.sessionId;
        String callerSid = String.valueOf(msg.getSystemParam(AI_P_SESSIONID, ""));
        return !ownerSid.isEmpty() && ownerSid.equals(callerSid);
    }

    private static String userIdOf(TLMsg input) {
        return stringSystemParam(input, "userId");
    }

    private static String stringSystemParam(TLMsg msg, String key) {
        if (msg == null) return "";
        Object v = msg.getSystemParam(key, "");
        return v == null ? "" : String.valueOf(v);
    }

    /** 引擎终态 → 运行状态（runs.status）。
     *  2026-12-31 审计1231-2：补 CYCLE_DETECTED→FAILED（旧实现走 RESULT=false 兜底成 PARTIAL，配置环
     *  错误被标成"可续的部分完成"）；DONE/PARTIAL 显式映射；只有未知/缺失 _workflow（非标准结果）
     *  才回退 RESULT 并记 WARN。引擎真实结果的 _workflow 恒有值（RUNNING→DONE/PARTIAL、
     *  INTERRUPTED、ERROR、WORKFLOW_TIMEOUT、CYCLE_DETECTED）。 */
    private String runStatusOf(TLMsg engineResult) {
        if (engineResult == null) return "FAILED";
        Object ns = engineResult.getParam("nodeStatus");
        String wf = ns instanceof Map ? String.valueOf(((Map<?, ?>) ns).get("_workflow")) : "";
        if ("ERROR".equals(wf) || "CYCLE_DETECTED".equals(wf)) return "FAILED";
        if ("INTERRUPTED".equals(wf)) return "INTERRUPTED";
        if ("WORKFLOW_TIMEOUT".equals(wf)) return "TIMEOUT";
        if ("DONE".equals(wf)) return "COMPLETED";
        if ("PARTIAL".equals(wf)) return "PARTIAL";
        if (!wf.isEmpty() && !"null".equals(wf)) {
            putLog("Workflow [" + name + "] runStatusOf: 未知 _workflow 状态 '" + wf
                    + "'，按 RESULT 兜底", LogLevel.WARN);
        }
        return engineResult.parseBoolean(RESULT, false) ? "COMPLETED" : "PARTIAL";
    }

    /** 从 Map 解析动态节点 */
    /** M-W1：运行级节点深拷贝（params/fieldReducers 新 Map），防并发运行共享可变节点对象。 */
    private static Map<String, TLWorkflowNode> copyNodesForRun(Map<String, TLWorkflowNode> src) {
        Map<String, TLWorkflowNode> out = new LinkedHashMap<>();
        if (src == null) return out;
        for (Map.Entry<String, TLWorkflowNode> e : src.entrySet())
            out.put(e.getKey(), copyNodeForRun(e.getValue()));
        return out;
    }

    private static TLWorkflowNode copyNodeForRun(TLWorkflowNode n) {
        if (n == null) return null;
        TLWorkflowNode c = new TLWorkflowNode(n.getId(), n.getType());
        c.setModule(n.getModule());
        c.setSameClassAs(n.getSameClassAs());
        c.setClassfile(n.getClassfile());
        c.setAction(n.getAction());
        c.setParams(n.getParams() == null ? new HashMap<>() : new HashMap<>(n.getParams()));
        c.setFieldReducers(n.getFieldReducers() == null ? new HashMap<>() : new HashMap<>(n.getFieldReducers()));
        c.setTimeout(n.getTimeout());
        c.setOnFailure(n.getOnFailure());
        c.setMaxRetries(n.getMaxRetries());
        c.setOnTimeout(n.getOnTimeout());
        c.setFallbackNodeId(n.getFallbackNodeId());
        return c;
    }

    private static List<TLWorkflowEdge> copyEdgesForRun(List<TLWorkflowEdge> src) {
        List<TLWorkflowEdge> out = new ArrayList<>();
        if (src == null) return out;
        for (TLWorkflowEdge e : src)
            if (e != null) out.add(new TLWorkflowEdge(e.getFrom(), e.getTo(), e.getCondition()));
        return out;
    }

    private Map<String, TLWorkflowNode> parseDynamicNodes(Map<String, Map<String, String>> nodeMaps) {
        Map<String, TLWorkflowNode> result = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, String>> e : nodeMaps.entrySet()) {
            Map<String, String> attrs = e.getValue();
            TLWorkflowNode node = new TLWorkflowNode();
            node.setId(e.getKey());
            String typeStr = attrs.getOrDefault("type", "AGENT").toUpperCase();
            try {
                node.setType(TLWorkflowNodeType.valueOf(typeStr));
            } catch (IllegalArgumentException iae) {
                // 不能静默退化成 AGENT：写 type="loop" 之类会得到一个普通 LLM 节点且毫无提示。
                // 跳过该节点，引用它的边会在后续校验里报"Edge references unknown node"
                putLog("Workflow dynamic node [" + e.getKey() + "] unknown type '" + typeStr
                        + "'，已跳过；可用: " + java.util.Arrays.toString(
                                TLWorkflowNodeType.values()), LogLevel.WARN);
                continue;
            }
            node.setModule(attrs.get("module"));
            node.setSameClassAs(attrs.get("sameClassAs"));
            node.setClassfile(attrs.get("classfile"));
            node.setAction(attrs.getOrDefault("action", "chat"));
            if (attrs.containsKey("timeout")) {
                try { node.setTimeout(Long.parseLong(attrs.get("timeout"))); }
                catch (NumberFormatException nfe) {
                    putLog("Workflow dynamic node [" + e.getKey() + "] invalid timeout: "
                            + attrs.get("timeout"), LogLevel.WARN);
                }
            }
            if (attrs.containsKey("onFailure"))
                node.setOnFailure(attrs.get("onFailure"));
            if (attrs.containsKey("onTimeout"))
                node.setOnTimeout(attrs.get("onTimeout"));
            if (attrs.containsKey("maxRetries")) {
                try { node.setMaxRetries(Integer.parseInt(attrs.get("maxRetries"))); }
                catch (NumberFormatException nfe) {
                    putLog("Workflow dynamic node [" + e.getKey() + "] invalid maxRetries: "
                            + attrs.get("maxRetries"), LogLevel.WARN);
                }
            }
            if (attrs.containsKey("fallbackNodeId"))
                node.setFallbackNodeId(attrs.get("fallbackNodeId"));

            // 额外参数（如 expression、审批节点的 message）存入 params
            Map<String, String> params = new HashMap<>(attrs);
            params.remove("type"); params.remove("module"); params.remove("action");
            params.remove("sameClassAs"); params.remove("classfile");
            params.remove("timeout"); params.remove("onTimeout"); params.remove("onFailure");
            params.remove("maxRetries"); params.remove("fallbackNodeId");
            if (!params.isEmpty()) node.setParams(params);

            result.put(e.getKey(), node);
        }
        return result;
    }

    /** 从 List&lt;Map&gt; 解析动态边 */
    private List<TLWorkflowEdge> parseDynamicEdges(List<Map<String, String>> edgeMaps) {
        List<TLWorkflowEdge> result = new ArrayList<>();
        for (Map<String, String> attrs : edgeMaps) {
            TLWorkflowEdge edge = new TLWorkflowEdge();
            edge.setFrom(attrs.get("from"));
            edge.setTo(attrs.get("to"));
            edge.setCondition(attrs.get("condition"));
            result.add(edge);
        }
        return result;
    }

    // ======================== NodeRunner 实现 ========================

    /** 控制节点执行：JOIN 交给 mergeNode 模块合并；APPROVAL 交给 approvalNode 模块判定。 */
    @Override
    public TLMsg runControlNode(TLWorkflowNode node, TLMsg nodeInput) {
        String id = node.getId();
        boolean approval = moduleApprovalParams.containsKey(id);
        boolean merge = moduleMergeReducers.containsKey(id);
        if (!approval && !merge) return null;   // 动态 type=JOIN/APPROVAL（无模块）→ 引擎内置
        try {
            Object module = getMyModule(id);
            if (!(module instanceof IObject)) return null;
            TLMsg req = createMsg();
            if (approval) {
                req.setAction("evaluate");
                if (nodeInput != null) req.addArgs(nodeInput.getArgs());  // upstream/upstreamInput/mergeFieldNames
                req.setParam("approvalApproved",
                        nodeInput != null && nodeInput.parseBoolean("approvalApproved", false));
            } else {
                req.setAction("merge");
                if (nodeInput != null) req.addArgs(nodeInput.getArgs());
            }
            return putMsg((IObject) module, req);
        } catch (Throwable t) {
            putLog("Workflow [" + name + "] control node " + id
                    + " 模块执行失败，回退引擎内置: " + t, LogLevel.WARN);
            return null;
        }
    }

    @Override
    public TLWorkflowEngine.NodeTask runAgentNode(TLWorkflowNode node, TLMsg nodeInput) {
        String nid = node.getId();
        TLMsg msg = createMsg()
                .setAction(node.getAction() != null ? node.getAction() : "chat")
                .setWaitFlag(false);
        // 节点线程异常兜底：ThreadTask 捕获后把异常交给 exceptionMsg（发给 fromWho=本模块），
        // 不配的话异常被静默吞掉、任务结果恒为 null（FAILED:fail 无原因、下游无失败占位）。
        // errToken 每次调用唯一：nodeErrors 是模块级 map，只按 nodeId 记会让同节点并发多 run 串错。
        String errToken = "nodeerr-" + java.util.UUID.randomUUID();
        msg.setSystemParam(EXCEPTIONMSG, createMsg().setAction(NODE_ERROR_ACTION)
                .setParam("nodeId", nid)
                .setParam("errToken", errToken));

        // 从 nodeInput 中取 userMessage
        Object upstreamListObj = nodeInput != null ? nodeInput.getParam("upstreamResponses") : null;
        boolean hasUpstream = upstreamListObj instanceof List && !((List) upstreamListObj).isEmpty();
        if (nodeInput != null) {
            // 先合并上游 args（注意 nodeInput args 里带原始 userMessage，
            // 若后合并会把构造好的提示词覆盖掉——必须先合并后覆盖）
            msg.addArgs(nodeInput.getArgs());
            // 调用方（工具执行器为 agent 工具构造）的 agentInput 信封属于整条工作流，不是节点自身输入：
            // 留着它会让节点 Agent 的 prepareChat 见到 agentInput 就渲染它当 userMessage（原始任务），
            // 覆盖下面算好的上游正文 userMessage → 下游节点看不到上游产出一律请求澄清
            //（2026-12-29 poemWorkflow judge/poetc 回归根因）。
            msg.removeParam(AI_P_AGENTINPUT);
            String userMessage = nodeInput.getStringParam("userMessage", "");
            // -> 顺序链数据流：上游产出正文合并进本节点的提示词。
            // 原始任务不前置——它是上游节点的职责，前置会误导下游
            //（如把"写诗"任务带给评判节点，评判节点也会去写诗）；
            // 下游职责由其 systemMessage 定义，任务指令可经 <modules> 条目的 task 参数声明
            if (hasUpstream) {
                StringBuilder sb = new StringBuilder();
                for (Object o : (List) upstreamListObj) sb.append(o).append("\n\n");
                userMessage = sb.toString().trim();
            }
            if (!userMessage.isEmpty()) {
                msg.setParam(AI_P_USERMESSAGE, userMessage);
            }
        }

        // 节点参数透传（temperature、systemMessage 等），运行时覆盖模块默认值。
        // merge.*（旧版遗留键，动态节点兼容过滤）、timeout/onTimeout/onFailure/maxRetries/
        // fallbackNodeId 是工作流控制参数——都不是业务消息参数，透传会把配置漏给下游 agent
        if (node.getParams() != null) {
            for (Map.Entry<String, String> e : node.getParams().entrySet()) {
                if (e.getKey().startsWith(TLWorkflowNode.MERGE_KEY_PREFIX)) continue;
                if (WORKFLOW_CONTROL_PARAMS.contains(e.getKey())) continue;
                if (e.getKey() != null && e.getKey().startsWith("_ui.")) continue;   // 可视化元数据：不传给 worker
                msg.setParam(e.getKey(), e.getValue());
            }
        }

        // 会话上下文透传：与 TLAgentGroup 同模式。rootSessionId 保持 stopByRoot 级联停止能力；
        // 节点用独立 sid（并行节点不互相污染 aiContext）。sid 照常继承父会话——链不断；
        // 历史是否跨运行累积由节点的 noHistory 配置控制（见 TLAiAgent）
        String baseSession = nodeInput != null ? String.valueOf(nodeInput.getSystemParam(AI_P_SESSIONID, "")) : "";
        String rootSid = nodeInput != null ? String.valueOf(nodeInput.getSystemParam("rootSessionId", "")) : "";
        if (!rootSid.isEmpty()) {
            msg.setSystemParam("rootSessionId", rootSid);
        }
        msg.setSystemParam(AI_P_SESSIONID, name + "_" + nid + ":"
                + (baseSession.isEmpty() ? System.currentTimeMillis() : baseSession));
        if (nodeInput != null && nodeInput.containsSystemParam("userId")) {
            msg.setSystemParam("userId", nodeInput.getSystemParam("userId", ""));
        }
        // 全链追踪：上游 roundId 透传——工作流节点的一轮就是上游（控制台）的一轮
        if (nodeInput != null && nodeInput.containsSystemParam(AI_P_ROUNDID)) {
            msg.setSystemParam(AI_P_ROUNDID, nodeInput.getSystemParam(AI_P_ROUNDID, ""));
        }
        // 副作用幂等：run scope + 节点 id（同 run 内该节点重跑/恢复重放共用同一 scope）
        if (nodeInput != null) {
            Object idemScopeObj = nodeInput.getSystemParam(AI_P_IDEMPOTENCY_SCOPE, null);
            String idemScope = idemScopeObj == null ? "" : String.valueOf(idemScopeObj).trim();
            if (!idemScope.isEmpty() && !"null".equals(idemScope))
                msg.setSystemParam(AI_P_IDEMPOTENCY_SCOPE, idemScope + ":" + nid);
        }
        // 动态编排递归深度 + 嵌套计划父链接（节点内再调 dynamic_agent 时用于深度守卫/计划归属）
        if (nodeInput != null) {
            Object dynDepth = nodeInput.getSystemParam(AI_P_DYNAMIC_DEPTH, null);
            if (dynDepth != null) msg.setSystemParam(AI_P_DYNAMIC_DEPTH, dynDepth);
            Object planIdObj = nodeInput.getSystemParam(AI_P_PLAN_ID, null);
            if (planIdObj != null && !String.valueOf(planIdObj).trim().isEmpty())
                msg.setSystemParam(AI_P_PARENT_PLAN_ID, String.valueOf(planIdObj).trim());
            // 过程汇报路由：节点 agent 的过程汇报回传给调用方 agent（逐级上传到会话 agent）
            for (String k : new String[]{TLAgentReport.P_REPORT_TO,
                    TLAgentReport.P_REPORT_PATH, TLAgentReport.P_REPORT_DEPTH}) {
                Object v = nodeInput.getSystemParam(k, null);
                if (v != null && !String.valueOf(v).isEmpty()) msg.setSystemParam(k, v);
            }
        }
        if (node.getParams() != null) {
            String uiTaskId = node.getParams().get("_ui.taskId");
            if (uiTaskId != null && !uiTaskId.isEmpty())
                msg.setSystemParam(AI_P_PARENT_TASK_ID, uiTaskId);
        }
        // 动态节点线程池隔离（按计划深度奇偶交替；池模块不存在时回退默认池，不拖垮批量节点）
        if (nodeThreadPool != null && !nodeThreadPool.isEmpty()) {
            int planDepth = 0;
            if (nodeInput != null) {
                Object pd = nodeInput.getSystemParam(AI_P_PLAN_DEPTH, null);
                if (pd != null) {
                    try { planDepth = Integer.parseInt(String.valueOf(pd).trim()); }
                    catch (NumberFormatException ignored) { }
                }
            }
            String pool = (planDepth % 2 == 0) ? nodeThreadPool : nodeThreadPoolOdd;
            if (pool != null && !pool.isEmpty() && nodePoolExists(pool))
                msg.setSystemParam(THREADPOOLNAME, pool);
        }

        // 节点 id 即模块名（<modules> 中定义），优先用已建好的私有实例；
        // 只挂 module= 的节点不走私有实例创建，直接落到下方工厂模块兜底分支。
        // 节点自身任务指令由 TLAiAgent 层统一处理（task 参数前置到 user 消息），此处无需重复
        TLMsg ret;
        TLBaseModule target = (TLBaseModule) modules.get(nid);
        if (target == null && !isModuleOnlyNode(node)) {
            target = (TLBaseModule) getMyModule(nid);
        }
        if (target != null) {
            ret = putMsg(target, msg);
        } else if (node.getModule() != null) {
            msg.setDestination(node.getModule());
            ret = putMsg(msg);
        } else {
            putLog("Workflow node [" + nid + "] has no module target", LogLevel.ERROR);
            return null;
        }

        if (ret != null && !ret.isNull(THREADPOOL_TASK)) {
            ThreadTask threadTask = (ThreadTask) ret.getParam(THREADPOOL_TASK);
            return new NodeTaskAdapter(threadTask, errToken);
        }
        return null;
    }

    /** ThreadTask → NodeTask 适配器（任务无结果时补记录到的节点异常原因） */
    private final class NodeTaskAdapter implements TLWorkflowEngine.NodeTask {
        private final ThreadTask task;
        private final String errKey;
        NodeTaskAdapter(ThreadTask task, String errKey) { this.task = task; this.errKey = errKey; }
        @Override public boolean isOver() { return task.isThreadOver(); }
        @Override public TLMsg getResult() { return nodeResultOrError(task.getResult(), errKey); }
        /** 与 TLToolExecutor 的取消同法：先标记结束（阻止排队中的任务再执行），再打断执行线程 */
        @Override public void cancel() { task.cancelTask(); task.interrupt(); }
    }

    /** 节点线程池模块是否存在（不存在时回退默认池；告警一次）。 */
    private boolean nodePoolExists(String poolName) {
        try {
            if (getExistintModule(poolName) != null) return true;
        } catch (Throwable ignored) { }
        if (missingPoolWarned.add(poolName))
            putLog("Workflow [" + name + "] 配置的节点线程池 [" + poolName
                    + "] 不存在，节点回退默认线程池", LogLevel.WARN);
        return false;
    }

    /** 工作流人读名称：配置 displayName，未配置回退模块名。 */
    private String workflowDisplayLabel() {
        String dn = trimToNull(getDisplayName());
        if (dn == null) dn = trimToNull(getName());
        return dn != null ? dn : "";
    }

    /**
     * 节点人读名称：优先节点参数/已建模块/&lt;modules&gt; 配置里的 displayName，
     * 只挂 module= 的节点回落目标模块 displayName，均未配置时回落节点 id。
     * 仅供进度展示，不参与路由/执行。
     */
    private String resolveNodeDisplayLabel(String nodeId, TLWorkflowNode node) {
        if (nodeId == null || nodeId.isEmpty()) return "";
        if ("_workflow".equals(nodeId)) return workflowDisplayLabel();
        if (node != null && node.getParams() != null) {
            String dn = trimToNull(node.getParams().get(MODULE_P_DISPLAYNAME));
            if (dn != null) return dn;
        }
        Object local = modules.get(nodeId);
        if (local instanceof TLBaseModule) {
            TLBaseModule m = (TLBaseModule) local;
            String dn = trimToNull(m.getDisplayName());
            if (dn != null && !dn.equals(m.getName())) return dn;
        }
        String configured = displayNameFromModuleConfig(nodeId);
        if (configured != null) return configured;
        String moduleName = node != null ? node.getModule() : null;
        if (moduleName != null && !moduleName.isEmpty()) {
            Object target = modules.get(moduleName);
            if (!(target instanceof TLBaseModule)) target = getModuleInFactory(moduleName);
            if (target instanceof TLBaseModule) {
                TLBaseModule m = (TLBaseModule) target;
                String dn = trimToNull(m.getDisplayName());
                if (dn != null && !dn.equals(m.getName())) return dn;
            }
            configured = displayNameFromModuleConfig(moduleName);
            if (configured != null) return configured;
        }
        return nodeId;
    }

    /** 从 &lt;modulesParams&gt;/&lt;modules&gt; 原始配置取 displayName（模块实例尚未创建时兜底）。 */
    private String displayNameFromModuleConfig(String moduleName) {
        if (moduleName == null) return null;
        if (modulesParams != null) {
            HashMap<String, String> p = modulesParams.get(moduleName);
            if (p != null) {
                String dn = trimToNull(p.get(MODULE_P_DISPLAYNAME));
                if (dn != null) return dn;
            }
        }
        if (modulesClass != null) {
            HashMap<String, String> p = modulesClass.get(moduleName);
            if (p != null) {
                String dn = trimToNull(p.get(MODULE_P_DISPLAYNAME));
                if (dn != null) return dn;
            }
        }
        return null;
    }

    private static String trimToNull(String value) {
        if (value == null) return null;
        value = value.trim();
        return value.isEmpty() ? null : value;
    }

    /**
     * 把引擎的节点状态发布到 msgBus（topic=workflowProgress）。
     * 每次运行一个实例：runId/input/节点表都是该次运行的快照，并发运行互不串。
     */
    private final class NodeProgressPublisher implements TLWorkflowEngine.NodeProgressListener {
        private final TLMsg input;
        private final Map<String, TLWorkflowNode> nodes;
        private final String runId;
        private final int totalNodes;

        NodeProgressPublisher(TLMsg input, Map<String, TLWorkflowNode> nodes, String runId) {
            this.input = input;
            this.nodes = nodes;
            this.runId = runId;
            this.totalNodes = nodes != null ? nodes.size() : 0;
        }

        @Override
        public void onNodeStatus(String nodeId, String status, long durationMs, String detail) {
            try {
                String sid = input != null
                        ? String.valueOf(input.getSystemParam(AI_P_SESSIONID, "")) : "";
                if (sid.isEmpty() && input != null)   // 兼容 sessionId 走 args 的编程式调用
                    sid = input.getStringParam(AI_P_SESSIONID, "");
                if (sid.isEmpty()) return;   // 无会话上下文：UI 无从路由，不推
                Object bus = getModuleInFactory("msgBus");
                if (!(bus instanceof IObject)) return;
                TLWorkflowNode node = nodes != null ? nodes.get(nodeId) : null;
                TLMsg evt = createMsg()
                        .setAction(WORKFLOW_PROGRESS_TOPIC)
                        .setParam("source", "workflow")
                        .setParam("workflowName", getName())
                        .setParam("workflowDisplayName", workflowDisplayLabel())
                        .setParam("workflowFamilyName", getFamilyName())
                        .setParam("runId", runId)
                        .setParam("nodeId", nodeId)
                        .setParam("nodeDisplayName", resolveNodeDisplayLabel(nodeId, node))
                        .setParam("nodeType", node != null ? node.getType().name()
                                : ("_workflow".equals(nodeId) ? "WORKFLOW" : ""))
                        .setParam("status", status)
                        .setParam("durationMs", durationMs)
                        .setParam("detail", detail != null ? detail : "")
                        .setParam("totalNodes", totalNodes)
                        .setParam("sessionId", sid)
                        .setParam("rootSessionId",
                                String.valueOf(input.getSystemParam("rootSessionId", "")))
                        .setParam("userId", String.valueOf(input.getSystemParam("userId", "")))
                        .setParam("roundId",
                                String.valueOf(input.getSystemParam(AI_P_ROUNDID, "")))
                        .setDestination(WORKFLOW_PROGRESS_TOPIC);
                // —— dynamic_agent 层级计划/分工进度元数据（仅 dynamic 计划触发的工作流才有 planId）——
                String planId = input != null ? strSys(input, AI_P_PLAN_ID) : "";
                if (!planId.isEmpty()) {
                    evt.setParam("planId", planId);
                    String rev = input != null ? strSys(input, AI_P_PLAN_REVISION) : "";
                    if (!rev.isEmpty()) {
                        try { evt.setParam("planRevision", Integer.parseInt(rev)); }
                        catch (NumberFormatException ignored) { }
                    }
                    String pdepth = input != null ? strSys(input, AI_P_PLAN_DEPTH) : "";
                    if (!pdepth.isEmpty()) {
                        try { evt.setParam("planDepth", Integer.parseInt(pdepth)); }
                        catch (NumberFormatException ignored) { }
                    }
                    String parentPlan = input != null ? strSys(input, AI_P_PARENT_PLAN_ID) : "";
                    if (!parentPlan.isEmpty()) evt.setParam("parentPlanId", parentPlan);
                    String parentTask = input != null ? strSys(input, AI_P_PARENT_TASK_ID) : "";
                    if (!parentTask.isEmpty()) evt.setParam("parentTaskId", parentTask);
                }
                if (node != null && node.getParams() != null) {
                    Map<String, String> np = node.getParams();
                    String taskId = np.get("_ui.taskId");
                    if (taskId != null && !taskId.isEmpty()) {
                        evt.setParam("taskId", taskId);
                        // 节点派生会话 id（与 runAgentNode 公式一致）：WebUI 据此把节点工具进度归到子任务卡片
                        evt.setParam("nodeSessionId", name + "_" + nodeId + ":" + sid);
                    }
                    putIfNonEmpty(evt, "groupId", np.get("_ui.groupId"));
                    putIfNonEmpty(evt, "groupTitle", np.get("_ui.groupTitle"));
                    putIfNonEmpty(evt, "groupPath", np.get("_ui.groupPath"));
                    putIfNonEmpty(evt, "parentId", np.get("_ui.parentId"));
                    putIfNonEmpty(evt, "agentLabel", np.get("_ui.agentLabel"));
                    String gt = np.get("_ui.groupTotal");
                    if (gt != null && !gt.isEmpty()) {
                        try { evt.setParam("groupTotal", Integer.parseInt(gt)); }
                        catch (NumberFormatException ignored) { }
                    }
                    String dep = np.get("_ui.depth");
                    if (dep != null && !dep.isEmpty()) {
                        try { evt.setParam("depth", Integer.parseInt(dep)); }
                        catch (NumberFormatException ignored) { }
                    }
                }
                putMsg((IObject) bus, evt);
            } catch (Throwable t) {
                try { putLog("workflow progress publish failed: " + t, LogLevel.DEBUG); }
                catch (Throwable ignored) {}
            }
        }

        private String strSys(TLMsg m, String key) {
            Object v = m.getSystemParam(key, null);
            return v == null ? "" : String.valueOf(v).trim();
        }

        private void putIfNonEmpty(TLMsg evt, String key, String val) {
            if (val != null && !val.isEmpty()) evt.setParam(key, val);
        }
    }

    // ======================== XML 配置解析 ========================

    protected class myConfig extends TLModuleConfig {
        private LinkedHashMap<String, TLWorkflowNode> nodes = new LinkedHashMap<>();
        private List<TLWorkflowEdge> edges = new ArrayList<>();
        /** <workflow><expression value="..."/> */
        private String expression;
        /** 检测到已废弃的顶层段/旧写法（启动 WARN、执行期 fail-fast） */
        private boolean legacyConfig;
        private boolean workflowSeen;

        public myConfig() {}
        public myConfig(String configFile, String configDir) {
            super(configFile, configDir);
        }

        public LinkedHashMap<String, TLWorkflowNode> getNodes() { return nodes; }
        public List<TLWorkflowEdge> getEdges() { return edges; }
        public String getExpression() { return expression; }
        public boolean hasLegacyConfig() { return legacyConfig; }
        public boolean sawWorkflow() { return workflowSeen; }

        @Override
        protected void myConfig(XmlPullParser xpp) {
            super.myConfig(xpp);
            try {
                switch (xpp.getName()) {
                    case "workflow":
                        parseWorkflow(xpp);
                        break;
                    // 旧写法彻底废弃：必须 WARN + 深度跳过，不能把嵌套的标准段交给框架解析
                    case "nodes":
                    case "edges":
                    case "approvals":
                    case "expression":
                    case "merges":
                        legacyConfig = true;
                        putLog("Workflow [" + name + "] 顶层 <" + xpp.getName()
                                + "> 已废弃，请移入 <workflow>（审批/合并节点改在 <modules>"
                                + " 用 approvalNode/mergeNode 声明）；已忽略", LogLevel.WARN);
                        skipElement(xpp);
                        break;
                }
            } catch (Throwable t) {
                putLog("TLAgentWorkflow config parse error: " + t, LogLevel.WARN);
            }
        }

        /**
         * 解析 &lt;workflow&gt;：只接受 expression/nodes/edges。
         * 必须完整消费到同 depth 的 END_TAG，否则内部的 params/modules 会被框架误解析。
         */
        private void parseWorkflow(XmlPullParser xpp) throws Throwable {
            if (workflowSeen) {
                putLog("Workflow [" + name + "] 重复 <workflow> 块，内容合并", LogLevel.WARN);
            }
            workflowSeen = true;
            int rootDepth = xpp.getDepth();
            while (true) {
                xpp.next();
                int ev = xpp.getEventType();
                if (ev == XmlPullParser.END_DOCUMENT) return;
                if (ev == XmlPullParser.END_TAG && xpp.getDepth() == rootDepth
                        && "workflow".equals(xpp.getName())) {
                    return;
                }
                if (ev != XmlPullParser.START_TAG || xpp.getDepth() != rootDepth + 1) continue;
                switch (xpp.getName()) {
                    case "expression":
                        parseExpression(xpp);
                        break;
                    case "nodes":
                        parseNodes(xpp);
                        break;
                    case "edges":
                        parseEdges(xpp);
                        break;
                    default:
                        putLog("Workflow [" + name + "] <workflow> 未知子段 <" + xpp.getName()
                                + ">，已忽略（<params>/<modules> 必须与 <workflow> 平级）",
                                LogLevel.WARN);
                        skipElement(xpp);
                }
            }
        }

        private void parseExpression(XmlPullParser xpp) {
            String v = xpp.getAttributeValue(null, "value");
            if (v == null || v.trim().isEmpty()) {
                putLog("Workflow [" + name + "] <expression> 缺少 value，已忽略", LogLevel.WARN);
                return;
            }
            if (expression != null) {
                putLog("Workflow [" + name + "] 重复 <expression>，后者覆盖", LogLevel.WARN);
            }
            expression = v.trim();
        }

        /** 按 START_TAG depth 消费一个元素（含自闭合），供未知段/旧段安全跳过。 */
        private void skipElement(XmlPullParser xpp) throws Throwable {
            int depth = xpp.getDepth();
            String tag = xpp.getName();
            while (true) {
                xpp.next();
                if (xpp.getEventType() == XmlPullParser.END_DOCUMENT) return;
                if (xpp.getEventType() == XmlPullParser.END_TAG
                        && xpp.getDepth() == depth && tag.equals(xpp.getName())) {
                    return;
                }
            }
        }

        private void parseNodes(XmlPullParser xpp) throws Throwable {
            int depth = xpp.getDepth();
            while (true) {
                xpp.next();
                if ((xpp.getEventType() == XmlPullParser.END_TAG
                        && xpp.getDepth() == depth && "nodes".equals(xpp.getName()))
                        || xpp.getEventType() == XmlPullParser.END_DOCUMENT)
                    break;
                if (xpp.getEventType() == XmlPullParser.START_TAG && xpp.getName().equals("node")) {
                    TLWorkflowNode node = new TLWorkflowNode();
                    String id = xpp.getAttributeValue(null, "id");
                    if (id == null || id.trim().isEmpty()) {
                        // 缺 id 的节点不能进表（nodes.put(null, node) 会污染图/后续 NPE）
                        putLog("Workflow [" + name + "] <node> 缺少 id，已跳过", LogLevel.WARN);
                        continue;
                    }
                    node.setId(id);

                    String typeStr = xpp.getAttributeValue(null, "type");
                    if (typeStr != null) {
                        try {
                            node.setType(TLWorkflowNodeType.valueOf(typeStr.toUpperCase()));
                        } catch (IllegalArgumentException e) {
                            putLog("Workflow [" + name + "] node [" + id + "] unknown type '"
                                    + typeStr + "'，已跳过；可用: " + java.util.Arrays.toString(
                                            TLWorkflowNodeType.values()), LogLevel.WARN);
                            continue;
                        }
                    }

                    node.setModule(xpp.getAttributeValue(null, "module"));
                    node.setSameClassAs(xpp.getAttributeValue(null, "sameClassAs"));
                    node.setClassfile(xpp.getAttributeValue(null, "classfile"));
                    String action = xpp.getAttributeValue(null, "action");
                    if (action != null) node.setAction(action);

                    // 解析 <param> 子元素
                    Map<String, String> params = new HashMap<>();
                    parseParams(xpp, "node", params);
                    node.setParams(params);

                    if (params.containsKey("timeout")) {
                        try { node.setTimeout(Long.parseLong(params.get("timeout"))); }
                        catch (NumberFormatException e) {
                            putLog("Workflow node [" + id + "] invalid timeout: "
                                    + params.get("timeout"), LogLevel.WARN);
                        }
                    }
                    if (params.containsKey("onFailure"))
                        node.setOnFailure(params.get("onFailure"));
                    if (params.containsKey("onTimeout"))
                        node.setOnTimeout(params.get("onTimeout"));
                    if (params.containsKey("maxRetries")) {
                        try { node.setMaxRetries(Integer.parseInt(params.get("maxRetries"))); }
                        catch (NumberFormatException e) {
                            putLog("Workflow node [" + id + "] invalid maxRetries: "
                                    + params.get("maxRetries"), LogLevel.WARN);
                        }
                    }
                    if (params.containsKey("fallbackNodeId"))
                        node.setFallbackNodeId(params.get("fallbackNodeId"));

                    nodes.put(id, node);
                }
            }
        }

        private void parseEdges(XmlPullParser xpp) throws Throwable {
            int depth = xpp.getDepth();
            while (true) {
                xpp.next();
                if ((xpp.getEventType() == XmlPullParser.END_TAG
                        && xpp.getDepth() == depth && "edges".equals(xpp.getName()))
                        || xpp.getEventType() == XmlPullParser.END_DOCUMENT)
                    break;
                if (xpp.getEventType() == XmlPullParser.START_TAG && xpp.getName().equals("edge")) {
                    TLWorkflowEdge edge = new TLWorkflowEdge();
                    edge.setFrom(xpp.getAttributeValue(null, "from"));
                    edge.setTo(xpp.getAttributeValue(null, "to"));
                    edge.setCondition(xpp.getAttributeValue(null, "condition"));
                    edges.add(edge);
                }
            }
        }

        /** 解析 node 下的 <param> 子元素 */
        private void parseParams(XmlPullParser xpp, String parentTag,
                                  Map<String, String> params) throws Throwable {
            int depth = xpp.getDepth();
            while (true) {
                xpp.next();
                if (xpp.getEventType() == XmlPullParser.END_DOCUMENT) break;
                if (xpp.getEventType() == XmlPullParser.END_TAG
                        && xpp.getDepth() == depth
                        && xpp.getName().equals(parentTag)) {
                    break;
                }
                if (xpp.getEventType() == XmlPullParser.START_TAG && xpp.getName().equals("param")) {
                    String key = xpp.getAttributeValue(null, "name");
                    String value = xpp.getAttributeValue(null, "value");
                    if (key != null) params.put(key, value != null ? value : "");
                }
            }
        }

        private boolean isEndTag(XmlPullParser xpp, String tagName)
                throws org.xmlpull.v1.XmlPullParserException {
            return xpp.getEventType() == XmlPullParser.END_TAG && xpp.getName().equals(tagName);
        }
    }
}
