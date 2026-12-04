package cn.tianlong.tlobject.aiagent;

/**
 * 进程注册表自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P2）：unregister 的 set.isEmpty() 与 BY_THREAD.remove 之间
 * 并发 register 会把新进程整体丢弃。现 register/unregister 都走 compute 按 key 串行。
 *
 * <p>失败退出码 1。
 */
public class TLProcessRegistrySelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        Thread owner = new Thread(() -> { }, "proc-registry-test");

        Process p1 = new ProcessBuilder("cmd", "/c", "ping", "-n", "10", "127.0.0.1")
                .redirectErrorStream(true).start();
        TLProcessRegistry.register(owner, p1);
        int killed = TLProcessRegistry.killByThread(owner);
        check("killByThread 强杀已登记进程", killed == 1);
        check("进程已被强杀", waitDead(p1, 5000));

        Process p2 = new ProcessBuilder("cmd", "/c", "ping", "-n", "10", "127.0.0.1")
                .redirectErrorStream(true).start();
        TLProcessRegistry.register(owner, p2);
        TLProcessRegistry.unregister(owner, p2);
        check("unregister 后 killByThread 不再命中", TLProcessRegistry.killByThread(owner) == 0);
        check("unregister 不杀进程本身", p2.isAlive());
        p2.destroyForcibly();

        check("null 参数安全", TLProcessRegistry.killByThread(null) == 0);
        TLProcessRegistry.register(null, null);
        TLProcessRegistry.unregister(null, null);

        System.out.println("[TLProcessRegistrySelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static boolean waitDead(Process p, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (!p.isAlive()) return true;
            Thread.sleep(50);
        }
        return !p.isAlive();
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
