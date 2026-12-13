package cn.tianlong.tlobject.modules;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

/**
 * 创建日期：2018/4/23 on 21:00
 * 描述:
 * 作者:tianlong
 */
/**
 * 历史模块：曾用于"模块创立时动态加入 before/after msgTable"的监控。
 *
 * <p>2026-12-13：原实现依赖工厂 getModule 返回消息上的 {@code new} 参数（只在新建实例时
 * 为真），但全工程从未有任何代码设置该参数，钩子因此永远不会安装——整段逻辑是不可能
 * 触发的死代码。该监控能力按计划移除，模块仅保留类壳以兼容既有配置声明。</p>
 */
public  class TLABMsgTableAdd extends TLBaseModule {

    public TLABMsgTableAdd(String name ){
        super(name);
    }
    public TLABMsgTableAdd(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }
    @Override
    protected TLBaseModule init() {
        return  this ;
    }
    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        return null;
    }
}
