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
    /** 按 cacheName+key 分片加锁：值写入与逐条过期时间更新必须原子，过期判断与删除也不能拆开 */
    private final Object[] keyLocks = new Object[64];
    {
        for (int i = 0; i < keyLocks.length; i++) keyLocks[i] = new Object();
    }
    private Object keyLock(String cacheName, String cacheKey) {
        int h = (String.valueOf(cacheName) + "\u0000" + String.valueOf(cacheKey)).hashCode();
        return keyLocks[(h & Integer.MAX_VALUE) % keyLocks.length];
    }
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
        if (!isValidCacheName(cacheName) || !isValidCacheKey(cacheKey))
            return this;
        Cache<Object, Object>  caffeine =caches.get(cacheName) ;
        if ( caffeine ==null )
            return this ;
        ConcurrentHashMap<String, Long> expiries = keyExpiries.get(cacheName);
        synchronized (keyLock(cacheName, cacheKey)) {
            if (expiries != null) {
                Long expireAt = expiries.get(cacheKey);
                if (expireAt != null && System.currentTimeMillis() >= expireAt) {
                    // 与 writeCache 共用同一把 key 锁：不会误删刚写入的新值/新过期时间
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
    }

    @Override
    public boolean deleteCache(String cacheName, String cacheKey, String valueType) {
        if (!isValidCacheName(cacheName) || !isValidCacheKey(cacheKey))
            return false;
        Cache<Object, Object>  caffeine =caches.get(cacheName) ;
        if ( caffeine ==null )
            return false ;
        synchronized (keyLock(cacheName, cacheKey)) {
            caffeine.invalidate(cacheKey);
            ConcurrentHashMap<String, Long> expiries = keyExpiries.get(cacheName);
            if (expiries != null)
                expiries.remove(cacheKey);
        }
        return true ;
    }

    @Override
    public boolean writeCache(String cacheName, String cacheKey, Object cacheValue, int exptime, String valueType) {
        if (!isValidCacheName(cacheName) || !isValidCacheKey(cacheKey))
            return false;
        // 与 TLMemoryCache 对齐：null 用哨兵存，读取时按未命中处理（Caffeine 的 put 不接受 null）
        if (cacheValue == null)
            cacheValue = this;
        // 先解析本条过期时间：负值按配置回退，未配置缓存名一律失败（动态缓存已存在时也必须同口径，
        // 旧实现只在首次创建时检查 exptime<0，之后 exptime=-1 写入成功且旧过期时间残留）
        long expireAt;
        if (exptime > 0) {
            expireAt = System.currentTimeMillis() + exptime * 60L * 1000L;
        } else if (exptime == 0) {
            expireAt = 0L;
        } else {
            Long configured = takeExptime(cacheName, exptime);
            if (configured == null || configured < 0)
                return false;
            expireAt = configured;
        }
        Cache<Object, Object>  caffeine =caches.get(cacheName) ;
        if ( caffeine ==null ) {
            caffeine = Caffeine.newBuilder().build();
            Cache<Object, Object> existing = caches.putIfAbsent(cacheName, caffeine);
            if (existing != null)
                caffeine = existing;
        }
        sweepExpired(cacheName, caffeine);
        synchronized (keyLock(cacheName, cacheKey)) {
            caffeine.put(cacheKey,cacheValue);
            ConcurrentHashMap<String, Long> expiries = keyExpiries.computeIfAbsent(cacheName, k -> new ConcurrentHashMap<>());
            if (expireAt > 0)
                expiries.put(cacheKey, expireAt);
            else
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
                String key = e.getKey();
                synchronized (keyLock(cacheName, key)) {
                    Long current = expiries.get(key);
                    if (current != null && current <= now) {
                        caffeine.invalidate(key);
                        expiries.remove(key, current);
                    }
                }
            }
        }
    }
}
