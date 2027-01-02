package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.aiagent.approval.TLApprovalModule;
import cn.tianlong.tlobject.aiagent.approval.TLApprovalRequest;
import cn.tianlong.tlobject.aiagent.mcp.McpTransport;
import cn.tianlong.tlobject.aiagent.mcp.SseMcpTransport;
import cn.tianlong.tlobject.aiagent.test.TLTestApprovalReviewer;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * kimi 对 agent 的分析1217 核实修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：AgentService chat 入口属主校验、会话锁引用计数防双锁、审批 500 条淘汰、
 * MCP SSE disconnect 取消在途 Call。
 */
public class AiAgentAudit1217SelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    static class FakeSM extends TLBaseModule {
        final Map<String, String> owners = new HashMap<>();
        boolean fail = false;
        boolean hideOwner = false;
        int deleteCalls = 0;
        /** 非空时 loadSession 返回该错误（模拟存储故障；2026-12-31 审计1231-4 SV2） */
        String loadError = null;

        FakeSM() {
            super("fakeSM");
            ifLog = false;
        }

        @Override protected TLBaseModule init() { return this; }

        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            String action = msg.getAction() == null ? "" : msg.getAction();
            if ("deleteSession".equals(action)) {
                deleteCalls++;
                return createMsg().setParam(RESULT, true);
            }
            if ("sessionOwner".equals(action)) {
                String sid = msg.getStringParam(AI_P_SESSIONID, "");
                if (fail) {
                    return createMsg().setParam(RESULT, true).setParam("found", false)
                            .setParam("supported", true).setParam("owner", "")
                            .setParam("error", true);
                }
                String owner = owners.get(sid);
                boolean found = !hideOwner && owner != null;
                return createMsg().setParam(RESULT, true).setParam("found", found)
                        .setParam("supported", true).setParam("owner", found ? owner : "")
                        .setParam("error", false);
            }
            if ("loadSession".equals(action)) {
                if (loadError != null)
                    return createMsg().setParam(RESULT, false).setParam("error", loadError);
                String sid = msg.getStringParam("sessionId", "");
                String uid = msg.getStringParam("userId", null);
                String owner = owners.get(sid);
                if (owner != null && uid != null && !owner.equals(uid))
                    return createMsg().setParam(RESULT, false)
                            .setParam("error", "无权访问该会话: " + sid);
                return createMsg().setParam(RESULT, false).setParam("error", "No checkpoint found");
            }
            return createMsg();
        }
    }

    static class FakeAgent extends TLBaseModule {
        int chatCalls = 0;
        int clearContextCalls = 0;
        int running = 0;
        boolean failRunState = false;

        FakeAgent() {
            super("fakeAgent");
            ifLog = false;
        }

        @Override protected TLBaseModule init() { return this; }

        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            String action = msg.getAction() == null ? "" : msg.getAction();
            if ("getSessionRunState".equals(action)) {
                if (failRunState) return createMsg().setParam(RESULT, false);
                return createMsg().setParam(RESULT, true).setParam("running", running);
            }
            if (AGENT_CLEARCONTEXT.equals(action)) {
                clearContextCalls++;
                return createMsg().setParam(RESULT, true);
            }
            if (AGENT_CHAT.equals(action) || AGENT_CHATSTREAM.equals(action)) {
                chatCalls++;
                return createMsg().setParam(RESULT, true)
                        .setParam(AI_P_RESPONSE, "ok")
                        .setParam(AI_P_SESSIONID, msg.getStringParam(AI_P_SESSIONID, ""));
            }
            return createMsg();
        }
    }

    static class TestAttachmentStore extends TLAttachmentStore {
        TestAttachmentStore() { super("attAudit1217"); }
        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        void configure(String dataBasePath, String maxImageMB, String maxImagePixels) {
            params = new HashMap<>();
            params.put("dataBasePath", dataBasePath);
            params.put("maxImageMB", maxImageMB);
            params.put("maxImagePixels", maxImagePixels);
            setModuleParams();
        }
    }

    static class TestService extends TLAgentService {
        TestService() {
            super("svcAudit1217");
            ifLog = false;
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }

        void register(String name, Object module) {
            modules.put(name, module);
        }

        void configureDefaults(String agent, String sm) {
            params = new HashMap<>();
            params.put("agentModule", agent);
            params.put("sessionManager", sm);
            setModuleParams();
        }
    }

    public static void main(String[] args) throws Exception {
        testAgentServiceChatOwnership();
        testSessionLockRetention();
        testApprovalCapacityEviction();
        testSseDisconnectCancelsCall();
        testAttachmentSniffAndLimits();
        testAttachmentMetaS7();
        testResumeLoadFailureFailClosed();
        testOptionalModulesDoNotShutdown();
        System.out.println("[AiAgentAudit1217SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testAgentServiceChatOwnership() {
        TestService svc = new TestService();
        FakeSM sm = new FakeSM();
        FakeAgent fa = new FakeAgent();
        sm.owners.put("bob-s", "bob");
        svc.register("fakeSM", sm);
        svc.register("fakeAgent", fa);
        svc.configureDefaults("fakeAgent", "fakeSM");

        TLMsg r1 = svc.checkMsgAction(null, new TLMsg().setAction("chat")
                .setParam(AI_P_SESSIONID, "bob-s").setParam("userId", "alice")
                .setParam(AI_P_USERMESSAGE, "hi"));
        check("1 chat: 他人自定义 sessionId 被拒且不调用 agent",
                r1 != null && !r1.parseBoolean("success", true)
                        && String.valueOf(r1.getParam("error")).contains("无权访问")
                        && fa.chatCalls == 0);

        TLMsg r2 = svc.checkMsgAction(null, new TLMsg().setAction("chat")
                .setParam(AI_P_SESSIONID, "bob-s").setParam("userId", "bob")
                .setParam(AI_P_USERMESSAGE, "hi"));
        check("2 chat: 本人会话放行", r2 != null && r2.parseBoolean("success", false)
                && fa.chatCalls == 1);

        TLMsg r3 = svc.checkMsgAction(null, new TLMsg().setAction("chat")
                .setParam(AI_P_SESSIONID, "fresh-s").setParam("userId", "alice")
                .setParam(AI_P_USERMESSAGE, "hi"));
        check("3 chat: 新会话（持久属主不存在）放行", r3 != null && r3.parseBoolean("success", false)
                && fa.chatCalls == 2);

        sm.fail = true;
        TLMsg r4 = svc.checkMsgAction(null, new TLMsg().setAction("chat")
                .setParam(AI_P_SESSIONID, "fresh2-s").setParam("userId", "alice")
                .setParam(AI_P_USERMESSAGE, "hi"));
        sm.fail = false;
        check("4 chat: 属主查询失败 fail-closed", r4 != null
                && !r4.parseBoolean("success", true)
                && String.valueOf(r4.getParam("error")).contains("归属校验失败")
                && fa.chatCalls == 2);

        TLMsg r5 = svc.checkMsgAction(null, new TLMsg().setAction("chatStream")
                .setParam(AI_P_SESSIONID, "bob-s").setParam("userId", "alice")
                .setParam(AI_P_USERMESSAGE, "hi").setParam("streamTarget", "someTarget"));
        check("5 chatStream: 他人会话被拒", r5 != null && !r5.parseBoolean("success", true)
                && String.valueOf(r5.getParam("error")).contains("无权访问")
                && fa.chatCalls == 2);

        sm.hideOwner = true;
        sm.owners.put("weird-s", "bob");
        TLMsg r6 = svc.checkMsgAction(null, new TLMsg().setAction("chat")
                .setParam(AI_P_SESSIONID, "weird-s").setParam("userId", "alice")
                .setParam("resume", true).setParam(AI_P_USERMESSAGE, "hi"));
        sm.hideOwner = false;
        check("6 resume: loadSession 属主拒绝时失败退出（不降级为普通 chat）",
                r6 != null && !r6.parseBoolean("success", true)
                        && String.valueOf(r6.getParam("error")).contains("无权访问")
                        && fa.chatCalls == 2);

        // /api/command 直转 stopChat / steerChat 同样受属主守卫（不能绕过 webui 层校验）
        TLMsg stopDenied = svc.checkMsgAction(null, new TLMsg().setAction("stopChat")
                .setParam(AI_P_SESSIONID, "bob-s").setParam("userId", "alice"));
        TLMsg steerDenied = svc.checkMsgAction(null, new TLMsg().setAction("steerChat")
                .setParam(AI_P_SESSIONID, "bob-s").setParam("userId", "alice")
                .setParam("steerText", "hi"));
        check("7 stopChat/steerChat 他人会话被拒",
                stopDenied != null && !stopDenied.parseBoolean("success", true)
                        && String.valueOf(stopDenied.getParam("error")).contains("无权访问")
                        && steerDenied != null && !steerDenied.parseBoolean("success", true)
                        && String.valueOf(steerDenied.getParam("error")).contains("无权访问"));

        // 2026-12-28 审计：deleteSession / clearContext 属主校验必须在任何副作用之前
        //（旧实现先清 agent 内存上下文、再由 sessionManager 校验，跨用户也能清掉他人上下文）
        TLMsg delDenied = svc.checkMsgAction(null, new TLMsg().setAction("deleteSession")
                .setParam(AI_P_SESSIONID, "bob-s").setParam("userId", "alice"));
        check("11a deleteSession 他人会话被拒且未清上下文",
                delDenied != null && !delDenied.parseBoolean("success", true)
                        && String.valueOf(delDenied.getParam("error")).contains("无权访问")
                        && fa.clearContextCalls == 0 && sm.deleteCalls == 0);
        TLMsg clearDenied = svc.checkMsgAction(null, new TLMsg().setAction("clear")
                .setParam(AI_P_SESSIONID, "bob-s").setParam("userId", "alice"));
        check("11b clearContext 他人会话被拒且未清上下文",
                clearDenied != null && !clearDenied.parseBoolean("success", true)
                        && String.valueOf(clearDenied.getParam("error")).contains("无权访问")
                        && fa.clearContextCalls == 0);
        TLMsg delOwn = svc.checkMsgAction(null, new TLMsg().setAction("deleteSession")
                .setParam(AI_P_SESSIONID, "bob-s").setParam("userId", "bob"));
        check("11c deleteSession 本人会话放行（确认删除后清上下文）",
                delOwn != null && delOwn.parseBoolean("success", false)
                        && fa.clearContextCalls == 1 && sm.deleteCalls == 1);

        // 2026-12-29：运行中会话删除会复活（在跑轮次继续写会话行/文件）——前置运行态守卫
        fa.running = 1;
        TLMsg delRunning = svc.checkMsgAction(null, new TLMsg().setAction("deleteSession")
                .setParam(AI_P_SESSIONID, "bob-s").setParam("userId", "bob"));
        fa.running = 0;
        check("11d 运行中会话删除被拒（不删记录不清上下文）",
                delRunning != null && !delRunning.parseBoolean("success", true)
                        && String.valueOf(delRunning.getParam("error")).contains("运行中")
                        && sm.deleteCalls == 1 && fa.clearContextCalls == 1);

        // 2026-12-30 审计：运行态查询失败不能 fail-open（旧实现跳过检查直接删除）
        fa.failRunState = true;
        TLMsg delUnknown = svc.checkMsgAction(null, new TLMsg().setAction("deleteSession")
                .setParam(AI_P_SESSIONID, "bob-s").setParam("userId", "bob"));
        fa.failRunState = false;
        check("11e 运行态无法确认时拒绝删除（fail-closed）",
                delUnknown != null && !delUnknown.parseBoolean("success", true)
                        && String.valueOf(delUnknown.getParam("error")).contains("无法确认")
                        && sm.deleteCalls == 1 && fa.clearContextCalls == 1);
    }

    static void testSessionLockRetention() throws Exception {
        final TLAiAgent agent = new TLAiAgent("lockAudit1217") {
            @Override public void putLog(String content, LogLevel logLevel) { }
            @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        };
        Field lf = TLAiAgent.class.getDeclaredField("sessionRoundLocks");
        lf.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> locks = (Map<String, Object>) lf.get(agent);

        Method acq = TLAiAgent.class.getDeclaredMethod("acquireSessionLock", String.class);
        acq.setAccessible(true);
        Object held = acq.invoke(agent, "s-lock");   // 模拟已取得旧锁引用、尚未/正在等待的线程

        TLMsg r1 = agent.clearSessionRuntime(agent,
                new TLMsg().setAction("clearSessionRuntime").setParam(AI_P_SESSIONID, "s-lock"));
        check("8 仍有使用者/等待者时清理不摘除旧锁（防双锁）",
                r1.parseBoolean(RESULT, false) && locks.containsKey("s-lock"));

        Method rel = TLAiAgent.class.getDeclaredMethod("releaseSessionLock",
                String.class, acq.getReturnType());
        rel.setAccessible(true);
        rel.invoke(agent, "s-lock", held);

        TLMsg r2 = agent.clearSessionRuntime(agent,
                new TLMsg().setAction("clearSessionRuntime").setParam(AI_P_SESSIONID, "s-lock"));
        check("9 无其他使用者后清理可正常摘除锁条目",
                r2.parseBoolean(RESULT, false) && !locks.containsKey("s-lock"));
    }

    static class TestGate extends TLApprovalModule {
        TestGate() { super("capApprovalSelfTest1217"); }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
        @Override public void putLog(TLMsg msg, LogLevel logLevel, String tag) { }

        @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
            return createMsg().setParam(IGNOREMODULEISNULL, false);
        }

        TestGate boot() {
            params = new HashMap<>();
            params.put("reviewerClass", TLTestApprovalReviewer.class.getName());
            params.put("reviewerStrategy", "sync");
            params.put("approvalTimeoutMs", "0");
            params.put("approvalPendingTtlMs", "0");
            setModuleParams();
            init();
            return this;
        }
    }

    static TLMsg approvalRequest(String sessionId) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("operation", "write");
        args.put("path", "/tmp/outside/cap-" + sessionId + ".txt");
        return new TLMsg().setAction(APPROVAL_REQUEST)
                .setParam("toolName", "path_access")
                .setParam("toolArgs", args)
                .setParam("toolCallId", "call-cap-" + sessionId)
                .setParam(AI_P_APPROVAL_FORCE, true)
                .setParam(AI_P_APPROVAL_RULEID, "path_access")
                .setParam("operation", "write")
                .setParam("description", "d")
                .setSystemParam(AI_P_SESSIONID, sessionId)
                .setSystemParam("rootSessionId", sessionId)
                .setSystemParam(AI_P_ROUNDID, "r-cap");
    }

    @SuppressWarnings("unchecked")
    static void testApprovalCapacityEviction() throws Exception {
        TLTestApprovalReviewer.reset();
        TestGate gate = new TestGate().boot();
        Field pf = TLApprovalModule.class.getDeclaredField("pendingApprovals");
        pf.setAccessible(true);
        Map<String, TLApprovalRequest> map = (Map<String, TLApprovalRequest>) pf.get(gate);
        // 恰好 500 条终态记录：修复前 evict 条件 size<=MAX 直接返回、入口 >=MAX 拒绝 → 永久卡死
        for (int i = 0; i < 500; i++) {
            TLApprovalRequest d = new TLApprovalRequest("s" + i, "dummy",
                    new LinkedHashMap<>(), "tc" + i);
            d.setState(TLApprovalRequest.APPROVED);
            map.put(d.getApprovalId(), d);
        }
        TLMsg r = gate.getMsg(null, approvalRequest("sess-cap"));
        String st = r == null ? "" : r.getStringParam(AI_P_APPROVAL_STATE, "");
        check("10 恰好 500 条终态记录时先淘汰再登记（新审批不被容量拒绝）",
                TLApprovalRequest.PENDING.equals(st)
                        && map.size() == 500);

        // 500 条全是 PENDING：evict 无可清理 → 仍按上限拒绝（UNAVAILABLE，非 REJECTED）
        TestGate gate2 = new TestGate().boot();
        Map<String, TLApprovalRequest> map2 = (Map<String, TLApprovalRequest>) pf.get(gate2);
        for (int i = 0; i < 500; i++) {
            TLApprovalRequest d = new TLApprovalRequest("p" + i, "dummy",
                    new LinkedHashMap<>(), "tp" + i);
            map2.put(d.getApprovalId(), d);
        }
        TLMsg r2 = gate2.getMsg(null, approvalRequest("sess-full"));
        check("11 500 条全 PENDING 时达到上限拒绝（UNAVAILABLE）",
                r2 != null && TLApprovalRequest.UNAVAILABLE.equals(
                        r2.getStringParam(AI_P_APPROVAL_STATE, ""))
                        && map2.size() == 500);
    }

    static void testSseDisconnectCancelsCall() throws Exception {
        final ServerSocket ss = new ServerSocket(0);
        final AtomicBoolean accepted = new AtomicBoolean(false);
        Thread srv = new Thread(() -> {
            try (Socket s = ss.accept()) {
                accepted.set(true);
                s.getInputStream().read(new byte[2048]);
                Thread.sleep(4000);   // 模拟服务端挂起不响应（readTimeoutMs=0 时客户端会永久阻塞）
            } catch (Exception ignored) {}
        }, "sse-hang-server");
        srv.setDaemon(true);
        srv.start();
        final SseMcpTransport t = new SseMcpTransport(
                "http://127.0.0.1:" + ss.getLocalPort() + "/mcp", 0L,
                (message, level) -> { }, true, true);
        final AtomicBoolean senderDone = new AtomicBoolean(false);
        final Throwable[] err = new Throwable[1];
        Thread sender = new Thread(() -> {
            try {
                t.send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}");
            } catch (Throwable e) {
                err[0] = e;
            } finally {
                senderDone.set(true);
            }
        }, "sse-sender");
        sender.setDaemon(true);
        sender.start();
        long deadline = System.currentTimeMillis() + 3000;
        while (!accepted.get() && System.currentTimeMillis() < deadline) Thread.sleep(10);
        Thread.sleep(100);
        t.disconnect();
        sender.join(2000);
        check("12 MCP SSE disconnect 取消在途同步请求（阻塞读被唤醒）",
                accepted.get() && senderDone.get() && err[0] instanceof IOException);
        try { ss.close(); } catch (Exception ignored) {}
    }

    static void testAttachmentSniffAndLimits() throws Exception {
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(40, 25,
                java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.nio.file.Path tmp = java.nio.file.Files.createTempFile("att-sniff-1217", ".png");
        try {
            javax.imageio.ImageIO.write(img, "png", tmp.toFile());
            Map<String, Object> sn = TLAttachmentStore.sniff(tmp.toFile());
            check("13 sniff 只读图片头得到 mime/宽高", sn != null
                    && "image/png".equals(sn.get("mime"))
                    && Integer.valueOf(40).equals(sn.get("width"))
                    && Integer.valueOf(25).equals(sn.get("height")));

            byte[] bytes = java.nio.file.Files.readAllBytes(tmp);
            String b64 = java.util.Base64.getEncoder().encodeToString(bytes);
            TestAttachmentStore store = new TestAttachmentStore();
            store.configure(tmp.getParent().toString(), "1", "100");   // 100px 上限 < 40*25
            TLMsg r1 = store.storeBase64(null, new TLMsg().setParam("userId", "alice")
                    .setParam("base64", b64).setParam("name", "x.png"));
            check("14 图片像素超限在落盘前被拒绝",
                    r1 != null && !r1.parseBoolean(RESULT, true)
                            && String.valueOf(r1.getParam("error")).contains("像素超限"));

            // maxImageMB=0：解码前按长度估算拒绝，不会进入 Base64.decode（非法字符也报大小而非解码失败）
            TestAttachmentStore store0 = new TestAttachmentStore();
            store0.configure(tmp.getParent().toString(), "0", "1000000000");
            TLMsg r2 = store0.storeBase64(null, new TLMsg().setParam("userId", "alice")
                    .setParam("base64", "!!!not-valid-base64-content!!!").setParam("name", "x.png"));
            check("15 base64 超限在解码前按长度估算拒绝",
                    r2 != null && !r2.parseBoolean(RESULT, true)
                            && String.valueOf(r2.getParam("error")).contains("超过 0MB"));
        } finally {
            try { java.nio.file.Files.deleteIfExists(tmp); } catch (Exception ignored) {}
        }
    }

    /** 2026-12-31 审计1231-4 SV2：resume 时 loadSession 非"无断点"失败必须 fail-closed（不再静默降级） */
    static void testResumeLoadFailureFailClosed() {
        TestService svc = new TestService();
        FakeSM sm = new FakeSM();
        FakeAgent fa = new FakeAgent();
        sm.owners.put("s1", "alice");
        sm.loadError = "storage io error";
        svc.register("fakeSM", sm);
        svc.register("fakeAgent", fa);
        svc.configureDefaults("fakeAgent", "fakeSM");
        TLMsg r = svc.checkMsgAction(null, new TLMsg().setAction("chat")
                .setParam(AI_P_SESSIONID, "s1").setParam("userId", "alice")
                .setParam("resume", true).setParam(AI_P_USERMESSAGE, "hi"));
        check("SV2 resume 时 loadSession 存储故障 fail-closed（不静默降级普通 chat）",
                r != null && !r.parseBoolean("success", true)
                        && String.valueOf(r.getParam("error")).contains("storage io error")
                        && fa.chatCalls == 0);
        sm.loadError = null;   // 恢复成 No checkpoint found → 允许降级普通 chat
        TLMsg r2 = svc.checkMsgAction(null, new TLMsg().setAction("chat")
                .setParam(AI_P_SESSIONID, "s1").setParam("userId", "alice")
                .setParam("resume", true).setParam(AI_P_USERMESSAGE, "hi"));
        check("SV2 明确无断点（No checkpoint found）仍允许普通 chat",
                r2 != null && fa.chatCalls == 1);
    }

    /** 2026-12-31 审计1231-4 SV1：evals/agentTestModule 未注册时不走裸 putMsg（否则框架 shutdown(-1)） */
    static void testOptionalModulesDoNotShutdown() {
        TestService svc = new TestService();
        TLMsg r1 = svc.checkMsgAction(null, new TLMsg().setAction("eval").setParam("subAction", "suite"));
        check("SV1 evals 未注册 → 明确失败（不关停应用）",
                r1 != null && !r1.parseBoolean("success", true)
                        && r1.getStringParam("error", "").contains("evals 模块未注册"));
        TLMsg r2 = svc.checkMsgAction(null, new TLMsg().setAction("test").setParam("caseName", "list"));
        check("SV1 agentTestModule 未注册 → 明确失败",
                r2 != null && !r2.parseBoolean("success", true)
                        && r2.getStringParam("error", "").contains("agentTestModule 模块未注册"));
    }

    /** 2026-12-31 审计1231-4 S7：PDF 页数识别带空白的 "/Type /Page"；WebP 头尺寸可解析（像素守卫不再恒过） */
    static void testAttachmentMetaS7() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("att-meta-s7");
        try {
            String pdf = "%PDF-1.4\n1 0 obj<< /Type /Catalog >>endobj\n"
                    + "2 0 obj<< /Type /Pages /Count 3 >>endobj\n"
                    + "3 0 obj<< /Type /Page >>endobj\n"
                    + "4 0 obj<< /Type/Page >>endobj\n"
                    + "5 0 obj<< /Type /Page >>endobj\n%%EOF";
            java.nio.file.Path pf = dir.resolve("doc.pdf");
            java.nio.file.Files.write(pf, pdf.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
            Map<String, Object> meta = TLAttachmentStore.extractMeta(pf.toFile(), "application/pdf");
            check("S7 PDF 页数兼容 \"/Type /Page\" 带空白写法（pages=3，排除 /Pages）",
                    meta != null && Integer.valueOf(3).equals(meta.get("pages")));

            // WebP(VP8X)：宽 30000 / 高 20000（超像素守卫）——旧实现 ImageIO 无 WebP reader 恒 0/0
            byte[] webp = buildVp8xWebp(30000, 20000);
            java.nio.file.Path wf = dir.resolve("bomb.webp");
            java.nio.file.Files.write(wf, webp);
            Map<String, Object> sn = TLAttachmentStore.sniff(wf.toFile());
            check("S7 WebP(VP8X) 嗅探得到宽高 30000x20000（旧实现恒 0/0 绕过像素守卫）",
                    sn != null && "image/webp".equals(sn.get("mime"))
                            && Integer.valueOf(30000).equals(sn.get("width"))
                            && Integer.valueOf(20000).equals(sn.get("height")));
            TestAttachmentStore storeW = new TestAttachmentStore();
            storeW.configure(dir.toString(), "10", "1000000");
            String b64 = java.util.Base64.getEncoder().encodeToString(webp);
            TLMsg rw = storeW.storeBase64(null, new TLMsg().setParam("userId", "alice")
                    .setParam("base64", b64).setParam("name", "bomb.webp"));
            check("S7 WebP 超像素在落盘前被拒绝",
                    rw != null && !rw.parseBoolean(RESULT, true)
                            && String.valueOf(rw.getParam("error")).contains("像素超限"));
        } finally {
            try (java.util.stream.Stream<java.nio.file.Path> walk = java.nio.file.Files.walk(dir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { java.nio.file.Files.deleteIfExists(p); } catch (Exception ignored) { }
                });
            } catch (Exception ignored) { }
        }
    }

    static byte[] buildVp8xWebp(int width, int height) {
        byte[] b = new byte[32];
        b[0] = 'R'; b[1] = 'I'; b[2] = 'F'; b[3] = 'F';
        b[8] = 'W'; b[9] = 'E'; b[10] = 'B'; b[11] = 'P';
        b[12] = 'V'; b[13] = 'P'; b[14] = '8'; b[15] = 'X';
        int w = width - 1, h = height - 1;
        b[24] = (byte) (w & 0xFF); b[25] = (byte) ((w >> 8) & 0xFF); b[26] = (byte) ((w >> 16) & 0xFF);
        b[27] = (byte) (h & 0xFF); b[28] = (byte) ((h >> 8) & 0xFF); b[29] = (byte) ((h >> 16) & 0xFF);
        return b;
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
