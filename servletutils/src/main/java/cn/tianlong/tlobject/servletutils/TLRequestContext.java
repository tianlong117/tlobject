package cn.tianlong.tlobject.servletutils;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 当前请求的线程绑定上下文。
 *
 * <p>旧实现用 {@code Thread.currentThread().getName()} 作为 request/response/threadDatas
 * 三张共享 Map 的 key：不同容器/自定义线程池的同名线程会互相覆盖，finally remove 也可能
 * 删掉另一请求的上下文；同线程 forward/include 嵌套 service 时内层还会覆盖并清掉外层。
 * 现在以 {@code Thread.currentThread().getId()} 作为 Map key（存活线程唯一，core 模块也能
 * 直接按同一规则计算），并用线程栈保存/恢复嵌套上下文。</p>
 *
 * <p>入口统一使用 {@link #enter} / {@link #exit(RequestScope)}；{@link #bind} / {@link #clear}
 * 保留给旧调用与测试，语义同为栈式 push/pop。</p>
 */
public final class TLRequestContext {
    private static final class Context {
        private final HttpServletRequest request;
        private final HttpServletResponse response;
        private final HashMap<String, Object> data;
        private final List<Runnable> cleanups = new ArrayList<>();

        private Context(HttpServletRequest request, HttpServletResponse response,
                        HashMap<String, Object> data) {
            this.request = request;
            this.response = response;
            this.data = data;
        }
    }

    private static final ThreadLocal<ArrayDeque<Context>> STACK = new ThreadLocal<>();

    private TLRequestContext() { }

    /**
     * 三张共享 Map 的 key：线程 ID 字符串。
     * core 模块（如 TLAuthModule 的 Web IP 回退）无法依赖 servletutils，按同一规则
     * {@code String.valueOf(Thread.currentThread().getId())} 计算即可。
     */
    public static String mapKey() {
        return String.valueOf(Thread.currentThread().getId());
    }

    private static Context current() {
        ArrayDeque<Context> stack = STACK.get();
        return stack == null || stack.isEmpty() ? null : stack.peek();
    }

    /** 兼容旧调用：单层请求等价于 enter 的 ThreadLocal 部分；嵌套时 push，clear 时 pop */
    public static void bind(HttpServletRequest request, HttpServletResponse response,
                            HashMap<String, Object> datas) {
        ArrayDeque<Context> stack = STACK.get();
        if (stack == null) {
            stack = new ArrayDeque<>();
            STACK.set(stack);
        }
        stack.push(new Context(request, response, datas));
    }

    /** 兼容旧调用：弹出栈顶上下文，恢复到外层上下文；栈空时移除 ThreadLocal */
    public static void clear() {
        ArrayDeque<Context> stack = STACK.get();
        if (stack == null)
            return;
        if (!stack.isEmpty()) {
            Context top = stack.peek();
            if (top != null) {
                for (Runnable cleanup : top.cleanups) {
                    try {
                        cleanup.run();
                    } catch (Throwable ignored) {
                        // 清理失败不能影响上下文退出/Map 恢复
                    }
                }
            }
            stack.pop();
        }
        if (stack.isEmpty())
            STACK.remove();
    }

    /**
     * 注册当前请求作用域结束时的清理任务（如上传临时目录）。
     * 嵌套请求作用域各自在对应 clear/exit 时执行；无请求上下文返回 false，由调用方自行兜底。
     */
    public static boolean addCleanup(Runnable task) {
        if (task == null)
            return false;
        Context context = current();
        if (context == null)
            return false;
        context.cleanups.add(task);
        return true;
    }

    /**
     * 请求作用域登记：写入三张共享 Map 并 push 线程上下文。
     * 同一线程嵌套调用时保存 key 上的旧值，exit 时恢复外层值而不是直接删除。
     */
    public static RequestScope enter(Map<String, HttpServletRequest> requestMap,
                                     Map<String, HttpServletResponse> responseMap,
                                     Map<String, HashMap<String, Object>> threadDatas,
                                     HttpServletRequest request, HttpServletResponse response,
                                     HashMap<String, Object> datas) {
        String key = mapKey();
        HttpServletRequest previousRequest = requestMap == null ? null : requestMap.get(key);
        HttpServletResponse previousResponse = responseMap == null ? null : responseMap.get(key);
        HashMap<String, Object> previousDatas = threadDatas == null ? null : threadDatas.get(key);
        boolean requestPut = false;
        boolean responsePut = false;
        boolean datasPut = false;
        try {
            if (requestMap != null) {
                requestMap.put(key, request);
                requestPut = true;
            }
            if (responseMap != null) {
                responseMap.put(key, response);
                responsePut = true;
            }
            if (threadDatas != null) {
                threadDatas.put(key, datas);
                datasPut = true;
            }
            bind(request, response, datas);
        } catch (Throwable t) {
            // enter 本身异常时回滚已写入的 Map 条目，避免半登记泄漏
            if (datasPut)
                restore(threadDatas, key, datas, previousDatas);
            if (responsePut)
                restore(responseMap, key, response, previousResponse);
            if (requestPut)
                restore(requestMap, key, request, previousRequest);
            throw t;
        }
        return new RequestScope(key, requestMap, responseMap, threadDatas,
                request, response, datas, previousRequest, previousResponse, previousDatas);
    }

    /** 退出请求作用域：先在当前上下文/Map 仍有效时执行清理，再恢复外层 Map 并弹出线程上下文 */
    public static void exit(RequestScope scope) {
        if (scope == null || scope.closed)
            return;
        scope.closed = true;
        clear();
        restore(scope.requestMap, scope.key, scope.request, scope.previousRequest);
        restore(scope.responseMap, scope.key, scope.response, scope.previousResponse);
        restore(scope.threadDatas, scope.key, scope.datas, scope.previousDatas);
    }

    private static <T> void restore(Map<String, T> map, String key, T current, T previous) {
        if (map == null)
            return;
        if (previous != null)
            map.put(key, previous);
        else if (current != null)
            map.remove(key, current);
        else
            map.remove(key);
    }

    public static final class RequestScope {
        private final String key;
        private final Map<String, HttpServletRequest> requestMap;
        private final Map<String, HttpServletResponse> responseMap;
        private final Map<String, HashMap<String, Object>> threadDatas;
        private final HttpServletRequest request;
        private final HttpServletResponse response;
        private final HashMap<String, Object> datas;
        private final HttpServletRequest previousRequest;
        private final HttpServletResponse previousResponse;
        private final HashMap<String, Object> previousDatas;
        private boolean closed;

        private RequestScope(String key,
                             Map<String, HttpServletRequest> requestMap,
                             Map<String, HttpServletResponse> responseMap,
                             Map<String, HashMap<String, Object>> threadDatas,
                             HttpServletRequest request, HttpServletResponse response,
                             HashMap<String, Object> datas,
                             HttpServletRequest previousRequest,
                             HttpServletResponse previousResponse,
                             HashMap<String, Object> previousDatas) {
            this.key = key;
            this.requestMap = requestMap;
            this.responseMap = responseMap;
            this.threadDatas = threadDatas;
            this.request = request;
            this.response = response;
            this.datas = datas;
            this.previousRequest = previousRequest;
            this.previousResponse = previousResponse;
            this.previousDatas = previousDatas;
        }

        public void close() {
            exit(this);
        }
    }

    public static HttpServletRequest request() {
        Context context = current();
        return context == null ? null : context.request;
    }

    public static HttpServletResponse response() {
        Context context = current();
        return context == null ? null : context.response;
    }

    public static HashMap<String, Object> data() {
        Context context = current();
        return context == null ? null : context.data;
    }

    public static Object getData(String key) {
        Context context = current();
        return context == null || context.data == null ? null : context.data.get(key);
    }

    public static void putData(String key, Object value) {
        Context context = current();
        if (context != null && context.data != null)
            context.data.put(key, value);
    }

    public static Object removeData(String key) {
        Context context = current();
        return context == null || context.data == null ? null : context.data.remove(key);
    }
}
