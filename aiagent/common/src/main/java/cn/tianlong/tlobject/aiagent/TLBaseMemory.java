package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 抽象记忆模块基类。管理AI Agent的记忆存储和检索。
 * 短期记忆（内存Map，带TTL）和长期记忆（文件/数据库持久化）的具体实现继承此类。
 *
 * 创建日期：2026/7/4
 * 作者:tianlong
 */
public abstract class TLBaseMemory extends TLBaseModule
        implements TLAiAgentParamString, IUserDataPurgeable {

    /** 记忆类型：shortTerm / longTerm */
    protected String memoryType = "shortTerm";

    /** 默认过期时间（分钟），0 = 永不过期 */
    protected int defaultExptime = 0;

    /** 命名空间前缀，用于多Agent记忆隔离。通常设为所属Agent名称 */
    protected String agentNamespace = "";

    /** embedding 调用的实际 Provider 实例（由 Agent 注入；工厂单例无 apiKey，不可用名字查找） */
    protected TLLlmProvider embeddingProviderInstance;

    // ---- 会话摘要（攒批总结, tag=session_summary）----
    /** 是否开启摘要模式：开启后碎片照常落库，但召回只返回摘要条目 */
    protected boolean summaryEnabled = false;
    /** 攒批大小（碎片条数, 默认 40 轮） */
    protected int summaryBatchSize = 40;
    /** 摘要 provider 模块名（可选：配置了自建优先，否则借用 store 消息的 agentName） */
    protected String summaryProviderName;
    /** 摘要用模型（可选，provider 支持参数覆盖则生效） */
    protected String summaryModel;
    /**
     * 摘要生成默认异步：store 只登记缓冲并起 daemon 线程，不阻塞 chat 收尾/终帧。
     * 配 summaryAsync=false 可恢复同步（测试/排障）。
     */
    protected boolean summaryAsync = true;
    /** 摘要提示词（默认内置中文） */
    protected String summaryPrompt = DEFAULT_SUMMARY_PROMPT;
    protected static final String DEFAULT_SUMMARY_PROMPT =
            "请将以下对话历史碎片压缩为一段简洁的中文摘要。"
            + "保留：关键事实、用户偏好、未完成的任务、明确的约定。"
            + "不要添加新信息，不要逐条复述，直接用一段话概括。";
    /** 摘要条目标记 tag */
    protected static final String TAG_SESSION_SUMMARY = "session_summary";
    /** 碎片条目标记 tag（与 agent 保存点一致） */
    protected static final String TAG_CHAT_HISTORY = "chat_history";
    /** sessionId → 攒批中的碎片（Q→A 配对文本） */
    private final Map<String, List<String>> summaryBuffer = new ConcurrentHashMap<>();
    /** sessionId → 本批最新碎片对应的 context 最大 seq（coverSeq） */
    private final Map<String, Long> summaryCoverSeq = new ConcurrentHashMap<>();
    /** sessionId → 摘要生成中（同会话只允许一个 LLM 调用；失败后移除以便下轮重试） */
    private final Set<String> summaryGenerating = ConcurrentHashMap.newKeySet();
    /** sessionId → 最近一次碎片入库的 userId（用户级 clearAll 精确清该用户摘要缓冲用） */
    private final Map<String, String> summarySessionOwner = new ConcurrentHashMap<>();
    /** 历史碎片补批防重入（按 userId 粒度：同用户并发 search 只触发一次，不同用户互不阻塞） */
    private final Set<String> summarySeedInProgress = ConcurrentHashMap.newKeySet();
    /** 最近一次 store 的 agentName（后台补批借用 agent LLM 用；无则退回 summaryProvider 自建） */
    protected volatile String lastAgentName;
    /**
     * 摘要写入闸门：彻底删除用户时递增 epoch；在途摘要线程/补批线程在落库前比对，
     * 不一致即放弃，防止 purge 后被异步摘要复活。（summaryLock 同时保护摘要落库与清理）
     */
    protected final Object summaryLock = new Object();
    protected final java.util.concurrent.atomic.AtomicLong summaryEpoch =
            new java.util.concurrent.atomic.AtomicLong();

    public TLBaseMemory() {
        super();
    }

    public TLBaseMemory(String name) {
        super(name);
    }

    public TLBaseMemory(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }

    @Override
    protected void setModuleParams() {
        if (params != null) {
            if (params.get("memoryType") != null)
                memoryType = params.get("memoryType");
            if (params.get("defaultExptime") != null) {
                try {
                    defaultExptime = Integer.parseInt(params.get("defaultExptime"));
                } catch (NumberFormatException ignored) {}
            }
            if (params.get("agentNamespace") != null)
                agentNamespace = params.get("agentNamespace");
            if (params.get("summaryEnabled") != null)
                summaryEnabled = Boolean.parseBoolean(params.get("summaryEnabled"));
            if (params.get("summaryBatchSize") != null) {
                try { summaryBatchSize = Integer.parseInt(params.get("summaryBatchSize")); }
                catch (NumberFormatException ignored) {}
            }
            summaryProviderName = params.get("summaryProvider");
            summaryModel = params.get("summaryModel");
            if (params.get("summaryAsync") != null)
                summaryAsync = Boolean.parseBoolean(params.get("summaryAsync"));
            if (params.get("summaryPrompt") != null && !params.get("summaryPrompt").isEmpty())
                summaryPrompt = params.get("summaryPrompt");
        }
    }

    /**
     * 构建带命名空间前缀的key，用于多Agent记忆隔离。
     * 若agentNamespace为空则返回原始key，保持向后兼容。
     */
    protected String buildScopedKey(String key) {
        if (agentNamespace != null && !agentNamespace.isEmpty())
            return agentNamespace + ":" + key;
        return key;
    }

    @Override
    protected TLBaseModule init() {
        return this;
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = null;
        switch (msg.getAction()) {
            case MEMORY_STORE:
                returnMsg = store(fromWho, msg);
                break;
            case MEMORY_RETRIEVE:
                returnMsg = retrieve(fromWho, msg);
                break;
            case MEMORY_SEARCH:
                returnMsg = search(fromWho, msg);
                break;
            case MEMORY_DELETE:
                returnMsg = delete(fromWho, msg);
                break;
            case MEMORY_CLEARALL:
                returnMsg = clearAll(fromWho, msg);
                break;
            case "setEmbeddingProvider":
                if (msg.getParam("provider") instanceof TLLlmProvider)
                    embeddingProviderInstance = (TLLlmProvider) msg.getParam("provider");
                returnMsg = createMsg().setParam(RESULT, true);
                break;
            default:
                returnMsg = null;
        }
        return returnMsg;
    }

    // ======================== 抽象方法（子类实现） ========================

    /**
     * 存储记忆条目
     */
    protected abstract TLMsg store(Object fromWho, TLMsg msg);

    /**
     * 按键检索记忆
     */
    protected abstract TLMsg retrieve(Object fromWho, TLMsg msg);

    /**
     * 按查询文本搜索记忆（支持模糊/语义搜索）
     */
    protected abstract TLMsg search(Object fromWho, TLMsg msg);

    /**
     * 按键删除记忆
     */
    protected abstract TLMsg delete(Object fromWho, TLMsg msg);

    /**
     * 清除所有记忆
     */
    protected abstract TLMsg clearAll(Object fromWho, TLMsg msg);

    // ======================== 工具方法 ========================

    /**
     * 计算过期时间戳
     */
    protected long calculateExpiresAt(int exptimeMinutes) {
        if (exptimeMinutes <= 0) {
            if (defaultExptime <= 0) return 0L;
            exptimeMinutes = defaultExptime;
        }
        return System.currentTimeMillis() + (exptimeMinutes * 60L * 1000L);
    }

    // ======================== 用户级清理（彻底删除用户） ========================

    /** 编排器入口：phase 不是 memory 时跳过（其他实例会处理对应 phase）。 */
    @Override
    public TLMsg purgeUserData(TLMsg request) {
        if (!"memory".equals(request.getStringParam("phase", "")))
            return createMsg().setParam(RESULT, true).setParam("skipped", true);
        String userId = request.getStringParam("userId", "");
        List<String> sessionIds = request.getListParam("sessionIds", new ArrayList<>());
        return purgeUser(userId, sessionIds);
    }

    /** 按用户清理记忆（DB/文件子类实现）；默认不支持。 */
    protected TLMsg purgeUser(String userId, List<String> sessionIds) {
        return createMsg().setParam(RESULT, false).setParam("error", "unsupported");
    }

    /** 清摘要缓冲并递增 epoch（与摘要落库互斥）；sessionIds 为该用户的会话。 */
    protected void clearSummaryState(java.util.Collection<String> sessionIds) {
        synchronized (summaryLock) {
            summaryEpoch.incrementAndGet();
            if (sessionIds == null) return;
            for (String sid : sessionIds) {
                if (sid == null || sid.isEmpty()) continue;
                summaryBuffer.remove(sid);
                summaryCoverSeq.remove(sid);
                summaryGenerating.remove(sid);
                summarySessionOwner.remove(sid);
            }
        }
    }

    /**
     * 清空全部会话的摘要缓冲（全局 clearAll 用）：递增 epoch 阻止在途摘要落库，
     * 同时清掉缓冲/覆盖游标/生成标记，避免清空后残留碎片再次生成摘要写回。
     */
    protected void clearAllSummaryState() {
        synchronized (summaryLock) {
            summaryEpoch.incrementAndGet();
            synchronized (summaryBuffer) {
                summaryBuffer.clear();
                summaryCoverSeq.clear();
                summaryGenerating.clear();
                summarySessionOwner.clear();
            }
        }
    }

    /**
     * 清指定用户的摘要缓冲（用户级 clearAll / purgeUser 用）：按 collectSummaryFragment
     * 记录的 session 归属清该用户的会话；其他用户的缓冲保留。
     */
    protected void clearSummaryStateForUser(String userId) {
        if (userId == null || userId.isEmpty()) return;
        synchronized (summaryLock) {
            summaryEpoch.incrementAndGet();
            synchronized (summaryBuffer) {
                java.util.List<String> owned = new ArrayList<>();
                for (Map.Entry<String, String> e : summarySessionOwner.entrySet()) {
                    if (userId.equals(e.getValue())) owned.add(e.getKey());
                }
                for (String sid : owned) {
                    summaryBuffer.remove(sid);
                    summaryCoverSeq.remove(sid);
                    summaryGenerating.remove(sid);
                    summarySessionOwner.remove(sid);
                }
            }
        }
    }

    // ======================== 会话摘要（攒批总结） ========================

    /**
     * 碎片进攒批缓冲；满批生成摘要条目（tag=session_summary，metadata 带 sessionId + coverSeq）。
     * 由子类 store 在碎片照常落库后调用；摘要 LLM 解析混合（summaryProvider 自建 / 借用 agent）。
     */
    protected void collectSummaryFragment(String sessionId, String userId, String agentName,
                                          String fragmentValue, long maxSeq) {
        if (!summaryEnabled || fragmentValue == null) return;
        if (agentName != null && !agentName.isEmpty()) lastAgentName = agentName;
        int batch = Math.max(1, summaryBatchSize);
        synchronized (summaryBuffer) {
            List<String> buffer = summaryBuffer.computeIfAbsent(sessionId, k -> new ArrayList<>());
            buffer.add(fragmentValue);
            summarySessionOwner.put(sessionId, userId == null ? "" : userId);
            // 本条碎片对应的 context 最大 seq 作为本批 coverSeq 候选（agent 传入的最新 seq）
            summaryCoverSeq.put(sessionId, maxSeq);
            // 硬上限：LLM 持续失败时缓冲不能无限增长（丢最旧，摘要仍能基于新碎片推进）
            int maxBuffer = batch * 3;
            while (buffer.size() > maxBuffer) buffer.remove(0);
        }
        // 生成阶段不持锁；异步模式下 store 只登记/起 daemon，不阻塞 chat 收尾。
        if (!hasSummaryBatch(sessionId, batch)) return;
        if (!summaryGenerating.add(sessionId)) return;
        final long epoch = summaryEpoch.get();
        if (summaryAsync) {
            Thread t = new Thread(
                    () -> runSummaryLoop(sessionId, userId, agentName, maxSeq, batch, epoch),
                    "memory-summary-" + sessionId);
            t.setDaemon(true);
            try {
                t.start();
            } catch (Throwable e) {
                summaryGenerating.remove(sessionId);
                putLog("summary worker start failed: " + e, LogLevel.WARN);
            }
        } else {
            runSummaryLoop(sessionId, userId, agentName, maxSeq, batch, epoch);
        }
    }

    /** 缓冲是否已满一批（与 runSummaryLoop 取快照用同一把锁）。 */
    private boolean hasSummaryBatch(String sessionId, int batch) {
        synchronized (summaryBuffer) {
            List<String> buffer = summaryBuffer.get(sessionId);
            return buffer != null && buffer.size() >= batch;
        }
    }

    /**
     * 摘要生成循环：调用方已占用 summaryGenerating；成功一批后若又攒满继续，
     * 失败保留缓冲并退出（下次 store 重试）。同步/异步共用，防两套逻辑漂移。
     */
    private void runSummaryLoop(String sessionId, String userId, String agentName,
                                long fallbackCoverSeq, int batch, long epoch) {
        try {
            while (true) {
                if (epoch != summaryEpoch.get()) return;   // 用户数据已被彻底删除
                List<String> snapshot;
                long coverSeq;
                synchronized (summaryBuffer) {
                    List<String> buffer = summaryBuffer.get(sessionId);
                    if (buffer == null || buffer.size() < batch) return;
                    snapshot = new ArrayList<>(buffer);
                    Long cs = summaryCoverSeq.get(sessionId);
                    coverSeq = cs != null ? cs : fallbackCoverSeq;
                }
                if (!generateSummaryFromSnapshot(sessionId, userId, agentName, snapshot, coverSeq, epoch)) {
                    return;
                }
            }
        } finally {
            summaryGenerating.remove(sessionId);
        }
    }

    /**
     * 满批时 LLM 提炼摘要（兼容入口）。失败（provider 不可用 / LLM 调用失败）→ 缓冲保留，下次重试。
     * 实际生成在锁外进行，见 {@link #generateSummaryFromSnapshot}。
     */
    protected void maybeGenerateSummary(String sessionId, String userId, String agentName) {
        if (!summaryGenerating.add(sessionId)) return;
        try {
            long epoch = summaryEpoch.get();
            List<String> snapshot;
            long coverSeq;
            synchronized (summaryBuffer) {
                List<String> buffer = summaryBuffer.get(sessionId);
                if (buffer == null || buffer.isEmpty()) return;
                snapshot = new ArrayList<>(buffer);
                Long cs = summaryCoverSeq.get(sessionId);
                coverSeq = cs != null ? cs : 0L;
            }
            generateSummaryFromSnapshot(sessionId, userId, agentName, snapshot, coverSeq, epoch);
        } finally {
            summaryGenerating.remove(sessionId);
        }
    }

    /**
     * 用快照在锁外调 LLM 并落库；成功后只裁掉快照对应的前缀，生成期间新到的碎片保留。
     * @return true=已落库（可继续处理剩余满批碎片），false=失败（缓冲保留待重试）
     */
    private boolean generateSummaryFromSnapshot(String sessionId, String userId, String agentName,
                                                List<String> snapshot, long coverSeq, long epoch) {
        TLLlmProvider provider = resolveSummaryProvider(agentName);
        if (provider == null) {
            putLog("summary provider unavailable, buffer kept (session=" + sessionId + ")", LogLevel.WARN);
            return false;
        }

        String summary = callSummaryLlm(provider, snapshot, sessionId);
        if (summary == null || summary.isEmpty()) {
            putLog("summary generation failed, buffer kept (session=" + sessionId + ")", LogLevel.WARN);
            return false;
        }

        try {
            String key = "sum_" + sessionId + "_" + System.currentTimeMillis();
            // key 带 userId 前缀：与碎片同构，search 的 userId 前缀隔离照常生效
            String scopedKey = buildScopedKey(userId + ":" + TAG_SESSION_SUMMARY + ":" + key);
            TLMemoryEntry sEntry = new TLMemoryEntry(scopedKey, summary, memoryType);
            sEntry.setTag(TAG_SESSION_SUMMARY);
            Map<String, Object> meta = new HashMap<>();
            meta.put("sessionId", sessionId);
            meta.put("coverSeq", coverSeq);
            sEntry.setMetadata(meta);

            synchronized (summaryLock) {
                // 与 purge 互斥：LLM 调用期间用户被彻底删除 → 丢弃这次摘要，不落库
                if (epoch != summaryEpoch.get()) {
                    putLog("summary dropped after purge (session=" + sessionId + ")", LogLevel.DEBUG);
                    return false;
                }
                if (!storeSummaryEntry(sEntry)) {
                    putLog("summary store failed, buffer kept (session=" + sessionId + ")", LogLevel.WARN);
                    return false;
                }
                synchronized (summaryBuffer) {
                    List<String> buffer = summaryBuffer.get(sessionId);
                    if (buffer != null) {
                        int n = Math.min(snapshot.size(), buffer.size());
                        // 生成期间命中硬上限可能丢弃了快照头部——此时不能按长度盲删，否则会吞掉新碎片
                        boolean samePrefix = n > 0 && buffer.subList(0, n).equals(snapshot.subList(0, n));
                        if (samePrefix)
                            buffer.subList(0, n).clear();
                        else
                            putLog("summary buffer changed during generation, skip trim (session=" + sessionId + ")",
                                    LogLevel.DEBUG);
                        if (buffer.isEmpty()) {
                            summaryBuffer.remove(sessionId);
                            summaryCoverSeq.remove(sessionId);
                        }
                    }
                }
            }
            putLog("Session summary generated: " + sessionId + " coverSeq=" + coverSeq
                    + " fragments=" + snapshot.size(), LogLevel.INFO);
            return true;
        } catch (Exception e) {
            putLog("summary store failed: " + e.toString(), LogLevel.WARN);
            return false;
        }
    }

    /** 解析摘要 LLM：① summaryProvider 自建 ② 借用 agent（getLlmProvider） ③ 失败返回 null */
    protected TLLlmProvider resolveSummaryProvider(String agentName) {
        if (summaryProviderName != null && !summaryProviderName.isEmpty()) {
            try {
                Object m = getModule(summaryProviderName);
                if (m instanceof TLLlmProvider) {
                    putLog("Summary provider resolved (self): " + summaryProviderName, LogLevel.DEBUG);
                    return (TLLlmProvider) m;
                }
                putLog("summaryProvider not found: " + summaryProviderName, LogLevel.WARN);
            } catch (Exception e) {
                putLog("summaryProvider resolve failed: " + e.toString(), LogLevel.WARN);
            }
        }
        if (agentName != null && !agentName.isEmpty()) {
            try {
                // IGNOREMODULEISNULL：store 是工厂共享单例，agentName 可能是私有子 agent
                // （不在工厂实例表里）；缺模块时默认分支会 shutdown(-1)，一次摘要就带走整个应用。
                TLMsg refResult = putMsg(agentName,
                        createMsg().setAction("getLlmProvider").setParam("provName", "")
                                .setSystemParam(IGNOREMODULEISNULL, true));
                Object ref = refResult != null ? refResult.getParam("provider") : null;
                if (ref instanceof TLLlmProvider) {
                    putLog("Summary provider borrowed from agent: " + agentName, LogLevel.DEBUG);
                    return (TLLlmProvider) ref;
                }
                putLog("summary provider borrow no provider: agent=" + agentName
                        + " result=" + (refResult != null ? refResult.getStringParam(RESULT, "") : "null"), LogLevel.WARN);
            } catch (Exception e) {
                putLog("summary provider borrow failed: agent=" + agentName + " err=" + e, LogLevel.WARN);
            }
        }
        return null;
    }

    /** 调用 LLM 提炼摘要（非流式 completion，碎片拼成一条 user 消息）。 */
    protected String callSummaryLlm(TLLlmProvider provider, List<String> fragments,
                                    String sessionId) {
        try {
            StringBuilder body = new StringBuilder();
            for (String f : fragments) {
                body.append("- ").append(f).append("\n");
            }
            List<TLConversationHistory> input = new ArrayList<>();
            input.add(new TLConversationHistory(TLConversationHistory.Role.system, summaryPrompt));
            input.add(new TLConversationHistory(TLConversationHistory.Role.user, body.toString()));
            TLMsg llmMsg = createMsg().setAction(LLM_COMPLETION)
                    .setParam(AI_P_MESSAGEHISTORY, input)
                    // 推理模型的 reasoning 会吃光 max_tokens → content 空 → 被"reasoning 提升为正文"兜底，
                    // 存进记忆的"摘要"变成模型的思考过程（"我们需要回答用户…"），并被反复召回形成复读闭环
                    //（2026-10-06 事故；与 evals/会话标题内部调用同款处理）
                    .setParam(AI_P_REASONING_MODE, AI_P_REASONING_MODE_DISABLED)
                    .setParam(AI_P_MAXTOKENS, 1024);
            if (sessionId != null && !sessionId.isEmpty()) {
                // trace 按 sessionId 隔离；缺省会全落 provider_default.trace（2026-11-05 核实）
                llmMsg.setParam(AI_P_SESSIONID, sessionId);
            }
            if (summaryModel != null && !summaryModel.isEmpty()) {
                llmMsg.setParam(AI_P_MODEL, summaryModel);
            }
            TLMsg result = putMsg(provider, llmMsg);
            if (result == null) return null;
            // Provider 失败时返回 RESULT=false + AI_P_RESPONSE=中文错误文案（TLLlmProvider
            // executeHttpRequest 的错误路径，如"LLM 认证失败（HTTP 401）…"）。不校验 RESULT 的话，
            // 这串错误文案能通过 looksLikeMetaOutput（有汉字）被当摘要写进记忆、反复召回——
            // 与 2026-10-06 复读闭环事故同族。失败按"缓冲保留、下次重试"处理。
            if (!result.parseBoolean(RESULT, false)) {
                putLog("summary LLM call failed: "
                        + result.getStringParam("error",
                        result.getStringParam(AI_P_RESPONSE, "")), LogLevel.WARN);
                return null;
            }
            String summary = result.getStringParam(AI_P_RESPONSE, null);
            if (looksLikeMetaOutput(summary)) {
                putLog("summary rejected (meta/prompt echo), buffer kept", LogLevel.WARN);
                return null;   // 按失败处理：缓冲保留、下次重试（maybeGenerateSummary 既有语义）
            }
            return summary;
        } catch (Exception e) {
            putLog("summary LLM call failed: " + e.toString(), LogLevel.WARN);
            return null;
        }
    }

    /**
     * 摘要输出质量校验：拒绝"提示词回显/思考过程/无中文内容"的脏输出
     *（这类数据一旦入库会被反复召回，是 2026-10-06 复读闭环的燃料）
     */
    private boolean looksLikeMetaOutput(String s) {
        if (s == null || s.trim().isEmpty()) return true;
        String t = s.trim();
        if (t.contains("压缩为一段简洁的中文摘要") || t.contains("压缩为一段中文摘要")
                || t.contains("压成一段话") || t.contains("对话历史碎片")
                || t.contains("我们需要回答用户") || t.contains("We need respond to user")
                || t.contains("Let me re-read") || t.contains("Let me understand")
                || t.contains("The user asked me to compress")) return true;
        // 摘要必须是中文（防英文思考文本入库）
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) return false;
        }
        return true;
    }

    /**
     * 持久化摘要条目（子类实现：文件 JSONL / DB 表）。默认空实现（短记忆等不需要摘要的模块）。
     * <p>只有开启 summaryEnabled 才会被调用；走到这里说明子类忘了 override——摘要会生成但不落盘。
     * 不改成 abstract：短记忆模块本来就不需要摘要实现，强制实现会制造无意义空方法。
     */
    protected boolean storeSummaryEntry(TLMemoryEntry entry) {
        if (summaryEnabled)
            putLog("storeSummaryEntry not overridden in " + getClass().getName()
                    + "; summary entry will not be persisted", LogLevel.WARN);
        return false;
    }

    // ======================== 历史碎片补批（开启摘要后, 后台一次性增量） ========================

    /**
     * 历史碎片增量补批：search 时发现存在未被摘要覆盖的碎片（maxFragmentTs > maxSummaryTs）触发。
     * 后台 daemon 线程执行，不阻塞 search/store；防重入（进行中并发 search 只触发一次）；
     * 线程结束重置标志——成功则下轮 maxFragmentTs <= maxSummaryTs 自然不再触发，失败则下轮再试（碎片照常召回，自愈）。
     */
    protected void ensureSummarySeed(String userId, long fromTs) {
        if (!summaryEnabled) return;
        final String seedKey = userId == null ? "" : userId;
        if (!summarySeedInProgress.add(seedKey)) return;
        try {
            List<String> fragments = seedSummaryBuffer(userId, fromTs);
            if (fragments == null || fragments.isEmpty()) {
                summarySeedInProgress.remove(seedKey);
                return;
            }
            // 不足一批不浓缩：碎片继续累积（search 每轮复查触发），与 summaryBatchSize 攒批语义一致。
            // 原实现 Math.min 只限制批量上限，1-2 条碎片也会立即生成摘要 → 碎片与摘要 1:1 膨胀。
            if (fragments.size() < summaryBatchSize) {
                summarySeedInProgress.remove(seedKey);
                return;
            }
            final long epoch = summaryEpoch.get();
            Thread t = new Thread(() -> {
                try {
                    TLLlmProvider provider = resolveSummaryProvider(lastAgentName);
                    if (provider == null) return; // 下次再试
                    List<String> pending = new ArrayList<>(fragments);
                    while (!pending.isEmpty()) {
                        if (epoch != summaryEpoch.get()) return;   // 用户数据已被彻底删除
                        int n = Math.min(summaryBatchSize, pending.size());
                        List<String> batch = new ArrayList<>(pending.subList(0, n));
                        pending = new ArrayList<>(pending.subList(n, pending.size()));
                        String summary = callSummaryLlm(provider, batch, null);
                        if (summary == null || summary.isEmpty()) {
                            putLog("summary seed batch failed, remaining kept for retry (user=" + userId + ")", LogLevel.WARN);
                            return; // 剩余碎片下轮再试（未浓缩前照常召回）
                        }
                        synchronized (summaryLock) {
                            if (epoch != summaryEpoch.get()) return;
                            TLMemoryEntry seedEntry = createSeedSummaryEntry(userId, summary);
                            if (!storeSummaryEntry(seedEntry)) {
                                putLog("summary seed store failed, remaining kept for retry (user=" + userId + ")", LogLevel.WARN);
                                return;
                            }
                        }
                    }
                    putLog("Summary seed done for user: " + userId + " fragments=" + fragments.size(), LogLevel.INFO);
                } catch (Exception e) {
                    putLog("summary seed failed: " + e.toString(), LogLevel.WARN);
                } finally {
                    summarySeedInProgress.remove(seedKey);
                }
            }, "memory-summary-seed");
            t.setDaemon(true);
            t.start();
        } catch (Exception e) {
            summarySeedInProgress.remove(seedKey);
            putLog("summary seed start failed: " + e.toString(), LogLevel.WARN);
        }
    }

    /**
     * 收集该 userId 未被摘要覆盖的历史碎片（createdAt > fromTs，时间序）。
     * 子类实现（文件版遍历 cache / DB 版 SQL）；默认返回 null（不需要补批的模块）。
     */
    protected List<String> seedSummaryBuffer(String userId, long fromTs) {
        return null;
    }

    /** 构建补批摘要条目（历史碎片无会话归属：sessionId=null、coverSeq=0，仅作召回内容） */
    protected TLMemoryEntry createSeedSummaryEntry(String userId, String summary) {
        String key = "sum_legacy_" + System.currentTimeMillis() + "_"
                + java.util.UUID.randomUUID().toString().substring(0, 6);
        String scopedKey = buildScopedKey(userId + ":" + TAG_SESSION_SUMMARY + ":" + key);
        TLMemoryEntry sEntry = new TLMemoryEntry(scopedKey, summary, memoryType);
        sEntry.setTag(TAG_SESSION_SUMMARY);
        Map<String, Object> meta = new HashMap<>();
        meta.put("coverSeq", 0L);
        sEntry.setMetadata(meta);
        return sEntry;
    }

    // ======================== getters/setters ========================

    public String getMemoryType() { return memoryType; }
    public void setMemoryType(String memoryType) { this.memoryType = memoryType; }

    public int getDefaultExptime() { return defaultExptime; }
    public void setDefaultExptime(int defaultExptime) { this.defaultExptime = defaultExptime; }
}
