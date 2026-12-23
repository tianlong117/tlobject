package cn.tianlong.tlobject.base;

import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.modules.TLAppStartUp;
import cn.tianlong.tlobject.modules.TLMsgBroadCast;
import cn.tianlong.tlobject.modules.TLMsgScanner;
import cn.tianlong.tlobject.modules.TLMsgTaskConsole;
import cn.tianlong.tlobject.modules.TLSessionData;
import cn.tianlong.tlobject.modules.TLThreadPool;
import cn.tianlong.tlobject.utils.TLDataUtils;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static cn.tianlong.tlobject.base.TLParamString.*;

/**
 * 核心分析1223-1.txt 核实修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：TLAppStartUp 异步子应用等待超时、静态字段在 runStartMsg 前恢复、topFactory 仅根应用成功后绑定/刷新、
 * TLMsgTaskConsole 写时复制、TLMsgBroadCast 不遮蔽未实例化真实模块、TLSessionData 停止标志、
 * TLMsgScanner 空密码不锁死。
 */
public class CoreAudit1223_1SelfTest {
    static int pass = 0, fail = 0;

    // ==================== 辅助类 ====================

    static class Harness12231 extends TLBaseModule {
        Harness12231(String n) {
            super(n);
            ifLog = false;
        }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
    }

    // ---------- TLAppStartUp ----------

    static class StartupHarness12231 extends TLAppStartUp {
        final List<TLObjectFactory> seenInRunStartMsg = new ArrayList<>();
        final List<TLObjectFactory> seenInRun = new ArrayList<>();
        final List<String> logs = new CopyOnWriteArrayList<>();
        boolean throwInRun = false;

        StartupHarness12231(String n) {
            super(n);
            ifLog = false;
        }
        @Override public void runStartMsg() {
            seenInRunStartMsg.add(readStaticFactory("appFactory"));
            super.runStartMsg();
        }
        @Override protected void run() {
            seenInRun.add(readStaticFactory("appFactory"));
            if (throwInRun)
                throw new RuntimeException("boom12231");
        }
        @Override public void putLog(String content, LogLevel logLevel) {
            logs.add(logLevel + ":" + content);
        }
        @Override public void putLog(String content, LogLevel logLevel, String tag) {
            logs.add(logLevel + ":" + content);
        }
        void setParamsMap(HashMap<String, String> p) { this.params = p; }
        void setAppModules(HashMap<String, HashMap<String, String>> mods) { this.appModules = mods; }
        void addPool(TLBaseModule pool) { this.modules.put(DEFAULTTHREADPOOL, pool); }
        void callAddAppModules() throws Exception {
            Method m = TLAppStartUp.class.getDeclaredMethod("addAppModules");
            m.setAccessible(true);
            m.invoke(this);
        }
    }

    /** 同步子应用：main 改写共享静态 appFactory 与 LAST_STARTED_FACTORY，模拟子应用污染 */
    public static class ChildOverwriteStatics12231 extends TLAppStartUp {
        static volatile TLObjectFactory childSentinel;
        public static void main(String[] args) {
            setStaticFactory("appFactory", childSentinel);
            setLastStarted(childSentinel);
        }
    }

    /** 异步慢启动子应用：startModule 睡眠一段时间 */
    public static class SlowChild12231 extends TLAppStartUp {
        static volatile long sleepMs = 800;
        static volatile boolean done = false;
        static volatile TLObjectFactory sentinel;
        public static TLObjectFactory startModule(String[] args) {
            try { Thread.sleep(sleepMs); } catch (InterruptedException ignored) { }
            done = true;
            return sentinel;
        }
    }

    // ---------- TLMsgTaskConsole ----------

    static class ConsoleHarness12231 extends TLMsgTaskConsole {
        ConsoleHarness12231() {
            super("console12231");
            ifLog = false;
        }
        void initWith(HashMap<String, String> p) {
            params = p;
            initProperty();
        }
        HashMap<String, String> currentParams() { return params; }
    }

    // ---------- TLMsgBroadCast ----------

    public static class BroadcastTarget12231 extends TLBaseModule {
        public BroadcastTarget12231(String name) {
            super(name);
            ifLog = false;
        }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
    }

    static class BroadcastHarness12231 extends TLMsgBroadCast {
        BroadcastHarness12231(String n, TLObjectFactory f) {
            super(n, f);
            ifLog = false;
        }
        TLMsg act(Object fromWho, TLMsg m) { return checkMsgAction(fromWho, m); }
        boolean hasLocalModule(String key) { return modules.containsKey(key); }
        ArrayList<TLMsg> listOf(String type) { return receivers.get(type); }
    }

    // ---------- TLSessionData ----------

    static class SessionHarness12231 extends TLSessionData {
        SessionHarness12231() {
            super("sd12231");
            ifLog = false;
            params = new HashMap<>();
            params.put("delay", "5");
        }
        void startLoop() { checkTask(); }
        boolean loopRunning() { return checkThread != null; }
        boolean stopped() { return ifStop; }
    }

    // ---------- TLMsgScanner ----------

    static class ScannerHarness12231 extends TLMsgScanner {
        ScannerHarness12231(String n) {
            super(n);
            ifLog = false;
        }
        void initWith(HashMap<String, String> p) {
            params = p;
            initProperty();
        }
        boolean loginState() { return ifLogin; }
        boolean checkLoginInput(String input) throws Exception {
            Method m = TLMsgScanner.class.getDeclaredMethod("checkLogin", String.class);
            m.setAccessible(true);
            return (Boolean) m.invoke(this, input);
        }
    }

    // ==================== 反射辅助 ====================

    static TLObjectFactory readStaticFactory(String fieldName) {
        try {
            Field f = TLAppStartUp.class.getDeclaredField(fieldName);
            f.setAccessible(true);
            return (TLObjectFactory) f.get(null);
        } catch (Exception e) {
            return null;
        }
    }

    static void setStaticFactory(String fieldName, TLObjectFactory factory) {
        try {
            Field f = TLAppStartUp.class.getDeclaredField(fieldName);
            f.setAccessible(true);
            f.set(null, factory);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @SuppressWarnings("unchecked")
    static void setLastStarted(TLObjectFactory factory) {
        try {
            Field f = TLAppStartUp.class.getDeclaredField("LAST_STARTED_FACTORY");
            f.setAccessible(true);
            ThreadLocal<TLObjectFactory> tl = (ThreadLocal<TLObjectFactory>) f.get(null);
            tl.set(factory);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    static String subAppMarkerKey() throws Exception {
        Field f = TLAppStartUp.class.getDeclaredField("SUB_APP_STARTUP_FLAG");
        f.setAccessible(true);
        return (String) f.get(null);
    }

    // ==================== main ====================

    public static void main(String[] args) throws Exception {
        testAsyncSubAppTimeout();
        testStartupStaticRestoreAndTopFactory();
        testTaskConsoleCopyOnWrite();
        testBroadcastNoShadowRealModule();
        testSessionDataStop();
        testScannerEmptyPassword();
        System.out.println("[CoreAudit1223_1SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testAsyncSubAppTimeout() throws Exception {
        TLThreadPool pool = new TLThreadPool("tp12231");
        pool.ifLog = false;
        pool.start(null, null);
        TLObjectFactory parentFac = new TLObjectFactory("parentFac12231", (String) null);
        parentFac.ifLog = false;
        TLObjectFactory childSentinel = new TLObjectFactory("childSentinel12231", (String) null);
        childSentinel.ifLog = false;

        SlowChild12231.sleepMs = 800;
        SlowChild12231.done = false;
        SlowChild12231.sentinel = childSentinel;

        StartupHarness12231 app = new StartupHarness12231("asyncTimeout12231");
        app.moduleFactory = parentFac;
        app.addPool(pool);
        HashMap<String, String> params = new HashMap<>();
        params.put("asyncAppStartTimeoutMs", "100");
        app.setParamsMap(params);
        HashMap<String, String> childCfg = new HashMap<>();
        childCfg.put("waitFlag", "false");
        childCfg.put("registAppName", "asyncTimeout12231");
        childCfg.put("startUpclass", SlowChild12231.class.getName());
        HashMap<String, HashMap<String, String>> mods = new HashMap<>();
        mods.put("slowChild12231", childCfg);
        app.setAppModules(mods);

        boolean timeoutOk = false;
        boolean logOk = false;
        try {
            long t0 = System.currentTimeMillis();
            app.callAddAppModules();
            long elapsed = System.currentTimeMillis() - t0;
            timeoutOk = elapsed < 600;
            for (String l : app.logs)
                if (l.contains("超时")) logOk = true;
        } catch (Throwable t) {
            timeoutOk = false;
        } finally {
            try {
                pool.getMsg(null, new TLMsg().setAction(THREADPOOL_SHUTDOWN));
            } catch (Throwable ignored) { }
        }

        // 失败日志级别：不存在的子应用类应记录 ERROR（不再是 DEBUG）
        StartupHarness12231 bad = new StartupHarness12231("badChild12231");
        bad.moduleFactory = parentFac;
        HashMap<String, String> badCfg = new HashMap<>();
        badCfg.put("waitFlag", "true");
        badCfg.put("startUpclass", "no.such.Class12231");
        HashMap<String, HashMap<String, String>> badMods = new HashMap<>();
        badMods.put("bad12231", badCfg);
        bad.setAppModules(badMods);
        boolean errLog = false;
        try {
            bad.callAddAppModules();
            for (String l : bad.logs)
                if (l.startsWith("ERROR:") && l.contains("无法加载模块")) errLog = true;
        } catch (Throwable ignored) { }

        check("1 TLAppStartUp 异步子应用等待超时（可配 asyncAppStartTimeoutMs）并 WARN 继续；加载失败日志 ERROR",
                timeoutOk && logOk && errLog);
    }

    static void testStartupStaticRestoreAndTopFactory() throws Exception {
        TLObjectFactory savedApp = readStaticFactory("appFactory");
        TLObjectFactory savedTop = readStaticFactory("topFactory");
        List<File> dirs = new ArrayList<>();
        List<TLObjectFactory> factories = new ArrayList<>();
        boolean ok = true;
        try {
            setStaticFactory("topFactory", null);
            setStaticFactory("appFactory", null);

            TLObjectFactory childSentinel = new TLObjectFactory("childSentinel12231b", (String) null);
            childSentinel.ifLog = false;
            ChildOverwriteStatics12231.childSentinel = childSentinel;

            File dir1 = createAppDir("root12231a", true);
            dirs.add(dir1);
            StartupHarness12231 h1 = new StartupHarness12231("root1_12231");
            TLObjectFactory f1 = h1.startup(argsMapFor(dir1, "root12231a"));
            factories.add(f1);
            boolean restoreBeforeRunStart = f1 != null
                    && h1.seenInRunStartMsg.size() == 1 && h1.seenInRunStartMsg.get(0) == f1
                    && h1.seenInRun.size() == 1 && h1.seenInRun.get(0) == f1
                    && readStaticFactory("appFactory") == f1;
            boolean topBoundAfterSuccess = f1 != null && readStaticFactory("topFactory") == f1;

            // 同 JVM 顺序启动第二个根应用：topFactory 刷新为新根应用
            File dir2 = createAppDir("root12231b", false);
            dirs.add(dir2);
            StartupHarness12231 h2 = new StartupHarness12231("root2_12231");
            TLObjectFactory f2 = h2.startup(argsMapFor(dir2, "root12231b"));
            factories.add(f2);
            boolean topRefreshed = f2 != null && f2 != f1 && readStaticFactory("topFactory") == f2;

            // 根应用启动失败（run 抛异常）：topFactory 保持原值，不绑定失败工厂
            File dir3 = createAppDir("root12231c", false);
            dirs.add(dir3);
            StartupHarness12231 h3 = new StartupHarness12231("root3_12231");
            h3.throwInRun = true;
            boolean threw = false;
            TLObjectFactory f3 = null;
            try {
                f3 = h3.startup(argsMapFor(dir3, "root12231c"));
                if (f3 != null) factories.add(f3);
            } catch (RuntimeException expected) {
                threw = true;
            }
            boolean failedNotBound = threw && readStaticFactory("topFactory") == f2;

            // 子应用启动标记：子应用成功后不覆盖 topFactory
            File dir4 = createAppDir("child12231d", false);
            dirs.add(dir4);
            StartupHarness12231 h4 = new StartupHarness12231("child4_12231");
            HashMap<String, String> subArgs = argsMapFor(dir4, "child12231d");
            subArgs.put(subAppMarkerKey(), "true");
            TLObjectFactory f4 = h4.startup(subArgs);
            factories.add(f4);
            boolean subNotBind = f4 != null && readStaticFactory("topFactory") == f2;

            ok = restoreBeforeRunStart && topBoundAfterSuccess && topRefreshed
                    && failedNotBound && subNotBind;
        } catch (Throwable t) {
            ok = false;
            System.out.println("testStartupStaticRestoreAndTopFactory exception: " + t);
            t.printStackTrace();
        } finally {
            for (TLObjectFactory f : factories) {
                try { if (f != null) f.destroyModule(); } catch (Throwable ignored) { }
            }
            setStaticFactory("appFactory", savedApp);
            setStaticFactory("topFactory", savedTop);
            for (File d : dirs) deleteRecursively(d.toPath());
        }
        check("2 TLAppStartUp 静态字段在 runStartMsg 前恢复；topFactory 仅根应用成功后绑定/顺序刷新/失败不绑/子应用不覆盖",
                ok);
    }

    static File createAppDir(String name, boolean withChild) throws Exception {
        File dir = Files.createTempDirectory("app12231_" + name).toFile();
        String factoryXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<moduleConfig>\n"
                + "  <params><ifLog value=\"false\"/></params>\n"
                + "  <commonParams><ifLog value=\"false\"/></commonParams>\n"
                + "</moduleConfig>\n";
        Files.write(new File(dir, "moduleFactory_config.xml").toPath(),
                factoryXml.getBytes(StandardCharsets.UTF_8));
        String child = withChild
                ? "    <app name=\"child12231\" waitFlag=\"true\" startUpclass=\""
                        + ChildOverwriteStatics12231.class.getName() + "\"/>\n"
                : "";
        String appXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<appConfig>\n"
                + "  <appModules>\n"
                + child
                + "  </appModules>\n"
                + "</appConfig>\n";
        Files.write(new File(dir, "app_config.xml").toPath(),
                appXml.getBytes(StandardCharsets.UTF_8));
        return dir;
    }

    static HashMap<String, String> argsMapFor(File dir, String appName) {
        HashMap<String, String> m = new HashMap<>();
        m.put("configPath", dir.getAbsolutePath() + File.separator);
        m.put("factoryConfigFile", "moduleFactory_config.xml");
        m.put("configFile", "app_config.xml");
        m.put("appName", appName);
        return m;
    }

    static void testTaskConsoleCopyOnWrite() {
        ConsoleHarness12231 h = new ConsoleHarness12231();
        HashMap<String, String> original = new HashMap<>();
        original.put("msgTaskModule", "msgTask12231");
        h.initWith(original);
        HashMap<String, String> current = h.currentParams();
        boolean copied = current != original
                && !original.containsKey("defaultModule")
                && !original.containsKey("defaultAction")
                && "console12231".equals(current.get("defaultModule"))
                && "console".equals(current.get("defaultAction"))
                && "msgTask12231".equals(current.get("msgTaskModule"));
        check("3 TLMsgTaskConsole.initProperty 写时复制：不改传入 params 表，副本含默认模块/动作",
                copied);
    }

    static void testBroadcastNoShadowRealModule() {
        TLObjectFactory fac = new TLObjectFactory("bcFac12231", (String) null);
        fac.ifLog = false;
        HashMap<String, String> cfg = new HashMap<>();
        cfg.put(MODULE_CLASSFILE, BroadcastTarget12231.class.getName());
        fac.modulesClass.put("realRecv12231", cfg);

        BroadcastHarness12231 bc = new BroadcastHarness12231("bc12231", fac);
        Harness12231 sender = new Harness12231("sender12231");
        TLMsg regReal = new TLMsg()
                .setAction(MSGBROADCAST_REGISTRECEIVER)
                .setParam(MSGBROADCAST_P_MESSAGETYPE, "t12231")
                .setParam(MSGBROADCAST_P_RECEIVEACTION, "onEvt")
                .setParam(MSGBROADCAST_P_RECEIVER, "realRecv12231");
        TLMsg r1 = bc.act(sender, regReal);
        ArrayList<TLMsg> list1 = bc.listOf("t12231");
        boolean realOk = r1 != null && Boolean.TRUE.equals(r1.getParam(RESULT))
                && !bc.hasLocalModule("realRecv12231")
                && list1 != null && list1.size() == 1
                && "realRecv12231".equals(list1.get(0).getDestination())
                && "onEvt".equals(list1.get(0).getAction());

        // 工厂不存在的名字仍保留"别名登记发送者自己"的旧语义
        TLMsg regAlias = new TLMsg()
                .setAction(MSGBROADCAST_REGISTRECEIVER)
                .setParam(MSGBROADCAST_P_MESSAGETYPE, "t12231")
                .setParam(MSGBROADCAST_P_RECEIVEACTION, "onEvt")
                .setParam(MSGBROADCAST_P_RECEIVER, "noSuchModule12231");
        TLMsg r2 = bc.act(sender, regAlias);
        ArrayList<TLMsg> list2 = bc.listOf("t12231");
        boolean aliasOk = r2 != null && Boolean.TRUE.equals(r2.getParam(RESULT))
                && bc.hasLocalModule("noSuchModule12231")
                && list2 != null && list2.size() == 2;
        check("4 TLMsgBroadCast 具名接收者对应工厂配置但未实例化时不缓存发送者别名（不遮蔽），不存在的名字保留别名回退",
                realOk && aliasOk);
    }

    static void testSessionDataStop() throws Exception {
        SessionHarness12231 h = new SessionHarness12231();
        Thread t = new Thread(h::startLoop, "sd-loop12231");
        t.setDaemon(true);
        t.start();
        long end = System.currentTimeMillis() + 2000;
        while (!h.loopRunning() && System.currentTimeMillis() < end) {
            Thread.sleep(10);
        }
        boolean running = h.loopRunning();
        long t0 = System.currentTimeMillis();
        h.getMsg(h, h.createMsg().setAction(MODULE_DESTROY));
        t.join(2000);
        long elapsed = System.currentTimeMillis() - t0;
        boolean ok = running && !t.isAlive() && elapsed < 1500 && h.stopped();
        check("5 TLSessionData 监听循环有显式停止标志，destroy 中断线程后立即退出", ok);
    }

    static void testScannerEmptyPassword() throws Exception {
        ScannerHarness12231 empty = new ScannerHarness12231("scanEmpty12231");
        HashMap<String, String> p1 = new HashMap<>();
        p1.put("passwd", "");
        empty.initWith(p1);
        boolean emptyOk = empty.loginState() && empty.checkLoginInput("anything");

        ScannerHarness12231 withPwd = new ScannerHarness12231("scanPwd12231");
        HashMap<String, String> p2 = new HashMap<>();
        p2.put("passwd", "secret");
        withPwd.initWith(p2);
        // checkLogin 返回 false 表示该行已被登录流程消费（密码错误或登录成功都返回 false，靠状态区分）
        boolean pwdOk = !withPwd.loginState()
                && !withPwd.checkLoginInput("wrong")
                && !withPwd.loginState()
                && !withPwd.checkLoginInput("secret")
                && withPwd.loginState();
        check("6 TLMsgScanner 空密码视为未设置（不锁死）；非空密码登录校验保持", emptyOk && pwdOk);
    }

    static void deleteRecursively(java.nio.file.Path p) {
        try (java.util.stream.Stream<java.nio.file.Path> walk = Files.walk(p)) {
            walk.sorted(Comparator.reverseOrder()).forEach(x -> {
                try { Files.deleteIfExists(x); } catch (Exception ignored) { }
            });
        } catch (Exception ignored) { }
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
