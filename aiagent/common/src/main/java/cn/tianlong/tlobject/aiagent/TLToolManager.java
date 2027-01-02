package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.aiagent.policy.ToolPolicySpec;
import cn.tianlong.tlobject.aiagent.workflow.TLAgentWorkflow;
import cn.tianlong.tlobject.base.*;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.utils.TLDataUtils;
import cn.tianlong.tlobject.utils.TLXmlConfigWriter;
import org.xmlpull.v1.XmlPullParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 每 agent 私有的函数表管理模块（"agent 黑盒"的工具管理内脏）。
 * 代码类共享：所有 TLAiAgent 各持一个私有实例（TLAiAgent.runStartMsg 经 getMyModule 创建），
 * 函数表数据互不干扰。家族名代理为 owner（getFamilyName 覆写），工具命名链中本模块不可见。
 *
 * 职责：function 的注册/注销/热加载/重载/启用开关/描述更新/列表，
 * 以及 LLM 函数定义（toolDefs）的缓存与构建、ToolTask 解析（resolveToolCalls）。
 *
 * 工具归工具模块管理：skill/agent 模块实例是本模块的私有子模块（家族名 =
 * agent:tool（经 getFamilyName 代理）），由本模块自己的 modules/modulesClass/modulesParams 管理，
 * 实例化走本模块的 getMyModule/getModule/getNewModule，注册表键由模块自身家族名决定。
 * agent 不参与工具模块表管理。
 *
 * 唯一例外是 msgTool：它不是模块，而是一条预定义消息路由，其消息的 destination 语义是
 * "工具模块的父 agent"——默认执行目标即 owner 本身，显式 dest 经 owner 解析。
 *
 * 配置：本模块的 configFile 由工厂注入（模块配置的 configfile 属性，即 owner 的配置文件
 * 路径），创建时框架自动调用 setConfig 用与 TLAiAgent 同款的解析类解析；
 * attachOwner 绑定 owner 后自初始化各工具。外部协议不变：调用方仍向所属 agent 发
 * AGENT_* 消息，由 agent 薄转发（putMsg）到本模块。
 */
public class TLToolManager extends TLBaseModule implements TLAiAgentParamString {

    // ======================== owner 与配置 ========================

    /** 所属 agent（attachOwner 注入）。仅用于 msgTool 的 destination 语义（父 agent）；
     *  未 attach 时所有入口返回错误/空值，防误用 */
    private TLAiAgent owner;

    /** 从 XML &lt;agents&gt; 解析出的子Agent配置（updateAgent 需要全量 map） */
    private HashMap<String, HashMap<String, String>> agentsConfig;

    // ======================== 函数表（原 TLAiAgent 字段整体搬入） ========================

    /** 统一函数表：function名 → {模块, 动作, 类型}，合并 skill/agent/msgTool */
    private final Map<String, FunctionEntry> functions = new ConcurrentHashMap<>();

    /** 函数表读写锁：写操作（register/unregister/reload）独占，读操作（list/getDefs）共享 */
    private final ReentrantReadWriteLock functionsLock = new ReentrantReadWriteLock();

    /** 函数条目：描述一个 LLM 可调用的 function */
    protected static class FunctionEntry {
        public final String name;        // function 名（LLM 可见）
        public final String action;      // 执行动作（SKILL_EXECUTE / AGENT_CHAT / 自定义 / _msgId_）
        public final String type;        // "skill" / "agent" / "msgTool" / "mcp"
        public final TLBaseModule module; // 目标模块
        public final String description;  // LLM 函数描述
        public final Map<String, Object> paramSchema; // LLM 参数 schema
        public final String nativeName;   // MCP 原生工具名（非 MCP 时 == name）
        public boolean enabled = true;
        public long timeoutMs = 0;        // 单次执行超时（毫秒），0 = 不限时
        /** 会话隔离（agent 条目配置 sessionScope="isolated"）：执行时用内部派生会话 */
        public String sessionScope = "";

        public FunctionEntry(String name, String action, String type, TLBaseModule module,
                             String description, Map<String, Object> paramSchema) {
            this(name, action, type, module, description, paramSchema, name);
        }
        public FunctionEntry(String name, String action, String type, TLBaseModule module,
                             String description, Map<String, Object> paramSchema, String nativeName) {
            this.name = name;
            this.action = action;
            this.type = type;
            this.module = module;
            this.description = description;
            this.paramSchema = paramSchema;
            this.nativeName = nativeName;
        }
    }

    /** 缓存的 function definitions（不可变列表）；随工具集变更失效重建 */
    private volatile List<TLFunctionDefinition> cachedToolDefs;

    /** 工具定义缓存是否需要重建；初始 true，任何工具集变更置 true */
    private volatile boolean toolDefsDirty = true;

    /** 最近一次重建是否有 MCP 工具探活失败（是 → 保持 dirty，下次调用重试连接） */
    private boolean mcpProbeFailed;

    // ======================== 构造 ========================

    public TLToolManager() { super(); }
    public TLToolManager(String name) { super(name); }
    public TLToolManager(String name, TLObjectFactory modulefactory) { super(name, modulefactory); }

    @Override
    protected TLBaseModule init() {
        return this;
    }

    /** 工厂 commonParams 中的控制中心名；未配置为 null（启动时解析一次） */
    private String controlCenterName;

    /** 是否借用公共工具注册中心（agent 参数 borrowPublicTools，默认 true） */
    private boolean borrowPublicTools = true;
    /** 公共工具注册中心模块名（agent 参数 publicToolRegistry，默认 publicToolRegistry） */
    private String publicToolRegistryName = "publicToolRegistry";
    /** 当前解析到的注册中心引用（未启动/不存在时保持 null，后续轮次继续重试查询） */
    private volatile TLPublicToolRegistry publicToolRegistry;
    /** 上次构建 toolDefs 时看到的注册中心 version（用于跨 agent 缓存失效） */
    private volatile long seenPublicRegistryVersion = Long.MIN_VALUE;
    private boolean publicRegistryTypeWarned;

    @Override
    protected void setModuleParams() {
        super.setModuleParams();
        if (params != null) {
            controlCenterName = getParamNonEmpty(CONTROLCENTER_NAME);
            if (params.get(BORROW_PUBLIC_TOOLS) != null)
                borrowPublicTools = TLDataUtils.parseBoolean(params.get(BORROW_PUBLIC_TOOLS), true);
            String reg = getParamNonEmpty(PUBLIC_TOOL_REGISTRY);
            if (reg != null) publicToolRegistryName = reg;
        }
    }

    /**
     * 解析公共工具注册中心：只取工厂中已存在的模块（getModuleInFactory，不触发创建）。
     * 未启动/模块不存在返回 null（按无公共工具处理，不影响本工具管理器运行）；
     * 找到后缓存引用，后续通过 version 判断是否需要重建定义缓存。
     */
    private TLPublicToolRegistry resolvePublicRegistry() {
        if (!borrowPublicTools) return null;
        TLPublicToolRegistry r = publicToolRegistry;
        if (r != null) return r;
        String nm = publicToolRegistryName;
        if (nm == null || nm.trim().isEmpty()) return null;
        try {
            Object o = getModuleInFactory(nm.trim());
            if (o instanceof TLPublicToolRegistry) {
                publicToolRegistry = (TLPublicToolRegistry) o;
                return publicToolRegistry;
            }
            if (o != null && !publicRegistryTypeWarned) {
                publicRegistryTypeWarned = true;
                putLog("模块 " + nm + " 不是公共工具注册中心（需要 TLPublicToolRegistry），已忽略",
                        LogLevel.WARN);
            }
        } catch (Throwable t) {
            putLog("查询公共工具注册中心失败: " + nm + " - " + t, LogLevel.DEBUG);
        }
        return null;
    }

    /**
     * 家族名代理为 owner：本模块只是 agent 的内部管理内脏，不应出现在对外命名链中。
     * 工厂给子工具起名用请求方家族名 → 工具家族名直接是 agent:tool（而非 agent:toolManager:tool），
     * 注册表键/控制台列表/evals resolveTarget 表达的都是"agent↔工具"的隶属关系，
     * 构建隶属关系（经本模块实例化）对命名不可见。
     */
    @Override
    public String getFamilyName() {
        return owner != null ? owner.getFamilyName() : super.getFamilyName();
    }

    /**
     * 框架在 getMyModule 创建本模块时自动调用（configFile 由工厂从模块配置的 configfile
     * 属性注入）。与 TLAiAgent 同款：用 myConfig 解析类解析配置文件（owner 的配置文件即
     * 本模块的配置文件），结果放进框架 mconfig。agent 的 msgTable 等段对本模块无副作用
     * （本模块只处理 AGENT_* 工具管理消息，不匹配 agent 的消息路由）。
     */
    @Override
    protected Object setConfig() {
        myConfig config = new myConfig(configFile, moduleFactory.getConfigDir());
        mconfig = config;
        super.setConfig();
        return config;
    }

    /** 绑定所属 agent（TLAiAgent.initToolManager 调用）。
     *  配置解析已在本模块创建时由框架完成（setConfig），此处绑定 owner 引用（供 msgTool 的
     *  父 agent destination 语义使用）并触发工具自初始化。 */
    public void attachOwner(TLAiAgent ownerAgent) {
        this.owner = ownerAgent;
        initFromConfig();
    }

    // ======================== 消息入口（agent 薄转发到此处） ========================

    @SuppressWarnings("unchecked")
    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        // 通用生命周期消息：绑定所属 agent，必须在 owner 未绑定前允许到达
        if (msg != null && AGENT_TOOLMANAGER_ATTACHOWNER.equals(msg.getAction())) {
            Object o = msg.getParam("owner");
            if (o instanceof TLAiAgent) {
                attachOwner((TLAiAgent) o);
                return createMsg().setParam(RESULT, true);
            }
            return createMsg().setParam(RESULT, false).setParam("error", "attachOwner requires owner");
        }
        if (owner == null) {
            return createMsg().setParam(RESULT, false).setParam("error", "toolManager not attached");
        }
        switch (msg.getAction()) {
            case AGENT_HOTLOADSKILL:    return hotLoadSkill(fromWho, msg);
            case AGENT_HOTUNLOADSKILL:  return hotUnloadSkill(fromWho, msg);
            case AGENT_RELOADSKILL:     return reloadFunction(fromWho, msg, "skill");
            case AGENT_REGISTERSKILL:   return registerFunction(fromWho, msg, "skill");
            case AGENT_UNREGISTERSKILL: return unregisterFunction(fromWho, msg, "skill");
            case AGENT_GETTOOLDISPLAYNAMES:
                return getToolDisplayNames();
            case AGENT_LISTSKILLS:      return listFunctions(fromWho, msg, "skill");
            case AGENT_SETSKILLENABLED: return setSkillEnabled(fromWho, msg);
            case AGENT_UPDATESKILL:     return updateSkill(fromWho, msg);
            case AGENT_UPDATEAGENT:     return updateAgent(fromWho, msg);
            case AGENT_REGISTERAGENT:   return registerFunction(fromWho, msg, "agent");
            case AGENT_UNREGISTERAGENT: return unregisterFunction(fromWho, msg, "agent");
            case AGENT_RELOADAGENT:     return reloadFunction(fromWho, msg, "agent");
            case AGENT_LISTAGENTS:      return listFunctions(fromWho, msg, "agent");
            // 通用实例投递：agent 薄转发到此，消息带实例引用时直投工具子模块
            // （私有子模块外部名字够不着，实例由发起方自备；与具体技能无关）
            // 带实例引用的通用投递（动作名由子模块自解释：runScheduledTask/runScheduledMessage/tasksCmd…）
            case "runScheduledTask":
            case "runScheduledMessage":
            case "tasksCmd":
            case "dispatchToInstance":
                return dispatchToInstance(msg);
            // 黑盒消息接口之一：agent 索取 LLM 函数定义列表（给 LLM 用）
            case AGENT_GETFUNCTIONDEFS:
                return createMsg().setParam(RESULT, true)
                        .setParam(AI_P_FUNCTIONDEFS, getFunctionDefinitions());
            // 黑盒消息接口之二：agent 把 LLM 返回的 tool_calls 交给本模块，
            // 返回可执行的 ToolTask 列表（agent 转交执行模块）
            case AGENT_RESOLVETOOLCALLS: {
                List<TLToolCall> toolCalls = (List<TLToolCall>) msg.getListParam(AI_P_TOOLCALLS, null);
                List<TLToolExecutor.ToolTask> tasks = toolCalls != null
                        ? resolveToolCalls(toolCalls)
                        : new ArrayList<>();
                return createMsg().setParam(RESULT, true).setParam("tasks", tasks);
            }
            case AGENT_LISTBORROWEDTOOLS: {
                List<String> names = new ArrayList<>();
                TLPublicToolRegistry reg = resolvePublicRegistry();
                if (reg != null) {
                    for (FunctionEntry fe : reg.getEntries())
                        if (fe.enabled && !isSelfPublicEntry(fe)) names.add(fe.name);
                }
                return createMsg().setParam(RESULT, true).setParam("functionNames", names);
            }
            default: return null;
        }
    }

    // ======================== 初始化：配置 → functions 表 ========================

    /**
     * 工具管理内脏自初始化：statup 门控 → factoryShared 分支 → 实例化（经 owner 转发）→
     * registerToRegistry → functions 表。配置段本身就是类型声明——放进 &lt;skills&gt; 的就是 skill，
     * 放进 &lt;agents&gt; 的就是 agent。配置来自框架 mconfig（setConfig 时解析的 owner 配置文件）。
     */
    public void initFromConfig() {
        if (owner == null || !(mconfig instanceof myConfig)) return;
        // H-67：functions 变更 + toolDefs 失效必须在写锁内原子完成（与 registerFunction/热加载同契约）；
        // 旧实现三处 functions.put 裸写且不 invalidateToolDefs → 二次 init 后 cachedToolDefs 保持旧快照
        functionsLock.writeLock().lock();
        try {
        myConfig config = (myConfig) mconfig;
        HashMap<String, HashMap<String, String>> skillConfigs = config.getSkills();
        HashMap<String, HashMap<String, String>> agentConfigs = config.getAgents();
        List<TLMsg> msgToolList = config.getMsgTools();

        // 工具归工具模块：把解析到的 skills/agents 配置注入本模块自己的 modulesClass/modulesParams，
        // getMyModule 在本模块内创建工具实例（工具是 toolManager 的私有子模块，家族名
        // = agent:tool（经 getFamilyName 代理），与父 agent 的模块表无关）
        injectOwnConfigs(skillConfigs, agentConfigs);

        // skills → 实例化 + 注册 + functions
        if (skillConfigs != null) {
            for (String name : skillConfigs.keySet()) {
                HashMap<String, String> cfg = skillConfigs.get(name);
                if (!TLDataUtils.parseBoolean(cfg.get("statup"), true)) continue;
                try {
                    TLBaseModule module = createToolModule(name, cfg);
                    registerToRegistry(name, module, "skill");
                    putLog("skill initialized: " + name, LogLevel.DEBUG);
                    if (module instanceof TLBaseSkill) {
                        TLBaseSkill skill = (TLBaseSkill) module;
                        String fnName = skill.getSkillName();
                        // SKILL.md / 类默认描述在模块 setModuleParams 时已加载；优先用它，
                        // 配置 skillDescription / 函数名只作兜底（否则模型只看到函数名）
                        String desc = skill.getSkillDescription();
                        if (desc == null || desc.isEmpty())
                            desc = cfg.getOrDefault("skillDescription", fnName);
                        FunctionEntry fe = new FunctionEntry(fnName, SKILL_EXECUTE, "skill", skill,
                                desc, null);
                        try { fe.timeoutMs = Long.parseLong(cfg.getOrDefault("timeout", "0")) * 1000; }
                        catch (NumberFormatException ignored) {}
                        FunctionEntry previous = functions.put(fnName, fe);
                        if (previous != null && previous.module != skill) {
                            putLog("重复的 LLM 函数名: " + fnName + "（模块 "
                                    + (previous.module != null ? previous.module.getName() : "?")
                                    + " 被 " + name + " 覆盖）；请给技能配置唯一 skillName", LogLevel.WARN);
                        }
                    }
                } catch (Exception e) { putLog("postInit skill failed: " + name, LogLevel.WARN); }
            }
        }

        // agents → 实例化 + 注册 + functions
        agentsConfig = agentConfigs;
        if (agentsConfig != null) {
            for (String name : agentsConfig.keySet()) {
                HashMap<String, String> cfg = agentsConfig.get(name);
                if (!TLDataUtils.parseBoolean(cfg.get("statup"), true)) continue;
                try {
                    TLBaseModule module = createToolModule(name, cfg);
                    registerToRegistry(name, module, "agent");
                    putLog("agent initialized: " + name, LogLevel.DEBUG);
                    String desc = cfg.getOrDefault("description", name);
                    try {
                        TLMsg descMsg = putMsg(module, createMsg().setAction(AGENT_GETDESCRIPTION));
                        if (descMsg != null) {
                            String d = descMsg.getStringParam(AI_P_AGENTDESCRIPTION, null);
                            if (d != null && !d.isEmpty()) desc = d;
                        }
                    } catch (Exception ignored) {}
                    FunctionEntry fe = new FunctionEntry(name, SKILL_EXECUTE, "agent", module,
                            desc, buildAgentParamSchema(module));
                    fe.sessionScope = cfg.getOrDefault("sessionScope", "");
                    try { fe.timeoutMs = Long.parseLong(cfg.getOrDefault("timeout", "0")) * 1000; }
                    catch (NumberFormatException ignored) {}
                    functions.put(name, fe);
                } catch (Exception e) { putLog("postInit agent failed: " + name, LogLevel.WARN); }
            }
        }

        // msgTools → functions（单独处理，语义与 skill/agent 不同）：
        // msgTool 不是模块，是一条预定义消息路由——它的 destination 语义是"工具模块的父 agent"：
        //  - 未配 dest → 执行目标默认就是 owner（父 agent）本身
        //  - 配了 dest → 也经 owner 解析（父 agent 的模块，而非本 registry 的模块）
        // 执行时 ToolExecutor 把消息发给 fn.module（即父 agent 或其子模块），agent 的
        // executeMsgTool 用 fn.name（msgId）经 checkMsgId 按 agent 自己的 msgTable 路由
        if (msgToolList != null) {
            for (TLMsg msgTool : msgToolList) {
                if (!TLDataUtils.parseBoolean(msgTool.getStringParam("statup", null), true)) continue;
                String msgId = msgTool.getMsgId();
                if (msgId == null || msgId.isEmpty()) continue;
                String action = msgTool.getAction();
                String dest = msgTool.getDestination();
                String desc = msgTool.getDescription();
                if (desc == null || desc.isEmpty()) desc = msgId;
                TLBaseModule target = owner;   // 默认目标 = 父 agent
                // 显式 dest = 工厂级模块（跨 agent 可访问），直接从工厂获取。
                // 单个 dest 解析失败（模块 init 抛异常/配置缺失）只跳过该 msgTool，
                // 不能让它中断整段 initFromConfig（后续 skill/agent/msgTool 全部不注册）。
                if (dest != null && !dest.isEmpty()) {
                    try {
                        TLBaseModule destModule = (TLBaseModule) getModule(dest);
                        if (destModule != null) target = destModule;
                    } catch (Exception e) {
                        putLog("msgTool dest resolve failed: " + dest + " (" + e + ")", LogLevel.WARN);
                    }
                }
                Map<String, Object> props = new LinkedHashMap<>();
                String pfa = msgTool.getStringParam("paramsFromArgs", null);
                if (pfa != null && !pfa.isEmpty()) {
                    for (String k : pfa.split(";")) {
                        k = k.trim();
                        if (!k.isEmpty()) props.put(k, Map.of("type", "string", "description", k));
                    }
                }
                Map<String, Object> schema = !props.isEmpty() ? Map.of("type", "object", "properties", props) : null;
                String fnAction = (action != null && !action.isEmpty()) ? action : "msgTool";
                FunctionEntry fe = new FunctionEntry(msgId, fnAction, "msgTool", target, desc, schema);
                try { fe.timeoutMs = Long.parseLong(msgTool.getStringParam("timeout", "0")) * 1000; }
                catch (NumberFormatException ignored) {}
                functions.put(msgId, fe);
            }
        }
            invalidateToolDefs();   // H-67：二次 initFromConfig 后 cachedToolDefs 必须失效
        } finally {
            functionsLock.writeLock().unlock();
        }
    }

    /**
     * 工具模块实例化（原 TLAiAgent.initModules 的 skill/agent 路径）：
     * factoryShared=true 取工厂单例，否则在本模块内创建私有子模块（家族名 = agent:tool（经 getFamilyName 代理））。
     * 工具归工具模块管理，不经父 agent。
     */
    private TLBaseModule createToolModule(String moduleName, HashMap<String, String> cfg) {
        boolean factoryShared = "true".equals(cfg.get("factoryShared"));
        return factoryShared ? (TLBaseModule) getModule(moduleName) : (TLBaseModule) getMyModule(moduleName);
    }

    /** 将 skills/agents 配置注入本模块自己的 modulesClass/modulesParams（getMyModule 自动使用） */
    private void injectOwnConfigs(HashMap<String, HashMap<String, String>> skillConfigs,
                                  HashMap<String, HashMap<String, String>> agentConfigs) {
        if (skillConfigs != null) {
            for (String name : skillConfigs.keySet()) {
                modulesClass.putIfAbsent(name, skillConfigs.get(name));
                modulesParams.putIfAbsent(name, skillConfigs.get(name));
            }
        }
        if (agentConfigs != null) {
            for (String name : agentConfigs.keySet()) {
                modulesClass.putIfAbsent(name, agentConfigs.get(name));
                modulesParams.putIfAbsent(name, agentConfigs.get(name));
            }
        }
    }

    /**
     * 向注册表（控制中心/旧 moduleRegistry）注册工具子模块，以模块自身家族名字为 key
     * （agent:tool（经 getFamilyName 代理）——工具是 toolManager 的私有子模块）。
     * registry 未配置时静默跳过（IGNOREMODULEISNULL）。
     */
    private void registerToRegistry(String subName, Object module, String moduleType) {
        if (module == null) return;
        String familyName = module instanceof TLBaseModule
                ? ((TLBaseModule) module).getFamilyName() : getFamilyName() + ":" + subName;
        TLMsg msg = createMsg().setAction(REGISTRY_REGISTER)
                .setParam(REGISTRY_P_KEY, familyName)
                .setParam(MODULENAME, subName)
                .setParam(INSTANCE, module);
        msg.setSystemParam(IGNOREMODULEISNULL, true);
        putMsgToRegistry(msg);
    }

    /** 向控制中心注册；未配置 controlCenterName 时跳过。 */
    private TLMsg putMsgToRegistry(TLMsg msg) {
        if (controlCenterName == null) return null;
        return putMsg(controlCenterName, msg);
    }

    // ======================== Skill管理 ========================

    /**
     * 热加载第三方脚本 Skill：指定 skillDir 目录名，自动拼出 TLScriptExecutionSkill 配置并创建。
     */
    protected TLMsg hotLoadSkill(Object fromWho, TLMsg msg) {
        String skillDir = msg.getStringParam("skillDir", null);
        String dirError = validateSkillDir(skillDir);
        if (dirError != null) {
            return createMsg().setParam(RESULT, false).setParam("error", dirError);
        }
        // 目录名即模块名；LLM 函数名默认用目录名
        // （旧默认 script_execution 会让同一 Agent 的多个脚本技能互相覆盖，见 checkFunctionNameConflict）
        String moduleName = skillDir;
        String explicitSkillName = msg.getStringParam(AI_P_SKILLNAME, null);
        String skillName;
        if (explicitSkillName == null || explicitSkillName.trim().isEmpty()) {
            skillName = defaultFunctionName(skillDir);
            if (!skillName.equals(skillDir))
                putLog("skillDir '" + skillDir + "' 含非函数名字符，LLM 函数名使用 '" + skillName + "'",
                        LogLevel.INFO, AGENT_HOTLOADSKILL);
        } else {
            skillName = explicitSkillName.trim();
            String fnError = validateFunctionName(skillName);
            if (fnError != null)
                return createMsg().setParam(RESULT, false).setParam("error", fnError);
        }
        String interpreter = msg.getStringParam("interpreter", null);
        String skillDescription = msg.getStringParam("skillDescription", null);
        int maxExecutionTime = msg.getIntParam("maxExecutionTime", 120);
        String timeoutStr = msg.getStringParam("timeout", null);   // 工具级超时（秒，同初始化路径 cfg 的 timeout）
        if (timeoutStr != null && timeoutStr.trim().isEmpty()) timeoutStr = null;
        boolean persist = msg.parseBoolean(HOTLOAD_P_PERSIST, true);

        // 校验脚本目录与技能可用性（与 TLScriptExecutionSkill.resolveScriptDir 路径解析一致）
        String base = moduleFactory == null ? null : moduleFactory.getConfigDir();
        if (base == null || base.isEmpty()) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "无法解析配置目录（moduleFactory/configDir 为空）");
        }
        // 修复 Windows "/D:/..." 问题
        if (base.startsWith("/") && base.length() > 3 && base.charAt(2) == ':')
            base = base.substring(1);
        Path configPath;
        Path skillPath;
        Path scriptsPath;
        try {
            configPath = Paths.get(base);
            skillPath = configPath.resolve("skills").resolve(skillDir).normalize();
            scriptsPath = skillPath.resolve("scripts");
        } catch (InvalidPathException e) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "技能目录路径不合法: " + base + "skills/" + skillDir + "（" + e.getMessage() + "）");
        }
        try {
            if (!Files.isDirectory(scriptsPath)) {
                return createMsg().setParam(RESULT, false)
                        .setParam("error", "脚本目录不存在: " + scriptsPath);
            }
        } catch (SecurityException e) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "脚本目录不可读: " + scriptsPath);
        }
        // 1) scripts 下必须至少有一个可直接执行的脚本（不能只有空目录）
        List<Path> scripts = findUsableScripts(scriptsPath);
        if (scripts.isEmpty()) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "技能不可用: " + scriptsPath + " 下没有可执行脚本（支持 "
                            + String.join("/", new TreeSet<>(SCRIPT_INTERPRETERS.keySet())) + "）");
        }
        // 2) 必须有描述来源：显式 skillDescription，或 SKILL.md / <目录名>.md / <skillName>.md / md/<目录名>.md
        String descError = validateSkillDescription(skillPath, configPath, skillName, skillDescription);
        if (descError != null) {
            return createMsg().setParam(RESULT, false).setParam("error", "技能不可用: " + descError);
        }
        // 3) LLM 函数名冲突：同名条目指向别的模块时拒绝（同一模块重装放行，不静默覆盖）
        String conflict = checkFunctionNameConflict(skillName, moduleName, functions);
        if (conflict != null) {
            return createMsg().setParam(RESULT, false).setParam("error", conflict);
        }
        // 4) 未显式指定解释器时，按第一个脚本扩展名自动识别
        if (interpreter == null || interpreter.trim().isEmpty()) {
            interpreter = interpreterFor(scripts.get(0));
        }

        // 构建 skill 配置
        HashMap<String, String> cfg = new HashMap<>();
        cfg.put(MODULE_SameClassAs, "scriptExecutionSkill");
        cfg.put("statup", "true");
        cfg.put(AI_P_SKILLNAME, skillName);
        cfg.put("interpreter", interpreter);
        cfg.put("maxExecutionTime", String.valueOf(maxExecutionTime));
        if (timeoutStr != null) cfg.put("timeout", timeoutStr);
        cfg.put("allowedScriptDir", "skills/" + skillDir + "/scripts");
        if (skillDescription != null && !skillDescription.trim().isEmpty())
            cfg.put("skillDescription", skillDescription);

        // 注入本模块自己的 modulesClass/modulesParams（工具归工具模块管理）
        modulesClass.put(moduleName, cfg);
        modulesParams.put(moduleName, new HashMap<>(cfg));

        // 创建为本模块的私有子模块（家族名 = agent:moduleName，本模块经 getFamilyName 代理不可见）
        TLBaseModule module = (TLBaseModule) getMyModule(moduleName);
        if (module instanceof TLBaseSkill) {
            TLBaseSkill skill = (TLBaseSkill) module;
            registerToRegistry(moduleName, module, "skill");
            // 与 registerFunction 等路径一致：functions 变更 + 失效标记须在写锁内原子完成
            functionsLock.writeLock().lock();
            try {
                // 重装/改名：清掉指向同一模块的旧函数名，避免一个模块暴露成两个工具
                functions.entrySet().removeIf(e -> e.getValue().module != null
                        && moduleName.equals(e.getValue().module.getName())
                        && !skillName.equals(e.getKey()));
                // SKILL.md / 显式 skillDescription 在模块 setModuleParams 时已进入 skillDescription；
                // 模型工具描述必须用它，否则只看到函数名（本次可用性校验才真正生效）
                String desc = skill.getSkillDescription();
                if (desc == null || desc.isEmpty()) desc = skillName;
                FunctionEntry fe = new FunctionEntry(skillName, SKILL_EXECUTE, "skill", module, desc, null);
                // 与初始化路径 initFromConfig 同口径：从配置 timeout（秒）读工具级超时；
                // 旧实现新建 FunctionEntry 不设 timeoutMs → 热加载技能没有超时保护
                try { fe.timeoutMs = Long.parseLong(cfg.getOrDefault("timeout", "0")) * 1000; }
                catch (NumberFormatException ignored) {}
                functions.put(skillName, fe);
                invalidateToolDefs();
            } finally {
                functionsLock.writeLock().unlock();
            }
            putLog("Hot-loaded skill: " + moduleName + " (dir=" + skillDir + ")", LogLevel.INFO, AGENT_HOTLOADSKILL);

            // 持久化（本模块的 configFile 即 owner 的配置文件，由工厂创建时注入）
            if (persist && configFile != null) {
                try {
                    writeSkillToConfig(moduleName, skillName, interpreter, maxExecutionTime, skillDir, skillDescription, timeoutStr);
                } catch (Exception e) {
                    putLog("persist skill config failed", LogLevel.ERROR, AGENT_HOTLOADSKILL);
                }
            }
            return createMsg().setParam(RESULT, true).setParam(MODULENAME, moduleName);
        }
        return createMsg().setParam(RESULT, false).setParam("error", "create skill failed: " + moduleName);
    }

    /**
     * 校验 skillDir：必须是 skills 下的单一路径段（目录名）。合法返回 null，否则返回错误信息。
     *
     * <p>2026-11-21 事故：WebUI/控制台把技能列表里的家族名（fileAgents:mermaid-flowchart）
     * 填进安装框，skillDir 直接拼进文件系统路径后在 Paths.get 抛 InvalidPathException，
     * 安装动作以未捕获异常结束。这里在拼路径前拒绝所有非单段名，返回结构化错误。</p>
     */
    static String validateSkillDir(String skillDir) {
        if (skillDir == null || skillDir.isEmpty()) return "skillDir required";
        String s = skillDir.trim();
        if (!s.equals(skillDir))
            return "skillDir 不合法: '" + skillDir + "'（不能有首尾空白）";
        if (s.indexOf(':') >= 0)
            return "skillDir 不合法: '" + skillDir + "'。skillDir 只填 skills 下的目录名（如 mermaid-flowchart）；"
                    + "要安装到指定 Agent，请把 Agent 的完整家族名（或唯一短名）放到 targetAgent 参数"
                    + "（如 aiagent_master:fileAgent 或 fileAgent；WebUI 的「目标Agent」框；"
                    + "控制台 /install -s mermaid-flowchart <agent家族名或短名>）";
        if (!s.matches("[A-Za-z0-9][A-Za-z0-9._-]*"))
            return "skillDir 不合法: '" + skillDir + "'（只允许字母/数字/下划线/连字符/点，"
                    + "不能包含 : / \\ 等路径字符；填 skills 下的目录名）";
        if (s.endsWith("."))
            return "skillDir 不合法: '" + skillDir + "'（不能以点结尾，Windows 会吞掉尾点）";
        if (s.matches("(?i)CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9]"))
            return "skillDir 不合法: '" + skillDir + "'（Windows 设备名不能作目录名）";
        return null;
    }

    /** 默认 LLM 函数名：目录名净化成 [A-Za-z0-9_-]，最长 64（工具名规则）。 */
    static String defaultFunctionName(String skillDir) {
        String s = skillDir == null ? "" : skillDir.replaceAll("[^A-Za-z0-9_-]", "_");
        if (s.isEmpty()) s = "script_skill";
        return s.length() > 64 ? s.substring(0, 64) : s;
    }

    /** 显式 AI_P_SKILLNAME 校验：工具名规则，返回错误信息或 null。 */
    static String validateFunctionName(String name) {
        if (name == null || name.isEmpty()) return "LLM 函数名不能为空";
        if (!name.matches("[A-Za-z0-9_-]+"))
            return "LLM 函数名不合法: '" + name + "'（只允许字母/数字/下划线/连字符，不能带点号/路径字符）";
        if (name.length() > 64)
            return "LLM 函数名过长（最多 64 字符）: " + name;
        return null;
    }

    /**
     * 函数名冲突检查：同名条目指向不同模块时返回错误；同一模块（重装/重载）放行。
     * 包可见静态便于自测。
     */
    static String checkFunctionNameConflict(String skillName, String moduleName,
                                            Map<String, FunctionEntry> functions) {
        if (skillName == null || skillName.isEmpty() || functions == null) return null;
        FunctionEntry existing = functions.get(skillName);
        if (existing == null) return null;
        String existingModule = existing.module == null ? "" : existing.module.getName();
        if (moduleName != null && moduleName.equals(existingModule)) return null;
        String owner = existingModule.isEmpty() ? existing.name : existingModule;
        return "LLM 函数名已存在: " + skillName + "（已被 " + existing.type + "「" + owner
                + "」占用）；请用 AI_P_SKILLNAME 指定唯一函数名，或先卸载旧技能";
    }

    /** 脚本扩展名 → 解释器；与 TLSkillInstallerSkill 的安装器保持同一套（扩展名小写带点） */
    private static final Map<String, String> SCRIPT_INTERPRETERS = Map.ofEntries(
            Map.entry(".py", "python"), Map.entry(".sh", "bash"), Map.entry(".bash", "bash"),
            Map.entry(".js", "node"), Map.entry(".mjs", "node"), Map.entry(".rb", "ruby"),
            Map.entry(".pl", "perl"), Map.entry(".ps1", "powershell"), Map.entry(".bat", "cmd"),
            Map.entry(".cmd", "cmd"), Map.entry(".r", "Rscript"), Map.entry(".lua", "lua"));

    /** skills/&lt;dir&gt;/scripts 下可直接执行的脚本（仅直接子文件，按文件名排序）。 */
    static List<Path> findUsableScripts(Path scriptsDir) {
        List<Path> scripts = new ArrayList<>();
        if (scriptsDir == null || !Files.isDirectory(scriptsDir)) return scripts;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(scriptsDir)) {
            for (Path p : stream) {
                if (!Files.isRegularFile(p)) continue;
                String fn = p.getFileName().toString().toLowerCase(Locale.ROOT);
                int dot = fn.lastIndexOf('.');
                if (dot >= 0 && SCRIPT_INTERPRETERS.containsKey(fn.substring(dot))) scripts.add(p);
            }
        } catch (IOException | SecurityException ignored) {
        }
        scripts.sort(Comparator.comparing(p -> p.getFileName().toString()));
        return scripts;
    }

    /** 按脚本扩展名推断解释器（未知回落 python）。 */
    static String interpreterFor(Path script) {
        if (script == null) return "python";
        String fn = script.getFileName().toString().toLowerCase(Locale.ROOT);
        int dot = fn.lastIndexOf('.');
        return dot < 0 ? "python" : SCRIPT_INTERPRETERS.getOrDefault(fn.substring(dot), "python");
    }

    /**
     * 描述来源校验（安装可用性）：显式 skillDescription 直接通过；否则按 loader 的优先级检查
     * SKILL.md → &lt;目录名&gt;.md → &lt;skillName&gt;.md → {configDir}/md/&lt;目录名&gt;.md，
     * 第一个存在的文件必须带非空 frontmatter description，否则返回错误。
     */
    static String validateSkillDescription(Path skillDir, Path configDir, String skillName, String explicitDescription) {
        if (explicitDescription != null && !explicitDescription.trim().isEmpty()) return null;
        if (skillDir == null || skillDir.getFileName() == null) return "技能目录为空";
        String dirName = skillDir.getFileName().toString();
        List<Path> candidates = new ArrayList<>();
        candidates.add(skillDir.resolve("SKILL.md"));
        candidates.add(skillDir.resolve(dirName + ".md"));
        if (skillName != null && !skillName.isEmpty() && !skillName.equals(dirName))
            candidates.add(skillDir.resolve(skillName + ".md"));
        if (configDir != null)
            candidates.add(configDir.resolve("md").resolve(dirName + ".md"));
        for (Path p : candidates) {
            if (!Files.isRegularFile(p)) continue;
            try {
                String content = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
                String desc = TLMdFileLoader.parseFrontmatterDescription(content);
                if (desc != null && !desc.trim().isEmpty()) return null;
                return "描述文件缺少 frontmatter description: " + p;
            } catch (IOException | SecurityException e) {
                return "读取描述文件失败: " + p + "（" + e.getMessage() + "）";
            }
        }
        return "缺少描述文件（skills/" + dirName + "/SKILL.md 或 " + dirName + ".md，或 md/"
                + dirName + ".md 的 frontmatter description，或显式 skillDescription）";
    }

    /** 热卸载 skill：从 functions, owner 的 modulesClass/modulesParams 和配置文件中移除 */
    protected TLMsg hotUnloadSkill(Object fromWho, TLMsg msg) {
        String skillDir = msg.getStringParam("skillDir", null);
        String moduleName = msg.getStringParam(MODULENAME, null);
        boolean persist = msg.parseBoolean(HOTLOAD_P_PERSIST, true);

        // moduleName 优先；否则根据 skillDir 在本模块自己的 modulesParams 中搜索匹配的 allowedScriptDir
        if (moduleName == null || moduleName.isEmpty()) {
            if (skillDir == null || skillDir.isEmpty()) {
                return createMsg().setParam(RESULT, false).setParam("error", "skillDir or moduleName required");
            }
            String targetDir = "skills/" + skillDir + "/scripts";
            if (modulesParams != null) {
                for (Map.Entry<String, HashMap<String, String>> e : modulesParams.entrySet()) {
                    if (targetDir.equals(e.getValue().get("allowedScriptDir"))) {
                        moduleName = e.getKey();
                        break;
                    }
                }
            }
            if (moduleName == null) {
                return createMsg().setParam(RESULT, false).setParam("error", "skill not found for dir: " + skillDir);
            }
        }

        // 从 functions 中移除（按模块名查找 skill 类型）——遍历+删除+失效标记须在写锁内原子完成
        functionsLock.writeLock().lock();
        try {
            String foundFnName = null;
            for (FunctionEntry fe : functions.values()) {
                if ("skill".equals(fe.type) && fe.module != null
                        && moduleName.equals(fe.module.getName())) {
                    foundFnName = fe.name; break;
                }
            }
            if (foundFnName != null) {
                functions.remove(foundFnName);
                invalidateToolDefs();   // 未命中则工具集没变，不必重建（重建会对每个子 agent 探活）
            }
        } finally {
            functionsLock.writeLock().unlock();
        }

        // 从本模块的 modules/modulesClass/modulesParams 移除
        modules.remove(moduleName);
        if (modulesClass != null) modulesClass.remove(moduleName);
        if (modulesParams != null) modulesParams.remove(moduleName);

        // 从 registry 注销（本模块家族名代理为 agent 家族名，键 = agent:moduleName，与注册一致）。
        // IGNOREMODULEISNULL：未配置 moduleRegistry 的部署不能因为一次正常卸载就 shutdown(-1)
        String key = getFamilyName() + ":" + moduleName;
        putMsgToRegistry(createMsg().setAction(REGISTRY_UNREGISTER)
                .setParam(REGISTRY_P_KEY, key)
                .setSystemParam(IGNOREMODULEISNULL, true));

        putLog("Hot-unloaded skill: " + moduleName, LogLevel.INFO, AGENT_HOTUNLOADSKILL);

        // 从配置文件删除（本模块的 configFile 即 owner 的配置文件）
        if (persist && configFile != null) {
            try {
                removeSkillFromConfig(moduleName);
            } catch (Exception e) {
                putLog("remove skill from config failed", LogLevel.ERROR, AGENT_HOTUNLOADSKILL);
            }
        }

        return createMsg().setParam(RESULT, true).setParam(MODULENAME, moduleName);
    }

    /** 从 XML 配置文件中删除指定模块名的 &lt;skill&gt; 条目（DOM 操作） */
    private void removeSkillFromConfig(String moduleName) throws IOException {
        try {
            TLXmlConfigWriter.removeElement(configFile, "skills", "skill", moduleName);
        } catch (Exception e) {
            throw new IOException("remove from <skills> failed: " + moduleName, e);
        }
    }

    /** 将 skill 配置写入 agent XML（DOM 操作，替换已有同名条目） */
    private void writeSkillToConfig(String moduleName, String skillName, String interpreter,
                                     int maxExecutionTime, String skillDir, String skillDescription,
                                     String timeoutStr) throws IOException {
        Map<String, String> attrs = new LinkedHashMap<>();
        attrs.put("sameClassAs", "scriptExecutionSkill");
        attrs.put("statup", "true");
        attrs.put("skillName", skillName);
        if (interpreter != null) attrs.put("interpreter", interpreter);
        attrs.put("maxExecutionTime", String.valueOf(maxExecutionTime));
        if (timeoutStr != null) attrs.put("timeout", timeoutStr);
        attrs.put("allowedScriptDir", "skills/" + skillDir + "/scripts");
        if (skillDescription != null && !skillDescription.trim().isEmpty())
            attrs.put("skillDescription", skillDescription);

        try {
            TLXmlConfigWriter.addOrReplaceElement(configFile, "skills", "skill", moduleName, attrs);
        } catch (Exception e) {
            throw new IOException("write to <skills> failed: " + moduleName, e);
        }
    }

    /** 统一注销 function。type="skill"|"agent"，用于读取对应 msg 参数和持久化目标。 */
    protected TLMsg unregisterFunction(Object fromWho, TLMsg msg, String type) {
        functionsLock.writeLock().lock();
        try {
            String name = "skill".equals(type) ? msg.getStringParam(AI_P_SKILLNAME, "")
                    : msg.getStringParam(AI_P_AGENTNAME, "");
            if (name.isEmpty()) return createMsg().setParam(RESULT, false).setParam("error", type + " name required");
            // 入参可能是函数名（functions 的 key，initFromConfig 用 skillName）或模块名
            // （/uninstall、/reload 传家族名末段，工具家族名按模块名生成）。两者在
            // fileOperationSkill/file_operation 这类配置下不同，必须都认。
            String fnKey = resolveFunctionKey(name, type);
            if (fnKey == null) {
                TLPublicToolRegistry reg = resolvePublicRegistry();
                if (reg != null && reg.findEntry(name) != null)
                    return createMsg().setParam(RESULT, false)
                            .setParam("error", "公共工具由公共配置统一管理，不能在 agent 上注销: " + name);
            }
            FunctionEntry removedFn = fnKey != null ? functions.remove(fnKey) : null;
            if (removedFn != null) {
                String moduleName = removedFn.module instanceof TLBaseModule
                        ? ((TLBaseModule) removedFn.module).getName() : fnKey;
                // 与 reloadFunction 对称：卸下工具后要显式 destroy，否则模块的看门狗线程 /
                // 连接池 / 子进程会活到进程退出。两个例外不销毁：
                //  - factoryShared 实例属于主工厂，其他 agent 可能仍在用；
                //  - INSTANCE 注入的实例由调用方创建（无 modulesClass 配置），不归本管理器所有。
                HashMap<String, String> cfg = modulesClass != null ? modulesClass.get(moduleName) : null;
                boolean ownedInstance = cfg != null && !"true".equals(cfg.get("factoryShared"));
                // H-66：modules* 配置/实例不按 type 区分——同名模块可能仍被其它 type 的条目引用
                // （functions 里还有指向该模块的 FunctionEntry）；只有无人引用时才清理与销毁
                boolean stillReferenced = false;
                for (FunctionEntry other : functions.values()) {
                    if (other == null || other.module == null) continue;
                    if (other.module == removedFn.module) { stillReferenced = true; break; }
                    if (other.module instanceof TLBaseModule) {
                        String on = ((TLBaseModule) other.module).getName();
                        if (moduleName.equals(on) || fnKey.equals(on)) { stillReferenced = true; break; }
                    }
                }
                if (!stillReferenced) {
                    // modules 的 key 不统一：配置路径按模块名（getMyModule），INSTANCE 注入路径按函数名
                    modules.remove(moduleName);
                    if (!moduleName.equals(fnKey)) modules.remove(fnKey);
                    if (modulesClass != null) modulesClass.remove(moduleName);
                    if (modulesParams != null) modulesParams.remove(moduleName);
                    if (ownedInstance && removedFn.module instanceof TLBaseModule) {
                        try {
                            putMsg((TLBaseModule) removedFn.module, createMsg().setAction(MODULE_DESTROY));
                        } catch (Exception e) {
                            putLog("retire old " + type + " failed: " + e, LogLevel.WARN);
                        }
                    }
                }
                invalidateToolDefs();
                // registry 注册键 = 模块自身家族名（registerToRegistry），不能用"agent:函数名"拼
                String registryKey = removedFn.module instanceof TLBaseModule
                        ? ((TLBaseModule) removedFn.module).getFamilyName()
                        : getFamilyName() + ":" + moduleName;
                if (registryKey != null && !registryKey.isEmpty()) {
                    putMsgToRegistry(createMsg().setAction(REGISTRY_UNREGISTER)
                            .setParam(REGISTRY_P_KEY, registryKey)
                            .setSystemParam(IGNOREMODULEISNULL, true));
                }
                boolean persist = msg.parseBoolean(HOTLOAD_P_PERSIST, true);
                if (persist && configFile != null) {
                    try {
                        TLXmlConfigWriter.removeElement(configFile, type + "s", type, moduleName);
                    } catch (Exception ex) {
                        putLog("remove " + type + " from config failed: " + ex, LogLevel.ERROR);
                    }
                }
            }
            return createMsg().setParam(RESULT, removedFn != null)
                    .setParam("error", removedFn != null ? null : type + " 不存在: " + name);
        } finally {
            functionsLock.writeLock().unlock();
        }
    }

    /**
     * 按函数名或模块名定位 functions 的 key（两者可能不同，如 fileOperationSkill / file_operation）。
     * 只认同 type 的条目——防止 unregisterSkill 误删同名 agent/msgTool。调用方须持 functionsLock。
     */
    private String resolveFunctionKey(String name, String type) {
        FunctionEntry byName = functions.get(name);
        if (byName != null && type.equals(byName.type)) return name;
        for (Map.Entry<String, FunctionEntry> e : functions.entrySet()) {
            FunctionEntry fe = e.getValue();
            if (type.equals(fe.type) && fe.module instanceof TLBaseModule
                    && name.equals(((TLBaseModule) fe.module).getName())) {
                return e.getKey();
            }
        }
        return null;
    }

    /** 统一列出 function。type="skill"|"agent"（合并借用的公共工具名，只读展示） */
    protected TLMsg listFunctions(Object fromWho, TLMsg msg, String type) {
        List<String> names = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (FunctionEntry fe : functions.values()) {
            if (!type.equals(fe.type)) continue;
            names.add(fe.name);
            seen.add(fe.name);
        }
        TLPublicToolRegistry reg = resolvePublicRegistry();
        if (reg != null) {
            for (FunctionEntry fe : reg.getEntries()) {
                if (type.equals(fe.type) && fe.enabled && !isSelfPublicEntry(fe)
                        && !seen.contains(fe.name)) {
                    names.add(fe.name);
                    seen.add(fe.name);
                }
            }
        }
        return createMsg().setParam(RESULT, true).setParam(type + "s", names);
    }

    /**
     * 运行时注册 function（INSTANCE 直接注入或按配置创建）。
     */
    protected TLMsg registerFunction(Object fromWho, TLMsg msg, String type) {
        functionsLock.writeLock().lock();
        try {
            // INSTANCE 直接注入模式：已有现成的模块实例，跳过 getMyModule 创建
            Object instance = msg.getParam(INSTANCE);
            if (instance instanceof TLBaseModule) {
                TLBaseModule module = (TLBaseModule) instance;
                String name = "skill".equals(type)
                        ? (module instanceof TLBaseSkill ? ((TLBaseSkill) module).getSkillName() : module.getName())
                        : module.getName();
                if (name == null || name.isEmpty())
                    return createMsg().setParam(RESULT, false).setParam("error", "module name empty");
                modules.put(name, module);
                registerToRegistry(name, module, type);
                String desc;
                if ("skill".equals(type) && module instanceof TLBaseSkill) {
                    desc = ((TLBaseSkill) module).getSkillDescription();
                    if (desc == null || desc.isEmpty()) desc = module.getName();
                } else {
                    desc = module.getName();
                }
                functions.put(name, new FunctionEntry(name, SKILL_EXECUTE, type, module,
                        desc, "agent".equals(type) ? buildAgentParamSchema(module) : null));
                invalidateToolDefs();
                return createMsg().setParam(RESULT, true).setParam("name", name);
            }

            String name = "skill".equals(type) ? msg.getStringParam(AI_P_SKILLNAME, "")
                    : msg.getStringParam(AI_P_AGENTNAME, "");
            if (name.isEmpty()) return createMsg().setParam(RESULT, false).setParam("error", type + " name required");
            HashMap<String, String> cfg = new HashMap<>(msg.getMapParam(AI_P_AGENTCONFIG,
                    msg.getMapParam(MODULE_PARAMS, new HashMap<>())));
            cfg.putIfAbsent(MODULE_CLASSFILE, msg.getStringParam(MODULE_CLASSFILE, ""));
            // 注入本模块自己的 modulesClass/modulesParams，getMyModule 才能找到 class/config
            modulesClass.put(name, cfg);
            modulesParams.put(name, cfg);
            TLBaseModule module = (TLBaseModule) getMyModule(name);
            if (module == null) return createMsg().setParam(RESULT, false).setParam("error", "create failed: " + name);
            registerToRegistry(name, module, type);
            functions.put(name, new FunctionEntry(name, SKILL_EXECUTE, type, module,
                    cfg.getOrDefault("description", name), "agent".equals(type) ? buildAgentParamSchema(module) : null));
            invalidateToolDefs();
            boolean persist = msg.parseBoolean(HOTLOAD_P_PERSIST, true);
            if (persist && configFile != null) {
                Map<String, String> attrs = new LinkedHashMap<>(cfg);
                TLXmlConfigWriter.addOrReplaceElement(configFile, type + "s", type, name, attrs);
            }
            return createMsg().setParam(RESULT, true).setParam("name", name);
        } catch (Exception e) {
            return createMsg().setParam(RESULT, false).setParam("error", "register failed: " + e);
        } finally {
            functionsLock.writeLock().unlock();
        }
    }

    /** 统一重载 function。type="skill"|"agent" */
    protected TLMsg reloadFunction(Object fromWho, TLMsg msg, String type) {
        functionsLock.writeLock().lock();
        try {
            String name = "skill".equals(type) ? msg.getStringParam(AI_P_SKILLNAME, "")
                    : msg.getStringParam(AI_P_AGENTNAME, "");
            // 脚本 skill（/reload -s）传 skillDir：目录名即模块名，从 functions 反查函数名
            if (name.isEmpty() && "skill".equals(type)) {
                String skillDir = msg.getStringParam("skillDir", "");
                if (!skillDir.isEmpty()) {
                    for (Map.Entry<String, FunctionEntry> e : functions.entrySet()) {
                        FunctionEntry fe = e.getValue();
                        if ("skill".equals(fe.type) && fe.module instanceof TLBaseModule
                                && skillDir.equals(((TLBaseModule) fe.module).getName())) {
                            name = e.getKey();
                            break;
                        }
                    }
                    if (name.isEmpty())
                        return createMsg().setParam(RESULT, false)
                                .setParam("error", "skill not found by skillDir: " + skillDir);
                }
            }
            if (name.isEmpty()) return createMsg().setParam(RESULT, false).setParam("error", type + " name required");
            // 与 unregister 同：入参可能是模块名（/reload -bs 传家族名末段），按函数名或模块名都认
            String fnKey = resolveFunctionKey(name, type);
            if (fnKey == null) {
                TLPublicToolRegistry reg = resolvePublicRegistry();
                if (reg != null && reg.findEntry(name) != null)
                    return createMsg().setParam(RESULT, false)
                            .setParam("error", "公共工具由公共配置统一管理，不能在 agent 上重载: " + name
                                    + "（请重载公共工具注册中心）");
                return createMsg().setParam(RESULT, false).setParam("error", type + " not found: " + name);
            }
            FunctionEntry old = functions.get(fnKey);
            // 模块名可能与函数名不同（如 fileOperationSkill 的函数名是 file_operation），
            // 以旧实例的实际模块名为准重建；脚本 skill 的模块名即 skillDir（目录名）
            String moduleName = (old.module instanceof TLBaseModule)
                    ? ((TLBaseModule) old.module).getName() : name;
            TLBaseModule newModule = (TLBaseModule) getNewModule(moduleName);
            if (newModule == null) return createMsg().setParam(RESULT, false).setParam("error", "reload failed: " + moduleName);
            // 退役旧实例：热重载走 getNewModule 换实例，框架不会自动 destroy——
            // 旧实例的看门狗线程 / 连接池 / 子进程会一直留着（destroy 各实现均幂等）
            if (old.module instanceof TLBaseModule && old.module != newModule) {
                try {
                    putMsg((TLBaseModule) old.module, createMsg().setAction(MODULE_DESTROY));
                } catch (Exception e) {
                    putLog("retire old " + type + " failed: " + e, LogLevel.WARN);
                }
            }
            modules.put(moduleName, newModule);
            // INSTANCE 注入路径的 modules key 是函数名；与模块名不同时清掉旧 key，否则残留旧实例
            if (!moduleName.equals(fnKey)) modules.remove(fnKey);
            // 重建条目必须继承运行时状态：enabled 是用户显式开关（/enableskill 后重载不能复活），
            // timeoutMs 来自配置（丢了就变成"不限时"）；nativeName 同理（当前重载只走 skill/agent，
            // MCP 的 mcp 类型不经过这里，但保留以防将来放开）
            // 技能重载刷新描述：改了 SKILL.md 后 /reload 应立即生效；新模块没描述才沿用旧值
            String newDescription = old.description;
            if ("skill".equals(old.type) && newModule instanceof TLBaseSkill) {
                String d = ((TLBaseSkill) newModule).getSkillDescription();
                if (d != null && !d.isEmpty()) newDescription = d;
            }
            FunctionEntry newEntry = new FunctionEntry(fnKey, old.action, old.type, newModule,
                    newDescription, old.paramSchema, old.nativeName);
            newEntry.enabled = old.enabled;
            newEntry.timeoutMs = old.timeoutMs;
            functions.put(fnKey, newEntry);
            registerToRegistry(moduleName, newModule, type);
            invalidateToolDefs();
            return createMsg().setParam(RESULT, true).setParam("name", name);
        } finally {
            functionsLock.writeLock().unlock();
        }
    }

    protected TLMsg setSkillEnabled(Object fromWho, TLMsg msg) {
        functionsLock.writeLock().lock();
        try {
            String skillName = msg.getStringParam(AI_P_SKILLNAME, "");
            FunctionEntry fe = skillName.isEmpty() ? null : functions.get(skillName);
            TLBaseSkill skill = (fe != null && "skill".equals(fe.type)
                    && fe.module instanceof TLBaseSkill) ? (TLBaseSkill) fe.module : null;
            if (skill == null) {
                return createMsg().setParam(RESULT, false).setParam("error", "skill not found: " + skillName);
            }
            boolean enabled = msg.parseBoolean(AI_P_ENABLED, true);
            skill.setEnabled(enabled);
            fe.enabled = enabled;
            invalidateToolDefs();
            return createMsg().setParam(RESULT, true)
                    .setParam(AI_P_SKILLNAME, skillName).setParam(AI_P_ENABLED, enabled);
        } finally {
            functionsLock.writeLock().unlock();
        }
    }

    /**
     * 更新已注册 skill 的 tool 定义（描述 / 参数 schema）。只改 tool 定义层，
     * 不涉及业务运行参数（需改业务参数走 unregisterSkill + registerSkill 重建）。
     * 传入哪个改哪个；有改动则失效工具定义缓存。
     */
    @SuppressWarnings("unchecked")
    protected TLMsg updateSkill(Object fromWho, TLMsg msg) {
        functionsLock.writeLock().lock();
        try {
            String skillName = msg.getStringParam(AI_P_SKILLNAME, "");
            FunctionEntry fe = skillName.isEmpty() ? null : functions.get(skillName);
            TLBaseSkill skill = (fe != null && "skill".equals(fe.type)
                    && fe.module instanceof TLBaseSkill) ? (TLBaseSkill) fe.module : null;
            if (skill == null) {
                return createMsg().setParam(RESULT, false).setParam("error", "skill not found: " + skillName);
            }
            boolean changed = false;
            if (msg.containsParam(AI_P_SKILLDESCRIPTION)) {
                skill.setSkillDescription(msg.getStringParam(AI_P_SKILLDESCRIPTION, ""));
                changed = true;
            }
            if (msg.containsParam(AI_P_SKILLPARAMS)) {
                skill.setParameterSchema((Map<String, Object>) msg.getMapParam(AI_P_SKILLPARAMS, new LinkedHashMap<>()));
                changed = true;
            }
            if (changed) invalidateToolDefs();
            return createMsg().setParam(RESULT, true).setParam(AI_P_SKILLNAME, skillName);
        } finally {
            functionsLock.writeLock().unlock();
        }
    }

    /**
     * 更新已注册子 Agent 的描述。改后失效工具定义缓存。
     */
    protected TLMsg updateAgent(Object fromWho, TLMsg msg) {
        functionsLock.writeLock().lock();
        try {
            String agentName = msg.getStringParam(AI_P_AGENTNAME, "");
            if (agentName.isEmpty() || agentsConfig == null || !agentsConfig.containsKey(agentName)) {
                return createMsg().setParam(RESULT, false).setParam("error", "agent not found: " + agentName);
            }
            String description = msg.getStringParam(AI_P_AGENTDESCRIPTION, "");
            agentsConfig.get(agentName).put("description", description);
            // 工具定义重建读的是 FunctionEntry.description（不是 agentsConfig）：
            // 只改配置会让热更新静默失效，LLM 永远看到旧描述。entry 的字段是 final，
            // 用旧字段 + 新描述换一个新条目，并继承运行时状态（enabled/timeoutMs）。
            FunctionEntry old = functions.get(agentName);
            if (old != null && "agent".equals(old.type)) {
                FunctionEntry updated = new FunctionEntry(old.name, old.action, old.type, old.module,
                        description, old.paramSchema, old.nativeName);
                updated.enabled = old.enabled;
                updated.timeoutMs = old.timeoutMs;
                functions.put(agentName, updated);
            }
            invalidateToolDefs();
            return createMsg().setParam(RESULT, true).setParam(AI_P_AGENTNAME, agentName);
        } finally {
            functionsLock.writeLock().unlock();
        }
    }

    // ======================== 工具定义缓存 ========================

    /** 标记工具定义缓存失效，下次 getFunctionDefinitions 会重建。 */
    private void invalidateToolDefs() { toolDefsDirty = true; }

    /**
     * 对外入口（chat 循环调用）：返回缓存的 function definitions。
     * 首次调用或工具集变更（toolDefsDirty）后重建，否则直接返回缓存的不可变列表。
     * 双检锁与所有失效方法（register/unregister/update skill/agent）使用 functionsLock 协调。
     */
    public List<TLFunctionDefinition> getFunctionDefinitions() {
        if (owner == null) return Collections.emptyList();
        TLPublicToolRegistry reg = resolvePublicRegistry();
        long regVersion = reg != null ? reg.getVersion() : -1L;
        List<TLFunctionDefinition> local = cachedToolDefs;
        if (!toolDefsDirty && local != null && regVersion == seenPublicRegistryVersion) return local;
        functionsLock.writeLock().lock();
        try {
            reg = resolvePublicRegistry();
            regVersion = reg != null ? reg.getVersion() : -1L;
            if (toolDefsDirty || cachedToolDefs == null || regVersion != seenPublicRegistryVersion) {
                cachedToolDefs = Collections.unmodifiableList(rebuildFunctionDefinitions(reg));
                seenPublicRegistryVersion = regVersion;
                // MCP 探活失败时保持 dirty（下次调用重试连接；ensureInitialized 自带退避）；
                // 惰性连接的 MCP agent 首次未连上不会把空工具集永久固化进缓存
                toolDefsDirty = mcpProbeFailed;
            }
            return cachedToolDefs;
        } finally {
            functionsLock.writeLock().unlock();
        }
    }

    /**
     * 从已注册functions构建function definitions列表。
     * agent 类型会先探 AGENT_GETTOOLDEFS——MCP agent 可贡献多个工具定义。
     * 最后追加公共工具注册中心的定义（同名时本 agent 本地配置优先）。
     */
    @SuppressWarnings("unchecked")
    private List<TLFunctionDefinition> rebuildFunctionDefinitions(TLPublicToolRegistry reg) {
        List<TLFunctionDefinition> defs = new ArrayList<>();
        boolean mcpProbeFailed = false;

        // 内建工具 request_clarification
        defs.add(TLFunctionDefinition.fromSkill(
                AGENT_REQUESTCLARITY,
                "当缺少必要信息无法完成任务时调用此工具请求用户确认。不要猜测或编造信息。",
                Map.of("question", Map.of("type", "string", "description", "需要用户确认的具体问题"))));

        // 已处理过的 function name（避免 MCP 贡献的工具和自身同名冲突）
        Set<String> added = new HashSet<>();
        added.add(AGENT_REQUESTCLARITY);

        // MCP 条目由 agent 实时贡献，重建时要替换；但不能先删后探——AGENT_GETTOOLDEFS
        // 临时失败（MCP server 抖动）会让旧工具消失且 dirty 已清、不会自动重试。
        // 先收集：探活成功的 agent 才替换其旧条目，失败的保留上一版。
        Set<TLBaseModule> currentAgents = new HashSet<>();
        Set<TLBaseModule> probedAgents = new HashSet<>();
        List<FunctionEntry> newMcpEntries = new ArrayList<>();

        for (FunctionEntry fe : new ArrayList<>(functions.values())) {
            if ("mcp".equals(fe.type)) continue;   // 旧 MCP 条目：最后统一按探活结果替换
            if (!fe.enabled) continue;

            boolean isMcpAgent =
                    fe.module instanceof cn.tianlong.tlobject.aiagent.mcp.TLMcpAgent;

            // agent 类型先探 AGENT_GETTOOLDEFS——MCP agent 贡献多个工具
            if ("agent".equals(fe.type) && fe.module != null) {
                currentAgents.add(fe.module);
                try {
                    TLMsg defsMsg = putMsg(fe.module, createMsg().setAction(AGENT_GETTOOLDEFS));
                    // 失败探测（RESULT=false）不能算"探活成功"：否则下方清理会把该 agent 的旧 MCP
                    // 条目全部删掉，与"探活失败保留旧条目、下次 dirty 重建再试"的约定相反。
                    // 缺 RESULT 按成功处理（兼容不返回 RESULT 的 agent；当前 MCP 恒为 true）。
                    boolean probeOk = defsMsg != null && defsMsg.parseBoolean(RESULT, true);
                    if (probeOk) {
                        List<TLFunctionDefinition> contributed =
                                (List<TLFunctionDefinition>) defsMsg.getListParam(AI_P_FUNCTIONDEFS, null);
                        Map<String, String> routes =
                                (Map<String, String>) defsMsg.getMapParam(AI_P_TOOLROUTES, null);
                        if (contributed != null) {
                            for (TLFunctionDefinition toolDef : contributed) {
                                String toolName = toolDef.getName();
                                if (added.contains(toolName)) continue;
                                added.add(toolName);
                                defs.add(toolDef);
                                // MCP 工具注册到 functions：LLM 名=toolName，原生名=nativeTool
                                String nativeTool = routes != null ? routes.get(toolName) : toolName;
                                newMcpEntries.add(new FunctionEntry(toolName, MCP_CALLTOOL, "mcp",
                                        fe.module, toolDef.getDescription() != null ? toolDef.getDescription() : toolName,
                                        null, nativeTool != null ? nativeTool : toolName));
                            }
                        }
                        // 探活成功（含"现在不贡献任何工具"）：可以替换该 agent 的旧贡献
                        probedAgents.add(fe.module);
                    } else {
                        if (isMcpAgent) mcpProbeFailed = true;
                        if (defsMsg != null) {
                            putLog("AGENT_GETTOOLDEFS failed for " + fe.name + ": "
                                    + defsMsg.getStringParam("error", "unknown"), LogLevel.WARN);
                        }
                    }
                } catch (Exception e) {
                    if (isMcpAgent) mcpProbeFailed = true;
                    putLog("AGENT_GETTOOLDEFS failed for " + fe.name + ": " + e, LogLevel.DEBUG);
                }
            }

            // agent 自身也作为一个 function（单任务委托）。MCP Agent 例外：它没有 LLM，
            // 只实现 callTool/listTools，不处理 chat/task；把它暴露出去会让模型误以为
            // 能传 task 让它执行（实测 filesystemMcp 返回 [无响应]，空耗迭代）。
            if (!isMcpAgent && !added.contains(fe.name)) {
                added.add(fe.name);
                TLFunctionDefinition def;
                if (fe.paramSchema != null) {
                    def = TLFunctionDefinition.fromSkill(fe.name, fe.description, fe.paramSchema);
                } else if (fe.module instanceof TLBaseSkill) {
                    try { def = ((TLBaseSkill) fe.module).buildFunctionDefinition(); }
                    catch (Exception e) { def = TLFunctionDefinition.fromSkill(fe.name, fe.description, null); }
                } else {
                    def = TLFunctionDefinition.fromSkill(fe.name, fe.description, fe.paramSchema);
                }
                defs.add(def);
            }
        }

        // 替换规则：探活成功 → 用本次贡献替换旧 MCP 条目；agent 已移除 → 清掉其旧条目；
        // 探活失败 → 保留旧条目（下次 dirty 重建再试，不因一次抖动丢工具）
        functions.entrySet().removeIf(e -> "mcp".equals(e.getValue().type)
                && (probedAgents.contains(e.getValue().module)
                    || !currentAgents.contains(e.getValue().module)));
        for (FunctionEntry fe : newMcpEntries) functions.put(fe.name, fe);
        this.mcpProbeFailed = mcpProbeFailed;

        // 公共工具注册中心：追加未与本地函数同名的定义（本地配置优先，含本地已禁用同名条目）；
        // 指向 owner 自身的共享条目（如 fileAgent 作为公共 agent 时）隐藏，防自调用递归
        if (reg != null) {
            Set<String> selfNames = new HashSet<>();
            for (FunctionEntry pe : reg.getEntries()) {
                if (isSelfPublicEntry(pe)) selfNames.add(pe.name);
            }
            for (TLFunctionDefinition pd : reg.getDefinitions()) {
                if (pd == null || pd.getName() == null || pd.getName().isEmpty()) continue;
                String pn = pd.getName();
                if (selfNames.contains(pn) || added.contains(pn) || functions.containsKey(pn)) continue;
                added.add(pn);
                defs.add(pd);
            }
        }

        return defs;
    }

    /**
     * 构建委托子Agent的参数schema（task描述）
     */
    protected Map<String, Object> buildDelegateParamSchema() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("task", Map.of("type", "string", "description", "要交给专业Agent处理的任务描述"));
        return schema;
    }

    /**
     * agent 委托 schema：工作流 Agent、启用 checkpoint 的 Agent 组额外暴露
     * resumeStoppedRound（"继续"被用户停止的同一工作流/组）。
     * 其他 agent 不加——该参数只有工作流/组宿主认识，暴露给普通 agent 会让模型误用。
     */
    private Map<String, Object> buildAgentParamSchema(TLBaseModule module) {
        return agentParamSchemaFor(module);
    }

    /** 公共注册中心建 agent 条目时复用：与本地 agents 同一份委托 schema。 */
    static Map<String, Object> agentParamSchemaFor(TLBaseModule module) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("task", Map.of("type", "string", "description", "要交给专业Agent处理的任务描述"));
        // 标准输入信封载荷（可选）：上游结构化数据/输入文件路径，原样传给子 Agent
        schema.put("data", Map.of("type", "object", "description",
                "可选：要原样传给子 Agent 的结构化输入数据（JSON 对象）"));
        schema.put("artifacts", Map.of("type", "array", "description",
                "可选：要传给子 Agent 的输入文件路径列表（字符串数组）",
                "items", Map.of("type", "string")));
        boolean resumable = module instanceof TLAgentWorkflow
                || (module instanceof TLAgentGroup
                    && ((TLAgentGroup) module).isCheckpointEnabled());
        if (resumable) {
            schema.put("resumeStoppedRound", Map.of("type", "string", "description",
                    "仅用于继续上一轮被用户停止的同一工作流/Agent 组：传系统提示「【上一轮被用户停止（可继续）】」"
                            + "里给出的 roundId。宿主会用同一 run / 快照续跑（已完成节点/成员不重跑），"
                            + "不会新建 run；不需要继续时不要传。"));
        }
        return schema;
    }

    /** 公共注册中心条目若指向 owner 自身（如共享 fileAgent 借用公共注册中心时）必须隐藏，防自调用递归。 */
    private boolean isSelfPublicEntry(FunctionEntry fe) {
        return fe != null && owner != null && fe.module == owner;
    }

    // ======================== ToolTask 解析（chat 循环 → ToolExecutor 的桥） ========================

    /**
     * 将 LLM 返回的 tool_calls 解析为 ToolTask 列表（查 functions 表 + 校验 + 路由）。
     * request_clarification 在此处理（不入 ToolExecutor），通过返回结果中的 clarified 标记告知 doChat。
     */
    @SuppressWarnings("unchecked")
    private List<TLToolExecutor.ToolTask> resolveToolCalls(List<TLToolCall> toolCalls) {
        if (owner == null) return new ArrayList<>();
        List<TLToolExecutor.ToolTask> tasks = new ArrayList<>();
        for (TLToolCall tc : toolCalls) {
            String functionName = tc.getFunctionName();

            // 畸形 tool_call（function.name 缺失）：functions.get(null) 会 NPE，
            // 被上层当成"内部错误"；这里转成可回喂的明确结果，让模型重新生成。
            if (functionName == null || functionName.isEmpty()) {
                putLog("Tool call without function name, skipped", LogLevel.WARN);
                TLToolExecutor.ToolTask badNameTask = new TLToolExecutor.ToolTask(
                        tc.getId(), null, SKILL_EXECUTE, new LinkedHashMap<>());
                badNameTask.precomputedOutput = "Error: tool_call 缺少 function.name（LLM 输出畸形），"
                        + "本次未执行。请重新生成合法的工具调用。";
                badNameTask.functionName = "invalid_tool_call";
                tasks.add(badNameTask);
                continue;
            }

            // 参数在 LLM 输出时被截断（arguments 非空但 JSON 不完整）：不执行。
            // 把明确原因作为该 tool_call 的结果回喂给模型，让它重新生成合法参数（过长则分批）后重试；
            // 若照旧执行，agent 工具会报 missing userMessage、code_execution 可能只跑半个脚本。
            if (tc.isArgumentsInvalid()) {
                putLog("Tool call arguments invalid (unparseable JSON), skipped: " + functionName, LogLevel.WARN);
                TLToolExecutor.ToolTask badArgsTask = new TLToolExecutor.ToolTask(
                        tc.getId(), null, SKILL_EXECUTE, new LinkedHashMap<>());
                badArgsTask.precomputedOutput = "Error: 工具调用参数 JSON 不完整或非法（可能是输出达到 max_tokens 被截断，"
                        + "或 JSON 格式损坏/重复键），"
                        + "本次未执行 " + (functionName != null ? functionName : "unknown_function")
                        + "。请重新生成完整、合法的参数后重试；输出过长请分批处理（如先把长文本写入文件再执行）。";
                badArgsTask.functionName = functionName != null ? functionName : "invalid_arguments";
                badArgsTask.invalidArgs = true;
                tasks.add(badArgsTask);
                continue;
            }

            // request_clarification 内建工具：预计算输出，ToolExecutor 直接返回。
            // clarify=true：按 clarified 控制态收口（TurnOutcome.Clarified → input-required 信封），
            // 问题交回调用方/用户——required 模式（如 master）不会因"提问后没调 submit_result"被判失败，
            // 调用方（dialogAgent）也不会把问题当普通工具结果继续空转。
            if (AGENT_REQUESTCLARITY.equals(functionName)) {
                String question = "";
                if (tc.getArguments() instanceof Map) {
                    Object q = ((Map<?, ?>) tc.getArguments()).get("question");
                    if (q != null) question = q.toString();
                }
                putLog(">>> [Clarify] Agent 请求确认: " + question, LogLevel.INFO);
                TLToolExecutor.ToolTask clarifyTask = new TLToolExecutor.ToolTask(
                        tc.getId(), null, AGENT_REQUESTCLARITY, new LinkedHashMap<>());
                clarifyTask.precomputedOutput = "⚠️ 需要确认: " + question;
                clarifyTask.clarify = true;
                clarifyTask.clarifyQuestion = question;
                clarifyTask.functionName = AGENT_REQUESTCLARITY;   // 追踪锚点可辨认
                tasks.add(clarifyTask);
                continue;
            }

            FunctionEntry fn = functions.get(functionName);
            if (fn == null) {
                // 本地无同名函数 → 借用公共工具注册中心解析（ToolTask 指向共享实例）
                TLPublicToolRegistry reg = resolvePublicRegistry();
                if (reg != null) {
                    FunctionEntry pub = reg.getFunction(functionName);
                    if (pub != null && !isSelfPublicEntry(pub)) fn = pub;
                }
            }
            if (fn == null || !fn.enabled) {
                putLog("Function not found: " + functionName, LogLevel.WARN);
                TLToolExecutor.ToolTask errTask = new TLToolExecutor.ToolTask(
                        tc.getId(), null, SKILL_EXECUTE, new LinkedHashMap<>());
                errTask.precomputedOutput = "Error: Function not found: " + functionName;
                errTask.functionName = "unknown_function";   // 追踪锚点可辨认
                tasks.add(errTask);
                continue;
            }

            Map<String, Object> toolArgs = tc.getArguments() instanceof Map
                    ? new LinkedHashMap<>((Map<String, Object>) tc.getArguments())
                    : new LinkedHashMap<>();

            // skill 类型：执行前校验参数（module 为空属异常数据，跳过校验让执行器报明确错误）
            if ("skill".equals(fn.type) && fn.module != null) {
                try {
                    TLMsg vResult = putMsg(fn.module, createMsg().setAction(SKILL_VALIDATE)
                            .setParam(AI_P_SKILLINPUT, toolArgs));
                    if (vResult != null && !vResult.parseBoolean(RESULT, false)) {
                        // 带上具体缺哪个参数：否则日志只有 "failed"，排查只能猜（LLM 回喂文案里本来就有）
                        String validationError = vResult.getStringParam("error", "unknown");
                        putLog("Skill validation failed: " + functionName + " - " + validationError, LogLevel.WARN);
                        TLToolExecutor.ToolTask valFailTask = new TLToolExecutor.ToolTask(
                                tc.getId(), null, SKILL_EXECUTE, new LinkedHashMap<>());
                        valFailTask.precomputedOutput = "Validation error: " + validationError;
                        valFailTask.functionName = functionName;   // 追踪锚点可对应到具体工具
                        valFailTask.displayName = displayNameOf(fn.module, functionName);
                        tasks.add(valFailTask);
                        continue;
                    }
                } catch (Exception e) {
                    putLog("Skill validation error: " + functionName + " " + e, LogLevel.WARN);
                }
            }

            // 解析 action：msgTool / MCP / 普通
            String action;
            if (MCP_CALLTOOL.equals(fn.action)) {
                action = MCP_CALLTOOL;
            } else {
                action = fn.action;
            }

            TLToolExecutor.ToolTask task = new TLToolExecutor.ToolTask(
                    tc.getId(), fn.module, action, toolArgs);
            task.timeoutMs = fn.timeoutMs;
            task.type = fn.type;
            task.sessionScope = fn.sessionScope;
            // 审批规则按 LLM 函数名匹配（如 file_operation:delete），模块名是部署实现细节
            task.functionName = functionName;
            task.policy = policyForFunction(fn);
            task.displayName = displayNameOf(fn.module, functionName);
            if (MCP_CALLTOOL.equals(action)) {
                task.nativeName = fn.nativeName;
            }
            // msgTool: 用 fn.name (msgId) 覆写 moduleName，使 doToolExec 的 AI_P_TOOLNAME 传出正确的 msgId
            if ("msgTool".equals(fn.type)) {
                task.moduleName = fn.name;
                task.displayName = fn.name;
            }
            tasks.add(task);
        }
        return tasks;
    }

    /** 工具策略汇总（守卫集中化）：技能类走 TLBaseSkill.getToolPolicy()；agent/mcp 等按类型给默认声明 */
    static ToolPolicySpec policyForFunction(FunctionEntry fn) {
        return fn == null ? ToolPolicySpec.unclassified() : policyForModule(fn.module, fn.type);
    }

    static ToolPolicySpec policyForModule(TLBaseModule module, String type) {
        if (module instanceof TLBaseSkill) {
            return ((TLBaseSkill) module).getToolPolicy();
        }
        if (module instanceof TLPersonalSkillAdapter) {
            return ToolPolicySpec.of(ToolPolicySpec.RISK_EXEC, null, null);
        }
        if (module instanceof TLPersonalMcpAdapter) {
            return ToolPolicySpec.of(ToolPolicySpec.RISK_WRITE, null, null, "mcp", false);
        }
        if ("agent".equals(type)) return ToolPolicySpec.of(ToolPolicySpec.RISK_AGENT, null, null);
        if ("mcp".equals(type)) return ToolPolicySpec.of(ToolPolicySpec.RISK_WRITE, null, null, "mcp", false);
        if ("msgTool".equals(type)) return ToolPolicySpec.of(ToolPolicySpec.RISK_META, null, null);
        return ToolPolicySpec.unclassified();
    }

    /** 工具人读显示名：模块配置 displayName 优先，未配置回落函数名（不展示内部模块名） */
    private static String displayNameOf(TLBaseModule module, String fallback) {
        if (module != null) {
            String dn = module.getDisplayName();
            if (dn != null && !dn.trim().isEmpty() && !dn.trim().equals(module.getName()))
                return dn.trim();
        }
        return fallback;
    }

    /**
     * 函数名 → 人读显示名映射（本工具管理器本地工具 + 公共注册中心工具；未配 displayName 回落函数名）。
     * 供多用户工具管理器的「我的工具」公共工具目录展示（此前目录只带函数名 → 前端显示模块/函数名）。
     */
    protected TLMsg getToolDisplayNames() {
        Map<String, String> names = new LinkedHashMap<>();
        for (FunctionEntry fe : functions.values()) {
            if (fe == null || fe.name == null || fe.name.isEmpty()) continue;
            names.put(fe.name, displayNameOf(fe.module, fe.name));
        }
        TLPublicToolRegistry reg = resolvePublicRegistry();
        if (reg != null) {
            for (FunctionEntry fe : reg.getEntries()) {
                if (fe == null || fe.name == null || fe.name.isEmpty() || !fe.enabled) continue;
                if (isSelfPublicEntry(fe)) continue;
                names.putIfAbsent(fe.name, displayNameOf(fe.module, fe.name));
            }
        }
        return createMsg().setParam(RESULT, true).setParam("displayNames", names);
    }

    // ======================== 定时任务回调转发 ========================

    /**
     * 通用实例投递：按消息 systemArgs 的目标实例引用直接投递（消息原样透传）。
     * 用于工具子模块的外部事件回调——私有子模块按名寻址够不着，实例由发起方自备。
     */
    private TLMsg dispatchToInstance(TLMsg msg) {
        Object target = msg.getSystemParam(AI_P_TARGETINSTANCE, null);
        if (!(target instanceof TLBaseModule))
            return createMsg().setParam(RESULT, false).setParam("error", "missing target instance");
        TLMsg m = createMsg().setAction(msg.getAction());
        m.addArgs(msg.getArgs());
        m.addSystemArgs(msg.getSystemArgs());
        m.removeSystemParam(AI_P_TARGETINSTANCE);   // 防止再转投
        return putMsg((TLBaseModule) target, m);
    }

    // ======================== 内部配置解析类 ========================

    /**
     * 解析 AI Agent 自定义 XML 配置段：providers, skills, memoryStores, agents, msgTools。
     * 与 TLAiAgent.myConfig 同款（owner 的配置文件即本模块的配置文件）；本模块只用
     * skills/agents/msgTools 三段。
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
                putLog("TLToolManager config parse error: " + t.toString(), LogLevel.WARN);
            }
        }
    }
}
