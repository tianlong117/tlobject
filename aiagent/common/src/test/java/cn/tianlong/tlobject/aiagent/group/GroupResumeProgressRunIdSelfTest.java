package cn.tianlong.tlobject.aiagent.group;

import cn.tianlong.tlobject.aiagent.TLAgentGroup;
import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent 组恢复进度 runId 稳定性自测（runnable main，无 JUnit）。
 *
 * <p>2026-12-30 审计 M2：组进度事件 runId 旧实现每次 chat/resume 各自 {@code name_nanoTime}，
 * 恢复（resume）时新建 publisher 换了 runId → WebUI 按 runId 分的进度面板把续跑事件画到新面板，
 * 原面板停在旧状态（workflow 侧 56b39cdc 已同款修复）。契约：checkpoint run 的进度 runId 用
 * threadId（首次运行与 resume 共用）；无 checkpoint 的运行保持 name_nanoTime。</p>
 */
public class GroupResumeProgressRunIdSelfTest implements TLAiAgentParamString {
    private static int passed = 0, failed = 0;

    static class RecordingBus implements IObject {
        final List<TLMsg> events = new ArrayList<>();
        @Override public String getName() { return "recordingBus"; }
        @Override public TLMsg putMsg(IObject toWho, TLMsg msg) { events.add(msg); return null; }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) { return null; }
    }

    static final class BusGroup extends TLAgentGroup {
        final TLGroupStopContinueSelfTest.MemStore store = new TLGroupStopContinueSelfTest.MemStore();
        final RecordingBus bus = new RecordingBus();
        final Map<String, TLMsg> parallelResults = new LinkedHashMap<>();

        BusGroup(String n) { super(n); }

        void configure(String[] members, String mode, boolean checkpoint) {
            this.memberNames = members;
            this.mode = mode;
            this.checkpointEnabled = checkpoint;
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
        @Override protected GroupCheckpointStore createCheckpointStore() { return store; }
        @Override protected Object getModule(String moduleName) { return null; }
        @Override protected Object getModuleInFactory(String moduleName) {
            return "msgBus".equals(moduleName) ? bus : super.getModuleInFactory(moduleName);
        }
        @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
            return createMsg().setParam(RESULT, true);
        }
        @Override public TLMsg putMsg(TLMsg msg) {
            String dest = msg.getDestination();
            TLMsg r = parallelResults.get(dest);
            return r != null ? r : createMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, "resp-" + dest);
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

        TLMsg resume(String tid, String owner, String sid) {
            return getMsg(this, createMsg().setAction(GROUP_RESUME)
                    .setParam("threadId", tid)
                    .setSystemParam(AI_P_USERID, owner)
                    .setSystemParam(AI_P_SESSIONID, sid));
        }
    }

    public static void main(String[] args) {
        // 1) 首次运行（checkpoint 启用）：所有进度事件 runId = checkpoint threadId（grp_...）
        BusGroup g = new BusGroup("g");
        g.configure(new String[]{"a", "b"}, "parallel", true);
        g.parallelResults.put("a", TLGroupStopContinueSelfTest.ok("A"));
        g.parallelResults.put("b", TLGroupStopContinueSelfTest.ok("B"));
        TLMsg ret = g.runChat("task");
        List<String> ids = runIds(g.bus.events);
        String runId = g.store.runs.isEmpty() ? null : g.store.runs.keySet().iterator().next();
        check("1a 首轮运行完成并建 checkpoint run",
                ret != null && ret.parseBoolean(RESULT, false) && runId != null);
        check("1b 首轮进度事件 runId 全部 = threadId（稳定分组键）",
                !ids.isEmpty() && runId != null && ids.stream().allMatch(runId::equals),
                "ids=" + ids + " runId=" + runId);

        // 2) resume：新 publisher 沿用 threadId，事件落回同一面板
        BusGroup g2 = new BusGroup("g");
        g2.configure(new String[]{"a", "b"}, "parallel", true);
        TLGroupStopContinueSelfTest.seedRun(g2.store, "th-prog", "rs1", "INTERRUPTED", "parallel");
        TLGroupStopContinueSelfTest.seedSnapshot(g2.store, "th-prog", "task", "parallel",
                TLGroupStopContinueSelfTest.spec("a", TLGroupSnapshot.DONE, "A1", 1),
                TLGroupStopContinueSelfTest.spec("b", TLGroupSnapshot.DONE, "B1", 1));
        TLMsg rr = g2.resume("th-prog", "u1", "sid");
        List<String> rids = runIds(g2.bus.events);
        check("2a 恢复完成", rr != null && rr.parseBoolean(RESULT, false));
        check("2b 恢复后进度事件 runId 全部 = threadId（不再换 name_nanoTime）",
                !rids.isEmpty() && rids.stream().allMatch("th-prog"::equals),
                "ids=" + rids);

        // 3) 无 checkpoint 的运行保持旧的 name_nanoTime（不因缺 threadId 变空）
        BusGroup g3 = new BusGroup("g");
        g3.configure(new String[]{"a", "b"}, "parallel", false);
        g3.parallelResults.put("a", TLGroupStopContinueSelfTest.ok("A"));
        g3.parallelResults.put("b", TLGroupStopContinueSelfTest.ok("B"));
        g3.runChat("task");
        List<String> ids3 = runIds(g3.bus.events);
        check("3 无 checkpoint 运行 runId 非空且为 name_nanoTime 形态",
                !ids3.isEmpty() && ids3.stream().allMatch(s -> s.startsWith("g_")),
                "ids=" + ids3);

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    static List<String> runIds(List<TLMsg> events) {
        List<String> out = new ArrayList<>();
        for (TLMsg e : events) {
            if (e == null) continue;
            String rid = e.getStringParam("runId", "");
            if (rid != null && !rid.isEmpty()) out.add(rid);
        }
        return out;
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) passed++; else failed++;
    }

    static void check(String name, boolean ok, String detail) {
        if (ok) { passed++; System.out.println("[PASS] " + name); }
        else { failed++; System.out.println("[FAIL] " + name + " — " + detail); }
    }
}
