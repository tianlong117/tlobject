package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.utils.TLDataUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 多用户工具管理器：实现与通用 {@link TLToolManager} 相同的消息协议，供 Agent 配置选择
 * （agent 参数 toolManagerClass=userToolManager）。内部组合一个通用 TLToolManager 管公共工具，
 * 再叠加 {@link TLUserToolService} 的个人资产/偏好/开关，按用户与轮次组织生效工具集。
 *
 * <p>Agent、通用工具管理器、通用工具执行器均不感知公共/个人之分：Agent 只发
 * AGENT_GETFUNCTIONDEFS / AGENT_RESOLVETOOLCALLS 并附带通用上下文（userId/sessionId/roundId）；
 * 本类负责决定每个工具由通用管理器解析还是由个人适配器执行。</p>
 */
public class TLUserToolManager extends TLBaseModule implements TLAiAgentParamString {

    private static final String KIND_SKILL = TLUserToolService.KIND_SKILL;
    private static final String KIND_MCP = TLUserToolService.KIND_MCP;
    private static final String KIND_AGENT = TLUserToolService.KIND_AGENT;

    private TLAiAgent owner;
    /** 内层通用工具管理器（基础模块，经消息协议交互）：负责公共工具 */
    protected TLBaseModule publicManager;
    protected String userToolServiceName = "userToolService";
    protected volatile TLUserToolService userToolService;
    /** 透传给内层通用管理器的公共工具借用参数（agent 参数 → 内层 toolManager） */
    private boolean borrowPublicTools = true;
    private String publicToolRegistryName;

    private static final int MAX_TURN_PROFILES = 512;
    private final Map<String, TLPersonalToolProfile> turnProfiles =
            Collections.synchronizedMap(new LinkedHashMap<String, TLPersonalToolProfile>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, TLPersonalToolProfile> eldest) {
                    return size() > MAX_TURN_PROFILES;
                }
            });

    public TLUserToolManager() { super(); }
    public TLUserToolManager(String name) { super(name); }
    public TLUserToolManager(String name, TLObjectFactory modulefactory) { super(name, modulefactory); }

    @Override
    protected void setModuleParams() {
        super.setModuleParams();
        String svc = getParamNonEmpty("userToolService");
        if (svc != null) userToolServiceName = svc;
        if (params != null) {
            if (params.get(BORROW_PUBLIC_TOOLS) != null)
                borrowPublicTools = TLDataUtils.parseBoolean(params.get(BORROW_PUBLIC_TOOLS), true);
            String reg = getParamNonEmpty(PUBLIC_TOOL_REGISTRY);
            if (reg != null) publicToolRegistryName = reg;
        }
    }

    @Override
    protected TLBaseModule init() {
        return this;
    }

    /** 家族名代理为 owner（与 TLToolManager 一致），公共工具的注册键保持 agent:skill/agent。 */
    @Override
    public String getFamilyName() {
        return owner != null ? owner.getFamilyName() : super.getFamilyName();
    }

    public void attachOwner(TLAiAgent ownerAgent) {
        this.owner = ownerAgent;
        try {
            if (publicManager == null) {
                HashMap<String, String> cfg = new HashMap<>();
                cfg.put(MODULE_SameClassAs, "toolManager");
                if (configFile != null && !configFile.isEmpty()) {
                    cfg.put(MODULE_CONFIGFILE, configFile);
                }
                cfg.put(BORROW_PUBLIC_TOOLS, String.valueOf(borrowPublicTools));
                if (publicToolRegistryName != null && !publicToolRegistryName.trim().isEmpty())
                    cfg.put(PUBLIC_TOOL_REGISTRY, publicToolRegistryName.trim());
                modulesClass.put("publicManager", cfg);
                modulesParams.put("publicManager", new HashMap<>(cfg));
                Object pm = getMyModule("publicManager");
                if (pm instanceof TLBaseModule) {
                    publicManager = (TLBaseModule) pm;
                    // 同样以消息方式通知内层管理器绑定 owner（不直接调用其方法）
                    putMsg(publicManager, createMsg().setAction(AGENT_TOOLMANAGER_ATTACHOWNER)
                            .setParam("owner", ownerAgent));
                } else {
                    putLog("内层通用工具管理器初始化失败", LogLevel.ERROR);
                }
            }
            putLog("多用户工具管理器已绑定 owner: "
                    + (ownerAgent != null ? ownerAgent.getName() : "null"), LogLevel.DEBUG);
        } catch (Exception e) {
            putLog("初始化多用户工具管理器失败: " + e, LogLevel.ERROR);
        }
    }

    // ======================== 测试辅助 ========================

    void bindForTest(TLBaseModule pm, TLUserToolService svc) {
        this.publicManager = pm;
        this.userToolService = svc;
    }

    // ======================== 消息分发 ========================

    @Override
    @SuppressWarnings("unchecked")
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        if (msg == null || msg.getAction() == null) return null;
        String action = msg.getAction();
        try {
            switch (action) {
                case AGENT_TOOLMANAGER_ATTACHOWNER: {
                    Object o = msg.getParam("owner");
                    if (o instanceof TLAiAgent) {
                        attachOwner((TLAiAgent) o);
                        return createMsg().setParam(RESULT, true);
                    }
                    return createMsg().setParam(RESULT, false)
                            .setParam("error", "attachOwner requires owner");
                }
                case AGENT_GETFUNCTIONDEFS:
                    return getFunctionDefinitionsAction(msg);
                case AGENT_RESOLVETOOLCALLS:
                    return resolveToolCallsAction(msg);
                case AGENT_GETTOOLCATALOG:
                case AGENT_GETPUBLICTOOLCATALOG:
                    return getPublicToolCatalog();
                default:
                    // 热加载/卸载/重载/列表/启停/更新等管理动作原样委托内层通用管理器
                    if (publicManager != null) return putMsg(publicManager, msg);
                    return null;
            }
        } catch (Throwable t) {
            putLog("userToolManager action=" + action + " error: " + t, LogLevel.ERROR);
            if (AGENT_RESOLVETOOLCALLS.equals(action))
                return createMsg().setParam(RESULT, true).setParam("tasks", new ArrayList<>());
            if (AGENT_GETFUNCTIONDEFS.equals(action))
                return createMsg().setParam(RESULT, true).setParam(AI_P_FUNCTIONDEFS, new ArrayList<>());
            return createMsg().setParam(RESULT, false).setParam("error", "userToolManager error: " + t);
        }
    }

    // ======================== 服务与开关 ========================

    protected TLUserToolService service() {
        TLUserToolService svc = userToolService;
        if (svc != null) return svc;
        if (userToolServiceName == null || userToolServiceName.isEmpty()) return null;
        synchronized (this) {
            if (userToolService != null) return userToolService;
            try {
                Object m = moduleFactory != null ? moduleFactory.getModule(userToolServiceName) : null;
                if (!(m instanceof TLUserToolService) && modules != null)
                    m = modules.get(userToolServiceName);
                if (m instanceof TLUserToolService) userToolService = (TLUserToolService) m;
            } catch (Exception e) {
                putLog("解析 userToolService 失败: " + e, LogLevel.WARN);
            }
        }
        return userToolService;
    }

    private boolean isPersonalizationOn() {
        TLUserToolService svc = service();
        if (svc == null) return false;
        try {
            return svc.resolveSwitch().enabled;
        } catch (Exception e) {
            return false;
        }
    }

    private static String ctx(TLMsg msg, String key, String def) {
        if (msg == null) return def;
        if (msg.containsParam(key)) {
            String v = msg.getStringParam(key, null);
            if (v != null && !v.isEmpty() && !"null".equals(v)) return v;
        }
        Object sv = msg.getSystemParam(key, null);
        if (sv != null) {
            String s = String.valueOf(sv);
            if (!s.isEmpty() && !"null".equals(s)) return s;
        }
        return def;
    }

    private String turnKey(TLMsg msg, String userId, String agentName) {
        String sid = ctx(msg, AI_P_SESSIONID, "");
        String rid = ctx(msg, AI_P_ROUNDID, "");
        if (rid.isEmpty()) return null;
        return userId + "|" + agentName + "|" + sid + "|" + rid;
    }

    // ======================== 工具定义 / 解析 ========================

    @SuppressWarnings("unchecked")
    private TLMsg getFunctionDefinitionsAction(TLMsg msg) {
        if (!isPersonalizationOn()) return delegateDefinitions();
        String userId = ctx(msg, "userId", "default");
        String agentName = ctx(msg, "agentName", owner != null ? owner.getName() : "");
        TLUserToolService svc = service();
        try {
            List<TLFunctionDefinition> pubDefs = fetchPublicDefinitions();
            TLPersonalToolProfile profile = compileProfile(userId, agentName, pubDefs, owner);
            if (profile == null) {
                return createMsg().setParam(RESULT, true)
                        .setParam(AI_P_FUNCTIONDEFS, new ArrayList<>());
            }
            String key = turnKey(msg, userId, agentName);
            if (key != null) turnProfiles.put(key, profile);
            return createMsg().setParam(RESULT, true)
                    .setParam(AI_P_FUNCTIONDEFS, profile.getDefinitions());
        } catch (Throwable t) {
            putLog("编译个性化工具集失败，返回空工具集: " + t, LogLevel.ERROR);
            return createMsg().setParam(RESULT, true)
                    .setParam(AI_P_FUNCTIONDEFS, new ArrayList<>());
        }
    }

    private TLMsg delegateDefinitions() {
        if (publicManager == null)
            return createMsg().setParam(RESULT, true).setParam(AI_P_FUNCTIONDEFS, new ArrayList<>());
        TLMsg r = putMsg(publicManager, createMsg().setAction(AGENT_GETFUNCTIONDEFS));
        return r != null ? r
                : createMsg().setParam(RESULT, true).setParam(AI_P_FUNCTIONDEFS, new ArrayList<>());
    }

    @SuppressWarnings("unchecked")
    private List<TLFunctionDefinition> fetchPublicDefinitions() {
        List<TLFunctionDefinition> out = new ArrayList<>();
        if (publicManager == null) return out;
        try {
            TLMsg r = putMsg(publicManager, createMsg().setAction(AGENT_GETFUNCTIONDEFS));
            if (r == null) return out;
            List<TLFunctionDefinition> defs =
                    (List<TLFunctionDefinition>) r.getListParam(AI_P_FUNCTIONDEFS, null);
            if (defs != null) out.addAll(defs);
        } catch (Exception e) {
            putLog("读取公共工具定义失败: " + e, LogLevel.WARN);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private TLMsg resolveToolCallsAction(TLMsg msg) {
        List<TLToolCall> calls = (List<TLToolCall>) msg.getListParam(AI_P_TOOLCALLS, null);
        if (calls == null) calls = new ArrayList<>();
        if (!isPersonalizationOn()) return delegateResolve(calls, msg);
        String userId = ctx(msg, "userId", "default");
        String agentName = ctx(msg, "agentName", owner != null ? owner.getName() : "");
        String key = turnKey(msg, userId, agentName);
        TLPersonalToolProfile profile = key == null ? null : turnProfiles.get(key);
        if (profile == null) {
            try {
                profile = compileProfile(userId, agentName, fetchPublicDefinitions(), owner);
                if (profile != null && key != null) turnProfiles.put(key, profile);
            } catch (Throwable t) {
                putLog("解析工具调用时编译工具集失败: " + t, LogLevel.ERROR);
                profile = null;
            }
        }
        List<TLToolExecutor.ToolTask> tasks = profile == null
                ? new ArrayList<>() : resolveCallsForProfile(calls, profile, msg);
        return createMsg().setParam(RESULT, true).setParam("tasks", tasks);
    }

    private TLMsg delegateResolve(List<TLToolCall> calls, TLMsg msg) {
        if (publicManager == null)
            return createMsg().setParam(RESULT, true).setParam("tasks", new ArrayList<>());
        TLMsg req = createMsg().setAction(AGENT_RESOLVETOOLCALLS)
                .setParam(AI_P_TOOLCALLS, calls);
        if (msg != null) {
            copyContext(msg, req);
        }
        TLMsg r = putMsg(publicManager, req);
        return r != null ? r
                : createMsg().setParam(RESULT, true).setParam("tasks", new ArrayList<>());
    }

    private static void copyContext(TLMsg from, TLMsg to) {
        if (from == null || to == null) return;
        for (String k : new String[]{"userId", AI_P_SESSIONID, "rootSessionId", AI_P_ROUNDID, "agentName"}) {
            if (from.containsParam(k)) to.setParam(k, from.getParam(k));
        }
    }

    // ======================== 个人工具集编译 ========================

    static String publicToolAssetId(String functionName) {
        return "public:tool:" + functionName;
    }

    @SuppressWarnings("unchecked")
    TLPersonalToolProfile compileProfile(String userId, String agentName,
                                         List<TLFunctionDefinition> publicDefs, TLAiAgent host) {
        TLUserToolService svc = service();
        if (svc == null) return null;
        Map<String, Boolean> prefs = svc.loadPrefMap(userId);
        List<TLPersonalAsset> assets = svc.loadPersonalAssets(userId);
        Set<String> borrowed = fetchBorrowedPublicToolNames();

        List<TLFunctionDefinition> defs = new ArrayList<>();
        Set<String> allowedPublic = new LinkedHashSet<>();
        Map<String, TLPersonalToolBinding> personalBindings = new LinkedHashMap<>();
        if (publicDefs != null) {
            for (TLFunctionDefinition def : publicDefs) {
                if (def == null || def.getName() == null) continue;
                String fn = def.getName();
                // 注册中心借用的公共工具按必选处理（同 request_clarification，不受用户开关影响）
                if (AGENT_REQUESTCLARITY.equals(fn) || borrowed.contains(fn)) {
                    defs.add(def);
                    allowedPublic.add(fn);
                    continue;
                }
                String assetId = publicToolAssetId(fn);
                if (!svc.publicToolEffectiveEnabled(fn, assetId, prefs)) continue;
                defs.add(def);
                allowedPublic.add(fn);
            }
        }
        Set<String> used = new LinkedHashSet<>(allowedPublic);
        List<TLPersonalAsset> mcpAssets = new ArrayList<>();
        List<TLPersonalAsset> agentAssets = new ArrayList<>();

        for (TLPersonalAsset asset : assets) {
            if (asset == null || !asset.isActive()) continue;
            if (!svc.isKindAllowed(asset.kind)) continue;
            if (asset.functionName == null || asset.functionName.isEmpty()) continue;
            if (KIND_SKILL.equals(asset.kind)) {
                if (used.contains(asset.functionName)) {
                    putLog("个人 Skill 与已有工具同名已隐藏，请改名: " + asset.functionName, LogLevel.WARN);
                    continue;
                }
                Path root = svc.personalSkillDir(userId, asset.functionName);
                if (!Files.isDirectory(root.resolve("scripts"))) {
                    putLog("个人 Skill 目录缺失，跳过: " + asset.functionName + " (" + root + ")", LogLevel.WARN);
                    continue;
                }
                TLPersonalSkillAdapter adapter = new TLPersonalSkillAdapter(moduleFactory, asset, root);
                adapter.setUserToolManager(this);
                String desc = asset.description != null && !asset.description.isEmpty()
                        ? asset.description : asset.functionName;
                TLPersonalToolBinding b = new TLPersonalToolBinding(
                        asset.functionName, desc, "skill", SKILL_EXECUTE, adapter, null, 0L,
                        TLPersonalToolBinding.SCOPE_PERSONAL, KIND_SKILL, asset.assetId, asset.version,
                        TLPersonalToolBinding.personalApprovalIdentity(KIND_SKILL, asset.assetId),
                        true, TLPersonalSkillAdapter.scriptParameterSchema());
                b.displayName = personalDisplayName(asset, asset.functionName);
                defs.add(TLFunctionDefinition.fromSkill(asset.functionName, desc,
                        TLPersonalSkillAdapter.scriptParameterSchema()));
                personalBindings.put(asset.functionName, b);
                used.add(asset.functionName);
            } else if (KIND_MCP.equals(asset.kind)) {
                if (used.contains(asset.functionName)) {
                    putLog("个人 MCP 与已有工具同名已隐藏，请改名: " + asset.functionName, LogLevel.WARN);
                    continue;
                }
                mcpAssets.add(asset);
            } else if (KIND_AGENT.equals(asset.kind)) {
                agentAssets.add(asset);
            }
        }
        for (TLPersonalAsset asset : mcpAssets) {
            TLPersonalMcpAdapter adapter = svc.obtainMcpAdapter(userId, asset);
            if (adapter == null) continue;
            adapter.setUserToolManager(this);
            TLMsg probe = null;
            try {
                probe = putMsg(adapter, createMsg().setAction(AGENT_GETTOOLDEFS));
            } catch (Exception e) {
                putLog("个人 MCP 探活异常: " + asset.functionName + " " + e, LogLevel.WARN);
            }
            if (probe == null || !probe.parseBoolean(RESULT, false)) {
                putLog("个人 MCP 不可用（跳过本轮）: " + asset.functionName
                        + (probe != null ? " - " + probe.getStringParam("error", "") : ""), LogLevel.WARN);
                continue;
            }
            List<TLFunctionDefinition> mdefs = (List<TLFunctionDefinition>)
                    probe.getListParam(AI_P_FUNCTIONDEFS, null);
            Map<String, String> routes = (Map<String, String>)
                    probe.getMapParam(AI_P_TOOLROUTES, null);
            if (mdefs == null || mdefs.isEmpty()) continue;
            for (TLFunctionDefinition d : mdefs) {
                if (d == null || d.getName() == null) continue;
                String fn = d.getName();
                if (used.contains(fn)) {
                    putLog("个人 MCP 工具名冲突已跳过: " + fn + " (asset=" + asset.assetId + ")",
                            LogLevel.WARN);
                    continue;
                }
                String nativeName = routes != null ? routes.get(fn) : null;
                if (nativeName == null || nativeName.isEmpty()) nativeName = fn;
                TLPersonalToolBinding b = new TLPersonalToolBinding(
                        fn, d.getDescription() != null ? d.getDescription() : fn,
                        "mcp", MCP_CALLTOOL, adapter, nativeName, 0L,
                        TLPersonalToolBinding.SCOPE_PERSONAL, KIND_MCP, asset.assetId, asset.version,
                        TLPersonalToolBinding.personalApprovalIdentity(KIND_MCP, asset.assetId),
                        true, null);
                b.displayName = personalDisplayName(asset, fn);
                defs.add(d);
                personalBindings.put(fn, b);
                used.add(fn);
            }
        }
        // 个人 Agent：用当前（不含个人 Agent 的）视图作为调用者生效集，防递归
        TLPersonalToolProfile callerProfile = new TLPersonalToolProfile(
                userId, agentName, defs, personalBindings, allowedPublic, borrowed);
        for (TLPersonalAsset asset : agentAssets) {
            if (asset == null || asset.functionName == null || asset.functionName.isEmpty()) continue;
            if (used.contains(asset.functionName)) {
                putLog("个人 Agent 与已有工具同名已隐藏，请改名: " + asset.functionName, LogLevel.WARN);
                continue;
            }
            String desc = asset.description != null && !asset.description.isEmpty()
                    ? asset.description : asset.functionName;
            TLPersonalAgentAdapter adapter = new TLPersonalAgentAdapter(
                    moduleFactory, host, asset, callerProfile);
            adapter.setUserToolManager(this);
            TLPersonalToolBinding b = new TLPersonalToolBinding(
                    asset.functionName, desc, "agent", PERSONAL_AGENT_EXECUTE, adapter, null, 0L,
                    TLPersonalToolBinding.SCOPE_PERSONAL, KIND_AGENT, asset.assetId, asset.version,
                    TLPersonalToolBinding.personalApprovalIdentity(KIND_AGENT, asset.assetId),
                    true, TLPersonalAgentAdapter.delegateParameterSchema());
            b.displayName = personalDisplayName(asset, asset.functionName);
            defs.add(TLFunctionDefinition.fromSkill(asset.functionName, desc,
                    TLPersonalAgentAdapter.delegateParameterSchema()));
            personalBindings.put(asset.functionName, b);
            used.add(asset.functionName);
        }
        return new TLPersonalToolProfile(userId, agentName, defs, personalBindings, allowedPublic, borrowed);
    }

    // ======================== ToolTask 解析（公共委托通用管理器） ========================

    @SuppressWarnings("unchecked")
    List<TLToolExecutor.ToolTask> resolveCallsForProfile(List<TLToolCall> toolCalls,
                                                         TLPersonalToolProfile profile,
                                                         TLMsg ctx) {
        if (toolCalls == null || toolCalls.isEmpty()) return new ArrayList<>();
        TLToolExecutor.ToolTask[] slots = new TLToolExecutor.ToolTask[toolCalls.size()];
        List<TLToolCall> publicCalls = new ArrayList<>();
        List<Integer> publicSlots = new ArrayList<>();
        for (int i = 0; i < toolCalls.size(); i++) {
            TLToolCall tc = toolCalls.get(i);
            if (tc == null) {
                slots[i] = invalidNameTask(null);
                continue;
            }
            String fn = tc.getFunctionName();
            boolean special = fn == null || fn.isEmpty() || tc.isArgumentsInvalid()
                    || AGENT_REQUESTCLARITY.equals(fn);
            if (special) {
                publicCalls.add(tc);
                publicSlots.add(i);
                continue;
            }
            if (profile != null && profile.isPublicAllowed(fn)) {
                publicCalls.add(tc);
                publicSlots.add(i);
                continue;
            }
            TLPersonalToolBinding b = profile == null ? null : profile.getBinding(fn);
            if (b != null) {
                slots[i] = resolvePersonalCall(tc, profile, fn, b);
                continue;
            }
            slots[i] = unknownFunctionTask(tc, fn);
        }
        if (!publicCalls.isEmpty()) {
            List<TLToolExecutor.ToolTask> delegated = null;
            if (publicManager != null) {
                try {
                    TLMsg req = createMsg().setAction(AGENT_RESOLVETOOLCALLS)
                            .setParam(AI_P_TOOLCALLS, publicCalls);
                    if (ctx != null) copyContext(ctx, req);
                    TLMsg r = putMsg(publicManager, req);
                    if (r != null) delegated =
                            (List<TLToolExecutor.ToolTask>) r.getListParam("tasks", null);
                } catch (Exception e) {
                    putLog("公共工具调用解析失败: " + e, LogLevel.WARN);
                }
            }
            for (int j = 0; j < publicSlots.size(); j++) {
                TLToolCall tc = publicCalls.get(j);
                TLToolExecutor.ToolTask t = (delegated != null && j < delegated.size())
                        ? delegated.get(j) : null;
                if (t == null) t = unknownFunctionTask(tc, tc == null ? null : tc.getFunctionName());
                slots[publicSlots.get(j)] = t;
            }
        }
        List<TLToolExecutor.ToolTask> out = new ArrayList<>();
        for (TLToolExecutor.ToolTask t : slots) if (t != null) out.add(t);
        return out;
    }

    @SuppressWarnings("unchecked")
    private TLToolExecutor.ToolTask resolvePersonalCall(TLToolCall tc, TLPersonalToolProfile profile,
                                                       String fn, TLPersonalToolBinding b) {
        if (!b.enabled || b.module == null) return unknownFunctionTask(tc, fn);
        TLUserToolService svc = service();
        if (svc != null) {
            String err = svc.validatePersonalAsset(profile.userId, b.assetId, b.assetVersion, b.kind);
            if (err != null) {
                putLog("个人工具调用前复核失败: " + fn + " - " + err, LogLevel.WARN);
                return precomputedTask(tc, fn, "Error: " + err);
            }
        }
        Map<String, Object> toolArgs = tc.getArguments() instanceof Map
                ? new LinkedHashMap<>((Map<String, Object>) tc.getArguments())
                : new LinkedHashMap<>();
        if ("skill".equals(b.type) && b.module != null) {
            try {
                TLMsg v = putMsg(b.module, createMsg().setAction(SKILL_VALIDATE)
                        .setParam(AI_P_SKILLINPUT, toolArgs));
                if (v != null && !v.parseBoolean(RESULT, false)) {
                    String e = v.getStringParam("error", "unknown");
                    putLog("个人 Skill 参数校验失败: " + fn + " - " + e, LogLevel.WARN);
                    return precomputedTask(tc, fn, "Validation error: " + e);
                }
            } catch (Exception e) {
                putLog("个人 Skill 参数校验异常: " + fn + " " + e, LogLevel.WARN);
            }
        }
        String action = MCP_CALLTOOL.equals(b.action) ? MCP_CALLTOOL : b.action;
        TLToolExecutor.ToolTask task = new TLToolExecutor.ToolTask(
                tc.getId(), b.module, action, toolArgs);
        task.timeoutMs = b.timeoutMs;
        task.type = b.type;
        task.functionName = fn;
        task.displayName = b.displayName != null && !b.displayName.trim().isEmpty()
                ? b.displayName.trim() : fn;
        task.policy = TLToolManager.policyForModule(b.module, b.type);
        if (MCP_CALLTOOL.equals(action)) task.nativeName = b.nativeName;
        task.authExempt = true;
        if (TLPersonalToolBinding.KIND_SKILL.equals(b.kind)
                || TLPersonalToolBinding.KIND_MCP.equals(b.kind)) {
            task.requiresApproval = true;
            task.approvalRuleId = b.approvalIdentity;
            task.approvalDescription = "个人" + (KIND_SKILL.equals(b.kind) ? " Skill" : " MCP")
                    + " 工具执行需要审批: " + fn;
        }
        return task;
    }

    private static String personalDisplayName(TLPersonalAsset asset, String fallback) {
        if (asset != null && asset.name != null && !asset.name.trim().isEmpty())
            return asset.name.trim();
        return fallback;
    }

    private TLToolExecutor.ToolTask unknownFunctionTask(TLToolCall tc, String fn) {
        putLog("Function not found: " + fn, LogLevel.WARN);
        TLToolExecutor.ToolTask t = new TLToolExecutor.ToolTask(
                tc == null ? null : tc.getId(), null, SKILL_EXECUTE, new LinkedHashMap<>());
        t.precomputedOutput = "Error: Function not found: " + fn;
        t.functionName = "unknown_function";
        return t;
    }

    private TLToolExecutor.ToolTask invalidNameTask(TLToolCall tc) {
        TLToolExecutor.ToolTask t = new TLToolExecutor.ToolTask(
                tc == null ? null : tc.getId(), null, SKILL_EXECUTE, new LinkedHashMap<>());
        t.precomputedOutput = "Error: tool_call 缺少 function.name（LLM 输出畸形），"
                + "本次未执行。请重新生成合法的工具调用。";
        t.functionName = "invalid_tool_call";
        return t;
    }

    private TLToolExecutor.ToolTask precomputedTask(TLToolCall tc, String fn, String output) {
        TLToolExecutor.ToolTask t = new TLToolExecutor.ToolTask(
                tc == null ? null : tc.getId(), null, SKILL_EXECUTE, new LinkedHashMap<>());
        t.precomputedOutput = output;
        t.functionName = fn == null || fn.isEmpty() ? "unknown_function" : fn;
        return t;
    }

    // ======================== 公共目录 / 适配器复核回调 ========================

    @SuppressWarnings("unchecked")
    private TLMsg getPublicToolCatalog() {
        if (publicManager == null)
            return createMsg().setParam(RESULT, false).setParam("error", "public tool manager not initialized");
        Map<String, String> tools = new LinkedHashMap<>();
        try {
            for (TLFunctionDefinition d : fetchPublicDefinitions()) {
                if (d == null || d.getName() == null || AGENT_REQUESTCLARITY.equals(d.getName()))
                    continue;
                tools.putIfAbsent(d.getName(), d.getDescription() != null ? d.getDescription() : "");
            }
        } catch (Throwable ignored) {}
        addNamesFromList("skills", AGENT_LISTSKILLS, tools);
        addNamesFromList("agents", AGENT_LISTAGENTS, tools);
        // 人读显示名（模块配置 displayName，未配回落函数名）：前端公共工具表优先展示它、函数名作副标题
        Map<String, String> displayNames = fetchPublicToolDisplayNames();
        Set<String> borrowed = fetchBorrowedPublicToolNames();
        List<Map<String, Object>> catalog = new ArrayList<>();
        for (Map.Entry<String, String> e : tools.entrySet()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("assetId", publicToolAssetId(e.getKey()));
            item.put("name", e.getKey());
            String dn = displayNames.get(e.getKey());
            if (dn != null && !dn.trim().isEmpty()) item.put("displayName", dn.trim());
            item.put("description", e.getValue());
            item.put("type", "tool");
            item.put("kind", "tool");
            item.put("moduleName", "");
            item.put("enabled", true);
            item.put("scope", "public");
            if (borrowed.contains(e.getKey())) item.put("mandatory", true);
            catalog.add(item);
        }
        return createMsg().setParam(RESULT, true).setParam("catalog", catalog);
    }

    /** 向通用管理器索取 函数名→人读显示名 映射（未实现/无响应返回空表，前端回落函数名）。 */
    @SuppressWarnings("unchecked")
    private Map<String, String> fetchPublicToolDisplayNames() {
        Map<String, String> out = new LinkedHashMap<>();
        if (publicManager == null) return out;
        try {
            TLMsg r = putMsg(publicManager, createMsg().setAction(AGENT_GETTOOLDISPLAYNAMES));
            if (r == null) return out;
            Object m = r.getParam("displayNames");
            if (m instanceof Map) {
                for (Map.Entry<?, ?> e : ((Map<?, ?>) m).entrySet()) {
                    if (e.getKey() != null && e.getValue() != null)
                        out.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    /** 查询内层通用管理器当前借用的公共工具函数名（未实现/无注册中心返回空集）。 */
    @SuppressWarnings("unchecked")
    private Set<String> fetchBorrowedPublicToolNames() {
        Set<String> out = new LinkedHashSet<>();
        if (publicManager == null) return out;
        try {
            TLMsg r = putMsg(publicManager, createMsg().setAction(AGENT_LISTBORROWEDTOOLS));
            if (r == null) return out;
            List<String> names = (List<String>) r.getParam("functionNames");
            if (names != null) {
                for (String n : names) {
                    if (n != null && !n.isEmpty()) out.add(n);
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    @SuppressWarnings("unchecked")
    private void addNamesFromList(String key, String action, Map<String, String> tools) {
        if (publicManager == null) return;
        try {
            TLMsg r = putMsg(publicManager, createMsg().setAction(action));
            if (r == null) return;
            List<String> names = (List<String>) r.getListParam(key, null);
            if (names != null) {
                for (String n : names) {
                    if (n != null && !n.isEmpty()) tools.putIfAbsent(n, "");
                }
            }
        } catch (Throwable ignored) {}
    }

    /** 个人适配器执行前复核回调（避免执行器感知个人工具）。 */
    String validatePersonalCall(String userId, String assetId, long version, String kind) {
        TLUserToolService svc = service();
        if (svc == null) return "用户工具服务不可用";
        return svc.validatePersonalAsset(userId, assetId, version, kind);
    }
}
