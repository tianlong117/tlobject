package cn.tianlong.tlobject.base;

import cn.tianlong.tlobject.modules.LogLevel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static cn.tianlong.tlobject.base.TLParamString.*;

/**
 * 核心分析1217.txt 核实修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：runInit 幂等/失败、addModule/resetModule 判空、addInitMsg 判空、
 * 钩子表并发写与遍历快照、after "*" 钩子返回值语义、addMsgTable 合并/类型兼容、
 * 线程等待方法恢复调用方消息状态、Error 不杀周期调度、若干低危判空/快照/清理。
 */
public class CoreAudit1217SelfTest {
    static int pass = 0, fail = 0;

    static class Harness extends TLBaseModule {
        int initCount = 0;
        boolean initFail = false;
        int pingCount = 0;
        int boomCount = 0;
        final CountDownLatch boomRecovered = new CountDownLatch(1);

        Harness(String name) {
            super(name);
            ifLog = false;
        }

        @Override protected TLBaseModule init() {
            initCount++;
            return initFail ? null : this;
        }

        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            String action = msg.getAction() == null ? "" : msg.getAction();
            switch (action) {
                case "act":
                    return createMsg().setParam("acted", true);
                case "echo":
                    return createMsg().setParam("echo", msg.getParam("n"));
                case "noop":
                    return createMsg();
                case "initPing":
                    pingCount++;
                    return createMsg();
                case "hookEmpty":
                    return createMsg();
                case "hookReplace":
                    return createMsg().setSystemParam(RESULTFORNEXTMSG, true)
                            .setParam("replaced", "yes");
                case "hookStop":
                    return createMsg().setSystemParam(MODULE_DONEXTMSG, false)
                            .setParam("stopped", "yes");
                case "throwAct":
                    throw new RuntimeException("boom-act");
                default:
                    return null;
            }
        }

        public TLMsg boomThenRecover(Object fromWho, TLMsg msg) {
            boomCount++;
            if (boomCount <= 2)
                throw new AssertionError("boom-error");   // Error（非 Exception）
            boomRecovered.countDown();
            return createMsg();
        }

        void selfRegister() {
            modules.put(name, this);
        }

        void runInitAction0() {
            runAction(null, createMsg().setAction(MODULE_INITACTION));
        }

        TLMsg runInitActionMsg() {
            return runAction(null, createMsg().setAction(MODULE_INITACTION));
        }

        TLMsg runActionMsg(TLMsg msg) {
            return runAction(null, msg);
        }
    }

    static class NullReplyHarness extends Harness {
        NullReplyHarness() { super("nullReplyHarness"); }

        @Override public TLMsg putMsg(IObject toWho, TLMsg msg) {
            return null;
        }

        Object obj() { return getObject("x"); }
        Object modInFac() { return getModuleInFactory("x"); }
        Object mod() { return getModule("x"); }
    }

    static class StubPool extends Harness {
        StubPool() { super(DEFAULTTHREADPOOL); }

        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            if (THREADPOOL_EXECUTE.equals(msg.getAction())) {
                TLMsg dmsg = (TLMsg) msg.getParam(THREADPOOL_P_TASKMSG, TLMsg.class);
                IObject toWho = (IObject) msg.getParam(THREADPOOL_P_TASKMODULE, IObject.class);
                TLBaseObject.ThreadTask task = new TLBaseObject.ThreadTask(this, toWho, dmsg, (IObject) fromWho);
                task.start();
                return createMsg().setParam(THREADPOOL_TASK, task);
            }
            return super.checkMsgAction(fromWho, msg);
        }
    }

    static class CaptureSource extends TLBaseModule {
        TLMsg captured;

        CaptureSource() {
            super("captureSource");
            ifLog = false;
        }

        @Override protected TLBaseModule init() { return this; }

        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }

        @Override public TLMsg putMsg(IObject toWho, TLMsg msg) {
            captured = msg;
            return createMsg().setParam("sent", true);
        }
    }

    public static void main(String[] args) throws Exception {
        testAddModuleNullGuards();
        testRunInitIdempotentAndFail();
        testAddInitMsgNullGuard();
        testHookTableConcurrency();
        testAfterStarHookSemantics();
        testAddMsgTableMergeAndTypes();
        testInvokeActionInThreadAndWaitGuards();
        testWaitMethodsRestoreCallerMsg();
        testFixedDelaySurvivesError();
        testLowRiskGuards();
        testFactoryNullReplies();
        testSetFactoryCleanup();
        System.out.println("[CoreAudit1217SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testAddModuleNullGuards() {
        Harness h = new Harness("addModuleHarness");
        boolean threw = false;
        TLMsg r1 = null, r2 = null, r3 = null, r4 = null;
        try {
            r1 = h.runActionMsg(h.createMsg().setAction(ADDMODULE));   // 缺 name + instance
            r2 = h.runActionMsg(h.createMsg().setAction(ADDMODULE)
                    .setParam(MODULENAME, "inst1"));                    // 缺 instance
            r3 = h.runActionMsg(h.createMsg().setAction(ADDMODULE)
                    .setParam(MODULENAME, "inst1").setParam(INSTANCE, "dummyObj"));
            r4 = h.runActionMsg(h.createMsg().setAction(RESETMODULE)
                    .setParam(MODULENAME, "inst1"));                    // reset 缺 instance
        } catch (Throwable t) {
            threw = true;
        }
        check("1 addModule/resetModule 缺参不 NPE（CHM put null），合法调用成功",
                !threw
                        && r1 != null && Boolean.FALSE.equals(r1.getParam(RESULT))
                        && r2 != null && Boolean.FALSE.equals(r2.getParam(RESULT))
                        && r3 != null && Boolean.TRUE.equals(r3.getParam(RESULT))
                        && "dummyObj".equals(h.modules.get("inst1"))
                        && r4 != null && Boolean.FALSE.equals(r4.getParam(RESULT)));
    }

    static void testRunInitIdempotentAndFail() {
        // init() 返回 null：runInit 返回失败且不跑 initMsg
        Harness failH = new Harness("initFailHarness");
        failH.initFail = true;
        failH.selfRegister();
        failH.initMsgTable = new ArrayList<>();
        failH.initMsgTable.add(new TLMsg().setAction("initPing"));
        TLMsg rFail = failH.runInitActionMsg();
        check("2 runInit: init() 失败不执行 initMsg 且返回 RESULT=false",
                rFail != null && Boolean.FALSE.equals(rFail.getParam(RESULT))
                        && failH.initCount == 1 && failH.pingCount == 0);

        // 正常：只初始化一次，重复 runInit 幂等
        Harness h = new Harness("initIdemHarness");
        h.selfRegister();
        h.initMsgTable = new ArrayList<>();
        h.initMsgTable.add(new TLMsg().setAction("initPing"));
        TLMsg r1 = h.runInitActionMsg();
        TLMsg r2 = h.runInitActionMsg();
        check("3 runInit 重复调用幂等：init/initMsg 只执行一次",
                r1 != null && Boolean.TRUE.equals(r1.getParam(RESULT))
                        && r2 != null && Boolean.TRUE.equals(r2.getParam(RESULT))
                        && Boolean.TRUE.equals(r2.getParam("alreadyInitialized"))
                        && h.initCount == 1 && h.pingCount == 1);

        // start() 成功后同样标记已初始化，后续 runInit 不再重复
        Harness started = new Harness("startInitHarness");
        started.initMsgTable = new ArrayList<>();
        started.initMsgTable.add(new TLMsg().setAction("initPing"));
        started.start(null, new HashMap<>());
        TLMsg r3 = started.runInitActionMsg();
        check("4 start() 后 initialized 置位，runInit 不再重复 init",
                started.initialized && started.initCount == 1 && started.pingCount == 1
                        && r3 != null && Boolean.TRUE.equals(r3.getParam("alreadyInitialized")));
    }

    static void testAddInitMsgNullGuard() {
        Harness h = new Harness("addInitMsgHarness");
        boolean threw = false;
        try {
            h.addInitMsg(null);
            h.addInitMsg(new TLMsg());                                  // 缺 msg 参数
            h.addInitMsg(new TLMsg().setParam("msg", "not-a-TLMsg"));  // 类型不对
        } catch (Throwable t) {
            threw = true;
        }
        // 1218 起 initMsgTable 声明处初始化恒非 null：非法调用不写入任何条目
        boolean untouched = h.initMsgTable != null && h.initMsgTable.isEmpty();
        h.addInitMsg(new TLMsg().setParam("msg", new TLMsg().setAction("initPing")));
        check("5 addInitMsg 缺参/类型错不 NPE、不塞 null，合法调用正常加入",
                !threw && untouched && h.initMsgTable != null && h.initMsgTable.size() == 1
                        && "initPing".equals(h.initMsgTable.get(0).getAction()));
    }

    static void testHookTableConcurrency() throws Exception {
        final Harness h = new Harness("hookConcurrencyHarness");
        h.selfRegister();
        final ConcurrentHashMap<String, ArrayList<TLMsg>> table = new ConcurrentHashMap<>();
        int threads = 4, per = 50;
        final int total = threads * per;
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);
        final AtomicInteger readerErrors = new AtomicInteger();
        Thread reader = new Thread(() -> {
            try {
                start.await();
                // 与写线程并发遍历：旧实现下标遍历非线程安全列表可能丢更新/越界
                for (int i = 0; i < total && done.getCount() > 0; i++) {
                    ArrayList<TLMsg> list = table.get("act");
                    if (list != null)
                        h.doMsgList(list, null, null);
                }
            } catch (Throwable t) {
                readerErrors.incrementAndGet();
            }
        });
        reader.start();
        for (int t = 0; t < threads; t++) {
            new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < per; i++)
                        h.addMsg(table, "act", new TLMsg().setAction("noop"), -1);
                } catch (Throwable ignored) {
                } finally {
                    done.countDown();
                }
            }).start();
        }
        start.countDown();
        done.await(5, TimeUnit.SECONDS);
        reader.join(5000);
        ArrayList<TLMsg> list = table.get("act");
        check("6 addMsg 并发写不丢条目，并发 doMsgList 遍历不抛异常",
                list != null && list.size() == total && readerErrors.get() == 0);
    }

    static void testAfterStarHookSemantics() {
        // 通配 after 钩子返回空消息（clearAndForward 模式）→ 保留 action 结果
        Harness h = new Harness("afterStarEmpty");
        Harness hookMod = new Harness("hookMod");
        h.modules.put("hookMod", hookMod);   // 钩子发往独立模块，避免对自身通配钩子递归
        h.afterMsgTable = new ConcurrentHashMap<>();
        ArrayList<TLMsg> star = new ArrayList<>();
        star.add(new TLMsg().setAction("hookEmpty").setDestination("hookMod"));
        h.afterMsgTable.put("*", star);
        TLMsg r1 = h.getMsg(null, h.createMsg().setAction("act"));
        check("7 after '*' 钩子返回空消息不覆盖 action 结果（兼容善后钩子）",
                r1 != null && Boolean.TRUE.equals(r1.getParam("acted")));

        // 通配 after 钩子显式 RESULTFORNEXTMSG=true → 替换 action 结果
        Harness h2 = new Harness("afterStarReplace");
        Harness hookMod2 = new Harness("hookMod");
        h2.modules.put("hookMod", hookMod2);
        h2.afterMsgTable = new ConcurrentHashMap<>();
        ArrayList<TLMsg> star2 = new ArrayList<>();
        star2.add(new TLMsg().setAction("hookReplace").setDestination("hookMod"));
        h2.afterMsgTable.put("*", star2);
        TLMsg r2 = h2.getMsg(null, h2.createMsg().setAction("act"));
        check("8 after '*' 钩子显式 RESULTFORNEXTMSG=true 时可替换 action 结果",
                r2 != null && "yes".equals(r2.getParam("replaced")));

        // 通配 after 钩子叫停（DONEXTMSG=false）→ 立即以其返回值作为结果
        Harness h3 = new Harness("afterStarStop");
        Harness hookMod3 = new Harness("hookMod");
        h3.modules.put("hookMod", hookMod3);
        h3.afterMsgTable = new ConcurrentHashMap<>();
        ArrayList<TLMsg> star3 = new ArrayList<>();
        star3.add(new TLMsg().setAction("hookStop").setDestination("hookMod"));
        h3.afterMsgTable.put("*", star3);
        TLMsg r3 = h3.getMsg(null, h3.createMsg().setAction("act"));
        check("9 after '*' 钩子 DONEXTMSG=false 仍立即返回钩子结果",
                r3 != null && "yes".equals(r3.getParam("stopped")));
    }

    static void testAddMsgTableMergeAndTypes() {
        Harness h = new Harness("addMsgTableMergeHarness");
        h.selfRegister();
        h.msgTable = new ConcurrentHashMap<>();
        ArrayList<TLMsg> m0 = new ArrayList<>();
        m0.add(new TLMsg().setAction("act"));
        HashMap<String, Object> e0 = new HashMap<>();
        e0.put("msglist", m0);
        h.msgTable.put("m0", e0);

        // 传入普通 HashMap（不是 ConcurrentHashMap）：旧实现强转必 CCE
        HashMap<String, Object> incoming = new HashMap<>();
        HashMap<String, Object> e1 = new HashMap<>();
        ArrayList<TLMsg> m1 = new ArrayList<>();
        m1.add(new TLMsg().setAction("act"));
        e1.put("msglist", m1);
        incoming.put("m1", e1);
        boolean threw = false;
        TLMsg r = null;
        try {
            r = h.runActionMsg(h.createMsg().setAction(MODULE_ADDMSGTABLE).setParam("msgTable", incoming));
        } catch (Throwable t) {
            threw = true;
        }
        TLMsg byId = null;
        try {
            byId = h.getMsg(null, h.createMsg().setMsgId("m1"));
        } catch (Throwable t) {
            byId = null;
        }
        check("10 addMsgTable 接受任意 Map、按条目合并（保留旧路由）且可按 msgId 路由",
                !threw && r != null && Boolean.TRUE.equals(r.getParam(RESULT))
                        && h.msgTable.containsKey("m0") && h.msgTable.containsKey("m1")
                        && byId != null && Boolean.TRUE.equals(byId.getParam("acted")));

        // 非法类型参数不 CCE，返回 RESULT=false
        TLMsg bad = h.runActionMsg(h.createMsg().setAction(MODULE_ADDMSGTABLE).setParam("msgTable", "notMap"));
        check("11 addMsgTable 非法 msgTable 参数返回错误而非 CCE",
                bad != null && Boolean.FALSE.equals(bad.getParam(RESULT)));

        // msgId + msg 追加路径：msgTable 为空时自动建表，两次追加保留两条
        Harness h2 = new Harness("addMsgTableAppendHarness");
        TLMsg a1 = h2.runActionMsg(h2.createMsg().setAction(MODULE_ADDMSGTABLE)
                .setParam("msgId", "mx").setParam("msg", new TLMsg().setAction("noop")));
        TLMsg a2 = h2.runActionMsg(h2.createMsg().setAction(MODULE_ADDMSGTABLE)
                .setParam("msgId", "mx").setParam("msg", new TLMsg().setAction("act")));
        ArrayList<TLMsg> list = (ArrayList<TLMsg>) h2.msgTable.get("mx").get("msglist");
        check("12 addMsgTable(msgId+msg) 自动建表并累加多条",
                a1 != null && Boolean.TRUE.equals(a1.getParam(RESULT))
                        && a2 != null && Boolean.TRUE.equals(a2.getParam(RESULT))
                        && list != null && list.size() == 2);
    }

    static void testInvokeActionInThreadAndWaitGuards() {
        Harness h = new Harness("invokeWaitHarness");
        boolean threw = false;
        TLMsg rNull = null, r = null;
        CaptureSource src = new CaptureSource();
        try {
            rNull = h.invokeActionInThreadAndWait("act", src, null);
            TLMsg m = h.createMsg().setAction("act");
            r = h.invokeActionInThreadAndWait("act", src, m);
        } catch (Throwable t) {
            threw = true;
        }
        check("13 invokeActionInThreadAndWait msg=null 不 NPE；正常路径透传 TASKWAITTIME=0",
                !threw && rNull == null
                        && src.captured != null
                        && Integer.valueOf(0).equals(src.captured.getSystemParam(TASKWAITTIME))
                        && r != null && Boolean.TRUE.equals(r.getParam("sent")));
    }

    static void testWaitMethodsRestoreCallerMsg() throws Exception {
        Harness h = new Harness("waitRestoreHarness");
        h.selfRegister();
        h.modules.put(DEFAULTTHREADPOOL, new StubPool());

        TLMsg m1 = h.createMsg().setAction("echo").setParam("n", "v1").setDestination(h.name);
        TLMsg r1 = h.putMsgInThreadAndWait(h.name, m1, 3000);
        boolean m1Restored = Boolean.TRUE.equals(m1.getWaitFlag()) && m1.systemParamIsNull(TASKWAITTIME);
        boolean m1Got = r1 != null && "v1".equals(r1.getParam("echo"));

        TLMsg m2 = h.createMsg().setAction("echo").setParam("n", "v2").setDestination(h.name);
        m2.setWaitFlag(false).setSystemParam(TASKWAITTIME, 123);
        TLMsg r2 = h.putMsgInThreadAndWaitReturn(h, m2);
        boolean m2Restored = Boolean.FALSE.equals(m2.getWaitFlag())
                && Integer.valueOf(123).equals(m2.getSystemParam(TASKWAITTIME));
        boolean m2Got = r2 != null && "v2".equals(r2.getParam("echo"));

        check("14 putMsgInThreadAndWait/Return 返回后恢复调用方 msg 的 waitFlag/TASKWAITTIME",
                m1Got && m1Restored && m2Got && m2Restored
                        && m1.getPrevious() != null);   // 发送路径正常执行

        TLMsg m3 = h.createMsg().setAction("echo").setParam("n", "v3").setDestination(h.name);
        TLMsg r3 = h.putMsgByThread(m3, 3000);
        check("15 putMsgByThread 返回结果正确且恢复 waitFlag",
                r3 != null && "v3".equals(r3.getParam("echo"))
                        && Boolean.TRUE.equals(m3.getWaitFlag()));

        TLMsg m4 = h.createMsg().setAction("echo").setParam("n", "v4").setDestination(h.name);
        TLMsg m5 = h.createMsg().setAction("echo").setParam("n", "v5").setDestination(h.name);
        TLMsg grp = h.putMsgGroupByThread(Arrays.asList(m4, m5), 3000);
        List resultList = grp == null ? null : (List) grp.getParam(RESULT);
        boolean groupOk = resultList != null && resultList.size() == 2
                && resultList.get(0) != null && "v4".equals(((TLMsg) resultList.get(0)).getParam("echo"))
                && resultList.get(1) != null && "v5".equals(((TLMsg) resultList.get(1)).getParam("echo"));
        check("16 putMsgGroupByThread 并行结果有序且恢复各 msg waitFlag",
                groupOk && Boolean.TRUE.equals(m4.getWaitFlag()) && Boolean.TRUE.equals(m5.getWaitFlag()));
    }

    static void testFixedDelaySurvivesError() throws Exception {
        Harness h = new Harness("fixedDelayErrorHarness");
        TLMsg template = h.createMsg().setParam("n", 0);
        java.util.concurrent.ScheduledExecutorService svc =
                h.runActionWithFixedDelay("boomThenRecover", h, template, 0, 20, TimeUnit.MILLISECONDS);
        boolean recovered = h.boomRecovered.await(3, TimeUnit.SECONDS);
        svc.shutdownNow();
        check("17 周期任务抛 Error 被拦截，后续周期继续执行",
                recovered && h.boomCount >= 3);
    }

    static void testLowRiskGuards() throws Exception {
        Harness h = new Harness("lowRiskHarness");
        boolean threw = false;
        try {
            h.runActionMsg(h.createMsg().setAction(MODULE_SLEEP).setParam(MODULE_P_SLEEPTIME, "abc"));
            TLMsg mt = h.runActionMsg(h.createMsg().setAction(MODULE_MSGTRANSFER));
            if (mt != null)
                threw = true;
        } catch (Throwable t) {
            threw = true;
        }
        check("18 msleep 非数字不抛异常、msgTransfer 缺 domsg 不 NPE", !threw);

        // destroy 被中断时恢复中断标志并退出等待
        final Harness d = new Harness("destroyInterruptHarness");
        d.shutdownable = false;
        final boolean[] interrupted = new boolean[1];
        final boolean[] destroyReturned = new boolean[1];
        Thread t = new Thread(() -> {
            d.destroy(null, d.createMsg());
            destroyReturned[0] = true;
            interrupted[0] = Thread.currentThread().isInterrupted();
        });
        t.start();
        Thread.sleep(150);
        t.interrupt();
        t.join(3000);
        check("19 destroy 等待被中断：恢复中断标志并退出", destroyReturned[0] && interrupted[0]);

        // hotLoadModule 缺参返回错误消息而非 null；params 非 String 值不 CCE
        Harness hl = new Harness("hotLoadHarness");
        boolean hlThrew = false;
        TLMsg h1 = null, h2 = null;
        try {
            h1 = hl.runActionMsg(hl.createMsg().setAction(MODULE_HOTLOADMODULE));
            HashMap<String, Object> params = new HashMap<>();
            params.put("k", 5);
            h2 = hl.runActionMsg(hl.createMsg().setAction(MODULE_HOTLOADMODULE)
                    .setParam(MODULENAME, "hotX").setParam(MODULE_CLASSFILE, "no.such.Clazz")
                    .setParam(MODULE_PARAMS, params));
        } catch (Throwable e) {
            hlThrew = true;
        }
        check("20 hotLoadModule 缺参/创建失败返回 RESULT=false 消息、params 非 String 值不 CCE",
                !hlThrew
                        && h1 != null && Boolean.FALSE.equals(h1.getParam(RESULT))
                        && h2 != null && Boolean.FALSE.equals(h2.getParam(RESULT)));

        // GETMODULES 返回快照：清空返回的 Map 不影响内部 modules
        Harness hg = new Harness("getModulesSnapshotHarness");
        hg.selfRegister();
        TLMsg gr = hg.runActionMsg(hg.createMsg().setAction(GETMODULES));
        Map returned = gr == null ? null : (Map) gr.getParam("modules");
        boolean snapshotOk = returned != null && returned.containsKey(hg.name);
        if (returned != null)
            returned.clear();
        check("21 GETMODULES 返回模块表快照（外部修改不影响内部表）",
                snapshotOk && hg.modules.containsKey(hg.name));

        // 无工厂/无异常处理器时动作抛异常：返回 RESULT=false + error（不能吞成空成功消息）
        Harness he = new Harness("throwActHarness");
        TLMsg er = null;
        boolean throwThrew = false;
        try {
            er = he.getMsg(null, he.createMsg().setAction("throwAct"));
        } catch (Throwable ex) {
            throwThrew = true;
        }
        check("22 无工厂异常回退带 RESULT=false/error（不吞成成功）",
                !throwThrew && er != null && Boolean.FALSE.equals(er.getParam(RESULT))
                        && String.valueOf(er.getParam("error")).contains("异常"));
    }

    static void testFactoryNullReplies() {
        NullReplyHarness h = new NullReplyHarness();
        h.moduleFactory = new TLObjectFactory("nullReplyFactory", (String) null);
        boolean threw = false;
        Object o1 = "x", o2 = "x", o3 = "x";
        try {
            o1 = h.obj();
            o2 = h.modInFac();
            o3 = h.mod();
        } catch (Throwable t) {
            threw = true;
        }
        Harness noFac = new Harness("noFactoryHarness");
        boolean threw2 = false;
        Object o4 = "x";
        try {
            o4 = noFac.getObject("x");
        } catch (Throwable t) {
            threw2 = true;
        }
        check("23 工厂返回 null / 无工厂时 getObject/getModuleInFactory/getModule 不 NPE",
                !threw && o1 == null && o2 == null && o3 == null
                        && !threw2 && o4 == null);
    }

    static void testSetFactoryCleanup() {
        Harness h = new Harness("setFactoryHarness");
        TLObjectFactory f1 = new TLObjectFactory("facOne", (String) null);
        TLObjectFactory f2 = new TLObjectFactory("facTwo", (String) null);
        f1.ifLog = false;
        f2.ifLog = false;
        boolean threw = false;
        boolean registered = false, switched = false, cleared = false;
        try {
            h.setFactory(f1);
            registered = h.modules.get("facOne") == f1 && h.modules.get(MODULEFACTORY) == f1;
            h.setFactory(f2);
            switched = h.modules.get("facOne") == null
                    && h.modules.get("facTwo") == f2 && h.modules.get(MODULEFACTORY) == f2;
            h.setFactory(null);
            cleared = h.modules.get("facTwo") == null
                    && h.modules.get(MODULEFACTORY) == null && h.getFactory() == null;
        } catch (Throwable t) {
            threw = true;
        }
        check("24 setFactory 切换/清空时清理旧工厂注册条目", !threw && registered && switched && cleared);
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
