package cn.tianlong.tlobject.network.client.websocket;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.utils.TLDataUtils;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.HashMap;
import java.util.List;
import java.util.Map;


/**
 * 创建日期：2020/2/1214:11
 * 描述:
 * 作者:tianlong
 */
public class TLServiceRegistInterfaceModule extends TLSocketClientAgentPool {
    protected List<String> serviceMsgid ;
    protected Gson gson =new Gson();
    protected Type type = new TypeToken<Map<String, Object>>() {   }.getType();
    public TLServiceRegistInterfaceModule(String name , TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }

    @Override
    protected void initProperty() {
        super.initProperty();
        if (params != null && params.get("serviceMsgid") != null) {
            String serviceMsgidStr = params.get("serviceMsgid");
            serviceMsgid =TLDataUtils.splitStrToList(serviceMsgidStr,";")  ;
        }
    }
    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = null;
        switch (msg.getAction()) {
            case "setServersParam":
                setServersParam( fromWho,  msg);
                break;
            default:
                // 必须接住父类返回值：WEBSOCKET_PUT/PUTANDWAIT/GETSERVER 等都由父类处理，
                // 丢弃返回值会让调用方收到 null（误判失败或 NPE）
                returnMsg = super.checkMsgAction(fromWho,msg);
        }
        return returnMsg;
    }
    private void setServersParam(Object fromWho, TLMsg msg) {
        List<Map<String,Object>> serversParam = (List<Map<String, Object>>) msg.getParam("servers");
        if (serversParam == null || serversParam.isEmpty()) {
            putLog("setServersParam: servers 参数为空，忽略", LogLevel.WARN, "setServersParam");
            return;
        }
        // 原实现先 sleep(10000) 再什么也不做：只阻塞调用线程 10 秒。该下发能力尚未实现，
        // 这里保留入口并记录，待接入 servers 更新/自动连接时再实现。
        putLog("setServersParam: 收到服务器列表(" + serversParam.size() + ")，当前版本未使用",
                LogLevel.DEBUG, "setServersParam");
    }
    @Override
    protected TLMsg fromAgent(Object fromWho, TLMsg msg) {
        super.fromAgent(fromWho,msg);
        String status = (String) msg.getParam(WEBSOCKET_P_STATUS);
        if (!status.equals(WEBSOCKET_R_OPEN))
            return null;
        String serverName = (String) msg.getParam(WEBSOCKET_R_CLIENTAGENT);
        HashMap<String,String> serverconfig =servers.get(serverName);

        return null;
    }


}
