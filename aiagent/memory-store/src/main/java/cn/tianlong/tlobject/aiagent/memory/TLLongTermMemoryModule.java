package cn.tianlong.tlobject.aiagent.memory;

import cn.tianlong.tlobject.aiagent.TLBaseMemory;
import cn.tianlong.tlobject.aiagent.TLConversationHistory;
import cn.tianlong.tlobject.aiagent.TLLlmProvider;
import cn.tianlong.tlobject.aiagent.TLMemoryEntry;
import cn.tianlong.tlobject.aiagent.TLPathSafety;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

/**
 * 长期记忆模块。基于文件持久化的JSON存储。
 * 适用于跨会话的持久化记忆，进程重启后保留。
 * 使用异步写入减少IO开销。
 *
 * 创建日期：2026/7/4
 * 作者:tianlong
 */
public class TLLongTermMemoryModule extends TLBaseMemory {

    /** 存储基础目录路径（各用户在此下建子目录） */
    private String storagePath = "./data/";

    /** 内存缓存（减少磁盘读取） */
    private Map<String, TLMemoryEntry> cache;

    /** 最大缓存条目数 */
    private int maxCacheEntries = 10000;

    /** JSON序列化 */
    private Gson gson;

    /** 新增条目队列（用于增量追加写入） */
    private ConcurrentLinkedQueue<TLMemoryEntry> pendingWrites;

    /** 异步写入线程 */
    private ExecutorService writeExecutor;

    /** 存储文件名——JSONL格式（每行一个JSON entry） */
    private static final String STORE_FILE = "memory_store.jsonl";

    /**
     * H-5：统一 userId 规范形式——普通 userId（字母数字开头、仅 [A-Za-z0-9._-] 且 safeSegment 不变）
     * 原样保留（兼容存量数据）；含冒号/斜杠/特殊字符的编码为 "u_" + UTF-8 hex（无碰撞、可逆），
     * 过长用 SHA-256。全链路（key 前缀、目录名、clearAll/purgeUser 匹配）只用此规范值，消除
     * 「目录用 safeSegment、key 用 extractUserId 原始子串」两套映射导致的覆写丢数据/purge 失效。
     */
    static String canonicalUserId(String userId) {
        if (userId == null) return "default";
        String u = userId.trim();
        if (u.isEmpty() || ".".equals(u) || "..".equals(u)) return "default";
        if (u.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
                && TLPathSafety.safeSegment(u, "default").equals(u)) return u;
        byte[] bytes = u.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 40) return "u_h" + sha256Hex(bytes);
        StringBuilder sb = new StringBuilder("u_");
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static String sha256Hex(byte[] data) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(new String(data, StandardCharsets.UTF_8).hashCode());
        }
    }

    /** M-M9：把写队列/调度器在途任务冲刷完再关闭（destroy / JVM shutdown hook 调用） */
    public synchronized void shutdownWriterResources() {
        ExecutorService we = writeExecutor;
        if (we != null && !we.isShutdown()) {
            try {
                java.util.concurrent.Future<?> barrier = we.submit(() -> { });
                barrier.get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                putLog("Memory flush barrier failed: " + e, LogLevel.WARN);
            }
            we.shutdown();
            try { we.awaitTermination(5, TimeUnit.SECONDS); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        java.util.concurrent.ScheduledExecutorService sc = compactRetryScheduler;
        if (sc != null && !sc.isShutdown()) {
            sc.shutdownNow();
        }
    }

    @Override
    protected TLMsg destroy(Object fromWho, TLMsg msg) {
        shutdownWriterResources();
        return super.destroy(fromWho, msg);
    }

    /** 获取 userId 专属的存储文件路径（userId 是用户可控值，必须净化后再拼路径） */
    private Path getUserStorePath(String userId) {
        String uid = TLPathSafety.safeSegment(userId, "default");
        return Paths.get(storagePath, uid, "longterm_memory", STORE_FILE);
    }

    /** 扫描所有用户目录，返回已有的 store 文件列表 */
    private java.util.List<Path> listAllStoreFiles() {
        java.util.List<Path> files = new java.util.ArrayList<>();
        try {
            java.io.File base = Paths.get(storagePath).toFile();
            if (!base.exists() || !base.isDirectory()) return files;
            java.io.File[] userDirs = base.listFiles(java.io.File::isDirectory);
            if (userDirs == null) return files;
            for (java.io.File ud : userDirs) {
                Path p = Paths.get(ud.getAbsolutePath(), "longterm_memory", STORE_FILE);
                if (Files.exists(p)) files.add(p);
            }
        } catch (Exception ignored) {}
        return files;
    }

    /** compact阈值：dirty/deleted条目数超过此值时触发compact */
    private static final int COMPACT_THRESHOLD = 100;

    /** 已删除条目的key集合（用于compact时过滤） */
    private Set<String> deletedKeys;

    /** 2026-12-31 审计：存在"已标删但尚未成功落盘"的删除（compact 失败遗留）——
     *  persistPending 见到它也会补做 compact，delete 重试时据此重新落盘 */
    private volatile boolean pendingDeleteCompact = false;
    /** 失败自动重试计数（5s/10s/15s 最多 3 次；成功清零） */
    private volatile int compactRetryAttempts = 0;
    /** M-M6：重试用单线程调度器（不再每次 new 裸线程） */
    private java.util.concurrent.ScheduledExecutorService compactRetryScheduler;
    /** M-M9：JVM shutdown hook 只注册一次 */
    private volatile boolean shutdownHookRegistered = false;
    /** M-M9：最近一次 flush 失败/丢数据的窗口说明（注释可见） */

    /** 是否已加载 */
    private boolean loaded = false;

    // ---- embedding 语义搜索 ----
    private boolean enableEmbedding = false;
    private String embeddingModel = "text-embedding-3-small";

    public TLLongTermMemoryModule() {
        super();
        this.memoryType = "longTerm";
    }

    public TLLongTermMemoryModule(String name) {
        super(name);
        this.memoryType = "longTerm";
    }

    public TLLongTermMemoryModule(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
        this.memoryType = "longTerm";
    }

    @Override
    protected void setModuleParams() {
        super.setModuleParams();
        if (params != null) {
            if (params.get("storagePath") != null)
                storagePath = params.get("storagePath");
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
        gson = new GsonBuilder().setDateFormat("yyyy-MM-dd HH:mm:ss").create();
        cache = new ConcurrentHashMap<>();
        pendingWrites = new ConcurrentLinkedQueue<>();
        deletedKeys = ConcurrentHashMap.newKeySet();
        // M-M9：重复 init 先收口旧写线程与调度器（防线程/在途任务泄漏）
        shutdownWriterResources();
        writeExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "longterm-memory-writer");
            t.setDaemon(true);
            return t;
        });
        compactRetryScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "longterm-memory-compact-retry");
            t.setDaemon(true);
            return t;
        });
        if (!shutdownHookRegistered) {
            shutdownHookRegistered = true;
            try {
                Runtime.getRuntime().addShutdownHook(new Thread(this::shutdownWriterResources,
                        "longterm-memory-shutdown"));
            } catch (IllegalStateException ignored) { }
        }
        loadFromDisk();
        return this;
    }

    // ======================== 动作实现 ========================

    @Override
    @SuppressWarnings("unchecked")
    protected TLMsg store(Object fromWho, TLMsg msg) {
        String userId = canonicalUserId(msg.getStringParam("userId", msg.getStringParam(AI_P_SESSIONID, "global")));
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "global");
        TLMemoryEntry entry = (TLMemoryEntry) msg.getParam("entry", TLMemoryEntry.class);
        if (entry == null) {
            String key = msg.getStringParam(AI_P_MEMORYKEY, "");
            if (key.isEmpty()) {
                key = "mem_" + UUID.randomUUID().toString().substring(0, 8);
            }
            Object value = msg.getParam(AI_P_MEMORYVALUE);
            String tag = msg.getStringParam(AI_P_MEMORYTAG, null);
            int exptimeMinutes = msg.getIntParam(AI_P_MEMORYEXPTIME, -1);

            // 构建scoped key（用 userId 做用户级隔离，跨会话共享记忆）
            String scopedKey = buildScopedKey(userId + ":" + (tag != null ? tag + ":" : "") + key);
            entry = new TLMemoryEntry(scopedKey, value, memoryType);
            entry.setTag(tag);
            entry.setExpiresAt(calculateExpiresAt(exptimeMinutes));

            if (msg.containsParam("metadata")) {
                entry.setMetadata((Map<String, Object>) msg.getMapParam("metadata", new HashMap<>()));
            }
        } else {
            // 外部传入 entry：key 必须带 userId 作用域，否则 persistPending 会把
            // "key 第一段"当成用户、落到错误的用户目录。补前缀用副本，不改调用方对象。
            String k = entry.getKey();
            String scopedPrefix = buildScopedKey(userId + ":");
            if (k == null || k.isEmpty())
                k = "mem_" + UUID.randomUUID().toString().substring(0, 8);
            if (!k.startsWith(scopedPrefix)) {
                String scopedKey = buildScopedKey(userId + ":" + k);
                putLog("TLLongTermMemory: 外部 entry 的 key 未带 userId 前缀，已按 userId 重挂: "
                        + k + " -> " + scopedKey, LogLevel.WARN);
                TLMemoryEntry scoped = new TLMemoryEntry(scopedKey, entry.getValue(), entry.getType());
                scoped.setTag(entry.getTag());
                scoped.setCreatedAt(entry.getCreatedAt());
                scoped.setExpiresAt(entry.getExpiresAt());
                scoped.setMetadata(entry.getMetadata());
                entry = scoped;
            }
        }

        // 召回时按会话排除当前会话的 chat_history；文件版 key 无 session 段，靠 metadata 补
        Map<String, Object> entryMeta = entry.getMetadata();
        if (entryMeta == null) entryMeta = new HashMap<>();
        entryMeta.putIfAbsent("sessionId", sessionId);
        entry.setMetadata(entryMeta);

        // embedding：文本向量化并存入 entry metadata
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
                        meta.put("embedding", vectorToString(vector));
                        entry.setMetadata(meta);
                    }
                }
            } catch (Exception e) {
                putLog("embedding store failed: " + e.toString(), LogLevel.WARN);
            }
        }

        // 同名 key 重新写入：撤销之前的删除标记（否则 retrieve/compact 会把它当已删）
        // 与 compact/delete/clearAll 同锁，避免 compact 读 cache 与写盘期间并发改动；
        // 待写队列先剔除同 key 旧条目再入队（否则同 key 多行持续追加、JSONL 膨胀）。
        final TLMemoryEntry pendingEntry = entry;
        synchronized (this) {
            if (deletedKeys != null) deletedKeys.remove(pendingEntry.getKey());
            cache.put(pendingEntry.getKey(), pendingEntry);
            // 强制maxCacheEntries限制
            ensureCapacity();
            // 增量异步写入：只追加新条目到JSONL文件
            if (pendingWrites != null) {
                pendingWrites.removeIf(e -> e != null && pendingEntry.getKey().equals(e.getKey()));
                pendingWrites.add(pendingEntry);
            }
        }
        schedulePersist();

        // 摘要模式：碎片照常落库（不改动现有长期记忆）+ 进攒批缓冲；满批 LLM 提炼
        if (summaryEnabled && entry.getValue() != null) {
            try {
                String agentName = msg.getStringParam("agentName", null);
                long maxSeq = msg.getIntParam("maxSeq", 0);
                collectSummaryFragment(sessionId, userId, agentName, entry.getValue().toString(), maxSeq);
            } catch (Exception e) {
                putLog("summary collect failed: " + e.toString(), LogLevel.WARN);
            }
        }

        putLog("Long-term memory stored: " + entry.getKey(), LogLevel.DEBUG);
        return createMsg().setParam(RESULT, true).setParam("key", entry.getKey());
    }

    /** 摘要条目持久化：内存缓存 + 异步追加 JSONL（与碎片同通道）。返回是否已登记落盘 */
    @Override
    protected boolean storeSummaryEntry(TLMemoryEntry entry) {
        synchronized (this) {
            cache.put(entry.getKey(), entry);
            if (pendingWrites != null) {
                pendingWrites.removeIf(e -> e != null && entry.getKey().equals(e.getKey()));
                pendingWrites.add(entry);
            }
        }
        schedulePersist();
        return true;
    }

    /** 补批收集：该 userId 未被摘要覆盖的历史碎片（createdAt > fromTs，时间序） */
    @Override
    protected List<String> seedSummaryBuffer(String userId, long fromTs) {
        userId = canonicalUserId(userId);
        // 必须经 buildScopedKey 拼前缀：配了 agentNamespace 时 key 是 "ns:userId:..."，
        // 裸前缀匹配不到（与 search/clearAll 同口径）
        String chatHistoryPrefix = buildScopedKey(userId + ":" + TAG_CHAT_HISTORY + ":");
        return cache.values().stream()
                .filter(e -> !e.isExpired())
                .filter(e -> e.getKey().startsWith(chatHistoryPrefix))
                .filter(e -> e.getCreatedAt() > fromTs)
                .sorted(Comparator.comparingLong(TLMemoryEntry::getCreatedAt))
                .map(e -> e.getValue() != null ? e.getValue().toString() : "")
                .collect(Collectors.toList());
    }

    @Override
    protected TLMsg retrieve(Object fromWho, TLMsg msg) {
        String key = msg.getStringParam(AI_P_MEMORYKEY, "");
        String userId = canonicalUserId(msg.getStringParam("userId", msg.getStringParam(AI_P_SESSIONID, "global")));
        String tag = msg.getStringParam(AI_P_MEMORYTAG, null);

        // 构建完整key（用 userId）
        String scopedKey = buildScopedKey(userId + ":" + (tag != null ? tag + ":" : "") + key);

        TLMemoryEntry entry = cache.get(scopedKey);
        if (entry != null && deletedKeys.contains(scopedKey)) entry = null;   // 已删条目不得返回
        if (entry == null) {
            // 缓存淘汰只从内存移除（数据仍在磁盘）：未命中时回落磁盘文件查找，避免"缓存没挤出去=
            // 记忆永久查不到"。命中后放回缓存（并维持容量上限）。
            entry = findEntryOnDisk(scopedKey);
            if (entry != null && entry.isExpired()) entry = null;
            if (entry != null) {
                cache.put(entry.getKey(), entry);
                ensureCapacity();
            }
        }
        if (entry == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_MEMORYRESULT, null);
        }
        if (entry.isExpired()) {
            cache.remove(scopedKey);
            deletedKeys.add(scopedKey);
            schedulePersist();
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_MEMORYRESULT, null);
        }

        return createMsg().setParam(RESULT, true)
                .setParam(AI_P_MEMORYVALUE, entry.getValue())
                .setParam(AI_P_MEMORYRESULT, entry.getValue())
                .setParam("entry", entry);
    }

    @SuppressWarnings("unchecked")
    @Override
    protected TLMsg search(Object fromWho, TLMsg msg) {
        String query = msg.getStringParam(AI_P_MEMORYQUERY, "");
        String userId = canonicalUserId(msg.getStringParam("userId", msg.getStringParam(AI_P_SESSIONID, "global")));
        // M-M7：全局搜索必须显式 systemArgs.globalScope=true（内部编排器专用）；否则 userId="global"
        // 只按字面用户 "global" 过滤，不能借此跨用户读取全部长期记忆
        final boolean unscoped = "true".equalsIgnoreCase(
                String.valueOf(msg.getSystemParam("globalScope", ""))) && "global".equals(userId);
        String tag = msg.getStringParam(AI_P_MEMORYTAG, null);
        int topK = msg.getIntParam(AI_P_TOPK, 5);
        // 摘要模式路由：碎片仅当"已被该用户摘要覆盖"（createdAt <= 最新摘要时间）时才排除；
        // 未被覆盖的碎片（开启前的历史碎片、补批残余）照常召回——不丢记忆。
        // 存在未覆盖碎片时触发后台增量补批（一次性）。
        boolean excludeChatHistory = summaryEnabled && tag == null;
        // 用户前缀必须经 buildScopedKey（含 agentNamespace），裸 userId: 在配置 namespace 时匹配不到
        String scopePrefix = buildScopedKey(userId + ":");
        long maxSummaryTs = 0L, maxFragmentTs = 0L;
        if (excludeChatHistory) {
            for (TLMemoryEntry e : cache.values()) {
                if (e.isExpired()) continue;
                if (!unscoped && !e.getKey().startsWith(scopePrefix)) continue;
                if (e.getKey().contains(":" + TAG_SESSION_SUMMARY + ":")) {
                    if (e.getCreatedAt() > maxSummaryTs) maxSummaryTs = e.getCreatedAt();
                } else if (TAG_CHAT_HISTORY.equals(e.getTag())) {
                    if (e.getCreatedAt() > maxFragmentTs) maxFragmentTs = e.getCreatedAt();
                }
            }
            if (maxFragmentTs > maxSummaryTs) {
                ensureSummarySeed(userId, maxSummaryTs);
            }
        }
        boolean hasSummaryCover = maxSummaryTs > 0L;

        // embedding 语义搜索
        if (enableEmbedding && embeddingProviderInstance != null && !query.isEmpty()) {
            try {
                TLMsg embedResult = putMsg(embeddingProviderInstance, createMsg().setAction(LLM_EMBEDDING)
                        .setParam(AI_P_EMBEDTEXT, query).setParam(AI_P_EMBEDDINGMODEL, embeddingModel));
                if (embedResult != null && embedResult.parseBoolean(RESULT, false)
                        && embedResult.getParam(AI_P_EMBEDDING) instanceof float[]) {
                    float[] queryVec = (float[]) embedResult.getParam(AI_P_EMBEDDING);
                    // 过滤候选 + 算相似度
                    List<Map.Entry<TLMemoryEntry, Double>> scored = new ArrayList<>();
                    for (TLMemoryEntry e : cache.values()) {
                        if (e.isExpired()) continue;
                        if (!unscoped && !e.getKey().startsWith(scopePrefix)) continue;
                        if (tag != null && !tag.equals(e.getTag())) continue;
                        if (excludeChatHistory && TAG_CHAT_HISTORY.equals(e.getTag())
                                && e.getCreatedAt() <= maxSummaryTs) continue;
                        float[] entryVec = getEmbedding(e);
                        if (entryVec == null) continue;
                        double sim = cosineSimilarity(queryVec, entryVec);
                        if (sim > 0.3) scored.add(new AbstractMap.SimpleEntry<>(e, sim));
                    }
                    if (!scored.isEmpty()) {
                        scored.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
                        List<TLMemoryEntry> results = new ArrayList<>();
                        for (int i = 0; i < Math.min(topK, scored.size()); i++)
                            results.add(scored.get(i).getKey());
                        putLog("embedding search: query=" + query + " candidates=" + scored.size(), LogLevel.DEBUG);
                        return createMsg().setParam(RESULT, true)
                                .setParam(AI_P_MEMORYRESULT, results).setParam("count", results.size());
                    }
                }
            } catch (Exception e) {
                putLog("embedding search failed: " + e.toString() + ", fallback to contains", LogLevel.WARN);
            }
        }

        // 回落 contains 匹配（lambda 需 final 拷贝：maxSummaryTs 在聚合循环中已赋值）
        final long summaryCoverTs = maxSummaryTs;
        List<TLMemoryEntry> results = cache.values().stream()
                .filter(e -> !e.isExpired())
                .filter(e -> {
                    if (!unscoped && !e.getKey().startsWith(scopePrefix)) {
                        return false;
                    }
                    if (tag != null && !tag.equals(e.getTag())) {
                        return false;
                    }
                    if (excludeChatHistory && TAG_CHAT_HISTORY.equals(e.getTag())
                            && e.getCreatedAt() <= summaryCoverTs) {
                        return false;
                    }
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

        return createMsg().setParam(RESULT, true)
                .setParam(AI_P_MEMORYRESULT, results)
                .setParam("count", results.size());
    }

    /** 从 entry metadata 中提取 embedding 向量（null 表示无向量） */
    private static float[] getEmbedding(TLMemoryEntry entry) {
        if (entry.getMetadata() == null) return null;
        Object v = entry.getMetadata().get("embedding");
        if (v == null) return null;
        return stringToVector(v.toString());
    }

    /** float[] → 逗号分隔字符串（存入 JSON/DB；保留 6 位小数并去尾零，控制 embedding 存储膨胀） */
    static String vectorToString(float[] vec) {
        if (vec == null) return null;
        StringBuilder sb = new StringBuilder(vec.length * 8);
        for (int i = 0; i < vec.length; i++) {
            if (i > 0) sb.append(',');
            float v = vec[i];
            if (Float.isNaN(v) || Float.isInfinite(v) || Math.abs(v) > 1e9f) {
                sb.append(v);
                continue;
            }
            long scaled = Math.round((double) v * 1_000_000d);
            if (scaled == 0) {
                sb.append('0');
                continue;
            }
            if (scaled < 0) {
                sb.append('-');
                scaled = -scaled;
            }
            sb.append(scaled / 1_000_000L);
            long frac = scaled % 1_000_000L;
            if (frac > 0) {
                int start = sb.length();
                sb.append('.');
                long div = 100_000L;
                for (int d = 0; d < 6; d++) {
                    sb.append((char) ('0' + (frac / div) % 10));
                    div /= 10;
                }
                int end = sb.length();
                while (end > start + 1 && sb.charAt(end - 1) == '0') end--;
                sb.setLength(end);
            }
        }
        return sb.toString();
    }

    /** 逗号分隔字符串 → float[] */
    static float[] stringToVector(String str) {
        if (str == null || str.isEmpty()) return null;
        String[] parts = str.split(",");
        float[] vec = new float[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try { vec[i] = Float.parseFloat(parts[i]); }
            catch (NumberFormatException e) { return null; }
        }
        return vec;
    }

    /** 余弦相似度 */
    static double cosineSimilarity(float[] a, float[] b) {
        if (a.length != b.length) return 0;
        double dot = 0, normA = 0, normB = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }
        if (normA == 0 || normB == 0) return 0;
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }

    @Override
    protected synchronized TLMsg delete(Object fromWho, TLMsg msg) {
        String key = msg.getStringParam(AI_P_MEMORYKEY, "");
        String userId = canonicalUserId(msg.getStringParam("userId", msg.getStringParam(AI_P_SESSIONID, "global")));
        String tag = msg.getStringParam(AI_P_MEMORYTAG, null);

        String scopedKey = buildScopedKey(userId + ":" + (tag != null ? tag + ":" : "") + key);
        TLMemoryEntry removed = cache.remove(scopedKey);
        // 已入队但未写盘的条目也要撤销，否则 persistPending 会把刚删的条目追加回磁盘
        boolean pendingRemoved = pendingWrites != null
                && pendingWrites.removeIf(e -> scopedKey.equals(e.getKey()));
        // 缓存淘汰（ensureCapacity）只从内存移除、数据仍在磁盘：removed==null 不代表不存在。
        // 旧实现以 removed!=null 为门 → 淘汰后的条目 delete 返回 false、不记已删、不重写磁盘，
        // 且 retrieve 磁盘回落又能把它放回缓存（已删记忆复活）。
        // 2026-12-31 审计：上次 delete 的 compact 失败时 deletedKeys 已含该 key，重试会被
        // "已标删 ⇒ 磁盘不存在" 的短路判成不存在 → 永远不再 compact（旧记录留在磁盘，重启复活）。
        // 故"已标删但磁盘仍在"（lingeringOnDisk）同样视为需要重新落盘的删除。
        boolean alreadyDeleted = deletedKeys.contains(scopedKey);
        boolean lingeringOnDisk = alreadyDeleted && findEntryOnDiskRaw(scopedKey) != null;
        boolean onDisk = removed == null && !pendingRemoved && !alreadyDeleted
                && findEntryOnDiskRaw(scopedKey) != null;
        boolean existed = removed != null || pendingRemoved || onDisk || lingeringOnDisk;
        // 删除必须落盘：persistPending 只追加新条目，不能表达"删除"。
        // 这里同步 compact（删除是低频操作）：异步排队的话，"删除后立刻重启"仍可能
        // 在任务执行前退出，旧 JSONL 记录会被 loadFromDisk 读回来。
        if (existed) {
            deletedKeys.add(scopedKey);
            boolean compactOk = compact();
            if (!compactOk) {
                // 2026-12-30 审计：compact 失败（磁盘读/写失败）时旧实现仍回 RESULT=true，
                // 但旧 JSONL 记录还在磁盘 → 重启 loadFromDisk 会把已删记忆读回。如实失败，
                // deletedKeys 保留待下次 compact 重试（内存侧 retrieve 已不可见）。
                pendingDeleteCompact = true;
                // M-M6：compact() 失败时已调度重试（旧实现在这里再调一次 → 重复计数/并发重试）
                putLog("Memory delete: compact failed, deletion not durable (key=" + scopedKey + ")",
                        LogLevel.WARN);
                return createMsg().setParam(RESULT, false).setParam("removed", true)
                        .setParam("error", "compact_failed")
                        .setParam("message", "记忆已从内存移除，但落盘失败（重启后可能恢复）；请稍后重试");
            }
        }
        return createMsg().setParam(RESULT, existed).setParam("removed", existed);
    }

    @Override
    protected synchronized TLMsg clearAll(Object fromWho, TLMsg msg) {
        String rawUid = msg.getStringParam("userId", msg.getStringParam(AI_P_SESSIONID, ""));
        String userId = rawUid.isEmpty() ? "" : canonicalUserId(rawUid);
        if (userId.isEmpty()) {
            int size = cache.size();
            // compact 以磁盘为基准合并：清空必须把缓存里与磁盘上的全部 key 标为已删除，
            // 否则磁盘上的旧条目（含被缓存淘汰的）会被保留/复活
            deletedKeys.addAll(cache.keySet());
            addAllDiskKeysToDeleted();
            cache.clear();
            // 未写盘的条目同样要清，否则清空后异步 append 会把旧记忆写回
            if (pendingWrites != null) pendingWrites.clear();
            clearAllSummaryState();   // 摘要缓冲同样清空，避免清空后残留碎片再生成摘要写回
            // M-M5：清空与 delete 同口径同步 compact——异步排队时"清空后立刻重启"会把旧记忆全读回
            boolean compactOk = compact();
            if (!compactOk) {
                putLog("Memory clearAll: compact failed, clear not durable", LogLevel.WARN);
                return createMsg().setParam(RESULT, false).setParam("error", "compact_failed")
                        .setParam("message", "记忆已从内存清空，但落盘失败（重启后可能恢复）；请稍后重试");
            }
            putLog("All long-term memory cleared: " + size + " entries", LogLevel.DEBUG);
            return createMsg().setParam(RESULT, true).setParam("cleared", size);
        } else {
            // 用 extractUserId（会剥掉 agentNamespace 前缀），不能裸拼 userId:——
            // 配了 namespace 时 cache key 是 "ns:userId:..."，裸前缀匹配不到，清空会静默失效
            List<String> toRemove = cache.keySet().stream()
                    .filter(k -> userId.equals(extractUserId(k)))
                    .collect(Collectors.toList());
            toRemove.forEach(k -> { cache.remove(k); deletedKeys.add(k); });
            // 磁盘上该用户被缓存淘汰的条目也要标删（不在 cache 里但仍在 JSONL 中）
            List<TLMemoryEntry> disk = readEntries(getUserStorePath(userId));
            if (disk != null) {
                for (TLMemoryEntry e : disk) {
                    if (e.getKey() != null && userId.equals(extractUserId(e.getKey())))
                        deletedKeys.add(e.getKey());
                }
            }
            if (pendingWrites != null) {
                pendingWrites.removeIf(e -> userId.equals(extractUserId(e.getKey())));
            }
            clearSummaryStateForUser(userId);   // 清该用户的摘要缓冲（按 collect 时记录的 session 归属）
            boolean compactOk = compact();
            if (!compactOk) {
                putLog("Memory clearAll(user): compact failed, clear not durable for " + userId, LogLevel.WARN);
                return createMsg().setParam(RESULT, false).setParam("error", "compact_failed")
                        .setParam("message", "记忆已从内存移除，但落盘失败（重启后可能恢复）；请稍后重试");
            }
            putLog("Long-term memory cleared for user: " + userId + " (" + toRemove.size() + " entries)", LogLevel.DEBUG);
            return createMsg().setParam(RESULT, true).setParam("cleared", toRemove.size());
        }
    }

    // ======================== 持久化方法 ========================

    /**
     * 从磁盘加载记忆（JSONL格式，每行一条记录）
     */
    protected synchronized void loadFromDisk() {
        java.util.List<Path> storeFiles = listAllStoreFiles();
        if (storeFiles.isEmpty()) {
            loaded = true;
            putLog("No existing memory store found, starting fresh.", LogLevel.DEBUG);
            return;
        }
        int totalLoaded = 0;
        for (Path filePath : storeFiles) {
            totalLoaded += loadFromFile(filePath);
        }
        // 重启加载同样遵守 maxCacheEntries（旧实现全量装入，缓存可远超上限）
        ensureCapacity();
        loaded = true;
        putLog("Memory store loaded from " + storeFiles.size() + " user(s), " + totalLoaded + " entries total.", LogLevel.DEBUG);
    }

    /** 从单个文件加载记忆 */
    private int loadFromFile(Path filePath) {
        int count = 0;
        try (BufferedReader reader = Files.newBufferedReader(filePath, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                try {
                    TLMemoryEntry entry = gson.fromJson(line, TLMemoryEntry.class);
                    if (entry != null && !entry.isExpired() && entry.getKey() != null) {
                        cache.put(entry.getKey(), entry);
                        count++;
                    }
                } catch (Exception e) {
                    putLog("Skip corrupted line in memory store: " + e.toString(), LogLevel.WARN);
                }
            }
        } catch (IOException e) {
            putLog("Failed to load memory from disk: " + e.getMessage(), LogLevel.ERROR);
        }
        return count;
    }

    // ======================== 用户级清理（彻底删除用户） ========================

    @Override
    protected TLMsg purgeUser(String userId, List<String> sessionIds) {
        if (userId == null || userId.isEmpty())
            return createMsg().setParam(RESULT, false).setParam("error", "invalid_user_id");
        final String cu = canonicalUserId(userId);   // H-5：与 store/clearAll 同一规范值，删对目录
        int cacheCleared = 0, pendingRemoved = 0;
        synchronized (this) {
            if (cache != null) {
                int before = cache.size();
                java.util.Iterator<Map.Entry<String, TLMemoryEntry>> it = cache.entrySet().iterator();
                while (it.hasNext()) {
                    if (cu.equals(extractUserId(it.next().getKey()))) it.remove();
                }
                cacheCleared = before - cache.size();
            }
            if (pendingWrites != null) {
                for (TLMemoryEntry e : new ArrayList<>(pendingWrites)) {
                    if (cu.equals(extractUserId(e.getKey())) && pendingWrites.remove(e))
                        pendingRemoved++;
                }
            }
            // deletedKeys 不在此清理：留到文件删除成功后同步清除，避免中间窗口内残留条目
            // 被下一次 compact 当存活条目写回（彻底删除的用户复活）
        }
        clearSummaryState(sessionIds);
        clearSummaryStateForUser(cu);   // 会话列表缺省/不全时按 collect 记录的归属兜底
        // 等在途 append/compact 结束（单线程 executor 的 barrier），再删文件，避免被写回
        try {
            if (writeExecutor != null && !writeExecutor.isShutdown()) {
                java.util.concurrent.Future<?> barrier = writeExecutor.submit(() -> { });
                barrier.get(10, java.util.concurrent.TimeUnit.SECONDS);
            }
        } catch (Exception e) {
            putLog("purgeUser memory wait barrier failed: " + e, LogLevel.WARN, "purge");
        }
        boolean fileRemoved = false;
        synchronized (this) {
            try {
                Path file = getUserStorePath(cu);
                fileRemoved = Files.deleteIfExists(file);
                Path ltDir = file.getParent();
                if (ltDir != null) {
                    try { Files.deleteIfExists(ltDir); } catch (java.nio.file.DirectoryNotEmptyException ignored) { }
                    Path userDir = ltDir.getParent();
                    if (userDir != null) {
                        try { Files.deleteIfExists(userDir); } catch (java.nio.file.DirectoryNotEmptyException ignored) { }
                    }
                }
            } catch (Exception e) {
                putLog("purgeUser memory file delete failed: " + e, LogLevel.WARN, "purge");
                return createMsg().setParam(RESULT, false).setParam("error", "memory_file_delete_failed")
                        .setParam("cacheCleared", cacheCleared)
                        .setParam("pendingRemoved", pendingRemoved);
            }
            // 文件删除成功后再清 deletedKeys，并把窗口期内并发 store 进 cache/pending 的该用户条目再清一次
            if (cache != null) cache.keySet().removeIf(k -> cu.equals(extractUserId(k)));
            if (pendingWrites != null) pendingWrites.removeIf(e -> e != null && cu.equals(extractUserId(e.getKey())));
            if (deletedKeys != null) deletedKeys.removeIf(k -> cu.equals(extractUserId(k)));
        }
        return createMsg().setParam(RESULT, true)
                .setParam("cacheCleared", cacheCleared)
                .setParam("pendingRemoved", pendingRemoved)
                .setParam("fileRemoved", fileRemoved ? 1 : 0);
    }

    /**
     * 调度增量持久化（异步追加写入pending entries）
     */
    private void schedulePersist() {
        if (!loaded) return;
        writeExecutor.submit(() -> {
            try {
                persistPending();
            } catch (Exception e) {
                putLog("Async persist error: " + e.getMessage(), LogLevel.ERROR);
            }
        });
    }

    /**
     * 调度compact（异步重写全文件，去除deleted/expired条目）
     */
    private void scheduleCompact() {
        if (!loaded) return;
        writeExecutor.submit(() -> {
            try {
                compact();
            } catch (Exception e) {
                putLog("Async compact error: " + e.getMessage(), LogLevel.ERROR);
            }
        });
    }

    /**
     * 增量追加pending entries到JSONL文件
     */
    /** 从 scopedKey 提取 userId（第一段） */
    private String extractUserId(String scopedKey) {
        if (scopedKey == null) return "default";
        String key = scopedKey;
        // agentNamespace 也是 key 前缀（buildScopedKey 先拼它），不剥掉的话
        // 所有用户都会被当成同一个"用户 ns"，记忆文件全落到 ns 目录
        if (agentNamespace != null && !agentNamespace.isEmpty()
                && key.startsWith(agentNamespace + ":"))
            key = key.substring(agentNamespace.length() + 1);
        int idx = key.indexOf(':');
        return idx > 0 ? key.substring(0, idx) : "default";
    }

    protected synchronized void persistPending() {
        if (!loaded) return;
        if (pendingWrites.isEmpty()) return;

        // 先按 userId 分组（保留原对象，写失败要回队）
        Map<String, List<String>> userLines = new LinkedHashMap<>();
        Map<String, List<TLMemoryEntry>> userEntries = new LinkedHashMap<>();
        TLMemoryEntry entry;
        while ((entry = pendingWrites.poll()) != null) {
            String uid = extractUserId(entry.getKey());
            userLines.computeIfAbsent(uid, k -> new ArrayList<>()).add(gson.toJson(entry));
            userEntries.computeIfAbsent(uid, k -> new ArrayList<>()).add(entry);
        }

        boolean anyFailed = false;
        for (Map.Entry<String, List<String>> e : userLines.entrySet()) {
            try {
                Path filePath = getUserStorePath(e.getKey());
                Files.createDirectories(filePath.getParent());
                Files.write(filePath, e.getValue(), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException ioe) {
                // 已出队但写盘失败：这批条目回队，等下次重试；不能丢（旧实现只打日志）
                anyFailed = true;
                List<TLMemoryEntry> failed = userEntries.get(e.getKey());
                if (failed != null) pendingWrites.addAll(failed);
                putLog("Failed to persist memory for user " + e.getKey()
                        + "（已回队待重试）: " + ioe.getMessage(), LogLevel.ERROR);
            }
        }

        // 有失败时不做 compact：deletedKeys 与磁盘尚未对齐，留给下次成功的 persist 收口
        // 2026-12-31：此前 delete compact 失败（pendingDeleteCompact）也在这里补做
        if (!anyFailed && (deletedKeys.size() >= COMPACT_THRESHOLD || pendingDeleteCompact)) {
            compact();
        }
    }

    /** M-M6：删除/清空落盘失败后的延迟重试（单线程调度器）：5s/10s/15s 最多 3 次 */
    private synchronized void scheduleCompactRetry() {
        if (compactRetryAttempts >= 3) return;
        java.util.concurrent.ScheduledExecutorService sc = compactRetryScheduler;
        if (sc == null || sc.isShutdown()) return;
        int attempt = ++compactRetryAttempts;
        long delayMs = 5000L * attempt;
        try {
            sc.schedule(() -> {
                try {
                    if (pendingDeleteCompact) compact();
                } catch (Exception e) {
                    putLog("Memory compact retry failed: " + e, LogLevel.WARN);
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            compactRetryAttempts--;
        }
    }

    /**
     * Compact：重写全文件，去除已删除和已过期的条目。
     *
     * <p><strong>以磁盘为基准</strong>：先读回各用户文件里的全部条目，去掉 deletedKeys（显式
     * delete/clearAll）与过期条目，再用内存 cache 覆盖（最新值/尚未落盘的新条目）。
     * 不能只从 cache.values() 重建——缓存淘汰（ensureCapacity）只把条目移出内存，
     * 若以 cache 为唯一来源，一次 compact 就会把被淘汰的磁盘记忆整文件抹掉。</p>
     */
    protected synchronized boolean compact() {
        if (!loaded) return true;
        boolean allOk = true;
        try {
            // 清理缓存里的过期条目（磁盘侧在下面按文件过滤）
            cache.values().removeIf(TLMemoryEntry::isExpired);

            // 1) 磁盘全量：每个用户一个文件
            Map<String, Map<String, TLMemoryEntry>> perUser = new LinkedHashMap<>();
            java.util.Set<String> unreadableUsers = new java.util.HashSet<>();
            for (Path storeFile : listAllStoreFiles()) {
                String uid = storeFileUserId(storeFile);
                if (uid == null) continue;
                List<TLMemoryEntry> disk = readEntries(storeFile);
                if (disk == null) {
                    // 读失败的用户本轮不能重写（会把没读到的条目当已删抹掉）
                    unreadableUsers.add(uid);
                    allOk = false;
                    continue;
                }
                Map<String, TLMemoryEntry> entries = perUser.computeIfAbsent(uid, k -> new LinkedHashMap<>());
                for (TLMemoryEntry e : disk) {
                    if (e != null && e.getKey() != null) entries.put(e.getKey(), e);
                }
            }
            // 2) 应用显式删除与过期过滤
            for (Map.Entry<String, Map<String, TLMemoryEntry>> ue : perUser.entrySet()) {
                if (unreadableUsers.contains(ue.getKey())) continue;
                ue.getValue().keySet().removeIf(k -> deletedKeys.contains(k));
                ue.getValue().values().removeIf(TLMemoryEntry::isExpired);
            }
            // 3) 内存 cache 覆盖：最新值 + 尚未落盘的条目（被缓存淘汰的条目不在 cache 里，
            //    但已在步骤 1 的 perUser 中保留）
            for (TLMemoryEntry e : cache.values()) {
                if (e == null || e.getKey() == null) continue;
                if (e.isExpired() || deletedKeys.contains(e.getKey())) continue;
                String uid = extractUserId(e.getKey());
                if (unreadableUsers.contains(uid)) continue;
                perUser.computeIfAbsent(uid, k -> new LinkedHashMap<>()).put(e.getKey(), e);
            }
            // 3.5) 待写队列里的条目同样并入（含已被缓存淘汰但尚未落盘的最新值），队列最新值优先
            if (pendingWrites != null) {
                for (TLMemoryEntry e : new ArrayList<>(pendingWrites)) {
                    if (e == null || e.getKey() == null) continue;
                    if (e.isExpired() || deletedKeys.contains(e.getKey())) continue;
                    String uid = extractUserId(e.getKey());
                    if (unreadableUsers.contains(uid)) continue;
                    perUser.computeIfAbsent(uid, k -> new LinkedHashMap<>()).put(e.getKey(), e);
                }
            }

            // 4) 写回（H-5：同一目标文件路径只允许出现一次——不同 uid 若净化后撞路径，宁可跳过并告警也不互相覆盖）
            java.util.Set<Path> writtenPaths = new java.util.HashSet<>();
            for (Map.Entry<String, Map<String, TLMemoryEntry>> ue : perUser.entrySet()) {
                if (unreadableUsers.contains(ue.getKey())) continue;
                Path filePath = getUserStorePath(ue.getKey()).toAbsolutePath().normalize();
                if (!writtenPaths.add(filePath)) {
                    allOk = false;
                    putLog("compact: 多个 uid 归一化后指向同一存储文件，跳过覆盖: "
                            + ue.getKey() + " -> " + filePath, LogLevel.ERROR);
                    continue;
                }
                try {
                    List<TLMemoryEntry> sorted = new ArrayList<>(ue.getValue().values());
                    if (sorted.isEmpty()) {
                        Files.deleteIfExists(filePath);
                        continue;
                    }
                    sorted.sort((a, b) -> Long.compare(a.getCreatedAt(), b.getCreatedAt()));
                    List<String> lines = new ArrayList<>();
                    for (TLMemoryEntry e : sorted) lines.add(gson.toJson(e));

                    Files.createDirectories(filePath.getParent());
                    // 原子写：临时文件 + 替换（旧实现 TRUNCATE 原地重写，中途崩溃会截断该用户全部记忆）
                    Path tmp = filePath.resolveSibling(filePath.getFileName()
                            + ".tmp." + System.nanoTime());
                    try {
                        Files.write(tmp, lines, StandardCharsets.UTF_8,
                                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                        try {
                            Files.move(tmp, filePath, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        } catch (java.nio.file.AtomicMoveNotSupportedException am) {
                            Files.move(tmp, filePath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        }
                    } catch (IOException wio) {
                        try { Files.deleteIfExists(tmp); } catch (IOException ignored) { }
                        throw wio;
                    }
                } catch (IOException e) {
                    // 单个用户失败不影响其他用户；deletedKeys 不 clear，留待下次 compact 重试
                    allOk = false;
                    putLog("Failed to compact memory for user " + ue.getKey() + ": " + e.getMessage(),
                            LogLevel.ERROR);
                }
            }

            if (allOk) {
                // compact 已把 cache/待写队列的最新值全部落盘（全程持 this 锁，期间无新 store）：
                // 队列里本轮回写已覆盖或已标删的条目作废，避免下一轮 persistPending 重复追加同 key 行
                if (pendingWrites != null && !pendingWrites.isEmpty()) {
                    java.util.Set<String> covered = new java.util.HashSet<>();
                    for (Map<String, TLMemoryEntry> m : perUser.values()) covered.addAll(m.keySet());
                    pendingWrites.removeIf(e -> e != null && e.getKey() != null
                            && (covered.contains(e.getKey()) || deletedKeys.contains(e.getKey())));
                }
                deletedKeys.clear();
            }
            putLog("Memory store compacted: " + cache.size() + " entries cached, " + perUser.size() + " user(s)", LogLevel.DEBUG);
        } catch (Exception e) {
            allOk = false;
            putLog("Failed to compact memory: " + e.getMessage(), LogLevel.ERROR);
        }
        if (allOk) {
            pendingDeleteCompact = false;
            compactRetryAttempts = 0;
        } else if (deletedKeys != null && !deletedKeys.isEmpty()) {
            pendingDeleteCompact = true;
            scheduleCompactRetry();
        }
        return allOk;
    }

    /**
     * 读一个 store 文件里的全部条目（JSONL，按行序；同 key 后者覆盖前者由调用方处理）。
     * 文件不存在返回空表；其他 IO 错误返回 null（调用方不得据此当作"文件为空"）。
     */
    private List<TLMemoryEntry> readEntries(Path filePath) {
        List<TLMemoryEntry> out = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(filePath, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                try {
                    TLMemoryEntry entry = gson.fromJson(line, TLMemoryEntry.class);
                    if (entry != null && entry.getKey() != null) out.add(entry);
                } catch (Exception e) {
                    putLog("Skip corrupted line in memory store: " + e.toString(), LogLevel.WARN);
                }
            }
            return out;
        } catch (NoSuchFileException e) {
            return out;
        } catch (IOException e) {
            putLog("Failed to read memory store " + filePath + ": " + e.getMessage(), LogLevel.ERROR);
            return null;
        }
    }

    /** 磁盘回落查找（retrieve 缓存未命中时）：按 key 的 userId 段找到对应用户文件，取最后一次出现。
     *  已显式删除（deletedKeys）的条目不得从磁盘复活。 */
    private TLMemoryEntry findEntryOnDisk(String scopedKey) {
        if (scopedKey == null) return null;
        if (deletedKeys.contains(scopedKey)) return null;
        return findEntryOnDiskRaw(scopedKey);
    }

    /** 磁盘原始查找（**不过滤 deletedKeys**）：delete 重试/防复活判定"已标删但磁盘仍在"用 */
    private TLMemoryEntry findEntryOnDiskRaw(String scopedKey) {
        if (scopedKey == null) return null;
        List<TLMemoryEntry> list = readEntries(getUserStorePath(extractUserId(scopedKey)));
        if (list == null) return null;
        TLMemoryEntry found = null;
        for (TLMemoryEntry e : list) {
            if (scopedKey.equals(e.getKey())) found = e;
        }
        return found;
    }

    /** 把所有用户文件里的 key 记入 deletedKeys（全局 clearAll 用：被缓存淘汰的磁盘条目也要清）。 */
    private void addAllDiskKeysToDeleted() {
        for (Path f : listAllStoreFiles()) {
            List<TLMemoryEntry> list = readEntries(f);
            if (list == null) continue;
            for (TLMemoryEntry e : list) {
                if (e.getKey() != null) deletedKeys.add(e.getKey());
            }
        }
    }

    /** 从 store 文件路径反推用户目录名（storagePath/{uid}/longterm_memory/memory_store.jsonl） */
    private static String storeFileUserId(Path storeFile) {
        if (storeFile == null || storeFile.getParent() == null
                || storeFile.getParent().getParent() == null) return null;
        Path userDir = storeFile.getParent().getParent().getFileName();
        return userDir == null ? null : userDir.toString();
    }

    /**
     * 确保缓存不超过maxCacheEntries，超出时驱逐最旧条目。
     *
     * <p>缓存淘汰只从内存移除，<strong>不</strong>记入 deletedKeys——否则 compact 会把
     * 磁盘上的旧记忆整文件抹掉（淘汰 ≠ 用户删除）。磁盘数据由 compact 以磁盘为基准保留。</p>
     */
    private void ensureCapacity() {
        int guard = 0;
        while (cache.size() > maxCacheEntries && guard++ < 256) {
            TLMemoryEntry oldest = cache.values().stream()
                    .min(Comparator.comparingLong(TLMemoryEntry::getCreatedAt)).orElse(null);
            if (oldest == null) return;
            if (cache.remove(oldest.getKey(), oldest)) continue;
            // 并发下同 key 刚被新值替换（remove(key, old) 失败）：换一个再试
        }
    }
}
