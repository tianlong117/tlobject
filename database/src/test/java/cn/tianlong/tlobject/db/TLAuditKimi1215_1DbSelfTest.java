package cn.tianlong.tlobject.db;

import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.base.TLParamString;

import java.lang.reflect.Method;
import java.util.*;

/**
 * kimi消息对象分析1215-1 核实修复自测（database 部分，runnable main）。
 * 覆盖：processInParams NOT IN 空集合/基本类型数组、TLDBSqlCondition 基本类型数组 IN、
 * batchInsertList 忽略 EXECUTE_FAILED 计数。
 */
public class TLAuditKimi1215_1DbSelfTest implements TLParamString {
    static int pass = 0, fail = 0;
    static final TLObjectFactory FACTORY = new TLObjectFactory("kimi1215_1DbFactory", (String) null);

    static class BatchProbeTable extends TLTable {
        BatchProbeTable() { super("batchProbe", FACTORY); ifLog = false; }
        @Override public TLMsg putMsg(IObject toWho, TLMsg msg) {
            return createMsg().setParam(DB_R_RESULT, new int[]{-3, 1, 2});
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> invokeProcessInParams(TLDatabase db, String sql, Map<String, Object> params) throws Exception {
        Method m = TLDatabase.class.getDeclaredMethod("processInParams", String.class, Map.class);
        m.setAccessible(true);
        return (Map<String, Object>) m.invoke(db, sql, params);
    }

    public static void main(String[] args) throws Exception {
        testProcessInParams();
        testSqlConditionPrimitiveArrays();
        testBatchInsertCount();
        System.out.println("[TLAuditKimi1215_1DbSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testProcessInParams() throws Exception {
        TLDatabase db = new TLDatabase("dbProbe", FACTORY);
        Map<String, Object> notInEmpty = new LinkedHashMap<>();
        notInEmpty.put("[in]ids", new ArrayList<>());
        Map<String, Object> r1 = invokeProcessInParams(db, "select * from t where id not in [in]ids", notInEmpty);
        check("1 NOT IN 空集合替换为 1=1（语义为全部匹配）",
                r1 != null && String.valueOf(r1.get("sql")).contains("1=1"));

        Map<String, Object> inEmpty = new LinkedHashMap<>();
        inEmpty.put("[in]ids", new ArrayList<>());
        Map<String, Object> r2 = invokeProcessInParams(db, "select * from t where id in [in]ids", inEmpty);
        check("2 IN 空集合替换为 1=0", r2 != null && String.valueOf(r2.get("sql")).contains("1=0"));

        Map<String, Object> intArr = new LinkedHashMap<>();
        intArr.put("[in]ids", new int[]{1, 2, 3});
        Map<String, Object> r3 = invokeProcessInParams(db, "select * from t where id in [in]ids", intArr);
        check("3 基本类型数组 int[] 展开为 3 个占位符/参数",
                r3 != null && String.valueOf(r3.get("sql")).contains("?,?,?")
                        && ((Object[]) r3.get("params")).length == 3);

        Map<String, Object> intEmpty = new LinkedHashMap<>();
        intEmpty.put("[in]ids", new int[0]);
        Map<String, Object> r4 = invokeProcessInParams(db, "select * from t where id not in [in]ids", intEmpty);
        check("4 NOT IN int[0] 同样识别为 1=1",
                r4 != null && String.valueOf(r4.get("sql")).contains("1=1"));
    }

    static void testSqlConditionPrimitiveArrays() {
        TLDBSqlCondition cond = new TLDBSqlCondition();
        cond.add("id", new int[]{5, 6}, DB_P_EXP_IN, "");
        String sql = cond.getSqlCondition();
        LinkedHashMap<String, Object> params = cond.getSqlParam();
        check("5 TLDBSqlCondition IN 接受 int[]（2 个占位符/2 个参数）",
                sql.contains("?,") && params != null && params.size() == 2);
    }

    static void testBatchInsertCount() {
        BatchProbeTable table = new BatchProbeTable();
        List<LinkedHashMap> datas = new ArrayList<>();
        LinkedHashMap<String, Object> row = new LinkedHashMap<>();
        row.put("a", 1);
        datas.add(row);
        int ok = TLDBUtils.batchInsertList("insert into t(a) values(?)", datas, table);
        check("6 batchInsertList 不把 EXECUTE_FAILED(-3) 计为成功（3 条中成功 2 条）", ok == 2);
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
