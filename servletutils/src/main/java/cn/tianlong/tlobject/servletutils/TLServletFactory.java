package cn.tianlong.tlobject.servletutils;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import javax.servlet.*;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static cn.tianlong.tlobject.base.TLParamString.*;
import static cn.tianlong.tlobject.servletutils.TLParamString.M_APPCENTER;

public class TLServletFactory extends GenericServlet {

    private  String servletName;
    protected Map<String,HttpServletRequest> requestMap;
    protected Map<String,HttpServletResponse>responseMap ;
    protected Map<String,HashMap<String ,Object>>threadDatas ;
    protected TLObjectFactory moduleFactory;
    /** usefactory 关联的外部共享 factory：只在本地登记，destroy 时解除关联而不销毁对方 */
    protected TLObjectFactory borrowedFactory;
    protected String borrowedFactoryName;
    protected TLBaseModule appCenter;
    protected volatile boolean isStartup =true ;
    protected int initialCapacity=256;
    /** destroy 最多等待在途请求秒数（默认 10，小于 Tomcat 默认 20s 卸载超时） */
    protected int destroyWaitSeconds = 10;
    public  void setIsStartup (boolean isStartup){
        this.isStartup =isStartup ;
    }
    public  int getNowRequestNumber(){
        return requestMap == null ? 0 : requestMap.size();   // startup=no 时三张表未初始化
    }
    @Override
    public void init(ServletConfig config) throws ServletException {
        super.init(config);
        servletName =config.getServletName();
        String  startup=config.getInitParameter("startup");
        if(startup !=null && startup.equals("no"))
        {
            System.out.println(servletName+" has no statup");
            isStartup =false ;
            return;
        }
        String  initialCapacityOfConf=config.getInitParameter("initialCapacity");
        if(initialCapacityOfConf !=null && !initialCapacityOfConf.isEmpty() )
            initialCapacity= Integer.parseInt(initialCapacityOfConf);
        String destroyWaitConf = config.getInitParameter("destroyWaitSeconds");
        if (destroyWaitConf != null && !destroyWaitConf.trim().isEmpty()) {
            try { destroyWaitSeconds = Math.max(0, Integer.parseInt(destroyWaitConf.trim())); }
            catch (NumberFormatException ignored) {}
        }
        String  initConfigPath=config.getInitParameter("configPath");
        if(initConfigPath==null || initConfigPath.isEmpty())
            initConfigPath="conf";
        ServletContext context = config.getServletContext();
        String logConfigFile =context.getRealPath("/WEB-INF/"+initConfigPath+"/log4j2.xml");
        // war 未解压/内嵌容器时 getRealPath 返回 null：System.setProperty(key, null) 会 NPE，且
        // "null/conf" 这种拼接后 configDir 必然不可用——判空后回退，让工厂走"配置不可用"的明确报错
        if (logConfigFile != null)
            System.setProperty("log4j.configurationFile",logConfigFile);
        else
            System.out.println(servletName + ": getRealPath(/WEB-INF/" + initConfigPath
                    + "/log4j2.xml) 返回 null，跳过 log4j 配置路径设置（使用 classpath 默认配置）");
        String webInfRealPath = context.getRealPath("/WEB-INF");
        String configDir;
        if (webInfRealPath != null)
            configDir = webInfRealPath + File.separator + initConfigPath;
        else {
            configDir = new File(initConfigPath).getAbsolutePath();
            System.out.println(servletName + ": getRealPath(/WEB-INF) 返回 null，configDir 回退为 "
                    + configDir);
        }
        String  initConfigFile=config.getInitParameter("configFileOfFactory");
        if(initConfigFile==null || initConfigFile.isEmpty())
            initConfigFile="moduleFactory_config.xml";
        String factoryConfigFile = configDir +File.separator + initConfigFile;
        moduleFactory = new TLObjectFactory(servletName,factoryConfigFile,configDir);
        moduleFactory.startFactory(null,null);
        context.setAttribute( servletName, moduleFactory);
        registInfactory(moduleFactory, "servletContext", context);
        // 与 TLServletDispatch / TLFilterWithSingleFactory 同款：已有则复用，不覆盖注册（原子互斥）
        requestMap = TLServletSharedMaps.getOrRegister(moduleFactory, "servletRequest", initialCapacity, servletName);
        responseMap = TLServletSharedMaps.getOrRegister(moduleFactory, "servletResponse", initialCapacity, servletName);
        threadDatas = TLServletSharedMaps.getOrRegister(moduleFactory, "threadDatas", initialCapacity, servletName);
        moduleFactory.putLog(servletName+" is statup,configPath:"+configDir,LogLevel.INFO,"filterInit");
        String usefactory=config.getInitParameter("usefactory");
        if( usefactory ==null || usefactory.isEmpty())
            usefactory =context.getInitParameter("usefactory");
        if( usefactory !=null && !usefactory.isEmpty())
        {
            TLObjectFactory factory= (TLObjectFactory) context.getAttribute(usefactory);
            if(factory !=null)
            {
                borrowedFactory = factory;
                borrowedFactoryName = usefactory;
                registInfactory(moduleFactory, usefactory, factory);
                registInfactory(factory, servletName, moduleFactory);
            }
            else {
                moduleFactory.putLog(servletName + " usefactory='" + usefactory
                        + "' 在 ServletContext 中未找到对应 factory，忽略关联", LogLevel.WARN, "servletInit");
            }
        }
        moduleFactory.boot();
        appCenter = (TLBaseModule) moduleFactory.getModule(M_APPCENTER);
        // 与 TLServletDispatch / Filter 一致：appCenter 未配置或配错类时不能盲转
        if (appCenter instanceof TLWAPPCenter) {
            ((TLWAPPCenter) appCenter).setFilter(this);
            ((TLWAPPCenter) appCenter).setFilterName(servletName);
        } else {
            moduleFactory.putLog(servletName + " appCenter is not TLWAPPCenter: "
                    + (appCenter == null ? "null" : appCenter.getClass().getName()),
                    LogLevel.ERROR, "servletInit");
        }
    }
    @Override
    public void service(ServletRequest servletRequest, ServletResponse servletResponse) throws IOException {
        if(isStartup ==false){
            if (servletResponse instanceof HttpServletResponse)
                ((HttpServletResponse) servletResponse).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            servletResponse.setContentType("text/html;charset=utf-8");//设置编码格式，以防前端页面出现中文乱码
            PrintWriter printWriter = servletResponse.getWriter();//创建输出流
            printWriter.println("<h1>应用关闭</h1>");
            printWriter.flush();
            return;
        }
        // init 因 usefactory 找不到而提前返回时，三张表仍为 null——不能直接 put
        if(moduleFactory ==null || requestMap ==null || responseMap ==null || threadDatas ==null
                || appCenter ==null) {
            try {
                if (servletResponse instanceof HttpServletResponse)
                    ((HttpServletResponse) servletResponse).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                servletResponse.setContentType("text/html;charset=utf-8");
                servletResponse.getWriter().println("<h1>服务未就绪</h1>");
            } catch (java.io.IOException ignored) {}
            return;
        }
        long startTime = System.currentTimeMillis();
        HttpServletRequest request = (HttpServletRequest) servletRequest;
        HttpServletResponse response = (HttpServletResponse) servletResponse;
        HashMap<String ,Object> datas =new HashMap<>();
        datas.put("startTime",startTime);
        TLRequestContext.RequestScope requestScope =
                TLRequestContext.enter(requestMap, responseMap, threadDatas, request, response, datas);
        try {
            String uri= request.getRequestURI();
            if (uri == null || uri.isEmpty())
                return ;
            appCenter.getMsg(moduleFactory, new TLMsg().setAction("start").setParam("uri",uri));
        } catch (Exception e) {
            // 与 TLServletDispatch 一致：业务异常转 500，不把栈甩给容器
            moduleFactory.putLog(e, LogLevel.ERROR, "servletService");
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
        // 每请求一条：INFO 在高并发下会刷屏
        moduleFactory.putLog(servletName + " 运行时间：" + runtime,LogLevel.DEBUG,"doFilter");
    }
    @Override
    public void destroy() {
        if (!isStartup)
            return;
        isStartup = false;
        int sessionNumb = responseMap == null ? 0 : responseMap.size();
        int waited = 0;
        while (sessionNumb != 0 && waited < destroyWaitSeconds) {
            try {
                Thread.sleep(1000);
                waited++;
                sessionNumb = responseMap == null ? 0 : responseMap.size();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        unlinkBorrowedFactory();
        if (moduleFactory != null) {
            try {
                moduleFactory.destroyModule();
            } catch (Exception e) {
                try { moduleFactory.putLog(e, LogLevel.WARN, "destroy"); }
                catch (Throwable ignored) {}
            }
        }
        super.destroy();
    }

    /** 解除与外部 usefactory 的循环注册，避免 destroyModule 误把外部共享 factory 当自有模块处理 */
    private void unlinkBorrowedFactory() {
        if (moduleFactory != null && borrowedFactoryName != null) {
            try {
                moduleFactory.putMsg(moduleFactory, new TLMsg().setAction(FACTORY_REMOVEFROMFACTORY)
                        .setParam(FACTORY_P_MODULENAME, borrowedFactoryName));
            } catch (Throwable t) {
                try { moduleFactory.putLog("unlink usefactory module error: " + t, LogLevel.WARN, "destroy"); }
                catch (Throwable ignored) {}
            }
        }
        if (borrowedFactory != null && servletName != null) {
            try {
                borrowedFactory.putMsg(borrowedFactory, new TLMsg().setAction(FACTORY_REMOVEFROMFACTORY)
                        .setParam(FACTORY_P_MODULENAME, servletName));
            } catch (Throwable t) {
                try { borrowedFactory.putLog("unlink servlet in borrowed factory error: " + t, LogLevel.WARN, "destroy"); }
                catch (Throwable ignored) {}
            }
        }
        borrowedFactory = null;
        borrowedFactoryName = null;
    }

    protected void registInfactory(TLObjectFactory modulefactory, String name, Object object)
    {
        TLMsg registInFactoryMsg = new TLMsg().setAction(FACTORY_REGISTINFACTORY)
                .setParam(FACTORY_P_MODULENAME, name)
                .setParam(INSTANCE, object);
        modulefactory.putMsg(modulefactory, registInFactoryMsg);
    }
}
