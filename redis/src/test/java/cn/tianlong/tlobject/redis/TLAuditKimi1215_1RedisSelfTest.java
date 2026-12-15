package cn.tianlong.tlobject.redis;

import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.db.TLBaseConnectorInterface;
import redis.clients.jedis.GeoCoordinate;
import redis.clients.jedis.GeoUnit;
import redis.clients.jedis.Jedis;

import java.util.*;

import static cn.tianlong.tlobject.base.TLParamString.*;

/**
 * kimi消息对象分析1215-1 核实修复自测（redis，runnable main，无 JUnit）。
 * 覆盖：Map 消息接口不双前缀、ZSet 区间参数顺序、Set *store dstkey 前缀、varargs 不改调用方数组、
 * TTL 纯数字解析、Geo 只读不刷 TTL、连接器异常契约返回 null。
 */
public class TLAuditKimi1215_1RedisSelfTest {
    static int pass = 0, fail = 0;
    static final TLObjectFactory FACTORY = new TLObjectFactory("kimi1215_1RedisFactory", (String) null);

    static class RecordingJedis extends Jedis {
        String lastKey;
        String lastField;
        String lastMin;
        String lastMax;
        String lastDst;
        String[] lastArray;
        int expireCalls;
        RecordingJedis() { super("127.0.0.1", 6379); }
        @Override public Long hset(String key, String field, String value) { lastKey = key; lastField = field; return 1L; }
        @Override public String hmset(String key, Map<String, String> hash) { lastKey = key; return "OK"; }
        @Override public String hget(String key, String field) { lastKey = key; return "v"; }
        @Override public List<String> hmget(String key, String... fields) { lastKey = key; return Collections.emptyList(); }
        @Override public Map<String, String> hgetAll(String key) { lastKey = key; return new HashMap<>(); }
        @Override public Long hdel(String key, String... fields) { lastKey = key; return 1L; }
        @Override public Long del(String... keys) { lastArray = keys.clone(); return (long) keys.length; }
        @Override public Long del(String key) { lastKey = key; return 1L; }
        @Override public Set<String> zrangeByScore(String key, String min, String max) {
            lastKey = key; lastMin = min; lastMax = max; return Collections.emptySet();
        }
        @Override public Set<String> zrevrangeByScore(String key, String max, String min) {
            lastKey = key; lastMax = max; lastMin = min; return Collections.emptySet();
        }
        @Override public Set<String> zrevrangeByScore(String key, String max, String min, int offset, int count) {
            lastKey = key; lastMax = max; lastMin = min; return Collections.emptySet();
        }
        @Override public Long sdiffstore(String dstkey, String... keys) {
            lastDst = dstkey; lastArray = keys.clone(); return 1L;
        }
        @Override public Set<String> sdiff(String... keys) { lastArray = keys.clone(); return Collections.emptySet(); }
        @Override public Long sinterstore(String dstkey, String... keys) {
            lastDst = dstkey; lastArray = keys.clone(); return 1L;
        }
        @Override public Set<String> sinter(String... keys) { lastArray = keys.clone(); return Collections.emptySet(); }
        @Override public Long sunionstore(String dstkey, String... keys) {
            lastDst = dstkey; lastArray = keys.clone(); return 1L;
        }
        @Override public Set<String> sunion(String... keys) { lastArray = keys.clone(); return Collections.emptySet(); }
        @Override public List<String> mget(String... keys) { lastArray = keys.clone(); return Collections.emptyList(); }
        @Override public String mset(String... keysvalues) { lastArray = keysvalues.clone(); return "OK"; }
        @Override public Long msetnx(String... keysvalues) { lastArray = keysvalues.clone(); return 1L; }
        @Override public Long geoadd(String key, double longitude, double latitude, String member) { lastKey = key; return 1L; }
        @Override public Double geodist(String key, String member1, String member2, GeoUnit unit) { lastKey = key; return 0D; }
        @Override public List<GeoCoordinate> geopos(String key, String... members) { lastKey = key; return new ArrayList<>(); }
        @Override public List<String> geohash(String key, String... members) { lastKey = key; return new ArrayList<>(); }
        @Override public Long expire(String key, int seconds) { expireCalls++; return 1L; }
        @Override public void close() { }
    }

    static class ProbeMap extends TLRedisMap {
        RecordingJedis jedis = new RecordingJedis();
        ProbeMap() { super("mapProbe", FACTORY); ifLog = false; prefix = "pfx_"; }
        @Override protected Object getConnection(String connType) { return jedis; }
        int exp; String expRaw;
        void parseExpire(String raw) {
            expRaw = raw;
            params = new HashMap<>();
            params.put("expire", raw);
            initProperty();
            exp = expire;
            prefix = "pfx_";
        }
        Object callSuperGet() { return super.getConnection(null); }
        void installFailingConnector() {
            connector = new TLBaseConnectorInterface() {
                @Override public Object connect() { throw new IllegalStateException("redis down"); }
                @Override public void close(Object conn) { }
            };
        }
    }

    static class ProbeZSet extends TLRedisZSet {
        RecordingJedis jedis = new RecordingJedis();
        ProbeZSet() { super("zsetProbe", FACTORY); ifLog = false; prefix = "pfx_"; }
        @Override protected Object getConnection(String connType) { return jedis; }
    }

    static class ProbeSet extends TLRedisSet {
        RecordingJedis jedis = new RecordingJedis();
        ProbeSet() { super("setProbe", FACTORY); ifLog = false; prefix = "pfx_"; }
        @Override protected Object getConnection(String connType) { return jedis; }
    }

    static class ProbeString extends TLRedisString {
        RecordingJedis jedis = new RecordingJedis();
        ProbeString() { super("strProbe", FACTORY); ifLog = false; prefix = "pfx_"; }
        @Override protected Object getConnection(String connType) { return jedis; }
    }

    static class ProbeGeo extends TLRedisGeo {
        RecordingJedis jedis = new RecordingJedis();
        ProbeGeo() { super("geoProbe", FACTORY); ifLog = false; prefix = "pfx_"; expire = 60; }
        @Override protected Object getConnection(String connType) { return jedis; }
    }

    public static void main(String[] args) {
        testMapMessagePrefix();
        testZSetOrder();
        testSetAndStringVarargs();
        testTtlParseAndConnFail();
        testGeoReadNoExpire();
        System.out.println("[TLAuditKimi1215_1RedisSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testMapMessagePrefix() {
        ProbeMap map = new ProbeMap();
        map.insert(map, map.createMsg().setParam(REDIS_KEY, "k").setParam(REDIS_FIELD, "f").setParam(REDIS_VALUE, "v"));
        check("1 Map 消息层 set 生成的 key 只带一层前缀", "pfx_k".equals(map.jedis.lastKey));
        map.query(map, map.createMsg().setParam(REDIS_KEY, "k").setParam(REDIS_FIELD, "f"));
        check("2 Map 消息层 query key 不双前缀", "pfx_k".equals(map.jedis.lastKey));
        map.delete(map, map.createMsg().setParam(REDIS_KEY, "k").setParam(REDIS_FIELD, "f"));
        check("3 Map 消息层 delete key 不双前缀", "pfx_k".equals(map.jedis.lastKey));
        map.query(map, map.createMsg().setParam(REDIS_KEY, "k"));
        check("4 Map 消息层 hgetall key 不双前缀", "pfx_k".equals(map.jedis.lastKey));
    }

    static void testZSetOrder() {
        ProbeZSet z = new ProbeZSet();
        z.query(z, z.createMsg().setParam(REDIS_KEY, "zk")
                .setParam(REDIS_MAX, "10").setParam(REDIS_MIN, "1"));
        check("5 ZSet 消息 query 按 min=1,max=10 调用 zrangeByScore",
                "1".equals(z.jedis.lastMin) && "10".equals(z.jedis.lastMax));
        z.zrevrangeByScore("rk", "10", "1");
        check("6 zrevrangeByScore(max,min) 正确传 max=10,min=1 给 Jedis",
                "10".equals(z.jedis.lastMax) && "1".equals(z.jedis.lastMin));
        z.zrevrangeByScore("rk", "10", "1", 0, 5);
        check("7 zrevrangeByScore(max,min,offset,count) 顺序正确",
                "10".equals(z.jedis.lastMax) && "1".equals(z.jedis.lastMin));
    }

    static void testSetAndStringVarargs() {
        ProbeSet set = new ProbeSet();
        String[] src = new String[]{"a", "b"};
        set.sdiffstore("dst", src);
        check("8 sdiffstore 目标 key 加前缀且源 key 已加前缀",
                "pfx_dst".equals(set.jedis.lastDst)
                        && Arrays.equals(new String[]{"pfx_a", "pfx_b"}, set.jedis.lastArray));
        check("9 sdiffstore 不修改调用方 varargs 数组", Arrays.equals(new String[]{"a", "b"}, src));

        set.sinterstore("dst2", src);
        check("10 sinterstore dstkey 前缀正确且不改调用方数组",
                "pfx_dst2".equals(set.jedis.lastDst) && Arrays.equals(new String[]{"a", "b"}, src));
        set.sunionstore("dst3", src);
        check("11 sunionstore dstkey 前缀正确且不改调用方数组",
                "pfx_dst3".equals(set.jedis.lastDst) && Arrays.equals(new String[]{"a", "b"}, src));

        ProbeString str = new ProbeString();
        String[] keys = new String[]{"k1", "k2"};
        str.mget(keys);
        check("12 mget 不改调用方数组且传给 Jedis 为前缀 key",
                Arrays.equals(new String[]{"k1", "k2"}, keys)
                        && Arrays.equals(new String[]{"pfx_k1", "pfx_k2"}, str.jedis.lastArray));
        String[] kv = new String[]{"k1", "v1", "k2", "v2"};
        str.mset(kv);
        check("13 mset 只给 key 加前缀且不改调用方数组",
                Arrays.equals(new String[]{"k1", "v1", "k2", "v2"}, kv)
                        && Arrays.equals(new String[]{"pfx_k1", "v1", "pfx_k2", "v2"}, str.jedis.lastArray));
    }

    static void testTtlParseAndConnFail() {
        ProbeMap map = new ProbeMap();
        map.parseExpire("60");
        check("14 expire=\"60\" 纯数字按 60 秒解析（旧实现静默变成 6）", map.exp == 60);
        map.parseExpire("2m");
        check("15 expire=\"2m\" 解析为 120 秒", map.exp == 120);
        map.parseExpire("bad");
        check("16 expire 非法值回落 0 且不抛异常", map.exp == 0);

        ProbeMap fail = new ProbeMap();
        fail.installFailingConnector();
        boolean threw = false;
        Object conn = null;
        try {
            conn = fail.callSuperGet();
        } catch (Throwable t) {
            threw = true;
        }
        check("17 连接器异常时 TLRedisTable.getConnection 记录并返回 null（操作按缓存不可用降级）",
                !threw && conn == null);
    }

    static void testGeoReadNoExpire() {
        ProbeGeo geo = new ProbeGeo();
        geo.geoadd("g", 116.4, 39.9, "m1");
        check("18 geoadd 写入时设置 TTL", geo.jedis.expireCalls == 1);
        geo.geodist("g", "m1", "m2", GeoUnit.KM);
        geo.geopos("g", "m1");
        geo.geohash("g", "m1");
        check("19 Geo 只读方法不再刷新 TTL", geo.jedis.expireCalls == 1);
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
