package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 内部派生会话（biz:*）不参与全局断点探测自测（runnable main，无 JUnit）。
 *
 * <p>背景（2027-01-01 真机）：dialogAgent 会话正常完成（根会话 completed），但其派生的
 * 业务会话 biz:webchat_... 因 aiagent_master 返回 submit_result_missing（Failed 终态按设计
 * 保留 checkpoint 供恢复）停在 checkpoint；重启后 findIncomplete 全局探测不过滤内部派生会话，
 * 把隐藏的 biz 会话当成用户断点弹「有断点」。契约：未指定 sessionId 的全局探测忽略
 * biz:* 内部派生会话（显式按 sessionId 查仍可定位）。</p>
 *
 * <p>失败退出码 1。</p>
 */
public class InternalSessionCheckpointFilterSelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        testFileSessionGlobalSkipsInternal();
        testDbSessionGlobalSkipsInternal();
        System.out.println("[InternalSessionCheckpointFilterSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    // ======================== 文件版 ========================

    static void testFileSessionGlobalSkipsInternal() throws Exception {
        Path tmp = Files.createTempDirectory("tl-internal-ckpt-file");
        try {
            TLSessionManager mgr = new TLSessionManager("internalCkptFileTest");
            setField(mgr, "sessionStorePath", tmp.toString() + java.io.File.separator);
            setField(mgr, "enableCheckpoint", true);

            // 1) 事故复现：人类根会话正常 completed；隐藏的 biz 会话停在 checkpoint（更新）
            storeRound(mgr, "u1", "webchat_u1_1", "dialogAgent", "r1", SESSION_STATE_COMPLETED);
            Thread.sleep(30);
            storeRound(mgr, "u1", "biz:webchat_u1_1", "aiagent_master", "r1", SESSION_STATE_CHECKPOINT);
            Map<String, Object> meta = mgr.findIncompleteMeta("u1", null);
            check("file 1 全局探测忽略内部派生 biz 会话的 checkpoint（根会话已正常完成）",
                    meta == null);

            // 2) biz 待批轮更新也不得压过人类会话的断点（待批/checkpoint 两类候选都过滤）
            storeRound(mgr, "u1", "webchat_u1_2", "dialogAgent", "r1", SESSION_STATE_CHECKPOINT);
            Thread.sleep(30);
            storeRound(mgr, "u1", "biz:webchat_u1_2", "aiagent_master", "r1", SESSION_STATE_PENDING_APPROVAL);
            Map<String, Object> human = mgr.findIncompleteMeta("u1", null);
            check("file 2 全局探测跳过更新的 biz 待批轮，返回人类会话断点",
                    human != null && "webchat_u1_2".equals(String.valueOf(human.get("sessionId"))));

            // 3) 显式按 sessionId 查询仍可定位（不破坏内部/排障路径）
            Map<String, Object> explicit = mgr.findIncompleteMeta("u1", "biz:webchat_u1_2");
            check("file 3 显式 sessionId 查询仍可定位 biz 会话",
                    explicit != null
                            && "biz:webchat_u1_2".equals(String.valueOf(explicit.get("sessionId"))));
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

    // ======================== DB 版（假表按 SQL 过滤语义模拟） ========================

    static void testDbSessionGlobalSkipsInternal() throws Exception {
        // 1) 只有 biz 会话有开态（pending_approval 轮 + 汇总 checkpoint）→ 全局探测必须无结果
        FakeDbTable rounds1 = new FakeDbTable("aiSessionRounds", false);
        FakeDbTable sess1 = new FakeDbTable("aiSessions", true);
        rounds1.rows.add(roundRow("biz:webchat_u1_1", SESSION_STATE_PENDING_APPROVAL, 200L));
        sess1.rows.add(sessRow("biz:webchat_u1_1", SESSION_STATE_CHECKPOINT, 200L));
        sess1.rows.add(sessRow("webchat_u1_1", SESSION_STATE_COMPLETED, 300L));
        TLDatabaseSessionManager db1 = newDbManager(rounds1, sess1);
        Map<String, Object> none = db1.findIncompleteMeta("u1", null);
        check("db 1 全局探测忽略 biz 待批轮与 checkpoint（只剩隐藏会话有断点时不提示）",
                none == null);

        // 2) 人类待批轮 + 更新的 biz 待批轮 → 返回人类会话
        FakeDbTable rounds2 = new FakeDbTable("aiSessionRounds", false);
        FakeDbTable sess2 = new FakeDbTable("aiSessions", true);
        rounds2.rows.add(roundRow("webchat_u1_2", SESSION_STATE_PENDING_APPROVAL, 100L));
        rounds2.rows.add(roundRow("biz:webchat_u1_2", SESSION_STATE_PENDING_APPROVAL, 200L));
        sess2.rows.add(sessRow("webchat_u1_2", SESSION_STATE_PENDING_APPROVAL, 100L));
        TLDatabaseSessionManager db2 = newDbManager(rounds2, sess2);
        Map<String, Object> human = db2.findIncompleteMeta("u1", null);
        check("db 2 全局探测跳过更新的 biz 待批轮，返回人类待批轮",
                human != null && "webchat_u1_2".equals(String.valueOf(human.get("sessionId")))
                        && SESSION_STATE_PENDING_APPROVAL.equals(String.valueOf(human.get("state"))));

        // 3) 汇总表兜底分支：人类 checkpoint + 更新的 biz checkpoint → 返回人类
        FakeDbTable rounds3 = new FakeDbTable("aiSessionRounds", false);
        FakeDbTable sess3 = new FakeDbTable("aiSessions", true);
        sess3.rows.add(sessRow("webchat_u1_3", SESSION_STATE_CHECKPOINT, 100L));
        sess3.rows.add(sessRow("biz:webchat_u1_3", SESSION_STATE_CHECKPOINT, 200L));
        TLDatabaseSessionManager db3 = newDbManager(rounds3, sess3);
        Map<String, Object> fallback = db3.findIncompleteMeta("u1", null);
        check("db 3 汇总表兜底跳过 biz checkpoint，返回人类 checkpoint",
                fallback != null && "webchat_u1_3".equals(String.valueOf(fallback.get("sessionId"))));

        // 4) 显式 sessionId 查询不排除（排障/内部路径可定位）
        Map<String, Object> explicit = db1.findIncompleteMeta("u1", "biz:webchat_u1_1");
        check("db 4 显式 sessionId 查询仍可定位 biz 会话",
                explicit != null
                        && "biz:webchat_u1_1".equals(String.valueOf(explicit.get("sessionId"))));
    }

    static TLDatabaseSessionManager newDbManager(FakeDbTable rounds, FakeDbTable sess) throws Exception {
        TLDatabaseSessionManager mgr = new TLDatabaseSessionManager("dbInternalCkptTest");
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
        r.put("agent_name", "aiagent_master");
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
        r.put("agent_name", "agent");
        r.put("user_message", "hi");
        r.put("last_active", lastActive);
        r.put("msg_count", 1);
        r.put("title", "");
        r.put("pinned", 0);
        return r;
    }

    /** 假表：按 SQL 谓词语义模拟（state=? / state in / session_id / not like 排除前缀 / 排序取首行） */
    static class FakeDbTable extends TLBaseModule {
        final boolean sessions;
        final List<Map<String, Object>> rows = new ArrayList<>();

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
            String sql = msg.getStringParam(DB_P_SQL, "");
            Map<String, Object> p = msg.getParam(DB_P_PARAMS) instanceof Map
                    ? (Map<String, Object>) msg.getParam(DB_P_PARAMS) : null;
            boolean pendingQuery = sql.contains("state=?");
            boolean fallbackQuery = sql.contains("state in");
            String stateFilter = pendingQuery && p != null && p.get("state") != null
                    ? String.valueOf(p.get("state")) : null;
            String sidFilter = p != null && p.get("session_id") != null
                    ? String.valueOf(p.get("session_id")) : null;
            boolean excludeBiz = sql.toLowerCase().contains("not like") && p != null
                    && p.values().stream().anyMatch(v -> v != null && "biz:%".equals(String.valueOf(v)));
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                String sid = String.valueOf(row.get("session_id"));
                String st = String.valueOf(row.get("state"));
                if (pendingQuery && (stateFilter == null || !stateFilter.equals(st))) continue;
                if (fallbackQuery && !SESSION_STATE_CHECKPOINT.equals(st)
                        && !SESSION_STATE_PENDING_APPROVAL.equals(st)) continue;
                if (sidFilter != null && !sidFilter.equals(sid)) continue;
                if (excludeBiz && sid.startsWith("biz:")) continue;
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
