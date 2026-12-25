package cn.tianlong.tlobject.network.server.websocket;

import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.modules.TLReUsedModulePool;
import cn.tianlong.tlobject.network.common.TLBaseWebSocketSendFile;
import cn.tianlong.tlobject.network.common.TLNetSession;
import cn.tianlong.tlobject.utils.TLDataUtils;
import cn.tianlong.tlobject.utils.TLMsgUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;


/**
 * 创建日期：2020/2/1214:11
 * 描述:
 * 作者:tianlong
 */
public class TLClientMsgHandler extends TLBaseModule {
    protected int  waitTime=20000 ;
    protected String userManagerModule ="userManagerModule";
    protected String clientSessionPoolName ="reUsedSingleThreadPoolGroup";
    protected TLNetSession netSession ;
    protected ArrayList<String> msgidInPool  ;
    protected TLReUsedModulePool  sessionPool ;
    protected String msgBroadCast =M_MSGBROADCAST;
    protected ArrayList<String>  directToModule ;
    public TLClientMsgHandler(String name , TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }
    @Override
    protected void initProperty(){
        super.initProperty();
        if(params!=null)
        {
            if (params.get("userManagerModule") != null)
                userManagerModule = params.get("userManagerModule");
            if(params.get("msgidInPool")!=null)
                msgidInPool =TLDataUtils.splitStrToList(params.get("msgidInPool"),";") ;
            if(params.get("directToModule")!=null)
                directToModule =TLDataUtils.splitStrToList(params.get("directToModule"),";");
            if(params.get("clientSessionPoolName")!=null && !params.get("clientSessionPoolName").isEmpty())
                clientSessionPoolName =params.get("clientSessionPoolName");
            if( params.get("waitTime")!=null)
                waitTime=Integer.parseInt(params.get("waitTime"));
            if (params.get("msgBroadCast") != null)
                msgBroadCast = params.get("msgBroadCast");
        }
    }
    @Override
    protected TLBaseModule init() {
        netSession =new TLNetSession(name+"_session",moduleFactory);
        netSession.start(null,params);
        sessionPool = (TLReUsedModulePool) getNewModule(clientSessionPoolName,clientSessionPoolName);
        TLMsg receivermsg = createMsg().setDestination(name).setAction("onUserLogout");
        putMsg(msgBroadCast, createMsg().setAction(MSGBROADCAST_REGISTRECEIVER)
                .setParam(MSGBROADCAST_P_MESSAGETYPE, C_MESSAGETYPE_LOGOUT).setParam(MSGBROADCAST_P_RECEIVEMSG, receivermsg));
        return this ;
    }

    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg)
    {
        TLMsg returnMsg = null;
        String action = msg.getAction();
        switch (action) {
            case "fromClient":
                returnMsg = fromClient(fromWho, msg);
                break;
            case USERMANAGER_GETUSERCHANNELS:
                returnMsg = putMsg(userManagerModule,msg);
                break;
            case USERMANAGER_GETUSERBYCHANNEL:
                returnMsg = putMsg(userManagerModule,msg);
                break;
            case WEBSOCKET_PUT:
                returnMsg = putoClient(fromWho, msg);
                break;
            case WEBSOCKET_PUTMSG:
                returnMsg = putMsgToClient(fromWho, msg);
                break;
            case WEBSOCKET_PUTANDWAIT:
                returnMsg = putToClientAndWait(fromWho, msg);
                break;
            case WEBSOCKET_SENDFILE:
                returnMsg = sendFile(fromWho, msg);
                break;
            case USERMANAGER_SENDBINARY:
                returnMsg = sendBinary(fromWho, msg);
                break;
            case USERMANAGER_RECEIVEBINARY:
                returnMsg = receiveBinary(fromWho, msg);
                break;
            case "onUserLogout":
                onUserLogout(fromWho, msg);
                break;
            case "threadReturn":
                 threadReturn(fromWho, msg);
                break;
            default:
                returnMsg = fromClient(fromWho, msg);
        }
        return returnMsg;
    }

    protected TLMsg fromClient(Object fromWho, TLMsg msg) {
        TLMsg clientMsg = (TLMsg) msg.getParam(USERMANAGER_P_CLIENTMSG);
        if(clientMsg ==null)
            return null ;
        if(!clientMsg.systemParamIsNull(WEBSOCKET_P_NOTIFYID))
        {
            String notifyId =(String) clientMsg.getSystemParam(WEBSOCKET_P_NOTIFYID);
            netSession.saveSesstiondata(notifyId,clientMsg);
            return null;
        }
        String clientMsgid =clientMsg.getMsgId();
        if(clientMsgid !=null && msgidInPool !=null
                && (msgidInPool.contains("*") || msgidInPool.contains(clientMsgid)))
        {
            despatchMsgBySessionPool(clientMsgid ,clientMsg);
            return null ;
        }
        String destination =clientMsg.getDestination();
        if(destination !=null)
        {
            if(directToModule ==null)
                return null ;
            if( !directToModule.contains(destination) && !directToModule.contains("*"))
                return null ;
            despatchMsgBySessionPool( clientMsg);
            return null ;
        }
        String sesstionId = (String) clientMsg.getSystemParam(WEBSOCKET_P_SESSION);
        String  arrivedMsgid = (String) clientMsg.getSystemParam(WEBSOCKET_P_SESSIONARRIVEDMSGID);
        TLMsg returnMsg = despatchMsg(clientMsg) ;
        if(sesstionId !=null)
        {
            returnMsg = TLMsgUtils.addSystemArgToMsg(WEBSOCKET_P_SESSION,sesstionId,returnMsg);
            if(arrivedMsgid !=null)
                returnMsg = TLMsgUtils.addSystemArgToMsg(WEBSOCKET_P_SESSIONARRIVEDMSGID, arrivedMsgid,returnMsg);
            returnMsg.setSystemParam(SOCKETSERVER_R_IFRETURN,true);
        }
        return  returnMsg ;
    }

    private void despatchMsgBySessionPool(TLMsg clientMsg) {
        HashMap<String,Object> clientSystemArgs = (HashMap<String, Object>) clientMsg.getSystemArgs();
        String channel = (String) clientSystemArgs.get(USERMANAGER_P_USERCHANNEL);
        if(channel ==null)
        {
            putLog("despatchMsgBySessionPool: channel is null, msg discarded", LogLevel.WARN, "despatchMsgBySessionPool");
            return;
        }
        TLBaseModule threadPool = (TLBaseModule) sessionPool.getModuleByIndex(channel);
        if(threadPool ==null)
        {
            putLog("despatchMsgBySessionPool: no threadPool for channel:"+channel+", msg discarded", LogLevel.WARN, "despatchMsgBySessionPool");
            return;
        }
        clientMsg.setSystemParam(TASKRESESSIONDATA,clientSystemArgs);
        clientMsg.setSystemParam(TASKRESULTFOR,this);
        clientMsg.setSystemParam(TASKRESULTACTION,"threadReturn");
        TLMsg  threadMsg =createMsg().setAction(THREADPOOL_EXECUTE).setParam(THREADPOOL_P_TASKMSG,clientMsg);
        putMsg(threadPool,threadMsg);
    }

    protected void despatchMsgBySessionPool(String clientMsgid  ,TLMsg clientMsg) {
        HashMap<String, Object> entry = msgTable.get(clientMsgid);
        ArrayList<TLMsg> msgLists = entry != null ? (ArrayList<TLMsg>) entry.get("msglist") : null;
        if(msgLists==null || msgLists.isEmpty())
            return;
        HashMap<String,Object> clientSystemArgs = (HashMap<String, Object>) clientMsg.getSystemArgs();
        String channel = (String) clientSystemArgs.get(USERMANAGER_P_USERCHANNEL);
        // 每个子任务都要各自取得一次池租约：threadReturn 每次都会 useModuleOver()，
        // 原来只取一次租约却提交 N 个任务，计数会被多扣成负数
        for(int i=0; i<msgLists.size();i++)
        {
            TLBaseModule threadPool = (TLBaseModule) sessionPool.getModuleByIndex(channel);
            if(threadPool ==null)
                return  ;
            TLMsg rmsg =msgLists.get(i);
            TLMsg bmsg=createMsg().copyFrom(rmsg);
            bmsg.addArgs(clientMsg.getArgs());
            bmsg.setSystemParam(TASKRESESSIONDATA,clientSystemArgs);
            bmsg.setSystemParam(TASKRESULTFOR,this);
            bmsg.setSystemParam(TASKRESULTACTION,"threadReturn");
            TLMsg  threadMsg =createMsg().setAction(THREADPOOL_EXECUTE).setParam(THREADPOOL_P_TASKMSG,bmsg);
            putMsg(threadPool,threadMsg);
        }

    }

    protected TLMsg despatchMsg(TLMsg clientMsg) {
        return getMsg(this,clientMsg) ;
    }

    protected TLMsg putoClient(Object fromWho, TLMsg msg) {
        return putMsg(userManagerModule, msg.setAction(USERMANAGER_PUTTOUSER));
    }

    protected TLMsg putMsgToClient(Object fromWho, TLMsg msg) {
        TLMsg umsg = createMsg().setAction(USERMANAGER_PUTTOUSER)
                .setSystemParam(USERMANAGER_P_USERCHANNEL,msg.getSystemParam(USERMANAGER_P_USERCHANNEL))
                .setSystemParam(USERMANAGER_P_USERID,msg.getSystemParam(USERMANAGER_P_USERID))
               .setParam(WEBSOCKET_P_CONTENT, msg.getArgs());
        return putMsg(userManagerModule, umsg);
    }

    protected TLMsg putToClientAndWait(Object fromWho, TLMsg msg) {
        Object channel =msg.getSystemParam(USERMANAGER_P_USERCHANNEL);
        if(channel ==null)
        {
            TLMsg  userChannelsMsg =putMsg(userManagerModule,msg.setAction(USERMANAGER_GETUSERCHANNELS));
            channel =userChannelsMsg.getParam(USERMANAGER_R_USERCHANNEL) ;
            if( channel ==null)
                return createMsg().setParam(RESULT,false);

        }
        int waitTime = (int) msg.getSystemParam(NETSESSION_P_WAITTIME,this.waitTime);
        int retryTimes = (int) msg.getSystemParam(NETSESSION_P_RETRYTIMES,0);
        String sessionId = netSession.makeSessionId();
        Map<String,Object> systemArgs = (Map<String, Object>)msg.getParam(MSG_P_SYSTEMARGS);
        if(systemArgs ==null)
        {
            systemArgs =new HashMap<>();
            msg.setParam(MSG_P_SYSTEMARGS,systemArgs);
        }
        systemArgs.put(WEBSOCKET_P_NOTIFYID,sessionId);
        TLMsg cmsg=createMsg().setAction(USERMANAGER_PUTTOUSER)
                .setSystemParam(USERMANAGER_P_USERCHANNEL,channel)
                .setParam(WEBSOCKET_P_CONTENT, msg.getArgs());
        // 先登记再发送：客户端回包可能早于 waitServerReturnUntilTimeOut 的线程登记到达
        netSession.saveSessionId(sessionId);
        TLMsg resultMsg= putMsg(userManagerModule,cmsg);
        Boolean result = resultMsg != null && resultMsg.parseBoolean(RESULT,false);
        if(result ==false) {
            netSession.removeSessionId(sessionId);
            return resultMsg != null ? resultMsg : createMsg().setParam(RESULT, false);
        }
        TLBaseModule umodule = (TLBaseModule) getModule(userManagerModule);
        TLMsg clientReturnMsg = netSession.waitServerReturnUntilTimeOut(sessionId,umodule,cmsg,waitTime,retryTimes) ;
        if (clientReturnMsg == null) {
            // 等满超时/被中断：回收会话登记，避免残留
            netSession.removeSessionId(sessionId);
            return createMsg().setParam(RESULT, false);
        }
        if(clientReturnMsg.getMsgId() !=null)
            return getMsg(this,clientReturnMsg);
        else
            return clientReturnMsg ;
    }

    protected TLMsg sendFile(Object fromWho, TLMsg msg) {
        IObject  sendModule = (IObject) getModule(userManagerModule);
        return TLBaseWebSocketSendFile.sendFile(this,msg,netSession,sendModule);
    }

    protected TLMsg sendBinary(Object fromWho, TLMsg msg) {
        return putMsg(userManagerModule,msg.setDestination(null));
    }

    protected TLMsg receiveBinary(Object fromWho, TLMsg msg) {
        if (msg.isNull(WEBSOCKET_P_BINARYCMDCODE))
            return createMsg().setParam(RESULT, false);
        byte cmdCode = (byte) msg.getParam(WEBSOCKET_P_BINARYCMDCODE);
        switch (cmdCode) {
            case WEBSOCKET_V_BINARYMFILEDATACMDERRORCODE:
                return sendFileError( fromWho,msg);
            case WEBSOCKET_V_BINARYMFILRECEIVEOVERCODE:
                receiveFileOver( msg);
                break;
            default:
                return null;
        }
        return null ;
    }

    protected TLMsg sendFileError(Object fromWho, TLMsg msg) {
        return putMsg(userManagerModule,msg.setAction(USERMANAGER_SENDFILEERROR));
    }

    protected void receiveFileOver(TLMsg msg) {
        // && 写反：参数非 null 但不是 Integer（如 String）时会走到下面的 (int) 强转 CCE
        if(msg.isNull(WEBSOCKET_P_BINARYSESSION) || !(msg.getParam(WEBSOCKET_P_BINARYSESSION) instanceof  Integer ))
            return ;
        int sessionId = (int) msg.getParam(WEBSOCKET_P_BINARYSESSION);
        netSession.saveSesstiondata( String.valueOf(sessionId),msg);
        return ;
    }

    protected void onUserLogout(Object fromWho, TLMsg msg) {
        String channel =  msg.getStringParam(USERMANAGER_P_USERCHANNEL,null);
        if(channel ==null)
            return;
        sessionPool.removeUser(channel);
    }

    protected void threadReturn(Object fromWho, TLMsg msg) {
        sessionPool.useModuleOver();
        HashMap<String,Object> clientSystemArgs = (HashMap<String, Object>) msg.getSystemParam(TASKRESESSIONDATA,null);
        if(clientSystemArgs ==null)
            return;
        String sesstionId = (String) clientSystemArgs.get(WEBSOCKET_P_SESSION);
        if(sesstionId !=null)
        {
            msg = TLMsgUtils.addSystemArgToMsg(WEBSOCKET_P_SESSION,sesstionId,msg);
            String  arrivedMsgid = (String) clientSystemArgs.get(WEBSOCKET_P_SESSIONARRIVEDMSGID);
            if(arrivedMsgid !=null)
                msg = TLMsgUtils.addSystemArgToMsg(WEBSOCKET_P_SESSIONARRIVEDMSGID, arrivedMsgid,msg);
        }
        if(sesstionId !=null
                || (msg !=null && TLDataUtils.parseBoolean(msg.getSystemParam(SOCKETSERVER_R_IFRETURN),false)))
            putMsgToClient(this, msg.addSystemArgs(clientSystemArgs) );
    }


}
