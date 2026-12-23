package cn.tianlong.tlobject.modules;

import cn.tianlong.tlobject.base.*;
import cn.tianlong.tlobject.utils.TLDataUtils;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static java.lang.Thread.sleep;

/**
 * 创建日期：2018/4/23 on 21:00
 * 描述:
 * 作者:tianlong
 */
/**
 模块池。数据库类似连接池。
 */

public   class TLModulePool extends TLBaseModule {
    protected boolean autoInit=true ;
    protected int  initNumbs=20;
    protected int  maxNumbs=100;
    protected int  waitTime=2000;
    protected String moduleName;
    protected AtomicInteger nowNumbs = new AtomicInteger(0);
    protected ConcurrentLinkedQueue modulePool = new ConcurrentLinkedQueue();
    /** 已租借出去的模块（按对象身份）：用于拒绝非本池对象与重复归还，避免同一对象被并发分配给多个调用方 */
    protected final Set<IObject> checkedOutModules =
            Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
    public TLModulePool(){
        super();
    }
    public TLModulePool(String name ){
        super(name);
    }
    public TLModulePool(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }
    @Override
    protected void initProperty(){
        super.initProperty();
        if(params!=null) {
            if ( params.get("autoInit") != null)
                autoInit = Boolean.parseBoolean(params.get("autoInit"));
            if ( params.get("initNumbs") != null)
                initNumbs = TLDataUtils.getIntParam(params.get("initNumbs"), initNumbs);
            if (params.get("maxNumbs") != null)
                maxNumbs = TLDataUtils.getIntParam(params.get("maxNumbs"), maxNumbs);
            if ( params.get("waitTime") != null)
                waitTime = TLDataUtils.getIntParam(params.get("waitTime"), waitTime);
            if ( params.get("moduleName") != null)
                moduleName = params.get("moduleName");
        }
    }
    @Override
    protected TLBaseModule init() {
        if(autoInit==false)
            return this ;
        makePool();
        return this ;
    }
    protected void makePool(){
        // 遵守 maxNumbs 上限：初始化/显式 makePool 都不能把总创建数推过配置上限
        int max = maxNumbs > 0 ? maxNumbs : Integer.MAX_VALUE;
        int room = Math.max(0, max - nowNumbs.get());
        int count = Math.min(initNumbs, room);
        for(int i =0 ; i < count ;i++)
        {
            IObject module= makeModuleInPool();
            if(module!=null)
                poolAdd( module);
            else
                break;
        }
    }
    protected  void poolAdd(IObject  module){
        modulePool.offer( module);
        nowNumbs.incrementAndGet();
        putLog("对象加入池",LogLevel.DEBUG,"pooladd");
    }
    protected   IObject makeModuleInPool() {
        if(moduleName !=null && !moduleName.isEmpty())
          return  (IObject)getNewModule(moduleName,moduleName);
        return null ;
    };

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg=null;
        switch (msg.getAction()) {
            case MODULEPOOL_MAKEPOOL:
                makePool();
                break;
            case MODULEPOOL_DOMSGUSEPOOL:
                 returnMsg =doMsgUsePool(fromWho,msg) ;
                break;
            case MODULEPOOL_GETMODULE:
                returnMsg= getModuleInPool(fromWho,msg);
                break;
            case MODULEPOOL_PUTMODULE:
                returnMsg = putModuleInPool(fromWho,msg);
                break;
            case MODULEPOOL_GETPOOLNUMB:
                returnMsg=getPoolNumb(fromWho,msg);
                break;
            default:
        }
        return returnMsg;
    }

    private TLMsg doMsgUsePool(Object fromWho, TLMsg msg) {
        Object domsgObj = msg == null ? null : msg.getParam(MSG);
        if (!(domsgObj instanceof TLMsg)) {
            putLog(name + " doMsgUsePool 缺少 msg 参数（TLMsg）", LogLevel.WARN, "doMsgUsePool");
            return createMsg().setParam(RESULT, false).setParam("error", "msg required");
        }
        TLMsg domsg = (TLMsg) domsgObj;
        TLMsg returnMsg =getModuleInPool(fromWho,null);
        Object moduleObj = returnMsg == null ? null : returnMsg.getParam(MODULEPOOL_P_MODULE);
        IObject module = moduleObj instanceof IObject ? (IObject) moduleObj : null;
        if(module ==null)
            return null ;
        try {
            return putMsg(module,domsg);
        } finally {
            // 归还必须用独立消息：调用方的业务 msg 不能被写入池参数；
            // 且执行抛异常时也要把模块放回池，否则 nowNumbs 只增不减。
            putModuleInPool(null, createMsg().setParam(MODULEPOOL_P_MODULE, module));
        }
    }

    private TLMsg getPoolNumb(Object fromWho, TLMsg msg) {
        return createMsg().setParam("result",modulePool.size());
    }

    private TLMsg putModuleInPool(Object fromWho, TLMsg msg) {
        Object moduleObj = msg == null ? null : msg.getParam(MODULEPOOL_P_MODULE);
        IObject module = moduleObj instanceof IObject ? (IObject) moduleObj : null;
        if (module == null) {
            putLog(name + " putModuleInPool 缺少有效 module 参数", LogLevel.WARN, "putModuleInPool");
            return createMsg().setParam(RESULT, false);
        }
        // 只接受本池当前租借中的模块：重复归还/非本池对象一律拒绝，否则同一对象可能被并发分配给多个调用方
        if (!checkedOutModules.remove(module)) {
            putLog(name + " putModuleInPool 拒绝非租借中或重复归还的模块: " + module.getName(),
                    LogLevel.WARN, "putModuleInPool");
            return createMsg().setParam(RESULT, false);
        }
        modulePool.offer(module);
        return createMsg().setParam(RESULT, true);
    }

    private IObject pollCheckedOut() {
        IObject module = (IObject) modulePool.poll();
        if (module != null)
            checkedOutModules.add(module);
        return module;
    }

    protected TLMsg getModuleInPool(Object fromWho, TLMsg msg) {
        IObject  module= pollCheckedOut();
        if(module ==null){
            // 容量检查与占位必须原子（旧实现 check-then-act 并发下会超过 maxNumbs）
            if (tryAcquireSlot()) {
                module= makeModuleInPool();
                if (module == null)
                    nowNumbs.decrementAndGet();     // 创建失败回滚占位，否则计数只增不减
                else {
                    checkedOutModules.add(module);
                    putLog("创建新对象",LogLevel.DEBUG,"createModule");
                }
            }
            if (module == null) {
                try {
                    sleep(waitTime);
                    module= pollCheckedOut();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                if (module == null)
                    // 调用方 doMsgUsePool 拿到 null 会直接返回，消息就没了——至少留下痕迹
                    putLog("模块池已满且等待超时，消息未执行, maxNumbs:" + maxNumbs,
                            LogLevel.WARN, "getModuleInPool");
            }
        }
        return  createMsg().setParam(MODULEPOOL_P_MODULE,module) ;
    }

    /** CAS 占一个容量位：当前数 >= maxNumbs 时返回 false */
    private boolean tryAcquireSlot() {
        while (true) {
            int current = nowNumbs.get();
            if (current >= maxNumbs)
                return false;
            if (nowNumbs.compareAndSet(current, current + 1))
                return true;
        }
    }
}
