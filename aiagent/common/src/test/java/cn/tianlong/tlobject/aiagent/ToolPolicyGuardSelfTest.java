package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.aiagent.approval.TLApprovalRequest;
import cn.tianlong.tlobject.aiagent.policy.TLSsrfPolicy;
import cn.tianlong.tlobject.aiagent.policy.ToolPolicySpec;
import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/**
 * 工具策略守卫自测（2026-12-28 守卫集中化，runnable main，无 JUnit）。
 *
 * <p>覆盖：
 * ① ToolPolicySpec 解析/覆盖（pathArgs/networkArgs/risk/domain/requiresApproval）；
 * ② TLSsrfPolicy 统一地址分类；
 * ③ TLToolExecutor toolPolicyMode=off|warn|enforce：
 *    - enforce + 声明 pathArgs（即使 pathGuard=false）越界走 path_access 审批、跨用户 DENY；
 *    - enforce + 声明 networkArgs 字面量元数据 IP / 非 http(s) → DENY；
 *    - enforce + 未声明 + 敏感参数 → policy_unclassified 审批（批准后执行 / pending 阻断 / 预批准恢复跳过）；
 *    - warn 不拦截只告警一次；off 保持旧行为（未声明不审批）。
 */
public class ToolPolicyGuardSelfTest implements TLAiAgentParamString {

    static int passed = 0, failed = 0;

    static class ApprovalStub implements IObject {
        int calls;
        int forcedCalls;
        String state = TLApprovalRequest.APPROVED;
        String lastRuleId = "";
        String lastToolName = "";
        String lastDescription = "";
        String lastOperation = "";

        @Override public String getName() { return "approvalStub"; }
        @Override public TLMsg putMsg(IObject toWho, TLMsg msg) { return null; }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            calls++;
            lastRuleId = String.valueOf(msg.getParam("ruleId", ""));
            lastToolName = String.valueOf(msg.getParam("toolName", ""));
            lastDescription = msg.getStringParam("description", "");
            lastOperation = String.valueOf(msg.getParam("operation", ""));
            if ("true".equals(String.valueOf(msg.getParam("forceApproval", "")))) forcedCalls++;
            return new TLMsg()
                    .setParam(AI_P_APPROVAL_STATE, state)
                    .setParam(AI_P_APPROVAL_ID, "ap1")
                    .setParam(AI_P_APPROVAL_REJECTREASON, "测试拒绝")
                    .setParam(AI_P_SKILLOUTPUT, TLApprovalRequest.PENDING.equals(state) ? "等待审批" : "");
        }
    }

    static class StubSkill extends TLBaseModule {
        boolean called;
        StubSkill() { super("policyGuardStubSkill"); }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            called = true;
            return createMsg().setParam(RESULT, true).setParam(AI_P_SKILLOUTPUT, "ok");
        }
    }

    /** 声明了策略的技能：pathArgs=[path], risk=write（可被 params 覆盖） */
    static class PolicySkill extends TLBaseSkill {
        boolean called;
        PolicySkill() { super("policyGuardStubSkill"); }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg execute(Object fromWho, TLMsg msg) {
            called = true;
            return createMsg().setParam(RESULT, true).setParam(AI_P_SKILLOUTPUT, "ok");
        }
        @Override protected ToolPolicySpec declaredToolPolicy() {
            return ToolPolicySpec.of(ToolPolicySpec.RISK_WRITE, List.of("path"), null);
        }
        void setParamsMap(Map<String, String> p) { params = new HashMap<>(p); }
    }

    public static void main(String[] args) throws Exception {
        testSpecAndSkillPolicy();
        testSsrfPolicy();
        Path tmp = Files.createTempDirectory("tlpolicyguard");
        String oldWs = System.getProperty(TLUserWorkspace.P_WORKSPACE_ROOT);
        try {
            System.setProperty(TLUserWorkspace.P_WORKSPACE_ROOT, tmp.toString());
            testEnforcePathGuardWithoutLegacySwitch(tmp);
            testEnforceNetworkGuard();
            testEnforceUnclassified();
            testWarnAndOff();
        } finally {
            if (oldWs != null) System.setProperty(TLUserWorkspace.P_WORKSPACE_ROOT, oldWs);
            else System.clearProperty(TLUserWorkspace.P_WORKSPACE_ROOT);
        }
        System.out.println("[ToolPolicyGuardSelfTest] pass=" + passed + " fail=" + failed);
        if (failed > 0) System.exit(1);
    }

    static void testSpecAndSkillPolicy() {
        ToolPolicySpec none = ToolPolicySpec.fromParams(new HashMap<>());
        check("1 空参数无策略（返回 null）", none == null);

        Map<String, String> p = new LinkedHashMap<>();
        p.put("pathArgs", "path, output;path");
        p.put("networkArgs", "url");
        p.put("risk", "write");
        p.put("domain", "file");
        ToolPolicySpec ps = ToolPolicySpec.fromParams(p);
        check("2 fromParams 解析 pathArgs（去重保序）",
                ps != null && ps.classified && ps.pathArgs.size() == 2
                        && ps.pathArgs.get(0).equals("path") && ps.pathArgs.get(1).equals("output"));
        check("3 fromParams 解析 networkArgs/risk/domain",
                ps != null && ps.networkArgs.equals(List.of("url"))
                        && "write".equals(ps.risk) && "file".equals(ps.domain));

        Map<String, String> onlyReq = new LinkedHashMap<>();
        onlyReq.put("requiresApproval", "false");
        check("3b 仅 requiresApproval 不能单独构成声明（返回 null）",
                ToolPolicySpec.fromParams(onlyReq) == null);
        Map<String, String> onlyReqTrue = new LinkedHashMap<>();
        onlyReqTrue.put("requiresApproval", "true");
        check("3c 仅 requiresApproval=true 同样不构成声明", ToolPolicySpec.fromParams(onlyReqTrue) == null);

        PolicySkill sk = new PolicySkill();
        ToolPolicySpec d = sk.getToolPolicy();
        check("4 技能默认声明生效（classified + pathArgs=[path] + risk=write）",
                d.classified && d.pathArgs.equals(List.of("path")) && "write".equals(d.risk));

        Map<String, String> ov = new LinkedHashMap<>();
        ov.put("pathArgs", "source,target");
        ov.put("risk", "read");
        sk.setParamsMap(ov);
        ToolPolicySpec o = sk.getToolPolicy();
        check("5 配置覆盖默认声明（pathArgs/risk 被替换）",
                o.pathArgs.equals(List.of("source", "target")) && "read".equals(o.risk)
                        && o.classified);

        Map<String, String> clr = new LinkedHashMap<>();
        clr.put("pathArgs", "");
        sk.setParamsMap(clr);
        ToolPolicySpec cleared = sk.getToolPolicy();
        check("6 显式空 pathArgs 清空默认声明（仍 classified）",
                cleared.classified && cleared.pathArgs.isEmpty());
    }

    static void testSsrfPolicy() throws Exception {
        check("7 始终拒绝 169.254.169.254",
                TLSsrfPolicy.isAlwaysBlocked(InetAddress.getByName("169.254.169.254")));
        check("8 始终拒绝阿里云 100.100.100.200",
                TLSsrfPolicy.isAlwaysBlocked(InetAddress.getByName("100.100.100.200")));
        check("9 始终拒绝 AWS IPv6 fd00:ec2::254",
                TLSsrfPolicy.isAlwaysBlocked(InetAddress.getByName("fd00:ec2::254")));
        check("10 严格模式拒环回/CGNAT（宽松模式不拒）",
                TLSsrfPolicy.isPrivateOrLoopback(InetAddress.getByName("127.0.0.1"))
                        && TLSsrfPolicy.isPrivateOrLoopback(InetAddress.getByName("100.64.0.1"))
                        && !TLSsrfPolicy.isAlwaysBlocked(InetAddress.getByName("100.64.0.1")));
        check("11 checkUrlLiteral 拦元数据 IP 与非 http(s)",
                TLSsrfPolicy.checkUrlLiteral("http://169.254.169.254/latest") != null
                        && TLSsrfPolicy.checkUrlLiteral("file:///etc/passwd") != null
                        && TLSsrfPolicy.checkUrlLiteral("https://example.com/a") == null
                        && TLSsrfPolicy.checkUrlLiteral("http://127.0.0.1:8080/x") == null);
        // 2026-12-29：非 ASCII/含空格 URL 不误杀（旧实现严格 URI 解析失败直接拒绝合法 URL）
        check("11b 非 ASCII/含空格 URL 宽容解析不误杀",
                TLSsrfPolicy.checkUrlLiteral("http://example.com/我的 文档.docx") == null
                        && TLSsrfPolicy.checkUrlResolved("http://169.254.169.254/x") != null);
        // IPv4-compatible IPv6（::x.x.x.x）覆盖
        try {
            check("11c IPv4-compatible ::169.254.169.254 始终拒绝、::127.0.0.1 严格拒绝",
                    TLSsrfPolicy.isAlwaysBlocked(java.net.InetAddress.getByName("::169.254.169.254"))
                            && TLSsrfPolicy.isPrivateOrLoopback(java.net.InetAddress.getByName("::127.0.0.1")));
        } catch (Exception e) {
            check("11c IPv4-compatible ::169.254.169.254 始终拒绝、::127.0.0.1 严格拒绝", false);
        }
        // 2026-12-30 审计 H1：WHATWG 数字 IP 写法（hex/八进制/单整数/省略段）按 WHATWG IPv4 解析，
        // Chromium 会把它归一化成 169.254.169.254，必须在字面量层拦截
        check("11d WHATWG 数字主机写法统一拦截（hex/八进制/单整数/省略段/尾点/映射/百分号编码）",
                TLSsrfPolicy.checkUrlLiteral("http://0xa9fea9fe/latest") != null
                        && TLSsrfPolicy.checkUrlLiteral("http://0xA9FEA9FE/") != null
                        && TLSsrfPolicy.checkUrlLiteral("http://0251.0376.0251.0376/") != null
                        && TLSsrfPolicy.checkUrlLiteral("http://2852039166/") != null
                        && TLSsrfPolicy.checkUrlLiteral("http://169.254.43518/") != null
                        && TLSsrfPolicy.checkUrlLiteral("http://169.254.169.254./") != null
                        && TLSsrfPolicy.checkUrlLiteral("http://[::ffff:169.254.169.254]/") != null
                        && TLSsrfPolicy.checkUrlLiteral("http://169.254.169.%32%35%34/") != null
                        && TLSsrfPolicy.checkUrlResolved("http://0xa9fea9fe/") != null);
        // 形似数字/IP 但按 WHATWG 解析不出 → fail-closed（Chromium 判 URL 非法；不能按域名 DNS 放行）
        check("11e 数字形式无法解析 fail-closed",
                TLSsrfPolicy.checkUrlLiteral("http://1.2.3.4.5/") != null
                        && TLSsrfPolicy.checkUrlLiteral("http://abc.0x1/") != null
                        && TLSsrfPolicy.checkUrlLiteral("http://256.1.1.1/") != null);
        InetAddress singleInt = TLSsrfPolicy.parseIpLiteral("2130706433");
        InetAddress hexShort = TLSsrfPolicy.parseIpLiteral("0x7f.1");
        check("11f 合法数字主机解析为对应 IPv4（非禁止段字面量放行）",
                singleInt != null && "127.0.0.1".equals(singleInt.getHostAddress())
                        && hexShort != null && "127.0.0.1".equals(hexShort.getHostAddress())
                        && TLSsrfPolicy.checkUrlLiteral("http://2130706433/") == null
                        && TLSsrfPolicy.checkUrlLiteral("http://example.com:8080/a") == null);
        // 2026-12-31 审计 M1：全角数字/全角句点/表意句号 host（Chromium 按 UTS46 归一化成 169.254.169.254）
        String fwHost = "１６９.２５４.１６９.２５４";
        check("11g 全角数字/全角句点/表意句号 host 归一化后拦截",
                TLSsrfPolicy.checkUrlLiteral("http://" + fwHost + "/") != null
                        && TLSsrfPolicy.checkUrlLiteral("http://169。254。169。254/") != null
                        && TLSsrfPolicy.checkUrlLiteral("http://169．254．169．254/") != null);
        // 带空格路径让 URI 解析失败走 java.net.URL 回退：全角 host 经归一化后仍须拦截
        check("11h URI 失败回退 URL 解析的全角 host 仍拦截",
                TLSsrfPolicy.checkUrlLiteral("http://" + fwHost + "/a b") != null);
        check("11i 含 TAB/LF/CR 控制字符的 URL 拒绝（WHATWG 会剥离这些字符）",
                TLSsrfPolicy.checkUrlLiteral("http://169.254.169.254\t/") != null
                        && TLSsrfPolicy.checkUrlLiteral("http://169.254.\t169.254/") != null
                        && TLSsrfPolicy.checkUrlLiteral("http://169.254.169.254\r\n/") != null);
        check("11j 普通 ASCII 主机仍放行（无误杀）",
                TLSsrfPolicy.checkUrlLiteral("http://example.com/a") == null
                        && TLSsrfPolicy.hostResolvable("169.254.169.254")
                        && !TLSsrfPolicy.hostResolvable("no-such-host.invalid"));
    }

    static void testEnforcePathGuardWithoutLegacySwitch(Path tmp) throws Exception {
        Path outside = tmp.resolve("outside.txt").toAbsolutePath().normalize();
        Path inside = tmp.resolve("alice/a.txt").toAbsolutePath().normalize();

        // pathGuard=false 但 enforce + 已声明 pathArgs：仍做路径守卫
        ApprovalStub approval = new ApprovalStub();
        approval.state = TLApprovalRequest.PENDING;
        StubSkill skill = new StubSkill();
        Result r = run(approval, skill, policyPaths(), 2, false, "",
                "my_writer", argsMap("path", outside.toString()));
        check("12 enforce + 声明 pathArgs 越界触发 path_access 审批（无需 legacy pathGuard）",
                approval.forcedCalls == 1 && "path_access".equals(approval.lastRuleId)
                        && !skill.called && TLApprovalRequest.PENDING.equals(r.resultState));

        // workspace 内放行
        approval = new ApprovalStub();
        skill = new StubSkill();
        r = run(approval, skill, policyPaths(), 2, false, "", "my_writer",
                argsMap("path", inside.toString()));
        check("13 enforce 路径守卫：workspace 内放行（只过静态审批）",
                skill.called && approval.forcedCalls == 0);

        // 跨用户硬拒（DENY，不弹审批）
        approval = new ApprovalStub();
        skill = new StubSkill();
        r = run(approval, skill, policyPaths(), 2, false, "", "my_writer",
                argsMap("path", tmp.resolve("bob/b.txt").toAbsolutePath().normalize().toString()));
        check("14 enforce 路径守卫：跨用户直接拒绝且不执行",
                !skill.called && approval.calls == 0 && r.output.contains("路径访问被拒绝"));
    }

    static void testEnforceNetworkGuard() throws Exception {
        ApprovalStub approval = new ApprovalStub();
        StubSkill skill = new StubSkill();
        Result r = run(approval, skill, policyNet(), 2, false, "", "my_fetcher",
                argsMap("url", "http://169.254.169.254/latest/meta-data/"));
        check("15 enforce 网络守卫：元数据 IP 直接拒绝",
                !skill.called && r.output.contains("网络访问被拒绝"));

        approval = new ApprovalStub();
        skill = new StubSkill();
        r = run(approval, skill, policyNet(), 2, false, "", "my_fetcher",
                argsMap("url", "file:///C:/Windows/win.ini"));
        check("16 enforce 网络守卫：非 http(s) 拒绝", !skill.called && r.output.contains("网络访问被拒绝"));

        approval = new ApprovalStub();
        skill = new StubSkill();
        r = run(approval, skill, policyNet(), 2, false, "", "my_fetcher",
                argsMap("url", "https://example.com/page"));
        check("17 enforce 网络守卫：合法 https 放行", skill.called);
    }

    static void testEnforceUnclassified() throws Exception {
        // 未声明 + 敏感参数 → policy_unclassified 强制审批
        ApprovalStub approval = new ApprovalStub();
        approval.state = TLApprovalRequest.PENDING;
        StubSkill skill = new StubSkill();
        Result r = run(approval, skill, null, 2, false, "", "mystery_tool",
                argsMap("path", "/tmp/x", "mode", "w"));
        check("18 enforce 未声明+敏感参数 → policy_unclassified 审批（pending 阻断；ruleId 按工具成键）",
                approval.forcedCalls == 1
                        && "policy_unclassified:mystery_tool".equals(approval.lastRuleId)
                        && "mystery_tool".equals(approval.lastToolName)
                        && !skill.called && TLApprovalRequest.PENDING.equals(r.resultState));

        approval = new ApprovalStub();
        skill = new StubSkill();
        r = run(approval, skill, null, 2, false, "", "mystery_tool",
                argsMap("path", "/tmp/x"));
        check("19 policy_unclassified 批准后执行", skill.called && approval.forcedCalls == 1);

        // 预批准恢复（origin=policy_unclassified）：跳过 policy 审批，静态审批仍评估
        approval = new ApprovalStub();
        skill = new StubSkill();
        r = run(approval, skill, null, 2, true, "policy_unclassified", "mystery_tool",
                argsMap("path", "/tmp/x"));
        check("20 预批准恢复跳过 policy_unclassified（静态门禁仍评估一次）",
                skill.called && approval.forcedCalls == 0 && approval.calls == 1);

        // 未声明 + 无敏感参数 → 不触发审批
        approval = new ApprovalStub();
        skill = new StubSkill();
        r = run(approval, skill, null, 2, false, "", "plain_tool", argsMap("query", "hello"));
        check("21 enforce 未声明+无敏感参数正常执行（不额外审批）",
                skill.called && approval.forcedCalls == 0);

        // 嵌套 + camelCase 敏感键（旧实现只看顶层键、漏 outputPath/scriptPath 变体）
        ApprovalStub nestedAppr = new ApprovalStub();
        nestedAppr.state = TLApprovalRequest.PENDING;
        StubSkill nestedSkill = new StubSkill();
        Result nestedR = run(nestedAppr, nestedSkill, null, 2, false, "", "nested_tool",
                argsMap("params", argsMap("outputPath", "/tmp/x")));
        check("21b enforce 嵌套+camelCase 敏感参数触发 policy 审批",
                nestedAppr.forcedCalls == 1 && !nestedSkill.called
                        && nestedAppr.lastDescription.contains("params.outputPath"));

        // 2026-12-30 审计：List 内 Map 与更深层嵌套不能绕过 policy_unclassified
        ApprovalStub listAppr = new ApprovalStub();
        listAppr.state = TLApprovalRequest.PENDING;
        StubSkill listSkill = new StubSkill();
        List<Object> fileItems = new ArrayList<>();
        fileItems.add(argsMap("path", "/tmp/a.txt"));
        Result listR = run(listAppr, listSkill, null, 2, false, "", "batch_tool",
                argsMap("files", fileItems));
        check("21d enforce List 内 Map 的敏感参数触发 policy 审批",
                listAppr.forcedCalls == 1 && !listSkill.called
                        && listAppr.lastDescription.contains("files[0].path"));
        if (!listAppr.lastDescription.contains("files[0].path"))
            System.out.println("    desc=" + listAppr.lastDescription);

        ApprovalStub deepAppr = new ApprovalStub();
        deepAppr.state = TLApprovalRequest.PENDING;
        StubSkill deepSkill = new StubSkill();
        Result deepR = run(deepAppr, deepSkill, null, 2, false, "", "deep_tool",
                argsMap("a", argsMap("b", argsMap("c", argsMap("scriptPath", "/tmp/x.sh")))));
        check("21e enforce 深层嵌套（depth=3）敏感参数触发 policy 审批",
                deepAppr.forcedCalls == 1 && !deepSkill.called
                        && deepAppr.lastDescription.contains("a.b.c.scriptPath"));
        if (!deepAppr.lastDescription.contains("a.b.c.scriptPath"))
            System.out.println("    desc=" + deepAppr.lastDescription);

        // 2026-12-31 审计 H2：深度 >4 与自引用 Map 不得绕过 policy_unclassified
        ApprovalStub deep5Appr = new ApprovalStub();
        deep5Appr.state = TLApprovalRequest.PENDING;
        StubSkill deep5Skill = new StubSkill();
        Map<String, Object> d5 = argsMap("path", "/etc/passwd");
        for (int i = 0; i < 5; i++) d5 = argsMap("n", d5);
        Result deep5R = run(deep5Appr, deep5Skill, null, 2, false, "", "deep5_tool", d5);
        check("21f enforce 第 5 层嵌套敏感参数仍触发 policy 审批（旧实现 depth>4 静默放过）",
                deep5Appr.forcedCalls == 1 && !deep5Skill.called);
        if (deep5Appr.forcedCalls != 1)
            System.out.println("    desc=" + deep5Appr.lastDescription);

        ApprovalStub cycleAppr = new ApprovalStub();
        cycleAppr.state = TLApprovalRequest.PENDING;
        StubSkill cycleSkill = new StubSkill();
        Map<String, Object> cycle = new HashMap<>();
        cycle.put("self", cycle);
        cycle.put("path", "/etc/passwd");
        run(cycleAppr, cycleSkill, null, 2, false, "", "cycle_tool", cycle);
        check("21g 自引用 Map 不栈溢出且仍触发 policy 审批",
                cycleAppr.forcedCalls == 1 && !cycleSkill.called);

        // 审批恢复来源按 ruleId 三分支（旧实现只认 path_access，policy_unclassified 被当 static）
        check("21c approvalResumeOrigin 按 ruleId 三分支",
                "path_access".equals(TLAiAgent.approvalResumeOrigin(new TLMsg().setParam("ruleId", "path_access")))
                        && "policy_unclassified".equals(TLAiAgent.approvalResumeOrigin(
                                new TLMsg().setParam("ruleId", "policy_unclassified:mystery_tool")))
                        && "static".equals(TLAiAgent.approvalResumeOrigin(new TLMsg().setParam("ruleId", "my_rule"))));
    }

    static void testWarnAndOff() throws Exception {
        // warn：不拦截，仅告警一次
        ApprovalStub approval = new ApprovalStub();
        StubSkill skill = new StubSkill();
        Result r = run(approval, skill, null, 1, false, "", "mystery_tool",
                argsMap("path", "/tmp/x"));
        check("22 warn 模式不拦截但告警一次（policy missing）",
                skill.called && approval.forcedCalls == 0
                        && r.output.contains("tool policy missing"));

        ApprovalStub nAppr = new ApprovalStub();
        StubSkill nSkill = new StubSkill();
        Result nR = run(nAppr, nSkill, null, 1, false, "", "nested_warn_tool",
                argsMap("params", argsMap("scriptPath", "/tmp/a.sh")));
        check("22b warn 模式识别嵌套+camelCase 敏感键",
                nR.output.contains("tool policy missing")
                        && nR.output.contains("params.scriptPath"));

        // off：未声明敏感参数不审批（与旧版一致）
        approval = new ApprovalStub();
        skill = new StubSkill();
        r = run(approval, skill, null, 0, false, "", "mystery_tool",
                argsMap("path", "/tmp/x"));
        check("23 off 模式保持旧行为", skill.called && approval.forcedCalls == 0);
    }

    // ======================== helpers ========================

    static ToolPolicySpec policyPaths() {
        return ToolPolicySpec.of(ToolPolicySpec.RISK_WRITE, List.of("path"), null);
    }

    static ToolPolicySpec policyNet() {
        return ToolPolicySpec.of(ToolPolicySpec.RISK_WRITE, null, List.of("url"), "net", false);
    }

    static class Result {
        boolean moduleCalled;
        boolean latchZero;
        String resultState = "";
        String output = "";
    }

    @SuppressWarnings("unchecked")
    static Result run(ApprovalStub approval, StubSkill skill, ToolPolicySpec policy,
                      int toolPolicyMode, boolean preApproved, String approvalOrigin,
                      String functionName, Map<String, Object> args) throws Exception {
        List<String> logs = new ArrayList<>();
        TLToolExecutor ex = new TLToolExecutor("policyGuardSelfTest") {
            @Override public void putLog(String content, LogLevel logLevel) { logs.add(content); }
            @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
        };
        if (approval != null) setField(ex, "approvalModule", approval);
        setField(ex, "pathGuard", false);
        setField(ex, "toolPolicyMode", toolPolicyMode);
        // 清掉告警去重集合，保证每个用例独立
        Object warned = getField(ex, "policyWarnedFns");
        if (warned instanceof java.util.Set) ((java.util.Set<?>) warned).clear();

        CountDownLatch latch = new CountDownLatch(1);
        Class<?> esCls = Class.forName("cn.tianlong.tlobject.aiagent.TLToolExecutor$ExecutionState");
        Constructor<?> ctor = esCls.getDeclaredConstructor(String.class, String.class, CountDownLatch.class);
        ctor.setAccessible(true);
        Object state = ctor.newInstance("exec1", "sess1", latch);
        Field totalF = esCls.getDeclaredField("total");
        totalF.setAccessible(true);
        totalF.setInt(state, 1);
        Map<String, Object> states = (Map<String, Object>) getField(ex, "states");
        states.put("exec1", state);

        TLToolExecutor.ToolTask task = new TLToolExecutor.ToolTask(
                "call1", skill, SKILL_EXECUTE, new LinkedHashMap<>(args));
        task.functionName = functionName;
        task.policy = policy;

        TLMsg execMsg = new TLMsg()
                .setParam("_task", task)
                .setParam("_idx", 0)
                .setSystemParam("executionId", "exec1")
                .setSystemParam(AI_P_SESSIONID, "sess1")
                .setSystemParam("userId", "alice")
                .setSystemParam("rootSessionId", "sess1")
                .setSystemParam(AI_P_ROUNDID, "round1");
        if (preApproved) {
            execMsg.setSystemParam(AI_P_APPROVAL_DECISION, TLApprovalRequest.APPROVED);
            if (approvalOrigin != null && !approvalOrigin.isEmpty())
                execMsg.setSystemParam(AI_P_APPROVAL_ORIGIN, approvalOrigin);
        }
        Method doExec = TLToolExecutor.class.getDeclaredMethod("doToolExec", Object.class, TLMsg.class);
        doExec.setAccessible(true);
        doExec.invoke(ex, null, execMsg);

        Result r = new Result();
        r.moduleCalled = skill.called;
        r.latchZero = latch.getCount() == 0;
        Map<?, ?> results = (Map<?, ?>) getField(state, "results");
        TLToolExecutor.ToolResult tr = (TLToolExecutor.ToolResult) results.get(0);
        r.resultState = tr == null ? "" : tr.state;
        r.output = tr == null ? "" : tr.output;
        // warn 告警用例：把日志挂到 result 便于断言（利用 output 追加）
        if ((toolPolicyMode == 1) && !logs.isEmpty()) {
            for (String l : logs) if (l != null && l.contains("tool policy missing")) r.output += "|LOG:" + l;
        }
        return r;
    }

    static Map<String, Object> argsMap(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    static Object getField(Object o, String name) throws Exception {
        return findField(o.getClass(), name).get(o);
    }

    static void setField(Object o, String name, Object value) throws Exception {
        findField(o.getClass(), name).set(o, value);
    }

    static Field findField(Class<?> cls, String name) throws NoSuchFieldException {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) { }
        }
        throw new NoSuchFieldException(name);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) passed++; else failed++;
    }
}
