package cn.tianlong.tlobject.servletutils;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import javax.servlet.*;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.File;
import java.util.HashMap;
import java.util.Map;

import static cn.tianlong.tlobject.base.TLParamString.*;
import static cn.tianlong.tlobject.servletutils.TLParamString.M_APPCENTER;

public class TLServlet extends GenericServlet {

    private  String servletName;
    protected Map<String,HttpServletRequest> requestMap;
    protected Map<String,HttpServletResponse>responseMap ;
    protected Map<String,HashMap<String ,Object>>threadDatas ;
    protected TLObjectFactory moduleFactory;
    protected TLBaseModule appCenter;
    /** stop 动作（appCenter）可关闭入口：其余三个入口都有，TLServlet 原来没有 */
    protected volatile boolean isStartup = true;
    public  void setIsStartup (boolean isStartup){
        this.isStartup =isStartup ;
    }

    @Override
    public void init(ServletConfig config) throws ServletException {
        super.init(config);
        servletName =config.getServletName();
        ServletContext context = config.getServletContext();
        String usefactory=config.getInitParameter("usefactory");
        if( usefactory ==null || usefactory.isEmpty())
        {
            usefactory =context.getInitParameter("usefactory");
            if( usefactory ==null || usefactory.isEmpty())
                return;
        }
        moduleFactory= (TLObjectFactory) context.getAttribute(usefactory);
        if(moduleFactory ==null)
            return;
        // 与 Dispatch/Factory/Filter 一致：登记 servletContext（TLWUserInSession.getOnline/setOffline 依赖）
        registInfactory(moduleFactory, "servletContext", context);
        String  initConfigFile=config.getInitParameter("configFileOfFactory");
        if(initConfigFile!=null && !initConfigFile.isEmpty()){
            String  initConfigPath=config.getInitParameter("configPath");
            String configDir ;
            if(initConfigPath==null || initConfigPath.isEmpty())
                configDir=moduleFactory.getConfigDir();
            else {
                // 优先用容器映射出的真实路径；拿不到时与 TLServletFactory/Filter 一致，按进程 CWD 解析
                configDir = context.getRealPath("/WEB-INF/" + initConfigPath);
                if (configDir == null || configDir.isEmpty()) {
                    configDir = new File(initConfigPath).getAbsolutePath();
                    moduleFactory.putLog(servletName + " getRealPath 失败，configDir 回退为 "
                            + configDir, LogLevel.WARN, "servletInit");
                }
            }
           moduleFactory.addConfig(initConfigFile,configDir);
            moduleFactory.putLog(servletName +" is statup,configPath:"+configDir,LogLevel.INFO,"filterInit");
        }
        appCenter = (TLBaseModule) moduleFactory.getModule(M_APPCENTER);
        // 与另外三个入口一致：登记 filter，让 appCenter 的 stop 能关闭本入口（否则 stop 对 TLServlet 无效）
        if (appCenter instanceof TLWAPPCenter) {
            ((TLWAPPCenter) appCenter).setFilter(this);
            ((TLWAPPCenter) appCenter).setFilterName(servletName);
        } else {
            moduleFactory.putLog(servletName + " appCenter is not TLWAPPCenter: "
                            + (appCenter == null ? "null" : appCenter.getClass().getName()),
                    LogLevel.WARN, "servletInit");
        }
        // 只复用外部 factory 已注册的 Map，不在此处创建（未注册时 service 返回 503）
        requestMap = TLServletSharedMaps.getExisting(moduleFactory, "servletRequest");
        responseMap = TLServletSharedMaps.getExisting(moduleFactory, "servletResponse");
        threadDatas = TLServletSharedMaps.getExisting(moduleFactory, "threadDatas");
        if (requestMap == null || responseMap == null || threadDatas == null) {
            moduleFactory.putLog(servletName + " 共享请求上下文 Map 未在工厂注册"
                    + "（requestMap/responseMap/threadDatas），入口将返回服务未就绪",
                    LogLevel.WARN, "servletInit");
        }


    }
    protected void registInfactory(TLObjectFactory modulefactory, String name, Object object) {
        if (modulefactory == null || object == null) {
            return;
        }
        TLMsg registInFactoryMsg = new TLMsg()
                .setAction(FACTORY_REGISTINFACTORY)
                .setParam(FACTORY_P_MODULENAME, name)
                .setParam(INSTANCE, object);
        modulefactory.putMsg(modulefactory, registInFactoryMsg);
    }

    @Override
    public void service(ServletRequest servletRequest, ServletResponse servletResponse)  {
        if(moduleFactory ==null || requestMap ==null || responseMap ==null || threadDatas ==null) {
            try {
                if (servletResponse instanceof HttpServletResponse)
                    ((HttpServletResponse) servletResponse).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                servletResponse.setContentType("text/html;charset=utf-8");
                servletResponse.getWriter().println("<h1>服务未就绪</h1>");
            } catch (java.io.IOException ignored) {}
            return;
        }
        if (!isStartup) {                // appCenter stop 后与其他入口同款提示
            try {
                if (servletResponse instanceof HttpServletResponse)
                    ((HttpServletResponse) servletResponse).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                servletResponse.setContentType("text/html;charset=utf-8");
                servletResponse.getWriter().println("<h1>应用关闭</h1>");
            } catch (java.io.IOException ignored) {}
            return;
        }
        long startTime = System.currentTimeMillis();
        HttpServletRequest request = (HttpServletRequest) servletRequest;
        HttpServletResponse response = (HttpServletResponse) servletResponse;
        HashMap<String ,Object> datas =new HashMap<>();
        datas.put("startTime", startTime);
        TLRequestContext.RequestScope requestScope =
                TLRequestContext.enter(requestMap, responseMap, threadDatas, request, response, datas);
        try {
            String uri = request.getRequestURI();
            if (uri == null || uri.isEmpty())
                return;
            if (appCenter == null) {
                try {
                    if (servletResponse instanceof HttpServletResponse)
                        ((HttpServletResponse) servletResponse).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                    servletResponse.setContentType("text/html;charset=utf-8");
                    servletResponse.getWriter().println("<h1>服务未就绪</h1>");
                } catch (java.io.IOException ignored) {}
                return;
            }
            appCenter.getMsg(moduleFactory, new TLMsg().setAction("start").setParam("uri", uri));
        } catch (Exception e) {
            // 与 TLServletDispatch 一致：业务异常转 500，不把栈甩给容器
            moduleFactory.putLog(e, LogLevel.ERROR, "servletService");
            // 业务可能已获取 OutputStream/提交响应：独立保护 setStatus 与 getWriter，避免异常逃逸或静默丢状态
            try {
                if (!response.isCommitted())
                    response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            } catch (Exception ignored) {}
            try {
                if (!response.isCommitted())
                    response.getWriter().println("<h1>服务器内部错误</h1>");
            } catch (Exception ignored) {}
        } finally {
            TLRequestContext.exit(requestScope);
        }
        long runtime = System.currentTimeMillis() - startTime;
        // 每请求一条：INFO 在高并发下会刷屏，排障时调 DEBUG 即可
        moduleFactory.putLog(servletName + " 运行时间：" + runtime,LogLevel.DEBUG,"doFilter");
    }
}
