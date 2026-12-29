package cn.tianlong.tlobject.base;

import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.utils.TLToolsUtils;
import org.xmlpull.v1.XmlPullParser;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 创建日期：2018/4/5 on 8:47
 * 描述:
 * 作者:tianlong
 */
/**
 *  消息对象工厂类，负责实例化每个模块实例。
 *
 */
public class TLObjectFactory extends TLBaseModule {

    protected String configDir = "";
    protected String factoryConfigFile = "";
    protected String packageName;
    protected Boolean ifModuleMonitor = false;
    protected IObject moduleMonitor;
    protected boolean defaultUseParentFactory =true ;
    protected String defaultLogModule ="log4j";
    protected HashMap<String, String> commonParams;         // 用于所有模块的公共参数
    protected ArrayList<TLMsg> factoryBoot;          //工厂启动msg 序列
    protected Map<String, TLBaseModule> factorys = new ConcurrentHashMap<>();
    protected long startTime = System.nanoTime();
    protected TLBaseModule  parentFactory ;
    protected  String  classPath ;
    protected ClassLoader classLoader;
    protected final ConcurrentHashMap<String, Object> moduleLocks = new ConcurrentHashMap<>();
    /** 当前线程正在创建/启动的模块名栈：A.init→getModule(B)→B.init→getModule(A) 检测循环并快速失败，防 StackOverflow */
    private final ThreadLocal<LinkedHashSet<String>> creatingModules = ThreadLocal.withInitial(LinkedHashSet::new);
    /** shutdown 重入守卫：并发 shutdown 只执行一次销毁流程 */
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    /** 已完成 runStartMsg 的单例实例（对象身份）：保证单例只启动一次且启动完成前不对外可见 */
    private final Set<Object> startedSingletons = Collections.synchronizedSet(
            Collections.newSetFromMap(new IdentityHashMap<>()));
    /** 正在执行 runStartMsg 的单例名 → 线程：同线程重入时允许拿回半成品实例（与旧行为兼容） */
    private final ConcurrentHashMap<String, Thread> startingSingletons = new ConcurrentHashMap<>();
    /** myClassforName 失败日志递归保护：日志模块自身类加载失败时避免 putLog → getModule → myClassforName 递归 */
    private final ThreadLocal<Boolean> classLoadLogGuard = ThreadLocal.withInitial(() -> Boolean.FALSE);
    /** toModule 重定向链（消息参数）：防 A↔B/自指无限递归 */
    private static final String TO_MODULE_CHAIN = "_toModuleChain";
    public TLObjectFactory(String name, String factoryConfigFile) {
        super(name, factoryConfigFile);
    }

    public TLObjectFactory(String name, String factoryConfigFile, String configDir) {
        super(name, factoryConfigFile);
        this.configDir = configDir;
    }
    public TLObjectFactory(String name, String factoryConfigFile, String configDir,String classPath) {
        this(name, factoryConfigFile,configDir);
        this.classPath =classPath;
    }
    public TLObjectFactory(String name, String factoryConfigFile, String configDir,TLBaseModule  parentFactory) {
        this(name, factoryConfigFile,configDir);
        this.parentFactory =parentFactory;
        factorys.put(parentFactory.getName(),parentFactory);
    }
    public void startFactory(String startConfigFile, HashMap<String, String> startParams) {
        moduleFactory = this;
        ifMonitor = false;
        if (configDir != null && !configDir.isEmpty())
        {
            String lastCharOfPath = configDir.substring(configDir.length() - 1);
            if (!lastCharOfPath.equals(File.separator) && ! lastCharOfPath.equals("\\")&& ! lastCharOfPath.equals("/"))
                configDir = configDir + File.separator;
        } else
            configDir =""+ File.separator;
        start(startConfigFile,  startParams);
    }
    public TLBaseModule start(String configFile, HashMap<String, String> startParams) {
         if( classPath ==null)
              classPath = ClassLoader.getSystemResource("").getPath();
        return super.start( configFile,  startParams);
    }
    public static String getSysClassPath () {
        return ClassLoader.getSystemResource("").getPath();
    }

    public void addConfig( String addConfigFile, String addConfigDir){
        if(addConfigDir ==null)
            addConfigDir =configDir ;
        addConfigFile =addConfigDir+"/"+addConfigFile;
        myConfig config = new myConfig(addConfigFile, addConfigDir);
        config.parse(addConfigFile);
        if (!config.isParseOk()) {
            // 半截配置并入工厂会把错误扩散到后续所有模块创建，直接跳过并报错
            putLog("附加配置解析失败，跳过合并: " + addConfigFile
                    + (config.getParseError() != null ? " (" + config.getParseError() + ")" : ""),
                    LogLevel.ERROR);
            return;
        }
        ConcurrentHashMap<String, HashMap<String, String>> addmodulesClass = config.getModulesClass();
        if(addmodulesClass !=null)
            modulesClass.putAll(addmodulesClass);
        ConcurrentHashMap<String, HashMap<String, String>>  addmodulesParams =config.getModulesParams();
        if(addmodulesParams !=null)
            modulesParams.putAll(addmodulesParams);
        HashMap<String, String> addparams = config.getParams();
        if(addparams !=null)
        {
            HashMap<String, String> merged = params == null ? new HashMap<>() : new HashMap<>(params);
            merged.putAll(addparams);
            params = merged;   // 写时复制，与 TLBaseModule.params 的并发读口径一致
        }
        // 附加配置里的 factoryBoot / commonParams 同样生效（此前只并了 modules/modulesParams/params，
        // 这两段在附加配置里白写且无任何提示）
        HashMap<String, String> addCommon = config.getCommonParams();
        if (addCommon != null && !addCommon.isEmpty()) {
            if (commonParams == null)
                commonParams = new HashMap<>();
            commonParams.putAll(addCommon);
        }
        ArrayList<TLMsg> addBoot = config.getFactoryBoot();
        if (addBoot != null && !addBoot.isEmpty()) {
            if (factoryBoot == null)
                factoryBoot = new ArrayList<>();
            factoryBoot.addAll(addBoot);
            setMsgTableUseType(factoryBoot, MSGTABLEONLY);
        }
      }
    @Override
    protected Object setConfig() {
        if (configFile == null)
            configFile = configDir + File.separator + name + "_config.xml";
        myConfig config = new myConfig(configFile, configDir);
        config.setFactory(this);
        config.parse(configFile);
        if (!config.isParseOk()) {
            // 工厂配置解析失败（文件不可读/XML 损坏）时带着半截配置启动，后续会以
            // "模块找不到/空启动"等难定位的方式失败——按配置不可用处理，fail-fast。
            putLog("工厂配置解析失败，无法启动: " + configFile
                    + (config.getParseError() != null ? " (" + config.getParseError() + ")" : ""),
                    LogLevel.ERROR);
            shutdown(1);
            return null;
        }
        mconfig = config;
        return config;
    }

    @Override
    protected void initProperty() {
        factoryBoot = ((myConfig) mconfig).getFactoryBoot();
        commonParams = ((myConfig) mconfig).getCommonParams();
        super.initProperty();
        if (params != null) {
            if (params.get("package") != null)
                packageName = params.get("package");
            if (params.get("defaultLogModule") != null)
                defaultLogModule = params.get("defaultLogModule");
            if (params.get("ifModuleMonitor") !=null)
                ifModuleMonitor = Boolean.parseBoolean(params.get("ifModuleMonitor"));
            if (params.get("defaultUseParentFactory") !=null)
                defaultUseParentFactory = Boolean.parseBoolean(params.get("defaultUseParentFactory"));
            // 自定义 ClassLoader：配置方式，setter 已设则不覆盖
            if (classLoader == null && params.get("classLoaderClass") != null) {
                try {
                    Class<?> cl = Class.forName(params.get("classLoaderClass"));
                    try {
                        classLoader = (ClassLoader) cl.getConstructor(ClassLoader.class)
                                .newInstance(ClassLoader.getSystemClassLoader());
                    } catch (NoSuchMethodException e) {
                        classLoader = (ClassLoader) cl.getDeclaredConstructor().newInstance();
                    }
                } catch (Exception e) {
                    putLog("classLoaderClass 实例化失败: " + params.get("classLoaderClass"), LogLevel.ERROR);
                }
            }
            if (classLoader == null && params.get("extraClassPath") != null) {
                try {
                    String[] paths = params.get("extraClassPath").split(";");
                    URL[] urls = new URL[paths.length];
                    for (int i = 0; i < paths.length; i++) {
                        urls[i] = new File(paths[i].trim()).toURI().toURL();
                    }
                    classLoader = new URLClassLoader(urls, ClassLoader.getSystemClassLoader());
                } catch (Exception e) {
                    putLog("extraClassPath 配置错误: " + params.get("extraClassPath"), LogLevel.ERROR);
                }
            }
        }
        modules.put(name, this);
        if (factoryBoot != null && !factoryBoot.isEmpty())
            setMsgTableUseType(factoryBoot, MSGTABLEONLY);
        /**
        if(commonParams !=null && !commonParams.isEmpty())
        {
            if(params ==null)
                params =new HashMap<>();
            params.putAll(commonParams);
        }
         **/
    }

    @Override
    protected TLBaseModule init() {
        if (ifModuleMonitor)
            moduleMonitor = (IObject) getModule(DEFAULTMODULEMONITOR);
         Object log = getModule(defaultLogModule);
         // ConcurrentHashMap 禁 null value；日志模块缺失（如 log4j jar 未引入）时
         // 不能在这里 NPE 把工厂启动直接炸掉，至少留下可读的启动错误。
         if (log != null)
             modules.put(DEFAULTLOG, log);
         else
             System.err.println("[TLObjectFactory] defaultLogModule not found: " + defaultLogModule);
        return this;
    }

    @Override
    public void putLog(String content, LogLevel logLevel, String tag) {
        if ("getMsg".equals(tag))
            return;
        super.putLog(content, logLevel, tag);
    }

    public void  setParentFactory ( TLBaseModule module){
        parentFactory =module ;
        factorys.put(parentFactory.getName(),module);
    }
    public Long getRunTime(Boolean nanoTimeflag) {
        if (nanoTimeflag)
            return System.nanoTime() - startTime;
        else
            return (System.nanoTime() - startTime) / 1000000L;
    }
    public Map<String, TLBaseModule> getFactorys(){
        return factorys;
    }
    public TLBaseModule getFactory(String factoryName){
        return factorys.get(factoryName);
    }
    public void addFactory(String factoryName ,TLBaseModule factory){
        factorys.put(factoryName,factory);
    }
    public TLBaseModule getFactoryOfModule(String moduleName){
        String factory =getFactoryName(moduleName);
        if(factory ==null)
            return null ;
        return factorys.get(factory);
    }
    public static TLObjectFactory getInstance(String uconfigDir, String uconfigFile) {
      return getInstance(MODULEFACTORY , uconfigDir, uconfigFile);
    }
    public static TLObjectFactory getInstance(String factoryName ,String uconfigDir, String uconfigFile) {
         return getInstance(factoryName,uconfigDir, uconfigFile, null);
    }
    public static TLObjectFactory getInstance(String factoryName ,String configDir, String configFile,TLBaseModule  parentFactory) {
        if(factoryName ==null)
            factoryName =MODULEFACTORY;
        if(configDir ==null)
            configDir="";
        if (configFile != null && !configFile.isEmpty())
        {
            // 传了配置文件就必须用：此前 configDir 为空时会被静默替换成默认名
            if (!configDir.isEmpty()) {
                String lastCharOfPath = configDir.substring(configDir.length() - 1);
                if (lastCharOfPath.equals(File.separator) || lastCharOfPath.equals("\\") || lastCharOfPath.equals("/"))
                    configFile =configDir + configFile;
                else
                    configFile = configDir + File.separator + configFile;
            }
        } else
            configFile = configDir +  File.separator + factoryName + "_config.xml";

        if(parentFactory ==null)
            return new TLObjectFactory(factoryName, configFile, configDir);
        else
           return new TLObjectFactory(factoryName, configFile, configDir,parentFactory);
    }
    public String getConfigDir() {
        return configDir;
    }
    public String getClassPath(){
        return this.classPath ;
    }
    public void setClassPath(String classPath){
        this.classPath =classPath ;
    }
    public ClassLoader getClassLoader(){
        return this.classLoader;
    }
    public void setClassLoader(ClassLoader classLoader){
        this.classLoader = classLoader;
    }
    public void setConfigDir(String configDir) {
        this.configDir = configDir;
    }
    public void setfactoryConfigFile(String factoryConfigFile) {

        this.factoryConfigFile = factoryConfigFile;
    }
    public String getParam(String paramName){
        return params == null ? null : params.get(paramName);
    }
    public void boot() {
        if (factoryBoot == null)
            return;
        doMsgList(factoryBoot, null, null);
        putLog("factory:"+name +" boot over",LogLevel.DEBUG,"boot");
    }

    public void destroyModule() {
        Object module;
        // 每个模块一条独立消息：putMsg 会就地改写 previous/source，
        // 复用同一个 TLMsg 会让后一个模块看到前一个模块的上下文。
        // 分三段销毁，不依赖 ConcurrentHashMap 的哈希桶遍历顺序（表扩容重排会变）：
        // 1) 普通业务模块：先销毁它们，让 webui 等持有 SSE/长连接的模块先释放连接；
        // 2) IShutdownLast 模块（Jetty/Tomcat 服务器）：最后再停服务器——doStop() 等待在途请求排空，
        //    而 SSE 请求线程阻塞在 awaitClosed()，只有 webui.destroy 关通道才释放；
        //    若服务器排在业务模块前（旧实现哈希序随机），会一直等到 180s 排空超时；
        // 3) 日志模块。
        for (String key : modules.keySet()) {
            if (key.equals(DEFAULTLOGTTHREADPOOL) || key.equals(DEFAULTLOG))
                continue;
            module = modules.get(key);
            if (module instanceof IObject && !(module instanceof IShutdownLast)) {
                putMsg((IObject) module, createMsg().setAction(MODULE_DESTROY).setWaitFlag(true));
                putLog(((IObject) module).getName() + " is destroyed", LogLevel.DEBUG);
            }
        }
        // 第二段：标记为最后销毁的模块（如 HTTP 服务器）
        for (String key : modules.keySet()) {
            if (key.equals(DEFAULTLOGTTHREADPOOL) || key.equals(DEFAULTLOG))
                continue;
            module = modules.get(key);
            if (module instanceof IObject && module instanceof IShutdownLast) {
                putMsg((IObject) module, createMsg().setAction(MODULE_DESTROY).setWaitFlag(true));
                putLog(((IObject) module).getName() + " is destroyed", LogLevel.DEBUG);
            }
        }
        // 最后销毁日志模块
        for (String key : modules.keySet()) {
            if (!key.equals(DEFAULTLOGTTHREADPOOL) && !key.equals(DEFAULTLOG))
                continue;
            module = modules.get(key);
            if (module instanceof IObject) {
                putMsg((IObject) module, createMsg().setAction(MODULE_DESTROY).setWaitFlag(true));
            }
        }
    }

    public void shutdown() {
        if (!shuttingDown.compareAndSet(false, true)) {
            putLog("shutdown 已在进行中，忽略重复调用", LogLevel.WARN, "shutdown");
            return;
        }
        System.out.println("start shutdown...");
        // 等待工厂自身允许关闭（模块可通过 setshutdown 消息控制）
        while (!shutdownable) {
            try { Thread.sleep(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        putLog("start shutdown...", LogLevel.DEBUG, "shutdown");
        // 销毁子工厂
        for (TLBaseModule factory : factorys.values()) {
            if (factory instanceof TLObjectFactory && factory != this) {
                ((TLObjectFactory) factory).destroyModule();
            }
        }
        // 销毁当前工厂模块（各模块 destroy 会各自等待）
        destroyModule();
        try { Thread.sleep(200); } catch (InterruptedException e) {}
        System.out.println("****************************************************");
        System.out.println("* When the power of love overcomes the love       *");
        System.out.println("* of power, the world will know peace.            *");
        System.out.println("****************************************************");
        System.exit(0);
    }

    public void shutdown(int status) {
        if (!shuttingDown.compareAndSet(false, true)) {
            putLog("shutdown 已在进行中，忽略重复调用", LogLevel.WARN, "shutdown");
            return;
        }
        while (!shutdownable) {
            try { Thread.sleep(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        putLog("app shutdown... ", LogLevel.INFO);
        for (TLBaseModule factory : factorys.values()) {
            if (factory instanceof TLObjectFactory && factory != this) {
                ((TLObjectFactory) factory).destroyModule();
            }
        }
        destroyModule();
        try { Thread.sleep(200); } catch (InterruptedException e) {}
        System.out.println("****************************************************");
        System.out.println("* When the power of love overcomes the love       *");
        System.out.println("* of power, the world will know peace.            *");
        System.out.println("****************************************************");
        System.exit(status);
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = null;
        switch (msg.getAction()) {
            case FACTORY_ADDFACTORY:
                returnMsg = addFactory(fromWho, msg);
                break;
            case FACTORY_GETMODULEPARAM:
                returnMsg = getModuleParam(fromWho, msg);
                break;
            case FACTORY_GETMODULE:
                returnMsg = getModule(fromWho, msg);
                break;
            case FACTORY_BOOTSTRAPMODULES:
                returnMsg = bootstrapModules(fromWho, msg);
                break;
            case FACTORY_RELOADMODULE:
                reloadModule(fromWho, msg);
                break;
            case "getModuleInFactory":
                returnMsg = getModuleInFactory(fromWho, msg);
                break;
            case FACTORY_REGISTINFACTORY:
                returnMsg = registInFactory(fromWho, msg);
                break;
            case FACTORY_REMOVEFROMFACTORY:
                if (modules != null) {
                    Object removedFactoryModule = modules.remove(msg.getParam(FACTORY_P_MODULENAME));
                    if (removedFactoryModule != null) startedSingletons.remove(removedFactoryModule);
                }
                break;
            case FACTORY_GETRUNMODULES:
                returnMsg = getRunModulesInFactory(fromWho, msg);
                break;
            case EXCEPTIONHANDLER_HANDLER:
                returnMsg = exceptionHandler(fromWho, msg);
                break;
            default:

        }
        return returnMsg;
    }

    private TLMsg getRunModulesInFactory(Object fromWho, TLMsg msg) {
        ArrayList<Map<String, Object>> moduleList =  new ArrayList<>();
        for(String key :modules.keySet()){
            HashMap<String ,Object> map =new HashMap<>();
            map.put("name",key+ "@"+name);
            map.put("factory",name);
            moduleList.add(map);
        }
        Map<String,TLBaseModule> factorys = getFactorys();
        if(!factorys.isEmpty()){
            for(String factoryName :factorys.keySet()){
                TLBaseModule sonfactory =factorys.get(factoryName);
                if(sonfactory ==this)
                    continue;
                ArrayList<Map<String, Object>> smoduleList =  getRunModulesInFactory(sonfactory);
                moduleList.addAll(smoduleList);
            }
        }
        return createMsg().setParam(RESULT,moduleList) ;
    }
    private   ArrayList<Map<String, Object>> getRunModulesInFactory(TLBaseModule factory){
        ArrayList<Map<String, Object>> moduleList =  new ArrayList<>();
        String factoryName =factory.getName();
        String  factorystr ="@"+factoryName;
        TLMsg returnMsg=putMsg( factory,createMsg().setAction(MODULE_GETRUNMODULES));
        Map<String, Object> runModule =returnMsg.getArgs();
        if(runModule ==null)
            return moduleList ;
        for(String key : runModule.keySet()){
            HashMap<String ,Object> map =new HashMap<>();
            map.put("name",key+ factorystr);
            map.put("factory",factoryName);
            moduleList.add(map);
        }
        return moduleList ;
    }

    /**
     * 代模块执行启动序列：以工厂自身为发送者逐条执行，保持 familyName 语义。
     * 由控制中心用 <startMsg> 发起；工厂仍是模块创建者。
     * 返回 true 只表示序列已执行；单条消息失败不改变返回值（与 factoryBoot 语义一致）。
     */
    @SuppressWarnings("unchecked")
    protected TLMsg bootstrapModules(Object fromWho, TLMsg msg) {
        Object list = msg.getParam("msgList");
        if (!(list instanceof ArrayList)) {
            return createMsg().setParam(RESULT, false)
                    .setParam(ERRORSTR, "msgList 缺失或类型错误");
        }
        doMsgList((ArrayList<TLMsg>) list, null, null);
        return createMsg().setParam(RESULT, true);
    }

    private TLMsg getModuleParam(Object fromWho, TLMsg msg) {
        Object nameObj = msg == null ? null : msg.getParam(MODULENAME);
        String moduleName = nameObj == null ? null : String.valueOf(nameObj).trim();
        if (moduleName == null || moduleName.isEmpty()) {
            putLog(name + " getModuleParam 缺少 moduleName 参数", LogLevel.WARN, "getModuleParam");
            return createMsg().setParam(RESULT, false).setParam("error", "moduleName required");
        }
        HashMap<String, String> moduleParamMap =getModuleParam(moduleName, (HashMap<String, String>) null);
        return createMsg().setArgs(moduleParamMap);
    }

    public TLObjectFactory addFactory(String factoryName ,String configdir, String configfile) {
        TLObjectFactory factory =getInstance(factoryName , configdir,  configfile,this);
        if(factory ==null)
            return null;
        factory.setClassPath(classPath);
        factory.startFactory(null,null);
        factorys.put(factoryName,factory) ;
        factory.boot();
        return factory ;
    }
    private TLMsg addFactory(Object fromWho, TLMsg msg) {
        String  moduleName = (String) msg.getParam(MODULENAME);
        String fconfigdir  ;
        String fconfigfile  ;
        if(!msg.isNull(MODULE_CONFIGDIR))
        {
            fconfigdir = (String) msg.getParam(MODULE_CONFIGDIR);
            fconfigfile = (String) msg.getParam(MODULE_CONFIGFILE);
        }
        else {
            HashMap<String, String> moduleConfig = modulesClass.get(moduleName);
            if (moduleConfig == null)
               return null ;
            fconfigdir =moduleConfig.get(MODULE_CONFIGDIR);
            fconfigfile =moduleConfig.get(MODULE_CONFIGFILE);
        }
        if (fconfigdir == null || fconfigdir.isEmpty()) {
            // 未配置 configdir 时 subSequence(0,1) 直接抛 StringIndexOutOfBounds
            putLog("addFactory: 模块 '" + moduleName + "' 未配置 configdir，无法创建子工厂", LogLevel.ERROR);
            return null;
        }
        // 不能只看首字符是否为 "/"：Windows 盘符路径（D:\...）会被误拼到 configDir 后面
        if (!isAbsolutePath(fconfigdir))
            fconfigdir =  configDir + fconfigdir;
        TLObjectFactory factory =getInstance(moduleName , fconfigdir,  fconfigfile,this);
        if(factory ==null)
            return null;
        factory.setClassPath(classPath);
        factory.startFactory(null,null);
        factorys.put(moduleName,factory) ;
        factory.boot();
        return createMsg().setParam(FACTORY_R_MODULEINSTANCE,factory).setParam(FACTORY_P_MODULENAME, moduleName);
    }

    /**
     * 处理模块异常情况
     * @param fromWho
     * @param msg
     * @return
     */
    private TLMsg exceptionHandler(Object fromWho, TLMsg msg) {
        if(ifExceptionHandle==false)
            return msg ;
        if (exceptionHandler != null)
            return putMsg(exceptionHandler, msg);
        else
            return null;

    }

    private TLMsg registInFactory(Object fromWho, TLMsg msg) {
        String moduleName =  msg.getStringParam(FACTORY_P_MODULENAME,"");
        if ( moduleName == null ||  moduleName.isEmpty())
            return createMsg().setParam(RESULT, false);
        Object  object =  msg.getParam(INSTANCE);
        if(object ==null)
            return createMsg().setParam(RESULT, false);
        modules.put(moduleName, object);
        startedSingletons.add(object);
        return createMsg().setParam(RESULT, true);
    }

    private void reloadModule(Object fromWho, TLMsg msg) {
        String moduleName = (String) msg.getParam(MODULENAME);
        if (moduleName == null)
            moduleName = ((IObject) fromWho).getName();
        String factory =getFactoryName(moduleName);
        if(factory !=null && !factory.equals(name) ){
            TLBaseModule factoryObj =factorys.get(factory);
            if(factoryObj !=null)
            {
                putMsg(factoryObj,msg);
                return;
            }
        }
        msg.setParam("singleton", "false");
        // 保留旧实例 familyName（嵌套模块的 parent:child）。旧实现以模块自身为 fromWho
        // 调 getModule，getModule 把 fromWho.familyName 当前缀拼成 parent:child:child；
        // 这里改为以工厂为 fromWho（不触发父级前缀），并显式把旧 familyName 传入参数。
        String lookupName = getModuleName(moduleName);
        Object oldModuleBefore = modules.get(lookupName);
        if (oldModuleBefore instanceof TLBaseModule) {
            String oldFamilyName = ((TLBaseModule) oldModuleBefore).getFamilyName();
            if (oldFamilyName != null && !oldFamilyName.isEmpty()) {
                Object rawParams = msg.getParam(MODULE_PARAMS);
                HashMap<String, String> reloadParams = new HashMap<>();
                if (rawParams instanceof Map) {
                    for (Map.Entry<?, ?> e : ((Map<?, ?>) rawParams).entrySet()) {
                        if (e.getKey() != null && e.getValue() != null)
                            reloadParams.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                    }
                }
                reloadParams.put("familyName", oldFamilyName);
                msg.setParam(MODULE_PARAMS, reloadParams);
            }
        }
        TLMsg returnMsg = getModule(this, msg);
        Object module = returnMsg == null ? null : returnMsg.getParam(FACTORY_R_MODULEINSTANCE);
        moduleName =getModuleName(moduleName);
        if (module != null) {
            Object oldModule = modules.get(moduleName);
            modules.put(moduleName, module);
            startedSingletons.add(module);
            if (oldModule != null && oldModule != module) startedSingletons.remove(oldModule);
            // 旧实例销毁放在新实例创建成功之后（创建失败则保留旧实例继续服务）。
            // 不销毁会泄漏旧模块的后台线程/连接/线程池。
            if (oldModule != null && oldModule != module && oldModule instanceof IObject
                    && !(oldModule instanceof TLObjectFactory)) {
                try {
                    putMsg((IObject) oldModule, createMsg().setAction(MODULE_DESTROY).setWaitFlag(true));
                } catch (Throwable t) {
                    putLog("reload 旧模块销毁失败: " + moduleName + " " + t, LogLevel.WARN);
                }
            }
            for (Map.Entry<String, Object> entry : modules.entrySet()) {
                if (entry.getKey().equals(name) || entry.getKey().equals(SESSIONDATAMODULE))
                    continue;
                Object moduleObj = entry.getValue();
                if (moduleObj instanceof TLBaseModule) {
                    // 每模块一份独立消息：putMsg 会就地改写 previous/nowObject/destination，
                    // 复用同一实例会让后一个模块看到前一个模块的上下文（与 destroyModule 同口径）
                    TLMsg resetmsg = createMsg().setAction(RESETMODULE).setParam(MODULENAME, moduleName)
                            .setParam(INSTANCE, module);
                    putMsg((IObject) moduleObj, resetmsg);
                }
            }
            putLog(moduleName + "  模块重新加载", LogLevel.WARN);
        }
    }

    private TLMsg getModuleInFactory(Object fromWho, TLMsg msg) {
        String moduleName = (String) msg.getParam(FACTORY_P_MODULENAME);
        Object module = modules.get(moduleName);
        // 启动中的单例不能提前暴露给其他线程：等创建锁跑完再取
        if (module != null && !startedSingletons.contains(module)
                && startingSingletons.get(moduleName) != Thread.currentThread()) {
            Object lock = moduleLocks.get(moduleName);
            if (lock != null) {
                synchronized (lock) { module = modules.get(moduleName); }
            }
            if (module != null && !startedSingletons.contains(module)
                    && startingSingletons.get(moduleName) != Thread.currentThread())
                module = null;
        }
        if(module ==null && defaultUseParentFactory ==true && parentFactory !=null)
            return putMsg(parentFactory,msg);
        else
            return createMsg().setParam(FACTORY_R_MODULEINSTANCE, module);
    }
    @Override
    protected   boolean ifToMySelf(String destination ){
        if(destination !=null && destination.equals(MODULEFACTORY))
            return true ;
        return super.ifToMySelf(destination);
    }
    /**
    public TLMsg getMsg(Object fromWho, TLMsg msg){
        String destination =msg.getDestination();
        if(destination !=null && destination.equals(MODULEFACTORY))
        {
            msg.setDestination(null);
            return   super.getMsg(fromWho,msg);
        }
        else
            return   super.getMsg(fromWho,msg);
    }
     **/
    @Override
    public Object getModule(String moduleName) {
        Object cached = modules.get(moduleName);
        if (cached != null && (cached == this || startedSingletons.contains(cached)
                || startingSingletons.get(moduleName) == Thread.currentThread()))
            return cached;
        // 未设置 moduleFactory 的工厂（直接 new 出来/单元测试）本地没有就是没有：
        // 否则 getModule(null,msg) 会走建模块 → 类加载失败 → putLog → 再 getModule("log") 无限递归
        if (moduleFactory == null)
            return null;
        TLMsg msg = createMsg().setAction(FACTORY_GETMODULE).setParam(FACTORY_P_MODULENAME, moduleName);
        TLMsg returnMsg = getModule(moduleFactory, msg);
        Object module = returnMsg.getParam(FACTORY_R_MODULEINSTANCE);
        return module;
    }

    /** 模块表是否已注册（仅查实例表，不触发 getModule 未命中时的类加载尝试与错误日志） */
    public boolean containsModule(String moduleName) {
        return modules != null && modules.containsKey(moduleName);
    }
    private String getModuleName(String moduleName){
        if(moduleName==null || moduleName.isEmpty())
            return moduleName ;
        int position =moduleName.indexOf("@");
        if(position == -1)
            return moduleName ;
        return moduleName.substring(0,position);
    }
    private String getFactoryName(String moduleName){
        if (moduleName == null)
            return null;
        String factory=null;
        int position =moduleName.indexOf("@");
        if(position !=-1 )
           factory =moduleName.substring(position+1);
        return factory ;
    }
    /** 当前线程创建栈检测到模块循环依赖：记录调用链并返回空实例，不再无限递归到 StackOverflow */
    private TLMsg getModuleCycleError(String newModuleName) {
        LinkedHashSet<String> stack = creatingModules.get();
        StringBuilder chain = new StringBuilder();
        for (String s : stack) {
            if (chain.length() > 0) chain.append(" -> ");
            chain.append(s);
        }
        chain.append(" -> ").append(newModuleName);
        putLog("检测到模块循环依赖，拒绝递归创建: " + chain, LogLevel.ERROR, "getModule");
        return createMsg().setParam(FACTORY_R_MODULEINSTANCE, null).setParam(FACTORY_P_MODULENAME, newModuleName);
    }
    public  String getConfigRealPath_old(String uconfigFile,String defaultConfigPath){
        String realPath = null;
        if(uconfigFile.length() >9 && uconfigFile.substring(0, 9).equals(CLASSPATH))
        {

            String  cpath =uconfigFile.substring(9);
            java.net.URL cfile = this.getClass().getResource(cpath);
            if (cfile == null)
            {
                System.out.println("no config path:"+uconfigFile);
                return null ;
            }
            realPath =cfile.getPath();
            System.out.println("cfilePath:"+realPath);
        }
        else
        {
            if ( !uconfigFile.startsWith("/") && uconfigFile.indexOf(":") < 0 && defaultConfigPath !=null)
                realPath = defaultConfigPath + uconfigFile;
        }
        System.out.println("path:"+realPath);
        return realPath ;
    }
    public  String getConfigRealPath(String configFile){
        String realPath ;
        if (configFile == null || configFile.isEmpty())
            return null;
        if(configFile.length() >9 && configFile.substring(0, 9).equals(CLASSPATH))
            realPath =joinClassPath(classPath, configFile.substring(9));
        else
        {
            if ( !isAbsolutePath(configFile) )
                realPath = joinPath(configDir, configFile);
            else
                return  configFile;
        }
        System.out.println("path:"+realPath);
        return realPath ;
    }
    public  static String getConfigRealPath(String configFile ,String classPath ,String configDir){
        String realPath ;
        if (configFile == null || configFile.isEmpty())
            return null;
        if(configFile.length() >9 && configFile.substring(0, 9).equals(CLASSPATH))
            realPath = joinClassPath(classPath, configFile.substring(9));
        else
        {
            if ( !isAbsolutePath(configFile) )
                realPath = joinPath(configDir, configFile);
            else
                return  configFile;
        }
        System.out.println("path:"+realPath);
        return realPath ;
    }

    /**
     * CLASSPATH 前缀路径：substring(9) 通常以 "/" 开头（如 "/conf/demo/"），
     * 它是 classpath 根下的相对路径，不是操作系统绝对路径——不能按 joinPath 的
     * 绝对路径规则把 classPath 丢掉（否则 /conf/... 找不到任何配置）。
     */
    private static String joinClassPath(String classPath, String resourcePath) {
        if (classPath == null || classPath.isEmpty())
            return resourcePath;
        if (resourcePath == null || resourcePath.isEmpty())
            return classPath;
        char last = classPath.charAt(classPath.length() - 1);
        char first = resourcePath.charAt(0);
        if (last == '/' || last == '\\') {
            if (first == '/' || first == '\\')
                return classPath + resourcePath.substring(1);
            return classPath + resourcePath;
        }
        if (first == '/' || first == '\\')
            return classPath + resourcePath;
        return classPath + File.separator + resourcePath;
    }

    /**
     * 目录 + 相对路径拼接：补齐分隔符，避免 "conf" + "app.xml" 这类跨目录拼接；
     * base 为空时按相对当前工作目录原样返回，不再拼出 "nullconf"。
     */
    public static String joinPath(String base, String path) {
        if (base == null || base.isEmpty())
            return path;
        if (path == null || path.isEmpty())
            return base;
        if (isAbsolutePath(path))
            return path;
        char last = base.charAt(base.length() - 1);
        char first = path.charAt(0);
        if (last == '/' || last == '\\' || first == '/' || first == '\\')
            return base + path;
        return base + File.separator + path;
    }
    /**
     * 判定是否为绝对路径。不能只看 File.separator——Windows 上它是 "\"，
     * 而配置里常见 "/data/x.xml" 这种正斜杠写法，会被误拼到 configDir 后面。
     */
    private static boolean isAbsolutePath(String path) {
        if (path == null || path.isEmpty())
            return false;
        char first = path.charAt(0);
        if (first == '/' || first == '\\')
            return true;
        // Windows 盘符（C:\ 或 C:/）；不能把任意含冒号的相对路径（jdbc:sqlite:... 等）当绝对路径
        return path.length() >= 2 && Character.isLetter(first) && path.charAt(1) == ':'
                && (path.length() == 2 || path.charAt(2) == '/' || path.charAt(2) == '\\');
    }
    private TLMsg getModuleFromOtherFactory(String factoryName , TLMsg msg){
        if(factoryName.equals(FACTORY_P_PARENTFACTORY) && parentFactory !=null)
            return  putMsg(parentFactory,msg);
        TLBaseModule  factory = factorys.get(factoryName);
        if(factory != null)
           return  putMsg(factory,msg);
        else
           return createMsg().setParam(FACTORY_R_MODULEINSTANCE, null);
    }
    protected TLMsg getModule(Object fromWho, TLMsg msg) {
        String moduleName =  msg.getStringParam(FACTORY_P_MODULENAME,"");
        if ( moduleName == null ||  moduleName.isEmpty())
            return createMsg().setParam(FACTORY_R_MODULEINSTANCE, null);
        String newModuleName = msg.getStringParam(FACTORY_P_NEWMODULENAME,"");
        if (newModuleName == null || newModuleName.isEmpty())
            newModuleName = moduleName;
        int position =moduleName.indexOf("@");
        if(position !=-1 )
        {
            String factory =moduleName.substring(position+1);   //其他工厂的模块
            moduleName= moduleName.substring(0,position);
            newModuleName = getModuleName(newModuleName);
            if(!factory.equals(name) && !factory.equals(MODULEFACTORY))
            {
                msg.setParam(FACTORY_P_MODULENAME,moduleName).setParam(FACTORY_P_NEWMODULENAME,newModuleName);
                return getModuleFromOtherFactory(factory,msg)  ;
            }
        }
        if(moduleName.equals(MODULEFACTORY) || moduleName.equals(name))
             return createMsg().setParam(FACTORY_R_MODULEINSTANCE, this).setParam(FACTORY_P_MODULENAME, newModuleName);
        HashMap<String, String> moduleConfig = (HashMap<String, String>) msg.getMapParam(FACTORY_P_MODULECONFIG,null);
        if (moduleConfig == null)
        {
            moduleConfig = modulesClass.get(moduleName);
            if (moduleConfig == null &&  moduleName.indexOf(".") ==-1 && defaultUseParentFactory ==true && parentFactory !=null)
                return putMsg(parentFactory,msg) ;
        }
        //获取单例标志
        Boolean singleton = true;
        if (!msg.isNull(MODULE_SINGLETON))
            singleton = msg.parseBoolean(MODULE_SINGLETON, true);
        else if (moduleConfig != null) {
            String csingleton = moduleConfig.get(MODULE_SINGLETON);
            if (csingleton != null && !csingleton.isEmpty())
                singleton = Boolean.valueOf(csingleton);
        }
        if (singleton == true) {
            Object module = modules.get(newModuleName);
            if (module != null && (startedSingletons.contains(module)
                    || startingSingletons.get(newModuleName) == Thread.currentThread()))
                return createMsg().setParam(FACTORY_R_MODULEINSTANCE, module).setParam(FACTORY_P_MODULENAME, newModuleName);
        }
        if (moduleConfig != null)
        {
            String factoryConfig = moduleConfig.get(MODULE_ONFACTORY);
            if (factoryConfig != null && !factoryConfig.isEmpty() && !factoryConfig.equals(name))       //其他工厂的模块
            {
                 position =factoryConfig.indexOf("@");
                 String factory;
                if(position !=-1 )
                {
                    String moduleInFactory =factoryConfig.substring(0,position);
                    factory =factoryConfig.substring(position+1);   //其他工厂的模块
                    String newModuleInFactory = getModuleName(newModuleName);
                    msg.setParam(FACTORY_P_MODULENAME,moduleInFactory).setParam(FACTORY_P_NEWMODULENAME,newModuleInFactory);
                }
               else
                    factory = factoryConfig ;
               if(!factory.equals(name) && !factory.equals(MODULEFACTORY))
                    return getModuleFromOtherFactory(factory,msg)  ;
            }
        }
        String classFilename;
        if (moduleConfig != null)
        {
            String sameClassAs = moduleConfig.get(MODULE_SameClassAs);
            if (sameClassAs != null && !sameClassAs.isEmpty()) {
                // sameClassAs 指向的配置不存在（自引用/安装错误等）时回退模块自身配置，
                // 交由后续类加载失败优雅报错，避免 NPE 打崩系统
                HashMap<String, String> sameConfig = modulesClass.get(sameClassAs);
                String sameClassFile = sameConfig != null ? sameConfig.get(MODULE_CLASSFILE) : null;
                if (sameClassFile != null && !sameClassFile.isEmpty())
                    classFilename = sameClassFile;
                else
                    classFilename = moduleConfig.get(MODULE_CLASSFILE);
            } else
                classFilename = moduleConfig.get(MODULE_CLASSFILE);
        } else
            classFilename = moduleName;
        classFilename = addPackage(classFilename);
        if (classFilename == null || classFilename.isEmpty()) {
            // sameClassAs 指向的配置不存在、且自身也没写 classfile 时，
            // 继续走 Class.forName(null) 会 NPE 打崩调用方；这里按"模块创建失败"优雅返回
            putLog("module classfile is null, moduleName:" + newModuleName, LogLevel.ERROR, "getModule");
            return createMsg().setParam(FACTORY_R_MODULEINSTANCE, null).setParam(FACTORY_P_MODULENAME, newModuleName);
        }
        //是否只创建模块，而不start运行
        Boolean ifOnlyCreate = false;
        if (!msg.isNull(MODULE_IFONLYCREATE))
            ifOnlyCreate = msg.parseBoolean(MODULE_IFONLYCREATE, false);
        else if (moduleConfig != null) {
            String ifOnlyCreateParams = moduleConfig.get(MODULE_IFONLYCREATE);
            if (ifOnlyCreateParams != null && !ifOnlyCreateParams.isEmpty())
                ifOnlyCreate = Boolean.valueOf(ifOnlyCreateParams);
        }
        if (ifOnlyCreate == true) {
            Object module = createObject(newModuleName, classFilename);
            return createMsg().setParam(FACTORY_R_MODULEINSTANCE, module).setParam(FACTORY_P_MODULENAME, newModuleName);
        }

        if (moduleConfig != null)
        {
            String toModule = moduleConfig.get(MODULE_TOMODULE);
            if (toModule != null && !toModule.isEmpty())
            {
                // toModule 重定向必须有环检测：A→B、B→A 或自指此前会无限递归到
                // StackOverflowError。链挂在消息参数上，随递归传递。
                java.util.List<String> chain = msg.getParam(TO_MODULE_CHAIN) instanceof java.util.List
                        ? (java.util.List<String>) msg.getParam(TO_MODULE_CHAIN) : null;
                if (chain == null) {
                    chain = new ArrayList<>();
                    chain.add(moduleName);
                    msg.setParam(TO_MODULE_CHAIN, chain);
                }
                if (chain.contains(toModule)) {
                    putLog("toModule 重定向存在循环: " + chain + " -> " + toModule,
                            LogLevel.ERROR, "getModule");
                    return createMsg().setParam(FACTORY_R_MODULEINSTANCE, null)
                            .setParam(FACTORY_P_MODULENAME, toModule);
                }
                chain.add(toModule);
                msg.setParam(FACTORY_P_NEWMODULENAME,toModule).setParam(FACTORY_P_MODULENAME, toModule) ;
                TLMsg redirected = getModule(moduleFactory, msg);
                msg.removeParam(TO_MODULE_CHAIN);
                return redirected;
            }
        }
        HashMap<String, String> cparams = getModuleParam(moduleName,moduleConfig);
        if(!moduleName.equals(newModuleName))
        {
            HashMap<String,String> newModuleParams = getModuleParam(newModuleName,moduleConfig);
            cparams.putAll(newModuleParams);
        }
        if (!msg.isNull(MODULE_PARAMS)) {
            HashMap<String, String> paramsInMsg = (HashMap<String, String>) msg.getMapParam(MODULE_PARAMS,null);
            if (paramsInMsg != null)
                cparams.putAll(paramsInMsg);       //添加 执行msg里面的参数
        }
        // 计算家族名字：父的 familyName + ":" + 新模块名，通过 cparams 传入
        if (fromWho instanceof TLBaseModule && fromWho != this) {
            String parentFamilyName = ((TLBaseModule) fromWho).getFamilyName();
            if (parentFamilyName != null && !parentFamilyName.isEmpty()) {
                cparams.put("familyName", parentFamilyName + ":" + newModuleName);
            }
        }
        String moduleConfigFile = null;
        if(!msg.isNull(MODULE_CONFIGFILE))
            moduleConfigFile =msg.getStringParam(MODULE_CONFIGFILE,null) ;
        else if (cparams.get(MODULE_CONFIGFILE) != null)
            moduleConfigFile = cparams.get(MODULE_CONFIGFILE);
        else if (moduleConfig != null)
              moduleConfigFile = moduleConfig.get(MODULE_CONFIGFILE);

        if (moduleConfigFile != null && !moduleConfigFile.isEmpty())
               moduleConfigFile =getConfigRealPath(moduleConfigFile) ;
        Object module;
        if (singleton == false) {
            LinkedHashSet<String> creating = creatingModules.get();
            if (creating.contains(newModuleName))
                return getModuleCycleError(newModuleName);
            creating.add(newModuleName);
            try {
                module = createModule(newModuleName, classFilename, moduleConfigFile, cparams);
            } finally {
                creating.remove(newModuleName);
                if (creating.isEmpty())
                    creatingModules.remove();
            }
        } else {
            if (myClassforName(classFilename) == null)
                return createMsg().setParam(FACTORY_R_MODULEINSTANCE, null).setParam(FACTORY_P_MODULENAME, newModuleName);
            // 锁覆盖 创建→放入 modules→runStartMsg→标记完成：并发首次获取只启动一次，
            // 且其他线程只会在启动完成后才拿得到单例；同线程重入由 startingSingletons 放行。
            Object lock = moduleLocks.computeIfAbsent(newModuleName, k -> new Object());
            try {
                synchronized (lock) {
                    module = modules.get(newModuleName);
                    if (module == null) {
                        LinkedHashSet<String> creating = creatingModules.get();
                        if (creating.contains(newModuleName))
                            return getModuleCycleError(newModuleName);
                        creating.add(newModuleName);
                        try {
                            module = createModule(newModuleName, classFilename, moduleConfigFile, cparams);
                            if (module != null) {
                                modules.put(newModuleName, module);
                                if (module instanceof TLBaseModule) {
                                    startingSingletons.put(newModuleName, Thread.currentThread());
                                    try {
                                        ((TLBaseModule) module).runStartMsg();
                                    } catch (RuntimeException | Error ex) {
                                        // 启动失败：撤回半成品，不能把未启动完成的实例留在工厂
                                        modules.remove(newModuleName, module);
                                        throw ex;
                                    } finally {
                                        startingSingletons.remove(newModuleName, Thread.currentThread());
                                    }
                                }
                                startedSingletons.add(module);
                            }
                        } finally {
                            creating.remove(newModuleName);
                            if (creating.isEmpty())
                                creatingModules.remove();
                        }
                    } else if (module instanceof TLBaseModule && !startedSingletons.contains(module)
                            && startingSingletons.get(newModuleName) != Thread.currentThread()) {
                        // 兜底：已有实例但未记录启动完成（例如外部直接放进 modules）
                        ((TLBaseModule) module).runStartMsg();
                        startedSingletons.add(module);
                    }
                }
            } finally {
                // 锁对象用完即弃：按模块名持有的锁表不再随动态模块名无限增长
                moduleLocks.remove(newModuleName, lock);
            }
        }
        if(module ==null )
        {
            putLog("module create failure : "+newModuleName,LogLevel.ERROR);
            String isNecessary ="no" ;
            if(moduleConfig != null && moduleConfig.containsKey(MODULE_ISNECESSARY))
                isNecessary =moduleConfig.get(MODULE_ISNECESSARY);
            if(isNecessary !=null && isNecessary.equals("yes"))
            {
                // 必要模块创建失败 = 启动失败，退出码不能是 0——
                // 进程在报告成功，而应用根本没起来。门禁/脚本靠退出码判定，这条必须为真
                shutdown(1);
                return null ;
            }
        }
        // 单例的 runStartMsg 已在锁内启动完成并标记；非单例每创建一次启动一次
        if (singleton == false && module != null && module instanceof TLBaseModule)
            ((TLBaseModule) module).runStartMsg();
        return createMsg().setParam(FACTORY_R_MODULEINSTANCE, module).setParam(FACTORY_P_MODULENAME, newModuleName);
    }
    /**
     * 获取模块的原始配置。返回 null 表示该模块未在工厂中注册。
     */
    public HashMap<String, String> getModuleConfig(String moduleName) {
        return modulesClass != null ? modulesClass.get(moduleName) : null;
    }

    public   HashMap<String, String> getModuleParam(String moduleName,HashMap<String, String> moduleConfig){
        if (moduleName == null)
            return new HashMap<>();
        if (moduleConfig == null)
            moduleConfig = modulesClass.get(moduleName);
        HashMap<String, String> cparams = new HashMap<>();
        cparams.put("applicationId",applicationId);
        if (commonParams != null && !commonParams.isEmpty())   //添加commonParams里面公共参数
            cparams.putAll(commonParams);
        if (moduleConfig != null) {
            HashMap<String, String> moduleParam = getModuleParams(moduleConfig);
            if (moduleParam != null)                              //添加 modules 里面的参数
                cparams.putAll(moduleParam);
        }
        if (modulesParams != null) {           //添加modulesParams里面的模块参数
            HashMap<String, String> moduleParam = modulesParams.get(moduleName);
            if (moduleParam != null)
                cparams.putAll(moduleParam);
        }
         return cparams ;
    }
    private Object createModule(String newModuleName, String classFilename, String configFile, HashMap<String, String> cparams) {
        if (!newModuleName.equals(DEFAULTLOG) && !newModuleName.equals(defaultLogModule))
            putLog(" 创建模块:" + newModuleName, LogLevel.DEBUG, "createModule");
        Object module = createObject(newModuleName, classFilename);
        if (module == null) {
            putLog(newModuleName + "  为空值,创建失败", LogLevel.ERROR, "crateModule");
            return null ;
        }
        if (module instanceof TLBaseModule) {
            TLBaseModule startModule = ((TLBaseModule) module).start(configFile, cparams);
            if (startModule == null) {
                putLog(newModuleName + " 启动失败", LogLevel.ERROR, "crateModule");
                return null ;
            }
        }
        return module;
    }

    protected String addPackage(String name) {
        if (name == null || name.isEmpty())
            return name;
        String firstCha = (String) name.subSequence(0, 1);
        if (firstCha.equals(".")) {
            // 未配置 package 时不能拼出 "null.Xxx"（类名无从查找，错误更难懂）
            if (packageName == null || packageName.isEmpty())
                return name;
            return packageName + name;
        } else
            return name;
    }

    protected HashMap<String, String> getModuleParams(HashMap<String, String> moduleConfig) {
        HashMap<String, String> params = null;
        for (String key : moduleConfig.keySet()) {
            if (!key.equals("name") && !key.equals(MODULE_CLASSFILE) && !key.equals(MODULE_ONFACTORY) && !key.equals(MODULE_SameClassAs)
                    && !key.equals(MODULE_SINGLETON) && !key.equals(MODULE_CONFIGFILE)&& !key.equals(MODULE_TOMODULE)) {
                if (params == null)
                    params = new HashMap<>();
                params.put(key, moduleConfig.get(key));
            }
        }
        return params;
    }

    /**
     * 所有构造路径创建完成后统一补齐模块身份与工厂引用。
     * 此前只在无参分支处理：仅 (String) 构造器的模块 getFactory()==null，
     * 后续查找其它模块、使用默认线程池等会失败。
     */
    private Object applyFactoryDefaults(Object obj, String moduleName) {
        if (!(obj instanceof TLBaseModule))
            return obj;
        TLBaseModule m = (TLBaseModule) obj;
        String defaultName = m.getClass().getSimpleName();
        if (m.name == null || m.name.isEmpty() || m.name.equals(defaultName))
            m.name = moduleName;
        if (m.familyName == null || m.familyName.isEmpty() || m.familyName.equals(defaultName))
            m.familyName = moduleName;
        m.modules.putIfAbsent(moduleName, m);
        if (m.moduleFactory == null)
            m.setFactory(this);
        else if (m.moduleFactory == this) {
            m.modules.putIfAbsent(this.getName(), this);
            m.modules.putIfAbsent(MODULEFACTORY, this);
        }
        return obj;
    }

    protected Object createObject(String moduleName, String className) {

        Class<?> cls = myClassforName(className); // 取得Class对象
        if(cls ==null)
            return null ;
        Constructor<?> cons;
        try {
            cons = cls.getConstructor(String.class, TLObjectFactory.class);
        } catch (NoSuchMethodException e1) {
            try {
                cons = cls.getConstructor(String.class);
            } catch (NoSuchMethodException e2) {
                Object obj;
                try {
                    Constructor<?> noArg = cls.getConstructor();
                    obj = noArg.newInstance();
                } catch (NoSuchMethodException e3) {
                    putLog(className + " 实例化异常 e3（缺少可用构造器）", LogLevel.ERROR, "createObject");
                    e3.printStackTrace();
                    return null ;
                } catch (InstantiationException e3) {
                    putLog(className + " 实例化异常 e3", LogLevel.ERROR, "createObject");
                    e3.printStackTrace();
                    return null ;
                } catch (IllegalAccessException e4) {
                    putLog(className + " 非法访问 e4", LogLevel.ERROR, "createObject");
                    e4.printStackTrace();
                    return null ;
                } catch (InvocationTargetException e4) {
                    Throwable cause = e4.getCause() != null ? e4.getCause() : e4;
                    putLog(className + " 构造异常 e4: " + cause, LogLevel.ERROR, "createObject");
                    cause.printStackTrace();
                    return null ;
                }
                return applyFactoryDefaults(obj, moduleName);
            }
            try {
                Object obj = cons.newInstance(moduleName); // 为构造方法传递参数
                return applyFactoryDefaults(obj, moduleName);
            } catch (InstantiationException e5) {
                putLog(className + " 实例化异常 e5", LogLevel.ERROR, "createObject");
                e5.printStackTrace();
                return null ;
            } catch (IllegalAccessException e6) {
                putLog(className + " 非法访问 e6", LogLevel.ERROR, "createObject");
                e6.printStackTrace();
                return null ;
            } catch (InvocationTargetException e7) {
                putLog(className + " 反射异常 e7", LogLevel.ERROR, "createObject");
                e7.printStackTrace();
                return null ;
            }
        }
        try {
            Object obj = cons.newInstance(moduleName, this);
            return applyFactoryDefaults(obj, moduleName);
        } catch (InstantiationException e8) {
            putLog(className + " 实例化异常 e8", LogLevel.ERROR, "createObject");
            e8.printStackTrace();
            return null ;
        } catch (IllegalAccessException e9) {
            putLog(className + " 非法访问 e9", LogLevel.ERROR, "createObject");
            e9.printStackTrace();
            return null ;
        } catch (InvocationTargetException e10) {
            putLog(className + " 反射异常 e10", LogLevel.ERROR, "createObject");
            e10.printStackTrace();
            return null ;
        }
    }

    public  Class<?> myClassforName(String className){
        Class<?> cls = null; // 取得Class对象
        if (className == null || className.isEmpty())   // Class.forName(null) 抛 NPE，按"类没找到"处理
            return null;
        // 1. 先试自定义 ClassLoader
        if (classLoader != null) {
            try {
                cls = Class.forName(className, true, classLoader);
                return cls;
            } catch (ClassNotFoundException ignored) {}
        }
        // 2. 调用者 ClassLoader
        try {
            cls = Class.forName(className);
        } catch (ClassNotFoundException e)
        {
            // 3. 系统 ClassLoader 兜底（与第 2 步同一个 loader 时省掉重复尝试）
            ClassLoader systemClassLoader = ClassLoader.getSystemClassLoader();
            if (systemClassLoader != classLoader) {
                try {
                    cls = Class.forName(className, true, systemClassLoader);
                } catch (ClassNotFoundException ignored) {
                    // 落到末尾统一输出
                }
            }
            // classLoader 恰为系统加载器时此前整个失败分支不打日志，类找不到毫无线索。
            // 日志模块自身类加载失败时 putLog 可能再次进入 myClassforName：用线程局部守卫兜底 stderr，
            // 且未设置 moduleFactory 的工厂直接走 stderr，不依赖模块系统
            if (cls == null) {
                String log = "classPath:" + classPath + "\n" + className + ": 没有找到类文件\n";
                if (moduleFactory == null || Boolean.TRUE.equals(classLoadLogGuard.get())) {
                    System.err.println("[myClassforName] " + log);
                    e.printStackTrace();
                } else {
                    classLoadLogGuard.set(Boolean.TRUE);
                    try {
                        putLog(log, LogLevel.ERROR, "myClassforName");
                        putLog(e, LogLevel.ERROR, "myClassforName");
                    } catch (Throwable t) {
                        System.err.println("[myClassforName] " + log);
                        e.printStackTrace();
                    } finally {
                        classLoadLogGuard.set(Boolean.FALSE);
                    }
                }
            }
        }
        return  cls;
    }

    public static class myConfig extends TLModuleConfig {

        protected ArrayList<TLMsg> factoryBoot;
        protected HashMap<String, String> commonParams;

        public myConfig(String configFile, String configDir) {
            super(configFile, configDir);
        }

        public ArrayList getFactoryBoot() {
            return factoryBoot;
        }

        public HashMap<String, String> getCommonParams() {
            return commonParams;
        }


        @Override
        protected Object moduleConfig(XmlPullParser xpp, String paramName) {
            Object returnObj = null;
            try {
                if (xpp.getName().equals("factoryBoot")) {
                    if (paramName != null)
                        returnObj = getMsgList(xpp, "factoryBoot");
                    else
                        factoryBoot = getMsgList(xpp, "factoryBoot");
                } else if (xpp.getName().equals("commonParams")) {
                    if (paramName != null)
                        returnObj = getParam(xpp, "commonParams");
                    else
                        commonParams = getParam(xpp, "commonParams");
                }
            } catch (Throwable t) {
                // 此前静默吞掉：factoryBoot/commonParams 变 null 后，启动"成功"但配置全失效，
                // 排查时没有任何线索。解析阶段日志模块可能尚未创建，直接 stderr 最稳。
                System.err.println("parse factory config error: " + t);
                t.printStackTrace();
            }
            return returnObj;
        }
    }

    public TLMsg moduleActionStart(String module, TLMsg msg) {
        if (ifModuleMonitor == false)
            return msg;
        TLMsg mmsg = createMsg().setAction("actionStart").setParam(MODULENAME, module).setParam(MSG, msg);
        TLMsg mreturnMsg = putMsg(moduleMonitor, mmsg);
        if (mreturnMsg == null)
            return msg;
        else
            return mreturnMsg;
    }

    public TLMsg moduleActionEnd(String module, TLMsg msg, TLMsg returnMsg) {
        if (ifModuleMonitor == false)
            return returnMsg;
        TLMsg mmsg = createMsg().setAction("actionEnd")
                .setParam(MODULENAME, module)
                .setParam(RETURNMSG, returnMsg)
                .setParam(MSG, msg);
        TLMsg mreturnMsg = putMsg(moduleMonitor, mmsg);
        if (mreturnMsg == null)
            return returnMsg;
        else
            return mreturnMsg;
    }
}
