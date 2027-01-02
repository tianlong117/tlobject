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
        } else {
            // H-6：与文件版对齐——外部 entry 的 key 必须带 userId 作用域前缀，缺失则用副本重挂
            // （旧实现原样入库产生"裸 key"孤儿：retrieve 查不到、purgeUser 前缀删不掉、彻底删用户后残留）
            String k = entry.getKey();
            String scopedPrefix = buildScopedKey(userId + ":");
            if (k == null || k.isEmpty()) {
                k = "mem_" + UUID.randomUUID().toString().substring(0, 8);
                String scopedKey = buildScopedKey(userId + ":" + k);
                TLMemoryEntry scoped = new TLMemoryEntry(scopedKey, entry.getValue(), entry.getType());
                scoped.setTag(entry.getTag());
                scoped.setCreatedAt(entry.getCreatedAt());
                scoped.setExpiresAt(entry.getExpiresAt());
                scoped.setMetadata(entry.getMetadata() == null ? null : new HashMap<>(entry.getMetadata()));
                entry = scoped;
            } else if (!k.startsWith(scopedPrefix)) {
                String scopedKey = buildScopedKey(userId + ":" + k);
                putLog("DB memory: 外部 entry 的 key 未带 userId 前缀，已按 userId 重挂: "
                        + k + " -> " + scopedKey, LogLevel.WARN);
                TLMemoryEntry scoped = new TLMemoryEntry(scopedKey, entry.getValue(), entry.getType());
                scoped.setTag(entry.getTag());
                scoped.setCreatedAt(entry.getCreatedAt());
                scoped.setExpiresAt(entry.getExpiresAt());
                scoped.setMetadata(entry.getMetadata() == null ? null : new HashMap<>(entry.getMetadata()));
                entry = scoped;
            }
        }
        ensureSession(sessionId, userId);   // 自建条目与外部传入 entry 两条路径都要登记会话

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

        if (!upsertByMemKey(sqlparams)) {
            putLog("DB memory store failed: " + entry.getKey(), LogLevel.ERROR);
            return createMsg().setParam(RESULT, false).setParam("error", "memory store failed");
        }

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

    /**
     * 按 mem_key 幂等写入：同事务内先删同 key 旧行再插新行（旧实现恒 DB_INSERT，
     * mem_key 无唯一约束 → 同 key 多次 store 产生多行，retrieve 取 rows[0] 可能读到旧值）。
     * 成功返回 true；DB 不可用/事务回滚返回 false（调用方不得更新缓存或谎报成功）。
     */
    private boolean upsertByMemKey(LinkedHashMap<String, Object> rowParams) {
        if (memTable == null) return false;
        try {
            Object keyObj = rowParams.get("mem_key");
            if (keyObj == null) return false;
            LinkedHashMap<String, Object> delP = new LinkedHashMap<>();
            delP.put("mem_key", String.valueOf(keyObj));
            ArrayList<TLMsg> tx = new ArrayList<>(2);
            tx.add(createMsg().setAction(DB_DELETE)
                    .setParam(DB_P_SQL, "delete from [table] where mem_key = ?")
                    .setParam(DB_P_PARAMS, delP));
            tx.add(createMsg().setAction(DB_INSERT).setParam(DB_P_PARAMS, rowParams));
            TLMsg r = putMsg(memTable, createMsg()
                    .setAction(DB_STARTTRANSACTION).setParam(DB_P_MSGLIST, tx));
            return r != null && r.parseBoolean(RESULT, false);
        } catch (Exception e) {
            putLog("DB memory upsert failed: " + e, LogLevel.WARN);
            return false;
        }
    }

    /** 摘要条目持久化：按 mem_key 幂等写入（aiMemory 表已有 tag/metadata 字段，无需新表）+ 内存缓存。返回是否落库成功 */
    @Override
    protected boolean storeSummaryEntry(TLMemoryEntry entry) {
        String sid = null;
        if (entry.getMetadata() != null) {
            Object sidObj = entry.getMetadata().get("sessionId");
            if (sidObj != null) sid = String.valueOf(sidObj);
        }
        if (sid == null || sid.isEmpty()) {
            // 旧实现按 key 第一段猜 sessionId，会把 userId/namespace 写进 session_id 列
            //（按会话 clearAll/purge 匹配不到、还可能造出假会话）；缺失就写空串并提示。
            sid = "";
            putLog("DB memory summary entry missing sessionId metadata, stored with empty session_id: "
                    + entry.getKey(), LogLevel.WARN);
        }
        LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
        sqlparams.put("session_id", sid);
        sqlparams.put("mem_key", entry.getKey());
        sqlparams.put("mem_value", entry.getValue() != null ? entry.getValue().toString() : "");
        sqlparams.put("mem_type", entry.getType());
        sqlparams.put("tag", entry.getTag());
        sqlparams.put("created_at", entry.getCreatedAt());
        sqlparams.put("expires_at", entry.getExpiresAt());
        sqlparams.put("metadata", entry.getMetadata() != null ? gson.toJson(entry.getMetadata()) : null);
        if (upsertByMemKey(sqlparams)) {
            cache.put(entry.getKey(), entry);
            return true;
        }
        putLog("DB memory summary store failed: " + entry.getKey(), LogLevel.ERROR);
        return false;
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
        List<Map<String, Object>> rows = getResultList(result);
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
                .setParam(DB_P_SQL, "select * from [table] where mem_key = ? order by id desc limit 1")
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
        // M-M7：只有显式 systemArgs.globalScope=true（内部编排器专用）才允许 userId=global 不限用户；
        // 普通调用 userId="global" 按字面用户过滤，不能跨用户读全部记忆
        boolean globalScope = "true".equalsIgnoreCase(
                String.valueOf(msg.getSystemParam("globalScope", "")));
        final boolean unscopedUser = globalScope && "global".equals(userId);
        // 过滤口径：unscopedUser 时不分用户（sessionId 仍可按会话过滤）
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
                    if (!unscopedUser && !userId.equals(sessionId)) {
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
                    sql.append(" order by created_at desc, id desc");
                    sqlparams.put("expires_at", System.currentTimeMillis());
                    TLMsg dbResult = sendToTable(memTable, createMsg().setAction(DB_QUERY)
                            .setParam(DB_P_SQL, sql.toString()).setParam(DB_P_PARAMS, sqlparams));
                    List<Map<String, Object>> rows = (List<Map<String, Object>>) dbResult.getListParam(DB_R_RESULT, new ArrayList<>());

                    List<AbstractMap.SimpleEntry<TLMemoryEntry, Double>> scored = new ArrayList<>();
                    java.util.Set<String> seenKeys = new java.util.HashSet<>();
                    if (rows != null) {
                        for (Map<String, Object> row : rows) {
                            TLMemoryEntry e = rowToEntry(row);
                            // 旧数据可能有同 mem_key 多行：只取最新一行（已按 created_at/id 倒序）
                            if (!seenKeys.add(e.getKey())) continue;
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
        if (!unscopedUser && !userId.equals(sessionId)) {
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
        sql.append(" order by created_at desc, id desc limit ?");
        sqlparams.put("limit", topK);

        TLMsg result = sendToTable(memTable, createMsg().setAction(DB_QUERY)
                .setParam(DB_P_SQL, sql.toString()).setParam(DB_P_PARAMS, sqlparams));

        List<Map<String, Object>> rows = (List<Map<String, Object>>) result.getListParam(DB_R_RESULT, new ArrayList<>());
        List<TLMemoryEntry> entries = new ArrayList<>();
        java.util.Set<String> seenKeys = new java.util.HashSet<>();
        if (rows != null) for (Map<String, Object> row : rows) {
            TLMemoryEntry e = rowToEntry(row);
            // 旧数据可能同 mem_key 多行：只保留最新一条（已按 created_at/id 倒序）
            if (seenKeys.add(e.getKey())) entries.add(e);
        }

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
        boolean removed = delete(scopedKey);
        return createMsg().setParam(RESULT, removed).setParam("removed", removed);
    }

    @Override
    protected TLMsg clearAll(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "");
        if (sessionId.isEmpty()) {
            TLMsg r = sendToTable(memTable, createMsg().setAction(DB_DELETE)
                    .setParam(DB_P_SQL, "delete from [table]"));
            if (r == null || !r.parseBoolean(RESULT, false)) {
                putLog("DB memory clearAll failed", LogLevel.ERROR);
                return createMsg().setParam(RESULT, false).setParam("error", "clear failed");
            }
            int size = cache.size(); cache.clear();
            clearAllSummaryState();   // 清空全部摘要缓冲，避免清空后残留碎片再生成摘要写回
            putLog("All DB memory cleared: " + size + " entries", LogLevel.DEBUG);
            return createMsg().setParam(RESULT, true).setParam("cleared", size);
        } else {
            // SQL 按 session_id 删；缓存 key 是 [ns:]userId:[tag:]key（前缀是 userId 不是 sessionId）：
            // 先查出本会话被删行的 mem_key 精确清缓存，再按 metadata.sessionId 兜底清同会话条目。
            // 不能用 userId 前缀整片清（会把同一用户其他会话的缓存一起清掉），也不能用
            // sessionId 前缀清（缺 userId 时缓存 key 是 alice:...，前缀 s1: 清不到 → 残留可读回）。
            LinkedHashMap<String, Object> qp = new LinkedHashMap<>();
            qp.put("session_id", sessionId);
            TLMsg qr = sendToTable(memTable, createMsg().setAction(DB_QUERY)
                    .setParam(DB_P_SQL, "select mem_key from [table] where session_id = ?")
                    .setParam(DB_P_PARAMS, qp));
            List<Map<String, Object>> keyRows = getResultList(qr);
            Set<String> sessionKeys = new HashSet<>();
            if (keyRows != null) {
                for (Map<String, Object> row : keyRows) {
                    Object mk = row == null ? null : row.get("mem_key");
                    if (mk != null) sessionKeys.add(String.valueOf(mk));
                }
            }
            LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
            sqlparams.put("session_id", sessionId);
            TLMsg r = sendToTable(memTable, createMsg().setAction(DB_DELETE)
                    .setParam(DB_P_SQL, "delete from [table] where session_id = ?")
                    .setParam(DB_P_PARAMS, sqlparams));
            if (r == null || !r.parseBoolean(RESULT, false)) {
                putLog("DB memory clearAll for session failed: " + sessionId, LogLevel.ERROR);
                return createMsg().setParam(RESULT, false).setParam("error", "clear failed");
            }
            cache.entrySet().removeIf(e -> {
                if (sessionKeys.contains(e.getKey())) return true;
                TLMemoryEntry me = e.getValue();
                Object sid = me != null && me.getMetadata() != null
                        ? me.getMetadata().get("sessionId") : null;
                return sid != null && sessionId.equals(String.valueOf(sid));
            });
            clearSummaryState(Collections.singletonList(sessionId));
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
        clearSummaryStateForUser(userId);   // 会话列表缺省/不全时按 collect 记录的归属兜底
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
        // null 响应（表不可用/无响应）与缺 RESULT 都不能当成功——彻底删用户时谎报会留下记忆数据
        return r != null && r.parseBoolean(RESULT, false);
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

    /** M-M8：synchronized 串行化 select+insert/update（防并发首写重复插行）；已知会话走缓存少一次查询 */
    private final java.util.Set<String> knownSessions = ConcurrentHashMap.newKeySet();

    private synchronized void ensureSession(String sessionId, String userId) {
        long now = System.currentTimeMillis();
        if (knownSessions.contains(sessionId)) {
            LinkedHashMap<String, Object> updateParams = new LinkedHashMap<>();
            updateParams.put("last_active", now);
            updateParams.put("session_id", sessionId);
            sendToTable(sessTable, createMsg().setAction(DB_UPDATE)
                    .setParam(DB_P_SQL, "update [table] set last_active = ? where session_id = ?")
                    .setParam(DB_P_PARAMS, updateParams));
            return;
        }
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
            params.put("created_at", now);
            params.put("last_active", now);
            TLMsg ins = sendToTable(sessTable, createMsg().setAction(DB_INSERT).setParam(DB_P_PARAMS, params));
            if (ins == null || !ins.parseBoolean(RESULT, true)) {
                // 并发/唯一键冲突：退化为更新（不重复插行、不抛错）
                LinkedHashMap<String, Object> updateParams = new LinkedHashMap<>();
                updateParams.put("last_active", now);
                updateParams.put("session_id", sessionId);
                sendToTable(sessTable, createMsg().setAction(DB_UPDATE)
                        .setParam(DB_P_SQL, "update [table] set last_active = ? where session_id = ?")
                        .setParam(DB_P_PARAMS, updateParams));
            } else {
                putLog("Session created: " + sessionId, LogLevel.DEBUG);
            }
        } else {
            LinkedHashMap<String, Object> updateParams = new LinkedHashMap<>();
            updateParams.put("last_active", now);
            updateParams.put("session_id", sessionId);
            sendToTable(sessTable, createMsg().setAction(DB_UPDATE)
                    .setParam(DB_P_SQL, "update [table] set last_active = ? where session_id = ?")
                    .setParam(DB_P_PARAMS, updateParams));
        }
        knownSessions.add(sessionId);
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
        if (result == null) return null;
        List<Map<String, Object>> list = (List<Map<String, Object>>) result.getListParam(DB_R_RESULT, null);
        if (list != null) return list;
        Map<String, Object> single = (Map<String, Object>) result.getParam(DB_R_RESULT, Map.class);
        if (single != null) { List<Map<String, Object>> w = new ArrayList<>(); w.add(single); return w; }
        return null;
    }

    private boolean delete(String scopedKey) {
        LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
        sqlparams.put("mem_key", scopedKey);
        TLMsg r = sendToTable(memTable, createMsg().setAction(DB_DELETE)
                .setParam(DB_P_SQL, "delete from [table] where mem_key = ?")
                .setParam(DB_P_PARAMS, sqlparams));
        boolean ok = r != null && r.parseBoolean(RESULT, false);
        if (ok) cache.remove(scopedKey);
        else putLog("DB memory delete failed: " + scopedKey, LogLevel.WARN);
        return ok;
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
