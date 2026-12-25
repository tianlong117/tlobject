package cn.tianlong.tlobject.servletutils;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.base.TLModuleConfig;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import org.xmlpull.v1.XmlPullParser;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;

import static cn.tianlong.tlobject.base.TLParamString.RESULT;
import static cn.tianlong.tlobject.servletutils.TLParamString.*;

public class TLWUrlMap extends TLWServModule {

    /** reload 会整体替换引用，请求线程并发读：volatile 保证可见性（旧表只读不写） */
    protected volatile HashMap<String, ArrayList<TLMsg>> urlMapTable;
    protected volatile String prefixUrl;
    protected volatile String defaultClientUser ="webUser";
    /**
     * 严格模式（默认 true，fail-closed）：beforeMsgId 未在 msgTable 配置时拒绝转发——
     * 前置钩子常用于登录/鉴权，配置缺失/写错/热刷新后条目消失不能静默放行。
     * 仍保留兼容历史配置的显式开关：strictBeforeMsgId="false" 时告警后忽略该前置钩子继续处理。
     */
    protected boolean strictBeforeMsgId = true;
    public TLWUrlMap(){
        super();
    }
    public TLWUrlMap(String name ){
        super(name);
    }
    public TLWUrlMap(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }

    @Override
    protected TLBaseModule init() {
        return this ;
    }
    @Override
    protected void initProperty(){
        super.initProperty();
        if (params != null && params.get("prefixUrl") != null
                && !params.get("prefixUrl").trim().isEmpty())
            prefixUrl = params.get("prefixUrl");
        if (params != null && params.get("defaultClientUser") != null
                && !params.get("defaultClientUser").trim().isEmpty())
            defaultClientUser = params.get("defaultClientUser");
        if (params != null && params.get("strictBeforeMsgId") != null)
            strictBeforeMsgId = Boolean.parseBoolean(params.get("strictBeforeMsgId").trim());
        setClientVarToArray() ;
    }
    protected void setClientVarToArray(){
        setClientVarToArray(urlMapTable);
    }
    /** 对整张表做 clientVars/varType 归一化；convertClientVars 对已转换（String[]）的条目是幂等的。 */
    protected void setClientVarToArray(HashMap<String, ArrayList<TLMsg>> table){
        if(table ==null || table.isEmpty())
            return;
        for(ArrayList<TLMsg> msgList : table.values()){
            if (msgList == null)
                continue;
            for (int i = 0; i <  msgList.size(); i++)
                convertClientVars(msgList.get(i));
        }
    }
    /**
     * 单条消息归一化：varType=json → inInterface；clientVars 字符串拆数组，json 客户端默认 "*"。
     * 可重复调用（clientVars 已是 String[] 时跳过），供热刷新/运行期新增路由复用。
     */
    protected void convertClientVars(TLMsg msg){
        if (msg == null)
            return;
        if( !msg.isNull("varType") && msg.getParam("varType").equals(CLIENT_V_JSON) )
        {
            msg.setParam("inInterface",M_JSONININTERFACE) ;
            msg.removeParam("varType");
        }
        Object clientVarsObj = msg.getParam("clientVars");
        if(clientVarsObj instanceof String)
        {
            String[] paramskey =((String)clientVarsObj).trim().split(";");
            msg.setParam("clientVars",paramskey) ;
        }
        else if (clientVarsObj == null) {
            if((!msg.isNull("clientType") && msg.getParam("clientType").equals("jsonClient"))
                    ||(!msg.isNull("inInterface") && msg.getParam("inInterface").equals(M_JSONININTERFACE)))
            {
                String[] clientVars ={"*"} ;
                msg.setParam("clientVars",clientVars) ;
            }
        }
    }
    @Override
    protected Object setConfig(){
        myConfig config=new myConfig(configFile,moduleFactory.getConfigDir());
        mconfig=config;
        super.setConfig();
        urlMapTable=config.getUrlMapTable();
        return config ;
    }
    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg=null;
        switch (msg.getAction()) {
            case"doWithUrl":
                returnMsg=doWithUrl( fromWho, msg);
                break;
            case"toServlet":
                returnMsg=toServlet( fromWho, msg);
                break;
            case"getPrefixUrl":
                returnMsg=getPrefixUrl( fromWho, msg);
                break;
            case "addUrlMapTable":
                // 复制写：请求线程正在读旧表（普通 HashMap），不能原地 add；新表归一化后整体替换
                synchronized (this) {
                    urlMapTable = addUrlMapEntry(urlMapTable, msg);
                }
                returnMsg=msg;
                break;
            case"getUrlMapTable":
                returnMsg=getUrlMapTable( fromWho, msg);
                break;
            default:

        }
        return returnMsg ;
    }

    /** 复制写：旧表（可能在请求线程手里）不动，副本上追加后归一化、整体替换引用。 */
    private HashMap<String, ArrayList<TLMsg>> addUrlMapEntry(HashMap<String, ArrayList<TLMsg>> oldTable, TLMsg msg) {
        HashMap<String, ArrayList<TLMsg>> newTable = new HashMap<>();
        if (oldTable != null) {
            for (String key : oldTable.keySet()) {
                ArrayList<TLMsg> list = oldTable.get(key);
                // 列表也要复制：命中已存在的 key 时 addMsg 是 msgList.add（原地追加）
                newTable.put(key, list == null ? null : new ArrayList<>(list));
            }
        }
        addMsgTable(newTable, "url", msg);
        setClientVarToArray(newTable);
        return newTable;
    }

    private TLMsg getUrlMapTable(Object fromWho, TLMsg msg) {
        // 重新解析配置后必须把结果写回模块字段，否则"热刷新"只返回新表、路由仍用旧表
        synchronized (this) {
            if (mconfig == null) {
                putLog("getUrlMapTable: mconfig 未初始化，无法重新解析配置", LogLevel.ERROR, "getUrlMapTable");
                return createMsg().setParam(RESULT, false).setParam("error", "mconfig not initialized");
            }
            if (!(mconfig instanceof myConfig)) {
                putLog("getUrlMapTable: mconfig 类型不是 TLWUrlMap.myConfig: "
                        + mconfig.getClass().getName(), LogLevel.ERROR, "getUrlMapTable");
                return createMsg().setParam(RESULT, false).setParam("error", "invalid config type");
            }
            TLModuleConfig parsed;
            try {
                parsed = mconfig.parse(configFile);
            } catch (Throwable t) {
                putLog("getUrlMapTable: 解析配置异常: " + t, LogLevel.ERROR, "getUrlMapTable");
                return createMsg().setParam(RESULT, false).setParam("error", "parse error");
            }
            if (parsed == null || !mconfig.isParseOk()) {
                putLog("getUrlMapTable: 解析配置失败: " + configFile
                        + (mconfig.getParseError() != null ? " (" + mconfig.getParseError() + ")" : ""),
                        LogLevel.ERROR, "getUrlMapTable");
                return createMsg().setParam(RESULT, false)
                        .setParam("error", mconfig.getParseError() != null ? mconfig.getParseError() : "parse error");
            }
            myConfig cfg = (myConfig) mconfig;
            HashMap<String, ArrayList<TLMsg>> urlMap = cfg.getUrlMapTable();
            // 新表来自 XML：varType/clientVars 还是原始字符串，必须重跑归一化，
            // 否则 varType=json 的转换和 clientVars="*" 默认值丢失（JSON 路由刷新后读不到请求体）
            setClientVarToArray(urlMap);
            urlMapTable = urlMap;
            // 配置里的模块参数同步刷新（与 initProperty 同口径：空值不覆盖默认）
            HashMap cfgParams = cfg.getParams();
            if (cfgParams != null) {
                Object p = cfgParams.get("prefixUrl");
                if (p != null && !String.valueOf(p).trim().isEmpty())
                    prefixUrl = String.valueOf(p);
                p = cfgParams.get("defaultClientUser");
                if (p != null && !String.valueOf(p).trim().isEmpty())
                    defaultClientUser = String.valueOf(p);
            }
            // 返回快照，避免调用方修改返回消息的 args/表内 TLMsg 影响正在使用的路由表
            return createMsg().setArgs(copyUrlMapTable(urlMap));
        }
    }

    /** 深拷贝路由表（表、列表、TLMsg 副本）供 getUrlMapTable 响应使用 */
    private static HashMap<String, ArrayList<TLMsg>> copyUrlMapTable(HashMap<String, ArrayList<TLMsg>> table) {
        if (table == null)
            return new HashMap<>();
        HashMap<String, ArrayList<TLMsg>> copy = new HashMap<>();
        for (String key : table.keySet()) {
            ArrayList<TLMsg> list = table.get(key);
            if (list == null) {
                copy.put(key, null);
                continue;
            }
            ArrayList<TLMsg> listCopy = new ArrayList<>(list.size());
            for (TLMsg item : list) {
                listCopy.add(item == null ? null : new TLMsg().copyFromWithChain(item));
            }
            copy.put(key, listCopy);
        }
        return copy;
    }

    private TLMsg getPrefixUrl(Object fromWho, TLMsg msg) {
        return createMsg().setParam("prefixUrl",prefixUrl);
    }

    protected TLMsg doWithUrl(Object fromWho, TLMsg msg) {

        // 一次请求使用同一张表快照：避免重载替换 urlMapTable 时两次读取落到不同表
        HashMap<String, ArrayList<TLMsg>> table = urlMapTable;
        if(table ==null || table.isEmpty())
           return putError("no urlMap, Configure urlMap");
        String url=(String) msg.getParam("url");
        putLog("user url"+url,LogLevel.DEBUG,"doWithUrl");
        if(url ==null || url.isEmpty())
        {
            url= (String) getThreadData("url");
            if(url ==null || url.isEmpty())
             return putError("no url");
        }
        // 必须先确认前缀真的匹配：appCenter 已剥过 contextPath 时，重复配置同一前缀
        // 会把 url 再截一刀（甚至截成空串），导致所有请求 no urlmap。
        // "/" 不能截（会把 "/baidu" 变成 "baidu"）；且要求前缀后是路径边界，避免 "/demolition" 误吃 "/demo"
        if(prefixUrl!=null && !prefixUrl.isEmpty() && !"/".equals(prefixUrl)
                && url.startsWith(prefixUrl)
                && (url.length() == prefixUrl.length() || url.charAt(prefixUrl.length()) == '/'))
          url=url.substring(prefixUrl.length());
        ArrayList msgList = table.get(url);
        if (msgList == null || msgList.isEmpty())
        {
            int lastSlashIdx = url.lastIndexOf("/");
            if (lastSlashIdx < 0) {
                return putError("no urlmap");
            }
            String  mappath =url.substring(0,lastSlashIdx+1)+"*";
            msgList = table.get(mappath);
            if (msgList == null || msgList.isEmpty())
            {
                int firstSlashIdx = url.indexOf("/");
                if (firstSlashIdx < 0) {
                    return putError("no urlmap");
                }
                mappath =url.substring(0,firstSlashIdx+1)+"*";
                msgList = table.get(mappath);
                if (msgList == null || msgList.isEmpty()) {
                   return   putError("no urlmap");
                }
            }
            String  action =url.substring(lastSlashIdx+1);
            if(action.isEmpty())
                action="default";
            TLMsg smsg=(TLMsg) msgList.get(0);
            TLMsg dmsg=createWildcardMsg(smsg, action);
            if (dmsg == null)
                return putError("no urlmap");
            setThreadData("url" ,url);
            putLog("url"+url,LogLevel.DEBUG,"doWithUrl");
            msg.removeParam("url");
            dmsg.addArgs(msg.getArgs());
            return doWithUrlMsg(dmsg);
        }
        else
        {
            setThreadData("url" ,url);
            msg.removeParam("url");
            TLMsg returnMsg = null;
            int msgListSize = msgList.size();
            for(int i = 0;i < msgListSize; i ++)
            {
                TLMsg dmsg =createMsg().copyFrom(((TLMsg) msgList.get(i)));
                dmsg.addArgs(msg.getArgs());
                returnMsg= doWithUrlMsg(dmsg);
                // 与 TLBaseModule.doMsgList 同语义：最后一环，或任一环返回 DONEXTMSG=false，
                // 都必须停止后续处理链（此前 false 只是不 continue，循环仍会继续执行下一环）
                if(i == msgListSize - 1 || !ifDoNextMsg(returnMsg))
                    break;
            }
            return returnMsg ;
        }
    }

    /** 通配映射配置里属于"控制参数"的键：必须复制到实际请求消息上，否则配置被静默忽略 */
    private static final String[] URLMAP_CONTROL_PARAMS = {
            "clientUser", "clientType", "clientVars", "inInterface",
            "beforeAction", "beforeMsgId", "outInterface"
    };

    private static boolean isControlParam(String key) {
        if (key == null)
            return false;
        for (String control : URLMAP_CONTROL_PARAMS) {
            if (control.equals(key))
                return true;
        }
        return false;
    }

    private boolean hasMsgIdRoute(String msgId) {
        if (msgTable == null || msgId == null || msgId.isEmpty())
            return false;
        HashMap<String, Object> entry = msgTable.get(msgId);
        if (entry == null)
            return false;
        Object list = entry.get("msglist");
        return list instanceof ArrayList && !((ArrayList<?>) list).isEmpty();
    }

    /**
     * 通配映射（/{prefix}/*）构造实际请求消息。
     * <p>原实现只复制 destination/waitFlag，配置里的 action/clientUser/clientType/clientVars/
     * inInterface/beforeAction/beforeMsgId 全部被忽略（例如 demo 的 {@code /db/*} 配了
     * clientUser="tokenUser" 实际仍走 webUser）。未写显式 action 时按 url 最后一段查动作表
     * （{@code <msg default="..." bd="..."/>} 形式）。</p>
     * @return 无法确定 action 时返回 null（调用方按 no urlmap 处理）
     */
    protected TLMsg createWildcardMsg(TLMsg smsg, String urlAction) {
        TLMsg dmsg = createMsg();
        dmsg.setDestination(smsg.getDestination());
        dmsg.setWaitFlag(smsg.getWaitFlag());
        // 源消息用 msgId 路由时，通配映射必须一并复制 msgId，否则新消息既无 action 也无 msgId
        if (smsg.getMsgId() != null && !smsg.getMsgId().isEmpty())
            dmsg.setMsgId(smsg.getMsgId());
        if (smsg.getAction() != null && !smsg.getAction().isEmpty()) {
            dmsg.setAction(smsg.getAction());
        } else if (smsg.getMsgId() == null) {
            String maction = isControlParam(urlAction) ? null : (String) smsg.getParam(urlAction);
            if (maction == null || maction.isEmpty()) {
                maction = (String) smsg.getParam("default");
                if (maction == null || maction.isEmpty())
                    return null;
            }
            dmsg.setAction(maction);
        }
        for (String key : URLMAP_CONTROL_PARAMS) {
            Object v = smsg.getParam(key);
            if (v != null)
                dmsg.setParam(key, v);
        }
        return dmsg;
    }

    private TLMsg doWithUrlMsg(TLMsg dmsg) {
        String clientUser= (String) dmsg.getParam("clientUser",defaultClientUser);
        setThreadData("userObj" ,clientUser);
        String clientType =(String) dmsg.getParam("clientType");
        if(clientType!=null && !clientType.isEmpty())
            setThreadData("client" ,clientType);
        else
            removeThreadData("client");   // 多段路由：当前段没配 clientType 不能继承上一段的输出通道
        String beforeMsgId= (String) dmsg.getAndRemoveParam("beforeMsgId",null);
        if(beforeMsgId ==null || beforeMsgId.isEmpty())
        {
            String beforeAction= (String) dmsg.getAndRemoveParam("beforeAction","toServlet");
            if(beforeAction.equals("toServlet")){
                TLMsg smg =createMsg().setAction("toServlet").setParam("domsg",dmsg);
                return getMsg(this,smg);
            }
            dmsg.addArgs(getInputVar(dmsg));
            // 配置里 <url> 没写 destination 时 putMsg(null,...) 会在 getModule 里 NPE；
            // toServlet 分支自带判空，这里补齐另外两条路径
            String destination = dmsg.getDestination();
            if (destination == null || destination.isEmpty()) {
                putLog("urlmap 未配置 destination，丢弃消息: " + dmsg.getAction(), LogLevel.ERROR);
                return null;
            }
            if(beforeAction.equals("direct"))
                return putMsgIfMissingOk(destination,dmsg);
            else {
                TLMsg smg =createMsg().setAction(beforeAction).setParam("domsg",dmsg);
                TLMsg returnMsg= getMsg(this,smg);
                if( ifDoNextMsg(returnMsg))
                   return putMsgIfMissingOk(destination,dmsg);
                else
                    return returnMsg ;
            }
        }
        else
        {
            if (!hasMsgIdRoute(beforeMsgId)) {
                if (strictBeforeMsgId) {
                    // 默认严格模式：前置钩子配置丢失/写错时拒绝转发（可能绕过登录/鉴权前置处理）
                    putLog("urlmap beforeMsgId 未匹配到 msgTable 条目，拒绝转发: " + beforeMsgId
                            + ", action:" + dmsg.getAction(), LogLevel.ERROR, "doWithUrl");
                    return putError("beforeMsgId not found");
                }
                // 显式兼容模式（strictBeforeMsgId=false）：历史配置残留已不存在的 beforeMsgId 时告警后继续转发
                putLog("urlmap beforeMsgId 未匹配到 msgTable 条目，忽略该前置钩子继续处理: " + beforeMsgId
                        + ", action:" + dmsg.getAction(), LogLevel.WARN, "doWithUrl");
            }
            dmsg.addArgs(getInputVar(dmsg));
            TLMsg returnMsg=putMsg(this,createMsg().setMsgId(beforeMsgId).setParam("domsg",dmsg));
            if( ifDoNextMsg(returnMsg)) {
                String destination = dmsg.getDestination();
                if (destination == null || destination.isEmpty()) {
                    putLog("urlmap 未配置 destination，丢弃消息: " + dmsg.getAction(), LogLevel.ERROR);
                    return null;
                }
                return putMsgIfMissingOk(destination,dmsg);
            }
            else
                return returnMsg ;
        }
    }

    private TLMsg toServlet(Object fromWho, TLMsg msg) {
        TLMsg dmsg =(TLMsg) msg.getParam("domsg");
        if (dmsg == null) {
            putLog("toServlet 缺少 domsg", LogLevel.WARN, "toServlet");
            return putError("toServlet missing domsg");
        }
        dmsg.addArgs(getInputVar(dmsg));
        String destionation =dmsg.getDestination();
        if(destionation!=null && !destionation.isEmpty())
            return   putMsgIfMissingOk(destionation, dmsg);
        else
        {
            putLog("no destionation",LogLevel.ERROR);
            return null ;
        }
    }
    protected HashMap getInputVar(TLMsg dmsg)
    {
        String[] clientVars = (String[]) dmsg.getAndRemoveParam("clientVars",null);
        if(clientVars ==null)
        {
            dmsg.removeParam("inInterface");
            dmsg.removeParam("clientType");
            dmsg.removeParam("clientUser");
            return null ;
        }
        Object inInterfaceObj =dmsg.getAndRemoveParam("inInterface");
        String inInterface = inInterfaceObj instanceof String ? (String) inInterfaceObj : null;
        TLMsg inputs ;
        if(inInterface !=null && !inInterface.isEmpty())
            inputs=putMsgIfMissingOk(inInterface,createMsg().setAction(ININTERFACE_GETDATAFROMUSER).setParam(CLIENT_P_VARNAME,clientVars ));
        else{
            Object clientTypeObj =dmsg.getAndRemoveParam("clientType");
            String clientType = clientTypeObj instanceof String ? (String) clientTypeObj : null;
            if(clientType !=null && !clientType.isEmpty())
                inputs=putMsgIfMissingOk(clientType,createMsg().setAction(WEBCLIENT_GETINDATA).setParam(CLIENT_P_VARNAME,clientVars ));
            else {
                Object clientUserObj = dmsg.getAndRemoveParam("clientUser", defaultClientUser);
                String clientUser = clientUserObj instanceof String ? (String) clientUserObj : defaultClientUser;
                if (clientUser == null || clientUser.isEmpty())   // 无用户模块可寻址
                    return null;
                TLMsg returnMsg =putMsgIfMissingOk(clientUser,createMsg().setAction(USER_GETCLIENT));
                if (returnMsg == null)
                    return null;
                Object clientObj = returnMsg.getParam(USER_R_CLIENT);
                if (!(clientObj instanceof String))
                    return null;
                String client= (String) clientObj;
                inputs=putMsgIfMissingOk(client,createMsg().setAction(WEBCLIENT_GETINDATA).setParam(CLIENT_P_VARNAME,clientVars ));
            }
        }
        if(inputs !=null)
            return inputs.getArgs();
        return null;
    }

   public static class myConfig extends TLModuleConfig {
        protected HashMap<String, ArrayList<TLMsg>> urlMapTable;
        public myConfig(String configFile ,String configDir) {
            super(configFile,configDir);
        }
        public myConfig() {

        }
        public HashMap getUrlMapTable() {
            return urlMapTable;
        }

        @Override
        protected void resetParseState() {
            super.resetParseState();
            urlMapTable = null;
        }

        protected void myConfig(XmlPullParser xpp) {
            super.myConfig(xpp);
            try {
                if (xpp.getName().equals("url-mapping")) {
                    LinkedHashMap<String, ArrayList<TLMsg>> linked = getLinkHashMsgList(xpp, "url-mapping", "url");
                    if (linked != null) {
                        urlMapTable = new HashMap<>();
                        urlMapTable.putAll(linked);
                    }
                }

            } catch (Throwable t) {
                putLog("url-mapping 配置解析失败: " + t, LogLevel.ERROR, "myConfig");
                parseOk = false;
                parseError = "url-mapping 解析失败: " + t;
                throw new RuntimeException("url-mapping parse error", t);
            }
        }

    }
}
