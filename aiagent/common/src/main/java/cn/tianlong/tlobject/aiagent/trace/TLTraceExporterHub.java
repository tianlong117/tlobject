package cn.tianlong.tlobject.aiagent.trace;

import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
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
 *
 * <p>2026-12-31 审计 M4（并发/关闭收口）：
 * ① 队列取出与在途计数在同一把锁内完成（旧实现 poll 后才 incrementAndGet，中间有
 *    inFlight==0 窗口，flush/close 会误判排空）；
 * ② close 等待在途导出有界归零，超时不关闭仍在写的 exporter（标记 abandoned，由 worker
 *    退出时 finally 幂等关闭）；exporter 关闭本身用 CAS 保证只关一次；
 * ③ 并发/重复 close 等第一次关闭完成后再返回（closeCompleted）。</p>
 */
public class TLTraceExporterHub {

    private final TLTraceExporter exporter;
    private final BlockingQueue<TLTraceEvent> queue;
    private final Thread worker;
    private final AtomicLong dropped = new AtomicLong();
    /** 队列取出 → 导出完成之间的在途计数；与 queue 的读写统一受 lifecycleLock 保护 */
    private int inFlight = 0;
    private volatile boolean closed = false;
    private volatile boolean closeCompleted = false;
    private volatile boolean closeAbandoned = false;
    private final AtomicBoolean exporterClosed = new AtomicBoolean(false);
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
        // H-45/H-57：exporter 构造失败（非法 endpoint/路径）降级为禁用 + warn，绝不打断 monitor 启动
        try {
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
        } catch (Exception e) {
            if (warn != null) warn.accept("trace exporter 创建失败，已禁用: " + e.getMessage());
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
            if (queue.offer(event)) {
                lifecycleLock.notifyAll();
                return true;
            }
            dropped.incrementAndGet();
            return false;
        }
    }

    public long droppedCount() { return dropped.get(); }

    public int pending() { return queue.size(); }

    private void drainLoop() {
        try {
            while (true) {
                TLTraceEvent e;
                synchronized (lifecycleLock) {
                    while (queue.isEmpty() && !closed) {
                        try {
                            lifecycleLock.wait(200);
                        } catch (InterruptedException ie) {
                            // 关闭时中断只为尽快唤醒等待：已关闭且队列空则退出，否则继续排空
                            if (closed && queue.isEmpty()) return;
                        }
                    }
                    if (queue.isEmpty() && closed) return;
                    e = queue.poll();
                    if (e == null) continue;
                    inFlight++;   // 与 poll 同一临界区：flush/close 看不到"已取出但未计入"的空窗
                }
                try {
                    exporter.export(e);
                } catch (Throwable ignored) {
                    // fail-open：单条导出异常不终止导出线程
                } finally {
                    synchronized (lifecycleLock) {
                        inFlight--;
                        lifecycleLock.notifyAll();
                    }
                }
            }
        } finally {
            // close 等待超时（慢 exporter 阻塞）时由 worker 退出兜底关闭，避免写已关闭的 exporter
            if (closeAbandoned) closeExporterOnce();
        }
    }

    /** 等待队列排空 + 在途导出完成（测试/关闭用） */
    public boolean flush(long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
        synchronized (lifecycleLock) {
            while (!queue.isEmpty() || inFlight > 0) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) return false;
                try {
                    lifecycleLock.wait(Math.min(remain, 50));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }

    /** 幂等关闭：停止接收新事件，把队列剩余事件导出完毕后关闭 exporter。
     *  并发/重复调用会等第一次关闭收口后再返回。 */
    public void close() {
        synchronized (lifecycleLock) {
            if (closed) {
                while (!closeCompleted) {
                    try {
                        lifecycleLock.wait(100);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                return;
            }
            closed = true;
            lifecycleLock.notifyAll();
        }
        try {
            try { worker.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (worker.isAlive()) {
                // join 超时（慢 exporter）：中断后台线程并短暂等待，避免线程泄漏
                worker.interrupt();
                try { worker.join(1500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            // 等在途导出归零（有界）：队列空且在途 0 才认为排空
            synchronized (lifecycleLock) {
                long deadline = System.currentTimeMillis() + 1000;
                while ((!queue.isEmpty() || inFlight > 0) && System.currentTimeMillis() < deadline) {
                    long remain = deadline - System.currentTimeMillis();
                    if (remain <= 0) break;
                    try {
                        lifecycleLock.wait(Math.min(remain, 50));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            if (!worker.isAlive()) {
                closeExporterOnce();
            } else {
                // 2026-12-31 审计：worker 仍卡在慢导出里 —— 不能关闭正在写的 exporter；
                // 标 abandoned，由 worker 退出时的 finally 幂等关闭（join 短暂再确认一次）
                closeAbandoned = true;
                try { worker.join(200); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                if (!worker.isAlive()) closeExporterOnce();
            }
        } finally {
            synchronized (lifecycleLock) {
                closeCompleted = true;
                lifecycleLock.notifyAll();
            }
        }
    }

    private void closeExporterOnce() {
        if (exporterClosed.compareAndSet(false, true)) {
            try { exporter.close(); } catch (Throwable ignored) { }
        }
    }
}
