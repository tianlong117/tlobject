package cn.tianlong.tlobject.redis;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import java.util.*;

/**
 * 创建日期：${Date}${time}
 * 描述: 数据库表映射为redis的List数据，数据库主键不唯一，每个主键为一个redis的key。
 *      数据库表通过主键查询，自动转为redis操作
 * 作者:tianlong
 */
public class TLTableToRedisSetTrigger extends TLBaseTriggerForTableToRedis {

    protected  boolean ifQueryDb=false;  /* 如果redis查询不到是否继续在数据库表中查询  */
    protected  boolean ifAutoSaveOnQuery=false;   /* 数据库查询是否自动存储到redis里 */
    protected  String tbMainKey;

    public TLTableToRedisSetTrigger(String name ) {
        super(name);
    }
    public TLTableToRedisSetTrigger(String name , TLObjectFactory modulefactory){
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
            ((TLRedisSet)redisTable).srem(rediskey,  value.toString());
        }
        return (TLMsg) msg.getParam(PRERESULT);
    }
    @Override
    protected TLMsg onInsert(Object fromWho, TLMsg msg) {
        TLMsg nmsg=(TLMsg) msg.getSystemParam(DOWITHMSG);
        LinkedHashMap<String ,Object> sqlParams = (LinkedHashMap<String, Object>) nmsg.getParam(DB_P_PARAMS);
        insertRedisTable(sqlParams);
        return (TLMsg) msg.getParam(PRERESULT);
    }

    protected void insertRedisTable(Map<String, Object> sqlParams) {
        if (sqlParams == null)
            return;
        String rediskey = getRedisKey(sqlParams);
        if (rediskey == null)
            return;
        if (fields != null && fields.size() == 1) {
            String key = fields.keySet().iterator().next();
            Object value = sqlParams.get(key);
            if (value != null)
                ((TLRedisSet) redisTable).sadd(rediskey, value.toString());
        }
    }

    @Override
    protected TLMsg onUpdate(Object fromWho, TLMsg msg) {
        // 更新后先移除旧成员再插入：只调 onInsert 时字段值变更会令旧值残留成重复脏数据
        TLMsg nmsg = (TLMsg) msg.getSystemParam(DOWITHMSG);
        if (nmsg != null && fields != null && fields.size() == 1) {
            LinkedHashMap<String, Object> sqlParams = (LinkedHashMap<String, Object>) nmsg.getParam(DB_P_PARAMS);
            if (sqlParams != null) {
                String key = fields.keySet().iterator().next();
                String rediskey = getRedisKey(sqlParams);
                if (rediskey != null) {
                    Object oldValue = null;
                    try {
                        Object cond = nmsg.getParam(DB_P_SQLCONDITION);
                        if (cond instanceof cn.tianlong.tlobject.db.TLDBSqlCondition)
                            oldValue = ((cn.tianlong.tlobject.db.TLDBSqlCondition) cond).getConditionValue(key);
                    } catch (Exception ignored) { }
                    Object value = sqlParams.get(key);
                    if (oldValue != null && (value == null || !oldValue.toString().equals(value.toString())))
                        ((TLRedisSet) redisTable).srem(rediskey, oldValue.toString());
                    if (value != null)
                        ((TLRedisSet) redisTable).srem(rediskey, value.toString());   // 同值去重
                }
            }
        }
        return onInsert(fromWho, msg);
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
    @Override
    protected TLMsg getValueFromRedis(TLMsg msg) {
        LinkedHashMap<String ,Object> sqlParams = (LinkedHashMap<String, Object>) msg.getParam(DB_P_PARAMS);
        String rediskey = getRedisKey(sqlParams);
        if(rediskey ==null)
            return null;
        if(fields !=null && fields.size() ==1)
        {
            String key = fields.keySet().iterator().next();
            if(sqlParams.containsKey(key))
            {
                Object value = sqlParams.get(key);
                Boolean ifExist = ((TLRedisSet)redisTable).sismember(rediskey,  value.toString());
                List result = new ArrayList();
                if(ifExist)
                    result.add(value);
                return msg.setParam(DB_R_RESULT,result).setSystemParam(MODULE_DONEXTMSG,false);
            }
            else {
                List<HashMap<String,Object>> dbdata;
                if(sqlParams.get(DB_P_LIMITNUMB) ==null)
                {
                    Set<String> members = ((TLRedisSet)redisTable).smembers(rediskey );
                    if(members ==null || members.size()==0)
                    {
                        if(ifQueryDb)
                            return (TLMsg) msg.getParam(PRERESULT);
                        else
                            return msg.setSystemParam(MODULE_DONEXTMSG,false);
                    }
                    dbdata = redisToDbdata(members,key);
                }
                else {
                    // Set 无序：按字典序排序后按 limit start/numb 切片，保证分页起点和结果可重复
                    // （旧实现用 SRANDMEMBER，随机且忽略 offset，和数据库分页不等价）
                    Set<String> all = ((TLRedisSet) redisTable).smembers(rediskey);
                    List<String> members = new ArrayList<>();
                    if (all != null) {
                        members.addAll(all);
                        Collections.sort(members);
                    }
                    int start = 0;
                    Object startObj = sqlParams.get(DB_P_LIMITSTART);
                    if (startObj instanceof Number) start = ((Number) startObj).intValue();
                    else if (startObj != null) {
                        try { start = Integer.parseInt(String.valueOf(startObj).trim()); } catch (NumberFormatException ignored) { }
                    }
                    Object numbObj = sqlParams.get(DB_P_LIMITNUMB);
                    int numb = numbObj instanceof Number ? ((Number) numbObj).intValue()
                            : Integer.parseInt(String.valueOf(numbObj).trim());
                    if (start < 0) start = 0;
                    if (start >= members.size()) members = new ArrayList<>();
                    else {
                        int end = Math.min(start + Math.max(numb, 0), members.size());
                        members = new ArrayList<>(members.subList(start, end));
                    }
                    if(members.size()==0)
                    {
                        if(ifQueryDb)
                            return (TLMsg) msg.getParam(PRERESULT);
                        else
                            return msg.setSystemParam(MODULE_DONEXTMSG,false);
                    }
                    dbdata = redisToDbdata(members,key);
                }
                return msg.setParam(DB_R_RESULT,dbdata).setSystemParam(MODULE_DONEXTMSG,false);
            }
        }
        return (TLMsg) msg.getParam(PRERESULT);
    }

    @SuppressWarnings("unchecked")
    protected TLMsg afterQuery(TLMsg preResultMsg) {
        if (ifAutoSaveOnQuery == false)
            return preResultMsg;
        Object dbresult = preResultMsg.getParam(DB_R_RESULT);
        if (dbresult instanceof List) {
            for (Object row : (List) dbresult)
                if (row instanceof Map)
                    insertRedisTable((Map<String, Object>) row);
        } else if (dbresult instanceof Map) {
            insertRedisTable((Map<String, Object>) dbresult);
        }
        return preResultMsg;
    }
}
