package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.aiagent.mcp.SseMcpTransport;
import cn.tianlong.tlobject.aiagent.mcp.TLMcpAgent;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.db.TLDatabase;
import cn.tianlong.tlobject.db.dbdata.BeanTable;
import cn.tianlong.tlobject.modules.LogLevel;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.lang.reflect.Type;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 用户个性化工具集服务：公共工具偏好、个人 Agent/Skill/MCP 资产、开关解析、
 * 每轮工具集编译、调用前复核、个人 MCP 私有实例生命周期与用户数据清理。
 *
 * <p>不在框架工厂注册个人工具；个人工具由非工厂适配器对象承载，执行仍经 TLToolExecutor。
 * 数据库表：ai_user_assets（资产元数据）/ ai_user_tool_prefs（公共工具开关）/
 * ai_settings（功能开关运行时覆盖，key=userPersonalization）。</p>
 */
public class TLUserToolService extends TLBaseModule
        implements TLAiAgentParamString, IUserDataPurgeable {

    public static final String SETTING_USER_PERSONALIZATION = "userPersonalization";
    public static final String KIND_SKILL = "skill";
    public static final String KIND_MCP = "mcp";
    public static final String KIND_AGENT = "agent";
    private static final String STATUS_ACTIVE = "active";
    private static final String STATUS_PENDING = "pending";

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Type LIST_MAP_TYPE = new TypeToken<List<Map<String, Object>>>() {}.getType();

    // ======================== 配置 ========================
    private String controlCenterName;
    private String dataRoot = "./data";
    private Set<String> mandatoryTools = new HashSet<>();
    private Set<String> defaultDisabledTools = new HashSet<>();
    private Set<String> hiddenTools = new HashSet<>();
    private boolean allowPersonalSkill = true;
    private boolean allowPersonalMcp = true;
    private boolean allowPersonalAgent = true;
    private boolean skillUploadRequiresReview = false;
    private int maxPersonalToolsPerUser = 50;
    private int maxMcpConnectionsPerUser = 3;
    private int maxMcpConnectionsTotal = 20;
    private long mcpIdleTtlMs = 10 * 60 * 1000L;
    private int maxPersonalSkillZipBytes = 5 * 1024 * 1024;
    private int maxPersonalSkillFiles = 100;
    private long maxPersonalSkillFileBytes = 1024 * 1024;
    private boolean allowPrivateMcpHosts = false;
    private final Map<String, McpTemplate> mcpTemplates = new LinkedHashMap<>();

    // ======================== 存储 ========================
    private BeanTable assetsBean;
    private BeanTable prefsBean;
    private BeanTable settingsBean;
    private boolean storageInitTried = false;

    // ======================== 个人 MCP 实例缓存 ========================
    private final Map<String, McpHolder> mcpHolders = new ConcurrentHashMap<>();
    private final Object mcpLock = new Object();

    private static final class McpHolder {
        final String userId;
        final String assetId;
        final long version;
        final TLPersonalMcpAdapter adapter;
        volatile long lastUsedAt;
        McpHolder(String userId, String assetId, long version, TLPersonalMcpAdapter adapter) {
            this.userId = userId;
            this.assetId = assetId;
            this.version = version;
            this.adapter = adapter;
            this.lastUsedAt = System.currentTimeMillis();
        }
    }

    public static class McpTemplate {
        public String id;
        public String name;
        public String description = "";
        public String transport = "stdio";
        public String command;
        public List<String> args = new ArrayList<>();
        public boolean allowUserArgs = false;
        public Set<String> allowedEnv = new LinkedHashSet<>();
        public Map<String, String> env = new LinkedHashMap<>();
        public boolean userWorkspaceScoped = false;
        public String pathRoot = "";
    }

    public TLUserToolService() { super(); }
    public TLUserToolService(String name) { super(name); }
    public TLUserToolService(String name, TLObjectFactory factory) { super(name, factory); }

    /** 测试/部署可覆盖数据根（默认 ./data 按 CWD 解析）。 */
    public void setDataRoot(String dataRoot) {
        if (dataRoot != null && !dataRoot.trim().isEmpty()) this.dataRoot = dataRoot.trim();
    }

    /** 测试可注入模板/策略参数（生产由 setModuleParams 解析 XML params）。 */
    public void setPolicyForTest(Map<String, String> policy) {
        if (policy == null) return;
        parsePolicy(policy);
    }

    @Override
    protected void setModuleParams() {
        super.setModuleParams();
        parsePolicy(params);
    }

    @SuppressWarnings("unchecked")
    private void parsePolicy(Map<String, String> p) {
        if (p == null) return;
        controlCenterName = firstNonEmpty(p.get(CONTROLCENTER_NAME), controlCenterName);
        dataRoot = firstNonEmpty(p.get("dataRoot"), dataRoot);
        mandatoryTools = splitSet(p.get("mandatoryTools"));
        defaultDisabledTools = splitSet(p.get("defaultDisabledTools"));
        hiddenTools = splitSet(p.get("hiddenTools"));
        if (p.get("allowPersonalSkill") != null)
            allowPersonalSkill = parseBool(p.get("allowPersonalSkill"), true);
        if (p.get("allowPersonalMcp") != null)
            allowPersonalMcp = parseBool(p.get("allowPersonalMcp"), true);
        if (p.get("allowPersonalAgent") != null)
            allowPersonalAgent = parseBool(p.get("allowPersonalAgent"), true);
        if (p.get("skillUploadRequiresReview") != null)
            skillUploadRequiresReview = parseBool(p.get("skillUploadRequiresReview"), false);
        maxPersonalToolsPerUser = intParam(p, "maxPersonalToolsPerUser", maxPersonalToolsPerUser);
        maxMcpConnectionsPerUser = intParam(p, "maxMcpConnectionsPerUser", maxMcpConnectionsPerUser);
        maxMcpConnectionsTotal = intParam(p, "maxMcpConnectionsTotal", maxMcpConnectionsTotal);
        mcpIdleTtlMs = longParam(p, "mcpIdleTtlMs", mcpIdleTtlMs);
        maxPersonalSkillZipBytes = intParam(p, "maxPersonalSkillZipBytes", maxPersonalSkillZipBytes);
        maxPersonalSkillFiles = intParam(p, "maxPersonalSkillFiles", maxPersonalSkillFiles);
        maxPersonalSkillFileBytes = longParam(p, "maxPersonalSkillFileBytes", maxPersonalSkillFileBytes);
        if (p.get("allowPrivateMcpHosts") != null)
            allowPrivateMcpHosts = parseBool(p.get("allowPrivateMcpHosts"), false);
        if (p.get("mcpTemplates") != null) {
            mcpTemplates.clear();
            mcpTemplates.putAll(parseTemplates(p.get("mcpTemplates")));
        }
    }

    private static String firstNonEmpty(String a, String b) {
        return a != null && !a.trim().isEmpty() ? a.trim() : b;
    }

    private static Set<String> splitSet(String raw) {
        Set<String> out = new HashSet<>();
        if (raw == null) return out;
        for (String s : raw.split("[;,\\s]+")) {
            if (!s.trim().isEmpty()) out.add(s.trim());
        }
        return out;
    }

    private static int intParam(Map<String, String> p, String key, int def) {
        if (p == null || p.get(key) == null) return def;
        try { return Integer.parseInt(p.get(key).trim()); } catch (NumberFormatException e) { return def; }
    }

    private static long longParam(Map<String, String> p, String key, long def) {
        if (p == null || p.get(key) == null) return def;
        try { return Long.parseLong(p.get(key).trim()); } catch (NumberFormatException e) { return def; }
    }

    private static boolean parseBool(Object v, boolean def) {
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof Number) return ((Number) v).intValue() != 0;
        if (v == null) return def;
        String s = String.valueOf(v).trim();
        if ("true".equalsIgnoreCase(s) || "1".equals(s)) return true;
        if ("false".equalsIgnoreCase(s) || "0".equals(s)) return false;
        return def;
    }

    // ======================== 生命周期 ========================

    @Override
    protected TLBaseModule init() {
        return this;
    }

    @Override
    public void runStartMsg() {
        super.runStartMsg();
        if (controlCenterName != null && !controlCenterName.isEmpty()) {
            TLMsg m = createMsg().setAction(REGISTRY_REGISTER)
                    .setParam(REGISTRY_P_KEY, getFamilyName())
                    .setParam(MODULENAME, name)
                    .setParam(INSTANCE, this);
            m.setSystemParam(IGNOREMODULEISNULL, true);
            putMsg(controlCenterName, m);
        }
    }

    // ======================== 存储（DB 默认实现；测试可覆盖） ========================

    private synchronized void ensureStorage() {
        if (storageInitTried) return;
        storageInitTried = true;
        try {
            assetsBean = TLDatabase.getBeanTable("aiUserAssets", "asset_id", this);
            if (assetsBean != null && assetsBean.getTable() == null) assetsBean = null;
        } catch (Exception e) {
            assetsBean = null;
            putLog("个人工具资产表不可用: " + e, LogLevel.WARN);
        }
        try {
            prefsBean = TLDatabase.getBeanTable("aiUserToolPrefs", "pref_key", this);
            if (prefsBean != null && prefsBean.getTable() == null) prefsBean = null;
        } catch (Exception e) {
            prefsBean = null;
            putLog("公共工具偏好表不可用: " + e, LogLevel.WARN);
        }
        try {
            settingsBean = TLDatabase.getBeanTable("aiSettings", "setting_key", this);
            if (settingsBean != null && settingsBean.getTable() == null) settingsBean = null;
        } catch (Exception e) {
            settingsBean = null;
            putLog("aiSettings 表不可用: " + e, LogLevel.WARN);
        }
    }

    protected List<TLPersonalAsset> storageLoadAssets(String userId) {
        ensureStorage();
        List<TLPersonalAsset> out = new ArrayList<>();
        if (assetsBean == null) return out;
        try {
            List<Map<String, Object>> rows = assetsBean.getAll("user_id", userId);
            if (rows != null) {
                for (Map<String, Object> row : rows) {
                    TLPersonalAsset a = TLPersonalAsset.fromRow(decryptSecretRow(row));
                    if (a != null) out.add(a);
                }
            }
        } catch (Exception e) {
            putLog("读取个人工具失败: " + e, LogLevel.WARN);
        }
        out.sort(Comparator.comparingLong(a -> a.createdAt));
        return out;
    }

    protected TLPersonalAsset storageGetAsset(String assetId) {
        ensureStorage();
        if (assetsBean == null || assetId == null) return null;
        try {
            Map<String, Object> row = assetsBean.get(assetId);
            return TLPersonalAsset.fromRow(decryptSecretRow(row));
        } catch (Exception e) {
            putLog("读取个人工具失败: " + e, LogLevel.WARN);
            return null;
        }
    }

    protected boolean storageSaveAsset(TLPersonalAsset asset) {
        ensureStorage();
        if (assetsBean == null || asset == null) return false;
        try {
            LinkedHashMap<String, Object> row = asset.toRow();
            Object sec = row.get("secret");
            if (sec != null && !String.valueOf(sec).isEmpty()) {
                row.put("secret", TLPersonalSecretCrypto.encrypt(String.valueOf(sec), secretKeyFile()));
            }
            return assetsBean.replace(row) > 0;
        } catch (Exception e) {
            putLog("保存个人工具失败: " + e, LogLevel.WARN);
            return false;
        }
    }

    private Path secretKeyFile() {
        return Paths.get(dataRoot).toAbsolutePath().normalize().resolve(".personal_secret.key");
    }

    private Map<String, Object> decryptSecretRow(Map<String, Object> row) {
        if (row == null) return null;
        String secretKey = null;
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey() != null && "secret".equalsIgnoreCase(e.getKey())) {
                secretKey = e.getKey();
                break;
            }
        }
        if (secretKey == null) return row;
        Object raw = row.get(secretKey);
        if (!(raw instanceof String) || !String.valueOf(raw).startsWith("enc:v1:")) return row;
        Map<String, Object> copy = new LinkedHashMap<>(row);
        copy.put(secretKey, TLPersonalSecretCrypto.decrypt(String.valueOf(raw), secretKeyFile()));
        return copy;
    }

    protected boolean storageDeleteAsset(String assetId) {
        ensureStorage();
        if (assetsBean == null || assetId == null) return false;
        try {
            // 必须检查删除行数：旧实现忽略 remove 返回值，永远报成功
            int removed = assetsBean.remove(assetId);
            if (removed <= 0) {
                putLog("删除个人工具未命中记录: " + assetId, LogLevel.WARN);
                return false;
            }
            return true;
        } catch (Exception e) {
            putLog("删除个人工具失败: " + e, LogLevel.WARN);
            return false;
        }
    }

    protected List<Map<String, Object>> storageLoadPrefs(String userId) {
        ensureStorage();
        if (prefsBean == null) return new ArrayList<>();
        try {
            List<Map<String, Object>> rows = prefsBean.getAll("user_id", userId);
            return rows == null ? new ArrayList<>() : rows;
        } catch (Exception e) {
            putLog("读取公共工具偏好失败: " + e, LogLevel.WARN);
            return new ArrayList<>();
        }
    }

    protected Map<String, Object> storageGetPref(String userId, String assetId) {
        ensureStorage();
        if (prefsBean == null) return null;
        try {
            return prefsBean.get(prefKey(userId, assetId));
        } catch (Exception e) {
            return null;
        }
    }

    protected boolean storageSavePref(String userId, String assetId, boolean enabled) {
        ensureStorage();
        if (prefsBean == null) return false;
        try {
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("pref_key", prefKey(userId, assetId));
            row.put("user_id", userId);
            row.put("asset_id", assetId);
            row.put("enabled", enabled ? 1 : 0);
            row.put("updated_at", System.currentTimeMillis());
            return prefsBean.replace(row) > 0;
        } catch (Exception e) {
            putLog("保存公共工具偏好失败: " + e, LogLevel.WARN);
            return false;
        }
    }

    protected boolean storageDeletePrefs(String userId) {
        ensureStorage();
        if (prefsBean == null) return false;
        try {
            boolean ok = true;
            List<Map<String, Object>> rows = storageLoadPrefs(userId);
            for (Map<String, Object> r : rows) {
                String key = TLPersonalAsset.str(r, "pref_key");
                if (key != null && prefsBean.remove(key) <= 0) ok = false;
            }
            return ok;
        } catch (Exception e) {
            return false;
        }
    }

    protected String storageGetSetting(String key) {
        ensureStorage();
        if (settingsBean == null) return null;
        try {
            Map<String, Object> row = settingsBean.get(key);
            if (row == null) return null;
            return TLPersonalAsset.str(row, "setting_value");
        } catch (Exception e) {
            putLog("读取设置失败: " + e, LogLevel.WARN);
            return null;
        }
    }

    protected boolean storageSaveSetting(String key, String value, String operator) {
        ensureStorage();
        if (settingsBean == null) return false;
        try {
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("setting_key", key);
            row.put("setting_value", value);
            row.put("updated_at", System.currentTimeMillis());
            row.put("updated_by", operator == null ? "" : operator);
            return settingsBean.replace(row) > 0;
        } catch (Exception e) {
            putLog("保存设置失败: " + e, LogLevel.WARN);
            return false;
        }
    }

    protected boolean storageDeleteSetting(String key) {
        ensureStorage();
        if (settingsBean == null) return false;
        try {
            settingsBean.remove(key);
            return true;
        } catch (Exception e) {
            putLog("删除设置失败: " + e, LogLevel.WARN);
            return false;
        }
    }

    private static String prefKey(String userId, String assetId) {
        return userId + "|" + assetId;
    }

    // ======================== 开关解析 ========================

    protected static class SwitchState {
        public boolean enabled;
        public String source;
        public Boolean dbOverride;
        public Boolean configDefault;
    }

    /** 读配置文件里的 userPersonalization 默认值（控制中心 featurePolicy）；未配置返回 null。 */
    protected Boolean readConfigSwitch() {
        if (controlCenterName == null || controlCenterName.isEmpty()) return null;
        try {
            TLMsg req = createMsg().setAction("featurePolicy");
            req.setSystemParam(IGNOREMODULEISNULL, true);
            TLMsg r = putMsg(controlCenterName, req);
            if (r == null) return null;
            if (r.containsParam(IGNOREMODULEISNULL) && !r.parseBoolean(IGNOREMODULEISNULL, true))
                return null;
            if (!r.parseBoolean("configured", false)) return null;
            if (!r.containsParam(SETTING_USER_PERSONALIZATION)) return null;
            Object v = r.getParam(SETTING_USER_PERSONALIZATION);
            if (v instanceof Boolean) return (Boolean) v;
            if (v != null) {
                String s = String.valueOf(v).trim();
                if ("true".equalsIgnoreCase(s)) return Boolean.TRUE;
                if ("false".equalsIgnoreCase(s)) return Boolean.FALSE;
            }
        } catch (Exception e) {
            putLog("读取控制中心 userPersonalization 失败: " + e, LogLevel.WARN);
        }
        return null;
    }

    protected Boolean readDbSwitch() {
        String raw = storageGetSetting(SETTING_USER_PERSONALIZATION);
        if (raw == null) return null;
        String s = raw.trim();
        if ("true".equalsIgnoreCase(s) || "1".equals(s)) return Boolean.TRUE;
        if ("false".equalsIgnoreCase(s) || "0".equals(s)) return Boolean.FALSE;
        return null;
    }

    public SwitchState resolveSwitch() {
        SwitchState st = new SwitchState();
        Boolean db = readDbSwitch();
        Boolean cfg = readConfigSwitch();
        st.dbOverride = db;
        st.configDefault = cfg;
        if (db != null) { st.enabled = db; st.source = "db"; }
        else if (cfg != null) { st.enabled = cfg; st.source = "config"; }
        else { st.enabled = false; st.source = "default"; }
        return st;
    }

    public boolean isEnabled() {
        return resolveSwitch().enabled;
    }

    // ======================== 消息入口 ========================

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        if (msg == null || msg.getAction() == null) return null;
        try {
            switch (msg.getAction()) {
                case "personalizationPolicy": return handlePolicy();
                case "setFeatureEnabled": return handleSetFeatureEnabled(msg);
                case "revalidateTool": return handleRevalidate(msg);
                case "listAssets": return handleListAssets(msg);
                case "saveAgent": return handleSaveAgent(msg);
                case "saveMcp": return handleSaveMcp(msg);
                case "saveSkillZip": return handleSaveSkillZip(msg);
                case "deleteAsset": return handleDeleteAsset(msg);
                case "setPublicToolEnabled": return handleSetPublicPref(msg);
                case "decoratePublicCatalog": return handleDecorateCatalog(msg);
                case "reviewAsset": return handleReviewAsset(msg);
                default: return null;
            }
        } catch (Throwable t) {
            putLog("userToolService action=" + msg.getAction() + " error: " + t, LogLevel.ERROR);
            return fail("服务内部错误: " + (t.getMessage() != null
                    ? t.getMessage() : t.getClass().getSimpleName()));
        }
    }

    private TLMsg ok() {
        return createMsg().setParam(RESULT, true);
    }

    private TLMsg fail(String error) {
        return createMsg().setParam(RESULT, false).setParam("error", error);
    }

    private TLMsg requireEnabled() {
        SwitchState st = resolveSwitch();
        if (!st.enabled) return fail("用户个性化未启用");
        return null;
    }

    // ======================== 开关 / 策略 ========================

    private TLMsg handlePolicy() {
        SwitchState st = resolveSwitch();
        TLMsg m = createMsg().setParam(RESULT, true)
                .setParam("enabled", st.enabled)
                .setParam("source", st.source)
                .setParam("allowPersonalSkill", allowPersonalSkill && st.enabled)
                .setParam("allowPersonalMcp", allowPersonalMcp && st.enabled)
                .setParam("allowPersonalAgent", allowPersonalAgent && st.enabled)
                .setParam("skillUploadRequiresReview", skillUploadRequiresReview)
                .setParam("maxPersonalToolsPerUser", maxPersonalToolsPerUser)
                .setParam("maxMcpConnectionsPerUser", maxMcpConnectionsPerUser)
                .setParam("maxMcpConnectionsTotal", maxMcpConnectionsTotal);
        if (st.configDefault != null) m.setParam("configDefault", st.configDefault);
        if (st.dbOverride != null) m.setParam("dbOverride", st.dbOverride);
        return m;
    }

    private TLMsg handleSetFeatureEnabled(TLMsg msg) {
        String operator = msg.getStringParam("operatorId", "");
        boolean reset = msg.parseBoolean("reset", false);
        String value = null;
        if (!reset) {
            if (!msg.containsParam("enabled")) return fail("缺少参数 enabled（或 reset=true）");
            Object raw = msg.getParam("enabled");
            if (!(raw instanceof Boolean)) {
                String s = String.valueOf(raw).trim();
                if ("true".equalsIgnoreCase(s) || "1".equals(s)) raw = Boolean.TRUE;
                else if ("false".equalsIgnoreCase(s) || "0".equals(s)) raw = Boolean.FALSE;
                else return fail("enabled 必须为 true/false");
            }
            value = String.valueOf(raw);
        }
        boolean ok;
        if (reset) ok = storageDeleteSetting(SETTING_USER_PERSONALIZATION);
        else ok = storageSaveSetting(SETTING_USER_PERSONALIZATION, value, operator);
        if (!ok) return fail("设置存储不可用（aiSettings 表未声明或数据库不可用）");
        putLog("userPersonalization " + (reset ? "reset(config default)" : "set to " + value)
                + " operator=" + operator, LogLevel.INFO, "personalization");
        TLMsg r = handlePolicy();
        r.setParam(RESULT, true);
        return r;
    }

    // ======================== 公共工具偏好 / 目录装饰 ========================

    public Map<String, Boolean> loadPrefMap(String userId) {
        Map<String, Boolean> out = new HashMap<>();
        for (Map<String, Object> row : storageLoadPrefs(userId)) {
            String assetId = TLPersonalAsset.str(row, "asset_id");
            if (assetId == null) continue;
            Object en = row.containsKey("enabled") ? row.get("enabled") : null;
            out.put(assetId, parseBool(en, true));
        }
        return out;
    }

    public boolean publicToolEffectiveEnabled(String functionName, String assetId,
                                               Map<String, Boolean> prefs) {
        if (hiddenTools.contains(functionName)) return false;
        if (mandatoryTools.contains(functionName)) return true;
        Boolean pref = prefs.get(assetId);
        if (pref != null) return pref;
        return !defaultDisabledTools.contains(functionName);
    }

    private TLMsg handleSetPublicPref(TLMsg msg) {
        TLMsg err = requireEnabled();
        if (err != null) return err;
        String userId = msg.getStringParam("userId", "");
        String assetId = msg.getStringParam("assetId", "");
        if (userId.isEmpty() || assetId.isEmpty()) return fail("缺少参数 userId/assetId");
        if (!assetId.startsWith("public:")) return fail("只能开关公共工具");
        if (!msg.containsParam("enabled")) return fail("缺少参数 enabled");
        boolean enabled = parseBool(msg.getParam("enabled"), true);
        if (!storageSavePref(userId, assetId, enabled))
            return fail("保存失败（偏好表不可用）");
        return ok().setParam("assetId", assetId).setParam("enabled", enabled);
    }

    @SuppressWarnings("unchecked")
    private TLMsg handleDecorateCatalog(TLMsg msg) {
        TLMsg err = requireEnabled();
        if (err != null) return err;
        String userId = msg.getStringParam("userId", "");
        Object raw = msg.getParam("catalog");
        if (!(raw instanceof List)) return fail("缺少参数 catalog");
        Map<String, Boolean> prefs = loadPrefMap(userId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : (List<Object>) raw) {
            if (!(o instanceof Map)) continue;
            Map<String, Object> item = new LinkedHashMap<>((Map<String, Object>) o);
            String name = item.get("name") != null ? String.valueOf(item.get("name")) : "";
            String assetId = item.get("assetId") != null ? String.valueOf(item.get("assetId")) : "";
            if (hiddenTools.contains(name)) continue;
            Object flag = item.get("mandatory");
            boolean itemMandatory = Boolean.TRUE.equals(flag) || "true".equalsIgnoreCase(String.valueOf(flag));
            boolean mandatory = mandatoryTools.contains(name) || itemMandatory;
            boolean effective = mandatory || publicToolEffectiveEnabled(name, assetId, prefs);
            Boolean pref = prefs.get(assetId);
            item.put("enabled", effective);
            item.put("mandatory", mandatory);
            item.put("canDisable", !mandatory);
            item.put("defaultEnabled", !defaultDisabledTools.contains(name));
            if (pref != null) item.put("userOverride", pref);
            out.add(item);
        }
        return ok().setParam("tools", out);
    }

    // ======================== 供多用户工具管理器使用的数据/校验辅助 ========================

    public boolean isKindAllowed(String kind) {
        if (KIND_SKILL.equals(kind)) return allowPersonalSkill;
        if (KIND_MCP.equals(kind)) return allowPersonalMcp;
        if (KIND_AGENT.equals(kind)) return allowPersonalAgent;
        return false;
    }

    public List<TLPersonalAsset> loadPersonalAssets(String userId) {
        return storageLoadAssets(userId);
    }

    public Path personalSkillDir(String userId, String functionName) {
        return userSkillDir(userId, functionName);
    }

    public TLPersonalMcpAdapter obtainMcpAdapter(String userId, TLPersonalAsset asset) {
        return getOrCreateMcpAdapter(userId, asset);
    }

    /** 个人工具调用前复核：开关、资产启用状态、版本、类型开关。返回错误文案或 null。 */
    public String validatePersonalAsset(String userId, String assetId, long version, String kind) {
        if (!resolveSwitch().enabled) return "用户个性化未启用（工具不可用）";
        if (assetId == null || assetId.isEmpty()) return "工具已不可用（缺少身份）";
        TLPersonalAsset asset = storageGetAsset(assetId);
        if (asset == null || !asset.userId.equals(userId) || !asset.isActive()
                || (kind != null && !kind.isEmpty() && !kind.equals(asset.kind)))
            return "工具已不可用（可能已被删除或停用）";
        if (version >= 0L && asset.version != version)
            return "工具配置已更新，请下一轮重试";
        if (!isKindAllowed(asset.kind)) {
            if (KIND_SKILL.equals(asset.kind)) return "个人 Skill 功能已关闭";
            if (KIND_MCP.equals(asset.kind)) return "个人 MCP 功能已关闭";
            if (KIND_AGENT.equals(asset.kind)) return "个人 Agent 功能已关闭";
            return "个人工具功能已关闭";
        }
        return null;
    }

    // ======================== 调用前复核 ========================

    private TLMsg handleRevalidate(TLMsg msg) {
        String err = validatePersonalAsset(msg.getStringParam("userId", ""),
                msg.getStringParam("assetId", ""), msg.getLongParam("assetVersion", -1L),
                msg.getStringParam("kind", ""));
        return err == null ? ok() : fail(err);
    }

    // ======================== 个人资产 CRUD ========================

    private TLMsg handleListAssets(TLMsg msg) {
        TLMsg err = requireEnabled();
        if (err != null) return err;
        String userId = msg.getStringParam("userId", "");
        if (userId.isEmpty()) return fail("缺少 userId");
        List<Map<String, Object>> out = new ArrayList<>();
        for (TLPersonalAsset a : storageLoadAssets(userId)) {
            out.add(a.toPublicMap());
        }
        return ok().setParam("assets", out);
    }

    private Set<String> parseStringSet(Object raw) {
        Set<String> out = new LinkedHashSet<>();
        if (raw instanceof List) {
            for (Object o : (List<?>) raw) {
                if (o != null && !String.valueOf(o).trim().isEmpty())
                    out.add(String.valueOf(o).trim());
            }
        } else if (raw instanceof String) {
            for (String s : String.valueOf(raw).split("[;,]+")) {
                if (!s.trim().isEmpty()) out.add(s.trim());
            }
        }
        return out;
    }

    private String uniqueFunctionNameError(String userId, String functionName, String kind,
                                           String exceptAssetId, Set<String> publicNames) {
        if (publicNames != null && publicNames.contains(functionName))
            return "函数名与公共/内建工具冲突: " + functionName;
        for (TLPersonalAsset a : storageLoadAssets(userId)) {
            if (exceptAssetId != null && exceptAssetId.equals(a.assetId)) continue;
            if (functionName.equals(a.functionName))
                return "函数名已存在于你的个人工具: " + functionName;
        }
        if (TLPersonalToolBinding.KIND_BUILTIN.equals(kind)) return "保留函数名";
        return null;
    }

    private String validateUserFunctionName(String functionName) {
        String e = TLToolManager.validateFunctionName(functionName);
        if (e != null) return e;
        String up = functionName.toUpperCase(Locale.ROOT);
        if (up.matches("CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9]"))
            return "函数名不能使用 Windows 保留名: " + functionName;
        return null;
    }

    private TLMsg handleSaveAgent(TLMsg msg) {
        TLMsg err = requireEnabled();
        if (err != null) return err;
        if (!allowPersonalAgent) return fail("个人 Agent 功能已关闭");
        String userId = msg.getStringParam("userId", "");
        if (userId.isEmpty()) return fail("缺少 userId");
        String name = msg.getStringParam("name", "").trim();
        String functionName = msg.getStringParam("functionName", "").trim();
        if (functionName.isEmpty() && !name.isEmpty())
            functionName = TLToolManager.defaultFunctionName(name);
        String fnErr = validateUserFunctionName(functionName);
        if (fnErr != null) return fail(fnErr);
        String description = msg.getStringParam("description", "").trim();
        String instruction = msg.getStringParam("instruction", "").trim();
        if (description.isEmpty()) return fail("description 必填（LLM 依据它决定何时调用）");
        if (instruction.isEmpty()) return fail("instruction 必填");
        Set<String> tools = parseStringSet(msg.getParam("tools"));
        Set<String> publicNames = msg.containsParam("publicToolNames")
                ? parseStringSet(msg.getParam("publicToolNames")) : null;
        if (publicNames != null) {
            Set<String> allowed = new LinkedHashSet<>(publicNames);
            for (TLPersonalAsset a : storageLoadAssets(userId)) {
                if (a.isActive() && (KIND_SKILL.equals(a.kind) || KIND_MCP.equals(a.kind)))
                    allowed.add(a.functionName);
            }
            for (String t : tools) {
                if (!allowed.contains(t))
                    return fail("个人 Agent 引用了不可用的工具: " + t);
            }
        }
        String assetId = msg.getStringParam("assetId", "").trim();
        TLPersonalAsset existing = null;
        if (!assetId.isEmpty()) {
            existing = storageGetAsset(assetId);
            if (existing == null || !existing.userId.equals(userId) || !KIND_AGENT.equals(existing.kind))
                return fail("要编辑的个人 Agent 不存在或无权操作");
        }
        String conflict = uniqueFunctionNameError(userId, functionName, KIND_AGENT,
                existing == null ? null : existing.assetId, publicNames);
        if (conflict != null) return fail(conflict);
        if (existing == null && countActiveAssets(userId) >= maxPersonalToolsPerUser)
            return fail("个人工具数量已达上限（" + maxPersonalToolsPerUser + "）");
        long now = System.currentTimeMillis();
        TLPersonalAsset asset = existing != null ? existing.copy() : new TLPersonalAsset();
        if (existing == null) {
            asset.assetId = newAssetId();
            asset.userId = userId;
            asset.kind = KIND_AGENT;
            asset.createdAt = now;
            asset.version = 1;
        } else {
            asset.version = existing.version + 1;
        }
        asset.name = name.isEmpty() ? functionName : name;
        asset.functionName = functionName;
        asset.description = description;
        LinkedHashMap<String, Object> def = new LinkedHashMap<>();
        def.put("instruction", instruction);
        def.put("tools", new ArrayList<>(tools));
        asset.definition = def;
        asset.secret = new LinkedHashMap<>();
        asset.status = STATUS_ACTIVE;
        asset.updatedAt = now;
        if (!storageSaveAsset(asset)) return fail("保存失败（资产表不可用）");
        return ok().setParam("asset", asset.toPublicMap());
    }

    private int countActiveAssets(String userId) {
        int n = 0;
        for (TLPersonalAsset a : storageLoadAssets(userId)) {
            if (a != null && a.isActive()) n++;
        }
        return n;
    }

    private static String newAssetId() {
        return "pa_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private TLMsg handleSaveMcp(TLMsg msg) {
        TLMsg err = requireEnabled();
        if (err != null) return err;
        if (!allowPersonalMcp) return fail("个人 MCP 功能已关闭");
        String userId = msg.getStringParam("userId", "");
        if (userId.isEmpty()) return fail("缺少 userId");
        String name = msg.getStringParam("name", "").trim();
        String functionName = msg.getStringParam("functionName", "").trim();
        if (functionName.isEmpty() && !name.isEmpty())
            functionName = TLToolManager.defaultFunctionName(name);
        String fnErr = validateUserFunctionName(functionName);
        if (fnErr != null) return fail(fnErr);
        String description = msg.getStringParam("description", "").trim();
        if (description.isEmpty()) description = functionName;
        String transportRaw = msg.getStringParam("transport", "stdio").trim().toLowerCase(Locale.ROOT);
        String transport = (transportRaw.contains("sse") || transportRaw.contains("http"))
                ? "sse" : "stdio";
        LinkedHashMap<String, Object> def = new LinkedHashMap<>();
        LinkedHashMap<String, Object> secret = new LinkedHashMap<>();
        def.put("transport", transport);
        if ("stdio".equals(transport)) {
            String templateId = msg.getStringParam("templateId", "").trim();
            if (templateId.isEmpty()) return fail("stdio 个人 MCP 必须选择管理员预审模板 (templateId)");
            McpTemplate t = mcpTemplates.get(templateId);
            if (t == null) return fail("模板不存在或未授权: " + templateId);
            if (!"stdio".equalsIgnoreCase(t.transport))
                return fail("模板不是 stdio 类型: " + templateId);
            if (t.command == null || t.command.trim().isEmpty())
                return fail("模板缺少启动命令: " + templateId);
            String extraArgs = msg.getStringParam("args", "").trim();
            if (!extraArgs.isEmpty() && !t.allowUserArgs)
                return fail("该模板不允许用户附加参数");
            LinkedHashMap<String, String> userEnv = new LinkedHashMap<>();
            Object envRaw = msg.getParam("env");
            if (envRaw instanceof Map) {
                for (Map.Entry<?, ?> e : ((Map<?, ?>) envRaw).entrySet()) {
                    if (e.getKey() == null) continue;
                    String k = String.valueOf(e.getKey()).trim();
                    if (k.isEmpty()) continue;
                    if (!k.matches("[A-Za-z_][A-Za-z0-9_]*"))
                        return fail("环境变量名不合法: " + k);
                    if (!t.allowedEnv.isEmpty() && !t.allowedEnv.contains(k))
                        return fail("该模板不允许设置环境变量: " + k);
                    userEnv.put(k, e.getValue() == null ? "" : String.valueOf(e.getValue()));
                }
            } else if (envRaw instanceof String && !((String) envRaw).trim().isEmpty()) {
                String s = ((String) envRaw).trim();
                if (s.startsWith("{")) {
                    Map<String, Object> m = TLPersonalAsset.parseMap(s);
                    for (Map.Entry<String, Object> e : m.entrySet()) {
                        String k = e.getKey() == null ? "" : e.getKey().trim();
                        if (k.isEmpty()) continue;
                        if (!k.matches("[A-Za-z_][A-Za-z0-9_]*"))
                            return fail("环境变量名不合法: " + k);
                        if (!t.allowedEnv.isEmpty() && !t.allowedEnv.contains(k))
                            return fail("该模板不允许设置环境变量: " + k);
                        userEnv.put(k, e.getValue() == null ? "" : String.valueOf(e.getValue()));
                    }
                }
            }
            def.put("templateId", templateId);
            if (!extraArgs.isEmpty()) def.put("args", extraArgs);
            if (!userEnv.isEmpty()) {
                secret.put("env", userEnv);
                def.put("envKeys", new ArrayList<>(userEnv.keySet()));
            }
        } else {
            String url = msg.getStringParam("url", "").trim();
            String urlErr = validateRemoteUrl(url);
            if (urlErr != null) return fail(urlErr);
            def.put("url", url);
        }
        String assetId = msg.getStringParam("assetId", "").trim();
        TLPersonalAsset existing = null;
        if (!assetId.isEmpty()) {
            existing = storageGetAsset(assetId);
            if (existing == null || !existing.userId.equals(userId) || !KIND_MCP.equals(existing.kind))
                return fail("要编辑的个人 MCP 不存在或无权操作");
        }
        Set<String> publicNames = msg.containsParam("publicToolNames")
                ? parseStringSet(msg.getParam("publicToolNames")) : null;
        String conflict = uniqueFunctionNameError(userId, functionName, KIND_MCP,
                existing == null ? null : existing.assetId, publicNames);
        if (conflict != null) return fail(conflict);
        if (existing == null && countActiveAssets(userId) >= maxPersonalToolsPerUser)
            return fail("个人工具数量已达上限（" + maxPersonalToolsPerUser + "）");
        long now = System.currentTimeMillis();
        TLPersonalAsset asset = existing != null ? existing.copy() : new TLPersonalAsset();
        if (existing == null) {
            asset.assetId = newAssetId();
            asset.userId = userId;
            asset.kind = KIND_MCP;
            asset.createdAt = now;
            asset.version = 1;
        } else {
            asset.version = existing.version + 1;
            closeMcpHolders(userId, existing.assetId);
        }
        asset.name = name.isEmpty() ? functionName : name;
        asset.functionName = functionName;
        asset.description = description;
        asset.definition = def;
        asset.secret = secret;
        asset.status = STATUS_ACTIVE;
        asset.updatedAt = now;
        if (!storageSaveAsset(asset)) return fail("保存失败（资产表不可用）");
        return ok().setParam("asset", asset.toPublicMap());
    }

    /** SSRF 基础校验：仅 http/https、禁止云元数据、默认禁止本机/私网/链路本地地址。 */
    private String validateRemoteUrl(String url) {
        if (url == null || url.trim().isEmpty()) return "远程 MCP 需要 url";
        try {
            // 统一走 TLSsrfPolicy（字面 IP/数字混淆/非 http(s)/云元数据）；字面 IP 与 DNS 结果
            // 都按 allowPrivateMcpHosts 做宽松/严格判定（与 checkUrlLiteral/checkUrlResolved 同口径）
            String litErr = cn.tianlong.tlobject.aiagent.policy.TLSsrfPolicy.checkUrlLiteral(url);
            if (litErr != null) return litErr;
            URI u = new URI(url.trim());
            String host = u.getHost();
            if (host == null || host.trim().isEmpty()) return "URL 缺少主机名";
            if (u.getUserInfo() != null) return "URL 不允许携带凭据信息";
            String h = host.toLowerCase(Locale.ROOT);
            if ((h.equals("localhost") || h.endsWith(".localhost")) && !allowPrivateMcpHosts)
                return "默认禁止访问本机/私网地址: " + host + "（管理员可用 allowPrivateMcpHosts 开启）";
            String resolvedErr = cn.tianlong.tlobject.aiagent.policy.TLSsrfPolicy
                    .checkUrlResolved(url, allowPrivateMcpHosts);
            if (resolvedErr != null) {
                if (!allowPrivateMcpHosts)
                    return "默认禁止访问本机/私网地址: " + resolvedErr
                            + "（管理员可用 allowPrivateMcpHosts 开启）";
                return resolvedErr;
            }
        } catch (Exception e) {
            return "URL 不合法: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    protected TLMsg handleSaveSkillZip(TLMsg msg) {
        TLMsg err = requireEnabled();
        if (err != null) return err;
        if (!allowPersonalSkill) return fail("个人 Skill 功能已关闭");
        String userId = msg.getStringParam("userId", "");
        if (userId.isEmpty()) return fail("缺少 userId");
        byte[] zipBytes = null;
        Object rawBytes = msg.getParam("zipBytes");
        if (rawBytes instanceof byte[]) zipBytes = (byte[]) rawBytes;
        if (zipBytes == null) {
            String b64 = msg.getStringParam("zipBase64", "");
            if (b64 == null || b64.trim().isEmpty()) return fail("缺少 zip 文件内容");
            try {
                zipBytes = Base64.getDecoder().decode(b64.trim());
            } catch (IllegalArgumentException e) {
                return fail("zip 内容不是合法 base64");
            }
        }
        String assetIdParam = msg.getStringParam("assetId", "").trim();
        TLPersonalAsset existing = null;
        if (!assetIdParam.isEmpty()) {
            existing = storageGetAsset(assetIdParam);
            if (existing == null || !existing.userId.equals(userId) || !KIND_SKILL.equals(existing.kind))
                return fail("要编辑的个人 Skill 不存在或无权操作");
        }
        TLPersonalSkillPackage.Extracted ex;
        Path tempParent = personalRoot(userId).resolve("tmp");
        try {
            ex = TLPersonalSkillPackage.extractAndValidate(zipBytes, tempParent,
                    maxPersonalSkillZipBytes, maxPersonalSkillFiles, maxPersonalSkillFileBytes);
        } catch (IllegalArgumentException e) {
            return fail(e.getMessage());
        } catch (IOException e) {
            return fail("解压失败: " + e.getMessage());
        }
        try {
            String functionName = msg.getStringParam("functionName", "").trim();
            if (functionName.isEmpty() && existing != null) functionName = existing.functionName;
            if (functionName.isEmpty() && ex.detectedName != null)
                functionName = TLToolManager.defaultFunctionName(ex.detectedName);
            if (functionName.isEmpty()) {
                return fail("请提供 functionName（或把 SKILL.md 放在 zip 内的单个目录中）");
            }
            String fnErr = validateUserFunctionName(functionName);
            if (fnErr != null) return fail(fnErr);
            if (existing == null) {
                for (TLPersonalAsset a : storageLoadAssets(userId)) {
                    if (functionName.equals(a.functionName)) {
                        if (KIND_SKILL.equals(a.kind)) { existing = a; break; }
                        return fail("函数名已存在于你的个人工具: " + functionName);
                    }
                }
            } else if (!functionName.equals(existing.functionName)) {
                String conflict = uniqueFunctionNameError(userId, functionName, KIND_SKILL,
                        existing.assetId, msg.containsParam("publicToolNames")
                                ? parseStringSet(msg.getParam("publicToolNames")) : null);
                if (conflict != null) return fail(conflict);
            }
            Set<String> publicNames = msg.containsParam("publicToolNames")
                    ? parseStringSet(msg.getParam("publicToolNames")) : null;
            if (publicNames != null && publicNames.contains(functionName))
                return fail("函数名与公共/内建工具冲突: " + functionName);
            if (existing != null && !functionName.equals(existing.functionName))
                return fail("不支持修改已有 Skill 的函数名，请删除后重新创建");
            if (existing == null && countActiveAssets(userId) >= maxPersonalToolsPerUser)
                return fail("个人工具数量已达上限（" + maxPersonalToolsPerUser + "）");
            String explicitDesc = msg.getStringParam("description", "").trim();
            String description = explicitDesc.isEmpty() ? ex.description : explicitDesc;
            if (description == null || description.trim().isEmpty())
                return fail("缺少技能描述（SKILL.md frontmatter description）");
            Path scripts = ex.skillRoot.resolve("scripts");
            List<Path> usable = TLToolManager.findUsableScripts(scripts);
            if (usable.isEmpty()) {
                // 旧实现直接 usable.get(0) → IndexOutOfBoundsException，被外层 catch 包装成
                // "保存技能失败: Index 0 out of bounds for length 0"（暴露内部细节且不可读）
                return fail("技能不可用：技能包 scripts 目录下没有可执行的脚本文件");
            }
            String interpreter = TLToolManager.interpreterFor(usable.get(0));
            String slug = functionName;
            Path dest = userSkillDir(userId, slug);
            Files.createDirectories(dest.getParent());
            Path backup = null;
            if (Files.exists(dest)) {
                backup = dest.resolveSibling(slug + ".bak-" + System.currentTimeMillis());
                Files.move(dest, backup);
            }
            try {
                if (ex.skillRoot.equals(ex.tempDir)) {
                    Files.move(ex.tempDir, dest);
                    ex.tempDir = null;   // 已移动到正式目录，不能当临时目录删除
                } else {
                    Files.move(ex.skillRoot, dest);
                }
            } catch (Exception moveErr) {
                if (backup != null && Files.exists(backup) && !Files.exists(dest)) {
                    try { Files.move(backup, dest); } catch (Exception ignored) {}
                }
                return fail("保存技能文件失败: " + moveErr.getMessage());
            }
            if (backup != null) TLPersonalSkillPackage.deleteRecursively(backup);
            long now = System.currentTimeMillis();
            TLPersonalAsset asset = existing != null ? existing.copy() : new TLPersonalAsset();
            if (existing == null) {
                asset.assetId = newAssetId();
                asset.userId = userId;
                asset.kind = KIND_SKILL;
                asset.createdAt = now;
                asset.version = 1;
            } else {
                asset.version = existing.version + 1;
            }
            asset.name = functionName;
            asset.functionName = functionName;
            asset.description = description;
            LinkedHashMap<String, Object> def = new LinkedHashMap<>();
            def.put("description", description);
            def.put("interpreter", interpreter);
            def.put("slug", slug);
            def.put("maxExecutionTime", 120);
            asset.definition = def;
            asset.secret = new LinkedHashMap<>();
            asset.status = skillUploadRequiresReview ? STATUS_PENDING : STATUS_ACTIVE;
            asset.updatedAt = now;
            if (!storageSaveAsset(asset)) {
                // 入库失败回滚目录到旧版本
                if (backup != null && Files.exists(backup)) {
                    try {
                        TLPersonalSkillPackage.deleteRecursively(dest);
                        Files.move(backup, dest);
                    } catch (Exception ignored) {}
                } else {
                    TLPersonalSkillPackage.deleteRecursively(dest);
                }
                return fail("保存失败（资产表不可用）");
            }
            return ok().setParam("asset", asset.toPublicMap());
        } catch (Exception e) {
            return fail("保存技能失败: " + (e.getMessage() != null ? e.getMessage() : e.toString()));
        } finally {
            if (ex != null && ex.tempDir != null)
                TLPersonalSkillPackage.deleteRecursively(ex.tempDir);
        }
    }

    private TLMsg handleDeleteAsset(TLMsg msg) {
        TLMsg err = requireEnabled();
        if (err != null) return err;
        String userId = msg.getStringParam("userId", "");
        String assetId = msg.getStringParam("assetId", "");
        if (userId.isEmpty() || assetId.isEmpty()) return fail("缺少参数 userId/assetId");
        TLPersonalAsset asset = storageGetAsset(assetId);
        if (asset == null || !asset.userId.equals(userId))
            return fail("工具不存在或无权操作");
        if (!storageDeleteAsset(assetId)) return fail("删除失败（资产表不可用）");
        if (KIND_SKILL.equals(asset.kind) && asset.functionName != null) {
            TLPersonalSkillPackage.deleteRecursively(userSkillDir(userId, asset.functionName));
        }
        if (KIND_MCP.equals(asset.kind)) closeMcpHolders(userId, assetId);
        return ok().setParam("assetId", assetId);
    }

    /** 管理员审核（skillUploadRequiresReview 开启时）：status=active|rejected。 */
    private TLMsg handleReviewAsset(TLMsg msg) {
        // H-22：审核是管理员动作——必须启用 + 调用方带 operatorId（身份由 agentService
        // 在管理员校验后注入，客户端伪造的 operatorId 已被覆盖）
        TLMsg err = requireEnabled();
        if (err != null) return err;
        String operatorId = msg.getStringParam("operatorId", "");
        if (operatorId == null || operatorId.trim().isEmpty())
            return fail("缺少 operatorId（审核需要调用方身份）");
        String assetId = msg.getStringParam("assetId", "");
        String status = msg.getStringParam("status", "").trim().toLowerCase(Locale.ROOT);
        if (assetId.isEmpty()) return fail("缺少 assetId");
        if (!"active".equals(status) && !"rejected".equals(status))
            return fail("status 必须为 active 或 rejected");
        TLPersonalAsset asset = storageGetAsset(assetId);
        if (asset == null) return fail("资产不存在");
        if ("rejected".equals(status)) {
            // M3-01：删除失败不再谎报 deleted
            if (!storageDeleteAsset(assetId)) return fail("删除失败（资产表不可用）");
            if (KIND_SKILL.equals(asset.kind) && asset.functionName != null)
                TLPersonalSkillPackage.deleteRecursively(userSkillDir(asset.userId, asset.functionName));
            if (KIND_MCP.equals(asset.kind)) closeMcpHolders(asset.userId, assetId);
            return ok().setParam("deleted", true);
        }
        asset.status = STATUS_ACTIVE;
        asset.version = asset.version + 1;
        asset.updatedAt = System.currentTimeMillis();
        if (!storageSaveAsset(asset)) return fail("保存失败");
        // M3-02：审核通过 version+1 使在用 adapter 失效——旧 MCP 实例显式关闭，不等空闲 TTL
        if (KIND_MCP.equals(asset.kind)) closeMcpHolders(asset.userId, assetId);
        return ok().setParam("asset", asset.toPublicMap());
    }

    // ======================== 个人 MCP 实例管理 ========================

    private TLPersonalMcpAdapter getOrCreateMcpAdapter(String userId, TLPersonalAsset asset) {
        String key = userId + "|" + asset.assetId + "|" + asset.version;
        synchronized (mcpLock) {
            for (Map.Entry<String, McpHolder> e : new ArrayList<>(mcpHolders.entrySet())) {
                McpHolder h = e.getValue();
                if (h.userId.equals(userId) && h.assetId.equals(asset.assetId)
                        && h.version != asset.version) {
                    closeHolder(h);
                    mcpHolders.remove(e.getKey());
                }
            }
            McpHolder h = mcpHolders.get(key);
            if (h != null) {
                h.lastUsedAt = System.currentTimeMillis();
                return h.adapter;
            }
            evictIdleLocked(System.currentTimeMillis());
            int userCount = 0, total = mcpHolders.size();
            for (McpHolder x : mcpHolders.values()) {
                if (x.userId.equals(userId)) userCount++;
            }
            if (maxMcpConnectionsPerUser > 0 && userCount >= maxMcpConnectionsPerUser) {
                putLog("个人 MCP 连接数已达每用户上限(" + maxMcpConnectionsPerUser + "): " + userId,
                        LogLevel.WARN);
                return null;
            }
            if (maxMcpConnectionsTotal > 0 && total >= maxMcpConnectionsTotal) {
                putLog("个人 MCP 连接数已达全局上限(" + maxMcpConnectionsTotal + ")", LogLevel.WARN);
                return null;
            }
            HashMap<String, String> params = buildMcpParams(asset);
            if (params == null) return null;
            TLPersonalMcpAdapter adapter = new TLPersonalMcpAdapter(moduleFactory, asset, params);
            h = new McpHolder(userId, asset.assetId, asset.version, adapter);
            mcpHolders.put(key, h);
            return adapter;
        }
    }

    private HashMap<String, String> buildMcpParams(TLPersonalAsset asset) {
        HashMap<String, String> p = new HashMap<>();
        String transport = asset.definition != null && asset.definition.get("transport") != null
                ? String.valueOf(asset.definition.get("transport")) : "stdio";
        p.put("transport", transport);
        p.put("description", asset.description != null ? asset.description : asset.functionName);
        if ("sse".equalsIgnoreCase(transport)) {
            Object url = asset.definition.get("url");
            if (url == null || String.valueOf(url).trim().isEmpty()) return null;
            p.put("url", String.valueOf(url).trim());
            // 运行时 SSRF 守卫：保存时校验过的 IP 可能过期（DNS 重绑定/服务器换地址/302 重定向），
            // 连接时按解析结果复查并禁重定向；allowPrivateMcpHosts 与保存时口径一致
            p.put("ssrfGuard", "true");
            p.put("ssrfAllowPrivate", String.valueOf(allowPrivateMcpHosts));
        } else {
            String templateId = asset.definition.get("templateId") != null
                    ? String.valueOf(asset.definition.get("templateId")) : "";
            McpTemplate t = mcpTemplates.get(templateId);
            if (t == null) {
                putLog("个人 MCP 模板不存在: " + templateId + " (asset=" + asset.assetId + ")", LogLevel.WARN);
                return null;
            }
            p.put("command", t.command);
            List<String> args = new ArrayList<>();
            String userWs = TLUserWorkspace.userRoot(asset.userId).toString();
            for (String a : t.args) {
                // 模板占位符：${userWorkspace} → 该用户 workspace 绝对路径（模板定义安全根）
                args.add(a == null ? null : a.replace("${userWorkspace}", userWs));
            }
            Object extra = asset.definition.get("args");
            if (extra != null && !String.valueOf(extra).trim().isEmpty() && t.allowUserArgs) {
                for (String s : splitArgs(String.valueOf(extra).trim())) args.add(s);
            }
            p.put("args", GSON.toJson(args));
            Map<String, String> env = new LinkedHashMap<>(t.env);
            Object secEnv = asset.secret != null ? asset.secret.get("env") : null;
            if (secEnv instanceof Map) {
                for (Map.Entry<?, ?> e : ((Map<?, ?>) secEnv).entrySet()) {
                    if (e.getKey() != null)
                        env.put(String.valueOf(e.getKey()), e.getValue() == null ? "" : String.valueOf(e.getValue()));
                }
            }
            if (!env.isEmpty()) p.put("env", GSON.toJson(env));
            if (t.userWorkspaceScoped) p.put("userWorkspaceScoped", "true");
            if (t.pathRoot != null && !t.pathRoot.isEmpty()) p.put("pathRoot", t.pathRoot);
        }
        return p;
    }

    private static List<String> splitArgs(String s) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
                else cur.append(c);
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (Character.isWhitespace(c)) {
                if (cur.length() > 0) { out.add(cur.toString()); cur.setLength(0); }
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    private void closeHolder(McpHolder h) {
        if (h == null) return;
        try { h.adapter.close(); } catch (Throwable ignored) {}
    }

    private void evictIdleLocked(long now) {
        if (mcpIdleTtlMs <= 0) return;
        for (Map.Entry<String, McpHolder> e : new ArrayList<>(mcpHolders.entrySet())) {
            McpHolder h = e.getValue();
            if (now - h.lastUsedAt > mcpIdleTtlMs) {
                closeHolder(h);
                mcpHolders.remove(e.getKey());
            }
        }
    }

    public void closeMcpHolders(String userId, String assetId) {
        synchronized (mcpLock) {
            for (Map.Entry<String, McpHolder> e : new ArrayList<>(mcpHolders.entrySet())) {
                McpHolder h = e.getValue();
                if ((userId == null || h.userId.equals(userId))
                        && (assetId == null || h.assetId.equals(assetId))) {
                    closeHolder(h);
                    mcpHolders.remove(e.getKey());
                }
            }
        }
    }

    // ======================== 路径 ========================

    private Path personalRoot(String userId) {
        Path base = Paths.get(dataRoot).toAbsolutePath().normalize();
        return base.resolve(TLPathSafety.safeSegment(userId, "default")).resolve("personal");
    }

    private Path userSkillDir(String userId, String functionName) {
        return personalRoot(userId).resolve("skills")
                .resolve(TLPathSafety.safeSegment(functionName, "skill"));
    }

    // ======================== 模板解析 ========================

    @SuppressWarnings("unchecked")
    private Map<String, McpTemplate> parseTemplates(String raw) {
        Map<String, McpTemplate> out = new LinkedHashMap<>();
        if (raw == null || raw.trim().isEmpty()) return out;
        String s = raw.trim();
        if (s.startsWith("[")) {
            try {
                List<Map<String, Object>> list = GSON.fromJson(s, LIST_MAP_TYPE);
                if (list != null) {
                    for (Map<String, Object> m : list) {
                        McpTemplate t = new McpTemplate();
                        t.id = m.get("id") != null ? String.valueOf(m.get("id")) : null;
                        if (t.id == null || t.id.trim().isEmpty()) continue;
                        t.name = m.get("name") != null ? String.valueOf(m.get("name")) : t.id;
                        t.description = m.get("description") != null ? String.valueOf(m.get("description")) : "";
                        t.transport = m.get("transport") != null ? String.valueOf(m.get("transport")) : "stdio";
                        t.command = m.get("command") != null ? String.valueOf(m.get("command")) : null;
                        Object args = m.get("args");
                        if (args instanceof List) {
                            for (Object a : (List<?>) args) if (a != null) t.args.add(String.valueOf(a));
                        } else if (args != null && !String.valueOf(args).trim().isEmpty()) {
                            t.args.addAll(splitArgs(String.valueOf(args)));
                        }
                        Object au = m.get("allowUserArgs");
                        t.allowUserArgs = parseBool(au, false);
                        Object ae = m.get("allowedEnv");
                        if (ae != null) t.allowedEnv.addAll(parseStringSet(ae));
                        Object env = m.get("env");
                        if (env instanceof Map) {
                            for (Map.Entry<?, ?> e : ((Map<?, ?>) env).entrySet()) {
                                if (e.getKey() != null)
                                    t.env.put(String.valueOf(e.getKey()),
                                            e.getValue() == null ? "" : String.valueOf(e.getValue()));
                            }
                        }
                        t.userWorkspaceScoped = parseBool(m.get("userWorkspaceScoped"), false);
                        if (m.get("pathRoot") != null) t.pathRoot = String.valueOf(m.get("pathRoot"));
                        out.put(t.id, t);
                    }
                }
                return out;
            } catch (Exception e) {
                putLog("mcpTemplates JSON 解析失败: " + e, LogLevel.WARN);
                return out;
            }
        }
        // 简式：id1,stdio,command,arg1 arg2,allowedEnv;id2|... ；用 ';;' 分隔模板、'|' 分隔字段
        for (String block : s.split(";;")) {
            if (block.trim().isEmpty()) continue;
            String[] parts = block.split("\\|", -1);
            if (parts.length < 3) continue;
            McpTemplate t = new McpTemplate();
            t.id = parts[0].trim();
            t.name = t.id;
            t.transport = parts[1].trim().isEmpty() ? "stdio" : parts[1].trim();
            t.command = parts[2].trim();
            if (parts.length > 3 && !parts[3].trim().isEmpty()) t.args.addAll(splitArgs(parts[3].trim()));
            if (parts.length > 4) t.allowedEnv.addAll(parseStringSet(parts[4]));
            if (parts.length > 5) t.description = parts[5].trim();
            if (parts.length > 6) t.allowUserArgs = parseBool(parts[6].trim(), false);
            if (!t.id.isEmpty()) out.put(t.id, t);
        }
        return out;
    }

    // ======================== 用户数据清理 ========================

    @Override
    public TLMsg purgeUserData(TLMsg request) {
        if (!"memory".equals(request.getStringParam("phase", "")))
            return createMsg().setParam(RESULT, true).setParam("skipped", true);
        String userId = request.getStringParam("userId", "");
        if (userId.isEmpty()) return createMsg().setParam(RESULT, true).setParam("skipped", true);
        int dbEntries = 0;
        int failedDeletes = 0;
        for (TLPersonalAsset a : storageLoadAssets(userId)) {
            if (storageDeleteAsset(a.assetId)) dbEntries++;
            else failedDeletes++;
        }
        boolean prefs = storageDeletePrefs(userId);
        boolean prefsAvailable = prefsBean != null;   // 未配置偏好表时无从可删（不算失败）
        closeMcpHolders(userId, null);
        int fileRemoved = 0;
        boolean fileOk = true;
        Path root = personalRoot(userId);
        if (Files.exists(root)) {
            TLPersonalSkillPackage.deleteRecursively(root);
            fileRemoved = 1;
            fileOk = !Files.exists(root);   // deleteRecursively 吞异常：以实际残留为准
        }
        boolean ok = failedDeletes == 0 && (!prefsAvailable || prefs) && fileOk;
        TLMsg r = createMsg().setParam(RESULT, ok)
                .setParam("dbEntries", dbEntries)
                .setParam("cacheCleared", prefs ? 1 : 0)
                .setParam("fileRemoved", fileRemoved)
                .setParam("pendingRemoved", 0);
        if (!ok) {
            r.setParam("error", "personal_tool_purge_failed: failedDeletes=" + failedDeletes
                    + ", prefsOk=" + prefs + ", fileOk=" + fileOk);
        }
        return r;
    }
}
