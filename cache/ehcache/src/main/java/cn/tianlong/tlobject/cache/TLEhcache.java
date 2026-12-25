package cn.tianlong.tlobject.cache;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import org.ehcache.Cache;
import org.ehcache.CacheManager;
import org.ehcache.config.Configuration;
import org.ehcache.config.builders.CacheManagerBuilder;
import org.ehcache.spi.loaderwriter.CacheWritingException;
import org.ehcache.xml.XmlConfiguration;

import java.io.File;
import java.net.MalformedURLException;
import java.net.URL;

/**
 * 创建日期：2018/6/1014:04
 * 描述:
 * 作者:tianlong
 */
public class TLEhcache extends TLBaseCache {

    private CacheManager cacheManager;
    /** 逐条过期时间（毫秒时间戳），对齐其他缓存实现的 writeCache exptime 语义 */
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ConcurrentHashMap<String, Long>> keyExpiries =
            new java.util.concurrent.ConcurrentHashMap<>();
    public TLEhcache(){
        super();
    }
    public TLEhcache(String name ){
        super(name);
    }
    public TLEhcache(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }

    @Override
    protected TLBaseModule init() {
        TLBaseModule base = super.init();
        if (base == null) {
            putLog("父类初始化失败", LogLevel.ERROR, "init");
            return null;
        }
        //1、获取到XML文件位置的URL
        if (configFile == null || configFile.isEmpty()) {
            putLog("Ehcache 配置文件未配置(configFile)", LogLevel.ERROR, "init");
            return null;
        }
        File file=new File(configFile);
        URL myUrl = null;
        try {
            myUrl = file.toURI().toURL();
        } catch (MalformedURLException e) {
            putLog("配置文件错误",LogLevel.ERROR,"init");
            e.printStackTrace();
            return null ;
        }
        try {
            //2、实例化一个XmlConfiguration，将XML文件URL传递给它
            Configuration xmlConfig = new XmlConfiguration(myUrl);
            //3、使用静态的org.ehcache.config.builders.CacheManagerBuilder.newCacheManager(org.ehcache.config.Configuration)
            //使用XmlConfiguration的Configuration创建你的CacheManager实例。
            cacheManager = CacheManagerBuilder.newCacheManager(xmlConfig);
            if (cacheManager == null) {
                putLog("Ehcache Manager 创建失败", LogLevel.ERROR, "init");
                return null;
            }
            cacheManager.init();
        } catch (Throwable t) {
            // 配置/解析/初始化异常：记 ERROR 并让模块启动失败，不能抛穿整个工厂启动
            putLog("Ehcache 初始化失败: configFile=" + configFile + " err=" + t, LogLevel.ERROR, "init");
            if (t instanceof Exception) putLog((Exception) t, LogLevel.ERROR, "init");
            cacheManager = null;
            return null;
        }
        return this;
    }
    @Override
    protected TLMsg destroy(Object fromWho, TLMsg msg) {
        if (cacheManager != null) {
            cacheManager.close();
            cacheManager = null;
        }
        return super.destroy(fromWho, msg);
    }

    /**
     * 按类型取 ehcache 缓存：valueType 与 XML 中声明的类型不一致时 getCache 抛
     * IllegalArgumentException，捕获后按"缓存不可用"处理，不让单个调用点炸掉。
     */
    private Cache getConfiguredCache(String cacheName, String valueType, String action) {
        Class<?> valueTypeClass = getValueType(valueType);
        try {
            return cacheManager.getCache(cacheName, String.class, valueTypeClass);
        } catch (IllegalArgumentException e) {
            putLog("缓存类型与配置不一致: cacheName=" + cacheName + " valueType=" + valueType
                    + " action=" + action + " err=" + e.getMessage(), LogLevel.WARN, "getCache");
            return null;
        }
    }

    @Override
    public Object getCache(String cacheName, String cacheKey,String valueType) {
        if (!isValidCacheName(cacheName) || !isValidCacheKey(cacheKey))
            return this;
        if (cacheManager == null) {
            putLog("Ehcache Manager 未初始化", LogLevel.WARN, "getCache");
            return this;
        }
        Cache cache = getConfiguredCache(cacheName, valueType, "getCache");
        if(cache ==null)
            return this;
        synchronized (cache) {
            java.util.concurrent.ConcurrentHashMap<String, Long> expiries = keyExpiries.get(cacheName);
            if (expiries != null) {
                Long expireAt = expiries.get(cacheKey);
                if (expireAt != null && System.currentTimeMillis() >= expireAt) {
                    cache.remove(cacheKey);
                    expiries.remove(cacheKey, expireAt);
                    return this;
                }
            }
            if(cache.containsKey(cacheKey))
                return    cache.get(cacheKey);
            else
                return   this ;
        }
    }

    @Override
    public boolean deleteCache(String cacheName, String cacheKey,String valueType) {
        if (!isValidCacheName(cacheName) || !isValidCacheKey(cacheKey))
            return false;
        if (cacheManager == null) {
            putLog("Ehcache Manager 未初始化", LogLevel.WARN, "deleteCache");
            return false;
        }
        Cache cache = getConfiguredCache(cacheName, valueType, "deleteCache");
        if(cache ==null)
            return false;
        try {
            synchronized (cache) {
                cache.remove(cacheKey);
                java.util.concurrent.ConcurrentHashMap<String, Long> expiries = keyExpiries.get(cacheName);
                if (expiries != null) expiries.remove(cacheKey);
            }
            return true ;
        }catch ( CacheWritingException exception){
            putLog("删除缓存错误,cacheName"+cacheName+ "cacheKey:"+cacheKey,LogLevel.ERROR,"writeCache");
            exception.printStackTrace();
            return false ;
        }
    }

    @Override
    public boolean writeCache(String cacheName, String cacheKey, Object cacheValue, int exptime, String valueType) {
        if (!isValidCacheName(cacheName) || !isValidCacheKey(cacheKey))
            return false;
        if (cacheManager == null) {
            putLog("Ehcache Manager 未初始化", LogLevel.WARN, "writeCache");
            return false;
        }
        Cache cache = getConfiguredCache(cacheName, valueType, "writeCache");
        if(cache ==null)
            return false ;
        try {
            long expireAt;
            if (exptime > 0) {
                expireAt = System.currentTimeMillis() + exptime * 60L * 1000L;
            } else if (exptime == 0) {
                expireAt = 0L;
            } else {
                Long cfg = takeExptime(cacheName, exptime);
                expireAt = (cfg != null && cfg > 0) ? cfg : 0L;
            }
            synchronized (cache) {
                cache.put( cacheKey,cacheValue);
                java.util.concurrent.ConcurrentHashMap<String, Long> expiries =
                        keyExpiries.computeIfAbsent(cacheName, k -> new java.util.concurrent.ConcurrentHashMap<>());
                if (expireAt > 0)
                    expiries.put(cacheKey, expireAt);
                else
                    expiries.remove(cacheKey);
            }
            return true ;
        }catch ( CacheWritingException exception){
            putLog("写缓存错误,cacheName"+cacheName+ "cacheKey:"+cacheKey,LogLevel.ERROR,"writeCache");
            exception.printStackTrace();
            return false ;
        }

    }

}
