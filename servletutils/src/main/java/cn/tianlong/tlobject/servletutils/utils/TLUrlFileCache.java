package cn.tianlong.tlobject.servletutils.utils;


import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.cache.TLFileCache;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.network.common.FileClass;
import cn.tianlong.tlobject.network.client.http.TLUrlUtils;
import org.apache.commons.io.FileUtils;


import java.io.*;
import java.net.MalformedURLException;
import java.util.HashMap;
import java.util.Map;

import static cn.tianlong.tlobject.cache.TLParamString.*;
import static cn.tianlong.tlobject.servletutils.utils.TLParamString.*;

public class TLUrlFileCache extends TLFileCache {

    protected String getFileMsgid ;
    protected String msgidOnProxy ="getUrlFile" ;
    /**
     * 缓存文件锁：同一 URL 并发 miss 时只允许一个线程下载/写文件（否则互相覆盖导致缓存损坏）。
     * 固定条带锁而不是 per-key 锁表——任意 URL 都会新增一条，锁表只增不减（无界增长）。
     */
    private static final int LOCK_STRIPES = 64;
    private final Object[] cacheLocks = new Object[LOCK_STRIPES];
    {
        for (int i = 0; i < LOCK_STRIPES; i++)
            cacheLocks[i] = new Object();
    }
    private Object cacheLock(String key) {
        int h = key == null ? 0 : key.hashCode();
        return cacheLocks[(h & 0x7fffffff) % LOCK_STRIPES];
    }
    public TLUrlFileCache() {
        super();
    }

    public TLUrlFileCache(String name) {
        super(name);
    }

    public TLUrlFileCache(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }
    @Override
    protected void initProperty(){
        super.initProperty();
        if( params!=null && params.get("getFileMsgid")!=null)
            getFileMsgid=params.get("getFileMsgid");
        if( params!=null && params.get("msgidOnProxy")!=null)
            msgidOnProxy=params.get("msgidOnProxy");
    }
    @Override
    protected TLMsg getCache(Object fromWho, TLMsg msg) {
        String urlStr = (String) msg.getParam(URLFILE_P_URL);
        String cacheName = (String) msg.getParam(CACHE_P_CACHENAME);
        java.net.URL url = null;
        try {
            url = new java.net.URL(urlStr);
        } catch (MalformedURLException e) {
            putLog("url error:" + urlStr, LogLevel.WARN, "getCache");
            return null;
        }
        String host = url.getHost();// 获取主机名
        String filePath = cachePath + File.separator + host ;
        String pfilePath = (String) msg.getParam(URLFILE_P_FILEPATH);
        if(pfilePath!=null)
            filePath = filePath + File.separator + pfilePath ;
        String urlFile = (String) msg.getParam(URLFILE_P_FILENAME);
        if(urlFile==null){
            urlFile = url.getFile();
            if(urlFile ==null || urlFile.isEmpty())
                urlFile=urlStr;
            else
                urlFile=urlFile.substring(1);
            urlFile=urlFile.replace("/", "_");
        }
        String cacheFileName =urlFile  ;
        if (cacheName != null)
            cacheFileName = cacheName + "_" + cacheFileName;
        cacheFileName =filePath +File.separator+cacheFileName ;
        // filepath/filename 参数会被拼进落盘路径：必须落在 cachePath 内（防 ../ 穿越）
        String safeCacheFileName = containedCachePath(cachePath, cacheFileName);
        if (safeCacheFileName == null) {
            putLog("cache path escapes cachePath, reject: " + cacheFileName, LogLevel.WARN, "getCache");
            return null;
        }
        cacheFileName = safeCacheFileName;
        // 同一缓存文件串行化：检查存在性 → 下载 → 写文件 必须在同一把锁里，
        // 否则并发 miss 的多个线程会同时写同一路径，产生"前半段 A + 后半段 B"的损坏文件
        synchronized (cacheLock(cacheFileName)) {
            File cacheFile = new File(cacheFileName);//获取缓存文件
            if (!cacheFile.exists() || cacheFile.length()==0L)              //判断文件是否存在
               return getFileFromHost(urlStr, filePath,cacheFileName, msg).setParam(URLFILE_P_FILEPATH,(String) msg.getParam(URLFILE_P_FILENAME));
             if (cacheName == null)
            {
                InputStream inputStream = null;
                try {
                    inputStream = new FileInputStream(cacheFile);
                } catch (FileNotFoundException e) {
                    return getFileFromHost(urlStr, filePath,cacheFileName, msg);
                }
                return createMsg().setParam(CACHE_P_VALUE, inputStream).setParam(URLFILE_R_CACHEFILE,cacheFileName)
                        .setParam(URLFILE_P_FILEPATH,(String) msg.getParam(URLFILE_P_FILENAME));
            }
            String cacheConfFile = cacheFileName + ".conf";
            File conffile = new File(cacheConfFile);//获取缓存文件
            if (conffile.exists())
            {
                String exptimeStr = null;
                try {
                    exptimeStr = FileUtils.readFileToString(conffile, "UTF-8");
                } catch (IOException e) {
                    return getFileFromHost(urlStr, filePath,cacheFileName, msg);
                }
                if (exptimeStr != null && !exptimeStr.isEmpty() && exptimeStr.charAt(0) == 0xFEFF)
                    exptimeStr = exptimeStr.substring(1);       // UTF-8 BOM
                long now = System.currentTimeMillis();
                long exptime;
                try {
                    exptime = Long.parseLong(exptimeStr == null ? "" : exptimeStr.trim());
                } catch (NumberFormatException e) {
                    // .conf 被手动改坏：按过期处理，删缓存+conf 重新拉，避免整个请求 500
                    putLog("cache conf invalid: [" + exptimeStr + "] " + cacheConfFile,
                            LogLevel.WARN, "getCache");
                    try { cacheFile.delete(); } catch (Exception ignored) { }
                    try { conffile.delete(); } catch (Exception ignored) { }
                    return getFileFromHost(urlStr, filePath,cacheFileName, msg)
                            .setParam(URLFILE_P_FILEPATH,(String) msg.getParam(URLFILE_P_FILENAME));
                }
                if (exptime == 0L || exptime > now)
                {
                    InputStream inputStream = null;
                    try {
                        inputStream = new FileInputStream(cacheFile);
                    } catch (FileNotFoundException e) {
                        return  getFileFromHost(urlStr, filePath,cacheFileName, msg);
                    }
                    return createMsg().setParam(CACHE_P_VALUE, inputStream).setParam(URLFILE_R_CACHEFILE,cacheFileName)
                            .setParam(URLFILE_P_FILEPATH,(String) msg.getParam(URLFILE_P_FILENAME));
                }
                else
                    cacheFile.delete() ;
            }
             return  getFileFromHost(urlStr, filePath,cacheFileName, msg)
                     .setParam(URLFILE_P_FILEPATH,(String) msg.getParam(URLFILE_P_FILENAME));
        }
    }

    protected TLMsg getFileFromHost(String urlStr,String filePath, String cacheFileName, TLMsg msg) {
        InputStream inputStream = getFileFromHost(urlStr, (Map<String, String>) msg.getParam("httpHeader"), (Map<String, String>) msg.getParam("cookie"), (Map<String, String>) msg.getParam("datas"));
        if (inputStream == null)
        {
            putLog(" get url file error:" + urlStr, LogLevel.WARN, "getFileFromHost");
            return createMsg().setParam(CACHE_P_VALUE, null);
        }
        String saveFileName=null ;
        try {
            saveFileName=saveFile(inputStream,filePath,cacheFileName);
            if( saveFileName !=null)
            {
                saveFileName=afterSaveFile(saveFileName,msg);
                String cacheName = (String) msg.getParam(CACHE_P_CACHENAME);
                if(saveFileName !=null && cacheName !=null)
                    saveConfFile(cacheName,saveFileName);
            }
        } catch (IOException e) {
            putLog("save cache file error:" + cacheFileName, LogLevel.ERROR);
            deleteCache(cacheFileName);
        }
        if(saveFileName ==null)
        //    return createMsg().setParam(CACHE_P_VALUE, inputStream);
            return createMsg().setParam(CACHE_P_VALUE, null);
        File cacheFile = new File(cacheFileName);//获取缓存文件
        InputStream inputStreamOfCache = null;
        try {
            inputStreamOfCache = new FileInputStream(cacheFile);
        } catch (FileNotFoundException e) {
            return createMsg().setParam(CACHE_P_VALUE, null);
        }
        return createMsg().setParam(CACHE_P_VALUE, inputStreamOfCache).setParam(URLFILE_R_CACHEFILE,cacheFileName);
    }

    protected InputStream getFileFromHost(String url, Map<String,String> httpHeader, Map<String,String> cookie, Map<String,String> datas) {
        if(getFileMsgid ==null )
                return TLUrlUtils.getUrlStream(url,httpHeader,cookie,datas);
        TLMsg gmsg =createMsg().setMsgId(getFileMsgid)
                .setParam("url",url)
                .setParam(MSG_P_MSGID,msgidOnProxy)
                .setParam("fileName",url)
                .setParam(WEBSOCKET_P_BINARYDATAIFRETURNSTREAM,true)
                .setParam("httpHeader",httpHeader);
        if(cookie !=null)
            gmsg.setParam("cookie",cookie);
        if(datas !=null)
            gmsg.setParam("datas",datas);
        TLMsg returnMsg = getMsg(this,gmsg);
        if(returnMsg ==null)          // getMsg 异常路径可能返回 null（原判空写在解引用之后，是死判断）
            return null ;
        Object fileObj = returnMsg.getParam("file");
        if(!(fileObj instanceof FileClass))
            return null ;
        return ((FileClass) fileObj).getInputStream();
    }

    /**
     * 校验缓存文件路径必须落在 cachePath 目录内（filepath/filename 参数参与拼接，防止 ../ 穿越）。
     * @return 规范化后的绝对路径；越界/非法返回 null
     */
    static String containedCachePath(String cachePath, String candidate) {
        if (cachePath == null || candidate == null || candidate.isEmpty())
            return null;
        try {
            File base = new File(cachePath).getCanonicalFile();
            File file = new File(candidate).getCanonicalFile();
            String basePath = base.getPath();
            String filePath = file.getPath();
            if (filePath.equals(basePath))
                return filePath;
            return filePath.startsWith(basePath + File.separator) ? filePath : null;
        } catch (IOException e) {
            return null;
        }
    }

    private void deleteCache(String cacheFileName) {
        File file=new File(cacheFileName);
        if (file.exists()){
            file.delete();
        }
    }

    protected String afterSaveFile(String cacheFileName, TLMsg msg) {
        return cacheFileName;
    }

    protected void saveConfFile(String cacheName, String cacheFile) {
        String cacheConfFile = cacheFile + ".conf";
        String exptime="0";
        if(cacheTables !=null)
        {
            HashMap<String, String> dataHash=cacheTables.get(cacheName);
            if(dataHash!=null)
            {
                if(dataHash.get(CACHE_P_EXPTTIME)!= null && !dataHash.get(CACHE_P_EXPTTIME).isEmpty())
                  exptime=dataHash.get(CACHE_P_EXPTTIME);
            }
        }
        if(!exptime.equals("0")) {
            try {
                // int * 60 * 1000 在 exptime > 约 35791 分钟（24.8 天）时溢出为负数，
                // 缓存被立即判过期、每次请求都重新下载；改用 long 运算
                long minutes = Long.parseLong(exptime.trim());
                exptime = String.valueOf(System.currentTimeMillis() + minutes * 60L * 1000L);
            } catch (NumberFormatException e) {
                // 配置坏值：不写 .conf（下次请求按未命中重新下载，与读路径的坏 conf 处理一致），
                // 原来 Integer.parseInt 的 NumberFormatException 会一路抛出去让请求失败
                putLog("cache exptime invalid: [" + exptime + "] cacheName:" + cacheName,
                        LogLevel.WARN, "saveConfFile");
                return;
            }
        }
        File conffile = new File(cacheConfFile);
        try {
            FileUtils.writeStringToFile(conffile,exptime);
        } catch (IOException e) {
            putLog("save cache conf file error:" + cacheConfFile, LogLevel.ERROR);
        }
    }

    protected String  saveFile(InputStream inputStream, String filePath, String fileName) throws IOException {

        File dir = new File(filePath);
        if (!dir.exists())
            FileUtils.forceMkdir(dir);
        File file =new File(fileName);
        // try-with-resources：手动 close 任一抛异常都会让后面的流泄漏（写失败路径原先只关到第一层）
        try (InputStream in = inputStream;
             FileOutputStream fileOutputStream = new FileOutputStream(file);
             BufferedOutputStream bufferedOutputStream = new BufferedOutputStream(fileOutputStream)) {
            byte[] buffer = new byte[4096];
            int readLenghth;
            while ((readLenghth = in.read(buffer, 0, 4096)) != -1) {
                bufferedOutputStream.write(buffer, 0, readLenghth);
            }
        } catch (Exception e) {
            putLog("write cache file error"+fileName,LogLevel.WARN,"saveFile");
            if (file.exists()){
                file.delete();
            }
            return null ;
        }
        return fileName;
    }
}
