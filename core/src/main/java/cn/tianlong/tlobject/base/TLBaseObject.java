package cn.tianlong.tlobject.base;

import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.utils.TLDataUtils;
import cn.tianlong.tlobject.utils.TLMsgUtils;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static java.lang.Thread.sleep;

/**
 * 创建日期：2018/3/4 on 8:46
 * 描述:
 * 作者:tianlong
 */

public abstract class TLBaseObject implements IObject ,TLParamString{
    protected String name;
    public TLBaseObject() {
         name=getClass().getSimpleName();
    }
    public TLBaseObject(String name )
    {
        this.name=name ;
    }

    public TLMsg createMsg(){
        TLMsg cmsg =new TLMsg() ;
        cmsg.setSource(name);
        return  cmsg ;
    }
    public String getName() {
        return name;
    }
    public TLMsg putMsg(IObject toWho, TLMsg msg) {
        msg.setPrevious(name);
        if (msg.getWaitFlag()==true)
            return toWho.getMsg(this, msg);
        else
        {
            // 不修改调用方消息的 waitFlag：异步执行使用 ThreadTask 内的副本，
            // 调用方循环复用同一 msg 时不会从第二次起悄悄退化成同步等待
            if (msg.systemParamIsNull(TASKWAITTIME))
                return  putMsgNoWait( toWho, msg) ;
            int waitTime = TLDataUtils.getIntParam(msg.getSystemParam(TASKWAITTIME),0) ;
            TLMsg returnMsg =  putMsgNoWait( toWho, msg) ;
            // 提交失败（线程池已关闭/目标模块不可用等）返回 null：不能把"没有结果"
            // 当成功交给调用方，统一按未完成语义打标记（与超时/join 超时路径一致）。
            if (returnMsg == null)
                return createMsg().setParam(TASKRESULTTIMEOUT, true);
            // IFTASKJOIN（join 后直接返回结果）等同步路径没有 THREADPOOL_TASK，
            // 继续等待会白等到超时，waitTime=0 时更是约 24 天。
            Object taskObj = returnMsg.getParam(THREADPOOL_TASK);
            if (!(taskObj instanceof ThreadTask))
                return returnMsg;
            ThreadTask threadTask = (ThreadTask) taskObj;
            // 用 latch 等完成，而不是 sleep + 让 ThreadTask 在完成时 interrupt 调用方：
            // 超时返回后任务才完成的话，遗留的 interrupt 会打在调用方后续的 IO/锁上。
            // ThreadTask.finally 必 countDown（含异常路径），setDoneSignal 兜底"先完成、后挂 latch"。
            CountDownLatch latch = new CountDownLatch(1);
            threadTask.setDoneSignal(latch);
            try {
                if (waitTime > 0)
                    latch.await(waitTime, TimeUnit.MILLISECONDS);
                else
                    latch.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();   // 恢复中断标志，交由上层决定是否退出
            }
            if (threadTask.isThreadOver())
                return threadTask.getResult();
            // 超时/外部中断：任务可能仍在跑，不返回半成品
            return createMsg().setParam(TASKRESULTTIMEOUT,true);
        }
    }
    /**  异步put****/
    public TLMsg putMsgNoWait(IObject toWho,TLMsg msg){
        ThreadTask threadTask=  new ThreadTask(this, toWho, msg, this);
        if(TLDataUtils.parseBoolean(msg.getSystemParam(IFTASKDEAMON),false)==true)
            threadTask.setDaemon(true);
        Object exceptionHandler = msg.getSystemParam(EXCEPTIONHANDLER);
        if(exceptionHandler instanceof Thread.UncaughtExceptionHandler)
            threadTask.setUncaughtExceptionHandler((Thread.UncaughtExceptionHandler) exceptionHandler);
        threadTask.start();
        if(TLDataUtils.parseBoolean(msg.getSystemParam(IFTASKJOIN),false)==true)
        {
             try {
                long joinTime =TLDataUtils.parseLong(msg.getSystemParam(JOINTIME),0L);
                if(joinTime >0L)
                    threadTask.join(joinTime);
               else
                   threadTask.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            // join 超时/被中断时线程可能仍在跑，getResult() 还是 null。与 putMsg 的等待路径保持一致：
            // 用 TASKRESULTTIMEOUT 标记"没等到"，调用方才能区分超时和任务真的无结果。
            if (threadTask.isThreadOver())
                return threadTask.getResult() ;
            return createMsg().setParam(TASKRESULTTIMEOUT, true);
        }
        else
           return createMsg().setParam(THREADPOOL_TASK,threadTask);
    }

   protected static class ThreadTask extends Thread{
        /** 构造/发送者：原非静态内部类的外层对象，用于回送 taskResult 与解析模块名 */
        private final TLBaseObject owner;
        private IObject toWho ;
        private IObject fromWho ;
        private TLMsg msg;
        private TLMsg returnMsg;
        /** 调用方传入的原始消息：仅用于回填 TASKRESULT 结果与一次性参数清理 */
        private TLMsg callerMsg;
        private TLMsg exceptionMsg ;
        private TLMsg taskResultMsg ;
        private IObject taskResultFor ;
        private  Object taskSessionData ;
        private String taskResultAction ;
        /** 真正终止（仅在 run() 的 finally 中置位）；等待方据此判定任务结束 */
        protected volatile boolean isThreadOver =false ;
        /** 已请求取消：阻止尚未开始/后续步骤继续执行；不等于任务已终止 */
        protected volatile boolean cancelRequested =false ;
        protected Boolean ifTaskResult =false ;
        /** 等待方在 putMsg 返回后挂上；volatile 保证任务线程在 finally 一定能看到（可见性配对 isThreadOver） */
        private volatile CountDownLatch doneSignal;
        /** 暂停标志，pauseTask() 置 true，resumeTask() 置 false */
        volatile boolean paused = false;
        /** 暂停等待锁 */
        final Object pauseLock = new Object();
        /** 实际执行 run() 的线程：直接 start() 时是 this；线程池路径（run() 被池 worker 调用）是池 worker。
         *  interrupt() 必须转发到这里——否则打断的是从未 start() 的 ThreadTask 空壳（2026-10-22 僵尸续跑根因） */
        private volatile Thread executingThread;
        /** run() 开始前收到的中断请求（池任务排队/启动竞态），由 run() 转交给实际 worker */
        private volatile boolean interruptRequested;
        /** 当前线程正在执行的 ThreadTask，供模块内部检查暂停状态 */
        static final ThreadLocal<ThreadTask> currentTask = new ThreadLocal<>();
        public ThreadTask(TLBaseObject owner, IObject toWho ,TLMsg msg,IObject fromWho){
            this.owner = owner;
            this.toWho=toWho;
            this.fromWho=fromWho;
            this.callerMsg = msg;
            // 执行使用独立副本：避免就地改写调用方消息（waitFlag/destination/previous/
            // 一次性系统参数），调用方可以在异步发送后安全复用同一消息对象。
            TLMsg execMsg = new TLMsg();
            execMsg.copyFromWithChain(msg);
            execMsg.setWaitFlag(true);
            this.msg = execMsg;
            // XML 配置的值只能是字符串，强转会在 ThreadTask 构造期抛 CCE；
            // 类型不对按"未配置"处理
            Object exceptionObj = execMsg.getSystemParam(EXCEPTIONMSG);
            exceptionMsg = exceptionObj instanceof TLMsg ? (TLMsg) exceptionObj : null;
            Object taskResultForObj = execMsg.getAndRemoveSystemParam(TASKRESULTFOR);
            if (taskResultForObj instanceof IObject) {
                taskResultFor = (IObject) taskResultForObj;
            } else if (taskResultForObj instanceof String && owner instanceof TLBaseModule) {
                // 直接走 TLBaseObject.putMsgNoWait 时 TASKRESULTFOR 可能是配置里的模块名字符串；
                // TLBaseModule.putMsgNoWait 已提前解析，这里兜底普通 TLBaseObject 路径
                String targetName = (String) taskResultForObj;
                Object resolved = ((TLBaseModule) owner).getModule(targetName);
                taskResultFor = resolved instanceof IObject ? (IObject) resolved : null;
            } else {
                taskResultFor = null;
            }
            Object traObj = execMsg.getAndRemoveSystemParam(TASKRESULTACTION);
            taskResultAction = traObj instanceof String ? (String) traObj
                    : (traObj == null ? null : String.valueOf(traObj));
            if(taskResultAction==null) {
                Object trmObj = execMsg.getAndRemoveSystemParam(TASKRESULTMSG);
                if (trmObj instanceof TLMsg)
                    taskResultMsg = (TLMsg) trmObj;
                else if (trmObj instanceof String && !((String) trmObj).trim().isEmpty())
                    taskResultMsg = TLMsgUtils.strToMsg(((String) trmObj).trim());
                else
                    taskResultMsg = null;
            }
            if(!execMsg.systemParamIsNull(IFTASKRESULT))
               ifTaskResult = TLDataUtils.parseBoolean(execMsg.getAndRemoveSystemParam(IFTASKRESULT),false);
            taskSessionData=  execMsg.getSystemParam(TASKRESESSIONDATA);
            // 一次性参数从调用方消息同步移除（保持旧行为：发送即消费）
            if (callerMsg != null && callerMsg != execMsg) {
                callerMsg.removeSystemParam(TASKRESULTFOR);
                callerMsg.removeSystemParam(TASKRESULTACTION);
                callerMsg.removeSystemParam(TASKRESULTMSG);
                callerMsg.removeSystemParam(IFTASKRESULT);
                // 超时/延迟也必须在构造时（副本复制完成后）同步消费，
                // 否则异步发送后立即复用原消息会复制到旧值或丢失值
                callerMsg.removeSystemParam(TASKTIMEOUT);
                callerMsg.removeSystemParam(TASKDELAYTIME);
            }
        }

        /** 兼容旧 3 参构造（owner 默认取 fromWho 为 TLBaseObject 时） */
        public ThreadTask(IObject toWho ,TLMsg msg,IObject fromWho){
            this(fromWho instanceof TLBaseObject ? (TLBaseObject) fromWho : null, toWho, msg, fromWho);
        }

       /** 共享 worker 线程池，daemon 线程，供超时 task 的 getMsg 外包执行 */
       private static final ExecutorService timeoutWorkerPool =
               Executors.newCachedThreadPool(r -> {
                   Thread t = new Thread(r, "task-timeout-worker");
                   t.setDaemon(true);
                   return t;
               });

       private void sendTaskResult(IObject target, TLMsg result) {
           if (target == null || result == null)
               return;
           if (owner != null)
               owner.putMsg(target, result);
           else if (fromWho != null)
               fromWho.putMsg(target, result);
           else
               target.getMsg(null, result);
       }

       public void run() {
           currentTask.set(this);
           executingThread = Thread.currentThread();
           if (interruptRequested) {           // run() 之前到达的 interrupt()：转交给实际 worker
               interruptRequested = false;
               executingThread.interrupt();
           }
           Object timeoutObj = msg.getAndRemoveSystemParam(TASKTIMEOUT);
           // XML/CLI 来的参数是 String（strToMsg 不做类型转换）；只认 Number 会让
           // "taskTimeout=5000" 这类配置静默失效
           int timeout = TLDataUtils.getIntParam(timeoutObj, 0);
           try{
               // 暂停检查点 1 — 执行前
               checkPause();
               if (isThreadOver || cancelRequested) return;

               // 核心执行：有超时则用 Future 外包给共享线程池，当前线程限时等待
               if (timeout > 0) {
                   final int timeoutMs = timeout;
                   Future<TLMsg> future = timeoutWorkerPool.submit(() -> {
                       currentTask.set(this);
                       try { return doExecute(timeoutMs); } finally { currentTask.remove(); }
                   });
                   try {
                       returnMsg = future.get(timeout, TimeUnit.MILLISECONDS);
                   } catch (java.util.concurrent.TimeoutException e) {
                       future.cancel(true);
                       returnMsg = new TLMsg().setParam(TASKTIMEOUT, true);
                   } catch (InterruptedException e) {
                       // 外部 interrupt() 打断的是 run() 所在的外包线程，真正执行任务的
                       // 是 timeoutWorkerPool 的 worker——不取消 future 的话 worker 会
                       // 继续跑完，带 TASKTIMEOUT 的工具/任务的"停止"形同虚设。
                       future.cancel(true);
                       throw e;
                   }
               } else {
                   returnMsg = doExecute(0);
               }

               if(ifTaskResult) {
                   TLMsg resultTarget = callerMsg != null ? callerMsg : msg;
                   resultTarget.setSystemParam(TASKRESULT, returnMsg);
               }
               if(taskResultFor !=null)
               {
                   if(taskResultMsg ==null)
                   {
                       if(returnMsg==null)
                           returnMsg =new TLMsg();
                       returnMsg.setAction(taskResultAction);
                       if(taskSessionData!=null)
                           returnMsg.setSystemParam(TASKRESESSIONDATA,taskSessionData);
                       sendTaskResult(taskResultFor, returnMsg);
                   }
                   else
                   {
                       if(returnMsg!=null)
                          taskResultMsg.addArgs(returnMsg.getArgs());
                       if(taskSessionData!=null)
                          taskResultMsg.setSystemParam(TASKRESESSIONDATA,taskSessionData);
                       sendTaskResult(taskResultFor, taskResultMsg);
                   }
               }
           } catch (Exception e) {
               if(exceptionMsg!=null )
                   fromWho.getMsg(this,exceptionMsg.setParam("exception",e));
               else if (fromWho instanceof TLBaseModule) {
                   // 未配置 EXCEPTIONMSG 时异常此前被完全吞掉（任务结果恒为 null，调用方
                   // 只看到"无结果"）。至少落日志，保留可诊断性；日志自身失败也不能
                   // 再抛出打断任务收尾。
                   try {
                       ((TLBaseModule) fromWho).putLog(e, LogLevel.ERROR, "threadTask");
                   } catch (Throwable logFail) {
                       e.printStackTrace();
                   }
               } else
                   e.printStackTrace();
           } finally {
               // 异常路径也必须标记结束：否则等待方（latch / 旧 sleep 逻辑）永远等不到完成信号。
               isThreadOver = true;
               currentTask.remove();
               executingThread = null;
               if (doneSignal != null)
                   doneSignal.countDown();
           }
       }

       /**
        * 线程池路径下 run() 跑在池 worker 上，ThreadTask 自身从未 start()——默认 interrupt()
        * 只会打断空壳对象，池 worker 收不到任何信号。有实际执行线程时转发给它；尚未开始
        * 执行则记下请求，由 run() 开始处转交。
        */
       @Override
       public void interrupt() {
           Thread runner = executingThread;
           if (runner != null && runner != this) {
               runner.interrupt();
               return;
           }
           if (runner == null && !isThreadOver && !cancelRequested)
               interruptRequested = true;
           super.interrupt();
       }

       /** 与 interrupt() 对称：查询实际执行线程的中断状态 */
       @Override
       public boolean isInterrupted() {
           Thread runner = executingThread;
           if (runner != null && runner != this)
               return runner.isInterrupted();
           return super.isInterrupted();
       }

       private TLMsg doExecute(int timeoutMs) throws InterruptedException {
           long startTime = System.currentTimeMillis();
           TLMsg result;
           if (cancelRequested || isThreadOver) return new TLMsg();
           if (msg.systemParamIsNull(TASKDELAYTIME))
               result = toWho.getMsg(fromWho, msg);
           else {
               // TASKDELAYTIME 可能来自 XML/JSON（String/Long/Double），直接 (int) 强转会 CCE；
               // 非数字值按 0 处理（不阻塞），与"没设延迟"语义一致。
               int time;
               try {
                   time = TLDataUtils.parseInt(msg.getAndRemoveSystemParam(TASKDELAYTIME), 0);
               } catch (NumberFormatException e) {
                   time = 0;
               }
               if (time > 0)
                   sleep(time);
               // 暂停检查点 2 — 延迟后执行前
               checkPause();
               if (isThreadOver || cancelRequested) return new TLMsg();
               result = toWho.getMsg(fromWho, msg);
           }
           // 即使 getMsg 正常返回，只要超过时限就标记超时（解决工作在超时边界刚好完成的问题）
           if (timeoutMs > 0 && System.currentTimeMillis() - startTime > timeoutMs)
               return new TLMsg().setParam(TASKTIMEOUT, true);
           return result;
       }
       public TLMsg getResult(){
          return returnMsg ;
        }
       public boolean isThreadOver(){
           return isThreadOver ;
       }
       public void setDoneSignal(CountDownLatch latch) {
           this.doneSignal = latch;
           // 任务可能在挂上 latch 之前就已结束：putMsg 返回时线程已经 start()，短任务
           // （或 IFTASKJOIN 同步路径）可能跑完 run() 的 finally 时 doneSignal 还是 null，
           // 之后挂上的 latch 就永远等不到 countDown（waitTime=0 时永久挂起）。
           // isThreadOver 只在 run() finally 置位，这里补一次倒计数；重复 countDown 无害。
           if (isThreadOver)
               latch.countDown();
       }
       /**
        * 暂停检查点 — 若当前任务被暂停则阻塞等待，直到 resume 或 cancel
        */
       private void checkPause() {
           synchronized (pauseLock) {
               while (paused && !isThreadOver) {
                   try {
                       pauseLock.wait(1000);
                   } catch (InterruptedException e) {
                       Thread.currentThread().interrupt();
                       break;
                   }
               }
           }
       }
       /** 暂停当前任务 */
       public void pauseTask() { paused = true; }
       /** 恢复当前任务 */
       public void resumeTask() {
           paused = false;
           synchronized (pauseLock) { pauseLock.notifyAll(); }
       }
       /** 查询是否已暂停 */
       public boolean isPaused() { return paused; }
       /**
        * 请求取消任务：置取消标记、唤醒暂停，并把中断转发到实际执行线程（含超时外包 worker）。
        * 不在这里把任务标记为已结束（isThreadOver）也不提前释放等待方——任务可能仍在执行，
        * 真正终止只在 run() 的 finally 中标记并触发 doneSignal。
        */
       public void cancelTask() {
           cancelRequested = true;
           resumeTask();
           interrupt();
       }
       /** 是否已请求取消（可能尚未真正终止） */
       public boolean isCancelRequested() {
           return cancelRequested;
       }
       /** 获取当前线程正在执行的 ThreadTask（供模块内部检查暂停状态） */
       public static ThreadTask current() { return currentTask.get(); }
       /**
        * 模块内部暂停检查点 — 一行调用即可。
        * 若当前线程跑在 ThreadTask 里且该任务已被暂停，则阻塞直到 resume 或 cancel。
        * 未跑在 ThreadTask 里（比如同步调用路径）则直接返回，不做任何事。
        */
       public static void checkPauseHere() {
           ThreadTask task = currentTask.get();
           if (task == null) return;
           synchronized (task.pauseLock) {
               while (task.paused && !task.isThreadOver) {
                   try {
                       task.pauseLock.wait(1000);
                   } catch (InterruptedException e) {
                       Thread.currentThread().interrupt();
                       break;
                   }
               }
           }
       }
       /** 当前线程的 ThreadTask 是否已被取消 */
       public static boolean isCurrentCancelled() {
           ThreadTask task = currentTask.get();
           return task != null && (task.cancelRequested || task.isThreadOver);
       }
    }
}
