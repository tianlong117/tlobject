package cn.tianlong.tlobject.aiagent.group;

import cn.tianlong.tlobject.aiagent.TLAgentGroup;
import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLParamString;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * TLGroupCheckpointer 自测（runnable main，无 JUnit）。
 *
 * <p>用假表对象验证消息/SQL 协议层（真实 SQLite 由运行期承担）：beginRun 写入与
 * 重复拒绝、appendSnapshot 的 seq 单调与 degraded、loadRun/loadLatestSnapshot 行解析、
 * finish/sweep/purge、listRunsForRound 的参数与排序。</p>
 */
public class TLGroupCheckpointerSelfTest implements TLParamString, TLAiAgentParamString {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        beginRunWritesRow();
        beginRunRejectsExisting();
        appendSnapshotAssignsSeq();
        appendSnapshotFailureMarksDegraded();
        loadRunParsesRow();
        loadLatestSnapshotDecodesPayload();
        finishRunWritesStatusAndOutput();
        listRunsForRoundSql();
        sweepMarksStaleRunning();
        purgeUserDeletesSnapshotsAndRuns();
        casStatusFailClosedWithoutAffectedRows();
        appendSnapshotFailClosedWithoutAffectedRows();
        loadRunStaleSeqDoesNotRollbackCursor();

        System.out.println("\n结果: 通过=" + passed + ", 失败=" + failed);
        if (failed > 0) System.exit(1);
    }

    private static void beginRunWritesRow() {
        Fixture f = new Fixture();
        GroupCheckpointStore.RunRecord rec = runRecord("th-1");
        GroupCheckpointStore.BeginResult r = f.cp.beginRun(rec);
        check("beginRun 成功", r.ok);
        TLMsg insert = f.runs.firstOf(DB_INSERT);
        Map<String, Object> p = paramsOf(insert);
        check("写入 runs 行", insert != null && p != null);
        check("行字段完整", p != null
                && "th-1".equals(p.get("thread_id"))
                && "priceTeam".equals(p.get("group_name"))
                && "u1".equals(p.get("owner_user_id"))
                && "tool-1".equals(p.get("tool_id"))
                && "RUNNING".equals(p.get("status"))
                && "parallel".equals(p.get("mode")));
    }

    private static void beginRunRejectsExisting() {
        Fixture f = new Fixture();
        f.runs.responder = m -> DB_QUERY.equals(m.getAction())
                ? okResult().setParam(DB_R_RESULT, listOf(row("thread_id", "th-2", "status", "RUNNING")))
                : okResult();
        GroupCheckpointStore.BeginResult r = f.cp.beginRun(runRecord("th-2"));
        check("重复 threadId（RUNNING）拒绝", !r.ok && r.error.contains("running"));
        check("重复时不写新行", f.runs.firstOf(DB_INSERT) == null);

        f.runs.responder = m -> DB_QUERY.equals(m.getAction())
                ? okResult().setParam(DB_R_RESULT, listOf(row("thread_id", "th-3", "status", "INTERRUPTED")))
                : okResult();
        GroupCheckpointStore.BeginResult r2 = f.cp.beginRun(runRecord("th-3"));
        check("INTERRUPTED 提示用 groupResume", !r2.ok && r2.error.contains("groupResume"));

        f.runs.responder = m -> DB_QUERY.equals(m.getAction())
                ? okResult().setParam(DB_R_RESULT, listOf(row("thread_id", "th-4", "status", "COMPLETED")))
                : okResult();
        GroupCheckpointStore.BeginResult r3 = f.cp.beginRun(runRecord("th-4"));
        check("终态拒绝", !r3.ok && r3.error.contains("terminal"));
    }

    private static void appendSnapshotAssignsSeq() {
        Fixture f = new Fixture();
        f.cp.beginRun(runRecord("th-5"));
        TLGroupSnapshot s1 = snapshot("MEMBER_DONE", "a");
        TLGroupSnapshot s2 = snapshot("MEMBER_DONE", "b");
        check("第一份快照写入", f.cp.appendSnapshot("th-5", s1));
        check("seq 从 1 开始", s1.seq == 1);
        check("第二份快照写入", f.cp.appendSnapshot("th-5", s2));
        check("seq 单调 +1", s2.seq == 2);

        Map<String, Object> up = paramsOf(f.runs.lastOf(DB_UPDATE));
        check("runs.last_seq 同步更新", up != null
                && ((Number) up.getOrDefault("last_seq", 0)).intValue() == 2);

        String payload = lastPayload(f.checkpoints);
        TLGroupSnapshot back = TLGroupSnapshot.fromJson(payload);
        check("payload 可解码且带成员状态", back != null
                && back.memberStates.containsKey("b")
                && "out-b".equals(back.memberStates.get("b").output));
    }

    private static void appendSnapshotFailureMarksDegraded() {
        Fixture f = new Fixture();
        f.cp.beginRun(runRecord("th-6"));
        f.checkpoints.responder = m -> DB_INSERT.equals(m.getAction())
                ? new TLMsg().setParam(RESULT, false).setParam("error", "disk full")
                : okResult();
        boolean ok = f.cp.appendSnapshot("th-6", snapshot("MEMBER_DONE", "a"));
        check("写入失败返回 false", !ok);
        Map<String, Object> p = null;
        for (TLMsg m : f.runs.received) {
            if (!DB_UPDATE.equals(m.getAction())) continue;
            Map<String, Object> x = paramsOf(m);
            if (x != null && x.get("degraded") != null) p = x;
        }
        check("失败后标记 degraded", p != null
                && ((Number) p.getOrDefault("degraded", 0)).intValue() == 1);
    }

    private static void loadRunParsesRow() {
        Fixture f = new Fixture();
        f.runs.responder = m -> DB_QUERY.equals(m.getAction())
                ? okResult().setParam(DB_R_RESULT, listOf(row(
                        "thread_id", "th-7", "group_name", "g", "owner_user_id", "u1",
                        "session_id", "sid", "round_id", "r1", "tool_id", "tc",
                        "tool_name", "g", "caller_agent", "master", "mode", "sequential",
                        "input_json", "{\"task\":\"x\"}", "status", "INTERRUPTED",
                        "last_seq", 7, "degraded", 1, "final_output", "out",
                        "created_at", 1L, "updated_at", 2L)))
                : okResult();
        GroupCheckpointStore.RunRecord rec = f.cp.loadRun("th-7");
        check("loadRun 解析", rec != null && "th-7".equals(rec.threadId)
                && "u1".equals(rec.ownerUserId) && "INTERRUPTED".equals(rec.status)
                && "tc".equals(rec.toolId) && rec.lastSeq == 7 && rec.degraded
                && "out".equals(rec.finalOutput));
    }

    private static void loadLatestSnapshotDecodesPayload() {
        Fixture f = new Fixture();
        TLGroupSnapshot s = snapshot("MEMBER_DONE", "x");
        s.seq = 9;
        String payload = s.toJson();
        f.checkpoints.responder = m -> DB_QUERY.equals(m.getAction())
                ? okResult().setParam(DB_R_RESULT, listOf(row("payload", payload)))
                : okResult();
        TLGroupSnapshot back = f.cp.loadLatestSnapshot("th-8");
        check("loadLatestSnapshot 解码", back != null && back.seq == 9
                && "MEMBER_DONE".equals(back.reason)
                && back.memberStates.get("x") != null);
    }

    private static void finishRunWritesStatusAndOutput() {
        Fixture f = new Fixture();
        f.cp.finishRun("th-9", "COMPLETED", "最终报价");
        Map<String, Object> p = paramsOf(f.runs.lastOf(DB_UPDATE));
        check("finishRun 更新 status/final_output", p != null
                && "COMPLETED".equals(p.get("status"))
                && "最终报价".equals(p.get("final_output")));
    }

    private static void listRunsForRoundSql() {
        Fixture f = new Fixture();
        f.cp.listRunsForRound("u1", "round-9", 20);
        TLMsg q = f.runs.lastOf(DB_QUERY);
        String sql = q == null ? "" : String.valueOf(q.getStringParam(DB_P_SQL, ""));
        check("SQL owner+round 过滤", sql.contains("owner_user_id=?") && sql.contains("round_id=?"));
        check("SQL 含恢复配对列", sql.contains("tool_id") && sql.contains("tool_name")
                && sql.contains("caller_agent") && sql.contains("input_json"));
        check("SQL created_at 升序", sql.contains("order by created_at asc"));
        Map<String, Object> p = paramsOf(q);
        check("参数按占位符顺序", p != null && "u1".equals(p.get("owner"))
                && "round-9".equals(p.get("round"))
                && ((Number) p.getOrDefault("lim", 0)).intValue() == 20);
    }

    private static void sweepMarksStaleRunning() {
        Fixture f = new Fixture();
        f.cp.sweepStaleRuns();
        TLMsg up = f.runs.firstOf(DB_UPDATE);
        String sql = up == null ? "" : String.valueOf(up.getStringParam(DB_P_SQL, ""));
        check("sweep 只收口 RUNNING 且早于进程启动",
                sql.contains("status='RUNNING'") && sql.contains("updated_at < ?"));
    }

    private static void purgeUserDeletesSnapshotsAndRuns() {
        Fixture f = new Fixture();
        f.runs.responder = m -> DB_QUERY.equals(m.getAction())
                ? okResult().setParam(DB_R_RESULT,
                        List.of(row("thread_id", "th-a"), row("thread_id", "th-b")))
                : okResult();
        f.cp.purgeUser("u9");
        check("purge 删 checkpoints（按 threadId）",
                f.checkpoints.received.stream().filter(m -> DB_DELETE.equals(m.getAction())).count() == 2);
        TLMsg runsDelete = f.runs.firstOf(DB_DELETE);
        check("purge 删 runs（按 owner）", runsDelete != null
                && "u9".equals(paramsOf(runsDelete).get("owner")));
    }

    /** 2026-12-30 审计 P2：表实现不回影响行数时 casStatus 必须 fail-closed（旧实现凭 RESULT=true 放行） */
    private static void casStatusFailClosedWithoutAffectedRows() {
        Fixture f = new Fixture();
        f.runs.responder = m -> DB_UPDATE.equals(m.getAction())
                ? okResult()   // 无 DB_R_RESULT
                : okResult().setParam(DB_R_RESULT, 1);
        check("casStatus 表不回影响行数时 fail-closed（返回 false）",
                !f.cp.casStatus("th-cas", "RUNNING", "", "INTERRUPTED"));
    }

    /** 2026-12-31 审计 M6：更新 group 游标无 DB_R_RESULT（-1）必须 fail-closed，不插孤儿快照 */
    private static void appendSnapshotFailClosedWithoutAffectedRows() {
        Fixture f = new Fixture();
        f.cp.beginRun(runRecord("th-g-1"));
        f.runs.responder = m -> DB_UPDATE.equals(m.getAction())
                ? okResult()   // 无 DB_R_RESULT
                : okResult().setParam(DB_R_RESULT, 1);
        boolean ok = f.cp.appendSnapshot("th-g-1", snapshot("MEMBER_DONE", "a"));
        check("游标更新无影响行数（-1）返回 false（不推进）", !ok);
        check("未插孤儿快照", f.checkpoints.firstOf(DB_INSERT) == null);
    }

    /** 2026-12-30 审计 M4：loadRun 读到旧 last_seq 不得把并发 appendSnapshot 推进过的内存游标写回 */
    private static void loadRunStaleSeqDoesNotRollbackCursor() {
        Fixture f = new Fixture();
        f.runs.responder = m -> {
            if (DB_QUERY.equals(m.getAction()))
                return okResult().setParam(DB_R_RESULT,
                        listOf(row("thread_id", "th-seq", "status", "RUNNING", "last_seq", 0)));
            return okResult().setParam(DB_R_RESULT, 1);
        };
        TLGroupSnapshot s1 = snapshot("MEMBER_DONE", "a");
        check("首份快照 seq=1", f.cp.appendSnapshot("th-seq", s1) && s1.seq == 1);
        f.cp.loadRun("th-seq");   // 返回 DB 旧值 last_seq=0
        TLGroupSnapshot s2 = snapshot("MEMBER_DONE", "b");
        check("loadRun 旧值不覆盖内存游标（下一 seq=2）",
                f.cp.appendSnapshot("th-seq", s2) && s2.seq == 2);
        if (s2.seq != 2) System.out.println("    seq=" + s2.seq);
    }

    // ======================== 测试替身 ========================

    static final class FakeTable implements IObject {
        final List<TLMsg> received = new ArrayList<>();
        // 2026-12-31：UPDATE 默认回影响行数 1（appendSnapshot 推进游标 fail-closed）
        Function<TLMsg, TLMsg> responder = m -> DB_UPDATE.equals(m.getAction())
                ? okResult().setParam(DB_R_RESULT, 1) : okResult();

        @Override public String getName() { return "fakeGroupTable"; }
        @Override public TLMsg putMsg(IObject toWho, TLMsg msg) {
            received.add(msg);
            return responder.apply(msg);
        }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            received.add(msg);
            return responder.apply(msg);
        }
        TLMsg firstOf(String action) {
            for (TLMsg m : received) if (action.equals(m.getAction())) return m;
            return null;
        }
        TLMsg lastOf(String action) {
            TLMsg last = null;
            for (TLMsg m : received) if (action.equals(m.getAction())) last = m;
            return last;
        }
    }

    static final class Fixture {
        final FakeTable runs = new FakeTable();
        final FakeTable checkpoints = new FakeTable();
        final TLGroupCheckpointer cp;

        Fixture() {
            TLAgentGroup caller = new TLAgentGroup("group-checkpointer-selftest");
            cp = new TLGroupCheckpointer(caller, runs, checkpoints);
        }
    }

    // ======================== 辅助 ========================

    private static GroupCheckpointStore.RunRecord runRecord(String tid) {
        GroupCheckpointStore.RunRecord rec = new GroupCheckpointStore.RunRecord();
        rec.threadId = tid;
        rec.groupName = "priceTeam";
        rec.ownerUserId = "u1";
        rec.sessionId = "sid";
        rec.rootSessionId = "root";
        rec.roundId = "round";
        rec.toolId = "tool-1";
        rec.toolName = "priceTeam";
        rec.callerAgent = "master";
        rec.mode = "parallel";
        rec.memberNames = "a;b";
        rec.inputJson = "{\"task\":\"询价\"}";
        return rec;
    }

    private static TLGroupSnapshot snapshot(String reason, String member) {
        TLGroupSnapshot s = new TLGroupSnapshot();
        s.reason = reason;
        s.memberNames.add(member);
        s.setMember(member, TLGroupSnapshot.DONE, "out-" + member, 1, 1, "");
        return s;
    }

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) row.put(String.valueOf(kv[i]), kv[i + 1]);
        return row;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> paramsOf(TLMsg msg) {
        if (msg == null) return null;
        Object p = msg.getParam(DB_P_PARAMS);
        return p instanceof Map ? (Map<String, Object>) p : null;
    }

    private static String lastPayload(FakeTable table) {
        TLMsg insert = table.lastOf(DB_INSERT);
        Map<String, Object> p = paramsOf(insert);
        return p != null ? String.valueOf(p.get("payload")) : null;
    }

    private static List<Map<String, Object>> listOf(Map<String, Object> row) {
        List<Map<String, Object>> l = new ArrayList<>();
        l.add(row);
        return l;
    }

    private static TLMsg okResult() {
        return new TLMsg().setParam(RESULT, true);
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
