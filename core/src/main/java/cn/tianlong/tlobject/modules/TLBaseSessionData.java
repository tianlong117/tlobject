package cn.tianlong.tlobject.modules;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

/**
 * 创建日期：${Date}${time}
 * 描述:
 * 作者:tianlong
 */
public abstract class TLBaseSessionData extends TLBaseModule {
    public TLBaseSessionData() {
        super();
    }
    public TLBaseSessionData(String name ) {
        super(name);
    }
    public TLBaseSessionData(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }

    @Override
    protected TLBaseModule init() {
        return this ;
    }

    @Override
    public TLMsg getMsg(Object fromWho, TLMsg msg) {
        TLMsg returnMsg;
        // 只带 msgId / 无 action 的消息交给基类（checkMsgId/defaultAction），switch(null) 会 NPE
        String action = msg.getAction() == null ? "" : msg.getAction();
        switch (action) {
            case "get":
                returnMsg=getSessionData( fromWho,  msg);
                break;
            case "put":
                returnMsg=putSessionData( fromWho,  msg);
                break;
            case "delete":
                returnMsg=deleteSessionData( fromWho,  msg);
                break;
            default:
                // 其余动作（含框架动作 destroy/setParam/reloadConfig 与子类业务动作）走基类，
                // 才能享受 runAction 分发与 before/after/msgTable；此前直接 checkMsgAction
                // 会让所有框架动作对会话数据模块失效
                returnMsg=super.getMsg(fromWho,msg);
        }
        return returnMsg;
    }

    protected abstract TLMsg deleteSessionData(Object fromWho, TLMsg msg);

    protected abstract TLMsg putSessionData(Object fromWho, TLMsg msg);

    protected abstract TLMsg getSessionData(Object fromWho, TLMsg msg);

}
