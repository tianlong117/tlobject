package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLMsg;

import java.util.Map;

/**
 * 异步工具事件契约（通用层协议，不感知具体工具）。
 *
 * <p>工具/技能可以在返回结果里带 {@code asyncHandle}（非空字符串）：执行器把它透传到
 * {@code ToolResult.asyncHandle}，ChatTurn 据此登记"轮内未完成的异步任务"——模型打算终答
 * 时本轮不结束，而是等待事件；收到终态事件（{@link #KIND_DONE}/{@link #KIND_FAILED}/
 * {@link #KIND_CANCELLED}）后把事件文本注入历史再继续 LLM 循环；轮次被取消/超时/异常
 * 收尾时通过模块的取消动作（结果里的 {@code asyncCancelAction}，默认 {@code cancelAsync}，
 * 参数 {@code asyncHandle}）通知后台任务取消。</p>
 *
 * <p>事件传输：后台任务把 {@link #ACTION} 消息发到调用方 agent（端点来自工具执行消息
 * systemArgs 里的 {@code reportTo}，即 {@link TLAgentReport#P_REPORT_TO}，经
 * {@link TLAgentReport#resolveEndpoint} 解析为 agent 实例）；agent 收进会话事件队列，
 * ChatTurn 在安全点取走。消息 systemArgs 携带 sessionId/rootSessionId/roundId/userId
 * 以便路由与归属。</p>
 */
public final class TLAgentEvent implements TLAiAgentParamString {

    /** 事件消息 action（发到调用方 agent 的输入接口）。 */
    public static final String ACTION = "agentEvent";

    /** 事件归属的异步 handle（工具返回的 asyncHandle）。 */
    public static final String F_HANDLE = "handle";
    /** 事件类别：progress / done / failed / cancelled。 */
    public static final String F_KIND = "kind";
    /** 事件文本（进展摘要 / 最终结果汇总）。 */
    public static final String F_TEXT = "text";
    /** 是否该 handle 的终态事件（true=后台任务结束，ChatTurn 收到后解除 pending）。 */
    public static final String F_TERMINAL = "terminal";
    /** 结构化附加数据（如 files/deletedFiles/planId/status 等，供编排层消费）。 */
    public static final String F_DATA = "data";

    public static final String KIND_PROGRESS = "progress";
    public static final String KIND_DONE = "done";
    public static final String KIND_FAILED = "failed";
    public static final String KIND_CANCELLED = "cancelled";

    /** 单条事件文本上限（防长正文打爆上下文/事件队列）。 */
    public static final int MAX_TEXT = 16000;

    private TLAgentEvent() { }

    /** 构造一份异步事件消息。 */
    public static TLMsg build(String handle, String kind, String text, boolean terminal,
                              Map<String, Object> data, String sessionId, String rootSessionId,
                              String roundId, String userId) {
        TLMsg m = new TLMsg();
        m.setAction(ACTION);
        m.setParam(F_HANDLE, handle == null ? "" : handle);
        m.setParam(F_KIND, kind == null ? KIND_PROGRESS : kind);
        m.setParam(F_TEXT, clip(text));
        if (terminal) m.setParam(F_TERMINAL, true);
        if (data != null && !data.isEmpty()) m.setParam(F_DATA, data);
        String sid = clean(sessionId);
        if (!sid.isEmpty()) m.setSystemParam(AI_P_SESSIONID, sid);
        String root = clean(rootSessionId);
        if (!root.isEmpty()) m.setSystemParam("rootSessionId", root);
        String rid = clean(roundId);
        if (!rid.isEmpty()) m.setSystemParam(AI_P_ROUNDID, rid);
        String uid = clean(userId);
        if (!uid.isEmpty()) m.setSystemParam("userId", uid);
        return m;
    }

    /** 从消息解析事件；handle 为空视为非法返回 null。 */
    @SuppressWarnings("unchecked")
    public static Event parse(TLMsg msg) {
        if (msg == null) return null;
        String handle = clean(msg.getStringParam(F_HANDLE, ""));
        if (handle.isEmpty()) return null;
        String kind = clean(msg.getStringParam(F_KIND, ""));
        if (kind.isEmpty()) kind = KIND_PROGRESS;
        String text = msg.getStringParam(F_TEXT, "");
        if (text == null) text = "";
        boolean terminal = msg.parseBoolean(F_TERMINAL, false) || isTerminalKind(kind);
        Map<String, Object> data = null;
        Object raw = msg.getParam(F_DATA);
        if (raw instanceof Map) data = (Map<String, Object>) raw;
        return new Event(handle, kind, text, terminal, data);
    }

    public static boolean isTerminalKind(String kind) {
        return KIND_DONE.equals(kind) || KIND_FAILED.equals(kind) || KIND_CANCELLED.equals(kind);
    }

    public static String clip(String text) {
        if (text == null) return "";
        String s = text.trim();
        if (s.length() <= MAX_TEXT) return s;
        int cut = MAX_TEXT - 1;
        // N-07：按字符截断时避免切断 UTF-16 代理对（孤立高代理项写入 checkpoint/UTF-8 会损坏）
        if (cut > 0 && Character.isHighSurrogate(s.charAt(cut - 1))) cut--;
        return s.substring(0, cut) + "…";
    }

    private static String clean(Object v) {
        if (v == null) return "";
        String s = String.valueOf(v).trim();
        if ("null".equals(s)) return "";
        return s;
    }

    /** 解析后的事件快照（不可变；由 TLAiAgent 事件队列保存、ChatTurn 消费）。 */
    public static final class Event {
        public final String handle;
        public final String kind;
        public final String text;
        public final boolean terminal;
        public final Map<String, Object> data;

        public Event(String handle, String kind, String text, boolean terminal,
                     Map<String, Object> data) {
            this.handle = handle == null ? "" : handle;
            this.kind = kind == null ? KIND_PROGRESS : kind;
            this.text = text == null ? "" : text;
            this.terminal = terminal;
            this.data = data;
        }
    }
}
