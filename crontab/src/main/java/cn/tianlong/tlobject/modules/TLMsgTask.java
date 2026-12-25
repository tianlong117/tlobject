package cn.tianlong.tlobject.modules;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLModuleConfig;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import org.quartz.CronExpression;
import org.xmlpull.v1.XmlPullParser;

import java.text.ParseException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;


/**
 * 消息计划任务模块（重构版）
 * <p>
 * 核心设计：
 * <ul>
 *   <li><b>统一调度</b>：固定延迟用 scheduleAtFixedRate，Cron 用 schedule 动态调度</li>
 *   <li><b>状态集中</b>：所有任务状态在 TaskRuntime 中管理，taskMsgTable 只存配置</li>
 *   <li><b>无控制消息</b>：直接调度任务执行，不需要 controlMsg 绕一圈</li>
 * </ul>
 *
 * @author tianlong
 */
public class TLMsgTask extends TLBaseModule {

    // ======================== 状态常量 ========================
    private static final String STATUS_INIT = "init";
    private static final String STATUS_RUNNING = "run";
    private static final String STATUS_STOPPED = "stopped";
    private static final String STATUS_ERROR = "error";

    // ======================== 配置字段 ========================
    private int poolSize = 4;
    private long defaultDelay = 60;           // 默认延迟（秒）
    private long defaultPeriod = 60;          // 默认周期（秒）
    private int defaultMaxTimes = 0;          // 默认执行次数（0=不限）
    private long cronCheckInterval = 1000;    // Cron 检查间隔（毫秒）

    // ======================== 运行时字段 ========================
    private final Map<String, TLMsg> taskConfigs = new ConcurrentHashMap<>();
    private final Map<String, TaskRuntime> taskRuntimes = new ConcurrentHashMap<>();
    private ScheduledExecutorService executor;
    private final AtomicBoolean destroyed = new AtomicBoolean(false);

    // ======================== 内部类 ========================

    /**
     * 任务运行时状态（所有字段都在这里，集中管理）
     */
    private static class TaskRuntime {
        final String taskId;
        final TLMsg config;                    // 配置引用
        volatile ScheduledFuture<?> future;     // 调度 Future（cron 续跑会替换）
        final AtomicInteger executedCount = new AtomicInteger(0);
        volatile String status;
        volatile Date lastExecuteTime;
        volatile Date nextExecuteTime;
        volatile String lastError;

        TaskRuntime(String taskId, TLMsg config, ScheduledFuture<?> future, String status) {
            this.taskId = taskId;
            this.config = config;
            this.future = future;
            this.status = status;
        }

        boolean isRunning() {
            return STATUS_RUNNING.equals(status) && future != null && !future.isCancelled() && !future.isDone();
        }

        boolean isStopped() {
            return STATUS_STOPPED.equals(status) || STATUS_ERROR.equals(status);
        }

        void stop(boolean cancelFuture) {
            status = STATUS_STOPPED;
            if (cancelFuture && future != null && !future.isCancelled()) {
                future.cancel(false);
            }
        }

        void error(String errorMsg) {
            status = STATUS_ERROR;
            lastError = errorMsg;
            if (future != null && !future.isCancelled()) {
                future.cancel(false);
            }
        }
    }

    // ======================== 构造器 ========================

    public TLMsgTask() { super(); }
    public TLMsgTask(String name) { super(name); }
    public TLMsgTask(String name, TLObjectFactory factory) { super(name, factory); }

    // ======================== 生命周期 ========================

    @Override
    protected Object setConfig() {
        myConfig config = new myConfig(configFile, moduleFactory.getConfigDir());
        mconfig = config;
        super.setConfig();

        ArrayList<TLMsg> taskMsgs = config.getTaskMsgTable();
        // 重载配置：先清掉旧配置定义的任务表（旧实现只 put 不清，删掉的/改名的任务继续生效）
        taskConfigs.clear();
        if (taskMsgs != null) {
            for (TLMsg msg : taskMsgs) {
                String taskId = generateTaskId(msg);
                msg.setParam(TASK_P_TASKID, taskId);
                if (msg.getParam(TASK_P_STATUS) == null) {
                    msg.setParam(TASK_P_STATUS, STATUS_INIT);
                }
                taskConfigs.put(taskId, msg);
            }
        }
        return config;
    }

    @Override
    protected void setModuleParams() {
        super.setModuleParams();
        if (params == null) return;

        if (params.get("poolSize") != null) {
            try { poolSize = Math.max(1, Integer.parseInt(params.get("poolSize"))); }
            catch (NumberFormatException ignored) {}
        }
        if (params.get("defaultDelay") != null) {
            try { defaultDelay = Long.parseLong(params.get("defaultDelay")); }
            catch (NumberFormatException ignored) {}
        }
        if (params.get("defaultPeriod") != null) {
            try { defaultPeriod = Long.parseLong(params.get("defaultPeriod")); }
            catch (NumberFormatException ignored) {}
        }
        if (params.get("defaultMaxTimes") != null) {
            try { defaultMaxTimes = Integer.parseInt(params.get("defaultMaxTimes")); }
            catch (NumberFormatException ignored) {}
        }
        if (params.get("cronCheckInterval") != null) {
            try { cronCheckInterval = Long.parseLong(params.get("cronCheckInterval")); }
            catch (NumberFormatException ignored) {}
        }
    }

    @Override
    protected TLBaseModule init() {
        // destroy 后若同一实例再次 init（重载/复用路径），必须复位销毁标志，否则 startTask 全部拒绝
        destroyed.set(false);
        if (executor == null) {
            executor = Executors.newScheduledThreadPool(poolSize);
            putLog("任务调度器初始化，线程池大小: " + poolSize, LogLevel.INFO);
        }
        return this;
    }

    @Override
    public void runStartMsg() {
        super.runStartMsg();
        if (taskConfigs.isEmpty()) {
            putLog("无预定义任务", LogLevel.DEBUG);
            return;
        }

        putLog("启动预定义任务，共 " + taskConfigs.size() + " 个", LogLevel.INFO);
        for (Map.Entry<String, TLMsg> entry : taskConfigs.entrySet()) {
            String taskId = entry.getKey();
            TLMsg config = entry.getValue();
            String status = config.getStringParam(TASK_P_STATUS, STATUS_INIT);

            if (STATUS_RUNNING.equals(status) || STATUS_INIT.equals(status)) {
                startTask(taskId);
            }
        }
    }

    @Override
    protected void reConfig() {
        super.reConfig();
        if (params == null) return;

        // 全局关闭
        if ("shutdown".equals(params.get("status"))) {
            shutdownAllTasks();
            return;
        }

        if ("stop".equals(params.get("status"))) {
            stopAllTasks();
            return;
        }

        // 逐个任务处理
        for (Map.Entry<String, TLMsg> entry : taskConfigs.entrySet()) {
            String taskId = entry.getKey();
            TLMsg config = entry.getValue();
            String status = config.getStringParam(TASK_P_STATUS, null);
            if (status == null) continue;

            switch (status) {
                case "restart":
                    restartTask(taskId);
                    break;
                case STATUS_RUNNING:
                    if (!isTaskRunning(taskId)) startTask(taskId);
                    break;
                case STATUS_STOPPED:
                    stopTask(taskId);
                    break;
            }
        }
    }

    @Override
    protected TLMsg destroy(Object fromWho, TLMsg msg) {
        if (destroyed.compareAndSet(false, true)) {
            shutdownAllTasks();
            if (executor != null) {
                executor.shutdown();
                try {
                    if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                        executor.shutdownNow();
                    }
                } catch (InterruptedException e) {
                    executor.shutdownNow();
                    Thread.currentThread().interrupt();
                }
                executor = null;
            }
            putLog("任务调度器已销毁", LogLevel.INFO);
        }
        return super.destroy(fromWho, msg);
    }

    // ======================== 消息分发 ========================

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        String action = msg.getAction();
        if (action == null) return null;

        switch (action) {
            case TASK_REGISTTASK:  return doRegistTask(msg);
            case TASK_UNREGISTTASK: return doUnregistTask(msg);
            case TASK_STARTTASK:   return doStartTask(msg);
            case TASK_STOPTASK:    return doStopTask(msg);
            case TASK_GETTASK:     return doGetTask(msg);
            case TASK_SHUTDOWN:    return doShutdown(msg);
            default:               return null;
        }
    }

    // ======================== 消息处理 ========================

    // 与 generateTaskId 同一把锁：生成 id 与 put 之间不能被另一个注册线程插队
    private synchronized TLMsg doRegistTask(TLMsg msg) {
        TLMsg config = (TLMsg) msg.getParam(TASK_P_TASKMSG);
        if (config == null) {
            return createMsg().setParam(RESULT, false).setParam("error", "缺少 TASK_P_TASKMSG");
        }

        String taskId = generateTaskId(config);
        config.setParam(TASK_P_TASKID, taskId);
        taskConfigs.put(taskId, config);

        if (STATUS_RUNNING.equals(config.getStringParam(TASK_P_STATUS, null))) {
            startTask(taskId);
        }

        return createMsg().setParam(RESULT, true).setParam(TASK_P_TASKID, taskId);
    }

    private TLMsg doUnregistTask(TLMsg msg) {
        String taskId = msg.getStringParam(TASK_P_TASKID, null);
        if (taskId == null) {
            return createMsg().setParam(RESULT, false).setParam("error", "缺少 taskId");
        }

        stopTask(taskId);
        taskConfigs.remove(taskId);
        taskRuntimes.remove(taskId);
        return createMsg().setParam(RESULT, true);
    }

    private TLMsg doStartTask(TLMsg msg) {
        String taskId = msg.getStringParam(TASK_P_TASKID, null);
        if (taskId != null) {
            startTask(taskId);
        } else {
            for (String id : taskConfigs.keySet()) startTask(id);
        }
        return createMsg().setParam(RESULT, true);
    }

    private TLMsg doStopTask(TLMsg msg) {
        String taskId = msg.getStringParam(TASK_P_TASKID, null);
        if (taskId != null) {
            stopTask(taskId);
        } else {
            stopAllTasks();
        }
        return createMsg().setParam(RESULT, true);
    }

    private TLMsg doGetTask(TLMsg msg) {
        String taskId = msg.getStringParam(TASK_P_TASKID, null);
        if (taskId != null) {
            TLMsg config = taskConfigs.get(taskId);
            if (config == null) {
                return createMsg().setParam(RESULT, false).setParam("error", "任务不存在");
            }
            TLMsg result;
            synchronized (config) {
                result = createMsg().copyFrom(config);
            }
            TaskRuntime rt = taskRuntimes.get(taskId);
            if (rt != null) {
                result.setParam("runtimeStatus", rt.status);
                result.setParam("executedCount", rt.executedCount.get());
                if (rt.nextExecuteTime != null) result.setParam("nextExecuteTime", rt.nextExecuteTime);
                if (rt.lastExecuteTime != null) result.setParam("lastExecuteTime", rt.lastExecuteTime);
                if (rt.lastError != null) result.setParam("lastError", rt.lastError);
            }
            return result;
        }

        // 返回所有任务摘要
        Map<String, Object> all = new LinkedHashMap<>();
        for (Map.Entry<String, TLMsg> e : taskConfigs.entrySet()) {
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("destination", e.getValue().getDestination());
            info.put("action", e.getValue().getAction());
            info.put("msgId", e.getValue().getMsgId());
            TaskRuntime rt = taskRuntimes.get(e.getKey());
            info.put("status", rt != null ? rt.status : STATUS_STOPPED);
            // 下次执行时间：cron 与固定间隔任务都在每次执行后刷新（见 scheduleCronTask / createTaskRunnable）
            Object nextDt;
            synchronized (e.getValue()) {
                nextDt = e.getValue().getParam("nextDatetime");
            }
            if (nextDt != null) info.put("nextDatetime", nextDt);
            info.put("executedCount", rt != null ? rt.executedCount.get() : 0);
            all.put(e.getKey(), info);
        }
        return createMsg().setParam("tasks", all);
    }

    private TLMsg doShutdown(TLMsg msg) {
        String taskId = msg.getStringParam(TASK_P_TASKID, null);
        if (taskId != null) {
            stopTask(taskId);
        } else {
            shutdownAllTasks();
        }
        return createMsg().setParam(RESULT, true);
    }

    // ======================== 核心调度方法 ========================

    /**
     * 启动任务（核心入口）
     */
    private synchronized void startTask(String taskId) {
        if (destroyed.get()) {
            putLog("模块已销毁，无法启动任务: " + taskId, LogLevel.WARN);
            return;
        }

        TLMsg config = taskConfigs.get(taskId);
        if (config == null) {
            putLog("任务配置不存在: " + taskId, LogLevel.ERROR);
            return;
        }

        // 如果已在运行，先停止
        if (isTaskRunning(taskId)) {
            stopTask(taskId);
        }

        // 移除旧的运行时状态
        taskRuntimes.remove(taskId);

        // 解析调度参数
        String cronExp = config.getStringParam(TASK_P_CRON, null);
        long delay = getLongParam(config, TASK_P_DELAYTIME, defaultDelay);
        long period = getLongParam(config, "period", defaultPeriod);
        int maxTimes = getIntParam(config, TASK_P_RUNTIMES, defaultMaxTimes);
        TimeUnit timeUnit = parseTimeUnit(config.getStringParam(TASK_P_TIMEUNIT, TASK_V_TIMEUNIT_S));

        // 计算初始延迟：统一先换算成毫秒，避免 begin(毫秒) 与 delay(timeUnit)、
        // cron 首次延迟(毫秒) 在调度器里被当成 timeUnit 解释（默认秒 → 放大 1000 倍）
        long initialDelayMs = timeUnit.toMillis(delay);
        String beginStr = config.getStringParam(TASK_P_BEGINTIME, null);
        if (beginStr != null) {
            try {
                long begin = Long.parseLong(beginStr);
                initialDelayMs = Math.max(0, begin - System.currentTimeMillis());
            } catch (NumberFormatException ignored) {}
        }

        // 下次执行时间（对外可见：getTask 摘要/详情都读 config 的 nextDatetime）
        long nextFire;

        ScheduledFuture<?> future = null;

        // 先登记运行时状态再调度：零延迟任务可能在 schedule 返回前就执行，
        // 旧实现先 schedule 后 put，runnable 看不到 runtime 直接 return（cron 因此不再续排）
        TaskRuntime rt = new TaskRuntime(taskId, config, null, STATUS_RUNNING);
        taskRuntimes.put(taskId, rt);

        if (cronExp != null && !cronExp.isEmpty()) {
            // Cron 模式：动态调度。
            // initialDelay 只在调用方**显式**给了 delay/begin 时才作为"首个触发提前量"——
            // 否则 defaultDelay(60s) 会漏进 initialDelay，取"较短者"后变成
            // "每次注册后约 1 分钟补跑一次"：schedule_task 的 cron 任务不带 delay，
            // 每次应用启动 runStartMsg 重新注册就多跑一次（2026-10-06 lunch_reminder 重复执行事故）
            boolean explicitFirst = config.getStringParam(TASK_P_DELAYTIME, null) != null
                    || config.getStringParam(TASK_P_BEGINTIME, null) != null;
            long cronInitialDelayMs = explicitFirst ? initialDelayMs : 0;
            future = scheduleCronTask(taskId, config, cronExp, cronInitialDelayMs, maxTimes, rt);
            if (future == null) {
                // 解析失败/永不触发：scheduleCronTask 已把 config 置 ERROR。
                // 不能继续登记 RUNNING（否则任务实际未调度、状态却显示运行中）
                if (taskRuntimes.get(taskId) == rt)
                    taskRuntimes.remove(taskId);
                return;
            }
            nextFire = nextCronFire(cronExp, config);
        } else {
            // 固定延迟模式：scheduleAtFixedRate 的 initialDelay 必须用 timeUnit
            if (period <= 0) period = 60;
            long fixedInitial = ceilToUnit(initialDelayMs, timeUnit);
            future = executor.scheduleAtFixedRate(
                    createTaskRunnable(taskId, config, maxTimes, rt),
                    fixedInitial, period, timeUnit
            );
            nextFire = System.currentTimeMillis() + initialDelayMs;
        }
        rt.future = future;

        // 若 runnable 抢先执行达到 maxTimes 已 stop/移除，这里不能把状态写回 RUNNING
        synchronized (config) {
            if (taskRuntimes.get(taskId) != rt) {
                config.setParam(TASK_P_STATUS, STATUS_STOPPED);
                config.removeParam("nextDatetime");
                return;
            }
            config.setParam(TASK_P_STATUS, STATUS_RUNNING);
        }
        putLog("任务 [" + taskId + "] 已启动" +
                (cronExp != null ? "，Cron: " + cronExp : "，周期: " + period + " " + timeUnit) +
                (maxTimes > 0 ? "，最多执行 " + maxTimes + " 次" : ""), LogLevel.INFO);

        // 仅在实际调度成功、且算出的是未来时间时对外暴露（cron 解析失败/永不触发时不留误导时间）
        synchronized (config) {
            if (future != null && nextFire > System.currentTimeMillis()) {
                config.setParam("nextDatetime", new Date(nextFire));
            } else {
                config.removeParam("nextDatetime");
            }
        }
    }

    /**
     * 取 cron 的下次触发时间；解析失败、或表达式已无后续触发点（next 为 null）时，
     * 沿用 config 中已有的 nextDatetime，仍无则用当前时间兜底。
     * 兜底值可能不晚于当前时间，由调用方 startTask 判断为未来时间后才对外暴露。
     */
    private long nextCronFire(String cronExp, TLMsg config) {
        long fallback = System.currentTimeMillis();
        try {
            CronExpression cron = new CronExpression(cronExp);
            Date next = cron.getTimeAfter(new Date());
            if (next != null) return next.getTime();
        } catch (ParseException ignored) {
        }
        Object nd;
        synchronized (config) {
            nd = config.getParam("nextDatetime");
        }
        if (nd instanceof Date) return ((Date) nd).getTime();
        return fallback;
    }

    /** 毫秒向上取整到 timeUnit（scheduleAtFixedRate 的 initialDelay 单位必须与 period 一致） */
    private static long ceilToUnit(long ms, TimeUnit unit) {
        if (ms <= 0) return 0;
        long unitMs = unit.toMillis(1);
        if (unitMs <= 1) return ms;
        return (ms + unitMs - 1) / unitMs;
    }

    /**
     * Cron 模式调度：首次延迟统一用毫秒（Quartz 的 firstExec 与 begin 都是毫秒），
     * 之后每次执行后由同一任务自己递归调度，不再经过全局 runCronCycle。
     */
    private ScheduledFuture<?> scheduleCronTask(String taskId, TLMsg config,
                                                String cronExp, long initialDelayMs,
                                                int maxTimes, TaskRuntime rt) {
        CronExpression cron;
        try {
            cron = new CronExpression(cronExp);
        } catch (ParseException e) {
            putLog("Cron 表达式解析失败: " + cronExp, LogLevel.ERROR);
            config.setParam(TASK_P_STATUS, STATUS_ERROR);
            return null;
        }

        // 计算首次执行时间
        Date now = new Date();
        Date firstExec = cron.getTimeAfter(now);
        if (firstExec == null) {
            putLog("Cron 表达式永远不会触发: " + cronExp, LogLevel.ERROR);
            config.setParam(TASK_P_STATUS, STATUS_ERROR);
            return null;
        }

        long firstDelayMs = Math.max(0, firstExec.getTime() - System.currentTimeMillis());
        if (initialDelayMs > 0 && initialDelayMs < firstDelayMs) {
            firstDelayMs = initialDelayMs;
        }
        return scheduleCronRunnable(taskId, config, cron, firstDelayMs, maxTimes, rt);
    }

    /**
     * 调度一次 cron 执行；执行完成后为**同一个 taskId** 计算下一次并递归调度。
     * 相比旧 runCronCycle "遍历取第一个 cron 任务"，多 cron 任务各自续跑、不会互相覆盖/重复。
     */
    private ScheduledFuture<?> scheduleCronRunnable(String taskId, TLMsg config, CronExpression cron,
                                                    long delayMs, int maxTimes, TaskRuntime expectedRt) {
        return executor.schedule(() -> {
            // 只认创建这条调度链时的 runtime：stop 后立即 start 会换新 runtime，
            // 旧链执行时不能操作新 runtime（否则重复执行/错误增计数）
            if (expectedRt == null || taskRuntimes.get(taskId) != expectedRt
                    || !STATUS_RUNNING.equals(expectedRt.status))
                return;
            if (maxTimes > 0 && expectedRt.executedCount.get() >= maxTimes) {
                stopTask(taskId);
                return;
            }

            try {
                boolean delivered = executeTask(taskId, config);
                Date execTime = new Date();
                if (delivered) {
                    int executed = expectedRt.executedCount.incrementAndGet();
                    expectedRt.lastExecuteTime = execTime;
                    if (maxTimes > 0 && executed >= maxTimes) {
                        // 达到次数上限：立即收口，不再计算/公开下一次时间，也不再续排（旧实现要等下一次 cron 触发才停）
                        putLog("任务 [" + taskId + "] 达到执行次数上限 " + maxTimes + "，自动停止", LogLevel.INFO);
                        stopTask(taskId);
                        return;
                    }
                } else {
                    // 未投递成功不计执行次数，但周期任务仍应继续安排下一次（修复 destination 后能继续）
                    putLog("任务 [" + taskId + "] 本次未投递成功（缺少 destination），不计执行次数",
                            LogLevel.WARN, "scheduleCronRunnable");
                }

                // 计算下一次执行时间
                Date next = cron.getTimeAfter(delivered ? expectedRt.lastExecuteTime : execTime);
                if (next == null) {
                    putLog("任务 [" + taskId + "] 已完成所有调度", LogLevel.INFO);
                    stopTask(taskId);
                    return;
                }
                expectedRt.nextExecuteTime = next;
                synchronized (config) {
                    config.setParam("nextDatetime", next);
                }

                // 同一任务自调度下一次；future 回写到 runtime，stop/reload 时能 cancel 掉。
                if (taskRuntimes.get(taskId) == expectedRt && STATUS_RUNNING.equals(expectedRt.status)) {
                    long nextDelayMs = Math.max(cronCheckInterval, next.getTime() - System.currentTimeMillis());
                    ScheduledFuture<?> nextFuture =
                            scheduleCronRunnable(taskId, config, cron, nextDelayMs, maxTimes, expectedRt);
                    expectedRt.future = nextFuture;
                }

            } catch (Exception e) {
                handleTaskError(taskId, e);
            }
        }, Math.max(0, delayMs), TimeUnit.MILLISECONDS);
    }

    // ======================== 任务执行 ========================

    /**
     * 创建任务执行 Runnable
     */
    private Runnable createTaskRunnable(String taskId, TLMsg config, int maxTimes, TaskRuntime expectedRt) {
        return () -> {
            if (expectedRt == null || taskRuntimes.get(taskId) != expectedRt
                    || !STATUS_RUNNING.equals(expectedRt.status))
                return;
            if (maxTimes > 0 && expectedRt.executedCount.get() >= maxTimes) {
                putLog("任务 [" + taskId + "] 达到执行次数上限 " + maxTimes + "，自动停止", LogLevel.INFO);
                stopTask(taskId);
                return;
            }

            try {
                boolean delivered = executeTask(taskId, config);
                if (delivered) {
                    int executed = expectedRt.executedCount.incrementAndGet();
                    expectedRt.lastExecuteTime = new Date();
                    if (maxTimes > 0 && executed >= maxTimes) {
                        // 固定周期任务达到次数上限：立即停止并取消后续调度（不再等下一周期唤醒）
                        putLog("任务 [" + taskId + "] 达到执行次数上限 " + maxTimes + "，自动停止", LogLevel.INFO);
                        stopTask(taskId);
                        return;
                    }
                } else {
                    putLog("任务 [" + taskId + "] 本次未投递成功（缺少 destination），不计执行次数",
                            LogLevel.WARN, "createTaskRunnable");
                }
                // 若本轮执行期间任务被 stop/restart（runtime 已换），旧调度不能再改新 runtime/config
                if (taskRuntimes.get(taskId) != expectedRt || !STATUS_RUNNING.equals(expectedRt.status))
                    return;
                // 下次执行时间 = 本次执行时刻 + 周期（固定间隔任务本轮执行完才刷新）；
                // 仅当任务还会继续执行时刷新（达到次数上限的最后一轮不刷新，避免出现幽灵下次时间）
                if (maxTimes <= 0 || expectedRt.executedCount.get() < maxTimes) {
                    long period = getLongParam(config, "period", defaultPeriod);
                    if (period <= 0) period = 60;
                    TimeUnit unit = parseTimeUnit(config.getStringParam(TASK_P_TIMEUNIT, TASK_V_TIMEUNIT_S));
                    long periodMs = TimeUnit.MILLISECONDS.convert(period, unit);
                    synchronized (config) {
                        // 固定周期：以上一次排期时刻为基准 + period（固定速率），避免"当前时间+period"
                        // 逐轮累积执行耗时漂移；上次排期缺失/过期太久则退回当前时间
                        long now = System.currentTimeMillis();
                        long base = now;
                        Object prev = config.getParam("nextDatetime");
                        long prevMs = -1L;
                        if (prev instanceof Date) prevMs = ((Date) prev).getTime();
                        else if (prev instanceof Number) prevMs = ((Number) prev).longValue();
                        if (prevMs > 0 && prevMs + periodMs > now - periodMs)
                            base = prevMs;
                        config.setParam("nextDatetime", new Date(base + periodMs));
                    }
                }
            } catch (Exception e) {
                handleTaskError(taskId, e);
            }
        };
    }

    /**
     * 执行实际任务；返回是否成功投递（缺少 destination 返回 false，不计执行次数）
     */
    private boolean executeTask(String taskId, TLMsg config) {
        TLMsg taskMsg = createMsg();
        taskMsg.copyFrom(config);

        // 移除调度控制参数
        taskMsg.removeParam(TASK_P_TASKID);
        taskMsg.removeParam(TASK_P_DELAYTIME);
        taskMsg.removeParam(TASK_P_BEGINTIME);
        taskMsg.removeParam(TASK_P_RUNTIMES);
        taskMsg.removeParam(TASK_P_STATUS);
        taskMsg.removeParam(TASK_P_TIMEUNIT);
        taskMsg.removeParam(TASK_P_CRON);
        // 其余调度内部字段（固定周期配置/上次排期/上次执行时刻）不能泄漏给业务模块
        taskMsg.removeParam("period");
        taskMsg.removeParam("nextDatetime");
        taskMsg.removeParam("datetime");

        // 设置执行元数据
        taskMsg.setParam("execDatetime", new Date());
        taskMsg.setParam("execTimes", getExecutedCount(taskId) + 1);

        // 无 destination 时 getMsg 会按"发给自己"处理，业务 action 落到 default 被静默丢弃
        String destination = taskMsg.getDestination();
        if (destination == null || destination.isEmpty()) {
            putLog("定时任务缺少 destination，无法投递: " + taskId, LogLevel.ERROR);
            return false;
        }

        // destination 配错时框架默认会 shutdown(-1) 停掉整个应用：给任务消息加忽略标记，
        // 未知模块只 WARN 跳过（配错 destination 只影响该任务，不能打崩宿主）
        taskMsg.setSystemParam(IGNOREMODULEISNULL, true);
        // 发送消息执行任务（使用非阻塞方式，防止任务阻塞调度）；
        // TLBaseModule.getMsg 会按 taskMsg.destination 转发到目标模块
        putMsgNoWait(this, taskMsg);

        putLog("任务 [" + taskId + "] 执行中，第 " + (getExecutedCount(taskId) + 1) + " 次",
                LogLevel.DEBUG);
        return true;
    }

    // ======================== 任务管理 ========================

    private synchronized void stopTask(String taskId) {
        TaskRuntime rt = taskRuntimes.get(taskId);
        if (rt == null) return;

        rt.stop(true);
        TLMsg config = taskConfigs.get(taskId);
        if (config != null) {
            synchronized (config) {
                config.setParam(TASK_P_STATUS, STATUS_STOPPED);
                config.setParam("datetime", new Date());
                config.removeParam("nextDatetime");
            }
        }
        taskRuntimes.remove(taskId);
        putLog("任务 [" + taskId + "] 已停止，共执行 " + rt.executedCount.get() + " 次", LogLevel.INFO);
    }

    private void stopAllTasks() {
        for (String taskId : new ArrayList<>(taskRuntimes.keySet())) {
            stopTask(taskId);
        }
        putLog("所有任务已停止", LogLevel.INFO);
    }

    private void shutdownAllTasks() {
        for (String taskId : new ArrayList<>(taskRuntimes.keySet())) {
            TaskRuntime rt = taskRuntimes.get(taskId);
            if (rt != null) {
                rt.stop(true);
                TLMsg config = taskConfigs.get(taskId);
                if (config != null) {
                    config.setParam(TASK_P_STATUS, STATUS_STOPPED);
                    config.setParam("datetime", new Date());
                    config.removeParam("nextDatetime");
                }
            }
            taskRuntimes.remove(taskId);
        }
        putLog("所有任务已关闭", LogLevel.INFO);
    }

    private void restartTask(String taskId) {
        stopTask(taskId);
        // 重置配置状态
        TLMsg config = taskConfigs.get(taskId);
        if (config != null) {
            config.setParam(TASK_P_STATUS, STATUS_INIT);
        }
        startTask(taskId);
        putLog("任务 [" + taskId + "] 已重启", LogLevel.DEBUG);
    }

    private void handleTaskError(String taskId, Exception e) {
        putLog("任务 [" + taskId + "] 执行异常: " + e.getMessage(), LogLevel.ERROR);
        putLog(e, LogLevel.ERROR, "taskError");

        TLMsg config = taskConfigs.get(taskId);
        if (config != null) {
            config.setParam(TASK_P_STATUS, STATUS_ERROR);
            config.setParam("error", e.getMessage());
            config.setParam("errorTime", new Date());
            config.removeParam("nextDatetime");
        }

        TaskRuntime rt = taskRuntimes.get(taskId);
        if (rt != null) {
            rt.error(e.getMessage());
            // 保留该条目用于 getTask 查询 error 状态/lastError/executedCount（每个 taskId 仅一条，
            // 数量按任务数有界；unregister/stop/destroy 时移除）。异常后取消后续调度（失败即停）。
        }
        // 现状设计：任务异常后状态置 ERROR 并取消后续调度（失败即停），需要用户手动重启
    }

    // ======================== 辅助方法 ========================

    private boolean isTaskRunning(String taskId) {
        TaskRuntime rt = taskRuntimes.get(taskId);
        return rt != null && rt.isRunning();
    }

    private int getExecutedCount(String taskId) {
        TaskRuntime rt = taskRuntimes.get(taskId);
        return rt != null ? rt.executedCount.get() : 0;
    }

    private synchronized String generateTaskId(TLMsg config) {
        String taskId = config.getStringParam(TASK_P_TASKID, null);
        if (taskId != null && !taskId.isEmpty()) return taskId;

        String dest = config.getDestination();
        if (dest == null || dest.isEmpty()) dest = "unknown";

        String action = config.getAction();
        String msgId = config.getMsgId();

        if (action != null && !action.isEmpty()) {
            taskId = dest + "_" + action;
        } else if (msgId != null && !msgId.isEmpty()) {
            taskId = dest + "_" + msgId;
        } else {
            taskId = dest + "_" + System.currentTimeMillis();
        }

        // 去重：撞名加时间戳后缀后仍需复查（同毫秒内多次生成会再次撞名）
        if (taskConfigs.containsKey(taskId) || taskRuntimes.containsKey(taskId)) {
            String base = taskId + "_" + System.currentTimeMillis();
            taskId = base;
            int seq = 1;
            while (taskConfigs.containsKey(taskId) || taskRuntimes.containsKey(taskId)) {
                taskId = base + "_" + seq++;
            }
        }
        return taskId;
    }

    private long getLongParam(TLMsg msg, String key, long defaultValue) {
        // 不能只用 getStringParam：调用方（LLM/JSON）传 Number 时会被当成缺失，配置静默失效
        Object v = msg.getParam(key);
        if (v == null) return defaultValue;
        if (v instanceof Number) return ((Number) v).longValue();
        try { return Long.parseLong(String.valueOf(v).trim()); }
        catch (NumberFormatException e) { return defaultValue; }
    }

    private int getIntParam(TLMsg msg, String key, int defaultValue) {
        Object v = msg.getParam(key);
        if (v == null) return defaultValue;
        if (v instanceof Number) return ((Number) v).intValue();
        try { return Integer.parseInt(String.valueOf(v).trim()); }
        catch (NumberFormatException e) { return defaultValue; }
    }

    private TimeUnit parseTimeUnit(String unit) {
        if (unit == null) return TimeUnit.SECONDS;
        switch (unit) {
            case TASK_V_TIMEUNIT_MS: return TimeUnit.MILLISECONDS;
            case TASK_V_TIMEUNIT_S:  return TimeUnit.SECONDS;
            case TASK_V_TIMEUNIT_M:  return TimeUnit.MINUTES;
            case TASK_V_TIMEUNIT_H:  return TimeUnit.HOURS;
            default:                 return TimeUnit.SECONDS;
        }
    }

    // ======================== 内部配置类 ========================

    protected class myConfig extends TLModuleConfig {
        private ArrayList<TLMsg> taskMsgTable;

        public myConfig() { super(); }
        public myConfig(String configFile, String configDir) { super(configFile, configDir); }

        public ArrayList<TLMsg> getTaskMsgTable() { return taskMsgTable; }

        @Override
        protected void myConfig(XmlPullParser xpp) {
            super.myConfig(xpp);
            try {
                if (xpp.getName().equals("taskMsgTable")) {
                    taskMsgTable = getMsgList(xpp, "taskMsgTable");
                }
            } catch (Throwable t) {
                putLog("解析 taskMsgTable 异常: " + t, LogLevel.WARN);
            }
        }
    }
}