package cn.tianlong.tlobject.cache;


import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.*;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static cn.tianlong.tlobject.cache.TLParamString.*;

public class TLFileCache extends TLBaseCache {


    protected String cachePath;
    protected Gson gson = new Gson();
    protected Gson writeGson;  // 带日期格式的 Gson，仅创建一次
    /** 临时文件唯一后缀：多个模块实例共享同一 cachePath 时不能互相覆盖同一个 .tmp */
    private final String tmpTag = java.util.UUID.randomUUID().toString();

    public TLFileCache() {
        super();
    }

    public TLFileCache(String name) {
        super(name);
    }

    public TLFileCache(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }

    @Override
    protected void initProperty() {
        super.initProperty();
        if (params != null && params.get("cachePath") != null)
            cachePath = params.get("cachePath");
        else
            cachePath = System.getProperty("user.dir") + File.separator + "cache" + File.separator;
        if (params != null && params.get("fileLockNumber") != null)
            fileLockNumber = params.get("fileLockNumber");
        ifUseLock = true;
    }

    @Override
    protected TLBaseModule init() {
        super.init();
        writeGson = new GsonBuilder().setDateFormat("yyyy-MM-dd HH:mm:ss").serializeNulls().create();
        File path = new File(cachePath);
        if (!path.exists()) {
            boolean created = path.mkdirs();
            if (!created) {
                putLog("cachePath create failure : " + cachePath, LogLevel.ERROR);
                return null;
            }
        }
        putLog("cachePath create : " + cachePath, LogLevel.DEBUG);
        return this;
    }

    public Object getCache(String cacheName, String cacheKey) {
        return getCache(cacheName, cacheKey, null);
    }

    @Override
    public Object getCache(String cacheName, String cacheKey, String valueType) {
        if (cacheName == null || cacheTables == null || !cacheTables.containsKey(cacheName))
            return this;
        cacheKey = checkCacheKey(cacheKey);
        try {
            return get(cacheName, cacheKey);
        } catch (Exception e) {
            e.printStackTrace();
            putLog("缓存读错误,cacheName " + cacheName + " cacheKey:" + cacheKey, LogLevel.ERROR, "getCache");
            return this;
        }
    }

    protected Object get(String cacheName, String cacheKey) throws Exception {

        String filePath = getCacheFileName(cacheName, cacheKey);
        ReentrantReadWriteLock lock = getLock(filePath);
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        readLock.lock();
        File file = new File(filePath);
        byte[] b;
        try {
            if (!file.exists())
                return this;
            try (InputStream in = new FileInputStream(file)) {
                b = new byte[(int) file.length()];
                int offset = 0;
                while (offset < b.length) {
                    int read = in.read(b, offset, b.length - offset);
                    if (read == -1) break;
                    offset += read;
                }
            }
        } finally {
            // 文件打开失败/读异常时也必须归还读锁，否则锁池计数永久泄漏
            readLock.unlock();
            reBackLock();
        }
        String jsonStr = new String(b, StandardCharsets.UTF_8);
        HashMap<String, Object> cachedata;
        try {
            cachedata = gson.fromJson(jsonStr, HashMap.class);
        } catch (Exception e) {
            putLog("json 解析错误" + cacheName + " cacheKey:" + cacheKey, LogLevel.ERROR, "getCache");
            return this;
        }
        if (cachedata == null) {
            putLog("缓存内容为空: " + cacheName + " cacheKey:" + cacheKey, LogLevel.WARN, "getCache");
            return this;
        }
        Object cacheTimeObj = cachedata.get(CACHE_P_EXPTTIME);
        if (!(cacheTimeObj instanceof Number)) {
            putLog("缓存过期字段缺失/类型错误: " + cacheName + " cacheKey:" + cacheKey, LogLevel.WARN, "getCache");
            return this;
        }
        long expTime = ((Number) cacheTimeObj).longValue();
        if (expTime > System.currentTimeMillis() || expTime == 0L) {
            return cachedata.get(CACHE_R_VALUE);
        } else {
            putLog("缓存过期:cacheName " + cacheName + " cacheKey:" + cacheKey, LogLevel.DEBUG, "getCache");
            ReentrantReadWriteLock.WriteLock writeLock = lock.writeLock();
            writeLock.lock();
            try {
                // 释放读锁到取得写锁之间可能已有新值写入：必须在写锁内重读文件确认仍然过期才删
                if (file.exists()) {
                    try (InputStream in = new FileInputStream(file)) {
                        byte[] nb = new byte[(int) file.length()];
                        int off = 0;
                        while (off < nb.length) {
                            int r = in.read(nb, off, nb.length - off);
                            if (r == -1) break;
                            off += r;
                        }
                        HashMap<String, Object> fresh = gson.fromJson(
                                new String(nb, StandardCharsets.UTF_8), HashMap.class);
                        if (fresh != null) {
                            Object ft = fresh.get(CACHE_P_EXPTTIME);
                            if (ft instanceof Number) {
                                long freshExp = ((Number) ft).longValue();
                                if (freshExp == 0L || freshExp > System.currentTimeMillis())
                                    return fresh.get(CACHE_R_VALUE);
                            }
                        }
                    } catch (Exception ignored) {
                        // 新文件损坏/读不到：按仍需删除处理
                    }
                    file.delete();
                }
                return this;
            } finally {
                writeLock.unlock();
                reBackLock();
            }
        }
    }

    public boolean writeCache(String cacheName, String cacheKey, Object cacheValue, int exptime) {
        return writeCache(cacheName, cacheKey, cacheValue, exptime, null);
    }

    @Override
    public boolean writeCache(String cacheName, String cacheKey, Object cacheValue, int exptime, String valueType) {
        if (cacheName == null || cacheName.isEmpty() || cacheTables == null)
            return false;
        // 与 get/delete 同口径：未配置的缓存名不能写。否则显式传 exptime>0 时会写成功，
        // 但 getCache 按配置校验直接判未命中，读永远读不到（行为不一致）
        if (!cacheTables.containsKey(cacheName)) {
            putLog("缓存名未配置，拒绝写入: " + cacheName, LogLevel.WARN, "writeCache");
            return false;
        }
        cacheKey = checkCacheKey(cacheKey);
        Long cacheExptime = takeExptime(cacheName, exptime);
        if (cacheExptime < 0L)
            return false;
        return cache(cacheName, cacheKey, cacheValue, cacheExptime);
    }

    protected boolean cache(String cacheName, String cacheKey, Object cacheValue, Long cacheExptime) {
        String filePath = getCacheFileName(cacheName, cacheKey);
        File file = new File(filePath);
        File fileParent = file.getParentFile();
        if (!fileParent.exists()) {
            fileParent.mkdirs();
        }
        ReentrantReadWriteLock lock = getLock(filePath);
        ReentrantReadWriteLock.WriteLock writeLock = lock.writeLock();
        writeLock.lock();
        File tmpFile = new File(filePath + "." + tmpTag + "." + Thread.currentThread().getId() + ".tmp");
        try {
            HashMap<String, Object> cachedatas = new HashMap<>();
            cachedatas.put(CACHE_P_EXPTTIME, cacheExptime);
            cachedatas.put(CACHE_P_VALUE, cacheValue);
            String jsonString = writeGson.toJson(cachedatas);
            // 原子写入：先写临时文件，成功后再 rename
            try (FileOutputStream out = new FileOutputStream(tmpFile)) {
                out.write(jsonString.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            // 多实例共享同一 cachePath 时可能同时替换目标文件（Windows 上会抛 AccessDenied）：
            // 临时文件各自唯一，这里对最终替换做短暂重试即可
            java.io.IOException lastMoveError = null;
            boolean moved = false;
            for (int attempt = 0; attempt < 20 && !moved; attempt++) {
                try {
                    try {
                        Files.move(tmpFile.toPath(), file.toPath(),
                                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    } catch (AtomicMoveNotSupportedException e) {
                        // FAT32 / 部分 NFS 不支持 ATOMIC_MOVE：退化为普通覆盖，至少保证文件内容完整
                        Files.move(tmpFile.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    }
                    moved = true;
                } catch (java.io.IOException e) {
                    lastMoveError = e;
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            if (!moved && lastMoveError != null)
                throw lastMoveError;
            return true;
        } catch (IOException e) {
            putLog("缓存文件写错误:" + filePath, LogLevel.ERROR, "cache");
            e.printStackTrace();
            // 中途失败（写临时文件/rename）时清理 .tmp，避免残留
            try { tmpFile.delete(); } catch (Exception ignored) { }
            return false;
        } finally {
            writeLock.unlock();
            reBackLock();
        }
    }

    public boolean deleteCache(String cacheName, String cacheKey) {
        return deleteCache(cacheName, cacheKey, null);
    }

    @Override
    public boolean deleteCache(String cacheName, String cacheKey, String valueType) {
        if (cacheName == null || cacheTables == null || !cacheTables.containsKey(cacheName))
            return false;
        cacheKey = checkCacheKey(cacheKey);
        String filePath = getCacheFileName(cacheName, cacheKey);
        ReentrantReadWriteLock lock = getLock(filePath);
        ReentrantReadWriteLock.WriteLock writeLock = lock.writeLock();
        writeLock.lock();
        try {
            File file = new File(filePath);
            if (file.exists()) {
                file.delete();
            }
            // 清理同目标残留的临时文件（各实例/线程后缀不同）
            File target = new File(filePath);
            File parent = target.getParentFile();
            if (parent != null) {
                File[] temps = parent.listFiles((d, n) ->
                        n.startsWith(target.getName() + ".") && n.endsWith(".tmp"));
                if (temps != null) {
                    for (File tf : temps) tf.delete();
                }
            }
            return true;
        } finally {
            writeLock.unlock();
            reBackLock();
        }
    }

    /** key 编码后超过该长度改用哈希：文件名受文件系统 255 字节限制（长 URL 会写失败） */
    private static final int MAX_KEY_FILE_LEN = 120;

    /** 将 key 中的非法文件名字符进行编码，防止不同 key 映射到同一文件 */
    protected String checkCacheKey(String cacheKey) {
        if (cacheKey == null || cacheKey.isEmpty())
            return "";
        // 对文件名不安全的字符做编码。必须包含 '%' 本身：
        // 否则 "a/b"（编码为 a%2Fb）与字面量 "a%2Fb" 会落到同一个缓存文件
        StringBuilder sb = new StringBuilder(cacheKey.length());
        for (char c : cacheKey.toCharArray()) {
            if (c == '/' || c == '\\' || c == ':' || c == '*' || c == '?' || c == '"' || c == '<' || c == '>' || c == '|' || c == '%') {
                sb.append('%').append(String.format("%02X", (int) c));
            } else {
                sb.append(c);
            }
        }
        String encoded = sb.toString();
        if (encoded.length() > MAX_KEY_FILE_LEN) {
            // 超长 key（长 URL 等）用 SHA-256 摘要做文件名，避免超出文件系统限制导致写入失败
            encoded = "h_" + sha256Hex(cacheKey);
        }
        return encoded;
    }

    private static String sha256Hex(String s) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest)
                sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    protected String getCacheFileName(String cacheName, String cacheKey) {
        StringBuilder sb = new StringBuilder();
        sb.append(cachePath);
        sb.append(File.separator);
        sb.append(cacheName);
        sb.append(File.separator);
        sb.append(cacheName);
        sb.append("_");
        sb.append(cacheKey);
        sb.append(".json");
        return sb.toString();
    }

}
