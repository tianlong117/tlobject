package cn.tianlong.tlobject.aiagent.provider.claude;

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
 * Anthropic Claude API Provider。
 * 实现Anthropic Messages API格式的请求构建和响应解析。
 * 支持Claude 3/4系列模型的tool_use功能。
 *
 * 创建日期：2026/7/4
 * 作者:tianlong
 */
public class TLClaudeProvider extends TLLlmProvider {

    /** Anthropic API版本头 */
    private static final String ANTHROPIC_VERSION = "2023-06-01";

    public TLClaudeProvider() {
        super();
    }

    public TLClaudeProvider(String name) {
        super(name);
    }

    public TLClaudeProvider(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }

    /**
     * 旧历史（来自 OpenAI 协议 provider）的 assistant tool_use 没有 thinking 块；
     * DeepSeek 的 Anthropic 兼容端点要求 thinking 模式回传，否则 400。开启后对缺失的
     * tool_use 历史补一个空 thinking + 随机 signature（DeepSeek 实测接受；真实 Anthropic
     * 会校验签名，默认关闭）。
     */
    private boolean fillMissingThinking = false;

    @Override
    protected void setModuleParams() {
        super.setModuleParams();
        if (params != null && params.get("fillMissingThinking") != null)
            fillMissingThinking = Boolean.parseBoolean(
                    String.valueOf(params.get("fillMissingThinking")).trim());
    }

    @Override
    protected String getCompletionsPath() {
        return "/v1/messages";
    }

    // ======================== HTTP头覆写 ========================

    @Override
    protected Map<String, String> buildHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        if (apiKey != null && !apiKey.isEmpty()) {
            headers.put("x-api-key", apiKey);
        }
        headers.put("anthropic-version", ANTHROPIC_VERSION);
        // Prompt caching beta 头（仅在配置启用时发送）
        if (enablePromptCaching) {
            headers.put("anthropic-beta", promptCachingBeta);
        }
        return headers;
    }

    // ======================== 请求体构建 ========================

    @Override
    public String buildRequestBody(TLMsg msg, List<TLConversationHistory> messages,
                                    List<TLFunctionDefinition> tools, boolean stream) {
        JsonObject body = new JsonObject();

        // model
        body.addProperty("model", getEffectiveModel(msg));

        // max_tokens (required by Anthropic)
        body.addProperty("max_tokens", getEffectiveMaxTokens(msg));

        // stream
        body.addProperty("stream", stream);

        // temperature
        body.addProperty("temperature", getEffectiveTemperature(msg));

        // 提取system消息并分开设置：Anthropic 只有单个顶层 system 字段，buildSendList 会发
        // 多条 system（主 system prompt + 记忆 + todo/门禁提醒）——必须按顺序拼接，不能只留
        // 最后一条（否则主系统提示被覆盖丢失）。
        StringBuilder systemBuilder = new StringBuilder();
        JsonArray msgsArray = new JsonArray();
        // 连续 tool 消息合并成**同一条** user 消息：Anthropic 要求 assistant 的每个
        // tool_use 都在紧随其后的同一条 user 消息里有对应 tool_result；每个 tool 各自
        // 一条 user 消息时，并行多工具会报 "tool_use ids ... without tool_result"。
        JsonArray lastToolResultContent = null;
        for (TLConversationHistory h : messages) {
            // reasoning 是内部思考过程，不发给 API
            if (h.getRole() == TLConversationHistory.Role.reasoning) continue;

            if (h.getRole() == TLConversationHistory.Role.system) {
                String sc = h.getContent();
                if (sc != null && !sc.isEmpty()) {
                    if (systemBuilder.length() > 0) systemBuilder.append('\n');
                    systemBuilder.append(sc);
                }
                continue;
            }

            // tool_result块（tool角色消息）：合并进上一条 tool-result user 消息
            if (h.getRole() == TLConversationHistory.Role.tool) {
                JsonObject toolResult = new JsonObject();
                toolResult.addProperty("type", "tool_result");
                toolResult.addProperty("tool_use_id", h.getToolCallId());
                if (h.getContent() != null) {
                    toolResult.addProperty("content", h.getContent());
                }
                if (lastToolResultContent == null) {
                    JsonObject m = new JsonObject();
                    m.addProperty("role", "user");
                    lastToolResultContent = new JsonArray();
                    m.add("content", lastToolResultContent);
                    msgsArray.add(m);
                }
                lastToolResultContent.add(toolResult);
                continue;
            }
            lastToolResultContent = null;

            JsonObject m = new JsonObject();
            m.addProperty("role", h.getRole().name());

            // 构建content数组（Anthropic格式）
            JsonArray content = new JsonArray();

            // extended thinking 原始块必须排在最前原样回传（thinking+signature /
            // redacted_thinking+data）；否则开了 thinking 的工具回合下一轮被 API 拒绝
            boolean hasThinking = false;
            if (h.getRole() == TLConversationHistory.Role.assistant && h.getMetadata() != null) {
                Object tbRaw = h.getMetadata().get(AI_P_THINKINGBLOCKS);
                if (tbRaw instanceof List) {
                    for (Object o : (List<?>) tbRaw) {
                        if (o instanceof Map) {
                            content.add(gson.toJsonTree(o).getAsJsonObject());
                            hasThinking = true;
                        }
                    }
                }
            }
            // 兼容开关：OpenAI 协议产生的旧工具历史没有 thinking 块，DeepSeek Anthropic
            // 端点会报 "thinking ... must be passed back"；补空 thinking + 随机 signature
            if (fillMissingThinking && h.getRole() == TLConversationHistory.Role.assistant
                    && !hasThinking && h.getToolCalls() != null && !h.getToolCalls().isEmpty()) {
                JsonObject synth = new JsonObject();
                synth.addProperty("type", "thinking");
                synth.addProperty("thinking", "");
                synth.addProperty("signature", java.util.UUID.randomUUID().toString());
                content.add(synth);   // 此处在 text/tool_use 之前，天然排首位
            }

            if (h.getContent() != null && !h.getContent().isEmpty()) {
                JsonObject textBlock = new JsonObject();
                textBlock.addProperty("type", "text");
                textBlock.addProperty("text", h.getContent());
                content.add(textBlock);
            }

            if (h.hasImages() && h.getRole() == TLConversationHistory.Role.user) {
                for (TLAttachmentRef ref : h.getImages()) {
                    JsonObject ib = buildClaudeImageBlock(ref);
                    if (ib != null) content.add(ib);
                }
            }

            // tool_use块（assistant消息中的tool calls）
            if (h.getToolCalls() != null && !h.getToolCalls().isEmpty()) {
                for (TLToolCall tc : h.getToolCalls()) {
                    JsonObject toolUse = new JsonObject();
                    toolUse.addProperty("type", "tool_use");
                    toolUse.addProperty("id", tc.getId());
                    toolUse.addProperty("name", tc.getFunctionName());
                    toolUse.add("input", gson.toJsonTree(tc.getArguments() != null
                            ? tc.getArguments() : new LinkedHashMap<>()));
                    content.add(toolUse);
                }
            }

            m.add("content", content);
            msgsArray.add(m);
        }
        body.add("messages", msgsArray);

        // system (Anthropic分离的system prompt——多条 system 已按顺序拼接)
        String systemMsg = systemBuilder.length() > 0 ? systemBuilder.toString() : null;
        if (systemMsg != null && !systemMsg.isEmpty()) {
            boolean caching = getEffectivePromptCaching(msg);
            if (caching) {
                // 转换为内容块数组格式以支持 cache_control
                JsonArray systemBlocks = new JsonArray();
                JsonObject textBlock = new JsonObject();
                textBlock.addProperty("type", "text");
                textBlock.addProperty("text", systemMsg);
                JsonObject cacheControl = new JsonObject();
                cacheControl.addProperty("type", "ephemeral");
                textBlock.add("cache_control", cacheControl);
                systemBlocks.add(textBlock);
                body.add("system", systemBlocks);
            } else {
                body.addProperty("system", systemMsg);
            }
        }

        // tools
        if (tools != null && !tools.isEmpty()) {
            JsonArray ts = new JsonArray();
            for (TLFunctionDefinition fd : tools) {
                JsonObject t = new JsonObject();
                t.addProperty("name", fd.getName());
                t.addProperty("description", fd.getDescription());
                if (fd.getParameters() != null) {
                    t.add("input_schema", gson.toJsonTree(fd.getParameters()));
                }
                ts.add(t);
            }
            // 对最后一个 tool 添加 cache_control 断点（启用缓存时）
            if (getEffectivePromptCaching(msg)) {
                addCacheControlToLast(ts);
            }
            body.add("tools", ts);
        }

        // top_p
        if (msg.containsParam(AI_P_TOPP)) {
            body.addProperty("top_p", msg.getDoubleParam(AI_P_TOPP, 1.0));
        }

        // stop_sequences
        if (msg.containsParam(AI_P_STOP)) {
            JsonArray stops = new JsonArray();
            String stopStr = msg.getStringParam(AI_P_STOP, "");
            if (!stopStr.isEmpty()) {
                for (String s : stopStr.split(",")) {
                    stops.add(s.trim());
                }
                body.add("stop_sequences", stops);
            }
        }

        // thinking (Claude Extended Thinking)
        // - reasoningMode=native|auto 时显式开启
        // - Claude Fable / Opus 家族强制要求 thinking 参数（API 硬约束），即使 off 也发最小 budget
        //   按家族名匹配（曾写死 fable-5/opus-4，新版本号会漏判）
        String reasoningMode = msg.getStringParam(AI_P_REASONING_MODE, "off");
        String model = getEffectiveModel(msg);
        boolean isThinkingModel = model != null && (model.contains("fable") || model.contains("opus"));
        boolean shouldEnableThinking = "native".equals(reasoningMode) || "auto".equals(reasoningMode) || isThinkingModel;

        if (shouldEnableThinking) {
            JsonObject thinking = new JsonObject();
            thinking.addProperty("type", "enabled");
            int budget = msg.getIntParam(AI_P_THINKING_BUDGET, 4000);
            // M-M4：Anthropic 硬约束 budget_tokens >= 1024 且 < max_tokens；旧实现只在
            // maxTokens 很小时压到 511 等 <1024 值 → 请求必 400。不足时自动抬升 max_tokens。
            if (budget < 1024) budget = 1024;
            if (!"native".equals(reasoningMode) && !"auto".equals(reasoningMode)) {
                // 模型硬约束：off/prompt 模式下也发最小 budget
                budget = Math.min(budget, 1024);
            }
            int effMax = getEffectiveMaxTokens(msg);
            if (effMax < budget + 1) {
                effMax = budget + 1;
                body.addProperty("max_tokens", effMax);
            }
            budget = Math.min(budget, Math.max(1024, effMax - 1));
            thinking.addProperty("budget_tokens", budget);
            body.add("thinking", thinking);
            // Claude thinking 与 temperature/top_p 冲突，移除
            body.remove("temperature");
            body.remove("top_p");
        }

        return body.toString();
    }

    /** 附件 → Anthropic image 块；FILE_ID 在 Claude 侧无对应形态、Kind.FILE 非图片，均降级丢弃 */
    private JsonObject buildClaudeImageBlock(TLAttachmentRef ref) {
        if (ref == null || !ref.isImageLike()) return null;
        if (ref.getKind() == TLAttachmentRef.Kind.FILE_ID) return null;
        JsonObject b = new JsonObject();
        b.addProperty("type", "image");
        JsonObject src = new JsonObject();
        if (ref.getKind() == TLAttachmentRef.Kind.URL) {
            src.addProperty("type", "url");
            src.addProperty("url", ref.getUrl());
        } else {
            byte[] bytes = TLAttachmentStore.readBytes(ref);
            if (bytes == null) {
                putLog("[VISION] 图片文件缺失，已丢弃: " + ref.getPath(), LogLevel.WARN);
                return null;
            }
            src.addProperty("type", "base64");
            src.addProperty("media_type", ref.getMime() != null ? ref.getMime() : "image/png");
            src.addProperty("data", java.util.Base64.getEncoder().encodeToString(bytes));
        }
        b.add("source", src);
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

            // 解析停止原因
            String stopReason = json.has("stop_reason") ? json.get("stop_reason").getAsString() : null;
            // 非流式同样映射到框架 finish_reason 语义：max_tokens 截断必须能触发"被截断"告知
            String mappedFinish = stopReason == null ? null
                    : "max_tokens".equals(stopReason) ? "length"
                    : "tool_use".equals(stopReason) ? "tool_calls" : "stop";
            result.setParam("finishReason", mappedFinish);
            result.setParam("hasToolCalls", "tool_use".equals(stopReason));

            // 解析content blocks
            JsonArray content = json.getAsJsonArray("content");
            StringBuilder textContent = new StringBuilder();
            StringBuilder reasoningContent = new StringBuilder();
            List<TLToolCall> toolCalls = new ArrayList<>();
            // extended thinking 原始块：必须随 assistant 历史回传（工具回合不回传会被 API 拒绝）
            List<Map<String, Object>> thinkingBlocks = new ArrayList<>();

            if (content != null) {
                for (JsonElement block : content) {
                    JsonObject blockObj = block.getAsJsonObject();
                    String type = blockObj.get("type").getAsString();

                    if ("text".equals(type)) {
                        textContent.append(blockObj.get("text").getAsString());
                    } else if ("tool_use".equals(type)) {
                        TLToolCall tc = new TLToolCall();
                        tc.setId(blockObj.get("id").getAsString());
                        tc.setFunctionName(blockObj.get("name").getAsString());

                        JsonObject input = blockObj.getAsJsonObject("input");
                        @SuppressWarnings("unchecked")
                        Map<String, Object> args = gson.fromJson(input, Map.class);
                        tc.setArguments(args);
                        toolCalls.add(tc);
                    } else if ("thinking".equals(type)) {
                        if (blockObj.has("thinking") && !blockObj.get("thinking").isJsonNull()) {
                            reasoningContent.append(blockObj.get("thinking").getAsString());
                        }
                        // 原样保留（thinking+signature）：下一轮 assistant 历史必须回传
                        Map<String, Object> tb = new LinkedHashMap<>();
                        tb.put("type", "thinking");
                        tb.put("thinking", blockObj.has("thinking") && !blockObj.get("thinking").isJsonNull()
                                ? blockObj.get("thinking").getAsString() : "");
                        if (blockObj.has("signature") && !blockObj.get("signature").isJsonNull()) {
                            tb.put("signature", blockObj.get("signature").getAsString());
                            thinkingBlocks.add(tb);
                        }
                    } else if ("redacted_thinking".equals(type)) {
                        // redacted_thinking.data 是不透明加密数据（安全拦截内容），不是可读推理，
                        // 不并入 AI_P_REASONING——但必须原样回传，否则 API 拒绝
                        if (blockObj.has("data") && !blockObj.get("data").isJsonNull()) {
                            Map<String, Object> tb = new LinkedHashMap<>();
                            tb.put("type", "redacted_thinking");
                            tb.put("data", blockObj.get("data").getAsString());
                            thinkingBlocks.add(tb);
                        }
                    }
                }
            }

            if (reasoningContent.length() > 0) {
                result.setParam(AI_P_REASONING, reasoningContent.toString());
            }
            if (!thinkingBlocks.isEmpty()) {
                result.setParam(AI_P_THINKINGBLOCKS, thinkingBlocks);
            }

            result.setParam(AI_P_RESPONSE, textContent.toString());
            result.setParam(AI_P_TOOLCALLS, toolCalls);

            // 解析usage
            if (json.has("usage")) {
                JsonObject usage = json.getAsJsonObject("usage");
                result.setParam("promptTokens", usage.has("input_tokens")
                        ? usage.get("input_tokens").getAsInt() : 0);
                result.setParam("completionTokens", usage.has("output_tokens")
                        ? usage.get("output_tokens").getAsInt() : 0);
                // 缓存相关token（Anthropic prompt caching）
                result.setParam(AI_P_CACHECREATIONTOKENS, usage.has("cache_creation_input_tokens")
                        ? usage.get("cache_creation_input_tokens").getAsLong() : 0L);
                result.setParam(AI_P_CACHEHITTOKENS, usage.has("cache_read_input_tokens")
                        ? usage.get("cache_read_input_tokens").getAsLong() : 0L);
            }

            // 解析model和id
            if (json.has("model")) result.setParam("responseModel", json.get("model").getAsString());
            if (json.has("id")) result.setParam("responseId", json.get("id").getAsString());

            result.setParam(RESULT, true);
            return result;
        } catch (Exception e) {
            putLog("Parse Claude response error: " + e.toString(), LogLevel.ERROR);
            return result.setParam(RESULT, false).setParam(EXCEPTION, e.getMessage());
        }
    }

    // ======================== 核心动作实现 ========================

    @Override
    @SuppressWarnings("unchecked")
    protected TLMsg completion(Object fromWho, TLMsg msg) {
        List<TLConversationHistory> messages =
                (List<TLConversationHistory>) msg.getListParam(AI_P_MESSAGEHISTORY, new ArrayList<>());
        List<TLFunctionDefinition> tools =
                (List<TLFunctionDefinition>) msg.getListParam(AI_P_FUNCTIONDEFS, null);

        String jsonBody = buildRequestBody(msg, messages, tools, false);

        long traceStart = System.currentTimeMillis();
        Request request = buildCompletionRequest(jsonBody, msg);
        putLog("Claude request to: " + request.url(), LogLevel.DEBUG);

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

        String responseBody = httpResult.getStringParam(AI_P_RESPONSEBODY, "");
        TLMsg parsedResult = parseResponse(responseBody, msg);

        // 累加并记录缓存统计
        long cacheCreated = parsedResult.getLongParam(AI_P_CACHECREATIONTOKENS, 0L);
        long cacheHit = parsedResult.getLongParam(AI_P_CACHEHITTOKENS, 0L);
        if (cacheCreated > 0 || cacheHit > 0) {
            String sid = msg.getStringParam(AI_P_SESSIONID, "default");
            long[] totals = accumulateCacheStats(sid, cacheCreated, cacheHit, 0);
            parsedResult.setParam(AI_P_CACHECREATIONTOKENS_TOTAL, clampInt(totals[0]));
            parsedResult.setParam(AI_P_CACHEHITTOKENS_TOTAL, clampInt(totals[1]));
            logCacheEvent(sid, cacheCreated, cacheHit, 0, getEffectiveModel(msg));
        }

        return parsedResult;
    }

    @Override
    protected TLMsg completionStream(Object fromWho, TLMsg msg) {
        return doCompletionStream(fromWho, msg);
    }

    @Override
    protected Callback createStreamCallback(String resultFor, String resultAction,
                                             String sessionId, TLMsg msg) {
        return new ClaudeStreamCallback(resultFor, resultAction, sessionId, msg);
    }

    @Override
    protected TLMsg listModels(Object fromWho, TLMsg msg) {
        // Anthropic没有公开的list models API，返回已知模型列表
        List<String> models = new ArrayList<>();
        models.add("claude-opus-4-8-20250805");
        models.add("claude-sonnet-4-6");
        models.add("claude-haiku-4-5-20251001");
        models.add("claude-fable-5-20250619");
        return createMsg().setParam(RESULT, true).setParam("models", models);
    }

    /** tool input JSON 解析失败归类（日志/诊断用，不改变执行决策） */
    private static String classifyToolArgsFailure(String stopReason, Exception e) {
        String msg = e == null || e.getMessage() == null ? "" : e.getMessage();
        if (msg.contains("duplicate key")) return "JSON 非法：重复键";
        if ("max_tokens".equals(stopReason)) return "被 max_tokens 截断";
        if (msg.contains("Unterminated") || msg.contains("End of input")
                || msg.contains("Unexpected end")) return "JSON 不完整（疑似输出中断）";
        return "JSON 格式错误";
    }

    // ======================== Claude SSE流式回调 ========================

    protected class ClaudeStreamCallback implements Callback {
        private final String resultFor;
        private final String resultAction;
        private final String sessionId;
        private final String roundId;
        private final TLMsg originalMsg;
        private final StringBuilder contentBuilder = new StringBuilder();
        private final StringBuilder reasoningBuilder = new StringBuilder();
        private final List<TLToolCall> accumulatedToolCalls = new ArrayList<>();
        private final Map<Integer, StringBuilder> toolUseInputBuilders = new LinkedHashMap<>();
        /** thinking 原始块（按 content block index 排序）：thinking+signature / redacted_thinking+data */
        private final Map<Integer, Map<String, Object>> thinkingBlocksByIndex = new java.util.TreeMap<>();
        /** 缓存统计（从 message_start 事件提取） */
        private long cacheCreationTokens = 0;
        private long cacheHitTokens = 0;
        /** message_delta 携带的 stop_reason（end_turn/max_tokens/tool_use/...）与 usage */
        private String stopReason = null;
        private long inputTokens = 0;
        private long outputTokens = 0;
        /** done 只能发一次：message_stop 与 EOF 收尾共用 */
        private boolean doneSent = false;

        public ClaudeStreamCallback(String resultFor, String resultAction, String sessionId, TLMsg originalMsg) {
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

        /**
         * 统一收尾：message_stop 与流正常 EOF 都走这里，done 只发一次。
         * stop_reason 映射到框架语义：max_tokens→length（截断提示）、tool_use→tool_calls；
         * EOF 未收到 message_stop 标 incomplete（否则 StreamHandle.await 等满 600s）。
         */
        private void finishStream(boolean eofWithoutStop) {
            if (doneSent) return;
            doneSent = true;

            TLMsg doneMsg = streamEvent(resultAction)
                    .setParam(AI_P_STREAMDONE, true)
                    .setParam(AI_P_RESPONSE, contentBuilder.toString());

            if (reasoningBuilder.length() > 0) {
                doneMsg.setParam(AI_P_REASONING, reasoningBuilder.toString());
            }
            // 只回传可原样复用的块：thinking 必须有 signature，redacted_thinking 必须有 data
            List<Map<String, Object>> validThinkingBlocks = new ArrayList<>();
            for (Map<String, Object> tb : thinkingBlocksByIndex.values()) {
                if ("thinking".equals(tb.get("type")) && tb.get("signature") != null) {
                    validThinkingBlocks.add(tb);
                } else if ("redacted_thinking".equals(tb.get("type")) && tb.get("data") != null) {
                    validThinkingBlocks.add(tb);
                }
            }
            if (!validThinkingBlocks.isEmpty()) {
                doneMsg.setParam(AI_P_THINKINGBLOCKS, validThinkingBlocks);
            }

            String mappedFinish = null;
            if (stopReason != null) {
                switch (stopReason) {
                    case "max_tokens": mappedFinish = "length"; break;
                    case "tool_use":   mappedFinish = "tool_calls"; break;
                    default:           mappedFinish = "stop"; break;
                }
            } else if (eofWithoutStop) {
                mappedFinish = "incomplete";
            }
            if (mappedFinish != null) doneMsg.setParam(AI_P_FINISH_REASON, mappedFinish);

            if (inputTokens > 0 || outputTokens > 0) {
                if (inputTokens > 0) doneMsg.setParam(AI_P_PROMPTTOKENS, (int) inputTokens);
                if (outputTokens > 0) doneMsg.setParam(AI_P_COMPLETIONTOKENS, (int) outputTokens);
                doneMsg.setParam(AI_P_TOTALTOKENS, (int) (inputTokens + outputTokens));
            }

            // M-M3：流在 tool_use 块中途终止（finishStream 前没收到 content_block_stop）——
            // 残留 toolUseInputBuilders 必须在此解析/判截断（旧实现直接忽略 → 半截 JSON 以
            // arguments=null 发出且无 argumentsInvalid，绕过"截断参数不得当空参数执行"守卫）
            for (Map.Entry<Integer, StringBuilder> be : new ArrayList<>(toolUseInputBuilders.entrySet())) {
                Integer bidx = be.getKey();
                String raw = be.getValue() == null ? "" : be.getValue().toString();
                if (bidx != null && bidx >= 0 && bidx < accumulatedToolCalls.size()) {
                    TLToolCall tc = accumulatedToolCalls.get(bidx);
                    if (tc != null && tc.getArguments() == null) {
                        if (raw.isEmpty()) {
                            tc.setArguments(new LinkedHashMap<>());
                        } else {
                            try {
                                @SuppressWarnings("unchecked")
                                Map<String, Object> args = gson.fromJson(raw, Map.class);
                                tc.setArguments(args != null ? args : new LinkedHashMap<>());
                            } catch (Exception e) {
                                tc.setArguments(new LinkedHashMap<>());
                                tc.setArgumentsInvalid(true);
                                putLog("Claude streamed tool input 解析失败（流中断，"
                                        + classifyToolArgsFailure(stopReason, e) + "): function="
                                        + tc.getFunctionName() + ", len=" + raw.length(), LogLevel.WARN);
                            }
                        }
                    }
                }
            }
            toolUseInputBuilders.clear();
            // 过滤掉null的tool call
            List<TLToolCall> validToolCalls = new ArrayList<>();
            for (TLToolCall tc : accumulatedToolCalls) {
                if (tc == null) continue;
                if (tc.getArguments() == null) tc.setArguments(new LinkedHashMap<>());
                validToolCalls.add(tc);
            }
            if (!validToolCalls.isEmpty()) {
                doneMsg.setParam(AI_P_TOOLCALLS, validToolCalls);
                doneMsg.setParam("hasToolCalls", true);
            }
            // 附加缓存统计
            if (cacheCreationTokens > 0 || cacheHitTokens > 0) {
                doneMsg.setParam(AI_P_CACHECREATIONTOKENS, (int) cacheCreationTokens);
                doneMsg.setParam(AI_P_CACHEHITTOKENS, (int) cacheHitTokens);
                long[] totals = accumulateCacheStats(sessionId,
                        cacheCreationTokens, cacheHitTokens, 0);
                doneMsg.setParam(AI_P_CACHECREATIONTOKENS_TOTAL, clampInt(totals[0]));
                doneMsg.setParam(AI_P_CACHEHITTOKENS_TOTAL, clampInt(totals[1]));
                logCacheEvent(sessionId, cacheCreationTokens, cacheHitTokens,
                        0, originalMsg.getStringParam(AI_P_MODEL, defaultModel));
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
                String line;
                int lastBlockIndex = 0;
                while ((line = reader.readLine()) != null) {
                    if (line.isEmpty()) continue;
                    // Claude SSE格式: data: {...} 或 event: ...
                    if (line.startsWith("data: ")) {
                        String data = line.substring(6);
                        try {
                            JsonObject chunk = JsonParser.parseString(data).getAsJsonObject();
                            String eventType = chunk.has("type") ? chunk.get("type").getAsString() : "";
                            // P3-34：所有 content block 事件统一取当前 index（缺失时沿用上一次出现的
                            // block index；首事件缺失为 0）——旧实现缺省处 size() 与 0 混用，
                            // 畸形流下并行工具的参数/思考块会串槽
                            int eventIndex = lastBlockIndex;
                            if (chunk.has("index") && !chunk.get("index").isJsonNull()) {
                                eventIndex = chunk.get("index").getAsInt();
                                lastBlockIndex = eventIndex;
                            }
                            // M-M1：block index 范围校验（负值/超大 index 丢弃并 WARN，防 Map/List 膨胀）
                            if (eventIndex < 0 || eventIndex >= 64) {
                                putLog("Claude SSE index 越界（事件已丢弃）: index=" + eventIndex
                                        + " event=" + eventType, LogLevel.WARN);
                                continue;
                            }

                            switch (eventType) {
                                case "content_block_start":
                                    JsonObject contentBlock = chunk.getAsJsonObject("content_block");
                                    if (contentBlock == null || !contentBlock.has("type")) {
                                        putLog("SSE content_block_start missing content_block/type, skipping", LogLevel.WARN);
                                        break;
                                    }
                                    String blockType = contentBlock.get("type").getAsString();
                                    if ("thinking".equals(blockType)) {
                                        // thinking 块开始，后续 thinking_delta 追加内容；
                                        // 原始块随 done 返回，ChatTurn 存 metadata 供下一轮回传
                                        int idx = eventIndex;
                                        String initial = contentBlock.has("thinking")
                                                && !contentBlock.get("thinking").isJsonNull()
                                                ? contentBlock.get("thinking").getAsString() : "";
                                        Map<String, Object> tb = new LinkedHashMap<>();
                                        tb.put("type", "thinking");
                                        tb.put("thinking", initial);
                                        if (contentBlock.has("signature")
                                                && !contentBlock.get("signature").isJsonNull()) {
                                            tb.put("signature", contentBlock.get("signature").getAsString());
                                        }
                                        thinkingBlocksByIndex.put(idx, tb);
                                        if (!initial.isEmpty()) reasoningBuilder.append(initial);
                                    } else if ("redacted_thinking".equals(blockType)) {
                                        int idx = eventIndex;
                                        Map<String, Object> tb = new LinkedHashMap<>();
                                        tb.put("type", "redacted_thinking");
                                        if (contentBlock.has("data") && !contentBlock.get("data").isJsonNull()) {
                                            tb.put("data", contentBlock.get("data").getAsString());
                                        }
                                        thinkingBlocksByIndex.put(idx, tb);
                                    } else if ("tool_use".equals(blockType)) {
                                        int index = eventIndex;
                                        TLToolCall tc = new TLToolCall();
                                        tc.setId(contentBlock.get("id").getAsString());
                                        tc.setFunctionName(contentBlock.get("name").getAsString());
                                        while (accumulatedToolCalls.size() <= index) {
                                            accumulatedToolCalls.add(null);
                                        }
                                        accumulatedToolCalls.set(index, tc);
                                        toolUseInputBuilders.put(index, new StringBuilder());
                                    }
                                    break;

                                case "message_start":
                                    // 从 message_start 事件提取 usage（含缓存统计）
                                    JsonObject msgObj = chunk.getAsJsonObject("message");
                                    if (msgObj != null && msgObj.has("usage")) {
                                        JsonObject usageObj = msgObj.getAsJsonObject("usage");
                                        if (usageObj.has("cache_creation_input_tokens")) {
                                            cacheCreationTokens = usageObj.get("cache_creation_input_tokens").getAsLong();
                                        }
                                        if (usageObj.has("cache_read_input_tokens")) {
                                            cacheHitTokens = usageObj.get("cache_read_input_tokens").getAsLong();
                                        }
                                        if (usageObj.has("input_tokens")
                                                && !usageObj.get("input_tokens").isJsonNull()) {
                                            inputTokens = usageObj.get("input_tokens").getAsLong();
                                        }
                                    }
                                    break;

                                case "message_delta":
                                    // stop_reason（含 max_tokens 截断）与 output_tokens 只在这里出现；
                                    // 旧实现不解析 → 截断被当正常完成、用量统计丢失
                                    JsonObject mdDelta = chunk.getAsJsonObject("delta");
                                    if (mdDelta != null && mdDelta.has("stop_reason")
                                            && !mdDelta.get("stop_reason").isJsonNull()) {
                                        stopReason = mdDelta.get("stop_reason").getAsString();
                                    }
                                    JsonObject mdUsage = chunk.getAsJsonObject("usage");
                                    if (mdUsage != null && mdUsage.has("output_tokens")
                                            && !mdUsage.get("output_tokens").isJsonNull()) {
                                        outputTokens = mdUsage.get("output_tokens").getAsLong();
                                    }
                                    break;

                                case "content_block_delta":
                                    JsonObject delta = chunk.getAsJsonObject("delta");
                                    if (delta == null || !delta.has("type")) {
                                        putLog("SSE content_block_delta missing delta/type, skipping", LogLevel.WARN);
                                        break;
                                    }
                                    String deltaType = delta.get("type").getAsString();
                                    if ("thinking_delta".equals(deltaType)) {
                                        String thinkingText = delta.get("thinking").getAsString();
                                        reasoningBuilder.append(thinkingText);
                                        int idx = eventIndex;
                                        Map<String, Object> tb = thinkingBlocksByIndex.computeIfAbsent(
                                                idx, k -> {
                                                    Map<String, Object> m = new LinkedHashMap<>();
                                                    m.put("type", "thinking");
                                                    m.put("thinking", "");
                                                    return m;
                                                });
                                        tb.put("thinking", String.valueOf(tb.get("thinking")) + thinkingText);
                                        TLMsg reasoningChunkMsg = streamEvent(resultAction)
                                                .setParam(AI_P_REASONING_CHUNK, thinkingText);
                                        putMsg(resultFor, reasoningChunkMsg);
                                    } else if ("signature_delta".equals(deltaType)) {
                                        // signature 是思考块的签名（base64），不是可读推理内容：
                                        // 不 append、不推送，但必须随原始块回传（工具回合 API 要求）
                                        int idx = eventIndex;
                                        Map<String, Object> tb = thinkingBlocksByIndex.computeIfAbsent(
                                                idx, k -> {
                                                    Map<String, Object> m = new LinkedHashMap<>();
                                                    m.put("type", "thinking");
                                                    m.put("thinking", "");
                                                    return m;
                                                });
                                        if (delta.has("signature") && !delta.get("signature").isJsonNull()) {
                                            tb.put("signature", delta.get("signature").getAsString());
                                        }
                                    } else if ("text_delta".equals(deltaType)) {
                                        String text = delta.get("text").getAsString();
                                        contentBuilder.append(text);
                                        TLMsg chunkMsg = streamEvent(resultAction)
                                                .setParam(AI_P_CHUNK, text);
                                        putMsg(resultFor, chunkMsg);
                                    } else if ("input_json_delta".equals(deltaType)) {
                                        int index = eventIndex;
                                        String partialJson = delta.get("partial_json").getAsString();
                                        toolUseInputBuilders.computeIfAbsent(index, k -> new StringBuilder())
                                                .append(partialJson);
                                    }
                                    break;

                                case "content_block_stop":
                                    // 检查tool use块完成
                                    int stopIndex = eventIndex;
                                    if (stopIndex >= 0 && stopIndex < accumulatedToolCalls.size()
                                            && toolUseInputBuilders.containsKey(stopIndex)) {
                                        String fullInput = toolUseInputBuilders.remove(stopIndex).toString();
                                        TLToolCall tc = accumulatedToolCalls.get(stopIndex);
                                        if (tc != null) {
                                            if (fullInput.isEmpty()) {
                                                // M-M3：无参工具（无 input_json_delta）显式空 Map（非 null），
                                                // 与非流式/OpenAI 口径一致，下游 getArguments().get() 不再 NPE
                                                tc.setArguments(new LinkedHashMap<>());
                                            } else {
                                                try {
                                                    @SuppressWarnings("unchecked")
                                                    Map<String, Object> args = gson.fromJson(fullInput, Map.class);
                                                    tc.setArguments(args != null ? args : new LinkedHashMap<>());
                                                } catch (Exception e) {
                                                    // 与非流式/OpenAI 流式同一守卫：参数 JSON 不完整
                                                    //（典型 max_tokens 截断）不能当空参数执行
                                                    tc.setArguments(new LinkedHashMap<>());
                                                    tc.setArgumentsInvalid(true);
                                                    putLog("Claude streamed tool input 解析失败（"
                                                            + classifyToolArgsFailure(stopReason, e) + "): function="
                                                            + tc.getFunctionName() + ", len=" + fullInput.length()
                                                            + ", stop_reason=" + stopReason + ", error=" + e,
                                                            LogLevel.WARN);
                                                }
                                            }
                                        }
                                    }
                                    break;

                                case "message_stop":
                                    // 消息完成（done 逻辑与 EOF 收尾共用 finishStream）
                                    finishStream(false);
                                    break;

                                case "error":
                                    String errMsg = chunk.has("error")
                                            ? chunk.getAsJsonObject("error").get("message").getAsString()
                                            : "Unknown error";
                                    TLMsg errorMsg = streamEvent(resultAction)
                                            .setParam(AI_P_STREAMERROR, errMsg);
                                    // error 是终止事件：标记终态已发（避免 EOF 再补 done）并结束读取，
                                    // 后续事件不应继续消费
                                    doneSent = true;
                                    putMsg(resultFor, errorMsg);
                                    return;

                                default:
                                    break;
                            }
                        } catch (Exception parseErr) {
                            putLog("SSE parse error: " + parseErr.toString(), LogLevel.WARN);
                        }
                    }
                }
                // 正常 EOF 但没收到 message_stop：收尾发 done（doneSent 保证不重复）
                finishStream(true);
            } catch (IOException | RuntimeException e) {
                // 读流中途异常：OkHttp 进入 onResponse 后不再回调 onFailure，这里不补发
                // streamError 会让调用方一直等到超时。done 已发过则不重复。
                if (!doneSent) {
                    doneSent = true;
                    String m = e.getMessage();
                    if (m == null || m.isEmpty()) m = e.getClass().getSimpleName();
                    putMsg(resultFor, streamEvent(resultAction)
                            .setParam(AI_P_STREAMERROR, m));
                }
            }
        }
    }
}
