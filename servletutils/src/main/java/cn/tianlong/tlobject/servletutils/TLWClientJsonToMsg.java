package cn.tianlong.tlobject.servletutils;

import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.utils.TLDataUtils;
import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;
import com.google.gson.internal.LinkedTreeMap;
import com.google.gson.reflect.TypeToken;

import javax.servlet.http.HttpServletRequest;
import java.lang.reflect.Type;
import java.util.Map;

import static cn.tianlong.tlobject.servletutils.TLParamString.M_DIRECTININTERFACE;

public class TLWClientJsonToMsg extends TLWServModule {
    protected  Gson gson;
    protected IObject inInterface;
    protected  Type jsonType = new TypeToken<Map<String, Object>>() {}.getType();
    public TLWClientJsonToMsg() {
        super();
    }
    public TLWClientJsonToMsg(String name) {
        super(name);
    }
    public TLWClientJsonToMsg(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }
    @Override
    protected TLBaseModule init() {
         gson =new Gson();
         inInterface = (IObject) getModule(M_DIRECTININTERFACE);
        return this ;
    }
    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = null;
        switch (msg.getAction()) {
            case "fromClient":
                return fromClient(fromWho, msg);
            case"toServlet":
                returnMsg=toServlet( fromWho, msg);
                break;
            default:

        }
        return returnMsg;
    }
    private TLMsg toServlet(Object fromWho, TLMsg msg) {
        TLMsg dmsg =(TLMsg) msg.getParam("domsg");
        if (dmsg == null) {
            putLog("toServlet 缺少 domsg", LogLevel.WARN, "toServlet");
            return null;
        }
        // token 必须保留到路由之后：TLWUserByToken（clientUser=tokenUser）从 param token 取凭据，
        // 此前在这里 removeParam 导致仅带 body token 的认证永远失败
        return putMsg(this, dmsg);
    }
    private TLMsg fromClient(Object fromWho, TLMsg msg) {
        if (inInterface == null)          // init 时 M_DIRECTININTERFACE 未注册/创建失败
            return null;
        // 每请求新建消息：实例字段共用同一个 TLMsg，任何接收方对消息的改写都会串到并发请求
        TLMsg returnMsg=  putMsg( inInterface,createMsg().setAction("getContentFromUser"));
        if (returnMsg == null)
            return null;
        Object contentObj = returnMsg.getParam("content");
        if (!(contentObj instanceof String))
            return null;
        String jstr = (String) contentObj;
        Map<String, Object> contentmap;
        try {
            contentmap = gson.fromJson(jstr, jsonType);
        }catch (JsonSyntaxException | StackOverflowError e){
            // 深层嵌套 JSON 会让 Gson 递归爆栈（StackOverflowError 不是 Exception）——
            // 与输出侧同口径兜住，不能让它逃逸到 Servlet 入口
            contentmap=null;
            // 只记摘要：完整请求体可能含明文密码/token（bodyExcerpt 已脱敏）
            putLog("客户端发送非json字符;"+bodyExcerpt(jstr),LogLevel.WARN);
        }
        if(contentmap==null )
            return null ;
        Object msgidObj = contentmap.get(MSG_P_MSGID);
        String msgid = msgidObj != null ? String.valueOf(msgidObj) : null;
        TLMsg clientMsg =createMsg().setMsgId(msgid);
        Object datasObj = contentmap.get("datas");
        if(datasObj instanceof Map)
        {
            // 按 Map 接口处理，不依赖 Gson 内部 LinkedTreeMap 具体实现
            @SuppressWarnings("unchecked")
            Map<String, Object> datas = (Map<String, Object>) datasObj;
            datas = (Map<String, Object>) TLDataUtils.jsonDoubleToInt(datas);
            clientMsg.addArgs(datas);
        }
        HttpServletRequest request =getRequest() ;
        String token = request != null ? request.getHeader("Access-User-Token") : null;
        if(token ==null)
        {
            Object tokenObj = contentmap.get("token");
            token = tokenObj != null ? String.valueOf(tokenObj) : null;   // 数字 token 强转 String 会 CCE
        }
        if(token!=null)
           clientMsg.setParam("token",token);
        return putMsg(this,createMsg().setAction("toServlet").setParam("domsg",clientMsg));
    }
}

