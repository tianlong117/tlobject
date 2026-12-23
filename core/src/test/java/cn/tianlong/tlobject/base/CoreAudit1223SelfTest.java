package cn.tianlong.tlobject.base;

import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.modules.TLAuthModule;
import cn.tianlong.tlobject.modules.TLCheckpointModule;
import cn.tianlong.tlobject.modules.TLModuleMonitor;
import cn.tianlong.tlobject.modules.TLModulePool;
import cn.tianlong.tlobject.modules.TLMonitorConfigModule;
import cn.tianlong.tlobject.modules.TLMsgBroadCast;
import cn.tianlong.tlobject.modules.TLMsgBus;
import cn.tianlong.tlobject.modules.TLParamValidation;
import cn.tianlong.tlobject.modules.TLReUsedModulePool;
import cn.tianlong.tlobject.modules.TLSessionData;
import cn.tianlong.tlobject.utils.TLDataUtils;
import cn.tianlong.tlobject.utils.TLMsgUtils;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static cn.tianlong.tlobject.base.TLParamString.*;

/**
 * 核心分析1223.txt 核实修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：参数校验失败强制拦截、鉴权父策略循环/缺失 fail-closed、检查点每条消息独立文件+
 * 原子登记+写失败阻断、WebSocket 系统参数白名单、单 (String) 构造器补工厂引用、
 * cancelTask 终态语义、总线/广播 nextMsg 链深拷贝、模块池重复归还/索引溢出、
 * 模块监控快照发布、配置监听指纹、延迟溢出、makeMsgChain/enCodeMsgBuf/TLDataUtils 边界。
 */
public class CoreAudit1223SelfTest {
    static int pass = 0, fail = 0;

    // ==================== 辅助类 ====================

    static class Harness1223 extends TLBaseModule {
        Harness1223(String n) {
            super(n);
            ifLog = false;
        }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
    }

    // ---------- #1 参数校验 ----------

    static class ValidationHarness1223 extends TLParamValidation {
        boolean returnNull = false;
        ValidationHarness1223() {
            super("v1223");
            ifLog = false;
        }
        void routeFailure(String msgId) {
            HashMap<String, Object> entry = new HashMap<>();
            ArrayList<TLMsg> list = new ArrayList<>();
            list.add(new TLMsg().setAction("handle"));
            entry.put("msglist", list);
            msgTable.put(msgId, entry);
        }
        void setFailure(String msgId) {
            failureMsgid = msgId;
        }
        TLMsg noPass(HashMap<String, String> result) {
            return noPassValidate(result);
        }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            if (msg != null && msg.getMsgId() != null && msg.getMsgId().startsWith("fail1223")) {
                if (returnNull) return null;
                return createMsg().setParam("handled", msg.getMsgId());
            }
            return super.getMsg(fromWho, msg);
        }
    }

    // ---------- #2 鉴权父策略 ----------

    static class AuthHarness1223 extends TLAuthModule {
        AuthHarness1223(String cfg) {
            super("auth1223");
            this.configFile = cfg;
            ifLog = false;
        }
        void load() {
            configure();
            init();
        }
        TLMsg act(TLMsg m) {
            return checkMsgAction(null, m);
        }
        HashMap<String, Object> policySetOf(String name) {
            return policiesSet.get(name);
        }
        HashMap<String, String> rawPolicy(String name) {
            return policies == null ? null : policies.get(name);
        }
    }

    // ---------- #3/#4 检查点 ----------

    static class CheckpointHarness1223 extends TLCheckpointModule {
        CheckpointHarness1223(String n, TLObjectFactory f) {
            super(n, f);
            ifLog = false;
        }
        CheckpointHarness1223 initDir(String dir) {
            params = new HashMap<>();
            params.put(CHECKPOINT_P_DIR, dir);
            init();
            return this;
        }
        TLMsg save(TLMsg original, String module) {
            return saveCheckpoint(this, createMsg().setPrevious(module).setSystemParam(DOWITHMSG, original));
        }
        TLMsg clear(TLMsg original, String module) {
            return clearAndForward(this, createMsg().setPrevious(module).setSystemParam(DOWITHMSG, original));
        }
        TLMsg restore(String module) {
            return restoreCheckpoint(this, createMsg().setPrevious(module));
        }
        int pending() throws Exception {
            Field f = TLCheckpointModule.class.getDeclaredField("pendingCheckpoints");
            f.setAccessible(true);
            return ((AtomicInteger) f.get(this)).get();
        }
    }

    static class RestoreProbe1223 extends TLBaseModule {
        final List<TLMsg> got = new ArrayList<>();
        RestoreProbe1223(String n) {
            super(n);
            ifLog = false;
        }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            got.add(msg);
            return createMsg().setParam(RESULT, true);
        }
    }

    // ---------- #6 构造器 ----------

    public static class StrOnlyModule1223 extends TLBaseModule {
        public StrOnlyModule1223(String name) {
            super(name);
            ifLog = false;
        }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
    }

    public static class NoArgModule1223 extends TLBaseModule {
        public NoArgModule1223() {
            super();
            ifLog = false;
        }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
    }

    // ---------- #7 ThreadTask 取消 ----------

    static class NonInterruptibleTarget1223 implements IObject {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger executed = new AtomicInteger();
        volatile boolean sawCancelled = false;

        @Override public String getName() { return "nonInterruptible1223"; }
        @Override public TLMsg putMsg(IObject toWho, TLMsg msg) { return getMsg(toWho, msg); }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            executed.incrementAndGet();
            started.countDown();
            while (true) {
                try {
                    if (release.await(5, TimeUnit.SECONDS)) break;
                } catch (InterruptedException e) {
                    // 模拟忽略中断的阻塞工作：取消后仍在跑
                }
            }
            sawCancelled = TLBaseObject.ThreadTask.isCurrentCancelled();
            return new TLMsg("done");
        }
    }

    // ---------- #8 总线/广播 ----------

    static class RecordingSubscriber1223 implements IObject {
        final String name;
        volatile TLMsg received;
        RecordingSubscriber1223(String n) { name = n; }
        @Override public String getName() { return name; }
        @Override public TLMsg putMsg(IObject toWho, TLMsg msg) { return getMsg(toWho, msg); }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            received = msg;
            return null;
        }
    }

    static class BroadcastHarness1223 extends TLMsgBroadCast {
        final List<TLMsg> calls = new ArrayList<>();
        BroadcastHarness1223() {
            super("bc1223");
            ifLog = false;
        }
        void putTemplate(String type, TLMsg template) {
            ArrayList<TLMsg> list = new ArrayList<>();
            list.add(template);
            receivers.put(type, list);
        }
        @Override public TLMsg putMsg(IObject toWho, TLMsg msg) {
            if (toWho == this) {
                calls.add(msg);
                return createMsg();
            }
            return super.putMsg(toWho, msg);
        }
        TLMsg lastOf(String type) {
            return lastBroadcastMsg.get(type);
        }
    }

    // ---------- #9 模块池 ----------

    static class ReusePoolHarness1223 extends TLReUsedModulePool {
        ReusePoolHarness1223() {
            super("reuse1223");
            ifLog = false;
        }
        void addObj(Object o) { modulePool.add(o); }
        void setIndex(int v) { nowModulePoolIndex.set(v); }
        Object get(String user) { return getModuleInPool(user); }
        int index() { return nowModulePoolIndex.get(); }
        int poolSize() { return modulePool.size(); }
        void setMax(int m) { maxModuleNumbs = m; }
    }

    static class StubObj1223 implements IObject {
        final String name;
        StubObj1223(String n) { name = n; }
        @Override public String getName() { return name; }
        @Override public TLMsg putMsg(IObject toWho, TLMsg msg) { return null; }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) { return null; }
    }

    static class ModulePoolHarness1223 extends TLModulePool {
        ModulePoolHarness1223() {
            super("mp1223");
            ifLog = false;
            maxNumbs = 10;
        }
        @Override protected IObject makeModuleInPool() {
            return new StubObj1223("stub" + nowNumbs.get());
        }
        TLMsg act(TLMsg m) { return checkMsgAction(null, m); }
    }

    // ---------- #10 监控 ----------

    static class ModuleMonitorHarness1223 extends TLModuleMonitor {
        ModuleMonitorHarness1223() {
            super("mm1223");
            ifLog = false;
        }
        void applySetting(HashMap<String, HashMap<String, String>> setting) {
            this.moduleSetting = setting;
            initProperty();
        }
        Map<String, HashMap<String, List<String>>> snapshot() { return modulesForCheck; }
    }

    static class MonitorDelayHarness1223 extends TLMonitorConfigModule {
        MonitorDelayHarness1223() {
            super("mon1223");
            ifLog = false;
        }
        int resolve(int def) { return resolveDelaySeconds(def); }
        void setDelay(String delay) {
            params = new HashMap<>();
            if (delay != null) params.put("delay", delay);
        }
    }

    static class SessionDelayHarness1223 extends TLSessionData {
        SessionDelayHarness1223() {
            super("sess1223");
            ifLog = false;
        }
        int resolve(int def) { return resolveDelaySeconds(def); }
        void setDelay(String delay) {
            params = new HashMap<>();
            if (delay != null) params.put("delay", delay);
        }
    }

    // ==================== main ====================

    public static void main(String[] args) throws Exception {
        testParamValidationForcedBlock();
        testAuthParentFailClosed();
        testCheckpointConcurrentAndBlocking();
        testWebsocketSystemArgWhitelist();
        testCreateObjectFactoryDefaults();
        testCancelTaskTerminalSemantics();
        testBusAndBroadcastChainCopy();
        testPoolBoundsAndDuplicateReturn();
        testMonitorSnapshotAndFileStamp();
        testUtilBoundaries();
        testCheckpointNestedSaveDepth();
        System.out.println("[CoreAudit1223SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    // ==================== 用例 ====================

    static void testParamValidationForcedBlock() {
        ValidationHarness1223 h = new ValidationHarness1223();
        h.setFailure("fail1223a");
        h.routeFailure("fail1223a");
        HashMap<String, String> res = new HashMap<>();
        res.put("paramName", "age");
        res.put("message", "bad");
        TLMsg r = h.noPass(res);
        boolean routed = r != null && "fail1223a".equals(r.getParam("handled"))
                && Boolean.FALSE.equals(r.getSystemParam(MODULE_DONEXTMSG));

        h.returnNull = true;
        h.setFailure("fail1223b");
        h.routeFailure("fail1223b");
        TLMsg rNull = h.noPass(res);
        boolean nullResult = rNull != null
                && Boolean.FALSE.equals(rNull.getSystemParam(MODULE_DONEXTMSG))
                && "age".equals(rNull.getParam("paramName"));

        h.returnNull = false;
        h.setFailure(null);
        TLMsg rDefault = h.noPass(res);
        boolean defaultBlocked = rDefault != null
                && Boolean.FALSE.equals(rDefault.getSystemParam(MODULE_DONEXTMSG));

        check("1 TLParamValidation 校验失败无条件拦截（含 failureMsgid 路由普通返回/null，结果保留）",
                routed && nullResult && defaultBlocked);
    }

    static void testAuthParentFailClosed() throws Exception {
        java.nio.file.Path dir = Files.createTempDirectory("auth1223");
        File cfg = dir.resolve("auth1223.xml").toFile();
        try {
            Files.write(cfg.toPath(),
                    ("<moduleConfig><params><defaultPolicy value=\"\"/></params><policies>"
                            + "<policy name=\"A\" parent=\"B\"/>"
                            + "<policy name=\"B\" parent=\"A\"/>"
                            + "<policy name=\"C\" parent=\"NoSuchParent\"/>"
                            + "<policy name=\"E\" user=\"alice\"/>"
                            + "<policy name=\"D\" parent=\"E\" role=\"admin\"/>"
                            + "</policies></moduleConfig>").getBytes(StandardCharsets.UTF_8));
            AuthHarness1223 h = new AuthHarness1223(cfg.getAbsolutePath());
            h.load();

            TLMsg cyc = h.act(h.createMsg().setAction("authTag").setParam("policyName", "A")
                    .setParam("userid", "alice"));
            boolean cycleDenied = cyc != null && Boolean.FALSE.equals(cyc.getSystemParam(MODULE_DONEXTMSG));
            TLMsg cycB = h.act(h.createMsg().setAction("authTag").setParam("policyName", "B")
                    .setParam("userid", "alice"));
            boolean cycleBDenied = cycB != null && Boolean.FALSE.equals(cycB.getSystemParam(MODULE_DONEXTMSG));
            TLMsg missing = h.act(h.createMsg().setAction("authTag").setParam("policyName", "C")
                    .setParam("userid", "alice"));
            boolean missingDenied = missing != null && Boolean.FALSE.equals(missing.getSystemParam(MODULE_DONEXTMSG));

            // 合法继承仍生效：D = parent E(user=alice) + role=admin
            TLMsg okPass = h.act(h.createMsg().setAction("authTag").setParam("policyName", "D")
                    .setParam("userid", "alice").setParam("role", "admin"));
            boolean inheritPass = okPass == null;
            TLMsg noRole = h.act(h.createMsg().setAction("authTag").setParam("policyName", "D")
                    .setParam("userid", "alice"));
            boolean inheritRoleDenied = noRole != null && Boolean.FALSE.equals(noRole.getSystemParam(MODULE_DONEXTMSG));

            // 展开在临时模型进行，不修改原始 policies 表
            HashMap<String, String> rawD = h.rawPolicy("D");
            boolean rawKept = rawD != null && "E".equals(rawD.get("parent"));

            check("2 鉴权父策略成环/缺失编译失败即拒绝（fail-closed），合法继承保持且不改原策略表",
                    cycleDenied && cycleBDenied && missingDenied && inheritPass && inheritRoleDenied && rawKept);
        } finally {
            deleteRecursively(dir);
        }
    }

    static void testCheckpointConcurrentAndBlocking() throws Exception {
        java.nio.file.Path dir = Files.createTempDirectory("ckpt1223");
        File root = dir.toFile();
        try {
            CheckpointHarness1223 cp = new CheckpointHarness1223("cp1223", null)
                    .initDir(root.getAbsolutePath() + File.separator);
            TLMsg m1 = new TLMsg("a1");
            TLMsg m2 = new TLMsg("a2");
            cp.save(m1, "mod1223");
            cp.save(m2, "mod1223");
            File[] both = moduleFiles(root, "mod1223");
            boolean twoFiles = both.length == 2 && cp.pending() == 2;

            // B 先完成：只删 B 自己的文件，A 的断点仍在
            cp.clear(m2, "mod1223");
            File[] left = moduleFiles(root, "mod1223");
            String leftText = left.length == 1 ? readText(left[0]) : "";
            boolean bFirstOk = left.length == 1 && leftText.contains("a1") && !leftText.contains("a2")
                    && cp.pending() == 1;

            // 未登记 clear 不误删其它在途消息的断点文件
            TLMsg untracked = new TLMsg("other");
            cp.clear(untracked, "mod1223");
            boolean untrackedSafe = moduleFiles(root, "mod1223").length == 1 && cp.pending() == 1;

            cp.clear(m1, "mod1223");
            boolean aDone = moduleFiles(root, "mod1223").length == 0 && cp.pending() == 0;

            // 写盘失败必须阻断业务
            File badDir = new File(root, "notADir");
            Files.write(badDir.toPath(), "x".getBytes(StandardCharsets.UTF_8));
            CheckpointHarness1223 cpBad = new CheckpointHarness1223("cpBad1223", null)
                    .initDir(badDir.getAbsolutePath() + File.separator);
            TLMsg failed = cpBad.save(new TLMsg("a3"), "modBad1223");
            boolean blocked = failed != null
                    && Boolean.FALSE.equals(failed.getSystemParam(MODULE_DONEXTMSG))
                    && Boolean.FALSE.equals(failed.getParam(RESULT))
                    && cpBad.pending() == 0;

            check("3 检查点每条消息独立断点文件（并发不覆盖/误删），写盘失败阻断业务",
                    twoFiles && bFirstOk && untrackedSafe && aDone && blocked);

            // 崩溃恢复：多个独立断点文件全部按序重放
            java.nio.file.Path rdir = Files.createTempDirectory("ckpt1223r");
            File rroot = rdir.toFile();
            try {
                TLObjectFactory fac = new TLObjectFactory("ckptFac1223", (String) null);
                fac.ifLog = false;
                RestoreProbe1223 probe = new RestoreProbe1223("biz1223");
                fac.getMsg(fac, fac.createMsg().setAction(FACTORY_REGISTINFACTORY)
                        .setParam(FACTORY_P_MODULENAME, "biz1223").setParam(INSTANCE, probe));

                CheckpointHarness1223 cpa = new CheckpointHarness1223("cpA1223", fac)
                        .initDir(rroot.getAbsolutePath() + File.separator);
                cpa.save(new TLMsg("a1").setParam("v", "1"), "biz1223");
                cpa.save(new TLMsg("a2").setParam("v", "2"), "biz1223");

                CheckpointHarness1223 cpb = new CheckpointHarness1223("cpB1223", fac)
                        .initDir(rroot.getAbsolutePath() + File.separator);
                cpb.restore("biz1223");
                boolean restoreOk = probe.got.size() == 2
                        && "a1".equals(probe.got.get(0).getAction())
                        && "a2".equals(probe.got.get(1).getAction());
                check("4 检查点恢复按序重放同模块全部独立断点文件", restoreOk);
            } finally {
                deleteRecursively(rdir);
            }
        } finally {
            deleteRecursively(dir);
        }
    }

    static void testWebsocketSystemArgWhitelist() {
        TLMsg m = TLMsgUtils.websocketJsonStrToMsg(
                "{\"action\":\"act\",\"systemArgs\":{"
                        + "\"iftaskdeamon\":true,\"taskTimeout\":1,\"ignoreBefore\":true,"
                        + "\"ignoreAfter\":true,\"ignoreModuleIsNull\":true,\"inThreadPool\":true,"
                        + "\"threadPoolName\":\"evil\",\"socketSession\":\"s1\",\"notifyId\":\"n1\","
                        + "\"sessionIsarrived\":true,\"sessionarrivedmsgid\":\"m1\"}}");
        boolean droppedPrivileged = m != null
                && m.getSystemParam("iftaskdeamon") == null
                && m.getSystemParam("taskTimeout") == null
                && m.getSystemParam("ignoreBefore") == null
                && m.getSystemParam("ignoreAfter") == null
                && m.getSystemParam("ignoreModuleIsNull") == null
                && m.getSystemParam("inThreadPool") == null
                && m.getSystemParam("threadPoolName") == null;
        boolean keptProtocol = m != null
                && "s1".equals(m.getSystemParam("socketSession"))
                && "n1".equals(m.getSystemParam("notifyId"))
                && Boolean.TRUE.equals(m.getSystemParam("sessionIsarrived"))
                && "m1".equals(m.getSystemParam("sessionarrivedmsgid"));

        TLMsg custom = TLMsgUtils.websocketJsonStrToMsg(
                "{\"action\":\"act\",\"systemArgs\":{\"customKey\":\"v\",\"iftaskdeamon\":true}}",
                Arrays.asList("customKey"));
        boolean overloadOk = custom != null && "v".equals(custom.getSystemParam("customKey"))
                && custom.getSystemParam("iftaskdeamon") == null;

        check("5 websocketJsonStrToMsg 系统参数白名单：丢弃特权参数、保留协议会话键、支持显式扩展",
                droppedPrivileged && keptProtocol && overloadOk);
    }

    static void testCreateObjectFactoryDefaults() {
        TLObjectFactory fac = new TLObjectFactory("fac1223", (String) null);
        fac.ifLog = false;
        Object strOnly = fac.createObject("strOnly1223", StrOnlyModule1223.class.getName());
        boolean strOk = strOnly instanceof StrOnlyModule1223
                && ((TLBaseModule) strOnly).getFactory() == fac
                && "strOnly1223".equals(((TLBaseModule) strOnly).getName());
        Object noArg = fac.createObject("noArg1223", NoArgModule1223.class.getName());
        boolean noArgOk = noArg instanceof NoArgModule1223
                && ((TLBaseModule) noArg).getFactory() == fac
                && "noArg1223".equals(((TLBaseModule) noArg).getName());
        check("6 createObject 单 (String) 构造器路径也补齐 moduleFactory/name（无参路径保持）",
                strOk && noArgOk);
    }

    static void testCancelTaskTerminalSemantics() throws Exception {
        Harness1223 owner = new Harness1223("owner1223");
        NonInterruptibleTarget1223 target = new NonInterruptibleTarget1223();
        TLMsg msg = owner.createMsg().setAction("work").setSystemParam(INTHREADPOOL, "false");
        TLBaseObject.ThreadTask task = new TLBaseObject.ThreadTask(owner, target, msg, owner);
        task.setDaemon(true);
        CountDownLatch done = new CountDownLatch(1);
        task.setDoneSignal(done);
        task.start();
        boolean started = target.started.await(2, TimeUnit.SECONDS);

        task.cancelTask();
        boolean notTerminatedEarly = !task.isThreadOver() && task.isCancelRequested() && done.getCount() == 1;
        target.release.countDown();
        task.join(2000);
        boolean terminatedAfter = task.isThreadOver() && done.await(1, TimeUnit.SECONDS)
                && target.sawCancelled;

        // 取消后尚未开始执行的任务不再执行业务
        NonInterruptibleTarget1223 t2 = new NonInterruptibleTarget1223();
        TLMsg msg2 = owner.createMsg().setAction("work").setSystemParam(INTHREADPOOL, "false");
        TLBaseObject.ThreadTask cancelledBeforeStart = new TLBaseObject.ThreadTask(owner, t2, msg2, owner);
        cancelledBeforeStart.cancelTask();
        Thread th = new Thread(cancelledBeforeStart);
        th.setDaemon(true);
        th.start();
        th.join(2000);
        t2.release.countDown();
        boolean skipExecution = t2.executed.get() == 0 && cancelledBeforeStart.isThreadOver();

        check("7 cancelTask 仅置取消标记/转发中断，终止态只在 run() finally；取消后未开始的任务不执行",
                started && notTerminatedEarly && terminatedAfter && skipExecution);
    }

    static void testBusAndBroadcastChainCopy() {
        TLMsgBus bus = new TLMsgBus("bus1223");
        bus.ifLog = false;
        RecordingSubscriber1223 s1 = new RecordingSubscriber1223("s1");
        RecordingSubscriber1223 s2 = new RecordingSubscriber1223("s2");
        bus.getMsg(null, bus.createMsg().setAction("registBus").setParam("destination", "topic1223").setParam("object", s1));
        bus.getMsg(null, bus.createMsg().setAction("registBus").setParam("destination", "topic1223").setParam("object", s2));
        TLMsg next = new TLMsg("nextAct");
        TLMsg event = new TLMsg("evt").setDestination("topic1223").setNextMsg(next);
        bus.getMsg(bus, event);
        boolean busOk = s1.received != null && s2.received != null
                && s1.received != s2.received
                && s1.received.getNextMsg() != null && s2.received.getNextMsg() != null
                && s1.received.getNextMsg() != next && s2.received.getNextMsg() != next
                && s1.received.getNextMsg() != s2.received.getNextMsg()
                && "nextAct".equals(s1.received.getNextMsg().getAction())
                && "nextAct".equals(s2.received.getNextMsg().getAction());

        BroadcastHarness1223 bc = new BroadcastHarness1223();
        TLMsg tmplNext = new TLMsg("tmplNext");
        bc.putTemplate("t1223", new TLMsg("recvAct").setDestination("recv1223").setNextMsg(tmplNext));
        TLMsg bcNext = new TLMsg("bcNext");
        TLMsg bmsg = bc.createMsg().setAction(MSGBROADCAST_BROADCAST)
                .setParam(MSGBROADCAST_P_MESSAGETYPE, "t1223").setNextMsg(bcNext);
        bc.getMsg(bc, bmsg);
        TLMsg last = bc.lastOf("t1223");
        boolean lastOk = last != null && last.getNextMsg() != null
                && last.getNextMsg() != bcNext && "bcNext".equals(last.getNextMsg().getAction());
        TLMsg recvCopy = bc.calls.isEmpty() ? null : bc.calls.get(0);
        boolean recvOk = recvCopy != null && recvCopy.getNextMsg() != null
                && recvCopy.getNextMsg() != tmplNext
                && "tmplNext".equals(recvCopy.getNextMsg().getAction());

        check("8 总线扇出与广播副本深拷贝 nextMsg 链（互不共享引用）", busOk && lastOk && recvOk);
    }

    static void testPoolBoundsAndDuplicateReturn() throws Exception {
        // TLReUsedModulePool：索引溢出/负值不越界
        ReusePoolHarness1223 reuse = new ReusePoolHarness1223();
        reuse.addObj("m0");
        reuse.addObj("m1");
        reuse.setMax(2);
        reuse.setIndex(Integer.MAX_VALUE);
        Object first = null, second = null;
        boolean overflowOk = true;
        try {
            first = reuse.get("u1");
            second = reuse.get("u2");
        } catch (Throwable t) {
            overflowOk = false;
        }
        reuse.setIndex(-5);
        Object neg = null;
        try {
            neg = reuse.get("u3");
        } catch (Throwable t) {
            overflowOk = false;
        }
        boolean reuseOk = overflowOk && first != null && second != null && neg != null
                && reuse.index() >= 0;
        check("9 TLReUsedModulePool 索引接近溢出/负值不越界，回绕复用正常",
                reuseOk);

        // TLModulePool：重复归还/非租借对象拒绝
        ModulePoolHarness1223 mp = new ModulePoolHarness1223();
        TLMsg got = mp.act(mp.createMsg().setAction(MODULEPOOL_GETMODULE));
        Object mod = got == null ? null : got.getParam(MODULEPOOL_P_MODULE);
        TLMsg put1 = mp.act(mp.createMsg().setAction(MODULEPOOL_PUTMODULE).setParam(MODULEPOOL_P_MODULE, mod));
        TLMsg put2 = mp.act(mp.createMsg().setAction(MODULEPOOL_PUTMODULE).setParam(MODULEPOOL_P_MODULE, mod));
        TLMsg foreign = mp.act(mp.createMsg().setAction(MODULEPOOL_PUTMODULE)
                .setParam(MODULEPOOL_P_MODULE, new StubObj1223("foreign")));
        boolean putOk = mod != null
                && put1 != null && Boolean.TRUE.equals(put1.getParam(RESULT))
                && put2 != null && Boolean.FALSE.equals(put2.getParam(RESULT))
                && foreign != null && Boolean.FALSE.equals(foreign.getParam(RESULT));
        TLMsg gotAgain = mp.act(mp.createMsg().setAction(MODULEPOOL_GETMODULE));
        boolean reuseAgain = gotAgain != null && gotAgain.getParam(MODULEPOOL_P_MODULE) == mod;
        check("10 TLModulePool 拒绝重复归还/非本池对象，正常归还后可再次租出", putOk && reuseAgain);
    }

    static void testMonitorSnapshotAndFileStamp() throws Exception {
        ModuleMonitorHarness1223 mm = new ModuleMonitorHarness1223();
        HashMap<String, HashMap<String, String>> setting = new HashMap<>();
        HashMap<String, String> rule = new HashMap<>();
        rule.put("actionsStart", "a1;a2");
        setting.put("m1", rule);
        mm.applySetting(setting);
        Map<String, HashMap<String, List<String>>> snap1 = mm.snapshot();
        boolean s1ok = snap1.containsKey("m1") && snap1.get("m1").get("actionsStart").size() == 2;

        HashMap<String, HashMap<String, String>> setting2 = new HashMap<>();
        HashMap<String, String> rule2 = new HashMap<>();
        rule2.put("actionsStart", "b1");
        setting2.put("m2", rule2);
        mm.applySetting(setting2);
        Map<String, HashMap<String, List<String>>> snap2 = mm.snapshot();
        boolean replaced = snap1 != snap2 && !snap2.containsKey("m1")
                && snap2.containsKey("m2") && snap2.get("m2").get("actionsStart").size() == 1;

        mm.applySetting(null);
        boolean cleared = mm.snapshot().isEmpty();

        // 配置监听指纹：mtime 更旧但大小/内容变化也能检测
        java.nio.file.Path f = Files.createTempFile("monstamp1223", ".xml");
        try {
            TLMonitorConfigModule mon = new TLMonitorConfigModule("monstamp1223");
            mon.ifLog = false;
            Method stampM = TLMonitorConfigModule.class.getDeclaredMethod("fileStamp", String.class);
            stampM.setAccessible(true);
            String st1 = (String) stampM.invoke(mon, f.toString());
            long oldTime = System.currentTimeMillis() - 100000;
            Files.write(f, "<moduleConfig><x value=\"longer content\"/></moduleConfig>".getBytes(StandardCharsets.UTF_8));
            f.toFile().setLastModified(oldTime);
            String st2 = (String) stampM.invoke(mon, f.toString());
            String missing = (String) stampM.invoke(mon, f.toString() + ".missing");
            boolean stampOk = st1 != null && st2 != null && !st1.equals(st2) && missing == null;

            // delay 上限/不溢出：超大秒数被钳到一年内
            MonitorDelayHarness1223 md = new MonitorDelayHarness1223();
            md.setDelay("2000000000");
            SessionDelayHarness1223 sd = new SessionDelayHarness1223();
            sd.setDelay("2000000000");
            boolean delayOk = md.resolve(10) == 365 * 24 * 3600
                    && sd.resolve(30) == 365 * 24 * 3600;
            check("11 模块监控快照整体替换、配置监听指纹检测变更、delay 超大值钳制",
                    s1ok && replaced && cleared && stampOk && delayOk);
        } finally {
            Files.deleteIfExists(f);
        }
    }

    static void testUtilBoundaries() {
        // makeMsgChain 边界
        boolean chainOk = true;
        try {
            boolean emptyNull = TLMsgUtils.makeMsgChain() == null;
            boolean nullElem = TLMsgUtils.makeMsgChain((TLMsg) null) == null;
            TLMsg a = new TLMsg("a"), c = new TLMsg("c");
            TLMsg head = TLMsgUtils.makeMsgChain(a, null, c);
            boolean ok = head == a && a.getNextMsg() == c && c.getNextMsg() == null;
            chainOk = emptyNull && nullElem && ok;
        } catch (Throwable t) {
            chainOk = false;
        }

        // enCodeMsgBuf 边界校验
        boolean encOk = true;
        try {
            TLMsgUtils.enCodeMsgBuf("m", (byte) 1, 1, new byte[4], -1, 0);
            encOk = false;
        } catch (IllegalArgumentException expected) { }
        try {
            TLMsgUtils.enCodeMsgBuf("m", (byte) 1, 1, new byte[2], 5, 0);
            encOk = false;
        } catch (IllegalArgumentException expected) { }
        try {
            TLMsgUtils.enCodeMsgBuf("m", (byte) 1, 1, null, 3, 0);
            encOk = false;
        } catch (IllegalArgumentException expected) { }
        try {
            byte[] head = TLMsgUtils.enCodeMsgBuf("m", (byte) 1, 1, null, 0, 0);
            byte[] body = TLMsgUtils.enCodeMsgBuf("m", (byte) 1, 1, new byte[]{1, 2}, 2, 0);
            encOk &= head != null && head.length == TLMsgUtils.binaryHeaderLength
                    && body != null && body.length == TLMsgUtils.binaryHeaderLength + 2;
        } catch (Throwable t) {
            encOk = false;
        }

        // TLDataUtils 数值边界
        boolean dataOk = true;
        try {
            dataOk &= TLDataUtils.parseInt(Long.valueOf(5_000_000_000L), -1) == -1;
            dataOk &= TLDataUtils.parseInt(Long.valueOf(5L), -1) == 5;
            dataOk &= TLDataUtils.parseInt(Double.valueOf(3_000_000_000.0), -1) == -1;
            dataOk &= TLDataUtils.parseInt(Double.valueOf(3.9), -1) == 3;
            dataOk &= TLDataUtils.parseInt(Double.NaN, -1) == -1;
            dataOk &= TLDataUtils.getIntParam(Double.valueOf(3_000_000_000.0), -1) == -1;
            dataOk &= TLDataUtils.numberToInt(Double.valueOf(Double.POSITIVE_INFINITY)) == null;

            Map<String, Object> dm = new HashMap<>();
            dm.put("big", 3_000_000_000.0);
            dm.put("negBig", -3_000_000_000.0);
            dm.put("intD", 3.0);
            dm.put("frac", 3.5);
            dm.put("nan", Double.NaN);
            TLDataUtils.jsonDoubleToInt(dm);
            dataOk &= Long.valueOf(3_000_000_000L).equals(dm.get("big"))
                    && Long.valueOf(-3_000_000_000L).equals(dm.get("negBig"))
                    && Integer.valueOf(3).equals(dm.get("intD"))
                    && Double.valueOf(3.5).equals(dm.get("frac"))
                    && dm.get("nan") instanceof Double;

            Map<String, Object> km = new HashMap<>();
            km.put("k", 5_000_000_000.0);
            TLDataUtils.jsonDoubleToInt(km, "k");
            dataOk &= Double.valueOf(5_000_000_000.0).equals(km.get("k"));
        } catch (Throwable t) {
            dataOk = false;
        }

        check("12 makeMsgChain 空/null 安全、enCodeMsgBuf 长度校验、TLDataUtils 数值越界不静默截断",
                chainOk && encOk && dataOk);
    }

    static void testCheckpointNestedSaveDepth() throws Exception {
        java.nio.file.Path dir = Files.createTempDirectory("ckptnested1223");
        File root = dir.toFile();
        try {
            CheckpointHarness1223 cp = new CheckpointHarness1223("cpNested1223", null)
                    .initDir(root.getAbsolutePath() + File.separator);
            TLMsg m = new TLMsg("onLight").setParam("status", "light");
            cp.save(m, "modNest1223");
            File[] one = moduleFiles(root, "modNest1223");
            // 同一消息嵌套再次 save（demo 的 before 钩子递归触发）：复用同一文件、深度计数、pending 不重复增
            cp.save(m, "modNest1223");
            File[] stillOne = moduleFiles(root, "modNest1223");
            boolean sameFile = one.length == 1 && stillOne.length == 1
                    && one[0].equals(stillOne[0]) && cp.pending() == 1;
            // 内层 clear 只减深度，不删文件、不归零计数
            cp.clear(m, "modNest1223");
            boolean innerCleared = moduleFiles(root, "modNest1223").length == 1 && cp.pending() == 1;
            // 外层 clear 深度归零才删除文件并回收计数
            cp.clear(m, "modNest1223");
            boolean outerCleared = moduleFiles(root, "modNest1223").length == 0 && cp.pending() == 0;
            check("13 检查点同一消息嵌套 save 复用同一文件并按深度计数（clear 深度归零才删，不泄漏孤儿文件/计数）",
                    sameFile && innerCleared && outerCleared);
        } finally {
            deleteRecursively(dir);
        }
    }

    // ==================== 工具 ====================

    static File[] moduleFiles(File root, String module) {
        File md = new File(root, module);
        File[] arr = md.isDirectory()
                ? md.listFiles((d, n) -> n.endsWith(".json")) : null;
        if (arr == null) return new File[0];
        Arrays.sort(arr, Comparator.comparing(File::getName));
        return arr;
    }

    static String readText(File f) {
        try {
            return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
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
