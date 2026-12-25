package cn.tianlong.tlobject.network.server.websocket;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.utils.TLMsgUtils;
import com.google.gson.internal.LinkedTreeMap;
import com.google.gson.reflect.TypeToken;
import java.lang.reflect.Type;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;


/**
 * 创建日期：2020/2/1214:11
 * 描述:
 * 作者:tianlong
 */
public class TLServiceGateWayClientMsgHandler extends TLClientMsgHandler {

    // 不能重复声明 userManagerModule：会遮蔽父类字段，父类方法读到的仍是父类字段
    protected String serverUserManagerModule;
    protected String insideSocketServer;
    protected Map<String,CopyOnWriteArrayList<String>> msgidToChannel =new ConcurrentHashMap<>();
    protected Type type = new TypeToken<Map<String, Object>>() {  }.getType();

    public TLServiceGateWayClientMsgHandler(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }


    @Override
    protected void initProperty() {
        super.initProperty();
        if (params != null && params.get("serverUserManagerModule") != null)
            serverUserManagerModule = params.get("serverUserManagerModule");
        if(params!=null  ){
            if( params.get("userManagerModule")!=null)
                userManagerModule =params.get("userManagerModule");
        }
        if(params!=null  ){
            if( params.get("insideSocketServer")!=null)
                insideSocketServer =params.get("insideSocketServer");
        }
    }

    @Override
    protected TLBaseModule init() {
        // 父类 init 会创建 netSession/sessionPool 并注册登出接收器；
        // 不调用会让继承来的 putToClientAndWait/threadReturn/fromClient 全部 NPE
        return super.init();
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = null;
        switch (msg.getAction()) {
            case "setServiceMsgid":
                setServiceMsgid(fromWho,msg);
                break;
            case "fromService":
                 fromService(fromWho,msg);
                break;
            case "onLogout":
                onLogout( fromWho,  msg);
                break;
            default:
                returnMsg = super.checkMsgAction(fromWho, msg);
        }
        return returnMsg;
    }
    private synchronized void setServiceMsgid(Object fromWho, TLMsg msg) {
        String channel = (String) msg.getParam(USERMANAGER_P_USERCHANNEL);
        Object idsObj = msg.getParam("msgids");
        if (channel == null || !(idsObj instanceof Collection))
            return;
        Collection<?> msgids = (Collection<?>) idsObj;
        // 同一 channel 重复上报/更新列表：先把该 channel 从所有旧 msgid 上摘掉，
        // 再按新列表登记（避免重复追加和旧 msgid 永不撤销）
        for (Iterator<Map.Entry<String, CopyOnWriteArrayList<String>>> it = msgidToChannel.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, CopyOnWriteArrayList<String>> e = it.next();
            CopyOnWriteArrayList<String> channels = e.getValue();
            if (channels != null) channels.removeIf(channel::equals);
            if (channels == null || channels.isEmpty())
                it.remove();
        }
        for (Object id : msgids) {
            if (id == null) continue;
            String msgid = String.valueOf(id);
            CopyOnWriteArrayList<String> channels = msgidToChannel.computeIfAbsent(msgid, k -> new CopyOnWriteArrayList<>());
            if (!channels.contains(channel))
                channels.add(channel);
        }
    }

    private synchronized void onLogout(Object fromWho, TLMsg msg) {
        String serverChannel = (String) msg.getParam(USERMANAGER_P_USERCHANNEL);
        if (serverChannel == null)
            return;
        for (Iterator<Map.Entry<String, CopyOnWriteArrayList<String>>> it = msgidToChannel.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, CopyOnWriteArrayList<String>> e = it.next();
            CopyOnWriteArrayList<String> channels = e.getValue();
            if (channels != null) channels.removeIf(serverChannel::equals);
            if (channels == null || channels.isEmpty())
                it.remove();
        }
    }

    private void fromService(Object fromWho, TLMsg msg) {
        String userid = (String) msg.getParam("userid");
        Map<String,Object> servicedatas = (Map<String, Object>) msg.getParam("servicedatas");
        TLMsg umsg = createMsg().setAction("putToUser").setParam(WEBSOCKET_P_CONTENT, servicedatas)
                .setParam(USERMANAGER_P_USERID,userid);
         putMsg(userManagerModule, umsg);
    }
    @Override
    protected TLMsg fromClient(Object fromWho, TLMsg msg) {
        Object clientMsgObj = msg.getParam(USERMANAGER_P_CLIENTMSG);
        Object contentObj = msg.getParam(WEBSOCKET_P_CONTENT);
        LinkedTreeMap<String, Object> contentmap = null;
        String incomingMsgId = null;
        if (clientMsgObj instanceof TLMsg) {
            // 当前接线：WebSocketServerHandler 把解码后的客户端 TLMsg 放在 USERMANAGER_P_CLIENTMSG
            //（旧实现只读 WEBSOCKET_P_CONTENT → 读不到 content，所有客户端消息被静默丢弃）
            TLMsg cm = (TLMsg) clientMsgObj;
            contentmap = new LinkedTreeMap<>();
            if (cm.getArgs() != null) contentmap.putAll(cm.getArgs());
            incomingMsgId = cm.getMsgId();
            if (incomingMsgId != null && !incomingMsgId.isEmpty())
                contentmap.put("msgid", incomingMsgId);
        } else if (contentObj instanceof String)
            contentmap = TLMsgUtils.jsonStrToMap((String) contentObj);
        else if (contentObj instanceof Map) {
            contentmap = new LinkedTreeMap<>();
            contentmap.putAll((Map) contentObj);
        }
        if (contentmap == null)
            return null;
        String msgid = contentmap.get("msgid") == null ? null : String.valueOf(contentmap.get("msgid"));
        if (msgid == null || msgid.isEmpty())
            return null;
        // 服务端连接网关后上报自己提供的 msgid 表（客户端以 msgid="setServiceMsgid" 发送）
        if ("setServiceMsgid".equals(msgid)) {
            TLMsg reg = createMsg().setAction("setServiceMsgid")
                    .setParam("channel", msg.getParam(USERMANAGER_P_USERCHANNEL))
                    .setParam("msgids", contentmap.get("msgids"));
            setServiceMsgid(fromWho, reg);
            return null;
        }
        String channel = getChannelByMsgid(msgid);
        if(channel ==null)
            return null;
        String userchannel = (String) msg.getParam(USERMANAGER_P_USERCHANNEL);
        String userid =getUser(userchannel,userManagerModule);
        HashMap<String,Object> userInfo =new HashMap<>();
        userInfo.put(USERMANAGER_P_USERID,userid) ;
        userInfo.put(USERMANAGER_P_USERIP,msg.getParam(USERMANAGER_P_USERIP)) ;
        userInfo.put(USERMANAGER_P_USERCHANNEL,userchannel) ;
        contentmap.put(SERVICEGATEMAY_P_USERINFO,userInfo);
        TLMsg routeMsg = createMsg().setAction(SOCKETSERVER_PUTTOCLIENT )
                .setParam(MSG_CONTENT, contentmap)
                .setParam(NETTY_CHANNEL, channel);
         putMsg(insideSocketServer, routeMsg);
        return null;
    }
    protected String getUser(String channel,String userManagerModule) {
        TLMsg userReturnMsg = putMsg(userManagerModule, createMsg().setAction("getUserByChannel").setParam("channel", channel));
        return (String) userReturnMsg.getParam("userid");
    }
    private String getChannelByMsgid(String msgid) {

        CopyOnWriteArrayList<String> channels = msgidToChannel.get(msgid);
        if(channels ==null)
            return null ;
        int size =channels.size();
        if(size <= 0)
            return null ;
        if(size ==1)
            return channels.get(0);
        Random random = new Random();
        int index = random.nextInt(size);
        return channels.get(index);
    }
}
