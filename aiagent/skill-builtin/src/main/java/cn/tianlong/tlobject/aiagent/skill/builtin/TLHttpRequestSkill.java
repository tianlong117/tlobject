package cn.tianlong.tlobject.aiagent.skill.builtin;

import cn.tianlong.tlobject.aiagent.TLBaseSkill;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import okhttp3.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * HTTP请求Skill。允许LLM发起HTTP GET/POST请求获取外部数据。
 * 函数名: http_request
 *
 * 创建日期：2026/7/4
 * 作者:tianlong
 */
public class TLHttpRequestSkill extends TLBaseSkill {

    private OkHttpClient httpClient;
    private Gson gson;

    /** 响应体读取上限（KB，params 可配）。此前 body().string() 全量物化——抓超大页面/文件会吃爆内存
     *  （OOM 是 Error，逃出 execute 经框架链 shutdown 整个应用）；改为流式读取封顶，超出截断并注明 */
    private int maxResponseKB = 2048;
    /** 返回给模型的 body 字符上限（params 可配）。此前硬编码 5000：配 maxResponseKB>5KB 也没用 */
    private int maxBodyChars = 5000;

    /** SSRF 防护分级：true（默认）= 允许私有/环回（内网业务系统开箱即用），
     *  但仍始终拒绝链路本地/云元数据（169.254/16、fe80::/10）与保留段；
     *  false = 严格模式（云/多用户部署），私有/环回一并拒绝。 */
    private boolean allowPrivateNetwork = true;
    /** 额外放行主机白名单（逗号分隔、精确匹配、大小写不敏感）；用于只放行个别内网域名 */
    private Set<String> allowedHosts = Set.of();
    /** 整次调用上限（秒）：防慢速 drip 长期占用线程（connect/read 超时管不到总时长） */
    private long callTimeoutSeconds = 120;

    public TLHttpRequestSkill() {
        super();
    }

    public TLHttpRequestSkill(String name) {
        super(name);
    }

    public TLHttpRequestSkill(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }

    @Override
    protected void setModuleParams() {
        super.setModuleParams();
        if (skillName == null || skillName.isEmpty())
            skillName = "http_request";
        if (skillDescription == null || skillDescription.isEmpty())
            skillDescription = "Send HTTP requests to fetch web content or call APIs. Supports GET and POST methods with custom headers and body.";

        if (params != null && params.get("maxResponseKB") != null) {
            // 负值钳到 0：负上限会让读取/截断行为异常（maxBodyChars 负值曾导致 substring 越界异常逃逸）
            try { maxResponseKB = Math.max(0, Integer.parseInt(params.get("maxResponseKB").trim())); }
            catch (NumberFormatException ignored) {}
        }
        if (params != null && params.get("maxBodyChars") != null) {
            try { maxBodyChars = Math.max(0, Integer.parseInt(params.get("maxBodyChars").trim())); }
            catch (NumberFormatException ignored) {}
        }
        if (params != null && params.get("allowPrivateNetwork") != null)
            allowPrivateNetwork = Boolean.parseBoolean(
                    String.valueOf(params.get("allowPrivateNetwork")).trim());
        if (params != null && params.get("allowedHosts") != null) {
            Set<String> hosts = new LinkedHashSet<>();
            for (String h : String.valueOf(params.get("allowedHosts")).split(",")) {
                String t = h.trim().toLowerCase(Locale.ROOT);
                if (!t.isEmpty()) hosts.add(t);
            }
            allowedHosts = Set.copyOf(hosts);
        }
        if (params != null && params.get("callTimeoutSeconds") != null) {
            try {
                long v = Long.parseLong(String.valueOf(params.get("callTimeoutSeconds")).trim());
                if (v > 0) callTimeoutSeconds = v;
            } catch (NumberFormatException ignored) {}
        }

        // 默认参数schema
        if (parameterSchema == null || parameterSchema.isEmpty()) {
            parameterSchema = new LinkedHashMap<>();
            Map<String, Object> urlProp = new LinkedHashMap<>();
            urlProp.put("type", "string");
            urlProp.put("description", "The URL to send the request to");
            urlProp.put("required", true);
            parameterSchema.put("url", urlProp);

            Map<String, Object> methodProp = new LinkedHashMap<>();
            methodProp.put("type", "string");
            methodProp.put("description", "HTTP method: GET or POST");
            methodProp.put("enum", new String[]{"GET", "POST"});
            parameterSchema.put("method", methodProp);

            Map<String, Object> headersProp = new LinkedHashMap<>();
            headersProp.put("type", "object");
            headersProp.put("description", "Optional HTTP headers as key-value pairs");
            parameterSchema.put("headers", headersProp);

            Map<String, Object> bodyProp = new LinkedHashMap<>();
            bodyProp.put("type", "string");
            bodyProp.put("description", "Request body (for POST requests)");
            parameterSchema.put("body", bodyProp);
        }
    }

    @Override
    protected TLBaseModule init() {
        // 幂等：重复 init（显式 runInit / 重入路径）不再新建 OkHttpClient（连接池 + Dispatcher 线程会泄漏）
        if (httpClient != null) return this;
        // disableHtmlEscaping：默认 Gson 会把 = & < > 转成 = 等，工具输出可读性变差
        gson = new GsonBuilder().disableHtmlEscaping().create();
        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .callTimeout(callTimeoutSeconds, TimeUnit.SECONDS)
                // 域名解析即校验：解析结果含私有/环回/保留地址直接拒绝（也覆盖重定向的每一跳）
                .dns(new SsrfGuardDns(Dns.SYSTEM));
        // 网络拦截器兜底：按实际连接的远端地址复核（IP 字面量不经 Dns；防解析/连接间切换）
        builder.addNetworkInterceptor(chain -> {
            String host = chain.request().url().host();
            if (!isAllowedHost(host)) {
                Connection c = chain.connection();
                if (c != null && c.route() != null
                        && c.route().socketAddress() instanceof InetSocketAddress) {
                    InetAddress addr = ((InetSocketAddress) c.route().socketAddress()).getAddress();
                    if (isBlockedAddress(addr))
                        throw new IOException("SSRF blocked: " + host
                                + " -> " + addr.getHostAddress()
                                + "（链路本地/云元数据/保留段，或严格模式下的私有/环回；"
                                + "如有需要请用 allowedHosts 放行）");
                }
            }
            return chain.proceed(chain.request());
        });
        httpClient = builder.build();
        return this;
    }

    @Override
    @SuppressWarnings("unchecked")
    protected TLMsg execute(Object fromWho, TLMsg msg) {
        // 提取输入
        Map<String, Object> input = (Map<String, Object>) msg.getMapParam(AI_P_SKILLINPUT, new LinkedHashMap<>());
        if (input.isEmpty()) {
            // 兼容直接从msg参数提取
            input = new LinkedHashMap<>();
            if (msg.containsParam("url")) input.put("url", msg.getStringParam("url", ""));
            if (msg.containsParam("method")) input.put("method", msg.getStringParam("method", "GET"));
            if (msg.containsParam("headers")) input.put("headers", msg.getMapParam("headers", new LinkedHashMap<>()));
            if (msg.containsParam("body")) input.put("body", msg.getStringParam("body", ""));
        }

        // asString（非 (String) 强转）：LLM 发数字/布尔时 Gson 解析为 Double/Boolean，强转 CCE 会逃出
        // execute 经框架异常链（无 exceptionHandler 时 moduleFactory.shutdown(-1)）终止整个应用
        String url = asString(input.getOrDefault("url", ""), "");
        String method = asString(input.getOrDefault("method", "GET"), "GET");
        // headers 的 Map 强转同理：非 Map 值（如数字）强转 CCE 同样会杀死应用；非 Map 按"未传"处理
        Object headersRaw = input.getOrDefault("headers", new LinkedHashMap<>());
        Map<String, Object> headers = headersRaw instanceof Map ? (Map<String, Object>) headersRaw : new LinkedHashMap<>();
        String body = asString(input.getOrDefault("body", ""), "");

        if (url.isEmpty()) {
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "Error: URL is required");
        }

        try {
            HttpUrl parsedUrl = HttpUrl.get(url);
            // IP 字面量不经 Dns：先判一次（localhost/127/169.254.x/内网段等直接拒绝）
            if (!isAllowedHost(parsedUrl.host())) {
                InetAddress literal = parseIpLiteral(parsedUrl.host());
                if (literal != null && isBlockedAddress(literal)) {
                    return createMsg().setParam(RESULT, false)
                            .setParam(AI_P_SKILLOUTPUT, "Error: SSRF blocked: "
                                    + parsedUrl.host() + " -> " + literal.getHostAddress()
                                    + "（链路本地/云元数据/保留段，或严格模式下的私有/环回；"
                                    + "如有需要请用 allowedHosts 放行）");
                }
            }
            Request.Builder builder = new Request.Builder().url(parsedUrl);

            // 设置请求头。Content-Type 单独处理：OkHttp 的 BridgeInterceptor 会用
            // RequestBody 的 media type **覆盖**同名 header（不是追加），用户显式传的值
            // 若不接进 RequestBody 就会被静默丢弃、强制成 application/json
            String userContentType = null;
            if (headers != null) {
                for (Map.Entry<String, Object> h : headers.entrySet()) {
                    String k = h.getKey();
                    if ("Content-Type".equalsIgnoreCase(k)) {
                        userContentType = String.valueOf(h.getValue());
                    } else {
                        builder.addHeader(k, String.valueOf(h.getValue()));
                    }
                }
            }

            // 设置请求方法
            if ("POST".equalsIgnoreCase(method)) {
                MediaType mediaType = MediaType.parse(
                        userContentType != null ? userContentType : "application/json; charset=utf-8");
                RequestBody requestBody = RequestBody.create(mediaType,
                        body != null ? body : "");
                builder.post(requestBody);
            } else {
                if (userContentType != null) builder.addHeader("Content-Type", userContentType);
                builder.get();
            }

            Request request = builder.build();
            putLog("HTTP Skill: " + method + " " + url, LogLevel.DEBUG);

            try (Response response = httpClient.newCall(request).execute()) {
                String responseBody = readBodyCapped(response, maxResponseKB * 1024L);
                int statusCode = response.code();

                Map<String, Object> result = new LinkedHashMap<>();
                result.put("status", statusCode);
                // 字符上限可配（默认 5000，保持原行为）：原先硬编码，maxResponseKB 配大了也不生效
                result.put("body", responseBody.length() > maxBodyChars
                        ? responseBody.substring(0, maxBodyChars) + "...(truncated)" : responseBody);
                result.put("headers", response.headers().toMultimap());

                // 3xx 不算成功：OkHttp 默认跟随可跟随的重定向，能落到这里的 3xx 是
                // 304/缺少 Location/重定向超限等"实际未拿到目标资源"的情况
                return createMsg()
                        .setParam(RESULT, statusCode >= 200 && statusCode < 300)
                        .setParam(AI_P_SKILLOUTPUT, gson.toJson(result));
            }
        } catch (IOException e) {
            putLog("HTTP Skill error: " + e.toString(), LogLevel.ERROR);
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "HTTP request failed: " + e.getMessage());
        } catch (IllegalArgumentException e) {
            // 字符串化后的数字 url（如 "123"）/ 非法请求头名：OkHttp 抛 IllegalArgumentException——
            // 它是 RuntimeException，不在 IOException 捕获范围内，会逃出 execute 经框架异常链
            // （无 exceptionHandler 时 moduleFactory.shutdown(-1)）杀死整个应用；转成优雅报错
            putLog("HTTP Skill error: " + e.toString(), LogLevel.ERROR);
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "HTTP request failed (invalid url or headers): " + e.getMessage());
        }
    }

    // ======================== SSRF 防护 ========================

    private boolean isAllowedHost(String host) {
        return host != null && allowedHosts.contains(host.toLowerCase(Locale.ROOT));
    }

    /** 仅解析 IP 字面量（IPv4 点分/IPv6/整数/十六进制写法）；普通域名返回 null 交给 Dns 守卫。 */
    static InetAddress parseIpLiteral(String host) {
        if (host == null || host.isEmpty()) return null;
        String h = host;
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        boolean numeric = h.indexOf(':') >= 0
                || h.matches("[0-9.]+")
                || h.matches("(?i)0x[0-9a-f.]+");
        if (!numeric) return null;
        try { return InetAddress.getByName(h); }
        catch (Exception e) { return null; }
    }

    /**
     * 私有/环回/链路本地/保留地址判定。覆盖 IPv4 私有段、CGNAT、文档/基准段，
     * IPv6 环回/链路本地/ULA(fc00::/7)/文档段/6to4/Teredo 与 IPv4-mapped。
     * 169.254.169.254（云元数据）属链路本地，天然命中。
     */
    /** 无论宽松/严格都拒绝：链路本地（含云元数据 169.254/16、fe80::/10）、任意本地、
     *  组播、文档/基准/保留段，以及落在 CGNAT/ULA 段内的已知云元数据地址
     *  （阿里云 100.100.100.200、AWS IPv6 fd00:ec2::254——宽松模式「始终拒元数据」必须覆盖它们）。
     *  内网业务系统不会用这些地址。 */
    static boolean isAlwaysBlockedAddress(InetAddress a) {
        if (a == null) return true;
        if (a.isAnyLocalAddress() || a.isLinkLocalAddress() || a.isMulticastAddress()) return true;
        byte[] b = a.getAddress();
        if (b.length == 4) {
            int b0 = b[0] & 0xff, b1 = b[1] & 0xff, b2 = b[2] & 0xff, b3 = b[3] & 0xff;
            if (b0 == 0) return true;                                  // 0.0.0.0/8
            if (b0 == 100 && b1 == 100 && b2 == 100 && b3 == 200) return true; // 阿里云元数据
            if (b0 == 192 && b1 == 0 && b2 == 0) return true;          // 192.0.0/24
            if (b0 == 192 && b1 == 0 && b2 == 2) return true;          // 192.0.2/24 TEST-NET-1
            if (b0 == 198 && b1 == 51 && b2 == 100) return true;       // 198.51.100/24 TEST-NET-2
            if (b0 == 203 && b1 == 0 && b2 == 113) return true;        // 203.0.113/24 TEST-NET-3
            if (b0 >= 224) return true;                                // 组播 + 240/4 保留
            return false;
        }
        if (b.length == 16) {
            int b0 = b[0] & 0xff, b1 = b[1] & 0xff, b2 = b[2] & 0xff, b3 = b[3] & 0xff;
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0d && b3 == 0xb8) return true; // 2001:db8::/32
            if (b0 == 0x20 && b1 == 0x02) return true;                 // 2002::/16 6to4
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) return true; // 2001::/32 Teredo
            boolean ec2Meta = b0 == 0xfd && b1 == 0x00 && b2 == 0x0e && b3 == 0xc2;
            if (ec2Meta) {
                for (int i = 4; i < 14; i++) if (b[i] != 0) { ec2Meta = false; break; }
                if (ec2Meta && (b[14] & 0xff) == 0x02 && (b[15] & 0xff) == 0x54)
                    return true;                                       // AWS IPv6 元数据 fd00:ec2::254
            }
            boolean mapped = true;
            for (int i = 0; i < 10; i++) if (b[i] != 0) { mapped = false; break; }
            if (mapped && (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff) {
                try {
                    return isAlwaysBlockedAddress(InetAddress.getByAddress(
                            new byte[]{b[12], b[13], b[14], b[15]}));
                } catch (UnknownHostException e) {
                    return true;                                        // 解析不了按拒绝（fail-closed）
                }
            }
        }
        return false;
    }

    /** 严格模式额外拒绝：私有 RFC1918/ULA、环回、CGNAT、基准段。 */
    static boolean isDisallowedAddress(InetAddress a) {
        if (isAlwaysBlockedAddress(a)) return true;
        if (a == null) return true;
        if (a.isLoopbackAddress() || a.isSiteLocalAddress()) return true;
        byte[] b = a.getAddress();
        if (b.length == 4) {
            int b0 = b[0] & 0xff, b1 = b[1] & 0xff;
            if (b0 == 100 && (b1 & 0xC0) == 64) return true;           // 100.64/10 CGNAT
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return true;      // 198.18/15 benchmark
            return false;                                              // 10/8、172.16/12、192.168/16 已由 siteLocal 命中
        }
        if (b.length == 16) {
            int b0 = b[0] & 0xff;
            if ((b0 & 0xfe) == 0xfc) return true;                      // fc00::/7 ULA
            boolean mapped = true;
            for (int i = 0; i < 10; i++) if (b[i] != 0) { mapped = false; break; }
            if (mapped && (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff) {
                try {
                    return isDisallowedAddress(InetAddress.getByAddress(
                            new byte[]{b[12], b[13], b[14], b[15]}));
                } catch (UnknownHostException e) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 当前配置下是否拒绝：宽松模式只拒链路本地/保留；严格模式连私有/环回一起拒。 */
    private boolean isBlockedAddress(InetAddress a) {
        return allowPrivateNetwork ? isAlwaysBlockedAddress(a) : isDisallowedAddress(a);
    }

    /** Dns 守卫：解析结果含禁用地址即抛 UnknownHostException（连接前失败）。 */
    private final class SsrfGuardDns implements Dns {
        private final Dns delegate;
        SsrfGuardDns(Dns delegate) { this.delegate = delegate; }

        @Override
        public List<InetAddress> lookup(String hostname) throws UnknownHostException {
            List<InetAddress> addrs = delegate.lookup(hostname);
            if (isAllowedHost(hostname)) return addrs;
            List<InetAddress> ok = new ArrayList<>(addrs.size());
            for (InetAddress a : addrs) {
                if (isBlockedAddress(a))
                    throw new UnknownHostException("SSRF blocked: " + hostname + " -> "
                            + a.getHostAddress()
                            + "（链路本地/云元数据/保留段，或严格模式下的私有/环回；"
                            + "如有需要请用 allowedHosts 放行）");
                ok.add(a);
            }
            return ok;
        }
    }

    /** 流式读取响应体、封顶 maxBytes（读的是解压后字节；gzip 响应同样受封顶保护）。
     *  超限截断并附注明；UTF-8 边界截断可能产生一个替换符，可接受。 */
    private static String readBodyCapped(Response response, long maxBytes) throws IOException {
        ResponseBody b = response.body();
        if (b == null) return "";
        try (InputStream in = b.byteStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            long total = 0;
            int n;
            while (total < maxBytes && (n = in.read(buf, 0, (int) Math.min(buf.length, maxBytes - total))) > 0) {
                out.write(buf, 0, n);
                total += n;
            }
            boolean truncated = in.read() != -1;
            byte[] bytes = out.toByteArray();
            // 按 Content-Type 声明的 charset 解码（缺省 UTF-8），并做 BOM 嗅探：
            // 旧实现固定 UTF-8，GBK/GB18030 页面直接乱码
            java.nio.charset.Charset cs = StandardCharsets.UTF_8;
            if (b.contentType() != null) {
                java.nio.charset.Charset declared = b.contentType().charset(null);
                if (declared != null) cs = declared;
            }
            if (bytes.length >= 3 && (bytes[0] & 0xff) == 0xEF
                    && (bytes[1] & 0xff) == 0xBB && (bytes[2] & 0xff) == 0xBF) {
                cs = StandardCharsets.UTF_8;
            } else if (bytes.length >= 2 && (bytes[0] & 0xff) == 0xFF && (bytes[1] & 0xff) == 0xFE) {
                cs = StandardCharsets.UTF_16LE;
            } else if (bytes.length >= 2 && (bytes[0] & 0xff) == 0xFE && (bytes[1] & 0xff) == 0xFF) {
                cs = StandardCharsets.UTF_16BE;
            }
            String s = new String(bytes, cs);
            if (truncated)
                s = "...(response body exceeds " + (maxBytes / 1024) + "KB, truncated)\n" + s;   // 标记放头：下游还有一次"输出截 5000 字符"，放尾会被切掉
            return s;
        }
    }
}
