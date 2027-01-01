package cn.tianlong.tlobject.aiagent.memory;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.aiagent.TLBaseMemory;
import cn.tianlong.tlobject.aiagent.TLMemoryEntry;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * memory-store 2027-01-01 审计修复自测（runnable main，无 JUnit）。
 *
 * <p>按核实后的口径覆盖：
 * ① 短期记忆：ensureCapacity 挪到 put 后并 while 收敛、真 LRU（lastAccessAt 刷新）、
 *    外部 entry 用副本不污染调用方、entry 分支补默认过期；
 * ② DB 记忆：clearAll(session) 缓存精确清理（不按 userId 前缀误清其他会话）、清摘要缓冲；
 *    全局 clearAll 清全部摘要缓冲；storeSummaryEntry 缺 sessionId 不再把 userId/namespace 当
 *    session_id；带 entry 的 store 也 ensureSession；seedSummaryBuffer null 响应不 NPE；
 * ③ 文件长期记忆：loadFromDisk 后遵守 maxCacheEntries；pendingWrites 同 key 去重；
 *    compact 回写后剔除已覆盖的待写条目（不重复追加）；clearAll 清摘要缓冲（用户级/全局）；
 * ④ 摘要补批防重入按 userId 粒度（多用户互不阻塞）。
 *
 * <p>失败退出码 1。
 */
public class MemoryAudit20270101SelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("tl-memory-audit20270101");
        try {
            testShortTermCapacityAndLru();
            testShortTermEntryCopyAndDefaultExpiry();
            testLongTermLoadRespectsMaxCache(base.resolve("ltLoad"));
            testLongTermPendingDedupe(base.resolve("ltDedupe"));
            testLongTermCompactClearsCoveredPending(base.resolve("ltCompact"));
            testLongTermClearAllSummary(base.resolve("ltSummary"));
            testDbClearAllSessionPrecise();
            testDbClearAllGlobalSummary();
            testDbSummaryEntryNoUserIdAsSession();
            testDbStoreWithEntryEnsuresSession();
            testDbSeedSummaryNullResult();
            testSeedInProgressPerUser();
        } finally {
            deleteRecursively(base);
        }
        System.out.println("[MemoryAudit20270101SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    // ======================== ① 短期记忆 ========================

    static void testShortTermCapacityAndLru() throws Exception {
        TLShortTermMemoryModule m = new TLShortTermMemoryModule("stCapLru");
        setField(m, TLShortTermMemoryModule.class, "maxEntries", 2);
        m.init();
        // 直接塞 5 条再调 ensureCapacity：旧实现只淘汰 1 条（留 4 条）且按 createdAt
        @SuppressWarnings("unchecked")
        Map<String, TLMemoryEntry> store = (Map<String, TLMemoryEntry>) getField(m, "store");
        for (int i = 1; i <= 5; i++) {
            TLMemoryEntry e = new TLMemoryEntry("s1:k" + i, "v" + i, "shortTerm");
            e.setCreatedAt(1000L + i);
            store.put(e.getKey(), e);
        }
        m.ensureCapacity();
        check("1 ensureCapacity 循环收敛到 maxEntries（旧实现只淘汰 1 条）", store.size() == 2);

        // 真 LRU：热点条目被 retrieve 后不先淘汰
        TLShortTermMemoryModule lru = new TLShortTermMemoryModule("stLru");
        setField(lru, TLShortTermMemoryModule.class, "maxEntries", 2);
        lru.init();
        storeShort(lru, "s1", "hot", "hot-value");
        Thread.sleep(8);
        storeShort(lru, "s1", "cold", "cold-value");
        Thread.sleep(8);
        TLMsg hit = lru.retrieve(null, new TLMsg().setParam(AI_P_SESSIONID, "s1").setParam(AI_P_MEMORYKEY, "hot"));
        boolean hitOk = hit != null && hit.parseBoolean(RESULT, false);
        storeShort(lru, "s1", "newest", "newest-value");
        boolean hotAlive = lru.retrieve(null, new TLMsg().setParam(AI_P_SESSIONID, "s1").setParam(AI_P_MEMORYKEY, "hot"))
                .parseBoolean(RESULT, false);
        boolean coldAlive = lru.retrieve(null, new TLMsg().setParam(AI_P_SESSIONID, "s1").setParam(AI_P_MEMORYKEY, "cold"))
                .parseBoolean(RESULT, false);
        check("2 真 LRU：retrieve 热点后淘汰最久未访问的冷条目（旧实现按 createdAt 淘汰热点）",
                hitOk && hotAlive && !coldAlive);
    }

    static void testShortTermEntryCopyAndDefaultExpiry() throws Exception {
        TLShortTermMemoryModule m = new TLShortTermMemoryModule("stEntryCopy");
        setField(m, TLBaseMemory.class, "defaultExptime", 1);
        m.init();
        TLMemoryEntry callerEntry = new TLMemoryEntry("raw", "v", "shortTerm");
        TLMsg r = m.store(null, new TLMsg().setParam(AI_P_SESSIONID, "s1")
                .setParam("entry", callerEntry));
        boolean storedOk = r != null && r.parseBoolean(RESULT, false);
        check("3 外部 entry 的 key 不被原地改写（调用方对象仍是 raw）",
                storedOk && "raw".equals(callerEntry.getKey()));
        check("4 外部 entry 分支补默认过期时间（不修改调用方对象）",
                callerEntry.getExpiresAt() == 0L);
        TLMsg rt = m.retrieve(null, new TLMsg().setParam(AI_P_SESSIONID, "s1").setParam(AI_P_MEMORYKEY, "raw"));
        TLMemoryEntry stored = rt == null ? null : (TLMemoryEntry) rt.getParam("entry", TLMemoryEntry.class);
        check("5 落库条目带作用域 key 与默认 expiresAt",
                rt != null && rt.parseBoolean(RESULT, false) && stored != null
                        && "s1:raw".equals(stored.getKey())
                        && stored.getExpiresAt() > System.currentTimeMillis());
    }

    // ======================== ③ 文件长期记忆 ========================

    static void testLongTermLoadRespectsMaxCache(Path base) throws Exception {
        TLLongTermMemoryModule m1 = newLongTerm(base, 2);
        setField(m1, TLLongTermMemoryModule.class, "loaded", false);   // 阻止异步写盘，测试里同步 persist
        for (int i = 1; i <= 3; i++) storeLong(m1, "alice", "k" + i, "v" + i);
        setField(m1, TLLongTermMemoryModule.class, "loaded", true);
        m1.persistPending();

        TLLongTermMemoryModule m2 = newLongTerm(base, 2);
        check("6 重启 loadFromDisk 后缓存不超过 maxCacheEntries（旧实现全量装入）",
                cacheSize(m2) <= 2);
    }

    static void testLongTermPendingDedupe(Path base) throws Exception {
        TLLongTermMemoryModule m = newLongTerm(base, 10);
        setField(m, TLLongTermMemoryModule.class, "loaded", false);
        storeLong(m, "alice", "k", "v1");
        storeLong(m, "alice", "k", "v2");
        setField(m, TLLongTermMemoryModule.class, "loaded", true);
        m.persistPending();
        Path f = base.resolve("alice/longterm_memory/memory_store.jsonl");
        List<String> lines = Files.exists(f) ? Files.readAllLines(f, StandardCharsets.UTF_8) : Collections.emptyList();
        long nonEmpty = lines.stream().filter(l -> !l.trim().isEmpty()).count();
        check("7 同 key 重复 store 待写队列去重（旧实现 JSONL 两行）",
                nonEmpty == 1 && lines.get(0).contains("v2"));
    }

    static void testLongTermCompactClearsCoveredPending(Path base) throws Exception {
        TLLongTermMemoryModule m = newLongTerm(base, 10);
        setField(m, TLLongTermMemoryModule.class, "loaded", false);
        storeLong(m, "alice", "k", "v1");
        setField(m, TLLongTermMemoryModule.class, "loaded", true);
        m.compact();             // 回写时已把 cache 最新值落盘
        m.persistPending();      // 队列中同 key 条目应已作废，不得再追加一行
        Path f = base.resolve("alice/longterm_memory/memory_store.jsonl");
        check("8 compact 后同 key 待写条目作废（不再重复追加）",
                lineCount(f) == 1 && readFile(f).contains("v1"));
    }

    static void testLongTermClearAllSummary(Path base) throws Exception {
        TLLongTermMemoryModule m = newLongTerm(base, 10);
        setField(m, TLBaseMemory.class, "summaryEnabled", true);
        collectFragment(m, "s1", "alice", "frag-a");
        collectFragment(m, "s2", "bob", "frag-b");
        Map<String, List<String>> buf = summaryBuffer(m);
        boolean before = buf.containsKey("s1") && buf.containsKey("s2");
        setField(m, TLLongTermMemoryModule.class, "loaded", false);   // 避免异步 compact 干扰
        m.clearAll(null, new TLMsg().setParam("userId", "alice"));
        boolean userScoped = !buf.containsKey("s1") && buf.containsKey("s2");
        m.clearAll(null, new TLMsg());
        boolean global = buf.isEmpty();
        check("9 文件长期记忆 clearAll 清摘要缓冲（用户级精确 + 全局全清）",
                before && userScoped && global);
    }

    // ======================== ② DB 记忆 ========================

    static void testDbClearAllSessionPrecise() throws Exception {
        TLDatabaseMemoryModule m = newDatabaseModule(new FakeTable());
        FakeTable table = (FakeTable) getField(m, "memTable");
        @SuppressWarnings("unchecked")
        Map<String, TLMemoryEntry> cache = (Map<String, TLMemoryEntry>) getField(m, "cache");
        cachePut(cache, "alice:chat_history:k1", "v1", "s1");
        cachePut(cache, "alice:chat_history:k2", "v2", "s2");
        cachePut(cache, "bob:chat_history:k3", "v3", "s1");
        cachePut(cache, "carol:chat_history:k4", "v4", "s9");
        summaryBuffer(m).put("s1", new ArrayList<>(Collections.singletonList("buf-s1")));
        summaryBuffer(m).put("s2", new ArrayList<>(Collections.singletonList("buf-s2")));

        // DB 中 session_id=s1 的行：alice k1 + bob k3（按 session 删）
        table.queryRows = new ArrayList<>();
        table.queryRows.add(Collections.singletonMap("mem_key", (Object) "alice:chat_history:k1"));
        table.queryRows.add(Collections.singletonMap("mem_key", (Object) "bob:chat_history:k3"));

        // 传 userId=alice 时，旧实现按 alice: 前缀误清同一用户其他会话的 k2
        TLMsg r = m.clearAll(null, new TLMsg().setParam(AI_P_SESSIONID, "s1").setParam("userId", "alice"));
        boolean ok = r != null && r.parseBoolean(RESULT, false);
        check("10 clearAll(session) 缓存按被删行/会话精确清理，不误清同用户其他会话",
                ok && !cache.containsKey("alice:chat_history:k1")
                        && !cache.containsKey("bob:chat_history:k3")
                        && cache.containsKey("alice:chat_history:k2")
                        && cache.containsKey("carol:chat_history:k4"));
        check("11 clearAll(session) 清该会话摘要缓冲，不动其他会话",
                !summaryBuffer(m).containsKey("s1") && summaryBuffer(m).containsKey("s2"));

        // 无 userId（旧实现按 sessionId 前缀清缓存 → 缓存残留可读回已删记忆）
        TLDatabaseMemoryModule m2 = newDatabaseModule(new FakeTable());
        FakeTable t2 = (FakeTable) getField(m2, "memTable");
        @SuppressWarnings("unchecked")
        Map<String, TLMemoryEntry> c2 = (Map<String, TLMemoryEntry>) getField(m2, "cache");
        cachePut(c2, "alice:chat_history:k1", "v1", "s1");
        t2.queryRows = new ArrayList<>();
        t2.queryRows.add(Collections.singletonMap("mem_key", (Object) "alice:chat_history:k1"));
        TLMsg r2 = m2.clearAll(null, new TLMsg().setParam(AI_P_SESSIONID, "s1"));
        check("12 clearAll(session) 缺 userId 时缓存仍精确清空（旧实现前缀 s1: 清不到残留）",
                r2.parseBoolean(RESULT, false) && c2.isEmpty());
    }

    static void testDbClearAllGlobalSummary() throws Exception {
        TLDatabaseMemoryModule m = newDatabaseModule(new FakeTable());
        @SuppressWarnings("unchecked")
        Map<String, TLMemoryEntry> cache = (Map<String, TLMemoryEntry>) getField(m, "cache");
        cachePut(cache, "alice:chat_history:k1", "v1", "s1");
        summaryBuffer(m).put("s1", new ArrayList<>(Collections.singletonList("buf-s1")));
        summaryBuffer(m).put("s2", new ArrayList<>(Collections.singletonList("buf-s2")));
        TLMsg r = m.clearAll(null, new TLMsg());
        check("13 DB 全局 clearAll 清缓存并清全部摘要缓冲",
                r.parseBoolean(RESULT, false) && cache.isEmpty() && summaryBuffer(m).isEmpty());
    }

    static void testDbSummaryEntryNoUserIdAsSession() throws Exception {
        TLDatabaseMemoryModule m = newDatabaseModule(new FakeTable());
        FakeTable table = (FakeTable) getField(m, "memTable");
        TLMemoryEntry seed = new TLMemoryEntry("alice:session_summary:sum_legacy_1", "summary", "longTerm");
        seed.setTag("session_summary");
        Map<String, Object> meta = new HashMap<>();
        meta.put("coverSeq", 0L);
        seed.setMetadata(meta);
        boolean ok = m.storeSummaryEntry(seed);
        Map<?, ?> insertParams = lastTxInsertParams(table);
        check("14 storeSummaryEntry 缺 sessionId metadata 时写空串（不再拿 userId 当 session_id）",
                ok && insertParams != null && "".equals(insertParams.get("session_id")));

        TLMemoryEntry withSid = new TLMemoryEntry("alice:session_summary:sum_2", "summary2", "longTerm");
        withSid.setTag("session_summary");
        Map<String, Object> meta2 = new HashMap<>();
        meta2.put("sessionId", "s77");
        withSid.setMetadata(meta2);
        boolean ok2 = m.storeSummaryEntry(withSid);
        Map<?, ?> insertParams2 = lastTxInsertParams(table);
        check("15 storeSummaryEntry 有 sessionId metadata 时按该值落 session_id",
                ok2 && insertParams2 != null && "s77".equals(insertParams2.get("session_id")));
    }

    static void testDbStoreWithEntryEnsuresSession() throws Exception {
        FakeTable mem = new FakeTable();
        FakeTable sess = new FakeTable();
        TLDatabaseMemoryModule m = newDatabaseModule(mem);
        setField(m, TLDatabaseMemoryModule.class, "sessTable", sess);
        TLMemoryEntry entry = new TLMemoryEntry("alice:manual", "v", "longTerm");
        TLMsg r = m.store(null, new TLMsg().setParam("userId", "alice")
                .setParam("sessionId", "sNew").setParam("entry", entry));
        boolean sessInserted = false;
        for (TLMsg x : sess.received) {
            if (DB_INSERT.equals(x.getAction())) {
                Object p = x.getParam(DB_P_PARAMS);
                if (p instanceof Map && "sNew".equals(((Map<?, ?>) p).get("session_id")))
                    sessInserted = true;
            }
        }
        check("16 带 entry 的 store 也 ensureSession（旧实现只在自建条目分支调用）",
                r != null && r.parseBoolean(RESULT, false) && sessInserted);
    }

    static void testDbSeedSummaryNullResult() throws Exception {
        TLDatabaseMemoryModule m = newDatabaseModule(new FakeTable());
        FakeTable table = (FakeTable) getField(m, "memTable");
        table.nullOnQuery = true;
        List<String> frags;
        boolean threw = false;
        try {
            frags = m.seedSummaryBuffer("alice", 0L);
        } catch (Exception e) {
            threw = true;
            frags = null;
        }
        check("17 seedSummaryBuffer 查询响应 null 时不 NPE（返回空列表）",
                !threw && frags != null && frags.isEmpty());
    }

    // ======================== ④ 摘要补批按用户防重入 ========================

    static void testSeedInProgressPerUser() throws Exception {
        SeedProbeMemory mem = new SeedProbeMemory();
        Thread tA = new Thread(() -> mem.triggerSeed("A"), "seed-user-A");
        tA.start();
        boolean entered = mem.aEntered.await(3, TimeUnit.SECONDS);
        mem.triggerSeed("B");   // A 正在补批中，B 必须仍可触发（旧实现全局 boolean 挡住）
        boolean bCalled = mem.seedCalls.contains("B");
        mem.releaseA.countDown();
        tA.join(3000);
        check("18 摘要补批防重入按 userId 粒度（A 进行中不阻塞 B）",
                entered && mem.seedCalls.contains("A") && bCalled);
    }

    /** 摘要补批探测用最小记忆模块：A 在 seedSummaryBuffer 阻塞，B 立即返回。 */
    static class SeedProbeMemory extends TLBaseMemory {
        final CountDownLatch aEntered = new CountDownLatch(1);
        final CountDownLatch releaseA = new CountDownLatch(1);
        final Set<String> seedCalls = ConcurrentHashMap.newKeySet();

        SeedProbeMemory() {
            super("seedProbe");
            ifLog = false;
            summaryEnabled = true;
            summaryBatchSize = 1;
        }

        void triggerSeed(String userId) {
            ensureSummarySeed(userId, 0L);
        }

        @Override
        protected List<String> seedSummaryBuffer(String userId, long fromTs) {
            seedCalls.add(userId);
            if ("A".equals(userId)) {
                aEntered.countDown();
                try {
                    releaseA.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return Collections.singletonList("fragment-" + userId);
        }

        @Override protected TLMsg store(Object fromWho, TLMsg msg) { return createMsg().setParam(RESULT, true); }
        @Override protected TLMsg retrieve(Object fromWho, TLMsg msg) { return createMsg().setParam(RESULT, false); }
        @Override protected TLMsg search(Object fromWho, TLMsg msg) { return createMsg().setParam(RESULT, true); }
        @Override protected TLMsg delete(Object fromWho, TLMsg msg) { return createMsg().setParam(RESULT, true); }
        @Override protected TLMsg clearAll(Object fromWho, TLMsg msg) { return createMsg().setParam(RESULT, true); }
    }

    // ======================== helpers ========================

    static class FakeTable extends TLBaseModule {
        final List<TLMsg> received = new ArrayList<>();
        List<Map<String, Object>> queryRows = new ArrayList<>();
        boolean nullOnQuery = false;

        FakeTable() {
            super("aiMemory");
            ifLog = false;
        }

        @Override protected TLBaseModule init() { return this; }

        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            received.add(msg);
            String a = msg.getAction() == null ? "" : msg.getAction();
            if (DB_QUERY.equals(a)) {
                if (nullOnQuery) return null;
                return createMsg().setParam(RESULT, true)
                        .setParam(DB_R_RESULT, new ArrayList<>(queryRows));
            }
            if (DB_STARTTRANSACTION.equals(a) || DB_INSERT.equals(a)
                    || DB_DELETE.equals(a) || DB_UPDATE.equals(a)) {
                return createMsg().setParam(RESULT, true);
            }
            return createMsg().setParam(RESULT, true);
        }
    }

    static TLDatabaseMemoryModule newDatabaseModule(FakeTable memTable) throws Exception {
        TLDatabaseMemoryModule m = new TLDatabaseMemoryModule("dbMemAudit20270101");
        setField(m, TLDatabaseMemoryModule.class, "cache", new ConcurrentHashMap<String, TLMemoryEntry>());
        Gson gson = new GsonBuilder().setDateFormat("yyyy-MM-dd HH:mm:ss").create();
        setField(m, TLDatabaseMemoryModule.class, "gson", gson);
        setField(m, TLDatabaseMemoryModule.class, "memTable", memTable);
        return m;
    }

    static Map<?, ?> lastTxInsertParams(FakeTable table) {
        for (int i = table.received.size() - 1; i >= 0; i--) {
            TLMsg tx = table.received.get(i);
            if (!DB_STARTTRANSACTION.equals(tx.getAction())) continue;
            List<?> msgs = tx.getListParam(DB_P_MSGLIST, null);
            if (msgs == null) return null;
            for (Object o : msgs) {
                TLMsg sub = (TLMsg) o;
                if (DB_INSERT.equals(sub.getAction())) {
                    Object p = sub.getParam(DB_P_PARAMS);
                    if (p instanceof Map) return (Map<?, ?>) p;
                }
            }
        }
        return null;
    }

    static void cachePut(Map<String, TLMemoryEntry> cache, String key, String value, String sessionId) {
        TLMemoryEntry e = new TLMemoryEntry(key, value, "longTerm");
        Map<String, Object> meta = new HashMap<>();
        meta.put("sessionId", sessionId);
        e.setMetadata(meta);
        cache.put(key, e);
    }

    static TLLongTermMemoryModule newLongTerm(Path base, int maxCache) throws Exception {
        Files.createDirectories(base);
        TLLongTermMemoryModule m = new TLLongTermMemoryModule("testMemory20270101");
        setField(m, TLLongTermMemoryModule.class, "storagePath", base.toString());
        setField(m, TLLongTermMemoryModule.class, "maxCacheEntries", maxCache);
        m.init();
        return m;
    }

    static void storeShort(TLShortTermMemoryModule m, String sid, String key, String value) {
        m.store(null, new TLMsg().setParam(AI_P_SESSIONID, sid)
                .setParam(AI_P_MEMORYKEY, key).setParam(AI_P_MEMORYVALUE, value));
    }

    static void storeLong(TLLongTermMemoryModule m, String user, String key, String value) {
        m.store(null, new TLMsg().setParam("userId", user)
                .setParam(AI_P_SESSIONID, "s-" + user)
                .setParam(AI_P_MEMORYKEY, key).setParam(AI_P_MEMORYVALUE, value));
    }

    static void collectFragment(TLBaseMemory m, String sessionId, String userId, String value) throws Exception {
        Method mt = TLBaseMemory.class.getDeclaredMethod("collectSummaryFragment",
                String.class, String.class, String.class, String.class, long.class);
        mt.setAccessible(true);
        mt.invoke(m, sessionId, userId, null, value, 0L);
    }

    @SuppressWarnings("unchecked")
    static Map<String, List<String>> summaryBuffer(TLBaseMemory m) throws Exception {
        Field f = TLBaseMemory.class.getDeclaredField("summaryBuffer");
        f.setAccessible(true);
        return (Map<String, List<String>>) f.get(m);
    }

    static int cacheSize(TLLongTermMemoryModule m) throws Exception {
        Map<?, ?> cache = (Map<?, ?>) getField(m, "cache");
        return cache.size();
    }

    static String readFile(Path p) throws Exception {
        return Files.exists(p) ? new String(Files.readAllBytes(p), StandardCharsets.UTF_8) : "";
    }

    static int lineCount(Path p) throws Exception {
        if (!Files.exists(p)) return 0;
        int n = 0;
        for (String l : Files.readAllLines(p, StandardCharsets.UTF_8)) {
            if (!l.trim().isEmpty()) n++;
        }
        return n;
    }

    static Object getField(Object target, String name) throws Exception {
        Class<?> cls = target.getClass();
        while (cls != null) {
            try {
                Field f = cls.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException e) {
                cls = cls.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    static void setField(Object target, Class<?> cls, String name, Object value) throws Exception {
        Field f = cls.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    static void deleteRecursively(Path root) throws Exception {
        if (!Files.exists(root)) return;
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) { }
            });
        }
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
