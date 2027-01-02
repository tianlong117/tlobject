package cn.tianlong.tlobject.aiagent.workflow;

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
 * 工作流 checkpoint 的数据库读写（runs 主表 + checkpoints 全量快照表）。
 *
 * <p>沿用项目表模块模式（{@code TLDatabase.getTable} + {@code DB_INSERT/DB_QUERY/
 * DB_UPDATE/DB_DELETE} 消息 + {@code [table]} 占位），不引入新依赖。本类不做鉴权、
 * 不做图解码——鉴权在 {@code TLAgentWorkflow}，图/快照编解码在对应 codec 类。
 *
 * <p>快照写入失败不抛异常：返回 false 并把 runs.degraded 置 1（checkpoint 是旁路，
 * 不能拖垮工作流执行）。
 *
 * @author tianlong
 * @since 2026/12/5
 */
public class TLWorkflowCheckpointer implements TLParamString, WorkflowCheckpointStore {

    /** 进程启动时刻：用于启动清扫（只收口"上一个进程"遗留的 RUNNING 行）。 */
    private static final long PROCESS_START = System.currentTimeMillis();

    private final TLBaseModule caller;
    private final IObject runsTable;
    private final IObject checkpointsTable;

    /** threadId → 已写入的最大 seq（beginRun/loadRun 时播种；终态收口时移除防长期增长） */
    private final Map<String, Integer> lastSeq = new ConcurrentHashMap<>();

    /** 终态状态（命中后清 lastSeq 内存游标） */
    private static final java.util.Set<String> TERMINAL_STATUSES =
            java.util.Set.of("COMPLETED", "FAILED", "ABORTED", "EXPIRED");

    /** ai_workflow_runs.version 列是否已就绪（老库幂等迁移；2026-12-28） */
    private volatile boolean versionColumnReady = false;
    /** ai_workflow_runs.message 列是否已就绪（M-W8：状态迁移原因落库；老库幂等迁移） */
    private volatile boolean messageColumnReady = false;

    public TLWorkflowCheckpointer(TLBaseModule caller, IObject runsTable, IObject checkpointsTable) {
        if (caller == null || runsTable == null || checkpointsTable == null) {
            throw new IllegalArgumentException("checkpointer 依赖 caller/runsTable/checkpointsTable");
        }
        this.caller = caller;
        this.runsTable = runsTable;
        this.checkpointsTable = checkpointsTable;
    }

    // ======================== 运行主记录 ========================

    /**
     * 登记一次运行（status=RUNNING）。threadId 已存在时按状态拒绝：
     * RUNNING → 并发/未收口；中断类 → 应走 workflowResume；终态 → 换新幂等键。
     */
    public synchronized BeginResult beginRun(String threadId, String workflowName, String ownerUserId,
                                             String sessionId, String rootSessionId, String roundId,
                                             String graphSnapshot, String graphHash, String inputJson,
                                             int maxParallel, long workflowTimeout) {
        if (threadId == null || threadId.trim().isEmpty()) {
            return BeginResult.fail("threadId required");
        }
        RunRecord existing = loadRun(threadId);
        if (existing != null) {
            String st = existing.status == null ? "" : existing.status;
            switch (st) {
                case "RUNNING":
                    return BeginResult.fail("thread '" + threadId
                            + "' is running; use workflowResume/workflowAbort first");
                case "COMPLETED":
                case "ABORTED":
                case "EXPIRED":
                    return BeginResult.fail("thread '" + threadId
                            + "' is terminal (" + st + "); use a new workflowThreadId");
                default:
                    return BeginResult.fail("thread '" + threadId
                            + "' is " + st + "; use workflowResume to continue it");
            }
        }

        long now = System.currentTimeMillis();
        LinkedHashMap<String, Object> p = new LinkedHashMap<>();
        p.put("thread_id", threadId);
        p.put("workflow_name", workflowName == null ? "" : workflowName);
        p.put("owner_user_id", ownerUserId == null ? "" : ownerUserId);
        p.put("session_id", sessionId == null ? "" : sessionId);
        p.put("root_session_id", rootSessionId == null ? "" : rootSessionId);
        p.put("round_id", roundId == null ? "" : roundId);
        p.put("graph_hash", graphHash);
        p.put("graph_snapshot", graphSnapshot);
        p.put("input_json", inputJson);
        p.put("status", "RUNNING");
        p.put("max_parallel", maxParallel);
        p.put("workflow_timeout", workflowTimeout);
        p.put("last_seq", 0);
        p.put("degraded", 0);
        p.put("created_at", now);
        p.put("updated_at", now);
        TLMsg r = caller.putMsg(runsTable, caller.createMsg().setAction(DB_INSERT)
                .setParam(DB_P_SQL, "insert into [table] (thread_id,workflow_name,owner_user_id,"
                        + "session_id,root_session_id,round_id,graph_hash,graph_snapshot,input_json,"
                        + "status,max_parallel,workflow_timeout,last_seq,degraded,created_at,updated_at) "
                        + "values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")
                .setParam(DB_P_PARAMS, p));
        if (!ok(r)) {
            return BeginResult.fail("db insert failed: " + err(r));
        }
        lastSeq.put(threadId, 0);
        return BeginResult.ok();
    }

    /** 追加一份全量快照（seq 由本类分配）。失败 → 标 degraded 并返回 false。 */
    public synchronized boolean appendSnapshot(String threadId, TLWorkflowSnapshot snapshot) {
        if (threadId == null || snapshot == null) return false;
        int seq = nextSeq(threadId);
        snapshot.seq = seq;
        List<String> degradedFields = new ArrayList<>();
        String payload;
        try {
            payload = snapshot.toJson(degradedFields);
        } catch (RuntimeException e) {
            markDegraded(threadId);
            return false;
        }
        long now = System.currentTimeMillis();
        // 1) 先 CAS 推进游标（条件：仍 RUNNING）：失败/无响应/DB 错误一律不插快照——
        //    旧实现先插快照再推游标，游标没推进时留下孤儿行，下次重拉 last_seq 后
        //    主键冲突导致该 run 后续所有快照永久失败；且 null 响应（affectedRows=-1）被当成功。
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
        // 2026-12-31 审计 M6：-1（表未回 DB_R_RESULT）不能当成功——与 casStatus 同为 fail-closed，
        // 否则无法确认"仍 RUNNING"时会插孤儿快照并推进游标
        if (upAffected <= 0) {
            if (upAffected < 0) {
                caller.putLog("checkpoint: 更新游标未返回影响行数（DB_R_RESULT），fail-closed 视为失败: run "
                        + threadId, cn.tianlong.tlobject.modules.LogLevel.WARN);
                markDegraded(threadId);
            } else {
                caller.putLog("checkpoint: run " + threadId + " 已非 RUNNING，快照 seq=" + seq
                        + " 不再推进游标（run 已被收口/清扫）", cn.tianlong.tlobject.modules.LogLevel.WARN);
            }
            return false;
        }
        // 游标已推进：内存 seq 立即跟上（即便下面插行失败，下次也从 seq+1 继续，不撞孤儿主键）
        lastSeq.put(threadId, seq);

        // 2) 插入全量快照
        LinkedHashMap<String, Object> p = new LinkedHashMap<>();
        p.put("thread_id", threadId);
        p.put("seq", seq);
        p.put("reason", snapshot.reason == null ? "" : snapshot.reason);
        p.put("node_id", snapshot.nodeId == null ? "" : snapshot.nodeId);
        p.put("payload", payload);
        p.put("created_at", now);
        TLMsg r = caller.putMsg(checkpointsTable, caller.createMsg().setAction(DB_INSERT)
                .setParam(DB_P_SQL, "insert into [table] (thread_id,seq,reason,node_id,payload,created_at)"
                        + " values (?,?,?,?,?,?)")
                .setParam(DB_P_PARAMS, p));
        if (!ok(r)) {
            // 撞主键（历史孤儿行等）：回查 max(seq) 回退，避免之后每次分配同 seq 永久失败
            int maxSeq = maxSnapshotSeq(threadId);
            if (maxSeq > seq) lastSeq.put(threadId, maxSeq);
            markDegraded(threadId);
            return false;
        }

        if (!degradedFields.isEmpty()) {
            // 产出字段有不可序列化项：run 行标记，恢复时明确告警
            markDegraded(threadId);
        }
        return true;
    }

    /** 快照表当前最大 seq（只在插入失败时回查；查询失败返回 -1） */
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

    public synchronized void finishRun(String threadId, String status, String message) {
        if (threadId == null || status == null) return;
        // M2-22：CAS（仅 RUNNING 可迁终态）+ 影响行数校验——旧实现无条件 UPDATE 且忽略 ok()：
        // 会覆写他进程终态，并无条件清 lastSeq（后续 appendSnapshot seq 重算可能与已有主键冲突）
        if (!casStatus(threadId, status, message, "RUNNING")) {
            caller.putLog("finishRun: CAS 未命中（run 不存在或已是终态），保留已有状态: "
                    + threadId + " -> " + status, cn.tianlong.tlobject.modules.LogLevel.WARN);
        }
    }

    public synchronized boolean abort(String threadId) {
        if (threadId == null) return false;
        // CAS：仅非 RUNNING 且非终态可放弃（RUNNING 由执行引擎收尾；终态拒绝覆盖）
        return casStatus(threadId, "ABORTED", "aborted",
                "INTERRUPTED", "TIMEOUT", "PARTIAL", "FAILED");
    }

    /**
     * 状态迁移 CAS（条件 UPDATE + version+1 + 影响行数判定）。跨进程防双恢复：
     * resume 抢占使用 {@code fromStatuses=观察到的状态}，两实例只有一个 UPDATE 命中行。
     * 注意：并发正确性靠的是 WHERE 里的 status 条件（行上取行锁后条件求值）；
     * {@code version=version+1} 只做版本号递增（乐观锁/审计用），不在 WHERE 中参与判定。
     */
    @Override
    public synchronized boolean casStatus(String threadId, String toStatus, String message,
                                          String... fromStatuses) {
        if (threadId == null || toStatus == null) return false;
        boolean hasVer = versionColumnReady || ensureVersionColumn();
        boolean hasMsg = messageColumnReady || ensureMessageColumn();
        StringBuilder sql = new StringBuilder("update [table] set status=?");
        LinkedHashMap<String, Object> p = new LinkedHashMap<>();
        p.put("status", toStatus);
        if (hasMsg) {
            sql.append(",message=?");
            p.put("message", message == null ? "" : message);
        }
        if (hasVer) sql.append(",version=version+1");
        sql.append(",updated_at=?");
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
        // 表实现未返回影响行数（DB_R_RESULT）：不能凭 RESULT=true 当命中——条件 UPDATE 0 行匹配
        // 时 SQL 仍执行成功，会让两个实例同时 resume 都拿到 true（2026-12-30 审计 P2）。
        // 与接口默认实现一致 fail-closed，并告警便于发现不兼容的表实现。
        if (ok(r)) {
            caller.putLog("casStatus: 表实现未返回影响行数（DB_R_RESULT），fail-closed 视为未命中: thread="
                    + threadId, cn.tianlong.tlobject.modules.LogLevel.WARN);
        }
        return false;
    }

    /** UPDATE 影响行数（DB_R_RESULT）；未返回时 -1（调用方退化为 RESULT 判据） */
    static int affectedRows(TLMsg r) {
        if (r == null) return -1;
        Object v = r.getParam(DB_R_RESULT);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v != null) {
            try { return Integer.parseInt(String.valueOf(v)); } catch (NumberFormatException ignored) { }
        }
        return -1;
    }

    /**
     * 老库幂等迁移：ai_workflow_runs 补 version 列（仿 ai_sessions.pinned 的 pragma/select 探测）。
     * 失败不抛（返回 false → casStatus 退化为不带 version 的状态条件 UPDATE，仍能防双恢复）。
     */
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

    /** M-W8：确保 message 列存在（状态迁移原因落库；老库幂等迁移，SQLite/MySQL 均支持 add column）。 */
    private boolean ensureMessageColumn() {
        try {
            boolean has = false;
            TLMsg probe = caller.putMsg(runsTable, caller.createMsg().setAction(DB_QUERY)
                    .setParam(DB_P_SQL, "pragma table_info([table])")
                    .setParam(DB_P_RESULTTYPE, cn.tianlong.tlobject.db.TLDatabase.RESULT_TYPE.MAPLIST));
            List<Map<String, Object>> cols = rowsOf(probe);
            if (cols == null) {
                TLMsg p2 = caller.putMsg(runsTable, caller.createMsg().setAction(DB_QUERY)
                        .setParam(DB_P_SQL, "select message from [table] limit 1")
                        .setParam(DB_P_RESULTTYPE, cn.tianlong.tlobject.db.TLDatabase.RESULT_TYPE.MAPLIST));
                has = rowsOf(p2) != null;
            } else {
                for (Map<String, Object> c : cols) {
                    Object n = c.get("name");
                    if (n != null && "message".equalsIgnoreCase(String.valueOf(n))) { has = true; break; }
                }
            }
            if (!has) {
                TLMsg r = caller.putMsg(runsTable, caller.createMsg().setAction(DB_UPDATE)
                        .setParam(DB_P_SQL, "alter table [table] add column message varchar(1024) default ''"));
                if (!ok(r)) return false;
            }
            messageColumnReady = true;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 启动清扫：上一个进程遗留的 RUNNING 行收口为 INTERRUPTED（单实例部署前提）。 */
    public synchronized void sweepStaleRuns() {
        LinkedHashMap<String, Object> p = new LinkedHashMap<>();
        p.put("st", "INTERRUPTED");
        p.put("updated_at", System.currentTimeMillis());
        p.put("cutoff", PROCESS_START);
        caller.putMsg(runsTable, caller.createMsg().setAction(DB_UPDATE)
                .setParam(DB_P_SQL, "update [table] set status=?,updated_at=?"
                        + " where status='RUNNING' and updated_at < ?")
                .setParam(DB_P_PARAMS, p));
    }

    // ======================== 读取 ========================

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
        rec.workflowName = str(row, "workflow_name");
        rec.ownerUserId = str(row, "owner_user_id");
        rec.sessionId = str(row, "session_id");
        rec.rootSessionId = str(row, "root_session_id");
        rec.roundId = str(row, "round_id");
        rec.graphHash = str(row, "graph_hash");
        rec.graphSnapshot = str(row, "graph_snapshot");
        rec.inputJson = str(row, "input_json");
        rec.status = str(row, "status");
        rec.lastSeq = num(row, "last_seq", 0);
        rec.version = num(row, "version", 0);
        rec.degraded = num(row, "degraded", 0) != 0;
        rec.maxParallel = num(row, "max_parallel", 0);
        rec.workflowTimeout = num(row, "workflow_timeout", 0L);
        rec.createdAt = num(row, "created_at", 0L);
        rec.updatedAt = num(row, "updated_at", 0L);
        // 2026-12-30 审计：loadRun 未加锁而 appendSnapshot 会推进内存游标，直接 put 可能把
        // 并发线程已推进的 lastSeq 写回旧值 → 下次分配重复 seq、主键冲突丢快照。取 max。
        // 终态 run 不再写快照：不回填游标（否则每次/查询 loadRun 都会把刚清的条目加回去）。
        if (rec.status == null || !TERMINAL_STATUSES.contains(rec.status))
            lastSeq.merge(threadId, rec.lastSeq, Math::max);
        return rec;
    }

    /** 读最新一份全量快照（恢复不重放，只读这一份）。 */
    public TLWorkflowSnapshot loadLatestSnapshot(String threadId) {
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
            return TLWorkflowSnapshot.fromJson(payload);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 读取指定 seq 的全量快照（Fork 用）。 */
    public TLWorkflowSnapshot loadSnapshotAt(String threadId, int seq) {
        if (threadId == null || seq <= 0) return null;
        LinkedHashMap<String, Object> p = new LinkedHashMap<>();
        p.put("thread_id", threadId);
        p.put("seq", seq);
        TLMsg r = caller.putMsg(checkpointsTable, caller.createMsg().setAction(DB_QUERY)
                .setParam(DB_P_SQL, "select payload from [table] where thread_id=? and seq=?")
                .setParam(DB_P_PARAMS, p));
        List<Map<String, Object>> rows = rowsOf(r);
        if (rows == null || rows.isEmpty()) return null;
        String payload = str(rows.get(0), "payload");
        if (payload == null || payload.isEmpty()) return null;
        try {
            return TLWorkflowSnapshot.fromJson(payload);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 状态演进序列（摘要；full=true 附完整 payload）。 */
    public List<Map<String, Object>> trace(String threadId, int fromSeq, int toSeq, boolean full) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (threadId == null) return out;
        LinkedHashMap<String, Object> p = new LinkedHashMap<>();
        p.put("thread_id", threadId);
        p.put("from", fromSeq);
        p.put("to", toSeq);
        // 摘要模式不取 payload（每份快照是全量状态，轮询时别搬大字段）
        String sql = full
                ? "select seq,reason,node_id,created_at,payload from [table]"
                  + " where thread_id=? and seq between ? and ? order by seq"
                : "select seq,reason,node_id,created_at from [table]"
                  + " where thread_id=? and seq between ? and ? order by seq";
        TLMsg r = caller.putMsg(checkpointsTable, caller.createMsg().setAction(DB_QUERY)
                .setParam(DB_P_SQL, sql)
                .setParam(DB_P_PARAMS, p));
        List<Map<String, Object>> rows = rowsOf(r);
        if (rows == null) return out;
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = new LinkedHashMap<>(row);
            if (!full) item.remove("payload");
            out.add(item);
        }
        return out;
    }

    /** 本用户的运行列表（按最近更新倒序）。 */
    public List<Map<String, Object>> listRuns(String ownerUserId, String status, int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        int lim = Math.max(1, Math.min(limit <= 0 ? 50 : limit, 200));
        LinkedHashMap<String, Object> p = new LinkedHashMap<>();
        p.put("owner", ownerUserId == null ? "" : ownerUserId);
        String sql = "select thread_id,workflow_name,status,last_seq,degraded,created_at,updated_at,"
                + "session_id,root_session_id from [table] where owner_user_id=?";
        if (status != null && !status.isEmpty()) {
            sql += " and status=?";
            p.put("st", status);
        }
        sql += " order by updated_at desc limit ?";
        p.put("lim", lim);
        TLMsg r = caller.putMsg(runsTable, caller.createMsg().setAction(DB_QUERY)
                .setParam(DB_P_SQL, sql).setParam(DB_P_PARAMS, p));
        List<Map<String, Object>> rows = rowsOf(r);
        if (rows != null) out.addAll(rows);
        return out;
    }

    /**
     * 按轮次查运行明细（会话断点恢复联动）：owner + round_id，created_at 升序；
     * 带 input_json 供调用方解码原始 toolId/skillInput（仅本方法搬大字段，普通列表不搬）。
     */
    public List<Map<String, Object>> listRunsForRound(String ownerUserId, String roundId, int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (roundId == null || roundId.isEmpty()) return out;
        int lim = Math.max(1, Math.min(limit <= 0 ? 50 : limit, 200));
        LinkedHashMap<String, Object> p = new LinkedHashMap<>();
        p.put("owner", ownerUserId == null ? "" : ownerUserId);
        p.put("round", roundId);
        p.put("lim", lim);
        TLMsg r = caller.putMsg(runsTable, caller.createMsg().setAction(DB_QUERY)
                .setParam(DB_P_SQL, "select thread_id,workflow_name,status,round_id,session_id,"
                        + "root_session_id,last_seq,created_at,updated_at,input_json from [table]"
                        + " where owner_user_id=? and round_id=? order by created_at asc limit ?")
                .setParam(DB_P_PARAMS, p));
        List<Map<String, Object>> rows = rowsOf(r);
        if (rows != null) out.addAll(rows);
        return out;
    }

    // ======================== 清理 ========================

    /** 彻底删除用户数据：先按归属查到 threadId 再逐条删快照（不再硬编码表名子查询），最后删 run 行。 */
    public synchronized void purgeUser(String ownerUserId) {
        if (ownerUserId == null) return;
        LinkedHashMap<String, Object> p = new LinkedHashMap<>();
        p.put("owner", ownerUserId);
        TLMsg q = caller.putMsg(runsTable, caller.createMsg().setAction(DB_QUERY)
                .setParam(DB_P_SQL, "select thread_id from [table] where owner_user_id=?")
                .setParam(DB_P_PARAMS, p));
        List<Map<String, Object>> rows = rowsOf(q);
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
                .setParam(DB_P_PARAMS, p));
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
