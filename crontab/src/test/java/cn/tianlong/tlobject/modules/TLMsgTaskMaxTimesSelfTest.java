package cn.tianlong.tlobject.modules;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import static cn.tianlong.tlobject.base.TLParamString.INTHREADPOOL;
import static cn.tianlong.tlobject.base.TLParamString.TASK_GETTASK;
import static cn.tianlong.tlobject.base.TLParamString.TASK_P_DELAYTIME;
import static cn.tianlong.tlobject.base.TLParamString.TASK_P_RUNTIMES;
import static cn.tianlong.tlobject.base.TLParamString.TASK_P_STATUS;
import static cn.tianlong.tlobject.base.TLParamString.TASK_P_TASKID;
import static cn.tianlong.tlobject.base.TLParamString.TASK_P_TASKMSG;
import static cn.tianlong.tlobject.base.TLParamString.TASK_P_TIMEUNIT;
import static cn.tianlong.tlobject.base.TLParamString.TASK_REGISTTASK;
import static cn.tianlong.tlobject.base.TLParamString.TASK_STARTTASK;

/**
 * 消息对象分析1214-2 定时任务自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：固定周期任务达到 maxTimes 后立即停止（旧实现要等下一周期唤醒，期间状态仍 run）。
 */
public class TLMsgTaskMaxTimesSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        TLObjectFactory factory = new TLObjectFactory("testFactory", (String) null);
        TLMsgTask task = new TLMsgTask("taskMaxTimesTest", factory);
        task.init();
        try {
            TLMsg config = task.createMsg()
                    .setDestination("taskMaxTimesTest")
                    .setAction("dummy")
                    .setParam(TASK_P_DELAYTIME, 0)
                    .setParam("period", 5)          // 5 秒周期：若未立即停止，测试窗口内会在 run
                    .setParam(TASK_P_TIMEUNIT, "s")
                    .setParam(TASK_P_RUNTIMES, 1)
                    .setParam(TASK_P_STATUS, "run")
                    .setSystemParam(INTHREADPOOL, false);
            TLMsg reg = task.checkMsgAction(null,
                    task.createMsg().setAction(TASK_REGISTTASK).setParam(TASK_P_TASKMSG, config));
            String taskId = reg == null ? null : reg.getStringParam(TASK_P_TASKID, null);
            check("1 任务注册成功", taskId != null);

            // 在最大次数内执行一轮，等待调度器完成第一次执行
            long waitEnd = System.currentTimeMillis() + 3000;
            String status = "";
            while (System.currentTimeMillis() < waitEnd) {
                TLMsg got = task.checkMsgAction(null,
                        task.createMsg().setAction(TASK_GETTASK).setParam(TASK_P_TASKID, taskId));
                status = got == null ? "" : got.getStringParam(TASK_P_STATUS, "");
                if ("stopped".equals(status))
                    break;
                Thread.sleep(50);
            }
            check("2 达到 maxTimes=1 后立即 stopped（不等 5 秒周期唤醒）",
                    "stopped".equals(status));
            TLMsg got = task.checkMsgAction(null,
                    task.createMsg().setAction(TASK_GETTASK).setParam(TASK_P_TASKID, taskId));
            check("3 停止后运行时已清理且无 nextDatetime",
                    got != null && !got.containsParam("runtimeStatus")
                            && got.getParam("nextDatetime") == null);
        } finally {
            task.destroy(null, task.createMsg());
        }
        System.out.println("[TLMsgTaskMaxTimesSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
