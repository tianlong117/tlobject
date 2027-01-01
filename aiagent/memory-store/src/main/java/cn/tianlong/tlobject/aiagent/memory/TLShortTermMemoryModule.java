package cn.tianlong.tlobject.aiagent.memory;

import cn.tianlong.tlobject.aiagent.TLBaseMemory;
import cn.tianlong.tlobject.aiagent.TLMemoryEntry;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 短期记忆模块。基于ConcurrentHashMap的内存存储，支持TTL过期。
 * 适用于会话级别的临时记忆，进程重启后丢失。
 *
 * 创建日期：2026/7/4
 * 作者:tianlong
 */
public class TLShortTermMemoryModule extends TLBaseMemory {

    /** 记忆存储：key -> TLMemoryEntry */
    protected Map<String, TLMemoryEntry> store;

    /** 最大条目数 */
    protected int maxEntries = 1000;

    /** 上次清理时间 */
    protected long lastCleanupTime = System.currentTimeMillis();

    /** 清理间隔（毫秒；配置 cleanupInterval 单位为秒，setModuleParams 解析时 *1000） */
    protected long cleanupInterval = 60000; // 1分钟（60000ms，配置写 60 秒）

    public TLShortTermMemoryModule() {
        super();
        this.memoryType = "shortTerm";
    }

    public TLShortTermMemoryModule(String name) {
        super(name);
        this.memoryType = "shortTerm";
    }

    public TLShortTermMemoryModule(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
        this.memoryType = "shortTerm";
    }

    @Override
    protected void setModuleParams() {
        super.setModuleParams();
        if (params != null) {
            if (params.get("maxEntries") != null) {
                try { maxEntries = Integer.parseInt(params.get("maxEntries")); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("cleanupInterval") != null) {
                try { cleanupInterval = Long.parseLong(params.get("cleanupInterval")) * 1000; }
                catch (NumberFormatException ignored) {}
            }
        }
    }

    @Override
    protected TLBaseModule init() {
        store = new ConcurrentHashMap<>();
        return this;
    }

    // ======================== 动作实现 ========================

    @Override
    @SuppressWarnings("unchecked")
    protected TLMsg store(Object fromWho, TLMsg msg) {
        cleanupExpired();

        // 支持从msg直接构建或传入entry
        TLMemoryEntry passed = (TLMemoryEntry) msg.getParam("entry", TLMemoryEntry.class);
        TLMemoryEntry entry;
        if (passed == null) {
            String key = msg.getStringParam(AI_P_MEMORYKEY, "");
            if (key.isEmpty()) {
                // 自动生成key
                key = "mem_" + UUID.randomUUID().toString().substring(0, 8);
            }
            Object value = msg.getParam(AI_P_MEMORYVALUE);
            String type = msg.getStringParam(AI_P_MEMORYTYPE, memoryType);
            String tag = msg.getStringParam(AI_P_MEMORYTAG, null);
            int exptimeMinutes = msg.getIntParam(AI_P_MEMORYEXPTIME, -1);

            entry = new TLMemoryEntry(key, value, type);
            entry.setTag(tag);
            entry.setExpiresAt(calculateExpiresAt(exptimeMinutes));

            if (msg.containsParam("metadata")) {
                entry.setMetadata((Map<String, Object>) msg.getMapParam("metadata", new HashMap<>()));
            }
        } else {
            // 外部传入 entry：用副本，不改调用方对象（key 重挂/默认过期等不得污染调用方）
            String rawKey = passed.getKey();
            if (rawKey == null || rawKey.isEmpty())
                rawKey = "mem_" + UUID.randomUUID().toString().substring(0, 8);
            entry = new TLMemoryEntry(rawKey, passed.getValue(), passed.getType());
            entry.setTag(passed.getTag());
            entry.setCreatedAt(passed.getCreatedAt());
            entry.setExpiresAt(passed.getExpiresAt());
            entry.setMetadata(passed.getMetadata());
            entry.setLastAccessAt(passed.getLastAccessAt());
            int exptimeMinutes = msg.getIntParam(AI_P_MEMORYEXPTIME, -1);
            if (entry.getExpiresAt() <= 0 && (exptimeMinutes > 0 || defaultExptime > 0))
                entry.setExpiresAt(calculateExpiresAt(exptimeMinutes));
        }

        // 构建session-scoped key（含Agent命名空间）
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "global");
        String scopedKey = buildScopedKey(sessionId + ":" + entry.getKey());
        entry.setKey(scopedKey);

        // put 后再收敛容量；与 ensureCapacity 同锁，保证并发 store 时也不超上限
        synchronized (store) {
            store.put(scopedKey, entry);
            ensureCapacity();
        }
        putLog("Memory stored: " + scopedKey + " (tag=" + entry.getTag() + ")", LogLevel.DEBUG);
        return createMsg().setParam(RESULT, true).setParam("key", scopedKey);
    }

    @Override
    protected TLMsg retrieve(Object fromWho, TLMsg msg) {
        cleanupExpired();

        String key = msg.getStringParam(AI_P_MEMORYKEY, "");
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "global");
        String scopedKey = buildScopedKey(sessionId + ":" + key);

        TLMemoryEntry entry = store.get(scopedKey);
        if (entry == null || entry.isExpired()) {
            if (entry != null) store.remove(scopedKey);
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_MEMORYRESULT, null);
        }
        entry.setLastAccessAt(System.currentTimeMillis());   // LRU：命中刷新最近访问时间

        return createMsg().setParam(RESULT, true)
                .setParam(AI_P_MEMORYVALUE, entry.getValue())
                .setParam(AI_P_MEMORYRESULT, entry.getValue())
                .setParam("entry", entry);
    }

    @Override
    protected TLMsg search(Object fromWho, TLMsg msg) {
        cleanupExpired();

        String query = msg.getStringParam(AI_P_MEMORYQUERY, "");
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "global");
        String tag = msg.getStringParam(AI_P_MEMORYTAG, null);
        int topK = msg.getIntParam(AI_P_TOPK, 5);
        String scopedPrefix = buildScopedKey(sessionId + ":");

        List<TLMemoryEntry> results = store.values().stream()
                .filter(e -> !e.isExpired())
                .filter(e -> {
                    // session过滤：sessionId="global" 表示不限会话（通配全部会话，与长期记忆版口径一致）
                    if (!"global".equals(sessionId) && !e.getKey().startsWith(scopedPrefix)) {
                        return false;
                    }
                    // tag过滤
                    if (tag != null && !tag.equals(e.getTag())) {
                        return false;
                    }
                    // 简单文本匹配（key或value包含查询词）
                    if (!query.isEmpty()) {
                        String keyLower = e.getKey().toLowerCase();
                        String valueStr = (e.getValue() != null) ? e.getValue().toString().toLowerCase() : "";
                        String queryLower = query.toLowerCase();
                        return keyLower.contains(queryLower) || valueStr.contains(queryLower);
                    }
                    return true;
                })
                .sorted(Comparator.comparingLong(TLMemoryEntry::getCreatedAt).reversed())
                .limit(topK)
                .collect(Collectors.toList());
        long accessTs = System.currentTimeMillis();
        results.forEach(e -> e.setLastAccessAt(accessTs));   // 检索命中同样刷新 LRU 访问时间

        return createMsg().setParam(RESULT, true)
                .setParam(AI_P_MEMORYRESULT, results)
                .setParam("count", results.size());
    }

    @Override
    protected TLMsg delete(Object fromWho, TLMsg msg) {
        String key = msg.getStringParam(AI_P_MEMORYKEY, "");
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "global");
        String scopedKey = buildScopedKey(sessionId + ":" + key);

        TLMemoryEntry removed = store.remove(scopedKey);
        return createMsg().setParam(RESULT, removed != null)
                .setParam("removed", removed != null);
    }

    @Override
    protected TLMsg clearAll(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "");
        if (sessionId.isEmpty()) {
            int size = store.size();
            store.clear();
            putLog("All short-term memory cleared: " + size + " entries", LogLevel.DEBUG);
            return createMsg().setParam(RESULT, true).setParam("cleared", size);
        } else {
            // 仅清除指定session的记忆
            String scopedPrefix = buildScopedKey(sessionId + ":");
            List<String> toRemove = store.keySet().stream()
                    .filter(k -> k.startsWith(scopedPrefix))
                    .collect(Collectors.toList());
            toRemove.forEach(store::remove);
            putLog("Memory cleared for session: " + sessionId + " (" + toRemove.size() + " entries)", LogLevel.DEBUG);
            return createMsg().setParam(RESULT, true).setParam("cleared", toRemove.size());
        }
    }

    // ======================== 用户级清理（彻底删除用户） ========================

    /**
     * 按用户清理（彻底删除用户 memory 阶段）：本模块 key 是 sessionId 作用域
     * （buildScopedKey(sessionId + ":" + key)），按该用户的每个 session 前缀删除；
     * 未覆写时基类返回 unsupported → 编排器 memory 阶段失败、用户行保留成半删状态。
     */
    @Override
    protected TLMsg purgeUser(String userId, List<String> sessionIds) {
        if (userId == null || userId.isEmpty())
            return createMsg().setParam(RESULT, false).setParam("error", "invalid_user_id");
        int cleared = 0;
        if (store != null) {
            java.util.Set<String> ids = new java.util.LinkedHashSet<>();
            if (sessionIds != null) ids.addAll(sessionIds);
            ids.add(userId);   // 兼容以 userId 作 sessionId 存储的旧调用
            List<String> prefixes = new ArrayList<>();
            for (String sid : ids) {
                if (sid != null && !sid.isEmpty()) prefixes.add(buildScopedKey(sid + ":"));
            }
            if (!prefixes.isEmpty()) {
                List<String> toRemove = store.keySet().stream()
                        .filter(k -> {
                            for (String p : prefixes) if (k.startsWith(p)) return true;
                            return false;
                        })
                        .collect(Collectors.toList());
                toRemove.forEach(store::remove);
                cleared = toRemove.size();
            }
        }
        clearSummaryState(sessionIds);
        clearSummaryStateForUser(userId);   // 会话列表缺省/不全时按 collect 记录的归属兜底清该用户摘要缓冲
        return createMsg().setParam(RESULT, true)
                .setParam("cacheCleared", cleared)
                .setParam("pendingRemoved", 0);
    }

    // ======================== 内部方法 ========================

    /**
     * 清理过期条目
     */
    protected void cleanupExpired() {
        long now = System.currentTimeMillis();
        if (now - lastCleanupTime < cleanupInterval) return;
        lastCleanupTime = now;

        List<String> expiredKeys = store.entrySet().stream()
                .filter(e -> e.getValue().isExpired())
                .map(Map.Entry::getKey)
                .collect(Collectors.toList());

        if (!expiredKeys.isEmpty()) {
            expiredKeys.forEach(store::remove);
            putLog("Cleaned up " + expiredKeys.size() + " expired memory entries", LogLevel.DEBUG);
        }
    }

    /**
     * 确保容量不超限（真 LRU 淘汰）：按最近访问时间（未访问过回落 createdAt）循环驱逐，
     * 直到 size <= maxEntries。调用方 store 在 put 之后持 store 锁调用。
     */
    protected void ensureCapacity() {
        int guard = 0;
        while (store.size() > maxEntries && guard++ < 256) {
            TLMemoryEntry oldest = store.values().stream()
                    .min(Comparator.comparingLong(TLShortTermMemoryModule::lastAccessTime))
                    .orElse(null);
            if (oldest == null) return;
            if (store.remove(oldest.getKey(), oldest)) {
                putLog("Memory capacity limit reached, evicted: " + oldest.getKey(), LogLevel.DEBUG);
                continue;
            }
            // 并发下同 key 刚被替换（remove(key, old) 失败）：换一个再试
        }
    }

    private static long lastAccessTime(TLMemoryEntry e) {
        long access = e.getLastAccessAt();
        return access > 0 ? access : e.getCreatedAt();
    }
}
