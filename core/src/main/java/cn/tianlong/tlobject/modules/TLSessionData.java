package cn.tianlong.tlobject.modules;


import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.base.MyUncheckedExceptionhandler;
import cn.tianlong.tlobject.utils.TLDataUtils;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 创建日期：${Date}${time}
 * 描述:
 * 作者:tianlong
 */
public class TLSessionData extends TLBaseSessionData {
    protected  Long expire= 0L;
    /** 监听循环显式停止标志（destroy 置位并中断监听线程） */
    protected volatile boolean ifStop = false;
    /** 当前运行 checkTask 的线程引用 */
    protected volatile Thread checkThread;
    protected   ConcurrentHashMap<String ,Object> sessionDatas=new ConcurrentHashMap<String ,Object>();
    protected   ConcurrentHashMap<String ,Long> sessionTimer=new ConcurrentHashMap<String ,Long>();
    public TLSessionData() {
        super();
    }
    public TLSessionData(String name ) {
        super(name);
    }
    public TLSessionData(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }
    @Override
    protected void initProperty(){
        super.initProperty();
        if(params!=null && params.get("expire")!=null)
            // 必须用 long 运算：分钟数稍大（如一年 525600 分钟）int 乘法就溢出成负值/错误值
            expire = Long.parseLong(params.get("expire").trim()) * 1000L * 60L;

    }
    @Override
    protected TLBaseModule init() {
        if(expire >0L)
        putMsg(this,createMsg().setAction("checkTask")
                .setSystemParam(IFTASKDEAMON,true)
                .setSystemParam(EXCEPTIONHANDLER,new MyUncheckedExceptionhandler(this,createMsg().setAction("restart")))
                .setWaitFlag(false));
        return this ;
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        switch (msg.getAction()) {
            case"checkTask":
                ifStop = false;
                checkTask();
                break;
            case"restart":
                restart(fromWho,msg);
                break;
            case"stop":
                ifStop = true;
                break;
            default:
                ;
        }
        return null;
    }
    private void restart(Object fromWho, TLMsg msg) {
        Throwable e = (Throwable) msg.getParam("throwable");
        putLog("发生异常，sessiondata模块重启",LogLevel.ERROR);
        if (e != null) {
            if (e instanceof Exception)
                putLog((Exception) e, LogLevel.ERROR, "restart");
            else
                putLog("sessiondata 重启异常: " + e, LogLevel.ERROR, "restart");
        } else
            putLog("restart without exception info", LogLevel.ERROR, "restart");
        if (ifStop)
            return;
        putMsg(this,createMsg().setAction("checkTask")
                .setSystemParam(IFTASKDEAMON,true)
                .setSystemParam(EXCEPTIONHANDLER,new MyUncheckedExceptionhandler(this,createMsg().setAction("restart")))
                .setWaitFlag(false));
    }

    @Override
    protected TLMsg destroy(Object fromWho, TLMsg msg) {
        ifStop = true;
        Thread t = checkThread;
        if (t != null && t != Thread.currentThread()) {
            try { t.interrupt(); } catch (Exception ignored) { }
        }
        return super.destroy(fromWho, msg);
    }
    @Override
    protected TLMsg deleteSessionData(Object fromWho, TLMsg msg) {
        String key = (String) msg.getParam("sid");
        if(key !=null)
        {
            synchronized (sessionDatas) {
                sessionDatas.remove(key);
                sessionTimer.remove(key);
            }
        }
        return null;
    }

    @Override
    protected TLMsg putSessionData(Object fromWho, TLMsg msg) {
        String key = (String) msg.getParam("sid");
        if(key !=null)
        {
            Object value = msg.getParam("value");
            // ConcurrentHashMap 禁 null：put(key, null) 会 NPE。null 视为删除
            // （与 deleteSessionData / Map "清空 key" 语义一致），避免调用方踩坑。
            synchronized (sessionDatas) {
                if (value == null) {
                    sessionDatas.remove(key);
                    sessionTimer.remove(key);
                } else {
                    sessionDatas.put(key, value);
                    sessionTimer.put(key, System.currentTimeMillis());
                }
            }
        }
        return null;
    }

    @Override
    protected TLMsg getSessionData(Object fromWho, TLMsg msg) {
        String key = (String) msg.getParam("sid");
        if(key !=null)
        {
            synchronized (sessionDatas) {
                Object value = sessionDatas.get(key);
                // 只有存在的 key 才刷新计时；读不存在的 key 不能制造幽灵计时项
                if (value != null)
                    sessionTimer.put(key, System.currentTimeMillis());
                return createMsg().setParam("value", value);
            }
        }
        return null;
    }
    /** 解析检查周期（秒）的最大上限：一年（防止配置值导致不合理等待） */
    private static final int MAX_DELAY_SECONDS = 365 * 24 * 3600;

    /** 解析检查周期（秒）：缺省/非法值（非数字/<=0）回落默认，不再 NPE/NFE 逃出任务 */
    protected int resolveDelaySeconds(int defaultDelay) {
        Object delayObj = params == null ? null : params.get("delay");
        if (delayObj == null)
            return defaultDelay;
        int parsed = TLDataUtils.getIntParam(delayObj, -1);
        if (parsed > 0) {
            if (parsed > MAX_DELAY_SECONDS) {
                putLog("checkTask: delay 配置过大: " + delayObj + "，上限 " + MAX_DELAY_SECONDS + " 秒",
                        LogLevel.WARN, "checkTask");
                return MAX_DELAY_SECONDS;
            }
            return parsed;
        }
        putLog("checkTask: 非法 delay 配置: " + delayObj + "，使用默认 " + defaultDelay + " 秒",
                LogLevel.WARN, "checkTask");
        return defaultDelay;
    }

    protected void checkTask() {
        int delay = resolveDelaySeconds(30);
        checkThread = Thread.currentThread();
        try {
            while (!ifStop) {
                try {
                    // 用 TimeUnit.SECONDS.sleep(long) 避免 delay*1000 的 int 溢出（大配置值变负后
                    // sleep 持续抛 IllegalArgumentException 形成紧循环刷日志）
                    java.util.concurrent.TimeUnit.SECONDS.sleep(delay);
                    if (ifStop)
                        break;
                    checkSessionTime();
                } catch (InterruptedException e) {
                    // 中断来自线程池 shutdownNow / destroy：必须退出循环。
                    // 原实现在这里 interrupt()+init()，中断标志被重新置位会让下一轮 sleep 立即抛异常，
                    // 形成紧循环且每轮再投一个 checkTask，非 daemon worker 被占满后进程无法退出。
                    Thread.currentThread().interrupt();
                    putLog("session check interrupted, exit", LogLevel.DEBUG, "exception1");
                    break;
                } catch (Throwable t) {
                    // 单轮检查异常不能逃出循环打崩/关停会话清理任务
                    if (t instanceof Exception)
                        putLog((Exception) t, LogLevel.ERROR, "checkTask");
                    else
                        putLog("checkTask 异常: " + t, LogLevel.ERROR, "checkTask");
                }
            }
        } finally {
            if (checkThread == Thread.currentThread())
                checkThread = null;
        }
    }
    protected void checkSessionTime(){
        putLog("开始sessiondata过期清理:",LogLevel.DEBUG);
        Long nowTime =System.currentTimeMillis();
        // 先快照 key 再逐个加锁复查：避免遍历期间请求线程删除 key 后 get 返回 null 拆箱 NPE，
        // 也避免“读旧时间戳→并发刷新→无条件删除”把刚刷新/刚重建的会话误删
        java.util.List<String> keys = new java.util.ArrayList<>(sessionTimer.keySet());
        for(String key :keys){
            synchronized (sessionDatas) {
                Long stime =sessionTimer.get(key);
                if(stime ==null)
                    continue;
                if((nowTime - stime) >expire )
                {
                    sessionDatas.remove(key);
                    sessionTimer.remove(key);
                    putLog("key过期:"+key,LogLevel.DEBUG);
                }
            }
        }
    }


}
