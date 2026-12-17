package cn.tianlong.tlobject.aiagent.skill.builtin;

import java.lang.reflect.Field;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * JS 执行被 /stop 中断时的泄漏记账自测（kimi 1217 核实修复，runnable main）。
 * 中断路径与超时路径同口径：取消 Future 并登记泄漏（不响应中断的 eval 线程仍存活），
 * 避免反复中断绕过泄漏熔断与并发上限。
 */
public class CodeExecutionJsInterruptSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        Field lf = TLCodeExecutionSkill.class.getDeclaredField("jsLeaked");
        lf.setAccessible(true);
        AtomicInteger leaked = (AtomicInteger) lf.get(null);
        int before = leaked.get();

        final CountDownLatch started = new CountDownLatch(1);
        Callable<String> stubborn = () -> {
            started.countDown();
            // 模拟不响应中断的 JS 死循环：吞掉中断继续跑
            while (true) {
                try { Thread.sleep(50); } catch (InterruptedException ignored) { }
            }
        };
        final AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread caller = new Thread(() -> {
            try {
                TLCodeExecutionSkill.evalWithTimeout(stubborn, 30L);
            } catch (Throwable t) {
                thrown.set(t);
            }
        }, "js-interrupt-caller");
        caller.start();
        boolean didStart = started.await(2, TimeUnit.SECONDS);
        Thread.sleep(100);
        caller.interrupt();
        caller.join(3000);

        check("1 中断时 evalWithTimeout 抛出 InterruptedException 并返回调用方",
                didStart && !caller.isAlive() && thrown.get() instanceof InterruptedException);
        check("2 中断路径登记泄漏计数（jsLeaked +1）", leaked.get() == before + 1);

        // 未达熔断上限时仍有剩余槽位可执行正常任务（与超时路径一致的语义）
        String ok = "not-called";
        try {
            ok = TLCodeExecutionSkill.evalWithTimeout(() -> "ok", 5L);
        } catch (Throwable t) {
            ok = "threw:" + t;
        }
        check("3 单次泄漏未达熔断上限时仍可继续执行", "ok".equals(ok));

        System.out.println("[CodeExecutionJsInterruptSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        if (ok) {
            pass++;
            System.out.println("[PASS] " + name);
        } else {
            fail++;
            System.out.println("[FAIL] " + name);
        }
    }
}
