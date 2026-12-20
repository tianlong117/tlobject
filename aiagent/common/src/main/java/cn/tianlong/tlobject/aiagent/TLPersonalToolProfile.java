package cn.tianlong.tlobject.aiagent;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一轮对话使用的不可变工具集视图：给 LLM 的函数定义 + 允许的公共函数名 +
 * 个人工具绑定（函数名 → 适配器/资产身份）。由多用户工具管理器编译与解析，
 * 通用 TLToolManager / TLToolExecutor 不感知本类型。
 */
public class TLPersonalToolProfile implements Serializable {
    private static final long serialVersionUID = 1L;

    public final String userId;
    public final String agentName;
    public final long compiledAt;
    private final List<TLFunctionDefinition> definitions;
    private final Map<String, TLPersonalToolBinding> personalBindings;
    private final Set<String> allowedPublicFunctions;
    /** 公共工具注册中心借用来的必选公共工具（个人 Agent 自动继承，无需写入声明工具列表） */
    private final Set<String> borrowedPublicFunctions;

    public TLPersonalToolProfile(String userId, String agentName,
                                 List<TLFunctionDefinition> definitions,
                                 Map<String, TLPersonalToolBinding> personalBindings,
                                 Set<String> allowedPublicFunctions) {
        this(userId, agentName, definitions, personalBindings, allowedPublicFunctions, null);
    }

    public TLPersonalToolProfile(String userId, String agentName,
                                 List<TLFunctionDefinition> definitions,
                                 Map<String, TLPersonalToolBinding> personalBindings,
                                 Set<String> allowedPublicFunctions,
                                 Set<String> borrowedPublicFunctions) {
        this.userId = userId;
        this.agentName = agentName;
        this.compiledAt = System.currentTimeMillis();
        List<TLFunctionDefinition> defs = definitions == null
                ? new ArrayList<>() : new ArrayList<>(definitions);
        this.definitions = Collections.unmodifiableList(defs);
        Map<String, TLPersonalToolBinding> map = new LinkedHashMap<>();
        if (personalBindings != null) map.putAll(personalBindings);
        this.personalBindings = Collections.unmodifiableMap(map);
        Set<String> pub = new LinkedHashSet<>();
        if (allowedPublicFunctions != null) pub.addAll(allowedPublicFunctions);
        this.allowedPublicFunctions = Collections.unmodifiableSet(pub);
        Set<String> borrowed = new LinkedHashSet<>();
        if (borrowedPublicFunctions != null) borrowed.addAll(borrowedPublicFunctions);
        this.borrowedPublicFunctions = Collections.unmodifiableSet(borrowed);
    }

    public List<TLFunctionDefinition> getDefinitions() {
        return definitions;
    }

    /** 个人工具绑定（仅个人工具；公共工具走通用工具管理器解析）。 */
    public TLPersonalToolBinding getBinding(String functionName) {
        if (functionName == null) return null;
        return personalBindings.get(functionName);
    }

    public Map<String, TLPersonalToolBinding> getPersonalBindings() {
        return personalBindings;
    }

    public Set<String> getAllowedPublicFunctions() {
        return allowedPublicFunctions;
    }

    public boolean isPublicAllowed(String functionName) {
        return functionName != null && allowedPublicFunctions.contains(functionName);
    }

    public Set<String> getBorrowedPublicFunctions() {
        return borrowedPublicFunctions;
    }

    public boolean isToolAvailable(String functionName) {
        return isPublicAllowed(functionName) || personalBindings.containsKey(functionName);
    }

    /**
     * 收窄工具集：只保留 allowedFunctions 中列出的函数（公共与个人都按白名单保留）。
     * 用于个人 Agent（声明集合 ∩ 调用者生效集），结果保持原 definitions 顺序。
     */
    public TLPersonalToolProfile narrow(Set<String> allowedFunctions) {
        if (allowedFunctions == null || allowedFunctions.isEmpty())
            return new TLPersonalToolProfile(userId, agentName,
                    Collections.emptyList(), Collections.emptyMap(),
                    Collections.emptySet(), Collections.emptySet());
        List<TLFunctionDefinition> outDefs = new ArrayList<>();
        Set<String> keptPublic = new LinkedHashSet<>();
        Set<String> keptBorrowed = new LinkedHashSet<>();
        Map<String, TLPersonalToolBinding> keptPersonal = new LinkedHashMap<>();
        for (TLFunctionDefinition def : definitions) {
            if (def == null || def.getName() == null) continue;
            String fn = def.getName();
            if (!allowedFunctions.contains(fn) || !isToolAvailable(fn)) continue;
            outDefs.add(def);
            if (allowedPublicFunctions.contains(fn)) keptPublic.add(fn);
            if (borrowedPublicFunctions.contains(fn)) keptBorrowed.add(fn);
            TLPersonalToolBinding b = personalBindings.get(fn);
            if (b != null) keptPersonal.put(fn, b);
        }
        return new TLPersonalToolProfile(userId, agentName, outDefs, keptPersonal,
                keptPublic, keptBorrowed);
    }

    /** 去掉个人 Agent 自身类工具（防止个人 Agent 递归/互相递归），公共函数保留。 */
    public TLPersonalToolProfile withoutPersonalAgents() {
        List<TLFunctionDefinition> outDefs = new ArrayList<>();
        Map<String, TLPersonalToolBinding> keptPersonal = new LinkedHashMap<>();
        Set<String> keptNames = new LinkedHashSet<>();
        for (Map.Entry<String, TLPersonalToolBinding> e : personalBindings.entrySet()) {
            TLPersonalToolBinding b = e.getValue();
            if (b != null && TLPersonalToolBinding.KIND_AGENT.equals(b.kind)) continue;
            keptPersonal.put(e.getKey(), b);
            keptNames.add(e.getKey());
        }
        keptNames.addAll(allowedPublicFunctions);
        for (TLFunctionDefinition def : definitions) {
            if (def != null && def.getName() != null && keptNames.contains(def.getName()))
                outDefs.add(def);
        }
        return new TLPersonalToolProfile(userId, agentName, outDefs, keptPersonal,
                allowedPublicFunctions, borrowedPublicFunctions);
    }

    public int size() {
        return definitions.size();
    }
}
