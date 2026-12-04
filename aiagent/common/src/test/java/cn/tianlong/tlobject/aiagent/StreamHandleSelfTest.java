package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.concurrent.CountDownLatch;

/**
 * StreamHandle 终态自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P2）：complete/fail 的 check-then-set 非原子，
 * 并发时 done/error 可同时写入，await 误判失败。现用 AtomicBoolean CAS 只允许一个胜者。
 *
 * <p>失败退出码 1。
 */
public class StreamHandleSelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        TLAiAgent owner = new TLAiAgent("streamHandleTest") {
            @Override public void putLog(String content, LogLevel logLevel) { }
            @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        };

        StreamHandle done = new StreamHandle(owner, "s1", "r1", null);
        done.complete(owner.createMsg().setParam("marker", "done"));
        done.fail("late-fail");
        TLMsg r1 = done.await();
        check("complete 先到：await 返回 done（迟到 fail 不改写）",
                r1 != null && r1.parseBoolean(RESULT, false)
                        && "done".equals(r1.getStringParam("marker", "")));

        StreamHandle failed = new StreamHandle(owner, "s2", "r2", null);
        failed.fail("boom");
        failed.complete(owner.createMsg().setParam("marker", "late-done"));
        TLMsg r2 = failed.await();
        check("fail 先到：await 返回失败（迟到 complete 不改写）",
                r2 != null && !r2.parseBoolean(RESULT, true)
                        && r2.getStringParam(AI_P_RESPONSE, "").contains("流式中断: boom"));

        // 并发竞争：结果必须是 done 或 fail 之一，不能为空/混杂
        int bad = 0;
        for (int i = 0; i < 500; i++) {
            StreamHandle h = new StreamHandle(owner, "s" + i, "r" + i, null);
            CountDownLatch start = new CountDownLatch(1);
            Thread t1 = new Thread(() -> {
                try { start.await(); } catch (InterruptedException ignored) { }
                h.complete(owner.createMsg().setParam("marker", "done"));
            });
            Thread t2 = new Thread(() -> {
                try { start.await(); } catch (InterruptedException ignored) { }
                h.fail("boom");
            });
            t1.start(); t2.start(); start.countDown();
            t1.join(); t2.join();
            TLMsg r = h.await();
            boolean okDone = r != null && r.parseBoolean(RESULT, false)
                    && "done".equals(r.getStringParam("marker", ""));
            boolean okFail = r != null && !r.parseBoolean(RESULT, true)
                    && r.getStringParam(AI_P_RESPONSE, "").contains("流式中断: boom");
            if (!okDone && !okFail) bad++;
        }
        check("并发 complete/fail：终态总是一致（异常次数 " + bad + "）", bad == 0);

        System.out.println("[StreamHandleSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
