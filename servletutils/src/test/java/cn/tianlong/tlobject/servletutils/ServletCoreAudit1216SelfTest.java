package cn.tianlong.tlobject.servletutils;

import cn.tianlong.tlobject.base.TLMsg;

import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/**
 * kimi消息对象分析1216 自测：通配 msgId、请求上下文线程隔离、多段路由清 client、
 * 未就绪 503、关闭标志 volatile（runnable main）。
 */
public class ServletCoreAudit1216SelfTest {
    static int pass = 0, fail = 0;

    static class UrlMapHarness extends TLWUrlMap {
        UrlMapHarness(String name) { super(name); }
        TLMsg wildcard(TLMsg m, String action) { return createWildcardMsg(m, action); }
        TLMsg route(TLMsg dmsg) {
            try {
                java.lang.reflect.Method m = TLWUrlMap.class.getDeclaredMethod("doWithUrlMsg", TLMsg.class);
                m.setAccessible(true);
                return (TLMsg) m.invoke(this, dmsg);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    static class CtxHarness extends TLWServModule {
        CtxHarness() { super("ctxHarnessAudit1216"); }
        @Override protected cn.tianlong.tlobject.base.TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        HttpServletRequest req() { return getRequest(); }
        Object data(String k) { return getThreadData(k); }
        void put(String k, Object v) { setThreadData(k, v); }
    }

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

    public static void main(String[] args) throws Exception {
        testWildcardMsgId();
        testContextIsolationAndClientClear();
        testNotReady503AndFlags();
        System.out.println("[ServletCoreAudit1216SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testWildcardMsgId() {
        UrlMapHarness map = new UrlMapHarness("mapAudit1216");
        TLMsg src = map.createMsg().setDestination("homepage").setMsgId("getUrlFile")
                .setParam("clientUser", "tokenUser");
        TLMsg dmsg = map.wildcard(src, "anything");
        check("1 通配映射复制 msgId（无 action 时不再丢失路由键）",
                dmsg != null && "getUrlFile".equals(dmsg.getMsgId()) && dmsg.getAction() == null);
    }

    static void testContextIsolationAndClientClear() throws Exception {
        CtxHarness h = new CtxHarness();
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(2);
        AtomicReference<Object> err = new AtomicReference<>();
        AtomicReference<HttpServletRequest> seenA = new AtomicReference<>();
        AtomicReference<HttpServletRequest> seenB = new AtomicReference<>();
        final HttpServletRequest reqA = (HttpServletRequest) Proxy.newProxyInstance(
                ServletCoreAudit1216SelfTest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class},
                (p, m, a) -> "A".equals(m.getName()) ? "A" : defaultValue(m.getReturnType()));
        final HttpServletRequest reqB = (HttpServletRequest) Proxy.newProxyInstance(
                ServletCoreAudit1216SelfTest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class},
                (p, m, a) -> "B".equals(m.getName()) ? "B" : defaultValue(m.getReturnType()));
        for (int i = 0; i < 2; i++) {
            final boolean isA = i == 0;
            Thread t = new Thread(() -> {
                try {
                    Thread.currentThread().setName("same-pool-thread-name");
                    HashMap<String, Object> d = new HashMap<>();
                    d.put("who", isA ? "A" : "B");
                    TLRequestContext.bind(isA ? reqA : reqB, null, d);
                    start.await();
                    if (isA) seenA.set(h.req()); else seenB.set(h.req());
                    Object who = h.data("who");
                    if ((isA && !"A".equals(who)) || (!isA && !"B".equals(who)))
                        err.set("threadlocal data mismatch " + who);
                } catch (Throwable e) {
                    err.set(e);
                } finally {
                    TLRequestContext.clear();
                    done.countDown();
                }
            });
            t.start();
        }
        start.countDown();
        done.await();
        check("2 同名线程的请求上下文由 ThreadLocal 隔离",
                err.get() == null && seenA.get() == reqA && seenB.get() == reqB);

        // 多段路由：前一段设置 client，后一段未配 clientType 必须清除
        HashMap<String, Object> ctx = new HashMap<>();
        ctx.put("client", "jsonClient");
        TLRequestContext.bind(reqA, null, ctx);
        UrlMapHarness map = new UrlMapHarness("mapRouteAudit1216");
        TLMsg dmsg = map.createMsg().setParam("beforeAction", "direct").setParam("clientVars", new String[]{"*"});
        try {
            map.route(dmsg);
        } catch (Throwable ignored) {
        } finally {
            check("3 路由未配 clientType 时清除上一段 client", ctx.get("client") == null);
            TLRequestContext.clear();
        }
    }

    static void testNotReady503AndFlags() throws Exception {
        final int[] status = {200};
        StringWriter sw = new StringWriter();
        HttpServletResponse resp = (HttpServletResponse) Proxy.newProxyInstance(
                ServletCoreAudit1216SelfTest.class.getClassLoader(),
                new Class<?>[]{HttpServletResponse.class},
                (p, m, a) -> {
                    if ("setStatus".equals(m.getName())) { status[0] = (Integer) a[0]; return null; }
                    if ("getWriter".equals(m.getName())) return new PrintWriter(sw);
                    return defaultValue(m.getReturnType());
                });
        TLServletDispatch dispatch = new TLServletDispatch("dispatchAudit1216", null);
        dispatch.service((ServletRequest) null, resp);
        check("4 TLServletDispatch 未就绪返回 503 且输出提示",
                status[0] == 503 && sw.toString().contains("服务未就绪"));

        status[0] = 200;
        StringWriter sw2 = new StringWriter();
        HttpServletResponse resp2 = (HttpServletResponse) Proxy.newProxyInstance(
                ServletCoreAudit1216SelfTest.class.getClassLoader(),
                new Class<?>[]{HttpServletResponse.class},
                (p, m, a) -> {
                    if ("setStatus".equals(m.getName())) { status[0] = (Integer) a[0]; return null; }
                    if ("getWriter".equals(m.getName())) return new PrintWriter(sw2);
                    return defaultValue(m.getReturnType());
                });
        TLServlet servlet = new TLServlet();
        servlet.service(null, (ServletResponse) resp2);
        check("5 TLServlet 初始化依赖缺失返回 503", status[0] == 503 && sw2.toString().contains("服务未就绪"));

        check("6 TLServletDispatch.isStartup volatile", isVolatile(TLServletDispatch.class, "isStartup"));
        check("7 TLServletFactory.isStartup volatile", isVolatile(TLServletFactory.class, "isStartup"));
        check("8 TLWWebSite.ifOpen volatile", isVolatile(TLWWebSite.class, "ifOpen"));
    }

    static boolean isVolatile(Class<?> cls, String field) throws Exception {
        Field f = cls.getDeclaredField(field);
        return Modifier.isVolatile(f.getModifiers());
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
