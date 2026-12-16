package cn.tianlong.tlobject.servletutils.application;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.servletutils.TLRequestContext;

import javax.servlet.ServletContext;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;
import javax.servlet.http.HttpSessionBindingEvent;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static cn.tianlong.tlobject.base.TLParamString.RESULT;

/**
 * kimi消息对象分析1216 自测：Session 登录轮换/清理、OnlineListener、在线前缀、
 * Token 默认密钥策略（runnable main）。
 */
public class UserSessionAudit1216SelfTest {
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

    static class SessionHarness extends TLWUserInSession {
        final HttpSession session;
        final AtomicInteger changed = new AtomicInteger();
        final HttpServletRequest req;
        SessionHarness(HttpSession session, HttpServletRequest req) {
            super("sessionAudit1216");
            this.session = session;
            this.req = req;
        }
        @Override protected HttpSession getSesstion() { return session; }
        TLMsg login0(TLMsg m) { return login(null, m); }
        TLMsg save0(TLMsg m) { return saveData(null, m); }
    }

    static class OnlinePrefixHarness extends TLWUserInSession {
        final ServletContext ctx;
        OnlinePrefixHarness(ServletContext ctx) {
            super("onlinePrefixAudit1216");
            this.ctx = ctx;
        }
        @Override protected Object getModuleInFactory(String name) {
            if ("servletContext".equals(name)) return ctx;
            return null;
        }
        HashMap<String, Object> info(String userid) { return getOnlineUserInfo(userid); }
    }

    static class TokenHarness2 extends TLWUserByToken {
        TokenHarness2() { super("tokenAudit1216"); }
        Object init0() { return init(); }
        void setSecret(String s) { tokenSecret = s; }
        void setAllow(boolean b) { allowDefaultTokenSecret = b; }
    }

    public static void main(String[] args) throws Exception {
        testSessionLogin();
        testOnlineListenerAndPrefix();
        testTokenDefaultSecret();
        System.out.println("[UserSessionAudit1216SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testSessionLogin() throws Exception {
        Map<String, Object> attrs = new HashMap<>();
        HttpSession session = (HttpSession) Proxy.newProxyInstance(
                UserSessionAudit1216SelfTest.class.getClassLoader(),
                new Class<?>[]{HttpSession.class},
                (p, m, a) -> {
                    switch (m.getName()) {
                        case "getAttribute": return attrs.get(a[0]);
                        case "setAttribute":
                            if (a[1] == null) attrs.remove(a[0]); else attrs.put((String) a[0], a[1]);
                            return null;
                        case "removeAttribute": attrs.remove(a[0]); return null;
                        case "getId": return "s1";
                        default: return defaultValue(m.getReturnType());
                    }
                });
        AtomicInteger changed = new AtomicInteger();
        HttpServletRequest req = (HttpServletRequest) Proxy.newProxyInstance(
                UserSessionAudit1216SelfTest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class},
                (p, m, a) -> {
                    if ("changeSessionId".equals(m.getName())) { changed.incrementAndGet(); return "new-id"; }
                    return defaultValue(m.getReturnType());
                });
        SessionHarness user = new SessionHarness(session, req);
        TLRequestContext.bind(req, (HttpServletResponse) Proxy.newProxyInstance(
                        UserSessionAudit1216SelfTest.class.getClassLoader(),
                        new Class<?>[]{HttpServletResponse.class},
                        (p, m, a) -> defaultValue(m.getReturnType())),
                new HashMap<>());
        try {
            HashMap<String, Object> data = new HashMap<>();
            data.put("k", "v");
            TLMsg r1 = user.login0(user.createMsg().setParam("userid", "u1").setParam("group", "g1")
                    .setParam("datas", data));
            check("1 登录成功", r1 != null && r1.parseBoolean(RESULT, false));
            check("2 登录轮换 Session ID", changed.get() == 1);
            check("3 登录写入 group/userdatas", "g1".equals(attrs.get("group")) && attrs.get("datas") == data);

            TLMsg r2 = user.login0(user.createMsg().setParam("userid", "u2"));
            check("4 切换账号未提供 group/userdatas 时清除旧值",
                    r2 != null && r2.parseBoolean(RESULT, false)
                            && !attrs.containsKey("group") && !attrs.containsKey("datas")
                            && String.valueOf(attrs.get("userid")).endsWith("u2"));
            check("5 两次登录均轮换 Session ID", changed.get() == 2);

            TLMsg saved = user.save0(user.createMsg().setParam("a", "1"));
            check("6 saveData 同步写入并重新 setAttribute", saved != null && saved.parseBoolean(RESULT, false)
                    && attrs.get("datas") instanceof Map
                    && "1".equals(((Map<?, ?>) attrs.get("datas")).get("a")));
        } finally {
            TLRequestContext.clear();
        }
    }

    static void testOnlineListenerAndPrefix() throws Exception {
        final Map<String, Object> ctxAttrs = new HashMap<>();
        ctxAttrs.put("userTable", new HashMap<String, Object>());
        ServletContext ctx = (ServletContext) Proxy.newProxyInstance(
                UserSessionAudit1216SelfTest.class.getClassLoader(),
                new Class<?>[]{ServletContext.class},
                (p, m, a) -> {
                    switch (m.getName()) {
                        case "getAttribute": return ctxAttrs.get(a[0]);
                        case "setAttribute": ctxAttrs.put((String) a[0], a[1]); return null;
                        default: return defaultValue(m.getReturnType());
                    }
                });
        OnlineListener listener = new OnlineListener();
        listener.contextInitialized(new javax.servlet.ServletContextEvent(ctx));
        final String[] sid = {"s1"};
        HttpSession session = (HttpSession) Proxy.newProxyInstance(
                UserSessionAudit1216SelfTest.class.getClassLoader(),
                new Class<?>[]{HttpSession.class},
                (p, m, a) -> {
                    if ("getId".equals(m.getName())) return sid[0];
                    return defaultValue(m.getReturnType());
                });
        listener.attributeAdded(new HttpSessionBindingEvent(session, "userid", "u1"));
        Map<String, Object> table = (Map<String, Object>) ctxAttrs.get("userTable");
        Map<String, Object> info = (Map<String, Object>) table.get("s1");
        check("7 attributeAdded 写入在线表", info != null && "u1".equals(info.get("userid")));
        long t1 = info == null ? 0 : ((Number) info.get("logintime")).longValue();
        Thread.sleep(5);
        listener.attributeReplaced(new HttpSessionBindingEvent(session, "userid", "u2"));
        info = (Map<String, Object>) table.get("s1");
        check("8 attributeReplaced 更新 userid 并刷新 logintime", info != null && "u2".equals(info.get("userid"))
                && ((Number) info.get("logintime")).longValue() > t1);
        listener.attributeRemoved(new HttpSessionBindingEvent(session, "userid", "u2"));
        check("9 attributeRemoved 移除在线记录", !table.containsKey("s1"));

        // 在线前缀碰撞：另一模块的 userid 不能被本模块误匹配
        Map<String, Object> userTable = new HashMap<>();
        Map<String, Object> other = new HashMap<>();
        other.put("userid", "app.otherxyz");
        userTable.put("sid2", other);
        ctxAttrs.put("userTable", userTable);
        OnlinePrefixHarness h = new OnlinePrefixHarness(ctx);
        h.useridPrefix = "app.user.";
        h.useridPrefixLength = "app.user.".length();
        check("10 getOnlineUserInfo 不误匹配其他模块 userid", h.info("xyz") == null);
    }

    static void testTokenDefaultSecret() {
        TokenHarness2 t = new TokenHarness2();
        check("11 默认 tokenSecret 拒绝启动", t.init0() == null);
        TokenHarness2 t2 = new TokenHarness2();
        t2.setSecret("a-strong-secret");
        check("12 自定义 tokenSecret 正常启动", t2.init0() != null);
        TokenHarness2 t3 = new TokenHarness2();
        t3.setAllow(true);
        check("13 显式 allowDefaultTokenSecret=true 兼容启动", t3.init0() != null);
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
