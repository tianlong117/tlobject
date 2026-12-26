package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TLAiAgent 标准信封端到端自测（runnable main，无 JUnit——仓库惯例）。
 *
 * <p>覆盖：TLAiAgent 在 required 模式下注入内置 submit_result 工具 → 模型调用 →
 * 返回消息带标准信封（agentResult）且 status/summary/content/data/meta 正确；
 * optional 模式文本自动封装信封；required 未调用门禁耗尽 → failed 信封 errorCode；
 * agentInput 归一化渲染 + 非法输入拒执行；执行器只经 ChatTurn 内部拦截不执行工具。</p>
 *
 * <p>失败退出码 1。</p>
 */
public class AgentEnvelopeIntegrationSelfTest implements TLAiAgentParamString {

    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        testRequiredValidSubmit();
        testOptionalPlainText();
        testRequiredMissingGate();
        testAgentInputRendered();
        testInvalidAgentInput();
        testDialogAgentReplyFlow();
        testAutoDelegateFlow();
        testAutoRecallMemoryForToolEntry();
        testMemoryQueryKeywordExpansion();
        System.out.println("\n结果: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    static void testRequiredValidSubmit() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("summary", "算好了");
        args.put("content", "计算结果正文");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("answer", 42);
        args.put("data", data);
        FakeProvider provider = new FakeProvider(submitCallMsg("call_1", args));
        FakeToolManager tm = new FakeToolManager();
        ProbeAgent agent = new ProbeAgent("required", 2);
        FakeExecutor executor = new FakeExecutor();
        agent.wire(provider, tm, executor);
        TLMsg ret = agent.run(chatReq("帮我算一下"));

        check("valid：RESULT=true", ret.parseBoolean(RESULT, false));
        Object envObj = ret.getParam(AI_P_AGENTRESULT);
        check("valid：返回消息带 agentResult 信封", envObj instanceof Map);
        @SuppressWarnings("unchecked")
        Map<String, Object> env = (Map<String, Object>) envObj;
        check("valid：信封通过校验", TLAgentResult.validate(env));
        check("valid：status=completed / summary / content / data",
                "completed".equals(env.get("status"))
                        && "算好了".equals(env.get("summary"))
                        && "计算结果正文".equals(env.get("content"))
                        && env.get("data") instanceof Map
                        && "42".equals(String.valueOf(((Map<?, ?>) env.get("data")).get("answer"))));
        Map<String, Object> meta = TLAgentResult.asMap(env.get("meta"));
        check("valid：meta 含 agent/roundId/tokens",
                meta != null && "chatProbe".equals(meta.get("agent"))
                        && meta.get("roundId") != null && !String.valueOf(meta.get("roundId")).isEmpty()
                        && meta.get("tokens") instanceof Map);
        check("valid：工具执行器未执行 submit_result", executor.calls == 0
                && tm.resolveCalls == 0);
        check("valid：LLM 请求带内置 submit_result 函数定义", hasSubmitResultDef(provider.requests));
    }

    static void testOptionalPlainText() {
        FakeProvider provider = new FakeProvider(plainMsg("普通回复文本"));
        ProbeAgent agent = new ProbeAgent("optional", 2);
        agent.wire(provider, new FakeToolManager(), new FakeExecutor());
        TLMsg ret = agent.run(chatReq("你好"));
        @SuppressWarnings("unchecked")
        Map<String, Object> env = (Map<String, Object>) ret.getParam(AI_P_AGENTRESULT);
        check("optional：无 submit 也产出合法信封",
                env != null && TLAgentResult.validate(env));
        check("optional：status=completed，summary/content=回复文本",
                env != null && "completed".equals(env.get("status"))
                        && "普通回复文本".equals(env.get("summary"))
                        && "普通回复文本".equals(env.get("content")));
        check("optional：LLM 请求仍带 submit_result 定义", hasSubmitResultDef(provider.requests));
    }

    static void testRequiredMissingGate() {
        FakeProvider provider = new FakeProvider(plainMsg("草稿一"), plainMsg("草稿二"));
        ProbeAgent agent = new ProbeAgent("required", 1);
        agent.wire(provider, new FakeToolManager(), new FakeExecutor());
        TLMsg ret = agent.run(chatReq("做任务"));
        @SuppressWarnings("unchecked")
        Map<String, Object> env = (Map<String, Object>) ret.getParam(AI_P_AGENTRESULT);
        check("missing：RESULT=false + failed 信封",
                !ret.parseBoolean(RESULT, true) && env != null
                        && "failed".equals(env.get("status")));
        Map<String, Object> err = env == null ? null : TLAgentResult.asMap(env.get("error"));
        check("missing：error.code=submit_result_missing",
                err != null && ERRORCODE_SUBMIT_RESULT_MISSING.equals(err.get("code")));
        check("missing：共 2 次 LLM 请求（首次 + 1 次提醒）", provider.requests.size() == 2);
    }

    static void testAgentInputRendered() {
        FakeProvider provider = new FakeProvider(plainMsg("收到"));
        ProbeAgent agent = new ProbeAgent("optional", 2);
        agent.wire(provider, new FakeToolManager(), new FakeExecutor());
        Map<String, Object> inputMeta = new LinkedHashMap<>();
        inputMeta.put("userId", "u1");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("k", 7);
        Map<String, Object> input = TLAgentInput.build("按输入处理", "上游正文", data,
                TLAgentResult.artifactsFromFiles(List.of("/w/in.txt"), null), inputMeta);
        TLMsg req = chatReq("");
        req.removeParam(AI_P_USERMESSAGE);
        req.setParam(AI_P_AGENTINPUT, input);
        TLMsg ret = agent.run(req);
        check("agentInput：成功执行并返回 Envelope",
                ret.parseBoolean(RESULT, false)
                        && ret.getParam(AI_P_AGENTRESULT) instanceof Map);
        String userContent = firstUserMessage(provider.requests);
        check("agentInput：渲染进 LLM 用户消息（task/content/data/artifacts）",
                userContent != null && userContent.contains("按输入处理")
                        && userContent.contains("【输入内容】\n上游正文")
                        && userContent.contains("【结构化输入】")
                        && userContent.contains("【输入文件】")
                        && userContent.contains("/w/in.txt"));
    }

    static void testInvalidAgentInput() {
        FakeProvider provider = new FakeProvider(plainMsg("不应被调用"));
        ProbeAgent agent = new ProbeAgent("optional", 2);
        agent.wire(provider, new FakeToolManager(), new FakeExecutor());
        TLMsg req = chatReq("");
        req.removeParam(AI_P_USERMESSAGE);
        Map<String, Object> bad = new LinkedHashMap<>();
        bad.put("task", "  ");
        req.setParam(AI_P_AGENTINPUT, bad);
        TLMsg ret = agent.run(req);
        @SuppressWarnings("unchecked")
        Map<String, Object> env = (Map<String, Object>) ret.getParam(AI_P_AGENTRESULT);
        check("invalid input：RESULT=false + errorCode=invalid_agent_input",
                !ret.parseBoolean(RESULT, true)
                        && ERRORCODE_INVALID_AGENT_INPUT.equals(ret.getStringParam(AI_P_ERRORCODE, "")));
        check("invalid input：failed 信封 + 不调用 LLM",
                env != null && "failed".equals(env.get("status"))
                        && provider.requests.isEmpty());
    }

    static void testDialogAgentReplyFlow() {
        // 模拟 dialogAgent（resultMode=reply）调用业务总控 agent 工具 → 拿到标准信封 → 写人读回复
        Map<String, Object> masterEnv = TLAgentResult.build("completed", "汉堡 20 元，披萨 23 元",
                "总计 43 元", new LinkedHashMap<>(Map.of("total", 43)),
                TLAgentResult.artifactsFromFiles(List.of("/w/quote.txt"), null),
                null, Map.of("agent", "aiagent_master"), null);
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("task", "查汉堡和披萨价格");
        FakeProvider provider = new FakeProvider(
                agentToolCallMsg("call_1", "aiagent_master", args),
                plainMsg("汉堡 20 元，披萨 23 元，总计 43 元。"));
        ProbeAgent dialog = new ProbeAgent("reply", 2);
        dialog.wire(provider, new FakeToolManager(),
                new EnvelopeExecutor("call_1", masterEnv));
        TLMsg ret = dialog.run(chatReq("汉堡和披萨多少钱？"));
        @SuppressWarnings("unchecked")
        Map<String, Object> env = (Map<String, Object>) ret.getParam(AI_P_AGENTRESULT);
        check("dialog 流程：人读回复为流式/终答文本", "汉堡 20 元，披萨 23 元，总计 43 元。"
                .equals(ret.getStringParam(AI_P_RESPONSE, "")));
        check("dialog 流程：reply 模式不注入 submit_result 工具定义",
                !hasSubmitResultDef(provider.requests));
        check("dialog 流程：外层信封合法且 content=人读回复",
                env != null && TLAgentResult.validate(env)
                        && "completed".equals(env.get("status"))
                        && "汉堡 20 元，披萨 23 元，总计 43 元。".equals(env.get("content")));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> children = env == null ? null
                : (List<Map<String, Object>>) env.get("children");
        check("dialog 流程：主控信封进入 children 聚合",
                children != null && children.size() == 1
                        && "aiagent_master".equals(children.get(0).get("tool"))
                        && TLAgentResult.validate(TLAgentResult.asMap(children.get(0).get("result"))));
        String secondView = secondRequestHistoryText(provider.requests);
        check("dialog 流程：业务 Agent 的工具结果以标准信封 JSON 喂给对话 Agent",
                secondView != null && secondView.contains("\"status\":\"completed\"")
                        && secondView.contains("总计 43 元")
                        && secondView.contains("\"total\":43"));
    }

    static void testAutoDelegateFlow() {
        // 自动委托：用户输入不经过 dialogAgent 的 LLM 路由，直接交给 aiagent_master；
        // 返回信封后再由 dialogAgent 的 LLM 写人读回复（每轮仅 1 次对话 Agent LLM 调用）
        Map<String, Object> masterEnv = TLAgentResult.build("completed", "服务在线：skills/agents 列表已返回",
                "getServerStatus 返回 result=true", null, null, null,
                Map.of("agent", "aiagent_master"), null);
        FakeProvider provider = new FakeProvider(plainMsg("服务器当前在线，已注册若干技能和子 Agent。"));
        ProbeAgent dialog = new ProbeAgent("reply", 2);
        dialog.autoDelegate("aiagent_master");
        FakeToolManager tm = new FakeToolManager();
        dialog.wire(provider, tm, new EnvelopeExecutor(null, masterEnv));
        TLMsg ret = dialog.run(chatReq("看看服务器状态"));

        check("autoDelegate：只发起 1 次 LLM 请求（跳过输入侧路由轮）", provider.requests.size() == 1);
        Object firstHist = provider.requests.isEmpty() ? null
                : provider.requests.get(0).getParam(AI_P_MESSAGEHISTORY);
        String task = autoDelegateTaskArg(firstHist);
        check("autoDelegate：框架直接以用户原话调用 aiagent_master（不经 LLM 改写）",
                "看看服务器状态".equals(task));
        check("autoDelegate：首条请求即带工具返回信封",
                viewContains(provider.requests.get(0), "\"status\":\"completed\"")
                        && viewContains(provider.requests.get(0), "getServerStatus 返回 result=true"));
        check("autoDelegate：人读回复由对话 Agent 输出",
                ret.parseBoolean(RESULT, false)
                        && "服务器当前在线，已注册若干技能和子 Agent。"
                        .equals(ret.getStringParam(AI_P_RESPONSE, "")));
        @SuppressWarnings("unchecked")
        Map<String, Object> env = (Map<String, Object>) ret.getParam(AI_P_AGENTRESULT);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> children = env == null ? null
                : (List<Map<String, Object>>) env.get("children");
        check("autoDelegate：外层信封合法且 children 含 aiagent_master",
                env != null && TLAgentResult.validate(env) && children != null
                        && children.size() == 1
                        && "aiagent_master".equals(children.get(0).get("tool")));
    }

    static void testMemoryQueryKeywordExpansion() {
        java.util.List<String> prefs =
                TLAiAgent.extendMemoryQueryKeywords("你还记得我的喜好么？我是谁？");
        check("记忆查询扩展：喜好类问题追加「喜欢/偏好/喜好/习惯」",
                prefs.contains("喜欢") && prefs.contains("偏好") && prefs.contains("喜好")
                        && prefs.contains("习惯"));
        java.util.List<String> id = TLAiAgent.extendMemoryQueryKeywords("我叫什么名字");
        check("记忆查询扩展：身份类问题追加「称呼/名字/我叫/身份」",
                id.contains("称呼") && id.contains("名字") && id.contains("我叫")
                        && id.contains("身份"));
        check("记忆查询扩展：普通任务问句不追加",
                TLAiAgent.extendMemoryQueryKeywords("帮我算一下 12 乘 34").isEmpty());
    }

    static void testAutoRecallMemoryForToolEntry() {
        // 作为工具被调用（SKILL_EXECUTE / autoDelegate）不走 beforeMsgTable 的 recall 钩子：
        // autoRecallMemory=true 时在 prepareChat 兜底召回长期记忆并注入 system 记忆块
        TLMemoryEntry mem = new TLMemoryEntry("tianlong:chat_history:old",
                "用户：天龙，喜欢大海和金庸，偏爱现代爱情诗", "longTerm");
        mem.setTag("chat_history");
        mem.setCreatedAt(System.currentTimeMillis());
        Map<String, Object> meta = new HashMap<>();
        meta.put("sessionId", "old_session");
        mem.setMetadata(meta);
        TLAiAgentMemoryContentSelfTest.FakeMemory fake =
                new TLAiAgentMemoryContentSelfTest.FakeMemory(java.util.List.of(mem));
        FakeProvider provider = new FakeProvider(plainMsg("我记得你。"));
        ProbeAgent agent = new ProbeAgent("optional", 2);
        agent.enableAutoRecall(fake);
        agent.wire(provider, new FakeToolManager(), new FakeExecutor());
        agent.run(chatReq("你还记得我的喜好么"));
        check("autoRecallMemory：工具入口召回并注入 system 记忆块",
                !provider.requests.isEmpty()
                        && viewContains(provider.requests.get(0), "过往的历史记忆")
                        && viewContains(provider.requests.get(0), "喜欢大海和金庸"));
    }

    /** 从请求消息历史里取 assistant(tool_calls) 传给 aiagent_master 的 task 参数。 */
    static String autoDelegateTaskArg(Object histObj) {
        if (!(histObj instanceof List)) return null;
        for (Object o : (List<?>) histObj) {
            if (!(o instanceof TLConversationHistory h) || !h.isAssistantWithToolCalls()) continue;
            for (TLToolCall tc : h.getToolCalls()) {
                if (tc != null && "aiagent_master".equals(tc.getFunctionName())
                        && tc.getArguments() != null) {
                    Object v = tc.getArguments().get("task");
                    return v == null ? null : String.valueOf(v);
                }
            }
        }
        return null;
    }

    static boolean viewContains(TLMsg request, String text) {
        Object hist = request.getParam(AI_P_MESSAGEHISTORY);
        if (!(hist instanceof List)) return false;
        for (Object o : (List<?>) hist) {
            if (o instanceof TLConversationHistory h && h.getContent() != null
                    && h.getContent().contains(text)) return true;
        }
        return false;
    }

    static String secondRequestHistoryText(List<TLMsg> requests) {
        if (requests.size() < 2) return null;
        Object hist = requests.get(1).getParam(AI_P_MESSAGEHISTORY);
        if (!(hist instanceof List)) return null;
        StringBuilder sb = new StringBuilder();
        for (Object o : (List<?>) hist) {
            if (o instanceof TLConversationHistory h && h.getContent() != null)
                sb.append(h.getContent()).append("\n");
        }
        return sb.toString();
    }

    static TLMsg agentToolCallMsg(String callId, String functionName, Map<String, Object> args) {
        TLToolCall tc = new TLToolCall(callId, functionName, args);
        List<TLToolCall> calls = new ArrayList<>();
        calls.add(tc);
        return new TLMsg().setParam(RESULT, true).setParam("hasToolCalls", true)
                .setParam(AI_P_TOOLCALLS, calls);
    }

    static class EnvelopeExecutor extends TLBaseModule implements TLAiAgentParamString {
        final String callId;
        final Map<String, Object> envelope;

        EnvelopeExecutor(String callId, Map<String, Object> envelope) {
            super("envelopeExecutor");
            this.callId = callId;
            this.envelope = envelope;
        }

        @Override protected TLBaseModule init() { return this; }

        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            String cid = callId;
            Object tasksObj = msg.getParam("tasks");
            if (tasksObj instanceof List && !((List<?>) tasksObj).isEmpty()) {
                Object t0 = ((List<?>) tasksObj).get(0);
                if (t0 instanceof TLToolExecutor.ToolTask tt && tt.toolCallId != null)
                    cid = tt.toolCallId;
            }
            TLToolExecutor.ToolResult tr = new TLToolExecutor.ToolResult(cid,
                    TLAgentResult.toJson(TLAgentResult.toLlmView(envelope)));
            tr.envelope = envelope;
            tr.finalStatus = "done";
            List<TLToolExecutor.ToolResult> results = new ArrayList<>();
            results.add(tr);
            return createMsg().setParam(RESULT, true).setParam("results", results);
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
        @Override public void putLog(TLMsg msg, LogLevel logLevel, String tag) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag,
                                     Boolean ifWait, String threadPool, String module) { }
    }

    // ==================== 夹具 ====================

    static TLMsg chatReq(String userMessage) {
        return new TLMsg().setAction(AGENT_CHAT)
                .setSystemParam(AI_P_SESSIONID, "s1")
                .setSystemParam("userId", "u1")
                .setParam(AI_P_USERMESSAGE, userMessage);
    }

    static TLMsg plainMsg(String text) {
        return new TLMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, text);
    }

    static TLMsg submitCallMsg(String callId, Map<String, Object> args) {
        TLToolCall tc = new TLToolCall(callId, "submit_result", args);
        List<TLToolCall> calls = new ArrayList<>();
        calls.add(tc);
        return new TLMsg().setParam(RESULT, true).setParam("hasToolCalls", true)
                .setParam(AI_P_TOOLCALLS, calls);
    }

    static boolean hasSubmitResultDef(List<TLMsg> requests) {
        if (requests.isEmpty()) return false;
        Object defs = requests.get(0).getParam(AI_P_FUNCTIONDEFS);
        if (!(defs instanceof List)) return false;
        for (Object o : (List<?>) defs) {
            if (o instanceof TLFunctionDefinition def
                    && "submit_result".equals(def.getName())) return true;
        }
        return false;
    }

    static String firstUserMessage(List<TLMsg> requests) {
        if (requests.isEmpty()) return null;
        Object hist = requests.get(0).getParam(AI_P_MESSAGEHISTORY);
        if (!(hist instanceof List)) return null;
        for (Object o : (List<?>) hist) {
            if (o instanceof TLConversationHistory h
                    && h.getRole() == TLConversationHistory.Role.user) return h.getContent();
        }
        return null;
    }

    static class ProbeAgent extends TLAiAgent {
        ProbeAgent(String mode, int maxRetries) {
            super("chatProbe");
            noHistory = true;
            enableCheckpoint = false;
            todoGateEnabled = false;
            schemaFailureGateEnabled = false;
            convergenceGateEnabled = false;
            resultMode = mode;
            submitResultMaxRetries = maxRetries;
            defaultModel = "test-model";
        }

        void wire(TLBaseModule provider, TLBaseModule tm, TLBaseModule exec) {
            this.llmProvider = provider;
            this.toolManager = tm;
            this.toolExecutor = exec;
        }

        TLMsg run(TLMsg req) {
            return doChat(null, req);
        }

        void autoDelegate(String tool) {
            this.autoDelegateTool = tool;
        }

        void enableAutoRecall(TLBaseMemory memory) {
            this.autoRecallMemory = true;
            this.memoryStores = new java.util.concurrent.ConcurrentHashMap<>();
            this.memoryStores.put("fake", memory);
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
        @Override public void putLog(TLMsg msg, LogLevel logLevel, String tag) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag,
                                     Boolean ifWait, String threadPool, String module) { }
    }

    static class FakeProvider extends TLBaseModule implements TLAiAgentParamString {
        final List<TLMsg> requests = new ArrayList<>();
        final List<TLMsg> responses;
        int idx;

        FakeProvider(TLMsg... responses) {
            super("fakeProvider");
            this.responses = List.of(responses);
        }

        @Override protected TLBaseModule init() { return this; }

        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            String action = msg.getAction() == null ? "" : msg.getAction();
            if (LLM_COMPLETION.equals(action)) {
                requests.add(msg);
                if (idx >= responses.size())
                    return createMsg().setParam(RESULT, false).setParam(AI_P_RESPONSE, "no more");
                return responses.get(idx++);
            }
            if (LLM_GETDEFAULTMODEL.equals(action))
                return createMsg().setParam(RESULT, true).setParam(AI_P_MODEL, "test-model");
            if (LLM_GETSESSIONCACHESTATS.equals(action) || LLM_CLEARSESSIONCACHESTATS.equals(action))
                return createMsg().setParam(RESULT, true);
            return createMsg().setParam(RESULT, true);
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
        @Override public void putLog(TLMsg msg, LogLevel logLevel, String tag) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag,
                                     Boolean ifWait, String threadPool, String module) { }
    }

    static class FakeToolManager extends TLBaseModule implements TLAiAgentParamString {
        int resolveCalls = 0;

        FakeToolManager() {
            super("fakeToolManager");
        }

        @Override protected TLBaseModule init() { return this; }

        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            String action = msg.getAction() == null ? "" : msg.getAction();
            if (AGENT_GETFUNCTIONDEFS.equals(action)) {
                List<TLFunctionDefinition> defs = new ArrayList<>();
                Map<String, Object> props = new LinkedHashMap<>();
                props.put("type", "object");
                List<Map<String, Object>> req = new ArrayList<>();
                req.add(new LinkedHashMap<>(Map.of("type", "string")));
                Map<String, Object> schema = new LinkedHashMap<>();
                schema.put("type", "object");
                schema.put("properties", Map.of("task", Map.of("type", "string")));
                schema.put("required", List.of("task"));
                defs.add(new TLFunctionDefinition("aiagent_master", "业务总控", schema));
                return createMsg().setParam(AI_P_FUNCTIONDEFS, defs);
            }
            if (AGENT_RESOLVETOOLCALLS.equals(action)) {
                resolveCalls++;
                @SuppressWarnings("unchecked")
                List<TLToolCall> calls = (List<TLToolCall>) msg.getListParam(AI_P_TOOLCALLS, List.of());
                List<TLToolExecutor.ToolTask> tasks = new ArrayList<>();
                for (TLToolCall c : calls) {
                    TLToolExecutor.ToolTask t = new TLToolExecutor.ToolTask();
                    t.toolCallId = c.getId();
                    t.moduleName = "fakeModule";
                    t.functionName = c.getFunctionName();
                    t.args = c.getArguments();
                    tasks.add(t);
                }
                return createMsg().setParam("tasks", tasks);
            }
            return createMsg().setParam(RESULT, true);
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
        @Override public void putLog(TLMsg msg, LogLevel logLevel, String tag) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag,
                                     Boolean ifWait, String threadPool, String module) { }
    }

    static class FakeExecutor extends TLBaseModule implements TLAiAgentParamString {
        int calls = 0;

        FakeExecutor() {
            super("fakeExecutor");
        }

        @Override protected TLBaseModule init() { return this; }

        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            calls++;
            return createMsg().setParam(RESULT, true)
                    .setParam("results", new ArrayList<TLToolExecutor.ToolResult>());
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
        @Override public void putLog(TLMsg msg, LogLevel logLevel, String tag) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag,
                                     Boolean ifWait, String threadPool, String module) { }
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("  ✓ " + name); }
        else { fail++; System.out.println("  ✗ " + name); }
    }
}
