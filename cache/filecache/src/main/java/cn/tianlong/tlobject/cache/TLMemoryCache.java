package cn.tianlong.tlobject.cache;


import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

import static cn.tianlong.tlobject.cache.TLParamString.CACHE_P_EXPTTIME;
import static cn.tianlong.tlobject.cache.TLParamString.CACHE_P_VALUE;
import static java.lang.Thread.sleep;

public class TLMemoryCache extends TLBaseCache {

    protected ConcurrentHashMap<String, ConcurrentHashMap<String, ConcurrentHashMap<String, Object>>> cacheDatas = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentLinkedDeque<String>> cacheKeysOrder = new ConcurrentHashMap<>();
    protected int maxSize = 0;  // 每个 cacheName 最大条目数，0=不限制
    /** 清理线程退出标志：模块 destroy/reload 时必须停止，否则旧线程随实例泄漏 */
    private volatile boolean cleanupRunning = true;
    private Thread cleanupThread;

    public TLMemoryCache() {
        super();
    }

    public TLMemoryCache(String name) {
        super(name);
    }

    public TLMemoryCache(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }

    @Override
    protected TLBaseModule init() {
        super.init();
        if (params != null && params.get("maxSize") != null)
            maxSize = Integer.parseInt(params.get("maxSize"));
        if(cacheTables !=null)
        {
            for (String cacheName : cacheTables.keySet()) {
                ConcurrentHashMap<String, ConcurrentHashMap<String, Object>> cacheMap = new ConcurrentHashMap<>();
                cacheDatas.put(cacheName, cacheMap);
                cacheKeysOrder.put(cacheName, new ConcurrentLinkedDeque<>());
            }
        }
        cleanupRunning = true;
        cleanupThread = new Thread(()->{
            while (cleanupRunning){
                try{
                    sleep(2000);
                    if (!cleanupRunning) break;
                    if(!cacheDatas.isEmpty())
                    {
                        for(Map.Entry<String, ConcurrentHashMap<String, ConcurrentHashMap<String, Object>>> entry : cacheDatas.entrySet()){
                            String cacheName = entry.getKey();
                            ConcurrentHashMap<String, ConcurrentHashMap<String, Object>> caches = entry.getValue();
                            ConcurrentLinkedDeque<String> keyDeque = cacheKeysOrder.get(cacheName);
                            synchronized (caches) {
                                for(String key : new java.util.ArrayList<>(caches.keySet())){
                                    ConcurrentHashMap<String, Object> cacheData = caches.get(key);
                                    if (cacheData == null) continue;
                                    Object timeObj = cacheData.get(CACHE_P_EXPTTIME);
                                    if (!(timeObj instanceof Number)) { caches.remove(key); if (keyDeque != null) keyDeque.remove(key); continue; }
                                    long time = ((Number) timeObj).longValue();
                                    if (time == 0L || System.currentTimeMillis() < time)
                                        continue;
                                    else {
                                        caches.remove(key);
                                        if (keyDeque != null) keyDeque.remove(key);
                                    }
                                }
                            }
                        }
                    }
                }catch (InterruptedException e){
                    Thread.currentThread().interrupt();
                    break;
                }catch (Exception e){
                    putLog("缓存清理线程错误",LogLevel.ERROR,"init");
                }
            }
        });
        cleanupThread.setDaemon(true);
        cleanupThread.start();
        return this;
    }

    @Override
    protected TLMsg destroy(Object fromWho, TLMsg msg) {
        cleanupRunning = false;
        if (cleanupThread != null)
            cleanupThread.interrupt();
        return super.destroy(fromWho, msg);
    }
    private ConcurrentHashMap<String, HashMap<String, String>> ensureCacheTables() {
        ConcurrentHashMap<String, HashMap<String, String>> tables = cacheTables;
        if (tables == null) {
            synchronized (this) {
                if (cacheTables == null)
                    cacheTables = new ConcurrentHashMap<>();
                tables = cacheTables;
            }
        }
        return tables;
    }

    public boolean addCache(String cacheName,String exptime){
        if (!isValidCacheName(cacheName))
            return false;
        final ConcurrentHashMap<String, HashMap<String, String>> tables = ensureCacheTables();
        if (cacheDatas.containsKey(cacheName) || tables.containsKey(cacheName))
            return false ;
        HashMap<String,String> cacheParam =new HashMap<>() ;
        if(exptime !=null)
             cacheParam.put(CACHE_P_EXPTTIME,exptime);
        // 建表与 writeCache 的 computeIfAbsent 在同一 cacheDatas key 上原子竞争：
        // 已存在（初始化/并发写/并发 addCache）时绝不能用新 Map 覆盖旧 Map，
        // 否则旧数据丢失、不同线程还会拿到不同 Map 作为 synchronized 锁。
        final boolean[] created = {false};
        cacheDatas.compute(cacheName, (k, existing) -> {
            if (existing != null)
                return existing;
            if (tables.containsKey(k))
                return null;
            created[0] = true;
            return new ConcurrentHashMap<>();
        });
        if (!created[0])
            return false;
        // 配置也只在本次成功建表时写入；putIfAbsent 避免与并发配置互相覆盖
        tables.putIfAbsent(cacheName, cacheParam);
        cacheKeysOrder.computeIfAbsent(cacheName, k -> new ConcurrentLinkedDeque<>());
        return true ;
    }
    @Override
    public Object getCache(String cacheName, String cacheKey, String valueType) {
        if (!isValidCacheName(cacheName) || !isValidCacheKey(cacheKey))
            return this;
        if (cacheDatas == null)
            return this;
        ConcurrentHashMap<String, ConcurrentHashMap<String, Object>> cacheMap = cacheDatas.get(cacheName);
        if (cacheMap == null)
            return this;
        ConcurrentLinkedDeque<String> keyDeque = cacheKeysOrder.get(cacheName);
        // 与 writeCache 共用 cacheMap 锁：读到的 exptime+value 是完整的一对，
        // 过期删除也不会与并发写入交错误删新值
        synchronized (cacheMap) {
            ConcurrentHashMap<String, Object> cacheData = cacheMap.get(cacheKey);
            if (cacheData == null || cacheData.isEmpty())
                return this;
            Object timeObj = cacheData.get(CACHE_P_EXPTTIME);
            if (!(timeObj instanceof Number)) {
                cacheMap.remove(cacheKey);
                if (keyDeque != null) keyDeque.remove(cacheKey);
                return this;
            }
            long time = ((Number) timeObj).longValue();
            if (time == 0L || System.currentTimeMillis() < time) {
                if (keyDeque != null) {
                    keyDeque.remove(cacheKey);
                    keyDeque.addLast(cacheKey);
                }
                return cacheData.get(CACHE_P_VALUE);
            } else {
                cacheMap.remove(cacheKey);
                if (keyDeque != null) keyDeque.remove(cacheKey);
                return this;
            }
        }
    }

    private void removeOrderKey(String cacheName, String cacheKey) {
        ConcurrentLinkedDeque<String> keyDeque = cacheKeysOrder.get(cacheName);
        if (keyDeque != null)
            keyDeque.remove(cacheKey);
    }

    @Override
    public boolean deleteCache(String cacheName, String cacheKey, String valueType) {
        if (!isValidCacheName(cacheName) || !isValidCacheKey(cacheKey))
            return false;
        if (cacheDatas == null)
            return false;
        ConcurrentHashMap<String, ConcurrentHashMap<String, Object>> cacheMap = cacheDatas.get(cacheName);
        if (cacheMap == null)
            return false;
        synchronized (cacheMap) {
            if (cacheMap.containsKey(cacheKey)) {
                cacheMap.remove(cacheKey);
                ConcurrentLinkedDeque<String> keyDeque = cacheKeysOrder.get(cacheName);
                if (keyDeque != null) keyDeque.remove(cacheKey);
            }
        }
        return true;
    }

    @Override
    public boolean writeCache(String cacheName, String cacheKey, Object cacheValue, int exptime, String valueType) {
        if (!isValidCacheName(cacheName) || !isValidCacheKey(cacheKey))
            return false;

        if(cacheValue ==null)
            cacheValue = this  ;
        long cacheExptime = takeExptime(cacheName, exptime);
        if (cacheExptime < 0L)
            return false;
        ConcurrentHashMap<String, ConcurrentHashMap<String, Object>> cacheMap =
                cacheDatas.computeIfAbsent(cacheName, k -> new ConcurrentHashMap<>());
        ConcurrentLinkedDeque<String> keyDeque =
                cacheKeysOrder.computeIfAbsent(cacheName, k -> new ConcurrentLinkedDeque<>());
        // 整个判空/插入/LRU 更新/淘汰在 cacheMap 锁内完成：顺序队列不会出现重复项，
        // 值与过期时间先填好再一次性放进 map，读者不会看到半成品
        synchronized (cacheMap) {
            ConcurrentHashMap<String, Object> cacheData = cacheMap.get(cacheKey);
            boolean isNew = cacheData == null;
            if (isNew)
                cacheData = new ConcurrentHashMap<>();
            cacheData.put(CACHE_P_EXPTTIME, cacheExptime);
            cacheData.put(CACHE_P_VALUE, cacheValue);
            if (isNew) {
                cacheMap.put(cacheKey, cacheData);
            }
            keyDeque.remove(cacheKey);
            keyDeque.addLast(cacheKey);
            if (isNew && maxSize > 0) {
                // 超过上限时淘汰最旧（队首）；poll 到自身时放回队尾，避免误删刚写入的条目
                while (cacheMap.size() > maxSize) {
                    String oldestKey = keyDeque.pollFirst();
                    if (oldestKey == null)
                        break;
                    if (oldestKey.equals(cacheKey)) {
                        keyDeque.addLast(oldestKey);
                        break;
                    }
                    cacheMap.remove(oldestKey);
                }
            }
        }
        return true;
    }

}
