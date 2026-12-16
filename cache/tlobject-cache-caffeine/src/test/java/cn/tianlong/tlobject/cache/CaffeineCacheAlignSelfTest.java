package cn.tianlong.tlobject.cache;

/**
 * cache/caffeine 分析1213 修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：逐条 exptime 生效（含已存在缓存）、exptime=0 动态创建、null 值哨兵。
 * 失败退出码 1。
 */
public class CaffeineCacheAlignSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        TLCaffeine cache = new TLCaffeine("caffeineAlignTest");

        check("1 未配置缓存名 exptime=0 也能写（原返回失败）",
                cache.writeCache("dyn", "k1", "v1", 0, null));
        check("2 动态缓存可读回", "v1".equals(cache.getCache("dyn", "k1", null)));

        check("3 null 值不再抛 NPE（存哨兵）", cache.writeCache("dyn", "k2", null, 0, null));
        check("4 null 值按未命中返回哨兵",
                !cache.isCacheValue(cache.getCache("dyn", "k2", null)));

        check("5 已存在缓存逐条 exptime 生效（写入成功）",
                cache.writeCache("dyn", "k3", "v3", 60, null));
        check("6 未过期时可读", "v3".equals(cache.getCache("dyn", "k3", null)));
        cache.keyExpiries.get("dyn").put("k3", System.currentTimeMillis() - 1);   // 人为置为已过期
        check("7 逐条过期后读不到", !cache.isCacheValue(cache.getCache("dyn", "k3", null)));

        check("8 未配置且 exptime<0 仍失败",
                !cache.writeCache("notConfigured", "k", "v", -1, null));

        boolean nullThrew = false;
        boolean nullWrite = true, nullDelete = true;
        Object nullGet = null;
        try {
            nullGet = cache.getCache("dyn", null, null);
            nullWrite = cache.writeCache("dyn", null, "v", 0, null);
            nullDelete = cache.deleteCache("dyn", null, null);
        } catch (Throwable t) {
            nullThrew = true;
        }
        check("9 null key 统一拒绝不抛异常",
                !nullThrew && nullGet == cache && !nullWrite && !nullDelete);
        check("10 空串 key 统一拒绝",
                !cache.writeCache("dyn", "", "v", 0, null)
                        && !cache.isCacheValue(cache.getCache("dyn", "", null))
                        && !cache.deleteCache("dyn", "", null));

        System.out.println("[CaffeineCacheAlignSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
