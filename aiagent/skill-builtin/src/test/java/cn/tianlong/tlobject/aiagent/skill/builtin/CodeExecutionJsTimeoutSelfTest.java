package cn.tianlong.tlobject.aiagent.skill.builtin;

import java.util.concurrent.TimeoutException;

/**
 * JS 执行超时自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P1-25）：JS 分支同步 engine.eval，while(true) 永久占线程。
 * 现独立 daemon 线程 + Future.get(timeout)，超时取消并返回。
 *
 * <p>失败退出码 1。
 */
public class CodeExecutionJsTimeoutSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        long t0 = System.currentTimeMillis();
        boolean timedOut = false;
        try {
            TLCodeExecutionSkill.evalWithTimeout(() -> {
                Thread.sleep(5000);
                return "never";
            }, 1);
        } catch (TimeoutException e) {
            timedOut = true;
        }
        long elapsed = System.currentTimeMillis() - t0;
        check("while/sleep 超时抛 TimeoutException", timedOut);
        check("超时在 ~1s 返回（未等满 5s，耗时 " + elapsed + "ms）", elapsed < 3000);

        check("快速任务正常返回", "ok".equals(
                TLCodeExecutionSkill.evalWithTimeout(() -> "ok", 5)));

        // 并发上限：两个执行占满槽位时，第三个直接拒绝（不无限创建 daemon 线程）
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(2);
        Thread t1 = new Thread(() -> {
            try {
                TLCodeExecutionSkill.evalWithTimeout(() -> {
                    started.countDown();
                    Thread.sleep(5000);
                    return "x";
                }, 1);
            } catch (Exception ignored) { }
        });
        Thread t2 = new Thread(() -> {
            try {
                TLCodeExecutionSkill.evalWithTimeout(() -> {
                    started.countDown();
                    Thread.sleep(5000);
                    return "x";
                }, 1);
            } catch (Exception ignored) { }
        });
        t1.start(); t2.start();
        check("两个 JS 执行已占满槽位", started.await(2, java.util.concurrent.TimeUnit.SECONDS));
        boolean rejected = false;
        try {
            TLCodeExecutionSkill.evalWithTimeout(() -> "x", 5);
        } catch (IllegalStateException e) {
            rejected = e.getMessage() != null && e.getMessage().contains("并发");
        }
        check("超过并发上限被拒绝", rejected);
        t1.join(4000); t2.join(4000);

        System.out.println("[CodeExecutionJsTimeoutSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
