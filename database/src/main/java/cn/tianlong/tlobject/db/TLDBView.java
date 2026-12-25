package cn.tianlong.tlobject.db;


import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import org.apache.commons.dbutils.QueryRunner;
import org.apache.commons.dbutils.ResultSetHandler;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;

import static cn.tianlong.tlobject.db.TLDatabase.getResultSetHandler;


/**
 * 创建日期：2018/3/21 on 8:48
 * 描述:
 * 作者:tianlong
 */

public class TLDBView extends TLTable {

    private String sql ;
    /** 运行期由 replaceSql 改写、query 读取：多线程并发访问需可见性 */
    private volatile String runSql ;
    private TLDatabase.RESULT_TYPE resultType;

    public TLDBView() {
        super();
    }
    public TLDBView(String name ) {
        super(name);
    }
    public TLDBView(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }

    @Override
    protected void initProperty()  {
        super.initProperty();
        sql= params.get("sql");
        runSql =sql ;
        params.put("connOnDB","false");
        if(params.get("resultType")==null)
            resultType=TLDatabase.RESULT_TYPE.MAPLIST;
        else
            resultType =TLDatabase.RESULT_TYPE.valueOf(params.get("resultType").toUpperCase());
    }
    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = null;
        switch (msg.getAction()) {
            case DB_QUERY:
                returnMsg =  query( fromWho,  msg);
                break;
            case DB_SETSQL:
              setSql( fromWho,  msg);
                break;
            case DB_GETSQL:
                returnMsg =getSql( fromWho,  msg);
                break;
            case DB_REPLACESQL:
                replaceSql( fromWho,  msg);
                break;
            default:
                returnMsg=null;
        }
        return returnMsg;
    }

    /** 替换视图 SQL 中的 [SQL] 占位。runSql 是实例级状态：并发写入互相覆盖属已知边界。 */
    private synchronized void replaceSql(Object fromWho, TLMsg msg) {
        Object part = msg.getParam(DB_P_SQL);
        if (sql == null || part == null) {      // String.replace(target, null) 会 NPE
            putLog("replaceSql: sql 或参数为空，忽略替换", LogLevel.WARN, "replaceSql");
            return;
        }
        runSql = sql.replace("[SQL]", (CharSequence) part);
    }

    private TLMsg getSql(Object fromWho, TLMsg msg) {
        return  createMsg().setParam(DB_P_SQL,sql) ;
    }

    private synchronized void setSql(Object fromWho, TLMsg msg) {
        sql= (String) msg.getParam(DB_P_SQL);
        runSql =sql ;
    }
    @Override
    protected TLMsg query(Object fromWho, TLMsg msg) {
        // 调用方显式传入 SQL/结果类型时尊重调用方；未传才用视图默认（旧实现无条件覆盖）
        if (msg.getParam(DB_P_SQL) == null) {
            Object condObj = msg.getParam(DB_P_SQLCONDITION);
            Object paramsObj = msg.getParam(DB_P_PARAMS);
            TLDBSqlCondition cond = null;
            if (condObj instanceof TLDBSqlCondition) {
                cond = (TLDBSqlCondition) condObj;
            } else if (paramsObj instanceof java.util.Map && !((java.util.Map<?, ?>) paramsObj).isEmpty()) {
                // 与 TLTable 同口径：Map 参数按等值条件生成
                LinkedHashMap<String, Object> snap = new LinkedHashMap<>();
                for (java.util.Map.Entry<?, ?> e : ((java.util.Map<?, ?>) paramsObj).entrySet())
                    snap.put(e.getKey() == null ? null : String.valueOf(e.getKey()), e.getValue());
                cond = TLDBUtils.makeSqlCondition(snap);
            }
            if (cond != null) {
                // 视图 SQL 包成子查询再加条件：直接注入视图 SQL 会走 TLTable 的"显式 SQL"分支，
                // 调用方传的 sqlCondition/DB_P_PARAMS 被静默丢弃（返回未过滤全量数据）
                String condSql = cond.getSqlCondition();
                if (condSql != null && !condSql.trim().isEmpty()) {
                    msg.setParam(DB_P_SQL, "select * from (" + runSql + ") tlview where " + condSql);
                    msg.setParam(DB_P_PARAMS, cond.getSqlParam());
                    msg.removeParam(DB_P_SQLCONDITION);
                } else {
                    msg.setParam(DB_P_SQL, runSql);
                }
            } else {
                msg.setParam(DB_P_SQL, runSql);
            }
        }
        if (msg.getParam(DB_P_RESULTTYPE) == null)
            msg.setParam(DB_P_RESULTTYPE,resultType);
        if(ifCache)
        {
            String cacheName=(params.get(DB_P_CACHENAME)!=null)? params.get(DB_P_CACHENAME) :name;
            msg.setParam(DB_P_CACHENAME,cacheName);
        }
        return super.query(fromWho,msg);
    }
}
