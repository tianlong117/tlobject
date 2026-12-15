package cn.tianlong.tlobject.cache;

/**
 * kimi消息对象分析1215-1 核实修复自测（TLCaffeine，runnable main）。
 * 覆盖：动态缓存 exptime=-1 仍失败（规则一致）、exptime=0 清除旧逐条过期时间、失败写不覆盖原值。
 */
public class TLAuditKimi1215_1CaffeineSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        TLCaffeine cache = new TLCaffeine("caffeineKimiProbe");
        cache.writeCache("dyn", "k", "v0", 0, null);
        check("1 动态缓存已存在时 exptime=-1 写入仍失败（与首次规则一致）",
                !cache.writeCache("dyn", "k", "v1", -1, null) && "v0".equals(cache.getCache("dyn", "k", null)));

        check("2 显式 exptime>0 写入成功", cache.writeCache("dyn", "k", "v2", 60, null));
        check("3 逐条过期表记录已写入", cache.keyExpiries.get("dyn") != null
                && cache.keyExpiries.get("dyn").get("k") != null);
        check("4 后续 exptime=0 写入清除旧逐条过期时间", cache.writeCache("dyn", "k", "v3", 0, null)
                && (cache.keyExpiries.get("dyn") == null || cache.keyExpiries.get("dyn").get("k") == null));
        check("5 值已更新为 v3", "v3".equals(cache.getCache("dyn", "k", null)));

        cache.writeCache("dyn", "k", "v4", 60, null);
        Long before = cache.keyExpiries.get("dyn").get("k");
        boolean neg = cache.writeCache("dyn", "k", "v5", -1, null);
        Long after = cache.keyExpiries.get("dyn").get("k");
        check("6 exptime=-1 被拒绝：值/旧过期时间均不变",
                !neg && "v4".equals(cache.getCache("dyn", "k", null))
                        && java.util.Objects.equals(before, after));

        System.out.println("[TLAuditKimi1215_1CaffeineSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
