package cn.tianlong.tlobject.servletutils;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLModuleConfig;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import javax.servlet.ServletContext;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

import static cn.tianlong.tlobject.base.TLParamString.IGNOREMODULEISNULL;
import static cn.tianlong.tlobject.base.TLParamString.RESULT;
import static cn.tianlong.tlobject.servletutils.TLParamString.*;

/**
 * servlet分析 第二轮核实修复自测（runnable main，无 JUnit——仓库惯例）。
 */
public class ServletHardeningAudit1216SelfTest {
    static int pass = 0, fail = 0;

    static Object defaultValue(Class<?> t) {
        if (!t.isPrimitive()) return null;
        if (t == boolean.class) return false;
        if (t == int.class) return 0;
        if (t == long.class) return 0L;
        if (t == short.class) return (short) 0;
        if (t == byte.class) return (byte) 0;
        if (t == char.class) return (char) 0;
        if (t == float.class) return 0f;
        if (t == double.class) return 0d;
        return null;
    }

    static class UrlMapHarness extends TLWUrlMap {
        String lastError;
        String lastForwardModule;

        UrlMapHarness(String name) {
            super(name);
            ifLog = false;
        }

        @Override
        protected TLMsg putError(String content) {
            lastError = content;
            return createMsg().setParam("err", content);
        }

        @Override
        protected TLMsg putMsgIfMissingOk(String moduleName, TLMsg msg) {
            lastForwardModule = moduleName;
            return createMsg().setParam("forwarded", moduleName);
        }

        TLMsg doMsg(TLMsg dmsg) throws Exception {
            Method m = TLWUrlMap.class.getDeclaredMethod("doWithUrlMsg", TLMsg.class);
            m.setAccessible(true);
            return (TLMsg) m.invoke(this, dmsg);
        }

        TLMsg hotRefresh() throws Exception {
            Method m = TLWUrlMap.class.getDeclaredMethod("getUrlMapTable", Object.class, TLMsg.class);
            m.setAccessible(true);
            return (TLMsg) m.invoke(this, null, createMsg());
        }

        void installConfig(String file) throws Exception {
            Field cf = TLBaseModule.class.getDeclaredField("configFile");
            cf.setAccessible(true);
            cf.set(this, file);
            TLWUrlMap.myConfig cfg = new TLWUrlMap.myConfig(file, new File(file).getParent());
            Field mc = TLBaseModule.class.getDeclaredField("mconfig");
            mc.setAccessible(true);
            mc.set(this, cfg);
        }
    }

    static class ServHarness extends TLWServModule {
        TLMsg sent;
        ServletContext context;

        ServHarness() {
            super("servHarness");
            ifLog = false;
        }

        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }

        @Override
        public TLMsg putMsg(String moduleName, TLMsg msg) {
            sent = msg;
            return createMsg().setParam(RESULT, true);
        }

        @Override
        protected ServletContext getContext() {
            return context;
        }

        @Override
        protected ArrayList<String> getUserRole() {
            return null;
        }

        TLMsg missing(String moduleName, TLMsg msg) {
            return putMsgIfMissingOk(moduleName, msg);
        }

        TLObjectFactory factory(String name) {
            return getAppFactory(name);
        }

        boolean role(String role) {
            return isRole(role);
        }
    }

    static class CtxHarness extends TLWModuleInContext {
        CtxHarness() {
            super("ctxHarness");
            ifLog = false;
        }

        void ctx(ServletContext c) {
            servletContext = c;
        }

        void put(String key, Object value) {
            putSessionData(null, createMsg().setParam("key", key).setParam("value", value));
        }

        Object get(String key) {
            TLMsg r = getSessionData(null, createMsg().setParam("key", key));
            return r == null ? null : r.getParam("value");
        }

        void delete(String key) {
            deleteSessionData(null, createMsg().setParam("key", key));
        }
    }

    static class ClientHarness extends TLWClient {
        ClientHarness() {
            super("clientHarness");
            ifLog = false;
        }

        void doInitProperty() {
            initProperty();
        }
    }

    public static void main(String[] args) throws Exception {
        testUrlMap();
        testServModule();
        testModuleInContext();
        testWebSiteIp();
        testClientNullParams();
        testStaticFile();
        testErrorAndAppCenter();
        System.out.println("[ServletHardeningAudit1216SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testUrlMap() throws Exception {
        File dir = Files.createTempDirectory("urlmapHardening").toFile();
        try {
            File cfg = new File(dir, "urlMap.xml");
            Files.write(cfg.toPath(), ("<?xml version=\"1.0\"?><moduleConfig><url-mapping>"
                    + "<url value=\"/x\"><msg action=\"act\" destination=\"dest\"/></url>"
                    + "</url-mapping></moduleConfig>").getBytes(StandardCharsets.UTF_8));
            UrlMapHarness h = new UrlMapHarness("urlMapHarness");
            h.installConfig(cfg.getAbsolutePath());

            // 1) myConfig 空 catch 修复：畸形 url-mapping 必须 parseOk=false
            File bad = new File(dir, "bad.xml");
            Files.write(bad.toPath(), ("<?xml version=\"1.0\"?><moduleConfig><url-mapping>"
                    + "<url value=\"/x\"><msg action=\"act\" destination=\"dest\"/>"
                    + "</url-mapping></moduleConfig>").getBytes(StandardCharsets.UTF_8));
            TLWUrlMap.myConfig badCfg = new TLWUrlMap.myConfig(bad.getAbsolutePath(), dir.getAbsolutePath());
            badCfg.parse(bad.getAbsolutePath());
            check("1 url-mapping 解析异常不再静默（parseOk=false）", !badCfg.isParseOk());

            // 2) getUrlMapTable mconfig=null 返回错误不抛异常
            UrlMapHarness noCfg = new UrlMapHarness("urlMapNoCfg");
            TLMsg err = noCfg.hotRefresh();
            check("2 getUrlMapTable mconfig 为空返回带错误信息 TLMsg",
                    err != null && !err.parseBoolean(RESULT, false)
                            && err.getStringParam("error", "").length() > 0);

            // 3) 热刷新返回快照，修改返回表不影响模块正在使用的路由表
            TLMsg ok = h.hotRefresh();
            Map retMap = ok.getArgs();
            boolean liveBefore = h.urlMapTable != null && h.urlMapTable.containsKey("/x");
            if (retMap != null) retMap.clear();
            check("3 getUrlMapTable 返回副本，清空响应不破坏实时路由表",
                    liveBefore && ok.getArgs() != null && ok.getArgs().isEmpty()
                            && h.urlMapTable != null && h.urlMapTable.containsKey("/x"));

            // 4) 所有控制参数都排除，不仅 clientUser
            TLMsg smsg = h.createMsg().setDestination("dest").setParam("default", "def")
                    .setParam("clientType", "jsonClient").setParam("outInterface", "out")
                    .setParam("beforeMsgId", "hook");
            TLMsg d1 = h.createWildcardMsg(smsg, "clientType");
            TLMsg d2 = h.createWildcardMsg(smsg, "outInterface");
            TLMsg d3 = h.createWildcardMsg(smsg, "beforeMsgId");
            check("4 通配映射排除全部控制参数（不只 clientUser）",
                    d1 != null && "def".equals(d1.getAction())
                            && d2 != null && "def".equals(d2.getAction())
                            && d3 != null && "def".equals(d3.getAction()));

            // 5) beforeMsgId 找不到：默认 fail-closed 拒绝转发（配置缺失/写错不得绕过鉴权前置钩子）；
            //    显式 strictBeforeMsgId=false 才保留旧兼容行为（告警后继续转发 destination）
            TLMsg dmsg = h.createMsg().setDestination("dest").setParam("beforeMsgId", "missingHook")
                    .setParam("clientUser", "webUser");
            h.lastError = null;
            h.lastForwardModule = null;
            TLMsg result = h.doMsg(dmsg);
            check("5 默认 beforeMsgId 缺失 fail-closed 拒绝转发",
                    h.lastError != null && h.lastError.contains("beforeMsgId")
                            && h.lastForwardModule == null
                            && result != null && result.containsParam("err"));
            h.strictBeforeMsgId = false;
            TLMsg dmsg2 = h.createMsg().setDestination("dest").setParam("beforeMsgId", "missingHook")
                    .setParam("clientUser", "webUser");
            h.lastError = null;
            h.lastForwardModule = null;
            TLMsg result2 = h.doMsg(dmsg2);
            check("5b strictBeforeMsgId=false 时 beforeMsgId 缺失兼容旧行为继续转发",
                    h.lastError == null && "dest".equals(h.lastForwardModule)
                            && result2 != null && result2.containsParam("forwarded"));

            check("6 prefixUrl/defaultClientUser volatile",
                    Modifier.isVolatile(TLWUrlMap.class.getDeclaredField("prefixUrl").getModifiers())
                            && Modifier.isVolatile(TLWUrlMap.class.getDeclaredField("defaultClientUser").getModifiers()));
        } finally {
            deleteRec(dir);
        }
    }

    static void testServModule() {
        ServHarness h = new ServHarness();
        TLMsg original = h.createMsg().setAction("act").setParam("a", "1");
        TLMsg r = h.missing("someModule", original);
        check("7 putMsgIfMissingOk 不修改调用方 msg 的 systemArgs",
                h.sent != null && h.sent != original
                        && Boolean.TRUE.equals(h.sent.getSystemParam(IGNOREMODULEISNULL))
                        && original.getSystemParam(IGNOREMODULEISNULL) == null
                        && r != null);
        h.context = null;
        check("8 getAppFactory 在 servletContext 缺失时返回 null 不 NPE",
                h.factory("f") == null);
        check("9 isRole(null) 不 NPE 且返回 false", !h.role(null));
    }

    static void testModuleInContext() {
        final Map<String, Object> attrs = new HashMap<>();
        ServletContext ctx = (ServletContext) Proxy.newProxyInstance(
                ServletHardeningAudit1216SelfTest.class.getClassLoader(),
                new Class<?>[]{ServletContext.class},
                (p, m, a) -> {
                    switch (m.getName()) {
                        case "setAttribute":
                            if (a[1] == null) attrs.remove(a[0]); else attrs.put((String) a[0], a[1]);
                            return null;
                        case "getAttribute": return attrs.get(a[0]);
                        case "removeAttribute": attrs.remove(a[0]); return null;
                        default: return defaultValue(m.getReturnType());
                    }
                });
        CtxHarness h = new CtxHarness();
        h.ctx(ctx);
        h.put("k", "v");
        boolean putOk = "v".equals(attrs.get("k"));
        h.put("k", null);
        check("10 putSessionData value=null 等价 removeAttribute", putOk && !attrs.containsKey("k"));

        h.ctx(null);
        boolean threw = false;
        try {
            h.put("k", "v");
            h.get("k");
            h.delete("k");
        } catch (Throwable t) {
            threw = true;
        }
        check("11 servletContext 未注册时 put/get/delete 不 NPE", !threw);
    }

    static void testWebSiteIp() throws Exception {
        TLWWebSite site = new TLWWebSite("webSiteIpAudit");
        Method checkIp = TLWWebSite.class.getDeclaredMethod("checkIp", String[].class, String.class);
        checkIp.setAccessible(true);
        boolean nullThrew = false, emptyThrew = false;
        Object nullResult = null, emptyResult = null;
        try {
            nullResult = checkIp.invoke(site, new String[]{"192.168.*"}, null);
            emptyResult = checkIp.invoke(site, new String[]{"192.168.*"}, "");
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof NullPointerException) nullThrew = true;
            else throw e;
        }
        check("12 checkIp null/空 IP 不 NPE 且返回 false",
                !nullThrew && Boolean.FALSE.equals(nullResult) && Boolean.FALSE.equals(emptyResult));
        check("13 checkIp 正常前缀通配仍匹配",
                Boolean.TRUE.equals(checkIp.invoke(site, new String[]{"192.168.*"}, "192.168.1.9")));
    }

    static void testClientNullParams() {
        ClientHarness h = new ClientHarness();
        boolean threw = false;
        try {
            h.doInitProperty();
        } catch (Throwable t) {
            threw = true;
        }
        check("14 TLWClient.initProperty params=null 不 NPE 且使用默认接口",
                !threw && M_VELOCITY.equals(h.outInterface)
                        && M_DIRECTININTERFACE.equals(h.inInterface));
    }

    static void testStaticFile() throws Exception {
        check("15 .well-known 路径允许且其他隐藏文件仍拒绝",
                TLStaticFileServlet.toResourcePath("/.well-known/acme-challenge/token") != null
                        && TLStaticFileServlet.toResourcePath("/.well-known/.env") == null
                        && TLStaticFileServlet.toResourcePath("/.env") == null);

        File dir = Files.createTempDirectory("staticHead").toFile();
        try {
            Files.write(new File(dir, "a.txt").toPath(), "abc".getBytes(StandardCharsets.UTF_8));
            final int[] status = {0};
            final long[] length = {-1};
            final String[] contentType = {null};
            final boolean[] streamCalled = {false};
            HttpServletResponse resp = (HttpServletResponse) Proxy.newProxyInstance(
                    ServletHardeningAudit1216SelfTest.class.getClassLoader(),
                    new Class<?>[]{HttpServletResponse.class},
                    (p, m, a) -> {
                        switch (m.getName()) {
                            case "setStatus": status[0] = (Integer) a[0]; return null;
                            case "setContentLengthLong": length[0] = (Long) a[0]; return null;
                            case "setContentType": contentType[0] = (String) a[0]; return null;
                            case "getOutputStream": streamCalled[0] = true; return null;
                            default: return defaultValue(m.getReturnType());
                        }
                    });
            HttpServletRequest req = (HttpServletRequest) Proxy.newProxyInstance(
                    ServletHardeningAudit1216SelfTest.class.getClassLoader(),
                    new Class<?>[]{HttpServletRequest.class},
                    (p, m, a) -> {
                        switch (m.getName()) {
                            case "getRequestURI": return "/a.txt";
                            case "getContextPath": return "";
                            case "getPathInfo": return "/a.txt";
                            default: return defaultValue(m.getReturnType());
                        }
                    });
            TLStaticFileServlet servlet = new TLStaticFileServlet();
            Field rootField = TLStaticFileServlet.class.getDeclaredField("staticRoot");
            rootField.setAccessible(true);
            rootField.set(servlet, dir.toPath());
            Method doHead = TLStaticFileServlet.class.getDeclaredMethod("doHead", HttpServletRequest.class, HttpServletResponse.class);
            doHead.setAccessible(true);
            doHead.invoke(servlet, req, resp);
            check("16 doHead 返回头/长度且不读取输出流",
                    status[0] == 200 && length[0] == 3 && "text/plain;charset=UTF-8".equals(contentType[0])
                            && !streamCalled[0]);
        } finally {
            deleteRec(dir);
        }
    }

    static void testErrorAndAppCenter() throws Exception {
        // TLWError content null/non-string 不抛异常
        class ErrHarness extends TLWError {
            ErrHarness() { super("errHarness"); ifLog = false; }
            void call(Object content) {
                setError(null, createMsg().setParam("content", content));
            }
        }
        ErrHarness eh = new ErrHarness();
        boolean errThrew = false;
        try {
            eh.call(null);
            eh.call(123);
        } catch (Throwable t) {
            errThrew = true;
        }
        check("17 TLWError content null/非 String 不抛异常", !errThrew);

        TLWAPPCenter app = new TLWAPPCenter("appCenterParamsNull");
        Method defUser = TLWAPPCenter.class.getDeclaredMethod("getDefaultUser", Object.class, TLMsg.class);
        defUser.setAccessible(true);
        Method defClient = TLWAPPCenter.class.getDeclaredMethod("getDefaultClient", Object.class, TLMsg.class);
        defClient.setAccessible(true);
        boolean appThrew = false;
        TLMsg u = null, c = null;
        try {
            u = (TLMsg) defUser.invoke(app, null, app.createMsg());
            c = (TLMsg) defClient.invoke(app, null, app.createMsg());
        } catch (Throwable t) {
            appThrew = true;
        }
        check("18 TLWAPPCenter getDefaultUser/getDefaultClient params=null 不 NPE",
                !appThrew && u != null && c != null);
    }

    static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] cs = f.listFiles();
            if (cs != null) for (File c : cs) deleteRec(c);
        }
        f.delete();
    }

    static void check(String name, boolean ok) {
        if (ok) {
            pass++;
            System.out.println("[PASS] " + name);
        } else {
            fail++;
            System.out.println("[FAIL] " + name);
        }
    }
}
