package cn.tianlong.tlobject.network.common;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import java.io.ByteArrayInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static cn.tianlong.tlobject.base.TLParamString.RESULT;
import static cn.tianlong.tlobject.base.TLParamString.USERMANAGER_P_USERCHANNEL;
import static cn.tianlong.tlobject.base.TLParamString.WEBSOCKET_P_BINARYCMDCODE;
import static cn.tianlong.tlobject.base.TLParamString.WEBSOCKET_P_BINARYDATAORDER;
import static cn.tianlong.tlobject.base.TLParamString.WEBSOCKET_P_BINARYMSGID;
import static cn.tianlong.tlobject.base.TLParamString.WEBSOCKET_P_BINARYSESSION;
import static cn.tianlong.tlobject.base.TLParamString.WEBSOCKET_P_CONTENT;
import static cn.tianlong.tlobject.base.TLParamString.WEBSOCKET_P_SENDFILENAME;
import static cn.tianlong.tlobject.base.TLParamString.WEBSOCKET_P_SENDINPUTSTREAM;
import static cn.tianlong.tlobject.base.TLParamString.WEBSOCKET_V_BINARYMFILEDATACMDCODE;
import static cn.tianlong.tlobject.base.TLParamString.WEBSOCKET_V_BINARYMFILEDATACMDERRORCODE;

/**
 * network/common 分析1213 修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：checkSessions 死循环、登出清理、二进制错误通知键、sendFile 流关闭、
 * 写盘失败语义、TLNetSession 等待/回包握手、空证书流报错。
 * 失败退出码 1。
 */
public class NetworkCommonHardeningSelfTest {
    /** 无配置的裸工厂：只为满足模块构造器要求，测试不经过工厂派发 */
    static final TLObjectFactory FACTORY = new TLObjectFactory("testFactory", (String) null);

    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        testCheckSessionsNoSpin();
        testLogoutCleanup();
        testSendFileErrorMsg();
        testSendFileClosesStream();
        testWriteFailureResult();
        testNetSessionWait();
        testEmptyCertificate();
        testBinSessionIdSecureRandom();
        testJwtTokenWithoutExp();
        System.out.println("[NetworkCommonHardeningSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    // ---------- #1 checkSessions 退出后不能落进 while(true); ----------
    static void testCheckSessionsNoSpin() throws Exception {
        TLWebSocketReceiveFileModule m = new TLWebSocketReceiveFileModule("receiveFileTest", FACTORY);
        m.checkRunning = false;
        Thread t = new Thread(() -> m.checkSessions(null, m.createMsg()));
        t.setDaemon(true);
        t.start();
        t.join(1500);
        check("1 checkRunning=false 时 checkSessions 立即返回（无 100% CPU 空转）", !t.isAlive());
    }

    // ---------- #2 onUserLogout 按 key 命中并清理 ----------
    static void testLogoutCleanup() throws Exception {
        TLWebSocketBinaryModule m = new TLWebSocketBinaryModule("binLogoutTest", FACTORY);
        File tmp = File.createTempFile("tlwslogout", ".bin");
        int sid = 7;
        HashMap<String, Object> data = new HashMap<>();
        data.put("fileName", tmp.getAbsolutePath());
        data.put("channel", "ch1");
        data.put("time", System.currentTimeMillis());
        m.files.put(sid, data);
        CopyOnWriteArrayList<Integer> list = new CopyOnWriteArrayList<>();
        list.add(sid);
        m.channelSessions.put("ch1", list);

        m.onUserLogout(null, m.createMsg().setParam(USERMANAGER_P_USERCHANNEL, "ch1"));
        check("2 onUserLogout 清理文件会话", !m.files.containsKey(sid));
        check("3 onUserLogout 清理通道表", !m.channelSessions.containsKey("ch1"));
        check("4 onUserLogout 删除临时文件", !tmp.exists());
    }

    // ---------- #3 sendFileErrorMsg 会话号/命令码键 ----------
    static void testSendFileErrorMsg() {
        CaptureBinary m = new CaptureBinary();
        m.sendFileErrorMsg(42);
        TLMsg captured = m.captured;
        check("5 sendFileErrorMsg 会话号写入 session 键",
                captured != null && Integer.valueOf(42).equals(captured.getParam(WEBSOCKET_P_BINARYSESSION)));
        Object code = captured == null ? null : captured.getParam(WEBSOCKET_P_BINARYCMDCODE);
        check("6 sendFileErrorMsg 命令码是错误码",
                code instanceof Number && ((Number) code).intValue() == WEBSOCKET_V_BINARYMFILEDATACMDERRORCODE);
    }

    // ---------- #14 sendFile 在通道丢失时关闭输入流 ----------
    static void testSendFileClosesStream() {
        TrackingStream stream = new TrackingStream("data".getBytes(StandardCharsets.UTF_8));
        SendHarness m = new SendHarness(stream);
        TLMsg msg = m.createMsg()
                .setParam(WEBSOCKET_P_SENDINPUTSTREAM, stream)
                .setParam(WEBSOCKET_P_SENDFILENAME, "f.txt")
                .setParam(WEBSOCKET_P_BINARYSESSION, 5);
        TLMsg r = m.sendFile(null, msg);
        check("7 通道丢失时返回失败", r != null && !r.parseBoolean(RESULT, true));
        check("8 通道丢失时输入流已关闭", stream.closed);
    }

    // ---------- #15 写盘失败返回 RESULT=false 且清理会话 ----------
    static void testWriteFailureResult() throws Exception {
        TLWebSocketBinaryModule m = new TLWebSocketBinaryModule("binWriteFailTest", FACTORY);
        File dir = new File(System.getProperty("java.io.tmpdir"), "tlwsrecv" + System.nanoTime());
        dir.mkdirs();
        m.filePath = dir.getAbsolutePath();
        int sid = 9;
        byte[] start = "{\"fileName\":\"x.txt\"}".getBytes(StandardCharsets.UTF_8);
        TLMsg order0 = m.createMsg().setAction("receiveBinary")
                .setParam(WEBSOCKET_P_BINARYCMDCODE, (byte) WEBSOCKET_V_BINARYMFILEDATACMDCODE)
                .setParam(WEBSOCKET_P_BINARYSESSION, sid)
                .setParam(WEBSOCKET_P_BINARYDATAORDER, 0)
                .setParam(WEBSOCKET_P_CONTENT, start);
        TLMsg r0 = m.checkMsgAction(null, order0);
        check("9 首包建立文件会话", r0 != null && r0.parseBoolean(RESULT, false) && m.files.containsKey(sid));

        // 替换成写入必失败的流，模拟写盘失败（BufferedOutputStream 小数据只进缓冲、不会碰底层流）
        m.files.get(sid).put("outputStream", new FailingBufferedOutputStream());
        TLMsg order1 = m.createMsg().setAction("receiveBinary")
                .setParam(WEBSOCKET_P_BINARYCMDCODE, (byte) WEBSOCKET_V_BINARYMFILEDATACMDCODE)
                .setParam(WEBSOCKET_P_BINARYSESSION, sid)
                .setParam(WEBSOCKET_P_BINARYDATAORDER, 1)
                .setParam(WEBSOCKET_P_CONTENT, "abc".getBytes(StandardCharsets.UTF_8));
        TLMsg r1 = m.checkMsgAction(null, order1);
        check("10 写盘失败返回 RESULT=false", r1 != null && !r1.parseBoolean(RESULT, true));
        check("11 写盘失败清理会话", !m.files.containsKey(sid));
    }

    // ---------- #8/#9 等待被唤醒立即返回 / 超时清登记 / 迟到回包不残留 ----------
    static void testNetSessionWait() throws Exception {
        TLNetSession s = new TLNetSession("netSessionTest");
        s.init();
        final TLMsg[] out = new TLMsg[1];
        Thread waiter = new Thread(() -> out[0] = s.waitUntilServerNoReturn("wake1", 5000));
        waiter.setDaemon(true);
        waiter.start();
        Thread.sleep(120);
        s.saveSesstiondata("wake1", s.createMsg().setParam("v", 1));
        waiter.join(1500);
        check("12 回包唤醒后立即返回", !waiter.isAlive() && out[0] != null);

        long t0 = System.currentTimeMillis();
        TLMsg timeoutMsg = s.waitUntilServerNoReturn("timeout1", 200);
        long dt = System.currentTimeMillis() - t0;
        check("13 超时返回 null", timeoutMsg == null);
        check("14 超时后清除线程登记", !s.containsSessionId("timeout1"));
        check("15 中断不再多睡一整轮", dt < 1500);

        // 超时后再到的回包找不到等待线程：直接丢弃，不在静态 msgSessions 残留
        s.saveSesstiondata("timeout1", s.createMsg().setParam("v", 2));
        check("16 迟到回包不残留在 msgSessions", !TLNetSession.msgSessions.containsKey("timeout1"));
    }

    // ---------- 低优先：空证书流要报明确错误 ----------
    static void testEmptyCertificate() {
        boolean threw = false;
        try {
            TLSslUtils.getSslSocketFactory(new java.io.InputStream[]{null});
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check("17 空证书流抛出明确错误", threw);
    }

    // ---------- 1214：二进制会话号改用 SecureRandom ----------
    static void testBinSessionIdSecureRandom() {
        TLNetSession s = new TLNetSession("binSidTest");
        s.init();
        java.util.HashSet<Integer> ids = new java.util.HashSet<>();
        boolean ok = true;
        for (int i = 0; i < 200; i++) {
            int id = s.makeBinSessionId();
            if (id <= 0 || !ids.add(id))
                ok = false;
        }
        for (Integer id : ids)
            s.removeBinSessionId(id);
        check("18 makeBinSessionId 生成非零且唯一的会话号", ok && ids.size() == 200);
    }

    // ---------- 1214：无 exp 的合法 token 不再 NPE ----------
    static void testJwtTokenWithoutExp() {
        try {
            String token = com.auth0.jwt.JWT.create().withIssuer("issuerNoExp")
                    .sign(com.auth0.jwt.algorithms.Algorithm.HMAC256("secret"));
            HashMap<String, String> m = TLJWT.parserToken("secret", token, "issuerNoExp");
            check("19 无 exp 合法 token 解析不 NPE",
                    m != null && !m.containsKey("expire") && !m.containsKey("decode"));
        } catch (Throwable t) {
            check("19 无 exp 合法 token 解析（异常：" + t + "）", false);
        }
    }

    // ---------- harness ----------
    static class CaptureBinary extends TLWebSocketBinaryModule {
        TLMsg captured;
        CaptureBinary() { super("binCaptureTest", FACTORY); }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            captured = msg;
            return null;
        }
    }

    static class SendHarness extends TLWebSocketBinaryModule {
        private int channelCalls = 0;
        SendHarness(java.io.InputStream input) { super("binSendHarness", FACTORY); }
        @Override protected List getUserChannels(TLMsg msg) {
            return (++channelCalls == 1) ? new ArrayList<>() : null;
        }
        @Override protected boolean binarySend(List userChannels, String binaryMsgid, byte cmdCode,
                                                int sessionId, byte[] buf, int length, int order) {
            return true;
        }
    }

    static class TrackingStream extends ByteArrayInputStream {
        volatile boolean closed = false;
        TrackingStream(byte[] buf) { super(buf); }
        @Override public void close() { closed = true; }
    }

    static class FailingBufferedOutputStream extends BufferedOutputStream {
        FailingBufferedOutputStream() { super(new java.io.ByteArrayOutputStream()); }
        @Override public void write(byte[] b, int off, int len) throws java.io.IOException {
            throw new java.io.IOException("simulated disk failure");
        }
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
