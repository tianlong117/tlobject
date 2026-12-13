package cn.tianlong.tlobject.base;

import cn.tianlong.tlobject.modules.LogLevel;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * base 层加固回归自测（runnable main，无 JUnit——仓库惯例）。
 *
 * <p>覆盖 2026-12-13「消息对象核心分析」核实的修复项（编号对应分析报告）：
 * #1 吞异常落日志、#3 提交失败标记、#4 getInstance 配置文件名、#5 addInitMsg 判空、
 * #6 toModule 环检测、#7 无参构造 startTime、#8 autoConfig 时序、#9/#10 取消真正
 * 打停超时 worker、#11 合并参数共享、#14 includeUnit 缺失项、#17 异常日志格式、
 * #18 waitTime 类型、#19 循环 include、#21 clear、#22 getParam 回退、#23 addPackage。
 *
 * <p>失败以退出码 1 结束。
 */
public class TLBaseHardeningSelfTest implements TLParamString {
    private static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        testGetParamFallback();
        testClearResetsRouteFields();
        testNoArgConstructorModule();
        testAddInitMsgNullGuard();
        testSplitModulesParamsNoSharedMap();
        testPutLogExceptionFormat();
        testThreadTaskExceptionLogging();
        testGetInstanceHonorsConfigFile();
        testCheckMsgIdIntegerWaitTime();
        testBadModuleConfigTreatedUnavailable();
        testAutoConfigFalseFirstStart();
        testIncludeUnitMissingKeySkipped();
        testIncludeCycleDetected();
        testToModuleCycleDetected();
        testAddFactoryEmptyConfigDir();
        testAddPackageNullPackageName();
        testCancelTaskStopsTimeoutWorker();
        testStringTaskTimeout();

        System.out.println("\n==== TLBaseHardeningSelfTest: passed=" + passed + ", failed=" + failed + " ====");
        if (failed > 0)
            System.exit(1);
    }

    // ==================== 测试用模块 ====================

    /** 只声明无参构造的模块（工厂反射兜底路径）。 */
    public static class NoCtorModule extends TLBaseModule {
        @Override
        protected TLBaseModule init() {
            return this;
        }

        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            return createMsg().setParam(RESULT, true);
        }
    }

    /** 捕获日志内容的模块（不依赖工厂/日志模块）。 */
    public static class CaptureLogModule extends TLBaseModule {
        final List<String> logs = new CopyOnWriteArrayList<>();

        @Override
        protected TLBaseModule init() {
            return this;
        }

        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            return createMsg().setParam(RESULT, true);
        }

        @Override
        public void putLog(String content, LogLevel logLevel, String tag) {
            logs.add(String.valueOf(content));
        }
    }

    /** 响应中断的慢目标：验证字符串 taskTimeout（XML 配置形态）生效。 */
    public static class SlowTarget implements IObject {
        @Override
        public String getName() {
            return "slowTarget";
        }

        @Override
        public TLMsg putMsg(IObject toWho, TLMsg msg) {
            return getMsg(toWho, msg);
        }

        @Override
        public TLMsg getMsg(Object fromWho, TLMsg msg) {
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new TLMsg().setParam(RESULT, true);
        }
    }

    /** 记录是否被中断的工具目标（跑在 ThreadTask 的超时外包 worker 上）。 */
    public static class InterruptAwareTarget implements IObject {
        final CountDownLatch started = new CountDownLatch(1);
        volatile boolean interruptedSeen = false;

        @Override
        public String getName() {
            return "interruptAwareTarget";
        }

        @Override
        public TLMsg putMsg(IObject toWho, TLMsg msg) {
            return getMsg(toWho, msg);
        }

        @Override
        public TLMsg getMsg(Object fromWho, TLMsg msg) {
            started.countDown();
            long end = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < end) {
                if (Thread.currentThread().isInterrupted()) {
                    interruptedSeen = true;
                    break;
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    interruptedSeen = true;
                    break;
                }
            }
            return new TLMsg().setParam(RESULT, true);
        }
    }

    // ==================== 用例 ====================

    /** #22：param1 存在但值为 null 时回退 param2/默认值。 */
    private static void testGetParamFallback() {
        TLMsg m = new TLMsg().setParam("a", null).setParam("b", "B");
        check("getParam 空值回退 param2", "B".equals(m.getParam("a", "b", "D")));
        TLMsg m2 = new TLMsg();
        check("getParam 双缺回退默认值", "D".equals(m2.getParam("a", "b", "D")));
    }

    /** #21：clear 复位 source/previous/nowObject/msgId。 */
    private static void testClearResetsRouteFields() {
        TLMsg m = new TLMsg().setAction("x").setSource("s").setPrevious("p")
                .setNowObject("o").setMsgId("id").setDestination("d");
        m.clear();
        check("clear 复位 source/previous/nowObject",
                m.getSource() == null && m.getPrevious() == null && m.getNowObject() == null);
        check("clear 复位 msgId/destination",
                m.getMsgId() == null && m.getDestination() == null);
    }

    /** #7：无参构造模块 start 与消息派发都不因 startTime 为 null 而 NPE。 */
    private static void testNoArgConstructorModule() {
        NoCtorModule m = new NoCtorModule();
        HashMap<String, String> params = new HashMap<>();
        params.put("ifLog", "false");
        params.put("autoConfig", "false");
        try {
            TLBaseModule started = m.start(null, params);
            check("无参构造模块 start 不 NPE", started == m);
            check("无参构造模块 startTime 已初始化", m.startTime != null);
            TLMsg ret = m.runAction(new Object(), new TLMsg().setAction("noop"));
            check("无参构造模块消息派发不 NPE", ret != null && ret.parseBoolean(RESULT, false));
        } catch (Throwable t) {
            check("无参构造模块 start/派发（异常：" + t + "）", false);
        }
    }

    /** #5：没有 <initMsg> 时 addInitMsg 不再空指针。 */
    private static void testAddInitMsgNullGuard() {
        NoCtorModule m = new NoCtorModule();
        try {
            m.addInitMsg(new TLMsg().setParam("msg", new TLMsg().setAction("x")));
            check("addInitMsg 无配置判空", m.initMsgTable != null && m.initMsgTable.size() == 1);
        } catch (Throwable t) {
            check("addInitMsg 无配置判空（异常：" + t + "）", false);
        }
    }

    /** #11：a;b 形式的合并键不能把同一个 Map 实例共享给两个模块。 */
    private static void testSplitModulesParamsNoSharedMap() {
        TLBaseModule m = new NoCtorModule();
        ConcurrentHashMap<String, HashMap<String, String>> modulesParams = new ConcurrentHashMap<>();
        HashMap<String, String> shared = new HashMap<>();
        shared.put("p", "1");
        modulesParams.put("a;b", shared);
        HashMap<String, String> second = new HashMap<>();
        second.put("q", "2");
        modulesParams.put("a;c", second);
        try {
            m.splitModulesParams(modulesParams);
            HashMap<String, String> a = modulesParams.get("a");
            HashMap<String, String> b = modulesParams.get("b");
            HashMap<String, String> c = modulesParams.get("c");
            check("合并键各模块独立 Map", a != b && a != c && b != c);
            check("a 收到两组参数", "1".equals(a.get("p")) && "2".equals(a.get("q")));
            check("b 不被 a;c 污染", "1".equals(b.get("p")) && b.get("q") == null);
            check("c 只拿到自己组的参数", "2".equals(c.get("q")) && c.get("p") == null);
        } catch (Throwable t) {
            check("splitModulesParams（异常：" + t + "）", false);
        }
    }

    /** #17：异常日志包含异常类型/message/cause 链。 */
    private static void testPutLogExceptionFormat() {
        CaptureLogModule m = new CaptureLogModule();
        m.putLog(new RuntimeException("boom", new IllegalStateException("root")),
                LogLevel.ERROR, "t");
        String log = String.join("\n", m.logs);
        check("异常日志含类型/message", log.contains("java.lang.RuntimeException: boom"));
        check("异常日志含 cause 链", log.contains("Caused by: java.lang.IllegalStateException: root"));
    }

    /** #1：未配置 EXCEPTIONMSG 时任务异常至少落日志。 */
    private static void testThreadTaskExceptionLogging() {
        CaptureLogModule owner = new CaptureLogModule();
        IObject failing = new IObject() {
            @Override
            public String getName() {
                return "failingTarget";
            }

            @Override
            public TLMsg putMsg(IObject toWho, TLMsg msg) {
                return getMsg(toWho, msg);
            }

            @Override
            public TLMsg getMsg(Object fromWho, TLMsg msg) {
                throw new IllegalStateException("task-boom");
            }
        };
        TLMsg msg = owner.createMsg().setAction("work")
                .setSystemParam(INTHREADPOOL, "false");
        TLMsg ret = owner.putMsgNoWait(failing, msg);
        Object taskObj = ret == null ? null : ret.getParam(THREADPOOL_TASK);
        if (!(taskObj instanceof TLBaseObject.ThreadTask)) {
            check("ThreadTask 创建", false);
            return;
        }
        TLBaseObject.ThreadTask task = (TLBaseObject.ThreadTask) taskObj;
        long end = System.currentTimeMillis() + 3000;
        while (!task.isThreadOver() && System.currentTimeMillis() < end) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        String log = String.join("\n", owner.logs);
        check("任务异常未被完全吞掉", log.contains("task-boom") && log.contains("IllegalStateException"));
    }

    /** #4：configDir 为空时也必须使用传入的配置文件。 */
    private static void testGetInstanceHonorsConfigFile() {
        TLObjectFactory f = TLObjectFactory.getInstance("hardenFactory", "", "my_custom.xml");
        check("getInstance 空 configDir 不覆盖传入配置文件",
                f.getConfigFile() != null && f.getConfigFile().endsWith("my_custom.xml"));

        TLObjectFactory f2 = TLObjectFactory.getInstance("hardenFactory", "cfgdir", "my_custom.xml");
        check("getInstance 非空 configDir 正常拼接",
                f2.getConfigFile() != null && f2.getConfigFile().endsWith("my_custom.xml")
                        && f2.getConfigFile().contains("cfgdir"));
    }

    /** #18：msgTable 里以 Integer 写入的 waitTime 不再 ClassCastException。 */
    private static void testCheckMsgIdIntegerWaitTime() {
        NoCtorModule m = new NoCtorModule();
        HashMap<String, Object> entry = new HashMap<>();
        ArrayList<TLMsg> msglist = new ArrayList<>();
        msglist.add(m.createMsg().setAction("noop"));   // 非空才走到 mode/waitTime 解析
        entry.put("msglist", msglist);
        entry.put("mode", "parallel");
        entry.put("waitTime", 100);   // Integer：旧实现 (String) 强转直接 CCE
        m.msgTable = new ConcurrentHashMap<>();
        m.msgTable.put("mid", entry);
        try {
            TLMsg ret = m.checkMsgId("mid", new Object(), m.createMsg().setAction("mid"));
            check("msgTable Integer waitTime 不 CCE",
                    ret != null && ret.getParam(RESULT) instanceof List);
        } catch (Throwable t) {
            check("msgTable Integer waitTime 不 CCE（异常：" + t + "）", false);
        }
    }

    /** #2：模块配置解析失败按"配置不可用"处理，不再带半截配置启动。 */
    private static void testBadModuleConfigTreatedUnavailable() throws Exception {
        File dir = Files.createTempDirectory("tlbh_badcfg").toFile();
        File bad = new File(dir, "BadCfgModule_config.xml");
        // 标签不配对：kxml2 会抛 XmlPullParserException
        Files.write(bad.toPath(),
                "<moduleConfig><params></modules></moduleConfig>".getBytes(StandardCharsets.UTF_8));
        NoCtorModule m = new NoCtorModule();
        m.ifLog = false;   // 无工厂时避免 putLog 走 putMsg("log")
        HashMap<String, String> params = new HashMap<>();
        params.put("autoConfig", "false");
        try {
            m.start(bad.getAbsolutePath(), params);
            check("坏模块配置 mconfig=null", m.getModuleMConfig() == null);
            check("坏模块配置 configFile 清空", m.getConfigFile() == null);
        } catch (Throwable t) {
            check("坏模块配置按不可用处理（异常：" + t + "）", false);
        }
    }

    /** #8：autoConfig=false 在首次启动就生效（默认配置文件不被加载）。 */
    private static void testAutoConfigFalseFirstStart() throws Exception {
        File dir = Files.createTempDirectory("tlbh_autocfg").toFile();
        String configDir = dir.getAbsolutePath() + File.separator;
        File defaultCfg = new File(dir, "AutoCfgModule_config.xml");
        Files.write(defaultCfg.toPath(),
                "<moduleConfig><params><marker value=\"loaded\"/></params></moduleConfig>"
                        .getBytes(StandardCharsets.UTF_8));
        TLObjectFactory factory = new TLObjectFactory("autoCfgFactory", null, configDir);
        AutoCfgModule m = new AutoCfgModule();
        m.setFactory(factory);
        HashMap<String, String> params = new HashMap<>();
        params.put("autoConfig", "false");
        params.put("ifLog", "false");
        try {
            m.start(null, params);
            check("autoConfig=false 首次启动不加载默认配置",
                    m.getModuleMConfig() == null && m.getConfigFile() == null);
        } catch (Throwable t) {
            check("autoConfig=false 首次启动（异常：" + t + "）", false);
        }
    }

    /** 用于 autoConfig 用例的命名模块。 */
    public static class AutoCfgModule extends NoCtorModule {
    }

    /** #14：includeUnit 列出源配置里不存在的模块时跳过而非 NPE。 */
    private static void testIncludeUnitMissingKeySkipped() throws Exception {
        File dir = Files.createTempDirectory("tlbh_incunit").toFile();
        String configDir = dir.getAbsolutePath() + File.separator;
        Files.write(new File(dir, "inc.xml").toPath(),
                ("<moduleConfig><modules>"
                        + "<module name=\"m1\" classfile=\"cn.tianlong.tlobject.modules.TLMsgRouter\"/>"
                        + "</modules></moduleConfig>").getBytes(StandardCharsets.UTF_8));
        Files.write(new File(dir, "main.xml").toPath(),
                ("<moduleConfig><include file=\"inc.xml\" "
                        + "includeUnit=\"modules:m1,missingMod\"/></moduleConfig>")
                        .getBytes(StandardCharsets.UTF_8));
        try {
            TLObjectFactory factory = new TLObjectFactory("incFactory", null, configDir);
            factory.ifLog = false;
            TLModuleConfig cfg = new TLModuleConfig(configDir + "main.xml", configDir);
            cfg.setFactory(factory);
            cfg.parse(configDir + "main.xml");
            check("includeUnit 缺失项不炸解析", cfg.isParseOk());
            check("includeUnit 有效项已合并",
                    cfg.getModulesClass() != null && cfg.getModulesClass().containsKey("m1"));
        } catch (Throwable t) {
            check("includeUnit 缺失项（异常：" + t + "）", false);
        }
    }

    /** #19：A↔B 互相 include 被检测，不再栈溢出。 */
    private static void testIncludeCycleDetected() throws Exception {
        File dir = Files.createTempDirectory("tlbh_inccycle").toFile();
        String configDir = dir.getAbsolutePath() + File.separator;
        Files.write(new File(dir, "A.xml").toPath(),
                "<moduleConfig><include file=\"B.xml\"/></moduleConfig>".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(dir, "B.xml").toPath(),
                "<moduleConfig><include file=\"A.xml\"/></moduleConfig>".getBytes(StandardCharsets.UTF_8));
        try {
            TLObjectFactory factory = new TLObjectFactory("cycleIncFactory", null, configDir);
            factory.ifLog = false;
            TLModuleConfig cfg = new TLModuleConfig(configDir + "A.xml", configDir);
            cfg.setFactory(factory);
            cfg.parse(configDir + "A.xml");
            check("循环 include parseOk=false", !cfg.isParseOk());
            check("循环 include 错误可读",
                    cfg.getParseError() != null && cfg.getParseError().contains("循环 include"));
        } catch (Throwable t) {
            check("循环 include 检测（异常：" + t + "）", false);
        }
    }

    /** #6：toModule 互相指向时快速报错，不再无限递归。 */
    private static void testToModuleCycleDetected() {
        TLObjectFactory factory = new TLObjectFactory("toModuleFactory", null, "");
        factory.ifLog = false;
        HashMap<String, String> a = new HashMap<>();
        a.put("classfile", "cn.tianlong.tlobject.modules.TLMsgRouter");
        a.put("toModule", "b");
        HashMap<String, String> b = new HashMap<>();
        b.put("classfile", "cn.tianlong.tlobject.modules.TLMsgRouter");
        b.put("toModule", "a");
        factory.modulesClass.put("a", a);
        factory.modulesClass.put("b", b);
        try {
            TLMsg req = factory.createMsg().setAction(FACTORY_GETMODULE)
                    .setParam(FACTORY_P_MODULENAME, "a");
            TLMsg ret = factory.getModule(factory, req);
            check("toModule 循环不栈溢出",
                    ret != null && ret.getParam(FACTORY_R_MODULEINSTANCE) == null);
        } catch (Throwable t) {
            check("toModule 循环检测（异常：" + t + "）", false);
        }
    }

    /** #13：addFactory 空 configdir 不抛 StringIndexOutOfBounds。 */
    private static void testAddFactoryEmptyConfigDir() {
        TLObjectFactory factory = new TLObjectFactory("addfFactory", null, "");
        factory.ifLog = false;
        TLMsg msg = factory.createMsg().setAction(FACTORY_ADDFACTORY)
                .setParam(MODULENAME, "subFactory")
                .setParam(MODULE_CONFIGDIR, "")
                .setParam(MODULE_CONFIGFILE, "sub_config.xml");
        try {
            TLMsg ret = factory.getMsg(factory, msg);
            check("addFactory 空 configdir 不抛异常", ret == null);
        } catch (Throwable t) {
            check("addFactory 空 configdir（异常：" + t + "）", false);
        }
    }

    /** #23：packageName 为 null 时不拼出 "null.Xxx"。 */
    private static void testAddPackageNullPackageName() {
        TLObjectFactory f = new TLObjectFactory("pkgFactory", null, "");
        f.packageName = null;
        check("addPackage 空 packageName 不拼 null", ".Foo".equals(f.addPackage(".Foo")));
        f.packageName = "cn.x";
        check("addPackage 正常拼接", "cn.x.Foo".equals(f.addPackage(".Foo")));
    }

    /** #9/#10：取消任务真正打断超时外包 worker（TASKTIMEOUT 路径）。 */
    private static void testCancelTaskStopsTimeoutWorker() {
        CaptureLogModule owner = new CaptureLogModule();
        InterruptAwareTarget target = new InterruptAwareTarget();
        TLMsg msg = owner.createMsg().setAction("work")
                .setSystemParam(INTHREADPOOL, "false")
                .setSystemParam(TASKTIMEOUT, 60000);   // Integer：走 timeoutWorkerPool 外包
        TLMsg ret = owner.putMsgNoWait(target, msg);
        Object taskObj = ret == null ? null : ret.getParam(THREADPOOL_TASK);
        if (!(taskObj instanceof TLBaseObject.ThreadTask)) {
            check("超时任务 ThreadTask 创建", false);
            return;
        }
        TLBaseObject.ThreadTask task = (TLBaseObject.ThreadTask) taskObj;
        try {
            target.started.await(2, TimeUnit.SECONDS);
            check("超时任务已在 worker 上启动", target.started.getCount() == 0);
            task.cancelTask();
            long end = System.currentTimeMillis() + 3000;
            while (!task.isThreadOver() && System.currentTimeMillis() < end) {
                Thread.sleep(20);
            }
            long end2 = System.currentTimeMillis() + 2000;
            while (!target.interruptedSeen && System.currentTimeMillis() < end2) {
                Thread.sleep(20);
            }
            check("cancelTask 后任务线程结束", task.isThreadOver());
            check("cancelTask 真正打断超时 worker", target.interruptedSeen);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            check("cancelTask 超时 worker（被中断）", false);
        }
    }

    /**
     * #1（modules/utils 轮）：字符串 taskTimeout（XML/CLI 配置形态）必须生效。
     * 修复前 ThreadTask 只认 Number，String 静默按 0 处理 → 超时永不触发。
     */
    private static void testStringTaskTimeout() {
        CaptureLogModule owner = new CaptureLogModule();
        SlowTarget target = new SlowTarget();
        TLMsg msg = owner.createMsg().setAction("work")
                .setSystemParam(INTHREADPOOL, "false")
                .setSystemParam(TASKTIMEOUT, "200");
        TLMsg ret = owner.putMsgNoWait(target, msg);
        Object taskObj = ret == null ? null : ret.getParam(THREADPOOL_TASK);
        if (!(taskObj instanceof TLBaseObject.ThreadTask)) {
            check("字符串 taskTimeout 任务创建", false);
            return;
        }
        TLBaseObject.ThreadTask task = (TLBaseObject.ThreadTask) taskObj;
        long end = System.currentTimeMillis() + 3000;
        while (!task.isThreadOver() && System.currentTimeMillis() < end) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        TLMsg result = task.getResult();
        check("字符串 taskTimeout 生效",
                result != null && result.parseBoolean(TASKTIMEOUT, false));
    }

    // ==================== 工具 ====================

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
