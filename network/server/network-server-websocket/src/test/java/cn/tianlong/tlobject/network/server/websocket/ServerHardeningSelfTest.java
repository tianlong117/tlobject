package cn.tianlong.tlobject.network.server.websocket;

import cn.tianlong.tlobject.base.TLObjectFactory;

import static cn.tianlong.tlobject.base.TLParamString.WEBSOCKET_P_BINARYSESSION;

/**
 * network/server/websocket 分析1213 修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：默认 tokenSecret + token 认证时 userManagerModule 拒绝启动、文件结束回包类型守卫。
 * 失败退出码 1。
 */
public class ServerHardeningSelfTest {
    /** 无配置的裸工厂：只为满足模块构造器要求，测试不经过工厂派发 */
    static final TLObjectFactory FACTORY = new TLObjectFactory("testFactory", (String) null);

    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        TLUserManagerModule userMgr = new TLUserManagerModule("userMgrGuardTest", FACTORY);
        userMgr.userType = "token";
        check("1 默认 tokenSecret + token 认证 → userManagerModule 拒绝启动", userMgr.init() == null);

        TLClientMsgHandler handler = new TLClientMsgHandler("handlerGuardTest", FACTORY);
        boolean ok;
        try {
            handler.receiveFileOver(handler.createMsg().setParam(WEBSOCKET_P_BINARYSESSION, "abc"));
            ok = true;
        } catch (ClassCastException e) {
            ok = false;
        }
        check("2 String 会话号不抛 ClassCastException", ok);

        System.out.println("[ServerHardeningSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
