package cn.tianlong.tlobject.cache;

import com.google.gson.GsonBuilder;

import java.io.File;
import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * kimi消息对象分析1215-1 核实修复自测（filecache/memorycache，runnable main）。
 * 覆盖：共享 cachePath 的多实例临时文件不互相覆盖、内存缓存并发写不超 maxSize。
 */
public class TLAuditKimi1215_1FileMemoryCacheSelfTest {
    static int pass = 0, fail = 0;

    static class TestFileCache extends TLFileCache {
        private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        TestFileCache(String name) { super(name); ifLog = false; }
        @Override protected ReentrantReadWriteLock getLock(String lockIndex) { return lock; }
        @Override protected void reBackLock() { }
        void setup(File dir) {
            cachePath = dir.getAbsolutePath();
            writeGson = new GsonBuilder().setDateFormat("yyyy-MM-dd HH:mm:ss").serializeNulls().create();
            cacheTables = new ConcurrentHashMap<>();
            cacheTables.put("ok", new HashMap<>());
        }
    }

    public static void main(String[] args) throws Exception {
        testSharedTmpFiles();
        testMemoryConcurrentBound();
        System.out.println("[TLAuditKimi1215_1FileMemoryCacheSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testSharedTmpFiles() throws Exception {
        File dir = new File(System.getProperty("java.io.tmpdir"), "kimi1215_1_filecache_" + System.nanoTime());
        dir.mkdirs();
        TestFileCache c1 = new TestFileCache("fc1");
        TestFileCache c2 = new TestFileCache("fc2");
        c1.setup(dir);
        c2.setup(dir);
        int threads = 8, loops = 30;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        java.util.concurrent.atomic.AtomicInteger failures = new java.util.concurrent.atomic.AtomicInteger();
        for (int t = 0; t < threads; t++) {
            final int id = t;
            new Thread(() -> {
                try {
                    start.await();
                    TestFileCache c = (id % 2 == 0) ? c1 : c2;
                    for (int i = 0; i < loops; i++) {
                        if (!c.writeCache("ok", "sameKey", "v-" + id + "-" + i, 60, null))
                            failures.incrementAndGet();
                    }
                } catch (Throwable e) {
                    failures.incrementAndGet();
                } finally {
                    done.countDown();
                }
            }).start();
        }
        start.countDown();
        done.await(15, java.util.concurrent.TimeUnit.SECONDS);
        Object v = c1.getCache("ok", "sameKey", null);
        int tmpLeft = 0;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.getName().endsWith(".tmp")) tmpLeft++;
            }
        }
        check("1 多实例并发写同一缓存不失败（临时文件互不覆盖）", failures.get() == 0);
        check("2 并发写后内容完整可读", v instanceof String && ((String) v).startsWith("v-"));
        check("3 无残留 .tmp 文件", tmpLeft == 0);
    }

    static void testMemoryConcurrentBound() throws Exception {
        TLMemoryCache cache = new TLMemoryCache("memConcurrentTest");
        cache.maxSize = 2;
        int threads = 8, loops = 50;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        java.util.concurrent.atomic.AtomicInteger errors = new java.util.concurrent.atomic.AtomicInteger();
        for (int t = 0; t < threads; t++) {
            final int id = t;
            new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < loops; i++) {
                        String k = "k" + (i % 5);
                        cache.writeCache("c", k, "v" + id, 0, null);
                        Object got = cache.getCache("c", k, null);
                        if (got != null && got != cache && !(got instanceof String)) errors.incrementAndGet();
                    }
                } catch (Throwable e) {
                    errors.incrementAndGet();
                } finally {
                    done.countDown();
                }
            }).start();
        }
        start.countDown();
        done.await(15, java.util.concurrent.TimeUnit.SECONDS);
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ConcurrentHashMap<String, Object>> map =
                cache.cacheDatas.get("c");
        check("4 并发写入无异常", errors.get() == 0);
        check("5 并发写入后容量不超过 maxSize", map == null || map.size() <= 2);
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
