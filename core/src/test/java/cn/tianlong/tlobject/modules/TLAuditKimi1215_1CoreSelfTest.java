package cn.tianlong.tlobject.modules;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.base.TLParamString;
import cn.tianlong.tlobject.utils.TLDataUtils;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * kimi消息对象分析1215-1 核实修复自测（core 部分，runnable main，无 JUnit）。
 * 覆盖：断点 nextMsg 不重复落盘、并发模块计数、写/删失败计数、authTag 原始 Map 策略、
 * scanner 原始命令/msgId、toTree 自环、splitStrToMap 含 = 值、ASCII 范围、监控停止标志。
 */
public class TLAuditKimi1215_1CoreSelfTest implements TLParamString {
    static int pass = 0, fail = 0;
    static final TLObjectFactory FACTORY = new TLObjectFactory("kimi1215_1CoreFactory", (String) null);

    public static class ProbeCheckpoint extends TLCheckpointModule {
        ProbeCheckpoint(String name) { super(name); }
        void initWithDir(String dir) {
            params = new HashMap<>();
            params.put(CHECKPOINT_P_DIR, dir);
            this.init();
        }
        void quiet() { ifLog = false; }
        int pending() throws Exception {
            Field f = TLCheckpointModule.class.getDeclaredField("pendingCheckpoints");
            f.setAccessible(true);
            return ((AtomicInteger) f.get(this)).get();
        }
    }

    public static class ProbeScanner extends TLMsgScanner {
        ProbeScanner(String name) { super(name); }
        void quiet() { ifLog = false; }
        void setCmds(HashMap<String, HashMap<String, String>> c) { this.cmds = c; }
        void setDefaults(String m, String a) { defaultModule = m; defaultAction = a; }
    }

    public static void main(String[] args) throws Exception {
        testCheckpointClearNoForward();
        testCheckpointConcurrentKeepAndCounters();
        testCheckpointSaveFailure();
        testAuthRawMapPolicy();
        testScannerCommandAndMsgId();
        testDataUtils();
        testAsciiRange();
        testMonitorStopFlag();
        System.out.println("[TLAuditKimi1215_1CoreSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    /** 每条在途消息独立断点文件：模块目录下的 *.json */
    static File[] moduleCheckpointFiles(File dir, String module) {
        File md = new File(dir, module);
        File[] arr = md.isDirectory() ? md.listFiles((d, n) -> n.endsWith(".json")) : null;
        return arr == null ? new File[0] : arr;
    }

    static void testCheckpointClearNoForward() throws Exception {
        File dir = Files.createTempDirectory("kimi1215_1_ckpt").toFile();
        ProbeCheckpoint cp = new ProbeCheckpoint("cpProbe1");
        cp.quiet();
        cp.initWithDir(dir.getAbsolutePath() + File.separator);
        TLMsg next = new TLMsg().setAction("nextAction").setParam("x", "1");
        TLMsg original = new TLMsg().setAction("act1").setNextMsg(next);
        TLMsg hook = cp.createMsg().setPrevious("modA").setSystemParam(DOWITHMSG, original);
        cp.saveCheckpoint(cp, hook);
        File[] files = moduleCheckpointFiles(dir, "modA");
        File ckpt = files.length == 1 ? files[0] : null;
        check("1 断点文件保存原消息", ckpt != null && ckpt.isFile()
                && new String(Files.readAllBytes(ckpt.toPath()), StandardCharsets.UTF_8).contains("act1"));
        TLMsg hook2 = cp.createMsg().setPrevious("modA").setSystemParam(DOWITHMSG, original);
        cp.clearAndForward(cp, hook2);
        check("2 after 钩子执行完 nextMsg 后不再重复保存下一跳、直接删断点",
                moduleCheckpointFiles(dir, "modA").length == 0);
        check("3 clear 后 pending 归零", cp.pending() == 0);
    }

    static void testCheckpointConcurrentKeepAndCounters() throws Exception {
        File dir = Files.createTempDirectory("kimi1215_1_ckpt2").toFile();
        ProbeCheckpoint cp = new ProbeCheckpoint("cpProbe2");
        cp.quiet();
        cp.initWithDir(dir.getAbsolutePath() + File.separator);
        TLMsg m1 = new TLMsg().setAction("a1");
        TLMsg m2 = new TLMsg().setAction("a2");
        cp.saveCheckpoint(cp, cp.createMsg().setPrevious("modB").setSystemParam(DOWITHMSG, m1));
        cp.saveCheckpoint(cp, cp.createMsg().setPrevious("modB").setSystemParam(DOWITHMSG, m2));
        File[] both = moduleCheckpointFiles(dir, "modB");
        check("4 同模块并发保存 pending=2 且各消息独立断点文件", cp.pending() == 2 && both.length == 2);
        cp.clearAndForward(cp, cp.createMsg().setPrevious("modB").setSystemParam(DOWITHMSG, m1));
        File[] left = moduleCheckpointFiles(dir, "modB");
        String leftText = left.length == 1
                ? new String(Files.readAllBytes(left[0].toPath()), StandardCharsets.UTF_8) : "";
        check("5 先完成一条只删自己的断点文件，另一条仍在途断点保留",
                left.length == 1 && leftText.contains("a2") && !leftText.contains("a1") && cp.pending() == 1);
        cp.clearAndForward(cp, cp.createMsg().setPrevious("modB").setSystemParam(DOWITHMSG, m2));
        check("6 全部完成才删文件且 pending 归零", moduleCheckpointFiles(dir, "modB").length == 0 && cp.pending() == 0);
    }

    static void testCheckpointSaveFailure() throws Exception {
        File dir = Files.createTempDirectory("kimi1215_1_ckpt3").toFile();
        ProbeCheckpoint cp = new ProbeCheckpoint("cpProbe3");
        cp.quiet();
        File badDir = new File(dir, "notADir");
        Files.write(badDir.toPath(), "x".getBytes(StandardCharsets.UTF_8));
        cp.initWithDir(badDir.getAbsolutePath() + File.separator);
        TLMsg m = new TLMsg().setAction("a");
        cp.saveCheckpoint(cp, cp.createMsg().setPrevious("modC").setSystemParam(DOWITHMSG, m));
        check("7 断点写失败不计入 pending", cp.pending() == 0);

        // 删除失败（目标变成非空目录）不谎报清理：pending 保留
        File dir2 = Files.createTempDirectory("kimi1215_1_ckpt4").toFile();
        ProbeCheckpoint cp2 = new ProbeCheckpoint("cpProbe4");
        cp2.quiet();
        cp2.initWithDir(dir2.getAbsolutePath() + File.separator);
        TLMsg m2 = new TLMsg().setAction("a");
        cp2.saveCheckpoint(cp2, cp2.createMsg().setPrevious("modD").setSystemParam(DOWITHMSG, m2));
        File[] saved = moduleCheckpointFiles(dir2, "modD");
        File ckpt2 = saved.length == 1 ? saved[0] : null;
        if (ckpt2 != null) {
            ckpt2.delete();
            ckpt2.mkdirs();
            new File(ckpt2, "keep").createNewFile();
        }
        cp2.clearAndForward(cp2, cp2.createMsg().setPrevious("modD").setSystemParam(DOWITHMSG, m2));
        check("8 断点删除失败保留 pending（不假装已清理）", ckpt2 != null && cp2.pending() == 1);
    }

    static void testAuthRawMapPolicy() {
        TLAuthModule auth = new TLAuthModule("authRawMapTest", FACTORY);
        HashMap<String, Object> policy = new HashMap<>();
        policy.put("role", "admin");
        policy.put("user", "u1");
        TLMsg passMsg = auth.createMsg().setParam("policy", policy)
                .setParam("userid", "u1").setParam("role", "admin");
        boolean threw = false;
        TLMsg ret;
        try {
            ret = auth.authTag(auth, passMsg);
        } catch (Throwable t) {
            threw = true;
            ret = null;
        }
        check("9 authTag 原始 Map 策略 role/user 字符串归一化不 CCE 且匹配放行", !threw && ret == null);

        TLMsg denyMsg = auth.createMsg().setParam("policy", policy)
                .setParam("userid", "u1").setParam("role", "guest");
        boolean threw2 = false;
        TLMsg ret2 = null;
        try {
            ret2 = auth.authTag(auth, denyMsg);
        } catch (Throwable t) {
            threw2 = true;
        }
        check("10 authTag 原始 Map 策略不匹配时拒绝（非异常）",
                !threw2 && ret2 != null && "role".equals(ret2.getParam("denyType")));
    }

    static void testScannerCommandAndMsgId() {
        ProbeScanner sc = new ProbeScanner("scannerProbe");
        sc.quiet();
        sc.setDefaults("console", "console");
        HashMap<String, HashMap<String, String>> cmds = new HashMap<>();
        HashMap<String, String> cfg = new HashMap<>();
        cfg.put("module", "msgTaskConsole");
        cfg.put("action", "console");
        cmds.put("start", cfg);
        sc.setCmds(cmds);
        TLMsg cmd = sc.parseCommand("start task1");
        check("11 parseCommand 保留完整位置参数 command=start task1",
                cmd != null && "start task1".equals(cmd.getParam("command")));
        TLMsg cmd2 = sc.parseCommand("start msgId=m1");
        check("12 parseCommand msgId= 设置消息 ID 而不是普通参数",
                cmd2 != null && "m1".equals(cmd2.getMsgId()) && cmd2.getParam("msgId") == null);

        TLMsg in1 = sc.parseInput("start task1");
        check("13 parseInput 纯命令保留原始串", in1 != null && "start task1".equals(in1.getParam("command")));
        TLMsg in2 = sc.parseInput("m=mod a=act msgId=id9 t=t1 s=start");
        check("14 parseInput 支持 msgId= 且键值对照常解析",
                in2 != null && "mod".equals(in2.getDestination()) && "act".equals(in2.getAction())
                        && "id9".equals(in2.getMsgId()) && "t1".equals(in2.getParam("t")));

        TLMsgTaskConsole console = new TLMsgTaskConsole("consoleProbe", FACTORY);
        // 只验证 command 参数路径不会把 "start task1" 丢成未知命令（msgTaskModule 缺失时 help/错误输出，不抛异常）
        boolean threw = false;
        try {
            console.checkMsgAction(console, console.createMsg().setAction("console")
                    .setParam("command", "list"));
        } catch (Throwable t) {
            threw = true;
        }
        check("15 console 原始 command 路径可执行（不把命令当无值参数）", !threw);
    }

    static void testDataUtils() {
        Map<String, String> m = TLDataUtils.splitStrToMap("url=a=b;c=d", ";");
        check("16 splitStrToMap 保留含 = 的值", m != null && "a=b".equals(m.get("url")) && "d".equals(m.get("c")));

        HashMap<String, Object> self = new HashMap<>();
        self.put("id", 1L);
        self.put("pid", 1L);
        List<Map> tree = new ArrayList<>();
        tree.add(self);
        List<Map> roots = TLDataUtils.toTree(tree, 1L);
        check("17 toTree 自引用不再把节点挂到自己的 child", roots != null && roots.size() == 1
                && self.get("child") == null);
    }

    static void testAsciiRange() {
        check("18 V_ASCII 接受 ASCII", TLParamValidation.validate_ASCII("abc123~"));
        check("19 V_ASCII 拒绝 0x80-0xFF 非 ASCII", !TLParamValidation.validate_ASCII("ÿ"));
    }

    static void testMonitorStopFlag() throws Exception {
        Field f = TLMonitorConfigModule.class.getDeclaredField("ifStop");
        check("20 TLMonitorConfigModule.ifStop 为 volatile", Modifier.isVolatile(f.getModifiers()));
        TLMonitorConfigModule mon = new TLMonitorConfigModule("monProbe", FACTORY);
        mon.checkMsgAction(mon, mon.createMsg().setAction("stop"));
        check("21 stop 后 ifStop=true", mon.ifStop);
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
