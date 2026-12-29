package cn.tianlong.tlobject.aiagent.group;

import cn.tianlong.tlobject.aiagent.TLAgentGroup;
import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 组级 checkpoint 的 stop/继续与恢复自测（runnable main，无 JUnit）。
 *
 * <p>用内存 store + 成员桩验证：取消成员触发 INTERRUPTED、已完成后恢复不重跑、
 * resumeStoppedRound 找回同一 run、owner/session fail-closed、未启用 checkpoint 报错。</p>
 */
public class TLGroupStopContinueSelfTest implements TLAiAgentParamString {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        stopCancelsSequential();
        stopBeforeRunStartsMarksInterrupted();
        parentStopBeforeGroupStartMarksInterrupted();
        supervisorCancelledMarksInterrupted();
        runResumeSkipsDoneMember();
        resumeStoppedRoundFindsRun();
        parallelResumeReusesDone();
        ownerMismatchRejected();
        disabledCheckpointRejectsResume();
        resumeRejectsRunningAndTtlScope();

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    // ======================== 用例 ========================

    private static void stopCancelsSequential() {
        TestGroup g = group("g", "sequential");
        g.stubs.put("a", new MemberStub("a",
                new TLMsg().setParam(RESULT, true).setParam(AI_P_CANCELLED, true)
                        .setParam(AI_P_RESPONSE, "⏹ 已中断")));
        g.stubs.put("b", new MemberStub("b", ok("B1")));

        TLMsg r = g.runChat("task");

        check("stop：返回 cancelled", r.parseBoolean(AI_P_CANCELLED, false));
        check("stop：后续成员不执行", g.stubs.get("b").calls == 0);
        GroupCheckpointStore.RunRecord run = g.store.runs.values().iterator().next();
        check("stop：run 落 INTERRUPTED", "INTERRUPTED".equals(run.status));
        TLGroupSnapshot last = g.store.loadLatestSnapshot(run.threadId);
        check("stop：快照含 CANCELLED 成员", last != null
                && TLGroupSnapshot.CANCELLED.equals(last.memberStates.get("a").status));
    }

    private static void stopBeforeRunStartsMarksInterrupted() {
        TestGroup g = group("g", "parallel");
        g.stop("sid");   // 用户"发出后立刻停止"：stopChat 先于组 chat 建立 RunContext

        TLMsg r = g.runChat("task");

        check("stop 早于组启动 → 返回 cancelled", r.parseBoolean(AI_P_CANCELLED, false));
        check("stop 早于组启动 → 一个成员都不派发", g.parallelDispatched.isEmpty());
        GroupCheckpointStore.RunRecord run = g.store.runs.values().iterator().next();
        check("stop 早于组启动 → run INTERRUPTED", "INTERRUPTED".equals(run.status));
    }

    private static void parentStopBeforeGroupStartMarksInterrupted() {
        TestGroup g = group("g", "parallel");
        g.parentCancelled = true;   // 父 Agent 本轮已 stop，但组还没收到自己的 stopChat

        TLMsg r = g.runChat("task");

        check("父 Agent 已 stop → 组返回 cancelled", r.parseBoolean(AI_P_CANCELLED, false));
        check("父 Agent 已 stop → 一个成员都不派发", g.parallelDispatched.isEmpty());
        GroupCheckpointStore.RunRecord run = g.store.runs.values().iterator().next();
        check("父 Agent 已 stop → run INTERRUPTED", "INTERRUPTED".equals(run.status));
    }

    private static void supervisorCancelledMarksInterrupted() {
        TestGroup g = group("g", "parallel");
        MemberStub sup = new MemberStub("sup",
                new TLMsg().setParam(RESULT, true).setParam(AI_P_CANCELLED, true)
                        .setParam(AI_P_RESPONSE, "⏹ 已中断"));
        g.setSupervisor("sup", sup);

        TLMsg r = g.runChat("task");

        check("监理取消 → 组返回 cancelled", r.parseBoolean(AI_P_CANCELLED, false));
        GroupCheckpointStore.RunRecord run = g.store.runs.values().iterator().next();
        check("监理取消 → run INTERRUPTED", "INTERRUPTED".equals(run.status));
        TLGroupSnapshot last = g.store.loadLatestSnapshot(run.threadId);
        check("不保存 aborted 监理输出", last != null
                && last.supervisorTerminalOutput.isEmpty()
                && !"TERMINAL".equals(last.reason));
        check("监理调用带 fileGateSkip 标记", sup.lastFileGateSkip);
    }

    private static void runResumeSkipsDoneMember() {
        TestGroup g = group("g", "sequential");
        g.stubs.put("a", new MemberStub("a", ok("A-new")));
        g.stubs.put("b", new MemberStub("b", ok("B-new")));
        GroupCheckpointStore.RunRecord run = seedRun(g.store, "th-1", "r1", "INTERRUPTED", "sequential");
        seedSnapshot(g.store, "th-1", "task", "sequential",
                spec("a", TLGroupSnapshot.DONE, "A1", 1),
                spec("b", TLGroupSnapshot.RUNNING, "", 1));

        TLMsg r = g.resume("th-1", "u1", "sid");

        check("sequential resume RESULT", r.parseBoolean(RESULT, false));
        check("sequential resume 终答 = b 新输出", "B-new".equals(r.getStringParam(AI_P_RESPONSE, "")));
        check("已完成成员 a 不重跑", g.stubs.get("a").calls == 0);
        check("未完成成员 b 重跑一次", g.stubs.get("b").calls == 1);
        check("b 的输入是 a 的旧输出", "A1".equals(g.stubs.get("b").lastUserMessage));
        check("resume 带 resumed/uncertain", r.parseBoolean("resumed", false)
                && r.getParam("uncertainMembers") instanceof List
                && ((List<?>) r.getParam("uncertainMembers")).contains("b"));
        check("run 完成落 COMPLETED", "COMPLETED".equals(run.status)
                && "B-new".equals(run.finalOutput));
    }

    private static void resumeStoppedRoundFindsRun() {
        TestGroup g = group("g", "sequential");
        g.stubs.put("a", new MemberStub("a", ok("A-new")));
        g.stubs.put("b", new MemberStub("b", ok("B-cont")));
        seedRun(g.store, "th-2", "r-stop", "INTERRUPTED", "sequential");
        seedSnapshot(g.store, "th-2", "task", "sequential",
                spec("a", TLGroupSnapshot.DONE, "A1", 1),
                spec("b", TLGroupSnapshot.RUNNING, "", 1));

        Map<String, Object> args = new LinkedHashMap<>();
        args.put("task", "继续");
        args.put("resumeStoppedRound", "r-stop");
        TLMsg r = g.runTool(args);

        check("resumeStoppedRound 找到 run 并完成",
                "B-cont".equals(r.getStringParam(AI_P_SKILLOUTPUT, "")));
        check("resumeStoppedRound 不重跑已完成成员", g.stubs.get("a").calls == 0);
        check("resumeStoppedRound 重跑未完成成员", g.stubs.get("b").calls == 1);
        check("run 终态 COMPLETED", "COMPLETED".equals(g.store.runs.get("th-2").status));
    }

    private static void parallelResumeReusesDone() {
        TestGroup g = group("g", "parallel");
        g.parallelResults.put("b", ok("B-par"));
        GroupCheckpointStore.RunRecord run = seedRun(g.store, "th-3", "r3", "INTERRUPTED", "parallel");
        seedSnapshot(g.store, "th-3", "task", "parallel",
                spec("a", TLGroupSnapshot.DONE, "A1", 1),
                spec("b", TLGroupSnapshot.RUNNING, "", 1));

        TLMsg r = g.resume("th-3", "u1", "sid");

        String out = r.getStringParam(AI_P_RESPONSE, "");
        check("parallel resume RESULT", r.parseBoolean(RESULT, false));
        check("parallel resume 复用 a、补跑 b", out.contains("A1") && out.contains("B-par"));
        check("parallel resume 只派发 b", g.parallelDispatched.equals(List.of("b")));
        check("parallel run 完成", "COMPLETED".equals(run.status));
    }

    private static void ownerMismatchRejected() {
        TestGroup g = group("g", "sequential");
        g.stubs.put("b", new MemberStub("b", ok("B")));
        seedRun(g.store, "th-4", "r4", "INTERRUPTED", "sequential");
        seedSnapshot(g.store, "th-4", "task", "sequential",
                spec("a", TLGroupSnapshot.DONE, "A1", 1),
                spec("b", TLGroupSnapshot.RUNNING, "", 1));

        TLMsg r = g.resume("th-4", "u2", "sid");

        check("owner 不符拒绝", !r.parseBoolean(RESULT, true)
                && "forbidden".equals(r.getStringParam("errorCode", "")));
        check("owner 不符不执行成员", g.stubs.get("b").calls == 0);
    }

    private static void disabledCheckpointRejectsResume() {
        TestGroup g = group("g", "sequential");
        g.configure(new String[]{"a", "b"}, "sequential", false);
        g.stubs.put("b", new MemberStub("b", ok("B")));

        Map<String, Object> args = new LinkedHashMap<>();
        args.put("task", "继续");
        args.put("resumeStoppedRound", "r5");
        TLMsg r = g.runTool(args);

        check("未启用 checkpoint 明确报错", !r.parseBoolean(RESULT, true)
                && "group_checkpoint_unavailable".equals(r.getStringParam("errorCode", "")));
    }

    /** 2026-12-29 高优审计 H3：组恢复对 RUNNING 无条件拒绝（不得自迁移 CAS 二次抢占）；TTL 仅对 INTERRUPTED 生效 */
    private static void resumeRejectsRunningAndTtlScope() {
        TestGroup g = group("g", "sequential");
        GroupCheckpointStore.RunRecord run = seedRun(g.store, "th-run", "r1", "RUNNING", "sequential");
        seedSnapshot(g.store, "th-run", "task", "sequential",
                spec("a", TLGroupSnapshot.RUNNING, "", 1),
                spec("b", TLGroupSnapshot.RUNNING, "", 1));
        TLMsg r = g.resume("th-run", "u1", "sid");
        check("H3 RUNNING 恢复无条件拒绝（跨实例不二次抢占）",
                !r.parseBoolean(RESULT, true)
                        && "group_run_running".equals(r.getStringParam("errorCode", ""))
                        && "RUNNING".equals(run.status));
        // updatedAt 很旧（长节点低频快照）：RUNNING 也不得被 TTL 置 EXPIRED
        run.updatedAt = System.currentTimeMillis() - 10L * 86_400_000L;
        TLMsg r2 = g.resume("th-run", "u1", "sid");
        check("H3 RUNNING 超 TTL 仍不被置 EXPIRED（TTL 仅对 INTERRUPTED 生效）",
                !r2.parseBoolean(RESULT, true)
                        && "group_run_running".equals(r2.getStringParam("errorCode", ""))
                        && "RUNNING".equals(run.status));

        TestGroup g2 = group("g", "sequential");
        g2.setTtl(1000);
        GroupCheckpointStore.RunRecord run2 = seedRun(g2.store, "th-ttl", "r1", "INTERRUPTED", "sequential");
        run2.updatedAt = System.currentTimeMillis() - 5000;
        seedSnapshot(g2.store, "th-ttl", "task", "sequential",
                spec("a", TLGroupSnapshot.DONE, "A1", 1),
                spec("b", TLGroupSnapshot.RUNNING, "", 1));
        TLMsg r3 = g2.resume("th-ttl", "u1", "sid");
        check("H3 INTERRUPTED 超 TTL 标记 EXPIRED",
                !r3.parseBoolean(RESULT, true)
                        && "group_run_expired".equals(r3.getStringParam("errorCode", ""))
                        && "EXPIRED".equals(run2.status));
    }

    // ======================== 测试替身 ========================

    static final class TestGroup extends TLAgentGroup {
        final MemStore store = new MemStore();
        final Map<String, MemberStub> stubs = new LinkedHashMap<>();
        final Map<String, TLMsg> parallelResults = new LinkedHashMap<>();
        final List<String> parallelDispatched = new ArrayList<>();
        boolean parentCancelled;

        @Override protected boolean callerCancelled(String callerAgent, String baseSession) {
            return parentCancelled;
        }

        TestGroup(String n) { super(n); }

        void configure(String[] members, String mode, boolean checkpoint) {
            this.memberNames = members;
            this.mode = mode;
            this.checkpointEnabled = checkpoint;
        }

        void setSupervisor(String supervisor, MemberStub stub) {
            this.supervisorName = supervisor;
            this.stubs.put(supervisor, stub);
        }

        void setTtl(long ttl) {
            this.checkpointTtlMs = ttl;
        }

        void stop(String sid) {
            stopChat(this, createMsg().setAction(AGENT_STOPCHAT)
                    .setParam(AI_P_SESSIONID, sid));
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }

        @Override protected GroupCheckpointStore createCheckpointStore() { return store; }

        @Override protected Object getModule(String moduleName) {
            return stubs.get(moduleName);
        }

        @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
            return createMsg().setParam(RESULT, true);
        }

        @Override public TLMsg putMsg(TLMsg msg) {
            String dest = msg.getDestination();
            parallelDispatched.add(dest);
            TLMsg r = parallelResults.get(dest);
            return r != null ? r : ok("resp-" + dest);
        }

        TLMsg runChat(String task) {
            return chat(this, createMsg().setAction(AGENT_CHAT)
                    .setParam(AI_P_USERMESSAGE, task)
                    .setSystemParam(AI_P_SESSIONID, "sid")
                    .setSystemParam("rootSessionId", "sid")
                    .setSystemParam(AI_P_USERID, "u1")
                    .setSystemParam(AI_P_ROUNDID, "r1")
                    .setSystemParam("_groupCheckpoint", "true")
                    .setSystemParam("_groupToolId", "tc")
                    .setSystemParam("_groupToolName", "g")
                    .setSystemParam("_groupCallerAgent", "master")
                    .setSystemParam("_groupInputJson", "{\"task\":\"task\"}"));
        }

        TLMsg runTool(Map<String, Object> args) {
            return executeAsTool(this, createMsg().setAction(SKILL_EXECUTE)
                    .setParam(AI_P_SKILLINPUT, args)
                    .setParam(AI_P_TOOLID, "tc2")
                    .setParam(AI_P_TOOLNAME, "g")
                    .setSystemParam(AI_P_SESSIONID, "sid")
                    .setSystemParam("rootSessionId", "sid")
                    .setSystemParam(AI_P_USERID, "u1")
                    .setSystemParam(AI_P_ROUNDID, "r1"));
        }

        TLMsg resume(String tid, String owner, String sid) {
            return getMsg(this, createMsg().setAction(GROUP_RESUME)
                    .setParam("threadId", tid)
                    .setSystemParam(AI_P_USERID, owner)
                    .setSystemParam(AI_P_SESSIONID, sid));
        }
    }

    static final class MemberStub extends TLBaseModule {
        TLMsg response;
        final java.util.ArrayDeque<TLMsg> responses = new java.util.ArrayDeque<>();
        int calls;
        String lastUserMessage = "";
        boolean lastFileGateSkip;

        MemberStub(String n, TLMsg response) {
            super(n);
            this.response = response;
        }

        MemberStub enqueue(TLMsg r) {
            responses.add(r);
            return this;
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            return responses.isEmpty() ? response : responses.poll();
        }

        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            calls++;
            lastUserMessage = msg.getStringParam(AI_P_USERMESSAGE, "");
            lastFileGateSkip = msg.parseBoolean(AI_P_FILEGATESKIP, false);
            return responses.isEmpty() ? response : responses.poll();
        }
    }

    static final class MemStore implements GroupCheckpointStore {
        final Map<String, RunRecord> runs = new LinkedHashMap<>();
        final Map<String, List<TLGroupSnapshot>> snaps = new LinkedHashMap<>();

        @Override public BeginResult beginRun(RunRecord rec) {
            if (runs.containsKey(rec.threadId)) return BeginResult.fail("exists");
            rec.status = "RUNNING";   // 与真实 TLGroupCheckpointer 同口径（旧 fake 依赖默认 casStatus 恒真）
            runs.put(rec.threadId, rec);
            return BeginResult.ok();
        }

        @Override public boolean appendSnapshot(String threadId, TLGroupSnapshot snapshot) {
            TLGroupSnapshot copy = TLGroupSnapshot.fromJson(snapshot.toJson());
            if (copy == null) return false;
            List<TLGroupSnapshot> list = snaps.computeIfAbsent(threadId, k -> new ArrayList<>());
            copy.seq = list.size() + 1;
            snapshot.seq = copy.seq;
            list.add(copy);
            RunRecord r = runs.get(threadId);
            if (r != null) r.lastSeq = copy.seq;
            return true;
        }

        @Override public void finishRun(String threadId, String status, String finalOutput) {
            RunRecord r = runs.get(threadId);
            if (r != null) {
                r.status = status;
                r.finalOutput = finalOutput;
                r.updatedAt = System.currentTimeMillis();
            }
        }

        @Override public boolean casStatus(String threadId, String toStatus, String finalOutput,
                                           String... fromStatuses) {
            RunRecord r = runs.get(threadId);
            if (r == null || toStatus == null) return false;
            if (fromStatuses != null && fromStatuses.length > 0) {
                boolean match = false;
                for (String f : fromStatuses) {
                    if (f != null && f.equals(r.status)) { match = true; break; }
                }
                if (!match) return false;
            }
            r.status = toStatus;
            r.finalOutput = finalOutput == null ? "" : finalOutput;
            r.updatedAt = System.currentTimeMillis();
            return true;
        }

        @Override public RunRecord loadRun(String threadId) { return runs.get(threadId); }

        @Override public TLGroupSnapshot loadLatestSnapshot(String threadId) {
            List<TLGroupSnapshot> list = snaps.get(threadId);
            return list == null || list.isEmpty() ? null : list.get(list.size() - 1);
        }

        @Override public List<Map<String, Object>> listRunsForRound(String owner, String roundId, int limit) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (RunRecord r : runs.values()) {
                if (owner != null && !owner.isEmpty() && !owner.equals(r.ownerUserId)) continue;
                if (roundId != null && !roundId.isEmpty() && !roundId.equals(r.roundId)) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("thread_id", r.threadId);
                m.put("group_name", r.groupName);
                m.put("status", r.status);
                m.put("round_id", r.roundId);
                m.put("session_id", r.sessionId);
                m.put("root_session_id", r.rootSessionId);
                m.put("tool_id", r.toolId);
                m.put("tool_name", r.toolName);
                m.put("caller_agent", r.callerAgent);
                m.put("input_json", r.inputJson);
                m.put("degraded", r.degraded ? 1 : 0);
                m.put("created_at", r.createdAt);
                out.add(m);
            }
            return out;
        }

        @Override public void sweepStaleRuns() { }
        String purged;
        @Override public void purgeUser(String ownerUserId) { purged = ownerUserId; }
    }

    // ======================== 辅助 ========================

    static TestGroup group(String name, String mode) {
        TestGroup g = new TestGroup(name);
        g.configure(new String[]{"a", "b"}, mode, true);
        return g;
    }

    static GroupCheckpointStore.RunRecord seedRun(MemStore store, String tid,
                                                          String roundId, String status, String mode) {
        GroupCheckpointStore.RunRecord r = new GroupCheckpointStore.RunRecord();
        r.threadId = tid;
        r.groupName = "g";
        r.ownerUserId = "u1";
        r.sessionId = "sid";
        r.rootSessionId = "sid";
        r.roundId = roundId;
        r.toolId = "tc";
        r.toolName = "g";
        r.callerAgent = "master";
        r.mode = mode;
        r.inputJson = "{\"task\":\"task\"}";
        r.status = status;
        r.createdAt = 1L;
        r.updatedAt = System.currentTimeMillis();
        store.runs.put(tid, r);
        return r;
    }

    /** 测试用成员规格：成员名 + 状态（避免把名字塞进业务字段）。 */
    static final class MemberSpec {
        final String name;
        final TLGroupSnapshot.MemberState state;

        MemberSpec(String name, String status, String output, int attempt) {
            this.name = name;
            this.state = new TLGroupSnapshot.MemberState();
            this.state.status = status;
            this.state.output = output;
            this.state.attempt = attempt;
        }
    }

    static TLGroupSnapshot seedSnapshot(MemStore store, String tid, String task, String mode,
                                     MemberSpec... members) {
        TLGroupSnapshot s = new TLGroupSnapshot();
        s.task = task;
        s.mode = mode;
        s.memberNames.add("a");
        s.memberNames.add("b");
        for (MemberSpec spec : members) {
            s.memberStates.put(spec.name, spec.state);
        }
        List<TLGroupSnapshot> list = store.snaps.computeIfAbsent(tid, k -> new ArrayList<>());
        s.seq = list.size() + 1;
        list.add(s);
        return s;
    }

    static MemberSpec spec(String name, String status, String output, int attempt) {
        return new MemberSpec(name, status, output, attempt);
    }

    static TLMsg ok(String response) {
        return new TLMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, response);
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
