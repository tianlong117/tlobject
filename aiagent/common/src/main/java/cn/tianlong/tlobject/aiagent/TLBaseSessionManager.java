package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.*;

/**
 * 会话管理抽象基类——消息分发、参数提取、roundId 去重、history 组装。
 *
 * <p><b>轮次状态（state）生命周期</b>——四个状态共用一列，但查找语义不同，改动前先读这段：</p>
 * <ul>
 *   <li>{@code checkpoint}：轮次进行中的最新快照（聊天入口、每次 LLM 迭代前、每批工具执行后各写一次）。
 *       进程被杀时最后一行仍是 checkpoint → findIncomplete 视为"意外中断"，从该轮继续；
 *       正常收尾写 completed 后按同 roundId last-wins 覆盖。</li>
 *   <li>{@code pending_approval}：审批<b>开态</b>。审批拦截时写入，故意不写 completed
 *       （否则断点会被覆盖成 completed，findIncomplete 再也找不到）；直到 resume 收尾或
 *       discardOpenRound（旧名 discardPendingRound 保留别名）丢弃才关闭。黏住语义：其后
 *       任何新轮次写入都不得把它藏起来（assembleSession/findIncompleteMeta 有独立的"开态待批轮"查找分支）。</li>
 *   <li>{@code stopped}：用户主动停止的一轮（chatStopped 写入）。**不是未完成断点**——
 *       findIncomplete 不返回、登录不弹崩溃恢复框、openRoundCount 计 0；只作为"继续"的
 *       上下文来源：下一轮开始时 Agent 经 findStoppedRound 读取并注入断点状态，随后
 *       consumeStoppedRound 关闭。每会话只保留最近一个（新 stop 覆盖旧的；chatFinished 兜底清理）。</li>
 *   <li>{@code completed}：轮次已关闭（正常完成 / 非用户中断 / stopped 被消费或覆盖 / 断点被丢弃）。
 *       findIncomplete 不再返回。</li>
 * </ul>
 *
 * <p>落盘粒度是"轮"，不是"迭代"：同一 roundId 的多次写入按 last-wins 收敛（文件版追加、
 * DB 版删后插）。resume 沿用原 roundId 收尾，因此调用方必须带 {@code stateRoundMessages}
 * 前缀，只写恢复后的新增量会把原轮 messages 永久覆盖丢。</p>
 *
 * 子类需实现下面 7 个存储相关方法，即可支持文件或数据库等不同后端。
 * <b>storeRound 契约</b>：传入的 Map 可能没有 {@code roundSeq}（Agent 侧不生成）。
 * 后端必须为每个新 roundId 分配该会话内单调递增的序号；同一 roundId 的 last-wins
 * 重写必须沿用原序号（resume/checkpoint 收尾不能把轮次挪到末尾）。
 *
 * @author tianlong
 * @date 2026/8/2
 */
public abstract class TLBaseSessionManager extends TLBaseModule implements TLAiAgentParamString {

    /** 是否开启断点保存/恢复 */
    protected boolean enableCheckpoint = false;

    /** JSON 序列化 */
    protected com.google.gson.Gson gson = new com.google.gson.Gson();

    // ======================== 构造函数 ========================

    public TLBaseSessionManager() { super(); }
    public TLBaseSessionManager(String name) { super(name); }
    public TLBaseSessionManager(String name, TLObjectFactory modulefactory) { super(name, modulefactory); }

    @Override
    protected TLBaseModule init() { return this; }

    // ======================== 子类必须实现的 4 个抽象方法 ========================

    /** 存储一轮会话数据 */
    protected abstract void storeRound(java.util.Map<String, Object> roundData);

    /**
     * 带成功判定的存储（H-30）：写失败返回 false——doSessionUpdated/chatFinished/chatAborted/
     * chatStopped 据此返回 RESULT=false 而不是在无返回值的 storeRound 后无条件 RESULT=true 假成功。
     * 默认调 storeRound 并视为成功；具体后端（文件/DB）覆盖为真实结果判定。
     */
    protected boolean storeRoundChecked(java.util.Map<String, Object> roundData) {
        storeRound(roundData);
        return true;
    }

    /** 加载指定会话的所有轮次原始数据，返回 List<Map>（每条包含 roundId, roundSeq, messages 等） */
    protected abstract java.util.List<java.util.Map<String, Object>> loadRoundData(String sessionId, String userId);

    /** 查找最近会话的元数据，返回 null 表示无会话 */
    protected abstract java.util.Map<String, Object> findLatestMeta(String userId);

    /**
     * 查找该用户最近的未完成断点会话（state=checkpoint 或 pending_approval），返回 null 表示无断点。
     * 注意：断点会话不一定是最新会话（断点后用户可能又聊过其他会话）——
     * 必须按 state 过滤查最近一条，而不是"最近会话再判状态"。
     * sessionId 非空时只在该会话内查找（断点弹框的"放弃该操作"路径按会话精确定位）。
     */
    protected abstract java.util.Map<String, Object> findIncompleteMeta(String userId, String sessionId);

    /**
     * 带排除集合的未完成断点查找（全局探测用：跳过正在本进程运行的会话）。
     * 运行中的轮次在存储里同样是 checkpoint 快照，但它是"进行中"而非"意外中断断点"——
     * 登录后由「继续会话」接入实时流继续观看，不该弹断点恢复框（2027-01-02 真机：任务运行中
     * 退出登录再登录弹「断点续传」）。默认忽略 exclude（保持旧实现/测试替身兼容）；
     * DB/文件实现覆盖为真正排除，支持调用方循环拿下一个候选。
     */
    protected java.util.Map<String, Object> findIncompleteMeta(String userId, String sessionId,
                                                               java.util.Set<String> excludeSessionIds) {
        return findIncompleteMeta(userId, sessionId);
    }

    /** 删除指定会话的所有数据；返回是否删除成功（false → 上层不得报"已删除"） */
    protected abstract boolean deleteSessionData(String sessionId, String userId);

    /** 列出所有会话的元数据列表（每条含 title 字段，无标题为空串） */
    protected abstract java.util.List<java.util.Map<String, Object>> listSessionsMeta(String userId);

    /**
     * 设置会话标题。onlyIfEmpty=true 时仅在当前无标题时写入（agent 自动起名用）；
     * false 时直接覆盖（前端改名用）。返回是否真的写了（条件不满足/会话不存在/写失败 → false）。
     */
    protected abstract boolean setSessionTitle(String sessionId, String userId, String title, boolean onlyIfEmpty);

    /** 置顶/取消置顶（DB 版写 ai_sessions.pinned，文件版写 _session_pins.idx sidecar） */
    protected abstract boolean setSessionPinned(String sessionId, String userId, boolean pinned);

    // ======================== 消息分发 ========================

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        switch (msg.getAction()) {
            case "sessionUpdated":  return doSessionUpdated(fromWho, msg);
            case "chatFinished":    return doChatFinished(fromWho, msg);
            case "chatAborted":     return doChatAborted(fromWho, msg);
            case "chatStopped":     return doChatStopped(fromWho, msg);
            case "findStoppedRound": return doFindStoppedRound(fromWho, msg);
            case "consumeStoppedRound": return doConsumeStoppedRound(fromWho, msg);
            case "findIncomplete":  return doFindIncomplete(fromWho, msg);
            case "listSessions":    return doListSessions(fromWho, msg);
            case "sessionOwner":    return doSessionOwner(msg);
            case "sessionExists":   return doSessionExists(msg);
            case "loadSession":     return doLoadSession(fromWho, msg);
            case "loadRound":       return doLoadRound(fromWho, msg);
            case SESSION_SEARCHHISTORY: return doSearchHistory(fromWho, msg);
            case SESSION_READHISTORYROUND: return doReadHistoryRound(fromWho, msg);
            case "continueSession": return doContinueSession(fromWho, msg);
            case "deleteSession":   return doDeleteSession(fromWho, msg);
            case "deleteDerivedSession": return doDeleteDerivedSession(fromWho, msg);
            case "listUserSessionIds": return doListUserSessionIds(msg);
            case "purgeUserSessions":  return doPurgeUserSessions(msg);
            case "setSessionTitle": return doSetSessionTitle(fromWho, msg);
            case "setSessionPinned": return doSetSessionPinned(fromWho, msg);
            case "discardOpenRound":
            case "discardPendingRound": return doDiscardPendingRound(fromWho, msg);
            default: return null;
        }
    }

    /**
     * 列出某用户全部会话 id（**不过滤 task_***——彻底删除必须覆盖任务执行会话）。
     * 默认存储不支持时返回空表；DB/文件实现覆盖。
     */
    protected TLMsg doListUserSessionIds(TLMsg msg) {
        return createMsg().setParam(RESULT, true)
                .setParam("sessionIds", new java.util.ArrayList<String>());
    }

    /**
     * 按用户批量删除会话（含 task_*）；默认存储不支持。
     * 返回 {success, sessionsDeleted, roundsDeleted}。
     */
    protected TLMsg doPurgeUserSessions(TLMsg msg) {
        return createMsg().setParam(RESULT, false).setParam("error", "unsupported");
    }

    // ======================== Agent 通知处理 ========================

    @SuppressWarnings("unchecked")
    private TLMsg doSessionUpdated(Object fromWho, TLMsg msg) {
        if (!enableCheckpoint) return createMsg().setParam(RESULT, true);
        // 写路径同样做归属守卫：知道他人 sessionId 不能往对方会话写轮次/覆盖汇总
        TLMsg deny = denyIfNotOwner(msg.getStringParam("sessionId", ""),
                msg.getStringParam("userId", null));
        if (deny != null) return deny;
        if (!storeRoundChecked(buildRoundData(msg, msg.containsParam("pendingToolCall")
                ? SESSION_STATE_PENDING_APPROVAL : SESSION_STATE_CHECKPOINT)))
            return createMsg().setParam(RESULT, false).setParam("error", "storeRound failed");
        return createMsg().setParam(RESULT, true);
    }

    @SuppressWarnings("unchecked")
    private TLMsg doChatFinished(Object fromWho, TLMsg msg) {
        if (!enableCheckpoint) return createMsg().setParam(RESULT, true);
        TLMsg deny = denyIfNotOwner(msg.getStringParam("sessionId", ""),
                msg.getStringParam("userId", null));
        if (deny != null) return deny;
        if (!storeRoundChecked(buildRoundData(msg, SESSION_STATE_COMPLETED)))
            return createMsg().setParam(RESULT, false).setParam("error", "storeRound failed");
        // 新一轮正常收尾：上一轮遗留的 stopped 断点已被消费/失效，顺手关闭（安全网）
        closeStoppedRounds(loadRoundData(msg.getStringParam("sessionId", ""),
                msg.getStringParam("userId", null)), null);
        return createMsg().setParam(RESULT, true);
    }

    @SuppressWarnings("unchecked")
    private TLMsg doChatAborted(Object fromWho, TLMsg msg) {
        if (!enableCheckpoint) return createMsg().setParam(RESULT, true);
        TLMsg deny = denyIfNotOwner(msg.getStringParam("sessionId", ""),
                msg.getStringParam("userId", null));
        if (deny != null) return deny;
        // 非人为中断（级联停止/异常收口）：存为 completed，不留断点。
        // 用户主动停止走 chatStopped（stopped 状态，供下一轮"继续"使用）。
        if (!storeRoundChecked(buildRoundData(msg, SESSION_STATE_COMPLETED)))
            return createMsg().setParam(RESULT, false).setParam("error", "storeRound failed");
        return createMsg().setParam(RESULT, true);
    }

    /**
     * 用户主动停止的一轮：状态 stopped（区别于意外中断的 checkpoint）。
     * 不是"未完成断点"（findIncomplete 不返回，登录不弹崩溃恢复框），只作为"继续"的
     * 上下文来源：下一轮开始时 Agent 读取并注入断点状态，随后消费（consumeStoppedRound）。
     * 每会话只保留最近一个 stopped 轮——写入新的时把旧的关成 completed。
     */
    @SuppressWarnings("unchecked")
    private TLMsg doChatStopped(Object fromWho, TLMsg msg) {
        if (!enableCheckpoint) return createMsg().setParam(RESULT, true);
        String sessionId = msg.getStringParam("sessionId", "");
        String userId = msg.getStringParam("userId", null);
        TLMsg deny = denyIfNotOwner(sessionId, userId);
        if (deny != null) return deny;
        closeStoppedRounds(loadRoundData(sessionId, userId),
                msg.getStringParam("roundId", ""));
        if (!storeRoundChecked(buildRoundData(msg, SESSION_STATE_STOPPED)))
            return createMsg().setParam(RESULT, false).setParam("error", "storeRound failed");
        return createMsg().setParam(RESULT, true);
    }

    /** 把除 exceptRoundId 外的 stopped 轮关成 completed（每会话只留最近一个 stopped）。 */
    private void closeStoppedRounds(java.util.List<java.util.Map<String, Object>> rounds,
                                    String exceptRoundId) {
        if (rounds == null || rounds.isEmpty()) return;
        for (java.util.Map<String, Object> r : latestRoundsByRoundId(rounds).values()) {
            if (!SESSION_STATE_STOPPED.equals(String.valueOf(r.get("state")))) continue;
            String rid = String.valueOf(r.getOrDefault("roundId", ""));
            if (exceptRoundId != null && !exceptRoundId.isEmpty() && exceptRoundId.equals(rid)) continue;
            r.put("state", SESSION_STATE_COMPLETED);
            storeRound(r);
        }
    }

    /**
     * 查最近一个 stopped 轮（用户主动停止、尚未被"继续"消费的那一轮）。
     * 返回 roundId/userMessage/agentName/savedAt；无则 RESULT=false。
     */
    private TLMsg doFindStoppedRound(Object fromWho, TLMsg msg) {
        if (!enableCheckpoint) return createMsg().setParam(RESULT, false);
        String sessionId = msg.getStringParam("sessionId", "");
        String userId = msg.getStringParam("userId", null);
        if (sessionId.isEmpty())
            return createMsg().setParam(RESULT, false).setParam("error", "missing sessionId");
        TLMsg deny = denyIfNotOwner(sessionId, userId);
        if (deny != null) return deny;
        java.util.Map<String, Object> target =
                latestStoppedRound(loadRoundData(sessionId, userId));
        if (target == null) return createMsg().setParam(RESULT, false);
        return createMsg().setParam(RESULT, true)
                .setParam("sessionId", sessionId)
                .setParam("roundId", String.valueOf(target.getOrDefault("roundId", "")))
                .setParam("userMessage", target.getOrDefault("userMessage", ""))
                .setParam("agentName", target.getOrDefault("agentName", ""))
                .setParam("savedAt", target.getOrDefault("savedAt", 0L))
                .setParam("state", SESSION_STATE_STOPPED);
    }

    /** 消费 stopped 断点：把该轮改为 completed（Agent 注入断点状态后调用）。 */
    private TLMsg doConsumeStoppedRound(Object fromWho, TLMsg msg) {
        if (!enableCheckpoint) return createMsg().setParam(RESULT, true);
        String sessionId = msg.getStringParam("sessionId", "");
        String userId = msg.getStringParam("userId", null);
        if (sessionId.isEmpty())
            return createMsg().setParam(RESULT, false).setParam("error", "missing sessionId");
        TLMsg deny = denyIfNotOwner(sessionId, userId);
        if (deny != null) return deny;
        String expect = msg.getStringParam("roundId", "");
        boolean consumed = false;
        for (java.util.Map<String, Object> r :
                latestRoundsByRoundId(loadRoundData(sessionId, userId)).values()) {
            if (!SESSION_STATE_STOPPED.equals(String.valueOf(r.get("state")))) continue;
            if (!expect.isEmpty() && !expect.equals(String.valueOf(r.get("roundId")))) continue;
            r.put("state", SESSION_STATE_COMPLETED);
            storeRound(r);
            consumed = true;
        }
        return createMsg().setParam(RESULT, true).setParam("consumed", consumed);
    }

    /** 最近一个 stopped 轮（按 roundId last-wins 后取 roundSeq 最大者） */
    private java.util.Map<String, Object> latestStoppedRound(
            java.util.List<java.util.Map<String, Object>> rounds) {
        java.util.Map<String, Object> best = null;
        int bestSeq = Integer.MIN_VALUE;
        for (java.util.Map<String, Object> r : latestRoundsByRoundId(rounds).values()) {
            if (!SESSION_STATE_STOPPED.equals(String.valueOf(r.get("state")))) continue;
            int seq = roundSeqOf(r);
            if (best == null || seq >= bestSeq) { best = r; bestSeq = seq; }
        }
        return best;
    }

    /** 从消息中提取参数，构建轮次数据 Map */
    @SuppressWarnings("unchecked")
    private java.util.Map<String, Object> buildRoundData(TLMsg msg, String state) {
        java.util.Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("sessionId", msg.getStringParam("sessionId", ""));
        data.put("userId", msg.getStringParam("userId", ""));
        data.put("agentName", msg.getStringParam("agentName", ""));
        data.put("roundId", msg.getStringParam("roundId", ""));
        data.put("state", state);
        data.put("userMessage", msg.getStringParam("userMessage", ""));
        data.put("model", msg.getStringParam("model", ""));
        data.put("temperature", msg.getDoubleParam("temperature", 0.7));
        data.put("maxTokens", msg.getIntParam("maxTokens", 4096));
        data.put("messages", msg.getParam("messages"));
        if (msg.containsParam("pendingToolCall"))
            data.put("pendingToolCall", msg.getParam("pendingToolCall"));
        String approvalId = msg.getStringParam(AI_P_APPROVAL_ID, "");
        if (!approvalId.isEmpty()) data.put(AI_P_APPROVAL_ID, approvalId);
        return data;
    }

    /**
     * 会话属主（null = 未知/不适用，不阻止）。DB 版按 ai_sessions.user_id 查；
     * 文件版按用户目录存储天然隔离，无需覆盖。
     */
    protected String sessionOwnerOf(String sessionId) {
        return null;
    }

    /** 会话管理器是否支持持久属主查询（文件版无属主列，返回 false） */
    protected boolean supportsSessionOwnerLookup() { return false; }
    /** 属主查询故障标记（DB 实现覆盖；用于区分"无属主"与"查询失败"） */
    protected void clearSessionOwnerLookupError() { }
    protected boolean sessionOwnerLookupError() { return false; }

    /** 只读查询会话属主（webui claim/stop 的跨用户校验；内部 action，不进 /api/command）。 */
    private TLMsg doSessionOwner(TLMsg msg) {
        String sessionId = msg.getStringParam("sessionId", "");
        clearSessionOwnerLookupError();
        String owner = sessionId.isEmpty() ? null : sessionOwnerOf(sessionId);
        boolean found = owner != null && !owner.isEmpty();
        return createMsg().setParam(RESULT, true)
                .setParam("found", found)
                .setParam("supported", supportsSessionOwnerLookup())
                .setParam("error", sessionOwnerLookupError())
                .setParam("owner", found ? owner : "");
    }

    /**
     * 会话是否存在（写回/复活防护用；2026-12-31 审计 M5）：
     * 默认基于持久属主查询（DB 版：查 ai_sessions；查询故障返回 null）；文件版按会话文件是否存在覆盖。
     * @return true/false；null = 无法确认（调用方 fail-closed 不写回）
     */
    protected Boolean sessionExistsOf(String sessionId, String userId) {
        if (sessionId == null || sessionId.isEmpty()) return false;
        clearSessionOwnerLookupError();
        String owner = sessionOwnerOf(sessionId);
        if (sessionOwnerLookupError()) return null;
        if (owner == null) return false;
        if (userId != null && !userId.isEmpty() && !owner.equals(userId)) return false;
        return true;
    }

    private TLMsg doSessionExists(TLMsg msg) {
        String sessionId = msg.getStringParam("sessionId", "");
        String userId = msg.getStringParam("userId", "");
        if (sessionId.isEmpty())
            return createMsg().setParam(RESULT, false).setParam("error", "missing sessionId");
        Boolean exists;
        try {
            exists = sessionExistsOf(sessionId, userId);
        } catch (Exception e) {
            exists = null;
        }
        if (exists == null)
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "session exists lookup failed");
        return createMsg().setParam(RESULT, true).setParam("exists", exists);
    }

    /**
     * 显式指定 sessionId 的读写操作统一做归属校验：知道他人 sessionId 也不能读取/续写/丢弃。
     * userId 为空（内部/系统调用未带身份）不阻止，保持既有内部链路可用。
     */
    private TLMsg denyIfNotOwner(String sessionId, String userId) {
        if (sessionId == null || sessionId.isEmpty()) return null;
        if (userId == null || userId.isEmpty()) return null;
        // 先清 ThreadLocal 错误标记（DB 实现按线程记，线程池复用不能读到上次的残留）
        clearSessionOwnerLookupError();
        String owner = sessionOwnerOf(sessionId);
        if (sessionOwnerLookupError()) {
            // 查询故障 ≠ 无属主：fail-closed，拒绝访问
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "会话属主查询失败，拒绝访问: " + sessionId)
                    .setParam("errorCode", "forbidden");
        }
        if (owner != null && owner.isEmpty()) {
            // DB 实现区分"行存在但 user_id 为空"（返回 ""）与"行不存在"（返回 null）：
            // 无主会话不允许多人共享读取，fail-closed
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "会话无有效属主，拒绝访问: " + sessionId)
                    .setParam("errorCode", "forbidden");
        }
        if (owner != null && !owner.equals(userId)) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "无权访问该会话: " + sessionId)
                    .setParam("errorCode", "forbidden");
        }
        return null;
    }

    // ======================== 控制台/agentService 查询 ========================

    /** 查找最近一个未完成的断点（checkpoint 或 pending_approval；可选按 sessionId 限定） */
    private TLMsg doFindIncomplete(Object fromWho, TLMsg msg) {
        // 查最近的未完成会话（按 state 过滤，而非"最近会话再判状态"——
        // 断点后用户可能又聊过其他会话，最近会话是 completed 也应能找到断点）
        String userId = msg.getStringParam("userId", null);
        String sessionId = msg.getStringParam("sessionId", null);
        // 全局探测可由调用方传 excludeSessionIds 排除已确认正在运行的会话（调用方循环驱动）
        java.util.Set<String> exclude = parseExcludeSessionIds(msg.getParam("excludeSessionIds"));
        java.util.Map<String, Object> meta = exclude.isEmpty()
                ? findIncompleteMeta(userId, sessionId)
                : findIncompleteMeta(userId, sessionId, exclude);
        // 纵深防御：全局断点探测（未指定 sessionId）不返回内部派生业务会话（biz:*）——
        // 子 Agent 的断点不是用户可恢复的断点；显式按 sessionId 查仍可定位（排障/内部路径）
        if (meta != null && (sessionId == null || sessionId.isEmpty())
                && TLAiAgentParamString.isInternalSessionId(
                        String.valueOf(meta.getOrDefault("sessionId", "")))) {
            meta = null;
        }
        if (meta == null) return createMsg().setParam(RESULT, false);
        String state = String.valueOf(meta.getOrDefault("state", ""));
        // approvalId 统一从轮次明细取（会话汇总表无该列；取该会话最后一个待批轮）。
        // 必须与 findIncompleteMeta 同口径（roundId last-wins + roundSeq 最大）：文件版追加写，
        // 直接遍历原始行会取到已被 chatFinished 覆盖的旧 pending 行（可能带着已失效的 approvalId）。
        if (SESSION_STATE_PENDING_APPROVAL.equals(state)) {
            java.util.Map<String, Object> target = findOpenPendingRound(
                    loadRoundData(String.valueOf(meta.getOrDefault("sessionId", "")), userId));
            if (target != null) {
                Object aid = target.get(AI_P_APPROVAL_ID);
                if (aid != null && !String.valueOf(aid).isEmpty())
                    meta.put(AI_P_APPROVAL_ID, String.valueOf(aid));
            }
        }
        // roundId / iteration：会话断点恢复联动按 (userId, roundId) 找回本轮中断的工作流 run；
        // 断点提示显示轮次号。findIncompleteMeta 的两种来源不一定带这两个字段（DB 汇总表兜底
        // 两样都没有），缺时从开态轮补取（只在探测路径发生，代价可接受）。
        String roundId = String.valueOf(meta.getOrDefault("roundId", ""));
        long iteration = asLong(meta.get("roundSeq"));
        String metaSid = String.valueOf(meta.getOrDefault("sessionId", ""));
        if ((roundId.isEmpty() || iteration <= 0) && !metaSid.isEmpty()) {
            java.util.Map<String, Object> open =
                    findOpenRoundByState(loadRoundData(metaSid, userId), state);
            if (open != null) {
                if (roundId.isEmpty()) roundId = String.valueOf(open.getOrDefault("roundId", ""));
                if (iteration <= 0) iteration = asLong(open.get("roundSeq"));
            }
        }
        return createMsg()
                .setParam(RESULT, true)
                .setParam("sessionId", metaSid)
                .setParam("agentName", meta.getOrDefault("agentName", ""))
                .setParam("userMessage", meta.getOrDefault("userMessage", ""))
                .setParam("savedAt", meta.getOrDefault("savedAt", 0L))
                .setParam("iteration", iteration)
                .setParam("state", state)
                .setParam("roundId", roundId)
                .setParam(AI_P_APPROVAL_ID, meta.getOrDefault(AI_P_APPROVAL_ID, ""));
    }

    /** 解析 excludeSessionIds 消息参数：集合/数组/逗号分隔字符串，统一为 LinkedHashSet。 */
    private static java.util.Set<String> parseExcludeSessionIds(Object raw) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        if (raw == null) return out;
        if (raw instanceof java.util.Collection) {
            for (Object o : (java.util.Collection<?>) raw)
                if (o != null && !String.valueOf(o).isEmpty()) out.add(String.valueOf(o));
        } else if (raw instanceof Object[]) {
            for (Object o : (Object[]) raw)
                if (o != null && !String.valueOf(o).isEmpty()) out.add(String.valueOf(o));
        } else {
            for (String s : String.valueOf(raw).split(",")) {
                String t = s == null ? "" : s.trim();
                if (!t.isEmpty()) out.add(t);
            }
        }
        return out;
    }

    /**
     * 丢弃开态断点（pending_approval 或意外中断 checkpoint），把该轮改为 completed。
     * 可选 {@code state} 参数按状态限定目标（{@code checkpoint} / {@code pending_approval}）：
     * 丢弃方必须与它看到的断点类型一致，否则 API/控制台陈旧入口会误关另一类断点
     * （关掉待批轮却不撤销审批 → 审批悬挂、会话卡死；待批已解决后误丢更新的普通断点）。
     * 不带 {@code state} 时保持旧行为：待批优先（黏住语义，待批轮会压制其后写入的普通断点），
     * 否则取最新 checkpoint（旧名 discardPendingRound 的别名语义）。
     */
    private TLMsg doDiscardPendingRound(Object fromWho, TLMsg msg) {
        if (!enableCheckpoint) return createMsg().setParam(RESULT, true);
        String sessionId = msg.getStringParam("sessionId", "");
        String userId = msg.getStringParam("userId", null);
        String wantState = msg.getStringParam("state", "");
        if (sessionId.isEmpty()) return createMsg().setParam(RESULT, false).setParam("error", "missing sessionId");
        TLMsg deny = denyIfNotOwner(sessionId, userId);
        if (deny != null) return deny;
        java.util.List<java.util.Map<String, Object>> rounds = loadRoundData(sessionId, userId);
        // 与 findIncomplete / assembleSession 同口径：先按 roundId last-wins，再取 roundSeq 最大的
        // 开态轮。直接遍历原始行会挑到"已被 chatFinished 覆盖、但旧 pending 行还在文件里"的
        // 陈旧行（文件版 storeRound 是追加写），也可能在多开态轮时挑错轮次。
        java.util.Map<String, Object> target = findOpenRoundByState(rounds, wantState);
        if (target == null) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", SESSION_STATE_PENDING_APPROVAL.equals(wantState)
                            ? "no pending_approval round" : "no open checkpoint round");
        }
        // 目标轮锁定（会话断点恢复联动）：调用方基于某个 roundId 探测到工作流 run 后再来丢弃，
        // 窗口内目标轮若已变化（另一个断点先写入），不能错关到别的轮次
        String expectRoundId = msg.getStringParam("expectedRoundId", "");
        if (expectRoundId != null && !expectRoundId.isEmpty()
                && !expectRoundId.equals(String.valueOf(target.get("roundId")))) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "断点状态已变化（目标轮不匹配），未执行丢弃");
        }
        target.put("state", SESSION_STATE_COMPLETED);
        // 残留的 pendingToolCall/approvalId 会被恢复路径（assembleSession/doLoadRound）重新暴露——被取消的工具调用不得复活
        target.remove("pendingToolCall");
        target.remove(AI_P_APPROVAL_ID);
        // 新鲜度校验：目标轮必须仍是该会话的开态轮——窗口内会话已继续的话，
        // 用陈旧快照重存会以 last-wins 覆盖新一轮（历史里终答丢失的故障类）
        java.util.Map<String, Object> freshTarget =
                findOpenRoundByState(loadRoundData(sessionId, userId), wantState);
        if (freshTarget == null
                || !String.valueOf(freshTarget.get("roundId")).equals(String.valueOf(target.get("roundId")))) {
            return createMsg().setParam(RESULT, false).setParam("error", "断点状态已变化（会话已继续），未执行丢弃");
        }
        storeRound(target);
        // 写后验证：storeRound 静默吞异常，不得在未落盘时谎报成功（假成功一族）。
        // 只校验“目标轮”本身已变成 completed —— 不能用 findIncompleteMeta：
        // 同会话若还有另一个开态轮，它会返回那一轮，导致本次已成功却误报失败；
        // 用户按提示重试时会把第二个待批轮也丢弃。
        String targetRoundId = String.valueOf(target.get("roundId"));
        java.util.Map<String, Object> afterTarget =
                latestRoundsByRoundId(loadRoundData(sessionId, userId)).get(targetRoundId);
        if (afterTarget == null
                || !SESSION_STATE_COMPLETED.equals(String.valueOf(afterTarget.get("state")))) {
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "丢弃未落盘（目标断点轮未更新，storeRound 失败），请重试");
        }
        return createMsg().setParam(RESULT, true);
    }

    /** 最新开态 checkpoint 轮：按 roundId last-wins 后 state=checkpoint 且 roundSeq 最大 */
    private java.util.Map<String, Object> findLatestOpenCheckpointRound(
            java.util.List<java.util.Map<String, Object>> rounds) {
        java.util.Map<String, Object> best = null;
        long bestSeq = Long.MIN_VALUE;
        for (java.util.Map<String, Object> r : latestRoundsByRoundId(rounds).values()) {
            if (!SESSION_STATE_CHECKPOINT.equals(String.valueOf(r.get("state")))) continue;
            long seq = asLong(r.get("roundSeq"));
            if (best == null || seq > bestSeq) { best = r; bestSeq = seq; }
        }
        return best;
    }

    /** 开态断点轮：待批优先（黏住语义），否则最新 checkpoint */
    private java.util.Map<String, Object> findOpenRound(java.util.List<java.util.Map<String, Object>> rounds) {
        java.util.Map<String, Object> t = findOpenPendingRound(rounds);
        return t != null ? t : findLatestOpenCheckpointRound(rounds);
    }

    /** 按 state 限定开态断点：checkpoint / pending_approval；空 = 旧行为（待批优先，再 checkpoint） */
    private java.util.Map<String, Object> findOpenRoundByState(
            java.util.List<java.util.Map<String, Object>> rounds, String wantState) {
        if (SESSION_STATE_CHECKPOINT.equals(wantState)) return findLatestOpenCheckpointRound(rounds);
        if (SESSION_STATE_PENDING_APPROVAL.equals(wantState)) return findOpenPendingRound(rounds);
        return findOpenRound(rounds);
    }

    private static long asLong(Object v) {
        if (v instanceof Number) return ((Number) v).longValue();
        if (v != null) { try { return Long.parseLong(String.valueOf(v)); } catch (NumberFormatException ignored) {} }
        return 0L;
    }

    /**
     * 同 roundId last-wins（文件版 storeRound 为追加写，DB 版为删后插）。
     * 断点丢弃/新鲜度校验必须与 assembleSession 用同一口径，否则会挑到被后续
     * chatFinished 覆盖的旧 pending 行。
     */
    private java.util.LinkedHashMap<String, java.util.Map<String, Object>> latestRoundsByRoundId(
            java.util.List<java.util.Map<String, Object>> rounds) {
        java.util.LinkedHashMap<String, java.util.Map<String, Object>> byId = new java.util.LinkedHashMap<>();
        if (rounds == null) return byId;
        for (java.util.Map<String, Object> r : rounds) {
            if (r == null) continue;
            byId.put(String.valueOf(r.getOrDefault("roundId", "")), r);
        }
        return byId;
    }

    /** 开态待批轮：去重后状态仍为 pending_approval、roundSeq 最大者；无则 null */
    private java.util.Map<String, Object> findOpenPendingRound(
            java.util.List<java.util.Map<String, Object>> rounds) {
        java.util.Map<String, Object> best = null;
        int bestSeq = Integer.MIN_VALUE;
        for (java.util.Map<String, Object> r : latestRoundsByRoundId(rounds).values()) {
            if (!SESSION_STATE_PENDING_APPROVAL.equals(String.valueOf(r.get("state")))) continue;
            int seq = roundSeqOf(r);
            // 并列取迭代顺序更靠后的一条（loadRoundData 的稳定顺序）
            if (seq >= bestSeq) {
                bestSeq = seq;
                best = r;
            }
        }
        return best;
    }

    /** 兼容各后端 roundSeq 类型（文件版 Integer、DB 版 objToInt、旧数据 String/Double） */
    private static int roundSeqOf(java.util.Map<String, Object> r) {
        Object v = r.get("roundSeq");
        if (v instanceof Number) return ((Number) v).intValue();
        if (v == null) return 0;
        try { return (int) Double.parseDouble(String.valueOf(v).trim()); }
        catch (Exception ignored) { return 0; }
    }

    /** 列出所有历史会话 */
    @SuppressWarnings("unchecked")
    private TLMsg doListSessions(Object fromWho, TLMsg msg) {
        java.util.List<java.util.Map<String, Object>> sessions = listSessionsMeta(msg.getStringParam("userId", null));
        if (sessions == null) sessions = java.util.Collections.emptyList();
        return createMsg().setParam(RESULT, true).setParam("sessions", sessions);
    }

    /** 加载指定会话的完整数据 */
    @SuppressWarnings("unchecked")
    private TLMsg doLoadSession(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam("sessionId", "");
        String userId = msg.getStringParam("userId", null);
        TLMsg deny = denyIfNotOwner(sessionId, userId);
        if (deny != null) return deny;
        TLMsg assembled = assembleSession(sessionId, userId);
        if (assembled == null)
            return createMsg().setParam(RESULT, false).setParam("error", "No checkpoint found")
                    .setParam("errorCode", "not_found");
        return assembled;
    }

    /**
     * 加载指定轮次（roundId + agentName）的完整消息——trace 定点重放的数据源。
     * 同 roundId 多行取最后一条（storeRound 对同 roundId 删后插，last-wins 语义与 assembleSession 一致）。
     * agentName 过滤防御：子 agent 若开了 checkpoint 会以相同 (session_id, round_id) 覆盖父行。
     */
    @SuppressWarnings("unchecked")
    private TLMsg doLoadRound(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam("sessionId", "");
        String userId = msg.getStringParam("userId", null);
        String roundId = msg.getStringParam("roundId", "");
        String agentName = msg.getStringParam("agentName", "");
        if (sessionId.isEmpty() || roundId.isEmpty())
            return createMsg().setParam(RESULT, false).setParam("error", "sessionId/roundId 必填");
        TLMsg deny = denyIfNotOwner(sessionId, userId);
        if (deny != null) return deny;

        java.util.List<java.util.Map<String, Object>> rounds = loadRoundData(sessionId, userId);
        if (rounds == null || rounds.isEmpty())
            return createMsg().setParam(RESULT, false).setParam("error", "轮次消息未持久化: " + roundId);

        java.util.Map<String, Object> target = null;
        for (java.util.Map<String, Object> r : rounds) {
            if (roundId.equals(r.get("roundId"))
                    && (agentName.isEmpty() || agentName.equals(r.get("agentName")))) {
                target = r;  // last-wins
            }
        }
        if (target == null)
            return createMsg().setParam(RESULT, false).setParam("error", "轮次消息未持久化: " + roundId);

        List<TLConversationHistory> history = new ArrayList<>();
        Object msgs = target.get("messages");
        if (msgs instanceof List) {
            for (Object m : (List<?>) msgs) {
                if (m instanceof TLConversationHistory)
                    history.add((TLConversationHistory) m);
            }
        }

        TLMsg result = new TLMsg();
        result.setParam(RESULT, true);
        result.setParam("sessionId", target.getOrDefault("sessionId", ""));
        result.setParam("roundId", target.getOrDefault("roundId", ""));
        result.setParam("state", target.getOrDefault("state", ""));
        result.setParam("agentName", target.getOrDefault("agentName", ""));
        result.setParam("userMessage", target.getOrDefault("userMessage", ""));
        result.setParam("model", target.getOrDefault("model", ""));
        result.setParam("temperature", target.getOrDefault("temperature", 0.7));
        result.setParam("maxTokens", target.getOrDefault("maxTokens", 4096));
        result.setParam("history", history);
        result.setParam("count", history.size());
        return result;
    }

    /**
     * 只读检索当前会话历史轮次（session_history 工具的托底层）。
     *
     * <p>不经过模型上下文窗口，直接从已保存的轮次里找——这就是"老记录托底"。
     * 按角色权重 + 正文长度排序：助手长回答优先于用户短句/工具输出，避免最近的
     * "我在找可能的爱"这类过程轮次把原始答案挤出结果。</p>
     *
     * <p>输入：sessionId/userId（当前会话，由 skill 从 systemArgs 注入）、query、
     * limit（默认 5）、maxSnippetChars（默认 400）、role（assistant 默认 / user /
     * tool / any）、excludeRoundId（排除当前进行中的轮次，防止匹配用户本轮提问）。</p>
     */
    @SuppressWarnings("unchecked")
    private TLMsg doSearchHistory(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam("sessionId", "");
        String userId = msg.getStringParam("userId", "");
        String query = msg.getStringParam("query", "").trim();
        String roleFilter = msg.getStringParam("role", "assistant").trim().toLowerCase(Locale.ROOT);
        String excludeRoundId = msg.getStringParam("excludeRoundId", "");
        int limit = msg.getIntParam("limit", 5);
        int maxSnippetChars = msg.getIntParam("maxSnippetChars", 400);
        if (sessionId.isEmpty())
            return createMsg().setParam(RESULT, false).setParam("error", "sessionId 必填");
        TLMsg deny = denyIfNotOwner(sessionId, userId);
        if (deny != null) return deny;
        if (query.isEmpty())
            return createMsg().setParam(RESULT, false).setParam("error", "query 必填");
        if (limit <= 0) limit = 5;
        if (limit > 50) limit = 50;
        if (maxSnippetChars < 80) maxSnippetChars = 80;
        if (maxSnippetChars > 2000) maxSnippetChars = 2000;

        List<Map<String, Object>> rounds = loadRoundData(sessionId, userId);
        if (rounds == null) rounds = new ArrayList<>();
        String needle = query.toLowerCase(Locale.ROOT);

        List<Map<String, Object>> matches = new ArrayList<>();
        for (Map<String, Object> round : rounds) {
            if (!excludeRoundId.isEmpty()
                    && excludeRoundId.equals(strOf(round.get("roundId")))) continue;
            if (!roundBelongsToUser(round, userId)) continue;
            Object msgsObj = round.get("messages");
            if (!(msgsObj instanceof List)) continue;
            for (int i = 0; i < ((List<?>) msgsObj).size(); i++) {
                Object o = ((List<?>) msgsObj).get(i);
                if (!(o instanceof TLConversationHistory)) continue;
                TLConversationHistory h = (TLConversationHistory) o;
                if (h.getRole() == null || h.getRole() == TLConversationHistory.Role.system
                        || h.getRole() == TLConversationHistory.Role.reasoning) continue;
                if (!roleAllowed(roleFilter, h.getRole())) continue;
                String content = h.getContent();
                if (content == null || content.isEmpty()) continue;
                if (!containsQuery(content, needle)) continue;

                Map<String, Object> r = new LinkedHashMap<>();
                r.put("sessionId", sessionId);
                r.put("roundSeq", roundSeqOf(round));
                r.put("roundId", strOf(round.get("roundId")));
                r.put("role", h.getRole().name());
                r.put("messageIndex", i);
                r.put("userMessage", strOf(round.get("userMessage")));
                r.put("createdAt", firstNonNull(round.get("createdAt"), round.get("created_at")));
                r.put("contentLength", content.length());
                r.put("_content", content);   // 仅用于排序/片段，返回给 skill 前移除
                matches.add(r);
            }
        }
        matches.sort((a, b) -> {
            int ra = roleWeight(strOf(a.get("role"))), rb = roleWeight(strOf(b.get("role")));
            if (ra != rb) return Integer.compare(rb, ra);
            int la = (Integer) a.get("contentLength"), lb = (Integer) b.get("contentLength");
            if (la != lb) return Integer.compare(lb, la);
            return Integer.compare(intOf(b.get("roundSeq")), intOf(a.get("roundSeq")));
        });

        List<Map<String, Object>> results = new ArrayList<>();
        for (Map<String, Object> m : matches) {
            if (results.size() >= limit) break;
            String content = (String) m.remove("_content");
            m.put("snippet", snippet(content, needle, maxSnippetChars));
            results.add(m);
        }
        return createMsg().setParam(RESULT, true)
                .setParam("results", results)
                .setParam("totalMatches", matches.size())
                .setParam("limit", limit);
    }

    /**
     * 读取指定轮次的原文。默认取该轮最后一条非空 assistant（导出场景的答案正文）；
     * messageIndex 可指定具体消息。只读，长度按 maxChars 截断并显式标记。
     */
    @SuppressWarnings("unchecked")
    private TLMsg doReadHistoryRound(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam("sessionId", "");
        String userId = msg.getStringParam("userId", "");
        String roundId = msg.getStringParam("roundId", "");
        int wantedSeq = msg.getIntParam("roundSeq", -1);
        int messageIndex = msg.getIntParam("messageIndex", -1);
        int maxChars = msg.getIntParam("maxChars", 20000);
        if (sessionId.isEmpty())
            return createMsg().setParam(RESULT, false).setParam("error", "sessionId 必填");
        TLMsg deny = denyIfNotOwner(sessionId, userId);
        if (deny != null) return deny;
        if (roundId.isEmpty() && wantedSeq < 0)
            return createMsg().setParam(RESULT, false).setParam("error", "roundId 或 roundSeq 必填");
        if (maxChars <= 0) maxChars = 20000;
        if (maxChars > 200000) maxChars = 200000;

        List<Map<String, Object>> rounds = loadRoundData(sessionId, userId);
        if (rounds == null) rounds = new ArrayList<>();
        Map<String, Object> target = null;
        // 同 roundId 多行是常态（文件版 storeRound 追加写，同轮每轮迭代/收尾各写一份），
        // 读取必须 last-wins，与 doLoadRound / assembleSession 同口径。
        // 旧实现 break 取第一行 → 读到该轮最早的未完成快照，与已恢复的历史不一致。
        for (Map<String, Object> r : rounds) {
            if (!roundBelongsToUser(r, userId)) continue;
            if (!roundId.isEmpty()) {
                if (roundId.equals(strOf(r.get("roundId")))) target = r;
            } else if (roundSeqOf(r) == wantedSeq) {
                target = r;
            }
        }
        if (target == null)
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "轮次不存在: " + (roundId.isEmpty() ? wantedSeq : roundId));

        List<TLConversationHistory> msgs = new ArrayList<>();
        Object msgsObj = target.get("messages");
        if (msgsObj instanceof List) {
            for (Object o : (List<?>) msgsObj)
                if (o instanceof TLConversationHistory) msgs.add((TLConversationHistory) o);
        }
        int idx = messageIndex;
        if (idx >= 0) {
            if (idx >= msgs.size())
                return createMsg().setParam(RESULT, false)
                        .setParam("error", "messageIndex 越界: " + idx + "，该轮共 " + msgs.size() + " 条");
        } else {
            idx = lastIndexOfRole(msgs, TLConversationHistory.Role.assistant);
            if (idx < 0) idx = lastNonEmptyNonSystem(msgs);
        }
        if (idx < 0)
            return createMsg().setParam(RESULT, false).setParam("error", "该轮没有可读取的正文");

        TLConversationHistory h = msgs.get(idx);
        String content = h.getContent() == null ? "" : h.getContent();
        boolean truncated = content.length() > maxChars;
        if (truncated)
            content = content.substring(0, maxChars) + "\n…(已截断，原 " + content.length() + " 字符)";
        return createMsg().setParam(RESULT, true)
                .setParam("sessionId", sessionId)
                .setParam("roundSeq", roundSeqOf(target))
                .setParam("roundId", strOf(target.get("roundId")))
                .setParam("userMessage", strOf(target.get("userMessage")))
                .setParam("createdAt", firstNonNull(target.get("createdAt"), target.get("created_at")))
                .setParam("role", h.getRole() == null ? "" : h.getRole().name())
                .setParam("messageIndex", idx)
                .setParam("messageCount", msgs.size())
                .setParam("content", content)
                .setParam("truncated", truncated);
    }

    private static boolean roleAllowed(String filter, TLConversationHistory.Role role) {
        if (filter == null || filter.isEmpty() || "any".equals(filter)) return true;
        return filter.equals(role.name().toLowerCase(Locale.ROOT));
    }

    private static int roleWeight(String role) {
        if ("assistant".equalsIgnoreCase(role)) return 3;
        if ("user".equalsIgnoreCase(role)) return 2;
        if ("tool".equalsIgnoreCase(role)) return 1;
        return 0;
    }

    private static boolean roundBelongsToUser(Map<String, Object> round, String userId) {
        if (userId == null || userId.isEmpty()) return true;
        String roundUser = strOf(round.get("userId"));
        // 无主轮次（user_id 为空/缺失）不再对任意用户放行：fail-closed
        return userId.equals(roundUser);
    }

    private static boolean containsQuery(String text, String needle) {
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.contains(needle)) return true;
        String[] tokens = needle.split("\\s+");
        if (tokens.length <= 1) return false;
        for (String t : tokens)
            if (!t.isEmpty() && !lower.contains(t)) return false;
        return true;
    }

    private static String snippet(String text, String needle, int max) {
        String lower = text.toLowerCase(Locale.ROOT);
        int pos = lower.indexOf(needle);
        if (pos < 0) {
            for (String t : needle.split("\\s+")) {
                if (!t.isEmpty()) {
                    pos = lower.indexOf(t);
                    if (pos >= 0) break;
                }
            }
        }
        if (pos < 0) pos = 0;
        int start = Math.max(0, pos - 80);
        int end = Math.min(text.length(), start + max);
        if (end - start < max) start = Math.max(0, end - max);
        String s = text.substring(start, end);
        if (start > 0) s = "…" + s;
        if (end < text.length()) s = s + "…";
        return s;
    }

    private static int lastIndexOfRole(List<TLConversationHistory> msgs,
                                       TLConversationHistory.Role role) {
        for (int i = msgs.size() - 1; i >= 0; i--) {
            TLConversationHistory h = msgs.get(i);
            if (h != null && h.getRole() == role
                    && h.getContent() != null && !h.getContent().isEmpty()) return i;
        }
        return -1;
    }

    private static int lastNonEmptyNonSystem(List<TLConversationHistory> msgs) {
        for (int i = msgs.size() - 1; i >= 0; i--) {
            TLConversationHistory h = msgs.get(i);
            if (h != null && h.getRole() != TLConversationHistory.Role.system
                    && h.getRole() != TLConversationHistory.Role.reasoning
                    && h.getContent() != null && !h.getContent().isEmpty()) return i;
        }
        return -1;
    }

    private static int intOf(Object v) {
        if (v instanceof Number) return ((Number) v).intValue();
        try { return Integer.parseInt(String.valueOf(v)); } catch (Exception e) { return 0; }
    }

    private static String strOf(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private static Object firstNonNull(Object a, Object b) {
        return a != null ? a : b;
    }

    /** 继续历史会话 */
    @SuppressWarnings("unchecked")
    private TLMsg doContinueSession(Object fromWho, TLMsg msg) {
        String targetId = msg.getStringParam("sessionId", null);
        String userId = msg.getStringParam("userId", null);

        if (targetId == null || targetId.isEmpty()) {
            java.util.Map<String, Object> latest = findLatestMeta(userId);
            if (latest != null) targetId = (String) latest.get("sessionId");
            if (targetId == null)
                return createMsg().setParam(RESULT, false).setParam("error", "No session to continue");
        }
        TLMsg deny = denyIfNotOwner(targetId, userId);
        if (deny != null) return deny;

        TLMsg assembled = assembleSession(targetId, userId);
        if (assembled == null)
            return createMsg().setParam(RESULT, false).setParam("error", "Session not found: " + targetId);

        List<TLConversationHistory> history =
                (List<TLConversationHistory>) assembled.getParam("history");
        TLMsg result = createMsg()
                .setParam(RESULT, true)
                .setParam("sessionId", targetId)
                .setParam("count", history != null ? history.size() : 0)
                .setParam("history", history);
        // assembleSession 的状态与状态轮消息块：AgentService 据此算 openRoundCount
        if (assembled.containsParam("state")) result.setParam("state", assembled.getParam("state"));
        if (assembled.containsParam("stateRoundMessages"))
            result.setParam("stateRoundMessages", assembled.getParam("stateRoundMessages"));
        return result;
    }

    /** 删除会话（先校验存在性，避免删除不存在的会话也返回成功） */
    @SuppressWarnings("unchecked")
    private TLMsg doDeleteSession(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam("sessionId", "");
        String userId = msg.getStringParam("userId", null);
        if (sessionId.isEmpty()) return createMsg().setParam(RESULT, false).setParam("error", "sessionId 必填");
        // 存在性校验：在用户会话列表中查找（只允许删自己的会话）
        boolean exists = false;
        try {
            java.util.List<java.util.Map<String, Object>> sessions = listSessionsMeta(userId);
            if (sessions != null) {
                for (java.util.Map<String, Object> s : sessions) {
                    if (sessionId.equals(s.get("sessionId"))) { exists = true; break; }
                }
            }
        } catch (Exception ignored) {}
        if (!exists) return createMsg().setParam(RESULT, false).setParam("error", "会话不存在: " + sessionId);
        boolean deleted = deleteSessionData(sessionId, userId);
        if (!deleted)
            return createMsg().setParam(RESULT, false).setParam("error", "删除会话数据失败: " + sessionId);
        return createMsg().setParam(RESULT, true);
    }

    /**
     * 删除内部派生业务会话（biz:&lt;sid&gt;）的持久化历史：人类会话 /clear 时配合清业务总控上下文，
     * 防止其空上下文自动 loadDerivedSessionHistory 把旧历史重新加载回来（无该会话数据视为成功）。
     */
    private TLMsg doDeleteDerivedSession(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam("sessionId", "");
        String userId = msg.getStringParam("userId", null);
        if (sessionId == null || sessionId.isEmpty())
            return createMsg().setParam(RESULT, false).setParam("error", "sessionId 必填");
        if (TLAiAgentParamString.isInternalSessionId(sessionId))
            return createMsg().setParam(RESULT, false).setParam("error", "只接受人类会话 sessionId");
        boolean deleted = deleteSessionData(INTERNAL_SESSION_PREFIX + sessionId, userId);
        return createMsg().setParam(RESULT, deleted)
                .setParam("derivedSessionId", INTERNAL_SESSION_PREFIX + sessionId);
    }

    // ======================== 会话标题 ========================

    /**
     * 设置/更新会话标题（webui 侧栏改名、agent 自动起名共用）。
     * 契约：RESULT=true + updated（是否真的写了）；sessionId 缺失为参数错误 → RESULT=false。
     */
    private TLMsg doSetSessionTitle(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam("sessionId", "");
        if (sessionId == null || sessionId.isEmpty())
            return createMsg().setParam(RESULT, false).setParam("error", "sessionId 必填");
        String userId = msg.getStringParam("userId", null);
        String title = msg.getStringParam("title", "");
        if (title == null) title = "";
        boolean onlyIfEmpty = msg.getBooleanParam("onlyIfEmpty", false);
        boolean updated = setSessionTitle(sessionId, userId, title, onlyIfEmpty);
        return createMsg().setParam(RESULT, true).setParam("updated", updated);
    }

    /**
     * 设置/取消会话置顶（webui 侧栏）。
     * 契约与改名一致：RESULT=true + updated（会话不存在时 updated=false）。
     */
    private TLMsg doSetSessionPinned(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam("sessionId", "");
        if (sessionId == null || sessionId.isEmpty())
            return createMsg().setParam(RESULT, false).setParam("error", "sessionId 必填");
        String userId = msg.getStringParam("userId", null);
        boolean pinned = msg.getBooleanParam("pinned", true);
        boolean updated = setSessionPinned(sessionId, userId, pinned);
        return createMsg().setParam(RESULT, true).setParam("updated", updated).setParam("pinned", pinned);
    }

    // ======================== 公共逻辑：轮次组装 ========================

    /**
     * 加载所有轮次，按 roundId 去重（同轮多次通知取最后一条），
     * 按 roundSeq 排序，拼接所有 messages 为完整 history。
     */
    @SuppressWarnings("unchecked")
    /** roundId 归一化（H-31）：缺失/null/非字符串统一转 String，不裸强转、不产生 null key */
    private static String roundIdOf(java.util.Map<String, Object> r) {
        Object v = r == null ? null : r.get("roundId");
        return v == null ? "" : String.valueOf(v);
    }

    protected TLMsg assembleSession(String sessionId, String userId) {
        if (sessionId == null || sessionId.isEmpty()) return null;
        java.util.List<java.util.Map<String, Object>> rounds = loadRoundData(sessionId, userId);
        if (rounds == null || rounds.isEmpty()) return null;

        // roundId → 最后一条
        java.util.LinkedHashMap<String, java.util.Map<String, Object>> roundMap = new java.util.LinkedHashMap<>();
        for (java.util.Map<String, Object> r : rounds) {
            if (r == null) continue;
            // H-31：不裸强转 (String)——roundId 缺失/为 null/为 Number 时旧实现 CCE 或落 null key；
            // 统一归一化为字符串（缺失 = 空串）
            roundMap.put(roundIdOf(r), r);
        }
        if (roundMap.isEmpty()) return null;

        // 按 roundSeq 排序
        java.util.List<java.util.Map<String, Object>> sorted = new java.util.ArrayList<>(roundMap.values());
        sorted.sort((a, b) -> {
            // 兼容不同后端：文件版已把 Double→Integer，DB 版 objToInt；未来新增后端
            // 若返回 Long/Double，instanceof Integer 会一律当 0，排序全乱。
            int sa = a.get("roundSeq") instanceof Number ? ((Number) a.get("roundSeq")).intValue() : 0;
            int sb = b.get("roundSeq") instanceof Number ? ((Number) b.get("roundSeq")).intValue() : 0;
            return Integer.compare(sa, sb);
        });
        if (sorted.isEmpty()) return null;
        // 状态轮必须取“排序后的最后”，不能取 loadRoundData 的物理最后一行：
        // DB 后端 ORDER BY round_seq 在历史并列值（round_seq 全 1）时不保证物理顺序，
        // 取物理末行会把最老一轮的 model/temperature/roundId/userMessage 当成恢复状态。
        java.util.Map<String, Object> lastRound = sorted.get(sorted.size() - 1);

        // 拼接 messages；同时记录每个 roundId 贡献的块。
        // resume 落盘需要"原轮已有消息"作为前缀：同 roundId 的写入是 last-wins（文件版追加、
        // DB 版删后插），恢复轮只带新增量重写同一行会把原轮 messages 覆盖掉——断点前历史永久丢失。
        List<TLConversationHistory> history = new ArrayList<>();
        java.util.Map<String, List<TLConversationHistory>> roundBlocks = new java.util.HashMap<>();
        for (java.util.Map<String, Object> r : sorted) {
            String blockRoundId = roundIdOf(r);
            int blockStart = history.size();
            Object msgs = r.get("messages");
            // 恢复时把本轮 userMessage 补回数组头：存量轮次的 messages 数组从 assistant 开始
            // （user 消息只在 round 的 user_message 字段单独存），不补则恢复后：
            // ① 页面看不到自己的问话；② LLM 收到"无提问的答案"，上下文残缺。
            // 守卫：首条已是 user 的不补（防未来 save 侧改为含 user 时重复）。
            boolean firstIsUser = msgs instanceof List && !((List<?>) msgs).isEmpty()
                    && ((List<?>) msgs).get(0) instanceof TLConversationHistory
                    && ((TLConversationHistory) ((List<?>) msgs).get(0)).getRole() == TLConversationHistory.Role.user;
            Object um = r.get("userMessage");
            if (!firstIsUser && um != null && !String.valueOf(um).isEmpty()) {
                // 二次去重：历史末尾已是同一句 user 时不补（防某轮增量本身带 user 时重复——
                // 相邻重复 user 消息会触发 API 400）
                boolean dupAtTail = !history.isEmpty()
                        && history.get(history.size() - 1).getRole() == TLConversationHistory.Role.user
                        && String.valueOf(um).equals(history.get(history.size() - 1).getContent());
                if (!dupAtTail) {
                    history.add(new TLConversationHistory(TLConversationHistory.Role.user, String.valueOf(um)));
                }
            }
            if (msgs instanceof List) {
                for (Object m : (List<?>) msgs) {
                    if (m instanceof TLConversationHistory)
                        history.add((TLConversationHistory) m);
                }
            }
            roundBlocks.put(blockRoundId, new ArrayList<>(history.subList(blockStart, history.size())));
        }

        // 待批轮优先作为"状态载体"：pending_approval 是开态，直到被 resume 收尾——
        // 其后任何新轮次写入（后台任务注入/其他写入）都不得把断点从恢复入口藏起来
        java.util.Map<String, Object> stateRound = lastRound;
        java.util.Map<String, Object> openPending = null;
        for (java.util.Map<String, Object> r : roundMap.values()) {
            if (!SESSION_STATE_PENDING_APPROVAL.equals(String.valueOf(r.get("state")))) continue;
            // 与上面的排序同一兼容口径：后端可能返回 Long/Double，instanceof Integer 会一律当 0，
            // 多个待批轮时判不出"最后"的那个
            int seq = r.get("roundSeq") instanceof Number ? ((Number) r.get("roundSeq")).intValue() : 0;
            int bestSeq = openPending != null && openPending.get("roundSeq") instanceof Number
                    ? ((Number) openPending.get("roundSeq")).intValue() : -1;
            // 并列时取迭代顺序更靠后的一条（loadRoundData 已按 round_seq,id / 文件物理序稳定），
            // 避免历史全 1 时把最老的待批轮当成“最后”。
            if (openPending == null || seq >= bestSeq) openPending = r;
        }
        if (openPending != null) stateRound = openPending;

        // 老会话历史没有落盘结构化文件字段：服务端按工具消息/终答补齐 metadata（新轮次已有则跳过），
        // 前端只消费结构化 files/deletedFiles，不再自己猜文本
        Object roundUid = stateRound.get("userId");
        String enrichUid = roundUid != null && !String.valueOf(roundUid).isEmpty()
                ? String.valueOf(roundUid) : (userId != null ? userId : "");
        TLTurnFileTracker.enrichLegacyHistory(history, enrichUid);

        TLMsg result = new TLMsg();
        result.setParam(RESULT, true);
        result.setParam("sessionId", stateRound.getOrDefault("sessionId", ""));
        result.setParam("state", stateRound.getOrDefault("state", ""));
        result.setParam("agentName", stateRound.getOrDefault("agentName", ""));
        result.setParam("userMessage", stateRound.getOrDefault("userMessage", ""));
        result.setParam("model", stateRound.getOrDefault("model", ""));
        result.setParam("temperature", stateRound.getOrDefault("temperature", 0.7));
        result.setParam("maxTokens", stateRound.getOrDefault("maxTokens", 4096));
        result.setParam("round", stateRound.getOrDefault("roundSeq", 0));
        result.setParam("roundId", stateRound.getOrDefault("roundId", ""));
        result.setParam("userId", stateRound.getOrDefault("userId", ""));
        result.setParam("history", history);
        result.setParam("count", history.size());
        if (stateRound.containsKey("pendingToolCall"))
            result.setParam("pendingToolCall", stateRound.get("pendingToolCall"));
        if (stateRound.containsKey(AI_P_APPROVAL_ID))
            result.setParam(AI_P_APPROVAL_ID, stateRound.get(AI_P_APPROVAL_ID));
        // 恢复入口（TLAgentService resume）把它作为本轮落盘前缀转给 agent，
        // 保证恢复轮按同 roundId 重写时原轮消息不丢
        List<TLConversationHistory> stateBlock = roundBlocks.get(roundIdOf(stateRound));
        if (stateBlock != null) result.setParam("stateRoundMessages", stateBlock);

        return result;
    }
}
