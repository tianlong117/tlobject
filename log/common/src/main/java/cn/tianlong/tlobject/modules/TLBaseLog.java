package cn.tianlong.tlobject.modules;


import cn.tianlong.tlobject.base.*;
import cn.tianlong.tlobject.utils.TLDataUtils;

import org.xmlpull.v1.XmlPullParser;

import java.util.HashMap;
import java.util.List;

public abstract class TLBaseLog extends TLBaseModule {

    protected  HashMap<String, HashMap<String,String>> moduleSetting;
    protected  HashMap<String, HashMap<String,String[]>>logModulesForCheck =new HashMap<>();
    protected  List<String> noLogModules ;
    protected  List<String> logModules ;
    protected  LogLevel syslogLevel =LogLevel.INFO;
    protected  Boolean ifStartLog =true ;
    public TLBaseLog(){
        super();
    }
    public TLBaseLog(String name ){
        super(name);
    }
    public TLBaseLog(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);

    }

    @Override
    protected void initProperty(){
        super.initProperty();
        if(params!=null )
        {
            if (params.get("ifStartLog") != null)
                ifStartLog = Boolean.parseBoolean(params.get("ifStartLog"));
            noLogModules= TLDataUtils.splitStrToList(params.get("noLogModules"),FENHAO) ;
            logModules= TLDataUtils.splitStrToList(params.get("logModules"),FENHAO) ;
            if(params.get("level")!=null) {
                try {
                    syslogLevel = LogLevel.valueOf(params.get("level").toUpperCase(java.util.Locale.ROOT));
                } catch (IllegalArgumentException e) {
                    // 配置拼写错误不能抛到启动流程：回落 INFO 并明确提示
                    syslogLevel = LogLevel.INFO;
                    System.err.println("[TLBaseLog] 非法日志级别: " + params.get("level") + "，回落 INFO");
                }
            }
            else
                syslogLevel=LogLevel.INFO;
        }
        doLogModuleToArray();
    }
    /**
     * 日志模块自身不产生日志（防自转发/自循环）。
     * configure() 顺序为 initProperty → setSystemParams，commonParams 的 ifLog=true 会在
     * setSystemParams 生效；这里在全部参数解析完成后最后兜底（start/reload/setParam 均经过）。
     */
    @Override
    protected void configure() {
        super.configure();
        ifLog = false;
    }

    @Override
    protected TLBaseModule init() {
        return  this ;
    }

    @Override
    protected Object setConfig(){
        myConfig config=new myConfig(configFile,moduleFactory.getConfigDir());
        mconfig=config;
        super.setConfig();
        moduleSetting =config.getModuleSetting();
        return config ;
    }

    private void  doLogModuleToArray(){
        if(moduleSetting ==null)
            return;
        // 重载配置：先清空旧模块级规则（旧实现只 put 不清，删掉的模块规则继续生效）
        logModulesForCheck.clear();
        for(String module: moduleSetting.keySet()){
            HashMap<String,String> moduleConfig = moduleSetting.get(module);
            HashMap<String,String[]> configArray =new HashMap<>();
            String moduleLogLevels[] = TLDataUtils.splitStrToArray(moduleConfig.get("levels"),FENHAO);
            configArray.put("levels",moduleLogLevels);
            String tags[] = TLDataUtils.splitStrToArray(moduleConfig.get("tags"),FENHAO);
            configArray.put("tags",tags);
            logModulesForCheck.put(module,configArray);
        }
    }
    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg=null;
        switch (msg.getAction()) {
            case LOG_PUTLOG:
                putLog(fromWho,msg);
                break;
            case "log":
                setLog(fromWho,msg);
                break;
            case "openLog":
                 ifLog =true;
                 break;
            case "closeLog":
                ifLog =false;
                break;
            default:
        }
        return returnMsg ;
    }

    private void putLog(Object fromWho, TLMsg msg) {
        if(ifStartLog ==false)
            return  ;
        if(logWait==true)
            setLog(fromWho,msg);
        else {
            IObject threadPool = (IObject) getExistintModule(DEFAULTLOGTTHREADPOOL);
            if(threadPool ==null)
            {
                setLog(fromWho,msg);
                return ;
            }
            TLMsg tmsg = createMsg().setAction(THREADPOOL_EXECUTE).setParam(THREADPOOL_P_TASKMSG, msg.setAction("log")).setParam(THREADPOOL_P_TASKMODULE, this);
            putMsg(threadPool, tmsg);
        }
    }

    @Override
    public void putLog(String content, LogLevel logLevel, String tag) {

    }
    protected void setLog(Object fromWho, TLMsg msg) {
        if(ifStartLog ==false)
              return;
        String thread = (String) msg.getParam("thread");
        String moduleName=(String)msg.getParam(LOG_P_LOGMODULE);
        String  tag=(String)msg.getParam(LOG_P_LOGTAG);
        String content =(String) msg.getParam(LOG_P_LOGONTENT);
        LogLevel logLevel= (LogLevel) msg.getParam(LOG_P_LOGLEVEL);
        // 归一化：checkIfLog 内部对 null 回落 INFO 只是局部变量，不归一化会让 setLog0 收到 null
        // （TLSimpleLog/TLSlf4jLog 的 logLevel.toString()/switch 直接 NPE）
        if (logLevel == null)
            logLevel = LogLevel.INFO;
        if( checkIfLog( moduleName ,logLevel, tag)==false)
              return;
        writeLog(moduleName, content, logLevel, tag,thread);
    }
    /** 日志字段净化：换行符转为字面量，防日志注入（伪造日志行） */
    private static String sanitizeLogField(String s) {
        if (s == null)
            return "";
        if (s.indexOf('\n') < 0 && s.indexOf('\r') < 0)
            return s;
        return s.replace("\r\n", "\\n").replace('\r', ' ').replace('\n', ' ');
    }
    public  void  writeLog(String moduleName, String content, LogLevel logLevel, String tag,String thread) {
        if(thread ==null)
            thread =Thread.currentThread().getName();
        if (logLevel == null)
            logLevel = LogLevel.INFO;
        thread = sanitizeLogField(thread);
        moduleName = sanitizeLogField(moduleName);
        tag = sanitizeLogField(tag);
        content = sanitizeLogField(content);
        StringBuilder logBuffer = new StringBuilder();
        logBuffer.append(thread);
        logBuffer.append(":");
        logBuffer.append(moduleName);
        if(tag !=null && !tag.isEmpty())
        {
            logBuffer.append(" Tag:");
            logBuffer.append(tag);
        }
        logBuffer.append(" Content:");
        logBuffer.append(content);
        setLog0( logBuffer.toString(), logLevel);
    }
    protected abstract   void setLog0( String content,LogLevel logLevel) ;

    protected  Boolean checkIfLog(String module , LogLevel logLevel , String tag ){
        // 外部直接调用可能传 null（setLog 的 message 解析路径也可能没有 level）：不能拆箱 NPE
        if (logLevel == null)
            logLevel = LogLevel.INFO;
        // 全局级别是下限（现状语义，2026-12-13 用户确认不改）：模块级配置只能再收紧
        if(logLevel.compareTo(syslogLevel) <0)
            return false;
        if(logModules !=null && !logModules.isEmpty() && !logModules.contains(module))
            return false;
        else if(noLogModules !=null && !noLogModules.isEmpty() && noLogModules.contains(module))
            return false;
        HashMap<String,String[]> moduleConfig =logModulesForCheck.get(module);
        if( moduleConfig==null || moduleConfig.isEmpty())
            return true ;
        if(checkString( moduleConfig.get("levels"),logLevel.toString())==false)
            return false ;
        if(checkString(moduleConfig.get("tags"),tag)==false)
            return false ;
        return true;
    }

    protected  boolean checkString(String[] stringArr, String checkValue)
    {
        if(stringArr==null ||stringArr.length==0)
            return true ;
        if(checkValue==null ||checkValue.isEmpty())
            return false;
        for(String s: stringArr)
       {
        if(s.equalsIgnoreCase(checkValue))
             return true;
       }
       return false;
    }
    protected class myConfig extends TLModuleConfig {
        protected HashMap<String, HashMap<String,String>> moduleSetting;
        public myConfig(String configFile ,String configDir) {
            super(configFile,configDir);
        }
        public myConfig() {

        }
        public HashMap getModuleSetting() {
            return moduleSetting;
        }

        protected void myConfig(XmlPullParser xpp) {
            super.myConfig(xpp);
            try {
                if (xpp.getName().equals("moduleSetting")) {
                    moduleSetting= getHashMap(xpp,"moduleSetting","module");
                }

            } catch (Throwable t) {

            }
        }

    }

}
