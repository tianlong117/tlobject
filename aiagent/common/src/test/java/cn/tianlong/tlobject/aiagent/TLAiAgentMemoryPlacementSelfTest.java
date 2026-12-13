package cn.tianlong.tlobject.aiagent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * 记忆召回位置回归测试（runnable main，无 JUnit——仓库惯例）。
 * 2026-12-13 真机事故：8 汉堡 9 披萨询价完成后，记忆块被放在消息列表末尾（工具结果之后），
 * 模型把记忆里旧的"再来两首爱情诗"当成当前指令，同轮又调 poemWorkflow 答非所问。
 * 断言：记忆 system 永远位于头部连续 system 块内，不能在对话末尾。
 * 失败退出码 1。
 */
public class TLAiAgentMemoryPlacementSelfTest {
    static int pass = 0, fail = 0;
    static final String MEMORY_MARK = "以下是你过往的历史记忆";

    public static void main(String[] args) {
        TLAiAgent agent = new TLAiAgent("memoryPlacementTest");

        // 场景 1：工具循环中——最后一条是 tool 结果（事故现场）
        List<TLConversationHistory> hist = new ArrayList<>();
        hist.add(new TLConversationHistory(TLConversationHistory.Role.system, "主系统提示"));
        int roundIdx = hist.size();
        hist.add(new TLConversationHistory(TLConversationHistory.Role.user, "来8个汉堡9个披萨"));
        hist.add(assistantWithCall("c1", "priceTeam"));
        hist.add(new TLConversationHistory("c1", "priceTeam", "询价结果：合计 43 元"));
        hist.add(assistantWithCall("c2", "todo"));
        hist.add(new TLConversationHistory("c2", "todo", "任务清单（2 项：2 完成）"));
        List<TLConversationHistory> send = agent.buildSendList(hist,
                MEMORY_MARK + "，仅作参考。\n- 好的，再来两首爱情诗 → 两首爱情诗……", roundIdx, null);

        int memIdx = indexOfMemory(send);
        int firstNonSystem = leadingSystemEnd(send);
        check("1 记忆 system 已注入", memIdx >= 0);
        check("2 记忆位于头部连续 system 块内", memIdx >= 0 && memIdx < firstNonSystem);
        check("3 记忆不在发送视图末尾",
                !send.isEmpty() && send.get(send.size() - 1).getRole() != TLConversationHistory.Role.system);
        check("4 记忆位于主 system 之后", memIdx > 0);

        // 场景 2：最后一条是 user 提问——提问仍保持最后，记忆在头部
        List<TLConversationHistory> hist2 = new ArrayList<>();
        hist2.add(new TLConversationHistory(TLConversationHistory.Role.system, "主系统提示"));
        hist2.add(new TLConversationHistory(TLConversationHistory.Role.user, "上一轮问题"));
        hist2.add(new TLConversationHistory(TLConversationHistory.Role.assistant, "上一轮回答"));
        int roundIdx2 = hist2.size();
        hist2.add(new TLConversationHistory(TLConversationHistory.Role.user, "来8个汉堡9个披萨"));
        List<TLConversationHistory> send2 = agent.buildSendList(hist2, MEMORY_MARK + "，旧任务……", roundIdx2, null);
        check("5 最后一条用户提问保持最后",
                !send2.isEmpty() && send2.get(send2.size() - 1).getRole() == TLConversationHistory.Role.user
                        && "来8个汉堡9个披萨".equals(send2.get(send2.size() - 1).getContent()));
        int memIdx2 = indexOfMemory(send2);
        check("6 记忆仍在头部 system 块内", memIdx2 >= 0 && memIdx2 < leadingSystemEnd(send2));

        System.out.println("[TLAiAgentMemoryPlacementSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static TLConversationHistory assistantWithCall(String id, String name) {
        List<TLToolCall> calls = new ArrayList<>();
        calls.add(new TLToolCall(id, name, new HashMap<>()));
        return new TLConversationHistory(TLConversationHistory.Role.assistant, calls);
    }

    static int indexOfMemory(List<TLConversationHistory> list) {
        for (int i = 0; i < list.size(); i++) {
            TLConversationHistory h = list.get(i);
            if (h.getRole() == TLConversationHistory.Role.system
                    && h.getContent() != null && h.getContent().startsWith(MEMORY_MARK))
                return i;
        }
        return -1;
    }

    static int leadingSystemEnd(List<TLConversationHistory> list) {
        int i = 0;
        while (i < list.size() && list.get(i).getRole() == TLConversationHistory.Role.system) i++;
        return i;
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
