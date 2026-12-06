package cn.tianlong.tlobject.modules;

import cn.tianlong.tlobject.base.TLMsg;

import java.util.HashMap;

/**
 * 日志模块 ifLog 不变式自测（runnable main，无 JUnit——仓库惯例）。
 * configure() 顺序改为 initProperty → setSystemParams 后，commonParams 注入的
 * ifLog=true 会覆盖 initProperty 里的复位；TLBaseLog.configure() 必须最后兜底为 false。
 */
public class TLBaseLogIfLogSelfTest {
    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        HashMap<String, String> params = new HashMap<>();
        params.put("ifLog", "true");                 // 模拟 commonParams
        params.put("familyName", "selfTest:fakeLog");
        params.put("level", "error");

        FakeLog log = new FakeLog("fakeLog");
        log.start(null, params);
        check("commonParams ifLog=true 时日志模块仍为 false", !log.loggingEnabled());
        check("日志模块 level 参数仍生效", log.sysLevel() == LogLevel.ERROR);

        // 模拟 reloadConfig 路径：再次 configure 仍必须兜底
        params.put("ifLog", "true");
        log.reconfigure();
        check("再次 configure 后 ifLog 仍为 false", !log.loggingEnabled());

        // 运行时 openLog 动作仍可显式打开（不被 configure 影响）
        log.openLogCmd();
        check("openLog 可显式打开", log.loggingEnabled());

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    static class FakeLog extends TLBaseLog {
        FakeLog(String name) { super(name); }
        boolean loggingEnabled() { return ifLog; }
        LogLevel sysLevel() { return syslogLevel; }
        void reconfigure() { configure(); }
        void openLogCmd() { checkMsgAction(null, new TLMsg().setAction("openLog")); }
        @Override protected Object setConfig() { return null; }
        @Override protected void setLog0(String content, LogLevel logLevel) { }
    }

    private static void check(String desc, boolean ok) {
        if (ok) { passed++; System.out.println("[PASS] " + desc); }
        else { failed++; System.out.println("[FAIL] " + desc); }
    }
}
