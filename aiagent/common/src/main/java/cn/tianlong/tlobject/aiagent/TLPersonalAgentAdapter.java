package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 个人 Agent 适配器：声明式个人 Agent 作为主助手可调用的工具。
 *
 * <p>可用工具 = 声明集合 ∩ 调用者当前生效工具集（只能收窄），并排除个人 Agent 自身类工具
 * 防递归。它同时充当个人 Agent 内部受限对话的工具管理器视图（响应
 * AGENT_GETFUNCTIONDEFS / AGENT_RESOLVETOOLCALLS，委托给多用户工具管理器按收窄视图解析）。
 * 实际对话由 {@link TLPersonalAgentRunner} 以通用 ChatTurn 执行，Agent 主类不感知个人 Agent。</p>
 */
public class TLPersonalAgentAdapter extends TLBaseModule implements TLAiAgentParamString {

    private final TLAiAgent host;
    private final String userId;
    private final String assetId;
    private final long assetVersion;
    private final String functionName;
    private final String description;
    private final String instruction;
    private final Set<String> declaredTools;
    private final TLPersonalToolProfile narrowedProfile;
    private TLUserToolManager userToolManager;

    public TLPersonalAgentAdapter(TLObjectFactory factory, TLAiAgent host,
                                  TLPersonalAsset asset, TLPersonalToolProfile callerProfile) {
        super("personal_agent_" + asset.assetId, factory);
        this.host = host;
        this.userId = asset.userId;
        this.assetId = asset.assetId;
        this.assetVersion = asset.version;
        this.functionName = asset.functionName;
        this.description = asset.description != null ? asset.description : asset.functionName;
        this.instruction = asset.definition != null && asset.definition.get("instruction") != null
                ? String.valueOf(asset.definition.get("instruction")) : "";
        this.declaredTools = parseTools(asset.definition == null ? null : asset.definition.get("tools"));
        TLPersonalToolProfile base = callerProfile == null
                ? new TLPersonalToolProfile(asset.userId, asset.functionName,
                        Collections.emptyList(), Collections.emptyMap(), Collections.emptySet())
                : callerProfile.withoutPersonalAgents();
        Set<String> allowed = new LinkedHashSet<>();
        for (String t : declaredTools) {
            if (base.isToolAvailable(t)) allowed.add(t);
        }
        // 公共工具注册中心借用来的必选公共工具：个人 Agent 自动继承（无需写入声明 tools）
        for (String b : base.getBorrowedPublicFunctions()) {
            if (base.isToolAvailable(b)) allowed.add(b);
        }
        this.narrowedProfile = base.narrow(allowed);
    }

    public void setUserToolManager(TLUserToolManager manager) {
        this.userToolManager = manager;
    }

    private static Set<String> parseTools(Object raw) {
        Set<String> out = new LinkedHashSet<>();
        if (raw instanceof List) {
            for (Object o : (List<?>) raw) {
                if (o != null && !String.valueOf(o).trim().isEmpty())
                    out.add(String.valueOf(o).trim());
            }
        } else if (raw instanceof String) {
            for (String s : String.valueOf(raw).split("[;,\\s]+")) {
                if (!s.trim().isEmpty()) out.add(s.trim());
            }
        }
        return out;
    }

    public static Map<String, Object> delegateParameterSchema() {
        Map<String, Object> schema = new LinkedHashMap<>();
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("type", "string");
        task.put("description", "要交给该个人 Agent 处理的任务描述");
        task.put("required", true);
        schema.put("task", task);
        return schema;
    }

    public String getFunctionName() { return functionName; }
    public String getDescription() { return description; }
    public String getUserId() { return userId; }
    public String getAssetId() { return assetId; }
    public long getAssetVersion() { return assetVersion; }
    public TLAiAgent getHost() { return host; }
    public Set<String> getDeclaredTools() { return Collections.unmodifiableSet(declaredTools); }
    public TLPersonalToolProfile getNarrowedProfile() { return narrowedProfile; }

    @Override
    protected TLBaseModule init() {
        return this;
    }

    @Override
    @SuppressWarnings("unchecked")
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        if (msg == null || msg.getAction() == null) return null;
        String action = msg.getAction();
        if (SKILL_VALIDATE.equals(action)) {
            Map<String, Object> input = msg.getMapParam(AI_P_SKILLINPUT, Collections.emptyMap());
            Object task = input == null ? null : input.get("task");
            if (task == null || String.valueOf(task).trim().isEmpty())
                return createMsg().setParam(RESULT, false).setParam("error", "缺少必填参数: task");
            return createMsg().setParam(RESULT, true);
        }
        if (AGENT_GETFUNCTIONDEFS.equals(action)) {
            return createMsg().setParam(RESULT, true)
                    .setParam(AI_P_FUNCTIONDEFS, narrowedProfile.getDefinitions());
        }
        if (AGENT_RESOLVETOOLCALLS.equals(action)) {
            List<TLToolCall> calls = (List<TLToolCall>) msg.getListParam(AI_P_TOOLCALLS, null);
            List<TLToolExecutor.ToolTask> tasks = userToolManager == null
                    ? new ArrayList<>()
                    : userToolManager.resolveCallsForProfile(calls == null ? new ArrayList<>() : calls,
                    narrowedProfile, msg);
            return createMsg().setParam(RESULT, true).setParam("tasks", tasks);
        }
        if (PERSONAL_AGENT_EXECUTE.equals(action)) {
            try {
                if (userToolManager != null) {
                    String gateErr = userToolManager.validatePersonalCall(userId, assetId,
                            assetVersion, TLUserToolService.KIND_AGENT);
                    if (gateErr != null) {
                        return failAgentResult("Error: " + gateErr);
                    }
                }
                Map<String, Object> input = msg.getMapParam(AI_P_SKILLINPUT, null);
                String task = null;
                if (input != null && input.get("task") != null)
                    task = String.valueOf(input.get("task"));
                if (task == null || task.trim().isEmpty())
                    task = msg.getStringParam(AI_P_USERMESSAGE, "");
                if (host == null) {
                    return failAgentResult("Error: personal agent host unavailable");
                }
                return TLPersonalAgentRunner.run(this, host, functionName, description,
                        instruction, narrowedProfile, task, msg);
            } catch (Throwable t) {
                return failAgentResult("Error: personal agent failed: "
                        + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName()));
            }
        }
        if (SKILL_GETINFO.equals(action)) {
            return createMsg().setParam(AI_P_SKILLNAME, functionName)
                    .setParam(AI_P_SKILLDESCRIPTION, description)
                    .setParam(AI_P_SKILLPARAMS, delegateParameterSchema());
        }
        return null;
    }

    /** 个人 Agent 失败返回：带标准失败信封（agent 类型工具边界要求）。 */
    private TLMsg failAgentResult(String text) {
        TLMsg m = createMsg().setParam(RESULT, false).setParam(AI_P_SKILLOUTPUT, text);
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("agent", functionName == null || functionName.isEmpty() ? "personal_agent" : functionName);
        m.setParam(AI_P_AGENTRESULT, TLAgentResult.build(TLAgentResult.STATUS_FAILED,
                text, null, null, null,
                TLAgentResult.error(ERRORCODE_AGENT, text, false), meta, null));
        return m;
    }
}
