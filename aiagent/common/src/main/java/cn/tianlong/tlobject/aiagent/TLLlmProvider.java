package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.*;

import javax.net.ssl.*;
import java.io.*;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 抽象LLM Provider基类。封装与大语言模型API的HTTP通信。
 * 提供OkHttp请求模板、认证头构建、超时配置等公共能力。
 * 具体provider（OpenAI、Claude等）实现buildRequestBody和parseResponse。
 *
 * 创建日期：2026/7/4
 * 作者:tianlong
 */
public abstract class TLLlmProvider extends TLBaseModule implements TLAiAgentParamString {

    protected String apiKey;
    protected String apiBaseUrl;
    protected String defaultModel;
    protected Long connTimeOut = 30L;    // 秒
    protected Long readTimeOut = 120L;   // 秒（LLM响应可能很慢）
    protected Long writeTimeOut = 30L;   // 秒
    protected boolean verifySsl = true;  // 是否验证SSL证书，默认true（安全）
    protected int maxRetries = 3;        // 最大重试次数
    protected long retryDelayMs = 1000;  // 重试间隔（毫秒）
    protected Map<String, String> defaultHeaders;
    protected OkHttpClient okHttpClient;
    protected Gson gson;

    // ======================== Debug / Trace ========================
    /** 调试追踪开关：配置文件 debugMode=true 或运行时 debugOn/debugOff 控制 */
    protected boolean debugMode = false;
    /** trace 文件输出目录，默认 ./data/traces */
    protected String traceDir = "./data/traces";
    /** 单个 trace 文件大小上限（字节，默认 20MB）：超出即轮转为 <名字>.1 后重开，防单文件无界增长 */
    protected long traceFileMaxBytes = 20L * 1024 * 1024;
    /** 每个 session 的调用计数器，用于给 trace 编号 */
    private final Map<String, AtomicInteger> callCounters = new ConcurrentHashMap<>();
    /** sessionId → userId：trace 归属（M3-57：getTraces/clearTraces 归属校验；进程内记录） */
    private final Map<String, String> traceSessionOwners = new ConcurrentHashMap<>();
    /** getTraces 无 sessionId 批量读取时的总字节上限（防全量读入内存 OOM） */
    private static final int TRACE_BULK_READ_MAX_BYTES = 4 * 1024 * 1024;

    // ======================== Prompt Caching ========================
    /** 启用 prompt caching（默认 true）。
     *  - Anthropic: 显式发送 cache_control + anthropic-beta 头
     *  - DeepSeek/OpenAI: 服务器端自动缓存，仅解析 usage 统计 */
    protected boolean enablePromptCaching = true;
    /** Anthropic prompt-caching beta 版本头字段值 */
    protected String promptCachingBeta = "prompt-caching-2024-07-31";
    /** 会话级缓存统计: sessionId -> {cacheCreationTokens, cacheHitTokens, cacheMissTokens} */
    private final Map<String, long[]> sessionCacheStats = new ConcurrentHashMap<>();
    /** 同步 execute() 的在途 Call（OkHttp dispatcher.runningCalls() 只含 async calls），供 cancel 遍历 */
    private final java.util.Set<Call> activeSyncCalls = java.util.concurrent.ConcurrentHashMap.newKeySet();

    // ======================== 启动自检 ========================
    /** 启动时自行检查 API Key / 连通性（默认 false） */
    protected boolean checkProviderOnStartup = false;

    // ======================== 多模态能力 ========================
    /** 是否向模型发送图片内容块（默认 true）。纯文本网关（如 vLLM 文本模型）收到 image_url 块会返回 400，
     *  配 supportVision="false" 时发送端跳过图片块（历史消息里的文字清单仍保留） */
    protected boolean supportVision = true;

    public TLLlmProvider() {
        super();
    }

    public TLLlmProvider(String name) {
        super(name);
    }

    public TLLlmProvider(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }

    @Override
    protected void setModuleParams() {
        if (params != null) {
            if (params.get("apiKey") != null)
                apiKey = params.get("apiKey");
            if (params.get("apiBaseUrl") != null)
                apiBaseUrl = params.get("apiBaseUrl");
            if (params.get("defaultModel") != null)
                defaultModel = params.get("defaultModel");
            if (params.get("connTimeOut") != null) {
                try { connTimeOut = Long.parseLong(params.get("connTimeOut")); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("readTimeOut") != null) {
                try { readTimeOut = Long.parseLong(params.get("readTimeOut")); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("writeTimeOut") != null) {
                try { writeTimeOut = Long.parseLong(params.get("writeTimeOut")); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("verifySsl") != null) {
                verifySsl = Boolean.parseBoolean(params.get("verifySsl"));
            }
            if (params.get("maxRetries") != null) {
                try { maxRetries = Integer.parseInt(params.get("maxRetries")); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("retryDelayMs") != null) {
                try { retryDelayMs = Long.parseLong(params.get("retryDelayMs")); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("debugMode") != null) {
                debugMode = Boolean.parseBoolean(params.get("debugMode"));
            }
            if (params.get("traceDir") != null) {
                traceDir = params.get("traceDir");
            }
            if (params.get("traceFileMaxMB") != null) {
                try {
                    traceFileMaxBytes = Long.parseLong(params.get("traceFileMaxMB").trim()) * 1024L * 1024L;
                } catch (NumberFormatException e) {
                    putLog("traceFileMaxMB 非法，用默认 20MB: " + params.get("traceFileMaxMB"), LogLevel.WARN);
                }
            }
            if (params.get("enablePromptCaching") != null) {
                enablePromptCaching = Boolean.parseBoolean(params.get("enablePromptCaching"));
            }
            if (params.get("promptCachingBeta") != null) {
                promptCachingBeta = params.get("promptCachingBeta");
            }
            if (params.get("checkProviderOnStartup") != null) {
                checkProviderOnStartup = Boolean.parseBoolean(params.get("checkProviderOnStartup"));
            }
            if (params.get("supportVision") != null) {
                supportVision = Boolean.parseBoolean(params.get("supportVision"));
            }
        }
    }

    @Override
    protected TLBaseModule init() {
        gson = new GsonBuilder().setDateFormat("yyyy-MM-dd HH:mm:ss").create();
        okHttpClient = buildDefaultHttpClient();
        return this;
    }

    @Override
    public void runStartMsg() {
        super.runStartMsg();
        if (checkProviderOnStartup) {
            checkProvider();
        }
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = null;
        switch (msg.getAction()) {
            case LLM_COMPLETION:
                returnMsg = completion(fromWho, msg);
                break;
            case LLM_COMPLETIONSTREAM:
                returnMsg = completionStream(fromWho, msg);
                break;
            case LLM_LISTMODELS:
                returnMsg = listModels(fromWho, msg);
                break;
            case LLM_CANCEL:
                returnMsg = cancel(fromWho, msg);
                break;
            case LLM_DEBUG_ON:
                debugMode = true;
                putLog("Debug trace enabled for provider: " + getName(), LogLevel.INFO);
                returnMsg = createMsg().setParam(RESULT, true);
                break;
            case LLM_DEBUG_OFF:
                debugMode = false;
                putLog("Debug trace disabled for provider: " + getName(), LogLevel.INFO);
                returnMsg = createMsg().setParam(RESULT, true);
                break;
            case LLM_GETTRACES:
                returnMsg = getTraces(msg);
                break;
            case LLM_CLEARTRACES:
                returnMsg = clearTraces(msg);
                break;
            case LLM_EMBEDDING:
                returnMsg = embed(fromWho, msg);
                break;
            case AGENT_CHECKPROVIDER:
                returnMsg = createMsg().setParam(RESULT, checkProvider());
                break;
            case LLM_GETDEFAULTMODEL:
                returnMsg = createMsg().setParam(RESULT, true)
                        .setParam(AI_P_MODEL, defaultModel == null ? "" : defaultModel);
                break;
            case LLM_SETPROVIDERPARAMS:
                if (msg.containsParam(AI_P_APIKEY))
                    apiKey = msg.getStringParam(AI_P_APIKEY, apiKey);
                if (msg.containsParam(AI_P_APIBASEURL))
                    apiBaseUrl = msg.getStringParam(AI_P_APIBASEURL, apiBaseUrl);
                if (msg.containsParam(AI_P_MODEL))
                    defaultModel = msg.getStringParam(AI_P_MODEL, defaultModel);
                returnMsg = createMsg().setParam(RESULT, true);
                break;
            case LLM_GETSESSIONCACHESTATS: {
                String sid = msg.getStringParam(AI_P_SESSIONID, "default");
                long[] st = getSessionCacheStats(sid);
                returnMsg = createMsg().setParam(RESULT, true)
                        .setParam(AI_P_CACHECREATIONTOKENS, (int) st[0])
                        .setParam(AI_P_CACHEHITTOKENS, (int) st[1])
                        .setParam(AI_P_CACHEMISSTOKENS, (int) st[2]);
                break;
            }
            case LLM_CLEARSESSIONCACHESTATS:
                clearSessionCacheStats(msg.getStringParam(AI_P_SESSIONID, "default"));
                returnMsg = createMsg().setParam(RESULT, true);
                break;
            default:
                returnMsg = null;
        }
        return returnMsg;
    }

    // ======================== 启动自检 ========================

    /**
     * 检查自身连通性：发送最小化 ping 请求验证 API Key / 余额 / 网络。
     * 成功打印确认信息；失败打印诊断信息并置自身为不可用状态。
     * @return true = provider 可用
     */
    public boolean checkProvider() {
        try {
            List<TLConversationHistory> testHistory = new ArrayList<>();
            testHistory.add(new TLConversationHistory(TLConversationHistory.Role.user, "ping"));
            TLMsg testMsg = createMsg().setAction(LLM_COMPLETION)
                    .setParam(AI_P_MESSAGEHISTORY, testHistory)
                    .setParam(AI_P_MODEL, getDefaultModel())
                    .setParam(AI_P_MAXTOKENS, 1);
            TLMsg result = completion(this, testMsg);
            if (result != null && result.parseBoolean(RESULT, false)) {
                System.out.println("=== [启动检查] LLM Provider 可用: " + getDefaultModel() + " ===");
                return true;
            } else {
                int status = result != null ? result.getIntParam(AI_P_HTTPSTATUS, 0) : 0;
                String body = result != null ? result.getStringParam(AI_P_RESPONSEBODY, "") : "no response";
                System.err.println("!!! [启动检查] LLM Provider 不可用！HTTP " + status + " body=" + body);
                System.err.println("!!! 请检查 API Key 和余额，或切换 Provider");
                return false;
            }
        } catch (Exception e) {
            System.err.println("!!! [启动检查] LLM Provider 连接失败: " + e.getMessage());
            return false;
        }
    }

    // ======================== 抽象方法（子类实现） ========================

    /**
     * 非流式completion请求
     */
    protected abstract TLMsg completion(Object fromWho, TLMsg msg);

    /**
     * 流式completion请求
     */
    protected abstract TLMsg completionStream(Object fromWho, TLMsg msg);

    /**
     * 列出可用模型
     */
    protected abstract TLMsg listModels(Object fromWho, TLMsg msg);

    /**
     * 创建流式回调（子类实现，返回OkHttp Callback）
     */
    protected abstract Callback createStreamCallback(String resultFor, String resultAction,
                                                      String sessionId, TLMsg msg);

    /**
     * 构建provider特定的请求体JSON
     */
    public abstract String buildRequestBody(TLMsg msg, List<TLConversationHistory> messages,
                                             List<TLFunctionDefinition> tools, boolean stream);

    /**
     * 解析provider特定的响应JSON到TLMsg
     */
    public abstract TLMsg parseResponse(String responseBody, TLMsg originalMsg);

    /**
     * 获取completions API path（如 "/v1/chat/completions"）
     */
    protected abstract String getCompletionsPath();

    // ======================== 模板方法（共享实现） ========================

    /**
     * 流式completion请求模板方法。
     * 子类只需实现 createStreamCallback() 提供各自的SSE回调。
     */
    @SuppressWarnings("unchecked")
    protected TLMsg doCompletionStream(Object fromWho, TLMsg msg) {
        List<TLConversationHistory> messages =
                (List<TLConversationHistory>) msg.getListParam(AI_P_MESSAGEHISTORY, new ArrayList<>());
        List<TLFunctionDefinition> tools =
                (List<TLFunctionDefinition>) msg.getListParam(AI_P_FUNCTIONDEFS, null);

        String jsonBody = buildRequestBody(msg, messages, tools, true);
        String reqSessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        String reqUserId = msg.getStringParam("userId", msg.getStringParam(AI_P_USERID, null));
        Request request = buildHttpRequest(getCompletionsPath(), jsonBody, null,
                reqSessionId, reqUserId);

        String resultFor = msg.getStringParam(RESULTFOR, fromWho.toString());
        String resultAction = msg.getStringParam(RESULTACTION, "onStreamChunk");
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");

        Callback callback = createStreamCallback(resultFor, resultAction, sessionId, msg);
        executeHttpRequestAsync(request, callback);

        return null; // 异步，无返回值
    }

    /**
     * 文本向量化（默认不支持，子类可覆盖）。Msg 入参：embedText + model；出参：embeddingVector(float[])。
     */
    protected TLMsg embed(Object fromWho, TLMsg msg) {
        return createMsg().setParam(RESULT, false).setParam("error", "embedding not supported by this provider");
    }

    /**
     * 取消所有进行中的HTTP请求
     */
    protected TLMsg cancel(Object fromWho, TLMsg msg) {
        // 只取消本会话在途的请求。原来无条件 cancel 该 Provider 的全部 queued/running calls，
        // 而 Provider 是跨会话共享的（子 agent 通过 owner:name 借用同一实例），
        // 一个会话按停止会把其他会话正在进行的 LLM 调用一起打断（对方那轮被记为"已中断"）。
        // 请求在构建时用 sessionId 打了 tag（见 buildRequest）。
        String sessionId = msg.getStringParam(AI_P_SESSIONID, null);
        String userId = msg.getStringParam("userId", msg.getStringParam(AI_P_USERID, null));
        // 缺失 sessionId 时不能退化成"取消全部"：Provider 跨会话/跨 agent 共享，
        // 一个漏传参数的调用会把所有在途 LLM 请求一起打断。
        if (sessionId == null || sessionId.isEmpty()) {
            putLog("cancel: missing sessionId，不执行取消（避免跨会话误杀）", LogLevel.WARN);
            return createMsg().setParam(RESULT, false).setParam("error", "missing sessionId");
        }
        int cancelled = 0;
        for (Call call : okHttpClient.dispatcher().queuedCalls()) {
            if (matchesRequestTag(call.request().tag(), sessionId, userId)) {
                call.cancel();
                cancelled++;
            }
        }
        for (Call call : okHttpClient.dispatcher().runningCalls()) {
            if (matchesRequestTag(call.request().tag(), sessionId, userId)) {
                call.cancel();
                cancelled++;
            }
        }
        // 同步 execute() 的调用不在 dispatcher.runningCalls（OkHttp 只暴露 async calls），
        // 必须单独遍历；否则非流式 completion 阻塞在读时 /stop 取消不到
        for (Call call : activeSyncCalls) {
            if (matchesRequestTag(call.request().tag(), sessionId, userId)) {
                call.cancel();
                cancelled++;
            }
        }
        if (cancelled == 0)
            putLog("cancel: 本会话无在途请求 session=" + sessionId, LogLevel.DEBUG);
        return createMsg().setParam(RESULT, true);
    }

    /**
     * 请求 tag：带 userId 时用 {@link SessionUserTag}（按 sessionId+userId 精确匹配，防同
     * sessionId 跨用户误取消）；无 userId 时沿用 sessionId 字符串（兼容旧行为/无身份调用）。
     */
    static final class SessionUserTag {
        final String sessionId;
        final String userId;
        SessionUserTag(String sessionId, String userId) {
            this.sessionId = sessionId;
            this.userId = userId;
        }
        @Override public String toString() {
            return sessionId + "|" + userId;
        }
    }

    private static Object buildRequestTag(String sessionId, String userId) {
        if (sessionId == null) return null;
        if (userId == null || userId.isEmpty()) return sessionId;
        return new SessionUserTag(sessionId, userId);
    }

    /**
     * 取消匹配：取消方带 userId 时要求请求 tag 也带同一 userId（旧的无 userId tag 按 sessionId
     * 兼容）；取消方未带 userId（内部/控制台调用）退化为按 sessionId 匹配。
     */
    static boolean matchesRequestTag(Object tag, String sessionId, String userId) {
        if (tag == null) return false;
        if (tag instanceof String) return sessionId.equals(tag);
        if (tag instanceof SessionUserTag) {
            SessionUserTag t = (SessionUserTag) tag;
            if (!sessionId.equals(t.sessionId)) return false;
            if (userId != null && !userId.isEmpty()) return userId.equals(t.userId);
            return true;
        }
        return false;
    }

    /**
     * 构建默认的OkHttpClient
     */
    protected OkHttpClient buildDefaultHttpClient() {
        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .connectTimeout(connTimeOut, TimeUnit.SECONDS)
                .readTimeout(readTimeOut, TimeUnit.SECONDS)
                .writeTimeout(writeTimeOut, TimeUnit.SECONDS);

        if (!verifySsl) {
            // 信任所有证书（仅开发环境使用，生产环境应配置正确证书）
            try {
                TrustManager[] trustAllCerts = new TrustManager[]{
                    new X509TrustManager() {
                        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
                        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
                        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                    }
                };
                SSLContext sslContext = SSLContext.getInstance("TLS");
                sslContext.init(null, trustAllCerts, new SecureRandom());
                builder.sslSocketFactory(sslContext.getSocketFactory(), (X509TrustManager) trustAllCerts[0]);
                builder.hostnameVerifier((hostname, session) -> true);
                putLog("SSL verification disabled (verifySsl=false) - NOT for production!", LogLevel.WARN);
            } catch (Exception e) {
                putLog("SSL init error: " + e.toString(), LogLevel.WARN);
            }
        }

        return builder.build();
    }

    /**
     * 拼接 base URL 与 API path。
     * 容忍 base 使用 OpenAI SDK 约定的写法（自带版本段，如厂商文档给的 https://host/v1）：
     * path 以 "/v1/" 开头时，若 base 已以 "/v1" 结尾则先去掉，避免拼出 /v1/v1/... 的 404。
     */
    protected static String joinBaseUrl(String base, String path) {
        String url = base;
        if (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        if (url.endsWith("/v1") && path.startsWith("/v1/")) {
            url = url.substring(0, url.length() - 3);
        }
        return url + path;
    }

    /**
     * 构建HTTP请求
     */
    protected Request buildHttpRequest(String path, String jsonBody, Map<String, String> extraHeaders) {
        return buildHttpRequest(path, jsonBody, extraHeaders, null);
    }

    /**
     * 非流式 completion 请求：统一用 sessionId 打 tag，保证 {@link #cancel} 能按会话
     * 取消在途的非流式调用（此前传 null → cancel 按 tag 永远匹配不到）。
     */
    /** 累计 token 转 int 参数时钳到非负上限（2^31 溢出会变负数展示）。 */
    protected static int clampInt(long v) {
        return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, v));
    }

    protected Request buildCompletionRequest(String jsonBody, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, null);
        String userId = msg.getStringParam("userId", msg.getStringParam(AI_P_USERID, null));
        return buildHttpRequest(getCompletionsPath(), jsonBody, null, sessionId, userId);
    }

    protected Request buildHttpRequest(String path, String jsonBody, Map<String, String> extraHeaders,
                                       String sessionId) {
        return buildHttpRequest(path, jsonBody, extraHeaders, sessionId, null);
    }

    protected Request buildHttpRequest(String path, String jsonBody, Map<String, String> extraHeaders,
                                       String sessionId, String userId) {
        String url = joinBaseUrl(apiBaseUrl, path);

        MediaType mediaType = MediaType.parse("application/json; charset=utf-8");
        RequestBody body = RequestBody.create(mediaType, jsonBody);

        Request.Builder builder = new Request.Builder()
                .url(url)
                .post(body);
        // 打上会话/用户标记：cancel 时据此只取消本会话（同用户）的请求，避免跨会话/跨用户误杀
        Object tag = buildRequestTag(sessionId, userId);
        if (tag != null)
            builder.tag(tag);

        // 基础认证头
        Map<String, String> allHeaders = buildHeaders();
        if (allHeaders != null) {
            for (Map.Entry<String, String> e : allHeaders.entrySet()) {
                builder.addHeader(e.getKey(), e.getValue());
            }
        }
        // 额外请求头
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                builder.addHeader(e.getKey(), e.getValue());
            }
        }

        return builder.build();
    }

    /**
     * 构建认证和通用HTTP头
     */
    protected Map<String, String> buildHeaders() {
        Map<String, String> headers = new HashMap<>();
        headers.put("Content-Type", "application/json");
        if (apiKey != null && !apiKey.isEmpty()) {
            headers.put("Authorization", "Bearer " + apiKey);
        }
        return headers;
    }

    /**
     * 同步执行HTTP请求（带重试机制）
     * 可重试的错误: 网络异常、429(Rate Limit)、502/503/504(服务端临时错误)
     */
    protected TLMsg executeHttpRequest(Request request, Object fromWho, TLMsg msg) {
        int attempt = 0;
        Exception lastException = null;
        int lastStatusCode = 0;
        String lastBody = "";

        while (attempt <= maxRetries) {
            attempt++;
            Call call = okHttpClient.newCall(request);
            activeSyncCalls.add(call);
            try (Response response = call.execute()) {
                String responseBody = response.body() != null ? response.body().string() : "";
                int statusCode = response.code();

                if (statusCode >= 200 && statusCode < 300) {
                    return createMsg()
                            .setParam(AI_P_HTTPSTATUS, statusCode)
                            .setParam(AI_P_RESPONSEBODY, responseBody)
                            .setParam(RESULT, true);
                }

                // 可重试的状态码
                if (isRetryableStatus(statusCode) && attempt <= maxRetries) {
                    lastStatusCode = statusCode;
                    lastBody = responseBody;
                    long delay = getRetryDelay(response, attempt);
                    putLog("LLM retry " + attempt + "/" + maxRetries + " after HTTP " + statusCode
                            + " (delay " + delay + "ms)", LogLevel.WARN);
                    try {
                        Thread.sleep(delay);
                    } catch (InterruptedException ie) {
                        // 被 /stop 中断：复位标志并停止重试，交由 Agent 干净收尾
                        Thread.currentThread().interrupt();
                        return createMsg().setParam(RESULT, false).setParam(AI_P_CANCELLED, true);
                    }
                    continue;
                }

                // 不可重试的错误
                putLog("LLM HTTP error: " + statusCode + " body="
                        + (responseBody.length() > 500 ? responseBody.substring(0, 500) : responseBody),
                        LogLevel.ERROR);
                return createMsg().setParam(RESULT, false)
                        .setParam(AI_P_HTTPSTATUS, statusCode)
                        .setParam(AI_P_RESPONSEBODY, responseBody)
                        .setParam(AI_P_RESPONSE, buildErrorMsg(statusCode, responseBody));

            } catch (IOException e) {
                // 被 cancel() 主动取消 → 不重试，返回取消标志，交由 Agent 干净收尾
                if (call.isCanceled()) {
                    putLog("LLM request cancelled by user", LogLevel.INFO);
                    return createMsg().setParam(RESULT, false).setParam(AI_P_CANCELLED, true);
                }
                lastException = e;
                // 最后一次失败是 IO 层：清掉之前 429/502 留下的状态，否则重试耗尽后
                // buildErrorMsg 会按旧状态码报"请求超限/服务异常"，把网络问题误导成配额问题
                lastStatusCode = 0;
                lastBody = "";
                if (attempt <= maxRetries) {
                    putLog("LLM retry " + attempt + "/" + maxRetries + " after IO error: "
                            + e.toString(), LogLevel.WARN);
                    try {
                        Thread.sleep(retryDelayMs);
                    } catch (InterruptedException ie) {
                        // 被 /stop 中断：复位标志并停止重试，交由 Agent 干净收尾
                        Thread.currentThread().interrupt();
                        return createMsg().setParam(RESULT, false).setParam(AI_P_CANCELLED, true);
                    }
                }
            } finally {
                activeSyncCalls.remove(call);
            }
        }

        // 所有重试已用尽
        putLog("LLM HTTP all retries exhausted (status=" + lastStatusCode + ")", LogLevel.ERROR);
        String errMsg = lastException != null ? lastException.getMessage() : "";
        TLMsg failed = createMsg().setParam(RESULT, false)
                .setParam(AI_P_HTTPSTATUS, lastStatusCode)
                .setParam(AI_P_RESPONSEBODY, lastBody)
                .setParam(AI_P_RESPONSE, buildErrorMsg(lastStatusCode, lastBody, errMsg));
        if (lastException != null) {
            failed.setParam(EXCEPTION, lastException.getMessage());
        }
        return failed;
    }

    /**
     * 判断HTTP状态码是否可重试
     */
    private boolean isRetryableStatus(int statusCode) {
        return statusCode == 429 || statusCode == 502 || statusCode == 503 || statusCode == 504;
    }

    /** Retry-After 上限：服务端返回超大值时不再原地睡几十分钟（/stop 仍可中断退避） */
    private static final long MAX_RETRY_AFTER_MS = 60_000L;

    /**
     * 计算重试延迟，优先使用Retry-After头（正秒数、上限 60 秒；非法/非正/溢出回落线性退避）
     */
    private long getRetryDelay(Response response, int attempt) {
        String retryAfter = response.header("Retry-After");
        if (retryAfter != null) {
            try {
                long seconds = Long.parseLong(retryAfter.trim());
                if (seconds > 0) {
                    if (seconds > MAX_RETRY_AFTER_MS / 1000L)
                        return MAX_RETRY_AFTER_MS;
                    return seconds * 1000L;
                }
            } catch (NumberFormatException ignored) {}
        }
        long base = Math.max(0L, retryDelayMs);
        return base * Math.max(1, attempt); // 线性退避
    }

    /**
     * 异步执行HTTP请求
     */
    protected void executeHttpRequestAsync(Request request, Callback callback) {
        okHttpClient.newCall(request).enqueue(callback);
    }

    // ======================== Debug Trace 方法 ========================

    /**
     * 记录一次 LLM 调用 trace。当 debugMode=true 时，格式化写入 session 专属文件。
     *
     * @param sessionId    会话 ID（用于文件隔离和编号）
     * @param senderName   发起调用的 agent/skill 名称
     * @param requestBody  发送给 LLM 的原始 JSON
     * @param responseBody LLM 返回的原始 JSON
     * @param httpStatus   HTTP 状态码
     * @param model        使用的模型
     * @param durationMs   耗时（毫秒）
     */
    protected void traceLlmCall(String sessionId, String senderName, String requestBody,
                                 String responseBody, int httpStatus, String model, long durationMs,
                                 String roundId) {
        traceLlmCall(sessionId, senderName, requestBody, responseBody, httpStatus, model,
                durationMs, roundId, null);
    }

    protected void traceLlmCall(String sessionId, String senderName, String requestBody,
                                 String responseBody, int httpStatus, String model, long durationMs,
                                 String roundId, String userId) {
        if (!debugMode) return;
        if (userId != null && !userId.isEmpty() && sessionId != null && !sessionId.isEmpty())
            traceSessionOwners.put(sessionId, userId);
        // sessionId 是用户可控值：统一走 TLPathSafety（去分隔符 + "."/".." 回落）
        String safeSession = TLPathSafety.safeSegment(sessionId, "default");

        try {
            // 确保目录存在
            File dir = new File(traceDir);
            if (!dir.exists()) dir.mkdirs();

            // 获取该 session 的调用序号
            AtomicInteger counter = callCounters.computeIfAbsent(sessionId, k -> new AtomicInteger(0));
            int callIndex = counter.incrementAndGet();

            // 构建 trace 对象
            TLLlmTrace trace = new TLLlmTrace();
            trace.setSessionId(sessionId);
            trace.setRoundId(roundId);
            trace.setSenderName(senderName);
            trace.setProviderName(getName());
            trace.setRequestBody(requestBody);
            trace.setResponseBody(responseBody);
            trace.setHttpStatus(httpStatus);
            trace.setTimestamp(System.currentTimeMillis());
            trace.setModel(model);
            trace.setDurationMs(durationMs);
            trace.setCallIndex(callIndex);

            // 追加写入文件
            File file = new File(dir, getName() + "_" + safeSession + ".trace");
            String content = trace.toFormattedString();
            // 大小上限轮转：本次写入会超限 → 把当前文件转为 .1（覆盖旧转储）再重开。
            // 防单文件无界增长（历史事故：续跑调用丢会话参数全落 default 文件，长到 176MB 无轮转）
            if (traceFileMaxBytes > 0 && file.exists()
                    && file.length() + content.length() > traceFileMaxBytes) {
                File rotated = new File(dir, file.getName() + ".1");
                java.nio.file.Files.move(file.toPath(), rotated.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            try (java.io.Writer fw = new java.io.OutputStreamWriter(
                         new java.io.FileOutputStream(file, true),
                         java.nio.charset.StandardCharsets.UTF_8);
                 BufferedWriter bw = new BufferedWriter(fw)) {
                bw.write(content);
                bw.flush();
            }
        } catch (Exception e) {
            putLog("Trace write error: " + e.toString(), LogLevel.WARN);
        }
    }

    /**
     * trace 归属校验（M3-57）：带调用方身份（args userId 或 systemArgs userId）的请求
     * 必须指定 sessionId 且与记录的会话属主一致（无记录也拒绝 fail-closed）；
     * 无身份的本地/内部调用保持原行为（兼容调试工具）。
     */
    private String traceOwnerDenied(TLMsg msg, String sessionId) {
        String caller = msg.getStringParam("userId", msg.getStringParam(AI_P_USERID, null));
        if (caller == null || caller.isEmpty()) {
            Object sp = msg.getSystemParam("userId", null);
            if (sp != null) caller = String.valueOf(sp);
        }
        if (caller == null || caller.isEmpty()) return null;
        if (sessionId == null || sessionId.isEmpty())
            return "缺少 sessionId（带身份调用不允许批量读取/清空全部 trace）";
        String owner = traceSessionOwners.get(sessionId);
        if (owner == null) return "无法确认 trace 归属: " + sessionId;
        if (!owner.equals(caller)) return "无权访问该会话的 trace: " + sessionId;
        return null;
    }

    /**
     * 读取指定 session 的 trace 文件内容
     */
    private TLMsg getTraces(TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, null);
        String denied = traceOwnerDenied(msg, sessionId);
        if (denied != null)
            return createMsg().setParam(RESULT, false).setParam("error", denied);
        try {
            if (sessionId != null && !sessionId.isEmpty()) {
                // 读取单个 session
                String safeSession = TLPathSafety.safeSegment(sessionId, "default");
                File file = new File(traceDir, getName() + "_" + safeSession + ".trace");
                if (!file.exists()) {
                    return createMsg().setParam(RESULT, true)
                            .setParam("traceContent", "(no trace file for session: " + sessionId + ")");
                }
                String content = readFileToString(file);
                return createMsg().setParam(RESULT, true).setParam("traceContent", content)
                        .setParam("sessionId", sessionId);
            } else {
                // 列出所有 session 的 trace 文件（总量上限：防全量读入内存 OOM）
                File dir = new File(traceDir);
                StringBuilder all = new StringBuilder();
                if (dir.exists() && dir.isDirectory()) {
                    File[] files = dir.listFiles((d, name) ->
                            name.startsWith(getName() + "_") && name.endsWith(".trace"));
                    if (files != null) {
                        boolean truncated = false;
                        for (File f : files) {
                            if (all.length() >= TRACE_BULK_READ_MAX_BYTES) {
                                truncated = true;
                                break;
                            }
                            all.append("=== ").append(f.getName()).append(" ===\n");
                            all.append(readFileToString(f)).append("\n");
                        }
                        if (truncated) all.append("\n...(trace 总量超过 ")
                                .append(TRACE_BULK_READ_MAX_BYTES).append(" 字节，已截断)");
                    }
                }
                if (all.length() == 0) all.append("(no trace files)");
                return createMsg().setParam(RESULT, true).setParam("traceContent", all.toString());
            }
        } catch (Exception e) {
            return createMsg().setParam(RESULT, false)
                    .setParam(EXCEPTION, "Read trace error: " + e.getMessage());
        }
    }

    /**
     * 清除指定 session 的 trace 文件
     */
    private TLMsg clearTraces(TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, null);
        String denied = traceOwnerDenied(msg, sessionId);
        if (denied != null)
            return createMsg().setParam(RESULT, false).setParam("error", denied);
        try {
            if (sessionId != null && !sessionId.isEmpty()) {
                String safeSession = TLPathSafety.safeSegment(sessionId, "default");
                File file = new File(traceDir, getName() + "_" + safeSession + ".trace");
                // 连带删除大小上限轮转出的 .1 转储
                new File(traceDir, file.getName() + ".1").delete();
                if (file.exists()) {
                    file.delete();
                    callCounters.remove(sessionId);
                    return createMsg().setParam(RESULT, true)
                            .setParam("msg", "Trace file deleted for session: " + sessionId);
                }
                return createMsg().setParam(RESULT, true)
                        .setParam("msg", "No trace file for session: " + sessionId);
            } else {
                // 清空所有（含 .trace.1 轮转文件）
                File dir = new File(traceDir);
                int count = 0;
                if (dir.exists() && dir.isDirectory()) {
                    File[] files = dir.listFiles((d, name) ->
                            name.startsWith(getName() + "_")
                                    && (name.endsWith(".trace") || name.endsWith(".trace.1")));
                    if (files != null) {
                        for (File f : files) { if (f.delete()) count++; }
                    }
                }
                callCounters.clear();
                return createMsg().setParam(RESULT, true)
                        .setParam("msg", "Deleted " + count + " trace file(s)");
            }
        } catch (Exception e) {
            return createMsg().setParam(RESULT, false)
                    .setParam(EXCEPTION, "Clear trace error: " + e.getMessage());
        }
    }

    /**
     * 读取文件内容为字符串
     */
    private String readFileToString(File file) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new java.io.InputStreamReader(
                new java.io.FileInputStream(file), java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    /**
     * 从msg中提取LLM参数覆盖默认值
     */
    protected String getEffectiveModel(TLMsg msg) {
        return msg.getStringParam(AI_P_MODEL, defaultModel);
    }

    protected double getEffectiveTemperature(TLMsg msg) {
        return msg.getDoubleParam(AI_P_TEMPERATURE, 0.7);
    }

    protected int getEffectiveMaxTokens(TLMsg msg) {
        return msg.getIntParam(AI_P_MAXTOKENS, 4096);
    }

    // ======================== Prompt Caching 工具方法 ========================

    /**
     * 获取单次请求的 prompt caching 开关状态。
     * 请求级参数覆盖 > Provider 级配置（默认 true）。
     */
    protected boolean getEffectivePromptCaching(TLMsg msg) {
        if (msg != null && msg.containsParam(AI_P_ENABLEPROMPTCACHING)) {
            return msg.parseBoolean(AI_P_ENABLEPROMPTCACHING, true);
        }
        return enablePromptCaching;
    }

    /**
     * 线程安全地累加会话级缓存统计并返回快照。
     * @return new long[]{cacheCreationTokens, cacheHitTokens, cacheMissTokens}
     */
    protected long[] accumulateCacheStats(String sessionId, long creation, long hit, long miss) {
        long[] stats = sessionCacheStats.computeIfAbsent(sessionId, k -> new long[3]);
        synchronized (stats) {
            stats[0] += creation;
            stats[1] += hit;
            stats[2] += miss;
            // 快照必须在锁内取：锁外读可能看到三个槽位更新到一半的中间态
            return new long[]{stats[0], stats[1], stats[2]};
        }
    }

    /** 获取指定 session 的累计缓存统计快照 */
    public long[] getSessionCacheStats(String sessionId) {
        long[] existing = sessionCacheStats.get(sessionId);
        if (existing == null) return new long[]{0L, 0L, 0L};
        // 与 accumulateCacheStats 同锁读快照；long[] 元素非 volatile，锁外读可能撕裂/读到中间态
        synchronized (existing) {
            return new long[]{existing[0], existing[1], existing[2]};
        }
    }

    /** 清除指定 session 的缓存统计 */
    public void clearSessionCacheStats(String sessionId) {
        sessionCacheStats.remove(sessionId);
    }

    /**
     * 为 JSON 数组的最后一个元素添加 cache_control: {"type": "ephemeral"}。
     * 用于 Anthropic 的 system 内容块数组和 tools 数组设置缓存断点。
     */
    protected void addCacheControlToLast(JsonArray array) {
        if (array == null || array.size() == 0) return;
        JsonObject last = array.get(array.size() - 1).getAsJsonObject();
        JsonObject cacheControl = new JsonObject();
        cacheControl.addProperty("type", "ephemeral");
        last.add("cache_control", cacheControl);
    }

    /** 记录缓存事件日志（debug mode 时输出） */
    protected void logCacheEvent(String sessionId, long creationTokens, long hitTokens,
                                  long missTokens, String model) {
        if (!debugMode) return;
        long[] totals = getSessionCacheStats(sessionId);
        long totalHitMiss = hitTokens + missTokens;
        double hitRate = totalHitMiss > 0 ? (100.0 * hitTokens / totalHitMiss) : 0.0;
        putLog(String.format(
                "[CACHE] session=%s model=%s created=%d hit=%d miss=%d hit_rate=%.1f%% total_created=%d total_hit=%d total_miss=%d",
                sessionId, model, creationTokens, hitTokens, missTokens, hitRate,
                totals[0], totals[1], totals[2]),
                LogLevel.DEBUG);
    }

    /**
     * 读取流式非成功响应（HTTP 4xx/5xx）的错误体片段（有界读取 + 压缩空白 + 截断）。
     * 认证失败/限流/余额不足等原因通常在响应体里；只回 "HTTP code" 无法判断。
     * 读取失败返回空串（调用方仍保留状态码），并负责关闭响应体。
     */
    protected static String readErrorBodySnippet(Response response, int maxChars) {
        if (response == null || maxChars <= 0) return "";
        try (ResponseBody body = response.body()) {
            if (body == null) return "";
            java.io.InputStream in = body.byteStream();
            byte[] buf = new byte[Math.min(8192, Math.max(64, maxChars * 4))];
            int n = 0, r;
            while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
            if (n <= 0) return "";
            String s = new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8);
            s = s.replaceAll("[\\r\\n]+", " ").replaceAll("\\s{2,}", " ").trim();
            if (s.length() > maxChars) s = s.substring(0, maxChars) + "…";
            return s;
        } catch (Exception e) {
            return "";
        }
    }

    // ======================== 错误消息 ========================

    /** 构建用户可读的错误提示 */
    private String buildErrorMsg(int httpStatus, String body) {
        return buildErrorMsg(httpStatus, body, null);
    }

    private String buildErrorMsg(int httpStatus, String body, String exceptionMsg) {
        if (httpStatus == 0) {
            if (exceptionMsg != null && !exceptionMsg.isEmpty())
                return "LLM 连接失败：" + exceptionMsg;
            return "LLM 连接失败，请检查网络或 API 地址是否正确";
        }
        if (httpStatus == 401 || httpStatus == 403)
            return "LLM 认证失败（HTTP " + httpStatus + "），请检查 API Key 或账户余额";
        if (httpStatus == 429)
            return "LLM 请求超限（HTTP 429），请稍后重试或检查账户额度";
        if (httpStatus >= 500)
            return "LLM 服务异常（HTTP " + httpStatus + "），请稍后重试";
        // 尝试从响应体提取错误信息
        if (body != null && !body.isEmpty()) {
            try {
                com.google.gson.JsonObject json = com.google.gson.JsonParser.parseString(body).getAsJsonObject();
                if (json.has("error")) {
                    com.google.gson.JsonObject err = json.getAsJsonObject("error");
                    String msg = err.has("message") ? err.get("message").getAsString() : body;
                    return "LLM 错误：HTTP " + httpStatus + " — " + msg;
                }
            } catch (Exception ignored) {}
        }
        return "LLM 返回错误（HTTP " + httpStatus + "）";
    }

    // ======================== getters/setters ========================

    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey; }

    public String getApiBaseUrl() { return apiBaseUrl; }
    public void setApiBaseUrl(String apiBaseUrl) { this.apiBaseUrl = apiBaseUrl; }

    public String getDefaultModel() { return defaultModel; }
    public void setDefaultModel(String defaultModel) { this.defaultModel = defaultModel; }

    public OkHttpClient getOkHttpClient() { return okHttpClient; }
}
