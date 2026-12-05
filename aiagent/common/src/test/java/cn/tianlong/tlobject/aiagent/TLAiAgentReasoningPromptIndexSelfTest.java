package cn.tianlong.tlobject.aiagent;

import java.util.ArrayList;
import java.util.List;

/**
 * prompt 推理模式注入 system 后的本轮增量起点自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P0-6）：prepareHistory 先算 msgStartIdx（指向本轮 user），
 * 之后在 history[0] 插入推理 system，列表整体后移但索引未 +1 —— 本轮落盘增量多取一条
 * 上一轮消息（首轮则把 system 算进增量）；buildSendList 的 roundQuestionAt 也会因
 * 起点不再指向 user 而失去"恒保留本轮提问"的锚定。
 *
 * <p>失败以退出码 1 结束。
 */
public class TLAiAgentReasoningPromptIndexSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        List<TLFunctionDefinition> defs = new ArrayList<>();
        defs.add(new TLFunctionDefinition("todo", "任务清单", null));

        // 1) 首轮：没有 system → 在 0 插入，本轮起点必须后移
        List<TLConversationHistory> first = new ArrayList<>();
        first.add(new TLConversationHistory(TLConversationHistory.Role.user, "首轮问题"));
        int idx = TLAiAgent.injectReasoningPrompt(first, "prompt", defs, 0);
        check("首轮：注入后起点 +1", idx == 1);
        check("首轮：system 在第 0 条且内容含推理规则",
                first.size() == 2
                        && first.get(0).getRole() == TLConversationHistory.Role.system
                        && first.get(0).getContent().contains("推理规则"));
        check("首轮：增量只含本轮 user（不含 system）",
                delta(first, idx).size() == 1
                        && delta(first, idx).get(0).getRole() == TLConversationHistory.Role.user);

        // 2) 非首轮：history 末尾是上一轮 assistant，本轮 user 在 msgStartIdx
        List<TLConversationHistory> later = new ArrayList<>();
        later.add(new TLConversationHistory(TLConversationHistory.Role.assistant, "上一轮回答"));
        later.add(new TLConversationHistory(TLConversationHistory.Role.user, "本轮问题"));
        idx = TLAiAgent.injectReasoningPrompt(later, "prompt", defs, 1);
        check("非首轮：注入后起点 +1", idx == 2);
        check("非首轮：增量不再包含上一轮 assistant",
                delta(later, idx).size() == 1
                        && delta(later, idx).get(0).getRole() == TLConversationHistory.Role.user);

        // 3) 已有 system：追加到既有 system，不插入、起点不变
        List<TLConversationHistory> withSystem = new ArrayList<>();
        withSystem.add(new TLConversationHistory(TLConversationHistory.Role.system, "基础设定"));
        withSystem.add(new TLConversationHistory(TLConversationHistory.Role.user, "问题"));
        idx = TLAiAgent.injectReasoningPrompt(withSystem, "prompt", defs, 1);
        check("已有 system：起点不变", idx == 1);
        check("已有 system：规则追加到首条 system",
                withSystem.size() == 2
                        && withSystem.get(0).getContent().startsWith("基础设定")
                        && withSystem.get(0).getContent().contains("推理规则"));

        // 4) 幂等：context 会把注入后的 system 存回，下一轮不得再追加一份
        List<TLConversationHistory> twice = new ArrayList<>();
        twice.add(new TLConversationHistory(TLConversationHistory.Role.system, "基础设定"));
        twice.add(new TLConversationHistory(TLConversationHistory.Role.user, "问题"));
        TLAiAgent.injectReasoningPrompt(twice, "prompt", defs, 1);
        int idxTwice = TLAiAgent.injectReasoningPrompt(twice, "prompt", defs, 1);
        check("重复调用只注入一份推理规则",
                idxTwice == 1 && count(twice.get(0).getContent(), "## 推理规则") == 1);

        // 5) 非 prompt / 无工具：不注入、起点不变
        List<TLConversationHistory> off = new ArrayList<>();
        off.add(new TLConversationHistory(TLConversationHistory.Role.user, "问题"));
        check("reasoningMode=off 不注入", TLAiAgent.injectReasoningPrompt(off, "off", defs, 0) == 0
                && off.size() == 1);
        check("无工具不注入", TLAiAgent.injectReasoningPrompt(off, "prompt", new ArrayList<>(), 0) == 0
                && off.size() == 1);

        System.out.println("[TLAiAgentReasoningPromptIndexSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static int count(String s, String sub) {
        int n = 0, i = 0;
        while (s != null && (i = s.indexOf(sub, i)) >= 0) { n++; i += sub.length(); }
        return n;
    }

    static List<TLConversationHistory> delta(List<TLConversationHistory> h, int start) {
        return start >= h.size() ? new ArrayList<>() : new ArrayList<>(h.subList(start, h.size()));
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
