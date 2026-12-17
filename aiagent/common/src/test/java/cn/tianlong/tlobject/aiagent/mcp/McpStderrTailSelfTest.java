package cn.tianlong.tlobject.aiagent.mcp;

/**
 * MCP stdio stderr 尾部窗口自测（kimi 1217 核实修复，runnable main，无 JUnit）。
 * 持续输出日志的 MCP Server 不能让 stderrBuffer 无限增长；只保留最后 64KB。
 */
public class McpStderrTailSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        StringBuffer buf = new StringBuffer();
        String line = "0123456789012345678901234567890123456789012345678901234567890123456789";   // 70 chars
        for (int i = 0; i < 5000; i++) {
            StdioMcpTransport.appendStderrTail(buf, line + "-" + i);
        }
        check("1 stderr 缓冲区有界（<=64KB）", buf.length() <= 64 * 1024 && buf.length() > 60 * 1024);
        check("2 保留尾部最新内容（头部旧行被裁剪）",
                buf.indexOf("-0\n") < 0 && buf.indexOf("-4999\n") >= 0);

        StringBuffer small = new StringBuffer();
        StdioMcpTransport.appendStderrTail(small, "first");
        StdioMcpTransport.appendStderrTail(small, "second");
        check("3 未超限时保持原始顺序内容", "first\nsecond\n".equals(small.toString()));

        System.out.println("[McpStderrTailSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        if (ok) {
            pass++;
            System.out.println("[PASS] " + name);
        } else {
            fail++;
            System.out.println("[FAIL] " + name);
        }
    }
}
