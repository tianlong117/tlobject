package cn.tianlong.tlobject.aiagent.skill.builtin;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * schedule_task message 型任务目标白名单自测（1214-3，runnable main，无 JUnit）。
 *
 * <p>未配置 allowedMessageTargets = 禁止 message 型任务；配置 module.action / module.* /
 * *.action 后仅白名单目标可创建；执行路径 runScheduledMessage 再次校验（防旧记录/改配置绕过）。</p>
 */
public class TLScheduleTaskAllowlistSelfTest extends TLScheduleTaskSkill {

    private static int passed = 0, failed = 0;

    @Override public void putLog(String content, LogLevel logLevel) { }
    @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
    @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
        return createMsg().setParam(RESULT, true);
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("schedule_allow_test");
        try {
            // 1. 未配置白名单 → 默认拒绝 message 型任务
            TLScheduleTaskAllowlistSelfTest none = newInstance(root, null);
            TLMsg denied = create(none, "secretModule", "deleteAll", "t0");
            check("未配置白名单拒绝 message 任务", !denied.parseBoolean(RESULT, true)
                    && out(denied).contains("未授权"));

            // 2. 配置白名单：精确 / module.* / *.action
            TLScheduleTaskAllowlistSelfTest s = newInstance(root,
                    "pubModule.send;deep.*;*.ping");
            check("精确 module.action 允许",
                    create(s, "pubModule", "send", "t1").parseBoolean(RESULT, false));
            check("module.* 允许",
                    create(s, "deep", "anything", "t2").parseBoolean(RESULT, false));
            check("*.action 允许",
                    create(s, "other", "ping", "t3").parseBoolean(RESULT, false));
            TLMsg notAllowed = create(s, "secretModule", "deleteAll", "t4");
            check("白名单外拒绝", !notAllowed.parseBoolean(RESULT, true)
                    && out(notAllowed).contains("未授权"));

            // 3. 执行前复核：即使绕过 create（旧记录/改配置），runScheduledMessage 仍拒绝
            //    先建一条白名单内记录（2026-12-28 起 runScheduledMessage 要求记录存在，不再转发无记录任务）
            check("创建白名单内记录（复核用例前置）", create(s, "pubModule", "send", "t9").parseBoolean(RESULT, false));
            TLMsg direct = s.checkMsgAction(null, new TLMsg().setAction("runScheduledMessage")
                    .setParam("taskId", "testAgent/t9")
                    .setParam("destModule", "secretModule")
                    .setParam("destAction", "deleteAll"));
            check("执行路径复核拒绝未授权目标", direct != null
                    && !direct.parseBoolean(RESULT, true)
                    && direct.getStringParam("error", "").contains("not allowed"));
            TLMsg missing = s.checkMsgAction(null, new TLMsg().setAction("runScheduledMessage")
                    .setParam("taskId", "testAgent/none")
                    .setParam("destModule", "pubModule")
                    .setParam("destAction", "send"));
            check("记录不存在时不转发（直接跳过）", missing == null);
        } finally {
            deleteRecursively(root);
        }

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    private static TLScheduleTaskAllowlistSelfTest newInstance(Path root, String allow) {
        TLScheduleTaskAllowlistSelfTest s = new TLScheduleTaskAllowlistSelfTest();
        s.skillName = "schedule_task";
        s.params = new HashMap<>();
        s.params.put("storageRoot", root.toString());
        s.params.put("ownerAgent", "testAgent");
        if (allow != null) s.params.put("allowedMessageTargets", allow);
        s.setModuleParams();
        return s;
    }

    private static TLMsg create(TLScheduleTaskAllowlistSelfTest s, String module, String action,
                                String taskId) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("op", "create");
        input.put("module", module);
        input.put("action", action);
        input.put("delay", "60");
        input.put("task_id", taskId);
        TLMsg msg = new TLMsg().setAction(SKILL_EXECUTE)
                .setParam(AI_P_SKILLINPUT, input)
                .setSystemParam(AI_P_SESSIONID, "s1")
                .setSystemParam("userId", "u1");
        return s.checkMsgAction(null, msg);
    }

    private static String out(TLMsg r) {
        return r == null ? "" : r.getStringParam(AI_P_SKILLOUTPUT, "");
    }

    private static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) passed++; else failed++;
    }

    private static void deleteRecursively(Path p) {
        try (java.util.stream.Stream<Path> walk = Files.walk(p)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(x -> {
                try { Files.deleteIfExists(x); } catch (Exception ignored) { }
            });
        } catch (Exception ignored) { }
    }
}
