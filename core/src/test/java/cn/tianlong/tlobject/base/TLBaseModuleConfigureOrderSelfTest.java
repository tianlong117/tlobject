package cn.tianlong.tlobject.base;

import cn.tianlong.tlobject.modules.LogLevel;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;

/**
 * configure() 顺序自测（runnable main，无 JUnit——仓库惯例）。
 * 验证：initProperty() 先于 setSystemParams() 后，模块 own 配置的系统参数首次启动即生效；
 * displayName/summary 统一设置路径正常。
 * 日志模块 ifLog 不变式见 log/common 的 TLBaseLogIfLogSelfTest（core 不能依赖 log 模块）。
 */
public class TLBaseModuleConfigureOrderSelfTest {
    private static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        // 1) 模块 own <params> 里的系统参数，首次 start 即生效（旧顺序会漏掉）
        File cfg = writeTemp("order", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<moduleConfig><params>"
                + "<ifLog value=\"false\"/>"
                + "<loglevel value=\"debug\"/>"
                + "<displayName value=\"顺序测试模块\"/>"
                + "<summary value=\"验证配置顺序\"/>"
                + "</params></moduleConfig>\n");
        ProbeModule own = new ProbeModule("orderModule", cfg.getAbsolutePath());
        own.start(cfg.getAbsolutePath(), null);
        check("own 配置 ifLog=false 首次生效", !own.loggingEnabled());
        check("own 配置 loglevel=DEBUG 首次生效", own.level() == LogLevel.DEBUG);
        check("own 配置 displayName 生效", "顺序测试模块".equals(own.getDisplayName()));
        check("own 配置 summary 生效", "验证配置顺序".equals(own.getSummary()));

        // 2) 创建参数（工厂 cparams）里的系统参数仍然生效
        HashMap<String, String> startParams = new HashMap<>();
        startParams.put("ifLog", "true");
        startParams.put("loglevel", "warn");
        startParams.put("displayName", "创建参数模块");
        ProbeModule fromStart = new ProbeModule("startModule", null);
        fromStart.start(null, startParams);
        check("创建参数 ifLog=true 生效", fromStart.loggingEnabled());
        check("创建参数 loglevel=WARN 生效", fromStart.level() == LogLevel.WARN);
        check("创建参数 displayName 生效", "创建参数模块".equals(fromStart.getDisplayName()));

        // 3) 异步日志线程池未注册时必须降级同步：
        //    否则 putMsg(池名) 会现场 getModule 创建池，池创建日志又回到这里 → StackOverflow
        FakeFactory factory = new FakeFactory();
        factory.logRegistered = true;
        ProbeModule logProbe = new ProbeModule("logProbe", null);
        logProbe.ifLog = true;
        logProbe.defaultLoglevel = LogLevel.DEBUG;
        logProbe.logWait = false;
        logProbe.moduleFactory = factory;

        logProbe.lastLogDispatch = null;
        factory.poolRegistered = false;
        logProbe.putLog("boom", LogLevel.DEBUG, "guard", true, null, "logProbe");
        check("日志池未注册降级同步", logProbe.lastLogDispatch != null
                && TLParamString.LOG_PUTLOG.equals(logProbe.lastLogDispatch.getAction()));

        logProbe.lastLogDispatch = null;
        factory.poolRegistered = true;
        logProbe.putLog("boom", LogLevel.DEBUG, "guard", true, null, "logProbe");
        check("日志池已注册恢复异步", logProbe.lastLogDispatch != null
                && "log".equals(logProbe.lastLogDispatch.getAction())
                && TLParamString.DEFAULTLOGTTHREADPOOL.equals(
                        logProbe.lastLogDispatch.getSystemParam(TLParamString.THREADPOOLNAME)));

        logProbe.lastLogDispatch = null;
        factory.poolRegistered = false;
        logProbe.putLog("boom", LogLevel.DEBUG, "guard", true, "customPool", "logProbe");
        check("自定义池未注册也降级同步", logProbe.lastLogDispatch != null
                && TLParamString.LOG_PUTLOG.equals(logProbe.lastLogDispatch.getAction()));

        cfg.delete();
        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    static class ProbeModule extends TLBaseModule {
        TLMsg lastLogDispatch;
        ProbeModule(String name, String configFile) { super(name, configFile); }
        boolean loggingEnabled() { return ifLog; }
        LogLevel level() { return defaultLoglevel; }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
            lastLogDispatch = msg;
            return createMsg();
        }
        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
    }

    /** 只模拟 containsModule 的工厂，不启动、不解析配置。 */
    static class FakeFactory extends TLObjectFactory {
        boolean logRegistered;
        boolean poolRegistered;
        FakeFactory() { super("fakeFactory", "fakeFactory_config.xml", "."); }
        @Override public boolean containsModule(String moduleName) {
            if (TLParamString.DEFAULTLOG.equals(moduleName)) return logRegistered;
            if (TLParamString.DEFAULTLOGTTHREADPOOL.equals(moduleName)
                    || "customPool".equals(moduleName)) return poolRegistered;
            return true;
        }
    }

    private static File writeTemp(String prefix, String content) throws Exception {
        File file = File.createTempFile(prefix, ".xml");
        Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static void check(String desc, boolean ok) {
        if (ok) { passed++; System.out.println("[PASS] " + desc); }
        else { failed++; System.out.println("[FAIL] " + desc); }
    }
}
