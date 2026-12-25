package cn.tianlong.tlobject.db;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

/**
 * 创建日期：2018/3/21 on 8:48
 * 描述:
 * 作者:tianlong
 */

public abstract class TLDBTrigger extends TLBaseModule {
    protected String tableName ;
    protected String database ;
    public TLDBTrigger() {
        super();
    }
    public TLDBTrigger(String name ) {
        super(name);
    }
    public TLDBTrigger(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
        autoConfig=false ;
    }
    @Override
    protected void initProperty() {
        // 缩进曾导致 database 的读取落在 if(params != null) 之外：params 为 null 时 NPE
        if(params !=null ) {
            if( params.get("tableName")!=null && !params.get("tableName").isEmpty())
               tableName=params.get("tableName");
            if( params.get("database")!=null && !params.get("database").isEmpty())
              database=params.get("database");
        }
    }
    @Override
    protected TLBaseModule init() {
        return this ;
    }

    protected TLBaseDataUnit getTable(String tableName){
         String mtable ="table_"+tableName;
        if (modules.get(mtable) != null)
            return (TLBaseDataUnit) modules.get(mtable);
        TLMsg tmsg = createMsg().setAction(DB_GETTABLE).setParam(DB_P_TABLENAME,tableName);
        TLMsg returnmsg=putMsg(database,tmsg);
        // putMsg 返回 null 时不能解引用；tb 为 null 也不能放进 modules（CHM 禁 null）
        TLBaseDataUnit tb = (returnmsg == null) ? null
                : (TLBaseDataUnit) returnmsg.getParam(TLObjectFactory.FACTORY_R_MODULEINSTANCE);
        if (tb != null)
            modules.put(mtable,tb);
        return tb;
    }
    protected TLBaseDataUnit getTableForCopy(String tableName ,String copyTable){
        String mtable ="table_"+tableName;
        if (modules.get(mtable) != null)
            return (TLBaseDataUnit) modules.get(mtable);
        TLMsg tmsg = createMsg().setAction(DB_GETTABLE).setParam(DB_P_TABLENAME,tableName).setParam(DB_P_COPYTABLE,copyTable);
        TLMsg returnmsg=putMsg(database,tmsg);
        TLBaseDataUnit tb = (returnmsg == null) ? null
                : (TLBaseDataUnit) returnmsg.getParam(TLObjectFactory.FACTORY_R_MODULEINSTANCE);
        if (tb != null)
            modules.put(mtable,tb);
        return tb;
    }
    protected TLMsg changeTable(String table, TLMsg msg) {
        if(table==null || table.isEmpty())
            return null;
        TLBaseDataUnit tb=getTable(table);
        if (tb == null) {
            // 表不存在：不能 putMsg(null,...)（NPE / 消息回流自身）
            putLog("changeTable: 目标表不存在: " + table, LogLevel.ERROR, "changeTable");
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "table not found: " + table)
                    .setSystemParam(MODULE_DONEXTMSG, false);
        }
        TLMsg returnmsg=putMsg(tb, msg);
        if(returnmsg!=null)
          return returnmsg.setSystemParam(MODULE_DONEXTMSG,false);
        else
            return createMsg().setSystemParam(MODULE_DONEXTMSG,false);
    }
    protected TLMsg changeTable(TLBaseDataUnit table, TLMsg msg) {
        if (table == null) {
            putLog("changeTable: 目标表为 null", LogLevel.ERROR, "changeTable");
            return createMsg().setParam(RESULT, false).setSystemParam(MODULE_DONEXTMSG, false);
        }
        TLMsg returnmsg=putMsg(table, msg);
        if(returnmsg!=null)
            return returnmsg.setSystemParam(MODULE_DONEXTMSG,false);
        else
            return createMsg().setSystemParam(MODULE_DONEXTMSG,false);
    }
}
