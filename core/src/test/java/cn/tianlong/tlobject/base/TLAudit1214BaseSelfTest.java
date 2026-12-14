package cn.tianlong.tlobject.base;

import cn.tianlong.tlobject.modules.LogLevel;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static cn.tianlong.tlobject.base.TLParamString.*;

/**
 * 消息对象分析1214 base 层修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：setParam 非字符串值 / getParam 空 params、异步发送不改写调用方 waitFlag
 * 且消息可复用、IFTASKRESULT 契约保留、taskResultMsg 字符串配置不再 CCE、
 * reloadModule 保留 familyName、TLModuleConfig 重解析复位、启动路径拼接。
 */
public class TLAudit1214BaseSelfTest implements TLParamString {
    private static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        testSetParamAndGetParam();
        testAsyncPutMsgReuse();
        testTaskResultMsgString();
        testConfigParseReset();
        testJoinPath();
        testReloadFamilyName();
        testFactoryPutLogNullTag();
        System.out.println("\n==== TLAudit1214BaseSelfTest: passed=" + passed + ", failed=" + failed + " ====");
        if (failed > 0)
            System.exit(1);
    }

    // ==================== 测试模块 ====================
    public static class ProbeModule extends TLBaseModule {
        public ProbeModule() { super(); }
        public ProbeModule(String name) { super(name); }
        public ProbeModule(String name, TLObjectFactory factory) { super(name, factory); }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            return createMsg().setParam(RESULT, true);
        }
        @Override public void putLog(String content, LogLevel level) { }
        @Override public void putLog(String content, LogLevel level, String tag) { }
        @Override public void putLog(Exception e, LogLevel level, String tag) { }
    }

    public static class AsyncSender extends TLBaseObject {
        public AsyncSender() { super("asyncSender"); }
        public TLMsg send(IObject toWho, TLMsg msg) { return putMsg(toWho, msg); }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) { return null; }
    }

    public static class RecordingTarget extends TLBaseObject {
        final List<TLMsg> received = new CopyOnWriteArrayList<>();
        final CountDownLatch latch;
        public RecordingTarget(int expected) {
            super("recordingTarget");
            latch = new CountDownLatch(expected);
        }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            TLMsg copy = new TLMsg();
            copy.copyFrom(msg);
            received.add(copy);
            latch.countDown();
            return createMsg().setParam(RESULT, true).setParam("echo", msg.getParam("v"));
        }
    }

    public static class ResultReceiver extends TLBaseObject {
        final CountDownLatch latch = new CountDownLatch(1);
        volatile TLMsg got;
        public ResultReceiver() { super("resultReceiver"); }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            got = msg;
            latch.countDown();
            return createMsg().setParam(RESULT, true);
        }
    }

    public static class ReloadProbe extends TLBaseModule {
        public ReloadProbe() { super(); }
        public ReloadProbe(String name, TLObjectFactory factory) { super(name, factory); }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            return createMsg().setParam(RESULT, true);
        }
        @Override public void putLog(String content, LogLevel level) { }
        @Override public void putLog(String content, LogLevel level, String tag) { }
    }

    public static class ReloadParent extends ReloadProbe {
        public ReloadParent() { super(); }
        public ReloadParent(String name, TLObjectFactory factory) { super(name, factory); }
        public Object makeChild(String childName) {
            return getModule(childName);
        }
    }

    // ==================== 用例 ====================
    static void testSetParamAndGetParam() {
        ProbeModule m = new ProbeModule("probeSetParam");
        HashMap<String, String> p = new HashMap<>();
        p.put("ifLog", "false");
        m.start(null, p);
        try {
            TLMsg ret = m.setParam(null, new TLMsg().setAction(MODULE_SETPARAM)
                    .setParam("n", Integer.valueOf(5))
                    .setParam("b", Boolean.TRUE)
                    .setParam("nil", null)
                    .setParam("s", "x"));
            check("setParam 接受非字符串值不抛 CCE",
                    ret != null && ret.parseBoolean(RESULT, false)
                            && "5".equals(m.params.get("n"))
                            && "true".equals(m.params.get("b"))
                            && "x".equals(m.params.get("s"))
                            && m.params.containsKey("nil") && m.params.get("nil") == null);
            TLMsg got = m.getParam(null, new TLMsg().setAction(MODULE_GETPARAM)
                    .setParam(MODULE_PARAMS, "n;b;s"));
            check("getParam 返回转换后的值",
                    "5".equals(got.getParam("n"))
                            && "true".equals(got.getParam("b"))
                            && "x".equals(got.getParam("s")));
        } catch (Throwable t) {
            check("setParam 非字符串值（异常：" + t + "）", false);
        }

        ProbeModule bare = new ProbeModule("probeNoParams");
        try {
            TLMsg got = bare.getParam(null, new TLMsg().setAction(MODULE_GETPARAM)
                    .setParam(MODULE_PARAMS, "missing"));
            TLMsg all = bare.getParam(null, new TLMsg().setAction(MODULE_GETPARAM));
            check("getParam params==null 不 NPE",
                    got != null && got.getParam("missing") == null && all != null);
        } catch (Throwable t) {
            check("getParam params==null（异常：" + t + "）", false);
        }
    }

    static void testAsyncPutMsgReuse() {
        AsyncSender sender = new AsyncSender();
        RecordingTarget target = new RecordingTarget(2);
        TLMsg msg = sender.createMsg().setAction("work").setParam("v", 1).setWaitFlag(false);
        try {
            sender.send(target, msg);
            check("异步发送后调用方 waitFlag 保持 false",
                    Boolean.FALSE.equals(msg.getWaitFlag()));
            msg.setParam("v", 2);
            sender.send(target, msg);
            boolean done = target.latch.await(3, TimeUnit.SECONDS);
            check("同一 msg 复用异步发送两次均送达", done && target.received.size() == 2);
            boolean flagsTrue = true;
            List<Object> values = new ArrayList<>();
            for (TLMsg r : target.received) {
                if (!Boolean.TRUE.equals(r.getWaitFlag())) flagsTrue = false;
                values.add(r.getParam("v"));
            }
            check("执行副本 waitFlag=true 且每次参数独立",
                    flagsTrue && values.contains(1) && values.contains(2));
        } catch (Throwable t) {
            check("异步复用发送（异常：" + t + "）", false);
        }

        // IFTASKRESULT 契约：结果仍回填到调用方原始 msg 的 TASKRESULT 系统参数
        RecordingTarget resultTarget = new RecordingTarget(1);
        TLMsg resultMsg = sender.createMsg().setAction("work").setParam("v", 7)
                .setWaitFlag(false).setSystemParam(IFTASKRESULT, true);
        try {
            sender.send(resultTarget, resultMsg);
            long end = System.currentTimeMillis() + 3000;
            while (resultMsg.getSystemParam(TASKRESULT) == null && System.currentTimeMillis() < end)
                Thread.sleep(10);
            Object taskResult = resultMsg.getSystemParam(TASKRESULT);
            check("IFTASKRESULT 回填调用方原始消息",
                    taskResult instanceof TLMsg
                            && ((TLMsg) taskResult).parseBoolean(RESULT, false)
                            && Integer.valueOf(7).equals(((TLMsg) taskResult).getParam("echo")));
        } catch (Throwable t) {
            check("IFTASKRESULT 回填（异常：" + t + "）", false);
        }
    }

    static void testTaskResultMsgString() {
        AsyncSender sender = new AsyncSender();
        RecordingTarget target = new RecordingTarget(1);
        ResultReceiver receiver = new ResultReceiver();
        TLMsg msg = sender.createMsg().setAction("work").setParam("v", 2)
                .setWaitFlag(false)
                .setSystemParam(TASKRESULTFOR, receiver)
                .setSystemParam(TASKRESULTMSG, "action=onResult;fixed=1");
        try {
            sender.send(target, msg);
            boolean done = receiver.latch.await(3, TimeUnit.SECONDS);
            TLMsg got = receiver.got;
            check("taskResultMsg 字符串配置不抛 CCE 并投递",
                    done && got != null
                            && "onResult".equals(got.getAction())
                            && "1".equals(got.getParam("fixed"))
                            && "2".equals(String.valueOf(got.getParam("echo"))));
        } catch (Throwable t) {
            check("taskResultMsg 字符串配置（异常：" + t + "）", false);
        }
    }

    static void testConfigParseReset() throws Exception {
        File dir = Files.createTempDirectory("cfgReset1214").toFile();
        File cfg = new File(dir, "test_config.xml");
        String xml1 = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<moduleConfig>"
                + "<params><a value=\"1\"/></params>"
                + "<initMsg><msg action=\"ping\"/></initMsg>"
                + "<startMsg><msg action=\"go\"/></startMsg>"
                + "<msgTable><msgid name=\"m1\"><msg action=\"x\"/></msgid></msgTable>"
                + "</moduleConfig>";
        Files.write(cfg.toPath(), xml1.getBytes(StandardCharsets.UTF_8));
        TLModuleConfig config = new TLModuleConfig(cfg.getAbsolutePath(), dir.getAbsolutePath());
        config.parse(cfg.getAbsolutePath());
        config.parse(cfg.getAbsolutePath());
        check("重复 parse initMsg 不累积",
                config.getInitMsg() != null && config.getInitMsg().size() == 1);
        check("重复 parse startMsg 不累积",
                config.getStartMsgTable() != null && config.getStartMsgTable().size() == 1);
        String xml2 = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<moduleConfig>"
                + "<params><b value=\"2\"/></params>"
                + "<initMsg><msg action=\"pong\"/></initMsg>"
                + "</moduleConfig>";
        Files.write(cfg.toPath(), xml2.getBytes(StandardCharsets.UTF_8));
        config.parse(cfg.getAbsolutePath());
        check("重解析清除已删除参数", config.getParams() != null
                && config.getParams().get("a") == null && "2".equals(config.getParams().get("b")));
        check("重解析替换 initMsg 内容",
                config.getInitMsg() != null && config.getInitMsg().size() == 1
                        && "pong".equals(config.getInitMsg().get(0).getAction()));
        check("重解析清除旧开始消息", config.getStartMsgTable() == null
                || config.getStartMsgTable().isEmpty());
        check("重解析清除旧 msgTable", config.getMsgTable() == null
                || config.getMsgTable().isEmpty());
    }

    static void testJoinPath() {
        check("joinPath 补齐分隔符",
                ("conf" + File.separator + "app.xml").equals(
                        TLObjectFactory.joinPath("conf", "app.xml")));
        check("joinPath base 为空不拼 null",
                "conf".equals(TLObjectFactory.joinPath(null, "conf")));
        check("joinPath 已有分隔符不重复",
                "conf/app.xml".equals(TLObjectFactory.joinPath("conf/", "app.xml")));
        check("joinPath 绝对路径直接返回",
                "/abs/app.xml".equals(TLObjectFactory.joinPath("conf", "/abs/app.xml")));
        check("getConfigRealPath 相对目录不拼 null",
                "conf".equals(TLObjectFactory.getConfigRealPath("conf", "/cp/", null)));
        check("getConfigRealPath 相对目录配 configDir",
                ("/base" + File.separator + "conf").equals(
                        TLObjectFactory.getConfigRealPath("conf", "/cp/", "/base")));
        check("CLASSPATH 前缀保留 classPath（不被当成绝对路径丢弃）",
                "/cp/conf/demo/aiagent/".equals(
                        TLObjectFactory.getConfigRealPath("CLASSPATH/conf/demo/aiagent/", "/cp/", null)));
        check("CLASSPATH 前缀 classPath 无尾斜杠也正确拼接",
                "/cp/conf/tlobject/x_config.xml".equals(
                        TLObjectFactory.getConfigRealPath("CLASSPATH/conf/tlobject/x_config.xml", "/cp", null)));
    }

    static void testReloadFamilyName() throws Exception {
        File dir = Files.createTempDirectory("reloadFamily1214").toFile();
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<moduleConfig>\n"
                + "  <params><ifLog value=\"false\"/><autoConfig value=\"false\"/></params>\n"
                + "  <commonParams><ifLog value=\"false\"/><autoConfig value=\"false\"/></commonParams>\n"
                + "  <modules>\n"
                + "    <module name=\"reloadTarget\" classfile=\"cn.tianlong.tlobject.base.TLAudit1214BaseSelfTest$ReloadProbe\"/>\n"
                + "    <module name=\"reloadParent\" classfile=\"cn.tianlong.tlobject.base.TLAudit1214BaseSelfTest$ReloadParent\"/>\n"
                + "    <module name=\"nestedChild\" classfile=\"cn.tianlong.tlobject.base.TLAudit1214BaseSelfTest$ReloadProbe\"/>\n"
                + "  </modules>\n"
                + "</moduleConfig>\n";
        Files.write(new File(dir, "moduleFactory_config.xml").toPath(),
                xml.getBytes(StandardCharsets.UTF_8));
        TLObjectFactory factory = TLObjectFactory.getInstance(dir.getAbsolutePath(), "moduleFactory_config.xml");
        factory.startFactory(null, null);
        factory.boot();
        try {
            TLMsg got = factory.getMsg(null, new TLMsg().setAction("getModule")
                    .setDestination("moduleFactory").setParam("moduleName", "reloadTarget"));
            TLBaseModule oldMod = (TLBaseModule) got.getParam("instance");
            check("重载前顶层模块 familyName 正确",
                    oldMod != null && "reloadTarget".equals(oldMod.getFamilyName()));
            factory.getMsg(null, new TLMsg().setAction("reloadModule")
                    .setParam("moduleName", "reloadTarget"));
            TLMsg after = factory.getMsg(null, new TLMsg().setAction("getModuleInFactory")
                    .setParam("moduleName", "reloadTarget"));
            TLBaseModule newMod = (TLBaseModule) after.getParam("instance");
            check("重载后顶层模块 familyName 不重复",
                    newMod != null && newMod != oldMod
                            && "reloadTarget".equals(newMod.getFamilyName()));

            TLMsg pGot = factory.getMsg(null, new TLMsg().setAction("getModule")
                    .setDestination("moduleFactory").setParam("moduleName", "reloadParent"));
            ReloadParent parent = (ReloadParent) pGot.getParam("instance");
            Object child = parent == null ? null : parent.makeChild("nestedChild");
            check("嵌套模块创建带父前缀 familyName",
                    child instanceof TLBaseModule
                            && "reloadParent:nestedChild".equals(((TLBaseModule) child).getFamilyName()));
            factory.getMsg(null, new TLMsg().setAction("reloadModule")
                    .setParam("moduleName", "nestedChild"));
            TLMsg nestedAfter = factory.getMsg(null, new TLMsg().setAction("getModuleInFactory")
                    .setParam("moduleName", "nestedChild"));
            TLBaseModule newChild = (TLBaseModule) nestedAfter.getParam("instance");
            check("重载后嵌套模块保留原 familyName（不再 :child:child）",
                    newChild != null && newChild != child
                            && "reloadParent:nestedChild".equals(newChild.getFamilyName()));
        } catch (Throwable t) {
            t.printStackTrace();
            check("reload familyName 用例异常: " + t, false);
        } finally {
            try { factory.destroyModule(); } catch (Throwable ignored) { }
        }
    }

    static void testFactoryPutLogNullTag() {
        try {
            TLObjectFactory factory = new TLObjectFactory("logTagTest", (String) null);
            factory.putLog("probe", LogLevel.DEBUG, null);
            check("TLObjectFactory.putLog tag=null 不 NPE", true);
        } catch (Throwable t) {
            check("TLObjectFactory.putLog tag=null 不 NPE（异常：" + t + "）", false);
        }
    }

    static void check(String desc, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("[PASS] " + desc);
        } else {
            failed++;
            System.out.println("[FAIL] " + desc);
        }
    }
}
