package cn.tianlong.tlobject.cache;


import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.io.*;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static cn.tianlong.tlobject.cache.TLParamString.*;

public class TLFileCache extends TLBaseCache {

    /** 缓存 JSON 中的值类型元数据：用于无显式 valueType 时恢复写入时的实际类型（DTO/数字包装类等） */
    protected static final String CACHE_FILE_VALUE_CLASS = "valueClass";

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
        if (!isValidCacheName(cacheName) || !isValidCacheKey(cacheKey)
                || cacheTables == null || !cacheTables.containsKey(cacheName))
            return this;
        cacheKey = checkCacheKey(cacheName, cacheKey);
        try {
            return get(cacheName, cacheKey, valueType);
        } catch (Exception e) {
            e.printStackTrace();
            putLog("缓存读错误,cacheName " + cacheName + " cacheKey:" + cacheKey, LogLevel.ERROR, "getCache");
            return this;
        }
    }

    protected Object get(String cacheName, String cacheKey) throws Exception {
        return get(cacheName, cacheKey, null);
    }

    protected Object get(String cacheName, String cacheKey, String valueType) throws Exception {
        String filePath = getCacheFileName(cacheName, cacheKey);
        File file = new File(filePath);
        ReentrantReadWriteLock lock = getLock(filePath);
        // 一次 getLock 对应一次 reBackLock：租约覆盖整个读/过期清理流程。
        // 读锁与写锁各自仍成对 lock/unlock；租约统一在 finally 归还，避免过期分支重复扣减锁池计数。
        try {
            byte[] b;
            ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
            readLock.lock();
            try {
                if (!file.exists())
                    return this;
                b = readFileBytes(file);
            } finally {
                readLock.unlock();
            }
            String jsonStr = new String(b, StandardCharsets.UTF_8);
            JsonObject cachedata = parseCacheObject(jsonStr);
            if (cachedata == null) {
                if (jsonStr == null || jsonStr.trim().isEmpty())
                    putLog("缓存内容为空: " + cacheName + " cacheKey:" + cacheKey, LogLevel.WARN, "getCache");
                else
                    putLog("json 解析错误" + cacheName + " cacheKey:" + cacheKey, LogLevel.ERROR, "getCache");
                return this;
            }
            Long expTime = extractExpireTime(cachedata);
            if (expTime == null) {
                putLog("缓存过期字段缺失/类型错误: " + cacheName + " cacheKey:" + cacheKey,
                        LogLevel.WARN, "getCache");
                return this;
            }
            if (expTime == 0L || expTime > System.currentTimeMillis()) {
                return readCacheValue(cachedata, valueType, cacheName, cacheKey);
            }
            putLog("缓存过期:cacheName " + cacheName + " cacheKey:" + cacheKey, LogLevel.DEBUG, "getCache");
            ReentrantReadWriteLock.WriteLock writeLock = lock.writeLock();
            writeLock.lock();
            try {
                // 释放读锁到取得写锁之间可能已有新值写入：必须在写锁内重读文件确认仍然过期才删
                if (file.exists()) {
                    try {
                        JsonObject fresh = parseCacheObject(new String(readFileBytes(file), StandardCharsets.UTF_8));
                        if (fresh != null) {
                            Long freshExp = extractExpireTime(fresh);
                            if (freshExp != null) {
                                long freshExpValue = freshExp;
                                if (freshExpValue == 0L || freshExpValue > System.currentTimeMillis())
                                    return readCacheValue(fresh, valueType, cacheName, cacheKey);
                            }
                        }
                    } catch (Exception ignored) {
                        // 新文件损坏/读不到：按仍需删除处理
                    }
                    if (!file.delete()) {
                        putLog("缓存过期文件删除失败:" + filePath, LogLevel.WARN, "getCache");
                    }
                }
                return this;
            } finally {
                writeLock.unlock();
            }
        } finally {
            reBackLock();
        }
    }

    private static byte[] readFileBytes(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            long length = file.length();
            if (length > Integer.MAX_VALUE - 8)
                throw new IOException("cache file too large: " + length);
            byte[] b = new byte[(int) length];
            int offset = 0;
            while (offset < b.length) {
                int read = in.read(b, offset, b.length - offset);
                if (read == -1) break;
                offset += read;
            }
            return offset == b.length ? b : java.util.Arrays.copyOf(b, offset);
        }
    }

    private JsonObject parseCacheObject(String jsonStr) {
        if (jsonStr == null || jsonStr.trim().isEmpty())
            return null;
        try {
            JsonElement root = JsonParser.parseString(jsonStr);
            if (root != null && root.isJsonObject())
                return root.getAsJsonObject();
        } catch (Exception ignored) {
        }
        return null;
    }

    private Long extractExpireTime(JsonObject cachedata) {
        JsonElement expEl = cachedata.get(CACHE_P_EXPTTIME);
        if (expEl == null || !expEl.isJsonPrimitive() || !expEl.getAsJsonPrimitive().isNumber())
            return null;
        try {
            return expEl.getAsLong();
        } catch (Exception e) {
            return null;
        }
    }

    private Object readCacheValue(JsonObject cachedata, String valueType, String cacheName, String cacheKey) {
        JsonElement valueEl = cachedata.get(CACHE_R_VALUE);
        if (valueEl == null || valueEl.isJsonNull())
            return null;
        Class<?> target = resolveFileValueType(valueType, cachedata);
        return convertJsonValue(valueEl, target, cacheName, cacheKey);
    }

    /** 优先使用调用方显式 valueType；未指定/未知类型时使用写入时记录的实际类名恢复 DTO/数字类型 */
    private Class<?> resolveFileValueType(String valueType, JsonObject cachedata) {
        Class<?> type = resolveDeclaredValueType(valueType);
        if (type == null || type == Object.class) {
            JsonElement classEl = cachedata.get(CACHE_FILE_VALUE_CLASS);
            if (classEl != null && classEl.isJsonPrimitive() && classEl.getAsJsonPrimitive().isString()) {
                Class<?> stored = loadClassSafe(classEl.getAsString());
                if (stored != null)
                    return stored;
            }
        }
        return type == null ? Object.class : type;
    }

    private Class<?> resolveDeclaredValueType(String valueType) {
        if (valueType == null)
            return Object.class;
        String vt = valueType.trim();
        if (vt.isEmpty())
            return Object.class;
        Class<?> type = getValueType(vt);
        if (type != Object.class)
            return type;
        String lower = vt.toLowerCase(Locale.ROOT);
        if (!lower.equals(vt)) {
            type = getValueType(lower);
            if (type != Object.class)
                return type;
        }
        switch (lower) {
            case "array":
                return Object[].class;
            case "arraylist":
            case "maplist":
            case "beanlist":
                return ArrayList.class;
            case "keyed":
            case "beanmap":
                return LinkedHashMap.class;
            case "set":
                return LinkedHashSet.class;
            case "boolean":
                return Boolean.class;
            default:
                // 支持直接传类全限定名，例如自定义 DTO
                if (vt.indexOf('.') > 0) {
                    Class<?> loaded = loadClassSafe(vt);
                    if (loaded != null)
                        return loaded;
                }
                return Object.class;
        }
    }

    private Class<?> loadClassSafe(String className) {
        if (className == null || className.isEmpty())
            return null;
        ClassLoader contextLoader = Thread.currentThread().getContextClassLoader();
        if (contextLoader != null) {
            try {
                return Class.forName(className, false, contextLoader);
            } catch (Throwable ignored) {
            }
        }
        try {
            return Class.forName(className, false, TLFileCache.class.getClassLoader());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Gson readGson() {
        return writeGson != null ? writeGson : gson;
    }

    private Object convertJsonValue(JsonElement valueEl, Class<?> target, String cacheName, String cacheKey) {
        if (valueEl == null || valueEl.isJsonNull())
            return null;
        if (target == null || target == Object.class)
            return genericJsonToJava(valueEl);
        try {
            if (target.isArray()) {
                if (valueEl.isJsonArray()) {
                    JsonArray arr = valueEl.getAsJsonArray();
                    Class<?> component = target.getComponentType();
                    Object out = java.lang.reflect.Array.newInstance(component, arr.size());
                    for (int i = 0; i < arr.size(); i++)
                        java.lang.reflect.Array.set(out, i,
                                convertJsonValue(arr.get(i), component, cacheName, cacheKey));
                    return out;
                }
                return readGson().fromJson(valueEl, target);
            }
            if (List.class.isAssignableFrom(target)) {
                if (valueEl.isJsonArray() && target.isAssignableFrom(ArrayList.class)) {
                    ArrayList<Object> list = new ArrayList<>();
                    for (JsonElement e : valueEl.getAsJsonArray())
                        list.add(genericJsonToJava(e));
                    return list;
                }
                return readGson().fromJson(valueEl, target);
            }
            if (Set.class.isAssignableFrom(target)) {
                if (valueEl.isJsonArray() && target.isAssignableFrom(LinkedHashSet.class)) {
                    LinkedHashSet<Object> set = new LinkedHashSet<>();
                    for (JsonElement e : valueEl.getAsJsonArray())
                        set.add(genericJsonToJava(e));
                    return set;
                }
                return readGson().fromJson(valueEl, target);
            }
            if (Map.class.isAssignableFrom(target)) {
                if (valueEl.isJsonObject()) {
                    Map<Object, Object> map = null;
                    if (target == HashMap.class)
                        map = new HashMap<>();
                    else if (target.isAssignableFrom(LinkedHashMap.class))
                        map = new LinkedHashMap<>();
                    if (map != null) {
                        for (Map.Entry<String, JsonElement> e : valueEl.getAsJsonObject().entrySet())
                            map.put(e.getKey(), genericJsonToJava(e.getValue()));
                        return map;
                    }
                }
                return readGson().fromJson(valueEl, target);
            }
            if (target == Character.class || target == char.class) {
                if (valueEl.isJsonPrimitive()) {
                    String s = valueEl.getAsString();
                    if (s.length() == 1)
                        return s.charAt(0);
                }
                return readGson().fromJson(valueEl, Character.class);
            }
            return readGson().fromJson(valueEl, target);
        } catch (Exception e) {
            putLog("缓存值类型转换失败，按通用 JSON 结构返回: cacheName=" + cacheName
                    + " cacheKey=" + cacheKey + " expected=" + target.getName()
                    + " err=" + e.getMessage(), LogLevel.WARN, "getCache");
            return genericJsonToJava(valueEl);
        }
    }

    /** 无类型信息的通用 JSON 转换：整数按范围还原 Integer/Long，小数 Double，对象 LinkedHashMap，数组 ArrayList */
    private static Object genericJsonToJava(JsonElement el) {
        if (el == null || el.isJsonNull())
            return null;
        if (el.isJsonPrimitive()) {
            JsonPrimitive p = el.getAsJsonPrimitive();
            if (p.isBoolean())
                return p.getAsBoolean();
            if (p.isString())
                return p.getAsString();
            if (p.isNumber())
                return parseJsonNumber(p);
            return p.getAsString();
        }
        if (el.isJsonArray()) {
            ArrayList<Object> list = new ArrayList<>();
            for (JsonElement e : el.getAsJsonArray())
                list.add(genericJsonToJava(e));
            return list;
        }
        if (el.isJsonObject()) {
            LinkedHashMap<String, Object> map = new LinkedHashMap<>();
            for (Map.Entry<String, JsonElement> e : el.getAsJsonObject().entrySet())
                map.put(e.getKey(), genericJsonToJava(e.getValue()));
            return map;
        }
        return null;
    }

    private static Object parseJsonNumber(JsonPrimitive p) {
        String raw = p.getAsString();
        if (raw != null) {
            if (raw.indexOf('.') < 0 && raw.indexOf('e') < 0 && raw.indexOf('E') < 0) {
                try {
                    return Integer.valueOf(raw);
                } catch (NumberFormatException ignored) {
                }
                try {
                    return Long.valueOf(raw);
                } catch (NumberFormatException ignored) {
                }
                try {
                    return new BigInteger(raw);
                } catch (NumberFormatException ignored) {
                }
            } else {
                try {
                    return Double.valueOf(raw);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return p.getAsDouble();
    }

    public boolean writeCache(String cacheName, String cacheKey, Object cacheValue, int exptime) {
        return writeCache(cacheName, cacheKey, cacheValue, exptime, null);
    }

    @Override
    public boolean writeCache(String cacheName, String cacheKey, Object cacheValue, int exptime, String valueType) {
        if (!isValidCacheName(cacheName) || !isValidCacheKey(cacheKey) || cacheTables == null)
            return false;
        // 与 get/delete 同口径：未配置的缓存名不能写。否则显式传 exptime>0 时会写成功，
        // 但 getCache 按配置校验直接判未命中，读永远读不到（行为不一致）
        if (!cacheTables.containsKey(cacheName)) {
            putLog("缓存名未配置，拒绝写入: " + cacheName, LogLevel.WARN, "writeCache");
            return false;
        }
        cacheKey = checkCacheKey(cacheName, cacheKey);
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
            if (cacheValue != null)
                cachedatas.put(CACHE_FILE_VALUE_CLASS, cacheValue.getClass().getName());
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
        if (!isValidCacheName(cacheName) || !isValidCacheKey(cacheKey)
                || cacheTables == null || !cacheTables.containsKey(cacheName))
            return false;
        cacheKey = checkCacheKey(cacheName, cacheKey);
        String filePath = getCacheFileName(cacheName, cacheKey);
        ReentrantReadWriteLock lock = getLock(filePath);
        ReentrantReadWriteLock.WriteLock writeLock = lock.writeLock();
        writeLock.lock();
        try {
            boolean success = true;
            File file = new File(filePath);
            if (file.exists()) {
                if (!file.delete()) {
                    putLog("缓存文件删除失败:" + filePath, LogLevel.ERROR, "deleteCache");
                    success = false;
                }
            }
            // 清理同目标残留的临时文件（各实例/线程后缀不同）；临时文件不是可读缓存项，
            // 清理失败只留日志，不改变"目标缓存项是否删除"的返回语义
            File target = new File(filePath);
            File parent = target.getParentFile();
            if (parent != null) {
                File[] temps = parent.listFiles((d, n) ->
                        n.startsWith(target.getName() + ".") && n.endsWith(".tmp"));
                if (temps != null) {
                    for (File tf : temps) {
                        if (!tf.delete()) {
                            putLog("缓存临时文件删除失败:" + tf.getPath(), LogLevel.WARN, "deleteCache");
                        }
                    }
                }
            }
            return success;
        } finally {
            writeLock.unlock();
            reBackLock();
        }
    }

    /** key 编码后 UTF-8 字节数上限（完整文件名同时受文件系统 255 字节限制） */
    private static final int MAX_KEY_FILE_LEN = 120;
    /** 常见文件系统单个文件名上限（UTF-8 字节） */
    private static final int MAX_FILE_NAME_BYTES = 255;

    /** 将 key 中的非法/不可打印字符编码，并保证完整文件名不超过 UTF-8 字节预算 */
    protected String checkCacheKey(String cacheName, String cacheKey) {
        if (cacheKey == null || cacheKey.isEmpty())
            return "";
        String encoded = encodeCacheKey(cacheKey);
        int budget = MAX_KEY_FILE_LEN;
        if (cacheName != null) {
            // 文件名形如 cacheName_cacheKey.json：预算必须计入重复的 cacheName、下划线和 .json 后缀
            int overhead = utf8Length(cacheName) + 1 + ".json".length();
            int fullNameBudget = MAX_FILE_NAME_BYTES - overhead;
            if (fullNameBudget < budget)
                budget = fullNameBudget;
        }
        if (budget < 0)
            budget = 0;
        if (utf8Length(encoded) > budget) {
            // 超长 key（长 URL / 多字节字符等）用 SHA-256 摘要做文件名，避免超出文件系统限制导致写入失败
            encoded = "h_" + sha256Hex(cacheKey);
        }
        return encoded;
    }

    /** 将 key 中的非法文件名字符进行编码，防止不同 key 映射到同一文件 */
    protected String checkCacheKey(String cacheKey) {
        return checkCacheKey(null, cacheKey);
    }

    private static String encodeCacheKey(String cacheKey) {
        StringBuilder sb = new StringBuilder(cacheKey.length());
        for (int i = 0; i < cacheKey.length(); i++) {
            char c = cacheKey.charAt(i);
            if (isUnsafeFileNameChar(c)) {
                if (c <= 0xFF)
                    sb.append('%').append(String.format("%02X", (int) c));
                else
                    sb.append("%u").append(String.format("%04X", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static boolean isUnsafeFileNameChar(char c) {
        return c == '/' || c == '\\' || c == ':' || c == '*' || c == '?' || c == '"'
                || c == '<' || c == '>' || c == '|' || c == '%'
                || Character.isISOControl(c)
                || c == 0x2028 || c == 0x2029
                || Character.getType(c) == Character.FORMAT
                || Character.isSurrogate(c);
    }

    private static int utf8Length(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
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
        String fileName = cacheName + "_" + cacheKey + ".json";
        if (utf8Length(fileName) > MAX_FILE_NAME_BYTES) {
            // cacheName 自身过长时即使 key 已哈希仍可能超 255 字节：对整个条目名做摘要兜底
            fileName = "h_" + sha256Hex(cacheName + "_" + cacheKey) + ".json";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(cachePath);
        sb.append(File.separator);
        sb.append(cacheName);
        sb.append(File.separator);
        sb.append(fileName);
        return sb.toString();
    }

}
