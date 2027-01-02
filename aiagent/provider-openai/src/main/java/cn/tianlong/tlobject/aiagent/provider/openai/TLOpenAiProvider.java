package cn.tianlong.tlobject.aiagent.provider.openai;

import cn.tianlong.tlobject.aiagent.*;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Request;
import okhttp3.Response;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenAI-compatible LLM Provider。
 * 支持所有兼容OpenAI Chat Completions API的服务（OpenAI、DeepSeek、Qwen、GLM等）。
 * 支持非流式completion、SSE流式completion、tool/function calling。
 *
 * 创建日期：2026/7/4
 * 作者:tianlong
 */
public class TLOpenAiProvider extends TLLlmProvider {

    public TLOpenAiProvider() {
        super();
    }

    public TLOpenAiProvider(String name) {
        super(name);
    }

    public TLOpenAiProvider(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }

    @Override
    protected String getCompletionsPath() {
        return "/v1/chat/completions";
    }

    /** 流式请求是否申请 usage 统计（stream_options.include_usage）；严格网关可配 false */
    private boolean streamIncludeUsage = true;

    /**
     * 是否在出站 assistant 消息回传 reasoning_content。DeepSeek thinking 模式要求原样带回，
     * 否则工具回合后 400（"must be passed back"）；但同一会话历史切到非思考模型或不接受该
     * 字段的 OpenAI 兼容网关时可能被拒。默认 true（保持 DeepSeek 行为），此类部署可配
     * echoReasoningContent="false" 关闭回传。
     */
    private boolean echoReasoningContent = true;

    @Override
    protected void setModuleParams() {
        super.setModuleParams();
        if (params != null && params.get("streamIncludeUsage") != null)
            streamIncludeUsage = Boolean.parseBoolean(
                    String.valueOf(params.get("streamIncludeUsage")).trim());
        if (params != null && params.get("echoReasoningContent") != null)
            echoReasoningContent = Boolean.parseBoolean(
                    String.valueOf(params.get("echoReasoningContent")).trim());
    }

    // ======================== 请求体构建 ========================

    @Override
    public String buildRequestBody(TLMsg msg, List<TLConversationHistory> messages,
                                    List<TLFunctionDefinition> tools, boolean stream) {
        JsonObject body = new JsonObject();

        // model
        body.addProperty("model", getEffectiveModel(msg));

        // messages
        JsonArray msgs = new JsonArray();
        for (TLConversationHistory h : messages) {
            // reasoning 是内部思考过程，不发给 API
            if (h.getRole() == TLConversationHistory.Role.reasoning) continue;

            JsonObject m = new JsonObject();
            m.addProperty("role", h.getRole().name());

            if (h.hasImages() && h.getRole() == TLConversationHistory.Role.user && supportVision) {
                // 图片块数组（DeepSeek/OpenAI 兼容）。图片只能出现在 user 消息中，其余角色丢弃防 400。
                // supportVision=false（文本网关）时走下面的纯文字分支：带 image_url 块会被网关 400
                JsonArray blocks = new JsonArray();
                if (h.getContent() != null && !h.getContent().isEmpty()) {
                    JsonObject tb = new JsonObject();
                    tb.addProperty("type", "text");
                    tb.addProperty("text", h.getContent());
                    blocks.add(tb);
                }
                for (TLAttachmentRef ref : h.getImages()) {
                    JsonObject ib = buildImageBlock(ref);
                    if (ib != null) blocks.add(ib);
                }
                if (blocks.size() > 0) m.add("content", blocks);
            } else if (h.getContent() != null && !h.getContent().isEmpty()) {
                m.addProperty("content", h.getContent());
            }

            // DeepSeek thinking 模式：assistant 的 reasoning_content 必须原样回传，否则下一次
            // 请求 400（"The reasoning_content in the thinking mode must be passed back"）。
            // 只有模型确实产出过推理的 assistant 消息才带该字段；普通模型/无推理消息不受影响。
            if (echoReasoningContent
                    && h.getRole() == TLConversationHistory.Role.assistant
                    && h.getReasoningContent() != null && !h.getReasoningContent().isEmpty()) {
                m.addProperty("reasoning_content", h.getReasoningContent());
            }

            // tool_calls（assistant消息中）
            if (h.getToolCalls() != null && !h.getToolCalls().isEmpty()) {
                JsonArray tcArray = new JsonArray();
                for (TLToolCall tc : h.getToolCalls()) {
                    JsonObject tcObj = new JsonObject();
                    tcObj.addProperty("id", tc.getId());
                    tcObj.addProperty("type", "function");
                    JsonObject func = new JsonObject();
                    func.addProperty("name", tc.getFunctionName());
                    // arguments 必须是 JSON 字符串，不是 JSON 对象
                    func.addProperty("arguments", gson.toJson(tc.getArguments() != null
                            ? tc.getArguments() : new LinkedHashMap<>()));
                    tcObj.add("function", func);
                    tcArray.add(tcObj);
                }
                m.add("tool_calls", tcArray);
            }

            // tool result消息
            if (h.getToolCallId() != null && !h.getToolCallId().isEmpty()) {
                m.addProperty("tool_call_id", h.getToolCallId());
            }
            if (h.getName() != null && !h.getName().isEmpty()) {
                m.addProperty("name", h.getName());
            }

            msgs.add(m);
        }
        body.add("messages", msgs);

        // tools：真实工具全量发送。仅内置澄清工具（request_clarification）时省略——
        // 否则 hasTools 恒为 true，DeepSeek 的 tools/temperature 互斥约束会让
        // temperature 对所有无真实工具的 agent 永远失效
        List<TLFunctionDefinition> toolsToSend = tools;
        boolean hasTools = (tools != null && !tools.isEmpty());
        if (hasTools && tools.size() == 1 && AGENT_REQUESTCLARITY.equals(tools.get(0).getName())) {
            toolsToSend = null;
            hasTools = false;
        }
        if (hasTools) {
            JsonArray ts = new JsonArray();
            for (TLFunctionDefinition fd : toolsToSend) {
                JsonObject t = new JsonObject();
                t.addProperty("type", "function");
                JsonObject f = new JsonObject();
                f.addProperty("name", fd.getName());
                f.addProperty("description", fd.getDescription());
                if (fd.getParameters() != null) {
                    f.add("parameters", gson.toJsonTree(fd.getParameters()));
                }
                t.add("function", f);
                ts.add(t);
            }
            body.add("tools", ts);
        }

        // M-M2：带 tools 时 DeepSeek 不接受 temperature（仅此一项互斥）；max_tokens 可正常发送
        // （真机带 tools + max_tokens 长任务已长期验证）。旧注释写成 temperature/max_tokens 有误导。
        if (!hasTools) {
            body.addProperty("temperature", getEffectiveTemperature(msg));
        }
        body.addProperty("max_tokens", getEffectiveMaxTokens(msg));
        body.addProperty("stream", stream);
        // 流式 usage：不申请时服务端不回 usage，token/缓存统计恒为 0
        if (stream && streamIncludeUsage) {
            JsonObject so = new JsonObject();
            so.addProperty("include_usage", true);
            body.add("stream_options", so);
        }

        // optional top_p
        if (msg.containsParam(AI_P_TOPP)) {
            body.addProperty("top_p", msg.getDoubleParam(AI_P_TOPP, 1.0));
        }

        // structured output: response_format（值 "json_object" 或 json_schema map）
        // 注意：DeepSeek json_object 要求 prompt 内含 "json" 字样；与 tools 的共存约束由调用方负责
        if (msg.containsParam(AI_P_RESPONSEFORMAT)) {
            Object rf = msg.getParam(AI_P_RESPONSEFORMAT);
            if (rf instanceof String) {
                JsonObject fmt = new JsonObject();
                fmt.addProperty("type", (String) rf);
                body.add("response_format", fmt);
            } else if (rf instanceof Map) {
                body.add("response_format", gson.toJsonTree(rf));
            }
        }

        // DeepSeek V3.1+/V4 native reasoning（reasoningMode=native|auto）
        String reasoningMode = msg.getStringParam(AI_P_REASONING_MODE, "off");
        if ("native".equals(reasoningMode) || "auto".equals(reasoningMode)) {
            JsonObject thinking = new JsonObject();
            thinking.addProperty("type", "enabled");
            body.add("thinking", thinking);
            // reasoning_effort: high 质量最高但更慢，默认 medium
            String effort = msg.getStringParam("reasoningEffort", "medium");
            body.addProperty("reasoning_effort", effort);
        } else if (AI_P_REASONING_MODE_DISABLED.equals(reasoningMode)) {
            // 显式关闭推理。off 是"什么都不做"，而推理模型的默认就是推理：实测 deepseek-v4-flash
            // 不传 thinking 时，稍难一点的提示词就会 reasoning_tokens=max_tokens、finish_reason=length、
            // content 为空串——纯粹烧 token。结构化输出（如生成 JSON）不需要推理过程，用这个值关掉。
            JsonObject thinking = new JsonObject();
            thinking.addProperty("type", "disabled");
            body.add("thinking", thinking);
        }

        // 标记可缓存内容（DeepSeek/OpenAI 自动服务端缓存，无需客户端修改请求体）
        if (getEffectivePromptCaching(msg) && debugMode) {
            putLog("[CACHE] OpenAI/DeepSeek auto-caching: system prompt + tools prefix cacheable server-side",
                    LogLevel.DEBUG);
        }

        return body.toString();
    }

    /** 单个附件 → image_url / file 块；文件缺失、类型非图片返回 null（调用方丢弃该图） */
    private JsonObject buildImageBlock(TLAttachmentRef ref) {
        if (ref == null || !ref.isImageLike()) return null;   // Kind.FILE 不该被当图 base64 发出去
        if (ref.getKind() == TLAttachmentRef.Kind.URL) {
            JsonObject b = new JsonObject();
            b.addProperty("type", "image_url");
            JsonObject u = new JsonObject();
            u.addProperty("url", ref.getUrl());
            if (ref.getDetail() != null) u.addProperty("detail", ref.getDetail());
            b.add("image_url", u);
            return b;
        }
        if (ref.getKind() == TLAttachmentRef.Kind.FILE_ID) {
            JsonObject b = new JsonObject();
            b.addProperty("type", "file");
            b.addProperty("file_id", ref.getFileId());
            return b;
        }
        byte[] bytes = TLAttachmentStore.readBytes(ref);
        if (bytes == null) {
            putLog("[VISION] 图片文件缺失，已丢弃: " + ref.getPath(), LogLevel.WARN);
            return null;
        }
        String mime = ref.getMime() != null ? ref.getMime() : "image/png";
        JsonObject b = new JsonObject();
        b.addProperty("type", "image_url");
        JsonObject u = new JsonObject();
        u.addProperty("url", "data:" + mime + ";base64," + java.util.Base64.getEncoder().encodeToString(bytes));
        if (ref.getDetail() != null) u.addProperty("detail", ref.getDetail());
        b.add("image_url", u);
        return b;
    }

    // ======================== 响应解析 ========================

    @Override
    public TLMsg parseResponse(String responseBody, TLMsg originalMsg) {
        TLMsg result = createMsg();
        try {
            JsonObject json = JsonParser.parseString(responseBody).getAsJsonObject();

            // 检查错误
            if (json.has("error")) {
                JsonObject error = json.getAsJsonObject("error");
                String errMsg = error.has("message") ? error.get("message").getAsString() : "Unknown error";
                return result.setParam(RESULT, false).setParam("error", errMsg);
            }

            // 解析choices
            JsonArray choices = json.getAsJsonArray("choices");
            if (choices == null || choices.size() == 0) {
                return result.setParam(RESULT, false).setParam("error", "No choices in response");
            }

            JsonObject firstChoice = choices.get(0).getAsJsonObject();
            JsonObject message = firstChoice.getAsJsonObject("message");

            // 解析finish_reason
            String finishReason = firstChoice.has("finish_reason")
                    ? firstChoice.get("finish_reason").getAsString() : null;
            result.setParam(AI_P_FINISH_REASON, finishReason);

            // 解析文本内容
            String reasoningContent = message.has("reasoning_content") && !message.get("reasoning_content").isJsonNull()
                    ? message.get("reasoning_content").getAsString() : "";
            boolean hasToolCallsInMsg = message.has("tool_calls") && !message.get("tool_calls").isJsonNull()
                    && message.getAsJsonArray("tool_calls").size() > 0;
            if (message.has("content") && !message.get("content").isJsonNull()) {
                String content = message.get("content").getAsString();
                // 兜底：空正文时把 reasoning 提升为正文——仅"答案全在推理里"才成立，
                // 工具回合/截断回合不提升（判定见 shouldPromoteReasoning）
                if (shouldPromoteReasoning(content, reasoningContent, hasToolCallsInMsg, finishReason)) {
                    content = reasoningContent;
                    // 让调用方知道这不是答案而是兜底的独白：不标记的话，"推理吃光 token"
                    // 在外层看起来和"模型正常回答了但内容是解释"一模一样，只能报成"解析不了"
                    result.setParam(AI_P_CONTENT_FROM_REASONING, true);
                }
                result.setParam(AI_P_RESPONSE, content);
            }

            // 解析 reasoning_content (DeepSeek R1/V3.1/V4 原生推理)
            if (!reasoningContent.isEmpty()) {
                // 已被提升为正文（content 为空场景）时不再单独暴露，避免重复渲染/重复入史
                if (!reasoningContent.equals(result.getStringParam(AI_P_RESPONSE, ""))) {
                    result.setParam(AI_P_REASONING, reasoningContent);
                }
            }

            // 解析tool_calls
            if (message.has("tool_calls") && !message.get("tool_calls").isJsonNull()) {
                JsonArray tcArray = message.getAsJsonArray("tool_calls");
                List<TLToolCall> toolCalls = parseToolCalls(tcArray, finishReason);
                result.setParam(AI_P_TOOLCALLS, toolCalls);
                result.setParam("hasToolCalls", !toolCalls.isEmpty());
            } else {
                result.setParam(AI_P_TOOLCALLS, new ArrayList<TLToolCall>());
                result.setParam("hasToolCalls", false);
            }

            // 解析usage
            if (json.has("usage") && !json.get("usage").isJsonNull()) {
                JsonObject usage = json.getAsJsonObject("usage");
                result.setParam("promptTokens", usage.has("prompt_tokens")
                        ? usage.get("prompt_tokens").getAsInt() : 0);
                result.setParam("completionTokens", usage.has("completion_tokens")
                        ? usage.get("completion_tokens").getAsInt() : 0);
                result.setParam("totalTokens", usage.has("total_tokens")
                        ? usage.get("total_tokens").getAsInt() : 0);
                // 推理 token：推理模型下它会和正文抢 max_tokens，是"content 为空"的第一现场证据
                // 注意: 部分网关（如联通云 aigw）会显式返回 "completion_tokens_details": null，直接 getAsJsonObject 会 ClassCastException
                if (usage.has("completion_tokens_details") && !usage.get("completion_tokens_details").isJsonNull()) {
                    JsonObject details = usage.getAsJsonObject("completion_tokens_details");
                    if (details != null && details.has("reasoning_tokens")) {
                        result.setParam(AI_P_REASONING_TOKENS, details.get("reasoning_tokens").getAsInt());
                    }
                }
                // DeepSeek 硬盘缓存字段
                if (usage.has("prompt_cache_hit_tokens")) {
                    result.setParam(AI_P_CACHEHITTOKENS, usage.get("prompt_cache_hit_tokens").getAsLong());
                }
                if (usage.has("prompt_cache_miss_tokens")) {
                    result.setParam(AI_P_CACHEMISSTOKENS, usage.get("prompt_cache_miss_tokens").getAsLong());
                }
                // OpenAI cached_tokens（prompt_tokens_details 子对象）
                if (!result.containsParam(AI_P_CACHEHITTOKENS) && usage.has("prompt_tokens_details")
                        && !usage.get("prompt_tokens_details").isJsonNull()) {
                    JsonObject details = usage.getAsJsonObject("prompt_tokens_details");
                    if (details != null && details.has("cached_tokens")) {
                        result.setParam(AI_P_CACHEHITTOKENS, details.get("cached_tokens").getAsLong());
                    }
                }
            }

            // 解析model和id
            if (json.has("model")) result.setParam("responseModel", json.get("model").getAsString());
            if (json.has("id")) result.setParam("responseId", json.get("id").getAsString());

            result.setParam(RESULT, true);
            return result;
        } catch (Exception e) {
            putLog("Parse response error: " + e.toString(), LogLevel.ERROR);
            return result.setParam(RESULT, false).setParam(EXCEPTION, e.getMessage());
        }
    }

    /**
     * 解析OpenAI tool_calls格式
     *
     * @param finishReason 响应末块的 finish_reason（stop/tool_calls/length）——
     *                     只有明确为 length 时才能把解析失败归类为 max_tokens 截断
     */
    @SuppressWarnings("unchecked")
    protected List<TLToolCall> parseToolCalls(JsonArray tcArray, String finishReason) {
        List<TLToolCall> toolCalls = new ArrayList<>();
        for (JsonElement element : tcArray) {
            JsonObject tcObj = element.getAsJsonObject();
            TLToolCall tc = new TLToolCall();
            tc.setId(tcObj.has("id") ? tcObj.get("id").getAsString() : "");
            tc.setType(tcObj.has("type") ? tcObj.get("type").getAsString() : "function");

            JsonObject func = tcObj.getAsJsonObject("function");
            if (func == null || !func.has("name")) {
                putLog("Tool call missing function name, skipping", LogLevel.WARN);
                continue;
            }
            tc.setFunctionName(func.get("name").getAsString());

            String argsStr = func.has("arguments") && !func.get("arguments").isJsonNull()
                    ? func.get("arguments").getAsString() : null;
            if (argsStr != null && !argsStr.isEmpty()) {
                try {
                    Map<String, Object> args = gson.fromJson(argsStr, Map.class);
                    tc.setArguments(args != null ? args : new LinkedHashMap<>());
                } catch (Exception e) {
                    // 非空但解析失败 = 参数被截断（典型 finish_reason=length）或模型输出损坏。
                    // 绝不能静默当空参数：那会把"无参调用"执行成一次真实工具调用
                    // （子 agent 报 missing userMessage 白烧一轮；code_execution 可能只跑半个脚本）。
                    // 归类只用于日志：Gson 对重复键/非法转义等同样抛 JsonSyntaxException，
                    // 那些与 max_tokens 无关，不能一律说成"截断"。
                    tc.setArguments(new LinkedHashMap<>());
                    tc.setArgumentsInvalid(true);
                    putLog("Tool call arguments 解析失败（" + classifyToolArgsFailure(finishReason, e)
                            + "）: function=" + tc.getFunctionName() + ", len=" + argsStr.length()
                            + ", finish_reason=" + finishReason + ", error=" + e, LogLevel.WARN);
                }
            }
            toolCalls.add(tc);
        }
        return toolCalls;
    }

    /**
     * 归类 tool_call arguments 的 JSON 解析失败（仅用于日志/诊断，不影响执行决策）。
     *
     * <p>为什么不能一律写"被 max_tokens 截断"：Gson 的 Map 适配器对重复键、非法转义、
     * 非法字面量等都会抛 JsonSyntaxException——这些与输出长度无关。2026-10-31 真机
     * code_execution 参数 len=2888（max_tokens=8192）报的却是 {@code duplicate key: language}，
     * 按旧文案排查会被引向"减少单次输出"，南辕北辙。finish_reason 只在接口明确给出
     * length 时才能作为截断证据。
     */
    protected static String classifyToolArgsFailure(String finishReason, Exception e) {
        String msg = e == null || e.getMessage() == null ? "" : e.getMessage();
        if (msg.contains("duplicate key")) return "JSON 非法：重复键";
        if ("length".equals(finishReason)) return "被 max_tokens 截断";
        // Gson 的 EOF 类报错（Unterminated string / End of input）通常意味着输出中途断了
        if (msg.contains("Unterminated") || msg.contains("End of input")
                || msg.contains("Unexpected end")) return "JSON 不完整（疑似输出中断）";
        return "JSON 格式错误";
    }

    // ======================== 核心动作实现 ========================

    @Override
    @SuppressWarnings("unchecked")
    protected TLMsg completion(Object fromWho, TLMsg msg) {
        // 提取参数
        List<TLConversationHistory> messages =
                (List<TLConversationHistory>) msg.getListParam(AI_P_MESSAGEHISTORY, new ArrayList<>());
        List<TLFunctionDefinition> tools =
                (List<TLFunctionDefinition>) msg.getListParam(AI_P_FUNCTIONDEFS, null);

        // 构建请求体
        String jsonBody = buildRequestBody(msg, messages, tools, false);

        // 发送HTTP请求
        long traceStart = System.currentTimeMillis();
        Request request = buildCompletionRequest(jsonBody, msg);
        putLog("LLM request to: " + request.url(), LogLevel.DEBUG);

        TLMsg httpResult = executeHttpRequest(request, fromWho, msg);

        // debug trace: 记录原始请求/响应
        traceLlmCall(
                msg.getStringParam(AI_P_SESSIONID, "default"),
                msg.getSource() != null ? msg.getSource().toString() : "unknown",
                jsonBody,
                httpResult.getStringParam(AI_P_RESPONSEBODY, ""),
                httpResult.getIntParam(AI_P_HTTPSTATUS, 0),
                getEffectiveModel(msg),
                System.currentTimeMillis() - traceStart,
                msg.getStringParam(AI_P_ROUNDID, ""),
                msg.getStringParam("userId", msg.getStringParam(AI_P_USERID, null))
        );

        if (!httpResult.parseBoolean(RESULT, false)) {
            return httpResult;
        }

        // 解析响应
        String responseBody = httpResult.getStringParam(AI_P_RESPONSEBODY, "");
        TLMsg parsedResult = parseResponse(responseBody, msg);

        // 累加并记录缓存统计
        long cacheHit = parsedResult.getLongParam(AI_P_CACHEHITTOKENS, 0L);
        long cacheMiss = parsedResult.getLongParam(AI_P_CACHEMISSTOKENS, 0L);
        if (cacheHit > 0 || cacheMiss > 0) {
            String sid = msg.getStringParam(AI_P_SESSIONID, "default");
            long[] totals = accumulateCacheStats(sid, 0, cacheHit, cacheMiss);
            parsedResult.setParam(AI_P_CACHEHITTOKENS_TOTAL, clampInt(totals[1]));
            parsedResult.setParam(AI_P_CACHEMISSTOKENS_TOTAL, clampInt(totals[2]));
            logCacheEvent(sid, 0, cacheHit, cacheMiss, getEffectiveModel(msg));
        }

        // 合并HTTP元信息
        parsedResult.setParam(AI_P_HTTPSTATUS, httpResult.getParam(AI_P_HTTPSTATUS));
        return parsedResult;
    }

    @Override
    protected TLMsg embed(Object fromWho, TLMsg msg) {
        String text = msg.getStringParam(AI_P_EMBEDTEXT, "");
        if (text.isEmpty()) {
            return createMsg().setParam(RESULT, false).setParam("error", "embedText required");
        }
        String model = msg.getStringParam(AI_P_EMBEDDINGMODEL, "text-embedding-3-small");

        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.addProperty("input", text);

        Request request = buildHttpRequest("/v1/embeddings", gson.toJson(body), null);
        TLMsg httpResult = executeHttpRequest(request, fromWho, msg);

        if (!httpResult.parseBoolean(RESULT, false)) {
            return httpResult;
        }

        try {
            String responseBody = httpResult.getStringParam(AI_P_RESPONSEBODY, "");
            JsonObject json = JsonParser.parseString(responseBody).getAsJsonObject();
            JsonArray data = json.getAsJsonArray("data");
            if (data == null || data.isEmpty()) {
                return createMsg().setParam(RESULT, false).setParam("error", "no embedding data returned");
            }
            JsonArray embedding = data.get(0).getAsJsonObject().getAsJsonArray("embedding");
            float[] vector = new float[embedding.size()];
            for (int i = 0; i < embedding.size(); i++) {
                vector[i] = embedding.get(i).getAsFloat();
            }
            return createMsg().setParam(RESULT, true).setParam(AI_P_EMBEDDING, vector);
        } catch (Exception e) {
            return createMsg().setParam(RESULT, false).setParam(EXCEPTION, e.getMessage());
        }
    }

    @Override
    protected TLMsg completionStream(Object fromWho, TLMsg msg) {
        return doCompletionStream(fromWho, msg);
    }

    @Override
    protected Callback createStreamCallback(String resultFor, String resultAction,
                                             String sessionId, TLMsg msg) {
        return new StreamCallback(resultFor, resultAction, sessionId, msg);
    }

    @Override
    protected TLMsg listModels(Object fromWho, TLMsg msg) {
        String path = "/v1/models";
        // 需要 GET 请求（buildHttpRequest 构造的是 POST，别用）
        Request getRequest = new Request.Builder()
                .url(joinBaseUrl(apiBaseUrl, path))
                .get()
                .addHeader("Authorization", "Bearer " + apiKey)
                .build();

        TLMsg httpResult = executeHttpRequest(getRequest, fromWho, msg);
        if (!httpResult.parseBoolean(RESULT, false)) {
            return httpResult;
        }

        try {
            String body = httpResult.getStringParam(AI_P_RESPONSEBODY, "");
            JsonObject json = JsonParser.parseString(body).getAsJsonObject();
            JsonArray data = json.getAsJsonArray("data");
            List<String> models = new ArrayList<>();
            if (data != null) {
                for (JsonElement e : data) {
                    String id = e.getAsJsonObject().get("id").getAsString();
                    models.add(id);
                }
            }
            return createMsg().setParam(RESULT, true).setParam("models", models);
        } catch (Exception e) {
            return createMsg().setParam(RESULT, false).setParam(EXCEPTION, e.getMessage());
        }
    }

    /**
     * 空正文时是否应把 reasoning 提升为正文。该兜底只对"答案全在 reasoning 里"成立：
     * 模型正常收尾（非 length）+ 未调工具 + 正文空 + 确有推理，四条缺一不可。
     * <ul>
     *   <li>工具回合：载荷是 tool_calls，正文可空（API 接受，本库流量有先例）；推理只是调度独白，
     *       提升会把英文思考当"回复"存进历史（重登可见、还被每轮回传）；</li>
     *   <li>截断回合（finish_reason=length）：推理吃光 max_tokens，正文根本没写出来——
     *       独白不是答案，提升会把思考当成品传播（写诗/汉堡披萨实测）。</li>
     * </ul>
     * 非流式与流式两处共用本判定，防两处漂移。
     */
    static boolean shouldPromoteReasoning(String content, String reasoning,
                                          boolean hasToolCalls, String finishReason) {
        if (content != null && !content.isEmpty()) return false;
        if (reasoning == null || reasoning.isEmpty()) return false;
        if (hasToolCalls) return false;
        return !"length".equals(finishReason);
    }

    // ======================== SSE流式回调内部类 ========================

    protected class StreamCallback implements Callback {
        private final String resultFor;
        private final String resultAction;
        private final String sessionId;
        private final String roundId;
        private final TLMsg originalMsg;
        private final StringBuilder contentBuilder = new StringBuilder();
        private final StringBuilder reasoningBuilder = new StringBuilder();
        private final List<TLToolCall> accumulatedToolCalls = new ArrayList<>();
        /** 末块携带的 finish_reason（stop/tool_calls/length）——判定截断与是否可提升的依据 */
        private String finishReason = null;
        /** done 只能发一次：{@code [DONE]} 分支与 EOF 收尾共用 */
        private boolean doneSent = false;
        /** 流式 usage（stream_options.include_usage；末块 choices 为空时携带） */
        private long usagePrompt = 0, usageCompletion = 0, usageTotal = 0;
        private long usageCacheHit = 0, usageCacheMiss = 0, usageCacheCreation = 0;

        public StreamCallback(String resultFor, String resultAction, String sessionId, TLMsg originalMsg) {
            this.resultFor = resultFor;
            this.resultAction = resultAction;
            this.sessionId = sessionId;
            this.originalMsg = originalMsg;
            this.roundId = originalMsg.getStringParam(AI_P_ROUNDID, "");
        }

        /** 流事件统一带 sessionId + roundId：Agent 侧据此丢弃上一轮的迟到事件。 */
        private TLMsg streamEvent(String action) {
            TLMsg m = createMsg().setAction(action).setParam(AI_P_SESSIONID, sessionId);
            if (roundId != null && !roundId.isEmpty()) m.setParam(AI_P_ROUNDID, roundId);
            return m;
        }

        /** 处理一个完整 SSE 事件（多行 data 已按规范用 \n 连接）。 */
        private void handleSseEvent(String data) {
            if ("[DONE]".equals(data.trim())) {
                finishStream(false);
                return;
            }
            try {
                JsonObject chunk = JsonParser.parseString(data).getAsJsonObject();
                // usage 块（choices 通常为空数组）：OpenAI/DeepSeek 流式末块
                if (chunk.has("usage") && !chunk.get("usage").isJsonNull()) {
                    JsonObject u = chunk.getAsJsonObject("usage");
                    if (u.has("prompt_tokens") && !u.get("prompt_tokens").isJsonNull())
                        usagePrompt = u.get("prompt_tokens").getAsLong();
                    if (u.has("completion_tokens") && !u.get("completion_tokens").isJsonNull())
                        usageCompletion = u.get("completion_tokens").getAsLong();
                    if (u.has("total_tokens") && !u.get("total_tokens").isJsonNull())
                        usageTotal = u.get("total_tokens").getAsLong();
                    if (u.has("prompt_cache_hit_tokens") && !u.get("prompt_cache_hit_tokens").isJsonNull())
                        usageCacheHit = u.get("prompt_cache_hit_tokens").getAsLong();
                    if (u.has("prompt_cache_miss_tokens") && !u.get("prompt_cache_miss_tokens").isJsonNull())
                        usageCacheMiss = u.get("prompt_cache_miss_tokens").getAsLong();
                    if (u.has("cache_creation_input_tokens") && !u.get("cache_creation_input_tokens").isJsonNull())
                        usageCacheCreation = u.get("cache_creation_input_tokens").getAsLong();
                }
                JsonArray choices = chunk.getAsJsonArray("choices");
                if (choices != null && choices.size() > 0) {
                    JsonObject choice = choices.get(0).getAsJsonObject();
                    // finish_reason 由末块携带（stop/tool_calls/length）——截断判定与提升守卫的依据
                    if (choice.has("finish_reason") && !choice.get("finish_reason").isJsonNull()) {
                        finishReason = choice.get("finish_reason").getAsString();
                    }
                    JsonObject delta = choice.getAsJsonObject("delta");

                    // 文本块
                    if (delta != null && delta.has("content") && !delta.get("content").isJsonNull()) {
                        String text = delta.get("content").getAsString();
                        contentBuilder.append(text);

                        TLMsg chunkMsg = streamEvent(resultAction)
                                .setParam(AI_P_CHUNK, text);
                        putMsg(resultFor, chunkMsg);
                    }

                    // 推理思考块 (DeepSeek R1/V3.1/V4 reasoning_content)
                    if (delta != null && delta.has("reasoning_content") && !delta.get("reasoning_content").isJsonNull()) {
                        String reasoningText = delta.get("reasoning_content").getAsString();
                        reasoningBuilder.append(reasoningText);
                        TLMsg reasoningChunkMsg = streamEvent(resultAction)
                                .setParam(AI_P_REASONING_CHUNK, reasoningText);
                        putMsg(resultFor, reasoningChunkMsg);
                    }

                    // tool_calls块（流式累积）
                    if (delta != null && delta.has("tool_calls") && !delta.get("tool_calls").isJsonNull()) {
                        JsonArray tcArray = delta.getAsJsonArray("tool_calls");
                        for (JsonElement tcEl : tcArray) {
                            JsonObject tcObj = tcEl.getAsJsonObject();
                            // M-M1：index 范围校验 + 缺省 index 时按新 id 判定新槽位
                            // 旧实现缺省 index 恒 0（并行工具调用全并进 0 号槽、id 互相覆盖），
                            // 超大 index 无界追加可 OOM
                            int index;
                            String tcId = tcObj.has("id") && !tcObj.get("id").isJsonNull()
                                    ? tcObj.get("id").getAsString() : null;
                            if (tcObj.has("index") && !tcObj.get("index").isJsonNull()) {
                                index = tcObj.get("index").getAsInt();
                            } else {
                                index = 0;
                                int last = accumulatedToolCalls.size() - 1;
                                if (last >= 0) {
                                    TLToolCall cur = accumulatedToolCalls.get(last);
                                    boolean newId = tcId != null && !tcId.isEmpty()
                                            && cur.getId() != null && !tcId.equals(cur.getId());
                                    boolean hasName = tcObj.has("function") && !tcObj.get("function").isJsonNull()
                                            && tcObj.getAsJsonObject("function").has("name");
                                    if (newId || (hasName && cur.getFunctionName() != null
                                            && !cur.getFunctionName().isEmpty()
                                            && (cur.getId() == null || cur.getId().isEmpty()))) {
                                        index = last + 1;
                                    } else {
                                        index = last;
                                    }
                                }
                            }
                            if (index < 0 || index >= 64) {
                                putLog("SSE tool_calls index 越界（已丢弃）: index=" + index
                                        + " tcId=" + tcId, LogLevel.WARN);
                                continue;
                            }
                            // 确保list足够长
                            while (accumulatedToolCalls.size() <= index) {
                                accumulatedToolCalls.add(new TLToolCall());
                            }
                            TLToolCall tc = accumulatedToolCalls.get(index);

                            if (tcObj.has("id") && !tcObj.get("id").isJsonNull()) {
                                tc.setId(tcObj.get("id").getAsString());
                            }
                            if (tcObj.has("type") && !tcObj.get("type").isJsonNull()) {
                                tc.setType(tcObj.get("type").getAsString());
                            }
                            if (tcObj.has("function") && !tcObj.get("function").isJsonNull()) {
                                JsonObject func = tcObj.getAsJsonObject("function");
                                if (func.has("name") && !func.get("name").isJsonNull()) {
                                    tc.setFunctionName(func.get("name").getAsString());
                                }
                                if (func.has("arguments") && !func.get("arguments").isJsonNull()) {
                                    String argsFragment = func.get("arguments").getAsString();
                                    if (tc.getArguments() == null) {
                                        tc.setArguments(new LinkedHashMap<>());
                                    }
                                    // 累积arguments片段，最终由完成信号合并
                                    // 流式tool call参数累积到metadata中
                                    String prevArgs = (String) (tc.getArguments().containsKey("_rawArgs")
                                            ? tc.getArguments().get("_rawArgs") : "");
                                    tc.getArguments().put("_rawArgs", prevArgs + argsFragment);
                                }
                            }
                        }
                    }
                }
            } catch (Exception parseErr) {
                putLog("SSE parse error: " + parseErr.toString(), LogLevel.WARN);
            }
        }

        /**
         * 统一收尾：{@code data: [DONE]} 与流正常 EOF 都走这里，保证只发一次 done。
         * EOF 且未收到终止标记时标记 finish_reason=incomplete——此前不发 done 也不发 error，
         * ChatTurn 的 StreamHandle.await 只能等满 600s，累积正文/tool_calls 全丢。
         */
        private void finishStream(boolean eofWithoutDone) {
            if (doneSent) return;
            doneSent = true;

            // 解析流式累积的tool call arguments
            for (TLToolCall tc : accumulatedToolCalls) {
                if (tc.getArguments() != null && tc.getArguments().containsKey("_rawArgs")) {
                    String rawArgs = (String) tc.getArguments().remove("_rawArgs");
                    if (rawArgs != null && !rawArgs.isEmpty()) {
                        try {
                            Map<String, Object> parsed = gson.fromJson(rawArgs, Map.class);
                            tc.setArguments(parsed != null ? parsed : new LinkedHashMap<>());
                        } catch (Exception e) {
                            // 与非流式同一守卫：截断的参数不能当空参数执行
                            tc.setArguments(new LinkedHashMap<>());
                            tc.setArgumentsInvalid(true);
                            putLog("Streamed tool call arguments 解析失败（"
                                    + classifyToolArgsFailure(finishReason, e) + "）: function="
                                    + tc.getFunctionName() + ", len=" + rawArgs.length()
                                    + ", finish_reason=" + finishReason + ", error=" + e, LogLevel.WARN);
                        }
                    }
                }
            }
            // 过滤 index 跳跃产生的空占位（functionName=null）：否则模型会收到假 tool call
            List<TLToolCall> validToolCalls = new ArrayList<>();
            for (TLToolCall tc : accumulatedToolCalls) {
                if (tc != null && tc.getFunctionName() != null && !tc.getFunctionName().isEmpty())
                    validToolCalls.add(tc);
            }
            // 发送完成信号
            String finalContent = contentBuilder.toString();
            // 兜底：空正文时把 reasoning 提升为正文——与非流式同一判定
            //（工具回合/截断回合不提升，防思考冒充成果；见 shouldPromoteReasoning）
            boolean contentFromReasoning = false;
            if (shouldPromoteReasoning(finalContent, reasoningBuilder.toString(),
                    !validToolCalls.isEmpty(), finishReason)) {
                finalContent = reasoningBuilder.toString();
                reasoningBuilder.setLength(0); // 已提升，doneMsg 不再重复携带
                contentFromReasoning = true;
            }
            TLMsg doneMsg = streamEvent(resultAction)
                    .setParam(AI_P_STREAMDONE, true)
                    .setParam(AI_P_RESPONSE, finalContent);
            if (finishReason != null) doneMsg.setParam(AI_P_FINISH_REASON, finishReason);
            else if (eofWithoutDone) doneMsg.setParam(AI_P_FINISH_REASON, "incomplete");
            if (contentFromReasoning) doneMsg.setParam(AI_P_CONTENT_FROM_REASONING, true);
            if (reasoningBuilder.length() > 0) {
                doneMsg.setParam(AI_P_REASONING, reasoningBuilder.toString());
            }
            if (!validToolCalls.isEmpty()) {
                doneMsg.setParam(AI_P_TOOLCALLS, validToolCalls);
                doneMsg.setParam("hasToolCalls", true);
            }
            // 流式 usage（include_usage）：token/缓存统计回填
            if (usagePrompt > 0) doneMsg.setParam(AI_P_PROMPTTOKENS, usagePrompt);
            if (usageCompletion > 0) doneMsg.setParam(AI_P_COMPLETIONTOKENS, usageCompletion);
            if (usageTotal > 0) doneMsg.setParam(AI_P_TOTALTOKENS, usageTotal);
            if (usageCacheHit > 0) doneMsg.setParam(AI_P_CACHEHITTOKENS, usageCacheHit);
            if (usageCacheMiss > 0) doneMsg.setParam(AI_P_CACHEMISSTOKENS, usageCacheMiss);
            if (usageCacheCreation > 0) doneMsg.setParam(AI_P_CACHECREATIONTOKENS, usageCacheCreation);
            // 与非流式 / Claude 流式同一口径：累加会话级缓存统计并回填 totals（聊天默认走流式，
            // 此前缺这一步导致 OpenAI 兼容模型会话级缓存命中统计恒为 0）
            if (usageCacheHit > 0 || usageCacheMiss > 0 || usageCacheCreation > 0) {
                long[] totals = accumulateCacheStats(sessionId,
                        usageCacheCreation, usageCacheHit, usageCacheMiss);
                doneMsg.setParam(AI_P_CACHECREATIONTOKENS_TOTAL, clampInt(totals[0]));
                doneMsg.setParam(AI_P_CACHEHITTOKENS_TOTAL, clampInt(totals[1]));
                doneMsg.setParam(AI_P_CACHEMISSTOKENS_TOTAL, clampInt(totals[2]));
                logCacheEvent(sessionId, usageCacheCreation, usageCacheHit, usageCacheMiss,
                        getEffectiveModel(originalMsg));
            }
            putMsg(resultFor, doneMsg);
        }

        @Override
        public void onFailure(Call call, IOException e) {
            TLMsg errMsg = streamEvent(resultAction)
                    .setParam(AI_P_STREAMERROR, e.getMessage());
            putMsg(resultFor, errMsg);
        }

        @Override
        public void onResponse(Call call, Response response) throws IOException {
            if (!response.isSuccessful()) {
                String snippet = readErrorBodySnippet(response, 300);
                String err = "HTTP " + response.code() + (snippet.isEmpty() ? "" : ": " + snippet);
                TLMsg errMsg = streamEvent(resultAction)
                        .setParam(AI_P_STREAMERROR, err);
                putMsg(resultFor, errMsg);
                response.close();
                return;
            }

            try (Response resp = response;
                 BufferedReader reader = new BufferedReader(
                    new InputStreamReader(response.body().byteStream(),
                            java.nio.charset.StandardCharsets.UTF_8))) {
                // 按 SSE 规范解析：空行为事件边界；data: 后可无空格；多行 data 用 \n 连接
                StringBuilder dataBuf = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isEmpty()) {
                        if (dataBuf.length() > 0) {
                            handleSseEvent(dataBuf.toString());
                            dataBuf.setLength(0);
                        }
                        continue;
                    }
                    if (line.startsWith("data:")) {
                        String data = line.substring(5);
                        if (data.startsWith(" ")) data = data.substring(1);
                        if (dataBuf.length() > 0) dataBuf.append('\n');
                        dataBuf.append(data);
                    }
                    // event:/id:/retry:/注释行忽略
                }
                if (dataBuf.length() > 0) handleSseEvent(dataBuf.toString());
                // 正常 EOF 但服务端没发 [DONE]：必须收尾发 done（doneSent 保证 [DONE] 后不重复）
                finishStream(true);
            } catch (IOException | RuntimeException e) {
                // 进入 onResponse 后 OkHttp 不再回调 onFailure（4.x：completedNormally 在
                // 调用 onResponse 前已置 true，异常只进 Platform.log）——读流中途断连/解析
                // 异常若在这里吞掉，Agent 侧 StreamHandle.await 只能等满 600s。
                // 主动补一帧 streamError 让等待线程立即收尾；用户取消走的是同一路径，
                // 但 ChatTurn 先判 isCancelled → 仍按「已中断」收口，不会多出错误气泡。
                finishStreamError(e);
            }
        }

        /** 读流中途异常收尾：done 未发过时补一帧 streamError（e.getMessage() 可为 null）。 */
        private void finishStreamError(Throwable e) {
            if (doneSent) return;
            doneSent = true;
            String msg = e == null ? null : e.getMessage();
            if (msg == null || msg.isEmpty())
                msg = e == null ? "stream read failed" : e.getClass().getSimpleName();
            putMsg(resultFor, streamEvent(resultAction).setParam(AI_P_STREAMERROR, msg));
        }
    }
}
