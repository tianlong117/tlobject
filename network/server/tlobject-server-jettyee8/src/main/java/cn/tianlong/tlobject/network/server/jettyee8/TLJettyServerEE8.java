package cn.tianlong.tlobject.network.server.jettyee8;

import cn.tianlong.tlobject.base.IShutdownLast;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.servletutils.TLServletDispatch;
import cn.tianlong.tlobject.utils.TLDataUtils;
import org.eclipse.jetty.http.HttpCookie;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http.pathmap.PathSpec;
import org.eclipse.jetty.server.*;
import org.eclipse.jetty.ee8.servlet.DefaultServlet;        // ✅ 改为 ee8
import org.eclipse.jetty.ee8.servlet.ServletContextHandler; // ✅ 改为 ee8
import org.eclipse.jetty.ee8.servlet.ServletHolder;         // ✅ 改为 ee8
import org.eclipse.jetty.ee8.webapp.WebAppContext;          // ✅ 改为 ee8
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.eclipse.jetty.util.thread.QueuedThreadPool;
import org.eclipse.jetty.util.thread.ThreadPool;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

import static java.lang.Thread.sleep;

/**
 * Jetty 12 嵌入式服务器模块（EE8 版本，保留 javax.servlet）
 *
 * @author tianlong
 */
public class TLJettyServerEE8 extends TLBaseModule implements IShutdownLast {
    protected String host = "0.0.0.0";
    protected int port = 8080;
    protected int httpsPort = 8443;
    protected Server server;
    protected String serverName;
    protected String resourceBase;
    protected String contextPath = "/";
    protected String servletPath = "/";
    protected String sslCerFile = "/";
    protected String sslCerFilePwd = "/";
    protected String connector = "http";
    protected int minThreads = 10;
    protected int maxThreads = 200;
    protected int idleTimeout = 30000;
    /** HTTPS connector 是否真的创建成功（创建失败时启动日志要如实反映，不能无条件打 "HTTPS started"） */
    private volatile boolean httpsStarted = false;
    private TLServletDispatch servletdispatch;
    /**
     * 额外 servlet 注册：path=类名;path=类名（类需有 (String, TLObjectFactory) 构造或默认构造）。
     * 类名后可跟 ?k=v&amp;k2=v2 传递 servlet init 参数（值按 URL 编码解码），
     * 容器通过 getInitParameter 读取，例如：
     * /webui/*=...TLStaticFileServlet?root=webui&amp;fallbackClasspath=/webui
     */
    protected String extraServlets;
    /** 会话 Cookie 的 SameSite 属性（Lax/Strict/None），默认 Lax */
    protected String sessionSameSite = "Lax";
    /** 会话 Cookie 是否带 HttpOnly，默认 true */
    protected boolean sessionHttpOnly = true;
    /** 访问日志：文件路径，或 "stdout" 输出到控制台；未配置则关闭（默认关闭） */
    protected String accessLog;
    /** 访问日志格式：未配置=NCSA；extended=NCSA+Referer/User-Agent；其它值按 Jetty 格式串原样使用 */
    protected String accessLogFormat;
    /** 访问日志忽略路径，分号分隔（Jetty path spec，如 /api/events;/webui/*） */
    protected String accessLogIgnorePaths;
    /** 访问日志是否追加写，默认 true（仅文件模式） */
    protected boolean accessLogAppend = true;
    /** 访问日志保留天数，>0 且文件名含 yyyy_MM_dd 时生效（仅文件模式） */
    protected int accessLogRetainDays = 0;

    public TLJettyServerEE8() {
        super();
    }

    public TLJettyServerEE8(String name) {
        super(name);
    }

    public TLJettyServerEE8(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }

    @Override
    protected void setModuleParams() {
        if (params != null) {
            if (params.get("serverName") != null)
                serverName = params.get("serverName");
            if (params.get("connector") != null)
                connector = params.get("connector");
            if (params.get("host") != null)
                host = params.get("host");
            if (params.get("minThreads") != null && !params.get("minThreads").isEmpty())
                minThreads = Integer.parseInt(params.get("minThreads"));
            if (params.get("maxThreads") != null && !params.get("maxThreads").isEmpty())
                maxThreads = Integer.parseInt(params.get("maxThreads"));
            if (params.get("idleTimeout") != null && !params.get("idleTimeout").isEmpty())
                idleTimeout = Integer.parseInt(params.get("idleTimeout"));
            if (params.get("port") != null && !params.get("port").isEmpty())
                port = Integer.parseInt(params.get("port"));
            if (params.get("httpsPort") != null && !params.get("httpsPort").isEmpty())
                httpsPort = Integer.parseInt(params.get("httpsPort"));
            if (params.get("resourceBase") != null)
                resourceBase = params.get("resourceBase");
            if (params.get("contextPath") != null)
                contextPath = params.get("contextPath");
            if (params.get("servletPath") != null)
                servletPath = params.get("servletPath");
            if (params.get(SSL_SCERFILE) != null)
                sslCerFile = params.get(SSL_SCERFILE);
            if (params.get(SSL_SCERFILE_PWD) != null)
                sslCerFilePwd = params.get(SSL_SCERFILE_PWD);
            if (params.get("extraServlets") != null)
                extraServlets = params.get("extraServlets");
            if (params.get("sessionSameSite") != null && !params.get("sessionSameSite").trim().isEmpty())
                sessionSameSite = params.get("sessionSameSite").trim();
            if (params.get("sessionHttpOnly") != null)
                sessionHttpOnly = Boolean.parseBoolean(params.get("sessionHttpOnly"));
            if (params.get("accessLog") != null && !params.get("accessLog").trim().isEmpty())
                accessLog = params.get("accessLog").trim();
            if (params.get("accessLogFormat") != null && !params.get("accessLogFormat").trim().isEmpty())
                accessLogFormat = params.get("accessLogFormat").trim();
            if (params.get("accessLogIgnorePaths") != null && !params.get("accessLogIgnorePaths").trim().isEmpty())
                accessLogIgnorePaths = params.get("accessLogIgnorePaths").trim();
            if (params.get("accessLogAppend") != null && !params.get("accessLogAppend").trim().isEmpty())
                accessLogAppend = Boolean.parseBoolean(params.get("accessLogAppend").trim());
            if (params.get("accessLogRetainDays") != null && !params.get("accessLogRetainDays").trim().isEmpty())
                accessLogRetainDays = Integer.parseInt(params.get("accessLogRetainDays").trim());
        }
    }

    @Override
    protected TLBaseModule init() {
        initServer();
        return this;
    }

    protected void initServer() {
        server = createServer();
        ServletContextHandler context = initContext();
        if (resourceBase != null) {
            context.setResourceBase(resourceBase);
        }
        context.setContextPath(contextPath);
        server.setHandler(context);
        if (!(context instanceof WebAppContext)) {
            initServletDispatch(context);
        }
        initAccessLog();
    }

    /**
     * 访问日志初始化（accessLog 未配置时保持关闭）。
     * 文件模式用 Jetty RequestLogWriter（支持按天滚动）；stdout 模式每请求打印一行。
     * 路径/格式错误只记 ERROR 并禁用访问日志，不影响 server 启动。
     */
    private void initAccessLog() {
        if (accessLog == null || accessLog.trim().isEmpty())
            return;
        String target = accessLog.trim();
        String format = resolveAccessLogFormat();
        CustomRequestLog requestLog = null;
        String resolvedFile = null;
        try {
            if ("stdout".equalsIgnoreCase(target)) {
                requestLog = new CustomRequestLog(new StdoutRequestLogWriter(), format);
            } else {
                // 相对路径按进程 CWD 解析（不修改 user.dir）
                Path logPath = Paths.get(target).toAbsolutePath();
                if (logPath.getParent() != null)
                    Files.createDirectories(logPath.getParent()); // Jetty 不创建父目录
                RequestLogWriter writer = new RequestLogWriter(logPath.toString());
                writer.setAppend(accessLogAppend);
                writer.setTimeZone(TimeZone.getDefault().getID()); // 按本地时区切日（Jetty 默认 GMT 零点）
                if (accessLogRetainDays > 0) {
                    if (logPath.getFileName().toString().toLowerCase(Locale.ROOT).contains("yyyy_mm_dd"))
                        writer.setRetainDays(accessLogRetainDays);
                    else
                        putLog("accessLogRetainDays 仅对文件名含 yyyy_MM_dd 的滚动日志生效，已忽略: " + logPath, LogLevel.WARN);
                }
                requestLog = new CustomRequestLog(writer, format);
            }
            String[] ignorePaths = parseAccessLogIgnorePaths();
            if (ignorePaths != null)
                requestLog.setIgnorePaths(ignorePaths);
            // 预启动验证：requestLog 在 server.start() 时才真正打开文件/解析忽略路径，
            // 出错会导致整个 server 启动失败——这里先验证，失败只禁用访问日志。
            // 启动后保持运行并交给 server 管理（server.start() 对已启动 bean 幂等），
            // 避免文件被打开两次；server.stop() 会关闭 writer。
            requestLog.start();
            if (requestLog.getWriter() instanceof RequestLogWriter)
                resolvedFile = ((RequestLogWriter) requestLog.getWriter()).getDatedFilename();
            server.setRequestLog(requestLog);
            putLog("Jetty 访问日志: " + (resolvedFile == null ? "stdout" : resolvedFile)
                    + "，格式: " + format
                    + (ignorePaths == null ? "" : "，忽略路径: " + String.join(";", ignorePaths)), LogLevel.INFO);
        } catch (Exception e) {
            if (requestLog != null) {
                try {
                    requestLog.stop();
                } catch (Exception ignored) {
                }
            }
            putLog("Jetty 访问日志初始化失败，已禁用: " + target + " - " + e.getMessage(), LogLevel.ERROR);
        }
    }

    private String resolveAccessLogFormat() {
        if (accessLogFormat == null || accessLogFormat.trim().isEmpty())
            return defaultAccessLogFormat();
        String fmt = accessLogFormat.trim();
        if ("extended".equalsIgnoreCase(fmt))
            return defaultAccessLogFormat() + " \"%{Referer}i\" \"%{User-Agent}i\"";
        return fmt;
    }

    /**
     * 默认 NCSA 格式：本地时区 + 英文月份，观感与 Apache/Python 访问日志一致。
     * 不能直接用 CustomRequestLog.NCSA_FORMAT——它固定 GMT，且 %t 用 JVM 默认 Locale
     * （中文系统会输出「24/11月/2026」，日志分析工具无法解析）。
     */
    private String defaultAccessLogFormat() {
        String tz = TimeZone.getDefault().getID();
        return "%{client}a - %u %{dd/MMM/yyyy:HH:mm:ss ZZZ|" + tz + "|en}t \"%r\" %s %O";
    }

    private String[] parseAccessLogIgnorePaths() {
        if (accessLogIgnorePaths == null || accessLogIgnorePaths.trim().isEmpty())
            return null;
        ArrayList<String> valid = new ArrayList<>();
        ArrayList<String> paths = TLDataUtils.splitStrToList(accessLogIgnorePaths, ";");
        if (paths != null) {
            for (String path : paths) {
                path = path.trim();
                if (path.isEmpty())
                    continue;
                try {
                    PathSpec.from(path); // 用 Jetty 自身规则校验，非法 spec 会让 CustomRequestLog 启动失败
                    valid.add(path);
                } catch (IllegalArgumentException e) {
                    putLog("accessLogIgnorePaths 配置无效，已忽略: " + path + " - " + e.getMessage(), LogLevel.WARN);
                }
            }
        }
        return valid.isEmpty() ? null : valid.toArray(new String[0]);
    }

    /** stdout 访问日志写入器：每条一行，println 内部同步 */
    private static class StdoutRequestLogWriter implements RequestLog.Writer {
        @Override
        public void write(String requestEntry) {
            System.out.println(requestEntry);
        }
    }

    private Server createServer() {
        server = new Server(createThreadPool());
        Connector[] connectors = getConnectors();
        if (connectors != null && connectors.length > 0) {
            server.setConnectors(connectors);
        }
        return server;
    }

    private ThreadPool createThreadPool() {
        QueuedThreadPool threadPool = new QueuedThreadPool();
        threadPool.setMinThreads(minThreads);
        threadPool.setMaxThreads(maxThreads);
        threadPool.setIdleTimeout(idleTimeout);
        return threadPool;
    }

    private Connector[] getConnectors() {
        httpsStarted = false;
        ArrayList<String> connectorList = TLDataUtils.splitStrToList(connector, ";");
        HttpConfiguration httpConfig = new HttpConfiguration();
        httpConfig.setSecureScheme("https");
        httpConfig.setSecurePort(httpsPort);
        httpConfig.setOutputBufferSize(32768);

        ServerConnector http = null;
        if (connectorList.contains("http")) {
            http = new ServerConnector(server, new HttpConnectionFactory(httpConfig));
            http.setHost(host);
            http.setPort(port);
            http.setIdleTimeout(idleTimeout);
            putLog("Jetty HTTP Connector: " + host + ":" + port, LogLevel.INFO);
        }

        ServerConnector https = null;
        if (connectorList.contains("https")) {
            try {
                Path keystore = Paths.get(sslCerFile).toAbsolutePath();
                SslContextFactory.Server sslContextFactory = new SslContextFactory.Server();
                sslContextFactory.setKeyStorePath(keystore.toString());
                sslContextFactory.setKeyStorePassword(sslCerFilePwd);
                sslContextFactory.setKeyManagerPassword(sslCerFilePwd);

                HttpConfiguration httpsConfig = new HttpConfiguration(httpConfig);
                SecureRequestCustomizer src = new SecureRequestCustomizer();
                src.setStsMaxAge(2000);
                src.setStsIncludeSubDomains(true);
                httpsConfig.addCustomizer(src);

                https = new ServerConnector(server,
                        new SslConnectionFactory(sslContextFactory, HttpVersion.HTTP_1_1.asString()),
                        new HttpConnectionFactory(httpsConfig));
                https.setHost(host);
                https.setPort(httpsPort);
                https.setIdleTimeout(idleTimeout);
                httpsStarted = true;
                putLog("Jetty HTTPS Connector: " + host + ":" + httpsPort, LogLevel.INFO);
            } catch (Exception e) {
                httpsStarted = false;
                putLog("SSL 配置错误: " + e.getMessage(), LogLevel.ERROR);
                e.printStackTrace();
            }
        }

        if (http != null && https != null)
            return new Connector[]{http, https};
        else if (http != null)
            return new Connector[]{http};
        else if (https != null)
            return new Connector[]{https};
        else
            return null;
    }

    private void initServletDispatch(ServletContextHandler context) {
        if (servletPath == null || servletPath.isEmpty()) {
            servletPath = "/";
        }
        if (!servletPath.startsWith("/")) {
            servletPath = "/" + servletPath;
        }

        servletdispatch = new TLServletDispatch(name, moduleFactory);
        try {
            servletdispatch.init();
        } catch (Exception e) {
            putLog("Servlet 初始化失败: " + e.getMessage(), LogLevel.ERROR);
            e.printStackTrace();
            return;
        }

        String dynamicPath = servletPath;
        if (dynamicPath.equals("/")) {
            dynamicPath = "/app/*";
        } else {
            if (!dynamicPath.endsWith("/*")) {
                dynamicPath = dynamicPath.endsWith("/") ? dynamicPath + "*" : dynamicPath + "/*";
            }
        }
        context.addServlet(new ServletHolder(servletdispatch), dynamicPath);
        // 注意：若 extraServlets 配置了根路径映射（"/"），则跳过 DefaultServlet 注册——
        // DefaultServlet 的 /* 前缀映射按 Servlet 规范优先于 "/" 默认映射，会抢占根路径
        // 导致根路径业务 servlet（如 /webui 的 "/" 302 重定向）永远收不到请求
        if (!hasRootMapping()) {
            context.addServlet(DefaultServlet.class, "/*");
        }
        addExtraServlets(context);
        putLog("Servlet 映射: " + dynamicPath + " -> TLServletDispatch, /* -> DefaultServlet"
                + (hasRootMapping() ? "（extraServlets 含根映射，已跳过 DefaultServlet）" : ""), LogLevel.DEBUG);
    }

    /**
     * 注册额外 servlet（extraServlets 参数，格式 "path=类名;path=类名"）。
     * 类名后可跟 "?k=v&amp;k2=v2" 传递 servlet init 参数（值 URL 编码，Servlet 用 getInitParameter 读）。
     * 优先使用 (String, TLObjectFactory) 构造器（同 TLServletDispatch 模式），失败回退默认构造器。
     */
    private void addExtraServlets(ServletContextHandler context) {
        if (extraServlets == null || extraServlets.trim().isEmpty()) return;
        for (String pair : extraServlets.split(";")) {
            pair = pair.trim();
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            if (eq <= 0 || eq == pair.length() - 1) {
                putLog("extraServlets 配置错误: " + pair + "（格式 path=类名[?k=v&...]）", LogLevel.WARN);
                continue;
            }
            String path = pair.substring(0, eq).trim();
            String spec = pair.substring(eq + 1).trim();
            String cls = spec;
            Map<String, String> initParams = new LinkedHashMap<>();
            int q = spec.indexOf('?');
            if (q >= 0) {
                cls = spec.substring(0, q).trim();
                for (String kv : spec.substring(q + 1).split("&")) {
                    kv = kv.trim();
                    if (kv.isEmpty()) continue;
                    int kEq = kv.indexOf('=');
                    if (kEq <= 0) {
                        putLog("extraServlets 初始化参数错误: " + kv + "（格式 k=v）", LogLevel.WARN);
                        continue;
                    }
                    try {
                        String key = URLDecoder.decode(kv.substring(0, kEq), StandardCharsets.UTF_8).trim();
                        String value = URLDecoder.decode(kv.substring(kEq + 1), StandardCharsets.UTF_8);
                        if (key.isEmpty()) {
                            putLog("extraServlets 初始化参数错误: " + kv + "（空参数名）", LogLevel.WARN);
                            continue;
                        }
                        initParams.put(key, value);
                    } catch (IllegalArgumentException e) {
                        putLog("extraServlets 初始化参数解码失败: " + kv + " - " + e.getMessage(), LogLevel.WARN);
                    }
                }
            }
            if (cls.isEmpty()) {
                putLog("extraServlets 配置错误: " + pair + "（类名为空）", LogLevel.WARN);
                continue;
            }
            try {
                Class<?> clazz = Class.forName(cls);
                Object servlet;
                try {
                    servlet = clazz.getConstructor(String.class, TLObjectFactory.class)
                            .newInstance(name + "-" + cls.substring(cls.lastIndexOf('.') + 1), moduleFactory);
                } catch (NoSuchMethodException nsme) {
                    servlet = clazz.getDeclaredConstructor().newInstance();
                }
                ServletHolder holder = new ServletHolder((javax.servlet.Servlet) servlet);
                for (Map.Entry<String, String> p : initParams.entrySet())
                    holder.setInitParameter(p.getKey(), p.getValue());
                context.addServlet(holder, path);
                putLog("extra servlet: " + path + " -> " + cls
                        + (initParams.isEmpty() ? "" : " 参数=" + initParams), LogLevel.INFO);
            } catch (Exception e) {
                putLog("extraServlets 实例化失败: " + cls + " - " + e.getMessage(), LogLevel.ERROR);
            }
        }
    }

    /** extraServlets 是否配置了根路径映射（"/"） */
    private boolean hasRootMapping() {
        if (extraServlets == null || extraServlets.trim().isEmpty()) return false;
        for (String pair : extraServlets.split(";")) {
            pair = pair.trim();
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            if ("/".equals(pair.substring(0, eq).trim())) return true;
        }
        return false;
    }

    protected ServletContextHandler initContext() {
        ServletContextHandler context;
        if (params.get("contextType") == null || !params.get("contextType").equals("webapp")) {
            // Jetty 12: 使用 ee8 的 ServletContextHandler
            context = new ServletContextHandler(ServletContextHandler.SESSIONS);
        } else {
            // Jetty 12: 使用 ee8 的 WebAppContext
            WebAppContext webapp = new WebAppContext();
            webapp.setDescriptor("/WEB-INF/web.xml");
            context = webapp;
        }
        // 会话 Cookie 加固：显式 HttpOnly + SameSite（防 XSS 读取与跨站携带）
        if (context.getSessionHandler() != null) {
            context.getSessionHandler().setHttpOnly(sessionHttpOnly);
            HttpCookie.SameSite sameSite;
            try {
                sameSite = HttpCookie.SameSite.valueOf(sessionSameSite.toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                sameSite = HttpCookie.SameSite.LAX;
            }
            // 浏览器会拒绝无 Secure 的 SameSite=None（Cookie 直接丢弃）——纯 HTTP 部署必须回退 Lax
            if (sameSite == HttpCookie.SameSite.NONE
                    && (connector == null || !connector.contains("https"))) {
                putLog("sessionSameSite=None 需要 HTTPS，已回退为 Lax", LogLevel.WARN);
                sameSite = HttpCookie.SameSite.LAX;
            }
            context.getSessionHandler().setSameSite(sameSite);
        }
        return context;
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        switch (msg.getAction()) {
            case "run":
                return run(fromWho, msg);
            case "stop":
                return doStop();
            default:
                return null;
        }
    }

    private TLMsg doStop() {
        if (server != null && server.isRunning()) {
            if (servletdispatch != null) {
                servletdispatch.setIsStartup(false);
                int number = servletdispatch.getNowRequestNumber();
                if (number > 0)
                    putLog("等待在途请求结束后再停止 Jetty: 剩余 " + number + " 个请求", LogLevel.INFO);
                long startTime = System.currentTimeMillis();
                while (number > 0) {
                    try {
                        sleep(2000);
                        if ((System.currentTimeMillis() - startTime) > 180000) {
                            putLog("等待在途请求超时(180s)，剩余 "
                                    + servletdispatch.getNowRequestNumber()
                                    + " 个请求将随 Jetty 停止被中断", LogLevel.WARN);
                            break;
                        }
                        number = servletdispatch.getNowRequestNumber();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            try {
                server.stop();
                putLog("Jetty server stopped", LogLevel.INFO);
                return createMsg().setParam(RESULT, true);
            } catch (Exception e) {
                putLog("停止 Jetty 失败: " + e.getMessage(), LogLevel.ERROR);
                e.printStackTrace();
                return createMsg().setParam(RESULT, false);
            }
        }
        return createMsg().setParam(RESULT, false);
    }

    private TLMsg run(Object fromWho, TLMsg msg) {
        try {
            server.start();
        } catch (Exception e) {
            putLog("Jetty server start failure: " + host + ":" + port, LogLevel.ERROR);
            e.printStackTrace();
            return createMsg().setParam(RESULT, false);
        }

        ArrayList<String> connectorList = TLDataUtils.splitStrToList(connector, ";");
        if (connectorList.contains("http"))
            putLog("Jetty HTTP started: " + host + ":" + port, LogLevel.INFO);
        if (connectorList.contains("https"))
            // 只有 connector 真的加进去了才算启动（与 Tomcat 同口径）
            putLog(httpsStarted ? "Jetty HTTPS started: " + host + ":" + httpsPort
                                : "Jetty HTTPS 未启用（connector 创建失败）",
                    httpsStarted ? LogLevel.INFO : LogLevel.ERROR);

        Thread waitThread = new Thread(() -> {
            try {
                server.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                putLog("Jetty wait interrupted", LogLevel.WARN);
            }
            putLog("Jetty server stopped", LogLevel.INFO);
        }, "jetty-wait-" + name);
        waitThread.setDaemon(true);
        waitThread.start();

        return createMsg().setParam(RESULT, true);
    }

    @Override
    protected TLMsg destroy(Object fromWho, TLMsg msg) {
        TLMsg result = doStop();
        super.destroy(fromWho, msg);     // 与基类销毁契约保持一致（shutdownable 等待/destroy 标记）
        return result;
    }
}
