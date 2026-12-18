package cn.tianlong.tlobject.base;


import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.utils.TLMsgUtils;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.*;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 创建日期：2018/4/11 on 8:50
 * 描述:
 * 作者:tianlong
 */

public  class TLModuleConfig extends TLBaseModule {
    protected String configDir ;
    protected ConcurrentHashMap<String, HashMap<String, String>> modulesClass = new ConcurrentHashMap<>();
    protected ConcurrentHashMap<String, HashMap<String, String>> modulesParams = new ConcurrentHashMap<>();
    protected ConcurrentHashMap<String, HashMap<String, String>> paramsModules = new ConcurrentHashMap<>();
    protected ArrayList<TLMsg> initMsgTable ;          //初始化时的消息队列
    protected ArrayList<TLMsg> startMsgTable ;
    protected HashMap<String, String> params ;
    protected ConcurrentHashMap<String, ArrayList<TLMsg>> beforeMsgTable ;           //前期执行msg
    protected ConcurrentHashMap<String, ArrayList<TLMsg>> afterMsgTable ;          //后期执行msg
    protected ConcurrentHashMap<String, HashMap<String, Object>> msgTable ;  // entry: {"msglist":ArrayList<TLMsg>, "mode":"parallel", ...}
    protected String configFile;
    /** 最近一次解析是否成功。parse() 在 XML 异常时仍返回 this，必须看此标记 */
    protected boolean parseOk = true;
    /** 最近一次解析失败原因；成功时为 null */
    protected String parseError;
    /** include 父链（发起本次 include 的配置对象），用于循环 include 检测 */
    protected TLModuleConfig parentConfig;
    /** 本配置对象自身的真实路径（include 链比较用，懒计算） */
    protected String includeRealPath;
    /** 分段提取（parseParamFromConfig）模式：include 文件只累计被查询的那一段，不改本对象已有配置 */
    private String extractParamName;
    private Object extractIncludeResult;
    public TLModuleConfig(String configFile ,String configDir) {
        this.configFile = configFile;
        this.configDir = configDir ;
    }
    public TLModuleConfig() {        ;
    }
    public boolean isParseOk() { return parseOk; }
    public String getParseError() { return parseError; }

    /**
     * 严格 XML 合法性检查：kxml2 对 EOF 处未闭合的标签不抛异常（只留下 depth>0），
     * 这里用标签栈判断，供热加载预检拦截“文件被截断/半写”的情况。
     * 同时要求恰好一个根元素、根外无文本，避免空文件/仅声明文件被误判为合法。
     */
    public boolean isWellFormed() {
        try {
            InputStream in = setFileInputStream(null);
            if (in == null)
                return false;
            try {
                XmlPullParserFactory factory = XmlPullParserFactory.newInstance();
                XmlPullParser xpp = factory.newPullParser();
                xpp.setInput(in, "UTF-8");
                java.util.ArrayDeque<String> stack = new java.util.ArrayDeque<>();
                int rootCount = 0;
                while (xpp.getEventType() != XmlPullParser.END_DOCUMENT) {
                    int type = xpp.getEventType();
                    if (type == XmlPullParser.START_TAG) {
                        if (stack.isEmpty())
                            rootCount++;
                        stack.push(xpp.getName());
                    } else if (type == XmlPullParser.END_TAG) {
                        if (stack.isEmpty() || !stack.pop().equals(xpp.getName()))
                            return false;
                    } else if (type == XmlPullParser.TEXT && stack.isEmpty()) {
                        String text = xpp.getText();
                        // kxml2 不剥离 UTF-8 BOM，会作为根前 TEXT 的 U+FEFF 出现；只容忍根前的这一颗 BOM
                        if (text != null && rootCount == 0 && text.startsWith("\uFEFF"))
                            text = text.substring(1);
                        if (text != null && !text.trim().isEmpty())
                            return false;
                    }
                    xpp.next();
                }
                return rootCount == 1 && stack.isEmpty();
            } finally {
                try { in.close(); } catch (IOException ignored) {}
            }
        } catch (Throwable t) {
            return false;
        }
    }

    public TLModuleConfig parse(String configFile){
        // 同一配置对象重复 parse（reloadConfig 路径复用 mconfig）时必须先复位解析产物：
        // 旧实现 append/merge 会在多次重载后累积 initMsg/startMsg，并保留已删除的
        // msgTable/before/after/params 键
        resetParseState();
        parseOk = true;
        parseError = null;
        if(configFile !=null)
            this.configFile=configFile;
        TLModuleConfig result = (TLModuleConfig) init();
        if (result == null) {
            parseOk = false;
            parseError = "配置文件不可用: " + this.configFile;
        }
        return result;
    }

    protected void resetParseState() {
        modulesClass = new ConcurrentHashMap<>();
        modulesParams = new ConcurrentHashMap<>();
        paramsModules = new ConcurrentHashMap<>();
        params = null;
        initMsgTable = null;
        startMsgTable = null;
        beforeMsgTable = null;
        afterMsgTable = null;
        msgTable = null;
    }
    protected TLBaseModule init(){
        InputStream xmlData= setFileInputStream(null);
        if(xmlData ==null)
            return null ;
        try {
            parseconfig(xmlData,null);
        } finally {
            try { xmlData.close(); } catch (IOException ignored) {}
        }
        return  this ;
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        return null;
    }

    public   InputStream setFileInputStream(String file) {
        if(file ==null)
            file =configFile ;
        if (file == null)
            return null;
     //   return TLModuleConfig.class.getResourceAsStream(file);
        InputStream InputStream;
        try {
            InputStream= new FileInputStream(file);
        } catch (FileNotFoundException e) {
           // e.printStackTrace();
            InputStream =TLModuleConfig.class.getResourceAsStream(file);
        }
        return InputStream ;
    }
    public Object parseParamFromConfig (String paramName ){
        return  parseFile(paramName,null) ;
    }
    public void parseFile(File file){
        // 完整解析新文件前复位解析产物，避免复用同一配置对象时旧表/旧参数残留累积
        resetParseState();
        parseOk = true;
        parseError = null;
        try (InputStream in = new FileInputStream(file)) {
            parseconfig(in,null);
        } catch (FileNotFoundException e) {
            parseOk = false;
            parseError = "配置文件不可用: " + file;
            e.printStackTrace();
        } catch (IOException e) {
            parseOk = false;
            parseError = "IO错误: " + e.getMessage();
            e.printStackTrace();
        }
    }
    public Object parseFile (String paramName ,String file){
        if(file ==null)
            file = configFile ;
        // paramName==null 是整份配置解析，需要和 parse() 一样复位旧产物；
        // paramName 非 null 是按段提取（parseParamFromConfig），不能清掉已有模块配置
        if (paramName == null)
            resetParseState();
        extractParamName = paramName;
        extractIncludeResult = null;
        InputStream xmlData= setFileInputStream(file);
        try {
            return parseconfig(xmlData,paramName);
        } finally {
            extractParamName = null;
            extractIncludeResult = null;
            if (xmlData != null) {
                try { xmlData.close(); } catch (IOException ignored) {}
            }
        }
    }
    public ConcurrentHashMap getModulesClass() {
        return modulesClass;
    }
    public ConcurrentHashMap getModulesParams() {
        return modulesParams;
    }
    public ConcurrentHashMap getParamsModules() {
        return paramsModules;
    }
    public HashMap getParams() {
        return params;
    }
    public ArrayList<TLMsg> getInitMsg() {
        return initMsgTable;
    }
    public ArrayList<TLMsg> getStartMsgTable() {
        return startMsgTable;
    }
    public ConcurrentHashMap<String, HashMap<String, Object>> getMsgTable() {
        return msgTable;
    }
    public ConcurrentHashMap getBeforeMsgTable() {
        return beforeMsgTable;
    }
    public ConcurrentHashMap getAfterMsgTable() {
        return afterMsgTable;
    }
    protected Object parseconfig(InputStream xmlData ,String paramName) {
        parseOk = true;
        parseError = null;
        try {
            Object returnObj =null;
            /* 步骤2：获取xml文件，并给给出XmlPullParser对象*/
            XmlPullParserFactory factory = XmlPullParserFactory.newInstance();
            XmlPullParser xpp = factory.newPullParser();
            xpp.setInput(xmlData, "UTF-8");
            /* 步骤3：通过循环，逐步解析XML，直至xml文件结束，对应第1点和第2点*/
            while (xpp.getEventType() != XmlPullParser.END_DOCUMENT) {
                /* 步骤4：获取目标ListItems的解析，并将之用method：ListItems来处理，对应第3点 */
                if (xpp.getEventType() == XmlPullParser.START_TAG)
                {
                    String tagName = xpp.getName();
                    if(paramName !=null && !tagName.equals(paramName) && !tagName.equals("include"))
                    {
                        xpp.next();
                        continue;
                    }
                   else if (tagName.equals("params")) {
                       HashMap cparams=getParam(xpp,"params");
                       if(cparams !=null)
                       {
                           if(paramName !=null )
                               returnObj =cparams ;
                           else {
                               if(params ==null)
                                   params =new HashMap<>();
                               params.putAll(cparams);
                           }

                       }
                    }
                    else if (tagName.equals("initMsg")) {
                        ArrayList cinitMsgTable=getMsgList(xpp,"initMsg");
                        if(cinitMsgTable !=null)
                        {
                            if(paramName !=null )
                                returnObj =cinitMsgTable ;
                            else
                            {
                                if(initMsgTable==null)
                                    initMsgTable = new ArrayList<>();
                                initMsgTable.addAll(cinitMsgTable);
                            }

                        }

                    }
                    else if (tagName.equals("startMsg")) {
                        ArrayList cstartMsgTable=getMsgList(xpp,"startMsg");
                        if(cstartMsgTable !=null)
                        {
                            if(paramName !=null )
                                returnObj = cstartMsgTable ;
                            else {
                                if(startMsgTable==null)
                                    startMsgTable = new ArrayList<>();
                                startMsgTable.addAll(cstartMsgTable);
                            }

                        }
                    }
                    else if (tagName.equals("msgTable")) {
                        ConcurrentHashMap<String, HashMap<String, Object>> cmsgTable=getMsgTable(xpp,"msgTable","msgid");
                        if(cmsgTable!=null)
                        {
                            if(paramName !=null )
                                returnObj = cmsgTable ;
                            else
                            {
                                if(msgTable ==null)
                                    msgTable =new ConcurrentHashMap<>();
                                msgTable.putAll(cmsgTable);
                            }

                        }
                    }
                    else if (tagName.equals("beforeMsgTable")) {
                        LinkedHashMap<String, ArrayList<TLMsg>> cbeforeMsgTable=getLinkHashMsgList(xpp,"beforeMsgTable","action");
                        if(cbeforeMsgTable !=null)
                        {
                            if(paramName !=null )
                                returnObj =cbeforeMsgTable ;
                            else {
                                if(beforeMsgTable ==null)
                                    beforeMsgTable =new ConcurrentHashMap<>();
                                beforeMsgTable.putAll(cbeforeMsgTable);
                            }

                        }
                    }
                    else if (tagName.equals("afterMsgTable")) {
                        LinkedHashMap<String, ArrayList<TLMsg>> cafterMsgTable= getLinkHashMsgList(xpp,"afterMsgTable","action");
                        if(cafterMsgTable !=null)
                        {
                            if(paramName !=null )
                                returnObj =  cafterMsgTable ;
                            else{
                                if(afterMsgTable ==null)
                                    afterMsgTable =new ConcurrentHashMap<>();
                                afterMsgTable.putAll(cafterMsgTable);
                            }

                        }
                    }
                    else if (tagName.equals("modules")) {
                        HashMap cmodulesClass = getHashMap(xpp, "modules", "module");
                        if(cmodulesClass !=null)
                        {
                            if(paramName !=null )
                                returnObj =  cmodulesClass ;
                            else {
                                modulesClass.putAll(cmodulesClass);
                            }
                        }
                    }
                    else if (tagName.equals("modulesParams")) {
                        HashMap cmodulesParams= getHashMap(xpp, "modulesParams", "module");
                        if(cmodulesParams !=null)
                        {
                            if(paramName !=null )
                                returnObj =  cmodulesParams ;
                            else {
                                modulesParams.putAll(cmodulesParams);
                            }

                        }
                    }
                    else if (tagName.equals("paramsModules")) {
                        HashMap cparamModules= getHashMap(xpp, "paramsModules", "param");
                        if(cparamModules !=null)
                        {
                            if(paramName !=null )
                                returnObj =  cparamModules ;
                            else {
                                paramsModules.putAll(cparamModules);
                            }

                        }
                    }
                    else if (tagName.equals("include")) {
                       if ("include".equals(paramName)) {
                           // 查询 include 段不应执行 include（否则查询动作产生配置合并副作用）
                           xpp.next();
                           continue;
                       }
                       include(xpp,"include");
                    }
                    else
                    {
                        myConfig(xpp);
                        returnObj= moduleConfig(xpp,paramName) ;
                    }
                    if(paramName !=null && tagName.equals(paramName))
                        return mergeExtractResult(returnObj);
                }
               xpp.next();
            }
        } catch (XmlPullParserException e) {
            parseOk = false;
            parseError = "Xml解析错误: " + e.getMessage();
            putLog("解析配置错误,Xml解析错误:"+configFile,LogLevel.ERROR);
            e.printStackTrace();
        } catch (IOException e) {
            parseOk = false;
            parseError = "IO错误: " + e.getMessage();
            e.printStackTrace();
            putLog("解析配置错误，IO错误:"+configFile,LogLevel.ERROR);
        } catch (Throwable throwable) {
            parseOk = false;
            parseError = "解析错误: " + throwable;
            throwable.printStackTrace();
            putLog("解析配置错误:"+configFile,LogLevel.ERROR);
        }
        if (extractParamName != null)
            return extractIncludeResult;
        return null ;
    }

    /** 分段提取模式下从已解析的 include 配置里取被查询段的值 */
    private Object sectionValueForExtract(TLModuleConfig cfg, String name) {
        if (cfg == null || name == null)
            return null;
        switch (name) {
            case "params": return cfg.getParams();
            case "initMsg": return cfg.getInitMsg();
            case "startMsg": return cfg.getStartMsgTable();
            case "msgTable": return cfg.getMsgTable();
            case "beforeMsgTable": return cfg.getBeforeMsgTable();
            case "afterMsgTable": return cfg.getAfterMsgTable();
            case "modules": return cfg.getModulesClass();
            case "modulesParams": return cfg.getModulesParams();
            case "paramsModules": return cfg.getParamsModules();
            default: return null;
        }
    }

    @SuppressWarnings("unchecked")
    private void accumulateIncluded(String name, TLModuleConfig cfg) {
        Object val = sectionValueForExtract(cfg, name);
        if (val == null)
            return;
        if (extractIncludeResult == null) {
            extractIncludeResult = val;
            return;
        }
        if (extractIncludeResult instanceof Map && val instanceof Map) {
            Map merged = new HashMap((Map) extractIncludeResult);
            merged.putAll((Map) val);
            extractIncludeResult = merged;
        } else if (extractIncludeResult instanceof List && val instanceof List) {
            List merged = new ArrayList((List) extractIncludeResult);
            merged.addAll((List) val);
            extractIncludeResult = merged;
        }
    }

    /** 合并 include 累计结果与本文件同名段（本文件后出现，覆盖/追加到 include 结果上） */
    @SuppressWarnings("unchecked")
    private Object mergeExtractResult(Object local) {
        Object inc = extractIncludeResult;
        if (inc == null)
            return local;
        if (local == null)
            return inc;
        if (inc instanceof Map && local instanceof Map) {
            Map merged = new HashMap((Map) inc);
            merged.putAll((Map) local);
            return merged;
        }
        if (inc instanceof List && local instanceof List) {
            List merged = new ArrayList((List) inc);
            merged.addAll((List) local);
            return merged;
        }
        return local;
    }

    protected Object moduleConfig(XmlPullParser xpp, String paramName) {
        return null ;
    }

    private void includeError(String message) {
        parseOk = false;
        parseError = message;
        putLog(message, LogLevel.ERROR);
    }

    /** 沿 include 父链检查目标文件是否正在解析中（A→B→A）。 */
    private boolean isInIncludeChain(String realPath) {
        String target = normalizePath(realPath);
        TLModuleConfig cur = this;
        while (cur != null) {
            String p = cur.includeRealPath;
            if (p == null && cur.configFile != null && moduleFactory != null)
                p = moduleFactory.getConfigRealPath(cur.configFile);
            if (p != null && target.equals(normalizePath(p)))
                return true;
            cur = cur.parentConfig;
        }
        return false;
    }

    /** 路径规范化（分隔符/相对路径统一），用于 include 链比较。 */
    private static String normalizePath(String path) {
        if (path == null)
            return null;
        try {
            return new File(path).getCanonicalPath();
        } catch (IOException e) {
            return new File(path).getAbsolutePath();
        }
    }

    protected  void   include(XmlPullParser xpp, String tag) throws IOException, XmlPullParserException {
        String[] sysunits ={"modules","params","initMsg","startMsg","modulesParams","paramsModules","msgTable","beforeMsgTable","afterMsgTable"};
        TLModuleConfig includeConfig = null;
        String[] units = null;
        for (int i = 0; i < xpp.getAttributeCount(); i++) {
            String name =xpp.getAttributeName(i);
            if (name.equals("file")) {
                String rawFile = xpp.getAttributeValue(i);
                if (moduleFactory == null) {
                    includeError("include 无法解析（无工厂）: " + rawFile);
                    return;
                }
                String fileName = moduleFactory.getConfigRealPath(rawFile);
                if (fileName == null) {
                    includeError("include 路径解析失败: " + rawFile);
                    return;
                }
                // 循环 include（A→B→A）此前会无限递归到栈溢出，最后报成一条
                // 无法理解的解析错误。沿父链比对真实路径直接拒绝。
                if (isInIncludeChain(fileName)) {
                    includeError("循环 include: " + fileName);
                    return;
                }
                includeConfig = new TLModuleConfig(fileName, configDir);
                includeConfig.parentConfig = this;
                includeConfig.includeRealPath = normalizePath(fileName);
                includeConfig.setFactory(moduleFactory);
                if (!includeConfig.isWellFormed()) {
                    includeError("include 文件不存在或 XML 不合法: " + fileName);
                    return;
                }
                TLModuleConfig included = includeConfig.parse(fileName);
                if (included == null || !includeConfig.isParseOk()) {
                    includeError("include 解析失败: " + fileName
                            + (includeConfig.getParseError() != null
                                    ? " (" + includeConfig.getParseError() + ")" : ""));
                    return;
                }
            }
            else if(name.equals("includeUnit")){
                String includeUnit = xpp.getAttributeValue(i);
                String[] rawUnits = includeUnit.split(";");
                units = new String[rawUnits.length];
                for(int j=0; j < rawUnits.length; j++) {
                    units[j] = rawUnits[j].trim();
                }
            }
        }
        if(includeConfig ==null)
            return;
        if (extractParamName != null) {
            // 分段提取模式：只累计被查询段到 extractIncludeResult，不改本对象已有配置字段
            boolean allowed = units == null;
            if (!allowed) {
                for (String u : units) {
                    String[] arr = u.split(":");
                    if (arr[0].trim().equals(extractParamName)) {
                        allowed = true;
                        break;
                    }
                }
            }
            if (allowed)
                accumulateIncluded(extractParamName, includeConfig);
            return;
        }
        if(units ==null || units.length==0)
            includeParams(includeConfig,sysunits);
        else
            includeParams(includeConfig,units);
    }

    private void includeParams(TLModuleConfig config,String[] units) {
        for(String s :units){
            String[] array =s.split(":");
            String includeUnits =(array.length==1)?null:array[1];
            switch (array[0].trim()) {
                case "modules":
                    String[] includeModules=checkUnit(includeUnits);
                    modulesClass =(ConcurrentHashMap<String, HashMap<String, String>>) mapCopy(
                        modulesClass != null ? modulesClass : new ConcurrentHashMap<>(),
                        config.getModulesClass(),includeModules);
                    break;
                case "modulesParams":
                    String[] includeModulesParams=checkUnit(includeUnits);
                    modulesParams =(ConcurrentHashMap<String, HashMap<String, String>>) mapCopy(
                        modulesParams != null ? modulesParams : new ConcurrentHashMap<>(),
                        config.getModulesParams(),includeModulesParams);
                    break;
                case "paramsModules":
                    String[] includeParamsModules=checkUnit(includeUnits);
                    paramsModules =(ConcurrentHashMap<String, HashMap<String, String>>) mapCopy(
                        paramsModules != null ? paramsModules : new ConcurrentHashMap<>(),
                        config.getParamsModules(),includeParamsModules);
                    break;
                case "params":
                    String[] includeParams=checkUnit(includeUnits);
                    params =(HashMap<String, String>) mapCopy(params,config.getParams(),includeParams);
                    break;
                case "initMsg":
                    if(initMsgTable ==null)
                        initMsgTable=new ArrayList<>();
                    if(config.getInitMsg()!=null)
                        initMsgTable.addAll(copyMsgList(config.getInitMsg()));
                    break;
                case "startMsg":
                    if(startMsgTable ==null)
                        startMsgTable=new ArrayList<>();
                    if(config.getStartMsgTable()!=null)
                        startMsgTable.addAll(copyMsgList(config.getStartMsgTable()));
                    break;
                case "msgTable":
                    if(msgTable ==null)
                        msgTable=new ConcurrentHashMap<>();
                    mergeMsgTableCopy(msgTable, config.getMsgTable());
                    break;
                case "beforeMsgTable":
                    if(beforeMsgTable ==null)
                        beforeMsgTable=new ConcurrentHashMap<>();
                    mergeMsgListMapCopy(beforeMsgTable, config.getBeforeMsgTable());
                    break;
                case "afterMsgTable":
                    if(afterMsgTable ==null)
                        afterMsgTable=new ConcurrentHashMap<>();
                    mergeMsgListMapCopy(afterMsgTable, config.getAfterMsgTable());
                    break;
                default:
                   ;
            }
        }
    }

    private String[]  checkUnit(String str){
        if(str==null || str.isEmpty())
            return null ;
        String[] array =str.split(",");
        if(array == null || array.length==0)
            return null ;
        for(int i=0 ;i<array.length ; i++)
            array[i]=array[i].trim();
        return array;
    }

    private ArrayList<TLMsg> copyMsgList(ArrayList<TLMsg> source) {
        if (source == null)
            return null;
        ArrayList<TLMsg> copy = new ArrayList<>(source.size());
        for (TLMsg msg : source)
            copy.add(msg == null ? null : new TLMsg().copyFromWithChain(msg));
        return copy;
    }

    @SuppressWarnings("unchecked")
    private HashMap<String, Object> copyMsgTableEntry(HashMap<String, Object> entry) {
        if (entry == null)
            return null;
        HashMap<String, Object> copy = new HashMap<>(entry);
        Object list = entry.get("msglist");
        if (list instanceof ArrayList)
            copy.put("msglist", copyMsgList((ArrayList<TLMsg>) list));
        return copy;
    }

    private void mergeMsgTableCopy(ConcurrentHashMap<String, HashMap<String, Object>> target,
                                   ConcurrentHashMap<String, HashMap<String, Object>> source) {
        if (source == null)
            return;
        for (Map.Entry<String, HashMap<String, Object>> e : source.entrySet())
            target.put(e.getKey(), copyMsgTableEntry(e.getValue()));
    }

    private void mergeMsgListMapCopy(ConcurrentHashMap<String, ArrayList<TLMsg>> target,
                                     ConcurrentHashMap<String, ArrayList<TLMsg>> source) {
        if (source == null)
            return;
        for (Map.Entry<String, ArrayList<TLMsg>> e : source.entrySet())
            target.put(e.getKey(), copyMsgList(e.getValue()));
    }

    private static Object copyMapValue(Object value) {
        if (value instanceof Map)
            return new HashMap((Map) value);
        return value;
    }

    private Map mapCopy( Map map , Map source , String[] keys){
        if(map ==null)
            map =new HashMap();
        if(source ==null)
            return map ;
        if(keys==null || keys.length==0) {
            for (Object o : source.entrySet()) {
                Map.Entry e = (Map.Entry) o;
                map.put(e.getKey(), copyMapValue(e.getValue()));
            }
        }
        else{
            for(String key : keys){
                Object value = source.get(key);
                if (value == null) {
                    // includeUnit 列出的模块/参数在源配置中不存在：直接 put(key,null)
                    // 会让 ConcurrentHashMap 抛 NPE，最终被包成一条没头没脑的"解析错误"
                    putLog("includeUnit 项 '" + key + "' 在源配置中不存在，已跳过",
                            LogLevel.WARN, "include");
                    continue;
                }
                map.put(key,copyMapValue(value));
            }
        }
        return map ;
    }
    protected HashMap<String,String> getMap(XmlPullParser xpp)throws Throwable {

        HashMap<String,String>Map = new HashMap<>();
        if (xpp.getEventType() == XmlPullParser.START_TAG) {
            String name = xpp.getName();
            if (name.equals("Map")) {
                for (int i = 0; i < xpp.getAttributeCount(); i++) {
                    String arrName =xpp.getAttributeName(i) ;
                    String arrValue =xpp.getAttributeValue(i) ;
                    if(arrName !=null)
                      Map.put(arrName, arrValue);
                }
            }
        }
        return  Map;
    }

    protected HashMap<String,HashMap<String,String>> getHashMap(XmlPullParser xpp, String firstTag, String tag)throws Throwable {
        HashMap<String,HashMap<String,String>> hashMap=null;
        String findex = null;
        HashMap<String,String> sonMap = null;
        while (true) {
            xpp.next();
            if ((xpp.getEventType() == XmlPullParser.END_TAG && xpp.getName().equals(firstTag))
                    || xpp.getEventType() == XmlPullParser.END_DOCUMENT)
                break;
            if ((xpp.getEventType() == XmlPullParser.END_TAG && xpp.getName().equals(tag)))
            {
                if (findex != null && sonMap != null) {
                    if (hashMap == null)
                        hashMap = new HashMap<>();
                    if (hashMap.containsKey(findex))
                        putLog("配置重复定义 <" + tag + " name=\"" + findex + "\">，后者覆盖前者",
                                LogLevel.WARN, "parseConfig");
                    hashMap.put(findex, sonMap);
                } else if (sonMap != null) {
                    putLog("配置 <" + tag + "> 缺少 name 属性，已忽略", LogLevel.WARN, "parseConfig");
                }
            }
            if (xpp.getEventType() == XmlPullParser.START_TAG) {
                String name = xpp.getName();
                if (name.equals(tag)) {
                    sonMap = new HashMap<>();
                    // 按属性名取值，不依赖属性顺序（DOM Transformer 会按字母重排）
                    findex = xpp.getAttributeValue(null, "name");
                    // 属性收集必须限定在 tag 元素内，否则 <module> 的嵌套子标签
                    // （如 <params><param name=x value=y/>）会把属性写进上一个模块的配置
                    for (int i = 0; i < xpp.getAttributeCount(); i++) {
                        String attrName = xpp.getAttributeName(i);
                        if (!"name".equals(attrName)) {
                            sonMap.put(attrName, xpp.getAttributeValue(i));
                        }
                    }
                }
            }
        }
        return  hashMap;
    }

    protected void myConfig(XmlPullParser xpp) {
    }

    protected  ConcurrentHashMap<String, HashMap<String, Object>> getMsgTable(XmlPullParser xpp, String table, String tag) throws Throwable {
        LinkedHashMap<String, HashMap<String, Object>> linkedHashMap =getLinkHashMsgListWithParams(xpp,table,tag);
        if(linkedHashMap ==null)
            return null ;
        ConcurrentHashMap<String, HashMap<String, Object>> msgTable=new ConcurrentHashMap<>();
        msgTable.putAll(linkedHashMap);
        return  msgTable;
    }
    /** 与 getLinkHashMsgList 同构，额外解析 <msgid> 的运行参数（mode/waitTime 等），存入 entry map */
    private LinkedHashMap<String, HashMap<String, Object>> getLinkHashMsgListWithParams(XmlPullParser xpp, String table, String tag) throws Throwable {
        LinkedHashMap<String, HashMap<String, Object>> msgTable=null;
        HashMap<String, String> params = null;   // 当前 msgid 的额外属性（mode 等）
        String msgid = null;
        ArrayList<TLMsg> msglist = null;
        while (true) {
            xpp.next();
            if ((xpp.getEventType() == XmlPullParser.END_TAG && xpp.getName().equals(table))
                    || xpp.getEventType() == XmlPullParser.END_DOCUMENT)
                break;
            if ((xpp.getEventType() == XmlPullParser.END_TAG && xpp.getName().equals(tag)))
            {
                if (msgid != null && msglist != null) {
                    if(msgTable ==null)
                        msgTable =new LinkedHashMap<>();
                    HashMap<String, Object> entry = new HashMap<>();
                    entry.put("msglist", msglist);
                    if (params != null)
                        entry.putAll(params);
                    if (msgTable.containsKey(msgid))
                        putLog("msgTable 重复 msgid \"" + msgid + "\"，后者覆盖前者", LogLevel.WARN, "parseConfig");
                    msgTable.put(msgid, entry);
                }
                params = null;
                msgid = null;
                msglist = null;
            }
            if (xpp.getEventType() == XmlPullParser.START_TAG) {
                String name = xpp.getName();
                if (name.equals(tag)) {
                    msglist = new ArrayList<>();
                    // key 属性历史上有 name= 和 value= 两种写法；按名优先，
                    // 不再依赖"第一个属性"（XML 属性无顺序语义，换序会整表错位）。
                    int[] keyIdx = new int[]{-1};
                    msgid = readKeyAttribute(xpp, keyIdx);
                    if (xpp.getAttributeCount() > 1) {
                        params = new HashMap<>();
                        for (int i = 0; i < xpp.getAttributeCount(); i++) {
                            if (i == keyIdx[0]) continue;   // 跳过 key 本身
                            String key = xpp.getAttributeName(i);
                            String value = xpp.getAttributeValue(i);
                            if (value != null && !value.isEmpty())
                                params.put(key, value);
                        }
                        if (params.isEmpty())
                            params = null;
                    }
                }
                if (name.equals("msg")) {
                    TLMsg msg = getMsg(xpp);
                    if(msg !=null && msglist !=null)
                        msglist.add(msg);
                }
            }
        }
        return  msgTable;
    }

    /**
     * 读取 msgid 的 key 属性：兼容历史配置的 name= / value= 两种写法。
     * 原实现取 getAttributeValue(0)，依赖 XML 属性顺序；属性换序会让整张 msgTable 的 key 错位。
     * @param keyIndex 非 null 时回填 key 所在属性下标（收集运行参数时要跳过）
     */
    private static String readKeyAttribute(XmlPullParser xpp, int[] keyIndex) {
        int count = xpp.getAttributeCount();
        for (String candidate : new String[]{"name", "value"}) {
            for (int i = 0; i < count; i++) {
                if (candidate.equals(xpp.getAttributeName(i))) {
                    if (keyIndex != null) keyIndex[0] = i;
                    return xpp.getAttributeValue(i);
                }
            }
        }
        if (count > 0) {
            if (keyIndex != null) keyIndex[0] = 0;
            return xpp.getAttributeValue(0);
        }
        if (keyIndex != null) keyIndex[0] = -1;
        return null;
    }

    /** 原版：只解析 msgid→msglist，不读 msgid 的运行参数（向后兼容，供 paramsTable 等非 msgTable 段使用） */
    protected  LinkedHashMap<String, ArrayList<TLMsg>> getLinkHashMsgList(XmlPullParser xpp, String table, String tag) throws Throwable {
        LinkedHashMap<String, ArrayList<TLMsg>> msgTable=null;
        String msgid = null;
        ArrayList<TLMsg> msglist = null;
        while (true) {
            xpp.next();
            if ((xpp.getEventType() == XmlPullParser.END_TAG && xpp.getName().equals(table))
                    || xpp.getEventType() == XmlPullParser.END_DOCUMENT)
                break;
            if ((xpp.getEventType() == XmlPullParser.END_TAG && xpp.getName().equals(tag)))
            {
                if (msgid != null && msglist != null) {
                    if (msgTable == null)
                        msgTable = new LinkedHashMap<>();
                    msgTable.put(msgid, msglist);
                }
                msgid = null;
                msglist = null;
            }
            if (xpp.getEventType() == XmlPullParser.START_TAG) {
                String name = xpp.getName();
                if (name.equals(tag)) {
                    msglist = new ArrayList<>();
                    msgid = readKeyAttribute(xpp, null);
                }
                if (name.equals("msg")) {
                    TLMsg msg = getMsg(xpp);
                    if(msg !=null && msglist !=null)
                        msglist.add(msg);
                }
            }
        }
        return  msgTable;
    }

    protected  HashMap<String, String>  getParam(XmlPullParser xpp, String tag) throws IOException, XmlPullParserException {
        HashMap<String, String> params=null;
        while (true) {
            xpp.next();
			/*<ListItems> ...</ListItems>的内容已经检索完毕，或者文件结束，都退出处理*/
            if ((xpp.getEventType() == XmlPullParser.END_TAG && xpp.getName().equals(tag))
                    || xpp.getEventType() == XmlPullParser.END_DOCUMENT)
                break;
            if (xpp.getEventType() == XmlPullParser.START_TAG) {
				/*读出属性的名字和数值*/
                if(params ==null)
                    params=new HashMap<>();
                String key = xpp.getName();
                // <params> 的条目约定是 <name value="..."/>；优先按名取 value，
                // 找不到再回退到第一个属性（兼容历史配置）。
                String value = xpp.getAttributeValue(null, "value");
                if (value == null && xpp.getAttributeCount() > 0)
                    value = xpp.getAttributeValue(0);
                params.put(key, value);
            }
        }
        return  params;
    }

    protected ArrayList<TLMsg> getMsgList(XmlPullParser xpp, String tag) throws Throwable {
        ArrayList<TLMsg> fMsgTable=null;
        while (true) {
            xpp.next();
			/*<ListItems> ...</ListItems>的内容已经检索完毕，或者文件结束，都退出处理*/
            if ((xpp.getEventType() == XmlPullParser.END_TAG && xpp.getName().equals(tag))
                    || xpp.getEventType() == XmlPullParser.END_DOCUMENT)
                break;
            if (xpp.getEventType() == XmlPullParser.START_TAG) {

                String name = xpp.getName();
                if (name.equals("msg")) {
                    TLMsg msg = getMsg(xpp);
                    if(msg !=null)
                    {
                        if(fMsgTable ==null)
                            fMsgTable =new ArrayList<>();
                        fMsgTable.add(msg);
                    }
                }
            }
        }
        return  fMsgTable;
    }
    protected  ArrayList<HashMap<String,String>>  getListMap(XmlPullParser xpp, String tag) throws Throwable {
        ArrayList<HashMap<String,String>> fMsgTable=null;
        while (true) {
            xpp.next();
            /*<ListItems> ...</ListItems>的内容已经检索完毕，或者文件结束，都退出处理*/
            if ((xpp.getEventType() == XmlPullParser.END_TAG && xpp.getName().equals(tag))
                    || xpp.getEventType() == XmlPullParser.END_DOCUMENT)
                break;
            if (xpp.getEventType() == XmlPullParser.START_TAG) {

                String name = xpp.getName();
                if (name.equals("Map")) {
                   HashMap<String ,String> map = getMap(xpp);
                    if(map !=null && !map.isEmpty())
                    {
                        if(fMsgTable ==null)
                            fMsgTable =new ArrayList<>();
                        fMsgTable.add(map);
                    }
                }
            }
        }
        return  fMsgTable;
    }

    protected TLMsg getMsg(XmlPullParser xpp) throws Throwable {
        TLMsg msg =null;
        while (true) {
            int eventType = xpp.getEventType();
            // kxml2 到达 END_DOCUMENT 后 next() 仍只返回 END_DOCUMENT，不会抛异常。
            // 配置文件在 <msg> 内被截断时这里会原地空转，启动直接挂死且无任何日志；
            // 与配对错误一样走 parseconfig 的 XmlPullParserException 失败路径。
            if (eventType == XmlPullParser.END_DOCUMENT) {
                throw new XmlPullParserException(
                        "unexpected END_DOCUMENT inside <msg>, config file: " + configFile, xpp, null);
            }
            if ((eventType == XmlPullParser.END_TAG && xpp.getName().equals("msg")))
                return msg;
            if (eventType == XmlPullParser.START_TAG) {
                String name = xpp.getName();
                if (name.equals("msg")) {
                    msg = new TLMsg();
                    for (int i = 0; i < xpp.getAttributeCount(); i++)
                    {
                        String key =xpp.getAttributeName(i) ;
                        String value =xpp.getAttributeValue(i) ;
                        if(value==null || value.isEmpty())
                            continue;
                        msg=TLMsgUtils.strToMsg(msg,key,value);
                    }
                }
            }
            xpp.next();
        }
    }

}
