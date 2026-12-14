package cn.tianlong.tlobject.redis;


import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.db.TLBaseDataUnit;
import cn.tianlong.tlobject.modules.LogLevel;
import redis.clients.jedis.Jedis;
import java.util.Set;

/**
 * 创建日期：${Date}${time}
 * 描述:
 * 作者:tianlong
 */
public abstract class TLRedisTable extends TLBaseDataUnit {
    protected int databaseIndex=0;
    protected String prefix="";
    protected int expire =0;
    public TLRedisTable() {
        super();
    }
    public TLRedisTable(String name ) {
        super(name);
    }
    public TLRedisTable(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);

    }
    @Override
    protected void initProperty()  {
        if(params!=null && params.get("prefix")!=null)
            prefix= params.get("prefix");
        else
            prefix = name+"_" ;
        if(params!=null && params.get("databaseIndex")!=null)
            databaseIndex= Integer.parseInt(params.get("databaseIndex"));
        if(params!=null && params.get("expire")!=null)
        {
            String expireStr = params.get("expire");
            String numberStr = expireStr.substring(0,expireStr.length() - 1);
            int number = Integer.parseInt(numberStr);
            String unitStr = expireStr.substring(expireStr.length() - 1).toLowerCase();
            if(unitStr.equals("s"))
               expire= number;
            else if(unitStr.equals("m"))
                expire=number *60 ;
            else if(unitStr.equals("h"))
                expire=number *60 *60 ;
            else if(unitStr.equals("d"))
                expire=number *60 * 60 * 24;
            else
                expire=number ;
        }
        super.initProperty();
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = null;
        switch (msg.getAction()) {
            case "setConnection":
                setConnection( fromWho,  msg);
                break;
            case "getRedis":
                returnMsg=getRedis( fromWho,  msg);
                break;
            default:
                returnMsg=super.checkMsgAction(fromWho,msg);
        }
        return returnMsg;
    }

    private TLMsg getRedis(Object fromWho, TLMsg msg) {
        String type = (String) msg.getParam(REDIS_DOTYPE);
        Jedis  jedis;
        if(type==null || !type.equals("read"))
            jedis= (Jedis) getConnection(null);
        else
            jedis= (Jedis) getConnection("read");
        return  createMsg().setParam(REDIS_OBJ,jedis);
    }
    public String getPrefix(){
        return prefix;
    }
    public void setPrefix(String prefix){
       this.prefix =prefix;
    }
    public String getKey(String key){
        return prefix+key;
    }
    /** 消息数值参数兼容 Integer/Long/Double/String（Gson 读回数字是 Double，直接 (Long) 会 CCE） */
    protected static Long toLong(Object v, Long def) {
        if (v == null) return def;
        if (v instanceof Number) return ((Number) v).longValue();
        try { return Long.parseLong(String.valueOf(v).trim()); }
        catch (NumberFormatException e) { return def; }
    }
    public Jedis getRedis(String connType){
       return (Jedis) getConnection( connType);
    }
    public Long expire(String key,int time) {
        key=prefix+key;
        Jedis jedis = (Jedis) getConnection(null);
        if(jedis ==null)
            return null ;
        try {
            Long result =jedis.expire(key,time);
            return result ;
        } finally {
            try { jedis.close(); } catch (Exception ignored) { }
        }
    }
    public Long expireAt(String key, long unixTime) {
        key=prefix+key;
        Jedis jedis = (Jedis) getConnection(null);
        if(jedis ==null)
            return null ;
        try {
            Long result =jedis.expireAt(key,unixTime);
            return result ;
        } finally {
            try { jedis.close(); } catch (Exception ignored) { }
        }
    }

    public Long del(String key) {
        key=prefix+key;
        Jedis jedis = (Jedis) getConnection(null);
        if(jedis ==null)
            return null ;
        try {
            Long result =jedis.del(key);
            return result ;
        } finally {
            try { jedis.close(); } catch (Exception ignored) { }
        }
    }
    public Long del(String... key) {
        for(int i=0 ; i<key.length; i++)
            key[i]=prefix+key[i];
        Jedis jedis = (Jedis) getConnection(null);
        if(jedis ==null)
            return null ;
        try {
            Long result =jedis.del(key);
            return result ;
        } finally {
            try { jedis.close(); } catch (Exception ignored) { }
        }
    }
    public Set<String> keys(String pattern){
        pattern=prefix+pattern;
        Jedis jedis = (Jedis) getConnection("read");
        if(jedis ==null)
            return null ;
        try {
            Set<String> result =jedis.keys(pattern);
            return result ;
        } finally {
            try { jedis.close(); } catch (Exception ignored) { }
        }
    }
    public Boolean exists(String key){
        key=prefix+key;
        Jedis jedis = (Jedis) getConnection("read");
        if(jedis ==null)
            return null ;
        try {
            boolean result =jedis.exists(key);
            return result ;
        } finally {
            try { jedis.close(); } catch (Exception ignored) { }
        }
    }
    public Long exists(String... key) {
        for(int i=0 ; i<key.length; i++)
            key[i]=prefix+key[i];
        Jedis jedis = (Jedis) getConnection("read");
        if(jedis ==null)
            return null ;
        try {
            Long result =jedis.exists(key);
            return result ;
        } finally {
            try { jedis.close(); } catch (Exception ignored) { }
        }
    }
    @Override
    protected Object getConnection(String connType){
        Object redis =super.getConnection(connType);
        if(redis instanceof Jedis) {
            Jedis jedis = (Jedis) redis;
            try {
                jedis.select(databaseIndex);
            } catch (RuntimeException e) {
                // select 失败（Redis 抖动/库号非法）也必须归还连接，否则借用出去的 Jedis 泄漏
                try { jedis.close(); } catch (Exception ignored) { }
                throw e;
            }
        }
        return redis ;
    }
    public Jedis getConn(String connType){
        return (Jedis) getConnection(connType);
    }

    protected void connClose(Jedis conn){
        if(this.conn==null) {
            try {
                conn.close();
            } catch (Exception e) {
                putLog("connClose",LogLevel.WARN);
            }
        }
        else
            return;
    }
    protected void readconnClose(Jedis readconn){
        if(this.readconn==null) {
            try {
                readconn.close();
            } catch (Exception e) {
                putLog("connClose",LogLevel.WARN);
            }
        }
        else
            return;
    }
}
