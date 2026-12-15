package cn.tianlong.tlobject.db;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLParamString;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * kimi消息对象分析1215 核实修复自测（database 部分，runnable main，无 JUnit）。
 * 覆盖：TLDBServer 连接器不可用时优雅失败（不 NPE）；TLTable 事务开启失败/不支持参数类型
 * 两条早返回路径归还连接不泄漏。
 * 失败退出码 1。
 */
public class TLAuditKimi1215DbSelfTest implements TLParamString {
    private static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        testDBServerMissingConnector();
        testTLTableEarlyReturnClosesConnection();
        System.out.println("[TLAuditKimi1215DbSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static class ProbeDBServer extends TLDBServer {
        ProbeDBServer() { super("probeDbServer"); }
        void configure(HashMap<String, String> p) {
            ifLog = false;
            params = p;
        }
    }

    static class ProbeTable extends TLTable {
        ProbeTable(String name) { super(name); }
        void quiet(String table) {
            ifLog = false;
            dbtable = table;
        }
    }

    private static void testDBServerMissingConnector() {
        ProbeDBServer server = new ProbeDBServer();
        HashMap<String, String> p = new HashMap<>();
        p.put(DB_R_CONNECTOR, "noSuchConnector");
        server.configure(p);
        boolean threw = false;
        TLBaseModule started = null;
        try {
            started = server.init();
        } catch (Throwable t) {
            threw = true;
        }
        check("1 连接器不可用时 TLDBServer.init 优雅返回 null（不 NPE）", !threw && started == null);
    }

    private static Connection mockConnection(AtomicBoolean closed, boolean failAutoCommit) {
        return (Connection) Proxy.newProxyInstance(
                TLAuditKimi1215DbSelfTest.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    String n = method.getName();
                    if ("setAutoCommit".equals(n)) {
                        if (failAutoCommit) throw new SQLException("setAutoCommit failed");
                        return null;
                    }
                    if ("rollback".equals(n)) return null;
                    if ("close".equals(n)) { closed.set(true); return null; }
                    if ("isClosed".equals(n)) return closed.get();
                    Class<?> rt = method.getReturnType();
                    if (rt == boolean.class) return false;
                    if (rt == int.class) return 0;
                    if (rt == long.class) return 0L;
                    return null;
                });
    }

    private static void testTLTableEarlyReturnClosesConnection() {
        ProbeTable table = new ProbeTable("probeTable");
        table.quiet("t_probe");

        AtomicBoolean closed1 = new AtomicBoolean(false);
        Connection c1 = mockConnection(closed1, true);
        TLMsg m1 = table.createMsg()
                .setParam(DB_P_CONNECTION, c1)
                .setParam(DB_P_IFTRANSACTION, true)
                .setParam(DB_P_IFCLOSECONNECTION, true)
                .setParam(DB_P_SQL, "update [table] set x=1");
        TLMsg r1 = table.insertAndupdateAndDelete(table, m1);
        check("2 事务 setAutoCommit 失败时关闭/归还连接并返回失败",
                r1 != null && !r1.parseBoolean(RESULT, true) && closed1.get());

        AtomicBoolean closed2 = new AtomicBoolean(false);
        Connection c2 = mockConnection(closed2, false);
        TLMsg m2 = table.createMsg()
                .setParam(DB_P_CONNECTION, c2)
                .setParam(DB_P_IFTRANSACTION, false)
                .setParam(DB_P_IFCLOSECONNECTION, true)
                .setParam(DB_P_SQL, "update [table] set x=1")
                .setParam(DB_P_PARAMS, "not-a-map");
        TLMsg r2 = table.insertAndupdateAndDelete(table, m2);
        check("3 参数类型不支持时关闭/归还连接并返回失败",
                r2 != null && !r2.parseBoolean(RESULT, true) && closed2.get());
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
