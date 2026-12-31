package cn.tianlong.tlobject.aiagent.memory;

import cn.tianlong.tlobject.base.TLMsg;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * 长期记忆删除/清空持久化自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P0-1）：compact 只遍历 cache 重建文件，
 * clearAll 先清 cache 再 compact → 空 cache 一次都不写，磁盘 JSONL 原样保留，
 * 重启 loadFromDisk 后已删除/已清空的记忆全部复活。delete 删某用户最后一条同理。
 *
 * <p>失败以退出码 1 结束。
 */
public class TLLongTermMemoryDeletePersistSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("tl-longterm-test");
        try {
            testDeleteAmongMany(base.resolve("t1"));
            testDeleteLastEntry(base.resolve("t2"));
            testClearAllUser(base.resolve("t3"));
            testClearAllAll(base.resolve("t4"));
            testClearAllUserWithNamespace(base.resolve("t5"));
            testDeleteCompactFailureReportsFailure(base.resolve("t6"));
            testDeleteRetryAfterCompactFailure(base.resolve("t7"));
        } finally {
            deleteRecursively(base);
        }
        System.out.println("[TLLongTermMemoryDeletePersistSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    /** 删除多条中的一条：文件重写，重启后只少这一条。 */
    static void testDeleteAmongMany(Path base) throws Exception {
        TLLongTermMemoryModule m = newModule(base, "");
        store(m, "alice", "k1", "v1");
        store(m, "alice", "k2", "v2");
        m.persistPending();
        check("1 初始两条已落盘", lineCount(storeFile(base, "alice")) == 2);

        m.delete(null, msg("alice", "k2"));
        check("2 删除后文件重写为一条", lineCount(storeFile(base, "alice")) == 1);

        TLLongTermMemoryModule m2 = newModule(base, "");
        check("3 重启后 k1 仍在", has(m2, "alice", "k1"));
        check("4 重启后 k2 不复活", !has(m2, "alice", "k2"));
    }

    /** 删除某用户最后一条：文件必须消失（或为空），重启不能复活。 */
    static void testDeleteLastEntry(Path base) throws Exception {
        TLLongTermMemoryModule m = newModule(base, "");
        store(m, "carol", "only", "value");
        m.persistPending();
        check("5 carol 初始已落盘", lineCount(storeFile(base, "carol")) == 1);

        m.delete(null, msg("carol", "only"));
        check("6 删除最后一条后文件不再保留旧记录",
                !Files.exists(storeFile(base, "carol"))
                        || lineCount(storeFile(base, "carol")) == 0);

        TLLongTermMemoryModule m2 = newModule(base, "");
        check("7 重启后最后一条不复活", !has(m2, "carol", "only"));
    }

    /** 按用户清空：该用户文件清空，其他用户保留。 */
    static void testClearAllUser(Path base) throws Exception {
        TLLongTermMemoryModule m = newModule(base, "");
        store(m, "alice", "a1", "va1");
        store(m, "alice", "a2", "va2");
        store(m, "bob", "b1", "vb1");
        m.persistPending();

        m.clearAll(null, new TLMsg().setParam("userId", "alice"));
        m.compact();   // clearAll 内部是异步 scheduleCompact，测试里同步收口
        check("8 清空 alice 后其文件无记录",
                !Files.exists(storeFile(base, "alice"))
                        || lineCount(storeFile(base, "alice")) == 0);

        TLLongTermMemoryModule m2 = newModule(base, "");
        check("9 重启后 alice 记忆不复活", !has(m2, "alice", "a1") && !has(m2, "alice", "a2"));
        check("10 重启后 bob 记忆保留", has(m2, "bob", "b1"));
    }

    /** 全量清空：所有用户文件清空，重启为空。 */
    static void testClearAllAll(Path base) throws Exception {
        TLLongTermMemoryModule m = newModule(base, "");
        store(m, "alice", "a1", "va1");
        store(m, "bob", "b1", "vb1");
        m.persistPending();

        m.clearAll(null, new TLMsg());
        m.compact();
        check("11 全量清空后 alice 文件无记录",
                !Files.exists(storeFile(base, "alice"))
                        || lineCount(storeFile(base, "alice")) == 0);
        check("12 全量清空后 bob 文件无记录",
                !Files.exists(storeFile(base, "bob"))
                        || lineCount(storeFile(base, "bob")) == 0);

        TLLongTermMemoryModule m2 = newModule(base, "");
        check("13 重启后全量记忆为空", !has(m2, "alice", "a1") && !has(m2, "bob", "b1"));
    }

    /** agentNamespace 前缀下按用户清空仍必须生效（旧实现用裸 userId: 前缀匹配 cache key）。 */
    static void testClearAllUserWithNamespace(Path base) throws Exception {
        TLLongTermMemoryModule m = newModule(base, "ns1");
        store(m, "alice", "a1", "va1");
        m.persistPending();

        m.clearAll(null, new TLMsg().setParam("userId", "alice"));
        m.compact();

        TLLongTermMemoryModule m2 = newModule(base, "ns1");
        check("14 namespace 下按用户清空后不复活", !has(m2, "alice", "a1"));
    }

    /** 2026-12-30 审计：compact 落盘失败时 delete 不得谎报成功（旧实现忽略 compact 结果回 RESULT=true） */
    static void testDeleteCompactFailureReportsFailure(Path base) throws Exception {
        Files.createDirectories(base);
        TLLongTermMemoryModule m = new TLLongTermMemoryModule("testMemory") {
            @Override protected synchronized boolean compact() { return false; }
        };
        setField(m, TLLongTermMemoryModule.class, "storagePath", base.toString());
        m.init();
        store(m, "dave", "k", "v");
        m.persistPending();
        TLMsg r = m.delete(null, msg("dave", "k"));
        boolean compactFailRejected = !r.parseBoolean("result", false)
                && "compact_failed".equals(r.getStringParam("error", ""));
        check("15 compact 失败时 delete 返回 RESULT=false + error=compact_failed",
                compactFailRejected);
        if (!compactFailRejected) System.out.println("    detail: " + r.getParam("error"));
    }

    /** 2026-12-31 审计 H3：compact 失败后重试 delete 必须真正再次 compact 落盘（旧实现重试被
     *  deletedKeys 短路成"不存在"直接返回，磁盘旧记录永不清理、重启复活） */
    static void testDeleteRetryAfterCompactFailure(Path base) throws Exception {
        Files.createDirectories(base);
        final int[] failRemaining = {1};
        TLLongTermMemoryModule m = new TLLongTermMemoryModule("testMemory") {
            @Override protected synchronized boolean compact() {
                if (failRemaining[0] > 0) { failRemaining[0]--; return false; }
                return super.compact();
            }
        };
        setField(m, TLLongTermMemoryModule.class, "storagePath", base.toString());
        m.init();
        store(m, "erin", "k", "v");
        m.persistPending();
        TLMsg first = m.delete(null, msg("erin", "k"));
        check("16 首次 delete compact 失败返回 compact_failed",
                !first.parseBoolean("result", true)
                        && "compact_failed".equals(first.getStringParam("error", "")));
        TLMsg retry = m.delete(null, msg("erin", "k"));
        check("17 重试 delete 再次触发 compact 并成功", retry.parseBoolean("result", false));
        TLLongTermMemoryModule m2 = newModule(base, "");
        check("18 重试成功后重启不复活", !has(m2, "erin", "k"));
    }

    // ======================== helpers ========================

    static TLLongTermMemoryModule newModule(Path base, String namespace) throws Exception {
        Files.createDirectories(base);
        TLLongTermMemoryModule m = new TLLongTermMemoryModule("testMemory");
        setField(m, TLLongTermMemoryModule.class, "storagePath", base.toString());
        if (namespace != null && !namespace.isEmpty()) {
            setField(m, cn.tianlong.tlobject.aiagent.TLBaseMemory.class, "agentNamespace", namespace);
        }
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
        TLMsg r = m.retrieve(null, msg(user, key));
        return r != null && r.parseBoolean("result", false);
    }

    static TLMsg msg(String user, String key) {
        return new TLMsg().setParam("userId", user).setParam("memoryKey", key);
    }

    static Path storeFile(Path base, String user) {
        return base.resolve(user).resolve("longterm_memory").resolve("memory_store.jsonl");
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
