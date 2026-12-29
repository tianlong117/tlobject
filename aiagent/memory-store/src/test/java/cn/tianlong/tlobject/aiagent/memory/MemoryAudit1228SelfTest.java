package cn.tianlong.tlobject.aiagent.memory;

import cn.tianlong.tlobject.base.TLMsg;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 记忆模块 2026-12-28 审计修复自测（runnable main，无 JUnit）。
 *
 * <p>覆盖：
 * ① 长期记忆缓存淘汰（ensureCapacity）只移出内存、不记 deletedKeys；compact 以磁盘为基准
 *    合并（磁盘全量 − deletedKeys − 过期 + cache 覆盖），淘汰不会把磁盘记忆抹掉；
 * ② 缓存未命中时 retrieve 回落磁盘查找；
 * ③ 短期记忆 purgeUser 实现（旧实现继承基类返回 unsupported → 彻底删除用户 memory 阶段失败）。
 *
 * <p>失败退出码 1。
 */
public class MemoryAudit1228SelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("tl-memory-audit1228");
        try {
            testLongTermEvictionKeepsDisk(base.resolve("lt1"));
            testLongTermRetrieveFallsBackToDisk(base.resolve("lt2"));
            testLongTermDeleteEvictedEntry(base.resolve("lt3"));
            testShortTermPurgeUser(base.resolve("st1"));
        } finally {
            deleteRecursively(base);
        }
        System.out.println("[MemoryAudit1228SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    /** 淘汰(缓存上限 2) → compact → 磁盘仍是 3 条，重启后全部可召回。 */
    static void testLongTermEvictionKeepsDisk(Path base) throws Exception {
        TLLongTermMemoryModule m = newModule(base, 2);
        store(m, "alice", "k1", "v1");
        store(m, "alice", "k2", "v2");
        store(m, "alice", "k3", "v3");
        m.persistPending();

        check("1 超出上限后缓存被裁到 <= 2", cacheSize(m) <= 2);
        check("2 缓存淘汰不进 deletedKeys", deletedKeys(m).isEmpty());

        m.compact();   // 旧实现以 cache.values() 重写全文件 → 被淘汰的条目永久丢失
        Path f = base.resolve("alice").resolve("longterm_memory").resolve("memory_store.jsonl");
        check("3 compact 后磁盘仍保留全部 3 条（淘汰≠删除）", lineCount(f) == 3);

        TLLongTermMemoryModule m2 = newModule(base, 2);
        check("4 重启后三条都可召回",
                has(m2, "alice", "k1") && has(m2, "alice", "k2") && has(m2, "alice", "k3"));
    }

    /** 缓存未命中时 retrieve 回落磁盘（被淘汰的条目仍可按键取回）。 */
    static void testLongTermRetrieveFallsBackToDisk(Path base) throws Exception {
        TLLongTermMemoryModule m = newModule(base, 2);
        store(m, "bob", "k1", "v1");
        store(m, "bob", "k2", "v2");
        store(m, "bob", "k3", "v3");
        m.persistPending();
        // 直接在 m 上：三条中必有一条已不在 cache（上限 2）
        boolean allOk = has(m, "bob", "k1") && has(m, "bob", "k2") && has(m, "bob", "k3");
        check("5 被缓存淘汰的条目 retrieve 回落磁盘可取回", allOk);

        // 清空缓存模拟重启后的淘汰状态：只剩磁盘
        cache(m).clear();
        boolean afterClear = has(m, "bob", "k2");
        check("6 缓存清空后 retrieve 仍从磁盘取回", afterClear);
    }

    /** 2026-12-29 审计：已被缓存淘汰的条目 delete 必须生效并落盘，retrieve 磁盘回落不得复活已删条目。 */
    static void testLongTermDeleteEvictedEntry(Path base) throws Exception {
        TLLongTermMemoryModule m = newModule(base, 10);
        store(m, "alice", "k1", "v1");
        store(m, "alice", "k2", "v2");
        m.persistPending();
        // 手动把 k1 从缓存移除（模拟 ensureCapacity 淘汰：磁盘仍在，缓存不在）
        String k1Key = null;
        for (Object k : cache(m).keySet()) {
            if (String.valueOf(k).contains("k1")) { k1Key = String.valueOf(k); break; }
        }
        check("10 定位 k1 缓存键", k1Key != null);
        cache(m).remove(k1Key);
        TLMsg d = m.delete(null, new TLMsg().setParam("userId", "alice").setParam("memoryKey", "k1"));
        check("11 淘汰后的条目 delete 生效（旧实现 removed==null 返回失败）",
                d != null && d.parseBoolean("result", false));
        check("12 已删的淘汰条目 retrieve 不再复活", !has(m, "alice", "k1"));
        Path f = base.resolve("alice").resolve("longterm_memory").resolve("memory_store.jsonl");
        check("13 磁盘同步删除 k1 且保留 k2", lineCount(f) == 1 && has(m, "alice", "k2"));

        // 模拟"删除后 compact 尚未覆盖磁盘"的窗口：deletedKeys 保留时磁盘回落也不得复活
        store(m, "bob", "b1", "vb");
        m.persistPending();
        deletedKeys(m).add(keyOf(m, "bob", "b1"));
        check("14 deletedKeys 命中时 retrieve 磁盘回落不复活",
                !has(m, "bob", "b1"));
    }

    static String keyOf(TLLongTermMemoryModule m, String user, String k) throws Exception {
        // 先 retrieve 一下让条目回到缓存，再从缓存键里定位完整 scoped key
        m.retrieve(null, new TLMsg().setParam("userId", user).setParam("memoryKey", k));
        for (Object key : cache(m).keySet()) {
            if (String.valueOf(key).contains(":" + k)) return String.valueOf(key);
        }
        return user + ":" + k;
    }

    /** 短期记忆 purgeUser：按会话前缀清，其它会话不受影响，RESULT=true。 */
    static void testShortTermPurgeUser(Path base) throws Exception {
        TLShortTermMemoryModule m = new TLShortTermMemoryModule("stPurgeTest");
        setField(m, cn.tianlong.tlobject.aiagent.TLBaseMemory.class, "agentNamespace", "ns1");
        m.init();
        m.store(null, new TLMsg().setParam("sessionId", "s1").setParam("memoryKey", "k1").setParam("memoryValue", "v1"));
        m.store(null, new TLMsg().setParam("sessionId", "s1").setParam("memoryKey", "k2").setParam("memoryValue", "v2"));
        m.store(null, new TLMsg().setParam("sessionId", "s2").setParam("memoryKey", "k3").setParam("memoryValue", "v3"));

        TLMsg r = m.purgeUser("alice", Arrays.asList("s1"));
        check("7 短期记忆 purgeUser 成功（旧实现 unsupported）", r != null && r.parseBoolean("result", false));
        check("8 s1 的条目被清掉", !m.retrieve(null, new TLMsg().setParam("sessionId", "s1").setParam("memoryKey", "k1"))
                .parseBoolean("result", false));
        check("9 其它会话条目保留", m.retrieve(null, new TLMsg().setParam("sessionId", "s2").setParam("memoryKey", "k3"))
                .parseBoolean("result", false));
    }

    // ======================== helpers ========================

    static TLLongTermMemoryModule newModule(Path base, int maxCache) throws Exception {
        Files.createDirectories(base);
        TLLongTermMemoryModule m = new TLLongTermMemoryModule("testMemory");
        setField(m, TLLongTermMemoryModule.class, "storagePath", base.toString());
        setField(m, TLLongTermMemoryModule.class, "maxCacheEntries", maxCache);
        m.init();
        return m;
    }

    static void store(TLLongTermMemoryModule m, String user, String key, String value) {
        m.store(null, new TLMsg()
                .setParam("userId", user)
                .setParam("sessionId", "s-" + user)
                .setParam("memoryKey", key)
                .setParam("memoryValue", value));
    }

    static boolean has(TLLongTermMemoryModule m, String user, String key) {
        TLMsg r = m.retrieve(null, new TLMsg().setParam("userId", user).setParam("memoryKey", key));
        return r != null && r.parseBoolean("result", false);
    }

    @SuppressWarnings("unchecked")
    static java.util.Map<String, ?> cache(TLLongTermMemoryModule m) throws Exception {
        Field f = TLLongTermMemoryModule.class.getDeclaredField("cache");
        f.setAccessible(true);
        return (java.util.Map<String, ?>) f.get(m);
    }

    static int cacheSize(TLLongTermMemoryModule m) throws Exception {
        return cache(m).size();
    }

    @SuppressWarnings("unchecked")
    static Set<String> deletedKeys(TLLongTermMemoryModule m) throws Exception {
        Field f = TLLongTermMemoryModule.class.getDeclaredField("deletedKeys");
        f.setAccessible(true);
        return (Set<String>) f.get(m);
    }

    static int lineCount(Path p) throws Exception {
        if (!Files.exists(p)) return 0;
        List<String> lines = Files.readAllLines(p, StandardCharsets.UTF_8);
        int n = 0;
        for (String l : lines) if (!l.trim().isEmpty()) n++;
        return n;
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
