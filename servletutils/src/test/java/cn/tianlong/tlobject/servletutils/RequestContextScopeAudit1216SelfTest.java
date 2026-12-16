package cn.tianlong.tlobject.servletutils;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * B4 请求上下文修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：线程 ID key、重名线程隔离、bind/clear 栈式兼容、同线程嵌套 enter/exit 恢复、
 * TLServletDispatch 嵌套 service 完整链路。
 */
public class RequestContextScopeAudit1216SelfTest {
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

    static HttpServletRequest request(String tag) {
        return (HttpServletRequest) Proxy.newProxyInstance(
                RequestContextScopeAudit1216SelfTest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class},
                (p, m, a) -> {
                    if ("getRequestURI".equals(m.getName())) return "/" + tag;
                    if ("toString".equals(m.getName())) return "request:" + tag;
                    return defaultValue(m.getReturnType());
                });
    }

    static HttpServletResponse response(String tag) {
        return (HttpServletResponse) Proxy.newProxyInstance(
                RequestContextScopeAudit1216SelfTest.class.getClassLoader(),
                new Class<?>[]{HttpServletResponse.class},
                (p, m, a) -> "toString".equals(m.getName()) ? "response:" + tag
                        : defaultValue(m.getReturnType()));
    }

    public static void main(String[] args) throws Exception {
        testMapKey();
        testBindClearStack();
        testConcurrentSameThreadName();
        testNestedScope();
        testDispatchNestedService();
        System.out.println("[RequestContextScopeAudit1216SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testMapKey() {
        check("1 mapKey 为当前线程 ID 字符串",
                TLRequestContext.mapKey().equals(String.valueOf(Thread.currentThread().getId())));
    }

    static void testBindClearStack() {
        HttpServletRequest ra = request("bindA");
        HttpServletResponse pa = response("bindA");
        HashMap<String, Object> da = new HashMap<>();
        da.put("k", "a");
        HttpServletRequest rb = request("bindB");
        HttpServletResponse pb = response("bindB");
        HashMap<String, Object> db = new HashMap<>();
        db.put("k", "b");

        TLRequestContext.bind(ra, pa, da);
        TLRequestContext.bind(rb, pb, db);
        check("2 bind 栈顶为内层上下文",
                TLRequestContext.request() == rb && TLRequestContext.response() == pb
                        && TLRequestContext.data() == db && "b".equals(TLRequestContext.getData("k")));
        TLRequestContext.putData("x", 1);
        check("3 put/get/removeData 作用于栈顶",
                ((Integer) TLRequestContext.getData("x")) == 1
                        && ((Integer) TLRequestContext.removeData("x")) == 1);
        TLRequestContext.clear();
        check("4 clear 弹出内层恢复外层",
                TLRequestContext.request() == ra && TLRequestContext.response() == pa
                        && TLRequestContext.data() == da && "a".equals(TLRequestContext.getData("k")));
        TLRequestContext.clear();
        check("5 栈空后上下文为 null", TLRequestContext.request() == null
                && TLRequestContext.response() == null && TLRequestContext.data() == null);
        TLRequestContext.clear();
    }

    static void testConcurrentSameThreadName() throws Exception {
        final Map<String, HttpServletRequest> requestMap = new ConcurrentHashMap<>();
        final Map<String, HttpServletResponse> responseMap = new ConcurrentHashMap<>();
        final Map<String, HashMap<String, Object>> threadDatas = new ConcurrentHashMap<>();
        final HttpServletRequest r1 = request("sameName1");
        final HttpServletRequest r2 = request("sameName2");
        final HttpServletResponse p1 = response("sameName1");
        final HttpServletResponse p2 = response("sameName2");
        final HashMap<String, Object> d1 = new HashMap<>();
        final HashMap<String, Object> d2 = new HashMap<>();
        final AtomicReference<String> err = new AtomicReference<>();
        final AtomicReference<HttpServletRequest> seen1 = new AtomicReference<>();
        final AtomicReference<HttpServletRequest> seen2 = new AtomicReference<>();
        final CountDownLatch entered = new CountDownLatch(2);
        final CountDownLatch release = new CountDownLatch(1);

        Thread t1 = new Thread(() -> runNamedScope(r1, p1, d1, requestMap, responseMap, threadDatas,
                "same-thread-name-b4", entered, release, seen1, err), "t1");
        Thread t2 = new Thread(() -> runNamedScope(r2, p2, d2, requestMap, responseMap, threadDatas,
                "same-thread-name-b4", entered, release, seen2, err), "t2");
        t1.start();
        t2.start();
        boolean bothEntered = entered.await(5, TimeUnit.SECONDS);
        int sizeWhileBoth = requestMap.size();
        release.countDown();
        t1.join(5000);
        t2.join(5000);

        check("6 重名线程并存时三张 Map 各自独立（按线程 ID 为 key）",
                bothEntered && err.get() == null && sizeWhileBoth == 2
                        && seen1.get() == r1 && seen2.get() == r2
                        && !TLRequestContext.mapKey().equals("same-thread-name-b4"));
        check("7 重名线程各自退出后 Map 清空且不误删对方",
                requestMap.isEmpty() && responseMap.isEmpty() && threadDatas.isEmpty());
    }

    static void runNamedScope(HttpServletRequest req, HttpServletResponse resp,
                              HashMap<String, Object> data,
                              Map<String, HttpServletRequest> requestMap,
                              Map<String, HttpServletResponse> responseMap,
                              Map<String, HashMap<String, Object>> threadDatas,
                              String duplicateName, CountDownLatch entered, CountDownLatch release,
                              AtomicReference<HttpServletRequest> seen, AtomicReference<String> err) {
        TLRequestContext.RequestScope scope = null;
        try {
            Thread.currentThread().setName(duplicateName);
            scope = TLRequestContext.enter(requestMap, responseMap, threadDatas, req, resp, data);
            String key = TLRequestContext.mapKey();
            if (TLRequestContext.request() != req || TLRequestContext.response() != resp
                    || requestMap.get(key) != req || responseMap.get(key) != resp
                    || threadDatas.get(key) != data)
                err.compareAndSet(null, "context mismatch in " + duplicateName);
            seen.set(TLRequestContext.request());
        } catch (Throwable t) {
            err.compareAndSet(null, t.toString());
        } finally {
            entered.countDown();
        }
        try {
            release.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (scope != null)
            scope.close();
        else
            TLRequestContext.clear();
    }

    static void testNestedScope() {
        Map<String, HttpServletRequest> requestMap = new ConcurrentHashMap<>();
        Map<String, HttpServletResponse> responseMap = new ConcurrentHashMap<>();
        Map<String, HashMap<String, Object>> threadDatas = new ConcurrentHashMap<>();
        HttpServletRequest outerReq = request("outer");
        HttpServletResponse outerResp = response("outer");
        HashMap<String, Object> outerData = new HashMap<>();
        outerData.put("who", "outer");
        HttpServletRequest innerReq = request("inner");
        HttpServletResponse innerResp = response("inner");
        HashMap<String, Object> innerData = new HashMap<>();
        innerData.put("who", "inner");

        TLRequestContext.RequestScope outer = TLRequestContext.enter(
                requestMap, responseMap, threadDatas, outerReq, outerResp, outerData);
        String key = TLRequestContext.mapKey();
        TLRequestContext.RequestScope inner = TLRequestContext.enter(
                requestMap, responseMap, threadDatas, innerReq, innerResp, innerData);
        boolean innerOk = TLRequestContext.request() == innerReq
                && TLRequestContext.response() == innerResp
                && TLRequestContext.data() == innerData
                && requestMap.get(key) == innerReq
                && responseMap.get(key) == innerResp
                && threadDatas.get(key) == innerData;
        inner.close();
        boolean restored = TLRequestContext.request() == outerReq
                && TLRequestContext.response() == outerResp
                && TLRequestContext.data() == outerData
                && requestMap.get(key) == outerReq
                && responseMap.get(key) == outerResp
                && threadDatas.get(key) == outerData;
        outer.close();
        boolean cleared = TLRequestContext.request() == null
                && TLRequestContext.response() == null
                && TLRequestContext.data() == null
                && requestMap.isEmpty() && responseMap.isEmpty() && threadDatas.isEmpty();
        check("8 同线程嵌套 enter 时内层覆盖", innerOk);
        check("9 嵌套退出恢复外层 Map 与 ThreadLocal", restored);
        check("10 最外层退出后彻底清理", cleared);
    }

    static class SilentFactory extends TLObjectFactory {
        SilentFactory() {
            super("requestScopeAuditFactory", (String) null);
        }

        @Override
        public void putLog(String content, LogLevel logLevel, String tag) {
        }
    }

    static class DispatchHarness extends TLServletDispatch {
        DispatchHarness(TLObjectFactory factory) {
            super("dispatchB4Test", factory);
        }

        void setup(Map<String, HttpServletRequest> reqMap,
                   Map<String, HttpServletResponse> respMap,
                   Map<String, HashMap<String, Object>> datas,
                   TLBaseModule app) {
            this.requestMap = reqMap;
            this.responseMap = respMap;
            this.threadDatas = datas;
            this.appCenter = app;
        }
    }

    static class NestedApp extends TLBaseModule {
        final DispatchHarness dispatch;
        final HttpServletRequest outerReq, innerReq;
        final HttpServletResponse outerResp, innerResp;
        final Map<String, HttpServletRequest> reqMap;
        final Map<String, HttpServletResponse> respMap;
        final Map<String, HashMap<String, Object>> datasMap;
        Object outerDataRef;
        Object innerDataRef;
        boolean outerEntryOk, innerEntryOk, outerRestoredOk;

        NestedApp(DispatchHarness dispatch, HttpServletRequest outerReq, HttpServletResponse outerResp,
                  HttpServletRequest innerReq, HttpServletResponse innerResp,
                  Map<String, HttpServletRequest> reqMap, Map<String, HttpServletResponse> respMap,
                  Map<String, HashMap<String, Object>> datasMap) {
            super("nestedAppB4");
            ifLog = false;
            this.dispatch = dispatch;
            this.outerReq = outerReq;
            this.outerResp = outerResp;
            this.innerReq = innerReq;
            this.innerResp = innerResp;
            this.reqMap = reqMap;
            this.respMap = respMap;
            this.datasMap = datasMap;
        }

        @Override
        protected TLBaseModule init() {
            return this;
        }

        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            return null;
        }

        @Override
        public TLMsg getMsg(Object fromWho, TLMsg msg) {
            HttpServletRequest current = TLRequestContext.request();
            String key = TLRequestContext.mapKey();
            if (current == outerReq) {
                outerDataRef = TLRequestContext.data();
                outerEntryOk = TLRequestContext.response() == outerResp
                        && reqMap.get(key) == outerReq
                        && respMap.get(key) == outerResp
                        && datasMap.get(key) == outerDataRef;
                try {
                    dispatch.service(innerReq, innerResp);
                } catch (java.io.IOException e) {
                    throw new RuntimeException(e);
                }
                outerRestoredOk = TLRequestContext.request() == outerReq
                        && TLRequestContext.response() == outerResp
                        && TLRequestContext.data() == outerDataRef
                        && reqMap.get(key) == outerReq
                        && respMap.get(key) == outerResp
                        && datasMap.get(key) == outerDataRef
                        && innerDataRef != null && innerDataRef != outerDataRef;
            } else if (current == innerReq) {
                innerDataRef = TLRequestContext.data();
                innerEntryOk = TLRequestContext.response() == innerResp
                        && reqMap.get(key) == innerReq
                        && respMap.get(key) == innerResp
                        && datasMap.get(key) == innerDataRef;
            }
            return null;
        }
    }

    static void testDispatchNestedService() throws Exception {
        SilentFactory factory = new SilentFactory();
        DispatchHarness dispatch = new DispatchHarness(factory);
        Map<String, HttpServletRequest> reqMap = new ConcurrentHashMap<>();
        Map<String, HttpServletResponse> respMap = new ConcurrentHashMap<>();
        Map<String, HashMap<String, Object>> datasMap = new ConcurrentHashMap<>();
        HttpServletRequest outerReq = request("dispatchOuter");
        HttpServletResponse outerResp = response("dispatchOuter");
        HttpServletRequest innerReq = request("dispatchInner");
        HttpServletResponse innerResp = response("dispatchInner");
        NestedApp app = new NestedApp(dispatch, outerReq, outerResp, innerReq, innerResp,
                reqMap, respMap, datasMap);
        dispatch.setup(reqMap, respMap, datasMap, app);

        dispatch.service(outerReq, outerResp);
        check("11 TLServletDispatch 嵌套 service 内层上下文正确",
                app.outerEntryOk && app.innerEntryOk);
        check("12 内层 service 返回后外层上下文/Map 完整恢复",
                app.outerRestoredOk);
        check("13 最外层 service 结束上下文清理干净",
                TLRequestContext.request() == null && TLRequestContext.response() == null
                        && TLRequestContext.data() == null
                        && reqMap.isEmpty() && respMap.isEmpty() && datasMap.isEmpty());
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
