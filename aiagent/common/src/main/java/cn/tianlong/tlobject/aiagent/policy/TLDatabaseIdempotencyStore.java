package cn.tianlong.tlobject.aiagent.policy;

import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLParamString;
import cn.tianlong.tlobject.modules.LogLevel;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 工具副作用幂等存储——数据库实现（2027-01-01）。
 *
 * <p>与 {@link TLMemoryIdempotencyStore} 语义对齐（NEW/IN_PROGRESS/REPLAY、执行代次 token、
 * 失败墓碑、TTL、上限淘汰不淘汰 RUNNING），差别是状态落数据库表
 * （{@code ai_tool_idempotency}，见 demo {@code database_config.xml}）：
 * <b>进程重启/多实例共享同一张表时，已完成调用的重放缓存不再丢失</b>。</p>
 *
 * <p>表结构（主键 {@code key_hash = sha256(key)}，避免把长 scope/参数键直接当索引）：
 * key_hash / idem_key（调试用原文）/ tool_name / status（RUNNING|DONE|FAILED 墓碑）/
 * token（代次）/ ttl_ms / expire_at / output / payload（JSON，按 payloadClass 反序列化）/
 * created_at / updated_at。</p>
 *
 * <p><b>故障策略 fail-open</b>：幂等是"防重复副作用"的兜底而非恰好一次承诺——DB 不可用/
 * 表不可写时 {@link #begin} 记 WARN 后按 NEW 放行（工具照常执行，只是本次不受幂等保护），
 * {@link #complete}/{@link #fail} 返回 false。与工作流 checkpoint（旁路不拖垮执行）同一取向：
 * 不能因为幂等表故障让所有工具调用都失败。</p>
 *
 * <p>并发：方法 {@code synchronized} 保证单实例内原子；跨实例靠条件 UPDATE
 * （以旧 token + 旧 status 作 CAS 条件）抢占过期条目/失败墓碑，INSERT 主键冲突时回读裁决。
 * 表实现不返回影响行数（DB_R_RESULT=-1）时回读确认。</p>
 *
 * @author tianlong
 * @since 2027/1/1
 */
public class TLDatabaseIdempotencyStore implements TLToolIdempotencyStore, TLParamString {

    public static final String TABLE_DEFAULT = "aiToolIdempotency";

    private static final String ST_RUNNING = "RUNNING";
    private static final String ST_DONE = "DONE";
    /** 失败墓碑：允许同 token 的迟到成功恢复 DONE；新 begin 可接管 */
    private static final String ST_FAILED = "FAILED";

    private static final long PURGE_INTERVAL_MS = 60_000L;
    private static final long WARN_INTERVAL_MS = 60_000L;
    private static final int EVICT_MAX_PER_PASS = 200;

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private static final String SQL_SELECT_ROW =
            "select status,token,ttl_ms,expire_at,output,payload from [table] where key_hash=?";
    private static final String SQL_INSERT =
            "insert into [table] (key_hash,idem_key,tool_name,status,token,ttl_ms,expire_at,"
                    + "output,payload,created_at,updated_at) values (?,?,?,?,?,?,?,?,?,?,?)";
    private static final String SQL_CLAIM =
            "update [table] set status=?,token=?,tool_name=?,ttl_ms=?,expire_at=?,output=?,payload=?,"
                    + "updated_at=? where key_hash=? and token=? and status=?";
    private static final String SQL_COMPLETE =
            "update [table] set status=?,output=?,payload=?,expire_at=?,updated_at=? "
                    + "where key_hash=? and token=? and status=?";
    private static final String SQL_FAIL =
            "update [table] set status=?,expire_at=?,updated_at=? "
                    + "where key_hash=? and token=? and status=?";
    // P3-12：TTL 清理不删 RUNNING 行（与内存实现「TTL 不淘汰 RUNNING」及类注释一致）——
    // 超 TTL 仍在跑的长任务占位必须保留，否则同 key 重试会与在跑执行并发双跑副作用
    private static final String SQL_PURGE = "delete from [table] where expire_at < ? and status<>'RUNNING'";
    private static final String SQL_COUNT_ACTIVE =
            "select count(*) as cnt from [table] where status<>? and expire_at>=?";
    private static final String SQL_COUNT_ALL = "select count(*) as cnt from [table]";
    private static final String SQL_EVICT_PICK =
            "select key_hash from [table] where status=? order by updated_at asc, key_hash asc limit ";
    private static final String SQL_EVICT_DELETE =
            "delete from [table] where key_hash=? and status='DONE'";

    private final TLBaseModule caller;
    private final IObject table;
    /** payload JSON 反序列化目标类（如 TLToolExecutor.ToolResult）；null 时 payload 按 JSON 文本存取 */
    private final Class<?> payloadClass;
    /** 行数上限（<=0 不限）；超限时淘汰最旧的 DONE 行，RUNNING/墓碑不淘汰 */
    private final int maxEntries;
    /** M-A6：DB 故障策略——false=默认 fail-open（按首次执行放行）；true=fail-closed（拒绝执行） */
    private final boolean failClosed;

    private long lastPurgeAt = 0L;
    private long lastWarnAt = 0L;

    public TLDatabaseIdempotencyStore(TLBaseModule caller, IObject table, Class<?> payloadClass) {
        this(caller, table, payloadClass, 2000);
    }

    public TLDatabaseIdempotencyStore(TLBaseModule caller, IObject table,
                                      Class<?> payloadClass, int maxEntries) {
        this(caller, table, payloadClass, maxEntries, false);
    }

    public TLDatabaseIdempotencyStore(TLBaseModule caller, IObject table,
                                      Class<?> payloadClass, int maxEntries, boolean failClosed) {
        if (caller == null || table == null)
            throw new IllegalArgumentException("idempotency db store 依赖 caller/table");
        this.caller = caller;
        this.table = table;
        this.payloadClass = payloadClass;
        this.maxEntries = Math.max(0, maxEntries);
        this.failClosed = failClosed;
    }

    /** DB 故障时的统一出口：fail-open 放行（带新 token 保证本次执行完成可收口），fail-closed 拒绝执行 */
    private BeginResult dbFailure(String msg, String key) {
        warnDb(msg);
        if (failClosed)
            return new BeginResult(BeginStatus.IN_PROGRESS,
                    "幂等存储不可用，按 fail-closed 拒绝执行（idempotencyDbFailClosed=true）");
        return new BeginResult(BeginStatus.NEW, null, UUID.randomUUID().toString(), null);
    }

    // ======================== TLToolIdempotencyStore ========================

    @Override
    public synchronized BeginResult begin(String key, String toolName, long ttlMs) {
        if (key == null || key.isEmpty())
            return new BeginResult(BeginStatus.NEW, null);
        String keyHash = sha256Hex(key);
        long now = System.currentTimeMillis();
        long ttl = Math.max(1000L, ttlMs);
        long expireAt = now + ttl;
        try {
            maybePurge(now);
            for (int attempt = 0; attempt < 2; attempt++) {
                List<Map<String, Object>> rows = queryRows(SQL_SELECT_ROW, params("key_hash", keyHash));
                if (rows == null) {
                    return dbFailure("begin 查询失败（本次不受幂等保护）: key=" + shortKey(key), key);
                }
                if (rows.isEmpty()) {
                    String token = UUID.randomUUID().toString();
                    if (insertRow(keyHash, key, toolName, token, ttl, now, expireAt)) {
                        maybeEvict();
                        return new BeginResult(BeginStatus.NEW, null, token, null);
                    }
                    // INSERT 失败：可能是并发实例已插入（主键冲突）或 DB 错误 → 回读一次裁决
                    continue;
                }
                Row row = parseRow(rows.get(0));
                if (row.expireAt > now) {
                    if (ST_DONE.equals(row.status)) {
                        return new BeginResult(BeginStatus.REPLAY,
                                row.output == null ? "" : row.output, null, decodePayload(row.payload));
                    }
                    if (ST_RUNNING.equals(row.status))
                        return new BeginResult(BeginStatus.IN_PROGRESS, null);
                    // ST_FAILED 墓碑：允许新执行接管（下方条件 UPDATE）
                }
                // 过期条目 / 失败墓碑：以旧 (token,status) 为 CAS 条件抢占
                String token = UUID.randomUUID().toString();
                int aff = claimRow(keyHash, row.status, row.token, toolName, token, ttl, now, expireAt);
                if (aff > 0)
                    return new BeginResult(BeginStatus.NEW, null, token, null);
                if (aff == -2) {
                    // 表实现未返回影响行数：回读确认是否由本实例接管
                    Row after = loadRow(keyHash);
                    if (after != null && token.equals(after.token))
                        return new BeginResult(BeginStatus.NEW, null, token, null);
                }
                // aff==0：被并发实例抢先；或回读不确定 → 再评估一轮
            }
            // 两轮仍未能确定（极端并发或 DB 抖动）
            return dbFailure("begin 未能确认状态（本次不受幂等保护）: key=" + shortKey(key), key);
        } catch (Throwable t) {
            return dbFailure("begin 异常（本次不受幂等保护）: " + t, key);
        }
    }

    @Override
    public synchronized boolean complete(String key, String token, Object payload, String output) {
        if (key == null || key.isEmpty() || token == null) return false;
        String keyHash = sha256Hex(key);
        try {
            Row row = loadRow(keyHash);
            if (row == null) return false;
            if (!token.equals(row.token)) return false;       // 旧代次：不得覆盖新执行
            if (ST_DONE.equals(row.status)) return false;      // 已收口：幂等 no-op
            long now = System.currentTimeMillis();
            if (ST_FAILED.equals(row.status) && row.expireAt < now) return false; // 墓碑已过期
            long newExpire = now + Math.max(1000L, row.ttlMs);
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("st", ST_DONE);
            p.put("output", output == null ? "" : output);
            p.put("payload", encodePayload(payload));
            p.put("expire_at", newExpire);
            p.put("updated_at", now);
            p.put("key_hash", keyHash);
            p.put("token", token);
            p.put("old_status", row.status);
            int aff = execUpdate(SQL_COMPLETE, p);
            if (aff > 0) return true;
            if (aff == 0) return false;
            if (aff == -2) {
                Row after = loadRow(keyHash);
                return after != null && ST_DONE.equals(after.status) && token.equals(after.token);
            }
            return false;
        } catch (Throwable t) {
            warnDb("complete 异常（幂等结果未记录）: " + t);
            return false;
        }
    }

    @Override
    public synchronized boolean fail(String key, String token) {
        if (key == null || key.isEmpty() || token == null) return false;
        String keyHash = sha256Hex(key);
        try {
            Row row = loadRow(keyHash);
            if (row == null) return false;
            if (!token.equals(row.token)) return false;       // 旧代次：不得删除新执行占位
            long now = System.currentTimeMillis();
            if (ST_FAILED.equals(row.status))
                return row.expireAt >= now;                   // 重复 fail 幂等；过期墓碑按不存在
            if (!ST_RUNNING.equals(row.status)) return false;  // DONE 不删
            long newExpire = now + Math.max(1000L, row.ttlMs);
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("st", ST_FAILED);
            p.put("expire_at", newExpire);
            p.put("updated_at", now);
            p.put("key_hash", keyHash);
            p.put("token", token);
            p.put("old_status", ST_RUNNING);
            int aff = execUpdate(SQL_FAIL, p);
            if (aff > 0) return true;
            if (aff == 0) return false;
            if (aff == -2) {
                Row after = loadRow(keyHash);
                return after != null && ST_FAILED.equals(after.status) && token.equals(after.token);
            }
            return false;
        } catch (Throwable t) {
            warnDb("fail 异常（占位可能停留到 TTL）: " + t);
            return false;
        }
    }

    @Override
    public synchronized int size() {
        try {
            long now = System.currentTimeMillis();
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("failed", ST_FAILED);
            p.put("now", now);
            List<Map<String, Object>> rows = queryRows(SQL_COUNT_ACTIVE, p);
            if (rows == null || rows.isEmpty()) return 0;
            long cnt = num(rows.get(0), "cnt", 0L);
            return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, cnt));
        } catch (Throwable t) {
            return 0;
        }
    }

    // ======================== SQL 操作 ========================

    private boolean insertRow(String keyHash, String key, String toolName, String token,
                              long ttl, long now, long expireAt) {
        LinkedHashMap<String, Object> p = new LinkedHashMap<>();
        p.put("key_hash", keyHash);
        p.put("idem_key", key.length() > 2000 ? key.substring(0, 2000) : key);
        p.put("tool_name", toolName == null ? "" : toolName);
        p.put("status", ST_RUNNING);
        p.put("token", token);
        p.put("ttl_ms", ttl);
        p.put("expire_at", expireAt);
        p.put("output", null);
        p.put("payload", null);
        p.put("created_at", now);
        p.put("updated_at", now);
        TLMsg r = callTable(caller.createMsg().setAction(DB_INSERT)
                .setParam(DB_P_SQL, SQL_INSERT).setParam(DB_P_PARAMS, p));
        return ok(r);
    }

    /** 以旧 (token,status) 为 CAS 条件抢占过期条目/失败墓碑。返回影响行数；-1 错误；-2 未知 */
    private int claimRow(String keyHash, String oldStatus, String oldToken, String toolName,
                         String token, long ttl, long now, long expireAt) {
        LinkedHashMap<String, Object> p = new LinkedHashMap<>();
        p.put("st", ST_RUNNING);
        p.put("token", token);
        p.put("tool_name", toolName == null ? "" : toolName);
        p.put("ttl_ms", ttl);
        p.put("expire_at", expireAt);
        p.put("output", null);
        p.put("payload", null);
        p.put("updated_at", now);
        p.put("key_hash", keyHash);
        p.put("old_token", oldToken);
        p.put("old_status", oldStatus);
        return execUpdate(SQL_CLAIM, p);
    }

    private int execUpdate(String sql, LinkedHashMap<String, Object> p) {
        TLMsg r = callTable(caller.createMsg().setAction(DB_UPDATE)
                .setParam(DB_P_SQL, sql).setParam(DB_P_PARAMS, p));
        if (!ok(r)) return -1;
        int aff = affectedRows(r);
        return aff >= 0 ? aff : -2;
    }

    private Row loadRow(String keyHash) {
        List<Map<String, Object>> rows = queryRows(SQL_SELECT_ROW, params("key_hash", keyHash));
        if (rows == null || rows.isEmpty()) return null;
        return parseRow(rows.get(0));
    }

    private void maybePurge(long now) {
        if (lastPurgeAt != 0L && now - lastPurgeAt < PURGE_INTERVAL_MS) return;
        lastPurgeAt = now;
        try {
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("now", now);
            callTable(caller.createMsg().setAction(DB_DELETE)
                    .setParam(DB_P_SQL, SQL_PURGE).setParam(DB_P_PARAMS, p));
        } catch (Throwable ignored) { }
    }

    /** 超上限时按 updated_at 淘汰最旧的 DONE 行（RUNNING/墓碑绝不淘汰，与内存实现同口径） */
    private void maybeEvict() {
        if (maxEntries <= 0) return;
        try {
            List<Map<String, Object>> cntRows = queryRows(SQL_COUNT_ALL, null);
            if (cntRows == null || cntRows.isEmpty()) return;
            long cnt = num(cntRows.get(0), "cnt", 0L);
            if (cnt <= maxEntries) return;
            long excess = Math.min(cnt - maxEntries, EVICT_MAX_PER_PASS);
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("st", ST_DONE);
            List<Map<String, Object>> victims = queryRows(SQL_EVICT_PICK + (int) excess, p);
            if (victims == null) return;
            for (Map<String, Object> v : victims) {
                String kh = str(v, "key_hash");
                if (kh == null) continue;
                LinkedHashMap<String, Object> d = new LinkedHashMap<>();
                d.put("key_hash", kh);
                callTable(caller.createMsg().setAction(DB_DELETE)
                        .setParam(DB_P_SQL, SQL_EVICT_DELETE).setParam(DB_P_PARAMS, d));
            }
        } catch (Throwable ignored) { }
    }

    // ======================== 低层读写 ========================

    private TLMsg callTable(TLMsg msg) {
        try {
            return caller.putMsg(table, msg);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 查询行。返回 null=查询失败（DB 错误/无响应/显式 RESULT=false）；
     * 空列表=无匹配行；非空=匹配行（列名小写，与 DDL 一致）。
     */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> queryRows(String sql, Map<String, Object> params) {
        TLMsg q = caller.createMsg().setAction(DB_QUERY).setParam(DB_P_SQL, sql);
        if (params != null) q.setParam(DB_P_PARAMS, new LinkedHashMap<>(params));
        TLMsg r = callTable(q);
        if (r == null) return null;
        if (!r.parseBoolean(RESULT, true)) return null;
        Object res = r.getParam(DB_R_RESULT);
        if (res instanceof List) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object o : (List<?>) res)
                if (o instanceof Map) out.add((Map<String, Object>) o);
            return out;
        }
        if (res instanceof Map) {
            List<Map<String, Object>> out = new ArrayList<>();
            out.add((Map<String, Object>) res);
            return out;
        }
        return null;
    }

    private static boolean ok(TLMsg r) {
        return r != null && r.parseBoolean(RESULT, false);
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

    // ======================== 读/写辅助 ========================

    private static final class Row {
        String status;
        String token;
        long ttlMs;
        long expireAt;
        String output;
        String payload;
    }

    private static Row parseRow(Map<String, Object> m) {
        Row r = new Row();
        r.status = str(m, "status");
        r.token = str(m, "token");
        r.ttlMs = num(m, "ttl_ms", 0L);
        r.expireAt = num(m, "expire_at", 0L);
        r.output = str(m, "output");
        r.payload = str(m, "payload");
        return r;
    }

    private static String str(Map<String, Object> row, String key) {
        Object v = row.get(key);
        return v == null ? null : String.valueOf(v);
    }

    private static long num(Map<String, Object> row, String key, long def) {
        Object v = row.get(key);
        if (v instanceof Number) return ((Number) v).longValue();
        try { return v == null ? def : Long.parseLong(String.valueOf(v)); }
        catch (NumberFormatException e) { return def; }
    }

    private static LinkedHashMap<String, Object> params(String k, Object v) {
        LinkedHashMap<String, Object> p = new LinkedHashMap<>();
        p.put(k, v);
        return p;
    }

    private String encodePayload(Object payload) {
        if (payload == null) return null;
        try {
            if (payloadClass == null)
                return payload instanceof String ? (String) payload : GSON.toJson(payload);
            return GSON.toJson(payload, payloadClass);
        } catch (Throwable t) {
            return null;
        }
    }

    private Object decodePayload(String json) {
        if (json == null || json.isEmpty()) return null;
        if (payloadClass == null) return json;
        try {
            return GSON.fromJson(json, payloadClass);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }

    private static String shortKey(String key) {
        return key.length() <= 80 ? key : key.substring(0, 80) + "…";
    }

    /** DB 故障告警（同一实例 60s 内只记一次，避免每次工具调用刷屏） */
    private void warnDb(String message) {
        long now = System.currentTimeMillis();
        if (now - lastWarnAt < WARN_INTERVAL_MS) return;
        lastWarnAt = now;
        try {
            caller.putLog("[idempotencyDb] " + message, LogLevel.WARN);
        } catch (Throwable ignored) { }
    }
}
