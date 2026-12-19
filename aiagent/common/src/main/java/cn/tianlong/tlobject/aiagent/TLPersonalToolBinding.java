package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;

import java.io.Serializable;
import java.util.Map;

/**
 * 单条工具绑定：把 LLM 可见的 function name 映射到内部执行目标与身份。
 *
 * <p>作用域：{@link #SCOPE_BASE}（内建）、{@link #SCOPE_PUBLIC}（管理员公共工具）、
 * {@link #SCOPE_PERSONAL}（用户个人工具）。公共工具指向现有共享模块；个人工具指向
 * 非工厂适配器对象。审批/授权/复核使用内部身份（scope + kind + assetId + version），
 * 不依赖可能被改名的 LLM 函数名。</p>
 */
public class TLPersonalToolBinding implements Serializable {
    private static final long serialVersionUID = 1L;

    public static final String SCOPE_BASE = "base";
    public static final String SCOPE_PUBLIC = "public";
    public static final String SCOPE_PERSONAL = "personal";

    public static final String KIND_BUILTIN = "builtin";
    public static final String KIND_SKILL = "skill";
    public static final String KIND_AGENT = "agent";
    public static final String KIND_MCP = "mcp";
    public static final String KIND_MSGTOOL = "msgTool";

    /** LLM 可见的函数名（同一用户生效集内唯一） */
    public final String name;
    /** 人读显示名（个人资产 name/工具名）；未设置时默认等于 name */
    public String displayName;
    public final String description;
    /** 执行类型：skill / agent / mcp / msgTool / builtin（与 TLToolManager FunctionEntry.type 对齐） */
    public final String type;
    /** 执行动作：skillExecute / callTool / chat / personalAgentExecute / _msgId_:... 等 */
    public final String action;
    /** 目标模块或适配器对象（builtin 为 null） */
    public final TLBaseModule module;
    /** MCP 原生工具名（非 MCP 为 null） */
    public final String nativeName;
    public final long timeoutMs;
    /** base / public / personal */
    public final String scope;
    /** builtin / skill / agent / mcp / msgTool */
    public final String kind;
    /** 稳定资产 ID（公共：public:<type>:<owner>:<name>；个人：pa_<id>） */
    public final String assetId;
    /** 个人资产版本号（公共/内建为 0） */
    public final long assetVersion;
    /** 审批/授权内部身份（公共工具沿用函数名；个人工具 personal:<kind>:<assetId>） */
    public final String approvalIdentity;
    public final boolean enabled;
    /** 参数 schema（可选，个人 Skill 校验使用） */
    public final Map<String, Object> paramSchema;

    public TLPersonalToolBinding(String name, String description, String type, String action,
                                 TLBaseModule module, String nativeName, long timeoutMs,
                                 String scope, String kind, String assetId, long assetVersion,
                                 String approvalIdentity, boolean enabled,
                                 Map<String, Object> paramSchema) {
        this.name = name;
        this.displayName = name;
        this.description = description;
        this.type = type;
        this.action = action;
        this.module = module;
        this.nativeName = nativeName;
        this.timeoutMs = timeoutMs;
        this.scope = scope;
        this.kind = kind;
        this.assetId = assetId;
        this.assetVersion = assetVersion;
        this.approvalIdentity = approvalIdentity != null ? approvalIdentity : name;
        this.enabled = enabled;
        this.paramSchema = paramSchema;
    }

    public boolean isPersonal() {
        return SCOPE_PERSONAL.equals(scope);
    }

    public boolean isPublic() {
        return SCOPE_PUBLIC.equals(scope);
    }

    public static String personalApprovalIdentity(String kind, String assetId) {
        return "personal:" + (kind == null ? "" : kind) + ":" + (assetId == null ? "" : assetId);
    }

    public static String publicAssetId(String type, String owner, String functionName) {
        return "public:" + (type == null ? "" : type) + ":"
                + (owner == null ? "" : owner) + ":" + (functionName == null ? "" : functionName);
    }

    @Override
    public String toString() {
        return "TLPersonalToolBinding{name=" + name + ", type=" + type + ", scope=" + scope
                + ", assetId=" + assetId + ", version=" + assetVersion + "}";
    }
}
