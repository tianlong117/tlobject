package cn.tianlong.tlobject.servletutils;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.network.common.TLJWT;
import cn.tianlong.tlobject.servletutils.application.TLWUserByToken;
import cn.tianlong.tlobject.servletutils.application.TLWUserInSession;
import cn.tianlong.tlobject.servletutils.clientinterface.TLWDirectInInterface;

import javax.servlet.ReadListener;
import javax.servlet.ServletInputStream;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpSession;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

import static cn.tianlong.tlobject.base.TLParamString.RESULT;

/**
 * servletutils 分析1213 修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：appCenter url 解析/stop、urlMap 归一化与通配映射参数、请求体换行保留、
 * 会话登录/保存空值防御、过期 token 拒绝。失败退出码 1。
 */
public class ServletUtilsHardeningSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        testAppCenterUrl();
        testStop();
        testUrlMapConvert();
        testAppCenterNullContextParam();
        testWildcardMsg();
        testReadBodyKeepsNewlines();
        testUserInSession();
        testTokenUser();
        System.out.println("[ServletUtilsHardeningSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    // ---------- appCenter：uri → url ----------
    static void testAppCenterUrl() {
        TLWAPPCenter app = new TLWAPPCenter("appCenterUrlTest");
        app.prefixUrl = "/";          // root context + 默认 tlobjectPath
        check("1 prefixUrl=/ 不截首斜杠（/baidu）", "/baidu".equals(app.resolveUrlFromUri("/baidu")));
        app.prefixUrl = "/api";
        check("2 正常前缀截取（/api/chat → /chat）", "/chat".equals(app.resolveUrlFromUri("/api/chat")));
        check("3 uri 等于前缀 → 根路径", "/".equals(app.resolveUrlFromUri("/api")));
        check("4 同名前缀不误截（/apiary/x）", "/apiary/x".equals(app.resolveUrlFromUri("/apiary/x")));
        app.prefixUrl = "/app";
        check("5 不匹配前缀保留完整 uri", "/other/x".equals(app.resolveUrlFromUri("/other/x")));
        app.prefixUrl = null;
        check("6 prefixUrl=null 保留完整 uri", "/x".equals(app.resolveUrlFromUri("/x")));
    }

    // ---------- appCenter：stop 对四个入口都生效 ----------
    static void testStop() throws Exception {
        TLWAPPCenter app = new TLWAPPCenter("appCenterStopTest");
        TLServletDispatch dispatch = new TLServletDispatch("dispatchTest", null);
        app.setFilter(dispatch);
        invokeStop(app);
        check("7 stop 关闭 TLServletDispatch", !dispatch.isStartup);

        TLServlet servlet = new TLServlet();
        app.setFilter(servlet);
        invokeStop(app);
        check("8 stop 关闭 TLServlet", !servlet.isStartup);

        TLServletFactory factory = new TLServletFactory();
        app.setFilter(factory);
        invokeStop(app);
        check("9 stop 关闭 TLServletFactory", !factory.isStartup);

        TLFilterWithSingleFactory filter = new TLFilterWithSingleFactory();
        app.setFilter(filter);
        invokeStop(app);
        check("10 stop 关闭 TLFilterWithSingleFactory", !filter.isStartup);
    }

    static void invokeStop(TLWAPPCenter app) throws Exception {
        Method m = TLWAPPCenter.class.getDeclaredMethod("stop", Object.class, TLMsg.class);
        m.setAccessible(true);
        m.invoke(app, null, app.createMsg());
    }

    // ---------- appCenter：无 ServletContext 时 setModuleParams 不 NPE ----------
    static void testAppCenterNullContextParam() {
        TLWAPPCenter app = new TLWAPPCenter("appCenterNullCtxTest");
        try {
            java.lang.reflect.Field paramsField =
                    Class.forName("cn.tianlong.tlobject.base.TLBaseModule").getDeclaredField("params");
            paramsField.setAccessible(true);
            paramsField.set(app, new HashMap<String, String>());
            java.lang.reflect.Method setParams = TLWAPPCenter.class.getDeclaredMethod("setModuleParams");
            setParams.setAccessible(true);
            setParams.invoke(app);
            check("controller 无 context 回退 tlobjectPath（不 NPE）",
                    "/".equals(app.prefixUrl));
        } catch (Throwable t) {
            check("controller 无 context 回退 tlobjectPath（异常：" + t + "）", false);
        }
    }

    // ---------- urlMap：clientVars/varType 归一化幂等 ----------
    static void testUrlMapConvert() {
        TLWUrlMap urlMap = new TLWUrlMap("urlMapConvertTest");
        HashMap<String, ArrayList<TLMsg>> table = new HashMap<>();
        ArrayList<TLMsg> list = new ArrayList<>();
        TLMsg json = urlMap.createMsg().setParam("varType", "json");
        TLMsg raw = urlMap.createMsg().setParam("clientVars", "a;b");
        list.add(json);
        list.add(raw);
        table.put("/x", list);
        urlMap.urlMapTable = table;

        urlMap.setClientVarToArray();
        check("11 varType=json 转为 jsonInInterface", "jsonInInterface".equals(json.getParam("inInterface")));
        check("12 varType 已移除", json.isNull("varType"));
        check("13 json 路由默认 clientVars=*", eqArr((String[]) json.getParam("clientVars"), "*"));
        check("14 clientVars 字符串拆成数组", eqArr((String[]) raw.getParam("clientVars"), "a", "b"));

        boolean ok;
        try {
            urlMap.setClientVarToArray();     // 幂等：String[] 不能再被 (String) 强转
            ok = true;
        } catch (Exception e) {
            ok = false;
        }
        check("15 重复归一化不抛异常", ok);
        check("16 幂等后 clientVars 不变", eqArr((String[]) raw.getParam("clientVars"), "a", "b"));
    }

    // ---------- urlMap：通配映射不丢配置 ----------
    static void testWildcardMsg() {
        TLWUrlMap urlMap = new TLWUrlMap("urlMapWildcardTest");
        TLMsg smsg = urlMap.createMsg().setDestination("homepage")
                .setParam("default", "index").setParam("bd", "baidu")
                .setParam("clientUser", "tokenUser").setParam("beforeAction", "direct");
        TLMsg dmsg = urlMap.createWildcardMsg(smsg, "bd");
        check("17 通配映射按 url 段选 action", dmsg != null && "baidu".equals(dmsg.getAction()));
        check("18 通配映射复制 destination", dmsg != null && "homepage".equals(dmsg.getDestination()));
        check("19 通配映射复制 clientUser", dmsg != null && "tokenUser".equals(dmsg.getParam("clientUser")));
        check("20 通配映射复制 beforeAction", dmsg != null && "direct".equals(dmsg.getParam("beforeAction")));
        check("21 通配映射不夹带动作表参数", dmsg != null && dmsg.isNull("bd") && dmsg.isNull("default"));

        TLMsg none = urlMap.createWildcardMsg(
                urlMap.createMsg().setDestination("m").setParam("clientUser", "u"), "zzz");
        check("22 无匹配且无 default 返回 null", none == null);

        TLMsg explicit = urlMap.createWildcardMsg(
                urlMap.createMsg().setDestination("m").setAction("fixedAction").setParam("default", "x"), "y");
        check("23 配置显式 action 优先", explicit != null && "fixedAction".equals(explicit.getAction()));
    }

    // ---------- 请求体读取保留换行 ----------
    static void testReadBodyKeepsNewlines() {
        final byte[] body = "line1\nline2\r\nline3".getBytes(StandardCharsets.UTF_8);
        ServletInputStream in = new ServletInputStream() {
            private int pos = 0;
            @Override public int read() {
                return pos < body.length ? (body[pos++] & 0xff) : -1;
            }
            @Override public boolean isFinished() { return pos >= body.length; }
            @Override public boolean isReady() { return true; }
            @Override public void setReadListener(ReadListener listener) { }
        };
        final HttpServletRequest req = proxy(HttpServletRequest.class, (p, m, a) -> {
            if ("getInputStream".equals(m.getName())) return in;
            return defaultValue(m);
        });
        TLMsg r = new DirectInHarness(req).read();
        String content = r == null ? null : (String) r.getParam("content");
        check("24 readLine 不再丢换行", "line1\nline2\r\nline3".equals(content));
    }

    // ---------- 会话用户：saveData 无参数 / login 缺 userid ----------
    static void testUserInSession() {
        final Map<String, Object> attrs = new HashMap<>();
        final HttpSession session = proxy(HttpSession.class, (p, m, a) -> {
            switch (m.getName()) {
                case "getAttribute":
                    return attrs.get(a[0]);
                case "setAttribute":
                    if (a[1] == null) attrs.remove(a[0]);
                    else attrs.put((String) a[0], a[1]);
                    return null;
                case "removeAttribute":
                    attrs.remove(a[0]);
                    return null;
                case "getId":
                    return "s1";
                default:
                    return defaultValue(m);
            }
        });
        SessionHarness user = new SessionHarness(session);

        TLMsg saved = user.save(user.createMsg());
        check("25 saveData 无参数不 NPE 且返回成功", saved != null && saved.parseBoolean(RESULT, false));
        check("26 saveData 无参数不建数据", attrs.isEmpty());

        TLMsg bad = user.login0(user.createMsg());      // 无 userid
        check("27 login 缺 userid 返回失败", bad != null && !bad.parseBoolean(RESULT, true));
        check("28 login 缺 userid 不写属性", !attrs.containsKey("userid"));

        TLMsg good = user.login0(user.createMsg().setParam("userid", "u1"));
        check("29 login 正常返回成功", good != null && good.parseBoolean(RESULT, false));
        check("30 login 写入 userid 属性", attrs.get("userid") != null);
    }

    // ---------- token 用户：过期 token 拒绝登录 ----------
    static void testTokenUser() {
        HashMap<String, String> claims = new HashMap<>();
        claims.put("userid", "u1");
        claims.put("username", "n1");
        claims.put("role", "guest");
        String secret = "tlwuserbytoken20190719";
        String valid = TLJWT.getToken(claims, secret, 5, "cn.tianlong");
        String expired = TLJWT.getToken(claims, secret, -1, "cn.tianlong");

        TokenHarness tokenUser = new TokenHarness();
        TLMsg r1 = tokenUser.login0(tokenUser.createMsg().setParam("token", expired));
        check("31 过期 token 返回 null（不当已登录）", r1 == null);
        TLMsg r2 = tokenUser.login0(tokenUser.createMsg().setParam("token", valid));
        check("32 有效 token 正常登录", r2 != null && "u1".equals(r2.getParam("userid")));
    }

    // ---------- 测试用 Harness（匿名类方法不可从父类型调用，用命名子类暴露 protected 方法） ----------
    static class DirectInHarness extends TLWDirectInInterface {
        private final HttpServletRequest req;
        DirectInHarness(HttpServletRequest req) {
            super("directInBodyTest");
            this.req = req;
        }
        @Override protected HttpServletRequest getRequest() { return req; }
        TLMsg read() { return getContentFromUser(null, createMsg()); }
    }

    static class SessionHarness extends TLWUserInSession {
        private final HttpSession session;
        SessionHarness(HttpSession session) {
            super("userSessionTest");
            this.session = session;
        }
        @Override protected HttpSession getSesstion() { return session; }
        TLMsg save(TLMsg m) { return saveData(null, m); }
        TLMsg login0(TLMsg m) { return login(null, m); }
    }

    static class TokenHarness extends TLWUserByToken {
        TokenHarness() { super("tokenTest"); }
        TLMsg login0(TLMsg m) { return login(null, m); }
    }

    // ---------- 工具 ----------
    static boolean eqArr(String[] arr, String... expected) {
        if (arr == null || arr.length != expected.length) return false;
        for (int i = 0; i < expected.length; i++)
            if (!expected[i].equals(arr[i])) return false;
        return true;
    }

    static Object defaultValue(Method m) {
        Class<?> t = m.getReturnType();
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

    @SuppressWarnings("unchecked")
    static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class[]{type}, handler);
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
