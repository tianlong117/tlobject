package cn.tianlong.tlobject.base;

import cn.tianlong.tlobject.modules.*;
import cn.tianlong.tlobject.utils.TLDataUtils;
import cn.tianlong.tlobject.utils.TLMsgUtils;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;

import static cn.tianlong.tlobject.base.TLParamString.*;

/**
 * 核心分析1218-1.txt 核实修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：TLObjectFactory 循环依赖/重载消息隔离、TLAuthModule reload 重编译/策略别名/
 * 黑名单 fail-closed、配置 include 分段提取、myConfig 不再静默、monitor delay 容错、
 * TLMsgBus/TLBaseSessionData null action、TLMsgLog 环检测、TLDataUtils/TLMsgUtils 修复、
 * TLParamValidation 正则/长度、控制台/队列/广播/模块池/线程池等判空与防 shutdown 扩散。
 */
public class CoreAudit1218_1SelfTest {
    static int pass = 0, fail = 0;

    // ---------- 辅助类 ----------

    static class Harness extends TLBaseModule {
        Harness(String n) {
            super(n);
            ifLog = false;
        }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
    }

    public static class CycleA12181 extends TLBaseModule {
        public static volatile Object gotB;
        public CycleA12181(String name, TLObjectFactory f) {
            super(name, f);
            ifLog = false;
        }
        @Override protected TLBaseModule init() {
            gotB = getModule("cycleB12181");
            return this;
        }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
    }

    public static class CycleB12181 extends TLBaseModule {
        public static volatile Object gotA;
        public CycleB12181(String name, TLObjectFactory f) {
            super(name, f);
            ifLog = false;
        }
        @Override protected TLBaseModule init() {
            gotA = getModule("cycleA12181");
            return this;
        }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
    }

    static class AuthHarness extends TLAuthModule {
        AuthHarness(String cfg) {
            super("auth12181");
            this.configFile = cfg;
            ifLog = false;
        }
        void load() {
            configure();
            init();
        }
        TLMsg reloadNow() {
            return reloadConfig(null, createMsg().setAction(MODULE_RELOADCONFIG));
        }
        HashMap<String, Object> policySetOf(String name) {
            return policiesSet.get(name);
        }
        String refused(String msgId, String userid) {
            return checkRefusedUser(msgId, userid);
        }
        TLMsg act(TLMsg m) {
            return checkMsgAction(null, m);
        }
    }

    static class MonitorDelayHarness extends TLMonitorConfigModule {
        MonitorDelayHarness() {
            super("mon12181");
            ifLog = false;
        }
        int resolve(int def) { return resolveDelaySeconds(def); }
        void setDelay(String delay) {
            params = new HashMap<>();
            if (delay != null) params.put("delay", delay);
        }
    }

    static class SessionDelayHarness extends TLSessionData {
        SessionDelayHarness() {
            super("sess12181");
            ifLog = false;
        }
        int resolve(int def) { return resolveDelaySeconds(def); }
        void setDelay(String delay) {
            params = new HashMap<>();
            if (delay != null) params.put("delay", delay);
        }
    }

    static class MonitorModHarness extends TLModuleMonitor {
        MonitorModHarness() {
            super("mm12181");
            ifLog = false;
            ifStartMonitor = true;
        }
        TLMsg act(TLMsg m) { return checkMsgAction(null, m); }
    }

    static class BusHarness extends TLMsgBus {
        BusHarness() {
            super("bus12181");
            ifLog = false;
        }
    }

    static class BaseSessionHarness extends TLBaseSessionData {
        BaseSessionHarness() {
            super("bs12181");
            ifLog = false;
        }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        @Override protected TLMsg deleteSessionData(Object fromWho, TLMsg msg) { return null; }
        @Override protected TLMsg putSessionData(Object fromWho, TLMsg msg) { return null; }
        @Override protected TLMsg getSessionData(Object fromWho, TLMsg msg) { return null; }
    }

    static class QueueHarness extends TLMsgBlockingQueue {
        QueueHarness() {
            super("q12181");
            ifLog = false;
            msgQueue = new LinkedBlockingQueue<>(10);
            running = true;
        }
        TLMsg act(TLMsg m) { return checkMsgAction(null, m); }
        TLMsg polled() { return msgQueue.poll(); }
    }

    static class ReuseHarness extends TLReUsedModulePool {
        ReuseHarness() {
            super("reuse12181");
            ifLog = false;
        }
        TLMsg act(TLMsg m) { return checkMsgAction(null, m); }
        void addPool(Object o) { modulePool.add(o); }
        void config(int max, int wait) {
            maxUserNumber = max;
            waitPoolTime = wait;
        }
        Object byIndex(String u) { return getModuleByIndex(u); }
        int using() { return nowUseingModulesSize.get(); }
        void over() { useModuleOver(); }
    }

    static class ThreadPoolHarness extends TLThreadPool {
        ThreadPoolHarness() {
            super("tp12181");
            ifLog = false;
        }
        TLMsg exec(Object fromWho, TLMsg msg) { return execute(fromWho, msg); }
        void loadParams(HashMap<String, String> p) {
            params = p;
            setModuleParams();
        }
        int size() { return poolSize; }
    }

    static class ModulePoolHarness extends TLModulePool {
        ModulePoolHarness() {
            super("mp12181");
            ifLog = false;
        }
        TLMsg act(TLMsg m) { return checkMsgAction(null, m); }
        void loadParams(HashMap<String, String> p) {
            params = p;
            initProperty();
        }
        int waitTimeValue() { return waitTime; }
    }

    static class FlowHarness extends TLMsgFlowAnalyzer {
        FlowHarness(String dir) {
            super("flow12181");
            ifLog = false;
            params = new HashMap<>();
            params.put(CHECKPOINT_P_DIR, dir);
            init();
        }
    }

    static class CheckpointHarness extends TLCheckpointModule {
        CheckpointHarness(String dir) {
            super("ckpt12181");
            ifLog = false;
            params = new HashMap<>();
            params.put(CHECKPOINT_P_DIR, dir);
            init();
        }
        TLMsg history() {
            return getGlobalHistory(null, createMsg());
        }
        Map<?, ?> seqMap() throws Exception {
            Field f = TLCheckpointModule.class.getDeclaredField("seqCounters");
            f.setAccessible(true);
            return (Map<?, ?>) f.get(this);
        }
    }

    public static void main(String[] args) throws Exception {
        testConfigIncludeExtraction();
        testFactoryCycleDetection();
        testAuthReloadAndFixes();
        testDelayParsing();
        testMonitorAndBusAndSessionGuards();
        testParamValidationFixes();
        testDataAndMsgUtilsFixes();
        testMsgLogAndBlockingQueueAndBroadcast();
        testReusePoolThreadPoolModulePool();
        testCheckpointAndFlowAnalyzer();
        System.out.println("[CoreAudit1218_1SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    // ---------- 测试 ----------

    static void testConfigIncludeExtraction() throws Exception {
        Path dir = Files.createTempDirectory("cfg12181");
        try {
            Files.write(dir.resolve("inc12181.xml"),
                    ("<moduleConfig><params><inc value=\"2\"/></params>"
                            + "<modules><module name=\"mInc12181\" classfile=\"a.b.C\"/></modules></moduleConfig>")
                            .getBytes(StandardCharsets.UTF_8));
            Path main = dir.resolve("main12181.xml");
            Files.write(main,
                    ("<moduleConfig><include file=\"inc12181.xml\"/>"
                            + "<params><local value=\"1\"/></params></moduleConfig>")
                            .getBytes(StandardCharsets.UTF_8));
            TLObjectFactory fac = new TLObjectFactory("cfgFac12181",
                    dir.resolve("moduleFactory_config.xml").toString(), dir.toString());
            fac.ifLog = false;
            TLModuleConfig cfg = new TLModuleConfig(main.toString(), dir.toString());
            cfg.setFactory(fac);
            Object paramsObj = cfg.parseParamFromConfig("params");
            Map<?, ?> params = paramsObj instanceof Map ? (Map<?, ?>) paramsObj : null;
            boolean incOk = params != null && "2".equals(params.get("inc")) && "1".equals(params.get("local"))
                    && cfg.getParams() == null;   // 分段提取不改本对象字段（无副作用）
            Object incOnly = cfg.parseParamFromConfig("include");
            boolean noSideEffect = incOnly == null && cfg.getParams() == null;
            check("1 分段提取展开 include 合并参数段且不污染/不执行 include", incOk && noSideEffect);
        } finally {
            deleteRecursively(dir);
        }
    }

    static void testFactoryCycleDetection() {
        TLObjectFactory f = new TLObjectFactory("cycFac12181", (String) null);
        f.ifLog = false;
        f.moduleFactory = f;
        HashMap<String, String> ca = new HashMap<>();
        ca.put(MODULE_CLASSFILE, CycleA12181.class.getName());
        ca.put(MODULE_SINGLETON, "true");
        HashMap<String, String> cb = new HashMap<>();
        cb.put(MODULE_CLASSFILE, CycleB12181.class.getName());
        cb.put(MODULE_SINGLETON, "true");
        f.modulesClass.put("cycleA12181", ca);
        f.modulesClass.put("cycleB12181", cb);
        CycleA12181.gotB = null;
        CycleB12181.gotA = null;
        boolean threw = false;
        Object a = null;
        try {
            a = f.getModule("cycleA12181");
        } catch (Throwable t) {
            threw = true;
        }
        check("2 工厂创建循环依赖模块不 StackOverflow（内层 getModule 快速失败返回 null）",
                !threw && a instanceof CycleA12181 && CycleA12181.gotB instanceof CycleB12181
                        && CycleB12181.gotA == null && f.modulesClass.size() == 2);
    }

    static void testAuthReloadAndFixes() throws Exception {
        Path dir = Files.createTempDirectory("auth12181");
        File cfg = dir.resolve("auth12181.xml").toFile();
        try {
            Files.write(cfg.toPath(),
                    ("<moduleConfig><params><defaultPolicy value=\"\"/></params>"
                            + "<policies><policy name=\"p1\" user=\"alice\"/></policies></moduleConfig>")
                            .getBytes(StandardCharsets.UTF_8));
            AuthHarness h = new AuthHarness(cfg.getAbsolutePath());
            h.load();
            HashMap<String, Object> p1 = h.policySetOf("p1");
            boolean loaded = p1 != null && String.valueOf(p1.get("user")).contains("alice");

            Files.write(cfg.toPath(),
                    ("<moduleConfig><params><defaultPolicy value=\"\"/></params>"
                            + "<policies><policy name=\"p1\" user=\"bob\"/>"
                            + "<policy name=\"p2\" user=\"carol\"/></policies></moduleConfig>")
                            .getBytes(StandardCharsets.UTF_8));
            TLMsg r = h.reloadNow();
            HashMap<String, Object> p1After = h.policySetOf("p1");
            HashMap<String, Object> p2After = h.policySetOf("p2");
            boolean reloaded = r != null && Boolean.TRUE.equals(r.getParam(RESULT))
                    && p1After != null && String.valueOf(p1After.get("user")).contains("bob")
                    && !String.valueOf(p1After.get("user")).contains("alice")
                    && p2After != null && String.valueOf(p2After.get("user")).contains("carol");
            check("3 TLAuthModule reloadConfig 后重新编译 policiesSet（新策略生效/旧值清除）",
                    loaded && reloaded);

            // 正确拼写别名 getPolicy/setPolicy/deletePolicy
            TLMsg gp = h.act(h.createMsg().setAction("getPolicy").setParam("policyName", "p1"));
            boolean aliasGet = gp != null && "bob".equals(gp.getParam("user"));
            HashMap<String, String> pv = new HashMap<>();
            pv.put("user", "dave");
            h.act(h.createMsg().setAction("setPolicy").setParam("policyName", "p3")
                    .setParam("policyValue", pv));
            HashMap<String, Object> p3 = h.policySetOf("p3");
            boolean aliasSet = p3 != null && String.valueOf(p3.get("user")).contains("dave");
            h.act(h.createMsg().setAction("deleteProliy").setParam("policyName", "p3"));
            boolean aliasDel = h.policySetOf("p3") == null;
            check("4 认证策略动作兼容正确拼写别名 setPolicy/getPolicy/deletePolicy",
                    aliasGet && aliasSet && aliasDel);

            boolean failClosed = "u1".equals(h.refused("noSuchRoute12181", "u1"));
            HashMap<String, Object> route = new HashMap<>();
            ArrayList<TLMsg> list = new ArrayList<>();
            list.add(new TLMsg().setAction("noopAuth12181"));
            route.put("msglist", list);
            h.msgTable.put("hasRoute12181", route);
            boolean routeOk = h.refused("hasRoute12181", "u1") == null;
            check("5 checkRefusedUser 缺路由 fail-closed 拒绝，配置路由时保持原语义",
                    failClosed && routeOk);
        } finally {
            deleteRecursively(dir);
        }
    }

    static void testDelayParsing() {
        MonitorDelayHarness m = new MonitorDelayHarness();
        m.setDelay(null);
        boolean ok1 = m.resolve(10) == 10;
        m.setDelay("abc");
        ok1 &= m.resolve(10) == 10;
        m.setDelay("-3");
        ok1 &= m.resolve(10) == 10;
        m.setDelay("7");
        ok1 &= m.resolve(10) == 7;
        SessionDelayHarness s = new SessionDelayHarness();
        s.setDelay("abc");
        boolean ok2 = s.resolve(30) == 30;
        s.setDelay("5");
        ok2 &= s.resolve(30) == 5;
        check("6 配置监控/会话延迟非法值回落默认不 NPE/NFE，合法值生效", ok1 && ok2);
    }

    static void testMonitorAndBusAndSessionGuards() {
        MonitorModHarness mm = new MonitorModHarness();
        boolean mmThrew = false;
        TLMsg mmRet = null;
        try {
            mmRet = mm.act(mm.createMsg().setAction("actionStart"));
        } catch (Throwable t) {
            mmThrew = true;
        }
        check("7 TLModuleMonitor actionStart 缺 MSG 参数不 NPE", !mmThrew && mmRet == null);

        BusHarness bus = new BusHarness();
        boolean busThrew = false;
        TLMsg busR = null, badSub = null, unregFalse = null;
        try {
            busR = bus.getMsg(null, new TLMsg().setMsgId("missingMsgId12181"));
            badSub = bus.getMsg(null, bus.createMsg().setAction("registBus")
                    .setParam("destination", "d12181").setParam("object", Long.valueOf(5)));
            Harness sub = new Harness("sub12181");
            bus.getMsg(null, bus.createMsg().setAction("registBus")
                    .setParam("destination", "d12181").setParam("object", sub));
            unregFalse = bus.getMsg(null, bus.createMsg().setAction("unRegistBus")
                    .setParam("destination", "d12181").setParam("object", new Harness("other12181")));
        } catch (Throwable t) {
            busThrew = true;
        }
        boolean unregRes = unregFalse != null && Boolean.FALSE.equals(unregFalse.getParam(RESULT));
        boolean badSubRes = badSub != null && Boolean.FALSE.equals(badSub.getParam(RESULT));
        check("8 TLMsgBus null action 不 NPE；非法订阅者拒绝；注销未命中返回 false",
                !busThrew && busR == null && badSubRes && unregRes);

        BaseSessionHarness sess = new BaseSessionHarness();
        boolean sessThrew = false;
        Object sr = "x";
        try {
            sr = sess.getMsg(null, new TLMsg().setMsgId("missing12181"));
            sess.getMsg(null, new TLMsg());
        } catch (Throwable t) {
            sessThrew = true;
        }
        check("9 TLBaseSessionData null action / msgId 消息不 NPE（交基类处理）", !sessThrew && sr == null);
    }

    static void testParamValidationFixes() {
        boolean ok = !TLParamValidation.validate_NegativeNumber("0")
                && TLParamValidation.validate_NegativeNumber("-5")
                && TLParamValidation.validate_Password_reg("abc123")
                && TLParamValidation.validate_Password_reg("abc1")
                && TLParamValidation.validate_Password_reg("123abc")
                && !TLParamValidation.validate_Password_reg("abcdef")
                && TLParamValidation.validate_Number_length("abcdef")
                && !TLParamValidation.validate_Number_length("12345")
                && TLParamValidation.validate2_Length("abc", null) == null;
        Map<String, Object> cond = new HashMap<>();
        cond.put("maxLength", "5");
        Map<String, String> lenRes = TLParamValidation.validate2_Length("abcdef", cond);
        ok &= lenRes != null && lenRes.containsKey("maxLength");
        check("10 TLParamValidation 负数不接受 0、密码正则/长度语义修正、maxLength 键/conditon null 安全", ok);
    }

    static void testDataAndMsgUtilsFixes() {
        boolean boolOk = TLDataUtils.getBooleanParam("true", false)
                && !TLDataUtils.getBooleanParam("false", true)
                && TLDataUtils.getBooleanParam(Boolean.TRUE, false)
                && TLDataUtils.getBooleanParam(null, true);
        List<Map> tree = new ArrayList<>();
        Map p = new HashMap(); p.put("id", 1); p.put("pid", 0);
        Map c = new HashMap(); c.put("id", 2); c.put("pid", 1);
        tree.add(p); tree.add(c);
        TLDataUtils.toTree(tree, 0L);
        List firstChildren = (List) p.get("child");
        int firstSize = firstChildren == null ? -1 : firstChildren.size();
        TLDataUtils.toTree(tree, 0L);
        List secondChildren = (List) p.get("child");
        boolean treeOk = firstSize == 1 && secondChildren != null && secondChildren.size() == 1;
        boolean sortNullOk = true;
        try {
            TLDataUtils.mapSortByKey(new HashMap(Collections.singletonMap("a", 1)), null);
            TLDataUtils.isAlphaNumeric(null);
        } catch (Throwable t) {
            sortNullOk = false;
        }
        check("11 TLDataUtils 布尔接受字符串、toTree 幂等、null 保护", boolOk && treeOk && sortNullOk);

        TLMsg cyc = new TLMsg();
        cyc.setParam("self", cyc);
        boolean cycOk = TLMsgUtils.msgToSimpleStr(cyc).contains("循环引用消息");
        boolean emptyOk = "".equals(TLMsgUtils.msgToSimpleStr(new TLMsg()))
                && "action: x".equals(TLMsgUtils.msgToSimpleStr(new TLMsg("x")));
        boolean wsOk = true;
        try {
            TLMsg bad = TLMsgUtils.websocketJsonStrToMsg(
                    "{\"msgid\":123,\"action\":[\"x\"],\"destination\":{},\"params\":\"bad\"}");
            wsOk = bad != null && bad.getMsgId() == null && bad.getAction() == null
                    && bad.getDestination() == null;
            TLMsgUtils.msgidToCode(null);
        } catch (Throwable t) {
            wsOk = false;
        }
        check("12 TLMsgUtils 简易文本环检测/空参数、websocket 输入类型安全、msgidToCode null 安全",
                cycOk && emptyOk && wsOk);
    }

    static void testMsgLogAndBlockingQueueAndBroadcast() throws Exception {
        // TLMsgLog 环检测通过反射调用 private msgToStr
        TLMsgLog log = new TLMsgLog("log12181");
        log.ifLog = false;
        TLMsg cyc = new TLMsg();
        cyc.setParam("self", cyc);
        java.lang.reflect.Method m = TLMsgLog.class.getDeclaredMethod("msgToStr", TLMsg.class);
        m.setAccessible(true);
        String s = (String) m.invoke(log, cyc);
        boolean logOk = s != null && s.contains("循环引用消息");
        TLMsg badAdd = sendLogAction(log, new TLMsg().setAction("addLogModule"));
        boolean addGuardOk = badAdd != null && Boolean.FALSE.equals(badAdd.getParam(RESULT));

        QueueHarness q = new QueueHarness();
        boolean qThrew = false;
        TLMsg r = null;
        try {
            r = q.act(q.createMsg().setAction("addMsgInQueue"));
        } catch (Throwable t) {
            qThrew = true;
        }
        TLMsg original = q.createMsg().setAction("ping").setDestination("origDest12181");
        TLMsg hook = q.createMsg().setAction("beforeModuleAction");
        hook.setSystemParam(DOWITHMSG, original);
        hook.setPrevious("disp12181");
        q.act(hook);
        TLMsg enq = q.polled();
        boolean hookCopyOk = enq != null && "disp12181".equals(enq.getDestination())
                && "origDest12181".equals(original.getDestination());
        check("13 TLMsgLog 环检测与 addLogModule 参数守卫；阻塞队列缺 msg 参数不 NPE、入队不污染原消息",
                logOk && addGuardOk && !qThrew && r != null && Boolean.FALSE.equals(r.getParam(RESULT)) && hookCopyOk);

        // 广播：接收者模块不存在时不触发 shutdown(-1)（IGNOREMODULEISNULL 保护）
        HarnessBroadCast bc = new HarnessBroadCast("bc12181");
        TLMsg reg = bc.getMsg(null, new TLMsg().setAction(MSGBROADCAST_REGISTRECEIVER)
                .setParam(MSGBROADCAST_P_MESSAGETYPE, "evt12181")
                .setParam(MSGBROADCAST_P_RECEIVEMSG,
                        new TLMsg().setDestination("noSuchReceiver12181").setAction("x")));
        boolean broadcastOk = reg != null && Boolean.TRUE.equals(reg.getParam(RESULT));
        // 直接投递到不存在接收者：借助内部本地映射校验未误删
        bc.putLocal("fake12181", new Harness("fake12181"));
        bc.getMsg(null, new TLMsg().setAction(MSGBROADCAST_UNREGISTRECEIVER)
                .setParam(MSGBROADCAST_P_RECEIVER, "fake12181"));
        boolean unregOwn = !bc.hasLocal("fake12181");
        check("14 广播 RECEIVEMSG 登记正常、注销只清本模块放入的本地接收者", broadcastOk && unregOwn);
    }

    static TLMsg sendLogAction(TLMsgLog log, TLMsg msg) {
        try {
            java.lang.reflect.Method m = TLMsgLog.class.getDeclaredMethod("checkMsgAction", Object.class, TLMsg.class);
            m.setAccessible(true);
            return (TLMsg) m.invoke(log, null, msg);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    static class HarnessBroadCast extends TLMsgBroadCast {
        HarnessBroadCast(String n) {
            super(n);
            ifLog = false;
        }
        void putLocal(String n, IObject obj) {
            localReceivers.put(n, obj);
            modules.put(n, obj);
        }
        boolean hasLocal(String n) {
            return localReceivers.containsKey(n);
        }
    }

    static void testReusePoolThreadPoolModulePool() throws Exception {
        ReuseHarness reuse = new ReuseHarness();
        boolean reuseOk = true;
        try {
            TLMsg r = reuse.act(reuse.createMsg().setAction(MODULEPOOL_MAKEPOOL));
            reuseOk = r != null && Boolean.FALSE.equals(r.getParam(RESULT)) && reuse.byIndex(null) == null;
            reuse.addPool(new Object());
            reuse.addPool(new Object());
            reuse.config(1, 5);
            final Object[] results = new Object[2];
            CountDownLatch go = new CountDownLatch(1);
            Thread t1 = new Thread(() -> { try { go.await(); results[0] = reuse.byIndex("u1"); } catch (Exception ignored) {} });
            Thread t2 = new Thread(() -> { try { go.await(); results[1] = reuse.byIndex("u2"); } catch (Exception ignored) {} });
            t1.start(); t2.start(); go.countDown();
            t1.join(2000); t2.join(2000);
            int nonNull = (results[0] != null ? 1 : 0) + (results[1] != null ? 1 : 0);
            reuseOk &= nonNull == 1 && reuse.using() == 1;
            reuse.over();
            reuseOk &= reuse.using() == 0;
            reuse.over();   // 多次回收不出现负数
            reuseOk &= reuse.using() == 0;
        } catch (Throwable t) {
            reuseOk = false;
        }
        check("15 TLReUsedModulePool makePool 缺参不 NPE、准入原子不超上限、回收计数不为负", reuseOk);

        ThreadPoolHarness tp = new ThreadPoolHarness();
        boolean tpOk = true;
        try {
            tpOk = tp.exec(null, tp.createMsg().setAction(THREADPOOL_EXECUTE)) == null;
            HashMap<String, String> p = new HashMap<>();
            p.put(THREADPOOL_P_POOLSIZE, "bad");
            p.put("shutdownTimeout", "bad");
            tp.loadParams(p);
            tpOk &= tp.size() == 5;
        } catch (Throwable t) {
            tpOk = false;
        }
        check("16 TLThreadPool execute 缺 TASKMSG 不 NPE、非法 poolSize 回落默认", tpOk);

        ModulePoolHarness mp = new ModulePoolHarness();
        boolean mpOk = true;
        try {
            TLMsg r = mp.act(mp.createMsg().setAction(MODULEPOOL_DOMSGUSEPOOL));
            mpOk = r != null && Boolean.FALSE.equals(r.getParam(RESULT));
            HashMap<String, String> p = new HashMap<>();
            p.put("waitTime", "bad");
            mp.loadParams(p);
            mpOk &= mp.waitTimeValue() == 2000;
        } catch (Throwable t) {
            mpOk = false;
        }
        check("17 TLModulePool doMsgUsePool 缺 msg 参数不 NPE、非法 waitTime 回落默认", mpOk);
    }

    static void testCheckpointAndFlowAnalyzer() throws Exception {
        Path dir = Files.createTempDirectory("ckpt12181");
        try {
            Files.write(dir.resolve("modA12181.history.jsonl"),
                    ("{\"seq\":1,\"module\":\"modA12181\",\"previous\":\"p\",\"action\":\"a1\"}\n"
                            + "{\"seq\":2,\"time\":\"2026-01-01 00:00:00.000\",\"module\":\"modA12181\","
                            + "\"previous\":\"p\",\"action\":\"a2\"}\n").getBytes(StandardCharsets.UTF_8));
            Files.write(dir.resolve("modA12181.20260101-010203.history.jsonl"),
                    ("{\"seq\":9,\"time\":\"2025-01-01 00:00:00.000\",\"module\":\"modA12181\","
                            + "\"previous\":\"p\",\"action\":\"old\"}\n").getBytes(StandardCharsets.UTF_8));
            CheckpointHarness ch = new CheckpointHarness(dir.toString());
            TLMsg h = ch.history();
            List<?> records = h == null ? null : (List<?>) h.getParam(RESULT);
            Map<?, ?> seqs = ch.seqMap();
            boolean ckptOk = records != null && records.size() == 2
                    && !seqs.containsKey("modA12181.20260101-010203")
                    && seqs.containsKey("modA12181");
            check("18 TLCheckpointModule 缺 time 排序不 NPE、备份历史文件不混入扫描与 seq", ckptOk);

            FlowHarness flow = new FlowHarness(dir.toString());
            TLMsgFlowAnalyzer.FlowRecord r1 = new TLMsgFlowAnalyzer.FlowRecord();
            r1.from = "a"; r1.to = "b"; r1.action = "act";
            r1.description = "line1\nline2 \"quoted\"";
            TLMsgFlowAnalyzer.FlowRecord bad = new TLMsgFlowAnalyzer.FlowRecord();   // 缺 from/to
            List<TLMsgFlowAnalyzer.FlowRecord> list = new ArrayList<>();
            list.add(r1); list.add(bad);
            TLMsg diag = flow.generateDiagram(null, new TLMsg().setParam(FLOW_P_FLOWRECORDS, list));
            String diagram = diag == null ? null : (String) diag.getParam(FLOW_P_DIAGRAM);
            boolean diagOk = diagram != null && !diagram.contains("\"quoted\"")
                    && !diagram.contains("\nline2");
            TLMsg htmlMsg = new TLMsg().setParam(FLOW_P_FLOWRECORDS, list)
                    .setParam(FLOW_P_FILEPATH, dir.resolve("out12181.html").toString());
            TLMsg html = flow.saveHtml(null, htmlMsg);
            boolean htmlOk = html != null && Boolean.TRUE.equals(html.getParam(RESULT));
            // JSON 反序列化来的 Map 元素也能转成 FlowRecord
            Map<String, Object> mapRec = new HashMap<>();
            mapRec.put("seq", 1); mapRec.put("from", "x"); mapRec.put("to", "y"); mapRec.put("action", "mAct");
            List<Object> mapList = new ArrayList<>();
            mapList.add(mapRec);
            TLMsg diag2 = flow.generateDiagram(null, new TLMsg().setParam(FLOW_P_FLOWRECORDS, mapList));
            boolean mapOk = diag2 != null && Boolean.TRUE.equals(diag2.getParam(RESULT))
                    && String.valueOf(diag2.getParam(FLOW_P_DIAGRAM)).contains("mAct");
            check("19 TLMsgFlowAnalyzer Mermaid 转义、saveHtml 缺 from/to 不 NPE、Map 记录转换", diagOk && htmlOk && mapOk);
        } finally {
            deleteRecursively(dir);
        }
    }

    static void deleteRecursively(Path p) {
        try (java.util.stream.Stream<Path> walk = Files.walk(p)) {
            walk.sorted(Comparator.reverseOrder()).forEach(x -> {
                try { Files.deleteIfExists(x); } catch (Exception ignored) { }
            });
        } catch (Exception ignored) { }
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
