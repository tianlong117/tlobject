package cn.tianlong.tlobject.aiagent.mcp;

/**
 * Stdio MCP stdout EOF 诊断自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P1-24）：readLine 返回 null 时旧实现直接 process.exitValue()；
 * 进程存活但关闭 stdout（如子进程主动 close stdout）会抛 IllegalThreadStateException 逃出 send。
 *
 * <p>失败退出码 1。
 */
public class StdioMcpEofSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        Process exited = startExit3();
        exited.waitFor();
        String d1 = StdioMcpTransport.eofDiagnosis(exited, "boom");
        check("已退出进程：报告 exit code", d1.contains("code 3") && d1.contains("boom"));

        Process live = startLive();
        try {
            Thread.sleep(100);
            String d2 = StdioMcpTransport.eofDiagnosis(live, null);
            check("stdout EOF 但进程存活：不调用 exitValue（报告 still alive）",
                    live.isAlive() && d2.contains("still alive"));
        } finally {
            live.destroyForcibly();
        }

        String d3 = StdioMcpTransport.eofDiagnosis(null, null);
        check("无进程句柄：优雅诊断", d3.contains("no process handle"));

        // 2026-12-31 审计1231-4 M1：send 持 this 锁阻塞在 readLine 时，disconnect 不得与阻塞读
        // 互等卡死（旧实现 synchronized disconnect + 先 reader.close 再杀进程 → 永久挂起）
        String[] hang = isWindows()
                ? new String[]{"cmd", "/c", "ping", "-n", "30", "127.0.0.1"}
                : new String[]{"sh", "-c", "sleep 30"};
        final StdioMcpTransport t = new StdioMcpTransport(hang[0],
                java.util.Arrays.copyOfRange(hang, 1, hang.length), 0L, (m, l) -> { });
        final java.util.concurrent.atomic.AtomicBoolean connectDone =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        Thread ct = new Thread(() -> {
            try { t.connect("probe", "1.0"); }
            catch (Throwable ignored) { }
            finally { connectDone.set(true); }
        }, "stdio-connect-hang");
        ct.setDaemon(true);
        ct.start();
        Thread.sleep(500);   // 等 initialize 请求已发出、send 持锁阻塞在 readLine
        long t0 = System.currentTimeMillis();
        t.disconnect();
        long disMs = System.currentTimeMillis() - t0;
        ct.join(9000);
        check("M1 send 阻塞读时 disconnect 不卡死（" + disMs + "ms）", disMs < 9000);
        check("M1 阻塞中的 send/connect 被 EOF 唤醒退出", connectDone.get() && !ct.isAlive());

        System.out.println("[StdioMcpEofSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    /** 跨平台：Windows 用 cmd，Linux/macOS 用 sh（CI ubuntu 没有 cmd） */
    static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    }

    static Process startExit3() throws Exception {
        return (isWindows()
                ? new ProcessBuilder("cmd", "/c", "exit", "3")
                : new ProcessBuilder("sh", "-c", "exit 3"))
                .redirectErrorStream(true).start();
    }

    static Process startLive() throws Exception {
        return (isWindows()
                ? new ProcessBuilder("cmd", "/c", "ping", "-n", "10", "127.0.0.1")
                : new ProcessBuilder("sh", "-c", "sleep 5"))
                .redirectErrorStream(true).start();
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
