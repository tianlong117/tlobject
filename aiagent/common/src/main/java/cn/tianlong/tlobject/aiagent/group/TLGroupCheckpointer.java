package cn.tianlong.tlobject.aiagent.group;

import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLParamString;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Agent 组 checkpoint 的数据库读写（runs 主表 + checkpoints 全量快照表）。
 *
 * <p>沿用项目表模块模式（{@code TLDatabase.getTable} + {@code DB_INSERT/DB_QUERY/
 * DB_UPDATE/DB_DELETE} 消息 + {@code [table]} 占位），与
 * {@code TLWorkflowCheckpointer} 同构。本类不做鉴权——鉴权在 {@code TLAgentGroup}。</p>
 *
 * <p>快照写入失败不抛异常：返回 false 并把 runs.degraded 置 1（checkpoint 是旁路，
 * 不能拖垮组执行）。</p>
 *
 * @author tianlong
 * @since 2026/12/12
 */
public class TLGroupCheckpointer implements GroupCheckpointStore, TLParamString {

    /** 进程启动时刻：用于启动清扫（只收口“上一个进程”遗留的 RUNNING 行）。 */
    private static final long PROCESS_START = System.currentTimeMillis();

    private final TLBaseModule caller;
    private final IObject runsTable;
    private final IObject checkpointsTable;

    /** threadId → 已写入的最大 seq（终态收口时移除防长期增长） */
    private final Map<String, Integer> lastSeq = new ConcurrentHashMap<>();

    /** 终态状态（命中后清 lastSeq 内存游标） */
    private static final java.util.Set<String> TERMINAL_STATUSES =
            java.util.Set.of("COMPLETED", "FAILED", "ABORTED", "EXPIRED");

    /** ai_group_runs.version 列是否已就绪（老库幂等迁移；2026-12-28） */
    private volatile boolean versionColumnReady = false;

    public TLGroupCheckpointer(TLBaseModule caller, IObject runsTable, IObject checkpointsTable) {
        if (caller == null || runsTable == null || checkpointsTable == null) {
            throw new IllegalArgumentException("checkpointer 依赖 caller/runsTable/checkpointsTable");
        }
        this.caller = caller;
        this.runsTable = runsTable;
        this.checkpointsTable = checkpointsTable;
    }

    // ======================== 运行主记录 ========================

    @Override
    public synchronized BeginResult beginRun(RunRecord rec) {
        if (rec == null || rec.threadId == null || rec.threadId.trim().isEmpty()) {
            return BeginResult.fail("threadId required");
        }
        RunRecord existing = loadRun(rec.threadId);
        if (existing != null) {
            String st = existing.status == null ? "" : existing.status;
            switch (st) {
                case "RUNNING":
                    return BeginResult.fail("group run '" + rec.threadId + "' is running");
                case "COMPLETED":
                case "FAILED":
                case "EXPIRED":
                    return BeginResult.fail("group run '" + rec.threadId
                            + "' is terminal (" + st + ")");
                default:
                    return BeginResult.fail("group run '" + rec.threadId + "' is " + st
                            + "; use groupResume to continue it");
            }
        }

        long now = System.currentTimeMillis();
        LinkedHashMap<String, Object> p = new LinkedHashMap<>();
        p.put("thread_id", rec.threadId);
        p.put("group_name", nz(rec.groupName));
        p.put("owner_user_id", nz(rec.ownerUserId));
        p.put("session_id", nz(rec.sessionId));
        p.put("root_session_id", nz(rec.rootSessionId));
        p.put("round_id", nz(rec.roundId));
        p.put("tool_id", nz(rec.toolId));
        p.put("tool_name", nz(rec.toolName));
        p.put("caller_agent", nz(rec.callerAgent));
        p.put("mode", nz(rec.mode));
        p.put("member_names", nz(rec.memberNames));
        p.put("input_json", rec.inputJson == null ? "{}" : rec.inputJson);
        p.put("status", "RUNNING");
        p.put("last_seq", 0);
        p.put("degraded", 0);
        p.put("final_output", nz(rec.finalOutput));
        p.put("created_at", now);
        p.put("updated_at", now);
        TLMsg r = caller.putMsg(runsTable, caller.createMsg().setAction(DB_INSERT)
                .setParam(DB_P_SQL, "insert into [table] (thread_id,group_name,owner_user_id,"
                        + "session_id,root_session_id,round_id,tool_id,tool_name,caller_agent,"
                        + "mode,member_names,input_json,status,last_seq,degraded,final_output,"
                        + "created_at,updated_at) "
                        + "values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")
                .setParam(DB_P_PARAMS, p));
        if (!ok(r)) return BeginResult.fail("db insert failed: " + err(r));
        lastSeq.put(rec.threadId, 0);
        return BeginResult.ok();
    }

    @Override
    public synchronized boolean appendSnapshot(String threadId, TLGroupSnapshot snapshot) {
        if (threadId == null || snapshot == null) return false;
        int seq = nextSeq(threadId);
        snapshot.seq = seq;
        String payload;
        try {
            payload = snapshot.toJson();
        } catch (RuntimeException e) {
            markDegraded(threadId);
            return false;
        }
        long now = System.currentTimeMillis();
        // 1) 先 CAS 推进游标（仅 RUNNING 可推进）；失败/无响应不插快照，避免孤儿行主键冲突
        LinkedHashMap<String, Object> up = new LinkedHashMap<>();
        up.put("last_seq", seq);
        up.put("updated_at", now);
        up.put("thread_id", threadId);
        TLMsg upR = caller.putMsg(runsTable, caller.createMsg().setAction(DB_UPDATE)
                .setParam(DB_P_SQL, "update [table] set last_seq=?,updated_at=? where thread_id=? and status='RUNNING'")
                .setParam(DB_P_PARAMS, up));
        if (!ok(upR)) {
            markDegraded(threadId);
            return false;
        }
        int upAffected = affectedRows(upR);
        // 2026-12-31 审计 M6：-1（表未回 DB_R_RESULT）不能当成功，与 casStatus 同口径 fail-closed
        if (upAffected <= 0) {
            if (upAffected < 0) {
                caller.putLog("checkpoint: 更新 group 游标未返回影响行数（DB_R_RESULT），fail-closed 视为失败: run "
                        + threadId, cn.tianlong.tlobject.modules.LogLevel.WARN);
                markDegraded(threadId);
            } else {
                caller.putLog("checkpoint: group run " + threadId + " 已非 RUNNING，快照 seq=" + seq
                        + " 不再推进游标", cn.tianlong.tlobject.modules.LogLevel.WARN);
            }
            return false;
        }
        lastSeq.put(threadId, seq);

        // 2) 插入全量快照
        LinkedHashMap<String, Object> p = new LinkedHashMap<>();
        p.put("thread_id", threadId);
        p.put("seq", seq);
        p.put("reason", nz(snapshot.reason));
        p.put("member_id", "");
        p.put("payload", payload);
        p.put("created_at", now);
        TLMsg r = caller.putMsg(checkpointsTable, caller.createMsg().setAction(DB_INSERT)
                .setParam(DB_P_SQL, "insert into [table] (thread_id,seq,reason,member_id,payload,created_at)"
                        + " values (?,?,?,?,?,?)")
                .setParam(DB_P_PARAMS, p));
        if (!ok(r)) {
            int maxSeq = maxSnapshotSeq(threadId);
            if (maxSeq > seq) lastSeq.put(threadId, maxSeq);
            markDegraded(threadId);
            return false;
        }
        return true;
    }

    /** 快照表当前最大 seq（只在插入失败时回查；失败返回 -1） */
    private int maxSnapshotSeq(String threadId) {
        try {
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("thread_id", threadId);
            TLMsg q = caller.putMsg(checkpointsTable, caller.createMsg().setAction(DB_QUERY)
                    .setParam(DB_P_SQL, "select max(seq) as max_seq from [table] where thread_id=?")
                    .setParam(DB_P_PARAMS, p));
            List<Map<String, Object>> rows = rowsOf(q);
            if (rows != null && !rows.isEmpty()) {
                Object v = rows.get(0).get("max_seq");
                if (v instanceof Number) return ((Number) v).intValue();
                if (v != null) return Integer.parseInt(String.valueOf(v));
            }
        } catch (Exception ignored) { }
        return -1;
    }

    @Override
    public synchronized void finishRun(String threadId, String status, String finalOutput) {
        if (threadId == null || status == null) return;
        lastSeq.remove(threadId);   // 终态收口：清内存游标
        LinkedHashMap<String, Object> p = new LinkedHashMap<>();
        p.put("status", status);
        p.put("final_output", finalOutput == null ? "" : finalOutput);
        p.put("updated_at", System.currentTimeMillis());
        p.put("thread_id", threadId);
        caller.putMsg(runsTable, caller.createMsg().setAction(DB_UPDATE)
                .setParam(DB_P_SQL, "update [table] set status=?,final_output=?,updated_at=?"
                        + " where thread_id=?")
                .setParam(DB_P_PARAMS, p));
    }

    /**
     * 状态迁移 CAS（条件 UPDATE + version+1 + 影响行数判定）：跨进程防双恢复/防状态互相覆盖。
     * 并发正确性靠 WHERE 里的 status 条件；version=version+1 只做版本号递增（不在 WHERE 参与判定）。
     */
    @Override
    public synchronized boolean casStatus(String threadId, String toStatus, String finalOutput,
                                          String... fromStatuses) {
        if (threadId == null || toStatus == null) return false;
        boolean hasVer = versionColumnReady || ensureVersionColumn();
        StringBuilder sql = new StringBuilder("update [table] set status=?");
        LinkedHashMap<String, Object> p = new LinkedHashMap<>();
        p.put("status", toStatus);
        if (hasVer) sql.append(",version=version+1");
        sql.append(",final_output=?,updated_at=?");
        p.put("final_output", finalOutput == null ? "" : finalOutput);
        p.put("updated_at", System.currentTimeMillis());
        sql.append(" where thread_id=?");
        p.put("thread_id", threadId);
        int n = 0;
        if (fromStatuses != null) {
            StringBuilder in = new StringBuilder();
            for (String fs : fromStatuses) {
                if (fs == null) continue;
                if (in.length() > 0) in.append(',');
                in.append('?');
                p.put("fs" + (n++), fs);
            }
            if (in.length() > 0) sql.append(" and status in (").append(in).append(')');
        }
        TLMsg r = caller.putMsg(runsTable, caller.createMsg().setAction(DB_UPDATE)
                .setParam(DB_P_SQL, sql.toString())
                .setParam(DB_P_PARAMS, p));
        int affected = affectedRows(r);
        if (affected >= 0) {
            boolean hit = ok(r) && affected > 0;
            if (hit && TERMINAL_STATUSES.contains(toStatus)) lastSeq.remove(threadId);
            return hit;
        }
        // 表实现未返回影响行数（DB_R_RESULT）：fail-closed + 告警（见 TLWorkflowCheckpointer 同口径）
        if (ok(r)) {
            caller.putLog("casStatus: 表实现未返回影响行数（DB_R_RESULT），fail-closed 视为未命中: thread="
                    + threadId, cn.tianlong.tlobject.modules.LogLevel.WARN);
        }
        return false;
    }

    private static int affectedRows(TLMsg r) {
        if (r == null) return -1;
        Object v = r.getParam(DB_R_RESULT);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v != null) {
            try { return Integer.parseInt(String.valueOf(v)); } catch (NumberFormatException ignored) { }
        }
        return -1;
    }

    /** 老库幂等迁移：ai_group_runs 补 version 列（探测同 TLWorkflowCheckpointer；失败退化为无 version 条件 UPDATE） */
    private boolean ensureVersionColumn() {
        try {
            boolean has = false;
            TLMsg probe = caller.putMsg(runsTable, caller.createMsg().setAction(DB_QUERY)
                    .setParam(DB_P_SQL, "pragma table_info([table])")
                    .setParam(DB_P_RESULTTYPE, cn.tianlong.tlobject.db.TLDatabase.RESULT_TYPE.MAPLIST));
            List<Map<String, Object>> cols = rowsOf(probe);
            if (cols == null) {
                TLMsg p2 = caller.putMsg(runsTable, caller.createMsg().setAction(DB_QUERY)
                        .setParam(DB_P_SQL, "select version from [table] limit 1")
                        .setParam(DB_P_RESULTTYPE, cn.tianlong.tlobject.db.TLDatabase.RESULT_TYPE.MAPLIST));
                has = rowsOf(p2) != null;
            } else {
                for (Map<String, Object> c : cols) {
                    Object n = c.get("name");
                    if (n != null && "version".equalsIgnoreCase(String.valueOf(n))) { has = true; break; }
                }
            }
            if (!has) {
                TLMsg r = caller.putMsg(runsTable, caller.createMsg().setAction(DB_UPDATE)
                        .setParam(DB_P_SQL, "alter table [table] add column version integer not null default 0"));
                if (!ok(r)) return false;
            }
            versionColumnReady = true;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 启动清扫：上一个进程遗留的 RUNNING 行收口为 INTERRUPTED（单实例部署前提）。 */
    @Override
    public synchronized void sweepStaleRuns() {
        LinkedHashMap<String, Object> p = new LinkedHashMap<>();
        p.put("updated_at", System.currentTimeMillis());
        p.put("cutoff", PROCESS_START);
        caller.putMsg(runsTable, caller.createMsg().setAction(DB_UPDATE)
                .setParam(DB_P_SQL, "update [table] set status='INTERRUPTED',updated_at=?"
                        + " where status='RUNNING' and updated_at < ?")
                .setParam(DB_P_PARAMS, p));
    }

    // ======================== 读取 ========================

    @Override
    public RunRecord loadRun(String threadId) {
        if (threadId == null) return null;
        LinkedHashMap<String, Object> p = new LinkedHashMap<>();
        p.put("thread_id", threadId);
        TLMsg r = caller.putMsg(runsTable, caller.createMsg().setAction(DB_QUERY)
                .setParam(DB_P_SQL, "select * from [table] where thread_id=?")
                .setParam(DB_P_PARAMS, p));
        List<Map<String, Object>> rows = rowsOf(r);
        if (rows == null || rows.isEmpty()) return null;
        Map<String, Object> row = rows.get(0);
        RunRecord rec = new RunRecord();
        rec.threadId = str(row, "thread_id");
        rec.groupName = str(row, "group_name");
        rec.ownerUserId = str(row, "owner_user_id");
        rec.sessionId = str(row, "session_id");
        rec.rootSessionId = str(row, "root_session_id");
        rec.roundId = str(row, "round_id");
        rec.toolId = str(row, "tool_id");
        rec.toolName = str(row, "tool_name");
        rec.callerAgent = str(row, "caller_agent");
        rec.mode = str(row, "mode");
        rec.memberNames = str(row, "member_names");
        rec.inputJson = str(row, "input_json");
        rec.status = str(row, "status");
        rec.finalOutput = str(row, "final_output");
        rec.lastSeq = num(row, "last_seq", 0);
        rec.version = num(row, "version", 0);
        rec.degraded = num(row, "degraded", 0) != 0;
        rec.createdAt = num(row, "created_at", 0L);
        rec.updatedAt = num(row, "updated_at", 0L);
        // 同 TLWorkflowCheckpointer：并发 appendSnapshot 推进过的内存游标不得被 DB 旧值覆盖；
        // 终态 run 不回填（避免清掉的游标每次 loadRun 又被加回来）
        if (rec.status == null || !TERMINAL_STATUSES.contains(rec.status))
            lastSeq.merge(threadId, rec.lastSeq, Math::max);
        return rec;
    }

    @Override
    public TLGroupSnapshot loadLatestSnapshot(String threadId) {
        if (threadId == null) return null;
        LinkedHashMap<String, Object> p = new LinkedHashMap<>();
        p.put("thread_id", threadId);
        TLMsg r = caller.putMsg(checkpointsTable, caller.createMsg().setAction(DB_QUERY)
                .setParam(DB_P_SQL, "select payload from [table] where thread_id=?"
                        + " order by seq desc limit 1")
                .setParam(DB_P_PARAMS, p));
        List<Map<String, Object>> rows = rowsOf(r);
        if (rows == null || rows.isEmpty()) return null;
        String payload = str(rows.get(0), "payload");
        if (payload == null || payload.isEmpty()) return null;
        try {
            return TLGroupSnapshot.fromJson(payload);
        } catch (IllegalArgumentException e) {
            return null;   // 快照损坏与 workflow 侧同口径：按不可用处理
        }
    }

    @Override
    public List<Map<String, Object>> listRunsForRound(String ownerUserId, String roundId, int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (roundId == null || roundId.isEmpty()) return out;
        int lim = Math.max(1, Math.min(limit <= 0 ? 50 : limit, 200));
        LinkedHashMap<String, Object> p = new LinkedHashMap<>();
        p.put("owner", ownerUserId == null ? "" : ownerUserId);
        p.put("round", roundId);
        p.put("lim", lim);
        TLMsg r = caller.putMsg(runsTable, caller.createMsg().setAction(DB_QUERY)
                .setParam(DB_P_SQL, "select thread_id,group_name,status,round_id,session_id,"
                        + "root_session_id,tool_id,tool_name,caller_agent,mode,last_seq,degraded,"
                        + "final_output,created_at,updated_at,input_json from [table]"
                        + " where owner_user_id=? and round_id=? order by created_at asc limit ?")
                .setParam(DB_P_PARAMS, p));
        List<Map<String, Object>> rows = rowsOf(r);
        if (rows != null) out.addAll(rows);
        return out;
    }

    // ======================== 清理 ========================

    /** 彻底删除用户数据：先按归属查 threadId，再删快照，最后删 run 行。 */
    @Override
    public synchronized void purgeUser(String ownerUserId) {
        if (ownerUserId == null) return;
        LinkedHashMap<String, Object> q = new LinkedHashMap<>();
        q.put("owner", ownerUserId);
        TLMsg r = caller.putMsg(runsTable, caller.createMsg().setAction(DB_QUERY)
                .setParam(DB_P_SQL, "select thread_id from [table] where owner_user_id=?")
                .setParam(DB_P_PARAMS, q));
        List<Map<String, Object>> rows = rowsOf(r);
        if (rows == null) {
            // 查询失败时不能删 run 行（会留下无主快照且再也无法按 threadId 清理）
            caller.putLog("purgeUser: 查询 runs 失败，跳过删除避免孤儿快照: user=" + ownerUserId,
                    cn.tianlong.tlobject.modules.LogLevel.WARN);
            return;
        }
        for (Map<String, Object> row : rows) {
            String tid = str(row, "thread_id");
            if (tid == null || tid.isEmpty()) continue;
            lastSeq.remove(tid);
            LinkedHashMap<String, Object> d = new LinkedHashMap<>();
            d.put("thread_id", tid);
            caller.putMsg(checkpointsTable, caller.createMsg().setAction(DB_DELETE)
                    .setParam(DB_P_SQL, "delete from [table] where thread_id=?")
                    .setParam(DB_P_PARAMS, d));
        }
        caller.putMsg(runsTable, caller.createMsg().setAction(DB_DELETE)
                .setParam(DB_P_SQL, "delete from [table] where owner_user_id=?")
                .setParam(DB_P_PARAMS, q));
    }

    // ======================== 内部 ========================

    private int nextSeq(String threadId) {
        Integer cached = lastSeq.get(threadId);
        if (cached != null) return cached + 1;
        RunRecord rec = loadRun(threadId);
        return (rec != null ? rec.lastSeq : 0) + 1;
    }

    private void markDegraded(String threadId) {
        LinkedHashMap<String, Object> p = new LinkedHashMap<>();
        p.put("degraded", 1);
        p.put("updated_at", System.currentTimeMillis());
        p.put("thread_id", threadId);
        caller.putMsg(runsTable, caller.createMsg().setAction(DB_UPDATE)
                .setParam(DB_P_SQL, "update [table] set degraded=?,updated_at=? where thread_id=?")
                .setParam(DB_P_PARAMS, p));
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private static boolean ok(TLMsg r) {
        return r != null && r.parseBoolean(RESULT, false);
    }

    private static String err(TLMsg r) {
        return r == null ? "null result" : r.getStringParam("error", "");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rowsOf(TLMsg r) {
        if (r == null) return null;
        Object list = r.getListParam(DB_R_RESULT, null);
        if (list instanceof List) return (List<Map<String, Object>>) list;
        Object single = r.getParam(DB_R_RESULT, Map.class);
        if (single instanceof Map) {
            List<Map<String, Object>> one = new ArrayList<>();
            one.add((Map<String, Object>) single);
            return one;
        }
        return null;
    }

    private static String str(Map<String, Object> row, String key) {
        Object v = row.get(key);
        return v == null ? null : String.valueOf(v);
    }

    private static int num(Map<String, Object> row, String key, int def) {
        Object v = row.get(key);
        if (v instanceof Number) return ((Number) v).intValue();
        try { return v == null ? def : Integer.parseInt(String.valueOf(v)); }
        catch (NumberFormatException e) { return def; }
    }

    private static long num(Map<String, Object> row, String key, long def) {
        Object v = row.get(key);
        if (v instanceof Number) return ((Number) v).longValue();
        try { return v == null ? def : Long.parseLong(String.valueOf(v)); }
        catch (NumberFormatException e) { return def; }
    }
}
