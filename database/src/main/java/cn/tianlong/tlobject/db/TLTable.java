package cn.tianlong.tlobject.db;

import cn.tianlong.tlobject.base.*;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.utils.TLDataUtils;
import org.apache.commons.dbutils.QueryRunner;
import org.apache.commons.dbutils.ResultSetHandler;
import org.apache.commons.lang3.StringUtils;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;

import static cn.tianlong.tlobject.db.TLDatabase.getResultSetHandler;


/**
 * 创建日期：2018/3/21 on 8:48
 * 描述:
 * 作者:tianlong
 */

public class TLTable extends TLBaseDataUnit {

    protected boolean ifGetStructure = true;
    protected List<ColumnModel> columnModelList;
    protected TLBaseDataUnit deleteBackUpTable;

    public TLTable() {
        super();
    }

    public TLTable(String name) {
        super(name);
    }

    public TLTable(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }

    @Override
    protected void initProperty() {
        super.initProperty();
        if (params.get("ifGetStructure") != null)
            ifGetStructure = Boolean.parseBoolean(params.get("ifGetStructure"));
        if (params.get("deleteBackUpTable") != null) {
            TLMsg tmsg = createMsg().setAction(DB_GETTABLE).setParam(DB_P_TABLENAME, params.get("deleteBackUpTable"));
            TLMsg returnmsg = putMsg(database, tmsg);
            deleteBackUpTable = (TLBaseDataUnit) returnmsg.getParam(TLObjectFactory.FACTORY_R_MODULEINSTANCE);
        }
    }

    @Override
    protected TLBaseModule init() {
        TLBaseModule base = super.init();
        if (base == null) {
            putLog("父类初始化失败（dbserver/readserver 不可用），表模块启动失败: " + dbtable,
                    LogLevel.ERROR, "init");
            return null;
        }
        if (params.get("existInDb") != null && Boolean.parseBoolean(params.get("existInDb")) == false)  //表是否是实表，是否在数据库里存在
            return this;
        if (ifGetStructure) {
            columnModelList = getTableStructureFromDB();
            if (columnModelList == null) {
                // 数据库暂时不可用不应让整个表模块启动失败（恢复后要重启应用）：
                // 置空并留痕，getTableStructure() 会按需重试
                putLog("表结构加载失败（数据库不可用？），模块继续启动，首次使用时重试: " + dbtable,
                        LogLevel.WARN, "init");
            }
        }
        return this;
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = null;
        switch (msg.getAction()) {

            case DB_GETCOLUMLIST:
                returnMsg = getColumList(fromWho, msg);
                break;
            case DB_DELETERTURN:
                returnMsg = deleteReturn(fromWho, msg);
                break;
            case DB_UPDATEUNIT:
                returnMsg = updateUnit(fromWho, msg);
                break;
            case DB_BATCH:
                returnMsg = batch(fromWho, msg);
                break;
            case DB_FIND:
                returnMsg = find(fromWho, msg);
                break;
            case DB_FINDALL:
                returnMsg = findAll(fromWho, msg);
                break;
            case DB_TOTAL:
                returnMsg = total(fromWho, msg);
                break;
            case DB_STARTTRANSACTION:
                returnMsg = startTransaction(fromWho, msg);
                break;
            default:
                returnMsg = super.checkMsgAction(fromWho, msg);
        }
        return returnMsg;
    }

    private TLMsg startTransaction(Object fromWho, TLMsg msg) {
        Connection conn = (Connection) getConnection(null);
        if (conn == null) {
            putLog("startTransaction: no connection", LogLevel.ERROR, "startTransaction");
            return createMsg().setParam(RESULT, false).setParam("error", "no connection");
        }
        ArrayList<TLMsg> msgList = (ArrayList<TLMsg>) msg.getParam(DB_P_MSGLIST);
        if (msgList == null || msgList.isEmpty()) {
            try { conn.close(); } catch (SQLException ignored) { }
            return createMsg().setParam(RESULT, false).setParam("error", "empty transaction msgList");
        }
        try {
             conn.setAutoCommit(false);
        } catch (SQLException e) {
            putLog("startTransaction: setAutoCommit failed: " + e.getMessage(), LogLevel.ERROR, "startTransaction");
            try { conn.close(); } catch (SQLException ignored) { }
            return createMsg().setParam(RESULT, false);
        }
        boolean   flag = false;
        try {
            for (TLMsg origMsg : msgList)
            {
                // 副本：不在调用方的消息上写连接/关闭标记（同一消息复用/重审会被污染）
                TLMsg tMsg = new TLMsg().copyFrom(origMsg);
                String targetTable = tMsg.getStringParam(DB_P_TABLENAME, "");
                TLMsg returnMsg;
                if (!targetTable.isEmpty() && !targetTable.equals(name)) {
                    // 按 tableName 路由到目标表（此前忽略 DB_P_TABLENAME，全部落到本表）
                    TLMsg tm;
                    try {
                        tm = putMsg(database, createMsg().setAction(DB_GETTABLE)
                                .setParam(DB_P_TABLENAME, targetTable));
                    } catch (Exception e) {
                        tm = null;
                    }
                    TLBaseModule target = tm == null ? null
                            : (TLBaseModule) tm.getParam(INSTANCE);
                    if (target == null) {
                        conn.rollback();
                        putLog("startTransaction: table not found: " + targetTable, LogLevel.ERROR, "startTransaction");
                        return createMsg().setParam(RESULT, false).setParam("error", "table not found: " + targetTable);
                    }
                    tMsg.removeParam(DB_P_TABLENAME);
                    tMsg.setParam(DB_P_CONNECTION, conn);
                    tMsg.setParam(DB_P_IFCLOSECONNECTION, false);
                    returnMsg = putMsg(target, tMsg);
                } else {
                    tMsg.removeParam(DB_P_TABLENAME);
                    tMsg.setParam(DB_P_CONNECTION, conn);
                    tMsg.setParam(DB_P_IFCLOSECONNECTION, false);
                    returnMsg = getMsg(fromWho, tMsg);
                }
                // 子消息 action 不被支持时 getMsg 返回 null，解引用会 NPE
                if(returnMsg == null || returnMsg.parseBoolean(RESULT,true)==false)
               {
                   conn.rollback();
                   conn.close();
                   flag = false;
                   return createMsg().setParam(RESULT,flag);
               }
            }
            conn.commit();
            flag = true;
        } catch (Exception e) {
            e.printStackTrace();
            flag = false;
            try {
               conn.rollback();
            } catch (SQLException e1) {
                e1.printStackTrace();
            }
        } finally {
            try {
                conn.close();
            } catch (SQLException e) {
                e.printStackTrace();
            }
        }
        return createMsg().setParam(RESULT,flag);
    }

    private TLMsg deleteReturn(Object fromWho, TLMsg msg) {
        msg.setParam(DB_P_RETURNRECORD, true);
        return delete(fromWho, msg);
    }

    protected TLMsg getColumList(Object fromWho, TLMsg msg) {
        return createMsg().setParam(DB_R_RESULT, columnModelList);
    }

    protected TLMsg updateUnit(Object fromWho, TLMsg msg) {
        String unitName = (String) msg.getParam(DB_P_FIELDNAME);
        String keyName = (String) msg.getParam(DB_P_KEYNAME);
        String idsql = "update  [table]  set " + unitName + " =?  where " + keyName + " =?";
        LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
        sqlparams.put(unitName, msg.getParam(unitName));
        sqlparams.put(keyName, msg.getParam(keyName));
        TLMsg updatemsg = createMsg().setAction(DB_UPDATE).setParam(DB_P_SQL, idsql)
                .setParam(DB_P_PARAMS, sqlparams);
        return getMsg(fromWho, updatemsg);
    }

    @Override
    protected void closeConnection(Object fromWho, TLMsg msg) {
        // conn 可能从未建立（openConn 未调用/连接失败），直接解引用会 NPE
        if (conn != null) {
            try {
                ((Connection) conn).close();
            } catch (SQLException e) {
                e.printStackTrace();
            }
            conn = null;
        }
        if (readconn != null) {
            try {
                ((Connection) readconn).close();
            } catch (SQLException e) {
                e.printStackTrace();
            }
            readconn = null;
        }
    }

    protected TLMsg find(Object fromWho, TLMsg msg) {
        Object rawParams = msg.getParam(DB_P_PARAMS);
        if (!(rawParams instanceof Map))
            return createMsg().setParam(RESULT, false).setParam("error", "find: empty params");
        LinkedHashMap<String, Object> params = snapshotParams((Map<?, ?>) rawParams);
        if (params == null || params.isEmpty())
            return createMsg().setParam(RESULT, false).setParam("error", "find: empty params");
        Set<String> paramsSet = params.keySet();
        String[] paramsArray = paramsSet.toArray(new String[paramsSet.size()]);
        String condition;
        if (paramsArray.length == 1)
            condition = paramsArray[0] + " = ? ";
        else {
            condition = StringUtils.join(paramsArray, " = ? and ");
            condition = condition + " = ?";
        }
        Object fields = msg.getParam(DB_P_FIELDS);
        String queryfields = makeSqlField(fields);
        String sql = "select " + queryfields + " from [table] where " + condition;
        // 快照与 SQL 列顺序一致，后续 query(TLMsg) 绑定参数时不会因 HashMap 顺序产生错位
        msg.setAction(DB_QUERY).setParam(DB_P_SQL, sql).setParam(DB_P_PARAMS, params);
        return getMsg(fromWho, msg);
    }

    protected TLMsg batch(Object fromWho, TLMsg msg) {
        Connection wconn =getConnectionWithMsg(msg);
        if (wconn == null) {
            putLog("数据库没有连接", LogLevel.ERROR, "batch");
            return createMsg().setParam(RESULT,false);
        }
        boolean isTransaction = msg.parseBoolean(DB_P_IFTRANSACTION, false);
        if (isTransaction) {
            try {
                wconn.setAutoCommit(false);
            } catch (SQLException e) {
                putLog("batch setAutoCommit failed: " + e.getMessage(), LogLevel.ERROR, "batch");
                handleWriteFailure(wconn, msg, true);
                return createMsg().setParam(RESULT, false);
            }
        }
        String sql = (String) msg.getParam(DB_P_SQL);
        if (sql == null) {
            handleWriteFailure(wconn, msg, isTransaction);
            return createMsg().setParam(RESULT, false).setParam("error", "batch: sql required");
        }
        sql = sql.replace("[table]", dbtable);
        Object  datas =msg.getParam(DB_P_PARAMS);
        try {
            if(datas instanceof  List)
            {
                for (Object row : (List<?>) datas) {
                    if (!(row instanceof Map)) {
                        putLog("batch: 列表元素不是 Map（"
                                + (row == null ? "null" : row.getClass().getName()) + "），拒绝执行",
                                LogLevel.ERROR, "batch");
                        handleWriteFailure(wconn, msg, isTransaction);
                        return createMsg().setParam(RESULT, false).setParam("error", "batch params must be List<Map>");
                    }
                }
                Object[][] arrayData = TLDataUtils.ListMapToArrayData((List<Map>) datas);
                datas=arrayData ;
            }
            if (!(datas instanceof Object[][])) {
                // 参数类型不对（null/String/...）直接报错：原来裸强转 CCE 逃逸且连接泄漏
                putLog("batch: 参数类型不支持 " + (datas == null ? "null" : datas.getClass().getName())
                        + "（需要 Object[][] 或 List<Map>）", LogLevel.ERROR, "batch");
                handleWriteFailure(wconn, msg, isTransaction);
                return createMsg().setParam(RESULT, false).setParam("error", "batch params must be Object[][] or List<Map>");
            }
        } catch (RuntimeException re) {
            handleWriteFailure(wconn, msg, isTransaction);
            return createMsg().setParam(RESULT, false).setParam("error", "batch params invalid: " + re);
        }
        QueryRunner runner = new QueryRunner();
        int[] result = null;
        try {
            result = runner.batch(wconn, sql, (Object[][]) datas);
        } catch (SQLException e) {
            putLog("batch error: " + e.getMessage(), LogLevel.ERROR, "batch");
            handleWriteFailure(wconn, msg, isTransaction);
            return createMsg().setParam(RESULT,false);
        }
        if (isTransaction) {
            msg.setParam(DB_R_CONN, wconn);
            if (msg.parseBoolean(DB_P_IFCLOSECONNECTION, true)) {
                try { wconn.rollback(); } catch (SQLException ignored) {}
                putLog("事务连接未提交即关闭，已显式回滚（事务边界应走 startTranscation）",
                        LogLevel.WARN, "batch");
                connClose(wconn, msg);
                return createMsg().setParam(DB_R_RESULT, result).setParam(RESULT, false)
                        .setParam("error", "transaction rolled back on close");
            }
        } else {
            connClose(wconn,msg);
        }
        return createMsg().setParam(DB_R_RESULT, result).setParam(RESULT, true);
    }

    protected TLMsg total(Object fromWho, TLMsg msg) {
        String sql = "select count(*) as total from [table] ";
        TLMsg amsg = createMsg().copyFrom(msg).setAction(DB_QUERY).setParam(DB_P_SQL, sql);
        amsg.setParam(DB_P_RESULTTYPE, TLDatabase.RESULT_TYPE.MAP);
        TLMsg returnMsg = getMsg(fromWho, amsg);
        Map<String, Object> result = returnMsg == null ? null : (Map<String, Object>) returnMsg.getParam(DB_R_RESULT);
        if (result == null || result.isEmpty())
            return createMsg().setParam(DB_R_RESULT, 0L).setParam(RESULT, false);
        Object total = result.get("total");
        return createMsg().setParam(DB_R_RESULT,
                total instanceof Number ? ((Number) total).longValue() : 0L);
    }

    protected TLMsg findAll(Object fromWho, TLMsg msg) {
        String queryfields = " * ";
        Object fields = msg.getParam(DB_P_FIELDS);
        if (fields != null)
            queryfields = makeSqlField(fields);
        StringBuilder sb = new StringBuilder();
        sb.append("select ");
        sb.append(queryfields);
        sb.append(" from [table] ");
        String sql = sb.toString();
        TLMsg querymsg = createMsg().setAction(DB_QUERY)
                .addArgs(msg.getArgs())
                .setParam(DB_P_SQL, sql);
        return getMsg(fromWho, querymsg);
    }

    /** 任意 Map 归一化为保持迭代顺序的 LinkedHashMap 快照（null → null） */
    private static LinkedHashMap<String, Object> snapshotParams(Map<?, ?> raw) {
        if (raw == null)
            return null;
        LinkedHashMap<String, Object> snapshot = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : raw.entrySet())
            snapshot.put(e.getKey() == null ? null : String.valueOf(e.getKey()), e.getValue());
        return snapshot;
    }

    @Override
    protected TLMsg query(Object fromWho, TLMsg msg) {
        if (msg.getParam(DB_P_SQL) != null)
            return query(msg);
        Object condObj = msg.getParam(DB_P_SQLCONDITION);
        boolean explicitCondition = condObj instanceof TLDBSqlCondition;
        Object paramsObj = msg.getParam(DB_P_PARAMS);
        LinkedHashMap<String, Object> rawSnapshot = null;
        if (paramsObj != null) {
            if (!(paramsObj instanceof Map)) {
                putLog("query: 参数类型不支持 " + paramsObj.getClass().getName()
                        + "（需要 Map）", LogLevel.ERROR, "query");
                return createMsg().setParam(RESULT, false)
                        .setParam("error", "query: params must be Map");
            }
            rawSnapshot = snapshotParams((Map<?, ?>) paramsObj);
        }
        TLDBSqlCondition sqlconditon = explicitCondition
                ? (TLDBSqlCondition) condObj
                : ((rawSnapshot == null || rawSnapshot.isEmpty()) ? null
                        : TLDBUtils.makeSqlCondition(rawSnapshot));
        String condition = (sqlconditon == null) ? "" : makeSqlCondition(sqlconditon);
        Object fields = msg.getParam(DB_P_FIELDS);
        String queryfields = makeSqlField(fields);
        StringBuilder sb = new StringBuilder();
        sb.append("select ");
        sb.append(queryfields);
        sb.append(" from [table] ");
        sb.append(condition);
        String sql = sb.toString();
        LinkedHashMap<String, Object> sqlParams;
        if (explicitCondition) {
            // 显式条件：SQL 占位符全部来自 sqlCondition——只能绑定条件参数本身。
            // 若再把 DB_P_PARAMS 的原始列映射合并进来，参数个数会多于占位符（SQLException）
            LinkedHashMap<String, Object> csSqlParam = sqlconditon.getSqlParam();
            sqlParams = csSqlParam != null ? csSqlParam : rawSnapshot;
        } else {
            // 条件从 DB_P_PARAMS 生成：只绑定条件参数。原实现把原始 map 与 pN 条件参数
            // putAll 合并 → 参数数量翻倍（2N 个参数对 N 个占位符）导致 SQLException
            sqlParams = sqlconditon == null ? rawSnapshot : sqlconditon.getSqlParam();
        }
        msg.setAction(DB_QUERY).setParam(DB_P_SQL, sql).setParam(DB_P_PARAMS, sqlParams);
        return query(msg);
    }

    protected TLMsg query(TLMsg msg) {
        String sql = msg.getStringParam(DB_P_SQL,null);
        if(sql==null)
            return createMsg().setParam(RESULT, false);
        if (!msg.isNull(DB_P_TABLENAME))
            sql = sql.replace("[table]", (CharSequence) msg.getParam(DB_P_TABLENAME));
        else
            sql = sql.replace("[table]", dbtable);
        Object resultType = msg.getParam(DB_P_RESULTTYPE);
        TLDatabase.RESULT_TYPE dbType =TLDatabase.getResultType(resultType);
        ResultSetHandler rsh = getResultSetHandler(dbType,msg);
        if (rsh == null) {
            putLog("ResultSetHandler is wrong :" +  msg.getParam(DB_P_RESULTTYPE), LogLevel.WARN, "query");
            return createMsg().setParam(RESULT, false);
        }
        LinkedHashMap<String, Object> sqlParamsList = null;
        Object rawParamsObj = msg.getParam(DB_P_PARAMS);
        if (rawParamsObj != null) {
            if (!(rawParamsObj instanceof Map)) {
                putLog("query: 参数类型不支持 " + rawParamsObj.getClass().getName()
                        + "（需要 Map）", LogLevel.ERROR, "query");
                return createMsg().setParam(RESULT, false)
                        .setParam("error", "query: params must be Map");
            }
            sqlParamsList = snapshotParams((Map<?, ?>) rawParamsObj);
        }
        boolean ifQueryCache= ifCache && !msg.isNull(DB_P_CACHENAME) ;
        String cacheKey = null;
        String cacheName =null ;
        if(cacheModule != null && ifQueryCache)
        {
            cacheName= (String) msg.getParam(DB_P_CACHENAME);
            cacheKey =msg.getStringParam(DB_P_CACHEKEY,null);
            if(cacheKey ==null || cacheKey.isEmpty())
                 cacheKey =TLDatabase.makeCacheKey(sql, sqlParamsList,
                         dbType + "|" + dbtable + "|" + database);
            Object cacheValue =getCache(cacheName,cacheKey, dbType);
            if(isCacheValue(cacheValue))
            {
                putLog("获取缓存，cacheName: "+cacheName+" ，cacheKey: "+cacheKey, LogLevel.DEBUG, "cache");
                msg.setParam(DB_R_RESULT, cacheValue).setParam(RESULT, true);
                // 缓存命中与正常查询同口径转发 RESULTFOR（此前直接 return，命中时结果不送目标模块）
                Object resultFor = getResultObject(msg);
                if (resultFor == null)
                    return msg;
                msg.setAction((String) msg.getSystemParam(RESULTACTION));
                putMsg((IObject) resultFor, msg);
                return msg;
            }
        }
       Connection rconn = (Connection) msg.getParam(DB_P_CONNECTION);
       if(rconn ==null){
           if (readconn == null)
               rconn = (Connection) getConnection("read");
           else
               rconn = (Connection) readconn;
       }
        if (rconn == null) {
            putLog("数据库没有连接", LogLevel.ERROR, DB_QUERY);
            return createMsg().setParam(RESULT,false);
        }
        putLog(sql, LogLevel.DEBUG, "query");
        QueryRunner runner = new QueryRunner();
        Object result = null;
        if (sqlParamsList == null || sqlParamsList.isEmpty()) {
            try {
                result = runner.query(rconn, sql, rsh);
                readconnClose(rconn,msg);
            } catch (SQLException e) {
                readconnClose(rconn,msg);
                putLog(sql, LogLevel.ERROR, DB_QUERY);
                return createMsg().setParam(RESULT,false);
            }
        } else {
            Object[] sqlParams = new Object[sqlParamsList.size()];
            int i = 0;
            for (String key1 : sqlParamsList.keySet()) {
                if (key1.indexOf("[in]") >= 0) {
                    // 入参可能是 List / Object[] / Set / 单值：直接 (ArrayList) 强转会 CCE
                    Object inObj = sqlParamsList.get(key1);
                    ArrayList<Object> indatas = new ArrayList<>();
                    if (inObj != null && inObj.getClass().isArray()) {
                        int len = java.lang.reflect.Array.getLength(inObj);
                        for (int ai = 0; ai < len; ai++)
                            indatas.add(java.lang.reflect.Array.get(inObj, ai));
                    } else if (inObj instanceof java.util.Collection)
                        indatas.addAll((java.util.Collection<Object>) inObj);
                    else if (inObj != null)
                        indatas.add(inObj);
                    // 空列表按"1 个 null"处理：in (null) 匹配不到任何行，且占位符/参数个数仍一致
                    // （原来空列表会 new Object[len-1] 后 arraycopy len 个 → ArrayIndexOutOfBounds）
                    int addCount = indatas.isEmpty() ? 1 : indatas.size();
                    Object[] newParams = new Object[sqlParams.length + addCount - 1];
                    System.arraycopy(sqlParams, 0, newParams, 0, sqlParams.length);
                    if (indatas.isEmpty()) {
                        newParams[i] = null;
                        i++;
                        sql = sql.replace(key1, "?");
                    } else {
                        for (Object datas : indatas) {
                            newParams[i] = datas;
                            i++;
                        }
                        // 必须用 replace（字面量）而不是 replaceAll：key 形如 "[in]userid"，
                        // 在正则里 [ 和 ] 是字符类，replaceAll 根本匹配不到，占位符不会被替换
                        sql = sql.replace(key1, makeQuestionMark(indatas.size()));
                    }
                    sqlParams = newParams;
                } else {
                    sqlParams[i] = sqlParamsList.get(key1);
                    i++;
                }
            }
            try {
                result = runner.query(rconn, sql, rsh, sqlParams);
                readconnClose(rconn,msg);
            } catch (SQLException e) {
                readconnClose(rconn,msg);
                putLog(sql, LogLevel.ERROR, "query");
                return createMsg().setParam(RESULT,false);
            }
        }
        if(cacheKey !=null)
        {
            int exptime = msg.getIntParam(DB_P_CACHEEXPTIME,cacheExptime);
            putLog("写缓存，cacheName: "+cacheName+" ，cacheKey: "+cacheKey, LogLevel.DEBUG, "cache");
            writeCache(cacheName,cacheKey, result,  dbType,exptime);
        }
        msg.setParam(DB_R_RESULT, result);
        Object resultFor = getResultObject(msg);
        if (resultFor == null)
            return msg;
        else {
            msg.setAction((String) msg.getSystemParam(RESULTACTION));
            putMsg((IObject) resultFor, msg);
            return msg;
        }
    }
    @Override
    protected TLMsg delete(Object fromWho, TLMsg msg) {
        if (msg.getParam(DB_P_SQL) == null) {
            Object condObj = msg.getParam(DB_P_SQLCONDITION);
            boolean explicitCondition = condObj instanceof TLDBSqlCondition;
            Object paramsObj = msg.getParam(DB_P_PARAMS);
            LinkedHashMap<String, Object> snapshot = null;
            if (paramsObj != null) {
                if (!(paramsObj instanceof Map)) {
                    putLog("delete: 参数类型不支持 " + paramsObj.getClass().getName()
                            + "（需要 Map）", LogLevel.ERROR, "delete");
                    return createMsg().setParam(RESULT, false)
                            .setParam("error", "delete: params must be Map");
                }
                snapshot = snapshotParams((Map<?, ?>) paramsObj);
            }
            TLDBSqlCondition sqlconditon = explicitCondition
                    ? (TLDBSqlCondition) condObj
                    : ((snapshot == null || snapshot.isEmpty()) ? null
                            : TLDBUtils.makeSqlCondition(snapshot));
            if (sqlconditon == null)
                return createMsg().setParam(DB_R_RESULT, 0);
            String condition = makeSqlCondition(sqlconditon);
            String sql = "delete from [table]  " + condition;
            msg.setParam(DB_P_SQL, sql);
            // 条件参数必须写回；显式条件只用条件参数（占位符全部来自 sqlCondition，
            // 再合并 DB_P_PARAMS 原始映射会多出参数）；条件由 DB_P_PARAMS 生成时同理
            LinkedHashMap<String, Object> params;
            if (explicitCondition) {
                LinkedHashMap<String, Object> csSqlParam = sqlconditon.getSqlParam();
                params = csSqlParam != null ? csSqlParam : snapshot;
            } else {
                params = sqlconditon.getSqlParam();
            }
            msg.setParam(DB_P_PARAMS, params);
        }
        Object connObj = msg.getParam(DB_P_CONNECTION);
        Connection sharedConn = connObj instanceof Connection ? (Connection) connObj : null;
        // 非事务调用但配置了备份表（且备份表同库）：删除与备份必须共享同一事务，
        // 否则删除先自动提交、备份失败时原记录已无法恢复
        boolean localTx = deleteBackUpTable != null && sharedConn == null
                && isSameDbserver(deleteBackUpTable);
        Connection txConn = null;
        if (localTx) {
            txConn = getConnectionWithMsg(msg);
            if (txConn == null) {
                putLog("delete: 备份事务无可用连接", LogLevel.ERROR, "delete");
                return createMsg().setParam(RESULT, false).setParam("error", "delete backup no connection");
            }
            try {
                txConn.setAutoCommit(false);
            } catch (SQLException e) {
                putLog("delete: setAutoCommit failed: " + e.getMessage(), LogLevel.ERROR, "delete");
                try { txConn.close(); } catch (SQLException ignored) { }
                return createMsg().setParam(RESULT, false).setParam("error", "delete backup tx begin failed");
            }
        }
        Connection txUseConn = localTx ? txConn : sharedConn;
        boolean useSharedForBackup = deleteBackUpTable != null && txUseConn != null
                && isSameDbserver(deleteBackUpTable);
        TLMsg qreturnMsg = null;
        if (msg.parseBoolean(DB_P_RETURNRECORD, false) == true || deleteBackUpTable != null) {
            String sql = (String) msg.getParam(DB_P_SQL);
            // 大小写不敏感替换 DELETE 前缀：旧实现 replace("delete ",…) 遇到 "DELETE FROM"
            // 会原样执行删除，预查询不但没备份还提前把数据删了
            sql = sql.replaceFirst("(?i)^\\s*delete\\s+", "select * ");
            TLMsg qmsg = createMsg().setAction(DB_QUERY)
                    .setParam(DB_P_SQL, sql)
                    .copyParam(DB_P_PARAMS, msg);
            if (useSharedForBackup) {
                // 事务共享连接：备份预查询走同一连接，既能看到本事务未提交的变更，也不会关闭连接
                qmsg.setParam(DB_P_CONNECTION, txUseConn);
                qmsg.setParam(DB_P_IFCLOSECONNECTION, false);
            }
            TLDatabase.RESULT_TYPE result_type;
            Object specifiedType = msg.getParam(DB_P_RESULTTYPE);
            if (specifiedType != null)
                result_type = (TLDatabase.RESULT_TYPE) specifiedType;   // 调用方已定义结果集类型，照用
            else if (deleteBackUpTable != null)
                result_type = TLDatabase.RESULT_TYPE.MAPLIST;           // 备份表：多行删除必须全量备份
            else
                result_type = TLDatabase.RESULT_TYPE.MAP;               // deleteReturn 兼容 Map 形状
            qmsg.setParam(DB_P_RESULTTYPE, result_type);
            qreturnMsg = query(qmsg);
            if (deleteBackUpTable != null && (qreturnMsg == null
                    || (qreturnMsg.getParam(RESULT) != null && !qreturnMsg.parseBoolean(RESULT, true)))) {
                putLog("delete: 备份预查询失败，取消删除", LogLevel.ERROR, "delete");
                if (localTx) rollbackAndClose(txConn);
                return createMsg().setParam(RESULT, false).setParam("error", "delete backup query failed");
            }
        }
        Object origConn = msg.getParam(DB_P_CONNECTION);
        Object origClose = msg.getParam(DB_P_IFCLOSECONNECTION);
        if (localTx) {
            msg.setParam(DB_P_CONNECTION, txConn);
            msg.setParam(DB_P_IFCLOSECONNECTION, false);
        }
        TLMsg returnMsg;
        try {
            returnMsg = insertAndupdateAndDelete(fromWho, msg);
        } catch (RuntimeException e) {
            if (localTx) rollbackAndClose(txConn);
            throw e;
        } finally {
            if (localTx) {
                if (origConn == null) msg.removeParam(DB_P_CONNECTION);
                else msg.setParam(DB_P_CONNECTION, origConn);
                if (origClose == null) msg.removeParam(DB_P_IFCLOSECONNECTION);
                else msg.setParam(DB_P_IFCLOSECONNECTION, origClose);
            }
        }
        if(returnMsg.parseBoolean(RESULT,true)==false) {
            if (localTx) rollbackAndClose(txConn);
            return returnMsg ;
        }
        int deletedResultNumb = (int) returnMsg.getParam(DB_R_RESULT);
        if (deletedResultNumb == 0) {
            if (localTx) {
                try { txConn.commit(); } catch (SQLException ignored) { }
                try { txConn.close(); } catch (SQLException ignored) { }
            }
            return returnMsg;
        }
        if (msg.parseBoolean(DB_P_RETURNRECORD, false) == true)
            returnMsg.setParam(DB_R_RECORD, qreturnMsg == null ? null : qreturnMsg.getParam(DB_R_RESULT));
        if (deleteBackUpTable != null && qreturnMsg != null) {
            boolean backupOk = true;
            Object deletedResult = qreturnMsg.getParam(DB_R_RESULT);
            if (deletedResult instanceof Map) {
                Map<String, Object> queryResult = (Map<String, Object>) deletedResult;
                if (queryResult != null && !queryResult.isEmpty())
                    backupOk = writeBackupRow(queryResult, txUseConn, useSharedForBackup);
            } else if (deletedResult instanceof List) {
                List<Map<String, Object>> dataList = (List<Map<String, Object>>) deletedResult;
                for (Map<String, Object> data : dataList) {
                    if (!writeBackupRow(data, txUseConn, useSharedForBackup)) {
                        backupOk = false;
                        break;
                    }
                }
            }
            if (!backupOk) {
                putLog("delete: 备份表写入失败（删除已执行/事务内交由调用方回滚）", LogLevel.ERROR, "delete");
                if (localTx) rollbackAndClose(txConn);
                returnMsg.setParam(RESULT, false).setParam("error", "delete backup failed");
                return returnMsg;
            }
        }
        if (localTx) {
            try {
                txConn.commit();
            } catch (SQLException e) {
                putLog("delete: 备份事务提交失败: " + e.getMessage(), LogLevel.ERROR, "delete");
                rollbackAndClose(txConn);
                returnMsg.setParam(RESULT, false).setParam("error", "delete backup tx commit failed");
                return returnMsg;
            }
            try { txConn.close(); } catch (SQLException ignored) { }
        }
        return returnMsg;
    }

    private void rollbackAndClose(Connection c) {
        if (c == null) return;
        try { c.rollback(); } catch (SQLException ignored) { }
        try { c.close(); } catch (SQLException ignored) { }
    }

    private boolean isSameDbserver(TLBaseDataUnit other) {
        return other != null && this.dbserver != null && this.dbserver == other.dbserver;
    }

    private boolean writeBackupRow(Map<String, Object> row, Connection sharedConn, boolean useSharedConn) {
        if (row == null)
            return true;
        TLMsg imsg = createMsg().setAction(DB_INSERT).setParam(DB_P_PARAMS, new LinkedHashMap<>(row));
        if (useSharedConn) {
            // 与删除同一事务连接：外层事务回滚时备份记录一起回滚，不留脏数据
            imsg.setParam(DB_P_CONNECTION, sharedConn);
            imsg.setParam(DB_P_IFCLOSECONNECTION, false);
        }
        TLMsg backupRet = putMsg(deleteBackUpTable, imsg);
        if (backupRet == null || !backupRet.parseBoolean(RESULT, true)) {
            putLog("delete: 备份表写入失败 " + (backupRet == null ? "无响应"
                    : backupRet.getStringParam("error", "")), LogLevel.ERROR, "writeBackupRow");
            return false;
        }
        return true;
    }

    @Override
    protected TLMsg update(Object fromWho, TLMsg msg) {
        if (msg.getParam(DB_P_SQL) != null)
            return insertAndupdateAndDelete(fromWho, msg);
        TLDBSqlCondition sqlconditon = (TLDBSqlCondition) msg.getParam(DB_P_SQLCONDITION,TLDBSqlCondition.class);
        if (sqlconditon == null)
            return createMsg().setParam(RESULT,false);
        Object paramsObj = msg.getParam(DB_P_PARAMS);
        if (!(paramsObj instanceof Map) || ((Map) paramsObj).isEmpty()) {
            if (paramsObj != null && !(paramsObj instanceof Map))
                putLog("update: 参数类型不支持 " + paramsObj.getClass().getName()
                        + "（需要 Map）", LogLevel.ERROR, "update");
            return createMsg().setParam(RESULT, false).setParam("error", "update: empty params");
        }
        Map<String, Object> params = (Map<String, Object>) paramsObj;
        String condition = makeSqlCondition(sqlconditon);
        String sql = "update [table] set ";
        LinkedHashMap<String, Object> sqlParams = new LinkedHashMap<>();
        String[] dbfields = new String[params.size()];
        StringBuilder sb = new StringBuilder();
        int i = 0;
        int paramIndex = 0;
        for (String key : params.keySet()) {
            Object value = params.get(key);
            if (value instanceof TLDBFieldExpression) {
                sb.append(key);
                sb.append(" = ");
                sb.append(((TLDBFieldExpression) value).getValue());
                sb.append(",");
            } else {
                sb.append(key);
                sb.append(" = ? , ");
                // 参数键必须唯一：SET 与 WHERE 同列（set status=? where status=?）时，
                // 共用列名作 key 会让条件值覆盖 SET 值。绑定只看插入顺序，键名可任意
                sqlParams.put("set_" + (paramIndex++), value);
            }
            dbfields[i] = key;
            i++;
        }
        LinkedHashMap<String, Object> csSqlParam = sqlconditon.getSqlParam();
        if (csSqlParam != null)
            sqlParams.putAll(csSqlParam);   // 条件参数键为 pN（见 TLDBSqlCondition），与 set_N 不冲突

        // 空 params / 全字段表达式时 sb 可能为空，lastIndexOf 返回 -1 会越界
        if (sb.length() > 0) {
            int lastComma = sb.lastIndexOf(",");
            if (lastComma >= 0)
                sb.deleteCharAt(lastComma);
        }
        if (sb.length() == 0)
            return createMsg().setParam(RESULT, false).setParam("error", "update: no set fields");
        String sqlfields = sb.toString();
        sql = sql + sqlfields + condition;
        msg.setParam(DB_P_SQL, sql).setParam(DB_P_PARAMS, sqlParams).setParam(DB_P_FIELDS, dbfields);
        return insertAndupdateAndDelete(fromWho, msg);
    }

    @Override
    protected TLMsg insert(Object fromWho, TLMsg msg) {
        if (msg.getParam(DB_P_SQL) != null)
            return insertAndupdateAndDelete(fromWho, msg);
        Object datas = msg.getParam(DB_P_PARAMS);
        if (datas instanceof Map && !(datas instanceof LinkedHashMap)) {
            datas = snapshotParams((Map<?, ?>) datas);
            msg.setParam(DB_P_PARAMS, datas);
        }
        Set<String> keySet = null;
        if(datas instanceof  Map)
           keySet = ((Map)datas).keySet();
        else if( datas instanceof  List){
            List<?> list = (List<?>) datas;
            if (list.isEmpty())
                return createMsg().setParam(RESULT, false).setParam("error", "insert: empty list");
            Object first = list.get(0);
            if (!(first instanceof Map))
                return createMsg().setParam(RESULT, false).setParam("error", "insert: first element not a Map");
            keySet = ((Map) first).keySet();
        }
        else
            return createMsg().setParam(RESULT,false);
        if (keySet == null || keySet.isEmpty())
            return createMsg().setParam(RESULT, false).setParam("error", "insert: no fields");
        String[] keyArray = keySet.toArray(new String[keySet.size()]);
        String keys = StringUtils.join(keyArray, ",");
        String QuestionMark = makeQuestionMark(keyArray.length);
        StringBuilder sqlBuffer = new StringBuilder();
        sqlBuffer.append("insert into  [table] ( ");
        sqlBuffer.append(keys);
        sqlBuffer.append(" )  values( ");
        sqlBuffer.append(QuestionMark);
        sqlBuffer.append(" )");
        msg.setParam(DB_P_SQL, sqlBuffer.toString());
        return insertAndupdateAndDelete(fromWho, msg);
    }

    private Connection getConnectionWithMsg(TLMsg msg) {
        Connection wconn = (Connection) msg.getParam(DB_P_CONNECTION);
        if(wconn ==null){
            if (conn == null)
                wconn = (Connection) getConnection(null);
            else
                wconn = (Connection) conn;
        } 
        return wconn ;
    }

    protected TLMsg insertAndupdateAndDelete(Object fromWho, TLMsg msg) {
        Connection wconn =getConnectionWithMsg(msg);
        if (wconn == null) {
            putLog("数据库没有连接", LogLevel.ERROR, "insertAndupdateAndDelete");
            return createMsg().setParam(RESULT,false);
        }
        boolean isTransaction = msg.parseBoolean(DB_P_IFTRANSACTION, false);
        if (isTransaction) {
            try {
                wconn.setAutoCommit(false);
            } catch (SQLException e) {
                e.printStackTrace();
                handleWriteFailure(wconn, msg, isTransaction);
                return createMsg().setParam(RESULT, false);
            }
        }

        String sql = (String) msg.getParam(DB_P_SQL);
        sql = sql.replace("[table]", dbtable);
        QueryRunner runner = new QueryRunner();
        Object data = msg.getParam(DB_P_PARAMS);
        if (data instanceof Map && !(data instanceof LinkedHashMap)) {
            data = snapshotParams((Map<?, ?>) data);
            msg.setParam(DB_P_PARAMS, data);
        }
        putLog(sql, LogLevel.DEBUG, "insertAndupdateAndDelete");
        int sucessNumb = 0;
        if (data == null)
        {
            try {
                sucessNumb = runner.update(wconn, sql);
            } catch (SQLException e) {
                e.printStackTrace();
                putLog(sql, LogLevel.ERROR);
                handleWriteFailure(wconn, msg, isTransaction);
                return createMsg().setParam(DB_R_RESULT, 0).setParam(RESULT,false);
            }
            connClose(wconn,msg);
            return msg.setParam(DB_R_RESULT, sucessNumb).setParam(RESULT,true);
        }
        if(data instanceof LinkedHashMap)
        {
            // insertData 返回真实影响行数（<0 = 执行失败）：固定 +1 会把 0 行匹配谎报成 1
            int result= insertData( wconn, runner , (LinkedHashMap<String, Object>) data, sql);
            if(result < 0)
            {
                handleWriteFailure(wconn, msg, isTransaction);
                return createMsg().setParam(DB_R_RESULT, 0).setParam(RESULT,false);
            }
            sucessNumb += result;

        }
        else if(data instanceof List)
        {
            List<?> rows = (List<?>) data;
            List<String> firstKeys = null;
            for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
                Object rowObj = rows.get(rowIndex);
                if (!(rowObj instanceof Map)) {
                    // 旧实现直接强转 List<LinkedHashMap> → ClassCastException
                    putLog("insert: List 元素不是 Map（" +
                            (rowObj == null ? "null" : rowObj.getClass().getName()) + "），拒绝写入",
                            LogLevel.ERROR, "insert");
                    handleWriteFailure(wconn, msg, isTransaction);
                    return createMsg().setParam(DB_R_RESULT, sucessNumb).setParam(RESULT, false);
                }
                LinkedHashMap<String, Object> item = snapshotParams((Map<?, ?>) rowObj);
                List<String> rowKeys = new ArrayList<>(item.keySet());
                if (firstKeys == null)
                    firstKeys = rowKeys;
                else if (!firstKeys.equals(rowKeys)) {
                    // SQL 列顺序取自首行、参数按各行键顺序绑定：顺序不一致会插错列。
                    // 契约要求各行 LinkedHashMap 键顺序一致，这里只做校验不改变绑定方式
                    putLog("insert: 第 " + rowIndex + " 行键顺序与首行不一致（" + rowKeys
                            + " vs " + firstKeys + "），拒绝写入", LogLevel.ERROR, "insert");
                    handleWriteFailure(wconn, msg, isTransaction);
                    return createMsg().setParam(DB_R_RESULT, sucessNumb).setParam(RESULT, false);
                }
                int result = insertData( wconn, runner , item, sql);
                if(result < 0)
                {
                    handleWriteFailure(wconn, msg, isTransaction);
                    return createMsg().setParam(DB_R_RESULT, sucessNumb).setParam(RESULT,false);
                }
                sucessNumb += result;
            }
        }
        else {
            putLog("insert: 参数类型不支持 "
                    + (data == null ? "null" : data.getClass().getName())
                    + "（需要 Map/List<Map>）", LogLevel.ERROR, "insert");
            handleWriteFailure(wconn, msg, isTransaction);
            return createMsg().setParam(DB_R_RESULT, 0).setParam(RESULT, false);
        }
        if (isTransaction) {
            // 事务模式下：不关闭连接，将连接放入 msg 返回给调用方
            msg.setParam(DB_R_CONN, wconn);
            // 调用方要求关闭事务连接 = 放弃未提交事务：显式 rollback 并留痕（别依赖驱动的隐式行为）
            if (msg.parseBoolean(DB_P_IFCLOSECONNECTION, true)) {
                try { wconn.rollback(); } catch (SQLException ignored) {}
                putLog("事务连接未提交即关闭，已显式回滚（事务边界应走 startTranscation）",
                        LogLevel.WARN, "insertAndupdateAndDelete");
                connClose(wconn, msg);
                // 已回滚 = 写入被丢弃：不能返回 RESULT=true 谎报成功
                return msg.setParam(DB_R_RESULT, 0).setParam(RESULT, false)
                        .setParam("error", "transaction rolled back on close");
            }
        } else {
            connClose(wconn, msg);
        }

        return msg.setParam(DB_R_RESULT, sucessNumb).setParam(RESULT, true);
    }

    /**
     * 写入失败收口：只关闭调用方允许关闭的连接（自建连接）；事务/调用方共享连接
     * （ifCloseConnection=false）保持打开交由调用方 rollback/重试，且不改写调用方消息。
     */
    private void handleWriteFailure(Connection wconn, TLMsg msg, boolean isTransaction) {
        if (msg.parseBoolean(DB_P_IFCLOSECONNECTION, true)) {
            if (isTransaction) {
                try { wconn.rollback(); } catch (SQLException ignored) {}
            }
            connClose(wconn, msg);
        } else {
            msg.setParam(DB_R_CONN, wconn);
        }
    }
    /**
     * @return 实际影响行数；执行失败返回 -1（旧实现丢弃返回值、调用方固定 +1，
     *         0 行匹配也谎报成 1 行）
     */
    private int insertData(Connection wconn,QueryRunner runner ,LinkedHashMap<String,Object> data,String sql){
        Object[] sqlParams = new Object[data.size()];
         int i = 0;
        for (String key : data.keySet()) {
            sqlParams[i] = data.get(key);
            i++;
        }
        try {
            return runner.update(wconn, sql, sqlParams);
        } catch (SQLException e) {
            e.printStackTrace();
            putLog(sql, LogLevel.ERROR);
            return -1 ;
        }
    }

    protected void connClose(Connection conn, TLMsg msg) {
        if (msg.parseBoolean(DB_P_IFCLOSECONNECTION, true) == true) {
            try {
                if (conn != null && !conn.isClosed()) {
                    conn.close();
                }
            } catch (SQLException e) {
                putLog("connClose error: " + e.getMessage(), LogLevel.WARN);
            }
            // 关掉的是 openConn 建立的长连接时，字段必须同步置空：
            // 旧实现字段仍持有已关闭连接，后续操作持续失败
            if (this.conn == conn)
                this.conn = null;
        } else {
            // 不关闭连接，返回给调用方
            msg.setParam(DB_R_CONN, conn);
        }
    }

    protected void readconnClose(Connection readconn, TLMsg msg) {
        if (msg.parseBoolean(DB_P_IFCLOSECONNECTION, true) == true) {
            try {
                if (readconn != null && !readconn.isClosed()) {
                    readconn.close();
                }
            } catch (SQLException e) {
                putLog("readconnClose error: " + e.getMessage(), LogLevel.WARN);
            }
            if (this.readconn == readconn)
                this.readconn = null;
        }
    }

    protected String makeSqlCondition(TLDBSqlCondition sqlconditon) {
        if (sqlconditon ==null )
            return "" ;
        StringBuilder csb = new StringBuilder();
        csb.append(" where ");
        csb.append(sqlconditon.getSqlCondition());
        return csb.toString();
    }

    protected String makeSqlField(Object fields) {
        if (fields == null)
            return " * ";
        if (fields instanceof String[])
            return StringUtils.join((String[]) fields, ",");
        if (fields instanceof String)
            return (String) fields;
        if (fields instanceof java.util.Collection) {
            StringBuilder sb = new StringBuilder();
            for (Object f : (java.util.Collection<?>) fields) {
                if (sb.length() > 0) sb.append(",");
                sb.append(f);
            }
            return sb.length() == 0 ? " * " : sb.toString();
        }
        putLog("makeSqlField: unsupported type " + fields.getClass().getName(),
                LogLevel.WARN, "makeSqlField");
        return " * ";
    }

    public static String makeQuestionMark(int number) {
        if (number <= 0)
            return "";          // 原来 number=0 时 deleteCharAt(-1) 抛 StringIndexOutOfBoundsException
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < number; ++i) {
            sb.append("?,");
        }
        sb.deleteCharAt(sb.lastIndexOf(","));
        return sb.toString();
    }

    public List<ColumnModel> getTableStructure() {
        if (columnModelList == null || columnModelList.isEmpty())
            columnModelList = getTableStructureFromDB();
        return columnModelList;
    }

    protected List<ColumnModel> getTableStructureFromDB() {
        List<ColumnModel> columnModelList = new ArrayList<ColumnModel>();
        Connection connection = null;
        ResultSet columnSet = null;
        try {
            //TODO 表相关
            //ResultSet tableSet = metaData.getTables(null, "%",tableName,new String[]{"TABLE"});
            //TODO 字段相关
            connection = (Connection) getConnection(null);
            if (connection == null)
                return null;
            DatabaseMetaData metaData = connection.getMetaData();
            // schemaPattern 传 "%" 在 MySQL（schema=null）匹配不到、在 PG 会跨 schema：
            // 用当前 catalog + 不限定 schema，取本库同名表的列
            // 第三参是表名**模式**：`_`/`%` 是通配符（t_data 会匹配 t1data），
            // 必须按驱动声明的转义符转义，否则列结构会混入同名模式的其他表
            columnSet = metaData.getColumns(connection.getCatalog(), null,
                    TLDatabase.escapeSearchPattern(metaData, dbtable), "%");
            ColumnModel columnModel = null;
            while (columnSet.next()) {
                columnModel = new ColumnModel();
                columnModel.setColumnName(columnSet.getString("COLUMN_NAME"));
                columnModel.setColumnSize(columnSet.getInt("COLUMN_SIZE"));
                columnModel.setDataType(columnSet.getString("DATA_TYPE"));
                columnModel.setRemarks(columnSet.getString("REMARKS"));
                columnModel.setTypeName(columnSet.getString("TYPE_NAME"));
                columnModel.setColumnDef(columnSet.getString("COLUMN_DEF"));
                String typeName = columnModel.getTypeName();
                String columnClassName = ColumnTypeEnum.getColumnTypeEnumByDBType(typeName);
                String fieldName = getFieldName(columnModel.getColumnName());
                String fieldType;
                if (!columnClassName.isEmpty()) {
                    try {
                        Class<?> fieldTypeClass = Class.forName(columnClassName);
                        fieldType = fieldTypeClass.getSimpleName();
                    } catch (Exception e) {
                        fieldType = "";
                    }
                } else
                    fieldType = "";
                columnModel.setFieldName(fieldName);
                columnModel.setColumnClassName(columnClassName);
                columnModel.setFieldType(fieldType);
                columnModelList.add(columnModel);
                //System.out.println(columnModel.toString());
            }
        } catch (Exception e) {
            e.printStackTrace();
            return null;
        } finally {
            // 显式关闭 ResultSet：Oracle 等驱动下游标不会随 connection.close 立即回收
            if (columnSet != null) {
                try { columnSet.close(); } catch (SQLException ignored) {}
            }
            if (connection != null) {
                try { connection.close(); } catch (Exception ignored) {}
            }
        }

        return columnModelList;
    }
    /**
     * 将数据库字段转换成bean属性
     *
     * @param columnName
     * @return
     */
    private String getFieldName(String columnName) {
        char[] columnCharArr = columnName.toLowerCase().toCharArray();
        StringBuilder sb = new StringBuilder();
        int ad = -1;
        for (int i = 0; i < columnCharArr.length; i++) {
            char cur = columnCharArr[i];
            if (cur == '_') {
                ad = i;
            } else {
                if ((ad + 1) == i && ad != -1) {
                    sb.append(Character.toUpperCase(cur));
                } else {
                    sb.append(cur);
                }
                ad = -1;
            }
        }
        return sb.toString();
    }

    /**
     * 列模型
     *
     * @author LUSHUIFA
     */
    public class ColumnModel {
        private String columnName;
        private String dataType;
        private String typeName;
        private String columnClassName;
        private String fieldName;
        private String fieldType;
        private int columnSize;
        private String columnDef;
        private String remarks;

        public String getColumnName() {
            return columnName;
        }

        public void setColumnName(String columnName) {
            this.columnName = columnName;
        }

        public String getDataType() {
            return dataType;
        }

        public void setDataType(String dataType) {
            this.dataType = dataType;
        }

        public String getTypeName() {
            return typeName;
        }

        public void setTypeName(String typeName) {
            this.typeName = typeName;
        }

        public int getColumnSize() {
            return columnSize;
        }

        public void setColumnSize(int columnSize) {
            this.columnSize = columnSize;
        }

        public String getRemarks() {
            return remarks;
        }

        public void setRemarks(String remarks) {
            this.remarks = remarks;
        }

        @Override
        public String toString() {
            return "ColumnModel [columnName=" + columnName + ", dataType="
                    + dataType + ", typeName=" + typeName + ", columnClassName="
                    + columnClassName + ", fieldName=" + fieldName + ", fieldType="
                    + fieldType + ", columnSize=" + columnSize + ", columnDef="
                    + columnDef + ", remarks=" + remarks + "]";
        }

        public String getColumnDef() {
            return columnDef;
        }

        public void setColumnDef(String columnDef) {
            this.columnDef = columnDef;
        }

        public String getColumnClassName() {
            return columnClassName;
        }

        public void setColumnClassName(String columnClassName) {
            this.columnClassName = columnClassName;
        }

        public String getFieldName() {
            return fieldName;
        }

        public void setFieldName(String fieldName) {
            this.fieldName = fieldName;
        }

        public String getFieldType() {
            return fieldType;
        }

        public void setFieldType(String fieldType) {
            this.fieldType = fieldType;
        }

    }

    /**
     * 数据库类型枚举
     *
     * @author LUSHUIFA
     */
    public enum ColumnTypeEnum {
        CHAR("CHAR", "java.lang.String"),
        VARCHAR("VARCHAR", "java.lang.String"),
        TEXT("TEXT", "java.lang.String"),
        DATE("DATE", "java.sql.Date"),
        BIT("BIT", "java.lang.Boolean"),
        DATETIME("DATETIME", "java.sql.Timestamp"),
        INT("INT", "java.lang.Integer"),
        SMALLINT("SMALLINT", "java.lang.Integer"),
        TINYINT("TINYINT", "java.lang.Integer"),
        MEDIUMINT("MEDIUMINT", "java.lang.Integer"),
        BIGINT("BIGINT", "java.lang.Long"),
        DECIMAL("DECIMAL", "java.math.BigDecimal"),
        NUMERIC("NUMERIC", "java.math.BigDecimal"),
        FLOAT("FLOAT", "java.lang.Float"),
        DOUBLE("DOUBLE", "java.lang.Double"),
        MEDIUMTEXT("MEDIUMTEXT", "java.lang.String"),
        BOOLEAN("BOOLEAN", "java.lang.Boolean"),
        BOOL("BOOL", "java.lang.Boolean"),
        // Oracle NUMBER 是任意精度定点数，Double 会丢精度
        NUMBER("NUMBER", "java.math.BigDecimal"),
        // Oracle / PostgreSQL 常见类型
        VARCHAR2("VARCHAR2", "java.lang.String"),
        NVARCHAR("NVARCHAR", "java.lang.String"),
        NVARCHAR2("NVARCHAR2", "java.lang.String"),
        CLOB("CLOB", "java.lang.String"),
        NCLOB("NCLOB", "java.lang.String"),
        TIMESTAMP("TIMESTAMP", "java.sql.Timestamp"),
        UUID("UUID", "java.lang.String");

        private String dbType;
        private String javaType;

        ColumnTypeEnum(String dbType, String javaType) {
            this.dbType = dbType;
            this.javaType = javaType;
        }

        public static String getColumnTypeEnumByDBType(String dbType) {
            if (dbType == null)
                return "";
            for (ColumnTypeEnum columnTypeEnum : ColumnTypeEnum.values()) {
                // 大小写敏感会让小写 type_name（PG/SQLite）全部落空
                if (columnTypeEnum.getDbType().equalsIgnoreCase(dbType)) {
                    return columnTypeEnum.getJavaType();
                }
            }
            return "";
        }

        public String getDbType() {
            return dbType;
        }

        public void setDbType(String dbType) {
            this.dbType = dbType;
        }

        public String getJavaType() {
            return javaType;
        }

        public void setJavaType(String javaType) {
            this.javaType = javaType;
        }
    }

}
