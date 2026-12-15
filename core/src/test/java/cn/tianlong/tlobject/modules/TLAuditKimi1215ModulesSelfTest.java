package cn.tianlong.tlobject.modules;

import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.base.TLParamString;
import cn.tianlong.tlobject.utils.TLMsgUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * kimi消息对象分析1215 核实修复自测（modules/工具层部分，runnable main，无 JUnit）。
 * 覆盖：SessionData 幽灵计时项、复用池回绕/容量/计数、BlockingQueue 异常不杀 worker/重启保消息/
 * destroy 拒绝入队、ModulePool makePool 上限、MsgBus 订阅一致性、广播补发异步、
 * WebSocket action+msgid 往返、TLMsg copy nowObject。
 * 失败退出码 1。
 */
public class TLAuditKimi1215ModulesSelfTest implements TLParamString {
    private static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        testSessionDataGhostTimer();
        testReusedPoolWrapAndCapacity();
        testReusedPoolShutdownCounters();
        testBlockingQueueWorkerSurvivesAndLifecycle();
        testModulePoolMakePoolLimit();
        testMsgBusSubscriberConsistency();
        testBroadcastReplayAsync();
        testWebsocketActionWithMsgId();
        testMsgCopyNowObject();
        System.out.println("[TLAuditKimi1215ModulesSelfTest] pass=" + passed + " fail=" + failed);
        if (failed > 0) System.exit(1);
    }

    // ==================== 辅助类 ====================

    public static class QQueue extends TLMsgBlockingQueue {
        QQueue(String name) { super(name); }
        void quiet() { ifLog = false; }
        void putLocal(String name, IObject module) { modules.put(name, module); }
    }

    static class StubObj implements IObject {
        final String name;
        final AtomicInteger calls = new AtomicInteger();
        volatile boolean throwFirst;
        StubObj(String name) { this.name = name; }
        @Override public String getName() { return name; }
        @Override public TLMsg putMsg(IObject toWho, TLMsg msg) { return getMsg(toWho, msg); }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            int n = calls.incrementAndGet();
            if (throwFirst && n == 1) throw new RuntimeException("receiver boom");
            return new TLMsg().setParam(RESULT, true);
        }
    }

    static class StubModule extends TLBaseModule {
        final AtomicInteger destroyCalls = new AtomicInteger();
        StubModule(String name) { super(name); }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        @Override protected TLMsg destroy(Object fromWho, TLMsg msg) {
            destroyCalls.incrementAndGet();
            return super.destroy(fromWho, msg);
        }
    }

    static class TestModulePool extends TLModulePool {
        TestModulePool() { super("poolMaxTest"); }
        void quiet() { ifLog = false; }
        @Override protected IObject makeModuleInPool() {
            return new StubObj("fake" + nowNumbs.get());
        }
    }

    static class ProbeBroadcast extends TLMsgBroadCast {
        TLMsg captured;
        ProbeBroadcast(String name) { super(name); }
        void quiet() { ifLog = false; }
        @Override
        public TLMsg putMsg(IObject toWho, TLMsg msg) {
            if (toWho == this) {
                captured = msg;
                return createMsg();
            }
            return super.putMsg(toWho, msg);
        }
    }

    // ==================== 用例 ====================

    private static void testSessionDataGhostTimer() {
        TLSessionData sd = new TLSessionData("sdKimiGhost");
        TLMsg miss = sd.createMsg().setParam("sid", "missing");
        TLMsg r = sd.getSessionData(null, miss);
        check("1 读不存在 key 不制造幽灵计时项",
                r != null && r.getParam("value") == null && !sd.sessionTimer.containsKey("missing"));

        sd.putSessionData(null, sd.createMsg().setParam("sid", "k").setParam("value", "v"));
        TLMsg hit = sd.getSessionData(null, sd.createMsg().setParam("sid", "k"));
        check("2 读存在 key 正常返回并刷新计时",
                hit != null && "v".equals(hit.getParam("value")) && sd.sessionTimer.containsKey("k"));
    }

    private static void testReusedPoolWrapAndCapacity() throws Exception {
        TLReUsedModulePool pool = new TLReUsedModulePool("reuseWrap");
        pool.maxModuleNumbs = 2;
        pool.maxUserNumber = 0;
        pool.modulePool.add("m0");
        pool.modulePool.add("m1");
        Object u1 = pool.getModuleInPool("u1");
        Object u2 = pool.getModuleInPool("u2");
        Object u3 = pool.getModuleInPool("u3");
        Object u4 = pool.getModuleInPool("u4");
        check("3 池满回绕后索引轮转（不连续分同一模块）",
                "m0".equals(u1) && "m1".equals(u2) && "m0".equals(u3) && "m1".equals(u4));

        // 并发首次获取：maxUserNumber=1 时锁内复查只能放行一个
        TLReUsedModulePool cap = new TLReUsedModulePool("reuseCap");
        cap.maxUserNumber = 1;
        cap.waitPoolTime = 5;
        cap.maxModuleNumbs = 10;
        for (int i = 0; i < 6; i++) cap.modulePool.add("m" + i);
        CountDownLatch start = new CountDownLatch(1);
        List<Object> got = new CopyOnWriteArrayList<>();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            final String u = "c" + i;
            Thread t = new Thread(() -> {
                try { start.await(); } catch (InterruptedException ignored) {}
                Object m = cap.getModuleInPool(u);
                if (m != null) got.add(m);
            });
            threads.add(t);
            t.start();
        }
        start.countDown();
        for (Thread t : threads) t.join(3000);
        check("4 并发首次获取不超过 maxUserNumber",
                got.size() == 1 && cap.nowUseingModulesSize.get() == 1);

        TLReUsedModulePool q = new TLReUsedModulePool("reuseQuery");
        q.maxUserNumber = 1;
        q.useingModules.put("existing", "modX");
        q.nowUseingModulesSize.set(1);
        check("5 达用户上限仍能查询已有用户模块（只挡新用户）",
                "modX".equals(q.getExistUserModuleInPool("existing"))
                        && q.getExistUserModuleInPool("newUser") == null);
    }

    private static void testReusedPoolShutdownCounters() {
        TLReUsedModulePool pool = new TLReUsedModulePool("reuseShut");
        StubModule shared = new StubModule("m0");
        pool.useingModules.put("u1", shared);
        pool.useingModules.put("u2", shared);
        pool.nowUseingModulesSize.set(2);
        pool.modulePool.add(shared);
        pool.shutdownModuleByUser("u1");
        check("6 shutdownModuleByUser 清理全部持有者并回减计数",
                shared.destroyCalls.get() == 1 && pool.nowUseingModulesSize.get() == 0
                        && pool.useingModules.isEmpty() && !pool.modulePool.contains(shared));

        TLReUsedModulePool pool2 = new TLReUsedModulePool("reuseShutName");
        StubModule m2 = new StubModule("m-target");
        pool2.useingModules.put("u1", m2);
        pool2.nowUseingModulesSize.set(1);
        pool2.modulePool.add(m2);
        pool2.shutdownModuleByName("m-target");
        check("7 shutdownModuleByName 清理用户计数与模块",
                m2.destroyCalls.get() == 1 && pool2.nowUseingModulesSize.get() == 0
                        && pool2.useingModules.isEmpty() && pool2.modulePool.isEmpty());
    }

    private static void testBlockingQueueWorkerSurvivesAndLifecycle() throws Exception {
        QQueue q = new QQueue("queueFault");
        q.quiet();
        q.maxNumbs = 20;
        q.taskNumbs = 1;
        StubObj boom = new StubObj("boom");
        boom.throwFirst = true;
        StubObj ok = new StubObj("ok");
        q.putLocal("boom", boom);
        q.putLocal("ok", ok);
        q.init();
        try {
            // 第一条消息让接收方抛异常，第二条正常消息必须仍被消费（worker 不被异常杀死）
            q.getMsg(q, q.createMsg().setAction("addMsgInQueue").setParam("ifWait", false)
                    .setParam(MSG, q.createMsg().setDestination("boom").setAction("x")));
            q.getMsg(q, q.createMsg().setAction("addMsgInQueue").setParam("ifWait", false)
                    .setParam(MSG, q.createMsg().setDestination("ok").setAction("x")));
            long end = System.currentTimeMillis() + 3000;
            while (ok.calls.get() == 0 && System.currentTimeMillis() < end)
                Thread.sleep(30);
            check("8 接收方抛异常后队列 worker 存活并继续消费", ok.calls.get() == 1);
        } finally {
            q.destroy(q, q.createMsg());
        }

        // destroy 后生产者不再入队（避免消息永久滞留/满队阻塞）
        boolean threw = false;
        TLMsg afterDestroy = null;
        try {
            afterDestroy = q.getMsg(q, q.createMsg().setAction("addMsgInQueue").setParam("ifWait", true)
                    .setParam(MSG, q.createMsg().setDestination("ok").setAction("x")));
        } catch (Throwable t) {
            threw = true;
        }
        check("9 destroy 后入队被拒绝（不阻塞）",
                !threw && afterDestroy != null && !afterDestroy.parseBoolean(RESULT, true));

        // 重复 init 保留未消费消息
        QQueue q2 = new QQueue("queueReinit");
        q2.quiet();
        q2.taskNumbs = 0;
        q2.maxNumbs = 20;
        q2.init();
        q2.getMsg(q2, q2.createMsg().setAction("addMsgInQueue").setParam("ifWait", false)
                .setParam(MSG, q2.createMsg().setDestination("ok").setAction("x")));
        q2.getMsg(q2, q2.createMsg().setAction("addMsgInQueue").setParam("ifWait", false)
                .setParam(MSG, q2.createMsg().setDestination("ok").setAction("x")));
        q2.init();
        check("10 重复 init 不丢弃未消费队列消息", q2.msgQueue.size() == 2);
        q2.destroy(q2, q2.createMsg());
    }

    private static void testModulePoolMakePoolLimit() {
        TestModulePool pool = new TestModulePool();
        pool.quiet();
        pool.initNumbs = 5;
        pool.maxNumbs = 2;
        pool.init();
        check("11 makePool 遵守 maxNumbs 上限", pool.modulePool.size() == 2);
        pool.makePool();
        check("12 再次 makePool 不超过上限", pool.modulePool.size() == 2);
    }

    private static void testMsgBusSubscriberConsistency() {
        TLMsgBus bus = new TLMsgBus("busKimi");
        String s1 = new String("sub-same");
        String s2 = new String("sub-same");
        TLMsg r1 = bus.getMsg(bus, bus.createMsg().setAction("registBus")
                .setParam("destination", "topicK").setParam("object", s1));
        TLMsg r2 = bus.getMsg(bus, bus.createMsg().setAction("registBus")
                .setParam("destination", "topicK").setParam("object", s2));
        List<Object> list = bus.receivers.get("topicK");
        check("13 String 订阅者内容相同只注册一次",
                r1 != null && r1.parseBoolean(RESULT, false)
                        && r2 != null && r2.parseBoolean(RESULT, false)
                        && list != null && list.size() == 1);
        String s3 = new String("sub-same");
        bus.getMsg(bus, bus.createMsg().setAction("unRegistBus")
                .setParam("destination", "topicK").setParam("object", s3));
        check("14 注销按同样口径移除且清空 destination", bus.receivers.get("topicK") == null);
    }

    private static void testBroadcastReplayAsync() {
        ProbeBroadcast bc = new ProbeBroadcast("bcKimi");
        bc.quiet();
        bc.threadPool = "myThreadPool";
        bc.lastBroadcastMsg.put("topicR", bc.createMsg().setParam("k", "v"));
        TLMsg reg = bc.createMsg().setAction(MSGBROADCAST_REGISTRECEIVER)
                .setParam(MSGBROADCAST_P_MESSAGETYPE, "topicR")
                .setParam(MSGBROADCAST_P_RECEIVEMSG,
                        bc.createMsg().setDestination("recvK").setAction("evt"));
        bc.getMsg(bc, reg);
        TLMsg captured = bc.captured;
        check("15 后注册补发异步并应用 threadPool 配置",
                captured != null && !captured.getWaitFlag()
                        && Boolean.TRUE.equals(captured.getSystemParam(INTHREADPOOL))
                        && "myThreadPool".equals(captured.getSystemParam(THREADPOOLNAME)));
    }

    private static void testWebsocketActionWithMsgId() {
        TLMsg m = TLMsgUtils.websocketJsonStrToMsg(
                "{\"msgid\":\"77\",\"action\":\"realAction\",\"destination\":\"dest\"}");
        check("16 websocket 解码同时保留 msgId 与 action",
                m != null && "77".equals(m.getMsgId()) && "realAction".equals(m.getAction()));
    }

    private static void testMsgCopyNowObject() {
        TLMsg a = new TLMsg().setAction("a").setNowObject("nodeA");
        TLMsg b = new TLMsg();
        b.copyFrom(a);
        TLMsg c = new TLMsg();
        a.copyTo(c);
        check("17 copyFrom/copyTo 保留 nowObject",
                "nodeA".equals(b.getNowObject()) && "nodeA".equals(c.getNowObject()));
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
