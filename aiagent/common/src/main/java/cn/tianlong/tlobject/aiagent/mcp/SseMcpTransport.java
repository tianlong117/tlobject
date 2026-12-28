package cn.tianlong.tlobject.aiagent.mcp;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.modules.LogLevel;
import okhttp3.*;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * MCP SSE/Streamable HTTP Transport 实现。
 * 通过 HTTP POST 发送 JSON-RPC 请求，支持 JSON 直接响应和 SSE 流式响应。
 * 适用于远程 MCP Server（如企业内部 MCP 网关）。
 *
 * 创建日期：2026/7/7
 * 作者:tianlong
 */
public class SseMcpTransport implements McpTransport, TLAiAgentParamString {

    private final String url;
    private final OkHttpClient httpClient;
    private final McpJsonRpc jsonRpc;
    private final McpTransport.LogCallback logCallback;
    /** 运行时 SSRF 守卫（个人 MCP 远程 URL）：禁重定向 + Dns 守卫在每次连接解析时校验 IP（防 DNS rebinding） */
    private final boolean ssrfGuard;
    private final boolean ssrfAllowPrivate;

    /**
     * MCP 会话 ID（initialize 后由服务器返回在响应头 Mcp-Session-Id 中）。
     * volatile：send 在并发线程上读它——不加 volatile 时，另一个线程可能读到未及时可见的
     * null，请求不带 Mcp-Session-Id 头被服务器拒绝。
     */
    private volatile String sessionId;
    private volatile boolean connected = false;
    /** 当前在途同步请求的 Call：disconnect 时主动 cancel，打断阻塞中的读（readTimeoutMs=0 时必需） */
    private volatile Call activeCall;

    /** 单次响应读超时（毫秒，0=不限） */
    private static final long DEFAULT_READ_TIMEOUT_MS = 120_000L;

    /**
     * @param url MCP Server 端点 URL
     * @param logCallback 日志回调
     */
    public SseMcpTransport(String url, McpTransport.LogCallback logCallback) {
        this(url, DEFAULT_READ_TIMEOUT_MS, logCallback);
    }

    /**
     * @param readTimeoutMs 单次响应读超时（毫秒，0=不限）。长耗时 MCP 工具可调大；
     *                      0 时完全交给工具自身的执行超时控制（连接断开不会自动感知）
     */
    public SseMcpTransport(String url, long readTimeoutMs, McpTransport.LogCallback logCallback) {
        this(url, readTimeoutMs, logCallback, false, false);
    }

    /**
     * @param ssrfGuard        true 时禁重定向并在每次连接 DNS 解析时复查目标 IP（个人 MCP 被动保存的 URL 使用）
     * @param ssrfAllowPrivate ssrfGuard 下是否允许私有/本机地址（对应服务配置 allowPrivateMcpHosts）
     */
    public SseMcpTransport(String url, long readTimeoutMs, McpTransport.LogCallback logCallback,
                           boolean ssrfGuard, boolean ssrfAllowPrivate) {
        this.url = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        this.jsonRpc = new McpJsonRpc();
        this.logCallback = logCallback;
        this.ssrfGuard = ssrfGuard;
        this.ssrfAllowPrivate = ssrfAllowPrivate;
        OkHttpClient.Builder b = new OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(Math.max(0L, readTimeoutMs), TimeUnit.MILLISECONDS)
                .writeTimeout(30, TimeUnit.SECONDS);
        if (ssrfGuard) {
            b.followRedirects(false).followSslRedirects(false);
            b.dns(new SsrfGuardDns(Dns.SYSTEM, ssrfAllowPrivate));
        }
        this.httpClient = b.build();
    }

    /**
     * 带自定义 OkHttpClient 的构造函数（复用已有的 client 配置）。
     */
    public SseMcpTransport(String url, OkHttpClient httpClient, McpTransport.LogCallback logCallback) {
        this.url = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        this.jsonRpc = new McpJsonRpc();
        this.httpClient = httpClient;
        this.logCallback = logCallback;
        this.ssrfGuard = false;
        this.ssrfAllowPrivate = false;
    }

    // ======================== 运行时 SSRF 守卫 ========================

    /** 落地连接前按解析出的 IP 复查（防保存后 DNS 重绑定/服务器换地址）；每次新建连接都会走 lookup */
    private static final class SsrfGuardDns implements Dns {
        private final Dns delegate;
        private final boolean allowPrivate;

        SsrfGuardDns(Dns delegate, boolean allowPrivate) {
            this.delegate = delegate;
            this.allowPrivate = allowPrivate;
        }

        @Override
        public java.util.List<java.net.InetAddress> lookup(String hostname) throws java.net.UnknownHostException {
            java.util.List<java.net.InetAddress> addrs = delegate.lookup(hostname);
            for (java.net.InetAddress a : addrs) {
                if (isSsrfAlwaysBlocked(a))
                    throw new java.net.UnknownHostException("SSRF blocked (metadata/link-local): " + hostname
                            + " -> " + a.getHostAddress());
                if (!allowPrivate && isSsrfPrivateAddress(a))
                    throw new java.net.UnknownHostException("SSRF blocked (private host): " + hostname
                            + " -> " + a.getHostAddress());
            }
            return addrs;
        }
    }

    /** 无论是否允许私网都拒绝：链路本地（含 169.254.169.254）/任意本地/组播/已知云元数据地址 */
    public static boolean isSsrfAlwaysBlocked(java.net.InetAddress a) {
        if (a == null) return true;
        if (a.isAnyLocalAddress() || a.isLinkLocalAddress() || a.isMulticastAddress()) return true;
        byte[] b = a.getAddress();
        if (b.length == 4) {
            int b0 = b[0] & 0xff, b1 = b[1] & 0xff, b2 = b[2] & 0xff, b3 = b[3] & 0xff;
            if (b0 == 100 && b1 == 100 && b2 == 100 && b3 == 200) return true;   // 阿里云元数据
            return false;
        }
        if (b.length == 16) {
            int b0 = b[0] & 0xff, b1 = b[1] & 0xff, b2 = b[2] & 0xff, b3 = b[3] & 0xff;
            boolean ec2 = b0 == 0xfd && b1 == 0x00 && b2 == 0x0e && b3 == 0xc2;
            if (ec2) {
                for (int i = 4; i < 14; i++) if (b[i] != 0) { ec2 = false; break; }
                if (ec2 && (b[14] & 0xff) == 0x02 && (b[15] & 0xff) == 0x54) return true; // AWS IPv6 元数据
            }
            boolean mapped = true;
            for (int i = 0; i < 10; i++) if (b[i] != 0) { mapped = false; break; }
            if (mapped && (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff) {
                try {
                    return isSsrfAlwaysBlocked(java.net.InetAddress.getByAddress(
                            new byte[]{b[12], b[13], b[14], b[15]}));
                } catch (java.net.UnknownHostException e) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 严格模式额外拒绝：环回/私有 RFC1918/CGNAT/ULA/基准段 */
    public static boolean isSsrfPrivateAddress(java.net.InetAddress a) {
        if (a == null || isSsrfAlwaysBlocked(a)) return true;
        if (a.isLoopbackAddress() || a.isSiteLocalAddress()) return true;
        byte[] b = a.getAddress();
        if (b.length == 4) {
            int b0 = b[0] & 0xff, b1 = b[1] & 0xff;
            if (b0 == 0) return true;                              // 0.0.0.0/8
            if (b0 == 100 && (b1 & 0xC0) == 64) return true;       // 100.64/10 CGNAT
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return true;  // 198.18/15 benchmark
            return false;
        }
        if (b.length == 16) {
            int b0 = b[0] & 0xff;
            if ((b0 & 0xfe) == 0xfc) return true;                  // fc00::/7 ULA
            boolean mapped = true;
            for (int i = 0; i < 10; i++) if (b[i] != 0) { mapped = false; break; }
            if (mapped && (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff) {
                try {
                    return isSsrfPrivateAddress(java.net.InetAddress.getByAddress(
                            new byte[]{b[12], b[13], b[14], b[15]}));
                } catch (java.net.UnknownHostException e) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public void connect(String clientName, String clientVersion) throws Exception {
        // MCP 初始化握手
        Map<String, Object> initParams = jsonRpc.buildInitializeParams(clientName, clientVersion);
        String initRequest = jsonRpc.buildRequest("initialize", initParams);
        String initResponse = send(initRequest);

        try {
            jsonRpc.parseResponse(initResponse);
            log("MCP initialize successful via SSE", LogLevel.DEBUG);
        } catch (McpJsonRpc.McpRpcException e) {
            log("MCP initialize failed: " + e.toString(), LogLevel.ERROR);
            throw e;
        }

        // 发送 initialized 通知
        String notif = jsonRpc.buildNotification("initialized", null);
        sendNotification(notif);

        connected = true;
        log("MCP SSE transport connected to " + url, LogLevel.DEBUG);
    }

    /**
     * 与 StdioMcpTransport 对齐：MCP 是一问一答模型，同一次连接上的请求串行发送。
     * 不加同步时并行 tool 调用会同时读写 sessionId / 多路复用同一条会话，
     * 服务器端要求"同一 session 串行"时会乱序或丢会话。
     */
    @Override
    public synchronized String send(String jsonRpcRequest) throws Exception {
        String expectedId = jsonRpc.idOf(jsonRpcRequest);
        Request request = buildPostRequest(jsonRpcRequest);
        return executeRequest(request, expectedId);
    }

    @Override
    public void disconnect() {
        connected = false;
        sessionId = null;
        Call call = activeCall;
        if (call != null) call.cancel();   // 同步 OkHttp 读不响应线程 interrupt，必须 cancel Call
        log("MCP SSE transport disconnected", LogLevel.DEBUG);
    }

    @Override
    public boolean isConnected() {
        return connected;
    }

    // ======================== 内部方法 ========================

    /**
     * 发送通知（无 id 字段，服务器不返回响应）。
     */
    private void sendNotification(String jsonRpcNotification) {
        try {
            Request request = buildPostRequest(jsonRpcNotification);
            // 通知不需要解析响应，但需要关闭 response body
            try (Response response = httpClient.newCall(request).execute()) {
                if (response.body() != null) {
                    response.body().close();
                }
            }
        } catch (IOException e) {
            log("MCP notification send failed: " + e.getMessage(), LogLevel.WARN);
        }
    }

    private Request buildPostRequest(String jsonBody) {
        MediaType mediaType = MediaType.parse("application/json; charset=utf-8");
        RequestBody body = RequestBody.create(mediaType, jsonBody);

        Request.Builder builder = new Request.Builder()
                .url(url)
                .post(body)
                .addHeader("Content-Type", "application/json")
                .addHeader("Accept", "application/json, text/event-stream");

        // 携带 session ID（initialize 后服务器返回）
        if (sessionId != null && !sessionId.isEmpty()) {
            builder.addHeader("Mcp-Session-Id", sessionId);
        }

        return builder.build();
    }

    private String executeRequest(Request request, String expectedId)
            throws IOException, McpJsonRpc.McpRpcException {
        Call call = httpClient.newCall(request);
        activeCall = call;
        try (Response response = call.execute()) {
            // 保存 session ID
            String respSessionId = response.header("Mcp-Session-Id");
            if (respSessionId != null && !respSessionId.isEmpty()) {
                this.sessionId = respSessionId;
            }

            if (!response.isSuccessful()) {
                String errorBody = response.body() != null ? response.body().string() : "";
                throw new IOException("MCP HTTP error: " + response.code() + " body=" + errorBody);
            }

            String contentType = response.header("Content-Type", "");

            if (contentType.contains("text/event-stream")) {
                if (response.body() == null) throw new IOException("SSE response has empty body");
                // 增量读取：命中本次 id 的 event 立即返回并关闭连接；不会像 body().string()
                // 那样在服务器保持长连接时一直阻塞到读超时。
                return parseSseResponse(response.body().byteStream(), expectedId);
            } else {
                // 普通 JSON 响应
                return response.body() != null ? response.body().string() : "";
            }
        } finally {
            if (activeCall == call) activeCall = null;
        }
    }

    /** 自测用：从字符串解析（按 id 匹配，命中即返回）。 */
    String parseSseResponse(String sseText, String expectedId) throws IOException {
        try (BufferedReader br = new BufferedReader(new StringReader(sseText))) {
            return parseSseResponse(br, expectedId);
        }
    }

    /** 增量解析 SSE 流：空行为事件边界，多行 data 用 \n 拼接，按 JSON-RPC id 匹配。 */
    String parseSseResponse(java.io.InputStream in, String expectedId) throws IOException {
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8))) {
            return parseSseResponse(br, expectedId);
        }
    }

    private String parseSseResponse(BufferedReader br, String expectedId) throws IOException {
        StringBuilder current = new StringBuilder();
        boolean hasData = false;
        long totalChars = 0;
        String line;
        while ((line = br.readLine()) != null) {
            if (line.isEmpty()) {
                if (hasData) {
                    String eventData = current.toString();
                    if (matchesResponse(eventData, expectedId)) return eventData;
                }
                current.setLength(0);
                hasData = false;
            } else if (line.startsWith("data:")) {
                // 规范：去掉 "data:" 前缀及紧随的一个空格
                String data = line.substring(5);
                if (data.startsWith(" ")) data = data.substring(1);
                if (hasData) current.append("\n");
                current.append(data);
                hasData = true;
                totalChars += data.length();
                if (totalChars > 8L * 1024 * 1024)
                    throw new IOException("SSE response exceeds 8MB limit");
            }
            // event:/id:/retry:/注释行忽略
        }
        // 兼容末尾无空行的流
        if (hasData) {
            String eventData = current.toString();
            if (matchesResponse(eventData, expectedId)) return eventData;
        }
        throw new IOException("SSE stream ended without response"
                + (expectedId != null ? " id=" + expectedId : ""));
    }

    /** 该 event 是否是本次请求的响应：id 匹配；通知/乱序响应跳过并记日志。 */
    private boolean matchesResponse(String eventData, String expectedId) {
        if (expectedId == null) return true;
        String id = jsonRpc.idOf(eventData);
        if (expectedId.equals(id)) return true;
        if (id == null) {
            log("Skip SSE notification event", LogLevel.DEBUG);
        } else {
            log("Skip SSE event id=" + id + " (expected " + expectedId + ")", LogLevel.WARN);
        }
        return false;
    }

    private void log(String msg, LogLevel level) {
        if (logCallback != null) {
            logCallback.log(msg, level);
        }
    }
}
