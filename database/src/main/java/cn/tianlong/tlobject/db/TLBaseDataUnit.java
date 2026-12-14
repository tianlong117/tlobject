package cn.tianlong.tlobject.db;


import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.cache.TLBaseCache;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.utils.TLDataUtils;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;


/**
 * 创建日期：2018/3/21 on 8:48
 * 描述:
 * 作者:tianlong
 */

public abstract class TLBaseDataUnit extends TLBaseModule {
    /** 懒初始化（getConnection 首次调用），多线程并发要求可见性 */
    protected volatile TLBaseConnectorInterface connector;
    protected volatile TLBaseConnectorInterface readConnector;
    protected boolean ifCache =false ;
    protected int cacheExptime=1;
    protected Object conn;
    protected Object readconn;
    protected String dbtable;
    protected TLBaseModule dbserver;
    protected TLBaseModule readserver;
    protected String database ;

    protected TLBaseCache cacheModule ;
    protected String cacheModuleName="memoryCache";
    public TLBaseDataUnit() {
        super();
    }
    public TLBaseDataUnit(String name ) {
        super(name);
    }
    public TLBaseDataUnit(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
        autoConfig =false;
    }
    @Override
    protected void initProperty()  {
        setTableParams();
    }

    @Override
    protected TLBaseModule init()
    {
        String dbserverName=params.get("dbserver");
        if(dbserverName ==null || dbserverName.isEmpty())
            dbserverName=params.get("defaultDBserver");
        TLMsg serverMsg = putMsg(database, createMsg().setAction(DB_GETSERVER).setParam(DB_P_SERVERNAME, dbserverName));
        dbserver = (serverMsg == null) ? null : (TLBaseModule) serverMsg.getParam(INSTANCE);
        if(dbserver ==null) {
            putLog("dbserver 未找到: " + dbserverName, LogLevel.ERROR, "init");
            return null ;
        }
        String readserverName=params.get("readserver");
        if(readserverName ==null || readserverName.isEmpty())
            readserver =dbserver ;
        else {
            TLMsg readserverMsg = putMsg(database, createMsg().setAction(DB_GETSERVER).setParam(DB_P_SERVERNAME, readserverName));
            readserver = (readserverMsg == null) ? null : (TLBaseModule) readserverMsg.getParam(INSTANCE);
            if(readserver ==null) {
                putLog("readserver 未找到: " + readserverName, LogLevel.ERROR, "init");
                return null ;
            }
        }
        if(ifCache)
            cacheModule= (TLBaseCache) getModule(cacheModuleName);
        return  this ;
    }

    protected void setTableParams(){
        if(params!=null && params.get("dbtable")!=null)
            dbtable= params.get("dbtable");
        else
            dbtable= name;
        database=params.get("database");
        if (params.get(DB_P_IFCACHE) != null)
            ifCache =TLDataUtils.parseBoolean(params.get(DB_P_IFCACHE),false);
        if (params.get(DB_P_CACHEEXPTIME) != null)
            cacheExptime = TLDataUtils.parseInt(params.get(DB_P_CACHEEXPTIME),3);
        if (params.get(DB_P_CACHEMODULE) != null)
            cacheModuleName = params.get(DB_P_CACHEMODULE);
    }
    public String getTableName(){
        return dbtable ;
    }
    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = null;
        switch (msg.getAction()) {
            case "setTableParams":
                setTableParams( fromWho,  msg);
                break;
            case DB_SETCONNECTION:
                setConnection( fromWho,  msg);
                break;
            case DB_CLOSECONNECTION:
                closeConnection( fromWho,  msg);
                break;
            case DB_INSERT:
                returnMsg = insert( fromWho,  msg);
                break;
            case DB_UPDATE:
                returnMsg = update( fromWho,  msg);
                break;
            case DB_DELETE:
                returnMsg =  delete( fromWho,  msg);
                break;
            case DB_QUERY:
                returnMsg =  query( fromWho,  msg);
                break;
            default:
                returnMsg=null;
        }
        return returnMsg;
    }

    protected abstract TLMsg insert(Object fromWho, TLMsg msg);
    protected abstract TLMsg update(Object fromWho, TLMsg msg);
    protected abstract TLMsg delete(Object fromWho, TLMsg msg);
    protected abstract TLMsg query(Object fromWho, TLMsg msg);

    protected void setTableParams(Object fromWho, TLMsg msg) {
        Object raw = msg.getParam("params");
        if (!(raw instanceof Map)) {
            putLog("setTableParams: params 不是 Map，忽略", LogLevel.ERROR, "setTableParams");
            return;
        }
        if (params == null)
            params = new HashMap<>();
        Map<?, ?> incoming = (Map<?, ?>) raw;
        for (Object keyObj : incoming.keySet()) {
            if (keyObj == null)
                continue;
            Object v = incoming.get(keyObj);
            // 合并而不是整体替换：database/dbserver 等未在消息中出现的配置必须保留。
            // 统一转成字符串，避免非 String 值在 setTableParams() 读取时 CCE。
            params.put(String.valueOf(keyObj), v == null ? null : String.valueOf(v));
        }
        setTableParams();
    }

    protected void setConnection(Object fromWho, TLMsg msg) {
        conn= getConnection(null);
        readconn= getConnection("read");
    }
    protected void closeConnection(Object fromWho, TLMsg msg) {
    }
    protected Object getConnection(String connType){
        if(connType==null )
        {
            if(connector ==null) {
                synchronized (this) {
                    if (connector == null) {
                        // putMsg 返回 null（dbserver 不可用）时不能解引用
                        TLMsg cmsg = putMsg(dbserver, createMsg().setAction(DB_GETCONNECTOR));
                        connector = (cmsg == null) ? null : (TLBaseConnectorInterface) cmsg.getParam(DB_R_CONNECTOR);
                    }
                }
            }
            if (connector == null) {          // dbserver 未配置/启动失败
                putLog("无可用连接器（dbserver 未启动？）", LogLevel.ERROR, "getConnection");
                return null;
            }
            return  connector.connect();
        }
        else
        {
            if(readConnector ==null) {
                synchronized (this) {
                    if (readConnector == null) {
                        TLMsg connMsg = putMsg(readserver, createMsg().setAction(DB_GETCONNECTOR));
                        readConnector = (connMsg == null) ? null : (TLBaseConnectorInterface) connMsg.getParam(DB_R_CONNECTOR);
                    }
                }
            }
            if (readConnector == null) {
                putLog("无可用只读连接器", LogLevel.ERROR, "getConnection");
                return null;
            }
            return  readConnector.connect();
        }
    }


    protected boolean writeCache(String tableName,String cacheKey,Object cacheValue, TLDatabase.RESULT_TYPE resultType,int exptime){
        String valueType =resultType.toString().toLowerCase();
        // 写缓存与读缓存都做防御性复制：缓存中的 List/Map 不能让某个调用方的排序/增删
        // 污染所有后续读缓存的人。只复制容器/数组，不可仿制的业务对象保持原引用。
        Object stored = deepCopyCacheValue(cacheValue);
        return cacheModule.writeCache( tableName,cacheKey,stored,exptime,valueType);
    }

    protected Object getCache (String tableName,String cacheKey ,TLDatabase.RESULT_TYPE resultType){
        String valueType =resultType.toString().toLowerCase();
        Object cacheValue = cacheModule.getCache( tableName,cacheKey,valueType);
        if (!cacheModule.isCacheValue(cacheValue))
            return cacheValue;
        return deepCopyCacheValue(cacheValue);
    }

    public Boolean isCacheValue(Object value){
        return cacheModule.isCacheValue(value) ;
    }

    /** 查询结果缓存值的防御性复制：Map/List/Set/数组递归复制，标量与业务 bean 保持原引用。 */
    public static Object deepCopyCacheValue(Object value) {
        return deepCopyCacheValue(value, new java.util.IdentityHashMap<Object, Object>());
    }

    private static Object deepCopyCacheValue(Object value, Map<Object, Object> copies) {
        if (value == null)
            return null;
        if (value instanceof Map) {
            Object copied = copies.get(value);
            if (copied != null)
                return copied;
            Map<Object, Object> out = (value instanceof java.util.SortedMap)
                    ? new java.util.TreeMap<>() : new LinkedHashMap<>();
            copies.put(value, out);
            for (Map.Entry<?, ?> e : ((Map<?, ?>) value).entrySet())
                out.put(deepCopyCacheValue(e.getKey(), copies), deepCopyCacheValue(e.getValue(), copies));
            return out;
        }
        if (value instanceof List) {
            Object copied = copies.get(value);
            if (copied != null)
                return copied;
            List<Object> out = new java.util.ArrayList<>(((List<?>) value).size());
            copies.put(value, out);
            for (Object item : (List<?>) value)
                out.add(deepCopyCacheValue(item, copies));
            return out;
        }
        if (value instanceof java.util.Set) {
            Object copied = copies.get(value);
            if (copied != null)
                return copied;
            java.util.Set<Object> out = new java.util.LinkedHashSet<>();
            copies.put(value, out);
            for (Object item : (java.util.Set<?>) value)
                out.add(deepCopyCacheValue(item, copies));
            return out;
        }
        Class<?> cls = value.getClass();
        if (cls.isArray()) {
            Object copied = copies.get(value);
            if (copied != null)
                return copied;
            int len = java.lang.reflect.Array.getLength(value);
            Object out = java.lang.reflect.Array.newInstance(cls.getComponentType(), len);
            copies.put(value, out);
            for (int i = 0; i < len; i++)
                java.lang.reflect.Array.set(out, i, deepCopyCacheValue(java.lang.reflect.Array.get(value, i), copies));
            return out;
        }
        return value;
    }
}
