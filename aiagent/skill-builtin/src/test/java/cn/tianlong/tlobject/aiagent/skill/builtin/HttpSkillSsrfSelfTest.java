package cn.tianlong.tlobject.aiagent.skill.builtin;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;
import com.sun.net.httpserver.HttpServer;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * http_request SSRF 防护自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P0-4）：url 仅判空，可访问 127.0.0.1/内网/169.254.169.254；
 * 现默认拒绝私有/环回/链路本地/保留地址，内网场景显式 allowPrivateNetwork 或 allowedHosts。
 *
 * <p>失败退出码 1。
 */
public class HttpSkillSsrfSelfTest extends TLHttpRequestSkill {
    private static int passed = 0, failed = 0;

    public HttpSkillSsrfSelfTest() { super(); }

    @Override public void putLog(String content, LogLevel logLevel) { }
    @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
    @Override public void putLog(String content, LogLevel logLevel, String tag) { }

    static void check(String name, boolean cond, String extra) {
        if (cond) { passed++; System.out.println("[PASS] " + name); }
        else { failed++; System.out.println("[FAIL] " + name + " | " + extra); }
    }

    static void check(String name, boolean cond) { check(name, cond, ""); }

    static TLMsg call(HttpSkillSsrfSelfTest s, String url) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("url", url);
        TLMsg m = new TLMsg().setParam(AI_P_SKILLINPUT, input);
        return s.execute(null, m);
    }

    static String out(TLMsg r) { return r.getStringParam(AI_P_SKILLOUTPUT, ""); }
    static boolean isOk(TLMsg r) { return r.parseBoolean(RESULT, false); }

    static HttpSkillSsrfSelfTest skill(boolean allowPrivate, String allowedHosts) {
        HttpSkillSsrfSelfTest s = new HttpSkillSsrfSelfTest();
        s.skillName = "http_request_ssrf_test";
        s.params = new HashMap<>();
        s.params.put("allowPrivateNetwork", String.valueOf(allowPrivate));
        if (allowedHosts != null) s.params.put("allowedHosts", allowedHosts);
        s.setModuleParams();
        s.init();
        return s;
    }

    /** 不配 allowPrivateNetwork：走默认（允许私有/环回，始终拒绝链路本地/元数据）。 */
    static HttpSkillSsrfSelfTest skillDefault() {
        HttpSkillSsrfSelfTest s = new HttpSkillSsrfSelfTest();
        s.skillName = "http_request_ssrf_default_test";
        s.params = new HashMap<>();
        s.setModuleParams();
        s.init();
        return s;
    }

    public static void main(String[] args) throws Exception {
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/ok", ex -> {
            byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(body); }
            ex.close();
        });
        srv.createContext("/redir", ex -> {
            ex.getResponseHeaders().set("Location", "http://127.0.0.1:" + ex.getLocalAddress().getPort() + "/ok");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        srv.start();
        int port = srv.getAddress().getPort();

        try {
            HttpSkillSsrfSelfTest strict = skill(false, null);

            TLMsg loop = call(strict, "http://127.0.0.1:" + port + "/ok");
            check("严格模式拒绝环回 127.0.0.1", !isOk(loop) && out(loop).contains("SSRF"), out(loop));

            TLMsg localhost = call(strict, "http://localhost:" + port + "/ok");
            check("严格模式拒绝 localhost（DNS 解析后判定）",
                    !isOk(localhost) && out(localhost).contains("SSRF"), out(localhost));

            TLMsg meta = call(strict, "http://169.254.169.254/latest/meta-data/");
            check("严格模式拒绝云元数据 169.254.169.254",
                    !isOk(meta) && out(meta).contains("SSRF"), out(meta));

            // H-9：默认（未配置）= 严格模式——私网/环回拒绝；内网需显式 allowPrivateNetwork=true
            TLMsg defLoop = call(skillDefault(), "http://127.0.0.1:" + port + "/ok");
            check("默认严格拒绝内网/环回（H-9 安全默认）",
                    !isOk(defLoop) && out(defLoop).contains("SSRF"), out(defLoop));
            TLMsg defMeta = call(skillDefault(), "http://169.254.169.254/latest/meta-data/");
            check("默认仍拒绝云元数据 169.254.169.254",
                    !isOk(defMeta) && out(defMeta).contains("SSRF"), out(defMeta));

            TLMsg okAllow = call(skill(true, null), "http://127.0.0.1:" + port + "/ok");
            check("allowPrivateNetwork=true 放行内网", isOk(okAllow) && out(okAllow).contains("ok"), out(okAllow));
            TLMsg allowMeta = call(skill(true, null), "http://169.254.169.254/latest/meta-data/");
            check("allowPrivateNetwork=true 仍拒绝云元数据",
                    !isOk(allowMeta) && out(allowMeta).contains("SSRF"), out(allowMeta));

            TLMsg okHost = call(skill(false, "127.0.0.1"), "http://127.0.0.1:" + port + "/ok");
            check("allowedHosts 精确放行指定主机", isOk(okHost) && out(okHost).contains("ok"), out(okHost));

            // 重定向到未放行的私网地址：首跳 localhost 放行，重定向目标 127.0.0.1 必须被拦截
            TLMsg redir = call(skill(false, "localhost"), "http://localhost:" + port + "/redir");
            check("重定向到未放行的私网地址被拦截", !isOk(redir) && out(redir).contains("SSRF"), out(redir));

            // 地址分类回归
            check("地址分类：10.0.0.1 拒绝",
                    isDisallowedAddress(InetAddress.getByName("10.0.0.1")));
            check("地址分类：192.168.1.1 拒绝",
                    isDisallowedAddress(InetAddress.getByName("192.168.1.1")));
            check("地址分类：100.64.0.1（CGNAT）拒绝",
                    isDisallowedAddress(InetAddress.getByName("100.64.0.1")));
            check("地址分类：8.8.8.8 放行",
                    !isDisallowedAddress(InetAddress.getByName("8.8.8.8")));
            check("地址分类：IPv6 ::1 拒绝",
                    isDisallowedAddress(InetAddress.getByName("::1")));
            check("地址分类：IPv6 fc00::1 拒绝",
                    isDisallowedAddress(InetAddress.getByName("fc00::1")));

            // 宽松模式始终拒绝段（链路本地/元数据/保留）
            check("始终拒绝：169.254.169.254",
                    isAlwaysBlockedAddress(InetAddress.getByName("169.254.169.254")));
            check("始终拒绝：IPv6 fe80::1",
                    isAlwaysBlockedAddress(InetAddress.getByName("fe80::1")));
            check("始终拒绝不含私有 10.0.0.1",
                    !isAlwaysBlockedAddress(InetAddress.getByName("10.0.0.1")));
            check("始终拒绝不含环回 127.0.0.1",
                    !isAlwaysBlockedAddress(InetAddress.getByName("127.0.0.1")));
            check("始终拒绝不含公网 8.8.8.8",
                    !isAlwaysBlockedAddress(InetAddress.getByName("8.8.8.8")));
            // 2026-12-28 审计：宽松模式「始终拒元数据」必须覆盖 CGNAT/ULA 段里的云元数据地址
            check("始终拒绝：阿里云元数据 100.100.100.200",
                    isAlwaysBlockedAddress(InetAddress.getByName("100.100.100.200")));
            check("始终拒绝：AWS IPv6 元数据 fd00:ec2::254",
                    isAlwaysBlockedAddress(InetAddress.getByName("fd00:ec2::254")));
            check("始终拒绝不含普通 CGNAT 100.64.0.1（宽松模式仍放行内网）",
                    !isAlwaysBlockedAddress(InetAddress.getByName("100.64.0.1")));
            TLMsg defAli = call(skillDefault(), "http://100.100.100.200/latest/meta-data/");
            check("默认仍拒绝阿里云元数据地址",
                    !isOk(defAli) && out(defAli).contains("SSRF"), out(defAli));

            System.out.println("[HttpSkillSsrfSelfTest] pass=" + passed + " fail=" + failed);
        } finally {
            srv.stop(0);
        }
        if (failed > 0) System.exit(1);
    }
}
