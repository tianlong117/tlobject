package cn.tianlong.tlobject.servletutils;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.util.HashMap;

/**
 * 当前请求的线程绑定上下文。
 *
 * <p>旧实现用 {@code Thread.currentThread().getName()} 作为 request/response/threadDatas
 * 三张共享 Map 的 key：同步容器线程下可用，但不同容器/线程池同名线程会互相覆盖，
 * finally remove 也可能删掉另一请求的上下文。这里用 ThreadLocal 做权威来源，
 * 三张 Map 仍保留给入口清理统计/旧代码兼容读取。</p>
 */
public final class TLRequestContext {
    private static final ThreadLocal<HttpServletRequest> REQUEST = new ThreadLocal<>();
    private static final ThreadLocal<HttpServletResponse> RESPONSE = new ThreadLocal<>();
    private static final ThreadLocal<HashMap<String, Object>> DATAS = new ThreadLocal<>();

    private TLRequestContext() { }

    public static void bind(HttpServletRequest request, HttpServletResponse response,
                            HashMap<String, Object> datas) {
        REQUEST.set(request);
        RESPONSE.set(response);
        DATAS.set(datas);
    }

    public static void clear() {
        REQUEST.remove();
        RESPONSE.remove();
        DATAS.remove();
    }

    public static HttpServletRequest request() {
        return REQUEST.get();
    }

    public static HttpServletResponse response() {
        return RESPONSE.get();
    }

    public static HashMap<String, Object> data() {
        return DATAS.get();
    }

    public static Object getData(String key) {
        HashMap<String, Object> d = DATAS.get();
        return d == null ? null : d.get(key);
    }

    public static void putData(String key, Object value) {
        HashMap<String, Object> d = DATAS.get();
        if (d != null)
            d.put(key, value);
    }

    public static Object removeData(String key) {
        HashMap<String, Object> d = DATAS.get();
        return d == null ? null : d.remove(key);
    }
}
