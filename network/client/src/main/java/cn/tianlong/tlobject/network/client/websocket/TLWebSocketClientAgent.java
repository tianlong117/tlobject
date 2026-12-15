package cn.tianlong.tlobject.network.client.websocket;


import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import okhttp3.Response;

import java.util.HashMap;
import java.util.Map;

public class TLWebSocketClientAgent extends TLBaseModule {
    protected boolean autoConnect =true ;
    protected TLWebSocketClient mclient ;
    // 回调线程写、业务线程读（getLoginState/postToSocket），必须 volatile 保证可见性
    protected volatile Boolean connected= false ;
    protected volatile Boolean authState= false ;
    protected String userType="token";
    protected String cerFile ;
    protected String url ;
    protected String severName;
    protected String userName;
    protected String userPasswd;
    protected  Gson gson =new GsonBuilder().serializeNulls().create();
    protected String token ;
    protected String resultFor ;
    protected String resultAction ;
    protected String connectNotifyMsgId;
    protected TLMsg connectNotifyMsg;

    public TLWebSocketClientAgent(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }
    @Override
    protected void setModuleParams() {
         parseParams(params);
    }
    private  void parseParams(Map<String,String> params){
        if (params != null && !params.isEmpty()) {
            if (params.get("autoConnect") != null)
                autoConnect = Boolean.parseBoolean(params.get("autoConnect"));
            if (params.get("connectNotifyMsgId") != null)
                connectNotifyMsgId = params.get("connectNotifyMsgId");
            if (params.get("cerFile") != null)
                cerFile = params.get("cerFile");
            if (params.get("serverName") != null)
                severName = params.get("serverName");
            if (params.get("token") != null)
                token = params.get("token");
            if (params.get(URL) != null)
                url = params.get(URL);
            if (params.get("userType") != null)
                userType = params.get("userType");
            if (params.get("userName") != null)
                userName = params.get("userName");
            if (params.get("userPasswd") != null)
                userPasswd = params.get("userPasswd");
            if (params.get(RESULTFOR) != null)
                resultFor = params.get(RESULTFOR);
            if (params.get(RESULTACTION) != null)
                resultAction = params.get(RESULTACTION);
        }
    }
    @Override
    protected TLBaseModule init() {
        if(autoConnect)
        {
            if(params !=null && params.get(URL)!=null)
               connect(params);
        }
        return this ;
    }
    protected void connect(HashMap<String, String> params) {
        // 重新发起连接前先释放上一个 client 的资源：原来每次都 getNewModule 新建一个模块实例，
        // 旧实例（连同它的 OkHttpClient 连接池/调度线程池、活着的 WebSocket、私有线程池）
        // 只被本方法丢弃、又不在工厂 destroy 的遍历范围内 —— 重连 N 次就积 N 套
        if (mclient != null)
            mclient.release();
        TLWebSocketClient mclient = (TLWebSocketClient) getNewModule("webSocketClient","webSocketClient");
        if (mclient == null) {
            putLog("webSocketClient 模块创建失败，无法连接", LogLevel.ERROR, "connect");
            return;
        }
        this.mclient = mclient;     // 记录当前实例，供下次 connect 释放（否则只靠 loginResult 回调赋值，首连之后仍是旧引用）
        String curl =(params.get(URL)!=null)? params.get(URL):url ;
        String ccerFile =(params.get("cerFile")!=null)? params.get("cerFile"):cerFile ;
        TLMsg connectMsg =createMsg().setAction(WEBSOCKET_CONNECT)
                .setParam(URL,curl)
                .setSystemParam(RESULTFOR,this)
                .setSystemParam(RESULTACTION,"loginResult");
        if(ccerFile!=null){
            connectMsg .setParam(SSL_SCERFILE,ccerFile);
            connectMsg.setParam(HTTP_P_ISHTTPS ,true);
        }
        String cuserType =(params.get("userType")!=null)? params.get("userType"):userType ;
        if(cuserType.equals("token"))
        {
            String ctoken =(params.get("token")!=null)? params.get("token"):token ;
            connectMsg .setParam("token",ctoken);
        }
        else
        {
            String cuserName =(params.get("userName")!=null)? params.get("userName"):userName ;
            String cuserPasswd =(params.get("userPasswd")!=null)? params.get("userPasswd"):userPasswd ;
            connectMsg .setParam("username",cuserName);
            connectMsg .setParam("passwd",cuserPasswd);
        }
        putMsg(mclient ,connectMsg);
    }
    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg=null;
        switch (msg.getAction()) {
            case WEBSOCKET_CONNECT:
                returnMsg =connect( fromWho,  msg);
                break;
            case WEBSOCKET_PUT:
                returnMsg =postToSocket( fromWho,  msg);
                break;
            case WEBSOCKET_SENDFILE:
                returnMsg=sendFile( fromWho,   msg);
                break;
            case "loginResult":
                returnMsg =loginResult(fromWho,msg);
                break;
            case WEBSOCKETCLIENTAGENT_GETLOGINSTATE:
                returnMsg =getLoginState(fromWho,msg);
                break;
            case WEBSOCKET_CANCEL:
                cancel( fromWho,   msg);
                break;
            case WEBSOCKET_CLOSE:
                close( fromWho,   msg);
                break;
            default:
                returnMsg =toClient(fromWho,msg);
        }
        return returnMsg;
    }

    private TLMsg toClient(Object fromWho, TLMsg msg) {
        if(mclient==null)
            return createMsg().setParam(RESULT,false) ;
        return   putMsg(mclient ,msg);
    }

    private TLMsg sendFile(Object fromWho, TLMsg msg) {
        if(mclient==null)
            return createMsg().setParam(RESULT,false) ;
        if(connected == false)
            return createMsg().setParam(RESULT,false) ;
        return   putMsg(mclient ,msg);
    }

    protected void cancel(Object fromWho, TLMsg msg) {
        if(mclient==null)
            return;
        TLMsg cancelMsg =createMsg().setAction(WEBSOCKET_CANCEL);
         putMsg(mclient ,cancelMsg);
    }
    protected void close(Object fromWho, TLMsg msg) {
        if(mclient==null)
            return;
        TLMsg closeSocketMsg =createMsg().setAction(WEBSOCKET_CLOSE).setParam("int",1000).setParam("string","bye");
        putMsg(mclient ,closeSocketMsg);
    }
    protected TLMsg getLoginState(Object fromWho, TLMsg msg) {
        return  createMsg().setParam(RESULT,connected).setParam("authState",authState);
    }

    protected TLMsg connect(Object fromWho, TLMsg msg) {
        HashMap<String,Object> msgParams =msg.getArgs() ;
        HashMap<String,String> cparams =new HashMap<>() ;
        if(msgParams !=null) {
            for(String key :msgParams.keySet()){
                Object value =msgParams.get(key) ;
                if(value instanceof  String)
                    cparams.put(key, (String) value);
            }
        }
        parseParams(cparams);
        if(!msg.isNull(WEBSOCKET_P_CONNNECTNOTIFYMSG))
            connectNotifyMsg = (TLMsg) msg.getParam(WEBSOCKET_P_CONNNECTNOTIFYMSG);
        connect(cparams);
        return  createMsg().setParam("mclient", mclient );
    }

    protected TLMsg postToSocket(Object fromWho, TLMsg msg) {
        if(mclient==null)
            return createMsg().setParam(RESULT,false) ;
        if(connected == false)
            return createMsg().setParam(RESULT,false) ;
        String content =gson.toJson(msg.getParam(WEBSOCKET_P_CONTENT));
        TLMsg clientMsg =createMsg().setAction(WEBSOCKET_SEND)
                .setParam(WEBSOCKET_P_CONTENT,content);
        if(!msg.systemParamIsNull(RESULTFOR))
        {
            clientMsg.setSystemParam(RESULTFOR,msg.getSystemParam(RESULTFOR));
            clientMsg.setSystemParam(RESULTACTION,msg.getSystemParam(RESULTACTION));
        }
       return   putMsg(mclient ,clientMsg);
    }

    protected TLMsg  loginResult(Object fromWho, TLMsg msg) {
        String channel =Thread.currentThread().getId()+"";
        switch ((String)msg.getParam("status")) {
            case "open":
                putLog("登陆成功",LogLevel.DEBUG,"loginopen");
                mclient = (TLWebSocketClient) msg.getParam("socketClient");
                connected =true ;
                authState =true ;
                if(connectNotifyMsg !=null)
                   putMsg(this,connectNotifyMsg.setParam(WEBSOCKET_P_STATUS,WEBSOCKET_R_OPEN).setParam(WEBSOCKET_R_CLIENTAGENT,name));
                else if(connectNotifyMsgId !=null)
                    putMsg(this,createMsg().setMsgId(connectNotifyMsgId)
                           .setParam(WEBSOCKET_P_STATUS,WEBSOCKET_R_OPEN).setParam(WEBSOCKET_R_CLIENTAGENT,name));

                TLMsg mmsg = createMsg().setDestination("msgBroadCast").setAction(MSGBROADCAST_BROADCAST)
                        .setParam(MSGBROADCAST_P_MESSAGETYPE, C_MESSAGETYPE_CLIENTLOGIN )
                        .setParam(USERMANAGER_P_USERID, userName)
                        .setParam(USERMANAGER_P_USERCHANNEL, channel);
                putMsg(M_MSGBROADCAST, mmsg);
                break;
            case "message":
                if(resultFor!=null )
                {
                    msg.setAction(resultAction)
                        .setSystemParam(USERMANAGER_P_USERCHANNEL, channel)
                        .setSystemParam(USERMANAGER_P_USERID,userName)
                        .setParam(WEBSOCKET_R_CLIENTAGENT,name);
                    return putMsg(resultFor,msg.setAction(resultAction).setParam(WEBSOCKET_R_CLIENTAGENT,name));
                }
                 break;
            case WEBSOCKET_R_CLOSEING:
            case WEBSOCKET_R_CLOSED:
                // 服务端正常关闭：必须回落登录态并通知连接池（否则 connected/sucessServers
                // 一直显示在线，业务继续往已断开的服务器发消息）
                connected = false;
                authState = false;
                putLog("连接关闭:" + msg.getParam("status"), LogLevel.DEBUG, "loginclose");
                if (connectNotifyMsg != null) {
                    putMsg(this, connectNotifyMsg
                            .setParam(WEBSOCKET_P_STATUS, msg.getParam("status"))
                            .setParam(WEBSOCKET_R_CLIENTAGENT, name));
                } else if (connectNotifyMsgId != null) {
                    putMsg(this, createMsg().setMsgId(connectNotifyMsgId)
                            .setParam(WEBSOCKET_P_STATUS, msg.getParam("status"))
                            .setParam(WEBSOCKET_R_CLIENTAGENT, name));
                }
                break;
            case "failure":
                connected =false ;
                authState = false;
                putLog("连接断开",LogLevel.DEBUG,"loginfailure");
                Response response = (Response) msg.getParam(WEBRESPONSE);
                if(response !=null)
                {
                    String message = response.message();
                    if(message.equals(WEBSOCKET_V_AUTHFORBIDDEN))
                    {
                        authState=false;
                        putLog("auth failure;",LogLevel.DEBUG,"Forbidden");
                    }
                }
                TLMsg bmsg = createMsg().setDestination("msgBroadCast").setAction(MSGBROADCAST_BROADCAST)
                        .setParam(MSGBROADCAST_P_MESSAGETYPE, C_MESSAGETYPE_CLIENTLOGOUT)
                        .setParam(USERMANAGER_P_USERID, userName)
                        .setParam(WEBRESPONSE,response)
                        .setParam(WEBSOCKET_R_AUTHSTATUS,authState)
                        .setParam(USERMANAGER_P_USERCHANNEL, channel);
                putMsg(M_MSGBROADCAST, bmsg);
                if(connectNotifyMsg !=null)
                {
                    connectNotifyMsg.setParam(WEBSOCKET_P_STATUS,WEBSOCKET_R_FAILURE)
                            .setParam(WEBSOCKET_R_CLIENTAGENT,name)
                            .setParam(WEBSOCKET_R_AUTHSTATUS,authState)
                            .setParam(WEBRESPONSE,response);
                    return   putMsg(this,connectNotifyMsg);
                }
                else if(connectNotifyMsgId !=null)
                {
                    TLMsg fmsg=createMsg().setMsgId(connectNotifyMsgId).
                            setParam(WEBSOCKET_P_STATUS,WEBSOCKET_R_FAILURE)
                            .setParam(WEBSOCKET_R_CLIENTAGENT,name)
                            .setParam(WEBSOCKET_R_AUTHSTATUS,authState)
                            .setParam(WEBRESPONSE,response);
                    return   putMsg(this,fmsg);
                }
               break;
            default:
                ;
        }
        return null;
    }
}
