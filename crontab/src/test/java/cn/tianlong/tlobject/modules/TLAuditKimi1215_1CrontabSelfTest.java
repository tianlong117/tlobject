package cn.tianlong.tlobject.modules;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import static cn.tianlong.tlobject.base.TLParamString.*;

/**
 * kimi消息对象分析1215-1 核实修复自测（crontab，runnable main，无 JUnit）。
 * 覆盖：零延迟任务先登记 runtime 再调度不再漏跑、缺少 destination 不虚增执行次数。
 */
public class TLAuditKimi1215_1CrontabSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        TLObjectFactory factory = new TLObjectFactory("kimi1215_1CronFactory", (String) null);
        TLMsgTask task = new TLMsgTask("taskKimi1215_1", factory);
        task.init();
        try {
            // 缺少 destination：投递失败不能计执行次数（旧实现计 1 次后直接停止）
            TLMsg bad = task.createMsg()
                    .setAction("dummy")
                    .setParam(TASK_P_DELAYTIME, 0)
                    .setParam("period", 5)
                    .setParam(TASK_P_TIMEUNIT, "s")
                    .setParam(TASK_P_RUNTIMES, 1)
                    .setParam(TASK_P_STATUS, "run")
                    .setSystemParam(INTHREADPOOL, false);
            TLMsg reg = task.checkMsgAction(null,
                    task.createMsg().setAction(TASK_REGISTTASK).setParam(TASK_P_TASKMSG, bad));
            String badId = reg == null ? null : reg.getStringParam(TASK_P_TASKID, null);
            Thread.sleep(400);
            TLMsg got = task.checkMsgAction(null,
                    task.createMsg().setAction(TASK_GETTASK).setParam(TASK_P_TASKID, badId));
            check("1 缺 destination 的零延迟任务仍处于 run（未被误计次数停止）",
                    got != null && "run".equals(got.getStringParam(TASK_P_STATUS, "")));
            check("2 缺 destination 未增加执行次数",
                    got != null && got.getIntParam("executedCount", -1) == 0);

            // 有 destination 的零延迟任务：先登记 runtime 再 schedule，首轮稳定执行并达到 maxTimes
            int stopped = 0;
            for (int i = 0; i < 10; i++) {
                TLMsg good = task.createMsg()
                        .setDestination("taskKimi1215_1")
                        .setAction("dummy")
                        .setParam(TASK_P_DELAYTIME, 0)
                        .setParam("period", 5)
                        .setParam(TASK_P_TIMEUNIT, "s")
                        .setParam(TASK_P_RUNTIMES, 1)
                        .setParam(TASK_P_STATUS, "run")
                        .setSystemParam(INTHREADPOOL, false);
                TLMsg r = task.checkMsgAction(null,
                        task.createMsg().setAction(TASK_REGISTTASK).setParam(TASK_P_TASKMSG, good));
                String id = r == null ? null : r.getStringParam(TASK_P_TASKID, null);
                long end = System.currentTimeMillis() + 1500;
                String status = "";
                while (System.currentTimeMillis() < end) {
                    TLMsg g = task.checkMsgAction(null,
                            task.createMsg().setAction(TASK_GETTASK).setParam(TASK_P_TASKID, id));
                    status = g == null ? "" : g.getStringParam(TASK_P_STATUS, "");
                    if ("stopped".equals(status)) break;
                    Thread.sleep(20);
                }
                if ("stopped".equals(status)) stopped++;
            }
            check("3 零延迟 maxTimes=1 任务 10 轮全部稳定执行并停止", stopped == 10);
        } finally {
            task.destroy(null, task.createMsg());
        }
        System.out.println("[TLAuditKimi1215_1CrontabSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
