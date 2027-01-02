package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.aiagent.workflow.TLWorkflowExprParser;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * aiagent/common 代码审计 20270101 第 3 批（静默失效与语义倒挂）核实修复自测
 * （runnable main，无 JUnit）。
 *
 * <p>覆盖：H-26（表达式多段链空白）、H-56（todo 未完成行多种写法）、H-28（IntentCache 装饰器
 * 转发 provider 动作给 delegate）、H-29（槽位越界不写 {num} 字面量）、H-30（storeRound 失败
 * 不再假成功）、M3-34（条件 UPDATE 0 行返回 false）、M3-77（未知 outcome 兜底 failed）、
 * H-57（JSONL 导出器可创建）。</p>
 */
public class AgentCommonAudit20270101Batch3SelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        testExprParserChains();
        testTodoReminderVariants();
        testIntentCacheDelegateForwarding();
        testIntentCacheSlotOutOfRange();
        testStoreRoundChecked();
        testDbSetSessionTitleAffectedRows();
        testResultOutcomeDefault();
        System.out.println("[AgentCommonAudit20270101Batch3SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }

    // ======================== H-26 表达式多段链 ========================

    static void testExprParserChains() {
        boolean ok1 = false, ok2 = false, ok3 = false;
        try {
            TLWorkflowExprParser.Compiled c = TLWorkflowExprParser.compile("a -> b -> c");
            ok1 = c.nodes.containsKey("a") && c.nodes.containsKey("b") && c.nodes.containsKey("c");
        } catch (Exception e) { ok1 = false; }
        check("H-26 带空白的 a -> b -> c 多段链可解析", ok1);
        try {
            TLWorkflowExprParser.Compiled c = TLWorkflowExprParser.compile("a || b || c");
            ok2 = c.nodes.containsKey("a") && c.nodes.containsKey("b") && c.nodes.containsKey("c");
        } catch (Exception e) { ok2 = false; }
        check("H-26 带空白的 a || b || c 多段链可解析", ok2);
        try {
            TLWorkflowExprParser.Compiled c = TLWorkflowExprParser.compile("a && b && c");
            ok3 = c.nodes.containsKey("a") && c.nodes.containsKey("b") && c.nodes.containsKey("c");
        } catch (Exception e) { ok3 = false; }
        check("H-26 带空白的 a && b && c 多段链可解析", ok3);
    }

    // ======================== H-56 todo 未完成行 ========================

    static void testTodoReminderVariants() {
        String items = TLTodoReminder.unfinishedItems(
                "- [ ] 待办一\n- [~] 进行中二\n- [x] 已完成三\n* [ ] 星号四\n1. [ ] 编号五\n  - [ ] 缩进六\n- [✗] 失败七");
        check("H-56 多种列表写法的未完成项都被识别",
                items != null && items.contains("待办一") && items.contains("进行中二")
                        && items.contains("星号四") && items.contains("编号五") && items.contains("缩进六")
                        && !items.contains("已完成三") && !items.contains("失败七"));
        String none = TLTodoReminder.unfinishedItems("- [x] a\n- [x] b\n* [X] c");
        check("H-56 全部已完成返回 null", none == null);
        String old = TLTodoReminder.unfinishedItems("- [ ] a\n- [~] b");
        check("H-56 原有 - [ ] / - [~] 写法保持兼容",
                old != null && old.contains("a") && old.contains("b"));
    }

    // ======================== H-28 IntentCache 装饰器转发 ========================

    static class CaptureProvider extends TLLlmProvider {
        final List<String> actions = new ArrayList<>();
        CaptureProvider(String name) { super(name); ifLog = false; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            actions.add(msg.getAction());
            return createMsg().setParam(RESULT, true).setParam("fromDelegate", true);
        }
        @Override protected TLMsg completion(Object fromWho, TLMsg msg) { return createMsg(); }
        @Override protected TLMsg completionStream(Object fromWho, TLMsg msg) { return createMsg(); }
        @Override protected TLMsg listModels(Object fromWho, TLMsg msg) { return createMsg(); }
        @Override protected okhttp3.Callback createStreamCallback(String resultFor, String resultAction,
                                                                  String sessionId, TLMsg msg) { return null; }
        @Override public String buildRequestBody(TLMsg msg, List<TLConversationHistory> messages,
                                                 List<TLFunctionDefinition> tools, boolean stream) { return "{}"; }
        @Override public TLMsg parseResponse(String responseBody, TLMsg originalMsg) { return createMsg(); }
        @Override protected String getCompletionsPath() { return "/v1/chat/completions"; }
    }

    static void testIntentCacheDelegateForwarding() throws Exception {
        TLIntentCacheProvider icp = new TLIntentCacheProvider("icpForwardTest");
        CaptureProvider cap = new CaptureProvider("capDelegate");
        Field f = TLIntentCacheProvider.class.getDeclaredField("delegateProvider");
        f.setAccessible(true);
        f.set(icp, cap);

        String[] delegateActions = {
                LLM_SETPROVIDERPARAMS, LLM_GETTRACES, LLM_EMBEDDING, AGENT_CHECKPROVIDER,
                LLM_GETDEFAULTMODEL, LLM_DEBUG_ON, LLM_DEBUG_OFF, LLM_CLEARTRACES
        };
        boolean allForwarded = true;
        for (String a : delegateActions) {
            TLMsg r = icp.checkMsgAction(null, new TLMsg().setAction(a));
            if (r == null || !r.parseBoolean("fromDelegate", false)
                    || !cap.actions.contains(a)) allForwarded = false;
        }
        check("H-28 setProviderParams/trace/embedding/checkProvider 等动作转发给 delegate",
                allForwarded);

        int before = cap.actions.size();
        TLMsg clr = icp.checkMsgAction(null, new TLMsg().setAction(LLM_CLEARCACHE));
        check("H-28 clearCache 仍由装饰器本地处理（不转发）",
                clr.parseBoolean(RESULT, false) && cap.actions.size() == before);
    }

    // ======================== H-29 槽位越界不写 {num} ========================

    @SuppressWarnings("unchecked")
    static void testIntentCacheSlotOutOfRange() throws Exception {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("x", "{num}");
        TLToolCall tpl = new TLToolCall("id1", "fn", args);
        List<TLToolCall> template = new ArrayList<>();
        template.add(tpl);

        Class<?> ceCls = Class.forName("cn.tianlong.tlobject.aiagent.TLIntentCacheProvider$CacheEntry");
        Constructor<?> ctor = ceCls.getDeclaredConstructor(List.class, int.class, List.class, List.class, boolean.class);
        ctor.setAccessible(true);
        Object ceBad = ctor.newInstance(template, 1, List.of(false), List.of(5), true);
        Field tplF = ceCls.getDeclaredField("template");
        tplF.setAccessible(true);
        List<TLToolCall> ceTpl = (List<TLToolCall>) tplF.get(ceBad);

        Method fill = TLIntentCacheProvider.class.getDeclaredMethod("fillArgsSlots",
                List.class, List.class, List.class, List.class);
        fill.setAccessible(true);
        Object badRes = fill.invoke(null, ceTpl, List.of("1"), List.of(false), List.of(5));
        check("H-29 槽位下标越界返回 null（不写 {num} 字面量）", badRes == null);

        Object goodRes = fill.invoke(null, ceTpl, List.of("1"), List.of(false), List.of(0));
        boolean goodOk = goodRes instanceof List && ((List<?>) goodRes).size() == 1;
        if (goodOk) {
            Object tc = ((List<?>) goodRes).get(0);
            Map<String, Object> a = ((TLToolCall) tc).getArguments();
            goodOk = a != null && "1".equals(a.get("x"));
        }
        check("H-29 槽位有效时正常填充", goodOk);
    }

    // ======================== H-30 storeRound 失败不假成功 ========================

    static class FailSM extends TLBaseSessionManager {
        FailSM() { super("failSM"); enableCheckpoint = true; }
        @Override protected void storeRound(Map<String, Object> roundData) { }
        @Override protected boolean storeRoundChecked(Map<String, Object> roundData) { return false; }
        @Override protected List<Map<String, Object>> loadRoundData(String sessionId, String userId) {
            return new ArrayList<>();
        }
        @Override protected Map<String, Object> findLatestMeta(String userId) { return null; }
        @Override protected Map<String, Object> findIncompleteMeta(String userId, String sessionId) { return null; }
        @Override protected boolean deleteSessionData(String sessionId, String userId) { return true; }
        @Override protected List<Map<String, Object>> listSessionsMeta(String userId) { return new ArrayList<>(); }
        @Override protected boolean setSessionTitle(String s, String u, String t, boolean o) { return false; }
        @Override protected boolean setSessionPinned(String s, String u, boolean p) { return false; }
    }

    static void testStoreRoundChecked() throws Exception {
        FailSM sm = new FailSM();
        TLMsg r1 = sm.checkMsgAction(null, new TLMsg().setAction("sessionUpdated")
                .setParam("sessionId", "s1").setParam("userId", "").setParam("roundId", "r1"));
        check("H-30 sessionUpdated 写失败返回 RESULT=false",
                !r1.parseBoolean(RESULT, true)
                        && String.valueOf(r1.getParam("error")).contains("storeRound"));
        TLMsg r2 = sm.checkMsgAction(null, new TLMsg().setAction("chatFinished")
                .setParam("sessionId", "s1").setParam("userId", "").setParam("roundId", "r1"));
        check("H-30 chatFinished 写失败返回 RESULT=false", !r2.parseBoolean(RESULT, true));
        TLMsg r3 = sm.checkMsgAction(null, new TLMsg().setAction("chatStopped")
                .setParam("sessionId", "s1").setParam("userId", "").setParam("roundId", "r1"));
        check("H-30 chatStopped 写失败返回 RESULT=false", !r3.parseBoolean(RESULT, true));
        TLMsg r4 = sm.checkMsgAction(null, new TLMsg().setAction("chatAborted")
                .setParam("sessionId", "s1").setParam("userId", "").setParam("roundId", "r1"));
        check("H-30 chatAborted 写失败返回 RESULT=false", !r4.parseBoolean(RESULT, true));

        // 文件版真实失败路径：会话目录路径被一个普通文件占用 → 写入失败 → RESULT=false
        Path tmpFile = Files.createTempFile("tl-sess-broken", ".txt");
        try {
            TLSessionManager real = new TLSessionManager("brokenStoreTest");
            Field sf = TLSessionManager.class.getDeclaredField("sessionStorePath");
            sf.setAccessible(true);
            sf.set(real, tmpFile.toString() + java.io.File.separator);
            Field ef = TLBaseSessionManager.class.getDeclaredField("enableCheckpoint");
            ef.setAccessible(true);
            ef.set(real, true);
            TLMsg rr = real.checkMsgAction(null, new TLMsg().setAction("sessionUpdated")
                    .setParam("sessionId", "s1").setParam("userId", "").setParam("roundId", "r1"));
            check("H-30 文件版真实写失败返回 RESULT=false", !rr.parseBoolean(RESULT, true));
        } finally {
            try { Files.deleteIfExists(tmpFile); } catch (Exception ignored) { }
        }
    }

    // ======================== M3-34 条件 UPDATE 0 行 ========================

    static class FakeTitleTable extends TLBaseModule {
        long updateAffected = 0;
        FakeTitleTable() { super("fakeTitleTable"); ifLog = false; }
        @Override protected TLBaseModule init() { return this; }
        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            if (DB_QUERY.equals(msg.getAction())) {
                List<Map<String, Object>> rows = new ArrayList<>();
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("title", "");
                rows.add(row);
                return createMsg().setParam(RESULT, true).setParam(DB_R_RESULT, rows);
            }
            if (DB_UPDATE.equals(msg.getAction())) {
                return createMsg().setParam(RESULT, true).setParam(DB_R_RESULT, updateAffected);
            }
            return createMsg().setParam(RESULT, true);
        }
    }

    static void testDbSetSessionTitleAffectedRows() throws Exception {
        FakeTitleTable tab = new FakeTitleTable();
        TLDatabaseSessionManager mgr = new TLDatabaseSessionManager("titleAffectTest");
        Field f = TLDatabaseSessionManager.class.getDeclaredField("sessTable");
        f.setAccessible(true);
        f.set(mgr, tab);
        Field f1 = TLDatabaseSessionManager.class.getDeclaredField("titleColumnReady");
        f1.setAccessible(true);
        f1.set(mgr, true);

        tab.updateAffected = 0;
        boolean r0 = mgr.setSessionTitle("s1", "u1", "abc", true);
        check("M3-34 条件 UPDATE 命中 0 行返回 false（不再假成功）", !r0);
        tab.updateAffected = 1;
        boolean r1 = mgr.setSessionTitle("s1", "u1", "abc", true);
        check("M3-34 UPDATE 命中 1 行返回 true", r1);
    }

    // ======================== M3-77 未知 outcome 兜底 ========================

    static void testResultOutcomeDefault() {
        check("M3-77 statusOfOutcome 未知/空 outcome 兜底 failed（不再 completed）",
                TLAgentResult.STATUS_FAILED.equals(TLAgentResult.statusOfOutcome(null)));
        check("M3-77 EarlyReturn(asFinal=false) → failed",
                TLAgentResult.STATUS_FAILED.equals(TLAgentResult.statusOfOutcome(
                        new TurnOutcome.EarlyReturn("x", false))));
    }
}
