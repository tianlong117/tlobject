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

        System.out.println("[BrowserLaunchCmdSafetySelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
