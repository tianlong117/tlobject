package cn.tianlong.tlobject.db;


import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;


/**
 * SQLite database connector. Based on sqlite-jdbc, uses SQLiteDataSource.
 * SQLite is a file-based database, no connection pool needed.
 * Supports SQLite pragma configuration via params.
 *
 * Required param:
 *   dburl - JDBC URL, e.g. "jdbc:sqlite:/path/to/db.sqlite" or "jdbc:sqlite::memory:"
 *
 * Optional params (SQLite pragmas):
 *   dateClass  - "text" (default) / "integer" / "real"
 *   journalMode - WAL / DELETE / TRUNCATE / PERSIST / MEMORY / OFF
 *   synchronous - OFF / NORMAL / FULL / EXTRA
 *   foreignKeys - ON / OFF
 *   busyTimeout - lock wait timeout in milliseconds
 *   cacheSize   - cache page count (negative means KB), e.g. "-2000"
 *   tempStore   - DEFAULT / FILE / MEMORY
 *   lockingMode - NORMAL / EXCLUSIVE
 *   caseSensitiveLike - true / false
 *
 * @author tianlong
 * @date 2026/7/12
 */

public class TLSQLiteConnect extends TLBaseModule implements TLBaseConnectorInterface {

    private SQLiteDataSource dataSource;
    /**
     * :memory: 库的守护连接：jdbc:sqlite::memory: 每条连接各自是独立空库，
     * 改写成 SQLite 共享内存 URI（file:xxx?mode=memory&cache=shared）并持有一条不关闭的
     * 连接保活，库内数据才在多条连接（每次操作新开连接）之间可见、关闭后不丢。
     * 注意：共享内存库是进程级的，connector 实例名决定库名（同实例复用）。
     */
    private Connection memoryKeeper;

    public TLSQLiteConnect() {
        super();
    }

    public TLSQLiteConnect(String name) {
        super(name);
    }

    public TLSQLiteConnect(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }

    @Override
    protected TLBaseModule init() {
        return this;
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = null;
        switch (msg.getAction()) {
            case "init":
                init(fromWho, msg);
                break;
            case DB_GETCONN:
                returnMsg = getConnection(fromWho, msg);
                break;
            case "getDataSource":
                returnMsg = createMsg().setParam("dataSource", dataSource);
                break;
            default:
                returnMsg = null;
        }
        return returnMsg;
    }

    @SuppressWarnings("unchecked")
    protected void init(Object fromWho, TLMsg msg) {
        if (!msg.isNull("params"))
            params = (HashMap<String, String>) msg.getParam("params");

        // params 为 null 时下面直接解引用会 NPE（与 HikariCP/c3p0 同款问题）
        if (params == null) {
            putLog("SQLite connect failed: missing params", LogLevel.ERROR);
            return;
        }
        String dburl = params.get("dburl");
        if (dburl == null || dburl.isEmpty()) {
            putLog("SQLite connect failed: missing dburl param", LogLevel.ERROR);
            return;
        }

        SQLiteConfig config = new SQLiteConfig();

        // Date class: text (default), integer, or real
        String dateClass = params.getOrDefault("dateClass", "text");
        config.setDateClass(dateClass.toLowerCase());

        // Apply pragma settings
        applyPragma(config, params);

        // Build DataSource
        String effectiveUrl = dburl.trim();
        boolean anonymousMemory = effectiveUrl.equalsIgnoreCase("jdbc:sqlite::memory:");
        if (anonymousMemory) {
            // 匿名 :memory: 每连接独立库：改为命名共享内存库 + 守护连接，否则写入另一连接看不到
            String memName = "tlobject_mem_" + Integer.toHexString(name.hashCode())
                    + "_" + Integer.toHexString(System.identityHashCode(this));
            effectiveUrl = "jdbc:sqlite:file:" + memName + "?mode=memory&cache=shared";
        }
        closeMemoryKeeper();
        dataSource = new SQLiteDataSource(config);
        dataSource.setUrl(effectiveUrl);
        if (anonymousMemory) {
            try {
                memoryKeeper = dataSource.getConnection();
            } catch (SQLException e) {
                putLog("SQLite 共享内存库守护连接创建失败: " + e.getMessage(), LogLevel.ERROR, "init");
            }
        }

        putLog("SQLite DataSource initialized: " + dburl
                + (anonymousMemory ? " -> " + effectiveUrl : ""), LogLevel.INFO);
    }

    private void closeMemoryKeeper() {
        if (memoryKeeper != null) {
            try { memoryKeeper.close(); } catch (SQLException ignored) { }
            memoryKeeper = null;
        }
    }

    @Override
    protected TLMsg destroy(Object fromWho, TLMsg msg) {
        closeMemoryKeeper();
        return super.destroy(fromWho, msg);
    }

    /**
     * Apply SQLite pragma settings from params to SQLiteConfig.
     */
    private void applyPragma(SQLiteConfig config, HashMap<String, String> params) {
        // Journal Mode
        String journalMode = params.get("journalMode");
        if (journalMode != null) {
            try {
                SQLiteConfig.JournalMode mode = SQLiteConfig.JournalMode.valueOf(journalMode.toUpperCase());
                config.setJournalMode(mode);
            } catch (IllegalArgumentException e) {
                putLog("Invalid journalMode: " + journalMode, LogLevel.WARN);
            }
        }

        // Synchronous
        String synchronous = params.get("synchronous");
        if (synchronous != null) {
            try {
                SQLiteConfig.SynchronousMode mode = SQLiteConfig.SynchronousMode.valueOf(synchronous.toUpperCase());
                config.setSynchronous(mode);
            } catch (IllegalArgumentException e) {
                putLog("Invalid synchronous: " + synchronous, LogLevel.WARN);
            }
        }

        // Foreign Keys
        String foreignKeys = params.get("foreignKeys");
        if (foreignKeys != null) {
            config.enforceForeignKeys("ON".equalsIgnoreCase(foreignKeys) || "true".equalsIgnoreCase(foreignKeys));
        }

        // Busy Timeout (ms)
        String busyTimeout = params.get("busyTimeout");
        if (busyTimeout != null) {
            try {
                config.setBusyTimeout(Integer.parseInt(busyTimeout));
            } catch (NumberFormatException e) {
                putLog("Invalid busyTimeout: " + busyTimeout, LogLevel.WARN);
            }
        }

        // Cache Size
        String cacheSize = params.get("cacheSize");
        if (cacheSize != null) {
            try {
                config.setCacheSize(Integer.parseInt(cacheSize));
            } catch (NumberFormatException e) {
                putLog("Invalid cacheSize: " + cacheSize, LogLevel.WARN);
            }
        }

        // Temp Store
        String tempStore = params.get("tempStore");
        if (tempStore != null) {
            try {
                SQLiteConfig.TempStore mode = SQLiteConfig.TempStore.valueOf(tempStore.toUpperCase());
                config.setTempStore(mode);
            } catch (IllegalArgumentException e) {
                putLog("Invalid tempStore: " + tempStore, LogLevel.WARN);
            }
        }

        // Locking Mode
        String lockingMode = params.get("lockingMode");
        if (lockingMode != null) {
            try {
                SQLiteConfig.LockingMode mode = SQLiteConfig.LockingMode.valueOf(lockingMode.toUpperCase());
                config.setLockingMode(mode);
            } catch (IllegalArgumentException e) {
                putLog("Invalid lockingMode: " + lockingMode, LogLevel.WARN);
            }
        }

        // Case Sensitive Like
        String caseSensitiveLike = params.get("caseSensitiveLike");
        if (caseSensitiveLike != null) {
            config.enableCaseSensitiveLike(
                "ON".equalsIgnoreCase(caseSensitiveLike) || "true".equalsIgnoreCase(caseSensitiveLike));
        }

        // Generic KV pragma (e.g. "pragma.auto_vacuum" = "incremental")
        for (Map.Entry<String, String> entry : params.entrySet()) {
            String key = entry.getKey();
            if (key.startsWith("pragma.")) {
                try {
                    SQLiteConfig.Pragma pragma = SQLiteConfig.Pragma.valueOf(
                            key.substring(7).toUpperCase()); // strip "pragma." prefix
                    config.setPragma(pragma, entry.getValue());
                } catch (IllegalArgumentException e) {
                    putLog("Unknown pragma: " + key, LogLevel.WARN);
                }
            }
        }
    }

    private TLMsg getConnection(Object fromWho, TLMsg msg) {
        Connection conn = connect();
        return msg.setParam(DB_R_CONN, conn);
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
            // 与另两个连接器统一：URL 去掉可能带凭据的 query 部分，并带上 SQLState/errorCode
            putLog("SQLite connect failed: " + TLBaseConnectorInterface.logSafeDbUrl(params)
                           + " SQLState=" + e.getSQLState() + " errorCode=" + e.getErrorCode(),
                   LogLevel.ERROR);
            return null;
        }
    }

    // 除 :memory: 共享库的守护连接外，SQLiteDataSource 只是 URL 载体，每次 getConnection 新建连接、
    // 由调用方 close，没有池/后台线程需要释放（与 Hikari/c3p0 不同）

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
