package cn.tianlong.tlobject.modules;

import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static java.lang.Thread.sleep;

/**
 * 创建日期：2018/4/23 on 21:00
 * 描述:
 * 作者:tianlong
 */

/**
 * 可重用模块池，对应每个请求模块者分配固定的池中模块对象。
 */
public   class TLReUsedModulePool extends TLBaseModule {
    protected boolean autoInit=true ;
    protected int  moduleNameIndex=0;
    protected int initModuleNumbs =20;
    protected int  maxModuleNumbs=200;
    protected int  waitPoolTime=5000;
    protected int  maxUserNumber =0;
    protected String moduleInPool;
    protected AtomicInteger nowModulePoolIndex = new AtomicInteger(0);
    protected AtomicInteger nowUseingModulesSize = new AtomicInteger(0);
    /** 计数快照，仅供日志展示；权威计数是 nowUseingModulesSize（Atomic） */
    protected volatile int nowUserNumber;
    protected CopyOnWriteArrayList<Object> modulePool = new CopyOnWriteArrayList<>() ;
    protected ConcurrentHashMap<String, Object> useingModules = new ConcurrentHashMap<>();
    public TLReUsedModulePool(){
        super();
    }
    public TLReUsedModulePool(String name ){
        super(name);
    }
    public TLReUsedModulePool(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }
    @Override
    protected void setModuleParams() {
        if(params!=null)
            setPoolParam(params);
    }
    private void  setPoolParam(HashMap<String,String> params) {
        if ( params.get("autoInit") != null)
            autoInit = Boolean.parseBoolean(params.get("autoInit"));
        if ( params.get("initModuleNumbs") != null)
            initModuleNumbs = Integer.parseInt(params.get("initModuleNumbs"));
        if (params.get("maxModuleNumbs") != null)
            maxModuleNumbs = Integer.parseInt(params.get("maxModuleNumbs"));
        if ( params.get("waitPoolTime") != null)
            waitPoolTime = Integer.parseInt(params.get("waitPoolTime"));
        if ( params.get("maxUserNumber") != null)
            maxUserNumber = Integer.parseInt(params.get("maxUserNumber"));
        if ( params.get("moduleInPool") != null)
            moduleInPool = params.get("moduleInPool");
    }

    @Override
    protected TLBaseModule init() {
        if(autoInit==false)
            return this ;
        if(moduleInPool ==null || moduleInPool.isEmpty())
            return this ;
        makePool(initModuleNumbs, moduleInPool);
        return this ;
    }
    protected synchronized void makePool(int moduleNumber,String moduleName){
        for(int i =0 ; i < moduleNumber ;i++)
        {
            Object module=getNewModule(moduleName+moduleNameIndex,moduleName);
            if(module!=null)
            {
                modulePool.add( module);
                moduleNameIndex ++ ;
            }
             else
            {
                putLog("模块池创建失败,模块名："+moduleName,LogLevel.ERROR,"getModuleInPool");
                return;
            }
        }
        putLog("模块池创建新模块，,模块名："+moduleName+" 创建数量:"+moduleNumber,LogLevel.DEBUG,"getModuleInPool");
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg=null;
        switch (msg.getAction()) {
            case MODULEPOOL_MAKEPOOL:
                returnMsg=makePool(fromWho,msg);
                break;
            case MODULEPOOL_GETMODULE:
                returnMsg= getModuleInPool(fromWho,msg);
                break;
            case MODULEPOOL_REMOVEUSER:
                returnMsg= removeUser(fromWho,msg);
                break;
            case MODULEPOOL_GETPOOLNUMB:
                returnMsg=getPoolNumb(fromWho,msg);
                break;
            default:
        }
        return returnMsg;
    }
    public  void shutdownModuleByName(String name ){
        Object target = null;
        for (Object module : modulePool){
            if (module instanceof IObject && name.equals(((IObject)module).getName())) {
                target = module;
                break;
            }
        }
        if (target != null) {
            shutdownModule(target);
            return;
        }
        // 模块已不在池中（或池为空）：清理仍指向该名字模块的用户映射并回减持有计数
        int removed = 0;
        for (java.util.Map.Entry<String, Object> e : new java.util.ArrayList<>(useingModules.entrySet())) {
            Object module = e.getValue();
            if (module instanceof IObject && name.equals(((IObject)module).getName())
                    && useingModules.remove(e.getKey(), module))
                removed++;
        }
        adjustUserCount(-removed);
    }
    public  void shutdownModuleByUser(String user ){
        Object  module =useingModules.get(user);
        if(module !=null)
            shutdownModule(module);
    }
    protected  void shutdownModule(Object module){
        // 同一个模块可能被回绕复用分给多个用户：销毁后一并清理所有持有者并同步计数
        int removed = 0;
        for (java.util.Map.Entry<String, Object> e : new java.util.ArrayList<>(useingModules.entrySet())) {
            if (e.getValue() == module && useingModules.remove(e.getKey(), module))
                removed++;
        }
        adjustUserCount(-removed);
        putMsg((IObject)module,createMsg().setAction(MODULE_DESTROY));
        modulePool.remove(module);
    }
    private void adjustUserCount(int delta) {
        if (delta == 0) return;
        int left = nowUseingModulesSize.updateAndGet(x -> Math.max(0, x + delta));
        nowUserNumber = left;
    }
    public boolean removeUser(String user){
        // 用户放弃使用 = 释放持有：移除映射的同时回减持有计数，否则计数只增不减，
        // maxUserNumber 到达后新用户永远拿不到模块
        if(useingModules.remove(user) !=null)
        {
            int left = nowUseingModulesSize.updateAndGet(x -> x > 0 ? x - 1 : 0);
            nowUserNumber = left;
            putLog("模块放弃使用，user:"+user+".当前使用数量:" + left,LogLevel.DEBUG,"getModuleInPool");
            return true ;
        }
        else
            return false ;
    }
    private TLMsg removeUser(Object fromWho, TLMsg msg) {
        String  user= (String) msg.getParam(MODULEPOOL_P_MODULEUSER);
        if(user==null || user.isEmpty())
            return createMsg().setParam(RESULT,false);
        if(removeUser( user))
            return createMsg().setParam(RESULT,true);
        else
            return createMsg().setParam(RESULT,false);
    }

    protected TLMsg makePool(Object fromWho, TLMsg msg) {
        if(!modulePool.isEmpty())
            return createMsg().setParam(RESULT,false) ;
        Object nameObj = msg == null ? null : msg.getParam(MODULENAME);
        String moduleName = nameObj == null ? null : String.valueOf(nameObj).trim();
        if (moduleName == null || moduleName.isEmpty()) {
            putLog(name + " makePool 缺少 moduleName 参数", LogLevel.WARN, "makePool");
            return createMsg().setParam(RESULT, false).setParam("error", "moduleName required");
        }
        moduleInPool = moduleName;
        if (msg.getArgs() != null)
            setPoolParam(msg.getArgs());
        makePool(initModuleNumbs, moduleInPool);
        return createMsg().setParam(RESULT,true) ;
    }

    private TLMsg getPoolNumb(Object fromWho, TLMsg msg) {
        return createMsg().setParam("result",modulePool.size());
    }

    protected TLMsg getModuleInPool(Object fromWho, TLMsg msg) {
        String  user= (String) msg.getParam(MODULEPOOL_P_MODULEUSER);
        if(user==null || user.isEmpty())
            return createMsg().setParam(RESULT,false);
        Object module =getModuleInPool(user);
        if(module!=null)
           return  createMsg().setParam(MODULEPOOL_P_MODULE,module) ;
        return createMsg().setParam(RESULT,false);
    }
    public Object  getModuleByIndex(String user){
        if (user == null)
            return null;
        if(ifReachMaxUser())
            return null;
        // 原子占位：ifReachMaxUser 检查与加计数非原子，并发下会突破 maxUserNumber；CAS 失败则重试/拒绝
        while (true) {
            int current = nowUseingModulesSize.get();
            if (maxUserNumber > 0 && current >= maxUserNumber)
                return null;
            if (nowUseingModulesSize.compareAndSet(current, current + 1)) {
                nowUserNumber = current + 1;
                break;
            }
        }
        int hashCode = user.hashCode() & Integer.MAX_VALUE;   // 防止hashcode负值
        int moduleNumber = modulePool.size();
        if(moduleNumber ==0) {
            releaseSlot();
            return null ;
        }
        int serverPos = hashCode % moduleNumber;
        Object module;
        try {
            module = modulePool.get(serverPos);
        } catch (IndexOutOfBoundsException e) {
            // 与 shutdownModule 并发收缩池：读到的 size 与 get 时不一致，不能把异常抛给调用方
            releaseSlot();
            return null;
        }
        if (module == null) {
            releaseSlot();
            return null;
        }
        putLog("模块使用，user:"+user+".当前使用数量:" + nowUserNumber,LogLevel.DEBUG,"getModuleByIndex");
        return module;
    }
    private void releaseSlot() {
        int left = nowUseingModulesSize.updateAndGet(x -> x > 0 ? x - 1 : 0);
        nowUserNumber = left;
    }
    public void useModuleOver(){
        int left = nowUseingModulesSize.updateAndGet(x -> x > 0 ? x - 1 : 0);
        nowUserNumber = left;
        putLog("回收模块，当前使用数量:" + nowUserNumber,LogLevel.DEBUG,"getModuleInPool");
    }
    public Object  getModuleInPool(String user){
        Object  module =useingModules.get(user);
        if(module ==null)
        {
            if(ifReachMaxUser())
                return null;
            synchronized (modulePool)
            {
                module =useingModules.get(user);
                if(module ==null)
                {
                    // 锁内复查用户上限：锁外检查与加锁之间可能有并发新用户突破 maxUserNumber
                    if (maxUserNumber > 0 && nowUseingModulesSize.get() >= maxUserNumber)
                        return null;
                    int modulePoolSize = modulePool.size();
                    int index = nowModulePoolIndex.get();
                    // 防御异常负值（旧实现 getAndIncrement 在 Integer.MAX_VALUE 后溢出为负，
                    // 负数能绕过 index >= size 检查并触发 modulePool.get(负数) 越界）
                    if (index < 0)
                        index = 0;
                    // 避开 getAndIncrement 溢出：到顶后回绕到 1（与池满回绕后的下一索引一致）
                    if (index >= Integer.MAX_VALUE - 1)
                        nowModulePoolIndex.set(1);
                    else
                        nowModulePoolIndex.set(index + 1);
                    if (index >= modulePoolSize) {
                        int remainingCapacity = Math.max(0, maxModuleNumbs - modulePoolSize);
                        if (modulePoolSize < maxModuleNumbs
                                && index - modulePoolSize + 1 <= remainingCapacity) {
                            int moduleNumber = index - modulePoolSize + 1;
                            makePool(moduleNumber, moduleInPool);
                        } else {
                            // 池满回绕（或索引异常偏大）：模块按既有语义复用（锁池/线程池组都依赖共享），但要留痕
                            putLog("模块池已满，回绕复用 index:0, user:"+user,LogLevel.WARN,"getModuleInPool");
                            index = 0;
                            // 分配了 0 后下一索引应为 1：set(0) 会让下一个请求又拿到 0（连续同一模块）
                            nowModulePoolIndex.set(1);
                        }
                    }
                    // 新建可能部分失败（getNewModule 返回 null 时 makePool 提前返回），
                    // 直接 get 会 IndexOutOfBoundsException；负数索引同样拒绝
                    if (index < 0 || index >= modulePool.size()) {
                        putLog("模块池分配失败，无可用模块, user:"+user,LogLevel.ERROR,"getModuleInPool");
                        return null;
                    }
                    module =modulePool.get(index);
                    useingModules.put(user,module);
                    // 只在"新分配到一个模块"时计数（当前持有模块的用户数）；
                    // 命中缓存再加会让计数只增不减地虚高，到 maxUserNumber 后直接返回 null 丢消息
                    nowUserNumber= nowUseingModulesSize.incrementAndGet();
                }
            }
        }
        putLog("模块使用，user:"+user+".当前使用数量:" + nowUserNumber,LogLevel.DEBUG,"getModuleInPool");
        return module ;
    }
    public boolean  ifUseModule(String user){
        return useingModules.containsKey(user);
    }
    public Object  getExistUserModuleInPool(String user){
        // 纯查询：用户已有模块就直接返回，不改变持有计数；满员只限制新用户，不能挡住已有用户查询
        return useingModules.get(user);
    }
    private boolean ifReachMaxUser() {
        if (maxUserNumber ==0)
            return false ;
        // 读原子计数而不是普通 int 快照：并发下旧值会让准入判断失真
        if (nowUseingModulesSize.get() >= maxUserNumber)
        {
            try {
                sleep(waitPoolTime);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return true;
            }
            if (nowUseingModulesSize.get() >= maxUserNumber)
                return true;
            else
                return false;
        }
        return false ;
    }
}
