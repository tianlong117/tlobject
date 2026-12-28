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
        this.tracesUrl = base.endsWith("/v1/traces") ? base : base + "/v1/traces";
        this.headers = parseHeaders(headersSpec);
        this.serviceName = serviceName == null || serviceName.trim().isEmpty()
                ? "tlobject-aiagent" : serviceName.trim();
        this.timeoutMs = timeoutMs > 0 ? timeoutMs : 3000L;
        this.warn = warn;
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(timeoutMs > 0 ? timeoutMs : 3000L)).build();
    }

    public String getTracesUrl() { return tracesUrl; }

    static Map<String, String> parseHeaders(String spec) {
        Map<String, String> out = new LinkedHashMap<>();
        if (spec == null || spec.trim().isEmpty()) return out;
        for (String part : spec.split(";")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            out.put(part.substring(0, eq).trim(), part.substring(eq + 1).trim());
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
