package cn.tianlong.tlobject.aiagent.browser;

/**
 * 浏览器拉起命令注入防护自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P0-5）：browserExe / cdpProfileDir 来自 XML 配置，
 * 经 {@code cmd /c start} 二次解析；{@code & | < > ^ % "} 与换行可注入额外命令。
 *
 * <p>失败退出码 1。
 */
public class BrowserLaunchCmdSafetySelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        check("正常 Windows 路径通过",
                "C:\\Program Files\\Chrome\\chrome.exe".equals(
                        JavaBrowserEngine.requireCmdSafe("browserExe",
                                "C:\\Program Files\\Chrome\\chrome.exe")));
        check("正常 profile 路径通过",
                "D:\\browser_profile".equals(
                        JavaBrowserEngine.requireCmdSafe("cdpProfileDir", "D:\\browser_profile")));
        check("null 通过（未配置）",
                JavaBrowserEngine.requireCmdSafe("cdpProfileDir", null) == null);

        for (char c : new char[]{'&', '|', '<', '>', '^', '%', '"', '\r', '\n'}) {
            String v = "C:\\p" + c + "calc";
            boolean rejected = false;
            try {
                JavaBrowserEngine.requireCmdSafe("cdpProfileDir", v);
            } catch (RuntimeException e) {
                rejected = e.getMessage() != null && e.getMessage().contains("防命令注入");
            }
            check("特殊字符 '" + (c == '\r' ? "\\r" : c == '\n' ? "\\n" : String.valueOf(c))
                    + "' 被拒绝", rejected);
        }

        // 2026-12-28 审计：navigate 只允许 http/https（防 file:// 读本机文件 / javascript:/data: 注入）
        check("navigate 拒绝 file://",
                JavaBrowserEngine.validateNavigateUrl("file:///C:/Windows/win.ini") != null);
        check("navigate 拒绝 javascript:",
                JavaBrowserEngine.validateNavigateUrl("javascript:alert(1)") != null);
        check("navigate 拒绝 data:",
                JavaBrowserEngine.validateNavigateUrl("data:text/html,<h1>x</h1>") != null);
        check("navigate 拒绝空/相对 URL",
                JavaBrowserEngine.validateNavigateUrl("") != null
                        && JavaBrowserEngine.validateNavigateUrl("b.html") != null);
        check("navigate 允许 http/https",
                JavaBrowserEngine.validateNavigateUrl("https://example.com/a") == null
                        && JavaBrowserEngine.validateNavigateUrl("http://127.0.0.1:8080/x") == null);

        // 2026-12-29 审计：navigate 运行时 SSRF 复核（字面/解析后元数据与保留段拒绝）
        check("navigate SSRF 拒绝云元数据字面 IP",
                JavaBrowserEngine.checkNavigateSsrf("http://169.254.169.254/latest/meta-data/") != null
                        && JavaBrowserEngine.checkNavigateSsrf("http://100.100.100.200/latest") != null);
        check("navigate SSRF 拒绝非 http(s)",
                JavaBrowserEngine.checkNavigateSsrf("file:///etc/passwd") != null);
        check("navigate SSRF 允许本机测试地址（宽松模式）",
                JavaBrowserEngine.checkNavigateSsrf("http://127.0.0.1:8080/x") == null);

        System.out.println("[BrowserLaunchCmdSafetySelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
