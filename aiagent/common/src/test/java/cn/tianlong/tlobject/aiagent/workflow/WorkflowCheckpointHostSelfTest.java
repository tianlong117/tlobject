package cn.tianlong.tlobject.aiagent.workflow;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLParamString;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 宿主 TLAgentWorkflow 的 checkpoint 接线自测（runnable main，无 JUnit）。
 *
 * <p>用内置节点（JOIN/CONDITION）驱动端到端，不经 LLM：验证
 * ① 启用 checkpoint 的正常运行写入 run/snapshot 并在结果里带 threadId；
 * ② threadId 重复按终态拒绝；③ resume 的前置校验（不存在/终态/属主不符/图损坏/TTL）；
 * ④ resume 成功路径（快照重建 → 未完成节点重跑 → resumed=true）；
 * ⑤ trace/listRuns/abort 的属主校验与状态更新；⑥ purgeUserData 只响应 runtime 阶段。
 *
 * <p>存储用内存实现（生产实现 TLWorkflowCheckpointer 的协议层已由其 SelfTest 覆盖）。
 */
public class WorkflowCheckpointHostSelfTest implements TLParamString {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        normalRunWritesCheckpoints();
        duplicateThreadIdRejected();
        resumePreconditions();
        resumeRejectsRunningAndWrongWorkflow();
        abortGuards();
        resumeSuccessRerunsRemaining();
        ttlExpireCasMissReportsConflict();
        cycleDetectedRunStatusIsFailed();
        traceListAbortAndAuth();
        purgeHandlesRuntimePhaseOnly();
        sweepSwitchSkipsWhenDisabled();

        System.out.println("\n结果: 通过=" + passed + ", 失败=" + failed);
        if (failed > 0) System.exit(1);
    }

    // ======================== 1. 正常运行 ========================

    private static void normalRunWritesCheckpoints() {
        Harness h = new Harness();
        TLMsg ret = h.wf.doWorkflow(h.runMsg(null, "u1"));
        String tid = ret != null ? ret.getStringParam("threadId", "") : "";
        check("正常运行完成", ret != null && ret.parseBoolean(RESULT, false));
        check("结果带自动生成的 threadId", tid.startsWith("wf_"));
        check("run 行状态 COMPLETED", "COMPLETED".equals(h.store.statusOf(tid)));
        check("写入多份快照（含 WORKFLOW_TERMINAL）", h.store.snapshotCount(tid) >= 3
                && "WORKFLOW_TERMINAL".equals(h.store.lastSnapshot(tid).reason));
        // 2026-12-29：幂等 scope 必须在 input_json 编码前注入（否则 resume/fork 丢失 → 重跑节点无幂等）
        WorkflowCheckpointStore.RunRecord rec = h.store.runs.get(tid);
        check("input_json 持久化 idempotencyScope（=threadId）",
                rec != null && rec.inputJson != null
                        && rec.inputJson.contains("idempotencyScope") && rec.inputJson.contains(tid));
    }

    private static void duplicateThreadIdRejected() {
        Harness h = new Harness();
        TLMsg first = h.wf.doWorkflow(h.runMsg(null, "u1"));
        String tid = first.getStringParam("threadId", "");
        TLMsg again = h.wf.doWorkflow(h.runMsg(tid, "u1"));
        check("已完成的 threadId 复用被拒绝", again != null
                && !again.parseBoolean(RESULT, true)
                && again.getStringParam("error", "").contains("terminal"));
        check("拒绝时不产生第二份 run", h.store.runCount() == 1);
    }

    // ======================== 2. resume 前置校验 ========================

    private static void resumePreconditions() {
        Harness h = new Harness();

        TLMsg missing = h.wf.doWorkflowResume(h.resumeMsg("absent", "u1"));
        check("不存在的 threadId 拒绝", !missing.parseBoolean(RESULT, true)
                && missing.getStringParam("error", "").contains("no checkpoint"));

        // 造一条 u1 的运行
        String tid = h.wf.doWorkflow(h.runMsg(null, "u1")).getStringParam("threadId", "");
        TLMsg wrongUser = h.wf.doWorkflowResume(h.resumeMsg(tid, "u2"));
        check("属主不符拒绝（fail-closed）", !wrongUser.parseBoolean(RESULT, true)
                && wrongUser.getStringParam("error", "").contains("forbidden"));

        TLMsg terminal = h.wf.doWorkflowResume(h.resumeMsg(tid, "u1"));
        check("已完成 run 拒绝 resume", !terminal.parseBoolean(RESULT, true)
                && terminal.getStringParam("error", "").contains("terminal"));

        // 图损坏：篡改 snapshot 与 hash 不一致
        WorkflowCheckpointStore.RunRecord rec = h.store.runs.get(tid);
        rec.status = "INTERRUPTED";
        rec.graphHash = "deadbeef";
        TLMsg corrupt = h.wf.doWorkflowResume(h.resumeMsg(tid, "u1"));
        check("graphHash 不一致拒绝", !corrupt.parseBoolean(RESULT, true)
                && corrupt.getStringParam("error", "").contains("损坏"));

        // TTL 过期
        rec.graphHash = TLWorkflowGraphCodec.hash(h.nodes(), h.edges());
        rec.updatedAt = System.currentTimeMillis() - h.wf.checkpointTtlMs - 1000;
        TLMsg expired = h.wf.doWorkflowResume(h.resumeMsg(tid, "u1"));
        check("暂停超期拒绝并标记 EXPIRED", !expired.parseBoolean(RESULT, true)
                && expired.getStringParam("error", "").contains("过期")
                && "EXPIRED".equals(h.store.statusOf(tid)));
    }

    private static void resumeRejectsRunningAndWrongWorkflow() {
        Harness h = new Harness();
        String tid = h.wf.doWorkflow(h.runMsg(null, "u1")).getStringParam("threadId", "");
        WorkflowCheckpointStore.RunRecord rec = h.store.runs.get(tid);

        // 本进程正在执行：RUNNING 行恢复会并行起第二套引擎 → 拒绝
        rec.status = "RUNNING";
        TLMsg running = h.wf.doWorkflowResume(h.resumeMsg(tid, "u1"));
        check("RUNNING 拒绝恢复", !running.parseBoolean(RESULT, true)
                && running.getStringParam("error", "").contains("running"));

        // 用错误的工作流实例恢复：节点模块/graph 不匹配 → fail-closed
        rec.status = "INTERRUPTED";
        rec.workflowName = "otherWorkflow";
        TLMsg wrong = h.wf.doWorkflowResume(h.resumeMsg(tid, "u1"));
        check("workflowName 不符拒绝", !wrong.parseBoolean(RESULT, true)
                && wrong.getStringParam("error", "").contains("otherWorkflow"));
    }

    private static void abortGuards() {
        Harness h = new Harness();
        String tid = h.wf.doWorkflow(h.runMsg(null, "u1")).getStringParam("threadId", "");
        WorkflowCheckpointStore.RunRecord rec = h.store.runs.get(tid);

        TLMsg completed = h.wf.doWorkflowAbort(h.msgWith("workflowAbort", tid, "u1"));
        check("终态拒绝放弃", !completed.parseBoolean(RESULT, true)
                && completed.getStringParam("error", "").contains("terminal"));

        rec.status = "RUNNING";
        TLMsg running = h.wf.doWorkflowAbort(h.msgWith("workflowAbort", tid, "u1"));
        check("RUNNING 拒绝放弃（不终止执行）", !running.parseBoolean(RESULT, true)
                && running.getStringParam("error", "").contains("running"));

        rec.status = "INTERRUPTED";
        TLMsg ok = h.wf.doWorkflowAbort(h.msgWith("workflowAbort", tid, "u1"));
        check("INTERRUPTED 可放弃", ok.parseBoolean(RESULT, false)
                && "ABORTED".equals(h.store.statusOf(tid)));

        // store.abort 失败必须如实返回 RESULT=false（不伪成功）
        Harness h2 = new Harness();
        String tid2 = h2.wf.doWorkflow(h2.runMsg(null, "u1")).getStringParam("threadId", "");
        h2.store.runs.get(tid2).status = "INTERRUPTED";
        h2.store.abortFail = true;
        TLMsg fail = h2.wf.doWorkflowAbort(h2.msgWith("workflowAbort", tid2, "u1"));
        check("abort 存储失败不伪成功", !fail.parseBoolean(RESULT, true));
    }

    // ======================== 3. resume 成功 ========================

    private static void resumeSuccessRerunsRemaining() {
        Harness h = new Harness();
        TLMsg first = h.wf.doWorkflow(h.runMsg(null, "u1"));
        String tid = first.getStringParam("threadId", "");

        // 把最新快照回退到"只完成 cond、join 在跑"的中间状态（模拟崩溃）
        TLWorkflowSnapshot mid = h.store.lastSnapshot(tid);
        mid.completed.clear();
        mid.completed.add("cond");
        mid.skipped.clear();
        mid.failed.clear();
        mid.runningNodes.clear();
        mid.runningNodes.add("join");
        mid.nodeStatus.put("join", "RUNNING");
        h.store.replaceLatestSnapshot(tid, mid);
        WorkflowCheckpointStore.RunRecord rec = h.store.runs.get(tid);
        rec.status = "INTERRUPTED";
        rec.maxParallel = 5;
        rec.workflowTimeout = 0L;

        TLMsg resumed = h.wf.doWorkflowResume(h.resumeMsg(tid, "u1"));
        check("resume 成功", resumed != null && resumed.parseBoolean(RESULT, false));
        check("结果 resumed=true", Boolean.TRUE.equals(resumed.getParam("resumed")));
        check("uncertainNodes 含 join", resumed.getParam("uncertainNodes") instanceof List
                && ((List<?>) resumed.getParam("uncertainNodes")).contains("join"));
        check("resume 后 run 收尾 COMPLETED", "COMPLETED".equals(h.store.statusOf(tid)));
        check("join 在恢复后完成", "DONE".equals(nodeStatusOf(resumed).get("join")));
    }

    /** 2026-12-31 审计1231-2：TTL 过期分支 CAS 未命中（并发恢复已改状态）时不得谎报"已过期" */
    private static void ttlExpireCasMissReportsConflict() {
        Harness h = new Harness();
        String tid = h.wf.doWorkflow(h.runMsg(null, "u1")).getStringParam("threadId", "");
        WorkflowCheckpointStore.RunRecord rec = h.store.runs.get(tid);
        rec.status = "INTERRUPTED";
        rec.updatedAt = System.currentTimeMillis() - h.wf.checkpointTtlMs - 1000;
        h.store.expireCasConflict = true;
        TLMsg r = h.wf.doWorkflowResume(h.resumeMsg(tid, "u1"));
        check("TTL CAS 未命中回并发冲突（不谎报已过期，状态按并发方 RUNNING）",
                !r.parseBoolean(RESULT, true)
                        && r.getStringParam("error", "").contains("resume conflict")
                        && "RUNNING".equals(h.store.statusOf(tid)));
    }

    /** 2026-12-31 审计1231-2：CYCLE_DETECTED 应映射 FAILED（旧实现按 RESULT=false 兜底成 PARTIAL） */
    private static void cycleDetectedRunStatusIsFailed() {
        Harness h = new Harness();
        Map<String, Map<String, String>> nodes = new LinkedHashMap<>();
        Map<String, String> a = new LinkedHashMap<>();
        a.put("type", "JOIN");
        nodes.put("a", a);
        Map<String, String> b = new LinkedHashMap<>();
        b.put("type", "JOIN");
        nodes.put("b", b);
        List<Map<String, String>> edges = new ArrayList<>();
        Map<String, String> e1 = new LinkedHashMap<>();
        e1.put("from", "a");
        e1.put("to", "b");
        edges.add(e1);
        Map<String, String> e2 = new LinkedHashMap<>();
        e2.put("from", "b");
        e2.put("to", "a");
        edges.add(e2);
        TLMsg msg = h.wf.createMsg().setParam("userMessage", "hi")
                .setParam("nodes", nodes).setParam("edges", edges);
        msg.setSystemParam("userId", "u1");
        TLMsg ret = h.wf.doWorkflow(msg);
        String tid = ret != null ? ret.getStringParam("threadId", "") : "";
        check("环图 CYCLE_DETECTED → run 状态 FAILED（非 PARTIAL）",
                !tid.isEmpty() && "FAILED".equals(h.store.statusOf(tid)));
    }

    // ======================== 4. trace/list/abort ========================

    private static void traceListAbortAndAuth() {
        Harness h = new Harness();
        String tid = h.wf.doWorkflow(h.runMsg(null, "u1")).getStringParam("threadId", "");

        TLMsg trace = h.wf.doWorkflowTrace(h.msgWith("workflowTrace", tid, "u1")
                .setParam("full", false));
        check("trace 返回序列", trace.parseBoolean(RESULT, false)
                && trace.getParam("entries") instanceof List
                && ((List<?>) trace.getParam("entries")).size() >= 3);
        TLMsg traceDenied = h.wf.doWorkflowTrace(h.msgWith("workflowTrace", tid, "u2"));
        check("trace 属主不符拒绝", !traceDenied.parseBoolean(RESULT, true));

        TLMsg list = h.wf.doWorkflowListRuns(h.msgWith("workflowListRuns", null, "u1"));
        check("listRuns 本用户可见", list.parseBoolean(RESULT, false)
                && ((List<?>) list.getParam("runs")).size() == 1);
        TLMsg listEmpty = h.wf.doWorkflowListRuns(h.msgWith("workflowListRuns", null, "u2"));
        check("listRuns 他人不可见", listEmpty.parseBoolean(RESULT, false)
                && ((List<?>) listEmpty.getParam("runs")).isEmpty());

        // 2026-12-31 审计 N3：workflowRunInfo 按 threadId 精确返回目标会话（owner fail-closed）
        WorkflowCheckpointStore.RunRecord rr = h.store.runs.get(tid);
        rr.rootSessionId = "root-n3";
        rr.sessionId = "sid-n3";
        TLMsg info = h.wf.doWorkflowRunInfo(h.msgWith("workflowRunInfo", tid, "u1"));
        check("workflowRunInfo 返回 rootSessionId/sessionId/status",
                info.parseBoolean(RESULT, false)
                        && "root-n3".equals(info.getStringParam("rootSessionId", ""))
                        && "sid-n3".equals(info.getStringParam("sessionId", ""))
                        && "COMPLETED".equals(info.getStringParam("status", "")));
        TLMsg infoDenied = h.wf.doWorkflowRunInfo(h.msgWith("workflowRunInfo", tid, "u2"));
        check("workflowRunInfo 属主不符拒绝", !infoDenied.parseBoolean(RESULT, true));
        TLMsg infoMissing = h.wf.doWorkflowRunInfo(h.msgWith("workflowRunInfo", "no-such-thread", "u1"));
        check("workflowRunInfo 不存在明确失败", !infoMissing.parseBoolean(RESULT, true));

        // 终态不可放弃（新的守卫）：把状态改成中断态再放弃
        h.store.runs.get(tid).status = "INTERRUPTED";
        TLMsg abort = h.wf.doWorkflowAbort(h.msgWith("workflowAbort", tid, "u1"));
        check("abort 成功", abort.parseBoolean(RESULT, false));
        check("run 变 ABORTED", "ABORTED".equals(h.store.statusOf(tid)));
        TLMsg abortDenied = h.wf.doWorkflowAbort(h.msgWith("workflowAbort", tid, "u2"));
        check("abort 属主不符拒绝", !abortDenied.parseBoolean(RESULT, true));
    }

    // ======================== 5. purge ========================

    private static void purgeHandlesRuntimePhaseOnly() {
        Harness h = new Harness();
        h.wf.doWorkflow(h.runMsg(null, "u9"));

        TLMsg tasksPhase = h.wf.purgeUserData(h.msgWith("purgeUserData", null, "u9")
                .setParam("phase", "tasks"));
        check("非 runtime 阶段 skipped", tasksPhase.parseBoolean(RESULT, false)
                && Boolean.TRUE.equals(tasksPhase.getParam("skipped")));

        TLMsg runtime = h.wf.purgeUserData(h.msgWith("purgeUserData", null, "u9")
                .setParam("phase", "runtime"));
        check("runtime 阶段执行清理", runtime.parseBoolean(RESULT, false)
                && h.store.purged.contains("u9"));
    }

    /** 2026-12-29：多实例共享检查点库时 sweepStaleRunsOnStart=false 跳过启动清扫 */
    private static void sweepSwitchSkipsWhenDisabled() {
        try {
            InMemoryStore s1 = new InMemoryStore();
            TestWorkflow wf1 = new TestWorkflow("wf-sweep-off", s1);
            wf1.putModuleParam("sweepStaleRunsOnStart", "false");
            wf1.applyModuleParams();
            java.lang.reflect.Method gcs = TLAgentWorkflow.class.getDeclaredMethod("getCheckpointStore");
            gcs.setAccessible(true);
            gcs.invoke(wf1);
            check("sweepStaleRunsOnStart=false 跳过启动清扫", s1.sweepCalls == 0);

            InMemoryStore s2 = new InMemoryStore();
            TestWorkflow wf2 = new TestWorkflow("wf-sweep-on", s2);
            gcs.invoke(wf2);
            check("默认（true）仍执行启动清扫", s2.sweepCalls == 1);
        } catch (Exception e) {
            check("sweepStaleRunsOnStart 开关用例异常: " + e, false);
        }
    }

    // ======================== 测试宿主与内存存储 ========================

    static final class Harness {
        final InMemoryStore store = new InMemoryStore();
        final TestWorkflow wf;

        Harness() {
            wf = new TestWorkflow("wf-host-selftest", store);
        }

        Map<String, TLWorkflowNode> nodes() {
            Map<String, TLWorkflowNode> nodes = new LinkedHashMap<>();
            TLWorkflowNode cond = new TLWorkflowNode("cond", TLWorkflowNodeType.CONDITION);
            cond.getParams().put("expression", "missing.score > 0");   // null → false
            nodes.put("cond", cond);
            nodes.put("join", new TLWorkflowNode("join", TLWorkflowNodeType.JOIN));
            return nodes;
        }

        List<TLWorkflowEdge> edges() {
            List<TLWorkflowEdge> edges = new ArrayList<>();
            edges.add(new TLWorkflowEdge("cond", "join", "false"));
            return edges;
        }

        TLMsg runMsg(String threadId, String userId) {
            Map<String, Map<String, String>> nodes = new LinkedHashMap<>();
            Map<String, String> cond = new LinkedHashMap<>();
            cond.put("type", "CONDITION");
            cond.put("expression", "missing.score > 0");
            nodes.put("cond", cond);
            Map<String, String> join = new LinkedHashMap<>();
            join.put("type", "JOIN");
            nodes.put("join", join);
            List<Map<String, String>> edges = new ArrayList<>();
            Map<String, String> e = new LinkedHashMap<>();
            e.put("from", "cond");
            e.put("to", "join");
            e.put("condition", "false");
            edges.add(e);

            TLMsg msg = wf.createMsg().setParam("userMessage", "hi")
                    .setParam("nodes", nodes).setParam("edges", edges);
            msg.setSystemParam("userId", userId);
            if (threadId != null) msg.setSystemParam("workflowThreadId", threadId);
            return msg;
        }

        TLMsg resumeMsg(String threadId, String userId) {
            TLMsg msg = wf.createMsg().setSystemParam("userId", userId);
            msg.setSystemParam("workflowThreadId", threadId);
            return msg;
        }

        TLMsg msgWith(String action, String threadId, String userId) {
            TLMsg msg = wf.createMsg().setAction(action).setSystemParam("userId", userId);
            if (threadId != null) msg.setSystemParam("workflowThreadId", threadId);
            return msg;
        }
    }

    static final class TestWorkflow extends TLAgentWorkflow {
        final WorkflowCheckpointStore store;
        final List<String> requestedModules = new ArrayList<>();
        final Map<String, Object> fakeModules = new LinkedHashMap<>();

        TestWorkflow(String name, WorkflowCheckpointStore store) {
            super(name);
            this.store = store;
            this.checkpointEnabled = true;
        }

        @Override
        protected WorkflowCheckpointStore createCheckpointStore() {
            return store;
        }

        @Override
        protected Object getMyModule(String moduleName) {
            requestedModules.add(moduleName);
            Object fake = fakeModules.get(moduleName);
            return fake != null ? fake : super.getMyModule(moduleName);
        }

        void initNodesForTest() {
            initNodeModulesForTest();
            initExprNodeModulesForTest();
        }

        /** 自测：写模块参数并重新解析（模拟 <params> 配置）。 */
        void putModuleParam(String key, String value) {
            if (params == null) params = new java.util.HashMap<>();
            params.put(key, value);
        }

        void applyModuleParams() {
            setModuleParams();
        }

        /** 自测：装入已解析的配置（模拟 setConfig 的解析结果）。 */
        void installConfig(cn.tianlong.tlobject.base.TLModuleConfig cfg) {
            this.mconfig = cfg;
        }
    }

    /** 内存版存储：快照以 JSON 落/读（顺带覆盖编解码链路）。 */
    static final class InMemoryStore implements WorkflowCheckpointStore {
        final Map<String, RunRecord> runs = new LinkedHashMap<>();
        final Map<String, List<String>> payloads = new LinkedHashMap<>();
        final List<String> purged = new ArrayList<>();

        @Override
        public BeginResult beginRun(String threadId, String workflowName, String ownerUserId,
                                    String sessionId, String rootSessionId, String roundId,
                                    String graphSnapshot, String graphHash, String inputJson,
                                    int maxParallel, long workflowTimeout) {
            if (runs.containsKey(threadId)) {
                String st = runs.get(threadId).status;
                if ("RUNNING".equals(st)) return BeginResult.fail("running");
                if ("COMPLETED".equals(st) || "ABORTED".equals(st) || "EXPIRED".equals(st))
                    return BeginResult.fail("terminal");
                return BeginResult.fail("interrupted");
            }
            RunRecord r = new RunRecord();
            r.threadId = threadId;
            r.workflowName = workflowName;
            r.ownerUserId = ownerUserId;
            r.sessionId = sessionId;
            r.rootSessionId = rootSessionId;
            r.roundId = roundId;
            r.graphSnapshot = graphSnapshot;
            r.graphHash = graphHash;
            r.inputJson = inputJson;
            r.status = "RUNNING";
            r.maxParallel = maxParallel;
            r.workflowTimeout = workflowTimeout;
            r.createdAt = r.updatedAt = System.currentTimeMillis();
            runs.put(threadId, r);
            payloads.put(threadId, new ArrayList<>());
            return BeginResult.ok();
        }

        @Override
        public boolean appendSnapshot(String threadId, TLWorkflowSnapshot snapshot) {
            RunRecord r = runs.get(threadId);
            if (r == null) return false;
            snapshot.seq = ++r.lastSeq;
            r.updatedAt = System.currentTimeMillis();
            payloads.get(threadId).add(snapshot.toJson(null));
            return true;
        }

        @Override public void finishRun(String threadId, String status, String message) {
            RunRecord r = runs.get(threadId);
            if (r != null) { r.status = status; r.updatedAt = System.currentTimeMillis(); }
        }

        @Override public boolean casStatus(String threadId, String toStatus, String message,
                                           String... fromStatuses) {
            RunRecord r = runs.get(threadId);
            if (r == null || toStatus == null) return false;
            if (expireCasConflict && "EXPIRED".equals(toStatus)) {
                r.status = "RUNNING";   // 并发方已抢占恢复
                return false;
            }
            if (fromStatuses != null && fromStatuses.length > 0) {
                boolean match = false;
                for (String f : fromStatuses) {
                    if (f != null && f.equals(r.status)) { match = true; break; }
                }
                if (!match) return false;
            }
            r.status = toStatus;
            r.updatedAt = System.currentTimeMillis();
            return true;
        }

        boolean abortFail = false;
        /** 2026-12-31 审计1231-2 测试用：模拟 EXPIRED CAS 与并发恢复冲突（0 行命中，状态已被他方改成 RUNNING） */
        boolean expireCasConflict = false;

        @Override public boolean abort(String threadId) {
            if (abortFail) return false;
            finishRun(threadId, "ABORTED", "");
            return runs.containsKey(threadId);
        }

        @Override public void sweepStaleRuns() { sweepCalls++; }
        int sweepCalls = 0;

        @Override public List<java.util.Map<String, Object>> listRunsForRound(
                String ownerUserId, String roundId, int limit) {
            List<java.util.Map<String, Object>> out = new ArrayList<>();
            for (RunRecord r : runs.values()) {
                if (roundId == null || !roundId.equals(r.roundId)) continue;
                if (ownerUserId != null && !ownerUserId.equals(r.ownerUserId)) continue;
                java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
                m.put("thread_id", r.threadId);
                m.put("workflow_name", r.workflowName);
                m.put("status", r.status);
                m.put("round_id", r.roundId);
                m.put("session_id", r.sessionId);
                out.add(m);
            }
            return out;
        }

        java.util.Collection<String> completedOf(String threadId) {
            TLWorkflowSnapshot s = loadLatestSnapshot(threadId);
            return s == null ? java.util.Collections.emptyList() : s.completed;
        }

        @Override public RunRecord loadRun(String threadId) { return runs.get(threadId); }

        @Override public TLWorkflowSnapshot loadLatestSnapshot(String threadId) {
            List<String> list = payloads.get(threadId);
            if (list == null || list.isEmpty()) return null;
            return TLWorkflowSnapshot.fromJson(list.get(list.size() - 1));
        }

        @Override public TLWorkflowSnapshot loadSnapshotAt(String threadId, int seq) {
            List<String> list = payloads.get(threadId);
            if (list == null || seq <= 0 || seq > list.size()) return null;
            return TLWorkflowSnapshot.fromJson(list.get(seq - 1));
        }

        void replaceLatestSnapshot(String threadId, TLWorkflowSnapshot snap) {
            List<String> list = payloads.get(threadId);
            snap.seq = runs.get(threadId).lastSeq;
            list.set(list.size() - 1, snap.toJson(null));
        }

        @Override public List<Map<String, Object>> trace(String threadId, int from, int to, boolean full) {
            List<Map<String, Object>> out = new ArrayList<>();
            List<String> list = payloads.get(threadId);
            if (list == null) return out;
            for (String p : list) {
                TLWorkflowSnapshot s = TLWorkflowSnapshot.fromJson(p);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("seq", s.seq);
                item.put("reason", s.reason);
                item.put("node_id", s.nodeId);
                if (full) item.put("payload", p);
                out.add(item);
            }
            return out;
        }

        @Override public List<Map<String, Object>> listRuns(String ownerUserId, String status, int limit) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (RunRecord r : runs.values()) {
                if (!String.valueOf(ownerUserId).equals(String.valueOf(r.ownerUserId))) continue;
                if (status != null && !status.isEmpty() && !status.equals(r.status)) continue;
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("thread_id", r.threadId);
                item.put("status", r.status);
                out.add(item);
            }
            return out;
        }

        @Override public void purgeUser(String ownerUserId) {
            purged.add(ownerUserId);
            List<String> gone = new ArrayList<>();
            for (RunRecord r : runs.values()) {
                if (String.valueOf(ownerUserId).equals(String.valueOf(r.ownerUserId))) gone.add(r.threadId);
            }
            for (String tid : gone) { runs.remove(tid); payloads.remove(tid); }
        }

        String statusOf(String threadId) {
            RunRecord r = runs.get(threadId);
            return r == null ? null : r.status;
        }

        int runCount() { return runs.size(); }

        int snapshotCount(String threadId) {
            List<String> l = payloads.get(threadId);
            return l == null ? 0 : l.size();
        }

        TLWorkflowSnapshot lastSnapshot(String threadId) {
            List<String> l = payloads.get(threadId);
            return l == null || l.isEmpty() ? null : TLWorkflowSnapshot.fromJson(l.get(l.size() - 1));
        }
    }

    // ======================== 辅助 ========================

    @SuppressWarnings("unchecked")
    private static Map<String, Object> nodeStatusOf(TLMsg ret) {
        Object v = ret.getParam("nodeStatus");
        return v instanceof Map ? (Map<String, Object>) v : java.util.Collections.emptyMap();
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("  ✓ " + name);
        } else {
            failed++;
            System.out.println("  ✗ " + name);
        }
    }
}
