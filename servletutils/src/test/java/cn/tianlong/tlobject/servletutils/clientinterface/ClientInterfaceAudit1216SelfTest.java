package cn.tianlong.tlobject.servletutils.clientinterface;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.servletutils.clientinterface.TLWebChannel;
import cn.tianlong.tlobject.servletutils.TLWServModule;

import javax.servlet.ReadListener;
import javax.servlet.ServletInputStream;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;

import static cn.tianlong.tlobject.base.TLParamString.RESULT;
import static cn.tianlong.tlobject.servletutils.TLParamString.*;

/**
 * kimi消息对象分析1216 自测：JSON varname 白名单、responseWrite 失败标志、
 * SSE 注册失败/多行帧、Thymeleaf 空上下文（runnable main）。
 */
public class ClientInterfaceAudit1216SelfTest {
    static int pass = 0, fail = 0;
    static final TLObjectFactory FACTORY = new TLObjectFactory("audit1216Factory", (String) null);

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

    static class JsonHarness extends TLWJsonInInterface {
        final HttpServletRequest req;
        JsonHarness(HttpServletRequest req) { super("jsonAudit1216"); this.req = req; init(); }
        @Override protected HttpServletRequest getRequest() { return req; }
        TLMsg read(TLMsg msg) { return getDataFromUser(null, msg); }
    }

    static class OutHarness extends TLWJsonDataOutInterface {
        final HttpServletResponse resp;
        OutHarness(HttpServletResponse resp) { super("outAudit1216", FACTORY); this.resp = resp; }
        @Override protected HttpServletResponse getResponse() { return resp; }
        TLMsg write(String content) { return responseWrite(content, "UTF-8"); }
    }

    static class SseHarness extends TLWSSEOutInterface {
        final HttpServletResponse resp;
        TLMsg registered;
        SseHarness(HttpServletResponse resp) { super("sseAudit1216", FACTORY); this.resp = resp; }
        @Override protected HttpServletResponse getResponse() { return resp; }
        @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
            registered = msg;
            return createMsg().setParam(RESULT, true);
        }
        TLMsg put(TLMsg msg) { return putDataToUser(null, msg); }
    }

    static class ThymeleafHarness extends TLThymeleafOutInterface {
        ThymeleafHarness() { super("thAudit1216"); }
        @Override protected HttpServletRequest getRequest() { return null; }
        @Override protected HttpServletResponse getResponse() { return null; }
        void installTemplate() {
            templates = new java.util.HashMap<>();
            java.util.HashMap<String, String> t = new java.util.HashMap<>();
            t.put("template", "tpl");
            templates.put("d1", t);
        }
        TLMsg put(TLMsg msg) { return putDataToUser(null, msg); }
        TLMsg makeTemplateMsg() {
            TLMsg msg = createMsg();
            outData od = creatOutDataMsg("d1");
            od.addData("x", "y");
            msg.setParam("outData", od);
            return msg;
        }
    }

    public static void main(String[] args) throws Exception {
        testJsonVarname();
        testResponseWriteFlags();
        testSse();
        testThymeleaf();
        System.out.println("[ClientInterfaceAudit1216SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testJsonVarname() {
        final byte[] body = "{\"a\":\"1\",\"password\":\"secret\"}".getBytes(StandardCharsets.UTF_8);
        ServletInputStream in = new ServletInputStream() {
            int pos = 0;
            @Override public int read() { return pos < body.length ? (body[pos++] & 0xff) : -1; }
            @Override public boolean isFinished() { return pos >= body.length; }
            @Override public boolean isReady() { return true; }
            @Override public void setReadListener(ReadListener l) { }
        };
        HttpServletRequest req = (HttpServletRequest) Proxy.newProxyInstance(
                ClientInterfaceAudit1216SelfTest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class},
                (p, m, a) -> {
                    if ("getInputStream".equals(m.getName())) return in;
                    return defaultValue(m.getReturnType());
                });
        JsonHarness h = new JsonHarness(req);
        TLMsg r1 = h.read(h.createMsg().setParam(CLIENT_P_VARNAME, new String[]{"a"}));
        check("1 JSON 输入按 varname 白名单过滤（不泄露 password）",
                r1 != null && "1".equals(r1.getParam("a")) && r1.getParam("password") == null);
        // 重新构造流（body 已被消费）：单独测试通配 * 时换新流
        final byte[] body2 = body.clone();
        ServletInputStream in2 = new ServletInputStream() {
            int pos = 0;
            @Override public int read() { return pos < body2.length ? (body2[pos++] & 0xff) : -1; }
            @Override public boolean isFinished() { return pos >= body2.length; }
            @Override public boolean isReady() { return true; }
            @Override public void setReadListener(ReadListener l) { }
        };
        HttpServletRequest req2 = (HttpServletRequest) Proxy.newProxyInstance(
                ClientInterfaceAudit1216SelfTest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class},
                (p, m, a) -> {
                    if ("getInputStream".equals(m.getName())) return in2;
                    return defaultValue(m.getReturnType());
                });
        JsonHarness h2 = new JsonHarness(req2);
        TLMsg r2 = h2.read(h2.createMsg().setParam(CLIENT_P_VARNAME, new String[]{"*"}));
        check("2 JSON 输入 varname=* 保持全量", r2 != null && "secret".equals(r2.getParam("password")));
    }

    static void testResponseWriteFlags() {
        OutHarness nullOut = new OutHarness(null);
        TLMsg r1 = nullOut.write("hi");
        check("3 response 缺失返回失败标志", !r1.parseBoolean(RESULT, true)
                && r1.parseBoolean("writeFailed", false) && "hi".equals(r1.getParam(CLIENT_R_OUTCONTENT)));

        HttpServletResponse bad = (HttpServletResponse) Proxy.newProxyInstance(
                ClientInterfaceAudit1216SelfTest.class.getClassLoader(),
                new Class<?>[]{HttpServletResponse.class},
                (p, m, a) -> {
                    if ("getWriter".equals(m.getName())) throw new IOException("broken pipe");
                    return defaultValue(m.getReturnType());
                });
        OutHarness badOut = new OutHarness(bad);
        TLMsg r2 = badOut.write("hi");
        check("4 IO 写入失败返回 writeFailed 且 RESULT=false", !r2.parseBoolean(RESULT, true)
                && r2.parseBoolean("writeFailed", false));

        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        HttpServletResponse good = (HttpServletResponse) Proxy.newProxyInstance(
                ClientInterfaceAudit1216SelfTest.class.getClassLoader(),
                new Class<?>[]{HttpServletResponse.class},
                (p, m, a) -> {
                    if ("getWriter".equals(m.getName())) return pw;
                    return defaultValue(m.getReturnType());
                });
        TLMsg r3 = new OutHarness(good).write("ok");
        check("5 正常写出 RESULT=true 且 writeFailed=false", r3.parseBoolean(RESULT, false)
                && !r3.parseBoolean("writeFailed", true) && "ok".equals(sw.toString()));
    }

    static void testSse() throws Exception {
        // getWriter 失败：不注册、返回失败
        HttpServletResponse bad = (HttpServletResponse) Proxy.newProxyInstance(
                ClientInterfaceAudit1216SelfTest.class.getClassLoader(),
                new Class<?>[]{HttpServletResponse.class},
                (p, m, a) -> {
                    if ("getWriter".equals(m.getName())) throw new IOException("no writer");
                    return defaultValue(m.getReturnType());
                });
        SseHarness badSse = new SseHarness(bad);
        TLMsg r1 = badSse.put(badSse.createMsg().setParam("sseRegister", true)
                .setParam("sseOwner", "owner").setParam("sseKey", "k1"));
        check("6 getWriter 失败时不注册且返回失败",
                r1 != null && !r1.parseBoolean(RESULT, true) && badSse.registered == null);

        // 成功注册 + 多行数据帧
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        HttpServletResponse good = (HttpServletResponse) ProxyCompat.response(pw);
        SseHarness sse = new SseHarness(good);
        TLMsg r2 = sse.put(sse.createMsg().setParam("sseRegister", true)
                .setParam("sseOwner", "owner").setParam("sseKey", "k2"));
        check("7 通道可用时正常注册", r2 != null && r2.parseBoolean(RESULT, false) && sse.registered != null);
        TLWebChannel ch = sse.registered == null ? null : (TLWebChannel) sse.registered.getParam("channel");
        if (ch != null) {
            ch.write("line1\nline2\r\nline3");
            ch.close();
        }
        String frame = sw.toString();
        check("8 SSE 多行数据每行带 data: 前缀且无裸注入",
                frame.equals("data: line1\ndata: line2\ndata: line3\n\n"));
    }

    static void testThymeleaf() {
        ThymeleafHarness th = new ThymeleafHarness();
        th.installTemplate();
        TLMsg msg = th.makeTemplateMsg();
        boolean threw = false;
        TLMsg r = null;
        try {
            r = th.put(msg);
        } catch (Throwable t) {
            threw = true;
        }
        check("9 Thymeleaf 无 request/response 上下文不 NPE 且返回失败",
                !threw && r != null && !r.parseBoolean(RESULT, true));
    }

    static class ProxyCompat {
        static HttpServletResponse response(PrintWriter pw) {
            return (HttpServletResponse) Proxy.newProxyInstance(
                    ClientInterfaceAudit1216SelfTest.class.getClassLoader(),
                    new Class<?>[]{HttpServletResponse.class},
                    (p, m, a) -> {
                        if ("getWriter".equals(m.getName())) return pw;
                        return defaultValue(m.getReturnType());
                    });
        }
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
