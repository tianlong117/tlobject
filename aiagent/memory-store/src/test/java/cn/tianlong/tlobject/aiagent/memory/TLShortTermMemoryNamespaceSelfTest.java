package cn.tianlong.tlobject.aiagent.memory;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.base.TLMsg;

import java.lang.reflect.Field;
import java.util.List;

/**
 * 短期记忆 namespace 前缀自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P2）：store 用 buildScopedKey(sessionId:key)（含 agentNamespace），
 * 但 search/clearAll 用裸 sessionId+":" 前缀 → 配 namespace 后检索恒空、清除失效。
 *
 * <p>失败退出码 1。
 */
public class TLShortTermMemoryNamespaceSelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        TLShortTermMemoryModule m = new TLShortTermMemoryModule("shortTermNsTest");
        setField(m, cn.tianlong.tlobject.aiagent.TLBaseMemory.class, "agentNamespace", "ns1");
        m.init();

        m.store(null, new TLMsg().setParam(AI_P_SESSIONID, "s1")
                .setParam(AI_P_MEMORYKEY, "k1").setParam(AI_P_MEMORYVALUE, "hello world"));
        m.store(null, new TLMsg().setParam(AI_P_SESSIONID, "s2")
                .setParam(AI_P_MEMORYKEY, "k2").setParam(AI_P_MEMORYVALUE, "hello other"));

        TLMsg found = m.search(null, new TLMsg().setParam(AI_P_SESSIONID, "s1")
                .setParam(AI_P_MEMORYQUERY, "hello"));
        List<?> results = (List<?>) found.getParam(AI_P_MEMORYRESULT);
        check("namespace 下 search 能检索本会话", results != null && results.size() == 1);

        TLMsg cleared = m.clearAll(null, new TLMsg().setParam(AI_P_SESSIONID, "s1"));
        TLMsg after = m.search(null, new TLMsg().setParam(AI_P_SESSIONID, "s1")
                .setParam(AI_P_MEMORYQUERY, "hello"));
        List<?> afterResults = (List<?>) after.getParam(AI_P_MEMORYRESULT);
        check("namespace 下 clearAll(session) 生效",
                cleared.getIntParam("cleared", 0) == 1
                        && (afterResults == null || afterResults.isEmpty()));

        System.out.println("[TLShortTermMemoryNamespaceSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void setField(Object target, Class<?> cls, String name, Object value) throws Exception {
        Field f = cls.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
