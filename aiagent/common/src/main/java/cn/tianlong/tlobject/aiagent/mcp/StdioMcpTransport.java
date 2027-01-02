package cn.tianlong.tlobject.aiagent.mcp;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.modules.LogLevel;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * MCP stdio Transport 实现。
 * 通过 ProcessBuilder 启动子进程，使用 stdin/stdout 进行 JSON-RPC 通信。
 * 适用于本地 MCP Server（如 npx @anthropic/mcp-server-filesystem）。
 *
 * 通信协议：每行一个 JSON-RPC 消息，请求写 stdin，响应从 stdout 逐行读取。
 *
 * 创建日期：2026/7/7
 * 作者:tianlong
 */
public class StdioMcpTransport implements McpTransport, TLAiAgentParamString {

    /** 活跃的 MCP 子进程注册表：JVM 退出（含崩溃/强杀路径，disconnect 未被执行）时统一清理，防止孤儿子进程 */
    private static final Set<Process> LIVE_PROCESSES = ConcurrentHashMap.newKeySet();
    static {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            for (Process p : LIVE_PROCESSES) {
                if (p != null && p.isAlive()) {
                    try {
                        // npx 等启动器会再派生 node 孙进程，先杀后代再杀本体
                        p.descendants().forEach(ProcessHandle::destroyForcibly);
                        p.destroyForcibly();
                        p.waitFor(2, TimeUnit.SECONDS);
                    } catch (Exception ignored) {}
                }
            }
        }, "mcp-stdio-shutdown"));
    }

    private final String command;
    private final String[] args;
    /** 额外注入子进程的环境变量（模板固定 env + 个人 MCP 用户凭据）；null/空 = 继承父进程 */
    private final Map<String, String> extraEnv;
    private final McpJsonRpc jsonRpc;

    /** volatile：disconnect 不再持 this 锁（2026-12-31 审计1231-4 M1），需与 send/connect 跨线程可见 */
    private volatile Process process;
    private volatile BufferedWriter writer;
    private volatile BufferedReader reader;
    /** 连接状态字段/流的短临界区锁（只保护字段摘除与安装，不包裹阻塞读） */
    private final Object stateLock = new Object();
    /** 请求-响应串行锁（H-41：send 用独立锁而不是 this——阻塞读不再挡住 connect/disconnect） */
    private final Object sendLock = new Object();
    private Thread stderrThread;
    /** stderr 线程写、send 的异常路径读：必须用线程安全的 StringBuffer */
    private final StringBuffer stderrBuffer = new StringBuffer();
    /** 只保留 stderr 尾部窗口（字符数）：持续输出日志的 MCP Server 不能让缓冲区无限增长 */
    private static final int STDERR_MAX_CHARS = 64 * 1024;
    private volatile boolean connected = false;

    /** 日志回调 */
    private final McpTransport.LogCallback logCallback;

    /** 单次响应读超时（毫秒，0=不限——保持"长任务工具不被打断"的默认行为） */
    private final long readTimeoutMs;

    /** 有超时的 readLine 在独立线程上跑，超时后可被丢弃（进程会被强杀） */
    private static final java.util.concurrent.ExecutorService READ_POOL =
            java.util.concurrent.Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "mcp-stdio-read");
                t.setDaemon(true);
                return t;
            });

    /**
     * @param command 启动命令（如 "npx", "node", "python"）
     * @param args 命令参数
     * @param logCallback 日志回调（用于输出到框架日志系统）
     */
    public StdioMcpTransport(String command, String[] args, McpTransport.LogCallback logCallback) {
        this(command, args, 0L, logCallback);
    }

    /**
     * @param readTimeoutMs 单次响应读超时（毫秒，0=不限）。超时会强杀子进程并断开连接，
     *                      由 Agent 的惰性重连下次拉起——不死等卡住的 Server。
     */
    public StdioMcpTransport(String command, String[] args, long readTimeoutMs,
                             McpTransport.LogCallback logCallback) {
        this(command, args, readTimeoutMs, logCallback, null);
    }

    /** 带额外环境变量（模板参数 + 用户凭据）；env 只做覆盖，不清除继承环境。 */
    public StdioMcpTransport(String command, String[] args, long readTimeoutMs,
                             McpTransport.LogCallback logCallback, Map<String, String> env) {
        this.command = command;
        this.args = args != null ? args.clone() : new String[0];
        this.extraEnv = env == null || env.isEmpty() ? null : new java.util.LinkedHashMap<>(env);
        this.jsonRpc = new McpJsonRpc();
        this.readTimeoutMs = Math.max(0L, readTimeoutMs);
        this.logCallback = logCallback;
    }

    @Override
    public synchronized void connect(String clientName, String clientVersion) throws Exception {
        // 重连前先收掉旧进程/流：旧实现直接覆盖 process 字段，旧子进程留在 LIVE_PROCESSES 泄漏
        if (process != null || writer != null || reader != null || connected) {
            disconnect();
        }
        String[] cmdArray = new String[args.length + 1];
        cmdArray[0] = command;
        System.arraycopy(args, 0, cmdArray, 1, args.length);

        ProcessBuilder pb = new ProcessBuilder(cmdArray);
        pb.redirectErrorStream(false);
        if (extraEnv != null) {
            for (Map.Entry<String, String> e : extraEnv.entrySet()) {
                if (e.getKey() != null && e.getValue() != null)
                    pb.environment().put(e.getKey(), e.getValue());
            }
        }

        log("Starting MCP stdio process: " + String.join(" ", cmdArray), LogLevel.DEBUG);
        Process p = pb.start();
        LIVE_PROCESSES.add(p);

        try {
            // stdin → writer (向子进程写入)
            BufferedWriter w = new BufferedWriter(new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8));
            // stdout → reader (从子进程读取)
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));

            // 单独线程消费 stderr，避免进程阻塞。收集输出用于错误诊断。
            // 捕获局部 process：disconnect 会把字段置 null，线程若读字段会 NPE
            final Process stderrProcess = p;
            stderrBuffer.setLength(0);
            stderrThread = new Thread(() -> {
                try (BufferedReader errReader = new BufferedReader(
                        new InputStreamReader(stderrProcess.getErrorStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = errReader.readLine()) != null) {
                        appendStderrTail(stderrBuffer, line);
                        // 用 WARN 级别确保可见
                        log("[MCP stderr] " + line, LogLevel.WARN);
                    }
                } catch (IOException ignored) {}
            }, "mcp-stderr");
            stderrThread.setDaemon(true);
            stderrThread.start();

            synchronized (stateLock) {
                process = p;
                writer = w;
                reader = r;
                connected = true;
            }
        } catch (Throwable t) {
            // H-43：start 之后、字段安装之前的异常必须清理已启动子进程（旧实现孤儿进程 + LIVE_PROCESSES 残留）
            LIVE_PROCESSES.remove(p);
            try { p.descendants().forEach(ProcessHandle::destroyForcibly); } catch (Exception ignored) { }
            try { p.destroyForcibly(); } catch (Exception ignored) { }
            if (t instanceof Exception) throw (Exception) t;
            throw new RuntimeException("MCP stdio start failed", t);
        }

        // MCP 初始化握手
        try {
            Map<String, Object> initParams = jsonRpc.buildInitializeParams(clientName, clientVersion);
            String initRequest = jsonRpc.buildRequest("initialize", initParams);
            String initResponse = send(initRequest);
            jsonRpc.parseResponse(initResponse, jsonRpc.idOf(initRequest));
            log("MCP initialize successful", LogLevel.DEBUG);
        } catch (Exception e) {
            // 握手失败（含进程提前退出等 IOException）：清理连接，惰性重连可重新拉起进程
            log("MCP initialize failed: " + e.toString(), LogLevel.ERROR);
            disconnect();
            throw e;
        }
        // 初始化期间被并发 disconnect 摘除连接 → 不能宣布连接成功
        if (!connected || process != p) {
            throw new IOException("MCP stdio transport closed during initialize");
        }

        // 发送 initialized 通知
        String notif = jsonRpc.buildNotification("initialized", null);
        writeLine(notif);

        log("MCP stdio transport connected", LogLevel.DEBUG);
    }

    @Override
    public String send(String jsonRpcRequest) throws Exception {
        // H-41：阻塞读只持 sendLock（请求-响应串行），不再 synchronize(this)——长读/超时路径
        // 不会挡住 connect（synchronized(this)）与 disconnect（stateLock）
        synchronized (sendLock) {
            return sendLocked(jsonRpcRequest);
        }
    }

    private String sendLocked(String jsonRpcRequest) throws Exception {
        Process p = process;
        if (!connected || p == null || writer == null || reader == null) {
            throw new IOException("Transport not connected");
        }
        if (!p.isAlive()) {
            int exitCode = p.exitValue();
            String snap = stderrSnapshot();
            String stderrTail = snap.length() > 0 ? snap.trim() : "(no stderr)";
            throw new IOException("MCP process already exited, code=" + exitCode
                    + ", stderr: " + stderrTail);
        }
        writeLine(jsonRpcRequest);
        String expectedId = jsonRpc.idOf(jsonRpcRequest);
        // 服务器可能先发 notification（logging/progress 等）；旧实现把第一行直接当响应，
        // parseResponse 无 id 校验 → 把通知当空结果。这里按 id 匹配，跳过通知/乱序响应。
        for (int i = 0; i < 100; i++) {
            String response = readLineWithTimeout();
            if (response == null) {
                throw new IOException(eofDiagnosis(p, stderrSnapshot()));
            }
            String id = jsonRpc.idOf(response);
            if (id == null) {
                log("Skip MCP notification while awaiting response", LogLevel.DEBUG);
                continue;
            }
            if (expectedId == null || expectedId.equals(id)) return response;
            log("Skip mismatched MCP response id=" + id + " expected=" + expectedId,
                    LogLevel.WARN);
        }
        throw new IOException("Too many non-matching MCP messages; expected id=" + expectedId);
    }

    /**
     * stdout EOF 诊断：进程可能只是关闭了 stdout 但仍存活（此时 exitValue() 抛
     * IllegalThreadStateException）；不能像旧实现那样直接取值。
     */
    static String eofDiagnosis(Process process, CharSequence stderr) {
        String stderrTail = stderr != null && stderr.length() > 0
                ? stderr.toString().trim() : "(no stderr)";
        if (process == null) {
            return "MCP process stdout closed (no process handle). stderr: " + stderrTail;
        }
        if (process.isAlive()) {
            return "MCP process stdout closed but process still alive. stderr: " + stderrTail;
        }
        int exitCode;
        try {
            exitCode = process.exitValue();
        } catch (IllegalThreadStateException e) {
            return "MCP process stdout closed (exit code unavailable). stderr: " + stderrTail;
        }
        return "MCP process exited with code " + exitCode + ". stderr: " + stderrTail;
    }

    private String stderrSnapshot() {
        synchronized (stderrBuffer) {
            return stderrBuffer.toString();
        }
    }

    /** 追加一行 stderr 并保留尾部窗口（超过 STDERR_MAX_CHARS 从头部裁剪） */
    static void appendStderrTail(StringBuffer buf, String line) {
        synchronized (buf) {
            buf.append(line).append("\n");
            int overflow = buf.length() - STDERR_MAX_CHARS;
            if (overflow > 0) buf.delete(0, overflow);
        }
    }

    private void checkProcessAlive() throws IOException {
        if (process != null && !process.isAlive()) {
            int exitCode = process.exitValue();
            String snap = stderrSnapshot();
            String stderrTail = snap.length() > 0 ? snap.trim() : "(no stderr)";
            throw new IOException("MCP process already exited, code=" + exitCode
                    + ", stderr: " + stderrTail);
        }
    }

    /**
     * 2026-12-31 审计1231-4 M1：不能 synchronized 在 this 上——send() 持 this 锁阻塞在 readLine
     * （readTimeoutMs=0 默认）时 disconnect 取不到锁；旧实现还先 reader.close()（BufferedReader.close
     * 要等阻塞读持有的内部锁）再杀进程 → 与阻塞读互相等待卡死（工具线程 / 空闲回收 / destroy 全被拖住）。
     * 现：短锁摘除字段 → 先杀进程（管道 EOF 让阻塞读返回并释放 this 锁与 reader 锁）→ 再关流。
     * 阻塞中的 send 会以 EOF/IOException 自然结束并释放 this 锁，下一个 send/connect 可立刻接管。
     */
    @Override
    public void disconnect() {
        Process p;
        BufferedWriter w;
        BufferedReader r;
        synchronized (stateLock) {
            connected = false;
            p = process;
            w = writer;
            r = reader;
            process = null;
            writer = null;
            reader = null;
        }
        if (p != null) {
            LIVE_PROCESSES.remove(p);
            if (p.isAlive()) {
                // 先强杀后代再杀本体：npx 等启动器的后代持有 stdout 管道时，本体死了阻塞读仍等不到 EOF；
                // 父进程先死还会让后代失去父子关系枚举不到
                try { p.descendants().forEach(ProcessHandle::destroyForcibly); } catch (Exception ignored) { }
                p.destroy();
                boolean exited = false;
                try {
                    exited = p.waitFor(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                if (!exited) {
                    p.destroyForcibly();
                    try {
                        exited = p.waitFor(2, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
                if (!exited) {
                    // H-42：等不到进程退出时不再 close 流——close 可能与另一线程阻塞 readLine 互等卡死；
                    // 留给下次 connect 覆盖或 JVM 退出清理
                    log("MCP process did not exit after destroy; skip closing streams to avoid blocking",
                            LogLevel.WARN);
                    log("MCP stdio transport disconnected", LogLevel.DEBUG);
                    return;
                }
            }
        }
        // 进程已退出 → 管道 EOF：阻塞中的 readLine 会返回并释放 reader 锁，此处 close 不再互等
        try { if (w != null) w.close(); } catch (IOException ignored) {}
        try { if (r != null) r.close(); } catch (IOException ignored) {}
        log("MCP stdio transport disconnected", LogLevel.DEBUG);
    }

    @Override
    public boolean isConnected() {
        return connected && process != null && process.isAlive();
    }

    // ======================== 内部方法 ========================

    private void writeLine(String line) throws IOException {
        BufferedWriter w = writer;
        if (w == null) throw new IOException("Writer is null");
        w.write(line);
        w.newLine();
        w.flush();
    }

    private String readLine() throws IOException {
        BufferedReader r = reader;
        if (r == null) throw new IOException("Reader is null");
        return r.readLine();
    }

    /**
     * 带超时的 readLine。readTimeoutMs=0（默认）时保持同步阻塞——长任务工具不被打断。
     *
     * <p>超时必须强杀子进程：readLine 阻塞在管道读上，不响应线程中断，单 cancel Future
     * 会让读线程永久挂着，而且它还会吞掉下一次请求的响应。杀进程让管道 EOF，读线程才能退出。</p>
     */
    private String readLineWithTimeout() throws IOException {
        if (readTimeoutMs <= 0) return readLine();
        final BufferedReader r = reader;
        if (r == null) throw new IOException("Reader is null");

        java.util.concurrent.Future<String> future = READ_POOL.submit(r::readLine);
        try {
            return future.get(readTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            future.cancel(true);
            abortAbandonedRead("response timeout after " + readTimeoutMs + "ms");
            throw new IOException("MCP response timeout after " + readTimeoutMs
                    + "ms; process terminated (will reconnect on demand)");
        } catch (InterruptedException e) {
            // 调用线程被中断（/stop）：这次响应已放弃，读线程不能留着吞下一条响应
            future.cancel(true);
            Thread.currentThread().interrupt();
            abortAbandonedRead("send interrupted while awaiting response");
            throw new IOException("Interrupted while waiting for MCP response", e);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException) throw (IOException) cause;
            throw new IOException("MCP read failed: " + cause, cause);
        }
    }

    /** 丢弃未完成的读：强杀子进程让阻塞读收到 EOF，再断开连接；下次访问由 Agent 惰性重连 */
    private void abortAbandonedRead(String reason) {
        Process p = process;
        if (p != null) {
            LIVE_PROCESSES.remove(p);
            try {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                p.waitFor(2, TimeUnit.SECONDS);   // 等 EOF，避免读线程残留
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Exception ignored) {}
        }
        log("MCP stdio read abandoned (" + reason + "), killing process", LogLevel.ERROR);
        // 进程已死：此时 close 不会卡在阻塞读持有的锁上
        disconnect();
    }

    private void log(String msg, LogLevel level) {
        if (logCallback != null) {
            logCallback.log(msg, level);
        }
    }
}
