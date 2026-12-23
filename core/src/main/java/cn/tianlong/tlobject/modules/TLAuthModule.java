package cn.tianlong.tlobject.modules;

import cn.tianlong.tlobject.base.*;
import cn.tianlong.tlobject.utils.TLDataUtils;
import org.xmlpull.v1.XmlPullParser;

import java.lang.reflect.Array;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 系统级认证/授权模块 — 基于策略引擎的访问控制。
 * <p>
 * 作为 beforeMsgTable 钩子使用，是无侵入网关：通过返回 null，拒绝返回 MODULE_DONEXTMSG=false。
 * 不修改被检查的业务消息（dmsg）。
 * </p>
 *
 * <p><b>使用方式：</b></p>
 * <pre>
 * // 用户状态放在被检查的业务消息（dmsg）上，零外部依赖
 * TLMsg dmsg = createMsg()
 *     .setAction("someAction")
 *     .setDestination("targetModule")
 *     .setParam("userid", "zhangsan")
 *     .setParam("role", Arrays.asList("member"))
 *     .setParam("group", "159")
 *     .setParam("clientIP", "10.0.0.1");
 *
 * putMsg("auth", createMsg()
 *     .setAction("authInModule")
 *     .setSystemParam(DOWITHMSG, dmsg));
 * </pre>
 *
 * 作者: tianlong
 */
public class TLAuthModule extends TLBaseModule {

    // ======================== 自包含常量 ========================

    /** 模块名常量 */
    static final String M_DIRECTOUTNTERFACE = "directOutInterface";

    /** 输出接口常量 */
    static final String OUTINTERFACE_PUTCONTENTTOUSER = "putContentToUser";
    static final String CLIENT_P_CONTENT = "content";

    /** 认证动作 */
    static final String AUTH_AUTHINURLMAP = "authInUrlMap";
    static final String AUTH_AUTHINMODULE = "authInModule";
    static final String AUTH_AUTHTAG = "authTag";
    static final String AUTH_AUTHFORMODULE = "authForModule";
    static final String AUTH_SETPOLICY = "setProliy";
    static final String AUTH_GETPOLICY = "getProliy";
    static final String AUTH_DELETEPOLICY = "deleteProliy";

    /** 认证参数 key */
    static final String AUTH_P_TAG = "tag";
    static final String AUTH_P_POLICY = "policy";
    static final String AUTH_P_POLICYNAME = "policyName";
    static final String AUTH_P_POLICYVALUE = "policyValue";
    static final String AUTH_P_DEFAULTSUPERUSER = "defaultSuperUser";
    static final String AUTH_P_DEFAULTSUPERROLE = "defaultSuperRole";
    /** 调用方通过消息传入的客户端 IP */
    static final String AUTH_P_CLIENTIP = "clientIP";

    /** 用户状态 */
    static final String USER_P_USERID = "userid";
    static final String USER_P_ROLE = "role";
    static final String USER_P_GROUP = "group";
    static final String USER_V_ROLE_GUEST = "guest";

    // ======================== 字段 ========================

    protected String msgNameForCheck = "domsg";
    protected String defaultPolicy;
    protected String defaultDenyMsg;
    protected String defaultSuperUser;
    protected String defaultSuperRole;
    protected ConcurrentHashMap<String, HashMap<String, String>> authModules;
    protected ConcurrentHashMap<String, HashMap<String, String>> policies;
    protected ConcurrentHashMap<String, HashMap<String, Object>> policiesSet = new ConcurrentHashMap<>();
    protected ConcurrentHashMap<String, HashMap<String, String>> authMsgids;
    /** BugFix: 改为 ConcurrentHashMap 保证线程安全 */
    protected ConcurrentHashMap<String, HashMap<String, String>> authTags;
    /** 审计模块名，未配置则审计关闭 */
    protected String auditModule;

    // ======================== 构造器 ========================

    public TLAuthModule() {
        super();
    }

    public TLAuthModule(String name) {
        super(name);
    }

    public TLAuthModule(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }

    // ======================== 生命周期 ========================

    @Override
    protected TLBaseModule init() {
        makePolicy();
        return this;
    }

    /**
     * reloadConfig 只跑 configure() 不跑 init()：configure 已把 policies 原文换成新配置内容，
     * 但鉴权实际使用的 compiled 表 policiesSet 还停留在首次 init 的结果（新策略不生效、已删策略继续生效、
     * parent 链不再重新合并）。这里重编译，保持原策略链语义。
     */
    @Override
    protected void reConfig() {
        policiesSet.clear();
        if (policies != null)
            makePolicy();
    }

    @Override
    protected void initProperty() {
        super.initProperty();
        // 无 <params> 的配置（或直接构造的模块）params 可能为 null；
        // 下面所有 params.get 都依赖它非空，这里统一兜底。
        if (params == null)
            params = new HashMap<>();
        if (params.get("msgNameForCheck") != null)
            msgNameForCheck = params.get("msgNameForCheck");
        defaultPolicy = params.get("defaultPolicy");
        defaultDenyMsg = params.get("defaultDenyMsg");
        defaultSuperUser = params.get(AUTH_P_DEFAULTSUPERUSER);
        defaultSuperRole = params.get(AUTH_P_DEFAULTSUPERROLE);
        auditModule = params.get("auditModule");
    }

    // ======================== 策略编译 ========================

    /** 编译失败的策略在 policiesSet 中的标记键：checkPolicy 见到即拒绝（fail-closed） */
    static final String POLICY_COMPILE_ERROR = "__policyCompileError";

    protected void makePolicy() {
        policiesSet.clear();
        if (policies == null)
            return;
        for (String policyName : policies.keySet()) {
            compilePolicyInto(policyName);
        }
    }

    /** 编译单个策略（含 parent 展开）到 policiesSet；失败写入拒绝标记（fail-closed） */
    private void compilePolicyInto(String policyName) {
        try {
            HashMap<String, String> expanded = expandPolicy(policyName, new HashSet<>());
            policiesSet.put(policyName, policyToSet(expanded));
        } catch (RuntimeException e) {
            // 任何策略编译失败（parent 成环/缺失等）都拒绝访问，不能退化为空策略或
            // 残留 parent 键被 checkPolicy 忽略而放行
            putLog("policy compile failed: " + policyName + ": " + e.getMessage(),
                    LogLevel.ERROR, "auth");
            HashMap<String, Object> fail = new HashMap<>();
            fail.put(POLICY_COMPILE_ERROR, String.valueOf(e.getMessage()));
            policiesSet.put(policyName, fail);
        }
    }

    /**
     * 在独立临时模型中展开 parent 继承（不修改原 policies 表）。
     * 循环或缺失父策略抛 IllegalStateException → 编译失败 → 鉴权拒绝。
     */
    private HashMap<String, String> expandPolicy(String policyName, Set<String> chain) {
        if (!chain.add(policyName)) {
            throw new IllegalStateException("policy parent cycle detected at: " + policyName);
        }
        HashMap<String, String> policy = policies.get(policyName);
        if (policy == null) {
            throw new IllegalStateException("policy not found: " + policyName);
        }
        String parentName = policy.get("parent");
        HashMap<String, String> merged = new HashMap<>();
        if (parentName != null && !parentName.trim().isEmpty()) {
            String pn = parentName.trim();
            if (!policies.containsKey(pn)) {
                throw new IllegalStateException("policy parent not found: " + pn
                        + " (child: " + policyName + ")");
            }
            merged.putAll(expandPolicy(pn, chain));
        }
        merged.putAll(policy);
        merged.remove("parent");
        return merged;
    }

    private HashMap<String, Object> policyToSet(HashMap<String, String> policy) {
        HashMap<String, Object> newMap = new HashMap<>();
        for (String key : policy.keySet()) {
            String rawValue = policy.get(key);
            if (rawValue == null)
                continue;
            String value = rawValue.trim();
            if (value.isEmpty())
                continue;
            if (key.equals("role") || key.equals("user") || key.equals("group")) {
                String[] valueArray = TLDataUtils.splitStrToArray(value, ";");
                HashSet<String> set = new HashSet<>(Arrays.asList(valueArray));
                newMap.put(key, set);
            } else if (key.equals("ip")) {
                String[] ipPolicy = value.split(";");
                newMap.put(key, ipPolicy);
            } else
                newMap.put(key, value);
        }
        return newMap;
    }

    /** 把消息传入的原始策略 Map 归一化成编译后的策略结构（role/user/group=HashSet，ip=String[]） */
    @SuppressWarnings("unchecked")
    private HashMap<String, Object> normalizePolicy(Map<?, ?> raw) {
        HashMap<String, Object> normalized = new HashMap<>();
        if (raw == null)
            return normalized;
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (entry.getKey() == null)
                continue;
            String key = String.valueOf(entry.getKey());
            Object value = entry.getValue();
            if (value == null)
                continue;
            if (key.equals("role") || key.equals("user") || key.equals("group")) {
                HashSet<String> set = toPolicyStringSet(value);
                if (!set.isEmpty())
                    normalized.put(key, set);
            } else if (key.equals("ip")) {
                String[] arr = toPolicyStringArray(value);
                if (arr.length > 0)
                    normalized.put(key, arr);
            } else if (value instanceof String) {
                String v = ((String) value).trim();
                if (!v.isEmpty())
                    normalized.put(key, v);
            } else {
                normalized.put(key, value);
            }
        }
        return normalized;
    }

    private HashSet<String> toPolicyStringSet(Object value) {
        HashSet<String> set = new HashSet<>();
        if (value == null)
            return set;
        if (value instanceof String) {
            String[] arr = TLDataUtils.splitStrToArray(((String) value).trim(), ";");
            if (arr != null) {
                for (String item : arr)
                    if (item != null && !item.isEmpty())
                        set.add(item);
            }
        } else if (value instanceof Collection) {
            for (Object item : (Collection<?>) value) {
                if (item == null)
                    continue;
                String v = String.valueOf(item).trim();
                if (!v.isEmpty())
                    set.add(v);
            }
        } else if (value.getClass().isArray()) {
            int len = Array.getLength(value);
            for (int i = 0; i < len; i++) {
                Object item = Array.get(value, i);
                if (item == null)
                    continue;
                String v = String.valueOf(item).trim();
                if (!v.isEmpty())
                    set.add(v);
            }
        } else {
            String v = String.valueOf(value).trim();
            if (!v.isEmpty())
                set.add(v);
        }
        return set;
    }

    private String[] toPolicyStringArray(Object value) {
        if (value == null)
            return new String[0];
        if (value instanceof String[]) {
            return (String[]) value;
        }
        if (value instanceof String) {
            String raw = ((String) value).trim();
            if (raw.isEmpty())
                return new String[0];
            String[] parts = raw.split(";");
            ArrayList<String> list = new ArrayList<>();
            for (String p : parts) {
                String v = p.trim();
                if (!v.isEmpty())
                    list.add(v);
            }
            return list.toArray(new String[0]);
        }
        if (value instanceof Collection) {
            ArrayList<String> list = new ArrayList<>();
            for (Object item : (Collection<?>) value) {
                if (item == null)
                    continue;
                String v = String.valueOf(item).trim();
                if (!v.isEmpty())
                    list.add(v);
            }
            return list.toArray(new String[0]);
        }
        if (value.getClass().isArray()) {
            int len = Array.getLength(value);
            ArrayList<String> list = new ArrayList<>();
            for (int i = 0; i < len; i++) {
                Object item = Array.get(value, i);
                if (item == null)
                    continue;
                String v = String.valueOf(item).trim();
                if (!v.isEmpty())
                    list.add(v);
            }
            return list.toArray(new String[0]);
        }
        String v = String.valueOf(value).trim();
        return v.isEmpty() ? new String[0] : new String[]{v};
    }

    @SuppressWarnings("unchecked")
    private HashSet<String> policyStringSet(HashMap<String, Object> policy, String key) {
        Object value = policy == null ? null : policy.get(key);
        if (value == null)
            return null;
        if (value instanceof HashSet)
            return (HashSet<String>) value;
        return toPolicyStringSet(value);
    }

    private String[] policyStringArray(HashMap<String, Object> policy, String key) {
        Object value = policy == null ? null : policy.get(key);
        if (value == null)
            return null;
        if (value instanceof String[])
            return (String[]) value;
        return toPolicyStringArray(value);
    }

    // ======================== 配置加载 ========================

    @Override
    protected Object setConfig() {
        String configDir = moduleFactory != null ? moduleFactory.getConfigDir() : "";
        myConfig config = new myConfig(configFile, configDir);
        mconfig = config;
        Object parsed = super.setConfig();
        if (parsed == null) {
            // 配置文件缺失/解析失败：基类已按"配置不可用"处理（解析失败时 mconfig 置空），
            // 不能继续读同一个半截 config 填表；同时清空旧表，避免 reload 后已删除的鉴权段沿用上次内容
            authModules = new ConcurrentHashMap<>();
            policies = new ConcurrentHashMap<>();
            authMsgids = new ConcurrentHashMap<>();
            authTags = null;
            return null;
        }
        // 新配置中缺失的段一律按空表重置：旧实现 if (x != null) 才替换，删掉
        // <policies>/<authModules>/<authMsgids> 段后旧表原样残留，reConfig 会把已删策略重新编译生效
        authModules = toCHM(config.getAuthModules());
        policies = toCHM(config.getPolicies());
        authMsgids = toCHM(config.getAuthMsgids());
        // authTags 缺失时保持 null（旧语义：无标签规则）
        Map configAuthTags = config.getAuthTags();
        authTags = configAuthTags != null ? toCHM(configAuthTags) : null;
        return parsed;
    }

    @SuppressWarnings("unchecked")
    private static <V> ConcurrentHashMap<String, HashMap<String, V>> toCHM(Map src) {
        ConcurrentHashMap<String, HashMap<String, V>> table = new ConcurrentHashMap<>();
        if (src != null) {
            for (Object o : src.entrySet()) {
                Map.Entry e = (Map.Entry) o;
                if (e.getKey() != null && e.getValue() != null)
                    table.put(String.valueOf(e.getKey()), (HashMap<String, V>) e.getValue());
            }
        }
        return table;
    }

    protected HashMap<String, Object> getPolicies(String policy) {
        if (policy == null || policiesSet == null)
            return null;
        return policiesSet.get(policy);
    }

    // ======================== 消息分发 ========================

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = null;
        switch (msg.getAction()) {
            case AUTH_AUTHINURLMAP:
                returnMsg = authInUrlMap(fromWho, msg);
                break;
            case AUTH_AUTHINMODULE:
                returnMsg = authInModule(fromWho, msg);
                break;
            case AUTH_AUTHTAG:
                returnMsg = authTag(fromWho, msg);
                break;
            case AUTH_AUTHFORMODULE:
                returnMsg = authForModule(fromWho, msg);
                break;
            case AUTH_SETPOLICY:
            case "setPolicy":
                setProliy(fromWho, msg);
                break;
            case AUTH_DELETEPOLICY:
            case "deletePolicy":
                deleteProliy(fromWho, msg);
                break;
            case AUTH_GETPOLICY:
            case "getPolicy":
                returnMsg = getProliy(fromWho, msg);
                break;
            case "addPolicy":
            case "addProliy":
                addProliy(fromWho, msg);
                break;
            case "deny":
                deny(fromWho, msg);
                break;
            default:
        }
        return returnMsg;
    }

    // ======================== 运行时策略管理 ========================

    private void deny(Object fromWho, TLMsg msg) {
        String content = "no auth";
        TLMsg emsg = createMsg().setAction(OUTINTERFACE_PUTCONTENTTOUSER).setParam(CLIENT_P_CONTENT, content)
                .setSystemParam(IGNOREMODULEISNULL, true);   // directOutInterface 是 Web 可选模块
        TLMsg r = putMsg(M_DIRECTOUTNTERFACE, emsg);
        if (r != null && Boolean.FALSE.equals(r.getParam(IGNOREMODULEISNULL)))
            putLog("directOutInterface not configured, deny content not sent", LogLevel.WARN, "deny");
    }

    private void deleteProliy(Object fromWho, TLMsg msg) {
        String policyName = (String) msg.getParam(AUTH_P_POLICYNAME);
        if (policyName == null || policyName.isEmpty())
            return;
        policies.remove(policyName);
        policiesSet.remove(policyName);
    }

    /** BugFix: 返回防御性拷贝，避免暴露内部可变状态 */
    private TLMsg getProliy(Object fromWho, TLMsg msg) {
        String policyName = (String) msg.getParam(AUTH_P_POLICYNAME);
        if (policyName == null || policyName.isEmpty()) {
            if (policies != null)
                return createMsg().addMap(new HashMap<>(policies));
            return createMsg().addMap(new HashMap<>());
        }
        HashMap<String, String> policy = policies.get(policyName);
        if (policy != null)
            return createMsg().addMap(new HashMap<>(policy));
        return createMsg().addMap(new HashMap<>(policies));
    }

    /** BugFix: 添加 instanceof 类型检查 */
    private void setProliy(Object fromWho, TLMsg msg) {
        String policyName = (String) msg.getParam(AUTH_P_POLICYNAME);
        if (policyName == null || policyName.isEmpty())
            return;
        Object policyValue = msg.getParam(AUTH_P_POLICYVALUE);
        if (!(policyValue instanceof HashMap)) {
            putLog("setProliy: policyValue is not a HashMap, got "
                    + (policyValue != null ? policyValue.getClass().getName() : "null"), LogLevel.WARN, "auth");
            return;
        }
        HashMap<String, String> policy = (HashMap<String, String>) policyValue;
        policies.put(policyName, policy);
        compilePolicyInto(policyName);
    }

    private void addProliy(Object fromWho, TLMsg msg) {
        String policyName = (String) msg.getParam(AUTH_P_POLICYNAME);
        if (policyName == null || policyName.isEmpty())
            return;
        Object policyUnit = msg.getParam(AUTH_P_POLICYVALUE);
        if (policyUnit instanceof Map) {
            HashMap<String, String> policy = policies.get(policyName);
            if (policy == null)
                policies.put(policyName, (HashMap<String, String>) policyUnit);
            else
                policy.putAll((Map<? extends String, ? extends String>) policyUnit);
            compilePolicyInto(policyName);
        }
    }

    // ======================== 认证入口 ========================

    /**
     * 基于 tag 的认证检查。policy 可从消息中直接传入，或通过 tag 名查找。
     */
    @SuppressWarnings("unchecked")
    protected TLMsg authTag(Object fromWho, TLMsg msg) {
        String policyName = null;
        Object policyObj = msg.getParam(AUTH_P_POLICY);
        HashMap<String, Object> policy = null;
        if (policyObj instanceof Map) {
            // 消息传入的策略只接受 Map；字符串等类型按无效策略拒绝，不能 CCE 打停应用。
            // 原始 Map 的值可能是 String/List，必须按 policyToSet 同一口径归一化，
            // 否则 checkPolicy 强转 HashSet/String[] 会 ClassCastException。
            policy = normalizePolicy((Map<?, ?>) policyObj);
        } else if (policyObj != null) {
            return createMsg()
                    .setSystemParam(MODULE_DONEXTMSG, false)
                    .setParam("resultFrom", "auth")
                    .setParam("denyType", "policy")
                    .setParam("denyValue", "invalid policy type");
        }
        if (policy == null) {
            policyName = TLDataUtils.parseString(msg.getParam(AUTH_P_POLICYNAME), null);
            if (policyName == null || policyName.isEmpty()) {
                String tag = TLDataUtils.parseString(msg.getParam(AUTH_P_TAG), null);
                policyName = getPolicyNameByTag(tag);
            }
            policy = getPolicies(policyName);
        }
        if (policy == null) {
            sendAudit("deny", new String[]{"policy", "no policy"},
                    null, "authTag", null, policyName, msg);
            if (auditModule == null || auditModule.isEmpty()) {
                StringBuilder logBuffer = new StringBuilder().append("没有对应认证策略:")
                        .append(AUTH_P_POLICYNAME).append(TLDataUtils.parseString(msg.getParam(AUTH_P_POLICYNAME), ""))
                        .append(AUTH_P_TAG).append(TLDataUtils.parseString(msg.getParam(AUTH_P_TAG), ""));
                putLog(logBuffer.toString(), LogLevel.ERROR, "auth");
            }
            return createMsg()
                    .setSystemParam(MODULE_DONEXTMSG, false)
                    .setParam("resultFrom", "auth")
                    .setParam("denyType", "policy")
                    .setParam("denyValue", "no policy");
        }
        if (policy.isEmpty()) {
            sendAudit("pass", null, null, "authTag", null, policyName, msg);
            return null;
        }
        String[] policyResult = checkPolicy(policy, msg);
        if (policyResult != null) {
            sendAudit("deny", policyResult, null, "authTag", null, policyName, msg);
            if (auditModule == null || auditModule.isEmpty()) {
                String checkModule = fromWho instanceof IObject ? ((IObject) fromWho).getName() : String.valueOf(fromWho);
                StringBuilder logBuffer = new StringBuilder().append("模块: ").append(checkModule)
                        .append(AUTH_P_POLICYNAME).append(TLDataUtils.parseString(msg.getParam(AUTH_P_POLICYNAME), ""))
                        .append(AUTH_P_TAG).append(TLDataUtils.parseString(msg.getParam(AUTH_P_TAG), ""));
                logBuffer.append("访问拒绝");
                putLog(logBuffer.toString(), LogLevel.DEBUG, "auth");
            }
            String denyMsgId = getDenyMsg(null, null, TLDataUtils.parseString(msg.getParam(AUTH_P_TAG), null), policy);
            if (denyMsgId != null && !denyMsgId.isEmpty())
                putMsg(this, createMsg().setMsgId(denyMsgId).setParam("type", policyResult[0])
                        .setParam("value", policyResult[1]));
            return createMsg()
                    .setSystemParam(MODULE_DONEXTMSG, false)
                    .setParam("resultFrom", "auth")
                    .setParam("denyType", policyResult[0])
                    .setParam("denyValue", policyResult.length > 1 ? policyResult[1] : "");
        }
        sendAudit("pass", null, null, "authTag", null, policyName, msg);
        return null;
    }

    /**
     * 跨模块认证。调用方显式指定 checkModule，msg 本身携带用户状态和 checkAction。
     * 不依赖 DOWITHMSG 包装——所有信息直接在 msg 参数上。
     */
    protected TLMsg authForModule(Object fromWho, TLMsg msg) {
        String checkModule = (String) msg.getParam("checkModule");
        if (checkModule == null || checkModule.isEmpty())
            return createMsg()
                    .setSystemParam(MODULE_DONEXTMSG, false)
                    .setParam("resultFrom", "auth")
                    .setParam("denyType", "auth")
                    .setParam("denyValue", "missing checkModule");
        // 优先用显式 checkAction，否则用 msg 自带 action
        String checkAction = (String) msg.getParam("checkAction");
        if (checkAction != null && !checkAction.isEmpty())
            return auth(checkModule, checkAction, null, msg);
        return authForMsg(checkModule, msg);
    }

    /**
     * 模块级认证（beforeMsgTable 钩子）。
     * 被检查模块 = 调用方名称；被检查消息 = DOWITHMSG。
     * 用户状态从被检查的业务消息 dmsg 中获取。
     */
    protected TLMsg authInModule(Object fromWho, TLMsg msg) {
        TLMsg dmsg = (TLMsg) msg.getSystemParam(DOWITHMSG);
        if (dmsg == null)
            return createMsg().setSystemParam(MODULE_DONEXTMSG, false);
        String checkModule = ((IObject) fromWho).getName();
        return authForMsg(checkModule, dmsg);
    }

    /**
     * URL 映射级认证（beforeMsgTable 钩子）。
     * 被检查模块 = dmsg.getDestination()；被检查消息 = DOWITHMSG → msgNameForCheck。
     * 用户状态从被检查的业务消息 dmsg 中获取。
     *
     * BugFix: 添加 doWithmsg null 守卫
     */
    protected TLMsg authInUrlMap(Object fromWho, TLMsg msg) {
        TLMsg doWithmsg = (TLMsg) msg.getSystemParam(DOWITHMSG);
        if (doWithmsg == null)
            return createMsg().setSystemParam(MODULE_DONEXTMSG, false);
        TLMsg dmsg = (TLMsg) doWithmsg.getParam(msgNameForCheck);
        if (dmsg == null)
            return createMsg().setSystemParam(MODULE_DONEXTMSG, false);
        String checkModule = dmsg.getDestination();
        return authForMsg(checkModule, dmsg);
    }

    /**
     * 从业务消息中提取策略查找信息和用户状态。
     *
     * @param checkModule 被检查的模块名
     * @param dmsg        被检查的业务消息（携带 action/msgid 用于策略查找，以及 userid/role/group/clientIP 用户状态）
     */
    protected TLMsg authForMsg(String checkModule, TLMsg dmsg) {
        String checkAction = dmsg.getAction();
        String checkMsgid = dmsg.getMsgId();
        return auth(checkModule, checkAction, checkMsgid, dmsg);
    }

    /**
     * 核心认证逻辑：查找策略 → 评估策略。
     *
     * @param checkModule 被检查模块名
     * @param checkAction 被检查动作
     * @param checkMsgid  被检查消息 ID
     * @param dmsg        被检查的业务消息（携带用户状态）
     */
    protected TLMsg auth(String checkModule, String checkAction, String checkMsgid, TLMsg dmsg) {
        String policyName;
        if (checkModule != null && !checkModule.isEmpty())
            policyName = getPolicyNameByModule(checkModule, checkAction);
        else {
            if (checkMsgid != null && !checkMsgid.isEmpty())
                policyName = getPolicyNameByMsgid(checkMsgid);
            else
                policyName = defaultPolicy;
        }
        HashMap<String, Object> policy = getPolicies(policyName);
        if (policy == null) {
            sendAudit("deny", new String[]{"policy", "no policy"},
                    checkModule, checkAction, checkMsgid, policyName, dmsg);
            if (auditModule == null || auditModule.isEmpty()) {
                StringBuilder logBuffer = new StringBuilder();
                logBuffer.append("没有对应认证策略:模块: ").append(checkModule).append("动作:").append(checkAction)
                        .append("认证策略:").append(policyName);
                putLog(logBuffer.toString(), LogLevel.ERROR, "auth");
            }
            return createMsg()
                    .setSystemParam(MODULE_DONEXTMSG, false)
                    .setParam("resultFrom", "auth")
                    .setParam("denyType", "policy")
                    .setParam("denyValue", "no policy");
        }
        if (policy.isEmpty()) {
            sendAudit("pass", null, checkModule, checkAction, checkMsgid, policyName, dmsg);
            return null;
        }
        String[] policyResult = checkPolicy(policy, dmsg);
        if (policyResult != null) {
            sendAudit("deny", policyResult, checkModule, checkAction, checkMsgid, policyName, dmsg);
            if (auditModule == null || auditModule.isEmpty()) {
                StringBuilder logBuffer = new StringBuilder().append("模块: ").append(checkModule).append("动作:")
                        .append(checkAction).append("访问拒绝");
                putLog(logBuffer.toString(), LogLevel.WARN, "auth");
            }
            String denyMsgId = getDenyMsg(checkModule, checkMsgid, null, policy);
            if (denyMsgId != null && !denyMsgId.isEmpty())
                putMsg(this, createMsg().setMsgId(denyMsgId).setParam("type", policyResult[0])
                        .setParam("value", policyResult[1]));
            return createMsg()
                    .setSystemParam(MODULE_DONEXTMSG, false)
                    .setParam("resultFrom", "auth")
                    .setParam("denyType", policyResult[0])
                    .setParam("denyValue", policyResult.length > 1 ? policyResult[1] : "");
        }
        sendAudit("pass", null, checkModule, checkAction, checkMsgid, policyName, dmsg);
        return null;
    }

    // ======================== 用户状态解析 ========================

    /**
     * 从被检查的业务消息中解析用户状态（userid, role, group, tokenExpire）。
     * 仅从消息参数中直接读取，不依赖外部模块。
     *
     * @param stateMsg 携带用户状态的消息（authInModule/authInUrlMap 为 dmsg，authTag 为 msg）
     * @return 包含用户状态的 TLMsg，或 null
     */
    protected TLMsg resolveUserState(TLMsg stateMsg) {
        if (stateMsg != null && (stateMsg.getParam(USER_P_USERID) != null
                || stateMsg.getParam(USER_P_ROLE) != null)) {
            return stateMsg;
        }
        return null;
    }

    // ======================== 策略名解析 ========================

    protected String getPolicyNameByMsgid(String checkMsgid) {
        String msgPolicy = "MSGID:" + checkMsgid;
        Map policyMap = getPolicies(msgPolicy);
        if (policyMap != null)
            return msgPolicy;
        if (authMsgids == null || authMsgids.isEmpty())
            return defaultPolicy;
        HashMap<String, String> moduleHash = authMsgids.get(checkMsgid);
        if (moduleHash == null)
            return defaultPolicy;
        String policy = moduleHash.get("policy");
        if (policy == null || policy.isEmpty())
            policy = defaultPolicy;
        return policy;
    }

    protected String getPolicyNameByTag(String tag) {
        String tagPolicy = "TAG:" + tag;
        Map policyMap = getPolicies(tagPolicy);
        if (policyMap != null)
            return tagPolicy;
        if (authTags == null || authTags.isEmpty())
            return defaultPolicy;
        HashMap<String, String> moduleHash = authTags.get(tag);
        if (moduleHash == null)
            return defaultPolicy;
        String policy = moduleHash.get("policy");
        if (policy == null || policy.isEmpty())
            policy = defaultPolicy;
        return policy;
    }

    protected String getPolicyNameByModule(String checkModule, String checkAction) {
        String actionPolicy = checkModule + ":" + checkAction;
        Map policyMap = getPolicies(actionPolicy);
        if (policyMap != null)
            return actionPolicy;
        if (authModules == null || authModules.isEmpty())
            return defaultPolicy;
        HashMap<String, String> moduleHash = authModules.get(checkModule);
        if (moduleHash == null)
            return defaultPolicy;
        String policy = moduleHash.get(checkAction);
        if (policy == null || policy.isEmpty()) {
            policy = moduleHash.get("defaultPolicy");
            if (policy == null)
                policy = defaultPolicy;
        }
        return policy;
    }

    protected String getDenyMsg(String checkModule, String checkMsgid, String tag, HashMap<String, Object> policy) {
        String denyMsgId = policy == null ? null : TLDataUtils.parseString(policy.get("denyMsg"), null);
        if (denyMsgId != null && !denyMsgId.isEmpty())
            return denyMsgId;
        if (checkModule != null && authModules != null) {
            HashMap<String, String> moduleHash = authModules.get(checkModule);
            if (moduleHash != null)
                denyMsgId = moduleHash.get("denyMsg");
        } else if (checkMsgid != null && authMsgids != null) {
            HashMap<String, String> msgidHash = authMsgids.get(checkMsgid);
            if (msgidHash != null)
                denyMsgId = msgidHash.get("denyMsg");
        } else if (tag != null && authTags != null) {
            HashMap<String, String> msgidHash = authTags.get(tag);
            if (msgidHash != null)
                denyMsgId = msgidHash.get("denyMsg");
        }
        if (denyMsgId == null || denyMsgId.isEmpty())
            denyMsgId = defaultDenyMsg;
        return denyMsgId;
    }

    // ======================== 策略评估引擎 ========================

    /**
     * 策略评估核心。按顺序检查各规则，任一拒绝即返回拒绝原因。
     * <p>
     * 检查顺序（BugFix: 超级用户提前）：
     * sameAs → superUser → superRole → ip → user → role → group → refusedUserMsg
     * </p>
     *
     * @param policy  编译后的策略 Map
     * @param stateMsg 携带用户状态的消息（dmsg 或 authTag 的 msg）
     * @return null = 通过；String[]{type, value} = 拒绝原因
     */
    protected String[] checkPolicy(HashMap<String, Object> policy, TLMsg stateMsg) {
        return checkPolicy(policy, stateMsg, new HashSet<>());
    }

    private String[] checkPolicy(HashMap<String, Object> policy, TLMsg stateMsg, Set<String> sameAsChain) {
        // 0. 策略编译失败（parent 成环/缺失等）：拒绝访问（fail-closed）
        Object compileError = policy.get(POLICY_COMPILE_ERROR);
        if (compileError != null)
            return new String[]{"policy", "invalid policy: " + compileError};
        // 1. sameAs 递归（带环检测：A.sameAs=B、B.sameAs=A 会无限递归到 StackOverflow）
        String sameAsPolicyName = (String) policy.get("sameAs");
        if (sameAsPolicyName != null && !sameAsPolicyName.isEmpty()) {
            if (!sameAsChain.add(sameAsPolicyName)) {
                putLog("policy sameAs cycle detected at: " + sameAsPolicyName, LogLevel.ERROR, "auth");
                return new String[]{"policy", "sameAs cycle"};
            }
            HashMap<String, Object> sameAsPolicy = getPolicies(sameAsPolicyName);
            if (sameAsPolicy == null)
                return new String[]{"policy", "no exit"};
            if (sameAsPolicy.isEmpty())
                return null;
            return checkPolicy(sameAsPolicy, stateMsg, sameAsChain);
        }

        // BugFix: 延迟加载 — 只在需要时才获取用户状态
        TLMsg userStateMsg = null;

        // 2. 超级用户绕过（BugFix: 提前到 IP/Token 之前）
        if (defaultSuperUser != null) {
            userStateMsg = resolveUserState(stateMsg);
            if (userStateMsg != null && userStateMsg.getParam(USER_P_USERID) != null) {
                // 消息参数可能来自 JSON（数字 userid 等），强转 String 会 CCE → 框架异常路径
                // 在无 handler 时 shutdown(-1)，即认证模块自己把应用打停
                String userid = TLDataUtils.parseString(userStateMsg.getParam(USER_P_USERID), null);
                if (userid != null && userid.equals(defaultSuperUser))
                    return null;
            }
        }

        // 3. 超级角色绕过
        if (defaultSuperRole != null) {
            if (userStateMsg == null)
                userStateMsg = resolveUserState(stateMsg);
            if (userStateMsg != null && userStateMsg.getParam(USER_P_ROLE) != null) {
                List<String> userRoles = toRoleList(userStateMsg.getParam(USER_P_ROLE));
                if (userRoles != null && userRoles.contains(defaultSuperRole))
                    return null;
            }
        }

        // 4. IP 检查
        String[] ipPolicy = policyStringArray(policy, "ip");
        if (ipPolicy != null && ipPolicy.length > 0) {
            boolean ipAllPass = false;
            for (int i = 0; i < ipPolicy.length; i++) {
                if (ipPolicy[i].trim().equals("*")) {
                    ipAllPass = true;
                    break;
                }
            }
            if (!ipAllPass) {
                String policyResult = checkIP(ipPolicy, stateMsg);
                if (policyResult != null)
                    return new String[]{"ip", policyResult};
            }
        }

        // 5. 用户检查（支持 !userid 否定）
        HashSet<String> userPolicy = policyStringSet(policy, "user");
        if (userPolicy != null && !userPolicy.isEmpty()) {
            if (userStateMsg == null)
                userStateMsg = resolveUserState(stateMsg);
            String userid = null;
            if (userStateMsg != null && userStateMsg.getParam(USER_P_USERID) != null)
                userid = TLDataUtils.parseString(userStateMsg.getParam(USER_P_USERID), null);
            if (userid == null)
                return new String[]{"user", ""};
            // 先检查否定: !userid 命中则拒绝
            if (userPolicy.contains("!" + userid))
                return new String[]{"user", userid};
            // 正向匹配。命中后继续下沉检查 role/group —— policy 各维度是 AND 关系
            // （配置注释：所有规则 AND 关系，不配的维度跳过）。此处提前 return null
            // 会让"具体 user + role/group"组合退化成 OR，按配置意图属越权。
            if (!userPolicy.contains(userid) && !userPolicy.contains("*"))
                return new String[]{"user", userid};
        }

        // 6. 角色检查（支持 !role 否定）
        HashSet<String> rolePolicy = policyStringSet(policy, "role");
        if (rolePolicy != null && !rolePolicy.isEmpty()) {
            if (userStateMsg == null)
                userStateMsg = resolveUserState(stateMsg);
            List<String> userRoles = userStateMsg == null ? null : toRoleList(userStateMsg.getParam(USER_P_ROLE));
            if (userRoles == null) {
                // 无角色：策略显式放行 guest 且未否定 → role 维度通过，**继续下沉检查 group**。
                // 不能 return null：policy 各维度是 AND（同 user 维度），提前返回会让
                // "role=guest + group=xxx" 组合退化成 OR，group 白名单被完全跳过（越权）。
                if (!rolePolicy.contains(USER_V_ROLE_GUEST)
                        || rolePolicy.contains("!" + USER_V_ROLE_GUEST))
                    return new String[]{"role", USER_V_ROLE_GUEST};
            } else {
                // 先检查否定: !role 命中则拒绝
                for (int i = 0; i < userRoles.size(); i++) {
                    if (rolePolicy.contains("!" + userRoles.get(i)))
                        return new String[]{"role", (String) userRoles.get(i)};
                }
                // 正向匹配
                boolean result = false;
                for (int i = 0; i < userRoles.size(); i++) {
                    if (rolePolicy.contains(userRoles.get(i))) {
                        result = true;
                        break;
                    }
                }
                if (!result)
                    return new String[]{"role", userRoles.toString()};
            }
        }

        // 7. 分组检查（支持 !group 否定）
        HashSet<String> groupPolicy = policyStringSet(policy, "group");
        if (groupPolicy != null && !groupPolicy.isEmpty()) {
            if (userStateMsg == null)
                userStateMsg = resolveUserState(stateMsg);
            String userGroup = null;
            if (userStateMsg != null)
                userGroup = TLDataUtils.parseString(userStateMsg.getParam(USER_P_GROUP), null);
            if (userGroup == null)
                return new String[]{"group", ""};
            // 先检查否定: !group 命中则拒绝
            if (groupPolicy.contains("!" + userGroup))
                return new String[]{"group", userGroup};
            // 正向匹配
            if (!groupPolicy.contains("*") && !groupPolicy.contains(userGroup))
                return new String[]{"group", userGroup};
        }

        // 8. 拒绝用户检查
        Object refusedUserObj = policy.get("refusedUserMsg");
        String refusedUserMsg = refusedUserObj == null ? null : String.valueOf(refusedUserObj);
        if (refusedUserMsg != null) refusedUserMsg = refusedUserMsg.trim();
        if (refusedUserMsg != null && !refusedUserMsg.isEmpty()) {
            if (userStateMsg == null)
                userStateMsg = resolveUserState(stateMsg);
            String userid = null;
            if (userStateMsg != null && userStateMsg.getParam(USER_P_USERID) != null)
                userid = TLDataUtils.parseString(userStateMsg.getParam(USER_P_USERID), null);
            if (userid == null)
                return new String[]{"user", ""};
            String policyResult = checkRefusedUser(refusedUserMsg, userid);
            if (policyResult != null)
                return new String[]{"user", policyResult};
        }

        return null;
    }

    // ======================== 审计 ========================

    /**
     * 发送审计事件到配置的审计模块。审计关闭或未配置 auditModule 时跳过。
     */
    protected void sendAudit(String result, String[] denyInfo,
                             String checkModule, String checkAction, String checkMsgid,
                             String policyName, TLMsg stateMsg) {
        if (auditModule == null || auditModule.isEmpty())
            return;
        TLMsg auditMsg = createMsg()
                .setAction("authAudit")
                .setParam("result", result)
                .setParam("checkModule", checkModule)
                .setParam("checkAction", checkAction)
                .setParam("checkMsgid", checkMsgid)
                .setParam("policyName", policyName)
                .setParam("timestamp", System.currentTimeMillis());
        if (denyInfo != null) {
            auditMsg.setParam("denyType", denyInfo[0]);
            auditMsg.setParam("denyValue", denyInfo[1]);
        }
        if (stateMsg != null) {
            Object v = stateMsg.getParam(USER_P_USERID);
            if (v != null) auditMsg.setParam(USER_P_USERID, v);
            v = stateMsg.getParam(USER_P_ROLE);
            if (v != null) auditMsg.setParam(USER_P_ROLE, v);
            v = stateMsg.getParam(USER_P_GROUP);
            if (v != null) auditMsg.setParam(USER_P_GROUP, v);
            v = stateMsg.getParam(AUTH_P_CLIENTIP);
            if (v != null) auditMsg.setParam(AUTH_P_CLIENTIP, v);
        }
        // 审计是可选项：配置了名字但模块缺失时只降级，不能把整个认证链路 shutdown(-1)
        auditMsg.setSystemParam(IGNOREMODULEISNULL, true);
        putMsg(auditModule, auditMsg);
    }

    // ======================== 辅助检查 ========================

    protected String checkRefusedUser(String refusedUserMsg, String userid) {
        // 路由缺失（msgId 未在 msgTable 配置 / msglist 为空）时 checkMsgId 返回 null，
        // 旧实现会把它当作"通过"→黑名单静默失效；此处缺路由按 fail-closed 拒绝并告警。
        Object entryObj = msgTable == null ? null : msgTable.get(refusedUserMsg);
        boolean hasRoute = entryObj instanceof Map
                && ((Map<?, ?>) entryObj).get("msglist") instanceof List
                && !((List<?>) ((Map<?, ?>) entryObj).get("msglist")).isEmpty();
        if (!hasRoute) {
            putLog("refusedUserMsg 未配置 msgTable 路由: " + refusedUserMsg
                    + "，拒绝用户检查 fail-closed 拒绝 userid=" + userid, LogLevel.ERROR, "auth");
            return userid;
        }
        TLMsg rmsg = createMsg().setMsgId(refusedUserMsg).setParam("userid", userid);
        TLMsg resultMsg = getMsg(this, rmsg);
        if (resultMsg != null)
            return userid;
        else
            return null;
    }

    /**
     * IP 白名单检查。
     * <p>
     * 优先从 stateMsg 中获取 clientIP；若未提供，尝试通过反射从 servletRequest 模块
     * 获取（兼容 Web 环境，无编译期 Servlet API 依赖）。
     * </p>
     *
     * @param iptables IP 策略数组（支持 * 前缀通配）
     * @param stateMsg 携带用户状态的消息（可能携带 clientIP 参数）
     * @return null = 通过；否则返回实际 IP 字符串
     */
    protected String checkIP(String[] iptables, TLMsg stateMsg) {
        String ip = null;

        // 优先：从消息中直接获取 clientIP
        if (stateMsg != null) {
            ip = TLDataUtils.parseString(stateMsg.getParam(AUTH_P_CLIENTIP), null);
        }

        // 回退：通过反射从 servletRequest 模块获取（兼容 Web 环境）
        if (ip == null) {
            try {
                // 与 servletutils TLRequestContext.mapKey() 同一 key 规则：存活线程 ID 唯一，
                // 避免同名线程互相覆盖；core 不依赖 servletutils，这里直接按同一约定计算
                String requestKey = String.valueOf(Thread.currentThread().getId());
                Map<String, Object> requestMap = (Map<String, Object>) getModuleInFactory("servletRequest");
                if (requestMap != null) {
                    Object request = requestMap.get(requestKey);
                    if (request != null) {
                        ip = (String) request.getClass().getMethod("getRemoteAddr").invoke(request);
                    }
                }
            } catch (Exception ignored) {
                // 非 Web 环境或无 servletRequest 模块，忽略
            }
        }

        if (ip == null || ip.isEmpty())
            return "no ip";

        // IP 匹配逻辑
        for (int i = 0; i < iptables.length; i++) {
            int index = iptables[i].trim().indexOf("*");
            if (index < 0) {
                if (iptables[i].trim().equals(ip))
                    return null;
            } else {
                String subiptable = index > 0 ? iptables[i].substring(0, index) : "";
                String subip = index > 0 && ip.length() >= index ? ip.substring(0, index) : "";
                if (subiptable.equals(subip))
                    return null;
            }
        }
        return ip;
    }

    // ======================== 配置内部类 ========================

    public static class myConfig extends TLModuleConfig {
        protected HashMap<String, HashMap<String, String>> authModules;
        protected HashMap<String, HashMap<String, String>> policies;
        protected HashMap<String, HashMap<String, String>> authMsgids;
        protected HashMap<String, HashMap<String, String>> authTags;

        public myConfig(String configFile, String configDir) {
            super(configFile, configDir);
        }

        public myConfig() {
        }

        public HashMap getAuthModules() {
            return authModules;
        }

        public HashMap getPolicies() {
            return policies;
        }

        public HashMap getAuthMsgids() {
            return authMsgids;
        }

        public HashMap getAuthTags() {
            return authTags;
        }

        protected void myConfig(XmlPullParser xpp) {
            super.myConfig(xpp);
            try {
                if (xpp.getName().equals("authModules")) {
                    authModules = getHashMap(xpp, "authModules", "module");
                }
                if (xpp.getName().equals("authMsgids")) {
                    authMsgids = getHashMap(xpp, "authMsgids", "msgid");
                }
                if (xpp.getName().equals("authTags")) {
                    authTags = getHashMap(xpp, "authTags", "tag");
                }
                if (xpp.getName().equals("policies")) {
                    policies = getHashMap(xpp, "policies", "policy");
                }
            } catch (Throwable t) {
                putLog("TLAuthModule config parse error:" + t.toString(), LogLevel.WARN);
            }
        }
    }

    /**
     * role 归一化：用户侧可能给 List / Set / 数组 / 字符串（分号或逗号分隔），
     * 策略侧 policyToSet 统一转的是 HashSet，两侧不对称会对不上（或直接 CCE）。
     * 无法识别的类型返回 null，调用方按"无角色"处理。
     */
    private static List<String> toRoleList(Object v) {
        if (v == null)
            return null;
        List<String> roles = new ArrayList<>();
        if (v instanceof Collection) {
            for (Object o : (Collection<?>) v)
                if (o != null && !String.valueOf(o).trim().isEmpty())
                    roles.add(String.valueOf(o).trim());
            return roles;
        }
        if (v instanceof String[]) {
            for (String s : (String[]) v)
                if (s != null && !s.trim().isEmpty())
                    roles.add(s.trim());
            return roles;
        }
        if (v instanceof String) {
            for (String s : ((String) v).split("[;,，；]"))
                if (!s.trim().isEmpty())
                    roles.add(s.trim());
            return roles;
        }
        return null;
    }
}
