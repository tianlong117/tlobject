package cn.tianlong.tlobject.db;

import cn.tianlong.tlobject.base.TLParamString;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * database 模块加固回归自测（runnable main，无 JUnit——仓库惯例）。
 *
 * <p>覆盖 2026-12-13「消息对象db模块分析1213」核实后的纯逻辑修复（需要真实数据库连接的
 * 用例在仓库内无驱动，列为代码审查覆盖）：
 * #2 条件参数按占位符顺序绑定（同列多条件不再互相覆盖）、#13 in/not in 空集合语义、
 * #14 stringToDBValue 支持 Double/Boolean、LIKE 值包装。</p>
 *
 * <p>失败以退出码 1 结束。</p>
 */
public class TLDatabaseHardeningSelfTest implements TLParamString {
    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        testDuplicateColumnParams();
        testInEmptySemantics();
        testInParams();
        testLikeValue();
        testStringToDBValueDoubleBoolean();

        System.out.println("\n==== TLDatabaseHardeningSelfTest: passed=" + passed + ", failed=" + failed + " ====");
        if (failed > 0)
            System.exit(1);
    }

    /** #2：同列出现在两个条件里时，参数不能被按列名去重丢弃。 */
    private static void testDuplicateColumnParams() {
        TLDBSqlCondition cond = new TLDBSqlCondition();
        cond.add("age", 10, " > ", " and ");
        cond.add("age", 20, " < ", null);
        String sql = cond.getSqlCondition().replaceAll("\\s+", " ");
        LinkedHashMap<String, Object> params = cond.getSqlParam();
        check("同列两条件 SQL 有两个占位符",
                sql.contains("age > ?") && sql.contains("age < ?"));
        check("同列两条件参数不丢失",
                params != null && params.size() == 2);
        if (params != null && params.size() == 2) {
            List<Object> values = new ArrayList<>(params.values());
            check("参数顺序与占位符一致",
                    Integer.valueOf(10).equals(values.get(0)) && Integer.valueOf(20).equals(values.get(1)));
        } else {
            check("参数顺序与占位符一致", false);
        }
    }

    /** #13：in 空集合匹配不到任何行；not in 空集合匹配全部。 */
    private static void testInEmptySemantics() {
        TLDBSqlCondition in = new TLDBSqlCondition();
        in.add("id", new ArrayList<>(), DB_P_EXP_IN, null);
        String inSql = in.getSqlCondition();
        check("in 空集合 = 1=0", inSql.contains("1=0"));
        check("in 空集合无参数", in.getSqlParam() == null);

        TLDBSqlCondition notIn = new TLDBSqlCondition();
        notIn.add("id", new ArrayList<>(), DB_P_EXP_NOTIN, null);
        String notInSql = notIn.getSqlCondition();
        check("not in 空集合 = 1=1", notInSql.contains("1=1"));
        check("not in 空集合无参数", notIn.getSqlParam() == null);
    }

    /** #2 延伸：in 非空集合占位符数与参数数一致。 */
    private static void testInParams() {
        List<Integer> ids = new ArrayList<>();
        ids.add(1);
        ids.add(2);
        TLDBSqlCondition cond = new TLDBSqlCondition();
        cond.add("id", ids, DB_P_EXP_IN, null);
        String sql = cond.getSqlCondition();
        int questionMarks = 0;
        for (int i = 0; i < sql.length(); i++)
            if (sql.charAt(i) == '?') questionMarks++;
        LinkedHashMap<String, Object> params = cond.getSqlParam();
        check("in 非空占位符与参数数一致",
                questionMarks == 2 && params != null && params.size() == 2);
    }

    /** LIKE 的 % 放在参数值里（SQL 只有单个 ?）。 */
    private static void testLikeValue() {
        TLDBSqlCondition cond = new TLDBSqlCondition();
        cond.add("name", "x", DB_P_EXP_LIKE, null);
        String sql = cond.getSqlCondition();
        LinkedHashMap<String, Object> params = cond.getSqlParam();
        check("LIKE SQL 单占位符", sql.contains("like ?") && !sql.contains("\"%\""));
        check("LIKE 值两侧带 %",
                params != null && params.size() == 1
                        && "%x%".equals(new ArrayList<>(params.values()).get(0)));
    }

    /** #14：Double/Boolean 类型能正确往返（此前读回字符串）。 */
    private static void testStringToDBValueDoubleBoolean() {
        Object d = TLDBUtils.stringToDBValue("Double", "3.14");
        check("Double 反序列化", d instanceof Double && Double.valueOf(3.14).equals(d));
        Object b = TLDBUtils.stringToDBValue("Boolean", "true");
        check("Boolean 反序列化", Boolean.TRUE.equals(b));
        Object s = TLDBUtils.stringToDBValue("String", "abc");
        check("String 不变", "abc".equals(s));
        Object i = TLDBUtils.stringToDBValue("Integer", "42");
        check("Integer 仍正常", Integer.valueOf(42).equals(i));
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("[PASS] " + name);
        } else {
            failed++;
            System.out.println("[FAIL] " + name);
        }
    }
}
