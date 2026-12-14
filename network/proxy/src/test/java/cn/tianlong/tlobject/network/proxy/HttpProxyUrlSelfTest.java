package cn.tianlong.tlobject.network.proxy;

import cn.tianlong.tlobject.base.TLMsg;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * network/proxy 分析1213 修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：TLHttpProxy.makeUrl 不再给完整 http(s) URL 重复拼 host 前缀。
 * 失败退出码 1。
 */
public class HttpProxyUrlSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        TLHttpProxy proxy = new TLHttpProxy("proxyUrlTest");
        Method makeUrl = TLHttpProxy.class.getDeclaredMethod("makeUrl", String.class, String.class);
        makeUrl.setAccessible(true);

        check("1 完整 URL 不拼 host 参数",
                "http://a.com/x".equals(makeUrl.invoke(proxy, "http://a.com/x", "http://proxy")));
        proxy.urlHost = "http://proxy";
        check("2 完整 URL 不拼 urlHost 字段",
                "https://a.com/x".equals(makeUrl.invoke(proxy, "https://a.com/x", null)));
        String relative = (String) makeUrl.invoke(proxy, "y", "http://proxy");
        check("3 相对地址仍追加 host 前缀", relative != null && relative.startsWith("http://proxy"));

        Method postForm = TLHttpProxy.class.getDeclaredMethod("postFormReturnDoc", Object.class, TLMsg.class);
        postForm.setAccessible(true);
        try {
            postForm.invoke(proxy, null, new TLMsg().setAction("postFormReturnDoc"));
            check("4 无文件列表的 postFormReturnDoc 不 NPE", true);
        } catch (InvocationTargetException e) {
            check("4 无文件列表的 postFormReturnDoc 不 NPE（异常：" + e.getCause() + "）", false);
        }

        System.out.println("[HttpProxyUrlSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
