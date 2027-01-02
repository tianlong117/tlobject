package cn.tianlong.tlobject.aiagent.policy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 工具策略声明（2026-12-28 守卫集中化）。
 *
 * <p><strong>仅供框架安全守卫使用，绝不进入 LLM 的 function definitions JSON</strong>
 * （不浪费 token，也不向模型暴露内部约束细节）。</p>
 *
 * <p>来源（优先级从低到高）：工具类 {@code declaredToolPolicy()} 默认声明 →
 * 配置参数覆盖（{@code pathArgs} / {@code networkArgs} / {@code risk} / {@code domain} /
 * {@code requiresApproval}）→ 公共注册中心/个人资产 definition 同名键。</p>
 */
public final class ToolPolicySpec {

    public static final String RISK_READ = "read";
    public static final String RISK_WRITE = "write";
    public static final String RISK_DELETE = "delete";
    public static final String RISK_EXEC = "exec";
    public static final String RISK_AGENT = "agent";
    public static final String RISK_META = "meta";

    /** 未声明任何策略的工具（warn 模式告警、enforce 模式下敏感参数走审批） */
    public static final ToolPolicySpec UNCLASSIFIED = new ToolPolicySpec(
            Collections.emptyList(), Collections.emptyList(), "", "", false, false);

    /** 声明了哪些参数是路径（可为空） */
    public final List<String> pathArgs;
    /** 声明了哪些参数是 URL/主机（可为空） */
    public final List<String> networkArgs;
    /** read / write / delete / exec / agent / meta（空=未声明） */
    public final String risk;
    /** 域：file / net / office / memory / meta（仅展示/统计用） */
    public final String domain;
    /** 是否要求审批（工具自带强制审批提示；审批仍走 approvalGate） */
    public final boolean requiresApproval;
    /** 是否已显式声明策略（false → UNCLASSIFIED 语义） */
    public final boolean classified;

    private ToolPolicySpec(List<String> pathArgs, List<String> networkArgs, String risk,
                           String domain, boolean requiresApproval, boolean classified) {
        this.pathArgs = pathArgs == null ? Collections.emptyList() : Collections.unmodifiableList(pathArgs);
        this.networkArgs = networkArgs == null ? Collections.emptyList() : Collections.unmodifiableList(networkArgs);
        this.risk = risk == null ? "" : risk;
        this.domain = domain == null ? "" : domain;
        this.requiresApproval = requiresApproval;
        this.classified = classified;
    }

    public static ToolPolicySpec unclassified() {
        return UNCLASSIFIED;
    }

    /** 显式声明（classified=true） */
    public static ToolPolicySpec of(String risk, List<String> pathArgs, List<String> networkArgs) {
        return new ToolPolicySpec(pathArgs, networkArgs, risk, "", false, true);
    }

    public static ToolPolicySpec of(String risk, List<String> pathArgs, List<String> networkArgs,
                                    String domain, boolean requiresApproval) {
        return new ToolPolicySpec(pathArgs, networkArgs, risk, domain, requiresApproval, true);
    }

    public ToolPolicySpec withRequiresApproval(boolean req) {
        return new ToolPolicySpec(pathArgs, networkArgs, risk, domain, req, classified);
    }

    public ToolPolicySpec withDomain(String d) {
        return new ToolPolicySpec(pathArgs, networkArgs, risk, d, requiresApproval, classified);
    }

    /**
     * 从配置参数解析策略（{@code pathArgs="path,output"} 等）。没有任何策略键时返回 null
     * （调用方按"未配置覆盖"处理）。仅 {@code requiresApproval=false} 不能单独构成声明。
     */
    public static ToolPolicySpec fromParams(Map<String, String> params) {
        if (params == null || params.isEmpty()) return null;
        String pathArgs = trim(params.get("pathArgs"));
        String networkArgs = trim(params.get("networkArgs"));
        String risk = trim(params.get("risk"));
        String domain = trim(params.get("domain"));
        String req = trim(params.get("requiresApproval"));
        // 必须至少声明 pathArgs/networkArgs/risk/domain 之一才构成"已声明策略"；
        // 仅 requiresApproval 不能把工具标成 classified——否则 enforce 下会跳过
        // "未声明 + 敏感参数默认审批"门禁（与自身注释相反，2026-12-29 审计）
        if (pathArgs == null && networkArgs == null && risk == null && domain == null)
            return null;
        List<String> paths = splitList(pathArgs);
        List<String> nets = splitList(networkArgs);
        return new ToolPolicySpec(paths, nets, risk == null ? "" : risk,
                domain == null ? "" : domain, "true".equalsIgnoreCase(req), true);
    }

    /**
     * 用配置参数覆盖默认声明：配置里出现的字段才覆盖（含 {@code pathArgs=""} 显式清空），
     * 其余保持默认。
     */
    public ToolPolicySpec overrideWithParams(Map<String, String> params) {
        if (params == null || params.isEmpty()) return this;
        String pathStr = params.get("pathArgs");
        String netStr = params.get("networkArgs");
        String riskStr = trim(params.get("risk"));
        String domainStr = trim(params.get("domain"));
        String reqStr = trim(params.get("requiresApproval"));
        if (pathStr == null && netStr == null && riskStr == null && domainStr == null && reqStr == null)
            return this;
        List<String> paths = pathStr != null ? splitList(pathStr) : pathArgs;
        List<String> nets = netStr != null ? splitList(netStr) : networkArgs;
        String risk2 = riskStr != null ? riskStr : risk;
        String domain2 = domainStr != null ? domainStr : domain;
        boolean req2 = reqStr != null ? "true".equalsIgnoreCase(reqStr) : requiresApproval;
        // H-53：仅 requiresApproval 出现不构成"已声明策略"（与 fromParams 同口径）——
        // 旧实现无条件 classified=true，会跳过 enforce 的「未声明 + 敏感参数默认审批」门禁。
        boolean declaredByParams = pathStr != null || netStr != null
                || riskStr != null || domainStr != null;
        boolean classified2 = classified || declaredByParams;
        return new ToolPolicySpec(paths, nets, risk2, domain2, req2, classified2);
    }

    /** 参数键列表解析：逗号/分号分隔，去空白与空项，去重保序 */
    public static List<String> splitList(String raw) {
        if (raw == null || raw.trim().isEmpty()) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (String p : raw.split("[,;]")) {
            String s = p.trim();
            if (!s.isEmpty() && !out.contains(s)) out.add(s);
        }
        return out;
    }

    private static String trim(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    @Override
    public String toString() {
        return "ToolPolicySpec{classified=" + classified + ", risk=" + risk
                + ", pathArgs=" + pathArgs + ", networkArgs=" + networkArgs + "}";
    }
}
