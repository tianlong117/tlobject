package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.*;

import cn.tianlong.tlobject.aiagent.mcp.TLMcpAgent;
import cn.tianlong.tlobject.aiagent.mcp.TLMcpRegistry;
import cn.tianlong.tlobject.aiagent.mcp.TLMcpRegistryEntry;
import cn.tianlong.tlobject.aiagent.mcp.TLMcpRuntime;
import cn.tianlong.tlobject.aiagent.workflow.TLAgentWorkflow;
import cn.tianlong.tlobject.aiagent.workflow.TLWorkflowRunSupport;

/**
 * AI Agent 公共服务模块——各种 UI（控制台、WebUI 等）与 Agent 框架之间的中介层。
 *
 * 职责：
 *   1. 提供结构化的 Agent 操作 API（chat、chatStream、install、uninstall 等）
 *   2. 封装与 TLAiAgent、Registry、ApprovalModule、EvalsModule 等模块的消息交互
 *   3. 统一返回格式：{@code {success: boolean, message: String, [error]: String, [data]: Object}}
 *
 * UI 层只需构造结构化消息发给本模块，无需了解底层消息协议细节。
 *
 * 配置参数 (XML params):
 *   agentModule — 默认目标 Agent 家族名，默认 "aiagent"
 *   taskAgent   — 定时/后台任务技能（schedule_task）所属 Agent 家族名，空=沿用 agentModule
 *                 （对话 Agent 架构下配 aiagent_master；后台任务 parentSessionId 用 biz:&lt;人类会话&gt;）
 *
 * @author tianlong
 * @date 2026/7/31
 */
public class TLAgentService extends TLBaseModule implements TLAiAgentParamString {

    private String agentModule = "aiagent";
    /**
     * 公共工具目录查询目标 Agent（配置参数 publicToolCatalogAgent；空=沿用目标 Agent）。
     * 对话 Agent(dialogAgent) 用通用 toolManager 不实现 AGENT_GETPUBLICTOOLCATALOG，
     * 需指向使用 userToolManager 的业务总控（如 aiagent_master）。
     */
    private String publicToolCatalogAgent = "";
    /**
     * 定时/后台任务技能（schedule_task）所属 Agent 家族名（配置参数 taskAgent；空=沿用 agentModule）。
     * 对话 Agent 架构下 agentModule=dialogAgent（人类入口，不含 schedule_task 技能），
     * 该技能由业务总控 aiagent_master 持有（ownerAgent=aiagent_master），/tasks 与 webui 后台执行须路由到它。
     */
    private String taskAgent = "";

    /** 审批模块名：默认 "approvalGate"，可由 params.approvalModule 覆盖 */
    private String approvalModule = "approvalGate";

    /** 会话管理模块名，默认 "sessionManager" */
    private String sessionManagerName = "sessionManager";

    /** 用户个性化工具服务模块名（默认 userToolService；不存在时个人接口返回未启用） */
    private String userToolServiceName = "userToolService";

    /** 用户模块名（可选，管理员判定用：isAdmin 动作；未配置时带身份的管理员动作一律拒绝 fail-closed） */
    private String userModuleName = "";

    /** MCP 市场注册表 */
    private final TLMcpRegistry mcpRegistry = new TLMcpRegistry(this);

    /** 所有可用 action 及其描述，供 UI 做帮助/补全 */
    private static final LinkedHashMap<String, String> ACTION_REGISTRY = new LinkedHashMap<>();
    static {
        ACTION_REGISTRY.put("chat", "发送消息，获取AI回复（阻塞式）");
        ACTION_REGISTRY.put("chatStream", "流式对话，chunk 实时推送");
        ACTION_REGISTRY.put("stopChat", "中断当前对话");
        ACTION_REGISTRY.put("steerChat", "轮内插话（当前轮运行中补充/修改指令，安全点生效）");
        ACTION_REGISTRY.put("install", "安装 Skill/Agent/BaseSkill");
        ACTION_REGISTRY.put("uninstall", "卸载 Skill/Agent/BaseSkill");
        ACTION_REGISTRY.put("reload", "重载 Skill/Agent/BaseSkill");
        ACTION_REGISTRY.put("reloadModuleConfig", "重载模块配置（如 outputValidator，不重启）");
        ACTION_REGISTRY.put("reloadableModules", "列出可重载配置的模块及实时可用状态");
        ACTION_REGISTRY.put("audit", "查看控制中心控制操作审计（/audit [条数]）");
        ACTION_REGISTRY.put("agents", "列出已注册 Agent");
        ACTION_REGISTRY.put("skills", "列出已注册 Skill");
        ACTION_REGISTRY.put("sessions", "列出所有历史会话");
        ACTION_REGISTRY.put("continue", "继续历史会话");
        ACTION_REGISTRY.put("resume", "恢复断点会话");
        ACTION_REGISTRY.put("clear", "清除会话上下文");
        ACTION_REGISTRY.put("session", "切换当前会话ID");
        ACTION_REGISTRY.put("deleteSession", "删除会话（记录 + 上下文，不可恢复）");
        ACTION_REGISTRY.put("renameSession", "会话改名（sessionId + 新标题）");
        ACTION_REGISTRY.put("approve", "审批操作（批准/拒绝）");
        ACTION_REGISTRY.put("permissions", "审批授权管理（list|-a|revoke|grant|clear）");
        ACTION_REGISTRY.put("auto", "自动运行开关（on|off，本会话工具免审批）");
        ACTION_REGISTRY.put("abandonApproval", "放弃待批操作（撤销审批 + 丢弃断点）");
        ACTION_REGISTRY.put("discardCheckpoint", "丢弃意外中断断点（保留会话历史）");
        ACTION_REGISTRY.put("eval", "Agent评测");
        ACTION_REGISTRY.put("test", "运行单元测试 (list|<用例名>，空参数=全部)");
        ACTION_REGISTRY.put("getTokenUsage", "查询 Token 用量");
        ACTION_REGISTRY.put("getTurnMetrics", "查询 Agent 轮次指标（成功率/平均轮次/超限率/超时率等）");
        ACTION_REGISTRY.put("getCacheStats", "查询 Prompt 缓存统计");
        ACTION_REGISTRY.put("checkProvider", "检查 LLM Provider 可用性");
        ACTION_REGISTRY.put("toolparam", "查看注册表内 Agent/Skill/Group 参数（/toolparam <家族名>）");
        ACTION_REGISTRY.put("config", "查看模块配置文件（需控制中心 viewableModules 白名单）");
        ACTION_REGISTRY.put("params", "查看模块运行参数（受同一白名单限制）");
        ACTION_REGISTRY.put("listCommands", "列出所有可用命令");
        ACTION_REGISTRY.put("mcpSearch", "搜索 MCP 服务器市场");
        ACTION_REGISTRY.put("mcpInstall", "从市场安装 MCP 服务器");
        ACTION_REGISTRY.put("mcpList", "列出已安装的 MCP Agent");
        ACTION_REGISTRY.put("mcpRemove", "卸载 MCP Agent");
        ACTION_REGISTRY.put("mcpInfo", "查看 MCP 包的详细信息");
        ACTION_REGISTRY.put("tasks", "定时任务管理（list|get|stop|resume|delete <task_id>）");
        ACTION_REGISTRY.put("workflow", "工作流断点管理（list [模块] [status]|resume <threadId> [模块]|trace <threadId> [模块] [full]|abort <threadId> [模块]|fork <threadId> [seq] [模块]）");
        ACTION_REGISTRY.put("trace", "查看当前会话最新一轮的环节记录（全链追踪）");
        // 注册表键即补全列表里的命令形态——带空格小写，与 /help 一致（dispatch 仍用 traceLlm/traceReplay 字面量）
        ACTION_REGISTRY.put("trace llm", "查看最新一轮完整 LLM 链路（messages → LLM 响应 → 最终输出）");
        ACTION_REGISTRY.put("trace replay", "从最新一轮第 N 个环节断点重放（/trace replay <N>，结果为新的一轮）");
        ACTION_REGISTRY.put("stats", "Token 统计：当前会话 + 进程合计 + DB 历史合计");
        // 注册表键即补全列表里的命令形态——带空格，与 /help 一致（dispatch 仍用 statsAll/statsAgent 字面量）
        ACTION_REGISTRY.put("stats all", "列出内存中所有会话的 Token 明细");
        ACTION_REGISTRY.put("stats agent", "当前会话最后一轮各 Agent 的 token 用量");
    }

    public TLAgentService() { super(); }
    public TLAgentService(String name) { super(name); }
    public TLAgentService(String name, TLObjectFactory modulefactory) { super(name, modulefactory); }

    @Override
    protected TLBaseModule init() { return this; }

    /** 工厂 commonParams 中的控制中心名；未配置为 null（启动时解析一次） */
    private String controlCenterName;

    /** manual /wf resume|approve 正在执行的目标会话 → 并发命令计数（2026-12-30；2026-12-31 审计 M5：
     *  改用引用计数——旧实现 Set，同会话并发两个 /wf 命令时先结束的 finally remove 会把另一个的守卫一起摘掉）。 */
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>
            workflowCommandSessions = new java.util.concurrent.ConcurrentHashMap<>();

    /** 删会话与 /wf resume|approve 守卫登记的互斥锁 + 正在删除中的会话（关闭 检查→删除 TOCTOU） */
    private final Object sessionGuardLock = new Object();
    private final java.util.Set<String> deletingSessions = new java.util.HashSet<>();

    @Override
    protected void setModuleParams() {
        super.setModuleParams();
        if (params != null) {
            controlCenterName = getParamNonEmpty(CONTROLCENTER_NAME);
            agentModule = getParamNonEmpty("agentModule", agentModule);
            publicToolCatalogAgent = getParamNonEmpty("publicToolCatalogAgent", publicToolCatalogAgent);
            taskAgent = getParamNonEmpty("taskAgent", taskAgent);
            sessionManagerName = getParamNonEmpty("sessionManager", sessionManagerName);
            approvalModule = getParamNonEmpty("approvalModule", approvalModule);
            userToolServiceName = getParamNonEmpty("userToolService", userToolServiceName);
            userModuleName = getParamNonEmpty("userModule", userModuleName);
        }
    }

    /** 获取会话管理模块名 */
    private String targetSessionManager(TLMsg msg) {
        return msg.getStringParam("sessionManager", sessionManagerName);
    }

    /**
     * UI 侧转发：模块名可能来自配置/消息（拼写错误、未安装、启动顺序不对），
     * 缺模块时不应走框架默认的 shutdown(-1) 把整个应用关掉。
     */
    private TLMsg putSafe(String moduleName, TLMsg msg) {
        return putMsg(moduleName, msg.setSystemParam(IGNOREMODULEISNULL, true));
    }

    /**
     * 可选模块转发（2026-12-31 审计1231-4 SV1）：模块未注册时不触发框架默认 shutdown(-1)
     * （evals / agentTestModule 等并非每个应用都配）；未注册返回 null（调用方按"未注册/无响应"处理）。
     */
    private TLMsg putOptional(String moduleName, TLMsg msg) {
        if (moduleName == null || moduleName.isEmpty()) return null;
        TLMsg r = putSafe(moduleName, msg);
        if (r != null && r.containsParam(IGNOREMODULEISNULL)
                && !r.parseBoolean(IGNOREMODULEISNULL, true)) return null;   // 缺失标记消息
        return r;
    }

    /** 审批模块转发：模块名可配（默认 approvalGate），同样不做"缺模块即退出" */
    private TLMsg putToApproval(TLMsg msg) {
        return putSafe(approvalModule, msg);
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        switch (msg.getAction()) {
            // ── Chat ──
            case "chat":            return doChat(fromWho, msg);
            case "chatStream":      return doChatStream(fromWho, msg);
            case "stopChat":        return doStopChat(fromWho, msg);
            case "steerChat":       return doSteerChat(fromWho, msg);

            // ── 安装/卸载/重载 ──
            case "install":         return doInstall(fromWho, msg);
            case "uninstall":       return doUninstall(fromWho, msg);
            case "reload":          return doReload(fromWho, msg);
            case "reloadModuleConfig":
                return doReloadConfig(fromWho, msg);
            case "reloadableModules":
                return doReloadableModules(fromWho, msg);
            case "audit":           return doAudit(msg);

            // ── 查询 ──
            case "agents":          return doListAgents(fromWho, msg);
            case "skills":          return doListSkills(fromWho, msg);
            case "sessions":        return doListSessions(fromWho, msg);
            case "listCommands":    return doListCommands(fromWho, msg);

            // ── 会话管理 ──
            case "continue":        return doContinueSession(fromWho, msg);
            case "sessionOwner":    return doSessionOwner(msg);
            case "resume":          return doResume(fromWho, msg);
            case "clear":           return doClearContext(fromWho, msg);
            case "session":         return doSwitchSession(fromWho, msg);
            case "deleteSession":   return doDeleteSession(fromWho, msg);
            case "renameSession":   return doRenameSession(fromWho, msg);
            case "pinSession":      return doPinSession(fromWho, msg);

            // ── 审批 ──
            case "approve":         return doApprove(fromWho, msg);
            case "abandonApproval": return doAbandonApproval(fromWho, msg);
            case "discardCheckpoint": return doDiscardCheckpoint(fromWho, msg);
            case "permissions":     return doPermissions(fromWho, msg);
            case "auto":            return doAuto(fromWho, msg);

            // ── 评测 ──
            case "eval":            return doEval(fromWho, msg);

            // ── 单元测试 ──
            case "test":            return doTest(fromWho, msg);

            // ── 定时任务管理 ──
            case "tasks":           return doTasks(fromWho, msg);
            // ── 工作流断点管理（/wf） ──
            case "workflow":        return doWorkflowCommand(msg);
            case "createBackgroundTask": return doCreateBackgroundTask(fromWho, msg);   // webui"后台执行"开关

            // ── 全链追踪 ──
            case "trace":           return doTrace(fromWho, msg);
            case "traceLlm":        return doTraceLlm(fromWho, msg);
            case "traceReplay":     return doTraceReplay(fromWho, msg);
            case "stats":           return doStats(fromWho, msg);
            case "statsAll":        return doStatsAll(fromWho, msg);
            case "statsAgent":      return doStatsAgent(fromWho, msg);

            // ── 状态查询 ──
            case "getTokenUsage":   return doGetTokenUsage(fromWho, msg);
            case "sessionRuntime":  return doSessionRuntime(fromWho, msg);
            case "getTurnMetrics":  return doGetTurnMetrics(fromWho, msg);
            case "getCacheStats":   return doGetCacheStats(fromWho, msg);
            case "checkProvider":   return doCheckProvider(fromWho, msg);

            // ── MCP 市场 ──
            case "mcpSearch":       return doMcpSearch(fromWho, msg);
            case "mcpInstall":      return doMcpInstall(fromWho, msg);
            case "mcpList":         return doMcpList(fromWho, msg);
            case "mcpRemove":       return doMcpRemove(fromWho, msg);
            case "mcpInfo":         return doMcpInfo(fromWho, msg);

            // ── 运行时参数 ──
            case "setParam":        return doSetParam(fromWho, msg);
            case "param":           return doParam(fromWho, msg);
            case "configView":      return doView(msg, true);
            case "paramsView":      return doView(msg, false);

            // ── 用户个性化工具集 ──
            case "personalizationPolicy":    return doPersonalPolicy();
            case "personalizationSetEnabled": return doPersonalSetEnabled(msg);
            case "personalTools":            return doPersonalTools(msg);
            case "personalToolSaveAgent":    return doPersonalSaveAgent(msg);
            case "personalToolSaveMcp":      return doPersonalSaveMcp(msg);
            case "personalToolUploadSkill":  return doPersonalSkill(msg, false);
            case "personalToolImportSkill":  return doPersonalSkill(msg, true);
            case "personalToolDelete":       return doPersonalForward(msg, "deleteAsset", "已删除");
            case "personalToolToggle":       return doPersonalForward(msg, "setPublicToolEnabled", "已保存");
            case "personalToolReview":       return doPersonalReview(msg);

            default: return null;
        }
    }

    // ======================== 工具方法 ========================

    /** 成功返回 */
    private TLMsg ok(String message) {
        return createMsg().setParam("success", true).setParam("message", message);
    }
    /** 成功返回 + 数据 */
    private TLMsg ok(String message, Object data) {
        return createMsg().setParam("success", true).setParam("message", message).setParam("data", data);
    }
    /** 失败返回 */
    private TLMsg fail(String error) {
        return createMsg().setParam("success", false).setParam("error", error);
    }

    /** 失败也带数据：用例挂了的时候，报告正文恰恰是最该看的东西 */
    private TLMsg fail(String error, Map<String, Object> data) {
        TLMsg msg = fail(error);
        if (data != null && !data.isEmpty()) msg.setParam("data", data);
        return msg;
    }

    /**
     * 报告相关字段。评测层与测试层的返回字段名一致（见 TLEvalReportMsg），
     * 所以前端不必区分报告是评测跑的还是测试跑的。
     */
    private Map<String, Object> reportData(TLMsg result) {
        Map<String, Object> d = new HashMap<>();
        d.put("reportPath", result.getStringParam("reportPath", ""));
        d.put("reportMarkdown", result.getStringParam("reportMarkdown", ""));
        d.put("baselineFound", result.parseBoolean("baselineFound", false));
        d.put("baselineFile", result.getStringParam("baselineFile", ""));
        d.put("baselineCompared", result.getIntParam("baselineCompared", 0));
        d.put("regressionCount", result.getIntParam("regressionCount", 0));
        d.put("improvementCount", result.getIntParam("improvementCount", 0));
        d.put("regressions", result.getParam("regressions"));
        // 门禁结果（只有套件级动作会有；单用例动作缺省 gateEnabled=false，下游据此判断"没配门禁"）
        d.put("gatePassed", result.parseBoolean("gatePassed", true));
        d.put("gateEnabled", result.parseBoolean("gateEnabled", false));
        d.put("gateFailures", result.getParam("gateFailures"));
        return d;
    }

    /** 获取目标 agent 模块名（优先用消息参数 targetAgent，否则用配置的默认值） */
    private String targetAgent(TLMsg msg) {
        return msg.getStringParam("targetAgent", agentModule);
    }

    /**
     * 工具/技能归属 Agent 默认目标（安装/卸载/MCP/设参等"业务工具面"动作）：
     * 消息参数 targetAgent 显式指定优先；否则 publicToolCatalogAgent（业务总控，如 aiagent_master）；
     * 再回落 agentModule。对话 Agent 架构下 dialogAgent 只是人类入口（borrowPublicTools=false，
     * 只调业务总控），技能/MCP 默认应装到业务总控才可用（与 UI 占位提示"默认 aiagent_master"一致）。
     */
    private String defaultToolOwnerAgent(TLMsg msg) {
        String explicit = msg == null ? null : msg.getStringParam("targetAgent", null);
        if (explicit != null && !explicit.trim().isEmpty()) return explicit.trim();
        if (publicToolCatalogAgent != null && !publicToolCatalogAgent.trim().isEmpty())
            return publicToolCatalogAgent.trim();
        return agentModule;
    }

    /**
     * 公共工具目录查询目标：消息参数 catalogAgent > 配置 publicToolCatalogAgent > 默认目标 Agent。
     * 与聊天目标解耦：dialogAgent 通用工具管理器不实现公共目录查询时仍能读公共工具目录。
     */
    private String publicCatalogAgent(TLMsg msg) {
        String a = msg == null ? null : msg.getStringParam("catalogAgent", null);
        if (a != null && !a.trim().isEmpty()) return a.trim();
        if (publicToolCatalogAgent != null && !publicToolCatalogAgent.trim().isEmpty())
            return publicToolCatalogAgent.trim();
        return targetAgent(msg);
    }

    /** 从注册表（控制中心/旧 moduleRegistry）按家族名查找模块实例 */
    private TLBaseModule findAgentInstance(String familyName) {
        TLBaseModule exact = lookupExactModule(familyName);
        if (exact != null) return exact;
        // 短名回退：完整家族名未命中时，按 <任意前缀>:<短名> 唯一匹配 IAgentCapable。
        // 目的：/install -s mermaid-flowchart fileAgent 这类简写也能用；多个同名 → 拒绝，不猜。
        if (familyName == null || familyName.isEmpty() || familyName.indexOf(':') >= 0) return null;
        TLMsg list = putMsgToRegistry(createMsg().setAction(REGISTRY_LIST));
        if (list == null) return null;
        Object raw = list.getParam(RESULT);
        if (!(raw instanceof List)) return null;
        List<String> candidates = matchAgentFamilyNames(familyName, (List<?>) raw);
        if (candidates.size() == 1) return lookupExactModule(candidates.get(0));
        if (candidates.size() > 1) {
            putLog("targetAgent 短名有歧义: " + familyName + "，候选: " + candidates
                    + "（请填完整家族名）", LogLevel.WARN);
        }
        return null;
    }

    /** 精确按家族名取注册表实例 */
    private TLBaseModule lookupExactModule(String familyName) {
        if (familyName == null || familyName.isEmpty()) return null;
        TLMsg result = putMsgToRegistry(createMsg().setAction(REGISTRY_GET)
                .setParam(REGISTRY_P_KEY, familyName));
        if (result != null) {
            Object inst = result.getParam(INSTANCE);
            if (inst instanceof TLBaseModule) return (TLBaseModule) inst;
        }
        return null;
    }

    /**
     * 短名 → 完整家族名候选（仅 IAgentCapable，排除 skill/tool）。
     * 精确同名候选排最前；调用方只在唯一候选时使用，多个 = 歧义拒绝。
     * 包可见静态方法便于自测。
     */
    @SuppressWarnings("unchecked")
    static List<String> matchAgentFamilyNames(String requested, List<?> registryItems) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (requested == null || requested.isEmpty() || registryItems == null) return new ArrayList<>();
        String suffix = ":" + requested;
        for (Object obj : registryItems) {
            if (!(obj instanceof Map)) continue;
            Map<String, Object> item = (Map<String, Object>) obj;
            if (!(item.get(INSTANCE) instanceof IAgentCapable)) continue;   // 只匹配 Agent/Group/Workflow
            Object keyObj = item.get(REGISTRY_P_KEY);
            if (keyObj == null) continue;
            String key = String.valueOf(keyObj);
            if (key.equals(requested) || key.endsWith(suffix)) out.add(key);
        }
        List<String> list = new ArrayList<>(out);
        if (list.remove(requested)) list.add(0, requested);   // 同名精确优先
        return list;
    }

    /** 向控制中心注册表发消息；未配置 controlCenterName 时跳过。 */
    private TLMsg putMsgToRegistry(TLMsg msg) {
        if (controlCenterName == null) return null;
        return putMsg(controlCenterName, msg);
    }

    /** 配置的定时/后台任务技能所属 Agent（taskAgent 为空则沿用 agentModule——旧部署兼容）。 */
    private String configuredTaskAgent() {
        return (taskAgent == null || taskAgent.isEmpty()) ? agentModule : taskAgent;
    }

    /**
     * 查找 schedule_task 技能实例：优先 configuredTaskAgent()，未命中且与 agentModule 不同时
     * 回退 agentModule。返回 {agentName, skillInstance}；未找到返回 null。
     */
    private Object[] findTaskSkill() {
        String primary = configuredTaskAgent();
        Object[] hit = lookupTaskSkill(primary);
        if (hit != null) return hit;
        if (primary != null && !primary.equals(agentModule)) {
            Object[] alt = lookupTaskSkill(agentModule);
            if (alt != null) return alt;
        }
        return null;
    }

    private Object[] lookupTaskSkill(String agent) {
        if (agent == null || agent.isEmpty()) return null;
        try {
            TLMsg getMsg = createMsg().setAction(REGISTRY_GET)
                    .setParam(REGISTRY_P_KEY, agent + ":schedule_task");
            getMsg.setSystemParam(IGNOREMODULEISNULL, true);
            TLMsg got = putMsgToRegistry(getMsg);
            Object skill = got == null ? null : got.getParam(INSTANCE);
            if (skill instanceof IObject) return new Object[]{agent, skill};
        } catch (Throwable ignored) { }
        return null;
    }

    /** 按家族名从 registry 查找模块 */
    private TLBaseModule lookupByFamilyName(String familyName) {
        return findAgentInstance(familyName);
    }

    /** 家族名 "moduleFactory:aiagent:myAgent" → [直接父实例, 目标短名] */
    private Object[] resolveByPath(String path) {
        if (path == null || path.isEmpty()) return null;
        int lastColon = path.lastIndexOf(':');
        if (lastColon < 0) {
            TLBaseModule parent = findAgentInstance(agentModule);
            if (parent == null) return null;
            return new Object[]{parent, path};
        }
        String targetName = path.substring(lastColon + 1);
        String parentPath = path.substring(0, lastColon);
        TLBaseModule parent = lookupByFamilyName(parentPath);
        if (parent == null) return null;
        return new Object[]{parent, targetName};
    }

    /** 解析 type 参数：skill / agent / baseSkill(或bs) */
    private String resolveType(String raw) {
        if (raw == null) return null;
        switch (raw.toLowerCase()) {
            case "s":
            case "skill":
            case "scripts":
            case "script":   return "skill";
            case "a":
            case "agent":    return "agent";
            case "bs":
            case "baseskill":return "baseSkill";
            default:         return raw.toLowerCase();
        }
    }

    // ======================== Chat ========================

    /** 阻塞式对话 */
    @SuppressWarnings("unchecked")
    private TLMsg doChat(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        String userMessage = msg.getStringParam(AI_P_USERMESSAGE, "");
        String userId = resolveUid(msg);
        if (userId.isEmpty()) userId = "console_user";
        boolean resume = msg.parseBoolean("resume", false);

        // 会话属主校验：自定义 sessionId 可能指向他人已存在的会话（写路径同按属主守卫）。
        TLMsg denyOwner = denyForeignSession(msg, sessionId, userId);
        if (denyOwner != null) return denyOwner;

        TLMsg chatMsg = createMsg()
                .setAction(AGENT_CHAT)
                .setSystemParam(AI_P_SESSIONID, sessionId)
                .setSystemParam("userId", userId)
                .setParam(AI_P_USERMESSAGE, userMessage);
        if (resume) chatMsg.setParam("resume", true);

        // resume=true: 从 SessionManager 预加载历史数据，注入到 Agent 消息中
        if (resume) {
            TLMsg loaded = putSafe(targetSessionManager(msg), createMsg()
                    .setAction("loadSession")
                    .setParam("sessionId", sessionId)
                    .setParam("userId", userId));
            if (loaded != null && loaded.parseBoolean(RESULT, false)) {
                chatMsg.setParam("history", loaded.getParam("history"));
                chatMsg.setParam("resumeModel", loaded.getStringParam("model", ""));
                chatMsg.setParam("resumeRoundId", loaded.getStringParam("roundId", ""));
                chatMsg.setParam("resumeTemperature", loaded.getDoubleParam("temperature", 0.7));
                chatMsg.setParam("resumeMaxTokens", loaded.getIntParam("maxTokens", 4096));
                chatMsg.setParam("resumeState", loaded.getStringParam("state", SESSION_STATE_CHECKPOINT));
                // 原轮已有消息：resume 落盘按同 roundId last-wins 重写，只带新增量会把原轮覆盖丢历史
                if (loaded.containsParam("stateRoundMessages"))
                    chatMsg.setParam("resumeRoundMessages", loaded.getParam("stateRoundMessages"));
                // resume 调用方没带用户消息（如批准触发的自动续跑）→ 用断点轮里的原话兜底，
                // 否则断点轮 userMessage 被写空：重登视图丢问题、记忆条目退化
                if (chatMsg.getStringParam(AI_P_USERMESSAGE, "").isEmpty()) {
                    String loadedUm = loaded.getStringParam("userMessage", "");
                    if (!loadedUm.isEmpty()) chatMsg.setParam(AI_P_USERMESSAGE, loadedUm);
                }
                // 透传审批信息（若存在）
                if (loaded.containsParam("pendingToolCall")) {
                    chatMsg.setParam("pendingToolCall", loaded.getParam("pendingToolCall"));
                }
                if (loaded.containsParam(AI_P_APPROVAL_ID)) {
                    chatMsg.setParam(AI_P_APPROVAL_ID, loaded.getStringParam(AI_P_APPROVAL_ID, ""));
                }
            } else if (!isNoCheckpointFound(loaded)) {
                // 2026-12-31 审计1231-4 SV2：只有明确的"无断点"才降级普通 chat；属主拒绝/会话管理器
                // 缺失/存储故障一律 fail-closed 透出错误（旧实现靠错误文案匹配 isOwnershipDenied，
                // 非属主类失败被静默降级、丢断点上下文，文案一改守卫即失效）
                return fail(loaded != null
                        ? (isMissingModuleMarker(loaded) ? "sessionManager 未注册"
                            : loaded.getStringParam("error", "加载会话失败"))
                        : "sessionManager 未注册");
            }
        }

        // 透传可选参数
        if (msg.containsParam(AI_P_MODEL)) chatMsg.setParam(AI_P_MODEL, msg.getStringParam(AI_P_MODEL, null));
        if (msg.containsParam(AI_P_TEMPERATURE)) chatMsg.setParam(AI_P_TEMPERATURE, msg.getDoubleParam(AI_P_TEMPERATURE, 0.0));
        if (msg.containsParam(AI_P_REASONING_MODE)) chatMsg.setParam(AI_P_REASONING_MODE, msg.getStringParam(AI_P_REASONING_MODE, null));
        if (msg.containsParam(AI_P_ATTACHMENTS)) chatMsg.setParam(AI_P_ATTACHMENTS, msg.getParam(AI_P_ATTACHMENTS));

        TLMsg result = putSafe(targetAgent(msg), chatMsg);
        if (result == null) return fail("Agent 无响应");

        boolean success = result.parseBoolean(RESULT, false);
        String aiResponse = result.getStringParam(AI_P_RESPONSE, "");
        boolean cancelled = result.parseBoolean(AI_P_CANCELLED, false);

        TLMsg response = createMsg()
                .setParam("success", success || cancelled)
                .setParam("message", success ? "ok" : (cancelled ? "已中断" : "空响应"))
                .setParam(AI_P_RESPONSE, aiResponse)
                .setParam(AI_P_SESSIONID, result.getStringParam(AI_P_SESSIONID, sessionId))
                .setParam(AI_P_CANCELLED, cancelled);

        // Token 统计
        if (result.containsParam(AI_P_PROMPTTOKENS)) response.setParam(AI_P_PROMPTTOKENS, result.getIntParam(AI_P_PROMPTTOKENS, 0));
        if (result.containsParam(AI_P_COMPLETIONTOKENS)) response.setParam(AI_P_COMPLETIONTOKENS, result.getIntParam(AI_P_COMPLETIONTOKENS, 0));
        if (result.containsParam(AI_P_TOTALTOKENS)) response.setParam(AI_P_TOTALTOKENS, result.getIntParam(AI_P_TOTALTOKENS, 0));
        if (result.containsParam(AI_P_TOTALTOKENS_TOTAL)) response.setParam(AI_P_TOTALTOKENS_TOTAL, result.getIntParam(AI_P_TOTALTOKENS_TOTAL, 0));
        // 缓存统计
        if (result.containsParam(AI_P_CACHEHITTOKENS)) response.setParam(AI_P_CACHEHITTOKENS, result.getIntParam(AI_P_CACHEHITTOKENS, 0));
        if (result.containsParam(AI_P_CACHEMISSTOKENS)) response.setParam(AI_P_CACHEMISSTOKENS, result.getIntParam(AI_P_CACHEMISSTOKENS, 0));
        if (result.containsParam(AI_P_CACHECREATIONTOKENS)) response.setParam(AI_P_CACHECREATIONTOKENS, result.getIntParam(AI_P_CACHECREATIONTOKENS, 0));
        // 推理
        if (result.containsParam(AI_P_REASONING)) response.setParam(AI_P_REASONING, result.getStringParam(AI_P_REASONING, ""));
        // 结构化文件报告（生成文件下载列表 + 已删除文件）
        if (result.containsParam(AI_P_TURN_FILES)) response.setParam(AI_P_TURN_FILES, result.getParam(AI_P_TURN_FILES));
        if (result.containsParam(AI_P_TURN_DELETED_FILES)) response.setParam(AI_P_TURN_DELETED_FILES, result.getParam(AI_P_TURN_DELETED_FILES));
        // 标准结果信封（agentResult）：透传给 API/WebUI 调用方（AI 结果结构化契约）
        if (result.containsParam(AI_P_AGENTRESULT))
            response.setParam(AI_P_AGENTRESULT, result.getParam(AI_P_AGENTRESULT));

        return response;
    }

    /** 流式对话：请求发给 Agent，chunk 由 Agent 转发到 streamTarget */
    @SuppressWarnings("unchecked")
    private TLMsg doChatStream(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        String userMessage = msg.getStringParam(AI_P_USERMESSAGE, "");
        String userId = resolveUid(msg);
        if (userId.isEmpty()) userId = "console_user";
        String streamTarget = msg.getStringParam("streamTarget", null);
        String streamAction = msg.getStringParam("streamAction", STREAM_ONCHUNK);
        boolean resume = msg.parseBoolean("resume", false);

        if (streamTarget == null) return fail("streamTarget 参数必填");
        TLMsg denyOwner = denyForeignSession(msg, sessionId, userId);
        if (denyOwner != null) return denyOwner;

        String agent = targetAgent(msg);
        TLMsg streamMsg = createMsg()
                .setAction(AGENT_CHATSTREAM)
                .setSystemParam(AI_P_SESSIONID, sessionId)
                .setSystemParam("userId", userId)
                .setParam(AI_P_USERMESSAGE, userMessage)
                .setParam(RESULTFOR, agent)
                .setParam(RESULTACTION, "onStreamResult")
                .setParam("_streamResultFor", streamTarget)
                .setParam("_streamResultAction", streamAction);
        if (resume) {
            streamMsg.setParam("resume", true);
            // 从 SessionManager 预加载历史数据
            TLMsg loaded = putSafe(targetSessionManager(msg), createMsg()
                    .setAction("loadSession")
                    .setParam("sessionId", sessionId)
                    .setParam("userId", userId));
            if (loaded != null && loaded.parseBoolean(RESULT, false)) {
                streamMsg.setParam("history", loaded.getParam("history"));
                streamMsg.setParam("resumeModel", loaded.getStringParam("model", ""));
                streamMsg.setParam("resumeRoundId", loaded.getStringParam("roundId", ""));
                streamMsg.setParam("resumeTemperature", loaded.getDoubleParam("temperature", 0.7));
                streamMsg.setParam("resumeMaxTokens", loaded.getIntParam("maxTokens", 4096));
                streamMsg.setParam("resumeState", loaded.getStringParam("state", SESSION_STATE_CHECKPOINT));
                // 原轮已有消息：resume 落盘按同 roundId last-wins 重写，只带新增量会把原轮覆盖丢历史
                if (loaded.containsParam("stateRoundMessages"))
                    streamMsg.setParam("resumeRoundMessages", loaded.getParam("stateRoundMessages"));
                // resume 调用方没带用户消息（如批准触发的自动续跑）→ 用断点轮里的原话兜底（非流式同款）
                if (streamMsg.getStringParam(AI_P_USERMESSAGE, "").isEmpty()) {
                    String loadedUm = loaded.getStringParam("userMessage", "");
                    if (!loadedUm.isEmpty()) streamMsg.setParam(AI_P_USERMESSAGE, loadedUm);
                }
                // 透传审批信息（若存在）——非流式 doChat 同款；此前流式漏了这两行，
                // 断点恢复在流式路径直接落入"仍在等待中"（找不到 pendingToolCall）
                if (loaded.containsParam("pendingToolCall")) {
                    streamMsg.setParam("pendingToolCall", loaded.getParam("pendingToolCall"));
                }
                if (loaded.containsParam(AI_P_APPROVAL_ID)) {
                    streamMsg.setParam(AI_P_APPROVAL_ID, loaded.getStringParam(AI_P_APPROVAL_ID, ""));
                }
            } else if (!isNoCheckpointFound(loaded)) {
                // 2026-12-31 审计1231-4 SV2（流式路径同 doChat）：只有明确的"无断点"才降级普通 chat
                return fail(loaded != null
                        ? (isMissingModuleMarker(loaded) ? "sessionManager 未注册"
                            : loaded.getStringParam("error", "加载会话失败"))
                        : "sessionManager 未注册");
            }
        }
        // 与非流式 doChat 对齐：model/temperature 是请求级参数，流式路径漏传会让
        // /param 或前端覆盖在流式对话下静默失效
        if (msg.containsParam(AI_P_MODEL)) streamMsg.setParam(AI_P_MODEL, msg.getStringParam(AI_P_MODEL, null));
        if (msg.containsParam(AI_P_TEMPERATURE)) streamMsg.setParam(AI_P_TEMPERATURE, msg.getDoubleParam(AI_P_TEMPERATURE, 0.0));
        if (msg.containsParam(AI_P_REASONING_MODE)) streamMsg.setParam(AI_P_REASONING_MODE, msg.getStringParam(AI_P_REASONING_MODE, null));
        if (msg.containsParam(AI_P_ATTACHMENTS)) streamMsg.setParam(AI_P_ATTACHMENTS, msg.getParam(AI_P_ATTACHMENTS));

        putSafe(agent, streamMsg);
        return ok("流式请求已提交");
    }

    /** 停止对话 */
    private TLMsg doStopChat(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        // 身份取可信通道（旧实现默认 null → denyForeignSession 空身份放行，可停任意会话）
        String userId = resolveUid(msg);
        // 属主校验：/api/command 直转 stopChat 不能绕过 webui 层校验去打断他人会话
        TLMsg denyOwner = denyForeignSession(msg, sessionId, userId);
        if (denyOwner != null) return denyOwner;
        // 级联停止
        putSafe(M_AGENTMONITOR, createMsg().setAction("stopByRoot")
                .setParam("rootSessionId", sessionId));
        // 主 agent 停止
        TLMsg stop = createMsg().setAction(AGENT_STOPCHAT)
                .setParam(AI_P_SESSIONID, sessionId);
        if (userId != null && !userId.isEmpty()) stop.setParam("userId", userId);
        putSafe(targetAgent(msg), stop);
        return ok("已发送停止信号");
    }

    /** 轮内插话：转发给目标 Agent 的会话级队列；接受与否由 Agent 判定（空闲返回 not_running）。 */
    private TLMsg doSteerChat(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        String text = msg.getStringParam("steerText", "");
        String userId = resolveUid(msg);
        if (userId.isEmpty()) userId = "console_user";
        String loginId = msg.getStringParam("loginId", "");
        // 属主校验：/api/command 直转 steerChat 不能向他人会话注入插话
        TLMsg denyOwner = denyForeignSession(msg, sessionId, userId);
        if (denyOwner != null) return denyOwner;
        TLMsg steerMsg = createMsg().setAction(AGENT_STEERCHAT)
                .setParam(AI_P_SESSIONID, sessionId)
                .setParam("steerText", text)
                .setParam("userId", userId)
                .setParam("loginId", loginId);
        return putSafe(targetAgent(msg), steerMsg);
    }

    // ======================== 安装/卸载/重载 ========================

    /** 统一安装入口 */
    private TLMsg doInstall(Object fromWho, TLMsg msg) {
        String type = resolveType(msg.getStringParam("type", null));
        String name = msg.getStringParam("name", null);
        String target = defaultToolOwnerAgent(msg);

        if (type == null || name == null) {
            return fail("缺少必要参数: type, name");
        }

        switch (type) {
            case "skill":
                return installScriptSkill(name, target);
            case "agent":
                String classRef = msg.getStringParam("classRef", null);
                if (classRef == null) return fail("安装 Agent 需要 classRef 参数");
                return installAgent(name, classRef, target);
            case "baseSkill":
                String classFile = msg.getStringParam("classFile", msg.getStringParam("classRef", null));
                if (classFile == null) return fail("安装 BaseSkill 需要 classFile 参数");
                return installBaseSkill(name, classFile, target);
            default:
                return fail("未知安装类型: " + type + "，可用: skill, agent, baseSkill");
        }
    }

    private TLMsg installScriptSkill(String skillDir, String targetAgent) {
        TLBaseModule agent = findAgentInstance(targetAgent);
        if (agent == null) return fail("Agent 未找到: " + targetAgent);
        TLMsg m = createMsg().setAction(AGENT_HOTLOADSKILL).setParam("skillDir", skillDir);
        m.setSystemParam(IGNOREMODULEISNULL, true);
        TLMsg result = putMsg(agent, m);
        if (result != null && result.parseBoolean(RESULT, false)) {
            return ok("Skill 已安装: " + skillDir + " → " + targetAgent);
        }
        String err = result != null ? result.getStringParam("error", "未知错误") : "无响应";
        return fail("安装失败: " + err);
    }

    private TLMsg installAgent(String agentName, String classRef, String targetAgent) {
        TLBaseModule parent = findAgentInstance(targetAgent);
        if (parent == null) return fail("Agent 未找到: " + targetAgent);
        if (classRef.equals(agentName)) {
            return fail("classRef 不能与 agentName 相同（self 引用）: " + agentName);
        }
        HashMap<String, String> cfg = new HashMap<>();
        if (classRef.contains(".")) {
            cfg.put("classfile", classRef);
        } else {
            cfg.put("sameClassAs", classRef);
        }
        cfg.put("statup", "true");
        TLMsg m = createMsg().setAction(AGENT_REGISTERAGENT)
                .setParam(AI_P_AGENTNAME, agentName)
                .setParam(AI_P_AGENTCONFIG, cfg)
                .setParam(HOTLOAD_P_PERSIST, "true");
        m.setSystemParam(IGNOREMODULEISNULL, true);
        TLMsg result = putMsg(parent, m);
        if (result != null && result.parseBoolean(RESULT, false)) {
            return ok("Agent 已安装: " + agentName + " (" + classRef + ") → " + targetAgent);
        }
        String err = result != null ? result.getStringParam("error", "未知错误") : "无响应";
        return fail("安装失败: " + err);
    }

    private TLMsg installBaseSkill(String skillName, String classFile, String targetAgent) {
        TLBaseModule agent = findAgentInstance(targetAgent);
        if (agent == null) return fail("Agent 未找到: " + targetAgent);
        TLMsg m = createMsg()
                .setAction(AGENT_REGISTERSKILL)
                .setParam(MODULENAME, skillName)
                .setParam(MODULE_CLASSFILE, classFile)
                .setParam(HOTLOAD_P_PERSIST, "true");
        m.setSystemParam(IGNOREMODULEISNULL, true);
        TLMsg result = putMsg(agent, m);
        if (result != null && result.parseBoolean(RESULT, false)) {
            return ok("JavaSkill 已安装: " + skillName + " (" + classFile + ") → " + targetAgent);
        }
        String err = result != null ? result.getStringParam("error", "未知错误") : "无响应";
        return fail("安装失败: " + err);
    }

    /** 统一卸载入口 */
    private TLMsg doUninstall(Object fromWho, TLMsg msg) {
        String type = resolveType(msg.getStringParam("type", null));
        String name = msg.getStringParam("name", null);
        String target = defaultToolOwnerAgent(msg);

        if (type == null || name == null) {
            return fail("缺少必要参数: type, name");
        }

        switch (type) {
            case "skill":    return uninstallScriptSkill(name, target);
            case "agent":    return uninstallAgent(name, target);
            case "baseSkill":return uninstallBaseSkill(name, target);
            default:         return fail("未知卸载类型: " + type + "，可用: skill, agent, baseSkill");
        }
    }

    private TLMsg uninstallScriptSkill(String skillDir, String targetAgent) {
        TLBaseModule agent;
        String shortName;
        if (skillDir.contains(":")) {
            Object[] resolved = resolveByPath(skillDir);
            if (resolved == null) return fail("路径解析失败: " + skillDir);
            agent = (TLBaseModule) resolved[0];
            shortName = (String) resolved[1];
        } else {
            agent = findAgentInstance(targetAgent);
            shortName = skillDir;
        }
        if (agent == null) return fail("Agent 未找到: " + (skillDir.contains(":") ? skillDir : targetAgent));
        TLMsg m = createMsg().setAction(AGENT_HOTUNLOADSKILL).setParam("skillDir", shortName);
        m.setSystemParam(IGNOREMODULEISNULL, true);
        TLMsg result = putMsg(agent, m);
        if (result != null && result.parseBoolean(RESULT, false)) {
            return ok("Skill 已卸载: " + shortName + " ← " + agent.getFamilyName());
        }
        String err = result != null ? result.getStringParam("error", "未知错误") : "无响应";
        return fail("卸载失败: " + err);
    }

    private TLMsg uninstallAgent(String agentName, String targetAgent) {
        TLBaseModule parent;
        String shortName;
        if (agentName.contains(":")) {
            Object[] resolved = resolveByPath(agentName);
            if (resolved == null) return fail("路径解析失败: " + agentName);
            parent = (TLBaseModule) resolved[0];
            shortName = (String) resolved[1];
        } else {
            parent = findAgentInstance(targetAgent);
            shortName = agentName;
        }
        if (parent == null) return fail("Agent 未找到: " + (agentName.contains(":") ? agentName : targetAgent));
        TLMsg m = createMsg().setAction(AGENT_UNREGISTERAGENT)
                .setParam(AI_P_AGENTNAME, shortName)
                .setParam(HOTLOAD_P_PERSIST, "true");
        m.setSystemParam(IGNOREMODULEISNULL, true);
        TLMsg result = putMsg(parent, m);
        if (result != null && result.parseBoolean(RESULT, false)) {
            return ok("Agent 已卸载: " + shortName + " ← " + parent.getFamilyName());
        }
        String err = result != null ? result.getStringParam("error", "未知错误") : "无响应";
        return fail("卸载失败: " + err);
    }

    private TLMsg uninstallBaseSkill(String skillName, String targetAgent) {
        TLBaseModule agent;
        String shortName;
        if (skillName.contains(":")) {
            Object[] resolved = resolveByPath(skillName);
            if (resolved == null) return fail("路径解析失败: " + skillName);
            agent = (TLBaseModule) resolved[0];
            shortName = (String) resolved[1];
        } else {
            agent = findAgentInstance(targetAgent);
            shortName = skillName;
        }
        if (agent == null) return fail("Agent 未找到: " + (skillName.contains(":") ? skillName : targetAgent));
        TLMsg m = createMsg()
                .setAction(AGENT_UNREGISTERSKILL)
                .setParam(AI_P_SKILLNAME, shortName)
                .setParam(HOTLOAD_P_PERSIST, "true");
        m.setSystemParam(IGNOREMODULEISNULL, true);
        TLMsg result = putMsg(agent, m);
        if (result != null && result.parseBoolean(RESULT, false)) {
            return ok("JavaSkill 已卸载: " + shortName + " ← " + agent.getFamilyName());
        }
        String err = result != null ? result.getStringParam("error", "未知错误") : "无响应";
        return fail("卸载失败: " + err);
    }

    /** 统一重载入口 */
    private TLMsg doReload(Object fromWho, TLMsg msg) {
        String type = resolveType(msg.getStringParam("type", null));
        String familyName = msg.getStringParam("name", msg.getStringParam("familyName", null));

        if (type == null || familyName == null) {
            return fail("缺少必要参数: type, name(familyName)");
        }

        Object[] resolved = resolveByPath(familyName);
        if (resolved == null) return fail("路径解析失败: " + familyName);
        TLBaseModule parent = (TLBaseModule) resolved[0];
        String shortName = (String) resolved[1];

        switch (type) {
            case "skill":    return reloadScriptSkill(parent, shortName, familyName);
            case "agent":    return reloadAgent(parent, shortName, familyName);
            case "baseSkill":return reloadBaseSkill(parent, shortName, familyName);
            default:         return fail("未知重载类型: " + type + "，可用: skill, agent, baseSkill");
        }
    }

    private TLMsg reloadScriptSkill(TLBaseModule parent, String skillDir, String path) {
        TLMsg m = createMsg().setAction(AGENT_RELOADSKILL).setParam("skillDir", skillDir);
        m.setSystemParam(IGNOREMODULEISNULL, true);
        TLMsg result = putMsg(parent, m);
        if (result != null && result.parseBoolean(RESULT, false)) {
            return ok("Skill 已重载: " + path);
        }
        String err = result != null ? result.getStringParam("error", "未知错误") : "无响应";
        return fail("重载失败: " + err);
    }

    private TLMsg reloadAgent(TLBaseModule parent, String agentName, String path) {
        TLMsg m = createMsg().setAction(AGENT_RELOADAGENT).setParam(AI_P_AGENTNAME, agentName);
        m.setSystemParam(IGNOREMODULEISNULL, true);
        TLMsg result = putMsg(parent, m);
        if (result != null && result.parseBoolean(RESULT, false)) {
            return ok("Agent 已重载: " + path);
        }
        String err = result != null ? result.getStringParam("error", "未知错误") : "无响应";
        return fail("重载失败: " + err);
    }

    private TLMsg reloadBaseSkill(TLBaseModule parent, String skillName, String path) {
        TLMsg m = createMsg().setAction(AGENT_RELOADSKILL).setParam(AI_P_SKILLNAME, skillName);
        m.setSystemParam(IGNOREMODULEISNULL, true);
        TLMsg result = putMsg(parent, m);
        if (result != null && result.parseBoolean(RESULT, false)) {
            return ok("BaseSkill 已重载: " + path);
        }
        String err = result != null ? result.getStringParam("error", "未知错误") : "无响应";
        return fail("重载失败: " + err);
    }

    /** 重载指定模块的配置文件（原地 reloadConfig，不重建实例） */
    protected TLMsg doReloadConfig(Object fromWho, TLMsg msg) {
        String name = msg.getStringParam("name", msg.getStringParam("module", ""));
        if (name == null || name.isEmpty()) return fail("缺少参数: name");

        if (controlCenterName != null)
            return delegateReloadConfig(controlCenterName, name, msg);

        TLBaseModule target = resolveReloadTarget(name);
        if (target == null) {
            return fail("模块未运行或不存在: " + name
                    + "（未实例化的模块会在首次创建时读取新配置）");
        }
        if (target.getConfigFile() == null) {
            return fail("模块未加载配置文件: " + name
                    + "（无配置文件可重载；请检查模块声明/配置路径）");
        }
        String userId = msg.getStringParam("userId", "");
        putLog("reloadModuleConfig: user=" + userId + " module=" + name, LogLevel.INFO);
        TLMsg result;
        try {
            result = putMsg(target, createMsg().setAction("reloadConfig"));
        } catch (Throwable t) {
            putLog("reloadModuleConfig: " + name + " 异常: " + t, LogLevel.ERROR);
            return fail("模块配置重载异常: " + t);
        }
        if (result == null) {
            putLog("reloadModuleConfig: " + name + " 未返回结果", LogLevel.WARN);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("module", name);
            return ok("已发送重载请求（模块未返回结果）", data);
        }
        if (!result.containsParam(RESULT)) {
            putLog("reloadModuleConfig: " + name + " 未返回 RESULT，按成功处理", LogLevel.WARN);
        }
        if (!result.parseBoolean(RESULT, true)) {
            Object errObj = result.getParam("error");
            String err = errObj != null ? String.valueOf(errObj) : "未知错误";
            if (err.isEmpty()) err = "未知错误";
            return fail("模块配置重载失败: " + err);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("module", name);
        if (result.containsParam("rules")) data.put("rules", result.getParam("rules"));
        if (result.containsParam("file")) data.put("file", result.getParam("file"));
        String message = "配置已重载: " + name;
        if (result.containsParam("rules")) message += "（rules=" + result.getParam("rules") + "）";
        return ok(message, data);
    }

    /** 委托控制中心执行 reload 治理，结果映射回本服务的 success/message/error/data。 */
    private TLMsg delegateReloadConfig(String controlCenter, String name, TLMsg msg) {
        TLMsg delegated = createMsg()
                .setAction("reloadModuleConfig")
                .setParam("name", name)
                .setParam("userId", msg.getStringParam("userId", ""));
        TLMsg result;
        try {
            result = putToControlCenter(controlCenter, delegated);
        } catch (Throwable t) {
            putLog("reloadModuleConfig(controlCenter): " + name + " 异常: " + t, LogLevel.ERROR);
            return fail("模块配置重载异常: " + t);
        }
        if (result == null)
            return fail("控制中心未返回结果: " + name);
        if (!result.parseBoolean(RESULT, true)) {
            Object errObj = result.getParam("error");
            String err = errObj != null ? String.valueOf(errObj) : "未知错误";
            if (err.isEmpty()) err = "未知错误";
            return fail(err);
        }
        String message = result.getStringParam("message", "配置已重载: " + name);
        return ok(message, result.getParam("data"));
    }

    /** 可覆盖：自测注入控制中心响应。 */
    protected TLMsg putToControlCenter(String controlCenter, TLMsg msg) {
        return putMsg(controlCenter, msg);
    }

    /**
     * 列出可重载配置的模块（无参 /reloadconfig 与 WebUI 配置 Tab 共用）。
     * 有控制中心：委托 reloadableList，包装成 {mode, whitelist, modules}；
     * 无控制中心：直接模式无法枚举，如实报错。
     */
    private TLMsg doReloadableModules(Object fromWho, TLMsg msg) {
        if (controlCenterName == null)
            return fail("控制中心未配置：直接模式无法枚举，任何已实例化且带配置文件的模块均可直接重载");
        TLMsg result;
        try {
            result = putToControlCenter(controlCenterName, createMsg().setAction("reloadableList"));
        } catch (Throwable t) {
            putLog("reloadableModules: 控制中心异常: " + t, LogLevel.ERROR);
            return fail("控制中心异常: " + t);
        }
        if (result == null) return fail("控制中心未响应");
        if (!result.parseBoolean(RESULT, true)) {
            Object errObj = result.getParam("error");
            String err = errObj != null ? String.valueOf(errObj) : "未知错误";
            if (err.isEmpty()) err = "未知错误";
            return fail(err);
        }
        String mode = result.getStringParam("mode", "");
        Object whitelistObj = result.getParam("whitelist");
        List<?> whitelist = whitelistObj instanceof List ? (List<?>) whitelistObj : List.of();
        List<?> modules;
        if ("list".equals(mode)) {
            Object dataObj = result.getParam("data");
            if (!(dataObj instanceof List)) return fail("控制中心返回格式错误：data 不是列表");
            modules = (List<?>) dataObj;
        } else if ("none".equals(mode)) {
            modules = List.of();
        } else {
            return fail("控制中心返回格式错误：未知 mode=" + mode);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("mode", mode);
        data.put("whitelist", whitelist);
        data.put("modules", modules);
        return ok(formatReloadableMessage(mode, whitelist, modules), data);
    }

    /** 控制台可读文案：无名单时明确提示；有名单时逐条列出可重载状态。 */
    private String formatReloadableMessage(String mode, List<?> whitelist, List<?> modules) {
        if ("none".equals(mode))
            return "没有可重载配置的模块（白名单为空；请在控制中心配置文件的 reloadableModules 中配置）";
        StringBuilder sb = new StringBuilder("可重载配置模块（白名单 ")
                .append(whitelist.size()).append(" 个）:");
        for (Object o : modules) {
            if (!(o instanceof Map)) continue;
            Map<?, ?> m = (Map<?, ?>) o;
            boolean reloadable = Boolean.TRUE.equals(m.get("reloadable"));
            String name = String.valueOf(m.get("name"));
            String family = m.get("familyName") == null ? "" : String.valueOf(m.get("familyName"));
            String human = oneLine(viewStr(m.get(MODULE_P_DISPLAYNAME)));
            String summary = oneLine(viewStr(m.get(MODULE_P_SUMMARY)));
            String display = family.isEmpty() || family.equals(name) ? name : name + "（" + family + "）";
            // 人读名称与程序名不同时才前置，避免重复；程序名/家族名保留用于定位
            String label = human.isEmpty() || human.equals(name) || human.equals(family)
                    ? display : human + "（" + display + "）";
            sb.append("\n  ").append(reloadable ? "✓ " : "✗ ").append(label);
            if (!summary.isEmpty()) sb.append("  — ").append(summary);
            if (reloadable) {
                sb.append("  可重载  ")
                        .append(m.get("configFile") == null ? "" : m.get("configFile"));
            } else {
                sb.append("  不可用  ")
                        .append(m.get("reason") == null ? "" : m.get("reason"));
            }
        }
        return sb.toString();
    }

    /** 查看控制中心审计记录：console /audit 与 WebUI /api/command 共用。 */
    private TLMsg doAudit(TLMsg msg) {
        if (controlCenterName == null) return fail("控制中心未配置");
        int limit = msg.getIntParam("limit", 50);
        TLMsg result;
        try {
            result = putToControlCenter(controlCenterName, createMsg()
                    .setAction("auditList").setParam("limit", limit));
        } catch (Exception e) {
            putLog("audit: 控制中心调用异常: " + e, LogLevel.WARN);
            return fail("审计查询失败: " + e.getMessage());
        }
        if (result == null) return fail("控制中心未返回结果");
        Object recordsObj = result.getParam(RESULT);
        if (!(recordsObj instanceof java.util.List)) return fail("审计结果格式错误");
        java.util.List<?> records = (java.util.List<?>) recordsObj;
        // H-12：带身份的请求只能看自己的审计记录（webui 命令通道必带登录身份）；
        // 管理员或无身份的本地/控制台调用保持全量可见
        String uid = resolveUid(msg);
        boolean filterOwn = !uid.isEmpty() && !isAdminCaller(msg);
        java.util.List<Object> visible = new java.util.ArrayList<>();
        StringBuilder sb = new StringBuilder();
        for (Object o : records) {
            if (!(o instanceof java.util.Map)) continue;
            java.util.Map<?, ?> m = (java.util.Map<?, ?>) o;
            if (filterOwn && !uid.equals(String.valueOf(m.get("userId")))) continue;
            visible.add(o);
            sb.append("\n").append(m.get("time"))
                    .append(" user=").append(m.get("userId"))
                    .append(" ").append(m.get("action"))
                    .append(" target=").append(m.get("target"))
                    .append(" allowed=").append(m.get("allowed"))
                    .append(" success=").append(m.get("success"))
                    .append(" ").append(m.get("result"));
        }
        return ok("审计记录（" + visible.size() + " 条）:" + sb, visible);
    }

    /** 解析重载目标：registry 精确家族名 → 工厂已存在实例；不隐式创建 */
    protected TLBaseModule resolveReloadTarget(String name) {
        TLBaseModule target = findAgentInstance(name);
        if (target != null) return target;
        Object existing = getModuleInFactory(name);
        return existing instanceof TLBaseModule ? (TLBaseModule) existing : null;
    }

    // ======================== 人读元数据（displayName / summary） ========================

    /** 列表「说明」最大展示长度（Unicode 码点）；超出截断并加省略号 */
    private static final int SUMMARY_MAX_CODEPOINTS = 100;

    /**
     * 列表摘要：显式 summary 优先；否则回退 Agent/Skill 的 LLM 描述首个有效行。
     * 仅供人读展示，绝不回写 description/skillDescription，也不进入 LLM 提示词。
     */
    static String listSummary(TLBaseModule module) {
        if (module == null) return "";
        String explicit = module.getSummary();
        if (!explicit.isEmpty()) return oneLine(explicit);
        return firstLineSummary(llmDescriptionOf(module));
    }

    /** 各 Agent 类型/技能现有的 LLM 描述来源（仅用于人读回退展示）。 */
    private static String llmDescriptionOf(TLBaseModule module) {
        if (module instanceof TLAiAgent) return ((TLAiAgent) module).getAgentDescription();
        if (module instanceof TLAgentGroup) return ((TLAgentGroup) module).getAgentDescription();
        if (module instanceof TLAgentWorkflow) return ((TLAgentWorkflow) module).getAgentDescription();
        if (module instanceof TLMcpAgent) return ((TLMcpAgent) module).getAgentDescription();
        if (module instanceof TLBaseSkill) return ((TLBaseSkill) module).getSkillDescription();
        return null;
    }

    /** 取首个有效行：去 markdown 前缀/强调符，压成单行，超长按码点截断。 */
    private static String firstLineSummary(String text) {
        if (text == null) return "";
        for (String raw : text.split("\\R")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            line = line.replaceFirst("^(?:#{1,6}\\s*|>\\s*|[-*+]\\s+|\\d+[.)]\\s+)+", "")
                    .replace("**", "").replace("__", "").replace("`", "");
            line = oneLine(line);
            if (line.isEmpty()) continue;
            int codePoints = line.codePointCount(0, line.length());
            if (codePoints > SUMMARY_MAX_CODEPOINTS) {
                int end = line.offsetByCodePoints(0, SUMMARY_MAX_CODEPOINTS);
                line = line.substring(0, end).trim() + "…";
            }
            return line;
        }
        return "";
    }

    private static String oneLine(String s) {
        return s == null ? "" : s.trim().replaceAll("\\s+", " ");
    }

    /** 追加人读名称/说明（仅非空时输出，空元数据输出保持原样）。 */
    private void appendHumanMeta(StringBuilder sb, Map<String, Object> data) {
        String displayName = oneLine(viewStr(data.get(MODULE_P_DISPLAYNAME)));
        String summary = oneLine(viewStr(data.get(MODULE_P_SUMMARY)));
        if (!displayName.isEmpty()) sb.append("\n名称: ").append(displayName);
        if (!summary.isEmpty()) sb.append("\n说明: ").append(summary);
    }

    // ======================== 查询 ========================

    /** 列出 Agent */
    @SuppressWarnings("unchecked")
    private TLMsg doListAgents(Object fromWho, TLMsg msg) {
        String ownerName = msg.getStringParam("filter", null);
        TLMsg listMsg = createMsg().setAction(REGISTRY_LIST);
        if (ownerName != null && !ownerName.isEmpty()) listMsg.setParam(REGISTRY_P_OWNERNAME, ownerName);

        TLMsg result = putMsgToRegistry(listMsg);
        if (result == null) return fail("注册表未配置");
        java.util.List<Map<String, Object>> modules = (java.util.List<Map<String, Object>>) result.getParam(RESULT);
        if (modules == null || modules.isEmpty()) return ok("无 Agent", java.util.List.of());

        java.util.List<Map<String, Object>> filtered = new java.util.ArrayList<>();
        for (Map<String, Object> m : modules) {
            Object inst = m.get(INSTANCE);
            if (inst instanceof IAgentCapable) {
                Map<String, Object> enriched = new LinkedHashMap<>(m);
                enriched.put("className", inst.getClass().getName());
                if (inst instanceof TLBaseModule) {
                    TLBaseModule module = (TLBaseModule) inst;
                    enriched.put(MODULE_P_DISPLAYNAME, module.getDisplayName());
                    enriched.put(MODULE_P_SUMMARY, listSummary(module));
                }
                filtered.add(enriched);
            }
        }
        return ok("Agent (" + filtered.size() + ")", filtered);
    }

    /**
     * /tasks 命令：定时任务 list / stop / resume / delete。
     * 技能是 agent 的私有子模块（按名够不着）——由模块注册表取其实例引用，
     * 经 agent 的通用投递（dispatchToInstance）直达技能；agent 无技能专属逻辑。
     */
    // ======================== 工作流断点管理（/wf） ========================

    /**
     * 工作流断点管理命令：把 UI 命令转发给工作流模块的 checkpoint action。
     * 目标模块从控制中心注册表解析：显式 module 参数（家族名）优先；
     * 缺省时注册表里必须恰好一个工作流实例，否则要求指定。
     */
    private TLMsg doWorkflowCommand(TLMsg msg) {
        String sub = msg.getStringParam("sub", "list");
        if (!Arrays.asList("list", "modules", "resume", "approve", "reject",
                "trace", "abort", "fork").contains(sub)) {
            return fail("未知子命令: /wf " + sub
                    + "（可用: list、modules、resume <threadId>、approve <threadId>、reject <threadId>、"
                    + "trace <threadId>、abort <threadId>、fork <threadId> [seq]）");
        }
        if ("modules".equals(sub)) {
            // 已注册工作流清单（UI 下拉用；不依赖显式模块参数）
            List<Map<String, Object>> items = new ArrayList<>();
            TLMsg list = registryListForWorkflow();
            Object entries = list == null ? null : list.getParam(RESULT);
            if (entries instanceof List) {
                for (Object o : (List<?>) entries) {
                    if (!(o instanceof Map)) continue;
                    Object inst = ((Map<?, ?>) o).get(INSTANCE);
                    if (!(inst instanceof TLAgentWorkflow)) continue;
                    TLAgentWorkflow wf = (TLAgentWorkflow) inst;
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("familyName", wf.getFamilyName());
                    item.put("name", wf.getName());
                    items.add(item);
                }
            }
            return ok("已注册工作流（" + items.size() + " 个）", items);
        }
        String threadId = msg.getStringParam("threadId", "");
        if (!"list".equals(sub) && (threadId == null || threadId.isEmpty())) {
            return fail("/wf " + sub + " 需要 threadId（先 /wf list 查看运行记录）");
        }
        String moduleHint = msg.getStringParam("module", "");
        Object instance = resolveWorkflowInstance(moduleHint);
        if (!(instance instanceof IObject)) {
            return fail(moduleHint == null || moduleHint.isEmpty()
                    ? "未找到唯一的工作流模块；请用模块家族名指定（如 /wf list aiagent_master:poemWorkflow）"
                    : "未找到工作流模块: " + moduleHint
                      + "（可用家族名或实例名，如 aiagent_master:poemWorkflow / poemWorkflow）");
        }

        TLMsg req = createMsg();
        switch (sub) {
            case "list": {
                req.setAction("workflowListRuns");
                String status = msg.getStringParam("status", "");
                if (status != null && !status.isEmpty()) req.setParam("status", status);
                req.setParam("limit", msg.getIntParam("limit", 50));
                break;
            }
            case "resume":
                req.setAction("workflowResume").setParam("workflowThreadId", threadId);
                break;
            case "approve":
                req.setAction(TLAgentWorkflow.WORKFLOW_APPROVE)
                        .setParam("workflowThreadId", threadId);
                break;
            case "reject":
                req.setAction(TLAgentWorkflow.WORKFLOW_REJECT)
                        .setParam("workflowThreadId", threadId);
                break;
            case "trace":
                req.setAction("workflowTrace").setParam("workflowThreadId", threadId)
                        .setParam("full", msg.parseBoolean("full", false))
                        .setParam("fromSeq", msg.getIntParam("fromSeq", 0))
                        .setParam("toSeq", msg.getIntParam("toSeq", Integer.MAX_VALUE));
                break;
            case "abort":
                req.setAction("workflowAbort").setParam("workflowThreadId", threadId);
                break;
            case "fork":
                req.setAction(TLAgentWorkflow.WORKFLOW_FORK).setParam("workflowThreadId", threadId);
                if (msg.getIntParam("seq", 0) > 0) req.setParam("seq", msg.getIntParam("seq", 0));
                if (msg.containsParam("newThreadId"))
                    req.setParam("newThreadId", msg.getStringParam("newThreadId", ""));
                break;
            default:
                return fail("未知子命令: /wf " + sub);
        }
        // 身份只走 systemArgs（工作流侧按 owner_user_id fail-closed 校验）
        req.setSystemParam(AI_P_USERID, msg.getSystemParam(AI_P_USERID, ""));

        // 2026-12-30 审计 M3：resume/approve 同步执行工作流，不经过 agent 轮次计数；执行期间
        // 登记目标会话，删会话守卫据此拒绝（避免删完后结果写回"复活"已删会话）
        String guardedSession = null;
        if ("resume".equals(sub) || "approve".equals(sub)) {
            guardedSession = resolveWorkflowRunSession(instance, threadId, req);
            if (guardedSession != null) {
                synchronized (sessionGuardLock) {
                    if (deletingSessions.contains(guardedSession))
                        return fail("会话正在删除中，请稍后再恢复工作流: " + guardedSession);
                    workflowCommandSessions
                            .computeIfAbsent(guardedSession,
                                    k -> new java.util.concurrent.atomic.AtomicInteger())
                            .incrementAndGet();
                }
            }
        }
        try {
            TLMsg r;
            try {
                r = putMsg((IObject) instance, req);
            } catch (Exception e) {
                return fail("工作流命令执行异常: " + e);
            }
            if (r == null) return fail("工作流模块无响应");
            return handleWorkflowCommandResult(sub, threadId, msg, r);
        } finally {
            if (guardedSession != null) releaseWorkflowCommandGuard(guardedSession);
        }
    }

    /** 释放 /wf 命令会话守卫（引用计数归零才摘除） */
    private void releaseWorkflowCommandGuard(String sessionId) {
        synchronized (sessionGuardLock) {
            java.util.concurrent.atomic.AtomicInteger c = workflowCommandSessions.get(sessionId);
            if (c == null) return;
            if (c.decrementAndGet() <= 0) workflowCommandSessions.remove(sessionId);
        }
    }

    private TLMsg handleWorkflowCommandResult(String sub, String threadId, TLMsg msg, TLMsg r) {
        String error = r.getStringParam("error", null);
        if (error != null) return fail(error);

        if ("list".equals(sub)) {
            Object runs = r.getParam("runs");
            return ok("工作流运行记录（" + countOf(runs) + " 条）", runs);
        }
        if ("trace".equals(sub)) {
            Object entries = r.getParam("entries");
            return ok("工作流快照序列（" + countOf(entries) + " 条）", entries);
        }
        if ("fork".equals(sub)) {
            if (!r.parseBoolean(RESULT, false)) return fail(r.getStringParam("error", "fork failed"));
            java.util.Map<String, Object> data = new java.util.LinkedHashMap<>();
            data.put("threadId", r.getStringParam("threadId", ""));
            data.put("sourceThreadId", r.getStringParam("sourceThreadId", threadId));
            data.put("seq", r.getIntParam("seq", 0));
            data.put("status", r.getStringParam("status", "INTERRUPTED"));
            return ok("已分叉运行: " + data.get("threadId") + "（可用 workflowResume 继续）", data);
        }
        if ("abort".equals(sub)) {
            // abort 存储失败会返回 RESULT=false（无 error），不能伪成功
            if (!r.parseBoolean(RESULT, false)) return fail("放弃运行失败: " + threadId);
            return ok("已放弃运行 " + threadId);
        }
        if ("reject".equals(sub)) {
            if (!r.parseBoolean(RESULT, false)) return fail(r.getStringParam("error", "拒绝失败"));
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("threadId", r.getStringParam("threadId", threadId));
            data.put("rejected", true);
            data.put("waiting", r.parseBoolean("waiting", false));
            data.put("pausedNode", r.getStringParam("pausedNode", ""));
            return ok("已拒绝本次审批（工作流停在前一节点完成态，可稍后再次批准）", data);
        }
        // resume / approve：把关键字段带回 UI（response=工作流汇总正文）
        boolean resultOk = r.parseBoolean(RESULT, false);
        boolean waiting = r.parseBoolean("waiting", false);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("threadId", r.getStringParam("threadId", threadId));
        data.put("result", resultOk);
        data.put("message", r.getStringParam("message", ""));
        data.put("response", r.getStringParam(AI_P_RESPONSE, ""));
        data.put("elapsed", r.getParam("elapsed"));
        data.put("nodeStatus", r.getParam("nodeStatus"));
        data.put("uncertainNodes", r.getParam("uncertainNodes"));
        data.put("pausedNode", r.getStringParam("pausedNode", ""));
        data.put("pauseReason", r.getStringParam("pauseReason", ""));
        data.put("waiting", waiting);
        data.put("sessionId", r.getStringParam(AI_P_SESSIONID, ""));
        data.put("rootSessionId", r.getStringParam("rootSessionId", ""));
        data.put("sessionPersisted", false);
        // manual approve（无工具等待者）完成时：把最终产出写回原会话（重登/刷新可见）
        if ("approve".equals(sub) && !waiting && resultOk) {
            persistWorkflowResult(msg, r, data);
        }
        String label = "approve".equals(sub) ? "审批已通过" : "工作流已恢复";
        // 2026-12-31 审计 N2：与 abort/reject/fork 对齐——运行期失败（RESULT=false 且非审批暂停等待）
        // 不能顶层返回 success；审批暂停合法地回 RESULT=false：
        //   - 工具等待者被交付时 waiting=true（resumeInternal 设置）
        //   - 手动面板路径续跑后停在（下一个）审批点：无 waiter，waiting=false 但 pauseReason=APPROVAL_REQUIRED
        // 2026-12-31 审计1231-3 N1：补 pausedAtApproval——否则手动多审批点工作流第二次批准/恢复后首次到达
        // 审批点会被顶层报"工作流已恢复失败: partial"（审批事件其实已正常发布）
        boolean pausedAtApproval = TLAgentWorkflow.PAUSE_APPROVAL_REQUIRED
                .equals(r.getStringParam("pauseReason", ""));
        if (!resultOk && !waiting && !pausedAtApproval) {
            return fail(label + "失败: " + r.getStringParam("message", ""), data);
        }
        return ok(label + ": " + r.getStringParam("message", ""), data);
    }

    /** 取工作流 run 的目标会话（root_session_id 优先），供删会话运行中守卫登记；查不到返回 null。
     *  2026-12-31 审计 N3：改为按 threadId 精确查 workflowRunInfo（旧实现用 workflowListRuns
     *  limit=200 扫描，不在最近 200 条内的旧 run 返回 null → 不登记守卫 → 恢复期间删会话可能写回复活）。 */
    private String resolveWorkflowRunSession(Object instance, String threadId, TLMsg cmdMsg) {
        if (!(instance instanceof IObject) || threadId == null || threadId.isEmpty()) return null;
        try {
            TLMsg q = createMsg().setAction(TLAgentWorkflow.WORKFLOW_RUNINFO)
                    .setParam(TLAgentWorkflow.P_WORKFLOW_THREADID, threadId);
            q.setSystemParam(AI_P_USERID, cmdMsg.getSystemParam(AI_P_USERID, ""));
            q.setSystemParam(IGNOREMODULEISNULL, true);
            TLMsg resp = putMsg((IObject) instance, q);
            if (resp != null && resp.parseBoolean(RESULT, false)) {
                Object root = resp.getParam("rootSessionId");
                Object sid = resp.getParam("sessionId");
                String s = root != null && !String.valueOf(root).isEmpty()
                        ? String.valueOf(root) : (sid == null ? "" : String.valueOf(sid));
                return s.isEmpty() ? null : s;
            }
        } catch (Exception e) {
            putLog("resolveWorkflowRunSession failed: threadId=" + threadId + " " + e, LogLevel.DEBUG);
        }
        return null;
    }

    /**
     * manual approve 完成后把工作流最终产出写回会话：新建一个 assistant-only 的 completed 结果轮
     * （roundId 由 threadId 派生，重复批准天然幂等；userMessage 留空不产生用户气泡）。
     * 写回失败只降级为提示，不影响 approve 成功语义。
     */
    private void persistWorkflowResult(TLMsg cmdMsg, TLMsg wfRet, Map<String, Object> data) {
        String sid = wfRet.getStringParam(AI_P_SESSIONID, "");
        String root = wfRet.getStringParam("rootSessionId", "");
        String target = root.isEmpty() ? sid : root;
        String agent = wfRet.getStringParam(AI_P_AGENTNAME, "");
        String tid = wfRet.getStringParam("threadId", "");
        String response = wfRet.getStringParam(AI_P_RESPONSE, "");
        if (target.isEmpty() || agent.isEmpty() || tid.isEmpty() || response.isEmpty()) {
            return;
        }
        String roundId = "wfresult_" + tid;
        if (roundId.length() > 64) {
            roundId = "wfresult_" + Integer.toHexString(tid.hashCode());
        }
        String owner = wfRet.getStringParam(AI_P_USERID, "");
        if (owner.isEmpty()) owner = resolveUid(cmdMsg);
        // 2026-12-30 审计 + 2026-12-31 审计 M5：写回前确认会话仍存在，三态 fail-closed：
        // - DB 版（supported=true）按属主查询；查询故障/无响应 → 不写回
        // - 文件版等 supported=false → 用 sessionExists 按会话存在性检查（旧实现 fail-open 直接写回 → 已删会话复活）
        TLMsg own = putSafe(targetSessionManager(cmdMsg), createMsg().setAction("sessionOwner")
                .setParam(AI_P_SESSIONID, target).setParam("userId", owner));
        if (own == null || !own.parseBoolean(RESULT, false) || own.parseBoolean("error", false)) {
            data.put("sessionPersisted", false);
            data.put("sessionPersistError", "无法确认会话是否存在，结果未写回");
            return;
        }
        boolean sessionExists;
        if (own.parseBoolean("supported", false)) {
            sessionExists = own.parseBoolean("found", false);
        } else {
            TLMsg ex = putSafe(targetSessionManager(cmdMsg), createMsg().setAction("sessionExists")
                    .setParam(AI_P_SESSIONID, target).setParam("userId", owner));
            if (ex == null || !ex.parseBoolean(RESULT, false)) {
                data.put("sessionPersisted", false);
                data.put("sessionPersistError", "无法确认会话是否存在，结果未写回");
                return;
            }
            sessionExists = ex.parseBoolean("exists", false);
        }
        if (!sessionExists) {
            data.put("sessionPersisted", false);
            data.put("sessionPersistError", "会话已删除，结果未写回");
            return;
        }
        String content = "【工作流「" + wfRet.getStringParam("workflowName", "workflow")
                + "」已完成】\n\n" + response;
        Object uncertain = wfRet.getParam("uncertainNodes");
        if (uncertain instanceof List && !((List<?>) uncertain).isEmpty()) {
            content += "\n\nUNCERTAIN（已重跑，副作用可能重复）: " + uncertain;
        }
        List<TLConversationHistory> messages = new ArrayList<>();
        messages.add(new TLConversationHistory(TLConversationHistory.Role.assistant, content));

        TLMsg base = createMsg()
                .setParam(AI_P_SESSIONID, target)
                .setParam(AI_P_USERID, owner)
                .setParam(AI_P_AGENTNAME, agent)
                .setParam("roundId", roundId)
                .setParam("messages", messages)
                .setParam("userMessage", "");
        TLMsg up = putSafe(targetSessionManager(cmdMsg),
                createMsg().setAction("sessionUpdated").addArgs(base.getArgs()));
        TLMsg fin = putSafe(targetSessionManager(cmdMsg),
                createMsg().setAction("chatFinished").addArgs(base.getArgs()));
        boolean ok = up != null && up.parseBoolean(RESULT, false)
                && fin != null && fin.parseBoolean(RESULT, false);
        data.put("sessionPersisted", ok);
        if (ok) {
            data.put("sessionRoundId", roundId);
            data.put("sessionContent", content);
        } else {
            data.put("sessionPersistError", "结果写回会话失败");
        }
    }

    private static int countOf(Object o) {
        return o instanceof List ? ((List<?>) o).size() : 0;
    }

    /** 解析工作流实例：显式家族名按注册表查；缺省时要求注册表里恰好一个工作流。 */
    protected Object resolveWorkflowInstance(String moduleHint) {
        if (moduleHint != null && !moduleHint.trim().isEmpty()) {
            String key = moduleHint.trim();
            TLMsg r = registryGetForWorkflow(key);
            Object inst = r == null ? null : r.getParam(INSTANCE);
            if (inst instanceof TLAgentWorkflow) return inst;
            // 兜底：显式 key 可能就是实例名（WebUI 列表行传 run.workflow_name）而不是
            // 家族名；扫描一次：家族名精确优先，其次唯一实例名（同名歧义则拒绝）
            TLMsg list = registryListForWorkflow();
            Object entries = list == null ? null : list.getParam(RESULT);
            Object byName = null;
            boolean nameAmbiguous = false;
            if (entries instanceof List) {
                for (Object o : (List<?>) entries) {
                    if (!(o instanceof Map)) continue;
                    Object candidate = ((Map<?, ?>) o).get(INSTANCE);
                    if (!(candidate instanceof TLAgentWorkflow)) continue;
                    TLAgentWorkflow wf = (TLAgentWorkflow) candidate;
                    if (key.equals(wf.getFamilyName())) return wf;
                    if (key.equals(wf.getName())) {
                        if (byName != null && byName != candidate) nameAmbiguous = true;
                        else byName = candidate;
                    }
                }
            }
            return nameAmbiguous ? null : byName;
        }
        TLMsg list = registryListForWorkflow();
        Object entries = list == null ? null : list.getParam(RESULT);
        Object found = null;
        if (entries instanceof List) {
            for (Object o : (List<?>) entries) {
                if (!(o instanceof Map)) continue;
                Object candidate = ((Map<?, ?>) o).get(INSTANCE);
                if (!(candidate instanceof TLAgentWorkflow)) continue;
                if (found != null) return null;   // 多个 → 必须显式指定
                found = candidate;
            }
        }
        return found;
    }

    /** 自测可覆盖的注册表访问缝：列表（REGISTRY_LIST → RESULT=List<Map{key,instance}>）。 */
    protected TLMsg registryListForWorkflow() {
        return putMsgToRegistry(createMsg().setAction(REGISTRY_LIST)
                .setSystemParam(IGNOREMODULEISNULL, true));
    }

    /** 自测可覆盖的注册表访问缝：按 key 查（REGISTRY_GET → INSTANCE）。 */
    protected TLMsg registryGetForWorkflow(String key) {
        return putMsgToRegistry(createMsg().setAction(REGISTRY_GET)
                .setParam(REGISTRY_P_KEY, key)
                .setSystemParam(IGNOREMODULEISNULL, true));
    }

    private TLMsg doTasks(Object fromWho, TLMsg msg) {
        String sub = msg.getStringParam("sub", "list");
        if (!sub.equals("list") && !sub.equals("get") && !sub.equals("stop") && !sub.equals("resume") && !sub.equals("delete"))
            return fail("未知子命令: /tasks " + sub + "（可用: list、get <task_id>、stop <task_id>、resume <task_id>、delete <task_id>）");

        if (sub.equals("get") || sub.equals("stop") || sub.equals("resume") || sub.equals("delete")) {
            String tid = msg.getStringParam("task_id", "");
            if (tid == null || tid.isEmpty())
                return fail("/tasks " + sub + " 需要 task_id（先 /tasks 查看列表）");
        }

        // 注册表按家族名取技能实例（技能注册时以自身家族名为键）：
        // 对话 Agent 架构下技能挂在业务总控（taskAgent，如 aiagent_master）而非人类入口 dialogAgent
        Object[] found = findTaskSkill();
        if (found == null)
            return fail("未找到定时任务技能 " + configuredTaskAgent() + ":schedule_task（请确认配置 taskAgent 指向的 Agent 已配置该技能）");
        String taskAgentName = (String) found[0];
        Object skill = found[1];

        TLMsg fwd = createMsg()
                .setDestination(taskAgentName) // 必须显式设 destination：putMsg(TLMsg) 无 destination 会查 toWho 再回退发给自己
                .setAction("tasksCmd")                      // 技能动作名，原样保留到技能
                .setParam("op", sub)
                .setParam("task_id", msg.getStringParam("task_id", ""))
                .setParam(AI_P_USERID, msg.getStringParam(AI_P_USERID, ""))
                .setParam(AI_P_SESSIONID, msg.getStringParam(AI_P_SESSIONID, ""));
        fwd.setSystemParam(AI_P_TARGETINSTANCE, skill);   // 通用投递：agent 按实例引用直投
        // 身份双通道（H-14）：systemArgs userId 优先级高于任务 input（技能 execute 只信 systemArgs），
        // 保证任务归属校验始终按可信身份收敛
        String tasksUid = resolveUid(msg);
        if (!tasksUid.isEmpty()) fwd.setSystemParam(AI_P_USERID, tasksUid);
        TLMsg r = putMsg(taskAgentName, fwd);
        if (r == null) return fail("agent 模块无响应: " + taskAgentName);
        String message = r.getStringParam("message", "");
        String error = r.getStringParam("error", null);
        Object data = r.getParam("data");
        return error != null ? fail(error) : ok(message, data);
    }

    /**
     * 用户显式创建后台任务（webui"后台执行"开关）：转发 tasksCmd op=createBackground。
     * 与 doTasks 同款：注册表取技能实例 + destination=agent + targetInstance 直投。
     * 参数通道：prompt/name/sessionId/userId 走 args（技能侧 args 优先）；
     * rootSessionId 走 systemArgs（技能侧只从 systemArgs 读）。
     */
    private TLMsg doCreateBackgroundTask(Object fromWho, TLMsg msg) {
        // 注册表按家族名取技能实例：对话 Agent 架构下技能挂在业务总控（taskAgent，如 aiagent_master）
        Object[] found = findTaskSkill();
        if (found == null)
            return fail("未找到任务技能 " + configuredTaskAgent() + ":schedule_task");
        String taskAgentName = (String) found[0];
        Object skill = found[1];

        // webui handleCommand 把 params 全塞 args；但 UID/SID 也可能只落在 systemArgs 区（如控制台/框架内部调用）
        String sid = msg.getStringParam(AI_P_SESSIONID, null);
        if (sid == null || sid.isEmpty()) {
            Object sp = msg.getSystemParam(AI_P_SESSIONID, null);
            sid = sp == null ? "" : String.valueOf(sp);
        }
        String uid = msg.getStringParam(AI_P_USERID, null);
        if (uid == null || uid.isEmpty()) {
            Object up = msg.getSystemParam(AI_P_USERID, null);
            uid = up == null ? "" : String.valueOf(up);
        }
        // 归属校验（第二道防线，webui 入口已无条件用登录身份覆盖 userId）：
        // webchat_ 前缀会话必须属于最终采用的用户，防止客户端指定他人会话 ID，把任务结果
        // 注入他人会话；task_*/chat_* 等执行会话/控制台会话不在命名规则内，放行。
        // uid 为空必须拒绝（与 checkSessionOwnership 一致）：否则空 uid 会绕过整个前缀校验。
        if (sid != null && sid.startsWith("webchat_")
                && (uid.isEmpty() || !sid.startsWith("webchat_" + uid + "_"))) {
            return fail("会话不属于当前用户");
        }
        // 任务执行/注入目标会话：人类入口 Agent（dialogAgent）把业务委托给 taskAgent（aiagent_master，
        // sessionScope=isolated）时，业务侧真实会话是派生会话 biz:<人类会话>——后台任务须以它作
        // parentSessionId（承接上下文/结果注入都落业务会话），人类根会话另走 rootSessionId 供 UI 映射。
        // taskAgent==agentModule（旧部署：agentModule 本身就是业务总控）时不加前缀。
        String rootSid = msg.getStringParam("rootSessionId", null);
        if (rootSid == null || rootSid.isEmpty()) rootSid = sid;
        String skillSid = sid;
        if (!taskAgentName.equals(agentModule) && sid != null && !sid.isEmpty()
                && !TLAiAgentParamString.isInternalSessionId(sid)) {
            skillSid = INTERNAL_SESSION_PREFIX + sid;
        }
        if (rootSid != null && TLAiAgentParamString.isInternalSessionId(rootSid))
            rootSid = rootSid.substring(INTERNAL_SESSION_PREFIX.length());

        TLMsg fwd = createMsg()
                .setDestination(taskAgentName) // 必须显式设 destination：putMsg(TLMsg) 无 destination 会查 toWho 再回退发给自己
                .setAction("tasksCmd")
                .setParam("op", "createBackground")
                .setParam("prompt", msg.getStringParam("prompt", ""))
                .setParam("name", msg.getStringParam("name", ""))
                .setParam(AI_P_USERID, uid)
                .setParam(AI_P_SESSIONID, skillSid);
        fwd.setSystemParam(AI_P_TARGETINSTANCE, skill);   // 通用投递：agent 按实例引用直投
        // 根会话链：人类根会话（缺省回落到发起会话）——供任务事件映射回人类会话/卡片恢复
        if (rootSid != null && !rootSid.isEmpty()) fwd.setSystemParam("rootSessionId", rootSid);
        TLMsg r = putMsg(taskAgentName, fwd);
        if (r == null) return fail("agent 模块无响应: " + taskAgentName);
        String error = r.getStringParam("error", null);
        return error != null ? fail(error) : ok(r.getStringParam("message", ""));
    }

    /** 列出 Skill（registry 格式，同 /agents 风格） */
    @SuppressWarnings("unchecked")
    private TLMsg doListSkills(Object fromWho, TLMsg msg) {
        String ownerName = msg.getStringParam("filter", null);
        TLMsg listMsg = createMsg().setAction(REGISTRY_LIST);
        if (ownerName != null && !ownerName.isEmpty()) listMsg.setParam(REGISTRY_P_OWNERNAME, ownerName);

        TLMsg result = putMsgToRegistry(listMsg);
        if (result == null) return fail("注册表未配置");
        java.util.List<Map<String, Object>> modules = (java.util.List<Map<String, Object>>) result.getParam(RESULT);
        if (modules == null || modules.isEmpty()) return ok("无 Skill", java.util.List.of());

        java.util.List<Map<String, Object>> filtered = new java.util.ArrayList<>();
        for (Map<String, Object> m : modules) {
            Object inst = m.get(INSTANCE);
            if (inst instanceof TLBaseSkill) {
                Map<String, Object> enriched = new LinkedHashMap<>(m);
                enriched.put("className", inst.getClass().getName());
                TLBaseSkill skill = (TLBaseSkill) inst;
                enriched.put(MODULE_P_DISPLAYNAME, skill.getDisplayName());
                enriched.put(MODULE_P_SUMMARY, listSummary(skill));
                filtered.add(enriched);
            }
        }
        return ok("Skill (" + filtered.size() + ")", filtered);
    }

    /** 列出历史会话 → SessionManager；过滤 task_* 任务会话；附 running（agent 运行计数） */
    @SuppressWarnings("unchecked")
    private TLMsg doListSessions(Object fromWho, TLMsg msg) {
        TLMsg result = putSafe(targetSessionManager(msg), createMsg()
                .setAction("listSessions")
                .setParam("userId", msg.getStringParam("userId", null)));
        if (result == null || !result.parseBoolean(RESULT, false)) return fail("无法获取会话列表");
        java.util.List<?> sessions = result.getListParam("sessions", java.util.List.of());
        java.util.List<Object> out = new java.util.ArrayList<>();
        for (Object s : sessions) {
            if (!(s instanceof Map)) { out.add(s); continue; }
            Map<String, Object> m = new LinkedHashMap<>((Map<String, Object>) s);
            Object sidObj = m.get("sessionId");
            String sid = sidObj == null ? "" : String.valueOf(sidObj);
            if (sid.startsWith("task_")) continue;               // 任务执行会话不进用户会话列表
            TLMsg runMsg = createMsg().setAction("getSessionRunState").setParam(AI_P_SESSIONID, sid);
            runMsg.setSystemParam(IGNOREMODULEISNULL, true);
            TLMsg rq = putSafe(targetAgent(msg), runMsg);
            if (rq != null) m.put("running", rq.getIntParam("running", 0) > 0);
            out.add(m);
        }
        return ok("会话 (" + out.size() + ")", out);
    }

    /** 列出所有可用 action */
    private TLMsg doListCommands(Object fromWho, TLMsg msg) {
        java.util.List<Map<String, String>> cmds = new java.util.ArrayList<>();
        for (Map.Entry<String, String> e : ACTION_REGISTRY.entrySet()) {
            Map<String, String> entry = new HashMap<>();
            entry.put("action", e.getKey());
            entry.put("description", e.getValue());
            cmds.add(entry);
        }
        return ok("命令 (" + cmds.size() + ")", cmds);
    }

    // ======================== 会话管理 ========================

    /** 继续历史会话 → SessionManager */
    private TLMsg doContinueSession(Object fromWho, TLMsg msg) {
        String targetId = msg.getStringParam(AI_P_SESSIONID, null);
        String userId = resolveUid(msg);
        // 属主校验先于任何副作用（2027-01-01 审计 H-04：旧实现零校验，传任意 sessionId
        // 即可读到他人完整 history 并灌入 Agent context）
        TLMsg denyOwner = denyForeignSession(msg, targetId, userId);
        if (denyOwner != null) return denyOwner;

        TLMsg result = putSafe(targetSessionManager(msg), createMsg()
                .setAction("continueSession")
                .setParam("sessionId", targetId)
                .setParam("userId", userId)
                .setParam("currentSessionId", msg.getStringParam("currentSessionId", "")));
        if (result == null || !result.parseBoolean(RESULT, false)) {
            String err = result != null ? result.getStringParam("error", "未知") : "无响应";
            return fail("恢复失败: " + err);
        }

        // 继续会话后，由 Agent 将历史加载到内部 context
        targetId = result.getStringParam("sessionId", targetId);
        java.util.List<?> history = result.getListParam("history", java.util.List.of());
        putSafe(targetAgent(msg), createMsg()
                .setAction("loadHistory")
                .setParam(AI_P_SESSIONID, targetId)
                .setParam(AI_P_MESSAGEHISTORY, history));

        int count = result.getIntParam("count", 0);
        String state = result.getStringParam("state", "");
        Map<String, Object> data = new HashMap<>();
        data.put("sessionId", targetId);
        data.put("count", count);
        data.put("history", history);
        data.put("state", state);
        data.put("openRoundCount",
                computeOpenRoundCount(state, result.getParam("stateRoundMessages")));
        return ok("已恢复会话 " + targetId + " (" + count + " 条)", data);
    }

    /** 历史尾部半轮条数：仅开态轮（checkpoint/pending_approval）需要前端跳过重渲染 */
    static int computeOpenRoundCount(String state, Object stateRoundMessages) {
        if (!SESSION_STATE_CHECKPOINT.equals(state) && !SESSION_STATE_PENDING_APPROVAL.equals(state))
            return 0;
        return stateRoundMessages instanceof java.util.List ? ((java.util.List<?>) stateRoundMessages).size() : 0;
    }

    /** 恢复断点会话 → SessionManager */
    private TLMsg doResume(Object fromWho, TLMsg msg) {
        String userId = resolveUid(msg);
        // 会话级定位：webui 批准后的自动续跑按目标会话恢复（空串 = 不限定，保持旧行为）
        String wantSessionId = msg.getStringParam("sessionId", "");
        boolean explicitSession = wantSessionId != null && !wantSessionId.isEmpty();
        // 归属校验（2027-01-01 审计 H-05）：显式 sessionId 先验证会话属主；全局探测必须有 userId，
        // 空 userId 会被 SessionManager 当成"不过滤"命中任意用户的断点
        if (explicitSession) {
            TLMsg denyOwner = denyForeignSession(msg, wantSessionId, userId);
            if (denyOwner != null) return denyOwner;
        } else if (userId == null || userId.isEmpty()) {
            return fail("缺少用户身份，无法探测断点会话");
        }
        // 正在本进程运行的会话不是断点：运行中的轮次在存储里同样是 checkpoint 快照，
        // 但重新登录后由「继续会话」自动接入实时流（attach）继续观看——不能当"意外中断断点"
        // 弹「断点续传」（2027-01-02 真机：任务运行中退出登录再登录被提示恢复）。
        // 全局探测把 running 候选逐个加入 exclude，继续找下一个真正的断点。
        java.util.Set<String> excluded = new java.util.LinkedHashSet<>();
        TLMsg incompleteResult = null;
        for (int attempt = 0; attempt < 16; attempt++) {
            TLMsg query = createMsg()
                    .setAction("findIncomplete")
                    .setParam("userId", userId)
                    .setParam("sessionId", wantSessionId == null ? "" : wantSessionId);
            if (!excluded.isEmpty())
                query.setParam("excludeSessionIds", new java.util.ArrayList<>(excluded));
            incompleteResult = putSafe(targetSessionManager(msg), query);
            if (incompleteResult == null || !incompleteResult.parseBoolean(RESULT, false)) {
                return fail("没有可恢复的断点会话");
            }
            String candSid = incompleteResult.getStringParam("sessionId", "");
            if (candSid.isEmpty() || !isSessionRunning(msg, candSid)) break;
            if (explicitSession) return fail("会话正在运行中，无需断点恢复");
            if (!excluded.add(candSid)) return fail("没有可恢复的断点会话");   // 排除无效（防御死循环）
            incompleteResult = null;
        }
        if (incompleteResult == null || !incompleteResult.parseBoolean(RESULT, false)) {
            return fail("没有可恢复的断点会话");
        }

        Map<String, Object> data = new HashMap<>();
        data.put("sessionId", incompleteResult.getStringParam("sessionId", ""));
        data.put("agentName", incompleteResult.getStringParam("agentName", ""));
        data.put("userMessage", incompleteResult.getStringParam("userMessage", ""));
        data.put("savedAt", incompleteResult.getLongParam("savedAt", 0L));
        // TLBaseSessionManager.doFindIncomplete 写入的键是 "iteration"（值取 roundSeq）；
        // 旧代码读 "round"，断点提示恒显示"第 0 轮"（控制台与 webui 都读这个 data.iteration）。
        data.put("iteration", incompleteResult.getIntParam("iteration", 0));
        // 断点态（前端据此显示「放弃该操作」并区分待批语义）
        data.put("state", incompleteResult.getStringParam("state", ""));
        data.put("approvalId", incompleteResult.getStringParam(AI_P_APPROVAL_ID, ""));
        // 会话断点恢复联动：本轮若有"作为工具调用"的被中断工作流，告知 UI（恢复时会先续跑）
        String roundId = incompleteResult.getStringParam("roundId", "");
        data.put("roundId", roundId);
        if (!roundId.isEmpty()) {
            java.util.List<java.util.Map<String, Object>> wfRuns =
                    probeWorkflowRuns(userId, roundId);
            if (wfRuns != null && !wfRuns.isEmpty()) data.put("workflowRuns", wfRuns);
        }
        return ok("找到断点会话", data);
    }

    /**
     * 会话是否正在本进程运行（测试覆盖缝）。查询失败按"未在运行"处理（fail-open）：
     * 不能因运行态查询故障把真正的断点藏掉——最坏多弹一次恢复提示，真 resume 时仍有
     * 会话锁忙守卫兜底。agent 模块缺失（IGNOREMODULEISNULL=false 标记）视为无法运行。
     */
    protected boolean isSessionRunning(TLMsg msg, String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return false;
        String agent = targetAgent(msg);
        if (agent == null || agent.isEmpty()) return false;
        try {
            TLMsg state = putSafe(agent, createMsg().setAction("getSessionRunState")
                    .setParam(AI_P_SESSIONID, sessionId));
            if (state == null) return false;
            if (state.containsParam(IGNOREMODULEISNULL)
                    && !state.parseBoolean(IGNOREMODULEISNULL, true)) return false;
            if (!state.parseBoolean(RESULT, false)) return false;
            return state.getIntParam("running", 0) > 0 || state.parseBoolean("hasChatThread", false);
        } catch (Exception e) {
            putLog("doResume: 查询会话运行态失败 " + sessionId + ": " + e, LogLevel.WARN);
            return false;
        }
    }

    /** 探测本轮可联动恢复的工作流 run（测试覆盖缝）：只返回"作为工具调用"的 run。 */
    protected java.util.List<java.util.Map<String, Object>> probeWorkflowRuns(String userId, String roundId) {
        TLWorkflowRunSupport.FindResult found =
                TLWorkflowRunSupport.findRuns(this, controlCenterName, userId, roundId);
        if (!found.ok) return null;
        java.util.List<java.util.Map<String, Object>> out = new java.util.ArrayList<>();
        for (java.util.Map<String, Object> r : found.runs) {
            String toolCallId = String.valueOf(r.getOrDefault("toolCallId", ""));
            if (toolCallId.isEmpty()) continue;
            java.util.Map<String, Object> item = new java.util.LinkedHashMap<>();
            item.put("threadId", r.get("threadId"));
            item.put("name", r.get("workflowName"));
            item.put("status", r.get("status"));
            item.put("resumable", TLWorkflowResumeInjector.isResumable(
                    String.valueOf(r.get("status"))));
            out.add(item);
        }
        return out;
    }

    /** 放弃单个工作流 run（测试覆盖缝）。 */
    protected boolean abortWorkflowRun(String userId, String workflowName, String threadId) {
        return TLWorkflowRunSupport.abort(this, controlCenterName, userId, workflowName, threadId);
    }

    /** 丢弃断点后，把本轮关联的可恢复工作流 run 一并标 ABORTED；返回失败 threadId 串（可空）。 */
    private String abortRunsAfterDiscard(String userId, java.util.List<java.util.Map<String, Object>> runs) {
        if (runs == null || runs.isEmpty()) return "";
        StringBuilder err = new StringBuilder();
        for (java.util.Map<String, Object> r : runs) {
            String st = String.valueOf(r.getOrDefault("status", ""));
            if (!TLWorkflowResumeInjector.isResumable(st)) continue;   // RUNNING 后端会拒绝；终态不动
            boolean ok = abortWorkflowRun(userId, String.valueOf(r.getOrDefault("name", "")),
                    String.valueOf(r.getOrDefault("threadId", "")));
            if (!ok) {
                if (err.length() > 0) err.append("; ");
                err.append(r.getOrDefault("threadId", ""));
            }
        }
        return err.toString();
    }

    /** 取会话当前开态轮的 roundId（丢弃联动锁定目标轮用）。 */
    private String findOpenRoundId(TLMsg msg, String sessionId, String userId) {
        TLMsg r = putSafe(targetSessionManager(msg), createMsg()
                .setAction("findIncomplete")
                .setParam("sessionId", sessionId)
                .setParam("userId", userId));
        return r != null && r.parseBoolean(RESULT, false) ? r.getStringParam("roundId", "") : "";
    }

    /** 只读查询会话属主（webui claim/stop 内部校验用；不返回会话内容）。 */
    private TLMsg doSessionOwner(TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, null);
        if (sessionId == null || sessionId.isEmpty()) return fail("sessionId 参数必填");
        TLMsg r = putSafe(targetSessionManager(msg), createMsg()
                .setAction("sessionOwner")
                .setParam(AI_P_SESSIONID, sessionId));
        if (r == null) return fail("sessionManager 无响应");
        // M-45：外部命令通道带 systemArgs 身份时只允许查自己会话（防 sessionId→owner 枚举 oracle）；
        // webui claimSession 的内部查询不带 systemArgs userId，保持原样返回 owner 供内部校验
        Object sp = msg.getSystemParam(AI_P_USERID, null);
        String caller = sp == null ? "" : String.valueOf(sp);
        if (!caller.isEmpty() && !"null".equals(caller) && r.parseBoolean("found", false)) {
            String owner = r.getStringParam("owner", "");
            if (!caller.equals(owner)) return fail("无权查看该会话");
        }
        return r;
    }

    /**
     * 会话属主校验（chat/chatStream/stop/steer/会话管理入口）：显式 sessionId 若已存在且属于他人、
     * 无有效属主或属主查询故障 → 拒绝；不存在（新会话）/本人/会话管理器不支持属主查询
     * （文件版按用户目录天然隔离）→ 放行。
     * 空 userId 视为身份缺失一律拒绝（fail-closed，2027-01-01 审计 H-02）；会话管理器无响应
     * （putSafe null）同样按查询故障拒绝（H-03，旧实现 fail-open）。
     */
    private TLMsg denyForeignSession(TLMsg msg, String sessionId, String userId) {
        if (sessionId == null || sessionId.isEmpty()) return null;
        if (userId == null || userId.isEmpty())
            return fail("缺少用户身份，拒绝访问该会话: " + sessionId);
        String sm = targetSessionManager(msg);
        if (sm == null || sm.isEmpty()) return null;
        TLMsg q;
        try {
            q = putSafe(sm, createMsg().setAction("sessionOwner")
                    .setParam(AI_P_SESSIONID, sessionId));
        } catch (Exception e) {
            putLog("会话归属校验失败: " + sessionId + " " + e, LogLevel.WARN);
            return fail("会话归属校验失败，请稍后重试");
        }
        if (q == null) return fail("会话归属校验失败，请稍后重试");
        if (Boolean.FALSE.equals(q.getParam(IGNOREMODULEISNULL))) return null;   // 未配置会话管理器
        if (q.parseBoolean("error", false))
            return fail("会话归属校验失败，请稍后重试");
        if (q.parseBoolean("found", false)) {
            String owner = q.getStringParam("owner", "");
            if (owner == null || owner.isEmpty())
                return fail("会话无有效属主，拒绝访问: " + sessionId);
            if (!owner.equals(userId))
                return fail("无权访问该会话: " + sessionId);
        }
        return null;
    }

    /**
     * loadSession 失败是否属于"无断点可恢复"（2026-12-31 审计1231-4 SV2：唯一允许降级为普通
     * chat 的情形）。按结构化 errorCode 判别，兼容旧文案 No checkpoint found。
     */
    private static boolean isNoCheckpointFound(TLMsg r) {
        if (r == null) return false;
        if ("not_found".equals(r.getStringParam("errorCode", ""))) return true;
        String err = r.getStringParam("error", "");
        return err != null && err.contains("No checkpoint found");
    }

    /** putSafe 返回的"模块缺失"标记消息（IGNOREMODULEISNULL=false 且无 RESULT） */
    private static boolean isMissingModuleMarker(TLMsg r) {
        return r != null && r.containsParam(IGNOREMODULEISNULL)
                && !r.parseBoolean(IGNOREMODULEISNULL, true);
    }

    /** 删除会话：清 agent 内存上下文 + 删除 sessionManager 记录（DB/文件） */
    private TLMsg doDeleteSession(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, null);
        if (sessionId == null || sessionId.isEmpty()) return fail("sessionId 参数必填");
        String userId = resolveUid(msg);
        // 属主校验必须在任何副作用之前：旧实现先清 agent 内存上下文、再由 sessionManager
        // 做存在性/归属校验——跨用户传 sessionId 时删除虽被拒，内存上下文已被清掉
        TLMsg denyOwner = denyForeignSession(msg, sessionId, userId);
        if (denyOwner != null) return denyOwner;
        // 运行中会话不能删：在跑轮次会继续写会话行/文件把已删会话复活，且运行态因 busy 清不掉。
        // 2026-12-31 审计 M5：检查与删除中标记在 sessionGuardLock 内原子完成（与 /wf resume|approve
        // 的守卫登记互斥），关闭"检查通过 → 删除之间新起 /wf 恢复"的 TOCTOU。
        synchronized (sessionGuardLock) {
            java.util.concurrent.atomic.AtomicInteger cnt = workflowCommandSessions.get(sessionId);
            if (cnt != null && cnt.get() > 0) {
                return fail("会话正在恢复/执行工作流，请稍后再删除: " + sessionId);
            }
            deletingSessions.add(sessionId);
        }
        try {
            TLMsg runState = putSafe(targetAgent(msg), createMsg().setAction("getSessionRunState")
                    .setParam(AI_P_SESSIONID, sessionId));
            // 2026-12-30 审计：运行态查询失败/无响应不能当"没在跑"放行（fail-open）→ 拒绝删除。
            // 2026-12-31（低）：agent 模块未配置（putMsg 返回 IGNOREMODULEISNULL=false 标记消息）时
            // 没有可查询的运行态、也没有 agent 能跑会话 → 记 WARN 后放行；其余未知情况仍 fail-closed。
            boolean agentMissing = runState != null && runState.containsParam(IGNOREMODULEISNULL)
                    && !runState.parseBoolean(IGNOREMODULEISNULL, true);
            if (agentMissing) {
                putLog("deleteSession: agent 模块未配置，跳过运行态检查: " + sessionId, LogLevel.WARN);
            } else if (runState == null || !runState.parseBoolean(RESULT, false)) {
                putLog("deleteSession: 无法确认会话运行状态，拒绝删除: " + sessionId, LogLevel.WARN);
                return fail("无法确认会话运行状态，拒绝删除: " + sessionId);
            } else if (runState.getIntParam("running", 0) > 0) {
                return fail("会话正在运行中，请先停止后再删除: " + sessionId);
            }
            // 1. 删除会话记录（DB 版：ai_sessions + ai_session_rounds；文件版：对应文件）
            TLMsg result = putSafe(targetSessionManager(msg), createMsg()
                    .setAction("deleteSession")
                    .setParam("sessionId", sessionId)
                    .setParam("userId", userId));
            if (result != null && result.parseBoolean(RESULT, false)) {
                // 2. 确认删除成功后再清 agent 内存上下文（旧实现先清上下文、删除失败时白清）
                putSafe(targetAgent(msg), createMsg().setAction(AGENT_CLEARCONTEXT)
                        .setParam(AI_P_SESSIONID, sessionId));
                // 2b. 对话 Agent 架构：业务总控的派生会话 biz:<sid> 内存上下文/运行态同步清掉
                //     （持久化历史已由 sessionManager deleteSession 级联删除）
                String derivedDeleted = INTERNAL_SESSION_PREFIX + sessionId;
                clearAgentsContext(derivedDeleted);
                clearAgentsSessionRuntime(derivedDeleted);
                // 3. 广播所有 Agent 清理该会话的运行态 map。子 agent 与父共享 sid，各实例都留了一份
                //    cancelFlags/sessionTokenUsage/...；只在“彻底删用户”清会让普通删会话长期残留
                //    （会话数 × agent 数）。Agent 侧只清空闲会话，在跑返回 busy 不动。
                clearAgentsSessionRuntime(sessionId);
                return ok("会话已删除: " + sessionId);
            }
            return fail(result != null ? result.getStringParam("error", "删除失败") : "sessionManager 无响应");
        } finally {
            synchronized (sessionGuardLock) { deletingSessions.remove(sessionId); }
        }
    }

    /**
     * 删会话后通知所有已注册 Agent 清理该会话运行态。
     * Agent 侧只清空闲会话（在跑返回 busy）；Group/Workflow 无此动作，跳过。
     */
    @SuppressWarnings("unchecked")
    private void clearAgentsSessionRuntime(String sessionId) {
        TLMsg list = putMsgToRegistry(createMsg().setAction(REGISTRY_LIST));
        Object raw = list == null ? null : list.getParam(RESULT);
        if (!(raw instanceof java.util.List)) return;
        for (Object o : (java.util.List<?>) raw) {
            if (!(o instanceof Map)) continue;
            Object inst = ((Map<String, Object>) o).get(INSTANCE);
            if (!(inst instanceof TLAiAgent)) continue;
            try {
                putMsg((TLAiAgent) inst, createMsg()
                        .setAction(AGENT_CLEARSESSIONRUNTIME)
                        .setParam(AI_P_SESSIONID, sessionId));
            } catch (Exception e) {
                putLog("clearSessionRuntime failed: sessionId=" + sessionId + " " + e,
                        LogLevel.WARN);
            }
        }
    }

    /** 会话改名（手动）：转发 SessionManager setSessionTitle（onlyIfEmpty=false，覆盖已有标题） */
    private TLMsg doRenameSession(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, null);
        if (sessionId == null || sessionId.isEmpty()) return fail("sessionId 参数必填");
        String userId = resolveUid(msg);
        // 属主校验（2027-01-01 审计 M-02）：不能改他人会话的标题
        TLMsg denyOwner = denyForeignSession(msg, sessionId, userId);
        if (denyOwner != null) return denyOwner;
        String title = msg.getStringParam("title", "");
        title = title == null ? "" : title.trim();
        if (title.isEmpty()) return fail("title 参数必填");
        // 按码点截断（M-41）：substring(0,50) 按 UTF-16 码元会腰斩代理对
        if (title.codePointCount(0, title.length()) > 50)
            title = title.substring(0, title.offsetByCodePoints(0, 50));
        TLMsg result = putSafe(targetSessionManager(msg), createMsg()
                .setAction("setSessionTitle")
                .setParam("sessionId", sessionId)
                .setParam("userId", userId)
                .setParam("title", title)
                .setParam("onlyIfEmpty", false));
        if (result == null) return fail("sessionManager 无响应");
        if (!result.parseBoolean(RESULT, false)) return fail(result.getStringParam("error", "改名失败"));
        // 存储层契约：RESULT=true + updated；updated=false 表示会话不存在（title 未写入）
        if (!result.parseBoolean("updated", false)) {
            return fail(result.getStringParam("error", "会话不存在: " + sessionId));
        }
        return ok("已改名: " + title);
    }

    /** 置顶/取消置顶会话（webui 侧栏；存 sessionManager：DB 版 ai_sessions.pinned / 文件版 sidecar） */
    private TLMsg doPinSession(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, null);
        if (sessionId == null || sessionId.isEmpty()) return fail("sessionId 参数必填");
        String userId = resolveUid(msg);
        // 属主校验（M-02）：不能置顶/取消置顶他人会话
        TLMsg denyOwner = denyForeignSession(msg, sessionId, userId);
        if (denyOwner != null) return denyOwner;
        boolean pinned = msg.getBooleanParam("pinned", true);
        TLMsg result = putSafe(targetSessionManager(msg), createMsg()
                .setAction("setSessionPinned")
                .setParam("sessionId", sessionId)
                .setParam("userId", userId)
                .setParam("pinned", pinned));
        if (result == null) return fail("sessionManager 无响应");
        if (!result.parseBoolean(RESULT, false)) return fail(result.getStringParam("error", "置顶失败"));
        if (!result.parseBoolean("updated", false)) return fail("会话不存在: " + sessionId);
        return ok(pinned ? "已置顶" : "已取消置顶");
    }

    /** 清除会话上下文 */
    private TLMsg doClearContext(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        String userId = resolveUid(msg);
        // 属主校验（与其他会话写路径同口径）：不能清他人的内存上下文
        TLMsg denyOwner = denyForeignSession(msg, sessionId, userId);
        if (denyOwner != null) return denyOwner;
        TLMsg r = putSafe(targetAgent(msg), createMsg().setAction(AGENT_CLEARCONTEXT)
                .setParam(AI_P_SESSIONID, sessionId));
        // M-14：不再无条件成功——Agent 无响应/模块缺失/返回失败如实报错
        if (r == null) return fail("Agent 无响应，上下文未清除");
        if (isMissingModuleMarker(r)) return fail("Agent 未注册，上下文未清除");
        if (r.containsParam(RESULT) && !r.parseBoolean(RESULT, false))
            return fail(r.getStringParam("error", "清除上下文失败"));
        // 对话 Agent 架构：业务总控（aiagent_master）在隔离派生会话 biz:<sid> 中运行——
        // ① 清其内存上下文（广播所有 Agent 的 biz:<sid>）；② 删派生会话持久历史，否则下一轮
        //    loadDerivedSessionHistory 会把旧历史自动加载回来，/clear 形同虚设。
        String derived = INTERNAL_SESSION_PREFIX + sessionId;
        clearAgentsContext(derived);
        try {
            TLMsg dr = putSafe(targetSessionManager(msg), createMsg()
                    .setAction("deleteDerivedSession")
                    .setParam("sessionId", sessionId)
                    .setParam("userId", userId));
            if (dr != null && !dr.parseBoolean(RESULT, true))
                putLog("clearContext: 清派生会话持久历史失败: " + dr.getStringParam("error", ""),
                        LogLevel.WARN);
        } catch (Exception e) {
            putLog("clearContext: 清派生会话持久历史异常: " + e, LogLevel.WARN);
        }
        return ok("上下文已清除");
    }

    /**
     * 广播所有已注册 Agent 清除指定会话的内存上下文（如派生业务会话 biz:&lt;sid&gt;；
     * 各 Agent 私有上下文模块按 sessionId 存，不广播会残留旧对话）。异常/无注册表静默跳过。
     */
    @SuppressWarnings("unchecked")
    private void clearAgentsContext(String sessionId) {
        TLMsg list = putMsgToRegistry(createMsg().setAction(REGISTRY_LIST));
        Object raw = list == null ? null : list.getParam(RESULT);
        if (!(raw instanceof java.util.List)) return;
        for (Object o : (java.util.List<?>) raw) {
            if (!(o instanceof Map)) continue;
            Object inst = ((Map<String, Object>) o).get(INSTANCE);
            if (!(inst instanceof TLAiAgent)) continue;
            try {
                TLMsg m = createMsg().setAction(AGENT_CLEARCONTEXT)
                        .setParam(AI_P_SESSIONID, sessionId);
                m.setWaitFlag(true);   // 同步清完再返回（/clear 后立即下一轮不能读到旧上下文）
                putMsg((TLAiAgent) inst, m);
            } catch (Exception e) {
                putLog("clearContext broadcast failed: sessionId=" + sessionId + " " + e,
                        LogLevel.WARN);
            }
        }
    }

    /** 切换会话（返回新 sessionId 给 UI 自己维护） */
    private TLMsg doSwitchSession(Object fromWho, TLMsg msg) {
        String newSessionId = msg.getStringParam(AI_P_SESSIONID, null);
        if (newSessionId == null || newSessionId.isEmpty()) return fail("sessionId 参数必填");
        String uid = resolveUid(msg);
        // 属主校验（M-03）：切他人会话直接拒绝；存在性探测按调用方 uid 收敛
        TLMsg denyOwner = denyForeignSession(msg, newSessionId, uid);
        if (denyOwner != null) return denyOwner;
        // 存在性提示：查 SessionManager 会话元数据（轻量），防止误切到已存在会话造成混写
        boolean exists = false;
        try {
            TLMsg list = putSafe(targetSessionManager(msg), createMsg()
                    .setAction("listSessions")
                    .setParam("userId", uid.isEmpty() ? null : uid));
            if (list != null && list.parseBoolean(RESULT, false)) {
                java.util.List<?> sessions = list.getListParam("sessions", java.util.List.of());
                for (Object s : sessions) {
                    if (s instanceof java.util.Map
                            && newSessionId.equals(((java.util.Map<?, ?>) s).get("sessionId"))) {
                        exists = true;
                        break;
                    }
                }
            }
        } catch (Exception e) {
            putLog("switchSession 会话存在性查询失败: " + e, LogLevel.WARN);
        }
        String hint = exists
                ? "会话已切换: " + newSessionId
                    + "（该会话已有历史记录，但 /session 不加载历史；如需接着聊请用 /continue "
                    + newSessionId + "）"
                : "会话已切换: " + newSessionId + "（新会话）";
        return ok(hint, newSessionId);
    }

    // ======================== 审批 ========================

    private TLMsg doApprove(Object fromWho, TLMsg msg) {
        String subAction = msg.getStringParam("subAction", msg.getStringParam("action2", null));
        String approvalId = msg.getStringParam("approvalId", msg.getStringParam("id", null));

        if (subAction == null || approvalId == null) {
            return fail("缺少参数: subAction(approve/reject), approvalId");
        }
        // 审批决策必须携带调用方身份：gate 侧会与审批请求的 userId 比对，防止拿到他人
        // approvalId 的登录用户代批/代拒/改写参数（纵深防御；无身份拒绝）
        String actor = resolveUid(msg);
        if (actor == null || actor.isEmpty())
            return fail("缺少用户身份，无法审批");

        if ("approve".equals(subAction)) {
            TLMsg approveMsg = createMsg().setAction(APPROVAL_APPROVE)
                    .setParam("approvalId", approvalId)
                    .setSystemParam("userId", actor);
            if (msg.containsParam("approvalModifiedArguments")) {
                approveMsg.setParam("approvalModifiedArguments", msg.getParam("approvalModifiedArguments"));
            }
            // 授权范围透传（once/round/session）；缺省不传=gate 侧按 once 处理。
            // 空串必须按缺省处理：gate 把未知 scope 硬报错，传 "" 会让一次正常批准失败
            String scope = msg.getStringParam(AI_P_APPROVAL_SCOPE, "once");
            if (scope != null && !scope.isEmpty() && !"once".equals(scope))
                approveMsg.setParam(AI_P_APPROVAL_SCOPE, scope);
            approveMsg.setSystemParam(IGNOREMODULEISNULL, true);
            // 核 gate 返回值：非 once+改参数 / 未知 scope / round 无轮次 / not found / already decided
            // 都会 RESULT=false+error——透传，不能吞掉谎报"已批准"（本次审批 8b 修复）
            TLMsg r = putToApproval(approveMsg);
            if (r == null || !r.parseBoolean(RESULT, false)) {
                // approvalEnded（not found / already decided）：透传给 webui，让弹框自愈关闭
                TLMsg f = fail("批准失败: " + (r != null ? r.getStringParam("error", "未知错误") : "无响应"));
                if (r != null && r.parseBoolean("approvalEnded", false)) f.setParam("approvalEnded", true);
                return f;
            }
            // 断点审批（deferred）：回带 deferred + 人类会话 id，前端据此自动续跑原会话；
            // 嵌套业务会话审批（sessionId=biz:<sid>）以 rootSessionId 作为人类续跑入口
            TLMsg okMsg = ok("已批准: " + approvalId);
            if (r.parseBoolean(AI_P_APPROVAL_DEFERRED, false)) {
                okMsg.setParam(AI_P_APPROVAL_DEFERRED, true);
                String rootSid = r.getStringParam("rootSessionId", "");
                okMsg.setParam("rootSessionId", rootSid);
                okMsg.setParam("sessionId", rootSid.isEmpty()
                        ? r.getStringParam("sessionId", "") : rootSid);
            }
            return okMsg;
        } else if ("reject".equals(subAction)) {
            String reason = msg.getStringParam("reason", msg.getStringParam("approvalRejectReason", "用户拒绝"));
            TLMsg rejectMsg = createMsg().setAction(APPROVAL_REJECT)
                    .setParam("approvalId", approvalId)
                    .setParam("approvalRejectReason", reason)
                    .setSystemParam("userId", actor);
            rejectMsg.setSystemParam(IGNOREMODULEISNULL, true);
            TLMsg r = putToApproval(rejectMsg);
            if (r == null || !r.parseBoolean(RESULT, false)) {
                TLMsg f = fail("拒绝失败: " + (r != null ? r.getStringParam("error", "未知错误") : "无响应"));
                if (r != null && r.parseBoolean("approvalEnded", false)) f.setParam("approvalEnded", true);
                return f;
            }
            // 拒绝同样回带（与批准分支同口径）：前端拒绝后也可自动续跑原会话
            TLMsg okMsg = ok("已拒绝: " + approvalId + " (" + reason + ")");
            if (r.parseBoolean(AI_P_APPROVAL_DEFERRED, false)) {
                okMsg.setParam(AI_P_APPROVAL_DEFERRED, true);
                String rootSid = r.getStringParam("rootSessionId", "");
                okMsg.setParam("rootSessionId", rootSid);
                okMsg.setParam("sessionId", rootSid.isEmpty()
                        ? r.getStringParam("sessionId", "") : rootSid);
                // 嵌套审批被拒：主控派生会话里残留的 pending_approval 开态轮清理掉
                discardDerivedPendingRound(r.getStringParam("sessionId", ""), actor, msg);
            }
            return okMsg;
        } else {
            return fail("未知审批子操作: " + subAction + "，可用: approve, reject");
        }
    }

    /** 嵌套审批被拒/放弃：清理审批记录所属派生业务会话（biz:<sid>）残留的 pending_approval 开态轮。 */
    private void discardDerivedPendingRound(String approvalSid, String userId, TLMsg reqMsg) {
        if (approvalSid == null || !TLAiAgentParamString.isInternalSessionId(approvalSid)) return;
        try {
            String sm = targetSessionManager(reqMsg);
            if (sm == null || sm.isEmpty()) return;
            TLMsg d = createMsg().setAction("discardOpenRound")
                    .setParam("sessionId", approvalSid)
                    .setParam("userId", userId == null ? "" : userId)
                    .setParam("state", SESSION_STATE_PENDING_APPROVAL);
            d.setSystemParam(IGNOREMODULEISNULL, true);
            putSafe(sm, d);
        } catch (Exception ignored) { }
    }

    /**
     * 放弃该操作（断点弹框入口）：撤销该会话的待批审批（不记拒绝记忆）+ 丢弃 pending_approval 断点。
     * approvalId 缺省时按 sessionId 从 gate 的未决清单补齐（前端断点弹框只有 sessionId）。
     */
    private TLMsg doAbandonApproval(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam("sessionId", "");
        String approvalId = msg.getStringParam("approvalId", "");
        if (sessionId.isEmpty() && approvalId.isEmpty()) {
            return fail("缺少参数: sessionId 或 approvalId");
        }
        String ownErr = checkSessionOwnership(msg, sessionId);
        if (ownErr != null) return fail(ownErr);
        // M-01：只传 approvalId 时 sessionId 为空、属主校验形同虚设——必须有调用方身份，
        // 真实归属由 gate 的 rejectIfActorMismatch 复核
        if (sessionId.isEmpty()) {
            String caller = resolveUid(msg);
            if (caller == null || caller.isEmpty())
                return fail("缺少用户身份，无法放弃审批");
        }

        List<String> ids = new ArrayList<>();
        java.util.LinkedHashSet<String> derivedSessions = new java.util.LinkedHashSet<>();
        if (!approvalId.isEmpty()) {
            ids.add(approvalId);
        } else {
            TLMsg q = createMsg().setAction(APPROVAL_PENDINGLIST);
            q.setSystemParam(IGNOREMODULEISNULL, true);
            TLMsg r = putToApproval(q);
            Object listObj = r != null ? r.getParam("pendingList") : null;
            if (listObj instanceof List) {
                for (Object o : (List<?>) listObj) {
                    if (!(o instanceof Map)) continue;
                    Map<?, ?> m = (Map<?, ?>) o;
                    if (sessionId.equals(String.valueOf(m.get("sessionId")))
                            || sessionId.equals(String.valueOf(m.get("rootSessionId")))) {
                        ids.add(String.valueOf(m.get("approvalId")));
                        String ms = String.valueOf(m.get("sessionId"));
                        if (TLAiAgentParamString.isInternalSessionId(ms)) derivedSessions.add(ms);
                    }
                }
            }
        }
        int abandoned = 0;
        String actor = resolveUid(msg);
        for (String id : ids) {
            TLMsg ab = createMsg().setAction(APPROVAL_ABANDON).setParam(AI_P_APPROVAL_ID, id);
            if (actor != null && !actor.isEmpty()) ab.setSystemParam("userId", actor);
            ab.setSystemParam(IGNOREMODULEISNULL, true);
            TLMsg r = putToApproval(ab);
            if (r != null && r.parseBoolean(RESULT, false)) abandoned++;
        }
        // 嵌套审批被放弃：清理派生业务会话（biz:<sid>）残留的 pending_approval 开态轮
        for (String ds : derivedSessions) discardDerivedPendingRound(ds, actor, msg);
        // 丢弃断点（把该会话的 pending_approval 轮改为 completed；按 state 限定，
        // 待批若已被别处解决则不误丢其后更新的普通 checkpoint）
        // 断点丢弃失败（会话已继续/落盘失败）不得被当成功——前端需要知道卡片还在
        boolean checkpointDiscarded = true;
        String checkpointError = "";
        String discardUserId = resolveUid(msg);
        String discardRoundId = sessionId.isEmpty() ? ""
                : findOpenRoundId(msg, sessionId, discardUserId);
        java.util.List<java.util.Map<String, Object>> discardRuns =
                discardRoundId.isEmpty() ? null : probeWorkflowRuns(discardUserId, discardRoundId);
        if (!sessionId.isEmpty()) {
            TLMsg d = createMsg().setAction("discardOpenRound")
                    .setParam("sessionId", sessionId)
                    .setParam("userId", discardUserId)
                    .setParam("state", "pending_approval");
            if (!discardRoundId.isEmpty()) d.setParam("expectedRoundId", discardRoundId);
            d.setSystemParam(IGNOREMODULEISNULL, true);
            TLMsg dr = putSafe(targetSessionManager(msg), d);
            if (dr == null) {
                // 无响应不能当成功：前端会据此关闭待批卡片，而断点其实还在
                checkpointDiscarded = false;
                checkpointError = "sessionManager 无响应";
            } else if (!dr.parseBoolean(RESULT, false)) {
                checkpointDiscarded = false;
                checkpointError = dr.getStringParam("error", "");
            }
        }
        TLMsg okMsg = ok("已放弃该操作" + (abandoned > 0 ? "（撤销 " + abandoned + " 条待批审批）" : ""));
        okMsg.setParam("checkpointDiscarded", checkpointDiscarded);
        if (!checkpointDiscarded) okMsg.setParam("checkpointError", checkpointError);
        if (checkpointDiscarded) {
            // 丢弃联动：本轮关联的可恢复工作流 run 一并放弃
            String abortErr = abortRunsAfterDiscard(discardUserId, discardRuns);
            if (!abortErr.isEmpty()) okMsg.setParam("workflowAbortError", abortErr);
        }
        return okMsg;
    }

    /** 丢弃普通 checkpoint 断点（非待批）：把开态断点轮改为 completed，保留会话历史 */
    private TLMsg doDiscardCheckpoint(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam("sessionId", "");
        if (sessionId.isEmpty()) return fail("缺少参数: sessionId");
        String ownErr = checkSessionOwnership(msg, sessionId);
        if (ownErr != null) return fail(ownErr);
        String userId = resolveUid(msg);
        // 丢弃联动：先锁定开态轮并探测本轮可恢复的工作流 run（目标轮随 expectedRoundId 锁定）
        String roundId = findOpenRoundId(msg, sessionId, userId);
        java.util.List<java.util.Map<String, Object>> wfRuns =
                roundId.isEmpty() ? null : probeWorkflowRuns(userId, roundId);
        TLMsg d = createMsg().setAction("discardOpenRound")
                .setParam("sessionId", sessionId)
                .setParam("userId", userId)
                .setParam("state", "checkpoint");
        if (!roundId.isEmpty()) d.setParam("expectedRoundId", roundId);
        d.setSystemParam(IGNOREMODULEISNULL, true);
        TLMsg dr = putSafe(targetSessionManager(msg), d);
        boolean discarded = dr != null && dr.parseBoolean(RESULT, false);
        TLMsg out = discarded
                ? ok("已丢弃断点，可继续对话")
                : fail("丢弃断点失败: " + (dr == null ? "sessionManager 无响应" : dr.getStringParam("error", "")));
        out.setParam("checkpointDiscarded", discarded);
        if (!discarded) out.setParam("checkpointError",
                dr == null ? "sessionManager 无响应" : dr.getStringParam("error", ""));
        if (discarded) {
            String abortErr = abortRunsAfterDiscard(userId, wfRuns);
            if (!abortErr.isEmpty()) out.setParam("workflowAbortError", abortErr);
        }
        return out;
    }

    /**
     * 会话 ID：身份字段只信 systemArgs（防 args 伪造），systemArgs 缺/空时回落 args
     * （兼容控制台与内部调用：它们只把身份放 args）。
     */
    private String resolveSid(TLMsg msg) {
        Object sp = msg.getSystemParam(AI_P_SESSIONID, null);
        String sid = sp == null ? "" : String.valueOf(sp);
        if (!sid.isEmpty() && !"null".equals(sid)) return sid;
        String a = msg.getStringParam(AI_P_SESSIONID, null);
        return a == null || "null".equals(a) ? "" : a;
    }

    /**
     * 调用方 uid：systemArgs 优先（webui 命令通道由登录态无条件覆盖进 systemArgs，客户端
     * params 无入口），缺/空时回落 args（控制台/内部调用通道约定）。与 setApprovalActor 同口径。
     */
    private String resolveUid(TLMsg msg) {
        Object up = msg.getSystemParam(AI_P_USERID, null);
        String uid = up == null ? "" : String.valueOf(up);
        if (!uid.isEmpty() && !"null".equals(uid)) return uid;
        String a = msg.getStringParam(AI_P_USERID, null);
        return a == null || "null".equals(a) ? "" : a;
    }

    /**
     * 调用方是否管理员（用户模块 isAdmin 动作；用于管理员级动作的服务层权限门，与 webui
     * GLOBAL_ADMIN_ACTIONS 的登录态判定双重防护）。
     * <ul>
     *   <li>身份取 {@link #resolveUid}（systemArgs 优先）；uid 为空 = 本地/控制台内部调用
     *       （webui 命令通道登录用户必带 systemArgs userId）→ 视为可信；</li>
     *   <li>uid 非空：userModule 未配置 / 模块缺失 / 查询失败 / admin=false 一律 false（fail-closed）。</li>
     * </ul>
     */
    protected boolean isAdminCaller(TLMsg msg) {
        String uid = resolveUid(msg);
        if (uid == null || uid.isEmpty()) return true;
        if (userModuleName == null || userModuleName.isEmpty()) return false;
        try {
            TLMsg q = putSafe(userModuleName, createMsg().setAction("isAdmin").setParam("userId", uid));
            if (q == null) return false;
            if (q.containsParam(IGNOREMODULEISNULL) && !q.parseBoolean(IGNOREMODULEISNULL, true)) return false;
            return q.parseBoolean("admin", false);
        } catch (Exception e) {
            putLog("isAdmin 查询失败: " + e, LogLevel.WARN);
            return false;
        }
    }

    /** 审批授权管理消息带调用方身份（systemArgs 优先；审批模块据此按 userId 归属过滤/撤销授权，2026-12-31 审计 M11） */
    private static void setApprovalActor(TLMsg f, TLMsg src) {
        if (f == null || src == null) return;
        Object a = src.getSystemParam(AI_P_USERID, null);
        if (a == null) a = src.getParam(AI_P_USERID);
        if (a == null) return;
        String s = String.valueOf(a);
        if (!s.isEmpty() && !"null".equals(s)) f.setSystemParam(AI_P_USERID, s);
    }

    /** 授权行是否属于调用方：先按持久属主判定（覆盖同名下划线碰撞），再按 webchat_ 前缀；其他前缀（控制台/测试）放行 */
    private boolean grantRowVisibleTo(TLMsg msg, String uid, String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return true;
        if (denyForeignSession(msg, sessionId, uid) != null) return false;
        if (!sessionId.startsWith("webchat_")) return true;
        return uid != null && !uid.isEmpty() && sessionId.startsWith("webchat_" + uid + "_");
    }

    /**
     * 目标会话归属校验（第二道防线，同 doCreateBackgroundTask 的 webchat_ 规则）：
     * /permissions、/auto 是写路径，webui /api/command 只覆盖 userId 不动 sessionId，
     * 客户端可指定任意会话 ID 操作他人授权——webchat_ 前缀会话必须属于调用方。
     * 返回 null=通过，否则为拒绝原因。
     *
     * 已知限制（残留风险，均源于 webchat_ 命名约定本身，非本方法引入；webui 侧
     * ensureSessionOwner / doCreateBackgroundTask 使用同款前缀判据）：
     * 1) uid 前缀碰撞：uid 表同时存在 alice 与 alice_2 时，"webchat_alice_2_x" 会被 uid=alice 误放行；
     * 2) 非 webchat_ 前缀的自定义会话名一律放行（webui 允许顶栏手输会话名）；
     * 3) task_* 执行会话直接放行，而 gate 侧会把它归一化到父会话，等价于操作父会话授权。
     * 根治方向：归属改查 webui 的 sessionOwner 注册表（消息查询）而非解析名字。
     */
    private String checkSessionOwnership(TLMsg msg, String sessionId) {
        String uid = resolveUid(msg);
        if (sessionId == null || sessionId.isEmpty()) return null;
        // 先做持久属主校验（denyForeignSession）：已知会话按 sessionManager 属主精确判定，
        // 修复 uid 前缀碰撞（alice vs alice_2 都能匹配 webchat_alice_）；其余按前缀规则兜底
        TLMsg deny = denyForeignSession(msg, sessionId, uid);
        if (deny != null) return deny.getStringParam("error", "会话不属于当前用户");
        if (sessionId.startsWith("webchat_")
                && (uid == null || uid.isEmpty() || !sessionId.startsWith("webchat_" + uid + "_"))) {
            return "会话不属于当前用户";
        }
        return null;
    }

    /** /permissions：list | -a | revoke | grant | clear —— 纯转发 approvalGate */
    @SuppressWarnings("unchecked")
    private TLMsg doPermissions(Object fromWho, TLMsg msg) {
        String sub = msg.getStringParam("sub", "list");
        String sid = resolveSid(msg);
        String ruleId = msg.getStringParam("ruleId", "");
        String operation = msg.getStringParam("operation", "");
        boolean all = msg.parseBoolean("all", false);
        TLMsg f;
        switch (sub) {
            case "list": {
                f = createMsg().setAction(APPROVAL_GRANTS);
                // 注意：不带 -a 且 sid 为空时必须【省略】sessionId 参数（不能传空串——
                // gate 侧对"显式空串/非字符串"是硬报错，防 fail-open 列全部）
                if (!all && !sid.isEmpty()) {
                    // 显式指名会话：先做归属校验（与 revoke/grant/clear 对称），
                    // 不让下方"行过滤"成为唯一屏障
                    String deny = checkSessionOwnership(msg, sid);
                    if (deny != null) return fail(deny);
                    f.setParam("sessionId", sid);
                }
                setApprovalActor(f, msg);
                f.setSystemParam(IGNOREMODULEISNULL, true);
                TLMsg r = putToApproval(f);
                if (r == null || !r.parseBoolean(RESULT, false)) {
                    return fail("查询授权失败: " + (r != null ? r.getStringParam("error", "未知错误") : "无响应"));
                }
                // 无会话过滤（list/-a）会列出全部会话的授权：按调用方 uid 过滤 webchat_ 行，
                // 防越权看到/管理他人授权（控制台会话非 webchat_ 前缀，照常放行）
                String uid = resolveUid(msg);
                List<Map<String, Object>> rows = new ArrayList<>();
                List<?> grants = r.getListParam("grants", new ArrayList<>());
                for (Object o : grants) {
                    if (!(o instanceof Map)) continue;
                    Map<String, Object> g = (Map<String, Object>) o;
                    if (!grantRowVisibleTo(msg, uid, String.valueOf(g.get("sessionId")))) continue;
                    rows.add(g);
                }
                return ok(rows.isEmpty() ? "当前无授权" : "授权 " + rows.size() + " 条", rows);
            }
            case "revoke": {
                // H-21：与 clear 对齐强制 sid 非空（空 sid 时 checkSessionOwnership 直接通过，
                // 授权落点不可控）
                if (sid.isEmpty()) return fail("revoke 需要 sessionId");
                String deny = checkSessionOwnership(msg, sid);
                if (deny != null) return fail(deny);
                f = createMsg().setAction(APPROVAL_REVOKE).setParam("sessionId", sid).setParam("all", all);
                if (!ruleId.isEmpty()) f.setParam("ruleId", ruleId);
                if (!operation.isEmpty()) f.setParam("operation", operation);
                setApprovalActor(f, msg);
                f.setSystemParam(IGNOREMODULEISNULL, true);
                TLMsg r = putToApproval(f);
                if (r == null || !r.parseBoolean(RESULT, false)) {
                    return fail("撤销失败: " + (r != null ? r.getStringParam("error", "未知错误") : "无响应"));
                }
                return ok("已撤销 " + r.getIntParam("removed", 0) + " 条授权");
            }
            case "grant": {
                if (ruleId.isEmpty()) return fail("grant 需要 ruleId（如 /permissions grant file_operation:delete）");
                if (sid.isEmpty()) return fail("grant 需要 sessionId");   // H-21：与 clear 对齐
                String deny = checkSessionOwnership(msg, sid);
                if (deny != null) return fail(deny);
                f = createMsg().setAction(APPROVAL_GRANT).setParam("sessionId", sid).setParam("ruleId", ruleId);
                if (!operation.isEmpty()) f.setParam("operation", operation);
                // 授权归属用户：带 userId 时 gate 只让同用户请求命中（防同会话跨用户串台）
                String grantUid = resolveUid(msg);
                if (grantUid != null && !grantUid.isEmpty()) f.setSystemParam(AI_P_USERID, grantUid);
                f.setSystemParam(IGNOREMODULEISNULL, true);
                TLMsg r = putToApproval(f);
                if (r == null || !r.parseBoolean(RESULT, false)) {
                    return fail("预授权失败: " + (r != null ? r.getStringParam("error", "未知错误") : "无响应"));
                }
                return ok("已预授权: " + ruleId + (operation.isEmpty() ? "（全部操作）" : ":" + operation));
            }
            case "clear": {
                if (all) return fail("暂不支持跨会话清空，请指定单个会话（clear 不带 -a）");
                if (sid.isEmpty()) return fail("clear 需要 sessionId");
                String deny = checkSessionOwnership(msg, sid);
                if (deny != null) return fail(deny);
                f = createMsg().setAction(APPROVAL_REVOKE).setParam("sessionId", sid).setParam("all", true);
                setApprovalActor(f, msg);
                f.setSystemParam(IGNOREMODULEISNULL, true);
                TLMsg r = putToApproval(f);
                if (r == null || !r.parseBoolean(RESULT, false)) {
                    return fail("清空失败: " + (r != null ? r.getStringParam("error", "未知错误") : "无响应"));
                }
                return ok("已清空 " + r.getIntParam("removed", 0) + " 条授权");
            }
            default:
                return fail("未知子命令: " + sub + "（可用: list、-a、revoke、grant、clear）");
        }
    }

    /** /auto：on|off|status —— 自动运行 = 本会话通配授权（ruleId="*"） */
    @SuppressWarnings("unchecked")
    private TLMsg doAuto(Object fromWho, TLMsg msg) {
        String sub = msg.getStringParam("sub", "status");
        String sid = resolveSid(msg);
        if (sid.isEmpty()) return fail("缺少 sessionId");
        // 写路径归属校验（同 doPermissions，webchat_ 前缀会话必须属于调用方）
        String deny = checkSessionOwnership(msg, sid);
        if (deny != null) return fail(deny);
        if ("on".equals(sub) || "off".equals(sub)) {
            TLMsg f = "on".equals(sub)
                    ? createMsg().setAction(APPROVAL_GRANT).setParam("sessionId", sid)
                            .setParam("ruleId", "*").setParam("operation", "*")
                    : createMsg().setAction(APPROVAL_REVOKE).setParam("sessionId", sid)
                            .setParam("ruleId", "*");
            if ("on".equals(sub)) {
                String grantUid = resolveUid(msg);
                if (grantUid != null && !grantUid.isEmpty()) f.setSystemParam(AI_P_USERID, grantUid);
            }
            setApprovalActor(f, msg);
            f.setSystemParam(IGNOREMODULEISNULL, true);
            TLMsg r = putToApproval(f);
            if (r == null || !r.parseBoolean(RESULT, false)) {
                return fail("自动运行切换失败: " + (r != null ? r.getStringParam("error", "未知错误") : "无响应"));
            }
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("on", "on".equals(sub));
            return ok("on".equals(sub) ? "[自动运行] 已开启（本会话工具免审批）" : "[自动运行] 已关闭", d);
        }
        if (!"status".equals(sub)) {
            return fail("未知子命令: " + sub + "（可用: on、off、status）");
        }
        // status：查该会话通配授权是否存在
        TLMsg f = createMsg().setAction(APPROVAL_GRANTS).setParam("sessionId", sid);
        setApprovalActor(f, msg);
        f.setSystemParam(IGNOREMODULEISNULL, true);
        TLMsg r = putToApproval(f);
        if (r == null || !r.parseBoolean(RESULT, false)) {
            return fail("查询自动运行状态失败: " + (r != null ? r.getStringParam("error", "未知错误") : "无响应"));
        }
        boolean on = false;
        List<?> grants = r.getListParam("grants", new ArrayList<>());
        for (Object o : grants) {
            if (!(o instanceof Map)) continue;
            Map<?, ?> g = (Map<?, ?>) o;
            // 自动运行只认 ruleId="*" 且 operation="*" 的通配授权——findGrant 也要求
            // operation 匹配，仅凭 ruleId=* 会把"永不命中的存量授权"误显示为开启。
            if ("*".equals(String.valueOf(g.get("ruleId")))
                    && "*".equals(String.valueOf(g.get("operation")))) {
                on = true;
                break;
            }
        }
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("on", on);
        return ok(on ? "[自动运行] 开" : "[自动运行] 关", d);
    }

    // ======================== 评测 ========================

    private TLMsg doEval(Object fromWho, TLMsg msg) {
        // M-32：评测是管理员/诊断动作（可触发全量评测与写用例文件）；webui 普通登录用户被拒，
        // 本地/控制台无身份调用放行
        if (!isAdminCaller(msg)) return fail("需要管理员权限");
        String subAction = msg.getStringParam("subAction", msg.getStringParam("action2", null));
        if (subAction == null) {
            return fail("缺少参数: subAction (suite/list/quick/run/cascade/gen)");
        }

        TLMsg result;
        switch (subAction) {
            case "suite":
                result = putOptional("evals", createMsg().setAction("runEvalSuite"));
                break;
            case "list": {
                // 单独走一条分支：list 的返回是"用例清单"（数组），不能和 suite 一样塞进
                // ok(..., Map) —— 前端拿到的 data 是对象时 (data||[]).map 会直接抛错
                TLMsg listResult = putOptional("evals", createMsg().setAction("listEvalCases"));
                if (listResult == null) return fail("evals 模块未注册（需在配置中声明 evals）");
                if (!listResult.parseBoolean(RESULT, false)) {
                    return fail("列出用例失败: " + listResult.getStringParam("error", "未知错误"));
                }
                List<String> caseList = listResult.getListParam("caseList", java.util.List.of());
                return ok("可用评测用例 (" + caseList.size() + " 条)", caseList);
            }
            case "quick":
                result = putOptional("evals", createMsg().setAction("runQuickEval"));
                break;
            case "run": {
                String caseId = msg.getStringParam("caseId", msg.getStringParam("id", null));
                if (caseId == null) return fail("run 需要 caseId 参数");
                result = putOptional("evals", createMsg().setAction("runEvalByName")
                        .setParam("caseId", caseId));
                break;
            }
            case "cascade": {
                String rootAgent = msg.getStringParam("rootAgent", msg.getStringParam("agent", null));
                TLMsg cascadeMsg = createMsg().setAction("runEvalCascade");
                if (rootAgent != null && !rootAgent.isEmpty()) cascadeMsg.setParam("rootAgent", rootAgent);
                result = putOptional("evals", cascadeMsg);
                break;
            }
            case "gen": {
                String agent = msg.getStringParam("agent", msg.getStringParam("targetAgent", ""));
                if (agent.isEmpty()) return fail("gen 需要 agent 参数（要评测哪个 agent）");
                TLMsg genMsg = createMsg().setAction("generateCases")
                        .setParam("agent", agent)
                        .setParam("requirement", msg.getStringParam("requirement", ""));
                genMsg.setSystemParam(IGNOREMODULEISNULL, true);
                TLMsg genResult = putMsg("evalCaseGenerator", genMsg);
                if (genResult == null || !genResult.parseBoolean(RESULT, false)) {
                    String err = genResult != null ? genResult.getStringParam("error", "未知错误") : "无响应";
                    return fail("生成用例失败: " + err);
                }
                int gPassed = genResult.getIntParam("passed", 0);
                int gFailed = genResult.getIntParam("failed", 0);
                Map<String, Object> gdata = new HashMap<>();
                gdata.put("caseFile", genResult.getStringParam("caseFile", ""));
                gdata.put("caseCount", genResult.getIntParam("caseCount", 0));
                gdata.put("analysis", genResult.getStringParam("analysis", ""));
                gdata.put("dropped", genResult.getParam("dropped"));
                gdata.put("passed", gPassed);
                gdata.put("failed", gFailed);
                gdata.put("total", gPassed + gFailed);
                gdata.put("passRate", genResult.getDoubleParam("passRate", 0.0));
                gdata.put("reportPath", genResult.getStringParam("evalReportPath", ""));
                return ok("已生成 " + gdata.get("caseCount") + " 条用例（" + gdata.get("caseFile")
                        + "），跑完 " + gPassed + "/" + (gPassed + gFailed) + " 通过", gdata);
            }
            default:
                return fail("未知评测子操作: " + subAction + "，可用: suite, list, quick, run, cascade, gen");
        }

        if (result == null) return fail("evals 模块未注册或无响应（需在配置中声明 evals）");

        Map<String, Object> data = reportData(result);
        data.put("passed", result.getIntParam("passed", 0));
        data.put("failed", result.getIntParam("failed", 0));
        data.put("total", result.getIntParam("total", 0));
        data.put("passRate", result.getDoubleParam("passRate", 0.0));

        if (result.parseBoolean(RESULT, false)) {
            return ok("评测完成: " + data.get("passed") + "/" + data.get("total") + " 通过", data);
        }
        // 单用例失败会走这里：报告正文照样带上，否则就只剩一个干巴巴的错误字符串
        return fail("评测失败: " + result.getStringParam("error", "未知错误"), data);
    }

    // ======================== 单元测试 ========================

    /** /test 命令：无参=全部，list=列出用例，<用例名>=单个场景。转发给 agentTestModule */
    private TLMsg doTest(Object fromWho, TLMsg msg) {
        // 单元测试入口同属管理员/诊断动作（M-32 同族）
        if (!isAdminCaller(msg)) return fail("需要管理员权限");
        String caseName = msg.getStringParam("caseName", null);

        // /test list → 列出可用用例
        if ("list".equalsIgnoreCase(caseName)) {
            TLMsg result = putOptional("agentTestModule", createMsg().setAction("listTestCases"));
            if (result == null) return fail("agentTestModule 模块未注册（需在配置中声明 agentTestModule）");
            if (!result.parseBoolean(RESULT, false)) {
                return fail("列出用例失败: " + result.getStringParam("error", "未知错误"));
            }
            List<String> cases = result.getListParam("cases", java.util.List.of());
            return ok("可用测试用例 (" + cases.size() + " 个)", cases);
        }

        // 无参数 / agent / all → 运行全部；否则运行单个用例
        TLMsg testMsg = createMsg();
        if (caseName == null || caseName.isEmpty()
                || "all".equalsIgnoreCase(caseName) || "agent".equalsIgnoreCase(caseName)) {
            testMsg.setAction("runAllTests");
        } else {
            testMsg.setAction("runSingleTest").setParam("caseName", caseName);
        }
        TLMsg result = putOptional("agentTestModule", testMsg);
        if (result == null) return fail("agentTestModule 模块未注册（需在配置中声明 agentTestModule）");

        int passed = result.getIntParam("passed", 0);
        int failed = result.getIntParam("failed", 0);
        // 跳过单列：分母只算跑了的，跳过的用例既不算通过也不算失败
        int skipped = result.getIntParam("skipped", 0);
        List<String> skippedCases = result.getListParam("skippedCases", java.util.List.of());
        Map<String, Object> data = reportData(result);
        data.put("passed", passed);
        data.put("failed", failed);
        data.put("total", passed + failed);
        data.put("skipped", skipped);
        data.put("skippedCases", skippedCases);
        String skipNote = skipped > 0
                ? String.format("，跳过 %d 个（%s）", skipped, String.join("、", skippedCases)) : "";

        if (result.parseBoolean(RESULT, false)) {
            return ok("测试完成: " + passed + "/" + (passed + failed) + " 通过" + skipNote, data);
        }
        // runAllTests 用 RESULT=(failed==0) 表达"有没有挂"，且不设 error——
        // 只读 error 会得到毫无信息量的"未知错误"。通过/失败数与具体挂了的用例一起报出来
        if (failed > 0) {
            List<String> failedCases = result.getListParam("failedCases", java.util.List.of());
            String names = failedCases.isEmpty() ? "" : "：" + String.join("、", failedCases);
            return fail(String.format("测试失败: %d/%d 通过（%d 个未通过%s）%s",
                    passed, passed + failed, failed, names, skipNote), data);
        }
        return fail("测试失败: " + result.getStringParam("error", "未知错误"), data);
    }

    // ======================== 全链追踪 ========================

    /** /trace 命令：查询当前会话最新一轮的环节记录（agentMonitor.getLatestTrace） */
    private TLMsg doTrace(Object fromWho, TLMsg msg) {
        return queryTrace(fromWho, msg);
    }

    /** /trace llm 命令：同 getLatestTrace，数据结构与 /trace 完全一致，是否展示 payload 由 UI 层决定 */
    private TLMsg doTraceLlm(Object fromWho, TLMsg msg) {
        return queryTrace(fromWho, msg);
    }

    /**
     * 查询最新一轮环节记录，返回结构化 List&lt;StageRecord&gt;（含 payload）。
     * 渲染下沉到 UI 层：控制台渲染表格+payload 分块，webui 渲染 HTML 表格+details 折叠。
     */
    private TLMsg queryTrace(Object fromWho, TLMsg msg) {
        String rootSid = msg.getStringParam(AI_P_SESSIONID, "default");
        // H-13：trace 查询补会话归属校验（可读任意会话 payload 的越权面）
        TLMsg denyOwner = denyForeignSession(msg, rootSid, resolveUid(msg));
        if (denyOwner != null) return denyOwner;
        TLMsg result = putSafe(M_AGENTMONITOR, createMsg().setAction("getLatestTrace")
                .setParam("rootSessionId", rootSid));
        if (result == null) return fail("agentMonitor 未注册");
        List<?> stages = result.getListParam("stages", new ArrayList<>());
        if (stages.isEmpty()) return ok("无环节记录", stages);
        return ok("最新一轮完整链路 (" + stages.size() + " 条, root=" + rootSid
                + ", round=" + result.getStringParam(AI_P_ROUNDID, "") + ")", stages);
    }

    /**
     * /trace replay &lt;N&gt;：从最新一轮的第 N 个环节（/trace 表格 # 列，1-based）断点重放。
     * 数据源 = 会话存储（loadRound 取该轮完整 messages；trace payload 是截断展示文本不可用）。
     * 定位 = 选中环节之前主 agent 的 llmRequest 数 k → 截到前 k 个工具对完成之后，
     * 以 LLM 消息直入（llmInput）发给 agent 续跑，结果作为新的一轮（原轮保留）。
     */
    @SuppressWarnings("unchecked")
    private TLMsg doTraceReplay(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        String userId = resolveUid(msg);
        if (userId.isEmpty()) userId = "console_user";
        int index = msg.getIntParam("index", 0);
        if (index < 1) return fail("环节序号从 1 开始（/trace 表格的 # 列）");
        // H-13：重放会读取他人会话轮次消息并驱动 agent，必须先校验会话归属
        TLMsg denyOwner = denyForeignSession(msg, sessionId, userId);
        if (denyOwner != null) return denyOwner;

        // 1. 取最新一轮环节表
        String rootSid = sessionId;
        TLMsg trace = putSafe(M_AGENTMONITOR, createMsg().setAction("getLatestTrace")
                .setParam("rootSessionId", rootSid));
        if (trace == null) return fail("agentMonitor 未注册");
        List<TLAgentMonitor.StageRecord> stages = (List<TLAgentMonitor.StageRecord>)
                trace.getListParam("stages", new ArrayList<>());
        if (stages.isEmpty()) return fail("无环节记录，请先跑一轮对话");
        if (index > stages.size()) return fail("环节序号越界（本轮共 " + stages.size() + " 个环节）");
        String roundId = trace.getStringParam(AI_P_ROUNDID, "");
        if (roundId.isEmpty()) return fail("未找到最新轮次 ID");

        TLAgentMonitor.StageRecord selected = stages.get(index - 1);
        if ("roundEnd".equals(selected.stage))
            return fail("环节 " + index + " 为 roundEnd（轮已结束），无可重放环节");

        // 2. 取该轮完整消息（loadRound 按 roundId+agentName 过滤，防御子 agent 覆盖行）
        String owner = targetAgent(msg);
        TLMsg loaded = putSafe(targetSessionManager(msg), createMsg()
                .setAction("loadRound")
                .setParam("sessionId", sessionId)
                .setParam("userId", userId)
                .setParam("roundId", roundId)
                .setParam("agentName", owner));
        if (loaded == null || !loaded.parseBoolean(RESULT, false))
            return fail(loaded != null ? loaded.getStringParam("error", "加载轮次失败") : "sessionManager 未注册");
        List<TLConversationHistory> msgs = (List<TLConversationHistory>) loaded.getParam("history");
        String userMessage = loaded.getStringParam(AI_P_USERMESSAGE, "");
        if (msgs == null || msgs.isEmpty()) return fail("该轮消息为空，无法重放");

        // 3. 定位断点：选中环节之前主 agent 的 llmRequest 数 k（数环节不解析文本，子 agent 环节天然跳过）
        int k = 0;
        for (int i = 0; i < index - 1; i++) {
            TLAgentMonitor.StageRecord s = stages.get(i);
            if ("llmRequest".equals(s.stage) && owner.equals(s.agentName)) k++;
        }
        int cutIndex;
        if (k == 0) {
            cutIndex = 1;  // 选 roundStart → 整轮重跑（截到 user 之后）
        } else {
            cutIndex = findPairEnd(msgs, k);
            if (cutIndex < 0)
                return fail("轮次消息不完整（第 " + k + " 个工具调用无配对结果），无法重放");
        }
        if (cutIndex > msgs.size()) cutIndex = msgs.size();
        List<TLConversationHistory> truncated = new ArrayList<>(msgs.subList(0, cutIndex));

        // 4. 组装 chat：LLM 消息直入（llmInput）+ 新 roundId（上游优先，doChat 直接采用）
        String newRoundId = "r_" + System.currentTimeMillis();
        TLMsg chatMsg = createMsg()
                .setAction(AGENT_CHAT)
                .setSystemParam(AI_P_SESSIONID, sessionId)
                .setSystemParam("userId", userId)
                .setSystemParam(AI_P_ROOTSESSIONID, rootSid)
                .setSystemParam(AI_P_ROUNDID, newRoundId)
                .setParam(AI_P_USERMESSAGE, userMessage)
                .setParam(AI_P_LLMINPUT, truncated)
                .setParam("replayOriginRoundId", roundId)
                .setParam("replayStageIndex", index);

        TLMsg result = putOptional(owner, chatMsg);
        if (result == null) return fail("Agent 无响应（模块未注册: " + owner + "）");
        boolean success = result.parseBoolean(RESULT, false);
        Map<String, Object> data = new HashMap<>();
        data.put("newRoundId", newRoundId);
        data.put("stage", selected.stage);
        data.put("index", index);
        return createMsg()
                .setParam("success", success)
                .setParam("message", "已从环节 " + index + " 重放 (stage=" + selected.stage
                        + ")，新轮 roundId=" + newRoundId)
                .setParam(AI_P_RESPONSE, result.getStringParam(AI_P_RESPONSE, ""))
                .setParam("data", data);
    }

    /**
     * 找第 k 条 assistant(tool_calls) 之后其 tool 结果连续段的结束位置（截断点，开区间）。
     * 跳过匹配 toolCallId 的 tool 消息与 reasoning 条目；找不到返回 -1。
     */
    private int findPairEnd(List<TLConversationHistory> msgs, int k) {
        int assistantCount = 0;
        for (int i = 0; i < msgs.size(); i++) {
            TLConversationHistory m = msgs.get(i);
            if (m.isAssistantWithToolCalls()) {
                assistantCount++;
                if (assistantCount == k) {
                    java.util.Set<String> ids = new java.util.HashSet<>();
                    for (TLToolCall tc : m.getToolCalls()) {
                        if (tc.getId() != null) ids.add(tc.getId());
                    }
                    int j = i + 1;
                    while (j < msgs.size()) {
                        TLConversationHistory n = msgs.get(j);
                        if (n.getRole() == TLConversationHistory.Role.tool
                                && n.getToolCallId() != null && ids.contains(n.getToolCallId())) {
                            j++;
                        } else if (n.getRole() == TLConversationHistory.Role.reasoning) {
                            j++;
                        } else {
                            break;
                        }
                    }
                    return j;
                }
            }
        }
        return -1;
    }

    /** /stats 命令：三段输出——当前会话 + 进程级合计 + DB 历史合计 */
    private TLMsg doStats(Object fromWho, TLMsg msg) {
        List<String> lines = new ArrayList<>();

        // ── 1. 当前会话 ──
        String sid = msg.getStringParam(AI_P_SESSIONID, "default");
        TLMsg s = putSafe(M_AGENTMONITOR, createMsg().setAction(MONITOR_GETSESSIONTOKENUSAGE)
                .setParam(AI_P_SESSIONID, sid));
        lines.add("当前会话 Token 统计:");
        if (s == null) {
            lines.add("  agentMonitor 未注册");
        } else if (!s.parseBoolean("found", false)) {
            lines.add("  当前会话暂无 token 统计（本会话尚未产生 LLM 调用）");
        } else {
            long hitMiss = s.getLongParam(AI_P_CACHEHITTOKENS, 0L) + s.getLongParam(AI_P_CACHEMISSTOKENS, 0L);
            lines.add("  会话ID:   " + sid);
            lines.add("  用户:     " + s.getStringParam(AI_P_USERID, ""));
            lines.add("  tokens:   输入 " + s.getLongParam(AI_P_PROMPTTOKENS, 0L)
                    + " / 输出 " + s.getLongParam(AI_P_COMPLETIONTOKENS, 0L)
                    + " / 合计 " + s.getLongParam(AI_P_TOTALTOKENS, 0L));
            lines.add("  缓存:     命中 " + s.getLongParam(AI_P_CACHEHITTOKENS, 0L)
                    + " / 未命中 " + s.getLongParam(AI_P_CACHEMISSTOKENS, 0L)
                    + (hitMiss > 0 ? "（命中率 " + String.format("%.1f%%", 100.0 * s.getLongParam(AI_P_CACHEHITTOKENS, 0L) / hitMiss) + "）" : ""));
            lines.add("  LLM 调用: " + s.getLongParam(AI_P_LLMCALLS, 0L) + " 次 / 聊天轮次 " + s.getLongParam(AI_P_CHATROUNDS, 0L));
        }
        lines.add("");

        // ── 2. 进程级合计（所有会话） ──
        TLMsg result = putSafe(M_AGENTMONITOR, createMsg().setAction(MONITOR_GETPROCESSTOKENUSAGE));
        if (result == null) {
            lines.add("所有会话合计: agentMonitor 未注册");
        } else {
            long p = result.getLongParam(AI_P_PROMPTTOKENS_PROCESS, 0L);
            long c = result.getLongParam(AI_P_COMPLETIONTOKENS_PROCESS, 0L);
            long t = result.getLongParam(AI_P_TOTALTOKENS_PROCESS, 0L);
            long cc = result.getLongParam(AI_P_CACHECREATIONTOKENS_PROCESS, 0L);
            long ch = result.getLongParam(AI_P_CACHEHITTOKENS_PROCESS, 0L);
            long cm = result.getLongParam(AI_P_CACHEMISSTOKENS_PROCESS, 0L);
            long rounds = result.getLongParam(AI_P_CHATROUNDS, 0L);
            long calls = result.getLongParam(AI_P_LLMCALLS, 0L);
            long hitMiss = ch + cm;
            double hitRate = hitMiss > 0 ? 100.0 * ch / hitMiss : 0.0;
            lines.add("所有会话合计（自进程启动以来）:");
            lines.add("  总输入 tokens:  " + p);
            lines.add("  总输出 tokens:  " + c);
            lines.add("  合计 tokens:    " + t);
            lines.add("  聊天轮次:       " + rounds + "（doChat 轮次，流式聊天轮未计入）");
            lines.add("  LLM 调用次数:   " + calls);
            lines.add("  缓存: 命中 " + ch + " / 未命中 " + cm + "（命中率 " + String.format("%.1f%%", hitRate) + "）");
            if (cc > 0) lines.add("  缓存写入 tokens: " + cc);
        }
        lines.add("");

        // ── 3. DB 历史合计（跨重启，按当前用户） ──
        TLMsg db = putSafe(M_AGENTMONITOR, createMsg().setAction(MONITOR_GETDBTOKENUSAGE)
                .setParam(AI_P_USERID, msg.getStringParam(AI_P_USERID, "")));
        if (db == null) {
            lines.add("DB 历史合计: agentMonitor 未注册");
        } else if (db.parseBoolean(AI_P_NOTENABLED, false)) {
            lines.add("DB 历史合计: 历史未保存（persistTokenStats=false，仅进程内统计）");
        } else {
            long dch = db.getLongParam("dbCacheHitTokens", 0L);
            long dcm = db.getLongParam("dbCacheMissTokens", 0L);
            lines.add("DB 历史合计（跨重启累计，" + db.getLongParam("dbSessionCount", 0L) + " 个会话）:");
            lines.add("  合计 tokens: 输入 " + db.getLongParam("dbPromptTokens", 0L)
                    + " / 输出 " + db.getLongParam("dbCompletionTokens", 0L)
                    + " / 合计 " + db.getLongParam("dbTotalTokens", 0L));
            lines.add("  缓存: 命中 " + dch + " / 未命中 " + dcm);
        }
        return ok("Token 统计", lines);
    }

    /** /stats all 命令：内存中当前用户的会话 token 明细（按合计降序，上限 50 行） */
    @SuppressWarnings("unchecked")
    private TLMsg doStatsAll(Object fromWho, TLMsg msg) {
        TLMsg result = putSafe(M_AGENTMONITOR, createMsg().setAction(MONITOR_GETALLSESSIONTOKENUSAGE)
                .setParam(AI_P_USERID, msg.getStringParam(AI_P_USERID, "")));
        if (result == null) return fail("agentMonitor 未注册");
        List<Map<String, Object>> sessions = (List<Map<String, Object>>) result.getListParam("sessions", new ArrayList<>());
        List<Map<String, Object>> sorted = new ArrayList<>(sessions);
        sorted.sort((a, b) -> Long.compare(numOf(b.get(AI_P_TOTALTOKENS)), numOf(a.get(AI_P_TOTALTOKENS))));
        List<String> lines = new ArrayList<>();
        lines.add("内存会话 Token 明细（共 " + sorted.size() + " 条，进程重启清零）:");
        int shown = 0;
        for (Map<String, Object> row : sorted) {
            if (numOf(row.get(AI_P_TOTALTOKENS)) <= 0 && numOf(row.get(AI_P_LLMCALLS)) <= 0) continue; // 跳过仅 register 无调用的会话
            if (shown >= 50) break;
            lines.add(String.format("  %-28s user=%-10s 输入 %d / 输出 %d / 合计 %d | 缓存 命中 %d/未命中 %d | 调用 %d | 轮次 %d",
                    String.valueOf(row.get(AI_P_SESSIONID)), String.valueOf(row.get(AI_P_USERID)),
                    numOf(row.get(AI_P_PROMPTTOKENS)), numOf(row.get(AI_P_COMPLETIONTOKENS)), numOf(row.get(AI_P_TOTALTOKENS)),
                    numOf(row.get(AI_P_CACHEHITTOKENS)), numOf(row.get(AI_P_CACHEMISSTOKENS)),
                    numOf(row.get(AI_P_LLMCALLS)), numOf(row.get(AI_P_CHATROUNDS))));
            shown++;
        }
        if (shown < sorted.size()) {
            lines.add("  ...（仅显示前 50 条，共 " + sorted.size() + " 条，用 /stats 查看合计）");
        }
        return ok("内存会话 Token 明细", lines);
    }

    private static long numOf(Object v) {
        if (v == null) return 0L;
        if (v instanceof Number) return ((Number) v).longValue();
        try { return Long.parseLong(String.valueOf(v)); } catch (Exception e) { return 0L; }
    }

    /** /stats agent 命令：当前会话最后一轮各 Agent 的 token 用量（仅内存每轮覆盖，用户隔离） */
    @SuppressWarnings("unchecked")
    private TLMsg doStatsAgent(Object fromWho, TLMsg msg) {
        String sid = msg.getStringParam(AI_P_SESSIONID, "default");
        // 身份取可信通道 + 会话归属校验（H-09：旧实现 userId 取 args 且空串不过滤 → 可读他人会话明细）
        String uid = resolveUid(msg);
        TLMsg denyOwner = denyForeignSession(msg, sid, uid);
        if (denyOwner != null) return denyOwner;
        TLMsg r = putSafe(M_AGENTMONITOR, createMsg().setAction(MONITOR_GETLASTROUNDAGENTUSAGE)
                .setParam(AI_P_ROOTSESSIONID, sid)
                .setParam(AI_P_USERID, uid));
        List<String> lines = new ArrayList<>();
        if (r == null || !r.parseBoolean("found", false)) {
            lines.add("当前会话暂无轮次统计（尚无产生 LLM 调用的轮次）");
            return ok("最后一轮 Agent 用量", lines);
        }
        String roundId = r.getStringParam(AI_P_ROUNDID, "");
        if (r.parseBoolean("stale", false)) {
            lines.add("最后一轮（round=" + roundId + "）暂无 LLM 调用记录");
            return ok("最后一轮 Agent 用量", lines);
        }
        lines.add("当前会话最后一轮各 Agent token 用量 (round=" + roundId + "):");

        // ── 逐次调用明细（时间序，像 /trace 的阶段记录） ──
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> calls = (List<Map<String, Object>>) r.getListParam("calls", new ArrayList<>());
        if (!calls.isEmpty()) {
            java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("HH:mm:ss.SSS");
            lines.add("逐次 LLM 调用明细（完成时间序）:");
            int cap = 50;
            int shown = Math.min(calls.size(), cap);
            for (int i = 0; i < shown; i++) {
                Map<String, Object> cr = calls.get(i);
                lines.add(String.format("  %s  %-24s 输入 %d / 输出 %d / 合计 %d | 缓存 命中 %d/未命中 %d",
                        sdf.format(new java.util.Date(numOf(cr.get("ts")))),
                        String.valueOf(cr.get("agentName")),
                        numOf(cr.get(AI_P_PROMPTTOKENS)), numOf(cr.get(AI_P_COMPLETIONTOKENS)), numOf(cr.get(AI_P_TOTALTOKENS)),
                        numOf(cr.get(AI_P_CACHEHITTOKENS)), numOf(cr.get(AI_P_CACHEMISSTOKENS))));
            }
            if (calls.size() > cap) lines.add("  ...（共 " + calls.size() + " 次，仅显示前 " + cap + " 次）");
            lines.add("");
        }

        // ── 按 agent 汇总 ──
        List<Map<String, Object>> agents = (List<Map<String, Object>>) r.getListParam("agents", new ArrayList<>());
        List<Map<String, Object>> sorted = new ArrayList<>(agents);
        sorted.sort((a, b) -> Long.compare(numOf(b.get(AI_P_TOTALTOKENS)), numOf(a.get(AI_P_TOTALTOKENS))));
        lines.add("按 Agent 汇总（合计降序）:");
        if (sorted.isEmpty()) {
            lines.add("  本轮暂无 LLM 调用记录");
        } else {
            for (Map<String, Object> row : sorted) {
                lines.add(String.format("  %-24s 输入 %d / 输出 %d / 合计 %d | 缓存 命中 %d/未命中 %d | 调用 %d",
                        String.valueOf(row.get("agentName")),
                        numOf(row.get(AI_P_PROMPTTOKENS)), numOf(row.get(AI_P_COMPLETIONTOKENS)), numOf(row.get(AI_P_TOTALTOKENS)),
                        numOf(row.get(AI_P_CACHEHITTOKENS)), numOf(row.get(AI_P_CACHEMISSTOKENS)),
                        numOf(row.get(AI_P_LLMCALLS))));
            }
        }
        return ok("最后一轮 Agent 用量", lines);
    }

    // ======================== 状态查询 ========================

    private TLMsg doGetTokenUsage(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        // M-31：会话级查询补归属校验
        TLMsg denyOwner = denyForeignSession(msg, sessionId, resolveUid(msg));
        if (denyOwner != null) return denyOwner;
        TLMsg result = putSafe(targetAgent(msg), createMsg().setAction(AGENT_GETTOKENUSAGE)
                .setParam(AI_P_SESSIONID, sessionId));
        if (result == null) return fail("Agent 无响应");

        Map<String, Object> data = new HashMap<>();
        data.put(AI_P_PROMPTTOKENS_TOTAL, result.getIntParam(AI_P_PROMPTTOKENS_TOTAL, 0));
        data.put(AI_P_COMPLETIONTOKENS_TOTAL, result.getIntParam(AI_P_COMPLETIONTOKENS_TOTAL, 0));
        data.put(AI_P_TOTALTOKENS_TOTAL, result.getIntParam(AI_P_TOTALTOKENS_TOTAL, 0));
        return ok("Token 用量", data);
    }

    /**
     * 会话运行态快照（/runstate）：running + 各会话 map 是否有残留条目。
     * 只读诊断，用于排障和验证 deleteSession 的运行态清理。
     */
    private TLMsg doSessionRuntime(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, null);
        if (sessionId == null || sessionId.isEmpty()) return fail("sessionId 参数必填");
        // M-31：运行态查询补归属校验
        TLMsg denyOwner = denyForeignSession(msg, sessionId, resolveUid(msg));
        if (denyOwner != null) return denyOwner;
        TLMsg result = putSafe(targetAgent(msg), createMsg().setAction("getSessionRunState")
                .setParam(AI_P_SESSIONID, sessionId));
        if (result == null) return fail("Agent 无响应");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("sessionId", sessionId);
        data.put("running", result.getParam("running"));
        data.put("hasChatThread", result.parseBoolean("hasChatThread", false));
        data.put("hasCancelFlag", result.parseBoolean("hasCancelFlag", false));
        data.put("hasTokenUsage", result.parseBoolean("hasTokenUsage", false));
        data.put("hasRoundLock", result.parseBoolean("hasRoundLock", false));
        data.put("hasPendingInjection", result.parseBoolean("hasPendingInjection", false));
        data.put("hasPendingSteering", result.parseBoolean("hasPendingSteering", false));
        data.put("hasStreamHandle", result.parseBoolean("hasStreamHandle", false));
        return ok("运行态: " + sessionId, data);
    }

    @SuppressWarnings("unchecked")
    private TLMsg doGetTurnMetrics(Object fromWho, TLMsg msg) {
        TLMsg result = putSafe(targetAgent(msg),
                createMsg().setAction(AGENT_GETTURNMETRICS));
        if (result == null || !result.parseBoolean(RESULT, false))
            return fail("无法获取轮次指标");
        Object m = result.getParam("metrics");
        Map<String, Object> data = m instanceof Map
                ? (Map<String, Object>) m : new HashMap<>();
        return ok("Agent 轮次指标", data);
    }

    private TLMsg doGetCacheStats(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        // M-31：会话级查询补归属校验
        TLMsg denyOwner = denyForeignSession(msg, sessionId, resolveUid(msg));
        if (denyOwner != null) return denyOwner;
        TLMsg result = putSafe(targetAgent(msg), createMsg().setAction("getPromptCacheStats")
                .setParam(AI_P_SESSIONID, sessionId));
        if (result == null || !result.parseBoolean(RESULT, false)) return fail("无法获取缓存统计");

        Map<String, Object> data = new HashMap<>();
        data.put(AI_P_CACHEHITTOKENS_TOTAL, result.getIntParam(AI_P_CACHEHITTOKENS_TOTAL, 0));
        data.put(AI_P_CACHEMISSTOKENS_TOTAL, result.getIntParam(AI_P_CACHEMISSTOKENS_TOTAL, 0));
        data.put(AI_P_CACHECREATIONTOKENS_TOTAL, result.getIntParam(AI_P_CACHECREATIONTOKENS_TOTAL, 0));
        data.put("cacheHitRate", result.getStringParam("cacheHitRate", "0%"));
        return ok("缓存统计", data);
    }

    private TLMsg doCheckProvider(Object fromWho, TLMsg msg) {
        TLMsg result = putSafe(targetAgent(msg), createMsg().setAction(AGENT_CHECKPROVIDER));
        boolean ok = result != null && result.parseBoolean(RESULT, false);
        return ok ? this.ok("Provider 可用") : fail("Provider 不可用");
    }

    // ======================== 用户个性化工具集 ========================

    private TLMsg putToUserTool(String action, Map<String, Object> params) {
        if (userToolServiceName == null || userToolServiceName.isEmpty()) return null;
        TLMsg m = createMsg().setAction(action).setSystemParam(IGNOREMODULEISNULL, true);
        if (params != null) {
            for (Map.Entry<String, Object> e : params.entrySet()) {
                if (e.getKey() != null) m.setParam(e.getKey(), e.getValue());
            }
        }
        try {
            return putMsg(userToolServiceName, m);
        } catch (Exception e) {
            putLog("userToolService call failed (" + action + "): " + e, LogLevel.WARN);
            return null;
        }
    }

    private boolean isUserToolMissing(TLMsg r) {
        return r == null || (r.containsParam(IGNOREMODULEISNULL)
                && !r.parseBoolean(IGNOREMODULEISNULL, true));
    }

    private TLMsg userToolMissing() {
        return fail("用户工具服务未启用（模块 " + userToolServiceName + " 不存在）");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> dataOf(TLMsg r) {
        Map<String, Object> d = new LinkedHashMap<>();
        if (r == null) return d;
        Map<String, Object> args = r.getArgs();
        if (args != null) {
            for (Map.Entry<String, Object> e : args.entrySet()) {
                if (e.getKey() == null) continue;
                if (RESULT.equals(e.getKey()) || "error".equals(e.getKey())
                        || IGNOREMODULEISNULL.equals(e.getKey())) continue;
                d.put(e.getKey(), e.getValue());
            }
        }
        return d;
    }

    private TLMsg wrapUserToolResult(TLMsg r, String okMessage) {
        if (isUserToolMissing(r)) return userToolMissing();
        if (!r.parseBoolean(RESULT, false))
            return fail(r.getStringParam("error", "操作失败"));
        return ok(okMessage, dataOf(r));
    }

    private TLMsg doPersonalPolicy() {
        TLMsg r = putToUserTool("personalizationPolicy", null);
        return wrapUserToolResult(r, "策略");
    }

    private TLMsg doPersonalSetEnabled(TLMsg msg) {
        // 全局开关写操作：管理员动作（webui GLOBAL_ADMIN_ACTIONS + 本层双重防护）
        if (!isAdminCaller(msg)) return fail("需要管理员权限");
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("operatorId", resolveUid(msg));
        if (msg.containsParam("enabled")) p.put("enabled", msg.getParam("enabled"));
        if (msg.containsParam("reset")) p.put("reset", msg.getParam("reset"));
        TLMsg r = putToUserTool("setFeatureEnabled", p);
        return wrapUserToolResult(r, "已更新");
    }

    @SuppressWarnings("unchecked")
    private List<String> publicToolNamesFromAgent(TLMsg msg) {
        TLMsg r = putSafe(publicCatalogAgent(msg), createMsg().setAction(AGENT_GETPUBLICTOOLCATALOG));
        if (r == null || !r.parseBoolean(RESULT, false)) return null;
        Object c = r.getParam("catalog");
        if (!(c instanceof List)) return null;
        List<String> names = new ArrayList<>();
        for (Object o : (List<?>) c) {
            if (!(o instanceof Map)) continue;
            Object n = ((Map<?, ?>) o).get("name");
            if (n != null) names.add(String.valueOf(n));
        }
        return names;
    }

    @SuppressWarnings("unchecked")
    private TLMsg doPersonalTools(TLMsg msg) {
        String uid = resolveUid(msg);
        if (uid == null || uid.isEmpty()) return fail("未登录");
        TLMsg pol = putToUserTool("personalizationPolicy", null);
        if (isUserToolMissing(pol)) return userToolMissing();
        if (pol == null || !pol.parseBoolean(RESULT, false))
            return fail(pol == null ? "策略查询失败" : pol.getStringParam("error", "策略查询失败"));
        Map<String, Object> data = new LinkedHashMap<>(dataOf(pol));
        if (!pol.parseBoolean("enabled", false)) {
            data.put("enabled", false);
            return ok("用户个性化未启用", data);
        }
        TLMsg catR = putSafe(publicCatalogAgent(msg), createMsg().setAction(AGENT_GETPUBLICTOOLCATALOG));
        if (catR == null || !catR.parseBoolean(RESULT, false))
            return fail("目标 Agent 不可用，无法读取公共工具目录");
        Object catalog = catR.getParam("catalog");
        Map<String, Object> decP = new LinkedHashMap<>();
        decP.put("userId", uid);
        decP.put("catalog", catalog);
        TLMsg dec = putToUserTool("decoratePublicCatalog", decP);
        if (isUserToolMissing(dec)) return userToolMissing();
        if (dec == null || !dec.parseBoolean(RESULT, false))
            return fail(dec == null ? "公共工具目录读取失败" : dec.getStringParam("error", "公共工具目录读取失败"));
        TLMsg list = putToUserTool("listAssets", Map.of("userId", uid));
        if (list == null || !list.parseBoolean(RESULT, false))
            return fail(list == null ? "个人工具列表读取失败" : list.getStringParam("error", "个人工具列表读取失败"));
        data.put("enabled", true);
        data.put("publicTools", dec.getParam("tools"));
        data.put("assets", list.getParam("assets"));
        return ok("我的工具", data);
    }

    private void copyCommonPersonalParams(TLMsg from, Map<String, Object> to, String... keys) {
        for (String k : keys) {
            if (from.containsParam(k)) to.put(k, from.getParam(k));
        }
    }

    private TLMsg doPersonalSaveAgent(TLMsg msg) {
        String uid = resolveUid(msg);
        if (uid == null || uid.isEmpty()) return fail("未登录");
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("userId", uid);
        copyCommonPersonalParams(msg, p, "assetId", "functionName", "name", "description", "instruction", "tools");
        List<String> names = publicToolNamesFromAgent(msg);
        if (names != null) p.put("publicToolNames", names);
        return wrapUserToolResult(putToUserTool("saveAgent", p), "个人 Agent 已保存");
    }

    private TLMsg doPersonalSaveMcp(TLMsg msg) {
        String uid = resolveUid(msg);
        if (uid == null || uid.isEmpty()) return fail("未登录");
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("userId", uid);
        copyCommonPersonalParams(msg, p, "assetId", "functionName", "name", "description",
                "transport", "templateId", "args", "env", "url");
        List<String> names = publicToolNamesFromAgent(msg);
        if (names != null) p.put("publicToolNames", names);
        return wrapUserToolResult(putToUserTool("saveMcp", p), "个人 MCP 已保存");
    }

    private TLMsg doPersonalSkill(TLMsg msg, boolean adminImport) {
        String uid = resolveUid(msg);
        if (uid == null || uid.isEmpty()) return fail("未登录");
        String targetUserId = uid;
        if (adminImport) {
            // H-08：管理员代导入必须校验管理员身份（旧实现普通用户传 targetUserId 即可向他人注入 Skill）
            if (!isAdminCaller(msg)) return fail("需要管理员权限");
            targetUserId = msg.getStringParam("targetUserId", "").trim();
            if (targetUserId.isEmpty()) return fail("缺少 targetUserId（要导入到的用户）");
        }
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("userId", targetUserId);
        if (adminImport) p.put("operatorId", uid);
        copyCommonPersonalParams(msg, p, "assetId", "functionName", "description", "zipBase64", "zipBytes");
        List<String> names = publicToolNamesFromAgent(msg);
        if (names != null) p.put("publicToolNames", names);
        return wrapUserToolResult(putToUserTool("saveSkillZip", p),
                adminImport ? "已为用户导入 Skill" : "个人 Skill 已保存");
    }

    /** 管理员审核个人资产（H-22）：服务层校验管理员身份并注入可信 operatorId。 */
    private TLMsg doPersonalReview(TLMsg msg) {
        if (!isAdminCaller(msg)) return fail("需要管理员权限");
        String uid = resolveUid(msg);
        Map<String, Object> p = new LinkedHashMap<>();
        Map<String, Object> src = msg.getArgs();
        if (src != null) {
            for (Map.Entry<String, Object> e : src.entrySet()) {
                if (e.getKey() != null) p.put(e.getKey(), e.getValue());
            }
        }
        if (uid != null && !uid.isEmpty()) {
            p.put("userId", uid);
            p.put("operatorId", uid);   // 覆盖客户端可伪造的 operatorId
        }
        return wrapUserToolResult(putToUserTool("reviewAsset", p), "已处理");
    }

    private TLMsg doPersonalForward(TLMsg msg, String serviceAction, String okMessage) {
        String uid = resolveUid(msg);
        if (uid == null || uid.isEmpty()) return fail("未登录");
        Map<String, Object> p = new LinkedHashMap<>();
        Map<String, Object> src = msg.getArgs();
        if (src != null) {
            for (Map.Entry<String, Object> e : src.entrySet()) {
                if (e.getKey() != null) p.put(e.getKey(), e.getValue());
            }
        }
        p.put("userId", uid);
        return wrapUserToolResult(putToUserTool(serviceAction, p), okMessage);
    }

    // ======================== 运行时参数 ========================

    /** 设置目标 agent 的参数（如推理模式），通过框架 MODULE_SETPARAM 消息 */
    private TLMsg doSetParam(Object fromWho, TLMsg msg) {
        // 权限门（H-10）：运行时改参是管理员动作（webui GLOBAL_ADMIN_ACTIONS + 本层双重防护；
        // 本地/控制台无身份调用放行）
        if (!isAdminCaller(msg)) return fail("需要管理员权限");
        String param = msg.getStringParam("param", null);
        String value = msg.getStringParam("value", null);
        if (param == null) return fail("缺少 param 参数");
        putSafe(defaultToolOwnerAgent(msg), createMsg().setAction(MODULE_SETPARAM)
                .setParam(param, value));
        return ok(param + " = " + value);
    }

    /**
     * /config <模块名> 与 /params <模块名>：受控查看（控制中心 viewableModules 白名单）。
     * 有控制中心则委托 configView/paramsView；无控制中心无法应用白名单，直接失败。
     */
    @SuppressWarnings("unchecked")
    private TLMsg doView(TLMsg msg, boolean config) {
        String name = msg.getStringParam("name", msg.getStringParam("module", ""));
        if (name == null || name.isEmpty())
            return fail(config ? "用法: /config <模块名>" : "用法: /params <模块名>");
        if (controlCenterName == null)
            return fail("控制中心未配置：查看需要 viewableModules 白名单");
        TLMsg result;
        try {
            result = putToControlCenter(controlCenterName, createMsg()
                    .setAction(config ? "configView" : "paramsView")
                    .setParam("name", name)
                    .setParam("userId", resolveUid(msg)));
        } catch (Throwable t) {
            putLog((config ? "configView" : "paramsView") + ": " + name + " 异常: " + t,
                    LogLevel.ERROR);
            return fail("控制中心异常: " + t);
        }
        if (result == null) return fail("控制中心未响应");
        if (!result.parseBoolean(RESULT, true)) {
            Object errObj = result.getParam("error");
            String err = errObj != null ? String.valueOf(errObj) : "未知错误";
            if (err.isEmpty()) err = "未知错误";
            return fail(err);
        }
        Object dataObj = result.getParam("data");
        if (!(dataObj instanceof Map)) return fail("控制中心返回格式错误");
        Map<String, Object> data = (Map<String, Object>) dataObj;
        return ok(config ? formatConfigView(data) : formatParamsView(data), data);
    }

    /** 控制台 /config 文案：元信息 + 最近重载 + 原文。 */
    private String formatConfigView(Map<String, Object> data) {
        StringBuilder sb = new StringBuilder();
        sb.append("模块: ").append(viewStr(data.get("module")));
        appendHumanMeta(sb, data);
        sb.append("\n配置文件: ").append(viewStr(data.get("configFile")))
                .append("\n修改时间: ").append(viewFmtTime(data.get("modifiedAt")))
                .append("\n大小: ").append(viewStr(data.get("size")))
                .append(" 字节    SHA-256: ").append(viewStr(data.get("sha256")));
        appendLastReload(sb, data.get("lastReload"));
        String content = viewStr(data.get("content"));
        sb.append("\n--- 文件内容 ---\n").append(content);
        if (Boolean.TRUE.equals(data.get("truncated")))
            sb.append("\n--- 内容已截断（只显示前 256 KiB，原文 ")
                    .append(viewStr(data.get("size"))).append(" 字节）---");
        if (content.contains("<include"))
            sb.append("\n（包含 <include>，以上为本文件原文，未展开导入内容）");
        return sb.toString();
    }

    /** 控制台 /params 文案：元信息 + 最近重载 + 按键排序的参数。 */
    @SuppressWarnings("unchecked")
    private String formatParamsView(Map<String, Object> data) {
        StringBuilder sb = new StringBuilder();
        sb.append("模块: ").append(viewStr(data.get("module")));
        appendHumanMeta(sb, data);
        appendLastReload(sb, data.get("lastReload"));
        Map<String, Object> params = data.get("params") instanceof Map
                ? (Map<String, Object>) data.get("params") : new LinkedHashMap<>();
        sb.append("\n运行参数（").append(params.size()).append(" 个）:");
        if (params.isEmpty()) return sb.append(" 无运行参数").toString();
        List<String> keys = new ArrayList<>(params.keySet());
        Collections.sort(keys);
        for (String key : keys)
            sb.append("\n  ").append(key).append(" = ").append(viewStr(params.get(key)));
        return sb.toString();
    }

    private void appendLastReload(StringBuilder sb, Object lastReload) {
        sb.append("\n最近重载: ");
        if (!(lastReload instanceof Map)) {
            sb.append("无记录");
            return;
        }
        Map<?, ?> m = (Map<?, ?>) lastReload;
        sb.append(viewFmtTime(m.get("time")))
                .append("  allowed=").append(m.get("allowed"))
                .append(" success=").append(m.get("success"))
                .append("  ").append(viewStr(m.get("result")));
    }

    private String viewStr(Object o) { return o == null ? "" : String.valueOf(o); }

    private String viewFmtTime(Object v) {
        if (!(v instanceof Number) || ((Number) v).longValue() <= 0) return "无记录";
        return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss")
                .format(new Date(((Number) v).longValue()));
    }

    /** /toolparam <工具名|家族名> — 查注册表模块的运行参数（管理员/诊断动作，敏感键脱敏） */
    private TLMsg doParam(Object fromWho, TLMsg msg) {
        String toolName = msg.getStringParam("toolName", "");
        if (toolName.isEmpty()) return fail("用法: /param <工具名或家族名>");
        // 权限门（H-11）：模块参数枚举是管理员/诊断动作——webui 普通登录用户不能再经
        // /api/command 无管控旁路读取任意模块参数；本地/控制台无身份调用放行
        if (!isAdminCaller(msg)) return fail("需要管理员权限");
        // 1) 按家族名从注册表查（aiagent_master:priceTeam 这类）
        TLMsg regResult = putMsgToRegistry(
                createMsg().setAction(REGISTRY_GET).setParam(REGISTRY_P_KEY, toolName));
        Object module = regResult != null ? regResult.getParam(INSTANCE) : null;
        if (!(module instanceof IObject))
            return fail("模块未找到或非标准模块: " + toolName);
        TLMsg result = putMsg((IObject) module, createMsg().setAction(MODULE_GETPARAM));
        if (result == null) return fail("模块无响应: " + toolName);
        // 敏感键脱敏（与 /params 查看同口径：dbpass/apiKey/token/secret 等一律打码）
        Map<String, Object> raw = result.getArgs();
        Map<String, Object> masked = new LinkedHashMap<>();
        if (raw != null) {
            for (Map.Entry<String, Object> e : raw.entrySet()) {
                String k = e.getKey();
                masked.put(k, isSensitiveParamKey(k) ? "***" : e.getValue());
            }
        }
        return ok(toolName + " 的参数", masked);
    }

    /** 参数查看敏感键判定（与 TLControlCenter.isSensitiveParamKey 同口径）。 */
    private static boolean isSensitiveParamKey(String key) {
        String k = key == null ? "" : key.toLowerCase();
        return k.contains("password") || k.contains("passwd") || k.contains("dbpass")
                || k.contains("apikey") || k.contains("api_key") || k.contains("accesskey")
                || k.contains("secret") || k.contains("token") || k.contains("credential")
                || k.contains("privatekey") || k.contains("keystore");
    }

    // ======================== MCP 市场 ========================

    /**
     * /mcp search [keyword]
     * 搜索 MCP 服务器注册表。
     */
    private TLMsg doMcpSearch(Object fromWho, TLMsg msg) {
        String keyword = msg.getStringParam(AI_P_MCPKEYWORD, "");
        List<TLMcpRegistryEntry> results;
        if (keyword.isEmpty()) {
            results = new ArrayList<>(mcpRegistry.listAll());
        } else {
            results = mcpRegistry.search(keyword);
        }

        List<Map<String, String>> display = new ArrayList<>();
        for (TLMcpRegistryEntry e : results) {
            Map<String, String> item = new LinkedHashMap<>();
            item.put("package", e.getPackageName());
            item.put("name", e.getDisplayName());
            item.put("description", e.getDescription());
            item.put("category", e.getCategory());
            item.put("runtime", e.getRuntime());
            item.put("installCmd", "/mcp install " + e.getPackageName());
            if (e.getEnv() != null) item.put("env", e.getEnv());
            display.add(item);
        }
        return ok("找到 " + display.size() + " 个 MCP 服务器", display);
    }

    /**
     * /mcp install &lt;package&gt; [agentName] [--args ...]
     * 一键安装 MCP 服务器。
     */
    private TLMsg doMcpInstall(Object fromWho, TLMsg msg) {
        String packageName = msg.getStringParam(AI_P_MCPPACKAGE, null);
        if (packageName == null || packageName.isEmpty()) {
            return fail("package 参数必填，例如: /mcp install @modelcontextprotocol/server-filesystem");
        }

        String extraArgsStr = msg.getStringParam(AI_P_MCPEXTRAARGS, "");
        String[] extraArgs = extraArgsStr.isEmpty() ? new String[0] : extraArgsStr.split("\\s+");

        // Step 1: 从注册表解析包
        TLMcpRegistryEntry entry = mcpRegistry.resolve(packageName, extraArgs);
        if (entry == null) {
            return fail("无法解析 MCP 包: " + packageName
                    + "。请确认包名正确，或使用 /install -a 手动配置。");
        }

        // Step 1.5: 检测运行时是否可用
        TLMcpRuntime.CheckResult check = TLMcpRuntime.checkCommand(entry.getCommand());
        if (!check.available) {
            return fail("MCP 运行时不可用: " + entry.getCommand() + "\n" + check.hint);
        }
        // 如果检测到了变体（如 npx → npx.cmd），使用实际可用的命令
        String actualCommand = check.foundPath != null ? check.foundPath : entry.getCommand();

        // Step 2: 自动生成 agentName（如未提供）
        String agentName = msg.getStringParam(AI_P_AGENTNAME, "");
        if (agentName.isEmpty()) {
            agentName = deriveAgentName(packageName);
        }

        // Step 3: 构建 cfg map
        HashMap<String, String> cfg = new HashMap<>();
        cfg.put("sameClassAs", "mcpAgent");
        cfg.put("type", AGENT_TYPE_MCP);
        cfg.put("statup", "true");
        cfg.put("transport", entry.getTransport());
        cfg.put("command", actualCommand);

        // 将 args 列表拼成空格分隔字符串（TLMcpAgent.setModuleParams 按 \\s+ 拆分）
        StringBuilder argsBuilder = new StringBuilder();
        for (String a : entry.getArgs()) {
            if (argsBuilder.length() > 0) argsBuilder.append(" ");
            argsBuilder.append(a);
        }
        cfg.put("args", argsBuilder.toString());

        // 描述
        String desc = entry.getDescription() != null ? entry.getDescription() : entry.getPackageName();
        if (entry.getEnv() != null && !entry.getEnv().isEmpty()) {
            desc += " [环境变量: " + entry.getEnv() + "]";
        }
        cfg.put("description", desc);

        // Step 4: 委托给已有 installAgent()（默认业务总控，与 /install 同口径）
        String target = defaultToolOwnerAgent(msg);
        TLBaseModule parent = findAgentInstance(target);
        if (parent == null) return fail("Agent 未找到: " + target);

        TLMsg m = createMsg().setAction(AGENT_REGISTERAGENT)
                .setParam(AI_P_AGENTNAME, agentName)
                .setParam(AI_P_AGENTCONFIG, cfg)
                .setParam(HOTLOAD_P_PERSIST, "true");
        m.setSystemParam(IGNOREMODULEISNULL, true);
        TLMsg result = putMsg(parent, m);

        if (result != null && result.parseBoolean(RESULT, false)) {
            String cmdPreview = entry.getCommand() + " " + String.join(" ", entry.getArgs());
            StringBuilder out = new StringBuilder();
            out.append("MCP Agent 已安装: ").append(agentName).append("\n");
            out.append("  包: ").append(packageName).append("\n");
            out.append("  命令: ").append(cmdPreview).append("\n");
            out.append("  传输: ").append(entry.getTransport()).append("\n");
            out.append("  来源: ").append(entry.getCategory());
            if (entry.getEnv() != null) {
                out.append("\n  注意: 请设置环境变量 ").append(entry.getEnv());
            }
            return ok(out.toString());
        }
        String err = result != null ? result.getStringParam("error", "未知错误") : "无响应";
        return fail("MCP 安装失败: " + err);
    }

    /**
     * /mcp list
     * 列出所有 type=mcp 的已安装 Agent。
     */
    @SuppressWarnings("unchecked")
    private TLMsg doMcpList(Object fromWho, TLMsg msg) {
        String ownerName = msg.getStringParam("filter", null);
        TLMsg listMsg = createMsg().setAction(REGISTRY_LIST);
        if (ownerName != null && !ownerName.isEmpty()) listMsg.setParam(REGISTRY_P_OWNERNAME, ownerName);

        TLMsg result = putMsgToRegistry(listMsg);
        if (result == null || !result.parseBoolean(RESULT, true)) {
            return fail("无法获取已安装模块列表");
        }
        List<Map<String, Object>> modules = (List<Map<String, Object>>) result.getParam(RESULT);
        if (modules == null) modules = java.util.List.of();

        List<Map<String, Object>> mcpAgents = new ArrayList<>();
        for (Map<String, Object> mod : modules) {
            Object inst = mod.get(INSTANCE);
            if (inst instanceof TLMcpAgent) {
                TLMcpAgent mcp = (TLMcpAgent) inst;
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("name", mod.getOrDefault(MODULENAME, "?"));
                info.put("description", mcp.getAgentDescription());
                info.put("initialized", mcp.isInitialized());
                info.put("familyName", mod.getOrDefault(REGISTRY_P_KEY, "?"));
                mcpAgents.add(info);
            }
        }
        return ok("已安装 MCP Agent (" + mcpAgents.size() + ")", mcpAgents);
    }

    /**
     * /mcp remove &lt;name&gt;
     * 卸载 MCP Agent（复用已有 uninstallAgent）。
     */
    private TLMsg doMcpRemove(Object fromWho, TLMsg msg) {
        String agentName = msg.getStringParam(AI_P_AGENTNAME, "");
        if (agentName.isEmpty()) {
            return fail("请指定要卸载的 MCP Agent 名称: /mcp remove <name>");
        }
        String target = defaultToolOwnerAgent(msg);
        return uninstallAgent(agentName, target);
    }

    /**
     * /mcp info &lt;package&gt;
     * 展示 MCP 包的详细信息，优先查精选索引，再查 npm registry。
     */
    private TLMsg doMcpInfo(Object fromWho, TLMsg msg) {
        String packageName = msg.getStringParam(AI_P_MCPPACKAGE, "");
        if (packageName.isEmpty()) {
            return fail("用法: /mcp info <package>");
        }

        // 1. 查精选索引
        TLMcpRegistryEntry entry = mcpRegistry.resolve(packageName);
        Map<String, Object> info = new LinkedHashMap<>();

        if (entry != null) {
            info.put("name", entry.getDisplayName());
            info.put("package", entry.getPackageName());
            info.put("description", entry.getDescription());
            info.put("runtime", entry.getRuntime());
            info.put("command", entry.getCommand());
            info.put("category", entry.getCategory());
            if (entry.getEnv() != null) info.put("env", entry.getEnv());
            if (entry.getTools() != null && !entry.getTools().isEmpty()) {
                info.put("tools", String.join("\n", entry.getTools()));
            }
        }

        // 2. 从 npm registry 补充详情
        Map<String, Object> npmDetail = mcpRegistry.fetchPackageDetail(packageName);
        if (npmDetail != null) {
            // 精选索引描述优先，npm 描述作为补充
            if (!info.containsKey("description") || info.get("description") == null
                    || ((String) info.get("description")).length() < 50) {
                String npmDesc = (String) npmDetail.get("description");
                if (npmDesc != null && !npmDesc.isEmpty()) {
                    info.put("description", npmDesc);
                }
            }
            for (String key : new String[]{"version", "keywords", "homepage", "repository"}) {
                if (npmDetail.containsKey(key) && !info.containsKey(key)) {
                    info.put(key, npmDetail.get(key));
                }
            }
            // npm README 摘要拼到描述后面
            String readmeExcerpt = (String) npmDetail.get("readmeExcerpt");
            if (readmeExcerpt != null && !readmeExcerpt.isEmpty()) {
                String desc = (String) info.getOrDefault("description", "");
                info.put("description", desc + "\n\n---\n" + readmeExcerpt);
            }
        }

        if (info.isEmpty()) {
            return fail("未找到 MCP 包信息: " + packageName
                    + "\n请确认包名正确，或使用 /mcp search 查找。");
        }

        return ok(packageName + " 详情", info);
    }

    /**
     * 从包名推导 Agent 名称。
     * "@modelcontextprotocol/server-filesystem" → "filesystemMcp"
     * "mcp-server-time" → "timeMcp"
     */
    private String deriveAgentName(String packageName) {
        String[] parts = packageName.split("[/-]");
        String last = parts[parts.length - 1];
        // 去掉 "mcp-" 或 "server-" 前缀
        last = last.replaceAll("^(mcp-|server-)", "");
        // 确保以 "Mcp" 结尾
        if (!last.endsWith("Mcp") && !last.endsWith("mcp")) {
            last = last + "Mcp";
        }
        return last;
    }
}
