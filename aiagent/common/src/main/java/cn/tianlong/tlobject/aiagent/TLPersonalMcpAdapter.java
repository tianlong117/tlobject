package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.aiagent.mcp.TLMcpAgent;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.HashMap;
import java.util.Map;

/**
 * 个人 MCP 适配器：包装一个不属于工厂注册表的 standalone {@link TLMcpAgent} 实例。
 *
 * <p>每个 (用户, 个人 MCP 资产, 版本) 独占一个实例/连接/进程；
 * 对上层提供与公共 MCP 相同的工具契约（AGENT_GETTOOLDEFS 返回 defs + routes，
 * MCP_CALLTOOL 转发 callTool）。连接复用/空闲回收/配额由 TLUserToolService 管理。</p>
 */
public class TLPersonalMcpAdapter extends TLBaseModule implements TLAiAgentParamString {

    private final String userId;
    private final String assetId;
    private final long assetVersion;
    private final String functionName;
    private final String description;
    private final TLMcpAgent mcpAgent;
    private volatile long lastUsedAt = System.currentTimeMillis();
    private TLUserToolManager userToolManager;

    public void setUserToolManager(TLUserToolManager manager) {
        this.userToolManager = manager;
    }

    public TLPersonalMcpAdapter(TLObjectFactory factory, TLPersonalAsset asset,
                                HashMap<String, String> mcpParams) {
        super("personal_mcp_" + asset.assetId, factory);
        this.userId = asset.userId;
        this.assetId = asset.assetId;
        this.assetVersion = asset.version;
        this.functionName = asset.functionName;
        this.description = asset.description != null ? asset.description : asset.functionName;
        this.mcpAgent = new TLMcpAgent(asset.functionName, factory);
        if (mcpParams != null) {
            // 个人 MCP 一律惰性连接：首次需要工具（编辑快照/调用）时才起进程/握手
            mcpParams.put("lazyConnect", "true");
            // standalone 实例不读全局配置目录的同名 agent 配置
            mcpParams.put("autoConfig", "false");
            this.mcpAgent.start(null, mcpParams);
        }
    }

    public String getUserId() { return userId; }
    public String getAssetId() { return assetId; }
    public long getAssetVersion() { return assetVersion; }
    public String getFunctionName() { return functionName; }
    public long getLastUsedAt() { return lastUsedAt; }
    public TLMcpAgent getMcpAgent() { return mcpAgent; }

    @Override
    protected TLBaseModule init() {
        return this;
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        lastUsedAt = System.currentTimeMillis();
        String action = msg == null ? null : msg.getAction();
        if (action == null) return null;
        if (userToolManager != null && (AGENT_GETTOOLDEFS.equals(action)
                || MCP_CALLTOOL.equals(action)
                || MCP_LISTTOOLS.equals(action) || MCP_REFRESHTOOLS.equals(action))) {
            // H-54：守卫扩到所有触碰 mcpAgent 的 action（旧实现漏掉 LISTTOOLS/REFRESHTOOLS 可绕过校验）
            String gateErr = userToolManager.validatePersonalCall(userId, assetId,
                    assetVersion, TLUserToolService.KIND_MCP);
            if (gateErr != null) {
                return createMsg().setParam(RESULT, false)
                        .setParam(AI_P_SKILLOUTPUT, "Error: " + gateErr)
                        .setParam("error", gateErr);
            }
        }
        try {
            if (AGENT_GETTOOLDEFS.equals(action)) {
                // H-55：透传原消息（保留 systemParams：userId/sessionId/rootSessionId/roundId）；
                // 旧实现新建消息丢失全部系统参数
                return putMsg(mcpAgent, msg);
            }
            if (MCP_CALLTOOL.equals(action)) {
                // ToolExecutor 已把 nativeName 放在 AI_P_TOOLNAME、参数放在 AI_P_TOOLARGUMENTS，
                // 并携带 system userId/sessionId 等；mcpAgent.handleCallTool 直接消费。
                return putMsg(mcpAgent, msg);
            }
            if (AGENT_GETDESCRIPTION.equals(action)) {
                return createMsg().setParam(RESULT, true)
                        .setParam(AI_P_AGENTDESCRIPTION, description);
            }
            if ("close".equals(action)) {
                close();
                return createMsg().setParam(RESULT, true);
            }
            if (MCP_REFRESHTOOLS.equals(action) || MCP_LISTTOOLS.equals(action)) {
                return putMsg(mcpAgent, msg);
            }
            return null;
        } catch (Throwable t) {
            try {
                putLog("Personal MCP adapter error: " + t, LogLevel.WARN);
            } catch (Throwable ignored) {}
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "Error: personal MCP error: " + t.getMessage());
        }
    }

    /** 关闭私有 MCP 连接与子进程；幂等。 */
    public void close() {
        try {
            mcpAgent.close();
        } catch (Throwable t) {
            try { putLog("Personal MCP close error: " + t, LogLevel.WARN); } catch (Throwable ignored) {}
        }
    }
}
