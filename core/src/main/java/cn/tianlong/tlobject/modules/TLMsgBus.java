package cn.tianlong.tlobject.modules;

import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 创建日期：2018/4/23 on 21:00
 * 描述:
 * 作者:tianlong
 */
/**
 消息总线模块，注册到总线上的模块，接受总线传来的消息
 同一 destination 支持多个订阅者（扇出），任一订阅者返回非 null 即整体 ack（兼容单订阅者语义）
 */
public class TLMsgBus extends TLBaseModule {
    protected ConcurrentHashMap<String, CopyOnWriteArrayList<Object>>  receivers = new ConcurrentHashMap<>();
    public TLMsgBus(){
        super();
    }
    public TLMsgBus(String name ){
        super(name);
    }
    public TLMsgBus(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }
    @Override
    protected TLBaseModule init() {
        return this ;
    }

    @Override
    public TLMsg getMsg(Object fromWho, TLMsg msg) {
        TLMsg returnMsg=null;
        String action = msg.getAction();
        if (action == null) {
            // 只带 msgId（或无 action）的消息走基类 checkMsgId/defaultAction，不能 switch(null) NPE；
            // 带 destination 的无 action 事件仍按总线广播处理
            if (msg.getDestination() == null || msg.getDestination().isEmpty())
                return super.getMsg(fromWho, msg);
            return onBus(fromWho, msg);
        }
        switch (action) {
            case "registBus":
                returnMsg = registBus( fromWho,  msg);
                break;
            case "unRegistBus":
                returnMsg = unRegistBus( fromWho,  msg);
                break;
            default:
                // 无 destination = 框架/点对点消息（destroy/setParam/reloadConfig/setshutdown 等），
                // 交给基类；此前一律走 onBus，框架动作对总线模块全部失效
                if (msg.getDestination() == null || msg.getDestination().isEmpty())
                    returnMsg = super.getMsg(fromWho, msg);
                else
                    returnMsg = onBus(fromWho, msg);
        }
        return returnMsg;
    }

    /** 返回 RESULT=true/false，调用方可判断注销是否真的生效；否则失败与成功无法区分 */
    private TLMsg unRegistBus(Object fromWho, TLMsg msg) {
        String destination = (String) msg.getParam("destination");
        Object object = msg.getParam("object");
        if (destination == null) return createMsg().setParam(RESULT, false);   // ConcurrentHashMap 禁 null key
        boolean removed = false;
        synchronized (receivers) {
            CopyOnWriteArrayList<Object> list = receivers.get(destination);
            if (list == null) return createMsg().setParam(RESULT, false);
            if (object == null) {
                // 旧调用方式：未指定 object，移除该 destination 全部订阅
                receivers.remove(destination);
                removed = true;
            } else {
                for (int i = 0; i < list.size(); i++) {
                    if (sameSubscriber(list.get(i), object)) {
                        list.remove(i);
                        removed = true;
                        break;
                    }
                }
                if (list.isEmpty()) receivers.remove(destination);
            }
        }
        return createMsg().setParam(RESULT, removed);
    }

    /** 订阅者同一性：对象按身份；String 订阅者按内容（与注销语义一致，避免 == / equals 混用） */
    private static boolean sameSubscriber(Object a, Object b) {
        return a == b || (a instanceof String && a.equals(b));
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        return null;
    }

    private TLMsg onBus(Object fromWho, TLMsg msg) {
        String destination = msg.getDestination();
        if (destination == null) return null;   // ConcurrentHashMap 禁 null key；无 destination 非总线消息（如 shutdown 的 destroy 消息）
        CopyOnWriteArrayList<Object> list = receivers.get(destination);
        if(list ==null || list.isEmpty())
            return null ;
        // 扇出给全部订阅者；任一订阅者返回非 null 即整体 ack（兼容旧单订阅者语义）
        TLMsg ack = null;
        for (Object object : list) {
            // 每个订阅者一份独立 msg：共享同一实例时 putMsg 会把 waitFlag 就地翻成 true，
            // 导致首个订阅者异步、其余订阅者变同步直调；异步订阅者还会与总线线程并发读写
            // 同一个非并发容器 args/systemArgs。nextMsg 链也必须深拷贝（copyFrom 共享链引用，
            // 多订阅者并发执行会改写同一条链导致路由串扰/重复执行）
            TLMsg send = createMsg().copyFromWithChain(msg);
            // 总线已按 destination 完成路由：只在副本上清除，避免接收方 getMsg 二次路由；
            // 不能改调用方原消息（此前 msg.setDestination(null) 会破坏发送方的消息状态）
            send.setDestination(null);
            TLMsg r;
            if (object instanceof String) {
                // 与 TLMsgBroadCast 对齐：字符串订阅者对应模块缺失时只告警跳过，
                // 不能让 putMsg(String,TLMsg) 走 shutdown(-1) 打停整个应用
                send.setSystemParam(IGNOREMODULEISNULL, true);
                r = putMsg((String) object, send);
                if (r != null && Boolean.FALSE.equals(r.getParam(IGNOREMODULEISNULL))) {
                    putLog(name + " onBus: 订阅者模块不存在，已跳过: " + object, LogLevel.WARN, "onBus");
                    r = null;   // 忽略标记不是订阅者应答
                }
            } else {
                r = putMsg((IObject) object, send);
            }
            if (r != null && ack == null) ack = r;
        }
        return ack;
    }
    /** 返回 RESULT=true/false，调用方可判断订阅是否真的登记上（如参数缺失被拒） */
    private TLMsg registBus(Object fromWho, TLMsg msg) {
        String destination = (String) msg.getParam("destination");
        Object object=msg.getParam("object");
        if (object == null || destination == null) return createMsg().setParam(RESULT, false);   // ConcurrentHashMap 禁 null key
        // 只接受 String 模块名或 IObject 实例：其它类型在 onBus 里 (IObject) 强转会 CCE 直击发送方
        if (!(object instanceof String) && !(object instanceof IObject)) {
            putLog(name + " registBus: 订阅者类型不支持: " + object.getClass().getName(),
                    LogLevel.WARN, "registBus");
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "subscriber must be String or IObject");
        }
        // 幂等：同一订阅者重复注册不再重复投递。startMsg 重跑（如模块重载）会再发一次 registBus，
        // 不去重的话同一实例在列表里出现两次，事件会被投递两遍（审批框弹两次）。
        // regist/unregist 共用 receivers 锁：检查-添加与清空-删除必须原子，避免并发重复订阅/误删新订阅
        synchronized (receivers) {
            CopyOnWriteArrayList<Object> list = receivers.computeIfAbsent(destination, k -> new CopyOnWriteArrayList<>());
            for (Object exist : list)
                if (sameSubscriber(exist, object))
                    return createMsg().setParam(RESULT, true);
            list.add(object);
        }
        return createMsg().setParam(RESULT, true);
    }
}
