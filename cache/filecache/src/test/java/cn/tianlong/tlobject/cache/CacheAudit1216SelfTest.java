package cn.tianlong.tlobject.cache;

import cn.tianlong.tlobject.base.TLMsg;
import com.google.gson.GsonBuilder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static cn.tianlong.tlobject.base.TLParamString.RESULT;
import static cn.tianlong.tlobject.cache.TLParamString.*;

/**
 * 缓存代码Bug分析1 自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：空/null key 统一拒绝、文件删除失败返回 false、MemoryCache.addCache 并发原子建表、
 * FileCache 按 valueType 反序列化、key 控制字符编码与 UTF-8 字节文件名预算、
 * FileCache 过期读取单次锁池租约。
 */
public class CacheAudit1216SelfTest {
    static int pass = 0, fail = 0;

    public static class DemoDto {
        public int id;
        public String name;
        public List<String> tags;
    }

    static class TestFileCache extends TLFileCache {
        final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        final AtomicInteger getLockCount = new AtomicInteger();
        final AtomicInteger reBackCount = new AtomicInteger();

        TestFileCache(String name) {
            super(name);
            ifLog = false;
        }

        @Override
        protected ReentrantReadWriteLock getLock(String lockIndex) {
            getLockCount.incrementAndGet();
            return lock;
        }

        @Override
        protected void reBackLock() {
            reBackCount.incrementAndGet();
        }

        void setup(File dir) {
            cachePath = dir.getAbsolutePath();
            writeGson = new GsonBuilder().setDateFormat("yyyy-MM-dd HH:mm:ss").serializeNulls().create();
            cacheTables = new ConcurrentHashMap<>();
            cacheTables.put("ok", new HashMap<>());
            cacheTables.put("cfg", new HashMap<>());
        }

        String pathFor(String cacheName, String cacheKey) {
            String encoded = checkCacheKey(cacheName, cacheKey);
            return getCacheFileName(cacheName, encoded);
        }

        String keyFor(String cacheName, String cacheKey) {
            return checkCacheKey(cacheName, cacheKey);
        }

        TLMsg mGet(TLMsg msg) {
            return getCache(null, msg);
        }

        TLMsg mWrite(TLMsg msg) {
            return writeCache(null, msg);
        }

        TLMsg mDelete(TLMsg msg) {
            return deleteCache(null, msg);
        }
    }

    static class MessageHarness extends TLMemoryCache {
        MessageHarness() {
            super("memoryMsgAudit1216");
            ifLog = false;
        }

        TLMsg mGet(TLMsg msg) {
            return getCache(null, msg);
        }

        TLMsg mWrite(TLMsg msg) {
            return writeCache(null, msg);
        }

        TLMsg mDelete(TLMsg msg) {
            return deleteCache(null, msg);
        }
    }

    public static void main(String[] args) throws Exception {
        testKeyValidation();
        testFileDeleteFailure();
        testAddCacheAtomic();
        testValueTypeDeserialization();
        testKeyEncodingAndFileNameBudget();
        testSingleLockLease();
        System.out.println("[CacheAudit1216SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    // ---------- #1 null/空 cacheKey 统一拒绝 ----------
    static void testKeyValidation() {
        TLMemoryCache mem = new TLMemoryCache("memKeyAudit1216");
        boolean threw = false;
        Object nullGet = null, emptyGet = null;
        boolean nullWrite = true, emptyWrite = true, nullDelete = true, emptyDelete = true;
        try {
            nullGet = mem.getCache("c", null, null);
            emptyGet = mem.getCache("c", "", null);
            nullWrite = mem.writeCache("c", null, "v", 0, null);
            emptyWrite = mem.writeCache("c", "", "v", 0, null);
            nullDelete = mem.deleteCache("c", null, null);
            emptyDelete = mem.deleteCache("c", "", null);
        } catch (Throwable t) {
            threw = true;
        }
        check("1 MemoryCache null/空 key 不抛异常且 get 返回哨兵",
                !threw && nullGet == mem && emptyGet == mem);
        check("2 MemoryCache null/空 key 写入/删除返回 false",
                !nullWrite && !emptyWrite && !nullDelete && !emptyDelete);

        mem.writeCache("c", "k", "v1", 0, null);
        check("3 MemoryCache 合法 key 正常读写且不被空 key 操作影响",
                "v1".equals(mem.getCache("c", "k", null))
                        && !mem.isCacheValue(mem.getCache("c", "", null))
                        && !mem.isCacheValue(mem.getCache("c", null, null)));

        MessageHarness h = new MessageHarness();
        TLMsg rWriteMissing = h.mWrite(h.createMsg().setParam(CACHE_P_CACHENAME, "mc")
                .setParam(CACHE_P_VALUE, "v").setParam(CACHE_P_EXPTTIME, 0));
        TLMsg rGetMissing = h.mGet(h.createMsg().setParam(CACHE_P_CACHENAME, "mc"));
        TLMsg rDeleteMissing = h.mDelete(h.createMsg().setParam(CACHE_P_CACHENAME, "mc"));
        check("4 消息入口缺失 key（null）写入/删除失败、读取返回哨兵",
                !rWriteMissing.parseBoolean(RESULT, true)
                        && rGetMissing.getParam(CACHE_P_VALUE) == h
                        && !rDeleteMissing.parseBoolean(RESULT, true));

        TLMsg rWriteEmpty = h.mWrite(h.createMsg().setParam(CACHE_P_CACHENAME, "mc")
                .setParam(CACHE_P_KEY, "").setParam(CACHE_P_VALUE, "v").setParam(CACHE_P_EXPTTIME, 0));
        TLMsg rValid = h.mWrite(h.createMsg().setParam(CACHE_P_CACHENAME, "mc")
                .setParam(CACHE_P_KEY, "key").setParam(CACHE_P_VALUE, "val").setParam(CACHE_P_EXPTTIME, 0));
        TLMsg rGetValid = h.mGet(h.createMsg().setParam(CACHE_P_CACHENAME, "mc").setParam(CACHE_P_KEY, "key"));
        check("5 消息入口空串 key 拒绝，合法 key 正常",
                !rWriteEmpty.parseBoolean(RESULT, true)
                        && rValid.parseBoolean(RESULT, false)
                        && "val".equals(rGetValid.getParam(CACHE_P_VALUE)));

        File dir = tmpDir("key123");
        TestFileCache fileCache = new TestFileCache("fileKeyAudit1216");
        fileCache.setup(dir);
        boolean fileThrew = false;
        Object fNullGet = null, fEmptyGet = null;
        boolean fNullWrite = true, fEmptyWrite = true, fNullDelete = true, fEmptyDelete = true;
        try {
            fNullGet = fileCache.getCache("ok", null, null);
            fEmptyGet = fileCache.getCache("ok", "", null);
            fNullWrite = fileCache.writeCache("ok", null, "v", 0, null);
            fEmptyWrite = fileCache.writeCache("ok", "", "v", 0, null);
            fNullDelete = fileCache.deleteCache("ok", null, null);
            fEmptyDelete = fileCache.deleteCache("ok", "", null);
        } catch (Throwable t) {
            fileThrew = true;
        }
        File emptyKeyFile = new File(dir, "ok" + File.separator + "ok_.json");
        check("6 FileCache null/空 key 不抛异常且拒绝读写删除",
                !fileThrew && fNullGet == fileCache && fEmptyGet == fileCache
                        && !fNullWrite && !fEmptyWrite && !fNullDelete && !fEmptyDelete);
        check("7 FileCache null/空 key 不再落到 <cacheName>_.json", !emptyKeyFile.exists());

        TLMsg fMsgGet = fileCache.mGet(fileCache.createMsg().setParam(CACHE_P_CACHENAME, "ok")
                .setParam(CACHE_P_KEY, ""));
        TLMsg fMsgWrite = fileCache.mWrite(fileCache.createMsg().setParam(CACHE_P_CACHENAME, "ok")
                .setParam(CACHE_P_VALUE, "v").setParam(CACHE_P_EXPTTIME, 0));
        TLMsg fMsgDelete = fileCache.mDelete(fileCache.createMsg().setParam(CACHE_P_CACHENAME, "ok")
                .setParam(CACHE_P_KEY, ""));
        check("8 FileCache 消息入口空/缺失 key 统一拒绝",
                fMsgGet.getParam(CACHE_P_VALUE) == fileCache
                        && !fMsgWrite.parseBoolean(RESULT, true)
                        && !fMsgDelete.parseBoolean(RESULT, true));
    }

    // ---------- #2 FileCache 删除失败返回 false ----------
    static void testFileDeleteFailure() throws Exception {
        File dir = tmpDir("delete123");
        TestFileCache cache = new TestFileCache("fileDeleteAudit1216");
        cache.setup(dir);
        check("9 正常写入后删除返回 true 且文件不存在",
                cache.writeCache("ok", "normal", "v", 0, null)
                        && new File(cache.pathFor("ok", "normal")).exists()
                        && cache.deleteCache("ok", "normal", null)
                        && !new File(cache.pathFor("ok", "normal")).exists());

        File blockingDir = new File(cache.pathFor("ok", "dircase"));
        File child = new File(blockingDir, "child");
        boolean prepared = blockingDir.mkdirs() && child.createNewFile();
        boolean deleted = cache.deleteCache("ok", "dircase", null);
        check("10 目标路径为不可删目录时 deleteCache 返回 false 并保留文件",
                prepared && !deleted && blockingDir.exists() && child.exists());
        child.delete();
        blockingDir.delete();
    }

    // ---------- #3 MemoryCache.addCache 并发原子建表 ----------
    static void testAddCacheAtomic() throws Exception {
        TLMemoryCache cache = new TLMemoryCache("memAddAudit1216");
        int threads = 16;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger success = new AtomicInteger();
        AtomicInteger errors = new AtomicInteger();
        for (int i = 0; i < threads; i++) {
            new Thread(() -> {
                try {
                    start.await();
                    if (cache.addCache("single", "10"))
                        success.incrementAndGet();
                } catch (Throwable t) {
                    errors.incrementAndGet();
                } finally {
                    done.countDown();
                }
            }).start();
        }
        start.countDown();
        done.await(10, TimeUnit.SECONDS);
        check("11 并发 addCache 同名仅一个成功且无异常",
                success.get() == 1 && errors.get() == 0);

        check("12 重复 addCache 返回 false 且不覆盖已有配置",
                cache.addCache("cfgName", "10")
                        && !cache.addCache("cfgName", "20")
                        && "10".equals(cache.cacheTables.get("cfgName").get(CACHE_P_EXPTTIME)));

        // addCache 与 writeCache 并发：任何成功写入的数据都不能被新建 Map 覆盖
        boolean lostData = false;
        boolean errors2 = false;
        for (int round = 0; round < 30 && !lostData && !errors2; round++) {
            final String cacheName = "race" + round;
            final int writers = 4;
            final int perWriter = 40;
            CountDownLatch s2 = new CountDownLatch(1);
            CountDownLatch d2 = new CountDownLatch(writers + 1);
            AtomicInteger bad = new AtomicInteger();
            new Thread(() -> {
                try {
                    s2.await();
                    cache.addCache(cacheName, "10");
                } catch (Throwable t) {
                    bad.incrementAndGet();
                } finally {
                    d2.countDown();
                }
            }).start();
            for (int w = 0; w < writers; w++) {
                final int wid = w;
                new Thread(() -> {
                    try {
                        s2.await();
                        for (int j = 0; j < perWriter; j++) {
                            String k = "k" + wid + "_" + j;
                            if (!cache.writeCache(cacheName, k, k, 0, null))
                                bad.incrementAndGet();
                        }
                    } catch (Throwable t) {
                        bad.incrementAndGet();
                    } finally {
                        d2.countDown();
                    }
                }).start();
            }
            s2.countDown();
            if (!d2.await(15, TimeUnit.SECONDS)) {
                errors2 = true;
                break;
            }
            if (bad.get() != 0) {
                errors2 = true;
                break;
            }
            for (int w = 0; w < writers && !lostData; w++) {
                for (int j = 0; j < perWriter; j++) {
                    String k = "k" + w + "_" + j;
                    Object v = cache.getCache(cacheName, k, null);
                    if (!k.equals(v)) {
                        lostData = true;
                        break;
                    }
                }
            }
        }
        check("13 addCache 与 writeCache 并发不丢失已有缓存数据", !lostData && !errors2);
    }

    // ---------- #4 FileCache valueType 反序列化 ----------
    static void testValueTypeDeserialization() throws Exception {
        File dir = tmpDir("valueType123");
        TestFileCache cache = new TestFileCache("fileTypeAudit1216");
        cache.setup(dir);

        cache.writeCache("ok", "intKey", 42, 0, "int");
        Object intVal = cache.getCache("ok", "intKey", "int");
        check("14 Integer 写入按 int 读取保持 Integer",
                intVal instanceof Integer && ((Integer) intVal) == 42);

        cache.writeCache("ok", "longKey", 1234567890123L, 0, "long");
        Object longVal = cache.getCache("ok", "longKey", "long");
        check("15 Long 写入按 long 读取保持 Long",
                longVal instanceof Long && ((Long) longVal) == 1234567890123L);

        cache.writeCache("ok", "doubleKey", 3.5d, 0, "double");
        Object doubleVal = cache.getCache("ok", "doubleKey", "double");
        check("16 Double 写入按 double 读取保持 Double",
                doubleVal instanceof Double && ((Double) doubleVal) == 3.5d);

        cache.writeCache("ok", "charKey", 'a', 0, "char");
        Object charVal = cache.getCache("ok", "charKey", "char");
        check("17 Character 写入按 char 读取保持 Character",
                charVal instanceof Character && ((Character) charVal) == 'a');

        cache.writeCache("ok", "strKey", "hello", 0, "string");
        Object strVal = cache.getCache("ok", "strKey", "string");
        check("18 String 写入按 string 读取保持 String", "hello".equals(strVal));

        cache.writeCache("ok", "overrideKey", 7, 0, "int");
        Object overrideVal = cache.getCache("ok", "overrideKey", "long");
        check("19 显式 valueType 覆盖写入类型（int→long）",
                overrideVal instanceof Long && ((Long) overrideVal) == 7L);

        cache.writeCache("ok", "nullTypeInt", 8, 0, null);
        Object nullTypeInt = cache.getCache("ok", "nullTypeInt", null);
        check("20 未指定 valueType 时按写入类型元数据恢复 Integer",
                nullTypeInt instanceof Integer && ((Integer) nullTypeInt) == 8);

        LinkedHashMap<String, Object> map = new LinkedHashMap<>();
        map.put("n", 12);
        map.put("d", 1.5d);
        map.put("s", "x");
        ArrayList<Object> list = new ArrayList<>();
        list.add(1);
        list.add("two");
        list.add(3.5d);
        map.put("list", list);
        cache.writeCache("ok", "mapKey", map, 0, "map");
        Object mapVal = cache.getCache("ok", "mapKey", "map");
        boolean mapOk = mapVal instanceof LinkedHashMap
                && ((Map<?, ?>) mapVal).get("n") instanceof Integer
                && ((Integer) ((Map<?, ?>) mapVal).get("n")) == 12
                && ((Map<?, ?>) mapVal).get("d") instanceof Double
                && "x".equals(((Map<?, ?>) mapVal).get("s"))
                && ((Map<?, ?>) mapVal).get("list") instanceof ArrayList;
        check("21 Map 按 map 读取为 LinkedHashMap 且嵌套数字类型保持", mapOk);

        cache.writeCache("ok", "listKey", list, 0, "list");
        Object listVal = cache.getCache("ok", "listKey", "list");
        boolean listOk = listVal instanceof ArrayList
                && ((List<?>) listVal).size() == 3
                && ((List<?>) listVal).get(0) instanceof Integer
                && ((List<?>) listVal).get(2) instanceof Double;
        check("22 List 按 list 读取为 ArrayList 且元素数字类型保持", listOk);

        HashMap<String, Object> hashMap = new HashMap<>();
        hashMap.put("a", 1);
        cache.writeCache("ok", "hashKey", hashMap, 0, "hashmap");
        Object hashVal = cache.getCache("ok", "hashKey", "hashmap");
        check("23 hashmap 按 hashmap 读取为 HashMap 且值类型保持",
                hashVal instanceof HashMap
                        && ((Map<?, ?>) hashVal).get("a") instanceof Integer);

        DemoDto dto = new DemoDto();
        dto.id = 5;
        dto.name = "demo";
        dto.tags = new ArrayList<>();
        dto.tags.add("a");
        dto.tags.add("b");
        cache.writeCache("ok", "dtoKey", dto, 0, null);
        Object dtoVal = cache.getCache("ok", "dtoKey", null);
        check("24 DTO 未指定 valueType 读取恢复 DTO 类型",
                dtoVal instanceof DemoDto && ((DemoDto) dtoVal).id == 5
                        && "demo".equals(((DemoDto) dtoVal).name)
                        && ((DemoDto) dtoVal).tags != null
                        && ((DemoDto) dtoVal).tags.size() == 2);

        Object dtoVal2 = cache.getCache("ok", "dtoKey", "bean");
        check("25 DTO 按 bean 读取回退写入类元数据恢复 DTO",
                dtoVal2 instanceof DemoDto && ((DemoDto) dtoVal2).id == 5);

        Object dtoVal3 = cache.getCache("ok", "dtoKey", DemoDto.class.getName());
        check("26 valueType 支持类全限定名反序列化为 DTO",
                dtoVal3 instanceof DemoDto && "demo".equals(((DemoDto) dtoVal3).name));

        File legacyFile = new File(cache.pathFor("ok", "legacyInt"));
        legacyFile.getParentFile().mkdirs();
        Files.write(legacyFile.toPath(),
                "{\"exptime\":0,\"cacheValue\":123}".getBytes(StandardCharsets.UTF_8));
        Object legacyInt = cache.getCache("ok", "legacyInt", null);
        check("27 兼容旧版 JSON（无类型元数据）：整数恢复为 Integer",
                legacyInt instanceof Integer && ((Integer) legacyInt) == 123);

        File legacyMapFile = new File(cache.pathFor("ok", "legacyMap"));
        Files.write(legacyMapFile.toPath(),
                "{\"exptime\":0,\"cacheValue\":{\"n\":7,\"d\":2.5}}".getBytes(StandardCharsets.UTF_8));
        Object legacyMap = cache.getCache("ok", "legacyMap", null);
        check("28 兼容旧版 JSON：对象默认 LinkedHashMap、整数/小数分别还原",
                legacyMap instanceof LinkedHashMap
                        && ((Map<?, ?>) legacyMap).get("n") instanceof Integer
                        && ((Map<?, ?>) legacyMap).get("d") instanceof Double);

        // 类型不匹配不抛异常，按通用结构回退
        cache.writeCache("ok", "mismatch", dto, 0, null);
        boolean mismatchThrew = false;
        Object mismatch = null;
        try {
            mismatch = cache.getCache("ok", "mismatch", "int");
        } catch (Throwable t) {
            mismatchThrew = true;
        }
        check("29 请求类型与存储值不匹配时不抛异常并回退通用结构",
                !mismatchThrew && mismatch instanceof Map);
    }

    // ---------- #5 key 控制字符编码 / UTF-8 字节预算 ----------
    static void testKeyEncodingAndFileNameBudget() throws Exception {
        TestFileCache cache = new TestFileCache("fileKeyBudgetAudit1216");
        check("30 换行/回车/制表符/NUL 编码为 %XX",
                "a%0Ab".equals(cache.keyFor("ok", "a\nb"))
                        && "a%0Db".equals(cache.keyFor("ok", "a\rb"))
                        && "a%09b".equals(cache.keyFor("ok", "a\tb"))
                        && "a%00b".equals(cache.keyFor("ok", "a\u0000b")));
        check("31 控制字符编码与字面量 %XX 不碰撞",
                !cache.keyFor("ok", "a\nb").equals(cache.keyFor("ok", "a%0Ab"))
                        && !cache.keyFor("ok", "a\nb").equals(cache.keyFor("ok", "a%0Db")));

        String chinese50 = repeat("中", 50);   // 50 字符、150 UTF-8 字节
        String chinese30 = repeat("中", 30);   // 30 字符、90 UTF-8 字节
        String longEncoded = cache.keyFor("ok", chinese50);
        String shortEncoded = cache.keyFor("ok", chinese30);
        check("32 key 长度按 UTF-8 字节判断（50 个中文 150 字节→哈希）",
                longEncoded.startsWith("h_") && longEncoded.length() == 66);
        check("33 未超字节预算的多字节 key 不被哈希",
                !shortEncoded.startsWith("h_") && shortEncoded.equals(chinese30));

        String longCacheName = repeat("c", 190);
        String key60 = repeat("k", 60);
        String path = cache.pathFor(longCacheName, key60);
        String fileName = new File(path).getName();
        check("34 完整文件名（含 cacheName/下划线/.json）不超过 255 UTF-8 字节",
                fileName.getBytes(StandardCharsets.UTF_8).length <= 255
                        && fileName.endsWith(".json"));

        // 实际写读：控制字符 key 与 % 字面量 key 各自独立
        File dir = tmpDir("keyBudgetWrite123");
        cache.setup(dir);
        cache.writeCache("ok", "line\nbreak", "v1", 0, null);
        cache.writeCache("ok", "line%0Abreak", "v2", 0, null);
        String p1 = cache.pathFor("ok", "line\nbreak");
        check("35 控制字符 key 写读正常且不与字面量 % 碰撞",
                "v1".equals(cache.getCache("ok", "line\nbreak", null))
                        && "v2".equals(cache.getCache("ok", "line%0Abreak", null))
                        && !p1.contains("\n") && p1.contains("%0A"));
    }

    // ---------- #6 FileCache 过期读取单次锁池租约 ----------
    static void testSingleLockLease() throws Exception {
        File dir = tmpDir("lockLease123");
        TestFileCache cache = new TestFileCache("fileLockLeaseAudit1216");
        cache.setup(dir);

        File expiredFile = new File(cache.pathFor("ok", "expired"));
        expiredFile.getParentFile().mkdirs();
        Files.write(expiredFile.toPath(),
                "{\"exptime\":1,\"cacheValue\":\"old\"}".getBytes(StandardCharsets.UTF_8));
        cache.getLockCount.set(0);
        cache.reBackCount.set(0);
        Object v = cache.getCache("ok", "expired", null);
        check("36 过期读取返回哨兵并删除文件",
                !cache.isCacheValue(v) && !expiredFile.exists());
        check("37 过期读取路径 getLock/reBackLock 各只调用一次（不重复扣减锁池）",
                cache.getLockCount.get() == 1 && cache.reBackCount.get() == 1);

        cache.writeCache("ok", "freshKey", "freshVal", 0, null);
        cache.getLockCount.set(0);
        cache.reBackCount.set(0);
        Object fresh = cache.getCache("ok", "freshKey", null);
        check("38 正常命中路径同样一次租约",
                "freshVal".equals(fresh) && cache.getLockCount.get() == 1 && cache.reBackCount.get() == 1);

        cache.getLockCount.set(0);
        cache.reBackCount.set(0);
        Object missing = cache.getCache("ok", "missingKey", null);
        check("39 未命中路径同样一次租约",
                !cache.isCacheValue(missing) && cache.getLockCount.get() == 1 && cache.reBackCount.get() == 1);
    }

    static File tmpDir(String tag) {
        File dir = new File(System.getProperty("java.io.tmpdir"),
                "cacheAudit1216_" + tag + "_" + System.nanoTime());
        dir.mkdirs();
        return dir;
    }

    static String repeat(String s, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++)
            sb.append(s);
        return sb.toString();
    }

    static void check(String name, boolean ok) {
        if (ok) {
            pass++;
            System.out.println("[PASS] " + name);
        } else {
            fail++;
            System.out.println("[FAIL] " + name);
        }
    }
}
