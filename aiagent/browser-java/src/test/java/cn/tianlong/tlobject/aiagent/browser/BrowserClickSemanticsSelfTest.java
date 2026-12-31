package cn.tianlong.tlobject.aiagent.browser;

import com.sun.net.httpserver.HttpServer;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 浏览器点击语义自测（headless 本机 HTTP 页面，无外网）。
 *
 * <p>守 2026-11-14 事故契约：
 * ① 普通链接点击必须 pageChanged=true 并导航；
 * ② target=_blank 必须接管新标签（tabOpened=true），不能停在旧页面还回 ok:true；
 * ③ 无变化点击连续 3 次必须硬失败（旧实现每次都 ok:true → 模型连点 8 次死链）。
 *
 * <p>页面走本机 HttpServer（navigate 已限制仅 http/https，不再允许 file://）。
 *
 * <p>直接运行（需本机已安装 Playwright 浏览器）：
 * <pre>
 *   mvn -q -pl aiagent/browser-java -am test-compile
 *   java -Dfile.encoding=UTF-8 -cp "D:/.../aiagent/browser-java/target/test-classes;D:/.../target/classes;&lt;deps&gt;" \
 *        cn.tianlong.tlobject.aiagent.browser.BrowserClickSemanticsSelfTest
 * </pre>
 * ⚠ classpath 必须用绝对路径：相对路径会让 Playwright DriverJar 只解出 node.exe、
 * 漏掉 driver/package（表现为 node 找不到 package/cli.js）。
 */
public class BrowserClickSemanticsSelfTest {
    static int pass = 0, fail = 0;

    static void respond(com.sun.net.httpserver.HttpExchange ex, String html) throws java.io.IOException {
        byte[] body = html.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        ex.sendResponseHeaders(200, body.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(body); }
    }

    public static void main(String[] args) throws Exception {
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/a.html", ex -> respond(ex, "<html><body>"
                + "<a id=\"normal\" href=\"b.html\">go</a>"
                + "<a id=\"blank\" href=\"b.html\" target=\"_blank\">blank</a>"
                + "<a id=\"ssrf\" href=\"http://169.254.169.254/latest/meta-data/\" target=\"_blank\">ssrf</a>"
                + "<span id=\"dead\">dead</span>"
                + "</body></html>"));
        srv.createContext("/b.html", ex -> respond(ex, "<html><body><h1>page b</h1></body></html>"));
        srv.start();
        String base = "http://127.0.0.1:" + srv.getAddress().getPort();
        String urlA = base + "/a.html";

        JavaBrowserEngine.Config cfg = new JavaBrowserEngine.Config();
        cfg.headless = true;                 // ephemeral 形态（userDataDir/cdp 都为空）
        cfg.maxTextChars = 2000;
        JavaBrowserEngine engine = new JavaBrowserEngine(cfg);
        try {
            Map<String, Object> navA = engine.execute(
                    input("action", "navigate", "url", urlA), 60000);
            check("navigate 到 A", Boolean.TRUE.equals(navA.get("ok")));
            if (!Boolean.TRUE.equals(navA.get("ok"))) System.out.println("navigate result: " + navA);

            Map<String, Object> normal = engine.execute(
                    input("action", "click", "selector", "#normal"), 60000);
            check("普通链接 pageChanged=true", Boolean.TRUE.equals(normal.get("pageChanged")));
            check("普通链接真的导航到 B", String.valueOf(normal.get("url")).endsWith("/b.html"));

            engine.execute(input("action", "navigate", "url", urlA), 60000);
            Map<String, Object> blank = engine.execute(
                    input("action", "click", "selector", "#blank"), 60000);
            check("target=_blank tabOpened=true", Boolean.TRUE.equals(blank.get("tabOpened")));
            check("target=_blank 接管新标签并读 B", String.valueOf(blank.get("url")).endsWith("/b.html"));
            check("target=_blank pageChanged=true", Boolean.TRUE.equals(blank.get("pageChanged")));

            engine.execute(input("action", "navigate", "url", urlA), 60000);
            Map<String, Object> dead1 = engine.execute(
                    input("action", "click", "selector", "#dead"), 60000);
            Map<String, Object> dead2 = engine.execute(
                    input("action", "click", "selector", "#dead"), 60000);
            Map<String, Object> dead3 = engine.execute(
                    input("action", "click", "selector", "#dead"), 60000);
            check("无变化点击 1：ok=true + pageChanged=false",
                    Boolean.TRUE.equals(dead1.get("ok")) && Boolean.FALSE.equals(dead1.get("pageChanged")));
            check("无变化点击 1：带 warning", dead1.get("warning") != null);
            check("无变化点击 2：仍 ok=true", Boolean.TRUE.equals(dead2.get("ok")));
            check("无变化点击 3：硬失败 ok=false",
                    Boolean.FALSE.equals(dead3.get("ok"))
                            && String.valueOf(dead3.get("error")).contains("repeated click"));

            // 2026-12-31 审计 H1：target=_blank 弹窗指向云元数据地址必须被上下文级路由拦截
            // （旧实现路由挂在单个 Page 上，新标签页在装路由前已加载 → 完整 SSRF 绕过）
            engine.execute(input("action", "navigate", "url", urlA), 60000);
            Map<String, Object> ssrf = engine.execute(
                    input("action", "click", "selector", "#ssrf"), 60000);
            check("弹窗指向 169.254.169.254 被 SSRF 路由拦截（ok=false 且带拒绝文案）",
                    Boolean.FALSE.equals(ssrf.get("ok"))
                            && String.valueOf(ssrf.get("error")).contains("被拒绝"));
            if (Boolean.TRUE.equals(ssrf.get("ok")))
                System.out.println("    ssrf result: " + ssrf);

            // navigate URL scheme 校验：file:// 等必须拒绝
            check("navigate 拒绝 file://",
                    JavaBrowserEngine.validateNavigateUrl("file:///C:/Windows/win.ini") != null);
            check("navigate 拒绝 javascript:",
                    JavaBrowserEngine.validateNavigateUrl("javascript:alert(1)") != null);
            check("navigate 允许 https",
                    JavaBrowserEngine.validateNavigateUrl("https://example.com/x") == null);
        } finally {
            engine.shutdown();
            srv.stop(0);
        }
        System.out.println("\n[BrowserClickSemanticsSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static Map<String, Object> input(String... kv) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
