package cn.tianlong.tlobject.servletutils.application;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.servletutils.TLRequestContext;

import javax.servlet.ServletContext;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpSession;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

import static cn.tianlong.tlobject.servletutils.TLParamString.*;

/**
 * 创建日期：${Date}${time}
 * 描述:
 * 作者:tianlong
 */
public  class TLWUserInSession extends TLWAbstractUser {
    protected  String useridPrefix;
    protected  int useridPrefixLength;
    public TLWUserInSession(){
        super();
    }
    public TLWUserInSession(String name ){
        super(name);
    }
    public TLWUserInSession(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }

    @Override
    protected void initProperty() {
        super.initProperty();
        if(params!=null  ){
            if( params.get("useridPrefix")!=null)
                useridPrefix=params.get("useridPrefix");
        }
        if(useridPrefix==null)
            useridPrefix=applicationId+"."+name+".";
        useridPrefixLength=useridPrefix.length();
    }
    @Override
    protected TLBaseModule init() {
       return this ;
    }
    @Override
    protected TLMsg removeData(Object fromWho, TLMsg msg) {
        HttpSession userSessionData =getSesstion();
        if(userSessionData ==null)
            return createMsg().setParam(RESULT,false) ;
        String dataName = (String) msg.getParam( USER_P_DATANAMES);
        HashMap <String ,Object> sessionDatas = (HashMap<String, Object>)userSessionData.getAttribute(USER_P_USERDATAS);
        if(sessionDatas ==null)            // 新会话未 save 过：没有数据可删
            return createMsg().setParam(RESULT,true) ;
        boolean removed;
        synchronized (sessionDatas) {
            removed = sessionDatas.containsKey(dataName);
            if (removed) sessionDatas.remove(dataName);
        }
        if (removed)
            userSessionData.setAttribute(USER_P_USERDATAS, sessionDatas);
        return createMsg().setParam(RESULT,true) ;
    }
    @Override
    protected TLMsg getData(Object fromWho, TLMsg msg) {
        HttpSession userSessionData =getSesstion();
        if(userSessionData ==null)
            return createMsg().setParam(RESULT,false) ;
        HashMap <String ,Object> sessionDatas = (HashMap<String, Object>)userSessionData.getAttribute(USER_P_USERDATAS);
        if(sessionDatas ==null)            // 新会话第一次读：返回空而不是 NPE
            return createMsg().setParam(RESULT,false) ;
        String dataName = (String) msg.getParam( USER_P_DATANAMES);
        synchronized (sessionDatas) {
            if(dataName !=null) {
                Object value = sessionDatas.get(dataName);
                TLMsg dataMsg = createMsg().setParam(dataName, value);
                if (value == null)          // key 不存在：与"未登录"一样用 RESULT=false 区分
                    dataMsg.setParam(RESULT, false);
                return dataMsg;
            }
            HashMap <String ,Object> datas =msg.getArgs();
            TLMsg returnMsg =createMsg();
            if (datas == null)          // 没带参数名清单：返回空，不 NPE
                return returnMsg;
            for(String key:datas.keySet())
            {
                returnMsg.setParam(key,sessionDatas.get(key));
            }
            return  returnMsg;
        }
    }
    @Override
    protected TLMsg getAllData(Object fromWho, TLMsg msg) {
        HttpSession userSessionData =getSesstion();
        if(userSessionData ==null)
            return createMsg().setParam(RESULT,false) ;
        HashMap <String ,Object> sessionDatas = (HashMap<String, Object>)userSessionData.getAttribute(USER_P_USERDATAS);
        HashMap <String ,Object> snapshot;
        if (sessionDatas == null) {
            snapshot = null;
        } else {
            synchronized (sessionDatas) {
                snapshot = new HashMap<>(sessionDatas);
            }
        }
        TLMsg returnMsg =createMsg().addArgs(snapshot);   // addArgs 对 null 安全
        return  returnMsg ;
    }
    @Override
    protected TLMsg saveData(Object fromWho, TLMsg msg) {
        HttpSession userSessionData =getSesstion();
        if(userSessionData ==null)
            return createMsg().setParam(RESULT,false) ;
        HashMap <String ,Object> datas =msg.getArgs();
        if (datas == null)          // 不带参数的 saveData：no-op，不能 putAll(null) NPE
            return createMsg().setParam(RESULT,true) ;
        HashMap <String ,Object> sessionDatas = (HashMap<String, Object>)userSessionData.getAttribute(USER_P_USERDATAS);
        if(sessionDatas ==null)
        {
            sessionDatas =new HashMap<>();
            userSessionData.setAttribute(USER_P_USERDATAS,sessionDatas);
        }
        synchronized (sessionDatas) {
            sessionDatas.putAll(datas);
        }
        // 分布式/固化 Session 需要再次 setAttribute 才会标记 dirty 并复制
        userSessionData.setAttribute(USER_P_USERDATAS,sessionDatas);
        return createMsg().setParam(RESULT,true) ;
    }

    @Override
    protected void onOffline(Object fromWho, TLMsg msg) {
    }
    @Override
    protected void setOffline(Object fromWho, TLMsg msg) {
        String userid = (String) msg.getParam(USER_P_USERID);
        HashMap<String,Object> userinfo =getOnlineUserInfo(userid);
        if(userinfo ==null)
            return;
        HttpSession session = (HttpSession) userinfo.get("session");
        if(session ==null)
            return;
        session.invalidate();
    }

    @Override
    protected TLMsg getOnline(Object fromWho, TLMsg msg) {
        HashMap<String,HashMap<String,Object>> myOnline = getOnline() ;
        if(myOnline ==null)
            return createMsg();
        return createMsg().setArgs(myOnline);
    }
    protected HashMap<String,Object> getOnlineUserInfo(String userid){
        ServletContext servletContext = (ServletContext)getModuleInFactory("servletContext");
        Map<String, HashMap<String,Object>>  userTable = (Map<String, HashMap<String, Object>>)servletContext.getAttribute("userTable");
        if(userTable ==null || userTable.isEmpty())
            return null;
        for(String sid : userTable.keySet()){
            HashMap<String,Object> userInfo = userTable.get(sid);
            if(userInfo ==null)
                continue;
            String suserid = (String) userInfo.get(USER_P_USERID);
            if(suserid==null)
                continue;
            // 必须校验本模块前缀：旧实现直接按本模块前缀长度截断，可能误匹配其它用户模块的 id
            if (!suserid.startsWith(useridPrefix))
                continue;
            if(useridFormSesstion(suserid).equals(userid))
               return userInfo;
        }
        return  null;

    }
    protected HashMap<String,HashMap<String,Object>> getOnline() {
        ServletContext servletContext = (ServletContext)getModuleInFactory("servletContext");
        Map<String, HashMap<String,Object>>  userTable = (Map<String, HashMap<String, Object>>)servletContext.getAttribute("userTable");
        if(userTable ==null || userTable.isEmpty())
            return null;
        HashMap<String,HashMap<String,Object>> myOnline = new HashMap<>() ;
        for(String sid : userTable.keySet()){
            HashMap<String,Object> userInfo = userTable.get(sid);
            if(userInfo ==null)
                continue;
            String userid = (String) userInfo.get(USER_P_USERID);
            if(userid==null || userid.length() < useridPrefixLength)   // 外部写入的短 userid
                continue;
            String p =userid.substring(0,useridPrefixLength);
            if(p.equals(useridPrefix))
                myOnline.put(useridFormSesstion(userid),userInfo);
        }
        return  myOnline;
    }
    @Override
    protected void logOut(Object fromWho, TLMsg msg) {
        HttpSession session =getSesstion();
        if (session == null) {      // 非请求线程 / 上下文已失效
            putLog("logOut: 无 session 上下文", LogLevel.DEBUG, "logOut");
            return;
        }
        try {
            session.invalidate();
        } catch (IllegalStateException ignored) {
            // 已被其他线程/超时失效
        }
    }
    @Override
    protected void auToLogin(Object fromWho, TLMsg msg) {

    }

    @Override
    protected TLMsg getLoginState(Object fromWho, TLMsg msg)
    {
        HttpSession userSessionData =getSesstion();
        if(userSessionData ==null)
            return null ;
        String userid = (String) userSessionData.getAttribute(USER_P_USERID);
        if(userid ==null)
            return null ;
        String userName = (String) userSessionData.getAttribute(USER_P_USERNAME);
        ArrayList userRole= (ArrayList)userSessionData.getAttribute(USER_P_ROLE);
        TLMsg returnMsg = createMsg().setParam(USER_P_USERID, useridFormSesstion(userid))
                .setParam(USER_P_ROLE, userRole).setParam(USER_P_USERNAME,userName);
        String userGroup= (String) userSessionData.getAttribute(USER_P_GROUP);
        if( userGroup !=null)
            returnMsg.setParam(USER_P_GROUP,userGroup) ;
        return returnMsg ;
    }

    @Override
    protected TLMsg login(Object fromWho, TLMsg msg) {
        String userName = (String) msg.getParam(USER_P_USERNAME);
        String userid = (String) msg.getParam(USER_P_USERID);
        String userRole= (String) msg.getParam(USER_P_ROLE);
        HttpSession userSessionData =getSesstion();
        if(userSessionData ==null)          // 无 session 上下文（非请求线程）
            return createMsg().setParam(RESULT,false) ;
        if(userid ==null || userid.isEmpty()) {
            // setAttribute(name, null) 在 Servlet 规范里等同 removeAttribute：
            // 登录"成功"但 userid 属性被删掉，后续 getLoginState 全空
            putLog("login: 缺少 userid，登录未生效", LogLevel.WARN, "login");
            return createMsg().setParam(RESULT,false) ;
        }
        // 登录时轮换 Session ID，防 Session Fixation（Servlet 3.1+；无请求上下文/容器不支持时降级）
        HttpServletRequest req;
        if (TLRequestContext.data() != null) {
            req = TLRequestContext.request();
        } else {
            req = null;
            Map<String,HttpServletRequest> requestMap = (Map<String, HttpServletRequest>) getModuleInFactory("servletRequest");
            if (requestMap != null)
                req = requestMap.get(TLRequestContext.mapKey());
        }
        if (req != null) {
            String oldSessionId = userSessionData.getId();
            try {
                req.changeSessionId();
            } catch (RuntimeException e) {
                putLog("login: changeSessionId 不可用，继续使用当前会话: " + e.getMessage(), LogLevel.WARN, "login");
            }
            // Session ID 轮换后，OnlineListener 的 userTable 仍按旧 sessionId 留有条目（重登/换号越积越多）——
            // 清掉旧 id 条目；新 id 由随后的 setAttribute("userid") 事件登记
            try {
                String newSessionId = userSessionData.getId();
                if (newSessionId != null && !newSessionId.equals(oldSessionId)) {
                    javax.servlet.ServletContext ctx = userSessionData.getServletContext();
                    Object ut = ctx != null ? ctx.getAttribute("userTable") : null;
                    if (ut instanceof Map) {
                        synchronized (ut) { ((Map<?, ?>) ut).remove(oldSessionId); }
                    }
                }
            } catch (Exception ignored) { }
        }
        if(params !=null && params.get(USER_P_TIMEOUT)!=null)
           userSessionData.setMaxInactiveInterval(Integer.valueOf(params.get(USER_P_TIMEOUT))*60);
        userSessionData.setAttribute(USER_P_USEROBJ,this);
        userSessionData.setAttribute(USER_P_USERID,SesstionUserid(userid));
        userSessionData.setAttribute(USER_P_USERNAME,userName);
        userSessionData.setAttribute(USER_P_ROLE,roleStrToList(userRole));
        String userGroup= (String) msg.getParam(USER_P_GROUP);
        if(userGroup !=null)
            userSessionData.setAttribute(USER_P_GROUP,userGroup);
        else
            userSessionData.removeAttribute(USER_P_GROUP);   // 切换账号：未提供 group 不能沿用上一用户
        if (!msg.isNull(USER_P_USERDATAS))
        {
            HashMap <String ,Object> sessionDatas = (HashMap<String, Object>) msg.getParam(USER_P_USERDATAS);
            userSessionData.setAttribute(USER_P_USERDATAS,sessionDatas);
        }
        else
            userSessionData.removeAttribute(USER_P_USERDATAS); // 未提供 datas 清掉上一用户的业务数据
        return createMsg().setParam(RESULT,TRUESTR) ;
    }
    protected HttpSession getSesstion () {
        HttpServletRequest request;
        if (TLRequestContext.data() != null) {
            request = TLRequestContext.request();
        } else {
            String requestKey = TLRequestContext.mapKey();
            Map<String,HttpServletRequest> requestMap = (Map<String, HttpServletRequest>) getModuleInFactory("servletRequest");
            if (requestMap == null)          // 非请求线程/上下文未就绪
                return null;
            request = requestMap.get(requestKey);
        }
        if (request == null)
            return null;
        return request.getSession();
    }
     protected  String  SesstionUserid(String userid){
        if(userid ==null)
            return userid ;
        return useridPrefix+userid;
     }
    protected  String   useridFormSesstion(String sesstionUserid){
        if(sesstionUserid ==null)
            return sesstionUserid ;
        if(sesstionUserid.length() <= useridPrefixLength)   // 无前缀/短 id：原样返回，别 substring 越界
            return  sesstionUserid ;
        return  sesstionUserid.substring(useridPrefixLength);
    }
}
