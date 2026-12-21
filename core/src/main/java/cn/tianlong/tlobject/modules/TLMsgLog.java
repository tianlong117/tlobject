package cn.tianlong.tlobject.modules;

import cn.tianlong.tlobject.base.*;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * 创建日期：2018/4/23 on 21:00
 * 描述:
 * 作者:tianlong
 */
/**
 监控msg处理
 */
public  class TLMsgLog extends TLBaseModule {

    public TLMsgLog(String name ){
        super(name);
    }
    public TLMsgLog(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }
    @Override
    protected TLBaseModule init() {
        return this ;
    }
    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg=null;
        switch (msg.getAction()) {
            case "startLog":
                returnMsg=startLog(fromWho,msg);
                break;
            case "transferLog":
                returnMsg=transferLog(fromWho,msg);
                break;
            case "addLogModule" :
                returnMsg=addLogModule(fromWho,msg);
                break;
            default:
        }
        return returnMsg;
    }

    protected TLMsg transferLog(Object fromWho, TLMsg msg) {
        TLMsg  domsg = (TLMsg) msg.getSystemParam(DOWITHMSG);
        if (domsg == null) {
            // 直接调用（非 before/after 钩子）时没有 DOWITHMSG；此前会 NPE
            putLog("transferLog: missing DOWITHMSG, skip",LogLevel.WARN,"transferLog");
            return null;
        }
        TLMsg  transferMsg = (TLMsg) domsg.getParam("msg");
        String transferMsgstr=msgToStr(transferMsg);
        LocalDate today = LocalDate.now();
        LocalTime now = LocalTime.now().withNano(0);
        putLog(today.toString()+" "+now.toString()+" "+"传输消息"+":"+transferMsgstr ,LogLevel.DEBUG,"transferLog");
        // 钩子必须返回 null：doMsgList 以非 null 返回作为动作的最终返回值，
        // 返回 domsg 会把被拦截动作的真实结果覆盖掉
        return null;
    }

    protected TLMsg addLogModule(Object fromWho, TLMsg msg) {
        Object typeObj = msg == null ? null : msg.getParam("type");
        Object logModuleObj = msg == null ? null : msg.getParam("logModule");
        Object mactionObj = msg == null ? null : msg.getParam("maction");
        if (!(typeObj instanceof String) || ((String) typeObj).isEmpty()
                || !(logModuleObj instanceof String) || ((String) logModuleObj).isEmpty()
                || mactionObj == null) {
            putLog(name + " addLogModule 缺少参数或类型错误（type/logModule 需为 String，maction 必填）",
                    LogLevel.WARN, "addLogModule");
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "type/logModule/maction required");
        }
        String type = (String) typeObj;
        String logModule = (String) logModuleObj;
        TLMsg logmsg=new TLMsg().setDestination(name)
                .setAction("startLog");
        TLMsg addmsg=createMsg().setAction(type).setParam("action",mactionObj)
                .setParam("msg",logmsg);   //动态添加aftertable
        // 日志模块缺失只告警跳过，不能走 putMsg -> shutdown(-1) 打停应用
        addmsg.setSystemParam(IGNOREMODULEISNULL, true);
        TLMsg r = putMsg(logModule, addmsg);
        if (r != null && Boolean.FALSE.equals(r.getParam(IGNOREMODULEISNULL))) {
            putLog(name + " addLogModule: 日志模块不存在: " + logModule, LogLevel.WARN, "addLogModule");
            return createMsg().setParam(RESULT, false).setParam("error", "logModule not found: " + logModule);
        }
        putLog("监听 :"+logModule+"->"+mactionObj,LogLevel.DEBUG);
        return addmsg;
    }
    protected TLMsg startLog(Object fromWho, TLMsg msg) {
        TLMsg  domsg = (TLMsg) msg.getSystemParam(DOWITHMSG);
        TLMsg  returnMsg = (TLMsg) msg.getSystemParam(PRERESULT);
        TLMsg  netxMsg =  msg.getNextMsg();
        String domsgStr=msgToStr(domsg);
        String netxMsgstr=msgToStr(netxMsg);
        String returnMsgstr=msgToStr(returnMsg);
        LocalDate today = LocalDate.now();
        LocalTime now = LocalTime.now().withNano(0);
        putLog(today.toString()+" "+now.toString()+" "+"执行消息"+":"+domsgStr ,LogLevel.DEBUG);
        putLog(today.toString()+" "+now.toString()+" "+"nextMsg"+":"+netxMsgstr ,LogLevel.DEBUG);
        putLog("       返回消息"+":"+returnMsgstr,LogLevel.DEBUG);
        // 同上：日志钩子不得覆盖被拦截动作的真实返回
        return null;
    }
    private String msgToStr(TLMsg msg){
        return msgToStr(msg, Collections.newSetFromMap(new IdentityHashMap<TLMsg, Boolean>()));
    }

    private String msgToStr(TLMsg msg, Set<TLMsg> visited){
        if(msg ==null ||(msg instanceof  TLMsg)==false)
            return "";
        // args 里嵌套 TLMsg 互相引用时防无限递归 StackOverflow（与 TLMsgUtils.msgToStr 同口径）
        if (!visited.add(msg))
            return "[循环引用消息]";
        StringBuffer logBuffer = new StringBuffer();
        logBuffer.append(" 当前对象: ");
        logBuffer.append(msg.getNowObject());
        logBuffer.append(" 当前动作: ");
        logBuffer.append(msg.getAction());
        logBuffer.append(" 消息源: ");
        logBuffer.append(msg.getSource());
        logBuffer.append(" 消息目的: ");
        logBuffer.append(msg.getDestination());
        logBuffer.append(" 上一个处理对象: ");
        logBuffer.append(msg.getPrevious());
        logBuffer.append(" 参数： ");
        HashMap<String ,Object> args=msg.getArgs();
        if (args == null || args.isEmpty())
            return logBuffer.toString();          // 无参消息 args 为 null，直接返回已拼接部分
        for (String key : args.keySet()) {
            if(args.get(key) instanceof  String)
            {
                String content=(String)args.get(key);
                if(content.length()>50)
                    content=content.substring(0,20)+"....";
                logBuffer.append(key);
                logBuffer.append(":");
                logBuffer.append(content);
                logBuffer.append(";");
            }
            else if(args.get(key) instanceof  TLMsg) {
                logBuffer.append(key);
                logBuffer.append(":参数消息 ");
                logBuffer.append(msgToStr((TLMsg) args.get(key), visited));
            }
            else {
                logBuffer.append(key);
                logBuffer.append(":非字符串 ");
            }
        }
        return   logBuffer.toString();
    }
}
