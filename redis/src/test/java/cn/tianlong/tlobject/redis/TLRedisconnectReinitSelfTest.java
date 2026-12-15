package cn.tianlong.tlobject.redis;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import redis.clients.jedis.JedisPool;

import java.util.HashMap;

/**
 * 消息对象分析1215 Redis 修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：重复 init 替换连接池时关闭旧池（对齐 HikariCP/c3p0 的"先建新池后关旧池"）。
 * 失败退出码 1。
 */
public class TLRedisconnectReinitSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        TLObjectFactory factory = new TLObjectFactory("testFactory", (String) null);
        TLRedisconnect conn = new TLRedisconnect("redisReinit1215", factory);
        HashMap<String, String> params = new HashMap<>();
        params.put("host", "127.0.0.1");
        params.put("port", "6379");
        try {
            conn.checkMsgAction(null, conn.createMsg().setAction("init").setParam("params", params));
            JedisPool first = dataSource(conn);
            check("1 首次 init 创建连接池", first != null && !first.isClosed());

            conn.checkMsgAction(null, conn.createMsg().setAction("init").setParam("params", params));
            JedisPool second = dataSource(conn);
            check("2 重复 init 替换为新池", second != null && second != first);
            check("3 旧池已关闭（不泄漏）", first.isClosed());
            check("4 新池未关闭", !second.isClosed());
        } finally {
            JedisPool current = dataSource(conn);
            if (current != null && !current.isClosed())
                current.close();
        }
        System.out.println("[TLRedisconnectReinitSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static JedisPool dataSource(TLRedisconnect conn) {
        TLMsg r = conn.checkMsgAction(null, conn.createMsg().setAction("getDataSource"));
        return r == null ? null : (JedisPool) r.getParam("dataSource");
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
