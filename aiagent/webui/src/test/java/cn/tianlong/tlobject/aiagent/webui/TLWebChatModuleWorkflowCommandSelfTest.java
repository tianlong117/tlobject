package cn.tianlong.tlobject.aiagent.webui;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * WebUI `/api/command` 转发契约自测（runnable main，无 JUnit）。
 *
 * <p>核心守护：经 WebUI 转发到 agentService 的命令必须把登录 userId **同时**写进
 * args 与 systemArgs——工作流断点命令的归属校验只读 systemArgs，只写 args 会导致
 * list 空结果 / resume forbidden。另固定：客户端 params 伪造 userId 被登录态覆盖、
 * 普通 action 行为不变、内部管理 action 不可经此通道。
 */
public class TLWebChatModuleWorkflowCommandSelfTest {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        workflowCarriesUserIdInSystemArgs();
        clientForgedUserIdOverridden();
        normalActionStillForwarded();
        responseMapping();
        internalAdminActionsBlocked();

        System.out.println("\n结果: 通过=" + passed + ", 失败=" + failed);
        if (failed > 0) System.exit(1);
    }

    private static void workflowCarriesUserIdInSystemArgs() {
        TestModule m = new TestModule();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("sub", "list");
        params.put("threadId", "t1");
        params.put("module", "aiagent_master:poemWorkflow");
        params.put("status", "INTERRUPTED");
        params.put("limit", 10);

        m.handleCommand("u7", "workflow", params);

        check("转发 action=workflow", m.captured != null
                && "workflow".equals(m.captured.getAction()));
        check("args userId=登录用户", m.captured != null
                && "u7".equals(m.captured.getStringParam("userId", "")));
        check("systemArgs userId=登录用户（工作流归属校验依赖）", m.captured != null
                && "u7".equals(m.captured.getSystemParam("userId", "")));
        check("业务参数透传", m.captured != null
                && "list".equals(m.captured.getStringParam("sub", ""))
                && "t1".equals(m.captured.getStringParam("threadId", ""))
                && "aiagent_master:poemWorkflow".equals(m.captured.getStringParam("module", ""))
                && "INTERRUPTED".equals(m.captured.getStringParam("status", ""))
                && m.captured.getIntParam("limit", 0) == 10);
    }

    private static void clientForgedUserIdOverridden() {
        TestModule m = new TestModule();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("sub", "resume");
        params.put("threadId", "t2");
        params.put("userId", "attacker");
        m.handleCommand("u7", "workflow", params);
        check("伪造 args userId 被登录态覆盖", m.captured != null
                && "u7".equals(m.captured.getStringParam("userId", "")));
        check("伪造 systemArgs 无入口（仍为登录态）", m.captured != null
                && "u7".equals(m.captured.getSystemParam("userId", "")));
    }

    private static void normalActionStillForwarded() {
        TestModule m = new TestModule();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("sub", "list");
        m.handleCommand("u7", "tasks", params);
        check("普通 action 照常转发", m.captured != null && "tasks".equals(m.captured.getAction()));
        check("普通 action 双通道 userId 一致（不回退行为）", m.captured != null
                && "u7".equals(m.captured.getStringParam("userId", ""))
                && "u7".equals(m.captured.getSystemParam("userId", "")));
    }

    private static void responseMapping() {
        TestModule m = new TestModule();
        m.response = new TLMsg().setParam("success", true).setParam("message", "ok-msg")
                .setParam("data", List.of(Map.of("thread_id", "t1")));
        Map<String, Object> ok = m.handleCommand("u7", "workflow", Map.of("sub", "list"));
        check("success/message/data 映射", Boolean.TRUE.equals(ok.get("success"))
                && "ok-msg".equals(ok.get("message")) && ok.get("data") instanceof List);

        TestModule err = new TestModule();
        err.response = new TLMsg().setParam("success", false).setParam("error", "boom");
        Map<String, Object> bad = err.handleCommand("u7", "workflow", Map.of("sub", "resume"));
        check("error 透传", Boolean.FALSE.equals(bad.get("success"))
                && "boom".equals(bad.get("error")));

        TestModule nul = new TestModule();
        nul.response = null;
        Map<String, Object> none = nul.handleCommand("u7", "workflow", Map.of("sub", "list"));
        check("null 响应提示", Boolean.FALSE.equals(none.get("success"))
                && String.valueOf(none.get("error")).contains("无响应"));

        TestModule thrown = new TestModule();
        thrown.thrown = new RuntimeException("kaput");
        Map<String, Object> ex = thrown.handleCommand("u7", "workflow", Map.of("sub", "list"));
        check("转发异常提示", Boolean.FALSE.equals(ex.get("success"))
                && String.valueOf(ex.get("error")).contains("异常"));
    }

    private static void internalAdminActionsBlocked() {
        TestModule m = new TestModule();
        Map<String, Object> r = m.handleCommand("u7", "purgeUser", Map.of("userId", "u1"));
        check("内部管理 action 拒绝", Boolean.FALSE.equals(r.get("success"))
                && m.captured == null);
    }

    // ======================== 测试替身 ========================

    static class TestModule extends TLWebChatModule {
        TLMsg captured;
        TLMsg response = new TLMsg().setParam("success", true).setParam("message", "ok");
        RuntimeException thrown;

        TestModule() { super("wfCmdSelfTest"); }

        @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
            if ("agentService".equals(moduleName)) {
                captured = msg;
                if (thrown != null) throw thrown;
                return response;
            }
            return super.putMsg(moduleName, msg);
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("  ✓ " + name);
        } else {
            failed++;
            System.out.println("  ✗ " + name);
        }
    }
}
