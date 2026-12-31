package cn.tianlong.tlobject.aiagent.skill.builtin;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * schedule_task 2026-12-28 审计修复自测（runnable main，无 JUnit）。
 *
 * <p>覆盖：
 * ① 工具路径 op=stop（schema 宣称支持但 execute switch 缺分支 → 旧实现静默失败）；
 * ② 创建查重必须全用户扫描（另一用户停用/未恢复任务不在引擎内存里，旧实现漏判互相覆盖）；
 * ③ 持久化失败必须回滚（旧实现只附一行警告仍注册/执行）；
 * ④ runScheduledMessage 记录不存在时不转发（由 Allowlist 测试另测）。
 */
public class TLScheduleTaskAudit1228SelfTest extends TLScheduleTaskSkill {

    private static int passed = 0, failed = 0;
    static final List<String> engineActions = new ArrayList<>();
    volatile boolean failSave = false;
    /** 2026-12-31 审计 M7 测试用：下一次 registTask 返回失败（一次后自动复位） */
    volatile boolean failNextRegist = false;

    @Override
    protected synchronized String saveRecords(String userId, Map<String, TaskRecord> map) {
        if (failSave) return "simulated disk full";
        return super.saveRecords(userId, map);
    }

    @Override public void putLog(String content, LogLevel logLevel) { }
    @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
    @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
        synchronized (engineActions) {
            engineActions.add(msg != null ? String.valueOf(msg.getAction()) : "null");
        }
        if (failNextRegist && msg != null && "registTask".equals(msg.getAction())) {
            failNextRegist = false;
            return createMsg().setParam(RESULT, false).setParam("error", "engine boom");
        }
        return createMsg().setParam(RESULT, true);
    }

    static TLScheduleTaskAudit1228SelfTest newInstance(Object storageRoot) {
        TLScheduleTaskAudit1228SelfTest s = new TLScheduleTaskAudit1228SelfTest();
        s.skillName = "schedule_task";
        s.params = new HashMap<>();
        s.params.put("storageRoot", storageRoot.toString());
        s.params.put("ownerAgent", "testAgent");
        s.setModuleParams();
        return s;
    }

    static Map<String, Object> updateIn2(String taskId, Object... kv) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("op", "update");
        input.put("task_id", taskId);
        for (int i = 0; i + 1 < kv.length; i += 2) input.put((String) kv[i], kv[i + 1]);
        return input;
    }

    static TLMsg create(TLScheduleTaskAudit1228SelfTest s, String userId, String taskId) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("op", "create");
        input.put("prompt", "hello task");
        input.put("delay", "60");
        input.put("task_id", taskId);
        return exec(s, userId, input);
    }

    static TLMsg exec(TLScheduleTaskAudit1228SelfTest s, String userId, Map<String, Object> input) {
        TLMsg msg = new TLMsg().setAction(SKILL_EXECUTE)
                .setParam(AI_P_SKILLINPUT, input)
                .setSystemParam(AI_P_SESSIONID, "s-" + userId)
                .setSystemParam("userId", userId);
        return s.checkMsgAction(null, msg);
    }

    static String out(TLMsg r) { return r.getStringParam(AI_P_SKILLOUTPUT, ""); }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("schedule_audit1228");

        // ---- 1 op=stop：暂停定时任务（enabled=false），不再 unknown op ----
        TLScheduleTaskAudit1228SelfTest s1 = newInstance(root.resolve("t1"));
        TLMsg c1 = create(s1, "alice", "job1");
        check("1a 创建定时任务成功", c1.parseBoolean(RESULT, false), out(c1));
        Map<String, Object> stopIn = new LinkedHashMap<>();
        stopIn.put("op", "stop");
        stopIn.put("task_id", "job1");
        TLMsg stop1 = exec(s1, "alice", stopIn);
        check("1b op=stop 被支持且成功（旧实现 unknown op）",
                stop1.parseBoolean(RESULT, false) && out(stop1).contains("已停止任务"), out(stop1));
        Map<String, Object> listIn = new LinkedHashMap<>();
        listIn.put("op", "list");
        TLMsg list1 = exec(s1, "alice", listIn);
        check("1c 停止后列表显示 paused", out(list1).contains("[paused]"), out(list1));
        Map<String, Object> stopNone = new LinkedHashMap<>();
        stopNone.put("op", "stop");
        stopNone.put("task_id", "nope");
        check("1d stop 不存在任务明确报错",
                !exec(s1, "alice", stopNone).parseBoolean(RESULT, true));

        // ---- 2 跨用户 taskId 冲突（另一用户已停用任务不在引擎，旧实现仅查本人+引擎漏判） ----
        TLScheduleTaskAudit1228SelfTest s2 = newInstance(root.resolve("t2"));
        check("2a alice 创建 jobX", create(s2, "alice", "jobX").parseBoolean(RESULT, false));
        TLMsg bStop = exec(s2, "alice", stopInWith("jobX"));
        check("2b alice 停用 jobX（引擎不再持有）", bStop.parseBoolean(RESULT, false), out(bStop));
        // 模拟引擎内存查不到该任务（假引擎无 getTasks 返回）→ 只剩记录表，必须全用户扫描才能判冲突
        TLMsg bobCreate = create(s2, "bob", "jobX");
        check("2c bob 同名 taskId 被拒绝（跨用户占用）",
                !bobCreate.parseBoolean(RESULT, true) && out(bobCreate).contains("已被占用"), out(bobCreate));

        // ---- 3 持久化失败必须回滚 ----
        Path badRoot = root.resolve("badroot");
        Files.write(badRoot, "not-a-directory".getBytes());   // storageRoot 是文件 → mkdirs/写文件必败
        TLScheduleTaskAudit1228SelfTest s3 = newInstance(badRoot);
        engineActions.clear();
        TLMsg failCreate = create(s3, "carol", "jobFail");
        check("3a 持久化失败返回失败并回滚",
                !failCreate.parseBoolean(RESULT, true) && out(failCreate).contains("回滚"), out(failCreate));
        check("3b 回滚时向引擎注销了已注册任务",
                engineActions.contains("registTask") && engineActions.contains("unRegistTask"),
                "engineActions=" + engineActions);
        check("3c 回滚后记录不存在", create(s3, "carol", "jobFail").getStringParam("error", "")
                .contains("持久化失败") || !exec(s3, "carol", listInWith()).getStringParam(AI_P_SKILLOUTPUT, "")
                .contains("jobFail"));

        // ---- 4 op=stop 持久化失败也必须回滚（旧实现只附警告当成功，重启后任务复活） ----
        TLScheduleTaskAudit1228SelfTest s4 = newInstance(root.resolve("t4"));
        check("4a 创建待停止任务", create(s4, "dave", "jobStop").parseBoolean(RESULT, false));
        s4.failSave = true;
        engineActions.clear();
        TLMsg stopFail = exec(s4, "dave", stopInWith("jobStop"));
        check("4b 停止任务持久化失败返回失败并回滚",
                !stopFail.parseBoolean(RESULT, true) && out(stopFail).contains("回滚"), out(stopFail));
        check("4c 回滚重新启动引擎任务（stopTask+startTask）",
                engineActions.contains("stopTask") && engineActions.contains("startTask"),
                "engineActions=" + engineActions);
        s4.failSave = false;
        TLMsg list4 = exec(s4, "dave", listInWith());
        check("4d 回滚后任务保持未停止（列表不显示 paused）",
                out(list4).contains("jobStop") && !out(list4).contains("[paused]"), out(list4));

        // ---- 5 op=update 2026-12-30 审计 M1：暂停任务改调度不隐式启用；持久化失败回滚；无变化 no-op ----
        TLScheduleTaskAudit1228SelfTest s5 = newInstance(root.resolve("t5"));
        check("5a 创建 job5", create(s5, "erin", "job5").parseBoolean(RESULT, false));
        TLMsg pause5 = exec(s5, "erin", updateIn2("job5", "enabled", "false"));
        check("5b 暂停 job5", pause5.parseBoolean(RESULT, false) && out(pause5).contains("已暂停"), out(pause5));

        engineActions.clear();
        Map<String, Object> updCron = new LinkedHashMap<>();
        updCron.put("op", "update");
        updCron.put("task_id", "job5");
        updCron.put("cron", "0 0 12 * * ?");
        TLMsg updPaused = exec(s5, "erin", updCron);
        check("5c 暂停任务改 cron 不隐式启用（仍 paused、不注册引擎）",
                updPaused.parseBoolean(RESULT, false) && out(updPaused).contains("暂停状态")
                        && !engineActions.contains("registTask"),
                out(updPaused) + " actions=" + engineActions);

        engineActions.clear();
        TLMsg enable5 = exec(s5, "erin", updateIn2("job5", "enabled", "true"));
        check("5d enabled=true 恢复启用并注册新调度",
                enable5.parseBoolean(RESULT, false) && engineActions.contains("registTask"), out(enable5));

        exec(s5, "erin", updateIn2("job5", "enabled", "false"));   // 先暂停
        engineActions.clear();
        TLMsg pauseAgain = exec(s5, "erin", updateIn2("job5", "enabled", "false"));
        check("5e 已暂停任务再次暂停为无实际变化 no-op（不动引擎）",
                pauseAgain.parseBoolean(RESULT, false) && out(pauseAgain).contains("已处于暂停状态")
                        && engineActions.isEmpty(),
                out(pauseAgain) + " actions=" + engineActions);

        s5.failSave = true;
        engineActions.clear();
        TLMsg failUpd = exec(s5, "erin", updCron);
        check("5f 改调度持久化失败返回失败且不动引擎（旧实现仍重注册并返回 ok）",
                !failUpd.parseBoolean(RESULT, true) && out(failUpd).contains("回滚")
                        && engineActions.isEmpty(),
                out(failUpd) + " actions=" + engineActions);
        s5.failSave = false;

        exec(s5, "erin", updateIn2("job5", "enabled", "true"));   // 恢复启用
        s5.failSave = true;
        engineActions.clear();
        TLMsg failPause = exec(s5, "erin", updateIn2("job5", "enabled", "false"));
        check("5g 暂停持久化失败回滚：原为启用 → stopTask 后 startTask 恢复",
                !failPause.parseBoolean(RESULT, true) && out(failPause).contains("回滚")
                        && engineActions.contains("stopTask") && engineActions.contains("startTask"),
                out(failPause) + " actions=" + engineActions);
        s5.failSave = false;

        // ---- 6 2026-12-31 审计 M7：引擎失败回滚 / 已启用但引擎缺失补注册 / 暂停结果检查 ----
        TLScheduleTaskAudit1228SelfTest s6 = newInstance(root.resolve("t6"));
        check("6a 创建 job6", create(s6, "frank", "job6").parseBoolean(RESULT, false));
        engineActions.clear();
        TLMsg enableNoop = exec(s6, "frank", updateIn2("job6", "enabled", "true"));
        check("6b 已启用但引擎缺失时 enabled=true 补注册（不再 no-op 永远补不上）",
                enableNoop.parseBoolean(RESULT, false) && engineActions.contains("getTasks")
                        && engineActions.contains("registTask"), out(enableNoop));

        exec(s6, "frank", updateIn2("job6", "enabled", "false"));   // 先暂停
        engineActions.clear();
        s6.failNextRegist = true;
        TLMsg enableFail = exec(s6, "frank", updateIn2("job6", "enabled", "true"));
        check("6c 启用注册失败返回失败并回滚（任务保持暂停）",
                !enableFail.parseBoolean(RESULT, true) && out(enableFail).contains("回滚"),
                out(enableFail));
        engineActions.clear();
        TLMsg enableRetry = exec(s6, "frank", updateIn2("job6", "enabled", "true"));
        check("6d 失败后再次 enabled=true 重新注册并成功（不被 no-op 吞掉）",
                enableRetry.parseBoolean(RESULT, false) && engineActions.contains("registTask"),
                out(enableRetry));

        engineActions.clear();
        s6.failNextRegist = true;
        Map<String, Object> upd6 = new LinkedHashMap<>();
        upd6.put("op", "update");
        upd6.put("task_id", "job6");
        upd6.put("cron", "0 0 13 * * ?");
        TLMsg updFail = exec(s6, "frank", upd6);
        check("6e 改调度重注册失败返回失败、回滚记录并恢复旧调度注册",
                !updFail.parseBoolean(RESULT, true) && out(updFail).contains("回滚")
                        && out(updFail).contains("旧调度注册已恢复")
                        && engineActions.contains("unRegistTask")
                        && engineActions.contains("registTask"), out(updFail));
        TLMsg list6 = exec(s6, "frank", listInWith());
        check("6f 回滚后磁盘记录仍是旧调度（未被新 cron 污染）",
                out(list6).contains("job6") && !out(list6).contains("13 * * ?"), out(list6));

        deleteRecursively(root);
        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    static Map<String, Object> stopInWith(String taskId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("op", "stop");
        m.put("task_id", taskId);
        return m;
    }

    static Map<String, Object> listInWith() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("op", "list");
        return m;
    }

    static void check(String name, boolean ok) { check(name, ok, ""); }

    static void check(String name, boolean ok, String extra) {
        if (ok) { passed++; System.out.println("[PASS] " + name); }
        else { failed++; System.out.println("[FAIL] " + name + " | " + extra); }
    }

    static void deleteRecursively(Path p) {
        try (java.util.stream.Stream<Path> walk = Files.walk(p)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(x -> {
                try { Files.deleteIfExists(x); } catch (Exception ignored) { }
            });
        } catch (Exception ignored) { }
    }
}
