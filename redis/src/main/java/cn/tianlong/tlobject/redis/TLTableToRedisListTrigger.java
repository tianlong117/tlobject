package cn.tianlong.tlobject.redis;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.*;

/**
 * 创建日期：${Date}${time}
 * 描述: 数据库表映射为redis的List数据，数据库主键不唯一，每个主键为一个redis的key。
 *      数据库表通过主键查询，自动转为redis操作
 * 作者:tianlong
 */
public class TLTableToRedisListTrigger extends TLBaseTriggerForTableToRedis {

    protected  boolean ifQueryDb=false;  /* 如果redis查询不到是否继续在数据库表中查询  */
    protected  boolean ifAutoSaveOnQuery=false;   /* 数据库查询是否自动存储到redis里 */
    protected  String tbMainKey;
    protected  final Gson gson = new Gson();

    public TLTableToRedisListTrigger(String name ) {
        super(name);
    }
    public TLTableToRedisListTrigger(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }


    @Override
    protected void initProperty() {
        super.initProperty();
        if(params !=null && params.get("ifQueryDb")!=null)
            ifQueryDb =Boolean.parseBoolean(params.get("ifQueryDb"));
        if(params !=null && params.get("ifAutoSaveOnQuery")!=null)
            ifAutoSaveOnQuery =Boolean.parseBoolean(params.get("ifAutoSaveOnQuery"));
        if(params !=null && params.get("tbMainKey")!=null)
            tbMainKey =params.get("tbMainKey");
    }
    @Override
    protected TLMsg onDelete(Object fromWho, TLMsg msg) {
        TLMsg nmsg=(TLMsg) msg.getSystemParam(DOWITHMSG);
        LinkedHashMap<String ,Object> sqlParams = (LinkedHashMap<String, Object>) nmsg.getParam(DB_P_PARAMS);
        String rediskey = getRedisKey(sqlParams);
        if(rediskey ==null)
            return null;
        if(fields !=null && fields.size() ==1)
        {
            String key = fields.keySet().iterator().next();
            Object value =sqlParams.get(key);
            if(value ==null)
                 return (TLMsg) msg.getParam(PRERESULT);
            ((TLRedisList)redisTable).lrem(rediskey, 0, value.toString());
        }
        else if(tbMainKey!=null)
             deleteByMainkey(nmsg);
        return (TLMsg) msg.getParam(PRERESULT);
    }
    protected long deleteByMainkey(TLMsg msg){
        LinkedHashMap<String ,Object> sqlParams = (LinkedHashMap<String, Object>) msg.getParam(DB_P_PARAMS);
        String rediskey = getRedisKey(sqlParams);
        String mainKey = (String) sqlParams.get(tbMainKey);
        int i=0;
        long result=0L;
        Type type = new TypeToken<Map<String, Object>>() {}.getType();
        Long size =((TLRedisList)redisTable).llen(rediskey);
        if (size == null)
            return 0L;
        while (i < size) {
             String value= ((TLRedisList)redisTable).lindex(rediskey,i);
             if (value == null)
                 break;
             Map<String ,Object> data = gson.fromJson(value,type);
             if(data != null && mainKey != null
                     && mainKey.equals(String.valueOf(data.get(tbMainKey))))
             {
                 result= ((TLRedisList)redisTable).lrem(rediskey,0,value);
                 break;
             }
            i++ ;
        }
        return result;
    }
    @Override
    protected TLMsg onInsert(Object fromWho, TLMsg msg) {
        TLMsg nmsg=(TLMsg) msg.getSystemParam(DOWITHMSG);
        LinkedHashMap<String ,Object> sqlParams = (LinkedHashMap<String, Object>) nmsg.getParam(DB_P_PARAMS);
        lpushRedisTable(sqlParams,null);
        return  (TLMsg) msg.getParam(PRERESULT);
    }

    protected Long  lpushRedisTable(Map<String,Object> sqlParams,String rediskey) {
        if(rediskey ==null)
           rediskey = getRedisKey(sqlParams);
        if(rediskey ==null)
            return null;
        if(fields !=null )
        {
            if(fields.size() ==1)
            {
                Object value=null;
                for(String field : fields.keySet())
                    value =sqlParams.get(field);
                return   ((TLRedisList)redisTable).lpush(rediskey,  value.toString());
            }
            else
            {
                HashMap<String,Object>  redisMap =new HashMap<>();
                for(String field : fields.keySet())
                    redisMap.put(field,sqlParams.get(field));
                return ((TLRedisList)redisTable).lpush(rediskey,redisMap);
            }
        }
        else
            return  ((TLRedisList)redisTable).lpush(rediskey,sqlParams);
    }

    @Override
    protected TLMsg onUpdate(Object fromWho, TLMsg msg) {
        // 更新后先移除旧值再插入：只调 onInsert 会追加新值而旧值残留（重复/脏数据）
        TLMsg nmsg = (TLMsg) msg.getSystemParam(DOWITHMSG);
        if (nmsg != null) {
            LinkedHashMap<String, Object> sqlParams = (LinkedHashMap<String, Object>) nmsg.getParam(DB_P_PARAMS);
            if (sqlParams != null && fields != null && fields.size() == 1) {
                String key = fields.keySet().iterator().next();
                Object value = sqlParams.get(key);
                String rediskey = getRedisKey(sqlParams);
                if (rediskey != null) {
                    // 旧成员值改写的新值不同：若能从未改写的 WHERE 等值条件取到旧值先删旧
                    Object oldValue = conditionValueOf(nmsg, key);
                    if (oldValue != null && (value == null || !oldValue.toString().equals(value.toString())))
                        ((TLRedisList) redisTable).lrem(rediskey, 0, oldValue.toString());
                    if (value != null)
                        ((TLRedisList) redisTable).lrem(rediskey, 0, value.toString()); // 同值去重
                }
            } else if (tbMainKey != null) {
                deleteByMainkey(nmsg);   // 多字段/整行 JSON：按主键值移除旧行（主键不变时命中）
            }
        }
        return onInsert(fromWho, msg);
    }

    /** 从更新消息的 WHERE 等值条件里取旧值（取不到返回 null） */
    protected Object conditionValueOf(TLMsg nmsg, String field) {
        try {
            Object cond = nmsg.getParam(DB_P_SQLCONDITION);
            if (cond instanceof cn.tianlong.tlobject.db.TLDBSqlCondition)
                return ((cn.tianlong.tlobject.db.TLDBSqlCondition) cond).getConditionValue(field);
        } catch (Exception ignored) { }
        return null;
    }

    @Override
    protected TLMsg onQuery(Object fromWho, TLMsg msg) {
        TLMsg preResultMsg =(TLMsg) msg.getParam(PRERESULT);
        TLMsg nmsg=(TLMsg) msg.getSystemParam(DOWITHMSG);
        if(preResultMsg ==null)
            return getValueFromRedis(nmsg);
        else
            return afterQuery(preResultMsg);
    }

    protected TLMsg afterQuery(TLMsg preResultMsg) {
        if(ifAutoSaveOnQuery==false)
            return preResultMsg ;
        Object dbresult =  preResultMsg.getParam(DB_R_RESULT);
        if(dbresult instanceof  List)
        {
            if((( List)dbresult).size() >0)
              for (Map redisData : ( List<Map>)dbresult){
                  pushIfAbsent(redisData);
              }
        }
        else  if(dbresult instanceof Map){
            pushIfAbsent((Map<String, Object>) dbresult);
        }
        return preResultMsg ;
    }
    /** 自动回源写缓存：先移除同值再 lpush，重复查询不会把同一行不断插入 List */
    @SuppressWarnings("unchecked")
    protected void pushIfAbsent(Map<String, Object> row) {
        if (row == null)
            return;
        String rediskey = getRedisKey(row);
        if (rediskey == null)
            return;
        String valueStr = null;
        if (fields != null) {
            if (fields.size() == 1) {
                String key = fields.keySet().iterator().next();
                Object v = row.get(key);
                if (v == null) return;
                valueStr = v.toString();
            } else {
                HashMap<String, Object> redisMap = new HashMap<>();
                for (String field : fields.keySet())
                    redisMap.put(field, row.get(field));
                valueStr = new Gson().toJson(redisMap);
            }
        } else {
            valueStr = new Gson().toJson(row);
        }
        if (valueStr != null)
            ((TLRedisList) redisTable).lrem(rediskey, 0, valueStr);
        lpushRedisTable(row, null);
    }

    protected String getLast(String rediskey){

        if(rediskey ==null)
            return null;
        List<String> result = ((TLRedisList)redisTable).lrange(rediskey,-1,-1);
        if( result ==null)
            return null ;
        if(result.size()==0)
            return null;
        return result.get(0);
    }
    @Override
    protected TLMsg getValueFromRedis(TLMsg msg){
        LinkedHashMap<String ,Object> sqlParams = (LinkedHashMap<String, Object>) msg.getParam(DB_P_PARAMS);
        String rediskey = getRedisKey(sqlParams);
        if(rediskey ==null)
            return null;
        int start=0;
        if(sqlParams.get(DB_P_LIMITSTART) !=null)
           start = cn.tianlong.tlobject.utils.TLDataUtils.parseInt(sqlParams.get(DB_P_LIMITSTART), 0);
        int end=-1;
        if(sqlParams.get(DB_P_LIMITNUMB) !=null)
            end = start + cn.tianlong.tlobject.utils.TLDataUtils.parseInt(sqlParams.get(DB_P_LIMITNUMB), 0)-1;
        if (start < 0) start = 0;
        Long tableLen = ((TLRedisList)redisTable).llen(rediskey);
        if (tableLen == null) {
            if (ifQueryDb == false)
                return msg.setSystemParam(MODULE_DONEXTMSG, false);
            else
                return null;
        }
        // 分页：只要起始下标在范围内就是命中（末页 limit 大于剩余条数时 lrange 会自动截断）。
        // 旧判断 tableLen < end+1 在"limit 超过剩余条数"时直接判未命中 → 明明有数据却返回空/回源
        if (start >= tableLen) {
            if (ifQueryDb == false)
                return msg.setSystemParam(MODULE_DONEXTMSG, false);
            else
                return null;
        }
        List<String> result =  ((TLRedisList)redisTable).lrange(rediskey,start,end);
        if( result ==null)
        {
            if(ifQueryDb==false)
                return msg.setSystemParam(MODULE_DONEXTMSG,false);
            else
                return null ;
        }
        if(result.size()>0)
        {
           if(fields !=null && fields.size()==1)
               return msg.setParam(DB_R_RESULT,result).setSystemParam(MODULE_DONEXTMSG,false);
           else
            {
                List<Map> dbresult =new ArrayList();
                Type type = new TypeToken<Map<String, Object>>() {}.getType();
                        for (String value :result)
                {
                    Map<String ,Object> data = gson.fromJson(value,type);
                    dbresult.add( data);
                }
                return msg.setParam(DB_R_RESULT,dbresult).setSystemParam(MODULE_DONEXTMSG,false);
            }
        }
        else if(ifQueryDb==false)
            return msg.setSystemParam(MODULE_DONEXTMSG,false);
        else
            return null ;
    }

}
