package cn.tianlong.tlobject.modules;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLModuleConfig;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.utils.TLDataUtils;
import cn.tianlong.tlobject.utils.TLMsgUtils;
import org.xmlpull.v1.XmlPullParser;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static java.lang.System.exit;
import org.apache.commons.cli.ParseException;
import org.apache.commons.cli.*;
/**
 * 程序启动模块类
 */
public class TLAppStartUp extends TLBaseModule {
    static TLObjectFactory appFactory ;
    /**
     * 最近一次完整启动成功的根应用工厂（子应用启动不覆盖；启动失败不绑定；同 JVM 顺序启动新根应用会刷新）。
     * 静态 shutdown() 关的是整个应用树。
     * appFactory 静态字段保留给既有子类/外部代码兼容（子类自声明的 appFactory 仍是各自协议的一部分）。
     */
    private static volatile TLObjectFactory topFactory;
    /** 当前线程最近一次成功 startup() 的工厂：runAppByClass 调完子类 main 后回读，避免读到其它应用的陈旧静态值 */
    private static final ThreadLocal<TLObjectFactory> LAST_STARTED_FACTORY = new ThreadLocal<>();
    /** 子应用启动标记：子应用 startup 不绑定 topFactory（根应用由外层的根 startup 成功后绑定） */
    private static final String SUB_APP_STARTUP_FLAG = "__tlSubAppStartup";
    /** 同步子应用启动（经 runAppByClass 调用子类 main）时在当前线程标记为子应用 */
    private static final ThreadLocal<Boolean> IN_SUB_APP_STARTUP = new ThreadLocal<>();
    /** 异步子应用默认等待超时（毫秒）：防止子应用卡死时父应用启动永久挂起；<=0 表示不限（可配 asyncAppStartTimeoutMs） */
    private static final long DEFAULT_ASYNC_APP_START_TIMEOUT_MS = 60000L;
    protected String appName ;
    protected HashMap<String, HashMap<String, String>> appModules;
    public TLAppStartUp() {
        super();
    }
    public TLAppStartUp(String name) {
        super(name);
    }
    public TLAppStartUp(String name, TLObjectFactory moduleFactory) {
        super(name, moduleFactory);
    }
    @Override
    protected Object setConfig() {
        String configDir = moduleFactory != null ? moduleFactory.getConfigDir() : "";
        myConfig config = new myConfig(configFile,configDir);
        mconfig = config;
        super.setConfig();
        appModules = config.getTables();
        return config;
    }
    public static void  main (String[] args ) {

        HashMap<String,String> argsMap =parseArgs(args) ;
        boolean checkArgsResult =checkArgs(argsMap);
        if(checkArgsResult==false)
            return;
        main0( argsMap);
    }
    public static void  main0 (HashMap<String,String> argsMap ) {

        TLAppStartUp instance = new TLAppStartUp("serverStartup");
        instance.startup( argsMap);
    }
    public static HashMap<String,String>  parseArgs(String[] args){
        // create Options object
        Options options = new Options();
        // Create a Parser
        CommandLineParser parser = new BasicParser( );
        options.addOption("d", "configPath", true, "配置文件目录");
        options.addOption("n", "appname", true, "应用名称" );
        options.addOption("m", "factoryConfigFile", true, "模块工厂配置文件名称");
        options.addOption("f", "appconfigFile", true, "应用配置文件" );
        options.addOption("h", "help", false, "帮助");
        // Parse the program arguments

        CommandLine commandLine ;
        try {
            commandLine = parser.parse( options, args );
        } catch (ParseException e) {
            throw new RuntimeException(e);
        }
        if( commandLine.hasOption('h') ) {
            printHelp();      // 原来只打一句 "Help Message"，真正的用法说明永远看不到
            exit(0);
        }
        HashMap<String,String> argsMap =new HashMap<>() ;
        if(commandLine.hasOption('d'))
            argsMap.put("configPath",commandLine.getOptionValue('d'));
        if(commandLine.hasOption('n'))
            argsMap.put("appName",commandLine.getOptionValue('n'));
        if(commandLine.hasOption('m'))
            argsMap.put("factoryConfigFile",commandLine.getOptionValue('m'));
        if(commandLine.hasOption('f'))
            argsMap.put("configFile",commandLine.getOptionValue('f'));
        return argsMap ;
    }
    public static boolean checkArgs(HashMap<String,String> argsMap)
    {
        if(!argsMap.containsKey("configPath"))
        {
            System.out.println("缺少配置文件路径");
            return false ;
        }
        return true ;
    }
    public static void printHelp(){
        String helpStr ="用法:TLAppStartUp -d 配置文件路径 -m 工厂配置文件 -f 应用启动配置文件 -n 应用名称 \n";
        helpStr=helpStr+" 参数说明： \n";
        helpStr=helpStr+"  -- 如配置文件路径不以/开头，则默认CLASSPATH/conf/配置文件路径 \n";
        helpStr=helpStr+"  -- 工厂配置文件可缺省，缺省默认"+MODULEFACTORY + "_config.xml \n";
        helpStr=helpStr+"  -- 应用启动配置文件可缺省 \n";
        helpStr=helpStr+"  -- 应用名称可缺省 \n";
        System.out.println(helpStr);
    }
    public  TLObjectFactory startup(String[] args) {
        String appName = null;
        String configdir = "/";
        String factoryConfigFile = null;
        if (args == null || args.length < 1 || args.length > 4)
        {
            println("参数不能为空,或者数量不匹配");
            return null ;
        }
        configdir = args[0];
        factoryConfigFile = args.length > 1 ? args[1] : null;
        configFile = args.length > 2 ? args[2] : null;
        appName = args.length > 3 ? args[3] : null;
        HashMap<String,Object> argsMap =new HashMap<>() ;
        argsMap.put("appName",appName);
        argsMap.put("configPath",configdir);
        argsMap.put("factoryConfigFile",factoryConfigFile);
        argsMap.put("configFile",configFile);
        return startup(argsMap);
    }
    public  TLObjectFactory startup(HashMap argsMap) {
        boolean subAppStartup = isSubAppStartup(argsMap);
        appName = (String) argsMap.get("appName");
        if(appName ==null)
            appName=name;
        String configdir = (String) argsMap.get("configPath");
        String factoryConfigFile = (String) argsMap.get("factoryConfigFile");
        configFile = (String) argsMap.get("configFile");
        HashMap<String, String> params = (HashMap<String, String>) argsMap.get("params");
        if (factoryConfigFile == null)
            factoryConfigFile = MODULEFACTORY + "_config.xml";
        if (configdir == null)
            configdir = CLASSPATH+ File.separator;
        String classPath =TLObjectFactory.getSysClassPath();
        println("classPath  : "+classPath);
        String realConfigDir = TLObjectFactory.getConfigRealPath(configdir,classPath,null);
        println("realConfigDir  : "+realConfigDir);
        moduleFactory = TLObjectFactory.getInstance(realConfigDir, factoryConfigFile);
        moduleFactory.setClassPath(classPath);
        moduleFactory.startFactory(null,null);
        moduleFactory.boot();
        // 启动横幅补 user.dir：配置里的相对路径（./data、./data/traces、jdbc:sqlite:data/aiagent.db 等）
        // 一律按【进程工作目录】解析——从不同目录启动会读到不同的数据环境（看似"数据丢了"），排障第一现场。
        // 放在 boot() 之后是因为 putLog 要经工厂取 log 模块（更早调用工厂未就绪）
        putLog("user.dir : " + System.getProperty("user.dir")
                        + "    （相对路径配置如 ./data/traces、data/aiagent.db 按此目录解析）",
                LogLevel.INFO);
        appFactory =moduleFactory ;
        LAST_STARTED_FACTORY.set(moduleFactory);
        modules.put(MODULEFACTORY,moduleFactory);
        if (configFile != null) {
            configFile = TLObjectFactory.joinPath(realConfigDir, configFile);
            start(configFile, params);
        } else
            start(null, params);
        addAppModules();
        // 子应用启动（同步或异步）会改写共享静态字段/ThreadLocal：在 runStartMsg()/run() 之前
        // 恢复为本应用工厂，避免本应用的启动消息与 run 读到最后一个子应用的工厂
        restoreOwnAppStatics();
        runStartMsg();
        run();
        restoreOwnAppStatics();
        // 只有完整启动成功的根应用才绑定静态 shutdown 入口；子应用不覆盖，启动失败不绑定
        if (!subAppStartup)
            topFactory = moduleFactory;
        return  moduleFactory ;
    }

    private boolean isSubAppStartup(HashMap argsMap) {
        if (Boolean.TRUE.equals(IN_SUB_APP_STARTUP.get()))
            return true;
        if (argsMap == null)
            return false;
        Object marker = argsMap.get(SUB_APP_STARTUP_FLAG);
        return marker != null && Boolean.parseBoolean(String.valueOf(marker));
    }

    private void restoreOwnAppStatics() {
        LAST_STARTED_FACTORY.set(moduleFactory);
        appFactory = moduleFactory;
    }

    private long resolveAsyncStartTimeoutMs(HashMap<String, String> appConfig) {
        Long v = null;
        if (appConfig != null)
            v = TLDataUtils.getLongParam(appConfig.get("asyncStartTimeoutMs"), null);
        if (v == null && params != null)
            v = TLDataUtils.getLongParam(params.get("asyncAppStartTimeoutMs"), null);
        return v != null ? v : DEFAULT_ASYNC_APP_START_TIMEOUT_MS;
    }

    private void addAppModules() {
        if(appModules ==null )
            return;
        List<ThreadTask> asyncTasks = new ArrayList<>();
        List<Long> asyncTimeouts = new ArrayList<>();
        for(String appName  : appModules.keySet())
        {
            HashMap<String,String> appConfig =appModules.get(appName);
            appConfig.put("appName",appName) ;
            String waitFlag =appConfig.get("waitFlag");
            if(waitFlag ==null || waitFlag.isEmpty() || Boolean.parseBoolean(waitFlag)!=false)
               startAppModule(appConfig);
            else {
                TLMsg msg =createMsg().setAction("startup").setWaitFlag(false);
                TLMsgUtils.mapToMsg(msg,appConfig);
                TLMsg r = putMsg(this,msg);
                // 记录异步启动任务：addAppModules 返回后父应用紧接着 runStartMsg()，
                // 必须等子应用注册完成再继续，否则 startMsg 消息可能发往尚未注册的子应用。
                // 注意：线程池路径的 ThreadTask 从未 start()，不能 Thread.join（对未启动线程立即返回），
                // 必须用 doneSignal latch 等待（与 putMsgByThread 同款）。
                Object task = r == null ? null : r.getParam(THREADPOOL_TASK);
                if (task instanceof ThreadTask) {
                    asyncTasks.add((ThreadTask) task);
                    asyncTimeouts.add(resolveAsyncStartTimeoutMs(appConfig));
                }
                else if (r != null && Boolean.TRUE.equals(r.getParam(TASKRESULTTIMEOUT)))
                    putLog(this.appName + " 异步启动提交失败: " + appName, LogLevel.ERROR, "addAppModules");
            }
        }
        // 允许子应用并行启动，但全部收口后才返回（保证注册先于父应用 startMsg）；
        // 等待带超时（默认 60s，可配 asyncAppStartTimeoutMs 或单应用 asyncStartTimeoutMs，<=0 不限），
        // 避免某个子应用启动卡死时父应用启动流程永久挂起
        for (int i = 0; i < asyncTasks.size(); i++) {
            ThreadTask task = asyncTasks.get(i);
            long timeoutMs = asyncTimeouts.get(i);
            CountDownLatch latch = new CountDownLatch(1);
            task.setDoneSignal(latch);
            try {
                if (timeoutMs > 0) {
                    if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS))
                        putLog(this.appName + " 异步子应用启动等待超时(" + timeoutMs
                                + "ms)，父应用继续启动", LogLevel.WARN, "addAppModules");
                } else {
                    latch.await();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }
    private void startAppModule(HashMap<String,String> appConfig){
         if (appConfig == null)
             return;
         // 标记子应用启动：子 startup 不绑定/不刷新静态 topFactory（根应用由外层 startup 成功后绑定）
         appConfig.put(SUB_APP_STARTUP_FLAG, "true");
         String registAppName =appConfig.get("registAppName");
         if(registAppName ==null || registAppName.isEmpty())
             registAppName = this.appName ;
         String startUpclass =appConfig.get("startUpclass");
         String appName =appConfig.get("appName");
         TLAppStartUp appStartUp ;
         if(startUpclass !=null && !startUpclass.isEmpty())
         {
             if(!appConfig.containsKey("configPath") || !appConfig.containsKey("factoryConfigFile"))
             {
                 TLObjectFactory factory = runAppByClass(startUpclass);
                 if(factory ==null)
                     return;
                 registInfactory(moduleFactory, appName, factory);
                 registInfactory(factory,  registAppName, moduleFactory);
                 return;
             }
             else
                 appStartUp = (TLAppStartUp)getObject(startUpclass);
         }
         else
             appStartUp = new TLAppStartUp(appName);
         if(appStartUp ==null)
         {
             putLog(this.appName+" app模块加载失败:"+appName,LogLevel.ERROR,"addAppModules");
             return;
         }
         TLObjectFactory factory =appStartUp.startup(appConfig);
         if(factory ==null)
             return;
         putLog(this.appName+" 加载app模块:"+appName,LogLevel.DEBUG,"addAppModules");
         registInfactory(moduleFactory, appName, factory);
         registInfactory(factory,  registAppName, moduleFactory);
     }
    private  TLObjectFactory runAppByClass(String startUpclass) {
        // 子类 main 可能直接调用 startup(argsMap)（无子应用标记）：当前线程临时标记为子应用启动，
        // 保证其 startup 不绑定静态 topFactory
        Boolean prevSub = IN_SUB_APP_STARTUP.get();
        IN_SUB_APP_STARTUP.set(Boolean.TRUE);
        try {
            return doRunAppByClass(startUpclass);
        } finally {
            if (prevSub == null)
                IN_SUB_APP_STARTUP.remove();
            else
                IN_SUB_APP_STARTUP.set(prevSub);
        }
    }
    private  TLObjectFactory doRunAppByClass(String startUpclass) {
        TLObjectFactory  myfactory ;
        Class<?> startUpClazz = null;
        try {
            startUpClazz = Class.forName(startUpclass);
        } catch (ClassNotFoundException e) {
            putLog(this.appName+"无法加载模块"+startUpclass,LogLevel.ERROR,"addAppModules");
            return null;
        }
        Method startMethod = null;
        try {
            startMethod = startUpClazz.getMethod("startModule", String[].class);
        } catch (NoSuchMethodException e) {
            putLog(this.appName+"加载模块，模块缺失startMethod方法"+startUpclass,LogLevel.DEBUG,"addAppModules");
        }
        if(startMethod !=null)
        {
            try {
                // 传空数组而非 null：子应用 main/startModule 里对 args.length 的访问不再 NPE
                String[] s = new String[0];
                myfactory= (TLObjectFactory) startMethod.invoke(null, (Object)s);
            } catch (IllegalAccessException e) {
                putLog(this.appName+"加载模块，main方法非法运行"+startUpclass+" "+e,LogLevel.ERROR,"addAppModules");
                return null;
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                putLog(this.appName+"加载模块，main方法运行错误"+startUpclass+" "+cause,LogLevel.ERROR,"addAppModules");
                if (cause instanceof Exception)
                    putLog((Exception) cause, LogLevel.ERROR, "addAppModules");
                return null;
            }
            return myfactory ;
        }
        //
        Method mainMethod = null;
        try {
            mainMethod = startUpClazz.getMethod("main", String[].class);
        } catch (NoSuchMethodException e) {
            putLog(this.appName+"加载模块，模块缺失main方法"+startUpclass,LogLevel.ERROR,"addAppModules");
            return null;
        }
        // 沿父类链查找 appFactory 字段，必须在调用 main 之前解析：
        // 子类（如 testMain）自声明的静态字段由它自己的 main 赋值；只有继承到 TLAppStartUp 的共享静态字段时，
        // 才走 LAST_STARTED_FACTORY 回读——共享静态在多应用下指向最后启动的子应用，不能兜底读到陈旧值
        Field field = null;
        boolean inheritedFromBase = false;
        try {
            for (Class<?> c = startUpClazz; c != null; c = c.getSuperclass()) {
                try {
                    field = c.getDeclaredField("appFactory");
                    break;
                } catch (NoSuchFieldException ignored) { }
            }
            if (field == null) {
                putLog(this.appName+"加载模块，app工厂获得错误"+startUpclass+"（未声明 appFactory 字段）",
                        LogLevel.ERROR,"addAppModules");
                return null;
            }
            field.setAccessible(true);
            inheritedFromBase = field.getDeclaringClass() == TLAppStartUp.class;
        } catch (SecurityException e) {
            putLog(this.appName+"加载模块，app工厂获得错误"+startUpclass+" "+e,LogLevel.ERROR,"addAppModules");
            return null;
        }
        TLObjectFactory prevStarted = inheritedFromBase ? LAST_STARTED_FACTORY.get() : null;
        if (inheritedFromBase)
            LAST_STARTED_FACTORY.set(null);
        try {
            String[] s = new String[0];
            mainMethod.invoke(null, (Object)s);
        } catch (IllegalAccessException e) {
            if (inheritedFromBase) LAST_STARTED_FACTORY.set(prevStarted);
            putLog(this.appName+"加载模块，main方法非法运行"+startUpclass+" "+e,LogLevel.ERROR,"addAppModules");
            return null;
        } catch (InvocationTargetException e) {
            if (inheritedFromBase) LAST_STARTED_FACTORY.set(prevStarted);
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            putLog(this.appName+"加载模块，main方法运行错误"+startUpclass+" "+cause,LogLevel.ERROR,"addAppModules");
            if (cause instanceof Exception)
                putLog((Exception) cause, LogLevel.ERROR, "addAppModules");
            return null;
        }
        try {
            if (inheritedFromBase) {
                TLObjectFactory started = LAST_STARTED_FACTORY.get();
                LAST_STARTED_FACTORY.set(prevStarted);
                if (started == null) {
                    putLog(this.appName+"加载模块，app工厂获得错误"+startUpclass+"（main 未启动应用）",
                            LogLevel.ERROR,"addAppModules");
                    return null;
                }
                return started;
            }
            myfactory = (TLObjectFactory) field.get(null) ;
            if (myfactory == null)
                putLog(this.appName+"加载模块，app工厂获得错误"+startUpclass+"（appFactory 为空）",
                        LogLevel.ERROR,"addAppModules");
            return myfactory;
        } catch (IllegalAccessException e) {
            putLog(this.appName+"加载模块，app工厂获得错误"+startUpclass+" "+e,LogLevel.ERROR,"addAppModules");
            return null;
        }
    }

    protected void run() {
    }
    @Override
    protected TLBaseModule init() {
        return this;
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = null;
        switch (msg.getAction()) {
            case "startup":
                startup( fromWho,  msg);
                break;
            default:
                returnMsg=null;
        }
        return returnMsg;
    }

    private void startup(Object fromWho, TLMsg msg) {
        HashMap argsMap = msg == null ? null : msg.getArgs();
        if (argsMap == null) {
            putLog(name + " startup 缺少参数，忽略", LogLevel.WARN, "startup");
            return;
        }
        startAppModule(argsMap);
    }

    public  static void  shutdown(){
        // 最近一次成功启动的根应用工厂：子应用启动不覆盖、启动失败不绑定；兜底 appFactory 兼容旧赋值路径
        TLObjectFactory factory = topFactory != null ? topFactory : appFactory;
        if (factory == null) {
            System.err.println("TLAppStartUp.shutdown: 应用尚未启动，忽略");
            return;
        }
        factory.shutdown();
    }

    protected void registInfactory(TLObjectFactory modulefactory, String name, TLBaseModule object)
    {
        modulefactory.addFactory(name,object);
    }
    protected class myConfig extends TLModuleConfig {
        protected HashMap<String, HashMap<String, String>> appModules;

        public myConfig() {

        }
        public myConfig(String configFile, String configDir) {
            super(configFile,configDir);
        }
        public HashMap getTables() {
            return appModules;
        }


        protected void myConfig(XmlPullParser xpp) {
            super.myConfig(xpp);
            try {
                if (xpp.getName().equals("appModules")) {
                    appModules = getHashMap(xpp, "appModules", "app");
                }
            } catch (Throwable t) {
                putLog("TLAppStartUp 配置解析异常: " + t, LogLevel.ERROR, "myConfig");
            }
        }

    }
}
