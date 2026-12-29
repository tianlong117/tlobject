package cn.tianlong.tlobject.aiagent.trace;

import com.google.gson.Gson;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把内部环节事件（{@link TLTraceEvent}）映射为 OpenTelemetry GenAI 语义约定的 span
 * （2026-12-28）。纯函数、无外部依赖（不引 opentelemetry-java）：输出 JSON 结构供
 * FileJsonlExporter / OtlpHttpExporter 直接落盘/发送。
 *
 * <p>字段对齐 OTel GenAI 语义约定：{@code gen_ai.operation.name}（invoke_agent / chat /
 * execute_tool）、{@code gen_ai.agent.name}、{@code gen_ai.request.model}、
 * {@code gen_ai.usage.input_tokens} / {@code output_tokens}、{@code gen_ai.tool.name}；
 * 其余内部信息放 {@code tlobject.*} 自定义属性（stage/detail/session/round/approval 等）。</p>
 */
public final class GenAiSpanMapper {

    public static final String SCOPE_NAME = "tlobject.aiagent";
    private static final Gson GSON = new Gson();

    private static final Pattern P_MODEL = Pattern.compile("model=([^\\s,;]+)");
    private static final Pattern P_TOKENS = Pattern.compile("tokens=(\\d+)/(\\d+)");
    private static final Pattern P_CACHE = Pattern.compile("cache=(\\d+)/(\\d+)");
    private static final Pattern P_TOOL_NAME = Pattern.compile("tool=([^\\s,;]+)");
    private static final Pattern P_TOOL_STATE = Pattern.compile("state=([^\\s,;]+)");
    private static final Pattern P_APPROVAL_TOOL = Pattern.compile("tool=([^\\s,;]+)");
    private static final Pattern P_RISK = Pattern.compile("risk=([^\\s,;]+)");

    private GenAiSpanMapper() { }

    /** 根会话 → 32 位十六进制 traceId（确定性：同一根会话的可观测链路归到同一 trace） */
    public static String traceIdFor(String rootSessionId) {
        String h = sha256Hex("trace|" + (rootSessionId == null ? "" : rootSessionId));
        return h.substring(0, 32);
    }

    /** 事件 → 16 位十六进制 spanId（同事件重复导出保持稳定；含 detail/duration 避免同毫秒碰撞） */
    public static String spanIdFor(TLTraceEvent e) {
        String seed = "span|" + e.rootSessionId + "|" + e.roundId + "|" + e.stage + "|"
                + e.ts + "|" + e.agentName + "|" + e.sessionId + "|" + e.durationMs
                + "|" + (e.detail == null ? "" : e.detail);
        return sha256Hex(seed).substring(0, 16);
    }

    /** 一轮的锚点 spanId（roundStart 的 spanId；其余阶段事件的 parentSpanId 指向它，形成层级） */
    public static String roundAnchorId(TLTraceEvent e) {
        return sha256Hex("round|" + e.rootSessionId + "|" + e.roundId + "|"
                + e.sessionId + "|" + e.agentName).substring(0, 16);
    }

    /** 映射为一个内部 span 结构（file exporter 直接写；OTLP exporter 包 resourceSpans） */
    public static Map<String, Object> map(TLTraceEvent e) {
        Map<String, Object> span = new LinkedHashMap<>();
        span.put("traceId", traceIdFor(e.rootSessionId));
        String anchor = roundAnchorId(e);
        boolean root = "roundStart".equals(e.stage);
        span.put("spanId", root ? anchor : spanIdFor(e));
        if (!root) span.put("parentSpanId", anchor);
        String op = operationOf(e.stage);
        span.put("name", spanName(e, op));
        span.put("kind", 1);   // INTERNAL
        long startNs = Math.max(0L, e.ts) * 1_000_000L;
        long durMs = Math.max(0L, e.durationMs);
        span.put("startTimeUnixNano", String.valueOf(startNs));
        span.put("endTimeUnixNano", String.valueOf(startNs + durMs * 1_000_000L));
        Map<String, Object> attrs = attributes(e, op);
        span.put("attributes", attrs);
        span.put("statusCode", isError(e) ? 2 : 1);   // 1=OK 2=ERROR
        return span;
    }

    /** OTLP/HTTP JSON 载荷（resourceSpans 包装；attributes 转 OTLP KeyValue 数组，数值用 intValue） */
    public static String otlpJson(TLTraceEvent e, String serviceName) {
        Map<String, Object> span = map(e);
        Map<String, Object> attrsMap = castMap(span.get("attributes"));
        List<Map<String, Object>> otlpAttrs = new ArrayList<>();
        for (Map.Entry<String, Object> a : attrsMap.entrySet()) {
            Map<String, Object> kv = new LinkedHashMap<>();
            kv.put("key", a.getKey());
            Map<String, Object> val = new LinkedHashMap<>();
            Object av = a.getValue();
            if (av instanceof Long || av instanceof Integer) {
                // OTLP/JSON：int64 按 proto3 JSON 映射编码为字符串，但类型必须是 intValue（可聚合）
                val.put("intValue", String.valueOf(((Number) av).longValue()));
            } else if (av instanceof Double || av instanceof Float) {
                val.put("doubleValue", ((Number) av).doubleValue());
            } else {
                val.put("stringValue", av == null ? "" : String.valueOf(av));
            }
            kv.put("value", val);
            otlpAttrs.add(kv);
        }
        Map<String, Object> otlpSpan = new LinkedHashMap<>();
        otlpSpan.put("traceId", span.get("traceId"));
        otlpSpan.put("spanId", span.get("spanId"));
        if (span.get("parentSpanId") != null) otlpSpan.put("parentSpanId", span.get("parentSpanId"));
        otlpSpan.put("name", span.get("name"));
        otlpSpan.put("kind", span.get("kind"));
        otlpSpan.put("startTimeUnixNano", span.get("startTimeUnixNano"));
        otlpSpan.put("endTimeUnixNano", span.get("endTimeUnixNano"));
        otlpSpan.put("attributes", otlpAttrs);
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("code", span.get("statusCode"));
        otlpSpan.put("status", status);

        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("name", SCOPE_NAME);
        List<Map<String, Object>> spans = new ArrayList<>();
        spans.add(otlpSpan);
        scope.put("spans", spans);

        List<Map<String, Object>> scopeSpans = new ArrayList<>();
        scopeSpans.add(scope);

        Map<String, Object> resource = new LinkedHashMap<>();
        List<Map<String, Object>> resAttrs = new ArrayList<>();
        resAttrs.add(otlpKv("service.name", serviceName == null || serviceName.isEmpty()
                ? "tlobject-aiagent" : serviceName));
        resource.put("attributes", resAttrs);

        Map<String, Object> rs = new LinkedHashMap<>();
        rs.put("resource", resource);
        rs.put("scopeSpans", scopeSpans);
        List<Map<String, Object>> resourceSpans = new ArrayList<>();
        resourceSpans.add(rs);

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("resourceSpans", resourceSpans);
        return GSON.toJson(root);
    }

    private static Map<String, Object> otlpKv(String key, String value) {
        Map<String, Object> kv = new LinkedHashMap<>();
        kv.put("key", key);
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("stringValue", value);
        kv.put("value", v);
        return kv;
    }

    static String operationOf(String stage) {
        if (stage == null) return "unknown";
        switch (stage) {
            case "roundStart":
            case "roundEnd":
            case "autoDelegate":
                return "invoke_agent";
            case "llmRequest":
            case "llmResponse":
                return "chat";
            case "toolStart":
            case "toolEnd":
                return "execute_tool";
            case "approvalRequested":
            case "approvalDecided":
                return "approval";
            default:
                return "unknown";
        }
    }

    private static String spanName(TLTraceEvent e, String op) {
        switch (op) {
            case "invoke_agent": return "invoke_agent " + nz(e.agentName);
            case "chat": return "chat " + nz(e.agentName);
            case "execute_tool": return "execute_tool " + nz(e.agentName);
            case "approval": return "approval " + nz(e.agentName);
            default: return nz(e.stage) + " " + nz(e.agentName);
        }
    }

    static Map<String, Object> attributes(TLTraceEvent e, String op) {
        Map<String, Object> a = new LinkedHashMap<>();
        if (!"unknown".equals(op)) a.put("gen_ai.operation.name", op);
        if (!isBlank(e.agentName)) {
            if ("invoke_agent".equals(op) || "chat".equals(op)) a.put("gen_ai.agent.name", e.agentName);
            a.put("tlobject.agent_name", e.agentName);
        }
        a.put("tlobject.stage", nz(e.stage));
        if (!isBlank(e.sessionId)) a.put("tlobject.session_id", e.sessionId);
        if (!isBlank(e.rootSessionId)) a.put("tlobject.root_session_id", e.rootSessionId);
        if (!isBlank(e.roundId)) a.put("tlobject.round_id", e.roundId);
        if (!isBlank(e.userId)) a.put("enduser.id", e.userId);
        if (!isBlank(e.detail)) a.put("tlobject.detail", truncate(e.detail, 512));
        if (e.durationMs > 0) a.put("tlobject.duration_ms", e.durationMs);
        String d = e.detail == null ? "" : e.detail;
        switch (e.stage == null ? "" : e.stage) {
            case "llmRequest": {
                Matcher m = P_MODEL.matcher(d);
                if (m.find()) a.put("gen_ai.request.model", m.group(1));
                break;
            }
            case "llmResponse": {
                Matcher m = P_TOKENS.matcher(d);
                if (m.find()) {
                    Long in = parseLongOrNull(m.group(1));
                    Long out = parseLongOrNull(m.group(2));
                    if (in != null) a.put("gen_ai.usage.input_tokens", in);
                    if (out != null) a.put("gen_ai.usage.output_tokens", out);
                }
                Matcher c = P_CACHE.matcher(d);
                if (c.find()) {
                    Long hit = parseLongOrNull(c.group(1));
                    Long miss = parseLongOrNull(c.group(2));
                    if (hit != null) a.put("tlobject.cache_hit_tokens", hit);
                    if (miss != null) a.put("tlobject.cache_miss_tokens", miss);
                }
                break;
            }
            case "toolStart": {
                String tool = d.trim();
                int sp = tool.indexOf(' ');
                if (sp > 0) tool = tool.substring(0, sp);
                if (!tool.isEmpty()) a.put("gen_ai.tool.name", tool);
                break;
            }
            case "toolEnd": {
                Matcher m = P_TOOL_NAME.matcher(d);
                if (m.find()) a.put("gen_ai.tool.name", m.group(1));
                Matcher s = P_TOOL_STATE.matcher(d);
                if (s.find()) a.put("tlobject.tool.state", s.group(1));
                break;
            }
            case "approvalRequested": {
                Matcher t = P_APPROVAL_TOOL.matcher(d);
                if (t.find()) a.put("gen_ai.tool.name", t.group(1));
                Matcher r = P_RISK.matcher(d);
                if (r.find()) a.put("tlobject.approval.risk", r.group(1));
                break;
            }
            case "roundEnd":
                a.put("tlobject.outcome", d.trim());
                break;
            default:
                break;
        }
        return a;
    }

    static boolean isError(TLTraceEvent e) {
        String d = e.detail == null ? "" : e.detail.toLowerCase();
        String st = e.stage == null ? "" : e.stage;
        if ("roundEnd".equals(st)) return d.contains("error") || d.contains("abort")
                || d.contains("fail") || d.contains("timeout");
        if ("toolEnd".equals(st)) return d.contains("state=error") || d.contains("state=timeout")
                || d.contains("state=rejected") || d.contains("state=aborted");
        if ("approvalDecided".equals(st)) return d.contains("rejected");
        return false;
    }

    private static String truncate(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    private static Long parseLongOrNull(String s) {
        if (s == null) return null;
        try { return Long.parseLong(s.trim()); }
        catch (NumberFormatException e) { return null; }
    }

    private static boolean isBlank(String s) { return s == null || s.trim().isEmpty(); }
    private static String nz(String s) { return s == null ? "" : s; }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : new LinkedHashMap<>();
    }

    static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return String.format("%064x", s.hashCode());
        }
    }
}
