package cn.tianlong.tlobject.aiagent;

/**
 * 裸 base64 识别护栏自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P1-4）：旧启发式只判字母数字占比&gt;95% 且长度&gt;5000，
 * 长哈希/长 token/连续数字被整条替换成占位符。现要求严格 base64 形态。
 *
 * <p>失败退出码 1。
 */
public class TLAiContextBase64GuardSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        String longText = "a".repeat(6000) + "1234567890";
        check("长字母数字文本不被当 base64",
                !strip(longText) && longText.equals(content(longText)));

        String hexHash = "0123456789abcdef".repeat(400);   // 6400 位十六进制
        check("长十六进制哈希不被当 base64",
                !strip(hexHash) && hexHash.equals(content(hexHash)));

        String dataImage = "data:image/png;base64,"
                + "A".repeat(5998) + "==";
        check("data:image 前缀长 base64 被省略",
                strip(dataImage) && content(dataImage).contains("base64 已省略"));

        String bare = "A".repeat(5999) + "+";   // 长度 6000、含 +
        check("裸 base64（含 +/=/）被省略",
                strip(bare) && content(bare).contains("base64 已省略"));

        String allAlpha = "A".repeat(6000);     // 纯字母数字且无 +/=：宁可保留不误删
        check("纯字母数字无 +/= 不省略", !strip(allAlpha));

        System.out.println("[TLAiContextBase64GuardSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static boolean strip(String text) {
        TLConversationHistory h = new TLConversationHistory(
                TLConversationHistory.Role.tool, text);
        return TLAiContext.stripImagePayload(h);
    }

    static String content(String text) {
        TLConversationHistory h = new TLConversationHistory(
                TLConversationHistory.Role.tool, text);
        TLAiContext.stripImagePayload(h);
        return h.getContent();
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
