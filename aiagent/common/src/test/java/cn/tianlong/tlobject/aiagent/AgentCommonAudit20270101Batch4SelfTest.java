package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.aiagent.group.TLGroupCheckpointer;
import cn.tianlong.tlobject.aiagent.workflow.TLAgentWorkflow;
import cn.tianlong.tlobject.aiagent.workflow.TLWorkflowCheckpointer;
import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/**
 * aiagent/common 代码审计 20270101 第 4 批（数据一致性/并发/生命周期）核实修复自测
 * （runnable main，无 JUnit）。
 *
 * <p>覆盖：H-63（group beginRun ABORTED 终态）、H-64/M2-22（finishRun 走 CAS）、H-65（cancelSession
 * systemArgs sessionId）、H-66（unregisterFunction 按引用精确清理配置）、H-16（sessionReports
 * 清理）、H-17（getAgentReports 归属+身份口径）、H-18（deltaMessages 负下标）、H-19（预算裁剪
 * 截 tool_calls 参数）、H-31（assembleSession 不裸强转）、H-32（roundSeq 单次原子分配）、
 * G-04（会话文件后缀匹配歧义）、H-50（旁白码点截断）、H-62（TurnIdentity 非空校验）。</p>
 */
public class AgentCommonAudit20270101Batch4SelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        testGroupCheckpointer();
        testWorkflowCheckpointerFinishCas();
        testCancelSessionSystemParam();
        testUnregisterFunctionPrecise();
        testTLAiAgentFixes();
        testAssembleSessionRoundIdNorm();
        testDbRoundSeqSingleAtomic();
        testDbRoundSeqFailureNotCached();
        testSessionFileSuffixAmbiguity();
        testNarrationClipAndIdentity();
        System.out.println("[AgentCommonAudit20270101Batch4SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }

    // ======================== 假表 ========================

    static class FakeTable implements IObject {
        final List<TLMsg> received = new ArrayList<>();
        java.util.function.Function<TLMsg, TLMsg> responder = m -> DB_UPDATE.equals(m.getAction())
                ? okResult().setParam(DB_R_RESULT, 1) : okResult();
        @Override public String getName() { return "fakeTableB4"; }
        @Override public TLMsg putMsg(IObject toWho, TLMsg msg) {
            received.add(msg);
            return responder.apply(msg);
        }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            received.add(msg);
            return responder.apply(msg);
        }
        TLMsg lastOf(String action) {
            TLMsg last = null;
            for (TLMsg m : received) if (action.equals(m.getAction())) last = m;
            return last;
        }
    }

    static TLMsg okResult() { return new TLMsg().setParam(RESULT, true); }

    static Map<String, Object> row(Object... kv) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) row.put(String.valueOf(kv[i]), kv[i + 1]);
        return row;
    }

    static List<Map<String, Object>> listOf(Map<String, Object> m) {
        List<Map<String, Object>> l = new ArrayList<>();
        l.add(m);
        return l;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> paramsOf(TLMsg m) {
        if (m == null) return null;
        Object p = m.getParam(DB_P_PARAMS);
        return p instanceof Map ? (Map<String, Object>) p : null;
    }

    // ======================== H-63/H-64 组 checkpointer ========================

    static void testGroupCheckpointer() {
        FakeTable runs = new FakeTable();
        FakeTable cps = new FakeTable();
        TLGroupCheckpointer cp = new TLGroupCheckpointer(new TLAgentGroup("grpChkTest"), runs, cps);

        // H-63：已存在 ABORTED 终态 → 拒绝并提示 terminal（旧实现落入 default 提示 use groupResume）
        runs.responder = m -> DB_QUERY.equals(m.getAction())
                ? okResult().setParam(DB_R_RESULT,
                        listOf(row("thread_id", "th-ab", "status", "ABORTED")))
                : okResult();
        cn.tianlong.tlobject.aiagent.group.GroupCheckpointStore.RunRecord rec =
                new cn.tianlong.tlobject.aiagent.group.GroupCheckpointStore.RunRecord();
        rec.threadId = "th-ab";
        rec.groupName = "g";
        cn.tianlong.tlobject.aiagent.group.GroupCheckpointStore.BeginResult br = cp.beginRun(rec);
        check("H-63 beginRun 对 ABORTED 终态提示 terminal（不再提示 groupResume）",
                !br.ok && br.error != null && br.error.contains("terminal")
                        && !br.error.contains("groupResume"));

        // H-64：finishRun 走 CAS（SQL 含 status in (?) 条件）且写 final_output
        runs.received.clear();
        runs.responder = m -> DB_UPDATE.equals(m.getAction())
                ? okResult().setParam(DB_R_RESULT, 1) : okResult();
        cp.finishRun("th-fin", "COMPLETED", "最终输出");
        TLMsg up = runs.lastOf(DB_UPDATE);
        String sql = up == null ? "" : String.valueOf(up.getStringParam(DB_P_SQL, ""));
        Map<String, Object> p = paramsOf(up);
        check("H-64 finishRun 改走 CAS（WHERE status in）",
                sql.contains("status in") && p != null && "COMPLETED".equals(p.get("status"))
                        && "最终输出".equals(p.get("final_output")));
    }

    /** 占位类型避免额外 import（与 GroupCheckpointStore.BeginResult 同名冲突防护） */
    static class GroupCheckpointerBeginResult { }

    static void testWorkflowCheckpointerFinishCas() {
        FakeTable runs = new FakeTable();
        FakeTable cps = new FakeTable();
        TLWorkflowCheckpointer cp = new TLWorkflowCheckpointer(new TLAgentWorkflow("wfChkTest"), runs, cps);
        runs.responder = m -> DB_UPDATE.equals(m.getAction())
                ? okResult().setParam(DB_R_RESULT, 1)
                : okResult();
        cp.finishRun("th-wf", "COMPLETED", "done");
        TLMsg up = runs.lastOf(DB_UPDATE);
        String sql = up == null ? "" : String.valueOf(up.getStringParam(DB_P_SQL, ""));
        check("M2-22 workflow finishRun 走 CAS（WHERE status in）",
                sql.contains("status in") && sql.contains("where thread_id=?"));
    }

    // ======================== H-65 cancelSession ========================

    static void testCancelSessionSystemParam() throws Exception {
        TLToolExecutor ex = new TLToolExecutor("toolExecB4");
        Class<?> stateCls = Class.forName("cn.tianlong.tlobject.aiagent.TLToolExecutor$ExecutionState");
        Constructor<?> ctor = stateCls.getDeclaredConstructor(String.class, String.class, CountDownLatch.class);
        ctor.setAccessible(true);
        Object state = ctor.newInstance("exec-1", "sid-sys", new CountDownLatch(1));
        Field sf = TLToolExecutor.class.getDeclaredField("states");
        sf.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> states = (Map<String, Object>) sf.get(ex);
        states.put("exec-1", state);

        TLMsg msg = new TLMsg().setAction("toolExecCancel").setSystemParam(AI_P_SESSIONID, "sid-sys");
        TLMsg r = ex.checkMsgAction(null, msg);
        check("H-65 cancelSession 按 systemArgs sessionId 命中取消（旧实现恒匹配 default）",
                r != null && r.parseBoolean(RESULT, false) && r.getIntParam("cancelled", 0) == 1
                        && !states.containsKey("exec-1"));
    }

    // ======================== H-66 unregisterFunction ========================

    static class TestTM extends TLToolManager {
        TestTM() { super("tmBatch4"); ifLog = false; }
    }

    static class DummyTool extends TLBaseModule {
        DummyTool(String n) { super(n); ifLog = false; }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
    }

    @SuppressWarnings("unchecked")
    static void testUnregisterFunctionPrecise() throws Exception {
        TestTM tm = new TestTM();
        DummyTool shared = new DummyTool("sharedModB4");
        Field ff = TLToolManager.class.getDeclaredField("functions");
        ff.setAccessible(true);
        Map<String, Object> functions = (Map<String, Object>) ff.get(tm);
        Class<?> feCls = Class.forName("cn.tianlong.tlobject.aiagent.TLToolManager$FunctionEntry");
        Constructor<?> feCtor = feCls.getDeclaredConstructor(String.class, String.class, String.class,
                TLBaseModule.class, String.class, Map.class);
        feCtor.setAccessible(true);
        functions.put("fnSkillB4", feCtor.newInstance("fnSkillB4", SKILL_EXECUTE, "skill", shared, "d", null));
        functions.put("fnAgentB4", feCtor.newInstance("fnAgentB4", SKILL_EXECUTE, "agent", shared, "d", null));

        Field mcf = findField(TLBaseModule.class, "modulesClass");
        mcf.setAccessible(true);
        Object mcObj = mcf.get(tm);
        HashMap<String, String> cfg = new HashMap<>();
        cfg.put("sameClassAs", "dummy");
        ((Map<String, HashMap<String, String>>) mcObj).put("sharedModB4", cfg);

        Method ureg = TLToolManager.class.getDeclaredMethod("unregisterFunction",
                Object.class, TLMsg.class, String.class);
        ureg.setAccessible(true);
        TLMsg msg = new TLMsg().setAction(AGENT_UNREGISTERSKILL)
                .setParam(AI_P_SKILLNAME, "fnSkillB4").setParam("persist", false);
        ureg.invoke(tm, null, msg, "skill");

        check("H-66 注销 skill 后同名 agent 条目仍在、模块配置未被误删",
                !functions.containsKey("fnSkillB4") && functions.containsKey("fnAgentB4")
                        && ((Map<?, ?>) mcObj).containsKey("sharedModB4"));
    }

    static Field findField(Class<?> cls, String name) throws Exception {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try { return c.getDeclaredField(name); } catch (NoSuchFieldException ignored) { }
        }
        throw new NoSuchFieldException(name);
    }

    // ======================== H-16/H-17/H-18/H-19 TLAiAgent ========================

    static class OwnerSM extends TLBaseModule {
        final Map<String, String> owners = new HashMap<>();
        OwnerSM() { super("sessionManager"); ifLog = false; }
        @Override protected TLBaseModule init() { return this; }
        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            if ("sessionOwner".equals(msg.getAction())) {
                String sid = msg.getStringParam(AI_P_SESSIONID, "");
                String owner = owners.get(sid);
                return createMsg().setParam(RESULT, true).setParam("found", owner != null)
                        .setParam("owner", owner == null ? "" : owner);
            }
            return createMsg();
        }
    }

    static class TestAgent extends TLAiAgent {
        TestAgent(String n) { super(n); ifLog = false; }
        void reg(String name, Object m) { modules.put(name, m); }
        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
    }

    @SuppressWarnings("unchecked")
    static void testTLAiAgentFixes() throws Exception {
        TestAgent agent = new TestAgent("batch4Agent");
        // H-16：clearSessionRuntime 清理 sessionReports
        Field rf = TLAiAgent.class.getDeclaredField("sessionReports");
        rf.setAccessible(true);
        Map<String, Object> reports = (Map<String, Object>) rf.get(agent);
        reports.put("sid-clear", new java.util.concurrent.ConcurrentLinkedDeque<TLMsg>());
        TLMsg clr = agent.clearSessionRuntime(agent,
                new TLMsg().setAction(AGENT_CLEARSESSIONRUNTIME).setParam(AI_P_SESSIONID, "sid-clear"));
        check("H-16 clearSessionRuntime 清理 sessionReports",
                clr.parseBoolean(RESULT, false) && !reports.containsKey("sid-clear"));

        // H-17：getAgentReports 归属校验 + sessionId 解析 systemArgs 优先
        OwnerSM sm = new OwnerSM();
        sm.owners.put("sid-bob", "bob");
        agent.reg("sessionManager", sm);
        reports.put("sid-bob", new java.util.concurrent.ConcurrentLinkedDeque<TLMsg>());
        TLMsg denied = agent.getAgentReports(new TLMsg().setParam(AI_P_SESSIONID, "sid-bob")
                .setSystemParam("userId", "alice"));
        check("H-17 getAgentReports 他人会话被拒",
                denied != null && !denied.parseBoolean(RESULT, true)
                        && String.valueOf(denied.getParam("error")).contains("无权访问"));
        TLMsg allowed = agent.getAgentReports(new TLMsg().setParam(AI_P_SESSIONID, "sid-bob")
                .setSystemParam("userId", "bob"));
        check("H-17 getAgentReports 本人会话放行", allowed.parseBoolean(RESULT, false));
        // systemArgs sessionId 优先于 args
        java.util.concurrent.ConcurrentLinkedDeque<TLMsg> dq = new java.util.concurrent.ConcurrentLinkedDeque<>();
        TLMsg rep = new TLMsg();
        rep.setParam(TLAgentReport.F_KIND, "narration");
        rep.setParam(TLAgentReport.F_TEXT, "from-sys");
        dq.add(rep);
        reports.put("sys-sid", dq);
        TLMsg pref = new TLMsg().setParam(AI_P_SESSIONID, "sid-bob")
                .setSystemParam(AI_P_SESSIONID, "sys-sid");
        TLMsg r2 = agent.getAgentReports(pref);
        List<?> r2list = r2.getListParam("reports", new ArrayList<>());
        check("H-17 getAgentReports sessionId 解析 systemArgs 优先（args 伪造无效）",
                r2.parseBoolean(RESULT, false) && r2list != null && r2list.size() == 1
                        && String.valueOf(((Map<?, ?>) r2list.get(0)).get("text")).equals("from-sys"));

        // H-18：deltaMessages startIdx<0 不再抛 IOOBE
        Method dm = TLAiAgent.class.getDeclaredMethod("deltaMessages", List.class, int.class);
        dm.setAccessible(true);
        List<TLConversationHistory> hist = new ArrayList<>();
        hist.add(new TLConversationHistory(TLConversationHistory.Role.user, "u"));
        hist.add(new TLConversationHistory(TLConversationHistory.Role.assistant, "a"));
        Object delta = dm.invoke(agent, hist, -1);
        check("H-18 deltaMessages startIdx<0 夹到 0（不抛越界）",
                delta instanceof List && ((List<?>) delta).size() == 2);

        // H-19：预算裁剪截 tool_calls arguments（保留配对，防 sanitizeToolPairs 把孤儿工具调用整条清掉）
        agent.contextTokenLimit = 1000;
        agent.defaultMaxTokens = 0;
        List<TLConversationHistory> trimList = new ArrayList<>();
        trimList.add(new TLConversationHistory(TLConversationHistory.Role.user, "hi"));
        TLConversationHistory asst = new TLConversationHistory(TLConversationHistory.Role.assistant, "");
        Map<String, Object> bigArgs = new LinkedHashMap<>();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 20000; i++) sb.append('x');
        bigArgs.put("content", sb.toString());
        List<TLToolCall> tcs = new ArrayList<>();
        tcs.add(new TLToolCall("c1", "file_operation", bigArgs));
        asst.setToolCalls(tcs);
        trimList.add(asst);
        TLConversationHistory toolMsg = new TLConversationHistory(TLConversationHistory.Role.tool, "ok");
        toolMsg.setToolCallId("c1");
        trimList.add(toolMsg);
        Method tr = TLAiAgent.class.getDeclaredMethod("trimToContextBudget", List.class);
        tr.setAccessible(true);
        tr.invoke(agent, trimList);
        boolean kept = trimList.contains(asst);
        Map<String, Object> afterArgs = kept && asst.getToolCalls() != null
                ? asst.getToolCalls().get(0).getArguments() : null;
        check("H-19 trimToContextBudget 截断 tool_calls 超长 arguments",
                kept && afterArgs != null && afterArgs.containsKey("_truncated"));
    }

    // ======================== H-31 assembleSession ========================

    static class RoundFakeSM extends TLBaseSessionManager {
        final List<Map<String, Object>> rows = new ArrayList<>();
        RoundFakeSM() { super("roundFakeSM"); enableCheckpoint = true; }
        @Override protected void storeRound(Map<String, Object> roundData) { }
        @Override protected List<Map<String, Object>> loadRoundData(String sessionId, String userId) {
            return rows;
        }
        @Override protected Map<String, Object> findLatestMeta(String userId) { return null; }
        @Override protected Map<String, Object> findIncompleteMeta(String userId, String sessionId) { return null; }
        @Override protected boolean deleteSessionData(String sessionId, String userId) { return true; }
        @Override protected List<Map<String, Object>> listSessionsMeta(String userId) { return new ArrayList<>(); }
        @Override protected boolean setSessionTitle(String s, String u, String t, boolean o) { return false; }
        @Override protected boolean setSessionPinned(String s, String u, boolean p) { return false; }
    }

    static void testAssembleSessionRoundIdNorm() {
        RoundFakeSM sm = new RoundFakeSM();
        Map<String, Object> r1 = new LinkedHashMap<>();
        r1.put("sessionId", "s1");
        r1.put("state", SESSION_STATE_CHECKPOINT);
        r1.put("roundId", null);                 // 旧实现 getOrDefault 返回 null（key 存在）
        r1.put("roundSeq", 1);
        r1.put("messages", new ArrayList<>());
        Map<String, Object> r2 = new LinkedHashMap<>();
        r2.put("sessionId", "s1");
        r2.put("state", SESSION_STATE_CHECKPOINT);
        r2.put("roundId", 123);                  // 非 String：旧实现裸强转 CCE
        r2.put("roundSeq", 2);
        r2.put("messages", new ArrayList<>());
        sm.rows.add(r1);
        sm.rows.add(r2);
        boolean ok = false;
        try {
            TLMsg a = sm.assembleSession("s1", "u1");
            ok = a != null && a.parseBoolean(RESULT, false);
        } catch (Throwable t) {
            ok = false;
        }
        check("H-31 assembleSession 容忍 null/非 String roundId（不 CCE/null key）", ok);
    }

    // ======================== H-32 roundSeq 单次原子 ========================

    static class SeqTable extends TLBaseModule {
        boolean failMax;
        SeqTable() { super("seqTableB4"); ifLog = false; }
        @Override protected TLBaseModule init() { return this; }
        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            if (DB_QUERY.equals(msg.getAction())) {
                String sql = msg.getStringParam(DB_P_SQL, "");
                if (sql.contains("max(round_seq)")) {
                    if (failMax) return createMsg().setParam(RESULT, false);
                    return createMsg().setParam(RESULT, true)
                            .setParam(DB_R_RESULT, listOf(row("max_seq", 5)));
                }
                return createMsg().setParam(RESULT, true).setParam(DB_R_RESULT, new ArrayList<>());
            }
            return createMsg().setParam(RESULT, true);
        }
    }

    /** R-02：查询历史 max 失败不得把 0 固化进缓存（本次时间戳兜底，下次重试按真实 max 续号）。 */
    static void testDbRoundSeqFailureNotCached() throws Exception {
        TLDatabaseSessionManager mgr = new TLDatabaseSessionManager("seqTestB4Fail");
        Field f = findField(TLDatabaseSessionManager.class, "roundsTable");
        f.setAccessible(true);
        SeqTable table = new SeqTable();
        table.failMax = true;
        f.set(mgr, table);
        Method m = TLDatabaseSessionManager.class.getDeclaredMethod("resolveRoundSeq",
                String.class, String.class, Map.class);
        m.setAccessible(true);
        long fallback = (Long) m.invoke(mgr, "sF", "r1", new LinkedHashMap<String, Object>());
        Field cf = findField(TLDatabaseSessionManager.class, "roundSeqCounters");
        cf.setAccessible(true);
        Map<?, ?> counters = (Map<?, ?>) cf.get(mgr);
        check("R-02 查询失败：时间戳兜底且不写缓存",
                fallback > 1_000_000_000_000L && !counters.containsKey("sF"));
        table.failMax = false;
        long next1 = (Long) m.invoke(mgr, "sF", "r2", new LinkedHashMap<String, Object>());
        long next2 = (Long) m.invoke(mgr, "sF", "r3", new LinkedHashMap<String, Object>());
        check("R-02 下次重试查询成功：从真实 max(5) 起接续 6、7", next1 == 6 && next2 == 7);
    }

    static void testDbRoundSeqSingleAtomic() throws Exception {
        TLDatabaseSessionManager mgr = new TLDatabaseSessionManager("seqTestB4");
        Field f = findField(TLDatabaseSessionManager.class, "roundsTable");
        f.setAccessible(true);
        f.set(mgr, new SeqTable());
        Method m = TLDatabaseSessionManager.class.getDeclaredMethod("resolveRoundSeq",
                String.class, String.class, Map.class);
        m.setAccessible(true);
        long s1 = (Long) m.invoke(mgr, "s1", "r1", new LinkedHashMap<String, Object>());
        long s2 = (Long) m.invoke(mgr, "s1", "r2", new LinkedHashMap<String, Object>());
        check("H-32 新 roundId 单调递增（从 max+1 起：6、7）", s1 == 6 && s2 == 7);
    }

    // ======================== G-04 文件后缀歧义 ========================

    static void testSessionFileSuffixAmbiguity() throws Exception {
        Path tmp = Files.createTempDirectory("tl-suffix-b4");
        try {
            TLSessionManager mgr = new TLSessionManager("suffixTestB4");
            Field sf = TLSessionManager.class.getDeclaredField("sessionStorePath");
            sf.setAccessible(true);
            sf.set(mgr, tmp.toString() + java.io.File.separator);
            Field ef = findField(TLBaseSessionManager.class, "enableCheckpoint");
            ef.setAccessible(true);
            ef.set(mgr, true);

            Map<String, Object> r = new LinkedHashMap<>();
            r.put("sessionId", "A_B");
            r.put("userId", "u1");
            r.put("agentName", "agent");
            r.put("roundId", "r1");
            r.put("roundSeq", 1);
            r.put("state", SESSION_STATE_CHECKPOINT);
            r.put("userMessage", "hi");
            r.put("messages", new ArrayList<>());
            mgr.storeRound(r);

            Map<String, Object> wrong = mgr.findIncompleteMeta("u1", "B");
            check("G-04 后缀歧义：查 sid=B 不会误命中 agent_A_B.json（sessionId=A_B）", wrong == null);
            Map<String, Object> right = mgr.findIncompleteMeta("u1", "A_B");
            check("G-04 精确 sessionId=A_B 仍可命中",
                    right != null && "A_B".equals(String.valueOf(right.get("sessionId"))));
        } finally {
            try {
                Files.walk(tmp).sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) { }
                });
            } catch (Exception ignored) { }
        }
    }

    // ======================== H-50 / H-62 ========================

    static void testNarrationClipAndIdentity() {
        StringBuilder emoji = new StringBuilder();
        for (int i = 0; i < 10; i++) emoji.append("😀");
        String clipped = TLProcessNarration.clip(emoji.toString(), 5);
        int cp = clipped.codePointCount(0, clipped.length());
        boolean noLone = true;
        for (int i = 0; i < clipped.length(); i++) {
            char c = clipped.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= clipped.length() || !Character.isLowSurrogate(clipped.charAt(i + 1))) noLone = false;
            } else if (Character.isLowSurrogate(c)) {
                if (i == 0 || !Character.isHighSurrogate(clipped.charAt(i - 1))) noLone = false;
            }
        }
        check("H-50 clip 按码点截断：无孤立代理对且码点数 ≤ max",
                cp <= 5 && noLone && clipped.endsWith("…"));
        check("H-50 clip 未超限原样返回", "abc".equals(TLProcessNarration.clip("abc", 5)));
        check("H-50 clip max=1 返回单个省略号", "…".equals(TLProcessNarration.clip("abcdef", 1)));

        boolean threw = false;
        try {
            new TurnIdentity(null, "root", "r1", "u1", "agent");
        } catch (NullPointerException e) {
            threw = true;
        }
        check("H-62 TurnIdentity 空 sessionId 构造抛 NPE（requireNonNull）", threw);
        boolean ok = true;
        try {
            new TurnIdentity("s1", "s1", "r1", "u1", "agent");
        } catch (Throwable t) { ok = false; }
        check("H-62 TurnIdentity 正常构造通过", ok);
    }
}
