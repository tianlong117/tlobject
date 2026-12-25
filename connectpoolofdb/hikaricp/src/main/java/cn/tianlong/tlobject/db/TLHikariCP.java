package cn.tianlong.tlobject.db;


import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.utils.TLMapUtils;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;


/**
 * 创建日期：2018/3/21 on 8:48
 * 描述:
 * 作者:tianlong
 */

public class TLHikariCP extends TLBaseModule implements TLBaseConnectorInterface {
    private HikariDataSource dataSource ;
    public TLHikariCP() {
        super();
    }
    public TLHikariCP(String name ) {
        super(name);
    }
    public TLHikariCP(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }

    @Override
    protected TLBaseModule init() {
        return this ;
    }


    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = null;
        switch (msg.getAction()) {
            case "init":
                init( fromWho,  msg);
                break;
            case DB_GETCONN:
                returnMsg=getConnection( fromWho,  msg);
                break;
            case "getDataSource":
                returnMsg=createMsg().setParam("dataSource",dataSource);
                break;
            default:
                returnMsg=null;
        }
        return returnMsg;
    }
    protected void init(Object fromWho, TLMsg msg) {
        if(!msg.isNull("params"))
            params= (HashMap) msg.getParam("params");
        // 原来此处还有一行无条件 params = msg.getParam("params")，把上面的 if 变成死代码；
        // 且调用方没传 params 时 params 为 null → 紧接着 params.get("dburl") 直接 NPE
        String dburl = params == null ? null : params.get("dburl");
        if (dburl == null || dburl.trim().isEmpty()) {
            putLog("HikariCP 初始化失败：缺少 params 或 dburl", LogLevel.ERROR, "init");
            return;
        }
        // 整个配置构建 + 建池都包在 try 内：driver 缺省/写错、池参数非法、数据库不可达
        // 都可能抛 RuntimeException，不能打断启动或绕过容错（保留已有旧池）
        HikariDataSource newDataSource;
        try {
            HikariConfig cfg = new HikariConfig();
            cfg.setJdbcUrl(dburl.trim());//设置连接字符串
            String driver = params.get("driver");
            if (driver != null && !driver.trim().isEmpty())
                cfg.setDriverClassName(driver.trim());//获取驱动（缺省由 JDBC URL 自动推断）
            cfg.setUsername(params.get("dbuser"));//用户名
            cfg.setPassword(params.get("dbpass"));//密码
            cfg.setPoolName(name);
            cfg.setMaximumPoolSize(intParam(params, "maxPoolSize", 10));
            if (params.get("minIdle") != null)
                cfg.setMinimumIdle(intParam(params, "minIdle", 2));
            if (params.get("connectionTimeout") != null)
                cfg.setConnectionTimeout(longParam(params, "connectionTimeout", 30000L));
            if (params.get("idleTimeout") != null)
                cfg.setIdleTimeout(longParam(params, "idleTimeout", 600000L));
            if (params.get("maxLifetime") != null)
                cfg.setMaxLifetime(longParam(params, "maxLifetime", 1800000L));
            if (params.get("connectionTestQuery") != null)
                cfg.setConnectionTestQuery(params.get("connectionTestQuery"));
            if(params.get("cachePrepStmts")!=null)
               cfg.addDataSourceProperty("cachePrepStmts", TLMapUtils.parseBoolean(params,"cachePrepStmts",false));
            if(params.get("prepStmtCacheSize")!=null)
               cfg.addDataSourceProperty("prepStmtCacheSize", params.get("prepStmtCacheSize"));
            if(params.get("prepStmtCacheSqlLimit")!=null)
                cfg.addDataSourceProperty("prepStmtCacheSqlLimit", params.get("prepStmtCacheSqlLimit"));
            newDataSource = new HikariDataSource(cfg);
        } catch (RuntimeException e) {
            putLog("HikariCP 创建连接池失败（数据库不可达或配置错误）：" + e.getMessage(),
                    LogLevel.ERROR, "init");
            return;
        }
        // 先建新池再替换：重复 init 时旧池必须 close，否则 housekeeping 线程与连接一直留着
        HikariDataSource old = dataSource;
        dataSource = newDataSource;
        if (old != null) {
            try { old.close(); } catch (Exception e) {
                putLog("关闭旧 Hikari 连接池失败: " + e, LogLevel.WARN, "init");
            }
        }
    }

    /** 取整数参数，缺失或非法时用默认值（原来直接 parseInt 会在配置缺项时崩） */
    protected static int intParam(HashMap<String, String> p, String key, int def) {
        String v = p.get(key);
        if (v == null || v.trim().isEmpty())
            return def;
        try { return Integer.parseInt(v.trim()); } catch (NumberFormatException e) { return def; }
    }
    protected static long longParam(HashMap<String, String> p, String key, long def) {
        String v = p.get(key);
        if (v == null || v.trim().isEmpty())
            return def;
        try { return Long.parseLong(v.trim()); } catch (NumberFormatException e) { return def; }
    }
    private TLMsg getConnection(Object fromWho, TLMsg msg) {
        Connection   conn=connect();
        return msg.setParam(DB_R_CONN,conn);
    }

    @Override
    public Connection connect() {
        if (dataSource == null) {          // init 未执行/失败：NPE 会逃出 catch(SQLException)
            putLog("connector 未初始化（dataSource=null）", LogLevel.ERROR, "connect");
            return null;
        }
        try {
            return dataSource.getConnection();
        } catch (SQLException e) {
           // 不再打印 dbuser（敏感信息）；带上 SQLState/errorCode 便于区分"连不上"与"超时"
           putLog("数据库无法连接："+TLBaseConnectorInterface.logSafeDbUrl(params)+" SQLState="+e.getSQLState()+" errorCode="+e.getErrorCode(),LogLevel.ERROR);
            return null;
        }
    }

    @Override
    protected TLMsg destroy(Object fromWho, TLMsg msg) {
        // DataSource 是重量级资源，Hikari 内部有 housekeeping 线程；不 close 会让 JVM 无法退出
        if (dataSource != null) {
            try { dataSource.close(); } catch (Exception e) { putLog("关闭 Hikari 连接池失败: "+e, LogLevel.ERROR, "destroy"); }
            dataSource = null;
        }
        return super.destroy(fromWho, msg);
    }

    @Override
    public void close(Object conn) {
        if (!(conn instanceof Connection))
            return;
        try {
            ((Connection) conn).close();
        } catch (SQLException e) {
            putLog("close 失败: " + e.getMessage(), LogLevel.WARN, "close");
        }
    }
}
