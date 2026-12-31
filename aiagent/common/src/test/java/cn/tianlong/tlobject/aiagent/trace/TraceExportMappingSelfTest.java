package cn.tianlong.tlobject.aiagent.trace;

import com.google.gson.Gson;
import com.sun.net.httpserver.HttpServer;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 可观测导出（OTel GenAI 语义约定映射适配器）自测（2026-12-28，runnable main，无 JUnit）。
 *
 * <p>覆盖：GenAiSpanMapper 映射（operation/model/tokens/tool/approval/error status/traceId 格式）；
 * FileJsonlTraceExporter 落盘；OtlpHttpTraceExporter 本地 HTTP 收集器收到 POST /v1/traces
 * 且载荷含 resourceSpans/gen_ai 字段（失败端点 fail-open）；TLTraceExporterHub 异步排队/flush/
 * 队列满丢弃/off 返回 null。
 */
public class TraceExportMappingSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        testMapper();
        testFileExporter();
        testOtlpExporter();
        testHub();
        System.out.println("[TraceExportMappingSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static TLTraceEvent ev(String stage, String detail, long durMs) {
        TLTraceEvent e = new TLTraceEvent();
        e.ts = 1_700_000_000_000L;
        e.agentName = "aiagent_master";
        e.sessionId = "s1";
        e.rootSessionId = "root-s1";
        e.roundId = "r1";
        e.userId = "alice";
        e.stage = stage;
        e.detail = detail;
        e.durationMs = durMs;
        return e;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> attrs(TLTraceEvent e) {
        Map<String, Object> span = GenAiSpanMapper.map(e);
        return (Map<String, Object>) span.get("attributes");
    }

    static void testMapper() {
        Map<String, Object> s = GenAiSpanMapper.map(ev("llmRequest", "iter=1 model=deepseek-chat", 0));
        check("1 llmRequest → gen_ai.operation.name=chat + request.model",
                "chat".equals(attrs(ev("llmRequest", "iter=1 model=deepseek-chat", 0)).get("gen_ai.operation.name"))
                        && "deepseek-chat".equals(attrs(ev("llmRequest", "iter=1 model=deepseek-chat", 0)).get("gen_ai.request.model")));
        String traceId = String.valueOf(s.get("traceId"));
        String spanId = String.valueOf(s.get("spanId"));
        check("2 traceId 32 位 hex / spanId 16 位 hex",
                traceId.matches("[0-9a-f]{32}") && spanId.matches("[0-9a-f]{16}"));
        check("3 同一 rootSession 的 traceId 稳定", traceId.equals(GenAiSpanMapper.traceIdFor("root-s1")));

        Map<String, Object> lr = attrs(ev("llmResponse", "tokens=123/45 cache=10/20", 900));
        check("4 llmResponse → usage input/output tokens + cache（数值属性为 Long）",
                Long.valueOf(123L).equals(lr.get("gen_ai.usage.input_tokens"))
                        && Long.valueOf(45L).equals(lr.get("gen_ai.usage.output_tokens"))
                        && Long.valueOf(10L).equals(lr.get("tlobject.cache_hit_tokens"))
                        && Long.valueOf(20L).equals(lr.get("tlobject.cache_miss_tokens")));
        Map<String, Object> span = GenAiSpanMapper.map(ev("llmResponse", "tokens=1/2", 900));
        long start = Long.parseLong(String.valueOf(span.get("startTimeUnixNano")));
        long end = Long.parseLong(String.valueOf(span.get("endTimeUnixNano")));
        check("5 span 起止时间按 durationMs 递进",
                end - start == 900L * 1_000_000L && "chat".equals(attrs(ev("llmResponse", "tokens=1/2", 900)).get("gen_ai.operation.name")));

        Map<String, Object> ts = attrs(ev("toolStart", "file_operation execId=exec1", 0));
        Map<String, Object> te = attrs(ev("toolEnd", "tool=file_operation state=done code=ok", 120));
        check("6 toolStart/toolEnd → execute_tool + gen_ai.tool.name/state",
                "execute_tool".equals(ts.get("gen_ai.operation.name"))
                        && "file_operation".equals(ts.get("gen_ai.tool.name"))
                        && "file_operation".equals(te.get("gen_ai.tool.name"))
                        && "done".equals(te.get("tlobject.tool.state")));

        Map<String, Object> ar = attrs(ev("approvalRequested", "id=ap1 tool=file_operation risk=HIGH", 0));
        check("7 approvalRequested → approval + tool/risk",
                "approval".equals(ar.get("gen_ai.operation.name"))
                        && "file_operation".equals(ar.get("gen_ai.tool.name"))
                        && "HIGH".equals(ar.get("tlobject.approval.risk")));
        check("8 错误状态码：roundEnd error/aborted、toolEnd error、approvalDecided rejected",
                ((Number) GenAiSpanMapper.map(ev("roundEnd", "error", 0)).get("statusCode")).intValue() == 2
                        && ((Number) GenAiSpanMapper.map(ev("toolEnd", "tool=x state=error", 0)).get("statusCode")).intValue() == 2
                        && ((Number) GenAiSpanMapper.map(ev("approvalDecided", "id=1 rejected", 0)).get("statusCode")).intValue() == 2
                        && ((Number) GenAiSpanMapper.map(ev("roundEnd", "completed", 0)).get("statusCode")).intValue() == 1);

        String otlp = GenAiSpanMapper.otlpJson(ev("llmResponse", "tokens=1/2", 10), "svc-test");
        check("9 otlpJson 含 resourceSpans/scopeSpans/spans/gen_ai/service.name + intValue 数值属性",
                otlp.contains("\"resourceSpans\"") && otlp.contains("\"scopeSpans\"")
                        && otlp.contains("\"gen_ai.usage.input_tokens\"")
                        && otlp.contains("\"intValue\"")
                        && otlp.contains("\"service.name\"") && otlp.contains("svc-test"));

        // 2026-12-29：parentSpanId 层级（roundStart 为锚点，其它阶段挂到锚点）+ 同毫秒同阶段 detail 不同不碰撞
        TLTraceEvent rs = ev("roundStart", "start", 0);
        TLTraceEvent child = ev("llmRequest", "iter=1 model=m", 0);
        Map<String, Object> rsSpan = GenAiSpanMapper.map(rs);
        Map<String, Object> childSpan = GenAiSpanMapper.map(child);
        check("9b parentSpanId 指向 roundStart 锚点",
                rsSpan.get("parentSpanId") == null && rsSpan.get("spanId") != null
                        && rsSpan.get("spanId").equals(childSpan.get("parentSpanId")));
        Map<String, Object> c1 = GenAiSpanMapper.map(ev("toolEnd", "tool=x state=done", 0));
        Map<String, Object> c2 = GenAiSpanMapper.map(ev("toolEnd", "tool=y state=done", 0));
        check("9c 同毫秒同阶段不同 detail 的 spanId 不同",
                !String.valueOf(c1.get("spanId")).equals(String.valueOf(c2.get("spanId"))));
    }

    static void testFileExporter() throws Exception {
        Path tmp = Files.createTempDirectory("tl-trace-export-test");
        Path out = tmp.resolve("sub/trace_events.jsonl");
        try {
            FileJsonlTraceExporter fx = new FileJsonlTraceExporter(out.toString(), w -> { });
            fx.export(ev("roundStart", "开始", 0));
            fx.export(ev("llmResponse", "tokens=3/4", 50));
            List<String> lines = Files.readAllLines(out, StandardCharsets.UTF_8);
            check("10 file jsonl 导出两行且为合法 JSON",
                    lines.size() == 2 && new Gson().fromJson(lines.get(0), Map.class) != null
                            && lines.get(1).contains("gen_ai.usage.input_tokens"));
        } finally {
            try { Files.deleteIfExists(out); Files.deleteIfExists(tmp.resolve("sub")); Files.deleteIfExists(tmp); }
            catch (Exception ignored) { }
        }
    }

    static void testOtlpExporter() throws Exception {
        List<String> paths = new CopyOnWriteArrayList<>();
        List<String> bodies = new CopyOnWriteArrayList<>();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/v1/traces", ex -> {
            paths.add(ex.getRequestURI().getPath());
            byte[] body = ex.getRequestBody().readAllBytes();
            bodies.add(new String(body, StandardCharsets.UTF_8));
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        srv.start();
        try {
            String endpoint = "http://127.0.0.1:" + srv.getAddress().getPort();
            OtlpHttpTraceExporter ex = new OtlpHttpTraceExporter(endpoint, "Authorization=Bearer test",
                    "svc-otlp", 3000, w -> { });
            ex.export(ev("llmRequest", "iter=1 model=m1", 0));
            check("11 OTLP 导出 POST /v1/traces",
                    paths.size() == 1 && "/v1/traces".equals(paths.get(0)));
            check("12 OTLP 载荷含 resourceSpans/gen_ai.request.model",
                    bodies.size() == 1 && bodies.get(0).contains("\"resourceSpans\"")
                            && bodies.get(0).contains("gen_ai.request.model")
                            && bodies.get(0).contains("m1"));
            // 失败端点 fail-open：不抛异常
            OtlpHttpTraceExporter bad = new OtlpHttpTraceExporter("http://127.0.0.1:1", null,
                    null, 300, w -> { });
            boolean threw = false;
            try { bad.export(ev("roundStart", "", 0)); } catch (Throwable t) { threw = true; }
            check("13 OTLP 端点不可达 fail-open（不抛异常）", !threw);
            check("14 endpoint 已带 /v1/traces 不重复拼",
                    "http://x:4318/v1/traces".equals(
                            new OtlpHttpTraceExporter("http://x:4318/v1/traces", null, null, 100, null)
                                    .getTracesUrl()));
        } finally {
            srv.stop(0);
        }
    }

    static void testHub() throws Exception {
        Path tmp = Files.createTempDirectory("tl-trace-hub-test");
        Path out = tmp.resolve("h.jsonl");
        try {
            Map<String, String> params = new LinkedHashMap<>();
            params.put("traceExporter", "jsonl");
            params.put("traceExportFile", out.toString());
            TLTraceExporterHub hub = TLTraceExporterHub.fromParams(params, w -> { });
            check("15 fromParams jsonl 创建 hub", hub != null);
            hub.emit(ev("roundStart", "", 0));
            hub.emit(ev("toolEnd", "tool=x state=done", 10));
            check("16 hub.flush 排空", hub.flush(3000));
            int lines = Files.exists(out) ? Files.readAllLines(out, StandardCharsets.UTF_8).size() : 0;
            check("17 异步导出落盘两行", lines == 2);
            hub.close();

            Map<String, String> off = new LinkedHashMap<>();
            off.put("traceExporter", "off");
            check("18 traceExporter=off 不创建 hub（零开销）",
                    TLTraceExporterHub.fromParams(off, w -> { }) == null
                            && TLTraceExporterHub.fromParams(new LinkedHashMap<>(), w -> { }) == null);

            // 队列满：非阻塞丢弃并计数
            TLTraceExporterHub tiny = new TLTraceExporterHub(new TLTraceExporter() {
                @Override public void export(TLTraceEvent e) {
                    try { Thread.sleep(200); } catch (InterruptedException ignored) { }
                }
            }, 16);
            boolean anyDropped = false;
            for (int i = 0; i < 200; i++) {
                if (!tiny.emit(ev("roundStart", "", 0))) { anyDropped = true; break; }
            }
            check("19 队列满时非阻塞丢弃并计数", anyDropped && tiny.droppedCount() > 0);
            tiny.close();

            // 2026-12-31 审计 M4：慢 exporter 阻塞时 close 不得在导出中途关闭 exporter；
            // 并发/重复 close 等首次关闭完成；flush 不留 inFlight 空窗
            final java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
            final java.util.concurrent.atomic.AtomicBoolean exportDone =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            final java.util.concurrent.atomic.AtomicBoolean closedBeforeExportDone =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            final java.util.concurrent.atomic.AtomicBoolean exporterClosed =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            TLTraceExporter slow = new TLTraceExporter() {
                @Override public void export(TLTraceEvent e) {
                    entered.countDown();
                    try { Thread.sleep(400); } catch (InterruptedException ignored) { }
                    exportDone.set(true);
                }
                @Override public void close() {
                    if (!exportDone.get()) closedBeforeExportDone.set(true);
                    exporterClosed.set(true);
                }
            };
            TLTraceExporterHub slowHub = new TLTraceExporterHub(slow, 16);
            slowHub.emit(ev("roundStart", "", 0));
            check("20 慢导出进入 export", entered.await(3, java.util.concurrent.TimeUnit.SECONDS));
            Thread closer = new Thread(slowHub::close, "trace-hub-closer");
            closer.start();
            closer.join(5000);
            check("21 close 等待在途导出完成后才关闭 exporter（不在导出中途 close）",
                    !closer.isAlive() && exportDone.get() && exporterClosed.get()
                            && !closedBeforeExportDone.get());
            // 重复 close（首次已完成）：立即返回
            long t0 = System.currentTimeMillis();
            slowHub.close();
            check("22 重复 close 幂等且快速返回", System.currentTimeMillis() - t0 < 1000);
        } finally {
            try {
                Files.deleteIfExists(out);
                Files.deleteIfExists(tmp);
            } catch (Exception ignored) { }
        }
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
