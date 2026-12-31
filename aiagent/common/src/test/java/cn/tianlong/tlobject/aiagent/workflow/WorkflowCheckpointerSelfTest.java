package cn.tianlong.tlobject.aiagent.workflow;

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
 * TLWorkflowCheckpointer 自测（runnable main，无 JUnit）。
 *
 * <p>用**假表对象**验证消息/SQL 协议层（真实 SQLite 由运行期承担）：
 * beginRun 写入与重复拒绝、appendSnapshot 的 seq 单调与 degraded、loadRun/
 * loadLatestSnapshot 行解析、finishRun/abort/purge/sweep 的 SQL、trace 的 payload 裁剪。
 */
public class WorkflowCheckpointerSelfTest implements TLParamString, TLAiAgentParamString {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        beginRunWritesRow();
        beginRunRejectsExisting();
        appendSnapshotAssignsSeq();
        appendSnapshotFailureMarksDegraded();
        appendSnapshotFailClosedWithoutAffectedRows();
        loadRunParsesRow();
        loadLatestSnapshotDecodesPayload();
        finishAndAbortUpdateStatus();
        traceStripsPayloadUnlessFull();
        listRunsPassesOwnerAndLimit();
        listRunsForRoundSql();
        purgeUserDeletesBothTables();
        sweepMarksStaleRunning();

        System.out.println("\n结果: 通过=" + passed + ", 失败=" + failed);
        if (failed > 0) System.exit(1);
    }

    // ======================== 1. beginRun ========================

    private static void beginRunWritesRow() {
        Fixture f = new Fixture();
        WorkflowCheckpointStore.BeginResult r = f.cp.beginRun(
                "th-1", "poemWorkflow", "u1", "sid", "root", "round",
                "{\"nodes\":[]}", "hash1", "{}", 5, 60000L);
        check("beginRun 成功", r.ok);
        TLMsg insert = f.runs.firstOf(DB_INSERT);
        check("写入 runs 行", insert != null);
        Map<String, Object> params = paramsOf(insert);
        check("行字段完整", params != null
                && "th-1".equals(params.get("thread_id"))
                && "poemWorkflow".equals(params.get("workflow_name"))
                && "u1".equals(params.get("owner_user_id"))
                && "hash1".equals(params.get("graph_hash"))
                && "RUNNING".equals(params.get("status"))
                && ((Number) params.getOrDefault("max_parallel", 0)).intValue() == 5);
    }

    private static void beginRunRejectsExisting() {
        Fixture f = new Fixture();
        f.runs.responder = m -> {
            if (DB_QUERY.equals(m.getAction())) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("thread_id", "th-2");
                row.put("status", "RUNNING");
                return okResult().setParam(DB_R_RESULT, listOf(row));
            }
            return okResult();
        };
        WorkflowCheckpointStore.BeginResult r = f.cp.beginRun(
                "th-2", "w", "u1", "", "", "", "{}", "h", "{}", 5, 0L);
        check("重复 threadId（RUNNING）拒绝", !r.ok && r.error.contains("running"));
        check("重复时不写新行", f.runs.firstOf(DB_INSERT) == null);
    }

    // ======================== 2. appendSnapshot ========================

    private static void appendSnapshotAssignsSeq() {
        Fixture f = new Fixture();
        f.cp.beginRun("th-3", "w", "u", "", "", "", "{}", "h", "{}", 5, 0L);
        TLWorkflowSnapshot s1 = simpleSnapshot("NODE_DONE", "a");
        TLWorkflowSnapshot s2 = simpleSnapshot("NODE_DONE", "b");
        check("第一份快照写入", f.cp.appendSnapshot("th-3", s1));
        check("seq 从 1 开始", s1.seq == 1);
        check("第二份快照写入", f.cp.appendSnapshot("th-3", s2));
        check("seq 单调 +1", s2.seq == 2);

        TLMsg lastUpdate = f.runs.lastOf(DB_UPDATE);
        Map<String, Object> params = paramsOf(lastUpdate);
        check("runs.last_seq 同步更新", params != null
                && ((Number) params.getOrDefault("last_seq", 0)).intValue() == 2);

        String payload = lastPayload(f.checkpoints);
        TLWorkflowSnapshot back = TLWorkflowSnapshot.fromJson(payload);
        check("payload 可解码且带节点产出", back != null
                && "b".equals(back.nodeOutputs.containsKey("b") ? "b" : null)
                && back.nodeOutputs.get("b") != null);
    }

    private static void appendSnapshotFailureMarksDegraded() {
        Fixture f = new Fixture();
        f.cp.beginRun("th-4", "w", "u", "", "", "", "{}", "h", "{}", 5, 0L);
        f.checkpoints.responder = m -> DB_INSERT.equals(m.getAction())
                ? new TLMsg().setParam(RESULT, false).setParam("error", "disk full")
                : okResult();
        boolean ok = f.cp.appendSnapshot("th-4", simpleSnapshot("NODE_DONE", "a"));
        check("写入失败返回 false", !ok);
        Map<String, Object> params = null;
        for (TLMsg m : f.runs.received) {
            if (!DB_UPDATE.equals(m.getAction())) continue;
            Map<String, Object> p = paramsOf(m);
            if (p != null && p.get("degraded") != null) params = p;
        }
        check("失败后标记 degraded", params != null
                && ((Number) params.getOrDefault("degraded", 0)).intValue() == 1);
    }

    /** 2026-12-31 审计 M6：更新游标未返回 DB_R_RESULT（-1）必须 fail-closed，不插孤儿快照 */
    private static void appendSnapshotFailClosedWithoutAffectedRows() {
        Fixture f = new Fixture();
        f.cp.beginRun("th-4b", "w", "u", "", "", "", "{}", "h", "{}", 5, 0L);
        f.runs.responder = m -> DB_UPDATE.equals(m.getAction())
                ? okResult()   // 无 DB_R_RESULT（自定义表实现不返回影响行数）
                : okResult().setParam(DB_R_RESULT, 1);
        boolean ok = f.cp.appendSnapshot("th-4b", simpleSnapshot("NODE_DONE", "a"));
        check("游标更新无影响行数（-1）返回 false（不推进）", !ok);
        check("未插孤儿快照", f.checkpoints.firstOf(DB_INSERT) == null);
    }

    // ======================== 3. 读取 ========================

    private static void loadRunParsesRow() {
        Fixture f = new Fixture();
        f.runs.responder = m -> {
            if (DB_QUERY.equals(m.getAction())) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("thread_id", "th-5");
                row.put("workflow_name", "wf");
                row.put("owner_user_id", "u1");
                row.put("graph_hash", "h5");
                row.put("graph_snapshot", "{\"nodes\":[]}");
                row.put("input_json", "{}");
                row.put("status", "INTERRUPTED");
                row.put("last_seq", 7);
                row.put("degraded", 1);
                row.put("max_parallel", 3);
                row.put("workflow_timeout", 1000);
                row.put("updated_at", 123L);
                return okResult().setParam(DB_R_RESULT, listOf(row));
            }
            return okResult();
        };
        WorkflowCheckpointStore.RunRecord run = f.cp.loadRun("th-5");
        check("loadRun 解析", run != null && "th-5".equals(run.threadId)
                && "u1".equals(run.ownerUserId) && "INTERRUPTED".equals(run.status)
                && run.lastSeq == 7 && run.degraded && run.maxParallel == 3
                && run.workflowTimeout == 1000L && "h5".equals(run.graphHash));
    }

    private static void loadLatestSnapshotDecodesPayload() {
        Fixture f = new Fixture();
        TLWorkflowSnapshot s = simpleSnapshot("NODE_FAILED", "x");
        s.seq = 9;
        String payload = s.toJson(new ArrayList<>());
        f.checkpoints.responder = m -> {
            if (DB_QUERY.equals(m.getAction())) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("payload", payload);
                return okResult().setParam(DB_R_RESULT, listOf(row));
            }
            return okResult();
        };
        TLWorkflowSnapshot back = f.cp.loadLatestSnapshot("th-6");
        check("loadLatestSnapshot 解码", back != null && back.seq == 9
                && "NODE_FAILED".equals(back.reason)
                && back.nodeOutputs.get("x") != null);
    }

    // ======================== 4. 状态更新 ========================

    private static void finishAndAbortUpdateStatus() {
        Fixture f = new Fixture();
        // 2026-12-30：casStatus 现在在表不回影响行数时 fail-closed；真实 TLTable 回 DB_R_RESULT
        f.runs.responder = m -> DB_UPDATE.equals(m.getAction())
                ? okResult().setParam(DB_R_RESULT, 1) : okResult();
        f.cp.finishRun("th-7", "COMPLETED", "done");
        Map<String, Object> fin = paramsOf(f.runs.lastOf(DB_UPDATE));
        check("finishRun 更新 status", fin != null && "COMPLETED".equals(fin.get("status")));

        f.runs.received.clear();
        check("abort 成功", f.cp.abort("th-7"));
        Map<String, Object> ab = paramsOf(f.runs.lastOf(DB_UPDATE));
        check("abort 设置 ABORTED", ab != null && "ABORTED".equals(ab.get("status")));
    }

    // ======================== 5. trace / list ========================

    private static void traceStripsPayloadUnlessFull() {
        Fixture f = new Fixture();
        f.checkpoints.responder = m -> {
            if (DB_QUERY.equals(m.getAction())) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("seq", 1);
                row.put("reason", "NODE_DONE");
                row.put("node_id", "a");
                row.put("created_at", 1L);
                row.put("payload", "{\"seq\":1}");
                return okResult().setParam(DB_R_RESULT, listOf(row));
            }
            return okResult();
        };
        List<Map<String, Object>> brief = f.cp.trace("th-8", 0, 10, false);
        check("trace 摘要不含 payload", brief.size() == 1 && !brief.get(0).containsKey("payload"));
        TLMsg briefQ = f.checkpoints.lastOf(DB_QUERY);
        check("trace 摘要 SQL 不取 payload（避免轮询搬大字段）",
                briefQ != null && !String.valueOf(briefQ.getStringParam(DB_P_SQL, "")).contains("payload"));
        List<Map<String, Object>> full = f.cp.trace("th-8", 0, 10, true);
        check("trace full 含 payload", full.size() == 1 && full.get(0).containsKey("payload"));
        TLMsg fullQ = f.checkpoints.lastOf(DB_QUERY);
        check("trace full SQL 取 payload",
                fullQ != null && String.valueOf(fullQ.getStringParam(DB_P_SQL, "")).contains("payload"));
    }

    private static void listRunsPassesOwnerAndLimit() {
        Fixture f = new Fixture();
        f.cp.listRuns("u1", "INTERRUPTED", 20);
        TLMsg q = f.runs.lastOf(DB_QUERY);
        Map<String, Object> params = paramsOf(q);
        check("listRuns 按 owner 过滤", q != null && params != null
                && "u1".equals(params.get("owner")));
        check("limit 夹紧并传入", params.get("lim") instanceof Number);
        check("listRuns 返回会话列（供 WebUI 恢复时切会话）", q != null
                && String.valueOf(q.getStringParam(DB_P_SQL, "")).contains("session_id")
                && String.valueOf(q.getStringParam(DB_P_SQL, "")).contains("root_session_id"));
    }

    private static void listRunsForRoundSql() {
        Fixture f = new Fixture();
        f.cp.listRunsForRound("u1", "round-9", 20);
        TLMsg q = f.runs.lastOf(DB_QUERY);
        String sql = q == null ? "" : String.valueOf(q.getStringParam(DB_P_SQL, ""));
        check("listRunsForRound SQL：owner+round 过滤", sql.contains("owner_user_id=?")
                && sql.contains("round_id=?"));
        check("listRunsForRound SQL：含 round_id/input_json 且按 created_at 升序",
                sql.contains("round_id") && sql.contains("input_json")
                        && sql.contains("order by created_at asc"));
        Map<String, Object> params = paramsOf(q);
        check("listRunsForRound 参数按占位符顺序", params != null
                && "u1".equals(params.get("owner")) && "round-9".equals(params.get("round"))
                && ((Number) params.getOrDefault("lim", 0)).intValue() == 20);
    }

    // ======================== 6. purge / sweep ========================

    private static void purgeUserDeletesBothTables() {
        Fixture f = new Fixture();
        f.runs.responder = m -> {
            if (DB_QUERY.equals(m.getAction())) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("thread_id", "th-purge");
                return okResult().setParam(DB_R_RESULT, listOf(row));
            }
            return okResult();
        };
        f.checkpoints.responder = m -> {
            if (DB_QUERY.equals(m.getAction())) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("cnt", 3);
                return okResult().setParam(DB_R_RESULT, listOf(row));
            }
            return okResult();
        };
        f.cp.purgeUser("u9");
        check("purge 删 checkpoints", f.checkpoints.firstOf(DB_DELETE) != null);
        check("purge 删 runs", f.runs.firstOf(DB_DELETE) != null);
    }

    private static void sweepMarksStaleRunning() {
        Fixture f = new Fixture();
        f.cp.sweepStaleRuns();
        TLMsg up = f.runs.firstOf(DB_UPDATE);
        check("sweep 更新 RUNNING 为 INTERRUPTED",
                up != null && String.valueOf(paramsOf(up).get("st")).equals("INTERRUPTED"));
    }

    // ======================== 测试替身 ========================

    /** 假表：记录收到的消息并返回脚本化结果（真实 TLTable 由数据库模块提供）。
     *  2026-12-31：UPDATE 默认回影响行数 1（appendSnapshot 推进游标 fail-closed，缺失 DB_R_RESULT 视为失败）。 */
    static final class FakeTable implements IObject {
        final List<TLMsg> received = new ArrayList<>();
        Function<TLMsg, TLMsg> responder = m -> DB_UPDATE.equals(m.getAction())
                ? okResult().setParam(DB_R_RESULT, 1) : okResult();

        @Override public String getName() { return "fakeTable"; }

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
        final TLWorkflowCheckpointer cp;

        Fixture() {
            TLAgentWorkflow caller = new TLAgentWorkflow("wf-checkpointer-selftest");
            cp = new TLWorkflowCheckpointer(caller, runs, checkpoints);
        }
    }

    // ======================== 辅助 ========================

    private static TLWorkflowSnapshot simpleSnapshot(String reason, String node) {
        TLWorkflowSnapshot s = new TLWorkflowSnapshot();
        s.reason = reason;
        s.nodeId = node;
        s.completed.add(node);
        s.nodeStatus.put(node, "DONE");
        TLMsg out = new TLMsg().setAction("chat")
                .setParam("aiResponse", "out-" + node);
        s.nodeOutputs.put(node, out);
        return s;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> paramsOf(TLMsg msg) {
        if (msg == null) return null;
        Object p = msg.getParam(DB_P_PARAMS);
        return p instanceof Map ? (Map<String, Object>) p : null;
    }

    private static String lastPayload(FakeTable table) {
        TLMsg insert = table.lastOf(DB_INSERT);
        Map<String, Object> params = paramsOf(insert);
        return params != null ? String.valueOf(params.get("payload")) : null;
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
