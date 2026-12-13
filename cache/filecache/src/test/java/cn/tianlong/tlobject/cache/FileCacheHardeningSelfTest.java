package cn.tianlong.tlobject.cache;

import com.google.gson.GsonBuilder;

import java.io.File;
import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static cn.tianlong.tlobject.cache.TLParamString.CACHE_P_EXPTTIME;

/**
 * cache/filecache 分析1213 修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：takeExptime int 溢出、key 编码（% 碰撞/超长）、未配置缓存名写入一致性、
 * 内存缓存 LRU 与过期队列清理。
 * 失败退出码 1。
 */
public class FileCacheHardeningSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        testExptimeOverflow();
        testCacheKeyEncoding();
        testFileCacheConfiguredOnly();
        testMemoryCacheLru();
        testMemoryCacheExpiryDeque();
        System.out.println("[FileCacheHardeningSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    // ---------- #3 过期时间 long 运算 ----------
    static void testExptimeOverflow() {
        TLFileCache cache = new TLFileCache("fileCacheOverflowTest");
        long exp = cache.takeExptime("any", 40000);   // 约 27.8 天
        check("1 takeExptime 40000 分钟不溢出（在未来）", exp > System.currentTimeMillis());
    }

    // ---------- #9 key 编码 ----------
    static void testCacheKeyEncoding() {
        TLFileCache cache = new TLFileCache("fileCacheKeyTest");
        String slash = cache.checkCacheKey("a/b");
        String literal = cache.checkCacheKey("a%2Fb");
        check("2 '/' 与字面量 %2F 不再撞同一文件", !slash.equals(literal));

        StringBuilder longKey = new StringBuilder();
        for (int i = 0; i < 500; i++) longKey.append('k');
        String encoded = cache.checkCacheKey(longKey.toString());
        check("3 超长 key 用哈希缩短（h_+64）", encoded.startsWith("h_") && encoded.length() == 66);
        check("4 超长 key 仍可区分", !encoded.equals(cache.checkCacheKey(longKey + "x")));
    }

    // ---------- #8 未配置缓存名写入与读取同口径 ----------
    static void testFileCacheConfiguredOnly() {
        File dir = new File(System.getProperty("java.io.tmpdir"), "tlfilecache" + System.nanoTime());
        dir.mkdirs();
        TestFileCache cache = new TestFileCache("fileCacheWriteTest");
        cache.setup(dir);
        cache.cacheTables.put("ok", new HashMap<>());

        check("5 未配置缓存名 + 显式 exptime 写入失败",
                !cache.writeCache("nope", "k1", "v1", 60, null));
        check("6 已配置缓存名可写", cache.writeCache("ok", "k2", "v2", 60, null));
        Object value = cache.getCache("ok", "k2", null);
        check("7 写后可读回", "v2".equals(value));
    }

    // ---------- #7 内存缓存 LRU ----------
    static void testMemoryCacheLru() {
        TLMemoryCache cache = new TLMemoryCache("memoryCacheLruTest");
        cache.maxSize = 2;
        cache.writeCache("c", "a", "A", 0, null);
        cache.writeCache("c", "b", "B", 0, null);
        check("8 读取 a（应提到队尾）", "A".equals(cache.getCache("c", "a", null)));
        cache.writeCache("c", "c", "C", 0, null);      // 超上限：应淘汰 b（最久未用）
        check("9 LRU 淘汰最久未用的 b", !cache.isCacheValue(cache.getCache("c", "b", null)));
        check("10 最近使用的 a 保留", "A".equals(cache.getCache("c", "a", null)));
        check("11 新写入的 c 保留", "C".equals(cache.getCache("c", "c", null)));
    }

    // ---------- #7 读路径过期要清顺序队列 ----------
    static void testMemoryCacheExpiryDeque() throws Exception {
        TLMemoryCache cache = new TLMemoryCache("memoryCacheExpiryTest");
        cache.writeCache("c", "d", "D", 60, null);
        ConcurrentHashMap<String, Object> data = cache.cacheDatas.get("c").get("d");
        data.put(CACHE_P_EXPTTIME, System.currentTimeMillis() - 1);   // 人为置为已过期

        java.lang.reflect.Field orderField = TLMemoryCache.class.getDeclaredField("cacheKeysOrder");
        orderField.setAccessible(true);
        @SuppressWarnings("unchecked")
        ConcurrentHashMap<String, java.util.concurrent.ConcurrentLinkedDeque<String>> order =
                (ConcurrentHashMap<String, java.util.concurrent.ConcurrentLinkedDeque<String>>) orderField.get(cache);
        check("12 过期条目读不到", !cache.isCacheValue(cache.getCache("c", "d", null)));
        check("13 过期条目从顺序队列移除",
                order.get("c") == null || !order.get("c").contains("d"));
    }

    /** 绕过工厂/锁池：测试只验证缓存逻辑本身 */
    static class TestFileCache extends TLFileCache {
        private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

        TestFileCache(String name) { super(name); }

        @Override protected ReentrantReadWriteLock getLock(String lockIndex) { return lock; }
        @Override protected void reBackLock() { }

        void setup(File dir) {
            cachePath = dir.getAbsolutePath();
            writeGson = new GsonBuilder().setDateFormat("yyyy-MM-dd HH:mm:ss").serializeNulls().create();
            cacheTables = new ConcurrentHashMap<>();
        }
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
