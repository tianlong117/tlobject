package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.*;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.utils.TLDataUtils;
import org.xmlpull.v1.XmlPullParser;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 公共工具注册中心（工厂级单例）。
 *
 * <p>启动：由控制中心 &lt;startMsg&gt; 的 getModule 拉起；配置文件按模块命名约定
 * {@code {模块名}_config.xml}（默认 {@code publicToolRegistry_config.xml}，放 configDir 下），
 * 不存在或没有 &lt;skills&gt; 段 = 没有公共工具（不影响启动与 agent 运行）。</p>
 *
 * <p>职责：每个公共技能只实例化一份并持有；向各 agent 的 {@link TLToolManager} 提供
 * 函数定义（AGENT_GETFUNCTIONDEFS 合并）、公共函数条目（AGENT_RESOLVETOOLCALLS 解析时取用，
 * ToolTask 指向同一个共享实例）、热加载（reloadPublicTools / reloadConfig，原子替换 + version 递增，
 * 所有 agent 的 toolDefs 缓存靠 version 失效）。</p>
 *
 * <p>公共配置支持 &lt;skills&gt; 与 &lt;agents&gt; 段（与 agent 配置同语法；agent 条目为共享子 Agent 实例，
 * 如公共 fileAgent；其自身借用注册中心时由 TLToolManager 按 owner 身份隐藏自身条目防递归）；
 * 同名函数由 agent 本地配置优先（由 TLToolManager 合并时跳过，不在本模块处理）。</p>
 */
public class TLPublicToolRegistry extends TLBaseModule implements TLAiAgentParamString {

    /** 一次加载/重载完成后对外发布的不可变快照（读写锁无关：volatile 整体替换） */
    private static final class Snapshot {
        final long version;
        final Map<String, TLToolManager.FunctionEntry> functions;
        final List<TLFunctionDefinition> definitions;
        final List<TLBaseModule> owned;

        Snapshot(long version, Map<String, TLToolManager.FunctionEntry> functions,
                 List<TLFunctionDefinition> definitions, List<TLBaseModule> owned) {
            this.version = version;
            this.functions = functions;
            this.definitions = definitions;
            this.owned = owned;
        }
    }

    private static Snapshot emptySnapshot(long version) {
        return new Snapshot(version, Collections.emptyMap(),
                Collections.emptyList(), Collections.emptyList());
    }

    private volatile Snapshot snapshot = emptySnapshot(0L);
    private final Object reloadLock = new Object();

    public TLPublicToolRegistry() { super(); }
    public TLPublicToolRegistry(String name) { super(name); }
    public TLPublicToolRegistry(String name, cn.tianlong.tlobject.base.TLObjectFactory factory) { super(name, factory); }

    @Override
    protected Object setConfig() {
        String dir = moduleFactory != null ? moduleFactory.getConfigDir() : "";
        myConfig config = new myConfig(configFile, dir);
        mconfig = config;
        super.setConfig();
        return mconfig;
    }

    @Override
    protected TLBaseModule init() {
        synchronized (reloadLock) {
            myConfig cfg = (mconfig instanceof myConfig) ? (myConfig) mconfig : null;
            Snapshot s = buildSnapshot(cfg, 1L);
            installSnapshot(s, snapshot);
        }
        return this;
    }

    // ======================== 对外查询 ========================

    public long getVersion() {
        return snapshot.version;
    }

    public List<TLFunctionDefinition> getDefinitions() {
        return snapshot.definitions;
    }

    public boolean hasFunction(String functionName) {
        if (functionName == null) return false;
        TLToolManager.FunctionEntry fe = snapshot.functions.get(functionName);
        return fe != null && fe.enabled;
    }

    TLToolManager.FunctionEntry getFunction(String functionName) {
        if (functionName == null) return null;
        TLToolManager.FunctionEntry fe = snapshot.functions.get(functionName);
        return fe != null && fe.enabled ? fe : null;
    }

    List<TLToolManager.FunctionEntry> getEntries() {
        return new ArrayList<>(snapshot.functions.values());
    }

    /** 按函数名或模块名查找（供 agent 侧 reload/unregister 保护判断）。 */
    TLToolManager.FunctionEntry findEntry(String nameOrModule) {
        if (nameOrModule == null) return null;
        TLToolManager.FunctionEntry fe = snapshot.functions.get(nameOrModule);
        if (fe != null) return fe;
        for (TLToolManager.FunctionEntry e : snapshot.functions.values()) {
            if (e.module != null && nameOrModule.equals(e.module.getName())) return e;
        }
        return null;
    }

    // ======================== 消息入口 ========================

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        if (msg == null || msg.getAction() == null) return null;
        switch (msg.getAction()) {
            case "reloadPublicTools":
                return reloadPublicTools();
            case "listPublicTools": {
                List<String> names = new ArrayList<>();
                for (TLToolManager.FunctionEntry fe : snapshot.functions.values())
                    if (fe.enabled) names.add(fe.name);
                return createMsg().setParam(RESULT, true)
                        .setParam("tools", names).setParam("version", snapshot.version);
            }
            default:
                return null;
        }
    }

    /** 控制中心 reloadModuleConfig（action=reloadConfig）走这里：原子重建公共工具集。 */
    @Override
    protected synchronized TLMsg reloadConfig(Object fromWho, TLMsg msg) {
        return reloadPublicTools();
    }

    // ======================== 热加载 ========================

    public TLMsg reloadPublicTools() {
        synchronized (reloadLock) {
            Snapshot old = snapshot;
            String parseFile = resolveConfigFile();
            myConfig cfg = null;
            if (parseFile != null) {
                File f = new File(parseFile);
                if (f.exists()) {
                    myConfig fresh = new myConfig(parseFile,
                            moduleFactory != null ? moduleFactory.getConfigDir() : "");
                    if (moduleFactory != null) fresh.setFactory(moduleFactory);
                    TLModuleConfig parsed = fresh.parse(parseFile);
                    if (parsed == null || !fresh.isParseOk()) {
                        String err = fresh.getParseError() != null
                                ? fresh.getParseError() : ("配置解析失败: " + parseFile);
                        putLog("公共工具配置解析失败，保留旧工具集: " + err, LogLevel.ERROR);
                        return createMsg().setParam(RESULT, false).setParam("error", err);
                    }
                    cfg = fresh;
                    configFile = parseFile;
                }
            }
            Snapshot neu = buildSnapshot(cfg, old.version + 1);
            installSnapshot(neu, old);
            for (TLBaseModule m : old.owned) {
                if (!neu.owned.contains(m)) destroyToolModule(m);
            }
            putLog("公共工具已重载: version=" + neu.version + ", count=" + neu.functions.size(),
                    LogLevel.INFO);
            return createMsg().setParam(RESULT, true)
                    .setParam("version", neu.version).setParam("count", neu.functions.size());
        }
    }

    @Override
    protected TLMsg destroy(Object fromWho, TLMsg msg) {
        TLMsg r = super.destroy(fromWho, msg);
        Snapshot old = snapshot;
        installSnapshot(emptySnapshot(old.version + 1), old);
        for (TLBaseModule m : old.owned) destroyToolModule(m);
        return r;
    }

    // ======================== 内部构建 ========================

    private Snapshot buildSnapshot(myConfig cfg, long version) {
        LinkedHashMap<String, TLToolManager.FunctionEntry> fns = new LinkedHashMap<>();
        List<TLBaseModule> owned = new ArrayList<>();
        if (cfg != null && cfg.getSkills() != null) {
            for (String name : cfg.getSkills().keySet()) {
                HashMap<String, String> sc = cfg.getSkills().get(name);
                if (sc == null) continue;
                if (!TLDataUtils.parseBoolean(sc.get("statup"), true)) continue;
                try {
                    modulesClass.put(name, sc);
                    modulesParams.put(name, new HashMap<>(sc));
                    Object modObj = getNewModule(name);
                    if (!(modObj instanceof TLBaseModule)) {
                        putLog("公共工具实例化失败（无实例）: " + name, LogLevel.WARN);
                        continue;
                    }
                    TLBaseModule module = (TLBaseModule) modObj;
                    owned.add(module);
                    if (!(module instanceof TLBaseSkill)) {
                        putLog("公共工具暂只支持 skill 类型，已跳过: " + name, LogLevel.WARN);
                        continue;
                    }
                    TLBaseSkill skill = (TLBaseSkill) module;
                    String fnName = skill.getSkillName();
                    if (fnName == null || fnName.isEmpty()) {
                        putLog("公共 skill 缺少函数名，已跳过: " + name, LogLevel.WARN);
                        continue;
                    }
                    String desc = skill.getSkillDescription();
                    if (desc == null || desc.isEmpty())
                        desc = sc.getOrDefault("skillDescription", fnName);
                    TLToolManager.FunctionEntry fe = new TLToolManager.FunctionEntry(
                            fnName, SKILL_EXECUTE, "skill", skill, desc, null);
                    try {
                        fe.timeoutMs = Long.parseLong(sc.getOrDefault("timeout", "0")) * 1000L;
                    } catch (NumberFormatException ignored) {}
                    TLToolManager.FunctionEntry previous = fns.put(fnName, fe);
                    if (previous != null && previous.module != skill) {
                        putLog("重复的公共 LLM 函数名: " + fnName + "（模块 "
                                + (previous.module != null ? previous.module.getName() : "?")
                                + " 被 " + name + " 覆盖）；请给公共技能配置唯一 skillName",
                                LogLevel.WARN);
                    }
                } catch (Throwable t) {
                    putLog("公共工具初始化失败: " + name + " - " + t, LogLevel.WARN);
                }
            }
        }
        // agents → 实例化 + 注册 + functions（共享子 Agent 实例：如公共 fileAgent）
        if (cfg != null && cfg.getAgents() != null) {
            for (String name : cfg.getAgents().keySet()) {
                HashMap<String, String> ac = cfg.getAgents().get(name);
                if (ac == null) continue;
                if (!TLDataUtils.parseBoolean(ac.get("statup"), true)) continue;
                try {
                    modulesClass.put(name, ac);
                    modulesParams.put(name, new HashMap<>(ac));
                    Object modObj = getNewModule(name);
                    if (!(modObj instanceof TLBaseModule)) {
                        putLog("公共 agent 实例化失败（无实例）: " + name, LogLevel.WARN);
                        continue;
                    }
                    TLBaseModule module = (TLBaseModule) modObj;
                    owned.add(module);
                    String desc = ac.getOrDefault("description", name);
                    try {
                        TLMsg descMsg = putMsg(module, createMsg().setAction(AGENT_GETDESCRIPTION));
                        if (descMsg != null) {
                            String d = descMsg.getStringParam(AI_P_AGENTDESCRIPTION, null);
                            if (d != null && !d.isEmpty()) desc = d;
                        }
                    } catch (Throwable ignored) {}
                    TLToolManager.FunctionEntry fe = new TLToolManager.FunctionEntry(
                            name, SKILL_EXECUTE, "agent", module, desc,
                            TLToolManager.agentParamSchemaFor(module));
                    try {
                        fe.timeoutMs = Long.parseLong(ac.getOrDefault("timeout", "0")) * 1000L;
                    } catch (NumberFormatException ignored) {}
                    TLToolManager.FunctionEntry previous = fns.put(name, fe);
                    if (previous != null && previous.module != module) {
                        putLog("重复的公共 LLM 函数名: " + name + "（模块 "
                                + (previous.module != null ? previous.module.getName() : "?")
                                + " 被 " + name + " 覆盖）；请给公共技能/agent 配置唯一函数名",
                                LogLevel.WARN);
                    }
                } catch (Throwable t) {
                    putLog("公共 agent 初始化失败: " + name + " - " + t, LogLevel.WARN);
                }
            }
        }
        List<TLFunctionDefinition> defs = new ArrayList<>();
        for (TLToolManager.FunctionEntry fe : fns.values()) {
            if (!fe.enabled) continue;
            TLFunctionDefinition def = null;
            if (fe.module instanceof TLBaseSkill) {
                try { def = ((TLBaseSkill) fe.module).buildFunctionDefinition(); }
                catch (Throwable ignored) {}
            }
            if (def == null)
                def = TLFunctionDefinition.fromSkill(fe.name, fe.description, fe.paramSchema);
            defs.add(def);
        }
        return new Snapshot(version,
                Collections.unmodifiableMap(fns),
                Collections.unmodifiableList(defs),
                Collections.unmodifiableList(owned));
    }

    private void installSnapshot(Snapshot neu, Snapshot old) {
        for (TLBaseModule m : old.owned) {
            if (m != null) modules.remove(m.getName(), m);
        }
        for (TLBaseModule m : neu.owned) {
            if (m != null) modules.put(m.getName(), m);
        }
        snapshot = neu;
    }

    private void destroyToolModule(TLBaseModule m) {
        if (m == null) return;
        try {
            putMsg(m, createMsg().setAction(MODULE_DESTROY).setWaitFlag(true));
        } catch (Throwable t) {
            putLog("销毁旧公共工具失败: " + m.getName() + " - " + t, LogLevel.WARN);
        }
    }

    // ======================== 配置解析 ========================

    /** 解析 {@code {模块名}_config.xml} 的 &lt;skills&gt;/&lt;agents&gt; 段（语法同 agent 配置）。 */
    protected class myConfig extends TLModuleConfig {
        protected HashMap<String, HashMap<String, String>> skills;
        protected HashMap<String, HashMap<String, String>> agents;

        public myConfig() {}

        public myConfig(String configFile, String configDir) {
            super(configFile, configDir);
        }

        public HashMap<String, HashMap<String, String>> getSkills() { return skills; }
        public HashMap<String, HashMap<String, String>> getAgents() { return agents; }

        @Override
        protected void myConfig(XmlPullParser xpp) {
            super.myConfig(xpp);
            try {
                if (xpp.getName().equals("skills")) {
                    skills = getHashMap(xpp, "skills", "skill");
                } else if (xpp.getName().equals("agents")) {
                    agents = getHashMap(xpp, "agents", "agent");
                }
            } catch (Throwable t) {
                parseOk = false;
                parseError = "公共工具配置解析错误: " + t;
                putLog("TLPublicToolRegistry config parse error: " + t.toString(), LogLevel.WARN);
            }
        }
    }
}
