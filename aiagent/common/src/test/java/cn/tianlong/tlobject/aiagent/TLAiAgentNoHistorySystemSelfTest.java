package cn.tianlong.tlobject.aiagent;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * noHistory 模式 system 提示词自测（runnable main，无 JUnit——仓库惯例）。
 *
 * <p>背景（2026-12-15）：poemWorkflow 节点配了 noHistory="true" + systemMessage，
 * 但 trace 显示请求里只有 user 消息——noHistory 分支直接 new ArrayList<>() 绕过 context，
 * 默认 system 提示词从未发给模型（task 前缀掩盖了大部分影响）。
 * 修复：noHistory 分支改为 withContextSystem(new ArrayList<>())，保留默认 system。
 * 失败退出码 1。
 */
public class TLAiAgentNoHistorySystemSelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    static class ProbeAgent extends TLAiAgent {
        ProbeAgent() {
            super("noHistorySystemProbe");
        }

        void installDefaultSystem(String sys) {
            HashMap<String, String> cfg = new HashMap<>();
            cfg.put("defaultSystemMessage", sys);
            this.modulesParams.put(this.contextModuleName, cfg);
        }
    }

    public static void main(String[] args) throws Exception {
        Method withContextSystem = TLAiAgent.class.getDeclaredMethod(
                "withContextSystem", List.class);
        withContextSystem.setAccessible(true);

        ProbeAgent configured = new ProbeAgent();
        configured.installDefaultSystem("你是评审委员会主席，禁止创作新诗。");
        @SuppressWarnings("unchecked")
        List<TLConversationHistory> h1 =
                (List<TLConversationHistory>) withContextSystem.invoke(configured, new ArrayList<>());
        check("1 空历史（noHistory 路径）带上默认 system 提示词",
                h1.size() == 1
                        && h1.get(0).getRole() == TLConversationHistory.Role.system
                        && h1.get(0).getContent().contains("评审委员会主席"));

        ProbeAgent blank = new ProbeAgent();
        blank.installDefaultSystem("   ");
        @SuppressWarnings("unchecked")
        List<TLConversationHistory> h2 =
                (List<TLConversationHistory>) withContextSystem.invoke(blank, new ArrayList<>());
        check("2 未配置/空白 system 时不额外插入 system", h2.isEmpty());

        // 与 noHistory 构造等价：system 在头，用户消息追加在后
        List<TLConversationHistory> h3 = new ArrayList<>(h1);
        h3.add(new TLConversationHistory(TLConversationHistory.Role.user, "请评审"));
        check("3 system 在头部、用户消息在后",
                h3.size() == 2 && h3.get(0).getRole() == TLConversationHistory.Role.system
                        && h3.get(1).getRole() == TLConversationHistory.Role.user);

        System.out.println("[TLAiAgentNoHistorySystemSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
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
