package cn.tianlong.tlobject.aiagent.trace;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * OTLP/HTTP JSON 导出器（2026-12-28，零第三方依赖：JDK HttpClient）。
 * POST {@code <endpoint>/v1/traces}，载荷为 {@link GenAiSpanMapper#otlpJson}。
 * 失败只回调 warn（fail-open，绝不阻塞/影响对话）。
 */
public class OtlpHttpTraceExporter implements TLTraceExporter {

    private final String tracesUrl;
    private final Map<String, String> headers;
    private final String serviceName;
    private final long timeoutMs;
    private final Consumer<String> warn;
    private final HttpClient client;

    public OtlpHttpTraceExporter(String endpoint, String headersSpec, String serviceName,
                                 long timeoutMs, Consumer<String> warn) {
        String base = endpoint == null || endpoint.trim().isEmpty()
                ? "http://localhost:4318" : endpoint.trim();
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        String url = base.endsWith("/v1/traces") ? base : base + "/v1/traces";
        // H-45：endpoint 校验——只允许 http/https，拒绝云元数据/链路本地字面量等非法地址
        String urlErr = cn.tianlong.tlobject.aiagent.policy.TLSsrfPolicy.checkUrlLiteral(url);
        if (urlErr != null)
            throw new IllegalArgumentException("otlpEndpoint 不合法: " + urlErr);
        this.tracesUrl = url;
        this.headers = parseHeaders(headersSpec, warn);
        this.serviceName = serviceName == null || serviceName.trim().isEmpty()
                ? "tlobject-aiagent" : serviceName.trim();
        this.timeoutMs = timeoutMs > 0 ? timeoutMs : 3000L;
        this.warn = warn;
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(timeoutMs > 0 ? timeoutMs : 3000L)).build();
    }

    public String getTracesUrl() { return tracesUrl; }

    static Map<String, String> parseHeaders(String spec) {
        return parseHeaders(spec, null);
    }

    /**
     * 解析 otlpHeaders "k=v;k2=v2"（H-45）：头名必须是合法 token，禁用 Host / Content-Length /
     * Content-Type 等协议头覆写，值禁止 CR/LF（防头注入）；非法项忽略并 warn。
     */
    static Map<String, String> parseHeaders(String spec, Consumer<String> warn) {
        Map<String, String> out = new LinkedHashMap<>();
        if (spec == null || spec.trim().isEmpty()) return out;
        for (String part : spec.split(";")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            String k = part.substring(0, eq).trim();
            String v = part.substring(eq + 1).trim();
            String lk = k.toLowerCase(java.util.Locale.ROOT);
            boolean badName = !k.matches("[A-Za-z0-9!#$%&'*+.^_`|~-]+");
            boolean reserved = lk.equals("host") || lk.equals("content-length")
                    || lk.equals("content-type") || lk.equals("connection")
                    || lk.equals("transfer-encoding") || lk.equals("upgrade");
            boolean badValue = false;
            for (int i = 0; i < v.length(); i++) {
                char c = v.charAt(i);
                if (c == '\r' || c == '\n' || (c < 0x20 && c != '\t')) { badValue = true; break; }
            }
            if (badName || reserved || badValue) {
                if (warn != null) warn.accept("otlpHeaders 忽略非法/受限请求头: " + k);
                continue;
            }
            out.put(k, v);
        }
        return out;
    }

    @Override
    public void export(TLTraceEvent event) {
        if (event == null) return;
        try {
            String json = GenAiSpanMapper.otlpJson(event, serviceName);
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(tracesUrl))
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
            for (Map.Entry<String, String> h : headers.entrySet()) {
                if (h.getKey() != null && h.getValue() != null) b.header(h.getKey(), h.getValue());
            }
            HttpResponse<String> resp = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                if (warn != null) warn.accept("otlp export http " + resp.statusCode() + " (" + tracesUrl + ")");
            }
        } catch (Throwable t) {
            if (warn != null) warn.accept("otlp export failed (" + tracesUrl + "): " + t);
        }
    }
}
