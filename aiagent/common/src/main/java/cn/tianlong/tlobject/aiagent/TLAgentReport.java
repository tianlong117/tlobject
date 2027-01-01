package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLMsg;

import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Agent 过程汇报（工作汇报）消息契约：任意深度的 agent 在阻塞执行期间把"正在做什么/发现了什么"
 * 沿调用链逐级上报到会话 agent，最终由会话 agent 推到界面（narration 帧）与会话工作态。
 *
 * <p>链路：{@code 子 agent --putMsg(上级 agent 实例, 汇报消息)--> … --> 会话 agent --> 界面}。
 * 复用各 agent 的输入接口（{@link TLAiAgent#checkMsgAction} 的 {@code agentReport} 动作），
 * 汇报只是旁路推送：不改工具/agent 的返回值与阻塞语义；任何异常都不影响业务链路。</p>
 *
 * <p>父链接（报给谁）在调用子 agent 时由调用方注入 systemArgs：
 * {@link #P_REPORT_TO}（调用方本轮登记的汇报端点 id，子 agent 直接 putMsg 到该实例；
 * 端点 id 用 {@link #registerEndpoint} 注册为弱引用，支持私有实例/嵌套节点）、
 * {@link #P_REPORT_PATH}（调用方 agent 完整路径）、{@link #P_REPORT_DEPTH}（调用方深度）。
 * 子 agent 计算自己的路径/深度后在每一份汇报里带上，沿链透传。</p>
 */
public final class TLAgentReport implements TLAiAgentParamString {

    /** 汇报消息 action（发到上级 agent 的输入接口）。 */
    public static final String ACTION = "agentReport";

    /** 子 agent 收到的 systemArgs：父级汇报端点 id（空/缺省=根，无上级）。 */
    public static final String P_REPORT_TO = "reportTo";
    /** 子 agent 收到的 systemArgs：调用方 agent 的完整路径（如 dialogAgent/aiagent_master）。 */
    public static final String P_REPORT_PATH = "reportPath";
    /** 子 agent 收到的 systemArgs：调用方 agent 的深度（根=0）。 */
    public static final String P_REPORT_DEPTH = "reportDepth";

    /** 汇报类别：模型过程说明（工具轮正文/合成"正在…"）。 */
    public static final String KIND_NARRATION = "narration";
    /** 汇报类别：工具活动（开始/完成/失败）。 */
    public static final String KIND_TOOL = "tool";
    /** 汇报类别：计划说明（dynamic_agent 拆解完成后的任务清单概述）。 */
    public static final String KIND_PLAN = "plan";
    /** 汇报类别：一般提示。 */
    public static final String KIND_NOTE = "note";

    public static final String F_KIND = "kind";
    public static final String F_TEXT = "text";
    /** 发出汇报的 agent 名。 */
    public static final String F_AGENT = "agent";
    /** 发出汇报的 agent 完整路径（父路径/自身名）。 */
    public static final String F_AGENT_PATH = "agentPath";
    /** 发出汇报的 agent 深度（根 agent=0，直接子 agent=1…）。 */
    public static final String F_DEPTH = "depth";
    /** 显式要求上聊天流（不按深度策略过滤）。 */
    public static final String F_SPEAK = "speak";
    /** 转发跳数（防环）。 */
    public static final String F_HOP = "hop";

    /** 单条汇报文本上限（防长正文打爆 UI/工作态）。 */
    public static final int MAX_TEXT = 4000;
    public static final int MAX_HOP = 16;

    private TLAgentReport() { }

    // ======================== 端点注册表（弱引用，按轮次注册/清理） ========================

    private static final Map<String, WeakReference<IObject>> ENDPOINTS = new ConcurrentHashMap<>();

    /** 登记一个汇报端点（agent 实例）。一轮开始时登记、cleanup 时注销；弱引用防泄漏。 */
    public static void registerEndpoint(String id, IObject agent) {
        if (id == null || id.isEmpty() || agent == null) return;
        ENDPOINTS.put(id, new WeakReference<>(agent));
    }

    /** 按端点 id 取回 agent 实例；已回收/不存在返回 null。 */
    public static IObject resolveEndpoint(String id) {
        if (id == null || id.isEmpty()) return null;
        WeakReference<IObject> ref = ENDPOINTS.get(id);
        if (ref == null) return null;
        IObject agent = ref.get();
        if (agent == null) ENDPOINTS.remove(id, ref);
        return agent;
    }

    public static void unregisterEndpoint(String id) {
        if (id != null && !id.isEmpty()) ENDPOINTS.remove(id);
    }

    // ======================== 路由计算 ========================

    /** 一轮的汇报路由：报给谁（端点 id，空=会话根）、自己的完整路径、自己的深度。 */
    public static final class Route {
        public final String reportTo;
        public final String agentPath;
        public final int depth;
        /** 本轮自己登记的端点 id（cleanup 时按它做匹配删除，避免旧轮误删新一轮路由）。 */
        public final String endpoint;

        public Route(String reportTo, String agentPath, int depth) {
            this(reportTo, agentPath, depth, "");
        }

        public Route(String reportTo, String agentPath, int depth, String endpoint) {
            this.reportTo = reportTo == null ? "" : reportTo;
            this.agentPath = agentPath == null ? "" : agentPath;
            this.depth = depth;
            this.endpoint = endpoint == null ? "" : endpoint;
        }

        public boolean isRoot() {
            return reportTo.isEmpty();
        }
    }

    /**
     * 按本轮入口消息的 systemArgs 计算本 agent 的汇报路由：
     * 有 {@code reportTo}（父端点）→ 非根，路径 = 父路径/自身名、深度 = 父深度+1；
     * 否则根（会话 agent），路径 = 自身名、深度 = 0。
     */
    public static Route routeFor(String agentName, TLMsg msg) {
        String name = agentName == null ? "" : agentName;
        String pTo = msg == null ? "" : clean(msg.getSystemParam(P_REPORT_TO, null));
        if (pTo.isEmpty() || name.isEmpty()) {
            return new Route("", name, 0);
        }
        String pPath = msg == null ? "" : clean(msg.getSystemParam(P_REPORT_PATH, null));
        String caller = msg == null ? "" : clean(msg.getSystemParam(AI_P_AGENTNAME, null));
        String parentPath = !pPath.isEmpty() ? pPath : caller;
        String path = parentPath.isEmpty() ? name : parentPath + "/" + name;
        int pDepth = parseInt(msg == null ? null : msg.getSystemParam(P_REPORT_DEPTH, null), 0);
        return new Route(pTo, path, Math.max(0, pDepth) + 1);
    }

    private static String clean(Object v) {
        if (v == null) return "";
        String s = String.valueOf(v).trim();
        if ("null".equals(s)) return "";
        return s;
    }

    private static int parseInt(Object v, int def) {
        if (v == null) return def;
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    // ======================== 消息构造 ========================

    /** 构造一份汇报消息（args 放内容与归属，systemArgs 放会话路由：userId/rootSessionId/roundId/sessionId）。 */
    public static TLMsg build(String kind, String text, String agent, String agentPath, int depth,
                              boolean speak, String sessionId, String rootSessionId,
                              String roundId, String userId) {
        TLMsg m = new TLMsg();
        m.setAction(ACTION);
        m.setParam(F_KIND, kind == null ? "" : kind);
        m.setParam(F_TEXT, clip(text));
        m.setParam(F_AGENT, agent == null ? "" : agent);
        m.setParam(F_AGENT_PATH, agentPath == null ? "" : agentPath);
        m.setParam(F_DEPTH, Math.max(0, depth));
        if (speak) m.setParam(F_SPEAK, true);
        m.setParam(F_HOP, 0);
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

    /** 中继转发用副本：保留 args/systemArgs，hop+1（去掉发送标记，由发送方重新设置）。 */
    public static TLMsg relayCopy(TLMsg in) {
        TLMsg out = new TLMsg();
        out.setAction(ACTION);
        if (in != null) {
            out.addArgs(in.getArgs());
            out.addSystemArgs(in.getSystemArgs());
            out.removeSystemParam(IGNOREMODULEISNULL);
            out.setParam(F_HOP, in.getIntParam(F_HOP, 0) + 1);
        }
        return out;
    }

    /** 该汇报是否该上聊天流（narration 按深度阈值；plan 默认显示；显式 speak 强制显示）。 */
    public static boolean isSpeakable(TLMsg msg, int maxNarrationDepth) {
        if (msg == null) return false;
        if (msg.parseBoolean(F_SPEAK, false)) return true;
        String kind = msg.getStringParam(F_KIND, "");
        if (KIND_PLAN.equals(kind)) return true;
        if (KIND_NARRATION.equals(kind)) {
            return msg.getIntParam(F_DEPTH, 0) <= maxNarrationDepth;
        }
        return false;
    }

    public static String clip(String text) {
        if (text == null) return "";
        String s = text.trim();
        if (s.length() <= MAX_TEXT) return s;
        return s.substring(0, MAX_TEXT - 1) + "…";
    }
}
