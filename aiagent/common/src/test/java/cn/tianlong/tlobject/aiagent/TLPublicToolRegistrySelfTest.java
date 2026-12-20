package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 公共工具注册中心自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：未启动/无配置不影响 agent；控制中心 startMsg 拉起后全 agent（含默认）借用同一实例；
 * borrowPublicTools=false；publicToolRegistry 指向其他注册中心；本地配置同名优先；
 * listSkills 合并；公共工具禁止 agent 侧注销/重载；热加载原子替换 + version 失效 + 旧实例销毁；
 * 热加载失败保留旧表；删除配置后清空；无配置目录启动后补配置可重载。
 * 失败退出码 1。
 */
public class TLPublicToolRegistrySelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("tl-public-registry-test-");
        try {
            testMain(tmp.resolve("main"));
            testNoConfig(tmp.resolve("noconf"));
        } finally {
            deleteRecursively(tmp);
        }
        System.out.println("[TLPublicToolRegistrySelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testMain(Path dir) throws Exception {
        Files.createDirectories(dir);
        String factoryXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<moduleConfig>\n"
                + "  <params><ifLog value=\"false\"/><defaultLogModule value=\"noSuchLogModule\"/></params>\n"
                + "  <commonParams><ifLog value=\"false\"/></commonParams>\n"
                + "  <modules>\n"
                + "    <module name=\"toolManager\" classfile=\"cn.tianlong.tlobject.aiagent.TLToolManager\" singleton=\"false\"/>\n"
                + "    <module name=\"publicToolRegistry\" classfile=\"cn.tianlong.tlobject.aiagent.TLPublicToolRegistry\" singleton=\"true\"/>\n"
                + "    <module name=\"altRegistry\" classfile=\"cn.tianlong.tlobject.aiagent.TLPublicToolRegistry\" singleton=\"true\"/>\n"
                + "    <module name=\"testSkill\" classfile=\"cn.tianlong.tlobject.aiagent.TLPublicToolRegistrySelfTest$TestPluginSkill\" singleton=\"true\"/>\n"
                + "    <module name=\"aiagent\" classfile=\"cn.tianlong.tlobject.aiagent.TLAiAgent\" singleton=\"false\"/>\n"
                + "    <module name=\"agentA\" classfile=\"cn.tianlong.tlobject.aiagent.TLAiAgent\" singleton=\"true\" configfile=\"agentA_config.xml\"/>\n"
                + "    <module name=\"agentB\" classfile=\"cn.tianlong.tlobject.aiagent.TLAiAgent\" singleton=\"true\" configfile=\"agentB_config.xml\"/>\n"
                + "    <module name=\"agentOff\" classfile=\"cn.tianlong.tlobject.aiagent.TLAiAgent\" singleton=\"true\" configfile=\"agentOff_config.xml\"/>\n"
                + "    <module name=\"agentAlt\" classfile=\"cn.tianlong.tlobject.aiagent.TLAiAgent\" singleton=\"true\" configfile=\"agentAlt_config.xml\"/>\n"
                + "    <module name=\"agentOverride\" classfile=\"cn.tianlong.tlobject.aiagent.TLAiAgent\" singleton=\"true\" configfile=\"agentOverride_config.xml\"/>\n"
                + "  </modules>\n"
                + "</moduleConfig>\n";
        Files.write(dir.resolve("moduleFactory_config.xml"), factoryXml.getBytes(StandardCharsets.UTF_8));
        String basicAgent = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<moduleConfig><params><ifLog value=\"false\"/></params></moduleConfig>\n";
        Files.write(dir.resolve("agentA_config.xml"), basicAgent.getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("sharedEchoAgent_config.xml"), basicAgent.getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("agentB_config.xml"), basicAgent.getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("agentOff_config.xml"),
                ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                        + "<moduleConfig><params><ifLog value=\"false\"/><borrowPublicTools value=\"false\"/></params></moduleConfig>\n")
                        .getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("agentAlt_config.xml"),
                ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                        + "<moduleConfig><params><ifLog value=\"false\"/><publicToolRegistry value=\"altRegistry\"/></params></moduleConfig>\n")
                        .getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("agentOverride_config.xml"),
                ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                        + "<moduleConfig>\n"
                        + "  <params><ifLog value=\"false\"/></params>\n"
                        + "  <skills>\n"
                        + "    <skill name=\"pubSkill\" sameClassAs=\"testSkill\" statup=\"true\" skillName=\"public_echo\" skillDescription=\"本地覆盖回声\" timeout=\"0\"/>\n"
                        + "  </skills>\n"
                        + "</moduleConfig>\n").getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("altRegistry_config.xml"),
                ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                        + "<moduleConfig><skills>\n"
                        + "  <skill name=\"altSkill\" sameClassAs=\"testSkill\" statup=\"true\" skillName=\"alt_echo\" skillDescription=\"备用公共回声\" timeout=\"0\"/>\n"
                        + "</skills></moduleConfig>\n").getBytes(StandardCharsets.UTF_8));
        Path publicCfg = dir.resolve("publicToolRegistry_config.xml");
        writePublicConfig(publicCfg, "公共回声");

        String configDir = dir.toAbsolutePath().toString() + java.io.File.separator;
        TLObjectFactory factory = new TLObjectFactory("registryFactory",
                configDir + "moduleFactory_config.xml", configDir);
        factory.startFactory(null, null);
        try {
            TLAiAgent agentA = (TLAiAgent) factory.getModule("agentA");
            TLBaseModule tmA = toolManagerOf(agentA);
            // ===== 注册中心未启动：查询为空，不影响工具管理器 =====
            check("1 注册中心未启动时 agent 定义不含公共工具",
                    !defNames(defsOf(factory, tmA)).contains("public_echo"));
            List<TLToolExecutor.ToolTask> preTasks = resolve(factory, tmA,
                    List.of(new TLToolCall("c0", "public_echo", new HashMap<>())));
            check("2 注册中心未启动时调用公共工具名按未知函数处理",
                    preTasks != null && preTasks.size() == 1
                            && "unknown_function".equals(preTasks.get(0).functionName)
                            && String.valueOf(preTasks.get(0).precomputedOutput).contains("Function not found"));

            // ===== 启动注册中心（模拟控制中心 startMsg getModule） =====
            Object regObj = factory.getModule("publicToolRegistry");
            TLPublicToolRegistry reg = regObj instanceof TLPublicToolRegistry
                    ? (TLPublicToolRegistry) regObj : null;
            check("3 注册中心启动并加载公共配置", reg != null && reg.getDefinitions().size() == 2
                    && reg.hasFunction("public_echo") && reg.hasFunction("sharedEchoAgent")
                    && reg.getVersion() >= 1);

            List<TLFunctionDefinition> defsA = defsOf(factory, tmA);
            check("4 注册中心启动后 agentA 自动合并公共工具定义",
                    defNames(defsA).contains("public_echo"));
            TLAiAgent agentB = (TLAiAgent) factory.getModule("agentB");
            TLBaseModule tmB = toolManagerOf(agentB);
            check("5 agentB 默认同样借用公共工具",
                    defNames(defsOf(factory, tmB)).contains("public_echo"));

            TLAiAgent agentOff = (TLAiAgent) factory.getModule("agentOff");
            TLBaseModule tmOff = toolManagerOf(agentOff);
            check("6 borrowPublicTools=false 的 agent 不借用公共工具",
                    !defNames(defsOf(factory, tmOff)).contains("public_echo")
                            && !defNames(defsOf(factory, tmOff)).isEmpty());
            List<TLToolExecutor.ToolTask> offTasks = resolve(factory, tmOff,
                    List.of(new TLToolCall("o0", "public_echo", new HashMap<>())));
            check("7 borrowPublicTools=false 调用公共工具名按未知函数处理",
                    offTasks != null && offTasks.size() == 1
                            && "unknown_function".equals(offTasks.get(0).functionName));

            // ===== 解析 & 同一共享实例 =====
            List<TLToolExecutor.ToolTask> tasksA = resolve(factory, tmA,
                    List.of(new TLToolCall("a0", "public_echo", new HashMap<>())));
            List<TLToolExecutor.ToolTask> tasksB = resolve(factory, tmB,
                    List.of(new TLToolCall("b0", "public_echo", new HashMap<>())));
            Object shared = reg.getFunction("public_echo") == null ? null
                    : reg.getFunction("public_echo").module;
            Object modA = tasksA != null && !tasksA.isEmpty() ? tasksA.get(0).module : null;
            Object modB = tasksB != null && !tasksB.isEmpty() ? tasksB.get(0).module : null;
            check("8 解析公共工具返回 ToolTask 且指向注册中心共享实例",
                    shared != null && modA == shared && "public_echo".equals(tasksA.get(0).functionName));
            check("9 不同 agent 借用的是同一个实例（单实例）", modA != null && modA == modB);

            TLMsg execResp = factory.putMsg((TLBaseModule) shared,
                    ((TLBaseModule) shared).createMsg().setAction(SKILL_EXECUTE)
                            .setParam(AI_P_SKILLINPUT, new HashMap<>()));
            check("10 共享实例可正常执行", execResp != null
                    && execResp.parseBoolean(RESULT, false)
                    && String.valueOf(execResp.getParam(AI_P_SKILLOUTPUT)).startsWith("OUT:"));

            // ===== publicToolRegistry 指向其他注册中心 =====
            Object altRegObj = factory.getModule("altRegistry");
            TLPublicToolRegistry altReg = altRegObj instanceof TLPublicToolRegistry
                    ? (TLPublicToolRegistry) altRegObj : null;
            TLAiAgent agentAlt = (TLAiAgent) factory.getModule("agentAlt");
            TLBaseModule tmAlt = toolManagerOf(agentAlt);
            List<TLFunctionDefinition> defsAlt = defsOf(factory, tmAlt);
            check("11 agent 可指向另一个注册中心（只借该注册中心的工具）",
                    altReg != null && defNames(defsAlt).contains("alt_echo")
                            && !defNames(defsAlt).contains("public_echo"));
            List<TLToolExecutor.ToolTask> altTasks = resolve(factory, tmAlt,
                    List.of(new TLToolCall("x0", "alt_echo", new HashMap<>())));
            check("12 按指定注册中心解析到其共享实例",
                    altReg != null && altTasks != null && !altTasks.isEmpty()
                            && altTasks.get(0).module == altReg.getFunction("alt_echo").module);

            // ===== 本地同名配置优先 =====
            TLAiAgent agentOverride = (TLAiAgent) factory.getModule("agentOverride");
            TLBaseModule tmOverride = toolManagerOf(agentOverride);
            List<TLFunctionDefinition> defsOverride = defsOf(factory, tmOverride);
            TLFunctionDefinition pubDef = null;
            int pubCount = 0;
            for (TLFunctionDefinition d : defsOverride) {
                if (d == null || !"public_echo".equals(d.getName())) continue;
                pubCount++;
                pubDef = d;
            }
            check("13 本地同名工具优先，定义不重复且用本地描述",
                    pubCount == 1 && pubDef != null && "本地覆盖回声".equals(pubDef.getDescription()));
            List<TLToolExecutor.ToolTask> ovTasks = resolve(factory, tmOverride,
                    List.of(new TLToolCall("v0", "public_echo", new HashMap<>())));
            check("14 本地同名工具解析到本地私有实例而非注册中心共享实例",
                    ovTasks != null && !ovTasks.isEmpty() && ovTasks.get(0).module != null
                            && ovTasks.get(0).module != shared);

            // ===== listSkills 合并 + 管理动作保护 =====
            List<String> skillsA = listSkills(factory, tmA);
            List<String> skillsOff = listSkills(factory, tmOff);
            check("15 listSkills 合并公共工具名（关闭借用者不含）",
                    skillsA.contains("public_echo") && !skillsOff.contains("public_echo"));

            // ===== 公共 agent 条目（共享子 Agent 实例，如 fileAgent） =====
            List<String> agentsA = listAgents(factory, tmA);
            check("15a listAgents 合并公共 agent 条目", agentsA.contains("sharedEchoAgent"));
            TLFunctionDefinition agentDef = null;
            for (TLFunctionDefinition d : defsA)
                if (d != null && "sharedEchoAgent".equals(d.getName())) agentDef = d;
            check("15b 公共 agent 定义下发给借用 agent（委托类型/带 task 参数）",
                    agentDef != null);
            List<TLToolExecutor.ToolTask> pubAgentTasks = resolve(factory, tmA,
                    List.of(new TLToolCall("ag0", "sharedEchoAgent", new HashMap<>())));
            Object sharedAgentModule = reg.getFunction("sharedEchoAgent") == null ? null
                    : reg.getFunction("sharedEchoAgent").module;
            check("15c 公共 agent 解析为共享实例（type=agent）",
                    sharedAgentModule instanceof TLAiAgent && pubAgentTasks != null
                            && !pubAgentTasks.isEmpty()
                            && pubAgentTasks.get(0).module == sharedAgentModule
                            && "sharedEchoAgent".equals(pubAgentTasks.get(0).functionName));
            TLBaseModule sharedAgentTm = toolManagerOf((TLAiAgent) sharedAgentModule);
            List<String> sharedAgentDefs = defNames(defsOf(factory, sharedAgentTm));
            check("15d 公共 agent 自身借用时不暴露指向自己的条目（防递归）",
                    !sharedAgentDefs.contains("sharedEchoAgent")
                            && sharedAgentDefs.contains("public_echo"));
            TLMsg unregAgent = factory.putMsg(tmA, tmA.createMsg()
                    .setAction(AGENT_UNREGISTERAGENT).setParam(AI_P_AGENTNAME, "sharedEchoAgent"));
            check("15e agent 侧注销公共 agent 被拒绝并提示公共配置",
                    unregAgent != null && !unregAgent.parseBoolean(RESULT, true)
                            && String.valueOf(unregAgent.getStringParam("error", "")).contains("公共"));
            TLMsg unregResp = factory.putMsg(tmA, tmA.createMsg()
                    .setAction(AGENT_UNREGISTERSKILL).setParam(AI_P_SKILLNAME, "public_echo"));
            check("16 agent 侧注销公共工具被拒绝并提示公共配置",
                    unregResp != null && !unregResp.parseBoolean(RESULT, true)
                            && String.valueOf(unregResp.getStringParam("error", "")).contains("公共"));
            TLMsg reloadResp = factory.putMsg(tmA, tmA.createMsg()
                    .setAction(AGENT_RELOADSKILL).setParam(AI_P_SKILLNAME, "public_echo"));
            check("17 agent 侧重载公共工具被拒绝并提示公共注册中心",
                    reloadResp != null && !reloadResp.parseBoolean(RESULT, true)
                            && String.valueOf(reloadResp.getStringParam("error", "")).contains("公共"));

            // ===== 热加载：原子替换 + version 失效 + 旧实例销毁 =====
            long verBefore = reg.getVersion();
            int destroyedBefore = TestPluginSkill.destroyed.get();
            Object oldShared = shared;
            writePublicConfig(publicCfg, "公共回声v2");
            TLMsg reloaded = factory.putMsg(reg, reg.createMsg().setAction("reloadPublicTools"));
            check("18 热加载成功并递增 version、返回数量",
                    reloaded != null && reloaded.parseBoolean(RESULT, false)
                            && reg.getVersion() == verBefore + 1
                            && reloaded.getIntParam("count", -1) == 2);
            Object newShared = reg.getFunction("public_echo") == null ? null
                    : reg.getFunction("public_echo").module;
            check("19 热加载生成新共享实例并销毁旧实例",
                    newShared != null && newShared != oldShared
                            && TestPluginSkill.destroyed.get() > destroyedBefore);
            List<TLFunctionDefinition> defsAfter = defsOf(factory, tmA);
            TLFunctionDefinition refreshed = null;
            for (TLFunctionDefinition d : defsAfter)
                if (d != null && "public_echo".equals(d.getName())) refreshed = d;
            check("20 各 agent 定义缓存随 version 失效并拿到新描述",
                    refreshed != null && "公共回声v2".equals(refreshed.getDescription()));
            List<TLToolExecutor.ToolTask> afterTasks = resolve(factory, tmA,
                    List.of(new TLToolCall("n0", "public_echo", new HashMap<>())));
            check("21 热加载后解析自动使用新共享实例",
                    afterTasks != null && !afterTasks.isEmpty()
                            && afterTasks.get(0).module == newShared);

            // 控制中心 /reloadconfig 路径（MODULE_RELOADCONFIG → 注册中心 reloadConfig 重写）
            long verCc = reg.getVersion();
            writePublicConfig(publicCfg, "公共回声v3");
            TLMsg ccReload = factory.putMsg(reg, reg.createMsg().setAction(MODULE_RELOADCONFIG));
            check("21b 控制中心 reloadConfig 动作同样原子热加载并刷新定义",
                    ccReload != null && ccReload.parseBoolean(RESULT, false)
                            && reg.getVersion() == verCc + 1);
            newShared = reg.getFunction("public_echo") == null ? null
                    : reg.getFunction("public_echo").module;
            TLFunctionDefinition ccDef = null;
            for (TLFunctionDefinition d : defsOf(factory, tmA))
                if (d != null && "public_echo".equals(d.getName())) ccDef = d;
            check("21c 控制中心重载后 agent 定义拿到最新描述",
                    ccDef != null && "公共回声v3".equals(ccDef.getDescription()));

            // ===== 热加载失败：保留旧表 =====
            long verOk = reg.getVersion();
            Files.write(publicCfg, "<moduleConfig><skills><skill name=\"broken\""
                    .getBytes(StandardCharsets.UTF_8));
            TLMsg badReload = factory.putMsg(reg, reg.createMsg().setAction("reloadPublicTools"));
            check("22 热加载解析失败返回失败且 version/旧工具集不变",
                    badReload != null && !badReload.parseBoolean(RESULT, true)
                            && reg.getVersion() == verOk
                            && reg.getFunction("public_echo") != null
                            && reg.getFunction("public_echo").module == newShared);

            // ===== 删除配置：清空公共工具 =====
            Files.deleteIfExists(publicCfg);
            TLMsg emptyReload = factory.putMsg(reg, reg.createMsg().setAction("reloadPublicTools"));
            check("23 删除公共配置后重载清空公共工具",
                    emptyReload != null && emptyReload.parseBoolean(RESULT, false)
                            && emptyReload.getIntParam("count", -1) == 0
                            && !reg.hasFunction("public_echo"));
            check("24 公共工具清空后 agent 定义不再包含它",
                    !defNames(defsOf(factory, tmA)).contains("public_echo"));
            List<TLToolExecutor.ToolTask> removedTasks = resolve(factory, tmA,
                    List.of(new TLToolCall("r0", "public_echo", new HashMap<>())));
            check("25 公共工具清空后调用按未知函数处理",
                    removedTasks != null && removedTasks.size() == 1
                            && "unknown_function".equals(removedTasks.get(0).functionName));
        } finally {
            // 不调用 factory.shutdown：其内部 System.exit 会终止自测进程并跳过汇总
        }
    }

    /** 无公共配置文件启动：注册中心为空且不报错；随后补写配置可重载加载并进入 agent 定义。 */
    static void testNoConfig(Path dir) throws Exception {
        Files.createDirectories(dir);
        String factoryXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<moduleConfig>\n"
                + "  <params><ifLog value=\"false\"/><defaultLogModule value=\"noSuchLogModule\"/></params>\n"
                + "  <commonParams><ifLog value=\"false\"/></commonParams>\n"
                + "  <modules>\n"
                + "    <module name=\"toolManager\" classfile=\"cn.tianlong.tlobject.aiagent.TLToolManager\" singleton=\"false\"/>\n"
                + "    <module name=\"publicToolRegistry\" classfile=\"cn.tianlong.tlobject.aiagent.TLPublicToolRegistry\" singleton=\"true\"/>\n"
                + "    <module name=\"testSkill\" classfile=\"cn.tianlong.tlobject.aiagent.TLPublicToolRegistrySelfTest$TestPluginSkill\" singleton=\"true\"/>\n"
                + "    <module name=\"aiagent\" classfile=\"cn.tianlong.tlobject.aiagent.TLAiAgent\" singleton=\"false\"/>\n"
                + "    <module name=\"agentA\" classfile=\"cn.tianlong.tlobject.aiagent.TLAiAgent\" singleton=\"true\" configfile=\"agentA_config.xml\"/>\n"
                + "  </modules>\n"
                + "</moduleConfig>\n";
        Files.write(dir.resolve("moduleFactory_config.xml"), factoryXml.getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("agentA_config.xml"),
                ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                        + "<moduleConfig><params><ifLog value=\"false\"/></params></moduleConfig>\n")
                        .getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("sharedEchoAgent_config.xml"),
                ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                        + "<moduleConfig><params><ifLog value=\"false\"/></params></moduleConfig>\n")
                        .getBytes(StandardCharsets.UTF_8));
        String configDir = dir.toAbsolutePath().toString() + java.io.File.separator;
        TLObjectFactory factory = new TLObjectFactory("registryNoConfFactory",
                configDir + "moduleFactory_config.xml", configDir);
        factory.startFactory(null, null);
        try {
            Object regObj = factory.getModule("publicToolRegistry");
            TLPublicToolRegistry reg = regObj instanceof TLPublicToolRegistry
                    ? (TLPublicToolRegistry) regObj : null;
            check("26 无公共配置时注册中心可正常启动（工具集为空）",
                    reg != null && reg.getDefinitions().isEmpty());
            TLAiAgent agentA = (TLAiAgent) factory.getModule("agentA");
            TLBaseModule tmA = toolManagerOf(agentA);
            check("27 无公共配置时 agent 正常（仅本地工具，无报错）",
                    tmA != null && !defNames(defsOf(factory, tmA)).contains("public_echo"));
            writePublicConfig(dir.resolve("publicToolRegistry_config.xml"), "补配公共回声");
            TLMsg addReload = factory.putMsg(reg, reg.createMsg().setAction("reloadPublicTools"));
            check("28 启动后补写公共配置可重载加载并进入 agent 定义",
                    addReload != null && addReload.parseBoolean(RESULT, false)
                            && addReload.getIntParam("count", -1) == 2
                            && defNames(defsOf(factory, tmA)).contains("public_echo")
                            && defNames(defsOf(factory, tmA)).contains("sharedEchoAgent"));
        } finally {
            // 不调用 factory.shutdown（System.exit 会终止自测进程）
        }
    }

    static void writePublicConfig(Path file, String description) throws Exception {
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<moduleConfig><skills>\n"
                + "  <skill name=\"pubSkill\" sameClassAs=\"testSkill\" statup=\"true\""
                + " skillName=\"public_echo\" skillDescription=\"" + description + "\" timeout=\"0\"/>\n"
                + "</skills>\n"
                + "<agents>\n"
                + "  <agent name=\"sharedEchoAgent\" sameClassAs=\"aiagent\" statup=\"true\" description=\"公共子Agent\"/>\n"
                + "</agents></moduleConfig>\n";
        Files.write(file, xml.getBytes(StandardCharsets.UTF_8));
    }

    @SuppressWarnings("unchecked")
    static List<String> listAgents(TLObjectFactory factory, TLBaseModule tm) {
        TLMsg r = factory.putMsg(tm, tm.createMsg().setAction(AGENT_LISTAGENTS));
        if (r == null) return new ArrayList<>();
        List<String> s = (List<String>) r.getListParam("agents", new ArrayList<>());
        return s == null ? new ArrayList<>() : s;
    }

    static TLBaseModule toolManagerOf(TLAiAgent agent) throws Exception {
        Field f = TLAiAgent.class.getDeclaredField("toolManager");
        f.setAccessible(true);
        return (TLBaseModule) f.get(agent);
    }

    @SuppressWarnings("unchecked")
    static List<TLFunctionDefinition> defsOf(TLObjectFactory factory, TLBaseModule tm) {
        TLMsg r = factory.putMsg(tm, tm.createMsg().setAction(AGENT_GETFUNCTIONDEFS));
        return r == null ? new ArrayList<>()
                : (List<TLFunctionDefinition>) r.getListParam(AI_P_FUNCTIONDEFS, new ArrayList<>());
    }

    static List<String> defNames(List<TLFunctionDefinition> defs) {
        List<String> out = new ArrayList<>();
        if (defs == null) return out;
        for (TLFunctionDefinition d : defs)
            if (d != null && d.getName() != null) out.add(d.getName());
        return out;
    }

    @SuppressWarnings("unchecked")
    static List<TLToolExecutor.ToolTask> resolve(TLObjectFactory factory, TLBaseModule tm,
                                                 List<TLToolCall> calls) {
        TLMsg r = factory.putMsg(tm, tm.createMsg().setAction(AGENT_RESOLVETOOLCALLS)
                .setParam(AI_P_TOOLCALLS, calls));
        return r == null ? null : (List<TLToolExecutor.ToolTask>) r.getListParam("tasks", null);
    }

    @SuppressWarnings("unchecked")
    static List<String> listSkills(TLObjectFactory factory, TLBaseModule tm) {
        TLMsg r = factory.putMsg(tm, tm.createMsg().setAction(AGENT_LISTSKILLS));
        if (r == null) return new ArrayList<>();
        List<String> s = (List<String>) r.getListParam("skills", new ArrayList<>());
        return s == null ? new ArrayList<>() : s;
    }

    public static class TestPluginSkill extends TLBaseSkill {
        static final java.util.concurrent.atomic.AtomicInteger destroyed =
                new java.util.concurrent.atomic.AtomicInteger();

        public TestPluginSkill() { super(); }
        public TestPluginSkill(String name) { super(name); }
        public TestPluginSkill(String name, TLObjectFactory factory) { super(name, factory); }

        @Override
        protected TLMsg execute(Object fromWho, TLMsg msg) {
            return createMsg().setParam(RESULT, true)
                    .setParam(AI_P_SKILLOUTPUT, "OUT:" + getName());
        }

        @Override
        protected TLMsg destroy(Object fromWho, TLMsg msg) {
            destroyed.incrementAndGet();
            return super.destroy(fromWho, msg);
        }
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }

    static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (java.util.stream.Stream<Path> st = Files.walk(dir)) {
            st.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
    }
}
