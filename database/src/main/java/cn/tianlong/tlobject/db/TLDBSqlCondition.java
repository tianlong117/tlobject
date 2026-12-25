package cn.tianlong.tlobject.db;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;

import static cn.tianlong.tlobject.base.TLParamString.*;

/**
 * 创建日期：${Date}${time}
 * 描述:
 * 作者:tianlong
 */
public class TLDBSqlCondition {
    protected ArrayList<sqlCondition> ceList = new ArrayList<>();

    public TLDBSqlCondition() {

    }
    public TLDBSqlCondition add(String varName, Object value, String relation, String nextRelation) {
        sqlCondition ce = new sqlCondition( varName, value, relation,nextRelation);
        ceList.add(ce);
        return this ;
    }
    public TLDBSqlCondition add(String sql, LinkedHashMap<String, Object> sqlParams) {
        sqlCondition ce = new sqlCondition( sql,sqlParams);
        ceList.add(ce);
        return this ;
    }
    public void clear(){
        ceList.clear();
    }
    public String getSqlCondition(){
        StringBuilder csb = new StringBuilder();
        for (sqlCondition ce : ceList) {
            csb.append(ce.getSqlStr());
        }
        return csb.toString() ;
    }
    /** 取等值条件里某列的条件值（用于 update 前触发器等场景还原旧值）；找不到返回 null */
    public Object getConditionValue(String fieldName) {
        if (fieldName == null) return null;
        for (sqlCondition ce : ceList) {
            if (ce.sql != null) continue;
            String rel = ce.relation == null ? "=" : ce.relation.trim();
            if ("=".equals(rel) && fieldName.equals(ce.varName))
                return ce.value;
        }
        return null;
    }

    public  LinkedHashMap<String, Object> getSqlParam(){
        LinkedHashMap<String, Object> sqlParams = new LinkedHashMap<>();
        int idx = 0;
        for (sqlCondition ce : ceList) {
            Object value =ce.getValue() ;
            if(value ==null)
                continue;
            // 只有 IN / NOT IN 的 getValue() 才返回"多值参数表"；等值条件的 value 本身
            // 也可能是 LinkedHashMap（列值为 Map），不能按多值展开——否则 1 个占位符绑 N 个参数
            if(ce.isInCondition() && value instanceof LinkedHashMap)
            {
                // IN / NOT IN 生成的多值参数：按占位符顺序用唯一键追加。
                // 旧实现 putAll/putIfAbsent 按列名去重：同列多个条件（age>? and age<?）
                // 第二个值会被丢弃，占位符与参数个数不一致
                for (Object v : ((LinkedHashMap<String, Object>) value).values())
                    sqlParams.put("p" + (idx++), v);
            }
            else
                sqlParams.put("p" + (idx++), value);
        }
        if(!sqlParams.isEmpty())
          return sqlParams ;
        return null ;
    }

   private class sqlCondition {
        private String varName ;
        private Object value ;
        private String relation=" = " ;
        private String nextRelation ;
        private String sql ;

        public sqlCondition(String sql, LinkedHashMap<String, Object> sqlParams) {
           this.sql =sql ;
           this.value =sqlParams;
        }
        public sqlCondition(String varName, Object value, String relation, String nextRelation) {
            this.varName = varName;
            this.value = value;
            if(relation !=null)
                this.relation = relation;
            if(nextRelation!=null)
                this.nextRelation = nextRelation;
        }
        public sqlCondition(String varName, Object value) {
            this( varName,value,null,null);
        }

         public String getSqlStr(){
            if(sql !=null)
                return sql ;
            String str ;
            String rel = relation == null ? "=" : relation.trim();
            if(value == null) {
                // null 不能生成 "col = ?"：getSqlParam() 会跳过 null，占位符与参数个数对不上。
                // 等值/不等值转成 is null / is not null；in 空集合语义保留（1=0 / 1=1）；
                // 其它比较（like / > / < 等）与 null 比较恒为假，生成不匹配任何行的条件。
                if("=".equals(rel))
                    str = varName + " is null ";
                else if("!=".equals(rel) || "<>".equals(rel))
                    str = varName + " is not null ";
                else if(rel.equals(DB_P_EXP_IN) || rel.equals(DB_P_EXP_NOTIN))
                    str = sqlOfIn();
                else
                    str = " ( 1=0 ) ";
            }
            else if(rel.equals(DB_P_EXP_IN) || rel.equals(DB_P_EXP_NOTIN))
                str=  sqlOfIn();
            else if(rel.equals(DB_P_EXP_LIKELEFT) || rel.equals(DB_P_EXP_LIKERIGHT)
                    || rel.equals(DB_P_EXP_LIKE))
                // SQL 里只能是单个占位符（原来的 like ?"%" 是非法语法）；
                // % 由 getValue() 拼进参数值
                str =  varName +" like ? " ;
            else
                str =  varName +" "+ relation +" ? " ;
            if(nextRelation ==null)
                return str ;
            else
                return str +" "+nextRelation+" " ;
        }

        private String sqlOfIn() {
            // 占位符个数必须与 valueOfIn 生成的参数个数一致：两者都从同一个 toArray 取值。
            // （曾一度写成 new String[]{value.toString()}，numb 恒为 1 → SQL 只有 1 个 ? 却绑定 N 个参数）
            Object [] array = toArray(this.value);
            int numb =array.length;
            if(numb ==0)
                // 空集合：in 应匹配不到任何行；not in 应匹配全部。
                // 旧实现统一生成 "( null )"——not in 空集合会永远返回空结果
                return (relation != null && relation.trim().equals(DB_P_EXP_NOTIN))
                        ? " ( 1=1 ) " : " ( 1=0 ) " ;
            int i=0;
            String insql=varName+" "+relation+" ( " ;
            for(Object value :array){
                if(i == numb-1)
                    insql= insql+" ? )";
                else
                    insql= insql+" ?,";
                i++ ;
            }
            return insql ;
        }

        public String getVarName(){
            return varName ;
        }
        /** 是否为 IN / NOT IN 条件（多值参数表只在这种情况下由 getValue 返回） */
        public boolean isInCondition() {
            if (sql != null)
                return false;
            String rel = relation == null ? "=" : relation.trim();
            return rel.equals(DB_P_EXP_IN) || rel.equals(DB_P_EXP_NOTIN);
        }

        public Object getValue(){
            // 与 getSqlStr 用同一判断（原来只认硬编码 "in"，not in 时 SQL 出 N 个 ? 却返回裸数组）
            String rel = relation == null ? "=" : relation.trim();
            if(rel.equals(DB_P_EXP_IN) || rel.equals(DB_P_EXP_NOTIN))
                return valueOfIn();
            if (value == null)
                return null;
            // LIKE 的 % 放在参数值里（SQL 只有 like ?）：like% = 值+%，%like = %+值，%like% = 两侧
            String s = String.valueOf(value);
            if (rel.equals(DB_P_EXP_LIKELEFT))
                return s + "%";
            if (rel.equals(DB_P_EXP_LIKERIGHT))
                return "%" + s;
            if (rel.equals(DB_P_EXP_LIKE))
                return "%" + s + "%";
            return value ;
        }

        private  LinkedHashMap<String, Object> valueOfIn() {
            LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
            Object [] array = toArray(this.value);
            int i =0;
            for(Object value :array){
                i++ ;
                sqlparams.put(varName+i, value);
            }
            return sqlparams ;
        }
    }

    /** in / not in 的值可能是数组、集合或单值，统一成 Object[]，保证占位符与参数一一对应 */
    private static Object[] toArray(Object value) {
        if (value == null)
            return new Object[0];
        if (value instanceof Object[])
            return (Object[]) value;
        if (value instanceof Collection)
            return ((Collection<?>) value).toArray();
        if (value.getClass().isArray()) {
            int len = java.lang.reflect.Array.getLength(value);
            Object[] arr = new Object[len];
            for (int i = 0; i < len; i++)
                arr[i] = java.lang.reflect.Array.get(value, i);
            return arr;
        }
        return new Object[]{value};
    }

}
