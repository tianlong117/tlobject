package cn.tianlong.tlobject.base;

import cn.tianlong.tlobject.modules.TLAuthModule;
import cn.tianlong.tlobject.modules.TLAppStartUp;
import cn.tianlong.tlobject.modules.TLMsgBus;
import cn.tianlong.tlobject.modules.TLMsgLog;
import cn.tianlong.tlobject.modules.TLThreadPool;
import cn.tianlong.tlobject.utils.TLDataUtils;
import cn.tianlong.tlobject.utils.TLMsgUtils;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.concurrent.ConcurrentHashMap;

import static cn.tianlong.tlobject.base.TLParamString.*;

/**
 * 核心分析1221.txt（第三轮）核实修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：TLAuthModule reload 删除段后旧表不残留 / 解析失败不激活半截配置 / fieldsInModule 门控删除；
 * TLMsgBus/TLMsgLog 字符串模块缺失不 shutdown(-1)；TLAppStartUp startup 缺参/静态 shutdown 空安全、
 * runAppByClass 回传不读陈旧静态字段；TLBaseModule.params 写时复制；TLMsgUtils/TLDataUtils 小项。
 */
public class CoreAudit1221SelfTest {
    static int pass = 0, fail = 0;

    // ---------- 辅助类 ----------

    static class Harness1221 extends TLBaseModule {
        Harness1221(String n) {
            super(n);
            ifLog = false;
        }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
    }

    /** 模拟"模块不存在"的工厂：取模块一律返回空实例，并记录 shutdown(-1) 调用次数 */
    static class TrackingFactory1221 extends TLObjectFactory {
        volatile int shutdownNegOne = 0;
        TrackingFactory1221(String n) {
            super(n, (String) null);
            ifLog = false;
        }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            if (msg != null && FACTORY_GETMODULE.equals(msg.getAction()))
                return createMsg().setParam(FACTORY_R_MODULEINSTANCE, null);
            return super.getMsg(fromWho, msg);
        }
        @Override public void shutdown(int status) {
            if (status == -1) shutdownNegOne++;
        }
        @Override public void shutdown() { }
    }

    static class AuthHarness1221 extends TLAuthModule {
        AuthHarness1221(String cfg) {
            super("auth1221");
            this.configFile = cfg;
            ifLog = false;
        }
        void load() {
            configure();
            init();
        }
        TLMsg reloadNow() {
            return reloadConfig(null, createMsg().setAction(MODULE_RELOADCONFIG));
        }
        HashMap<String, Object> policySetOf(String name) { return policiesSet.get(name); }
        ConcurrentHashMap<String, HashMap<String, String>> authModulesMap() { return authModules; }
        ConcurrentHashMap<String, HashMap<String, String>> policiesMap() { return policies; }
        ConcurrentHashMap<String, HashMap<String, String>> authMsgidsMap() { return authMsgids; }
        ConcurrentHashMap<String, HashMap<String, String>> authTagsMap() { return authTags; }
        boolean configMissing() { return mconfig == null; }
    }

    static class Echo1221 extends TLBaseModule {
        Echo1221(String n) {
            super(n);
            ifLog = false;
        }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            return createMsg().setParam("got", true);
        }
    }

    static class ParamHarness1221 extends TLBaseModule {
        ParamHarness1221() {
            super("param1221");
            ifLog = false;
        }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        TLMsg setParamAct(TLMsg m) { return setParam(null, m); }
    }

    static class AppStartUpHarness1221 extends TLAppStartUp {
        AppStartUpHarness1221() {
            super("app1221");
            ifLog = false;
        }
        TLMsg startupAct(TLMsg m) {
            return checkMsgAction(null, m);
        }
        Object runByClass(String cls) throws Exception {
            Method m = TLAppStartUp.class.getDeclaredMethod("runAppByClass", String.class);
            m.setAccessible(true);
            return m.invoke(this, cls);
        }
        void setAppModules(HashMap<String, HashMap<String, String>> mods) {
            appModules = mods;
        }
        void runAddAppModules() throws Exception {
            Method m = TLAppStartUp.class.getDeclaredMethod("addAppModules");
            m.setAccessible(true);
            m.invoke(this);
        }
    }

    // startModule 路径：模拟耗时 300ms 的异步子应用启动，返回哨兵工厂
    public static class ChildAsync1221 extends TLAppStartUp {
        static volatile boolean done = false;
        static volatile TLObjectFactory sentinel;
        public static TLObjectFactory startModule(String[] args) {
            try { Thread.sleep(300); } catch (InterruptedException ignored) { }
            done = true;
            return sentinel;
        }
    }

    // 继承共享静态字段（不声明自己的 appFactory）：main 通过 ThreadLocal 协议回传
    public static class ChildNoField1221 extends TLAppStartUp {
        static volatile TLObjectFactory sentinel;
        public static void main(String[] args) {
            try {
                Field f = TLAppStartUp.class.getDeclaredField("LAST_STARTED_FACTORY");
                f.setAccessible(true);
                @SuppressWarnings("unchecked")
                ThreadLocal<TLObjectFactory> tl = (ThreadLocal<TLObjectFactory>) f.get(null);
                tl.set(sentinel);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    // 继承共享静态字段、main 什么也不做：不得回读到陈旧静态 appFactory
    public static class ChildNoStart1221 extends TLAppStartUp {
        public static void main(String[] args) { }
    }

    // 子类自声明 appFactory 静态字段：沿用原反射协议
    public static class ChildOwnField1221 extends TLAppStartUp {
        public static TLObjectFactory appFactory;
        static volatile TLObjectFactory sentinel;
        public static void main(String[] args) {
            appFactory = sentinel;
        }
    }

    public static void main(String[] args) throws Exception {
        testAuthReloadAndParseFailure();
        testBusLogNoShutdownOnMissingModule();
        testAppStartUpFixes();
        testParamsCopyOnWriteAndUtils();
        System.out.println("[CoreAudit1221SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    // ---------- 测试 ----------

    static void testAuthReloadAndParseFailure() throws Exception {
        Path dir = Files.createTempDirectory("auth1221");
        Path cfg = dir.resolve("auth1221.xml");
        try {
            Files.write(cfg,
                    ("<moduleConfig><params><defaultPolicy value=\"\"/></params>"
                            + "<policies><policy name=\"p1\" user=\"alice\"/></policies>"
                            + "<authModules><module name=\"m1\" policy=\"p1\"/></authModules>"
                            + "<authMsgids><msgid name=\"mid1\" policy=\"p1\"/></authMsgids>"
                            + "<authTags><tag name=\"t1\" policy=\"p1\"/></authTags>"
                            + "</moduleConfig>").getBytes(StandardCharsets.UTF_8));
            AuthHarness1221 h = new AuthHarness1221(cfg.toString());
            h.load();
            boolean initial = h.policySetOf("p1") != null
                    && h.authModulesMap().containsKey("m1")
                    && h.authMsgidsMap().containsKey("mid1")
                    && h.authTagsMap() != null && h.authTagsMap().containsKey("t1");

            // 新配置删掉全部鉴权段：旧表不得残留（尤其已删除策略不得被 reConfig 重新编译生效）
            Files.write(cfg,
                    ("<moduleConfig><params><defaultPolicy value=\"\"/></params></moduleConfig>")
                            .getBytes(StandardCharsets.UTF_8));
            TLMsg r = h.reloadNow();
            boolean clearedOk = r != null && Boolean.TRUE.equals(r.getParam(RESULT))
                    && h.policySetOf("p1") == null
                    && h.policiesMap().isEmpty()
                    && h.authModulesMap().isEmpty()
                    && h.authMsgidsMap().isEmpty()
                    && h.authTagsMap() == null;
            check("1 TLAuthModule reload 删除 <policies>/<authModules>/<authMsgids>/<authTags> 段后旧表不残留",
                    initial && clearedOk);

            // 解析失败（XML 在 policies 之后损坏）：不得激活半截策略；带 fieldsInModule 也不得 NPE
            Path bad = dir.resolve("authBad1221.xml");
            Files.write(bad,
                    ("<moduleConfig><policies><policy name=\"pbad\" user=\"x\"/></policies>"
                            + "<params><broken></moduleConfig>").getBytes(StandardCharsets.UTF_8));
            AuthHarness1221 hb = new AuthHarness1221(bad.toString());
            hb.params = new HashMap<>();
            hb.params.put("fieldsInModule", "");
            boolean threw = false;
            try {
                hb.load();
            } catch (Throwable t) {
                threw = true;
            }
            check("2 TLAuthModule 解析失败不激活半截 policies；fieldsInModule + mconfig null 不 NPE",
                    !threw && hb.policySetOf("pbad") == null
                            && hb.policiesMap() != null && hb.policiesMap().isEmpty()
                            && hb.configMissing());
        } finally {
            deleteRecursively(dir);
        }
    }

    static void testBusLogNoShutdownOnMissingModule() {
        TrackingFactory1221 fac = new TrackingFactory1221("fac1221");
        TLMsgBus bus = new TLMsgBus("bus1221");
        bus.ifLog = false;
        bus.moduleFactory = fac;
        TLMsg reg = bus.getMsg(null, bus.createMsg().setAction("registBus")
                .setParam("destination", "evt1221").setParam("object", "missingSub1221"));
        Echo1221 echo = new Echo1221("echo1221");
        TLMsg reg2 = bus.getMsg(null, bus.createMsg().setAction("registBus")
                .setParam("destination", "evt1221").setParam("object", echo));
        TLMsg r = bus.getMsg(null, new TLMsg().setDestination("evt1221").setAction("ping"));
        boolean busOk = reg != null && Boolean.TRUE.equals(reg.getParam(RESULT))
                && reg2 != null && Boolean.TRUE.equals(reg2.getParam(RESULT))
                && fac.shutdownNegOne == 0
                && r != null && Boolean.TRUE.equals(r.getParam("got"));
        check("3 TLMsgBus onBus 字符串订阅者模块缺失只告警跳过，不 shutdown(-1)；对象订阅者照常应答",
                busOk);

        TLMsgLog log = new TLMsgLog("log1221");
        log.ifLog = false;
        log.moduleFactory = fac;
        TLMsg missing = log.createMsg().setAction("addLogModule")
                .setParam("type", "afterTest").setParam("logModule", "missingLog1221").setParam("maction", "x");
        TLMsg mr = ((TLBaseModule) log).checkMsgAction(null, missing);
        boolean logMissingOk = mr != null && Boolean.FALSE.equals(mr.getParam(RESULT))
                && String.valueOf(mr.getParam("error")).contains("logModule not found")
                && fac.shutdownNegOne == 0;
        log.modules.put("okLog1221", new Echo1221("okLog1221"));
        TLMsg present = log.createMsg().setAction("addLogModule")
                .setParam("type", "afterTest").setParam("logModule", "okLog1221").setParam("maction", "x");
        TLMsg pr = ((TLBaseModule) log).checkMsgAction(null, present);
        boolean logPresentOk = pr != null && pr.getParam(RESULT) == null
                && fac.shutdownNegOne == 0;
        check("4 TLMsgLog addLogModule 日志模块缺失返回 RESULT=false 且不 shutdown(-1)；存在时照旧",
                logMissingOk && logPresentOk);
    }

    static void testAppStartUpFixes() throws Exception {
        AppStartUpHarness1221 app = new AppStartUpHarness1221();
        boolean threw = false;
        try {
            app.startupAct(new TLMsg().setAction("startup"));   // 无 args：旧实现 NPE
        } catch (Throwable t) {
            threw = true;
        }
        check("5 TLAppStartUp startup 动作缺 args 不 NPE", !threw);

        // 静态 shutdown() 未启动应用时不 NPE
        Field appFactoryField = TLAppStartUp.class.getDeclaredField("appFactory");
        appFactoryField.setAccessible(true);
        Field topField = TLAppStartUp.class.getDeclaredField("topFactory");
        topField.setAccessible(true);
        Object savedApp = appFactoryField.get(null);
        Object savedTop = topField.get(null);
        boolean shutdownThrew = false;
        try {
            appFactoryField.set(null, null);
            topField.set(null, null);
            TLAppStartUp.shutdown();
        } catch (Throwable t) {
            shutdownThrew = true;
        } finally {
            appFactoryField.set(null, savedApp);
            topField.set(null, savedTop);
        }
        check("6 TLAppStartUp.shutdown 未启动时不 NPE", !shutdownThrew);

        // runAppByClass：继承共享静态字段的子类走 ThreadLocal 回传；无启动的 main 不回读陈旧静态
        TLObjectFactory sentinel = new TLObjectFactory("sentinel1221", (String) null);
        sentinel.ifLog = false;
        TLObjectFactory stale = new TLObjectFactory("stale1221", (String) null);
        stale.ifLog = false;
        ChildNoField1221.sentinel = sentinel;
        ChildOwnField1221.sentinel = stale;
        Object savedStatic = appFactoryField.get(null);
        try {
            appFactoryField.set(null, stale);   // 模拟"上一个应用残留的静态值"
            Object gotInherited = app.runByClass(ChildNoField1221.class.getName());
            Object gotNoStart = app.runByClass(ChildNoStart1221.class.getName());
            Object gotOwn = app.runByClass(ChildOwnField1221.class.getName());
            boolean ok = gotInherited == sentinel
                    && gotNoStart == null
                    && gotOwn == stale;
            check("7 TLAppStartUp.runAppByClass：继承共享静态字段用 ThreadLocal 回读、不返回陈旧静态值；子类自声明字段照旧",
                    ok);
        } finally {
            appFactoryField.set(null, savedStatic);
        }

        // 异步子应用启动（waitFlag=false）：addAppModules 必须等其完成后才返回（父 runStartMsg 前子应用已注册）
        TLThreadPool pool = new TLThreadPool("tp1221");
        pool.ifLog = false;
        pool.start(null, null);
        TLObjectFactory parentFac = new TLObjectFactory("parentFac1221", (String) null);
        parentFac.ifLog = false;
        TLObjectFactory childSentinel = new TLObjectFactory("childSentinel1221", (String) null);
        childSentinel.ifLog = false;
        ChildAsync1221.sentinel = childSentinel;
        ChildAsync1221.done = false;
        AppStartUpHarness1221 asyncApp = new AppStartUpHarness1221();
        asyncApp.moduleFactory = parentFac;
        asyncApp.modules.put(DEFAULTTHREADPOOL, pool);
        HashMap<String, String> childCfg = new HashMap<>();
        childCfg.put("waitFlag", "false");
        childCfg.put("registAppName", "app1221");
        childCfg.put("startUpclass", ChildAsync1221.class.getName());
        HashMap<String, HashMap<String, String>> mods = new HashMap<>();
        mods.put("asyncChild1221", childCfg);
        asyncApp.setAppModules(mods);
        boolean asyncOk = false;
        try {
            asyncApp.runAddAppModules();
            asyncOk = ChildAsync1221.done;
        } catch (Throwable t) {
            asyncOk = false;
        } finally {
            try {
                ((TLBaseModule) pool).checkMsgAction(null, new TLMsg().setAction(THREADPOOL_SHUTDOWN));
            } catch (Throwable ignored) { }
        }
        check("10 TLAppStartUp waitFlag=false 异步子应用启动：addAppModules 等待完成后才返回", asyncOk);
    }

    static void testParamsCopyOnWriteAndUtils() {
        ParamHarness1221 h = new ParamHarness1221();
        HashMap<String, String> startParams = new HashMap<>();
        startParams.put("k1", "v1");
        h.start(null, startParams);
        boolean startedOk = h.params != null && "v1".equals(h.params.get("k1"));
        startParams.put("k2", "caller");   // 启动后改调用方 Map，不得影响模块参数
        boolean isolated = !h.params.containsKey("k2");
        HashMap<String, String> beforeRef = h.params;
        TLMsg set = h.createMsg().setParam("k3", "v3");
        h.setParamAct(set);
        boolean updated = "v3".equals(h.params.get("k3")) && "v1".equals(h.params.get("k1"))
                && h.params != beforeRef;   // 写时复制：整体替换引用
        check("8 TLBaseModule.params 写时复制：start 拷贝调用方 Map、setParam 替换新 Map 引用",
                startedOk && isolated && updated);

        // TLMsgUtils.msgToSimpleStr：列表首个元素是 TLMsg、后续是普通 Map 时不得 CCE
        TLMsg nested = new TLMsg().setParam("inner", "x");
        ArrayList<Object> list = new ArrayList<>();
        list.add(nested);
        LinkedHashMap<String, Object> mapLike = new LinkedHashMap<>();
        mapLike.put("k", "v");
        list.add(mapLike);   // JSON 往返后常见形态
        TLMsg outer = new TLMsg();
        outer.setParam("items", list);
        boolean simpleOk;
        try {
            String s = TLMsgUtils.msgToSimpleStr(outer);
            simpleOk = s != null && s.contains("inner") && s.contains("k=v");
        } catch (Throwable t) {
            simpleOk = false;
        }
        boolean dataOk = TLDataUtils.getByteParam("12", (byte) 0) == (byte) 12
                && TLDataUtils.getByteParam("bad", (byte) 7) == (byte) 7
                && TLDataUtils.getBooleanParam("1", false)
                && TLDataUtils.getBooleanParam("yes", false)
                && !TLDataUtils.getBooleanParam("false", true);
        check("9 TLMsgUtils.msgToSimpleStr 混合列表不 CCE；TLDataUtils getByteParam/getBooleanParam 字符串口径",
                simpleOk && dataOk);
    }

    static void deleteRecursively(Path p) {
        try (java.util.stream.Stream<Path> walk = Files.walk(p)) {
            walk.sorted(Comparator.reverseOrder()).forEach(x -> {
                try { Files.deleteIfExists(x); } catch (Exception ignored) { }
            });
        } catch (Exception ignored) { }
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
