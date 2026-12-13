package cn.tianlong.tlobject.modules;

import cn.tianlong.tlobject.base.TLObjectFactory;

import java.util.HashMap;

/**
 * log/common 分析1213 修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：checkIfLog 对 null 级别不 NPE、非法 level 配置回落 INFO、全局下限语义保持。
 * 失败退出码 1。
 */
public class LogLevelGuardSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        TLObjectFactory factory = new TLObjectFactory("testFactory", (String) null);
        TLSimpleLog log = new TLSimpleLog("logLevelTest", factory);

        check("1 checkIfLog null 级别不 NPE", !Boolean.FALSE.equals(log.checkIfLog("m", null, null)));
        check("2 全局 INFO 时 DEBUG 仍被过滤（全局下限不改）",
                Boolean.FALSE.equals(log.checkIfLog("m", LogLevel.DEBUG, null)));
        check("3 全局 INFO 时 INFO 通过", Boolean.TRUE.equals(log.checkIfLog("m", LogLevel.INFO, null)));

        HashMap<String, String> params = new HashMap<>();
        params.put("level", "bogus-level");
        TLSimpleLog bad = new TLSimpleLog("logLevelBadTest", factory);
        bad.start(null, params);
        check("4 非法 level 配置回落 INFO（不抛异常）", bad.syslogLevel == LogLevel.INFO);

        System.out.println("[LogLevelGuardSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
