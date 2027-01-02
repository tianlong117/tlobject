package cn.tianlong.tlobject.aiagent.policy;

import java.net.IDN;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.Locale;

/**
 * 统一的 SSRF / 地址分类策略（2026-12-28 守卫集中化）。
 *
 * <p>此前同一套判定分散在 {@code TLHttpRequestSkill}、{@code SseMcpTransport}、
 * {@code TLUserToolService} 三处各自拷贝，改一处漏两处。现集中到这里，各自改为调用本类。</p>
 *
 * <ul>
 *   <li>{@link #isAlwaysBlocked}：无论宽松/严格模式都拒绝——链路本地（含云元数据
 *       169.254/16、fe80::/10）、任意本地、组播、文档/基准/保留段，以及落在 CGNAT/ULA
 *       段内的已知云元数据地址（阿里云 100.100.100.200、AWS IPv6 fd00:ec2::254）；</li>
 *   <li>{@link #isPrivateOrLoopback}：严格模式额外拒绝——回环、RFC1918 私网、CGNAT、
 *       IPv6 ULA、基准段、0.0.0.0/8。</li>
 * </ul>
 */
public final class TLSsrfPolicy {

    private TLSsrfPolicy() { }

    /** 无论宽松/严格都拒绝：链路本地（含云元数据 169.254/16、fe80::/10）、任意本地、
     *  组播、文档/基准/保留段，以及落在 CGNAT/ULA 段内的已知云元数据地址。 */
    public static boolean isAlwaysBlocked(InetAddress a) {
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
                    return isAlwaysBlocked(InetAddress.getByAddress(
                            new byte[]{b[12], b[13], b[14], b[15]}));
                } catch (UnknownHostException e) {
                    return true;                                        // 解析不了按拒绝（fail-closed）
                }
            }
            // IPv4-compatible（::a.b.c.d，前 12 字节 0）：映射到 IPv4 再判（::1 是回环，不按 0.0.0.1 的
            // "0.0.0.0/8 保留"处理，交给调用方的回环判定）
            boolean v4compat = true;
            for (int i = 0; i < 12; i++) if (b[i] != 0) { v4compat = false; break; }
            if (v4compat) {
                boolean loopback6 = (b[12] & 0xff) == 0 && (b[13] & 0xff) == 0
                        && (b[14] & 0xff) == 0 && (b[15] & 0xff) == 1;
                if (!loopback6) {
                    try {
                        return isAlwaysBlocked(InetAddress.getByAddress(
                                new byte[]{b[12], b[13], b[14], b[15]}));
                    } catch (UnknownHostException e) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** 严格模式额外拒绝：环回/私有 RFC1918/CGNAT/ULA/基准段 */
    public static boolean isPrivateOrLoopback(InetAddress a) {
        if (a == null || isAlwaysBlocked(a)) return true;
        if (a.isLoopbackAddress() || a.isSiteLocalAddress()) return true;
        byte[] b = a.getAddress();
        if (b.length == 4) {
            int b0 = b[0] & 0xff, b1 = b[1] & 0xff;
            if (b0 == 0) return true;                              // 0.0.0.0/8
            if (b0 == 100 && (b1 & 0xC0) == 64) return true;       // 100.64/10 CGNAT
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return true;  // 198.18/15 benchmark
            return false;
        }
        if (b.length == 16) {
            int b0 = b[0] & 0xff;
            if ((b0 & 0xfe) == 0xfc) return true;                  // fc00::/7 ULA
            boolean mapped = true;
            for (int i = 0; i < 10; i++) if (b[i] != 0) { mapped = false; break; }
            if (mapped && (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff) {
                try {
                    return isPrivateOrLoopback(InetAddress.getByAddress(
                            new byte[]{b[12], b[13], b[14], b[15]}));
                } catch (UnknownHostException e) {
                    return true;
                }
            }
            boolean v4compat = true;
            for (int i = 0; i < 12; i++) if (b[i] != 0) { v4compat = false; break; }
            if (v4compat) {
                boolean loopback6 = (b[12] & 0xff) == 0 && (b[13] & 0xff) == 0
                        && (b[14] & 0xff) == 0 && (b[15] & 0xff) == 1;
                if (loopback6) return true;
                try {
                    return isPrivateOrLoopback(InetAddress.getByAddress(
                            new byte[]{b[12], b[13], b[14], b[15]}));
                } catch (UnknownHostException e) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 当前配置下是否拒绝：宽松模式只拒链路本地/保留；严格模式连私有/环回一起拒 */
    public static boolean isBlocked(InetAddress a, boolean allowPrivateNetwork) {
        return allowPrivateNetwork ? isAlwaysBlocked(a) : isPrivateOrLoopback(a);
    }

    /**
     * 解析 IP 字面量（IPv4 点分/IPv6/WHATWG 数字主机写法）；普通域名返回 null 交给 DNS 守卫。
     *
     * <p>2026-12-30 审计：旧实现把数字写法交给 {@link InetAddress#getByName} —— Java 只认点分十进制
     * 与 IPv6，对 {@code 0xa9fea9fe} / {@code 0251.0376.0251.0376} / {@code 2852039166}
     * 一律按域名做 DNS（失败）返回 null 当普通域名放行；而 Chromium/Playwright 按 WHATWG URL
     * 规范把它们归一化成 169.254.169.254 → 浏览器 SSRF 三道检查可被整体绕过。
     * 现自行按 WHATWG IPv4 parser 解析（十六进制/八进制/省略段/单整数）。</p>
     */
    public static InetAddress parseIpLiteral(String host) {
        if (host == null || host.isEmpty()) return null;
        String h = stripBrackets(host.trim());
        if (h.isEmpty()) return null;
        if (h.indexOf(':') >= 0) {
            try { return InetAddress.getByName(h); }
            catch (Exception e) { return null; }
        }
        byte[] v4 = parseWhatwgIpv4(h);
        if (v4 == null) return null;
        try { return InetAddress.getByAddress(v4); }
        catch (UnknownHostException e) { return null; }
    }

    /**
     * WHATWG URL 规范的 IPv4 parser（host 必须以"数字"结尾，由 {@link #endsInNumber} 判定）。
     * 返回 4 字节地址；不是合法 IPv4 数字写法返回 null。
     */
    static byte[] parseWhatwgIpv4(String host) {
        if (host == null || host.isEmpty()) return null;
        String[] rawParts = host.split("\\.", -1);
        // 规范：最后一项为空则去掉（仅去掉一次）
        if (rawParts.length > 1 && rawParts[rawParts.length - 1].isEmpty())
            rawParts = Arrays.copyOf(rawParts, rawParts.length - 1);
        if (rawParts.length == 0 || rawParts.length > 4) return null;
        long[] nums = new long[rawParts.length];
        for (int i = 0; i < rawParts.length; i++) {
            String p = rawParts[i];
            if (p.isEmpty()) return null;
            int radix = 10;
            String digits = p;
            if (p.length() >= 2 && p.charAt(0) == '0'
                    && (p.charAt(1) == 'x' || p.charAt(1) == 'X')) {
                radix = 16;
                digits = p.substring(2);
            } else if (p.length() >= 2 && p.charAt(0) == '0') {
                radix = 8;
                digits = p.substring(1);
            }
            long val = 0;
            for (int j = 0; j < digits.length(); j++) {
                char c = digits.charAt(j);
                if (c > 0x7f) return null;
                int d = Character.digit(c, radix);
                if (d < 0) return null;
                val = val * radix + d;
                if (val > 0xFFFFFFFFL) return null;
            }
            nums[i] = val;   // "0x"/"00" 等去掉前缀后为空 → 0
        }
        // 规范：除最后一项外每项 <= 255；最后一项 < 256^(5-项数)
        for (int i = 0; i < nums.length - 1; i++)
            if (nums[i] > 255) return null;
        long limit = 1L << (8 * (5 - nums.length));   // 项数 1..4 → 2^32..2^8
        if (nums[nums.length - 1] >= limit) return null;
        long ipv4 = nums[nums.length - 1];
        for (int i = 0; i < nums.length - 1; i++)
            ipv4 += nums[i] << (8 * (3 - i));
        return new byte[]{
                (byte) ((ipv4 >>> 24) & 0xff), (byte) ((ipv4 >>> 16) & 0xff),
                (byte) ((ipv4 >>> 8) & 0xff), (byte) (ipv4 & 0xff)};
    }

    /** WHATWG "ends in a number"：决定一个 host 应按 IPv4 解析（而不是作为域名）。 */
    static boolean endsInNumber(String host) {
        if (host == null || host.isEmpty()) return false;
        String[] parts = host.split("\\.", -1);
        if (parts.length == 0) return false;
        if (parts[parts.length - 1].isEmpty()) {
            if (parts.length == 1) return false;
            parts = Arrays.copyOf(parts, parts.length - 1);
        }
        if (parts.length == 0) return false;
        String last = parts[parts.length - 1];
        if (last.isEmpty()) return false;
        if (isAllDigits(last)) return true;
        if (last.length() >= 2 && last.charAt(0) == '0'
                && (last.charAt(1) == 'x' || last.charAt(1) == 'X'))
            return isAllHex(last.substring(2));
        return false;
    }

    private static boolean isAllDigits(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static boolean isAllHex(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!ok) return false;
        }
        return true;
    }

    private static String stripBrackets(String host) {
        if (host != null && host.length() >= 2 && host.startsWith("[") && host.endsWith("]"))
            return host.substring(1, host.length() - 1);
        return host;
    }

    /** URL host 的 %XX 百分号解码（WHATWG host 解析先解码再判数字/IP；解码失败按原文） */
    static String decodeHost(String host) {
        if (host == null || host.indexOf('%') < 0) return host;
        try {
            return URLDecoder.decode(host.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return host;
        }
    }

    /**
     * host 的 WHATWG/IDNA 归一化（2026-12-31 审计 M1）：
     * - %XX 解码（decodeHost）；去掉 TAB/LF/CR（WHATWG URL parser 会忽略）；
     * - 其他控制字符 → 返回 null（非法，fail-closed）；
     * - 含非 ASCII 时：NFKC 全角折叠（全角数字→ASCII）+ U+3002/U+FF0E/U+FF61 → '.'，
     *   再 IDN.toASCII 转 punycode（Chromium 按 UTS46 同样把全角数字/句点归一化到 ASCII 数字 IP，
     *   Java URI/URL 却把全角 host 原样返回，endsInNumber 不认 → 数字 IP 判定可被绕过）；转换失败返回 null。
     * 返回 null 表示 host 非法（调用方按拒绝处理）。
     */
    static String normalizeHost(String host) {
        if (host == null) return null;
        String h = decodeHost(host.trim());
        if (h == null) return null;
        StringBuilder sb = new StringBuilder(h.length());
        for (int i = 0; i < h.length(); i++) {
            char c = h.charAt(i);
            if (c == '\t' || c == '\n' || c == '\r') continue;
            if (c < 0x20 || c == 0x7f) return null;
            sb.append(c);
        }
        h = sb.toString().trim();
        if (h.isEmpty()) return h;
        boolean nonAscii = false;
        for (int i = 0; i < h.length(); i++) {
            if (h.charAt(i) > 0x7f) { nonAscii = true; break; }
        }
        if (!nonAscii) return h;
        try {
            String n = Normalizer.normalize(h, Normalizer.Form.NFKC);
            n = n.replace('。', '.').replace('．', '.').replace('｡', '.');
            return IDN.toASCII(n);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 执行器级网络兜底（不做 DNS 解析——各工具自身的 DNS 守卫负责解析后检查）：
     * 校验 URL 语法（仅 http/https、必须有主机名）与字面 IP 是否命中始终拒绝段。
     * 宽松/严格私网策略由调用方工具自己按配置决定，这里只管"任何配置都不该访问"的地址。
     *
     * @return null=通过；否则为拒绝文案
     */
    public static String checkUrlLiteral(String url) {
        if (url == null || url.trim().isEmpty()) return null;
        String raw = url.trim();
        // WHATWG URL parser 会剥掉 TAB/LF/CR：带这些字符的 URL 在这里直接拒绝（fail-closed），
        // 避免 "http://169.254.\t169.254/" 这类形式在别处被归一化后绕过
        if (raw.indexOf('\t') >= 0 || raw.indexOf('\n') >= 0 || raw.indexOf('\r') >= 0)
            return "URL 不合法（含控制字符）: " + raw.replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r");
        String[] sh = schemeAndHost(raw);
        if (sh == null) return "URL 不合法: " + raw;
        String scheme = sh[0];
        String host = sh[1];
        if (scheme == null || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)))
            return "只允许 http/https URL: " + raw;
        if (host == null || host.trim().isEmpty())
            return "URL 缺少主机名: " + raw;
        String normalized = normalizeHost(host);
        if (normalized == null)
            return "URL 主机名不合法（含控制字符或无法归一化）: " + host;
        if (normalized.isEmpty())
            return "URL 缺少主机名: " + raw;
        String h = normalized.toLowerCase(Locale.ROOT);
        if (h.equals("metadata.google.internal") || h.equals("169.254.169.254")
                || h.equals("169.254.170.2") || h.equals("100.100.100.200"))
            return "不允许访问该地址: " + host;
        InetAddress lit = parseIpLiteral(h);
        if (lit != null && isAlwaysBlocked(lit))
            return "不允许访问该地址（云元数据/链路本地/保留段）: " + host;
        // fail-closed：形似数字/IP 的主机但按 WHATWG 解析不出（如 1.2.3.4.5、abc.0x1）→ 拒绝；
        // Chromium 对这类 host 会判 URL 非法，而 Java DNS 可能按普通域名去查/被搜索域改写
        if (lit == null && h.indexOf(':') < 0 && endsInNumber(h))
            return "URL 主机名不合法（数字/IP 形式无法解析）: " + host;
        if (lit == null && h.indexOf(':') >= 0)
            return "URL 主机名不合法（IPv6 字面量无法解析）: " + host;
        return null;
    }

    /**
     * 解析 URL 的 scheme/host：严格 URI 失败（非 ASCII 路径、空格等合法但非 RFC 字面的 URL）时
     * 回退宽容的 {@link java.net.URL}，避免把合规 URL 误判成非法。解析失败返回 null。
     * @return [scheme, host]（任一可为 null/空）
     */
    static String[] schemeAndHost(String raw) {
        try {
            URI u = new URI(raw);
            return new String[]{u.getScheme(), u.getHost()};
        } catch (Exception ignored) {
            // fall through：含空格/非 ASCII 等字符的 URL 交宽容解析
        }
        try {
            java.net.URL u = new java.net.URL(raw);
            return new String[]{u.getProtocol(), u.getHost()};
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 解析主机名并检查解析结果是否落在始终拒绝段（云元数据/链路本地/保留段，任何配置都不放行）。
     * 等价于 {@code checkUrlResolved(url, true)}（宽松模式：只拒始终拒绝段，放行私网/回环）。
     * 解析失败返回 null（交给工具自身报错）。供 browser 等不能只查字面 IP 的入口使用。
     */
    public static String checkUrlResolved(String url) {
        return checkUrlResolved(url, true, null);
    }

    /**
     * 带模式的重载（H-39）：{@code allowPrivateNetwork=false}（严格模式）时字面 IP 与 DNS
     * 解析结果都走 {@link #isBlocked}（连私网/回环一并拒绝）——旧实现字面 IP 直接 return null，
     * 严格调用方会放行 127.0.0.1/10.0.0.5 这类字面 IP。
     */
    public static String checkUrlResolved(String url, boolean allowPrivateNetwork) {
        return checkUrlResolved(url, allowPrivateNetwork, null);
    }

    /**
     * 带模式与解析结果输出的重载（H-40：DNS rebinding 防护用）。{@code resolvedOut} 非空时
     * 把已通过校验的解析地址写入（字面 IP 时为该 IP），供能固定 IP 的连接器复用
     * （host→IP 固定，避免校验后二次解析被 DNS rebinding 换到内网）。
     */
    public static String checkUrlResolved(String url, boolean allowPrivateNetwork,
                                          java.util.List<InetAddress> resolvedOut) {
        String litErr = checkUrlLiteral(url);
        if (litErr != null) return litErr;
        if (url == null || url.trim().isEmpty()) return null;
        String[] sh = schemeAndHost(url.trim());
        if (sh == null || sh[1] == null || sh[1].trim().isEmpty()) return null;
        String host = decodeHost(sh[1]).trim();
        // 2026-12-31 审计 M1：先做与 checkUrlLiteral 同口径的归一化（全角/IDNA），再按 ASCII host 做 DNS
        String normHost = normalizeHost(sh[1]);
        if (normHost == null || normHost.isEmpty()) return null;   // 非法 host 已由 checkUrlLiteral 拒绝
        String bare = stripBrackets(normHost);
        InetAddress lit = parseIpLiteral(bare);
        if (lit != null) {
            // H-39：字面 IP 也要按模式判定（旧实现直接 return null，严格模式私网/回环字面 IP 被放行）
            if (isBlocked(lit, allowPrivateNetwork))
                return "不允许访问该地址: " + host;
            if (resolvedOut != null) resolvedOut.add(lit);
            return null;
        }
        if (bare.indexOf(':') >= 0) return null;         // 非法 IPv6 已由 checkUrlLiteral 拒绝
        try {
            InetAddress[] addrs = InetAddress.getAllByName(bare);
            if (addrs != null) {
                for (InetAddress a : addrs) {
                    if (a == null) continue;
                    if (isBlocked(a, allowPrivateNetwork))
                        return "不允许访问该地址（域名解析到云元数据/链路本地/保留段"
                                + (allowPrivateNetwork ? "" : "/私有/回环") + "）: " + host
                                + " -> " + a.getHostAddress();
                    if (resolvedOut != null) resolvedOut.add(a);
                }
            }
        } catch (UnknownHostException ignored) {
            // 解析不到：交给工具本身报错（不把 DNS 故障当作 SSRF）
        }
        return null;
    }

    /**
     * host 是否可解析（字面 IP 或系统 DNS 能解析出地址）。
     * 供调用方判断"放行结果"是否可缓存（DNS 故障返回 false，不能当"已确认允许"缓存）。
     */
    public static boolean hostResolvable(String host) {
        if (host == null) return false;
        String norm = normalizeHost(host);
        if (norm == null) return false;
        String bare = stripBrackets(norm.trim());
        if (bare.isEmpty()) return false;
        if (parseIpLiteral(bare) != null) return true;
        if (bare.indexOf(':') >= 0) return false;
        try {
            InetAddress.getAllByName(bare);
            return true;
        } catch (UnknownHostException e) {
            return false;
        }
    }
}
