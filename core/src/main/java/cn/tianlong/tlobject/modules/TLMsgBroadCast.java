package cn.tianlong.tlobject.modules;

import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 创建日期：2018/4/23 on 21:00
 * 描述:
 * 作者:tianlong
 */
/**
 消息广播模块
 */
public class TLMsgBroadCast extends TLBaseModule {
    protected String threadPool ;
    protected ConcurrentHashMap<String,ArrayList<TLMsg>> receivers= new ConcurrentHashMap<>();
    /** 本模块登记的本地接收者对象（RECEIVEACTION 路径）：卸载时只清自己放进去的条目，不误删真实模块 */
    protected ConcurrentHashMap<String,IObject> localReceivers = new ConcurrentHashMap<>();
    protected ConcurrentHashMap<String,TLMsg> lastBroadcastMsg = new ConcurrentHashMap <>();
    public TLMsgBroadCast(String name ){
        super(name);
    }
    public TLMsgBroadCast(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }
    @Override
    protected void initProperty(){
        super.initProperty();
        if(params!=null )
        {
           if(params.get("threadPool") !=null)
               threadPool = params.get("threadPool") ;
        }
    }
    @Override
    protected TLBaseModule init() {
        if(msgTable !=null && !msgTable.isEmpty()) {
            for (java.util.Map.Entry<String, HashMap<String, Object>> e : msgTable.entrySet()) {
                ArrayList<TLMsg> msglist = (ArrayList<TLMsg>) e.getValue().get("msglist");
                // 复制一份：regist/unregist 会原地增删，不能改动 msgTable 里的配置列表
                receivers.put(e.getKey(), msglist == null ? new ArrayList<>() : new ArrayList<>(msglist));
            }
        }
        return  this ;
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg=null;
        switch (msg.getAction()) {
            case MSGBROADCAST_REGISTRECEIVER:
                returnMsg =registReceiver( fromWho,  msg);
                break;
            case MSGBROADCAST_UNREGISTRECEIVER:
                unregistReceiver( fromWho,  msg);
                break;
            case MSGBROADCAST_BROADCAST:
                broadcast( fromWho,  msg);
                break;
            default:
                   ;
        }
        return returnMsg;
    }

    private synchronized void unregistReceiver(Object fromWho, TLMsg msg) {
        String receiver = (String) msg.getParam(MSGBROADCAST_P_RECEIVER);
        if(receiver ==null && fromWho instanceof IObject)
            receiver=((IObject)fromWho).getName();
        if(receiver ==null || receiver.isEmpty())      // ConcurrentHashMap 禁 null key
            return;
        IObject local = localReceivers.remove(receiver);
        if (local != null && modules.get(receiver) == local)
            modules.remove(receiver);
        String messageType = (String) msg.getParam(MSGBROADCAST_P_MESSAGETYPE);
        if(messageType !=null){
            ArrayList<TLMsg> msgList =receivers.get(messageType);
            if(msgList==null || msgList.isEmpty())
                return;
            removeReceiver( receiver,  msgList );
            return;
        }
        for(ArrayList<TLMsg> msgList :receivers.values()){
            removeReceiver( receiver,  msgList );
        }
    }
    private void  removeReceiver(String receiver, ArrayList<TLMsg> msgList ){
        for(int i=0; i<msgList.size();i++)
        {
            TLMsg rmsg =msgList.get(i);
            String des =rmsg.getDestination();
            if(receiver.equals(des))
            {
                msgList.remove(i) ;
                return;
            }
        }
    }
    private void broadcast(Object fromWho, TLMsg msg) {
        String messageType = (String) msg.getParam(MSGBROADCAST_P_MESSAGETYPE);
        if(messageType ==null)
            return;
        lastBroadcastMsg.put(messageType,createMsg().copyFromWithChain(msg)) ;
        ArrayList<TLMsg> msgLists;
        synchronized (this) {
            ArrayList<TLMsg> registered = receivers.get(messageType);
            if (registered == null || registered.isEmpty())
                return;
            // 快照后再发送：regist/unregist 是 synchronized 的，但它们改的是同一个
            // ArrayList；广播直接遍历会 CME 或漏发。锁内只拷贝，避免 putMsg 阻塞注册。
            msgLists = new ArrayList<>(registered);
        }
        for(int i=0; i<msgLists.size();i++){
            TLMsg rmsg =msgLists.get(i);
            TLMsg bmsg=createMsg().copyFromWithChain(rmsg);
            bmsg.addArgs(msg.getArgs());
            bmsg.setWaitFlag(false);
            putLog("broadCastMsg broadcasting, receiver:" + bmsg.getDestination()+ "  messageType:" + messageType , LogLevel.DEBUG, "broadcast");
            if(threadPool !=null)
                bmsg.setSystemParam(INTHREADPOOL,true).setSystemParam(THREADPOOLNAME,threadPool) ;
            // 单个接收者模块不存在不能打停整个应用（旧实现 putMsg -> shutdown(-1)）
            bmsg.setSystemParam(IGNOREMODULEISNULL, true);
            TLMsg br = putMsg(this,bmsg);
            if (br != null && Boolean.FALSE.equals(br.getParam(IGNOREMODULEISNULL)))
                putLog("broadcast: 接收者模块不存在，已跳过: " + bmsg.getDestination(),
                        LogLevel.WARN, "broadcast");
        }
    }

    protected synchronized TLMsg registReceiver(Object fromWho, TLMsg msg) {
        String messageType = (String) msg.getParam(MSGBROADCAST_P_MESSAGETYPE);
        if(messageType ==null || messageType.isEmpty())   // ConcurrentHashMap 禁 null key
            return createMsg().setParam(RESULT,false);
        TLMsg receiverMsg ;
        String receiver ;
        if(!msg.isNull(MSGBROADCAST_P_RECEIVEACTION))
        {
            String receiveAction = (String) msg.getParam(MSGBROADCAST_P_RECEIVEACTION);
            IObject receiverObj = null;
            boolean cacheLocalReceiver = true;
            if(msg.isNull(MSGBROADCAST_P_RECEIVER))
            {
                receiverObj  = (IObject) fromWho;
                receiver= receiverObj.getName();
            }
            else {
                Object receiverParam = msg.getParam(MSGBROADCAST_P_RECEIVER);
                if(receiverParam instanceof  String){
                    receiver = (String) receiverParam;
                    // receiver 是名字：先按名字解析已存在的模块，解析不到再回退 fromWho
                    //（保留"用别名登记发送者自己"的旧用法）。此前一律登记 fromWho，
                    // 把广播投给了发送者而不是同名模块
                    Object named = getModuleInFactory(receiver);
                    if (named instanceof IObject) {
                        receiverObj = (IObject) named;
                    } else if (moduleFactory != null && moduleFactory.getModuleConfig(receiver) != null) {
                        // 名字对应工厂里配置的真实模块（尚未实例化）：不缓存发送者为本地同名条目，
                        // 避免遮蔽真实模块；广播投递时由工厂按需创建
                        cacheLocalReceiver = false;
                        putLog(name + " registReceiver: 具名接收者尚未实例化，投递时由工厂创建: "
                                + receiver, LogLevel.DEBUG, "registReceiver");
                    } else {
                        receiverObj = (IObject) fromWho;
                        // 具名接收者拼错时静默绑定发送者很难排查，留一条 DEBUG 线索
                        putLog(name + " registReceiver: 具名接收者未解析到模块，回退为发送者（别名登记）: "
                                + receiver, LogLevel.DEBUG, "registReceiver");
                    }
                }
                else if(receiverParam instanceof  IObject){
                    receiverObj = (IObject) receiverParam;
                    receiver= receiverObj.getName();
                }
                else
                    return createMsg().setParam(RESULT,false);
            }
            if (cacheLocalReceiver && receiverObj != null) {
                modules.put(receiver,receiverObj);
                localReceivers.put(receiver,receiverObj);
            }
            receiverMsg =createMsg().setDestination(receiver).setAction(receiveAction);
        }
        else
        {
            receiverMsg= (TLMsg) msg.getParam(MSGBROADCAST_P_RECEIVEMSG);
            if(receiverMsg ==null)
                return createMsg().setParam(RESULT,false);
            receiver =receiverMsg.getDestination();
            if(receiver ==null || receiver.isEmpty())     // 无 destination 无法登记，且 CHM 禁 null key
                return createMsg().setParam(RESULT,false);
            // RECEIVEMSG 路径接收者由工厂/本地现有路由解析；这里只解除本模块之前放进去的本地缓存，
            // 不能 modules.remove(receiver) 误删同名真实模块（旧实现两条路径不对称且会误删）
            IObject local = localReceivers.remove(receiver);
            if (local != null && modules.get(receiver) == local)
                modules.remove(receiver);
        }
        ArrayList<TLMsg> msgList =receivers.get(messageType);
        if(msgList==null)
        {
            msgList =new ArrayList<>();
            receivers.put(messageType,msgList);
        }
        else {
            for(TLMsg bmsg : msgList)
            {
                String des =bmsg.getDestination();
                if(receiver.equals(des))          //检查是否已经注册过
                    return createMsg().setParam(RESULT,false);
            }
        }
        msgList.add(receiverMsg);
        putLog("broadCastMsg regist, receiver:" + receiver + "  messageType:" + messageType , LogLevel.DEBUG, "registReceiver");
        TLMsg mmsg = lastBroadcastMsg.get(messageType);
        if(mmsg ==null)
            return createMsg().setParam(RESULT,true);
        else
        {
            TLMsg bmsg=createMsg().copyFrom(receiverMsg);
            bmsg.addArgs(mmsg.getArgs());
            // 与正常 broadcast 一致：异步投递并应用模块 threadPool 配置
            bmsg.setWaitFlag(false);
            if (threadPool != null)
                bmsg.setSystemParam(INTHREADPOOL,true).setSystemParam(THREADPOOLNAME,threadPool);
            bmsg.setSystemParam(IGNOREMODULEISNULL, true);
            putMsg(this,bmsg);
            // 返回副本：直接返回缓存实例会让调用方的修改污染后续登记的补发消息
            return createMsg().copyFrom(mmsg);
        }
    }
}
