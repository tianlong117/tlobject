package cn.tianlong.tlobject.aiagent.memory;

import cn.tianlong.tlobject.aiagent.TLBaseMemory;

import java.lang.reflect.Field;

/**
 * DB 记忆检索 key 前缀自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-04 FULL A1/A2/A8）：
 * <ul>
 *   <li>写入用 buildScopedKey（含 agentNamespace），检索曾用裸 userId + ":%" → 配 namespace 后恒空；</li>
 *   <li>userId 允许下划线，LIKE 未转义 → alice_2 会匹配 aliceX2，跨用户泄漏；</li>
 *   <li>query 未转义 %/_。</li>
 * </ul>
 * 现统一经 userKeyLikePrefix：含 namespace、转义通配符，SQL 配 escape '!'。
 *
 * <p>失败退出码 1。
 */
public class TLDatabaseMemoryKeyPrefixSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        TLDatabaseMemoryModule m = new TLDatabaseMemoryModule("testDbMemoryKeyPrefix");

        check("无 namespace 时前缀 = userId:", "alice:%".equals(m.userKeyLikePrefix("alice")));

        setNamespace(m, "ns");
        check("有 namespace 时前缀含 ns:", "ns:alice:%".equals(m.userKeyLikePrefix("alice")));
        check("下划线被转义（alice_2 不会匹配 aliceX2）",
                "ns:alice!_2:%".equals(m.userKeyLikePrefix("alice_2")));
        check("百分号被转义", "ns:a!%b:%".equals(m.userKeyLikePrefix("a%b")));
        check("感叹号自身被转义", "ns:a!!b:%".equals(m.userKeyLikePrefix("a!b")));

        System.out.println("[TLDatabaseMemoryKeyPrefixSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void setNamespace(TLDatabaseMemoryModule m, String ns) throws Exception {
        Field f = TLBaseMemory.class.getDeclaredField("agentNamespace");
        f.setAccessible(true);
        f.set(m, ns);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
