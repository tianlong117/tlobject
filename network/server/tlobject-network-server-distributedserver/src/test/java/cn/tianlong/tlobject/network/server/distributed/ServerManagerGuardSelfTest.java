package cn.tianlong.tlobject.network.server.distributed;

import cn.tianlong.tlobject.base.TLObjectFactory;

/**
 * network/server/distributed 分析1213 修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：默认 tokenSecret 时 serverManagerModule 拒绝启动。
 * 失败退出码 1。
 */
public class ServerManagerGuardSelfTest {
    /** 无配置的裸工厂：只为满足模块构造器要求，测试不经过工厂派发 */
    static final TLObjectFactory FACTORY = new TLObjectFactory("testFactory", (String) null);

    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        TLServerManagerModule manager = new TLServerManagerModule("serverMgrGuardTest", FACTORY);
        check("1 默认 tokenSecret → serverManagerModule 拒绝启动", manager.init() == null);

        System.out.println("[ServerManagerGuardSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
