package cn.tianlong.tlobject.aiagent.skill.builtin;

import cn.tianlong.tlobject.aiagent.TLAgentEvent;
import cn.tianlong.tlobject.aiagent.TLAgentResult;
import cn.tianlong.tlobject.aiagent.TLAgentReport;
import cn.tianlong.tlobject.aiagent.TLBaseSkill;
import cn.tianlong.tlobject.aiagent.TLConversationHistory;
import cn.tianlong.tlobject.aiagent.workflow.TLAgentWorkflow;
import cn.tianlong.tlobject.aiagent.workflow.TLWorkflowEngine;
import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOError;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 动态任务编排技能（函数名由配置 {@code skillName="dynamic_agent"} 生效）。
 *
 * <p>把「复杂任务 → LLM 动态拆解 → 落盘计划 → 按依赖并行调度执行 → 回写进度/结果 → 可续跑」
 * 这条链路做成一个对主控暴露的工具，现有 Agent 代码零改动：</p>
 * <ul>
 *   <li><b>分解</b>：调 LLM（借 providerAgent 的 provider，经消息 LLM_COMPLETION）把 task 拆成
 *       带 id/instruction/deps/agent 的子任务；输出 JSON，校验 id/依赖/环/数量，不合法重试一次。</li>
 *   <li><b>状态（todo+plan 结合）</b>：结构化计划 JSON 落盘
 *       {@code {dataDir}/{userId}/tasks/{sessionId}.json}（plan 的 id/deps/status/result 语义），
 *       同时渲染成 todo 同款 markdown 写 {@code {sessionId}.md} 并推 msgBus todoEvent
 *       （WebUI 任务清单条零改动复用）。计划按 user+人类会话归属（biz: 派生会话归 rootSessionId）。</li>
 *   <li><b>执行</b>：把待执行子任务转成工作流动态节点/边（子任务 id → 节点 id = planId_taskId，
 *       deps → edges），经 {@code doWorkflow} 消息交给一个工厂级 TLAgentWorkflow 实例执行——
 *       依赖调度/并行/超时/每节点独立会话 id/节点进度都由工作流引擎提供，节点用
 *       sameClassAs + configfile 指向现有 Agent 配置（默认通用 worker，可选 fileAgent/codeAgent）。</li>
 *   <li><b>记录/续跑</b>：工作流返回的 nodeStatus/nodeOutputs 回写每个任务 status/result/error，
 *       节点产出的 files/deletedFiles 汇总透传给父轮（下载框归集）。中断/超时未完成的任务保留
 *       pending，下次 {@code resume=true}（或同会话 task 为空）只重跑未完成任务，已完成不重跑；
 *       上次停在 running 的任务恢复为 pending 重跑。</li>
 * </ul>
 *
 * <h3>消息接口（SKILL_EXECUTE）</h3>
 * <pre>{@code
 *   {task: "复杂任务描述（自包含目标/上下文/完成判据）"}   → 新建计划并执行
 *   {resume: true}                                          → 续跑当前会话未完成的计划
 * }</pre>
 * 会话/用户标识经 systemArgs 传入（执行器已接线）：sessionId / rootSessionId / userId / roundId。
 *
 * <p>身份/路径净化复用 {@link TLTodoSkill#sanitizeId}；落盘路径在 data 目录下（彻底删除用户数据
 * 会自动清理）。写盘用同目录临时文件 + 原子替换。</p>
 */
public class TLDynamicAgentSkill extends TLBaseSkill {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final String WORKER_DEFAULT_CATALOG =
            "worker|aiagent|dynamicWorker_config.xml|通用执行助手（默认）：可读写文件、访问网页、委托公共 Agent 等，适合分析/整理/写作类子任务";
    /** 清单树层级硬上限（maxDepth 配置值钳制到 1..5） */
    static final int MAX_DEPTH_HARD = 5;
    /** 递归分解（dynamic_agent 嵌套）深度硬上限（maxNestedDepth 配置值钳制到 1..5） */
    static final int MAX_NESTED_DEPTH_HARD = 5;

    private String providerAgent = "aiagent_master";
    private String providerModule = "";
    private String workflowModule = "dynamicWorkflow";
    private String dataDir = "data";
    private int maxTasks = 8;
    /** 单个计划内清单树最大层级（根=1）：按复杂度自适应；1=只允许扁平叶子（不分组） */
    private int maxDepth = 3;
    /** 单个计划总条目预算（含容器）；<=0 时派生为 maxTasks*2，且不小于 maxTasks */
    private int maxItems = 0;
    /** 递归分解（dynamic_agent 嵌套）深度上限：1=仅主控可调（等同龙小智 1 级）；2=允许 worker 再分解一层；默认 3 */
    private int maxNestedDepth = 3;
    /** 嵌套调用（depth>=1）创建的 dynamic workflow 并发上限（顶层仍用 dynamicWorkflow_config 的 maxParallel） */
    private int nestedMaxParallel = 4;
    private int nodeTimeoutMs = 600000;
    /** 每节点迭代预算（>0 时以节点 attrs `maxToolCallIterations` 覆盖目标 agent 配置；0=不覆盖沿用目标配置） */
    private int nodeMaxToolCallIterations = 0;
    /** 单叶规模校验：instruction 中显式标注的源码行数合计上限（0=不校验；默认 3000 行） */
    private int maxLeafLines = 3000;
    /** 单叶规模校验：instruction 中提及的文件数/条目上限（0=不校验；默认 16 个） */
    private int maxLeafFiles = 16;
    private int decomposeMaxTokens = 2048;
    private String decomposeModel = "";
    private String agentCatalog = "";
    /** 节点 Agent 工具管理器类（节点参数注入；默认 userToolManager——子任务也能用用户个人工具/公共工具偏好；空=不注入用配置自带） */
    private String nodeToolManagerClass = "userToolManager";
    /**
     * 本次调用解析到的 workflow 模块 familyName（节点注册键前缀；注销时用）。
     * N-09：原为实例字段——同步调用与异步后台线程并发读写会互相覆盖，按错误家族注销导致
     * 注册表实例泄漏；改为 per-call ThreadLocal（调用线程内 invokeWorkflow 写入，finally 读取后移除），
     * 测试/未解析到则回退 workflowModule。
     */
    private final ThreadLocal<String> wfFamilyHolder = new ThreadLocal<>();
    private int maxResultChars = 3000;
    private int maxTotalChars = 16000;
    private int decomposeMaxAttempts = 2;

    // ======================== 异步投递（后台执行 + 事件回传） ========================
    /** 异步取消动作名（通用契约默认值；ChatTurn 收尾/取消时发到本技能模块，参数 asyncHandle） */
    public static final String ACTION_CANCEL_ASYNC = "cancelAsync";
    /** 异步投递模式：off=不同步走后台、auto=按规模自动（默认）、on=总是异步；嵌套深度>0 始终同步 */
    private String asyncMode = "auto";
    /** auto 模式规模阈值：可执行叶子数 >= 该值转异步（默认 3） */
    private int asyncMinTasks = 3;
    /** 异步后台执行线程池大小（同技能并发后台计划数上限） */
    private int asyncMaxConcurrent = 4;
    /** 异步计划运行中的进展事件最小间隔（ms；0=不发进展事件，只在终态通知一次） */
    private long asyncProgressIntervalMs = 15000L;
    /** 后台执行线程池（懒创建；daemon 线程） */
    private volatile ExecutorService asyncExecutor;
    /** 运行中的异步计划：runKey（计划文件规范路径）→ 运行句柄 */
    private final Map<String, AsyncPlanRun> asyncRuns = new ConcurrentHashMap<>();
    /** M-S4：同会话计划文件互斥锁（64 条纹；包住「活动计划检查→归档→落盘→executePlan/异步登记」整段） */
    private final Object[] planLocks = createPlanLocks();
    private static Object[] createPlanLocks() {
        Object[] a = new Object[64];
        for (int i = 0; i < a.length; i++) a[i] = new Object();
        return a;
    }
    private Object planLockFor(String runKey) {
        int h = runKey == null ? 0 : runKey.hashCode() & 0x7fffffff;
        return planLocks[h % planLocks.length];
    }

    public TLDynamicAgentSkill() {
        super();
    }

    public TLDynamicAgentSkill(String name) {
        super(name);
    }

    public TLDynamicAgentSkill(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }

    @Override
    protected void setModuleParams() {
        super.setModuleParams();
        if (params != null) {
            if (params.get("providerAgent") != null) providerAgent = params.get("providerAgent").trim();
            if (params.get("providerModule") != null) providerModule = params.get("providerModule").trim();
            if (params.get("workflowModule") != null) workflowModule = params.get("workflowModule").trim();
            if (params.get("dataDir") != null && !params.get("dataDir").trim().isEmpty())
                dataDir = params.get("dataDir").trim();
            // 单计划任务总数上限：完全由参数 maxTasks 控制（默认 8，下界 1）——不设硬上限，
            // 按机器性能/需求调大（注意节点模块在开跑前一次性建好，越大内存/初始化耗时越高）。
            maxTasks = intParam(params.get("maxTasks"), maxTasks);
            if (maxTasks < 1) maxTasks = 1;
            // 清单树层级（按复杂度自适应拆几级）：默认 3，钳 1..5
            maxDepth = intParam(params.get("maxDepth"), maxDepth);
            if (maxDepth < 1) maxDepth = 1;
            if (maxDepth > MAX_DEPTH_HARD) maxDepth = MAX_DEPTH_HARD;
            // 总条目预算（含分组容器）：<=0 默认 maxTasks*2，不小于 maxTasks
            maxItems = intParam(params.get("maxItems"), maxItems);
            if (maxItems <= 0) maxItems = maxTasks * 2;
            if (maxItems < maxTasks) maxItems = maxTasks;
            // 递归分解深度上限（dynamic_agent 嵌套层数）：默认 3（允许两层嵌套）；1=仅主控可调
            maxNestedDepth = intParam(params.get("maxNestedDepth"), maxNestedDepth);
            if (maxNestedDepth < 1) maxNestedDepth = 1;
            if (maxNestedDepth > MAX_NESTED_DEPTH_HARD) maxNestedDepth = MAX_NESTED_DEPTH_HARD;
            nestedMaxParallel = intParam(params.get("nestedMaxParallel"), nestedMaxParallel);
            if (nestedMaxParallel < 1) nestedMaxParallel = 1;
            if (nestedMaxParallel > 8) nestedMaxParallel = 8;
            nodeTimeoutMs = intParam(params.get("nodeTimeoutMs"), nodeTimeoutMs);
            if (nodeTimeoutMs < 0) nodeTimeoutMs = 0;
            nodeMaxToolCallIterations = intParam(params.get("nodeMaxToolCallIterations"), nodeMaxToolCallIterations);
            if (nodeMaxToolCallIterations < 0) nodeMaxToolCallIterations = 0;
            // 单叶任务规模校验（防拆得太粗：大模块整包塞给一个叶子，撞 token/步数上限必失败）
            maxLeafLines = intParam(params.get("maxLeafLines"), maxLeafLines);
            if (maxLeafLines < 0) maxLeafLines = 0;
            maxLeafFiles = intParam(params.get("maxLeafFiles"), maxLeafFiles);
            if (maxLeafFiles < 0) maxLeafFiles = 0;
            decomposeMaxTokens = intParam(params.get("decomposeMaxTokens"), decomposeMaxTokens);
            if (decomposeMaxTokens < 256) decomposeMaxTokens = 256;
            if (params.get("decomposeModel") != null) decomposeModel = params.get("decomposeModel").trim();
            if (params.get("agentCatalog") != null) agentCatalog = params.get("agentCatalog");
            if (params.get("nodeToolManagerClass") != null)
                nodeToolManagerClass = params.get("nodeToolManagerClass").trim();
            maxResultChars = intParam(params.get("maxResultChars"), maxResultChars);
            if (maxResultChars < 200) maxResultChars = 200;
            maxTotalChars = intParam(params.get("maxTotalChars"), maxTotalChars);
            if (maxTotalChars < 1000) maxTotalChars = 1000;
            decomposeMaxAttempts = intParam(params.get("decomposeMaxAttempts"), decomposeMaxAttempts);
            if (decomposeMaxAttempts < 1) decomposeMaxAttempts = 1;
            if (decomposeMaxAttempts > 3) decomposeMaxAttempts = 3;
            // 异步投递：off/auto/on；auto 阈值、后台线程池大小、进展事件最小间隔
            if (params.get("asyncMode") != null) {
                String m = params.get("asyncMode").trim().toLowerCase(java.util.Locale.ROOT);
                if ("off".equals(m) || "auto".equals(m) || "on".equals(m)) asyncMode = m;
            }
            asyncMinTasks = intParam(params.get("asyncMinTasks"), asyncMinTasks);
            if (asyncMinTasks < 1) asyncMinTasks = 1;
            asyncMaxConcurrent = intParam(params.get("asyncMaxConcurrent"), asyncMaxConcurrent);
            if (asyncMaxConcurrent < 1) asyncMaxConcurrent = 1;
            if (asyncMaxConcurrent > 16) asyncMaxConcurrent = 16;
            if (params.get("asyncProgressIntervalMs") != null) {
                try {
                    long v = Long.parseLong(params.get("asyncProgressIntervalMs").trim());
                    if (v >= 0) asyncProgressIntervalMs = v;
                } catch (NumberFormatException ignored) { }
            }
        }
        if (skillDescription == null || skillDescription.isEmpty()) {
            skillDescription = "把复合任务动态拆解为带依赖的子任务，并调度子 Agent 按依赖并行执行；"
                    + "任务分解与执行进度落盘（WebUI 任务清单同步显示），可续跑。"
                    + "适用且必须使用的场景（按任务结构判断，不需要用户明说「拆分/并行/分别/各自」——用户通常只给目标，是否拆解由你主动决定）："
                    + "任务包含 2 个及以上可独立处理的对象/部分，处理后需要汇总/合并/对比（多组文件、多份材料、多主题/模块/方案/章节/表格等，用户只说「整理一下这些」「帮我看看这几份」「把这些合并/整理成…」也算；即使只有两三份小文件也适用，用户要求分别处理再汇总/合并时必须使用，不要自己读完后逐个硬写）；"
                    + "可拆出 2 个及以上彼此独立、能同时推进的子任务（即使每一步都有现成 fileAgent/codeAgent 可用，也应统一编排并行，不要串行逐个委托）；"
                    + "需要多个子 Agent/工具协同且拆解不确定的复杂任务（综合调研、检查多个模块并汇总报告）。"
                    + "不适用于只有一个对象/交付物的简单串行流程（如「先写内容再导出 Word/Excel」、几次连续文件读写等步骤明确且不需要并行的多步任务）——这类用 todo 清单 + 直接调用工具/委托现有 Agent 即可，不要调用本工具；真正的单一动作直接做。"
                    + "这类多对象/可并行任务不要自己用 todo + fileAgent/file_operation 逐步硬做，应调用本工具统一拆解并并行执行。"
                    + "推荐用法：你先按 tasks 参数说明把任务拆成 tasks 一并传入（task=目标/上下文/完成判据），工具不会再调内部拆解 LLM；"
                    + "不传 tasks 时工具内部自动拆解兜底。task 仍建议填写（作为计划目标与工作流初始输入）。"
                    + "resume=true=继续当前会话未完成的计划（不用带 task/tasks）。"
                    + "按复杂度自适应层级（简单任务 1 级扁平即可；必要时用 subtasks 逐层展开，最多 3 级）；"
                    + "复杂子任务可由 worker 再递归调用 dynamic_agent（深度上限 maxNestedDepth）；"
                    + "fromTodo=true=直接按当前会话未完成的 todo 清单执行（可选）。"
                    + "多子任务/带依赖的较大计划会自动以后台异步方式派发：调用立即返回『已异步派发』及 handle，"
                    + "子任务在后台继续执行并通过【异步任务进展/完成/失败】事件通知——收到终态事件后再汇总结果，"
                    + "不要重复调用或轮询；是否异步由工具内部按配置与计划规模自动决定（无需也不能通过调用参数控制；嵌套调用始终同步）；"
                    + "cancelAsync=true 取消当前会话正在后台执行的计划。";
        }
        if (parameterSchema == null || parameterSchema.isEmpty()) {
            parameterSchema = new LinkedHashMap<>();
            Map<String, Object> taskProp = new LinkedHashMap<>();
            taskProp.put("type", "string");
            taskProp.put("description", "任务目标/上下文/文件路径/完成判据（自包含）；提供 tasks 时作为计划目标与工作流初始输入；"
                    + "不提供 tasks 时工具内部自动拆解；resume=true 时可不填");
            parameterSchema.put("task", taskProp);

            parameterSchema.put("tasks", buildTasksParamSchema());

            Map<String, Object> resumeProp = new LinkedHashMap<>();
            resumeProp.put("type", "boolean");
            resumeProp.put("description", "true=继续当前会话未完成的动态任务计划（无需带 task/tasks）");
            parameterSchema.put("resume", resumeProp);

            Map<String, Object> retryFailedProp = new LinkedHashMap<>();
            retryFailedProp.put("type", "boolean");
            retryFailedProp.put("description", "与 resume=true 一起使用：把上次失败（及因上游失败被跳过的）任务重置为待执行并重跑；"
                    + "已完成的任务保留不重跑（用于失败重试，避免整批重新派发）");
            parameterSchema.put("retryFailed", retryFailedProp);

            Map<String, Object> fromTodoProp = new LinkedHashMap<>();
            fromTodoProp.put("type", "boolean");
            fromTodoProp.put("description", "true=直接按当前会话未完成的 todo 清单执行（task/tasks 为空且清单存在时生效；"
                    + "清单未完成条目作为顶层任务，默认 worker 执行）");
            parameterSchema.put("fromTodo", fromTodoProp);

            // 注意：不再暴露 async 调用参数——异步/同步决策完全由技能内部 asyncMode 配置 + 计划规模
            // （叶子数/串行依赖/层级）+ 嵌套深度/事件端点守卫决定；模型即使自行编造 async 参数也会被忽略。

            Map<String, Object> cancelAsyncProp = new LinkedHashMap<>();
            cancelAsyncProp.put("type", "boolean");
            cancelAsyncProp.put("description", "true=取消当前会话正在后台执行的异步动态计划（无需传 task/tasks）");
            parameterSchema.put("cancelAsync", cancelAsyncProp);
        }
    }

    /**
     * 主控自拆任务的参数 schema（嵌套 array/items/object）：说明里带规划规则与可用执行代理目录
     * （来自 agentCatalog），主控照此拆好 tasks 传入后工具跳过内部拆解 LLM；不传则内部兜底拆解。
     * JSON Schema 用标准 object 级 required 数组（TLFunctionDefinition.fromSkill 会原样透传嵌套结构）。
     */
    private Map<String, Object> buildTasksParamSchema() {
        Map<String, AgentType> catalog = parseCatalog();
        String defaultAlias = defaultAlias(catalog);
        StringBuilder aliases = new StringBuilder();
        for (AgentType at : catalog.values()) {
            if (aliases.length() > 0) aliases.append("；");
            aliases.append(at.alias).append("=").append(at.description);
        }
        StringBuilder desc = new StringBuilder();
        desc.append("【推荐由主控自己先拆解任务再把结果数组传入本参数；不传时工具内部自动拆解】");
        desc.append("元素结构 {id,title,instruction,deps,agent,subtasks?}：");
        desc.append("1) 按复杂度自适应层级（最多 ").append(maxDepth).append(" 级）：简单任务保持 1 级——直接给可执行叶子（不要 subtasks），甚至只有 1 项；只有当某一项本身是一组可并行的子任务时才在该项下加 subtasks 再拆一层；仅当子组自身还有并行结构才继续到第 3 级。不要为装饰/单个子任务的链/无必要中间步骤建组。");
        desc.append("2) 叶子任务总计 1~").append(maxTasks).append(" 个（总条目 ≤ ").append(maxItems).append("，含分组项）；id 仅字母/数字/下划线/连字符且以字母开头（如 t1、g1），全计划唯一；");
        desc.append("3) 分组项（带 subtasks 的项）只需要 id/title（可省略 instruction/agent），不执行、只汇总子项状态；叶子必须有 instruction；");
        desc.append("4) title 是给用户看的简短任务标签（3~5 个词/短语）；每个叶子只看到自己的 instruction（以及上游已完成任务的结果），看不到原始任务全文或其他子任务指令——所有叶子的 instruction 必须自包含背景/输入/动作/完成判据（子任务会话从空白上下文开始），有依赖的还要说明如何使用上游结果；");
        desc.append("4b) 完成判据写可直接确认的简单条件（文件已写入/包含指定小节/给出结论）；不要写需要精确统计或写脚本核验的约束（如精确字数 150~250、无 emoji、逐字节校验），除非用户明确要求——执行代理没有通用代码执行能力，反复核对会耗尽迭代上限；");
        desc.append("5) 没有依赖的并行执行；只有真正需要另一个任务结果时才在 deps 写它（叶子 id，或分组项 id = 依赖该组全部叶子），不能成环；");
        desc.append("6) instruction 简短可直接执行：写明输入/输出文件精确路径；不要额外加「清点目录/生成中间清单/写校验报告」步骤（除非用户明确要求），不要自行加码用户没要求的编码/BOM/字节级/备份改名约束；下游可直接读源文件，不要求先生成中间清单文件；");
        desc.append("6b) 保持 tasks 参数精简：每条 instruction 控制在约 150 字以内，通用要求只写在 task 字段一次（或先写进工作区说明文件、各 instruction 引用该文件路径），不要把同一段通用要求复制进每个叶子 instruction——整份 tasks 过长会超出单次输出上限被截断，导致整次 dynamic_agent 调用失败；");
        desc.append("7) 只操作任务给出的目录/文件或用户工作区相关路径，不要搜索上级目录/整个工作区；");
        desc.append("8) agent 从可用执行代理中选择（叶子不填默认 ").append(defaultAlias).append("）：").append(aliases).append("；");
        desc.append("9) 简单任务不必事事分派——能一项直接做完就给 1 项叶子。");
        desc.append("10) 单叶规模硬上限：单个叶子任务源码总量 ≤ 约 ").append(maxLeafLines).append(" 行、≤ ")
                .append(maxLeafFiles).append(" 个文件（按 instruction 里标注的文件/行数估算，超限会被工具拒绝并要求重拆、不落盘不执行）；"
                        + "单个 >1500 行的大文件必须按行段拆成多个叶子任务（instruction 写明行段，如「第 1-2800 行」「第 2801-5590 行」）；"
                        + "instruction 里要求执行代理先用 search/grep 定位，再按 offset/limit 精读关键段（禁止整文件逐段通读、禁止重复读已读过的内容）；");
        desc.append("11) 产出多份分报告的任务（审计/调研/多文件分析等）：增加一个汇总叶子任务（deps 指向全部报告叶子），要求读取各分报告文件去重合并成最终报告，并对关键结论做跨文件交叉核对（调用链/接口契约/双实现对称性等）；");

        Map<String, Object> tasksProp = new LinkedHashMap<>();
        tasksProp.put("type", "array");
        tasksProp.put("description", desc.toString());
        tasksProp.put("items", taskItemSchema(1, catalog, defaultAlias));
        return tasksProp;
    }

    /** 按 maxDepth 显式逐层展开的嵌套任务项 schema（不递归 $ref/anyOf，保证工具定义 token 有界）。 */
    private Map<String, Object> taskItemSchema(int level, Map<String, AgentType> catalog, String defaultAlias) {
        Map<String, Object> itemSchema = new LinkedHashMap<>();
        itemSchema.put("type", "object");
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("id", propSchema("string", "任务 id（字母/数字/下划线/连字符，字母开头，全计划唯一，如 t1）"));
        props.put("title", propSchema("string", "给用户看的简短标题（3~5 个词）"));
        props.put("instruction", propSchema("string",
                level == 1
                        ? "给执行代理的完整任务说明（含输入路径、动作、完成判据）；分组项（有 subtasks）可省略"
                        : "叶子任务必填：完整任务说明（子任务会话从空白上下文开始，含输入路径、动作、完成判据）"));
        Map<String, Object> depsProp = new LinkedHashMap<>();
        depsProp.put("type", "array");
        depsProp.put("items", propSchema("string", "依赖的任务 id"));
        depsProp.put("description", "依赖的任务 id 列表（叶子 id；或分组项 id=依赖该组全部叶子）；没有依赖给空数组 []");
        props.put("deps", depsProp);
        props.put("agent", propSchema("string", "执行代理别名（" + catalogAliases(catalog) + "；不填默认 " + defaultAlias + "）"));
        if (level < maxDepth) {
            Map<String, Object> subProp = new LinkedHashMap<>();
            subProp.put("type", "array");
            subProp.put("description", "可选：仅在「这一项本身是一组可并行的子任务」时把该项再拆为子任务（叶子仍受总叶子预算限制）；简单项不要加");
            subProp.put("items", taskItemSchema(level + 1, catalog, defaultAlias));
            props.put("subtasks", subProp);
        }
        itemSchema.put("properties", props);
        itemSchema.put("required", new ArrayList<>(java.util.Arrays.asList("id")));
        return itemSchema;
    }

    private static Map<String, Object> propSchema(String type, String desc) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("description", desc);
        return m;
    }

    private static String catalogAliases(Map<String, AgentType> catalog) {
        StringBuilder sb = new StringBuilder();
        for (String alias : catalog.keySet()) {
            if (sb.length() > 0) sb.append("/");
            sb.append(alias);
        }
        return sb.toString();
    }

    // ======================== 执行入口 ========================

    /** 通用异步取消动作：ChatTurn 收尾/取消时按 asyncHandle 发来（默认动作 cancelAsync）。 */
    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        if (msg != null && ACTION_CANCEL_ASYNC.equals(msg.getAction())) {
            return guard(ACTION_CANCEL_ASYNC, () -> handleCancelAsync(msg));
        }
        return super.checkMsgAction(fromWho, msg);
    }

    /** 取消后台异步计划（按 handle=planId 找到运行中的计划并中断其后台线程）。 */
    private TLMsg handleCancelAsync(TLMsg msg) {
        String handle = asStr(msg.getParam("asyncHandle", msg.getParam("handle", "")), "").trim();
        if (handle.isEmpty())
            return createMsg().setParam(RESULT, false).setParam("error", "missing asyncHandle");
        AsyncPlanRun target = null;
        for (AsyncPlanRun run : asyncRuns.values()) {
            if (run.active && handle.equals(run.planId)) {
                target = run;
                break;
            }
        }
        if (target == null)
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "no active async plan: " + handle);
        boolean ok = cancelAsyncRun(target);
        return createMsg().setParam(RESULT, ok)
                .setParam("planId", handle)
                .setParam("error", ok ? "" : "plan already finished");
    }

    @Override
    @SuppressWarnings("unchecked")
    protected TLMsg execute(Object fromWho, TLMsg msg) {
        try {
            Map<String, Object> input = (Map<String, Object>) msg.getMapParam(
                    AI_P_SKILLINPUT, new LinkedHashMap<>());
            if (input.isEmpty()) {
                // 旧式调用兼容：参数平铺在消息上
                input = new LinkedHashMap<>();
                if (msg.containsParam("task")) input.put("task", msg.getParam("task"));
                if (msg.containsParam("tasks")) input.put("tasks", msg.getParam("tasks"));
                if (msg.containsParam("subtasks")) input.put("subtasks", msg.getParam("subtasks"));
                if (msg.containsParam("resume")) input.put("resume", msg.getParam("resume"));
                if (msg.containsParam("retryFailed")) input.put("retryFailed", msg.getParam("retryFailed"));
                if (msg.containsParam("fromTodo")) input.put("fromTodo", msg.getParam("fromTodo"));
                if (msg.containsParam("cancelAsync")) input.put("cancelAsync", msg.getParam("cancelAsync"));
            }
            // 异步/同步策略完全由技能内部 asyncMode 配置 + 计划规模判定（executePlan.shouldUseAsync）。
            // 调用参数里的 async 不再读取/生效：LLM 自行编造的 async:true/false 一律忽略（不暴露在 schema）。
            boolean cancelAsyncReq = parseBool(input.get("cancelAsync"), false);
            // 递归分解深度上限（worker 配了 dynamic_agent 可继续分解；深度沿系统参数链透传，超限才拒绝）
            int callDepth = parseDepth(msg.getSystemParam(AI_P_DYNAMIC_DEPTH, null));
            if (callDepth >= maxNestedDepth) {
                int shown = callDepth;
                return createMsg().setParam(RESULT, false)
                        .setParam(AI_P_ERRORCODE, "dynamic_depth_exceeded")
                        .setParam(AI_P_SKILLOUTPUT, "动态任务编排失败：嵌套深度超限（当前深度 " + shown
                                + "，上限 maxNestedDepth=" + maxNestedDepth
                                + "）。请直接完成本子任务或改用现有工具/Agent，不要继续派发 dynamic_agent。");
            }
            String task = asStr(input.get("task"), "").trim();
            boolean resume = parseBool(input.get("resume"), false);
            boolean retryFailed = parseBool(input.get("retryFailed"), false);
            boolean fromTodo = parseBool(input.get("fromTodo"), false);
            if (retryFailed && !resume)
                return fail("retryFailed 需与 resume=true 一起使用（resume=true, retryFailed=true）：把上次失败/跳过的任务重置为待执行并重跑，已完成任务保留不重跑");
            Object rawTasks = input.get("tasks");
            if (rawTasks == null || (rawTasks instanceof String && ((String) rawTasks).trim().isEmpty()))
                rawTasks = input.get("subtasks");
            boolean hasTasks = rawTasks != null
                    && !(rawTasks instanceof String && ((String) rawTasks).trim().isEmpty());

            Ctx ctx = buildCtx(msg);
            ctx.depth = callDepth;
            Map<String, AgentType> catalog = parseCatalog();
            String defaultAlias = defaultAlias(catalog);

            Path jsonFile = Paths.get(dataDir).resolve(ctx.userId).resolve("tasks").resolve(ctx.sessionId + ".json");
            Path mdFile = Paths.get(dataDir).resolve(ctx.userId).resolve("tasks").resolve(ctx.sessionId + ".md");

            // 异步计划守卫：同会话（计划文件）同时只允许一个后台运行的异步计划——否则两个后台
            // 线程会互相覆盖同一份计划文件；取消请求也按此定位。
            String runKey = jsonFile.toAbsolutePath().normalize().toString();
            synchronized (planLockFor(runKey)) {
            AsyncPlanRun activeRun = asyncRuns.get(runKey);
            if (cancelAsyncReq) {
                if (activeRun == null || !activeRun.active)
                    return fail("当前会话没有正在后台执行的动态任务计划");
                boolean cancelled = cancelAsyncRun(activeRun);
                return cancelled
                        ? ok("已请求取消后台异步计划 " + activeRun.planId
                                + "（进行中的子任务会尽快停止；未完成任务之后可用 dynamic_agent(resume=true) 续跑）。")
                        : fail("异步计划 " + activeRun.planId + " 已结束，无需取消");
            }
            if (activeRun != null && activeRun.active)
                return fail("当前会话已有动态任务计划正在后台异步执行（planId=" + activeRun.planId
                        + "）。请等待其完成事件通知；如需中止请传 cancelAsync=true 取消后再派发新任务。");

            PlanState plan;
            boolean resumed;
            if (resume) {
                plan = loadPlan(jsonFile);
                if (plan == null)
                    return fail("没有可继续的计划：当前会话没有已落盘的动态任务计划（请传 task 新建）");
                String loadErr = validateLoadedPlan(plan);
                if (loadErr != null)
                    return fail("计划文件不可用（" + loadErr + "），无法续跑");
                resumed = true;
            } else if (hasTasks) {
                // 主控自己拆好 tasks 传入：跳过内部拆解 LLM，校验后直接走计划落盘/工作流执行
                ParseOutcome po = parseProvidedTasks(rawTasks, catalog, defaultAlias);
                if (po.tasks == null) return fail("tasks 不合法：" + po.error);
                String goal = task;
                if (goal.isEmpty()) {
                    TaskState first = po.tasks.get(0);
                    goal = (first.title != null && !first.title.isEmpty()) ? first.title : first.instruction;
                }
                plan = newPlan(goal, po.tasks, ctx);
                resumed = false;
                archiveExistingPlan(jsonFile, mdFile);
                savePlan(plan, jsonFile, mdFile, ctx);
            } else if (fromTodo) {
                // 可选：直接按当前会话未完成 todo 清单执行（清单单一来源，免二次拆解）
                List<TaskState> todoTasks = loadUnfinishedTodoTasks(ctx, defaultAlias);
                if (todoTasks == null)
                    return fail("当前会话没有未完成的 todo 清单（fromTodo=true 需要先建立 todo 清单）");
                if (todoTasks.size() > maxTasks)
                    return fail("todo 清单未完成条目 " + todoTasks.size() + " 超过上限 " + maxTasks
                            + "（可调大 maxTasks 或先缩减清单）");
                plan = newPlan(task.isEmpty() ? "执行当前 todo 清单" : task, todoTasks, ctx);
                resumed = false;
                archiveExistingPlan(jsonFile, mdFile);
                savePlan(plan, jsonFile, mdFile, ctx);
            } else if (task.isEmpty()) {
                PlanState existing = loadPlan(jsonFile);
                if (existing != null && validateLoadedPlan(existing) == null && hasUnfinished(existing)) {
                    plan = existing;
                    resumed = true;
                } else {
                    return fail("task 必填：请提供完整任务描述，或直接提供拆好的 tasks（继续未完成任务请传 resume=true）");
                }
            } else {
                // 兜底：未传 tasks 时工具内部调 LLM 自动拆解（原行为不变）
                DecomposeOutcome d = decompose(task, catalog, defaultAlias, ctx);
                if (d.tasks == null) return fail(d.error);
                plan = newPlan(task, d.tasks, ctx);
                resumed = false;
                // 先落一份计划（run 前的状态快照）
                archiveExistingPlan(jsonFile, mdFile);
                savePlan(plan, jsonFile, mdFile, ctx);
            }

            if (resumed) {
                resetInterrupted(plan);
                if (retryFailed) resetFailedForRetry(plan);
                if (!hasPending(plan)) {
                    plan.status = derivePlanStatus(plan);
                    savePlan(plan, jsonFile, mdFile, ctx);
                    return ok("当前会话的计划没有待执行的任务（状态：" + statusLabel(plan.status) + "）。\n"
                            + buildOutputText(plan));
                }
            }
            return executePlan(plan, ctx, catalog, defaultAlias, jsonFile, mdFile);
            }
        } catch (Exception | IOError e) {
            putLog("DynamicAgentSkill error: " + e, LogLevel.ERROR);
            return fail("执行异常: " + msgOf(e));
        }
    }

    // ======================== 计划执行（工作流调度） ========================

    private static PlanState newPlan(String goal, List<TaskState> tasks, Ctx ctx) {
        PlanState plan = new PlanState();
        plan.schemaVersion = 2;
        plan.planId = newPlanId();
        plan.goal = goal == null ? "" : goal;
        plan.status = "active";
        plan.revision = 1;
        plan.createdAt = System.currentTimeMillis();
        plan.updatedAt = plan.createdAt;
        plan.sessionId = ctx.sessionId;
        plan.rootSessionId = ctx.rootSessionId;
        plan.userId = ctx.userId;
        plan.depth = ctx.depth;
        plan.parentPlanId = ctx.parentPlanId == null ? "" : ctx.parentPlanId;
        plan.parentTaskId = ctx.parentTaskId == null ? "" : ctx.parentTaskId;
        plan.tasks = tasks;
        return plan;
    }

    private TLMsg executePlan(PlanState plan, Ctx ctx, Map<String, AgentType> catalog,
                              String defaultAlias, Path jsonFile, Path mdFile) throws IOException {
        refreshDerived(plan);
        // 依赖的上游已失败/跳过的 pending 叶子直接标 skipped（续跑场景）
        propagateDependencyFailures(plan);
        List<TaskState> runnable = new ArrayList<>();
        for (TaskState t : plan.tasks)
            if (isLeaf(plan, t) && "pending".equals(t.status)) runnable.add(t);

        if (runnable.isEmpty()) {
            plan.revision++;
            refreshDerived(plan);
            plan.status = derivePlanStatus(plan);
            savePlan(plan, jsonFile, mdFile, ctx);
            return buildPlanResult(plan, null, null);
        }

        Set<String> runnableIds = new HashSet<>();
        for (TaskState t : runnable) runnableIds.add(t.id);

        Map<String, Map<String, String>> nodes = new LinkedHashMap<>();
        Map<String, String> nodeToTask = new LinkedHashMap<>();
        for (TaskState t : runnable) {
            String nid = plan.planId + "_" + t.id;
            AgentType at = catalog.get(t.agent);
            if (at == null) at = catalog.get(defaultAlias);
            Map<String, String> attrs = new LinkedHashMap<>();
            if (at.sameClassAs != null && !at.sameClassAs.isEmpty())
                attrs.put("sameClassAs", at.sameClassAs);
            if (at.configFile != null && !at.configFile.isEmpty())
                attrs.put("configfile", at.configFile);
            attrs.put("task", effectiveInstruction(plan, t, runnableIds));
            attrs.put("displayName", displayTitle(t));
            // 节点身份（userId/rootSessionId/roundId + 节点派生 sessionId）经工作流 systemArgs 透传，
            // 节点换 userToolManager 后可编译用户个性化工具集（个人 Agent/Skill/MCP + 公共工具偏好）；
            // 节点参数为底、配置文件 own <params> 覆盖其上（fileAgent/codeAgent 配置未配该项 → 生效）。
            if (nodeToolManagerClass != null && !nodeToolManagerClass.isEmpty())
                attrs.put("toolManagerClass", nodeToolManagerClass);
            // 每个节点独立会话（workflow 派生 {wf}_{node}:{sid}）；noHistory 防同一节点跨运行累积历史
            attrs.put("noHistory", "true");
            if (nodeTimeoutMs > 0) attrs.put("timeout", String.valueOf(nodeTimeoutMs));
            // 每节点迭代预算覆盖（>0 生效；TLAiAgent 按消息参数 maxToolCallIterations 覆盖自有配置）
            if (nodeMaxToolCallIterations > 0)
                attrs.put(AI_P_MAXTOOLCALLITERATIONS, String.valueOf(nodeMaxToolCallIterations));
            // 分工/进度可视化元数据（_ui. 前缀：TLAgentWorkflow.runAgentNode 过滤、不传给 worker）
            putUiMeta(attrs, plan, t, runnable, at);
            nodes.put(nid, attrs);
            nodeToTask.put(nid, t.id);
        }
        List<Map<String, String>> edges = new ArrayList<>();
        for (TaskState t : runnable) {
            String to = plan.planId + "_" + t.id;
            for (String d : t.deps) {
                if (!runnableIds.contains(d)) continue;
                Map<String, String> e = new LinkedHashMap<>();
                e.put("from", plan.planId + "_" + d);
                e.put("to", to);
                edges.add(e);
            }
        }

        // 开始快照保持 pending（实时状态由进度事件驱动，最终回写为准）
        plan.revision++;
        refreshDerived(plan);
        plan.status = derivePlanStatus(plan);
        savePlan(plan, jsonFile, mdFile, ctx);

        TLMsg wfMsg = buildWorkflowMsg(plan, ctx, nodes, edges);
        // 拆解完成的任务说明：汇报给会话 agent/界面（模型过程说明之外的结构化计划概述）
        publishPlanReport(plan, ctx);

        // 异步投递判定：较大/串行/层级计划走后台（调用立即返回 handle，后台完成后发异步事件）
        boolean hasSerialDeps = false;
        for (TaskState t : runnable) {
            for (String d : t.deps) {
                if (runnableIds.contains(d)) { hasSerialDeps = true; break; }
            }
            if (hasSerialDeps) break;
        }
        if (shouldUseAsync(plan, ctx, runnable.size(), hasSerialDeps)) {
            return startAsyncPlan(jsonFile, mdFile, plan, ctx, runnable, nodeToTask, wfMsg);
        }

        wfFamilyHolder.remove();
        TLMsg wfRet;
        Exception invokeErr = null;
        try {
            wfRet = invokeWorkflow(wfMsg);
        } catch (Exception e) {
            putLog("dynamic workflow invoke failed: " + e, LogLevel.WARN);
            wfRet = null;
            invokeErr = e;
        } finally {
            // 动态节点 Agent 启动时会把自己及子模块（aiContext/toolManager 下本地技能等）注册进
            // 控制中心全局注册表（TLModuleRegistry，familyName 形如 dynamicWorkflow:dpXXX_t1[:子模块]，
            // planId 每计划唯一）——工作流结束后必须注销，否则注册表永久持有节点实例，随每次编排累积；
            // 级联注销删节点家族下全部后代。
            String wfFamily = wfFamilyHolder.get();
            wfFamilyHolder.remove();
            unregisterNodeInstances(nodeToTask.keySet(), wfFamily);
        }
        return applyWorkflowResult(plan, runnable, nodeToTask, wfRet, invokeErr, false,
                jsonFile, mdFile, ctx).result;
    }

    /** 组装工作流执行消息（节点/边 + 会话/身份/汇报路由/计划进度元数据）。 */
    private TLMsg buildWorkflowMsg(PlanState plan, Ctx ctx,
                                   Map<String, Map<String, String>> nodes,
                                   List<Map<String, String>> edges) {
        // 不把 plan.goal（完整原始任务）作为工作流初始输入下发给节点：叶子只应拿到自己的
        // instruction（自包含）——否则每个源叶子都会看到全局任务，各自重复执行/核对全部子任务
        // （2027-01-01 真机：fileAgent 叶子据此把 6 个文件+汇总全写一遍并反复核验，撞 30 次
        // 迭代上限被 nodeEnvelopeIssue 误判失败）。
        TLMsg wfMsg = createMsg().setAction(WORKFLOW_EXECUTE)
                .setParam("nodes", nodes)
                .setParam("edges", edges);
        String wfSid = !ctx.sysSid.isEmpty() ? ctx.sysSid : ctx.sessionId;
        wfMsg.setSystemParam(AI_P_SESSIONID, wfSid);
        String wfRoot = !ctx.sysRoot.isEmpty() ? ctx.sysRoot
                : (!ctx.rootSessionId.isEmpty() ? ctx.rootSessionId : ctx.sessionId);
        wfMsg.setSystemParam("rootSessionId", wfRoot);
        if (!ctx.sysUserId.isEmpty()) wfMsg.setSystemParam("userId", ctx.sysUserId);
        if (!ctx.sysRoundId.isEmpty()) wfMsg.setSystemParam(AI_P_ROUNDID, ctx.sysRoundId);
        if (!ctx.sysAgentName.isEmpty()) wfMsg.setSystemParam(AI_P_AGENTNAME, ctx.sysAgentName);
        // 过程汇报路由（TLAgentReport）：节点 worker 的过程汇报回传给调用方 agent（逐级上传到会话 agent）
        if (!ctx.reportTo.isEmpty()) {
            wfMsg.setSystemParam(TLAgentReport.P_REPORT_TO, ctx.reportTo);
            String callerPath = !ctx.reportPath.isEmpty() ? ctx.reportPath : ctx.sysAgentName;
            if (!callerPath.isEmpty())
                wfMsg.setSystemParam(TLAgentReport.P_REPORT_PATH, callerPath);
            wfMsg.setSystemParam(TLAgentReport.P_REPORT_DEPTH, String.valueOf(ctx.reportDepth));
        }
        // 计划/分组进度与嵌套关联：工作流 publisher 读取 input 的 plan 系统参数并写入 workflowProgress
        wfMsg.setSystemParam(AI_P_PLAN_ID, plan.planId);
        wfMsg.setSystemParam(AI_P_PLAN_REVISION, String.valueOf(plan.revision));
        wfMsg.setSystemParam(AI_P_PLAN_DEPTH, String.valueOf(plan.depth));
        if (plan.parentPlanId != null && !plan.parentPlanId.isEmpty())
            wfMsg.setSystemParam(AI_P_PARENT_PLAN_ID, plan.parentPlanId);
        if (plan.parentTaskId != null && !plan.parentTaskId.isEmpty())
            wfMsg.setSystemParam(AI_P_PARENT_TASK_ID, plan.parentTaskId);
        // 节点 agent 的动态编排嵌套深度 = 本计划深度 + 1（节点内再调 dynamic_agent 时守卫据此判定）
        wfMsg.setSystemParam(AI_P_DYNAMIC_DEPTH, String.valueOf(plan.depth + 1));
        // 嵌套调用创建的 workflow 并发钳制（顶层仍用 dynamicWorkflow_config 的 maxParallel）
        if (plan.depth >= 1) wfMsg.setParam("maxParallel", nestedMaxParallel);
        return wfMsg;
    }

    /** 同步/异步执行结果回写计划（状态映射、文件汇总、落盘）；返回结果消息+结构化文件集。 */
    private PlanOutcome applyWorkflowResult(PlanState plan, List<TaskState> runnable,
                                            Map<String, String> nodeToTask, TLMsg wfRet,
                                            Exception invokeErr, boolean cancelled,
                                            Path jsonFile, Path mdFile, Ctx ctx) throws IOException {
        PlanOutcome out = new PlanOutcome();
        out.cancelled = cancelled;
        if (wfRet == null) {
            resetRunningToPending(plan, runnable);
            plan.revision++;
            refreshDerived(plan);
            plan.status = derivePlanStatus(plan);
            savePlan(plan, jsonFile, mdFile, ctx);
            if (cancelled) {
                String text = "动态任务计划已取消。\n" + buildOutputText(plan);
                out.result = createMsg().setParam(RESULT, false)
                        .setParam(AI_P_ERRORCODE, "dynamic_task_cancelled")
                        .setParam(AI_P_SKILLOUTPUT, text);
            } else {
                String detail = invokeErr != null ? ("（" + msgOf(invokeErr) + "）") : "";
                out.result = fail("工作流模块无响应（" + workflowModule + "）" + detail
                        + "，本轮未执行子任务。\n" + buildOutputText(plan));
            }
            out.ok = false;
            return out;
        }
        Map<String, String> nodeStatus = toStringMap(wfRet.getParam("nodeStatus"));
        Map<String, TLMsg> nodeOutputs = toNodeOutputMap(wfRet.getParam("nodeOutputs"));
        if (nodeOutputs == null) nodeOutputs = toNodeOutputMap(wfRet.getParam(WORKFLOW_OUTPUT));
        if ((nodeStatus == null || nodeStatus.isEmpty()) && !wfRet.parseBoolean(RESULT, false)) {
            String err = wfRet.getStringParam("error", wfRet.getStringParam(AI_P_RESPONSE, "工作流执行失败"));
            resetRunningToPending(plan, runnable);
            plan.revision++;
            refreshDerived(plan);
            plan.status = derivePlanStatus(plan);
            savePlan(plan, jsonFile, mdFile, ctx);
            if (cancelled) {
                String text = "动态任务计划已取消。\n" + buildOutputText(plan);
                out.result = createMsg().setParam(RESULT, false)
                        .setParam(AI_P_ERRORCODE, "dynamic_task_cancelled")
                        .setParam(AI_P_SKILLOUTPUT, text);
            } else {
                out.result = fail("工作流执行失败：" + err + "\n" + buildOutputText(plan));
            }
            out.ok = false;
            return out;
        }

        Set<String> files = new LinkedHashSet<>();
        Set<String> deletedFiles = new LinkedHashSet<>();
        long endTs = System.currentTimeMillis();
        for (Map.Entry<String, String> en : nodeToTask.entrySet()) {
            String nid = en.getKey();
            TaskState t = plan.findTask(en.getValue());
            if (t == null) continue;
            String st = nodeStatus != null ? nodeStatus.get(nid) : null;
            TLMsg outNode = nodeOutputs != null ? nodeOutputs.get(nid) : null;
            if (outNode != null) {
                addStrings(outNode.getParam(AI_P_TURN_FILES), files);
                addStrings(outNode.getParam(AI_P_TURN_DELETED_FILES), deletedFiles);
            }
            if ("DONE".equals(st)) {
                String envIssue = nodeEnvelopeIssue(outNode);
                if (envIssue != null) {
                    // 节点 Agent 信封非 completed（迭代上限截断/请求澄清/失败/输出截断等）：
                    // 工作流只看 RESULT 会把它当 DONE，编排层按失败处理，避免下游误以为已完成
                    t.status = "failed";
                    t.error = truncate(envIssue, 2000);
                    t.result = truncate(extractNodeOutput(outNode), 4000);
                    t.finishedAt = endTs;
                    annotatePartialOutput(t);
                } else {
                    t.status = "done";
                    t.result = truncate(extractNodeOutput(outNode), 4000);
                    t.error = "";
                    t.finishedAt = endTs;
                }
            } else if (st != null && st.startsWith("FAILED")) {
                t.status = "failed";
                String detail = extractNodeOutput(outNode);
                t.error = !detail.isEmpty() ? truncate(detail, 2000) : ("节点执行失败（" + st + "）");
                t.result = "";
                t.finishedAt = endTs;
                annotatePartialOutput(t);
            } else if ("SKIPPED".equals(st)) {
                t.status = "skipped";
                t.error = "未执行（上游任务失败或条件跳过）";
                t.result = "";
                t.finishedAt = endTs;
            } else {
                // 未完成（工作流超时/被中断/无状态）→ 保留 pending，下次 resume 重跑
                t.status = "pending";
                t.startedAt = 0L;
                t.error = "";
            }
        }
        propagateDependencyFailures(plan);
        plan.revision++;
        refreshDerived(plan);
        plan.status = derivePlanStatus(plan);
        savePlan(plan, jsonFile, mdFile, ctx);
        out.files = files;
        out.deletedFiles = deletedFiles;
        out.result = buildPlanResult(plan, files, deletedFiles);
        out.ok = out.result.parseBoolean(RESULT, false);
        return out;
    }

    /** 工作流结果回写产出（同步返回结果消息 / 异步终态事件数据都从这里取）。 */
    private static final class PlanOutcome {
        TLMsg result;
        boolean ok;
        boolean cancelled;
        Set<String> files = new LinkedHashSet<>();
        Set<String> deletedFiles = new LinkedHashSet<>();
    }

    // ======================== 异步投递 ========================

    private boolean shouldUseAsync(PlanState plan, Ctx ctx,
                                   int leafCount, boolean hasSerialDeps) {
        // 嵌套层（工作流节点内再调 dynamic_agent）始终同步：节点自身在等结果，且父计划已在外层异步
        if (plan.depth > 0 || ctx.depth > 0) return false;
        // 没有父级事件通道（非 ChatTurn 调用/端点已回收）：后台完成也没人收事件 → 同步
        if (ctx.reportTo == null || ctx.reportTo.isEmpty()) return false;
        if (TLAgentReport.resolveEndpoint(ctx.reportTo) == null) return false;
        // 异步/同步只由技能内部配置 asyncMode（off/auto/on）与计划规模决定；调用参数无法覆盖
        if ("off".equals(asyncMode)) return false;
        if ("on".equals(asyncMode)) return true;
        // auto：按规模——叶子数达阈值 / 存在串行依赖（多批次）/ 层级计划（有 subtasks）
        if (leafCount >= asyncMinTasks || hasSerialDeps) return true;
        for (TaskState t : plan.tasks) {
            if (t != null && t.parentId != null && !t.parentId.isEmpty()) return true;
        }
        return false;
    }

    private TLMsg startAsyncPlan(Path jsonFile, Path mdFile, PlanState plan, Ctx ctx,
                                 List<TaskState> runnable, Map<String, String> nodeToTask,
                                 TLMsg wfMsg) {
        String runKey = jsonFile.toAbsolutePath().normalize().toString();
        AsyncPlanRun run = new AsyncPlanRun();
        run.planId = plan.planId;
        run.runKey = runKey;
        run.active = true;
        synchronized (asyncRuns) {
            AsyncPlanRun cur = asyncRuns.get(runKey);
            if (cur != null && cur.active) {
                // N-04：与 execute() 的快速检查+登记非原子——并发越过首个检查时这里原子拒绝后到者，
                // 防后一个 put 覆盖前一个 run 条目（前者失踪无法取消、两线程互写同一计划文件）
                return fail("当前会话已有动态任务计划正在后台异步执行（planId=" + cur.planId
                        + "）。请等待其完成事件通知；如需中止请传 cancelAsync=true 取消后再派发新任务。");
            }
            asyncRuns.put(runKey, run);
        }
        AsyncProgressTracker tracker = new AsyncProgressTracker(plan, nodeToTask, ctx, run);
        wfMsg.setParam(TLAgentWorkflow.P_NODE_STATUS_HOOK, (TLWorkflowEngine.NodeProgressListener) tracker);
        try {
            getAsyncExecutor().submit(() -> runAsyncPlan(run, plan, ctx, jsonFile, mdFile,
                    runnable, nodeToTask, wfMsg));
        } catch (Throwable e) {
            run.active = false;
            synchronized (asyncRuns) { asyncRuns.remove(runKey, run); }
            return fail("异步派发失败（后台线程池不可用）：" + msgOf(e) + "\n" + buildOutputText(plan));
        }
        int leaves = leavesOf(plan).size();
        String text = "已异步派发动态任务计划 " + plan.planId + "（" + leaves + " 项子任务）。"
                + "任务正在后台执行，进展/结果会通过【异步任务事件】通知；收到终态事件后再汇总结果，"
                + "不要重复调用 dynamic_agent，也不需要轮询。\n"
                + buildPlanBrief(plan)
                + "\n（等待期间可继续处理其他独立工作；如需中止可调用 dynamic_agent(cancelAsync=true)。）";
        TLMsg ret = createMsg().setParam(RESULT, true)
                .setParam(AI_P_SKILLOUTPUT, truncate(text, maxTotalChars));
        ret.setParam("asyncHandle", plan.planId);
        ret.setParam("asyncCancelAction", ACTION_CANCEL_ASYNC);
        return ret;
    }

    /** 后台线程：执行工作流（带节点状态钩子）→ 回写计划 → 发终态异步事件；异常也保证发终态事件。 */
    private void runAsyncPlan(AsyncPlanRun run, PlanState plan, Ctx ctx, Path jsonFile, Path mdFile,
                              List<TaskState> runnable, Map<String, String> nodeToTask, TLMsg wfMsg) {
        run.thread = Thread.currentThread();
        // N-03：先清池线程可能残留的 stale 中断标志（上一任务取消的 interrupt 若落在其收尾窗口，
        // 标志会随线程回池）——否则本任务在 invokeWorkflow 后读到 interruptedFlag=true 被误报「已取消」
        Thread.interrupted();
        if (run.cancel.get()) Thread.currentThread().interrupt();
        wfFamilyHolder.remove();
        TLMsg wfRet = null;
        Exception invokeErr = null;
        try {
            wfRet = invokeWorkflow(wfMsg);
        } catch (Throwable t) {
            putLog("dynamic async workflow invoke failed: " + t, LogLevel.WARN);
            invokeErr = (t instanceof Exception) ? (Exception) t : new RuntimeException(t);
        } finally {
            String wfFamily = wfFamilyHolder.get();
            wfFamilyHolder.remove();
            unregisterNodeInstances(nodeToTask.keySet(), wfFamily);
        }
        boolean interruptedFlag = Thread.interrupted();
        boolean cancelled = run.cancel.get() || interruptedFlag;
        PlanOutcome out = null;
        try {
            out = applyWorkflowResult(plan, runnable, nodeToTask, wfRet, invokeErr, cancelled,
                    jsonFile, mdFile, ctx);
        } catch (Throwable t) {
            putLog("dynamic async plan write-back failed: " + t, LogLevel.ERROR);
        }
        // 先摘 active 再发事件：父 agent 收到终态事件后可立即派发新计划（不被同会话守卫挡住）
        run.active = false;
        run.thread = null;
        synchronized (asyncRuns) { asyncRuns.remove(run.runKey, run); }
        String kind;
        String text;
        boolean ok = out != null && out.ok;
        if (cancelled) {
            kind = TLAgentEvent.KIND_CANCELLED;
            text = out != null ? out.result.getStringParam(AI_P_SKILLOUTPUT, buildOutputText(plan))
                    : buildOutputText(plan);
            if (!text.startsWith("动态任务计划已取消"))
                text = "动态任务计划已取消（已完成的子任务结果保留，未完成任务可之后 resume=true 续跑）。\n" + text;
        } else if (out == null) {
            kind = TLAgentEvent.KIND_FAILED;
            text = "动态任务计划 " + plan.planId + " 执行结果回写失败（详见日志）。\n" + buildOutputText(plan);
        } else if (ok) {
            kind = TLAgentEvent.KIND_DONE;
            text = out.result.getStringParam(AI_P_SKILLOUTPUT, buildOutputText(plan));
        } else {
            kind = TLAgentEvent.KIND_FAILED;
            text = out.result.getStringParam(AI_P_SKILLOUTPUT, buildOutputText(plan));
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("planId", plan.planId);
        data.put("status", plan.status == null ? "" : plan.status);
        data.put("ok", ok);
        if (out != null && out.files != null && !out.files.isEmpty())
            data.put("files", new ArrayList<>(out.files));
        if (out != null && out.deletedFiles != null && !out.deletedFiles.isEmpty())
            data.put("deletedFiles", new ArrayList<>(out.deletedFiles));
        sendAsyncEvent(ctx, plan.planId, kind, text, true, data);
        putLog("dynamic async plan finished: planId=" + plan.planId + " kind=" + kind
                + " status=" + plan.status, LogLevel.INFO);
    }

    /** 异步事件发送到调用方 agent 端点（ctx.reportTo，经 TLAgentReport.resolveEndpoint 解析）。异常全吞。 */
    private void sendAsyncEvent(Ctx ctx, String handle, String kind, String text,
                                boolean terminal, Map<String, Object> data) {
        if (ctx == null || ctx.reportTo == null || ctx.reportTo.isEmpty()) return;
        try {
            IObject target = TLAgentReport.resolveEndpoint(ctx.reportTo);
            if (target == null) {
                putLog("dynamic async event dropped: report endpoint not found handle=" + handle,
                        LogLevel.WARN);
                return;
            }
            String sid = !ctx.sysSid.isEmpty() ? ctx.sysSid : ctx.sessionId;
            TLMsg evt = TLAgentEvent.build(handle, kind, text, terminal, data,
                    sid, ctx.sysRoot, ctx.sysRoundId, ctx.sysUserId);
            // 同步投递：进展/终态事件必须按顺序到达调用方 agent 的事件队列（异步线程投递会乱序）
            evt.setWaitFlag(true);
            putMsg(target, evt);
        } catch (Throwable t) {
            try { putLog("dynamic async event send failed: " + t, LogLevel.DEBUG); } catch (Throwable ignored) { }
        }
    }

    /** 取消运行中的异步计划：置取消标记并中断后台线程（引擎收到中断→取消在跑节点→落 partial 结果）。 */
    private boolean cancelAsyncRun(AsyncPlanRun run) {
        if (run == null || !run.active) return false;
        run.cancel.set(true);
        Thread t = run.thread;
        if (t != null) t.interrupt();
        putLog("dynamic async plan cancel requested: planId=" + run.planId, LogLevel.INFO);
        return true;
    }

    private ExecutorService getAsyncExecutor() {
        ExecutorService ex = asyncExecutor;
        if (ex != null) return ex;
        synchronized (this) {
            if (asyncExecutor == null) {
                final AtomicInteger seq = new AtomicInteger(1);
                ThreadFactory tf = r -> {
                    Thread t = new Thread(r, "dynamic-async-" + seq.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                };
                asyncExecutor = Executors.newFixedThreadPool(asyncMaxConcurrent, tf);
            }
            return asyncExecutor;
        }
    }

    @Override
    protected void shutdownScheduledServices() {
        try {
            for (AsyncPlanRun run : asyncRuns.values()) {
                run.cancel.set(true);
                Thread t = run.thread;
                if (t != null) t.interrupt();
            }
        } catch (Throwable ignored) { }
        ExecutorService ex = asyncExecutor;
        if (ex != null) {
            try { ex.shutdownNow(); } catch (Throwable ignored) { }
            asyncExecutor = null;
        }
        super.shutdownScheduledServices();
    }

    /** 异步计划进度钩子：节点 DONE/FAILED/SKIPPED → 按最小间隔合并发进展事件（终态由 runAsyncPlan 发）。 */
    private final class AsyncProgressTracker implements TLWorkflowEngine.NodeProgressListener {
        private final PlanState plan;
        private final Map<String, String> nodeToTask;
        private final Ctx ctx;
        private final AsyncPlanRun run;
        private final int leafTotal;
        private final List<String> recent = new ArrayList<>();
        private long lastEmitTs = System.currentTimeMillis();
        private int doneCount;
        private int failedCount;

        AsyncProgressTracker(PlanState plan, Map<String, String> nodeToTask, Ctx ctx, AsyncPlanRun run) {
            this.plan = plan;
            this.nodeToTask = nodeToTask;
            this.ctx = ctx;
            this.run = run;
            this.leafTotal = leavesOf(plan).size();
        }

        @Override
        public synchronized void onNodeStatus(String nodeId, String status, long durationMs, String detail) {
            if (run.cancel.get() || nodeId == null || "_workflow".equals(nodeId)) return;
            String taskId = nodeToTask != null ? nodeToTask.get(nodeId) : null;
            if (taskId == null) return;
            TaskState t = plan.findTask(taskId);
            String title = t != null ? displayTitle(t) : taskId;
            if ("DONE".equals(status)) {
                doneCount++;
                recent.add(taskId + " " + title + " 完成"
                        + (durationMs > 0 ? "（" + (durationMs / 1000) + "s）" : ""));
            } else if (status != null && status.startsWith("FAILED")) {
                failedCount++;
                recent.add(taskId + " " + title + " 失败"
                        + (detail != null && !detail.isEmpty() ? "（" + detail + "）" : ""));
            } else if ("SKIPPED".equals(status)) {
                recent.add(taskId + " " + title + " 跳过");
            } else {
                return;
            }
            long now = System.currentTimeMillis();
            if (asyncProgressIntervalMs > 0 && now - lastEmitTs >= asyncProgressIntervalMs
                    && !recent.isEmpty()) {
                emitProgress();
            }
        }

        private void emitProgress() {
            StringBuilder sb = new StringBuilder("动态任务计划 ").append(plan.planId)
                    .append(" 进展：已完成 ").append(doneCount).append("/").append(leafTotal)
                    .append("，失败 ").append(failedCount).append("。最近结束：");
            int shown = 0;
            for (String s : recent) {
                if (shown >= 8) { sb.append("…"); break; }
                if (shown > 0) sb.append("；");
                sb.append(s);
                shown++;
            }
            recent.clear();
            lastEmitTs = System.currentTimeMillis();
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("planId", plan.planId);
            data.put("done", doneCount);
            data.put("failed", failedCount);
            data.put("total", leafTotal);
            sendAsyncEvent(ctx, plan.planId, TLAgentEvent.KIND_PROGRESS, sb.toString(), false, data);
        }
    }

    /** 运行中的异步计划句柄。 */
    private static final class AsyncPlanRun {
        String planId = "";
        String runKey = "";
        volatile boolean active = true;
        final AtomicBoolean cancel = new AtomicBoolean(false);
        volatile Thread thread;
    }

    /** 叶子节点 attrs 的分工/进度元数据（_ui. 前缀；runAgentNode 过滤不传给 worker，publisher 读取发事件）。 */
    private static void putUiMeta(Map<String, String> attrs, PlanState plan, TaskState t,
                                  List<TaskState> runnable, AgentType at) {
        boolean grouped = t.parentId != null && !t.parentId.isEmpty();
        TaskState top = grouped ? topAncestor(plan, t) : t;
        String groupId = grouped && top != null ? top.id : "";
        String groupTitle = grouped && top != null ? displayTitle(top) : "";
        StringBuilder path = new StringBuilder();
        if (grouped) {
            for (TaskState a : ancestorChain(plan, t)) {
                if (path.length() > 0) path.append(" / ");
                path.append(displayTitle(a));
            }
        }
        int groupTotal = 1;
        if (grouped && top != null) {
            groupTotal = 0;
            for (TaskState r : runnable) if (topAncestor(plan, r) == top) groupTotal++;
            if (groupTotal < 1) groupTotal = 1;
        }
        attrs.put("_ui.taskId", t.id);
        attrs.put("_ui.groupId", groupId);
        attrs.put("_ui.groupTitle", groupTitle);
        attrs.put("_ui.groupPath", path.toString());
        attrs.put("_ui.groupTotal", String.valueOf(groupTotal));
        attrs.put("_ui.parentId", t.parentId == null ? "" : t.parentId);
        attrs.put("_ui.depth", String.valueOf(depthOf(plan, t)));
        attrs.put("_ui.agentLabel", agentLabelOf(at));
    }

    // ======================== 分解（LLM） ========================

    /** fromTodo=true：读当前会话未完成 todo 清单（- [ ] / - [~] 行）→ 顶层任务（默认 worker）。无则返回 null。 */
    private List<TaskState> loadUnfinishedTodoTasks(Ctx ctx, String defaultAlias) {
        Path md = Paths.get(dataDir).resolve(ctx.userId).resolve("tasks").resolve(ctx.sessionId + ".md");
        if (!Files.exists(md)) return null;
        List<String> items = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(md, StandardCharsets.UTF_8)) {
                String t = line.trim();
                if (!(t.startsWith("- [ ]") || t.startsWith("- [~]"))) continue;
                if (t.length() <= 5) continue;
                String text = t.substring(5).trim();
                if (!text.isEmpty()) items.add(text);
            }
        } catch (IOException e) {
            return null;
        }
        if (items.isEmpty()) return null;
        List<TaskState> out = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            String text = items.get(i);
            TaskState ts = new TaskState();
            ts.id = "t" + (i + 1);
            ts.title = text.length() > 60 ? text.substring(0, 60) : text;
            ts.instruction = text;
            ts.agent = defaultAlias;
            out.add(ts);
        }
        return out;
    }

    private DecomposeOutcome decompose(String task, Map<String, AgentType> catalog,
                                       String defaultAlias, Ctx ctx) {
        Object provider = resolveProviderModule();
        if (!(provider instanceof IObject))
            return DecomposeOutcome.error("LLM Provider 未就绪（providerAgent=" + providerAgent + "）");
        String systemPrompt = buildDecomposeSystemPrompt(catalog, defaultAlias);
        String baseUserPrompt = "原始任务：\n" + task + "\n\n请把上面的任务拆解为子任务，只输出 JSON 对象（{\"tasks\":[...]}），不要其他文字。";
        String lastErr = null;
        int attempts = Math.max(1, decomposeMaxAttempts);
        for (int i = 0; i < attempts; i++) {
            String userPrompt = baseUserPrompt;
            if (lastErr != null) {
                userPrompt += "\n\n注意：你上一次的输出不合法（" + lastErr + "）。请重新只输出合法 JSON，不要解释。";
            }
            LlmOutcome o = callLlm(provider, systemPrompt, userPrompt, ctx);
            if (!o.ok) return DecomposeOutcome.error("任务分解失败：" + o.error);
            ParseOutcome po = parseTasks(o.text, catalog, defaultAlias);
            if (po.tasks != null) return DecomposeOutcome.ok(po.tasks);
            lastErr = po.error;
            putLog("dynamic agent decomposition invalid (attempt " + (i + 1) + "): " + lastErr, LogLevel.WARN);
        }
        return DecomposeOutcome.error("任务分解输出不合法：" + lastErr);
    }

    private LlmOutcome callLlm(Object provider, String systemPrompt, String userPrompt, Ctx ctx) {
        List<TLConversationHistory> input = new ArrayList<>();
        input.add(new TLConversationHistory(TLConversationHistory.Role.system, systemPrompt));
        input.add(new TLConversationHistory(TLConversationHistory.Role.user, userPrompt));
        TLMsg llmMsg = createMsg().setAction(LLM_COMPLETION)
                .setParam(AI_P_MESSAGEHISTORY, input)
                .setParam(AI_P_REASONING_MODE, AI_P_REASONING_MODE_DISABLED)
                .setParam(AI_P_MAXTOKENS, decomposeMaxTokens);
        String traceSid = !ctx.eventSid.isEmpty() ? ctx.eventSid : ctx.sessionId;
        if (!traceSid.isEmpty()) llmMsg.setParam(AI_P_SESSIONID, traceSid);
        if (!ctx.sysRoundId.isEmpty()) llmMsg.setParam(AI_P_ROUNDID, ctx.sysRoundId);
        if (!ctx.sysUserId.isEmpty()) llmMsg.setParam("userId", ctx.sysUserId);
        if (decomposeModel != null && !decomposeModel.isEmpty()) llmMsg.setParam(AI_P_MODEL, decomposeModel);
        try {
            TLMsg result = putMsg((IObject) provider, llmMsg);
            if (result == null) return LlmOutcome.error("LLM 无响应");
            if (!result.parseBoolean(RESULT, false)) {
                String err = result.getStringParam("error", null);
                if (err == null || err.isEmpty()) err = result.getStringParam(AI_P_RESPONSE, "LLM 调用失败");
                return LlmOutcome.error(err);
            }
            String text = result.getStringParam(AI_P_RESPONSE, "");
            if (text == null || text.trim().isEmpty()) return LlmOutcome.error("LLM 返回空内容");
            return LlmOutcome.ok(text);
        } catch (Exception e) {
            return LlmOutcome.error("LLM 调用异常: " + e);
        }
    }

    private String buildDecomposeSystemPrompt(Map<String, AgentType> catalog, String defaultAlias) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是动态任务编排器的【任务分解器】。用户会给出一个复杂任务，你要把它拆成带依赖的子任务（可按复杂度分层，不是固定两级），交给执行代理按依赖关系调度执行。\n\n");
        sb.append("输出要求：只输出一个 JSON 对象，不要 markdown 代码块、不要任何解释或多余文字。扁平格式示例（简单任务 1 级，推荐优先）：\n");
        sb.append("{\"tasks\":[{\"id\":\"t1\",\"title\":\"简短标题\",\"instruction\":\"给执行代理的完整任务说明\",\"deps\":[],\"agent\":\"worker\"}]}\n");
        sb.append("分组格式示例（某一项本身是一组并行子任务时才用，最多 ").append(maxDepth).append(" 级）：\n");
        sb.append("{\"tasks\":[{\"id\":\"g1\",\"title\":\"分组标题\",\"subtasks\":[{\"id\":\"t1\",\"title\":\"子任务\",\"instruction\":\"...\",\"deps\":[],\"agent\":\"worker\"}]}]}\n\n");
        sb.append("规则：\n");
        sb.append("1. 按复杂度自适应层级，不要过度拆：简单任务保持 1 级扁平（直接给可执行任务，不要 subtasks，甚至只有 1 项）；仅当某一项本身是一组可并行的子任务时才在它下面加 subtasks；仅当子组自身还有并行结构才继续展开；最多 ").append(maxDepth).append(" 级。不要为装饰/单子链/无必要中间步骤建组。\n");
        sb.append("2. 叶子任务（没有 subtasks 的可执行项）总数 1~").append(maxTasks).append(" 个；含分组项的总条目 ≤ ").append(maxItems).append(" 个；id 只能由字母/数字/下划线/连字符组成且以字母开头（如 t1、t2），全计划唯一。\n");
        sb.append("3. 分组项（带 subtasks）只需 id/title，不执行、只汇总子项状态；叶子必须有 instruction。\n");
        sb.append("4. 没有依赖的叶子会并行执行；只有真正需要另一个任务结果时才在 deps 中写它（叶子 id；或分组项 id = 依赖该组全部叶子，如 [\"t1\"]），依赖不能成环。\n");
        sb.append("5. 重要：每个叶子只看到自己的 instruction（以及上游已完成任务的结果），看不到原始任务全文或其他子任务指令——所以所有叶子的 instruction 必须自包含所需背景、输入、要做的动作和完成判据；有依赖任务的 instruction 还要说明如何使用上游结果。\n");
        sb.append("6. title 是给用户看的 3~5 个词简短标签；instruction 要具体、可独立执行（子任务会话从空白上下文开始）：写清输入（文件路径/信息）、要做的步骤、完成判据（产出什么、写到哪）；需要产出文件时写明文件名/路径要求。\n");
        sb.append("7. agent 必须从以下可用执行代理中选择一个（叶子不填默认 ").append(defaultAlias).append("）：\n");
        for (AgentType at : catalog.values()) {
            sb.append("   - ").append(at.alias).append("：").append(at.description).append('\n');
        }
        sb.append("8. 合理粒度：能一项直接做完就给 1 项叶子（简单任务不必事事分派）；需要并行时通常 2~4 个叶子，能并行的尽量并行；同一类操作按对象分组即可（如 groupA 一个任务、groupB 一个任务、必要时再加一个简短汇总/校验任务），不要再额外拆出「清点目录/生成中间清单/写校验报告」等步骤，除非用户明确要求验收报告。\n");
        sb.append("9. 每个叶子必须有明确产出（分析结论/文件/报告/数据），最终能汇总回答用户。\n");
        sb.append("10. 指令要简短、可直接执行：直接写明要处理的文件/目录（精确路径）与输出文件；下游任务需要数据时可直接读取源文件，不要要求先生成中间清单文件再让下游读取；不要要求做字节级/二进制/编码行尾探测或写临时探测脚本（执行代理没有通用代码执行能力）。\n");
        sb.append("11. 只允许操作任务中明确给出的目录/文件或用户工作区内的相关路径；不要在指令里要求搜索上级目录或整个工作区（越界会触发人工路径审批而阻塞）。\n");
        List<String> hints = new ArrayList<>();
        if (catalog.containsKey("file")) hints.add("文件创建/读取/修改/合并/整理/Word/流程图类子任务必须用 file（不要用 worker 做文件读写）");
        if (catalog.containsKey("code")) hints.add("需要写并运行代码计算/验证的用 code");
        if (catalog.containsKey("worker")) hints.add("分析、写作、综合、知识整理类用 worker");
        if (!hints.isEmpty())
            sb.append("12. 代理选择：").append(String.join("；", hints)).append("（仅限上面可用列表）。\n");
        sb.append("13. 不要自行加码：用户没要求的编码/BOM/字节级/备份改名/校验报告等额外约束不要写进 instruction；按用户要求产出文件或结论即可，保持任务简单。\n");
        sb.append("14. 完成判据写可直接确认的简单条件（文件已写入且包含要求小节/给出结论）；不要写需要精确统计或写脚本核验的约束（如精确字数、无 emoji、逐字节校验），除非用户明确要求——执行代理没有通用代码执行能力，反复核对会耗尽迭代上限。\n");
        sb.append("15. 单叶规模硬上限：单个叶子任务源码总量 ≤ 约 ").append(maxLeafLines).append(" 行、≤ ").append(maxLeafFiles)
                .append(" 个文件；单文件 >1500 行按行段拆成多个叶子任务（instruction 写明行段，如「第 1-2800 行」「第 2801-5590 行」）；instruction 里要求执行代理先用 search/grep 定位，再按 offset/limit 精读关键段（禁止整文件逐段通读、禁止重复读已读过的内容）。超限会被校验拒绝。\n");
        sb.append("16. 需要产出多份分报告的任务（审计/调研/多文件分析等）：增加一个汇总叶子任务（deps 指向全部报告叶子），要求读取各分报告文件去重合并成最终报告，并对关键结论做跨文件交叉核对（调用链/接口契约/双实现对称性等）。\n");
        return sb.toString();
    }

    /**
     * 解析主控直传的 tasks 参数（List&lt;Map&gt; / 单 Map / JSON 字符串容错），校验规则与内部拆解
     * parseTasks 一致：id 正则/唯一、instruction 非空、deps 存在/无自依赖/无环、数量≤maxTasks、
     * agent ∈ catalog；不合法返回明确错误文案（由主控改一轮重试）。
     */
    private ParseOutcome parseProvidedTasks(Object raw, Map<String, AgentType> catalog, String defaultAlias) {
        Object root = raw;
        if (raw instanceof String) {
            String s = ((String) raw).trim();
            if (s.isEmpty()) return ParseOutcome.error("tasks 必须是任务对象数组 [{id,title,instruction,deps,agent}]");
            try {
                JsonElement el = JsonParser.parseString(s);
                if (el == null || (!el.isJsonArray() && !el.isJsonObject()))
                    return ParseOutcome.error("tasks 不是数组");
                root = jsonToObj(el);
            } catch (Exception e) {
                return ParseOutcome.error("tasks JSON 解析失败: " + e.getMessage());
            }
        }
        List<?> list;
        if (root instanceof List) {
            list = (List<?>) root;
        } else if (root instanceof Map) {
            List<Object> one = new ArrayList<>();
            one.add(root);
            list = one;
        } else {
            return ParseOutcome.error("tasks 必须是任务对象数组 [{id,title,instruction,deps,agent}]");
        }
        if (list.isEmpty()) return ParseOutcome.error("tasks 为空");
        return parseTreeList(list, catalog, defaultAlias, "tasks");
    }

    /** 统一解析入口（扁平 tasks 与嵌套 subtasks 同一条路径）：解析 → 预算校验 → 依赖归一化。 */
    private ParseOutcome parseTreeList(List<?> roots, Map<String, AgentType> catalog,
                                       String defaultAlias, String ctxName) {
        List<TaskState> tasks = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        String err = parseTreeNodes(roots, "", 1, tasks, ids, catalog, defaultAlias, ctxName);
        if (err != null) return ParseOutcome.error(err);
        if (tasks.isEmpty()) return ParseOutcome.error(ctxName + " 为空");
        if (tasks.size() > maxItems)
            return ParseOutcome.error("任务条目数量 " + tasks.size() + " 超过上限 " + maxItems);
        Set<String> parentIds = new HashSet<>();
        for (TaskState t : tasks) if (t.parentId != null && !t.parentId.isEmpty()) parentIds.add(t.parentId);
        int leaves = 0;
        for (TaskState t : tasks) if (!parentIds.contains(t.id)) leaves++;
        if (leaves > maxTasks)
            return ParseOutcome.error("子任务数量 " + leaves + " 超过上限 " + maxTasks);
        String depErr = normalizeAndValidateDependencies(tasks);
        if (depErr != null) return ParseOutcome.error(depErr);
        String scopeErr = validateLeafScopes(tasks, parentIds);
        if (scopeErr != null) return ParseOutcome.error(scopeErr);
        return ParseOutcome.ok(tasks);
    }

    // ======== 叶子规模校验（拆得太粗 → 撞 token/步数上限必失败，提前拒绝让主控重拆） ========

    private static final Pattern RE_LINE_RANGE =
            Pattern.compile("第\\s*(\\d{1,6})\\s*[-–—~至到]\\s*(\\d{1,6})\\s*行");
    private static final Pattern RE_PAREN_LINES =
            Pattern.compile("[（(]\\s*(\\d{2,6})\\s*行?\\s*[)）]");
    private static final Pattern RE_SPACE_LINES =
            Pattern.compile("[A-Za-z_][\\w./-]*\\s+(\\d{2,6})\\s*行");
    private static final Pattern RE_SPACE_LIST =
            Pattern.compile("[A-Za-z_][\\w./-]*\\s+(\\d{2,6})(?=\\s*[、，,])");
    private static final Pattern RE_CODE_FILE =
            Pattern.compile("[A-Za-z][\\w-]*\\.(?:java|py|js|ts|tsx|jsx|xml|json|sh|yml|yaml|c|cc|cpp|h|hpp|go|rs|rb|php|cs|kt|scala|sql)");
    private static final Pattern RE_FILE_ENTRY =
            Pattern.compile("([A-Za-z_][\\w.-]*)\\s*(?:[（(]\\s*\\d{2,6}\\s*行?\\s*[)）]|\\s+\\d{2,6}\\s*(?:行|[、，,]))");
    private static final Pattern RE_JAVA_DOT = Pattern.compile("\\.java\\b");

    private String validateLeafScopes(List<TaskState> tasks, Set<String> parentIds) {
        if (maxLeafLines <= 0 && maxLeafFiles <= 0) return null;
        List<String> bad = new ArrayList<>();
        for (TaskState t : tasks) {
            if (t == null || parentIds.contains(t.id)) continue;   // 容器不执行，不校验
            if (t.instruction == null || t.instruction.isEmpty()) continue;
            int[] sc = estimateLeafScope(t.instruction);
            int lines = sc[0], files = sc[1];
            boolean overLines = maxLeafLines > 0 && lines > maxLeafLines;
            boolean overFiles = maxLeafFiles > 0 && files > maxLeafFiles;
            if (!overLines && !overFiles) continue;
            StringBuilder why = new StringBuilder("任务 ").append(t.id).append(" 范围过大（");
            if (overLines) why.append("估计约 ").append(lines).append(" 行 > 上限 ").append(maxLeafLines).append(" 行");
            if (overFiles) {
                if (overLines) why.append("，");
                why.append("提及 ").append(files).append(" 个文件 > 上限 ").append(maxLeafFiles).append(" 个");
            }
            why.append("）");
            bad.add(why.toString());
        }
        if (bad.isEmpty()) return null;
        return "叶子任务范围超限（" + String.join("；", bad) + "）：请拆分为更小的叶子任务（单叶 ≤ "
                + (maxLeafLines > 0 ? maxLeafLines + " 行" : "不限行数")
                + (maxLeafFiles > 0 ? "、≤ " + maxLeafFiles + " 个文件" : "")
                + "；大文件按行段拆并在 instruction 写明行段）后重新提交；本次未落盘未执行";
    }

    /**
     * 从 instruction 文本粗略估计叶子任务范围：{行数, 文件数}。
     * 只对「显式写出的规模证据」计数（如「TLAiAgent.java（5590 行）前半：第 1-2800 行」「TLXxx 478、」），
     * 没有行数/文件清单的普通任务估计为 0（不误伤）。
     */
    static int[] estimateLeafScope(String instruction) {
        if (instruction == null || instruction.isEmpty()) return new int[]{0, 0};
        int rangeSum = 0;
        Matcher mr = RE_LINE_RANGE.matcher(instruction);
        while (mr.find()) {
            try {
                int a = Integer.parseInt(mr.group(1));
                int b = Integer.parseInt(mr.group(2));
                if (b >= a) rangeSum += b - a + 1;
            } catch (Exception ignored) { }
        }
        int otherSum = sumMatchedInts(RE_PAREN_LINES, instruction)
                + sumMatchedInts(RE_SPACE_LINES, instruction)
                + sumMatchedInts(RE_SPACE_LIST, instruction);
        int javaMentions = 0;
        Matcher jm = RE_JAVA_DOT.matcher(instruction);
        while (jm.find()) javaMentions++;
        // 单文件按行段切出的任务（如「TLAiAgent.java（5590 行）前半：第 1-2800 行」）：以行段长度为准，
        // 不能把括号里的整文件总行数再加进来（否则把合理对半拆的任务误判超限）。
        int lines;
        if (rangeSum > 0 && javaMentions <= 1) lines = rangeSum;
        else if (rangeSum > 0) lines = Math.max(rangeSum, otherSum);
        else lines = otherSum;

        Set<String> names = new HashSet<>();
        Matcher fm = RE_CODE_FILE.matcher(instruction);
        while (fm.find()) names.add(fm.group());
        Set<String> entries = new HashSet<>();
        Matcher em = RE_FILE_ENTRY.matcher(instruction);
        while (em.find()) entries.add(em.group(1));
        int files = Math.max(names.size(), entries.size());
        return new int[]{lines, files};
    }

    private static int sumMatchedInts(Pattern p, String s) {
        int sum = 0;
        Matcher m = p.matcher(s);
        while (m.find()) {
            try {
                sum += Integer.parseInt(m.group(1));
            } catch (Exception ignored) { }
        }
        return sum;
    }

    private String parseTreeNodes(List<?> list, String parentId, int level,
                                  List<TaskState> out, Set<String> ids,
                                  Map<String, AgentType> catalog, String defaultAlias, String ctxName) {
        if (level > maxDepth)
            return "任务层级超过上限 " + maxDepth + "（分组不能嵌套超过 " + maxDepth + " 级）";
        for (int i = 0; i < list.size(); i++) {
            Object el = list.get(i);
            String id, titleRaw, instruction, agent;
            Object depsRaw = null;
            List<?> subList = null;
            if (el instanceof Map) {
                Map<?, ?> m = (Map<?, ?>) el;
                id = objStr(m.get("id")).trim();
                titleRaw = objStr(m.get("title"));
                instruction = objStr(m.get("instruction")).trim();
                agent = objStr(m.get("agent")).trim();
                depsRaw = m.get("deps");
                Object subRaw = m.get("subtasks");
                if (subRaw instanceof List) {
                    subList = (List<?>) subRaw;
                } else if (subRaw instanceof String) {
                    String ss = ((String) subRaw).trim();
                    if (!ss.isEmpty()) {
                        try {
                            Object parsed = jsonToObj(JsonParser.parseString(ss));
                            if (parsed instanceof List) subList = (List<?>) parsed;
                            else return ctxName + "[" + i + "] 的 subtasks 不是数组";
                        } catch (Exception e) {
                            return ctxName + "[" + i + "] 的 subtasks JSON 解析失败: " + e.getMessage();
                        }
                    }
                } else if (subRaw != null) {
                    return ctxName + "[" + i + "] 的 subtasks 不是数组";
                }
            } else if (el instanceof String && !((String) el).trim().isEmpty()) {
                // 容错：纯字符串元素当 instruction，自动生成 id
                String gen = "t" + (out.size() + 1);
                while (ids.contains(gen)) gen = gen + "x";
                id = gen;
                titleRaw = "";
                instruction = ((String) el).trim();
                agent = "";
            } else {
                return ctxName + "[" + i + "] 不是对象";
            }
            if (id.isEmpty()) return ctxName + "[" + i + "] 缺少 id";
            if (!id.matches("[A-Za-z][A-Za-z0-9_-]{0,31}"))
                return "任务 id 不合法: " + id + "（只能字母/数字/下划线/连字符，以字母开头，最长32）";
            if (!ids.add(id)) return "任务 id 重复: " + id;
            boolean container = subList != null && !subList.isEmpty();
            if (!container && instruction.isEmpty()) return "任务 " + id + " 缺少 instruction";
            if (instruction.length() > 4000) instruction = instruction.substring(0, 4000);
            String title = titleRaw.replaceAll("\\s+", " ").trim();
            if (title.isEmpty()) title = id;
            if (title.length() > 60) title = title.substring(0, 60);
            if (container) {
                // 分组/清单项：不执行，agent 仅作展示兜底（不强制校验）
                if (agent.isEmpty() || !catalog.containsKey(agent)) agent = defaultAlias;
            } else {
                if (agent.isEmpty()) agent = defaultAlias;
                if (!catalog.containsKey(agent))
                    return "任务 " + id + " 的 agent 不在可用列表: " + agent
                            + "（可用: " + catalog.keySet() + "）";
            }
            TaskState t = new TaskState();
            t.id = id;
            t.title = title;
            t.instruction = instruction;
            t.agent = agent;
            t.parentId = parentId == null ? "" : parentId;
            if (depsRaw != null) {
                if (depsRaw instanceof List) {
                    for (Object d : (List<?>) depsRaw) {
                        String ds = objStr(d).trim();
                        if (!ds.isEmpty() && !t.deps.contains(ds)) t.deps.add(ds);
                    }
                } else if (depsRaw instanceof String) {
                    for (String ds : ((String) depsRaw).split(",")) {
                        ds = ds.trim();
                        if (!ds.isEmpty() && !t.deps.contains(ds)) t.deps.add(ds);
                    }
                } else {
                    return "任务 " + id + " 的 deps 不是数组";
                }
            }
            out.add(t);
            if (out.size() > maxItems)
                return "任务条目数量超过上限 " + maxItems;
            if (container) {
                String subErr = parseTreeNodes(subList, id, level + 1, out, ids, catalog, defaultAlias, ctxName);
                if (subErr != null) return subErr;
            }
        }
        return null;
    }

    private static String objStr(Object v) {
        if (v == null) return "";
        if (v instanceof String) return (String) v;
        if (v instanceof Number || v instanceof Boolean) return String.valueOf(v);
        return "";
    }

    private static Object jsonToObj(JsonElement el) {
        if (el == null || el.isJsonNull()) return null;
        if (el.isJsonPrimitive()) return el.getAsString();
        if (el.isJsonArray()) {
            List<Object> out = new ArrayList<>();
            for (JsonElement e : el.getAsJsonArray()) out.add(jsonToObj(e));
            return out;
        }
        if (el.isJsonObject()) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<String, JsonElement> e : el.getAsJsonObject().entrySet())
                out.put(e.getKey(), jsonToObj(e.getValue()));
            return out;
        }
        return null;
    }

    private ParseOutcome parseTasks(String raw, Map<String, AgentType> catalog, String defaultAlias) {
        String json = extractJsonObject(raw);
        if (json == null) return ParseOutcome.error("未找到 JSON 对象");
        JsonObject root;
        try {
            JsonElement el = JsonParser.parseString(json);
            if (el == null || !el.isJsonObject()) return ParseOutcome.error("顶层不是 JSON 对象");
            root = el.getAsJsonObject();
        } catch (Exception e) {
            return ParseOutcome.error("JSON 解析失败: " + e.getMessage());
        }
        JsonElement tasksEl = root.get("tasks");
        if (tasksEl == null || !tasksEl.isJsonArray()) return ParseOutcome.error("缺少 tasks 数组");
        if (tasksEl.getAsJsonArray().size() == 0) return ParseOutcome.error("tasks 为空");
        Object parsed = jsonToObj(tasksEl);
        if (!(parsed instanceof List)) return ParseOutcome.error("tasks 不是数组");
        return parseTreeList((List<?>) parsed, catalog, defaultAlias, "tasks");
    }

    /**
     * 依赖归一化 + 校验（树形计划）：容器 deps 作用于其全部后代叶子；容器作依赖目标展开为全部后代叶子；
     * 叶子有效依赖 = 自身 deps ∪ 各祖先容器 deps（全部展开为叶子）；持久化只存归一化后的叶子 deps，
     * 容器 deps 清空。最后校验自依赖/未知/环。
     */
    private static String normalizeAndValidateDependencies(List<TaskState> tasks) {
        Map<String, TaskState> byId = new LinkedHashMap<>();
        for (TaskState t : tasks) byId.put(t.id, t);
        Map<String, List<String>> children = new HashMap<>();
        for (TaskState t : tasks) {
            String p = t.parentId == null ? "" : t.parentId;
            children.computeIfAbsent(p, k -> new ArrayList<>()).add(t.id);
        }
        Map<String, List<String>> rawDeps = new LinkedHashMap<>();
        for (TaskState t : tasks)
            rawDeps.put(t.id, new ArrayList<>(t.deps == null ? new ArrayList<>() : t.deps));
        for (TaskState t : tasks) {
            for (String d : rawDeps.get(t.id)) {
                if (d.equals(t.id)) return "任务 " + t.id + " 不能依赖自己";
                if (!byId.containsKey(d)) return "任务 " + t.id + " 的依赖不存在: " + d;
            }
        }
        List<TaskState> leaves = new ArrayList<>();
        for (TaskState t : tasks) {
            if (children.containsKey(t.id)) {
                t.deps = new ArrayList<>();   // 容器 deps 已展开到后代叶子，持久化清空
                continue;
            }
            leaves.add(t);
            List<String> eff = new ArrayList<>(rawDeps.get(t.id));
            String p = t.parentId == null ? "" : t.parentId;
            Set<String> seenAnc = new HashSet<>();
            while (!p.isEmpty() && seenAnc.add(p)) {
                TaskState pt = byId.get(p);
                if (pt == null) break;
                eff.addAll(rawDeps.get(pt.id));
                p = pt.parentId == null ? "" : pt.parentId;
            }
            LinkedHashSet<String> normalized = new LinkedHashSet<>();
            for (String d : eff) {
                TaskState dt = byId.get(d);
                if (dt == null) continue;
                if (children.containsKey(dt.id)) {
                    collectLeafIds(dt.id, children, normalized);
                } else {
                    normalized.add(dt.id);
                }
            }
            if (normalized.contains(t.id))
                return "任务 " + t.id + " 不能依赖自己（或依赖了包含自己的分组）";
            t.deps = new ArrayList<>(normalized);
        }
        return validateDependencyGraph(leaves);
    }

    private static void collectLeafIds(String id, Map<String, List<String>> children, Set<String> out) {
        List<String> ch = children.get(id);
        if (ch == null || ch.isEmpty()) {
            out.add(id);
            return;
        }
        for (String c : ch) collectLeafIds(c, children, out);
    }

    private static String extractJsonObject(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.startsWith("```")) {
            int nl = s.indexOf('\n');
            if (nl >= 0) s = s.substring(nl + 1);
            int end = s.lastIndexOf("```");
            if (end >= 0) s = s.substring(0, end);
            s = s.trim();
        }
        int a = s.indexOf('{');
        int b = s.lastIndexOf('}');
        if (a < 0 || b <= a) return null;
        return s.substring(a, b + 1);
    }

    private static String jsonString(JsonElement el) {
        if (el == null || el.isJsonNull()) return "";
        if (el.isJsonPrimitive()) return el.getAsString();
        return "";
    }

    private static String validateDependencyGraph(List<TaskState> tasks) {
        Map<String, TaskState> byId = new LinkedHashMap<>();
        for (TaskState t : tasks) byId.put(t.id, t);
        for (TaskState t : tasks) {
            for (String d : t.deps) {
                if (d.equals(t.id)) return "任务 " + t.id + " 不能依赖自己";
                if (!byId.containsKey(d)) return "任务 " + t.id + " 的依赖不存在: " + d;
            }
        }
        Map<String, Integer> color = new HashMap<>();
        for (TaskState t : tasks) {
            String cycle = dfsCycle(t.id, byId, color);
            if (cycle != null) return "任务依赖存在环: " + cycle;
        }
        return null;
    }

    private static String dfsCycle(String id, Map<String, TaskState> byId, Map<String, Integer> color) {
        Integer c = color.getOrDefault(id, 0);
        if (c == 1) return id;
        if (c == 2) return null;
        color.put(id, 1);
        TaskState t = byId.get(id);
        if (t != null) {
            for (String d : t.deps) {
                String cyc = dfsCycle(d, byId, color);
                if (cyc != null) return id + "→" + cyc;
            }
        }
        color.put(id, 2);
        return null;
    }

    // ======================== 计划落盘 / 视图 ========================

    private Ctx buildCtx(TLMsg msg) {
        Ctx c = new Ctx();
        c.sysSid = asStr(msg.getSystemParam(AI_P_SESSIONID, ""), "");
        c.sysRoot = asStr(msg.getSystemParam("rootSessionId", ""), "");
        c.sysUserId = asStr(msg.getSystemParam("userId", ""), "");
        c.sysRoundId = asStr(msg.getSystemParam(AI_P_ROUNDID, ""), "");
        c.sysAgentName = asStr(msg.getSystemParam(AI_P_AGENTNAME, ""), "");
        // 过程汇报路由（TLAgentReport）：本技能被哪个 agent 调用/调用方路径与深度（节点汇报回传用）
        c.reportTo = asStr(msg.getSystemParam(TLAgentReport.P_REPORT_TO, ""), "");
        c.reportPath = asStr(msg.getSystemParam(TLAgentReport.P_REPORT_PATH, ""), "");
        c.reportDepth = intParam(asStr(msg.getSystemParam(TLAgentReport.P_REPORT_DEPTH, ""), ""), 0);
        // 嵌套计划关联（父 dynamic 节点调用本技能时由工作流节点消息注入的系统参数；顶层为空）
        c.parentPlanId = asStr(msg.getSystemParam(AI_P_PARENT_PLAN_ID, ""), "").trim();
        c.parentTaskId = asStr(msg.getSystemParam(AI_P_PARENT_TASK_ID, ""), "").trim();
        String sidForFile = c.sysSid.isEmpty() ? "default" : c.sysSid;
        if (sidForFile.startsWith(INTERNAL_SESSION_PREFIX) && !c.sysRoot.isEmpty()) {
            c.eventSid = c.sysRoot;   // 派生业务会话（biz:<sid>）的清单归到人类根会话
            sidForFile = c.sysRoot;
        } else {
            c.eventSid = c.sysSid;
        }
        c.eventRoot = c.sysRoot;
        c.eventUserId = c.sysUserId;
        c.sessionId = TLTodoSkill.sanitizeId(sidForFile, "default");
        c.rootSessionId = c.sysRoot.isEmpty() ? "" : TLTodoSkill.sanitizeId(c.sysRoot, "default");
        String uid = c.sysUserId.isEmpty() ? "default" : c.sysUserId;
        c.userId = TLTodoSkill.sanitizeId(uid, "default");
        if (c.eventSid.isEmpty()) c.eventSid = c.sessionId;
        if (c.eventUserId.isEmpty()) c.eventUserId = c.userId;
        return c;
    }

    /**
     * 新计划写入前把同会话旧计划备份为 {sessionId}.{oldPlanId}.json/.md（每会话一份计划，
     * 新 task 直接覆盖会丢掉旧计划/失败任务线索；归档后仍可查到历史计划与结果）。
     */
    private void archiveExistingPlan(Path jsonFile, Path mdFile) {
        PlanState old = loadPlan(jsonFile);
        if (old == null || old.planId == null || old.planId.isEmpty()) return;
        String safePlanId = TLTodoSkill.sanitizeId(old.planId, "plan");
        String jsonName = jsonFile.getFileName().toString();
        String mdName = mdFile.getFileName().toString();
        Path aj = jsonFile.resolveSibling((jsonName.endsWith(".json")
                ? jsonName.substring(0, jsonName.length() - 5) : jsonName) + "." + safePlanId + ".json");
        Path am = mdFile.resolveSibling((mdName.endsWith(".md")
                ? mdName.substring(0, mdName.length() - 3) : mdName) + "." + safePlanId + ".md");
        try {
            if (!Files.exists(aj)) Files.copy(jsonFile, aj);
            if (Files.exists(mdFile) && !Files.exists(am)) Files.copy(mdFile, am);
            putLog("dynamic plan archived before overwrite: " + aj.getFileName(), LogLevel.INFO);
        } catch (Exception e) {
            putLog("dynamic plan archive failed: " + e, LogLevel.WARN);
        }
    }

    private void savePlan(PlanState plan, Path jsonFile, Path mdFile, Ctx ctx) throws IOException {
        plan.updatedAt = System.currentTimeMillis();
        atomicWrite(jsonFile, GSON.toJson(plan));
        String rendered = renderPlanText(plan);
        String md = "# 任务清单（sessionId=" + ctx.sessionId + ", userId=" + ctx.userId + "）\n\n" + rendered;
        atomicWrite(mdFile, md);
        publishTodoEvent(rendered, plan, ctx);
    }

    private PlanState loadPlan(Path file) {
        try {
            if (!Files.exists(file)) return null;
            String content = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            PlanState p = new Gson().fromJson(content, PlanState.class);
            return (p != null && p.tasks != null) ? p : null;
        } catch (Exception e) {
            putLog("dynamic plan load failed: " + file + " err=" + e, LogLevel.WARN);
            return null;
        }
    }

    private static String validateLoadedPlan(PlanState plan) {
        if (plan == null || plan.tasks == null) return "计划为空";
        if (plan.planId == null || plan.planId.isEmpty()) return "缺少 planId";
        if (plan.schemaVersion < 2) {
            // v1 扁平计划自动迁移为 v2（parentId 空=根；依赖不变）
            plan.schemaVersion = 2;
            for (TaskState t : plan.tasks) if (t != null && t.parentId == null) t.parentId = "";
        }
        Set<String> ids = new HashSet<>();
        for (TaskState t : plan.tasks) {
            if (t == null || t.id == null || t.id.isEmpty()) return "存在缺少 id 的任务";
            if (!ids.add(t.id)) return "任务 id 重复: " + t.id;
            if (t.status == null) t.status = "pending";
            if (t.deps == null) t.deps = new ArrayList<>();
            if (t.agent == null || t.agent.isEmpty()) t.agent = "worker";
            if (t.instruction == null) t.instruction = "";
            if (t.title == null) t.title = t.id;
            if (t.result == null) t.result = "";
            if (t.error == null) t.error = "";
            if (t.parentId == null) t.parentId = "";
        }
        if (plan.goal == null) plan.goal = "";
        if (plan.parentPlanId == null) plan.parentPlanId = "";
        if (plan.parentTaskId == null) plan.parentTaskId = "";
        // 结构校验（不按当前 maxDepth/maxTasks/maxItems 限制旧计划）：父存在 / 无父子环 / 依赖合法
        Map<String, TaskState> byId = new LinkedHashMap<>();
        for (TaskState t : plan.tasks) byId.put(t.id, t);
        for (TaskState t : plan.tasks) {
            if (t.parentId.isEmpty()) continue;
            Set<String> seen = new HashSet<>();
            String p = t.parentId;
            while (!p.isEmpty()) {
                if (!byId.containsKey(p)) return "任务 " + t.id + " 的父任务不存在: " + p;
                if (p.equals(t.id) || !seen.add(p)) return "任务父子关系存在环: " + t.id;
                TaskState pt = byId.get(p);
                p = pt.parentId == null ? "" : pt.parentId;
            }
        }
        return validateDependencyGraph(plan.tasks);
    }

    /** 子节点（按列表顺序）。 */
    private static List<TaskState> childrenOf(PlanState plan, String parentId) {
        List<TaskState> out = new ArrayList<>();
        if (plan == null || plan.tasks == null) return out;
        String pid = parentId == null ? "" : parentId;
        for (TaskState t : plan.tasks) {
            String tp = t == null || t.parentId == null ? "" : t.parentId;
            if (tp.equals(pid)) out.add(t);
        }
        return out;
    }

    /** 叶子（无子节点）= 可执行任务、唯一 workflow 节点。 */
    private static boolean isLeaf(PlanState plan, TaskState t) {
        if (t == null) return false;
        if (plan == null || plan.tasks == null) return true;
        for (TaskState o : plan.tasks)
            if (o != null && t.id != null && t.id.equals(o.parentId)) return false;
        return true;
    }

    private static List<TaskState> leavesOf(PlanState plan) {
        List<TaskState> out = new ArrayList<>();
        if (plan == null || plan.tasks == null) return out;
        for (TaskState t : plan.tasks) if (isLeaf(plan, t)) out.add(t);
        return out;
    }

    private static int countLeaves(PlanState plan) {
        return leavesOf(plan).size();
    }

    private static TaskState topAncestor(PlanState plan, TaskState t) {
        if (plan == null || t == null) return t;
        TaskState cur = t;
        Set<String> seen = new HashSet<>();
        while (cur.parentId != null && !cur.parentId.isEmpty()) {
            if (!seen.add(cur.id)) break;
            TaskState p = plan.findTask(cur.parentId);
            if (p == null) break;
            cur = p;
        }
        return cur;
    }

    /** 祖先链（根 → ... → 父节点，不含自身）。 */
    private static List<TaskState> ancestorChain(PlanState plan, TaskState t) {
        List<TaskState> chain = new ArrayList<>();
        if (plan == null || t == null) return chain;
        Set<String> seen = new HashSet<>();
        String p = t.parentId == null ? "" : t.parentId;
        while (!p.isEmpty()) {
            if (!seen.add(p)) break;
            TaskState pt = plan.findTask(p);
            if (pt == null) break;
            chain.add(0, pt);
            p = pt.parentId == null ? "" : pt.parentId;
        }
        return chain;
    }

    /** 树深度（根=1）。 */
    private static int depthOf(PlanState plan, TaskState t) {
        return ancestorChain(plan, t).size() + 1;
    }

    /** 某节点下所有叶子 id（自身为叶子时返回自身）。 */
    private static List<String> descendantLeafIds(PlanState plan, String id) {
        List<String> out = new ArrayList<>();
        TaskState t = plan == null ? null : plan.findTask(id);
        if (t == null) return out;
        collectLeafIdsOf(plan, t, out);
        return out;
    }

    private static void collectLeafIdsOf(PlanState plan, TaskState t, List<String> out) {
        if (isLeaf(plan, t)) {
            out.add(t.id);
            return;
        }
        for (TaskState c : childrenOf(plan, t.id)) collectLeafIdsOf(plan, c, out);
    }

    /** 后代叶子状态计数 {pending, running, done, failed+skipped}（叶子按自身状态）。 */
    private static int[] leafCountsOf(PlanState plan, TaskState t) {
        int[] c = new int[4];
        for (String id : descendantLeafIds(plan, t.id)) {
            TaskState l = plan.findTask(id);
            if (l == null) continue;
            if ("running".equals(l.status)) c[1]++;
            else if ("done".equals(l.status)) c[2]++;
            else if ("failed".equals(l.status) || "skipped".equals(l.status)) c[3]++;
            else c[0]++;
        }
        return c;
    }

    /** 自底向上刷新容器状态（有 running→running；全 done→done；有 failed/skipped→failed；否则 pending）。 */
    private static void refreshDerived(PlanState plan) {
        if (plan == null || plan.tasks == null) return;
        List<TaskState> containers = new ArrayList<>();
        for (TaskState t : plan.tasks) if (!isLeaf(plan, t)) containers.add(t);
        containers.sort((a, b) -> depthOf(plan, b) - depthOf(plan, a));
        for (TaskState c : containers) {
            int[] cnt = leafCountsOf(plan, c);
            int total = cnt[0] + cnt[1] + cnt[2] + cnt[3];
            if (cnt[1] > 0) c.status = "running";
            else if (cnt[0] > 0) c.status = "pending";
            else if (total > 0 && cnt[2] == total) c.status = "done";
            else c.status = "failed";
        }
    }

    private static boolean hasPending(PlanState plan) {
        for (TaskState t : leavesOf(plan)) if ("pending".equals(t.status)) return true;
        return false;
    }

    private static boolean hasUnfinished(PlanState plan) {
        for (TaskState t : leavesOf(plan))
            if ("pending".equals(t.status) || "running".equals(t.status)) return true;
        return false;
    }

    private static void resetInterrupted(PlanState plan) {
        boolean changed = false;
        for (TaskState t : leavesOf(plan)) {
            if ("running".equals(t.status)) {
                t.status = "pending";
                t.startedAt = 0L;
                t.error = "";
                changed = true;
            }
        }
        if (changed) {
            refreshDerived(plan);
            plan.revision++;
        }
    }

    /** resume+retryFailed：把上次失败（及因上游失败被跳过的）叶子重置为待执行并清掉旧错误/结果；
     *  已完成（done）的叶子保留不重跑。随后 executePlan 只把 pending 叶子组图执行。 */
    private static void resetFailedForRetry(PlanState plan) {
        boolean changed = false;
        for (TaskState t : leavesOf(plan)) {
            if ("failed".equals(t.status) || "skipped".equals(t.status)) {
                t.status = "pending";
                t.error = "";
                t.result = "";
                t.startedAt = 0L;
                t.finishedAt = 0L;
                appendResumeHintIfPartial(t);
                changed = true;
            }
        }
        if (changed) {
            refreshDerived(plan);
            plan.revision++;
        }
    }

    // ======== 部分产出识别（失败但有非空报告文件 → 回写路径；重试时续写而非从零重读） ========

    private static final Pattern RE_DECLARED_OUTPUT = Pattern.compile(
            "(?:报告写入|报告输出|报告路径|报告文件|写入到|写入|保存到|保存至|输出到|输出至|写到|save to|write to)"
                    + "\\s*[:：]?\\s*"
                    + "([A-Za-z]:[\\\\/][^\\s，。；;（(）)\"']+\\.[A-Za-z0-9]{1,6}"
                    + "|[^\\s，。；;（(）)\"']+\\.[A-Za-z0-9]{1,6})",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_ABS_OUTPUT = Pattern.compile(
            "[A-Za-z]:[\\\\/][^\\s\"'<>|?*（），。；;、]+\\.(?:md|txt|json|docx|xlsx|html?|csv)",
            Pattern.CASE_INSENSITIVE);

    /** 从 instruction 提取目标产出文件路径（「报告写入 X」「保存到 X」等；无则回落绝对路径）。 */
    static String extractOutputPath(String instruction) {
        if (instruction == null || instruction.isEmpty()) return "";
        String p = "";
        Matcher m = RE_DECLARED_OUTPUT.matcher(instruction);
        while (m.find()) {
            String c = m.group(1);
            if (c == null) continue;
            c = c.trim();
            if (!c.isEmpty()) {
                p = c;
                break;
            }
        }
        if (p.isEmpty()) {
            Matcher am = RE_ABS_OUTPUT.matcher(instruction);
            if (am.find()) p = am.group().trim();
        }
        while (!p.isEmpty()) {
            char last = p.charAt(p.length() - 1);
            if (last == '.' || last == ',' || last == '、' || last == '；' || last == ';' || last == ':') {
                p = p.substring(0, p.length() - 1);
            } else {
                break;
            }
        }
        return p;
    }

    /** 失败但目标报告文件已存在且非空：把路径/大小回写到 error/result（明确部分产出可被汇总/续写利用）。 */
    private void annotatePartialOutput(TaskState t) {
        if (t == null) return;
        String path = extractOutputPath(t.instruction);
        if (path.isEmpty()) return;
        try {
            Path p = Paths.get(path);
            if (!Files.isRegularFile(p)) return;
            long sz = Files.size(p);
            if (sz <= 0) return;
            String abs = p.toAbsolutePath().toString();
            String note = "（已有部分报告文件：" + abs + "，" + sz + " 字节，可续写补全或供汇总参考）";
            if (t.error == null) t.error = "";
            if (!t.error.contains("已有部分报告文件"))
                t.error = truncate(t.error + note, 2000);
            if (t.result == null) t.result = "";
            if (!t.result.contains("[部分产出]")) {
                String resNote = "[部分产出] " + abs + "（" + sz + " 字节）";
                t.result = truncate(t.result.isEmpty() ? resNote : resNote + "\n" + t.result, 4000);
            }
        } catch (Exception ignored) { }
    }

    /** retryFailed 重试前：目标报告文件已存在且有内容时追加续写提示（避免从零重读已覆盖部分）。 */
    private static void appendResumeHintIfPartial(TaskState t) {
        if (t == null || t.instruction == null || t.instruction.contains("【续写提示】")) return;
        String path = extractOutputPath(t.instruction);
        if (path.isEmpty()) return;
        try {
            Path p = Paths.get(path);
            if (!Files.isRegularFile(p)) return;
            long sz = Files.size(p);
            if (sz <= 0) return;
            t.instruction = t.instruction + "\n\n【续写提示】上次执行失败/中断时已存在部分产出文件："
                    + p.toAbsolutePath() + "（" + sz + " 字节）。请先用 file_operation read 查看该文件，"
                    + "在其基础上补全未完成部分（不要重复已完成内容、不要从头重读已覆盖的文件），完成后写入同一文件。";
        } catch (Exception ignored) { }
    }

    private static void propagateDependencyFailures(PlanState plan) {
        boolean changed = true;
        while (changed) {
            changed = false;
            for (TaskState t : leavesOf(plan)) {
                if (!"pending".equals(t.status)) continue;
                for (String d : t.deps) {
                    TaskState dep = plan.findTask(d);
                    if (dep == null) continue;
                    if ("failed".equals(dep.status) || "skipped".equals(dep.status)) {
                        t.status = "skipped";
                        t.error = "上游任务 " + dep.id + " 未成功，未执行";
                        changed = true;
                        break;
                    }
                }
            }
        }
        if (changed) refreshDerived(plan);
    }

    private static void resetRunningToPending(PlanState plan, List<TaskState> runnable) {
        if (runnable == null) return;
        for (TaskState t : runnable) {
            if ("running".equals(t.status)) {
                t.status = "pending";
                t.startedAt = 0L;
                t.error = "";
            }
        }
    }

    private static String derivePlanStatus(PlanState plan) {
        int pending = 0, failed = 0, done = 0;
        for (TaskState t : leavesOf(plan)) {
            if ("pending".equals(t.status) || "running".equals(t.status)) pending++;
            else if ("failed".equals(t.status) || "skipped".equals(t.status)) failed++;
            else if ("done".equals(t.status)) done++;
        }
        if (pending > 0) return "active";
        if (failed > 0) return done > 0 ? "partial" : "failed";
        return "done";
    }

    private String effectiveInstruction(PlanState plan, TaskState t, Set<String> runnableIds) {
        StringBuilder sb = new StringBuilder(t.instruction == null ? "" : t.instruction);
        List<TaskState> doneDeps = new ArrayList<>();
        for (String depId : t.deps) {
            if (runnableIds != null && runnableIds.contains(depId)) continue;   // 上游在本次图里，结果经工作流传入
            TaskState dep = plan.findTask(depId);
            if (dep == null || !"done".equals(dep.status)) continue;
            String r = dep.result == null ? "" : dep.result;
            if (r.isEmpty()) continue;
            doneDeps.add(dep);
        }
        if (doneDeps.isEmpty()) return sb.toString().trim();
        final int budget = 6000;
        int used = 0;
        // 无分组的上游叶子：保持原格式；有分组的上游按顶层祖先分组输出（组标题 + 各叶子结果，预算约 6000 字符）
        List<TaskState> plain = new ArrayList<>();
        Map<String, List<TaskState>> grouped = new LinkedHashMap<>();
        for (TaskState dep : doneDeps) {
            boolean groupedDep = dep.parentId != null && !dep.parentId.isEmpty();
            if (!groupedDep) {
                plain.add(dep);
                continue;
            }
            TaskState top = topAncestor(plan, dep);
            String gid = top != null ? top.id : "";
            grouped.computeIfAbsent(gid, k -> new ArrayList<>()).add(dep);
        }
        for (TaskState dep : plain) {
            String r = dep.result == null ? "" : dep.result;
            String piece = "\n\n【上游任务 " + dep.id + " 的结果】\n" + shorten(r, 2000);
            if (used + piece.length() > budget) break;
            sb.append(piece);
            used += piece.length();
        }
        for (Map.Entry<String, List<TaskState>> en : grouped.entrySet()) {
            TaskState top = plan.findTask(en.getKey());
            String gtitle = top != null ? displayTitle(top) : en.getKey();
            StringBuilder gb = new StringBuilder();
            gb.append("\n\n【上游分组「").append(gtitle).append("」的结果】");
            for (TaskState dep : en.getValue()) {
                String r = dep.result == null ? "" : dep.result;
                String piece = "\n- " + dep.id + " " + displayTitle(dep) + "：" + shorten(r, 1200);
                if (used + gb.length() + piece.length() > budget) break;
                gb.append(piece);
            }
            if (gb.length() > 0) {
                sb.append(gb);
                used += gb.length();
            }
        }
        return sb.toString().trim();
    }

    /** 计划 → 供 todo 显示的 md 文本（与 TLTodoSkill 同款格式/标记；层级计划子项缩进，容器行带 (done/total)）。 */
    static String renderPlanText(PlanState plan) {
        int[] c = countStatuses(plan);   // {pending, running, done, failed+skipped}（只计叶子）
        int leafTotal = c[0] + c[1] + c[2] + c[3];
        List<String> counts = new ArrayList<>();
        if (c[1] > 0) counts.add(c[1] + " 进行中");
        if (c[2] > 0) counts.add(c[2] + " 完成");
        if (c[0] > 0) counts.add(c[0] + " 待执行");
        if (c[3] > 0) counts.add(c[3] + " 失败");
        StringBuilder sb = new StringBuilder();
        sb.append("任务清单（").append(leafTotal).append(" 项");
        if (!counts.isEmpty()) sb.append("：").append(String.join(" / ", counts));
        sb.append("）：\n");
        if (plan != null && plan.tasks != null) appendPlanLines(sb, plan, "", 0);
        return sb.toString();
    }

    private static void appendPlanLines(StringBuilder sb, PlanState plan, String parentId, int level) {
        String indent = level == 0 ? "" : repeatStr("  ", level);
        for (TaskState t : plan.tasks) {
            String tp = t.parentId == null ? "" : t.parentId;
            if (!tp.equals(parentId == null ? "" : parentId)) continue;
            sb.append(indent).append("- [").append(marker(t.status)).append("] ").append(displayTitle(t));
            if (isLeaf(plan, t)) {
                sb.append('\n');
            } else {
                int[] cnt = leafCountsOf(plan, t);
                int total = cnt[0] + cnt[1] + cnt[2] + cnt[3];
                sb.append(" (").append(cnt[2]).append("/").append(total).append(")\n");
                appendPlanLines(sb, plan, t.id, level + 1);
            }
        }
    }

    private static String repeatStr(String s, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(s);
        return sb.toString();
    }

    static int[] countStatuses(PlanState plan) {
        int[] c = new int[4];
        for (TaskState t : leavesOf(plan)) {
            if ("running".equals(t.status)) c[1]++;
            else if ("done".equals(t.status)) c[2]++;
            else if ("failed".equals(t.status) || "skipped".equals(t.status)) c[3]++;
            else c[0]++;
        }
        return c;
    }

    private static String marker(String status) {
        if ("running".equals(status)) return "~";
        if ("done".equals(status)) return "x";
        if ("failed".equals(status) || "skipped".equals(status)) return "✗";
        return " ";
    }

    private static String displayTitle(TaskState t) {
        if (t == null) return "";
        String title = t.title == null ? "" : t.title.trim();
        return title.isEmpty() ? t.id : title;
    }

    /** 执行代理的人读标签（来自 agentCatalog 描述首段，如「通用执行助手（默认）：…」→「通用执行助手」；空则回退 alias）。 */
    private static String agentLabelOf(AgentType at) {
        if (at == null) return "";
        String d = at.description == null ? "" : at.description.trim();
        if (!d.isEmpty()) {
            int i1 = d.indexOf('：');
            int i2 = d.indexOf(':');
            int idx = -1;
            if (i1 >= 0 && i2 >= 0) idx = Math.min(i1, i2);
            else if (i1 >= 0) idx = i1;
            else if (i2 >= 0) idx = i2;
            if (idx > 0) d = d.substring(0, idx).trim();
            d = d.replaceAll("[（(].*?[)）]", "").trim();
            if (!d.isEmpty()) return d;
        }
        return at.alias == null ? "" : at.alias;
    }

    private static List<Object> planItemsPayload(PlanState plan, String parentId, Map<String, String> labels) {
        List<Object> out = new ArrayList<>();
        for (TaskState t : childrenOf(plan, parentId)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.id == null ? "" : t.id);
            m.put("parentId", t.parentId == null ? "" : t.parentId);
            m.put("depth", depthOf(plan, t));
            boolean leaf = isLeaf(plan, t);
            m.put("kind", leaf ? "task" : "group");
            m.put("title", displayTitle(t));
            m.put("status", t.status == null ? "pending" : t.status);
            m.put("agent", t.agent == null ? "" : t.agent);
            String agentKey = t.agent == null ? "" : t.agent;
            m.put("agentLabel", labels == null ? agentKey : labels.getOrDefault(agentKey, agentKey));
            int[] cnt = leafCountsOf(plan, t);
            Map<String, Object> counts = new LinkedHashMap<>();
            counts.put("done", cnt[2]);
            counts.put("total", cnt[0] + cnt[1] + cnt[2] + cnt[3]);
            counts.put("running", cnt[1]);
            counts.put("pending", cnt[0]);
            counts.put("failed", cnt[3]);
            m.put("counts", counts);
            if (leaf) {
                // 叶子结果/错误摘要（供任务清单行展开查看；非完整 result，截断 300/200 字符）
                if (t.result != null && !t.result.isEmpty()) m.put("result", shorten(t.result, 300));
                if (t.error != null && !t.error.isEmpty()) m.put("error", shorten(t.error, 200));
            }
            if (!leaf) m.put("children", planItemsPayload(plan, t.id, labels));
            out.add(m);
        }
        return out;
    }

    private void publishTodoEvent(String text, PlanState plan, Ctx ctx) {
        try {
            Object bus = getModuleInFactory("msgBus");
            if (!(bus instanceof IObject)) return;
            int[] c = countStatuses(plan);
            Map<String, String> labels = new LinkedHashMap<>();
            try {
                for (Map.Entry<String, AgentType> e : parseCatalog().entrySet())
                    labels.put(e.getKey(), agentLabelOf(e.getValue()));
            } catch (Throwable ignored) { }
            TLMsg evt = createMsg().setAction("todoEvent")
                    .setParam("text", text)
                    .setParam("sessionId", ctx.eventSid)
                    .setParam("rootSessionId", ctx.eventRoot == null ? "" : ctx.eventRoot)
                    .setParam("userId", ctx.eventUserId)
                    .setParam("pendingCount", c[0])
                    .setParam("inProgressCount", c[1])
                    .setParam("completedCount", c[2])
                    .setParam("failedCount", c[3])
                    .setParam("planId", plan.planId == null ? "" : plan.planId)
                    .setParam("planRevision", plan.revision)
                    .setParam("planDepth", plan.depth)
                    .setParam("parentPlanId", plan.parentPlanId == null ? "" : plan.parentPlanId)
                    .setParam("parentTaskId", plan.parentTaskId == null ? "" : plan.parentTaskId)
                    .setParam("plan", buildPlanPayload(plan, labels));
            evt.setDestination("todoEvent");
            putMsg((IObject) bus, evt);
        } catch (Throwable t) {
            try {
                putLog("dynamic agent todo event publish failed: " + t, LogLevel.DEBUG);
            } catch (Throwable ignored) { }
        }
    }

    /**
     * 拆解完成后的任务说明 → 过程汇报（TLAgentReport.KIND_PLAN）发给调用方 agent，逐级上传到
     * 会话 agent/界面（仅深度 0 的顶层计划上聊天流；嵌套计划只进会话工作态）。
     * 异常全吞：汇报是旁路，不影响任务执行。
     */
    private void publishPlanReport(PlanState plan, Ctx ctx) {
        try {
            if (plan == null || ctx == null || ctx.reportTo.isEmpty()) return;
            IObject target = TLAgentReport.resolveEndpoint(ctx.reportTo);
            if (target == null) return;
            String brief = buildPlanBrief(plan);
            if (brief.isEmpty()) return;
            String callerPath = !ctx.reportPath.isEmpty() ? ctx.reportPath
                    : (!ctx.sysAgentName.isEmpty() ? ctx.sysAgentName : "dynamic_agent");
            TLMsg report = TLAgentReport.build(TLAgentReport.KIND_PLAN, brief,
                    ctx.sysAgentName.isEmpty() ? "dynamic_agent" : ctx.sysAgentName,
                    callerPath + "/dynamic_agent", ctx.reportDepth + 1,
                    plan.depth == 0, ctx.sysSid, ctx.sysRoot, ctx.sysRoundId, ctx.sysUserId);
            putMsg(target, report);
        } catch (Throwable t) {
            try { putLog("dynamic plan report failed: " + t, LogLevel.DEBUG); } catch (Throwable ignored) { }
        }
    }

    /** 计划概述文本（给用户看的任务说明）：N 项 + 叶子标题清单 + 并行/依赖执行方式。 */
    private String buildPlanBrief(PlanState plan) {
        List<TaskState> leaves = leavesOf(plan);
        if (leaves.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("任务已拆分为 ").append(leaves.size()).append(" 项：");
        int shown = 0;
        for (TaskState t : leaves) {
            if (shown >= 12) { sb.append("…"); break; }
            if (shown > 0) sb.append("；");
            String title = displayTitle(t);
            sb.append(t.id).append(" ").append(title == null ? "" : title);
            shown++;
        }
        boolean hasDeps = false;
        for (TaskState t : leaves) {
            if (t.deps != null && !t.deps.isEmpty()) { hasDeps = true; break; }
        }
        sb.append(hasDeps ? "。将按依赖关系并行执行，完成后汇总结果。" : "。将并行执行，完成后汇总结果。");
        return truncate(sb.toString(), 600);
    }

    private static Map<String, Object> buildPlanPayload(PlanState plan, Map<String, String> labels) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("planId", plan.planId == null ? "" : plan.planId);
        root.put("revision", plan.revision);
        root.put("status", plan.status == null ? "" : plan.status);
        root.put("depth", plan.depth);
        root.put("parentPlanId", plan.parentPlanId == null ? "" : plan.parentPlanId);
        root.put("parentTaskId", plan.parentTaskId == null ? "" : plan.parentTaskId);
        int[] c = countStatuses(plan);
        Map<String, Object> top = new LinkedHashMap<>();
        top.put("pending", c[0]);
        top.put("inProgress", c[1]);
        top.put("completed", c[2]);
        top.put("failed", c[3]);
        root.put("topCounts", top);
        root.put("items", planItemsPayload(plan, "", labels));
        return root;
    }

    // ======================== 结果汇总 ========================

    private TLMsg buildPlanResult(PlanState plan, Set<String> files, Set<String> deletedFiles) {
        int done = 0, pending = 0, running = 0, leaves = 0;
        for (TaskState t : leavesOf(plan)) {
            leaves++;
            if ("done".equals(t.status)) done++;
            else if ("pending".equals(t.status)) pending++;
            else if ("running".equals(t.status)) running++;
        }
        String text = buildOutputText(plan);
        TLMsg ret = createMsg().setParam(AI_P_SKILLOUTPUT, text);
        boolean okResult = done > 0 || leaves == 0;
        ret.setParam(RESULT, okResult);
        if (!okResult) {
            ret.setParam(AI_P_ERRORCODE, pending + running > 0 ? "dynamic_task_incomplete" : "dynamic_task_failed");
        }
        if (files != null && !files.isEmpty()) ret.setParam(AI_P_TURN_FILES, new ArrayList<>(files));
        if (deletedFiles != null && !deletedFiles.isEmpty())
            ret.setParam(AI_P_TURN_DELETED_FILES, new ArrayList<>(deletedFiles));
        return ret;
    }

    private String buildOutputText(PlanState plan) {
        int done = 0, failed = 0, skipped = 0, pending = 0, running = 0, leaves = 0;
        for (TaskState t : leavesOf(plan)) {
            leaves++;
            if ("done".equals(t.status)) done++;
            else if ("failed".equals(t.status)) failed++;
            else if ("skipped".equals(t.status)) skipped++;
            else if ("running".equals(t.status)) running++;
            else pending++;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("动态任务计划 ").append(plan.planId).append("（")
                .append(statusLabel(plan.status)).append("）：共 ").append(leaves)
                .append(" 项，完成 ").append(done).append("，失败 ").append(failed);
        if (skipped > 0) sb.append("，跳过 ").append(skipped);
        if (pending + running > 0) sb.append("，未完成 ").append(pending + running);
        if (plan.goal != null && !plan.goal.isEmpty())
            sb.append("\n目标：").append(shorten(plan.goal, 200));
        appendOutputLines(sb, plan, "", 0);
        int unfinished = pending + running;
        if (unfinished > 0) {
            sb.append("\n还有 ").append(unfinished).append(" 项任务未完成，可调用 dynamic_agent(resume=true) 继续执行。");
        }
        if (failed > 0) {
            sb.append("\n有 ").append(failed).append(" 项任务失败")
                    .append(skipped > 0 ? "（另 " + skipped + " 项因上游失败跳过）" : "")
                    .append("，可调用 dynamic_agent(resume=true, retryFailed=true) 只重试失败任务"
                            + "（已完成任务保留不重跑；已有部分报告文件会自动按续写处理）。");
        }
        return truncate(sb.toString(), maxTotalChars);
    }

    private void appendOutputLines(StringBuilder sb, PlanState plan, String parentId, int level) {
        String indent = repeatStr("  ", level);
        for (TaskState t : childrenOf(plan, parentId)) {
            if (!isLeaf(plan, t)) {
                int[] cnt = leafCountsOf(plan, t);
                int total = cnt[0] + cnt[1] + cnt[2] + cnt[3];
                sb.append("\n").append(indent).append("- [").append(marker(t.status)).append("] ")
                        .append(t.id).append(" ").append(displayTitle(t))
                        .append(" (").append(cnt[2]).append("/").append(total).append(")");
                appendOutputLines(sb, plan, t.id, level + 1);
                continue;
            }
            sb.append("\n").append(indent).append("- [").append(marker(t.status)).append("] ")
                    .append(t.id).append(" ").append(displayTitle(t));
            if ("done".equals(t.status)) {
                if (t.result != null && !t.result.isEmpty())
                    sb.append("\n").append(indent).append("  结果：").append(shorten(t.result, maxResultChars));
            } else if ("failed".equals(t.status)) {
                sb.append("\n").append(indent).append("  错误：")
                        .append(shorten(t.error == null || t.error.isEmpty() ? "任务执行失败" : t.error, 600));
            } else if ("skipped".equals(t.status)) {
                sb.append("（").append(t.error == null || t.error.isEmpty() ? "未执行" : shorten(t.error, 200)).append("）");
            }
        }
    }

    private static String statusLabel(String status) {
        if ("done".equals(status)) return "已完成";
        if ("partial".equals(status)) return "部分完成";
        if ("failed".equals(status)) return "失败";
        return "未完成";
    }

    /**
     * 工作流节点 DONE 但节点 Agent 的标准信封为「非 completed」（如达迭代上限 truncated→partial、
     * 请求澄清→input-required、失败/中止/待批等）时返回错误文案；正常（无信封或 completed）返回 null。
     * 工作流引擎只看节点 RESULT（这些终态多为 true），会把截断/请确认当成完成，编排层需兜住。
     */
    private static String nodeEnvelopeIssue(TLMsg out) {
        if (out == null) return null;
        Object envObj = out.getParam(AI_P_AGENTRESULT);
        if (!(envObj instanceof Map)) return null;
        Map<?, ?> env = (Map<?, ?>) envObj;
        Object stObj = env.get("status");
        String status = stObj == null ? "" : String.valueOf(stObj);
        boolean outTruncated = false;
        Object metaObj = env.get(TLAgentResult.F_META);
        if (metaObj instanceof Map) {
            Object ot = ((Map<?, ?>) metaObj).get("outputTruncated");
            outTruncated = ot != null && Boolean.parseBoolean(String.valueOf(ot));
        }
        if (status.isEmpty() || TLAgentResult.STATUS_COMPLETED.equals(status)) {
            if (outTruncated)
                return "子任务输出被截断（自动续写后仍未完整）：" + shorten(extractNodeOutput(out), 300);
            return null;
        }
        String code = "";
        String msg = "";
        Object errObj = env.get("error");
        if (errObj instanceof Map) {
            Object c = ((Map<?, ?>) errObj).get("code");
            Object m = ((Map<?, ?>) errObj).get("message");
            if (c != null) code = String.valueOf(c);
            if (m != null) msg = String.valueOf(m);
        }
        if (msg.isEmpty()) msg = extractNodeOutput(out);
        String prefix;
        if (TLAgentResult.STATUS_INPUT_REQUIRED.equals(status)) {
            prefix = "子任务请求确认/缺少信息";
        } else if (TLAgentResult.STATUS_PARTIAL.equals(status)) {
            prefix = "子任务未完整完成" + (code.isEmpty() ? "（partial）" : "（" + code + "）");
        } else if (TLAgentResult.STATUS_PENDING_APPROVAL.equals(status)) {
            prefix = "子任务等待人工批准";
        } else {
            prefix = "子任务未成功（" + status + (code.isEmpty() ? "" : "/" + code) + "）";
        }
        return msg.isEmpty() ? prefix : prefix + "：" + msg;
    }

    /** 从节点返回消息取正文：aiResponse → 标准信封 content/summary → skillOutput。 */
    private static String extractNodeOutput(TLMsg out) {
        if (out == null) return "";
        String resp = out.getStringParam(AI_P_RESPONSE, "");
        if (resp != null && !resp.trim().isEmpty()) return resp.trim();
        Object env = out.getParam(AI_P_AGENTRESULT);
        if (env instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) env;
            Object content = m.get(TLAgentResult.F_CONTENT);
            if (content != null && !String.valueOf(content).trim().isEmpty())
                return String.valueOf(content).trim();
            Object summary = m.get(TLAgentResult.F_SUMMARY);
            if (summary != null && !String.valueOf(summary).trim().isEmpty())
                return String.valueOf(summary).trim();
        }
        resp = out.getStringParam(AI_P_SKILLOUTPUT, "");
        return resp == null ? "" : resp.trim();
    }

    // ======================== 依赖解析（可覆写，供自测注入） ========================

    protected Object resolveProviderModule() {
        try {
            if (providerModule != null && !providerModule.isEmpty() && moduleFactory != null) {
                Object m = moduleFactory.getModule(providerModule);
                if (m instanceof IObject) return m;
            }
            if (providerAgent != null && !providerAgent.isEmpty()) {
                TLMsg ref = putMsg(providerAgent, createMsg().setAction("getLlmProvider")
                        .setParam("provName", "").setSystemParam(IGNOREMODULEISNULL, true));
                Object p = ref != null ? ref.getParam("provider") : null;
                if (p instanceof IObject) return p;
            }
        } catch (Exception e) {
            putLog("dynamic agent resolve provider failed: " + e, LogLevel.WARN);
        }
        return null;
    }

    protected Object resolveWorkflowModule() {
        if (moduleFactory == null || workflowModule == null || workflowModule.isEmpty()) return null;
        try {
            Object m = moduleFactory.getModule(workflowModule);
            return m instanceof IObject ? m : null;
        } catch (Exception e) {
            putLog("dynamic agent resolve workflow module failed: " + workflowModule + " err=" + e, LogLevel.WARN);
            return null;
        }
    }

    protected TLMsg invokeWorkflow(TLMsg wfMsg) {
        Object wf = resolveWorkflowModule();
        if (!(wf instanceof IObject)) return null;
        if (wf instanceof TLBaseModule) {
            String fn = ((TLBaseModule) wf).getFamilyName();
            if (fn != null && !fn.isEmpty()) wfFamilyHolder.set(fn);
        }
        return putMsg((IObject) wf, wfMsg);
    }

    /**
     * 注销本次 run 创建并注册进控制中心全局注册表的动态节点实例（级联删除其子模块）。
     * 仅当配置了 controlCenterName（skill 从工厂 commonParams 继承）时节点才会注册，未配置直接跳过。
     * @param resolvedFamily 本次调用解析到的 workflow familyName（per-call；空则回退 workflowModule）
     */
    private void unregisterNodeInstances(Collection<String> nodeIds, String resolvedFamily) {
        if (nodeIds == null || nodeIds.isEmpty()) return;
        String cc = getParamNonEmpty(CONTROLCENTER_NAME);
        if (cc == null || cc.isEmpty()) return;
        String wfFamily = (resolvedFamily == null || resolvedFamily.isEmpty())
                ? workflowModule : resolvedFamily;
        if (wfFamily == null || wfFamily.isEmpty()) return;
        for (String nid : nodeIds) {
            try {
                TLMsg m = createMsg().setAction(REGISTRY_UNREGISTER)
                        .setParam(REGISTRY_P_KEY, wfFamily + ":" + nid);
                m.setSystemParam(IGNOREMODULEISNULL, true);
                putMsg(cc, m);
            } catch (Throwable t) {
                putLog("unregister dynamic node failed: " + nid + " err=" + t, LogLevel.DEBUG);
            }
        }
    }

    // ======================== 参数解析 / 工具 ========================

    private Map<String, AgentType> parseCatalog() {
        Map<String, AgentType> out = new LinkedHashMap<>();
        String raw = agentCatalog == null ? "" : agentCatalog.trim();
        if (raw.isEmpty()) raw = WORKER_DEFAULT_CATALOG;
        for (String part : raw.split(";")) {
            String s = part.trim();
            if (s.isEmpty()) continue;
            String[] f = s.split("\\|", 4);
            String alias = f[0].trim();
            if (alias.isEmpty()) continue;
            AgentType at = new AgentType();
            at.alias = alias;
            at.sameClassAs = f.length > 1 && !f[1].trim().isEmpty() ? f[1].trim() : "aiagent";
            at.configFile = f.length > 2 ? f[2].trim() : "";
            at.description = f.length > 3 && !f[3].trim().isEmpty()
                    ? f[3].trim() : ("执行代理 " + alias);
            out.put(alias, at);
        }
        if (out.isEmpty()) {
            AgentType at = new AgentType();
            at.alias = "worker";
            at.sameClassAs = "aiagent";
            at.configFile = "dynamicWorker_config.xml";
            at.description = "通用执行助手（默认）：可读写文件、访问网页、委托公共 Agent 等";
            out.put("worker", at);
        }
        return out;
    }

    private static String defaultAlias(Map<String, AgentType> catalog) {
        if (catalog.containsKey("worker")) return "worker";
        return catalog.keySet().iterator().next();
    }

    /** 进程内单调序号（N-10：planId 兼作异步 handle，随机段仅 1296 种，同毫秒派发理论可撞） */
    private static final AtomicLong PLAN_SEQ = new AtomicLong();

    private static String newPlanId() {
        long now = System.currentTimeMillis();
        long seq = PLAN_SEQ.incrementAndGet();
        return "dp" + Long.toString(now, 36) + Long.toString(seq, 36);
    }

    private static Map<String, String> toStringMap(Object raw) {
        if (!(raw instanceof Map)) return null;
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : ((Map<?, ?>) raw).entrySet()) {
            if (e.getKey() instanceof String)
                out.put((String) e.getKey(), e.getValue() == null ? "" : String.valueOf(e.getValue()));
        }
        return out;
    }

    private static Map<String, TLMsg> toNodeOutputMap(Object raw) {
        if (!(raw instanceof Map)) return null;
        Map<String, TLMsg> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : ((Map<?, ?>) raw).entrySet()) {
            if (e.getKey() instanceof String && e.getValue() instanceof TLMsg)
                out.put((String) e.getKey(), (TLMsg) e.getValue());
        }
        return out;
    }

    private static void addStrings(Object raw, Set<String> out) {
        if (!(raw instanceof List)) return;
        for (Object o : (List<?>) raw) {
            if (o == null) continue;
            String s = String.valueOf(o);
            if (!s.isEmpty()) out.add(s);
        }
    }

    private static void atomicWrite(Path target, String content) throws IOException {
        Path dir = target.toAbsolutePath().getParent();
        if (dir != null) Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, ".dynplan", ".tmp");
        try {
            Files.write(tmp, content.getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) { }
        }
    }

    private TLMsg ok(String s) {
        return createMsg().setParam(RESULT, true).setParam(AI_P_SKILLOUTPUT, truncate(s, maxTotalChars));
    }

    private TLMsg fail(String message) {
        return createMsg().setParam(RESULT, false).setParam(AI_P_ERRORCODE, "dynamic_task_error")
                .setParam(AI_P_SKILLOUTPUT, "动态任务编排失败：" + message);
    }

    private String truncate(String text, int max) {
        if (text == null) return "";
        if (max <= 0 || text.length() <= max) return text;
        return text.substring(0, max) + "\n...[已截断]";
    }

    private static String shorten(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static String msgOf(Throwable e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    private static String asStr(Object raw, String def) {
        if (raw == null) return def;
        if (raw instanceof String) return (String) raw;
        return String.valueOf(raw);
    }

    private static boolean parseBool(Object raw, boolean def) {
        if (raw == null) return def;
        if (raw instanceof Boolean) return (Boolean) raw;
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) return def;
        return "true".equalsIgnoreCase(s) || "1".equals(s) || "yes".equalsIgnoreCase(s);
    }

    private static int intParam(String raw, int def) {
        if (raw == null) return def;
        try { return Integer.parseInt(raw.trim()); }
        catch (NumberFormatException e) { return def; }
    }

    private static int parseDepth(Object raw) {
        if (raw == null) return 0;
        if (raw instanceof Number) return Math.max(0, ((Number) raw).intValue());
        try { return Math.max(0, Integer.parseInt(String.valueOf(raw).trim())); }
        catch (NumberFormatException e) { return 0; }
    }

    // ======================== 数据结构 ========================

    private static final class Ctx {
        String sysSid = "", sysRoot = "", sysUserId = "", sysRoundId = "", sysAgentName = "";
        String eventSid = "", eventRoot = "", eventUserId = "";
        String sessionId = "", rootSessionId = "", userId = "";
        int depth = 0;
        String parentPlanId = "", parentTaskId = "";
        String reportTo = "", reportPath = "";
        int reportDepth = 0;
    }

    private static final class AgentType {
        String alias, sameClassAs, configFile, description;
    }

    static final class PlanState {
        int schemaVersion = 2;
        String planId;
        String goal;
        String status = "active";
        int revision = 1;
        long createdAt;
        long updatedAt;
        String sessionId;
        String rootSessionId;
        String userId;
        /** 嵌套计划关联：父计划 id / 父计划里的任务 id（顶层为空）；depth=调用深度（主控=0） */
        String parentPlanId = "";
        String parentTaskId = "";
        int depth = 0;
        List<TaskState> tasks = new ArrayList<>();

        TaskState findTask(String id) {
            if (id == null || tasks == null) return null;
            for (TaskState t : tasks) if (id.equals(t.id)) return t;
            return null;
        }
    }

    static final class TaskState {
        String id;
        String title;
        String instruction;
        /** 扁平存储 + parentId 派生树：空串=根；有子节点的是容器（清单项/分组），无子节点的是可执行叶子 */
        String parentId = "";
        List<String> deps = new ArrayList<>();
        String agent = "worker";
        String status = "pending";
        String result = "";
        String error = "";
        long startedAt;
        long finishedAt;
    }

    private static final class DecomposeOutcome {
        List<TaskState> tasks;
        String error;

        static DecomposeOutcome ok(List<TaskState> t) {
            DecomposeOutcome o = new DecomposeOutcome();
            o.tasks = t;
            return o;
        }

        static DecomposeOutcome error(String err) {
            DecomposeOutcome o = new DecomposeOutcome();
            o.error = err;
            return o;
        }
    }

    private static final class ParseOutcome {
        List<TaskState> tasks;
        String error;

        static ParseOutcome ok(List<TaskState> t) {
            ParseOutcome o = new ParseOutcome();
            o.tasks = t;
            return o;
        }

        static ParseOutcome error(String err) {
            ParseOutcome o = new ParseOutcome();
            o.error = err;
            return o;
        }
    }

    private static final class LlmOutcome {
        boolean ok;
        String text;
        String error;

        static LlmOutcome ok(String text) {
            LlmOutcome o = new LlmOutcome();
            o.ok = true;
            o.text = text;
            return o;
        }

        static LlmOutcome error(String err) {
            LlmOutcome o = new LlmOutcome();
            o.error = err;
            return o;
        }
    }
}
