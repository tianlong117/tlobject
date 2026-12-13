package cn.tianlong.tlobject.modules;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import static cn.tianlong.tlobject.base.TLParamString.TASK_GETTASK;
import static cn.tianlong.tlobject.base.TLParamString.TASK_P_CRON;
import static cn.tianlong.tlobject.base.TLParamString.TASK_P_STATUS;
import static cn.tianlong.tlobject.base.TLParamString.TASK_P_TASKID;
import static cn.tianlong.tlobject.base.TLParamString.TASK_P_TASKMSG;
import static cn.tianlong.tlobject.base.TLParamString.TASK_REGISTTASK;

/**
 * crontab 分析1213 修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：非法 cron 表达式注册后不得把状态覆盖回 RUNNING、不得登记运行时。
 * 失败退出码 1。
 */
public class TLMsgTaskCronFailureSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        // 无配置裸工厂：只为满足模块构造器要求
        TLObjectFactory factory = new TLObjectFactory("testFactory", (String) null);
        TLMsgTask task = new TLMsgTask("taskCronFailureTest", factory);
        task.init();
        try {
            TLMsg config = task.createMsg()
                    .setDestination("dummyModule")
                    .setAction("dummyAction")
                    .setParam(TASK_P_CRON, "not a cron expression")
                    .setParam(TASK_P_STATUS, "run");
            TLMsg reg = task.checkMsgAction(null,
                    task.createMsg().setAction(TASK_REGISTTASK).setParam(TASK_P_TASKMSG, config));
            String taskId = reg == null ? null : reg.getStringParam(TASK_P_TASKID, null);
            check("1 非法 cron 仍能注册（返回 taskId）", taskId != null);

            TLMsg got = task.checkMsgAction(null,
                    task.createMsg().setAction(TASK_GETTASK).setParam(TASK_P_TASKID, taskId));
            check("2 非法 cron 状态保持 error（不被改回 run）",
                    got != null && "error".equals(got.getStringParam(TASK_P_STATUS, "")));
            check("3 非法 cron 不登记运行时（无 runtimeStatus）",
                    got != null && !got.containsParam("runtimeStatus"));
        } finally {
            task.destroy(null, task.createMsg());
        }

        System.out.println("[TLMsgTaskCronFailureSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
