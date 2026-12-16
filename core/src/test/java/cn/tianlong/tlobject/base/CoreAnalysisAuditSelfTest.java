package cn.tianlong.tlobject.base;

import cn.tianlong.tlobject.modules.LogLevel;
import org.xmlpull.v1.XmlPullParser;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static cn.tianlong.tlobject.base.TLParamString.*;

/**
 * 核心分析.txt 核实修复自测（runnable main，无 JUnit——仓库惯例）。
 */
public class CoreAnalysisAuditSelfTest {
    static int pass = 0, fail = 0;

    static class Harness extends TLBaseModule {
        final List<Object> seen = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch ticks = new CountDownLatch(3);
        Object consumeValue;
        boolean actCalled;
        int actRunCount;
        int emptyActionRunCount;

        Harness(String name) {
            super(name);
            ifLog = false;
        }

        @Override protected TLBaseModule init() { return this; }

        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            String action = msg.getAction() == null ? "" : msg.getAction();
            switch (action) {
                case "produce":
                    return createMsg().setParam("value", "fromFirst");
                case "consume":
                    consumeValue = msg.getParam("value");
                    return createMsg();
                case "hook":
                    return createMsg().setSystemParam(RESULTFORNEXTMSG, true)
                            .setSystemParam(MODULE_DONEXTMSG, false).setParam("x", "y");
                case "act":
                    actCalled = true;
                    return createMsg().setParam("acted", true);
                default:
                    return null;
            }
        }

        @Override
        protected TLMsg runAction(Object fromWho, TLMsg msg) {
            if (msg != null) {
                String a = msg.getAction();
                if ("act".equals(a))
                    actRunCount++;
                if (a == null || a.isEmpty())
                    emptyActionRunCount++;
            }
            return super.runAction(fromWho, msg);
        }

        public TLMsg tick(Object fromWho, TLMsg msg) {
            seen.add(msg.getParam("n"));
            Object n = msg.getParam("n");
            msg.setParam("n", (n instanceof Integer ? (Integer) n : 0) + 1);
            ticks.countDown();
            return createMsg();
        }

        void split(ConcurrentHashMap<String, ArrayList<TLMsg>> table) {
            splitActionsArray(table);
        }

        ScheduledExecutorService fixedDelay(TLMsg template) {
            return runActionWithFixedDelay("tick", this, template, 0, 20, TimeUnit.MILLISECONDS);
        }

        void selfRegister() {
            modules.put(name, this);
        }

        void before(String action, ArrayList<TLMsg> list) {
            if (beforeMsgTable == null)
                beforeMsgTable = new ConcurrentHashMap<>();
            beforeMsgTable.put(action, list);
        }

        TLMsg runList(ArrayList<TLMsg> list) {
            return doMsgList(list, null, null);
        }

        boolean self(String dest) {
            return ifToMySelf(dest);
        }

        Object parseConfig0(String name) {
            return parseConfig(name);
        }

        TLMsg exception0(Exception e) {
            return exception(null, e);
        }

        void destroyNow() {
            destroy(null, createMsg());
        }

        void monitorFactory(TLObjectFactory f) {
            moduleFactory = f;
            ifMonitor = true;
        }
    }

    static class NullModuleParamHarness extends Harness {
        NullModuleParamHarness() { super("nullParamHarness"); }
        @Override public TLMsg putMsg(String moduleName, TLMsg msg) { return null; }
        String moduleParam() { return getModuleParam("missing", "p"); }
    }

    static class MonitorFactory extends TLObjectFactory {
        int starts = 0, ends = 0;
        MonitorFactory() { super("monitorFactoryAudit", (String) null); }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override public TLMsg moduleActionStart(String module, TLMsg msg) {
            starts++;
            return msg;
        }
        @Override public TLMsg moduleActionEnd(String module, TLMsg msg, TLMsg returnMsg) {
            ends++;
            return returnMsg;
        }
    }

    static class DummyTarget implements IObject {
        @Override public String getName() { return "dummy"; }
        @Override public TLMsg putMsg(IObject toWho, TLMsg msg) { return null; }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) { return null; }
    }

    public static void main(String[] args) throws Exception {
        testSplitActionsArray();
        testFixedDelayCopyAndLifecycle();
        testThreadTaskOneTimeParams();
        testParseFileReset();
        testIfToMySelf();
        testNullGuards();
        testMonitorPairing();
        testMsgTableOnlyPreReturn();
        testBeforeHookStopWins();
        testAddMapAndClearAndCycle();
        testUrlMappingStrayMsgIgnored();
        System.out.println("[CoreAnalysisAuditSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testSplitActionsArray() {
        Harness h = new Harness("splitHarness");
        ConcurrentHashMap<String, ArrayList<TLMsg>> table = new ConcurrentHashMap<>();
        ArrayList<TLMsg> ab = new ArrayList<>();
        ab.add(new TLMsg().setAction("fromAB"));
        ArrayList<TLMsg> bc = new ArrayList<>();
        bc.add(new TLMsg().setAction("fromBC"));
        table.put("a;b", ab);
        table.put("b;c", bc);
        h.split(table);
        ArrayList<TLMsg> bList = table.get("b");
        boolean both = bList != null && bList.size() == 2;
        if (both) {
            java.util.Set<String> acts = new java.util.HashSet<>();
            for (TLMsg m : bList) acts.add(m.getAction());
            both = acts.contains("fromAB") && acts.contains("fromBC");
        }
        check("1 splitActionsArray 多键重叠合并保留两组消息", both
                && table.get("a") != null && table.get("a").size() == 1
                && table.get("c") != null && table.get("c").size() == 1);
    }

    static void testFixedDelayCopyAndLifecycle() throws Exception {
        Harness h = new Harness("fixedDelayHarness");
        TLMsg template = h.createMsg().setParam("n", 0);
        ScheduledExecutorService service = h.fixedDelay(template);
        boolean ran = h.ticks.await(3, TimeUnit.SECONDS);
        service.shutdownNow();
        boolean allZero = true;
        synchronized (h.seen) {
            for (Object v : h.seen)
                if (!Integer.valueOf(0).equals(v)) allZero = false;
        }
        check("2 定时任务每次执行使用消息副本（模板参数不被前次改写污染）",
                ran && allZero && Integer.valueOf(0).equals(template.getParam("n")));

        Harness h2 = new Harness("schedDestroyHarness");
        TLMsg t2 = h2.createMsg().setParam("n", 0);
        ScheduledExecutorService s2 = h2.runActionWithFixedDelay("tick", h2, t2, 60, 60, TimeUnit.SECONDS);
        h2.destroyNow();
        check("3 模块 destroy 关闭自身创建的调度器", s2.isShutdown());
    }

    static void testThreadTaskOneTimeParams() throws Exception {
        Harness owner = new Harness("ttOwner");
        DummyTarget target = new DummyTarget();
        TLMsg caller = new TLMsg().setAction("work")
                .setSystemParam(TASKTIMEOUT, 500).setSystemParam(TASKDELAYTIME, 100);
        TLBaseObject.ThreadTask task = new TLBaseObject.ThreadTask(owner, target, caller, owner);
        Field execField = TLBaseObject.ThreadTask.class.getDeclaredField("msg");
        execField.setAccessible(true);
        TLMsg execMsg = (TLMsg) execField.get(task);
        check("4 ThreadTask 构造时同步消费 callerMsg 的 timeout/delay，副本仍保留",
                caller.getSystemParam(TASKTIMEOUT) == null
                        && caller.getSystemParam(TASKDELAYTIME) == null
                        && Integer.valueOf(500).equals(execMsg.getSystemParam(TASKTIMEOUT))
                        && Integer.valueOf(100).equals(execMsg.getSystemParam(TASKDELAYTIME)));
    }

    static void testParseFileReset() throws Exception {
        File dir = Files.createTempDirectory("coreConfigReset").toFile();
        try {
            File f1 = new File(dir, "a.xml");
            Files.write(f1.toPath(), ("<moduleConfig><params><a value=\"1\"/></params></moduleConfig>")
                    .getBytes(StandardCharsets.UTF_8));
            File f2 = new File(dir, "b.xml");
            Files.write(f2.toPath(), ("<moduleConfig><params><b value=\"2\"/></params></moduleConfig>")
                    .getBytes(StandardCharsets.UTF_8));
            TLModuleConfig cfg = new TLModuleConfig();
            cfg.parseFile(f1);
            boolean first = cfg.getParams() != null && "1".equals(cfg.getParams().get("a"));
            cfg.parseFile(f2);
            check("5 parseFile(File) 重解析前复位旧参数",
                    first && cfg.getParams() != null && "2".equals(cfg.getParams().get("b"))
                            && !cfg.getParams().containsKey("a"));
        } finally {
            deleteRec(dir);
        }
    }

    static void testIfToMySelf() {
        Harness h = new Harness("selfName");
        check("6 无工厂时 destination=name 仍识别为自身",
                h.self("selfName") && !h.self("other") && h.self(null));
    }

    static void testNullGuards() {
        Harness h = new Harness("nullGuardHarness");
        boolean parseThrew = false, excThrew = false;
        Object parseResult = "not-null";
        TLMsg excResult = null;
        try {
            parseResult = h.parseConfig0("section");
        } catch (Throwable t) {
            parseThrew = true;
        }
        try {
            excResult = h.exception0(new RuntimeException("boom"));
        } catch (Throwable t) {
            excThrew = true;
        }
        NullModuleParamHarness nh = new NullModuleParamHarness();
        boolean paramThrew = false;
        String param = "x";
        try {
            param = nh.moduleParam();
        } catch (Throwable t) {
            paramThrew = true;
        }
        check("7 parseConfig mconfig=null / exception 无工厂 / getModuleParam 无响应均不 NPE",
                !parseThrew && parseResult == null && !excThrew && excResult != null
                        && !paramThrew && param == null);
    }

    static void testMonitorPairing() {
        Harness h = new Harness("monitorHarness");
        MonitorFactory f = new MonitorFactory();
        h.monitorFactory(f);
        TLMsg msg = h.createMsg().setAction("act").setSystemParam(MODULE_DONEXTMSG, false);
        h.getMsg(null, msg);
        check("8 getMsg 提前返回时监控 start/end 配对", f.starts == 1 && f.ends == 1);
    }

    static void testMsgTableOnlyPreReturn() {
        Harness h = new Harness("msgTableOnlyHarness");
        h.selfRegister();
        ArrayList<TLMsg> list = new ArrayList<>();
        list.add(new TLMsg().setAction("produce").setWaitFlag(true));
        list.add(new TLMsg().setAction("consume").setWaitFlag(true)
                .setSystemParam(MSGTABLEUSETYPE, MSGTABLEONLY)
                .setSystemParam(USEPRERETURNMSG, true));
        h.runList(list);
        check("9 doMsgList MSGTABLEONLY 分支仍注入上一步返回值",
                "fromFirst".equals(h.consumeValue));
    }

    static void testBeforeHookStopWins() {
        Harness h = new Harness("beforeStopHarness");
        h.selfRegister();
        ArrayList<TLMsg> hooks = new ArrayList<>();
        hooks.add(new TLMsg().setAction("hook").setWaitFlag(true));
        h.before("act", hooks);
        TLMsg req = h.createMsg().setAction("act");
        TLMsg result = h.getMsg(null, req);
        check("10 before 钩子 RESULTFORNEXTMSG+DONEXTMSG=false 阻止后续 action",
                h.actRunCount == 0 && h.emptyActionRunCount == 0 && !h.actCalled
                        && result != null && "y".equals(result.getParam("x")));
    }

    static void testAddMapAndClearAndCycle() {
        TLMsg m = new TLMsg();
        HashMap raw = new HashMap();
        raw.put(null, "nullKey");
        raw.put(5, "five");
        m.setArgs(raw);
        boolean threw = false;
        try {
            m.addMap(raw);
        } catch (Throwable t) {
            threw = true;
        }
        check("11 addMap 快照 key：null key 跳过、map==args 不自改 CME",
                !threw && "five".equals(m.getParam("5")));

        TLMsg c = new TLMsg().setAction("x");
        c.clear();
        check("12 TLMsg.clear 后 action 复位为 null", c.getAction() == null);

        TLMsg a = new TLMsg().setAction("a");
        TLMsg b = new TLMsg().setAction("b");
        a.setNextMsg(b);
        b.setNextMsg(a);
        TLMsg copy = new TLMsg().copyFromWithChain(a);
        int len = 0;
        String acts = "";
        for (TLMsg n = copy; n != null && len < 10; n = n.getNextMsg()) {
            len++;
            acts += n.getAction() == null ? "null" : n.getAction();
        }
        check("13 copyFromWithChain 遇 nextMsg 成环截断不死循环",
                len == 2 && "ab".equals(acts));
    }

    static void testUrlMappingStrayMsgIgnored() throws Exception {
        File dir = Files.createTempDirectory("coreUrlMapStray").toFile();
        try {
            File f = new File(dir, "urlmap.xml");
            Files.write(f.toPath(), ("<moduleConfig><url-mapping>"
                    + "<url value=\"/a\"><msg action=\"a\"/></url>"
                    + "<msg action=\"stray\"/>"
                    + "<url value=\"/b\"><msg action=\"b\"/></url>"
                    + "</url-mapping></moduleConfig>").getBytes(StandardCharsets.UTF_8));
            UrlMapConfigStub cfg = new UrlMapConfigStub();
            cfg.parse(f.getAbsolutePath());
            boolean aOk = cfg.parsed != null && cfg.parsed.get("/a") != null
                    && cfg.parsed.get("/a").size() == 1
                    && "a".equals(cfg.parsed.get("/a").get(0).getAction());
            boolean bOk = cfg.parsed != null && cfg.parsed.get("/b") != null
                    && cfg.parsed.get("/b").size() == 1
                    && "b".equals(cfg.parsed.get("/b").get(0).getAction());
            check("14 url-mapping 标签外 stray <msg> 不追加到上一个条目", aOk && bOk);
        } finally {
            deleteRec(dir);
        }
    }

    static class UrlMapConfigStub extends TLModuleConfig {
        LinkedHashMap<String, ArrayList<TLMsg>> parsed;

        @Override
        protected void myConfig(XmlPullParser xpp) {
            if ("url-mapping".equals(xpp.getName())) {
                try {
                    parsed = getLinkHashMsgList(xpp, "url-mapping", "url");
                } catch (Throwable t) {
                    throw new RuntimeException(t);
                }
            }
        }
    }

    static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] cs = f.listFiles();
            if (cs != null) for (File c : cs) deleteRec(c);
        }
        f.delete();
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
