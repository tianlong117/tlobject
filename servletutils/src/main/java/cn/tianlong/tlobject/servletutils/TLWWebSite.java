package cn.tianlong.tlobject.servletutils;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.utils.TLDataUtils;

import javax.servlet.http.HttpServletRequest;

/**
 * 创建日期：${Date}${time}
 * 描述:
 * 作者:tianlong
 */
public class TLWWebSite extends TLWServModule{
    protected volatile boolean ifOpen=true ;
    private String[] prohibitIp;
    private String[] permitIp;
    private String[] serverName;
    public TLWWebSite(){
        super();
    }
    public TLWWebSite(String name ){
        super(name);
    }
    public TLWWebSite(String name ,TLObjectFactory modulefactory){
        super(name,modulefactory);
    }

    @Override
    protected void setModuleParams()
    {
        if(params !=null)
        {
            if(params.get("prohibitIp") !=null && !params.get("prohibitIp").isEmpty())
                prohibitIp =TLDataUtils.splitStrToArray(params.get("prohibitIp"),";");
            if(params.get("permitIp") !=null && !params.get("permitIp").isEmpty())
                permitIp = TLDataUtils.splitStrToArray(params.get("permitIp"),";");
            if(params.get("serverName") !=null && !params.get("serverName").isEmpty())
                serverName = TLDataUtils.splitStrToArray(params.get("serverName"),";");
            if(params.get("status")!=null){
                if("on".equalsIgnoreCase(String.valueOf(params.get("status")).trim()))
                    ifOpen = true ;
                else
                    ifOpen = false ;
            }
        }
    }
    @Override
    protected TLBaseModule init() {
        return this ;
    }
    @Override
    public TLMsg getMsg(Object fromWho, TLMsg msg) {
        return  runAction(fromWho,msg);
    }
    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg=null;
        switch (msg.getAction()) {
            case "setup":
                returnMsg=setup(fromWho,msg);
                break;
            case "stop":
                stop(fromWho,msg);
                break;
            default:                ;
        }
        return returnMsg ;
    }

    private void stop(Object fromWho, TLMsg msg) {
        ifOpen =false ;
    }

    private TLMsg setup(Object fromWho, TLMsg msg) {
        // 非请求线程/上下文未就绪时 getRequest() 为 null：需要 IP 判断时按安全侧拒绝
        HttpServletRequest request = getRequest();

        if(prohibitIp !=null )
        {
            if(request == null)
            {
                putError("无法获取请求上下文");
                return  createMsg().setSystemParam(MODULE_DONEXTMSG,false);
            }
            if(checkIp(prohibitIp,request.getRemoteAddr())==true)
            {
                putError("ip禁止");
                return  createMsg().setSystemParam(MODULE_DONEXTMSG,false);
            }
        }
        if(serverName!=null )
        {
            if(request == null)
            {
                putError("无法获取请求上下文");
                return  createMsg().setSystemParam(MODULE_DONEXTMSG,false);
            }
            String server =request.getServerName();
            boolean isServerName =false;
            for(int i=0;i<serverName.length;i++)
            {
                if(serverName[i].equals(server))
                {
                    isServerName =true ;
                    break;
                }
            }
            if(isServerName == false)
            {
                putError("server名字错误");
                return  createMsg().setSystemParam(MODULE_DONEXTMSG,false);
            }
        }
        if(ifOpen ==false)
        {
            if(permitIp !=null)
            {
                if(request == null)
                {
                    putError("无法获取请求上下文");
                    return  createMsg().setSystemParam(MODULE_DONEXTMSG,false);
                }
                if(checkIp(permitIp,request.getRemoteAddr())==false)
                {
                    putError("服务关闭");
                    return  createMsg().setSystemParam(MODULE_DONEXTMSG,false);
                }
            }
            else
            {
                // 原实现只返回 DONEXTMSG=false，不给用户任何提示（空响应）
                putError("服务关闭");
                return  createMsg().setSystemParam(MODULE_DONEXTMSG,false);
            }
        }
        return null ;
    }
    private boolean checkIp(String[] iptables ,String ip){
        if (iptables == null || ip == null || ip.isEmpty())
            return false;
        for(int i=0;i<iptables.length;i++)
        {
            if (iptables[i] == null)
                continue;
            int index =iptables[i].indexOf("*");
            if(index <0)
            {
                if(iptables[i].equals(ip))
                    return true ;
            }
            else{
                String subiptable = index > 0 ? iptables[i].substring(0, index) : "";
                // 空前缀（"*"）表示任意 IP；前缀模式要求 ip 足够长且前缀一致（空 ip 已在入口拒绝）
                String subip = index > 0 && ip.length() >= index ? ip.substring(0, index) : "";
                if(subiptable.equals(subip))
                    return true ;
            }
        }
        return false;
    }
}
