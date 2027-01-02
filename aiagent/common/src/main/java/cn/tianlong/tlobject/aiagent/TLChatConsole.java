package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.jline.utils.NonBlockingReader;

/**
 * AI 通用命令行交互模块。通过消息触发，可被任何应用引用。
 *
 * 线程模型（事件循环）:
 *   - 主线程：独占终端。只从 eventQueue poll 事件，串行处理输入/结果/流式块并打印。
 *   - 读取线程(daemon)：JLine raw mode 逐字符读 stdin；ESC → STOP 事件；Enter → INPUT 事件。
 *   - 后台执行：chat 经 putMsgNoWait 异步跑，完成后经任务结果回调(onChatDone)入队 RESULT；
 *     流式 chunk 直接发回本模块(onStreamChunk)入队 CHUNK/STREAM_END。
 *   这样 agent 运行时主线程仍空闲，可随时响应 /stop 或 ESC 中断。
 *
 * 命令处理已委托给 TLAgentService：Console 负责文本→消息的解析和输出渲染，
 * TLAgentService 负责所有命令的实际执行。
 *
 * 配置参数 (XML params):
 *   serviceModule — Agent 公共服务模块名，默认 "agentService"
 *   sessionId     — 默认会话 ID
 *   streamMode    — 默认流式模式，默认 "false"
 *   prompt        — 输入提示符，默认 "你 > "
 *
 * @author tianlong
 * @date 2026/7/12
 */
public class TLChatConsole extends TLBaseModule implements TLAiAgentParamString {

    private String serviceModule = "agentService";
    private String userId = "console_user";
    /** 用户模块名；配置后启动时校验 -u 用户存在且启用（空=不校验） */
    private String userModule = "";
    /** 会被 /continue、切换会话写；msgBus 回调线程读（进度过滤）——必须可见 */
    private volatile String sessionId;
    /** 待恢复的 mid-loop 检查点（启动时检测到未完成会话，由 /resume 触发恢复） */
    private String pendingCheckpointSessionId = null;
    private String pendingCheckpointUserMessage = null;
    /** 断点状态（checkpoint / pending_approval / 空）：/discard 据此选择撤销审批还是直接丢弃 */
    private String pendingCheckpointState = "";
    /** 待发附件绝对路径（/img 累积，随下一条消息发出后自动清空） */
    private final List<String> pendingAttachments = new ArrayList<>();
    private boolean streamMode = false;
    /** 是否订阅并显示工具实时进度（false = 不注册总线订阅） */
    private boolean subscribeToolProgress = true;
    /** 是否订阅并显示工作流节点进度（false = 不注册总线订阅） */
    private boolean subscribeWorkflowProgress = true;
    // 不要直接打印 prompt——统一走 promptText()（含 [自动] 标记）
    private String prompt = "你 > ";
    /** 进程/控制台事件循环生命周期：/shutdown、控制台模式 EOF、外部 stopChat 才置 false */
    private volatile boolean running = false;
    /** 是否处于已登录的对话控制台（/quit 只置 false，进程与 Web/Agent/定时任务继续运行）。
     *  volatile：msgBus 发布线程在 ack 时读它（未登录不得 ack，否则审批方以为有人显示而一直等） */
    private volatile boolean chatActive = true;
    /** /shutdown 已开始：EOF/其他退出路径只静默收尾，不得再打印“Web 继续运行”或抢在 shutdown 前退出 */
    private volatile boolean shuttingDown = false;
    /** 推理展示：是否折叠推理内容（默认折叠，展开后可查看完整思考链） */
    private boolean reasoningCollapsed = true;
    /** 推理模式：off | prompt | native | auto（null=使用 agent 默认值） */
    private String reasoningMode = null;

    /** 命令缓存：从 agentService 获取，用于 Tab 补全和帮助提示。key="/xxx", value=描述 */
    private LinkedHashMap<String, String> commandCache = new LinkedHashMap<>();

    /** 输入历史：上下箭头翻阅，最多保留 200 条 */
    private final java.util.LinkedList<String> inputHistory = new java.util.LinkedList<>();
    /** 当前历史翻阅位置：-1 = 输新内容；0..size-1 = 历史条目 */
    private int historyIndex = -1;
    /** 翻阅前正在编辑的内容（用于"返回"时恢复） */
    private String historyDraft = "";
    private static final int MAX_HISTORY = 200;

    // ======================== 事件循环状态（仅主线程访问） ========================
    private enum EventType { INPUT, RESULT, CHUNK, STREAM_END, STOP, APPROVAL, TODO, TOOL_PROGRESS, WORKFLOW_PROGRESS, INT, EOF }

    private static final class ConsoleEvent {
        final EventType type;
        final String text;   // INPUT: 输入行; CHUNK: 文本块; STREAM_END: 错误信息(可空); STOP: null
        final TLMsg msg;     // RESULT: chat 返回消息
        ConsoleEvent(EventType type, String text, TLMsg msg) {
            this.type = type; this.text = text; this.msg = msg;
        }
    }

    private final BlockingQueue<ConsoleEvent> eventQueue = new LinkedBlockingQueue<>();
    // busy 会被 reader 线程读（Ctrl-C/Ctrl-D 分支）、主线程写 —— 同文件的 running/thinking 都是
    // volatile，这里原来漏了；不加的话 reader 可能读到陈旧的 false 而漏发停止信号
    private volatile boolean busy = false;
    private boolean drainInput = false;
    /** Ctrl+C 信号处理（主线程）置位：读线程在下一次读到时先清空编辑中的行（line 缓冲归读线程独占） */
    private volatile boolean clearLineRequested = false;
    private long currentStart = 0L;
    private Thread readerThread;
    private ThreadTask currentTask;
    private boolean paused = false;

    /** 思考动画（非流式聊天等待期间显示，busy 结束/中断时停止） */
    private volatile boolean thinking = false;
    private Thread thinkingThread;

    /** JLine 终端引用（异步输出后强制 flush，修复 raw 模式下"结果按回车才出来"的显示延迟） */
    private Terminal terminal;
    private long lastEscTime = 0;
    private static final long DOUBLE_ESC_WINDOW = 500;
    /** readEscapeAction 返回值：Delete 键 */
    private static final int KEY_DELETE = 1000;

    public TLChatConsole() { super(); }
    public TLChatConsole(String name) { super(name); }
    public TLChatConsole(String name, TLObjectFactory modulefactory) { super(name, modulefactory); }

    @Override
    protected TLBaseModule init() { return this; }

    /** /img 导入：把本机文件拷入 workspace/{uid}/uploads，返回目标文件；源不存在或复制失败返回 null */
    static java.io.File importAttachment(String userId, String srcPath) {
        try {
            java.io.File src = new java.io.File(srcPath);
            if (!src.isFile()) return null;
            java.io.File dir = TLUserWorkspace.uploadsDir(userId).toFile();
            if (!dir.exists() && !dir.mkdirs()) return null;
            java.io.File dst = new java.io.File(dir,
                    System.currentTimeMillis() + "_" + src.getName());
            java.nio.file.Files.copy(src.toPath(), dst.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return dst;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    protected TLMsg destroy(Object fromWho, TLMsg msg) {
        // 从总线注销订阅，否则模块卸载/重载后旧实例仍留在 receivers 里，继续 ack 审批事件。
        // IGNOREMODULEISNULL：缺 msgBus 时 putMsg 默认走 moduleFactory.shutdown(-1)——
        // 那是 System.exit，catch 不到；控制台热卸载/最小化部署会顺带退出整个应用。
        try {
            unregBus("approvalEvent");
            unregBus("taskResult");
            unregBus("todoEvent");
            unregBus(TOOL_PROGRESS_TOPIC);
            unregBus(WORKFLOW_PROGRESS_TOPIC);
            unregBus(WORKFLOW_APPROVAL_TOPIC);
        } catch (Exception e) {
            putLog("msgBus 注销事件订阅失败: " + e, cn.tianlong.tlobject.modules.LogLevel.DEBUG);
        }
        return super.destroy(fromWho, msg);
    }

    private void unregBus(String destination) {
        putMsg("msgBus", createMsg().setAction("unRegistBus")
                .setParam("destination", destination).setParam("object", this)
                .setSystemParam(IGNOREMODULEISNULL, true));
    }

    @Override
    protected void setModuleParams() {
        super.setModuleParams();
        if (params != null) {
            if (params.get("serviceModule") != null) serviceModule = params.get("serviceModule");
            if (params.get("userId") != null) userId = params.get("userId");
            userModule = getParamNonEmpty("userModule", "");
            if (params.get("dataBasePath") != null) {
                putLog("dataBasePath 参数已废弃：上传件统一落在 workspace/{userId}/uploads",
                        cn.tianlong.tlobject.modules.LogLevel.WARN);
            }
            if (params.get("sessionId") != null) sessionId = params.get("sessionId");
            if (params.get("streamMode") != null) streamMode = "true".equals(params.get("streamMode"));
            if (params.get("subscribeToolProgress") != null)
                subscribeToolProgress = "true".equals(params.get("subscribeToolProgress"));
            if (params.get("subscribeWorkflowProgress") != null)
                subscribeWorkflowProgress = "true".equals(params.get("subscribeWorkflowProgress"));
            if (params.get("prompt") != null) prompt = params.get("prompt");
        }
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        switch (msg.getAction()) {
            case "startChat":
                // 命令行 -u 参数优先于配置/默认值
                if (msg.containsParam("userId")) {
                    String cmdUser = msg.getStringParam("userId", null);
                    if (cmdUser != null && !cmdUser.isEmpty()) userId = cmdUser;
                }
                // 校验失败不退出应用：进入"未登录"外壳提示符，可 /login 重登或 /shutdown 停应用
                chatActive = userModule.isEmpty() || validateConsoleUser(userId);
                startConsole();
                break;
            case "stopChat":
                running = false;
                break;
            case "onChatDone":
                offer(new ConsoleEvent(EventType.RESULT, null, msg));
                break;
            case STREAM_ONCHUNK:
                onStreamChunkEvent(msg);
                break;
            case "approvalEvent": {
                // 2026-10-13：事件按 userId 过滤——总线是进程级的，其他用户（webui）的审批不得打到
                // 本控制台（同 taskResult 口径，宁缺勿串）；缺 userId 时不展示，发布方据此判定无人接收。
                // 审批事件（经 msgBus 订阅）：主循环渲染审批框并重打提示符，无需回车。
                // ack 只在控制台真的在跑时才给（非 null=已处理），否则事件排进没人消费的队列，
                // 发布方却以为有人渲染了 —— 返回 null 让发布方判定无人接收 → 转断点（不再有 stdout 兜底打印）
                String evtUser = msg.getStringParam("userId", "");
                if (!userId.equals(evtUser)) return null;
                offer(new ConsoleEvent(EventType.APPROVAL, msg.getStringParam("text", ""), null));
                // 未登录时主循环会丢弃该事件 → 不能 ack（否则审批方误以为有人显示，一直等）
                return running && chatActive ? createMsg().setParam(RESULT, true) : null;
            }
            case "taskResult": {
                // 事件按 userId 过滤：事件总线是进程级的，web/其他用户的任务结果不得打到本控制台
                // （本控制台用户以启动时的 userId 为准；事件 userId 缺失时不展示，宁缺勿串）
                String evtUser = msg.getStringParam("userId", "");
                if (!userId.equals(evtUser)) return null;
                // 定时任务结果事件（经 msgBus 订阅）：走 RESULT 渲染路径（AI > 前缀 + 提示符重打），
                // 即使用户正停在输入等待，主循环 poll 到即打印，无需回车。
                // notifyOnly 标记：这是通知不是对话结果 —— 不重置忙态（用户可能正有对话在跑，
                // 提前解锁输入会破坏"运行中只能 /stop"的限制），也不打耗时/token 统计行
                // （currentStart 只在发起对话时赋值，空闲时算出的 ms 是离谱值）
                offer(new ConsoleEvent(EventType.RESULT, null, createMsg()
                        .setParam(AI_P_RESPONSE, "⏰ [定时任务 " + msg.getStringParam("taskId", "")
                                + "] " + msg.getStringParam("text", ""))
                        .setParam("success", true)
                        .setParam("notifyOnly", true)));
                return running && chatActive ? createMsg().setParam(RESULT, true) : null;
            }
            case "todoEvent": {
                // 任务清单事件（TLTodoSkill 每次 write 发布，经 msgBus 订阅）：
                // 与 taskResult 同法按 userId 过滤——事件总线是进程级，控制台常与 webui 同进程，
                // 其他用户的清单不得打进本控制台（事件缺 userId 时不拦，宁显示勿静默塌掉）
                String evtUser = msg.getStringParam("userId", "");
                if (!evtUser.isEmpty() && !evtUser.equals(userId)) return null;
                String block = formatTodoBlock(msg.getStringParam("text", ""));
                if (block.isEmpty()) return null;
                // 渲染走审批框同一机制：排进事件队列由主循环打印 + 重打输入提示符
                // （用户停在提示符上也能看到，无需回车）；ack 只在控制台真的在跑时才给，
                // 否则发布方以为有人渲染了（同 approvalEvent）
                offer(new ConsoleEvent(EventType.TODO, block, null));
                return running && chatActive ? createMsg().setParam(RESULT, true) : null;
            }
            case TOOL_PROGRESS_TOPIC:
                return onToolProgressEvent(msg);
            case WORKFLOW_PROGRESS_TOPIC:
                return onWorkflowProgressEvent(msg);
            case WORKFLOW_APPROVAL_TOPIC:
                return onWorkflowApprovalEvent(msg);
        }
        return null;
    }

    /**
     * 审批节点暂停 → 提示批准/拒绝命令（工具路径会阻塞等待，manual 路径同步恢复）。
     * 按 userId 过滤（总线进程级）；ack 只在控制台真的在跑时才给。
     */
    private TLMsg onWorkflowApprovalEvent(TLMsg msg) {
        String evtUser = msg.getStringParam("userId", "");
        if (!userId.equals(evtUser)) return null;
        String wfRaw = msg.getStringParam("workflowName", "workflow");
        String wfDisplay = msg.getStringParam("workflowDisplayName", "");
        String wf = wfDisplay != null && !wfDisplay.trim().isEmpty()
                ? wfDisplay.trim() : wfRaw;
        String nodeRaw = msg.getStringParam("nodeId", "");
        String nodeDisplay = msg.getStringParam("nodeDisplayName", "");
        String node = nodeDisplay != null && !nodeDisplay.trim().isEmpty()
                ? nodeDisplay.trim() : nodeRaw;
        String tid = msg.getStringParam("threadId", "");
        String family = msg.getStringParam("workflowFamilyName", "");
        String module = family.isEmpty() ? wfRaw : family;
        StringBuilder text = new StringBuilder("⚖ 工作流「" + wf + "」在审批节点「" + node
                + "」等待批准\n"
                + "   批准: /wf approve " + tid + " " + module + "\n"
                + "   拒绝: /wf reject " + tid + " " + module);
        Object approvalContext = msg.getParam("approvalContext");
        StringBuilder preview = new StringBuilder();
        if (approvalContext instanceof java.util.List) {
            for (Object o : (java.util.List<?>) approvalContext) {
                if (o == null) continue;
                if (preview.length() > 0) preview.append("\n\n");
                preview.append(o);
            }
        } else if (approvalContext != null) {
            preview.append(approvalContext);
        }
        if (preview.length() > 0) {
            String content = preview.toString();
            if (content.length() > 600) {
                content = content.substring(0, 450) + "\n……（已截断，完整内容见工作流面板/快照）\n"
                        + content.substring(content.length() - 130);
            }
            text.append("\n   审批依据:");
            for (String line : content.split("\n", -1)) {
                text.append("\n      ").append(line);
            }
        }
        offer(new ConsoleEvent(EventType.RESULT, null, createMsg()
                .setParam(AI_P_RESPONSE, text.toString())
                .setParam("success", true)
                .setParam("notifyOnly", true)));
        return running && chatActive ? createMsg().setParam(RESULT, true) : null;
    }

    /**
     * 用户校验（启动 -u 与 /login 共用）：不存在/禁用返回 false 并打印重登提示，**不停应用**；
     * 用户模块缺失/数据库异常只 WARN 不阻断（避免数据库故障时控制台完全不可用）。
     */
    private boolean validateConsoleUser(String uid) {
        TLMsg r;
        try {
            r = putSafe(userModule, createMsg().setAction("getUserStatus").setParam("userId", uid));
        } catch (Exception e) {
            putLog("控制台用户校验失败（继续启动）: " + e, cn.tianlong.tlobject.modules.LogLevel.WARN);
            return true;
        }
        if (r == null) {
            putLog("用户模块无响应，跳过控制台用户校验", cn.tianlong.tlobject.modules.LogLevel.WARN);
            return true;
        }
        if (r.containsParam(IGNOREMODULEISNULL) && !r.parseBoolean(IGNOREMODULEISNULL, true)) {
            putLog("用户模块不存在: " + userModule + "，跳过控制台用户校验",
                    cn.tianlong.tlobject.modules.LogLevel.WARN);
            return true;
        }
        if ("storage_error".equals(r.getStringParam("errorCode", "")) || !r.containsParam("found")) {
            putLog("用户模块查询失败，跳过控制台用户校验",
                    cn.tianlong.tlobject.modules.LogLevel.WARN);
            return true;
        }
        if (!r.parseBoolean("found", false)) {
            String err = "错误：用户不存在 - " + uid;
            System.out.println(err);
            putLog(err, cn.tianlong.tlobject.modules.LogLevel.ERROR);
            System.out.println("输入 /login <用户ID> 重新登录，/shutdown 停止应用");
            return false;
        }
        if (r.getIntParam("status", 0) != 1) {
            String err = "错误：用户已被禁用 - " + uid;
            System.out.println(err);
            putLog(err, cn.tianlong.tlobject.modules.LogLevel.ERROR);
            System.out.println("输入 /login <用户ID> 重新登录，/shutdown 停止应用");
            return false;
        }
        return true;
    }

    // ======================== 工具实时进度 ========================

    private void registerToolProgressBus() {
        if (!subscribeToolProgress) return;
        try {
            TLMsg reg = putMsg("msgBus", createMsg().setAction("registBus")
                    .setParam("destination", TOOL_PROGRESS_TOPIC).setParam("object", this));
            if (reg == null || !Boolean.TRUE.equals(reg.getParam(RESULT)))
                putLog("msgBus 订阅工具进度事件被拒绝",
                        cn.tianlong.tlobject.modules.LogLevel.WARN);
        } catch (Exception e) {
            putLog("msgBus 订阅工具进度事件失败: " + e,
                    cn.tianlong.tlobject.modules.LogLevel.WARN);
        }
    }

    /**
     * 事件总线按 userId + 当前会话过滤（后台任务 task_* 不混入当前对话）。
     * 会话匹配 sessionId 或 rootSessionId：组员/工作流节点/子 agent 的工具执行用派生 sid
     * （如 group_member:base），只匹配 sessionId 会整条丢掉——与 onWorkflowProgressEvent 同口径。
     * 后台任务使用自己的 task_* 作 root，不会被本会话的 root 匹配误收。
     */
    private TLMsg onToolProgressEvent(TLMsg msg) {
        String evtUser = msg.getStringParam("userId", "");
        if (!userId.equals(evtUser)) return null;
        String evtSid = msg.getStringParam("sessionId", "");
        String evtRoot = msg.getStringParam("rootSessionId", "");
        boolean match = sessionId != null
                && (sessionId.equals(evtSid) || sessionId.equals(evtRoot));
        if (!match) return null;
        offer(new ConsoleEvent(EventType.TOOL_PROGRESS, formatToolProgress(msg), null));
        return running && chatActive ? createMsg().setParam(RESULT, true) : null;
    }

    String formatToolProgress(TLMsg msg) {
        int index = msg.getIntParam("index", 0);
        int total = msg.getIntParam("total", 0);
        String tool = msg.getStringParam("toolDisplayName", "");
        if (tool == null || tool.trim().isEmpty())
            tool = msg.getStringParam("toolName", "tool");
        tool = tool.trim();
        String status = msg.getStringParam("status", "");
        long ms = msg.getLongParam("durationMs", 0L);
        String tag = "[" + Math.min(index + 1, total) + "/" + total + "] " + tool;
        String dur = ms >= 1000
                ? String.format(java.util.Locale.ROOT, "%.1fs", ms / 1000.0)
                : (ms > 0 ? ms + "ms" : "");
        switch (status) {
            case TOOL_STATUS_STARTING: return "  ⚙ " + tag + " 开始";
            case TOOL_STATUS_DONE:     return "  ✓ " + tag + " 完成" + (dur.isEmpty() ? "" : " " + dur);
            case TOOL_STATUS_PENDING:  return "  ⏸ " + tag + " 等待审批";
            case TOOL_STATUS_REJECTED: return "  ✗ " + tag + " 已拒绝";
            case TOOL_STATUS_TIMEOUT:  return "  ✗ " + tag + " 超时";
            case TOOL_STATUS_ABORTED:  return "  ⏹ " + tag + " 已中断";
            case TOOL_STATUS_SKIPPED:  return "  ⏭ " + tag + " 未执行（预校验）";
            case TOOL_STATUS_CLARIFIED:return "  ❓ " + tag + " 需要澄清";
            case TOOL_STATUS_ERROR: {
                String m = msg.getStringParam("message", "");
                return "  ✗ " + tag + " 失败" + (m.isEmpty() ? "" : ": " + m);
            }
            default: return "  · " + tag + " " + status;
        }
    }

    // ======================== 工作流节点进度 ========================

    private void registerWorkflowProgressBus() {
        if (!subscribeWorkflowProgress) return;
        try {
            TLMsg reg = putMsg("msgBus", createMsg().setAction("registBus")
                    .setParam("destination", WORKFLOW_PROGRESS_TOPIC).setParam("object", this));
            if (reg == null || !Boolean.TRUE.equals(reg.getParam(RESULT)))
                putLog("msgBus 订阅工作流进度事件被拒绝",
                        cn.tianlong.tlobject.modules.LogLevel.WARN);
        } catch (Exception e) {
            putLog("msgBus 订阅工作流进度事件失败: " + e,
                    cn.tianlong.tlobject.modules.LogLevel.WARN);
        }
    }

    /**
     * 工作流节点进度：按 userId + 当前会话过滤。
     * 事件 sessionId 可能是工作流节点合成会话（wf_nid:...)；工作流直调/嵌套时
     * rootSessionId 才是控制台的会话，故两者匹配其一即可。
     */
    private TLMsg onWorkflowProgressEvent(TLMsg msg) {
        String evtUser = msg.getStringParam("userId", "");
        if (!userId.equals(evtUser)) return null;
        String evtSid = msg.getStringParam("sessionId", "");
        String evtRoot = msg.getStringParam("rootSessionId", "");
        boolean match = sessionId != null
                && (sessionId.equals(evtSid) || sessionId.equals(evtRoot));
        if (!match) return null;
        offer(new ConsoleEvent(EventType.WORKFLOW_PROGRESS, formatWorkflowProgress(msg), null));
        return running && chatActive ? createMsg().setParam(RESULT, true) : null;
    }

    String formatWorkflowProgress(TLMsg msg) {
        if (TLAgentGroupProgressPublisher.SOURCE_GROUP
                .equals(msg.getStringParam("source", "")))
            return formatGroupProgress(msg);
        String wf = msg.getStringParam("workflowDisplayName", "");
        if (wf == null || wf.trim().isEmpty())
            wf = msg.getStringParam("workflowName", "workflow");
        wf = wf == null ? "workflow" : wf.trim();
        String nodeId = msg.getStringParam("nodeId", "");
        String nodeLabel = msg.getStringParam("nodeDisplayName", "");
        if (nodeLabel == null || nodeLabel.trim().isEmpty()
                || nodeLabel.trim().equals(nodeId))
            nodeLabel = nodeId;
        else
            nodeLabel = nodeLabel.trim();
        String status = msg.getStringParam("status", "");
        long ms = msg.getLongParam("durationMs", 0L);
        int total = msg.getIntParam("totalNodes", 0);
        String dur = ms >= 1000
                ? String.format(java.util.Locale.ROOT, "%.1fs", ms / 1000.0)
                : (ms > 0 ? ms + "ms" : "");

        if ("_workflow".equals(nodeId)) {
            String label;
            switch (status) {
                case "RUNNING":       label = "开始" + (total > 0 ? "（" + total + " 节点）" : ""); break;
                case "DONE":          label = "完成"; break;
                case "PARTIAL":       label = "部分完成"; break;
                case "INTERRUPTED":   label = "已中断"; break;
                case "WORKFLOW_TIMEOUT": label = "超时"; break;
                case "CYCLE_DETECTED":   label = "检测到环"; break;
                default:              label = status;
            }
            return "  ⇄ [" + wf + "] " + label;
        }

        String groupPath = msg.getStringParam("groupPath", "");
        String tag = "[" + wf + "] "
                + (groupPath != null && !groupPath.trim().isEmpty() ? groupPath.trim() + " / " : "")
                + nodeLabel;
        if (status.startsWith("FAILED:")) {
            String strategy = status.substring("FAILED:".length());
            if ("retry(exhausted)".equals(strategy)) strategy = "重试耗尽";
            return "  ✗ " + tag + " 失败" + (strategy.isEmpty() ? "" : "（" + strategy + "）");
        }
        if (status.startsWith("RETRY:")) {
            return "  ↻ " + tag + " 重试 " + status.substring("RETRY:".length());
        }
        switch (status) {
            case "RUNNING":          return "  ⚙ " + tag + " 运行中";
            case "DONE":             return "  ✓ " + tag + " 完成" + (dur.isEmpty() ? "" : " " + dur);
            case "SKIPPED":          return "  ⏭ " + tag + " 跳过";
            case "TRUE":             return "  ◇ " + tag + " 条件 true";
            case "FALSE":            return "  ◇ " + tag + " 条件 false";
            case "FALLBACK_READY":   return "  ⤵ " + tag + " 降级就绪";
            case "INTERRUPTED":      return "  ⏹ " + tag + " 已中断";
            case "WORKFLOW_TIMEOUT": return "  ⏱ " + tag + " 超时";
            default:                 return "  · " + tag + " " + status;
        }
    }

    String formatGroupProgress(TLMsg msg) {
        String group = msg.getStringParam("groupDisplayName", "");
        if (group == null || group.trim().isEmpty())
            group = msg.getStringParam("groupName",
                    msg.getStringParam("workflowName", "group"));
        group = group == null ? "group" : group.trim();
        String nodeId = msg.getStringParam("nodeId", "");
        String rawNodeLabel = msg.getStringParam("nodeDisplayName", "");
        boolean hasNodeDisplay = rawNodeLabel != null && !rawNodeLabel.trim().isEmpty()
                && !rawNodeLabel.trim().equals(nodeId);
        String nodeLabel = hasNodeDisplay ? rawNodeLabel.trim() : nodeId;
        String status = msg.getStringParam("status", "");
        String nodeType = msg.getStringParam("nodeType", "");
        long ms = msg.getLongParam("durationMs", 0L);
        int total = msg.getIntParam("totalNodes", 0);
        int attempt = msg.getIntParam("attempt", 1);
        String detail = msg.getStringParam("detail", "");
        String dur = ms >= 1000
                ? String.format(java.util.Locale.ROOT, "%.1fs", ms / 1000.0)
                : (ms > 0 ? ms + "ms" : "");

        if ("_group".equals(nodeId)) {
            String label;
            switch (status) {
                case "RUNNING": {
                    String mode = "";
                    int members = total;
                    java.util.regex.Matcher m = java.util.regex.Pattern
                            .compile("mode=(\\S+)\\s+members=(\\d+)").matcher(detail);
                    if (m.find()) {
                        mode = m.group(1);
                        try { members = Integer.parseInt(m.group(2)); }
                        catch (NumberFormatException ignored) {}
                    }
                    label = "开始" + (members > 0
                            ? "（" + members + " 成员"
                            + (mode.isEmpty() ? "" : " · " + mode) + "）" : "");
                    break;
                }
                case "DONE":        label = "完成"; break;
                case "PARTIAL":     label = "部分完成"; break;
                case "FAILED":      label = "失败"
                        + (detail.isEmpty() ? "" : "（" + detail + "）"); break;
                case "INTERRUPTED": label = "已中断"; break;
                default:            label = status;
            }
            return "  ⇄ [组 " + group + "] " + label;
        }

        String tag = "[" + group + "] "
                + ("SUPERVISOR".equals(nodeType)
                        ? (hasNodeDisplay ? nodeLabel : "监理 " + nodeId)
                        : nodeLabel);
        String attemptText = attempt > 1 ? "（第" + attempt + "次）" : "";
        if (status.startsWith("FAILED:")) {
            String reason = status.substring("FAILED:".length());
            return "  ✗ " + tag + " 失败" + (reason.isEmpty() ? "" : "（" + reason + "）")
                    + attemptText;
        }
        switch (status) {
            case "RUNNING":
                if ("SUPERVISOR".equals(nodeType))
                    return "  ⚙ " + tag + " 审核中（第" + attempt + "轮）";
                return attempt > 1
                        ? "  ↻ " + tag + " 重试（第" + attempt + "次） 运行中"
                        : "  ⚙ " + tag + " 运行中";
            case "DONE":
                return "  ✓ " + tag + " 完成" + (dur.isEmpty() ? "" : " " + dur)
                        + attemptText;
            case "SKIPPED":
                return "  ⏭ " + tag + " 跳过" + attemptText;
            default:
                return "  · " + tag + " " + status;
        }
    }

    /** 非流式思考动画在跑时先清行；打印完再恢复。
     *  流式模式 busy 时不重打提示符（否则插进流式正文中间），并先换行避免粘在 chunk 后。 */
    private void printProgressLine(String text) {
        boolean wasThinking = thinking;
        if (wasThinking) stopThinking();
        if (busy && !wasThinking) System.out.println();
        System.out.println(text);
        if (wasThinking) startThinking("AI >");
        else if (!busy) { printPrompt(); System.out.flush(); }
    }

    // ======================== 事件循环 ========================

    private void startConsole() {
        if (chatActive && sessionId == null)
            sessionId = "chat_" + userId + "_" + System.currentTimeMillis();
        System.out.println("╔══════════════════════════════════╗");
        System.out.println("║   AI Agent 交互式 Chat          ║");
        System.out.println("║   输入消息开始对话，ESC 中断     ║");
        System.out.println("╚══════════════════════════════════╝\n");

        // 从 agentService 获取命令列表（供 Tab 补全/帮助）
        populateCommandCache();

        if (chatActive) {
            detectCheckpoint();
            prompt = "你(" + userId + ") > ";
            System.out.println("\nAI Agent 就绪，开始对话吧！（ESC 中断，/quit 退出控制台，/shutdown 停止应用）\n");
        } else {
            prompt = "(未登录) > ";
            System.out.println("\n未登录：输入 /login <用户ID> 重新登录，/shutdown 停止应用。\n");
        }

        running = true;

        // JLine Terminal
        terminal = null;
        try {
            terminal = TerminalBuilder.builder()
                    .system(true)
                    .streams(System.in, System.out)
                    .build();
            terminal.enterRawMode();
            // Ctrl+C 在 Windows 控制台 raw 模式下是"控制台信号"而非字符 3（JLine 原生处理器先截获；
            // 不注册监听则应用完全收不到——实测见 smoke/console/JlineRawProbe：raw 后 ENABLE_PROCESSED_INPUT
            // 仍置位、注入真实按键只触发 Signal.INT、JVM 不退出）。注册后接成"中断"语义（同 /stop），应用不再退出。
            terminal.handle(Terminal.Signal.INT, sig -> offer(new ConsoleEvent(EventType.INT, null, null)));
        } catch (Exception e) {
            System.out.println("终端初始化失败，回退到行模式（ESC 不可用）: " + e.getMessage());
            startConsoleFallback();
            return;
        }

        final Terminal term = terminal;
        final NonBlockingReader termReader = term.reader();

        // 订阅审批事件：审批模块经消息总线发布，控制台自行渲染（解耦，不直接依赖审批模块）
        try {
            TLMsg regMsg = putMsg("msgBus", createMsg().setAction("registBus")
                    .setParam("destination", "approvalEvent").setParam("object", this));
            if (regMsg == null || !Boolean.TRUE.equals(regMsg.getParam(RESULT)))
                putLog("msgBus 订阅审批事件被拒绝", cn.tianlong.tlobject.modules.LogLevel.WARN);
            // 定时任务结果事件（TLScheduleTaskSkill 到点执行后发布）
            TLMsg taskRegMsg = putMsg("msgBus", createMsg().setAction("registBus")
                    .setParam("destination", "taskResult").setParam("object", this));
            if (taskRegMsg == null || !Boolean.TRUE.equals(taskRegMsg.getParam(RESULT)))
                putLog("msgBus 订阅定时任务结果事件被拒绝", cn.tianlong.tlobject.modules.LogLevel.WARN);
            // 任务清单变更事件（TLTodoSkill 每次 write 发布）
            TLMsg todoRegMsg = putMsg("msgBus", createMsg().setAction("registBus")
                    .setParam("destination", "todoEvent").setParam("object", this));
            if (todoRegMsg == null || !Boolean.TRUE.equals(todoRegMsg.getParam(RESULT)))
                putLog("msgBus 订阅任务清单事件被拒绝", cn.tianlong.tlobject.modules.LogLevel.WARN);
            // 图级 HITL：工作流暂停等待批准（提示 /wf resume|abort）
            TLMsg wfApprRegMsg = putMsg("msgBus", createMsg().setAction("registBus")
                    .setParam("destination", WORKFLOW_APPROVAL_TOPIC).setParam("object", this));
            if (wfApprRegMsg == null || !Boolean.TRUE.equals(wfApprRegMsg.getParam(RESULT)))
                putLog("msgBus 订阅工作流审批事件被拒绝",
                        cn.tianlong.tlobject.modules.LogLevel.WARN);
        } catch (Exception e) {
            putLog("msgBus 订阅事件失败: " + e, cn.tianlong.tlobject.modules.LogLevel.WARN);
        }
        registerToolProgressBus();
        registerWorkflowProgressBus();

        // 读取线程
        readerThread = new Thread(() -> {
            StringBuilder line = new StringBuilder();
            int cursorPos = 0; // 光标在 line 中的位置（0 = 行首）
            try {
                while (running) {
                    int ch = termReader.read();
                    if (clearLineRequested) {          // Ctrl+C（信号路径）：清空编辑中的行
                        clearLineRequested = false;
                        line.setLength(0);
                        cursorPos = 0;
                        redrawLine(line, cursorPos);
                    }
                    if (ch < 0) {
                        // stdin 关闭：交给主循环按队列顺序处理（已排队的 /shutdown 必须先生效，
                        // 不能在读线程里直接退出控制台，否则 /shutdown 会被 EOF 抢跑并误报 Web 继续运行）
                        if (running) offer(new ConsoleEvent(EventType.EOF, null, null));
                        break;
                    }
                    if (ch == 3 || ch == 4) {
                        // Ctrl+C / Ctrl+D：中断语义（同 /stop），清空当前输入行；不再退出应用。
                        // 2026-10-13 前此处直接 running=false 静默退出整个应用（raw 模式下 Ctrl+C 以字符 3
                        // 送达、非 SIGINT，零日志退出——用户误按即"应用莫名 shutdown"）；退回外壳走 /quit，停应用走 /shutdown
                        line.setLength(0);
                        cursorPos = 0;
                        if (busy) {
                            // 交给主线程走 /stop 的既有分支（含暂停态的 cancelTask / 状态复位，避免直接碰主循环状态）
                            offer(new ConsoleEvent(EventType.INPUT, "/stop", null));
                        } else {
                            System.out.print("\r\033[K");
                            System.out.println("（Ctrl+C 中断，不再退出应用；退回外壳用 /quit，停应用用 /shutdown）");
                            printPrompt();
                            System.out.flush();
                        }
                        continue;
                    }
                    if (ch == 27) {
                        int peeked;
                        try { peeked = termReader.peek(50); } catch (Exception ignore) { peeked = -1; }
                        if (peeked <= 0) {
                            line.setLength(0);
                            cursorPos = 0;
                            sendStopSignal();
                        } else {
                            int action = readEscapeAction(termReader);
                            switch (action) {
                                case 'A': // 上箭头：翻历史
                                    handleHistoryUp(line);
                                    cursorPos = line.length();
                                    break;
                                case 'B': // 下箭头：翻历史
                                    handleHistoryDown(line);
                                    cursorPos = line.length();
                                    break;
                                case 'C': // 右箭头
                                    if (cursorPos < line.length()) {
                                        int w = isFullWidthChar(line.charAt(cursorPos)) ? 2 : 1;
                                        System.out.printf("\033[%dC", w);
                                        System.out.flush();
                                        cursorPos++;
                                    }
                                    break;
                                case 'D': // 左箭头
                                    if (cursorPos > 0) {
                                        int w = isFullWidthChar(line.charAt(cursorPos - 1)) ? 2 : 1;
                                        System.out.printf("\033[%dD", w);
                                        System.out.flush();
                                        cursorPos--;
                                    }
                                    break;
                                case 'H': // Home
                                {
                                    int cols = visualWidth(line, 0, cursorPos);
                                    if (cols > 0) System.out.printf("\033[%dD", cols);
                                    System.out.flush();
                                    cursorPos = 0;
                                    break;
                                }
                                case 'F': // End
                                {
                                    int cols = visualWidth(line, cursorPos, line.length());
                                    if (cols > 0) System.out.printf("\033[%dC", cols);
                                    System.out.flush();
                                    cursorPos = line.length();
                                    break;
                                }
                                case KEY_DELETE: // Delete 键
                                    if (cursorPos < line.length()) {
                                        line.deleteCharAt(cursorPos);
                                        redrawLine(line, cursorPos);
                                    }
                                    break;
                            }
                        }
                        continue;
                    }
                    if (ch == '\r' || ch == '\n') {
                        if (ch == '\r') {
                            try { if (termReader.peek(50) == '\n') termReader.read(); } catch (Exception ignore) {}
                        }
                        String input = line.toString();
                        line.setLength(0);
                        cursorPos = 0;
                        if (!input.isEmpty()) {
                            addToHistory(input.trim());
                        }
                        historyIndex = -1;
                        System.out.println();
                        System.out.flush();
                        offer(new ConsoleEvent(EventType.INPUT, input, null));
                        continue;
                    }
                    if (ch == 127 || ch == 8) {
                        if (cursorPos > 0) {
                            char removed = line.charAt(cursorPos - 1);
                            line.deleteCharAt(cursorPos - 1);
                            cursorPos--;
                            if (isFullWidthChar(removed)) {
                                // 全角字符删除后重绘整行以确保对齐
                                redrawLine(line, cursorPos);
                            } else if (cursorPos == line.length()) {
                                // 在末尾删除，只需 \b \b
                                System.out.print("\b \b");
                                System.out.flush();
                            } else {
                                // 在中间删除，重绘
                                redrawLine(line, cursorPos);
                            }
                        }
                        continue;
                    }
                    if (ch == '\t') {
                        handleTabComplete(line);
                        cursorPos = line.length();
                        continue;
                    }
                    if (ch >= 32) {
                        if (cursorPos == line.length()) {
                            // 在末尾追加：快速路径，直接输出
                            line.append((char) ch);
                            cursorPos++;
                            System.out.print((char) ch);
                            System.out.flush();
                        } else {
                            // 在中间插入：需要重绘
                            line.insert(cursorPos, (char) ch);
                            cursorPos++;
                            redrawLine(line, cursorPos);
                        }
                    }
                }
            } catch (Exception ignore) {
            } finally {
                try { term.close(); } catch (Exception ignore) {}
            }
        }, "chat-console-reader");
        readerThread.setDaemon(true);
        readerThread.start();

        // 主循环
        printPrompt();
        System.out.flush();
        while (running) {
            ConsoleEvent e;
            try { e = eventQueue.poll(300, TimeUnit.MILLISECONDS); }
            catch (InterruptedException ie) { break; }
            if (e == null) continue;
            // 未登录（/quit 之后）：只处理输入，丢弃对话输出/审批/清单/进度，避免旧会话内容串进外壳
            if (!chatActive && e.type != EventType.INPUT) continue;

            switch (e.type) {
                case INPUT:      handleInput(e.text); break;
                case STOP:       handleStopSignal(); break;
                case INT:        handleInterruptRequest(); break;
                case EOF:        onStdinClosed(); break;
                case RESULT:     onChatResult(e.msg); break;
                case CHUNK:      System.out.print(e.text); System.out.flush(); break;
                case STREAM_END: onStreamEnd(e.text,
                        e.msg != null ? e.msg.getStringParam(AI_P_REASONING, null) : null); break;
                case APPROVAL:
                    // 审批框 + 紧随其后的输入提示符（用户可直接输入 /approve 命令）
                    System.out.println();
                    System.out.println(e.text);
                    printPrompt();
                    System.out.flush();
                    break;
                case TODO:
                    // 任务清单块（e.text 已由 formatTodoBlock 组织好，自带首行空行）
                    // + 紧随其后的输入提示符：同审批框机制，用户停在提示符上也能看到，无需回车
                    System.out.println(e.text);
                    printPrompt();
                    System.out.flush();
                    break;
                case TOOL_PROGRESS:
                case WORKFLOW_PROGRESS:
                    printProgressLine(e.text);
                    break;
            }
        }

        running = false;
        try { term.close(); } catch (Exception ignore) {}
        System.out.println("再见！");
    }

    /**
     * 检测未完成的 mid-loop 断点并打印提示（启动登录 / /login 成功后调用）。
     * 先清空本地断点态：同一用户重登时重新以服务端为准，避免展示已失效的旧断点。
     */
    private void detectCheckpoint() {
        pendingCheckpointSessionId = null;
        pendingCheckpointUserMessage = null;
        pendingCheckpointState = "";
        try {
            TLMsg incompleteResult = putSafe(serviceModule, createMsg().setAction("resume")
                    .setParam("userId", userId));
            if (incompleteResult != null && incompleteResult.parseBoolean("success", false)) {
                @SuppressWarnings("unchecked")
                Map<String, Object> data = (Map<String, Object>) incompleteResult.getParam("data");
                if (data != null) {
                    pendingCheckpointSessionId = (String) data.get("sessionId");
                    pendingCheckpointUserMessage = (String) data.get("userMessage");
                    // 状态决定 /discard 的动作：待批必须走 abandonApproval（先撤销审批），
                    // 否则直接 discardCheckpoint 会关掉轮次却把审批留在 PENDING
                    String cpState = (String) data.get("state");
                    pendingCheckpointState = cpState == null ? "" : cpState;
                    String checkpointAgent = (String) data.get("agentName");
                    long savedAt = data.get("savedAt") instanceof Long ? (Long) data.get("savedAt") : 0L;
                    int iteration = data.get("iteration") instanceof Integer ? (Integer) data.get("iteration") : 0;
                    String timeStr = savedAt > 0
                            ? new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss")
                                .format(new java.util.Date(savedAt))
                            : "未知";
                    System.out.println();
                    System.out.println("⚠═══════════════════════════════════");
                    System.out.println("  检测到上次未正常结束的会话:");
                    System.out.println("  Agent:    " + (checkpointAgent != null ? checkpointAgent : "未知"));
                    System.out.println("  会话ID:   " + pendingCheckpointSessionId);
                    System.out.println("  用户消息: " + pendingCheckpointUserMessage);
                    System.out.println("  中断时间: " + timeStr + " (第 " + iteration + " 轮)");
                    // 工作流联动：本轮若有"作为工具调用"的未完成工作流，/resume 会先续跑它
                    Object wfRunsObj = data.get("workflowRuns");
                    if (wfRunsObj instanceof java.util.List) {
                        for (Object o : (java.util.List<?>) wfRunsObj) {
                            if (!(o instanceof Map)) continue;
                            Map<?, ?> w = (Map<?, ?>) o;
                            String wfName = String.valueOf(w.get("name"));
                            String wfStatus = String.valueOf(w.get("status"));
                            if ("RUNNING".equals(wfStatus)) {
                                System.out.println("  ⇄ 工作流: " + wfName + "（仍在运行/恢复中，稍后再恢复）");
                            } else {
                                System.out.println("  ⇄ 该轮包含被中断的工作流: " + wfName
                                        + "（" + wfStatus + "）——/resume 将先续跑它再继续对话，已完成节点不重跑");
                            }
                        }
                    }
                    System.out.println("  输入 /resume 继续执行，/discard 丢弃断点，或直接输入新消息开始新对话");
                    System.out.println("═══════════════════════════════════");
                    System.out.println();
                }
            }
        } catch (Exception e) {
            System.out.println("（检查断点失败: " + e.getMessage() + "）");
        }
    }

    /** JLine raw mode 不可用时的降级方案 */
    private void startConsoleFallback() {
        registerToolProgressBus();
        registerWorkflowProgressBus();
        java.util.Scanner scanner = new java.util.Scanner(System.in);
        readerThread = new Thread(() -> {
            try {
                while (running && scanner.hasNextLine()) {
                    String line = scanner.nextLine();
                    offer(new ConsoleEvent(EventType.INPUT, line, null));
                }
                // stdin 关闭：交给主循环按队列顺序处理（同 raw 模式 EOF 语义）
                if (running) offer(new ConsoleEvent(EventType.EOF, null, null));
            } catch (Exception ignore) {}
        }, "chat-console-reader-fb");
        readerThread.setDaemon(true);
        readerThread.start();

        printPrompt();
        while (running) {
            ConsoleEvent e;
            try { e = eventQueue.poll(300, TimeUnit.MILLISECONDS); }
            catch (InterruptedException ie) { break; }
            if (e == null) continue;
            // 未登录（/quit 之后）：只处理输入，丢弃对话输出类事件
            if (!chatActive && e.type != EventType.INPUT) continue;
            switch (e.type) {
                case INPUT:      handleInput(e.text); break;
                case EOF:        onStdinClosed(); break;
                case RESULT:     onChatResult(e.msg); break;
                case CHUNK:      System.out.print(e.text); System.out.flush(); break;
                case STREAM_END: onStreamEnd(e.text,
                        e.msg != null ? e.msg.getStringParam(AI_P_REASONING, null) : null); break;
                case TODO:
                    // 降级（非 raw）模式同样渲染清单块 + 重打提示符
                    System.out.println(e.text);
                    printPrompt();
                    System.out.flush();
                    break;
                case TOOL_PROGRESS:
                case WORKFLOW_PROGRESS:
                    printProgressLine(e.text);
                    break;
            }
        }
        System.out.println("再见！");
    }

    private static boolean isFullWidthChar(char c) {
        return (c >= 0x2E80 && c <= 0x2EFF)
            || (c >= 0x3000 && c <= 0x303F)
            || (c >= 0x3200 && c <= 0x32FF)
            || (c >= 0x3400 && c <= 0x4DBF)
            || (c >= 0x4E00 && c <= 0x9FFF)
            || (c >= 0xF900 && c <= 0xFAFF)
            || (c >= 0xFE10 && c <= 0xFE1F)
            || (c >= 0xFE30 && c <= 0xFE4F)
            || (c >= 0xFF01 && c <= 0xFF60)
            || (c >= 0xFFE0 && c <= 0xFFE6)
            || c == 0x2014 || c == 0x2015;
    }

    /**
     * 读取 ESC 后续的转义序列，返回语义化动作码。
     *   'A'..'D' = 方向键, 'H' = Home, 'F' = End, KEY_DELETE = Delete
     */
    private int readEscapeAction(NonBlockingReader reader) {
        try {
            int b = reader.read(50);
            if (b < 0) return -1;
            // CSI 序列 (ESC [ 或 ESC O)
            if (b == 0x5B /* '[' */ || b == 0x4F /* 'O' */) {
                // 读取第一个参数字节（可能是数字，也可能直接是终止符）
                b = reader.read(50);
                if (b < 0) return -1;
                int param = 0;
                // 积累参数数字（如 Home = ESC [ 1 ~，Delete = ESC [ 3 ~）
                while (b >= 0x30 && b <= 0x39) { // '0'..'9'
                    param = param * 10 + (b - 0x30);
                    b = reader.read(50);
                    if (b < 0) return -1;
                }
                // b 现在是终止符或中间字节
                if (b == 0x7E /* '~' */) {
                    // 带参数的 ~ 序列
                    if (param == 1 || param == 7) return 'H';   // Home
                    if (param == 4 || param == 8) return 'F';   // End
                    if (param == 3) return KEY_DELETE;          // Delete
                    return -1;
                }
                if (b >= 0x40 && b <= 0x7E) return b; // A/B/C/D/H/F 等
                // 跳过中间字节（分号等 0x20-0x3F），读终止符
                while (b >= 0x20 && b < 0x40) {
                    b = reader.read(50);
                    if (b < 0) return -1;
                }
                if (b >= 0x40 && b <= 0x7E) return b;
                return -1;
            }
            // 非 CSI 序列：当前字节即动作码
            if (b >= 0x40 && b <= 0x7E) return b;
        } catch (Exception ignore) {}
        return -1;
    }

    /** 上箭头：翻之前的输入 */
    private void handleHistoryUp(StringBuilder line) {
        if (inputHistory.isEmpty()) return;
        if (historyIndex == -1) {
            historyDraft = line.toString(); // 保存当前草稿
            historyIndex = inputHistory.size() - 1;
        } else if (historyIndex > 0) {
            historyIndex--;
        }
        replaceLine(line, inputHistory.get(historyIndex));
    }

    /** 下箭头：翻之后的输入，到底则恢复草稿 */
    private void handleHistoryDown(StringBuilder line) {
        if (historyIndex == -1) return;
        if (historyIndex < inputHistory.size() - 1) {
            historyIndex++;
            replaceLine(line, inputHistory.get(historyIndex));
        } else {
            historyIndex = -1;
            replaceLine(line, historyDraft);
        }
    }

    /** 用新文本替换当前行显示和 line */
    private void replaceLine(StringBuilder line, String newText) {
        // 清除当前显示：按显示列宽回退（全角字符占 2 列，逐字符清会残留半行，
        // 表现为"上一条中文内容不消失、新历史跟在后面"）
        int width = visualWidth(line, 0, line.length());
        for (int i = 0; i < width; i++) {
            System.out.print("\b \b");
        }
        // 设置新内容
        line.setLength(0);
        line.append(newText);
        System.out.print(newText);
        System.out.flush();
    }

    /**
     * 计算 StringBuilder 指定区间的显示列宽（全角=2列，半角=1列）。
     */
    private int visualWidth(StringBuilder sb, int from, int to) {
        int w = 0;
        for (int i = from; i < to && i < sb.length(); i++) {
            w += isFullWidthChar(sb.charAt(i)) ? 2 : 1;
        }
        return w;
    }

    /**
     * 重绘整行（内容有变化时使用）。
     * 用 \r 回行首 + ANSI 清屏 + 重打 prompt + 内容 + 光标定位。
     */
    private void redrawLine(StringBuilder line, int cursorPos) {
        System.out.print("\r\033[K");  // 回行首 + 清除到行尾
        System.out.print(promptText());
        System.out.print(line.toString());
        // 把光标移回正确位置（按显示列宽计算）
        int afterCursor = visualWidth(line, cursorPos, line.length());
        if (afterCursor > 0) {
            System.out.printf("\033[%dD", afterCursor);
        }
        System.out.flush();
    }

    /** 加入历史（去相邻重复，限制长度） */
    private void addToHistory(String input) {
        if (inputHistory.isEmpty() || !inputHistory.getLast().equals(input)) {
            inputHistory.addLast(input);
            while (inputHistory.size() > MAX_HISTORY) inputHistory.removeFirst();
        }
    }

    // ======================== 输入处理 ========================

    /** 处理一行输入（主线程） */
    private void handleInput(String raw) {
        if (drainInput) {
            drainInput = false;
            return;
        }
        String input = raw == null ? "" : raw.trim();

        // /quit 之后：只接受 /login、/shutdown、/help
        if (!chatActive) {
            handleLoggedOutInput(input);
            return;
        }

        // busy 状态下只响应 /stop 和 /approve
        if (busy) {
            // 运行中允许强制停止整个应用（"保持简单"：不做二次确认）
            if (input.equalsIgnoreCase("/shutdown")) {
                shutdownConsoleApp();
                return;
            }
            if (input.equalsIgnoreCase("/stop")) {
                stopThinking();
                if (paused && currentTask != null) {
                    currentTask.cancelTask();
                    paused = false;
                }
                stopChat();
                busy = false;
                currentTask = null;
                paused = false;
            } else if (input.toLowerCase().startsWith("/approve")
                    || input.toLowerCase().startsWith("/auto")
                    || input.toLowerCase().startsWith("/permissions")) {
                // 运行中也放行：审批决策与权限管理正是等待审批时用户要做的事
                executeServiceCommand(parseCommand(input));
            } else if (!input.isEmpty()) {
                System.out.println("⏳ 运行中，按 ESC 或输入 /stop 可中断当前对话");
            }
            printPrompt();
            System.out.flush();
            return;
        }

        if (input.isEmpty()) { printPrompt(); System.out.flush(); return; }

        if (input.startsWith("/")) {
            // 本地命令：/exit, /quit, /stream, /thinking
            String cmdLower = input.toLowerCase().split("\\s+")[0];
            switch (cmdLower) {
                case "/exit":
                case "/quit":
                    // 只离开对话控制台：进程、Web、Agent、定时/后台任务全部继续运行
                    logoutConsole();
                    return;
                case "/shutdown":
                    // 停止整个应用（Web + 所有模块/任务）
                    shutdownConsoleApp();
                    return;
                case "/stream":
                    streamMode = !streamMode;
                    System.out.println("✓ 流式模式: " + (streamMode ? "开启" : "关闭"));
                    printPrompt();
                    System.out.flush();
                    return;
                case "/thinking":
                    if (input.length() > "/thinking".length()) {
                        String mode = input.substring("/thinking".length()).trim();
                        if (mode.equals("off") || mode.equals("prompt") || mode.equals("native") || mode.equals("auto")) {
                            reasoningMode = mode;
                            putSafe(serviceModule, createMsg().setAction("setParam")
                                    .setParam("param", AI_P_REASONING_MODE)
                                    .setParam("value", mode));
                            System.out.println("✓ 推理模式: " + mode);
                        } else {
                            System.out.println("用法: /thinking [off|prompt|native|auto]");
                        }
                    } else {
                        reasoningCollapsed = !reasoningCollapsed;
                        System.out.println("✓ 推理展示: " + (reasoningCollapsed ? "折叠" : "展开"));
                    }
                    printPrompt();
                    System.out.flush();
                    return;
                case "/help":
                case "/?":
                    handleHelp();
                    printPrompt();
                    System.out.flush();
                    return;
            }
            // 其他命令 → 解析后委托给 agentService
            TLMsg cmdMsg = parseCommand(input);
            if (cmdMsg != null) {
                executeServiceCommand(cmdMsg);
            }
            printPrompt();
            System.out.flush();
            return;
        }

        // 普通消息 → chat
        busy = true;
        currentStart = System.currentTimeMillis();
        submitChat(input);
    }

    /** /quit、/exit：只离开对话控制台，进程与 Web/Agent/定时任务继续运行 */
    private void logoutConsole() {
        chatActive = false;
        prompt = "(未登录) > ";
        System.out.println("已退出对话控制台；应用继续运行（Agent / 定时任务 / Web）。");
        System.out.println("输入 /login <用户ID> 重新进入；/shutdown 停止整个应用。");
        printPrompt();
        System.out.flush();
    }

    /** /shutdown：停止整个应用（Jetty + 全部模块/任务），进程以 0 退出 */
    private void shutdownConsoleApp() {
        if (shuttingDown) return;
        shuttingDown = true;
        System.out.println("正在停止应用...");
        System.out.flush();
        if (moduleFactory != null) moduleFactory.shutdown(0);
        else running = false;
    }

    /**
     * stdin 关闭（管道/重定向结束、窗口关闭）：在主循环中按事件队列顺序处理。
     * 已排队的 /shutdown 会先被处理并 exit，不会出现“正在停止应用”后又说 Web 继续运行。
     * 无 Web 时停整个应用；有 Web 时只退出控制台，Web 服务继续运行（避免 headless 启动误杀 Web）。
     */
    private void onStdinClosed() {
        if (shuttingDown) return;
        if (moduleFactory != null && moduleFactory.containsModule("jettyServer")) {
            System.out.println("\n（stdin 已关闭，控制台退出；Web 服务继续运行）");
            running = false;
        } else {
            shutdownConsoleApp();
        }
    }

    /** 未登录外壳输入：只接受 /login、/shutdown、/help */
    private void handleLoggedOutInput(String input) {
        if (input == null || input.isEmpty()) { printPrompt(); System.out.flush(); return; }
        String cmd = input.toLowerCase().split("\\s+")[0];
        switch (cmd) {
            case "/login": {
                String uid = input.length() > "/login".length()
                        ? input.substring("/login".length()).trim() : "";
                if (uid.isEmpty()) {
                    System.out.println("用法: /login <用户ID>");
                    break;
                }
                loginConsoleUser(uid);
                break;
            }
            case "/shutdown":
                shutdownConsoleApp();
                return;
            case "/help":
                printShellHelp();
                break;
            case "/quit":
            case "/exit":
                System.out.println("已在控制台外：输入 /login <用户ID> 或 /shutdown");
                break;
            default:
                System.out.println("未登录：输入 /login <用户ID> 重新登录，/shutdown 停止应用");
                break;
        }
        printPrompt();
        System.out.flush();
    }

    /** 校验并登录用户；同一用户保留 sessionId，不同用户开新会话并清空断点/附件/自动标记 */
    private void loginConsoleUser(String uid) {
        if (!userModule.isEmpty() && !validateConsoleUser(uid)) return;
        boolean changed = !uid.equals(userId);
        userId = uid;
        if (changed) {
            sessionId = "chat_" + userId + "_" + System.currentTimeMillis();
            pendingCheckpointSessionId = null;
            pendingCheckpointUserMessage = null;
            pendingCheckpointState = "";
            autoRunOn = false;
            pendingAttachments.clear();
        }
        chatActive = true;
        prompt = "你(" + userId + ") > ";
        System.out.println("✓ 已登录: " + userId);
        detectCheckpoint();
    }

    /** 未登录状态（/quit 之后）的可用命令 */
    private void printShellHelp() {
        System.out.println("未登录状态命令:");
        System.out.println("  /login <用户ID>  重新进入对话控制台");
        System.out.println("  /shutdown        停止整个应用（Web/Agent/定时任务）");
        System.out.println("  /help            显示本帮助");
        System.out.println("  /quit, /exit     已在控制台外，无操作");
    }

    /**
     * 文本命令 → 结构化 TLMsg。
     * Console 负责格式解析，agentService 负责执行。
     */
    private TLMsg parseCommand(String input) {
        if (input == null || !input.startsWith("/")) return null;
        String[] parts = input.substring(1).split("\\s+");
        if (parts.length == 0) return null;
        String cmd = parts[0].toLowerCase();
        TLMsg msg = createMsg();

        switch (cmd) {
            case "stop":
                // /stop → stopChat（带控制台登录身份：service 侧属主校验 fail-closed 需要）
                msg.setAction("stopChat").setParam(AI_P_SESSIONID, sessionId)
                        .setParam("userId", userId);
                break;

            case "clear":
                msg.setAction("clear").setParam(AI_P_SESSIONID, sessionId)
                        .setParam("userId", userId);
                break;

            case "toolparam":
                if (parts.length < 2) {
                    System.out.println("用法: /toolparam <家族名>（查看注册表内 Agent/Skill/Group 参数）");
                    return null;
                }
                msg.setAction("param").setParam("toolName", parts[1]);
                break;

            case "param":
                System.out.println("已更名为 /toolparam（查看注册表内 Agent/Skill 参数）；"
                        + "查看模块运行参数请用 /params <模块名>");
                return null;

            case "config":
            case "cfg":
                if (parts.length < 2) {
                    System.out.println("用法: /config <模块名>（查看模块配置文件，"
                            + "需在控制中心 viewableModules 白名单）");
                    return null;
                }
                msg.setAction("configView").setParam("name", parts[1]);
                break;

            case "params":
                if (parts.length < 2) {
                    System.out.println("用法: /params <模块名>（查看模块运行参数，受同一白名单限制）");
                    return null;
                }
                msg.setAction("paramsView").setParam("name", parts[1]);
                break;

            case "img":
            case "file": {
                String arg = parts.length > 1
                        ? input.substring(input.indexOf(' ') + 1).trim().replace("\"", "")
                        : "";
                if (arg.isEmpty() || arg.equalsIgnoreCase("list")) {
                    if (pendingAttachments.isEmpty()) {
                        System.out.println("用法: /img <路径>（可多次累积，随下一条消息发出后自动清空）");
                    } else {
                        System.out.println("已登记附件 " + pendingAttachments.size() + " 个:");
                        for (String p : pendingAttachments) System.out.println("  " + p);
                    }
                    return null;
                }
                java.io.File src = new java.io.File(arg);
                if (!src.isFile()) {
                    System.out.println("✗ 文件不存在: " + src.getAbsolutePath());
                    return null;
                }
                java.io.File dst = importAttachment(userId, arg);
                if (dst == null) {
                    System.out.println("✗ 附件导入失败: " + arg);
                    return null;
                }
                pendingAttachments.add(dst.getAbsolutePath());
                System.out.println("✓ 已登记附件 (" + pendingAttachments.size() + "): "
                        + src.getName());
                return null;
            }

            case "resume":
                // /resume → 恢复断点（非 busy 时）
                if (pendingCheckpointSessionId != null) {
                    // 有断点：通过 agentService 异步恢复（agentService 向 SessionManager 加载数据后发给 Agent）
                    String resumeSid = pendingCheckpointSessionId;
                    String resumeMsg2 = pendingCheckpointUserMessage;
                    switchSession(resumeSid);
                    busy = true;
                    currentStart = System.currentTimeMillis();
                    IObject target = (IObject) getModule(serviceModule);
                    if (target == null) {
                        System.out.println("✗ 找不到 agentService 模块");
                        busy = false;
                        return null;   // 提交失败：保留断点，用户可再次 /resume
                    }
                    System.out.println("✓ 正在从断点恢复会话 " + resumeSid + " ...");
                    if (streamMode) {
                        // 流式恢复：与 submitChat 流式分支一致（chatStream + 同步 putMsg，chunk 经 STREAM_ONCHUNK 渲染）
                        System.out.print("AI > ");
                        System.out.flush();
                        TLMsg m = createMsg()
                                .setAction("chatStream")
                                .setParam(AI_P_SESSIONID, resumeSid)
                                .setParam("userId", userId)
                                .setParam(AI_P_USERMESSAGE, resumeMsg2)
                                .setParam("resume", true)
                                .setParam("streamTarget", getName())
                                .setParam("streamAction", STREAM_ONCHUNK);
                        TLMsg sr = putSafe(serviceModule, m);
                        if (sr == null || !sr.parseBoolean("success", false)) {
                            System.out.println("✗ 断点恢复提交失败，可稍后重试 /resume");
                            busy = false;
                            return null;   // 保留断点
                        }
                    } else {
                        TLMsg m = createMsg()
                                .setAction("chat")
                                .setParam(AI_P_SESSIONID, resumeSid)
                                .setParam("userId", userId)
                                .setParam(AI_P_USERMESSAGE, resumeMsg2)
                                .setParam("resume", true);
                        m.setSystemParam(TASKRESULTFOR, this);
                        m.setSystemParam(TASKRESULTACTION, "onChatDone");
                        ThreadTask task = submitTask(target, m);
                        if (task == null) {
                            busy = false;
                            return null;   // 保留断点，可重试
                        }
                        currentTask = task;
                    }
                    // 只有提交成功后才消费断点信息
                    pendingCheckpointSessionId = null;
                    pendingCheckpointUserMessage = null;
                    pendingCheckpointState = "";
                    return null;
                }
                // 无断点 → 通过 agentService 查询 SessionManager
                msg.setAction("resume").setParam("userId", userId);
                break;

            case "discard":
                // /discard → 永久丢弃当前待恢复的断点（普通意外中断或待批），下次启动/登录不再提示
                if (pendingCheckpointSessionId == null) {
                    System.out.println("当前没有待恢复的断点");
                    return null;
                }
                {
                    String sid = pendingCheckpointSessionId;
                    // 待批断点必须先撤销审批（abandonApproval，不记拒绝记忆）再关轮次；
                    // 直接 discardCheckpoint 会关掉轮次却把审批留在 PENDING，会话永久卡住
                    String action = "pending_approval".equals(pendingCheckpointState)
                            ? "abandonApproval" : "discardCheckpoint";
                    // 文件版会话按 userId 分目录，必须带上控制台 userId 才能定位到目标会话
                    TLMsg dr = putSafe(serviceModule, createMsg().setAction(action)
                            .setParam("sessionId", sid).setParam("userId", userId));
                    boolean ok = dr != null && dr.parseBoolean("success", false);
                    if (ok && dr.containsParam("checkpointDiscarded")
                            && !dr.parseBoolean("checkpointDiscarded", true)) {
                        // 审批已撤销但断点未清理（待批已在别处解决/会话已继续/落盘失败）：
                        // 保留本地断点信息，不谎报成功
                        System.out.println("✗ 断点未清理: "
                                + dr.getStringParam("checkpointError", "请重试"));
                    } else if (ok) {
                        pendingCheckpointSessionId = null;
                        pendingCheckpointUserMessage = null;
                        pendingCheckpointState = "";
                        System.out.println("✓ 已丢弃断点，可正常开始新对话");
                    } else {
                        System.out.println("✗ 丢弃断点失败: "
                                + (dr == null ? "无响应" : dr.getStringParam("error", "未知")));
                    }
                    return null;
                }

            case "sessions":
                msg.setAction("sessions").setParam("userId", userId);
                break;

            case "continue":
                msg.setAction("continue").setParam("userId", userId);
                if (parts.length > 1) msg.setParam(AI_P_SESSIONID, parts[1]);
                break;

            case "session":
                if (parts.length > 1) {
                    msg.setAction("session").setParam(AI_P_SESSIONID, parts[1])
                            .setParam("userId", userId);
                } else {
                    System.out.println("用法: /session <id>");
                    return null;
                }
                break;

            case "sessiondel":
            case "sd":
                if (parts.length < 2) {
                    System.out.println("用法: /sessiondel <会话ID>");
                    return null;
                }
                msg.setAction("deleteSession")
                        .setParam(AI_P_SESSIONID, parts[1])
                        .setParam("userId", userId);
                break;

            case "runstate":
            case "rs":
                // 只读诊断：会话运行态 + agent 侧 map 残留标志（验证 deleteSession 清理）
                if (parts.length < 2) {
                    System.out.println("用法: /runstate <会话ID>（别名 /rs；查 running 与 map 残留）");
                    return null;
                }
                msg.setAction("sessionRuntime").setParam(AI_P_SESSIONID, parts[1])
                        .setParam("userId", userId);
                break;

            case "agents":
                msg.setAction("agents");
                if (parts.length > 1) msg.setParam("filter", parts[1]);
                break;

            case "skills":
                msg.setAction("skills");
                if (parts.length > 1) msg.setParam("filter", parts[1]);
                break;

            case "install":
                if (parts.length < 2) {
                    System.out.println("用法: /install -s <skillDir> [家族名]");
                    System.out.println("      /install -a <name> [sameClassAs] [家族名]  (classRef默认aiagent)");
                    System.out.println("      /install -bs <name> <classFile> [家族名]");
                    return null;
                }
                msg.setAction("install");
                parseInstallUninstall(parts, msg);
                break;

            case "uninstall":
                if (parts.length < 2) {
                    System.out.println("用法: /uninstall -s <name> | -a <name> | -bs <name> [家族名]");
                    return null;
                }
                msg.setAction("uninstall");
                parseInstallUninstall(parts, msg);
                break;

            case "reload":
                if (parts.length < 2) {
                    System.out.println("用法: /reload -s <家族名> | -a <家族名> | -bs <家族名>");
                    return null;
                }
                msg.setAction("reload");
                parseInstallUninstall(parts, msg);
                break;

            case "reloadconfig":
            case "rcfg":
                if (parts.length < 2) {
                    msg.setAction("reloadableModules");   // 无参 = 列出可重载模块及实时状态
                    break;
                }
                msg.setAction("reloadModuleConfig")
                        .setParam("name", parts[1])
                        .setParam("userId", userId);
                break;

            case "audit":
                msg.setAction("audit");
                if (parts.length > 1) {
                    try {
                        msg.setParam("limit", Integer.parseInt(parts[1]));
                    } catch (NumberFormatException e) {
                        System.out.println("用法: /audit [条数]");
                        return null;
                    }
                }
                break;

            case "approve":
                // /approve approve:ID[:modifiedArgs] 或 /approve reject:ID:原因
                if (parts.length < 2) {
                    System.out.println("格式: /approve approve:ID | round:ID | session:ID | reject:ID:原因");
                    return null;
                }
                return parseApproveCommand(input);

            case "auto": {
                // /auto on|off|status —— 本会话全部工具免审批（= 通配授权 ruleId="*"）
                if (parts.length > 1 && ("on".equalsIgnoreCase(parts[1]) || "off".equalsIgnoreCase(parts[1]))) {
                    msg.setAction("auto").setParam("sub", parts[1].toLowerCase());
                } else if (parts.length == 1) {
                    msg.setAction("auto").setParam("sub", "status");
                } else {
                    System.out.println("用法: /auto on | /auto off | /auto（查看状态）");
                    return null;
                }
                msg.setParam(AI_P_SESSIONID, sessionId).setParam("userId", userId);
                break;
            }

            case "permissions": {
                // /permissions [-a] | revoke <规则>[:操作] [-s 会话] | grant <规则>[:操作] | clear
                String sub = "list";
                boolean all = false;
                String rule = "", op = "", targetSid = sessionId;
                for (int i = 1; i < parts.length; i++) {
                    String p = parts[i];
                    if ("-a".equals(p)) { all = true; }
                    else if ("-s".equals(p)) {
                        if (i + 1 >= parts.length) { System.out.println("-s 需要一个会话ID"); return null; }
                        targetSid = parts[++i];
                    }
                    else if ("list".equals(p) || "revoke".equals(p) || "grant".equals(p) || "clear".equals(p)) { sub = p; }
                    else if (!p.startsWith("-")) {
                        int c = p.indexOf(':');
                        if (c > 0) { rule = p.substring(0, c); op = p.substring(c + 1); }
                        else rule = p;
                    }
                }
                // sessionId 必须走 args（gate 侧读 args，缺了 clear 会报"缺少 sessionId"）
                msg.setAction("permissions").setParam("sub", sub).setParam("all", all)
                        .setParam("ruleId", rule).setParam("operation", op)
                        .setParam(AI_P_SESSIONID, targetSid).setParam("userId", userId);
                break;
            }

            case "eval":
                msg.setAction("eval");
                parseEvalCommand(parts, msg);
                break;

            case "test":
                msg.setAction("test");
                parseTestCommand(parts, msg);
                break;

            case "trace":
                // /trace —— 环节骨架；/trace llm —— 完整 LLM 链路；/trace replay <N> —— 从第 N 个环节断点重放
                if (parts.length > 1 && "replay".equalsIgnoreCase(parts[1])) {
                    if (parts.length < 3) {
                        System.out.println("用法: /trace replay <环节序号N>（N 为 /trace 表格的 # 列，先 /trace 查看）");
                        return null;
                    }
                    int idx;
                    try {
                        idx = Integer.parseInt(parts[2]);
                    } catch (NumberFormatException e) {
                        System.out.println("环节序号必须是数字: /trace replay <N>");
                        return null;
                    }
                    if (idx < 1) {
                        System.out.println("环节序号从 1 开始（/trace 表格的 # 列）");
                        return null;
                    }
                    return startTraceReplay(idx);
                }
                if (parts.length > 1 && "llm".equalsIgnoreCase(parts[1])) {
                    msg.setAction("traceLlm").setParam(AI_P_SESSIONID, sessionId)
                            .setParam("userId", userId);
                } else {
                    msg.setAction("trace").setParam(AI_P_SESSIONID, sessionId)
                            .setParam("userId", userId);
                }
                break;

            case "stats":
                // /stats —— Token 统计三段；/stats all —— 内存会话明细；/stats agent(s) —— 最后一轮各 agent 用量
                if (parts.length > 1 && "all".equalsIgnoreCase(parts[1])) {
                    msg.setAction("statsAll").setParam(AI_P_USERID, userId);
                } else if (parts.length > 1
                        && ("agent".equalsIgnoreCase(parts[1]) || "agents".equalsIgnoreCase(parts[1]))) {
                    msg.setAction("statsAgent").setParam(AI_P_SESSIONID, sessionId).setParam(AI_P_USERID, userId);
                } else if (parts.length > 1) {
                    System.out.println("未知子命令: /stats " + parts[1] + "（可用: /stats、/stats all、/stats agent）");
                    return null;
                } else {
                    msg.setAction("stats").setParam(AI_P_SESSIONID, sessionId).setParam(AI_P_USERID, userId);
                }
                break;

            case "mcp":
                msg = parseMcpCommand(parts);
                if (msg == null) return null;
                break;

            case "tasks":
                // /tasks —— 列表；/tasks stop|resume|delete <task_id> —— 管理
                if (parts.length > 1) {
                    msg.setAction("tasks").setParam("sub", parts[1].toLowerCase())
                            .setParam("task_id", parts.length > 2 ? parts[2] : "")
                            .setParam(AI_P_SESSIONID, sessionId).setParam(AI_P_USERID, userId);
                } else {
                    msg.setAction("tasks").setParam("sub", "list")
                            .setParam(AI_P_SESSIONID, sessionId).setParam(AI_P_USERID, userId);
                }
                break;

            case "wf":
            case "workflow": {
                // /wf list [模块] [status] | resume <threadId> [模块] | trace <threadId> [模块] [full] | abort <threadId> [模块]
                TLMsg wf = parseWorkflowCommand(parts, msg);
                if (wf == null) {
                    System.out.println("用法: /wf list [模块] [status] | /wf resume <threadId> [模块]"
                            + " | /wf trace <threadId> [模块] [full] | /wf abort <threadId> [模块]"
                            + " | /wf fork <threadId> [seq] [模块]");
                    System.out.println("      模块 = 工作流家族名（注册表恰好一个工作流时可省略，"
                            + "如 aiagent_master:poemWorkflow）");
                    return null;
                }
                wf.setSystemParam(AI_P_USERID, userId);
                msg = wf;
                break;
            }

            default:
                System.out.println("未知命令: /" + cmd);
                // 前缀匹配建议
                List<String> suggestions = new ArrayList<>();
                java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
                for (String c : commandCache.keySet()) {
                    if (c.toLowerCase().startsWith("/" + cmd) && seen.add(c)) {
                        suggestions.add(c);
                    }
                }
                if (!suggestions.isEmpty()) {
                    System.out.println("相近命令: " + String.join(", ", suggestions));
                }
                System.out.println("输入 /help 查看所有命令");
                return null;
        }
        return msg;
    }

    /**
     * /wf 子命令解析（包级可见供自测）：parts 为去掉首斜杠后的分词，parts[0]="wf"。
     * 返回 null 表示参数不足/未知子命令（调用方打印用法）。
     */
    static TLMsg parseWorkflowCommand(String[] parts, TLMsg msg) {
        if (parts == null || parts.length < 2) return null;
        String sub = parts[1].toLowerCase();
        switch (sub) {
            case "list":
                msg.setAction("workflow").setParam("sub", "list");
                if (parts.length > 2) msg.setParam("module", parts[2]);
                if (parts.length > 3) msg.setParam("status", parts[3]);
                return msg;
            case "resume":
            case "abort":
            case "approve":
            case "reject":
                if (parts.length < 3) return null;
                msg.setAction("workflow").setParam("sub", sub).setParam("threadId", parts[2]);
                if (parts.length > 3) msg.setParam("module", parts[3]);
                return msg;
            case "trace":
                if (parts.length < 3) return null;
                msg.setAction("workflow").setParam("sub", "trace").setParam("threadId", parts[2]);
                if (parts.length > 3) msg.setParam("module", parts[3]);
                if (parts.length > 4) {
                    String flag = parts[4];
                    msg.setParam("full", "full".equalsIgnoreCase(flag)
                            || "true".equalsIgnoreCase(flag));
                }
                return msg;
            case "fork": {
                // /wf fork <threadId> [seq] [模块]：seq 缺省=最后一份快照；分叉出新 run（INTERRUPTED）
                if (parts.length < 3) return null;
                msg.setAction("workflow").setParam("sub", "fork").setParam("threadId", parts[2]);
                int idx = 3;
                if (idx < parts.length && parts[idx].matches("\\d+")) {
                    try { msg.setParam("seq", Integer.parseInt(parts[idx])); }
                    catch (NumberFormatException ignored) { }
                    idx++;
                }
                if (idx < parts.length) msg.setParam("module", parts[idx]);
                return msg;
            }
            default:
                System.out.println("未知子命令: /wf " + sub
                        + "（可用: list | resume | approve | reject | trace | abort | fork）");
                return null;
        }
    }

    /**
     * /wf 结果渲染（包级可见供自测）：list=运行列表、trace=快照序列、resume/abort=结果摘要。
     */
    static String formatWorkflowCommand(String sub, String message, Object data) {
        StringBuilder sb = new StringBuilder();
        if ("list".equals(sub)) {
            if (!(data instanceof List) || ((List<?>) data).isEmpty()) {
                return "（无运行记录；检查该工作流是否配置 checkpointEnabled=true）\n";
            }
            if (message != null && !message.isEmpty()) sb.append(message).append('\n');
            sb.append("thread_id\tstatus\tseq\tupdated_at\tworkflow\n");
            for (Object o : (List<?>) data) {
                if (!(o instanceof Map)) continue;
                Map<?, ?> m = (Map<?, ?>) o;
                sb.append(valOf(m.get("thread_id"))).append('\t')
                        .append(valOf(m.get("status"))).append('\t')
                        .append(valOf(m.get("last_seq"))).append('\t')
                        .append(valOf(m.get("updated_at"))).append('\t')
                        .append(valOf(m.get("workflow_name"))).append('\n');
            }
            sb.append("（/wf resume <threadId> 恢复；/wf trace <threadId> 看快照序列）\n");
            return sb.toString();
        }
        if ("trace".equals(sub)) {
            if (!(data instanceof List) || ((List<?>) data).isEmpty()) {
                return "（无快照记录）\n";
            }
            if (message != null && !message.isEmpty()) sb.append(message).append('\n');
            sb.append("seq\treason\tnode\n");
            for (Object o : (List<?>) data) {
                if (!(o instanceof Map)) continue;
                Map<?, ?> m = (Map<?, ?>) o;
                sb.append(valOf(m.get("seq"))).append('\t')
                        .append(valOf(m.get("reason"))).append('\t')
                        .append(valOf(m.get("node_id"))).append('\n');
            }
            return sb.toString();
        }
        sb.append("✓ ").append(message == null ? "" : message).append('\n');
        if (data instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) data;
            Object ns = m.get("nodeStatus");
            if (ns instanceof Map && !((Map<?, ?>) ns).isEmpty()) {
                sb.append("节点状态: ");
                boolean first = true;
                for (Map.Entry<?, ?> e : ((Map<?, ?>) ns).entrySet()) {
                    if (!first) sb.append(", ");
                    sb.append(e.getKey()).append('=').append(e.getValue());
                    first = false;
                }
                sb.append('\n');
            }
            Object uncertain = m.get("uncertainNodes");
            if (uncertain instanceof List && !((List<?>) uncertain).isEmpty()) {
                sb.append("UNCERTAIN（将重跑，副作用可能重复）: ").append(uncertain).append('\n');
            }
        }
        return sb.toString();
    }

    private static String valOf(Object o) {
        return o == null ? "-" : String.valueOf(o);
    }

    /** 解析 install/uninstall/reload 的公共 flag 参数 */
    /** 解析 install/uninstall/reload 的公共参数。
     *  -s: name [targetAgent]
     *  -a: name [classRef] [targetAgent]   classRef 默认 "aiagent"，含 "." 的 arg 视为 classRef
     *  -bs: name [classFile] [targetAgent]  classFile 默认需要显式指定
     */
    private void parseInstallUninstall(String[] parts, TLMsg msg) {
        String flag = parts[1];
        switch (flag) {
            case "-s":
                msg.setParam("type", "skill");
                if (parts.length > 2) msg.setParam("name", parts[2]);
                if (parts.length > 3) msg.setParam("targetAgent", parts[3]);
                break;
            case "-a": {
                msg.setParam("type", "agent");
                if (parts.length < 3) break;
                msg.setParam("name", parts[2]);
                // 智能解析剩余参数：含 "." 的是 classRef，否则是 targetAgent
                String classRef = "aiagent";  // 默认 sameClassAs 为 aiagent 基类
                String targetAgent = null;
                for (int i = 3; i < parts.length; i++) {
                    if (parts[i].contains(".")) {
                        classRef = parts[i];
                    } else {
                        targetAgent = parts[i];
                    }
                }
                msg.setParam("classRef", classRef);
                if (targetAgent != null) msg.setParam("targetAgent", targetAgent);
                break;
            }
            case "-bs": {
                msg.setParam("type", "baseSkill");
                if (parts.length < 3) break;
                msg.setParam("name", parts[2]);
                // 同 -a：含 "." 是 classFile，否则是 targetAgent
                String classFile = null;
                String targetAgent = null;
                for (int i = 3; i < parts.length; i++) {
                    if (parts[i].contains(".")) {
                        classFile = parts[i];
                    } else {
                        targetAgent = parts[i];
                    }
                }
                if (classFile != null) msg.setParam("classFile", classFile);
                if (targetAgent != null) msg.setParam("targetAgent", targetAgent);
                break;
            }
            default:
                System.out.println("未知flag: " + flag + "，可用: -s (Skill), -a (Agent), -bs (BaseSkill)");
                break;
        }
    }

    /** 解析 /approve approve:ID[:jsonArgs] 或 /approve reject:ID:原因 */
    private TLMsg parseApproveCommand(String input) {
        String payload = input.substring("/approve".length()).trim();
        if (payload.isEmpty()) return null;

        TLMsg msg = createMsg().setAction("approve");
        // 审批归属校验：把控制台登录用户作为 actor 带给 gate（与 webui/service 同口径）
        if (userId != null && !userId.isEmpty()) {
            msg.setParam("userId", userId).setSystemParam("userId", userId);
        }

        // round:ID / session:ID —— 批准并把同规则免审授权扩到本轮/本会话（可带 :jsonArgs 修改参数）
        if (payload.startsWith("round:") || payload.startsWith("session:")) {
            boolean isRound = payload.startsWith("round:");
            String[] subParts = payload.substring(payload.indexOf(':') + 1).split(":", 2);
            msg.setParam("subAction", "approve");
            msg.setParam("approvalId", subParts[0].trim());
            msg.setParam("approvalScope", isRound ? "round" : "session");
            // 注意：gate 侧"非 once + 改参数"会被拒绝（授权只记规则+操作）——
            // 这里仍保留解析以统一四形态输入，错误信息由 gate 回传
            if (subParts.length > 1 && !subParts[1].trim().isEmpty()) {
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> modifiedArgs = new com.google.gson.Gson().fromJson(subParts[1].trim(), Map.class);
                    msg.setParam("approvalModifiedArguments", modifiedArgs);
                } catch (Exception ignored) {}
            }
            return msg;
        }

        if (payload.startsWith("approve:")) {
            String[] subParts = payload.substring("approve:".length()).split(":", 2);
            msg.setParam("subAction", "approve");
            msg.setParam("approvalId", subParts[0].trim());
            if (subParts.length > 1 && !subParts[1].trim().isEmpty()) {
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> modifiedArgs = new com.google.gson.Gson().fromJson(subParts[1].trim(), Map.class);
                    msg.setParam("approvalModifiedArguments", modifiedArgs);
                } catch (Exception ignored) {}
            }
        } else if (payload.startsWith("reject:")) {
            String[] subParts = payload.substring("reject:".length()).split(":", 2);
            msg.setParam("subAction", "reject");
            msg.setParam("approvalId", subParts[0].trim());
            msg.setParam("reason", subParts.length > 1 ? subParts[1].trim() : "用户拒绝");
        } else {
            System.out.println("未知审批操作: " + payload
                    + "  (可用: approve:ID, round:ID, session:ID, reject:ID:原因)");
            return null;
        }
        return msg;
    }

    /** 解析 /eval suite|list|quick|run <id>|cascade [agent] */
    private void parseEvalCommand(String[] parts, TLMsg msg) {
        if (parts.length < 2) {
            msg.setParam("subAction", "help");
            return;
        }
        switch (parts[1]) {
            case "suite":
                msg.setParam("subAction", "suite");
                break;
            case "list":
                msg.setParam("subAction", "list");
                break;
            case "quick":
                msg.setParam("subAction", "quick");
                break;
            case "run":
                msg.setParam("subAction", "run");
                if (parts.length > 2) msg.setParam("caseId", parts[2]);
                break;
            case "cascade":
                msg.setParam("subAction", "cascade");
                if (parts.length > 2) msg.setParam("agent", parts[2]);
                break;
            case "gen":
                // /eval gen <agent> [要求描述]
                msg.setParam("subAction", "gen");
                if (parts.length >= 3) msg.setParam("agent", parts[2]);
                if (parts.length >= 4) msg.setParam("requirement", String.join(" ",
                        java.util.Arrays.copyOfRange(parts, 3, parts.length)));
                break;
            default:
                System.out.println("用法: /eval suite|list|quick|run <id>|cascade [agent]|gen <agent> [要求]");
                break;
        }
    }

    /**
     * 解析 /test 命令：/test [agent] [list|<用例名>]，空参数运行全部。
     * 不带 caseName 时 agentService 端运行 runAllTests。
     */
    private void parseTestCommand(String[] parts, TLMsg msg) {
        String arg = null;
        if (parts.length > 1) {
            arg = parts[1].toLowerCase();
            // /test agent <用例名> 与 /test <用例名> 等价
            if ("agent".equals(arg) && parts.length > 2) arg = parts[2].toLowerCase();
        }
        if (arg != null && !"agent".equals(arg)) msg.setParam("caseName", arg);
    }

    /**
     * 解析 /mcp 命令。
     * /mcp search [keyword]
     * /mcp install &lt;package&gt; [agentName] [--args ...]
     * /mcp list
     * /mcp remove &lt;name&gt;
     */
    private TLMsg parseMcpCommand(String[] parts) {
        TLMsg msg = createMsg();
        if (parts.length < 2) {
            System.out.println("MCP 服务器市场 — 搜索、安装、管理 MCP 工具包");
            System.out.println();
            System.out.println("  /mcp search [keyword]   搜索 MCP 服务器（空参数列出全部精选）");
            System.out.println("  /mcp info <package>     查看包详细信息（功能说明、工具列表、主页等）");
            System.out.println("  /mcp install <package> [name] [--args ...]  安装 MCP 服务器为子 Agent");
            System.out.println("  /mcp list               列出已安装的 MCP Agent 及其状态");
            System.out.println("  /mcp remove <name>      卸载 MCP Agent");
            System.out.println();
            System.out.println("  示例:");
            System.out.println("    /mcp search filesystem         # 搜索文件系统相关 MCP");
            System.out.println("    /mcp info @modelcontextprotocol/server-filesystem  # 查看这个包有什么工具");
            System.out.println("    /mcp install @modelcontextprotocol/server-filesystem  # 安装（自动命名）");
            System.out.println("    /mcp install mcp-server-fetch myFetch  # 安装并指定 Agent 名称");
            System.out.println("    /mcp list                      # 看看装了哪些");
            System.out.println("    /mcp remove filesystemMcp      # 卸载");
            return null;
        }
        String subCmd = parts[1].toLowerCase();
        switch (subCmd) {
            case "search":
                msg.setAction(MCP_SEARCH);
                if (parts.length > 2) msg.setParam(AI_P_MCPKEYWORD, parts[2]);
                break;
            case "install":
                if (parts.length < 3) {
                    System.out.println("用法: /mcp install <package> [agentName] [--args ...]");
                    return null;
                }
                msg.setAction(MCP_INSTALL);
                parseMcpInstall(parts, msg);
                break;
            case "list":
                msg.setAction(MCP_LIST);
                break;
            case "remove":
                msg.setAction(MCP_REMOVE);
                if (parts.length > 2) msg.setParam(AI_P_AGENTNAME, parts[2]);
                break;
            case "info":
                if (parts.length < 3) {
                    System.out.println("用法: /mcp info <package>");
                    return null;
                }
                msg.setAction(MCP_INFO);
                msg.setParam(AI_P_MCPPACKAGE, parts[2]);
                break;
            default:
                System.out.println("未知 mcp 子命令: " + subCmd);
                System.out.println("可用: search, install, list, remove, info");
                return null;
        }
        return msg;
    }

    /**
     * 解析 /mcp install &lt;package&gt; [agentName] [--args arg1 arg2 ...]
     */
    private void parseMcpInstall(String[] parts, TLMsg msg) {
        msg.setParam(AI_P_MCPPACKAGE, parts[2]);
        int argsFlagIdx = -1;
        for (int i = 3; i < parts.length; i++) {
            if ("--args".equals(parts[i])) {
                argsFlagIdx = i;
                break;
            }
            // 第一个非 flag 参数作为 agentName
            if (!parts[i].startsWith("-") && i == 3) {
                msg.setParam(AI_P_AGENTNAME, parts[i]);
            }
        }
        if (argsFlagIdx >= 0 && argsFlagIdx + 1 < parts.length) {
            StringBuilder extra = new StringBuilder();
            for (int i = argsFlagIdx + 1; i < parts.length; i++) {
                if (extra.length() > 0) extra.append(" ");
                extra.append(parts[i]);
            }
            msg.setParam(AI_P_MCPEXTRAARGS, extra.toString());
        }
    }

    /** 发送命令到 agentService 并打印结果 */
    private void executeServiceCommand(TLMsg msg) {
        if (msg == null) return;
        // 命令执行前的运行提示（/test /eval 等可能耗时）
        System.out.println("⏳ 执行中...");
        System.out.flush();

        // 特殊处理：/resume（无断点，回退到恢复最近会话）
        if ("resume".equals(msg.getAction()) && pendingCheckpointSessionId == null) {
            // 无断点：恢复最近已完成的会话。
            // 必须带 userId：/continue 路径会读它定位用户会话，漏传会落到空用户/默认目录
            TLMsg result = putSafe(serviceModule, createMsg().setAction("continue")
                    .setParam("userId", userId));
            if (result != null && result.parseBoolean("success", false)) {
                @SuppressWarnings("unchecked")
                Map<String, Object> data = (Map<String, Object>) result.getParam("data");
                if (data != null) {
                    String targetId = (String) data.get("sessionId");
                    int count = data.get("count") instanceof Integer ? (Integer) data.get("count") : 0;
                    switchSession(targetId);
                    System.out.println("✓ 会话 " + sessionId + " 已恢复 (" + count + " 条):");
                    // 打印历史
                    @SuppressWarnings("unchecked")
                    List<?> history = (List<?>) data.get("history");
                    if (history != null) {
                        for (Object h : history) {
                            if (h instanceof TLConversationHistory) {
                                TLConversationHistory ch = (TLConversationHistory) h;
                                String role = ch.getRole().name().toLowerCase();
                                String content = ch.getContent();
                                if (!"system".equals(role) && content != null) {
                                    System.out.println((role.equals("user") ? "你" : "AI") + " > " + content);
                                }
                            }
                        }
                    }
                    return;
                }
            }
            System.out.println("✗ 没有可恢复的之前会话");
            return;
        }

        TLMsg result = putSafe(serviceModule, msg);

        if (result == null) {
            System.out.println("✗ agentService 无响应");
            return;
        }

        boolean success = result.parseBoolean("success", false);
        String message = result.getStringParam("message", "");
        String error = result.getStringParam("error", null);

        if (success) {
            Object data = result.getParam("data");

            // 根据 action 类型格式化输出
            switch (msg.getAction()) {
                case "stopChat":
                    System.out.println("✓ " + message);
                    break;
                case "clear":
                    System.out.println("✓ 上下文已清除");
                    break;
                case "agents":
                case "skills":
                    printModuleList(data, msg.getAction());
                    break;
                case "trace":
                case "traceLlm":
                    // 结构化 StageRecord 列表，UI 层渲染表格（traceLlm 额外展示 payload 分块）
                    System.out.println(message);
                    if (data instanceof List) {
                        printTraceTable((List<?>) data, "traceLlm".equals(msg.getAction()));
                    }
                    break;
                case "stats":
                case "statsAll":
                case "statsAgent":
                    if (data instanceof List) {
                        for (Object l : (List<?>) data) System.out.println(l);
                    } else {
                        System.out.println("✓ " + message);
                    }
                    break;
                case "tasks":
                    printTaskList(data, message);
                    break;
                case "workflow":
                    System.out.print(formatWorkflowCommand(
                            msg.getStringParam("sub", ""), message, data));
                    break;
                case "sessions":
                    printSessionList(data);
                    break;
                case "sessionRuntime":
                    System.out.println(message);
                    if (data instanceof Map) {
                        for (Map.Entry<?, ?> e : ((Map<?, ?>) data).entrySet())
                            System.out.println("  " + e.getKey() + " = " + e.getValue());
                    }
                    break;
                case "continue":
                    printContinueResult(data);
                    break;
                case "session":
                    String newId = data instanceof String ? (String) data : null;
                    if (newId != null) {
                        switchSession(newId);
                        System.out.println("✓ 会话ID切换为: " + sessionId);
                    }
                    break;
                case "approve": {
                    System.out.println("✓ " + message);
                    // 断点态审批（deferred）：决策已记入审批模块，但原等待线程已释放，不会自动生效——
                    // 把服务回带的 sessionId 重新挂为待恢复断点，随后的 /resume 才会走"断点恢复"分支
                    // （chat resume=true 写回决策后续跑），而不是回退成"恢复最近会话"
                    if (result.parseBoolean(AI_P_APPROVAL_DEFERRED, false)) {
                        String deferSid = result.getStringParam("sessionId", "");
                        if (!deferSid.isEmpty()) {
                            pendingCheckpointSessionId = deferSid;
                            pendingCheckpointUserMessage = "";   // 留空：服务侧用断点轮原话兜底（TLAgentService.doChat 空 userMessage 回填）
                            pendingCheckpointState = SESSION_STATE_PENDING_APPROVAL;   // /discard 需走 abandonApproval 撤销审批
                            System.out.println("⏳ 该审批处于断点态：输入 /resume 继续执行本轮（会话 " + deferSid + "）");
                        }
                    }
                    break;
                }
                case "auto": {
                    System.out.println(message);
                    // data{on} 驱动提示符的 [自动] 标记（服务端为唯一事实源，本地只镜像显示）
                    Object onObj = data instanceof Map ? ((Map<?, ?>) data).get("on") : null;
                    autoRunOn = Boolean.TRUE.equals(onObj);
                    break;
                }
                case "permissions": {
                    System.out.println(message);
                    // 变更类操作（revoke/grant/clear）可能移除"自动运行"通配授权 → 保守复位提示符标记；
                    // 已知不同步场景：控制台重启、另一控制台/webui 改同会话（见 autoRunOn 字段注释）
                    String sub = msg.getStringParam("sub", "list");
                    if (!"list".equals(sub)) autoRunOn = false;
                    if (data instanceof List && !((List<?>) data).isEmpty()) printGrantList((List<?>) data);
                    break;
                }
                case "eval":
                    printEvalResult(data);
                    break;
                case "test":
                    printTestResult(data);
                    break;
                case "param":
                    System.out.println(message);
                    if (data instanceof Map) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> params = (Map<String, Object>) data;
                        if (params.isEmpty()) {
                            System.out.println("  (无参数)");
                        } else {
                            for (Map.Entry<String, Object> e : params.entrySet()) {
                                System.out.println("  " + e.getKey() + " = " + e.getValue());
                            }
                        }
                    }
                    break;
                case "install":
                case "uninstall":
                case "reload":
                case "reloadModuleConfig":
                    System.out.println("✓ " + message);
                    break;
                case "reloadableModules":
                    System.out.println(message);
                    break;
                case "configView":
                case "paramsView":
                    System.out.println(message);
                    break;
                case "mcpSearch":
                    printMcpSearchResult(data, message);
                    break;
                case "mcpList":
                    printMcpListResult(data, message);
                    break;
                case "mcpInfo":
                    printMcpInfoResult(data, message);
                    break;
                case "mcpInstall":
                case "mcpRemove":
                    System.out.println("✓ " + message);
                    break;
                case "audit":
                    System.out.println(message);
                    break;
                default:
                    System.out.println("✓ " + message);
                    break;
            }
        } else {
            System.out.println("✗ " + (error != null ? error : message));
        }
    }

    private static String valueOfParam(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    @SuppressWarnings("unchecked")
    private void printModuleList(Object data, String type) {
        String label = "agents".equals(type) ? "Agent" : "Skill";
        if (!(data instanceof List)) return;
        List<?> rawList = (List<?>) data;
        if (rawList.isEmpty()) { System.out.println("(" + label + " 0)"); return; }
        System.out.println(label + " (" + rawList.size() + "):");

        // 兼容两种格式: agent的 {name, description} 和 registry的 {key, instance}
        Object first = rawList.get(0);
        if (first instanceof Map && ((Map<?, ?>) first).containsKey("name")) {
            // agent skill 格式
            for (Object obj : rawList) {
                Map<String, Object> m = (Map<String, Object>) obj;
                String name = m.get("name") == null ? "?" : String.valueOf(m.get("name"));
                String display = valueOfParam(m.get(MODULE_P_DISPLAYNAME));
                String summary = valueOfParam(m.get(MODULE_P_SUMMARY));
                String lineLabel = display.isEmpty() || display.equals(name)
                        ? name : display + "（" + name + "）";
                System.out.println("  - " + lineLabel + ": "
                        + (summary.isEmpty() ? m.getOrDefault("description", "") : summary));
            }
        } else {
            // registry 格式
            for (Object obj : rawList) {
                Map<String, Object> m = (Map<String, Object>) obj;
                String key = (String) m.get(REGISTRY_P_KEY);
                String clazz = m.get(INSTANCE) != null ? m.get(INSTANCE).getClass().getSimpleName() : "?";
                String display = valueOfParam(m.get(MODULE_P_DISPLAYNAME));
                String summary = valueOfParam(m.get(MODULE_P_SUMMARY));
                String prefix = !display.isEmpty() && !display.equals(key) ? display + "  " : "";
                System.out.println("  " + prefix + key + "  [" + clazz + "]"
                        + (summary.isEmpty() ? "" : "  — " + summary));
            }
        }
    }

    /** 打印 MCP 搜索结果 */
    @SuppressWarnings("unchecked")
    private void printMcpSearchResult(Object data, String message) {
        System.out.println(message);
        if (!(data instanceof List)) return;
        List<?> list = (List<?>) data;
        if (list.isEmpty()) { System.out.println("  (无结果)"); return; }
        System.out.println("─".repeat(60));
        int idx = 1;
        for (Object obj : list) {
            if (!(obj instanceof Map)) continue;
            Map<String, Object> item = (Map<String, Object>) obj;
            String pkg = (String) item.get("package");
            String name = (String) item.get("name");
            String desc = (String) item.get("description");
            String cat = (String) item.get("category");
            String runtime = (String) item.get("runtime");
            String installCmd = (String) item.get("installCmd");
            String env = (String) item.get("env");

            System.out.printf("  %d. %s  [%s/%s]%n", idx++, name, runtime, cat);
            if (desc != null && !desc.isEmpty()) {
                System.out.println("     " + desc);
            }
            System.out.println("     包: " + pkg + "    安装: " + installCmd);
            if (env != null) {
                System.out.println("     环境变量: " + env);
            }
        }
        System.out.println("─".repeat(60));
        System.out.println("  使用 /mcp info <package> 查看详细功能说明");
    }

    /** 打印 MCP 包详情 */
    @SuppressWarnings("unchecked")
    private void printMcpInfoResult(Object data, String message) {
        if (!(data instanceof Map)) {
            System.out.println(message);
            return;
        }
        Map<String, Object> info = (Map<String, Object>) data;
        if (message != null && !message.isEmpty()) {
            System.out.println(message);
        }
        System.out.println("─".repeat(60));
        System.out.printf("  %s%n", info.getOrDefault("name", info.get("package")));
        System.out.printf("  包: %s%n", info.get("package"));
        if (info.containsKey("version")) {
            System.out.printf("  版本: %s%n", info.get("version"));
        }
        System.out.printf("  运行时: %s / %s%n",
                info.getOrDefault("runtime", "?"),
                info.getOrDefault("command", "?"));
        System.out.println();

        // 详细描述（可能多行）
        String desc = (String) info.get("description");
        if (desc != null && !desc.isEmpty()) {
            System.out.println("  【功能说明】");
            for (String line : desc.split("\n")) {
                System.out.println("  " + line);
            }
            System.out.println();
        }

        // 关键词
        String keywords = (String) info.get("keywords");
        if (keywords != null && !keywords.isEmpty()) {
            System.out.printf("  关键词: %s%n", keywords);
        }

        // 工具列表
        String tools = (String) info.get("tools");
        if (tools != null && !tools.isEmpty()) {
            System.out.println("  【主要工具】");
            for (String line : tools.split("\n")) {
                System.out.println("    " + line);
            }
        }

        // 链接
        if (info.containsKey("homepage")) {
            System.out.printf("  主页: %s%n", info.get("homepage"));
        }
        if (info.containsKey("repository")) {
            System.out.printf("  仓库: %s%n", info.get("repository"));
        }

        // 环境变量
        if (info.containsKey("env")) {
            System.out.printf("  环境变量: %s%n", info.get("env"));
        }
        System.out.println("─".repeat(60));
    }

    /** 打印已安装 MCP Agent 列表 */
    @SuppressWarnings("unchecked")
    private void printMcpListResult(Object data, String message) {
        System.out.println(message);
        if (!(data instanceof List)) return;
        List<?> list = (List<?>) data;
        if (list.isEmpty()) { System.out.println("  (无已安装的 MCP Agent)"); return; }
        for (Object obj : list) {
            if (!(obj instanceof Map)) continue;
            Map<String, Object> item = (Map<String, Object>) obj;
            // 展示 familyName 而非短名，让用户能区分不同父 Agent 下的同名 MCP
            String displayName = (String) item.getOrDefault("familyName", item.get("name"));
            boolean initialized = item.get("initialized") instanceof Boolean
                    && (boolean) item.get("initialized");
            System.out.printf("  %s  [%s]  %s%n",
                    displayName,
                    initialized ? "OK" : "--",
                    item.get("description"));
        }
    }

    @SuppressWarnings("unchecked")
    private void printSessionList(Object data) {
        if (!(data instanceof List)) { System.out.println("（无历史会话）"); return; }
        List<?> sessions = (List<?>) data;
        if (sessions.isEmpty()) { System.out.println("（无历史会话）"); return; }
        java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm");
        System.out.println();
        int i = 1;
        for (Object obj : sessions) {
            Map<String, Object> s = (Map<String, Object>) obj;
            String sid = s.get("sessionId") != null ? s.get("sessionId").toString() : "?";
            String agent = s.get("agentName") != null ? s.get("agentName").toString() : "";
            String state = s.get("state") != null ? s.get("state").toString() : "?";
            String userMsg = s.get("userMessage") != null ? s.get("userMessage").toString() : "";
            long savedAt = 0;
            if (s.get("savedAt") instanceof Long) savedAt = (Long) s.get("savedAt");
            int count = 0;
            if (s.get("count") instanceof Integer) count = (Integer) s.get("count");
            String timeStr = savedAt > 0 ? sdf.format(new java.util.Date(savedAt)) : "未知";
            String preview = userMsg.length() > 40 ? userMsg.substring(0, 40) + "..." : userMsg;
            String marker = sid.equals(sessionId) ? " ← 当前" : "";
            String stateTag = "completed".equals(state) ? "" : " [" + state + "]";
            String agentTag = !agent.isEmpty() ? " [" + agent + "]" : "";
            System.out.println("  " + i + ". " + sid + agentTag + "  " + timeStr + "  \"" + preview
                    + "\"  " + count + "条" + stateTag + marker);
            i++;
        }
        System.out.println();
        System.out.println("使用 /continue <id> 继续某个会话，或 /continue 恢复最近会话");
    }

    /** /permissions 列表渲染：范围/规则/操作/会话/时间 + 可复制 revoke 命令 */
    @SuppressWarnings("unchecked")
    private void printGrantList(List<?> data) {
        if (data.isEmpty()) { System.out.println("  (无授权)"); return; }
        java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("MM-dd HH:mm");
        int i = 1;
        for (Object o : data) {
            if (!(o instanceof Map)) continue;
            Map<String, Object> g = (Map<String, Object>) o;
            String scope = "session".equals(String.valueOf(g.get("scope"))) ? "本会话" : "本轮";
            long ts = g.get("grantedAt") instanceof Number ? ((Number) g.get("grantedAt")).longValue() : 0L;
            String time = ts > 0 ? sdf.format(new java.util.Date(ts)) : "未知";
            // 注意 String.valueOf(null)="null" 会污染可复制的 revoke 命令，先归一空串
            String rule = g.get("ruleId") == null ? "" : String.valueOf(g.get("ruleId"));
            String op = g.get("operation") == null ? "" : String.valueOf(g.get("operation"));
            System.out.println("  " + (i++) + ". [" + scope + "] " + g.get("display")
                    + "  session=" + g.get("sessionId") + "  " + time);
            if ("*".equals(rule)) {
                System.out.println("     关闭: /auto off");
            } else {
                System.out.println("     revoke: /permissions revoke " + rule
                        + (op.isEmpty() || "*".equals(op) ? "" : ":" + op)
                        + " -s " + g.get("sessionId"));
            }
        }
    }

    /** /tasks 列表渲染（data = 结构化任务 List；head 为服务层给的表头/提示文本） */
    @SuppressWarnings("unchecked")
    private void printTaskList(Object data, String head) {
        if (head != null && !head.isEmpty()) System.out.println(head);
        if (!(data instanceof List)) return;
        List<?> tasks = (List<?>) data;
        if (tasks.isEmpty()) return;
        int i = 1;
        for (Object obj : tasks) {
            if (!(obj instanceof Map)) continue;
            Map<String, Object> t = (Map<String, Object>) obj;
            String id = t.get("taskId") != null ? t.get("taskId").toString() : "?";
            String status = t.get("status") != null ? t.get("status").toString() : "?";
            String schedule = t.get("schedule") != null ? t.get("schedule").toString() : "";
            String type = t.get("type") != null ? t.get("type").toString() : "";
            String content = t.get("content") != null ? t.get("content").toString() : "";
            String next = t.get("nextDatetime") != null ? t.get("nextDatetime").toString() : null;
            Object cnt = t.get("executedCount");
            System.out.println("  " + i + ". " + id + "  [" + status + "]  " + schedule
                    + "  已执行 " + (cnt == null ? "0" : cnt) + " 次");
            System.out.println("     " + ("agent".equals(type) ? "prompt: " : "message: ") + content
                    + (next == null ? "" : "  下次 " + next));
            i++;
        }
        System.out.println("使用 /tasks stop|resume|delete <task_id> 管理任务");
    }

    @SuppressWarnings("unchecked")
    private void printContinueResult(Object data) {
        if (!(data instanceof Map)) return;
        Map<String, Object> d = (Map<String, Object>) data;
        String targetId = (String) d.get("sessionId");
        int count = d.get("count") instanceof Integer ? (Integer) d.get("count") : 0;
        switchSession(targetId);
        System.out.println("✓ 已恢复会话 " + targetId + " (" + count + " 条历史)，继续聊吧");
        List<?> history = (List<?>) d.get("history");
        if (history != null) {
            for (Object h : history) {
                if (h instanceof TLConversationHistory) {
                    TLConversationHistory ch = (TLConversationHistory) h;
                    String role = ch.getRole().name().toLowerCase();
                    String content = ch.getContent();
                    if (!"system".equals(role) && content != null) {
                        System.out.println((role.equals("user") ? "你" : "AI") + " > " + content);
                    }
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void printEvalResult(Object data) {
        // /eval list 返回的是用例清单数组（不是 Map），直接逐行打
        if (data instanceof List) {
            for (Object line : (List<Object>) data) System.out.println("  " + line);
            return;
        }
        if (!(data instanceof Map)) return;
        Map<String, Object> d = (Map<String, Object>) data;
        Object passed = d.get("passed");
        Object total = d.get("total");
        Object passRate = d.get("passRate");
        String reportPath = (String) d.get("reportPath");
        System.out.println("✓ 评测完成: " + passed + "/" + total + " 通过"
                + (passRate instanceof Double ? String.format(" (%.1f%%)", (Double) passRate * 100) : ""));
        if (reportPath != null && !reportPath.isEmpty()) {
            // 给人看的是同名 .md（JSON 那份是给机器读的）；万一 .md 没生成出来，仍指回 JSON
            String md = reportPath.endsWith(".json")
                    ? reportPath.substring(0, reportPath.length() - ".json".length()) + ".md"
                    : reportPath;
            System.out.println("  报告: " + (new java.io.File(md).exists() ? md : reportPath));
        }
        // /eval gen 的额外交代：生成了哪个文件、依据什么能力点出的题、又把哪些条目丢了
        Object caseFile = d.get("caseFile");
        if (caseFile != null && !String.valueOf(caseFile).isEmpty()) {
            System.out.println("  生成用例: " + caseFile + "（" + d.get("caseCount") + " 条）");
        }
        Object analysis = d.get("analysis");
        if (analysis != null && !String.valueOf(analysis).isEmpty()) {
            System.out.println("  生成依据（能力点清单）:");
            for (String line : String.valueOf(analysis).split("\n")) {
                if (!line.trim().isEmpty()) System.out.println("    " + line.trim());
            }
        }
        Object dropped = d.get("dropped");
        if (dropped instanceof List && !((List<?>) dropped).isEmpty()) {
            System.out.println("  丢弃 " + ((List<?>) dropped).size() + " 条:");
            for (Object x : (List<?>) dropped) System.out.println("    - " + x);
        }
        printBaseline(d);
        printGate(d);
    }

    /** 基线对比一行：让"新挂了哪几条"直接显示出来，而不是只知道通过率变低了 */
    @SuppressWarnings("unchecked")
    private void printBaseline(Map<String, Object> d) {
        // Boolean true 与字符串 "true" 都认（走 webui 的 JSON 通道时类型会变）
        if (!"true".equals(String.valueOf(d.get("baselineFound")))) {
            System.out.println("  基线: 未找到历史报告，本次无基准可比");
            return;
        }
        System.out.println("  基线: " + d.get("baselineFile")
                + " | 可比 " + d.get("baselineCompared") + " 条"
                + " | 回归 " + d.get("regressionCount")
                + " | 改善 " + d.get("improvementCount"));
        Object regressions = d.get("regressions");
        if (regressions instanceof List) {
            for (Object r : (List<Object>) regressions) System.out.println("    [回归] " + r);
        }
    }

    /** 门禁一行：只有配了门禁才打印（默认没配时不必每次刷屏） */
    @SuppressWarnings("unchecked")
    private void printGate(Map<String, Object> d) {
        if (!"true".equals(String.valueOf(d.get("gateEnabled")))) return;
        if ("true".equals(String.valueOf(d.get("gatePassed")))) {
            System.out.println("  门禁: 通过");
            return;
        }
        System.out.println("  门禁: 不通过");
        Object failures = d.get("gateFailures");
        if (failures instanceof List) {
            for (Object f : (List<Object>) failures) System.out.println("    - " + f);
        }
    }

    /** 打印 /test 结果：list 为 List<String>，运行为 {passed, failed, total, skipped, skippedCases} */
    @SuppressWarnings("unchecked")
    private void printTestResult(Object data) {
        if (data instanceof List) {
            List<String> cases = (List<String>) data;
            System.out.println("可用测试用例 (" + cases.size() + "):");
            for (String c : cases) System.out.println("  " + c);
        } else if (data instanceof Map) {
            Map<String, Object> r = (Map<String, Object>) data;
            Object passed = r.get("passed");
            Object failed = r.get("failed");
            Object total = r.get("total");
            // 跳过的用例不在 passed/total 里，不写出来就成了"没配"静默消失
            Object skipped = r.get("skipped");
            String skipNote = "";
            if (skipped instanceof Number && ((Number) skipped).intValue() > 0) {
                Object cases = r.get("skippedCases");
                skipNote = "，跳过 " + skipped
                        + (cases instanceof List && !((List<?>) cases).isEmpty()
                                ? "（" + String.join("、", (List<String>) cases) + "）" : "");
            }
            System.out.println("✓ 测试完成: " + passed + "/" + total + " 通过"
                    + ((failed instanceof Integer && (Integer) failed > 0) ? "，失败 " + failed : "")
                    + skipNote);
        }
    }

    // ======================== ESC / 暂停 / 中断 ========================

    /** ESC 三段式（主线程） */
    private void handleStopSignal() {
        if (!busy) return;
        long now = System.currentTimeMillis();
        if (!paused) {
            stopThinking();
            if (currentTask != null) currentTask.pauseTask();
            paused = true;
            lastEscTime = now;
            System.out.println();
            System.out.print("⏸ 已暂停（再按 ESC 恢复，连按两下中断）");
            System.out.flush();
        } else if (now - lastEscTime <= DOUBLE_ESC_WINDOW) {
            stopThinking();
            paused = false;
            if (currentTask != null) currentTask.cancelTask();
            stopChat();
            drainInput = true;
        } else {
            if (currentTask != null) currentTask.resumeTask();
            paused = false;
            System.out.println();
            System.out.print("▶ 已恢复");
            System.out.flush();
        }
    }

    private void sendStopSignal() {
        offer(new ConsoleEvent(EventType.STOP, null, null));
    }

    /** Ctrl+C（信号路径，主线程执行）：清当前输入行 + 运行中则中断对话（同 /stop）；应用不退出（退回外壳走 /quit） */
    private void handleInterruptRequest() {
        clearLineRequested = true;      // 读线程下一次读到输入时先清空编辑中的行
        if (busy) {
            handleInput("/stop");       // 走既有 /stop 分支（含暂停态清理与状态复位）
        } else {
            System.out.print("\r\033[K");
            System.out.println("（Ctrl+C 中断，不再退出应用；退回外壳用 /quit，停应用用 /shutdown）");
            printPrompt();
            System.out.flush();
        }
    }

    // ======================== Chat 交互 ========================

    /** 异步提交 chat */
    /** /trace replay <N>：从最新一轮第 N 个环节断点重放（异步执行，结果经 onChatDone 渲染） */
    private TLMsg startTraceReplay(int idx) {
        if (busy) {
            System.out.println("⏳ 运行中，请等待当前任务完成");
            return null;
        }
        busy = true;
        currentStart = System.currentTimeMillis();
        IObject target = (IObject) getModule(serviceModule);
        if (target == null) {
            System.out.println("✗ 找不到 agentService 模块");
            busy = false;
            return null;
        }
        System.out.println("✓ 正在从环节 " + idx + " 重放...");
        TLMsg m = createMsg()
                .setAction("traceReplay")
                .setParam(AI_P_SESSIONID, sessionId)
                .setParam("userId", userId)
                .setParam("index", idx);
        m.setSystemParam(TASKRESULTFOR, this);
        m.setSystemParam(TASKRESULTACTION, "onChatDone");
        ThreadTask task = submitTask(target, m);
        if (task == null) {
            busy = false;
            return null;
        }
        currentTask = task;
        // 等待期间显示思考动画（结果到达时 stopThinking 清行）
        startThinking("AI >");
        return null;
    }

    private void submitChat(String input) {
        TLMsg msg;
        if (streamMode) {
            System.out.print("AI > ");
            System.out.flush();
            msg = createMsg().setAction("chatStream")
                    .setParam(AI_P_SESSIONID, sessionId)
                    .setParam("userId", userId)
                    .setParam(AI_P_USERMESSAGE, input)
                    .setParam("streamTarget", getName())
                    .setParam("streamAction", STREAM_ONCHUNK);
        } else {
            msg = createMsg().setAction("chat")
                    .setParam(AI_P_SESSIONID, sessionId)
                    .setParam("userId", userId)
                    .setParam(AI_P_USERMESSAGE, input);
            msg.setSystemParam(TASKRESULTFOR, this);
            msg.setSystemParam(TASKRESULTACTION, "onChatDone");
        }
        if (reasoningMode != null) msg.setParam(AI_P_REASONING_MODE, reasoningMode);
        if (!pendingAttachments.isEmpty()) {
            List<Object> atts = new ArrayList<>();
            for (String p : pendingAttachments) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("path", p);
                m.put("name", new java.io.File(p).getName());
                m.put("origin", "user");
                atts.add(m);
            }
            msg.setParam(AI_P_ATTACHMENTS, atts);
            msg.setSystemParam(AI_P_ATTACHMENTS, atts);   // 框架参数区也放一份：上游透传链看 systemArgs
            pendingAttachments.clear();                    // 发完自动清空
        }

        if (streamMode) {
            putSafe(serviceModule, msg);
        } else {
            IObject target = (IObject) getModule(serviceModule);
            if (target != null) {
                ThreadTask task = submitTask(target, msg);
                if (task == null) {
                    busy = false;
                    printPrompt();
                    System.out.flush();
                    return;
                }
                currentTask = task;
                // 等待期间显示思考动画（结果到达时 stopThinking 清行）
                startThinking("AI >");
            } else {
                System.out.println("AI > [错误] 找不到 agentService 模块");
                busy = false;
                printPrompt();
                System.out.flush();
            }
        }
    }

    // ======================== 思考动画 ========================

    /** 启动旋转思考动画（\r 重写当前行；busy 结束/中断时调用 stopThinking 停止并清行） */
    private void startThinking(String prefix) {
        stopThinking();
        thinking = true;
        final String[] frames = {"⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏"};
        thinkingThread = new Thread(() -> {
            int i = 0;
            try {
                while (thinking) {
                    System.out.print("\r" + prefix + " " + frames[i % frames.length] + " 思考中");
                    System.out.flush();
                    i++;
                    Thread.sleep(200);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }, "chat-thinking");
        thinkingThread.setDaemon(true);
        thinkingThread.start();
    }

    /** 停止思考动画并清空当前行（非流式结果/通知路径：当前行是动画或空提示符，不含正文） */
    private void stopThinking() {
        stopThinking(true);
    }

    /**
     * 停止思考动画。
     *
     * @param clearLine 是否清除当前行。流式收尾必须传"动画是否在跑"：chunk 是 System.out.print
     *   输出（不带换行），当前行就是刚流式写完的正文，无条件 {@code \r\033[K} 会把短答案整行抹掉
     *   （用户看到内容一闪而过，最后只剩 token 汇总）；只有动画确实在跑时这一行才属于动画、可以清。
     */
    private void stopThinking(boolean clearLine) {
        thinking = false;
        if (thinkingThread != null) {
            thinkingThread.interrupt();
            thinkingThread = null;
        }
        if (clearLine) {
            System.out.print("\r\033[K");
        }
        System.out.flush();
    }

    /** 停止对话 */
    private void stopChat() {
        putSafe(serviceModule, createMsg().setAction("stopChat")
                .setParam(AI_P_SESSIONID, sessionId)
                .setParam("userId", userId));
    }

    // ======================== 结果渲染 ========================

    /** 非流式结果事件（主线程打印） */
    private void onChatResult(TLMsg response) {
        // 通知类事件（taskResult 等）：只借 RESULT 路径渲染文本，"当前对话的收尾"动作全部跳过
        boolean notifyOnly = response != null && response.parseBoolean("notifyOnly", false);
        stopThinking();
        if (response != null) {
            String aiResponse = response.getStringParam(AI_P_RESPONSE, "");
            boolean cancelled = response.parseBoolean(AI_P_CANCELLED, false);
            boolean success = response.parseBoolean("success", false);
            if (success && !aiResponse.isEmpty()) {
                String reasoning = response.getStringParam(AI_P_REASONING, null);
                if (reasoning != null && !reasoning.isEmpty()) {
                    displayReasoning(reasoning);
                }
                System.out.println("AI > " + aiResponse);
                if (!notifyOnly && cancelled) {
                    System.out.println("    (" + formatElapsed(System.currentTimeMillis() - currentStart) + ")");
                } else if (!notifyOnly) {
                    int pt = response.getIntParam(AI_P_PROMPTTOKENS, 0);
                    int ct = response.getIntParam(AI_P_COMPLETIONTOKENS, 0);
                    int tt = response.getIntParam(AI_P_TOTALTOKENS, 0);
                    int accTotal = response.getIntParam(AI_P_TOTALTOKENS_TOTAL, 0);
                    int cacheHit = response.getIntParam(AI_P_CACHEHITTOKENS, 0);
                    int cacheMiss = response.getIntParam(AI_P_CACHEMISSTOKENS, 0);
                    int cacheCreate = response.getIntParam(AI_P_CACHECREATIONTOKENS, 0);
                    // 本轮完整用量（含 workflow/group 成员）：monitor 最后一轮汇总优先，不可用/stale 时回退 agent 自身值。
                    // monitor 存的是 Long：用 getLongParam 保持 long 口径再转 int（getIntParam 现按 Number 兼容，
                    // 旧注释"只认 Integer"是 2026-08-29 Number 兼容修复前的说法，已不成立）
                    TLMsg roundUsage = queryLastRoundUsage();
                    if (roundUsage != null && roundUsage.parseBoolean("found", false)
                            && !roundUsage.parseBoolean("stale", false)) {
                        pt = roundUsage.getLongParam(AI_P_PROMPTTOKENS, 0L).intValue();
                        ct = roundUsage.getLongParam(AI_P_COMPLETIONTOKENS, 0L).intValue();
                        tt = roundUsage.getLongParam(AI_P_TOTALTOKENS, 0L).intValue();
                        cacheHit = roundUsage.getLongParam(AI_P_CACHEHITTOKENS, 0L).intValue();
                        cacheMiss = roundUsage.getLongParam(AI_P_CACHEMISSTOKENS, 0L).intValue();
                    }
                    // 会话累计统一根会话口径（含成员消耗，与 /stats 当前会话一致）；monitor 不可用时回退 agent 自身累计
                    TLMsg sessUsage = querySessionTokenUsage();
                    if (sessUsage != null && sessUsage.parseBoolean("found", false)) {
                        accTotal = sessUsage.getLongParam(AI_P_TOTALTOKENS, 0L).intValue();
                    }
                    String tokenInfo = tt > 0
                            ? "，tokens 输入 " + pt + "/输出 " + ct + "/合计 " + tt + "，会话累计 tokens " + accTotal
                            : "";
                    StringBuilder cacheInfo = new StringBuilder();
                    long cacheTotal = cacheHit + cacheMiss;
                    if (cacheTotal > 0) {
                        cacheInfo.append(" | 缓存: 命中 ").append(cacheHit)
                                .append("/未命中 ").append(cacheMiss)
                                .append(" (").append(String.format("%.0f%%", 100.0 * cacheHit / cacheTotal)).append(")");
                    } else if (cacheCreate > 0) {
                        cacheInfo.append(" | 缓存: 写入 ").append(cacheCreate);
                    } else {
                        cacheInfo.append(" | 缓存: —");
                    }
                    if (cacheCreate > 0 && cacheTotal > 0) {
                        cacheInfo.append(" 写入 ").append(cacheCreate);
                    }
                    TLMsg procUsage = queryProcessTokenUsage();
                    if (procUsage != null) {
                        tokenInfo += "，总累计 tokens " + procUsage.getLongParam(AI_P_TOTALTOKENS_PROCESS, 0L);
                    }
                    System.out.println("    (" + formatElapsed(System.currentTimeMillis() - currentStart) + tokenInfo + cacheInfo + ")");
                }
            } else {
                System.out.println("AI > [错误] " + (aiResponse.isEmpty() ? "空响应" : aiResponse));
            }
        }
        if (!notifyOnly) {
            // 通知类事件不碰忙态：正跑着的对话不能被任务结果"提前收尾"，否则输入锁被解开
            busy = false;
            currentTask = null;
            paused = false;
        }
        System.out.println();
        printPrompt();
        System.out.flush();
        flushTerminal();
    }

    /**
     * 强制 JLine 终端刷新显示。raw 模式下 reader 线程阻塞在终端输入时，
     * 异步打印的内容可能被 Windows 控制台搁置，直到下次按键事件才刷出
     * （表现为"结果按回车才出来"）——此处强制 push 待显示的输出。
     */
    private void flushTerminal() {
        try {
            if (terminal != null) terminal.flush();
        } catch (Exception ignore) {}
    }

    /** 查询进程级 token 总累计（agentMonitor 未注册时返回 null，静默降级） */
    private TLMsg queryProcessTokenUsage() {
        try {
            TLMsg m = createMsg().setAction(MONITOR_GETPROCESSTOKENUSAGE);
            m.setSystemParam(IGNOREMODULEISNULL, true);
            return putMsg(M_AGENTMONITOR, m);
        } catch (Exception e) { return null; }
    }

    /** 查询当前会话的 token 累计（根会话口径：主 agent + workflow/group 成员，与 /stats 当前会话一致；不可用时返回 null 静默降级） */
    private TLMsg querySessionTokenUsage() {
        try {
            TLMsg m = createMsg().setAction(MONITOR_GETSESSIONTOKENUSAGE)
                    .setParam(AI_P_SESSIONID, sessionId);
            m.setSystemParam(IGNOREMODULEISNULL, true);
            return putMsg(M_AGENTMONITOR, m);
        } catch (Exception e) { return null; }
    }

    /** 查询当前会话最后一轮的完整用量（根会话口径，含成员；found=false/stale 时返回 null 表示降级用 agent 自身值） */
    private TLMsg queryLastRoundUsage() {
        try {
            TLMsg m = createMsg().setAction(MONITOR_GETLASTROUNDAGENTUSAGE)
                    .setParam(AI_P_ROOTSESSIONID, sessionId);
            m.setSystemParam(IGNOREMODULEISNULL, true);
            TLMsg r = putMsg(M_AGENTMONITOR, m);
            return (r != null && r.parseBoolean("found", false)) ? r : null;
        } catch (Exception e) { return null; }
    }

    /** 流式 chunk 回调（非主线程）：拆成 CHUNK / STREAM_END 事件入队 */
    private void onStreamChunkEvent(TLMsg msg) {
        if (msg.containsParam(AI_P_CHUNK)) {
            String piece = msg.getStringParam(AI_P_CHUNK, "");
            if (!piece.isEmpty()) offer(new ConsoleEvent(EventType.CHUNK, piece, null));
        }
        if (msg.containsParam(AI_P_STREAMREPLACE)) {
            // 控制台无法原位擦除已打印的流式文本，用"提示 + 净化全文"追加
            offer(new ConsoleEvent(EventType.CHUNK,
                    "\n[输出护栏已修正]\n" + msg.getStringParam(AI_P_STREAMREPLACE, ""), null));
        }
        boolean done = msg.parseBoolean(AI_P_STREAMDONE, false);
        boolean hasErr = msg.containsParam(AI_P_STREAMERROR);
        if (done || hasErr) {
            String err = hasErr ? msg.getStringParam(AI_P_STREAMERROR, "") : null;
            TLMsg endMsg = null;
            if (msg.containsParam(AI_P_REASONING)) {
                endMsg = createMsg().setParam(AI_P_REASONING, msg.getStringParam(AI_P_REASONING, ""));
            }
            offer(new ConsoleEvent(EventType.STREAM_END, err, endMsg));
        }
    }

    /** 流式结束事件（主线程收尾） */
    private void onStreamEnd(String error, String reasoning) {
        // 当前行是流式正文（chunk 无换行）：只有动画在跑时才能清行，否则会把答案抹掉
        boolean wasThinking = thinking;
        stopThinking(wasThinking);
        if (reasoning != null && !reasoning.isEmpty()) {
            displayReasoning(reasoning);
        }
        System.out.println();
        if (error != null && !error.isEmpty()) {
            System.out.println("    (⏹ 已结束: " + (error.length() > 80 ? error.substring(0, 80) + "..." : error) + ")");
        } else {
            TLMsg usage = putSafe(serviceModule, createMsg().setAction("getTokenUsage")
                    .setParam(AI_P_SESSIONID, sessionId)
                    .setParam("userId", userId));
            int accTotal = 0;
            if (usage != null && usage.parseBoolean("success", false)) {
                @SuppressWarnings("unchecked")
                Map<String, Object> ud = (Map<String, Object>) usage.getParam("data");
                if (ud != null && ud.get(AI_P_TOTALTOKENS_TOTAL) instanceof Integer) {
                    accTotal = (Integer) ud.get(AI_P_TOTALTOKENS_TOTAL);
                }
            }
            // 会话累计统一根会话口径（含成员消耗，与 /stats 当前会话一致）；monitor 不可用时回退 agent 自身累计
            TLMsg sessUsage = querySessionTokenUsage();
            if (sessUsage != null && sessUsage.parseBoolean("found", false)) {
                accTotal = sessUsage.getLongParam(AI_P_TOTALTOKENS, 0L).intValue();
            }
            String tokenInfo = accTotal > 0 ? "，会话累计 tokens " + accTotal : "";
            TLMsg procUsage = queryProcessTokenUsage();
            if (procUsage != null) {
                tokenInfo += "，总累计 tokens " + procUsage.getLongParam(AI_P_TOTALTOKENS_PROCESS, 0L);
            }

            TLMsg cacheStats = putSafe(serviceModule, createMsg().setAction("getCacheStats")
                    .setParam(AI_P_SESSIONID, sessionId)
                    .setParam("userId", userId));
            StringBuilder cacheInfo = new StringBuilder();
            if (cacheStats != null && cacheStats.parseBoolean("success", false)) {
                @SuppressWarnings("unchecked")
                Map<String, Object> cd = (Map<String, Object>) cacheStats.getParam("data");
                if (cd != null) {
                    int ch = cd.get(AI_P_CACHEHITTOKENS_TOTAL) instanceof Integer ? (Integer) cd.get(AI_P_CACHEHITTOKENS_TOTAL) : 0;
                    int cm = cd.get(AI_P_CACHEMISSTOKENS_TOTAL) instanceof Integer ? (Integer) cd.get(AI_P_CACHEMISSTOKENS_TOTAL) : 0;
                    long cacheTotal = ch + cm;
                    if (cacheTotal > 0) {
                        cacheInfo.append(" | 缓存: ").append(cd.getOrDefault("cacheHitRate", "0%"))
                                .append(" (命中").append(ch).append("/未命中").append(cm).append(")");
                    } else {
                        cacheInfo.append(" | 缓存: —");
                    }
                }
            } else {
                cacheInfo.append(" | 缓存: —");
            }
            System.out.println("    (" + formatElapsed(System.currentTimeMillis() - currentStart) + tokenInfo + cacheInfo + ")");
        }
        busy = false;
        currentTask = null;
        paused = false;
        System.out.println();
        printPrompt();
        System.out.flush();
        flushTerminal();
    }

    /** 耗时（毫秒）→ 人读：<1s → N毫秒；<60s → X.X秒；≥60s → X分Y秒；≥1h → X时Y分 */
    static String formatElapsed(long ms) {
        if (ms < 0) ms = 0;
        if (ms < 1000) return ms + "毫秒";
        if (ms < 60000) return String.format(java.util.Locale.ROOT, "%.1f秒", ms / 1000.0);
        long totalSec = Math.round(ms / 1000.0);
        long m = totalSec / 60, s = totalSec % 60;
        if (m < 60) return m + "分" + s + "秒";
        return (m / 60) + "时" + (m % 60) + "分";
    }

    /** 显示推理过程（折叠/展开） */
    private void displayReasoning(String reasoning) {
        if (reasoning == null || reasoning.isEmpty()) return;
        String[] lines = reasoning.split("\n");
        int stepCount = 0;
        for (String line : lines) {
            if (line.trim().startsWith("💭")) stepCount++;
        }
        if (stepCount == 0) stepCount = lines.length;
        if (reasoningCollapsed) {
            String preview = reasoning.length() > 80
                    ? reasoning.substring(0, 80).replace("\n", " ") + "..."
                    : reasoning.replace("\n", " ");
            System.out.println("   💭 推理过程 (" + stepCount + "步): " + preview + "  [/thinking 展开]");
        } else {
            System.out.println("   💭 推理过程 (" + stepCount + "步):");
            for (String line : lines) {
                System.out.println("      " + line.trim());
            }
            System.out.println("   ---");
        }
    }

    // ======================== 终端辅助 ========================

    /** 本会话自动运行状态（/auto 结果驱动；仅影响提示符显示）。
     *  注意：这是本地镜像，服务端才是唯一真源——控制台重启、另一控制台/webui 改同会话时会不同步。
     *  volatile：主循环线程写（命令回复渲染）、reader 线程读（按键重绘提示符），同 busy 的跨线程约束 */
    private volatile boolean autoRunOn = false;

    /** 切换当前会话：同步清掉 [自动] 标记（该标记是服务端会话级授权的镜像，换会话即失效） */
    private void switchSession(String newSessionId) {
        if (newSessionId == null || newSessionId.isEmpty()) return;
        sessionId = newSessionId;
        autoRunOn = false;
    }

    /** 实际提示符文本：自动运行开启时加 [自动] 标记（未登录外壳不显示该标记） */
    private String promptText() { return chatActive && autoRunOn ? "[自动] " + prompt : prompt; }

    private void printPrompt() { System.out.print(promptText()); }

    /**
     * 把 todoEvent 的 text（TLTodoSkill 渲染好的清单原文，与 webui 同款）组织成控制台展示块：
     * 首行前空一行，每个原 text 行前加两格缩进，首行再加 "▸ " 前缀。
     * 不做右对齐边框/ANSI 着色：中文全角宽度在部分终端不可靠（仓库有教训），紧凑左缩进最稳；
     * 标记 [x]/[~]/[ ]/[✗] 原样保留。返回空串表示无需渲染（text 空）。
     * 包级可见 static：探针测试直接调用。
     *
     * <pre>
     * 输入（text 通常以换行结尾）:
     *   任务清单（2 项：1 完成 / 1 待执行）：
     *   - [x] 已完成事项
     *   - [ ] 待执行事项
     * 输出（首行自带空行，供调用方 println）:
     *
     *     ▸ 任务清单（2 项：1 完成 / 1 待执行）：
     *     - [x] 已完成事项
     *     - [ ] 待执行事项
     * </pre>
     */
    static String formatTodoBlock(String eventText) {
        if (eventText == null) return "";
        String s = eventText.replace("\r\n", "\n").replace('\r', '\n');
        while (s.endsWith("\n")) s = s.substring(0, s.length() - 1);   // 技能渲染以 \n 结尾
        if (s.isEmpty()) return "";
        String[] lines = s.split("\n", -1);
        StringBuilder sb = new StringBuilder("\n");   // 首行前空一行
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) sb.append('\n');
            sb.append(i == 0 ? "  ▸ " : "  ").append(lines[i]);
        }
        return sb.toString();
    }

    /** Tab 命令补全 */
    private void handleTabComplete(StringBuilder line) {
        String current = line.toString();
        if (current.isEmpty() || !current.startsWith("/")) return;

        String prefix = current.toLowerCase();
        List<Map.Entry<String, String>> matches = new ArrayList<>();
        for (Map.Entry<String, String> e : commandCache.entrySet()) {
            if (e.getKey().toLowerCase().startsWith(prefix)) {
                matches.add(e);
            }
        }
        if (matches.isEmpty()) return;

        if (matches.size() == 1) {
            String full = matches.get(0).getKey();
            if (full.equals(current)) return;
            String suffix = full.substring(current.length());
            line.setLength(0);
            line.append(full);
            System.out.print(suffix);
            System.out.flush();
        } else {
            System.out.print("\r\n");
            int maxLen = 0;
            for (Map.Entry<String, String> m : matches) {
                if (m.getKey().length() > maxLen) maxLen = m.getKey().length();
            }
            for (Map.Entry<String, String> m : matches) {
                System.out.print("  " + padRight(m.getKey(), maxLen + 2) + m.getValue() + "\r\n");
            }
            System.out.print("\r\n");
            System.out.print(promptText());
            System.out.print(current);
            System.out.flush();
        }
    }

    private static String padRight(String s, int n) {
        if (s.length() >= n) return s;
        StringBuilder sb = new StringBuilder(n);
        sb.append(s);
        for (int i = s.length(); i < n; i++) sb.append(' ');
        return sb.toString();
    }

    // ======================== /trace 表格渲染（UI 层表现，服务层只给结构化 StageRecord） ========================

    /** 环节英文 → 中文标签 */
    private static final java.util.Map<String, String> STAGE_CN = new java.util.HashMap<>();
    static {
        STAGE_CN.put("roundStart", "轮次开始");
        STAGE_CN.put("llmRequest", "发送LLM");
        STAGE_CN.put("llmResponse", "LLM返回");
        STAGE_CN.put("autoDelegate", "框架自动委托");
        STAGE_CN.put("toolStart", "工具开始");
        STAGE_CN.put("toolEnd", "工具结束");
        STAGE_CN.put("approvalRequested", "请求审批");
        STAGE_CN.put("roundEnd", "轮次结束");
    }

    /** 渲染最新一轮环节表格（显示宽度对齐）；withPayload=true 时表格下方按环节编号分块展示完整内容载荷 */
    private static void printTraceTable(List<?> stages, boolean withPayload) {
        if (stages == null || stages.isEmpty()) return;
        java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("HH:mm:ss.SSS");
        List<TLAgentMonitor.StageRecord> recs = new java.util.ArrayList<>();
        List<String> timeStrs = new java.util.ArrayList<>();
        List<String> stageStrs = new java.util.ArrayList<>();
        List<String> durStrs = new java.util.ArrayList<>();
        for (Object o : stages) {
            if (!(o instanceof TLAgentMonitor.StageRecord)) continue;
            TLAgentMonitor.StageRecord rec = (TLAgentMonitor.StageRecord) o;
            recs.add(rec);
            timeStrs.add(sdf.format(new java.util.Date(rec.ts)));
            stageStrs.add(STAGE_CN.getOrDefault(rec.stage, rec.stage));
            durStrs.add(rec.durationMs > 0 ? rec.durationMs + "ms" : "");
        }
        int n = recs.size();
        if (n == 0) return;

        // 列宽：序号/时间固定，其余按内容自适应（设上限，防超长拖垮表格）
        String[] headers = {"#", "时间", "环节", "Agent", "耗时", "摘要"};
        int[] w = new int[6];
        w[0] = Math.max(headers[0].length(), String.valueOf(n).length());
        w[1] = 12; // HH:mm:ss.SSS
        int maxStage = 0, maxAgent = 0, maxDur = 0, maxDetail = 0;
        for (int i = 0; i < n; i++) {
            maxStage = Math.max(maxStage, displayWidth(stageStrs.get(i)));
            maxAgent = Math.max(maxAgent, displayWidth(recs.get(i).agentName));
            maxDur = Math.max(maxDur, durStrs.get(i).length());
            maxDetail = Math.max(maxDetail, displayWidth(recs.get(i).detail));
        }
        w[2] = Math.max(displayWidth(headers[2]), Math.min(maxStage, 12));
        w[3] = Math.max(displayWidth(headers[3]), Math.min(maxAgent, 14));
        w[4] = Math.max(displayWidth(headers[4]), Math.min(maxDur, 10));
        w[5] = Math.max(displayWidth(headers[5]), Math.min(maxDetail, 60));

        // 框线（与启动 banner 的 Unicode 风格一致）
        StringBuilder top = new StringBuilder("┌"), mid = new StringBuilder("├"), bot = new StringBuilder("└");
        for (int col = 0; col < 6; col++) {
            String dash = "─".repeat(w[col] + 2);
            top.append(dash).append(col < 5 ? "┬" : "┐");
            mid.append(dash).append(col < 5 ? "┼" : "┤");
            bot.append(dash).append(col < 5 ? "┴" : "┘");
        }
        System.out.println(top);
        StringBuilder head = new StringBuilder("│");
        for (int col = 0; col < 6; col++) {
            head.append(' ').append(padDisplay(headers[col], w[col])).append(' ').append('│');
        }
        System.out.println(head);
        System.out.println(mid);
        for (int i = 0; i < n; i++) {
            TLAgentMonitor.StageRecord rec = recs.get(i);
            String[] cells = {
                    padDisplay(String.valueOf(i + 1), w[0]),
                    padDisplay(timeStrs.get(i), w[1]),
                    padDisplay(stageStrs.get(i), w[2]),
                    padDisplay(rec.agentName == null ? "" : rec.agentName, w[3]),
                    padDisplay(durStrs.get(i), w[4]),
                    padDisplay(truncateDisplay(rec.detail == null ? "" : rec.detail, w[5]), w[5])
            };
            StringBuilder row = new StringBuilder("│");
            for (int col = 0; col < 6; col++) {
                row.append(' ').append(cells[col]).append(' ').append('│');
            }
            System.out.println(row);
        }
        System.out.println(bot);

        // payload 分块（完整内容不截断，保持链路可见）
        if (withPayload) {
            for (int i = 0; i < n; i++) {
                TLAgentMonitor.StageRecord rec = recs.get(i);
                if (rec.payload == null || rec.payload.isEmpty()) continue;
                System.out.println();
                System.out.println("[" + (i + 1) + "] " + stageStrs.get(i) + " - " + rec.detail + ":");
                for (String pl : rec.payload.split("\n", -1)) {
                    System.out.println("    " + pl);
                }
            }
        }
    }

    /** 显示宽度：全角计 2、半角计 1（复用 isFullWidthChar 的 Unicode 区间） */
    private static int displayWidth(String s) {
        if (s == null) return 0;
        int w = 0;
        for (int i = 0; i < s.length(); i++) {
            w += isFullWidthChar(s.charAt(i)) ? 2 : 1;
        }
        return w;
    }

    /** 按显示宽度补空格到 w（不足时；超宽不截断） */
    private static String padDisplay(String s, int w) {
        int cur = displayWidth(s);
        if (cur >= w) return s;
        StringBuilder sb = new StringBuilder(s);
        for (int i = cur; i < w; i++) sb.append(' ');
        return sb.toString();
    }

    /** 按显示宽度截断到 w（末尾省略号，避免劈半全角字符） */
    private static String truncateDisplay(String s, int w) {
        if (displayWidth(s) <= w) return s;
        StringBuilder sb = new StringBuilder();
        int cur = 0;
        for (int i = 0; i < s.length() && cur < w - 1; i++) {
            char c = s.charAt(i);
            int cw = isFullWidthChar(c) ? 2 : 1;
            if (cur + cw > w - 1) break;
            sb.append(c);
            cur += cw;
        }
        return sb + "…";
    }

    private void offer(ConsoleEvent e) {
        try { eventQueue.put(e); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
    }

    // ======================== 初始化 ========================

    /** UI 侧转发：模块名来自配置，缺模块时不让框架 shutdown(-1) 关掉整个应用 */
    private TLMsg putSafe(String moduleName, TLMsg msg) {
        return putMsg(moduleName, msg.setSystemParam(IGNOREMODULEISNULL, true));
    }

    /** 异步提交并取 ThreadTask；线程池拒绝/销毁竞态时 putMsgNoWait 返回 null，这里统一兜底 */
    private ThreadTask submitTask(IObject target, TLMsg msg) {
        TLMsg taskResult = putMsgNoWait(target, msg);
        Object task = taskResult == null ? null : taskResult.getParam(THREADPOOL_TASK);
        if (task instanceof ThreadTask)
            return (ThreadTask) task;
        System.out.println("✗ 提交失败（线程池不可用，应用可能正在关闭）");
        return null;
    }

    /** 从 agentService 获取命令列表用于 Tab 补全 */
    @SuppressWarnings("unchecked")
    private void populateCommandCache() {
        // 本地命令（不在 agentService 的 ACTION_REGISTRY 中，控制台自己处理）
        commandCache.put("/exit", "退出控制台（应用继续运行）");
        commandCache.put("/quit", "退出控制台（应用继续运行）");
        commandCache.put("/login", "重新登录控制台");
        commandCache.put("/shutdown", "停止整个应用");
        commandCache.put("/stream", "切换流式/非流式模式");
        commandCache.put("/thinking", "设置推理模式 (off|prompt|native|auto)");
        commandCache.put("/help", "显示帮助信息");
        commandCache.put("/?", "显示帮助信息");
        commandCache.put("/mcp", "MCP 服务器市场 (search/info/install/list/remove)");
        commandCache.put("/sessiondel", "删除会话记录（不可恢复）");
        commandCache.put("/discard", "丢弃当前断点（普通断点直接丢弃；待批断点会撤销审批）");
        commandCache.put("/img", "登记附件随下一条消息发出（/img list 查看；/file 同义）");

        try {
            TLMsg result = putSafe(serviceModule, createMsg().setAction("listCommands"));
            if (result != null && result.parseBoolean("success", false)) {
                List<Map<String, String>> cmds = (List<Map<String, String>>) result.getParam("data");
                if (cmds != null) {
                    for (Map<String, String> c : cmds) {
                        String action = c.get("action");
                        String desc = c.get("description");
                        if (action != null) {
                            commandCache.put("/" + action, desc != null ? desc : "");
                        }
                    }
                }
            }
        } catch (Exception e) {
            // 获取失败时本地命令仍可用
        }
    }

    /** 打印帮助 */
    private void handleHelp() {
        System.out.println("╔══════════════════════════════════════════════════╗");
        System.out.println("║            AI Agent 控制台命令帮助              ║");
        System.out.println("╚══════════════════════════════════════════════════╝");
        System.out.println();
        System.out.println("对话命令:");
        System.out.println("  /exit, /quit   退出对话控制台（应用继续运行：Agent / 定时任务 / Web）");
        System.out.println("  /login <用户ID> 重新登录控制台（同一用户保留当前会话，换用户开新会话）");
        System.out.println("  /shutdown      停止整个应用（Web / Agent / 定时任务），运行中也可强制停止");
        System.out.println("  /stop          中断当前正在运行的对话");
        System.out.println("  ESC            按一下暂停，再按恢复；快速连按两下（500ms 内）中断（同 /stop）");
        System.out.println("  Ctrl+C         清空当前输入行；运行中则中断对话（同 /stop）——不再退出应用");
        System.out.println("  ↑/↓ 方向键     翻阅输入历史（命令与会话内容均可回翻）");
        System.out.println("  意图缓存       重复任务首次由 LLM 路由并自动缓存，之后直接执行（provider 配 intentCacheProvider）");
        System.out.println("  /stream        切换流式/非流式模式");
        System.out.println("  /thinking      切换推理过程折叠/展开（/thinking off|prompt|native|auto）");
        System.out.println("  /img <路径>    登记附件（图片/文件），随下一条消息发出后自动清空（/img list 查看；/file 同义）");
        System.out.println();
        System.out.println("会话命令:");
        System.out.println("  /sessions          列出所有历史会话");
        System.out.println("  /continue [id]     继续某个历史会话（加载历史记忆，接着上次聊；不带 id 则恢复最近）");
        System.out.println("  /session <id>      切换会话ID（只换记录归属，不加载历史；新 id=开新会话，已存在的 id 会追加写入）");
        System.out.println("  /sessiondel <id>   删除会话记录（DB/文件，不可恢复；别名 /sd）");
        System.out.println("  /clear             清除当前会话上下文");
        System.out.println("  /resume            恢复未完成的 mid-loop 断点会话");
        System.out.println("  /discard           丢弃当前断点（普通断点直接丢弃；待批断点会撤销审批）");
        System.out.println();
        System.out.println("安装命令:");
        System.out.println("  /install -s <skillDir> [家族名]              安装脚本型Skill（目录）");
        System.out.println("  /install -a <name> [sameClassAs] [家族名]    安装Agent（classRef默认aiagent）");
        System.out.println("  /install -bs <skillName> <classFile> [家族名] 安装Java BaseSkill");
        System.out.println();
        System.out.println("卸载命令:");
        System.out.println("  /uninstall -s <skillDir> [家族名]            卸载脚本Skill");
        System.out.println("  /uninstall -bs <skillName> [家族名]          卸载Java BaseSkill");
        System.out.println("  /uninstall -a <name> [家族名]                卸载Agent");
        System.out.println();
        System.out.println("重载命令:");
        System.out.println("  /reload -s <家族名>        重载脚本Skill  (例如 app:skillDir)");
        System.out.println("  /reload -a <家族名>        重载Agent      (例如 app:myAgent)");
        System.out.println("  /reload -bs <家族名>       重载Java BaseSkill (例如 app:mySkill)");
        System.out.println("  /reloadconfig [模块名]      无参=列出可重载配置模块；带模块名=重载配置（如 outputValidator），不重启");
        System.out.println("  /audit [条数]              查看控制中心的配置重载审计（默认 50 条）");
        System.out.println();
        System.out.println("查询命令:");
        System.out.println("  /agents [ownerName]    列出已注册的Agent");
        System.out.println("  /skills [ownerName]    列出已注册的Skill");
        System.out.println("  /toolparam <家族名>     查看注册表内 Agent/Skill/Group 参数（旧 /param 已更名）");
        System.out.println("  /config <模块名>        查看模块配置文件（受控制中心 viewableModules 限制）");
        System.out.println("  /params <模块名>        查看模块运行参数（受同一名单限制）");
        System.out.println("  /help                  显示此帮助");
        System.out.println();
        System.out.println("审批与授权:");
        System.out.println("  /approve approve|round|session:<id>   批准（round=本轮同规则免审，session=本会话同规则免审）");
        System.out.println("  /approve reject:<id>:原因             拒绝");
        System.out.println("  /auto on|off           自动运行：本会话内所有工具调用免审批");
        System.out.println("  /permissions [-a] [revoke|grant|clear]  查看/管理本会话的审批授权（-a=全部会话）");
        System.out.println();
        System.out.println("评测命令:");
        System.out.println("  /eval suite             运行全部评测用例");
        System.out.println("  /eval list              列出可用评测用例");
        System.out.println("  /eval quick             快速自检");
        System.out.println("  /eval run <id>          运行指定用例");
        System.out.println("  /eval cascade [agent]   级联评测");
        System.out.println("  /eval gen <agent> [要求]  — 自动生成评测用例并立即跑一遍（如 /eval gen aiagent_master:priceTeam 重点测价格计算）");
        System.out.println();
        System.out.println("测试命令:");
        System.out.println("  /test                   运行全部单元测试（Mock Provider 驱动）");
        System.out.println("  /test list              列出可用测试用例");
        System.out.println("  /test <用例名>          运行单个测试场景 (例: /test basicChat)");
        System.out.println();
        System.out.println("全链追踪:");
        System.out.println("  /trace                  查看当前会话最新一轮的环节记录（agentMonitor 内存）");
        System.out.println("  /trace llm              查看最新一轮完整链路内容（messages → LLM 响应 → 最终输出）");
        System.out.println("  /stats                  当前会话 Token 统计 + 进程合计 + DB 历史合计");
        System.out.println("  /stats all              列出内存中所有会话的 Token 明细");
        System.out.println("  /stats agent            当前会话最后一轮各 Agent 的 token 用量");
        System.out.println();
        System.out.println("定时任务:");
        System.out.println("  /tasks                  列出我的定时任务（状态/调度/已执行/下次执行）");
        System.out.println("  /tasks stop <task_id>   暂停任务");
        System.out.println("  /tasks resume <task_id> 恢复任务（引擎里没有会自动重注册）");
        System.out.println("  /tasks delete <task_id> 删除任务");
        System.out.println("  （聊天里也可自然语言建任务，如\"每天早上8点查一下上证指数\"）");
        System.out.println();
        System.out.println("工作流断点（checkpointEnabled=true 的工作流）:");
        System.out.println("  /wf list [模块] [status]        列出工作流运行记录（注册表唯一工作流可省略模块）");
        System.out.println("  /wf resume <threadId> [模块]    从最新快照续跑（已完成节点不重跑）");
        System.out.println("  /wf approve <threadId> [模块]   批准审批节点，继续执行");
        System.out.println("  /wf reject <threadId> [模块]    拒绝本次审批（停在前一节点，可稍后再批）");
        System.out.println("  /wf trace <threadId> [模块] [full]  查看快照序列");
        System.out.println("  /wf abort <threadId> [模块]     放弃运行");
        System.out.println("  /wf fork <threadId> [seq] [模块]  从指定快照分叉出新 run（默认最后一份；新 run 为 INTERRUPTED，可再 resume）");
        System.out.println("  模块 = 工作流家族名，如 aiagent_master:poemWorkflow");
        System.out.println();
        System.out.println("MCP 市场命令:");
        System.out.println("  /mcp search [keyword]   搜索 MCP 服务器，空参数列出全部精选");
        System.out.println("  /mcp info <package>     查看包的详细功能说明和工具列表");
        System.out.println("  /mcp install <package> [name] [--args ...]  安装为子 Agent");
        System.out.println("  /mcp list               列出已安装的 MCP Agent 及状态");
        System.out.println("  /mcp remove <name>      卸载 MCP Agent");
    }
}
