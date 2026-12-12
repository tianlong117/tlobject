package cn.tianlong.tlobject.aiagent.group;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.base.TLMsg;

import java.util.List;

/**
 * 组级 checkpoint 恢复语义自测（runnable main，无 JUnit）：
 * supervisor retry/终审输出、vote 胜出者、TTL 过期、快照缺失。
 */
public class TLGroupResumeSelfTest implements TLAiAgentParamString {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        supervisorRetryResumes();
        supervisorTerminalOutputResumes();
        legacyAbortedSupervisorOutputReruns();
        voteWinnerResumes();
        expiredRunRejected();
        snapshotUnavailableRejected();

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    private static void supervisorRetryResumes() {
        TLGroupStopContinueSelfTest.TestGroup g =
                TLGroupStopContinueSelfTest.group("g", "parallel");
        TLGroupStopContinueSelfTest.MemberStub sup =
                new TLGroupStopContinueSelfTest.MemberStub("sup",
                        TLGroupStopContinueSelfTest.ok("FINAL"));
        g.setSupervisor("sup", sup);
        g.parallelResults.put("a", TLGroupStopContinueSelfTest.ok("A2"));
        TLGroupStopContinueSelfTest.seedRun(g.store, "th-s1", "rs1", "INTERRUPTED", "parallel");
        TLGroupSnapshot s = TLGroupStopContinueSelfTest.seedSnapshot(g.store, "th-s1",
                "task", "parallel",
                TLGroupStopContinueSelfTest.spec("a", TLGroupSnapshot.DONE, "A1", 1),
                TLGroupStopContinueSelfTest.spec("b", TLGroupSnapshot.DONE, "B1", 1));
        s.pendingRetry.put("a", "fix");
        s.supervisorRound = 0;

        TLMsg r = g.resume("th-s1", "u1", "sid");

        check("supervisor pendingRetry 恢复完成", r.parseBoolean(RESULT, false)
                && "FINAL".equals(r.getStringParam(AI_P_RESPONSE, "")));
        check("只重跑被点名成员 a", g.parallelDispatched.equals(List.of("a")));
        check("supervisor 审核一次", sup.calls == 1);
        check("pendingRetry 已清空",
                g.store.loadLatestSnapshot("th-s1").pendingRetry.isEmpty());
        check("run COMPLETED", "COMPLETED".equals(g.store.runs.get("th-s1").status));
    }

    private static void supervisorTerminalOutputResumes() {
        TLGroupStopContinueSelfTest.TestGroup g =
                TLGroupStopContinueSelfTest.group("g", "parallel");
        TLGroupStopContinueSelfTest.MemberStub sup =
                new TLGroupStopContinueSelfTest.MemberStub("sup",
                        TLGroupStopContinueSelfTest.ok("SHOULD-NOT-CALL"));
        g.setSupervisor("sup", sup);
        TLGroupStopContinueSelfTest.seedRun(g.store, "th-s2", "rs2", "INTERRUPTED", "parallel");
        TLGroupSnapshot s = TLGroupStopContinueSelfTest.seedSnapshot(g.store, "th-s2",
                "task", "parallel",
                TLGroupStopContinueSelfTest.spec("a", TLGroupSnapshot.DONE, "A1", 1),
                TLGroupStopContinueSelfTest.spec("b", TLGroupSnapshot.DONE, "B1", 1));
        s.supervisorTerminalOutput = "SAVED";

        TLMsg r = g.resume("th-s2", "u1", "sid");

        check("终审输出恢复不重调 LLM", r.parseBoolean(RESULT, false)
                && "SAVED".equals(r.getStringParam(AI_P_RESPONSE, "")));
        check("supervisor 未被调用", sup.calls == 0);
        check("成员未被重跑", g.parallelDispatched.isEmpty());
        check("run COMPLETED", "COMPLETED".equals(g.store.runs.get("th-s2").status));
    }

    private static void legacyAbortedSupervisorOutputReruns() {
        TLGroupStopContinueSelfTest.TestGroup g =
                TLGroupStopContinueSelfTest.group("g", "parallel");
        TLGroupStopContinueSelfTest.MemberStub sup =
                new TLGroupStopContinueSelfTest.MemberStub("sup",
                        TLGroupStopContinueSelfTest.ok("FINAL"));
        g.setSupervisor("sup", sup);
        TLGroupStopContinueSelfTest.seedRun(g.store, "th-ab", "rab", "INTERRUPTED", "parallel");
        TLGroupSnapshot s = TLGroupStopContinueSelfTest.seedSnapshot(g.store, "th-ab",
                "task", "parallel",
                TLGroupStopContinueSelfTest.spec("a", TLGroupSnapshot.DONE, "A1", 1),
                TLGroupStopContinueSelfTest.spec("b", TLGroupSnapshot.DONE, "B1", 1));
        s.supervisorTerminalOutput = "⏹ 已中断";
        s.supervisorRound = 0;

        TLMsg r = g.resume("th-ab", "u1", "sid");

        check("旧 aborted 终审 → 重跑监理并完成", r.parseBoolean(RESULT, false)
                && "FINAL".equals(r.getStringParam(AI_P_RESPONSE, "")));
        check("监理被调用一次", sup.calls == 1);
        check("run COMPLETED", "COMPLETED".equals(g.store.runs.get("th-ab").status));
    }

    private static void voteWinnerResumes() {
        TLGroupStopContinueSelfTest.TestGroup g =
                TLGroupStopContinueSelfTest.group("g", "vote");
        TLGroupStopContinueSelfTest.MemberStub judge =
                new TLGroupStopContinueSelfTest.MemberStub("judge",
                        TLGroupStopContinueSelfTest.ok("SHOULD-NOT-CALL"));
        g.setSupervisor("judge", judge);
        TLGroupStopContinueSelfTest.seedRun(g.store, "th-v1", "rv1", "INTERRUPTED", "vote");
        TLGroupSnapshot s = TLGroupStopContinueSelfTest.seedSnapshot(g.store, "th-v1",
                "task", "vote",
                TLGroupStopContinueSelfTest.spec("a", TLGroupSnapshot.DONE, "A1", 1),
                TLGroupStopContinueSelfTest.spec("b", TLGroupSnapshot.DONE, "B1", 1));
        s.voteWinner = "a";

        TLMsg r = g.resume("th-v1", "u1", "sid");

        check("vote 胜出者恢复", r.parseBoolean(RESULT, false)
                && "A1".equals(r.getStringParam(AI_P_RESPONSE, "")));
        check("vote 评审未被调用", judge.calls == 0);
        check("vote 候选未被重跑", g.parallelDispatched.isEmpty());
        check("vote run COMPLETED", "COMPLETED".equals(g.store.runs.get("th-v1").status));
    }

    private static void expiredRunRejected() {
        TLGroupStopContinueSelfTest.TestGroup g =
                TLGroupStopContinueSelfTest.group("g", "sequential");
        g.setTtl(1000L);
        GroupCheckpointStore.RunRecord run = TLGroupStopContinueSelfTest.seedRun(
                g.store, "th-e1", "re1", "INTERRUPTED", "sequential");
        run.updatedAt = System.currentTimeMillis() - 5000L;
        TLGroupStopContinueSelfTest.seedSnapshot(g.store, "th-e1", "task", "sequential",
                TLGroupStopContinueSelfTest.spec("a", TLGroupSnapshot.DONE, "A1", 1),
                TLGroupStopContinueSelfTest.spec("b", TLGroupSnapshot.RUNNING, "", 1));

        TLMsg r = g.resume("th-e1", "u1", "sid");

        check("TTL 过期拒绝", !r.parseBoolean(RESULT, true)
                && "group_run_expired".equals(r.getStringParam("errorCode", "")));
        check("过期 run 标 EXPIRED", "EXPIRED".equals(run.status));
    }

    private static void snapshotUnavailableRejected() {
        TLGroupStopContinueSelfTest.TestGroup g =
                TLGroupStopContinueSelfTest.group("g", "sequential");
        TLGroupStopContinueSelfTest.seedRun(g.store, "th-n1", "rn1", "INTERRUPTED", "sequential");

        TLMsg r = g.resume("th-n1", "u1", "sid");

        check("缺快照拒绝", !r.parseBoolean(RESULT, true)
                && "group_snapshot_unavailable".equals(r.getStringParam("errorCode", "")));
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
