package cn.tianlong.tlobject.base;

import cn.tianlong.tlobject.modules.LogLevel;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static cn.tianlong.tlobject.base.TLParamString.*;

/**
 * 核心分析1218.txt 核实修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：四张消息表声明处初始化/并发注册、initProperty 空表回落、putMsgInThreadAndWait(-1)
 * 不等候、putMsgGroupByThread 剥离等待参数/超时标记归未完成、doMsgListParallel 模板等待参数、
 * MODULE_SETFACTORY 统一入口、reloadConfig 保留运行期动态条目、validateModuleRef 防护/类型校验、
 * 模块名 null 判空、start 幂等、hotLoad RESULT、setfieldFromModule 继续、低危加固包。
 */
public class CoreAudit1218SelfTest {
    static int pass = 0, fail = 0;

    static class Harness extends TLBaseModule {
        int initCount = 0;
        int pingCount = 0;
        final AtomicInteger active = new AtomicInteger();
        final AtomicInteger maxActive = new AtomicInteger();
        public String fieldA;
        public String fieldB;

        Harness(String name) {
            super(name);
            ifLog = false;
        }

        Harness(String name, String configFile) {
            super(name, configFile);
            ifLog = false;
        }

        @Override protected TLBaseModule init() {
            initCount++;
            return this;
        }

        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            String action = msg.getAction() == null ? "" : msg.getAction();
            switch (action) {
                case "ping":
                    pingCount++;
                    return createMsg().setParam("pong", true);
                case "echo":
                    return createMsg().setParam("echo", msg.getParam("n"));
                case "slowEcho": {
                    int now = active.incrementAndGet();
                    maxActive.accumulateAndGet(now, Math::max);
                    try {
                        Thread.sleep(120);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    active.decrementAndGet();
                    return createMsg().setParam("echo", msg.getParam("n"));
                }
                default:
                    return null;
            }
        }

        void selfRegister() {
            modules.put(name, this);
        }

        TLMsg runActionMsg(TLMsg msg) {
            return runAction(null, msg);
        }

        TLMsg validate1(HashMap<String, String> cfg) {
            return validateModuleRef(cfg);
        }

        TLMsg validate2(HashMap<String, String> cfg, Class<?> expected) {
            return validateModuleRef(cfg, expected);
        }

        void initPropWith(TLModuleConfig cfg) {
            mconfig = cfg;
            initProperty();
        }

        void setFieldParams(String fields, String fieldValueModule) {
            params = new HashMap<>();
            params.put("fieldsInModule", fields);
            params.put("fieldValueModule", fieldValueModule);
            setfieldFromModule();
        }

        Object invokeAct(String action, Object fromWho, TLMsg msg) {
            return invokeAction(action, fromWho, msg);
        }

        Object myModule(String n) {
            return getMyModule(n);
        }

        Object localModule(String n) {
            return getModule(n);
        }

        String getModuleParamStr(String moduleName, String paramName) {
            return getModuleParam(moduleName, paramName);
        }
    }

    static class StubPool extends Harness {
        StubPool() {
            super(DEFAULTTHREADPOOL);
        }

        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            if (THREADPOOL_EXECUTE.equals(msg.getAction())) {
                TLMsg dmsg = (TLMsg) msg.getParam(THREADPOOL_P_TASKMSG, TLMsg.class);
                IObject toWho = (IObject) msg.getParam(THREADPOOL_P_TASKMODULE, IObject.class);
                TLBaseObject.ThreadTask task = new TLBaseObject.ThreadTask(this, toWho, dmsg, (IObject) fromWho);
                task.start();
                return createMsg().setParam(THREADPOOL_TASK, task);
            }
            return createMsg();
        }
    }

    static class RejectPool extends Harness {
        RejectPool() {
            super(DEFAULTTHREADPOOL);
        }

        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            return null;   // 模拟线程池拒绝/提交失败
        }
    }

    static class SinkModule extends Harness {
        SinkModule() {
            super(DEFAULTLOG);
        }
    }

    static class FieldSrc extends Harness {
        FieldSrc() {
            super("fieldSrc");
        }

        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            if ("getFieldValue".equals(msg.getAction())) {
                String fieldName = msg.getStringParam("fieldName", "");
                if (fieldName.endsWith("fieldA"))
                    return null;   // 第一个字段无结果：旧实现 return 整批放弃
                return createMsg().setParam("value", "v2");
            }
            return null;
        }
    }

    static class HotHarness extends Harness {
        HotHarness() {
            super("hotHarness");
        }

        @Override
        protected Object getModule(String moduleName) {
            if ("hotMod1218".equals(moduleName))
                return this;
            return super.getModule(moduleName);
        }
    }

    static class CountingFactory extends TLObjectFactory {
        final AtomicInteger created = new AtomicInteger();

        CountingFactory(String name) {
            super(name, (String) null);
            ifLog = false;
        }

        @Override
        public TLMsg getMsg(Object fromWho, TLMsg msg) {
            if (FACTORY_GETMODULE.equals(msg.getAction())) {
                created.incrementAndGet();
                try {
                    Thread.sleep(60);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return createMsg().setParam(FACTORY_R_MODULEINSTANCE, new Object())
                        .setParam(FACTORY_P_MODULENAME, msg.getParam(FACTORY_P_NEWMODULENAME));
            }
            return super.getMsg(fromWho, msg);
        }
    }

    public static void main(String[] args) throws Exception {
        testTablesAlwaysNonNullAndConcurrentRegistration();
        testInitPropertyNullTablesFallback();
        testPutMsgInThreadAndWaitNegativeNoWait();
        testPutMsgGroupByThreadWaitParamsAndMarker();
        testDoMsgListParallelTemplateWaitParams();
        testSetFactoryAction();
        testReloadConfigPreservesRuntimeTables();
        testValidateModuleRefGuards();
        testNullModuleNameGuards();
        testStartIdempotent();
        testHotLoadSuccessResult();
        testSetfieldContinuesAfterNullField();
        testLowRiskHardening();
        System.out.println("[CoreAudit1218SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testTablesAlwaysNonNullAndConcurrentRegistration() throws Exception {
        Harness h = new Harness("race1218Harness");
        check("1 四张消息表声明处初始化非 null",
                h.msgTable != null && h.beforeMsgTable != null
                        && h.afterMsgTable != null && h.initMsgTable != null);

        int threads = 8, per = 25;
        final int total = threads * per;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            futures.add(pool.submit(() -> {
                start.await();
                for (int i = 0; i < per; i++) {
                    String k = tid + "_" + i;
                    h.runActionMsg(h.createMsg().setAction(MODULE_ADDBEFOREMSG)
                            .setParam("action", "beforeKey")
                            .setParam("msg", new TLMsg().setAction("b_" + k)));
                    h.runActionMsg(h.createMsg().setAction(MODULE_ADDAFTERMSG)
                            .setParam("action", "afterKey")
                            .setParam("msg", new TLMsg().setAction("a_" + k)));
                    h.runActionMsg(h.createMsg().setAction(MODULE_ADDMSGTABLE)
                            .setParam("msgId", "mid_" + k)
                            .setParam("msg", new TLMsg().setAction("r_" + k)));
                    h.runActionMsg(h.createMsg().setAction(MODULE_ADDINITMSG)
                            .setParam("msg", new TLMsg().setAction("i_" + k)));
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : futures)
            f.get();
        pool.shutdown();
        boolean ok = h.beforeMsgTable.get("beforeKey") != null
                && h.beforeMsgTable.get("beforeKey").size() == total
                && h.afterMsgTable.get("afterKey") != null
                && h.afterMsgTable.get("afterKey").size() == total
                && h.msgTable.size() == total
                && h.initMsgTable.size() == total;
        check("2 并发动态注册表不丢条目（before/after/msgTable/init 各 " + total + " 条）", ok);
    }

    static void testInitPropertyNullTablesFallback() throws Exception {
        String xml = writeTemp("emptyTables1218",
                "<moduleConfig><params><x value=\"1\"/></params></moduleConfig>");
        TLModuleConfig cfg = new TLModuleConfig(xml, "");
        cfg.parse(xml);
        Harness h = new Harness("initProp1218Harness");
        h.initPropWith(cfg);
        check("3 initProperty 配置缺表段时回落空表（不为 null）",
                h.msgTable != null && h.beforeMsgTable != null
                        && h.afterMsgTable != null && h.initMsgTable != null);
    }

    static void testPutMsgInThreadAndWaitNegativeNoWait() throws Exception {
        Harness h = new Harness("inThreadNeg1218Harness");
        h.selfRegister();
        h.modules.put(DEFAULTTHREADPOOL, new StubPool());

        TLMsg m = h.createMsg().setAction("slowEcho").setParam("n", "neg").setDestination(h.name);
        m.setSystemParam(TASKWAITTIME, 4321);
        long t0 = System.currentTimeMillis();
        TLMsg r = h.putMsgInThreadAndWait(h.name, m, -1);
        long elapsed = System.currentTimeMillis() - t0;
        Object taskObj = r == null ? null : r.getParam(THREADPOOL_TASK);
        boolean wrapper = taskObj instanceof TLBaseObject.ThreadTask;
        boolean notBlocked = wrapper && !((TLBaseObject.ThreadTask) taskObj).isThreadOver() && elapsed < 100;
        String echo = null;
        if (wrapper) {
            TLBaseObject.ThreadTask task = (TLBaseObject.ThreadTask) taskObj;
            task.join(2000);
            TLMsg result = task.getResult();
            echo = result == null ? null : result.getStringParam("echo", null);
        }
        boolean restored = Boolean.TRUE.equals(m.getWaitFlag())
                && Integer.valueOf(4321).equals(m.getSystemParam(TASKWAITTIME));

        TLMsg m2 = h.createMsg().setAction("slowEcho").setParam("n", "neg2").setDestination(h.name);
        TLMsg r2 = h.putMsgInThreadAndWait(h.name, m2, -1);
        Object taskObj2 = r2 == null ? null : r2.getParam(THREADPOOL_TASK);
        if (taskObj2 instanceof TLBaseObject.ThreadTask)
            ((TLBaseObject.ThreadTask) taskObj2).join(2000);
        boolean restored2 = Boolean.TRUE.equals(m2.getWaitFlag()) && m2.systemParamIsNull(TASKWAITTIME);

        check("4 putMsgInThreadAndWait(-1) 立即返回不等候、返回任务包装，且恢复 msg 的 waitFlag/TASKWAITTIME",
                notBlocked && "neg".equals(echo) && restored && restored2);
    }

    static void testPutMsgGroupByThreadWaitParamsAndMarker() throws Exception {
        // A) 带 TASKWAITTIME/IFTASKJOIN 的消息不得让并发批退化成串行，调用后恢复原值
        Harness h = new Harness("groupParallel1218");
        h.selfRegister();
        h.modules.put(DEFAULTTHREADPOOL, new StubPool());
        h.maxActive.set(0);
        h.active.set(0);
        TLMsg m1 = h.createMsg().setAction("slowEcho").setParam("n", "p1").setDestination(h.name);
        TLMsg m2 = h.createMsg().setAction("slowEcho").setParam("n", "p2").setDestination(h.name);
        for (TLMsg m : new TLMsg[]{m1, m2}) {
            m.setSystemParam(TASKWAITTIME, 5000);
            m.setSystemParam(IFTASKJOIN, true);
        }
        TLMsg grp = h.putMsgGroupByThread(Arrays.asList(m1, m2), 5000);
        List res = grp == null ? null : (List) grp.getParam(RESULT);
        boolean parallelOk = res != null && res.size() == 2
                && res.get(0) instanceof TLMsg && "p1".equals(((TLMsg) res.get(0)).getParam("echo"))
                && res.get(1) instanceof TLMsg && "p2".equals(((TLMsg) res.get(1)).getParam("echo"))
                && h.maxActive.get() >= 2
                && Integer.valueOf(5000).equals(m1.getSystemParam(TASKWAITTIME))
                && Boolean.TRUE.equals(m1.getSystemParam(IFTASKJOIN))
                && Boolean.TRUE.equals(m1.getWaitFlag())
                && Integer.valueOf(5000).equals(m2.getSystemParam(TASKWAITTIME))
                && Boolean.TRUE.equals(m2.getSystemParam(IFTASKJOIN));
        check("5 putMsgGroupByThread 剥离 TASKWAITTIME/IFTASKJOIN 并行执行并恢复调用方消息原值", parallelOk);

        // B) 提交失败返回 TASKRESULTTIMEOUT 标记：按未完成处理（RESULT 项为 null）
        Harness h2 = new Harness("groupMarker1218");
        h2.selfRegister();
        h2.modules.put(DEFAULTTHREADPOOL, new RejectPool());
        TLMsg a = h2.createMsg().setAction("echo").setParam("n", "x").setDestination(h2.name);
        TLMsg b = h2.createMsg().setAction("echo").setParam("n", "y").setDestination(h2.name);
        TLMsg grp2 = h2.putMsgGroupByThread(Arrays.asList(a, b), 3000);
        List rl = grp2 == null ? null : (List) grp2.getParam(RESULT);
        List un = grp2 == null ? null : (List) grp2.getParam(UNCOMPLETEDMSGLIST);
        List comp = grp2 == null ? null : (List) grp2.getParam(COMPLETEDMSGLIST);
        boolean markerOk = rl != null && rl.size() == 2 && rl.get(0) == null && rl.get(1) == null
                && comp != null && comp.isEmpty()
                && un != null && un.size() == 2;
        check("6 putMsgGroupByThread 提交失败/超时标记归入未完成（RESULT 为 null、不进 COMPLETED）", markerOk);
    }

    @SuppressWarnings("unchecked")
    static void testDoMsgListParallelTemplateWaitParams() {
        Harness h = new Harness("parallelTemplate1218");
        h.selfRegister();
        h.modules.put(DEFAULTTHREADPOOL, new StubPool());
        ArrayList<TLMsg> tplList = new ArrayList<>();
        TLMsg t1 = new TLMsg().setAction("slowEcho").setParam("n", "t1").setSystemParam(TASKWAITTIME, 5000);
        TLMsg t2 = new TLMsg().setAction("slowEcho").setParam("n", "t2").setSystemParam(TASKWAITTIME, 5000);
        tplList.add(t1);
        tplList.add(t2);
        HashMap<String, Object> entry = new HashMap<>();
        entry.put("msglist", tplList);
        entry.put("mode", "parallel");
        entry.put("waitTime", 5000);
        h.msgTable.put("pmid", entry);
        h.maxActive.set(0);
        h.active.set(0);
        TLMsg pr = h.getMsg(null, h.createMsg().setMsgId("pmid"));
        List res = pr == null ? null : (List) pr.getParam(RESULT);
        boolean ok = res != null && res.size() == 2
                && res.get(0) instanceof TLMsg && "t1".equals(((TLMsg) res.get(0)).getParam("echo"))
                && res.get(1) instanceof TLMsg && "t2".equals(((TLMsg) res.get(1)).getParam("echo"))
                && h.maxActive.get() >= 2;
        check("7 doMsgListParallel 剥离模板自身的 TASKWAITTIME/IFTASKJOIN（并行不退化为串行）", ok);
    }

    static void testSetFactoryAction() {
        Harness h = new Harness("setFactoryAction1218");
        TLObjectFactory f1 = new TLObjectFactory("facA1218", (String) null);
        TLObjectFactory f2 = new TLObjectFactory("facB1218", (String) null);
        f1.ifLog = false;
        f2.ifLog = false;
        TLMsg rMissing = h.runActionMsg(h.createMsg().setAction(MODULE_SETFACTORY));
        TLMsg rBadType = h.runActionMsg(h.createMsg().setAction(MODULE_SETFACTORY)
                .setParam("moduleFactory", "notFactory"));
        boolean guardOk = rMissing != null && Boolean.FALSE.equals(rMissing.getParam(RESULT))
                && rBadType != null && Boolean.FALSE.equals(rBadType.getParam(RESULT))
                && h.getFactory() == null;
        TLMsg rOk = h.runActionMsg(h.createMsg().setAction(MODULE_SETFACTORY)
                .setParam("moduleFactory", f1));
        boolean registered = rOk != null && Boolean.TRUE.equals(rOk.getParam(RESULT))
                && h.getFactory() == f1
                && h.modules.get("facA1218") == f1
                && h.modules.get(MODULEFACTORY) == f1;
        TLMsg rSwitch = h.runActionMsg(h.createMsg().setAction(MODULE_SETFACTORY)
                .setParam("moduleFactory", f2));
        boolean switched = rSwitch != null && Boolean.TRUE.equals(rSwitch.getParam(RESULT))
                && h.getFactory() == f2
                && h.modules.get("facA1218") == null
                && h.modules.get("facB1218") == f2
                && h.modules.get(MODULEFACTORY) == f2;
        check("8 MODULE_SETFACTORY 走 setFactory 统一入口（缺参/类型错拒绝、切换清理旧注册）",
                guardOk && registered && switched);
    }

    static void testReloadConfigPreservesRuntimeTables() throws Exception {
        String xml = writeTemp("runtimeTables1218",
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                        + "<moduleConfig>"
                        + "<beforeMsgTable><action name=\"ping\"><msg action=\"cfgHook\"/></action></beforeMsgTable>"
                        + "<msgTable><msgid name=\"m1\"><msg action=\"cfgRoute\"/></msgid></msgTable>"
                        + "</moduleConfig>");
        Harness h = new Harness("reloadTables1218", xml);
        TLMsg r1 = h.reloadConfig(null, h.createMsg().setAction(MODULE_RELOADCONFIG));
        boolean firstOk = r1 != null && Boolean.TRUE.equals(r1.getParam(RESULT))
                && h.beforeMsgTable.get("ping") != null
                && hasAction(h.beforeMsgTable.get("ping"), "cfgHook")
                && h.msgTable.containsKey("m1");

        h.runActionMsg(h.createMsg().setAction(MODULE_ADDBEFOREMSG)
                .setParam("action", "ping")
                .setParam("msg", new TLMsg().setAction("runtimeHook")));
        h.runActionMsg(h.createMsg().setAction(MODULE_ADDAFTERMSG)
                .setParam("action", "pong")
                .setParam("msg", new TLMsg().setAction("runtimeAfter")));
        h.runActionMsg(h.createMsg().setAction(MODULE_ADDMSGTABLE)
                .setParam("msgId", "m2")
                .setParam("msg", new TLMsg().setAction("runtimeRoute")));
        HashMap<String, Object> mergeTable = new HashMap<>();
        HashMap<String, Object> m3entry = new HashMap<>();
        ArrayList<TLMsg> m3list = new ArrayList<>();
        m3list.add(new TLMsg().setAction("mergedRoute"));
        m3entry.put("msglist", m3list);
        mergeTable.put("m3", m3entry);
        h.runActionMsg(h.createMsg().setAction(MODULE_ADDMSGTABLE).setParam("msgTable", mergeTable));
        h.runActionMsg(h.createMsg().setAction(MODULE_ADDINITMSG)
                .setParam("msg", new TLMsg().setAction("runtimeInit")));

        // 改写配置文件：去掉 m1、更换 ping 钩子，保留配置刷新语义
        Files.write(new File(xml).toPath(),
                "<moduleConfig><beforeMsgTable><action name=\"ping\"><msg action=\"cfgHook2\"/></action></beforeMsgTable></moduleConfig>"
                        .getBytes(StandardCharsets.UTF_8));
        TLMsg r2 = h.reloadConfig(null, h.createMsg().setAction(MODULE_RELOADCONFIG));
        List<TLMsg> pingHooks = h.beforeMsgTable.get("ping");
        List<TLMsg> afterHooks = h.afterMsgTable.get("pong");
        boolean m2listOk = false;
        if (h.msgTable.get("m2") != null && h.msgTable.get("m2").get("msglist") instanceof List) {
            List<?> l = (List<?>) h.msgTable.get("m2").get("msglist");
            m2listOk = l.size() == 1 && l.get(0) instanceof TLMsg
                    && "runtimeRoute".equals(((TLMsg) l.get(0)).getAction());
        }
        boolean m3listOk = false;
        if (h.msgTable.get("m3") != null && h.msgTable.get("m3").get("msglist") instanceof List) {
            List<?> l = (List<?>) h.msgTable.get("m3").get("msglist");
            m3listOk = l.size() == 1 && l.get(0) instanceof TLMsg
                    && "mergedRoute".equals(((TLMsg) l.get(0)).getAction());
        }
        boolean ok = firstOk && r2 != null && Boolean.TRUE.equals(r2.getParam(RESULT))
                && pingHooks != null && pingHooks.size() == 2
                && hasAction(pingHooks, "cfgHook2") && hasAction(pingHooks, "runtimeHook")
                && afterHooks != null && hasAction(afterHooks, "runtimeAfter")
                && !h.msgTable.containsKey("m1")
                && m2listOk && m3listOk
                && h.initMsgTable != null && h.initMsgTable.size() == 1
                && "runtimeInit".equals(h.initMsgTable.get(0).getAction());
        check("9 reloadConfig 刷新配置表同时保留运行期动态添加的路由/钩子/initMsg", ok);
    }

    static void testValidateModuleRefGuards() {
        Harness noFac = new Harness("valNoFac1218");
        HashMap<String, String> cfg = new HashMap<>();
        cfg.put(MODULE_CLASSFILE, "java.lang.String");
        boolean threw = false;
        TLMsg v1 = null, v2 = null;
        try {
            v1 = noFac.validate1(cfg);
            v2 = noFac.validate2(cfg, IObject.class);
        } catch (Throwable t) {
            threw = true;
        }
        check("10 validateModuleRef 无工厂不 NPE，fail-closed 返回失败",
                !threw && v1 != null && Boolean.FALSE.equals(v1.getParam(RESULT))
                        && v2 != null && Boolean.FALSE.equals(v2.getParam(RESULT)));

        Harness h = new Harness("valFac1218");
        TLObjectFactory fac = new TLObjectFactory("valFac1218", (String) null);
        fac.ifLog = false;
        fac.moduleFactory = fac;
        fac.modulesClass.put("stringMod1218", singleCfg(MODULE_CLASSFILE, "java.lang.String"));
        fac.modulesClass.put("noClassMod1218", new HashMap<>());
        h.setFactory(fac);

        HashMap<String, String> good = singleCfg(MODULE_CLASSFILE, Harness.class.getName());
        HashMap<String, String> wrong = singleCfg(MODULE_CLASSFILE, "java.lang.String");
        HashMap<String, String> sameWrong = singleCfg(MODULE_SameClassAs, "stringMod1218");
        HashMap<String, String> sameNoClass = singleCfg(MODULE_SameClassAs, "noClassMod1218");
        HashMap<String, String> shortWrong = singleCfg(MODULE_CLASSFILE, "stringMod1218");
        HashMap<String, String> missingSame = singleCfg(MODULE_SameClassAs, "noSuchMod1218");
        HashMap<String, String> missingClass = singleCfg(MODULE_CLASSFILE, "no.such.Clazz1218");

        TLMsg okGood = h.validate2(good, IObject.class);
        TLMsg badWrong = h.validate2(wrong, IObject.class);
        TLMsg badSameWrong = h.validate2(sameWrong, IObject.class);
        TLMsg badSameNoClass = h.validate2(sameNoClass, IObject.class);
        TLMsg badShort = h.validate2(shortWrong, IObject.class);
        TLMsg badMissingSame = h.validate1(missingSame);
        TLMsg badMissingClass = h.validate1(missingClass);

        boolean ok = okGood == null
                && badWrong != null && Boolean.FALSE.equals(badWrong.getParam(RESULT))
                && String.valueOf(badWrong.getParam("error")).contains("不是")
                && badSameWrong != null && Boolean.FALSE.equals(badSameWrong.getParam(RESULT))
                && badSameNoClass != null && Boolean.FALSE.equals(badSameNoClass.getParam(RESULT))
                && badShort != null && Boolean.FALSE.equals(badShort.getParam(RESULT))
                && badMissingSame != null && Boolean.FALSE.equals(badMissingSame.getParam(RESULT))
                && badMissingClass != null && Boolean.FALSE.equals(badMissingClass.getParam(RESULT));
        check("11 validateModuleRef 类型校验不再静默跳过（短类名/sameClassAs 解析、无法解析 fail-closed）", ok);
    }

    static void testNullModuleNameGuards() {
        Harness h = new Harness("nullName1218");
        boolean threw = false;
        TLMsg r1 = null, r2 = null, direct = null;
        Object mod = "x", mp = "x";
        try {
            r1 = h.runActionMsg(h.createMsg().setAction(MODULE_GETMODULEBYMODULE));
            TLMsg trans = h.createMsg();   // 无 destination
            r2 = h.runActionMsg(h.createMsg().setAction(MODULE_MSGTRANSFER).setParam("domsg", trans));
            direct = h.putMsg((String) null, h.createMsg().setAction("ping"));
            mod = h.localModule(null);
            mp = h.getModuleParamStr(null, "x");
        } catch (Throwable t) {
            threw = true;
        }
        boolean ok = !threw
                && r1 != null && Boolean.FALSE.equals(r1.getParam(RESULT))
                && r2 == null
                && direct != null && Boolean.FALSE.equals(direct.getParam(RESULT))
                && Boolean.FALSE.equals(direct.getParam(IGNOREMODULEISNULL))
                && mod == null && mp == null;
        check("12 模块名为 null：getModuleByModule/msgTransfer/putMsg/getModule/getModuleParam 不 NPE 且干净报错", ok);
    }

    static void testStartIdempotent() throws Exception {
        final Harness h = new Harness("startIdem1218");
        h.selfRegister();
        h.initMsgTable.add(new TLMsg().setAction("ping"));
        TLBaseModule r1 = h.start(null, new HashMap<>());
        TLBaseModule r2 = h.start(null, new HashMap<>());
        final Harness hc = new Harness("startConcurrent1218");
        hc.selfRegister();
        hc.initMsgTable.add(new TLMsg().setAction("ping"));
        CountDownLatch go = new CountDownLatch(1);
        Thread t1 = new Thread(() -> { try { go.await(); hc.start(null, new HashMap<>()); } catch (Exception ignored) {} });
        Thread t2 = new Thread(() -> { try { go.await(); hc.start(null, new HashMap<>()); } catch (Exception ignored) {} });
        t1.start();
        t2.start();
        go.countDown();
        t1.join(2000);
        t2.join(2000);
        boolean ok = r1 == h && r2 == h && h.initCount == 1 && h.pingCount == 1
                && hc.initCount == 1 && hc.pingCount == 1;
        check("13 start 重复/并发调用幂等（init/initMsg 只执行一次）", ok);
    }

    static void testHotLoadSuccessResult() {
        HotHarness h = new HotHarness();
        TLMsg r = h.runActionMsg(h.createMsg().setAction(MODULE_HOTLOADMODULE)
                .setParam(MODULENAME, "hotMod1218")
                .setParam(MODULE_CLASSFILE, "cn.tianlong.tlobject.base.TLBaseModule")
                .setParam(HOTLOAD_P_TOFACTORY, "true")
                .setParam(HOTLOAD_P_PERSIST, "false"));
        TLMsg miss = h.runActionMsg(h.createMsg().setAction(MODULE_HOTLOADMODULE));
        boolean ok = r != null && Boolean.TRUE.equals(r.getParam(RESULT))
                && r.getParam(INSTANCE) == h && "hotMod1218".equals(r.getParam(MODULENAME))
                && miss != null && Boolean.FALSE.equals(miss.getParam(RESULT));
        check("14 hotLoadModule 成功路径带 RESULT=true（与失败/卸载口径一致）", ok);
    }

    static void testSetfieldContinuesAfterNullField() {
        Harness h = new Harness("setfield1218");
        h.modules.put("fieldSrc", new FieldSrc());
        h.setFieldParams("fieldA;fieldB", "fieldSrc");
        check("15 setfieldFromModule 单字段无结果只跳过该字段，后续字段继续赋值",
                h.fieldA == null && "v2".equals(h.fieldB));
    }

    static void testLowRiskHardening() throws Exception {
        // a) ifMonitor 无工厂不 NPE
        Harness hm = new Harness("monitor1218");
        hm.ifMonitor = true;
        boolean monThrew = false;
        TLMsg mr = null;
        try {
            mr = hm.getMsg(null, hm.createMsg().setAction("ping"));
        } catch (Throwable t) {
            monThrew = true;
        }
        check("16 ifMonitor=true 且无工厂时跳过监控不 NPE",
                !monThrew && mr != null && Boolean.TRUE.equals(mr.getParam("pong")) && hm.pingCount == 1);

        // b) putContentLog ifWait=null 不 NPE
        Harness hlc = new Harness("contentLog1218");
        hlc.modules.put(DEFAULTLOG, new SinkModule());
        boolean logThrew = false;
        try {
            hlc.putContentLog("x", LogLevel.INFO, "t", null, null, hlc.name);
        } catch (Throwable t) {
            logThrew = true;
        }
        check("17 putContentLog ifWait=null 不拆箱 NPE", !logThrew);

        // c) getMethod 负缓存
        Harness hmm = new Harness("methodCache1218");
        Object o1 = hmm.invokeAct("noSuchAction1218", null, hmm.createMsg());
        Object o2 = hmm.invokeAct("noSuchAction1218", null, hmm.createMsg());
        Field mf = TLBaseModule.class.getDeclaredField("missingMethods");
        mf.setAccessible(true);
        Set<?> missing = (Set<?>) mf.get(hmm);
        check("18 getMethod 缓存不存在的 action（负结果）",
                o1 == null && o2 == null && missing != null
                        && missing.contains("Harness:noSuchAction1218"));

        // d) addModuleClass 校验/归一化
        Harness hac = new Harness("addModuleClass1218");
        HashMap<String, Object> innerCfg = new HashMap<>();
        innerCfg.put("classfile", 123);
        innerCfg.put("singleton", true);
        boolean addThrew = false;
        try {
            hac.runActionMsg(hac.createMsg().setAction(ADDMODULECLASS)
                    .setParam("badMod1218", "notMap")
                    .setParam("goodMod1218", innerCfg));
        } catch (Throwable t) {
            addThrew = true;
        }
        HashMap<String, String> stored = hac.modulesClass.get("goodMod1218");
        check("19 addModuleClass 过滤非 Map 配置并归一化为 HashMap<String,String>",
                !addThrew && !hac.modulesClass.containsKey("badMod1218")
                        && stored != null && "123".equals(stored.get("classfile"))
                        && "true".equals(stored.get("singleton")));

        // e) checkMsgId mode 非 String 不 CCE
        Harness hcm = new Harness("modeCast1218");
        hcm.selfRegister();
        ArrayList<TLMsg> ml = new ArrayList<>();
        ml.add(new TLMsg().setAction("ping"));
        HashMap<String, Object> entry = new HashMap<>();
        entry.put("msglist", ml);
        entry.put("mode", Integer.valueOf(7));
        hcm.msgTable.put("midMode1218", entry);
        boolean modeThrew = false;
        TLMsg mr2 = null;
        try {
            mr2 = hcm.getMsg(null, hcm.createMsg().setMsgId("midMode1218"));
        } catch (Throwable t) {
            modeThrew = true;
        }
        check("20 checkMsgId mode 非 String 不 CCE",
                !modeThrew && mr2 != null && Boolean.TRUE.equals(mr2.getParam("pong")));

        // f) addMsgTable / addMsgTableFromMsg 跳过列表内非 TLMsg 项
        Harness hml = new Harness("addMsgList1218");
        ArrayList<Object> mixed = new ArrayList<>();
        mixed.add(new TLMsg().setAction("okHook"));
        mixed.add("badItem");
        boolean listThrew = false;
        try {
            hml.runActionMsg(hml.createMsg().setAction(MODULE_ADDBEFOREMSG)
                    .setParam("action", "actX").setParam("msg", mixed));
            hml.runActionMsg(hml.createMsg().setAction(MODULE_ADDMSGTABLE)
                    .setParam("msgId", "midX").setParam("msg", mixed));
        } catch (Throwable t) {
            listThrew = true;
        }
        boolean f1 = hml.beforeMsgTable.get("actX") != null
                && hml.beforeMsgTable.get("actX").size() == 1
                && "okHook".equals(hml.beforeMsgTable.get("actX").get(0).getAction());
        boolean f2 = false;
        if (hml.msgTable.get("midX") != null && hml.msgTable.get("midX").get("msglist") instanceof List) {
            List<?> l = (List<?>) hml.msgTable.get("midX").get("msglist");
            f2 = l.size() == 1 && l.get(0) instanceof TLMsg
                    && "okHook".equals(((TLMsg) l.get(0)).getAction());
        }
        check("21 addMsgTable 列表含非 TLMsg 项时跳过不 CCE", !listThrew && f1 && f2);

        // g) putMsg(TLMsg) 的 MSG_P_TOWHO 非 IObject 不 CCE
        Harness htw = new Harness("toWho1218");
        TLMsg badToWho = htw.createMsg().setAction("ping");
        badToWho.setSystemParam(MSG_P_TOWHO, "notIObject");
        boolean twThrew = false;
        TLMsg twr = null;
        try {
            twr = htw.putMsg(badToWho);
        } catch (Throwable t) {
            twThrew = true;
        }
        check("22 putMsg(TLMsg) MSG_P_TOWHO 类型不符返回失败而非 CCE",
                !twThrew && twr != null && Boolean.FALSE.equals(twr.getParam(RESULT)));

        // h) getModuleClass 返回深拷贝
        Harness hgc = new Harness("moduleClassSnapshot1218");
        HashMap<String, String> cfg = new HashMap<>();
        cfg.put("classfile", "a.B");
        hgc.modulesClass.put("modSnap1218", cfg);
        TLMsg gc = hgc.runActionMsg(hgc.createMsg().setAction(MODULE_GETMODULECLASS));
        Map argsMap = gc == null ? null : gc.getArgs();
        Map inner = argsMap == null ? null : (Map) argsMap.get("modSnap1218");
        boolean snapOk = false;
        if (inner != null) {
            inner.put("classfile", "hacked");
            snapOk = "a.B".equals(hgc.modulesClass.get("modSnap1218").get("classfile"));
        }
        check("23 getModuleClass 返回配置深拷贝（外部修改不影响内部 modulesClass）", snapOk);

        // i) getMyModule 并发首次懒建只建一份
        final Harness hmm2 = new Harness("getMyModule1218");
        CountingFactory cf = new CountingFactory("countFac1218");
        hmm2.setFactory(cf);
        CountDownLatch go = new CountDownLatch(1);
        final Object[] results = new Object[2];
        Thread ta = new Thread(() -> {
            try { go.await(); results[0] = hmm2.myModule("proto1218"); } catch (Exception ignored) {}
        });
        Thread tb = new Thread(() -> {
            try { go.await(); results[1] = hmm2.myModule("proto1218"); } catch (Exception ignored) {}
        });
        ta.start();
        tb.start();
        go.countDown();
        ta.join(3000);
        tb.join(3000);
        check("24 getMyModule 并发首次懒建同一本地模块只创建一份实例",
                cf.created.get() == 1 && results[0] != null && results[0] == results[1]
                        && hmm2.modules.get("proto1218") == results[0]);
    }

    // ---------------- helpers ----------------

    static boolean hasAction(List<TLMsg> list, String action) {
        if (list == null)
            return false;
        for (TLMsg m : list) {
            if (m != null && action.equals(m.getAction()))
                return true;
        }
        return false;
    }

    static HashMap<String, String> singleCfg(String key, String value) {
        HashMap<String, String> cfg = new HashMap<>();
        cfg.put(key, value);
        return cfg;
    }

    static String writeTemp(String prefix, String content) throws Exception {
        File f = File.createTempFile(prefix, ".xml");
        f.deleteOnExit();
        Files.write(f.toPath(), content.getBytes(StandardCharsets.UTF_8));
        return f.getAbsolutePath();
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
