package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.aiagent.evals.TLEvalGenSupport;
import cn.tianlong.tlobject.aiagent.mcp.SseMcpTransport;
import cn.tianlong.tlobject.modules.LogLevel;

import java.net.InetAddress;

/**
 * aiagent 2026-12-28 审计修复自测（runnable main，无 JUnit——仓库惯例）。
 *
 * <p>覆盖纯逻辑可测项：
 * ① 个人 MCP 运行时 SSRF 守卫地址分类（元数据始终拒绝、严格模式拒私网/CGNAT/ULA）；
 * ② 评测用例文件名：中文目标名不再被清空塌缩成 "agent"，不同目标不撞名。
 */
public class AiAgentAudit1228SelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        // ---- 1 运行时 SSRF 守卫 ----
        check("1 始终拒绝：169.254.169.254（链路本地/云元数据）",
                SseMcpTransport.isSsrfAlwaysBlocked(InetAddress.getByName("169.254.169.254")));
        check("2 始终拒绝：阿里云元数据 100.100.100.200",
                SseMcpTransport.isSsrfAlwaysBlocked(InetAddress.getByName("100.100.100.200")));
        check("3 始终拒绝：AWS IPv6 元数据 fd00:ec2::254",
                SseMcpTransport.isSsrfAlwaysBlocked(InetAddress.getByName("fd00:ec2::254")));
        check("4 始终拒绝不含公网 8.8.8.8",
                !SseMcpTransport.isSsrfAlwaysBlocked(InetAddress.getByName("8.8.8.8")));
        check("5 严格模式拒环回 127.0.0.1",
                SseMcpTransport.isSsrfPrivateAddress(InetAddress.getByName("127.0.0.1")));
        check("6 严格模式拒私网 10.0.0.1 / 192.168.1.1",
                SseMcpTransport.isSsrfPrivateAddress(InetAddress.getByName("10.0.0.1"))
                        && SseMcpTransport.isSsrfPrivateAddress(InetAddress.getByName("192.168.1.1")));
        check("7 严格模式拒 CGNAT 100.64.0.1",
                SseMcpTransport.isSsrfPrivateAddress(InetAddress.getByName("100.64.0.1")));
        check("8 严格模式拒 IPv6 ULA fc00::1",
                SseMcpTransport.isSsrfPrivateAddress(InetAddress.getByName("fc00::1")));
        check("9 严格模式放行公网 8.8.8.8",
                !SseMcpTransport.isSsrfPrivateAddress(InetAddress.getByName("8.8.8.8")));

        // ---- 2 评测用例文件名 ----
        String f1 = TLEvalGenSupport.buildFileName("aiagent_master:诗人", "20261228-120000");
        String f2 = TLEvalGenSupport.buildFileName("aiagent_master:画家", "20261228-120000");
        check("10 中文目标名保留在文件名中（不再塌缩为 agent）",
                f1.contains("诗人") && f2.contains("画家"));
        check("11 同秒不同中文目标不撞名", !f1.equals(f2));
        check("12 文件名以 .json 结尾且不含路径分隔符",
                f1.endsWith(".json") && !f1.contains("/") && !f1.contains("\\"));

        System.out.println("[AiAgentAudit1228SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
