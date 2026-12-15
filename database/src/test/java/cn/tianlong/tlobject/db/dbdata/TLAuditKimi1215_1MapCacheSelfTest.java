package cn.tianlong.tlobject.db.dbdata;

import cn.tianlong.tlobject.db.TLBaseDataUnit;
import cn.tianlong.tlobject.db.TLTable;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * kimi消息对象分析1215-1 核实修复自测（MapInDB 过期缓存，runnable main）。
 * size()/containsKey() 用的 getMapFromCache 必须检查 cacheExptime，过期后清缓存并回源。
 */
public class TLAuditKimi1215_1MapCacheSelfTest {
    static int pass = 0, fail = 0;

    static class ProbeMap extends MapInDB {
        ProbeMap() { super("probeMap", null, new TLTable("tProbe")); }
        @SuppressWarnings("unchecked")
        void installCache(long time) {
            cacheMap = new ConcurrentHashMap<>();
            Map<String, Object> data = new ConcurrentHashMap<>();
            data.put("k", "v");
            cacheMap.put("time", time);
            cacheMap.put("map", data);
        }
        Map<String, Object> cached() { return getMapFromCache(); }
        boolean cacheEmpty() { return cacheMap == null || cacheMap.isEmpty(); }
    }

    public static void main(String[] args) {
        ProbeMap m = new ProbeMap();
        m.installCache(System.currentTimeMillis() + 60000L);
        Map<String, Object> hit = m.cached();
        check("1 未过期缓存可命中", hit != null && "v".equals(hit.get("k")));

        m.installCache(System.currentTimeMillis() - 1L);
        Map<String, Object> miss = m.cached();
        check("2 过期缓存 getMapFromCache 返回 null 且清空", miss == null && m.cacheEmpty());
        System.out.println("[TLAuditKimi1215_1MapCacheSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
