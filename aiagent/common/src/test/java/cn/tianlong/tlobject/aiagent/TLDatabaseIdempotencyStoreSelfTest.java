package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.aiagent.policy.TLDatabaseIdempotencyStore;
import cn.tianlong.tlobject.aiagent.policy.TLMemoryIdempotencyStore;
import cn.tianlong.tlobject.aiagent.policy.TLToolIdempotencyStore;
import cn.tianlong.tlobject.aiagent.policy.ToolPolicySpec;
import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.db.TLTable;
import cn.tianlong.tlobject.modules.LogLevel;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * DB 版工具副作用幂等存储自测（2027-01-01，runnable main，无 JUnit）。
 *
 * <p>覆盖 TLDatabaseIdempotencyStore（语义与内存实现对齐：NEW/IN_PROGRESS/REPLAY、代次 token、
 * 失败墓碑、TTL、LRU 不淘汰 RUNNING、DB 故障 fail-open）以及 TLToolExecutor 接线：
 * {@code idempotencyStore=db} 装配 → 跨执行器实例（模拟进程重启）从 DB 重放、
 * 结构化结果经 Gson 往返保留、表不可用回落内存并 WARN。
 *
 * <p>用假表对象（{@link FakeSqlTable}）按 JDBC 位置绑定语义模拟 SQL：INSERT 列按占位符顺序
 * 绑定参数值、UPDATE 的 SET/WHERE 占位符按出现顺序绑定参数值——SQL 与参数顺序写错会在
 * 断言语义层面暴露，而不是只比字符串。
 */
public class TLDatabaseIdempotencyStoreSelfTest implements TLAiAgentParamString {

    static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        testStoreLifecycle();
        testGenerationAndTombstone();
        testTtlExpiryAndSize();
        testEvictionSkipsRunning();
        testDbErrorFailOpen();
        testPersistenceAcrossExecutors();
        testExecutorWiring();
        System.out.println("[TLDatabaseIdempotencyStoreSelfTest] pass=" + passed + " fail=" + failed);
        if (failed > 0) System.exit(1);
    }

    // ======================== 1. 基本生命周期 ========================

    static void testStoreLifecycle() {
        FakeSqlTable t = new FakeSqlTable();
        TLDatabaseIdempotencyStore st = newStore(t, 2000);

        TLToolIdempotencyStore.BeginResult b1 = st.begin("k1", "tool", 60000);
        check("1 首次 begin=NEW 且带代次 token",
                b1.status == TLToolIdempotencyStore.BeginStatus.NEW
                        && b1.token != null && !b1.token.isEmpty());
        check("2 RUNNING 时再 begin=IN_PROGRESS",
                st.begin("k1", "tool", 60000).status == TLToolIdempotencyStore.BeginStatus.IN_PROGRESS);

        TLToolExecutor.ToolResult payload = new TLToolExecutor.ToolResult();
        payload.output = "cached-output";
        payload.files = new ArrayList<>(List.of("a.txt"));
        payload.finalStatus = "done";
        check("3 complete 返回 true", st.complete("k1", b1.token, payload, "cached-output"));

        TLToolIdempotencyStore.BeginResult b3 = st.begin("k1", "tool", 60000);
        check("4 DONE 后 begin=REPLAY 且带文本输出",
                b3.status == TLToolIdempotencyStore.BeginStatus.REPLAY
                        && "cached-output".equals(b3.output));
        check("5 REPLAY payload 还原为 ToolResult 且 files 保留（DB JSON 往返）",
                b3.payload instanceof TLToolExecutor.ToolResult
                        && List.of("a.txt").equals(((TLToolExecutor.ToolResult) b3.payload).files));
        check("6 已 DONE 再 complete 返回 false（幂等 no-op）",
                !st.complete("k1", b1.token, payload, "x"));

        TLToolIdempotencyStore.BeginResult bf = st.begin("k1f", "tool", 60000);
        check("7 fail 返回 true", st.fail("k1f", bf.token));
        check("8 fail 墓碑后 begin=NEW（允许重试）",
                st.begin("k1f", "tool", 60000).status == TLToolIdempotencyStore.BeginStatus.NEW);
        check("9 空 key 返回 NEW 无 token（与内存实现一致）",
                st.begin("", "tool", 60000).status == TLToolIdempotencyStore.BeginStatus.NEW
                        && st.begin("", "tool", 60000).token == null);

        // 写入的行带 key_hash（sha256），不把原始 key 当主键；complete 后状态为 DONE
        Map<String, Object> k1Row = t.rows.get(sha256Hex("k1"));
        check("10 行以 key_hash 为主键且记录 tool_name/ttl/status",
                k1Row != null && "DONE".equals(String.valueOf(k1Row.get("status")))
                        && "tool".equals(String.valueOf(k1Row.get("tool_name")))
                        && ((Number) k1Row.get("ttl_ms")).longValue() == 60000L);
    }

    // ======================== 2. 代次 token / 失败墓碑 ========================

    static void testGenerationAndTombstone() {
        FakeSqlTable t = new FakeSqlTable();
        TLDatabaseIdempotencyStore st = newStore(t, 2000);

        TLToolIdempotencyStore.BeginResult t1 = st.begin("g", "tool", 60000);
        t.rows.get(sha256Hex("g")).put("expire_at", System.currentTimeMillis() - 10);
        TLToolIdempotencyStore.BeginResult t2 = st.begin("g", "tool", 60000);
        check("11 过期后新执行 NEW 且代次 token 不同",
                t2.status == TLToolIdempotencyStore.BeginStatus.NEW
                        && !t1.token.equals(t2.token));
        check("12 旧代次 complete 不生效", !st.complete("g", t1.token, null, "old"));
        check("13 新执行仍 RUNNING（旧 complete 未覆盖）",
                st.begin("g", "tool", 60000).status == TLToolIdempotencyStore.BeginStatus.IN_PROGRESS);
        check("14 新代次 complete 生效", st.complete("g", t2.token, null, "new"));
        TLToolIdempotencyStore.BeginResult rp = st.begin("g", "tool", 60000);
        check("15 重放返回新结果",
                rp.status == TLToolIdempotencyStore.BeginStatus.REPLAY && "new".equals(rp.output));

        // 旧代次 fail 不删除新执行占位
        TLToolIdempotencyStore.BeginResult x1 = st.begin("h", "tool", 60000);
        t.rows.get(sha256Hex("h")).put("expire_at", System.currentTimeMillis() - 10);
        TLToolIdempotencyStore.BeginResult x2 = st.begin("h", "tool", 60000);
        check("16 旧代次 fail 不删除新执行占位",
                !st.fail("h", x1.token)
                        && st.begin("h", "tool", 60000).status == TLToolIdempotencyStore.BeginStatus.IN_PROGRESS);

        // 失败墓碑：超时兜底先 fail，真实 worker 迟到成功仍可恢复 DONE
        TLToolIdempotencyStore.BeginResult lt = st.begin("late", "tool", 60000);
        st.fail("late", lt.token);
        check("17 迟到成功可经墓碑恢复 DONE", st.complete("late", lt.token, null, "late-ok"));
        TLToolIdempotencyStore.BeginResult lateRp = st.begin("late", "tool", 60000);
        check("18 墓碑恢复后重放返回迟到结果",
                lateRp.status == TLToolIdempotencyStore.BeginStatus.REPLAY && "late-ok".equals(lateRp.output));

        // 新执行开始后旧代次迟到 complete 被拒绝
        TLToolIdempotencyStore.BeginResult nt = st.begin("tomb2", "tool", 60000);
        st.fail("tomb2", nt.token);
        TLToolIdempotencyStore.BeginResult nt2 = st.begin("tomb2", "tool", 60000);
        check("19 新执行开始后旧代次迟到 complete 被拒绝",
                !st.complete("tomb2", nt.token, null, "stale")
                        && nt2.status == TLToolIdempotencyStore.BeginStatus.NEW
                        && st.begin("tomb2", "tool", 60000).status
                        == TLToolIdempotencyStore.BeginStatus.IN_PROGRESS);

        // 重复 fail 同 token 幂等；已 DONE 不能 fail
        check("20 重复 fail 同 token 幂等返回 true",
                st.fail("tomb2", nt2.token) && st.fail("tomb2", nt2.token));
        check("21 已 DONE 的条目 fail 返回 false（不删结果）",
                !st.fail("late", lt.token));

        // 过期墓碑：迟到 complete 不再恢复
        TLToolIdempotencyStore.BeginResult ex = st.begin("tombExp", "tool", 1000);
        st.fail("tombExp", ex.token);
        t.rows.get(sha256Hex("tombExp")).put("expire_at", System.currentTimeMillis() - 10);
        check("22 过期墓碑的迟到 complete 被拒绝",
                !st.complete("tombExp", ex.token, null, "x"));
    }

    // ======================== 3. TTL 与 size ========================

    static void testTtlExpiryAndSize() {
        FakeSqlTable t = new FakeSqlTable();
        TLDatabaseIdempotencyStore st = newStore(t, 2000);

        TLToolIdempotencyStore.BeginResult d1 = st.begin("doneExp", "tool", 60000);
        st.complete("doneExp", d1.token, null, "v1");
        t.rows.get(sha256Hex("doneExp")).put("expire_at", System.currentTimeMillis() - 10);
        TLToolIdempotencyStore.BeginResult d2 = st.begin("doneExp", "tool", 60000);
        check("23 DONE 过期后 begin=NEW（不重放旧结果）",
                d2.status == TLToolIdempotencyStore.BeginStatus.NEW
                        && !d1.token.equals(d2.token));

        // size()：只计非墓碑且未过期的活动条目
        FakeSqlTable t2 = new FakeSqlTable();
        TLDatabaseIdempotencyStore st2 = newStore(t2, 2000);
        st2.begin("s1", "tool", 60000);
        TLToolIdempotencyStore.BeginResult sb = st2.begin("s2", "tool", 60000);
        st2.complete("s2", sb.token, null, "v");
        TLToolIdempotencyStore.BeginResult sc = st2.begin("s3", "tool", 60000);
        st2.fail("s3", sc.token);
        TLToolIdempotencyStore.BeginResult sd = st2.begin("s4", "tool", 60000);
        st2.complete("s4", sd.token, null, "v");
        t2.rows.get(sha256Hex("s4")).put("expire_at", System.currentTimeMillis() - 10);
        check("24 size() 只计非墓碑且未过期的活动条目", st2.size() == 2);

        // P3-12：TTL 清理（purge）不得删除超 TTL 的 RUNNING 行（与「TTL 不淘汰 RUNNING」契约一致）
        FakeSqlTable t3 = new FakeSqlTable();
        TLDatabaseIdempotencyStore st3 = newStore(t3, 2000);
        TLToolIdempotencyStore.BeginResult run = st3.begin("longRun", "tool", 60000);
        TLToolIdempotencyStore.BeginResult done = st3.begin("oldDone", "tool", 60000);
        st3.complete("oldDone", done.token, null, "v");
        long past = System.currentTimeMillis() - 10000;
        t3.rows.get(sha256Hex("longRun")).put("expire_at", past);
        t3.rows.get(sha256Hex("oldDone")).put("expire_at", past);
        // 新 store 实例首次 begin 触发 maybePurge
        TLDatabaseIdempotencyStore st3b = newStore(t3, 2000);
        st3b.begin("trigger", "tool", 60000);
        check("P3-12 TTL purge 删除过期 DONE 行", !t3.rows.containsKey(sha256Hex("oldDone")));
        check("P3-12 TTL purge 保留过期 RUNNING 行（不丢在跑任务占位）",
                t3.rows.containsKey(sha256Hex("longRun"))
                        && "RUNNING".equals(String.valueOf(t3.rows.get(sha256Hex("longRun")).get("status"))));
    }

    // ======================== 4. 上限淘汰（不淘汰 RUNNING） ========================

    static void testEvictionSkipsRunning() {
        FakeSqlTable t = new FakeSqlTable();
        TLDatabaseIdempotencyStore st = newStore(t, 3);

        TLToolIdempotencyStore.BeginResult run = st.begin("run", "tool", 3600000);
        t.rows.get(sha256Hex("run")).put("updated_at", 500L);

        TLToolIdempotencyStore.BeginResult d1 = st.begin("done1", "tool", 3600000);
        st.complete("done1", d1.token, null, "v1");
        t.rows.get(sha256Hex("done1")).put("updated_at", 1000L);

        TLToolIdempotencyStore.BeginResult d2 = st.begin("done2", "tool", 3600000);
        st.complete("done2", d2.token, null, "v2");
        t.rows.get(sha256Hex("done2")).put("updated_at", 2000L);

        // 第 4 条插入 → count=4 > max=3 → 淘汰最旧的 DONE（done1）
        st.begin("done3", "tool", 3600000);
        check("25 超上限淘汰最旧 DONE 条目", !t.rows.containsKey(sha256Hex("done1")));
        check("26 RUNNING 占位不被淘汰",
                st.begin("run", "tool", 3600000).status == TLToolIdempotencyStore.BeginStatus.IN_PROGRESS);
        check("27 未淘汰的 DONE 仍可重放",
                st.begin("done2", "tool", 3600000).status == TLToolIdempotencyStore.BeginStatus.REPLAY);
        check("28 被淘汰的 DONE 重试按 NEW 执行",
                st.begin("done1", "tool", 3600000).status == TLToolIdempotencyStore.BeginStatus.NEW);
    }

    // ======================== 5. DB 故障 fail-open ========================

    static void testDbErrorFailOpen() {
        FakeSqlTable t = new FakeSqlTable();
        TLDatabaseIdempotencyStore st = newStore(t, 2000);

        t.failQueries = true;
        TLToolIdempotencyStore.BeginResult b = st.begin("e", "tool", 60000);
        check("29 DB 查询失败时 begin fail-open 返回 NEW（不抛异常、不阻断工具）",
                b.status == TLToolIdempotencyStore.BeginStatus.NEW && b.token != null);
        check("30 fail-open 后 complete/fail 不生效返回 false",
                !st.complete("e", b.token, null, "x") && !st.fail("e", b.token));
        check("31 DB 失败时 size() 返回 0 不抛异常", st.size() == 0);

        t.failQueries = false;
        t.failWrites = true;
        TLToolIdempotencyStore.BeginResult w = st.begin("wfail", "tool", 60000);
        check("32 写失败（INSERT 失败）时 begin fail-open 返回 NEW",
                w.status == TLToolIdempotencyStore.BeginStatus.NEW && w.token != null);
        check("33 写失败时 complete 返回 false",
                !st.complete("wfail", w.token, null, "x"));
    }

    // ======================== 6. 执行器集成：跨实例（模拟重启）持久化 ========================

    static void testPersistenceAcrossExecutors() throws Exception {
        FakeSqlTable t = new FakeSqlTable();
        ToolPolicySpec writePolicy = ToolPolicySpec.of(ToolPolicySpec.RISK_WRITE, List.of("path"), null);

        // 重启前：执行器 A 执行写类工具并完成
        CountingSkill skill = new CountingSkill();
        TestExecutor exA = newTestExecutor(t);
        exA.boot(dbParams());
        Res a1 = runViaExecuteTools(exA, skill, writePolicy, "my_writer",
                args("path", "p.txt", "content", "v"), "wf:dbp:n1", "1:0");
        check("34 DB 存储下首次执行正常", !a1.failed && a1.output.equals("ok#1")
                && skill.calls.get() == 1);
        check("35 执行成功后 DB 行落为 DONE",
                t.rows.size() == 1 && "DONE".equals(String.valueOf(
                        t.rows.values().iterator().next().get("status"))));

        // 重启后：全新执行器实例 + 全新存储实例（内存实现做不到），共享同一 DB 表 → 重放
        TestExecutor exB = newTestExecutor(t);
        exB.boot(dbParams());
        Res b1 = runViaExecuteTools(exB, skill, writePolicy, "my_writer",
                args("path", "p.txt", "content", "v"), "wf:dbp:n1", "1:0");
        check("36 新执行器实例（模拟进程重启）从 DB 重放，不重复执行",
                !b1.failed && b1.output.equals("ok#1") && skill.calls.get() == 1);

        // 结构化结果（files）经 DB JSON 往返保留
        CountingSkill skillFiles = new CountingSkill();
        skillFiles.turnFiles = List.of("out/a.txt");
        TestExecutor exC = newTestExecutor(t);
        exC.boot(dbParams());
        Res c1 = runViaExecuteTools(exC, skillFiles, writePolicy, "my_writer",
                args("path", "f1.txt"), "wf:dbp:n2", "1:0");
        TestExecutor exD = newTestExecutor(t);
        exD.boot(dbParams());
        Res d1 = runViaExecuteTools(exD, skillFiles, writePolicy, "my_writer",
                args("path", "f1.txt"), "wf:dbp:n2", "1:0");
        check("37 DB 重放保留结构化结果（files 经 JSON 往返）",
                skillFiles.calls.get() == 1 && d1.files != null
                        && d1.files.equals(c1.files) && d1.output.equals(c1.output));

        // 失败不缓存：失败墓碑后新执行器重试成功，再之后重放
        CountingSkill failing = new CountingSkill();
        failing.failFirst = true;
        TestExecutor exE = newTestExecutor(t);
        exE.boot(dbParams());
        Map<String, Object> fa = args("path", "fail.txt", "content", "v");
        Res f1 = runViaExecuteTools(exE, failing, writePolicy, "my_writer", fa, "wf:dbp:n3", "1:0");
        TestExecutor exF = newTestExecutor(t);
        exF.boot(dbParams());
        Res f2 = runViaExecuteTools(exF, failing, writePolicy, "my_writer", fa, "wf:dbp:n3", "1:0");
        Res f3 = runViaExecuteTools(exF, failing, writePolicy, "my_writer", fa, "wf:dbp:n3", "1:0");
        check("38 失败墓碑允许新执行器重试成功，之后重放缓存结果",
                f1.failed && !f2.failed && failing.calls.get() == 2
                        && f2.output.equals("ok#2") && f3.output.equals(f2.output));
    }

    // ======================== 7. 参数接线 / DB 不可用回落 ========================

    static void testExecutorWiring() throws Exception {
        // 7a. 默认 memory
        TestExecutor exMem = new TestExecutor();
        exMem.boot(params("idempotencyEnabled", "true"));
        check("39 未配置 idempotencyStore 默认内存实现",
                getStore(exMem) instanceof TLMemoryIdempotencyStore);

        // 7b. db 模式 + 假 database 模块 → 装配 DB 存储并请求约定表名
        FakeSqlTable t = new FakeSqlTable();
        TestExecutor exDb = new TestExecutor();
        exDb.dbTable = t;
        exDb.boot(dbParams());
        Object store = getStore(exDb);
        check("40 idempotencyStore=db 装配 TLDatabaseIdempotencyStore",
                store instanceof TLDatabaseIdempotencyStore);
        check("41 默认表名 aiToolIdempotency 经数据库模块获取",
                exDb.tableRequests.contains("aiToolIdempotency"));

        // 7c. 自定义表名
        TestExecutor exCustom = new TestExecutor();
        exCustom.dbTable = new FakeSqlTable();
        exCustom.boot(params("idempotencyEnabled", "true", "idempotencyStore", "db",
                "idempotencyTable", "ai_idem_custom"));
        check("42 idempotencyTable 可自定义",
                getStore(exCustom) instanceof TLDatabaseIdempotencyStore
                        && exCustom.tableRequests.contains("ai_idem_custom"));

        // 7d. database 模块未启动 → 回落内存 + WARN
        TestExecutor exNoDb = new TestExecutor();
        exNoDb.hasDatabase = false;
        exNoDb.boot(dbParams());
        check("43 database 模块未启动时回落内存实现",
                getStore(exNoDb) instanceof TLMemoryIdempotencyStore);
        check("44 回落时 WARN 留痕", exNoDb.hasWarn("database 模块未启动"));

        // 7e. 表未在 database_config.xml 声明 → 回落内存 + WARN
        TestExecutor exNoTable = new TestExecutor();
        exNoTable.tableConfigured = false;
        exNoTable.boot(dbParams());
        check("45 表未声明时回落内存实现",
                getStore(exNoTable) instanceof TLMemoryIdempotencyStore);
        check("46 表未声明时 WARN 留痕", exNoTable.hasWarn("未在 database_config.xml 声明"));

        // 7f. 非法 idempotencyStore 值 → 保持内存 + WARN
        TestExecutor exBad = new TestExecutor();
        exBad.boot(params("idempotencyEnabled", "true", "idempotencyStore", "bogus"));
        check("47 非法 idempotencyStore 值保持 memory 并 WARN",
                getStore(exBad) instanceof TLMemoryIdempotencyStore
                        && exBad.hasWarn("invalid idempotencyStore"));

        // 7g. db 模式端到端：执行器走 DB 表（第二次重放）
        FakeSqlTable t2 = new FakeSqlTable();
        TestExecutor exE2E = new TestExecutor();
        exE2E.dbTable = t2;
        exE2E.boot(dbParams());
        CountingSkill skill = new CountingSkill();
        ToolPolicySpec writePolicy = ToolPolicySpec.of(ToolPolicySpec.RISK_WRITE, List.of("path"), null);
        Res r1 = runViaExecuteTools(exE2E, skill, writePolicy, "my_writer",
                args("path", "w.txt"), "wf:wire:n1", "1:0");
        Res r2 = runViaExecuteTools(exE2E, skill, writePolicy, "my_writer",
                args("path", "w.txt"), "wf:wire:n1", "1:0");
        check("48 接线后端到端：首次执行、第二次重放且 DB 有记录",
                !r1.failed && r2.output.equals(r1.output) && skill.calls.get() == 1
                        && t2.rows.size() == 1);
    }

    // ======================== 假表（按 JDBC 位置绑定语义模拟 SQL） ========================

    static final class FakeSqlTable extends TLTable {
        final List<TLMsg> received = new ArrayList<>();
        final Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
        volatile boolean failQueries = false;
        volatile boolean failWrites = false;

        FakeSqlTable() {
            super("fakeIdemTable");
        }

        @Override
        public TLMsg putMsg(IObject toWho, TLMsg msg) {
            return handle(msg);
        }

        @Override
        public TLMsg getMsg(Object fromWho, TLMsg msg) {
            return handle(msg);
        }

        TLMsg handle(TLMsg msg) {
            received.add(msg);
            String action = msg.getAction();
            String sql = msg.getStringParam(DB_P_SQL, "");
            List<Object> vals = valuesOf(msg);
            try {
                if (DB_QUERY.equals(action)) {
                    if (failQueries) return new TLMsg().setParam(RESULT, false);
                    return handleQuery(sql, vals);
                }
                if (DB_INSERT.equals(action)) {
                    if (failWrites)
                        return new TLMsg().setParam(RESULT, false).setParam(DB_R_RESULT, 0);
                    return handleInsert(sql, vals);
                }
                if (DB_UPDATE.equals(action)) {
                    if (failWrites) return new TLMsg().setParam(RESULT, false);
                    return handleUpdate(sql, vals);
                }
                if (DB_DELETE.equals(action)) {
                    if (failWrites) return new TLMsg().setParam(RESULT, false);
                    return handleDelete(sql, vals);
                }
            } catch (RuntimeException e) {
                return new TLMsg().setParam(RESULT, false).setParam("error", "fake sql error: " + e);
            }
            return new TLMsg().setParam(RESULT, true);
        }

        private TLMsg handleQuery(String sql, List<Object> vals) {
            if (sql.startsWith("select count(*)")) {
                long cnt = 0;
                if (sql.contains(" where ")) {
                    // select count(*) as cnt from [table] where status<>? and expire_at>=?
                    String st = String.valueOf(vals.get(0));
                    long now = ((Number) vals.get(1)).longValue();
                    for (Map<String, Object> r : rows.values()) {
                        if (!st.equals(String.valueOf(r.get("status")))
                                && ((Number) r.get("expire_at")).longValue() >= now) cnt++;
                    }
                } else {
                    cnt = rows.size();
                }
                return queryResult(listOf(row("cnt", cnt)));
            }
            if (sql.startsWith("select key_hash from [table] where status=?")) {
                String st = String.valueOf(vals.get(0));
                int lim = parseLimit(sql);
                List<Map<String, Object>> cand = new ArrayList<>();
                for (Map<String, Object> r : rows.values())
                    if (st.equals(String.valueOf(r.get("status")))) cand.add(r);
                cand.sort(Comparator
                        .comparingLong((Map<String, Object> r) -> toLong(r.get("updated_at")))
                        .thenComparing(r -> String.valueOf(r.get("key_hash"))));
                List<Map<String, Object>> out = new ArrayList<>();
                for (int i = 0; i < cand.size() && i < lim; i++)
                    out.add(row("key_hash", cand.get(i).get("key_hash")));
                return queryResult(out);
            }
            if (sql.startsWith("select status,token,ttl_ms,expire_at,output,payload from [table] where key_hash=?")) {
                Object kh = vals.get(0);
                Map<String, Object> r = rows.get(String.valueOf(kh));
                if (r == null) return queryResult(new ArrayList<>());
                Map<String, Object> copy = new LinkedHashMap<>();
                for (String c : new String[]{"key_hash", "status", "token", "ttl_ms",
                        "expire_at", "output", "payload", "updated_at", "tool_name"})
                    copy.put(c, r.get(c));
                return queryResult(listOf(copy));
            }
            return new TLMsg().setParam(RESULT, false).setParam("error", "unsupported query: " + sql);
        }

        private TLMsg handleInsert(String sql, List<Object> vals) {
            int lp = sql.indexOf('(');
            int rp = sql.indexOf(')');
            if (lp < 0 || rp < 0) return new TLMsg().setParam(RESULT, false);
            String[] cols = sql.substring(lp + 1, rp).split(",");
            if (cols.length != vals.size()) {
                throw new IllegalStateException("insert placeholder/param count mismatch: " + cols.length
                        + " vs " + vals.size() + " sql=" + sql);
            }
            Map<String, Object> r = new LinkedHashMap<>();
            for (int i = 0; i < cols.length; i++) r.put(cols[i].trim(), vals.get(i));
            String kh = String.valueOf(r.get("key_hash"));
            if (rows.containsKey(kh)) {
                // 主键冲突（并发插入的输家）
                return new TLMsg().setParam(RESULT, false).setParam(DB_R_RESULT, 0);
            }
            rows.put(kh, r);
            return new TLMsg().setParam(RESULT, true).setParam(DB_R_RESULT, 1);
        }

        private TLMsg handleUpdate(String sql, List<Object> vals) {
            int setIdx = sql.indexOf(" set ");
            int whereIdx = sql.indexOf(" where ");
            if (setIdx < 0 || whereIdx < 0 || whereIdx < setIdx)
                return new TLMsg().setParam(RESULT, false).setParam("error", "bad update: " + sql);
            String setPart = sql.substring(setIdx + 5, whereIdx);
            String wherePart = sql.substring(whereIdx + 7);
            List<String> setCols = new ArrayList<>();
            for (String a : setPart.split(",")) {
                int eq = a.indexOf('=');
                if (eq <= 0 || !"?".equals(a.substring(eq + 1).trim()))
                    throw new IllegalStateException("bad set clause: " + sql);
                setCols.add(a.substring(0, eq).trim());
            }
            int vi = 0;
            Map<String, Object> setValues = new LinkedHashMap<>();
            for (String c : setCols) {
                if (vi >= vals.size()) throw new IllegalStateException("update params short: " + sql);
                setValues.put(c, vals.get(vi++));
            }
            List<String[]> condCols = new ArrayList<>();
            List<Object> condVals = new ArrayList<>();
            for (String c : wherePart.split(" and ")) {
                c = c.trim();
                int eq = c.indexOf('=');
                if (eq <= 0) throw new IllegalStateException("bad where clause: " + sql);
                String col = c.substring(0, eq).trim();
                String rhs = c.substring(eq + 1).trim();
                if ("?".equals(rhs)) {
                    if (vi >= vals.size()) throw new IllegalStateException("update params short: " + sql);
                    condCols.add(new String[]{col, "?"});
                    condVals.add(vals.get(vi++));
                } else if (rhs.startsWith("'") && rhs.endsWith("'")) {
                    condCols.add(new String[]{col, "LIT"});
                    condVals.add(rhs.substring(1, rhs.length() - 1));
                } else {
                    condCols.add(new String[]{col, "LIT"});
                    condVals.add(rhs);
                }
            }
            if (vi != vals.size()) {
                throw new IllegalStateException("update placeholder/param count mismatch: " + vi
                        + " vs " + vals.size() + " sql=" + sql);
            }
            int affected = 0;
            for (Map<String, Object> r : rows.values()) {
                boolean match = true;
                for (int i = 0; i < condCols.size(); i++) {
                    Object rv = r.get(condCols.get(i)[0]);
                    if (!looseEq(condVals.get(i), rv)) { match = false; break; }
                }
                if (match) {
                    r.putAll(setValues);
                    affected = 1;
                    break; // 所有 UPDATE 都按主键定位单行
                }
            }
            return new TLMsg().setParam(RESULT, true).setParam(DB_R_RESULT, affected);
        }

        private TLMsg handleDelete(String sql, List<Object> vals) {
            if (sql.contains("where expire_at < ?")) {
                long now = ((Number) vals.get(0)).longValue();
                boolean skipRunning = sql.contains("status<>'RUNNING'");
                List<String> del = new ArrayList<>();
                for (Map.Entry<String, Map<String, Object>> e : rows.entrySet()) {
                    if (skipRunning && "RUNNING".equals(String.valueOf(e.getValue().get("status"))))
                        continue;
                    if (toLong(e.getValue().get("expire_at")) < now) del.add(e.getKey());
                }
                for (String k : del) rows.remove(k);
                return new TLMsg().setParam(RESULT, true).setParam(DB_R_RESULT, del.size());
            }
            if (sql.contains("where key_hash=? and status='DONE'")) {
                String kh = String.valueOf(vals.get(0));
                Map<String, Object> r = rows.get(kh);
                if (r != null && "DONE".equals(String.valueOf(r.get("status")))) {
                    rows.remove(kh);
                    return new TLMsg().setParam(RESULT, true).setParam(DB_R_RESULT, 1);
                }
                return new TLMsg().setParam(RESULT, true).setParam(DB_R_RESULT, 0);
            }
            return new TLMsg().setParam(RESULT, true).setParam(DB_R_RESULT, 0);
        }

        private static int parseLimit(String sql) {
            int i = sql.lastIndexOf(" limit ");
            if (i < 0) return Integer.MAX_VALUE;
            return Integer.parseInt(sql.substring(i + 7).trim());
        }
    }

    // ======================== 执行器测试替身 ========================

    static class CountingSkill extends TLBaseModule {
        final AtomicInteger calls = new AtomicInteger();
        volatile boolean failFirst = false;
        volatile List<String> turnFiles = null;

        CountingSkill() { super("idemDbStubSkill"); }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }

        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            int n = calls.incrementAndGet();
            if (failFirst && n == 1)
                return createMsg().setParam(RESULT, false).setParam(AI_P_SKILLOUTPUT, "first failed");
            TLMsg r = createMsg().setParam(RESULT, true).setParam(AI_P_SKILLOUTPUT, "ok#" + n);
            if (turnFiles != null) r.setParam(AI_P_TURN_FILES, turnFiles);
            return r;
        }
    }

    /** 测试执行器：假 database 模块（getExistintModule/putMsg 拦截）+ _toolExecInternal 路由 */
    static class TestExecutor extends TLToolExecutor {
        final List<String> logs = new ArrayList<>();
        final List<String> tableRequests = new ArrayList<>();
        FakeSqlTable dbTable;
        boolean hasDatabase = true;
        boolean tableConfigured = true;

        TestExecutor() { super("idemDbExec"); }

        void boot(Map<String, String> p) {
            params = new HashMap<>(p);
            setModuleParams();
        }

        boolean hasWarn(String fragment) {
            for (String l : logs)
                if (l.contains("WARN") && l.contains(fragment)) return true;
            return false;
        }

        @Override public void putLog(String content, LogLevel logLevel) { logs.add(logLevel + ":" + content); }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { logs.add(logLevel + ":" + content); }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { logs.add(logLevel + ":" + e); }
        @Override public void putLog(TLMsg msg, LogLevel logLevel, String tag) { logs.add(logLevel + ":" + msg); }

        @Override protected Object getExistintModule(String moduleName) {
            if (DEFAULTDATABASE.equals(moduleName))
                return hasDatabase ? (dbTable == null ? new Object() : dbTable) : null;
            return super.getExistintModule(moduleName);
        }

        @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
            if (DEFAULTDATABASE.equals(moduleName) && hasDatabase && msg != null) {
                if (DB_GETTABLEPARAMS.equals(msg.getAction())) {
                    if (!tableConfigured) return createMsg();
                    return createMsg().setParam("dbtable", "ai_tool_idempotency");
                }
                if (DB_GETTABLE.equals(msg.getAction())) {
                    tableRequests.add(msg.getStringParam(DB_P_TABLENAME, ""));
                    if (tableConfigured && dbTable != null)
                        return createMsg().setParam(INSTANCE, dbTable);
                    return createMsg();
                }
            }
            return super.putMsg(moduleName, msg);
        }

        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            if (msg != null && "_toolExecInternal".equals(msg.getAction())) {
                try {
                    Method m = TLToolExecutor.class.getDeclaredMethod(
                            "doToolExec", Object.class, TLMsg.class);
                    m.setAccessible(true);
                    return (TLMsg) m.invoke(this, fromWho, msg);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
            return super.getMsg(fromWho, msg);
        }
    }

    static TestExecutor newTestExecutor(FakeSqlTable t) throws Exception {
        TestExecutor ex = new TestExecutor();
        ex.dbTable = t;
        return ex;
    }

    static Map<String, String> dbParams() {
        return params("idempotencyEnabled", "true", "idempotencyStore", "db",
                "idempotencyTable", "aiToolIdempotency", "idempotencyTtlMs", "86400000");
    }

    static Map<String, String> params(String... kv) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    static Object getStore(TLToolExecutor ex) throws Exception {
        Method m = TLToolExecutor.class.getDeclaredMethod("getIdempotencyStore");
        m.setAccessible(true);
        return m.invoke(ex);
    }

    static TLDatabaseIdempotencyStore newStore(FakeSqlTable t, int maxEntries) {
        return new TLDatabaseIdempotencyStore(new Caller(), t,
                TLToolExecutor.ToolResult.class, maxEntries);
    }

    static class Caller extends TLBaseModule {
        Caller() { super("idemDbCaller"); }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
    }

    // ======================== 执行器调用 helper（同 ToolIdempotencySelfTest） ========================

    static class Res {
        boolean failed;
        String output = "";
        List<String> files;
    }

    @SuppressWarnings("unchecked")
    static Res runViaExecuteTools(TLToolExecutor ex, CountingSkill skill, ToolPolicySpec policy,
                                  String functionName, Map<String, Object> args,
                                  String idemScope, String idemSeq) throws Exception {
        List<TLToolExecutor.ToolTask> tasks = new ArrayList<>();
        TLToolExecutor.ToolTask t = new TLToolExecutor.ToolTask(
                "call0", skill, SKILL_EXECUTE, new LinkedHashMap<>(args));
        t.functionName = functionName;
        t.policy = policy;
        tasks.add(t);
        TLMsg msg = new TLMsg().setAction(TODOOLEXECUTE)
                .setParam("tasks", tasks)
                .setSystemParam("executionId", "exec-" + System.nanoTime())
                .setSystemParam(AI_P_SESSIONID, "sess1")
                .setSystemParam("userId", "alice")
                .setSystemParam("rootSessionId", "sess1")
                .setSystemParam(AI_P_ROUNDID, "round1");
        if (idemScope != null) msg.setSystemParam(AI_P_IDEMPOTENCY_SCOPE, idemScope);
        if (idemSeq != null) msg.setSystemParam(AI_P_IDEMPOTENCY_SEQ, idemSeq);
        Method exec = TLToolExecutor.class.getDeclaredMethod("executeTools", Object.class, TLMsg.class);
        exec.setAccessible(true);
        TLMsg resp = (TLMsg) exec.invoke(ex, null, msg);
        Object raw = resp != null ? resp.getParam("results") : null;
        List<TLToolExecutor.ToolResult> results =
                raw instanceof List ? (List<TLToolExecutor.ToolResult>) raw : new ArrayList<>();
        Res r = new Res();
        TLToolExecutor.ToolResult tr = results.isEmpty() ? null : results.get(0);
        r.output = tr == null ? "" : (tr.output == null ? "" : tr.output);
        r.files = tr != null ? tr.files : null;
        r.failed = tr != null && ("error".equals(tr.state) || "error".equals(tr.finalStatus));
        return r;
    }

    // ======================== 杂项 helper ========================

    static Map<String, Object> args(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    static List<Object> valuesOf(TLMsg msg) {
        Object p = msg == null ? null : msg.getParam(DB_P_PARAMS);
        List<Object> out = new ArrayList<>();
        if (p instanceof Map) {
            for (Object v : ((Map<?, ?>) p).values()) out.add(v);
        }
        return out;
    }

    static boolean looseEq(Object a, Object b) {
        if (a == null || b == null) return a == b;
        if (a instanceof Number && b instanceof Number)
            return ((Number) a).longValue() == ((Number) b).longValue();
        return String.valueOf(a).equals(String.valueOf(b));
    }

    static long toLong(Object v) {
        if (v instanceof Number) return ((Number) v).longValue();
        if (v == null) return 0L;
        try { return Long.parseLong(String.valueOf(v)); } catch (NumberFormatException e) { return 0L; }
    }

    static Map<String, Object> row(String key, Object val) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(key, val);
        return m;
    }

    static List<Map<String, Object>> listOf(Map<String, Object> row) {
        List<Map<String, Object>> l = new ArrayList<>();
        l.add(row);
        return l;
    }

    static TLMsg queryResult(List<Map<String, Object>> rows) {
        return new TLMsg().setParam(RESULT, true).setParam(DB_R_RESULT, rows);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) passed++; else failed++;
    }
}
