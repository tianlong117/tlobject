package cn.tianlong.tlobject.db.dbdata;


import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.db.*;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.utils.TLMsgUtils;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 创建日期：${Date}${time}
 * 描述:
 * 作者:tianlong
 */
public class MapInDB extends TLBaseTableModel {
    /** 默认数据表名；static：minute 构造需要在 super(...) 实参里引用 */
    private static final String defaultTable ="tldataunits";
    protected  Long cacheExptime =0L ;   //缓存过期时间毫秒
    protected Map<String, Object> cacheMap ;
    /** 已验证"表存在/已创建"的表名，按工厂弱引用分区：避免每次 new MapInDB 都查一次元数据 */
    private static final Map<TLObjectFactory, Set<String>> verifiedTables =
            Collections.synchronizedMap(new WeakHashMap<>());
    private  String tableSql ="-- table definition\n" +
            "\n" +
            "CREATE TABLE `tldataunits` (\n" +
            "  `dbid` int NOT NULL AUTO_INCREMENT,\n" +
            "  `id` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL,\n" +
            "  `mid` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL,\n" +
            "  `mkey` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL,\n" +
            "  `value` varchar(2048) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL,\n" +
            "  `type` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL,\n" +
            "  `remarks` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL,\n" +
            "  PRIMARY KEY (`dbid`) USING BTREE,\n" +
            "  UNIQUE KEY `id_2` (`id`) USING BTREE,\n" +
            "  KEY `mid` (`mid`,`dbid`) USING BTREE\n" +
            ") ENGINE=InnoDB AUTO_INCREMENT=4717 DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci ROW_FORMAT=DYNAMIC;";


    public MapInDB(String name , TLObjectFactory moduleFactory){
         this( name ,  moduleFactory ,"");
    }
    public MapInDB(String name ,TLObjectFactory moduleFactory ,TLBaseDataUnit table){
        super( name ,  moduleFactory ,table);
    }
    public MapInDB(String name ,TLObjectFactory moduleFactory ,String tableName){
        if(tableName==null || tableName.isEmpty())
            this.tableName=defaultTable ;
        else
            this.tableName =tableName ;
        this.moduleFactory = moduleFactory;
        this.name  =name ;
        init();
        isTableExist();
    }
    private boolean isTableExist() {
        // 同一工厂下同一张表只确认/创建一次：原来每次 new MapInDB 都要走一遍元数据查询
        if (isTableVerified())
            return true;
        String sql = tableSql.replace("tldataunits", tableName);
        TLMsg  domsg =createMsg().setAction(DB_ISTABLEEXIST)
                .setParam(DB_P_SQL,sql)
                .setParam(DB_P_TABLENAME,tableName);
        TLMsg resultMsg =putMsg(DEFAULTDATABASE,domsg);
        // putMsg 在目标模块不存在时返回 null（框架同时会 shutdown），直接解引用会 NPE
        if (resultMsg == null) {
            putLog("数据库模块无响应，无法确认表是否存在：" + tableName, LogLevel.ERROR, "isTableExist");
            return false;
        }
        boolean result =resultMsg.getBooleanParam(RESULT,false);
        // 原来返回值被调用方直接丢弃 → 建表失败后所有后续操作持续失败却没有任何提示
        if (!result)
            putLog("表不存在或建表失败：" + tableName, LogLevel.ERROR, "isTableExist");
        else
            markTableVerified();
        return result ;
    }

    private boolean isTableVerified() {
        if (moduleFactory == null)
            return false;
        Set<String> tables = verifiedTables.get(moduleFactory);
        return tables != null && tables.contains(tableName);
    }

    private void markTableVerified() {
        if (moduleFactory == null)
            return;
        verifiedTables.computeIfAbsent(moduleFactory, k -> ConcurrentHashMap.newKeySet()).add(tableName);
    }

    public MapInDB(String name , TLObjectFactory moduleFactory ,Long minute){
        this( name , moduleFactory,minute,null);
    }
    public MapInDB(String name , TLObjectFactory moduleFactory ,Long minute ,String tableName){
        // 表名必须在进父类前归一化：父类只在非空时赋值，null/空会让 table 永远为 null。
        // 带 minute 的重载（含 TLDataInDBUtils 的便捷方法与 VariableInDB）此前全部命中
        super( name ,moduleFactory, (tableName==null || tableName.isEmpty()) ? defaultTable : tableName);
        if(minute !=null && minute >0)
        {
            this.cacheExptime =minute * 60 * 1000 ;
            cacheMap = new ConcurrentHashMap<>() ;
        }
        // 与 (String tableName) 构造对齐：确认/创建数据表
        isTableExist();
    }
    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        return null;
    }

    public boolean  put(String key,Object value){
        if(cacheExptime > 0L)
           cacheMap.clear();
        HashMap<String,String> dbdatas =objectToString(key,value);
        String type =dbdatas.get("type") ;
        String dbvalue =dbdatas.get("value") ;
        String id =getValueId(key);
        int result;
        Map<String,String> dbmap =queryMapUnits(key);
        if(dbmap ==null || dbmap.isEmpty())
            result = insertMapValue(id,key,dbvalue,type);
        else
            result =updateMapValue(id,dbvalue,type);
        return (result==0)?false : true ;
    }

    protected  HashMap<String,String> objectToString (String key,Object value){
        String type  ;
        String dbvalue ;
        if(value !=null){
            if( value instanceof Map){
                type="Map" ;
                dbvalue = saveSonMap(key, (Map<String, Object>) value);
            }
            else  if( value instanceof List){
                type="List" ;
                dbvalue = saveSonList(key, (List) value);
            }
            else {
                type =getObjectType(value);
                dbvalue =TLDBUtils.objectToString(value);
            }
        }
        else
        {
            type="String" ;
            dbvalue="";
        }
        HashMap<String,String> result =new HashMap<>();
        result.put("type",type);
        result.put("value",dbvalue);
        return result ;
    }

    protected String saveSonMap(String key,Map<String,Object> value){
        String mname =getValueId(key);
        MapInDB map =getMapModule(mname,"map");
        // 替换语义：putAll 是合并，新值比旧值少 key 时旧键会残留（"删除"会失效）
        map.clear();
        map.putAll( value);
        return  mname ;
    }
    private MapInDB  getMapModule(String mapName ,String type){
        MapInDB mapInDB = (MapInDB) modules.get(mapName);
        if(mapInDB !=null)
            return mapInDB ;
        synchronized (this){
            mapInDB = (MapInDB) modules.get(mapName);
            if(mapInDB ==null)
            {
                if(type.equals("map"))
                    mapInDB=new MapInDB( mapName,moduleFactory,table);
                else if(type.equals("list"))
                    mapInDB=new ListInDB(mapName,moduleFactory,table);
                else
                    mapInDB=new MapInDB( mapName,moduleFactory,table);
                modules.put(mapName ,mapInDB) ;
            }
        }
        return mapInDB ;
    }
    protected String saveSonList(String key,List value){
        String mname =getValueId(key);
        ListInDB map = (ListInDB) getMapModule(mname,"list");
        // 同上：先清旧元素再整体写入（替换语义）
        map.clear();
        map.addAll(0,value);
        return  mname ;
    }

    public boolean putAll(Map<String,Object> map){
        if(map == null || map.isEmpty())
            return true ;
        // LinkedHashMap 也走批量：putAllByOneByOne 对每个 key 都要 SELECT 一次并清一次缓存，
        // 嵌套 Map/List 批量保存 N 条时就是 N 次查询
        if (!(table instanceof TLTable))
            return putAllByOneByOne(map);
        ArrayList<LinkedHashMap> datas= new ArrayList<>();
        for(String key : map.keySet()){
            Object value =map.get(key);
            HashMap<String,String> dbdatas =objectToString(key,value);
            String type =dbdatas.get("type") ;
            String dbvalue =dbdatas.get("value") ;
            LinkedHashMap<String,Object> unit = new LinkedHashMap<>() ;
            String id =getValueId(key);
            unit.put("id",id);
            unit.put("mid",name);
            unit.put("mkey",key);
            unit.put("value", dbvalue);
            unit.put("type",type);
            datas.add(unit);
        }
        int datasize =datas.size();
        if(datasize == 0)
            return true ;
        String sql = " replace into  [table] ( id ,mid,mkey,value,type ) values(?,?,?,?,?)";
        int result =TLDBUtils.batchInsertList(sql,datas, (TLTable) table);
        if(result==datasize)
        {
            // 批量写入后本地缓存已与库不一致：清空，下次读取重新加载
            if(cacheExptime > 0L)
                cacheMap.clear();
            return  true ;
        }
        else
            return  false ;

    }

    public boolean putAllByOneByOne(Map<String,Object> map) {
        for(String key : map.keySet()){
            Object value =map.get(key);
            Boolean result= put(key,value);
            if(result ==false)
                return false ;
           }
           return true ;
    }

    public  Object get(String key){
        if(cacheExptime > 0L)
        {
            Object value =getCache(key);
            // 未命中时 getCache 返回 this（继续查库）；命中时返回实际值（缓存层不存 null）
            if(value != this)
                return value ;
        }
        Map<String,String> result =queryMapUnits(key);
        if(result ==null || result.isEmpty())
            return null ;
        String value =result.get("value");
        if(value ==null)
            return null ;
        String type =result.get("type");
        Object mapValue  =stringToObject(value,type) ;
        if(cacheExptime > 0L)
            getAll();
        return mapValue ;
    }

    public  Map getAll(){
        if(cacheExptime > 0L)
        {
            Object value = getCache(null);
            if(value != this)
                return ( LinkedHashMap) value ;
        }
        String sql = " select *  from [table]  where mid=? order by dbid ";
        LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
        sqlparams.put("mid", name);
        TLMsg insertmsg = createMsg().setAction(DB_QUERY)
                .setParam(DB_P_SQL, sql)
                .setParam(DB_P_RESULTTYPE, TLDatabase.RESULT_TYPE.MAPLIST)
                .setParam(DB_P_PARAMS, sqlparams);
        TLMsg resultMsg = putMsg(table, insertmsg);
        if (resultMsg == null)
            return null;
        ArrayList<Map<String,String>> result = (ArrayList<Map<String, String>>) resultMsg.getParam(DB_R_RESULT);
        if (result ==null || result.isEmpty())
            return null ;
        LinkedHashMap<String,Object> resultMap =new LinkedHashMap<>();
        for(Map<String,String> map : result)
        {
            String type =map.get("type");
            String value =map.get("value") ;
            Object  mvalue =stringToObject(value,type) ;
            String key =map.get("mkey") ;
            resultMap.put(key,mvalue);
        }
        if(cacheExptime > 0L)
             writeCache(resultMap);
        return resultMap ;
    }

    protected Object stringToObject(String value,String type){
        Object  mvalue ;
        // type 列为 NULL 的行会走到这里：旧实现 type.equals 直接 NPE，按字符串处理
        if (type == null)
            type = "String";
        if(type.equals("Map"))
        {
            MapInDB smap = getMapModule(value,"map");
            Map<String,Object> m = smap.getAll() ;
            // 空子 Map 往返保持空集合，不变成 null
            mvalue= (m == null) ? new LinkedHashMap<String,Object>() : m;
        }
        else  if(type.equals("List"))
        {
            ListInDB list = (ListInDB) getMapModule(value,"list");
            List l = list.getList() ;
            mvalue= (l == null) ? new ArrayList<>() : l;
        }
        else  if(type.equals("TLMsg"))
            mvalue= TLMsgUtils.jsonToMsg(value);
        else
            mvalue=TLDBUtils.stringToDBValue(type,value) ;
        return mvalue ;
    }

    protected  Map<String,String> queryMapUnits(String key){
        String sql="select * from [table] where id=?";
        String id =getValueId(key);
        LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
        sqlparams.put("id",id);
        TLMsg sqlmsg =createMsg().setAction(DB_QUERY)
                .setParam(DB_P_SQL,sql)
                .setParam(DB_P_RESULTTYPE, TLDatabase.RESULT_TYPE.MAP)
                .setParam(DB_P_PARAMS, sqlparams);
        TLMsg resultMsg = putMsg(table,sqlmsg);
        if (resultMsg == null)
            return null;
        Map<String,String> result = (Map<String, String>) resultMsg.getMapParam(DB_R_RESULT,null);
        return result ;
    }

    protected   ArrayList<Map<String,String>>  querySonMapUnits(){
        String sql="select * from [table] where mid=? and type in ('Map','List') order by dbid";
        LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
        sqlparams.put("mid",name);
        TLMsg sqlmsg =createMsg().setAction(DB_QUERY)
                .setParam(DB_P_SQL,sql)
                .setParam(DB_P_RESULTTYPE, TLDatabase.RESULT_TYPE.MAPLIST)
                .setParam(DB_P_PARAMS, sqlparams);
        TLMsg resultMsg = putMsg(table,sqlmsg);
        if (resultMsg == null)
            return null;
        ArrayList<Map<String,String>> result = (ArrayList<Map<String, String>>) resultMsg.getParam(DB_R_RESULT);
        return result ;
    }

    public long size(){
        if(cacheExptime > 0L){
            Map<String ,Object> map = getMapFromCache();
            if(map !=null)
                return map.size() ;
        }
        String sql = " select count(*) as numbers  from [table]  where mid=?";
        LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
        sqlparams.put("mid", name);
        TLMsg insertmsg = createMsg().setAction(DB_QUERY)
                .setParam(DB_P_SQL, sql)
                .setParam(DB_P_RESULTTYPE, TLDatabase.RESULT_TYPE.MAP)
                .setParam(DB_P_PARAMS, sqlparams);
        TLMsg resultMsg = putMsg(table, insertmsg);
        Map<String,Object> result = (resultMsg == null) ? null : (Map<String, Object>) resultMsg.getParam(DB_R_RESULT);
        if(result ==null || result.isEmpty())
            return 0 ;
        // count(*) 的驱动返回值可能是 Long/Integer/BigInteger：强转 Long 在 SQLite 上会 CCE
        Object v = result.get("numbers");
        return v instanceof Number ? ((Number) v).longValue() : 0L ;
    }

    public boolean isEmpty(){
        Long size =size();
        return (size >0L)? false :true ;
    }

    public boolean containsKey(String key){
        if(cacheExptime > 0L){
            Map<String ,Object> map = getMapFromCache();
            if(map !=null)
                return map.containsKey(key) ;
        }
        Map<String,String> result =queryMapUnits(key);
        if(result ==null || result.isEmpty())
            return false ;
        return true ;
    }

    public  Boolean remove(String key){
        if(cacheExptime > 0L)
            cacheMap.clear();
        Map<String,String> dbdata =queryMapUnits(key);
        if(dbdata ==null || dbdata.isEmpty())
            return false ;          // 不存在 = 删除失败（原来返回 null，调用方容易误判为"临时故障"）
        String type =dbdata.get("type");
        String mname =dbdata.get("value");
        deleteSonMap( mname , type);
        int  result =deleteMapValue(key);
        return (result==0)?false : true ;
    }

    public boolean clear(){
        if(cacheExptime > 0L)
            cacheMap.clear();
        ArrayList<Map<String,String>> sonMaps = querySonMapUnits();
        if(sonMaps !=null && !sonMaps .isEmpty()){
            for(Map<String,String> sonMap :sonMaps)
            {
                String type =sonMap.get("type");
                String mname =sonMap.get("value");
                deleteSonMap( mname , type);
            }
        }
        String sql = " delete  from [table]  where mid=?";
        LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
        sqlparams.put("mid", name);
        TLMsg insertmsg = createMsg().setAction(DB_DELETE)
                .setParam(DB_P_SQL, sql)
                .setParam(DB_P_RESULTTYPE, TLDatabase.RESULT_TYPE.ARRAYLIST)
                .setParam(DB_P_PARAMS, sqlparams);
        TLMsg resultMsg = putMsg(table, insertmsg);
        if (resultMsg == null)
            return false;
        int result = cn.tianlong.tlobject.utils.TLDataUtils.parseInt(resultMsg.getParam(DB_R_RESULT), 0);
        return (result==0)?false : true ;
    }

    protected  void deleteSonMap(String name ,String type){
        if (name == null || type == null)
            return;   // type 列 NULL 的行：没有可识别的子表，跳过而不是 NPE
        if(type.equals("Map"))
        {
            MapInDB map = getMapModule(name,"map");
            map.clear() ;
        }
        else  if(type.equals("List"))
        {
            ListInDB list = (ListInDB) getMapModule(name,"list");
            list.clear() ;
        }
    }

    public void clearCache(){
        if(cacheMap !=null)
            cacheMap.clear();
    }

    public void setCacheExptime(Long minute){
        if(minute >0 && cacheMap ==null)
           cacheMap = new ConcurrentHashMap<>() ;
        this.cacheExptime =minute * 60 * 1000 ;
    }

    private int deleteMapValue(String key) {
        String id =getValueId(key);
        String sql="delete  from [table] where id=?";
        LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
        sqlparams.put("id",id);
        TLMsg sqlmsg =createMsg().setAction(DB_DELETE)
                .setParam(DB_P_SQL,sql)
                .setParam(DB_P_PARAMS, sqlparams);
        TLMsg resultMsg = putMsg(table,sqlmsg);
        if (resultMsg == null)
            return 0;
        int result = cn.tianlong.tlobject.utils.TLDataUtils.parseInt(resultMsg.getParam(DB_R_RESULT), 0);
        return result ;
    }

    protected int updateMapValue(String id , String value, String type) {
        String sql = " update  [table]  set value =? ,type =? where id =?";
        LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
        sqlparams.put("value", value);
        sqlparams.put("type", type);
        sqlparams.put("id", id);
        TLMsg updateMsg = createMsg().setAction(DB_UPDATE)
                .setParam(DB_P_SQL, sql)
                .setParam(DB_P_PARAMS, sqlparams);
        TLMsg resultMsg = putMsg(table, updateMsg);
        if (resultMsg == null)
            return 0;
        int result = cn.tianlong.tlobject.utils.TLDataUtils.parseInt(resultMsg.getParam(DB_R_RESULT), 0);
        return result ;
    }
    protected int insertMapValue(String id ,String key, String value, String type) {
        String sql = " replace into  [table] ( id ,mid,mkey,value,type ) values(?,?,?,?,?)";
        LinkedHashMap<String, Object> sqlparams = new LinkedHashMap<>();
        sqlparams.put("id", id);
        sqlparams.put("mid", name);
        sqlparams.put("mkey", key);
        sqlparams.put("value", value);
        sqlparams.put("type", type);
        TLMsg insertmsg = createMsg().setAction(DB_INSERT)
                .setParam(DB_P_SQL, sql)
                .setParam(DB_P_PARAMS, sqlparams);
        TLMsg resultMsg = putMsg(table, insertmsg);
        if (resultMsg == null)
            return 0;
        int result = cn.tianlong.tlobject.utils.TLDataUtils.parseInt(resultMsg.getParam(DB_R_RESULT), 0);
        return result ;
    }

    protected String getValueId(String key) {
        return name+":"+key;
    }

    /**
     * 获取数据类型
     * @param object
     * @return
     */
    protected  String getObjectType(Object object){
        String typeName=object.getClass().getName();
        int length= typeName.lastIndexOf(".");
        String type =typeName.substring(length+1);
        return type;
    }

    protected  Object getCache(String key){
        if(cacheMap ==null )
            return this;
        Long time = (Long) cacheMap.get("time");
        if(time ==null)
            return  this ;
        if(System.currentTimeMillis() > time)
        {
            cacheMap.clear();
            return  this ;
        }
        Map<String ,Object> map = (Map<String, Object>) cacheMap.get("map");
        if(map ==null)
            return this ;
        if(key !=null)
            // 未命中必须返回 this：map.get 返回 null 会被 get() 当成缓存命中，跳过数据库回查
            return map.containsKey(key) ? map.get(key) : this ;
        LinkedHashMap<String,Object> tmpmap =new LinkedHashMap<>() ;
        tmpmap.putAll(map);
        return tmpmap ;
    }

    protected Map<String, Object> getMapFromCache(){
        if (cacheMap == null)
            return null;
        Object timeObj = cacheMap.get("time");
        if (!(timeObj instanceof Number))
            return null;
        if (System.currentTimeMillis() > ((Number) timeObj).longValue()) {
            cacheMap.clear();
            return null;
        }
        if (cacheMap.containsKey("map"))
            return (Map<String, Object>) cacheMap.get("map");
        return null ;
    }

    /**
     * 写本地缓存：**只在缓存为空时写**（读一次即长期命中，直到过期或被本实例的写操作 clear）。
     * 注意：缓存是实例级的——另一个 MapInDB 实例改了同一个 mid，本实例读到的仍是旧值，
     * 直到 cacheExptime 到期。需要强一致时请把 cacheExptime 配 0（禁用本地缓存）。
     */
    protected synchronized void writeCache( Map<String ,Object> map){
        if(!cacheMap.isEmpty())
            return;
        Long time = System.currentTimeMillis() +cacheExptime ;
        // ConcurrentHashMap 不接受 null 值：嵌套 null 跳过不缓存（读取时按未命中回源，不 NPE）
        Map<String ,Object> tmpmap =new ConcurrentHashMap<>() ;
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (e.getKey() != null && e.getValue() != null)
                tmpmap.put(e.getKey(), e.getValue());
        }
        cacheMap.put("time",time) ;
        cacheMap.put("map", tmpmap) ;
    }
}
