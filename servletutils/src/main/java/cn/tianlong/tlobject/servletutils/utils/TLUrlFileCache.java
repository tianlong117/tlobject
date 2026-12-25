package cn.tianlong.tlobject.servletutils.utils;


import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.cache.TLFileCache;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.network.common.FileClass;
import cn.tianlong.tlobject.network.client.http.TLUrlUtils;
import org.apache.commons.io.FileUtils;


import java.io.*;
import java.net.InetAddress;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.jsoup.Connection;

import static cn.tianlong.tlobject.cache.TLParamString.*;
import static cn.tianlong.tlobject.servletutils.utils.TLParamString.*;

public class TLUrlFileCache extends TLFileCache {

    protected String getFileMsgid ;
    protected String msgidOnProxy ="getUrlFile" ;
    /** 可选白名单（分号分隔；*.example.com 后缀匹配）；空=不限 */
    protected String[] allowedHosts;
    /** 是否拒绝回环/私网/链路本地地址（默认 false；链路本地元数据地址始终拒绝） */
    protected boolean denyPrivateHosts = false;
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
        if (params != null && params.get("allowedHosts") != null) {
            String[] arr = params.get("allowedHosts").split(";");
            java.util.ArrayList<String> list = new java.util.ArrayList<>();
            for (String a : arr) {
                String h = a == null ? "" : a.trim().toLowerCase(Locale.ROOT);
                if (!h.isEmpty()) list.add(h);
            }
            allowedHosts = list.toArray(new String[0]);
        }
        if (params != null && params.get("denyPrivateHosts") != null)
            denyPrivateHosts = Boolean.parseBoolean(params.get("denyPrivateHosts"));
    }

    /** 缓存目录按 scheme + host + port 隔离，避免不同协议/端口同名资源互相命中 */
    static String hostCacheDir(URL url) {
        String scheme = url.getProtocol() == null ? "http" : url.getProtocol().toLowerCase(Locale.ROOT);
        String host = url.getHost() == null ? "" : url.getHost().toLowerCase(Locale.ROOT);
        int port = url.getPort();
        if (port < 0) port = url.getDefaultPort();
        String raw = scheme + "_" + host + "_" + port;
        return raw.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /** URL 派生缓存文件名：含 query 的非法路径字符（? : 等）由 checkCacheKey 编码为合法文件名 */
    protected String defaultUrlFileName(URL url) {
        String f = url.getFile();
        if (f == null || f.isEmpty() || "/".equals(f)) {
            f = "index";
        } else {
            while (f.startsWith("/")) f = f.substring(1);
            if (f.isEmpty()) f = "index";
            f = f.replace('/', '_');
        }
        return checkCacheKey(f);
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
        String filePath = cachePath + File.separator + hostCacheDir(url);
        String pfilePath = (String) msg.getParam(URLFILE_P_FILEPATH);
        if(pfilePath!=null)
            filePath = filePath + File.separator + pfilePath ;
        String urlFile = (String) msg.getParam(URLFILE_P_FILENAME);
        if(urlFile==null || urlFile.trim().isEmpty()){
            urlFile = defaultUrlFileName(url);
        } else {
            urlFile = urlFile.trim();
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
                if (!cacheFile.isFile())
                    return getFileFromHost(urlStr, filePath,cacheFileName, msg);
                return openCachedFile(cacheFile, msg);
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
                    if (!cacheFile.isFile())
                        return  getFileFromHost(urlStr, filePath,cacheFileName, msg);
                    return openCachedFile(cacheFile, msg);
                }
                else
                    cacheFile.delete() ;
            }
             return  getFileFromHost(urlStr, filePath,cacheFileName, msg)
                     .setParam(URLFILE_P_FILEPATH,(String) msg.getParam(URLFILE_P_FILENAME));
        }
    }

    protected TLMsg openCachedFile(File cacheFile, TLMsg msg) {
        String processed;
        try {
            // 缓存命中也要执行后处理（例如图片尺寸/质量按本次参数生成对应缩略图），且基于原图缓存文件
            processed = afterSaveFile(cacheFile.getPath(), msg);
        } catch (Throwable t) {
            putLog("cache afterSaveFile failed: " + cacheFile.getPath() + " err=" + t,
                    LogLevel.WARN, "getCache");
            return createMsg().setParam(CACHE_P_VALUE, null);
        }
        if (processed == null || processed.isEmpty())
            return createMsg().setParam(CACHE_P_VALUE, null);
        try {
            InputStream inputStream = new FileInputStream(processed);
            return createMsg().setParam(CACHE_P_VALUE, inputStream)
                    .setParam(URLFILE_R_CACHEFILE, processed)
                    .setParam(URLFILE_P_FILEPATH, (String) msg.getParam(URLFILE_P_FILENAME));
        } catch (FileNotFoundException e) {
            putLog("cache hit output file missing: " + processed, LogLevel.WARN, "getCache");
            return createMsg().setParam(CACHE_P_VALUE, null);
        }
    }

    protected TLMsg getFileFromHost(String urlStr,String filePath, String cacheFileName, TLMsg msg) {
        InputStream inputStream = getFileFromHost(urlStr, (Map<String, String>) msg.getParam("httpHeader"), (Map<String, String>) msg.getParam("cookie"), (Map<String, String>) msg.getParam("datas"));
        if (inputStream == null)
        {
            putLog(" get url file error:" + urlStr, LogLevel.WARN, "getFileFromHost");
            return createMsg().setParam(CACHE_P_VALUE, null);
        }
        String savedFileName = null;
        String processedPath = null;
        try {
            savedFileName = saveFile(inputStream, filePath, cacheFileName);
            if (savedFileName != null) {
                processedPath = afterSaveFile(savedFileName, msg);
                String cacheName = (String) msg.getParam(CACHE_P_CACHENAME);
                // 过期配置始终记录在原缓存文件旁（不是缩略图输出文件旁），否则下次缓存命中找不到 .conf
                if (processedPath != null && cacheName != null)
                    saveConfFile(cacheName, savedFileName);
            }
        } catch (Exception e) {
            putLog("save cache file error:" + cacheFileName + " err=" + e, LogLevel.ERROR);
            deleteCache(cacheFileName);
        }
        if (processedPath == null)
            return createMsg().setParam(CACHE_P_VALUE, null);
        File outFile = new File(processedPath);
        InputStream inputStreamOfCache;
        try {
            inputStreamOfCache = new FileInputStream(outFile);
        } catch (FileNotFoundException e) {
            return createMsg().setParam(CACHE_P_VALUE, null);
        }
        return createMsg().setParam(CACHE_P_VALUE, inputStreamOfCache)
                .setParam(URLFILE_R_CACHEFILE, processedPath)
                .setParam(URLFILE_P_FILEPATH, (String) msg.getParam(URLFILE_P_FILENAME));
    }

    // ======================== SSRF 防护（按部署配置） ========================

    protected boolean isAllowedUrl(String urlStr) {
        try {
            URL u = new URL(urlStr);
            String protocol = u.getProtocol() == null ? "" : u.getProtocol().toLowerCase(Locale.ROOT);
            if (!"http".equals(protocol) && !"https".equals(protocol))
                return false;
            String host = u.getHost();
            if (host == null || host.isEmpty())
                return false;
            String lowerHost = host.toLowerCase(Locale.ROOT);
            // 云元数据地址始终拒绝
            if (isAlwaysBlockedHost(lowerHost)) {
                putLog("拒绝访问云元数据地址: " + host, LogLevel.WARN, "urlCheck");
                return false;
            }
            if (allowedHosts != null && allowedHosts.length > 0) {
                boolean matched = false;
                for (String pattern : allowedHosts) {
                    if (pattern.equals(lowerHost)
                            || (pattern.startsWith("*.") && lowerHost.endsWith(pattern.substring(1)))) {
                        matched = true;
                        break;
                    }
                }
                if (!matched) {
                    putLog("host 不在 allowedHosts 白名单: " + host, LogLevel.WARN, "urlCheck");
                    return false;
                }
            }
            if (denyPrivateHosts) {
                for (InetAddress addr : InetAddress.getAllByName(host)) {
                    if (addr.isAnyLocalAddress() || addr.isLoopbackAddress() || addr.isSiteLocalAddress()
                            || addr.isLinkLocalAddress() || addr.isMulticastAddress()) {
                        putLog("拒绝访问内网/本机地址: " + host + " -> " + addr.getHostAddress(),
                                LogLevel.WARN, "urlCheck");
                        return false;
                    }
                }
            }
            return true;
        } catch (Exception e) {
            putLog("URL 地址校验失败: " + urlStr + " err=" + e, LogLevel.WARN, "urlCheck");
            return false;
        }
    }

    /**
     * 云元数据/链路本地地址始终拒绝。对尾点、十进制/十六进制/八进制 IP、
     * IPv6 映射等写法统一解析后判断（此前只比字符串，169.254.169.254. / 2852039166 可绕过）。
     */
    private static boolean isAlwaysBlockedHost(String lowerHost) {
        String h = lowerHost;
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        if (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        if ("metadata.google.internal".equals(h) || "metadata".equals(h))
            return true;
        if ("169.254.169.254".equals(h) || "169.254.170.2".equals(h) || "100.100.100.200".equals(h))
            return true;
        try {
            for (InetAddress addr : InetAddress.getAllByName(h)) {
                if (addr != null && addr.isLinkLocalAddress()) return true;   // 169.254.0.0/16（含元数据 IP）
                if (addr != null && addr.getAddress() != null && addr.getAddress().length == 4) {
                    byte[] b = addr.getAddress();
                    int v = ((b[0] & 0xff) << 24) | ((b[1] & 0xff) << 16)
                            | ((b[2] & 0xff) << 8) | (b[3] & 0xff);
                    if (v == 0x646464C8) return true;   // 100.100.100.200（阿里云元数据）
                }
            }
        } catch (Exception ignored) {
            // 解析失败不在这里拦截：后续连接同样会失败
        }
        return false;
    }

    protected InputStream getFileFromHost(String url, Map<String,String> httpHeader, Map<String,String> cookie, Map<String,String> datas) {
        if (!isAllowedUrl(url))
            return null;
        if(getFileMsgid ==null ) {
            // 直接下载：检查 HTTP 状态码，404/500 等错误页不能当成功文件缓存
            Connection.Response response = TLUrlUtils.getUrlResponse(url, httpHeader, cookie, datas);
            if (response == null)
                return null;
            try {
                if (response.url() != null && !isAllowedUrl(response.url().toString()))
                    return null;
                int status = response.statusCode();
                if (status < 200 || status >= 300) {
                    putLog("URL 下载返回非 2xx 状态(" + status + "): " + url, LogLevel.WARN, "getFileFromHost");
                    try { response.bodyStream().close(); } catch (Exception ignored) { }
                    return null;
                }
                return response.bodyStream();
            } catch (Exception e) {
                putLog("读取 URL 响应失败: " + e.getMessage(), LogLevel.WARN, "getFileFromHost");
                return null;
            }
        }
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
        if (!dir.exists()) {
            try {
                FileUtils.forceMkdir(dir);
            } catch (IOException e) {
                // 建目录失败也必须关闭下载流，否则连接/流泄漏
                try { inputStream.close(); } catch (Exception ignored) { }
                throw e;
            }
        }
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
