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
        volatile java.util.List<String> turnFiles = null;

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
            TLMsg r = createMsg().setParam(RESULT, true)
                    .setParam(AI_P_SKILLOUTPUT, "ok#" + n);
            if (turnFiles != null) r.setParam(AI_P_TURN_FILES, turnFiles);
            return r;
        }
    }

    public static void main(String[] args) throws Exception {
        testStoreUnit();
        testReplayAndScope();
        testReadOnlyAndFailure();
        testInProgressConflict();
        testCanonicalCollisionsAndSeq();
        testStoreGenerationAndTombstone();
        testExecuteToolsScopeForwarding();
        System.out.println("[ToolIdempotencySelfTest] pass=" + passed + " fail=" + failed);
        if (failed > 0) System.exit(1);
    }

    static void testStoreUnit() {
        TLMemoryIdempotencyStore st = new TLMemoryIdempotencyStore(64);
        TLToolIdempotencyStore.BeginResult b1 = st.begin("k1", "tool", 60000);
        check("1 首次 begin=NEW（带代次 token）", b1.status == TLToolIdempotencyStore.BeginStatus.NEW
                && b1.token != null && !b1.token.isEmpty());
        TLToolIdempotencyStore.BeginResult b2 = st.begin("k1", "tool", 60000);
        check("2 RUNNING 时再 begin=IN_PROGRESS",
                b2.status == TLToolIdempotencyStore.BeginStatus.IN_PROGRESS);
        st.complete("k1", b1.token, null, "cached-output");
        TLToolIdempotencyStore.BeginResult b3 = st.begin("k1", "tool", 60000);
        check("3 complete 后 begin=REPLAY 且带结果",
                b3.status == TLToolIdempotencyStore.BeginStatus.REPLAY
                        && "cached-output".equals(b3.output));
        TLToolIdempotencyStore.BeginResult bf = st.begin("k1f", "tool", 60000);
        st.fail("k1f", bf.token);
        check("4 fail 删除占位允许重试",
                st.begin("k1f", "tool", 60000).status == TLToolIdempotencyStore.BeginStatus.NEW);
        // TTL 过期
        TLMemoryIdempotencyStore st2 = new TLMemoryIdempotencyStore(64);
        TLToolIdempotencyStore.BeginResult b2t = st2.begin("k2", "tool", 1000);
        st2.complete("k2", b2t.token, null, "v");
        // 手动改 expireAt 过去（包内私有 Entry 通过反射太重，改用 maxEntries=16 + sleep 不现实）→ 用反射
        try {
            Field ef = TLMemoryIdempotencyStore.class.getDeclaredField("entries");
            ef.setAccessible(true);
            Map<String, Object> entries = (Map<String, Object>) ef.get(st2);
            Object ent = entries.get("k2");
            Field xf = ent.getClass().getDeclaredField("expireAt");
            xf.setAccessible(true);
            xf.setLong(ent, System.currentTimeMillis() - 120_000);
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

    /** 2026-12-29 审计：canonical 碰撞 / 调用序号区分合法重复调用 / 结构化结果重放 */
    static void testCanonicalCollisionsAndSeq() throws Exception {
        TLToolExecutor ex = newExecutor(true);
        CountingSkill skill = new CountingSkill();
        ToolPolicySpec writePolicy = ToolPolicySpec.of(ToolPolicySpec.RISK_WRITE, List.of("path"), null);
        String scope = "wf:canon:n1";
        int before = skill.calls.get();
        run(ex, skill, writePolicy, "my_writer", args("a", "x,b=y"), scope);
        run(ex, skill, writePolicy, "my_writer", args("a", "x", "b", "y"), scope);
        check("20 {\"a\":\"x,b=y\"} 与 {\"a\":\"x\",\"b\":\"y\"} 不碰撞", skill.calls.get() == before + 2);
        before = skill.calls.get();
        run(ex, skill, writePolicy, "my_writer", args("k", java.util.List.of("a,b")), scope);
        run(ex, skill, writePolicy, "my_writer", args("k", java.util.List.of("a", "b")), scope);
        check("21 [\"a,b\"] 与 [\"a\",\"b\"] 不碰撞", skill.calls.get() == before + 2);
        before = skill.calls.get();
        run(ex, skill, writePolicy, "my_writer", args("k", null), scope);
        run(ex, skill, writePolicy, "my_writer", args("k", "null"), scope);
        check("22 null 与 \"null\" 不碰撞", skill.calls.get() == before + 2);
        before = skill.calls.get();
        run(ex, skill, writePolicy, "my_writer", args("k", 1), scope);
        run(ex, skill, writePolicy, "my_writer", args("k", "1"), scope);
        check("23 数字 1 与字符串 \"1\" 不碰撞", skill.calls.get() == before + 2);

        // 调用序号：同 scope 同参不同序号各执行一次；同序号重放
        TLToolExecutor ex2 = newExecutor(true);
        CountingSkill sk2 = new CountingSkill();
        Res s1a = run(ex2, sk2, writePolicy, "my_writer", args("path", "same.txt"), "wf:s1:n1", "1:0");
        Res s1b = run(ex2, sk2, writePolicy, "my_writer", args("path", "same.txt"), "wf:s1:n1", "1:0");
        Res s1c = run(ex2, sk2, writePolicy, "my_writer", args("path", "same.txt"), "wf:s1:n1", "2:0");
        check("24 调用序号区分同参合法重复调用（同序号重放、不同序号执行）",
                sk2.calls.get() == 2 && s1a.output.equals(s1b.output) && !s1c.output.equals(s1a.output));

        // 结构化结果重放：files 不丢（旧实现只缓存 output 文本）
        TLToolExecutor ex3 = newExecutor(true);
        CountingSkill sk3 = new CountingSkill();
        sk3.turnFiles = java.util.List.of("out/a.txt");
        Res f1 = run(ex3, sk3, writePolicy, "my_writer", args("path", "f1.txt"), "wf:files:n1", "1:0");
        Res f2 = run(ex3, sk3, writePolicy, "my_writer", args("path", "f1.txt"), "wf:files:n1", "1:0");
        check("25 幂等重放保留结构化结果（files）",
                sk3.calls.get() == 1 && f1.files != null && f2.files != null
                        && f2.files.equals(f1.files) && f2.output.equals(f1.output));
    }

    /** 2026-12-29 审计：代次 token / 墓碑迟到成功 / LRU 不淘汰 RUNNING */
    static void testStoreGenerationAndTombstone() throws Exception {
        TLMemoryIdempotencyStore st = new TLMemoryIdempotencyStore(64);
        // H-4：RUNNING 占位不再按 TTL 清；仅僵死远超 10 倍 TTL 才淘汰（这里用短 TTL 构造僵死）
        TLToolIdempotencyStore.BeginResult t1 = st.begin("g", "tool", 1000);
        expireEntry(st, "g");
        TLToolIdempotencyStore.BeginResult t2 = st.begin("g", "tool", 60000);
        check("26 过期后新执行 NEW 且代次 token 不同",
                t2.status == TLToolIdempotencyStore.BeginStatus.NEW
                        && t1.token != null && t2.token != null && !t1.token.equals(t2.token));
        check("27 旧代次 complete 不生效", !st.complete("g", t1.token, null, "old"));
        check("28 新执行仍 RUNNING（旧 complete 未覆盖）",
                st.begin("g", "tool", 60000).status == TLToolIdempotencyStore.BeginStatus.IN_PROGRESS);
        check("29 新代次 complete 生效", st.complete("g", t2.token, null, "new"));
        TLToolIdempotencyStore.BeginResult rp = st.begin("g", "tool", 60000);
        check("30 重放返回新结果", rp.status == TLToolIdempotencyStore.BeginStatus.REPLAY
                && "new".equals(rp.output));

        TLToolIdempotencyStore.BeginResult x1 = st.begin("h", "tool", 1000);
        expireEntry(st, "h");
        TLToolIdempotencyStore.BeginResult x2 = st.begin("h", "tool", 60000);
        check("31 旧代次 fail 不删除新执行占位",
                !st.fail("h", x1.token)
                        && st.begin("h", "tool", 60000).status == TLToolIdempotencyStore.BeginStatus.IN_PROGRESS);
        // 失败墓碑：超时兜底先 fail，真实 worker 迟到成功仍可恢复 DONE；新执行开始后旧 token 失效
        TLToolIdempotencyStore.BeginResult lt = st.begin("late", "tool", 60000);
        st.fail("late", lt.token);
        check("32 迟到成功可经墓碑恢复 DONE",
                st.complete("late", lt.token, null, "late-ok"));
        TLToolIdempotencyStore.BeginResult lateRp = st.begin("late", "tool", 60000);
        check("33 墓碑恢复后重放返回迟到结果",
                lateRp.status == TLToolIdempotencyStore.BeginStatus.REPLAY && "late-ok".equals(lateRp.output));
        TLToolIdempotencyStore.BeginResult nt = st.begin("tomb2", "tool", 60000);
        st.fail("tomb2", nt.token);
        TLToolIdempotencyStore.BeginResult nt2 = st.begin("tomb2", "tool", 60000);
        check("34 新执行开始后旧代次迟到 complete 被拒绝",
                !st.complete("tomb2", nt.token, null, "stale")
                        && st.begin("tomb2", "tool", 60000).status == TLToolIdempotencyStore.BeginStatus.IN_PROGRESS
                        && nt2.status == TLToolIdempotencyStore.BeginStatus.NEW);

        // H-4：活动 RUNNING 占位即使超过 TTL 也不被清除（防长任务占位被清后重复执行）
        TLToolIdempotencyStore.BeginResult live = st.begin("liveRun", "tool", 1000);
        expireEntry(st, "liveRun");   // 仅过期 120s（ttl=1s 的 10 倍硬上限内）
        // 注：expireEntry 固定 -120s，超过 ttl=1s*10 会被当成僵死清理；另用 60s TTL 才在硬上限内
        TLToolIdempotencyStore.BeginResult live2 = st.begin("liveRun2", "tool", 60000);
        expireEntry(st, "liveRun2");
        check("H-4 RUNNING 占位 TTL 过期但未僵死（<10×TTL）不被清除",
                st.begin("liveRun2", "tool", 60000).status == TLToolIdempotencyStore.BeginStatus.IN_PROGRESS);
        check("H-4 僵死 RUNNING（>10×TTL）允许接管 NEW",
                st.begin("liveRun", "tool", 1000).status == TLToolIdempotencyStore.BeginStatus.NEW);
        // LRU 淘汰跳过 RUNNING
        TLMemoryIdempotencyStore small = new TLMemoryIdempotencyStore(16);
        TLToolIdempotencyStore.BeginResult running = small.begin("running", "tool", 3600000);
        for (int i = 0; i < 40; i++) {
            TLToolIdempotencyStore.BeginResult b = small.begin("done" + i, "tool", 3600000);
            small.complete("done" + i, b.token, null, "v" + i);
        }
        check("35 LRU 不淘汰 RUNNING 占位",
                small.begin("running", "tool", 3600000).status == TLToolIdempotencyStore.BeginStatus.IN_PROGRESS);
    }

    /** 2026-12-29 高优审计 H1：经 executeTools 完整入口验证 scope 透传（旧测试反射直达 doToolExec 掩盖了断线） */
    static void testExecuteToolsScopeForwarding() throws Exception {
        TLToolExecutor ex = newExecutor(true);
        CountingSkill skill = new CountingSkill();
        ToolPolicySpec writePolicy = ToolPolicySpec.of(ToolPolicySpec.RISK_WRITE, List.of("path"), null);
        Map<String, Object> a = args("path", "e2e.txt", "content", "v");
        Res r1 = runViaExecuteTools(ex, skill, writePolicy, "my_writer", a, "wf:e2e:n1", "1");
        Res r2 = runViaExecuteTools(ex, skill, writePolicy, "my_writer", a, "wf:e2e:n1", "1");
        check("36 executeTools 入口透传 idempotencyScope：第二次重放不重复执行",
                skill.calls.get() == 1 && r1.output.equals(r2.output) && !r1.failed && !r2.failed);

        // 同批两个相同参数调用（idx 不同）各自执行
        CountingSkill sk2 = new CountingSkill();
        Res[] batch = runBatchViaExecuteTools(ex, sk2, writePolicy, "my_writer",
                args("path", "batch.txt"), "wf:e2e:n2", "1", 2);
        check("37 同批两个相同参数调用（不同 idx）各自执行",
                sk2.calls.get() == 2 && !batch[0].output.equals(batch[1].output));

        // 无 scope 的普通轮走 executeTools 不启用幂等
        CountingSkill sk3 = new CountingSkill();
        runViaExecuteTools(ex, sk3, writePolicy, "my_writer", args("path", "plain.txt"), null, null);
        runViaExecuteTools(ex, sk3, writePolicy, "my_writer", args("path", "plain.txt"), null, null);
        check("38 executeTools 无 scope 不启用幂等（两次都执行）", sk3.calls.get() == 2);
    }

    static void expireEntry(TLMemoryIdempotencyStore st, String key) throws Exception {
        Field ef = TLMemoryIdempotencyStore.class.getDeclaredField("entries");
        ef.setAccessible(true);
        Map<String, Object> entries = (Map<String, Object>) ef.get(st);
        Object ent = entries.get(key);
        Field xf = ent.getClass().getDeclaredField("expireAt");
        xf.setAccessible(true);
        xf.setLong(ent, System.currentTimeMillis() - 120_000);
    }

    // ======================== helpers ========================

    static class Res {
        boolean failed;
        String output = "";
        java.util.List<String> files;
    }

    static TLToolExecutor newExecutor(boolean enabled) {
        TLToolExecutor ex = new TLToolExecutor("idemSelfTest") {
            @Override public void putLog(String content, LogLevel logLevel) { }
            @Override public void putLog(String content, LogLevel logLevel, String tag) { }
            @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
            // 无工厂的单测环境：ThreadTask 经 getMsg 回调 _toolExecInternal，直接路由到 doToolExec
            // （与生产消息分发等价，仍经过 executeTools 的完整 _toolExecInternal 消息构造）
            @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
                if (msg != null && "_toolExecInternal".equals(msg.getAction())) {
                    try {
                        Method m = TLToolExecutor.class.getDeclaredMethod(
                                "doToolExec", Object.class, TLMsg.class);
                        m.setAccessible(true);
                        return (TLMsg) m.invoke(this, fromWho, msg);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
                return super.getMsg(fromWho, msg);
            }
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
        return run(ex, skill, policy, functionName, args, idemScope, null);
    }

    @SuppressWarnings("unchecked")
    static Res run(TLToolExecutor ex, CountingSkill skill, ToolPolicySpec policy,
                   String functionName, Map<String, Object> args, String idemScope,
                   String idemSeq) throws Exception {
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
        if (idemSeq != null) execMsg.setSystemParam(AI_P_IDEMPOTENCY_SEQ, idemSeq);
        Method doExec = TLToolExecutor.class.getDeclaredMethod("doToolExec", Object.class, TLMsg.class);
        doExec.setAccessible(true);
        doExec.invoke(ex, null, execMsg);

        Res r = new Res();
        Map<?, ?> results = (Map<?, ?>) getField(state, "results");
        TLToolExecutor.ToolResult tr = (TLToolExecutor.ToolResult) results.get(0);
        r.output = tr == null ? "" : (tr.output == null ? "" : tr.output);
        r.files = tr != null ? tr.files : null;
        r.failed = tr != null && ("error".equals(tr.state) || "error".equals(tr.finalStatus));
        return r;
    }

    /** 走 executeTools 完整入口（含 _toolExecInternal 消息构造/scope 透传），不绕过接线 */
    @SuppressWarnings("unchecked")
    static Res[] runBatchViaExecuteTools(TLToolExecutor ex, CountingSkill skill, ToolPolicySpec policy,
                                         String functionName, Map<String, Object> args,
                                         String idemScope, String idemSeq, int count) throws Exception {
        java.util.List<TLToolExecutor.ToolTask> tasks = new java.util.ArrayList<>();
        for (int i = 0; i < count; i++) {
            TLToolExecutor.ToolTask t = new TLToolExecutor.ToolTask(
                    "call" + i, skill, SKILL_EXECUTE, new LinkedHashMap<>(args));
            t.functionName = functionName;
            t.policy = policy;
            tasks.add(t);
        }
        TLMsg msg = new TLMsg().setAction(TODOOLEXECUTE)
                .setParam("tasks", tasks)
                .setSystemParam("executionId", "exec-" + System.nanoTime())
                .setSystemParam(AI_P_SESSIONID, "sess1")
                .setSystemParam("userId", "alice")
                .setSystemParam("rootSessionId", "sess1")
                .setSystemParam(AI_P_ROUNDID, "round1");
        if (idemScope != null) msg.setSystemParam(AI_P_IDEMPOTENCY_SCOPE, idemScope);
        if (idemSeq != null) msg.setSystemParam(AI_P_IDEMPOTENCY_SEQ, idemSeq);
        Method exec = TLToolExecutor.class.getDeclaredMethod("executeTools", Object.class, TLMsg.class);
        exec.setAccessible(true);
        TLMsg resp = (TLMsg) exec.invoke(ex, null, msg);
        Object raw = resp != null ? resp.getParam("results") : null;
        java.util.List<TLToolExecutor.ToolResult> results =
                raw instanceof java.util.List ? (java.util.List<TLToolExecutor.ToolResult>) raw : new java.util.ArrayList<>();
        Res[] out = new Res[count];
        for (int i = 0; i < count; i++) {
            Res r = new Res();
            TLToolExecutor.ToolResult tr = i < results.size() ? results.get(i) : null;
            r.output = tr == null ? "" : (tr.output == null ? "" : tr.output);
            r.files = tr != null ? tr.files : null;
            r.failed = tr != null && ("error".equals(tr.state) || "error".equals(tr.finalStatus));
            out[i] = r;
        }
        return out;
    }

    static Res runViaExecuteTools(TLToolExecutor ex, CountingSkill skill, ToolPolicySpec policy,
                                  String functionName, Map<String, Object> args,
                                  String idemScope, String idemSeq) throws Exception {
        return runBatchViaExecuteTools(ex, skill, policy, functionName, args, idemScope, idemSeq, 1)[0];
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
