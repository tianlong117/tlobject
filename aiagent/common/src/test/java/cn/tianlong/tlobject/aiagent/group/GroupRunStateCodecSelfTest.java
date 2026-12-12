package cn.tianlong.tlobject.aiagent.group;

import java.util.List;

/**
 * TLGroupSnapshot 编解码自测（runnable main，无 JUnit——仓库惯例）。
 */
public class GroupRunStateCodecSelfTest {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        roundTrip();
        unicodeAndLargeText();
        missingFieldsTolerated();
        helperSemantics();

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    private static void roundTrip() {
        TLGroupSnapshot s = new TLGroupSnapshot();
        s.status = "RUNNING";
        s.reason = "MEMBER_DONE";
        s.task = "询价";
        s.mode = "parallel";
        s.memberNames.add("a");
        s.memberNames.add("b");
        TLGroupSnapshot.MemberState a = new TLGroupSnapshot.MemberState();
        a.status = TLGroupSnapshot.DONE;
        a.output = "报价 10 元";
        a.durationMs = 123;
        a.attempt = 1;
        s.memberStates.put("a", a);
        TLGroupSnapshot.MemberState b = new TLGroupSnapshot.MemberState();
        b.status = TLGroupSnapshot.RUNNING;
        s.memberStates.put("b", b);
        s.supervisorRound = 1;
        s.pendingRetry.put("a", "再确认一次");
        s.uncertainMembers.add("b");

        TLGroupSnapshot back = TLGroupSnapshot.fromJson(s.toJson());
        check("round-trip 非空", back != null);
        check("task", back != null && "询价".equals(back.task));
        check("成员顺序保持", back != null && back.memberNames.equals(List.of("a", "b")));
        check("成员状态", back != null && TLGroupSnapshot.DONE.equals(back.memberStates.get("a").status)
                && "报价 10 元".equals(back.memberStates.get("a").output));
        check("supervisor/pendingRetry",
                back != null && back.supervisorRound == 1
                        && "再确认一次".equals(back.pendingRetry.get("a")));
        check("uncertain", back != null && back.uncertainMembers.contains("b"));
    }

    private static void unicodeAndLargeText() {
        TLGroupSnapshot s = new TLGroupSnapshot();
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 5000; i++) big.append("诗");
        s.task = big.toString();
        TLGroupSnapshot.MemberState m = new TLGroupSnapshot.MemberState();
        m.output = "😀 emoji\n换行\t制表";
        s.memberStates.put("m", m);
        TLGroupSnapshot back = TLGroupSnapshot.fromJson(s.toJson());
        check("大文本/Unicode 往返", back != null
                && back.task.length() == big.length()
                && back.memberStates.get("m").output.contains("😀"));
    }

    private static void missingFieldsTolerated() {
        TLGroupSnapshot s = TLGroupSnapshot.fromJson("{\"task\":\"x\"}");
        check("缺字段补默认值", s != null && "x".equals(s.task)
                && s.memberNames != null && s.memberStates != null
                && s.pendingRetry != null && s.uncertainMembers != null
                && s.warnings != null);
        check("空/坏 JSON 返回 null", TLGroupSnapshot.fromJson(null) == null
                && TLGroupSnapshot.fromJson("") == null
                && TLGroupSnapshot.fromJson("not-json") == null);
    }

    private static void helperSemantics() {
        TLGroupSnapshot s = new TLGroupSnapshot();
        s.setMember("a", TLGroupSnapshot.DONE, "ok", 10, 1, "");
        s.setMember("b", TLGroupSnapshot.FAILED, "bad", 10, 1, "boom");
        s.setMember("c", TLGroupSnapshot.CANCELLED, "", 0, 1, "cancelled");
        check("isDone", s.isDone("a") && !s.isDone("b"));
        check("isFailed 含 FAILED", s.isFailed("b") && !s.isFailed("a"));
        check("isCancelled/uncertain", s.isCancelled("c") && s.isUncertain("c"));
        s.markUncertain("c");
        s.markUncertain("c");
        check("uncertain 去重", s.uncertainMembers.size() == 1);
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
