package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.db.TLDatabase;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 数据库版会话管理器——基于框架 database 模块实现。
 *
 * 双表：
 *   ai_sessions       — 会话汇总（列表、断点检测）
 *   ai_session_rounds — 轮次明细（加载完整历史）
 *
 * @author tianlong
 * @date 2026/8/2
 */
public class TLDatabaseSessionManager extends TLBaseSessionManager {

    private TLBaseModule roundsTable;  // ai_session_rounds
    private TLBaseModule sessTable;    // ai_sessions

    /** title 列迁移是否已完成（幂等探测；失败保持 false，下次写路径重试） */
    private volatile boolean titleColumnReady = false;
    /** pinned 列迁移是否已完成（同 title，老库自动加列） */
    private volatile boolean pinnedColumnReady = false;

    /**
     * 每会话下一个 round_seq 的缓存。新 roundId 取该会话当前最大值+1；
     * 同一 roundId 的 last-wins 重写沿用原 seq（见 resolveRoundSeq）。
     */
    private final ConcurrentHashMap<String, Long> roundSeqCounters = new ConcurrentHashMap<>();
    /** 每会话 round_seq 分配锁：把"查询 max + 递增"串行化，且 DB 查询在 CHM compute 之外（不持 bin 锁做 IO） */
    private final ConcurrentHashMap<String, Object> roundSeqLocks = new ConcurrentHashMap<>();

    /**
     * 存量库 round_seq 重复（历史版本全部落 1）的修复只做一次。
     * 失败保持 false，下次 loadRoundData 重试；修复按 id 重排，id 顺序即真实写入顺序。
     */
    private volatile boolean legacyRoundSeqRepaired = false;

    public TLDatabaseSessionManager() { super(); }
    public TLDatabaseSessionManager(String name) { super(name); }
    public TLDatabaseSessionManager(String name, TLObjectFactory modulefactory) { super(name, modulefactory); }

    @Override
    protected TLBaseModule init() {
        roundsTable = TLDatabase.getTable("aiSessionRounds", this);
        sessTable   = TLDatabase.getTable("aiSessions", this);
        return this;
    }

    @Override
    protected void setModuleParams() {
        super.setModuleParams();
        if (params != null && params.get("enableCheckpoint") != null)
            enableCheckpoint = Boolean.parseBoolean(params.get("enableCheckpoint"));
    }

    // ======================== storeRound ========================

    @Override
    @SuppressWarnings("unchecked")
    protected void storeRound(Map<String, Object> roundData) {
        storeRoundChecked(roundData);
    }

    /**
     * H-30/M3-23：返回真实写入结果——DB 错误通常以 RESULT=false 返回而不抛异常，
     * 旧实现 checkStoreResult 只打 WARN，调用方无条件 RESULT=true（假成功）。
     */
    @Override
    protected boolean storeRoundChecked(Map<String, Object> roundData) {
        // 惰性重试：init() 时数据库可能未就绪（多实例并发写 SQLite 时表模块初始化可能失败），
        // 每次保存前重试获取，就绪后自然恢复（否则会话汇总会静默丢失）
        if (roundsTable == null) roundsTable = TLDatabase.getTable("aiSessionRounds", this);
        ensureSessTable();   // 惰性获取 + title 列幂等迁移（老库不会自动加列）
        if (!enableCheckpoint) return true;
        if (roundsTable == null) {
            putLog("storeRound DB failed: roundsTable 不可用", LogLevel.WARN);
            return false;
        }
        boolean ok = true;
        try {
            String sessionId = (String) roundData.getOrDefault("sessionId", "");
            String roundId   = (String) roundData.getOrDefault("roundId", "");
            Object uidObj = roundData.get("userId");
            String roundUserId = uidObj == null ? "" : String.valueOf(uidObj);
            // 有 userId 的写操作带 user_id 条件（纵深防御：入口/会话管理器已守卫属主，
            // SQL 层再兜一层，防止知道 sessionId 就能删/改他人轮次与会话汇总）
            boolean scopedUser = !roundUserId.isEmpty();
            String messagesJson = gson.toJson(roundData.get("messages"));
            String pendingTcJson = roundData.containsKey("pendingToolCall")
                    ? gson.toJson(roundData.get("pendingToolCall")) : null;
            String state = (String) roundData.getOrDefault("state", "");
            int msgCount = roundData.get("messages") instanceof List
                    ? ((List<?>) roundData.get("messages")).size() : 0;

            // 1) 轮次明细：同 roundId 先删再插。
            // delete 与 insert 必须同一事务：insert 失败时不能把旧轮次删没了（会话历史会少一轮）。
            LinkedHashMap<String, Object> delP = null;
            if (roundId != null && !roundId.isEmpty()) {
                delP = new LinkedHashMap<>();
                delP.put("session_id", sessionId);
                delP.put("round_id", roundId);
                if (scopedUser) delP.put("user_id", roundUserId);
            }

            LinkedHashMap<String, Object> params = new LinkedHashMap<>();
            params.put("session_id", sessionId);
            params.put("user_id", roundData.getOrDefault("userId", ""));
            params.put("agent_name", roundData.getOrDefault("agentName", ""));
            params.put("round_id", roundId);
            params.put("round_seq", resolveRoundSeq(sessionId, roundId, roundData));
            params.put("state", state);
            params.put("user_message", roundData.getOrDefault("userMessage", ""));
            params.put("model", roundData.getOrDefault("model", ""));
            params.put("temperature", roundData.getOrDefault("temperature", 0.7));
            params.put("max_tokens", roundData.getOrDefault("maxTokens", 4096));
            params.put("messages", messagesJson);
            params.put("pending_tool_call", pendingTcJson);
            params.put("approval_id", roundData.getOrDefault(AI_P_APPROVAL_ID, null));
            params.put("created_at", System.currentTimeMillis());
            TLMsg insertRoundMsg = createMsg().setAction(DB_INSERT).setParam(DB_P_PARAMS, params);
            if (delP != null) {
                ArrayList<TLMsg> tx = new ArrayList<>(2);
                tx.add(createMsg().setAction(DB_DELETE)
                        .setParam(DB_P_SQL, "delete from [table] where session_id=? and round_id=?"
                                + (scopedUser ? " and user_id=?" : ""))
                        .setParam(DB_P_PARAMS, delP));
                tx.add(insertRoundMsg);
                ok &= checkStoreResult(putMsg(roundsTable, createMsg()
                        .setAction(DB_STARTTRANSACTION).setParam(DB_P_MSGLIST, tx)),
                        "store round transaction");
            } else {
                ok &= checkStoreResult(putMsg(roundsTable, insertRoundMsg), "insert round");
            }

            // 2) 会话汇总：UPDATE 已有 → 无命中则 INSERT（保留 created_at）
            if (sessTable != null) {
                LinkedHashMap<String, Object> upParams = new LinkedHashMap<>();
                upParams.put("state", state);
                upParams.put("agent_name", roundData.getOrDefault("agentName", ""));
                upParams.put("user_message", roundData.getOrDefault("userMessage", ""));
                upParams.put("msg_count", msgCount);
                upParams.put("last_active", System.currentTimeMillis());
                upParams.put("__sid", sessionId);
                if (scopedUser) upParams.put("__uid", roundUserId);
                ok &= checkStoreResult(putMsg(sessTable, createMsg().setAction(DB_UPDATE)
                        .setParam(DB_P_SQL, "update [table] set state=?,agent_name=?,"
                                + "user_message=?,msg_count=?,last_active=? where session_id=?"
                                + (scopedUser ? " and user_id=?" : ""))
                        .setParam(DB_P_PARAMS, upParams)), "update session");

                // 新会话：INSERT OR IGNORE（已存在则 UPDATE 已完成，INSERT 静默跳过）
                LinkedHashMap<String, Object> sessParams = new LinkedHashMap<>();
                sessParams.put("session_id", sessionId);
                sessParams.put("user_id", roundData.getOrDefault("userId", ""));
                sessParams.put("agent_name", roundData.getOrDefault("agentName", ""));
                sessParams.put("state", state);
                sessParams.put("user_message", roundData.getOrDefault("userMessage", ""));
                sessParams.put("msg_count", msgCount);
                sessParams.put("last_active", System.currentTimeMillis());
                sessParams.put("created_at", System.currentTimeMillis());
                ok &= checkStoreResult(putMsg(sessTable, createMsg()
                        .setAction(DB_INSERT)   // 必须带 action，否则 TLTable 无法分发（历史 bug：新会话行从未由 storeRound 创建）
                        .setParam(DB_P_SQL, "insert or ignore into [table] "
                                + "(session_id,user_id,agent_name,state,user_message,msg_count,last_active,created_at) "
                                + "values (?,?,?,?,?,?,?,?)")
                        .setParam(DB_P_PARAMS, sessParams)), "insert session");
            }
        } catch (Exception e) {
            putLog("storeRound DB failed: " + e.toString(), LogLevel.WARN);
            return false;
        }
        return ok;
    }

    /** storeRound 是 best-effort：DB 错误通常以 RESULT=false 返回而不抛异常，必须显式检查（返回是否成功） */
    private boolean checkStoreResult(TLMsg r, String op) {
        if (r == null || !r.parseBoolean(RESULT, false)) {
            putLog("storeRound DB " + op + " failed: "
                    + (r == null ? "null" : r.getStringParam("error", "")), LogLevel.WARN);
            return false;
        }
        return true;
    }

    /**
     * 会话属主：查 ai_sessions.user_id。DB 的 loadRoundData 只按 session_id 查，
     * 故显式 sessionId 的读取/续写/丢弃必须靠本方法做归属校验（防知道 ID 即越权）。
     */
    private final ThreadLocal<Boolean> ownerLookupError =
            ThreadLocal.withInitial(() -> Boolean.FALSE);

    @Override
    protected boolean supportsSessionOwnerLookup() { return true; }

    @Override
    protected void clearSessionOwnerLookupError() { ownerLookupError.remove(); }

    @Override
    protected boolean sessionOwnerLookupError() {
        return Boolean.TRUE.equals(ownerLookupError.get());
    }

    @Override
    protected String sessionOwnerOf(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return null;
        if (sessTable == null) ensureSessTable();
        if (sessTable == null) {
            ownerLookupError.set(true);   // 表不可用 ≠ 无属主
            return null;
        }
        try {
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("session_id", sessionId);
            TLMsg r = putMsg(sessTable, createMsg().setAction(DB_QUERY)
                    .setParam(DB_P_SQL, "select user_id from [table] where session_id=? limit 1")
                    .setParam(DB_P_PARAMS, p));
            java.util.List<java.util.Map<String, Object>> rows = getResultList(r);
            if (rows == null || rows.isEmpty()) return null;
            Object v = rows.get(0).get("user_id");
            // 行存在但 user_id 为空/缺失：返回 ""（与"行不存在"的 null 区分；denyIfNotOwner 据此 fail-closed）
            return v == null ? "" : String.valueOf(v);
        } catch (Exception e) {
            // 查询故障 ≠ 无属主：置错误标记，webui claim/stop 据此 fail-closed
            ownerLookupError.set(true);
            putLog("sessionOwnerOf failed: " + e, cn.tianlong.tlobject.modules.LogLevel.WARN);
            return null;
        }
    }

    // ======================== loadRoundData ========================

    @Override
    @SuppressWarnings("unchecked")
    protected java.util.List<java.util.Map<String, Object>> loadRoundData(String sessionId, String userId) {
        java.util.List<java.util.Map<String, Object>> rounds = new java.util.ArrayList<>();
        if (roundsTable == null) return rounds;
        ensureLegacyRoundSeq();
        try {
            LinkedHashMap<String, Object> params = new LinkedHashMap<>();
            params.put("session_id", sessionId);
            boolean scopeUser = userId != null && !userId.isEmpty();
            String sql = "select * from [table] where session_id=?"
                    + (scopeUser ? " and user_id=?" : "")
                    + " order by round_seq, id";
            if (scopeUser) params.put("user_id", userId);
            TLMsg result = putMsg(roundsTable, createMsg().setAction(DB_QUERY)
                    .setParam(DB_P_SQL, sql)
                    .setParam(DB_P_PARAMS, params));
            java.util.List<java.util.Map<String, Object>> rows = getResultList(result);
            if (rows == null) return rounds;

            for (java.util.Map<String, Object> row : rows) {
                Object msgJson = row.get("messages");
                if (msgJson instanceof String) {
                    try {
                        TLConversationHistory[] msgs = gson.fromJson((String) msgJson, TLConversationHistory[].class);
                        row.put("messages", new ArrayList<>(Arrays.asList(msgs)));
                    } catch (Exception e) { row.put("messages", new ArrayList<>()); }
                }
                Object ptc = row.get("pending_tool_call");
                if (ptc instanceof String && !((String) ptc).isEmpty()) {
                    try { row.put("pendingToolCall", gson.fromJson((String) ptc, TLToolCall.class)); }
                    catch (Exception ignored) {}
                }
                normalizeKeys(row);
                rounds.add(row);
            }
        } catch (Exception e) {
            putLog("loadRoundData DB failed: " + e.toString(), LogLevel.WARN);
        }
        return rounds;
    }

    // ======================== findIncompleteMeta（轮次明细开态待批优先 + 会话汇总兜底） ========================

    /**
     * 查找未完成断点。两类（都按 sessionId 可选限定）：
     *  a) 开态待批轮（黏住语义）：轮次明细表直接查 state=pending_approval——
     *     pending 是开态，直到被 resume 收尾；会话汇总表只有一行 state/last_active，
     *     其后任何新轮次写入（后台任务注入/其他写入）都会把它覆盖成 completed → 断点被藏起来（假成功一族）
     *  b) 会话汇总表 state in (checkpoint, pending_approval) 兜底（意外中断断点）
     */
    @Override
    @SuppressWarnings("unchecked")
    protected java.util.Map<String, Object> findIncompleteMeta(String userId, String sessionId) {
        return findIncompleteMeta(userId, sessionId, null);
    }

    /**
     * 带排除集合的未完成断点查找（全局探测：跳过正在本进程运行的会话）。
     * 显式 sessionId 查询不受 exclude 影响。
     */
    @Override
    @SuppressWarnings("unchecked")
    protected java.util.Map<String, Object> findIncompleteMeta(String userId, String sessionId,
                                                               java.util.Set<String> excludeSessionIds) {
        try {
            // 1) 开态待批轮优先（轮次明细表直接查 state）——其后新轮次写入不得隐藏断点
            if (roundsTable == null) roundsTable = TLDatabase.getTable("aiSessionRounds", this);
            if (roundsTable != null) {
                LinkedHashMap<String, Object> p = new LinkedHashMap<>();
                p.put("user_id", userId != null ? userId : "");
                p.put("state", SESSION_STATE_PENDING_APPROVAL);
                String sql = "select * from [table] where user_id=? and state=?";
                if (sessionId != null && !sessionId.isEmpty()) {
                    sql += " and session_id=?";
                    p.put("session_id", sessionId);
                } else {
                    // 全局断点探测忽略内部派生业务会话（biz:*，如 dialogAgent 的子 Agent aiagent_master）：
                    // 其失败/待批由父轮转成 tool 结果并收口，不是用户可恢复的断点（显式 sessionId 查询不受限）
                    sql += " and session_id not like ?";
                    p.put("excludeInternalPrefix", INTERNAL_SESSION_PREFIX + "%");
                    sql += appendNotInExclude(p, excludeSessionIds);
                }
                sql += " order by created_at desc limit 1";
                TLMsg pr = putMsg(roundsTable, createMsg().setAction(DB_QUERY)
                        .setParam(DB_P_SQL, sql)
                        .setParam(DB_P_PARAMS, p));
                java.util.List<java.util.Map<String, Object>> prows = getResultList(pr);
                if (prows != null && !prows.isEmpty()) {
                    java.util.Map<String, Object> row = prows.get(0);
                    normalizeKeys(row);
                    java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
                    result.put("sessionId", String.valueOf(row.getOrDefault("sessionId", "")));
                    result.put("state", SESSION_STATE_PENDING_APPROVAL);
                    result.put("agentName", String.valueOf(row.getOrDefault("agentName", "")));
                    result.put("userMessage", String.valueOf(row.getOrDefault("userMessage", "")));
                    result.put("roundSeq", row.getOrDefault("roundSeq", 0));
                    result.put("savedAt", System.currentTimeMillis());
                    Object aid = row.get(AI_P_APPROVAL_ID);
                    if (aid != null && !String.valueOf(aid).isEmpty()) result.put(AI_P_APPROVAL_ID, String.valueOf(aid));
                    return result;
                }
            }

            // 2) 兜底：会话汇总表（checkpoint / pending_approval）
            if (ensureSessTable() == null) return null;
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("user_id", userId != null ? userId : "");
            p.put("s_checkpoint", SESSION_STATE_CHECKPOINT);
            p.put("s_pending", SESSION_STATE_PENDING_APPROVAL);
            String sql = "select * from [table] where user_id=? and state in (?,?)";
            if (sessionId != null && !sessionId.isEmpty()) {
                sql += " and session_id=?";
                p.put("session_id", sessionId);
            } else {
                sql += " and session_id not like ?";
                p.put("excludeInternalPrefix", INTERNAL_SESSION_PREFIX + "%");
                sql += appendNotInExclude(p, excludeSessionIds);
            }
            sql += " order by last_active desc limit 1";
            TLMsg result = putMsg(sessTable, createMsg().setAction(DB_QUERY)
                    .setParam(DB_P_SQL, sql)
                    .setParam(DB_P_PARAMS, p));
            java.util.List<java.util.Map<String, Object>> rows = getResultList(result);
            if (rows == null || rows.isEmpty()) return null;
            return metaFromSessRow(rows.get(0));
        } catch (Exception e) { return null; }
    }

    /**
     * 追加全局探测的会话排除条件（正在运行的会话不是断点）。参数按 LinkedHashMap 插入顺序
     * 绑定占位符（与上面 user_id/state/excludeInternalPrefix 同口径），必须紧跟在对应 SQL 段后追加。
     */
    private static String appendNotInExclude(LinkedHashMap<String, Object> p,
                                             java.util.Set<String> excludeSessionIds) {
        if (excludeSessionIds == null || excludeSessionIds.isEmpty()) return "";
        StringBuilder ph = new StringBuilder();
        int i = 0;
        for (String ex : excludeSessionIds) {
            if (ex == null || ex.isEmpty()) continue;
            ph.append(ph.length() == 0 ? "?" : ",?");
            p.put("excludeSid_" + (i++), ex);
        }
        if (ph.length() == 0) return "";
        return " and session_id not in (" + ph + ")";
    }

    // ======================== findLatestMeta（查 ai_sessions） ========================

    @Override
    @SuppressWarnings("unchecked")
    protected java.util.Map<String, Object> findLatestMeta(String userId) {
        if (ensureSessTable() == null) return null;
        try {
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("user_id", userId != null ? userId : "");
            TLMsg result = putMsg(sessTable, createMsg().setAction(DB_QUERY)
                    .setParam(DB_P_SQL, "select * from [table] where user_id=? order by last_active desc limit 1")
                    .setParam(DB_P_PARAMS, p));
            java.util.List<java.util.Map<String, Object>> rows = getResultList(result);
            if (rows == null || rows.isEmpty()) return null;
            return metaFromSessRow(rows.get(0));
        } catch (Exception e) { return null; }
    }

    // ======================== listSessionsMeta（查 ai_sessions） ========================

    @Override
    @SuppressWarnings("unchecked")
    protected java.util.List<java.util.Map<String, Object>> listSessionsMeta(String userId) {
        java.util.List<java.util.Map<String, Object>> sessions = new java.util.ArrayList<>();
        if (ensureSessTable() == null) return sessions;
        try {
            String uid = userId != null ? userId : "";
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("user_id", uid);
            // 排除内部会话：task 前缀 = 定时任务的执行会话（每次都新建、last_active 一直在最前，
            // 不过滤会把用户会话列表刷满，且 autoResumeLast 会"接续"到任务会话上）。
            // 直查后按前缀在 Java 侧过滤——LIKE 下划线转义在 SQLite/MySQL 语义有差异，不冒这个险
            TLMsg result = putMsg(sessTable, createMsg().setAction(DB_QUERY)
                    .setParam(DB_P_SQL, "select * from [table] where user_id=? order by last_active desc")
                    .setParam(DB_P_PARAMS, p));
            java.util.List<java.util.Map<String, Object>> rows = getResultList(result);
            if (rows == null) return sessions;
            for (java.util.Map<String, Object> row : rows) {
                Object sid = row.get("session_id");
                if (sid != null && String.valueOf(sid).startsWith("task_")) continue;   // 内部任务执行会话
                if (sid != null && TLAiAgentParamString.isInternalSessionId(String.valueOf(sid))) continue;  // 内部派生业务会话
                sessions.add(metaFromSessRow(row));
            }
        } catch (Exception ignored) {}
        return sessions;
    }

    // ======================== deleteSessionData ========================

    @Override
    protected boolean deleteSessionData(String sessionId, String userId) {
        boolean scopedUser = userId != null && !userId.isEmpty();
        // 2026-12-31 审计1231-4 S5：roundsTable 不可用时旧实现静默跳过轮次删除仍返回 true →
        // 孤儿轮次让已删会话经 assembleSession "复活"。先惰性重试获取，仍不可用则 fail-closed
        if (roundsTable == null) roundsTable = TLDatabase.getTable("aiSessionRounds", this);
        if (roundsTable == null) {
            putLog("deleteSessionData: rounds table unavailable，拒绝删除（避免孤儿轮次复活会话）: "
                    + sessionId, cn.tianlong.tlobject.modules.LogLevel.WARN);
            return false;
        }
        if (ensureSessTable() == null) {
            putLog("deleteSessionData: sessions table unavailable，拒绝删除: " + sessionId,
                    cn.tianlong.tlobject.modules.LogLevel.WARN);
            return false;
        }
        boolean ok = true;
        // 人类会话删除时级联删除其内部派生业务会话（biz:<sid>）
        java.util.List<String> targets = new java.util.ArrayList<>();
        targets.add(sessionId);
        if (sessionId != null && !sessionId.isEmpty() && !TLAiAgentParamString.isInternalSessionId(sessionId))
            targets.add(INTERNAL_SESSION_PREFIX + sessionId);
        for (String target : targets) {
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("session_id", target);
            if (scopedUser) p.put("user_id", userId);
            String sql = "delete from [table] where session_id=?" + (scopedUser ? " and user_id=?" : "");
            if (roundsTable != null) {
                TLMsg rr = putMsg(roundsTable, createMsg().setAction(DB_DELETE)
                        .setParam(DB_P_SQL, sql)
                        .setParam(DB_P_PARAMS, new LinkedHashMap<>(p)));
                ok = deleteOk(rr) && ok;   // fail-closed：无响应/未明确成功都算失败
            }
            if (sessTable != null) {
                TLMsg sr = putMsg(sessTable, createMsg().setAction(DB_DELETE)
                        .setParam(DB_P_SQL, sql)
                        .setParam(DB_P_PARAMS, p));
                ok = deleteOk(sr) && ok;
            }
            // 内存序号缓存同步清掉：删除后以同 id 重建会话时从 1 重新起算，
            // 否则 queryMaxRoundSeq=0 与缓存旧值不一致，seq 从旧 max+1 起跳
            if (ok) {
                roundSeqCounters.remove(target);
                roundSeqLocks.remove(target);
            }
        }
        return ok;
    }

    /** 删除类消息的统一裁决：fail-closed（无响应或 RESULT 缺失/false 均为失败） */
    private static boolean deleteOk(TLMsg r) {
        return r != null && r.parseBoolean(RESULT, false);
    }

    // ======================== 用户级清理（彻底删除用户） ========================

    @Override
    protected TLMsg doListUserSessionIds(TLMsg msg) {
        String userId = msg.getStringParam("userId", "");
        TLBaseModule st = ensureSessTable();
        if (st == null)
            return createMsg().setParam(RESULT, false).setParam("error", "session_table_unavailable");
        if (roundsTable == null) roundsTable = TLDatabase.getTable("aiSessionRounds", this);
        java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
        collectSessionIds(ids, st, userId);
        if (roundsTable != null) collectSessionIds(ids, roundsTable, userId);
        return createMsg().setParam(RESULT, true)
                .setParam("sessionIds", new java.util.ArrayList<>(ids));
    }

    private void collectSessionIds(java.util.Set<String> ids, TLBaseModule table, String userId) {
        try {
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("uid", userId);
            TLMsg r = putMsg(table, createMsg().setAction(DB_QUERY)
                    .setParam(DB_P_SQL, "select session_id from [table] where user_id=?")
                    .setParam(DB_P_PARAMS, p));
            java.util.List<java.util.Map<String, Object>> rows = getResultList(r);
            if (rows == null) return;
            for (java.util.Map<String, Object> row : rows) {
                Object sid = row.get("session_id");
                if (sid != null && !String.valueOf(sid).isEmpty()) ids.add(String.valueOf(sid));
            }
        } catch (Exception ignored) { }
    }

    /**
     * 按用户删会话：先按 user_id 批量删（含 task_*，不能用 listSessionsMeta），
     * 再按 sessionIds 分批补删 user_id 为空/不一致的旧行。返回实际删除计数。
     */
    @Override
    protected synchronized TLMsg doPurgeUserSessions(TLMsg msg) {
        String userId = msg.getStringParam("userId", "");
        java.util.List<String> sessionIds = msg.getListParam("sessionIds", new java.util.ArrayList<>());
        TLBaseModule st = ensureSessTable();
        if (st == null)
            return createMsg().setParam(RESULT, false).setParam("error", "session_table_unavailable");
        if (roundsTable == null) roundsTable = TLDatabase.getTable("aiSessionRounds", this);
        // 2026-12-31 审计1231-4 S5：轮次表不可用时不能只删 sessions 就报成功（清理残留个人数据）
        if (roundsTable == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "rounds_table_unavailable")
                    .setParam("sessionsDeleted", 0).setParam("roundsDeleted", 0);
        }
        int sessions = countRows(st, "select count(*) as cnt from [table] where user_id=?", userId);
        int rounds = roundsTable == null ? 0
                : countRows(roundsTable, "select count(*) as cnt from [table] where user_id=?", userId);
        boolean ok = deleteRows(st, "delete from [table] where user_id=?", userId);
        if (roundsTable != null)
            ok = deleteRows(roundsTable, "delete from [table] where user_id=?", userId) && ok;
        for (int i = 0; i < sessionIds.size(); i += 200) {
            java.util.List<String> batch = sessionIds.subList(i, Math.min(i + 200, sessionIds.size()));
            sessions += countRowsIn(st, batch);
            rounds += roundsTable == null ? 0 : countRowsIn(roundsTable, batch);
            ok = deleteRowsIn(st, batch) && ok;
            if (roundsTable != null) ok = deleteRowsIn(roundsTable, batch) && ok;
        }
        for (String sid : sessionIds) {
            roundSeqCounters.remove(sid);
            roundSeqLocks.remove(sid);
        }
        return createMsg().setParam(RESULT, ok)
                .setParam("sessionsDeleted", sessions)
                .setParam("roundsDeleted", rounds);
    }

    private int countRows(TLBaseModule table, String sql, String userId) {
        try {
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("uid", userId);
            return countResult(putMsg(table, createMsg().setAction(DB_QUERY)
                    .setParam(DB_P_SQL, sql).setParam(DB_P_PARAMS, p)));
        } catch (Exception e) { return 0; }
    }

    private boolean deleteRows(TLBaseModule table, String sql, String userId) {
        try {
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("uid", userId);
            TLMsg r = putMsg(table, createMsg().setAction(DB_DELETE)
                    .setParam(DB_P_SQL, sql).setParam(DB_P_PARAMS, p));
            return deleteOk(r);   // fail-closed：旧实现 r==null||default true 把无响应当成功
        } catch (Exception e) { return false; }
    }

    private int countRowsIn(TLBaseModule table, java.util.List<String> ids) {
        if (ids.isEmpty()) return 0;
        try {
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            String sql = "select count(*) as cnt from [table] where session_id in ("
                    + placeholders(ids, p) + ")";
            return countResult(putMsg(table, createMsg().setAction(DB_QUERY)
                    .setParam(DB_P_SQL, sql).setParam(DB_P_PARAMS, p)));
        } catch (Exception e) { return 0; }
    }

    private boolean deleteRowsIn(TLBaseModule table, java.util.List<String> ids) {
        if (ids.isEmpty()) return true;
        try {
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            String sql = "delete from [table] where session_id in (" + placeholders(ids, p) + ")";
            TLMsg r = putMsg(table, createMsg().setAction(DB_DELETE)
                    .setParam(DB_P_SQL, sql).setParam(DB_P_PARAMS, p));
            return deleteOk(r);
        } catch (Exception e) { return false; }
    }

    private static String placeholders(java.util.List<String> ids, LinkedHashMap<String, Object> params) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('?');
            params.put("s" + i, ids.get(i));
        }
        return sb.toString();
    }

    private int countResult(TLMsg r) {
        java.util.List<java.util.Map<String, Object>> rows = getResultList(r);
        if (rows == null || rows.isEmpty()) return 0;
        Object v = rows.get(0).get("cnt");
        if (v instanceof Number) return ((Number) v).intValue();
        try { return Integer.parseInt(String.valueOf(v)); } catch (NumberFormatException e) { return 0; }
    }

    // ======================== setSessionTitle ========================

    /**
     * 写 ai_sessions.title。
     *
     * updated 用"先查再写"判定，而不是 UPDATE 的影响行数——TLTable 的 map 参数更新走
     * insertData（commons-dbutils runner.update 的返回值被丢弃），DB_R_RESULT 恒为 1，
     * 拿不到真实行数；反过来 UPDATE 的 WHERE 里仍保留 onlyIfEmpty/user_id 守卫做并发兜底。
     * 返回 false 的三种情况：会话不存在（或不属于该 userId）、已有标题且 onlyIfEmpty、写 SQL 报错。
     */
    @Override
    protected boolean setSessionTitle(String sessionId, String userId, String title, boolean onlyIfEmpty) {
        if (sessionId == null || sessionId.isEmpty()) return false;
        if (ensureSessTable() == null) return false;
        try {
            // 用户隔离：带了 userId 才加条件（老数据 user_id 可能为空串，无谓的 scoping 会拒掉合法改名）
            boolean scopeUser = userId != null && !userId.isEmpty();

            StringBuilder q = new StringBuilder("select title from [table] where session_id=?");
            LinkedHashMap<String, Object> qp = new LinkedHashMap<>();
            qp.put("session_id", sessionId);
            if (scopeUser) { q.append(" and user_id=?"); qp.put("user_id", userId); }
            TLMsg qr = putMsg(sessTable, createMsg().setAction(DB_QUERY)
                    .setParam(DB_P_SQL, q.toString())
                    .setParam(DB_P_PARAMS, qp)
                    .setParam(DB_P_RESULTTYPE, TLDatabase.RESULT_TYPE.MAPLIST));
            java.util.List<java.util.Map<String, Object>> rows = getResultList(qr);
            if (rows == null || rows.isEmpty()) return false;   // 会话不存在/查询失败
            if (onlyIfEmpty) {
                Object cur = rows.get(0).get("title");
                if (cur != null && !String.valueOf(cur).isEmpty()) return false;   // 已有标题
            }

            StringBuilder sql = new StringBuilder("update [table] set title=? where session_id=?");
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("title", title != null ? title : "");
            p.put("session_id", sessionId);
            if (onlyIfEmpty) sql.append(" and (title is null or title='')");
            if (scopeUser) { sql.append(" and user_id=?"); p.put("user_id", userId); }
            TLMsg r = putMsg(sessTable, createMsg().setAction(DB_UPDATE)
                    .setParam(DB_P_SQL, sql.toString())
                    .setParam(DB_P_PARAMS, p));
            boolean ok = r != null && r.parseBoolean(RESULT, false);
            // M3-34：条件 UPDATE（onlyIfEmpty 并发）或会话消失时命中 0 行——不能假成功
            if (ok) {
                long affected = r.getLongParam(DB_R_RESULT, 1L);
                if (affected == 0) return false;
            }
            // 写失败可能是 title 列被外部删除/DB 回滚：复位迁移标记，下次重试探测（极罕见但不留死状态）
            if (!ok) titleColumnReady = false;
            return ok;
        } catch (Exception e) {
            putLog("setSessionTitle DB failed: " + e, LogLevel.WARN);
            return false;
        }
    }

    // ======================== setSessionPinned ========================

    /** 写 ai_sessions.pinned；会话不存在/不属于该 userId 时返回 false。 */
    @Override
    protected boolean setSessionPinned(String sessionId, String userId, boolean pinned) {
        if (sessionId == null || sessionId.isEmpty()) return false;
        if (ensureSessTable() == null) return false;
        try {
            boolean scopeUser = userId != null && !userId.isEmpty();
            StringBuilder q = new StringBuilder("select session_id from [table] where session_id=?");
            LinkedHashMap<String, Object> qp = new LinkedHashMap<>();
            qp.put("session_id", sessionId);
            if (scopeUser) { q.append(" and user_id=?"); qp.put("user_id", userId); }
            TLMsg qr = putMsg(sessTable, createMsg().setAction(DB_QUERY)
                    .setParam(DB_P_SQL, q.toString())
                    .setParam(DB_P_PARAMS, qp)
                    .setParam(DB_P_RESULTTYPE, TLDatabase.RESULT_TYPE.MAPLIST));
            java.util.List<java.util.Map<String, Object>> rows = getResultList(qr);
            if (rows == null || rows.isEmpty()) return false;   // 会话不存在/查询失败

            StringBuilder sql = new StringBuilder("update [table] set pinned=? where session_id=?");
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("pinned", pinned ? 1 : 0);
            p.put("session_id", sessionId);
            if (scopeUser) { sql.append(" and user_id=?"); p.put("user_id", userId); }
            TLMsg r = putMsg(sessTable, createMsg().setAction(DB_UPDATE)
                    .setParam(DB_P_SQL, sql.toString())
                    .setParam(DB_P_PARAMS, p));
            boolean ok = r != null && r.parseBoolean(RESULT, false);
            if (!ok) pinnedColumnReady = false;   // 列被外部删除/DB 回滚：下次重试迁移
            return ok;
        } catch (Exception e) {
            putLog("setSessionPinned DB failed: " + e, LogLevel.WARN);
            return false;
        }
    }

    // ======================== 惰性初始化 + title 列迁移 ========================

    /** 惰性获取 ai_sessions 表引用（失败下次重试），并保证 title / pinned 列已迁移 */
    private synchronized TLBaseModule ensureSessTable() {
        if (sessTable == null) sessTable = TLDatabase.getTable("aiSessions", this);
        if (sessTable != null && !titleColumnReady) ensureTitleColumn();
        if (sessTable != null && !pinnedColumnReady) ensurePinnedColumn();
        return sessTable;
    }

    /**
     * 幂等迁移：老库的 ai_sessions 由旧建表 SQL 创建，没有 title 列。
     * 探测（SQLite: pragma table_info；MySQL 不支持 pragma → 回退 select 探测）→ 缺列则 ALTER。
     * 失败打 WARN 不致命，titleColumnReady 保持 false 下次重试。
     * 注意：查询出错时 TLTable 返回 RESULT=false 且不带 DB_R_RESULT，用后者是否存在判定"查询成功"。
     */
    private void ensureTitleColumn() {
        try {
            boolean has = false;
            TLMsg probe = putMsg(sessTable, createMsg().setAction(DB_QUERY)
                    .setParam(DB_P_SQL, "pragma table_info([table])")
                    .setParam(DB_P_RESULTTYPE, TLDatabase.RESULT_TYPE.MAPLIST));
            java.util.List<java.util.Map<String, Object>> cols = getResultList(probe);
            if (cols == null) {
                // 非 SQLite：pragma 语法错误 → 用 select 试列（能执行=列已存在，报错=缺列）
                TLMsg p2 = putMsg(sessTable, createMsg().setAction(DB_QUERY)
                        .setParam(DB_P_SQL, "select title from [table] limit 1")
                        .setParam(DB_P_RESULTTYPE, TLDatabase.RESULT_TYPE.MAPLIST));
                has = getResultList(p2) != null;
            } else {
                for (java.util.Map<String, Object> c : cols) {
                    Object n = c.get("name");
                    if (n != null && "title".equalsIgnoreCase(String.valueOf(n))) { has = true; break; }
                }
            }
            if (!has) {
                TLMsg r = putMsg(sessTable, createMsg().setAction(DB_UPDATE)
                        .setParam(DB_P_SQL, "alter table [table] add column title varchar(255) default ''"));
                if (r == null || !r.parseBoolean(RESULT, false)) {
                    putLog("ai_sessions 迁移失败：新增 title 列未成功（下次重试）", LogLevel.WARN);
                    return;
                }
                putLog("ai_sessions 迁移：新增 title 列", LogLevel.INFO);
            }
            titleColumnReady = true;
        } catch (Exception e) {
            putLog("ai_sessions title 列迁移异常（下次重试）: " + e, LogLevel.WARN);
        }
    }

    /** 幂等迁移：老库的 ai_sessions 没有 pinned 列（失败保持 false，下次重试）。 */
    private void ensurePinnedColumn() {
        try {
            boolean has = false;
            TLMsg probe = putMsg(sessTable, createMsg().setAction(DB_QUERY)
                    .setParam(DB_P_SQL, "pragma table_info([table])")
                    .setParam(DB_P_RESULTTYPE, TLDatabase.RESULT_TYPE.MAPLIST));
            java.util.List<java.util.Map<String, Object>> cols = getResultList(probe);
            if (cols == null) {
                TLMsg p2 = putMsg(sessTable, createMsg().setAction(DB_QUERY)
                        .setParam(DB_P_SQL, "select pinned from [table] limit 1")
                        .setParam(DB_P_RESULTTYPE, TLDatabase.RESULT_TYPE.MAPLIST));
                has = getResultList(p2) != null;
            } else {
                for (java.util.Map<String, Object> c : cols) {
                    Object n = c.get("name");
                    if (n != null && "pinned".equalsIgnoreCase(String.valueOf(n))) { has = true; break; }
                }
            }
            if (!has) {
                TLMsg r = putMsg(sessTable, createMsg().setAction(DB_UPDATE)
                        .setParam(DB_P_SQL, "alter table [table] add column pinned integer default 0"));
                if (r == null || !r.parseBoolean(RESULT, false)) {
                    putLog("ai_sessions 迁移失败：新增 pinned 列未成功（下次重试）", LogLevel.WARN);
                    return;
                }
                putLog("ai_sessions 迁移：新增 pinned 列", LogLevel.INFO);
            }
            pinnedColumnReady = true;
        } catch (Exception e) {
            putLog("ai_sessions pinned 列迁移异常（下次重试）: " + e, LogLevel.WARN);
        }
    }

    // ======================== round_seq 分配 / 存量修复 ========================

    /**
     * 新 roundId 分配该会话单调递增序号；同一 roundId 的 last-wins 重写沿用原序号。
     * Agent 侧不生成 roundSeq（buildRoundData 也不写），DB 后端必须自己保证，
     * 否则全部落默认 1，ORDER BY round_seq 在历史库上等于无排序。
     */
    private long resolveRoundSeq(String sessionId, String roundId, Map<String, Object> roundData) {
        if (sessionId == null) sessionId = "";
        Object explicit = roundData.get("roundSeq");
        if (explicit instanceof Number) return ((Number) explicit).longValue();
        Long existing = queryExistingRoundSeq(sessionId, roundId);
        if (existing != null) return existing;
        // R-02：每会话锁串行分配；DB 查询在锁内、CHM compute 之外（原实现把查询放进 compute
        // lambda：既持 bin 锁做阻塞 IO，又把查询失败返回的 0 永久缓存导致 round_seq 与历史重复）。
        Object lock = roundSeqLocks.computeIfAbsent(sessionId, k -> new Object());
        synchronized (lock) {
            Long cached = roundSeqCounters.get(sessionId);
            long base;
            if (cached == null) {
                long queried = queryMaxRoundSeq(sessionId);   // 无行=0；查询失败=-1
                if (queried < 0) {
                    // 失败值绝不进缓存（下次重试查询）；本次用毫秒时间戳兜底，保证 > 历史小序号且唯一
                    long fallback = System.currentTimeMillis();
                    putLog("resolveRoundSeq: 查询历史 max round_seq 失败，本次用时间戳兜底 seq="
                            + fallback + "（不缓存，下次重试） session=" + sessionId, LogLevel.WARN);
                    return fallback;
                }
                base = queried;
            } else {
                base = cached;
            }
            long next = base + 1;
            roundSeqCounters.put(sessionId, next);
            return next;
        }
    }

    /** 同一 roundId 已存在的序号；没有返回 null。 */
    private Long queryExistingRoundSeq(String sessionId, String roundId) {
        if (roundsTable == null || roundId == null || roundId.isEmpty()) return null;
        try {
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("sid", sessionId);
            p.put("rid", roundId);
            TLMsg r = putMsg(roundsTable, createMsg().setAction(DB_QUERY)
                    .setParam(DB_P_SQL, "select round_seq from [table] where session_id=? and round_id=? limit 1")
                    .setParam(DB_P_PARAMS, p));
            java.util.List<java.util.Map<String, Object>> rows = getResultList(r);
            if (rows == null || rows.isEmpty()) return null;
            java.util.Map<String, Object> row = rows.get(0);
            Object v = row.containsKey("round_seq") ? row.get("round_seq") : row.get("roundSeq");
            return objToLong(v);
        } catch (Exception e) {
            putLog("queryExistingRoundSeq failed: " + e, LogLevel.WARN);
            return null;
        }
    }

    /** 会话当前最大 round_seq；无行返回 0；查询失败（异常/无响应）返回 -1（调用方不得缓存失败值）。 */
    private long queryMaxRoundSeq(String sessionId) {
        try {
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("sid", sessionId);
            TLMsg r = putMsg(roundsTable, createMsg().setAction(DB_QUERY)
                    .setParam(DB_P_SQL, "select max(round_seq) as max_seq from [table] where session_id=?")
                    .setParam(DB_P_PARAMS, p));
            if (r == null) return -1L;
            java.util.List<java.util.Map<String, Object>> rows = getResultList(r);
            if (rows == null) return -1L;   // 无结果载荷（DB 不可用/错误响应）视为失败，不缓存
            if (rows.isEmpty()) return 0L;
            java.util.Map<String, Object> row = rows.get(0);
            Object v = row.containsKey("max_seq") ? row.get("max_seq") : row.values().iterator().next();
            return objToLong(v);
        } catch (Exception e) {
            putLog("queryMaxRoundSeq failed: " + e, LogLevel.WARN);
            return -1L;
        }
    }

    /**
     * 存量修复：历史版本所有轮的 round_seq 都是 1（buildRoundData 不写、storeRound 默认 1）。
     * 对“时序有重复序号”的会话按 id 重排（id 是自增主键，顺序即真实写入顺序）。
     * 幂等：修复后各轮 seq 为唯一的 id，下一次 group by 不再命中。
     */
    private void ensureLegacyRoundSeq() {
        if (legacyRoundSeqRepaired || roundsTable == null) return;
        synchronized (this) {
            if (legacyRoundSeqRepaired) return;
            try {
                TLMsg q = putMsg(roundsTable, createMsg().setAction(DB_QUERY)
                        .setParam(DB_P_SQL, "select session_id from [table] group by session_id "
                                + "having count(*) > count(distinct round_seq)"));
                java.util.List<java.util.Map<String, Object>> dups = getResultList(q);
                if (dups == null || dups.isEmpty()) {
                    legacyRoundSeqRepaired = true;
                    return;
                }
                int fixed = 0;
                for (java.util.Map<String, Object> row : dups) {
                    Object sidObj = row.containsKey("session_id") ? row.get("session_id") : row.get("sessionId");
                    String sid = sidObj == null ? "" : String.valueOf(sidObj);
                    if (sid.isEmpty()) { fixed++; continue; }
                    LinkedHashMap<String, Object> p = new LinkedHashMap<>();
                    p.put("sid", sid);
                    TLMsg u = putMsg(roundsTable, createMsg().setAction(DB_UPDATE)
                            .setParam(DB_P_SQL, "update [table] set round_seq = id where session_id=?")
                            .setParam(DB_P_PARAMS, p));
                    if (u != null && u.parseBoolean(RESULT, true)) fixed++;
                    else putLog("round_seq 回填失败: session=" + sid, LogLevel.WARN);
                }
                if (fixed == dups.size()) {
                    legacyRoundSeqRepaired = true;
                    roundSeqCounters.clear();   // 修复后旧缓存失效，下次按新 max 初始化
                    putLog("ai_session_rounds round_seq 回填完成: " + fixed + " 个会话按 id 重排",
                            LogLevel.INFO);
                } else {
                    putLog("ai_session_rounds round_seq 回填部分失败，下次 load 重试", LogLevel.WARN);
                }
            } catch (Exception e) {
                putLog("ai_session_rounds round_seq 回填异常（下次重试）: " + e, LogLevel.WARN);
            }
        }
    }

    // ======================== 辅助方法 ========================

    @SuppressWarnings("unchecked")
    private java.util.List<java.util.Map<String, Object>> getResultList(TLMsg result) {
        if (result == null) return null;
        java.util.List<java.util.Map<String, Object>> list =
                (java.util.List<java.util.Map<String, Object>>) result.getListParam(DB_R_RESULT, null);
        if (list != null) return list;
        java.util.Map<String, Object> single = (java.util.Map<String, Object>) result.getParam(DB_R_RESULT, Map.class);
        if (single != null) { java.util.List<java.util.Map<String, Object>> w = new java.util.ArrayList<>(); w.add(single); return w; }
        return null;
    }

    private void normalizeKeys(java.util.Map<String, Object> row) {
        if (row.containsKey("session_id")) row.put("sessionId", row.get("session_id"));
        if (row.containsKey("user_id")) row.put("userId", row.get("user_id"));
        if (row.containsKey("agent_name")) row.put("agentName", row.get("agent_name"));
        if (row.containsKey("round_id")) row.put("roundId", row.get("round_id"));
        if (row.containsKey("round_seq")) row.put("roundSeq", objToInt(row.get("round_seq")));
        if (row.containsKey("user_message")) row.put("userMessage", row.get("user_message"));
        // approvalId 别名：基类 doFindIncomplete/discardPendingRound 按 AI_P_APPROVAL_ID（camelCase）取用
        if (row.containsKey("approval_id")) row.put(AI_P_APPROVAL_ID, row.get("approval_id"));
        // maxTokens 别名：discard 重存按 load 出的行回写，无别名时 storeRound 落回 4096 默认（DB resume/trace 读不到真值）
        if (row.containsKey("max_tokens")) row.put("maxTokens", objToInt(row.get("max_tokens")));
    }

    private java.util.Map<String, Object> metaFromSessRow(java.util.Map<String, Object> row) {
        java.util.Map<String, Object> meta = new java.util.LinkedHashMap<>();
        meta.put("sessionId", row.getOrDefault("session_id", ""));
        meta.put("state", row.getOrDefault("state", ""));
        meta.put("agentName", row.getOrDefault("agent_name", ""));
        meta.put("userMessage", row.getOrDefault("user_message", ""));
        meta.put("title", strOf(row.get("title")));   // 老库/未迁移时列缺失 → 空串（契约：无标题=空串）
        meta.put("pinned", objToInt(row.getOrDefault("pinned", 0)) > 0);
        meta.put("savedAt", objToLong(row.getOrDefault("last_active", 0L)));
        meta.put("count", objToInt(row.getOrDefault("msg_count", 0)));
        return meta;
    }

    /** null → ""（row 里键存在值为 null 时 getOrDefault 也返回 null，不能直接用 getOrDefault） */
    private String strOf(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private int objToInt(Object v) {
        if (v instanceof Integer) return (Integer) v;
        if (v instanceof Long) return ((Long) v).intValue();
        if (v instanceof Number) return ((Number) v).intValue();
        return 0;
    }

    private long objToLong(Object v) {
        if (v instanceof Long) return (Long) v;
        if (v instanceof Integer) return ((Integer) v).longValue();
        if (v instanceof Number) return ((Number) v).longValue();
        return 0L;
    }
}
