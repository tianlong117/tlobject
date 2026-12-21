package cn.tianlong.tlobject.base;

import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.utils.TLDataUtils;
import cn.tianlong.tlobject.utils.TLMsgUtils;
import cn.tianlong.tlobject.utils.TLToolsUtils;
import cn.tianlong.tlobject.utils.TLXmlConfigWriter;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.lang.reflect.Field;
import java.security.MessageDigest;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static java.lang.Thread.sleep;

/**
 * 创建日期：2018/4/5 on 8:46
 * 描述:
 * 作者:tianlong
 */

/**
 *  TLBaseModule 为消息对象编程的基础，继承此类的模块对象则具有消息对象的功能和属性。
 *
 */
public abstract class TLBaseModule extends TLBaseObject {
    public static final String PRERESULT = "beforeResult";
    protected String applicationId="tlobjectApp";
    protected boolean ifMonitor = false;    //是否开启工厂监控 ，默认关闭
    //声明处初始化保证永不为null：运行期热加载/注册消息（hotLoadModule/registerFunction等）并发到达时，
    //只剩线程安全的CHM.put操作，消除 check-then-act 惰性初始化竞态。volatile 兜底 setConfig 换引用的可见性
    protected volatile ConcurrentHashMap<String, HashMap<String, String>> modulesClass = new ConcurrentHashMap<>();  //定义的模块配置，取代工厂配置，getmodule 时自动赋值
    protected volatile ConcurrentHashMap<String, HashMap<String, String>> modulesParams = new ConcurrentHashMap<>();  //定义的模块配置参数params，getmodule 时自动赋值
    protected ConcurrentHashMap<String, HashMap<String, String>> paramsForModules;   //定义参数适用的模块，getmodule 时自动赋值
    protected Map<String, Object> modules = new ConcurrentHashMap<>();   // 模块对象实例，名字对应该模块的实例
    protected volatile Map<String, Method> classMethods ;   // 类方法的实例，名字对应该方法的实例
    /** getMethod 负缓存：不存在的 action 记在这里，避免每条消息重复 synchronized + 全类层次反射 */
    protected volatile Set<String> missingMethods ;
    // 四张消息/钩子表与 modulesClass 同样在声明处初始化：运行期动态注册（addBeforeMsg/addAfterMsg/
    // addMsgTable/addInitMsg）并发到达时不存在 check-then-act 惰性建表（旧实现后建者覆盖先建者，
    // 先注册的条目静默丢失）；volatile 保障 initProperty/reloadConfig 换引用后的可见性。
    protected volatile ConcurrentHashMap<String, HashMap<String, Object>> msgTable = new ConcurrentHashMap<>();   //消息路由表，msgid→{msglist:ArrayList<TLMsg>, mode:"parallel", ...}
    protected volatile ArrayList<TLMsg> initMsgTable = new ArrayList<>();          //对象初始化时，还没放入工厂，执行的消息队列
    protected ArrayList<TLMsg> startMsgTable;          //对象初始化后，已经放入工厂，执行的消息队列
    protected volatile ConcurrentHashMap<String, ArrayList<TLMsg>> beforeMsgTable = new ConcurrentHashMap<>();          //方法运行前执行的msg列表
    protected volatile ConcurrentHashMap<String, ArrayList<TLMsg>> afterMsgTable = new ConcurrentHashMap<>();          //方法运行后执行的msg列表
    // 运行期经消息动作动态追加的路由/钩子/初始化消息：reloadConfig 重新解析配置表后回放，
    // 避免"重载配置"把运行期注册静默清空（只记录运行期动作入口，配置解析本身不受影响）
    private final CopyOnWriteArrayList<RuntimeMsgAdd> runtimeBeforeMsgAdds = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<RuntimeMsgAdd> runtimeAfterMsgAdds = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<RuntimeMsgTableOp> runtimeMsgTableOps = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<TLMsg> runtimeInitMsgs = new CopyOnWriteArrayList<>();
    private static final class RuntimeMsgAdd {
        final String key;
        final TLMsg msg;
        final int position;
        RuntimeMsgAdd(String key, TLMsg msg, int position) {
            this.key = key; this.msg = msg; this.position = position;
        }
    }
    private static final class RuntimeMsgTableOp {
        final String msgId;
        final HashMap<String, Object> entry;   // 非 null：整条目合并覆盖
        final TLMsg appendMsg;                 // 非 null：向 msgId 追加一条
        RuntimeMsgTableOp(String msgId, HashMap<String, Object> entry, TLMsg appendMsg) {
            this.msgId = msgId; this.entry = entry; this.appendMsg = appendMsg;
        }
    }
    /** 本地模块懒创建串行锁：getModule 对 ifSaveModule=true 的缓存缺失路径避免并发建出两份实例 */
    private final Object localModuleCreateLock = new Object();
    protected TLObjectFactory moduleFactory;
    /** 模块参数。volatile + 写时复制：运行期 setParam/重载替换整个 Map 引用，读线程看到的是一致快照 */
    protected volatile HashMap<String, String> params;  //模块参数，在配置文件中设定
    /** 人读名称（params.displayName；未配置为 null，getter 回退 name） */
    protected String displayName;
    /** 一句话人读说明（params.summary；未配置为 null，getter 返回空串） */
    protected String summary;
    protected String configFile;
    protected TLModuleConfig mconfig;
    protected boolean destroy = true;       //工厂发出销毁命令时，返回的销毁标志
    protected volatile boolean shutdownable = true;  //是否允许关闭，默认允许
    /** 是否已成功执行 init（start 或 runInit 动作）。防重复 init 造成资源/initMsg 双份副作用 */
    protected volatile boolean initialized = false;
    /** 由 runActionWithFixedDelay/putMsgWithFixedDelay 创建并纳入模块生命周期管理的调度器 */
    protected final List<ScheduledExecutorService> scheduledServices = new CopyOnWriteArrayList<>();
    private static final AtomicInteger SCHEDULED_SERVICE_SEQ = new AtomicInteger();
    protected boolean autoConfig = true; //当配置文件没有设置 ，是否采取工厂自动配置 ，默认采用
    protected boolean ifLog = true;        //是否开启日志 ，默认开启
    protected boolean logWait = true;      //日志是否同步，默认同步
    protected LogLevel defaultLoglevel = LogLevel.INFO;     //默认日志级别
    protected List<String> logTags;       // 日志输出控制，允许日志输出的日志标签，分号分割，设置后只有定义的标签输出日志
    protected List<String> nologTags;     //日志输出控制，禁止日志输出的标签，分号分割
    protected String familyName;           // 家族名字，如 "app:b:d"，唯一标识模块在层级中的位置
    protected boolean ifExceptionHandle = true;   //发生异常时是否处理 ，默认处理，否则继续运行
    protected String exceptionHandler;     //异常处理模块，如果设置则由该模块处理异常，否则由工厂处理 。返回如果为空，则程序停止
    protected Boolean ifDoMsgTransfer =false;   //对于其他目的的msg是否执行msgTransfer ，默认不执行
    /** 模块创建时间。声明处初始化：无参构造路径（工厂反射兜底）也必须非 null，
     *  否则 start() 与 runAction 的计时行拆箱即 NPE */
    protected Long startTime = System.currentTimeMillis();
    public TLBaseModule() {
        super();
    }

    public TLBaseModule(String name) {
        this.name = name;
        this.familyName = name;  // 默认等于短名，子模块由工厂通过 cparams 覆盖
        modules.put(name, this);
        // startTime 由字段声明处初始化（对全部构造路径生效），此处不再重复赋值
    }
    public TLBaseModule(String name ,String configFile) {
        this( name);
        this.configFile =configFile ;
    }
    public TLBaseModule(String name, TLObjectFactory moduleFactory) {
        this( name);
        registFactory(moduleFactory);
        this.moduleFactory = moduleFactory;
    }
    public TLBaseModule(String name, String configFile,TLObjectFactory moduleFactory) {
        this( name,moduleFactory);
        this.configFile =configFile ;
    }
    public void setFactory(TLObjectFactory moduleFactory) {
        TLObjectFactory oldFactory = this.moduleFactory;
        this.moduleFactory = moduleFactory;
        if (oldFactory != null && oldFactory != moduleFactory) {
            // 切换/清空工厂时移除旧工厂的本地注册条目，避免残留引用与旧名误路由
            modules.remove(oldFactory.getName(), oldFactory);
            modules.remove(MODULEFACTORY, oldFactory);
        }
        if(moduleFactory==null)
            return;
        registFactory(moduleFactory);
    }
    private void  registFactory(TLObjectFactory factory){
        if (factory == null)
            return;
        String factoryName =factory.getName();
        modules.put(factoryName, factory);

            modules.put(MODULEFACTORY, factory);
    }
    /** setFactory 消息动作：走 setFactory() 统一入口（旧工厂注册清理 + 新工厂登记），缺参/类型错返回失败 */
    private TLMsg setFactoryAction(Object fromWho, TLMsg msg) {
        Object factoryObj = msg.getParam("moduleFactory");
        if (factoryObj == null) {
            putLog(name + " setFactory 缺少 moduleFactory 参数", LogLevel.WARN, MODULE_SETFACTORY);
            return createMsg().setParam(RESULT, false).setParam("error", "moduleFactory required");
        }
        if (!(factoryObj instanceof TLObjectFactory)) {
            putLog(name + " setFactory: moduleFactory 参数不是 TLObjectFactory: "
                    + factoryObj.getClass().getName(), LogLevel.ERROR, MODULE_SETFACTORY);
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "moduleFactory must be TLObjectFactory");
        }
        setFactory((TLObjectFactory) factoryObj);
        return createMsg().setParam(RESULT, true);
    }
    public TLObjectFactory getFactory() {
        return moduleFactory;
    }

    /** 获取家族名字（如 "app:b:d"），唯一标识模块在层级中的位置 */
    public String getFamilyName() {
        return familyName != null ? familyName : name;
    }

    /**
     * 人读名称：params.displayName；未配置/空白回退模块短名 name。
     * 仅供展示（列表、配置头部），不用于路由/白名单/LLM 提示词。
     * 由基类 setSystemParams() 末尾统一解析（此时工厂参数、模块 own &lt;params&gt;、
     * msgTable 参数均已合并），热更新路径 setParam() 同步刷新。
     */
    public String getDisplayName() {
        return displayName != null ? displayName : (name != null ? name : "");
    }

    /**
     * 一句话人读功能说明：params.summary；未配置/空白返回空串。
     * 仅供人读展示，不进入 LLM 提示词（LLM 侧仍用 description/skillDescription）。
     */
    public String getSummary() {
        return summary != null ? summary : "";
    }

    public String getConfigFile() {
        return configFile;
    }

    public synchronized TLBaseModule start(String configFile, HashMap<String, String> startParams) {
        if (initialized) {
            // 与 runInitAction 同口径：重复 start 不能再次 configure/init/runInitMsg（会建出双份资源）
            putLog(name + " 已初始化，忽略重复 start", LogLevel.WARN, "start");
            return this;
        }
        if (configFile != null)
            this.configFile = configFile;
        if (startParams != null)
            params = new HashMap<>(startParams);   // 拷贝：不持有/改写调用方传入的 Map（写时复制前提）
        configure();
        StringBuilder logBuffer0 = new StringBuilder().append(name).append(" begin start init ,params:\n\r");
        if(params !=null && !params.isEmpty())
        {
            for(String key : params.keySet())
                logBuffer0.append(key).append("=")
                        .append(isSecretParam(key) ? "***" : params.get(key)).append(";");
        }
        putLog(logBuffer0.toString(), LogLevel.DEBUG, "start");
        TLBaseModule initModule = init();
        if(initModule ==null)
            return null ;
        initialized = true;
        runInitMsg();
        Long startUseTime =System.currentTimeMillis()-startTime ;
        Long factoryTime=0L;
        if( moduleFactory !=null)
            factoryTime = moduleFactory.getRunTime(false);
        StringBuilder logBuffer = new StringBuilder().append(name).append(" have start over, configFile: ").append(this.configFile).append(" startTimes: ")
                                 .append(startUseTime).append("ms factoryTime:").append(factoryTime).append("ms");
        putLog(logBuffer.toString(), LogLevel.DEBUG, "start");
        return this ;
    }

    /** 启动参数日志脱敏：密码/密钥/令牌等只输出 ***。 */
    private static boolean isSecretParam(String key) {
        String k = key == null ? "" : key.toLowerCase();
        return k.contains("password") || k.contains("passwd") || k.contains("apikey")
                || k.contains("accesskey") || k.contains("secret") || k.contains("token")
                || k.contains("credential") || k.contains("bootstrapusers");
    }

    protected void configure() {
        setConfig();
        initProperty();
        setSystemParams();
        setfieldFromModule();
        reMakeProperty() ;
        setModuleParams();
    }
    protected Object setConfig() {
        // 只有显式指定的 configfile（或热加载时已解析出的路径）才报缺失；
        // autoConfig=true 但无 {name}_config.xml 是正常状态，不能在启动期刷 ERROR
        boolean explicitConfig = configFile != null && !configFile.isEmpty();
        String parseFile = resolveConfigFile();
        if (parseFile == null)
            return null;
        if (mconfig == null)
            mconfig = new TLModuleConfig(parseFile, moduleFactory != null ? moduleFactory.getConfigDir() : "");
        mconfig.setFactory(moduleFactory);
        mconfig= mconfig.parse(parseFile);
        if (mconfig != null && !mconfig.isParseOk()) {
            // XML 解析失败时 parse() 仍返回 this（半截配置）。继续拿它启动会把
            // "配置错误"掩盖成后续难以定位的模块缺失/空启动，统一按"配置不可用"处理。
            putLog("配置文件解析失败" + (mconfig.getParseError() != null ? "：" + mconfig.getParseError() : "")
                    + "，按未配置处理: " + parseFile, LogLevel.ERROR);
            mconfig = null;
            configFile = null;
            return null;
        }
        if(mconfig ==null) {
           configFile=null ;
           if (explicitConfig)
               putLog("配置文件不可用: " + parseFile, LogLevel.ERROR);
        } else
            configFile =parseFile ;
        return  mconfig;
    }

    private void setSystemParams() {
        if (params != null && !params.isEmpty()) {
            if (params.get("applicationId") != null)
                applicationId = params.get("applicationId");
            if (params.get(IFDOMSGTRANSFERACTION) != null)
                ifDoMsgTransfer = Boolean.parseBoolean(params.get(IFDOMSGTRANSFERACTION));
            if (params.get("ifMonitor") != null)
                ifMonitor = Boolean.parseBoolean(params.get("ifMonitor"));
            if (params.get("autoConfig") != null)
                autoConfig = Boolean.parseBoolean(params.get("autoConfig"));
            if (params.get("exceptionHandler") != null)
                exceptionHandler =params.get("exceptionHandler");
            if (params.get("ifExceptionHandle") != null)
                ifExceptionHandle =Boolean.parseBoolean(params.get("ifExceptionHandle"));
            String ifLogStr = params.get("ifLog");
            if (ifLogStr != null && !ifLogStr.isEmpty())
                ifLog = Boolean.parseBoolean(ifLogStr);
            String logWaitStr = params.get("logWait");
            if (logWaitStr != null && !logWaitStr.isEmpty())
                logWait = Boolean.parseBoolean(logWaitStr);
            String loglevelstr = params.get("loglevel");
            if (loglevelstr != null && !loglevelstr.trim().isEmpty()) {
                try {
                    defaultLoglevel = LogLevel.valueOf(loglevelstr.trim().toUpperCase());
                } catch (IllegalArgumentException e) {
                    // 配置拼错/带非法值时回落 INFO 并记录，不再让 configure() 抛异常打崩启动
                    putLog("非法 loglevel 配置: " + loglevelstr + "，回落 INFO", LogLevel.ERROR);
                    defaultLoglevel = LogLevel.INFO;
                }
            }
            String logTagsStr = params.get("logtags");
            logTags =TLDataUtils.splitStrToList(logTagsStr,FENHAO) ;
            String nologTagsStr = params.get("nologtags");
            nologTags =TLDataUtils.splitStrToList(nologTagsStr,FENHAO) ;
            // 家族名字，由工厂创建时通过 cparams 传入；未传入则保持构造默认值（= name）
            if (params.get("familyName") != null) {
                this.familyName = params.get("familyName");
            }
        }
        setHumanMetaParams();
    }


    protected void initProperty() {
        if (mconfig != null)
        {
            // 防 null 回灌：配置文件无 <modules>/<modulesParams> 段时解析结果为 null，
            // 若直接覆盖会破坏声明处初始化的非 null 不变式，导致运行期惰性初始化竞态复活
            if (mconfig.getModulesClass() != null)
                modulesClass = mconfig.getModulesClass();
            if (mconfig.getModulesParams() != null)
                modulesParams =mconfig.getModulesParams();
            paramsForModules =mconfig.getParamsModules();
            // 配置无对应段时解析结果为 null：回落空表，维持"四张表永不为 null"的不变式，
            // 否则运行期 addBeforeMsg/addAfterMsg/addMsgTable/addInitMsg 又要回到惰性建表竞态
            initMsgTable = mconfig.getInitMsg() != null ? mconfig.getInitMsg() : new ArrayList<>();
            msgTable = mconfig.getMsgTable() != null ? mconfig.getMsgTable() : new ConcurrentHashMap<>();
            ConcurrentHashMap rawBefore = mconfig.getBeforeMsgTable();
            beforeMsgTable = rawBefore != null ? rawBefore : new ConcurrentHashMap<>();
            ConcurrentHashMap rawAfter = mconfig.getAfterMsgTable();
            afterMsgTable = rawAfter != null ? rawAfter : new ConcurrentHashMap<>();
            startMsgTable=mconfig.getStartMsgTable();
            // 参数合并优先级（既有设计，保持不变）：start 参数（工厂 cparams 或直接调用 start 传入的 Map）
            // 为底，模块 own 配置文件 <params> 覆盖其上。写时复制：每次合并生成新 Map 再替换引用，
            // 不与并发读线程共享同一个可变 HashMap（start() 已拷贝调用方 Map，不反向改写其内容）。
            if (params == null || params.isEmpty()) {
                HashMap<String, String> cparams = mconfig.getParams();
                params = cparams == null ? null : new HashMap<>(cparams);
            } else {
                HashMap<String, String> cparams = mconfig.getParams();
                if (cparams != null) {
                    HashMap<String, String> merged = new HashMap<>(params);
                    merged.putAll(cparams);
                    params = merged;
                }
            }
        }
        if (params !=null && params.get("applicationId") != null)
            applicationId = params.get("applicationId");
    }

    protected void reMakeProperty() {
        if(modulesParams !=null && !modulesParams.isEmpty())
            splitModulesParams(modulesParams);
        if(paramsForModules !=null && !paramsForModules.isEmpty())
            splitParamsModules(paramsForModules);
        if(initMsgTable !=null && !initMsgTable.isEmpty())
            setParamsFromMsg(initMsgTable);
        if(beforeMsgTable !=null && !beforeMsgTable.isEmpty())
        {
            setParamsFromMsg(beforeMsgTable) ;
            splitActionsArray(beforeMsgTable) ;
        }
        if(afterMsgTable !=null && !afterMsgTable.isEmpty())
        {
            setParamsFromMsg(afterMsgTable);
            splitActionsArray(afterMsgTable) ;
        }
        if(initMsgTable !=null && !initMsgTable.isEmpty())          // 设置 MSGTABLEUSETYPE 为 MSGTABLEONLY 方式
            setMsgTableUseType(initMsgTable,MSGTABLEONLY) ;
        if(startMsgTable !=null && !startMsgTable.isEmpty())
            setMsgTableUseType(startMsgTable,MSGTABLEONLY) ;
    }

    protected void setfieldFromModule() {
        if(params ==null)
            return;
        if(  params.get("fieldsInModule")!=null && !params.get("fieldsInModule").isEmpty())
        {
           String[] fields =TLDataUtils.splitStrToArray( params.get("fieldsInModule"),";");
           if(fields ==null)
               return;
            String fieldValueModule = "moduleFieldInDb" ;
           if( params.get("fieldValueModule")!=null && !params.get("fieldValueModule").isEmpty())
              fieldValueModule= params.get("fieldValueModule");
           for(int i=0 ;i<fields.length ; i++){
               String fieldName =fields[i];
               Field field =getField(fieldName) ;
               if(field ==null)
                   continue;
              String fieldType =field.getType().getSimpleName();
              fieldName =getFieldNameInApp(fieldName);
              TLMsg msg =createMsg().setAction("getFieldValue").setParam("fieldName",fieldName).setParam("fieldType",fieldType);
              TLMsg  fieldMsg = putMsg(fieldValueModule,msg);
              if(fieldMsg ==null ){
                  // 单个字段取不到值只跳过该字段（getFieldValue 正常返回 null 也会走到这里），
                  // 不能 return 把剩余 fieldsInModule 字段整批放弃
                  putLog(" field value unavailable, skip field:" + fieldName, LogLevel.WARN, "setfieldFromModule");
                  continue;
              }
              Object value =fieldMsg.getParam("value");
               try {
                   field.setAccessible(true);
                   field.set(this ,convertFieldValue(value, field.getType()));
               } catch (IllegalAccessException e) {
                   putLog(" field set error:"+ fieldName,LogLevel.ERROR);
                   putLog(e, LogLevel.ERROR, "setfieldFromModule");
               } catch (IllegalArgumentException e) {   // 含 NumberFormatException
                   // 值类型与字段类型不匹配（如 null 灌原始类型、配置写成 String）
                   // 不能让它逃出 configure() 把整个模块 start 打断
                   putLog(" field value type mismatch, field:" + fieldName
                                   + " expected:" + field.getType().getSimpleName()
                                   + " actual:" + (value == null ? "null" : value.getClass().getSimpleName()),
                           LogLevel.ERROR, "setfieldFromModule");
               }
           }
        }
    }
    public String getFieldNameInApp(String fieldName){
        return applicationId +":"+name+":"+fieldName;
    }
    public String getApplicationId(){
        return  applicationId;
    }
    public TLModuleConfig getModuleMConfig(){
        return  mconfig ;
    }

    protected void splitModulesParams(ConcurrentHashMap<String,HashMap<String,String>> modulesParams) {
        HashMap<String,HashMap<String,String>>  tmpMap =new HashMap<>();
        Iterator<?> entries = modulesParams.entrySet().iterator();
        while (entries.hasNext()) {
            Map.Entry entry = (Map.Entry) entries.next();
            String key = (String) entry.getKey();
            if(key.indexOf(";") !=-1)
            {
                String[] moduelsArray =TLDataUtils.splitStrToArray(key,";");
                if(moduelsArray ==null )
                    continue;
                for(int i=0 ; i<moduelsArray.length ; i ++)
                {
                    String moduleUnit = moduelsArray[i];
                    HashMap<String,String> mParams = (HashMap<String, String>) entry.getValue();
                    if(tmpMap.containsKey(moduleUnit))
                    {
                        HashMap<String,String> tmpParams =tmpMap.get(moduleUnit);
                        tmpParams.putAll(mParams);
                    }
                    else
                        // 不能把同一个 Map 实例挂到 a、b 两个模块名下：后续其他合并键
                        // （如 a;c）的 putAll 会经共享表串到另一个模块的参数里
                        tmpMap.put(moduleUnit,new HashMap<>(mParams));
                }
                entries.remove();
            }
        }
        if(tmpMap.isEmpty())
            return;
        for(String module : tmpMap.keySet())
        {
            HashMap<String,String> mParams =tmpMap.get(module);
            if (modulesParams.containsKey(module))
            {
                HashMap<String,String> tmpParams = modulesParams.get(module);
                tmpParams.putAll(mParams);
            }
            else
                modulesParams.put(module, mParams);
        }
    }

    private void splitParamsModules(ConcurrentHashMap<String,HashMap<String,String>> paramsModules) {
        for(String paramName : paramsModules.keySet())
        {
            HashMap<String,String> map =paramsModules.get(paramName) ;
            String value =map.get("value");
            String modules =map.get("modules");
            if(modules ==null || modules.isEmpty())
                continue;
            String[] moduelsArray =TLDataUtils.splitStrToArray(modules,";");
            if(moduelsArray ==null )
                continue;
            for(int i=0 ; i<moduelsArray.length ; i ++)
            {
               String moduleUnit = moduelsArray[i];
              if(modulesParams.containsKey(moduleUnit))
              {
                   HashMap<String,String> tmpParams =modulesParams.get(moduleUnit);
                   tmpParams.put(paramName,value);
              }
               else
                  {
                      HashMap<String,String> tmpParams =new HashMap<>();
                      tmpParams.put(paramName,value);
                      modulesParams.put(moduleUnit,tmpParams);
                  }
            }
        }
    }
    // 设置 MSGTABLEUSETYPE 为 MSGTABLEONLY 方式
   protected void  setMsgTableUseType(ArrayList<TLMsg> msgList ,String msgTableUserType){
        for(int i=0 ;i <msgList.size() ; i++){
            TLMsg msg =msgList.get(i) ;
            if(msg.systemParamIsNull(MSGTABLEUSETYPE))
                msg.setSystemParam(MSGTABLEUSETYPE,msgTableUserType) ;
        }
    }

    protected  void splitActionsArray(ConcurrentHashMap<String,ArrayList<TLMsg>> msgTableList){
        // 与 addMsg 用同一把表级锁协调（addMsg 先锁表再锁列表，这里保持同序防死锁）：
        // reloadConfig 重新展开期间并发 addBeforeMsg/addAfterMsg 不会把新加钩子丢进被替换的旧列表
        synchronized (msgTableList) {
            HashMap<String,ArrayList<TLMsg>> tmpMsgList =new HashMap<>() ;
            ArrayList<String> multiKeys =new ArrayList<>() ;
            for(String action : msgTableList.keySet())
            {

                if(action.indexOf(";") !=-1)
                {
                    multiKeys.add(action);
                    String[] actionArray =TLDataUtils.splitStrToArray(action,";");
                    if(actionArray ==null )
                        continue;
                    ArrayList<TLMsg> msgList =msgTableList.get(action);
                    if (msgList == null)
                        continue;
                    ArrayList<TLMsg> templateSnapshot;
                    synchronized (msgList) {
                        templateSnapshot = new ArrayList<>(msgList);
                    }
                    for(int i=0 ; i<actionArray.length ; i ++)
                    {
                        String actionUnit = actionArray[i];
                        if(actionUnit ==null || actionUnit.isEmpty())
                            continue;
                        ArrayList<TLMsg> msgListCopy =new ArrayList<>() ;
                        for(TLMsg msg :templateSnapshot)
                        {
                            TLMsg nmsg = new TLMsg() ;
                            nmsg.copyFromWithChain(msg);
                            msgListCopy.add(nmsg) ;
                        }
                        if(tmpMsgList.containsKey(actionUnit))
                        {
                            ArrayList<TLMsg> actionMsgList =tmpMsgList.get(actionUnit);
                            msgListCopy.addAll(actionMsgList);
                        }
                        // 无论是否与之前的多键条目重叠，都要写回合并后的列表，否则新组消息被丢弃
                        tmpMsgList.put(actionUnit, msgListCopy);
                    }
                }
            }
            // 展开后移除多键原条目：beforeMsgTable/afterMsgTable 按 action 精确查表，原键永远命不中，
            // 留着只会让本方法在 configure()/reloadConfig() 二次调用时把同一批 msg 再展开一遍
            for(String action : multiKeys)
                msgTableList.remove(action);
            if(tmpMsgList.isEmpty())
                return;
            for(String action : tmpMsgList.keySet())
            {
                ArrayList<TLMsg> msgList =tmpMsgList.get(action);
                if (msgTableList.containsKey(action))
                {
                    ArrayList<TLMsg> actionMsgList = msgTableList.get(action);
                    if (actionMsgList != null) {
                        synchronized (actionMsgList) {
                            msgList.addAll(new ArrayList<>(actionMsgList));
                        }
                    }
                    msgTableList.put(action, msgList);   // 合并结果必须写回，否则展开出来的 msg 被静默丢弃
                }
               else
                   msgTableList.put(action, msgList);
            }
        }
    }
    // 初始化 PARAMSFROMMSG 参数
    protected void setParamsFromMsg(ArrayList<TLMsg> msgList){
        for (int i = 0; i <  msgList.size(); i++){
            TLMsg msg =msgList.get(i) ;
            String[] paramskey = resolveParamsFromMsg(msg);
            if(paramskey !=null)
                msg.setSystemParam(PARAMSFROMMSG,paramskey) ;
        }
    }

    /**
     * PARAMSFROMMSG 兼容两种形态：XML 解析出来是 "a;b" 字符串，
     * reMakeProperty 归一化后是 String[]。msgTable / startMsgTable 不经过
     * setParamsFromMsg，直接强转会在使用处 CCE。
     */
    private static String[] resolveParamsFromMsg(TLMsg msg) {
        if (msg == null)
            return null;
        Object value = msg.getSystemParam(PARAMSFROMMSG);
        if (value instanceof String[])
            return (String[]) value;
        if (value instanceof String && !((String) value).trim().isEmpty())
            return TLDataUtils.splitStrToArray(((String) value).trim(), ";");
        return null;
    }

    private void setParamsFromMsg(ConcurrentHashMap<String, ArrayList<TLMsg>> msgHashMap){
        for(ArrayList<TLMsg> msgList :msgHashMap.values()){
            ArrayList<TLMsg> snapshot;
            synchronized (msgList) {
                snapshot = new ArrayList<>(msgList);
            }
            setParamsFromMsg(snapshot);
        }
    }
    protected Field getField(String fieldName){
        // 逐级查父类：fieldsInModule/setField 允许操作继承自 TLBaseModule 的字段
        Class<?> clazz = this.getClass();
        while (clazz != null && clazz != Object.class) {
            try {
                return clazz.getDeclaredField(fieldName);
            } catch (NoSuchFieldException e) {
                clazz = clazz.getSuperclass();
            }
        }
        putLog("no field:"+fieldName ,LogLevel.ERROR, "getField");
        return null ;
    }

    /**
     * 把模块字段值转换成字段声明的类型（DB 字段值可能是 String，setField 由外部传入）。
     * 转换失败时返回原值，交由 {@code Field.set} 抛 IllegalArgumentException，
     * 由调用方记录"类型不匹配"，而不是让异常打断 configure()。
     */
    private static Object convertFieldValue(Object value, Class<?> fieldType) {
        if (value == null)
            return null;
        if (fieldType.isInstance(value))
            return value;
        if (value instanceof Number) {
            Number n = (Number) value;
            if (fieldType == int.class || fieldType == Integer.class) return n.intValue();
            if (fieldType == long.class || fieldType == Long.class) return n.longValue();
            if (fieldType == double.class || fieldType == Double.class) return n.doubleValue();
            if (fieldType == float.class || fieldType == Float.class) return n.floatValue();
            if (fieldType == short.class || fieldType == Short.class) return n.shortValue();
            if (fieldType == byte.class || fieldType == Byte.class) return n.byteValue();
            if (fieldType == boolean.class || fieldType == Boolean.class) return n.intValue() != 0;
            if (fieldType == String.class) return value.toString();
        }
        if (value instanceof String) {
            String s = ((String) value).trim();
            if (s.isEmpty())
                return null;
            try {
                if (fieldType == int.class || fieldType == Integer.class) return Integer.parseInt(s);
                if (fieldType == long.class || fieldType == Long.class) return Long.parseLong(s);
                if (fieldType == double.class || fieldType == Double.class) return Double.parseDouble(s);
                if (fieldType == float.class || fieldType == Float.class) return Float.parseFloat(s);
                if (fieldType == short.class || fieldType == Short.class) return Short.parseShort(s);
                if (fieldType == byte.class || fieldType == Byte.class) return Byte.parseByte(s);
                if (fieldType == boolean.class || fieldType == Boolean.class) return Boolean.parseBoolean(s);
                if (fieldType == char.class || fieldType == Character.class) return s.charAt(0);
            } catch (NumberFormatException e) {
                return value;      // 交给 Field.set 报类型不匹配
            }
        }
        return value;
    }
    protected Field[] getAllFields(){
        Class clazz = this.getClass();
        List<Field> fieldList = new ArrayList<>();
        while (clazz != null){
            fieldList.addAll(new ArrayList<>(Arrays.asList(clazz.getDeclaredFields())));
            clazz = clazz.getSuperclass();
        }
        Field[] fields = new Field[fieldList.size()];
        fieldList.toArray(fields);
        return fields;
    }
    /** 覆盖方法时，如果初始化成功要返回对象实例句柄this，否则返回空值 **/
    protected abstract TLBaseModule init();
    protected void setModuleParams() {
    }

    /**
     * 统一解析人读元数据（displayName/summary）。
     * configure() 顺序已为 initProperty → setSystemParams，本方法由 setSystemParams()
     * 末尾调用（start/reload/setParam 三条路径均覆盖）；此时工厂参数、模块 own
     * &lt;params&gt;、msgTable 参数都已合并。子类覆盖 setModuleParams() 大多不调 super，
     * 不能把解析放在那里。
     */
    protected void setHumanMetaParams() {
        displayName = getParamNonEmpty(MODULE_P_DISPLAYNAME);
        summary = getParamNonEmpty(MODULE_P_SUMMARY);
    }


    protected void runInitMsg() {
        if (initMsgTable != null)
        {
            putLog("start run initMsg", LogLevel.DEBUG, "runInitMsg");
            doMsgList(initMsgTable, null, null);
        }
    }

    /**
     * runInit 消息动作：与 start() 同口径校验 init() 是否失败，并保证 init/initMsg 只执行一次
     * （运行中模块再收 runInit 不会重复建线程/重放 initMsg）。失败返回 RESULT=false。
     */
    private TLMsg runInitAction(Object fromWho, TLMsg msg) {
        if (initialized) {
            putLog(name + " 已初始化，忽略重复 runInit", LogLevel.WARN, "runInit");
            return createMsg().setParam(RESULT, true).setParam("alreadyInitialized", true);
        }
        TLBaseModule initModule = init();
        if (initModule == null) {
            putLog(name + " init 失败，跳过 runInitMsg", LogLevel.ERROR, "runInit");
            return createMsg().setParam(RESULT, false).setParam("error", "init failed");
        }
        initialized = true;
        runInitMsg();
        return createMsg().setParam(RESULT, true);
    }

    public void runStartMsg() {
        if (startMsgTable != null)
        {
            putLog("start run startMsg", LogLevel.DEBUG, "runStartMsg");
            doMsgList(startMsgTable, null, null);
        }
    }

    protected Object  parseConfig(String paramName){
        if (mconfig == null) {
            putLog("parseConfig: mconfig 未初始化，无法解析配置段: " + paramName,
                    LogLevel.WARN, "parseConfig");
            return null;
        }
        return mconfig.parseParamFromConfig(paramName);
    }

    protected TLMsg doAfterMsgTable( String action, TLMsg msg, TLMsg actionReturnMsg) {

        ArrayList msgList = afterMsgTable.get("*");
        if (msgList != null && !msgList.isEmpty())
        {
            putLogForMsglist("*" ,"after");
            TLMsg msgListReturnMsg = doMsgList(msgList, msg, actionReturnMsg);
            if (!ifDoNextMsg(msgListReturnMsg))
                return msgListReturnMsg;
            // 与 before 的 selectReturnMsg 对齐：通配 after 钩子默认只做善后（如 clearAndForward
            // 返回空消息），不能无条件拿它覆盖 action 结果；仅显式 RESULTFORNEXTMSG=true 时替换
            if (msgListReturnMsg != null
                    && TLDataUtils.parseBoolean(msgListReturnMsg.getSystemParam(RESULTFORNEXTMSG), false))
                actionReturnMsg = msgListReturnMsg;
        }
        msgList = afterMsgTable.get(action);
        if (msgList != null && !msgList.isEmpty())
        {
            putLogForMsglist(action ,"after");
            TLMsg msgListReturnMsg = doMsgList(msgList, msg, actionReturnMsg);
            return msgListReturnMsg;
        }
        return actionReturnMsg ;
    }

    protected TLMsg doBeforMsgTable(String action, TLMsg msg) {
        TLMsg msgListReturnMsg = null;
        ArrayList msgList = beforeMsgTable.get("*");
        if (msgList != null && !msgList.isEmpty())
        {
            putLogForMsglist("*" ,"before");
            msgListReturnMsg = doMsgList(msgList, msg, null);
            if (!ifDoNextMsg(msgListReturnMsg))
                return selectReturnMsg(msg, msgListReturnMsg);
        }
        msgList = beforeMsgTable.get(action);
        if (msgList != null && !msgList.isEmpty())
        {
            putLogForMsglist(action ,"before");
            TLMsg actionReturnMsg = doMsgList(msgList, msg, null);
            if (!ifDoNextMsg(actionReturnMsg))
                return selectReturnMsg(msg, actionReturnMsg);
            // action 钩子无返回值时保留 "*" 钩子的结果，否则通配钩子（如记忆召回）的结果被 null 覆盖
            if (actionReturnMsg != null)
                msgListReturnMsg = actionReturnMsg;
        }
        return selectReturnMsg( msg, msgListReturnMsg);
    }

    private void putLogForMsglist(String action ,String type){
        String tag =action+":"+type;
        if(checkIfLog(LogLevel.DEBUG,tag)==true){
            StringBuilder logBuffer = new StringBuilder();
            logBuffer.append("start run ");
            logBuffer.append(action);
            logBuffer.append("'s ");
            logBuffer.append(type);
            logBuffer.append(" msgTable");
            putContentLog(logBuffer.toString(), LogLevel.DEBUG, tag,true,null,name);
        }
    }

    private TLMsg selectReturnMsg(TLMsg msg, TLMsg returnMsg) {
            if (returnMsg == null)
                return msg;
            if (!returnMsg.systemParamIsNull(RESULTFORNEXTMSG) && TLDataUtils.parseBoolean(returnMsg.getSystemParam(RESULTFORNEXTMSG),false)==true)
               return returnMsg ;
            msg.setSystemParam(PRERESULT, returnMsg);
            if (TLDataUtils.parseBoolean(msg.getSystemParam(USEPRERETURNMSG),false)==true
                    ||TLDataUtils.parseBoolean(msg.getSystemParam(RESULTFORNEXTMSG),false)==true
                   )
                msg.addArgs(returnMsg.getArgs());
            return msg;
    }

    protected TLMsg doMsgList(ArrayList<TLMsg> msgList, TLMsg msg, TLMsg actionReturnMsg) {
        if (msgList == null)
            return null;
        // 快照遍历：before/after/msgTable 的值是 ArrayList，运行期 addBeforeMsg/addAfterMsg/addMsgTable
        // 会在其它线程修改（写端在 addMsg 里同步）；边遍历边改会丢更新或下标越界
        ArrayList<TLMsg> list;
        synchronized (msgList) {
            list = new ArrayList<>(msgList);
        }
        TLMsg returnMsg = null;
        int msgListSize = list.size();
        for (int i = 0; i <  msgListSize; i++)
        {
            TLMsg msgInMsgList = list.get(i);
            if (msgInMsgList == null)
                continue;
            TLMsg cmsg ;
            String msgTableUserType = (String) msgInMsgList.getSystemParam(MSGTABLEUSETYPE);
            String[] paramKeys = resolveParamsFromMsg(msgInMsgList);
            if (msgTableUserType !=null && msgTableUserType.equals(MSGTABLEONLY))
            {
                // MSGTABLEONLY 语义是"内容用表里的"，不是"引用用表里的"。
                // putMsg/getMsg 会就地修改 previous/source/destination/waitFlag；
                // 共享配置模板在 reload 后二次执行时 destination 已被清空、previous 指向
                // 上一次执行者，路由/异步语义都会串味。复制一份再发。
                cmsg = new TLMsg();
                cmsg.copyFromWithChain(msgInMsgList);
            }
            else
                {
                    if (msgTableUserType !=null && msgTableUserType.equals(USEMSG))
                    {
                        cmsg =msg ;
                        cmsg = copyMsgFromMsgTable(cmsg, msgInMsgList);
                     }
                    else
                        {
                             cmsg = new TLMsg();
                             cmsg = copyMsgFromMsgTable(cmsg, msgInMsgList);
                             if (msg != null )
                             {
                                 cmsg.setSystemParam(DOWITHMSG, msg);
                                  if(TLDataUtils.parseBoolean(msgInMsgList.getSystemParam(USEINPUTMSG),true)==true )
                                  {
                                      cmsg.copyParams(paramKeys,msg);
                                      cmsg.addSystemArgs(msg.getSystemArgs());
                                  }
                             }
                        }
                }
            // 前一条消息返回值/action 返回值注入对 MSGTABLEONLY 同样生效（initMsg/startMsg 表默认该模式）
            usePreReturnMsg(cmsg , returnMsg) ;
            if (actionReturnMsg != null )
            {
                cmsg.setSystemParam(PRERESULT, actionReturnMsg);
                if(TLDataUtils.parseBoolean(msgInMsgList.getSystemParam(USEACTIONRETURNMSG),false)==true)
                    cmsg.copyParams(paramKeys,actionReturnMsg );
            }
            putLog(cmsg,LogLevel.DEBUG,"doMsgList");
            if(cmsg.getWaitFlag()==true)
                returnMsg = putMsg(name, cmsg);
            else {
                putMsg(name, cmsg);  //异步无返回值
                returnMsg = actionReturnMsg;
            }
            if (i == msgListSize-1 || !ifDoNextMsg(returnMsg)  )
            {
                if ( TLDataUtils.parseBoolean(msgInMsgList.getSystemParam(RETURNACTIONRETURNMSG),false)==true
                        ||
                    (msg !=null && TLDataUtils.parseBoolean(msg.getSystemParam(RETURNACTIONRETURNMSG),false)==true))
                    returnMsg= actionReturnMsg;
                break;
            }
        }
        return returnMsg;
    }
    /**
     * 与 doMsgList 对称的并行执行器：所有 msg 独立 copyFrom template + 注入 paramKeys，
     * putMsgGroupByThread 并发发出，返回 TLMsg 内含 RESULT 为 List&lt;TLMsg&gt; 原始结果集
     * （无格式化——标注由应用层完成）。未设置 destination 的 msg 默认发往本模块自身。
     */
    @SuppressWarnings("unchecked")
    protected TLMsg doMsgListParallel(ArrayList<TLMsg> msgList, TLMsg msg, int waitTime) {
        List<TLMsg> parallelMsgs = new ArrayList<>();
        if (msgList == null)
            return null;
        ArrayList<TLMsg> snapshot;
        synchronized (msgList) {
            snapshot = new ArrayList<>(msgList);
        }
        for (TLMsg template : snapshot) {
            if (template == null)
                continue;
            TLMsg step = new TLMsg();
            step.copyFromWithChain(template);
            // 模板自身携带的等待/join 语义同样不能带进并行子消息（XML <msg taskWaitTime=...> 会进系统参数）
            step.removeSystemParam(TASKWAITTIME);
            step.removeSystemParam(IFTASKJOIN);
            // 从原始消息注入参数，遵循 MSGTABLEONLY 外的 copyMsgFromMsgTable 语义
            String useType = (String) template.getSystemParam(MSGTABLEUSETYPE);
            if (useType == null || !useType.equals(MSGTABLEONLY)) {
                String[] paramKeys = resolveParamsFromMsg(template);
                // 与 doMsgList 对齐：useInputMsg=false 时不注入原始消息参数/系统参数。
                // 旧实现无条件 copyParams 一次、再按开关复制一次——开关形同虚设且重复拷贝。
                if (msg != null && TLDataUtils.parseBoolean(template.getSystemParam(USEINPUTMSG), true) == true) {
                    step.copyParams(paramKeys, msg);
                    // 触发消息的等待/join 语义不能带进子消息：TASKWAITTIME 会让
                    // putMsgGroupByThread 里每条 putMsg 各自阻塞等待（并行退化成串行，
                    // waitTime=0 时逐条等到任务结束）；IFTASKJOIN 会让发送端当场 join。
                    Map<String, Object> callerSys = msg.getSystemArgs();
                    if (callerSys != null) {
                        for (Map.Entry<String, Object> sysEntry : callerSys.entrySet()) {
                            String sysKey = sysEntry.getKey();
                            if (TASKWAITTIME.equals(sysKey) || IFTASKJOIN.equals(sysKey))
                                continue;
                            step.setSystemParam(sysKey, sysEntry.getValue());
                        }
                    }
                }
            }
            step.setSource(name);
            if (step.getDestination() == null || step.getDestination().isEmpty())
                step.setDestination(name);   // 缺省发往本模块自身
            parallelMsgs.add(step);
        }
        TLMsg groupResult = putMsgGroupByThread(parallelMsgs, waitTime);
        return groupResult;
    }

    protected   boolean ifToMySelf(String destination ){
        if(destination ==null)
            return true ;
        // 先判断裸模块名（独立/单元测试无工厂时也要能识别发给自身）
        if(destination.equals(name))
            return true ;
        // 无工厂时没有 "name@factory" 形式可比，按"不是自己"处理
        if(moduleFactory ==null)
            return false ;
        int index =destination.indexOf("@");
        if(index <0 && destination.equals(name))
          return true ;
        if(destination.equals(name+"@"+moduleFactory.getName()) || destination.equals(name+"@"+MODULEFACTORY) )
            return  true ;
         return  false ;
    }
    public TLMsg getMsg(Object fromWho, TLMsg msg) {
        putLog(msg, LogLevel.TRACE, "getMsg");
        // ifMonitor 依赖工厂监控接口：无工厂（独立运行/单测）时跳过监控，不能 NPE
        boolean monitor = ifMonitor && moduleFactory != null;
        if (monitor)
            msg = moduleFactory.moduleActionStart(name, msg);
        if (!ifDoNextMsg(msg)) {
            if (monitor)
                return moduleFactory.moduleActionEnd(name, msg, msg);
            return msg;
        }
        TLMsg returnMsg;
        String destination = msg.getDestination();
        if (!ifToMySelf(destination) )
        {
            if(ifDoMsgTransfer ==true && TLDataUtils.parseBoolean(msg.getSystemParam(IFDOMSGTRANSFERACTION),false) ==true)
            {
                TLMsg tranferMsg = createMsg().setAction(MODULE_MSGTRANSFER).setParam("domsg", msg);
                msg = tranferMsg;
            }
            else {
                returnMsg = putMsg(destination, msg);
                if (monitor)
                    returnMsg = moduleFactory.moduleActionEnd(name, msg, returnMsg);
                return returnMsg;
            }
        }
        msg.setDestination(null);  // 防止可能的循环
        //防止某些情况直接使用msg而没有清空destiantion，导致循环
     //   msg.setDestination(null);
        String msgId = msg.getMsgId();
        String action = msg.getAction();
        if ( action == null && msgId == null)
            returnMsg = defaultAction( fromWho, msg);
        else if (action == null && msgId != null )  //检查是否设置msgid
            returnMsg = checkMsgId(msgId, fromWho, msg);
        else {
            TLMsg preResult =null ;
            if(beforeMsgTable  !=null && !beforeMsgTable.isEmpty() && TLDataUtils.parseBoolean(msg.getSystemParam(IGNOREBEFORE),false) == false)
            {
                returnMsg =doBeforMsgTable( action, msg);
                preResult= (TLMsg) returnMsg.getSystemParam(PRERESULT);
                if (preResult == null && returnMsg != null && returnMsg != msg
                        && !returnMsg.systemParamIsNull(MODULE_DONEXTMSG)) {
                    // before 钩子以 RESULTFORNEXTMSG=true 直接返回替换消息时，若同时带
                    // DONEXTMSG=false，也必须阻止后续 action（此前 preResult=null 被当成继续）
                    preResult = returnMsg;
                }
            }
            else
                returnMsg =msg ;
            if (ifDoNextMsg(preResult))
            {
                try {
                    returnMsg = runAction(fromWho, returnMsg);
                } catch (Exception e) {
                    returnMsg = exception(returnMsg, e);
                }
                // 先执行 nextMsg 链，再执行 afterMsgTable
                // 这样 after 钩子在整条处理链完成后触发，语义上更正确（善后/清理）
                // 同时也让 before→action→nextMsg→after 形成天然的断点配对
                TLMsg nextMsg = msg.getNextMsg();
                if (nextMsg != null && ifDoNextMsg(returnMsg))
                {
                    usePreReturnMsg(nextMsg ,returnMsg) ;
                    if (fromWho instanceof IObject) {
                        returnMsg = ((IObject) fromWho).putMsg(this, nextMsg);
                    } else {
                        // 直接通过公共 getMsg(null/非IObject, msg) 调用带链消息时不能强转 fromWho
                        if (fromWho != null) nextMsg.setPrevious(String.valueOf(fromWho));
                        returnMsg = getMsg(fromWho, nextMsg);
                    }
                }
                if (afterMsgTable !=null && !afterMsgTable.isEmpty() && TLDataUtils.parseBoolean(msg.getSystemParam(IGNOREAFTER),false)== false && ifDoNextMsg(returnMsg))
                     returnMsg = doAfterMsgTable(action, msg, returnMsg);
            } else
                {
                preResult.removeSystemParam(MODULE_DONEXTMSG);
                returnMsg = preResult;
                }
        }
        if (monitor)
            returnMsg = moduleFactory.moduleActionEnd(name, msg, returnMsg);
        return returnMsg;
    }
   private  TLMsg  usePreReturnMsg(TLMsg msg ,TLMsg returnMsg){
       if (returnMsg != null)
       {
           if (TLDataUtils.parseBoolean(msg.getSystemParam(USEPRERETURNMSG),false)==true) {
               msg.copyParams(resolveParamsFromMsg(msg),returnMsg);
               if(returnMsg.getParam(RESULT) !=null)
                   msg.setParam(INPUT,returnMsg.getParam(RESULT)) ;
               else
                   msg.setParam(INPUT,returnMsg.getSingleParam(null));
           }
       }
       return  msg ;
   }
   protected TLMsg defaultAction(Object fromWho, TLMsg msg) {
        return null ;
    }

    protected TLMsg exception(TLMsg msg, Exception exception) {
        StringBuilder sb = new StringBuilder();
        sb.append(name);
        if(msg !=null){
            sb.append("\n [msg]:");
            sb.append(TLMsgUtils.msgToStr(msg));
        }
        sb.append("\n ");
        sb.append(TLToolsUtils.exceptionToString(exception));
        sb.append("\n");
        String content = sb.toString();
        // 上面的拼装已按 msg 可能为 null 处理，这里不能再直接解引用（before 钩子返回 null 等路径）
        String logTag = (msg == null || msg.getAction() == null) ? "exception" : msg.getAction();
        putLog(content, LogLevel.ERROR, logTag);
        if(ifExceptionHandle==false)
            return createMsg().setParam(EXCEPTIONHANDLER_P_MSG,msg);
        TLMsg  handlerMsg =createMsg().setAction(EXCEPTIONHANDLER_HANDLER).setParam(EXCEPTIONHANDLER_P_MODULE,name)
                .setParam(EXCEPTIONHANDLER_P_MSG,msg).setParam(EXCEPTIONHANDLER_P_EXCEPTION,exception);
        TLMsg returnMsg;
        if(exceptionHandler !=null)
           returnMsg= putMsg(exceptionHandler,handlerMsg);
        else if(moduleFactory != null)
            returnMsg= putMsg(moduleFactory,handlerMsg);
        else {
            putLog("exception handler unavailable (no moduleFactory), module:" + name,
                    LogLevel.WARN, "exception");
            // 无工厂/无异常处理器时不能只返回空消息（调用方会把异常当正常结果）；
            // 带 RESULT=false + error 返回，调用方可按失败处理（含异常文本）
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "模块执行异常: " + exception)
                    .setParam(EXCEPTIONHANDLER_P_MSG, msg);
        }
        if(returnMsg ==null) {
            if(moduleFactory != null)
                moduleFactory.shutdown(-1);
            else
                putLog("exception handler returned null", LogLevel.WARN, "exception");
        }
        return returnMsg;
    }

    protected Boolean ifDoNextMsg(TLMsg returnMsg) {
         if(returnMsg ==null)
             return true ;
         return TLDataUtils.parseBoolean(returnMsg.getSystemParam(MODULE_DONEXTMSG),true);
    }
    protected String getFactoryParam(String paramName){
        return moduleFactory == null ? null : moduleFactory.getParam(paramName) ;
    }
    protected String getModuleParam(String moduleName ,String paramName){
        TLMsg returnMsg =putMsg(moduleName,createMsg().setAction(MODULE_GETPARAM)
                .setParam(MODULE_PARAMS,paramName));
        if (returnMsg == null)
            return null;
        return returnMsg.getStringParam(paramName, null);
    }
    protected void invokeActionInThread(String action ,IObject fromWho ,TLMsg msg)
    {
        TLMsg thMsg =createMsg().setAction("runActionInThread")
                   .setParam(MSG_P_ACTION,action)
                   .setWaitFlag(false);
        if(msg !=null)
        {
            thMsg.setParam("dmsg",msg) ;
            if(!msg.systemParamIsNull(INTHREADPOOL))
                thMsg.setSystemParam(INTHREADPOOL,msg.getSystemParam(INTHREADPOOL));
            if(!msg.systemParamIsNull(THREADPOOLNAME))
               thMsg.setSystemParam(THREADPOOLNAME,msg.getSystemParam(THREADPOOLNAME));
        }
        fromWho.putMsg(this,thMsg);
    }
    protected TLMsg invokeActionInThreadAndWait(String action ,TLBaseModule fromWho ,TLMsg msg)
    {
        if (msg == null || fromWho == null) {
            putLog(name + " invokeActionInThreadAndWait 缺少参数: msg/fromWho 为空",
                    LogLevel.WARN, "invokeActionInThreadAndWait");
            return null;
        }
        TLMsg thMsg =createMsg().setAction("runActionInThread").setParam(MSG_P_ACTION,action)
                .setParam("dmsg",msg) .setWaitFlag(false);
        thMsg.setSystemParam(INTHREADPOOL,msg.getSystemParam(INTHREADPOOL,true));
        thMsg.setSystemParam(THREADPOOLNAME,msg.getSystemParam(THREADPOOLNAME));
        // TASKWAITTIME=0 = 一直等到任务结束（调用方可用线程 interrupt 打断 await）。
        // 需要超时上限的调用方应改用 putMsgByThread(msg, waitTime)。
        thMsg.setSystemParam(TASKWAITTIME,0);
        return  fromWho.putMsg(this,thMsg);
    }
    protected TLMsg invokeAction(String action,Object fromWho,TLMsg msg){
        Method method =getMethod(action) ;
        if(method==null)
            return null ;
        TLMsg result = null;
        try {
            result = (TLMsg) method.invoke(this,fromWho,msg);
        } catch (IllegalAccessException e) {
            putLog(e, LogLevel.ERROR, action);
        } catch (InvocationTargetException e) {
            // method.invoke 的栈只有反射包装，业务异常的真正位置在 getCause()。
            // 解包后继续抛给外层 getMsg 的统一异常处理链（此前吞掉只打日志，EXCEPTIONHANDLER 收不到）
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof Error) throw (Error) cause;
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            throw new RuntimeException(cause);
        }
        return result;
    }

    private Method getMethod(String action) {
        String actionName = this.getClass().getSimpleName() + ":" + action;
        Map<String, Method> methods = classMethods;
        Set<String> missing = missingMethods;
        if (methods != null && missing != null) {
            Method cached = methods.get(actionName);
            if (cached != null)
                return cached;
            if (missing.contains(actionName))
                return null;
        }
        synchronized (this) {
            if (classMethods == null)
                classMethods = new ConcurrentHashMap<>();
            if (missingMethods == null)
                missingMethods = ConcurrentHashMap.newKeySet();
            Method method = classMethods.get(actionName);
            if (method != null)
                return method;
            if (missingMethods.contains(actionName))
                return null;
            method = getDeclaredMethod(this, action);
            if (method == null) {
                // 负结果缓存：高频错拼 action 不再每条消息都 synchronized + 全类层次反射
                missingMethods.add(actionName);
                return null;
            }
            if (!method.isAccessible())
                method.setAccessible(true);
            classMethods.put(actionName, method);
            return method;
        }
    }

    /**
     * 循环向上转型, 获取对象的 DeclaredMethod
     * @param object : 子类对象
     * @param methodName : 父类中的方法名
     * @return 父类中的方法对象
     */
    private Method getDeclaredMethod(Object object, String methodName){
        Method method = null ;
        for(Class<?> clazz = object.getClass(); clazz != Object.class; clazz = clazz.getSuperclass()) {
            try {
                method = clazz.getDeclaredMethod(methodName,Object.class,TLMsg.class);
                putLog("获取类方法，类："+clazz.getName()+" ,方法:"+methodName,LogLevel.DEBUG,"getMethod");
                return method ;
            } catch (Exception e) {
                //这里甚么都不要做！并且这里的异常必须这样写，不能抛出去。
                //如果这里的异常打印或者往外抛，则就不会执行clazz = clazz.getSuperclass(),最后就不会进入到父类中了
            }
        }
        return null;
    }

    protected ScheduledExecutorService runActionWithFixedDelay(String taskAction ,int period )
    {
      return  runActionWithFixedDelay( taskAction,this,null ,0 , period ,TimeUnit.SECONDS);
    }
    protected ScheduledExecutorService runActionWithFixedDelay(String taskAction,Object fromWho,TLMsg msg ,int delay ,int period ,TimeUnit unit)
    {
        final TLMsg template = msg;
        Runnable runnable = new Runnable() {
            public void run() {
                try {
                    // 每次执行使用消息副本：避免 getMsg/putMsg/业务方法改写同一消息导致后续周期脏状态
                    TLMsg runMsg = template == null ? null : new TLMsg().copyFromWithChain(template);
                    invokeAction( taskAction, fromWho, runMsg);
                } catch (Throwable t) {
                    // Error 逃逸会让 scheduleWithFixedDelay 静默终止后续周期，必须一并兜住
                    logScheduledError("runActionWithFixedDelay", t);
                }
            };
        };
        ScheduledExecutorService service = newScheduledService("runActionWithFixedDelay");
        service.scheduleWithFixedDelay(runnable, delay, period, unit);
        return service ;
    }
    protected ScheduledExecutorService putMsgWithFixedDelay(String toWho,TLMsg msg ,int period )
    {
        return putMsgWithFixedDelay(toWho,msg ,0, period ,TimeUnit.SECONDS);
    }
    protected ScheduledExecutorService putMsgWithFixedDelay(String toWho,TLMsg msg ,int delay ,int period ,TimeUnit unit)
    {
        final TLMsg template = msg;
        Runnable runnable = new Runnable() {
            public void run() {
                try {
                    TLMsg runMsg = template == null ? null : new TLMsg().copyFromWithChain(template);
                    putMsg(toWho,runMsg);
                } catch (Throwable t) {
                    logScheduledError("putMsgWithFixedDelay", t);
                }
            };
        };
        ScheduledExecutorService service = newScheduledService("putMsgWithFixedDelay");
        service.scheduleWithFixedDelay(runnable, delay, period, unit);
        return service ;
    }

    /** 创建守护线程单线程调度器并登记到模块生命周期，destroy 时统一关闭 */
    private ScheduledExecutorService newScheduledService(String tag) {
        final String threadName = "tl-scheduled-" + name + "-" + tag + "-"
                + SCHEDULED_SERVICE_SEQ.incrementAndGet();
        ScheduledExecutorService service = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, threadName);
            t.setDaemon(true);
            return t;
        });
        scheduledServices.add(service);
        return service;
    }

    private void logScheduledError(String tag, Throwable t) {
        try {
            if (t instanceof Exception)
                putLog((Exception) t, LogLevel.ERROR, tag);
            else
                putLog(tag + " 周期任务抛出 Error，已拦截以保持后续调度: " + t, LogLevel.ERROR, tag);
        } catch (Throwable ignored) {
        }
    }

    protected void shutdownScheduledServices() {
        for (ScheduledExecutorService service : scheduledServices) {
            try {
                service.shutdownNow();
            } catch (Throwable ignored) {
            }
        }
        scheduledServices.clear();
    }
    protected TLMsg runAction(Object fromWho, TLMsg msg) {
        String action = msg.getAction();
        if (action == null)
        {
            action = "";
            msg.setAction(action) ;
        }
        TLMsg returnMsg = null;
        Long startTime =System.currentTimeMillis();
        switch (action) {
            case MODULE_SLEEP:
                 msleep(fromWho, msg);
                break;
            case MODULE_GETRUNMODULES:
                returnMsg = getRunModules(fromWho, msg);
                break;
            case MODULE_GETMODULECLASS:
                returnMsg = getModuleClass(fromWho, msg);
                break;
            case MODULE_SETFACTORY:
                returnMsg = setFactoryAction(fromWho, msg);
                break;
            case MODULE_GETMODULEBYMODULE:
                returnMsg = getModuleByModule(fromWho, msg);
                break;
            case MODULE_GETPARAM:
                returnMsg = getParam(fromWho, msg);
                break;
            case MODULE_GETCONFIGFILE:
                returnMsg = getConfigFileInfo(fromWho, msg);
                break;
            case MODULE_SETFIELD:
                returnMsg =setField(fromWho, msg);
                break;
            case MODULE_SETPARAM:
                returnMsg = setParam(fromWho, msg);
                break;
            case MODULE_INITACTION:
                returnMsg = runInitAction(fromWho, msg);
                break;
            case ADDMODULE:
                returnMsg = addModule(fromWho, msg);
                break;
            case ADDMODULECLASS:
                 addModuleClass(fromWho, msg);
                break;
            case RESETMODULE:
                returnMsg = resetModule(fromWho, msg);
                break;
            case GETMODULES:
                // 返回模块表快照：旧实现把内部活 Map 直接放进消息参数，外部可随意改写模块表
                returnMsg = createMsg().setParam("modules", new HashMap<>(modules));
                break;
            case MODULE_ADDMSGTABLE:
                returnMsg = addMsgTableFromMsg(fromWho, msg);
                break;
            case MODULE_ADDINITMSG:
                addInitMsg(msg);
                break;
            case MODULE_ADDBEFOREMSG:
                addMsgTable(ensureBeforeMsgTable(), "action", msg);
                putLog(name +" action:"+ action + "增加beforeMsg", LogLevel.DEBUG,"runAction");
                break;
            case MODULE_ADDAFTERMSG:
                addMsgTable(ensureAfterMsgTable(), "action", msg);
                putLog(name +" action:"+ action +" 增加afterMsg" , LogLevel.DEBUG,"runAction");
                break;
            case MODULE_RELOADCONFIG:
                returnMsg = reloadConfig(fromWho, msg);
                break;
            case MODULE_MSGTRANSFER:
                returnMsg = msgTransfer(fromWho, msg);
                break;
            case "runActionInThread":
                returnMsg = runActionInThread(fromWho, msg);
                break;
            case MODULE_DESTROY:
                returnMsg = destroy(fromWho, msg);
                break;
            case MODULE_HOTLOADMODULE:
                returnMsg = hotLoadModule(fromWho, msg);
                break;
            case MODULE_HOTUNLOADMODULE:
                returnMsg = hotUnloadModule(fromWho, msg);
                break;
            case "setshutdown":
                returnMsg = setShutdown(fromWho, msg);
                break;
            default:
                returnMsg = checkMsgAction(fromWho, msg);
        }
        Long actionTime =System.currentTimeMillis()-startTime ;
        putLog(name +" action:"+ action +" 运行时间:"+ actionTime+"(ms)", LogLevel.TRACE,"runAction");
        return returnMsg;
    }

    private TLMsg runActionInThread(Object fromWho, TLMsg msg) {
        String action = (String) msg.getParam(MSG_P_ACTION);
        TLMsg dmsg = (TLMsg) msg.getParam("dmsg");
        return invokeAction(action, fromWho,dmsg);
    }

    private void msleep(Object fromWho, TLMsg msg) {
        Object  time =msg.getParam(MODULE_P_SLEEPTIME);
        if(time ==null)
            return;
        // 非数字/非法字符串按 0 处理（不抛 NumberFormatException 进异常处理链），与框架其它宽容解析一致
        int ms = TLDataUtils.getIntParam(time, 0);
        if (ms <= 0)
            return;
        try {
            sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            putLog("msleep interrupted", LogLevel.DEBUG, "msleep");
        }
    }

    private TLMsg getModuleClass(Object fromWho, TLMsg msg) {
        // 深拷贝：TLMsg.addMap 是浅拷贝，内层模块配置 HashMap 直接返回会成为活引用，外部可改模块配置
        HashMap<String, HashMap<String, String>> snapshot = new HashMap<>();
        for (Map.Entry<String, HashMap<String, String>> e : modulesClass.entrySet()) {
            HashMap<String, String> cfg = e.getValue();
            snapshot.put(e.getKey(), cfg == null ? null : new HashMap<>(cfg));
        }
        return createMsg().addMap(snapshot);
    }

    protected TLMsg getRunModules(Object fromWho, TLMsg msg) {
        return  createMsg().addArgs(modules);
    }
    private TLMsg setField(Object fromWho, TLMsg msg) {
        String fieldName = (String) msg.getParam(FIELDNAME);
        Field field =getField(fieldName) ;
        if(field ==null)
            return null;
       Object fieldValue =  msg.getParam(FIELDVALUE);
        try {
            field.setAccessible(true);
            field.set(this,convertFieldValue(fieldValue, field.getType()));
            return createMsg().setParam(RESULT,true);
        } catch (IllegalAccessException e) {
            putLog("set field is error:"+ fieldName ,LogLevel.ERROR,"setField");
            putLog(e, LogLevel.ERROR, "setField");
            return createMsg().setParam(RESULT,false);
        } catch (IllegalArgumentException e) {
            putLog(" field value type mismatch, field:" + fieldName
                            + " expected:" + field.getType().getSimpleName()
                            + " actual:" + (fieldValue == null ? "null" : fieldValue.getClass().getSimpleName()),
                    LogLevel.ERROR, "setField");
            return createMsg().setParam(RESULT,false);
        }
    }

    /**
     * 按 setConfig 的规则解析候选配置文件路径（不保证文件存在）。
     * 无显式 configFile 且 autoConfig=false/无工厂时返回 null。
     */
    protected String resolveConfigFile() {
        if (configFile != null && !configFile.isEmpty())
            return configFile;
        // autoConfig 由 setSystemParams() 从 params 解析，而 setConfig() 先于它执行——
        // 首次 configure 时 autoConfig=false 还未生效，默认配置文件会被照常加载。
        // 这里先按 params 现值同步一次（start 时 params 已就位）。
        if (params != null && params.get("autoConfig") != null)
            autoConfig = Boolean.parseBoolean(params.get("autoConfig"));
        if (!autoConfig || moduleFactory == null)
            return null;
        return moduleFactory.getConfigDir() + name + "_config.xml";
    }

    /**
     * 文件/XML 级预检：用默认 TLModuleConfig 解析，不运行子类自定义 myConfig。
     * @return null=通过；否则错误文本（文件不可读/XML 非法）
     */
    protected String probeConfigFile(String parseFile) {
        if (parseFile == null || parseFile.isEmpty())
            return null;
        String configDir = moduleFactory != null ? moduleFactory.getConfigDir() : "";
        TLModuleConfig probe = new TLModuleConfig(parseFile, configDir);
        if (moduleFactory != null)
            probe.setFactory(moduleFactory);
        if (!probe.isWellFormed())
            return "配置文件不可读或 XML 不合法: " + parseFile;
        TLModuleConfig parsed = probe.parse(parseFile);
        if (parsed == null)
            return "配置文件不可读: " + parseFile;
        if (!parsed.isParseOk())
            return "配置解析失败: " + parseFile
                    + (parsed.getParseError() != null ? " (" + parsed.getParseError() + ")" : "");
        return null;
    }

    /**
     * 重新加载本模块配置：文件/XML 级预检通过后重新执行 configure()。
     * 注意：
     * - 不执行 init()/runStartMsg()，不重建子模块；
     * - params 只合并、不清理已删除的键；
     * - 预检不运行子类自定义 myConfig，子类语义由模块自己的 reload 逻辑保证；
     * - params.reload=true 的工厂重建路径不保证外部缓存引用更新；
     * - 重复重载含 initMsg/startMsg 的配置现由 TLModuleConfig.parse 复位解析状态（不再累积）；
     * - 运行期经 addBeforeMsg/addAfterMsg/addMsgTable/addInitMsg 动态添加的条目在重载后回放保留（配置派生内容按新文件刷新）；
     * - 预检与 configure 之间文件若被改写存在 TOCTOU；configure 中途失败可能留下部分状态；
     * - 本方法按模块串行（synchronized），但同一模块的其它配置入口仍需外部协调。
     */
    protected synchronized TLMsg reloadConfig(Object fromWho, TLMsg msg) {
        String oldConfigFile = configFile;
        try {
            String parseFile = resolveConfigFile();
            String probeError = probeConfigFile(parseFile);
            if (probeError != null) {
                putLog(name + " " + probeError, LogLevel.ERROR, "reloadConfig");
                return createMsg().setParam(RESULT, false).setParam("error", probeError);
            }
            preReConfig();
            if (moduleFactory != null) {
                HashMap<String, String> cparams = moduleFactory.getModuleParam(name, (HashMap<String, String>) null);
                HashMap<String, String> merged = params == null ? new HashMap<>() : new HashMap<>(params);
                merged.putAll(cparams);
                params = merged;
            }
            configure();
            if (parseFile != null && configFile == null) {
                configFile = parseFile;
                putLog(name + " 配置加载失败: " + parseFile, LogLevel.ERROR);
                return createMsg().setParam(RESULT, false)
                        .setParam("error", "配置加载失败: " + parseFile);
            }
            reapplyRuntimeMsgTables();
            reload();
            reConfig();
            putLog(name + " 重新加载配置", LogLevel.DEBUG, "reloadConfig");
            return createMsg().setParam(RESULT, true);
        } catch (Throwable t) {
            if (configFile == null) configFile = oldConfigFile;
            putLog(name + " 重新加载配置失败: " + t, LogLevel.ERROR, "reloadConfig");
            return createMsg().setParam(RESULT, false).setParam("error", t.toString());
        }
    }

    protected void preReConfig() {
    }

    protected void reConfig() {
    }

    protected void reload() {
        if (moduleFactory != null && params != null && params.get("reload") != null && (params.get("reload")).equals("true"))
            putMsg(moduleFactory, createMsg().setAction("reloadModule").setParam("moduleName", name));
    }

    protected TLMsg setParam(Object fromWho, TLMsg msg) {
        // 写时复制：在副本上合并后整体替换引用，避免运行期写与并发读线程共享同一个 HashMap
        HashMap<String, String> updated = params == null ? new HashMap<>() : new HashMap<>(params);
        HashMap<String, Object> args = msg.getArgs();
        if (args != null) {
            for (String key : args.keySet()) {
                // 参数表是 HashMap<String,String>：非 String（Integer/Boolean 等代码侧传值）
                // 统一转字符串，不能直接强转 (String) 抛 CCE
                Object value = args.get(key);
                updated.put(key, value == null ? null : String.valueOf(value));
            }
        }
        params = updated;
        setModuleParams();
        setSystemParams();
        return createMsg().setParam(RESULT,true);
    }

    private TLMsg getModuleByModule(Object fromWho, TLMsg msg) {
        String moduleName = msg.getStringParam(FACTORY_P_MODULENAME, null);
        if (moduleName == null || moduleName.isEmpty()) {
            putLog(name + " getModuleByModule 缺少 moduleName 参数", LogLevel.WARN, "getModuleByModule");
            return createMsg().setParam(RESULT, false).setParam("error", "moduleName required");
        }
        Object module = getModule(moduleName);
        return createMsg().setParam(FACTORY_R_MODULEINSTANCE, module).setParam(FACTORY_P_MODULENAME, moduleName);
    }

    /**
     * 读取本模块配置文件的信息（只读）：路径/大小/修改时间/SHA-256/原文。
     * 走 runAction 框架动作层，所有模块天然支持，不依赖子类 checkMsgAction 转发。
     * 内容超过 256 KiB 时截断展示；SHA-256/大小按完整文件计算。
     */
    protected TLMsg getConfigFileInfo(Object fromWho, TLMsg msg) {
        String file = configFile;
        if (file == null || file.isEmpty())
            return createMsg().setParam(RESULT, false).setParam(ERRORSTR, "模块未加载配置文件");
        try {
            // 先规范化：工厂解析出的 Windows 路径可能带前导 "/"（/D:/...），
            // Paths.get 不接受这种形式；normalizePath 与写配置时使用的是同一套规则。
            String realFile = TLXmlConfigWriter.normalizePath(file);
            if (realFile == null || realFile.isEmpty())
                return createMsg().setParam(RESULT, false).setParam(ERRORSTR, "模块未加载配置文件");
            Path path = Paths.get(realFile);
            if (!Files.isRegularFile(path))
                return createMsg().setParam(RESULT, false)
                        .setParam(ERRORSTR, "配置文件不存在或不可读: " + realFile);
            long size = Files.size(path);
            if (size > 8L * 1024 * 1024)
                return createMsg().setParam(RESULT, false)
                        .setParam(ERRORSTR, "配置文件过大（" + size + " 字节），拒绝读取");
            long modifiedAt = Files.getLastModifiedTime(path).toMillis();
            byte[] bytes = TLXmlConfigWriter.readFileBytes(realFile);
            if (bytes == null)
                return createMsg().setParam(RESULT, false)
                        .setParam(ERRORSTR, "配置文件不存在或不可读: " + realFile);
            int cap = 256 * 1024;
            boolean truncated = bytes.length > cap;
            int len = truncated ? cap : bytes.length;
            String content = new String(bytes, 0, len, StandardCharsets.UTF_8);
            if (!content.isEmpty() && content.charAt(0) == '\uFEFF') content = content.substring(1);
            return createMsg().setParam(RESULT, true)
                    .setParam("configFile", realFile)
                    .setParam("size", size)
                    .setParam("modifiedAt", modifiedAt)
                    .setParam("sha256", sha256Hex(bytes))
                    .setParam("content", content)
                    .setParam("truncated", truncated);
        } catch (Throwable t) {
            putLog(name + " 读取配置文件失败: " + t, LogLevel.ERROR, "getConfigFileInfo");
            return createMsg().setParam(RESULT, false)
                    .setParam(ERRORSTR, "读取配置文件失败: " + t.getMessage());
        }
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(bytes);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    protected TLMsg getParam(Object fromWho, TLMsg msg) {
        Object paramNames = msg.getParam(MODULE_PARAMS);
        if (paramNames != null)
        {
            TLMsg returnMsg = createMsg();
            String getParams[];
            if (paramNames instanceof String )
                getParams = ((String) paramNames).trim().split(";");
            else if (paramNames instanceof String[])
                getParams = (String[]) paramNames;
            else
                return returnMsg;
            if (getParams.length == 0)
                return returnMsg;
            for (int i = 0; i < getParams.length; i++) {
                String key =getParams[i].trim() ;
                if (params != null && params.containsKey(key))
                    returnMsg.setParam(key, params.get(key));
            }
            return returnMsg;
        } else
            return createMsg().addMap(params);
    }

    protected TLMsg destroy(Object fromWho, TLMsg msg) {
        if (!shutdownable)
            putLog(name + " destroy: shutdownable=false，等待 setshutdown true 后继续关闭", LogLevel.WARN, "destroy");
        while (!shutdownable) {
            try { Thread.sleep(1000); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        shutdownScheduledServices();
        return createMsg().setParam("destroy", destroy);
    }

    /**
     * 模块准备关闭的信号。在 afterMsgTable 的最后调用，
     * 确保所有清理工作完成后才标记为可关闭。
     */
    public TLMsg setShutdown(Object fromWho, TLMsg msg) {
        shutdownable = "true".equals(msg.getStringParam("value", "true"));
        return createMsg();
    }

    /**
     * 热加载模块：动态创建模块，可选注入工厂、可选持久化到配置文件。
     */
    protected TLMsg hotLoadModule(Object fromWho, TLMsg msg) {
        String moduleName = msg.getStringParam(MODULENAME, null);
        String classFile = msg.getStringParam(MODULE_CLASSFILE, null);
        String sameClassAs = msg.getStringParam(MODULE_SameClassAs, null);
        String mconfigFile = msg.getStringParam(MODULE_CONFIGFILE, null);
        boolean toFactory = msg.parseBoolean(HOTLOAD_P_TOFACTORY, false);
        boolean persist = msg.parseBoolean(HOTLOAD_P_PERSIST, true);
        // 不再裸强转 HashMap<String,String>：传 Map/HashMap<String,Object> 时旧实现直接 CCE
        HashMap<String, String> moduleParams = new HashMap<>();
        Object paramsObj = msg.getParam(MODULE_PARAMS);
        if (paramsObj instanceof Map) {
            for (Object key : ((Map<?, ?>) paramsObj).keySet()) {
                if (key == null)
                    continue;
                Object value = ((Map<?, ?>) paramsObj).get(key);
                moduleParams.put(String.valueOf(key), value == null ? null : String.valueOf(value));
            }
        } else if (paramsObj != null) {
            putLog(name + " hotLoadModule: params 参数不是 Map（"
                    + paramsObj.getClass().getName() + "），已忽略", LogLevel.WARN, MODULE_HOTLOADMODULE);
        }

        if (moduleName == null || moduleName.isEmpty() || (classFile == null && sameClassAs == null)) {
            putLog("moduleName and classFile or sameClassAs required", LogLevel.ERROR, MODULE_HOTLOADMODULE);
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "moduleName and classFile or sameClassAs required");
        }

        // 1. 写入 modulesClass（声明处已初始化，CHM.put 线程安全）
        HashMap<String, String> cfg = new HashMap<>();
        if (classFile != null)
            cfg.put(MODULE_CLASSFILE, classFile);
        if (sameClassAs != null)
            cfg.put(MODULE_SameClassAs, sameClassAs);
        if (mconfigFile != null)
            cfg.put(MODULE_CONFIGFILE, mconfigFile);
        cfg.put(MODULE_SINGLETON, String.valueOf(toFactory));
        modulesClass.put(moduleName, cfg);

        // 2. 写入 modulesParams（声明处已初始化，CHM.put 线程安全）
        if (moduleParams != null && !moduleParams.isEmpty()) {
            modulesParams.put(moduleName, new HashMap<>(moduleParams));
        }

        // 3. 创建模块
        Object module;
        if (toFactory) {
            module = getModule(moduleName);
            if (module != null)
                modules.put(moduleName, module);
        } else {
            module = getMyModule(moduleName);
        }

        if (module == null) {
            putLog("create module failed " + moduleName, LogLevel.ERROR, MODULE_HOTLOADMODULE);
            // 失败返回错误消息而非 null：调用方对返回值 getParam 不会 NPE
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "create module failed: " + moduleName);
        }

        // 4. 持久化到配置文件
        if (persist && configFile != null) {
            try {
                writeModuleToConfig(moduleName, classFile, sameClassAs, mconfigFile, moduleParams);
            } catch (Exception e) {
                putLog("persist config failed " + configFile, LogLevel.ERROR, MODULE_HOTLOADMODULE);
                putLog(e, LogLevel.ERROR, MODULE_HOTLOADMODULE);
            }
        }

        putLog(moduleName + " loaded", LogLevel.INFO, MODULE_HOTLOADMODULE);
        return createMsg().setParam(RESULT, true).setParam(INSTANCE, module).setParam(MODULENAME, moduleName);
    }

    /**
     * 热卸载模块：从内存和配置文件中移除模块定义。
     */
    protected TLMsg hotUnloadModule(Object fromWho, TLMsg msg) {
        String moduleName = msg.getStringParam(MODULENAME, null);
        boolean fromFactory = msg.parseBoolean(HOTUNLOAD_P_FROMFACTORY, true);
        boolean persist = msg.parseBoolean(HOTLOAD_P_PERSIST, true);

        if (moduleName == null || moduleName.isEmpty()) {
            putLog("moduleName required", LogLevel.ERROR, MODULE_HOTUNLOADMODULE);
            return createMsg().setParam(RESULT, false).setParam("error", "moduleName required");
        }

        // 0. 先取实例并执行可等待、可失败的销毁：只删注册会让线程池/定时任务/连接继续运行
        Object instance = modules.get(moduleName);
        if (instance == null && fromFactory && moduleFactory != null && moduleFactory != this) {
            try {
                TLMsg existing = putMsg(moduleFactory, createMsg().setAction("getModuleInFactory")
                        .setParam(FACTORY_P_MODULENAME, moduleName));
                if (existing != null) instance = existing.getParam(FACTORY_R_MODULEINSTANCE);
            } catch (Exception e) {
                putLog("查询待卸载模块失败: " + moduleName + " " + e, LogLevel.WARN, MODULE_HOTUNLOADMODULE);
            }
        }
        if (instance != null && instance != this && instance instanceof IObject) {
            try {
                TLMsg destroyResult = putMsg((IObject) instance,
                        createMsg().setAction(MODULE_DESTROY).setWaitFlag(true));
                if (destroyResult != null && Boolean.FALSE.equals(destroyResult.getParam("destroy"))) {
                    putLog("模块拒绝销毁，取消卸载: " + moduleName, LogLevel.ERROR, MODULE_HOTUNLOADMODULE);
                    return createMsg().setParam(MODULENAME, moduleName).setParam(RESULT, false)
                            .setParam("error", "module destroy refused");
                }
            } catch (Throwable t) {
                putLog("模块销毁失败，保留注册信息: " + moduleName + " " + t,
                        LogLevel.ERROR, MODULE_HOTUNLOADMODULE);
                return createMsg().setParam(MODULENAME, moduleName).setParam(RESULT, false)
                        .setParam("error", "module destroy failed: " + t);
            }
        }

        // 1. 从本地 modules 移除
        modules.remove(moduleName);

        // 2. 从 modulesClass 移除
        if (modulesClass != null)
            modulesClass.remove(moduleName);

        // 3. 从 modulesParams 移除
        if (modulesParams != null)
            modulesParams.remove(moduleName);

        // 4. 从工厂移除
        if (fromFactory && moduleFactory != null) {
            putMsg(moduleFactory, createMsg().setAction(FACTORY_REMOVEFROMFACTORY)
                    .setParam(FACTORY_P_MODULENAME, moduleName));
        }

        // 5. 从配置文件删除
        if (persist && configFile != null) {
            try {
                removeModuleFromConfig(moduleName);
            } catch (Exception e) {
                putLog("remove from config failed " + configFile, LogLevel.ERROR, MODULE_HOTUNLOADMODULE);
                putLog(e, LogLevel.ERROR, MODULE_HOTUNLOADMODULE);
            }
        }

        putLog(moduleName + " unloaded", LogLevel.INFO, MODULE_HOTUNLOADMODULE);
        return createMsg().setParam(MODULENAME, moduleName).setParam(RESULT, true);
    }

    /**
     * 从 XML 配置文件中删除指定模块的 &lt;module&gt; 条目（DOM 操作）。
     */
    private void removeModuleFromConfig(String moduleName) throws IOException {
        try {
            TLXmlConfigWriter.removeElement(configFile, "modules", "module", moduleName);
        } catch (Exception e) {
            throw new IOException("remove from <modules> failed: " + moduleName, e);
        }
        try {
            TLXmlConfigWriter.removeElement(configFile, "modulesParams", "module", moduleName);
        } catch (Exception e) {
            throw new IOException("remove from <modulesParams> failed: " + moduleName, e);
        }
    }

    /**
     * 将模块配置写入 XML 配置文件（DOM 操作，替换已有同名条目）。
     */
    private void writeModuleToConfig(String moduleName, String classFile, String sameClassAs,
                                      String mconfigFile, HashMap<String, String> moduleParams) throws IOException {
        // <modules> 区段
        Map<String, String> moduleAttrs = new LinkedHashMap<>();
        if (classFile != null)   moduleAttrs.put("classfile", classFile);
        if (sameClassAs != null) moduleAttrs.put("sameClassAs", sameClassAs);
        if (mconfigFile != null) moduleAttrs.put("configfile", mconfigFile);

        try {
            TLXmlConfigWriter.addOrReplaceElement(configFile, "modules", "module", moduleName, moduleAttrs);
        } catch (Exception e) {
            throw new IOException("write to <modules> failed: " + moduleName, e);
        }

        // <modulesParams> 区段（仅有参数时写入）
        if (moduleParams != null && !moduleParams.isEmpty()) {
            Map<String, String> paramsAttrs = new LinkedHashMap<>(moduleParams);
            try {
                TLXmlConfigWriter.addOrReplaceElement(configFile, "modulesParams", "module", moduleName, paramsAttrs);
            } catch (Exception e) {
                throw new IOException("write to <modulesParams> failed: " + moduleName, e);
            }
        }
    }

    protected TLMsg msgTransfer(Object fromWho, TLMsg msg) {
        Object domsg = msg == null ? null : msg.getParam("domsg");
        if (!(domsg instanceof TLMsg)) {
            putLog("msgTransfer 缺少 domsg 参数", LogLevel.WARN, "msgTransfer");
            return null;
        }
        TLMsg transMsg = (TLMsg) domsg;
        String destination = transMsg.getDestination();
        if (destination == null || destination.isEmpty()) {
            putLog("msgTransfer 原消息缺少 destination", LogLevel.WARN, "msgTransfer");
            return null;
        }
        putLog("trans msg:"+destination, LogLevel.TRACE, "msgTransfer");
        return putMsg(destination, transMsg);//消息目的非本类则直接转走
    }

    protected abstract TLMsg checkMsgAction(Object fromWho, TLMsg msg);

    protected TLMsg checkMsgId(String msgId, Object fromWho, TLMsg msg) {
        if (msgTable == null || msgTable.isEmpty())
            return null;
        HashMap<String, Object> entry = msgTable.get(msgId);
        if (entry == null)
            return null;
        ArrayList<TLMsg> msgList = (ArrayList<TLMsg>) entry.get("msglist");
        if (msgList == null || msgList.isEmpty())
            return null;
        // 代码注入的 entry 可能把 mode 写成非 String（如 Integer），不能裸强转
        Object modeObj = entry.getOrDefault("mode", "sequential");
        String mode = modeObj == null ? "sequential" : String.valueOf(modeObj);
        putLog("run msgid:"+msgId+" mode:"+mode, LogLevel.TRACE, "checkMsgId");
        if ("parallel".equals(mode)) {
            int waitTime = 0; // 0 = 一直等待，配置了 waitTime 才设超时
            if (entry.containsKey("waitTime")) {
                // XML 解析是 String，代码注入的整表条目可能是 Integer——只按 String
                // 强转会在运行期抛 ClassCastException
                Object waitObj = entry.get("waitTime");
                if (waitObj instanceof Number)
                    waitTime = ((Number) waitObj).intValue();
                else if (waitObj != null) {
                    try { waitTime = Integer.parseInt(waitObj.toString().trim()); }
                    catch (NumberFormatException ignored) {}
                }
            }
            return doMsgListParallel(msgList, msg, waitTime);
        }
        return doMsgList(msgList, msg, null);
    }

    private TLMsg copyMsgFromMsgTable(TLMsg msg, TLMsg fromMsg) {
        String[] paramsKey = resolveParamsFromMsg(fromMsg);
        msg.copyParams(paramsKey,fromMsg);
        msg.setAction(fromMsg.getAction());
        msg.setMsgId(fromMsg.getMsgId());
        // nextMsg 是会被执行改写的链，不能直接引用模板链头
        TLMsg fromNext = fromMsg.getNextMsg();
        msg.setNextMsg(fromNext == null ? null : new TLMsg().copyFromWithChain(fromNext));
        msg.setDestination(fromMsg.getDestination());
        msg.setWaitFlag(fromMsg.getWaitFlag());
        msg.setSource(name) ;
        msg.addSystemArgs(fromMsg.getSystemArgs());
        return msg ;
    }

    protected void addInitMsg(TLMsg msg) {
        if (msg == null)
            return;
        Object initMsg = msg.getParam("msg");
        if (!(initMsg instanceof TLMsg)) {
            putLog(name + " addInitMsg 缺少 msg 参数或类型不是 TLMsg", LogLevel.WARN, "addInitMsg");
            return;
        }
        if (initialized)
            putLog(name + " 已启动，运行期新增的 initMsg 不会被执行（仅 start 前生效）",
                    LogLevel.WARN, "addInitMsg");
        ArrayList<TLMsg> table = ensureInitMsgTable();
        synchronized (table) {
            table.add((TLMsg) initMsg);
        }
        runtimeInitMsgs.add((TLMsg) initMsg);
    }

    /**
     * addMsgTable 消息动作：动态增加 msgTable 路由。
     * - 带 msgTable 参数：按条目合并（旧实现整表替换，会丢弃已配置路由；动作名即 add），
     *   接受任意 Map 实现（旧实现强转 ConcurrentHashMap，传 HashMap 必 CCE）；
     * - 带 msgId + msg：在表级锁内原子追加（旧实现 check-then-act 且列表非线程安全）。
     */
    @SuppressWarnings("unchecked")
    private TLMsg addMsgTableFromMsg(Object fromWho, TLMsg msg) {
        ConcurrentHashMap<String, HashMap<String, Object>> table = ensureMsgTable();
        Object tableObj = msg.getParam("msgTable");
        if (tableObj != null) {
            if (!(tableObj instanceof Map)) {
                putLog(name + " addMsgTable: msgTable 参数不是 Map: " + tableObj.getClass().getName(),
                        LogLevel.ERROR, "addMsgTable");
                return createMsg().setParam(RESULT, false).setParam("error", "msgTable must be a Map");
            }
            Map<?, ?> incoming = (Map<?, ?>) tableObj;
            int merged = 0;
            synchronized (table) {
                for (Map.Entry<?, ?> e : incoming.entrySet()) {
                    if (!(e.getKey() instanceof String) || !(e.getValue() instanceof Map))
                        continue;
                    HashMap<String, Object> entry = new HashMap<>();
                    for (Map.Entry<?, ?> inner : ((Map<?, ?>) e.getValue()).entrySet()) {
                        if (inner.getKey() != null)
                            entry.put(String.valueOf(inner.getKey()), inner.getValue());
                    }
                    String msgId = (String) e.getKey();
                    table.put(msgId, entry);
                    runtimeMsgTableOps.add(new RuntimeMsgTableOp(msgId, copyMsgTableEntry(entry), null));
                    merged++;
                }
            }
            return createMsg().setParam(RESULT, true).setParam("mergedCount", merged);
        }
        String msgId = msg.getStringParam("msgId", null);
        Object m = msg.getParam("msg");
        if (msgId == null || msgId.isEmpty() || !(m instanceof TLMsg || m instanceof ArrayList)) {
            putLog(name + " addMsgTable: 需要 msgId + msg(TLMsg/ArrayList)", LogLevel.WARN, "addMsgTable");
            return createMsg().setParam(RESULT, false).setParam("error", "msgId and msg required");
        }
        List<TLMsg> adding = new ArrayList<>();
        if (m instanceof TLMsg) {
            adding.add((TLMsg) m);
        } else {
            ArrayList<?> rawList = (ArrayList<?>) m;
            for (int i = 0; i < rawList.size(); i++) {
                Object item = rawList.get(i);
                if (item instanceof TLMsg)
                    adding.add((TLMsg) item);
                else
                    putLog(name + " addMsgTable: msg 列表第 " + i + " 项不是 TLMsg，已跳过",
                            LogLevel.WARN, "addMsgTable");
            }
        }
        synchronized (table) {
            HashMap<String, Object> oldEntry = table.get(msgId);
            HashMap<String, Object> newEntry = oldEntry == null ? new HashMap<>() : new HashMap<>(oldEntry);
            ArrayList<TLMsg> msglist;
            if (oldEntry != null && oldEntry.get("msglist") instanceof ArrayList)
                msglist = new ArrayList<>((List<TLMsg>) oldEntry.get("msglist"));
            else
                msglist = new ArrayList<>();
            synchronized (msglist) {
                for (TLMsg addingMsg : adding)
                    msglist.add(addingMsg);
            }
            newEntry.put("msglist", msglist);
            // CHM.put 原子发布完整 entry（entry 发布后不再原地修改）
            table.put(msgId, newEntry);
        }
        for (TLMsg added : adding)
            runtimeMsgTableOps.add(new RuntimeMsgTableOp(msgId, null, added));
        return createMsg().setParam(RESULT, true);
    }

    protected void addMsgTable(Map<String, ArrayList<TLMsg>> tableVar, String tag, TLMsg msg) {
        String key =msg.getStringParam(tag,null);
        if (key == null || key.isEmpty())
            return;
        if(msg.isNull("msg")) return;
        if (msg.getParam("msg") instanceof TLMsg) {
            // position 有两种来源：XML 属性（String）与代码 setParam（Integer），都要认
            int position = -1;
            Object posObj = msg.getParam("position");
            if (posObj instanceof Number)
                position = ((Number) posObj).intValue();
            else if (posObj != null) {
                try { position = Integer.parseInt(posObj.toString().trim()); }
                catch (NumberFormatException ignored) {}
            }
            addMsg(tableVar, key, (TLMsg) msg.getParam("msg"), position);
        } else if (msg.getParam("msg") instanceof ArrayList) {
            ArrayList<?> msgs = (ArrayList<?>) msg.getParam("msg");
            for (int i = 0; i < msgs.size(); i++) {
                Object item = msgs.get(i);
                if (!(item instanceof TLMsg)) {
                    putLog(name + " addMsgTable: msg 列表第 " + i + " 项不是 TLMsg，已跳过",
                            LogLevel.WARN, "addMsgTable");
                    continue;
                }
                addMsg(tableVar, key, (TLMsg) item, -1);
            }
        } else {
            putLog(name + " addMsgTable: msg 参数不是 TLMsg/ArrayList，已忽略", LogLevel.WARN, "addMsgTable");
        }
    }

    protected void addMsg(Map<String, ArrayList<TLMsg>> tableVar, String key, TLMsg msg, int position) {
        if (msg == null)
            return;
        if (tableVar == null) {
            putLog(name + " addMsg: 目标消息表为 null，忽略", LogLevel.WARN, "addMsg");
            return;
        }
        addMsgRaw(tableVar, key, msg, position);
        // 仅记录运行期经消息动作加到 before/after 表的条目，供 reloadConfig 重新解析配置后回放
        if (tableVar == beforeMsgTable)
            runtimeBeforeMsgAdds.add(new RuntimeMsgAdd(key, msg, position));
        else if (tableVar == afterMsgTable)
            runtimeAfterMsgAdds.add(new RuntimeMsgAdd(key, msg, position));
    }

    private void addMsgRaw(Map<String, ArrayList<TLMsg>> tableVar, String key, TLMsg msg, int position) {
        // 表级锁（与 splitActionsArray 同锁）：get-or-create 原子，并发 add 不会各自建表互相覆盖；
        // 列表写入在列表锁内，与 doMsgList 的遍历快照互斥
        synchronized (tableVar) {
            ArrayList<TLMsg> msgList = tableVar.get(key);
            if (msgList == null) {
                msgList = new ArrayList<TLMsg>();
                tableVar.put(key, msgList);
            }
            synchronized (msgList) {
                // position 对"表已存在"同样生效（TLMsgLog.startLogOnRun 用 position=0 把日志监听
                // 插到最前）；旧实现只在首次建表时看 position，后续 addBeforeMsg/addAfterMsg 全部退化成追加。
                // 越界（如 position=3 而表为空）退化为追加，避免 IndexOutOfBoundsException。
                if (position < 0 || position >= msgList.size())
                    msgList.add(msg);
                else
                    msgList.add(position, msg);
            }
        }
    }

    private ConcurrentHashMap<String, HashMap<String, Object>> ensureMsgTable() {
        ConcurrentHashMap<String, HashMap<String, Object>> table = msgTable;
        if (table == null) {
            synchronized (this) {
                table = msgTable;
                if (table == null) {
                    table = new ConcurrentHashMap<>();
                    msgTable = table;
                }
            }
        }
        return table;
    }

    private ConcurrentHashMap<String, ArrayList<TLMsg>> ensureBeforeMsgTable() {
        ConcurrentHashMap<String, ArrayList<TLMsg>> table = beforeMsgTable;
        if (table == null) {
            synchronized (this) {
                table = beforeMsgTable;
                if (table == null) {
                    table = new ConcurrentHashMap<>();
                    beforeMsgTable = table;
                }
            }
        }
        return table;
    }

    private ConcurrentHashMap<String, ArrayList<TLMsg>> ensureAfterMsgTable() {
        ConcurrentHashMap<String, ArrayList<TLMsg>> table = afterMsgTable;
        if (table == null) {
            synchronized (this) {
                table = afterMsgTable;
                if (table == null) {
                    table = new ConcurrentHashMap<>();
                    afterMsgTable = table;
                }
            }
        }
        return table;
    }

    private ArrayList<TLMsg> ensureInitMsgTable() {
        ArrayList<TLMsg> table = initMsgTable;
        if (table == null) {
            synchronized (this) {
                table = initMsgTable;
                if (table == null) {
                    table = new ArrayList<>();
                    initMsgTable = table;
                }
            }
        }
        return table;
    }

    /** 记录运行期动态 msgTable 条目的快照（回放用）：外层 entry 与 msglist 复制，模板链复制防外部后续改写 */
    private static HashMap<String, Object> copyMsgTableEntry(HashMap<String, Object> entry) {
        if (entry == null)
            return null;
        HashMap<String, Object> copy = new HashMap<>(entry);
        Object listObj = copy.get("msglist");
        if (listObj instanceof List) {
            ArrayList<TLMsg> newList = new ArrayList<>();
            for (Object item : (List<?>) listObj) {
                if (item instanceof TLMsg)
                    newList.add(new TLMsg().copyFromWithChain((TLMsg) item));
            }
            copy.put("msglist", newList);
        }
        return copy;
    }

    /**
     * reloadConfig 重新解析配置表后回放运行期动态追加的条目：配置派生内容按新文件刷新，
     * 运行期经 addBeforeMsg/addAfterMsg/addMsgTable/addInitMsg 添加的内容保留（旧实现静默清空）。
     */
    @SuppressWarnings("unchecked")
    private void reapplyRuntimeMsgTables() {
        if (runtimeMsgTableOps.isEmpty() && runtimeBeforeMsgAdds.isEmpty()
                && runtimeAfterMsgAdds.isEmpty() && runtimeInitMsgs.isEmpty())
            return;
        if (!runtimeMsgTableOps.isEmpty()) {
            ConcurrentHashMap<String, HashMap<String, Object>> table = ensureMsgTable();
            synchronized (table) {
                for (RuntimeMsgTableOp op : runtimeMsgTableOps) {
                    if (op.entry != null) {
                        table.put(op.msgId, copyMsgTableEntry(op.entry));
                    } else if (op.appendMsg != null) {
                        HashMap<String, Object> oldEntry = table.get(op.msgId);
                        HashMap<String, Object> newEntry = oldEntry == null ? new HashMap<>() : new HashMap<>(oldEntry);
                        ArrayList<TLMsg> msglist;
                        if (oldEntry != null && oldEntry.get("msglist") instanceof List)
                            msglist = new ArrayList<>((List<TLMsg>) oldEntry.get("msglist"));
                        else
                            msglist = new ArrayList<>();
                        msglist.add(op.appendMsg);
                        newEntry.put("msglist", msglist);
                        table.put(op.msgId, newEntry);
                    }
                }
            }
        }
        reapplyRuntimeAdds(runtimeBeforeMsgAdds, ensureBeforeMsgTable());
        reapplyRuntimeAdds(runtimeAfterMsgAdds, ensureAfterMsgTable());
        if (!runtimeInitMsgs.isEmpty()) {
            ArrayList<TLMsg> init = ensureInitMsgTable();
            synchronized (init) {
                init.addAll(runtimeInitMsgs);
            }
        }
        putLog(name + " 重载后回放运行期动态消息表条目: msgTableOps=" + runtimeMsgTableOps.size()
                + ", before=" + runtimeBeforeMsgAdds.size()
                + ", after=" + runtimeAfterMsgAdds.size()
                + ", init=" + runtimeInitMsgs.size(), LogLevel.DEBUG, "reloadConfig");
    }

    private void reapplyRuntimeAdds(List<RuntimeMsgAdd> adds, ConcurrentHashMap<String, ArrayList<TLMsg>> table) {
        for (RuntimeMsgAdd add : adds)
            addMsgRaw(table, add.key, add.msg, add.position);
    }

    private void  addModuleClass(Object fromWho, TLMsg msg) {
        HashMap<?, ?> addModulesClass = msg.getArgs();
        if (addModulesClass == null || addModulesClass.isEmpty())
            return;
        // 逐项校验并归一化为 HashMap<String,String>：raw putAll 允许外部塞入非 Map/非 String 值，
        // 后续 getModule 取出模块配置时直接 CCE
        for (Map.Entry<?, ?> e : addModulesClass.entrySet()) {
            if (!(e.getKey() instanceof String))
                continue;
            String moduleName = (String) e.getKey();
            if (moduleName.isEmpty())
                continue;
            Object value = e.getValue();
            if (!(value instanceof Map)) {
                putLog(name + " addModuleClass: " + moduleName + " 的配置不是 Map（"
                        + (value == null ? "null" : value.getClass().getName()) + "），已忽略",
                        LogLevel.WARN, "addModuleClass");
                continue;
            }
            HashMap<String, String> cfg = new HashMap<>();
            for (Map.Entry<?, ?> pe : ((Map<?, ?>) value).entrySet()) {
                if (pe.getKey() == null)
                    continue;
                Object pv = pe.getValue();
                cfg.put(String.valueOf(pe.getKey()), pv == null ? null : String.valueOf(pv));
            }
            modulesClass.put(moduleName, cfg);
        }
    }
    private TLMsg addModule(Object fromWho, TLMsg msg) {
        String moduleName = msg.getStringParam(MODULENAME, null);
        Object module = msg.getParam(INSTANCE );
        // modules 是 ConcurrentHashMap：key 为 null 的 containsKey、value 为 null 的 put 都会 NPE
        if (moduleName == null || moduleName.isEmpty() || module == null) {
            putLog(name + " addModule 缺少参数: moduleName=" + moduleName + ", instance=" + module,
                    LogLevel.WARN, "addModule");
            return createMsg().setParam(RESULT, false).setParam("error", "moduleName/instance required");
        }
        if (!modules.containsKey(moduleName)) {
            modules.put(moduleName, module);
            putLog(name + "增加模块:" + moduleName, LogLevel.DEBUG);
            return createMsg().setParam(RESULT ,true);
        }
        return createMsg().setParam(RESULT ,false);
    }

    protected TLMsg resetModule(Object fromWho, TLMsg msg) {
        String moduleName = msg.getStringParam(MODULENAME, null);
        Object module = msg.getParam(INSTANCE );
        if (moduleName == null || moduleName.isEmpty() || module == null) {
            putLog(name + " resetModule 缺少参数: moduleName=" + moduleName + ", instance=" + module,
                    LogLevel.WARN, "resetModule");
            return createMsg().setParam(RESULT, false).setParam("error", "moduleName/instance required");
        }
        if (modules.containsKey(moduleName)) {
            modules.put(moduleName, module);
            putLog(name + "重新设置模块:" + moduleName, LogLevel.DEBUG);
            return createMsg().setParam(RESULT ,true);
        }
        return createMsg().setParam(RESULT ,false);
    }

    public TLMsg putMsg( TLMsg msg)
    {
        if (msg == null)
            return null;
        String   destination =msg.getDestination();
        if(destination !=null)
           return putMsg(destination,msg);
        Object toWhoObj = msg.getAndRemoveSystemParam(MSG_P_TOWHO);
        if (toWhoObj != null) {
            if (toWhoObj instanceof IObject)
                return putMsg((IObject) toWhoObj, msg);
            putLog(name + " putMsg: MSG_P_TOWHO 参数不是 IObject（" + toWhoObj.getClass().getName()
                    + "），拒绝路由", LogLevel.ERROR, "putMsg");
            return createMsg().setParam(RESULT, false).setParam("error", "toWho must be IObject");
        }
        return putMsg(this,msg);
    }

    public TLMsg runMsgChain (TLMsg ... msgs )
    {
        TLMsg msg0 =TLMsgUtils.makeMsgChain( msgs);
        return putMsg(msg0);
    }

    public TLMsg putMsg(String moduleName, TLMsg msg) {
        if (moduleName == null || moduleName.isEmpty()) {
            // 空模块名此前一路送进 CHM.get(null) 抛 NPE，再绕异常处理链甚至关停应用；这里干净报错
            putLog(name + " putMsg 目标模块名为空", LogLevel.WARN, "putMsg");
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "moduleName is empty")
                    .setParam(IGNOREMODULEISNULL, false);
        }
        if (msg == null)
            return null;
        IObject module ;
        if(TLDataUtils.parseBoolean(msg.getSystemParam(IFLOADMODULE),true))
            module = (IObject) getModule(moduleName);
        else
        {
            msg.removeSystemParam(IFLOADMODULE) ;
            module = (IObject) getExistintModule(moduleName);
        }
        if (module != null)
        {
            msg.setNowObject(moduleName);
            return putMsg(module, msg);
        }
        else {
            // 无工厂（单元测试 / 独立使用）：没有可关停的应用，且 putLog 自身也要经工厂，
            // 直接走到默认分支会 NPE/递归。按"模块缺失"返回忽略标记。
            if (moduleFactory == null) {
                System.err.println("module is not exist and no factory available: " + moduleName);
                return createMsg().setParam(IGNOREMODULEISNULL,false);
            }
            putLog("module is not exist " + moduleName, LogLevel.ERROR);
            if(TLDataUtils.parseBoolean(msg.getSystemParam(IGNOREMODULEISNULL),false))
                return createMsg().setParam(IGNOREMODULEISNULL,false);
            moduleFactory.shutdown(-1);
            return null ;
        }
    }

    public TLMsg putMsg(String msgStr ,Map<String,Object>param){
        if (msgStr == null || msgStr.trim().isEmpty()) {
            // strToMsg 对空串返回空消息：坏输入不能静默按空消息继续发送
            putLog("msgStr is error : " + msgStr, LogLevel.ERROR);
            return null;
        }
        TLMsg msg =TLMsgUtils.strToMsg(msgStr);
        if(msg ==null)
        {
            putLog("msgStr is error : "+msgStr,LogLevel.ERROR );
            return null;
        }
        if(param !=null)
            msg.addMap(param);
        return putMsg(msg);
    }

    public TLMsg putMsg(String msgStr ,Map<String,Object>param,Map<String,Object>sysParam){
        if (msgStr == null || msgStr.trim().isEmpty()) {
            putLog("msgStr is error : " + msgStr, LogLevel.ERROR);
            return null;
        }
        TLMsg msg =TLMsgUtils.strToMsg(msgStr);
        if(msg ==null)
        {
            putLog("msgStr is error : "+msgStr,LogLevel.ERROR );
            return null;
        }
        if(param !=null)
            msg.addMap(param);
        if(sysParam!=null)
            msg.addSystemArgs(sysParam) ;
        return putMsg(msg);
    }
    /**
     *
     * @param moduleName
     * @param msg
     * @param waitTime  -1 不等候 0 永远等候  大于0则等候 waitTime时间 ，单位为毫秒
     * @return
     */
    public TLMsg putMsgInThreadAndWait(String moduleName, TLMsg msg,int waitTime) {
            if(waitTime <0)
                return putMsgWithTempNoWait(moduleName, msg);
            else
            {
                return putMsgWithTempWait(moduleName, msg, waitTime);
            }
    }

    /** 不等候发送：临时 waitFlag=false 并移除 TASKWAITTIME（避免落入等待路径），返回后恢复调用方 msg 原状态。
     *  返回值为异步任务包装消息（THREADPOOL_TASK）或提交失败标记，与 waitTime -1 的"不等候"契约一致。 */
    private TLMsg putMsgWithTempNoWait(String moduleName, TLMsg msg) {
        if (msg == null)
            return null;
        Boolean oldWait = msg.getWaitFlag();
        boolean hadWaitTime = !msg.systemParamIsNull(TASKWAITTIME);
        Object oldWaitTime = msg.getSystemParam(TASKWAITTIME);
        msg.setWaitFlag(false);
        if (hadWaitTime)
            msg.removeSystemParam(TASKWAITTIME);
        try {
            return putMsg(moduleName, msg);
        } finally {
            msg.setWaitFlag(oldWait);
            if (hadWaitTime)
                msg.setSystemParam(TASKWAITTIME, oldWaitTime);
        }
    }

    /** 临时设置 waitFlag=false + TASKWAITTIME 后发送，返回后恢复调用方消息原状态，
     *  避免复用同一消息时第二次起静默走等待路径 */
    private TLMsg putMsgWithTempWait(String moduleName, TLMsg msg, int waitTime) {
        if (msg == null)
            return null;
        Boolean oldWait = msg.getWaitFlag();
        boolean hadWaitTime = !msg.systemParamIsNull(TASKWAITTIME);
        Object oldWaitTime = msg.getSystemParam(TASKWAITTIME);
        msg.setWaitFlag(false);
        msg.setSystemParam(TASKWAITTIME, waitTime);
        try {
            return putMsg(moduleName, msg);
        } finally {
            msg.setWaitFlag(oldWait);
            if (hadWaitTime)
                msg.setSystemParam(TASKWAITTIME, oldWaitTime);
            else
                msg.removeSystemParam(TASKWAITTIME);
        }
    }

    private TLMsg putMsgWithTempWait(IObject module, TLMsg msg, int waitTime) {
        if (msg == null || module == null)
            return null;
        Boolean oldWait = msg.getWaitFlag();
        boolean hadWaitTime = !msg.systemParamIsNull(TASKWAITTIME);
        Object oldWaitTime = msg.getSystemParam(TASKWAITTIME);
        msg.setWaitFlag(false);
        msg.setSystemParam(TASKWAITTIME, waitTime);
        try {
            return putMsg(module, msg);
        } finally {
            msg.setWaitFlag(oldWait);
            if (hadWaitTime)
                msg.setSystemParam(TASKWAITTIME, oldWaitTime);
            else
                msg.removeSystemParam(TASKWAITTIME);
        }
    }

    public TLMsg putMsgInThreadAndWaitReturn(String moduleName, TLMsg msg) {
        IObject module = (IObject) getModule(moduleName);
         return  putMsgInThreadAndWaitReturn(module,msg) ;
    }

    public TLMsg putMsgInThreadAndWaitReturn(IObject module, TLMsg msg) {
           return putMsgWithTempWait(module, msg, 0);
    }

    /**
     * 并发发送多条消息并等待结果。RESULT 为按入参顺序对应的结果列表，
     * 超时/提交失败项为 null（需要过滤 null 时用 3 参版本）。
     */
    public   TLMsg putMsgGroupByThread(List<TLMsg> msgList, int waitTime){
        int msgNumber =msgList.size() ;
        ArrayList<ThreadTask> threadTaskList = new ArrayList<>(msgNumber) ;
        ArrayList<TLMsg> resultMsgList =new ArrayList<>(msgNumber) ;
        CountDownLatch latch = new CountDownLatch(msgNumber);
        for(int j=0 ; j < msgList.size() ; j++)
        {
            TLMsg msg = msgList.get(j);
            TLMsg returnMsg = null;
            if (msg != null) {
                // 与 doMsgListParallel 同口径：触发消息的等待/join 语义不能带进并发批，
                // 否则每条 putMsg 都在发送循环里各自阻塞等待，整批退化为串行
                Boolean oldWait = msg.getWaitFlag();
                boolean hadWaitTime = !msg.systemParamIsNull(TASKWAITTIME);
                Object oldWaitTime = msg.getSystemParam(TASKWAITTIME);
                boolean hadJoin = !msg.systemParamIsNull(IFTASKJOIN);
                Object oldJoin = msg.getSystemParam(IFTASKJOIN);
                try {
                    msg.setWaitFlag(false);
                    msg.removeSystemParam(TASKWAITTIME);
                    msg.removeSystemParam(IFTASKJOIN);
                    returnMsg = putMsg(msg);
                } catch (Exception e) {
                    // 单条提交异常不再中断整批：记为未完成项，已提交的任务照常等待/回收
                    putLog(e, LogLevel.ERROR, "putMsgGroupByThread");
                    returnMsg = null;
                } finally {
                    msg.setWaitFlag(oldWait);
                    if (hadWaitTime)
                        msg.setSystemParam(TASKWAITTIME, oldWaitTime);
                    if (hadJoin)
                        msg.setSystemParam(IFTASKJOIN, oldJoin);
                }
            }
            // 提交失败/等待超时返回的 TASKRESULTTIMEOUT 标记消息不是真实结果：
            // 归入未完成（RESULT 项为 null），兑现 javadoc "超时/提交失败项为 null" 承诺
            if (returnMsg != null
                    && TLDataUtils.parseBoolean(returnMsg.getSystemParam(TASKRESULTTIMEOUT), false))
                returnMsg = null;
            Object taskObj = returnMsg == null ? null : returnMsg.getParam(THREADPOOL_TASK);
            if(taskObj instanceof ThreadTask)
            {
                ThreadTask threadTask = (ThreadTask) taskObj;
                threadTask.setDoneSignal(latch);
                threadTaskList.add(j,threadTask);
                resultMsgList.add(j,null);       // 由 task 结束后回填
            }
            else {
                // 同步路径（IFTASKJOIN 等）putMsg 已经拿到真实结果：保留结果并视为完成。
                // 旧实现把结果丢成 null 并归入 UNCOMPLETEDMSGLIST。
                threadTaskList.add(j,null);
                resultMsgList.add(j,returnMsg);
                latch.countDown();
            }
        }
        try {
            if (waitTime > 0)
                latch.await(waitTime, TimeUnit.MILLISECONDS);
            else
                latch.await(); // waitTime <= 0 时一直等待
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // 分别收集完成和未完成的任务
        List<TLMsg> completedMsgList = new ArrayList<>();
        List<TLMsg> uncompletedMsgList = new ArrayList<>();
        for (int i = 0; i < msgNumber; i++) {
            ThreadTask task = threadTaskList.get(i);
            if (task != null && task.isThreadOver()) {
                resultMsgList.set(i, task.getResult());
                completedMsgList.add(msgList.get(i));
            } else if (task == null && resultMsgList.get(i) != null) {
                // 同步完成：结果已在上面的发送循环里入位
                completedMsgList.add(msgList.get(i));
            } else {
                // 未完成（超时）、提交失败（task==null 且无返回），都放入未完成列表
                // 保留原始 msg，调用方可以直接用这个列表重试
                uncompletedMsgList.add(msgList.get(i));
            }
        }
        return createMsg()
                .setParam(RESULT, resultMsgList)
                .setParam(COMPLETEDMSGLIST, completedMsgList)
                .setParam(UNCOMPLETEDMSGLIST, uncompletedMsgList);
    }

    /**
     * 异步发送单条消息并等待返回结果
     * @param msg 要发送的消息
     * @param waitTime 等待超时时间（毫秒）
     * @return 消息返回结果
     */
    public TLMsg putMsgByThread(TLMsg msg, int waitTime) {
        if (msg == null)
            return createMsg().setParam(TASKRESULTTIMEOUT, true);
        Boolean oldWait = msg.getWaitFlag();
        TLMsg returnMsg;
        try {
            msg.setWaitFlag(false);
            returnMsg = putMsg(msg);
        } finally {
            msg.setWaitFlag(oldWait);
        }
        if (returnMsg == null)
            return createMsg().setParam(TASKRESULTTIMEOUT, true);
        Object taskObj = returnMsg.getParam(THREADPOOL_TASK);
        if (!(taskObj instanceof ThreadTask)) {
            // 同步路径（IFTASKJOIN 等）putMsg 已经拿到真实结果，直接返回；
            // 旧实现丢弃它并按超时返回。
            return returnMsg;
        }
        ThreadTask threadTask = (ThreadTask) taskObj;
        CountDownLatch latch = new CountDownLatch(1);
        threadTask.setDoneSignal(latch);
        try {
            if (waitTime > 0)
                latch.await(waitTime, TimeUnit.MILLISECONDS);
            else
                latch.await(); // waitTime <= 0 时一直等待
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (threadTask.isThreadOver())
            return threadTask.getResult();
        return createMsg().setParam(TASKRESULTTIMEOUT, true);
    }

    public   ArrayList putMsgGroupByThread(List<TLMsg> msgList, int waitTime , String resultParam)
    {
        TLMsg returnMsg = putMsgGroupByThread(msgList, waitTime);   // 多表并行查询
        ArrayList resultList = new ArrayList<>();
        if (returnMsg != null)
        {
            List<TLMsg> dbResultList = (List<TLMsg>) returnMsg.getParam(RESULT, List.class);
            if (dbResultList != null)
            {
                for (TLMsg rmsg : dbResultList)
                {
                    if (rmsg == null) continue;   // 超时/提交失败项为 null
                    Object dbresult = rmsg.getParam(resultParam);
                    if(dbresult !=null)
                      resultList.add(dbresult);

                }
                return resultList ;
            }
            else
                return null ;
        }
        else
            return null ;
    }

    /**
     * 异步put
     ****/
    protected void putMsgInThreadResultFor(IObject toWho, TLMsg msg ,Object sessionData) {
        msg.setSystemParam(TASKRESESSIONDATA,sessionData);
        msg.setSystemParam(TASKRESULTFOR,this);
        if(msg.getSystemParam(TASKRESULTACTION,null) ==null)
            msg.setSystemParam(TASKRESULTACTION,"threadReturn");
        msg.setWaitFlag(false);
        putMsg(toWho,msg);
    }
    @Override
    public TLMsg putMsgNoWait(IObject toWho, TLMsg msg) {
        Object taskResultFor = msg.getSystemParam(TASKRESULTFOR);
        if (taskResultFor != null) {
            if (taskResultFor instanceof String) {
                taskResultFor = getModule((String) taskResultFor);
                msg.setSystemParam(TASKRESULTFOR, taskResultFor);
            }
        }
        if (TLDataUtils.parseBoolean(msg.getSystemParam(INTHREADPOOL),true)==false) {
            msg.removeSystemParam(INTHREADPOOL);
            return super.putMsgNoWait(toWho, msg);
        }
        msg.removeSystemParam(INTHREADPOOL);
        // 等待方用 ThreadTask.doneSignal（latch）唤醒，不再依赖完成时 interrupt 调用方线程：
        // 超时返回后任务才完成会污染调用方的中断标志（遗留 interrupt）。
        TLMsg tmsg = createMsg().setAction(THREADPOOL_EXECUTE).setParam(THREADPOOL_P_TASKMSG, msg).setParam(THREADPOOL_P_TASKMODULE, toWho);
        Object threadPool = msg.getAndRemoveSystemParam(THREADPOOLNAME);
        if (threadPool == null)
          return   putMsg(DEFAULTTHREADPOOL, tmsg);
        if(threadPool instanceof  String)
             return   putMsg((String)threadPool, tmsg);
        if(threadPool instanceof  TLBaseModule)
            return   putMsg(( TLBaseModule)threadPool, tmsg);
        else
            return   putMsg(DEFAULTTHREADPOOL, tmsg);
    }

    protected Object getResultObject(TLMsg msg) {
        Object resultFor = msg.getSystemParam(RESULTFOR);
        if (resultFor == null)
            return null;
        if (resultFor instanceof String && !((String) resultFor).isEmpty())
            return getModule((String) resultFor);
        else
            return resultFor;
    }

    public TLMsg putMsg(String moduleName, String action) {
        return putMsg(moduleName, createMsg().setAction(action));
    }
    public Object putMsgAndGetResult(String moduleName, TLMsg msg ){
            return putMsgAndGetResult( moduleName, msg ,RESULT );
    }

    public Object putMsgAndGetResult(String moduleName, TLMsg msg ,String resultName ){
        TLMsg returnMsg =putMsg(moduleName,msg);
        if (returnMsg == null)
            return null ;
        return returnMsg.getParam(resultName);
    }

    public Object putMsgAndGetResult(String moduleName, TLMsg msg ,String resultName ,Class classType){
        TLMsg returnMsg =putMsg(moduleName,msg);
        if (returnMsg == null)
            return null ;
        return returnMsg.getParam(resultName,classType);
    }

    public void putLog(String content, LogLevel logLevel) {
        putLog(content, logLevel, "default");
    }

    public void putLog(Exception e, LogLevel logLevel, String tag) {
        // 只拼堆栈行会丢掉异常类型/message（如"ClassNotFoundException: xxx"），
        // 也让嵌套异常无从追起——首行输出 toString，并按 cause 链展开
        StringBuilder sb = new StringBuilder();
        int depth = 0;
        for (Throwable t = e; t != null && depth < 10; t = t.getCause(), depth++) {
            if (depth == 0)
                sb.append(t);
            else
                sb.append("\r\nCaused by: ").append(t);
            for (StackTraceElement element : t.getStackTrace()) {
                sb.append("\r\n\t").append(element);
            }
        }
        putLog(sb.toString(), logLevel, tag);
    }

    public void putLog(TLMsg msg, LogLevel logLevel, String tag) {
        if (checkIfLog( logLevel, tag) == false)
            return;
        putContentLog(TLMsgUtils.msgToStr(msg), logLevel,  tag, true ,null, name);
    }

    public void putLog(String content, LogLevel logLevel, String tag) {
        putLog( content, logLevel,tag,true ,null,name);
    }

    public void putLog(String content, LogLevel logLevel, String tag,Boolean ifWait ,String threadPool,String module) {
        if (checkIfLog( logLevel, tag) == false)
            return;
        putContentLog( content, logLevel,  tag, ifWait ,threadPool, module);
    }

    public void putContentLog(String content, LogLevel logLevel, String tag,Boolean ifWait ,String threadPool,String module) {
        // 日志模块缺失（或工厂 init 尚未注册）时不能走 putMsg("log")：
        // 那里找不到模块会先 putLog 再 shutdown(-1)，而 putLog 又回到本方法 —— 无限递归到 StackOverflowError。
        // containsModule 只查实例表，不会触发类加载/错误日志。降级 stderr 至少保证启动可诊断。
        if (moduleFactory != null && !moduleFactory.containsModule(DEFAULTLOG)) {
            System.err.println("[" + logLevel + "][" + tag + "][" + module + "] " + content);
            return;
        }
        TLMsg msg =createMsg()
                .setParam(LOG_P_LOGMODULE, module)
                .setParam("thread",Thread.currentThread().getName())
                .setParam(LOG_P_LOGLEVEL, logLevel)
                .setParam(LOG_P_LOGTAG, tag)
                .setParam(LOG_P_LOGONTENT, content);
        boolean asyncLog = logWait == false || Boolean.FALSE.equals(ifWait) || threadPool != null;
        if (asyncLog) {
            String poolName = threadPool != null ? threadPool : DEFAULTLOGTTHREADPOOL;
            // 日志线程池尚未注册时不能走异步：putMsg(池名) 会现场 getModule 创建它，
            // 而池创建过程本身的日志又回到这里 —— 无限递归到 StackOverflowError
            // （configure 顺序修正后，工厂 own <params> 的 logWait=false 首次启动生效即触发）。
            // 降级同步写日志；factoryBoot 创建 logThreadPool 后自动恢复异步。
            if (moduleFactory != null && !moduleFactory.containsModule(poolName))
                asyncLog = false;
        }
        if (asyncLog)
        {
            msg.setAction("log");
            msg.setWaitFlag(false);
            msg.setSystemParam(INTHREADPOOL,true) ;
            if(threadPool !=null)
                msg.setSystemParam(THREADPOOLNAME,threadPool);
            else
                msg.setSystemParam(THREADPOOLNAME, DEFAULTLOGTTHREADPOOL);
        }
        else
            msg.setAction(LOG_PUTLOG);
        putMsg(DEFAULTLOG, msg);
    }

    private boolean checkIfLog( LogLevel logLevel,String tag){
        if (ifLog == false)
            return false;
        if (logLevel.compareTo(defaultLoglevel) < 0)
            return false;
        if (tag != null && !tag.isEmpty()) {
            if (nologTags != null && nologTags.contains(tag))
                return false;
            else if (logTags != null && !logTags.contains(tag))
                return false;
        }
        return  true ;
    }

    //获取单例模块。本地没有则从工厂中获取，模块名为名称 ,创建模块
    protected Object getModule(String moduleName) {
         return getModule( moduleName,moduleName,true,true,null);
    }
    //只创建模块实例，不运行。不存储在工厂和本地
    protected Object getObject(String moduleName) {
        if (moduleFactory == null)
            return null;
        TLMsg msg = createMsg().setAction(FACTORY_GETMODULE)
                .setParam(MODULE_IFONLYCREATE, true)
                .setParam(FACTORY_P_MODULENAME, moduleName)
                .setParam(FACTORY_P_NEWMODULENAME, moduleName);
        TLMsg returnMsg = putMsg(moduleFactory, msg);
        if (returnMsg == null)
            return null;
        Object module = returnMsg.getParam(FACTORY_R_MODULEINSTANCE);
        return module;
    }
    protected Object getModule(String moduleName,HashMap<String, String> paramsInMsg) {
        return getModule( moduleName,moduleName,true,true,paramsInMsg);
    }
    /**
     * 校验 cfg 中的 sameClassAs 模块或 classfile 类是否存在。
     * @param cfg 模块配置，需含 MODULE_SameClassAs 或 MODULE_CLASSFILE
     * @return null 表示校验通过，否则返回错误消息
     */
    protected TLMsg validateModuleRef(HashMap<String, String> cfg) {
        if (cfg == null)
            return createMsg().setParam(RESULT, false).setParam("error", "模块配置为空");
        if (moduleFactory == null)
            return createMsg().setParam(RESULT, false).setParam("error", "moduleFactory 不可用，无法校验模块引用");
        String sameClassAs = cfg.get(MODULE_SameClassAs);
        String classfile = cfg.get(MODULE_CLASSFILE);
        if (sameClassAs != null && !sameClassAs.isEmpty()) {
            if (moduleFactory.getModuleConfig(sameClassAs) == null)
                return createMsg().setParam(RESULT, false)
                        .setParam("error", "sameClassAs 模块未注册: " + sameClassAs);
        } else if (classfile != null && !classfile.isEmpty()) {
            if (classfile.contains(".")) {
                if (moduleFactory.myClassforName(classfile) == null)
                    return createMsg().setParam(RESULT, false)
                            .setParam("error", "类不存在: " + classfile);
            } else {
                if (moduleFactory.getModuleConfig(classfile) == null)
                    return createMsg().setParam(RESULT, false)
                            .setParam("error", "sameClassAs 模块未注册: " + classfile);
            }
        }
        return null;
    }

    /**
     * 模块引用校验（带类型检查）。先做存在性检查，再验证类是否是指定类型的子类。
     *
     * @param cfg          模块配置（含 classfile 或 sameClassAs）
     * @param expectedType 期望的父类/接口，null 表示只做存在性检查
     * @return 校验失败返回 {RESULT:false, error:"..."}，通过返回 null
     */
    protected TLMsg validateModuleRef(HashMap<String, String> cfg, Class<?> expectedType) {
        if (moduleFactory == null)
            return createMsg().setParam(RESULT, false).setParam("error", "moduleFactory 不可用，无法校验模块引用");
        TLMsg err = validateModuleRef(cfg);
        if (err != null) return err;
        if (expectedType == null) return null;

        String classfile = cfg.get(MODULE_CLASSFILE);
        String sameClassAs = cfg.get(MODULE_SameClassAs);
        Class<?> clazz = null;
        String className = null;
        // classfile 与 sameClassAs 的短名都按"工厂模块引用"解析出真实类再校验；
        // 解析不出类时 fail-closed 报错，不再静默跳过类型校验（旧实现校验形同虚设）
        String refName = null;
        if (classfile != null && !classfile.isEmpty()) {
            if (classfile.contains(".")) {
                className = classfile;
                clazz = moduleFactory.myClassforName(classfile);
            } else {
                refName = classfile;
            }
        } else if (sameClassAs != null && !sameClassAs.isEmpty()) {
            refName = sameClassAs;
        }
        if (clazz == null && refName != null) {
            HashMap<String, String> refCfg = moduleFactory.getModuleConfig(refName);
            if (refCfg != null) {
                String refClassfile = refCfg.get(MODULE_CLASSFILE);
                if (refClassfile != null && !refClassfile.isEmpty()) {
                    className = refClassfile;
                    clazz = moduleFactory.myClassforName(refClassfile);
                }
            }
        }
        if (clazz == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "无法解析模块类，不能校验是否为 " + expectedType.getSimpleName() + " 类型");
        }
        if (!expectedType.isAssignableFrom(clazz)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "类 " + className + " 不是 " + expectedType.getSimpleName() + " 类型");
        }
        return null;
    }

    //创建非单例模块 ,不工厂注册
    protected Object getMyModule(String moduleName) {
        return getModule( moduleName,moduleName,false,true,null);
    }

    protected Object getMyModule(String moduleName ,HashMap<String, String> paramsInMsg) {
        return getModule( moduleName,moduleName,false,true,paramsInMsg);
    }
    //从工厂获取模块，创建模块,
    protected Object getModuleFromFactory(String moduleName) {
        return getModule( moduleName,moduleName,true,false,null);
    }
    //创建模块，不工厂注册,不保存在当地
    protected Object getNewModule( String moduleName) {
        return getModule( moduleName,moduleName,false,false,null);
    }

    protected Object getNewModule( String moduleName,HashMap<String, String> paramsInMsg) {
        return getModule( moduleName,moduleName,false,false,paramsInMsg);
    }
    //创建新模块，不工厂注册,不保存在当地
    protected Object getNewModule(String newModuleName, String moduleName) {
        return getModule( newModuleName,moduleName,false,false,null);
    }

    protected Object getNewModule(String newModuleName, String moduleName,HashMap<String, String> paramsInMsg) {
        return getModule( newModuleName,moduleName,false,false,paramsInMsg);
    }
    //同一个类创建新模块。从本地获取模块，如果没有则从工厂中获取
    protected Object getModule(String newModuleName, String moduleName) {
        return getModule( newModuleName,moduleName,true,true,null);
    }

    protected Object getModule(String newModuleName, String moduleName ,HashMap<String, String> paramsInMsg) {
        return getModule( newModuleName,moduleName,true,true,paramsInMsg);
    }
    //根据类创建模块 ,不在工厂、不在本地保存
    protected Object getModuleByClass(String moduleName, String classFile) {
        return getModule(  moduleName,classFile,false,false,null);
    }

    protected Object getModule(String newModuleName ,String oldModuleName,Boolean ifSingleton ,Boolean ifSaveModule ,HashMap<String, String> paramsInMsg) {
        if (newModuleName == null || newModuleName.isEmpty()) {
            putLog(name + " getModule: 模块名为空", LogLevel.WARN, "getModule");
            return null;
        }
        if (ifSaveModule == true) {
            Object exist = modules.get(newModuleName);
            if (exist != null)
                return exist;
            // 并发首次懒建同一本地模块：串行化 check-create-put，旧实现 check-then-act 会建出两份已 start 实例
            synchronized (localModuleCreateLock) {
                exist = modules.get(newModuleName);
                if (exist != null)
                    return exist;
                Object created = createModuleViaFactory(newModuleName, oldModuleName, ifSingleton, paramsInMsg);
                if (created != null)
                    modules.put(newModuleName, created);
                return created;
            }
        }
        return createModuleViaFactory(newModuleName, oldModuleName, ifSingleton, paramsInMsg);
    }

    private Object createModuleViaFactory(String newModuleName, String oldModuleName, Boolean ifSingleton, HashMap<String, String> paramsInMsg) {
        // 无工厂（单元测试/独立使用）：本地没有就是没有，不能 NPE 在 putMsg(null,...)
        if (moduleFactory == null)
            return null;
        TLMsg msg = createMsg()
                .setAction(FACTORY_GETMODULE)
                .setParam(MODULE_SINGLETON, ifSingleton)
                .setParam(FACTORY_P_MODULENAME, oldModuleName)
                .setParam(FACTORY_P_NEWMODULENAME, newModuleName);
        if (modulesClass != null) {
            HashMap<String, String> moduleConfig = modulesClass.get(newModuleName);
            if (moduleConfig != null && !moduleConfig.isEmpty())
                msg.setParam(FACTORY_P_MODULECONFIG, moduleConfig);
        }
        HashMap<String, String> moduleParam = null;
        if (modulesParams != null) {
            HashMap<String, String> stored = modulesParams.get(newModuleName);
            if (stored != null)
                moduleParam = new HashMap<>(stored);
        }
        if (paramsInMsg != null) {
            if (moduleParam == null)
                moduleParam = new HashMap<>(paramsInMsg);
            else
                moduleParam.putAll(paramsInMsg);
        }
        if (moduleParam != null && !moduleParam.isEmpty())
            msg.setParam(MODULE_PARAMS, moduleParam);
        TLMsg returnMsg = putMsg(moduleFactory, msg);
        if (returnMsg == null)
            return null;
        return returnMsg.getParam(FACTORY_R_MODULEINSTANCE);
    }
    //获取现成的模块，不创建模块
    protected Object getExistintModule(String moduleName) {
        if (modules.get(moduleName) != null)
            return modules.get(moduleName);
        else
        {
            if (moduleFactory == null)
                return null;
            Object module =getModuleInFactory(moduleName);
            if (module != null)
                modules.put(moduleName, module);
            return module;
        }
    }
    //从工厂已经存在的模块中获取模块，不创建模块
    protected Object getModuleInFactory(String moduleName) {
        if (moduleFactory == null)
            return null;
        TLMsg returnMsg = putMsg(moduleFactory, createMsg()
                .setAction("getModuleInFactory").setParam(FACTORY_P_MODULENAME, moduleName));
        // 工厂在 necessary 模块创建失败等路径会返回 null，不能直接解引用
        return returnMsg == null ? null : returnMsg.getParam(FACTORY_R_MODULEINSTANCE);
    }

    /**
     * 读取字符串参数：null/空白视为未配置返回 null，否则返回 trim 后的值。
     * 用于模块名、路径、provider 名等"空值无效"的配置，避免空串覆盖默认值。
     */
    protected String getParamNonEmpty(String key) {
        if (params == null) return null;
        String value = params.get(key);
        if (value == null) return null;
        value = value.trim();
        return value.isEmpty() ? null : value;
    }

    /** 同 getParamNonEmpty；未配置/空白时返回默认值。 */
    protected String getParamNonEmpty(String key, String defaultValue) {
        String value = getParamNonEmpty(key);
        return value != null ? value : defaultValue;
    }

    protected void registInfactory(TLObjectFactory factory) {
        if (factory == null)
            return;
        putMsg(factory, createMsg().setAction(FACTORY_REGISTINFACTORY)
                .setParam(FACTORY_P_MODULENAME, name).setParam(INSTANCE, this));    }

    protected void registInfactory(String moduleName, Object instance) {
        if (moduleFactory == null)
            return;
        putMsg(moduleFactory, createMsg().setAction(FACTORY_REGISTINFACTORY)
                .setParam(FACTORY_P_MODULENAME, moduleName).setParam(INSTANCE, instance));
    }

    protected void println(String str){
        System.out.println(str);
    }
}


