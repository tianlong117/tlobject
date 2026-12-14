package cn.tianlong.tlobject.redis;

import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.db.TLBaseConnectorInterface;
import redis.clients.jedis.Jedis;

/**
 * 消息对象分析1214-2 Redis 修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：命令抛异常时 Jedis 连接仍在 finally 归还；select 失败关闭连接；hset/hsetnx 成功路径正常关闭。
 */
public class RedisCloseOnErrorSelfTest {
    static int pass = 0, fail = 0;
    static final TLObjectFactory FACTORY = new TLObjectFactory("testFactory", (String) null);

    public static void main(String[] args) {
        testMap();
        testStringListSetZSetGeo();
        testTableBase();
        testSelectFailureCloses();
        System.out.println("[RedisCloseOnErrorSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testMap() {
        TestMap m = new TestMap();
        m.jedis = new FailingJedis("hset");
        boolean threw = false;
        try { m.hset("k", "f", "v"); } catch (RuntimeException e) { threw = true; }
        check("TLRedisMap.hset 异常时 finally 关闭连接", threw && m.jedis.closed);

        TestMap m2 = new TestMap();
        m2.jedis = new FailingJedis("hsetnx");
        threw = false;
        try { m2.hsetnx("k", "f", "v"); } catch (RuntimeException e) { threw = true; }
        check("TLRedisMap.hsetnx 异常时 finally 关闭连接", threw && m2.jedis.closed);

        TestMap m3 = new TestMap();
        m3.jedis = new FailingJedis("hget");
        threw = false;
        try { m3.hget("k", "f"); } catch (RuntimeException e) { threw = true; }
        check("TLRedisMap.hget（读连接）异常时关闭连接", threw && m3.jedis.closed);

        TestMap ok = new TestMap();
        ok.jedis = new FailingJedis("ok-hset");
        Long v = ok.hset("k", "f", "v");
        check("TLRedisMap.hset 成功路径关闭且返回结果", Long.valueOf(1L).equals(v) && ok.jedis.closed);
    }

    static void testStringListSetZSetGeo() {
        TestString s = new TestString();
        s.jedis = new FailingJedis("set");
        boolean threw = false;
        try { s.set("k", "v"); } catch (RuntimeException e) { threw = true; }
        check("TLRedisString.set 异常关闭连接", threw && s.jedis.closed);

        TestList l = new TestList();
        l.jedis = new FailingJedis("lpush");
        threw = false;
        try { l.lpush("k", "a"); } catch (RuntimeException e) { threw = true; }
        check("TLRedisList.lpush 异常关闭连接", threw && l.jedis.closed);

        TestSet set = new TestSet();
        set.jedis = new FailingJedis("sadd");
        threw = false;
        try { set.sadd("k", "a"); } catch (RuntimeException e) { threw = true; }
        check("TLRedisSet.sadd 异常关闭连接", threw && set.jedis.closed);

        TestZSet z = new TestZSet();
        z.jedis = new FailingJedis("zadd");
        threw = false;
        try { z.zadd("k", 1.0, "a"); } catch (RuntimeException e) { threw = true; }
        check("TLRedisZSet.zadd 异常关闭连接", threw && z.jedis.closed);

        TestGeo g = new TestGeo();
        g.jedis = new FailingJedis("geoadd");
        threw = false;
        try { g.geoadd("k", 1.0, 2.0, "a"); } catch (RuntimeException e) { threw = true; }
        check("TLRedisGeo.geoadd 异常关闭连接", threw && g.jedis.closed);
    }

    static void testTableBase() {
        TestMap m = new TestMap();
        m.jedis = new FailingJedis("expire");
        boolean threw = false;
        try { m.expire("k", 10); } catch (RuntimeException e) { threw = true; }
        check("TLRedisTable.expire 异常关闭连接", threw && m.jedis.closed);

        TestMap m3 = new TestMap();
        m3.jedis = new FailingJedis("del");
        threw = false;
        try { m3.del("k"); } catch (RuntimeException e) { threw = true; }
        check("TLRedisTable.del 异常关闭连接", threw && m3.jedis.closed);
    }

    static void testSelectFailureCloses() {
        SelectConnector connector = new SelectConnector();
        SelectTable table = new SelectTable();
        table.setConnector(connector);
        boolean threw = false;
        try {
            table.doGetConnection();
        } catch (RuntimeException e) {
            threw = true;
        }
        check("select 失败关闭借出的连接并抛出", threw && connector.jedis.closed);
    }

    // ==================== harness ====================
    static class FailingJedis extends Jedis {
        final String mode;
        boolean closed = false;
        FailingJedis(String mode) {
            super("127.0.0.1", 6379);
            this.mode = mode;
        }
        private RuntimeException boom() { return new RuntimeException("redis boom"); }
        @Override public Long hset(String key, String field, String value) {
            if ("hset".equals(mode)) throw boom();
            return 1L;
        }
        @Override public Long hsetnx(String key, String field, String value) {
            if ("hsetnx".equals(mode)) throw boom();
            return 1L;
        }
        @Override public String hget(String key, String field) {
            if ("hget".equals(mode)) throw boom();
            return "v";
        }
        @Override public String set(String key, String value) {
            if ("set".equals(mode)) throw boom();
            return "OK";
        }
        @Override public Long lpush(String key, String... strs) {
            if ("lpush".equals(mode)) throw boom();
            return 1L;
        }
        @Override public Long sadd(String key, String... members) {
            if ("sadd".equals(mode)) throw boom();
            return 1L;
        }
        @Override public Long zadd(String key, double score, String member) {
            if ("zadd".equals(mode)) throw boom();
            return 1L;
        }
        @Override public Long geoadd(String key, double longitude, double latitude, String member) {
            if ("geoadd".equals(mode)) throw boom();
            return 1L;
        }
        @Override public Long expire(String key, int seconds) {
            if ("expire".equals(mode)) throw boom();
            return 1L;
        }
        @Override public Long del(String key) {
            if ("del".equals(mode)) throw boom();
            return 1L;
        }
        @Override public String select(int index) {
            if ("select".equals(mode)) throw boom();
            return "OK";
        }
        @Override public void close() {
            closed = true;
        }
    }

    static class TestMap extends TLRedisMap {
        FailingJedis jedis;
        TestMap() { super("mapTest", FACTORY); }
        @Override protected Object getConnection(String connType) { return jedis; }
    }
    static class TestString extends TLRedisString {
        FailingJedis jedis;
        TestString() { super("strTest", FACTORY); }
        @Override protected Object getConnection(String connType) { return jedis; }
    }
    static class TestList extends TLRedisList {
        FailingJedis jedis;
        TestList() { super("listTest", FACTORY); }
        @Override protected Object getConnection(String connType) { return jedis; }
    }
    static class TestSet extends TLRedisSet {
        FailingJedis jedis;
        TestSet() { super("setTest", FACTORY); }
        @Override protected Object getConnection(String connType) { return jedis; }
    }
    static class TestZSet extends TLRedisZSet {
        FailingJedis jedis;
        TestZSet() { super("zsetTest", FACTORY); }
        @Override protected Object getConnection(String connType) { return jedis; }
    }
    static class TestGeo extends TLRedisGeo {
        FailingJedis jedis;
        TestGeo() { super("geoTest", FACTORY); }
        @Override protected Object getConnection(String connType) { return jedis; }
    }

    static class SelectConnector implements TLBaseConnectorInterface {
        FailingJedis jedis = new FailingJedis("select");
        @Override public Object connect() { return jedis; }
        @Override public void close(Object conn) { }
    }

    static class SelectTable extends TLRedisMap {
        SelectTable() { super("selectTable", FACTORY); }
        void setConnector(TLBaseConnectorInterface c) { this.connector = c; }
        Object doGetConnection() { return getConnection(null); }
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
