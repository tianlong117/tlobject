package cn.tianlong.java.application.webmanager;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.servletutils.TLWServModule;

import java.util.Map;


public abstract class adminCommon extends TLWServModule {
    final static String M_APPCLIENTAGENT = "appClientAgent";
    protected   String  appFactory ;
    public adminCommon(){
        super();
    }
    public adminCommon(String name ){
        super(name);
    }
    public adminCommon(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }
    protected void initProperty() {
        super.initProperty();
        if(params !=null && params.get("appConfigPath")!=null)
        if(params !=null && params.get("appFactory")!=null)
            appFactory=params.get("appFactory");
    }

    @Override
    protected TLBaseModule init() {
        return this ;
    }

    /** 后台控制器自身登录校验（纵深防御：不依赖 urlMap 是否配了 beforeMsgId） */
    protected boolean checkIfLogin() {
        String userid = getUserid();
        return userid != null && !userid.isEmpty();
    }

    protected TLMsg noLoginResult(TLMsg msg) {
        String action = msg == null ? "noLogin" : msg.getAction();
        return putResultToClient(false, action == null ? "noLogin" : action, "未登录");
    }

    /** DB 调用返回消息的影响行数（缺失/非数字安全回落 0，防拆箱 NPE 掩盖真实错误） */
    protected static int dbResultOf(TLMsg returnMsg) {
        if (returnMsg == null) return 0;
        Object v = returnMsg.getParam(DB_R_RESULT);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v == null) return 0;
        try { return Integer.parseInt(String.valueOf(v).trim()); } catch (Exception e) { return 0; }
    }

    protected void errorInput(Object fromWho, TLMsg msg) {
        String message =(String)msg.getParam("paramName")+"输入错误 :"+msg.getParam("message");
        outData outData =creatOutDataMsg("errorInput");
        outData.addData("code","1");
        outData.addData("message",message);
        putOutData(outData);
    }
    protected TLMsg putResultToClient(int result ,String action){
        boolean resultBoolen =(result >=1 )?true : false ;
        return putResultToClient(resultBoolen,action);
    }
    protected TLMsg putResultToClient(boolean result ,String action){

        return  putResultToClient(result , action,null) ;
    }
    protected TLMsg putResultToClient(boolean result ,String action,String message ,Map<String,Object> data){
        outData outData =creatOutDataMsg(action);
        String code ;
        if(result){
            code ="0";
            message=(message!=null)? message:"操作成功";
        }
        else {
            code ="1";
            message=(message!=null)? message:"操作失败";
        }
        outData.addData("code",code);
        outData.addData("message", message);
        if(data!=null)
            outData.addData("data", data);
        putOutData(outData);
        return createMsg().setParam(RESULT,result).setParam("action",action) ;
    }

    protected TLMsg putResultToClient(boolean result ,String action,String  message){
      return putResultToClient( result ,action, message ,null) ;
    }
    protected TLBaseModule getAppfactory(){
        TLBaseModule factory = moduleFactory.getFactory(appFactory);
        if(factory ==null)
        {
            factory =  getAppFactory(appFactory);
            if(factory !=null)
            {
                moduleFactory.addFactory(appFactory,factory);
                Map<String,TLBaseModule> factorys =  moduleFactory.getFactorys();
                if(!factorys.isEmpty()){
                    for(String factoryName :factorys.keySet()){
                        TLObjectFactory sonfactory = (TLObjectFactory) factorys.get(factoryName);
                        sonfactory.addFactory(appFactory,factory);
                    }
                }
                return factory ;
            }
            else
                return null ;
        }
        return factory ;
    }
    protected String selectModule(String moduleName){
        TLBaseModule factory;
        if(params.get("loadAppModule")!=null && Boolean.parseBoolean(params.get("loadAppModule"))==true && appFactory !=null)
        {
            factory = moduleFactory.getFactory(appFactory);
            if(factory ==null)
            {
                factory =  getAppFactory(appFactory);
                if(factory !=null)
                {
                    moduleFactory.addFactory(appFactory,factory);
                    return moduleName ;
                }
                else
                    return null ;
            }
            else
                return moduleName ;
        }
        else
            return moduleName;
    }

    protected String getAppParams(String paramName){
        // appClientAgent 不处理 MODULE_GETPARAM（checkMsgAction 恒返回 null）——直接读其参数。
        // 此前 putMsg 返回 null 后 returnMsg.getParam 必 NPE（loadAppUrls 一调用就崩）。
        Object m = getModule(M_APPCLIENTAGENT);
        if (!(m instanceof appClientAgent)) return null;
        appClientAgent agent = (appClientAgent) m;
        if ("appConfigPath".equals(paramName)) return agent.getAppConfigPath();
        if ("urlMapconfigfile".equals(paramName)) return agent.getUrlMapconfigfile();
        return null;
    }
    protected TLMsg putCmdtoModule(String moduleName, String cmd ,String moduleIn,Boolean waitServerReturn ) {
        if(moduleIn==null)
            moduleIn ="factory" ;
        TLMsg msg = createMsg().setAction(cmd).setParam("waitServerReturn",waitServerReturn);
        return putMsgToModule(moduleName,msg,moduleIn);
    }
    public TLMsg putMsgToModule(String moduleName,TLMsg msg,String moduleIn){
        if(moduleIn==null)
            moduleIn ="factory";
        if(moduleIn.equals("factory"))
        {
            msg.removeParam("waitServerReturn");
            return putMsg(moduleName,msg);
        }
        else  if(moduleIn.equals("app"))
            return   putToApp(moduleName,msg);
        else {
            moduleName=moduleName+"@"+moduleIn;
            return   putToApp(moduleName,msg);
        }
    }
    protected TLMsg putToApp(String moduleName,TLMsg msg){
       appClientAgent appClientAgent = (appClientAgent) getModule(M_APPCLIENTAGENT);
       return appClientAgent.putToApp(moduleName,msg);
    }
    protected TLMsg putToAppFactory(String moduleName,TLMsg msg){
        appClientAgent appClientAgent = (appClientAgent) getModule(M_APPCLIENTAGENT);
        return appClientAgent.putToAppFactory(moduleName,msg);
    }
    protected TLMsg putToAllServer(String moduleName,TLMsg msg){
        appClientAgent appClientAgent = (appClientAgent) getModule(M_APPCLIENTAGENT);
        return appClientAgent.putToAllServer(moduleName,msg);
    }
    protected TLMsg putToServer(String moduleName,String server ,TLMsg msg){
        appClientAgent appClientAgent = (appClientAgent) getModule(M_APPCLIENTAGENT);
        return appClientAgent.putToServer(moduleName,server,msg);
    }
}
