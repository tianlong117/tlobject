package cn.tianlong.tlobject.aiagent;

/**
 * 流式 EOF（finish_reason=incomplete）用户可见提示自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P1-6 配套）：Provider 对正常 EOF 未收到 [DONE]/message_stop
 * 标记 finish_reason=incomplete，但 withTruncationNotice 只处理 length，用户看不到"可能不完整"。
 *
 * <p>失败退出码 1。
 */
public class TLAiAgentIncompleteNoticeSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        String incomplete = TLAiAgent.withTruncationNoticeText("半截回答", "incomplete");
        check("incomplete 追加中断提示", incomplete.startsWith("半截回答")
                && incomplete.contains("未收到正常结束标记"));
        check("incomplete 提示只追加一次", count(incomplete, "未收到正常结束标记") == 1);
        String twice = TLAiAgent.withTruncationNoticeText(incomplete, "incomplete");
        check("已是完整提示时不重复追加", count(twice, "未收到正常结束标记") == 1);

        String length = TLAiAgent.withTruncationNoticeText("半截回答", "length");
        check("length 仍走长度上限提示", length.contains("长度上限"));

        check("正常 finish_reason 不改正文",
                "原文".equals(TLAiAgent.withTruncationNoticeText("原文", "stop")));
        check("null 正文返回空串", "".equals(TLAiAgent.withTruncationNoticeText(null, "stop")));

        System.out.println("[TLAiAgentIncompleteNoticeSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static int count(String s, String sub) {
        int n = 0, i = 0;
        while ((i = s.indexOf(sub, i)) >= 0) { n++; i += sub.length(); }
        return n;
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
