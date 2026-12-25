package cn.tianlong.tlobject.servletutils;

import cn.tianlong.tlobject.base.*;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.utils.TLDataUtils;
import org.apache.commons.lang3.StringUtils;

import javax.servlet.ServletContext;
import javax.servlet.ServletOutputStream;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.*;
import java.net.URLEncoder;
import java.util.*;

import static cn.tianlong.tlobject.base.TLParamString.IGNOREMODULEISNULL;
import static cn.tianlong.tlobject.servletutils.TLParamString.*;


/**
 * 创建日期：2018/3/6 on 8:50
 * 描述:
 * 作者:tianlong
 */

/**
 * webcontrol控制基本模块
 */
public abstract class TLWServModule extends TLBaseModule {

    public TLWServModule(){
        super();
    }
    public TLWServModule(String name ){
        super(name);
    }
    public TLWServModule(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }

    protected HashMap<String ,String > getAppParams(){
        TLMsg moduleMsg =createMsg().setAction(MODULE_GETPARAM);
        TLMsg paramsMsg= putMsgIfMissingOk(M_APPCENTER, moduleMsg);
        if (paramsMsg == null)
            return new HashMap<>();
        HashMap<String,String> appParams=paramsMsg.getArgs();
        return  appParams != null ? appParams : new HashMap<>();
    }

    protected String getUserObjName()
    {
        String userObj = (String) getThreadData("userObj");
        if(userObj ==null)
        {
            TLMsg returnMsg =putMsgIfMissingOk(M_APPCENTER,createMsg().setAction("getDefaultUser"));
            if(returnMsg ==null)
                return null ;
            userObj= (String) returnMsg.getParam("userObj");
        }
        return userObj;
    }
    protected String getUserid()
    {
        String userObjName =getUserObjName();
        if(userObjName ==null)            // 无用户上下文：putMsg(null,...) 会在 getModule 里 NPE
            return null ;
        TLMsg returnMsg =putMsg(userObjName,createMsg().setAction(USER_GETLOGINSTATE));
        if(returnMsg ==null)
            return null ;
        Object v = returnMsg.getParam(USER_P_USERID);
        return v == null ? null : String.valueOf(v);
    }
    protected String getUserName()
    {
        String userObjName =getUserObjName();
        if(userObjName ==null)
            return null ;
        TLMsg returnMsg =putMsg(userObjName,createMsg().setAction(USER_GETLOGINSTATE));
        if(returnMsg ==null)
            return null ;
        Object v = returnMsg.getParam(USER_P_USERNAME);
        return v == null ? null : String.valueOf(v);
    }
    protected String getToken()
    {
        String userObjName =getUserObjName();
        if(userObjName ==null)
            return null ;
        TLMsg returnMsg =putMsg(userObjName,createMsg().setAction(USER_GETLOGINSTATE));
        if(returnMsg ==null)
            return null ;
        Object v = returnMsg.getParam(TOKENUSER_P_TOKEN);
        return v == null ? null : String.valueOf(v);
    }
    @SuppressWarnings("unchecked")
    protected ArrayList<String> getUserRole()
    {
        String userObjName =getUserObjName();
        if(userObjName ==null)
            return null ;
        TLMsg returnMsg =putMsg(userObjName,createMsg().setAction(USER_GETLOGINSTATE));
        if(returnMsg ==null)
            return null ;
        Object role = returnMsg.getParam(USER_P_ROLE);
        if (role instanceof ArrayList)
            return (ArrayList<String>) role;
        if (role instanceof List)
            return new ArrayList<>((List<String>) role);
        return null;
    }
    protected boolean setUserSessionData(String varName,Object varValue)
    {
        String userObjName =getUserObjName();
        if(userObjName ==null)
            return false ;
        TLMsg returnMsg =putMsg(userObjName,
                createMsg().setAction(USER_SAVEDATA).setParam( varName,varValue));
        if(returnMsg ==null)
            return false ;
        // RESULT 缺失/类型不对时不能拆箱 NPE（putMsg 忽略标记等路径都可能没有 RESULT）
        return TLDataUtils.parseBoolean(returnMsg.getParam(RESULT), false);
    }
    protected Boolean removeUserSessionData(String varName)
    {
        String userObjName =getUserObjName();
        if(userObjName ==null)
            return false ;
        TLMsg returnMsg =putMsg(userObjName,
                createMsg().setAction(USER_REMOVEDATA).setParam( USER_P_DATANAMES,varName));
        if(returnMsg ==null)
            return false ;
        return TLDataUtils.parseBoolean(returnMsg.getParam(RESULT), false);
    }
    protected Object getUserSessionData(String varName)
    {
        String userObjName =getUserObjName();
        if(userObjName ==null)
            return null ;
        TLMsg returnMsg =putMsg(userObjName,createMsg().setAction(USER_GETDATA).setParam( USER_P_DATANAMES,varName));
        if(returnMsg ==null)
            return null ;
        return  returnMsg.getParam(varName);
    }
    protected Map<String,Object> getUserSessionData()
    {
        String userObjName =getUserObjName();
        if(userObjName ==null)
            return null ;
        TLMsg returnMsg =putMsg(userObjName,createMsg().setAction(USER_GETALLDATA));
        if(returnMsg ==null)
            return null ;
        return returnMsg.getArgs();
    }
    protected boolean isRole(String role)
    {
        ArrayList rolesList =getUserRole();
        if(rolesList==null)
        {
            return USER_V_ROLE_GUEST.equals(role);
        }
       return rolesList.contains(role) ;
    }
    protected  void setInInterface(String interfaceName){
        TLMsg msg =createMsg().setAction(WEBCLIENT_SETININTERFACE).setParam("interface",interfaceName);
        String client= getClient();
        if (client == null)          // 无用户/client 上下文：putMsg(null,...) 会在 getModule 里 NPE
            return;
        putMsgIfMissingOk(client,msg);

    }
    protected  void setOutInterface(String outInterfaceName){
        TLMsg msg =createMsg().setAction(WEBCLIENT_SETOUTINTERFACE).setParam("outInterface",outInterfaceName);
        String client= getClient();
        if (client == null)
            return;
        putMsgIfMissingOk(client,msg);

    }
    protected String getUserData(String varname){
        String[] var = new String[1];
        var[0] =varname ;
        TLMsg returnMsg =   putMsgToClient(createMsg().setAction(WEBCLIENT_GETINDATA).setParam(CLIENT_P_VARNAME,var));
        if(returnMsg ==null)
            return null ;
        return (String) returnMsg.getParam(varname);
    }
    protected TLMsg getUserData(String[] varname){
        return  putMsgToClient(createMsg().setAction(WEBCLIENT_GETINDATA).setParam(CLIENT_P_VARNAME,varname));
    }
    protected TLMsg getUserJson(){
        return   putMsgToClient(createMsg().setAction(WEBCLIENT_GETINJSON));
    }
    protected TLMsg getUserData(){
        return   putMsgToClient(createMsg().setAction(WEBCLIENT_GETINDATA));
    }
    protected TLMsg getUserContent(){
        return   putMsgToClient( createMsg().setAction(WEBCLIENT_GETINCONTENT));
    }
    protected LinkedHashMap creatOutData(){
        return  new LinkedHashMap<>();
    }

    protected TLMsg creatOutMsg(){
        return  createMsg().setAction("putOutData");
    }
    protected outData creatOutDataMsg(){
        return  new outData();
    }
    protected outData creatOutDataMsg(String dataId){
        return  new outData(dataId);
    }
    protected TLMsg putContent(String content){
        TLMsg moduleMsg =createMsg().setAction("putContent").setParam("content",content);
        return   putMsgToClient(moduleMsg);
    }
    protected TLMsg putVar(String message,String dataid ){
        outData odata =  creatOutDataMsg(dataid);
        odata.addData("message",message);
        return  putOutData(odata);
    }
    protected TLMsg putOutData(outData outData){
        TLMsg moduleMsg =createMsg().setAction("putOutData").setParam("outData",outData);
        return   putMsgToClient(moduleMsg);
    }
    private TLMsg putMsgToClient(TLMsg msg){
        String client= getClient();
        if (client == null) {        // 无用户/client 上下文（非请求线程/未配置 defaultClientUser）
            putLog("putMsgToClient: 无 client 上下文, 消息被丢弃: " + (msg == null ? "" : msg.getAction()),
                    LogLevel.WARN, "putMsgToClient");
            return null;
        }
        return   putMsgIfMissingOk(client, msg);
    }
    protected String getClient()
    {
        String client = (String) getThreadData("client");
        if(client ==null)
        {
            String userObj =  getUserObjName();
            if (userObj == null)          // 无用户上下文：putMsg(null,...) 会 NPE
                return null;
            TLMsg returnMsg =putMsg(userObj,createMsg().setAction(USER_GETCLIENT));
            if (returnMsg == null)
                return null;
            Object clientObj = returnMsg.getParam(USER_R_CLIENT);
            client = clientObj instanceof String ? (String) clientObj : null;
        }
        return client;
    }
   protected  boolean putFile (String filePath,String fileName){
       File file = new File(filePath);//获取缓存文件
       if(!file.exists()) {
           putLog("putFile: 文件不存在, path:" + filePath, LogLevel.WARN, "putFile");
           return false ;
       }
       InputStream inputStream = null;
       try {
           inputStream = new FileInputStream(file);
       } catch (FileNotFoundException e) {
           putLog("putFile: 无法打开文件, path:" + filePath, LogLevel.WARN, "putFile");
           return  false ;
       }
       return putStream(fileName,inputStream) ;
   }
    /**
     * Content-Disposition 头：filename= 拼写 + RFC 5987 非 ASCII 文件名。
     * URLEncoder 把空格编成 '+'（form 语义），HTTP 头里要转回 %20。
     */
    private String contentDisposition(String type, String fileName) {
        String encoded = fileName == null ? "" : fileName;
        try {
            encoded = URLEncoder.encode(encoded, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException ignored) {
        }
        return type + "; filename=\"" + encoded + "\"; filename*=UTF-8''" + encoded;
    }

    protected boolean putStream(String fileName, InputStream inputStream){
        boolean   ifDo =true ;
        String filetype =StringUtils.substringAfterLast(fileName,".");
        if (filetype == null)             // fileName 为 null 时 substringAfterLast 返回 null
            filetype = "";
        filetype = filetype.toLowerCase(java.util.Locale.ROOT);
        HttpServletResponse response =getResponse();
        if (response == null) {           // 非请求线程/上下文未就绪
            closeQuietly(inputStream);
            return false;
        }
        // available() 只是"当前可无阻塞读取的字节数"，不等于总长度（设置错的 Content-Length 会截断下载）。
        // 只有文件流能拿到准确长度；其他流拿不到总长度就不设 Content-Length，交给容器 chunked
        long length = -1L;
        if (inputStream instanceof FileInputStream) {
            try { length = ((FileInputStream) inputStream).getChannel().size(); }
            catch (IOException ignored) { length = -1L; }
        }
        if (length > 0)
            response.setContentLengthLong(length);
        if(filetype.equals("jpg")||filetype.equals("gif")||filetype.equals("jpeg")||filetype.equals("tif")
                ||filetype.equals("tiff")||filetype.equals("png")||filetype.equals("bmp")){
            // image/jpg、image/tif 不是标准 MIME（标准为 image/jpeg、image/tiff），部分浏览器会改成下载
            String mime;
            if (filetype.equals("jpg") || filetype.equals("jpeg"))
                mime = "image/jpeg";
            else if (filetype.equals("tif") || filetype.equals("tiff"))
                mime = "image/tiff";
            else
                mime = "image/".concat(filetype);
            response.setContentType(mime.concat(";charset=UTF-8"));
            response.setHeader("Content-Disposition", contentDisposition("inline", fileName));
        }
        else if(filetype.equals("js"))
        {
            response.setContentType("application/javascript");
            response.setHeader("Content-Disposition", contentDisposition("inline", fileName));
        }
        else if( filetype.equals("css"))
        {
            response.setContentType("text/css");
            response.setHeader("Content-Disposition", contentDisposition("inline", fileName));
        }
        else
        {
            response.setContentType("application/octet-stream");
            response.setHeader("Content-Disposition", contentDisposition("attachment", fileName));
        }
        ServletOutputStream out= null;
        try {
            out = response.getOutputStream();
        } catch (IOException e) {
            e.printStackTrace();
            closeQuietly(inputStream);
            return false;
        } catch (IllegalStateException e) {
            // 同一响应已经用过 getWriter()（getWriter/getOutputStream 二选一）：
            // 这不是 IO 错误，原 catch 接不住会直接抛到容器
            putLog("putStream: 响应已使用 getWriter(), 不能再取 OutputStream, file:" + fileName,
                    LogLevel.WARN, "putStream");
            closeQuietly(inputStream);
            return false;
        }
        byte[] buf = new byte[64 * 1024];
        int size;
        try {
            while (-1 != (size = inputStream.read(buf, 0, buf.length))) {
                out.write(buf, 0, size);
                // 不要每块 flush：100MB 文件会触发上千次 syscall，吞吐下降一个数量级
            }
            out.flush();
        }catch (Exception e){
            ifDo =false ;
            putLog("putStream: 写出响应失败, file:" + fileName + " err=" + e,
                    LogLevel.WARN, "putStream");
        }
        try {
            out.close();
        } catch (IOException e) {
            putLog("putStream: 关闭输出流失败, file:" + fileName + " err=" + e,
                    LogLevel.WARN, "putStream");
        }
        try {
            inputStream.close();
        } catch (IOException e) {
            putLog("putStream: 关闭输入流失败, file:" + fileName + " err=" + e,
                    LogLevel.WARN, "putStream");
        }
        return ifDo ;
    }

    protected void setThreadData(String varname ,Object value)
    {
        HashMap<String, Object> tlDatas = TLRequestContext.data();
        if (tlDatas != null) {
            tlDatas.put(varname, value);
            return;
        }
        Map<String,HashMap<String ,Object>> threadDatas = (Map<String, HashMap<String, Object>>) getModule("threadDatas");
        if(threadDatas ==null)            // 无请求上下文（非请求线程/模块未注册）：不记录
            return;
        String requestKey = TLRequestContext.mapKey();
        HashMap<String ,Object> datas =threadDatas.get(requestKey);
        if(datas !=null)
           datas.put(varname,value);
        else if (hasRequestContext(requestKey)) {
            // 只有请求线程的条目会由入口在 finally 里清理；非请求线程新建的条目永远不会被清，
            // 一次性线程（每个任务一个新线程）会逐条泄漏，因此不为它们建新条目
            datas =new HashMap<>();
            datas.put(varname,value);
            threadDatas.put(requestKey,datas) ;
        }
    }
    protected void setThreadData(HashMap<String ,Object>inputdatas)
    {
        HashMap<String, Object> tlDatas = TLRequestContext.data();
        if (tlDatas != null) {
            if (inputdatas != null) tlDatas.putAll(inputdatas);
            return;
        }
        String requestKey = TLRequestContext.mapKey();
        Map<String,HashMap<String ,Object>> threadDatas = (Map<String, HashMap<String, Object>>) getModule("threadDatas");
        if(threadDatas ==null)
            return;
        HashMap<String ,Object> datas =threadDatas.get(requestKey);
        if(datas !=null)
            datas.putAll(inputdatas);
        else if (hasRequestContext(requestKey)) {
            datas =new HashMap<>();
            datas.putAll(inputdatas);
            threadDatas.put(requestKey,datas) ;
        }
    }
    /** 当前线程是否是 Servlet 入口登记的请求线程（其 threadDatas 条目由入口统一清理）。 */
    private boolean hasRequestContext(String requestKey) {
        Map<String,HttpServletRequest> requestMap =
                (Map<String, HttpServletRequest>) getModuleInFactory("servletRequest");
        return requestMap != null && requestMap.containsKey(requestKey);
    }
    protected Object getThreadData(String varname)
    {
        HashMap<String, Object> tlDatas = TLRequestContext.data();
        if (tlDatas != null)
            return tlDatas.get(varname);
        String requestKey = TLRequestContext.mapKey();
        Map<String,HashMap<String ,Object>> threadDatas = (Map<String, HashMap<String, Object>>) getModule("threadDatas");
        if(threadDatas ==null)
            return null;
        HashMap<String ,Object> datas =threadDatas.get(requestKey);
        return (datas!=null)? datas.get(varname):null;
    }
    protected void removeThreadData(String varname)
    {
        if (TLRequestContext.data() != null) {
            TLRequestContext.removeData(varname);
            return;
        }
        String requestKey = TLRequestContext.mapKey();
        Map<String,HashMap<String ,Object>> threadDatas = (Map<String, HashMap<String, Object>>) getModule("threadDatas");
        if(threadDatas ==null)
            return;
        HashMap<String ,Object> datas =threadDatas.get(requestKey);
        if(datas != null) datas.remove(varname);
    }
    protected HashMap<String ,Object> getThreadData()
    {
        HashMap<String, Object> tlDatas = TLRequestContext.data();
        if (tlDatas != null)
            return tlDatas;
        String requestKey = TLRequestContext.mapKey();
        Map<String,HashMap<String ,Object>> threadDatas = (Map<String, HashMap<String, Object>>) getModule("threadDatas");
        if(threadDatas ==null)
            return null;
        return  threadDatas.get(requestKey);
    }
    protected  HttpServletResponse getResponse(){
        if (TLRequestContext.data() != null)
            return TLRequestContext.response();
        String requestKey = TLRequestContext.mapKey();
        Map<String,HttpServletResponse>responseMap = (Map<String, HttpServletResponse>) getModuleInFactory("servletResponse");
        if (responseMap ==null)          // 与 getRequest 同款：非请求线程/模块未注册时返回 null
            return null ;
        return responseMap.get(requestKey);
    }
    protected  HttpServletRequest getRequest(){
        if (TLRequestContext.data() != null)
            return TLRequestContext.request();
        String requestKey = TLRequestContext.mapKey();
        Map<String,HttpServletRequest> requestMap = (Map<String, HttpServletRequest>) getModuleInFactory("servletRequest");
        if (requestMap ==null)
            return null ;
        return requestMap.get(requestKey);
    }
    protected  ServletContext getContext(){
        ServletContext servletContext  = (ServletContext)getModuleInFactory("servletContext");
        return servletContext ;
    }
    protected   TLObjectFactory getAppFactory(String filterName){
        ServletContext servletContext =getContext();
        if (servletContext == null) {
            putLog("getAppFactory: servletContext 未注册, filterName:" + filterName,
                    LogLevel.WARN, "getAppFactory");
            return null;
        }
        Object app = servletContext.getAttribute(filterName);
        return app instanceof TLObjectFactory ? (TLObjectFactory) app : null;
    }
    protected   TLBaseModule getAppModule(String module,String filterName){
         TLObjectFactory factory = getAppFactory(filterName);
         if(factory ==null)
             return null ;
          return  (TLBaseModule)factory.getModule(module);
    }
    protected   TLMsg putAppMsg(String module,TLMsg msg ,String appConfPath){
        TLBaseModule moduleObj =getAppModule(module,appConfPath);
        if(moduleObj ==null)
            return  null ;
        return  putMsg(moduleObj,msg) ;
    }
    protected TLMsg putError(String content){
        // error 是可选模块（只用来输出错误提示）：未配置时不能因为一次 404 就 shutdown(-1)
        return putMsgIfMissingOk("error",creatOutMsg().setAction("setError").setParam("content",content));
    }
    /**
     * 发往"配置里可能没配/可能写错名"的模块：模块缺失时返回 null 并打 WARN。
     * 默认 putMsg(moduleName,...) 找不到模块会 moduleFactory.shutdown(-1) 把整个应用退出，
     * 对请求路径上的动态模块名（urlMap 的 destination、输入/输出接口、error 等）过于致命。
     * 使用框架的 IGNOREMODULEISNULL 系统参数（TLAuthModule/TLWSSEOutInterface 对可选模块同款）。
     */
    protected TLMsg putMsgIfMissingOk(String moduleName, TLMsg msg){
        if (moduleName == null || moduleName.isEmpty() || msg == null)
            return null;
        // 不污染调用方 msg：systemArgs 标记放在副本上，调用方可安全复用原消息
        TLMsg sendMsg = createMsg().copyFrom(msg);
        sendMsg.setSystemParam(IGNOREMODULEISNULL, true);
        TLMsg returnMsg = putMsg(moduleName, sendMsg);
        if (returnMsg != null && Boolean.FALSE.equals(returnMsg.getParam(IGNOREMODULEISNULL))) {
            putLog("模块未配置或创建失败（消息已丢弃）: " + moduleName
                    + ", action:" + sendMsg.getAction(), LogLevel.WARN, "putMsgIfMissingOk");
            return null;
        }
        return returnMsg;
    }
    /** 日志摘要脱敏：JSON 字符串值 / 表单 key=value 中的密码、token 等替换为 *** */
    private static final java.util.regex.Pattern SENSITIVE_JSON = java.util.regex.Pattern.compile(
            "(?i)(\"(?:password|passwd|pwd|token|secret|apikey|api_key|authorization|access_token|refresh_token)\"\\s*:\\s*\")([^\"]*)(\")");
    private static final java.util.regex.Pattern SENSITIVE_KV = java.util.regex.Pattern.compile(
            "(?i)((?:password|passwd|pwd|token|secret|apikey|api_key|authorization|access_token|refresh_token)=)([^&\\s]*)");

    /**
     * 日志用的请求体摘要：先脱敏再只保留前 200 字符（登录等请求的完整 body 含明文密码/token，
     * 此前只要 body ≤200 字符就会原样进日志）。
     */
    protected static String bodyExcerpt(String body) {
        if (body == null)
            return "";
        String masked = SENSITIVE_JSON.matcher(body).replaceAll("$1***$3");
        masked = SENSITIVE_KV.matcher(masked).replaceAll("$1***");
        int max = 200;
        if (masked.length() <= max)
            return masked;
        return masked.substring(0, max) + "...(len=" + body.length() + ")";
    }
    private static void closeQuietly(InputStream in) {
        if (in == null)
            return;
        try { in.close(); } catch (IOException ignored) { }
    }
    protected void sendRedirect(String url){
        HttpServletResponse response =getResponse();
        if (response == null) {
            putLog("sendRedirect: 无响应上下文, url:" + url, LogLevel.WARN, "sendRedirect");
            return;
        }
        try {
            response.sendRedirect(url);
        } catch (IOException e) {
            putLog("sendRedirect 失败, url:" + url + " err:" + e.getMessage(),
                    LogLevel.WARN, "sendRedirect");
        }
    }
    protected void sendUrlMap(String url){
        putMsgIfMissingOk("urlMap",createMsg().setAction("doWithUrl").setParam("url",url));
    }
    protected class outData extends TLMsg{
        protected LinkedHashMap<String, Object> outDataMap=new LinkedHashMap<>();
        private int i=1;
        private String dataId;
        public outData(){
            super();
            setParam("outData",outDataMap);

        }
        public outData(String dataId){
            super();
            if(dataId==null)
                dataId="mydata";
            setParam("outData",outDataMap);
            this.dataId=name+"."+dataId;
        }
        public void setDataId(String dataId){
           this.dataId = dataId ;
        }
        public String getDataId(){
            return dataId;
        }
        public outData addData(String varname , Object value )
        {
            outDataMap.put(varname,value);
            return this;
        }
        /**
         * @deprecated 自动编号 key 用「模块名 + 实例内自增 i」生成：不同 outData 实例的
         * 第一个 addData 都是 {@code name1}，同一输出里混用会互相覆盖。请改用
         * {@link #addData(String, Object)} 显式给 key（本仓库已无调用方）。
         */
        @Deprecated
        public outData addData(Object value )
        {
            String varname =name+i;
            outDataMap.put(varname,value);
            i++;
            return this;
        }
        public outData addMapData(Map map )
        {
            outDataMap.putAll(map);
            return this;
        }
    }
}

