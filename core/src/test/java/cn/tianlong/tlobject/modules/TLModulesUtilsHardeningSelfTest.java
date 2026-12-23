package cn.tianlong.tlobject.modules;

import cn.tianlong.tlobject.base.*;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;

/**
 * modules / utils 加固回归自测（runnable main，无 JUnit——仓库惯例）。
 *
 * <p>覆盖 2026-12-13「消息对象核心模块分析1213」核实的修复项（编号对应分析报告）：
 * #1 消息系统参数透传（字符串 taskTimeout 的 ThreadTask 用例在 base 自测里）、
 * #2 二进制包头校验、#3 认证强转、#4 配置监控、#4b 死钩子清理、#5 框架动作委托、
 * #6 队列 worker、#7 校验空指针、#8/9/10 断点原子写与编码、#11 池计数、#12 广播登记、
 * #13 日志钩子返回、#13b 策略环/空值、#15 HTML/MD 路径与转义、#17 数值溢出/类型、
 * #19 空指针点、#20 工具方法、#22 XML 备份/CDATA。</p>
 *
 * <p>失败以退出码 1 结束。</p>
 */
public class TLModulesUtilsHardeningSelfTest implements TLParamString {
    private static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        testMsgSystemArgsList();
        testDecodeMsgBufBounds();
        testValidationNullSafety();
        testValidationRegex();
        testUnknownValidatorFailsClosed();
        testAuthSameAsCycle();
        testAuthPolicyNullValue();
        testBroadcastStringReceiverFallback();
        testLogHooksDoNotOverrideReturn();
        testMsgToStrCycleGuard();
        testWebsocketJsonRoutingFields();
        testDateUtilsOverflowAndFailures();
        testSessionDataExpireOverflow();
        testToTreeTypeAndCycle();
        testListMapToArrayData();
        testListMapDataByOrderNumeric();
        testJsonDoubleToIntNumber();
        testMapUtilsNumber();
        testXmlRemoveNoBackupWithoutMatch();
        testXmlCdataPreserved();
        testPoolRemoveUserDecrements();
        testMonitorNullSetting();
        testMonitorConfigFileTime();
        testThreadPoolReinitClosesOldPool();
        testBlockingQueueOwnThreads();
        testTaskConsoleInitWithoutModule();
        testMsgBusFrameworkActions();
        testSessionDataFrameworkActions();
        testCheckpointUtf8AndAtomic();
        testFlowAnalyzerHtmlMdPaths();

        System.out.println("\n==== TLModulesUtilsHardeningSelfTest: passed=" + passed + ", failed=" + failed + " ====");
        if (failed > 0)
            System.exit(1);
    }

    // ==================== 测试辅助（只为触达 base 包 protected 字段） ====================

    public static class QBroadcast extends TLMsgBroadCast {
        public QBroadcast(String name) {
            super(name);
        }

        Object localModule(String name) {
            return modules.get(name);
        }
    }

    public static class QSessionData extends TLSessionData {
        public QSessionData(String name) {
            super(name);
        }

        void initWith(Map<String, String> p) {
            params = new HashMap<>(p);
            initProperty();
        }
    }

    public static class QCkpt extends TLCheckpointModule {
        public QCkpt(String name) {
            super(name);
        }

        QCkpt initWithDir(String dir) {
            params = new HashMap<>();
            params.put(CHECKPOINT_P_DIR, dir);
            return this;
        }
    }

    public static class QFlow extends TLMsgFlowAnalyzer {
        public QFlow(String name) {
            super(name);
        }

        QFlow initWithDir(String dir) {
            params = new HashMap<>();
            params.put(CHECKPOINT_P_DIR, dir);
            return this;
        }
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

    // ==================== 用例 ====================

    /** #1：taskTimeout/exceptionMsg/exceptionhandler 被识别为系统参数，且无重复项。 */
    private static void testMsgSystemArgsList() {
        List<String> list = cn.tianlong.tlobject.utils.TLMsgUtils.msgSystemArgs;
        check("msgSystemArgs 含 taskTimeout", list.contains(TASKTIMEOUT));
        check("msgSystemArgs 含 exceptionMsg/exceptionhandler",
                list.contains(EXCEPTIONMSG) && list.contains(EXCEPTIONHANDLER));
        int delayCount = 0;
        for (String k : list)
            if (TASKDELAYTIME.equals(k)) delayCount++;
        check("msgSystemArgs 无重复 taskDelayTime", delayCount == 1);
    }

    /** #2：二进制包头校验（超长/负长度均拒绝，合法包可解）。 */
    private static void testDecodeMsgBufBounds() {
        byte[] ok = buildPacket(3, new byte[]{1, 2, 3});
        Map<String, Object> decoded = cn.tianlong.tlobject.utils.TLMsgUtils.deCodeMsgBuf(ok);
        check("合法二进制包可解析",
                decoded != null && ((byte[]) decoded.get(WEBSOCKET_P_CONTENT)).length == 3);

        byte[] over = buildPacket(100, new byte[]{1, 2, 3});
        check("超长声明被拒绝", cn.tianlong.tlobject.utils.TLMsgUtils.deCodeMsgBuf(over) == null);

        byte[] negative = buildPacket(-1, new byte[]{1, 2, 3});
        check("负长度被拒绝", cn.tianlong.tlobject.utils.TLMsgUtils.deCodeMsgBuf(negative) == null);
    }

    private static byte[] buildPacket(int dataLength, byte[] tail) {
        byte[] buf = new byte[14 + tail.length];
        buf[0] = 1;
        buf[1] = 2;
        byte[] len = cn.tianlong.tlobject.utils.TLMsgUtils.intToByteArray(dataLength);
        System.arraycopy(len, 0, buf, 6, 4);
        System.arraycopy(tail, 0, buf, 14, tail.length);
        return buf;
    }

    /** #7：validate 对空 args / 空 paramsTable 不再 NPE。 */
    private static void testValidationNullSafety() {
        TLParamValidation v = new TLParamValidation("valNull");
        try {
            TLMsg r1 = v.validate(v, v.createMsg());
            TLMsg m = v.createMsg().setParam("a", "1");
            TLMsg r2 = v.validate(v, m);
            check("validate 空 args/空 paramsTable 不 NPE", r1 == null && r2 == null);
        } catch (Throwable t) {
            check("validate 空 args/空 paramsTable 不 NPE（异常：" + t + "）", false);
        }
    }

    /** #14/#24b：整数接受 0、闰日格式修复、小数点转义。 */
    private static void testValidationRegex() {
        check("V_INTEGER 接受 0", TLParamValidation.validate_Integer("0"));
        check("V_INTEGER 仍拒绝非数字", !TLParamValidation.validate_Integer("abc"));
        check("V_DATE 接受合法闰日", TLParamValidation.validate_Date("2024-02-29 10:00:00"));
        check("V_DATE 拒绝非闰年 2-29", !TLParamValidation.validate_Date("2023-02-29 10:00:00"));
        check("V_POSTTIVE_FLOAT 小数点已转义",
                !TLParamValidation.validate_Posttive_float("12a34"));
    }

    /** #14：未知校验器名按失败处理（fail-closed）而非静默通过。 */
    private static void testUnknownValidatorFailsClosed() {
        TLParamValidation v = new TLParamValidation("valUnknown");
        ArrayList<TLMsg> rules = new ArrayList<>();
        ArrayList<String> validations = new ArrayList<>();
        validations.add("NoSuchValidator");
        rules.add(new TLMsg().setParam("validations", validations));
        HashMap<String, String> result = v.validateParam("p", "x", rules);
        check("未知校验器 fail-closed",
                result != null && "NoSuchValidator".equals(result.get("method")));
    }

    /** #13b：sameAs 策略环检测（不再栈溢出）。 */
    @SuppressWarnings("unchecked")
    private static void testAuthSameAsCycle() {
        TLAuthModule auth = new TLAuthModule("authCycle");
        auth.policies = new ConcurrentHashMap<>();
        HashMap<String, String> pa = new HashMap<>();
        pa.put("sameAs", "B");
        HashMap<String, String> pb = new HashMap<>();
        pb.put("sameAs", "A");
        auth.policies.put("A", pa);
        auth.policies.put("B", pb);
        try {
            auth.makePolicy();
            HashMap<String, Object> compiledA = auth.policiesSet.get("A");
            String[] r = auth.checkPolicy(compiledA, new TLMsg());
            check("sameAs 环检测返回拒绝而非栈溢出",
                    r != null && "policy".equals(r[0]) && "sameAs cycle".equals(r[1]));
        } catch (Throwable t) {
            check("sameAs 环检测（异常：" + t + "）", false);
        }
    }

    /** #13b：策略值为 null 时 policyToSet 不再 trim NPE。 */
    private static void testAuthPolicyNullValue() {
        TLAuthModule auth = new TLAuthModule("authNullPolicy");
        auth.policies = new ConcurrentHashMap<>();
        HashMap<String, String> p = new HashMap<>();
        p.put("role", null);
        p.put("user", "u1");
        auth.policies.put("N", p);
        try {
            auth.makePolicy();
            check("策略 null 值被跳过", auth.policiesSet.get("N") != null);
        } catch (Throwable t) {
            check("策略 null 值被跳过（异常：" + t + "）", false);
        }
    }

    /** #12：字符串 receiver 解析不到模块时回退 fromWho（保留别名语义）。 */
    private static void testBroadcastStringReceiverFallback() {
        QBroadcast bc = new QBroadcast("bcTest");
        TLMsg m = bc.createMsg()
                .setParam(MSGBROADCAST_P_MESSAGETYPE, "T")
                .setParam(MSGBROADCAST_P_RECEIVER, "aliasX")
                .setParam(MSGBROADCAST_P_RECEIVEACTION, "foo");
        TLMsg r = bc.registReceiver(bc, m);
        check("广播别名回退 fromWho", bc.localModule("aliasX") == bc);
        check("广播登记返回成功", r != null && r.parseBoolean(RESULT, false));
    }

    /** #13：日志钩子返回 null，不覆盖被拦截动作的真实返回。 */
    private static void testLogHooksDoNotOverrideReturn() {
        TLMsgLog log = new TLMsgLog("logTest");
        TLMsg startResult = log.startLog(log, log.createMsg());
        TLMsg transferResult = log.transferLog(log, log.createMsg());   // 无 DOWITHMSG
        check("startLog 返回 null（不覆盖）", startResult == null);
        check("transferLog 缺 DOWITHMSG 返回 null 不 NPE", transferResult == null);
    }

    /** #10：msgToStr 对互引消息不再无限递归。 */
    private static void testMsgToStrCycleGuard() {
        TLMsg a = new TLMsg().setAction("a");
        TLMsg b = new TLMsg().setAction("b");
        a.setParam("b", b);
        b.setParam("a", a);
        try {
            String s = cn.tianlong.tlobject.utils.TLMsgUtils.msgToStr(a);
            check("msgToStr 互引返回循环标记", s != null && s.contains("循环引用"));
        } catch (Throwable t) {
            check("msgToStr 互引（异常：" + t + "）", false);
        }
    }

    /** #23：websocketJsonStrToMsg 不把路由字段混进 args。 */
    private static void testWebsocketJsonRoutingFields() {
        TLMsg m = cn.tianlong.tlobject.utils.TLMsgUtils.websocketJsonStrToMsg(
                "{\"action\":\"act\",\"destination\":\"dest\",\"p1\":\"v1\"}");
        check("websocket 路由字段已提取",
                m != null && "act".equals(m.getAction()) && "dest".equals(m.getDestination()));
        check("websocket 路由字段不进 args",
                m != null && m.getParam("action") == null && m.getParam("destination") == null
                        && "v1".equals(m.getParam("p1")));
    }

    /** #17/#21：compareDate 溢出、日期工具失败返回显式值。 */
    private static void testDateUtilsOverflowAndFailures() {
        java.util.Date now = new java.util.Date();
        java.util.Date earlier = new java.util.Date(now.getTime() - 1000);
        boolean r = cn.tianlong.tlobject.utils.TLDateUtils.compareDate(
                now, earlier, Integer.MAX_VALUE);
        check("compareDate second*1000 不溢出", !r);
        check("dateToWeek 解析失败返回 -1",
                cn.tianlong.tlobject.utils.TLDateUtils.dateToWeek("bad", "yyyy-MM-dd") == -1);
        check("getIntervalDayStr 解析失败返回 null",
                cn.tianlong.tlobject.utils.TLDateUtils.getIntervalDayStr(
                        "bad", 1, "yyyy-MM-dd") == null);
    }

    /** #17：expire 分钟数用 long 运算不溢出。 */
    private static void testSessionDataExpireOverflow() {
        QSessionData sd = new QSessionData("sdExpire");
        HashMap<String, String> params = new HashMap<>();
        params.put("expire", "1000000");   // 约 1.9 年：int 乘法必溢出
        sd.initWith(params);
        check("TLSessionData expire long 运算",
                sd.expire != null && sd.expire == 1000000L * 60000L);
    }

    /** #20：toTree 数字化 id 比较 + 自引用不栈溢出。 */
    @SuppressWarnings("unchecked")
    private static void testToTreeTypeAndCycle() {
        List<Map> list = new ArrayList<>();
        Map<String, Object> root = new HashMap<>();
        root.put("id", 1);
        root.put("pid", 0);
        Map<String, Object> child = new HashMap<>();
        child.put("id", 2);
        child.put("pid", 1);
        list.add(root);
        list.add(child);
        List<Map> tree = cn.tianlong.tlobject.utils.TLDataUtils.toTree(list, 0L);
        boolean ok = tree.size() == 1 && tree.get(0) == root
                && root.get("child") instanceof List && ((List) root.get("child")).size() == 1;
        check("toTree Integer/Long id 兼容", ok);

        List<Map> self = new ArrayList<>();
        Map<String, Object> node = new HashMap<>();
        node.put("id", 1);
        node.put("pid", 1);
        self.add(node);
        try {
            cn.tianlong.tlobject.utils.TLDataUtils.toTree(self, 1L);
            check("toTree 自引用不栈溢出", true);
        } catch (Throwable t) {
            check("toTree 自引用不栈溢出（异常：" + t + "）", false);
        }
    }

    /** #20：ListMapToArrayData 空列表与异构行。 */
    private static void testListMapToArrayData() {
        Object[][] empty = cn.tianlong.tlobject.utils.TLDataUtils.ListMapToArrayData(new ArrayList<>());
        check("空列表返回 0x0", empty.length == 0);
        List<Map> rows = new ArrayList<>();
        Map<String, Object> r1 = new HashMap<>();
        r1.put("a", 1);
        Map<String, Object> r2 = new HashMap<>();
        r2.put("b", 2);
        r2.put("a", 3);
        rows.add(r1);
        rows.add(r2);
        Object[][] arr = cn.tianlong.tlobject.utils.TLDataUtils.ListMapToArrayData(rows);
        check("异构行按键并集对齐", arr.length == 2 && arr[0].length == 2 && arr[1].length == 2);
    }

    /** #20：listMapDataByOrder 数值序（非字典序）。 */
    private static void testListMapDataByOrderNumeric() {
        ArrayList<Object> data = new ArrayList<>();
        data.add(new HashMap<>(Map.of("k", "10")));
        data.add(new HashMap<>(Map.of("k", "2")));
        data.add(new HashMap<>(Map.of("k", "30")));
        List ordered = cn.tianlong.tlobject.utils.TLDataUtils.listMapDataByOrder(data, "k");
        check("数值键按数值序", ordered.size() == 3
                && "2".equals(((Map) ordered.get(0)).get("k"))
                && "10".equals(((Map) ordered.get(1)).get("k")));
    }

    /** #17：jsonDoubleToInt 非 Double 值不 CCE。 */
    private static void testJsonDoubleToIntNumber() {
        Map<String, Object> map = new HashMap<>();
        map.put("k", 5);   // Integer
        try {
            cn.tianlong.tlobject.utils.TLDataUtils.jsonDoubleToInt(map, "k");
            check("jsonDoubleToInt Integer 不 CCE", Integer.valueOf(5).equals(map.get("k")));
        } catch (Throwable t) {
            check("jsonDoubleToInt Integer 不 CCE（异常：" + t + "）", false);
        }
        List<Object> list = new ArrayList<>();
        Map<Object, Object> row = new HashMap<>();
        row.put("n", 7);
        list.add(row);
        try {
            cn.tianlong.tlobject.utils.TLDataUtils.jsonDoubleToInt(list, "n");
            check("jsonDoubleToInt List 重载 Integer 不 CCE", Integer.valueOf(7).equals(row.get("n")));
        } catch (Throwable t) {
            check("jsonDoubleToInt List 重载（异常：" + t + "）", false);
        }
    }

    /** #17：TLMapUtils 数值按 Number 转换。 */
    private static void testMapUtilsNumber() {
        Map<String, Object> map = new HashMap<>();
        map.put("i", 5);
        map.put("d", 5.5);
        check("getLongValue 接受 Integer",
                Long.valueOf(5L).equals(cn.tianlong.tlobject.utils.TLMapUtils.getLongValue(map, "i", -1L)));
        check("getDoubleValue 接受 Double",
                Double.valueOf(5.5).equals(cn.tianlong.tlobject.utils.TLMapUtils.getDoubleValue(map, "d", -1.0)));
    }

    /** #22：没匹配到元素时不产生备份文件。 */
    private static void testXmlRemoveNoBackupWithoutMatch() throws Exception {
        File dir = Files.createTempDirectory("tlbh_xmlnow").toFile();
        File xml = new File(dir, "cfg.xml");
        Files.write(xml.toPath(), ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<moduleConfig><modules>"
                + "<module name=\"m1\" classfile=\"X\"/>"
                + "</modules></moduleConfig>").getBytes(StandardCharsets.UTF_8));
        String before = new String(Files.readAllBytes(xml.toPath()), StandardCharsets.UTF_8);
        int backupBefore = countBackups(dir);

        cn.tianlong.tlobject.utils.TLXmlConfigWriter.removeElement(
                xml.getAbsolutePath(), "modules", "module", "notExist");

        String after = new String(Files.readAllBytes(xml.toPath()), StandardCharsets.UTF_8);
        check("未匹配时不产生备份", countBackups(dir) == backupBefore);
        check("未匹配时文件不变", before.equals(after));

        // 真正删除时才备份
        cn.tianlong.tlobject.utils.TLXmlConfigWriter.removeElement(
                xml.getAbsolutePath(), "modules", "module", "m1");
        check("实际删除时产生备份", countBackups(dir) == backupBefore + 1);
    }

    private static int countBackups(File dir) {
        int count = 0;
        File[] files = dir.listFiles();
        if (files != null)
            for (File f : files)
                if (f.getName().contains("_backup_")) count++;
        return count;
    }

    /** #22：序列化保留 CDATA。 */
    private static void testXmlCdataPreserved() throws Exception {
        File dir = Files.createTempDirectory("tlbh_cdata").toFile();
        File xml = new File(dir, "cfg.xml");
        Files.write(xml.toPath(), ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<moduleConfig><data><![CDATA[x < y]]></data>"
                + "<modules></modules></moduleConfig>").getBytes(StandardCharsets.UTF_8));
        Map<String, String> attrs = new HashMap<>();
        attrs.put("classfile", "Y");
        cn.tianlong.tlobject.utils.TLXmlConfigWriter.addOrReplaceElement(
                xml.getAbsolutePath(), "modules", "module", "m2", attrs);
        String content = new String(Files.readAllBytes(xml.toPath()), StandardCharsets.UTF_8);
        check("CDATA 内容保留", content.contains("x < y"));
    }

    /** #11：removeUser 回减持有计数。 */
    private static void testPoolRemoveUserDecrements() {
        TLReUsedModulePool pool = new TLReUsedModulePool("poolTest");
        pool.useingModules.put("u1", new Object());
        pool.nowUseingModulesSize.set(1);
        boolean removed = pool.removeUser("u1");
        check("removeUser 回减计数", removed && pool.nowUseingModulesSize.get() == 0);
        check("removeUser 未知用户返回 false", !pool.removeUser("u1"));
    }

    /** #19：TLModuleMonitor 未配置 moduleSetting 不 NPE。 */
    private static void testMonitorNullSetting() {
        TLModuleMonitor mon = new TLModuleMonitor("monTest");
        mon.moduleSetting = null;
        mon.defaultMonitorMsg = "dflt";
        try {
            check("moduleSetting 为 null 用默认消息",
                    "dflt".equals(mon.getDoMsg("m", "doEndMsgid")));
        } catch (Throwable t) {
            check("moduleSetting 为 null（异常：" + t + "）", false);
        }
    }

    /** #4：配置文件 mtime 现在走文件系统（getResource 恒 null 的死监控）。 */
    private static void testMonitorConfigFileTime() throws Exception {
        TLMonitorConfigModule mc = new TLMonitorConfigModule("mcfgTest");
        File f = Files.createTempFile("tlbh_mtime", ".xml").toFile();
        Long t = mc.checkFileTime(f.getAbsolutePath(), 0L);
        check("文件系统配置 mtime 可读", t != null && t > 0);
        Long missing = mc.checkFileTime(f.getAbsolutePath() + ".missing", 0L);
        check("不存在的配置返回 0", missing != null && missing == 0L);
    }

    /** #18：TLThreadPool 重复 init 先关闭旧池。 */
    private static void testThreadPoolReinitClosesOldPool() {
        TLThreadPool pool = new TLThreadPool("tpTest");
        pool.init();
        ExecutorService first = pool.threadPool;
        pool.init();
        ExecutorService second = pool.threadPool;
        check("重复 init 关闭旧线程池",
                first != second && first.isShutdown() && !second.isShutdown());
        second.shutdownNow();
    }

    /** #6/#18：默认不再占用共享线程池，用自有 daemon 线程；destroy 可收口。 */
    private static void testBlockingQueueOwnThreads() {
        TLMsgBlockingQueue q = new TLMsgBlockingQueue("qTest");
        q.taskNumbs = 3;
        q.init();
        boolean allDaemon = true;
        for (Thread t : q.workers)
            if (!t.isDaemon()) allDaemon = false;
        check("队列默认用自有 daemon 线程", q.workers.size() == 3 && allDaemon);
        q.destroy(q, q.createMsg());
        long end = System.currentTimeMillis() + 3000;
        while (!q.workers.isEmpty() && System.currentTimeMillis() < end) {
            try { Thread.sleep(20); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        check("destroy 收口全部 worker", q.workers.isEmpty());
    }

    /** #19：msgTaskModule 未配置时 init 不再 putMsg(null) NPE。 */
    private static void testTaskConsoleInitWithoutModule() {
        TLMsgTaskConsole console = new TLMsgTaskConsole("tcTest");
        try {
            TLBaseModule r = console.init();
            check("TaskConsole 未配置模块 init 不 NPE", r != null);
        } catch (Throwable t) {
            check("TaskConsole 未配置模块 init（异常：" + t + "）", false);
        }
    }

    /** #5：TLMsgBus 框架动作委托基类（destroy 生效）。 */
    private static void testMsgBusFrameworkActions() {
        TLMsgBus bus = new TLMsgBus("busTest");
        TLMsg r = bus.getMsg(bus, new TLMsg().setAction(MODULE_DESTROY));
        check("总线 destroy 框架动作生效",
                r != null && r.getParam("destroy") != null);
    }

    /** #5：TLBaseSessionData 框架动作委托基类。 */
    private static void testSessionDataFrameworkActions() {
        TLSessionData sd = new TLSessionData("sdActions");
        TLMsg r = sd.getMsg(sd, new TLMsg().setAction(MODULE_DESTROY));
        check("会话数据 destroy 框架动作生效",
                r != null && r.getParam("destroy") != null);
    }

    /** #8/#9/#10：断点文件 UTF-8 + 原子写（无临时文件残留）+ 历史可读。 */
    private static void testCheckpointUtf8AndAtomic() throws Exception {
        File dir = Files.createTempDirectory("tlbh_ckpt").toFile();
        QCkpt cp = new QCkpt("cpTest");
        cp.initWithDir(dir.getAbsolutePath() + File.separator);
        cp.init();

        TLMsg original = new TLMsg().setAction("动作").setParam("text", "中文测试");
        TLMsg hook = cp.createMsg().setPrevious("modA")
                .setParam(CHECKPOINT_P_IFHISTORY, "true")
                .setSystemParam(DOWITHMSG, original);
        cp.saveCheckpoint(cp, hook);

        File moduleDir = new File(dir, "modA");
        File[] saved = moduleDir.isDirectory()
                ? moduleDir.listFiles((d, n) -> n.endsWith(".json")) : null;
        File ckpt = saved != null && saved.length == 1 ? saved[0] : null;
        String ckptText = ckpt == null ? ""
                : new String(Files.readAllBytes(ckpt.toPath()), StandardCharsets.UTF_8);
        check("断点文件 UTF-8 可读", ckpt != null && ckptText.contains("中文测试"));

        File history = new File(dir, "modA.history.jsonl");
        String histText = history.isFile()
                ? new String(Files.readAllBytes(history.toPath()), StandardCharsets.UTF_8) : "";
        check("历史文件 UTF-8 可读", histText.contains("中文测试"));

        int tmpLeft = 0;
        for (File scanDir : new File[]{dir, moduleDir}) {
            File[] files = scanDir.isDirectory() ? scanDir.listFiles() : null;
            if (files != null)
                for (File f : files)
                    if (f.getName().endsWith(".tmp")) tmpLeft++;
        }
        check("原子写无 .tmp 残留", tmpLeft == 0);

        // 无 nextMsg → 删除断点文件
        TLMsg hook2 = cp.createMsg().setPrevious("modA").setSystemParam(DOWITHMSG, original);
        cp.clearAndForward(cp, hook2);
        check("clearAndForward 删除断点文件", ckpt != null && !ckpt.exists());
    }

    /** #15：指定 filePath 时 HTML 不再被同名 MD 覆盖；title 已转义。 */
    private static void testFlowAnalyzerHtmlMdPaths() throws Exception {
        File dir = Files.createTempDirectory("tlbh_flow").toFile();
        String dirPath = dir.getAbsolutePath() + File.separator;
        String record = "{\"seq\":1,\"time\":\"2026-12-13 10:00:00.000\","
                + "\"module\":\"m2\",\"previous\":\"m1\",\"action\":\"x\","
                + "\"msg\":{\"action\":\"x\"}}\n";
        Files.write(new File(dir, "m2.history.jsonl").toPath(),
                record.getBytes(StandardCharsets.UTF_8));

        QFlow analyzer = new QFlow("flowTest").initWithDir(dirPath);
        analyzer.init();

        File html = new File(dir, "report.html");
        TLMsg msg = analyzer.createMsg()
                .setParam(FLOW_P_FILEPATH, html.getAbsolutePath())
                .setParam("title", "<b>x</b>");
        TLMsg r = analyzer.analyzeAndSaveHtml(analyzer, msg);
        check("analyzeAndSaveHtml 返回成功", r != null && r.parseBoolean(RESULT, false));

        String htmlText = html.isFile()
                ? new String(Files.readAllBytes(html.toPath()), StandardCharsets.UTF_8) : "";
        check("HTML 未被 MD 覆盖", htmlText.contains("<!DOCTYPE html>"));
        check("title 已转义", htmlText.contains("&lt;b&gt;x&lt;/b&gt;"));
        check("MD 用独立文件", new File(dir, "report.md").isFile());
    }
}
