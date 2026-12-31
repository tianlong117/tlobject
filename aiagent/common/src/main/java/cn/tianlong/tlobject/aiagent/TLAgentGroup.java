package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.aiagent.group.GroupCheckpointStore;
import cn.tianlong.tlobject.aiagent.group.TLGroupCheckpointer;
import cn.tianlong.tlobject.aiagent.group.TLGroupSnapshot;
import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLModuleConfig;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.db.TLDatabase;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.utils.TLDataUtils;
import cn.tianlong.tlobject.utils.TLMsgUtils;
import cn.tianlong.tlobject.utils.TLXmlConfigWriter;
import org.xmlpull.v1.XmlPullParser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Group Agent 模块：把一组成员 agent 当作一个子 agent 对外提供服务。
 * 对 master 而言就是一个普通子 agent（进 subAgents，接收 AGENT_CHAT），
 * 创建路径无任何特判：类由配置决定（classfile/sameClassAs），
 * 组有自己的配置文件 {name}_config.xml（TLBaseModule 自动发现）。
 * 内部按 mode 调度成员：
 * - sequential: 串行，前一步输出 → 下一步输入
 * - parallel:   并发，putMsgGroupByThread 一发全发，等齐合并结果
 *
 * 成员是本 group 的私有实例，由组自己初始化（与 TLAiAgent.initAgents 对称）：
 * 自身配置的 <agents> 名单即成员列表（保序，名单顺序即 sequential 执行顺序），
 * 条目只含创建所需项（sameClassAs/classfile/statup 等），
 * 成员详细配置在各自的 {member}_config.xml 中自治管理。
 * 运行时也可经 AGENT_REGISTERAGENT 消息动态追加成员
 * （AI_P_AGENTNAME + AI_P_AGENTCONFIG，与 TLAiAgent.registerAgent 同一契约）。
 *
 * md 文件也由组自己读（与 TLAiAgent.loadAgentMd 同构发现链）：
 * frontmatter description 合并进 agentDescription，master 生成 delegate_to
 * 描述时经 AGENT_GETDESCRIPTION 消息获取；组无 LLM 无 context，正文忽略。
 *
 * 监理（supervisor，可选）：名单中 role="supervisor" 标记的成员（普通 LLM agent，
 * 不进调度名单）。成员执行完后，组把 任务+各成员结果+输出契约 发给监理审核：
 * 达标 → 监理输出面向用户的最终统一结果（组黑盒统一输出）；
 * 不达标 → 监理输出 {"retry":{"成员名":"反馈"}}，组重跑被点名成员（输入追加反馈）再审，
 * 最多 maxReviewRounds 轮（默认 1），轮次用尽返回当前拼接结果。
 * 审核业务标准写在监理自己的 md/system prompt 里，组代码只带 JSON 输出契约。
 * 不配监理时保持原行为（parallel 拼接 / sequential 返回末步输出）。
 *
 * 创建日期：2026/7/16
 * 作者:tianlong
 */
public class TLAgentGroup extends TLBaseModule
        implements TLAiAgentParamString, IAgentCapable, IUserDataPurgeable {

    /** 成员名列表（自身配置 <agents> 名单顺序；运行时 registerAgent 追加），不含监理 */
    protected String[] memberNames;

    // ======================== Checkpoint（组级断点） ========================

    /** checkpoint 开关（配置 checkpointEnabled，默认 true；显式 false 可关闭） */
    protected boolean checkpointEnabled = true;

    /** 暂停态（INTERRUPTED）的恢复 TTL，毫秒（配置 checkpointTtlMs，默认 24h） */
    protected long checkpointTtlMs = 86_400_000L;
    /** 启动清扫开关（配置 sweepStaleRunsOnStart，默认 true=单实例前提；多实例共享检查点库设为 false） */
    protected boolean sweepStaleRunsOnStart = true;

    protected volatile GroupCheckpointStore checkpointStore;
    protected boolean checkpointStoreInitFailed;

    /** 进程内 resume 防并发（同一 threadId 只允许一个恢复在跑） */
    private final Set<String> resumingThreadIds = ConcurrentHashMap.newKeySet();

    /** 本进程活跃 run：baseSession → 运行上下文（stopChat / resume 判活） */
    private final Map<String, RunContext> activeRuns = new ConcurrentHashMap<>();

    /** 2026-12-31 审计1231-4 G2：同会话并发调用守卫（baseSession 占位）——成员派生会话按
     *  group_member_sid 命名，同会话并发两个组运行会撞成员的"会话使用中"并互相覆盖运行态 */
    private final Set<String> activeGroupSessions = ConcurrentHashMap.newKeySet();

    /**
     * 停止早于组 chat 建立 RunContext 的窗口：sessionId → 停止时间戳（5s 内有效）。
     * 用户"发出后立刻停止"时，stopChat 可能先于 activeRuns.put 到达；没有这个标记，
     * 组会继续跑完并落 COMPLETED，之后「继续」就找不到可续 run。
     */
    private final Map<String, Long> pendingStops = new ConcurrentHashMap<>();

    /** pendingStops 的生效窗口（毫秒）：覆盖工具派发/组启动间隙，避免误杀下一轮 */
    private static final long PENDING_STOP_WINDOW_MS = 5_000L;

    /** 调度模式：sequential | parallel */
    protected String mode = "sequential";
    /** 直出选项：作为工具被调用时，结果不需上游 LLM 再加工，原样直达最终用户（配置 directOutput，默认 false） */
    protected boolean directOutput = false;

    /** parallel 模式等待超时（毫秒） */
    protected int waitTime = 120000;

    /** 监理成员名（名单 role="supervisor" 标记；审核+汇总，不进调度名单），null 表示无监理 */
    protected String supervisorName;

    /** 监理审核最大重跑轮次（params maxReviewRounds，默认 1） */
    protected int maxReviewRounds = 1;

    /** 进度是否发布到 msgBus（配置 progressToBus，默认 true） */
    protected boolean progressToBus = true;

    /** 本组描述（XML description 参数 + md frontmatter 合并），master 经 AGENT_GETDESCRIPTION 消息读取 */
    protected String agentDescription;

    /** 组 md 文件路径（XML 显式配置 agentMd，未配则自动发现 {configDir}md/{name}.md） */
    protected String agentMdPath;

    /** JSON 解析（宽容解析监理 retry 指令） */
    protected com.google.gson.Gson gson = new com.google.gson.Gson();

    public TLAgentGroup() { super(); }
    public TLAgentGroup(String name) { super(name); }
    public TLAgentGroup(String name, TLObjectFactory modulefactory) { super(name, modulefactory); }

    @Override
    protected Object setConfig() {
        myConfig config = new myConfig(configFile, moduleFactory.getConfigDir());
        mconfig = config;
        super.setConfig();
        return config;
    }

    /** 工厂 commonParams 中的控制中心名；未配置为 null（启动时解析一次） */
    private String controlCenterName;

    @Override
    protected void setModuleParams() {
        if (params != null) {
            controlCenterName = getParamNonEmpty(CONTROLCENTER_NAME);
            mode = getParamNonEmpty("mode", mode);
            if (params.get("directOutput") != null)
                directOutput = "true".equals(params.get("directOutput"));
            if (params.get("waitTime") != null) {
                try { waitTime = Integer.parseInt(params.get("waitTime")); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("maxReviewRounds") != null) {
                try { maxReviewRounds = Integer.parseInt(params.get("maxReviewRounds")); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("progressToBus") != null)
                progressToBus = "true".equals(params.get("progressToBus"));
            agentDescription = getParamNonEmpty("description", agentDescription);
            agentMdPath = getParamNonEmpty("agentMd", agentMdPath);
            if (params.get("checkpointEnabled") != null)
                checkpointEnabled = "true".equals(params.get("checkpointEnabled"));
            if (params.get("checkpointTtlMs") != null) {
                try { checkpointTtlMs = Long.parseLong(params.get("checkpointTtlMs").trim()); }
                catch (NumberFormatException ignored) {}
            }
            // 多实例共享检查点库时设 false：启动清扫按"本进程启动前的 RUNNING"启发式会误杀
            // 其它实例上的活运行（延迟快照的长节点）→ 收口 INTERRUPTED，与该实例 CAS 冲突
            if (params.get("sweepStaleRunsOnStart") != null)
                sweepStaleRunsOnStart = "true".equalsIgnoreCase(params.get("sweepStaleRunsOnStart").trim());
        }
        if (!"sequential".equals(mode) && !"parallel".equals(mode) && !"vote".equals(mode)) {
            putLog("Group " + name + " unknown mode '" + mode + "', fallback to sequential",
                    LogLevel.WARN);
            mode = "sequential";
        }
        // 误配负数会让审核循环语义不成立，统一按 0 轮处理
        if (maxReviewRounds < 0) maxReviewRounds = 0;
        // 自动加载本组的 md 文件（组自己读，与 TLAiAgent 对称）
        loadAgentMd();
    }

    /** 生产实现：DB 表；自测覆盖为内存实现。返回 null 表示存储不可用。 */
    protected GroupCheckpointStore createCheckpointStore() {
        IObject runs = TLDatabase.getTable("aiGroupRuns", this);
        IObject checkpoints = TLDatabase.getTable("aiGroupCheckpoints", this);
        if (runs == null || checkpoints == null) return null;
        return new TLGroupCheckpointer(this, runs, checkpoints);
    }

    /** 惰性初始化（未启用返回 null）。初始化失败 = 告警 + 本次及以后按未启用运行。 */
    protected GroupCheckpointStore getCheckpointStore() {
        if (!checkpointEnabled) return null;
        GroupCheckpointStore s = checkpointStore;
        if (s != null) return s;
        if (checkpointStoreInitFailed) return null;
        synchronized (this) {
            if (checkpointStore != null) return checkpointStore;
            if (checkpointStoreInitFailed) return null;
            try {
                GroupCheckpointStore created = createCheckpointStore();
                if (created == null) {
                    checkpointStoreInitFailed = true;
                    putLog("Group [" + name + "] checkpoint enabled but database tables unavailable"
                            + " (aiGroupRuns/aiGroupCheckpoints); running WITHOUT checkpoint",
                            LogLevel.WARN);
                    return null;
                }
                if (sweepStaleRunsOnStart) created.sweepStaleRuns();
                checkpointStore = created;
                return created;
            } catch (Throwable t) {
                checkpointStoreInitFailed = true;
                putLog("Group [" + name + "] checkpoint init failed: " + t, LogLevel.WARN);
                return null;
            }
        }
    }

    public boolean isCheckpointEnabled() { return checkpointEnabled; }

    @Override
    protected TLBaseModule init() {
        return this;
    }

    /** 本组描述（XML description + md frontmatter），master 与列表展示读取。 */
    public String getAgentDescription() {
        return agentDescription;
    }

    @Override
    public void runStartMsg() {
        initMembers();
        super.runStartMsg();
        if (memberNames == null || memberNames.length == 0)
            putLog("Group " + name + " has no members", LogLevel.WARN);
    }

    /**
     * 自动加载本组的 md 文件（与 TLAiAgent.loadAgentMd 同构，组自己读自己的 md）。
     * 查找顺序：1. XML 显式配置 agentMd 路径；2. {configDir}md/{groupName}.md。
     * 组无 LLM 无 context，只取 frontmatter description 合并进 agentDescription
     * （XML 描述在前，md 追加在后，contains 去重），正文无消费方，忽略。
     */
    protected void loadAgentMd() {
        String content = null;
        if (agentMdPath != null && !agentMdPath.isEmpty())
            content = TLMdFileLoader.readFileOrResource(agentMdPath, this.getClass());
        if (content == null)
            content = TLMdFileLoader.readFileOrResource(
                    moduleFactory.getConfigDir() + "md/" + name + ".md", this.getClass());
        if (content == null || content.trim().isEmpty()) return;

        String fmDescription = TLMdFileLoader.parseFrontmatterDescription(content);
        if (fmDescription == null || fmDescription.isEmpty()) return;
        if (agentDescription == null || agentDescription.isEmpty())
            agentDescription = fmDescription;
        else if (!agentDescription.contains(fmDescription))
            agentDescription = agentDescription + "\n" + fmDescription;
        putLog("Group md loaded: " + name, LogLevel.DEBUG);
    }

    /**
     * 从自身配置的 <agents> 名单初始化成员（与 TLAiAgent.initAgents 对称）。
     * 名单 LinkedHashMap 保序，顺序即 sequential 执行顺序；
     * cfg 注入 modulesClass/modulesParams 后 getMyModule 创建私有实例，
     * 类解析走工厂既有机制（classfile/sameClassAs），代码不硬编码类名。
     * role="supervisor" 的条目创建为监理（不进调度名单，多个只取第一个）。
     */
    protected void initMembers() {
        if (!(mconfig instanceof myConfig)) return;
        LinkedHashMap<String, HashMap<String, String>> membersConfig = ((myConfig) mconfig).getAgents();
        if (membersConfig == null || membersConfig.isEmpty()) return;

        List<String> created = new ArrayList<>();
        for (String mName : membersConfig.keySet()) {
            HashMap<String, String> cfg = membersConfig.get(mName);
            if (!TLDataUtils.parseBoolean(cfg.get("statup"), true)) continue;
            boolean isSupervisor = "supervisor".equals(cfg.get("role"));
            // putIfAbsent 可能是"沿用既有配置"：失败时必须还原成原值，不能把别处注册的有效配置删掉。
            HashMap<String, String> prevClassCfg = modulesClass.putIfAbsent(mName, cfg);
            HashMap<String, String> prevParamsCfg = modulesParams.putIfAbsent(mName, cfg);
            try {
                TLBaseModule module = (TLBaseModule) getMyModule(mName);
                if (module == null) {
                    restoreMemberConfig(mName, prevClassCfg, prevParamsCfg);
                    putLog("Failed to create group member: " + mName + " (group " + name + ")", LogLevel.ERROR);
                    continue;
                }
                registerToRegistry(mName, module, "agent");
                if (isSupervisor) {
                    if (supervisorName == null) {
                        supervisorName = mName;
                        putLog("Group supervisor initialized: " + mName + " (group " + name + ")", LogLevel.DEBUG);
                    } else {
                        putLog("Group " + name + " already has supervisor " + supervisorName
                                + ", ignore: " + mName, LogLevel.WARN);
                    }
                } else {
                    created.add(mName);
                    putLog("Group member initialized: " + mName + " (group " + name + ")", LogLevel.DEBUG);
                }
            } catch (Exception e) {
                restoreMemberConfig(mName, prevClassCfg, prevParamsCfg);
                putLog("Failed to init group member: " + mName + " error: " + e.toString(), LogLevel.ERROR);
            }
        }
        memberNames = created.toArray(new String[0]);
        putLog("Group [" + name + "] mode=" + mode
                + " members=[" + String.join(";", created) + "]"
                + (supervisorName != null ? " supervisor=" + supervisorName : ""), LogLevel.DEBUG);
    }

    /** initMembers 失败回滚：prev 为 null 表示配置是本次插入的（移除）；否则还原原配置 */
    private void restoreMemberConfig(String mName,
                                     HashMap<String, String> prevClassCfg,
                                     HashMap<String, String> prevParamsCfg) {
        if (prevClassCfg != null) modulesClass.put(mName, prevClassCfg);
        else modulesClass.remove(mName);
        if (prevParamsCfg != null) modulesParams.put(mName, prevParamsCfg);
        else modulesParams.remove(mName);
    }

    // ======================== Checkpoint actions ========================

    public static final String GROUP_RESUME = "groupResume";
    public static final String GROUP_FINDRUNS = "groupFindRuns";
    public static final String GROUP_OUTCOME = "groupOutcome";

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = null;
        switch (msg.getAction()) {
            case AGENT_CHAT:
                returnMsg = chat(fromWho, msg);
                break;
            case SKILL_EXECUTE:
                // group 作为 function 被调用：内部 chat，结果放 AI_P_SKILLOUTPUT
                returnMsg = executeAsTool(fromWho, msg);
                break;
            case AGENT_REGISTERAGENT:
                returnMsg = registerMember(fromWho, msg);
                break;
            case AGENT_UNREGISTERAGENT:
                returnMsg = unregisterMember(fromWho, msg);
                break;
            case AGENT_RELOADAGENT:
                returnMsg = reloadMember(fromWho, msg);
                break;
            case AGENT_GETDESCRIPTION:
                returnMsg = createMsg().setParam(RESULT, true)
                        .setParam(AI_P_AGENTDESCRIPTION, agentDescription != null ? agentDescription : "");
                break;
            case AGENT_STOPCHAT:
                returnMsg = stopChat(fromWho, msg);
                break;
            case GROUP_RESUME:
                returnMsg = doGroupResume(msg);
                break;
            case GROUP_FINDRUNS:
                returnMsg = doGroupFindRuns(msg);
                break;
            case GROUP_OUTCOME:
                returnMsg = doGroupOutcome(msg);
                break;
            default:
                returnMsg = null;
        }
        return returnMsg;
    }

    /**
     * 停止级联：组收到 stopChat 后按成员 sessionId 派生规则（{group}_{member}:{sid}）
     * 转发给每个成员和监理。成员 doChat 期间也会向 agentMonitor 自注册被 stopByRoot 直接停到，
     * 此处转发补的是间隙（成员尚未进入/已退出 doChat 时），重复停止无害（置标志+interrupt 幂等）。
     */
    protected TLMsg stopChat(Object fromWho, TLMsg msg) {
        String sid = msg.getStringParam(AI_P_SESSIONID, "default");
        // 停止早于组 chat 建立 RunContext：先记 pending，chat 启动时消费；
        // 有窗口限制，避免用户停止空闲会话后误杀紧接的下一轮。
        long now = System.currentTimeMillis();
        pendingStops.entrySet().removeIf(e -> now - e.getValue() > 30_000L);
        pendingStops.put(sid, now);
        // 本进程活跃 run 先置停止标志：组编排线程（工具任务线程）可能没被中断，
        // 成员还没进入 doChat 时也不会漏掉停止请求。
        RunContext active = activeRuns.get(sid);
        if (active != null) active.stopRequested = true;
        List<String> targets = new ArrayList<>();
        if (memberNames != null) Collections.addAll(targets, memberNames);
        if (supervisorName != null) targets.add(supervisorName);
        for (String mName : targets) {
            mName = mName.trim();
            if (mName.isEmpty()) continue;
            // 只取现成实例：stop 是停止操作，不能因为成员不存在/未创建就
            // 用 getModule 触发一次实例化（会消耗 Provider、线程等资源）。
            TLBaseModule member = (TLBaseModule) getExistintModule(mName);
            if (member == null) continue;
            TLMsg stopMsg = createMsg().setAction(AGENT_STOPCHAT)
                    .setParam(AI_P_SESSIONID, memberSessionId(name, mName, sid))
                    .setParam("cascade", true);
            putMsg(member, stopMsg);
        }
        putLog("Group stopChat forwarded to members: sessionId=" + sid, LogLevel.INFO);
        return createMsg().setParam(RESULT, true).setParam(AI_P_SESSIONID, sid);
    }

    /**
     * 查询调用方 Agent 在父会话上是否已置取消标志（只读，失败按未停止处理）。
     * 覆盖"用户 stop 早于本组工具派发"的窗口：此时 stopByRoot 的组快照还没有本组，
     * 本组自己的 stopChat 也收不到，只能靠父 Agent 的运行态标志识别。
     */
    protected boolean callerCancelled(String callerAgent, String baseSession) {
        if (callerAgent == null || callerAgent.isEmpty()
                || baseSession == null || baseSession.isEmpty()) return false;
        try {
            TLMsg q = createMsg().setAction("getSessionRunState")
                    .setParam(AI_P_SESSIONID, baseSession);
            q.setSystemParam(IGNOREMODULEISNULL, true);
            TLMsg r = putMsg(callerAgent, q);
            // 必须看取消标志的"值"：doChat 每轮复位为 false 但保留 map 条目，
            // hasCancelFlag（containsKey）会把正常新一轮误判成仍在停止。
            return r != null && r.parseBoolean("cancelled", false);
        } catch (Throwable t) {
            putLog("Group parent cancel probe failed: " + t, LogLevel.DEBUG);
            return false;
        }
    }

    /**
     * 运行时注册成员：cfg 注入 modulesClass/modulesParams 后 getMyModule 创建私有实例，
     * 并追加进调度名单（cfg role="supervisor" 时注册为监理）。
     * 消息契约与 TLAiAgent.registerAgent 一致：AI_P_AGENTNAME + AI_P_AGENTCONFIG。
     */
    private void registerToRegistry(String subName, Object module, String moduleType) {
        if (module == null) return;
        String familyName = module instanceof TLBaseModule
                ? ((TLBaseModule) module).getFamilyName() : getName() + ":" + subName;
        TLMsg msg = createMsg().setAction(REGISTRY_REGISTER)
                .setParam(REGISTRY_P_KEY, familyName)
                .setParam(MODULENAME, subName)
                .setParam(INSTANCE, module);
        // owner 由 familyName 自描述，type 由 instanceof 判断，无需额外存储
        msg.setSystemParam(IGNOREMODULEISNULL, true);
        putMsgToRegistry(msg);
    }

    /** 向控制中心注册；未配置 controlCenterName 时跳过。 */
    private TLMsg putMsgToRegistry(TLMsg msg) {
        if (controlCenterName == null) return null;
        return putMsg(controlCenterName, msg);
    }

    protected synchronized TLMsg registerMember(Object fromWho, TLMsg msg) {
        String agentName = msg.getStringParam(AI_P_AGENTNAME, "");
        if (agentName.isEmpty()) {
            return createMsg().setParam(RESULT, false).setParam("error", "agentName required");
        }
        HashMap<String, String> cfg = new HashMap<>(msg.getMapParam(AI_P_AGENTCONFIG, new HashMap<>()));
        try {
            // 前置校验（含类型检查）
            TLMsg err = validateModuleRef(cfg, IAgentCapable.class);
            if (err != null) return err;
            modulesClass.put(agentName, cfg);
            modulesParams.put(agentName, cfg);
            TLBaseModule module = (TLBaseModule) getMyModule(agentName);
            registerToRegistry(agentName, module, "agent");
            if (module == null) {
                modulesClass.remove(agentName);
                modulesParams.remove(agentName);
                return createMsg().setParam(RESULT, false).setParam("error", "create failed: " + agentName);
            }
            if ("supervisor".equals(cfg.get("role"))) {
                if (supervisorName == null) supervisorName = agentName;
                else putLog("Group " + name + " already has supervisor " + supervisorName
                        + ", ignore: " + agentName, LogLevel.WARN);
            } else {
                appendMember(agentName);
            }
            putLog("Group member registered: " + agentName + " (group " + name + ")", LogLevel.DEBUG);

            // 持久化到配置文件
            boolean persist = msg.parseBoolean(HOTLOAD_P_PERSIST, true);
            if (persist && configFile != null) {
                try {
                    Map<String, String> attrs = new LinkedHashMap<>();
                    for (Map.Entry<String, String> e : cfg.entrySet()) {
                        if (e.getValue() != null) attrs.put(e.getKey(), e.getValue());
                    }
                    TLXmlConfigWriter.addOrReplaceElement(configFile, "agents", "agent", agentName, attrs);
                } catch (Exception ex) {
                    putLog("persist group member config failed: " + ex, LogLevel.ERROR);
                }
            }
            return createMsg().setParam(RESULT, true).setParam(AI_P_AGENTNAME, agentName);
        } catch (Exception e) {
            // getMyModule 抛异常时会跳过上面的 module==null 清理分支，残留半条 cfg
            // 会让后续 getMyModule(agentName) 反复命中坏配置。
            modulesClass.remove(agentName);
            modulesParams.remove(agentName);
            putLog("Failed to register group member: " + agentName + " error: " + e.toString(), LogLevel.ERROR);
            return createMsg().setParam(RESULT, false).setParam("error", "register failed: " + e);
        }
    }

    /** 追加成员到调度名单末尾（已存在则跳过） */
    protected synchronized void appendMember(String mName) {
        List<String> list = new ArrayList<>();
        if (memberNames != null) Collections.addAll(list, memberNames);
        if (!list.contains(mName)) list.add(mName);
        memberNames = list.toArray(new String[0]);
    }

    /** 从调度名单移除成员 */
    protected synchronized void removeMember(String mName) {
        if (memberNames == null) return;
        List<String> list = new ArrayList<>();
        for (String n : memberNames) {
            if (!n.equals(mName)) list.add(n);
        }
        memberNames = list.toArray(new String[0]);
    }

    /** 卸载成员：从内存、registry 和配置文件移除 */
    protected synchronized TLMsg unregisterMember(Object fromWho, TLMsg msg) {
        String agentName = msg.getStringParam(AI_P_AGENTNAME, "");
        if (agentName.isEmpty()) {
            return createMsg().setParam(RESULT, false).setParam("error", "agentName required");
        }
        TLBaseModule oldModule = (TLBaseModule) modules.get(agentName);
        removeMember(agentName);
        modules.remove(agentName);
        if (modulesClass != null) modulesClass.remove(agentName);
        if (modulesParams != null) modulesParams.remove(agentName);
        if (supervisorName != null && supervisorName.equals(agentName)) supervisorName = null;

        // 从 registry 注销（成员家族名 = 本组家族名:成员名，级联清理其子节点）
        String registryKey = oldModule != null ? oldModule.getFamilyName() : getName() + ":" + agentName;
        putMsgToRegistry(createMsg().setAction(REGISTRY_UNREGISTER)
                .setParam(REGISTRY_P_KEY, registryKey).setSystemParam(IGNOREMODULEISNULL, true));

        // 持久化：从配置文件删除
        boolean persist = msg.parseBoolean(HOTLOAD_P_PERSIST, true);
        if (persist && configFile != null) {
            try {
                TLXmlConfigWriter.removeElement(configFile, "agents", "agent", agentName);
            } catch (Exception ex) {
                putLog("remove group member from config failed: " + ex, LogLevel.ERROR);
            }
        }
        putLog("Group member unregistered: " + agentName + " (group " + name + ")", LogLevel.DEBUG);
        return createMsg().setParam(RESULT, true).setParam(AI_P_AGENTNAME, agentName);
    }

    /**
     * 重载成员：按 modulesClass 中保留的配置重建实例并换入（与 TLToolManager 重载同构：
     * getNewModule 全新创建 → 退役旧实例 → modules 换入 → registry 重新注册）。
     * 成员无 functions 表（组按 memberNames 调度）；旧实例必须显式 destroy——
     * GC 只回收内存，不会停线程/杀子进程/关连接，且旧实例常被 shutdown hook/线程引用。
     */
    protected synchronized TLMsg reloadMember(Object fromWho, TLMsg msg) {
        String agentName = msg.getStringParam(AI_P_AGENTNAME, "");
        if (agentName.isEmpty()) {
            return createMsg().setParam(RESULT, false).setParam("error", "agentName required");
        }
        TLBaseModule oldModule = (TLBaseModule) modules.get(agentName);
        if (oldModule == null
                || modulesClass == null || modulesClass.get(agentName) == null) {
            return createMsg().setParam(RESULT, false).setParam("error", "member not found: " + agentName);
        }
        try {
            TLBaseModule newModule = (TLBaseModule) getNewModule(agentName);
            if (newModule == null) {
                return createMsg().setParam(RESULT, false).setParam("error", "reload failed: " + agentName);
            }
            // 退役旧实例：与 TLToolManager.reloadFunction 同序（destroy 各实现均幂等）
            if (oldModule != newModule) {
                try {
                    putMsg(oldModule, createMsg().setAction(MODULE_DESTROY));
                } catch (Exception e) {
                    putLog("retire old group member failed: " + agentName + " " + e, LogLevel.WARN);
                }
            }
            modules.put(agentName, newModule);
            registerToRegistry(agentName, newModule, "agent");
            putLog("Group member reloaded: " + agentName + " (group " + name + ")", LogLevel.DEBUG);
            return createMsg().setParam(RESULT, true).setParam(AI_P_AGENTNAME, agentName);
        } catch (Exception e) {
            putLog("Failed to reload group member: " + agentName + " error: " + e, LogLevel.ERROR);
            return createMsg().setParam(RESULT, false).setParam("error", "reload failed: " + e);
        }
    }

    /**
     * 子 agent chat 契约：收 AI_P_USERMESSAGE，按 mode 调度成员，
     * 返回 RESULT + AI_P_RESPONSE（master 委托路径读取 AI_P_RESPONSE）。
     * 配置了监理时结果交监理审核+汇总（见 supervise），组黑盒统一输出；
     * 无监理时 parallel 拼接返回 / sequential 返回链条末步输出（原语义）。
     * 向 agentMonitor 自注册：stopByRoot 级联时能找到组本身，
     * 组的 stopChat 再转发给成员（补成员未进入 doChat 时的间隙）。
     */
    /** Group 作为 function 被调用：内部 chat → AI_P_SKILLOUTPUT；带 resumeStoppedRound 时续跑同一 run */
    @SuppressWarnings("unchecked")
    protected TLMsg executeAsTool(Object fromWho, TLMsg msg) {
        Map<String, Object> args = (Map<String, Object>) msg.getParam(AI_P_SKILLINPUT, Map.class);
        String task = (args != null && args.containsKey("task")) ? String.valueOf(args.get("task")) : "";
        if (task.isEmpty()) task = msg.getStringParam(AI_P_USERMESSAGE, "");
        // stop 后「继续」：模型重新调用本组工具并带 roundId；原始任务以 run 快照为准
        String resumeStoppedRound = args != null && args.get("resumeStoppedRound") != null
                ? String.valueOf(args.get("resumeStoppedRound")).trim() : "";
        if (resumeStoppedRound.isEmpty())
            resumeStoppedRound = String.valueOf(msg.getParam("resumeStoppedRound", "")).trim();
        String toolId = msg.getStringParam(AI_P_TOOLID, "");
        String toolName = msg.getStringParam(AI_P_TOOLNAME, "");
        Object caller = msg.getSystemParam(AI_P_AGENTNAME, null);
        String callerAgent = caller == null ? "" : String.valueOf(caller);

        TLMsg result;
        if (!resumeStoppedRound.isEmpty()) {
            result = resumeFromStoppedRound(msg, resumeStoppedRound, toolId, toolName, callerAgent);
        } else {
            TLMsg chatMsg = createMsg().setAction(AGENT_CHAT).setParam(AI_P_USERMESSAGE, task);
            // 框架系统参数区透传（与 TLAiAgent.executeAsTool 同款）。空值不透传：
            // 否则 chat 的缺省 sessionId 生成被 "" 顶掉，成员 sid 会派生成 "group_member:"
            TLMsgUtils.copySystemParamIfNotEmpty(msg, chatMsg, AI_P_SESSIONID);
            TLMsgUtils.copySystemParamIfNotEmpty(msg, chatMsg, "rootSessionId");
            TLMsgUtils.copySystemParamIfNotEmpty(msg, chatMsg, "userId");
            // 全链追踪：上游 roundId 透传——组的一轮就是上游的一轮
            TLMsgUtils.copySystemParamIfNotEmpty(msg, chatMsg, AI_P_ROUNDID);
            // checkpoint 元数据：只有经工具执行器调用（有 toolId）的 run 才记录/可注入配对
            chatMsg.setSystemParam("_groupCheckpoint", "true");
            chatMsg.setSystemParam("_groupToolId", toolId);
            chatMsg.setSystemParam("_groupToolName", toolName);
            chatMsg.setSystemParam("_groupCallerAgent", callerAgent);
            try {
                chatMsg.setSystemParam("_groupInputJson",
                        gson.toJson(args == null ? new LinkedHashMap<>() : args));
            } catch (RuntimeException e) {
                chatMsg.setSystemParam("_groupInputJson", "{}");
            }
            result = chat(fromWho, chatMsg);
        }

        TLMsg ret = createMsg().setParam(AI_P_SKILLOUTPUT, result != null ? result.getStringParam(AI_P_RESPONSE, "") : "");
        // 结构化结果契约：组 chat 的 RESULT 如实上抛（串行中止/无成员等失败不再被吞成成功文本）
        TLResultContract.apply(result, ret, ERRORCODE_GROUP);
        // 标准结果信封：chat/executeRun 已挂 agentResult（含成员 children/artifacts 聚合）；
        // 早退路径（无成员/取消/校验错等）在此兜底构造，保证组作为工具返回的永远是标准信封。
        Map<String, Object> env = result != null
                ? TLAgentResult.asMap(result.getParam(AI_P_AGENTRESULT)) : null;
        if (env == null) env = buildGroupEnvelope(null, result);
        else env = new LinkedHashMap<>(env);
        Map<String, Object> envMeta = new LinkedHashMap<>();
        Map<String, Object> baseMeta = TLAgentResult.asMap(env.get(TLAgentResult.F_META));
        if (baseMeta != null) envMeta.putAll(baseMeta);
        if (!envMeta.containsKey("roundId"))
            envMeta.put("roundId", String.valueOf(msg.getSystemParam(AI_P_ROUNDID, "")));
        if (!envMeta.containsKey("sessionId"))
            envMeta.put("sessionId", String.valueOf(msg.getSystemParam(AI_P_SESSIONID, "")));
        if (directOutput) envMeta.put("directAnswer", true);
        env.put(TLAgentResult.F_META, envMeta);
        ret.setParam(AI_P_AGENTRESULT, env);
        if (result != null) {
            if (result.containsParam("threadId")) ret.setParam("threadId", result.getParam("threadId"));
            if (result.parseBoolean("resumed", false)) ret.setParam("resumed", true);
            if (result.containsParam("uncertainMembers"))
                ret.setParam("uncertainMembers", result.getParam("uncertainMembers"));
        }
        if (directOutput) ret.setParam(AI_P_FINALANSWER, true);
        return ret;
    }

    /** 组结果 → 标准信封（children 聚合成员信封、artifacts 合并、status 由组结果/失败成员映射）。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> buildGroupEnvelope(RunContext ctx, TLMsg result) {
        boolean cancelled = result != null && result.parseBoolean(AI_P_CANCELLED, false);
        boolean ok = result != null && result.parseBoolean(RESULT, false);
        String status;
        if (cancelled) status = TLAgentResult.STATUS_CANCELED;
        else if (!ok) status = TLAgentResult.STATUS_FAILED;
        else if (ctx != null && !ctx.failedMembers.isEmpty()) status = TLAgentResult.STATUS_PARTIAL;
        else status = TLAgentResult.STATUS_COMPLETED;
        String response = result == null ? "" : result.getStringParam(AI_P_RESPONSE, "");
        List<Map<String, Object>> children = new ArrayList<>();
        List<Map<String, Object>> artifacts = null;
        if (ctx != null) {
            for (Map.Entry<String, Map<String, Object>> e : ctx.memberEnvelopes.entrySet()) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("callId", e.getKey());
                entry.put("tool", e.getKey());
                entry.put("result", e.getValue());
                children.add(entry);
            }
            if (!children.isEmpty()) {
                Map<String, Object> agg = TLAgentResult.aggregate(children);
                Object arts = agg.get(TLAgentResult.F_ARTIFACTS);
                if (arts instanceof List) artifacts = (List<Map<String, Object>>) arts;
            }
        }
        Map<String, Object> error = null;
        if (TLAgentResult.STATUS_FAILED.equals(status)) {
            String code = result != null ? TLResultContract.errorCode(result, ERRORCODE_GROUP)
                    : ERRORCODE_GROUP;
            error = TLAgentResult.error(code, response, false);
        } else if (TLAgentResult.STATUS_CANCELED.equals(status)) {
            error = TLAgentResult.error("aborted", response, false);
        } else if (TLAgentResult.STATUS_PARTIAL.equals(status)) {
            error = TLAgentResult.error(TLAgentResult.ERR_PARTIAL_FAILURE, response, false);
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("agent", name);
        meta.put("mode", mode);
        if (ctx != null) {
            meta.put("roundId", ctx.roundId);
            meta.put("sessionId", ctx.baseSession);
            meta.put("durationMs", ctx.elapsed());
            if (ctx.runId != null && !ctx.runId.isEmpty()) meta.put("threadId", ctx.runId);
            meta.put("failedMemberCount", ctx.failedMembers.size());
            Object winner = result != null ? result.getParam("voteWinner") : null;
            if (winner != null) meta.put("voteWinner", winner);
        }
        return TLAgentResult.build(status, response, response, null, artifacts, error, meta, children);
    }

    private static void captureMemberEnvelope(RunContext ctx, String member, TLMsg r) {
        if (ctx == null || r == null || member == null) return;
        Map<String, Object> env = TLAgentResult.asMap(r.getParam(AI_P_AGENTRESULT));
        if (env != null) ctx.memberEnvelopes.put(member, env);
    }

    /** 一次 chat 的运行上下文：会话/追踪参数 + 进度发布器 + 失败成员集合 + checkpoint 状态 */
    protected static final class RunContext {
        final String baseSession;
        final String rootSessionId;
        final String roundId;
        final String userId;
        final TLAgentGroupProgressPublisher progress;
        final long startTs = System.currentTimeMillis();
        /** only the group's chat orchestration thread mutates these (single-threaded) */
        final Set<String> failedMembers = new HashSet<>();
        /** 监理是否已产出终态行（DONE / FAILED:*），已终态则中止补跑时不再发 SKIPPED */
        boolean supervisorTerminal;

        /** checkpoint 是否生效（store 可用且本次是工具调用） */
        final boolean checkpoint;
        final String runId;
        final String toolId;
        final String toolName;
        final String callerAgent;
        /** 全量状态（checkpoint=false 时为 null） */
        final TLGroupSnapshot state;
        final GroupCheckpointStore store;

        /** stopChat 置位；orchestration 在成员边界检查 */
        volatile boolean stopRequested;
        /** 本次是恢复运行 */
        boolean resumed;
        /** 本次已被用户停止/取消（成员 cancelled 或 stopRequested） */
        boolean cancelled;
        /** run 已写终态（COMPLETED/FAILED/INTERRUPTED），避免 finally 重复收口 */
        boolean terminal;
        /** checkpoint 写失败只 WARN 一次（可能每个成员边界都失败） */
        boolean checkpointWarned;
        /** 成员返回的标准信封（callId=成员名），供 group 信封 children 聚合 */
        final Map<String, Map<String, Object>> memberEnvelopes = new LinkedHashMap<>();

        RunContext(String baseSession, String rootSessionId, String roundId, String userId,
                   TLAgentGroupProgressPublisher progress) {
            this(baseSession, rootSessionId, roundId, userId, progress,
                    false, null, "", "", "", null, null);
        }

        RunContext(String baseSession, String rootSessionId, String roundId, String userId,
                   TLAgentGroupProgressPublisher progress,
                   boolean checkpoint, String runId, String toolId, String toolName,
                   String callerAgent, TLGroupSnapshot state, GroupCheckpointStore store) {
            this.baseSession = baseSession;
            this.rootSessionId = rootSessionId;
            this.roundId = roundId;
            this.userId = userId;
            this.progress = progress;
            this.checkpoint = checkpoint;
            this.runId = runId;
            this.toolId = toolId == null ? "" : toolId;
            this.toolName = toolName == null ? "" : toolName;
            this.callerAgent = callerAgent == null ? "" : callerAgent;
            this.state = state;
            this.store = store;
        }

        long elapsed() { return System.currentTimeMillis() - startTs; }

        boolean stopRequested() {
            return stopRequested || Thread.currentThread().isInterrupted();
        }
    }

    /** 本次 chat 的进度发布器；关闭开关/无 msgBus 时返回 null（进度是旁路，异常一律降级为不发） */
    protected TLAgentGroupProgressPublisher createProgressPublisher(TLMsg input) {
        return createProgressPublisher(input, null);
    }

    /**
     * @param runIdOverride 进度面板分组用 runId（2026-12-30 审计 M2）：checkpoint 可用的 run
     *                      传 threadId（首次运行与 resume 共用同一面板）；null/空 回落 name_nanoTime。
     *                      与 workflow 2026-12-29 修复（56b39cdc）同口径。
     */
    protected TLAgentGroupProgressPublisher createProgressPublisher(TLMsg input, String runIdOverride) {
        if (!progressToBus) return null;
        try {
            Object bus = getModuleInFactory("msgBus");
            if (!(bus instanceof IObject)) return null;
            int total = 0;
            if (memberNames != null)
                for (String m : memberNames)
                    if (m != null && !m.trim().isEmpty()) total++;
            // 无成员时 supervise 不会被调用，不把监理算进总数
            if (total > 0 && supervisorName != null) total++;
            Map<String, String> displayNames = new HashMap<>();
            if (memberNames != null) {
                for (String m : memberNames) {
                    String mn = m != null ? m.trim() : "";
                    if (!mn.isEmpty()) displayNames.put(mn, memberDisplayLabel(mn));
                }
            }
            if (supervisorName != null && !supervisorName.trim().isEmpty()) {
                String sn = supervisorName.trim();
                displayNames.put(sn, memberDisplayLabel(sn));
            }
            String runId = runIdOverride != null && !runIdOverride.trim().isEmpty()
                    ? runIdOverride : getName() + "_" + System.nanoTime();
            return new TLAgentGroupProgressPublisher((IObject) bus, input, getName(), getFamilyName(),
                    runId, total, getDisplayName(), displayNames);
        } catch (Throwable t) {
            putLog("create group progress publisher failed: " + t, LogLevel.DEBUG);
            return null;
        }
    }

    /** 成员/监理人读名称：优先已建模块 displayName，其次 &lt;agents&gt; 配置 displayName，回落模块名。 */
    protected String memberDisplayLabel(String memberName) {
        if (memberName == null || memberName.trim().isEmpty()) return "";
        String key = memberName.trim();
        Object local = modules.get(key);
        if (local instanceof TLBaseModule) {
            TLBaseModule m = (TLBaseModule) local;
            String dn = m.getDisplayName();
            if (dn != null && !dn.trim().isEmpty() && !dn.trim().equals(m.getName()))
                return dn.trim();
        }
        HashMap<String, String> cfg = modulesParams != null ? modulesParams.get(key) : null;
        if (cfg == null && modulesClass != null) cfg = modulesClass.get(key);
        if (cfg != null) {
            String dn = cfg.get(MODULE_P_DISPLAYNAME);
            if (dn != null && !dn.trim().isEmpty()) return dn.trim();
        }
        return key;
    }

    private void markMemberDone(RunContext ctx, String member, int attempt, long durationMs) {
        if (ctx == null) return;
        ctx.failedMembers.remove(member);
        if (ctx.progress != null)
            ctx.progress.member(member, TLAgentGroupProgressPublisher.TYPE_MEMBER,
                    "DONE", attempt, durationMs, "");
    }

    /**
     * 标记成员失败。reason 只允许固定短语（timeout / not found / failed / exception）：
     * 进度事件会渲染到控制台和 WebUI，成员原始响应可能含任意内容，绝不能进事件；
     * 完整错误文本只留在返回的 TLMsg 与日志里。
     */
    private void markMemberFailed(RunContext ctx, String member, int attempt,
                                  long durationMs, String reason) {
        if (ctx == null) return;
        ctx.failedMembers.add(member);
        if (reason == null || reason.isEmpty()) reason = "failed";
        if (ctx.progress != null)
            ctx.progress.member(member, TLAgentGroupProgressPublisher.TYPE_MEMBER,
                    "FAILED:" + reason, attempt, durationMs, "");
    }

    /** sequential 中止：剩余成员与尚未终态的监理补 SKIPPED，保证面板计数收齐 */
    private void skipRemainingMembers(RunContext ctx, int fromIndex, int attempt) {
        if (ctx == null || ctx.progress == null) return;
        for (int i = fromIndex; i < memberNames.length; i++) {
            String mName = memberNames[i] != null ? memberNames[i].trim() : "";
            if (!mName.isEmpty())
                ctx.progress.member(mName, TLAgentGroupProgressPublisher.TYPE_MEMBER,
                        "SKIPPED", attempt, 0, "");
        }
        if (supervisorName != null && !ctx.supervisorTerminal)
            ctx.progress.member(supervisorName, TLAgentGroupProgressPublisher.TYPE_SUPERVISOR,
                    "SKIPPED", attempt, 0, "");
    }

    protected TLMsg chat(Object fromWho, TLMsg msg) {
        if (memberNames == null || memberNames.length == 0) {
            TLAgentGroupProgressPublisher progress0 = createProgressPublisher(msg);
            if (progress0 != null)
                progress0.overall("FAILED", "no members", 0);
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_RESPONSE, "Error: group " + name + " has no members");
        }
        String task = msg.getStringParam(AI_P_USERMESSAGE, "");
        // 空串/null 一律按未提供处理：baseSession="" 会让成员 sid 派生成 "group_member:"，
        // 多个空会话共享同一派生会话、成员上下文互相污染
        String baseSession = TLMsgUtils.getSystemParamNonEmpty(msg, AI_P_SESSIONID,
                String.valueOf(System.currentTimeMillis()));
        // 2026-12-31 审计1231-4 G2：同一会话并发调用本组 → 成员派生会话碰撞 / activeRuns 互相覆盖，
        // 进程内按 baseSession 原子占位，并发请求明确拒绝
        if (!activeGroupSessions.add(baseSession)) {
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_RESPONSE, "Group [" + name + "] 会话正在运行中，拒绝并发调用: " + baseSession);
        }
        try {
        String rootSessionId = TLMsgUtils.getSystemParamNonEmpty(msg, "rootSessionId", baseSession);
        String gUserId = TLMsgUtils.getSystemParamNonEmpty(msg, AI_P_USERID, "");
        String roundId = String.valueOf(msg.getSystemParam(AI_P_ROUNDID, ""));

        // checkpoint：只对经工具执行器调用（有 toolId）的记录；未启用/存储不可用 = 零行为变化
        String toolId = stringSystemParam(msg, "_groupToolId", "");
        String toolName = stringSystemParam(msg, "_groupToolName", "");
        String callerAgent = stringSystemParam(msg, "_groupCallerAgent", "");
        boolean wantCheckpoint = checkpointEnabled
                && "true".equals(stringSystemParam(msg, "_groupCheckpoint", ""));
        // 父 Agent 在本轮已被停止（stop 早于本组工具派发）：先问调用方的取消标志，
        // 避免组在 stop 之后才启动、跑完落 COMPLETED，导致「继续」找不到可续 run。
        boolean parentStopped = wantCheckpoint && !toolId.isEmpty()
                && callerCancelled(callerAgent, baseSession);
        GroupCheckpointStore store = wantCheckpoint && !toolId.isEmpty()
                ? getCheckpointStore() : null;
        boolean checkpoint = store != null;
        String runId = null;
        TLGroupSnapshot state = null;
        if (checkpoint) {
            runId = "grp_" + name + "_" + gUserId + "_"
                    + System.currentTimeMillis() + "_" + System.nanoTime();
            state = new TLGroupSnapshot();
            state.task = task;
            state.mode = mode;
            for (String m : memberNames) {
                if (m == null || m.trim().isEmpty()) continue;
                state.memberNames.add(m.trim());
                state.member(m.trim());
            }
            GroupCheckpointStore.BeginResult br = store.beginRun(buildRunRecord(
                    runId, gUserId, baseSession, rootSessionId, roundId,
                    toolId, toolName, callerAgent, state,
                    stringSystemParam(msg, "_groupInputJson", "{}")));
            if (!br.ok) {
                putLog("Group [" + name + "] checkpoint begin failed: " + br.error
                        + " (running WITHOUT checkpoint)", LogLevel.WARN);
                checkpoint = false;
                store = null;
                runId = null;
                state = null;
            }
        }

        // progress runId：checkpoint run 用 runId（=threadId）作稳定分组键，恢复后事件落回同一面板
        // （旧实现每次 chat/resume 各自 name_nanoTime，续跑事件新建面板、原面板停在旧状态）
        // 2026-12-31 审计（低）：无 runId 时走一参重载——子类覆写 createProgressPublisher(input)
        // 仍能拦截（旧实现内部直接调二参，覆写一参不再生效）
        String progressRunId = checkpoint && runId != null ? runId : null;
        TLAgentGroupProgressPublisher progress = progressRunId != null
                ? createProgressPublisher(msg, progressRunId)
                : createProgressPublisher(msg);
        RunContext ctx = new RunContext(baseSession, rootSessionId, roundId, gUserId, progress,
                checkpoint, runId, toolId, toolName, callerAgent, state, store);
        if (progress != null)
            progress.overall("RUNNING",
                    "mode=" + mode + " members=" + memberNames.length, 0);

        putLog(">>> [Group " + name + "] mode=" + mode + " members=" + String.join(";", memberNames)
                + (supervisorName != null ? " supervisor=" + supervisorName : ""), LogLevel.INFO);
        putLog("    任务: " + task, LogLevel.INFO);

        // 向监控模块登记（与 TLAiAgent.doChat 同契约），finally 注销。
        // IGNOREMODULEISNULL：监控是可选模块，未配置时不能走 putMsg 的默认
        // "模块不存在即 shutdown(-1)" 分支把整个应用带走
        TLMsg monitorReg = createMsg().setAction("register")
                .setParam(AI_P_SESSIONID, baseSession)
                .setParam("rootSessionId", rootSessionId)
                .setParam(AI_P_USERID, gUserId)
                .setParam("agentName", getName());
        monitorReg.setSystemParam(IGNOREMODULEISNULL, true);
        putMsg(M_AGENTMONITOR, monitorReg);
        activeRuns.put(baseSession, ctx);
        // 消费"stop 早于 RunContext"标记（窗口有限，避免误杀下一轮）
        Long stopTs = pendingStops.remove(baseSession);
        if (stopTs != null && System.currentTimeMillis() - stopTs <= PENDING_STOP_WINDOW_MS)
            ctx.stopRequested = true;
        if (parentStopped) ctx.stopRequested = true;
        try {
            if (ctx.stopRequested()) {
                ctx.cancelled = true;
                return cancelledResult(ctx);
            }
            return executeRun(ctx, task);
        } finally {
            pendingStops.remove(baseSession);
            if (ctx.checkpoint && !ctx.terminal) markInterrupted(ctx, "aborted");
            activeRuns.remove(baseSession, ctx);
            if (progress != null)
                progress.ensureTerminal("INTERRUPTED", "aborted", ctx.elapsed());
            putMsg(M_AGENTMONITOR, createMsg().setAction("unregister")
                    .setParam(AI_P_SESSIONID, baseSession)
                    .setSystemParam(IGNOREMODULEISNULL, true));
        }
        } finally {
            activeGroupSessions.remove(baseSession);
        }
    }

    /**
     * 统一的调度入口（新 run 与 resume 共用）：按 mode 跑成员，再走监理；
     * 收尾统一落 checkpoint 终态。取消/停止返回结构化 cancelled 结果。
     */
    protected TLMsg executeRun(RunContext ctx, String task) {
        try {
            LinkedHashMap<String, String> results;
            String plainAnswer;
            TLMsg result;
            if ("vote".equals(mode)) {
                result = vote(task, ctx);
            } else {
                if ("parallel".equals(mode)) {
                    LinkedHashMap<String, String> tasks = new LinkedHashMap<>();
                    for (String mName : runMembers(ctx)) {
                        if (mName == null || mName.trim().isEmpty()) continue;
                        tasks.put(mName.trim(), task);
                    }
                    results = runParallel(tasks, ctx, 1);
                    plainAnswer = mergeResults(results);
                } else {
                    results = new LinkedHashMap<>();
                    TLMsg err = runSequential(task, results, ctx, 1);
                    if (err != null) {
                        if (ctx.cancelled || ctx.stopRequested()) return cancelledResult(ctx);
                        finishCheckpoint(ctx, "FAILED", err.getStringParam(AI_P_RESPONSE, ""));
                        if (ctx.progress != null)
                            ctx.progress.overall("FAILED", "sequential aborted", ctx.elapsed());
                        if (!err.containsParam(AI_P_AGENTRESULT))
                            err.setParam(AI_P_AGENTRESULT, buildGroupEnvelope(ctx, err));
                        return err;
                    }
                    String last = "";
                    for (String v : results.values()) last = v;
                    plainAnswer = last;
                }
                if (ctx.cancelled || ctx.stopRequested()) return cancelledResult(ctx);
                if (supervisorName != null) {
                    result = supervise(task, results, ctx);
                } else {
                    if (ctx.progress != null) {
                        boolean partial = !ctx.failedMembers.isEmpty();
                        ctx.progress.overall(partial ? "PARTIAL" : "DONE",
                                partial ? "member failed" : "", ctx.elapsed());
                    }
                    result = createMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, plainAnswer);
                }
            }
            if (ctx.cancelled || ctx.stopRequested()) return cancelledResult(ctx);
            if (result != null && !result.containsParam(AI_P_AGENTRESULT)) {
                result.setParam(AI_P_AGENTRESULT, buildGroupEnvelope(ctx, result));
            }
            finishCheckpoint(ctx,
                    result != null && result.parseBoolean(RESULT, false) ? "COMPLETED" : "FAILED",
                    result != null ? result.getStringParam(AI_P_RESPONSE, "") : "");
            return result;
        } catch (RuntimeException e) {
            markInterrupted(ctx, "error: " + e);
            throw e;
        }
    }

    /** 本次运行的成员名单：checkpoint 有快照时以快照为准（运行期名册可能已变）。 */
    private String[] runMembers(RunContext ctx) {
        if (ctx != null && ctx.checkpoint && ctx.state != null
                && !ctx.state.memberNames.isEmpty()) {
            return ctx.state.memberNames.toArray(new String[0]);
        }
        return memberNames;
    }

    // ======================== Checkpoint 内部 ========================

    private GroupCheckpointStore.RunRecord buildRunRecord(String runId, String userId,
                                                          String baseSession, String rootSessionId,
                                                          String roundId, String toolId,
                                                          String toolName, String callerAgent,
                                                          TLGroupSnapshot state, String inputJson) {
        GroupCheckpointStore.RunRecord rec = new GroupCheckpointStore.RunRecord();
        rec.threadId = runId;
        // 家族名唯一（多 master 下可能有同名组）；无工厂时回退实例名
        rec.groupName = getFamilyName() != null ? getFamilyName() : name;
        rec.ownerUserId = userId == null ? "" : userId;
        rec.sessionId = baseSession == null ? "" : baseSession;
        rec.rootSessionId = rootSessionId == null ? "" : rootSessionId;
        rec.roundId = roundId == null ? "" : roundId;
        rec.toolId = toolId == null ? "" : toolId;
        rec.toolName = toolName == null ? "" : toolName;
        rec.callerAgent = callerAgent == null ? "" : callerAgent;
        rec.mode = mode;
        rec.memberNames = state == null ? "" : String.join(";", state.memberNames);
        rec.inputJson = inputJson == null || inputJson.isEmpty() ? "{}" : inputJson;
        return rec;
    }

    private static String stringSystemParam(TLMsg msg, String key, String def) {
        if (msg == null) return def;
        Object v = msg.getSystemParam(key, null);
        if (v == null) v = msg.getParam(key);
        return v == null ? def : String.valueOf(v);
    }

    /** 原子边界写一份全量快照；失败只告警，不拖垮组执行。 */
    private void checkpoint(RunContext ctx, String reason) {
        if (ctx == null || !ctx.checkpoint || ctx.terminal
                || ctx.store == null || ctx.state == null) return;
        ctx.state.reason = reason == null ? "" : reason;
        if (!ctx.store.appendSnapshot(ctx.runId, ctx.state)) {
            ctx.state.addWarning("checkpoint 写入失败: " + reason);
            if (!ctx.checkpointWarned) {
                ctx.checkpointWarned = true;
                putLog("Group [" + name + "] checkpoint write failed, run continues: " + reason,
                        LogLevel.WARN);
            }
        }
    }

    /** 正常收尾：终态快照 + run 行 status/final_output。 */
    private void finishCheckpoint(RunContext ctx, String status, String output) {
        if (ctx == null || !ctx.checkpoint || ctx.terminal) return;
        if (ctx.state != null) {
            ctx.state.status = status;
            ctx.state.reason = "TERMINAL";
            checkpoint(ctx, "TERMINAL");
        }
        try {
            if (ctx.store != null) {
                // 终态 CAS：仅 RUNNING → 终态（防与中断/清扫/并发收尾互相覆盖）
                boolean cas = ctx.store.casStatus(ctx.runId, status, output, "RUNNING");
                if (!cas) putLog("Group [" + name + "] finish CAS 未命中（run 已被并发收口）: " + ctx.runId,
                        LogLevel.WARN);
            }
        } catch (Throwable t) {
            putLog("Group [" + name + "] checkpoint finish failed: " + t, LogLevel.WARN);
        }
        ctx.terminal = true;
    }

    /** 中断收口：INTERRUPTED 快照（RUNNING 成员记 UNCERTAIN）+ run 行状态。 */
    private void markInterrupted(RunContext ctx, String reason) {
        if (ctx == null || !ctx.checkpoint || ctx.terminal) return;
        if (ctx.state != null) {
            ctx.state.status = "INTERRUPTED";
            ctx.state.reason = reason == null ? "INTERRUPTED" : reason;
            for (String m : runMembers(ctx)) {
                if (m == null) continue;
                TLGroupSnapshot.MemberState s = ctx.state.memberStates.get(m);
                if (s != null && TLGroupSnapshot.RUNNING.equals(s.status)) {
                    ctx.state.markUncertain(m);
                }
            }
            checkpoint(ctx, "INTERRUPTED");
        }
        try {
            if (ctx.store != null) ctx.store.casStatus(ctx.runId, "INTERRUPTED", "", "RUNNING");
        } catch (Throwable ignored) {
            // checkpoint 是旁路，中断路径不能因存储异常改变返回
        }
        ctx.terminal = true;
    }

    private TLMsg cancelledResult(RunContext ctx) {
        ctx.cancelled = true;
        markInterrupted(ctx, "cancelled");
        TLMsg m = createMsg().setParam(RESULT, false)
                .setParam(AI_P_RESPONSE, "⏹ 组已被停止")
                .setParam(AI_P_CANCELLED, true)
                .setParam("threadId", ctx.runId == null ? "" : ctx.runId);
        m.setParam(AI_P_AGENTRESULT, buildGroupEnvelope(ctx, m));
        return m;
    }

    // ======================== Resume / outcome / findRuns ========================

    /** 按 run 的终答构造 outcome（COMPLETED 崩溃窗口：不重跑）。 */
    private TLMsg outcomeFromRun(GroupCheckpointStore.RunRecord run) {
        return createMsg().setParam(RESULT, true)
                .setParam(AI_P_RESPONSE, run.finalOutput == null ? "" : run.finalOutput)
                .setParam("threadId", run.threadId)
                .setParam("completed", true);
    }

    private TLMsg doGroupResume(TLMsg msg) {
        String threadId = msg.getStringParam("threadId", "");
        String owner = String.valueOf(msg.getSystemParam(AI_P_USERID, ""));
        String sid = String.valueOf(msg.getSystemParam(AI_P_SESSIONID, ""));
        return resumeRun(threadId, owner, sid);
    }

    private TLMsg doGroupOutcome(TLMsg msg) {
        String threadId = msg.getStringParam("threadId", "");
        String owner = String.valueOf(msg.getSystemParam(AI_P_USERID, ""));
        String sid = String.valueOf(msg.getSystemParam(AI_P_SESSIONID, ""));
        GroupCheckpointStore store = getCheckpointStore();
        if (store == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "group_checkpoint_unavailable")
                    .setParam(AI_P_RESPONSE, "组 checkpoint 未启用或存储不可用");
        }
        GroupCheckpointStore.RunRecord run = store.loadRun(threadId);
        if (run == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "group_run_not_found")
                    .setParam(AI_P_RESPONSE, "组运行不存在: " + threadId);
        }
        if (!groupMatches(run.groupName)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "group_mismatch")
                    .setParam(AI_P_RESPONSE, "该 run 不属于本组");
        }
        if (!ownerMatches(run, owner, sid)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "forbidden")
                    .setParam(AI_P_RESPONSE, "无权访问该组运行");
        }
        if (!"COMPLETED".equals(run.status)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "group_run_not_completed")
                    .setParam(AI_P_RESPONSE, "该组运行尚未完成，无法取终答");
        }
        return outcomeFromRun(run);
    }

    private TLMsg doGroupFindRuns(TLMsg msg) {
        String owner = String.valueOf(msg.getSystemParam(AI_P_USERID, ""));
        String roundId = msg.getStringParam("roundId", "");
        // fail-closed：无 userId 时不得按 owner_user_id='' 列出无主 run（含 input_json/toolArgs）
        if (owner == null || owner.isEmpty()) {
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "owner_required")
                    .setParam(AI_P_RESPONSE, "缺少用户身份，无法查询组运行");
        }
        GroupCheckpointStore store = getCheckpointStore();
        if (store == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "group_checkpoint_unavailable")
                    .setParam(AI_P_RESPONSE, "组 checkpoint 未启用或存储不可用");
        }
        List<Map<String, Object>> rows = store.listRunsForRound(owner, roundId, 200);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            // 共享表：返回本 owner+round 的全部组 run，父级按 caller/toolId 自行配对
            String gn = rowStr(row, "group_name");
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("threadId", rowStr(row, "thread_id"));
            item.put("groupName", gn);
            item.put("status", rowStr(row, "status"));
            item.put("toolCallId", rowStr(row, "tool_id"));
            item.put("toolName", rowStr(row, "tool_name"));
            item.put("callerAgent", rowStr(row, "caller_agent"));
            item.put("sessionId", rowStr(row, "session_id"));
            item.put("roundId", rowStr(row, "round_id"));
            item.put("degraded", rowNum(row, "degraded", 0));
            item.put("createdAt", rowNum(row, "created_at", 0L));
            item.put("toolArgs", decodeInputJson(rowStr(row, "input_json")));
            out.add(item);
        }
        return createMsg().setParam(RESULT, true).setParam("runs", out);
    }

    /** stop 后「继续」：按 (owner, session, roundId, group) 找回同一 run 续跑。 */
    private TLMsg resumeFromStoppedRound(TLMsg msg, String roundId, String toolId,
                                         String toolName, String callerAgent) {
        GroupCheckpointStore store = getCheckpointStore();
        if (store == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "group_checkpoint_unavailable")
                    .setParam(AI_P_RESPONSE, "本组未启用 checkpoint（或存储不可用），"
                            + "无法继续上次中断的运行；如需重做，请不要带 resumeStoppedRound 重新调用。");
        }
        String owner = String.valueOf(msg.getSystemParam(AI_P_USERID, ""));
        String sid = String.valueOf(msg.getSystemParam(AI_P_SESSIONID, ""));
        List<Map<String, Object>> rows = store.listRunsForRound(owner, roundId, 200);
        String tid = null;
        for (Map<String, Object> row : rows) {   // created_at 升序：取最后一条匹配
            if (!groupMatches(rowStr(row, "group_name"))) continue;
            String runSid = rowStr(row, "session_id");
            if (!sid.isEmpty() && runSid != null && !runSid.isEmpty() && !sid.equals(runSid)) continue;
            String st = rowStr(row, "status");
            if ("INTERRUPTED".equals(st) || "RUNNING".equals(st)) {
                tid = rowStr(row, "thread_id");
            }
        }
        if (tid == null || tid.isEmpty()) {
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "group_resume_not_found")
                    .setParam(AI_P_RESPONSE, "该轮没有本组的可续运行（可能已完成/已过期/已放弃）。"
                            + "如需重做，请不要带 resumeStoppedRound 重新调用本组。");
        }
        return resumeRun(tid, owner, sid);
    }

    /** 从最新全量快照重建并续跑同一 run。鉴权与状态校验全部 fail-closed。 */
    private TLMsg resumeRun(String threadId, String ownerUserId, String sessionId) {
        GroupCheckpointStore store = getCheckpointStore();
        if (store == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "group_checkpoint_unavailable")
                    .setParam(AI_P_RESPONSE, "组 checkpoint 未启用或存储不可用");
        }
        if (threadId == null || threadId.isEmpty()) {
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "group_run_not_found")
                    .setParam(AI_P_RESPONSE, "threadId required");
        }
        GroupCheckpointStore.RunRecord run = store.loadRun(threadId);
        if (run == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "group_run_not_found")
                    .setParam(AI_P_RESPONSE, "组运行不存在: " + threadId);
        }
        if (!groupMatches(run.groupName)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "group_mismatch")
                    .setParam(AI_P_RESPONSE, "该 run 不属于本组");
        }
        if (!ownerMatches(run, ownerUserId, sessionId)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "forbidden")
                    .setParam(AI_P_RESPONSE, "无权访问该组运行");
        }
        String runSid = run.sessionId == null ? "" : run.sessionId;
        String callSid = sessionId == null ? "" : sessionId;
        if (!runSid.isEmpty() && !runSid.equals(callSid)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "session_mismatch")
                    .setParam(AI_P_RESPONSE, "组运行与当前会话不匹配");
        }
        String status = run.status == null ? "" : run.status;
        if ("COMPLETED".equals(status)) return outcomeFromRun(run);
        if ("EXPIRED".equals(status) || "FAILED".equals(status)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "group_run_not_resumable")
                    .setParam(AI_P_RESPONSE, "组运行状态为 " + status + "，不可续跑；如需重做请重新调用本组");
        }
        // RUNNING 无条件拒绝（与 workflow 一致）：跨进程/重启后另一实例上的活运行不可二次抢占，
        // 否则 casStatus(from=RUNNING) 的 RUNNING→RUNNING 自迁移必命中、双实例并行执行同一 run
        if ("RUNNING".equals(status)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "group_run_running")
                    .setParam(AI_P_RESPONSE, "该组运行仍在进行中，请等待其结束或稍后重试");
        }
        // TTL 仅对暂停态 INTERRUPTED 生效：RUNNING 的 updated_at 可能在长节点期间很旧，
        // 旧实现对 RUNNING 也判 TTL → 会把正在跑的组 CAS 置 EXPIRED
        if ("INTERRUPTED".equals(status) && checkpointTtlMs > 0 && run.updatedAt > 0
                && System.currentTimeMillis() - run.updatedAt > checkpointTtlMs) {
            try { store.casStatus(threadId, "EXPIRED", run.finalOutput, status); } catch (Throwable ignored) {}
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "group_run_expired")
                    .setParam(AI_P_RESPONSE, "组运行已过期（超过 checkpointTtlMs），无法恢复；如需重做请重新调用本组");
        }
        if (!resumingThreadIds.add(threadId)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "group_resuming")
                    .setParam(AI_P_RESPONSE, "该组运行正在恢复中，请稍后重试");
        }
        String baseSession = runSid.isEmpty() ? callSid : runSid;
        String rootSid = run.rootSessionId == null ? baseSession : run.rootSessionId;
        String owner = run.ownerUserId == null ? "" : run.ownerUserId;
        if (owner.isEmpty()) owner = ownerUserId == null ? "" : ownerUserId;
        RunContext existing = activeRuns.get(baseSession);
        if (existing != null && !existing.terminal && !threadId.equals(existing.runId)) {
            resumingThreadIds.remove(threadId);
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "session_busy")
                    .setParam(AI_P_RESPONSE, "该会话已有另一个组运行在进行中");
        }
        // 2026-12-31 审计1231-4 G2：与 chat 共用会话占位（同会话并发 chat/resume 互相碰撞）
        if (!activeGroupSessions.add(baseSession)) {
            resumingThreadIds.remove(threadId);
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "session_busy")
                    .setParam(AI_P_RESPONSE, "该会话有组运行正在执行中，请稍后重试");
        }

        RunContext ctx = null;
        TLAgentGroupProgressPublisher progress = null;
        try {
            TLGroupSnapshot state = store.loadLatestSnapshot(threadId);
            if (state == null) {
                return createMsg().setParam(RESULT, false)
                        .setParam("errorCode", "group_snapshot_unavailable")
                        .setParam(AI_P_RESPONSE, "组运行快照不可用（可能写入失败），无法恢复");
            }
            // 跨进程/并发恢复 CAS 抢占（快照校验通过后再抢占，避免校验失败把 run 置成 RUNNING）：
            // 仅观察到的状态可转 RUNNING（另一实例已抢占/终态 → 冲突）
            if (!store.casStatus(threadId, "RUNNING", run.finalOutput, status)) {
                return createMsg().setParam(RESULT, false)
                        .setParam("errorCode", "group_resume_conflict")
                        .setParam(AI_P_RESPONSE, "组运行状态已被并发修改，恢复冲突：请稍后重试");
            }
            // 崩溃瞬间在跑的成员：记 UNCERTAIN 并重跑（at-least-once）
            for (String m : state.memberNames) {
                TLGroupSnapshot.MemberState s = state.memberStates.get(m);
                if (s != null && TLGroupSnapshot.RUNNING.equals(s.status)) {
                    state.markUncertain(m);
                }
            }
            TLMsg progressInput = createMsg()
                    .setSystemParam(AI_P_SESSIONID, baseSession)
                    .setSystemParam("rootSessionId", rootSid)
                    .setSystemParam(AI_P_USERID, owner);
            progress = createProgressPublisher(progressInput, threadId);
            if (progress != null) {
                progress.overall("RUNNING", "resumed threadId=" + threadId, 0);
                for (String m : state.memberNames) {
                    TLGroupSnapshot.MemberState s = state.memberStates.get(m);
                    if (s == null) continue;
                    if (TLGroupSnapshot.DONE.equals(s.status)) {
                        progress.member(m, TLAgentGroupProgressPublisher.TYPE_MEMBER,
                                "DONE", s.attempt, s.durationMs, "");
                    } else if (TLGroupSnapshot.FAILED.equals(s.status)) {
                        progress.member(m, TLAgentGroupProgressPublisher.TYPE_MEMBER,
                                "FAILED:resume", s.attempt, s.durationMs, "");
                    } else if (TLGroupSnapshot.TIMEOUT.equals(s.status)) {
                        progress.member(m, TLAgentGroupProgressPublisher.TYPE_MEMBER,
                                "FAILED:timeout", s.attempt, s.durationMs, "");
                    } else if (TLGroupSnapshot.CANCELLED.equals(s.status)) {
                        progress.member(m, TLAgentGroupProgressPublisher.TYPE_MEMBER,
                                "FAILED:cancelled", s.attempt, s.durationMs, "");
                    }
                }
            }
            ctx = new RunContext(baseSession, rootSid, run.roundId == null ? "" : run.roundId,
                    owner, progress, true, threadId,
                    run.toolId == null ? "" : run.toolId,
                    run.toolName == null ? "" : run.toolName,
                    run.callerAgent == null ? "" : run.callerAgent,
                    state, store);
            ctx.resumed = true;
            activeRuns.put(baseSession, ctx);
            Long stopTs = pendingStops.remove(baseSession);
            if (stopTs != null && System.currentTimeMillis() - stopTs <= PENDING_STOP_WINDOW_MS)
                ctx.stopRequested = true;
            TLMsg monitorReg = createMsg().setAction("register")
                    .setParam(AI_P_SESSIONID, baseSession)
                    .setParam("rootSessionId", rootSid)
                    .setParam(AI_P_USERID, owner)
                    .setParam("agentName", getName());
            monitorReg.setSystemParam(IGNOREMODULEISNULL, true);
            putMsg(M_AGENTMONITOR, monitorReg);
            // 恢复期间 run 行已由入口 CAS 置 RUNNING（本进程活跃判据仍是 activeRuns）
            if (ctx.stopRequested()) {
                ctx.cancelled = true;
                return cancelledResult(ctx);
            }

            TLMsg result = executeRun(ctx, state.task);
            if (result != null) {
                result.setParam("threadId", threadId);
                result.setParam("resumed", true);
                if (!state.uncertainMembers.isEmpty())
                    result.setParam("uncertainMembers", new ArrayList<>(state.uncertainMembers));
            }
            return result;
        } catch (RuntimeException e) {
            putLog("Group resume failed: " + e, LogLevel.WARN);
            if (ctx != null) markInterrupted(ctx, "error: " + e);
            else {
                // 抢占后、ctx 建立前失败：把 RUNNING 回退 INTERRUPTED（否则该 run 因 RUNNING 永不恢复）
                try { store.casStatus(threadId, "INTERRUPTED", "", "RUNNING"); } catch (Throwable ignored) { }
            }
            return createMsg().setParam(RESULT, false)
                    .setParam("errorCode", "group_resume_failed")
                    .setParam(AI_P_RESPONSE, "组恢复失败: " + e);
        } finally {
            if (ctx != null) {
                if (ctx.checkpoint && !ctx.terminal) markInterrupted(ctx, "aborted");
                activeRuns.remove(baseSession, ctx);
                putMsg(M_AGENTMONITOR, createMsg().setAction("unregister")
                        .setParam(AI_P_SESSIONID, baseSession)
                        .setSystemParam(IGNOREMODULEISNULL, true));
            }
            if (progress != null)
                progress.ensureTerminal("INTERRUPTED", "aborted", 0);
            activeGroupSessions.remove(baseSession);
            resumingThreadIds.remove(threadId);
        }
    }

    private boolean groupMatches(String groupName) {
        if (groupName == null) return false;
        if (name.equals(groupName)) return true;
        String family = getFamilyName();
        return family != null && family.equals(groupName);
    }

    /** owner 校验：有 owner 必须相等；owner 空则退化为会话绑定（双方 sid 非空且一致）。 */
    private static boolean ownerMatches(GroupCheckpointStore.RunRecord run,
                                        String ownerUserId, String sessionId) {
        String runOwner = run.ownerUserId == null ? "" : run.ownerUserId;
        String callerOwner = ownerUserId == null ? "" : ownerUserId;
        if (!runOwner.isEmpty()) return runOwner.equals(callerOwner);
        String runSid = run.sessionId == null ? "" : run.sessionId;
        String callSid = sessionId == null ? "" : sessionId;
        return !runSid.isEmpty() && runSid.equals(callSid);
    }

    private static String rowStr(Map<String, Object> row, String key) {
        Object v = row == null ? null : row.get(key);
        return v == null ? "" : String.valueOf(v);
    }

    private static int rowNum(Map<String, Object> row, String key, int def) {
        Object v = row == null ? null : row.get(key);
        if (v instanceof Number) return ((Number) v).intValue();
        try { return v == null ? def : Integer.parseInt(String.valueOf(v)); }
        catch (NumberFormatException e) { return def; }
    }

    private static long rowNum(Map<String, Object> row, String key, long def) {
        Object v = row == null ? null : row.get(key);
        if (v instanceof Number) return ((Number) v).longValue();
        try { return v == null ? def : Long.parseLong(String.valueOf(v)); }
        catch (NumberFormatException e) { return def; }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> decodeInputJson(String json) {
        if (json == null || json.isEmpty()) return new LinkedHashMap<>();
        try {
            Map<String, Object> m = gson.fromJson(json, Map.class);
            return m == null ? new LinkedHashMap<>() : m;
        } catch (RuntimeException e) {
            return new LinkedHashMap<>();
        }
    }

    /** 彻底删除用户数据（编排器经控制中心注册表发现本模块后按 phase 调用）。 */
    @Override
    public TLMsg purgeUserData(TLMsg request) {
        if (!"runtime".equals(request.getStringParam("phase", ""))) {
            return createMsg().setParam(RESULT, true).setParam("skipped", true);
        }
        String userId = request.getStringParam("userId", "");
        // 启用 checkpoint 时必须初始化 store：本进程没用过组也可能有上个进程遗留的 run 行
        GroupCheckpointStore store = checkpointEnabled ? getCheckpointStore() : checkpointStore;
        if (store != null && !userId.isEmpty()) store.purgeUser(userId);
        return createMsg().setParam(RESULT, true).setParam("purged", true);
    }

    /**
     * 串行执行全部成员：前一步输出 → 下一步输入，各步结果按序存入 results。
     * @return 成员失败时返回错误 TLMsg，全部成功返回 null
     */
    protected TLMsg runSequential(String task, LinkedHashMap<String, String> results,
                                  RunContext ctx, int attempt) {
        String currentInput = task;
        String[] members = runMembers(ctx);
        for (int i = 0; i < members.length; i++) {
            String mName = members[i] != null ? members[i].trim() : "";
            if (mName.isEmpty()) continue;
            if (ctx.stopRequested()) {
                ctx.cancelled = true;
                checkpoint(ctx, "CANCELLED");
                return createMsg().setParam(RESULT, false)
                        .setParam(AI_P_RESPONSE, "⏹ 组已被停止")
                        .setParam(AI_P_CANCELLED, true);
            }
            // 恢复：已完成的成员直接复用输出，不重跑；已失败保持失败语义
            if (ctx.resumed && ctx.state != null) {
                TLGroupSnapshot.MemberState st = ctx.state.memberStates.get(mName);
                // attempt 区分"首轮完成"与"本轮 retry 完成"：retry 时首轮 DONE 必须重跑
                if (st != null && TLGroupSnapshot.DONE.equals(st.status)
                        && st.attempt >= attempt) {
                    String prev = st.output;
                    results.put(mName, prev);
                    if (!prev.isEmpty()) currentInput = prev;
                    putLog("  ⏭ [Group-seq] " + mName + " already done (resume)", LogLevel.DEBUG);
                    continue;
                }
                if (st != null && (TLGroupSnapshot.FAILED.equals(st.status)
                        || TLGroupSnapshot.TIMEOUT.equals(st.status))
                        && st.attempt >= attempt) {
                    String err = st.output == null || st.output.isEmpty() ? st.error : st.output;
                    skipRemainingMembers(ctx, i + 1, attempt);
                    return createMsg().setParam(RESULT, false)
                            .setParam(AI_P_RESPONSE, "Group step [" + mName + "] failed: " + err);
                }
            }
            if (ctx.progress != null)
                ctx.progress.member(mName, TLAgentGroupProgressPublisher.TYPE_MEMBER,
                        "RUNNING", attempt, 0, "");
            if (ctx.state != null) {
                ctx.state.setMember(mName, TLGroupSnapshot.RUNNING, "", 0, attempt, "");
                ctx.state.sequentialIndex = i;
                checkpoint(ctx, "MEMBER_RUNNING");
            }
            long t0 = System.currentTimeMillis();
            TLBaseModule member;
            try {
                member = (TLBaseModule) getModule(mName);
            } catch (Throwable t) {
                // 已发过 RUNNING，必须补终态，否则面板成员行永久停在运行中
                putLog("Group member [" + mName + "] getModule exception: " + t, LogLevel.WARN);
                markMemberFailed(ctx, mName, attempt, System.currentTimeMillis() - t0, "exception");
                if (ctx.state != null) {
                    ctx.state.setMember(mName, TLGroupSnapshot.FAILED, "",
                            System.currentTimeMillis() - t0, attempt, "exception");
                    checkpoint(ctx, "MEMBER_FAILED");
                }
                skipRemainingMembers(ctx, i + 1, attempt);
                return createMsg().setParam(RESULT, false)
                        .setParam(AI_P_RESPONSE, "Group step [" + mName + "] failed: exception");
            }
            if (member == null) {
                markMemberFailed(ctx, mName, attempt, 0, "not found");
                if (ctx.state != null) {
                    ctx.state.setMember(mName, TLGroupSnapshot.FAILED, "", 0, attempt, "not found");
                    checkpoint(ctx, "MEMBER_FAILED");
                }
                skipRemainingMembers(ctx, i + 1, attempt);
                return createMsg().setParam(RESULT, false)
                        .setParam(AI_P_RESPONSE, "Group member not found: " + mName);
            }
            String sid = memberSessionId(name, mName, ctx.baseSession);
            putLog("  → [Group-seq] " + mName, LogLevel.DEBUG);
            TLMsg result;
            boolean threw = false;
            try {
                TLMsg memberMsg = createMsg().setAction(AGENT_CHAT)
                        .setParam(AI_P_USERMESSAGE, currentInput)
                        .setSystemParam(AI_P_SESSIONID, sid)
                        .setSystemParam("rootSessionId", ctx.rootSessionId)
                        .setSystemParam(AI_P_ROUNDID, ctx.roundId)
                        .setSystemParam(AI_P_USERID, ctx.userId);
                // 副作用幂等：同一组 run（checkpoint runId）内成员重跑共用 scope（成员进工具调用）
                if (ctx.runId != null && !ctx.runId.isEmpty())
                    memberMsg.setSystemParam(AI_P_IDEMPOTENCY_SCOPE, ctx.runId + ":" + mName);
                result = putMsg(member, memberMsg);
            } catch (Throwable t) {
                threw = true;
                result = null;
                putLog("Group member [" + mName + "] exception: " + t, LogLevel.WARN);
            }
            long duration = System.currentTimeMillis() - t0;
            captureMemberEnvelope(ctx, mName, result);
            // 用户停止：成员的 Aborted 结果是 RESULT=true + cancelled=true，不能当成功继续
            if (result != null && result.parseBoolean(AI_P_CANCELLED, false)) {
                markCancelledMember(ctx, mName, attempt, duration);
                ctx.cancelled = true;
                checkpoint(ctx, "MEMBER_CANCELLED");
                return createMsg().setParam(RESULT, false)
                        .setParam(AI_P_RESPONSE, "⏹ 组已被停止")
                        .setParam(AI_P_CANCELLED, true);
            }
            if (result == null || !result.parseBoolean(RESULT, false)) {
                String err = result != null
                        ? result.getStringParam(AI_P_RESPONSE, "unknown") : "no response";
                markMemberFailed(ctx, mName, attempt, duration, threw ? "exception" : "failed");
                if (ctx.state != null) {
                    ctx.state.setMember(mName, TLGroupSnapshot.FAILED, err, duration, attempt,
                            threw ? "exception" : "failed");
                    checkpoint(ctx, "MEMBER_FAILED");
                }
                skipRemainingMembers(ctx, i + 1, attempt);
                return createMsg().setParam(RESULT, false)
                        .setParam(AI_P_RESPONSE, "Group step [" + mName + "] failed: " + err);
            }
            String resp = result.getStringParam(AI_P_RESPONSE, "");
            results.put(mName, resp);
            markMemberDone(ctx, mName, attempt, duration);
            if (ctx.state != null) {
                ctx.state.setMember(mName, TLGroupSnapshot.DONE, resp, duration, attempt, "");
                ctx.state.sequentialIndex = i + 1;
                checkpoint(ctx, "MEMBER_DONE");
            }
            if (!resp.isEmpty())
                currentInput = resp;
            putLog("  ✓ [Group-seq] " + mName + " done", LogLevel.DEBUG);
        }
        return null;
    }

    /** 取消成员：进度终态 + 快照 CANCELLED（恢复时重跑）。 */
    private void markCancelledMember(RunContext ctx, String mName, int attempt, long durationMs) {
        if (ctx.progress != null)
            ctx.progress.member(mName, TLAgentGroupProgressPublisher.TYPE_MEMBER,
                    "FAILED:cancelled", attempt, durationMs, "");
        if (ctx.state != null)
            ctx.state.setMember(mName, TLGroupSnapshot.CANCELLED, "", durationMs, attempt, "cancelled");
    }

    /**
     * 并行执行指定成员：memberTasks 为 成员名→输入（保序），一发全发等齐。
     * 返回 成员名→响应；失败/超时的条目内容为 "[错误] xxx"。
     * 监理重跑时传入被点名成员的子集（输入已追加反馈）。
     */
    /**
     * 成员会话 ID。名字本身允许下划线，若用 "_" 拼接，grp/sub_a 与 grp_sub/a 会生成同一个
     * sid（会话历史/记忆/审批归属互相污染）。任一名字含下划线时改用模块名不允许的 '+' 分隔；
     * 不含下划线时保持旧格式，避免无谓改变已有会话 ID。
     */
    static String memberSessionId(String groupName, String memberName, String baseSession) {
        boolean ambiguous = (groupName != null && groupName.indexOf('_') >= 0)
                || (memberName != null && memberName.indexOf('_') >= 0);
        String sep = ambiguous ? "+" : "_";
        return groupName + sep + memberName + ":" + baseSession;
    }

    /** 并行成员句柄：逐成员异步派发 + 轮询完成（checkpoint 要按成员边界落盘）。 */
    private final class MemberHandle {
        final String name;
        final String input;
        final int attempt;
        ThreadTask task;
        TLMsg syncResult;
        long startTs;
        boolean terminal;
        String dispatchError;

        MemberHandle(String name, String input, int attempt) {
            this.name = name;
            this.input = input;
            this.attempt = attempt;
        }

        long duration() {
            return startTs > 0 ? System.currentTimeMillis() - startTs : 0L;
        }
    }

    @SuppressWarnings("unchecked")
    protected LinkedHashMap<String, String> runParallel(LinkedHashMap<String, String> memberTasks,
                                                        RunContext ctx, int attempt) {
        List<String> order = new ArrayList<>(memberTasks.keySet());
        LinkedHashMap<String, String> results = new LinkedHashMap<>();
        List<MemberHandle> handles = new ArrayList<>();

        // 停止早于派发：一个成员都不启动，直接按取消收口
        if (ctx.stopRequested()) {
            ctx.cancelled = true;
            checkpoint(ctx, "CANCELLED");
            return results;
        }

        for (String mName : order) {
            // 恢复：已完成复用；已失败/超时保留错误文本，不自动重试
            if (ctx.resumed && ctx.state != null) {
                TLGroupSnapshot.MemberState st = ctx.state.memberStates.get(mName);
                // attempt 区分"首轮完成"与"本轮 retry 完成"：retry 时首轮 DONE 必须重跑
                if (st != null && TLGroupSnapshot.DONE.equals(st.status)
                        && st.attempt >= attempt) {
                    String out = st.output;
                    results.put(mName, out);
                    putLog("  ⏭ [Group-par] " + mName + " already done (resume)", LogLevel.DEBUG);
                    continue;
                }
                if (st != null && (TLGroupSnapshot.FAILED.equals(st.status)
                        || TLGroupSnapshot.TIMEOUT.equals(st.status))
                        && st.attempt >= attempt) {
                    String err = TLGroupSnapshot.TIMEOUT.equals(st.status) ? "timeout"
                            : (st.output == null || st.output.isEmpty() ? st.error : st.output);
                    results.put(mName, "[错误] " + err);
                    ctx.failedMembers.add(mName);
                    continue;
                }
            }

            MemberHandle h = new MemberHandle(mName, memberTasks.get(mName), attempt);
            handles.add(h);
            String sid = memberSessionId(name, mName, ctx.baseSession);
            TLMsg msg = createMsg().setAction(AGENT_CHAT)
                    .setParam(AI_P_USERMESSAGE, memberTasks.get(mName))
                    .setSystemParam(AI_P_SESSIONID, sid)
                    .setSystemParam("rootSessionId", ctx.rootSessionId)
                    .setSystemParam(AI_P_ROUNDID, ctx.roundId)
                    .setSystemParam(AI_P_USERID, ctx.userId)
                    // 成员表与实例表脱节时不关停应用
                    .setSystemParam(IGNOREMODULEISNULL, true)
                    .setDestination(mName);
            // 副作用幂等：同一组 run 内成员重跑共用 scope（并行成员各自一份 scope）
            if (ctx.runId != null && !ctx.runId.isEmpty())
                msg.setSystemParam(AI_P_IDEMPOTENCY_SCOPE, ctx.runId + ":" + mName);
            if (ctx.progress != null)
                ctx.progress.member(mName, TLAgentGroupProgressPublisher.TYPE_MEMBER,
                        "RUNNING", attempt, 0, "");
            if (ctx.state != null) {
                ctx.state.setMember(mName, TLGroupSnapshot.RUNNING, "", 0, attempt, "");
                checkpoint(ctx, "MEMBER_RUNNING");
            }
            h.startTs = System.currentTimeMillis();
            try {
                msg.setWaitFlag(false);
                TLMsg r = putMsg(msg);
                Object taskObj = r == null ? null : r.getParam(THREADPOOL_TASK);
                if (taskObj instanceof ThreadTask) {
                    h.task = (ThreadTask) taskObj;
                } else {
                    h.syncResult = r;   // IFTASKJOIN 等同步路径：结果已就绪
                }
            } catch (Throwable t) {
                h.dispatchError = String.valueOf(t);
                putLog("Group parallel dispatch exception [" + mName + "]: " + t, LogLevel.WARN);
            }
        }

        if (!handles.isEmpty()) {
            long deadline = System.currentTimeMillis() + Math.max(0, waitTime);
            while (true) {
                boolean allTerminal = true;
                for (MemberHandle h : handles) {
                    if (h.terminal) continue;
                    allTerminal = false;
                    boolean ready = false;
                    TLMsg r = null;
                    if (h.task == null) {
                        r = h.syncResult;
                        ready = true;
                    } else if (h.task.isThreadOver()) {
                        r = h.task.getResult();
                        // 2026-12-31 审计1231-4 G1：线程任务已结束但结果为 null 是成员"无响应"，
                        // 必须按失败收口（旧实现只在 r!=null 时处理，null 结果一路等到截止时间被误判超时）
                        ready = true;
                    } else if (h.dispatchError != null) {
                        ready = true;
                    }
                    if (ready) {
                        processParallelResult(h, r, ctx, results);
                        h.terminal = true;
                    }
                }
                if (allTerminal) break;

                if (ctx.cancelled || ctx.stopRequested()) {
                    ctx.cancelled = true;
                    for (MemberHandle h : handles) {
                        if (h.terminal) continue;
                        h.terminal = true;
                        if (h.task != null) {
                            try {
                                h.task.cancelTask();
                                h.task.interrupt();
                            } catch (Throwable ignored) {
                                // 取消是尽力而为
                            }
                        }
                        markCancelledMember(ctx, h.name, attempt, h.duration());
                    }
                    checkpoint(ctx, "CANCELLED");
                    break;
                }

                if (System.currentTimeMillis() >= deadline) {
                    for (MemberHandle h : handles) {
                        if (h.terminal) continue;
                        h.terminal = true;
                        long dur = h.duration();
                        results.put(h.name, "[错误] timeout");
                        markMemberFailed(ctx, h.name, attempt, dur, "timeout");
                        if (ctx.state != null) {
                            ctx.state.setMember(h.name, TLGroupSnapshot.TIMEOUT,
                                    "timeout", dur, attempt, "timeout");
                            checkpoint(ctx, "MEMBER_TIMEOUT");
                        }
                        // 超时成员主动取消：否则成员线程继续写自己的会话上下文，
                        // 组已按 TIMEOUT 收口/checkpoint 不重试，产出既不被收集又白白消耗资源
                        if (h.task != null) {
                            try {
                                h.task.cancelTask();
                                h.task.interrupt();
                            } catch (Throwable ignored) {
                                // 取消是尽力而为
                            }
                        }
                    }
                    break;
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        // 结果按成员名单顺序返回（恢复复用的 DONE/FAILED 与本次完成的混合）
        LinkedHashMap<String, String> ordered = new LinkedHashMap<>();
        for (String mn : order) {
            if (results.containsKey(mn)) ordered.put(mn, results.get(mn));
        }
        return ordered;
    }

    /** 单个并行成员完成后的分类：not found / cancelled / 成功 / 失败。 */
    private void processParallelResult(MemberHandle h, TLMsg r, RunContext ctx,
                                       LinkedHashMap<String, String> results) {
        String mn = h.name;
        captureMemberEnvelope(ctx, mn, r);
        long dur = h.duration();
        if (h.dispatchError != null) {
            results.put(mn, "[错误] exception");
            markMemberFailed(ctx, mn, h.attempt, dur, "exception");
            if (ctx.state != null) {
                ctx.state.setMember(mn, TLGroupSnapshot.FAILED, "exception", dur,
                        h.attempt, h.dispatchError);
                checkpoint(ctx, "MEMBER_FAILED");
            }
            return;
        }
        if (r != null && Boolean.FALSE.equals(r.getParam(IGNOREMODULEISNULL))) {
            results.put(mn, "[错误] group member not found: " + mn);
            markMemberFailed(ctx, mn, h.attempt, 0, "not found");
            if (ctx.state != null) {
                ctx.state.setMember(mn, TLGroupSnapshot.FAILED, "not found", 0,
                        h.attempt, "not found");
                checkpoint(ctx, "MEMBER_FAILED");
            }
            return;
        }
        if (r != null && r.parseBoolean(AI_P_CANCELLED, false)) {
            markCancelledMember(ctx, mn, h.attempt, dur);
            ctx.cancelled = true;
            checkpoint(ctx, "MEMBER_CANCELLED");
            return;
        }
        if (r != null && r.parseBoolean(RESULT, false)) {
            String resp = r.getStringParam(AI_P_RESPONSE, "");
            results.put(mn, resp);
            markMemberDone(ctx, mn, h.attempt, dur);
            if (ctx.state != null) {
                ctx.state.setMember(mn, TLGroupSnapshot.DONE, resp, dur, h.attempt, "");
                checkpoint(ctx, "MEMBER_DONE");
            }
        } else {
            // r==null 是成员无响应（目标返回 null/线程任务无结果），不是超时（超时在等待
            // 循环 deadline 分支已单独处理）；错误分类如实标 failed + "无响应"
            String err = r != null ? r.getStringParam(AI_P_RESPONSE, "failed") : "无响应";
            results.put(mn, "[错误] " + err);
            markMemberFailed(ctx, mn, h.attempt, dur, "failed");
            if (ctx.state != null) {
                ctx.state.setMember(mn, TLGroupSnapshot.FAILED, err, dur, h.attempt, "failed");
                checkpoint(ctx, "MEMBER_FAILED");
            }
        }
    }

    /** 拼接各成员结果为 【成员】内容 格式文本（无监理时的返回格式 / 监理审核的输入） */
    protected String mergeResults(LinkedHashMap<String, String> results) {
        StringBuilder merged = new StringBuilder();
        for (Map.Entry<String, String> e : results.entrySet())
            merged.append("【").append(e.getKey()).append("】\n").append(e.getValue()).append("\n\n");
        return merged.toString().trim();
    }

    /**
     * 监理审核循环：任务+各成员结果 发给监理（AGENT_CHAT），审核标准在监理自己的
     * md/system prompt 中，此处只携带 JSON 输出契约。
     * - 监理返回解析不出 retry 指令 → 即最终统一结果，返回 master
     * - 有 retry 且轮次未用尽 → 重跑被点名成员（parallel 只重发点名者，输入追加 [监理反馈]；
     *   sequential 整链重跑，任务追加全部反馈），更新结果后再审
     * - 轮次用尽仍不达标 / 监理不可用 → 返回当前拼接结果（不把 JSON 指令返给 master），WARN
     */
    protected TLMsg supervise(String task, LinkedHashMap<String, String> results, RunContext ctx) {
        // 恢复：终审输出已落盘 → 不重调 LLM，直接收尾（崩溃窗口）。
        // 旧版本曾把"停止时监理的 Aborted 结果"误存为终审输出；"⏹ 已中断"绝不能当终审，
        // 清掉后按正常流程重跑监理。
        if (ctx.checkpoint && ctx.state != null
                && !ctx.state.supervisorTerminalOutput.isEmpty()) {
            String out = ctx.state.supervisorTerminalOutput;
            if (!TurnOutcome.ABORTED_TEXT.equals(out.trim())) {
                if (ctx.progress != null) {
                    ctx.supervisorTerminal = true;
                    ctx.progress.member(supervisorName, TLAgentGroupProgressPublisher.TYPE_SUPERVISOR,
                            "DONE", ctx.state.supervisorRound + 1, 0, "resumed");
                    boolean partial = !ctx.failedMembers.isEmpty();
                    ctx.progress.overall(partial ? "PARTIAL" : "DONE", "resumed", ctx.elapsed());
                }
                return createMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, out);
            }
            ctx.state.supervisorTerminalOutput = "";
            checkpoint(ctx, "SUPERVISOR_RERUN_AFTER_ABORT");
        }

        // 停止早于监理调用：不再启动监理，直接按取消收口
        if (ctx.stopRequested()) {
            ctx.cancelled = true;
            checkpoint(ctx, "CANCELLED");
            return createMsg().setParam(RESULT, false).setParam(AI_P_CANCELLED, true);
        }

        TLBaseModule supervisor = (TLBaseModule) getModule(supervisorName);
        if (supervisor == null) {
            putLog("Group supervisor not found: " + supervisorName
                    + ", fallback to merged results", LogLevel.WARN);
            if (ctx.progress != null) {
                ctx.supervisorTerminal = true;
                ctx.progress.member(supervisorName, TLAgentGroupProgressPublisher.TYPE_SUPERVISOR,
                        "FAILED:missing", 1, 0, "supervisor not found");
                ctx.progress.overall("PARTIAL", "supervisor missing", ctx.elapsed());
            }
            String out = mergeResults(results);
            if (ctx.state != null) {
                ctx.state.supervisorTerminalOutput = out;
                checkpoint(ctx, "SUPERVISOR_MISSING");
            }
            return createMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, out);
        }
        String sid = memberSessionId(name, supervisorName, ctx.baseSession);

        int startRound = 0;
        // 恢复：上次审核已给出 retry 指令但还没执行完 → 先补跑 retry，再进审核循环
        if (ctx.checkpoint && ctx.state != null) {
            startRound = Math.max(0, ctx.state.supervisorRound);
            if (!ctx.state.pendingRetry.isEmpty()) {
                Map<String, String> retry = new LinkedHashMap<>(ctx.state.pendingRetry);
                int retryAttempt = startRound + 2;
                if (ctx.progress != null) {
                    ctx.supervisorTerminal = true;
                    ctx.progress.member(supervisorName,
                            TLAgentGroupProgressPublisher.TYPE_SUPERVISOR,
                            "RUNNING", retryAttempt, 0, "resume retry");
                }
                boolean ok = executeSupervisorRetry(task, results, ctx, retry, retryAttempt);
                if (ctx.progress != null) {
                    ctx.progress.member(supervisorName,
                            TLAgentGroupProgressPublisher.TYPE_SUPERVISOR,
                            ok ? "DONE" : "FAILED:retry", retryAttempt, 0,
                            ok ? "resume retry" : "resume retry failed");
                }
                ctx.state.pendingRetry.clear();
                ctx.state.supervisorRound = startRound + 1;
                checkpoint(ctx, "RETRY_DONE");
                if (!ok) {
                    String out = mergeResults(results);
                    ctx.state.supervisorTerminalOutput = out;
                    checkpoint(ctx, "SUPERVISOR_RETRY_FAILED");
                    if (ctx.progress != null)
                        ctx.progress.overall("PARTIAL", "rerun failed", ctx.elapsed());
                    return createMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, out);
                }
                startRound++;
                if (ctx.cancelled) {
                    String out = mergeResults(results);
                    return createMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, out);
                }
            }
        }

        for (int round = startRound; round <= maxReviewRounds; round++) {
            int attempt = round + 1;
            if (ctx.state != null) {
                ctx.state.supervisorRound = round;
                ctx.state.phase = "SUPERVISING";
                checkpoint(ctx, "SUPERVISOR_REVIEW");
            }
            if (ctx.progress != null)
                ctx.progress.member(supervisorName, TLAgentGroupProgressPublisher.TYPE_SUPERVISOR,
                        "RUNNING", attempt, 0, "round=" + attempt);
            String reviewInput = "任务：" + task
                    + "\n\n各成员执行结果：\n" + mergeResults(results)
                    + "\n\n请按你的审核标准逐个检查成员结果："
                    + "全部达标则直接输出面向用户的最终统一结果（不要提及审核过程）；"
                    + "若有成员结果不达标，只输出JSON（不要任何其他文字）："
                    + "{\"retry\":{\"成员名\":\"具体反馈意见\"}}";
            putLog("  → [Group-supervisor] " + supervisorName
                    + " 审核 (round " + (round + 1) + ")", LogLevel.DEBUG);
            long t0 = System.currentTimeMillis();
            TLMsg r;
            try {
                r = putMsg(supervisor, createMsg().setAction(AGENT_CHAT)
                        .setParam(AI_P_USERMESSAGE, reviewInput)
                        // 监理输入是"任务+成员结果"汇总（会引用成员"已写入 xx 文件"的汇报），
                        // 不是用户请求：跳过文件交付门禁，避免误判续跑
                        .setParam(AI_P_FILEGATESKIP, true)
                        .setSystemParam(AI_P_SESSIONID, sid)
                        .setSystemParam("rootSessionId", ctx.rootSessionId)
                        .setSystemParam(AI_P_ROUNDID, ctx.roundId)
                        .setSystemParam(AI_P_USERID, ctx.userId));
            } catch (Throwable t) {
                r = null;
                putLog("Group supervisor exception: " + t, LogLevel.WARN);
            }
            long duration = System.currentTimeMillis() - t0;
            if (r == null || !r.parseBoolean(RESULT, false)) {
                putLog("Group supervisor chat failed, fallback to merged results", LogLevel.WARN);
                if (ctx.progress != null) {
                    ctx.supervisorTerminal = true;
                    ctx.progress.member(supervisorName,
                            TLAgentGroupProgressPublisher.TYPE_SUPERVISOR,
                            "FAILED:fallback", attempt, duration, "");
                    ctx.progress.overall("PARTIAL", "supervisor fallback", ctx.elapsed());
                }
                String out = mergeResults(results);
                if (ctx.state != null) {
                    ctx.state.supervisorTerminalOutput = out;
                    checkpoint(ctx, "SUPERVISOR_FALLBACK");
                }
                return createMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, out);
            }
            // 监理被用户停止：Aborted 结果是 RESULT=true + cancelled=true，不能当终审输出
            if (r.parseBoolean(AI_P_CANCELLED, false)) {
                ctx.cancelled = true;
                if (ctx.state != null) ctx.state.supervisorTerminalOutput = "";
                if (ctx.progress != null) {
                    ctx.supervisorTerminal = true;
                    ctx.progress.member(supervisorName,
                            TLAgentGroupProgressPublisher.TYPE_SUPERVISOR,
                            "FAILED:cancelled", attempt, duration, "");
                }
                return createMsg().setParam(RESULT, false)
                        .setParam(AI_P_RESPONSE, "⏹ 组已被停止")
                        .setParam(AI_P_CANCELLED, true);
            }
            String resp = r.getStringParam(AI_P_RESPONSE, "");
            Map<String, String> retry = parseRetryDirective(resp);
            if (retry == null || retry.isEmpty()) {
                putLog("  ✓ [Group-supervisor] 审核通过，输出统一结果", LogLevel.DEBUG);
                if (ctx.progress != null) {
                    ctx.supervisorTerminal = true;
                    ctx.progress.member(supervisorName,
                            TLAgentGroupProgressPublisher.TYPE_SUPERVISOR,
                            "DONE", attempt, duration, "");
                    boolean partial = !ctx.failedMembers.isEmpty();
                    ctx.progress.overall(partial ? "PARTIAL" : "DONE",
                            partial ? "review approved" : "", ctx.elapsed());
                }
                if (ctx.state != null) {
                    ctx.state.supervisorTerminalOutput = resp;
                    ctx.state.phase = "FINALIZING";
                    checkpoint(ctx, "SUPERVISOR_OUTPUT");
                }
                return createMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, resp);
            }
            if (round == maxReviewRounds) {
                putLog("Group " + name + " review rounds exhausted, still failing: "
                        + retry.keySet(), LogLevel.WARN);
                if (ctx.progress != null) {
                    ctx.supervisorTerminal = true;
                    ctx.progress.member(supervisorName,
                            TLAgentGroupProgressPublisher.TYPE_SUPERVISOR,
                            "DONE", attempt, duration, "exhausted");
                    ctx.progress.overall("PARTIAL", "review exhausted", ctx.elapsed());
                }
                String out = mergeResults(results);
                if (ctx.state != null) {
                    ctx.state.supervisorTerminalOutput = out;
                    checkpoint(ctx, "SUPERVISOR_EXHAUSTED");
                }
                return createMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, out);
            }

            // 先落盘 retry 指令再执行：崩溃在 retry 中时恢复可从这里接着跑
            if (ctx.state != null) {
                ctx.state.pendingRetry.clear();
                ctx.state.pendingRetry.putAll(retry);
                checkpoint(ctx, "SUPERVISOR_DECISION");
            }
            putLog("  ↻ [Group-supervisor] 要求重跑: " + retry.keySet()
                    + " 反馈: " + retry.values(), LogLevel.DEBUG);
            int retryAttempt = round + 2;
            if (ctx.progress != null) {
                ctx.supervisorTerminal = true;
                ctx.progress.member(supervisorName,
                        TLAgentGroupProgressPublisher.TYPE_SUPERVISOR,
                        "DONE", attempt, duration, "retry");
            }
            boolean ok = executeSupervisorRetry(task, results, ctx, retry, retryAttempt);
            if (ctx.state != null) {
                ctx.state.pendingRetry.clear();
                ctx.state.supervisorRound = round + 1;
                checkpoint(ctx, "RETRY_DONE");
            }
            if (!ok) {
                String out = mergeResults(results);
                if (ctx.state != null) {
                    ctx.state.supervisorTerminalOutput = out;
                    checkpoint(ctx, "SUPERVISOR_RETRY_FAILED");
                }
                if (ctx.progress != null)
                    ctx.progress.overall("PARTIAL", "rerun failed", ctx.elapsed());
                return createMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, out);
            }
            if (ctx.cancelled) break;   // 用户停止：交给 executeRun 收 cancelled
        }
        String out = mergeResults(results);
        if (ctx.state != null) {
            ctx.state.supervisorTerminalOutput = out;
            checkpoint(ctx, "SUPERVISOR_END");
        }
        return createMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, out);
    }

    /**
     * 执行一次监理 retry（parallel 只重发点名成员；sequential 整链重跑）。
     * @return false = 无法执行/整链失败，调用方应返回当前拼接结果
     */
    private boolean executeSupervisorRetry(String task, LinkedHashMap<String, String> results,
                                           RunContext ctx, Map<String, String> retry, int retryAttempt) {
        if ("parallel".equals(mode)) {
            LinkedHashMap<String, String> retryTasks = new LinkedHashMap<>();
            for (Map.Entry<String, String> e : retry.entrySet()) {
                if (results.containsKey(e.getKey()))
                    retryTasks.put(e.getKey(), task + "\n\n[监理反馈] " + e.getValue());
            }
            if (retryTasks.isEmpty()) {
                putLog("Group supervisor named unknown members: "
                        + retry.keySet(), LogLevel.WARN);
                return false;
            }
            results.putAll(runParallel(retryTasks, ctx, retryAttempt));
            return true;
        }
        String fbTask = task + "\n\n[监理反馈] " + String.join("；", retry.values());
        LinkedHashMap<String, String> rerun = new LinkedHashMap<>();
        TLMsg err = runSequential(fbTask, rerun, ctx, retryAttempt);
        if (err != null) {
            putLog("Group sequential rerun failed, keep previous results", LogLevel.WARN);
            return false;
        }
        results.clear();
        results.putAll(rerun);
        return true;
    }

    /**
     * 宽容解析监理的 retry 指令：截取首个 '{' 到末个 '}'（天然剥掉 ```json 围栏），
     * gson 解析取 "retry" 对象 → 成员名→反馈 map。任何解析失败返回 null（视为最终结果）。
     */
    protected Map<String, String> parseRetryDirective(String resp) {
        if (resp == null || resp.isEmpty()) return null;
        try {
            int start = resp.indexOf('{');
            int end = resp.lastIndexOf('}');
            if (start < 0 || end <= start) return null;
            com.google.gson.JsonObject obj =
                    gson.fromJson(resp.substring(start, end + 1), com.google.gson.JsonObject.class);
            if (obj == null || !obj.has("retry") || !obj.get("retry").isJsonObject()) return null;
            Map<String, String> map = new LinkedHashMap<>();
            for (Map.Entry<String, com.google.gson.JsonElement> e : obj.getAsJsonObject("retry").entrySet()) {
                map.put(e.getKey(), e.getValue().isJsonPrimitive()
                        ? e.getValue().getAsString() : e.getValue().toString());
            }
            return map;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 投票/择优模式：同一任务并行发给全部成员，再按多数（或 supervisor 评审）选一个答案。
     *
     * <p>与 parallel 的区别：parallel 把所有成员结果拼接返回；vote 只返回胜出者的答案。
     * 与 supervise 的区别：supervisor 的既有契约是"审核不达标→打回重跑"，vote 里它只做
     * 一次 best-of-N 选择，不触发重跑。所有成员失败时返回结构化失败，不把 [错误] 当前答。</p>
     */
    protected TLMsg vote(String task, RunContext ctx) {
        LinkedHashMap<String, String> tasks = new LinkedHashMap<>();
        for (String mName : runMembers(ctx)) {
            if (mName == null || mName.trim().isEmpty()) continue;
            tasks.put(mName.trim(), task);
        }
        LinkedHashMap<String, String> results = runParallel(tasks, ctx, 1);
        if (ctx.cancelled || ctx.stopRequested())
            return createMsg().setParam(RESULT, false).setParam(AI_P_CANCELLED, true);

        LinkedHashMap<String, String> candidates = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : results.entrySet()) {
            String v = e.getValue();
            if (v == null || v.trim().isEmpty()) continue;
            if (v.startsWith("[错误]")) continue;
            candidates.put(e.getKey(), v);
        }
        if (candidates.isEmpty()) {
            putLog("Group " + name + " vote: all candidates failed", LogLevel.WARN);
            if (ctx.progress != null)
                ctx.progress.overall("FAILED", "all candidates failed", ctx.elapsed());
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_RESPONSE, "组 " + name + " 的所有成员均未返回有效结果");
        }

        // 恢复：评审已选出胜出者 → 直接复用（不重调 LLM）
        String winner = null;
        if (ctx.checkpoint && ctx.state != null && !ctx.state.voteWinner.isEmpty()
                && candidates.containsKey(ctx.state.voteWinner)) {
            winner = ctx.state.voteWinner;
        }
        if (winner == null) {
            winner = supervisorName != null ? judgeBest(task, candidates, ctx) : null;
            if (ctx.cancelled || ctx.stopRequested())
                return createMsg().setParam(RESULT, false).setParam(AI_P_CANCELLED, true);
            if (winner == null) winner = pickMajority(candidates);
        }
        if (winner == null || !candidates.containsKey(winner)) {
            // 理论上 candidates 非空时 pickMajority 必返回成员名；防御异常数据
            if (ctx.progress != null)
                ctx.progress.overall("FAILED", "no vote winner", ctx.elapsed());
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_RESPONSE, "组 " + name + " 无法从候选结果中选出答案");
        }

        if (ctx.state != null) {
            ctx.state.voteWinner = winner;
            checkpoint(ctx, "VOTE_WINNER");
        }
        putLog("Group " + name + " vote winner: " + winner
                + " (candidates=" + candidates.keySet() + ")", LogLevel.INFO);
        if (ctx.progress != null) {
            boolean partial = !ctx.failedMembers.isEmpty();
            ctx.progress.overall(partial ? "PARTIAL" : "DONE",
                    "vote winner=" + winner, ctx.elapsed());
        }
        return createMsg().setParam(RESULT, true)
                .setParam(AI_P_RESPONSE, candidates.get(winner))
                .setParam("voteWinner", winner);
    }

    /**
     * 让 supervisor 做一次 best-of-N 选择（不重跑成员）。
     * 任何失败（模块缺失/调用异常/JSON 非法/选了不存在的成员）返回 null，由调用方回落多数表决。
     */
    protected String judgeBest(String task, LinkedHashMap<String, String> candidates, RunContext ctx) {
        TLBaseModule judge = (TLBaseModule) getModule(supervisorName);
        if (judge == null) {
            putLog("Group " + name + " vote judge not found: " + supervisorName
                    + ", fallback to majority", LogLevel.WARN);
            if (ctx.progress != null) {
                ctx.progress.member(supervisorName, TLAgentGroupProgressPublisher.TYPE_SUPERVISOR,
                        "FAILED:missing", 1, 0, "judge not found");
            }
            return null;
        }
        StringBuilder prompt = new StringBuilder("任务：").append(task)
                .append("\n\n候选结果：\n");
        for (Map.Entry<String, String> e : candidates.entrySet()) {
            prompt.append("【").append(e.getKey()).append("】\n")
                    .append(e.getValue()).append("\n\n");
        }
        prompt.append("请从候选结果中选择最优的一个。只输出 JSON（不要任何其他文字）：")
                .append("{\"best\":\"成员名\"}");

        String sid = memberSessionId(name, supervisorName, ctx.baseSession);
        if (ctx.progress != null)
            ctx.progress.member(supervisorName, TLAgentGroupProgressPublisher.TYPE_SUPERVISOR,
                    "RUNNING", 1, 0, "vote judge");
        long t0 = System.currentTimeMillis();
        TLMsg r;
        try {
            r = putMsg(judge, createMsg().setAction(AGENT_CHAT)
                    .setParam(AI_P_USERMESSAGE, prompt.toString())
                    // 评审输入是"任务+候选结果"汇总，不是用户请求：跳过文件交付门禁
                    .setParam(AI_P_FILEGATESKIP, true)
                    .setSystemParam(AI_P_SESSIONID, sid)
                    .setSystemParam("rootSessionId", ctx.rootSessionId)
                    .setSystemParam(AI_P_ROUNDID, ctx.roundId)
                    .setSystemParam(AI_P_USERID, ctx.userId));
        } catch (Throwable t) {
            r = null;
            putLog("Group vote judge exception: " + t, LogLevel.WARN);
        }
        long duration = System.currentTimeMillis() - t0;
        if (r != null && r.parseBoolean(AI_P_CANCELLED, false)) {
            ctx.cancelled = true;
            if (ctx.progress != null)
                ctx.progress.member(supervisorName, TLAgentGroupProgressPublisher.TYPE_SUPERVISOR,
                        "FAILED:cancelled", 1, duration, "judge cancelled");
            return null;
        }
        if (r == null || !r.parseBoolean(RESULT, false)) {
            putLog("Group vote judge failed, fallback to majority", LogLevel.WARN);
            if (ctx.progress != null)
                ctx.progress.member(supervisorName, TLAgentGroupProgressPublisher.TYPE_SUPERVISOR,
                        "FAILED:fallback", 1, duration, "judge chat failed");
            return null;
        }
        String best = parseBestDirective(r.getStringParam(AI_P_RESPONSE, ""));
        if (best == null || !candidates.containsKey(best)) {
            putLog("Group vote judge returned invalid best: " + best
                    + ", fallback to majority", LogLevel.WARN);
            if (ctx.progress != null)
                ctx.progress.member(supervisorName, TLAgentGroupProgressPublisher.TYPE_SUPERVISOR,
                        "FAILED:fallback", 1, duration, "invalid best");
            return null;
        }
        if (ctx.progress != null)
            ctx.progress.member(supervisorName, TLAgentGroupProgressPublisher.TYPE_SUPERVISOR,
                    "DONE", 1, duration, "best=" + best);
        return best;
    }

    /**
     * 多数表决：按 trim 后的文本计数，平票取成员顺序最早者；空白候选已在 vote 中过滤。
     */
    protected String pickMajority(LinkedHashMap<String, String> candidates) {
        LinkedHashMap<String, Integer> counts = new LinkedHashMap<>();
        LinkedHashMap<String, String> firstMember = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : candidates.entrySet()) {
            String value = e.getValue();
            if (value == null) continue;
            String key = normalizeVoteValue(value);
            if (key.isEmpty()) continue;
            counts.merge(key, 1, Integer::sum);
            firstMember.putIfAbsent(key, e.getKey());
        }
        String bestKey = null;
        int bestCount = -1;
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            if (e.getValue() > bestCount) {
                bestCount = e.getValue();
                bestKey = e.getKey();
            }
        }
        return bestKey == null ? null : firstMember.get(bestKey);
    }

    /** 表决文本归一化：空白折叠、大小写不敏感、去首尾引号/句末标点（减少表面差异导致各投各票） */
    private static String normalizeVoteValue(String value) {
        if (value == null) return "";
        String s = value.replaceAll("\\s+", " ").trim();
        // 去首尾包裹引号/括号（中英文）
        while (s.length() > 1) {
            char first = s.charAt(0);
            char last = s.charAt(s.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')
                    || (first == '“' && last == '”') || (first == '‘' && last == '’')
                    || (first == '「' && last == '」') || (first == '『' && last == '』')
                    || (first == '(' && last == ')') || (first == '（' && last == '）')) {
                s = s.substring(1, s.length() - 1).trim();
            } else {
                break;
            }
        }
        while (s.length() > 1) {
            char last = s.charAt(s.length() - 1);
            if (last == '.' || last == '。' || last == '!' || last == '！'
                    || last == '?' || last == '？' || last == ';' || last == '；') {
                s = s.substring(0, s.length() - 1).trim();
            } else {
                break;
            }
        }
        return s.toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * 宽容解析评审的 best 指令：截取首个 '{' 到末个 '}'（剥掉 ```json 围栏），
     * 取字符串字段 "best"。任何解析失败返回 null（调用方回落多数表决）。
     */
    protected String parseBestDirective(String resp) {
        if (resp == null || resp.isEmpty()) return null;
        try {
            int start = resp.indexOf('{');
            int end = resp.lastIndexOf('}');
            if (start < 0 || end <= start) return null;
            com.google.gson.JsonObject obj =
                    gson.fromJson(resp.substring(start, end + 1), com.google.gson.JsonObject.class);
            if (obj == null || !obj.has("best") || !obj.get("best").isJsonPrimitive()) return null;
            String best = obj.get("best").getAsString();
            return best == null || best.trim().isEmpty() ? null : best.trim();
        } catch (Exception e) {
            return null;
        }
    }

    // ======================== 内部配置解析类 ========================

    /**
     * 解析组自身配置的 <agents> 名单。遵循 TLAiAgent.myConfig 模式，
     * 但用 LinkedHashMap 保序——名单顺序即 sequential 执行顺序。
     */
    protected class myConfig extends TLModuleConfig {
        protected LinkedHashMap<String, HashMap<String, String>> agents;

        public myConfig() {}

        public myConfig(String configFile, String configDir) {
            super(configFile, configDir);
        }

        public LinkedHashMap<String, HashMap<String, String>> getAgents() { return agents; }

        @Override
        protected void myConfig(XmlPullParser xpp) {
            super.myConfig(xpp);
            try {
                if (xpp.getName().equals("agents")) {
                    agents = getLinkedHashMap(xpp, "agents", "agent");
                }
            } catch (Throwable t) {
                putLog("TLAgentGroup config parse error: " + t.toString(), LogLevel.WARN);
            }
        }

        /** 与 TLModuleConfig.getHashMap 同构，改用 LinkedHashMap 保留 XML 名单顺序 */
        protected LinkedHashMap<String, HashMap<String, String>> getLinkedHashMap(
                XmlPullParser xpp, String firstTag, String tag) throws Throwable {
            LinkedHashMap<String, HashMap<String, String>> map = null;
            String findex = null;
            HashMap<String, String> sonMap = null;
            while (true) {
                xpp.next();
                if ((xpp.getEventType() == XmlPullParser.END_TAG && xpp.getName().equals(firstTag))
                        || xpp.getEventType() == XmlPullParser.END_DOCUMENT)
                    break;
                if (xpp.getEventType() == XmlPullParser.END_TAG && xpp.getName().equals(tag)) {
                    if (findex != null && sonMap != null) {
                        if (map == null)
                            map = new LinkedHashMap<>();
                        map.put(findex, sonMap);
                    }
                }
                if (xpp.getEventType() == XmlPullParser.START_TAG) {
                    if (xpp.getName().equals(tag)) {
                        sonMap = new HashMap<>();
                        // 按属性名取 key，不依赖属性顺序（与 TLModuleConfig.getHashMap 对齐）
                        String keyAttr = "name";
                        findex = xpp.getAttributeValue(null, "name");
                        if (findex == null && xpp.getAttributeCount() > 0) {
                            findex = xpp.getAttributeValue(0);
                            keyAttr = xpp.getAttributeName(0);
                        }
                        // 属性收集必须限定在 <agent> 内：放在 if 外会让嵌套子标签的
                        // 属性污染父配置；sonMap 为 null 时还会 NPE
                        for (int i = 0; i < xpp.getAttributeCount(); i++) {
                            String attrName = xpp.getAttributeName(i);
                            if (!keyAttr.equals(attrName))
                                sonMap.put(attrName, xpp.getAttributeValue(i));
                        }
                    }
                }
            }
            return map;
        }
    }
}
