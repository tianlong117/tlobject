package cn.tianlong.tlobject.aiagent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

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
        TLProcessRegistry.register((Thread) null, null);
        TLProcessRegistry.unregister((Thread) null, null);
        TLProcessRegistry.register((String) null, null);
        TLProcessRegistry.unregister((String) null, null);

        // 2026-12-30 审计 P3-3：按会话 scope 登记/强杀（并行工具线程不在 chat worker 线程上）
        Process p3 = new ProcessBuilder("cmd", "/c", "ping", "-n", "10", "127.0.0.1")
                .redirectErrorStream(true).start();
        TLProcessRegistry.register("scope-sess-1", p3);
        check("killByScope 强杀该会话登记的进程",
                TLProcessRegistry.killByScope("scope-sess-1") == 1 && waitDead(p3, 5000));
        Process p4 = new ProcessBuilder("cmd", "/c", "ping", "-n", "10", "127.0.0.1")
                .redirectErrorStream(true).start();
        TLProcessRegistry.register("scope-sess-2", p4);
        TLProcessRegistry.unregister("scope-sess-2", p4);
        check("unregister(scope) 后 killByScope 不再命中",
                TLProcessRegistry.killByScope("scope-sess-2") == 0 && p4.isAlive());
        p4.destroyForcibly();
        check("killByScope null/空安全",
                TLProcessRegistry.killByScope(null) == 0 && TLProcessRegistry.killByScope("") == 0);

        // 2026-12-31 审计 M9：pb.start() → register 之间 killByScope 已扫过该 scope 的竞态
        String raceScope = "scope-race-1";
        long epochBeforeStart = TLProcessRegistry.scopeEpoch(raceScope);
        Process p5 = new ProcessBuilder("cmd", "/c", "ping", "-n", "10", "127.0.0.1")
                .redirectErrorStream(true).start();
        TLProcessRegistry.killByScope(raceScope);   // 模拟 stopChat 在 start 与 register 之间到达
        boolean raceRegistered = TLProcessRegistry.register(raceScope, p5, epochBeforeStart);
        check("代次变化后带代次 register 立即销毁进程（返回 false）",
                !raceRegistered && waitDead(p5, 5000));
        check("该 scope 不残留已登记进程", TLProcessRegistry.killByScope(raceScope) == 0);

        // destroyTree：超时/停止时只杀直接子进程会留下脚本 fork 出去的孤儿。
        // 父进程打印子进程 PID 后长睡，destroyTree 必须把父子一起杀掉。
        String python = findPython();
        if (python == null) {
            System.out.println("[SKIP] 未找到 python，跳过 destroyTree 进程树测试");
        } else {
            Process parent = new ProcessBuilder(python, "-c",
                    "import subprocess,sys,time;"
                            + "c=subprocess.Popen([sys.executable,'-c','import time; time.sleep(60)']);"
                            + "print(c.pid,flush=True);time.sleep(60)")
                    .redirectErrorStream(true).start();
            long childPid = -1;
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(parent.getInputStream(), StandardCharsets.UTF_8))) {
                String line = r.readLine();
                if (line != null) {
                    try { childPid = Long.parseLong(line.trim()); }
                    catch (NumberFormatException ignored) { }
                }
            }
            check("父进程派生出子进程（childPid=" + childPid + "）", childPid > 0);
            TLProcessRegistry.destroyTree(parent);
            check("destroyTree 杀死父进程", waitDead(parent, 5000));
            if (childPid > 0)
                check("destroyTree 连带杀死子进程（不留孤儿）", waitHandleDead(childPid, 5000));
        }

        System.out.println("[TLProcessRegistrySelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static boolean waitHandleDead(long pid, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (!ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) return true;
            Thread.sleep(50);
        }
        return !ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    static String findPython() {
        for (String cmd : new String[]{"python", "python3"}) {
            try {
                Process p = new ProcessBuilder(cmd, "--version").redirectErrorStream(true).start();
                if (p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0)
                    return cmd;
                p.destroyForcibly();
            } catch (Exception ignored) { }
        }
        return null;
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
