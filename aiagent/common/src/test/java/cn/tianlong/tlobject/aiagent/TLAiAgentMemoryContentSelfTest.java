package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static cn.tianlong.tlobject.aiagent.TLAiAgentParamString.AI_P_MEMORYRESULT;
import static cn.tianlong.tlobject.aiagent.TLAiAgentParamString.AI_P_SESSIONID;
import static cn.tianlong.tlobject.aiagent.TLAiAgentParamString.AI_P_USERMESSAGE;

/**
 * 记忆内容治理自测（runnable main，无 JUnit——仓库惯例）。
 * 2026-12-13 真机：记忆里旧的"再来两首爱情诗…工作流已暂停在节点 confirmSummary，
 * 等待人工批准"被当成本轮任务（当前是做汉堡披萨询价）。这里覆盖两道闸：
 * ① 记忆条目单条/总长限幅（旧诗全文不再整段进提示词）；
 * ② 召回过滤"工作流暂停等待人工批准"的悬挂状态摘要。
 * 失败退出码 1。
 */
public class TLAiAgentMemoryContentSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        testEntryTruncation();
        testTotalBudget();
        testZeroCaps();
        testPausedFilter();
        testPausedFilterDisabled();
        System.out.println("[TLAiAgentMemoryContentSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    // ---------- ① 单条限幅 ----------
    static void testEntryTruncation() {
        TLAiAgent agent = new TLAiAgent("memoryContentTest");
        agent.memoryEntryMaxChars = 600;
        agent.memoryMaxChars = 4000;
        String longValue = repeat('A', 2000) + "TAILMARK";
        String ctx = agent.buildMemoryContext(Collections.singletonList(entry("k1", "session_summary", longValue)));
        check("1 记忆头部提示保留", ctx != null && ctx.contains("以下是你过往的历史记忆"));
        check("2 超长条目被截断（不含结尾标记）", ctx != null && !ctx.contains("TAILMARK"));
        check("3 截断带提示", ctx != null && ctx.contains("…（已截断）"));
        check("4 保留前 600 字符", ctx != null && ctx.contains(repeat('A', 600)));
    }

    // ---------- ① 总长限幅 ----------
    static void testTotalBudget() {
        TLAiAgent agent = new TLAiAgent("memoryContentTest2");
        agent.memoryEntryMaxChars = 600;
        agent.memoryMaxChars = 4000;
        List<TLMemoryEntry> entries = new ArrayList<>();
        for (int i = 0; i < 20; i++)
            entries.add(entry("k" + i, "session_summary", "ENTRY" + i + "-" + repeat('B', 500)));
        String ctx = agent.buildMemoryContext(entries);
        check("5 总长不超过上限", ctx != null && ctx.length() <= 4000);
        int lines = 0;
        if (ctx != null) {
            int idx = 0;
            while ((idx = ctx.indexOf("- ENTRY", idx)) >= 0) { lines++; idx += 5; }
        }
        check("6 超出预算的条目不再注入", lines > 0 && lines < 20);
        check("7 第一条仍在", ctx != null && ctx.contains("ENTRY0-"));
    }

    // ---------- ① 0=不限制 ----------
    static void testZeroCaps() {
        TLAiAgent agent = new TLAiAgent("memoryContentTest3");
        agent.memoryEntryMaxChars = 0;
        agent.memoryMaxChars = 0;
        String longValue = repeat('C', 2000) + "TAILMARK";
        String ctx = agent.buildMemoryContext(Collections.singletonList(entry("k", "session_summary", longValue)));
        check("8 关闭限幅后完整注入", ctx != null && ctx.contains("TAILMARK"));
        check("9 关闭限幅不加截断提示", ctx != null && !ctx.contains("已截断"));
    }

    // ---------- ② 悬挂状态过滤（默认开） ----------
    static void testPausedFilter() {
        Probe probe = new Probe(Arrays.asList(
                entry("k_summary", "session_summary", "本会话早期摘要：订单报价已完成", "s-current"),
                entry("k_paused", "session_summary",
                        "好的，再来两首爱情诗 → （工作流已暂停在节点 confirmSummary，等待人工批准。……）",
                        "s-current"),
                entry("k_other", "chat_history", "别的会话：讲个笑话", "s-other")));
        List<TLMemoryEntry> entries = probe.recall();
        check("10 普通摘要保留", find(entries, "k_summary") != null);
        check("11 暂停等待批准的旧任务被过滤", find(entries, "k_paused") == null);
        check("12 其他会话记忆不受影响", find(entries, "k_other") != null);
    }

    // ---------- ② 可配置关闭 ----------
    static void testPausedFilterDisabled() {
        Probe probe = new Probe(Collections.singletonList(
                entry("k_paused", "session_summary",
                        "旧任务：再来两首爱情诗（工作流已暂停在节点 confirmSummary，等待人工批准）", "s-current")));
        probe.memoryFilterPaused = false;
        check("13 关闭过滤后暂停摘要保留", find(probe.recall(), "k_paused") != null);
    }

    // ======================== 驱动 ========================

    static class Probe extends TLAiAgent {
        Probe(List<TLMemoryEntry> entries) {
            super("memoryContentProbe");
            memoryStores = new ConcurrentHashMap<>();
            memoryStores.put("fake", new FakeMemory(entries));
        }

        List<TLMemoryEntry> recall() {
            TLMsg m = createMsg().setParam(AI_P_USERMESSAGE, "之前的任务清单5个，为何只完成了2个")
                    .setSystemParam(AI_P_SESSIONID, "s-current")
                    .setSystemParam("userId", "u1");
            TLMsg r = recallAgentMemory(null, m);
            Object v = r == null ? null : r.getListParam(AI_P_MEMORYRESULT, null);
            return v instanceof List ? (List<TLMemoryEntry>) v : new ArrayList<>();
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
        @Override public void putLog(TLMsg msg, LogLevel logLevel, String tag) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag,
                                     Boolean ifWait, String threadPool, String module) { }
    }

    static class FakeMemory extends TLBaseMemory {
        final List<TLMemoryEntry> entries;

        FakeMemory(List<TLMemoryEntry> entries) {
            super("fakeMemoryContent");
            this.entries = entries;
        }

        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            return createMsg().setParam(RESULT, true)
                    .setParam(AI_P_MEMORYRESULT, new ArrayList<>(entries));
        }

        @Override protected TLMsg store(Object fromWho, TLMsg msg) { return createMsg().setParam(RESULT, true); }
        @Override protected TLMsg retrieve(Object fromWho, TLMsg msg) { return createMsg().setParam(RESULT, true); }
        @Override protected TLMsg search(Object fromWho, TLMsg msg) { return checkMsgAction(fromWho, msg); }
        @Override protected TLMsg delete(Object fromWho, TLMsg msg) { return createMsg().setParam(RESULT, true); }
        @Override protected TLMsg clearAll(Object fromWho, TLMsg msg) { return createMsg().setParam(RESULT, true); }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
        @Override public void putLog(TLMsg msg, LogLevel logLevel, String tag) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag,
                                     Boolean ifWait, String threadPool, String module) { }
    }

    static TLMemoryEntry entry(String key, String tag, String value) {
        TLMemoryEntry e = new TLMemoryEntry(key, value, "longTerm");
        e.setTag(tag);
        e.setCreatedAt(System.currentTimeMillis());
        return e;
    }

    static TLMemoryEntry entry(String key, String tag, String value, String sessionId) {
        TLMemoryEntry e = entry(key, tag, value);
        Map<String, Object> meta = new HashMap<>();
        meta.put("sessionId", sessionId);
        e.setMetadata(meta);
        return e;
    }

    static TLMemoryEntry find(List<TLMemoryEntry> list, String key) {
        for (TLMemoryEntry e : list) if (key.equals(e.getKey())) return e;
        return null;
    }

    static String repeat(char c, int n) {
        char[] arr = new char[n];
        Arrays.fill(arr, c);
        return new String(arr);
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
