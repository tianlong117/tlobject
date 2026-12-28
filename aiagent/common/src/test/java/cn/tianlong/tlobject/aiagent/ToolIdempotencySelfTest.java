package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.aiagent.policy.TLMemoryIdempotencyStore;
import cn.tianlong.tlobject.aiagent.policy.TLToolIdempotencyStore;
import cn.tianlong.tlobject.aiagent.policy.ToolPolicySpec;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 工具副作用幂等自测（2026-12-28，runnable main，无 JUnit）。
 *
 * <p>覆盖 TLToolIdempotencyStore + TLToolExecutor 集成：
 * ① 同 scope + function + args 第一次执行、第二次 REPLAY（副作用计数保持 1）；
 * ② 不同 args / 不同 scope 各执行一次；
 * ③ 只读动作（file_operation operation=read）不参与幂等；
 * ④ 失败不缓存（f ail 占位后允许重试，成功后重放）；
 * ⑤ 同 key 并发：第二次 IN_PROGRESS 拒绝重复执行；
 * ⑥ 无 idempotencyScope（普通聊天轮）不启用；关闭开关不启用。
 */
public class ToolIdempotencySelfTest implements TLAiAgentParamString {

    static int passed = 0, failed = 0;

    static class CountingSkill extends TLBaseModule {
        final AtomicInteger calls = new AtomicInteger();
        volatile boolean failFirst = false;
        volatile CountDownLatch entered = null;
        volatile CountDownLatch release = null;

        CountingSkill() { super("idemStubSkill"); }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            int n = calls.incrementAndGet();
            CountDownLatch e = entered;
            if (e != null) {
                e.countDown();
                try { release.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            }
            if (failFirst && n == 1) {
                return createMsg().setParam(RESULT, false).setParam(AI_P_SKILLOUTPUT, "first failed");
            }
            return createMsg().setParam(RESULT, true)
                    .setParam(AI_P_SKILLOUTPUT, "ok#" + n);
        }
    }

    public static void main(String[] args) throws Exception {
        testStoreUnit();
        testReplayAndScope();
        testReadOnlyAndFailure();
        testInProgressConflict();
        System.out.println("[ToolIdempotencySelfTest] pass=" + passed + " fail=" + failed);
        if (failed > 0) System.exit(1);
    }

    static void testStoreUnit() {
        TLMemoryIdempotencyStore st = new TLMemoryIdempotencyStore(64);
        TLToolIdempotencyStore.BeginResult b1 = st.begin("k1", "tool", 60000);
        check("1 首次 begin=NEW", b1.status == TLToolIdempotencyStore.BeginStatus.NEW);
        TLToolIdempotencyStore.BeginResult b2 = st.begin("k1", "tool", 60000);
        check("2 RUNNING 时再 begin=IN_PROGRESS",
                b2.status == TLToolIdempotencyStore.BeginStatus.IN_PROGRESS);
        st.complete("k1", "cached-output");
        TLToolIdempotencyStore.BeginResult b3 = st.begin("k1", "tool", 60000);
        check("3 complete 后 begin=REPLAY 且带结果",
                b3.status == TLToolIdempotencyStore.BeginStatus.REPLAY
                        && "cached-output".equals(b3.output));
        st.fail("k1");
        check("4 fail 删除占位允许重试",
                st.begin("k1", "tool", 60000).status == TLToolIdempotencyStore.BeginStatus.NEW);
        // TTL 过期
        TLMemoryIdempotencyStore st2 = new TLMemoryIdempotencyStore(64);
        st2.begin("k2", "tool", 1000);
        st2.complete("k2", "v");
        // 手动改 expireAt 过去（包内私有 Entry 通过反射太重，改用 maxEntries=16 + sleep 不现实）→ 用反射
        try {
            Field ef = TLMemoryIdempotencyStore.class.getDeclaredField("entries");
            ef.setAccessible(true);
            Map<String, Object> entries = (Map<String, Object>) ef.get(st2);
            Object ent = entries.get("k2");
            Field xf = ent.getClass().getDeclaredField("expireAt");
            xf.setAccessible(true);
            xf.setLong(ent, System.currentTimeMillis() - 10);
            check("5 TTL 过期后 begin=NEW", st2.begin("k2", "tool", 60000).status
                    == TLToolIdempotencyStore.BeginStatus.NEW);
        } catch (Exception e) {
            check("5 TTL 过期后 begin=NEW", false);
        }
    }

    static void testReplayAndScope() throws Exception {
        TLToolExecutor ex = newExecutor(true);
        CountingSkill skill = new CountingSkill();
        ToolPolicySpec writePolicy = ToolPolicySpec.of(ToolPolicySpec.RISK_WRITE, List.of("path"), null);

        Res r1 = run(ex, skill, writePolicy, "my_writer", args("path", "a.txt", "content", "hi"), "wf:run1:nodeA");
        Res r2 = run(ex, skill, writePolicy, "my_writer", args("path", "a.txt", "content", "hi"), "wf:run1:nodeA");
        check("6 首次执行", r1.output.equals("ok#1") && skill.calls.get() == 1);
        check("7 同 scope+function+args 第二次幂等重放（不重复执行）",
                r2.output.equals("ok#1") && skill.calls.get() == 1 && !r2.failed);

        Res r3 = run(ex, skill, writePolicy, "my_writer", args("path", "b.txt", "content", "hi"), "wf:run1:nodeA");
        check("8 不同 args 正常执行", r3.output.equals("ok#2") && skill.calls.get() == 2);

        Res r4 = run(ex, skill, writePolicy, "my_writer", args("path", "a.txt", "content", "hi"), "wf:run1:nodeB");
        check("9 不同 scope（另一节点）正常执行", r4.output.equals("ok#3") && skill.calls.get() == 3);

        // 参数 Map 键序不同仍命中同一 key
        Map<String, Object> reordered = new LinkedHashMap<>();
        reordered.put("content", "hi");
        reordered.put("path", "a.txt");
        Res r5 = run(ex, skill, writePolicy, "my_writer", reordered, "wf:run1:nodeA");
        check("10 参数键序不同仍命中幂等（canonical hash）",
                r5.output.equals("ok#1") && skill.calls.get() == 3);

        // 无 scope（普通聊天轮）不启用
        Res r6 = run(ex, skill, writePolicy, "my_writer", args("path", "a.txt", "content", "hi"), null);
        Res r7 = run(ex, skill, writePolicy, "my_writer", args("path", "a.txt", "content", "hi"), null);
        check("11 无 idempotencyScope 不启用幂等（两次都执行）",
                skill.calls.get() == 5 && !r6.output.equals(r7.output));

        // 关闭开关：即使有 scope 也不启用
        TLToolExecutor off = newExecutor(false);
        CountingSkill sk2 = new CountingSkill();
        run(off, sk2, writePolicy, "my_writer", args("path", "a.txt"), "wf:run1:nodeA");
        run(off, sk2, writePolicy, "my_writer", args("path", "a.txt"), "wf:run1:nodeA");
        check("12 开关关闭不启用幂等", sk2.calls.get() == 2);
    }

    static void testReadOnlyAndFailure() throws Exception {
        TLToolExecutor ex = newExecutor(true);
        CountingSkill skill = new CountingSkill();
        ToolPolicySpec writePolicy = ToolPolicySpec.of(ToolPolicySpec.RISK_WRITE, List.of("path"), null);

        // 只读动作不参与幂等
        Map<String, Object> readArgs = args("operation", "read", "path", "x.txt");
        run(ex, skill, writePolicy, "file_operation", readArgs, "wf:run2:n1");
        run(ex, skill, writePolicy, "file_operation", readArgs, "wf:run2:n1");
        check("13 只读动作（file_operation read）不走幂等", skill.calls.get() == 2);

        // 写动作走幂等
        Map<String, Object> writeArgs = args("operation", "write", "path", "x.txt", "content", "c");
        run(ex, skill, writePolicy, "file_operation", writeArgs, "wf:run2:n1");
        run(ex, skill, writePolicy, "file_operation", writeArgs, "wf:run2:n1");
        check("14 写动作（file_operation write）命中幂等",
                skill.calls.get() == 3);

        // 失败不缓存：第一次失败 → 占位删除 → 第二次重跑成功 → 第三次重放
        CountingSkill failing = new CountingSkill();
        failing.failFirst = true;
        Map<String, Object> a = args("path", "f.txt", "content", "v");
        Res f1 = run(ex, failing, writePolicy, "my_writer", a, "wf:run3:n1");
        Res f2 = run(ex, failing, writePolicy, "my_writer", a, "wf:run3:n1");
        Res f3 = run(ex, failing, writePolicy, "my_writer", a, "wf:run3:n1");
        check("15 失败不缓存，重试成功后可重放",
                f1.failed && !f2.failed && skill != null && failing.calls.get() == 2
                        && f3.output.equals(f2.output));
    }

    static void testInProgressConflict() throws Exception {
        TLToolExecutor ex = newExecutor(true);
        CountingSkill skill = new CountingSkill();
        skill.entered = new CountDownLatch(1);
        skill.release = new CountDownLatch(1);
        ToolPolicySpec writePolicy = ToolPolicySpec.of(ToolPolicySpec.RISK_WRITE, null, null);
        Map<String, Object> a = args("key", "v");

        final Res[] first = new Res[1];
        Thread t = new Thread(() -> {
            try { first[0] = run(ex, skill, writePolicy, "my_writer", a, "wf:run4:n1"); }
            catch (Exception ignored) { }
        }, "idem-first");
        t.start();
        check("16 首个执行已进入工具", skill.entered.await(2, TimeUnit.SECONDS));
        Res dup = run(ex, skill, writePolicy, "my_writer", a, "wf:run4:n1");
        check("17 同 key 正在执行 → IN_PROGRESS 冲突拒绝重复执行",
                dup.output != null && dup.output.contains("重复调用") && skill.calls.get() == 1);
        skill.release.countDown();
        t.join(3000);
        check("18 首个执行成功收口", first[0] != null && first[0].output.equals("ok#1"));
        Res replay = run(ex, skill, writePolicy, "my_writer", a, "wf:run4:n1");
        check("19 完成后重放缓存结果", replay.output.equals("ok#1") && skill.calls.get() == 1);
    }

    // ======================== helpers ========================

    static class Res {
        boolean failed;
        String output = "";
    }

    static TLToolExecutor newExecutor(boolean enabled) {
        TLToolExecutor ex = new TLToolExecutor("idemSelfTest") {
            @Override public void putLog(String content, LogLevel logLevel) { }
            @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
        };
        try {
            Field f = TLToolExecutor.class.getDeclaredField("idempotencyEnabled");
            f.setAccessible(true);
            f.setBoolean(ex, enabled);
        } catch (Exception ignored) { }
        return ex;
    }

    @SuppressWarnings("unchecked")
    static Res run(TLToolExecutor ex, CountingSkill skill, ToolPolicySpec policy,
                   String functionName, Map<String, Object> args, String idemScope) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        Class<?> esCls = Class.forName("cn.tianlong.tlobject.aiagent.TLToolExecutor$ExecutionState");
        Constructor<?> ctor = esCls.getDeclaredConstructor(String.class, String.class, CountDownLatch.class);
        ctor.setAccessible(true);
        String execId = "exec-" + System.nanoTime();
        Object state = ctor.newInstance(execId, "sess1", latch);
        Field totalF = esCls.getDeclaredField("total");
        totalF.setAccessible(true);
        totalF.setInt(state, 1);
        Field statesF = TLToolExecutor.class.getDeclaredField("states");
        statesF.setAccessible(true);
        Map<String, Object> states = (Map<String, Object>) statesF.get(ex);
        states.put(execId, state);

        TLToolExecutor.ToolTask task = new TLToolExecutor.ToolTask(
                "call1", skill, SKILL_EXECUTE, new LinkedHashMap<>(args));
        task.functionName = functionName;
        task.policy = policy;
        TLMsg execMsg = new TLMsg()
                .setParam("_task", task)
                .setParam("_idx", 0)
                .setSystemParam("executionId", execId)
                .setSystemParam(AI_P_SESSIONID, "sess1")
                .setSystemParam("userId", "alice")
                .setSystemParam("rootSessionId", "sess1")
                .setSystemParam(AI_P_ROUNDID, "round1");
        if (idemScope != null) execMsg.setSystemParam(AI_P_IDEMPOTENCY_SCOPE, idemScope);
        Method doExec = TLToolExecutor.class.getDeclaredMethod("doToolExec", Object.class, TLMsg.class);
        doExec.setAccessible(true);
        doExec.invoke(ex, null, execMsg);

        Res r = new Res();
        Map<?, ?> results = (Map<?, ?>) getField(state, "results");
        TLToolExecutor.ToolResult tr = (TLToolExecutor.ToolResult) results.get(0);
        r.output = tr == null ? "" : (tr.output == null ? "" : tr.output);
        r.failed = tr != null && ("error".equals(tr.state) || "error".equals(tr.finalStatus));
        return r;
    }

    static Map<String, Object> args(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    static Object getField(Object o, String name) throws Exception {
        for (Class<?> c = o.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException ignored) { }
        }
        throw new NoSuchFieldException(name);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) passed++; else failed++;
    }
}
