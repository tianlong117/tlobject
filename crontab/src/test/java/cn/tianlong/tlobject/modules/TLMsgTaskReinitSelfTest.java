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

/**
 * 消息对象分析1215 定时任务修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：destroy 后同一实例重新 init 会复位 destroyed，任务可再次启动。
 * 失败退出码 1。
 */
public class TLMsgTaskReinitSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        TLObjectFactory factory = new TLObjectFactory("testFactory", (String) null);
        TLMsgTask task = new TLMsgTask("taskReinit1215", factory);
        task.init();
        try {
            task.destroy(null, task.createMsg());
            task.init();   // 复用同一实例：destroyed 必须复位

            TLMsg config = task.createMsg()
                    .setDestination("taskReinit1215")
                    .setAction("dummy")
                    .setParam(TASK_P_DELAYTIME, 30)   // 足够远，仅验证已登记运行态
                    .setParam("period", 60)
                    .setParam(TASK_P_TIMEUNIT, "s")
                    .setParam(TASK_P_RUNTIMES, 1)
                    .setParam(TASK_P_STATUS, "run")
                    .setSystemParam(INTHREADPOOL, false);
            TLMsg reg = task.checkMsgAction(null,
                    task.createMsg().setAction(TASK_REGISTTASK).setParam(TASK_P_TASKMSG, config));
            String taskId = reg == null ? null : reg.getStringParam(TASK_P_TASKID, null);
            check("1 重新 init 后任务注册成功", taskId != null);

            boolean started = false;
            long end = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < end) {
                TLMsg got = task.checkMsgAction(null,
                        task.createMsg().setAction(TASK_GETTASK).setParam(TASK_P_TASKID, taskId));
                if (got != null && got.containsParam("runtimeStatus")) {
                    started = true;
                    break;
                }
                Thread.sleep(50);
            }
            check("2 destroy 后重新 init 任务可实际启动（destroyed 已复位）", started);
        } finally {
            task.destroy(null, task.createMsg());
        }
        System.out.println("[TLMsgTaskReinitSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        if (ok) {
            pass++;
            System.out.println("[PASS] " + name);
        } else {
            fail++;
            System.out.println("[FAIL] " + name);
        }
    }
}
