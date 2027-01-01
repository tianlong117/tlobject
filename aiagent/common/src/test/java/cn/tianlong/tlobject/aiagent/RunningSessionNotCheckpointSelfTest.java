package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 运行中的会话不是断点（全局探测排除）自测（runnable main，无 JUnit）。
 *
 * <p>背景（2027-01-02 真机）：会话 webchat_tianlong_... 任务运行中（dialogAgent 轮次在跑，
 * 存储里是 checkpoint 快照），用户退出登录再登录 → 前端 promptCheckpoint 全局探测
 * findIncomplete 把它当"意外中断断点"弹「断点续传」并显示「第 ? 轮」。契约：</p>
 * <ul>
 *   <li>{@code TLAgentService.doResume}：候选会话正在本进程运行（getSessionRunState
 *       running&gt;0 或 hasChatThread）时全局探测把它加入 excludeSessionIds 继续找下一个
 *       真正的断点；显式 sessionId 查询运行中直接拒绝（不返回断点数据）。</li>
 *   <li>文件版 / DB 版 SessionManager 支持 excludeSessionIds：全局探测排除（checkpoint 与
 *       pending_approval 两类候选都排除）；显式 sessionId 查询不受 exclude 影响。</li>
 *   <li>iteration（轮次号）在 DB 汇总兜底缺 roundSeq 时从开态轮补取（前端不再显示「第 ? 轮」）。</li>
 * </ul>
 *
 * <p>失败退出码 1。</p>
 */
public class RunningSessionNotCheckpointSelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        testFileExclude();
        testDbExclude();
        testResumeSkipsRunningCandidate();
        testResumeExplicitRunningRejected();
        testResumeHasChatThreadCountsAsRunning();
        testResumeAllRunningNoCheckpoint();
        testResumeAgentMissingMarkerIsNotRunning();
        testIterationFilledFromOpenRound();
        System.out.println("[RunningSessionNotCheckpointSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    // ======================== 文件版 SessionManager ========================

    static void testFileExclude() throws Exception {
        Path tmp = Files.createTempDirectory("tl-running-ckpt-file");
        try {
            TLSessionManager mgr = new TLSessionManager("runningCkptFileTest");
            setField(mgr, "sessionStorePath", tmp.toString() + java.io.File.separator);
            setField(mgr, "enableCheckpoint", true);

            storeRound(mgr, "u1", "s_old", "dialogAgent", "r1", SESSION_STATE_CHECKPOINT);
            Thread.sleep(40);
            storeRound(mgr, "u1", "s_run", "dialogAgent", "r1", SESSION_STATE_CHECKPOINT);

            // 1) 不带 exclude：返回最近活跃的 checkpoint 会话（旧行为不变）
            Map<String, Object> newest = mgr.findIncompleteMeta("u1", null);
            check("file 1 不带 exclude 返回最近活跃 checkpoint 会话",
                    newest != null && "s_run".equals(String.valueOf(newest.get("sessionId"))));

            // 2) 带 exclude：跳过运行中会话，继续找下一个真断点
            Map<String, Object> next = mgr.findIncompleteMeta("u1", null, Set.of("s_run"));
            check("file 2 全局探测排除运行中会话，返回下一个真断点",
                    next != null && "s_old".equals(String.valueOf(next.get("sessionId"))));

            // 3) 全部排除 → 无断点
            Map<String, Object> none = mgr.findIncompleteMeta("u1", null, Set.of("s_run", "s_old"));
            check("file 3 候选全部被排除 → 无断点", none == null);

            // 4) 显式 sessionId 查询不受 exclude 影响（排障/内部路径仍可定位）
            Map<String, Object> explicit = mgr.findIncompleteMeta("u1", "s_run", Set.of("s_run"));
            check("file 4 显式 sessionId 查询不受 exclude 影响",
                    explicit != null && "s_run".equals(String.valueOf(explicit.get("sessionId"))));

            // 5) 待批轮（pending_approval）也在排除范围内
            storeRound(mgr, "u1", "s_pend", "dialogAgent", "r1", SESSION_STATE_PENDING_APPROVAL);
            Thread.sleep(40);
            Map<String, Object> p0 = mgr.findIncompleteMeta("u1", null);
            check("file 5a 不带 exclude 时待批轮优先返回",
                    p0 != null && "s_pend".equals(String.valueOf(p0.get("sessionId"))));
            Map<String, Object> p1 = mgr.findIncompleteMeta("u1", null, Set.of("s_pend"));
            check("file 5b 全局探测排除 pending_approval 待批轮后回落到 checkpoint 候选",
                    p1 != null && !"s_pend".equals(String.valueOf(p1.get("sessionId"))));

            // 6) doFindIncomplete 走消息参数 excludeSessionIds（字符串集合）
            TLMsg msg = new TLMsg().setAction("findIncomplete")
                    .setParam("userId", "u1")
                    .setParam("excludeSessionIds", new ArrayList<>(List.of("s_pend", "s_run")));
            TLMsg r = mgr.checkMsgAction(null, msg);
            check("file 6 findIncomplete 消息参数 excludeSessionIds 生效",
                    r.parseBoolean(RESULT, false)
                            && "s_old".equals(r.getStringParam("sessionId", "")));
            // 7) 逗号分隔字符串形式同样生效
            TLMsg msg2 = new TLMsg().setAction("findIncomplete")
                    .setParam("userId", "u1")
                    .setParam("excludeSessionIds", "s_pend, s_run");
            TLMsg r2 = mgr.checkMsgAction(null, msg2);
            check("file 7 excludeSessionIds 逗号串形式生效",
                    r2.parseBoolean(RESULT, false)
                            && "s_old".equals(r2.getStringParam("sessionId", "")));
        } finally {
            deleteRecursively(tmp);
        }
    }

    static void storeRound(TLSessionManager mgr, String userId, String sid, String agent,
                           String roundId, String state) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("sessionId", sid);
        r.put("userId", userId);
        r.put("agentName", agent);
        r.put("roundId", roundId);
        r.put("roundSeq", 1);
        r.put("state", state);
        r.put("userMessage", "hi");
        r.put("messages", new ArrayList<>());
        mgr.storeRound(r);
    }

    // ======================== DB 版 SessionManager ========================

    static void testDbExclude() throws Exception {
        // 1) pending 分支：排除更新的待批轮 → 返回次新的待批轮；SQL 带 not in 且参数顺序正确
        FakeDbTable rounds1 = new FakeDbTable("aiSessionRounds", false);
        FakeDbTable sess1 = new FakeDbTable("aiSessions", true);
        rounds1.rows.add(roundRow("s_pend_new", SESSION_STATE_PENDING_APPROVAL, 200L));
        rounds1.rows.add(roundRow("s_pend_old", SESSION_STATE_PENDING_APPROVAL, 100L));
        TLDatabaseSessionManager db1 = newDbManager(rounds1, sess1);
        Map<String, Object> excluded = db1.findIncompleteMeta("u1", null, Set.of("s_pend_new"));
        check("db 1 pending 分支排除运行中待批轮，返回下一个候选",
                excluded != null && "s_pend_old".equals(String.valueOf(excluded.get("sessionId"))));
        check("db 2 SQL 追加 not in 条件", rounds1.lastSql.contains("not in"));
        List<String> keys = new ArrayList<>(rounds1.lastParams.keySet());
        check("db 3 占位符参数按插入顺序追加（user_id/state/前缀/excludeSid）",
                keys.size() == 4 && "user_id".equals(keys.get(0)) && "state".equals(keys.get(1))
                        && "excludeInternalPrefix".equals(keys.get(2)) && keys.get(3).startsWith("excludeSid_")
                        && "s_pend_new".equals(String.valueOf(rounds1.lastParams.get(keys.get(3)))));
        Map<String, Object> nonePending = db1.findIncompleteMeta("u1", null,
                Set.of("s_pend_new", "s_pend_old"));
        check("db 4 待批轮全部排除 → 无结果（sess 表无断点）", nonePending == null);

        // 2) 汇总表兜底分支：排除更新的 checkpoint 会话 → 返回次新
        FakeDbTable rounds2 = new FakeDbTable("aiSessionRounds", false);
        FakeDbTable sess2 = new FakeDbTable("aiSessions", true);
        sess2.rows.add(sessRow("s_run", SESSION_STATE_CHECKPOINT, 200L));
        sess2.rows.add(sessRow("s_old", SESSION_STATE_CHECKPOINT, 100L));
        TLDatabaseSessionManager db2 = newDbManager(rounds2, sess2);
        Map<String, Object> fb = db2.findIncompleteMeta("u1", null, Set.of("s_run"));
        check("db 5 汇总表兜底排除运行中 checkpoint 会话，返回下一个",
                fb != null && "s_old".equals(String.valueOf(fb.get("sessionId"))));
        check("db 6 兜底 SQL 追加 not in 条件", sess2.lastSql.contains("not in"));

        // 3) 显式 sessionId 查询不受 exclude 影响
        FakeDbTable rounds3 = new FakeDbTable("aiSessionRounds", false);
        FakeDbTable sess3 = new FakeDbTable("aiSessions", true);
        sess3.rows.add(sessRow("s_run", SESSION_STATE_CHECKPOINT, 200L));
        TLDatabaseSessionManager db3 = newDbManager(rounds3, sess3);
        Map<String, Object> exp = db3.findIncompleteMeta("u1", "s_run", Set.of("s_run"));
        check("db 7 显式 sessionId 查询不受 exclude 影响（SQL 无 not in）",
                exp != null && "s_run".equals(String.valueOf(exp.get("sessionId")))
                        && !sess3.lastSql.contains("not in"));
    }

    static TLDatabaseSessionManager newDbManager(FakeDbTable rounds, FakeDbTable sess) throws Exception {
        TLDatabaseSessionManager mgr = new TLDatabaseSessionManager("dbRunningCkptTest");
        setField(mgr, "roundsTable", rounds);
        setField(mgr, "sessTable", sess);
        setField(mgr, "titleColumnReady", true);
        setField(mgr, "pinnedColumnReady", true);
        return mgr;
    }

    static Map<String, Object> roundRow(String sid, String state, long createdAt) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("session_id", sid);
        r.put("user_id", "u1");
        r.put("agent_name", "dialogAgent");
        r.put("round_id", "r_" + createdAt);
        r.put("round_seq", 1);
        r.put("state", state);
        r.put("user_message", "hi");
        r.put("created_at", createdAt);
        r.put("approval_id", SESSION_STATE_PENDING_APPROVAL.equals(state) ? "ap_" + createdAt : null);
        return r;
    }

    static Map<String, Object> sessRow(String sid, String state, long lastActive) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("session_id", sid);
        r.put("user_id", "u1");
        r.put("state", state);
        r.put("agent_name", "dialogAgent");
        r.put("user_message", "hi");
        r.put("last_active", lastActive);
        r.put("msg_count", 1);
        r.put("title", "");
        r.put("pinned", 0);
        return r;
    }

    /** 假表：按 SQL 谓词语义模拟（含 not in excludeSid_* 参数收集），记录最近一次 SQL/参数。 */
    static class FakeDbTable extends TLBaseModule {
        final boolean sessions;
        final List<Map<String, Object>> rows = new ArrayList<>();
        String lastSql = "";
        LinkedHashMap<String, Object> lastParams = new LinkedHashMap<>();

        FakeDbTable(String name, boolean sessions) {
            super(name);
            ifLog = false;
            this.sessions = sessions;
        }

        @Override protected TLBaseModule init() { return this; }

        @Override
        @SuppressWarnings("unchecked")
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            if (!DB_QUERY.equals(msg.getAction()))
                return createMsg().setParam(RESULT, true);
            lastSql = msg.getStringParam(DB_P_SQL, "");
            Map<String, Object> p = msg.getParam(DB_P_PARAMS) instanceof Map
                    ? (Map<String, Object>) msg.getParam(DB_P_PARAMS) : null;
            lastParams = new LinkedHashMap<>();
            if (p != null) lastParams.putAll(p);
            String sql = lastSql;
            boolean pendingQuery = sql.contains("state=?");
            boolean fallbackQuery = sql.contains("state in");
            String stateFilter = pendingQuery && p != null && p.get("state") != null
                    ? String.valueOf(p.get("state")) : null;
            String sidFilter = p != null && p.get("session_id") != null
                    ? String.valueOf(p.get("session_id")) : null;
            boolean excludeBiz = sql.toLowerCase().contains("not like") && p != null
                    && p.values().stream().anyMatch(v -> v != null && "biz:%".equals(String.valueOf(v)));
            Set<String> excluded = new HashSet<>();
            if (sql.contains("not in") && p != null) {
                for (Map.Entry<String, Object> e : p.entrySet())
                    if (e.getKey() != null && e.getKey().startsWith("excludeSid_") && e.getValue() != null)
                        excluded.add(String.valueOf(e.getValue()));
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                String sid = String.valueOf(row.get("session_id"));
                String st = String.valueOf(row.get("state"));
                if (pendingQuery && (stateFilter == null || !stateFilter.equals(st))) continue;
                if (fallbackQuery && !SESSION_STATE_CHECKPOINT.equals(st)
                        && !SESSION_STATE_PENDING_APPROVAL.equals(st)) continue;
                if (sidFilter != null && !sidFilter.equals(sid)) continue;
                if (excludeBiz && sid.startsWith("biz:")) continue;
                if (excluded.contains(sid)) continue;
                out.add(row);
            }
            String orderCol = sql.contains("last_active") ? "last_active" : "created_at";
            out.sort((a, b) -> Long.compare(num(b.get(orderCol)), num(a.get(orderCol))));
            if (out.size() > 1) out = new ArrayList<>(out.subList(0, 1));
            return createMsg().setParam(RESULT, true).setParam(DB_R_RESULT, out);
        }
    }

    static long num(Object v) {
        if (v instanceof Number) return ((Number) v).longValue();
        try { return Long.parseLong(String.valueOf(v)); } catch (Exception e) { return 0L; }
    }

    // ======================== TLAgentService.doResume ========================

    static void testResumeSkipsRunningCandidate() {
        FakeResumeService svc = new FakeResumeService();
        svc.candidates.add(incomplete("s_run", "r1"));
        svc.candidates.add(incomplete("s_stale", "r2"));
        svc.runStates.put("s_run", state(1, false));
        svc.runStates.put("s_stale", state(0, false));

        TLMsg r = svc.call("resume", new TLMsg().setParam("userId", "u1"));
        check("resume 1 全局探测跳过运行中会话，返回下一个真断点",
                r.parseBoolean("success", false) && "s_stale".equals(dataOf(r).get("sessionId")));
        List<TLMsg> queries = svc.sessionQueriesOf("findIncomplete");
        check("resume 2 第二次 findIncomplete 带 excludeSessionIds=[s_run]",
                queries.size() == 2
                        && excludedOf(queries.get(0)).isEmpty()
                        && Set.of("s_run").equals(excludedOf(queries.get(1))));
    }

    static void testResumeExplicitRunningRejected() {
        FakeResumeService svc = new FakeResumeService();
        svc.candidates.add(incomplete("s_run", "r1"));
        svc.runStates.put("s_run", state(1, false));

        TLMsg r = svc.call("resume", new TLMsg().setParam("userId", "u1")
                .setParam("sessionId", "s_run"));
        check("resume 3 显式 sessionId 运行中 → 拒绝且不返回断点数据",
                !r.parseBoolean("success", false) && r.getParam("data") == null
                        && r.getStringParam("error", "").contains("运行中"));
        check("resume 4 显式查询只发一次 findIncomplete（不循环排除）",
                svc.sessionQueriesOf("findIncomplete").size() == 1);
    }

    static void testResumeHasChatThreadCountsAsRunning() {
        FakeResumeService svc = new FakeResumeService();
        svc.candidates.add(incomplete("s_busy", "r1"));
        svc.candidates.add(incomplete("s_ok", "r2"));
        svc.runStates.put("s_busy", state(0, true));    // running=0 但有活跃 chat 线程
        svc.runStates.put("s_ok", state(0, false));

        TLMsg r = svc.call("resume", new TLMsg().setParam("userId", "u1"));
        check("resume 5 hasChatThread=true 也视为运行中（跳过）",
                r.parseBoolean("success", false) && "s_ok".equals(dataOf(r).get("sessionId")));
    }

    static void testResumeAllRunningNoCheckpoint() {
        FakeResumeService svc = new FakeResumeService();
        svc.candidates.add(incomplete("s_run", "r1"));
        svc.runStates.put("s_run", state(1, false));

        TLMsg r = svc.call("resume", new TLMsg().setParam("userId", "u1"));
        check("resume 6 唯一候选运行中 → 无断点",
                !r.parseBoolean("success", false)
                        && "没有可恢复的断点会话".equals(r.getStringParam("error", "")));
        check("resume 7 exclude 无效时不死循环（排除后查空即止）",
                svc.sessionQueriesOf("findIncomplete").size() == 2);
    }

    static void testResumeAgentMissingMarkerIsNotRunning() {
        FakeResumeService svc = new FakeResumeService();
        svc.agentMissing = true;
        svc.candidates.add(incomplete("s_stale", "r2"));

        TLMsg r = svc.call("resume", new TLMsg().setParam("userId", "u1"));
        check("resume 8 agent 模块缺失（IGNOREMODULEISNULL=false 标记）不视为运行中",
                r.parseBoolean("success", false) && "s_stale".equals(dataOf(r).get("sessionId")));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> dataOf(TLMsg r) {
        Object d = r == null ? null : r.getParam("data");
        return d instanceof Map ? (Map<String, Object>) d : new HashMap<>();
    }

    @SuppressWarnings("unchecked")
    static Set<String> excludedOf(TLMsg msg) {
        Object raw = msg == null ? null : msg.getParam("excludeSessionIds");
        Set<String> out = new LinkedHashSet<>();
        if (raw instanceof java.util.Collection) {
            for (Object o : (java.util.Collection<?>) raw)
                if (o != null) out.add(String.valueOf(o));
        }
        return out;
    }

    static Map<String, Object> state(int running, boolean chatThread) {
        Map<String, Object> m = new HashMap<>();
        m.put("running", running);
        m.put("chatThread", chatThread);
        return m;
    }

    static class FakeResumeService extends TLAgentService {
        final List<TLMsg> candidates = new ArrayList<>();
        final Map<String, Map<String, Object>> runStates = new HashMap<>();
        final List<TLMsg> sessionMessages = new ArrayList<>();
        boolean agentMissing = false;

        FakeResumeService() { super("runningCkptResumeSelfTest"); }

        TLMsg call(String action, TLMsg msg) {
            msg.setAction(action);
            return checkMsgAction(null, msg);
        }

        List<TLMsg> sessionQueriesOf(String action) {
            List<TLMsg> out = new ArrayList<>();
            for (TLMsg m : sessionMessages) if (action.equals(m.getAction())) out.add(m);
            return out;
        }

        @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
            if ("sessionManager".equals(moduleName)) {
                sessionMessages.add(msg);
                Set<String> excluded = excludedOf(msg);
                for (TLMsg c : candidates) {
                    String sid = c.getStringParam("sessionId", "");
                    if (!excluded.contains(sid)) return c;
                }
                return new TLMsg().setParam(RESULT, false);
            }
            if ("aiagent".equals(moduleName)) {   // agentModule 默认名
                if (agentMissing)
                    return new TLMsg().setParam(IGNOREMODULEISNULL, false);
                String sid = msg.getStringParam(AI_P_SESSIONID, "");
                Map<String, Object> st = runStates.get(sid);
                boolean running = st != null && ((Integer) st.getOrDefault("running", 0)) > 0;
                boolean chatThread = st != null && Boolean.TRUE.equals(st.get("chatThread"));
                return new TLMsg().setParam(RESULT, true)
                        .setParam("running", running ? 1 : 0)
                        .setParam("hasChatThread", chatThread);
            }
            return super.putMsg(moduleName, msg);
        }

        @Override
        protected List<Map<String, Object>> probeWorkflowRuns(String userId, String roundId) {
            return null;
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
    }

    static TLMsg incomplete(String sessionId, String roundId) {
        return new TLMsg().setParam(RESULT, true)
                .setParam("sessionId", sessionId)
                .setParam("roundId", roundId)
                .setParam("state", "checkpoint")
                .setParam("agentName", "dialogAgent")
                .setParam("userMessage", "hi")
                .setParam("savedAt", 1L)
                .setParam("iteration", 1);
    }

    // ======================== iteration 补取 ========================

    static void testIterationFilledFromOpenRound() {
        IterationFake mgr = new IterationFake(-1);
        TLMsg r = mgr.checkMsgAction(null, new TLMsg().setAction("findIncomplete")
                .setParam("userId", "u1"));
        check("iteration 1 DB 汇总兜底缺 roundSeq 时从开态轮补取轮次号（2）",
                r.parseBoolean(RESULT, false) && r.getIntParam("iteration", 0) == 2);
        check("iteration 2 roundId 仍从开态轮补取",
                "r_iter".equals(r.getStringParam("roundId", "")));
        IterationFake withSeq = new IterationFake(1);
        TLMsg r2 = withSeq.checkMsgAction(null, new TLMsg().setAction("findIncomplete")
                .setParam("userId", "u1"));
        check("iteration 3 meta 已有 roundSeq（1）时不被打开的开态轮 roundSeq（2）覆盖",
                r2.parseBoolean(RESULT, false) && r2.getIntParam("iteration", 0) == 1);
    }

    /** findIncompleteMeta 模拟 DB 汇总兜底（无 roundSeq/roundId），loadRoundData 有开态轮。 */
    static class IterationFake extends TLBaseSessionManager {
        final int metaRoundSeq;   // <=0 表示 meta 不带 roundSeq

        IterationFake(int metaRoundSeq) {
            super("runningCkptIterTest");
            enableCheckpoint = true;
            this.metaRoundSeq = metaRoundSeq;
        }

        @Override protected void storeRound(Map<String, Object> roundData) { }

        @Override protected List<Map<String, Object>> loadRoundData(String sessionId, String userId) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("sessionId", "s_iter");
            r.put("roundId", "r_iter");
            r.put("roundSeq", 2);
            r.put("state", SESSION_STATE_CHECKPOINT);
            r.put("messages", new ArrayList<>());
            List<Map<String, Object>> out = new ArrayList<>();
            out.add(r);
            return out;
        }

        @Override protected Map<String, Object> findLatestMeta(String userId) { return null; }

        @Override protected Map<String, Object> findIncompleteMeta(String userId, String sessionId) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sessionId", "s_iter");
            m.put("state", SESSION_STATE_CHECKPOINT);
            m.put("agentName", "dialogAgent");
            m.put("userMessage", "hi");
            m.put("savedAt", 1L);
            if (metaRoundSeq > 0) m.put("roundSeq", metaRoundSeq);
            return m;
        }

        @Override protected boolean deleteSessionData(String sessionId, String userId) { return true; }
        @Override protected List<Map<String, Object>> listSessionsMeta(String userId) {
            return new ArrayList<>();
        }
        @Override protected boolean setSessionTitle(String sessionId, String userId,
                                                    String title, boolean onlyIfEmpty) { return false; }
        @Override protected boolean setSessionPinned(String sessionId, String userId, boolean pinned) {
            return false;
        }
    }

    // ======================== 公共工具 ========================

    static void setField(Object target, String name, Object value) throws Exception {
        Field f = null;
        for (Class<?> c = target.getClass(); c != null && f == null; c = c.getSuperclass()) {
            try { f = c.getDeclaredField(name); } catch (NoSuchFieldException ignored) { }
        }
        if (f == null) throw new NoSuchFieldException(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    static void deleteRecursively(Path p) {
        try {
            if (Files.isDirectory(p)) {
                try (Stream<Path> walk = Files.walk(p)) {
                    walk.sorted(Comparator.reverseOrder()).forEach(x -> {
                        try { Files.deleteIfExists(x); } catch (Exception ignored) { }
                    });
                }
            }
        } catch (Exception ignored) { }
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
