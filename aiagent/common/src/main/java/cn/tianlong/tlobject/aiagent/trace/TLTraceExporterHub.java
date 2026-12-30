package cn.tianlong.tlobject.aiagent.trace;

import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * trace 导出中枢（2026-12-28）：有界队列 + 守护线程异步导出；队列满/导出失败均不影响业务（fail-open）。
 * 通过配置创建（{@link #fromParams}）：traceExporter=off|jsonl|otlp（默认 off = 不创建/无线程）。
 *
 * <p>参数：traceExportFile（jsonl 路径，默认 ./data/traces/tlobject_trace_events.jsonl）、
 * otlpEndpoint（默认 http://localhost:4318）、otlpHeaders（"k=v;k2=v2"）、
 * traceExportServiceName（默认 tlobject-aiagent）、traceExportTimeoutMs（默认 3000）、
 * traceExportQueueSize（默认 2048）。</p>
 */
public class TLTraceExporterHub {

    private final TLTraceExporter exporter;
    private final BlockingQueue<TLTraceEvent> queue;
    private final Thread worker;
    private final AtomicLong dropped = new AtomicLong();
    private final java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger();
    private volatile boolean closed = false;
    private final Object lifecycleLock = new Object();

    public TLTraceExporterHub(TLTraceExporter exporter, int queueSize) {
        if (exporter == null) throw new IllegalArgumentException("exporter required");
        this.exporter = exporter;
        // 队列大小硬上限：配置错误（极大/负数）不拖垮内存（负数按最小 16）
        this.queue = new ArrayBlockingQueue<>(Math.max(16, Math.min(queueSize, 100_000)));
        this.worker = new Thread(this::drainLoop, "tl-trace-exporter");
        this.worker.setDaemon(true);
        this.worker.start();
    }

    /** 从配置创建；关闭/未配置返回 null（调用方零开销跳过） */
    public static TLTraceExporterHub fromParams(Map<String, String> params, Consumer<String> warn) {
        if (params == null) return null;
        String mode = params.get("traceExporter");
        if (mode == null) return null;
        mode = mode.trim().toLowerCase(java.util.Locale.ROOT);
        if (mode.isEmpty() || "off".equals(mode)) return null;
        TLTraceExporter exporter;
        if ("jsonl".equals(mode)) {
            exporter = new FileJsonlTraceExporter(params.get("traceExportFile"), warn);
        } else if ("otlp".equals(mode)) {
            long timeoutMs = 3000L;
            try { timeoutMs = Long.parseLong(params.getOrDefault("traceExportTimeoutMs", "3000")); }
            catch (NumberFormatException ignored) { }
            exporter = new OtlpHttpTraceExporter(params.get("otlpEndpoint"),
                    params.get("otlpHeaders"), params.get("traceExportServiceName"), timeoutMs, warn);
        } else {
            return null;
        }
        int qsize = 2048;
        try { qsize = Integer.parseInt(params.getOrDefault("traceExportQueueSize", "2048")); }
        catch (NumberFormatException ignored) { }
        return new TLTraceExporterHub(exporter, qsize);
    }

    /** 非阻塞入队；队列满丢最旧侧计数（返回 false）；与 close 互斥（关闭后不再入队） */
    public boolean emit(TLTraceEvent event) {
        if (event == null) return false;
        synchronized (lifecycleLock) {
            if (closed) return false;
            if (queue.offer(event)) return true;
            dropped.incrementAndGet();
            return false;
        }
    }

    public long droppedCount() { return dropped.get(); }

    public int pending() { return queue.size(); }

    private void drainLoop() {
        while (!closed || !queue.isEmpty()) {
            try {
                TLTraceEvent e = queue.poll(200, TimeUnit.MILLISECONDS);
                if (e != null) {
                    inFlight.incrementAndGet();
                    try {
                        exporter.export(e);
                    } finally {
                        inFlight.decrementAndGet();
                    }
                }
            } catch (InterruptedException ie) {
                // 关闭时 interrupt 只是为尽快唤醒 poll：队列仍有事件时继续排空（与 close 注释
                // "把队列剩余事件导出完毕"一致），仅在已关闭且队列为空时退出。
                if (closed && queue.isEmpty()) break;
            } catch (Throwable ignored) {
                // fail-open：单条导出异常不终止导出线程
            }
        }
    }

    /** 等待队列排空 + 在途导出完成（测试/关闭用） */
    public boolean flush(long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
        while (System.currentTimeMillis() < deadline) {
            if (queue.isEmpty() && inFlight.get() == 0) return true;
            try { Thread.sleep(5); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
        return queue.isEmpty() && inFlight.get() == 0;
    }

    /** 幂等关闭：停止接收新事件，把队列剩余事件导出完毕后关闭 exporter */
    public void close() {
        synchronized (lifecycleLock) {
            if (closed) return;
            closed = true;
        }
        try { worker.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        if (worker.isAlive()) {
            // join 超时（慢 exporter）：中断后台线程并短暂等待，避免线程泄漏继续写已关闭的 exporter
            worker.interrupt();
            try { worker.join(1500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        // 等在途导出归零再关 exporter（2026-12-30 审计：旧实现二次 join 后不做检查直接 close，
        // worker 可能仍在 export(e) 中写已关闭的 exporter）。超时仍继续 close 但不再静默等待。
        long deadline = System.currentTimeMillis() + 1000;
        while (inFlight.get() > 0 && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(5); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        try { exporter.close(); } catch (Throwable ignored) { }
    }
}
