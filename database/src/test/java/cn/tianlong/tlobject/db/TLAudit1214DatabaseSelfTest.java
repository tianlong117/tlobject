package cn.tianlong.tlobject.db;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLParamString;
import cn.tianlong.tlobject.cache.TLBaseCache;
import cn.tianlong.tlobject.modules.LogLevel;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static cn.tianlong.tlobject.base.TLParamString.*;

/**
 * 消息对象分析1214 数据库修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：null 条件语义、无 SQL 查询/删除的 LinkedHashMap 参数重复绑定回归、
 * HashMap 参数不再静默丢 WHERE、query/find/delete/insert 的 Map 兼容、
 * 缓存 key 防碰撞、缓存结果防御性复制、setTableParams 合并。
 * SQLite 集成用例在驱动存在时运行，否则打印 SKIP。
 */
public class TLAudit1214DatabaseSelfTest implements TLParamString {
    private static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        testSqlConditionNullSemantics();
        testCacheKeyCollision();
        testDeepCopyCacheValue();
        testSetTableParamsMerge();
        testSqliteIntegration();
        System.out.println("\n==== TLAudit1214DatabaseSelfTest: passed=" + passed + ", failed=" + failed + " ====");
        if (failed > 0)
            System.exit(1);
    }

    static ProbeTable newProbe(String name) {
        ProbeTable t = new ProbeTable(name);
        t.setDbtable(name);
        return t;
    }

    static void testSqlConditionNullSemantics() {
        TLDBSqlCondition cond = new TLDBSqlCondition();
        cond.add("name", null, "=", "and");
        cond.add("deleted", null, "!=", null);
        String sql = cond.getSqlCondition().replaceAll("\\s+", " ").trim();
        LinkedHashMap<String, Object> params = cond.getSqlParam();
        check("null 等值生成 is null", sql.contains("name is null"));
        check("null 不等值生成 is not null", sql.contains("deleted is not null"));
        check("null 条件无占位符无参数", !sql.contains("?") && params == null);

        TLDBSqlCondition mixed = new TLDBSqlCondition();
        mixed.add("name", "a", "=", "and");
        mixed.add("age", null, "=", "and");
        mixed.add("score", 5, ">", null);
        String mSql = mixed.getSqlCondition();
        int qm = 0;
        for (int i = 0; i < mSql.length(); i++)
            if (mSql.charAt(i) == '?') qm++;
        LinkedHashMap<String, Object> mParams = mixed.getSqlParam();
        check("混合 null 条件占位符/参数数一致", qm == 2 && mParams != null && mParams.size() == 2);
        check("混合 null 条件 SQL 含 age is null", mSql.replaceAll("\\s+", " ").contains("age is null"));
        check("混合 null 参数顺序保持", mParams != null
                && "a".equals(new ArrayList<>(mParams.values()).get(0))
                && Integer.valueOf(5).equals(new ArrayList<>(mParams.values()).get(1)));

        TLDBSqlCondition likeNull = new TLDBSqlCondition();
        likeNull.add("name", null, DB_P_EXP_LIKE, "and");
        likeNull.add("id", 1, "=", null);
        String lSql = likeNull.getSqlCondition();
        LinkedHashMap<String, Object> lParams = likeNull.getSqlParam();
        check("like null 恒假且无占位符", lSql.contains("1=0") && !lSql.contains("like ?"));
        check("like null 后续条件参数仍匹配", lParams != null && lParams.size() == 1);

        TLDBSqlCondition inNull = new TLDBSqlCondition();
        inNull.add("id", null, DB_P_EXP_IN, null);
        check("in null 匹配不到任何行", inNull.getSqlCondition().contains("1=0")
                && inNull.getSqlParam() == null);
    }

    static void testCacheKeyCollision() {
        String sql = "select * from users where name = ?";
        LinkedHashMap<String, Object> p1 = new LinkedHashMap<>();
        p1.put("name", "ab");
        LinkedHashMap<String, Object> p2 = new LinkedHashMap<>();
        p2.put("nam", "eab");
        String k1 = TLDatabase.makeCacheKey(sql, p1, "MAPLIST|users|db");
        String k2 = TLDatabase.makeCacheKey(sql, p1, "MAPLIST|users|db");
        String k3 = TLDatabase.makeCacheKey(sql, p2, "MAPLIST|users|db");
        check("缓存 key 稳定", k1.equals(k2));
        check("键值边界不再碰撞", !k1.equals(k3));
        check("缓存 key 为 64 位 SHA-256", k1.length() == 64 && k1.matches("[0-9a-f]{64}"));

        String kCtx = TLDatabase.makeCacheKey(sql, p1, "MAP|users|db");
        check("缓存 key 区分结果类型/上下文", !k1.equals(kCtx));
        LinkedHashMap<String, Object> pInt = new LinkedHashMap<>();
        pInt.put("name", 1);
        LinkedHashMap<String, Object> pStr = new LinkedHashMap<>();
        pStr.put("name", "1");
        check("缓存 key 区分值类型",
                !TLDatabase.makeCacheKey(sql, pInt, null).equals(
                        TLDatabase.makeCacheKey(sql, pStr, null)));

        LinkedHashMap<String, Object> pList = new LinkedHashMap<>();
        List<Object> l1 = new ArrayList<>();
        l1.add(1);
        l1.add(2);
        List<Object> l2 = new ArrayList<>();
        l2.add(12);
        pList.put("ids", l1);
        LinkedHashMap<String, Object> pList2 = new LinkedHashMap<>();
        pList2.put("ids", l2);
        check("缓存 key 区分列表元素边界",
                !TLDatabase.makeCacheKey(sql, pList, null).equals(
                        TLDatabase.makeCacheKey(sql, pList2, null)));
    }

    @SuppressWarnings("unchecked")
    static void testDeepCopyCacheValue() {
        HashMap<String, Object> src = new HashMap<>();
        ArrayList<Object> rows = new ArrayList<>();
        LinkedHashMap<String, Object> row = new LinkedHashMap<>();
        row.put("v", 1);
        rows.add(row);
        src.put("rows", rows);
        Object copiedObj = TLBaseDataUnit.deepCopyCacheValue(src);
        HashMap<String, Object> copied = (HashMap<String, Object>) copiedObj;
        List<Object> copiedRows = (List<Object>) copied.get("rows");
        Map<String, Object> copiedRow = (Map<String, Object>) copiedRows.get(0);
        check("缓存深拷贝生成新容器",
                copied != src && copiedRows != rows && copiedRow != row
                        && Integer.valueOf(1).equals(copiedRow.get("v")));
        row.put("v", 2);
        rows.clear();
        check("修改原对象不影响副本",
                Integer.valueOf(1).equals(copiedRow.get("v")) && copiedRows.size() == 1);

        List<Object> cyc = new ArrayList<>();
        cyc.add(cyc);
        Object cycCopy = TLBaseDataUnit.deepCopyCacheValue(cyc);
        check("缓存深拷贝处理自引用不溢出",
                cycCopy instanceof List && ((List<?>) cycCopy).get(0) == cycCopy);
    }

    static void testSetTableParamsMerge() {
        ProbeTable t = newProbe("t_old");
        HashMap<String, String> init = new HashMap<>();
        init.put("database", "db");
        init.put("dbserver", "srv");
        init.put("dbtable", "t_old");
        t.seedParams(init);
        HashMap<String, Object> incoming = new HashMap<>();
        incoming.put("dbtable", "t_new");
        incoming.put("extra", Integer.valueOf(123));
        t.setTableParams(null, new TLMsg().setParam("params", incoming));
        HashMap<String, String> after = t.peekParams();
        check("setTableParams 合并保留 database/dbserver",
                "db".equals(after.get("database")) && "srv".equals(after.get("dbserver")));
        check("setTableParams 更新 dbtable 并转字符串",
                "t_new".equals(after.get("dbtable")) && "123".equals(after.get("extra"))
                        && "t_new".equals(t.getTableName()));
        t.setTableParams(null, new TLMsg().setParam("params", "not-a-map"));
        check("setTableParams 非 Map 不破坏已有参数",
                "db".equals(t.peekParams().get("database")));
    }

    // ==================== SQLite 集成用例 ====================
    static void testSqliteIntegration() {
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (Throwable t) {
            System.out.println("[SKIP] org.sqlite.JDBC not found, skip SQLite integration cases");
            return;
        }
        try (Fixture fx = new Fixture()) {
            // 1) 无 SQL + LinkedHashMap 参数（昨日回归：pN 与原参数重复绑定 2N 个参数）
            LinkedHashMap<String, Object> lp = new LinkedHashMap<>();
            lp.put("name", "a");
            TLMsg q1 = fx.queryMsg().setParam(DB_P_PARAMS, lp);
            TLMsg r1 = fx.table.doQueryObj(q1);
            List<?> list1 = resultList(r1);
            check("无 SQL + LinkedHashMap 查询恢复且只命中过滤行",
                    list1 != null && list1.size() == 1
                            && "a".equals(((Map<?, ?>) list1.get(0)).get("name")));

            // 2) 无 SQL + HashMap 参数：不能静默丢 WHERE 返回全表
            HashMap<String, Object> hp = new HashMap<>();
            hp.put("name", "a");
            TLMsg r2 = fx.table.doQueryObj(fx.queryMsg().setParam(DB_P_PARAMS, hp));
            List<?> list2 = resultList(r2);
            check("无 SQL + HashMap 查询过滤生效（不再返回全表）",
                    list2 != null && list2.size() == 1
                            && "a".equals(((Map<?, ?>) list2.get(0)).get("name")));

            // 3) 显式 SQL + LinkedHashMap / HashMap
            TLMsg r3 = fx.table.doQuerySql(fx.queryMsg()
                    .setParam(DB_P_SQL, "select * from [table] where name = ?")
                    .setParam(DB_P_PARAMS, lp));
            List<?> list3 = resultList(r3);
            check("显式 SQL + LinkedHashMap 查询正常", list3 != null && list3.size() == 1);
            TLMsg r4 = fx.table.doQuerySql(fx.queryMsg()
                    .setParam(DB_P_SQL, "select * from [table] where name = ?")
                    .setParam(DB_P_PARAMS, hp));
            List<?> list4 = resultList(r4);
            check("显式 SQL + HashMap 查询正常", list4 != null && list4.size() == 1);

            // 4) 非 Map 参数明确失败，不静默执行
            TLMsg rBad = fx.table.doQuerySql(fx.queryMsg()
                    .setParam(DB_P_SQL, "select * from [table] where name = ?")
                    .setParam(DB_P_PARAMS, "bad"));
            check("非 Map 参数返回失败", rBad != null && !rBad.parseBoolean(RESULT, true));

            // 5) 条件 null 值：name is null 可正常查询
            fx.exec("insert into users(name,age) values(null, 30)");
            TLDBSqlCondition condNull = new TLDBSqlCondition();
            condNull.add("name", null, "=", null);
            TLMsg r5 = fx.table.doQueryObj(fx.queryMsg()
                    .setParam(DB_P_SQLCONDITION, condNull));
            List<?> list5 = resultList(r5);
            check("条件 null 查询生成 is null 且成功",
                    list5 != null && list5.size() == 1
                            && ((Map<?, ?>) list5.get(0)).get("name") == null);

            // 6) 混合 null 条件：非 null 部分正常绑定
            fx.exec("insert into users(name,age) values('c', null)");
            TLDBSqlCondition mixed = new TLDBSqlCondition();
            mixed.add("name", "c", "=", "and");
            mixed.add("age", null, "=", null);
            TLMsg r6 = fx.table.doQueryObj(fx.queryMsg()
                    .setParam(DB_P_SQLCONDITION, mixed));
            List<?> list6 = resultList(r6);
            check("混合 null 条件查询成功",
                    list6 != null && list6.size() == 1
                            && "c".equals(((Map<?, ?>) list6.get(0)).get("name")));

            // 7) update 条件 null 值
            TLDBSqlCondition updCond = new TLDBSqlCondition();
            updCond.add("name", null, "=", null);
            LinkedHashMap<String, Object> updParams = new LinkedHashMap<>();
            updParams.put("age", 31);
            TLMsg r7 = fx.table.doUpdate(fx.queryMsg().setAction(DB_UPDATE)
                    .setParam(DB_P_SQLCONDITION, updCond)
                    .setParam(DB_P_PARAMS, updParams));
            Map<?, ?> rowNull = fx.one("select age from users where name is null");
            check("update null 条件成功并命中",
                    r7 != null && r7.parseBoolean(RESULT, true)
                            && rowNull != null && Integer.valueOf(31).equals(rowNull.get("age")));

            // 8) find 兼容 HashMap
            TLMsg rFind = fx.table.doFind(fx.queryMsg().setAction(DB_FIND)
                    .setParam(DB_P_PARAMS, hp));
            List<?> listFind = resultList(rFind);
            check("find 兼容 HashMap 参数", listFind != null && listFind.size() == 1);

            // 9) delete 兼容 HashMap（此前静默返回 0 行）与 LinkedHashMap
            HashMap<String, Object> delH = new HashMap<>();
            delH.put("name", "b");
            TLMsg rDelH = fx.table.doDelete(fx.queryMsg().setAction(DB_DELETE)
                    .setParam(DB_P_PARAMS, delH));
            check("delete HashMap 参数实际删除",
                    rDelH != null && rDelH.getIntParam(DB_R_RESULT, 0) == 1
                            && fx.one("select count(*) as c from users where name='b'")
                            .get("c").equals(0));
            LinkedHashMap<String, Object> delL = new LinkedHashMap<>();
            delL.put("name", "c");
            TLMsg rDelL = fx.table.doDelete(fx.queryMsg().setAction(DB_DELETE)
                    .setParam(DB_P_PARAMS, delL));
            check("delete LinkedHashMap 参数实际删除（不重复绑定）",
                    rDelL != null && rDelL.getIntParam(DB_R_RESULT, 0) == 1
                            && fx.one("select count(*) as c from users where name='c'")
                            .get("c").equals(0));

            // 10) insert 兼容 HashMap / List<HashMap>
            HashMap<String, Object> ins = new HashMap<>();
            ins.put("id", 10);
            ins.put("name", "h");
            ins.put("age", 20);
            TLMsg rIns = fx.table.doInsert(fx.queryMsg().setAction(DB_INSERT)
                    .setParam(DB_P_PARAMS, ins));
            check("insert HashMap 成功", rIns != null && rIns.getIntParam(DB_R_RESULT, 0) == 1
                    && fx.one("select name from users where id=10").get("name").equals("h"));
            List<Map<String, Object>> batch = new ArrayList<>();
            LinkedHashMap<String, Object> row11 = new LinkedHashMap<>();
            row11.put("id", 11);
            row11.put("name", "i");
            row11.put("age", 21);
            LinkedHashMap<String, Object> row12 = new LinkedHashMap<>();
            row12.put("id", 12);
            row12.put("name", "j");
            row12.put("age", 22);
            batch.add(row11);
            batch.add(row12);
            TLMsg rBatch = fx.table.doInsert(fx.queryMsg().setAction(DB_INSERT)
                    .setParam(DB_P_PARAMS, batch));
            check("insert List<Map> 成功", rBatch != null && rBatch.getIntParam(DB_R_RESULT, 0) == 2
                    && fx.one("select count(*) as c from users where id in (11,12)")
                    .get("c").equals(2));
            // 单行 HashMap 组成的 List：键顺序自洽，同样兼容
            List<Map<String, Object>> hashRow = new ArrayList<>();
            HashMap<String, Object> row13 = new HashMap<>();
            row13.put("id", 13);
            row13.put("name", "k");
            row13.put("age", 23);
            hashRow.add(row13);
            TLMsg rHashRow = fx.table.doInsert(fx.queryMsg().setAction(DB_INSERT)
                    .setParam(DB_P_PARAMS, hashRow));
            check("insert List<HashMap> 单行成功",
                    rHashRow != null && rHashRow.getIntParam(DB_R_RESULT, 0) == 1
                            && fx.one("select name from users where id=13").get("name").equals("k"));

            // 11) 查询缓存命中返回独立副本：修改调用方拿到的结果不会污染缓存
            FakeCache fakeCache = new FakeCache("fakeCache");
            fx.table.enableCache(fakeCache);
            LinkedHashMap<String, Object> cacheParams = new LinkedHashMap<>();
            cacheParams.put("name", "a");
            TLMsg rc1 = fx.table.doQueryObj(fx.queryMsg()
                    .setParam(DB_P_CACHENAME, "qc").setParam(DB_P_PARAMS, cacheParams));
            List<?> cachedRows1 = resultList(rc1);
            boolean mutated = cachedRows1 instanceof java.util.List;
            if (cachedRows1 instanceof java.util.List)
                ((List<?>) cachedRows1).clear();
            TLMsg rc2 = fx.table.doQueryObj(fx.queryMsg()
                    .setParam(DB_P_CACHENAME, "qc").setParam(DB_P_PARAMS, cacheParams));
            List<?> cachedRows2 = resultList(rc2);
            check("查询缓存返回独立副本（修改第一次结果不影响缓存）",
                    mutated && cachedRows2 != null && cachedRows2.size() == 1);
        } catch (Throwable t) {
            t.printStackTrace();
            check("SQLite 集成用例执行异常: " + t, false);
        }
    }

    @SuppressWarnings("unchecked")
    static List<?> resultList(TLMsg ret) {
        if (ret == null)
            return null;
        if (ret.getParam(RESULT) != null && !ret.parseBoolean(RESULT, true))
            return null;
        Object r = ret.getParam(DB_R_RESULT);
        return r instanceof List ? (List<?>) r : null;
    }

    // ==================== 测试夹具 ====================
    static class Fixture implements AutoCloseable {
        final Connection conn;
        final ProbeTable table;

        Fixture() throws Exception {
            conn = DriverManager.getConnection("jdbc:sqlite::memory:");
            try (Statement st = conn.createStatement()) {
                st.execute("create table users(id integer primary key autoincrement, name text, age integer)");
                st.execute("insert into users(name,age) values('a',1)");
                st.execute("insert into users(name,age) values('b',2)");
            }
            table = newProbe("users");
        }

        TLMsg queryMsg() {
            return new TLMsg().setAction(DB_QUERY)
                    .setParam(DB_P_RESULTTYPE, TLDatabase.RESULT_TYPE.MAPLIST)
                    .setParam(DB_P_CONNECTION, conn)
                    .setParam(DB_P_IFCLOSECONNECTION, false);
        }

        void exec(String sql) throws Exception {
            try (Statement st = conn.createStatement()) {
                st.execute(sql);
            }
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> one(String sql) throws Exception {
            try (Statement st = conn.createStatement();
                 java.sql.ResultSet rs = st.executeQuery(sql)) {
                if (!rs.next())
                    return null;
                Map<String, Object> row = new LinkedHashMap<>();
                int cols = rs.getMetaData().getColumnCount();
                for (int i = 1; i <= cols; i++)
                    row.put(rs.getMetaData().getColumnLabel(i), rs.getObject(i));
                return row;
            }
        }

        @Override
        public void close() throws Exception {
            conn.close();
        }
    }

    static class FakeCache extends TLBaseCache {
        final Map<String, Object> store = new HashMap<>();

        FakeCache(String name) {
            super(name);
        }

        @Override
        public Object getCache(String cacheName, String cacheKey, String valueType) {
            Object v = store.get(cacheName + ":" + cacheKey);
            return v == null ? this : v;
        }

        @Override
        public boolean writeCache(String cacheName, String cacheKey, Object cacheValue,
                                  int exptime, String valueType) {
            store.put(cacheName + ":" + cacheKey, cacheValue);
            return true;
        }

        @Override
        public boolean deleteCache(String cacheName, String cacheKey, String valueType) {
            store.remove(cacheName + ":" + cacheKey);
            return true;
        }
    }

    static class ProbeTable extends TLTable {
        ProbeTable(String name) {
            super(name);
        }

        void setDbtable(String t) {
            this.dbtable = t;
        }

        TLMsg doQueryObj(TLMsg msg) {
            return query((Object) this, msg);
        }

        TLMsg doQuerySql(TLMsg msg) {
            return query(msg);
        }

        TLMsg doFind(TLMsg msg) {
            return find(null, msg);
        }

        TLMsg doDelete(TLMsg msg) {
            return delete(null, msg);
        }

        TLMsg doInsert(TLMsg msg) {
            return insert(null, msg);
        }

        TLMsg doUpdate(TLMsg msg) {
            return update(null, msg);
        }

        void seedParams(HashMap<String, String> p) {
            this.params = p;
        }

        HashMap<String, String> peekParams() {
            return this.params;
        }

        void enableCache(TLBaseCache cache) {
            this.cacheModule = cache;
            this.ifCache = true;
        }

        @Override
        public void putLog(String content, LogLevel level) { }

        @Override
        public void putLog(String content, LogLevel level, String tag) { }

        @Override
        public void putLog(Exception e, LogLevel level, String tag) { }

        @Override
        public void putLog(TLMsg msg, LogLevel level, String tag) { }

        @Override
        public void putLog(String content, LogLevel level, String tag, Boolean ifWait,
                           String threadPool, String module) { }
    }

    static void check(String desc, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("[PASS] " + desc);
        } else {
            failed++;
            System.out.println("[FAIL] " + desc);
        }
    }
}
