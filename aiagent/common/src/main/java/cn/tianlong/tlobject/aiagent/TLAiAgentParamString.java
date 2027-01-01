package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLParamString;

/**
 * AI Agent框架常量定义接口，继承TLParamString获得所有核心框架常量。
 * 定义所有AI Agent相关模块名、消息动作、参数键等常量。
 *
 * 创建日期：2026/7/4
 * 作者:tianlong
 */
public interface TLAiAgentParamString extends TLParamString {

    // ======================== 模块名 ========================
    String M_AIAGENT = "aiagent";
    String M_AICONTEXT = "aiContext";
    String M_LLMPROVIDER_OPENAI = "openAiProvider";
    String M_LLMPROVIDER_CLAUDE = "claudeProvider";
    String M_SHORTTERMMEMORY = "shortTermMemory";
    String M_LONGTERMMEMORY = "longTermMemory";
    String M_SKILL_HTTPREQUEST = "httpRequestSkill";
    String M_SKILL_FILEOPERATION = "fileOperationSkill";
    String M_SKILL_CODEEXECUTION = "codeExecutionSkill";

    /** 会话运行监控模块名 */
    String M_AGENTMONITOR = "agentMonitor";

    // ======================== Agent动作 ========================
    /** 发送用户消息，获取AI回复（非流式，完整chat循环含tool-call） */
    String AGENT_CHAT = "chat";
    /** 流式chat */
    String AGENT_CHATSTREAM = "chatStream";
    /** 热加载第三方脚本skill */
    String AGENT_HOTLOADSKILL = "hotLoadSkill";
    /** 热卸载skill */
    String AGENT_HOTUNLOADSKILL = "hotUnloadSkill";
    /** 重载Skill（重新构建已有skill） */
    String AGENT_RELOADSKILL = "reloadSkill";
    /** 注册skill模块 */
    String AGENT_REGISTERSKILL = "registerSkill";
    /** 注销skill模块 */
    String AGENT_UNREGISTERSKILL = "unregisterSkill";
    /** 列出所有已注册skill */
    String AGENT_LISTSKILLS = "listSkills";
    /** 注册子Agent */
    String AGENT_REGISTERAGENT = "registerAgent";
    /** 注销子Agent */
    String AGENT_UNREGISTERAGENT = "unregisterAgent";
    /** 重载子Agent（重新构建已有agent） */
    String AGENT_RELOADAGENT = "reloadAgent";
    /** 列出所有已注册子Agent */
    String AGENT_LISTAGENTS = "listAgents";
    /** 获取Agent描述（XML description + md frontmatter 已合并；master 生成 delegate_to 描述时向子 agent 发此消息，未实现则回落配置 description） */
    String AGENT_GETDESCRIPTION = "getAgentDescription";
    /** 向子 agent 索取其贡献的工具定义（实现者如 MCP 返回 functionDefinitions + toolRoutes 展开为 N 个工具；未实现则 master 生成默认 delegate_to_xxx） */
    String AGENT_GETTOOLDEFS = "getToolDefinitions";
    /** agent → 工具管理模块：索取 LLM 函数定义列表（黑盒消息接口之一，返回 AI_P_FUNCTIONDEFS） */
    String AGENT_GETFUNCTIONDEFS = "getFunctionDefinitions";
    /** agent → 工具管理模块：把 LLM 返回的 tool_calls 解析为可执行 ToolTask 列表（黑盒消息接口之二，返回 "tasks"） */
    String AGENT_RESOLVETOOLCALLS = "resolveToolCalls";
    /** agent → 工具管理模块：索取公共工具目录（UI/权限用，返回 catalog） */
    String AGENT_GETTOOLCATALOG = "getToolCatalog";
    /** 外部（agentService）→ agent：获取公共工具目录 */
    String AGENT_GETPUBLICTOOLCATALOG = "getPublicToolCatalog";
    /** agent → 工具管理模块：索取 函数名→人读显示名 映射（返回 "displayNames" Map；UI 公共工具目录展示用） */
    String AGENT_GETTOOLDISPLAYNAMES = "getToolDisplayNames";
    /** 个人 Agent 绑定动作：适配器收到后运行声明式个人 Agent（受限对话） */
    String PERSONAL_AGENT_EXECUTE = "personalAgentExecute";
    /** 工具管理器通用生命周期消息：绑定所属 agent（参数 owner = TLAiAgent 实例） */
    String AGENT_TOOLMANAGER_ATTACHOWNER = "attachOwner";
    /** agent 参数：是否借用公共工具注册中心（默认 true） */
    String BORROW_PUBLIC_TOOLS = "borrowPublicTools";
    /** agent 参数：公共工具注册中心模块名（默认 publicToolRegistry） */
    String PUBLIC_TOOL_REGISTRY = "publicToolRegistry";
    /** agent → 工具管理模块：列出当前借用的公共工具函数名（返回 functionNames） */
    String AGENT_LISTBORROWEDTOOLS = "listBorrowedPublicTools";
    /** Provider 通用消息：取默认模型 / 设置参数 / 查缓存统计 / 清缓存统计（避免 Agent 直接依赖 TLLlmProvider 类型） */
    String LLM_GETDEFAULTMODEL = "getDefaultModel";
    String LLM_SETPROVIDERPARAMS = "setProviderParams";
    String LLM_GETSESSIONCACHESTATS = "getSessionCacheStats";
    String LLM_CLEARSESSIONCACHESTATS = "clearSessionCacheStats";
    /** 委托任务给子Agent */
    String AGENT_DELEGATE = "delegateToAgent";
    /** 执行 msgTool（LLM 可调用的预定义消息） */
    String AGENT_MSGTOOLEXECUTE = "msgToolExecute";
    /** 获取当前会话上下文 */
    String AGENT_GETCONTEXT = "getAgentContext";
    /** 清除会话上下文 */
    String AGENT_CLEARCONTEXT = "clearAgentContext";
    /** 删除会话后清理该会话的运行态 map（只清空闲会话；agentService 广播给所有已注册 agent） */
    String AGENT_CLEARSESSIONRUNTIME = "clearSessionRuntime";
    /** 持久化记忆 */
    String AGENT_SAVEMEMORY = "saveAgentMemory";
    /** 召回记忆 */
    String AGENT_RECALLMEMORY = "recallAgentMemory";
    /** 设置系统提示词 */
    String AGENT_SETSYSTEMMSG = "setSystemMsg";
    /** 运行时切换LLM provider */
    String AGENT_SETPROVIDER = "setLlmProvider";
    /** 检查 LLM Provider 是否可用（复用启动检查 checkProvider()，供外部/测试查询） */
    String AGENT_CHECKPROVIDER = "checkProvider";
    /** 查询指定 session 的累计 token 用量 */
    String AGENT_GETTOKENUSAGE = "getTokenUsage";
    /** 查询进程内轮次级指标（成功率/平均轮次/超限率/超时率等） */
    String AGENT_GETTURNMETRICS = "getTurnMetrics";
    /** 上报单次 LLM 调用的 token 用量（→ agentMonitor 进程级累计） */
    String MONITOR_RECORDTOKENUSAGE = "recordTokenUsage";
    /** 查询进程级 token 总累计（→ agentMonitor） */
    String MONITOR_GETPROCESSTOKENUSAGE = "getProcessTokenUsage";
    /** 查询指定会话的 token 统计（→ agentMonitor，sessionId+userId 维度） */
    String MONITOR_GETSESSIONTOKENUSAGE = "getSessionTokenUsage";
    /** 查询内存中所有会话的 token 明细（→ agentMonitor） */
    String MONITOR_GETALLSESSIONTOKENUSAGE = "getAllSessionTokenUsage";
    /** 查询 DB 历史合计（→ agentMonitor，persistTokenStats 关时返回 notEnabled） */
    String MONITOR_GETDBTOKENUSAGE = "getDbTokenUsage";
    /** 查询当前会话最后一轮的 per-agent token 用量（→ agentMonitor，仅内存每轮覆盖） */
    String MONITOR_GETLASTROUNDAGENTUSAGE = "getLastRoundAgentUsage";
    /** 运行时切换skill启用状态（不删实例） */
    String AGENT_SETSKILLENABLED = "setSkillEnabled";
    /** 更新已注册skill的tool定义（描述/参数schema） */
    String AGENT_UPDATESKILL = "updateSkill";
    /** 更新已注册子Agent的描述 */
    String AGENT_UPDATEAGENT = "updateAgent";
    /** 中断指定 session 正在进行的 chat（协作式取消） */
    String AGENT_STOPCHAT = "stopChat";
    /** 轮内插话：当前轮运行中补充/修改指令，安全点注入（不新开一轮） */
    String AGENT_STEERCHAT = "steerChat";

    // ======================== ToolExecutor 动作 ========================
    /** 批量执行工具调用（带审批、并行、取消支持） */
    String TODOOLEXECUTE = "toolExecBatch";
    /** 取消指定 session 的所有进行中工具执行 */
    String TODOOLECANCEL = "toolExecCancel";

    // ======================== 会话历史只读检索 ========================
    /** sessionManager → 按关键词检索当前会话的历史轮次（session_history 工具托底） */
    String SESSION_SEARCHHISTORY = "searchHistory";
    /** sessionManager → 读取指定轮次的原文（默认最后一条 assistant） */
    String SESSION_READHISTORYROUND = "readHistoryRound";

    // ======================== 工具实时进度 ========================
    /** 执行器 → Agent：单个工具的进度状态回调 */
    String TOOL_PROGRESS = "onToolProgress";
    /** Agent → msgBus：工具进度事件 topic（UI 订阅） */
    String TOOL_PROGRESS_TOPIC = "toolProgress";
    /** 工作流 → msgBus：节点级进度事件 topic（UI 订阅；与工具进度分开渲染） */
    String WORKFLOW_PROGRESS_TOPIC = "workflowProgress";
    /** 图级 HITL：工作流在 interruptBefore/After 暂停时发布，WebUI/控制台据此弹批准/放弃提示 */
    String WORKFLOW_APPROVAL_TOPIC = "workflowApproval";

    String TOOL_STATUS_STARTING = "starting";
    String TOOL_STATUS_DONE = "done";
    String TOOL_STATUS_REJECTED = "rejected";
    String TOOL_STATUS_PENDING = "pending";
    String TOOL_STATUS_TIMEOUT = "timeout";
    String TOOL_STATUS_ABORTED = "aborted";
    String TOOL_STATUS_ERROR = "error";
    String TOOL_STATUS_SKIPPED = "skipped";
    String TOOL_STATUS_CLARIFIED = "clarified";

    // ======================== 结构化结果契约 ========================
    /**
     * 工具/子 Agent 结果的结构化错误码（{@code RESULT=false} 时附带）。
     * 由框架在边界处填充，不依赖 LLM 自报；LLM 可见的输出文本不受影响。
     */
    String AI_P_ERRORCODE = "errorCode";
    /** 普通工具返回失败（RESULT=false）但未给显式错误码 */
    String ERRORCODE_TOOL = "tool_error";
    /** 入参 schema 校验失败（模型给的参数不合法，工具未执行） */
    String ERRORCODE_INVALID_ARGUMENTS = "invalid_arguments";
    /** 子 Agent chat 失败 */
    String ERRORCODE_AGENT = "agent_error";
    /** Agent 组 chat 失败 */
    String ERRORCODE_GROUP = "group_error";
    /** 工作流未完成（有失败/超时节点） */
    String ERRORCODE_WORKFLOW = "workflow_error";

    // ======================== LLM Provider动作 ========================
    /** 发送completion请求（非流式） */
    String LLM_COMPLETION = "completion";
    /** 发送流式completion请求 */
    String LLM_COMPLETIONSTREAM = "completionStream";
    /** 列出可用模型 */
    String LLM_LISTMODELS = "listModels";
    /** 取消进行中的请求 */
    String LLM_CANCEL = "cancelLlm";
    /** 文本向量化（embedding），返回 float[] */
    String LLM_EMBEDDING = "embedding";
    /** 开启调试追踪（运行时） */
    String LLM_DEBUG_ON = "debugOn";
    /** 关闭调试追踪（运行时） */
    String LLM_DEBUG_OFF = "debugOff";
    /** 获取指定 session 的 trace 文件内容 */
    String LLM_GETTRACES = "getTraces";
    /** 清除指定 session 的 trace 文件 */
    String LLM_CLEARTRACES = "clearTraces";
    /** 清空 Provider 的运行态缓存（带缓存的 Provider 自己实现；测试靠它做到可重入） */
    String LLM_CLEARCACHE = "clearCache";

    // ======================== Context动作 ========================
    /** 添加一条消息到历史 */
    String CONTEXT_ADDMESSAGE = "addMessage";
    /** 获取消息历史 */
    String CONTEXT_GETMESSAGES = "getMessages";
    /** 清除会话历史 */
    String CONTEXT_CLEAR = "clearContext";
    /** 批量替换会话历史 */
    String CONTEXT_REPLACE = "replaceContext";
    /** 获取对话轮次计数 */
    String CONTEXT_GETTURNCOUNT = "getTurnCount";
    /** 设置系统消息 */
    String CONTEXT_SETSYSTEM = "setSystem";
    /** 获取视图：seq > fromSeq 的最新 limit 条（摘要 coverSeq 衔接） */
    String CONTEXT_GETVIEW = "getView";
    /** 获取会话当前最大 seq（记忆摘要 coverSeq 用） */
    String CONTEXT_GETMAXSEQ = "getMaxSeq";

    // ======================== Skill动作 ========================
    /** 获取skill信息（名称、描述、参数schema） */
    String SKILL_GETINFO = "getSkillInfo";
    /** 执行skill */
    String SKILL_EXECUTE = "skillExecute";
    /** 校验输入参数 */
    String SKILL_VALIDATE = "skillValidate";
    /** 校验工具/技能输出（执行器 → outputValidator；也用于技能自校验） */
    String OUTPUT_VALIDATE_ACTION = "validateOutput";

    // ======================== Memory动作 ========================
    /** 存储记忆条目 */
    String MEMORY_STORE = "store";
    /** 按键检索 */
    String MEMORY_RETRIEVE = "retrieve";
    /** 语义/相似度搜索 */
    String MEMORY_SEARCH = "search";
    /** 按键删除 */
    String MEMORY_DELETE = "delete";
    /** 清除所有记忆 */
    String MEMORY_CLEARALL = "clearAll";

    // ======================== 参数键 ========================
    // 通用
    String AI_P_PROVIDER = "llmProvider";
    String AI_P_MODEL = "model";
    String AI_P_TEMPERATURE = "temperature";
    String AI_P_MAXTOKENS = "maxTokens";
    String AI_P_TOPP = "topP";
    String AI_P_STOP = "stop";
    String AI_P_STREAM = "stream";

    // 会话/上下文
    String AI_P_SESSIONID = "sessionId";
    /** 用户 ID（新代码统一用此常量；存量 "userId" 字面量不动） */
    String AI_P_USERID = "userId";
    /** 根会话 ID（子 agent/group 成员的聚合键） */
    String AI_P_ROOTSESSIONID = "rootSessionId";
    /** 轮次 ID（doChat 每轮生成，SessionManager 按轮落盘；全链追踪的关联键） */
    String AI_P_ROUNDID = "roundId";
    /**
     * 副作用幂等作用域（2026-12-28）：框架在 workflow 节点/Agent 组成员派发时注入
     * （如 {@code wf:<threadId>}、{@code grp_<runId>}），TLAiAgent 透传到工具执行消息，
     * TLToolExecutor 按 {@code scope|function|sha256(args)} 做重复调用重放/冲突保护。
     * 普通聊天轮不注入（不启用幂等）。
     */
    String AI_P_IDEMPOTENCY_SCOPE = "idempotencyScope";
    /**
     * 幂等调用序号（2026-12-29）：ChatTurn 每批工具调用递增的批次号，与批内下标组合为
     * "批次:下标"，并入幂等键——区分同一 scope 内两次参数完全相同的合法调用
     * （如连续创建两笔相同订单）；重跑时 ChatTurn 从头开始序号一致，已成功调用仍能命中重放。
     */
    String AI_P_IDEMPOTENCY_SEQ = "idempotencyCallSeq";
    /**
     * 动态编排嵌套深度（dynamic_agent 递归分解）：主控调用=0，其工作流节点 agent=父+1；
     * 沿 workflow→节点→executor→工具 execMsg→skill 系统参数链透传，技能按 maxNestedDepth 判定是否拒绝。
     */
    String AI_P_DYNAMIC_DEPTH = "dynamicDepth";
    /** 动态计划/分工进度元数据（工作流输入系统参数；publisher 读取后写入 workflowProgress 事件） */
    String AI_P_PLAN_ID = "_uiPlanId";
    String AI_P_PLAN_REVISION = "_uiPlanRevision";
    String AI_P_PLAN_DEPTH = "_uiPlanDepth";
    String AI_P_PARENT_PLAN_ID = "_uiParentPlanId";
    String AI_P_PARENT_TASK_ID = "_uiParentTaskId";
    /** LLM 消息直入（trace 定点重放等）：调用方提供完整 messages 列表，agent 直接以其为历史进入迭代循环，不追加用户消息 */
    String AI_P_LLMINPUT = "llmInput";
    String AI_P_USERMESSAGE = "userMessage";
    /**
     * 本轮跳过"文件交付门禁"（ChatTurn.fileDeliverableReminder）：调用方在 chat 消息参数上置 true。
     * 用于组监理/投票评审等内部汇总输入——其 userMessage 是程序拼装的"任务 + 成员结果"，
     * 会引用成员"已写入 xx 文件"的汇报，不是用户请求；按来源标记跳过，与语言无关。
     */
    String AI_P_FILEGATESKIP = "fileGateSkip";
    String AI_P_SYSTEMMESSAGE = "systemMessage";
    String AI_P_CONVERSATIONID = "conversationId";
    String AI_P_MESSAGEHISTORY = "messageHistory";
    /** 调用方传入的附件清单：List<Map>（path/base64/url/fileId 四形态），见 TLAttachmentStore 归一化 */
    String AI_P_ATTACHMENTS = "attachments";
    /** 附件登记模块名（框架注册表注册） */
    String M_ATTACHMENTSTORE = "attachmentStore";
    /** 附件登记 action：{path,name,userId,origin} → {ref:TLAttachmentRef} */
    String ATTACH_REGISTER = "attachRegister";
    /** 附件落盘 action：{base64,mime,name,userId,origin} → {ref:TLAttachmentRef} */
    String ATTACH_STOREBASE64 = "attachStoreBase64";
    /** 附件清理 action：{userId} → {removed:n} */
    String ATTACH_CLEANUP = "attachCleanup";
    String AI_P_RESPONSE = "aiResponse";
    String AI_P_TOOLCALLS = "toolCalls";
    String AI_P_TOOLRESULTS = "toolResults";

    // Tool/Function
    String AI_P_TOOLNAME = "toolName";
    /** 通用实例投递：消息 systemArgs 携带的目标子模块实例引用（见 TLAiAgent.dispatchToInstance） */
    String AI_P_TARGETINSTANCE = "targetInstance";
    /** 流式转发目标实例（私有子模块实例；必须用 setSystemParam 传——读取侧只查 systemArgs）。
     *  勿用 AI_P_TARGETINSTANCE：checkMsgAction 会在 action 分发前拦截带该键的消息并弹回子模块。 */
    String AI_P_STREAMFORWARDINSTANCE = "_streamForwardInstance";
    String AI_P_TOOLID = "toolId";
    String AI_P_TOOLARGUMENTS = "toolArguments";
    String AI_P_FUNCTIONDEFS = "functionDefinitions";
    /** 结构化输出：response_format（值 "json_object" 或 json_schema map） */
    String AI_P_RESPONSEFORMAT = "responseFormat";
    /** LLM 请求消息参数：本次请求不走意图缓存（per-agent 开关 intentCache=false 时置 true） */
    String AI_P_NOCACHE = "_noCache";
    /** tool-call 因到达 maxToolCallIterations 而截断的标志 */
    String AI_P_TRUNCATED = "truncated";

    // Token 用量（与 Provider parseResponse 已用的裸 key 一致）
    String AI_P_PROMPTTOKENS = "promptTokens";
    String AI_P_COMPLETIONTOKENS = "completionTokens";
    String AI_P_TOTALTOKENS = "totalTokens";
    /** 累计用量参数键（会话级） */
    String AI_P_PROMPTTOKENS_TOTAL = "promptTokensTotal";
    String AI_P_COMPLETIONTOKENS_TOTAL = "completionTokensTotal";
    String AI_P_TOTALTOKENS_TOTAL = "totalTokensTotal";

    // Prompt Caching
    /** 启用 prompt caching（默认 true），请求级参数可覆盖 Provider 级配置 */
    String AI_P_ENABLEPROMPTCACHING = "enablePromptCaching";
    /** Anthropic prompt-caching beta 版本头值 */
    String AI_P_PROMPTCACHINGBETA = "promptCachingBeta";
    /** 缓存写入 tokens（Anthropic: cache_creation_input_tokens） */
    String AI_P_CACHECREATIONTOKENS = "cacheCreationTokens";
    /** 缓存命中 tokens（DeepSeek: prompt_cache_hit_tokens, Anthropic: cache_read_input_tokens） */
    String AI_P_CACHEHITTOKENS = "cacheHitTokens";
    /** 缓存未命中 tokens（DeepSeek: prompt_cache_miss_tokens） */
    String AI_P_CACHEMISSTOKENS = "cacheMissTokens";
    /** 会话累计缓存写入 tokens */
    String AI_P_CACHECREATIONTOKENS_TOTAL = "cacheCreationTokensTotal";
    /** 会话累计缓存命中 tokens */
    String AI_P_CACHEHITTOKENS_TOTAL = "cacheHitTokensTotal";
    /** 会话累计缓存未命中 tokens */
    String AI_P_CACHEMISSTOKENS_TOTAL = "cacheMissTokensTotal";

    /** 进程级累计参数键（agentMonitor 内存态，重启清零；不复用 _TOTAL 避免与会话级歧义） */
    String AI_P_PROMPTTOKENS_PROCESS = "promptTokensProcess";
    String AI_P_COMPLETIONTOKENS_PROCESS = "completionTokensProcess";
    String AI_P_TOTALTOKENS_PROCESS = "totalTokensProcess";
    String AI_P_CACHECREATIONTOKENS_PROCESS = "cacheCreationTokensProcess";
    String AI_P_CACHEHITTOKENS_PROCESS = "cacheHitTokensProcess";
    String AI_P_CACHEMISSTOKENS_PROCESS = "cacheMissTokensProcess";
    /** 聊天轮次数（doChat 入口 register 计数） */
    String AI_P_CHATROUNDS = "chatRounds";
    /** 真实 LLM 调用次数（全零 usage 的意图缓存命中/mock 不计） */
    String AI_P_LLMCALLS = "llmCalls";
    /** 功能被配置开关禁用时的标志（如 persistTokenStats=false 时 DB 历史合计不可用） */
    String AI_P_NOTENABLED = "notEnabled";
    /** 直出标志：工具结果不需 LLM 再加工，原样作为最终回复（agent 配置 directOutput=true 时产出；沿委托链向上传播） */
    String AI_P_FINALANSWER = "finalAnswer";

    // Skill
    String AI_P_SKILLNAME = "skillName";
    String AI_P_SKILLDESCRIPTION = "skillDescription";
    String AI_P_SKILLPARAMS = "skillParams";
    String AI_P_SKILLINPUT = "skillInput";
    String AI_P_SKILLOUTPUT = "skillOutput";
    String AI_P_ENABLED = "enabled";

    // Memory
    String AI_P_MEMORYKEY = "memoryKey";
    String AI_P_MEMORYVALUE = "memoryValue";
    String AI_P_MEMORYTYPE = "memoryType";
    String AI_P_MEMORYTAG = "memoryTag";
    String AI_P_MEMORYEXPTIME = "memoryExptime";
    String AI_P_MEMORYQUERY = "memoryQuery";
    String AI_P_MEMORYRESULT = "memoryResult";
    String AI_P_TOPK = "topK";
    /** embedding 功能开关：true 启用向量搜索（需配 embeddingProvider） */
    String AI_P_EMBEDDINGENABLE = "enableEmbedding";
    /** embedding 调用的 Provider 模块名（如 \"openAiProvider\"） */
    String AI_P_EMBEDDINGPROVIDER = "embeddingProvider";
    /** embedding 模型名（如 \"text-embedding-3-small\"，deepseek 的默认即此） */
    String AI_P_EMBEDDINGMODEL = "embeddingModel";
    /** embedding 输入文本 */
    String AI_P_EMBEDTEXT = "embedText";
    /** embedding 返回的浮点向量（float[]） */
    String AI_P_EMBEDDING = "embeddingVector";

    // 流式
    String AI_P_CHUNK = "chunk";
    /** 流式终答被输出护栏改写：UI 用该全文替换已显示的流式文本（不是追加） */
    String AI_P_STREAMREPLACE = "streamReplace";
    String AI_P_STREAMDONE = "streamDone";
    String AI_P_STREAMERROR = "streamError";
    /** 过程旁白：工具轮执行前给 UI 的一句话说明（纯文本，持久显示在聊天流） */
    String AI_P_NARRATION = "narration";
    /** true = 旁白文本已通过 chunk 流进当前气泡，UI 只封印为过程气泡、不重复追加 */
    String AI_P_NARRATION_STREAMED = "narrationStreamed";
    /** 旁白所属 LLM 迭代轮次（1-based，调试/去重用） */
    String AI_P_NARRATION_ROUND = "narrationRound";
    /** chat 被 /stop 中断的标志 */
    String AI_P_CANCELLED = "cancelled";

    // HTTP内部
    String AI_P_APIKEY = "apiKey";
    String AI_P_APIBASEURL = "apiBaseUrl";
    String AI_P_HTTPHEADERS = "httpHeaders";
    String AI_P_REQUESTBODY = "requestBody";
    String AI_P_RESPONSEBODY = "responseBody";
    String AI_P_HTTPSTATUS = "httpStatus";

    // Agent内部
    String AI_P_MAXTOOLCALLITERATIONS = "maxToolCallIterations";
    String AI_P_MAXHISTORYTURNS = "maxHistoryTurns";
    String AI_P_DEFAULTSKILLPACKAGENAME = "defaultSkillPackageName";
    String AI_P_DEFAULTMEMORYPACKAGENAME = "defaultMemoryPackageName";

    // 推理/思考链 (ReAct)
    /** 推理模式：off | prompt | native | auto | disabled */
    String AI_P_REASONING_MODE = "reasoningMode";
    /**
     * 推理模式取值：显式关闭推理。
     * off 是"不处理/不显式开启"——对默认就推理的模型（如 DeepSeek V4）等于没关：实测不传 thinking 时
     * reasoning_tokens 会等于 max_tokens、finish_reason=length、content 为空串。
     * 要真的关掉，得让 Provider 显式下发 thinking:{type:disabled}，那就是这个值。
     */
    String AI_P_REASONING_MODE_DISABLED = "disabled";
    /** 本次响应里推理消耗的 token 数（usage.completion_tokens_details.reasoning_tokens） */
    String AI_P_REASONING_TOKENS = "reasoningTokens";
    /** 服务端结束原因（stop / length / tool_calls…）；length = 被 max_tokens 截断 */
    String AI_P_FINISH_REASON = "finishReason";
    /**
     * 正文其实是 reasoning_content 提升来的（content 为空时的兜底）。
     * 调用方据此区分"拿到了答案"与"只拿到模型的内心独白"——后者不该当答案用。
     */
    String AI_P_CONTENT_FROM_REASONING = "contentFromReasoning";
    /** 推理内容是否暴露给调用方 */
    String AI_P_REASONING_VISIBLE = "reasoningVisible";
    /** Claude Extended Thinking token预算 */
    String AI_P_THINKING_BUDGET = "thinkingBudget";
    /**
     * Anthropic extended thinking 原始块（thinking+signature / redacted_thinking+data）。
     * Provider 解析响应时带回，ChatTurn 存入 assistant 消息 metadata，下一轮原样回传——
     * 开了 thinking 的工具回合不回传会被 API 拒绝（400）。
     */
    String AI_P_THINKINGBLOCKS = "thinkingBlocks";
    /** 推理文本内容 */
    String AI_P_REASONING = "reasoning";
    /** 流式推理块 */
    String AI_P_REASONING_CHUNK = "reasoningChunk";
    /** 结构化推理步骤列表 */
    String AI_P_REASONING_STEPS = "reasoningSteps";

    // Agent管理
    String AI_P_AGENTNAME = "agentName";
    String AI_P_AGENTDESCRIPTION = "agentDescription";
    String AI_P_AGENTCONFIG = "agentConfig";
    /** 工具路由映射：functionName → 原生 toolName（AGENT_GETTOOLDEFS 返回参数，master 据此登记调用路由；defs 列表复用 AI_P_FUNCTIONDEFS） */
    String AI_P_TOOLROUTES = "toolRoutes";
    /** 结构化文件报告：本轮可下载的生成文件（后端判定；终态返回/流式 done/历史 metadata 共用） */
    String AI_P_TURN_FILES = "files";
    /** 结构化文件报告：本轮已删除的文件（前端跳过下载框与行内下载链接） */
    String AI_P_TURN_DELETED_FILES = "deletedFiles";
    String AI_P_AGENTINPUT = "agentInput";
    String AI_P_AGENTOUTPUT = "agentOutput";
    String AI_P_AGENTERROR = "agentError";
    /** delegate_to 返回：子 agent 需要更多信息才能完成任务 */
    String AI_P_NEEDSCLARIFICATION = "needsClarification";
    /** delegate_to 返回：子 agent 提出的澄清问题 */
    String AI_P_CLARIFICATIONQUESTION = "clarificationQuestion";
    /** 内建工具：向用户请求澄清（function name） */
    String AGENT_REQUESTCLARITY = "request_clarification";
    String AI_P_SUBAGENTS = "subAgents";

    // Agent错误码
    String AGENT_ERR_OUTOFSCOPE = "out_of_scope";
    String AGENT_ERR_NOTFOUND = "agent_not_found";

    // ======================== MCP Agent 常量 ========================
    /** Agent type 参数：标记为 MCP 桥接 Agent */
    String AGENT_TYPE_MCP = "mcp";
    /** Agent type 参数：普通 LLM Agent（默认） */
    String AGENT_TYPE_AGENT = "agent";
    /** Agent type 参数的配置键 */
    String AI_P_AGENTTYPE = "type";
    /** MCP Agent: 调用指定 tool */
    String MCP_CALLTOOL = "callTool";
    /** MCP Agent: 列出所有 tool */
    String MCP_LISTTOOLS = "listTools";
    /** MCP Agent: 重新发现 tool */
    String MCP_REFRESHTOOLS = "refreshTools";

    /** MCP 市场搜索 */
    String MCP_SEARCH = "mcpSearch";
    /** MCP 市场安装 */
    String MCP_INSTALL = "mcpInstall";
    /** 已安装 MCP Agent 列表 */
    String MCP_LIST = "mcpList";
    /** MCP Agent 卸载 */
    String MCP_REMOVE = "mcpRemove";
    /** MCP 包详情 */
    String MCP_INFO = "mcpInfo";
    /** MCP 包名（npm/pypi） */
    String AI_P_MCPPACKAGE = "mcpPackage";
    /** MCP 搜索关键词 */
    String AI_P_MCPKEYWORD = "mcpKeyword";
    /** MCP 安装额外参数 */
    String AI_P_MCPEXTRAARGS = "mcpExtraArgs";

    // ======================== Session 持久化/断点恢复 ========================
    /** 保存会话到持久化存储 */
    String AGENT_SAVESESSION = "saveSession";
    /** 从持久化存储加载会话 */
    String AGENT_LOADSESSION = "loadSession";
    /** 删除持久化的会话 */
    String AGENT_DELETESESSION = "deleteSession";
    /** 会话状态：断点（mid-loop） */
    String SESSION_STATE_CHECKPOINT = "checkpoint";
    /** 会话状态：已完成 */
    String SESSION_STATE_COMPLETED = "completed";
    /** 会话状态：等待人工审批 */
    String SESSION_STATE_PENDING_APPROVAL = "pending_approval";
    /**
     * 会话状态：用户主动停止的一轮（区别于意外中断的 checkpoint）。
     * stopped 不是"未完成断点"——findIncomplete 不返回、登录不弹崩溃恢复框；
     * 只作为"继续"的上下文来源：下一轮开始时 Agent 读取并注入断点状态，随后消费关闭。
     */
    String SESSION_STATE_STOPPED = "stopped";
    /** 查找未完成的检查点会话（state=checkpoint） */
    String FIND_INCOMPLETE_CHECKPOINTS = "findIncompleteCheckpoints";
    /** 列出所有历史会话 */
    String LIST_SESSIONS = "listSessions";

    // ======================== 工作流编排 ========================
    /** 工作流模块名 */
    String M_WORKFLOW = "agentWorkflow";
    /** 执行工作流 */
    String WORKFLOW_EXECUTE = "doWorkflow";
    /** 工作流输入 */
    String WORKFLOW_INPUT = "workflowInput";
    /** 工作流输出 */
    String WORKFLOW_OUTPUT = "workflowOutput";

    // ======================== Plan Task ========================
    /** 任务分解 Skill 模块名 */
    String M_PLANTASK = "planTask";

    // ======================== HITL 审批机制 ========================
    /** 审批模块名 */
    String M_APPROVALMODULE = "approvalModule";
    /** 审批请求 */
    String APPROVAL_REQUEST = "approvalRequest";
    /** 审批批准 */
    String APPROVAL_APPROVE = "approvalApprove";
    /** 审批拒绝 */
    String APPROVAL_REJECT = "approvalReject";
    /** 查询审批状态 */
    String APPROVAL_QUERY = "approvalQuery";
    /** 查询全部未决审批列表（用户重连时重放审批弹框用） */
    String APPROVAL_PENDINGLIST = "approvalPendingList";
    /** 退出登录/无人在线时把未决审批转为断点等待（保持 PENDING，唤醒阻塞线程以 pending 返回） */
    String APPROVAL_DEFER = "approvalDefer";
    /** 放弃审批（撤销待批 + 丢弃断点；不记拒绝记忆——放弃 ≠ 拒绝） */
    String APPROVAL_ABANDON = "approvalAbandon";
    /** 列出授权记录（会话级/轮次级免审 + 自动运行） */
    String APPROVAL_GRANTS = "approvalGrants";
    /** 撤销授权 */
    String APPROVAL_REVOKE = "approvalRevoke";
    /** 主动预授权单项（不弹框直接授予） */
    String APPROVAL_GRANT = "approvalGrant";
    /** 任务执行会话 → 发起会话 映射登记/注销（授权归一化到对话根用） */
    String APPROVAL_TASKSESSION = "approvalTaskSession";
    /** 审批模块自述（审查人/规则数，测试与排障用） */
    String APPROVAL_INFO = "approvalInfo";
    /** 批准的授权范围：once(默认)/round/session */
    String AI_P_APPROVAL_SCOPE = "approvalScope";
    /** 审批状态：pending/approved/rejected/expired */
    String AI_P_APPROVAL_STATE = "_approvalState";
    /** 审批 ID（UUID 短码） */
    String AI_P_APPROVAL_ID = "approvalId";
    /** 待审批的工具名 */
    String AI_P_APPROVAL_TOOLNAME = "approvalToolName";
    /** 待审批的工具参数 */
    String AI_P_APPROVAL_TOOLARGS = "approvalToolArguments";
    /** 审批决策：approved / rejected。执行器同时将其用作免复批旁路令牌——值=approved 时只跳过与 approvalOrigin
     * 匹配的门禁（空/static 跳过静态门禁，path_access 跳过路径门禁），仅单任务批次生效 */
    String AI_P_APPROVAL_DECISION = "approvalDecision";
    /** 恢复时审批来源：path_access = 路径门禁；static = 静态规则门禁 */
    String AI_P_APPROVAL_ORIGIN = "approvalOrigin";
    /** 审批是否处于断点态（defer 后为 true；弹框陈旧提示/自动续跑判据） */
    String AI_P_APPROVAL_DEFERRED = "approvalDeferred";
    /** 拒绝原因 */
    String AI_P_APPROVAL_REJECTREASON = "approvalRejectReason";
    /** 用户修改后的参数 */
    String AI_P_APPROVAL_MODIFIEDARGS = "approvalModifiedArguments";
    /** 强制审批：跳过规则匹配，用于路径守卫等“动态触发”的审批 */
    String AI_P_APPROVAL_FORCE = "forceApproval";
    /** 动态审批的规则 id（授权键之一） */
    String AI_P_APPROVAL_RULEID = "ruleId";
    /** 内建工具：LLM 主动请求人工审批 */
    String AGENT_REQUIREAPPROVAL = "require_approval";

    // ======================== Stream Callback 动作 ========================
    /** 流式块到达 */
    String STREAM_ONCHUNK = "onStreamChunk";
    /** 流式完成 */
    String STREAM_ONDONE = "onStreamDone";
    /** 流式错误 */
    String STREAM_ONERROR = "onStreamError";
    /** 获取流缓冲 */
    String STREAM_GETBUFFER = "getStreamBuffer";
    /** 清空流缓冲 */
    String STREAM_CLEARBUFFER = "clearStreamBuffer";
    /** 重置流状态 */
    String STREAM_RESET = "resetStream";
    /** 等待流完成 */
    String STREAM_WAITFORSTREAM = "waitForStream";

    // ======================== Routing Provider ========================
    /** 委托的真实 Provider 引用名（resolve from factory） */
    String AI_P_DELEGATEPROVIDER = "delegateProvider";
    /** 路由器策略：rule_only | hybrid | llm_judge */
    String AI_P_ROUTER_STRATEGY = "strategy";
    /** 路由器命中的 tier 名称（simple/complex/default） */
    String AI_P_ROUTER_TIER = "routerTier";

    // ======================== 标准结果信封 / 输入信封 ========================
    /** Agent 标准结果信封（Map，见 TLAgentResult）挂在返回消息上的参数名 */
    String AI_P_AGENTRESULT = "agentResult";
    /** 标准输入信封见已有常量 AI_P_AGENTINPUT（"agentInput"）；格式为 Map，见 TLAgentInput */
    /** 新错误码：agent 工具返回的不是合法标准信封（工具执行器判定该 Agent 执行失败） */
    String ERRORCODE_INVALID_AGENT_RESULT = "invalid_agent_result";
    /** 新错误码：输入信封不合法（拒绝执行） */
    String ERRORCODE_INVALID_AGENT_INPUT = "invalid_agent_input";
    /** 新错误码：业务 Agent（resultMode=required）未调用 submit_result 提交结果 */
    String ERRORCODE_SUBMIT_RESULT_MISSING = "submit_result_missing";
    /** 新错误码：submit_result 多次参数不合法/混批调用 */
    String ERRORCODE_SUBMIT_RESULT_INVALID = "submit_result_invalid";
    /** 业务 Agent 结果处理函数（内置，可由 Agent 个性化覆盖）：结果提交 */
    String AGENT_SUBMITRESULT = "submit_result";
    /** 自定义 submitResultHandler 模块约定的消息动作 */
    String ACTION_SUBMITRESULT = "submitResult";
    /** 内部派生会话前缀（隔离 sessionScope=isolated 的业务 Agent 会话，如 dialogAgent→主控 biz:<sid>） */
    String INTERNAL_SESSION_PREFIX = "biz:";

    /** 是否为内部派生会话 id（不应出现在用户会话列表、不参与用户级命名）。 */
    static boolean isInternalSessionId(String sid) {
        return sid != null && sid.startsWith(INTERNAL_SESSION_PREFIX);
    }
}

