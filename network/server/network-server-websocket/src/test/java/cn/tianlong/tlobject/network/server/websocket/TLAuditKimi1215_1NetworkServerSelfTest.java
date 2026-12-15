package cn.tianlong.tlobject.network.server.websocket;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;

/**
 * kimi消息对象分析1215-1 核实修复自测（network/server 部分，runnable main）。
 * 覆盖：网关 default 返回父类结果、setServiceMsgid 去重/更新清理、用户通道重复登录去重与登出清理、
 * 二进制多目标发送含失效/null 通道时不虚报成功。
 */
public class TLAuditKimi1215_1NetworkServerSelfTest {
    static int pass = 0, fail = 0;
    static final TLObjectFactory FACTORY = new TLObjectFactory("kimi1215_1NetServerFactory", (String) null);

    static class ProbeGateway extends TLServiceGateWayClientMsgHandler {
        ProbeGateway() { super("gwProbe", FACTORY); ifLog = false; }
        @Override protected TLMsg fromClient(Object fromWho, TLMsg msg) {
            return createMsg().setParam("probe", "ok");
        }
        java.util.Map<String, java.util.concurrent.CopyOnWriteArrayList<String>> map() {
            return msgidToChannel;
        }
    }

    static class ProbeUserManager extends TLUserManagerModule {
        ProbeUserManager() { super("umProbe", FACTORY); ifLog = false; }
        void add(String u, String ch, String ip) { addUserChannel(u, "src", ch, ip); }
        String logout(String ch) { return logoutByChannel(ch); }
        boolean binarySendToList(java.util.List list, byte[] buf) { return putBinaryToChannel(list, buf); }
    }

    static Channel proxyChannel(boolean active, boolean writable) {
        ChannelFuture future = (ChannelFuture) Proxy.newProxyInstance(
                TLAuditKimi1215_1NetworkServerSelfTest.class.getClassLoader(),
                new Class<?>[]{ChannelFuture.class},
                (p, m, a) -> defaultValue(m.getReturnType()));
        return (Channel) Proxy.newProxyInstance(
                TLAuditKimi1215_1NetworkServerSelfTest.class.getClassLoader(),
                new Class<?>[]{Channel.class},
                (p, m, a) -> {
                    switch (m.getName()) {
                        case "isActive": return active;
                        case "isWritable": return writable;
                        case "writeAndFlush": return future;
                        case "toString": return "proxyChannel(" + active + ")";
                        default: return defaultValue(m.getReturnType());
                    }
                });
    }

    static Object defaultValue(Class<?> rt) {
        if (rt == boolean.class) return false;
        if (rt == int.class) return 0;
        if (rt == long.class) return 0L;
        if (rt == double.class) return 0d;
        if (rt == float.class) return 0f;
        if (rt == short.class) return (short) 0;
        if (rt == byte.class) return (byte) 0;
        if (rt == char.class) return '\0';
        return null;
    }

    public static void main(String[] args) {
        testGatewayDefaultReturnAndMsgids();
        testUserChannelDedupe();
        testBinarySendFlags();
        System.out.println("[TLAuditKimi1215_1NetworkServerSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testGatewayDefaultReturnAndMsgids() {
        ProbeGateway gw = new ProbeGateway();
        TLMsg ret = gw.checkMsgAction(null, gw.createMsg().setAction("someUnknownAction"));
        check("1 网关 default 分支返回父类 checkMsgAction 结果（不再丢成 null）",
                ret != null && "ok".equals(ret.getParam("probe")));

        ArrayList<String> ids1 = new ArrayList<>(Arrays.asList("m1", "m2"));
        gw.checkMsgAction(null, gw.createMsg().setAction("setServiceMsgid")
                .setParam("channel", "ch1").setParam("msgids", ids1));
        gw.checkMsgAction(null, gw.createMsg().setAction("setServiceMsgid")
                .setParam("channel", "ch1").setParam("msgids", ids1));
        check("2 同 channel 重复注册同一 msgid 不重复追加",
                gw.map().get("m1") != null && gw.map().get("m1").size() == 1);
        ArrayList<String> ids2 = new ArrayList<>(Arrays.asList("m2"));
        gw.checkMsgAction(null, gw.createMsg().setAction("setServiceMsgid")
                .setParam("channel", "ch1").setParam("msgids", ids2));
        check("3 更新 msgid 列表后旧 msgid 被撤销、新列表保留",
                !gw.map().containsKey("m1") && gw.map().containsKey("m2") && gw.map().get("m2").size() == 1);
        gw.checkMsgAction(null, gw.createMsg().setAction("onLogout").setParam("channel", "ch1"));
        check("4 登出后清理该 channel 的所有 msgid 映射", gw.map().isEmpty());
    }

    static void testUserChannelDedupe() {
        ProbeUserManager um = new ProbeUserManager();
        um.add("u1", "ch1", "1.1.1.1");
        um.add("u1", "ch1", "1.1.1.2");
        check("5 同一 channel 重复登录只保留一条用户通道",
                um.usersInfo.get("u1") != null && um.usersInfo.get("u1").size() == 1
                        && "1.1.1.2".equals(um.usersInfo.get("u1").get(0).get("ip")));
        um.add("u1", "ch2", "2.2.2.2");
        check("6 新 channel 正常追加", um.usersInfo.get("u1").size() == 2);
        um.logout("ch1");
        check("7 logoutByChannel 清掉对应通道且不误删其它通道",
                um.channelToUser.get("ch1") == null
                        && um.usersInfo.get("u1") != null && um.usersInfo.get("u1").size() == 1
                        && "ch2".equals(um.usersInfo.get("u1").get(0).get("channel")));
        um.logout("ch2");
        check("8 最后一个通道登出后用户记录移除", !um.usersInfo.containsKey("u1") && um.channelToUser.isEmpty());
    }

    static void testBinarySendFlags() {
        ProbeUserManager um = new ProbeUserManager();
        byte[] buf = new byte[]{1, 2, 3};
        Channel active = proxyChannel(true, true);
        Channel dead = proxyChannel(false, true);
        ArrayList<Channel> mixed = new ArrayList<>();
        mixed.add(active);
        mixed.add(dead);
        check("9 有效+失效混合目标：失效通道没写出不能返回成功", !um.binarySendToList(mixed, buf));
        ArrayList<Channel> nullMix = new ArrayList<>();
        nullMix.add(active);
        nullMix.add(null);
        check("10 含 null 通道时不能返回成功", !um.binarySendToList(nullMix, buf));
        ArrayList<Channel> allActive = new ArrayList<>();
        allActive.add(active);
        check("11 全部有效目标返回成功", um.binarySendToList(allActive, buf));
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
