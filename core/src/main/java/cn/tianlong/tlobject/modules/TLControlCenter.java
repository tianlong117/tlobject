package cn.tianlong.tlobject.modules;

import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLModuleConfig;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工厂级控制中心：启动编排、模块注册门面、配置重载治理、审计。
 *
 * 启动序列由本模块配置文件的 &lt;startMsg&gt; 承载，执行时交给工厂的 bootstrapModules
 * 以工厂为发送者逐条创建应用模块（保持 familyName 裸名）；工厂只负责创建，
 * 控制中心负责启动顺序与治理策略。
 */
public class TLControlCenter extends TLBaseModule {

    public static final String PARAM_RELOADABLE = "reloadableModules";
    public static final String PARAM_VIEWABLE = "viewableModules";
    public static final String PARAM_AUDIT_LIMIT = "auditLimit";
    public static final String PARAM_USER_PERSONALIZATION = "userPersonalization";
    public static final int DEFAULT_AUDIT_LIMIT = 200;

    /** 用户个性化功能开关的配置文件值；null = 配置未设置（由上层决定默认值） */
    protected volatile Boolean userPersonalizationConfig;

    /** 内部私有注册表（familyName = 控制中心:moduleRegistry） */
    protected Object registryModule;
    /** 可重载配置的模块白名单，分号分隔；空 = 全部禁止；不支持通配符 */
    protected String reloadableModules;
    /** 可查看配置文件/运行参数的模块白名单，分号分隔；空 = 全部禁止；不支持通配符 */
    protected String viewableModules;
    protected int auditLimit = DEFAULT_AUDIT_LIMIT;
    protected final Deque<Map<String, Object>> auditRecords = new ArrayDeque<>();
    /** 是否显式指定了配置文件（由工厂创建时传入）；用于配置加载失败的 fail-fast */
    protected boolean configRequested;

    public TLControlCenter() {
        super();
    }

    public TLControlCenter(String name) {
        super(name);
    }

    public TLControlCenter(String name, TLObjectFactory moduleFactory) {
        super(name, moduleFactory);
    }

    @Override
    protected Object setConfig() {
        // configure() 先调 setConfig；此时 configFile 还是工厂传入的原始值（缺失时 super 会置 null）
        configRequested = configFile != null && !configFile.isEmpty();
        return super.setConfig();
    }

    /**
     * 白名单在每次 configure（启动/配置重载）时重新解析，保证 /reloadconfig controlCenter 后
     * 新加/修改的 reloadableModules、viewableModules 立即生效。
     */
    @Override
    protected void setModuleParams() {
        super.setModuleParams();
        parseWhitelists();
    }

    /**
     * 解析两份白名单；通配符已废弃（fail-closed 并显式提示）。
     *
     * 控制中心的配置文件是白名单的唯一权威来源：重载时直接重新解析自己的配置文件，
     * 而不是读合并后的 params（reloadConfig 对普通模块是"只合并不清理"，删掉的键
     * 会残留在 params 里）。这样新增/修改/删除白名单项都能通过 /reloadconfig 生效。
     * 没有配置文件（测试/编程式构造）时回退到 params。
     */
    protected void parseWhitelists() {
        String r = null, v = null, up = null;
        boolean authoritative = false;
        if (configFile != null && !configFile.isEmpty()) {
            try {
                TLModuleConfig fresh = new TLModuleConfig(configFile,
                        moduleFactory != null ? moduleFactory.getConfigDir() : "");
                if (moduleFactory != null) fresh.setFactory(moduleFactory);
                TLModuleConfig parsed = fresh.parse(configFile);
                if (parsed != null && parsed.isParseOk()) {
                    Map<String, String> fileParams = parsed.getParams();
                    if (fileParams != null) {
                        r = fileParams.get(PARAM_RELOADABLE);
                        v = fileParams.get(PARAM_VIEWABLE);
                        up = fileParams.get(PARAM_USER_PERSONALIZATION);
                    }
                    authoritative = true;   // 文件解析成功：删掉的键不沿用旧值
                }
            } catch (Throwable t) {
                putLog("控制中心白名单重新解析失败，沿用内存参数: " + t, LogLevel.WARN);
            }
        }
        if (!authoritative) {
            if (params == null) return;
            r = params.get(PARAM_RELOADABLE);
            v = params.get(PARAM_VIEWABLE);
            up = params.get(PARAM_USER_PERSONALIZATION);
        }
        reloadableModules = normalizeWhitelist(r, PARAM_RELOADABLE);
        viewableModules = normalizeWhitelist(v, PARAM_VIEWABLE);
        userPersonalizationConfig = parseStrictBoolean(up);
    }

    /** 严格布尔解析：true/false（忽略大小写）；未配置/空串/非法返回 null（非法记 WARN）。 */
    private Boolean parseStrictBoolean(String value) {
        if (value == null) return null;
        String s = value.trim();
        if (s.isEmpty()) return null;
        if ("true".equalsIgnoreCase(s)) return Boolean.TRUE;
        if ("false".equalsIgnoreCase(s)) return Boolean.FALSE;
        putLog(PARAM_USER_PERSONALIZATION + " 配置非法（必须 true/false）: " + value,
                LogLevel.WARN);
        return null;
    }

    /** 功能策略查询：返回配置文件中 userPersonalization 的默认值（未配置时 configured=false）。 */
    protected TLMsg featurePolicy() {
        Boolean v = userPersonalizationConfig;
        TLMsg m = createMsg().setParam("success", true)
                .setParam("configured", v != null);
        if (v != null) m.setParam(PARAM_USER_PERSONALIZATION, v.booleanValue());
        return m;
    }

    private String normalizeWhitelist(String value, String key) {
        if (value != null && "*".equals(value.trim())) {
            putLog(key + " 不支持通配符 *，已按\"全部禁止\"处理；请显式列出模块名",
                    LogLevel.WARN);
            return "";
        }
        return value;
    }

    @Override
    protected TLBaseModule init() {
        if (params != null) {
            // 直接 init（测试/独立使用）时兜底；正常启动时 setModuleParams 已解析过一次
            parseWhitelists();
            String limit = params.get(PARAM_AUDIT_LIMIT);
            if (limit != null && !limit.trim().isEmpty()) {
                try {
                    auditLimit = Integer.parseInt(limit.trim());
                } catch (NumberFormatException e) {
                    auditLimit = DEFAULT_AUDIT_LIMIT;
                    putLog("auditLimit 配置非法，使用默认值 " + DEFAULT_AUDIT_LIMIT + ": " + limit,
                            LogLevel.WARN);
                }
                if (auditLimit <= 0) {
                    auditLimit = DEFAULT_AUDIT_LIMIT;
                    putLog("auditLimit 必须为正数，使用默认值 " + DEFAULT_AUDIT_LIMIT + ": " + limit,
                            LogLevel.WARN);
                }
            }
        }
        // 显式配置了 configfile 却没加载成功：不能静默以空启动序列运行
        if (configRequested && configFile == null) {
            putLog("控制中心配置加载失败（configfile 不可用），拒绝启动", LogLevel.ERROR);
            return null;
        }
        if (configRequested && (startMsgTable == null || startMsgTable.isEmpty())) {
            putLog("控制中心配置缺少 <startMsg>，拒绝以空启动序列运行", LogLevel.ERROR);
            return null;
        }
        registryModule = getMyModule(DEFAULTMODULEREGISTRY);
        if (registryModule == null) {
            putLog("内部注册表创建失败: " + DEFAULTMODULEREGISTRY, LogLevel.ERROR);
            return null;
        }
        return this;
    }

    /**
     * 启动序列不在本地执行：把 <startMsg> 交给工厂，以工厂为发送者逐条执行。
     * 否则工厂会把控制中心当父模块，给应用模块加 "controlCenter:" 家族名前缀，
     * 破坏 aiagent_master 等注册键。
     */
    @Override
    public void runStartMsg() {
        if (startMsgTable == null || startMsgTable.isEmpty()) return;
        if (moduleFactory == null) {
            super.runStartMsg();
            return;
        }
        putMsg(moduleFactory, createMsg()
                .setAction(FACTORY_BOOTSTRAPMODULES)
                .setParam("msgList", startMsgTable));
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        switch (msg.getAction()) {
            case REGISTRY_REGISTER:
            case REGISTRY_UNREGISTER:
            case REGISTRY_LIST:
            case REGISTRY_GET:
                return forwardToRegistry(msg);
            case "reloadModuleConfig":
                return reloadModuleConfig(fromWho, msg);
            case "reloadableList":
                return reloadableList();
            case "configView":
                return configView(msg);
            case "paramsView":
                return paramsView(msg);
            case "auditList":
                return auditList(msg);
            case "featurePolicy":
                return featurePolicy();
            default:
                return null;
        }
    }

    /**
     * 注册门面：构造新消息转发，避免原消息的 destination 造成二次路由。
     * 注意：转发参数固定为 key/instance/ownerName；TLModuleRegistry 新增参数时需要同步这里。
     */
    protected TLMsg forwardToRegistry(TLMsg msg) {
        if (!(registryModule instanceof IObject)) {
            return createMsg().setParam(RESULT, false).setParam(ERRORSTR, "内部注册表不可用");
        }
        TLMsg forward = createMsg().setAction(msg.getAction());
        if (msg.containsParam(REGISTRY_P_KEY))
            forward.setParam(REGISTRY_P_KEY, msg.getParam(REGISTRY_P_KEY));
        if (msg.containsParam(INSTANCE))
            forward.setParam(INSTANCE, msg.getParam(INSTANCE));
        if (msg.containsParam(REGISTRY_P_OWNERNAME))
            forward.setParam(REGISTRY_P_OWNERNAME, msg.getParam(REGISTRY_P_OWNERNAME));
        return putMsg((IObject) registryModule, forward);
    }

    /**
     * 重载模块配置：目标存在 + 有配置文件 + 命中白名单才执行。
     * 返回 RESULT / error / message / data（data 含 module、rules、file）。
     */
    protected TLMsg reloadModuleConfig(Object fromWho, TLMsg msg) {
        String name = msg.getStringParam("name", msg.getStringParam("module", ""));
        String userId = msg.getStringParam("userId", "");
        if (name == null || name.isEmpty()) {
            return reloadFail(name, userId, "缺少参数: name");
        }
        TLBaseModule target = resolveReloadTarget(name);
        if (target == null) {
            return reloadFail(name, userId, "模块未运行或不存在: " + name
                    + "（未实例化的模块会在首次创建时读取新配置）");
        }
        if (target.getConfigFile() == null) {
            return reloadFail(name, userId, "模块未加载配置文件: " + name
                    + "（无配置文件可重载；请检查模块声明/配置路径）");
        }
        if (!isReloadAllowed(name, target)) {
            return reloadFail(name, userId, "模块未在可重载白名单中: " + displayName(name, target));
        }
        TLMsg result;
        try {
            result = putMsg(target, createMsg().setAction("reloadConfig"));
        } catch (Throwable t) {
            putLog("reloadModuleConfig: " + name + " 异常: " + t, LogLevel.ERROR);
            return reloadExecFail(name, userId, "模块配置重载异常: " + t);
        }
        if (result == null) {
            String message = "已发送重载请求（模块未返回结果）";
            audit(userId, "reloadModuleConfig", name, true, true, message);
            return createMsg().setParam(RESULT, true)
                    .setParam("message", message)
                    .setParam("data", dataOf(name, null));
        }
        if (!result.parseBoolean(RESULT, true)) {
            Object errObj = result.getParam(ERRORSTR);
            String err = errObj != null ? String.valueOf(errObj) : "未知错误";
            if (err.isEmpty()) err = "未知错误";
            return reloadExecFail(name, userId, "模块配置重载失败: " + err);
        }
        String message = "配置已重载: " + name;
        if (result.containsParam("rules"))
            message += "（rules=" + result.getParam("rules") + "）";
        audit(userId, "reloadModuleConfig", name, true, true, message);
        return createMsg().setParam(RESULT, true)
                .setParam("message", message)
                .setParam("data", dataOf(name, result));
    }

    /**
     * 可重载配置模块查询（只读）：解析白名单并逐条解析实时状态。
     * mode=list 时 data 与 whitelist 同序同长；mode=none 表示白名单为空（全部禁止）。
     * 不写审计——审计只记录真正的 reload 操作。
     */
    protected TLMsg reloadableList() {
        try {
            String raw = reloadableModules == null ? "" : reloadableModules.trim();
            List<String> whitelist = new ArrayList<>();
            if (!raw.isEmpty()) {
                for (String item : raw.split(";")) {
                    String value = item.trim();
                    if (!value.isEmpty() && !whitelist.contains(value)) whitelist.add(value);
                }
            }
            List<Map<String, Object>> modules = new ArrayList<>();
            for (String name : whitelist) {
                TLBaseModule target = resolveReloadTarget(name);
                String configFile = target == null || target.getConfigFile() == null
                        ? "" : target.getConfigFile();
                boolean reloadable = target != null && target.getConfigFile() != null;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", name);
                m.put("familyName", target == null || target.getFamilyName() == null
                        ? "" : target.getFamilyName());
                m.put(MODULE_P_DISPLAYNAME, target == null ? name : target.getDisplayName());
                m.put(MODULE_P_SUMMARY, target == null ? "" : target.getSummary());
                m.put("running", target != null);
                m.put("configFile", configFile);
                m.put("reloadable", reloadable);
                m.put("viewable", isViewAllowed(name, target));
                m.put("reason", reloadable ? ""
                        : (target == null
                                ? "模块未运行或不存在（未实例化的模块会在首次创建时读取新配置）"
                                : "模块未加载配置文件"));
                modules.add(m);
            }
            return createMsg().setParam(RESULT, true)
                    .setParam("mode", whitelist.isEmpty() ? "none" : "list")
                    .setParam("whitelist", whitelist)
                    .setParam("data", modules);
        } catch (Throwable t) {
            putLog("reloadableList 异常: " + t, LogLevel.ERROR);
            return createMsg().setParam(RESULT, false)
                    .setParam(ERRORSTR, "查询可重载模块异常: " + t);
        }
    }

    /** 查看模块配置文件（受 viewableModules 白名单约束）。 */
    protected TLMsg configView(TLMsg msg) {
        return viewModule(msg, true);
    }

    /** 查看模块运行参数（受 viewableModules 白名单约束）。 */
    protected TLMsg paramsView(TLMsg msg) {
        return viewModule(msg, false);
    }

    /**
     * 受控查看：解析模块 → 白名单 → 通过基类框架动作读取 → 附最近重载记录 → 写审计。
     * 配置文件走 getConfigFileInfo（runAction 层），运行参数走 getParam（同样是基类动作）。
     */
    private TLMsg viewModule(TLMsg msg, boolean config) {
        String action = config ? "configView" : "paramsView";
        String name = msg.getStringParam("name", msg.getStringParam("module", ""));
        String userId = msg.getStringParam("userId", "");
        if (name == null || name.isEmpty())
            return viewFail(action, name, userId, false, "缺少参数: name");
        TLBaseModule target = resolveReloadTarget(name);
        if (target == null)
            return viewFail(action, name, userId, false, "模块未运行或不存在: " + name
                    + "（未实例化的模块会在首次创建时读取新配置）");
        if (!isViewAllowed(name, target))
            return viewFail(action, name, userId, false,
                    "模块未在可查看白名单（viewableModules）中: " + displayName(name, target));
        TLMsg result;
        try {
            result = putMsg(target, createMsg()
                    .setAction(config ? MODULE_GETCONFIGFILE : MODULE_GETPARAM));
        } catch (Throwable t) {
            putLog(action + ": " + name + " 异常: " + t, LogLevel.ERROR);
            return viewFail(action, name, userId, true, "查看异常: " + t);
        }
        if (result == null)
            return viewFail(action, name, userId, true, "模块未响应查看请求: " + name);
        if (!result.parseBoolean(RESULT, true)) {
            Object errObj = result.getParam(ERRORSTR);
            String err = errObj != null ? String.valueOf(errObj) : "未知错误";
            if (err.isEmpty()) err = "未知错误";
            return viewFail(action, name, userId, true, err);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("module", name);
        data.put("familyName", target.getFamilyName() == null ? "" : target.getFamilyName());
        data.put(MODULE_P_DISPLAYNAME, target.getDisplayName());
        data.put(MODULE_P_SUMMARY, target.getSummary());
        String summary;
        if (config) {
            Object file = result.getParam("configFile");
            if (file == null)
                return viewFail(action, name, userId, true, "模块未返回配置文件信息");
            data.put("configFile", String.valueOf(file));
            data.put("size", result.getParam("size"));
            data.put("modifiedAt", result.getParam("modifiedAt"));
            data.put("sha256", result.getStringParam("sha256", ""));
            data.put("content", result.getStringParam("content", ""));
            data.put("truncated", result.parseBoolean("truncated", false));
            summary = "内容 " + result.getParam("size") + " 字节";
        } else {
            Map<String, Object> params = new LinkedHashMap<>();
            Map<?, ?> raw = result.getArgs();
            if (raw != null) {
                for (Map.Entry<?, ?> e : raw.entrySet()) {
                    String key = String.valueOf(e.getKey());
                    // 参数查看必须脱敏：dbpass/apiKey/token 等原样返回 = 明文泄密
                    params.put(key, isSensitiveParamKey(key) ? "***" : e.getValue());
                }
            }
            data.put("params", params);
            summary = "参数 " + params.size() + " 个";
        }
        Map<String, Object> lastReload = lastReloadOf(name, target);
        if (lastReload != null) data.put("lastReload", lastReload);
        audit(userId, action, name, true, true, summary);
        return createMsg().setParam(RESULT, true).setParam("data", data);
    }

    /** 参数查看脱敏规则：键名命中敏感词时值替换为 ***。 */
    private static boolean isSensitiveParamKey(String key) {
        String k = key == null ? "" : key.toLowerCase();
        return k.contains("password") || k.contains("passwd") || k.contains("dbpass")
                || k.contains("apikey") || k.contains("api_key") || k.contains("accesskey")
                || k.contains("secret") || k.contains("token") || k.contains("credential")
                || k.contains("privatekey") || k.contains("keystore");
    }

    /** 查看策略/执行失败：写审计并返回失败（allowed 区分"白名单拒绝"与"放行后失败"）。 */
    private TLMsg viewFail(String action, String target, String userId, boolean allowed, String error) {
        audit(userId, action, target, allowed, false, error);
        return createMsg().setParam(RESULT, false).setParam(ERRORSTR, error);
    }

    /** 最近一条重载该模块的审计记录（无则 null）；返回副本，调用方不能改审计历史。 */
    private Map<String, Object> lastReloadOf(String requestedName, TLBaseModule target) {
        String familyName = target.getFamilyName();
        String moduleName = target.getName();
        synchronized (auditRecords) {
            Iterator<Map<String, Object>> it = auditRecords.descendingIterator();
            while (it.hasNext()) {
                Map<String, Object> rec = it.next();
                if (!"reloadModuleConfig".equals(rec.get("action"))) continue;
                String t = String.valueOf(rec.get("target"));
                if (t.equals(requestedName)
                        || (familyName != null && t.equals(familyName))
                        || (moduleName != null && t.equals(moduleName)))
                    return new LinkedHashMap<>(rec);
            }
        }
        return null;
    }

    /** 查看白名单匹配：请求名 / familyName / name 任一命中；空全拒绝；不支持通配符。 */
    protected boolean isViewAllowed(String requestedName, TLBaseModule target) {
        String list = viewableModules;
        if (list == null || list.trim().isEmpty()) return false;
        for (String item : list.split(";")) {
            String value = item.trim();
            if (value.isEmpty()) continue;
            if (value.equals(requestedName)) return true;
            if (target != null && value.equals(target.getFamilyName())) return true;
            if (target != null && value.equals(target.getName())) return true;
        }
        return false;
    }

    /** 解析重载目标：registry 精确家族名 → 工厂已存在实例；不隐式创建。 */
    protected TLBaseModule resolveReloadTarget(String name) {
        TLBaseModule registered = findRegistered(name);
        if (registered != null) return registered;
        Object existing = getModuleInFactory(name);
        return existing instanceof TLBaseModule ? (TLBaseModule) existing : null;
    }

    protected TLBaseModule findRegistered(String familyName) {
        if (!(registryModule instanceof IObject)
                || familyName == null || familyName.isEmpty()) return null;
        TLMsg result = putMsg((IObject) registryModule,
                createMsg().setAction(REGISTRY_GET).setParam(REGISTRY_P_KEY, familyName));
        if (result == null) return null;
        Object instance = result.getParam(INSTANCE);
        return instance instanceof TLBaseModule ? (TLBaseModule) instance : null;
    }

    /** 白名单匹配：请求名 / familyName / name 任一命中；空全拒绝；不支持通配符。 */
    protected boolean isReloadAllowed(String requestedName, TLBaseModule target) {
        String list = reloadableModules;
        if (list == null || list.trim().isEmpty()) return false;
        for (String item : list.split(";")) {
            String value = item.trim();
            if (value.isEmpty()) continue;
            if (value.equals(requestedName)) return true;
            if (value.equals(target.getFamilyName())) return true;
            if (value.equals(target.getName())) return true;
        }
        return false;
    }

    protected String displayName(String requestedName, TLBaseModule target) {
        if (target == null) return requestedName;
        String familyName = target.getFamilyName();
        if (familyName == null || familyName.isEmpty() || familyName.equals(requestedName))
            return requestedName;
        return familyName + "（请求名: " + requestedName + "）";
    }

    /** 策略/前置条件未通过：allowed=false、success=false。 */
    protected TLMsg reloadFail(String target, String userId, String error) {
        audit(userId, "reloadModuleConfig", target, false, false, error);
        return createMsg().setParam(RESULT, false).setParam(ERRORSTR, error);
    }

    /** 策略已放行但执行失败：allowed=true、success=false。 */
    protected TLMsg reloadExecFail(String target, String userId, String error) {
        audit(userId, "reloadModuleConfig", target, true, false, error);
        return createMsg().setParam(RESULT, false).setParam(ERRORSTR, error);
    }

    protected Map<String, Object> dataOf(String name, TLMsg result) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("module", name);
        if (result != null) {
            if (result.containsParam("rules")) data.put("rules", result.getParam("rules"));
            if (result.containsParam("file")) data.put("file", result.getParam("file"));
        }
        return data;
    }

    protected TLMsg auditList(TLMsg msg) {
        int limit = msg.getIntParam("limit", auditLimit);
        if (limit <= 0) limit = auditLimit;
        List<Map<String, Object>> result = new ArrayList<>();
        synchronized (auditRecords) {
            Iterator<Map<String, Object>> it = auditRecords.descendingIterator();
            while (it.hasNext() && result.size() < limit)
                result.add(new LinkedHashMap<>(it.next()));   // 返回副本，调用方不能改审计历史
        }
        return createMsg().setParam(RESULT, result);
    }

    /**
     * 审计：allowed=策略是否放行，success=执行是否成功；
     * 结构化日志 + 有界内存环形记录。
     */
    protected void audit(String userId, String action, String target,
                         boolean allowed, boolean success, String result) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("time", System.currentTimeMillis());
        record.put("userId", userId == null ? "" : userId);
        record.put("action", action);
        record.put("target", target == null ? "" : target);
        record.put("allowed", allowed);
        record.put("success", success);
        record.put("result", result == null ? "" : result);
        synchronized (auditRecords) {
            auditRecords.addLast(record);
            while (auditRecords.size() > auditLimit) auditRecords.removeFirst();
        }
        putLog("controlCenter " + action + " user=" + userId + " target=" + target
                + " allowed=" + allowed + " success=" + success + " result=" + result,
                LogLevel.INFO, "audit");
    }
}
