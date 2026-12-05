package cn.tianlong.tlobject.aiagent;

/**
 * Agent 组成员会话 ID 歧义自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-04 FULL A6）：sid = group + "_" + member + ":" + base 时，
 * grp/sub_a 与 grp_sub/a 会撞成同一个 ID。名字含下划线时改用 '+' 分隔。
 *
 * <p>失败退出码 1。
 */
public class TLAgentGroupSessionIdSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        String a = TLAgentGroup.memberSessionId("grp", "sub_a", "base");
        String b = TLAgentGroup.memberSessionId("grp_sub", "a", "base");
        check("含下划线名字不再碰撞", !a.equals(b));
        check("歧义格式使用 '+' 分隔", a.startsWith("grp+sub_a:"));
        check("无下划线保持旧格式（兼容已有会话）",
                "grp_a:base".equals(TLAgentGroup.memberSessionId("grp", "a", "base")));
        check("两端都有下划线也不碰撞",
                !TLAgentGroup.memberSessionId("a_b", "c_d", "x")
                        .equals(TLAgentGroup.memberSessionId("a", "b_c_d", "x")));

        System.out.println("[TLAgentGroupSessionIdSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
