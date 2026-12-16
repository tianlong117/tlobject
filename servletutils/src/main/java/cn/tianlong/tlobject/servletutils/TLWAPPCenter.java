package cn.tianlong.tlobject.servletutils;


import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import javax.servlet.ServletContext;
import javax.servlet.http.HttpServletRequest;
import java.util.Map;


/**
 * 创建日期：2018/3/6 on 8:50
 * 描述:
 * 作者:tianlong
 */

public  class TLWAPPCenter extends TLWServModule {
    protected String filterName ;
    private  Object filter ;
    protected volatile String prefixUrl ;
    protected String tlobjectPath="/" ;
    /** 无 context 时临时回退 tlobjectPath；后续 context 注册后请求线程首次使用会重算补齐 contextPath */
    protected volatile boolean prefixUrlNeedsContext = false;
    public TLWAPPCenter(){
        super();
    }
    public TLWAPPCenter(String name ){
       super(name);
    }
    public TLWAPPCenter(String name ,TLObjectFactory modulefactory){
        super(name,modulefactory);
    }

    public void setFilter(Object filter){
        this.filter =filter ;
    }
    public void setFilterName(String filterName){this.filterName =filterName ;}
    @Override
    protected void setModuleParams()
    {
        if(params!=null  ){
            if( params.get("prefixUrl")!=null && !params.get("prefixUrl").isEmpty())
                prefixUrl=params.get("prefixUrl");
            if( params.get("tlobjectPath")!=null && !params.get("tlobjectPath").isEmpty())
                tlobjectPath=params.get("tlobjectPath");
        }
        // 在 setModuleParams() 中
        if (prefixUrl == null) {
            refreshPrefixFromContext();
        }
// 规范化：去掉末尾斜杠（但根路径 "/" 保留）
        if (prefixUrl != null && prefixUrl.length() > 1 && prefixUrl.endsWith("/")) {
            prefixUrl = prefixUrl.substring(0, prefixUrl.length() - 1);
        }
    }

    private void refreshPrefixFromContext() {
        ServletContext context = getContext();
        if (context != null) {
            String contextPath = context.getContextPath();
            prefixUrl = (contextPath == null ? "" : contextPath)
                    + (tlobjectPath != null ? tlobjectPath : "/");
            prefixUrlNeedsContext = false;
        } else {
            // servletContext 尚未注册（appCenter 被提前实例化/非容器场景）：
            // 先回退 tlobjectPath；标记待 context 注册后由请求入口首次使用时重算补齐 contextPath
            prefixUrl = tlobjectPath != null ? tlobjectPath : "/";
            prefixUrlNeedsContext = true;
        }
    }

    private void ensurePrefixUrlContext() {
        if (prefixUrlNeedsContext) {
            ServletContext context = getContext();
            if (context != null) {
                String contextPath = context.getContextPath();
                String p = (contextPath == null ? "" : contextPath)
                        + (tlobjectPath != null ? tlobjectPath : "/");
                if (p.length() > 1 && p.endsWith("/"))
                    p = p.substring(0, p.length() - 1);
                prefixUrl = p;
                prefixUrlNeedsContext = false;
            }
        }
    }
    @Override
    protected TLBaseModule init() {
        return this ;
    }
    @Override
    public void runStartMsg(){
        super.runStartMsg();
        if( params !=null && params.get("defaultClientUser")!=null)
        {
            TLMsg returnMsg =putMsg(params.get("defaultClientUser"),createMsg().setAction("getClient"));
            if (returnMsg != null) {
                Object clientObj = returnMsg.getParam("client");
                if (clientObj != null)
                    params.put("defaultClient", String.valueOf(clientObj));
            }
        }
    }
    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg=null;
        switch (msg.getAction()) {
            case "getDefaultUser":
                returnMsg=getDefaultUser(fromWho, msg);
                break;
            case "getUserObj":
                String userObj =getUserObjName();
                returnMsg=createMsg().setParam("userObj",userObj);
                break;
            case "getDefaultClient":
                returnMsg = getDefaultClient(fromWho, msg);
                break;
            case "getClient":
                String client=getClient();
                returnMsg = createMsg().setParam("client",client);
                break;
            case "start":
                returnMsg = start(fromWho,msg);
                break;
            case "end":
                end(fromWho,msg);
                break;
            case "stop":
                returnMsg=stop(fromWho,msg);
                break;
            case "getRequestNumber":
                returnMsg=getRequestNumber(fromWho,msg);
                break;
            case "dispatchUrl":
                returnMsg=dispatchUrl(fromWho,msg);
                break;
            case "setThreadData":
               setThreadData(fromWho,msg);
                break;
            case "getThreadData":
                returnMsg=getThreadData(fromWho,msg);
                break;
            default:
                putError("no action");
        }
        return returnMsg ;
    }

    protected void end(Object fromWho, TLMsg msg) {
        // start 未执行/非请求线程时 startTime 为 null：原来拆箱会 NPE
        Object startObj = getThreadData("startTime");
        if (!(startObj instanceof Number))
            return;
        long runtime = System.currentTimeMillis() - ((Number) startObj).longValue();
        putLog(filterName+ " 运行时间：" + runtime,LogLevel.INFO,"end");
    }

    private TLMsg getRequestNumber(Object fromWho, TLMsg msg) {
        int requestNumber =0;
        Map<String,HttpServletRequest> requestMap = (Map<String, HttpServletRequest>) getModuleInFactory("servletRequest");
        if(requestMap !=null)
            requestNumber =requestMap.size();
        return createMsg().setParam(RESULT,requestNumber);
    }

    private TLMsg stop(Object fromWho, TLMsg msg) {
        if(filter instanceof  TLFilterWithSingleFactory)
            ((TLFilterWithSingleFactory)filter).setIsStartup(false);
        else  if(filter instanceof  TLServletFactory)
            ((TLServletFactory)filter).setIsStartup(false);
        else  if(filter instanceof  TLServletDispatch)      // 四入口里唯一漏掉的：它也有 setIsStartup
            ((TLServletDispatch)filter).setIsStartup(false);
        else  if(filter instanceof  TLServlet)
            ((TLServlet)filter).setIsStartup(false);
        return createMsg().setParam(RESULT,true);
    }

    private void setThreadData(Object fromWho, TLMsg msg) {
        String varname = (String) msg.getParam("varname");
        Object  value =msg.getParam("value");
        setThreadData(varname,value);
    }
    private TLMsg getThreadData(Object fromWho, TLMsg msg) {
        String varname = (String) msg.getParam("varname");
        Object  value =getThreadData(varname);
        return createMsg().setParam("value",value);
    }

    protected String getUserObjName() {
        String userObj = (String) getThreadData("userObj");
        if(userObj ==null)
            userObj= params == null ? null : params.get("defaultClientUser");
        return userObj ;
    }
    protected String getClient()
    {
        String userObj =  getUserObjName();
        if (userObj == null || userObj.isEmpty())     // 未配置 defaultClientUser：putMsg(null,...) 会 NPE
            return null;
        TLMsg returnMsg =putMsgIfMissingOk(userObj,createMsg().setAction("getClient"));
        if (returnMsg == null)
            return null;
        Object clientObj = returnMsg.getParam("client");
        return clientObj == null ? null : String.valueOf(clientObj);
    }
    private TLMsg getDefaultClient(Object fromWho, TLMsg msg) {
        return createMsg().setParam("client", params == null ? null : params.get("defaultClient"));
    }

    private TLMsg getDefaultUser(Object fromWho, TLMsg msg) {
       return createMsg().setParam("userObj", params == null ? null : params.get("defaultClientUser"));
    }


    private TLMsg dispatchUrl(Object fromWho, TLMsg msg) {
        // 与 start() 保持一致：返回 urlMap 的处理结果（null 是正常结果，如验证码/图片/SSE 已写响应）
        return putMsgIfMissingOk("urlMap",
                createMsg().setAction("doWithUrl").setParam("url", msg.getParam("url")));
    }


    protected TLMsg start(Object fromWho, TLMsg msg) {
        String url = (String) msg.getParam("url");
        if (url == null) {
            String uri = (String) msg.getParam("uri");
            if (uri == null) {
                return null;
            }
            url = resolveUrlFromUri(uri);
            msg.removeParam("uri");
        }
        // 同 dispatchUrl：null 响应是正常语义，不能再写第二遍错误
        return putMsgIfMissingOk("urlMap", msg.setAction("doWithUrl").setParam("url", url));
    }

    /**
     * 从请求 uri 解析 urlMap 使用的 url。
     * <p>① prefixUrl 为 "/"（root context + 默认 tlobjectPath）时不能截：否则 "/baidu" 变 "baidu"，
     * 路由表里按 "/baidu" 配的映射永远查不到；<br>
     * ② 只有 uri 真正以 prefixUrl 开头且其后是路径边界时才截，避免 "/demolition" 误吃 "/demo"。</p>
     */
    protected String resolveUrlFromUri(String uri) {
        String url = uri;
        ensurePrefixUrlContext();
        String currentPrefix = prefixUrl;
        if (currentPrefix != null && !currentPrefix.isEmpty() && !"/".equals(currentPrefix)
                && uri.startsWith(currentPrefix)
                && (uri.length() == currentPrefix.length() || uri.charAt(currentPrefix.length()) == '/')) {
            url = uri.substring(currentPrefix.length());
        }
        // 截取后为空（如 uri 恰好等于 prefixUrl）：设为根路径，保证后续路由能找到默认映射
        if (url.isEmpty())
            url = "/";
        return url;
    }
}
