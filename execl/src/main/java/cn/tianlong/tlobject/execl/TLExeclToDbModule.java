package cn.tianlong.tlobject.execl;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.db.TLBaseTableModel;
import cn.tianlong.tlobject.db.TLDBUtils;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 创建日期：2020/9/420:26
 * 描述:
 * 作者:tianlong
 */
public class TLExeclToDbModule extends TLBaseTableModel {
    private HashMap<String ,String> dbFields ;
    public TLExeclToDbModule(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }
    @Override
    protected void initProperty() {
        super.initProperty();
        dbFields = null;   // 重载后旧字段映射不能残留
        if(params !=null && params.get("fields")!=null )
            dbFields =TLDBUtils.fieldsStrToMap(params.get("fields"));
    }
    @Override
    protected TLBaseModule init() {
        return  super.init();
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg;
        switch (msg.getAction()) {
            case "execlToDb":
                returnMsg=execlToDb( fromWho,  msg);
                break;
            default:
                returnMsg=null;
        }
        return returnMsg;
    }

    private static final Pattern FIELD_NAME = Pattern.compile("^[A-Za-z_][A-Za-z0-9_$]*$");
    private static final Pattern TABLE_NAME = Pattern.compile(
            "^([A-Za-z_][A-Za-z0-9_$]*\\.)*[A-Za-z_][A-Za-z0-9_$]*$");

    protected TLMsg execlToDb(Object fromWho, TLMsg msg) {
        String tableName =(msg.isNull("table"))?"[table]": (String) msg.getParam("table");
        if (tableName == null || tableName.trim().isEmpty())
            tableName = "[table]";
        else
            tableName = tableName.trim();
        if (!"[table]".equals(tableName) && !TABLE_NAME.matcher(tableName).matches())
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "execlToDb: 非法表名: " + tableName);
        List<HashMap<String, Object>> listMap = (List<HashMap<String, Object>>) msg.getParam("datas");
        if (listMap == null || listMap.isEmpty())
            return createMsg().setParam(DB_R_RESULT, 0).setParam(RESULT, false)
                    .setParam("error", "execlToDb: datas 为空");
        String sql ;
        String[] fieldsNames ;
        if(dbFields ==null)
        {
            HashMap<String, Object> dataMap0= listMap.get(0);
            if (dataMap0 == null || dataMap0.isEmpty())
                return createMsg().setParam(DB_R_RESULT, 0).setParam(RESULT, false)
                        .setParam("error", "execlToDb: 首行无字段");
            Set keySets =dataMap0.keySet() ;
            fieldsNames = (String[]) keySets.toArray(new String[0]);
        }
        else
            fieldsNames =  dbFields.keySet().toArray(new String[0]);
        if (fieldsNames.length == 0)
            return createMsg().setParam(DB_R_RESULT, 0).setParam(RESULT, false)
                    .setParam("error", "execlToDb: 无字段");
        for (String field : fieldsNames) {
            if (field == null || !FIELD_NAME.matcher(field).matches())
                return createMsg().setParam(RESULT, false)
                        .setParam("error", "execlToDb: 非法字段名: " + field);
        }
        sql =TLDBUtils.createInsertSql(fieldsNames,tableName) ;
        int rows =listMap.size();
        Object[][] bparams = new Object[rows][fieldsNames.length];
        List<String> dbFildsList = Arrays.asList(fieldsNames);
        for (int i = 0; i < rows; i++) {
            HashMap<String, Object> map =listMap.get(i);
            if (map == null)
                map = new HashMap<>();
            for(int j =0 ;j < dbFildsList.size() ; j++){
                String fieldName =dbFildsList.get(j) ;
                if(dbFields ==null)
                   bparams[i][j] = map.get(fieldName);
                else
                {
                    String ftype =dbFields.get(fieldName);
                    Object rawValue = map.get(fieldName);
                    String value = rawValue == null ? null : String.valueOf(rawValue);
                    bparams[i][j] =TLDBUtils.stringToDBValue(ftype, value);
                }
            }
        }
        TLMsg insertmsg = new TLMsg().setAction(DB_BATCH)
                .setParam(DB_P_SQL, sql)
                .setParam(DB_P_PARAMS, bparams);
        TLMsg returnMsg = putMsg(table, insertmsg);
        if (returnMsg == null)
            return createMsg().setParam(DB_R_RESULT, 0).setParam(RESULT, false)
                    .setParam("error", "execlToDb: 数据库模块无响应");
        Object resObj = returnMsg.getParam(DB_R_RESULT);
        if (!(resObj instanceof int[])) {
            // DB 返回失败（无批处理结果数组）：不能当"0 行成功"返回缺省成功语义
            Object err = returnMsg.getParam("error");
            return createMsg().setParam(DB_R_RESULT, 0).setParam(RESULT, false)
                    .setParam("error", err != null ? String.valueOf(err) : "execlToDb: 批量写入失败");
        }
        int[] result = (int[]) resObj;
        int ok = 0;
        for (int r : result)
            if (r != java.sql.Statement.EXECUTE_FAILED) ok++;
        boolean dbOk = returnMsg.parseBoolean(RESULT, true);
        if (!dbOk || ok < result.length)
            return createMsg().setParam(DB_R_RESULT, ok).setParam(RESULT, false)
                    .setParam("error", "execlToDb: 部分行写入失败 (" + ok + "/" + result.length + ")");
        return createMsg().setParam(DB_R_RESULT, ok).setParam(RESULT, true);
    }

}
