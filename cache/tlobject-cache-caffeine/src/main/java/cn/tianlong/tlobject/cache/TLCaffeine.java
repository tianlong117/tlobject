package cn.tianlong.tlobject.cache;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLObjectFactory;

import cn.tianlong.tlobject.utils.TLDataUtils;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public class TLCaffeine extends TLBaseCache {

    // writeCache 会并发动态创建条目，HashMap 非线程安全
    private final ConcurrentHashMap<String ,Cache<Object, Object>> caches = new ConcurrentHashMap<>();
    /**
     * 逐条过期时间（毫秒时间戳）。Caffeine 本身只有缓存级 TTL，
     * 用这张表对齐其他缓存实现的"每次 writeCache 的 exptime 生效"语义。
     */
    protected final ConcurrentHashMap<String, ConcurrentHashMap<String, Long>> keyExpiries = new ConcurrentHashMap<>();
    public TLCaffeine(){
        super();
    }
    public TLCaffeine(String name ){
        super(name);
    }
    public TLCaffeine(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }

    @Override
    protected TLBaseModule init() {
        super.init();
        for(String cacheName :cacheTables.keySet()){
            HashMap<String, String> config =cacheTables.get(cacheName) ;
            if(config !=null && !config.isEmpty() )
            {
                Cache<Object, Object> caffeineModule =creatCaffeine(config);
                caches.put(cacheName,caffeineModule);
            }
        }
        return this;
    }

    private Cache<Object, Object> creatCaffeine(HashMap<String,String> config) {
        Caffeine<Object, Object>  caffeine = Caffeine.newBuilder();
        int maximumSize =TLDataUtils.parseInt(config.get("maximumSize"),0) ;
        if(maximumSize >0) caffeine.maximumSize(maximumSize);
        int expireAfterAccess =TLDataUtils.parseInt(config.get("expireAfterAccess"),0) ;
        int expireAfterWrite =TLDataUtils.parseInt(config.get("expireAfterWrite"),0) ;
        if(expireAfterAccess >0)
            caffeine.expireAfterAccess(expireAfterAccess,TimeUnit.SECONDS);
        else if(expireAfterWrite >0)
            caffeine.expireAfterWrite(expireAfterWrite,TimeUnit.SECONDS);
        // refresh 与 expire 是正交配置：Caffeine 允许 expire 后再配 refresh，
        // 原来放在 else 里导致配了 expireAfterWrite/Access 时 refresh 被静默忽略
        int refreshAfterWrite =TLDataUtils.parseInt(config.get("refreshAfterWrite"),0) ;
        if(refreshAfterWrite >0)
            caffeine.refreshAfterWrite(refreshAfterWrite,TimeUnit.SECONDS);
        return caffeine.build() ;
    }

    @Override
    public Object getCache(String cacheName, String cacheKey, String valueType) {
        Cache<Object, Object>  caffeine =caches.get(cacheName) ;
        if ( caffeine ==null )
            return this ;
        ConcurrentHashMap<String, Long> expiries = keyExpiries.get(cacheName);
        if (expiries != null) {
            Long expireAt = expiries.get(cacheKey);
            if (expireAt != null && System.currentTimeMillis() >= expireAt) {
                caffeine.invalidate(cacheKey);
                expiries.remove(cacheKey, expireAt);
                return this;
            }
        }
        Object value = caffeine.getIfPresent(cacheKey) ;
        if (value ==null) {
            if (expiries != null)
                expiries.remove(cacheKey);      // Caffeine 已淘汰：同步清理过期表
            return this ;
        }
        return value ;
    }

    @Override
    public boolean deleteCache(String cacheName, String cacheKey, String valueType) {
        Cache<Object, Object>  caffeine =caches.get(cacheName) ;
        if ( caffeine ==null )
            return false ;
         caffeine.invalidate(cacheKey);
         ConcurrentHashMap<String, Long> expiries = keyExpiries.get(cacheName);
         if (expiries != null)
             expiries.remove(cacheKey);
         return true ;
    }

    @Override
    public boolean writeCache(String cacheName, String cacheKey, Object cacheValue, int exptime, String valueType) {
        // 与 TLMemoryCache 对齐：null 用哨兵存，读取时按未命中处理（Caffeine 的 put 不接受 null）
        if (cacheValue == null)
            cacheValue = this;
        Cache<Object, Object>  caffeine =caches.get(cacheName) ;
        if ( caffeine ==null ) {
            // 未配置的缓存名：给了过期时间（0=永久 / >0=逐条）就动态创建；
            // 只有"未配置且未给过期时间"才失败（与其他缓存实现的 takeExptime 口径一致）
            if (exptime < 0)
                return false;
            caffeine = Caffeine.newBuilder().build();
            caches.put(cacheName, caffeine);
        }
        sweepExpired(cacheName, caffeine);
        caffeine.put(cacheKey,cacheValue);
        if (exptime > 0) {
            keyExpiries.computeIfAbsent(cacheName, k -> new ConcurrentHashMap<>())
                    .put(cacheKey, System.currentTimeMillis() + exptime * 60L * 1000L);
        } else if (exptime == 0) {
            ConcurrentHashMap<String, Long> expiries = keyExpiries.get(cacheName);
            if (expiries != null)
                expiries.remove(cacheKey);
        }
        return true ;
    }

    /** 清理该缓存名下已过期的逐条记录（无人读取的过期条目靠写入时顺带回收） */
    private void sweepExpired(String cacheName, Cache<Object, Object> caffeine) {
        ConcurrentHashMap<String, Long> expiries = keyExpiries.get(cacheName);
        if (expiries == null || expiries.isEmpty())
            return;
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Long> e : expiries.entrySet()) {
            Long expireAt = e.getValue();
            if (expireAt != null && expireAt <= now) {
                caffeine.invalidate(e.getKey());
                expiries.remove(e.getKey(), expireAt);
            }
        }
    }
}
