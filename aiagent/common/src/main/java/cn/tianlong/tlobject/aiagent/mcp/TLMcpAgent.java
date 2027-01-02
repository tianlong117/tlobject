package cn.tianlong.tlobject.aiagent.mcp;

import cn.tianlong.tlobject.aiagent.*;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.utils.TLDataUtils;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * MCP Agent——MCP Server 的轻量桥接模块。
 *
 * 不作为完整的 AI Agent（无 LLM、无 Context、无 Memory），只做协议翻译：
 * LLM function call → MCP tools/call。
 *
 * 在主控 Agent 的 <agents> 段中配置，type="mcp" 声明其行为模式。
 * 每个 MCP Agent 实例管理一条到 MCP Server 的连接（stdio 或 SSE），
 * 将从 tools/list 发现的全部 tool 作为 function definitions 暴露给主控。
 *
 * 创建日期：2026/7/7
 * 作者:tianlong
 */
public class TLMcpAgent extends TLBaseModule implements TLAiAgentParamString, IAgentCapable {

    // ======================== 配置字段 ========================

    /** Transport 类型：stdio 或 sse */
    private String transportType;

    /** stdio: 启动命令（如 npx, node） */
    private String command;

    /** stdio: 命令参数（空格分隔，在 myConfig 中解析为数组） */
    private String argsString;

    /** stdio: 额外环境变量（JSON 对象或 KEY=VALUE;...）；个人 MCP 用于注入模板/凭据 */
    private Map<String, String> envVars;

    /** sse: MCP Server URL */
    private String url;

    /** Agent 描述（来自 XML description 属性） */
    private String agentDescription;

    /** 工具白名单（逗号分隔），为空则全部暴露 */
    private String toolFilter;

    /** true = filesystem 类 MCP：相对路径按 {userId}/ 重写，跨用户拒绝（默认 false 保持旧行为） */
    private boolean userWorkspaceScoped = false;

    /** MCP server 的根目录（与 server-filesystem 的 args 根一致；空 = tlobject.workspaceRoot） */
    private String pathRoot;

    /**
     * 是否惰性连接（默认 true）：init() 只创建 transport 不启动子进程/不握手，
     * 首次需要工具（AGENT_GETTOOLDEFS / listTools / callTool）时再由 ensureInitialized() 连接。
     * 避免启动时同步 spawn npx 等子进程拖慢应用启动；配 lazyConnect="false" 可恢复启动即连接。
     */
    private boolean lazyConnect = true;

    /** SSE transport 运行时 SSRF 守卫（个人 MCP 远程 URL 使用：禁重定向 + 连接时复查解析 IP） */
    // P2-1：SSE 远程 MCP 默认开启 SSRF 守卫（禁重定向 + 每次连接 DNS 复查）；访问内网/本机 MCP
    // 需显式 ssrfAllowPrivate=true，确需关闭（仅限可信内网部署）可配 ssrfGuard=false
    private boolean ssrfGuard = true;
    private boolean ssrfAllowPrivate = false;

    // ======================== 运行时字段 ========================

    /** Transport 实例 */
    private McpTransport transport;

    /** 已发现的工具：toolName → McpTool。整表替换（refreshTools 构建新表后原子换引用，不原地 clear） */
    private volatile Map<String, McpTool> tools;

    /** function name → toolName（用于路由，functionName = agentName_toolName）。与 tools 同步整表替换 */
    private volatile Map<String, String> functionNameToTool;

    /** JSON-RPC 工具 */
    private McpJsonRpc jsonRpc;

    /** 是否已初始化（连接成功 + tools 发现） */
    private volatile boolean initialized = false;
    /** 连接代次（每次 connectInternal 成功 +1；2026-12-30：callTool 失败后只在代次未变时断开，
     *  避免杀掉并发 ensureInitialized 刚重建的连接） */
    private volatile long connectGeneration = 0L;

    /** 当前 Agent 名称 */
    private String agentName;

    /** MCP 客户端标识（连接握手用，init/重连共用） */
    private String clientName;
    private String clientVersion;

    /** 惰性重连退避间隔（毫秒），防每次被访问都重试形成风暴 */
    private long retryIntervalMs = 60_000;
    private volatile long lastConnectAttempt;

    /**
     * 单次响应读超时（毫秒，0=不限；-1=用 transport 默认）。
     * 未配置时：SSE 沿用 OkHttp 默认 120s；stdio 不限（长任务工具不被打断）。
     * 长耗时 MCP 工具（构建/抓取）可调大或设 0；卡死的 Server 可设小值让它被强杀重连。
     */
    private long readTimeoutMs = -1L;

    // ======================== 构造函数 ========================

    public TLMcpAgent() {
        super();
        this.functionNameToTool = new ConcurrentHashMap<>();
    }

    public TLMcpAgent(String name) {
        super(name);
        this.functionNameToTool = new ConcurrentHashMap<>();
    }

    public TLMcpAgent(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
        this.functionNameToTool = new ConcurrentHashMap<>();
    }

    // ======================== 生命周期 ========================

    @Override
    protected void setModuleParams() {
        if (params != null) {
            if (params.get("transport") != null)
                transportType = params.get("transport");
            if (params.get("command") != null)
                command = params.get("command");
            if (params.get("args") != null)
                argsString = params.get("args");
            if (params.get("env") != null)
                envVars = parseEnvVars(params.get("env"));
            if (params.get("url") != null)
                url = params.get("url");
            if (params.get("description") != null)
                agentDescription = params.get("description");
            if (params.get("tools") != null)
                toolFilter = params.get("tools");
            if (params.get("userWorkspaceScoped") != null)
                userWorkspaceScoped = Boolean.parseBoolean(params.get("userWorkspaceScoped"));
            if (params.get("pathRoot") != null)
                pathRoot = params.get("pathRoot");
            if (params.get("lazyConnect") != null)
                lazyConnect = Boolean.parseBoolean(params.get("lazyConnect"));
            if (params.get("ssrfGuard") != null)
                ssrfGuard = Boolean.parseBoolean(params.get("ssrfGuard"));
            if (params.get("ssrfAllowPrivate") != null)
                ssrfAllowPrivate = Boolean.parseBoolean(params.get("ssrfAllowPrivate"));
            if (params.get("retryIntervalMs") != null) {
                try { retryIntervalMs = Long.parseLong(params.get("retryIntervalMs")); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("readTimeoutMs") != null) {
                try { readTimeoutMs = Long.parseLong(params.get("readTimeoutMs")); }
                catch (NumberFormatException ignored) {}
            }
        }
    }

    /** 解析 env 参数：JSON 对象 {"K":"V"} 或分号分隔 K=V;K2=V2。 */
    private Map<String, String> parseEnvVars(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        String s = raw.trim();
        Map<String, String> out = new LinkedHashMap<>();
        if (s.startsWith("{")) {
            try {
                Map<String, Object> parsed = new Gson().fromJson(s,
                        new TypeToken<Map<String, Object>>() {}.getType());
                if (parsed != null) {
                    for (Map.Entry<String, Object> e : parsed.entrySet()) {
                        if (e.getKey() != null && e.getValue() != null)
                            out.put(e.getKey(), String.valueOf(e.getValue()));
                    }
                }
            } catch (Exception e) {
                putLog("MCP Agent [" + name + "]: env JSON 解析失败，忽略 env", LogLevel.WARN);
                return null;
            }
        } else {
            for (String part : s.split(";")) {
                int eq = part.indexOf('=');
                if (eq > 0) out.put(part.substring(0, eq).trim(), part.substring(eq + 1));
            }
        }
        return out.isEmpty() ? null : out;
    }

    /**
     * 解析 args 参数：支持 JSON 数组格式（如 ["-y", "@pkg"]，参数含空格时用），
     * 否则按空格分割（兼容旧配置）。
     */
    private String[] parseArgs(String argsString) {
        if (argsString == null || argsString.trim().isEmpty()) return new String[0];
        String s = argsString.trim();
        if (s.startsWith("[")) {
            try {
                java.util.List<String> list = new Gson().fromJson(s,
                        new TypeToken<java.util.List<String>>() {}.getType());
                if (list != null && !list.isEmpty()) {
                    return list.toArray(new String[0]);
                }
            } catch (Exception e) {
                putLog("MCP Agent [" + name + "]: args JSON 解析失败，回退空格分割: " + argsString, LogLevel.WARN);
            }
        }
        return s.split("\\s+");
    }

    @Override
    protected TLBaseModule init() {
        this.agentName = name;
        this.tools = new ConcurrentHashMap<>();
        this.jsonRpc = new McpJsonRpc();

        // 创建 transport
        if ("sse".equalsIgnoreCase(transportType)) {
            if (url == null || url.isEmpty()) {
                putLog("MCP Agent [" + agentName + "]: SSE transport requires 'url' parameter", LogLevel.ERROR);
                return this;
            }
            long sseTimeout = readTimeoutMs >= 0 ? readTimeoutMs : 120_000L;
            transport = new SseMcpTransport(url, sseTimeout, (msg, level) -> putLog(msg, level),
                    ssrfGuard, ssrfAllowPrivate);
        } else {
            // 默认 stdio
            if (command == null || command.isEmpty()) {
                putLog("MCP Agent [" + agentName + "]: stdio transport requires 'command' parameter", LogLevel.ERROR);
                return this;
            }
            String[] args = parseArgs(argsString);
            // 未配置 readTimeoutMs 时 stdio 保持不限时（长任务工具不被打断）
            transport = new StdioMcpTransport(command, args,
                    readTimeoutMs >= 0 ? readTimeoutMs : 0L, (msg, level) -> putLog(msg, level),
                    envVars);
        }

        // 连接并发现工具（惰性模式推迟到首次需要工具时，由 ensureInitialized() 触发）
        this.clientName = "tlobject-mcp-agent/" + agentName;
        this.clientVersion = "1.0";
        if (lazyConnect) {
            putLog("MCP Agent [" + agentName + "]: lazy connect enabled, will connect on first use",
                    LogLevel.DEBUG);
            return this;
        }
        try {
            connectInternal();
        } catch (Exception e) {
            initialized = false;
            putLog("MCP Agent [" + agentName + "]: INIT FAILED - " + e.toString()
                    + " (will retry on demand, interval " + retryIntervalMs + "ms)", LogLevel.ERROR);
        }

        return this;
    }

    /** 执行一次连接握手 + 工具发现（init 与惰性重连共用） */
    private void connectInternal() throws Exception {
        try {
            transport.connect(clientName, clientVersion);
            // tools/list 失败 = 连接不可用。不能只打个日志就 initialized=true：
            // 那样惰性重连的快速路径会直接返回，Agent 会永远拿着空/过期的工具表不再重试。
            if (!refreshTools()) {
                throw new Exception("tools/list failed after connect");
            }
        } catch (Exception e) {
            // 清掉半开连接（stdio 握手失败已自行 disconnect，重复调用幂等），等退避后整体重连
            transport.disconnect();
            throw e;
        }
        initialized = true;
        connectGeneration++;
        putLog("MCP Agent [" + agentName + "]: connected, " + tools.size() + " tools discovered", LogLevel.INFO);

        for (McpTool tool : tools.values()) {
            String funcName = agentName + "_" + tool.getName();
            functionNameToTool.put(funcName, tool.getName());
            putLog("    ▸ " + funcName + " - " + tool.getDescription(), LogLevel.DEBUG);
        }
    }

    /**
     * 惰性重连：init 失败或连接中断后，下次被主控访问时按退避间隔重试。
     * AGENT_GETTOOLDEFS / callTool / refreshTools 入口调用，
     * 避免"工具瞬间不可用"，同时退避保证不形成重试风暴。
     */
    private void ensureInitialized() {
        // 快路径无锁：并行 tool 调用都抢同一把锁会把每次调用串行化（npx 启动+握手可达数秒）
        if (initialized && transport != null && transport.isConnected()) return;
        synchronized (this) {
            // 双检：等锁期间别的线程可能已经重连成功
            if (initialized && transport != null && transport.isConnected()) return;
            long now = System.currentTimeMillis();
            if (now - lastConnectAttempt < retryIntervalMs) return;
            lastConnectAttempt = now;
            try {
                connectInternal();
            } catch (Exception e) {
                initialized = false;
                putLog("MCP Agent [" + agentName + "] reconnect failed: " + e.toString(), LogLevel.WARN);
            }
        }
    }

    @Override
    public void runStartMsg() {
        super.runStartMsg();
        if (initialized) {
            putLog("MCP Agent [" + agentName + "]: " + tools.size()
                    + " tools ready via " + transportType, LogLevel.INFO);
        } else if (lazyConnect && lastConnectAttempt == 0) {
            putLog("MCP Agent [" + agentName + "]: lazy connect enabled ("
                    + transportType + "), will connect on first use", LogLevel.INFO);
        } else {
            putLog("MCP Agent [" + agentName + "]: NOT initialized, tools unavailable", LogLevel.WARN);
        }
    }

    // ======================== 消息分发 ========================

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = null;
        switch (msg.getAction()) {
            case "callTool":
                returnMsg = handleCallTool(fromWho, msg);
                break;
            case "listTools":
                returnMsg = handleListTools(fromWho, msg);
                break;
            case "refreshTools":
                returnMsg = handleRefreshTools(fromWho, msg);
                break;
            case AGENT_GETTOOLDEFS:
                // 向 master 贡献工具定义（统一子 agent 协议）：defs + functionName→toolName 路由映射
                ensureInitialized();
                if (!initialized || transport == null || !transport.isConnected()) {
                    // 未连上必须报失败：TLToolManager 据 RESULT=false 保持 toolDefsDirty，
                    // 下次构建工具定义时重试（惰性模式首次连接失败也能在后续轮次恢复）
                    returnMsg = createMsg().setParam(RESULT, false)
                            .setParam("error", "MCP Agent [" + agentName + "] not initialized");
                    break;
                }
                returnMsg = createMsg().setParam(RESULT, true)
                        .setParam(AI_P_FUNCTIONDEFS, getToolDefinitions())
                        .setParam(AI_P_TOOLROUTES, new LinkedHashMap<>(functionNameToTool));
                break;
            case AGENT_GETDESCRIPTION:
                // 与 TLAiAgent/TLAgentGroup 对称（MCP 的 delegate 描述场景少，但协议统一）
                returnMsg = createMsg().setParam(RESULT, true)
                        .setParam(AI_P_AGENTDESCRIPTION, getAgentDescription());
                break;
            default:
                returnMsg = null;
        }
        return returnMsg;
    }

    // ======================== 给主控调用的公开方法 ========================

    /**
     * 返回所有已发现 tool 的 TLFunctionDefinition 列表，
     * 供主控 Agent 的 buildFunctionDefinitions() 使用。
     * function name 格式：{agentName}_{toolName}
     */
    @SuppressWarnings("unchecked")
    public List<TLFunctionDefinition> getToolDefinitions() {
        List<TLFunctionDefinition> defs = new ArrayList<>();
        for (McpTool tool : tools.values()) {
            String funcName = agentName + "_" + tool.getName();
            Map<String, Object> inputSchema = tool.getInputSchema();

            // MCP inputSchema 是完整的 JSON Schema: {type, properties, required, $schema}
            // TLFunctionDefinition.fromSkill() 接受 properties map 并自行包装
            // 需要提取 properties，剥离 $schema 等元数据字段
            Map<String, Object> cleanProperties = new LinkedHashMap<>();
            if (inputSchema != null && inputSchema.containsKey("properties")) {
                Map<String, Object> props = (Map<String, Object>) inputSchema.get("properties");
                if (props != null) {
                    for (Map.Entry<String, Object> entry : props.entrySet()) {
                        Map<String, Object> propDef = new LinkedHashMap<>((Map<String, Object>) entry.getValue());
                        // 移除 $schema 等 LLM API 不识别的字段
                        propDef.remove("$schema");
                        cleanProperties.put(entry.getKey(), propDef);
                    }
                }
                // 处理 MCP 的 required 数组：给对应属性标记 required=true
                if (inputSchema.containsKey("required")) {
                    Object requiredObj = inputSchema.get("required");
                    if (requiredObj instanceof List) {
                        for (String reqName : (List<String>) requiredObj) {
                            if (cleanProperties.containsKey(reqName)) {
                                Map<String, Object> propDef = (Map<String, Object>) cleanProperties.get(reqName);
                                propDef.put("required", true);
                            }
                        }
                    }
                }
            }

            TLFunctionDefinition def = TLFunctionDefinition.fromSkill(
                    funcName, tool.getDescription(), cleanProperties);
            defs.add(def);
        }
        return defs;
    }

    /**
     * 执行指定的 tool。由主控 executeToolCall() 调用。
     *
     * @param toolName 原始 MCP tool 名称（如 "read_file"）
     * @param arguments tool 输入参数
     * @return 执行结果 TLMsg
     */
    public TLMsg callTool(String toolName, Map<String, Object> arguments) {
        if (!initialized || transport == null || !transport.isConnected()) {
            ensureInitialized();  // 惰性重连（含退避），仍不可用再报错
        }
        if (!initialized || transport == null || !transport.isConnected()) {
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "Error: MCP Agent not initialized or disconnected");
        }

        McpTool tool = tools.get(toolName);
        if (tool == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "Error: MCP tool not found: " + toolName);
        }

        McpTransport usedTransport = transport;
        long usedGeneration = connectGeneration;
        try {
            Map<String, Object> callParams = jsonRpc.buildToolCallParams(toolName, arguments);
            String request = jsonRpc.buildRequest("tools/call", callParams);
            String response = usedTransport.send(request);

            // 校验响应 id 属于本次请求（传输层对 SSE 已按 id 匹配；普通 JSON 分支此前直接返回 body，
            // 错 id/通知会被当成本次工具结果）
            com.google.gson.JsonObject result = jsonRpc.parseResponse(response, jsonRpc.idOf(request));
            String output = jsonRpc.parseToolCallResult(result);
            if (jsonRpc.isToolCallError(result)) {
                // MCP result.isError=true：工具执行失败（业务/输入/API 错误），不是连接故障——
                // 不 disconnect（保持传输可用），按 RESULT=false 返回（LLM 文本不变，幂等不缓存）
                putLog("MCP tool [" + toolName + "] returned isError=true: " + output, LogLevel.WARN);
                return createMsg().setParam(RESULT, false)
                        .setParam("errorCode", "mcp_tool_error")
                        .setParam(AI_P_SKILLOUTPUT, output.isEmpty()
                                ? "Error executing MCP tool " + toolName + ": isError=true" : output)
                        .setParam(AI_P_TOOLNAME, toolName);
            }

            putLog("MCP tool [" + toolName + "] executed successfully", LogLevel.DEBUG);

            return createMsg().setParam(RESULT, true)
                    .setParam(AI_P_SKILLOUTPUT, output)
                    .setParam(AI_P_TOOLNAME, toolName);
        } catch (McpJsonRpc.McpRpcException e) {
            // 协议级错误（工具参数不合法/工具内部报错）：连接本身正常，不能触发重连
            putLog("MCP tool [" + toolName + "] rpc error: " + e, LogLevel.ERROR);
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "Error executing MCP tool " + toolName + ": " + e.getMessage())
                    .setParam(AI_P_TOOLNAME, toolName);
        } catch (Exception e) {
            putLog("MCP tool [" + toolName + "] error: " + e.toString(), LogLevel.ERROR);
            // 传输级错误（断连/超时/HTTP 错误）：标记断开，下次访问走 ensureInitialized 重连。
            // SSE 的 isConnected 只是连接旗标，服务器挂了它不会自己变 false——不在这里断开
            // 就永远走不到惰性重连分支。
            // 2026-12-30 审计：不持锁直接 disconnect 可能杀掉并发 ensureInitialized 刚建好的新连接
            // → 仅在连接代次未变（仍是本次失败的那条连接）且不阻塞 connect 的情况下断开。
            disconnectIfSameGeneration(usedTransport, usedGeneration);
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "Error executing MCP tool " + toolName + ": " + e.getMessage())
                    .setParam(AI_P_TOOLNAME, toolName);
        }
    }

    private void disconnectIfSameGeneration(McpTransport usedTransport, long generation) {
        synchronized (this) {
            if (transport == usedTransport && connectGeneration == generation) {
                initialized = false;
                try {
                    if (usedTransport != null) usedTransport.disconnect();
                } catch (Exception ignored) {}
            }
        }
    }

    /**
     * 获取 Agent 描述
     */
    public String getAgentDescription() {
        return agentDescription != null ? agentDescription : "MCP Agent: " + agentName;
    }

    /**
     * 检查是否已初始化成功
     */
    public boolean isInitialized() {
        return initialized;
    }

    /** 关闭传输（断开连接/杀 stdio 子进程树）；个人 MCP 删除/回收/用户清理时调用。幂等。 */
    public void close() {
        synchronized (this) {
            initialized = false;
            connectGeneration++;
            try {
                if (transport != null) transport.disconnect();
            } catch (Exception e) {
                putLog("MCP Agent [" + agentName + "] close error: " + e, LogLevel.WARN);
            }
        }
    }

    // ======================== 内部方法 ========================

    /**
     * 重新发现工具列表（调用 MCP tools/list）。
     *
     * @return true=发现成功（工具表已刷新）；false=失败（保留旧工具表，由调用方决定是否算连接可用）。
     *         失败时保留旧表是刻意策略：手工 refresh 遇到网络抖动不该瞬间清空工具。
     */
    private boolean refreshTools() {
        try {
            String request = jsonRpc.buildRequest("tools/list");
            String response = transport.send(request);

            com.google.gson.JsonObject result = jsonRpc.parseResponse(response, jsonRpc.idOf(request));
            List<McpTool> toolList = jsonRpc.parseToolsList(result);

            // 解析白名单
            Set<String> whitelist = null;
            if (toolFilter != null && !toolFilter.trim().isEmpty()) {
                whitelist = new HashSet<>();
                for (String name : toolFilter.split(",")) {
                    whitelist.add(name.trim());
                }
            }

            // 构建新表后整表原子替换：旧实现先 clear 再逐条 put，并发 getToolDefinitions/callTool
            // 会读到空表/半表（工具瞬间消失）
            Map<String, McpTool> newTools = new ConcurrentHashMap<>();
            Map<String, String> newRoutes = new ConcurrentHashMap<>();
            int filtered = 0;
            for (McpTool tool : toolList) {
                if (whitelist != null && !whitelist.contains(tool.getName())) {
                    filtered++;
                    continue;
                }
                newTools.put(tool.getName(), tool);
                String funcName = agentName + "_" + tool.getName();
                newRoutes.put(funcName, tool.getName());
            }
            this.tools = newTools;
            this.functionNameToTool = newRoutes;

            String msg = "MCP Agent [" + agentName + "] discovered " + toolList.size()
                    + " tools, exposed " + tools.size();
            if (filtered > 0) msg += " (filtered out " + filtered + ")";
            putLog(msg, LogLevel.DEBUG);
            return true;
        } catch (Exception e) {
            putLog("MCP Agent [" + agentName + "] tools/list failed: " + e.toString(), LogLevel.ERROR);
            return false;
        }
    }

    /**
     * 根据 function name 解析出 toolName。格式：{agentName}_{toolName}
     */
    public String getToolNameByFunctionName(String functionName) {
        return functionNameToTool.get(functionName);
    }

    // ======================== 路径作用域 ========================

    /**
     * 创建（按需）pathRoot 下当前用户的根目录。
     *
     * <p>filesystem MCP 的 write_file 不会创建父目录，也 chdir 不进不存在的目录：
     * 新用户的第一次相对路径写入会因 {@code pathRoot/{uid}} 不存在而失败。
     * 这里只保证用户根存在，嵌套目录仍由模型用 file_operation 创建（或由 MCP 自身支持）。</p>
     *
     * @return 创建后的用户根（绝对规范化路径）
     */
    static Path ensureScopedUserRoot(Path pathRoot, String userId) throws Exception {
        Path root = pathRoot.toAbsolutePath().normalize();
        Path own = root.resolve(cn.tianlong.tlobject.aiagent.TLPathSafety.safeSegment(userId, "default")).normalize();
        java.nio.file.Files.createDirectories(own);
        return own;
    }

    /**
     * 把 MCP 文件类参数改写为用户 workspace 作用域。
     * 相对路径 → {uid}/...；绝对路径在自己的 workspace 内 → 相对 root 的 {uid}/...；
     * 跨用户 → 拒绝；root 之外 → 拒绝并提示改用 file_operation。
     */
    static Map<String, Object> scopeArguments(Map<String, Object> args,
                                              String userId, Path pathRoot) throws Exception {
        if (args == null) return null;
        Path root = pathRoot.toAbsolutePath().normalize();
        String seg = cn.tianlong.tlobject.aiagent.TLPathSafety.safeSegment(userId, "default");
        Path own = root.resolve(seg).normalize();
        Map<String, Object> out = new LinkedHashMap<>(args);
        // M-A2：不再只认 path/paths/source/destination 四个键——第三方 filesystem MCP 常用的
        // file/filename/directory/target 等键名原样放行会让工作目录隔离失效。
        // 规则：① 已知路径键/名字含 path|file|dir|folder 的键 → 一律 scopeOne；
        //       ② 其他键若字符串值看起来像路径（绝对/.. /含分隔符且无空白）→ scopeOne；
        //       ③ content/text/body/data/pattern 等非路径键即使值像路径也不改写（防破坏文件内容）。
        for (Map.Entry<String, Object> en : out.entrySet()) {
            String key = en.getKey();
            if (key == null || isNonPathKey(key)) continue;
            Object v = en.getValue();
            boolean pathKey = isPathKeyName(key);
            if (v instanceof String) {
                String sv = (String) v;
                if (pathKey || looksLikePath(sv)) out.put(key, scopeOne(sv, seg, own, root));
            } else if (v instanceof List) {
                if (!pathKey) {
                    boolean anyPath = false;
                    for (Object item : (List<?>) v) {
                        if (item instanceof String && looksLikePath((String) item)) { anyPath = true; break; }
                    }
                    if (!anyPath) continue;
                }
                List<Object> rewritten = new ArrayList<>();
                for (Object item : (List<?>) v) {
                    // 保持列表等长：非 String 元素（Gson 数字→Double 等）字符串化后走同一路径转换，
                    // 旧实现静默丢弃 → 文件列表变短、模型以为传了 N 个实际只处理 M 个
                    if (item == null) { rewritten.add(null); continue; }
                    rewritten.add(scopeOne(String.valueOf(item), seg, own, root));
                }
                out.put(key, rewritten);
            }
        }
        return out;
    }

    private static final java.util.Set<String> PATH_KEYS = java.util.Set.of(
            "path", "paths", "source", "destination", "file", "files", "filename", "filepath",
            "file_path", "dir", "directory", "folder", "target", "root", "cwd", "workdir",
            "working_directory", "input", "output", "inputpath", "outputpath", "input_path",
            "output_path", "src", "dst", "sourcepath", "targetpath", "source_path", "target_path");
    private static final java.util.Set<String> NON_PATH_KEYS = java.util.Set.of(
            "content", "text", "body", "data", "pattern", "regex", "query", "prompt", "message",
            "description", "name", "title", "command", "url", "uri");

    private static boolean isPathKeyName(String key) {
        String k = key.toLowerCase(java.util.Locale.ROOT);
        if (PATH_KEYS.contains(k)) return true;
        return k.contains("path") || k.contains("file") || k.contains("dir") || k.contains("folder");
    }

    private static boolean isNonPathKey(String key) {
        String k = key.toLowerCase(java.util.Locale.ROOT);
        if (NON_PATH_KEYS.contains(k)) return true;
        return k.contains("content") || k.contains("text") || k.contains("body") || k.endsWith("data")
                || k.contains("pattern") || k.contains("regex");
    }

    /** 值看起来像文件系统路径（绝对 / 盘符 / ./ ../ / 含分隔符且无空白） */
    private static boolean looksLikePath(String s) {
        if (s == null) return false;
        String v = s.trim();
        if (v.isEmpty() || v.length() > 1024) return false;
        if (v.startsWith("/") || v.startsWith("\\") || v.startsWith("./") || v.startsWith(".\\")
                || v.startsWith("../") || v.startsWith("..\\") || v.equals("..") || v.equals("."))
            return true;
        if (v.matches("^[A-Za-z]:[\\/].*")) return true;
        if (v.contains("..\\") || v.contains("../") || v.endsWith("/..") || v.endsWith("\\..")
                || v.contains("/../") || v.contains("\\..\\")) return true;
        // 相对路径：含分隔符且不含空白（避免把带空格的自然语言 content 当路径）
        return (v.indexOf('/') >= 0 || v.indexOf('\\') >= 0)
                && !v.chars().anyMatch(Character::isWhitespace);
    }

    private static String scopeOne(String raw, String seg, Path own, Path root) throws Exception {
        if (raw == null || raw.trim().isEmpty()) return raw;
        String s = raw.trim();
        try {
            Path p = java.nio.file.Paths.get(s);
            Path abs;
            if (p.isAbsolute()) {
                abs = p.normalize().toAbsolutePath();
            } else {
                String first = p.normalize().getNameCount() > 0 ? p.normalize().getName(0).toString() : "";
                // 首段已是自己的 uid（Windows 下可能大小写不同）时直接挂 root，不再重复加 seg
                abs = sameSegment(first, seg) ? root.resolve(p).normalize() : own.resolve(p).normalize();
            }
            // 真实路径判定：workspace 内 symlink 指向 root 外/其他用户目录时，
            // 纯词法 isInside 会放行，MCP Server 读写的是链接目标。
            Path realAbs, realRoot, realOwn;
            try {
                realAbs = cn.tianlong.tlobject.aiagent.TLUserWorkspace.realPath(abs);
                realRoot = cn.tianlong.tlobject.aiagent.TLUserWorkspace.realPath(root);
                realOwn = cn.tianlong.tlobject.aiagent.TLUserWorkspace.realPath(own);
            } catch (java.io.IOException e) {
                throw new Exception("路径无法解析: " + abs);
            }
            if (isCrossUserUnderRoot(realAbs, realRoot, seg))
                throw new Exception("无权访问其他用户目录: " + realAbs);
            if (!cn.tianlong.tlobject.aiagent.TLUserWorkspace.isInside(realAbs, realOwn))
                throw new Exception("MCP 只允许访问用户工作目录，外部路径请改用 file_operation（会走审批）: " + realAbs);
            return root.relativize(abs).toString().replace('\\', '/');
        } catch (java.io.IOError e) {
            // 盘符相对路径（如 "a:b.py"）在 Windows 上 toAbsolutePath 取不到该盘工作目录即抛
            // IOError（Error 族）。不在这里收口会逃出执行器的 catch(Exception) 杀死工作线程。
            // InvalidPathException 仍按原有 unchecked 路径外抛（文案由上层统一处理）。
            throw new Exception("非法路径: " + raw);
        }
    }

    /** 按 MCP 自己的根判定跨用户（不能复用 TLUserWorkspace.baseRoot：pathRoot 可能不同） */
    private static boolean isCrossUserUnderRoot(Path abs, Path root, String seg) {
        if (!cn.tianlong.tlobject.aiagent.TLUserWorkspace.isInside(abs, root) || abs.equals(root))
            return false;
        Path rel = root.relativize(abs);
        return rel.getNameCount() > 0 && !sameSegment(rel.getName(0).toString(), seg);
    }

    /** 路径段比较：Windows 大小写不敏感（Path.equals），POSIX 保持敏感——与 TLUserWorkspace.sameSegment 一致 */
    private static boolean sameSegment(String a, String b) {
        return java.nio.file.Paths.get(a).equals(java.nio.file.Paths.get(b));
    }

    // ======================== 消息处理方法 ========================

    private TLMsg handleCallTool(Object fromWho, TLMsg msg) {
        String toolName = msg.getStringParam(AI_P_TOOLNAME, "");
        @SuppressWarnings("unchecked")
        Map<String, Object> args = msg.getMapParam(AI_P_TOOLARGUMENTS, new LinkedHashMap<>());
        if (toolName.isEmpty()) {
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "Error: toolName required");
        }
        if (userWorkspaceScoped) {
            try {
                Path root = (pathRoot == null || pathRoot.trim().isEmpty())
                        ? cn.tianlong.tlobject.aiagent.TLUserWorkspace.baseRoot()
                        : java.nio.file.Paths.get(pathRoot);
                String uid = cn.tianlong.tlobject.aiagent.TLUserWorkspace.userId(msg);
                // filesystem MCP 的 write_file 不能 chdir 进不存在的父目录：新用户首次写入前
                // 先创建 pathRoot/{uid}。嵌套目录不在本守卫职责内（模型可用 file_operation 建）。
                try {
                    ensureScopedUserRoot(root, uid);
                } catch (Exception | java.io.IOError e) {
                    String err = e.getMessage() != null ? e.getMessage() : e.toString();
                    return createMsg().setParam(RESULT, false)
                            .setParam(AI_P_SKILLOUTPUT, "Error: 无法创建用户工作目录: " + err);
                }
                args = scopeArguments(args, uid, root);
            } catch (Exception | java.io.IOError e) {
                String err = e.getMessage() != null ? e.getMessage() : e.toString();
                return createMsg().setParam(RESULT, false)
                        .setParam(AI_P_SKILLOUTPUT, "Error: " + err);
            }
        }
        return callTool(toolName, args);
    }

    private TLMsg handleListTools(Object fromWho, TLMsg msg) {
        ensureInitialized();
        List<Map<String, Object>> toolInfos = new ArrayList<>();
        for (McpTool tool : tools.values()) {
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("name", tool.getName());
            info.put("description", tool.getDescription());
            toolInfos.add(info);
        }
        return createMsg().setParam(RESULT, true).setParam("tools", toolInfos);
    }

    private TLMsg handleRefreshTools(Object fromWho, TLMsg msg) {
        ensureInitialized();
        // 手工刷新失败时保留旧工具表（见 refreshTools 注释），refreshed 让调用方知道这次没刷成
        boolean refreshed = initialized && refreshTools();
        return createMsg().setParam(RESULT, true)
                .setParam("refreshed", refreshed)
                .setParam("toolCount", tools.size());
    }
}
