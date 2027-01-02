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
        check("navigate SSRF 默认严格拒绝本机/私网（M-UB4）",
                JavaBrowserEngine.checkNavigateSsrf("http://127.0.0.1:8080/x") != null);
        check("navigate SSRF 显式宽松模式允许本机测试地址",
                JavaBrowserEngine.checkNavigateSsrf("http://127.0.0.1:8080/x", false) == null);

        // 2026-12-30 审计 H1：Chromium 按 WHATWG 把非标准 IPv4 写法归一化成 169.254.169.254
        check("navigate SSRF 拒绝 WHATWG 非标准 IP 字面量（hex/八进制/单整数/省略段）",
                JavaBrowserEngine.checkNavigateSsrf("http://0xa9fea9fe/latest") != null
                        && JavaBrowserEngine.checkNavigateSsrf("http://0xa9.0xfe.0xa9.0xfe/") != null
                        && JavaBrowserEngine.checkNavigateSsrf("http://0251.0376.0251.0376/") != null
                        && JavaBrowserEngine.checkNavigateSsrf("http://2852039166/") != null
                        && JavaBrowserEngine.checkNavigateSsrf("http://169.254.43518/") != null
                        && JavaBrowserEngine.checkNavigateSsrf("http://169.254.169.%32%35%34/") != null
                        && JavaBrowserEngine.checkNavigateSsrf("http://[::ffff:169.254.169.254]/") != null);
        check("navigate SSRF 数字形式无法解析 fail-closed",
                JavaBrowserEngine.checkNavigateSsrf("http://1.2.3.4.5/") != null
                        && JavaBrowserEngine.checkNavigateSsrf("http://abc.0x1/") != null);
        // 2026-12-31 审计 M1：全角数字/表意句号 host（Chromium 按 UTS46 归一化成 169.254.169.254）
        check("navigate SSRF 拒绝全角数字/全角句点/表意句号 host",
                JavaBrowserEngine.checkNavigateSsrf("http://１６９.２５４.１６９.２５４/") != null
                        && JavaBrowserEngine.checkNavigateSsrf("http://169。254。169。254/") != null
                        && JavaBrowserEngine.checkNavigateSsrf("http://１６９.２５４.１６９.２５４/a b") != null);
        check("navigate SSRF 拒绝含 TAB/换行的 URL",
                JavaBrowserEngine.checkNavigateSsrf("http://169.254.169.254\t/") != null);

        System.out.println("[BrowserLaunchCmdSafetySelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
