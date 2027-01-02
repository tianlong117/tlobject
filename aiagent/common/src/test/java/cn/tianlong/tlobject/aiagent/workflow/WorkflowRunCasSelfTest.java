package cn.tianlong.tlobject.aiagent.workflow;

import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLParamString;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工作流 run 状态 CAS 自测（2026-12-28，runnable main，无 JUnit）。
 *
 * <p>覆盖 TLWorkflowCheckpointer：casStatus 条件 UPDATE（状态谓词 + version+1 + 影响行数）：
 * ① 状态迁移命中返回 true 且 version 递增；② 并发 resume 抢占仅一方成功（另一方 false）；
 * ③ 终态不可再被 finish 覆盖；④ abort 仅非 RUNNING 可放弃；⑤ 非 RUNNING 不再推进 last_seq；
 * ⑥ 老库缺 version 列时自动 alter 迁移。内存假表模拟 UPDATE 影响行数。
 */
public class WorkflowRunCasSelfTest implements TLParamString {

    static int passed = 0, failed = 0;

    /** 假表：只实现本测试用到的 SQL 模式，DB_R_RESULT 返回影响行数 */
    static class FakeRunsTable implements IObject {
        final Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
        final FakeCheckpointsTable checkpoints;
        boolean versionColumn = true;
        boolean messageColumn = true;
        int alterCount = 0;

        FakeRunsTable(FakeCheckpointsTable cp) { this.checkpoints = cp; }
        @Override public String getName() { return "aiWorkflowRuns"; }
        @Override public TLMsg putMsg(IObject toWho, TLMsg msg) { return null; }

        @Override
        public TLMsg getMsg(Object fromWho, TLMsg msg) {
            String sql = msg.getStringParam(DB_P_SQL, "");
            @SuppressWarnings("unchecked")
            Map<String, Object> p = msg.getMapParam(DB_P_PARAMS, new LinkedHashMap<>());
            if (sql.startsWith("insert into")) {
                Map<String, Object> row = new LinkedHashMap<>(p);
                rows.put(String.valueOf(p.get("thread_id")), row);
                return create(true, 1);
            }
            if (sql.contains("pragma table_info")) {
                List<Map<String, Object>> cols = new ArrayList<>();
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("name", "thread_id");
                cols.add(c);
                if (versionColumn) {
                    Map<String, Object> cv = new LinkedHashMap<>();
                    cv.put("name", "version");
                    cols.add(cv);
                }
                if (messageColumn) {
                    Map<String, Object> cm = new LinkedHashMap<>();
                    cm.put("name", "message");
                    cols.add(cm);
                }
                return new TLMsg().setParam(RESULT, true)
                        .setParam(DB_R_RESULT, cols);
            }
            if (sql.startsWith("select version from")) {
                return versionColumn ? create(true, 1) : new TLMsg().setParam(RESULT, false);
            }
            if (sql.startsWith("select * from")) {
                Map<String, Object> r = rows.get(String.valueOf(p.get("thread_id")));
                List<Map<String, Object>> list = new ArrayList<>();
                if (r != null) list.add(new LinkedHashMap<>(r));
                return new TLMsg().setParam(RESULT, true).setParam(DB_R_RESULT, list);
            }
            if (sql.startsWith("alter table")) {
                alterCount++;
                if (sql.contains("message")) messageColumn = true;
                else versionColumn = true;
                return create(true, 0);
            }
            if (sql.startsWith("update")) {
                Map<String, Object> r = rows.get(String.valueOf(p.get("thread_id")));
                if (r == null) return create(true, 0);
                if (sql.contains("status in (")) {
                    // 条件：状态属于 fromStatuses（fs0..fsN）
                    boolean match = false;
                    for (Map.Entry<String, Object> e : p.entrySet()) {
                        if (e.getKey().startsWith("fs")
                                && String.valueOf(e.getValue()).equals(String.valueOf(r.get("status")))) {
                            match = true;
                        }
                    }
                    if (!match) return create(true, 0);
                    r.put("status", p.get("status"));
                    if (sql.contains("message=?")) r.put("message", p.get("message"));
                    if (versionColumn && sql.contains("version=version+1"))
                        r.put("version", num(r.get("version")) + 1);
                    return create(true, 1);
                }
                if (sql.contains("where thread_id=? and status='RUNNING'")) {
                    if (!"RUNNING".equals(String.valueOf(r.get("status")))) return create(true, 0);
                    r.put("last_seq", p.get("last_seq"));
                    r.put("updated_at", p.get("updated_at"));
                    return create(true, 1);
                }
            }
            return new TLMsg().setParam(RESULT, true);
        }

        static int num(Object o) { return o instanceof Number ? ((Number) o).intValue() : 0; }

        static TLMsg create(boolean ok, int affected) {
            return new TLMsg().setParam(RESULT, ok).setParam(DB_R_RESULT, affected);
        }
    }

    static class FakeCheckpointsTable implements IObject {
        int inserts = 0;
        @Override public String getName() { return "aiWorkflowCheckpoints"; }
        @Override public TLMsg putMsg(IObject toWho, TLMsg msg) { return null; }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            String sql = msg.getStringParam(DB_P_SQL, "");
            if (sql.startsWith("insert into")) inserts++;
            return new TLMsg().setParam(RESULT, true).setParam(DB_R_RESULT, 1);
        }
    }

    static class Caller extends TLBaseModule {
        Caller() { super("casTestCaller"); }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
    }

    public static void main(String[] args) {
        FakeCheckpointsTable cp = new FakeCheckpointsTable();
        FakeRunsTable runs = new FakeRunsTable(cp);
        Caller caller = new Caller();
        TLWorkflowCheckpointer ck = new TLWorkflowCheckpointer(caller, runs, cp);

        // 1) beginRun + CAS 状态迁移 + version 递增
        check("1 beginRun 成功", ck.beginRun("wf1", "poemWorkflow", "u1", "s1", "s1", "r1",
                "{}", "h", "{}", 4, 0).ok);
        check("2 RUNNING 调 abort 被拒（CAS 仅非 RUNNING）", !ck.abort("wf1"));
        check("3 casStatus RUNNING→INTERRUPTED 命中",
                ck.casStatus("wf1", "INTERRUPTED", "paused", "RUNNING"));
        WorkflowCheckpointStore.RunRecord rec = ck.loadRun("wf1");
        check("4 状态=INTERRUPTED 且 version=1",
                "INTERRUPTED".equals(rec.status) && rec.version == 1);

        // 2) 并发 resume 抢占：仅一方成功（模拟两实例先后 CAS 同一观察状态）
        boolean a = ck.casStatus("wf1", "RUNNING", "resume A", "INTERRUPTED");
        boolean b = ck.casStatus("wf1", "RUNNING", "resume B", "INTERRUPTED");
        rec = ck.loadRun("wf1");
        check("5 并发 resume 抢占仅一方成功（CAS 冲突）", a && !b && rec.version == 2
                && "RUNNING".equals(rec.status));

        // 3) finish CAS：仅 RUNNING→终态；终态不可被再覆盖
        check("6 RUNNING→COMPLETED 命中", ck.casStatus("wf1", "COMPLETED", "done", "RUNNING"));
        check("7 终态后 finish（FAILED from RUNNING）不再命中",
                !ck.casStatus("wf1", "FAILED", "late", "RUNNING"));
        check("8 终态保持 COMPLETED", "COMPLETED".equals(ck.loadRun("wf1").status));
        check("8b casStatus message 落库（M-W8）",
                "done".equals(String.valueOf(runs.rows.get("wf1").get("message"))));
        check("9 终态 abort 被拒", !ck.abort("wf1"));

        // 4) abort 从 INTERRUPTED 允许
        ck.beginRun("wf2", "poemWorkflow", "u1", "s1", "s1", "r2", "{}", "h", "{}", 4, 0);
        ck.casStatus("wf2", "INTERRUPTED", "paused", "RUNNING");
        check("10 INTERRUPTED 可 abort", ck.abort("wf2")
                && "ABORTED".equals(ck.loadRun("wf2").status));

        // 5) appendSnapshot：run 非 RUNNING 时拒绝（不再推进 last_seq）
        TLWorkflowSnapshot snap = new TLWorkflowSnapshot();
        snap.reason = "TEST";
        boolean snapOk = ck.appendSnapshot("wf2", snap);
        rec = ck.loadRun("wf2");
        check("11 非 RUNNING 的 run 不再接受快照（返回 false 且不插孤儿快照行）",
                !snapOk && rec.lastSeq == 0 && cp.inserts == 0);

        // 6) 老库缺 version 列：自动 alter 迁移后 CAS 照常工作
        FakeCheckpointsTable cp2 = new FakeCheckpointsTable();
        FakeRunsTable oldRuns = new FakeRunsTable(cp2);
        oldRuns.versionColumn = false;
        TLWorkflowCheckpointer oldCk = new TLWorkflowCheckpointer(caller, oldRuns, cp2);
        oldCk.beginRun("wf3", "poemWorkflow", "u1", "s1", "s1", "r3", "{}", "h", "{}", 4, 0);
        check("12 老库自动 alter 补 version 列并 CAS 成功",
                oldCk.casStatus("wf3", "INTERRUPTED", "p", "RUNNING")
                        && oldRuns.alterCount == 1 && oldRuns.versionColumn);

        // 7) 2026-12-30 审计 P2：表实现不回影响行数（DB_R_RESULT 缺失）时 casStatus 必须 fail-closed，
        //    不能凭 RESULT=true 把 0 行匹配当命中（双实例 resume 都会拿到 true）
        FakeCheckpointsTable cp3 = new FakeCheckpointsTable();
        FakeRunsTable silentRuns = new FakeRunsTable(cp3) {
            @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
                TLMsg r = super.getMsg(fromWho, msg);
                if (DB_UPDATE.equals(msg.getAction()) && r != null) r.removeParam(DB_R_RESULT);
                return r;
            }
        };
        TLWorkflowCheckpointer silentCk = new TLWorkflowCheckpointer(caller, silentRuns, cp3);
        boolean beginOk = silentCk.beginRun("wf4", "poemWorkflow", "u1", "s1", "s1", "r4", "{}", "h", "{}", 4, 0).ok;
        boolean casRes = silentCk.casStatus("wf4", "INTERRUPTED", "p", "RUNNING");
        check("13 表不回影响行数时 casStatus fail-closed（返回 false，不能凭 RESULT=true 当命中）",
                beginOk && !casRes);
        if (!beginOk || casRes)
            System.out.println("    debug: beginOk=" + beginOk + " cas=" + casRes);

        System.out.println("[WorkflowRunCasSelfTest] pass=" + passed + " fail=" + failed);
        if (failed > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) passed++; else failed++;
    }
}
