package cn.tianlong.tlobject.modules;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static java.lang.Thread.sleep;

/**
 * 创建日期：2018/4/23 on 21:00
 * 描述:
 * 作者:tianlong
 */
/**
 消息阻塞序列
 */

public   class TLMsgBlockingQueue extends TLBaseModule {
    protected String threadPoolName =DEFAULTTHREADPOOL;
    /** 是否显式配置了 threadPoolName（true 才沿用池内 worker；否则用自有 daemon 线程） */
    protected boolean threadPoolConfigured = false;
    protected int  maxNumbs=100;
    protected int  taskNumbs=10;
    protected LinkedBlockingQueue<TLMsg> msgQueue ;
    protected volatile boolean running = true;
    /** autoTask 的 worker 线程：destroy 时主动 interrupt，否则会永久挂在 poll/take 上 */
    protected final CopyOnWriteArrayList<Thread> workers = new CopyOnWriteArrayList<>();
    public TLMsgBlockingQueue(){
        super();
    }
    public TLMsgBlockingQueue(String name ){
        super(name);
    }
    public TLMsgBlockingQueue(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }
    @Override
    protected void initProperty(){
        super.initProperty();
        if(params!=null) {
            if (params.get("maxNumbs") != null)
                maxNumbs = Integer.parseInt(params.get("maxNumbs"));
            if ( params.get("taskNumbs") != null)
                taskNumbs = Integer.parseInt(params.get("taskNumbs"));
            if ( params.get("threadPoolName") != null) {
                threadPoolName = params.get("threadPoolName");
                threadPoolConfigured = true;
            }
        }
    }
    @Override
    protected TLBaseModule init() {
        // 重复 init：先收口旧 worker，避免新旧两批同时消费同一队列
        stopWorkers();
        running = true;
        // 保留已入队未消费的消息：重复 init 不能静默丢弃队列内容
        if (msgQueue == null)
            msgQueue = new LinkedBlockingQueue<TLMsg>(maxNumbs) ;
        if (threadPoolConfigured) {
            // 显式指定线程池才走池内 worker（调用方需保证池容量 ≥ taskNumbs）
            for (int i =0 ;i < taskNumbs ;i ++)
            {
                TLMsg msg =createMsg().setAction("autoTask").setWaitFlag(false)
                        .setSystemParam(INTHREADPOOL,true).setSystemParam(THREADPOOLNAME,threadPoolName);
                putMsg(this,msg) ;
            }
        } else {
            // 默认不再占用共享线程池：taskNumbs 个常驻 poll 循环会占满默认池
            // （poolSize=5 < 默认 taskNumbs=10），其他异步任务全部饿死。
            // 改用模块自有的 daemon 线程，destroy 时统一 interrupt。
            for (int i = 0; i < taskNumbs; i++) {
                Thread worker = new Thread(() -> autoTask(null, null),
                        name + "-queue-worker-" + i);
                worker.setDaemon(true);
                workers.add(worker);
                worker.start();
            }
        }
        return this ;
    }

    /** 停止现有 worker（重复 init 前调用）。 */
    private void stopWorkers() {
        for (Thread t : workers)
            t.interrupt();
        workers.clear();
    }

    @Override
    protected TLMsg destroy(Object fromWho, TLMsg msg) {
        running = false;
        // 主动唤醒阻塞在 poll/take 的 worker（共享线程池不一定会替本模块中断它们）
        for (Thread t : workers) t.interrupt();
        return super.destroy(fromWho, msg);
    }
    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg=null;
        switch (msg.getAction()) {
            case "beforeModuleAction":
                return beforeModuleAction(fromWho,msg);
            case "addMsgInQueue":
                returnMsg= addMsgInQueue(fromWho, msg);
                break;
            case "getMsgInQueue":
                returnMsg= getMsgInQueue(fromWho,msg);
                break;
            case "autoTask":
                autoTask(fromWho,msg);
                break;
            default:
        }
        return returnMsg;
    }

    private TLMsg beforeModuleAction(Object fromWho, TLMsg msg) {
        TLMsg qmsg = (TLMsg) msg.getSystemParam(DOWITHMSG);
        // DOWITHMSG 只在 doMsgList 的默认分支注入；直接发 action 或钩子用 useMsg="true" 时为 null。
        // 此时没有"被拦截的原始消息"，放行后续动作（返回 null = 不改写返回值、不阻断）。
        if (qmsg == null) {
            putLog("beforeModuleAction: missing DOWITHMSG, skip", LogLevel.WARN, "beforeModuleAction");
            return null;
        }
        // 用副本入队：不能就地改写原业务消息的 destination（调用方后续复用会带着被改的目的地）
        TLMsg enqueue = new TLMsg();
        enqueue.copyFromWithChain(qmsg);
        enqueue.setDestination(msg.getPrevious());
        addMsgInQueue( enqueue, true);
        return createMsg().setParam(MODULE_DONEXTMSG ,false);
    }

    private TLMsg getMsgInQueue(Object fromWho, TLMsg msg) {
        // 与 autoTask 同款：带超时 poll 周期检查 running，destroy 后调用方不会被 take 永久挂住
        while (running) {
            TLMsg qmsg;
            try {
                qmsg = msgQueue.poll(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
            if (qmsg != null) {
                putLog("take a queue", LogLevel.DEBUG, "take");
                return qmsg;
            }
        }
        return null;
    }

    private void autoTask(Object fromWho, TLMsg msg) {
        if (!workers.contains(Thread.currentThread()))
            workers.add(Thread.currentThread());
        try {
            while (running){
                TLMsg qmsg;
                try {
                    // 带超时 poll：周期醒来检查 running，避免 destroy 后永久卡在 take()
                    qmsg = msgQueue.poll(1, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    putLog("autoTask interrupted",LogLevel.WARN,"task");
                    break;
                }
                if (qmsg == null) continue;
                // 单条消息处理边界捕获异常：一个接收方抛异常不能杀死 worker（否则后续消息永久滞留）
                try {
                    String destination = qmsg.getDestination();
                    if (destination == null || destination.isEmpty()) {
                        // putMsg(null,…) 会在 getModule 里 ConcurrentHashMap.get(null) NPE
                        putLog("出队消息无 destination，丢弃",LogLevel.WARN,"task");
                        continue;
                    }
                    putLog("take a queue",LogLevel.DEBUG,"task");
                    // 必须走 systemArgs：TLBaseModule.getMsg 用 getSystemParam(IGNOREBEFORE) 判定，
                    // 写成 setParam 会无效，before 钩子会把消息再次入队（无限重入）
                    putMsg(destination,qmsg.setSystemParam(IGNOREBEFORE,true)) ;
                } catch (Throwable t) {
                    putLog("queue worker 消息处理异常（继续消费）: " + t, LogLevel.ERROR, "task");
                }
            }
        } catch (Throwable t) {
            // 自有 daemon 线程路径没有线程池的异常兜底，异常不能让 worker 静默消失
            putLog("queue worker 异常退出: " + t, LogLevel.ERROR, "task");
        } finally {
            workers.remove(Thread.currentThread());
        }
    }
    private TLMsg addMsgInQueue(Object fromWho, TLMsg msg) {
        Object domsgObj = msg == null ? null : msg.getParam(MSG);
        if (!(domsgObj instanceof TLMsg)) {
            putLog(name + " addMsgInQueue 缺少 msg 参数（TLMsg），拒绝入队", LogLevel.WARN, "add");
            return createMsg().setParam(RESULT, false).setParam("error", "msg required");
        }
        Boolean ifWait =msg.parseBoolean("ifWait",true) ;
        return addMsgInQueue((TLMsg) domsgObj,ifWait) ;
    }
    private TLMsg addMsgInQueue( TLMsg domsg, Boolean ifWait)
    {
        if (!running || msgQueue == null) {
            putLog("队列未运行，拒绝入队", LogLevel.WARN, "add");
            return createMsg().setParam(RESULT, false);
        }
        if(ifWait)
        {
            try {
                msgQueue.put(domsg);
                putLog("add a queue",LogLevel.DEBUG,"add");
                return  createMsg().setParam(RESULT,true) ;
            } catch (InterruptedException e) {
                // e.printStackTrace();
                putLog("add a queue faile",LogLevel.ERROR,"add");
                return  createMsg().setParam(RESULT,false) ;
            }
        }
        else {
            Boolean result =msgQueue.offer(domsg);
            return  createMsg().setParam(RESULT,result) ;
        }
    }
}
