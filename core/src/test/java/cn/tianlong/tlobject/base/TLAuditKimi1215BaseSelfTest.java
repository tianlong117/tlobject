package cn.tianlong.tlobject.base;

import cn.tianlong.tlobject.modules.LogLevel;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * kimi消息对象分析1215 核实修复自测（core/base 部分，runnable main，无 JUnit）。
 * 覆盖：类加载失败日志递归、单例首次并发启动只一次/启动完成前不可见、
 * 无参构造注入 name/factory 与异常收口、invokeAction 异常透传、
 * putMsgGroupByThread 判空、MODULE_SETPARAM 返回值、nextMsg fromWho 防御、
 * hotUnloadModule 先销毁再摘注册、include 默认加载 startMsg。
 * 失败退出码 1。
 */
public class TLAuditKimi1215BaseSelfTest implements TLParamString {
    private static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        testClassLoadFailureNoStackOverflow();
        testSingletonConcurrentStartOnce();
        testSingletonNotVisibleBeforeStarted();
        testNoArgConstructorInjectionAndException();
        testInvokeActionExceptionPropagates();
        testGroupByThreadNullSafe();
        testSetParamReturnsResult();
        testNextMsgFromWhoGuard();
        testHotUnloadDestroysBeforeRemove();
        testConfigIncludeStartMsg();
        System.out.println("[TLAuditKimi1215BaseSelfTest] pass=" + passed + " fail=" + failed);
        if (failed > 0) System.exit(1);
    }

    // ==================== 测试用模块 ====================

    public static class SlowStartOnceModule extends TLBaseModule {
        static volatile CountDownLatch initEntered, initRelease;
        static final AtomicInteger START_COUNT = new AtomicInteger();
        static volatile boolean started;
        static final AtomicInteger INIT_COUNT = new AtomicInteger();

        public SlowStartOnceModule(String name, TLObjectFactory factory) {
            super(name, factory);
        }

        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        @Override
        protected TLBaseModule init() {
            INIT_COUNT.incrementAndGet();
            if (initEntered != null) initEntered.countDown();
            if (initRelease != null) {
                try { initRelease.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            return this;
        }

        @Override
        public void runStartMsg() {
            START_COUNT.incrementAndGet();
            started = true;
        }
    }

    public static class SlowStartVisibleModule extends TLBaseModule {
        static volatile CountDownLatch startEntered, startRelease;
        static final AtomicInteger START_COUNT = new AtomicInteger();
        static volatile boolean started;

        public SlowStartVisibleModule(String name, TLObjectFactory factory) {
            super(name, factory);
        }

        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        @Override
        protected TLBaseModule init() { return this; }

        @Override
        public void runStartMsg() {
            START_COUNT.incrementAndGet();
            if (startEntered != null) startEntered.countDown();
            if (startRelease != null) {
                try { startRelease.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            started = true;
        }
    }

    public static class NoArgModule extends TLBaseModule {
        public NoArgModule() { super(); }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        @Override protected TLBaseModule init() { return this; }
    }

    public static class BadNoArgModule extends TLBaseModule {
        public BadNoArgModule() {
            super();
            throw new IllegalStateException("boom in no-arg ctor");
        }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        @Override protected TLBaseModule init() { return this; }
    }

    public static class ThrowingActionModule extends TLBaseModule {
        Exception captured;
        public ThrowingActionModule(String name) { super(name); }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        public TLMsg boom(Object fromWho, TLMsg msg) {
            throw new IllegalStateException("business failure");
        }
        @Override
        protected TLMsg exception(TLMsg msg, Exception exception) {
            captured = exception;
            return createMsg().setParam("handled", true);
        }
    }

    public static class GroupByThreadProbe extends TLBaseModule {
        public GroupByThreadProbe(String name) { super(name); }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        @Override
        public TLMsg putMsgGroupByThread(List<TLMsg> msgList, int waitTime) {
            ArrayList<TLMsg> res = new ArrayList<>();
            res.add(new TLMsg().setParam("v", "a"));
            res.add(null);
            res.add(new TLMsg().setParam("v", "b"));
            return createMsg().setParam(RESULT, res);
        }
    }

    public static class PingModule extends TLBaseModule {
        public PingModule(String name) { super(name); }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            return createMsg().setParam(RESULT, true).setParam("seen", msg.getAction());
        }
    }

    public static class VictimModule extends TLBaseModule {
        boolean destroyCalled;
        public VictimModule(String name) { super(name); }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        @Override
        protected TLMsg destroy(Object fromWho, TLMsg msg) {
            destroyCalled = true;
            return super.destroy(fromWho, msg);
        }
    }

    public static class UnloaderProbe extends TLBaseModule {
        public UnloaderProbe(String name) { super(name); }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        void putLocal(String name, Object module) { modules.put(name, module); }
        boolean hasLocal(String name) { return modules.containsKey(name); }
        TLMsg unload(String name) {
            return hotUnloadModule(this, createMsg().setParam(MODULENAME, name)
                    .setParam(HOTUNLOAD_P_FROMFACTORY, false)
                    .setParam(HOTLOAD_P_PERSIST, false));
        }
    }

    // ==================== 用例 ====================

    private static void testClassLoadFailureNoStackOverflow() {
        TLObjectFactory factory = new TLObjectFactory("probeFactory", (String) null);
        boolean ok;
        try {
            Object cls = factory.myClassforName("no.such.Class.ForKimi1215");
            ok = cls == null;
        } catch (StackOverflowError e) {
            ok = false;
        } catch (Throwable t) {
            ok = false;
        }
        check("1 类加载失败不再递归 StackOverflow", ok);
    }

    private static TLObjectFactory factoryWithModules(File dir, String modulesXml) throws Exception {
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<moduleConfig>\n"
                + "  <params><ifLog value=\"false\"/><defaultLogModule value=\"noSuchLogModule\"/></params>\n"
                + "  <commonParams><ifLog value=\"false\"/></commonParams>\n"
                + "  <modules>\n" + modulesXml + "\n  </modules>\n"
                + "</moduleConfig>\n";
        Files.write(new File(dir, "moduleFactory_config.xml").toPath(),
                xml.getBytes(StandardCharsets.UTF_8));
        String configDir = dir.getAbsolutePath() + File.separator;
        TLObjectFactory factory = new TLObjectFactory("kimiFactory", configDir + "moduleFactory_config.xml", configDir);
        factory.startFactory(null, null);
        return factory;
    }

    private static void testSingletonConcurrentStartOnce() throws Exception {
        File dir = Files.createTempDirectory("kimiSingletonOnce").toFile();
        TLObjectFactory factory = factoryWithModules(dir,
                "<module name=\"slowOnce\" classfile=\"cn.tianlong.tlobject.base.TLAuditKimi1215BaseSelfTest$SlowStartOnceModule\" singleton=\"true\"/>");
        SlowStartOnceModule.INIT_COUNT.set(0);
        SlowStartOnceModule.START_COUNT.set(0);
        SlowStartOnceModule.started = false;
        SlowStartOnceModule.initEntered = new CountDownLatch(1);
        SlowStartOnceModule.initRelease = new CountDownLatch(1);

        Object[] m1 = new Object[1], m2 = new Object[1];
        Thread t1 = new Thread(() -> m1[0] = factory.getModule("slowOnce"));
        t1.start();
        check("2a 首线程进入模块 init", SlowStartOnceModule.initEntered.await(3, TimeUnit.SECONDS));
        Thread t2 = new Thread(() -> m2[0] = factory.getModule("slowOnce"));
        t2.start();
        Thread.sleep(120);   // 让第二线程越过缓存检查并等待创建锁
        SlowStartOnceModule.initRelease.countDown();
        t1.join(5000);
        t2.join(5000);
        check("2b 并发首次获取返回同一实例", m1[0] != null && m1[0] == m2[0]);
        check("2c 单例只创建一次", SlowStartOnceModule.INIT_COUNT.get() == 1);
        check("2d runStartMsg 只执行一次", SlowStartOnceModule.START_COUNT.get() == 1);
    }

    private static void testSingletonNotVisibleBeforeStarted() throws Exception {
        File dir = Files.createTempDirectory("kimiSingletonVisible").toFile();
        TLObjectFactory factory = factoryWithModules(dir,
                "<module name=\"slowVisible\" classfile=\"cn.tianlong.tlobject.base.TLAuditKimi1215BaseSelfTest$SlowStartVisibleModule\" singleton=\"true\"/>");
        SlowStartVisibleModule.START_COUNT.set(0);
        SlowStartVisibleModule.started = false;
        SlowStartVisibleModule.startEntered = new CountDownLatch(1);
        SlowStartVisibleModule.startRelease = new CountDownLatch(1);

        Object[] m1 = new Object[1], m2 = new Object[1];
        AtomicBoolean bDone = new AtomicBoolean(false);
        Thread t1 = new Thread(() -> m1[0] = factory.getModule("slowVisible"));
        t1.start();
        check("3a 单例进入 runStartMsg", SlowStartVisibleModule.startEntered.await(3, TimeUnit.SECONDS));
        Thread t2 = new Thread(() -> {
            m2[0] = factory.getModule("slowVisible");
            bDone.set(true);
        });
        t2.start();
        Thread.sleep(150);
        check("3b 启动完成前其他线程拿不到实例", !bDone.get() && !SlowStartVisibleModule.started);
        SlowStartVisibleModule.startRelease.countDown();
        t1.join(5000);
        t2.join(5000);
        check("3c 启动完成后返回同一实例且只启动一次",
                bDone.get() && m1[0] != null && m1[0] == m2[0]
                        && SlowStartVisibleModule.START_COUNT.get() == 1
                        && SlowStartVisibleModule.started);
    }

    private static void testNoArgConstructorInjectionAndException() throws Exception {
        File dir = Files.createTempDirectory("kimiNoArg").toFile();
        TLObjectFactory factory = factoryWithModules(dir,
                "<module name=\"noArgMod\" classfile=\"cn.tianlong.tlobject.base.TLAuditKimi1215BaseSelfTest$NoArgModule\"/>\n"
                        + "    <module name=\"badNoArgMod\" classfile=\"cn.tianlong.tlobject.base.TLAuditKimi1215BaseSelfTest$BadNoArgModule\"/>");
        Object m = factory.getModule("noArgMod");
        check("4a 无参构造模块创建成功", m instanceof TLBaseModule);
        check("4b 无参构造模块注入配置模块名", m instanceof TLBaseModule
                && "noArgMod".equals(((TLBaseModule) m).getName()));
        check("4c 无参构造模块注入 moduleFactory",
                m instanceof TLBaseModule && ((TLBaseModule) m).getFactory() == factory);

        boolean threw = false;
        Object bad;
        try {
            bad = factory.getModule("badNoArgMod");
        } catch (Throwable t) {
            threw = true;
            bad = null;
        }
        check("4d 无参构造抛异常被工厂收口（不逃逸）", !threw && bad == null);
    }

    private static void testInvokeActionExceptionPropagates() {
        ThrowingActionModule m = new ThrowingActionModule("throwMod");
        m.ifLog = false;
        TLMsg ret;
        try {
            TLMsg inner = m.createMsg();
            TLMsg wrap = m.createMsg().setAction("runActionInThread")
                    .setParam(MSG_P_ACTION, "boom").setParam("dmsg", inner);
            ret = m.getMsg(m, wrap);
        } catch (Throwable t) {
            check("5a 异常进入统一异常处理（不逃逸）", false);
            return;
        }
        check("5b invokeAction 解包业务异常交给 exception()",
                m.captured != null && ret != null && ret.parseBoolean("handled", false));
        Throwable cause = m.captured;
        while (cause != null && !(cause instanceof IllegalStateException))
            cause = cause.getCause();
        check("5c 异常链保留原始 IllegalStateException", cause != null);
        m.destroy(m, m.createMsg());
    }

    private static void testGroupByThreadNullSafe() {
        GroupByThreadProbe p = new GroupByThreadProbe("groupByThreadProbe");
        ArrayList list;
        try {
            list = p.putMsgGroupByThread(new ArrayList<>(), 0, "v");
        } catch (Throwable t) {
            check("6 putMsgGroupByThread 结果含 null 不 NPE", false);
            return;
        }
        check("6 putMsgGroupByThread 结果含 null 不 NPE",
                list != null && list.size() == 2 && "a".equals(list.get(0)) && "b".equals(list.get(1)));
    }

    private static void testSetParamReturnsResult() {
        PingModule m = new PingModule("setParamMod");
        TLMsg ret = m.getMsg(m, m.createMsg().setAction(MODULE_SETPARAM).setParam("k", "v"));
        check("7 MODULE_SETPARAM 返回 setParam 结果",
                ret != null && ret.parseBoolean(RESULT, false));
    }

    private static void testNextMsgFromWhoGuard() {
        PingModule m = new PingModule("nextMsgMod");
        TLMsg next = m.createMsg().setAction("next").setParam("x", "1");
        TLMsg msg = m.createMsg().setAction("run").setNextMsg(next);
        boolean okNull, okStr;
        try {
            m.getMsg(null, msg);
            okNull = true;
        } catch (Throwable t) {
            okNull = false;
        }
        TLMsg msg2 = m.createMsg().setAction("run");
        msg2.setNextMsg(m.createMsg().setAction("next"));
        try {
            m.getMsg("not-an-IObject", msg2);
            okStr = true;
        } catch (Throwable t) {
            okStr = false;
        }
        check("8 nextMsg 链 fromWho=null/非IObject 不 NPE/CCE", okNull && okStr);
    }

    private static void testHotUnloadDestroysBeforeRemove() {
        UnloaderProbe unloader = new UnloaderProbe("unloaderProbe");
        VictimModule victim = new VictimModule("victimMod");
        unloader.putLocal("victimMod", victim);
        TLMsg r = unloader.unload("victimMod");
        check("9a hotUnloadModule 销毁实例",
                victim.destroyCalled && r != null && r.parseBoolean(RESULT, false));
        check("9b hotUnloadModule 成功后才移除注册", !unloader.hasLocal("victimMod"));
    }

    private static void testConfigIncludeStartMsg() throws Exception {
        File dir = Files.createTempDirectory("kimiIncludeStart").toFile();
        String configDir = dir.getAbsolutePath() + File.separator;
        Files.write(new File(dir, "inc.xml").toPath(),
                ("<moduleConfig><startMsg><msg action=\"hello\" destination=\"x\"/></startMsg></moduleConfig>")
                        .getBytes(StandardCharsets.UTF_8));
        Files.write(new File(dir, "main.xml").toPath(),
                ("<moduleConfig><include file=\"inc.xml\"/></moduleConfig>")
                        .getBytes(StandardCharsets.UTF_8));
        TLObjectFactory factory = new TLObjectFactory("incStartFactory", configDir + "moduleFactory_config.xml", configDir);
        factory.ifLog = false;
        TLModuleConfig cfg = new TLModuleConfig(configDir + "main.xml", configDir);
        cfg.setFactory(factory);
        cfg.parse(configDir + "main.xml");
        check("10 默认 include 加载 startMsg",
                cfg.isParseOk() && cfg.getStartMsgTable() != null && cfg.getStartMsgTable().size() == 1);
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("[PASS] " + name);
        } else {
            failed++;
            System.out.println("[FAIL] " + name);
        }
    }
}
