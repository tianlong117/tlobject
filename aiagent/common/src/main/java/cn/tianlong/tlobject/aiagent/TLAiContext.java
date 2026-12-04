package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * AI上下文管理模块。管理每个session的对话历史记录。
 * 支持多会话并发访问，自动裁剪超长历史。
 *
 * 创建日期：2026/7/4
 * 作者:tianlong
 */
public class TLAiContext extends TLBaseModule implements TLAiAgentParamString {

    /** sessionId -> 消息历史列表 */
    protected Map<String, List<TLConversationHistory>> sessions;

    /** 最大保留轮次 */
    protected int maxHistoryTurns = 50;

    /** 最大保留消息数（-1 = 全量保留不 trim；兼容旧配置 maxHistoryTurns） */
    protected int maxContextMessages = -1;

    /** tool 结果入史最大字符数（源头截断：browser 抓整页/大文件读取等巨量输出不落历史，
     *  否则累积数 MB → 超模型上下文 400 且恢复/每轮发送都背巨块。0 = 不限制） */
    protected int toolResultCharLimit = 20000;

    /** 判定为 base64 图片载荷的最小连续长度（截屏 PNG base64 动辄十万+字符） */
    private static final int MIN_B64_CHARS = 5000;
    /** 双引号包裹的 base64 串（JSON 工具结果形如 "screenshot_base64":"..."，可带 data:image 前缀） */
    private static final java.util.regex.Pattern QUOTED_B64 = java.util.regex.Pattern.compile(
            "\"(?:data:[A-Za-z0-9.+/]+;base64,)?[A-Za-z0-9+/=]{" + MIN_B64_CHARS + ",}\"");

    /** sessionId -> 消息序号计数器（线性递增 id，摘要 coverSeq 对齐边界） */
    protected Map<String, Long> seqCounter;

    /** 默认系统消息 */
    protected String defaultSystemMessage;

    public TLAiContext() {
        super();
    }

    public TLAiContext(String name) {
        super(name);
    }

    public TLAiContext(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }

    @Override
    protected void setModuleParams() {
        if (params != null) {
            if (params.get("maxHistoryTurns") != null) {
                try {
                    maxHistoryTurns = Integer.parseInt(params.get("maxHistoryTurns"));
                } catch (NumberFormatException ignored) {}
            }
            // maxContextMessages 优先（-1=全量保留）；未配置时兼容旧参数 maxHistoryTurns
            if (params.get("maxContextMessages") != null) {
                try {
                    maxContextMessages = Integer.parseInt(params.get("maxContextMessages"));
                } catch (NumberFormatException ignored) {}
            } else if (params.get("maxHistoryTurns") != null) {
                maxContextMessages = maxHistoryTurns;
            }
            if (params.get("toolResultCharLimit") != null) {
                try {
                    toolResultCharLimit = Integer.parseInt(params.get("toolResultCharLimit"));
                } catch (NumberFormatException ignored) {}
            }
            defaultSystemMessage = params.get("defaultSystemMessage");
        }
    }

    @Override
    protected TLBaseModule init() {
        sessions = new ConcurrentHashMap<>();
        seqCounter = new ConcurrentHashMap<>();
        return this;
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = null;
        switch (msg.getAction()) {
            case CONTEXT_ADDMESSAGE:
                returnMsg = addMessage(fromWho, msg);
                break;
            case CONTEXT_GETMESSAGES:
                returnMsg = getMessages(fromWho, msg);
                break;
            case CONTEXT_CLEAR:
                returnMsg = clear(fromWho, msg);
                break;
            case CONTEXT_REPLACE:
                returnMsg = replace(fromWho, msg);
                break;
            case CONTEXT_GETTURNCOUNT:
                returnMsg = getTurnCount(fromWho, msg);
                break;
            case CONTEXT_GETVIEW:
                returnMsg = getView(fromWho, msg);
                break;
            case CONTEXT_GETMAXSEQ:
                returnMsg = getMaxSeq(fromWho, msg);
                break;
            case CONTEXT_SETSYSTEM:
                returnMsg = setSystem(fromWho, msg);
                break;
            default:
                returnMsg = null;
        }
        return returnMsg;
    }

    /**
     * 向session追加一条消息
     */
    @SuppressWarnings("unchecked")
    protected TLMsg addMessage(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        int turnCount;
        // 会话列表锁：读侧（getMessages/getView）在拷贝/遍历，写侧在 add/trim。
        // ArrayList 结构变更会让并发读抛 CME——读路径（后台任务快照、evals 查询）不持 chatThreads 锁。
        // 循环重取：replace 可能在"取到列表"与"拿到锁"之间把 sessions 换成新列表，
        // 对旧列表 add 的写入会永久丢失。拿到锁后校验 sessions 仍是同一对象，否则重试。
        while (true) {
            List<TLConversationHistory> history = getOrCreateSession(sessionId);
            synchronized (history) {
                if (sessions.get(sessionId) != history) continue;   // 已被 replace 换代
                // 支持直接传入TLConversationHistory对象
                TLConversationHistory entry = (TLConversationHistory) msg.getParam("entry", TLConversationHistory.class);
                if (entry != null) {
                    // 与 replace 同款：copy 后再截断/设 seq，不能原地改写调用方对象
                    //（调用方可能复用同一 entry 做日志/UI/再次发送）
                    TLConversationHistory h = entry.copy();
                    capToolResult(h);
                    h.setSeq(nextSeq(sessionId));
                    history.add(h);
                } else {
                    // 从args中构造
                    String roleStr = msg.getStringParam("role", "user");
                    TLConversationHistory.Role role;
                    try {
                        role = TLConversationHistory.Role.valueOf(roleStr);
                    } catch (IllegalArgumentException e) {
                        role = TLConversationHistory.Role.user;
                    }
                    String content = msg.getStringParam("content", "");
                    TLConversationHistory h = new TLConversationHistory(role, content);
                    capToolResult(h);
                    if (msg.containsParam("toolCalls")) {
                        h.setToolCalls((List<TLToolCall>) msg.getListParam("toolCalls", null));
                    }
                    if (msg.containsParam("toolCallId")) {
                        h.setToolCallId(msg.getStringParam("toolCallId", null));
                        h.setName(msg.getStringParam("name", null));
                    }
                    h.setSeq(nextSeq(sessionId));
                    history.add(h);
                }

                // 裁剪超长历史
                trimHistory(history);
                turnCount = history.size();
                break;
            }
        }
        return createMsg().setParam(RESULT, true).setParam("turnCount", turnCount);
    }

    /**
     * 获取session的完整消息历史
     */
    protected TLMsg getMessages(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        List<TLConversationHistory> history = getOrCreateSession(sessionId);
        // 读语义：返回深拷贝，调用方不应改写 context 内部对象。
        // 历史 bug：prepareChat 的 {{date}}/{{sessionId}} 模板替换在浅拷贝列表的元素上
        // setContent，改的是 context 持有的同一对象，随后 REPLACE 回存造成历史污染。
        // content 是 String（不可变），copy() 足够隔离模板替换；集合字段不在此处修改。
        // 锁：与 addMessage/replace 的写侧互斥，避免拷贝途中列表被 trim 抛 CME。
        List<TLConversationHistory> copy;
        synchronized (history) {
            copy = new ArrayList<>(history.size());
            for (TLConversationHistory h : history) copy.add(h.copy());
        }
        return createMsg().setParam(AI_P_MESSAGEHISTORY, copy);
    }

    /**
     * 清除session历史
     */
    protected TLMsg clear(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        sessions.remove(sessionId);
        putLog("Context cleared for session: " + sessionId, LogLevel.DEBUG);
        return createMsg().setParam(RESULT, true);
    }

    /**
     * 批量替换session历史（替代先CLEAR再逐条ADD的O(n²)模式）。
     * 保留消息自带 seq（恢复 REPLACE 时），计数器取 max(seq) 续号。
     */
    @SuppressWarnings("unchecked")
    protected TLMsg replace(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        List<TLConversationHistory> newHistory = (List<TLConversationHistory>)
                msg.getListParam(AI_P_MESSAGEHISTORY, null);
        if (newHistory != null) {
            // 逐个 copy 再 capToolResult：只复制列表容器的话，capToolResult 会原地改写
            // 调用方传入的 entry（内容截断/剥 base64），replace 之后调用方仍读到被改过的版本。
            List<TLConversationHistory> copy = new ArrayList<>(newHistory.size());
            for (TLConversationHistory h : newHistory) {
                TLConversationHistory c = h.copy();
                if (toolResultCharLimit > 0) capToolResult(c);
                copy.add(c);
            }
            // put 与 trim 必须与 addMessage 用同一把锁（旧列表对象）：addMessage 在锁内
            // 会校验 sessions 是否仍是自己手里的列表，换代后重试，避免写到已废弃的旧列表。
            List<TLConversationHistory> old = getOrCreateSession(sessionId);
            synchronized (old) {
                sessions.put(sessionId, copy);
                trimHistory(copy);
                // 更新 seq 计数器为 max(seq)，之后的递增从恢复点继续
                long maxSeq = 0;
                for (TLConversationHistory h : copy) {
                    if (h.getSeq() > maxSeq) maxSeq = h.getSeq();
                }
                seqCounter.put(sessionId, maxSeq);
            }
        } else {
            List<TLConversationHistory> old = getOrCreateSession(sessionId);
            synchronized (old) {
                sessions.remove(sessionId);
                seqCounter.remove(sessionId);
            }
        }
        return createMsg().setParam(RESULT, true);
    }

    /**
     * 获取session对话轮次
     */
    protected TLMsg getTurnCount(Object fromWho, TLMsg msg) {
        // msgTool 链路：executeMsgTool 已将 sessionId 复制进 systemArgs（msgTable 路由时 systemArgs 会传播）
        String sessionId = String.valueOf(msg.getSystemParam(AI_P_SESSIONID, "default"));
        List<TLConversationHistory> history = sessions.get(sessionId);
        int count = 0;
        if (history != null) {
            synchronized (history) { count = history.size(); }
        }
        return createMsg().setParam("turnCount", count);
    }

    /**
     * 获取视图：seq > fromSeq 的最新 limit 条消息（摘要 coverSeq 衔接）。
     * 边界修正：视图开头若为 tool 消息（其 assistant(tool_calls) 被 fromSeq 截掉），
     * 向前在完整历史中补入其 assistant，保证 OpenAI 消息顺序约束。
     */
    protected TLMsg getView(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        long fromSeq = msg.getLongParam("fromSeq", 0L);   // seq 是 long，用 int 读会截断
        int limit = msg.getIntParam("limit", 40);
        if (limit <= 0) limit = 40;
        List<TLConversationHistory> history = getOrCreateSession(sessionId);

        List<TLConversationHistory> result;
        synchronized (history) {
            List<TLConversationHistory> filtered = new ArrayList<>();
            for (TLConversationHistory h : history) {
                if (h.getSeq() > fromSeq) filtered.add(h);
            }
            int startIdx = Math.max(0, filtered.size() - limit);
            // 孤儿 tool 修正（单次补簇）：视图开头是 tool（其 assistant 被 fromSeq 截掉）时，
            // 向前在完整历史中借回 [assistant..簇起点) 段插到该 tool 前；同簇只需补一次。
            // ⚠ 勿改回循环补：addAll(0,prefix)+startIdx 同幅前进会让 startIdx 停在同一个 tool 上
            // 无限插入同一前缀 → 死循环。
            if (startIdx < filtered.size()
                    && filtered.get(startIdx).getRole() == TLConversationHistory.Role.tool) {
                TLConversationHistory first = filtered.get(startIdx);
                int idxInFull = history.indexOf(first);
                if (idxInFull > 0) {
                    for (int i = idxInFull - 1; i >= 0; i--) {
                        TLConversationHistory h = history.get(i);
                        if (h.isAssistantWithToolCalls()) {
                            List<TLConversationHistory> prefix =
                                    new ArrayList<>(history.subList(i, idxInFull));
                            filtered.addAll(startIdx, prefix);
                            // ⚠ 不推进 startIdx：补回的前缀必须留在视图内——推进会把刚借回的
                            //   assistant 又切出视图，孤儿 tool 被下游净化删掉，等于白补。
                            //   （与 TLAiAgent.buildSendList 同一不变量）
                            break;
                        }
                    }
                }
            }
            // 对外返回副本：调用方 setContent/setReasoning 不应回写会话内部对象。
            //（copy() 对 toolCalls/images 等集合仍是浅拷贝，但 content 等标量已隔离，
            // 与 getMessages 的返回语义保持一致）
            List<TLConversationHistory> sub = filtered.subList(Math.max(0, startIdx), filtered.size());
            result = new ArrayList<>(sub.size());
            for (TLConversationHistory h : sub) result.add(h.copy());
        }
        return createMsg().setParam(AI_P_MESSAGEHISTORY, result);
    }

    /** 获取会话当前最大 seq（记忆摘要 coverSeq 用） */
    protected TLMsg getMaxSeq(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        Long maxSeq = seqCounter.get(sessionId);
        return createMsg().setParam("maxSeq", maxSeq != null ? maxSeq : 0L);
    }

    /**
     * 设置session的system消息
     */
    protected TLMsg setSystem(Object fromWho, TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        String systemMsg = msg.getStringParam(AI_P_SYSTEMMESSAGE, null);
        if (systemMsg != null) {
            List<TLConversationHistory> history = getOrCreateSession(sessionId);
            // 与读侧共用列表锁（removeIf + add 是两次结构变更，中间态不应被读到）
            synchronized (history) {
                // 移除旧的system消息
                history.removeIf(h -> h.getRole() == TLConversationHistory.Role.system);
                // 在开头插入新的system消息
                history.add(0, new TLConversationHistory(TLConversationHistory.Role.system, systemMsg));
            }
        }
        return createMsg().setParam(RESULT, true);
    }

    // ======================== 内部辅助方法 ========================

    protected List<TLConversationHistory> getOrCreateSession(String sessionId) {
        return sessions.computeIfAbsent(sessionId, k -> {
            List<TLConversationHistory> history = new ArrayList<>();
            // 添加默认system消息
            if (defaultSystemMessage != null && !defaultSystemMessage.isEmpty()) {
                history.add(new TLConversationHistory(
                        TLConversationHistory.Role.system, defaultSystemMessage));
            }
            return history;
        });
    }

    /** 会话内线性递增 seq（第一条消息 = 1；默认 system 消息保持 seq=0） */
    protected long nextSeq(String sessionId) {
        return seqCounter.merge(sessionId, 1L, Long::sum);
    }

    /** tool 结果源头限长（toolResultCharLimit，0=不限制）。仅作用于 tool 角色消息，
     *  截断前先剥离截图 base64 载荷；截断后追加标记说明。history 一旦写入即定长，
     *  后续恢复/每轮发送/摘要都基于定长内容。 */
    protected void capToolResult(TLConversationHistory h) {
        if (h == null) return;
        if (h.getRole() != TLConversationHistory.Role.tool) return;
        stripImagePayload(h);
        if (toolResultCharLimit <= 0) return;
        String c = h.getContent();
        if (c == null || c.length() <= toolResultCharLimit) return;
        h.setContent(c.substring(0, toolResultCharLimit)
                + "\n…[tool 结果过长，已截断保留前 " + toolResultCharLimit + " 字符，如需完整内容请缩小操作范围]");
    }

    /**
     * 截图 base64 载荷降级为占位符（同包 TLAiAgent 发送视图共用）。
     * 原理：base64 文本 LLM 读不懂（非视觉输入），却以 tool 消息随每轮请求重发，
     * 一屏截屏十几万字符 ≈ 十几万 token——1.2M 上下文爆炸即 browser/desktop 截图类巨块累积所致。
     * webui 实时渲染走 toolEvent 直接送达完整 base64，不经历史，展示不受影响；
     * 历史与后续发送仅存占位提示。始终生效（不随 toolResultCharLimit 开关）。
     * @return 是否发生了替换
     */
    static boolean stripImagePayload(TLConversationHistory h) {
        if (h == null || h.getRole() != TLConversationHistory.Role.tool) return false;
        String c = h.getContent();
        if (c == null || c.isEmpty()) return false;
        boolean changed = false;
        StringBuilder sb = null;
        java.util.regex.Matcher m = QUOTED_B64.matcher(c);
        while (m.find()) {
            if (sb == null) sb = new StringBuilder(c.length());
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(
                    "\"[截图/图片 base64 已省略，原 " + (m.group().length() - 2) + " 字符；如需查看请要求重新截图]\""));
            changed = true;
        }
        if (changed) {
            h.setContent(m.appendTail(sb).toString());
            return true;
        }
        // 整条消息即一段裸 base64（无引号包裹）。旧启发式只看字母数字占比>95%，
        // 长哈希/长 token/连续数字会被整条替换成占位符；改为严格 base64 形态：
        // 长度 4 的倍数、字符集 [A-Za-z0-9+/]、结尾至多两个 =；纯字母数字文本还须含 +/=
        // 或带 data:image 前缀，避免误伤。
        String trimmed = c.trim();
        if (trimmed.length() <= MIN_B64_CHARS) return false;
        boolean dataImage = trimmed.startsWith("data:image");
        String compact = trimmed.replaceAll("\\s", "");
        String payload = compact;
        if (dataImage) {
            int comma = compact.indexOf(',');
            if (comma < 0) return false;
            payload = compact.substring(comma + 1);
        }
        boolean looksBase64 = payload.length() % 4 == 0
                && payload.matches("[A-Za-z0-9+/]+={0,2}")
                && (dataImage || payload.indexOf('+') >= 0
                        || payload.indexOf('/') >= 0 || payload.indexOf('=') >= 0);
        if (looksBase64) {
            h.setContent("[截图/图片 base64 已省略，原 " + trimmed.length()
                    + " 字符；如需查看请要求重新截图]");
            return true;
        }
        return false;
    }

    /**
     * 裁剪超长历史。保留system消息 + 最近N条。
     * maxContextMessages = -1 时全量保留（摘要 coverSeq 衔接，不丢信息）。
     * 保证不破坏 OpenAI API 消息顺序约束：tool 消息必须紧跟其 assistant(tool_calls)。
     */
    protected void trimHistory(List<TLConversationHistory> history) {
        // 写侧统一走列表锁；addMessage/replace 调用时已持锁（可重入）
        synchronized (history) {
            trimHistoryLocked(history);
        }
    }

    private void trimHistoryLocked(List<TLConversationHistory> history) {
        if (maxContextMessages < 0) return;   // 全量保留模式
        if (history.size() <= maxContextMessages) return;

        // 收集system消息
        List<TLConversationHistory> systemMsgs = new ArrayList<>();
        for (TLConversationHistory h : history) {
            if (h.getRole() == TLConversationHistory.Role.system) {
                systemMsgs.add(h);
            }
        }

        int nonSystemCount = history.size() - systemMsgs.size();
        if (nonSystemCount <= maxContextMessages) return;

        int removeCount = nonSystemCount - maxContextMessages;
        int removed = 0;
        // 记录被删除的 assistant(tool_calls) 的 tool_call_id，后续 tool 消息一并清理
        java.util.Set<String> removedToolCallIds = new java.util.HashSet<>();

        java.util.Iterator<TLConversationHistory> it = history.iterator();
        while (it.hasNext() && removed < removeCount) {
            TLConversationHistory h = it.next();
            if (h.getRole() == TLConversationHistory.Role.system) continue;

            it.remove();
            removed++;

            // 记录被删 assistant 的 tool_call_id
            if (h.getToolCalls() != null) {
                for (TLToolCall tc : h.getToolCalls()) {
                    if (tc.getId() != null) removedToolCallIds.add(tc.getId());
                }
            }
            // 被删的恰好是 tool 消息，从待清理集合移除（已一并删除）
            if (h.getToolCallId() != null) {
                removedToolCallIds.remove(h.getToolCallId());
            }
        }

        // 清理孤立的 tool 消息：assistant(tool_calls) 已删除但这些 tool 还在
        while (!removedToolCallIds.isEmpty() && it.hasNext()) {
            TLConversationHistory h = it.next();
            if (h.getRole() == TLConversationHistory.Role.tool
                    && h.getToolCallId() != null
                    && removedToolCallIds.contains(h.getToolCallId())) {
                it.remove();
                removedToolCallIds.remove(h.getToolCallId());
            } else {
                break; // 遇到非孤立的 tool 消息，停止
            }
        }
    }
}
