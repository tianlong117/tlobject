package cn.tianlong.tlobject.aiagent.mcp;

import com.google.gson.JsonObject;
import cn.tianlong.tlobject.base.TLMsg;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * MCP JSON-RPC id 校验 + SSE 按 id 增量读取自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P1-15/16）：
 * ① parseResponse 不校验 id，通知/乱序响应被当本次结果；
 * ② SSE 用 body().string() 全量读取，长连接会阻塞到读超时；且只取最后一个 event 而非按 id 匹配。
 *
 * <p>失败退出码 1。
 */
public class McpRpcIdSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        jsonRpcIdChecks();
        sseEventMatchingChecks();
        sseIncrementalReadCheck();
        mcpAgentToolOutcomeChecks();
        sseNotificationFailureFailsConnect();

        System.out.println("[McpRpcIdSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static final class FakeTransport implements McpTransport {
        java.util.function.Function<String, String> responder;
        boolean connected = true;
        boolean connectCalled;
        @Override public void connect(String clientName, String clientVersion) { connectCalled = true; }
        @Override public String send(String req) { return responder.apply(req); }
        @Override public void disconnect() { connected = false; }
        @Override public boolean isConnected() { return connected; }

        static String idOf(String req) {
            return new McpJsonRpc().idOf(req);
        }
    }

    @SuppressWarnings("unchecked")
    static TLMcpAgent newAgent(FakeTransport transport, String responseJson) throws Exception {
        TLMcpAgent agent = new TLMcpAgent("mcpAuditTest") {
            @Override public void putLog(String content, cn.tianlong.tlobject.modules.LogLevel logLevel) { }
            @Override public void putLog(String content, cn.tianlong.tlobject.modules.LogLevel logLevel, String tag) { }
        };
        java.lang.reflect.Field tf = TLMcpAgent.class.getDeclaredField("transport");
        tf.setAccessible(true);
        tf.set(agent, transport);
        java.lang.reflect.Field jf = TLMcpAgent.class.getDeclaredField("jsonRpc");
        jf.setAccessible(true);
        jf.set(agent, new McpJsonRpc());
        java.lang.reflect.Field inf = TLMcpAgent.class.getDeclaredField("initialized");
        inf.setAccessible(true);
        inf.setBoolean(agent, true);
        java.lang.reflect.Field toolsF = TLMcpAgent.class.getDeclaredField("tools");
        toolsF.setAccessible(true);
        java.util.Map<String, McpTool> tools = new java.util.concurrent.ConcurrentHashMap<>();
        tools.put("echo", new McpTool("echo", "echo tool", new java.util.LinkedHashMap<>()));
        toolsF.set(agent, tools);
        java.lang.reflect.Field routesF = TLMcpAgent.class.getDeclaredField("functionNameToTool");
        routesF.setAccessible(true);
        routesF.set(agent, new java.util.concurrent.ConcurrentHashMap<String, String>());
        transport.responder = req -> responseJson.replace("__ID__", FakeTransport.idOf(req));
        return agent;
    }

    @SuppressWarnings("unchecked")
    static void mcpAgentToolOutcomeChecks() throws Exception {
        // isError=true：工具执行失败必须 RESULT=false（旧实现无条件 RESULT=true）
        FakeTransport t1 = new FakeTransport();
        TLMcpAgent a1 = newAgent(t1, "{\"jsonrpc\":\"2.0\",\"id\":__ID__,\"result\":{\"isError\":true,"
                + "\"content\":[{\"type\":\"text\",\"text\":\"disk full: write failed\"}]}}");
        TLMsg r1 = a1.callTool("echo", new java.util.LinkedHashMap<>());
        check("isError=true → RESULT=false + mcp_tool_error + 文本保留",
                r1 != null && !r1.parseBoolean("result", true)
                        && "mcp_tool_error".equals(r1.getStringParam("errorCode", ""))
                        && String.valueOf(r1.getParam("skillOutput", "")).contains("disk full")
                        && t1.isConnected());

        // 普通成功 isError 缺失 → 仍成功
        FakeTransport t2 = new FakeTransport();
        TLMcpAgent a2 = newAgent(t2, "{\"jsonrpc\":\"2.0\",\"id\":__ID__,\"result\":{\"content\":"
                + "[{\"type\":\"text\",\"text\":\"ECHO\"}]}}");
        TLMsg r2 = a2.callTool("echo", new java.util.LinkedHashMap<>());
        check("isError 缺失 → 仍 RESULT=true 输出文本",
                r2 != null && r2.parseBoolean("result", false)
                        && String.valueOf(r2.getParam("skillOutput", "")).contains("ECHO"));

        // 普通 JSON 错 id：必须拒绝（旧实现 parseResponse 不传 expectedId 直接接受）
        FakeTransport t3 = new FakeTransport();
        TLMcpAgent a3 = newAgent(t3, "{\"jsonrpc\":\"2.0\",\"id\":999,\"result\":{\"content\":"
                + "[{\"type\":\"text\",\"text\":\"WRONG\"}]}}");
        TLMsg r3 = a3.callTool("echo", new java.util.LinkedHashMap<>());
        check("普通 JSON 响应 id 不匹配 → 拒绝",
                r3 != null && !r3.parseBoolean("result", true)
                        && String.valueOf(r3.getParam("skillOutput", "")).contains("id mismatch"));

        McpJsonRpc rpc = new McpJsonRpc();
        check("isToolCallError 解析", rpc.isToolCallError(com.google.gson.JsonParser.parseString(
                "{\"isError\":true}").getAsJsonObject())
                && !rpc.isToolCallError(com.google.gson.JsonParser.parseString(
                "{\"content\":[]}").getAsJsonObject()));
    }

    /** initialized 通知失败（HTTP 500）：connect 必须失败且不置 connected=true */
    static void sseNotificationFailureFailsConnect() throws Exception {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
            boolean notification = !body.contains("\"id\"");
            if (notification) {
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
                return;
            }
            com.google.gson.JsonObject req = com.google.gson.JsonParser.parseString(body).getAsJsonObject();
            String json = "{\"jsonrpc\":\"2.0\",\"id\":" + req.get("id") + ",\"result\":{}}";
            byte[] out = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(out); }
        });
        server.start();
        try {
            SseMcpTransport t = new SseMcpTransport("http://127.0.0.1:"
                    + server.getAddress().getPort() + "/mcp", 2000, (m, l) -> { }, true, true);
            boolean failed = false;
            try { t.connect("selftest", "1.0"); }
            catch (Exception e) { failed = true; }
            check("initialized 通知非 2xx → connect 失败且 connected=false",
                    failed && !t.isConnected());
        } finally {
            server.stop(0);
        }
    }

    static void jsonRpcIdChecks() throws Exception {
        McpJsonRpc rpc = new McpJsonRpc();
        String req = rpc.buildRequest("tools/list", null);
        String id = rpc.idOf(req);
        check("idOf 提取请求 id", id != null && !id.isEmpty());

        String okBody = "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"tools\":[]}}";
        JsonObject ok = rpc.parseResponse(okBody, id);
        check("id 匹配：正常解析 result", ok.has("tools"));

        try {
            rpc.parseResponse(okBody, "999");
            check("id 不匹配：抛出异常", false);
        } catch (McpJsonRpc.McpRpcException e) {
            check("id 不匹配：抛出异常并点名", e.getMessage() != null
                    && e.getMessage().contains("mismatch"));
        }

        try {
            rpc.parseResponse("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}", id);
            check("通知无 id：抛出异常（不当空结果）", false);
        } catch (McpJsonRpc.McpRpcException e) {
            check("通知无 id：抛出异常（不当空结果）", e.getMessage() != null
                    && e.getMessage().contains("notification"));
        }

        check("idOf 通知返回 null",
                rpc.idOf("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/x\"}") == null);
        check("idOf 字符串 id", "abc".equals(
                rpc.idOf("{\"jsonrpc\":\"2.0\",\"id\":\"abc\",\"result\":{}}")));
    }

    static void sseEventMatchingChecks() throws Exception {
        // 通知 event 在前，真正响应在后：必须跳过通知、命中 id
        String sse = "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}\n\n"
                + "data: {\"jsonrpc\":\"2.0\",\"id\":7,\"result\":{\"ok\":1}}\n\n";
        SseMcpTransport t = new SseMcpTransport("http://127.0.0.1:1", 1000, (m, l) -> { });
        String hit = t.parseSseResponse(sse, "7");
        check("SSE 跳过通知、按 id 命中", hit != null && hit.contains("\"ok\":1"));

        String mismatchFirst = "data: {\"jsonrpc\":\"2.0\",\"id\":8,\"result\":{\"ok\":2}}\n\n"
                + "data: {\"jsonrpc\":\"2.0\",\"id\":9,\"result\":{\"ok\":3}}\n\n";
        String hit9 = t.parseSseResponse(mismatchFirst, "9");
        check("SSE 跳过乱序响应、命中目标 id", hit9 != null && hit9.contains("\"ok\":3"));

        String multiLine = "data: {\"jsonrpc\":\"2.0\",\n"
                + "data: \"id\":10,\"result\":{\"ok\":4}}\n\n";
        String hit10 = t.parseSseResponse(multiLine, "10");
        check("SSE 多行 data 拼接后按 id 命中", hit10 != null && hit10.contains("\"ok\":4"));

        try {
            t.parseSseResponse(sse, "404");
            check("SSE 无匹配 id：抛异常（不拿最后一个事件冒充）", false);
        } catch (java.io.IOException e) {
            check("SSE 无匹配 id：抛异常（不拿最后一个事件冒充）",
                    e.getMessage() != null && e.getMessage().contains("without response"));
        }
    }

    /** 服务器发完一个匹配 event 后保持连接：必须立即返回，而不是等 body 读完/超时。 */
    static void sseIncrementalReadCheck() throws Exception {
        ServerSocket ss = new ServerSocket(0);
        Thread server = new Thread(() -> {
            try (ServerSocket srv = ss; Socket s = srv.accept()) {
                BufferedReader in = new BufferedReader(new InputStreamReader(
                        s.getInputStream(), StandardCharsets.US_ASCII));
                String line;
                while ((line = in.readLine()) != null && !line.isEmpty()) { /* drain headers */ }
                OutputStream out = s.getOutputStream();
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n"
                        + "Connection: keep-alive\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.write(("data: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"tools\":[]}}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.flush();
                Thread.sleep(5000);   // 保持连接：旧实现 body().string() 会阻塞到这里/超时
            } catch (Exception ignored) { }
        }, "mcp-sse-keepalive-server");
        server.setDaemon(true);
        server.start();

        SseMcpTransport t = new SseMcpTransport("http://127.0.0.1:" + ss.getLocalPort(),
                5000, (m, l) -> { });
        McpJsonRpc rpc = new McpJsonRpc();
        String req = rpc.buildRequest("tools/list", null);   // 首个请求 id=1
        long t0 = System.currentTimeMillis();
        String resp = null;
        try {
            resp = t.send(req);
        } catch (Exception e) {
            check("SSE 命中后立即返回（send 异常: " + e + "）", false);
            return;
        }
        long elapsed = System.currentTimeMillis() - t0;
        check("SSE 命中后立即返回（不等长连接关闭，耗时 " + elapsed + "ms）",
                resp != null && resp.contains("\"tools\"") && elapsed < 2000);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
