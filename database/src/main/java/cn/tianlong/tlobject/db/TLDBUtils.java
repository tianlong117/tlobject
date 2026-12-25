package cn.tianlong.tlobject.db;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.utils.TLDataUtils;
import cn.tianlong.tlobject.utils.TLDateUtils;
import cn.tianlong.tlobject.utils.TLMsgUtils;

import java.util.*;

import static cn.tianlong.tlobject.base.TLParamString.*;

/**
 * 创建日期：2020/9/513:07
 * 描述:
 * 作者:tianlong
 */
public class TLDBUtils {

    public static String createReplaceSql(String[] fields ,String tableName){
          return  createInsertOrReplaceSql( fields ,tableName,"replace ") ;
    }
    public static String createReplaceSql(HashMap<String,Object> datas,String tableName)
    {
        Set keySet =datas.keySet() ;
        String[] keyArray = (String[]) keySet.toArray(new String[0]);
        return createReplaceSql(keyArray,tableName) ;
    }
    public static String createInsertOrReplaceSql(String[] fields ,String tableName,String action)
    {
        if(tableName==null)
            tableName= "[table]";
        StringBuffer sqlBuffer = new StringBuffer();
        sqlBuffer.append(action);
        sqlBuffer.append(" into  ");
        sqlBuffer.append(tableName);
        sqlBuffer.append(" ( ");
        int i=0;
        int size= fields.length;
        for (String field:fields) {
            if(i!=size-1)
                sqlBuffer.append(field+" ,");
            else
                sqlBuffer.append(field+" )");
            i++;
        }
        sqlBuffer.append(" values ( ");
        for  (int j=0;j< size;j++)
        {
            if(j!=size-1)
                sqlBuffer.append("?,");
            else
                sqlBuffer.append("? )");
        }
        return  sqlBuffer.toString();
    }
    public static String createInsertSql(String[] fields ,String tableName)
    {
       return  createInsertOrReplaceSql( fields ,tableName,"insert ") ;
    }
    public static String createInsertSql(HashMap<String,Object> datas,String tableName)
    {
        Set keySet =datas.keySet() ;
        String[] keyArray = (String[]) keySet.toArray(new String[0]);
        return createInsertSql(keyArray,tableName) ;
    }
    //    username:S;
    public static HashMap<String,String> fieldsStrToMap(String fieldsStr) {
        String[] fieldsArray = TLDataUtils.splitStrToArray(fieldsStr,";");
        if(fieldsArray ==null)
            return null ;
        HashMap<String ,String> fields =new HashMap<>();
        for(String field : fieldsArray){
            String[] fieldArray = TLDataUtils.splitStrToArray(field,":");
            if(fieldArray.length >1){
                if(fieldArray[1].length()==1)
                    fieldArray[1]=fieldArray[1].toUpperCase();
                fields.put(fieldArray[0],fieldArray[1]);
            }
            else
                fields.put(fieldArray[0],"S");
        }
        return  fields ;
    }
    public static Object stringToDBValue(String ftype, String value) {
        if (ftype ==null || ftype.isEmpty())
            ftype="String";
        Object result;
        switch (ftype){
            case "String":
            case "varchar":
            case "S":
                result=value;
                break;
            case "Date":
            case "Timestamp":
            case "DateTime":
            case "T":
                if (value ==null || value.isEmpty())
                    result =null ;
                else
                {
                    Date date=TLDateUtils.strToDay(value,null);
                    // strToDay 解析失败返回 null（不抛异常），不判空会 NPE
                    result =(date !=null)? new java.sql.Timestamp(date.getTime()) : null;
                }
                break;
            case "Integer":
            case "I":
                if (value ==null || value.isEmpty())
                    result =0 ;
                else
                    result=parseNumberOrNull(value, Integer.class);
                break;
            case "Long":
            case "L":
                if (value ==null || value.isEmpty())
                    result =0L ;
                else
                    result=parseNumberOrNull(value, Long.class);
                break;
            case "Float":
            case "F":
                if (value ==null || value.isEmpty())
                    result =0F ;
                else
                    result=parseNumberOrNull(value, Float.class);
                break;
            case "BigDecimal":
            case "D":
                // BigDecimal 语义是任意精度：转 Double 会在金额/科学计算场景丢精度
                if (value ==null || value.isEmpty())
                    result = java.math.BigDecimal.ZERO ;
                else {
                    try {
                        result = new java.math.BigDecimal(value.trim());
                    } catch (NumberFormatException e) {
                        result = null ;
                    }
                }
                break;
            case "Double":
                // getObjectType 会产出 "Double"：旧 switch 没有该分支，put("k",3.14) 读回字符串
                if (value ==null || value.isEmpty())
                    result = 0D ;
                else
                    result = parseNumberOrNull(value, Double.class);
                break;
            case "Boolean":
                result = value != null && Boolean.parseBoolean(value.trim());
                break;
            default:
                result=value;
        }
        return result ;
    }

    /** 数字解析失败（"abc"/"  "）返回 null，交给 SQL 层报错，而不是把 NumberFormatException 抛到调用方 */
    private static Object parseNumberOrNull(String value, Class<?> type) {
        try {
            String v = value.trim();
            if (type == Integer.class) return Integer.parseInt(v);
            if (type == Long.class) return Long.parseLong(v);
            if (type == Float.class) return Float.parseFloat(v);
            return Double.parseDouble(v);
        } catch (NumberFormatException e) {
            return null;
        }
    }
    public static String objectToString( Object object) {
        if(object ==null)
            return "" ;
        if(object instanceof String)
            return (String) object;
        else if(object instanceof Date)
            return TLDateUtils.dateToStr(((Date)object),null);
        else if(object instanceof TLMsg)
            return TLMsgUtils.msgToJson((TLMsg) object);
        else
            return  object.toString();

    }

    public static int insertList(String sql, List<LinkedHashMap> datas , TLTable table){
        if (datas == null || datas.isEmpty())
            return 0;
        // 列顺序由首行决定、每行按自身 keySet 顺序绑值：键序不同的行会静默插错列，必须校验
        List<String> firstKeys = null;
        for (Object o : datas) {
            if (o instanceof Map) {
                firstKeys = new ArrayList<>();
                for (Object k : ((Map<?, ?>) o).keySet()) firstKeys.add(String.valueOf(k));
                break;
            }
        }
        int sucessNumber=0 ;
        int rowIndex = -1;
        for (Map data: datas )
        {
            rowIndex++;
            if (data == null)
                continue;
            if (firstKeys != null) {
                boolean sameOrder = data.size() == firstKeys.size();
                if (sameOrder) {
                    int i = 0;
                    for (Object k : data.keySet()) {
                        if (!firstKeys.get(i).equals(String.valueOf(k))) { sameOrder = false; break; }
                        i++;
                    }
                }
                if (!sameOrder) {
                    table.putLog("insertList: 第 " + rowIndex + " 行键顺序/键集与首行不一致（"
                            + data.keySet() + " vs " + firstKeys + "），拒绝写入该行",
                            cn.tianlong.tlobject.modules.LogLevel.ERROR, "insertList");
                    continue;
                }
            }
            TLMsg insertmsg = new TLMsg().setAction(DB_INSERT)
                    .setParam(DB_P_SQL, sql)
                    .setParam(DB_P_PARAMS, data);
            TLMsg resultMsg = table.putMsg(table, insertmsg);
            if (resultMsg == null)          // 目标模块异常路径可能返回 null
                continue;
            int result = resultMsg.getIntParam(DB_R_RESULT,0);
            sucessNumber = sucessNumber +result ;
        }
        return sucessNumber ;
    }
    public static int  batchInsertList(String sql , List<LinkedHashMap> datas , TLTable table){
        if (datas == null || datas.isEmpty())   // 空列表原来 datas.get(0) 直接越界
            return 0;
        LinkedHashMap<String,Object> data0 =datas.get(0) ;
        if (data0 == null)
            return 0;
        if(sql ==null || sql.isEmpty())
          sql =createInsertSql(data0,null);
        // 列集取首行：与 batch 的参数化路径（按列并集取值，键集安全）不同，
        // 若传的是显式 SQL（列序固定），行键集必须与首行一致，否则缺列/错列
        List<String> firstKeys = new ArrayList<>();
        for (Object k : data0.keySet()) firstKeys.add(String.valueOf(k));
        for (int i = 1; i < datas.size(); i++) {
            Map<?, ?> row = datas.get(i);
            boolean same = row != null && row.size() == firstKeys.size();
            if (same) {
                int j = 0;
                for (Object k : row.keySet()) {
                    if (!firstKeys.get(j).equals(String.valueOf(k))) { same = false; break; }
                    j++;
                }
            }
            if (!same) {
                table.putLog("batchInsertList: 第 " + i + " 行键集/键序与首行不一致，拒绝整个批次",
                        cn.tianlong.tlobject.modules.LogLevel.ERROR, "batchInsertList");
                return 0;
            }
        }
        TLMsg insertmsg = new TLMsg().setAction(DB_BATCH)
                .setParam(DB_P_SQL, sql)
                .setParam(DB_P_PARAMS, datas);
        TLMsg resultMsg = table.putMsg(table, insertmsg);
        if (resultMsg == null)
            return 0;
        int[] result = (int[]) resultMsg.getArrayParam(DB_R_RESULT,null);
        return countBatchSuccess(result);
    }

    /** 统计 JDBC batch 真正成功的条数（EXECUTE_FAILED 不算成功；SUCCESS_NO_INFO 算成功） */
    private static int countBatchSuccess(int[] result) {
        if (result == null)
            return 0;
        int ok = 0;
        for (int r : result) {
            if (r != java.sql.Statement.EXECUTE_FAILED)
                ok++;
        }
        return ok;
    }
    public static int  batchInsertList(TLBaseModule fromWho, String tableName, List<HashMap<String, Object>> datas, HashMap<String ,String> dbFields) {

        String sql ;
        String[] fieldsNames ;
        if (datas == null || datas.isEmpty())   // 空列表原来 datas.get(0) 直接越界
            return 0;
        if(dbFields ==null || dbFields.isEmpty())
        {
            HashMap<String, Object> dataMap0= datas.get(0);
            Set keySets =dataMap0.keySet() ;
            fieldsNames = (String[]) keySets.toArray(new String[0]);
        }
        else
            fieldsNames =  dbFields.keySet().toArray(new String[0]);
        sql =TLDBUtils.createInsertSql(fieldsNames,tableName) ;
        int rows =datas.size();
        Object[][] bparams = new Object[rows][fieldsNames.length];
        List<String> dbFildsList = Arrays.asList(fieldsNames);
        for (int i = 0; i < rows; i++) {
            HashMap<String, Object> map =datas.get(i);
            for(int j =0 ;j < dbFildsList.size() ; j++){
                String fieldName =dbFildsList.get(j) ;
                if(dbFields ==null || dbFields.isEmpty())
                    bparams[i][j] = map.get(fieldName);
                else
                {
                    String ftype =dbFields.get(fieldName);
                    // 参数值可能是 Integer/Double 等，直接 (String) 强转会 ClassCastException
                    Object raw = map.get(fieldName);
                    bparams[i][j] =TLDBUtils.stringToDBValue(ftype,
                            raw == null ? null : String.valueOf(raw));
                }
            }
        }
        TLMsg insertmsg = new TLMsg().setAction(DB_BATCH)
                .setParam(DB_P_SQL, sql)
                .setParam(DB_P_TABLENAME,tableName)
                .setParam(DB_P_PARAMS, bparams);
        TLMsg returnMsg = fromWho.putMsg(DEFAULTDATABASE, insertmsg);
        if (returnMsg == null)   // database 模块不可用/已关闭时 putMsg 返回 null
            return  0;
        int[] result = (int[]) returnMsg.getParam(DB_R_RESULT);
        return countBatchSuccess(result);
    }

    public static TLDBSqlCondition makeSqlCondition(Map<String,Object> params){
        if (params == null)
            return null;
        TLDBSqlCondition sqlCondition = new TLDBSqlCondition();
        int i =0;
        int size =params.size();
        for(String key : params.keySet()){
            if(i <  size-1)
                sqlCondition.add(key,params.get(key),"=","and");
            else
                sqlCondition.add(key,params.get(key),"=","");
           i++ ;
        }
        return sqlCondition ;
    }
    public static int insertList(List<LinkedHashMap> datas , TLTable table){
        if (datas == null || datas.isEmpty())
            return 0;
        LinkedHashMap<String,Object> data0 =datas.get(0) ;
        String sql =createInsertSql(data0,null);
        return insertList( sql,  datas , table);
    }
}
