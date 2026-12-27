package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 用户个性化工具集自测（runnable main，无 JUnit——仓库惯例）。
 * 架构：TLUserToolManager 组合通用 TLToolManager（公共工具）+ TLUserToolService（个人资产/偏好/开关）；
 * 通用 TLToolManager 与 TLToolExecutor 不感知公共/个人之分。
 * 失败退出码 1。
 */
public class TLUserPersonalizationSelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("tl-personalization-test-");
        try {
            testSwitchPrecedence(tmp);
            testCatalogPrefs(tmp);
            testPersonalToolsAndManager(tmp);
            testMcpValidation(tmp);
            testRevalidateAndPurge(tmp);
            testPersonalAgentRunner();
            testControlCenterFeaturePolicy();
            testPersonalMcpEndToEnd(tmp);
            testAgentServicePersonalWrappers(tmp);
            testSecretCrypto(tmp);
            testFactoryComposition(tmp);
        } finally {
            deleteRecursively(tmp);
        }
        System.out.println("[TLUserPersonalizationSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    // ======================== 内存存储服务 ========================

    static class MemService extends TLUserToolService {
        final Map<String, TLPersonalAsset> assets = new LinkedHashMap<>();
        final Map<String, Boolean> prefs = new LinkedHashMap<>();
        final Map<String, String> settings = new LinkedHashMap<>();
        Boolean configSwitch = null;

        MemService(String dataRoot, Map<String, String> policy) {
            super("userToolServiceTest");
            setDataRoot(dataRoot);
            if (policy != null) setPolicyForTest(policy);
        }

        @Override protected Boolean readConfigSwitch() { return configSwitch; }
        @Override protected Boolean readDbSwitch() {
            String raw = settings.get(SETTING_USER_PERSONALIZATION);
            if (raw == null) return null;
            return "true".equalsIgnoreCase(raw);
        }
        @Override protected TLPersonalAsset storageGetAsset(String assetId) {
            TLPersonalAsset a = assets.get(assetId);
            return a == null ? null : a.copy();
        }
        @Override protected List<TLPersonalAsset> storageLoadAssets(String userId) {
            List<TLPersonalAsset> out = new ArrayList<>();
            for (TLPersonalAsset a : assets.values())
                if (a.userId != null && a.userId.equals(userId)) out.add(a.copy());
            return out;
        }
        @Override protected boolean storageSaveAsset(TLPersonalAsset asset) {
            assets.put(asset.assetId, asset.copy());
            return true;
        }
        @Override protected boolean storageDeleteAsset(String assetId) {
            assets.remove(assetId);
            return true;
        }
        @Override protected List<Map<String, Object>> storageLoadPrefs(String userId) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map.Entry<String, Boolean> e : prefs.entrySet()) {
                if (!e.getKey().startsWith(userId + "|")) continue;
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("pref_key", e.getKey());
                row.put("user_id", userId);
                row.put("asset_id", e.getKey().substring(userId.length() + 1));
                row.put("enabled", e.getValue() ? 1 : 0);
                out.add(row);
            }
            return out;
        }
        @Override protected boolean storageSavePref(String userId, String assetId, boolean enabled) {
            prefs.put(userId + "|" + assetId, enabled);
            return true;
        }
        @Override protected boolean storageDeletePrefs(String userId) {
            prefs.keySet().removeIf(k -> k.startsWith(userId + "|"));
            return true;
        }
        @Override protected String storageGetSetting(String key) { return settings.get(key); }
        @Override protected boolean storageSaveSetting(String key, String value, String operator) {
            settings.put(key, value);
            return true;
        }
        @Override protected boolean storageDeleteSetting(String key) {
            settings.remove(key);
            return true;
        }
        void registerModule(String name, Object module) { modules.put(name, module); }
    }

    static class FakePublicManager extends TLToolManager {
        final List<TLFunctionDefinition> defs;
        final List<String> skills = new ArrayList<>();
        final List<String> agents = new ArrayList<>();
        final List<String> borrowed = new ArrayList<>();
        final Map<String, String> displayNames = new HashMap<>();
        volatile List<TLToolCall> lastResolveCalls;

        FakePublicManager(List<TLFunctionDefinition> defs) {
            super("fakePublicManager");
            this.defs = defs;
        }

        @Override public void attachOwner(TLAiAgent owner) { /* test fake */ }

        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            String action = msg.getAction();
            if (AGENT_GETFUNCTIONDEFS.equals(action))
                return createMsg().setParam(RESULT, true)
                        .setParam(AI_P_FUNCTIONDEFS, new ArrayList<>(defs));
            if (AGENT_RESOLVETOOLCALLS.equals(action)) {
                @SuppressWarnings("unchecked")
                List<TLToolCall> calls = msg.getListParam(AI_P_TOOLCALLS, new ArrayList<>());
                lastResolveCalls = new ArrayList<>(calls);
                List<TLToolExecutor.ToolTask> tasks = new ArrayList<>();
                for (TLToolCall c : calls) {
                    TLToolExecutor.ToolTask t = new TLToolExecutor.ToolTask();
                    t.toolCallId = c.getId();
                    t.functionName = c.getFunctionName();
                    t.action = SKILL_EXECUTE;
                    t.args = c.getArguments();
                    t.moduleName = "pubModule";
                    tasks.add(t);
                }
                return createMsg().setParam(RESULT, true).setParam("tasks", tasks);
            }
            if (AGENT_LISTSKILLS.equals(action))
                return createMsg().setParam(RESULT, true).setParam("skills", new ArrayList<>(skills));
            if (AGENT_LISTAGENTS.equals(action))
                return createMsg().setParam(RESULT, true).setParam("agents", new ArrayList<>(agents));
            if (AGENT_LISTBORROWEDTOOLS.equals(action))
                return createMsg().setParam(RESULT, true).setParam("functionNames", new ArrayList<>(borrowed));
            if (AGENT_GETTOOLDISPLAYNAMES.equals(action))
                return createMsg().setParam(RESULT, true).setParam("displayNames", new HashMap<>(displayNames));
            return null;
        }
    }

    static Map<String, String> defaultPolicy(String templates) {
        Map<String, String> p = new HashMap<>();
        p.put("allowPersonalSkill", "true");
        p.put("allowPersonalMcp", "true");
        p.put("allowPersonalAgent", "true");
        p.put("maxPersonalToolsPerUser", "10");
        p.put("maxMcpConnectionsPerUser", "2");
        p.put("maxMcpConnectionsTotal", "5");
        if (templates != null) p.put("mcpTemplates", templates);
        return p;
    }

    static TLUserToolManager newManager(MemService svc, FakePublicManager pm) {
        TLUserToolManager mgr = new TLUserToolManager("userToolManagerTest");
        mgr.bindForTest(pm, svc);
        return mgr;
    }

    static TLMsg call(TLUserToolService svc, String action, Map<String, Object> params) {
        TLMsg m = svc.createMsg().setAction(action);
        if (params != null) for (Map.Entry<String, Object> e : params.entrySet()) m.setParam(e.getKey(), e.getValue());
        return svc.checkMsgAction(null, m);
    }

    static List<TLFunctionDefinition> publicDefs() {
        List<TLFunctionDefinition> defs = new ArrayList<>();
        defs.add(TLFunctionDefinition.fromSkill(AGENT_REQUESTCLARITY, "澄清提问", Map.of()));
        defs.add(TLFunctionDefinition.fromSkill("pubToolA", "公共工具 A", Map.of()));
        defs.add(TLFunctionDefinition.fromSkill("pubToolB", "公共工具 B", Map.of()));
        return defs;
    }

    static List<Map<String, Object>> publicCatalog() {
        List<Map<String, Object>> catalog = new ArrayList<>();
        for (String n : new String[]{"pubToolA", "pubToolB"}) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("assetId", TLUserToolManager.publicToolAssetId(n));
            c.put("name", n);
            c.put("description", n);
            c.put("type", "tool");
            c.put("kind", "tool");
            c.put("moduleName", "");
            c.put("enabled", true);
            c.put("scope", "public");
            catalog.add(c);
        }
        return catalog;
    }

    static TLMsg ctxReq(String action, String userId, String sid, String rid) {
        return new TLMsg().setAction(action)
                .setParam("userId", userId)
                .setParam(AI_P_SESSIONID, sid)
                .setParam("rootSessionId", sid)
                .setParam(AI_P_ROUNDID, rid)
                .setParam("agentName", "aiagent_master");
    }

    // ======================== 场景 ========================

    static void testSwitchPrecedence(Path tmp) {
        MemService svc = new MemService(tmp.toString(), defaultPolicy(null));
        TLMsg r = call(svc, "personalizationPolicy", null);
        check("1 默认关闭", r != null && r.parseBoolean(RESULT, false)
                && !r.parseBoolean("enabled", false) && "default".equals(r.getStringParam("source", "")));

        svc.configSwitch = Boolean.TRUE;
        r = call(svc, "personalizationPolicy", null);
        check("2 配置默认开启", r.parseBoolean("enabled", false)
                && "config".equals(r.getStringParam("source", "")));

        r = call(svc, "setFeatureEnabled", new HashMap<>(Map.of("enabled", false)));
        check("3 管理页覆盖关闭", r.parseBoolean(RESULT, false) && !r.parseBoolean("enabled", false)
                && "db".equals(r.getStringParam("source", "")));
        check("4 覆盖后 listAssets 被拒绝", !call(svc, "listAssets", Map.of("userId", "tianlong"))
                .parseBoolean(RESULT, true));

        r = call(svc, "setFeatureEnabled", new HashMap<>(Map.of("reset", true)));
        check("5 恢复配置默认", r.parseBoolean(RESULT, false) && r.parseBoolean("enabled", false)
                && "config".equals(r.getStringParam("source", "")));
    }

    @SuppressWarnings("unchecked")
    static void testCatalogPrefs(Path tmp) {
        MemService svc = new MemService(tmp.toString(), defaultPolicy(null));
        svc.configSwitch = Boolean.TRUE;
        TLMsg r = call(svc, "decoratePublicCatalog", new HashMap<>(Map.of(
                "userId", "tianlong", "catalog", publicCatalog())));
        List<Map<String, Object>> tools = (List<Map<String, Object>>) r.getParam("tools");
        check("6 公共目录默认启用", tools != null && tools.size() == 2
                && Boolean.TRUE.equals(tools.get(0).get("enabled"))
                && Boolean.TRUE.equals(tools.get(0).get("canDisable")));

        call(svc, "setPublicToolEnabled", new HashMap<>(Map.of(
                "userId", "tianlong",
                "assetId", TLUserToolManager.publicToolAssetId("pubToolB"), "enabled", false)));
        r = call(svc, "decoratePublicCatalog", new HashMap<>(Map.of(
                "userId", "tianlong", "catalog", publicCatalog())));
        tools = (List<Map<String, Object>>) r.getParam("tools");
        check("7 用户停用公共工具仅影响自己", tools != null && !tools.isEmpty()
                && Boolean.TRUE.equals(tools.get(0).get("enabled"))
                && Boolean.FALSE.equals(tools.get(1).get("enabled"))
                && Boolean.FALSE.equals(tools.get(1).get("userOverride")));

        MemService svc2 = new MemService(tmp.toString(), defaultPolicy(null));
        svc2.configSwitch = Boolean.TRUE;
        svc2.setPolicyForTest(Map.of("mandatoryTools", "pubToolB",
                "defaultDisabledTools", "pubToolA"));
        r = call(svc2, "decoratePublicCatalog", new HashMap<>(Map.of(
                "userId", "u", "catalog", publicCatalog())));
        tools = (List<Map<String, Object>>) r.getParam("tools");
        check("8 管理员必选/默认禁用策略", tools != null && tools.size() == 2
                && Boolean.FALSE.equals(tools.get(0).get("enabled"))
                && Boolean.TRUE.equals(tools.get(1).get("enabled"))
                && Boolean.FALSE.equals(tools.get(1).get("canDisable")));
    }

    @SuppressWarnings("unchecked")
    static void testPersonalToolsAndManager(Path tmp) throws Exception {
        MemService svc = new MemService(tmp.toString(), defaultPolicy(null));
        svc.configSwitch = Boolean.TRUE;
        FakePublicManager pm = new FakePublicManager(publicDefs());
        TLUserToolManager mgr = newManager(svc, pm);
        List<String> pubNames = List.of("pubToolA", "pubToolB");

        // 个人 Agent 校验
        Map<String, Object> a1 = new HashMap<>();
        a1.put("userId", "tianlong");
        a1.put("functionName", "daily_report");
        a1.put("description", "生成日报");
        a1.put("instruction", "根据记录生成日报");
        a1.put("tools", List.of("pubToolA"));
        a1.put("publicToolNames", pubNames);
        TLMsg r = call(svc, "saveAgent", a1);
        Map<String, Object> savedAgent = (Map<String, Object>) r.getParam("asset");
        String dailyAssetId = savedAgent == null ? null : String.valueOf(savedAgent.get("assetId"));
        check("9 保存个人 Agent", r.parseBoolean(RESULT, false)
                && savedAgent != null && savedAgent.get("version").equals(1L));

        Map<String, Object> bad = new HashMap<>(a1);
        bad.put("functionName", "bad_agent");
        bad.put("tools", List.of("no_such_tool"));
        check("10 个人 Agent 引用未知工具被拒绝",
                !call(svc, "saveAgent", bad).parseBoolean(RESULT, true));

        Map<String, Object> dup = new HashMap<>(a1);
        check("11 个人 Agent 重名被拒绝",
                !call(svc, "saveAgent", dup).parseBoolean(RESULT, true));

        // 个人 Skill zip 上传与校验
        byte[] z1 = makeZip(Map.of(
                "SKILL.md", "---\ndescription: 测试翻译技能\n---\n# body\n",
                "scripts/hello.py", "print('hello personal skill')\n"));
        Map<String, Object> s1 = new HashMap<>();
        s1.put("userId", "tianlong");
        s1.put("functionName", "my_translate");
        s1.put("zipBase64", Base64.getEncoder().encodeToString(z1));
        r = call(svc, "saveSkillZip", s1);
        check("12 保存个人 Skill zip", r.parseBoolean(RESULT, false));
        Path skillDir = tmp.resolve("tianlong/personal/skills/my_translate");
        check("13 技能文件落用户个人目录", Files.isRegularFile(skillDir.resolve("scripts/hello.py")));

        byte[] z2 = makeZip(Map.of(
                "SKILL.md", "---\ndescription: 测试翻译技能 v2\n---\n",
                "scripts/hello.py", "print('hello personal skill v2')\n"));
        Map<String, Object> s2 = new HashMap<>(s1);
        s2.put("zipBase64", Base64.getEncoder().encodeToString(z2));
        r = call(svc, "saveSkillZip", s2);
        check("14 重新上传升级版本", r.parseBoolean(RESULT, false)
                && ((Map<String, Object>) r.getParam("asset")).get("version").equals(2L));

        byte[] zEvil = makeZip(Map.of(
                "SKILL.md", "---\ndescription: evil\n---\n",
                "scripts/a.py", "print(1)\n",
                "../evil.py", "x"));
        Map<String, Object> sEvil = new HashMap<>(s1);
        sEvil.put("functionName", "evil_skill");
        sEvil.put("zipBase64", Base64.getEncoder().encodeToString(zEvil));
        check("15 zip 路径穿越被拒绝",
                !call(svc, "saveSkillZip", sEvil).parseBoolean(RESULT, true));

        Map<String, Object> sNoMd = new HashMap<>(s1);
        sNoMd.put("functionName", "no_md_skill");
        sNoMd.put("zipBase64", Base64.getEncoder().encodeToString(
                makeZip(Map.of("scripts/a.py", "print(1)\n"))));
        check("16 缺 SKILL.md 被拒绝",
                !call(svc, "saveSkillZip", sNoMd).parseBoolean(RESULT, true));

        Map<String, Object> a2 = new HashMap<>(a1);
        a2.put("assetId", dailyAssetId);
        a2.put("name", "日报助手");
        a2.put("description", "生成团队日报");
        a2.put("instruction", "按模板生成团队日报");
        a2.put("tools", List.of("pubToolA", "my_translate"));
        r = call(svc, "saveAgent", a2);
        Map<String, Object> editedAgent = (Map<String, Object>) r.getParam("asset");
        String agentAssetId = String.valueOf(editedAgent == null ? null : editedAgent.get("assetId"));
        check("17 个人 Agent 可引用个人 Skill", r.parseBoolean(RESULT, false));
        TLPersonalAsset storedAgent = svc.storageGetAsset(dailyAssetId);
        check("17b 编辑个人 Agent：资产/创建时间不变、版本递增、字段更新", editedAgent != null
                && dailyAssetId.equals(agentAssetId)
                && Long.valueOf(2L).equals(editedAgent.get("version"))
                && "日报助手".equals(editedAgent.get("name"))
                && "生成团队日报".equals(editedAgent.get("description"))
                && storedAgent != null && savedAgent.get("createdAt") instanceof Number
                && storedAgent.createdAt == ((Number) savedAgent.get("createdAt")).longValue()
                && "按模板生成团队日报".equals(String.valueOf(storedAgent.definition.get("instruction"))));

        // 多用户工具管理器编译工具集
        TLPersonalToolProfile profile = mgr.compileProfile("tianlong", "aiagent_master", publicDefs(), null);
        check("18 多用户管理器编译工具集", profile != null);
        List<String> names = defNames(profile);
        check("19 定义包含公共/内建/个人工具", profile != null
                && names.contains(AGENT_REQUESTCLARITY) && names.contains("pubToolA")
                && names.contains("pubToolB") && names.contains("my_translate")
                && names.contains("daily_report"));
        check("20 公共工具只记录允许名单（不进入个人绑定）", profile != null
                && profile.isPublicAllowed("pubToolA") && profile.isPublicAllowed("pubToolB")
                && profile.getBinding("pubToolA") == null);
        check("21 个人绑定带资产/版本/审批身份", profile != null
                && profile.getBinding("my_translate") != null
                && TLUserToolService.KIND_SKILL.equals(profile.getBinding("my_translate").kind)
                && profile.getBinding("my_translate").assetVersion == 2L
                && profile.getBinding("my_translate").approvalIdentity.startsWith("personal:skill:"));
        check("22 个人 Agent 绑定为个人作用域", profile != null
                && profile.getBinding("daily_report") != null
                && TLUserToolService.KIND_AGENT.equals(profile.getBinding("daily_report").kind)
                && agentAssetId.equals(profile.getBinding("daily_report").assetId));

        TLPersonalAgentAdapter agentAdapter = (TLPersonalAgentAdapter)
                profile.getBinding("daily_report").module;
        TLPersonalToolProfile narrowed = agentAdapter.getNarrowedProfile();
        check("23 个人 Agent 工具收窄到声明∩生效集", narrowed.isPublicAllowed("pubToolA")
                && !narrowed.isPublicAllowed("pubToolB")
                && narrowed.getBinding("my_translate") != null
                && narrowed.getBinding("daily_report") == null);
        check("24 个人 Agent 收窄定义与白名单一致", defNames(narrowed).contains("pubToolA")
                && defNames(narrowed).contains("my_translate")
                && !defNames(narrowed).contains("pubToolB")
                && !defNames(narrowed).contains(AGENT_REQUESTCLARITY));

        // 停用公共工具后重新编译排除
        call(svc, "setPublicToolEnabled", new HashMap<>(Map.of(
                "userId", "tianlong",
                "assetId", TLUserToolManager.publicToolAssetId("pubToolB"), "enabled", false)));
        TLPersonalToolProfile p2 = mgr.compileProfile("tianlong", "aiagent_master", publicDefs(), null);
        check("25 停用公共工具从生效集移除", p2 != null && p2.isPublicAllowed("pubToolA")
                && !p2.isPublicAllowed("pubToolB") && !defNames(p2).contains("pubToolB"));

        // 个人 Skill 适配器执行（独立子进程；执行前经多用户管理器复核）
        TLPersonalSkillAdapter skillAdapter = (TLPersonalSkillAdapter) p2.getBinding("my_translate").module;
        TLMsg exec = skillAdapter.createMsg().setAction(SKILL_EXECUTE)
                .setParam(AI_P_SKILLINPUT, new HashMap<>(Map.of("script_path", "hello.py")));
        TLMsg er = skillAdapter.checkMsgAction(null, exec);
        check("26 个人 Skill 适配器执行脚本", er != null && er.parseBoolean(RESULT, false)
                && er.getStringParam(AI_P_SKILLOUTPUT, "").contains("hello personal skill v2"));

        TLMsg badPath = skillAdapter.createMsg().setAction(SKILL_EXECUTE)
                .setParam(AI_P_SKILLINPUT, new HashMap<>(Map.of("script_path", "../SKILL.md")));
        TLMsg br = skillAdapter.checkMsgAction(null, badPath);
        check("27 个人 Skill 拒绝越界脚本路径", br != null && !br.parseBoolean(RESULT, true));

        // 同名隐藏
        TLPersonalAsset clash = new TLPersonalAsset();
        clash.assetId = "pa_clash";
        clash.userId = "tianlong";
        clash.kind = TLUserToolService.KIND_SKILL;
        clash.functionName = "pubToolA";
        clash.description = "冲突技能";
        clash.version = 1;
        clash.status = "active";
        svc.assets.put(clash.assetId, clash);
        TLPersonalToolProfile pc = mgr.compileProfile("tianlong", "aiagent_master", publicDefs(), null);
        long pubACount = pc.getDefinitions().stream()
                .filter(d -> d != null && "pubToolA".equals(d.getName())).count();
        check("28 同名个人工具自动隐藏不覆盖公共", pc.isPublicAllowed("pubToolA")
                && pc.getBinding("pubToolA") == null && pubACount == 1);
        svc.assets.remove(clash.assetId);

        // 用户隔离
        Map<String, Object> xm = new HashMap<>(a1);
        xm.put("userId", "xiaoming");
        xm.put("functionName", "xm_agent");
        check("29 其他用户保存自己的 Agent", call(svc, "saveAgent", xm).parseBoolean(RESULT, false));
        TLPersonalToolProfile xmProfile = mgr.compileProfile("xiaoming", "aiagent_master", publicDefs(), null);
        check("30 用户间个人工具互不可见", xmProfile != null
                && xmProfile.getBinding("xm_agent") != null
                && xmProfile.getBinding("my_translate") == null
                && xmProfile.getBinding("daily_report") == null);
        TLMsg listMing = call(svc, "listAssets", Map.of("userId", "xiaoming"));
        TLMsg listLong = call(svc, "listAssets", Map.of("userId", "tianlong"));
        List<Map<String, Object>> mingAssets = (List<Map<String, Object>>) listMing.getParam("assets");
        List<Map<String, Object>> longAssets = (List<Map<String, Object>>) listLong.getParam("assets");
        check("31 listAssets 按用户隔离", mingAssets != null && longAssets != null
                && mingAssets.size() == 1 && longAssets.size() >= 2
                && longAssets.stream().noneMatch(m -> "xm_agent".equals(m.get("functionName"))));

        // 通过管理器消息协议：GETFUNCTIONDEFS 缓存本轮视图 → RESOLVETOOLCALLS 解析
        pm.lastResolveCalls = null;
        TLMsg defsResp = mgr.checkMsgAction(null, ctxReq(AGENT_GETFUNCTIONDEFS,
                "tianlong", "s1", "r1"));
        List<TLFunctionDefinition> defsOut = defsResp == null ? null
                : (List<TLFunctionDefinition>) defsResp.getListParam(AI_P_FUNCTIONDEFS, null);
        check("32 管理器 GETFUNCTIONDEFS 返回用户生效定义", defsOut != null
                && defsOut.stream().anyMatch(d -> "my_translate".equals(d.getName()))
                && defsOut.stream().noneMatch(d -> "pubToolB".equals(d.getName())));

        List<TLToolCall> calls = new ArrayList<>();
        calls.add(new TLToolCall("c0", "pubToolA", new HashMap<>(Map.of("x", 1))));
        calls.add(new TLToolCall("c1", "pubToolB", new HashMap<>()));
        calls.add(new TLToolCall("c2", "my_translate", new HashMap<>(Map.of("script_path", "hello.py"))));
        calls.add(new TLToolCall("c3", "daily_report", new HashMap<>(Map.of("task", "生成日报"))));
        calls.add(new TLToolCall("c4", "no_such_tool", new HashMap<>()));
        TLMsg resolveResp = mgr.checkMsgAction(null, ctxReq(AGENT_RESOLVETOOLCALLS,
                "tianlong", "s1", "r1").setParam(AI_P_TOOLCALLS, calls));
        List<TLToolExecutor.ToolTask> tasks = (List<TLToolExecutor.ToolTask>)
                (resolveResp == null ? null : resolveResp.getListParam("tasks", null));
        check("33 管理器只把允许的公共调用委托通用管理器", pm.lastResolveCalls != null
                && pm.lastResolveCalls.size() == 1
                && "pubToolA".equals(pm.lastResolveCalls.get(0).getFunctionName()));
        check("34 按原顺序返回全部任务", tasks != null && tasks.size() == 5);
        if (tasks != null && tasks.size() == 5) {
            TLToolExecutor.ToolTask t0 = tasks.get(0), t1 = tasks.get(1), t2 = tasks.get(2);
            TLToolExecutor.ToolTask t3 = tasks.get(3), t4 = tasks.get(4);
            check("35 公共任务保持通用执行提示默认值", "pubToolA".equals(t0.functionName)
                    && !t0.requiresApproval && !t0.authExempt);
            check("36 被用户停用的公共工具拒绝（不送通用管理器）",
                    "unknown_function".equals(t1.functionName)
                            && t1.precomputedOutput.contains("Function not found"));
            check("37 个人 Skill 任务带审批/授权提示", "my_translate".equals(t2.functionName)
                    && t2.module instanceof TLPersonalSkillAdapter && t2.authExempt
                    && t2.requiresApproval
                    && t2.approvalRuleId.startsWith("personal:skill:")
                    && t2.approvalDescription.contains("my_translate"));
            check("38 个人 Agent 任务免模块授权但不强制本身审批", "daily_report".equals(t3.functionName)
                    && t3.module instanceof TLPersonalAgentAdapter && t3.authExempt
                    && !t3.requiresApproval);
            check("39 未知工具返回预计算错误", "unknown_function".equals(t4.functionName)
                    && t4.precomputedOutput.contains("no_such_tool"));
        }

        // 删除个人工具后：本轮快照里仍有绑定，但解析前复核拒绝
        call(svc, "deleteAsset", Map.of("userId", "tianlong",
                "assetId", p2.getBinding("my_translate").assetId));
        TLMsg resolveAfterDel = mgr.checkMsgAction(null, ctxReq(AGENT_RESOLVETOOLCALLS,
                "tianlong", "s1", "r1").setParam(AI_P_TOOLCALLS,
                new ArrayList<>(List.of(new TLToolCall("x1", "my_translate",
                        new HashMap<>(Map.of("script_path", "hello.py")))))));
        List<TLToolExecutor.ToolTask> delTasks = (List<TLToolExecutor.ToolTask>)
                (resolveAfterDel == null ? null : resolveAfterDel.getListParam("tasks", null));
        check("40 删除个人工具后解析即拒绝调用", delTasks != null && delTasks.size() == 1
                && delTasks.get(0).precomputedOutput != null
                && delTasks.get(0).precomputedOutput.contains("不可用"));

        // 开关关闭 = 旧路径：管理器原样委托通用管理器
        svc.configSwitch = false;
        TLMsg offDefs = mgr.checkMsgAction(null, ctxReq(AGENT_GETFUNCTIONDEFS,
                "tianlong", "s2", "r2"));
        List<TLFunctionDefinition> offDefList = offDefs == null ? null
                : (List<TLFunctionDefinition>) offDefs.getListParam(AI_P_FUNCTIONDEFS, null);
        check("41 开关关闭时定义原样来自通用管理器", offDefList != null && offDefList.size() == 3);
        pm.lastResolveCalls = null;
        List<TLToolCall> offCalls = new ArrayList<>();
        offCalls.add(new TLToolCall("o1", "pubToolA", new HashMap<>()));
        offCalls.add(new TLToolCall("o2", "pubToolB", new HashMap<>()));
        TLMsg offResolve = mgr.checkMsgAction(null, ctxReq(AGENT_RESOLVETOOLCALLS,
                "tianlong", "s2", "r2").setParam(AI_P_TOOLCALLS, offCalls));
        List<TLToolExecutor.ToolTask> offTasks = offResolve == null ? null
                : (List<TLToolExecutor.ToolTask>) offResolve.getListParam("tasks", null);
        check("42 开关关闭时解析原样委托通用管理器", pm.lastResolveCalls != null
                && pm.lastResolveCalls.size() == 2 && offTasks != null && offTasks.size() == 2);

        // 公共目录查询（供 UI/AgentService）
        svc.configSwitch = true;
        pm.skills.add("skillA");
        pm.agents.add("agentA");
        pm.displayNames.put("pubToolA", "公共工具A");
        pm.displayNames.put("skillA", "技能A");
        TLMsg cat = mgr.checkMsgAction(null, new TLMsg().setAction(AGENT_GETPUBLICTOOLCATALOG));
        List<Map<String, Object>> catalogs = cat == null ? null
                : (List<Map<String, Object>>) cat.getParam("catalog");
        check("43 管理器提供公共工具目录（定义+列表合并）", catalogs != null
                && catalogs.stream().anyMatch(m -> "pubToolA".equals(m.get("name")))
                && catalogs.stream().anyMatch(m -> "skillA".equals(m.get("name")))
                && catalogs.stream().anyMatch(m -> "agentA".equals(m.get("name")))
                && catalogs.stream().allMatch(m ->
                String.valueOf(m.get("assetId")).startsWith("public:tool:")));
        check("43a 目录项携带人读 displayName（公共工具表显示 名称 而非函数/模块名）", catalogs != null
                && catalogs.stream().anyMatch(m -> "pubToolA".equals(m.get("name"))
                        && "公共工具A".equals(m.get("displayName")))
                && catalogs.stream().anyMatch(m -> "skillA".equals(m.get("name"))
                        && "技能A".equals(m.get("displayName")))
                && catalogs.stream().anyMatch(m -> "agentA".equals(m.get("name"))
                        && !m.containsKey("displayName")));
        pm.displayNames.clear();

        // 公共注册中心借用的工具按必选处理（不受用户关闭偏好影响；目录标 mandatory）
        pm.borrowed.add("pubToolB");
        TLPersonalToolProfile pb = mgr.compileProfile("tianlong", "aiagent_master", publicDefs(), null);
        check("43b 注册中心借用的公共工具按必选保留（用户关闭偏好不生效）",
                pb != null && pb.isPublicAllowed("pubToolB") && defNames(pb).contains("pubToolB"));
        Map<String, Object> catItem = new HashMap<>();
        catItem.put("assetId", TLUserToolManager.publicToolAssetId("pubToolB"));
        catItem.put("name", "pubToolB");
        catItem.put("mandatory", true);
        TLMsg decorated = call(svc, "decoratePublicCatalog", new HashMap<>(Map.of(
                "userId", "tianlong", "catalog", List.of(catItem))));
        List<Map<String, Object>> decTools = decorated == null ? null
                : (List<Map<String, Object>>) decorated.getParam("tools");
        check("43c 目录项带 mandatory 标记时按必选（enabled=true/canDisable=false）",
                decTools != null && decTools.size() == 1
                        && Boolean.TRUE.equals(decTools.get(0).get("mandatory"))
                        && Boolean.TRUE.equals(decTools.get(0).get("enabled"))
                        && Boolean.FALSE.equals(decTools.get(0).get("canDisable")));
        TLPersonalAgentAdapter autoBorrowAgent = pb != null && pb.getBinding("daily_report") != null
                && pb.getBinding("daily_report").module instanceof TLPersonalAgentAdapter
                ? (TLPersonalAgentAdapter) pb.getBinding("daily_report").module : null;
        check("43d 个人 Agent 自动继承借用公共工具（无需写入可用工具）",
                autoBorrowAgent != null
                        && autoBorrowAgent.getNarrowedProfile().isPublicAllowed("pubToolB")
                        && defNames(autoBorrowAgent.getNarrowedProfile()).contains("pubToolB")
                        && autoBorrowAgent.getNarrowedProfile().isPublicAllowed("pubToolA"));
        pm.borrowed.clear();
    }

    @SuppressWarnings("unchecked")
    static void testMcpValidation(Path tmp) {
        String tmpl = "filesystem|stdio|npx|-y @modelcontextprotocol/server-filesystem|MY_TOKEN|文件系统|true";
        MemService svc = new MemService(tmp.toString(), defaultPolicy(tmpl));
        svc.configSwitch = Boolean.TRUE;

        Map<String, Object> m = new HashMap<>();
        m.put("userId", "tianlong");
        m.put("functionName", "my_mcp");
        m.put("description", "我的文件 MCP");
        m.put("transport", "stdio");
        m.put("templateId", "filesystem");
        m.put("args", "--extra");
        m.put("env", Map.of("MY_TOKEN", "secret-value-xyz"));
        TLMsg r = call(svc, "saveMcp", m);
        check("44 个人 MCP 按模板保存", r.parseBoolean(RESULT, false));
        Map<String, Object> assetMap = (Map<String, Object>) r.getParam("asset");
        check("45 列表不回传凭据值", assetMap != null
                && !String.valueOf(assetMap.get("definition")).contains("secret-value-xyz"));
        TLMsg list = call(svc, "listAssets", Map.of("userId", "tianlong"));
        check("46 listAssets 不含凭据值", !String.valueOf(list.getParam("assets")).contains("secret-value-xyz"));

        Map<String, Object> noTmpl = new HashMap<>(m);
        noTmpl.put("functionName", "no_tmpl"); noTmpl.put("templateId", "not_exists");
        check("47 未知模板被拒绝", !call(svc, "saveMcp", noTmpl).parseBoolean(RESULT, true));

        Map<String, Object> badEnv = new HashMap<>(m);
        badEnv.put("functionName", "bad_env"); badEnv.put("env", Map.of("BAD-KEY", "x"));
        check("48 非法环境变量名被拒绝", !call(svc, "saveMcp", badEnv).parseBoolean(RESULT, true));

        Map<String, Object> notAllowedEnv = new HashMap<>(m);
        notAllowedEnv.put("functionName", "other_env"); notAllowedEnv.put("env", Map.of("OTHER", "x"));
        check("49 模板不允许的环境变量被拒绝", !call(svc, "saveMcp", notAllowedEnv).parseBoolean(RESULT, true));

        Map<String, Object> badUrl = new HashMap<>();
        badUrl.put("userId", "tianlong");
        badUrl.put("functionName", "remote_mcp");
        badUrl.put("description", "remote");
        badUrl.put("transport", "sse");
        badUrl.put("url", "http://127.0.0.1:8080/mcp");
        check("50 默认拒绝私网/本机远程 MCP",
                !call(svc, "saveMcp", badUrl).parseBoolean(RESULT, true));
        badUrl.put("url", "ftp://example.com/mcp");
        check("51 拒绝非 http(s) 远程 MCP", !call(svc, "saveMcp", badUrl).parseBoolean(RESULT, true));
    }

    static void testRevalidateAndPurge(Path tmp) throws Exception {
        MemService svc = new MemService(tmp.toString(), defaultPolicy(null));
        svc.configSwitch = Boolean.TRUE;
        byte[] z = makeZip(Map.of(
                "SKILL.md", "---\ndescription: 技能\n---\n",
                "scripts/a.py", "print('x')\n"));
        Map<String, Object> s = new HashMap<>();
        s.put("userId", "tianlong");
        s.put("functionName", "rev_skill");
        s.put("zipBase64", Base64.getEncoder().encodeToString(z));
        TLMsg r = call(svc, "saveSkillZip", s);
        Map<String, Object> asset = (Map<String, Object>) r.getParam("asset");
        String assetId = String.valueOf(asset.get("assetId"));
        long v = ((Number) asset.get("version")).longValue();

        check("52 复核通过（启用且版本一致）", svc.validatePersonalAsset(
                "tianlong", assetId, v, TLUserToolService.KIND_SKILL) == null);

        r = call(svc, "saveSkillZip", s);
        asset = (Map<String, Object>) r.getParam("asset");
        long v2 = ((Number) asset.get("version")).longValue();
        String stale = svc.validatePersonalAsset("tianlong", assetId, v, TLUserToolService.KIND_SKILL);
        check("53 旧版本调用被拒绝并提示下一轮", stale != null && stale.contains("已更新"));
        check("54 新版本复核通过", svc.validatePersonalAsset(
                "tianlong", assetId, v2, TLUserToolService.KIND_SKILL) == null);

        call(svc, "deleteAsset", Map.of("userId", "tianlong", "assetId", assetId));
        String deleted = svc.validatePersonalAsset("tianlong", assetId, v2, TLUserToolService.KIND_SKILL);
        check("55 删除后复核拒绝（工具已不可用）", deleted != null && deleted.contains("不可用"));

        byte[] z2 = makeZip(Map.of(
                "SKILL.md", "---\ndescription: 技能2\n---\n",
                "scripts/a.py", "print('x')\n"));
        Map<String, Object> s2 = new HashMap<>(s);
        s2.put("functionName", "rev_skill2");
        s2.put("zipBase64", Base64.getEncoder().encodeToString(z2));
        asset = (Map<String, Object>) call(svc, "saveSkillZip", s2).getParam("asset");
        String aid2 = String.valueOf(asset.get("assetId"));
        check("56 他人不能删除我的个人工具", !call(svc, "deleteAsset",
                Map.of("userId", "xiaoming", "assetId", aid2)).parseBoolean(RESULT, true));

        call(svc, "setPublicToolEnabled", new HashMap<>(Map.of(
                "userId", "tianlong",
                "assetId", TLUserToolManager.publicToolAssetId("pubToolA"), "enabled", false)));
        TLMsg purge = svc.purgeUserData(new TLMsg().setAction("purgeUserData")
                .setParam("phase", "memory").setParam("userId", "tianlong"));
        check("57 用户清理删除资产/偏好/文件", purge.parseBoolean(RESULT, false)
                && svc.assets.values().stream().noneMatch(a -> "tianlong".equals(a.userId))
                && !Files.exists(tmp.resolve("tianlong/personal"))
                && svc.prefs.keySet().stream().noneMatch(k -> k.startsWith("tianlong|")));
    }

    // ======================== 个人 Agent 受限执行 / 控制中心开关 ========================

    static class FakeProvider extends TLLlmProvider {
        TLMsg lastRequest;
        TLMsg response;
        FakeProvider(TLMsg response) {
            super("fakePersonalProvider");
            this.response = response;
            this.defaultModel = "fake-model";
        }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            if (LLM_GETDEFAULTMODEL.equals(msg.getAction())) {
                return createMsg().setParam(RESULT, true).setParam(AI_P_MODEL, "fake-model");
            }
            lastRequest = msg;
            return response;
        }
        @Override protected TLMsg completion(Object fromWho, TLMsg msg) { return response; }
        @Override protected TLMsg completionStream(Object fromWho, TLMsg msg) { return response; }
        @Override protected TLMsg listModels(Object fromWho, TLMsg msg) { return createMsg(); }
        @Override protected okhttp3.Callback createStreamCallback(
                String resultFor, String resultAction, String sessionId, TLMsg msg) { return null; }
        @Override public String buildRequestBody(TLMsg msg, java.util.List<TLConversationHistory> messages,
                                                 java.util.List<TLFunctionDefinition> tools, boolean stream) { return ""; }
        @Override public TLMsg parseResponse(String responseBody, TLMsg originalMsg) { return createMsg(); }
        @Override protected String getCompletionsPath() { return "/v1/chat/completions"; }
    }

    static class TestHostAgent extends TLAiAgent {
        TestHostAgent() { super("personalHostTest"); }
        void wire(TLLlmProvider provider, TLToolExecutor exec) {
            this.llmProvider = provider;
            this.toolExecutor = exec;
        }
    }

    @SuppressWarnings("unchecked")
    static void testPersonalAgentRunner() {
        TLMsg llmResp = new TLMsg().setParam(RESULT, true)
                .setParam(AI_P_RESPONSE, "已生成日报")
                .setParam(AI_P_FINISH_REASON, "stop");
        FakeProvider provider = new FakeProvider(llmResp);
        TestHostAgent host = new TestHostAgent();
        host.wire(provider, new TLToolExecutor("fakeExecForPersonal"));

        TLPersonalAsset asset = new TLPersonalAsset();
        asset.userId = "tianlong";
        asset.assetId = "pa_agent_test";
        asset.kind = TLUserToolService.KIND_AGENT;
        asset.functionName = "daily_report";
        asset.description = "日报助手";
        asset.version = 1;
        asset.status = "active";
        asset.definition.put("instruction", "只输出日报正文");
        asset.definition.put("tools", List.of("pubToolA"));
        List<TLFunctionDefinition> pdefs = new ArrayList<>();
        pdefs.add(TLFunctionDefinition.fromSkill("pubToolA", "公共工具 A", Map.of()));
        TLPersonalToolProfile callerProfile = new TLPersonalToolProfile(
                "tianlong", "aiagent_master", pdefs, new LinkedHashMap(), Set.of("pubToolA"));
        TLPersonalAgentAdapter adapter = new TLPersonalAgentAdapter(null, host, asset, callerProfile);

        TLMsg execMsg = new TLMsg().setAction(PERSONAL_AGENT_EXECUTE)
                .setParam(AI_P_SKILLINPUT, new HashMap<>(Map.of("task", "生成本周日报告")))
                .setSystemParam(AI_P_SESSIONID, "sess-1")
                .setSystemParam("rootSessionId", "sess-1")
                .setSystemParam("userId", "tianlong")
                .setSystemParam(AI_P_ROUNDID, "r-1");
        TLMsg r = adapter.checkMsgAction(null, execMsg);
        check("58 个人 Agent 受限执行返回结果", r != null && r.parseBoolean(RESULT, false)
                && r.getStringParam(AI_P_SKILLOUTPUT, "").contains("已生成日报"));
        check("59 个人 Agent 继承 Provider 并带收窄工具定义", provider.lastRequest != null
                && provider.lastRequest.getStringParam(AI_P_MODEL, "").equals("fake-model")
                && ((List<?>) provider.lastRequest.getListParam(AI_P_FUNCTIONDEFS, List.of())).size() == 1);
        List<Map<String, Object>> hist = provider.lastRequest.getListParam(AI_P_MESSAGEHISTORY, List.of());
        TLConversationHistory sysMsg = null, userMsg = null;
        for (Object o : hist) {
            if (!(o instanceof TLConversationHistory)) continue;
            TLConversationHistory h = (TLConversationHistory) o;
            if (h.getRole() == TLConversationHistory.Role.system) sysMsg = h;
            if (h.getRole() == TLConversationHistory.Role.user) userMsg = h;
        }
        check("60 个人 Agent 提示词=基础安全提示+个人指令，仅本轮 task",
                sysMsg != null && sysMsg.getContent().contains("个人子 Agent")
                        && sysMsg.getContent().contains("只输出日报正文")
                        && userMsg != null && "生成本周日报告".equals(userMsg.getContent()));
        TLMsg empty = adapter.checkMsgAction(null, new TLMsg().setAction(PERSONAL_AGENT_EXECUTE)
                .setParam(AI_P_SKILLINPUT, new HashMap<>(Map.of("task", " ")))
                .setSystemParam(AI_P_SESSIONID, "sess-1")
                .setSystemParam("userId", "tianlong"));
        check("61 个人 Agent 空 task 拒绝", empty != null && !empty.parseBoolean(RESULT, true));
    }

    static class TestCc extends cn.tianlong.tlobject.modules.TLControlCenter {
        TestCc() { super("testCc"); }
        void loadParams(Map<String, String> p) {
            params = new HashMap<>(p);
            setModuleParams();
        }
        TLMsg queryPolicy() {
            return checkMsgAction(null, createMsg().setAction("featurePolicy"));
        }
    }

    static void testControlCenterFeaturePolicy() {
        TestCc cc = new TestCc();
        cc.loadParams(new HashMap<>());
        TLMsg r = cc.queryPolicy();
        check("62 控制中心未配置时 configured=false",
                r != null && !r.parseBoolean("configured", true));
        Map<String, String> p = new HashMap<>();
        p.put("userPersonalization", "true");
        cc.loadParams(p);
        r = cc.queryPolicy();
        check("63 控制中心配置 userPersonalization=true 解析生效",
                r.parseBoolean("configured", false) && r.parseBoolean("userPersonalization", false));
        p.put("userPersonalization", "maybe");
        cc.loadParams(p);
        r = cc.queryPolicy();
        check("64 非法布尔值视为未配置", !r.parseBoolean("configured", true));
    }

    static final String SETTING_USER_PERSONALIZATION = "userPersonalization";

    @SuppressWarnings("unchecked")
    static void testPersonalMcpEndToEnd(Path tmp) throws Exception {
        String javaExe = System.getProperty("java.home") + java.io.File.separator + "bin"
                + java.io.File.separator + "java";
        String cp = System.getProperty("java.class.path");
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("id", "fake");
        t.put("name", "Fake MCP");
        t.put("transport", "stdio");
        t.put("command", javaExe);
        t.put("args", List.of("-cp", cp, "cn.tianlong.tlobject.aiagent.mcp.TLMcpSelfTest",
                "--fake-mcp-server"));
        String tmplJson = new com.google.gson.Gson().toJson(List.of(t));
        MemService svc = new MemService(tmp.toString(), defaultPolicy(tmplJson));
        svc.configSwitch = Boolean.TRUE;
        FakePublicManager pm = new FakePublicManager(publicDefs());
        TLUserToolManager mgr = newManager(svc, pm);

        Map<String, Object> m = new HashMap<>();
        m.put("userId", "tianlong");
        m.put("functionName", "mymcp");
        m.put("description", "假 MCP");
        m.put("transport", "stdio");
        m.put("templateId", "fake");
        TLMsg sr = call(svc, "saveMcp", m);
        check("65 个人 MCP 保存成功（模板 JSON）", sr.parseBoolean(RESULT, false));

        TLPersonalToolProfile profile = mgr.compileProfile("tianlong", "aiagent_master", publicDefs(), null);
        TLPersonalToolBinding b = profile == null ? null : profile.getBinding("mymcp_echo");
        check("66 个人 MCP 工具发现并加入生效集", b != null
                && TLUserToolService.KIND_MCP.equals(b.kind) && "echo".equals(b.nativeName));
        TLMsg er = null;
        if (b != null && b.module instanceof TLPersonalMcpAdapter) {
            TLPersonalMcpAdapter adapter = (TLPersonalMcpAdapter) b.module;
            TLMsg req = adapter.createMsg().setAction(MCP_CALLTOOL)
                    .setParam(AI_P_TOOLNAME, "echo")
                    .setParam(AI_P_TOOLARGUMENTS, new HashMap<>(Map.of("text", "hi")))
                    .setSystemParam("userId", "tianlong");
            er = adapter.checkMsgAction(null, req);
        }
        check("67 个人 MCP 工具调用返回结果", er != null && er.parseBoolean(RESULT, false)
                && er.getStringParam(AI_P_SKILLOUTPUT, "").contains("ECHO"));
        svc.closeMcpHolders("tianlong", null);
    }

    static class FakeCatalogAgent extends TLBaseModule {
        FakeCatalogAgent() { super("fakeCatalogAgent"); }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            if (AGENT_GETPUBLICTOOLCATALOG.equals(msg.getAction())) {
                return createMsg().setParam(RESULT, true).setParam("catalog", publicCatalog());
            }
            return null;
        }
    }

    /** 模拟对话 Agent：通用 toolManager 不实现 AGENT_GETPUBLICTOOLCATALOG（无响应）。 */
    static class FakeNoCatalogAgent extends TLBaseModule {
        FakeNoCatalogAgent() { super("dialogAgent"); }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
    }

    static class TestAgentService extends TLAgentService {
        TestAgentService() { super("agentServicePersonalTest"); }
        void register(String name, Object m) { modules.put(name, m); }
        void setParamsForTest(HashMap<String, String> p) { this.params = p; }
    }

    @SuppressWarnings("unchecked")
    static void testAgentServicePersonalWrappers(Path tmp) {
        MemService svc = new MemService(tmp.toString(), defaultPolicy(null));
        svc.configSwitch = Boolean.TRUE;
        TestAgentService as = new TestAgentService();
        as.register("userToolService", svc);
        as.register("aiagent", new FakeCatalogAgent());

        TLMsg pol = as.checkMsgAction(null, as.createMsg().setAction("personalizationPolicy"));
        check("68 agentService 透传开关策略", pol != null && pol.parseBoolean("success", false)
                && ((Map<String, Object>) pol.getParam("data")).get("enabled").equals(Boolean.TRUE));

        TLMsg tools = as.checkMsgAction(null, as.createMsg().setAction("personalTools")
                .setParam("userId", "tianlong"));
        Map<String, Object> data = tools == null ? null : (Map<String, Object>) tools.getParam("data");
        check("69 agentService personalTools 合并公共目录与个人工具", tools != null
                && tools.parseBoolean("success", false) && data != null
                && Boolean.TRUE.equals(data.get("enabled"))
                && ((List<?>) data.get("publicTools")).size() == 2
                && data.get("assets") instanceof List);

        TLMsg save = as.checkMsgAction(null, as.createMsg().setAction("personalToolSaveAgent")
                .setParam("userId", "tianlong")
                .setParam("functionName", "svc_agent")
                .setParam("description", "包装测试")
                .setParam("instruction", "完成测试")
                .setParam("tools", List.of("pubToolA")));
        check("70 agentService 保存个人 Agent", save != null && save.parseBoolean("success", false));
        svc.configSwitch = false;
        TLMsg denied = as.checkMsgAction(null, as.createMsg().setAction("personalToolSaveAgent")
                .setParam("userId", "tianlong").setParam("functionName", "svc_agent2")
                .setParam("description", "d").setParam("instruction", "i"));
        check("71 开关关闭时 agentService 个人写操作被拒绝", denied != null
                && !denied.parseBoolean("success", true));

        // 加上 dialogAgent 后：默认目标 Agent 是对话 Agent（通用 toolManager 不实现公共目录查询），
        // 通过 publicToolCatalogAgent 指向使用 userToolManager 的业务总控，个人工具页仍能读公共目录
        svc.configSwitch = Boolean.TRUE;
        TestAgentService asNoCatalog = new TestAgentService();
        HashMap<String, String> p1 = new HashMap<>();
        p1.put("agentModule", "dialogAgent");
        asNoCatalog.setParamsForTest(p1);
        asNoCatalog.setModuleParams();
        asNoCatalog.register("userToolService", svc);
        asNoCatalog.register("dialogAgent", new FakeNoCatalogAgent());
        TLMsg failTools = asNoCatalog.checkMsgAction(null, asNoCatalog.createMsg().setAction("personalTools")
                .setParam("userId", "tianlong"));
        check("71b 默认目标为 dialogAgent（不实现公共目录）时 personalTools 失败（复现问题）",
                failTools != null && !failTools.parseBoolean("success", true)
                        && String.valueOf(failTools.getParam("error")).contains("目标 Agent 不可用"));

        TestAgentService asCatalog = new TestAgentService();
        HashMap<String, String> p2 = new HashMap<>();
        p2.put("agentModule", "dialogAgent");
        p2.put("publicToolCatalogAgent", "aiagent_master");
        asCatalog.setParamsForTest(p2);
        asCatalog.setModuleParams();
        asCatalog.register("userToolService", svc);
        asCatalog.register("dialogAgent", new FakeNoCatalogAgent());
        asCatalog.register("aiagent_master", new FakeCatalogAgent());
        TLMsg okTools = asCatalog.checkMsgAction(null, asCatalog.createMsg().setAction("personalTools")
                .setParam("userId", "tianlong"));
        Map<String, Object> okData = okTools == null ? null : (Map<String, Object>) okTools.getParam("data");
        check("71c 配置 publicToolCatalogAgent 后，dialogAgent 为聊天目标仍能读公共工具目录",
                okTools != null && okTools.parseBoolean("success", false) && okData != null
                        && okData.get("publicTools") instanceof List
                        && ((List<?>) okData.get("publicTools")).size() == 2);
    }

    static void testSecretCrypto(Path tmp) {
        Path key = tmp.resolve(".personal_secret.key");
        String enc = TLPersonalSecretCrypto.encrypt("{\"env\":{\"TOKEN\":\"abc\"}}", key);
        check("72 凭据密文不以明文存储", enc != null && enc.startsWith("enc:v1:")
                && !enc.contains("TOKEN") && !enc.contains("abc"));
        check("73 凭据可解密还原", "{\"env\":{\"TOKEN\":\"abc\"}}"
                .equals(TLPersonalSecretCrypto.decrypt(enc, key)));
        check("74 篡改密文解密失败", "".equals(
                TLPersonalSecretCrypto.decrypt(enc.substring(0, enc.length() - 2) + "AA", key)));
        check("75 非密文原样返回", "plain".equals(TLPersonalSecretCrypto.decrypt("plain", key)));
        try { Files.deleteIfExists(key); } catch (IOException ignored) {}
    }

    public static class FakeDatabase extends TLBaseModule {
        public FakeDatabase(String name) { super(name); }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            return createMsg().setParam(RESULT, false);
        }
    }

    public static class TestBaseSkill extends TLBaseSkill {
        public TestBaseSkill() { super(); }
        public TestBaseSkill(String name) { super(name); }
        public TestBaseSkill(String name, TLObjectFactory factory) { super(name, factory); }
        @Override protected TLMsg execute(Object fromWho, TLMsg msg) {
            return createMsg().setParam(RESULT, true).setParam(AI_P_SKILLOUTPUT, "ECHO");
        }
    }

    @SuppressWarnings("unchecked")
    static void testFactoryComposition(Path tmp) throws Exception {
        Path dir = tmp.resolve("factory");
        Files.createDirectories(dir);
        String factoryXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<moduleConfig>\n"
                + "  <params><ifLog value=\"false\"/><defaultLogModule value=\"noSuchLogModule\"/></params>\n"
                + "  <commonParams><ifLog value=\"false\"/></commonParams>\n"
                + "  <modules>\n"
                + "    <module name=\"toolManager\" classfile=\"cn.tianlong.tlobject.aiagent.TLToolManager\" singleton=\"false\"/>\n"
                + "    <module name=\"userToolManager\" classfile=\"cn.tianlong.tlobject.aiagent.TLUserToolManager\" singleton=\"false\"/>\n"
                + "    <module name=\"userToolService\" classfile=\"cn.tianlong.tlobject.aiagent.TLUserToolService\" singleton=\"true\"/>\n"
                + "    <module name=\"database\" classfile=\"cn.tianlong.tlobject.aiagent.TLUserPersonalizationSelfTest$FakeDatabase\" singleton=\"true\"/>\n"
                + "    <module name=\"testSkill\" classfile=\"cn.tianlong.tlobject.aiagent.TLUserPersonalizationSelfTest$TestBaseSkill\" singleton=\"true\"/>\n"
                + "    <module name=\"publicToolRegistry\" classfile=\"cn.tianlong.tlobject.aiagent.TLPublicToolRegistry\" singleton=\"true\"/>\n"
                + "    <module name=\"agent\" classfile=\"cn.tianlong.tlobject.aiagent.TLAiAgent\" singleton=\"true\" configfile=\"agent_config.xml\"/>\n"
                + "    <module name=\"agentNoBorrow\" classfile=\"cn.tianlong.tlobject.aiagent.TLAiAgent\" singleton=\"true\" configfile=\"agent_noborrow_config.xml\"/>\n"
                + "  </modules>\n"
                + "</moduleConfig>\n";
        String agentXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<moduleConfig>\n"
                + "  <params><ifLog value=\"false\"/><toolManagerClass value=\"userToolManager\"/></params>\n"
                + "  <skills>\n"
                + "    <skill name=\"echoSkill\" sameClassAs=\"testSkill\" statup=\"true\" skillName=\"echo_tool\" skillDescription=\"echo test\"/>\n"
                + "  </skills>\n"
                + "</moduleConfig>\n";
        String agentNoBorrowXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<moduleConfig>\n"
                + "  <params><ifLog value=\"false\"/><toolManagerClass value=\"userToolManager\"/>"
                + "<borrowPublicTools value=\"false\"/></params>\n"
                + "  <skills>\n"
                + "    <skill name=\"echoSkill\" sameClassAs=\"testSkill\" statup=\"true\" skillName=\"echo_tool\" skillDescription=\"echo test\"/>\n"
                + "  </skills>\n"
                + "</moduleConfig>\n";
        String publicXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<moduleConfig><skills>\n"
                + "  <skill name=\"pubEcho\" sameClassAs=\"testSkill\" statup=\"true\" skillName=\"public_echo\" skillDescription=\"公共回声\"/>\n"
                + "</skills></moduleConfig>\n";
        Files.write(dir.resolve("moduleFactory_config.xml"), factoryXml.getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("agent_config.xml"), agentXml.getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("agent_noborrow_config.xml"), agentNoBorrowXml.getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("publicToolRegistry_config.xml"), publicXml.getBytes(StandardCharsets.UTF_8));
        String configDir = dir.toAbsolutePath().toString() + java.io.File.separator;
        TLObjectFactory factory = new TLObjectFactory("userMgrFactory",
                configDir + "moduleFactory_config.xml", configDir);
        factory.startFactory(null, null);
        try {
            factory.getModule("publicToolRegistry");
            Object agent = factory.getModule("agent");
            check("76 配置 toolManagerClass=userToolManager 生效", agent instanceof TLAiAgent);
            java.lang.reflect.Field tmF = TLAiAgent.class.getDeclaredField("toolManager");
            tmF.setAccessible(true);
            Object tm = agent == null ? null : tmF.get(agent);
            check("77 Agent 使用多用户工具管理器（契约不变）", tm instanceof TLUserToolManager);
            if (tm instanceof TLUserToolManager) {
                TLUserToolManager mgr = (TLUserToolManager) tm;
                check("78 多用户管理器内部组合通用管理器并加载公共工具",
                        mgr.publicManager != null);
                TLMsg defs = factory.putMsg(mgr, mgr.createMsg().setAction(AGENT_GETFUNCTIONDEFS)
                        .setParam("userId", "tianlong").setParam(AI_P_SESSIONID, "s1")
                        .setParam(AI_P_ROUNDID, "r1").setParam("agentName", "agent"));
                List<TLFunctionDefinition> list = defs == null ? null
                        : (List<TLFunctionDefinition>) defs.getListParam(AI_P_FUNCTIONDEFS, null);
                check("79 开关关闭时经多用户管理器原样拿到公共工具定义", list != null
                        && list.stream().anyMatch(d -> d != null && "echo_tool".equals(d.getName())));
                check("80 多用户管理器默认透传借用公共工具（含注册中心工具）", list != null
                        && list.stream().anyMatch(d -> d != null && "public_echo".equals(d.getName())));

                Object agentNB = factory.getModule("agentNoBorrow");
                Object tmNB = agentNB == null ? null : tmF.get(agentNB);
                if (tmNB instanceof TLUserToolManager) {
                    TLUserToolManager mgrNB = (TLUserToolManager) tmNB;
                    TLMsg defsNB = factory.putMsg(mgrNB, mgrNB.createMsg().setAction(AGENT_GETFUNCTIONDEFS)
                            .setParam("userId", "tianlong").setParam(AI_P_SESSIONID, "s1")
                            .setParam(AI_P_ROUNDID, "r1").setParam("agentName", "agentNoBorrow"));
                    List<TLFunctionDefinition> listNB = defsNB == null ? null
                            : (List<TLFunctionDefinition>) defsNB.getListParam(AI_P_FUNCTIONDEFS, null);
                    check("81 多用户管理器透传 borrowPublicTools=false（不借公共工具）",
                            listNB != null
                                    && listNB.stream().anyMatch(d -> d != null && "echo_tool".equals(d.getName()))
                                    && listNB.stream().noneMatch(d -> d != null && "public_echo".equals(d.getName())));
                } else {
                    check("81 多用户管理器透传 borrowPublicTools=false（不借公共工具）", false);
                }
            }
        } finally {
            // 不调用 factory.shutdown：其内部 System.exit 会终止自测进程并跳过汇总；
            // 测试模块均为轻量静态对象，进程退出即回收。
        }
    }

    // ======================== 工具 ========================

    static List<String> defNames(TLPersonalToolProfile p) {
        List<String> names = new ArrayList<>();
        if (p == null) return names;
        for (TLFunctionDefinition d : p.getDefinitions())
            if (d != null && d.getName() != null) names.add(d.getName());
        return names;
    }

    static byte[] makeZip(Map<String, String> files) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos)) {
            for (Map.Entry<String, String> e : files.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (java.util.stream.Stream<Path> st = Files.walk(dir)) {
            st.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
