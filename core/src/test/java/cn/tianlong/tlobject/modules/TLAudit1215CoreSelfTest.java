package cn.tianlong.tlobject.modules;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLParamString;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 消息对象分析1215 核实修复自测（runnable main，无 JUnit——仓库惯例）。
 *
 * <p>覆盖 core 层修复：
 * <ul>
 *   <li>TLThreadPool.destroy 经 runAction 路径也要等待在途任务（原先只 shutdown 不 await）</li>
 *   <li>TLSessionData.checkSessionTime 并发删除时 get 返回 null 不拆箱 NPE</li>
 *   <li>TLBaseModule.setSystemParams 非法 loglevel 回落 INFO 不抛异常</li>
 *   <li>TLMsgBroadCast.init 复制 msgTable 列表，运行期增删不污染配置表</li>
 *   <li>TLCheckpointModule 不再维护非原子的 shutdownable 标志（关闭由计数判定）</li>
 * </ul>
 * 失败以退出码 1 结束。
 */
public class TLAudit1215CoreSelfTest implements TLParamString {
    private static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        testThreadPoolDestroyWaits();
        testSessionDataConcurrentRemoveNoNpe();
        testLoglevelTolerant();
        testBroadcastCopiesMsgTableList();
        testCheckpointShutdownFlagNotStuck();

        System.out.println("\n==== TLAudit1215CoreSelfTest: passed=" + passed + ", failed=" + failed + " ====");
        if (failed > 0)
            System.exit(1);
    }

    // ==================== 测试辅助 ====================

    public static class ProbeModule extends TLBaseModule {
        final List<String> logs = new CopyOnWriteArrayList<>();

        ProbeModule(String name) {
            super(name);
        }

        LogLevel level() {
            return defaultLoglevel;
        }

        @Override
        protected TLBaseModule init() {
            return this;
        }

        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            return null;
        }

        @Override
        public void putLog(String content, LogLevel logLevel) {
            logs.add(logLevel + ":" + content);
        }

        @Override
        public void putLog(String content, LogLevel logLevel, String tag) {
            logs.add(logLevel + ":" + content);
        }

        @Override
        public void putLog(String content, LogLevel logLevel, String tag, Boolean ifWait, String threadPool, String module) {
            logs.add(logLevel + ":" + content);
        }
    }

    public static class ProbeBroadcast extends TLMsgBroadCast {
        ProbeBroadcast(String name) {
            super(name);
        }

        void installMsgTable(ConcurrentHashMap<String, HashMap<String, Object>> table) {
            this.msgTable = table;
        }
    }

    public static class ProbeCheckpoint extends TLCheckpointModule {
        ProbeCheckpoint(String name) {
            super(name);
        }

        void initWithDir(String dir) {
            params = new HashMap<>();
            params.put(CHECKPOINT_P_DIR, dir);
            this.init();
        }

        boolean shutdownableFlag() {
            return shutdownable;
        }
    }

    static class NullOnGetTimer extends ConcurrentHashMap<String, Long> {
        private final String ghostKey;

        NullOnGetTimer(String ghostKey) {
            this.ghostKey = ghostKey;
        }

        @Override
        public Long get(Object key) {
            return ghostKey.equals(key) ? null : super.get(key);
        }
    }

    // ==================== 用例 ====================

    private static void testThreadPoolDestroyWaits() throws Exception {
        TLThreadPool pool = new TLThreadPool("tpAudit1215");
        pool.init();
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean finished = new AtomicBoolean(false);
        pool.threadPool.execute(() -> {
            started.countDown();
            try {
                Thread.sleep(400);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            finished.set(true);
        });
        check("1 线程池任务已开始", started.await(2, TimeUnit.SECONDS));
        pool.destroy(pool, pool.createMsg());
        check("2 destroy 等待在途任务完成后才返回", finished.get());
    }

    private static void testSessionDataConcurrentRemoveNoNpe() {
        TLSessionData sd = new TLSessionData("sdAudit1215a");
        sd.expire = 1000L;
        long now = System.currentTimeMillis();
        NullOnGetTimer timer = new NullOnGetTimer("ghost");
        timer.put("ghost", now);
        sd.sessionTimer = timer;
        boolean threw = false;
        try {
            sd.checkSessionTime();
        } catch (NullPointerException e) {
            threw = true;
        }
        check("3 清理期间 key 被并发删除（get 返回 null）不 NPE", !threw);

        TLSessionData normal = new TLSessionData("sdAudit1215b");
        normal.expire = 1000L;
        normal.sessionTimer.put("old", now - 5000);
        normal.sessionDatas.put("old", "v");
        normal.sessionTimer.put("fresh", now);
        normal.sessionDatas.put("fresh", "v");
        normal.checkSessionTime();
        check("4 过期 key 正常清理", !normal.sessionTimer.containsKey("old")
                && !normal.sessionDatas.containsKey("old"));
        check("5 未过期 key 保留", normal.sessionTimer.containsKey("fresh"));
    }

    private static void testLoglevelTolerant() {
        HashMap<String, String> bad = new HashMap<>();
        bad.put("loglevel", "warnn");
        ProbeModule p1 = new ProbeModule("logBad1215");
        boolean threw = false;
        try {
            p1.start(null, bad);
        } catch (Throwable t) {
            threw = true;
        }
        check("6 非法 loglevel 不抛异常打崩启动", !threw);
        check("7 非法 loglevel 回落 INFO", p1.level() == LogLevel.INFO);
        check("8 非法 loglevel 记录 ERROR 日志",
                p1.logs.stream().anyMatch(s -> s.contains("非法 loglevel")));

        HashMap<String, String> padded = new HashMap<>();
        padded.put("loglevel", " debug ");
        ProbeModule p2 = new ProbeModule("logPad1215");
        p2.start(null, padded);
        check("9 带空白 loglevel trim 后解析为 DEBUG", p2.level() == LogLevel.DEBUG);
    }

    @SuppressWarnings("unchecked")
    private static void testBroadcastCopiesMsgTableList() {
        ProbeBroadcast bc = new ProbeBroadcast("bcAudit1215");
        ArrayList<TLMsg> cfgList = new ArrayList<>();
        cfgList.add(new TLMsg("foo").setDestination("recv1"));
        HashMap<String, Object> entry = new HashMap<>();
        entry.put("msglist", cfgList);
        ConcurrentHashMap<String, HashMap<String, Object>> table = new ConcurrentHashMap<>();
        table.put("topic1", entry);
        bc.installMsgTable(table);
        bc.init();

        ArrayList<TLMsg> copy = bc.receivers.get("topic1");
        check("10 receivers 使用独立列表而非 msgTable 配置列表",
                copy != null && copy != cfgList && copy.size() == 1);
        bc.checkMsgAction(null, bc.createMsg().setAction(MSGBROADCAST_UNREGISTRECEIVER)
                .setParam(MSGBROADCAST_P_MESSAGETYPE, "topic1")
                .setParam(MSGBROADCAST_P_RECEIVER, "recv1"));
        check("11 unregist 不改动 msgTable 配置列表", cfgList.size() == 1);
        check("12 运行期 receivers 已移除", copy.isEmpty());
    }

    private static void testCheckpointShutdownFlagNotStuck() throws Exception {
        File dir = Files.createTempDirectory("tl1215_ckpt").toFile();
        ProbeCheckpoint cp = new ProbeCheckpoint("cpAudit1215");
        cp.initWithDir(dir.getAbsolutePath() + File.separator);
        TLMsg original = new TLMsg("act").setParam("k", "v");
        TLMsg hook = cp.createMsg().setPrevious("modX").setSystemParam(DOWITHMSG, original);
        cp.saveCheckpoint(cp, hook);
        check("13 saveCheckpoint 不再把 shutdownable 置 false", cp.shutdownableFlag());
        TLMsg hook2 = cp.createMsg().setPrevious("modX").setSystemParam(DOWITHMSG, original);
        cp.clearAndForward(cp, hook2);
        check("14 clearAndForward 后仍可正常关闭", cp.shutdownableFlag());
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
