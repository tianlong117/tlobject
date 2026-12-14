package cn.tianlong.tlobject.aiagent;

import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.lang.reflect.Method;

/**
 * TLLlmProvider.getRetryDelay 自测（1214-3，runnable main，无 JUnit）。
 *
 * <p>Retry-After 正秒数生效且封顶 60s；非数字/HTTP-date/负数/溢出回落线性退避；
 * 线性退避不因配置/入参产生负延迟。</p>
 */
public class TLLlmProviderRetryDelaySelfTest {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        TLLlmProviderDecoratorCancelSelfTest.FakeProvider p =
                new TLLlmProviderDecoratorCancelSelfTest.FakeProvider("retryProbe");
        Method m = TLLlmProvider.class.getDeclaredMethod("getRetryDelay", Response.class, int.class);
        m.setAccessible(true);

        check("Retry-After=5 → 5000ms", (Long) m.invoke(p, response("5"), 1) == 5000L);
        check("Retry-After=600 封顶 60000ms", (Long) m.invoke(p, response("600"), 1) == 60000L);
        check("Retry-After=0 回落线性退避", (Long) m.invoke(p, response("0"), 2) == 2000L);
        check("Retry-After=-5 回落线性退避", (Long) m.invoke(p, response("-5"), 1) == 1000L);
        check("Retry-After=abc 回落线性退避", (Long) m.invoke(p, response("abc"), 1) == 1000L);
        check("Retry-After 溢出回落线性退避",
                (Long) m.invoke(p, response("99999999999999999999"), 1) == 1000L);
        check("Retry-After= 5 （空白）解析", (Long) m.invoke(p, response(" 5 "), 1) == 5000L);
        check("无 Retry-After 线性退避", (Long) m.invoke(p, response(null), 3) == 3000L);

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    private static Response response(String retryAfter) {
        Response.Builder b = new Response.Builder()
                .request(new Request.Builder().url("http://localhost/").build())
                .protocol(Protocol.HTTP_1_1)
                .code(429)
                .message("Too Many Requests")
                .body(ResponseBody.create(MediaType.parse("text/plain"), ""));
        if (retryAfter != null) b.header("Retry-After", retryAfter);
        return b.build();
    }

    private static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) passed++; else failed++;
    }
}
