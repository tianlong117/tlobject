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
        super.init();
        //1、获取到XML文件位置的URL
        File file=new File(configFile);
        URL myUrl = null;
        try {
            myUrl = file.toURI().toURL();
        } catch (MalformedURLException e) {
            putLog("配置文件错误",LogLevel.ERROR,"init");
            e.printStackTrace();
            return null ;
        }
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
        if (cacheManager == null) {
            putLog("Ehcache Manager 未初始化", LogLevel.WARN, "getCache");
            return this;
        }
        Cache cache = getConfiguredCache(cacheName, valueType, "getCache");
        if(cache ==null)
            return this;
        if(cache.containsKey(cacheKey))
            return    cache.get(cacheKey);
        else
            return   this ;
    }

    @Override
    public boolean deleteCache(String cacheName, String cacheKey,String valueType) {
        if (cacheManager == null) {
            putLog("Ehcache Manager 未初始化", LogLevel.WARN, "deleteCache");
            return false;
        }
        Cache cache = getConfiguredCache(cacheName, valueType, "deleteCache");
        if(cache ==null)
            return false;
        try {
            cache.remove(cacheKey);
            return true ;
        }catch ( CacheWritingException exception){
            putLog("删除缓存错误,cacheName"+cacheName+ "cacheKey:"+cacheKey,LogLevel.ERROR,"writeCache");
            exception.printStackTrace();
            return false ;
        }
    }

    @Override
    public boolean writeCache(String cacheName, String cacheKey, Object cacheValue, int exptime, String valueType) {
        if (cacheManager == null) {
            putLog("Ehcache Manager 未初始化", LogLevel.WARN, "writeCache");
            return false;
        }
        Cache cache = getConfiguredCache(cacheName, valueType, "writeCache");
        if(cache ==null)
            return false ;
        try {
            cache.put( cacheKey,cacheValue);
            return true ;
        }catch ( CacheWritingException exception){
            putLog("写缓存错误,cacheName"+cacheName+ "cacheKey:"+cacheKey,LogLevel.ERROR,"writeCache");
            exception.printStackTrace();
            return false ;
        }

    }

}
