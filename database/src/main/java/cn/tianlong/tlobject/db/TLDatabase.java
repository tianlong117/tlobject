package cn.tianlong.tlobject.db;

import cn.tianlong.tlobject.base.*;
import cn.tianlong.tlobject.cache.TLBaseCache;
import cn.tianlong.tlobject.db.dbdata.BeanTable;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.utils.TLDataUtils;
import cn.tianlong.tlobject.utils.TLMsgUtils;
import org.apache.commons.dbutils.QueryRunner;
import org.apache.commons.dbutils.ResultSetHandler;
import org.apache.commons.dbutils.handlers.*;
import org.xmlpull.v1.XmlPullParser;

import java.sql.*;
import java.lang.reflect.Array;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;


/**
 * 创建日期：2018/3/21 on 8:48
 * 描述:
 * 作者:tianlong
 */

public class TLDatabase extends TLBaseModule {
    protected String dbPackageName;
    private final static String prefixTable = "table_";
    private final static String prefixBeanTable = "bean_";
    private final static String prefixTrigger = "trigger_";
    private final static String prefixView = "view_";
    private final static String prefixServer = "server_";
    protected int cacheExptime=1;
    protected HashMap<String, HashMap<String, String>> dbservers;
    protected HashMap<String, HashMap<String, String>> tables;
    protected HashMap<String, HashMap<String, String>> views;
    protected HashMap<String, HashMap<String, String>> triggers;
    /** 运行时创建的表（copyTable 等）与配置解耦：配置 map 只读，不再被运行时写入 */
    protected final Map<String, HashMap<String, String>> runtimeTables = new java.util.concurrent.ConcurrentHashMap<>();
    protected volatile Map<String, Object> dbObjs = new java.util.concurrent.ConcurrentHashMap<>();
    /** 懒创建模块的按 key 锁（避免同一表/视图/触发器被并发创建两次） */
    protected final java.util.concurrent.ConcurrentHashMap<String, Object> dbLocks = new java.util.concurrent.ConcurrentHashMap<>();
    protected HashMap<String, String> triggerName = new HashMap<>();

    public TLDatabase() {
        super();
    }

    public TLDatabase(String name) {
        super(name);
    }

    public TLDatabase(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }

    @Override
    protected Object setConfig() {
        myConfig config = new myConfig(configFile,moduleFactory.getConfigDir());
        mconfig = config;
        super.setConfig();
        dbservers = config.getDBservers();
        tables = config.getTables();
        views = config.getViews();
        triggers = config.getTriggers();
        return config;
    }
    @Override
    protected void setModuleParams() {
        if (params != null) {
            if (params.get("dbPackageName") != null)
                dbPackageName = params.get("dbPackageName");
        }
    }

    @Override
    protected TLBaseModule init() {
        triggerName.put("beforeTrigger", MODULE_ADDBEFOREMSG);
        triggerName.put("afterTrigger", MODULE_ADDAFTERMSG);
        Boolean initSucessed =initDbServer();
        if(initSucessed ==false)
            return null ;
        return  this ;
    }

    private Boolean initDbServer() {
        if (dbservers == null || dbservers.isEmpty())
            return true;                 // 未配置 <dbservers>
        for(String serverName :dbservers.keySet()){
            HashMap<String, String> config =dbservers.get(serverName) ;
            if(config !=null && config.get("statup")!=null && Boolean.parseBoolean(config.get("statup"))==true)
            {
                TLBaseModule serverModule =createDbServer(serverName,config);
                if(serverModule ==null)
                    return false ;
            }
        }
        return true ;
    }

    private TLBaseModule createDbServer(String serverName, HashMap<String,String> config) {
        String sameClassAs= (config !=null )?config.get(MODULE_SameClassAs):DEFAULTDBSERVERMODULE;
        TLBaseModule serverobj;
        if(sameClassAs.indexOf("@") >0){
            String[] array =TLDataUtils.splitStrToArray(sameClassAs,"@");
            if(array.length !=3)
                return null;
            TLMsg msg =createMsg().setAction(DB_GETSERVER).setParam(DB_P_SERVERNAME,array[0]);
            String database =array[1]+"@"+array[2];
            TLMsg returnMsg =putMsg(database,msg);
            // putMsg 返回 null 时不能直接解引用
            serverobj = (returnMsg == null) ? null : (TLBaseModule) returnMsg.getParam(INSTANCE);
        }
        else
            serverobj =  (TLBaseModule)getModule( serverName,sameClassAs,false,false,config) ;
         if(serverobj != null)
          dbObjs.put(prefixServer+serverName, serverobj);
       return serverobj ;
    }

    @Override
    public void runStartMsg() {
        if (!initTable())
            putLog("initTable 有失败项（见上方建表/建模块日志）", LogLevel.ERROR, "runStartMsg");
        super.runStartMsg();
    }

    protected Boolean initTable() {
        boolean result =true;
        if (tables == null || tables.isEmpty())
            return true;                 // 未配置 <tables>：不是错误（可能只用裸 SQL）
        for(String tableName :tables.keySet())
        {
            HashMap<String, String> cfg =tables.get(tableName) ;
            if (cfg == null) continue;
            HashMap<String, String> tableparams = new HashMap<>(cfg);   // 副本，makeTable 不污染配置
            if( TLDataUtils.parseBoolean(tableparams.get("statup"),true))
            {
                TLBaseModule tableModule =  makeTable(tableName,tableparams);
                if(tableModule ==null)
                    result =false ;
                String ifCreate =TLDataUtils.parseString(tableparams.get("ifCreate"),"");
                if(ifCreate.equals("create") || ifCreate.equals("reCreate") || ifCreate.equals("copy"))
                {
                    // 物理表名 dbtable 缺省 = 逻辑表名（与 TLBaseDataUnit 的默认一致）：
                    // 未配置 dbtable 时不能跳过建表（1215-1 改造把它裹进 if 里，导致无 dbtable 的配置不再建表）
                    String dbtable=tableparams.get("dbtable");
                    if(dbtable ==null || dbtable.isEmpty())
                        dbtable = tableName;
                    if (!createTable(dbtable, tableparams))
                        result = false;
                }
            }
        }
        return result ;
    }

    private boolean createTable(String tableName, HashMap<String, String> tableparams) {
        boolean result =false ;
        String ifCreate =TLDataUtils.parseString(tableparams.get("ifCreate"),"");
        String dbserver =tableparams.get("dbserver");
        if(dbserver==null || dbserver.isEmpty())
            dbserver=params.get("defaultDBserver") ;
        if( ifCreate.equals("reCreate"))
        {
            String deletesql ="drop table if exists " +tableName  ;
            result=prepareCall(dbserver,deletesql);
            if (!result) {
                // drop 失败不能再被后续 create if not exists 的成功覆盖：旧表/旧数据仍在
                putLog("删除旧表失败，终止 reCreate: " + tableName, LogLevel.ERROR, "createTable");
                return false;
            }
        }
        if( ifCreate.equals("copy")){
            String copyTable = tableparams.get(DB_P_COPYTABLE);
            // 新表也可能逻辑名≠物理名：建表用 dbtable
            String newDbTable = tableparams.get("dbtable");
            if (newDbTable == null || newDbTable.isEmpty())
                newDbTable = tableName;
            result= createDBtableFromCopy(newDbTable,copyTable,dbserver);
        }
        else {
            String createSql = tableparams.get("createSql");
            if(createSql!=null && !createSql.isEmpty()) {
                if (!isTableExistInDb(dbserver, tableName)) {
                    result = prepareCall(dbserver, createSql);
                } else {
                    putLog("表已存在，跳过创建: " + tableName, LogLevel.DEBUG);
                    result = true;
                }
            }
            else {
                String fields =tableparams.get("fields");
                if(fields!=null && !fields.isEmpty())
                {
                    String dbtable =tableparams.get("dbtable");
                    if (dbtable == null || dbtable.isEmpty())
                        dbtable = tableName;
                    createSql ="CREATE TABLE IF NOT EXISTS "  +dbtable
                            +" ( "
                            +fields
                            +" ) " ;
                    result= prepareCall(dbserver,createSql);
                }
            }
        }
        if(result)
            putLog("表创建成功: "+tableName, LogLevel.DEBUG);
        else
            putLog("表创建失败: "+tableName, LogLevel.ERROR);
        return result ;
    }

    /** JDBC metadata 搜索模式的通配符转义（getSearchStringEscape 由驱动定义，通常为 "\"）。 */
    static String escapeSearchPattern(DatabaseMetaData metaData, String value) {
        if (value == null)
            return null;
        String escape;
        try {
            escape = metaData.getSearchStringEscape();
        } catch (SQLException e) {
            escape = "\\";
        }
        if (escape == null || escape.isEmpty())
            escape = "\\";
        return value.replace(escape, escape + escape)
                .replace("_", escape + "_")
                .replace("%", escape + "%");
    }

    private boolean isTableExistInDb(String dbserver, String tableName) {
        Connection conn = getConnection(dbserver);
        if (conn == null)
            return false;
        java.sql.ResultSet tables = null;
        try {
            DatabaseMetaData meta = conn.getMetaData();
            tables = meta.getTables(null, null, tableName, null);
            return tables.next();
        } catch (SQLException e) {
            return false;
        } finally {
            // 原来只有成功路径 conn.close()，异常路径直接 return false → 连接泄漏（ResultSet 也从没关过）
            if (tables != null) {
                try { tables.close(); } catch (SQLException ignored) {}
            }
            try { conn.close(); } catch (SQLException ignored) {}
        }
    }

    private Boolean prepareCall(String dbserver, String sql) {
        Connection rconn = getConnection(dbserver);
        if (rconn == null) {
            putLog("数据库没有连接", LogLevel.ERROR);
            return false;
        }
        Boolean result = false;
        // 异常路径也必须关 Statement/Connection：原来 execute 抛异常时两者都跳过 → 每次都泄漏一条连接
        try (java.sql.Statement stmt = rconn.createStatement()) {
            stmt.execute(sql);
            result = true;
            putLog(dbserver+" sql成功执行： "+sql, LogLevel.DEBUG);
        } catch (SQLException e) {
            putLog(dbserver+" sql执行失败： "+sql, LogLevel.ERROR);
            putLog(e, LogLevel.ERROR, "prepareCall");
        } finally {
            try { rconn.close(); } catch (SQLException ignored) {}
        }
        return result;
    }
    
    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = null;
        switch (msg.getAction()) {
            case DB_GETCONN:
                returnMsg = getConnection(fromWho, msg);
                break;
            case "getDbserverParams":
                returnMsg = getDbserverParams(fromWho, msg);
                break;
            case "getDbTriggerParams":
                returnMsg = getDbTriggerParams(fromWho, msg);
                break;
            case DB_GETTABLEPARAMS:
                returnMsg = getTableParams(fromWho, msg);
                break;
            case "getViewParams":
                returnMsg = getViewParams(fromWho, msg);
                break;
            case DB_CREATETABLE:
                returnMsg = createTable(fromWho, msg);
                break;
            case DB_GETSERVER:
                returnMsg = getServer(fromWho, msg);
                break;
            case DB_GETTABLE:
                returnMsg = getTable(fromWho, msg);
                break;
            case DB_GETBEANTABLE:
                returnMsg = getBeanTable(fromWho, msg);
                break;
            case DB_GETVIEW:
                returnMsg = getViews(fromWho, msg);
                break;
            case DB_FIND:
            case DB_FINDALL:
            case DB_TOTAL:
            case DB_QUERY:
            case DB_DELETE:
            case DB_INSERT:
            case DB_UPDATE:
            case DB_BATCH:
            case DB_EXECQUERY:
                returnMsg = execQuery(fromWho, msg);
                break;
            case DB_ISTABLEEXIST:
                returnMsg = isTableExist(fromWho, msg);
                break;
            case DB_STARTTRANSACTION:
                try {
                    returnMsg = startTranscation(fromWho, msg);
                } catch (SQLException e) {
                    e.printStackTrace();
                    return createMsg().setParam(RESULT,false);
                }
                break;
            default:
                returnMsg = null;
        }
        return returnMsg;
    }

    private TLMsg isTableExist(Object fromWho, TLMsg msg) {
        String tableName = msg.getStringParam(DB_P_TABLENAME,"");
        if(tableName.isEmpty())
            return createMsg().setParam(RESULT,false);
        String dbserver = msg.getStringParam(DB_DBSERVER,"");
        if (dbserver == null || dbserver.isEmpty())
        {
            HashMap<String, String> tableparams = (tables != null) ? tables.get(tableName) : null;
            if (tableparams == null)
                tableparams = runtimeTables.get(tableName);
            if (tableparams != null)
                dbserver = tableparams.get("dbserver");
            if (dbserver == null || dbserver.isEmpty())
                dbserver = params.get("defaultDBserver");
        }
        if(dbserver==null || dbserver.isEmpty())
            dbserver = params.get("defaultDBserver");
        // 表存在性检查必须查物理表名 dbtable（逻辑名≠物理名时旧实现恒返回 false）
        HashMap<String, String> tp = (tables != null) ? tables.get(tableName) : null;
        if (tp == null) tp = runtimeTables.get(tableName);
        String physicalTable = tp != null ? tp.get("dbtable") : null;
        if (physicalTable == null || physicalTable.isEmpty())
            physicalTable = tableName;
        boolean result =isTableExistInDb( dbserver, physicalTable);
        if(result ==true)
            return createMsg().setParam(RESULT,true);
        String sql =msg.getStringParam(DB_P_SQL,"");
        if(sql ==null || sql.isEmpty())
            return createMsg().setParam(RESULT,result);
        Connection conn = getConnection(dbserver);
        if (conn == null) {
            putLog("数据库没有连接", LogLevel.ERROR);
            return createMsg().setParam(RESULT, false);
        }
        try (Statement stmt = conn.createStatement()) {
            stmt.execute(sql);
            result = true;
        } catch (SQLException e) {
            result = false;
            putLog("isTableExist 执行 SQL 失败: " + sql + " err=" + e.getMessage(), LogLevel.ERROR);
        } finally {
            try { conn.close(); } catch (SQLException ignored) { }
        }
        return createMsg().setParam(RESULT,result);
    }

    /**
     事务模式下调用：

     java
     // 构建消息列表
     ArrayList<TLMsg> msgList = new ArrayList<>();
     msgList.add(createMsg()
     .setAction(DB_INSERT)
     .setParam(DB_P_TABLENAME, "user")
     .setParam(DB_P_PARAMS, userData));
     msgList.add(createMsg()
     .setAction(DB_UPDATE)
     .setParam(DB_P_TABLENAME, "account")
     .setParam(DB_P_PARAMS, accountData));

     // 开启事务
     TLMsg txMsg = createMsg()
     .setAction(DB_STARTTRANSACTION)
     .setParam(DB_P_MSGLIST, msgList);

     TLMsg result = putMsg(DEFAULTDATABASE, txMsg);
     boolean success = result.parseBoolean(RESULT, false);
     */
    private TLMsg startTranscation(Object fromWho, TLMsg msg) throws SQLException {
        ArrayList<TLMsg> msgList = (ArrayList<TLMsg>) msg.getListParam(DB_P_MSGLIST, null);
        if (msgList == null || msgList.isEmpty()) {
            return createMsg().setParam(RESULT, false);
        }

        // 1) 先确认所有操作落在同一个 dbserver：跨库用一条连接保证不了原子性，
        //    直接拒绝而不是"每个操作一条连接再逐个 commit"的伪原子
        String dbserver = null;
        for (TLMsg uMsg : msgList) {
            String tableName = uMsg.getStringParam(DB_P_TABLENAME, "");
            if (tableName.isEmpty()) {
                return createMsg().setParam(RESULT, false).setParam("error", "no tableName");
            }
            String ds = resolveDbserver(tableName);
            if (ds == null || ds.isEmpty()) {
                return createMsg().setParam(RESULT, false)
                        .setParam("error", "no dbserver for table " + tableName);
            }
            if (dbserver == null)
                dbserver = ds;
            else if (!dbserver.equals(ds)) {
                return createMsg().setParam(RESULT, false)
                        .setParam("error", "跨 dbserver 事务不支持: " + dbserver + " vs " + ds);
            }
        }

        // 2) 一条连接贯穿所有操作：失败统一 rollback，成功一次 commit
        Connection conn = getConnection(dbserver);
        if (conn == null) {
            return createMsg().setParam(RESULT, false).setParam("error", "no connection");
        }
        boolean oldAutoCommit = true;
        try {
            oldAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            for (int i = 0; i < msgList.size(); i++) {
                TLMsg uMsg = msgList.get(i);
                TLMsg tMsg = new TLMsg().copyFrom(uMsg);

                String tableName = tMsg.getStringParam(DB_P_TABLENAME, "");
                TLMsg tableMsg = getTable(this, tMsg);
                TLBaseModule table = (TLBaseModule) tableMsg.getParam(INSTANCE);
                if (table == null) {
                    conn.rollback();
                    putLog("table not found: " + tableName, LogLevel.ERROR, "startTranscation");
                    return createMsg().setParam(RESULT, false).setParam("number", i)
                            .setParam("error", "table not found: " + tableName);
                }

                // 共享连接（表模块优先用消息里的 DB_P_CONNECTION）
                tMsg.setParam(DB_P_CONNECTION, conn);
                tMsg.setParam(DB_P_IFTRANSACTION, true);
                tMsg.setParam(DB_P_IFCLOSECONNECTION, false);
                tMsg.removeParam(DB_P_TABLENAME);

                TLMsg returnMsg = putMsg(table, tMsg);
                if (returnMsg == null || !returnMsg.parseBoolean(RESULT, true)) {
                    conn.rollback();
                    return createMsg().setParam(RESULT, false)
                            .setParam("number", i)
                            .setParam("error", returnMsg == null ? "no reply" : returnMsg.getStringParam("error", ""));
                }
            }
            conn.commit();
            return createMsg().setParam(RESULT, true);
        } catch (Exception e) {
            try { conn.rollback(); } catch (SQLException ignored) {}
            putLog("transaction error: " + e.getMessage(), LogLevel.ERROR, "startTranscation");
            return createMsg().setParam(RESULT, false).setParam("error", e.getMessage());
        } finally {
            try { conn.setAutoCommit(oldAutoCommit); } catch (SQLException ignored) {}
            try { conn.close(); } catch (SQLException ignored) {}
        }
    }

    /** 表所属 dbserver：表配置（含运行时表）的 dbserver，缺省回落到 defaultDBserver */
    private String resolveDbserver(String tableName) {
        HashMap<String, String> tp = (tables != null) ? tables.get(tableName) : null;
        if (tp == null)
            tp = runtimeTables.get(tableName);
        String ds = tp != null ? tp.get("dbserver") : null;
        if (ds == null || ds.isEmpty())
            ds = params.get("defaultDBserver");
        return ds;
    }

    private String selectDbServer(TLMsg msg){
        String dbserver = msg.getStringParam(DB_P_SERVERNAME,"");
        if (dbserver == null || dbserver.isEmpty())
            dbserver = params.get("defaultDBserver");
        return dbserver ;
    }
    private TLMsg createTable(Object fromWho, TLMsg msg) {
        String dbserver =msg.getStringParam(DB_DBSERVER,"");
        String sql =msg.getStringParam(DB_P_SQL,"");
        if(sql !=null && !sql.isEmpty())
        {
            if(dbserver==null || dbserver.isEmpty())
                dbserver=params.get("defaultDBserver") ;
            Boolean result = prepareCall(dbserver,sql)  ;
            return createMsg().setParam(DB_R_RESULT, result);
        }
        String tablename =  msg.getStringParam(DB_P_TABLENAME,null) ;
        if(tablename == null || tablename.isEmpty())
            return createMsg().setParam(DB_R_RESULT, false);
        String copyTable = msg.getStringParam(DB_P_COPYTABLE,null);
        if(copyTable ==null || copyTable.isEmpty())
            return createMsg().setParam(DB_R_RESULT, false);
        if(dbserver==null || dbserver.isEmpty()) {
            HashMap<String, String> tableparams = (tables != null) ? tables.get(copyTable) : null;
            if (tableparams == null)
                tableparams = runtimeTables.get(copyTable);
            if (tableparams == null)
                return createMsg().setParam(DB_R_RESULT, false)
                        .setParam("error", "copy table not found: " + copyTable);
            dbserver = tableparams.get("dbserver");
            if (dbserver == null || dbserver.isEmpty())
                dbserver = params == null ? null : params.get("defaultDBserver");
        }
        if (dbserver == null || dbserver.isEmpty())
            return createMsg().setParam(DB_R_RESULT, false).setParam("error", "no dbserver");
        Boolean result = createDBtableFromCopy(tablename, copyTable, dbserver);
        return createMsg().setParam(DB_R_RESULT, result);
    }

    private Boolean createDBtableFromCopy(String tablename, String copyTable, String dbserver) {
        // LIKE 必须跟源表的**物理名 dbtable**：配置名（逻辑名）与物理表名不一定相同，
        // 旧实现用逻辑名会复制错表或直接失败
        HashMap<String, String> src = (tables != null) ? tables.get(copyTable) : null;
        if (src == null)
            src = runtimeTables.get(copyTable);
        String srcDbTable = (src != null) ? src.get("dbtable") : null;
        if (srcDbTable == null || srcDbTable.isEmpty())
            srcDbTable = copyTable;
        String sql = "CREATE  TABLE IF NOT EXISTS " + tablename + " LIKE " + srcDbTable;
          return  prepareCall(dbserver,sql)  ;
    }

    private TLMsg execQuery(Object fromWho, TLMsg msg) {
        TLBaseModule tableobj =null ;
        String tablename = msg.getStringParam(DB_P_TABLENAME,"");
        if (!tablename.isEmpty())
           {
               tableobj = getTable(tablename,msg);
               msg.removeParam(DB_P_TABLENAME);
           }
        else {
            String viewName = msg.getStringParam(DB_P_VIEWNAME,"");
            if(!viewName.isEmpty()) {
               tableobj = (TLBaseModule) dbObjs.get(prefixView+viewName);
               if (tableobj == null) {
                   // 视图尚未实例化：先实例化；失败必须显式报错，
                   // 不能静默落穿到裸 SQL（旧行为：没有 SQL 时执行 null 语句，有 SQL 时绕过视图）
                   TLMsg vmsg = putMsg(this, createMsg().setAction(DB_GETVIEW)
                           .setParam(DB_P_VIEWNAME, viewName));
                   tableobj = (vmsg == null) ? null : (TLBaseModule) vmsg.getParam(INSTANCE);
               }
               if (tableobj == null) {
                   putLog("view 不可用: " + viewName, LogLevel.ERROR, "execQuery");
                   return createMsg().setParam(RESULT, false)
                           .setParam("error", "view not available: " + viewName);
               }
            }
        }
        if (tableobj != null)
           return   putMsg(tableobj,msg) ;
        String dbserver =selectDbServer(msg);
        Object resultType = msg.getParam(DB_P_RESULTTYPE);
        RESULT_TYPE sqlResultType =getResultType(resultType);
        String action = msg.getAction();
        Object rawParamsObj = msg.getParam(DB_P_PARAMS);
        LinkedHashMap<String, Object> sqlParamsMap = null;
        if (rawParamsObj != null) {
            if (!(rawParamsObj instanceof Map)) {
                putLog("execQuery: 参数类型不支持 " + rawParamsObj.getClass().getName()
                        + "（需要 Map）", LogLevel.ERROR, "execQuery");
                return createMsg().setParam(RESULT, false)
                        .setParam("error", "execQuery: params must be Map");
            }
            sqlParamsMap = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) rawParamsObj).entrySet())
                sqlParamsMap.put(e.getKey() == null ? null : String.valueOf(e.getKey()), e.getValue());
        }
        String sql = (String) msg.getParam(DB_P_SQL);
        String cacheKey = null;
        String cacheName = null;
        TLBaseCache cacheModule=null ;
        String cacheValueType =sqlResultType.toString().toLowerCase();
        TLMsg returnMsg =createMsg();
        if( action.equals(DB_QUERY)){
            if(!msg.isNull(DB_P_CACHENAME))
            {
                String  cacheModuleName = msg.getStringParam(DB_P_CACHEMODULE ,"memoryCache");
                Object cm = getModule(cacheModuleName);
                if (cm instanceof TLBaseCache)
                    cacheModule = (TLBaseCache) cm;
                else
                    putLog("execQuery: 缓存模块不可用，跳过缓存: " + cacheModuleName,
                            LogLevel.WARN, "execQuery");
                if (cacheModule != null) {
                    cacheName= (String) msg.getParam(DB_P_CACHENAME);
                    cacheKey =msg.getStringParam(DB_P_CACHEKEY,null);
                    if(cacheKey ==null || cacheKey.isEmpty())
                        cacheKey =makeCacheKey(sql, sqlParamsMap,
                                sqlResultType + "|" + dbserver);
                    Object cacheValue = cacheModule.getCache(cacheName, cacheKey, cacheValueType);
                    if (cacheModule.isCacheValue(cacheValue))
                        return returnMsg.setParam(DB_R_RESULT,
                                TLBaseDataUnit.deepCopyCacheValue(cacheValue)).setParam(RESULT, true);
                }
            }
        }

        Connection conn = getConnection(dbserver);
        if (conn == null) {
            putLog("数据库没有连接", LogLevel.ERROR);
            return createMsg().setParam(RESULT, false);
        }
        if(msg.parseBoolean(DB_P_IFTRANSACTION,false) == true)
        {
            try {
                conn.setAutoCommit(false);
            } catch (SQLException e) {
                e.printStackTrace();
                // 连接由本方法获取，失败路径必须关闭，否则每次失败泄漏一条连接
                try { conn.close(); } catch (SQLException ignored) {}
                return createMsg().setParam(RESULT, false);
            }
        }
        ResultSetHandler rsh = getResultSetHandler(sqlResultType,msg);
        if (rsh == null) {
            putLog("ResultSetHandler is wrong :" +  msg.getParam(DB_P_RESULTTYPE), LogLevel.WARN, "query");
            try { conn.close(); } catch (SQLException ignored) {}
            return createMsg().setParam(RESULT, false);
        }
        QueryRunner runner = new QueryRunner();
        putLog(sql + " 进程id: " + Thread.currentThread().getName(), LogLevel.DEBUG);
        Object result;
        // 处理 [in] 参数
        Object[] sqlParams = null;
        Map<String, Object> processed = processInParams(sql, sqlParamsMap);
        if (processed != null) {
            sql = (String) processed.get("sql");
            sqlParams = (Object[]) processed.get("params");
        } else if (sqlParamsMap != null) {
            // 如果没有处理，则从 map 构建参数数组
            sqlParams = new Object[sqlParamsMap.size()];
            int i = 0;
            for (String key : sqlParamsMap.keySet()) {
                sqlParams[i] = sqlParamsMap.get(key);
                i++;
            }
        }
        boolean ifCloseConn = msg.parseBoolean(DB_P_IFCLOSECONNECTION,true);
        boolean inTransaction = msg.parseBoolean(DB_P_IFTRANSACTION,false);
        try {
            result = execSql( conn , runner, sql , action , rsh , sqlParams);
            if(ifCloseConn)
            {
                // 事务连接直接关闭 = 隐式回滚（驱动行为不一致）：显式 rollback 并留痕
                boolean rolledBack = false;
                if (inTransaction) {
                    try { conn.rollback(); rolledBack = true; } catch (SQLException ignored) {}
                    putLog("事务连接未提交即关闭，已显式回滚（事务边界应走 startTranscation）",
                            LogLevel.WARN, "execQuery");
                }
                conn.close();
                if (rolledBack) {
                    // 回滚 = 数据被丢弃：不能返回无 RESULT 的"成功"（调用方按默认 true 判成功）
                    return returnMsg.setParam(DB_R_RESULT, result).setParam(RESULT, false)
                            .setParam("error", "transaction rolled back on close");
                }
            }
            else
                returnMsg.setParam(DB_R_CONN,conn);
        } catch (SQLException e) {
            if(ifCloseConn)
            {
                try {
                    if (inTransaction) conn.rollback();
                    conn.close();
                } catch (SQLException e1) {
                    putLog(e1, LogLevel.WARN, "execQuery");
                }
            }
            else
                returnMsg.setParam(DB_R_CONN,conn);
            putLog(e, LogLevel.ERROR, "execQuery");
            return returnMsg.setParam(RESULT, false);
        }
        if( cacheKey !=null && action.equals(DB_QUERY) && cacheModule != null)
        {
            int exptime = msg.getIntParam(DB_P_CACHEEXPTIME,cacheExptime);
            cacheModule.writeCache(cacheName, cacheKey,
                    TLBaseDataUnit.deepCopyCacheValue(result), exptime, cacheValueType);
        }
        returnMsg .setParam(DB_R_RESULT, result);
        return returnMsg;
    }
    /**
     * 处理 SQL 中的 [in] 参数，返回处理后的 SQL 和参数数组
     * @param sql 原始 SQL
     * @param paramsMap 参数 Map
     * @return 包含处理后的 SQL 和参数数组的 Map，或 null
     */
    /** 把 IN 参数值（Collection / 任意数组含基本类型数组 / 单值）归一化成集合 */
    private static List<Object> inValueToList(Object value) {
        List<Object> list = new ArrayList<>();
        if (value == null)
            return list;
        if (value instanceof Collection)
            list.addAll((Collection<?>) value);
        else if (value.getClass().isArray()) {
            int len = java.lang.reflect.Array.getLength(value);
            for (int i = 0; i < len; i++)
                list.add(java.lang.reflect.Array.get(value, i));
        } else {
            list.add(value);
        }
        return list;
    }

    private static boolean isNotInBefore(StringBuilder sqlBuilder, int idx) {
        if (idx <= 0)
            return false;
        String prefix = sqlBuilder.substring(Math.max(0, idx - 16), idx).trim().toLowerCase();
        return prefix.endsWith("not in");
    }

    private Map<String, Object> processInParams(String sql, Map<String, Object> paramsMap) {
        if (sql == null || paramsMap == null || paramsMap.isEmpty()) {
            return null;
        }
        boolean hasIn = false;
        for (String key : paramsMap.keySet()) {
            if (key.indexOf("[in]") >= 0) {
                hasIn = true;
                break;
            }
        }
        if (!hasIn) return null;

        StringBuilder sqlBuilder = new StringBuilder(sql);
        List<Object> paramList = new ArrayList<>();
        for (Map.Entry<String, Object> entry : paramsMap.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            if (key.indexOf("[in]") >= 0) {
                int idx = sqlBuilder.indexOf(key);
                List<Object> values = inValueToList(value);
                if (values.isEmpty()) {
                    if (idx != -1) {
                        // 空集合：IN 恒假 (1=0)；NOT IN 恒真 (1=1)
                        String repl = isNotInBefore(sqlBuilder, idx) ? "1=1" : "1=0";
                        sqlBuilder.replace(idx, idx + key.length(), repl);
                    }
                } else {
                    String placeholders = String.join(",", Collections.nCopies(values.size(), "?"));
                    if (idx != -1) {
                        sqlBuilder.replace(idx, idx + key.length(), placeholders);
                        paramList.addAll(values);
                    }
                }
            } else {
                paramList.add(value);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sql", sqlBuilder.toString());
        result.put("params", paramList.toArray());
        return result;
    }
    private Object execSql(Connection conn ,QueryRunner runner,String sql ,String action ,ResultSetHandler rsh ,Object[] sqlParams) throws SQLException {
        if( action ==null ){
            if (sqlParams == null)
                return  runner.execute(conn,sql);
            else
                return runner.execute(conn,sql, sqlParams);
        }
       else {
            if( action.equals(DB_QUERY))
            {
                if (sqlParams == null)
                    return  runner.query(conn, sql, rsh);
                else
                    return runner.query(conn, sql, rsh, sqlParams);
            }
            else if(action.equals(DB_UPDATE) || action.equals(DB_INSERT) || action.equals(DB_DELETE))
            {
                // DELETE 也返回受影响行数（与其他写操作一致）；runner.execute 返回的是 Boolean
                if (sqlParams == null)
                    return  runner.update(conn,sql);
                else
                    return runner.update(conn,sql, sqlParams);
            }
            else {
                if (sqlParams == null)
                    return  runner.execute(conn,sql);
                else
                    return runner.execute(conn,sql, sqlParams);
            }
        }
     }

    private TLMsg getViewParams(Object fromWho, TLMsg msg) {
        if (views == null)
            return createMsg().setParam(RESULT, false);
        String viewName = (String) msg.getParam("viewName");
        HashMap<String, String> cfg = views.get(viewName);
        if (cfg != null)
        {
            // 用副本：不能把 defaultDBserver 写回配置对象（此前的实现污染了 views 配置）
            HashMap<String, String> tparams = new HashMap<>(cfg);
            tparams.put("defaultDBserver", params == null ? null : params.get("defaultDBserver"));
            return createMsg().addMap(tparams);
        }
        else
            return createMsg().setParam(RESULT,false) ;
    }

    private TLMsg getTableParams(Object fromWho, TLMsg msg) {
        String tableName = (String) msg.getParam(DB_P_TABLENAME);
        HashMap<String, String> tparams = getTableParam(tableName,msg);
        tparams.put("defaultDBserver", params.get("defaultDBserver"));
        return createMsg().addMap(tparams);
    }

    private TLMsg getDbTriggerParams(Object fromWho, TLMsg msg) {
        if (triggers == null)
            return createMsg();
        return createMsg().addMap(triggers.get((String) msg.getParam("triggerName")));
    }

    private TLMsg getDbserverParams(Object fromWho, TLMsg msg) {
        if (dbservers == null)
            return createMsg();
        return createMsg().addMap(dbservers.get((String) msg.getParam("serverName")));
    }
    private TLMsg getServer(Object fromWho, TLMsg msg) {
        String serverName = (String) msg.getParam(DB_P_SERVERNAME );
        TLBaseModule serverobj = getServer(serverName);
        return createMsg().setParam(INSTANCE, serverobj);
    }
    private TLBaseModule getServer(String serverName){
        TLBaseModule serverobj = (TLBaseModule) dbObjs.get(prefixServer+serverName);
        if (serverobj != null)
            return serverobj;
        String lockKey = prefixServer + serverName;
        Object lock = dbLocks.computeIfAbsent(lockKey, k -> new Object());
        try {
            synchronized (lock) {
                serverobj = (TLBaseModule) dbObjs.get(prefixServer+serverName);
                if (serverobj != null)
                    return serverobj;
                HashMap<String, String> config = dbservers != null ? dbservers.get(serverName) : null;
                return createDbServer(serverName, config);
            }
        } finally {
            // 锁只用于首次创建；不删除会随动态表/服务器名无限增长
            dbLocks.remove(lockKey, lock);
        }
    }

    private TLMsg getBeanTable(Object fromWho, TLMsg msg) {
        String tablename = msg.getStringParam(DB_P_TABLENAME,"");
        if(tablename == null || tablename.isEmpty())
            return createMsg().setParam(INSTANCE, null);
        // 缓存键必须包含主键配置：只按表名缓存时，后续用不同 primaryKey/自动标志的调用
        // 会复用第一次创建的实例（行为错乱）。prefixBeanTable 仅本方法使用，改键安全
        String beanKey = prefixBeanTable + tablename
                + "|" + msg.getStringParam(DB_P_PRIMARYKEY, "")
                + "|" + msg.getStringParam(DB_P_IFPRIMARYKEYAUTO, "");
        TLBaseModule tableobj = (TLBaseModule) dbObjs.get(beanKey);
        if (tableobj != null)
            return createMsg().setParam(INSTANCE, tableobj);
        // 按 key 加锁（原来 synchronized(BeanTable.class) 会让所有 bean 表串行创建）
        Object lock = dbLocks.computeIfAbsent(beanKey, k -> new Object());
        try {
            synchronized (lock)
            {
                tableobj = (TLBaseModule) dbObjs.get(beanKey);
                if (tableobj != null)
                    return createMsg().setParam(INSTANCE, tableobj);
                HashMap<String, String> tableparams =new HashMap<>();
                tableparams.put(DB_P_PRIMARYKEY, msg.getStringParam(DB_P_PRIMARYKEY,null));
                tableparams.put(DB_P_IFPRIMARYKEYAUTO, msg.getStringParam(DB_P_IFPRIMARYKEYAUTO,null));
                tableparams.put("database", name);
                tableobj = (TLBaseModule) getNewModule(tablename,"beanTable",tableparams);
                if(tableobj !=null)
                   dbObjs.put(beanKey, tableobj);
            }
        } finally {
            dbLocks.remove(beanKey, lock);
        }
        return createMsg().setParam(INSTANCE, tableobj);
    }

    private TLMsg getTable(Object fromWho, TLMsg msg) {
        String tablename =  msg.getStringParam(DB_P_TABLENAME,"");
        if(tablename.isEmpty())
            return createMsg().setParam(RESULT,false);
        TLBaseModule tableobj = getTable(tablename, msg);
        return createMsg().setParam(INSTANCE, tableobj);
    }
    private TLBaseModule getTable( String tablename, TLMsg msg){
        TLBaseModule tableobj = (TLBaseModule) dbObjs.get(prefixTable+tablename);
        if (tableobj != null)
            return tableobj;
        // 按 key 加锁：check-then-act 并发时同一张表只创建一个实例
        String lockKey = prefixTable + tablename;
        Object lock = dbLocks.computeIfAbsent(lockKey, k -> new Object());
        try {
            synchronized (lock) {
                tableobj = (TLBaseModule) dbObjs.get(prefixTable+tablename);
                if (tableobj != null)
                    return tableobj;
                HashMap<String, String> tableparams =  getTableParam(tablename,msg);
                return makeTable(tablename, tableparams);
            }
        } finally {
            dbLocks.remove(lockKey, lock);
        }
    }
    private HashMap<String, String>  getTableParam(String tablename,TLMsg msg){
        // 运行时表（copyTable 等）优先；配置表只读，合并结果一律用副本，避免污染配置对象
        HashMap<String, String> runtime = runtimeTables.get(tablename);
        if (runtime != null)
            return new HashMap<>(runtime);
        HashMap<String, String> cfg = (tables != null) ? tables.get(tablename) : null;
        if (cfg == null && msg !=null)
        {
            if (msg.containsParam(DB_P_COPYTABLE)) {
                cfg = copyTable(tablename, (String) msg.getParam(DB_P_COPYTABLE), (String) msg.getParam(DB_DBSERVER));
            }
        }
        if (cfg == null)
            return  new HashMap<>();
        HashMap<String, String> tableparams = new HashMap<>(cfg);
        String sameAsTable = tableparams.get("sameAsTable");
        if (sameAsTable != null && !sameAsTable.isEmpty()) {
            HashMap<String, String> sameParams = (tables != null) ? tables.get(sameAsTable) : null;
            if (sameParams == null)
                sameParams = runtimeTables.get(sameAsTable);
            if (sameParams != null)
                for (String key : sameParams.keySet())
                    tableparams.putIfAbsent(key, sameParams.get(key));
            else
                putLog("sameAsTable 不存在: " + sameAsTable, LogLevel.WARN, "getTableParam");
        }
        return tableparams ;
    }
    private TLBaseModule makeTable(String tablename, HashMap<String, String> tableparams) {
        String sameClassAs = tableparams.get(MODULE_SameClassAs);
        TLBaseModule tableobj ;
        if(sameClassAs != null && sameClassAs.indexOf("@") >0)
        {
            String[] array =TLDataUtils.splitStrToArray(sameClassAs,"@");
            if(array.length !=3)
                return null;
            TLMsg msg =createMsg().setAction(DB_GETTABLE).setParam(DB_P_TABLENAME,array[0]);
            String database =array[1]+"@"+array[2];
            TLMsg returnMsg =putMsg(database,msg);
            // putMsg 返回 null 时不能直接解引用
            tableobj = (returnMsg == null) ? null : (TLBaseModule) returnMsg.getParam(INSTANCE);
        }
        else
        {
            if (sameClassAs != null && !sameClassAs.isEmpty())
                sameClassAs = addPackage(sameClassAs);
            else
                sameClassAs = DB_DBTABLEMODULENAME;
            tableparams.put("defaultDBserver", params.get("defaultDBserver"));
            tableparams.putIfAbsent("database", name);
            tableobj = (TLBaseModule) getNewModule(tablename,sameClassAs,tableparams);
        }
        if(tableobj ==null)
        {
            putLog("make table Module is error:"+tablename,LogLevel.ERROR,"makeTable");
            return null ;
        }
        dbObjs.put(prefixTable+tablename, tableobj);
        addTrigger(tableobj, tableparams);
        return tableobj;
    }

    private HashMap<String, String> copyTable(String tablename, String copyTable, String dbserver) {
        HashMap<String, String> src = (tables != null) ? tables.get(copyTable) : null;
        if (src == null)
            src = runtimeTables.get(copyTable);
        if (src == null) {
            putLog("copyTable 源表不存在: " + copyTable, LogLevel.ERROR, "copyTable");
            return null;
        }
        HashMap<String, String> tableparams = new HashMap<>(src);
        tableparams.put("dbtable", tablename);
        if (dbserver == null)
            dbserver = tableparams.get("dbserver");
        boolean result = createDBtableFromCopy(tablename, copyTable, dbserver);
        if (result == true) {
            // 物理建表成功后才登记运行时表：旧实现在建表前 put，失败会残留脏配置，
            // 之后的同名请求不会再尝试建表而直接失败
            runtimeTables.put(tablename, tableparams);
            return new HashMap<>(tableparams);
        }
        return null;
    }

    private void addTrigger(TLBaseModule tbobj, HashMap<String, String> viewparams) {
        if (viewparams == null)
            return;
        // 表配置了 beforeTrigger/afterTrigger 但 <triggers> 段未配置时 triggers 为 null，
        // triggers.get(...) 会 NPE
        if (triggers == null) {
            if (viewparams.get("beforeTrigger") != null || viewparams.get("afterTrigger") != null)
                putLog("配置了触发器但 <triggers> 段不存在，忽略触发器: " + tbobj.getName(),
                        LogLevel.WARN, "addTrigger");
            return;
        }
        for (String key : triggerName.keySet()) {
            String triggersStr = viewparams.get(key);
            if (triggersStr != null && !triggersStr.isEmpty()) {
                String[] triggersNames = triggersStr.split(";");
                HashMap<String, String> tparams;
                for (int n = 0; n < triggersNames.length; n++) {
                    String trigger = triggersNames[n].trim();
                    tparams = triggers.get(trigger);
                    if (tparams != null && !tparams.isEmpty())
                        addTriggerMstTable(tbobj, trigger, triggerName.get(key), tparams);
                }
            }
        }
    }

    private void addTriggerMstTable(TLBaseModule tbobj, String triggerName, String addTriggerAction, HashMap<String, String> tparams) {
        String[] actions = {"delete", "update", "insert", "query", "batch","all"};
        for (int i = 0; i < actions.length; i++)
        {
            String onAction =actions[i] ;
            String trigAction =tparams.get(onAction) ;
            if (trigAction != null && !trigAction.isEmpty())
            {
               if(onAction.equals("all"))
                   onAction = "*";
                insertTriggerMsgTable(tbobj, triggerName, addTriggerAction, onAction, trigAction);
            }
        }
    }

    private void insertTriggerMsgTable(TLBaseModule tbobj, String triggerName, String addTriggerAction, String onAction, String trigAction) {
        // 同名触发器可同时挂在多张表上：每张表必须独立实例（tableName 在创建时写入实例配置），
        // 缓存键必须含表名，否则第二张表会复用第一张表的实例
        String triggerCacheKey = prefixTrigger + triggerName + "@" + tbobj.getName();
        Object triggerObj = dbObjs.get(triggerCacheKey);
        if (triggerObj == null) {
            HashMap<String, String> triggerCfg = (triggers != null) ? triggers.get(triggerName) : null;
            if (triggerCfg == null) {          // 配置缺失：原实现直接 NPE
                putLog("trigger 未配置: " + triggerName, LogLevel.ERROR, "insertTriggerMsgTable");
                return;
            }
            // 副本：不把 database/tableName 写回配置对象
            HashMap<String, String> tparams = new HashMap<>(triggerCfg);
            tparams.putIfAbsent("database", name);
            tparams.putIfAbsent("tableName", tbobj.getName());
            String classFile = tparams.get("classfile");
            if (classFile != null && !classFile.isEmpty())
                classFile = addPackage(classFile);
            triggerObj = getModule( prefixTrigger+triggerName,classFile,false,false,tparams);
            if (triggerObj == null) {            // CHM 禁 null value
                putLog("trigger 创建失败: " + triggerName, LogLevel.ERROR, "insertTriggerMsgTable");
                return;
            }
            dbObjs.put(triggerCacheKey, triggerObj);
        }
        TLMsg trmsg = TLMsgUtils.strToMsg(trigAction).setDestination(prefixTrigger+triggerName).setSystemParam(IFLOADMODULE ,false);
        TLMsg bmsg = createMsg().setAction(addTriggerAction).setParam("action", onAction).setParam("msg", trmsg);
        putMsg(tbobj, bmsg);
        TLMsg addModuleMsg =createMsg().setAction(ADDMODULE).setParam(MODULENAME,prefixTrigger+triggerName).setParam(INSTANCE,triggerObj);
        putMsg(tbobj, addModuleMsg);
    }

    private TLMsg getViews(Object fromWho, TLMsg msg) {
        String viewName = (String) msg.getParam(DB_P_VIEWNAME);
        TLBaseModule viewobj = (TLBaseModule) dbObjs.get(prefixView+viewName);
        if (viewobj != null)
            return createMsg().setParam(INSTANCE, viewobj);
        // 并发创建保护：与 getTable/getBeanTable 同款按 key 加锁，避免同一视图被重复实例化
        String lockKey = prefixView + viewName;
        Object lock = dbLocks.computeIfAbsent(lockKey, k -> new Object());
        try {
            synchronized (lock) {
                viewobj = (TLBaseModule) dbObjs.get(prefixView+viewName);
                if (viewobj != null)
                    return createMsg().setParam(INSTANCE, viewobj);
                HashMap<String, String> viewCfg = (views != null) ? views.get(viewName) : null;
                if (viewCfg == null) {
                    putLog("view 未配置: " + viewName, LogLevel.ERROR, "getViews");
                    return createMsg().setParam(INSTANCE, null);
                }
                // 用副本：下面 putIfAbsent("database") 不能写回配置
                HashMap<String, String> viewparams = new HashMap<>(viewCfg);
                String sameClassAs = viewparams.get(MODULE_SameClassAs);
                if(sameClassAs != null && sameClassAs.indexOf("@") >0)
                {
                    String[] array =TLDataUtils.splitStrToArray(sameClassAs,"@");
                    if(array.length !=3)
                        return createMsg().setParam(INSTANCE, null);
                    TLMsg vmsg =createMsg().setAction(DB_GETVIEW).setParam(DB_P_VIEWNAME,array[0]);
                    String database =array[1]+"@"+array[2];
                    TLMsg returnMsg =putMsg(database,vmsg);
                    // putMsg 返回 null 时不能直接解引用
                    viewobj = (returnMsg == null) ? null : (TLBaseModule) returnMsg.getParam(INSTANCE);
                }
                else
                {
                    viewparams.putIfAbsent("database", name);
                    viewobj = (TLBaseModule) getNewModule(viewName,DB_DBTVIEWMODULENAME,viewparams);
                }
                if (viewobj == null) {               // CHM 禁 null value
                    putLog("view 创建失败: " + viewName, LogLevel.ERROR, "getViews");
                    return createMsg().setParam(INSTANCE, null);
                }
                dbObjs.put(prefixView+viewName, viewobj);
                addTrigger(viewobj, viewparams);
                return createMsg().setParam(INSTANCE, viewobj);
            }
        } finally {
            dbLocks.remove(lockKey, lock);
        }
    }

    protected TLMsg getConnection(Object fromWho, TLMsg msg) {
        String dbserver = (String) msg.getParam(DB_P_SERVERNAME);
        String readserver = null;
        if (dbserver == null || dbserver.isEmpty()) {
            String tablename = (String) msg.getParam(DB_P_TABLENAME);
            HashMap<String, String> tableparams = null;
            if (tablename != null) {
                if (tables != null)
                    tableparams = tables.get(tablename);
                if (tableparams == null)
                    tableparams = runtimeTables.get(tablename);
            } else {
                String viewName = (String) msg.getParam(DB_P_VIEWNAME);
                if (views != null)
                    tableparams = views.get(viewName);
            }
            if (tableparams == null || tableparams.get("dbserver") == null)
                dbserver = params.get("defaultDBserver");
            else {
                dbserver = tableparams.get("dbserver");
            }
            if (tableparams != null)
                readserver = tableparams.get("readserver");
        }
        String connType = (String) msg.getParam("connType");
        Connection connection;
        if (connType == null)
            connection = getConnection(dbserver);
        else {
            if (readserver != null) {
                connection = getConnection(readserver);
                dbserver = readserver;
            } else
                connection = getConnection(dbserver);
        }
        return createMsg().setParam(DB_R_CONN, connection)
                .setParam("dbserver", dbserver).setParam("connType", connType);

    }

    private Connection getConnection(String dbserver) {
        TLBaseModule serverModule =getServer(dbserver);
        if (serverModule == null) {     // dbserver 未配置/启动失败：putMsg(null,...) 会 NPE
            putLog("dbserver 未配置或启动失败: " + dbserver, LogLevel.ERROR, "getConnection");
            return null;
        }
        TLMsg reply = putMsg(serverModule, createMsg().setAction(DB_GETCONN));
        if (reply == null)
            return null;
        return (Connection) reply.getParam(DB_R_CONN);
    }
    static public String makeCacheKey(String sql, Map<String,Object> sqlParams) {
        return makeCacheKey(sql, sqlParams, null);
    }

    /**
     * 查询缓存 key：SQL + 上下文（结果类型/表/库）+ 按顺序、长度前缀编码的参数，
     * 再做 SHA-256。旧实现用 hashCode 拼接且键值无分隔符：{a:"bc"} 与 {ab:"c"} 碰撞，
     * 32 位 hash 碰撞也会让两条不同查询共用缓存条目。
     */
    static public String makeCacheKey(String sql, Map<String,Object> sqlParams, String context) {
        StringBuilder sb = new StringBuilder();
        appendCacheKeyPart(sb, sql);
        appendCacheKeyPart(sb, context);
        if (sqlParams != null) {
            for (Map.Entry<String, Object> e : sqlParams.entrySet()) {
                appendCacheKeyPart(sb, e.getKey());
                appendCacheKeyPart(sb, cacheValueString(e.getValue(),
                        new IdentityHashMap<Object, Boolean>()));
            }
        }
        return sha256Hex(sb.toString());
    }

    private static void appendCacheKeyPart(StringBuilder sb, String part) {
        if (part == null) {
            sb.append("-1:");
            return;
        }
        sb.append(part.length()).append(':').append(part);
    }

    private static String cacheValueString(Object value, IdentityHashMap<Object, Boolean> seen) {
        if (value == null)
            return "null";
        Class<?> cls = value.getClass();
        if (cls.isArray()) {
            if (seen.put(value, Boolean.TRUE) != null)
                return "<cycle>";
            StringBuilder sb = new StringBuilder(cls.getName()).append('[');
            int len = Array.getLength(value);
            for (int i = 0; i < len; i++) {
                if (i > 0) sb.append(',');
                sb.append(cacheValueString(Array.get(value, i), seen));
            }
            sb.append(']');
            seen.remove(value);
            return sb.toString();
        }
        if (value instanceof Map) {
            if (seen.put(value, Boolean.TRUE) != null)
                return "<cycle>";
            StringBuilder sb = new StringBuilder("{");
            for (Map.Entry<?, ?> e : ((Map<?, ?>) value).entrySet())
                sb.append(cacheValueString(e.getKey(), seen)).append('=')
                  .append(cacheValueString(e.getValue(), seen)).append(';');
            sb.append('}');
            seen.remove(value);
            return sb.toString();
        }
        if (value instanceof Iterable) {
            if (seen.put(value, Boolean.TRUE) != null)
                return "<cycle>";
            StringBuilder sb = new StringBuilder("[");
            for (Object item : (Iterable<?>) value)
                sb.append(cacheValueString(item, seen)).append(',');
            sb.append(']');
            seen.remove(value);
            return sb.toString();
        }
        return cls.getName() + ":" + value;
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest)
                sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }

    static public TLTable  getTable(String tableName,TLBaseModule caller){
        TLMsg tmsg = caller.createMsg().setAction(DB_GETTABLE).setParam(DB_P_TABLENAME,tableName);
        TLMsg returnmsg =caller.putMsg(DEFAULTDATABASE,tmsg);
        return (TLTable) returnmsg.getParam(INSTANCE,TLTable.class);
    }

    static public BeanTable  getBeanTable(String tableName,String primaryKey,TLBaseModule caller){
        TLMsg tmsg = caller.createMsg().setAction(DB_GETBEANTABLE).
                setParam(DB_P_TABLENAME,tableName)
                .setParam(DB_P_PRIMARYKEY,primaryKey) ;
        TLMsg returnmsg =caller.putMsg(DEFAULTDATABASE,tmsg);
        return (BeanTable) returnmsg.getParam(INSTANCE,BeanTable.class);
    }

    static public String  getTableDbName(String tableName,TLBaseModule caller){
        TLMsg msg = new TLMsg().setAction(DB_GETTABLEPARAMS).setParam(DB_P_TABLENAME,tableName);
        TLMsg returnMsg= caller.putMsg(DEFAULTDATABASE, msg);
        if (returnMsg !=null)
            return (String) returnMsg.getParam("dbtable");
        else
            return null ;
    }
    static public String  getTableServer(String tableName,TLBaseModule module,String type){
        TLMsg msg = new TLMsg().setAction(DB_GETTABLEPARAMS).setParam(DB_P_TABLENAME,tableName);
        TLMsg returnMsg= module.putMsg(DEFAULTDATABASE, msg);
        if (returnMsg ==null)
            return null ;
        String server ;
        if(type !=null && type.equals("read"))
            server= (String) returnMsg.getParam("readserver");
        else
            server= (String) returnMsg.getParam("dbserver");
        if(server ==null)
           server = (String) returnMsg.getParam("defaultDBserver");
        return server ;
    }

    static public  RESULT_TYPE getResultType(Object resultType){
        TLDatabase.RESULT_TYPE dbType ;
        if (resultType == null)
            dbType = TLDatabase.RESULT_TYPE.MAPLIST;
        else if (resultType instanceof String)
            dbType = TLDatabase.RESULT_TYPE.valueOf(((String) resultType).toUpperCase());
        else if (resultType instanceof TLDatabase.RESULT_TYPE)
            dbType = (TLDatabase.RESULT_TYPE) resultType;
        else
            dbType = TLDatabase.RESULT_TYPE.MAPLIST;
        return dbType ;
    }
    static public  ResultSetHandler  getResultSetHandler(  TLDatabase.RESULT_TYPE dbType,TLMsg msg){
        String handerkey = null;
        if (dbType == TLDatabase.RESULT_TYPE.KEYED)
            handerkey = (String) msg.getParam(DB_P_HANDERKEY);
        ResultSetHandler rsh = getResultSetHandler(dbType, handerkey);
        if (rsh == null) {
            Class<?> beanClass = (Class<?>) msg.getParam(DB_P_BEANCLASS);
            rsh = getResultSetHandler(dbType, beanClass,msg.getStringParam(DB_P_PRIMARYKEY,null));
        }
        return  rsh ;
    }
    static public ResultSetHandler getResultSetHandler(RESULT_TYPE resultType, String key) {
        switch (resultType) {
            case ARRAY:
                return new ArrayHandler();
            case ARRAYLIST:
                return new ArrayListHandler();
            case KEYED:
                return new KeyedHandler(key);
            case MAPLIST:
                return new MapListHandler();
            case MAP:
                return new MapHandler();
            default:
               return null;
        }
    }
    static public ResultSetHandler getResultSetHandler(RESULT_TYPE resultType, Class beanClass,String primarykey ) {
        switch (resultType) {
            case BEAN:
                return new BeanHandler(beanClass);
            case BEANLIST:
                return new BeanListHandler(beanClass);
            case BEANMAP:
                if(primarykey !=null)
                    return new BeanMapHandler(beanClass,primarykey);
                else
                    return new BeanMapHandler(beanClass);
            default:
                 return  null ;
        }
    }
    protected String addPackage(String name) {
        if (name == null || name.isEmpty())
            return name;
        if (dbPackageName == null)
            return name;
        String firstCha = (String) name.subSequence(0, 1);
        if (firstCha.equals(".")) {
            return dbPackageName + name;
        } else
            return name;
    }

    public enum RESULT_TYPE {
        ARRAY, ARRAYLIST, KEYED, MAP, MAPLIST ,BEAN,BEANLIST ,BEANMAP
    }

    protected class myConfig extends TLModuleConfig {
        protected HashMap<String, HashMap<String, String>> dbservers;
        protected HashMap<String, HashMap<String, String>> tables;
        protected HashMap<String, HashMap<String, String>> views;
        protected HashMap<String, HashMap<String, String>> triggers;

        public myConfig() {

        }

        public myConfig(String configFile, String configDir) {
            super(configFile,configDir);
        }

        public HashMap getDBservers() {
            return dbservers;
        }

        public HashMap getTables() {
            return tables;
        }

        public HashMap getViews() {
            return views;
        }

        public HashMap getTriggers() {
            return triggers;
        }

        protected void myConfig(XmlPullParser xpp) {
            super.myConfig(xpp);
            try {
                if (xpp.getName().equals("dbservers")) {
                    dbservers = getHashMap(xpp, "dbservers", "dbserver");
                }
                if (xpp.getName().equals("tables")) {
                    tables = getHashMap(xpp, "tables", "table");
                }
                if (xpp.getName().equals("views")) {
                    views = getHashMap(xpp, "views", "view");
                }
                if (xpp.getName().equals("triggers")) {
                    triggers = getHashMap(xpp, "triggers", "trigger");
                }
            } catch (Throwable t) {
                // 不能静默吞配置解析错误
                putLog("解析 database 配置失败: " + t, LogLevel.ERROR, "myConfig");
            }
        }

    }

}
