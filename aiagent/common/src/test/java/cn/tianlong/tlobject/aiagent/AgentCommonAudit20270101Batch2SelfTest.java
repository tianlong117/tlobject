package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.aiagent.policy.TLSsrfPolicy;
import cn.tianlong.tlobject.aiagent.policy.ToolPolicySpec;
import cn.tianlong.tlobject.aiagent.trace.OtlpHttpTraceExporter;
import cn.tianlong.tlobject.aiagent.trace.TLTraceExporterHub;
import cn.tianlong.tlobject.aiagent.workflow.TLWorkflowGraphCodec;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.lang.reflect.Field;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * aiagent/common 代码审计 20270101 第 2 批（安全策略与出站守卫）核实修复自测（runnable main，无 JUnit）。
 *
 * <p>覆盖：H-39/H-40（TLSsrfPolicy 字面 IP 严格模式 + 解析结果输出）、H-44/H-61（凭据加密
 * fail-closed + 密钥文件并发首启）、H-45（OTLP endpoint/headers 校验 + fromParams 降级）、
 * H-47（AppAuth 授权键一致 + 未知返回形态 fail-closed）、H-53（ToolPolicySpec overrideWithParams
 * classified 升格）、H-54（个人 MCP adapter 守卫覆盖 listTools/refreshTools）、H-46（GraphCodec
 * 反射不触发非 Reducer 类静态初始化）。</p>
 */
public class AgentCommonAudit20270101Batch2SelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        testSsrfPolicy();
        testSecretCrypto();
        testOtlpExporter();
        testAppAuthModule();
        testToolPolicySpec();
        testPersonalMcpAdapterGate();
        testGraphCodecReflection();
        System.out.println("[AgentCommonAudit20270101Batch2SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    // ======================== H-39/H-40 TLSsrfPolicy ========================

    static void testSsrfPolicy() {
        // 宽松模式（旧签名）保持原行为：放行 127.0.0.1（browser 测试依赖）
        check("H-39 旧签名 checkUrlResolved 保持宽松（放行 127.0.0.1）",
                TLSsrfPolicy.checkUrlResolved("http://127.0.0.1:8080/x") == null);
        // 严格模式（allowPrivateNetwork=false）：字面私网/回环 IP 被拒
        check("H-39 严格模式字面回环 IP 被拒",
                TLSsrfPolicy.checkUrlResolved("http://127.0.0.1:8080/x", false) != null);
        check("H-39 严格模式字面私网 IP 被拒",
                TLSsrfPolicy.checkUrlResolved("http://10.0.0.5/x", false) != null);
        check("H-39 宽松模式字面私网 IP 放行（旧行为不变）",
                TLSsrfPolicy.checkUrlResolved("http://10.0.0.5/x", true) == null);
        // 两种模式都拒云元数据字面量
        check("H-39 云元数据字面量两种模式都拒",
                TLSsrfPolicy.checkUrlResolved("http://169.254.169.254/x", true) != null
                        && TLSsrfPolicy.checkUrlResolved("http://169.254.169.254/x", false) != null);
        // H-40：resolvedOut 输出已校验的解析地址（字面 IP 也输出）
        List<InetAddress> addrs = new ArrayList<>();
        String err = TLSsrfPolicy.checkUrlResolved("http://127.0.0.1/x", true, addrs);
        check("H-40 宽松模式输出解析地址（字面 IP 也输出）",
                err == null && addrs.size() == 1 && addrs.get(0).isLoopbackAddress());
        List<InetAddress> none = new ArrayList<>();
        String err2 = TLSsrfPolicy.checkUrlResolved("http://127.0.0.1/x", false, none);
        check("H-40 严格模式被拒时不输出解析地址", err2 != null && none.isEmpty());
    }

    // ======================== H-44/H-61 TLPersonalSecretCrypto ========================

    static void testSecretCrypto() throws Exception {
        // H-44：加密失败不再回落明文（keyFile=null → loadKey 失败 → 抛 IllegalStateException）
        boolean threw = false;
        try {
            TLPersonalSecretCrypto.encrypt("{\"env\":{\"TOKEN\":\"abc\"}}", null);
        } catch (IllegalStateException e) {
            threw = true;
        }
        check("H-44 加密失败 fail-closed 抛异常（不返回明文）", threw);

        // H-61：并发首启同一密钥文件不互相覆盖（CREATE_NEW + 读回先落盘者）
        Path dir = Files.createTempDirectory("tl-crypto-race");
        try {
            Path keyFile = dir.resolve(".personal_secret.key");
            final int n = 4;
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(n);
            AtomicReference<String> errRef = new AtomicReference<>();
            List<String> results = java.util.Collections.synchronizedList(new ArrayList<>());
            for (int i = 0; i < n; i++) {
                final String val = "plain-" + i;
                new Thread(() -> {
                    try {
                        start.await();
                        results.add(TLPersonalSecretCrypto.encrypt(val, keyFile));
                    } catch (Throwable t) {
                        errRef.compareAndSet(null, String.valueOf(t));
                    } finally {
                        done.countDown();
                    }
                }).start();
            }
            start.countDown();
            done.await();
            boolean allOk = errRef.get() == null && results.size() == n;
            for (String s : results) {
                if (s == null || !s.startsWith("enc:v1:")) allOk = false;
            }
            // 用同一 key 文件能解开全部密文（说明所有线程用的同一把 key，没有互相覆盖漂移）
            boolean allDecrypt = allOk;
            for (String s : results) {
                if (TLPersonalSecretCrypto.decrypt(s, keyFile).isEmpty()) allDecrypt = false;
            }
            check("H-61 并发首启密钥文件不覆盖（全部密文可解）", allDecrypt);
        } finally {
            try { Files.deleteIfExists(dir); } catch (Exception ignored) { }
        }
    }

    // ======================== H-45 OtlpHttpTraceExporter ========================

    @SuppressWarnings("unchecked")
    static void testOtlpExporter() throws Exception {
        // 非法 endpoint：元数据 IP 字面量 / 非 http(s) → 构造抛 IllegalArgumentException
        boolean t1 = false, t2 = false;
        try { new OtlpHttpTraceExporter("http://169.254.169.254", null, null, 100, null); }
        catch (IllegalArgumentException e) { t1 = true; }
        try { new OtlpHttpTraceExporter("ftp://example.com", null, null, 100, null); }
        catch (IllegalArgumentException e) { t2 = true; }
        check("H-45 元数据 endpoint 构造被拒", t1);
        check("H-45 非 http(s) endpoint 构造被拒", t2);

        // headers 清洗：合法头保留，Host/Content-Type 与 CR/LF 注入被丢弃
        List<String> warns = new ArrayList<>();
        OtlpHttpTraceExporter ex = new OtlpHttpTraceExporter("http://localhost:4318",
                "Authorization=Bearer tok;Host=evil;Content-Type=text/x;X-Test=a\r\nb;CUSTOM = v",
                null, 100, warns::add);
        Field hf = OtlpHttpTraceExporter.class.getDeclaredField("headers");
        hf.setAccessible(true);
        Map<String, String> hs = (Map<String, String>) hf.get(ex);
        check("H-45 headers 合法头保留 + 受限/注入头被丢弃",
                hs != null && "Bearer tok".equals(hs.get("Authorization"))
                        && !hs.containsKey("Host") && !hs.containsKey("Content-Type")
                        && !hs.containsKey("X-Test") && "v".equals(hs.get("CUSTOM")));

        // fromParams 遇到非法 endpoint 降级禁用（返回 null + warn，不抛异常打断 monitor 启动）
        Map<String, String> params = new HashMap<>();
        params.put("traceExporter", "otlp");
        params.put("otlpEndpoint", "http://169.254.169.254");
        List<String> hubWarns = new ArrayList<>();
        TLTraceExporterHub hub = TLTraceExporterHub.fromParams(params, hubWarns::add);
        check("H-45 fromParams 非法 endpoint 降级返回 null 且 warn",
                hub == null && !hubWarns.isEmpty());
    }

    // ======================== H-47 TLAppAuthModule ========================

    static class AuthFake extends TLAppAuthModule {
        String lastCheckModule;
        TLMsg authResponse;

        AuthFake(String name) { super(name); }

        @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
            if ("userMod".equals(moduleName))
                return createMsg().setParam(RESULT, true)
                        .setParam("userid", "u1").setParam("role", "member").setParam("group", "0");
            if ("authMod".equals(moduleName)) {
                lastCheckModule = msg.getStringParam("checkModule", "");
                return authResponse;
            }
            return null;
        }

        void setup(boolean failClosed) {
            params = new HashMap<>();
            params.put("userModule", "userMod");
            params.put("authModule", "authMod");
            params.put("failClosedOnError", String.valueOf(failClosed));
            initProperty();
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
    }

    static TLBaseModule dummyModule(String name) {
        return new TLBaseModule(name) {
            @Override protected TLBaseModule init() { return this; }
            @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        };
    }

    @SuppressWarnings("unchecked")
    static List<Object> runAuth(AuthFake auth, TLMsg authResp, String moduleNameInTask,
                                TLBaseModule module) {
        auth.authResponse = authResp;
        TLToolExecutor.ToolTask t = new TLToolExecutor.ToolTask();
        t.toolCallId = "tc1";
        t.module = module;
        t.moduleName = moduleNameInTask;
        t.action = "SKILL_EXECUTE";
        t.functionName = "fn";
        List<TLToolExecutor.ToolTask> tasks = new ArrayList<>();
        tasks.add(t);
        TLMsg original = new TLMsg().setAction("_exec").setParam("tasks", tasks)
                .setSystemParam("userId", "u1");
        auth.checkMsgAction(null, new TLMsg().setAction("authForBatch")
                .setSystemParam(DOWITHMSG, original));
        List<Object> after = new ArrayList<>((List<Object>) original.getListParam("tasks", new ArrayList<>()));
        return after;
    }

    static void testAppAuthModule() {
        TLMsg deny = new TLMsg().setSystemParam("donextMsg", false)
                .setParam("denyType", "policy").setParam("denyValue", "denied");

        // H-47：moduleName 为空而 module 非空 → 旧实现直接跳过鉴权（绕过）；现按实际模块名鉴权
        AuthFake a1 = new AuthFake("auth1");
        a1.setup(true);
        TLBaseModule m1 = dummyModule("dummySkillA");
        List<Object> left1 = runAuth(a1, deny, "", m1);
        check("H-47 moduleName 为空不再跳过鉴权（按实际模块名鉴权并拒绝）",
                left1.isEmpty() && "dummySkillA".equals(a1.lastCheckModule));

        // H-47：moduleName 与执行模块不一致 → 以实际执行模块名为授权键
        AuthFake a2 = new AuthFake("auth2");
        a2.setup(true);
        TLBaseModule m2 = dummyModule("dummySkillB");
        List<Object> left2 = runAuth(a2, deny, "forgedModule", m2);
        check("H-47 moduleName 与实际模块不一致时按实际模块名鉴权",
                left2.isEmpty() && "dummySkillB".equals(a2.lastCheckModule));

        // H-47：未知返回形态（非 null 且无 donextMsg）按不可用处理 → failClosedOnError=true 拒绝
        AuthFake a3 = new AuthFake("auth3");
        a3.setup(true);
        List<Object> left3 = runAuth(a3, new TLMsg().setParam("weird", 1), "dummySkillC",
                dummyModule("dummySkillC"));
        check("H-47 未知返回形态 failClosedOnError=true 拒绝", left3.isEmpty());

        // failClosedOnError=false：未知形态按不可用 fail-open（保持旧默认语义）
        AuthFake a4 = new AuthFake("auth4");
        a4.setup(false);
        List<Object> left4 = runAuth(a4, new TLMsg().setParam("weird", 1), "dummySkillD",
                dummyModule("dummySkillD"));
        check("H-47 未知返回形态 failClosedOnError=false 放行（默认语义）", left4.size() == 1);

        // 通过返回 null 不受影响
        AuthFake a5 = new AuthFake("auth5");
        a5.setup(true);
        List<Object> left5 = runAuth(a5, null, "dummySkillE", dummyModule("dummySkillE"));
        check("H-47 auth 返回 null（通过）不被误判", left5.size() == 1);
    }

    // ======================== H-53 ToolPolicySpec ========================

    static void testToolPolicySpec() {
        Map<String, String> onlyReq = new HashMap<>();
        onlyReq.put("requiresApproval", "true");
        ToolPolicySpec un = ToolPolicySpec.unclassified().overrideWithParams(onlyReq);
        check("H-53 仅 requiresApproval 不把未声明策略升格为 classified",
                !un.classified && un.requiresApproval);

        Map<String, String> withPath = new HashMap<>();
        withPath.put("pathArgs", "path");
        ToolPolicySpec cls = ToolPolicySpec.unclassified().overrideWithParams(withPath);
        check("H-53 声明 pathArgs 仍正常 classified", cls.classified && cls.pathArgs.contains("path"));

        // 原本已声明（classified=true）的策略：仅覆盖 requiresApproval 保持 classified
        ToolPolicySpec declared = ToolPolicySpec.of("read", List.of("path"), null);
        ToolPolicySpec kept = declared.overrideWithParams(onlyReq);
        check("H-53 已声明策略覆盖 requiresApproval 保持 classified",
                kept.classified && kept.requiresApproval);
    }

    // ======================== H-54 TLPersonalMcpAdapter 守卫 ========================

    static class FakeUTM extends TLUserToolManager {
        int calls = 0;
        String err = null;
        FakeUTM() { super("fakeUTM"); ifLog = false; }
        @Override String validatePersonalCall(String userId, String assetId, long version, String kind) {
            calls++;
            return err;
        }
        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
    }

    static void testPersonalMcpAdapterGate() {
        TLPersonalAsset a = new TLPersonalAsset();
        a.assetId = "pa_test_gate";
        a.userId = "u1";
        a.version = 1;
        a.functionName = "pmcp_gate";
        a.description = "d";
        TLPersonalMcpAdapter ad = new TLPersonalMcpAdapter(null, a, null);
        FakeUTM utm = new FakeUTM();
        ad.setUserToolManager(utm);
        utm.err = "工具已不可用";

        TLMsg r1 = ad.checkMsgAction(null, new TLMsg().setAction(MCP_LISTTOOLS));
        check("H-54 listTools 走 validatePersonalCall 守卫（被拒）",
                utm.calls == 1 && r1 != null && !r1.parseBoolean(RESULT, true)
                        && String.valueOf(r1.getParam("error")).contains("不可用"));
        TLMsg r2 = ad.checkMsgAction(null, new TLMsg().setAction(MCP_REFRESHTOOLS));
        check("H-54 refreshTools 走 validatePersonalCall 守卫（被拒）",
                utm.calls == 2 && r2 != null && !r2.parseBoolean(RESULT, true));
        TLMsg r3 = ad.checkMsgAction(null, new TLMsg().setAction(AGENT_GETTOOLDEFS));
        check("H-54 getToolDefs 仍走守卫（回归）",
                utm.calls == 3 && r3 != null && !r3.parseBoolean(RESULT, true));
    }

    // ======================== H-46 TLWorkflowGraphCodec 反射 ========================

    static final AtomicBoolean PROBE_INIT_RAN = new AtomicBoolean(false);

    /** 静态初始化会置位的探针类（非 TLStateReducer）：decode 不得触发其静态初始化。 */
    public static class ProbeReducer {
        static { PROBE_INIT_RAN.set(true); }
    }

    static void testGraphCodecReflection() {
        String json = "{\"nodes\":[{\"id\":\"n1\",\"module\":\"m\",\"fieldReducers\":{\"x\":\""
                + ProbeReducer.class.getName() + "\"}}],\"edges\":[]}";
        String errMsg = null;
        try {
            TLWorkflowGraphCodec.decode(json);
        } catch (IllegalArgumentException e) {
            errMsg = e.getMessage();
        }
        check("H-46 非 TLStateReducer 类名被拒（未知 reducer）",
                errMsg != null && errMsg.contains("未知 reducer"));
        check("H-46 decode 不触发非 Reducer 类静态初始化（initialize=false）",
                !PROBE_INIT_RAN.get());

        // java.lang.String 同样被拒且无异常穿透
        String json2 = "{\"nodes\":[{\"id\":\"n1\",\"module\":\"m\",\"fieldReducers\":{\"x\":\"java.lang.String\"}}],\"edges\":[]}";
        String errMsg2 = null;
        try {
            TLWorkflowGraphCodec.decode(json2);
        } catch (IllegalArgumentException e) {
            errMsg2 = e.getMessage();
        }
        check("H-46 java.lang.String 类名被拒", errMsg2 != null && errMsg2.contains("未知 reducer"));
    }

    // ======================== 工具 ========================

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
