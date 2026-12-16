package cn.tianlong.tlobject.servletutils;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.modules.TLBaseSessionData;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import javax.servlet.ServletContext;

/**
 * 创建日期：${Date}${time}
 * 描述:
 * 作者:tianlong
 */
public class TLWModuleInContext extends TLBaseSessionData {
    protected ServletContext servletContext;
    public TLWModuleInContext(){
        super();
    }
    public TLWModuleInContext(String name ){
        super(name);
    }
    public TLWModuleInContext(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }


    @Override
    protected TLBaseModule init() {
        servletContext= (ServletContext) getModuleFromFactory("servletContext");
        if (servletContext == null)
            putLog("servletContext 未注册，TLWModuleInContext 的 set/get/delete 将无法工作",
                    cn.tianlong.tlobject.modules.LogLevel.ERROR, "init");
        return this ;
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        return null;
    }

    @Override
    protected TLMsg deleteSessionData(Object fromWho, TLMsg msg) {
        String key = (String) msg.getParam("key");
        if(key !=null && servletContext !=null)
            servletContext.removeAttribute(key);
        return null;
    }

    @Override
    protected TLMsg putSessionData(Object fromWho, TLMsg msg) {
        String key = (String) msg.getParam("key");
        Object value =msg.getParam("value") ;
        if(key !=null && servletContext !=null)
        {
            // ServletContext.setAttribute(key, null) 语义即移除属性
            if (value == null)
                servletContext.removeAttribute(key);
            else
                servletContext.setAttribute(key,value);
        }
        return null;
    }

    @Override
    protected TLMsg getSessionData(Object fromWho, TLMsg msg) {
        String key = (String) msg.getParam("key");
        if(key !=null && servletContext !=null)
        {
            Object value =servletContext.getAttribute(key);
            return createMsg().setParam("value",value);
        }
        return null;
    }




}
