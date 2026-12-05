package cn.tianlong.tlobject.aiagent.memory;

import cn.tianlong.tlobject.base.TLMsg;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * 长期记忆写盘失败回队自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-04 二轮审查 N3）：persistPending 先 poll 出队再写盘，IOException 时
 * 条目既不在队列也不在磁盘，永久丢失。现写失败按用户回队，下次 persist 重试。
 *
 * <p>失败退出码 1。
 */
public class TLLongTermMemoryPersistRetrySelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("tl-memory-retry");
        try {
            TLLongTermMemoryModule m = newModule(base);
            // 用同名普通文件挡住 alice/longterm_memory 目录创建 → 写盘失败
            Files.write(base.resolve("alice"), "blocker".getBytes(StandardCharsets.UTF_8));

            m.store(null, new TLMsg().setParam("userId", "alice")
                    .setParam("sessionId", "s1")
                    .setParam("memoryKey", "k1")
                    .setParam("memoryValue", "v1"));
            m.persistPending();   // 失败，条目应回队

            Files.delete(base.resolve("alice"));   // 解除阻塞
            m.persistPending();                    // 重试应成功

            Path file = base.resolve("alice/longterm_memory/memory_store.jsonl");
            check("写盘失败后条目回队并可重试落盘",
                    Files.exists(file) && lineCount(file) == 1);
        } finally {
            deleteRecursively(base);
        }
        System.out.println("[TLLongTermMemoryPersistRetrySelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static TLLongTermMemoryModule newModule(Path base) throws Exception {
        TLLongTermMemoryModule m = new TLLongTermMemoryModule("testMemoryRetry");
        Field f = TLLongTermMemoryModule.class.getDeclaredField("storagePath");
        f.setAccessible(true);
        f.set(m, base.toString());
        m.init();
        return m;
    }

    static int lineCount(Path p) throws Exception {
        return (int) Files.readAllLines(p, StandardCharsets.UTF_8).stream()
                .filter(l -> !l.trim().isEmpty()).count();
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
