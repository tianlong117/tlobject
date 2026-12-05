package cn.tianlong.tlobject.aiagent.memory;

import cn.tianlong.tlobject.aiagent.TLBaseMemory;
import cn.tianlong.tlobject.aiagent.TLLlmProvider;
import cn.tianlong.tlobject.aiagent.TLMemoryEntry;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.db.TLDatabase;
import cn.tianlong.tlobject.modules.LogLevel;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 数据库持久化长期记忆模块。基于框架database模块（TLTable）实现。
 * 记忆存储在MySQL的ai_sessions和ai_memory两张表中。
 *
 * 创建日期：2026/7/5
 * 作者:tianlong
 */
public class TLDatabaseMemoryModule extends TLBaseMemory {

    private Map<String, TLMemoryEntry> cache;
    private int maxCacheEntries = 10000;
    private Gson gson;

    /** 缓存的table引用 */
    private TLBaseModule memTable;
    private TLBaseModule sessTable;

    // ---- embedding 语义搜索 ----
    private boolean enableEmbedding = false;
    private String embeddingModel = "text-embedding-3-small";

    public TLDatabaseMemoryModule() { super(); this.memoryType = "longTerm"; }
    public TLDatabaseMemoryModule(String name) { super(name); this.memoryType = "longTerm"; }
    public TLDatabaseMemoryModule(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory); this.memoryType = "longTerm";
    }

    @Override
    protected void setModuleParams() {
        super.setModuleParams();
        if (params != null) {
            if (params.get("maxCacheEntries") != null) {
                try { maxCacheEntries = Integer.parseInt(params.get("maxCacheEntries")); }
                catch (NumberFormatException ignored) {}
            }
            if ("true".equals(params.get(AI_P_EMBEDDINGENABLE))) {
                enableEmbedding = true;
                if (params.get(AI_P_EMBEDDINGMODEL) != null)
                    embeddingModel = params.get(AI_P_EMBEDDINGMODEL);
            }
        }
    }

    @Override
    protected TLBaseModule init() {
        cache = new ConcurrentHashMap<>();
        gson = new GsonBuilder().setDateFormat("yyyy-MM-dd HH:mm:ss").create();
        memTable = TLDatabase.getTable("aiMemory", this);
        sessTable = TLDatabase.getTable("aiSessions", this);
        return this;
    }

    // ======================== 5个抽象方法 ========================

    @Override
    @SuppressWarnings("unchecked")
    protected TLMsg store(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "global");
        String userId = msg.getStringParam("userId", sessionId);
        TLMemoryEntry entry = (TLMemoryEntry) msg.getParam("entry", TLMemoryEntry.class);
        if (entry == null) {
            String key = msg.getStringParam(AI_P_MEMORYKEY, "");
            if (key.isEmpty()) key = "mem_" + UUID.randomUUID().toString().substring(0, 8);
            Object value = msg.getParam(AI_P_MEMORYVALUE);
            String tag = msg.getStringParam(AI_P_MEMORYTAG, null);
            int exptimeMinutes = msg.getIntParam(AI_P_MEMORYEXPTIME, -1);

            String scopedKey = buildScopedKey(userId + ":" + (tag != null ? tag + ":" : "") + key);
            entry = new TLMemoryEntry(scopedKey, value, memoryType);
            entry.setTag(tag);
            entry.setExpiresAt(calculateExpiresAt(exptimeMinutes));
            if (msg.containsParam("metadata")) {
                entry.setMetadata((Map<String, Object>) msg.getMapParam("metadata", new HashMap<>()));
            }
            ensureSession(sessionId, userId);
        }

        // embedding：文本向量化并存入 entry metadata（与 longTerm 对称）
        Object embedText = entry.getValue();
        if (enableEmbedding && embeddingProviderInstance != null && embedText != null) {
            try {
                String text = embedText.toString();
                TLMsg embedResult = putMsg(embeddingProviderInstance, createMsg().setAction(LLM_EMBEDDING)
                        .setParam(AI_P_EMBEDTEXT, text).setParam(AI_P_EMBEDDINGMODEL, embeddingModel));
                if (embedResult == null || !embedResult.parseBoolean(RESULT, false)) {
                    putLog("embedding store failed: " + (embedResult != null
                            ? embedResult.getStringParam("error", "unknown") : "no response"), LogLevel.WARN);
                } else {
                    Object vecObj = embedResult.getParam(AI_P_EMBEDDING);
                    if (vecObj instanceof float[]) {
                        float[] vector = (float[]) vecObj;
                        Map<String, Object> meta = entry.getMetadata();
                        if (meta == null) meta = new HashMap<>();
                        meta.put("embedding", TLLongTermMemoryModule.vectorToString(vector));
                        entry.setMetadata(meta);
                    }
                }
            } catch (Exception e) {
                putLog("embedding store failed: " + e.toString(), LogLevel.WARN);
            }
        }

        LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
        sqlparams.put("session_id", sessionId);
        sqlparams.put("mem_key", entry.getKey());
        sqlparams.put("mem_value", entry.getValue() != null ? entry.getValue().toString() : "");
        sqlparams.put("mem_type", entry.getType());
        sqlparams.put("tag", entry.getTag());
        sqlparams.put("created_at", entry.getCreatedAt());
        sqlparams.put("expires_at", entry.getExpiresAt());
        sqlparams.put("metadata", entry.getMetadata() != null ? gson.toJson(entry.getMetadata()) : null);

        sendToTable(memTable, createMsg().setAction(DB_INSERT).setParam(DB_P_PARAMS, sqlparams));

        cache.put(entry.getKey(), entry);
        ensureCacheCapacity();

        // 摘要模式：碎片照常落库 + 进攒批缓冲；满批 LLM 提炼（逻辑在 TLBaseMemory 基类）
        if (entry.getValue() != null) {
            try {
                String agentName = msg.getStringParam("agentName", null);
                long maxSeq = msg.getIntParam("maxSeq", 0);
                collectSummaryFragment(sessionId, userId, agentName, entry.getValue().toString(), maxSeq);
            } catch (Exception e) {
                putLog("summary collect failed: " + e.toString(), LogLevel.WARN);
            }
        }

        putLog("DB memory stored: " + entry.getKey(), LogLevel.DEBUG);
        return createMsg().setParam(RESULT, true).setParam("key", entry.getKey());
    }

    /** 摘要条目持久化：DB INSERT（aiMemory 表已有 tag/metadata 字段，无需新表）+ 内存缓存 */
    @Override
    protected void storeSummaryEntry(TLMemoryEntry entry) {
        String sid = null;
        if (entry.getMetadata() != null) {
            Object sidObj = entry.getMetadata().get("sessionId");
            if (sidObj != null) sid = String.valueOf(sidObj);
        }
        if (sid == null || sid.isEmpty()) sid = extractSessionId(entry.getKey());
        LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
        sqlparams.put("session_id", sid);
        sqlparams.put("mem_key", entry.getKey());
        sqlparams.put("mem_value", entry.getValue() != null ? entry.getValue().toString() : "");
        sqlparams.put("mem_type", entry.getType());
        sqlparams.put("tag", entry.getTag());
        sqlparams.put("created_at", entry.getCreatedAt());
        sqlparams.put("expires_at", entry.getExpiresAt());
        sqlparams.put("metadata", entry.getMetadata() != null ? gson.toJson(entry.getMetadata()) : null);
        sendToTable(memTable, createMsg().setAction(DB_INSERT).setParam(DB_P_PARAMS, sqlparams));
        cache.put(entry.getKey(), entry);
    }

    /** 补批收集：该 userId 未被摘要覆盖的历史碎片（createdAt > fromTs，时间序） */
    @Override
    protected List<String> seedSummaryBuffer(String userId, long fromTs) {
        LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
        sqlparams.put("uid", userKeyLikePrefix(userId));
        sqlparams.put("tag", TAG_CHAT_HISTORY);
        sqlparams.put("fromTs", fromTs);
        TLMsg result = sendToTable(memTable, createMsg().setAction(DB_QUERY)
                .setParam(DB_P_SQL, "select mem_value from [table] where mem_key like ? escape '!' "
                        + "and tag = ? and created_at > ? order by created_at")
                .setParam(DB_P_PARAMS, sqlparams));
        List<Map<String, Object>> rows = (List<Map<String, Object>>)
                result.getListParam(DB_R_RESULT, new ArrayList<>());
        List<String> frags = new ArrayList<>();
        if (rows != null) {
            for (Map<String, Object> row : rows) {
                Object v = row.get("mem_value");
                if (v != null) frags.add(v.toString());
            }
        }
        return frags;
    }

    @Override
    @SuppressWarnings("unchecked")
    protected TLMsg retrieve(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "global");
        // 长期记忆按 userId 隔离（与 store 一致）；缺省回落到 sessionId 兼容旧调用
        String userId = msg.getStringParam("userId", sessionId);
        String tag = msg.getStringParam(AI_P_MEMORYTAG, null);
        String scopedKey = buildScopedKey(userId + ":" + (tag != null ? tag + ":" : "") + msg.getStringParam(AI_P_MEMORYKEY, ""));

        TLMemoryEntry cached = cache.get(scopedKey);
        if (cached != null && !cached.isExpired()) {
            return createMsg().setParam(RESULT, true)
                    .setParam(AI_P_MEMORYVALUE, cached.getValue()).setParam(AI_P_MEMORYRESULT, cached.getValue())
                    .setParam("entry", cached);
        }

        LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
        sqlparams.put("mem_key", scopedKey);
        TLMsg result = sendToTable(memTable, createMsg().setAction(DB_QUERY)
                .setParam(DB_P_SQL, "select * from [table] where mem_key = ?")
                .setParam(DB_P_PARAMS, sqlparams));

        List<Map<String, Object>> rows = getResultList(result);
        if (rows == null || rows.isEmpty())
            return createMsg().setParam(RESULT, false).setParam(AI_P_MEMORYRESULT, null);

        TLMemoryEntry entry = rowToEntry(rows.get(0));
        if (entry.isExpired()) { delete(scopedKey); return createMsg().setParam(RESULT, false); }
        cache.put(entry.getKey(), entry);
        return createMsg().setParam(RESULT, true)
                .setParam(AI_P_MEMORYVALUE, entry.getValue()).setParam(AI_P_MEMORYRESULT, entry.getValue())
                .setParam("entry", entry);
    }

    @SuppressWarnings("unchecked")
    @Override
    protected TLMsg search(Object fromWho, TLMsg msg) {
        String query = msg.getStringParam(AI_P_MEMORYQUERY, "");
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "global");
        String tag = msg.getStringParam(AI_P_MEMORYTAG, null);
        int topK = msg.getIntParam(AI_P_TOPK, 5);
        String userId = msg.getStringParam("userId", sessionId);
        // 摘要模式路由：碎片仅当"已被该用户摘要覆盖"（created_at <= 最新摘要时间）时才排除；
        // 未被覆盖的碎片（开启前的历史碎片、补批残余）照常召回——不丢记忆。
        // 存在未覆盖碎片时触发后台增量补批（一次性）。
        boolean excludeChatHistory = summaryEnabled && tag == null;
        long maxSummaryTs = 0L;
        if (excludeChatHistory) {
            try {
                LinkedHashMap<String, Object> aggP = new LinkedHashMap<>();
                aggP.put("uid", userKeyLikePrefix(userId));
                TLMsg agg = sendToTable(memTable, createMsg().setAction(DB_QUERY)
                        .setParam(DB_P_SQL, "select max(case when tag = 'session_summary' then created_at end) as mt, "
                                + "max(case when tag = 'chat_history' then created_at end) as mf "
                                + "from [table] where mem_key like ? escape '!'")
                        .setParam(DB_P_PARAMS, aggP));
                List<Map<String, Object>> rows = getResultList(agg);
                if (rows != null && !rows.isEmpty()) {
                    Map<String, Object> row = rows.get(0);
                    maxSummaryTs = toLong(row.get("mt"), 0L);
                    long maxFragmentTs = toLong(row.get("mf"), 0L);
                    if (maxFragmentTs > maxSummaryTs) {
                        ensureSummarySeed(userId, maxSummaryTs);
                    }
                }
            } catch (Exception e) {
                putLog("summary agg query failed: " + e.toString(), LogLevel.WARN);
            }
        }

        // embedding 语义搜索
        if (enableEmbedding && embeddingProviderInstance != null && !query.isEmpty()) {
            try {
                TLMsg embedResult = putMsg(embeddingProviderInstance, createMsg().setAction(LLM_EMBEDDING)
                        .setParam(AI_P_EMBEDTEXT, query).setParam(AI_P_EMBEDDINGMODEL, embeddingModel));
                if (embedResult != null && embedResult.parseBoolean(RESULT, false)
                        && embedResult.getParam(AI_P_EMBEDDING) instanceof float[]) {
                    float[] queryVec = (float[]) embedResult.getParam(AI_P_EMBEDDING);
                    // 从 DB 拉取当前用户的所有有效记忆（带 embedding metadata）
                    StringBuilder sql = new StringBuilder("select * from [table] where 1=1");
                    LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
                    if (!"global".equals(userId) && !userId.equals(sessionId)) {
                        sql.append(" and mem_key like ? escape '!'"); sqlparams.put("mem_key", userKeyLikePrefix(userId));
                    } else if (!"global".equals(sessionId)) {
                        sql.append(" and session_id = ?"); sqlparams.put("session_id", sessionId);
                    }
                    if (tag != null && !tag.isEmpty()) {
                        sql.append(" and tag = ?"); sqlparams.put("tag", tag);
                    }
                    if (excludeChatHistory && maxSummaryTs > 0L) {
                        sql.append(" and (tag != ? or created_at > ?)");
                        // 用独立 key：TLDatabase 按 LinkedHashMap 的 key 顺序取 values() 绑参，
                        // 与上面的 "tag" 同名会让占位符错位（当前两个分支互斥，属防回归加固）
                        sqlparams.put("excludeTag", TAG_CHAT_HISTORY);
                        sqlparams.put("created_at", maxSummaryTs);
                    }
                    sql.append(" and metadata is not null and metadata like '%embedding%'");
                    sql.append(" and (expires_at = 0 or expires_at > ?)");
                    sqlparams.put("expires_at", System.currentTimeMillis());
                    TLMsg dbResult = sendToTable(memTable, createMsg().setAction(DB_QUERY)
                            .setParam(DB_P_SQL, sql.toString()).setParam(DB_P_PARAMS, sqlparams));
                    List<Map<String, Object>> rows = (List<Map<String, Object>>) dbResult.getListParam(DB_R_RESULT, new ArrayList<>());

                    List<AbstractMap.SimpleEntry<TLMemoryEntry, Double>> scored = new ArrayList<>();
                    if (rows != null) {
                        for (Map<String, Object> row : rows) {
                            TLMemoryEntry e = rowToEntry(row);
                            float[] entryVec = getEmbedding(e);
                            if (entryVec == null) continue;
                            double sim = cosineSimilarity(queryVec, entryVec);
                            if (sim > 0.3) scored.add(new AbstractMap.SimpleEntry<>(e, sim));
                        }
                    }
                    if (!scored.isEmpty()) {
                        scored.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
                        List<TLMemoryEntry> results = new ArrayList<>();
                        for (int i = 0; i < Math.min(topK, scored.size()); i++)
                            results.add(scored.get(i).getKey());
                        putLog("DB embedding search: query=" + query + " candidates=" + scored.size(), LogLevel.DEBUG);
                        return createMsg().setParam(RESULT, true)
                                .setParam(AI_P_MEMORYRESULT, results).setParam("count", results.size());
                    }
                }
            } catch (Exception e) {
                putLog("embedding search failed: " + e.toString() + ", fallback to LIKE", LogLevel.WARN);
            }
        }

        // 回落 LIKE 匹配
        StringBuilder sql = new StringBuilder("select * from [table] where 1=1");
        LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
        if (!"global".equals(userId) && !userId.equals(sessionId)) {
            sql.append(" and mem_key like ? escape '!'"); sqlparams.put("mem_key", userKeyLikePrefix(userId));
        } else if (!"global".equals(sessionId)) {
            sql.append(" and session_id = ?"); sqlparams.put("session_id", sessionId);
        }
        if (tag != null && !tag.isEmpty()) {
            sql.append(" and tag = ?"); sqlparams.put("tag", tag);
        }
        if (excludeChatHistory && maxSummaryTs > 0L) {
            sql.append(" and (tag != ? or created_at > ?)");
            // 独立 key，理由同 embedding 分支：避免与用户 tag 同名导致绑定顺序错位
            sqlparams.put("excludeTag", TAG_CHAT_HISTORY);
            sqlparams.put("created_at", maxSummaryTs);
        }
        if (!query.isEmpty()) {
            sql.append(" and mem_value like ? escape '!'");
            sqlparams.put("mem_value", "%" + likeEscape(query) + "%");
        }
        sql.append(" and (expires_at = 0 or expires_at > ?)");
        sqlparams.put("expires_at", System.currentTimeMillis());
        sql.append(" order by created_at desc limit ?");
        sqlparams.put("limit", topK);

        TLMsg result = sendToTable(memTable, createMsg().setAction(DB_QUERY)
                .setParam(DB_P_SQL, sql.toString()).setParam(DB_P_PARAMS, sqlparams));

        List<Map<String, Object>> rows = (List<Map<String, Object>>) result.getListParam(DB_R_RESULT, new ArrayList<>());
        List<TLMemoryEntry> entries = new ArrayList<>();
        if (rows != null) for (Map<String, Object> row : rows) entries.add(rowToEntry(row));

        return createMsg().setParam(RESULT, true).setParam(AI_P_MEMORYRESULT, entries).setParam("count", entries.size());
    }

    private static float[] getEmbedding(TLMemoryEntry entry) {
        if (entry.getMetadata() == null) return null;
        Object v = entry.getMetadata().get("embedding");
        if (v == null) return null;
        return TLLongTermMemoryModule.stringToVector(v.toString());
    }

    /** 复用 TLLongTermMemoryModule 的工具方法（避免跨模块重复） */
    static double cosineSimilarity(float[] a, float[] b) {
        return TLLongTermMemoryModule.cosineSimilarity(a, b);
    }

    @Override
    protected TLMsg delete(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "global");
        // 与 store/retrieve 同一 key 构造：userId 优先，缺省回落 sessionId
        String userId = msg.getStringParam("userId", sessionId);
        String tag = msg.getStringParam(AI_P_MEMORYTAG, null);
        String scopedKey = buildScopedKey(userId + ":" + (tag != null ? tag + ":" : "") + msg.getStringParam(AI_P_MEMORYKEY, ""));
        delete(scopedKey);
        return createMsg().setParam(RESULT, true);
    }

    @Override
    protected TLMsg clearAll(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "");
        if (sessionId.isEmpty()) {
            sendToTable(memTable, createMsg().setAction(DB_DELETE)
                    .setParam(DB_P_SQL, "delete from [table]"));
            int size = cache.size(); cache.clear();
            putLog("All DB memory cleared: " + size + " entries", LogLevel.DEBUG);
            return createMsg().setParam(RESULT, true).setParam("cleared", size);
        } else {
            LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
            sqlparams.put("session_id", sessionId);
            sendToTable(memTable, createMsg().setAction(DB_DELETE)
                    .setParam(DB_P_SQL, "delete from [table] where session_id = ?")
                    .setParam(DB_P_PARAMS, sqlparams));
            cache.keySet().removeIf(k -> k.startsWith(sessionId + ":"));
            putLog("DB memory cleared for session: " + sessionId, LogLevel.DEBUG);
            return createMsg().setParam(RESULT, true).setParam("cleared", -1);
        }
    }

    // ======================== 用户级清理（彻底删除用户） ========================

    /**
     * 按用户删记忆：mem_key 前缀（含 namespace）+ session_id 兜底；清 cache 与摘要缓冲。
     * 不复用 clearAll（空参 = 全库清空，语义危险）。
     */
    @Override
    protected TLMsg purgeUser(String userId, List<String> sessionIds) {
        if (userId == null || userId.isEmpty())
            return createMsg().setParam(RESULT, false).setParam("error", "invalid_user_id");
        if (memTable == null) memTable = TLDatabase.getTable("aiMemory", this);
        if (memTable == null)
            return createMsg().setParam(RESULT, false).setParam("error", "memory_table_unavailable");
        String prefix = buildScopedKey(userId + ":");
        String pattern = likeEscape(prefix) + "%";
        int dbEntries = 0;
        boolean ok = true;
        try {
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("pat", pattern);
            dbEntries += countRows("select count(*) as cnt from [table] where mem_key like ? escape '!'", p);
            ok = deleteRows("delete from [table] where mem_key like ? escape '!'", p);
            List<String> ids = sessionIds == null ? new ArrayList<>() : sessionIds;
            for (int i = 0; i < ids.size(); i += 200) {
                List<String> batch = ids.subList(i, Math.min(i + 200, ids.size()));
                LinkedHashMap<String, Object> bp = new LinkedHashMap<>();
                String in = placeholders(batch, bp);
                dbEntries += countRows("select count(*) as cnt from [table] where session_id in (" + in + ")", bp);
                ok = deleteRows("delete from [table] where session_id in (" + in + ")", bp) && ok;
            }
        } catch (Exception e) {
            putLog("purgeUser memory failed: " + e, LogLevel.WARN, "purge");
            return createMsg().setParam(RESULT, false).setParam("error", "memory_purge_failed");
        }
        int cacheCleared = 0;
        synchronized (this) {
            int before = cache.size();
            cache.keySet().removeIf(k -> k.startsWith(prefix));
            if (sessionIds != null && !sessionIds.isEmpty()) {
                java.util.Set<String> ids = new java.util.HashSet<>(sessionIds);
                java.util.Iterator<Map.Entry<String, TLMemoryEntry>> it = cache.entrySet().iterator();
                while (it.hasNext()) {
                    TLMemoryEntry e = it.next().getValue();
                    Object sid = e.getMetadata() == null ? null : e.getMetadata().get("sessionId");
                    if (sid != null && ids.contains(String.valueOf(sid))) it.remove();
                }
            }
            cacheCleared = before - cache.size();
        }
        clearSummaryState(sessionIds);
        return createMsg().setParam(RESULT, ok)
                .setParam("dbEntries", dbEntries)
                .setParam("cacheCleared", cacheCleared);
    }

    private int countRows(String sql, LinkedHashMap<String, Object> params) {
        TLMsg r = sendToTable(memTable, createMsg().setAction(DB_QUERY)
                .setParam(DB_P_SQL, sql).setParam(DB_P_PARAMS, params));
        List<Map<String, Object>> rows = getResultList(r);
        if (rows == null || rows.isEmpty()) return 0;
        Object v = rows.get(0).get("cnt");
        if (v instanceof Number) return ((Number) v).intValue();
        try { return Integer.parseInt(String.valueOf(v)); } catch (NumberFormatException e) { return 0; }
    }

    private boolean deleteRows(String sql, LinkedHashMap<String, Object> params) {
        TLMsg r = sendToTable(memTable, createMsg().setAction(DB_DELETE)
                .setParam(DB_P_SQL, sql).setParam(DB_P_PARAMS, params));
        return r == null || r.parseBoolean(RESULT, true);
    }

    private static String placeholders(List<String> values, LinkedHashMap<String, Object> params) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('?');
            params.put("s" + i, values.get(i));
        }
        return sb.toString();
    }

    /** 用户记忆 key 的 LIKE 前缀：含 agentNamespace，转义通配符，SQL 侧配 escape '!' */
    String userKeyLikePrefix(String userId) {
        return likeEscape(buildScopedKey(userId + ":")) + "%";
    }

    private static String likeEscape(String s) {
        return s.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    // ======================== Session管理 ========================

    private void ensureSession(String sessionId, String userId) {
        LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
        sqlparams.put("session_id", sessionId);
        TLMsg result = sendToTable(sessTable, createMsg().setAction(DB_QUERY)
                .setParam(DB_P_SQL, "select * from [table] where session_id = ?")
                .setParam(DB_P_PARAMS, sqlparams));

        List<Map<String, Object>> rows = getResultList(result);
        if (rows == null || rows.isEmpty()) {
            LinkedHashMap<String, Object> params = new LinkedHashMap<>();
            params.put("session_id", sessionId);
            params.put("user_id", userId != null ? userId : sessionId);
            params.put("created_at", System.currentTimeMillis());
            params.put("last_active", System.currentTimeMillis());
            sendToTable(sessTable, createMsg().setAction(DB_INSERT).setParam(DB_P_PARAMS, params));
            putLog("Session created: " + sessionId, LogLevel.DEBUG);
        } else {
            LinkedHashMap<String, Object> updateParams = new LinkedHashMap<>();
            updateParams.put("last_active", System.currentTimeMillis());
            updateParams.put("session_id", sessionId);
            sendToTable(sessTable, createMsg().setAction(DB_UPDATE)
                    .setParam(DB_P_SQL, "update [table] set last_active = ? where session_id = ?")
                    .setParam(DB_P_PARAMS, updateParams));
        }
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> getSessions(String userId) {
        LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
        sqlparams.put("user_id", userId);
        TLMsg result = sendToTable(sessTable, createMsg().setAction(DB_QUERY)
                .setParam(DB_P_SQL, "select * from [table] where user_id = ? order by last_active desc")
                .setParam(DB_P_PARAMS, sqlparams));
        return (List<Map<String, Object>>) result.getListParam(DB_R_RESULT, new ArrayList<>());
    }

    public Map<String, Object> getSessionInfo(String sessionId) {
        LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
        sqlparams.put("session_id", sessionId);
        TLMsg result = sendToTable(sessTable, createMsg().setAction(DB_QUERY)
                .setParam(DB_P_SQL, "select * from [table] where session_id = ?")
                .setParam(DB_P_PARAMS, sqlparams));
        List<Map<String, Object>> rows = getResultList(result);
        return (rows != null && !rows.isEmpty()) ? rows.get(0) : null;
    }

    // ======================== 内部辅助 ========================

    private TLMsg sendToTable(TLBaseModule table, TLMsg msg) {
        if (table == null) return createMsg().setParam(RESULT, false);
        return putMsg(table, msg);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> getResultList(TLMsg result) {
        List<Map<String, Object>> list = (List<Map<String, Object>>) result.getListParam(DB_R_RESULT, null);
        if (list != null) return list;
        Map<String, Object> single = (Map<String, Object>) result.getParam(DB_R_RESULT, Map.class);
        if (single != null) { List<Map<String, Object>> w = new ArrayList<>(); w.add(single); return w; }
        return null;
    }

    private void delete(String scopedKey) {
        LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
        sqlparams.put("mem_key", scopedKey);
        sendToTable(memTable, createMsg().setAction(DB_DELETE)
                .setParam(DB_P_SQL, "delete from [table] where mem_key = ?")
                .setParam(DB_P_PARAMS, sqlparams));
        cache.remove(scopedKey);
    }

    private TLMemoryEntry rowToEntry(Map<String, Object> row) {
        String key = (String) row.get("mem_key");
        TLMemoryEntry entry = new TLMemoryEntry(key, row.get("mem_value"), (String) row.get("mem_type"));
        entry.setTag((String) row.get("tag"));
        entry.setCreatedAt(toLong(row.get("created_at"), System.currentTimeMillis()));
        entry.setExpiresAt(toLong(row.get("expires_at"), 0L));
        String metaStr = (String) row.get("metadata");
        if (metaStr != null && !metaStr.isEmpty()) {
            try { entry.setMetadata(gson.fromJson(metaStr, Map.class)); } catch (Exception ignored) {}
        }
        // 召回时要按会话排除当前会话的 chat_history（见 TLAiAgent.recallAgentMemory）；
        // session_id 是表列，不一定在 metadata 里，这里补齐
        Object sid = row.get("session_id");
        if (sid != null && !String.valueOf(sid).isEmpty()) {
            Map<String, Object> meta = entry.getMetadata();
            if (meta == null) {
                meta = new java.util.LinkedHashMap<>();
                entry.setMetadata(meta);
            }
            meta.putIfAbsent("sessionId", String.valueOf(sid));
        }
        return entry;
    }

    private String extractSessionId(String scopedKey) {
        int idx = scopedKey.indexOf(':');
        return idx > 0 ? scopedKey.substring(0, idx) : scopedKey;
    }

    private Long toLong(Object val, long defaultVal) {
        if (val == null) return defaultVal;
        if (val instanceof Number) return ((Number) val).longValue();
        try { return Long.parseLong(val.toString()); }
        catch (NumberFormatException e) { return defaultVal; }
    }

    private void ensureCacheCapacity() {
        if (cache.size() <= maxCacheEntries) return;
        cache.values().stream().min(Comparator.comparingLong(TLMemoryEntry::getCreatedAt))
                .ifPresent(oldest -> cache.remove(oldest.getKey()));
    }
}
