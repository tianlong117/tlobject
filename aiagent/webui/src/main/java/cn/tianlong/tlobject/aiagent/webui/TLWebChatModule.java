package cn.tianlong.tlobject.aiagent.webui;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.aiagent.TLAgentMonitor;
import cn.tianlong.tlobject.aiagent.TLAttachmentRef;
import cn.tianlong.tlobject.aiagent.TLConversationHistory;
import cn.tianlong.tlobject.aiagent.TLProcessNarration;
import cn.tianlong.tlobject.aiagent.TLUserWorkspace;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.servletutils.TLWServModule;
import cn.tianlong.tlobject.servletutils.clientinterface.TLWebChannel;
import com.google.gson.Gson;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static cn.tianlong.tlobject.servletutils.TLParamString.UPLOADFILE_P_FILECOUNTMAX;
import static cn.tianlong.tlobject.servletutils.TLParamString.UPLOADFILE_P_FILESIZE;
import static cn.tianlong.tlobject.servletutils.TLParamString.UPLOADFILE_P_FILEPATH;
import static cn.tianlong.tlobject.servletutils.TLParamString.UPLOADFILE_R_ERROR;
import static cn.tianlong.tlobject.servletutils.TLParamString.UPLOADFILE_R_FILENAMES;
import static cn.tianlong.tlobject.servletutils.TLParamString.UPLOADFILE_R_FILETYPE;
import static cn.tianlong.tlobject.servletutils.TLParamString.UPLOADFILE_R_FILESIZEMAX;
import static cn.tianlong.tlobject.servletutils.TLParamString.UPLOADFILE_UPLOAD;

/**
 * AI Agent Web 交互模块——浏览器 UI 与 Agent 框架之间的桥接层。
 *
 * <p>职责：登录校验、命令分发（JSON → TLMsg → agentService）、流式聊天转发（SSE writer）、
 * 审批事件经 msgBus 订阅后按 sessionId 定位属主推送给对应 SSE 连接。</p>
 *
 * <p>入口：框架路由（TLServletDispatch → TLWUrlMap → checkMsgAction 的
 * session/login/logout/command/chat/stopChat/upload/chatStream/events action，
 * 输出经 sseClient/jsonClient → out-interface）。静态页（/、/webui/*）由
 * servletutils 的通用 TLStaticFileServlet 直接服务，不经过本模块。</p>
 *
 * <p>配置参数 (XML params):</p>
 * <ul>
 *   <li>serviceModule — agentService 模块名，默认 "agentService"</li>
 *   <li>userModule    — 用户模块名；配置后登录/注册/资料/管理走该模块，空则回退 passwords</li>
 *   <li>passwords     — 登录密码表 "uid:pwd;uid:pwd"（配置后登录必须匹配；不配则任意非空 userId 可登录）</li>
 *   <li>uploadSizeMaxMB — 上传大小上限（MB），默认 50；请求参数覆盖 uploadFile 模块的 fileSizeMax</li>
 *   <li>uploadMaxFiles — 单次请求最多文件数，默认 50（0=不限）；经 uploadFile 的 fileCountMax 在写盘前校验</li>
 *   <li>captchaTtlSeconds — 验证码有效期（秒），30-1800，默认 300；
 *       验证码开关在用户模块 ai_settings（管理页「注册管理」可改），不在本模块参数</li>
 * </ul>
 *
 * @author tianlong
 * @date 2026/8/17
 */
public class TLWebChatModule extends TLWServModule implements TLAiAgentParamString {

    private static final Gson GSON = new Gson();

    /** 待批操作拦截文案：doChat / doChatStream 共用一份，防两份手抄文本漂移 */
    private static final String PENDING_APPROVAL_BLOCK_MSG = "该会话有待批操作（批准 / 拒绝 / 放弃后才能继续）。请在审批弹框中处理，或在断点提示中选择「放弃该操作」";

    private String serviceModule = "agentService";
    /** 用户模块名；空 = 未配置，登录回退旧 passwords 表（无默认模块，未配置不报错） */
    private String userModule = "";
    /** 彻底删除用户数据的编排器模块名 */
    private String userDataPurger = "userDataPurger";
    /** 正在被彻底删除的用户：期间目标登录/命令一律拒绝，防"半删"状态被使用 */
    private final java.util.Set<String> purgingUsers = ConcurrentHashMap.newKeySet();
    /** 内部管理 action：普通用户经 /api/command 转发时一律拒绝 */
    private static final java.util.Set<String> INTERNAL_ADMIN_ACTIONS = java.util.Set.of(
            "purgeUser", "purgeUserLocal", "purgeUserSessions", "purgeSessions",
            "approvalPurgeUser", "purgeUserData", "adminPurgeUser",
            "sessionOwner");   // 会话属主查询只供 webui 内部 claim/stop 校验，不对外暴露
    /** 全局写操作/管理动作：普通用户不允许经 /api/command 调用（须管理员） */
    private static final java.util.Set<String> GLOBAL_ADMIN_ACTIONS = java.util.Set.of(
            "install", "uninstall", "reload", "reloadModuleConfig",
            "mcpInstall", "mcpRemove", "setParam",
            "personalizationSetEnabled", "personalToolImportSkill", "personalToolReview");
    /** 是否订阅工具实时进度（false = 不注册总线订阅） */
    private boolean subscribeToolProgress = true;
    /** 是否订阅工作流节点进度（false = 不注册总线订阅） */
    private boolean subscribeWorkflowProgress = true;
    /** 验证码有效期（秒），范围 30-1800，默认 300；开关本身在用户模块 ai_settings（管理页可改） */
    private int captchaTtlSeconds = 300;
    /** H-1：userModule 与 passwords 都未配置时默认拒绝登录（fail-closed）；显式 true 才允许匿名登录 */
    private boolean allowAnonymousLogin = false;
    /** M-U8：登录失败节流（userId|ip → 最近失败时间窗口）与 currentSession 更新时间（M-U5 TTL） */
    private final Map<String, java.util.ArrayDeque<Long>> loginFailures = new ConcurrentHashMap<>();
    private final Map<String, Long> currentSessionAt = new ConcurrentHashMap<>();
    /** M-U7：仅限 webui 专用接口（/api/chat 等）调用的动作，不允许经 /api/command 透传 */
    private static final java.util.Set<String> UI_ONLY_COMMAND_ACTIONS = java.util.Set.of(
            "chat", "chatStream", "steerChat", "stopChat");
    /** M-U4：这些动作以模块名直连时可能来自后端技能（无 HttpServletRequest），仅当是 web 请求时要求登录 */
    private static final java.util.Set<String> WEB_AUTH_ACTIONS = java.util.Set.of(
            "setCurrentSession", "getCurrentSession", "getUserStatus",
            "inboxAdd", "inboxList", "inboxRead", "inboxDelete");
    private long currentSessionTtlMs = 30L * 60 * 1000;

    /**
     * 进度写 SSE 的专用单线程 writer：
     * 工具线程只入队，慢浏览器不会阻塞工具执行；队列满丢最旧（进度是易失数据）。
     */
    private final java.util.concurrent.ThreadPoolExecutor toolProgressWriter =
            new java.util.concurrent.ThreadPoolExecutor(
                    1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(256),
                    r -> {
                        Thread t = new Thread(r, "webui-tool-progress");
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy());
    /** 工作流节点进度专用 writer：与工具进度分开，避免高频工具事件挤掉节点事件。 */
    private final java.util.concurrent.ThreadPoolExecutor workflowProgressWriter =
            new java.util.concurrent.ThreadPoolExecutor(
                    1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(256),
                    r -> {
                        Thread t = new Thread(r, "webui-workflow-progress");
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy());
    /** 上传大小上限（MB），请求参数覆盖 uploadFile 模块的 fileSizeMax 配置 */
    private int uploadSizeMaxMB = 50;
    /** 单次请求最多文件数（0=不限），经 uploadFile 的 fileCountMax 在写盘前校验 */
    private int uploadMaxFiles = 50;
    /** uid:pwd 表（配置了才做密码校验） */
    private final Map<String, String> passwords = new HashMap<>();
    /**
     * 需要登录且账号启用的 web action（禁用即时生效）。
     * registerSseChannel 不在此列：它只是 SSE 通道创建后的内部回调（入参由 openSseChannel 生成），
     * 真正的用户入口 events/chatStream 已被门禁，无需重复校验。
     */
    private static final java.util.Set<String> REQUIRES_ACTIVE_USER = java.util.Set.of(
            "command", "chat", "stopChat", "steerChat", "upload", "image", "download",
            "workspaceList", "workspaceDelete", "workspaceMkdir", "workspaceUpload",
            "chatStream", "events", "streamAttach",
            "profile", "profileUpdate", "changePassword", "avatar",
            "users", "usersCreate", "usersUpdate", "usersDelete", "usersResetPassword",
            "usersPurge",
            "registerSettings", "registerSettingsUpdate",
            "personalizationSettings", "personalizationSettingsUpdate");
    /** 需要 CSRF 防护的状态变更 web action（读接口/SSE 不在内）。 */
    private static final java.util.Set<String> CSRF_PROTECTED_ACTIONS = java.util.Set.of(
            "login", "logout", "register",
            "command", "chat", "stopChat", "steerChat", "chatStream",
            "upload", "workspaceDelete", "workspaceMkdir", "workspaceUpload",
            "profileUpdate", "changePassword",
            "usersCreate", "usersUpdate", "usersDelete", "usersResetPassword",
            "usersPurge",
            "registerSettingsUpdate",
            "personalizationSettingsUpdate",
            "setCurrentSession", "inboxAdd", "inboxRead", "inboxDelete");
    /** userId:sessionId → 单轮流式分发中心（替代旧 streamWriters 单通道） */
    private final Map<String, TLWebStreamHub> streamHubs = new ConcurrentHashMap<>();
    /** 单轮重放缓冲字节上限（0=不缓冲，等价 live 快照模式） */
    private long streamReplayMaxBytes = 1024 * 1024;
    /** 单轮 attach 客户端上限（<=0 按 1 处理） */
    private int streamAttachMaxClients = 5;
    /** userId → 事件通道列表（多标签页并存，全部收到推送） */
    private final Map<String, java.util.concurrent.CopyOnWriteArrayList<TLWebChannel>> eventChannels = new ConcurrentHashMap<>();
    /*
     * 会话级引用表——生命周期各不相同，不要"统一清理"：
     *  - sessionOwner：执行中会话的属主（chat/stream 开始 put，流结束/任务结束 remove）。
     *    非流式 chat 的条目会保留到进程重启，量级=会话数（短字符串），不是消息数。
     *  - taskSessions：后台任务执行会话的归属（finishTask → unregisterTaskSession 清理）。
     * 登出只清 eventChannels / currentSessionByUser / sessionLogin / todo，刻意保留
     * taskSessions / sessionOwner——退出后后台任务仍在跑，审批路由与结果投递还需要它们
     * （详见 doLogout 的注释）。任务运行态（runningTasks/RunState/agent 线程）
     * 在 TLScheduleTaskSkill 里，与这些引用表无关。
     */
    /** sessionId → userId（审批事件定位属主） */
    private final Map<String, String> sessionOwner = new ConcurrentHashMap<>();
    /** 任务执行会话 → 发起信息（审批/事件路由到发起会话）；unregisterTaskSession 清理 */
    private static class TaskSessionInfo { String parentSessionId; String taskId; String userId; }
    private final Map<String, TaskSessionInfo> taskSessions = new ConcurrentHashMap<>();
    /** 会话登录占用：sessionId → loginId（登录级互斥——同一会话同时只允许一个登录继续；null 兼容旧前端不校验） */
    private final Map<String, String> sessionLogin = new ConcurrentHashMap<>();
    /** sessionId → userId：sessionLogin 占用条目的属主（流结束清 sessionOwner 后仍能按用户 purge/登出定位） */
    private final Map<String, String> sessionLoginOwner = new ConcurrentHashMap<>();
    /** userId → 前端当前打开的会话（setCurrentSession 上报；定时任务执行期解析目标会话用） */
    private final Map<String, String> currentSessionByUser = new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * sessionId → 该会话最近一次任务清单事件（todoEvent 的 evt，前端直接渲染用）。
     * 事件是一次性推送：页面刷新/SSE 断线重连期间发布的清单若不留档就再也见不到，
     * 故与未决审批同思路做"通道建立时重放"；同一会话只留最新（后到覆盖先到）。
     * 有界（只保最近 {@link #TODO_CACHE_MAX} 个会话）：清单是小事件但会话可无限新建，
     * 不设上限等于随会话数无限增长；LinkedHashMap 插入序淘汰最老的，重放只要最新值不受影响。
     */
    private static final int TODO_CACHE_MAX = 200;
    private final Map<String, Map<String, Object>> lastTodoBySession =
            Collections.synchronizedMap(new LinkedHashMap<String, Map<String, Object>>(16, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Map<String, Object>> eldest) {
                    return size() > TODO_CACHE_MAX;
                }
            });
    /** 离线消息箱存储（DB 后端，表声明见 database_config.xml 的 aiInbox） */
    private final InboxStore inboxStore = new InboxStore(this);

    public TLWebChatModule() { super(); }
    public TLWebChatModule(String name) { super(name); }
    public TLWebChatModule(String name, TLObjectFactory modulefactory) { super(name, modulefactory); }

    @Override
    protected TLBaseModule init() { return this; }

    @Override
    protected void setModuleParams() {
        super.setModuleParams();
        if (params == null) return;
        if (params.get("subscribeToolProgress") != null)
            subscribeToolProgress = "true".equals(params.get("subscribeToolProgress"));
        if (params.get("subscribeWorkflowProgress") != null)
            subscribeWorkflowProgress = "true".equals(params.get("subscribeWorkflowProgress"));
        if (params.get("serviceModule") != null) serviceModule = params.get("serviceModule");
        if (params.get("userModule") != null) userModule = params.get("userModule");
        if (params.get("allowAnonymousLogin") != null)
            allowAnonymousLogin = "true".equalsIgnoreCase(String.valueOf(params.get("allowAnonymousLogin")).trim());
        if (params.get("currentSessionTtlMs") != null) {
            try { currentSessionTtlMs = Math.max(60_000L, Long.parseLong(String.valueOf(params.get("currentSessionTtlMs")).trim())); }
            catch (NumberFormatException ignored) { }
        }
        if (params.get("userDataPurger") != null) userDataPurger = params.get("userDataPurger");
        if (params.get("uploadSizeMaxMB") != null) {
            try { uploadSizeMaxMB = Integer.parseInt(params.get("uploadSizeMaxMB")); } catch (NumberFormatException ignored) {}
        }
        if (params.get("uploadMaxFiles") != null) {
            try { uploadMaxFiles = Integer.parseInt(params.get("uploadMaxFiles").trim()); } catch (NumberFormatException ignored) {}
        }
        if (params.get("streamReplayMaxBytes") != null) {
            try { streamReplayMaxBytes = Long.parseLong(params.get("streamReplayMaxBytes").trim()); } catch (NumberFormatException ignored) {}
        }
        if (params.get("streamAttachMaxClients") != null) {
            try { streamAttachMaxClients = Integer.parseInt(params.get("streamAttachMaxClients").trim()); } catch (NumberFormatException ignored) {}
        }
        if (params.get("captchaTtlSeconds") != null) {
            try { captchaTtlSeconds = Integer.parseInt(params.get("captchaTtlSeconds").trim()); }
            catch (NumberFormatException ignored) { }
            if (captchaTtlSeconds < 30 || captchaTtlSeconds > 1800) {
                putLog("captchaTtlSeconds 超出 30-1800，使用默认值 300", LogLevel.WARN, "params");
                captchaTtlSeconds = 300;
            }
        }
        if (params.get("passwords") != null) {
            for (String entry : params.get("passwords").split(";")) {
                int c = entry.indexOf(':');
                if (c > 0) passwords.put(entry.substring(0, c).trim(), entry.substring(c + 1).trim());
            }
        }
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        String action = msg.getAction();
        if (CSRF_PROTECTED_ACTIONS.contains(action) && !isValidStateRequest())
            return outJson(failMap("非法请求来源（CSRF 校验失败）"), 403);
        // M-U4：WEB_AUTH_ACTIONS 在 web 请求上下文下同样要求已登录且启用（后端技能直连无 request 时不拦）
        if (getRequest() != null && !REQUIRES_ACTIVE_USER.contains(action)
                && WEB_AUTH_ACTIONS.contains(action)) {
            String uid = currentUserId();
            if (uid == null) return notLogin();
            if (!isUserActive(uid)) return outJson(failMap("账号已被禁用或不存在，请重新登录"), 401);
        }
        if (REQUIRES_ACTIVE_USER.contains(action)) {
            String uid = currentUserId();
            if (uid == null) return notLogin();
            if (!isUserActive(uid)) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("success", false);
                e.put("error", "账号已被禁用或不存在，请重新登录");
                e.put("errorCode", "account_disabled");
                return outJson(e, 401);
            }
            if (purgingUsers.contains(uid)) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("success", false);
                e.put("error", "账号数据正在被管理员删除");
                e.put("errorCode", "purge_in_progress");
                return outJson(e, 409);
            }
        }
        switch (msg.getAction()) {
            case "startWeb":
                subscribeApprovalEvents();
                subscribeToolProgressBus();
                subscribeWorkflowProgressBus();
                subscribeWorkflowApprovalBus();
                break;
            case STREAM_ONCHUNK:
                onStreamChunk(msg);
                break;
            case "approvalEvent":
                // ack 只在真正推送出去时才返回（非 null=已处理）；没推成功就返回 null/false，
                // 让发布方判定无人接收 → 转断点（不再有 stdout 兜底打印）
                return onApprovalEvent(msg) ? createMsg().setParam(RESULT, true) : null;
            // 审批结束（决策/超时后发布）：推关框指令，让残留弹框自行关闭
            case "approvalResolved":
                return onApprovalResolved(msg) ? createMsg().setParam(RESULT, true) : null;
            // ===== 后台任务（TLScheduleTaskSkill：会话归属登记 + msgBus 生命周期事件）=====
            case "registerTaskSession":
                return onRegisterTaskSession(msg);
            case "unregisterTaskSession":
                return onUnregisterTaskSession(msg);
            case "taskStarted":
            case "taskProgress":
            case "taskResult":
                // 任务生命周期事件（msgBus 订阅）：按 userId 推给其全部 SSE 连接
                return onTaskLifecycleEvent(msg) ? createMsg().setParam(RESULT, true) : null;
            // ===== 会话标题（agent 首轮自动起名 / 手动改名后广播）=====
            case "sessionTitle":
                return onSessionTitleEvent(msg) ? createMsg().setParam(RESULT, true) : null;
            // ===== 任务清单变更（TLTodoSkill 每次 write 发布；前端输入区上方清单条实时刷新）=====
            case "todoEvent":
                return onTodoEvent(msg) ? createMsg().setParam(RESULT, true) : null;
            // ===== 工具实时进度（执行器 → Agent → msgBus；只要状态，不含 output）=====
            case TOOL_PROGRESS_TOPIC:
                return onToolProgress(msg);
            // ===== 工作流节点进度（引擎 → 宿主 → msgBus；节点状态，不含产出）=====
            case WORKFLOW_PROGRESS_TOPIC:
                return onWorkflowProgress(msg);
            // ===== 图级 HITL：工作流暂停等待批准（WebUI 弹批准/放弃浮层）=====
            case WORKFLOW_APPROVAL_TOPIC:
                return onWorkflowApproval(msg);
            // ===== 框架路由入口（TLServletDispatch → TLWUrlMap → 本模块）=====
            case "session":
                return doSession();
            case "login":
                return doLogin(msg);
            case "logout":
                return doLogout(msg);
            case "register":
                return doRegister(msg);
            case "captcha":
                return doCaptcha();
            case "profile":
                return doProfile();
            case "profileUpdate":
                return doProfileUpdate(msg);
            case "changePassword":
                return doChangePassword(msg);
            case "avatar":
                return doAvatar(msg);
            case "users":
            case "usersCreate":
            case "usersUpdate":
            case "usersDelete":
            case "usersResetPassword":
                return doUserAdmin(msg);
            case "usersPurge":
                return doUsersPurge(msg);
            case "purgeUserLocal":
                return doPurgeUserLocal(msg);
            case "registerSettings":
                return doRegisterSettings();
            case "registerSettingsUpdate":
                return doRegisterSettingsUpdate(msg);
            case "personalizationSettings":
                return doPersonalizationSettings();
            case "personalizationSettingsUpdate":
                return doPersonalizationSettingsUpdate(msg);
            case "command":
                return doCommand(msg);
            case "chat":
                return doChat(msg);
            case "stopChat":
                return doStopChat(msg);
            case "steerChat":
                return doSteerChat(msg);
            case "upload":
                return doUpload();
            case "image":
                return doImage(msg);
            case "download":
                return doDownload(msg);
            case "workspaceList":
                return doWorkspaceList(msg);
            case "workspaceDelete":
                return doWorkspaceDelete(msg);
            case "workspaceMkdir":
                return doWorkspaceMkdir(msg);
            case "workspaceUpload":
                return doWorkspaceUpload();
            case "chatStream":
                return doChatStream(msg);
            case "streamAttach":
                return doStreamAttach(msg);
            case "events":
                return doEvents();
            case "registerSseChannel":
                return onRegisterSseChannel(msg);
            // ===== 当前活动会话（前端上报 / 定时任务技能查询）=====
            case "setCurrentSession":
                return onSetCurrentSession(msg);
            case "getCurrentSession":
                return onGetCurrentSession(msg);
            // ===== 用户在线状态 / 离线消息箱（技能投递与前端共用）=====
            case "getUserStatus":
                return onGetUserStatus(msg);
            case "inboxAdd":
                return onInboxAdd(msg);
            case "inboxList":
                return onInboxList(msg);
            case "inboxRead":
                return onInboxRead(msg);
            case "inboxDelete":
                return onInboxDelete(msg);
        }
        return null;
    }

    // ======================== 登录 ========================

    public Map<String, Object> login(String userId, String password) {
        return login(userId, password, null);
    }

    /**
     * 登录校验：配置了 userModule 时委托用户模块（PBKDF2 + 状态 + 最后登录）；
     * 模块缺失/未配置时回退旧 passwords 表。
     */
    public Map<String, Object> login(String userId, String password, String clientIP) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (userId == null || userId.trim().isEmpty()) {
            out.put("success", false);
            out.put("error", "请输入用户ID");
            return out;
        }
        userId = userId.trim();
        if (userModule != null && !userModule.isEmpty()) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("userId", userId);
            p.put("password", password == null ? "" : password);
            if (clientIP != null) p.put("clientIP", clientIP);
            TLMsg r = callUserModule("login", p);
            if (r != null) {
                boolean ok = r.parseBoolean("success", false);
                out.put("success", ok);
                if (!ok) {
                    out.put("error", r.getStringParam("error", "登录失败"));
                    // webui 边界收敛错误码：只透出 disabled/pending_approval/storage_error，
                    // 账号存在性类错误统一 login_failed
                    String code = r.getStringParam("errorCode", "");
                    if ("disabled".equals(code) || "storage_error".equals(code)
                            || "pending_approval".equals(code)) out.put("errorCode", code);
                    else out.put("errorCode", "login_failed");
                    return out;
                }
                out.put("userId", r.getStringParam("userId", userId));
                out.put("nickname", r.getStringParam("nickname", userId));
                out.put("roles", r.getListParam("roles", new ArrayList<>()));
                out.put("group", r.getStringParam("group", ""));
                out.put("bio", r.getStringParam("bio", ""));
                out.put("email", r.getStringParam("email", ""));
                out.put("avatar", r.getStringParam("avatar", ""));
                out.put("isAdmin", r.parseBoolean("isAdmin", false));
                return out;
            }
            if (passwords.isEmpty()) {
                out.put("success", false);
                out.put("error", "用户模块不可用，无法登录");
                return out;
            }
            if (!userModule.isEmpty())
                putLog("用户模块不可用，回退旧密码表登录", LogLevel.WARN);
        }
        if (!passwords.isEmpty()) {
            String pwd = passwords.get(userId);
            String input = password == null ? "" : password;
            // M-U8：统一错误文案 + 常量时间比较（不暴露账号是否存在/密码长度差异）
            if (pwd == null || !java.security.MessageDigest.isEqual(
                    pwd.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    input.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
                out.put("success", false);
                out.put("error", "用户名或密码错误");
                out.put("errorCode", "login_failed");
                return out;
            }
            out.put("success", true);
            out.put("userId", userId);
            return out;
        }
        // H-1：userModule 与 passwords 均未配置——默认拒绝（fail-closed）；仅显式 allowAnonymousLogin=true 放行
        if (!allowAnonymousLogin) {
            putLog("登录被拒绝：userModule/passwords 均未配置（如需匿名登录请显式配置 allowAnonymousLogin=true）",
                    LogLevel.ERROR, "login");
            out.put("success", false);
            out.put("error", "服务器未配置登录校验方式，已拒绝登录");
            out.put("errorCode", "login_not_configured");
            return out;
        }
        out.put("success", true);
        out.put("userId", userId);
        return out;
    }

    // ======================== 命令分发 ========================

    /**
     * 通用命令入口：action + params → agentService → {success, message, [error], [data]}。
     * data 递归转换为 JSON 友好结构（框架对象 → 字符串）。
     */
    public Map<String, Object> handleCommand(String userId, String action, Map<String, Object> params) {
        if (action == null || action.isEmpty()) return failMap("缺少 action");
        // 内部管理 action 不许经普通命令通道转发（防越权清用户数据）
        if (INTERNAL_ADMIN_ACTIONS.contains(action)) return failMap("不支持的命令");
        // M-U7：聊天/流式等只能走专用接口（带待批拦截、登录互斥、属主校验）；不得经 /api/command 绕过
        if (UI_ONLY_COMMAND_ACTIONS.contains(action))
            return failMap("该命令请通过专用接口调用");
        if (params != null) {
            // 过滤 webui/流式内部控制参数，防客户端透传内部字段
            Map<String, Object> clean = new LinkedHashMap<>(params);
            clean.remove("streamTarget");
            clean.remove("streamAction");
            clean.remove("streamResult");
            params = clean;
        }
        // 全局安装/卸载/参数修改/个性化管理动作：仅管理员可调用
        if (GLOBAL_ADMIN_ACTIONS.contains(action)) {
            if (userId == null || userId.isEmpty()) return failMap("未登录");
            if (!isAdmin(userId)) return failMap("需要管理员权限");
        }
        // 会话占用声明（webui 自身逻辑，不转发 agentService）：
        // 无 owner / 同 login → 登记占用；被其他 login 占用且未 force → occupied；force → 踢旧 + 转移
        if ("claimSession".equals(action)) {
            Map<String, Object> out = new LinkedHashMap<>();
            if (userId == null) return failMap("未登录");
            String sessionId = params != null ? String.valueOf(params.getOrDefault("sessionId", "")) : "";
            String loginId = params != null ? String.valueOf(params.getOrDefault("loginId", "")) : "";
            boolean force = params != null && Boolean.parseBoolean(String.valueOf(params.getOrDefault("force", false)));
            if (sessionId.isEmpty() || loginId.isEmpty()) return failMap("sessionId/loginId 必填");
            // 跨用户接管：先查内存属主（运行中会话），空闲会话再查 sessionManager 持久属主。
            // 同账号多浏览器（ownerUser == userId）不受影响，仍可 force 接管。
            String ownerUser = sessionOwner.get(sessionId);
            if ((ownerUser == null || ownerUser.isEmpty()) && serviceModule != null) {
                try {
                    TLMsg q = putMsg(serviceModule, createMsg().setAction("sessionOwner")
                            .setParam(AI_P_SESSIONID, sessionId));
                    // 查询故障 ≠ 无属主：故障时必须拒绝接管（旧实现吞异常 → ownerUser 为 null → 校验跳过）
                    if (q != null && q.parseBoolean("error", false)) {
                        putLog("claimSession 属主查询失败，拒绝接管: session=" + sessionId,
                                LogLevel.WARN);
                        return failMap("会话归属校验失败，请稍后重试");
                    }
                    if (q != null && q.parseBoolean("found", false))
                        ownerUser = q.getStringParam("owner", "");
                } catch (Exception e) {
                    putLog("claimSession 属主查询失败，拒绝接管: " + e, LogLevel.WARN);
                    return failMap("会话归属校验失败，请稍后重试");
                }
            }
            if (ownerUser != null && !ownerUser.isEmpty() && !ownerUser.equals(userId))
                return failMap("无权接管该会话");
            String owner = sessionLogin.get(sessionId);
            boolean occupied = owner != null && !owner.equals(loginId);
            putLog("claimSession: session=" + sessionId + " login=" + loginId
                    + " owner=" + owner + " force=" + force + " occupied=" + occupied, LogLevel.INFO);
            // 注意：data 必须用普通 LinkedHashMap——双花括号匿名子类（new LinkedHashMap(){{...}}）
            // 会被 Gson 序列化成 null（jsonDataOutInterface），前端 `!r.data` 静默返回，
            // 接管/被占用两个分支全失效（被踢的浏览器永远解不了锁，历史事故）
            if (occupied && !force) {
                out.put("success", true);
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("occupied", true);
                d.put("owner", owner);
                out.put("data", d);
                return out;
            }
            if (occupied) pushKicked(userId, sessionId, owner);   // 接管：旧登录下线（定向踢）
            putSessionLogin(sessionId, loginId, userId);
            out.put("success", true);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("occupied", false);
            d.put("kicked", occupied);
            out.put("data", d);
            return out;
        }
        // 当前活动会话上报（webui 自身逻辑，不转发 agentService——前端 /api/command 的消息
        // 默认发往 serviceModule，故必须在本地处理，否则 checkMsgAction 的 case 永远收不到）
        if ("setCurrentSession".equals(action)) {
            if (userId == null) return failMap("未登录");
            String sessionId = params != null && params.get("sessionId") != null
                    ? String.valueOf(params.get("sessionId")) : "";
            TLMsg r = onSetCurrentSession(createMsg().setParam("userId", userId).setParam("sessionId", sessionId));
            if (!r.parseBoolean(RESULT, false)) return failMap(r.getStringParam("error", "会话归属校验失败"));
            return okMap("ok");
        }
        // 离线消息箱（webui 自身逻辑，不转发 agentService）；
        // getUserStatus 亦为技能端在线判定入口（技能直接 putMsg 本模块，不经此处）
        if ("inboxList".equals(action) || "inboxRead".equals(action)
                || "inboxDelete".equals(action) || "getUserStatus".equals(action)) {
            if (userId == null) return failMap("未登录");
            TLMsg r;
            if ("inboxList".equals(action)) {
                r = onInboxList(createMsg().setParam("userId", userId)
                        .setParam("category", params != null ? params.get("category") : "all"));
            } else if ("inboxRead".equals(action)) {
                r = onInboxRead(createMsg().setParam("userId", userId)
                        .setParam("id", params != null ? params.get("id") : null));
            } else if ("inboxDelete".equals(action)) {
                r = onInboxDelete(createMsg().setParam("userId", userId)
                        .setParam("id", params != null ? params.get("id") : null)
                        .setParam("scope", params != null ? params.get("scope") : ""));
            } else {
                r = onGetUserStatus(createMsg().setParam("userId", userId));
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", r.parseBoolean(RESULT, false));
            out.put("message", r.getStringParam("message", "ok"));
            Object data = r.getParam("data");
            if (data != null) out.put("data", toJsonable(data));
            return out;
        }
        TLMsg msg = createMsg().setAction(action);
        if (params != null) {
            for (Map.Entry<String, Object> e : params.entrySet()) msg.setParam(e.getKey(), e.getValue());
        }
        // 身份以登录态为准：无条件覆盖客户端 params 里的 userId（webui 是单登录界面，
        // 任何 action 都不允许代他人发起）。此前"缺省才补"——客户端只要在 params 里带上
        // userId（如 createBackgroundTask），就能以他人身份建任务/读他人会话（越权）。
        // userId 来自 doLogin 写入 HttpSession（servlet sessionUserId / 本模块 currentUserId）。
        if (userId != null) {
            msg.setParam("userId", userId);
            // 身份双通道：工作流断点等命令只信任 systemArgs 里的 userId（归属 fail-closed
            // 校验）。只写 args 会导致 list 空结果 / resume forbidden。登录态同时覆盖两处，
            // 客户端 params 里伪造的 userId 在 args 处已被覆盖，systemArgs 无客户端入口。
            msg.setSystemParam("userId", userId);
        }
        TLMsg result;
        try {
            result = putMsg(serviceModule, msg);
        } catch (Exception e) {
            return failMap("命令执行异常: " + e.getMessage());
        }
        if (result == null) return failMap("agentService 无响应");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", result.parseBoolean("success", false));
        out.put("message", result.getStringParam("message", ""));
        if (result.containsParam("error")) out.put("error", result.getStringParam("error", ""));
        if (result.containsParam("data")) out.put("data", toJsonable(result.getParam("data")));
        // 审批已结束（不在册/已决策/超时）：前端据此关闭残留弹框（此前点任何按钮都报 already 且不关框）
        if (result.containsParam("approvalEnded")) out.put("approvalEnded", result.parseBoolean("approvalEnded", false));
        // 断点态审批的决策：前端据此自动续跑该会话（批准/拒绝后立即 resume）
        if (result.parseBoolean(AI_P_APPROVAL_DEFERRED, false)) {
            out.put("deferred", true);
            if (result.containsParam("sessionId")) out.put("sessionId", result.getStringParam("sessionId", ""));
        }
        // 放弃操作的断点丢弃结果：失败时前端要如实提示（卡片可能仍存在）
        if (result.containsParam("checkpointDiscarded")) {
            out.put("checkpointDiscarded", result.parseBoolean("checkpointDiscarded", true));
        }
        if (result.containsParam("checkpointError")) {
            out.put("checkpointError", result.getStringParam("checkpointError", ""));
        }
        // 透传最终回答（如 traceReplay 重放结果），供前端直接展示
        if (result.containsParam(AI_P_RESPONSE)) out.put("response", result.getStringParam(AI_P_RESPONSE, ""));
        // 会话正在跑：告诉前端可接入实时流（只读，不要求接管）
        if ("continue".equals(action) && out.get("data") instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> data = (Map<String, Object>) out.get("data");
            String sid = String.valueOf(data.getOrDefault("sessionId", ""));
            TLWebStreamHub hub = sid.isEmpty() ? null : streamHubs.get(streamKey(userId, sid));
            String loginId = params != null && params.get("loginId") != null
                    ? String.valueOf(params.get("loginId")) : "";
            enrichContinueData(data, hub, canSend(sessionLogin.get(sid), loginId));
        }
        return out;
    }

    // ======================== 聊天 ========================

    /**
     * 附件归一化：前端传的是相对 workspace/{userId}/ 的路径（如 uploads/saved.png），
     * 这里补成绝对路径再交 agent —— agent 侧 attachmentStore.register 接受本用户 workspace/data 内的真实文件。
     */
    @SuppressWarnings("unchecked")
    private static List<Object> normalizeAttachments(List<Object> attachments, String userId) {
        List<Object> norm = new ArrayList<>();
        for (Object o : attachments) {
            if (!(o instanceof Map)) continue;
            Map<String, Object> m = new LinkedHashMap<>((Map<String, Object>) o);
            Object p = m.get("path");
            if (p != null && !new java.io.File(String.valueOf(p)).isAbsolute()) {
                m.put("path", TLUserWorkspace.resolveUploadPath(userId, String.valueOf(p)).toString());
            }
            m.put("origin", "user");
            norm.add(m);
        }
        return norm;
    }

    /** 非流式聊天（阻塞）。resume=true 时从断点恢复（消息 = 断点时的用户消息）。
     *  attachments 为前端附件条目（path 为相对 data/{userId}/ 的路径，如 uploads/xxx.png），归一化后交 agent 登记 */
    public Map<String, Object> chat(String userId, String sessionId, String message,
                                    String reasoningMode, boolean resume, List<Object> attachments) {
        TLMsg msg = createMsg().setAction("chat")
                .setParam(AI_P_SESSIONID, sessionId)
                .setParam("userId", userId)
                .setParam(AI_P_USERMESSAGE, message);
        if (resume) msg.setParam("resume", true);
        if (reasoningMode != null && !reasoningMode.isEmpty()) msg.setParam(AI_P_REASONING_MODE, reasoningMode);
        if (attachments != null && !attachments.isEmpty()) msg.setParam(AI_P_ATTACHMENTS, normalizeAttachments(attachments, userId));
        sessionOwner.put(sessionId, userId);
        TLMsg result;
        try {
            result = putMsg(serviceModule, msg);
        } catch (Exception e) {
            return failMap("聊天异常: " + e.getMessage());
        }
        if (result == null) return failMap("agentService 无响应");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", result.parseBoolean("success", false));
        out.put("response", result.getStringParam(AI_P_RESPONSE, ""));
        out.put("sessionId", result.getStringParam(AI_P_SESSIONID, sessionId));
        out.put("cancelled", result.parseBoolean(AI_P_CANCELLED, false));
        if (result.containsParam(AI_P_REASONING)) out.put("reasoning", result.getStringParam(AI_P_REASONING, ""));
        // 结构化文件报告（非流式与流式 done 帧字段同名）
        if (result.containsParam(AI_P_TURN_FILES)) out.put("files", result.getParam(AI_P_TURN_FILES));
        if (result.containsParam(AI_P_TURN_DELETED_FILES)) out.put("deletedFiles", result.getParam(AI_P_TURN_DELETED_FILES));
        // 标准结果信封（人读回复仍走 response；信封供程序化调用/排障）
        if (result.containsParam(AI_P_AGENTRESULT))
            out.put("agentResult", result.getParam(AI_P_AGENTRESULT));
        Map<String, Object> tokens = new LinkedHashMap<>();
        tokens.put("prompt", result.getIntParam(AI_P_PROMPTTOKENS, 0));
        tokens.put("completion", result.getIntParam(AI_P_COMPLETIONTOKENS, 0));
        tokens.put("total", result.getIntParam(AI_P_TOTALTOKENS, 0));
        out.put("tokens", tokens);
        return out;
    }

    /** 流式聊天：创建一轮 hub → 挂 primary → 提交 chatStream。失败时关闭并摘除 hub */
    public Map<String, Object> beginChatStream(String userId, String sessionId, String message,
                                               String reasoningMode, boolean resume,
                                               List<Object> attachments, TLWebChannel channel) {
        String denyOwner = denyForeignSession(sessionId, userId);
        if (denyOwner != null) {
            channel.close();
            return failMap(denyOwner);
        }
        String key = streamKey(userId, sessionId);
        List<Object> norm = (attachments != null && !attachments.isEmpty())
                ? normalizeAttachments(attachments, userId) : null;
        TLWebStreamHub hub = new TLWebStreamHub(userId, sessionId, "", resume, message, norm,
                streamReplayMaxBytes, streamAttachMaxClients,
                h -> {
                    streamHubs.remove(key, h);
                    // M-U2：仅当该会话没有新的活跃 hub 时才清属主（防误清下一轮属主）
                    if (!streamHubs.containsKey(key)) sessionOwner.remove(sessionId, userId);
                });
        TLWebStreamHub existing = registerStreamHub(key, hub);
        if (existing != null) {
            channel.close();
            return failMap("该会话已有进行中的对话，请先停止");
        }
        if (!hub.setPrimary(channel)) {
            channel.close();
            streamHubs.remove(key, hub);
            return failMap("该会话已有进行中的对话，请先停止");
        }
        // M-U2：注册/挂通道期间另一线程可能 stop/closeAll 已关闭 hub——关闭后不得继续写属主/提交
        if (hub.isClosed()) {
            channel.close();
            streamHubs.remove(key, hub);
            if (!streamHubs.containsKey(key)) sessionOwner.remove(sessionId, userId);
            return failMap("该会话已有进行中的对话，请先停止");
        }
        sessionOwner.put(sessionId, userId);
        try {
            TLMsg msg = createMsg().setAction("chatStream")
                    .setParam(AI_P_SESSIONID, sessionId)
                    .setParam("userId", userId)
                    .setParam(AI_P_USERMESSAGE, message)
                    .setParam("streamTarget", getName())
                    .setParam("streamAction", STREAM_ONCHUNK);
            if (reasoningMode != null && !reasoningMode.isEmpty()) msg.setParam(AI_P_REASONING_MODE, reasoningMode);
            if (resume) msg.setParam("resume", true);
            if (norm != null) msg.setParam(AI_P_ATTACHMENTS, norm);
            TLMsg result = putMsg(serviceModule, msg);
            if (result == null || !result.parseBoolean("success", false)) {
                hub.closeAll("submit_failed");
                return failMap(result != null ? result.getStringParam("error", "") : "agentService 无响应");
            }
            // 新一轮已启动：通知该用户所有打开的页面自动只读接入
            pushStreamStarted(userId, sessionId, "", hub);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", true);
            return out;
        } catch (Exception e) {
            hub.closeAll("submit_failed");
            return failMap("流式提交异常: " + e.getMessage());
        }
    }

    /** 停止对话：发给 agentService + 关闭本轮 hub（primary+attaches 一并收尾） */
    public Map<String, Object> stopChat(String userId, String sessionId) {
        // 跨用户停止：运行中会话看内存属主；空闲/已结束会话查持久属主（与 claimSession 对称）。
        // 查询故障必须 fail-closed；持久属主可用的管理器查不到会话 → 拒绝（不能停未知会话）。
        String owner = sessionOwner.get(sessionId);
        boolean lookupSupported = false;
        if ((owner == null || owner.isEmpty()) && serviceModule != null) {
            try {
                TLMsg q = putMsg(serviceModule, createMsg().setAction("sessionOwner")
                        .setParam(AI_P_SESSIONID, sessionId));
                if (q != null && q.parseBoolean("error", false)) {
                    putLog("stopChat 属主查询失败，拒绝停止: session=" + sessionId, LogLevel.WARN);
                    return failMap("会话归属校验失败，请稍后重试");
                }
                lookupSupported = q != null && q.parseBoolean("supported", false);
                if (q != null && q.parseBoolean("found", false))
                    owner = q.getStringParam("owner", "");
            } catch (Exception e) {
                putLog("stopChat 属主查询失败，拒绝停止: " + e, LogLevel.WARN);
                return failMap("会话归属校验失败，请稍后重试");
            }
        }
        if (owner != null && !owner.isEmpty() && !owner.equals(userId))
            return failMap("无权停止该会话");
        if (lookupSupported && (owner == null || owner.isEmpty()))
            return failMap("会话不存在或不属于当前用户");
        try {
            putMsg(serviceModule, createMsg().setAction("stopChat")
                    .setParam(AI_P_SESSIONID, sessionId).setParam("userId", userId));
        } catch (Exception ignored) {}
        TLWebStreamHub hub = streamHubs.get(streamKey(userId, sessionId));
        if (hub != null) hub.closeAll("stopped");   // onClosed 负责摘除 map + sessionOwner
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("message", "已发送停止信号");
        return out;
    }

    // ======================== 框架路由（TLServletDispatch → TLWUrlMap）=======================

    /** 当前登录用户：HttpSession attribute "userId"（登录 action 写入，与前端会话共用） */
    private String currentUserId() {
        HttpServletRequest req = getRequest();
        if (req == null) return null;
        HttpSession s = req.getSession(false);
        return s != null ? (String) s.getAttribute("userId") : null;
    }

    /**
     * 状态变更请求校验（按序）：
     * - 会话已发放 token → 任何请求（含无 Origin/Referer 的 GET/curl）都必须带匹配的
     *   X-CSRF-Token；尚未发放 token（如首次登录/注册）时 token 校验放行；
     * - 有 Origin/Referer → 必须同源（"null" 一律拒绝）；
     * - 无来源头（脚本/非浏览器）→ token 已通过即可。
     */
    private boolean isValidStateRequest() {
        HttpServletRequest req = getRequest();
        if (req == null) return true;
        // 会话已发放 token 时，状态变更请求必须带匹配的 X-CSRF-Token（含无 Origin 的 GET/curl）
        if (!csrfTokenMatches(req)) return false;
        String origin = req.getHeader("Origin");
        String referer = req.getHeader("Referer");
        String source = null;
        if (origin != null) {
            if ("null".equalsIgnoreCase(origin)) return false;   // 沙箱 iframe / file://
            if (!origin.isEmpty()) source = origin;
        }
        if (source == null && referer != null) {
            if ("null".equalsIgnoreCase(referer)) return false;
            if (!referer.isEmpty()) source = referer;
        }
        if (source == null) return true;   // 无来源头：token 已通过即可（脚本/非浏览器）
        return isSameOrigin(req, source);
    }

    private boolean isSameOrigin(HttpServletRequest req, String source) {
        try {
            java.net.URI u = java.net.URI.create(source);
            String host = u.getHost();
            if (host == null || !host.equalsIgnoreCase(req.getServerName())) return false;
            int port = u.getPort();
            if (port == -1) port = "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
            if (port != req.getServerPort()) return false;
            String scheme = u.getScheme();
            return scheme == null || scheme.equalsIgnoreCase(req.getScheme());
        } catch (Exception e) {
            return false;
        }
    }

    private boolean csrfTokenMatches(HttpServletRequest req) {
        HttpSession s = req.getSession(false);
        if (s == null) return true;                       // 尚未建立会话（登录/注册首请求）
        Object expected = s.getAttribute("csrfToken");
        if (expected == null || expected.toString().isEmpty()) return true; // 旧会话尚未发放
        String actual = req.getHeader("X-CSRF-Token");
        if (actual == null) return false;
        return java.security.MessageDigest.isEqual(
                expected.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                actual.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** 会话级 CSRF token：登录/已登录会话首次访问时生成。 */
    private String ensureCsrfToken(HttpSession session) {
        Object existing = session.getAttribute("csrfToken");
        if (existing != null && !existing.toString().isEmpty()) return existing.toString();
        byte[] bytes = new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        String token = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        session.setAttribute("csrfToken", token);
        return token;
    }

    private String clientIP() {
        HttpServletRequest req = getRequest();
        return req == null ? "" : req.getRemoteAddr();
    }

    /** 调用用户模块；模块不存在/异常返回 null（IGNOREMODULEISNULL 防止框架 shutdown）。 */
    private TLMsg callUserModule(String action, Map<String, Object> params) {
        if (userModule == null || userModule.isEmpty()) return null;
        TLMsg m = createMsg().setAction(action).setSystemParam(IGNOREMODULEISNULL, true);
        if (params != null) {
            for (Map.Entry<String, Object> e : params.entrySet()) m.setParam(e.getKey(), e.getValue());
        }
        // M-UB3：调用方身份经 systemArgs 注入（与 args 冲突由用户模块拒绝；客户端 params 无法伪造 systemArgs）
        if (params != null && params.containsKey("operatorId"))
            m.setSystemParam("operatorId", params.get("operatorId"));
        try {
            TLMsg r = putMsg(userModule, m);
            if (r != null && r.containsParam(IGNOREMODULEISNULL)
                    && !r.parseBoolean(IGNOREMODULEISNULL, true)) {
                putLog("用户模块不存在: " + userModule, LogLevel.WARN);
                return null;
            }
            return r;
        } catch (Exception e) {
            putLog("用户模块调用失败: " + e, LogLevel.WARN);
            return null;
        }
    }

    private boolean isAdmin(String userId) {
        TLMsg r = callUserModule("isAdmin", Map.of("userId", userId));
        return r != null && r.parseBoolean("admin", false);
    }

    /** 账号是否启用；用户模块未配置/缺失时保持旧行为（true）；查询故障按在线处理（避免全局登出）。 */
    private boolean isUserActive(String userId) {
        TLMsg d = callUserModule("getUserStatus", Map.of("userId", userId));
        if (d == null) return true;
        if (!d.containsParam("found")) {
            putLog("用户状态查询失败，按在线处理: " + d.getStringParam("errorCode", ""), LogLevel.WARN);
            return true;
        }
        if (!d.parseBoolean("found", false)) return false;
        return d.getIntParam("status", 0) == 1;
    }

    /**
     * 登录页注册策略：用户模块缺失/故障时回退旧行为（允许注册、注册即启用）。
     * 只影响页面展示，最终仍由用户模块 register 强制校验。
     */
    private Map<String, Object> registerPolicy() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("allowRegister", true);
        out.put("registerNeedApproval", false);
        out.put("loginCaptcha", true);
        TLMsg r = callUserModule("getRegisterPolicy", null);
        if (r != null && r.parseBoolean("success", false)) {
            out.put("allowRegister", r.parseBoolean("allowRegister", true));
            out.put("registerNeedApproval", r.parseBoolean("registerNeedApproval", false));
            out.put("loginCaptcha", r.parseBoolean("loginCaptcha", true));
        }
        return out;
    }

    /** 验证码开关以用户模块 ai_settings 为准（管理页运行期可改）；用户模块缺失时默认开启。 */
    private boolean captchaEnabled() {
        TLMsg r = callUserModule("getRegisterPolicy", null);
        if (r != null && r.parseBoolean("success", false))
            return r.parseBoolean("loginCaptcha", true);
        return true;
    }

    /** 用户模块返回的存储故障映射为 503（服务暂不可用），其余失败保持既定状态码。 */
    private Integer clientStatus(TLMsg r, int defaultStatus) {
        return r != null && "storage_error".equals(r.getStringParam("errorCode", ""))
                ? Integer.valueOf(503) : Integer.valueOf(defaultStatus);
    }

    private Map<String, Object> authResult(TLMsg r, boolean includeUser) {
        Map<String, Object> out = new LinkedHashMap<>();
        boolean ok = r != null && r.parseBoolean("success", false);
        out.put("success", ok);
        if (!ok) {
            out.put("error", r == null ? "用户模块未启用" : r.getStringParam("error", "操作失败"));
            if (r != null && r.containsParam("errorCode")) out.put("errorCode", r.getStringParam("errorCode", ""));
            return out;
        }
        if (includeUser) {
            out.put("userId", r.getStringParam("userId", ""));
            out.put("nickname", r.getStringParam("nickname", ""));
            out.put("roles", r.getListParam("roles", new ArrayList<>()));
            out.put("group", r.getStringParam("group", ""));
            out.put("bio", r.getStringParam("bio", ""));
            out.put("email", r.getStringParam("email", ""));
            out.put("avatar", r.getStringParam("avatar", ""));
            out.put("isAdmin", r.parseBoolean("isAdmin", false));
        }
        // 注册结果：审核开启时新账号是待审核态（status=2），前端据此不自动登录
        if (r.containsParam("pendingApproval"))
            out.put("pendingApproval", r.parseBoolean("pendingApproval", false));
        if (r.containsParam("status"))
            out.put("status", r.getIntParam("status", 1));
        return out;
    }

    /** 统一 JSON 输出：outData → jsonClient → jsonDataOutInterface；httpStatus 可选（如 401） */
    private TLMsg outJson(Map<String, Object> data, Integer httpStatus) {
        setThreadData("client", "jsonClient");   // 未配 clientType 的 url（如 /upload）也走 JSON 输出
        outData od = creatOutDataMsg();
        od.addMapData(data);
        TLMsg moduleMsg = createMsg().setAction("putOutData").setParam("outData", od);
        if (httpStatus != null) moduleMsg.setParam("httpStatus", httpStatus);
        return putMsg(getClient(), moduleMsg);
    }

    private TLMsg notLogin() {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("success", false);
        e.put("error", "未登录");
        return outJson(e, 401);
    }

    private TLMsg doSession() {
        String userId = currentUserId();
        Map<String, Object> out = new LinkedHashMap<>();
        if (userId != null && (purgingUsers.contains(userId) || !isUserActive(userId))) {
            // 禁用/删除/正在彻底删除的会话清理：关闭事件通道、清在线标记与清单缓存（刻意不释放 sessionLogin、
            // 不处理待批审批——账号已失效，重登会被登录层拒绝）
            closeEventsChannel(userId);
            currentSessionByUser.remove(userId);
            clearTodoCacheOf(userId);
            try {
                HttpSession s = getRequest().getSession(false);
                if (s != null) s.invalidate();
            } catch (Exception ignored) { }
            userId = null;
        }
        out.put("loggedIn", userId != null);
        Map<String, Object> policy = registerPolicy();
        out.put("allowRegister", policy.get("allowRegister"));
        out.put("registerNeedApproval", policy.get("registerNeedApproval"));
        out.put("loginCaptcha", policy.get("loginCaptcha"));
        Map<String, Object> personalPolicy = personalizationPolicyForUi();
        out.put("userPersonalization", Boolean.TRUE.equals(personalPolicy.get("enabled")));
        out.put("personalizationPolicy", personalPolicy);
        if (userId != null) {
            out.put("userId", userId);
            out.put("csrfToken", ensureCsrfToken(getRequest().getSession(true)));
            TLMsg d = callUserModule("getUserDetail", Map.of("userId", userId, "operatorId", userId));
            if (d != null && d.parseBoolean("found", false)) {
                out.put("user", toJsonable(d.getMapParam("user", null)));
                out.put("isAdmin", isAdmin(userId));
            }
        }
        return outJson(out, null);
    }

    /** 验证码图片（未登录可访问；loginCaptcha=false 时 404）。输出方式仿 doAvatar。 */
    private TLMsg doCaptcha() {
        HttpServletRequest req = getRequest();
        HttpServletResponse resp = getResponse();
        if (req == null || resp == null) return null;
        if (!captchaEnabled()) {
            resp.setStatus(404);
            return null;
        }
        String code = TLCaptcha.randomCode();
        TLCaptcha.issue(req.getSession(true), code,
                System.currentTimeMillis() + captchaTtlSeconds * 1000L);
        byte[] png;
        try {
            png = TLCaptcha.renderPng(code);
        } catch (RuntimeException e) {
            putLog("验证码图片生成失败: " + e, LogLevel.WARN);
            resp.setStatus(500);
            return null;
        }
        try {
            resp.setContentType("image/png");
            resp.setContentLength(png.length);
            resp.setHeader("Cache-Control", "no-store, no-cache, must-revalidate");
            resp.setHeader("Pragma", "no-cache");
            resp.setDateHeader("Expires", 0);
            resp.setHeader("X-Content-Type-Options", "nosniff");
            resp.getOutputStream().write(png);
            resp.getOutputStream().flush();
        } catch (Exception e) {
            putLog("验证码输出失败: " + e, LogLevel.WARN);
        }
        return null;
    }

    /**
     * 登录侧验证码校验：先消费注册成功的一次性登录通行证（注册时验证码已消费），
     * 否则要求提交正确的 captcha。返回 null 表示通过；开关关闭/非请求线程不拦。
     */
    private TLCaptcha.Check checkLoginCaptcha(TLMsg msg) {
        if (!captchaEnabled()) return null;
        HttpServletRequest req = getRequest();
        if (req == null) {
            // 开关开启但拿不到请求：fail-closed，不能静默跳过验证码
            return new TLCaptcha.Check("captcha_expired", "验证码不可用，请刷新页面");
        }
        long now = System.currentTimeMillis();
        // 通行证绑定注册用户：不能拿 A 注册后的通行证登录 B
        String userId = msg.getStringParam("userId", "");
        if (TLCaptcha.takeLoginPass(req.getSession(false), userId, now)) return null;
        return TLCaptcha.verify(req.getSession(false),
                msg.getStringParam("captcha", ""), true, now);
    }

    private TLMsg captchaFail(TLCaptcha.Check err) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", false);
        out.put("error", err.message);
        out.put("errorCode", err.code);
        return outJson(out, 400);
    }

    /** M-U8：登录失败节流（同 userId+IP 5 分钟内 5 次失败 → 429，成功清零） */
    private boolean loginThrottled(String userId, String ip) {
        String key = (userId == null ? "" : userId.trim()) + "|" + (ip == null ? "" : ip);
        java.util.ArrayDeque<Long> q = loginFailures.get(key);
        if (q == null) return false;
        long cutoff = System.currentTimeMillis() - 5 * 60 * 1000L;
        synchronized (q) {
            while (!q.isEmpty() && q.peekFirst() < cutoff) q.pollFirst();
            if (q.size() < 5) return false;
            return true;
        }
    }

    private void recordLoginFailure(String userId, String ip) {
        String key = (userId == null ? "" : userId.trim()) + "|" + (ip == null ? "" : ip);
        java.util.ArrayDeque<Long> q = loginFailures.computeIfAbsent(key, k -> new java.util.ArrayDeque<>());
        synchronized (q) {
            q.addLast(System.currentTimeMillis());
            while (q.size() > 50) q.pollFirst();
        }
        if (loginFailures.size() > 10000) {   // 防 key 空间无界增长
            long cutoff = System.currentTimeMillis() - 5 * 60 * 1000L;
            loginFailures.entrySet().removeIf(e -> {
                java.util.ArrayDeque<Long> d = e.getValue();
                synchronized (d) { return d.isEmpty() || d.peekLast() < cutoff; }
            });
        }
    }

    private void clearLoginFailures(String userId, String ip) {
        loginFailures.remove((userId == null ? "" : userId.trim()) + "|" + (ip == null ? "" : ip));
    }

    private TLMsg doLogin(TLMsg msg) {
        String ip = clientIP();
        String rawUid = msg.getParam("userId") != null ? String.valueOf(msg.getParam("userId")) : null;
        if (loginThrottled(rawUid, ip)) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("success", false);
            e.put("error", "登录失败次数过多，请 5 分钟后再试");
            e.put("errorCode", "too_many_attempts");
            return outJson(e, 429);
        }
        TLCaptcha.Check captcha = checkLoginCaptcha(msg);
        if (captcha != null) return captchaFail(captcha);
        String userId = rawUid;
        String password = msg.getParam("password") != null ? String.valueOf(msg.getParam("password")) : null;
        if (userId != null && purgingUsers.contains(userId.trim())) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("success", false);
            e.put("error", "账号数据正在被管理员删除");
            e.put("errorCode", "purge_in_progress");
            return outJson(e, 409);
        }
        Map<String, Object> r = login(userId, password, ip);
        if (Boolean.TRUE.equals(r.get("success"))) {
            clearLoginFailures(userId, ip);
            try { getRequest().changeSessionId(); } catch (Exception ignored) { }
            HttpSession session = getRequest().getSession(true);
            session.removeAttribute("csrfToken");
            String csrfToken = ensureCsrfToken(session);
            session.setAttribute("userId", r.get("userId"));
            r.put("csrfToken", csrfToken);
            return outJson(r, null);
        }
        recordLoginFailure(userId, ip);
        // 存储故障是服务端问题（503），其余登录失败统一 401
        return outJson(r, "storage_error".equals(String.valueOf(r.get("errorCode"))) ? 503 : 401);
    }

    private TLMsg doLogout(TLMsg msg) {
        String userId = currentUserId();
        if (userId == null) return notLogin();
        closeEventsChannel(userId);
        // 清除在线标记：离线判定（getUserStatus）依据 currentSessionByUser，
        // 不清则退出后任务仍判"在线"，离线消息箱永远收不到东西
        currentSessionByUser.remove(userId);
        currentSessionAt.remove(userId);
        deferPendingApprovals(userId);    // 退出转断点：待批审批保持待批，等重登后处理（取代"退出即拒"）
        clearTodoCacheOf(userId);         // 任务清单缓存同理：换用户/重登不串上一用户的清单
        // 刻意不清 taskSessions / sessionOwner：退出后后台任务仍在运行——
        // 任务期间的审批路由、"来自后台任务"标记、重登后的断点重放都依赖它们。
        // 任务结束由 TLScheduleTaskSkill.finishTask → unregisterTaskSession 清理；
        // 会话级 sessionOwner 在流结束时由 onStreamChunk 清理。
        // 释放本登录占用的会话（loginId 为空则释放该用户全部占用，兼容旧前端）；
        // 只动属于当前用户的会话（sessionOwner 归属校验），其他登录/用户的占用保留
        String loginId = msg.getStringParam("loginId", "");
        java.util.List<String> release = new java.util.ArrayList<>();
        for (Map.Entry<String, String> e : sessionLogin.entrySet()) {
            String sid = e.getKey();
            String ownerUser = sessionLoginOwner.get(sid);
            if (ownerUser == null || ownerUser.isEmpty()) ownerUser = sessionOwner.get(sid);
            if (ownerUser != null && !ownerUser.isEmpty() && !ownerUser.equals(userId)) continue;
            if (loginId.isEmpty() || loginId.equals(e.getValue())) release.add(sid);
        }
        for (String sid : release) removeSessionLogin(sid);
        HttpSession s = getRequest().getSession(false);
        if (s != null) s.invalidate();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("message", "已退出");
        return outJson(out, null);
    }

    // ======================== 用户（注册/资料/管理） ========================

    private TLMsg doRegister(TLMsg msg) {
        HttpServletRequest req = getRequest();
        long now = System.currentTimeMillis();
        boolean captchaOn = captchaEnabled();
        if (captchaOn) {
            if (req == null) {
                return captchaFail(new TLCaptcha.Check("captcha_expired",
                        "验证码不可用，请刷新页面"));
            }
            TLCaptcha.Check captcha = TLCaptcha.verify(req.getSession(false),
                    msg.getStringParam("captcha", ""), true, now);
            if (captcha != null) return captchaFail(captcha);
        }
        Map<String, Object> p = new LinkedHashMap<>();
        for (String k : new String[]{"userId", "password", "nickname", "bio", "email"}) {
            if (msg.containsParam(k)) p.put(k, msg.getParam(k));
        }
        TLMsg r = callUserModule("register", p);
        if (r == null) return outJson(failMap("用户模块未启用"), null);
        Map<String, Object> out = authResult(r, true);
        if (Boolean.TRUE.equals(out.get("success"))) {
            // 注册成功即消费了验证码：给紧随其后的自动登录一次性通行证（60s）
            if (captchaOn && req != null) {
                String registered = out.get("userId") != null
                        ? String.valueOf(out.get("userId"))
                        : msg.getStringParam("userId", "");
                TLCaptcha.markLoginPass(req.getSession(true), registered, now);
            }
            return outJson(out, null);
        }
        return outJson(out, clientStatus(r, 400));
    }

    private TLMsg doProfile() {
        String uid = currentUserId();
        if (uid == null) return notLogin();
        TLMsg d = callUserModule("getUserDetail", Map.of("userId", uid, "operatorId", uid));
        Map<String, Object> out = new LinkedHashMap<>();
        if (d == null) return outJson(failMap("用户模块未启用"), null);
        if ("storage_error".equals(d.getStringParam("errorCode", "")))
            return outJson(failMap("用户数据暂时不可用，请稍后重试"), 503);
        boolean found = d.parseBoolean("found", false);
        out.put("success", found);
        if (found) {
            out.put("user", toJsonable(d.getMapParam("user", null)));
            out.put("isAdmin", isAdmin(uid));
        } else {
            out.put("error", "用户不存在");
        }
        return outJson(out, null);
    }

    private TLMsg doProfileUpdate(TLMsg msg) {
        String uid = currentUserId();
        if (uid == null) return notLogin();
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("userId", uid);
        p.put("operatorId", uid);
        for (String k : new String[]{"nickname", "bio", "email"}) {
            if (msg.containsParam(k)) p.put(k, msg.getParam(k));
        }
        if (msg.containsParam("avatar")) p.put("avatar", msg.getStringParam("avatar", ""));
        TLMsg r = callUserModule("updateProfile", p);
        if (r == null) return outJson(failMap("用户模块未启用"), null);
        Map<String, Object> out = authResult(r, false);
        if (Boolean.TRUE.equals(out.get("success"))) out.put("user", toJsonable(r.getParam("user")));
        return outJson(out, Boolean.TRUE.equals(out.get("success")) ? null : clientStatus(r, 400));
    }

    private TLMsg doChangePassword(TLMsg msg) {
        String uid = currentUserId();
        if (uid == null) return notLogin();
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("userId", uid);
        p.put("oldPassword", msg.getStringParam("oldPassword", ""));
        p.put("newPassword", msg.getStringParam("newPassword", ""));
        TLMsg r = callUserModule("changePassword", p);
        if (r == null) return outJson(failMap("用户模块未启用"), null);
        Map<String, Object> out = authResult(r, false);
        return outJson(out, Boolean.TRUE.equals(out.get("success")) ? null : clientStatus(r, 400));
    }

    private TLMsg doAvatar(TLMsg msg) {
        String self = currentUserId();
        if (self == null) return notLogin();
        String target = msg.getStringParam("userId", "");
        if (target.isEmpty()) {
            HttpServletRequest req = getRequest();
            if (req != null) {
                String q = req.getParameter("userId");
                if (q != null) target = q;
            }
        }
        if (target.isEmpty()) target = self;
        if (!target.equals(self) && !isAdmin(self))
            return outJson(failMap("无权查看该用户头像"), 403);
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("userId", target);
        p.put("operatorId", self);
        TLMsg r = callUserModule("getAvatar", p);
        if (r != null && "storage_error".equals(r.getStringParam("errorCode", "")))
            return outJson(failMap("用户数据暂时不可用，请稍后重试"), 503);
        String dataUrl = r == null ? "" : r.getStringParam("avatar", "");
        if (dataUrl.isEmpty()) {
            javax.servlet.http.HttpServletResponse resp = getResponse();
            if (resp != null) resp.setStatus(404);
            return null;
        }
        int comma = dataUrl.indexOf(',');
        int semicolon = dataUrl.indexOf(';');
        String mime = comma > 5 && semicolon > 5
                ? dataUrl.substring(5, semicolon) : "image/png";
        // MIME 白名单：只回图片类型，防止服务端把任意声明类型（如 text/html）当头像输出
        if (!("image/png".equals(mime) || "image/jpeg".equals(mime) || "image/webp".equals(mime))) {
            javax.servlet.http.HttpServletResponse resp = getResponse();
            if (resp != null) resp.setStatus(404);
            return null;
        }
        try {
            byte[] bytes = java.util.Base64.getDecoder().decode(dataUrl.substring(comma + 1));
            javax.servlet.http.HttpServletResponse resp = getResponse();
            if (resp == null) return null;
            resp.setContentType(mime);
            resp.setContentLength(bytes.length);
            resp.setHeader("Cache-Control", "no-store");
            resp.setHeader("X-Content-Type-Options", "nosniff");
            resp.getOutputStream().write(bytes);
            resp.getOutputStream().flush();
        } catch (Exception e) {
            putLog("avatar serve failed: " + e, LogLevel.WARN);
            javax.servlet.http.HttpServletResponse resp = getResponse();
            if (resp != null) resp.setStatus(404);
        }
        return null;
    }

    private TLMsg doUserAdmin(TLMsg msg) {
        String uid = currentUserId();
        if (uid == null) return notLogin();
        if (!isAdmin(uid)) return outJson(failMap("需要管理员权限"), 403);
        String action = msg.getAction();
        String targetAction;
        String[] fields;
        switch (action) {
            case "users":
                targetAction = "listUsers";
                fields = new String[]{"keyword", "status", "page", "pageSize"};
                break;
            case "usersCreate":
                targetAction = "createUser";
                fields = new String[]{"userId", "password", "nickname", "roles", "group", "bio", "email", "status"};
                break;
            case "usersUpdate":
                targetAction = "updateUser";
                fields = new String[]{"userId", "nickname", "roles", "group", "bio", "email", "status"};
                break;
            case "usersDelete":
                targetAction = "deleteUser";
                fields = new String[]{"userId"};
                break;
            case "usersResetPassword":
                targetAction = "resetPassword";
                fields = new String[]{"userId", "newPassword"};
                break;
            default:
                return outJson(failMap("不支持的用户管理操作: " + action), 400);
        }
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("operatorId", uid);
        for (String k : fields) {
            if (msg.containsParam(k)) p.put(k, msg.getParam(k));
        }
        TLMsg r = callUserModule(targetAction, p);
        if (r == null) return outJson(failMap("用户模块未启用"), null);
        Map<String, Object> out = new LinkedHashMap<>();
        boolean ok = r.parseBoolean("success", false);
        out.put("success", ok);
        if (!ok) {
            out.put("error", r.getStringParam("error", "操作失败"));
            if (r.containsParam("errorCode")) out.put("errorCode", r.getStringParam("errorCode", ""));
            return outJson(out, clientStatus(r, 400));
        }
        if (r.containsParam("total")) out.put("total", r.getIntParam("total", 0));
        if (r.containsParam("users")) out.put("users", toJsonable(r.getParam("users")));
        if (r.containsParam("user")) out.put("user", toJsonable(r.getParam("user")));
        return outJson(out, null);
    }

    // ======================== 彻底删除用户数据（管理员） ========================

    private TLMsg doUsersPurge(TLMsg msg) {
        String uid = currentUserId();
        if (uid == null) return notLogin();
        if (!isAdmin(uid)) return outJson(failMap("需要管理员权限"), 403);
        String target = msg.getStringParam("userId", "").trim();
        String confirm = msg.getStringParam("confirmUserId", "").trim();
        if (target.isEmpty()) return outJson(failMap("缺少 userId"), 400);
        if (!confirm.equals(target)) return outJson(failMap("确认用户名不匹配"), 400);
        TLMsg r = callPurger("purgeUser", target, confirm, uid);
        if (r == null) return outJson(failMap("用户数据清理模块未启用"), 503);
        boolean ok = r.parseBoolean("success", false);
        boolean partial = r.parseBoolean("partial", false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", ok);
        out.put("partial", partial);
        if (!ok) {
            out.put("error", r.getStringParam("error", "彻底删除失败"));
            if (r.containsParam("errorCode")) out.put("errorCode", r.getStringParam("errorCode", ""));
        }
        if (r.containsParam("userId")) out.put("userId", r.getStringParam("userId", target));
        if (r.containsParam("counts")) out.put("counts", toJsonable(r.getParam("counts")));
        if (r.containsParam("warnings")) out.put("warnings", toJsonable(r.getParam("warnings")));
        if (r.containsParam("failures")) out.put("failures", toJsonable(r.getParam("failures")));
        return outJson(out, ok || partial ? null : purgeStatus(r));
    }

    private TLMsg callPurger(String action, String target, String confirm, String operator) {
        if (userDataPurger == null || userDataPurger.isEmpty()) return null;
        TLMsg m = createMsg().setAction(action)
                .setParam("operatorId", operator)
                .setParam("userId", target)
                .setParam("confirmUserId", confirm)
                .setSystemParam(IGNOREMODULEISNULL, true);
        try { return putMsg(userDataPurger, m); } catch (Exception e) { return null; }
    }

    private Integer purgeStatus(TLMsg r) {
        String code = r.getStringParam("errorCode", "");
        if ("purge_in_progress".equals(code)) return 409;
        if ("user_module_unavailable".equals(code) || "storage_error".equals(code)) return 503;
        if ("forbidden".equals(code) || "self_forbidden".equals(code) || "last_admin".equals(code))
            return 403;
        return 400;
    }

    /**
     * 编排器回调（仅内部 systemParam _internalPurge=true 可达；不配 urlMap）。
     * begin 关入口+清在线态；data 删消息箱+任务会话引用；end 解除 purging。
     */
    private TLMsg doPurgeUserLocal(TLMsg msg) {
        if (!Boolean.TRUE.equals(msg.getSystemParam("_internalPurge"))) return null;
        String phase = msg.getStringParam("phase", "");
        String userId = msg.getStringParam("userId", "");
        if (userId.isEmpty()) return null;
        // 内部消息：绝不能走 outJson（会占用当前 HTTP 请求的响应流，编排器也拿不到 RESULT）
        if ("begin".equals(phase)) {
            purgingUsers.add(userId);
            closeEventsChannel(userId);
            java.util.List<String> streamKeys = new java.util.ArrayList<>();
            for (String k : streamHubs.keySet())
                if (k.startsWith(userId + ":")) streamKeys.add(k);
            for (String k : streamKeys) {
                TLWebStreamHub h = streamHubs.get(k);
                if (h != null) h.closeAll("purge");
            }
            java.util.List<String> owned = new java.util.ArrayList<>();
            for (Map.Entry<String, String> e : sessionOwner.entrySet())
                if (userId.equals(e.getValue())) owned.add(e.getKey());
            for (String sid : owned) {
                sessionOwner.remove(sid);
                removeSessionLogin(sid);
            }
            // 幽灵占用：流已结束（sessionOwner 已摘）但 sessionLogin 仍残留的会话按属主一并清
            int logins = clearSessionLoginsOfUser(userId);
            currentSessionByUser.remove(userId);
            clearTodoCacheOf(userId);
            return createMsg().setParam(RESULT, true)
                    .setParam("streamWritersClosed", streamKeys.size())
                    .setParam("sessionLoginsRemoved", logins);
        }
        if ("data".equals(phase)) {
            int inbox = inboxStore.countAll(userId);
            boolean inboxOk = inboxStore.deleteAll(userId);
            java.util.List<String> execs = new java.util.ArrayList<>();
            for (Map.Entry<String, TaskSessionInfo> e : taskSessions.entrySet()) {
                TaskSessionInfo info = e.getValue();
                if (info != null && userId.equals(info.userId)) execs.add(e.getKey());
            }
            for (String exec : execs) {
                taskSessions.remove(exec);
                sessionOwner.remove(exec);
                removeSessionLogin(exec);
                TLWebStreamHub h = streamHubs.remove(userId + ":" + exec);
                if (h != null) h.closeAll("purge");
            }
            java.util.List<String> owned = new java.util.ArrayList<>();
            for (Map.Entry<String, String> e : sessionOwner.entrySet())
                if (userId.equals(e.getValue())) owned.add(e.getKey());
            for (String sid : owned) {
                sessionOwner.remove(sid);
                removeSessionLogin(sid);
            }
            clearSessionLoginsOfUser(userId);   // 幽灵 sessionLogin（流已结束无 sessionOwner）也清
            currentSessionByUser.remove(userId);
            clearTodoCacheOf(userId);
            return createMsg().setParam(RESULT, inboxOk)
                    .setParam("inboxRows", inbox)
                    .setParam("inboxDeleted", inboxOk)
                    .setParam("taskSessionsRemoved", execs.size());
        }
        if ("end".equals(phase)) {
            purgingUsers.remove(userId);
            return createMsg().setParam(RESULT, true);
        }
        return createMsg().setParam(RESULT, false).setParam("error", "unknown_phase");
    }

    // ======================== 个性化功能开关（管理员） ========================

    @SuppressWarnings("unchecked")
    private Map<String, Object> personalizationPolicyForUi() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", false);
        if (serviceModule == null || serviceModule.isEmpty()) return out;
        try {
            TLMsg r = putMsg(serviceModule, createMsg().setAction("personalizationPolicy")
                    .setSystemParam(IGNOREMODULEISNULL, true));
            if (r != null && r.parseBoolean("success", false)) {
                Object data = r.getParam("data");
                if (data instanceof Map) out.putAll((Map<String, Object>) data);
            }
        } catch (Exception e) {
            putLog("personalizationPolicyForUi failed: " + e, LogLevel.WARN);
        }
        return out;
    }

    private TLMsg doPersonalizationSettings() {
        String uid = currentUserId();
        if (uid == null) return notLogin();
        if (!isAdmin(uid)) return outJson(failMap("需要管理员权限"), 403);
        return outJson(handleCommand(uid, "personalizationPolicy", new LinkedHashMap<>()), null);
    }

    private TLMsg doPersonalizationSettingsUpdate(TLMsg msg) {
        String uid = currentUserId();
        if (uid == null) return notLogin();
        if (!isAdmin(uid)) return outJson(failMap("需要管理员权限"), 403);
        Map<String, Object> p = new LinkedHashMap<>();
        if (msg.containsParam("enabled")) p.put("enabled", msg.getParam("enabled"));
        if (msg.containsParam("reset")) p.put("reset", msg.getParam("reset"));
        return outJson(handleCommand(uid, "personalizationSetEnabled", p), null);
    }

    // ======================== 注册管理（管理员） ========================

    private TLMsg doRegisterSettings() {
        String uid = currentUserId();
        if (uid == null) return notLogin();
        if (!isAdmin(uid)) return outJson(failMap("需要管理员权限"), 403);
        TLMsg r = callUserModule("getRegisterSettings", Map.of("operatorId", uid));
        if (r == null) return outJson(failMap("用户模块未启用"), null);
        Map<String, Object> out = new LinkedHashMap<>();
        boolean ok = r.parseBoolean("success", false);
        out.put("success", ok);
        if (!ok) {
            out.put("error", r.getStringParam("error", "加载设置失败"));
            if (r.containsParam("errorCode")) out.put("errorCode", r.getStringParam("errorCode", ""));
            return outJson(out, clientStatus(r, 400));
        }
        for (String k : new String[]{"allowRegister", "registerNeedApproval", "loginCaptcha",
                "available", "persisted", "updatedAt", "updatedBy"})
            if (r.containsParam(k)) out.put(k, r.getParam(k));
        return outJson(out, null);
    }

    private TLMsg doRegisterSettingsUpdate(TLMsg msg) {
        String uid = currentUserId();
        if (uid == null) return notLogin();
        if (!isAdmin(uid)) return outJson(failMap("需要管理员权限"), 403);
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("operatorId", uid);   // 操作者只信会话
        for (String k : new String[]{"allowRegister", "registerNeedApproval", "loginCaptcha"})
            if (msg.containsParam(k)) p.put(k, msg.getParam(k));
        TLMsg r = callUserModule("setRegisterSettings", p);
        if (r == null) return outJson(failMap("用户模块未启用"), null);
        Map<String, Object> out = new LinkedHashMap<>();
        boolean ok = r.parseBoolean("success", false);
        out.put("success", ok);
        if (!ok) {
            out.put("error", r.getStringParam("error", "保存失败"));
            if (r.containsParam("errorCode")) out.put("errorCode", r.getStringParam("errorCode", ""));
            return outJson(out, clientStatus(r, 400));
        }
        out.put("allowRegister", r.parseBoolean("allowRegister", false));
        out.put("registerNeedApproval", r.parseBoolean("registerNeedApproval", false));
        out.put("loginCaptcha", r.parseBoolean("loginCaptcha", true));
        if (r.containsParam("updatedAt")) out.put("updatedAt", r.getParam("updatedAt"));
        if (r.containsParam("updatedBy")) out.put("updatedBy", r.getStringParam("updatedBy", ""));
        return outJson(out, null);
    }

    @SuppressWarnings("unchecked")
    private TLMsg doCommand(TLMsg msg) {
        String userId = currentUserId();
        if (userId == null) return notLogin();
        String action = msg.getParam("action") != null ? String.valueOf(msg.getParam("action")) : null;
        Map<String, Object> params = msg.getParam("params") instanceof Map
                ? (Map<String, Object>) msg.getParam("params") : new LinkedHashMap<>();
        return outJson(handleCommand(userId, action, params), null);
    }

    private TLMsg doChat(TLMsg msg) {
        String userId = currentUserId();
        if (userId == null) return notLogin();
        String message = msg.getParam("message") != null ? String.valueOf(msg.getParam("message")) : "";
        String sessionId = msg.getParam("sessionId") != null ? String.valueOf(msg.getParam("sessionId")) : null;
        if (sessionId == null || sessionId.isEmpty())
            sessionId = "webchat_" + userId + "_" + System.currentTimeMillis();
        sessionId = ensureSessionOwner(sessionId, userId);   // 防串用户：webchat_ 前缀会话必须属于当前用户
        // 自定义 sessionId 的持久属主校验：他人会话/无主会话/查询故障拒绝，新会话放行
        String denyOwner = denyForeignSession(sessionId, userId);
        if (denyOwner != null) return outJson(failMap(denyOwner), null);
        // 会话占用校验（登录级互斥）：被其他登录占用 → 拒绝；空闲/同登录 → 登记
        String loginId = msg.getStringParam("loginId", "");
        if (!loginId.isEmpty()) {
            String owner = sessionLogin.get(sessionId);
            if (owner != null && !owner.equals(loginId)) {
                return outJson(failMap("会话正被另一登录使用。请在左侧『会话』栏该会话行点击『接管』夺回，或开启新会话"), null);
            }
            putSessionLogin(sessionId, loginId, userId);
        }
        // 待批操作守卫：会话有未决审批时拦新消息（批准/拒绝/放弃三选，见审批弹框与断点弹框）
        if (hasPendingApproval(userId, sessionId)) {
            return outJson(failMap(PENDING_APPROVAL_BLOCK_MSG), null);
        }
        boolean resume = msg.parseBoolean("resume", false);
        String reasoningMode = msg.getParam("reasoningMode") != null ? String.valueOf(msg.getParam("reasoningMode")) : null;
        @SuppressWarnings("unchecked")
        List<Object> attachments = msg.getParam("attachments") instanceof List
                ? (List<Object>) msg.getParam("attachments") : null;
        Map<String, Object> r = chat(userId, sessionId, message, reasoningMode, resume, attachments);
        r.put("sessionId", sessionId);
        return outJson(r, null);
    }

    private TLMsg doStopChat(TLMsg msg) {
        String userId = currentUserId();
        if (userId == null) return notLogin();
        String sessionId = msg.getParam("sessionId") != null ? String.valueOf(msg.getParam("sessionId")) : "";
        return outJson(stopChat(userId, sessionId), null);
    }

    /**
     * 轮内插话：转发 agent 队列，接受后向 hub 广播插话帧（primary + 只读 attach + replay 缓冲）。
     * 发送权与 chat/chatStream 同规则：被另一 login 占用直接拒绝，空闲/同 login 放行。
     */
    private TLMsg doSteerChat(TLMsg msg) {
        String userId = currentUserId();
        if (userId == null) return notLogin();
        String sessionId = msg.getStringParam("sessionId", "");
        String text = msg.getStringParam("message", "");
        String loginId = msg.getStringParam("loginId", "");
        if (sessionId.isEmpty()) return outJson(failMap("missing sessionId"), null);
        if (text == null || text.trim().isEmpty()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", false);
            out.put("errorCode", "empty_message");
            out.put("error", "插话内容不能为空");
            return outJson(out, null);
        }
        sessionId = ensureSessionOwner(sessionId, userId);
        String denyOwner = denyForeignSession(sessionId, userId);
        if (denyOwner != null) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", false);
            out.put("errorCode", "forbidden");
            out.put("error", denyOwner);
            return outJson(out, null);
        }
        if (hasPendingApproval(userId, sessionId)) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", false);
            out.put("errorCode", "pending_approval");
            out.put("error", PENDING_APPROVAL_BLOCK_MSG);
            return outJson(out, null);
        }
        String owner = sessionLogin.get(sessionId);
        if (!canSend(owner, loginId)) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", false);
            out.put("errorCode", "occupied");
            out.put("error", "会话正被另一登录使用。请在左侧『会话』栏该会话行点击『接管』夺回，或开启新会话");
            return outJson(out, null);
        }
        TLMsg r;
        try {
            r = putMsg(serviceModule, createMsg().setAction("steerChat")
                    .setParam("sessionId", sessionId)
                    .setParam("steerText", text)
                    .setParam("userId", userId)
                    .setParam("loginId", loginId));
        } catch (Exception e) {
            return outJson(failMap("插话转发异常: " + e.getMessage()), null);
        }
        if (r == null) return outJson(failMap("agentService 无响应"), null);
        if (!r.parseBoolean(RESULT, false)) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", false);
            out.put("errorCode", r.getStringParam("errorCode", "steer_failed"));
            out.put("error", r.getStringParam("error", "插话提交失败"));
            return outJson(out, null);
        }
        boolean accepted = r.parseBoolean("accepted", false);
        if (!accepted) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", true);
            out.put("accepted", false);
            out.put("errorCode", r.getStringParam("errorCode", "not_running"));
            return outJson(out, null);
        }
        if (!loginId.isEmpty()) putSessionLogin(sessionId, loginId, userId);
        String steerId = r.getStringParam("steerId", "");
        TLWebStreamHub hub = streamHubs.get(streamKey(userId, sessionId));
        if (hub != null && !hub.isClosed()) {
            Map<String, Object> evt = new LinkedHashMap<>();
            evt.put("userSteer", true);
            evt.put("steerId", steerId);
            evt.put("message", text);
            hub.publish(evt);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("accepted", true);
        out.put("steerId", steerId);
        return outJson(out, null);
    }

    /** 上传：multipart 由 uploadFile 模块解析（TLServletDispatch 已绑定请求线程），此处仅包装输出 */
    private TLMsg doUpload() {
        String userId = currentUserId();
        if (userId == null) return notLogin();
        return uploadToDir(TLUserWorkspace.uploadsDir(userId));   // 聊天上传仍落 workspace/uploads
    }

    /** 上传 multipart 到指定目录（调用方已完成身份/目录校验）。 */
    private TLMsg uploadToDir(java.nio.file.Path targetDir) {
        try {
            long perFileBytes = uploadSizeMaxMB * 1024L * 1024L;
            long totalBytes = uploadMaxFiles > 0 ? perFileBytes * uploadMaxFiles : 0L;
            TLMsg upMsg = createMsg().setAction(UPLOADFILE_UPLOAD)
                    .setParam(UPLOADFILE_P_FILESIZE, perFileBytes)                    // 字节（long），覆盖模块默认配置
                    .setParam(UPLOADFILE_P_FILECOUNTMAX, uploadMaxFiles)              // 单次文件数上限（0=不限），写盘前整批拒绝
                    .setParam(UPLOADFILE_P_FILEPATH, targetDir.toString());           // 不传 fileTypes → 无类型限制（内置危险扩展名黑名单仍生效）
            if (totalBytes > 0)
                upMsg.setParam("sizeMax", totalBytes);                             // 整个 multipart 请求总大小上限
            TLMsg r = putMsg("uploadFile", upMsg);
            if (r == null) return outJson(failMap("上传模块无响应"), null);
            if (r.parseBoolean(UPLOADFILE_R_ERROR, false)) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("success", false);
                if (r.containsParam(UPLOADFILE_R_FILESIZEMAX))
                    e.put("error", "文件超过大小限制(" + uploadSizeMaxMB + "MB)");
                else if (r.containsParam(UPLOADFILE_P_FILECOUNTMAX))
                    e.put("error", "一次最多上传 " + uploadMaxFiles + " 个文件");
                else if (r.containsParam("sizeMax"))
                    e.put("error", "上传请求总大小超限");
                else if (r.containsParam(UPLOADFILE_R_FILETYPE))
                    e.put("error", "forbidden".equals(r.getStringParam(UPLOADFILE_R_FILETYPE, ""))
                            ? "文件类型不允许（危险扩展名）" : "文件类型不允许: " + r.getStringParam(UPLOADFILE_R_FILETYPE, ""));
                else if (r.containsParam(UPLOADFILE_P_FILEPATH))
                    e.put("error", "保存目录不可用: " + r.getStringParam(UPLOADFILE_P_FILEPATH, ""));
                else e.put("error", "上传失败");
                return outJson(e, null);
            }
            Map<String, String> filenames = r.getMapParam(UPLOADFILE_R_FILENAMES, null);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", true);
            out.put("filenames", sortedFilenames(filenames));
            return outJson(out, null);
        } catch (Exception ex) {
            return outJson(failMap("上传失败: " + ex.getMessage()), null);
        }
    }

    /** 出图路径解析：相对路径按用户 workspace，允许本用户 workspace 或 data（旧上传件/自动附件） */
    static java.io.File resolveImageFile(String userId, String path) {
        java.nio.file.Path resolved = TLUserWorkspace.resolveExistingUpload(userId, path);
        if (resolved == null || !TLUserWorkspace.isTrusted(resolved, userId)) return null;
        return resolved.toFile();
    }

    /**
     * 附件出图：路径必须在本用户 workspace 或 data 内；走 putStream 二进制输出（不走 outJson）。
     * <p>path 来源：urlMap 未配 clientType/clientVars（二进制输出不能走 jsonClient），
     * 因此 GET query 不会进 msg 参数——优先取 msg 参数（兼容 POST/程序内调用），
     * 取不到再直接读 {@code request.getParameter("path")}（Servlet 容器按 application/x-www-form-urlencoded
     * 解码 query：{@code +}→空格、{@code %XX}→字节，与 URLEncoder.encode 成对）。</p>
     */
    private TLMsg doImage(TLMsg msg) {
        String userId = currentUserId();
        if (userId == null) return notLogin();
        String path = msg.getStringParam("path", "");
        if (path.isEmpty()) {
            HttpServletRequest req = getRequest();
            if (req != null) {
                String p = req.getParameter("path");
                if (p != null) path = p;
            }
        }
        if (path.isEmpty()) return null;
        try {
            java.io.File f = resolveImageFile(userId, path);
            if (f == null) return null;   // 越权/不存在：直接断连不输出
            try (java.io.InputStream in = new java.io.FileInputStream(f)) {
                putStream(f.getName(), in);        // 继承自 TLWServModule，按扩展名自动设 image/* content-type
            }
        } catch (Exception e) {
            putLog("image serve failed: " + e, LogLevel.WARN);
        }
        return null;   // 自己写输出，不走 outJson（先例：doChatStream）
    }

    /**
     * 生成文件下载：路径必须在本用户 workspace 内（TLDownloadService 统一解析 + realpath 校验）。
     * 与 doImage 同款：二进制输出由 putStream 自己写，不走 outJson；path 取 msg 参数或 request query。
     */
    private TLMsg doDownload(TLMsg msg) {
        String userId = currentUserId();
        if (userId == null) return notLogin();
        String path = msg.getStringParam("path", "");
        if (path.isEmpty()) {
            HttpServletRequest req = getRequest();
            if (req != null) {
                String p = req.getParameter("path");
                if (p != null) path = p;
            }
        }
        if (path.isEmpty()) return null;
        try {
            java.io.File f = TLDownloadService.resolve(userId, path);
            if (f == null) {
                // 越权/不存在：412/404 明确失败；不能静默 200 空响应——浏览器会存成 0 字节文件
                javax.servlet.http.HttpServletResponse resp = getResponse();
                if (resp != null) resp.setStatus(404);
                return null;
            }
            try (java.io.InputStream in = new java.io.FileInputStream(f)) {
                // putStream：非图片扩展名（html/pdf/docx/zip…）自动 application/octet-stream + attachment；
                // 图片为 inline，前端链接带 download 属性仍会强制下载
                putStream(f.getName(), in);
            }
        } catch (Exception e) {
            putLog("download serve failed: " + e, LogLevel.WARN);
        }
        return null;
    }

    /** 工作空间管理：列出当前目录的直接子项（文件夹 + 普通文件）。 */
    private TLMsg doWorkspaceList(TLMsg msg) {
        String userId = currentUserId();
        if (userId == null) return notLogin();
        String dir = msg.getStringParam("dir", "");
        if (dir.isEmpty()) {
            HttpServletRequest req = getRequest();
            if (req != null) {
                String d = req.getParameter("dir");
                if (d != null) dir = d;
            }
        }
        TLWorkspaceService.Listing listing = TLWorkspaceService.list(userId, dir);
        if (listing == null) return outJson(failMap("目录不存在或无权访问"), null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("dir", listing.dir);
        out.put("parent", listing.parent);
        out.put("entries", listing.entries);
        out.put("count", listing.entries.size());
        out.put("truncated", listing.truncated);
        return outJson(out, null);
    }

    /** 工作空间管理：在当前目录下新建文件夹。 */
    private TLMsg doWorkspaceMkdir(TLMsg msg) {
        String userId = currentUserId();
        if (userId == null) return notLogin();
        String dir = msg.getStringParam("dir", "");
        String name = msg.getStringParam("name", "");
        HttpServletRequest req = getRequest();
        if (req != null) {
            if (dir.isEmpty()) {
                String d = req.getParameter("dir");
                if (d != null) dir = d;
            }
            if (name.isEmpty()) {
                String n = req.getParameter("name");
                if (n != null) name = n;
            }
        }
        java.nio.file.Path p = TLWorkspaceService.mkdir(userId, dir, name);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", p != null);
        if (p == null) out.put("error", "文件夹名为空/非法/已存在，或父目录无权访问");
        return outJson(out, null);
    }

    /** 工作空间管理：上传文件到当前目录（multipart；dir 走 query 串）。 */
    private TLMsg doWorkspaceUpload() {
        String userId = currentUserId();
        if (userId == null) return notLogin();
        String dir = "";
        HttpServletRequest req = getRequest();
        if (req != null) {
            String d = req.getParameter("dir");
            if (d != null) dir = d;
        }
        java.nio.file.Path target = TLWorkspaceService.ensureDir(userId, dir);   // 根未建时按需创建
        if (target == null) return outJson(failMap("目标文件夹不存在或无权访问"), null);
        return uploadToDir(target);
    }

    /**
     * 工作空间管理：删除当前用户 workspace 内普通文件（支持单选 path / 多选 paths）。
     * {@code recursive=true} 时允许删除文件夹（递归删除其全部内容，workspace 根除外）；
     * 默认只删文件，目录一律拒绝（保持老的越权边界）。
     * 只允许自己 workspace，越权/不存在的条目失败；多选时部分失败不影响其余并返回计数。
     */
    private TLMsg doWorkspaceDelete(TLMsg msg) {
        String userId = currentUserId();
        if (userId == null) return notLogin();
        boolean recursive = msg.parseBoolean("recursive", false);
        List<String> paths = new ArrayList<>();
        Object rawPaths = msg.getParam("paths");
        if (rawPaths instanceof List) {
            for (Object o : (List<?>) rawPaths) {
                if (o != null && !String.valueOf(o).trim().isEmpty())
                    paths.add(String.valueOf(o));
            }
        } else if (rawPaths instanceof String) {
            for (String p : ((String) rawPaths).split("[;\\n]"))
                if (!p.trim().isEmpty()) paths.add(p.trim());
        }
        if (paths.isEmpty()) {
            String path = msg.getStringParam("path", "");
            if (path.isEmpty()) {
                HttpServletRequest req = getRequest();
                if (req != null) {
                    String p = req.getParameter("path");
                    if (p != null) path = p;
                }
            }
            if (!path.trim().isEmpty()) paths.add(path.trim());
        }
        if (paths.isEmpty()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", false);
            out.put("error", "缺少文件路径");
            return outJson(out, null);
        }
        int total = paths.size();
        int deleted = 0;
        for (String p : paths) {
            if (recursive ? TLWorkspaceService.deleteEntry(userId, p)
                    : TLWorkspaceService.delete(userId, p)) deleted++;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", deleted == total);
        out.put("deleted", deleted);
        out.put("total", total);
        if (deleted < total)
            out.put("error", recursive ? "部分文件/文件夹不存在或无权删除" : "部分文件不存在或无权删除");
        return outJson(out, null);
    }

    /**
     * 流式聊天（框架路由）：先经 sseOutInterface 注册 SSE 长连接通道，再提交 agent 任务。
     * 注册同步完成后提交，保证 agent 首帧回调时通道已在 map 中（无丢帧）。
     * 提交后返回 null（不写普通输出），请求线程释放、连接由通道持有。
     */
    private TLMsg doChatStream(TLMsg msg) {
        String userId = currentUserId();
        if (userId == null) return notLogin();
        String message = msg.getParam("message") != null ? String.valueOf(msg.getParam("message")) : "";
        String sessionId = msg.getParam("sessionId") != null ? String.valueOf(msg.getParam("sessionId")) : null;
        if (sessionId == null || sessionId.isEmpty())
            sessionId = "webchat_" + userId + "_" + System.currentTimeMillis();
        sessionId = ensureSessionOwner(sessionId, userId);   // 防串用户：webchat_ 前缀会话必须属于当前用户
        // 自定义 sessionId 的持久属主校验：他人会话/无主会话/查询故障拒绝，新会话放行
        String denyOwner = denyForeignSession(sessionId, userId);
        if (denyOwner != null) return outJson(failMap(denyOwner), null);
        // 会话占用校验（登录级互斥）：被其他登录占用 → 拒绝；空闲/同登录 → 登记
        String loginId = msg.getStringParam("loginId", "");
        if (!loginId.isEmpty()) {
            String owner = sessionLogin.get(sessionId);
            if (owner != null && !owner.equals(loginId)) {
                return outJson(failMap("会话正被另一登录使用。请在左侧『会话』栏该会话行点击『接管』夺回，或开启新会话"), null);
            }
            putSessionLogin(sessionId, loginId, userId);
        }
        // 待批操作守卫：会话有未决审批时拦新消息（批准/拒绝/放弃三选，见审批弹框与断点弹框）
        // 必须在 openSseChannel 之前：fail fast，别开了 SSE 通道再拒
        if (hasPendingApproval(userId, sessionId)) {
            return outJson(failMap(PENDING_APPROVAL_BLOCK_MSG), null);
        }
        String reasoningMode = msg.getParam("reasoningMode") != null ? String.valueOf(msg.getParam("reasoningMode")) : null;
        @SuppressWarnings("unchecked")
        List<Object> attachments = msg.getParam("attachments") instanceof List
                ? (List<Object>) msg.getParam("attachments") : null;
        List<Object> norm = (attachments != null && !attachments.isEmpty())
                ? normalizeAttachments(attachments, userId) : null;
        boolean resume = msg.parseBoolean("resume", false);
        String key = streamKey(userId, sessionId);
        final String streamSid = sessionId;   // lambda 捕获：sessionId 前面被 ensureSessionOwner 重赋过，不是 effectively final
        TLWebStreamHub hub = new TLWebStreamHub(userId, streamSid, loginId, resume, message, norm,
                streamReplayMaxBytes, streamAttachMaxClients,
                h -> {
                    streamHubs.remove(key, h);
                    if (!streamHubs.containsKey(key)) sessionOwner.remove(streamSid, userId);
                });
        TLWebStreamHub existing = registerStreamHub(key, hub);
        if (existing != null) {
            return outJson(failMap("该会话已有进行中的对话，请先停止"), null);
        }
        TLMsg reg = openSseChannel(getName(), key, "stream");
        if (reg == null || !reg.parseBoolean(RESULT, false)) {
            streamHubs.remove(key, hub);
            String err = reg != null ? reg.getStringParam("error", "SSE 通道注册失败") : "SSE 通道注册失败";
            return outJson(failMap(err), null);
        }
        // primary 已由 onRegisterSseChannel 回调挂到 hub（openSseChannel 同步完成），此处不要再挂一次
        TLWebChannel channel = (TLWebChannel) reg.getParam("channel");
        // M-U2：openSseChannel 期间 hub 可能已被 stop/closeAll 关闭——不得继续提交（否则输出全丢且属主残留）
        if (hub.isClosed()) {
            if (channel != null) try { channel.close(); } catch (Exception ignored) {}
            streamHubs.remove(key, hub);
            if (!streamHubs.containsKey(key)) sessionOwner.remove(streamSid, userId);
            return outJson(failMap("该会话已有进行中的对话，请先停止"), null);
        }
        sessionOwner.put(sessionId, userId);
        try {
            TLMsg submit = createMsg().setAction("chatStream")
                    .setParam(AI_P_SESSIONID, sessionId)
                    .setParam("userId", userId)
                    .setParam(AI_P_USERMESSAGE, message)
                    .setParam("streamTarget", getName())
                    .setParam("streamAction", STREAM_ONCHUNK);
            if (reasoningMode != null && !reasoningMode.isEmpty()) submit.setParam(AI_P_REASONING_MODE, reasoningMode);
            // 断点恢复透传（framework 路由路径此前漏了这行——resume 请求会被当成新对话重跑）
            if (resume) submit.setParam("resume", true);
            if (norm != null) submit.setParam(AI_P_ATTACHMENTS, norm);
            TLMsg result = putMsg(serviceModule, submit);
            if (result == null || !result.parseBoolean("success", false)) {
                hub.closeAll("submit_failed");
                return outJson(failMap(result != null ? result.getStringParam("error", "") : "agentService 无响应"), null);
            }
            // 新一轮已启动：通知该用户所有打开的页面（同账号其他浏览器/标签）自动只读接入
            pushStreamStarted(userId, streamSid, loginId, hub);
        } catch (Exception e) {
            hub.closeAll("submit_failed");
            return outJson(failMap("流式提交异常: " + e.getMessage()), null);
        }
        // 请求线程挂起等待流结束（done 帧 → onStreamChunk close 通道 → latch 释放），
        // 保持 HTTP 连接不提交；期间 SSE 帧由 agent 线程经 STREAM_ONCHUNK 写入
        if (channel != null) channel.awaitClosed();
        return null;
    }

    private static final java.util.concurrent.atomic.AtomicLong ATTACH_SEQ =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * 只读接入运行中会话：按登录用户找 hub（key 含 userId，天然跨用户隔离），
     * 首帧告诉前端 replay/live，之后复用流式帧。无 hub 返回 JSON（前端回退完整历史）。
     */
    private TLMsg doStreamAttach(TLMsg msg) {
        String userId = currentUserId();
        if (userId == null) return notLogin();
        String sessionId = msg.getStringParam("sessionId", "");
        if (sessionId.isEmpty()) return outJson(failMap("sessionId 必填"), null);
        String key = streamKey(userId, sessionId);
        TLWebStreamHub hub = streamHubs.get(key);
        if (hub == null || hub.isClosed()) {
            Map<String, Object> out = failMap("本轮已结束或未在运行");
            out.put("errorCode", "no_running_round");
            return outJson(out, null);
        }
        if (!hub.canAttach()) {   // 先拒绝再建 SSE：避免响应已提交后写不了 JSON
            Map<String, Object> out = failMap("该会话观看连接数已达上限");
            out.put("errorCode", "attach_limit");
            return outJson(out, null);
        }
        String attachKey = key + "#attach" + ATTACH_SEQ.incrementAndGet();
        TLMsg reg = openSseChannel(getName(), attachKey, "attach");
        if (reg == null || !reg.parseBoolean(RESULT, false)) {
            return outJson(failMap("SSE 通道注册失败"), null);
        }
        TLWebChannel channel = (TLWebChannel) reg.getParam("channel");
        String err = hub.attach(channel);
        if (err != null) {
            // SSE 可能已建立：先写一帧错误让前端识别（JSON 此时可能已写不进响应流）
            try {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("attachError", err);
                channel.write(GSON.toJson(e));
            } catch (Exception ignored) {}
            try { channel.close(); } catch (Exception ignored) {}
            Map<String, Object> out = failMap("attach_limit".equals(err)
                    ? "该会话观看连接数已达上限" : err);
            out.put("errorCode", err);
            return outJson(out, null);
        }
        try {
            channel.awaitClosed();
        } finally {
            hub.detach(channel);
        }
        return null;
    }

    /** 审批事件推送（框架路由）：注册 SSE 长连接通道，重放未决审批，挂起等待关闭（登出时 closeEventsChannel 触发） */
    private TLMsg doEvents() {
        String userId = currentUserId();
        if (userId == null) return notLogin();
        TLMsg reg = openSseChannel(getName(), userId, "event");
        if (reg == null || !reg.parseBoolean(RESULT, false)) {
            return outJson(failMap("SSE 通道注册失败"), null);
        }
        TLWebChannel channel = (TLWebChannel) reg.getParam("channel");
        try {
            // 重进/重连：审批事件只发布一次，断线后补推该用户的未决审批（弹框重现）
            replayPendingApprovals(userId, channel);
            // 任务清单同理：todoEvent 只推一次，刷新/重连后按缓存补推该用户各会话的最新清单
            replayTodoStates(userId, channel);
            if (channel != null) channel.awaitClosed();
        } finally {
            // 请求线程退出一律注销：否则关闭/断线的 channel 会永远留在 eventChannels 里（只增不减）
            if (channel != null) unregisterEventsChannel(userId, channel);
        }
        return null;
    }

    /**
     * 会话是否属于该用户：task_* 等执行会话查归属表（taskSessions 由技能启动任务时登记，
     * sessionOwner 由 chat/任务登记写入）；内存无归属（流结束清理/重启后）时查会话管理器
     * 持久属主。不做 webchat_{userId}_ 字符串前缀推断——用户名含下划线时（alice 与 alice_2）
     * 前缀 webchat_alice_ 会命中 alice_2 的会话（跨用户串号）。
     */
    private boolean sessionBelongsTo(String sid, String userId) {
        if (sid == null || sid.isEmpty() || userId == null || userId.isEmpty()) return false;
        TaskSessionInfo tsi = taskSessions.get(sid);
        if (tsi != null) return userId.equals(tsi.userId);
        String owner = sessionOwner.get(sid);
        if (owner != null) return userId.equals(owner);
        String storeOwner = lookupPersistentSessionOwner(sid);
        return storeOwner != null && userId.equals(storeOwner);
    }

    /** 查会话管理器里的持久属主；不存在/查询失败/未配置会话管理器返回 null */
    private String lookupPersistentSessionOwner(String sid) {
        if (serviceModule == null || serviceModule.isEmpty()) return null;
        try {
            TLMsg q = putMsg(serviceModule, createMsg().setAction("sessionOwner")
                    .setSystemParam(IGNOREMODULEISNULL, true)
                    .setParam(AI_P_SESSIONID, sid));
            if (q == null || Boolean.FALSE.equals(q.getParam(IGNOREMODULEISNULL))) return null;
            if (q.parseBoolean("error", false)) return null;
            if (!q.parseBoolean("found", false)) return null;
            String owner = q.getStringParam("owner", "");
            return owner == null || owner.isEmpty() ? null : owner;
        } catch (Exception e) {
            return null;
        }
    }

    /** 查询 approvalGate 未决审批并按会话归属过滤，返回结构化列表 */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> pendingApprovalsOf(String userId) {
        List<Map<String, Object>> result = new ArrayList<>();
        try {
            TLMsg query = createMsg().setAction(APPROVAL_PENDINGLIST);
            query.setSystemParam(IGNOREMODULEISNULL, true);   // 缺模块时静默返回（默认行为会关停整个应用）
            TLMsg r = putMsg("approvalGate", query);
            Object listObj = r != null ? r.getParam("pendingList") : null;
            if (!(listObj instanceof List)) return result;
            for (Object o : (List<?>) listObj) {
                if (!(o instanceof Map)) continue;
                Map<String, Object> m = (Map<String, Object>) o;
                String sid = String.valueOf(m.get("sessionId"));
                // 归属过滤：事件自带 userId 命中（自定义会话名退出后 sessionOwner 已清，只靠前缀会漏）
                // 或 webchat_{userId}_ 前缀 + task_* 执行会话（sessionOwner/taskSessions）；未知会话不动
                String evtUser = String.valueOf(m.get("userId"));
                if (!userId.equals(evtUser) && !sessionBelongsTo(sid, userId)) continue;
                result.add(m);
            }
        } catch (Exception e) {
            putLog("查询未决审批失败: " + e, LogLevel.WARN);
        }
        return result;
    }

    /** 该会话是否有未决审批（有 → 拦截新消息：批准/拒绝/放弃后才能继续） */
    private boolean hasPendingApproval(String userId, String sessionId) {
        for (Map<String, Object> m : pendingApprovalsOf(userId)) {
            if (sessionId.equals(String.valueOf(m.get("sessionId")))
                    || sessionId.equals(String.valueOf(m.get("rootSessionId")))) return true;
        }
        return false;
    }

    /** 退出登录：把该用户的未决审批转为断点态（保持待批 + 唤醒阻塞线程以 pending 返回），并写消息箱告知 */
    void deferPendingApprovals(String userId) {
        for (Map<String, Object> m : pendingApprovalsOf(userId)) {
            boolean ok = false;
            try {
                TLMsg defer = createMsg().setAction(APPROVAL_DEFER)
                        .setParam(AI_P_APPROVAL_ID, String.valueOf(m.get("approvalId")))
                        .setSystemParam("userId", userId);
                defer.setSystemParam(IGNOREMODULEISNULL, true);   // 缺模块时静默返回（默认行为会关停整个应用）
                TLMsg dr = putMsg("approvalGate", defer);
                ok = dr != null && dr.parseBoolean(RESULT, false);
            } catch (Exception e) {
                putLog("审批转断点失败: " + e, LogLevel.WARN);
            }
            // 消息箱告知只写一次：转断点成功且此前未 deferred（重复退出登录不再重复写）
            if (!ok || Boolean.TRUE.equals(m.get("deferred"))) continue;
            // 消息箱告知（转断点口径：审批没被拒绝，回来后仍可批准/放弃）
            try {
                String note = "⏳ 你退出登录时有一项审批未处理，已转为待批断点：工具 "
                        + String.valueOf(m.get("toolName")) + "，会话 " + String.valueOf(m.get("sessionId"))
                        + "。重新登录后可批准或放弃该操作。";
                inboxStore.add(userId, "approval", String.valueOf(m.get("approvalId")), note);
                pushInboxEvent(userId, inboxStore.unreadCount(userId));
            } catch (Exception e) {
                putLog("审批转断点告知写入消息箱失败: " + e, LogLevel.DEBUG);
            }
        }
    }

    /** 退出登录：清掉该用户的任务清单缓存（按事件自带 userId 与 sessionBelongsTo 双重匹配） */
    private void clearTodoCacheOf(String userId) {
        synchronized (lastTodoBySession) {
            lastTodoBySession.entrySet().removeIf(e ->
                    userId.equals(String.valueOf(e.getValue().get("userId"))) || sessionBelongsTo(e.getKey(), userId));
        }
    }

    /**
     * 事件通道建立后重放该用户各会话最近一次任务清单（前端清单条立即重现；无清单的会话不发）。
     * 归属过滤用"事件自带 userId 或 sessionBelongsTo 二者其一命中"（与 {@link #clearTodoCacheOf} 同一口径）：
     * 不能只认 sessionBelongsTo——自定义会话ID（顶栏手输，非 webchat_ 前缀）在流式回合结束后
     * sessionOwner 条目已被清理，单靠它会重放不出来（清单缓存白留，用户刷新后清单条消失）。
     */
    private void replayTodoStates(String userId, TLWebChannel channel) {
        if (channel == null) return;
        List<Map<String, Object>> snapshot;
        synchronized (lastTodoBySession) {   // synchronizedMap 的遍历需手动加锁
            snapshot = new ArrayList<>(lastTodoBySession.values());
        }
        for (Map<String, Object> evt : snapshot) {
            if (!userId.equals(String.valueOf(evt.get("userId")))
                    && !sessionBelongsTo(String.valueOf(evt.get("sessionId")), userId)) continue;
            channel.write(GSON.toJson(evt));
        }
    }

    /** 事件通道建立后重放该用户未决审批（与 onApprovalEvent 同格式，前端弹框重现） */
    private void replayPendingApprovals(String userId, TLWebChannel channel) {
        if (channel == null) return;
        for (Map<String, Object> m : pendingApprovalsOf(userId)) {
            Map<String, Object> evt = new LinkedHashMap<>();
            evt.put("type", "approval");
            evt.put("text", String.valueOf(m.get("text")));
            evt.put("approvalId", String.valueOf(m.get("approvalId")));
            evt.put("toolName", String.valueOf(m.get("toolName")));
            evt.put("description", String.valueOf(m.get("description")));
            String sid = String.valueOf(m.get("sessionId"));
            evt.put("sessionId", sid);
            evt.put("rootSessionId", String.valueOf(m.getOrDefault("rootSessionId", "")));
            // 来自后台任务执行会话的审批：与 onApprovalEvent 对齐（前端提示"来自后台任务"并支持跳转）
            TaskSessionInfo tsi = taskSessions.get(sid);
            if (tsi != null) {
                evt.put("parentSessionId", tsi.parentSessionId);
                evt.put("taskId", tsi.taskId);
                evt.put("fromTask", true);
            }
            evt.put("args", String.valueOf(m.get("args")));
            // 断点态 + 发起时间：前端弹框显示"发起于 X 前"，避免误当成刚刚的操作
            evt.put("deferred", Boolean.TRUE.equals(m.get("deferred")));
            evt.put("createdAt", m.get("createdAt") != null ? m.get("createdAt") : 0L);
            channel.write(GSON.toJson(evt));
        }
    }

    /** 经 sseClient → sseOutInterface 创建 SSE 通道并注册回本模块（同步完成） */
    private TLMsg openSseChannel(String owner, String key, String type) {
        setThreadData("client", "sseClient");
        TLMsg moduleMsg = createMsg().setAction("putOutData")
                .setParam("sseRegister", true)
                .setParam("sseOwner", owner)
                .setParam("sseKey", key)
                .setParam("sseType", type);
        return putMsg(getClient(), moduleMsg);
    }

    /** TLWSSEOutInterface 回调：接收创建的 SSE 通道，按类型注册到对应 map；返回 channel 供调用方 awaitClosed */
    private TLMsg onRegisterSseChannel(TLMsg msg) {
        String key = (String) msg.getParam("sseKey");
        TLWebChannel channel = (TLWebChannel) msg.getParam("channel");
        if (key == null || channel == null) return createMsg().setParam(RESULT, false);
        String type = (String) msg.getParam("sseType");
        if ("event".equals(type)) {
            addEventChannel(key, channel);
            return createMsg().setParam(RESULT, true).setParam("channel", channel);
        }
        if ("attach".equals(type)) {
            // attach 通道由 doStreamAttach 直接挂到 hub（多客户端，不参与同 key 去重）
            return createMsg().setParam(RESULT, true).setParam("channel", channel);
        }
        TLWebStreamHub hub = streamHubs.get(key);
        if (hub == null || hub.isClosed()) {
            channel.close();
            return createMsg().setParam(RESULT, false).setParam("error", "会话没有进行中的对话");
        }
        if (!hub.setPrimary(channel)) {
            channel.close();
            return createMsg().setParam(RESULT, false).setParam("error", "该会话已有进行中的对话，请先停止");
        }
        return createMsg().setParam(RESULT, true).setParam("channel", channel);
    }

    /**
     * 模块关闭：先释放全部 SSE 长连接（chatStream 请求线程 awaitClosed 挂起中）。
     * 若不先关闭，Jetty 停止时强杀挂起请求 → SessionStreamWrapper.failed →
     * completeSessions → session store 已 Not started → "Unable to release Session" WARN。
     */
    @Override
    protected TLMsg destroy(Object fromWho, TLMsg msg) {
        // 先从总线注销订阅。否则销毁后实例仍留在 receivers 列表里：approvalEvent 会被投给
        // 这个死实例，它还返回 ack，发布方（ConsoleReviewer）据此以为有人渲染了审批框，
        // 于是跳过控制台兜底打印 —— 审批提示直接消失；模块重载时新旧实例还会各投一遍
        try {
            putMsg("msgBus", createMsg().setAction("unRegistBus")
                    .setParam("destination", "approvalEvent").setParam("object", this));
            putMsg("msgBus", createMsg().setAction("unRegistBus")
                    .setParam("destination", "taskStarted").setParam("object", this));
            putMsg("msgBus", createMsg().setAction("unRegistBus")
                    .setParam("destination", "taskProgress").setParam("object", this));
            putMsg("msgBus", createMsg().setAction("unRegistBus")
                    .setParam("destination", "taskResult").setParam("object", this));
            putMsg("msgBus", createMsg().setAction("unRegistBus")
                    .setParam("destination", "sessionTitle").setParam("object", this));
            putMsg("msgBus", createMsg().setAction("unRegistBus")
                    .setParam("destination", "todoEvent").setParam("object", this));
            putMsg("msgBus", createMsg().setAction("unRegistBus")
                    .setParam("destination", "approvalResolved").setParam("object", this));
            putMsg("msgBus", createMsg().setAction("unRegistBus")
                    .setParam("destination", TOOL_PROGRESS_TOPIC).setParam("object", this));
            putMsg("msgBus", createMsg().setAction("unRegistBus")
                    .setParam("destination", WORKFLOW_PROGRESS_TOPIC).setParam("object", this));
            putMsg("msgBus", createMsg().setAction("unRegistBus")
                    .setParam("destination", WORKFLOW_APPROVAL_TOPIC).setParam("object", this));
        } catch (Exception e) {
            putLog("msgBus 注销事件订阅失败: " + e, LogLevel.DEBUG);
        }
        toolProgressWriter.shutdownNow();
        workflowProgressWriter.shutdownNow();
        for (TLWebStreamHub hub : streamHubs.values()) {
            try { hub.closeAll("shutdown"); } catch (Exception ignored) {}
        }
        streamHubs.clear();
        for (java.util.concurrent.CopyOnWriteArrayList<TLWebChannel> list : eventChannels.values()) {
            if (list == null) continue;
            for (TLWebChannel c : list) {
                try { c.close(); } catch (Exception ignored) {}
            }
        }
        eventChannels.clear();
        return super.destroy(fromWho, msg);
    }

    /**
     * 防串用户：webui 生成的会话 ID 固定为 webchat_{userId}_ 前缀（历史/断点会话同格式）。
     * 前端传入的 sessionId 若带 webchat_ 前缀但不属于当前用户，说明沿用了上一用户的
     * 残留会话（换用户登录/直接调 API），重置为新会话；非 webchat_ 前缀（用户自定义）不校验。
     */
    private static String ensureSessionOwner(String sessionId, String userId) {
        if (sessionId.startsWith("webchat_") && !sessionId.startsWith("webchat_" + userId + "_")) {
            return "webchat_" + userId + "_" + System.currentTimeMillis();
        }
        return sessionId;
    }

    /**
     * 原子注册流 hub：同 key 已有活跃 hub → 返回它（调用方报"已有进行中对话"）；
     * 旧 hub 已关闭则用 replace(key, old, new) 原子替换（原无条件 put 会让两个并发
     * 请求互相覆盖新 hub、重复启动聊天）。成功返回 null。
     */
    private TLWebStreamHub registerStreamHub(String key, TLWebStreamHub hub) {
        while (true) {
            TLWebStreamHub existing = streamHubs.putIfAbsent(key, hub);
            if (existing == null) return null;
            if (!existing.isClosed()) return existing;
            if (streamHubs.replace(key, existing, hub)) return null;
            // replace 失败：旧 hub 已被移除/替换，重新尝试 putIfAbsent
        }
    }

    /**
     * 自定义 sessionId 的会话属主校验（chat/chatStream/steer 入口）：
     * 内存属主或 sessionManager 持久属主命中他人 / 无主会话 / 查询故障 → 返回拒绝原因；
     * 新会话（持久属主不存在）/本人 / 会话管理器不支持属主查询 → 返回 null 放行。
     */
    private String denyForeignSession(String sessionId, String userId) {
        if (sessionId == null || sessionId.isEmpty() || userId == null || userId.isEmpty())
            return null;
        String memOwner = sessionOwner.get(sessionId);
        if (memOwner != null && !memOwner.isEmpty() && !memOwner.equals(userId))
            return "无权访问该会话: " + sessionId;
        if (serviceModule == null || serviceModule.isEmpty()) return null;
        try {
            TLMsg q = putMsg(serviceModule, createMsg().setAction("sessionOwner")
                    .setSystemParam(IGNOREMODULEISNULL, true)
                    .setParam(AI_P_SESSIONID, sessionId));
            if (q == null) return null;
            if (Boolean.FALSE.equals(q.getParam(IGNOREMODULEISNULL))) return null;   // 未配置会话管理器
            if (q.parseBoolean("error", false))
                return "会话归属校验失败，请稍后重试";
            if (q.parseBoolean("found", false)) {
                String owner = q.getStringParam("owner", "");
                if (owner == null || owner.isEmpty())
                    return "会话无有效属主，拒绝访问: " + sessionId;
                if (!owner.equals(userId))
                    return "无权访问该会话: " + sessionId;
            }
        } catch (Exception e) {
            putLog("会话归属校验失败: " + sessionId + " " + e, LogLevel.WARN);
            return "会话归属校验失败，请稍后重试";
        }
        return null;
    }

    /** filenames 是 Map<fieldName, savedName>（HashMap 无序），按 file_ 下标排序还原前端选择顺序 */
    private static List<String> sortedFilenames(Map<String, String> filenames) {
        List<String> names = new ArrayList<>();
        if (filenames != null) {
            filenames.entrySet().stream()
                    .sorted(java.util.Comparator.comparingInt(e -> {
                        String k = e.getKey();
                        int idx = k.lastIndexOf('_');
                        try {
                            return idx >= 0 ? Integer.parseInt(k.substring(idx + 1)) : 0;
                        } catch (NumberFormatException nfe) {
                            return 0;
                        }
                    }))
                    .forEach(e -> names.add(e.getValue()));
        }
        return names;
    }

    // ======================== 事件通道（SSE）=======================

    /** 事件通道入表：先清理死通道再 add（正常由 doEvents finally 注销，此处兜底） */
    private void addEventChannel(String userId, TLWebChannel channel) {
        // M-U12：入表与清理/移除在同一个 compute 内原子完成（防"删列表覆盖新列表"丢通道）
        eventChannels.compute(userId, (k, list) -> {
            if (list == null) list = new java.util.concurrent.CopyOnWriteArrayList<>();
            list.removeIf(c -> c == null || !c.isOpen());
            list.add(channel);
            return list;
        });
    }

    /** 注册 /api/events 通道（userId 级，多标签页并存） */
    public void registerEventsChannel(String userId, TLWebChannel channel) {
        addEventChannel(userId, channel);
    }

    public void unregisterEventsChannel(String userId, TLWebChannel channel) {
        eventChannels.computeIfPresent(userId, (k, list) -> {
            list.remove(channel);
            return list.isEmpty() ? null : list;
        });
    }

    /** 该用户当前是否有打开的 SSE 事件通道（M-U5 在线判定） */
    private boolean hasOpenEventChannel(String userId) {
        java.util.concurrent.CopyOnWriteArrayList<TLWebChannel> list = eventChannels.get(userId);
        if (list == null) return false;
        for (TLWebChannel c : list) if (c != null && c.isOpen()) return true;
        return false;
    }

    /**
     * 向该用户全部打开的 SSE 事件通道广播。逐通道兜底：
     * 一条通道写失败不能中断对其他标签页的投递；已关闭/写失败的通道顺手摘除。
     *
     * @return 是否至少成功写入一条连接（供审批等需要 ack 的调用方判定"有人接收"）
     */
    private boolean broadcastToUser(String userId, String json) {
        if (userId == null || userId.isEmpty() || "null".equals(userId)) return false;
        java.util.concurrent.CopyOnWriteArrayList<TLWebChannel> list = eventChannels.get(userId);
        if (list == null || list.isEmpty()) return false;
        boolean sent = false;
        for (TLWebChannel c : list) {
            if (c == null || !c.isOpen()) continue;
            try {
                c.write(json);
                sent = true;
            } catch (Exception e) {
                // 单条通道异常：关掉它，继续推给其他标签页（否则一个坏页面会拖死整轮广播）
                try { c.close(); } catch (Exception ignored) {}
            }
        }
        // COW 的 removeIf 是单次重建（不是遍历中逐个 remove）；map 移除用 compute 原子防并发丢新通道
        eventChannels.computeIfPresent(userId, (k, cur) -> {
            if (cur != list) return cur;
            cur.removeIf(c -> c == null || !c.isOpen());
            return cur.isEmpty() ? null : cur;
        });
        return sent;
    }

    /** 退出登录：关闭该用户的全部事件通道 */
    public void closeEventsChannel(String userId) {
        java.util.concurrent.CopyOnWriteArrayList<TLWebChannel> list = eventChannels.remove(userId);
        if (list != null) for (TLWebChannel c : list) c.close();
    }

    /**
     * 新一轮流启动：按 userId 通知所有打开的页面。已停留在该会话的页面据此只读接入
     * （发起方自身本地 busy=true 会忽略）；attach 失败前端静默回退，不影响发起方。
     */
    private void pushStreamStarted(String userId, String sessionId, String loginId, TLWebStreamHub hub) {
        Map<String, Object> evt = new LinkedHashMap<>();
        evt.put("type", "streamStarted");
        evt.put("sessionId", sessionId);
        evt.put("loginId", loginId != null ? loginId : "");
        evt.put("attachMode", hub.attachMode());
        broadcastToUser(userId, GSON.toJson(evt));
    }

    /**
     * 踢下线通知：会话被其他登录接管时推送 kicked 事件。
     * 事件通道按 userId 聚合（多浏览器共享），故事件携带被踢的 loginId——
     * 前端只有 loginId 匹配自己时才响应（禁用输入），接管方不受影响。
     */
    private void pushKicked(String userId, String sessionId, String kickedLoginId) {
        String json = GSON.toJson(java.util.Map.of(
                "type", "kicked", "sessionId", sessionId,
                "loginId", kickedLoginId != null ? kickedLoginId : "",
                "text", "该会话已被其他设备接管，你已下线"));
        broadcastToUser(userId, json);
    }

    // ======================== 内部 ========================

    private static String streamKey(String userId, String sessionId) {
        return userId + ":" + sessionId;
    }

    /** 登记会话登录占用（同时记属主，供登出/purge 按用户清理） */
    private void putSessionLogin(String sessionId, String loginId, String userId) {
        if (sessionId == null || sessionId.isEmpty() || loginId == null || loginId.isEmpty()) return;
        sessionLogin.put(sessionId, loginId);
        if (userId != null && !userId.isEmpty()) sessionLoginOwner.put(sessionId, userId);
    }

    private void removeSessionLogin(String sessionId) {
        if (sessionId == null) return;
        sessionLogin.remove(sessionId);
        sessionLoginOwner.remove(sessionId);
    }

    /** 清掉某用户全部会话登录占用（purge 用：含流结束已清 sessionOwner 的幽灵占用） */
    private int clearSessionLoginsOfUser(String userId) {
        if (userId == null || userId.isEmpty()) return 0;
        java.util.List<String> keys = new java.util.ArrayList<>();
        for (Map.Entry<String, String> e : sessionLogin.entrySet()) {
            String sid = e.getKey();
            if (userId.equals(sessionLoginOwner.get(sid)) || userId.equals(sessionOwner.get(sid)))
                keys.add(sid);
        }
        for (String sid : keys) removeSessionLogin(sid);
        sessionLoginOwner.entrySet().removeIf(e -> userId.equals(e.getValue()));
        return keys.size();
    }

    /** 流式 chunk 回调（agent 线程）：统一交给本轮 hub 分发（缓冲/快照/primary+attaches） */
    private void onStreamChunk(TLMsg msg) {
        String sessionId = msg.getStringParam(AI_P_SESSIONID, "default");
        // 帧自带 userId 优先（ForwardStreamSink 每帧都带）；旧路径 fallback 到 sessionOwner
        String userId = msg.getStringParam(AI_P_USERID, null);
        if (userId == null || userId.isEmpty()) {
            userId = sessionOwner.getOrDefault(sessionId, "");
        }
        TLWebStreamHub hub = streamHubs.get(streamKey(userId, sessionId));
        if (hub == null || hub.isClosed()) return;

        boolean done = msg.parseBoolean(AI_P_STREAMDONE, false);
        boolean hasErr = msg.containsParam(AI_P_STREAMERROR);
        Map<String, Object> evt = new LinkedHashMap<>();
        // chunk 与 replace 互斥：replace 是整段覆盖，chunk 是追加；同帧同时携带时前端 replace 优先
        if (msg.containsParam(AI_P_CHUNK)) evt.put("chunk", msg.getStringParam(AI_P_CHUNK, ""));
        // 输出护栏改写：前端用该全文替换当前 assistant 气泡（不是追加）
        if (msg.containsParam(AI_P_STREAMREPLACE))
            evt.put("replace", msg.getStringParam(AI_P_STREAMREPLACE, ""));
        // 工具完成事件（TLAiAgent pushStreamToolEvent 推来）：前端渲染工具结果/截图
        if (msg.containsParam("toolEvent")) {
            evt.put("toolEvent", true);
            evt.put("toolName", msg.getStringParam("toolName", ""));
            evt.put("toolDisplayName", msg.getStringParam("toolDisplayName", ""));
            evt.put("toolOutput", msg.getStringParam("toolOutput", ""));
        }
        // 过程旁白（工具轮执行前）：前端渲染为持久的"正在…"过程气泡；
        // narrationStreamed=true 表示正文已通过 chunk 流进当前气泡，前端只封印不重复追加
        if (msg.containsParam(AI_P_NARRATION)) {
            evt.put("narration", msg.getStringParam(AI_P_NARRATION, ""));
            evt.put("narrationStreamed", msg.parseBoolean(AI_P_NARRATION_STREAMED, false));
            evt.put("narrationRound", msg.getIntParam(AI_P_NARRATION_ROUND, 0));
        }
        if (done || hasErr) {
            evt.put("done", true);
            if (hasErr) evt.put("error", msg.getStringParam(AI_P_STREAMERROR, ""));
            if (msg.containsParam(AI_P_REASONING)) evt.put("reasoning", msg.getStringParam(AI_P_REASONING, ""));
            Map<String, Object> tokens = new LinkedHashMap<>();
            tokens.put("sessionTotal", querySessionTokenTotal(sessionId));
            tokens.put("processTotal", queryProcessTokenTotal());
            evt.put("tokens", tokens);
            // 结构化文件报告（后端判定）：生成文件下载列表 + 已删除文件
            if (msg.containsParam(AI_P_TURN_FILES)) evt.put("files", msg.getParam(AI_P_TURN_FILES));
            if (msg.containsParam(AI_P_TURN_DELETED_FILES)) evt.put("deletedFiles", msg.getParam(AI_P_TURN_DELETED_FILES));
            hub.publish(evt);   // done：广播收尾帧 → 关闭 primary/attaches → onClosed 摘除
            return;
        }
        if (!evt.isEmpty()) hub.publish(evt);
    }

    /**
     * 审批事件（msgBus 回调）：事件自带 userId 优先，缺省按 sessionId 定位属主推送给其 SSE 连接；
     * 两者都定不了 → 不推（缺 userId 且无属主宁缺勿串，不广播）。
     *
     * @return 是否真的推给了至少一条打开的连接（供调用方决定要不要返回 ack）
     */
    private boolean onApprovalEvent(TLMsg msg) {
        String sid = msg.getStringParam("sessionId", "");
        String owner = sid.isEmpty() ? null : sessionOwner.get(sid);
        Map<String, Object> evt = new LinkedHashMap<>();
        evt.put("type", "approval");
        evt.put("text", msg.getStringParam("text", ""));
        evt.put("approvalId", msg.getStringParam("approvalId", ""));
        evt.put("toolName", msg.getStringParam("toolName", ""));
        evt.put("description", msg.getStringParam("description", ""));
        evt.put("sessionId", sid);
        evt.put("rootSessionId", msg.getStringParam("rootSessionId", ""));
        // 来自后台任务执行会话的审批：带上发起会话与任务标识（前端提示"来自后台任务"并支持跳转）
        TaskSessionInfo tsi = sid.isEmpty() ? null : taskSessions.get(sid);
        if (tsi != null) {
            evt.put("parentSessionId", tsi.parentSessionId);
            evt.put("taskId", tsi.taskId);
            evt.put("fromTask", true);
        }
        evt.put("args", msg.getStringParam("args", "{}"));
        String json = GSON.toJson(evt);
        // 2026-10-13：按事件自带 userId 路由（与 task/sessionTitle 同口径）。
        // 此前只用 sessionOwner 反查属主，命中不了就"广播给所有用户"——控制台会话不在
        // sessionOwner 里，控制台的审批因此串给全部 webui 用户（不同账号可见、可误操作）。
        // 缺 userId 的旧事件回退按会话属主；两者都定不了 → 不推（宁缺勿串），
        // 返回 null/false 让发布方判定无人接收 → 转断点（不再有 stdout 兜底打印）。
        String evtUser = msg.getStringParam("userId", "");
        String targetUser = !evtUser.isEmpty() ? evtUser : owner;
        return broadcastToUser(targetUser, json);
    }

    /**
     * 审批已结束（决策/超时后 approvalGate 发布）：给该用户所有打开的页面推关框指令，
     * 命中的弹框立即自行关闭——此前审批被别处解决（另一窗口已决策/已被放弃）或超时失效后，
     * 弹框残留在屏幕上，再点任何按钮都报 already/not found，只能刷新页面。
     *
     * @return 是否真的推给了至少一条打开的连接（供调用方决定要不要返回 ack）
     */
    private boolean onApprovalResolved(TLMsg msg) {
        String approvalId = msg.getStringParam("approvalId", "");
        if (approvalId.isEmpty()) return false;
        Map<String, Object> evt = new LinkedHashMap<>();
        evt.put("type", "approvalResolved");
        evt.put("approvalId", approvalId);
        evt.put("state", msg.getStringParam("state", ""));
        evt.put("reason", msg.getStringParam("reason", ""));   // 结束原因（被中断/超时秒数/拒绝原因）
        String json = GSON.toJson(evt);
        // 与 onApprovalEvent 同口径：事件自带 userId 优先，缺省按会话属主回退；都定不了不推（宁缺勿串）
        String evtUser = msg.getStringParam("userId", "");
        String sid = msg.getStringParam("sessionId", "");
        String targetUser = !evtUser.isEmpty() ? evtUser : (sid.isEmpty() ? null : sessionOwner.get(sid));
        return broadcastToUser(targetUser, json);
    }

    /**
     * 任务会话归属登记（技能在任务启动时调用）：审批/事件定位到发起会话与属主。
     * execSession/userId 缺一则拒绝——缺 userId 的事件无法按用户路由。
     */
    private TLMsg onRegisterTaskSession(TLMsg msg) {
        String execSession = msg.getStringParam("execSession", "");
        String userId = msg.getStringParam("userId", "");
        if (execSession.isEmpty() || userId.isEmpty())
            return createMsg().setParam(RESULT, false);
        TaskSessionInfo info = new TaskSessionInfo();
        info.parentSessionId = msg.getStringParam("parentSessionId", "");
        info.taskId = msg.getStringParam("taskId", "");
        info.userId = userId;
        taskSessions.put(execSession, info);
        sessionOwner.put(execSession, userId);       // 审批/流事件按 sessionId 找属主用
        return createMsg().setParam(RESULT, true);
    }

    private TLMsg onUnregisterTaskSession(TLMsg msg) {
        String execSession = msg.getStringParam("execSession", "");
        if (!execSession.isEmpty()) {
            taskSessions.remove(execSession);
            sessionOwner.remove(execSession);
        }
        return createMsg().setParam(RESULT, true);
    }

    /**
     * 工具进度（msgBus 回调，跑在工具 worker 线程）：
     * 只做组包 + 入队，绝不在这里写 SSE——慢客户端不能拖住工具执行。
     */
    private TLMsg onToolProgress(TLMsg msg) {
        if (!subscribeToolProgress) return null;
        String userId = msg.getStringParam("userId", "");
        if (userId.isEmpty()) return null;
        java.util.concurrent.CopyOnWriteArrayList<TLWebChannel> list = eventChannels.get(userId);
        if (list == null || list.isEmpty()) return null;

        Map<String, Object> evt = new LinkedHashMap<>();
        evt.put("type", TOOL_PROGRESS_TOPIC);
        evt.put("agentName", msg.getStringParam("agentName", ""));
        evt.put("agentFamilyName", msg.getStringParam("agentFamilyName", ""));
        evt.put("executionId", msg.getStringParam("executionId", ""));
        evt.put("roundId", msg.getStringParam("roundId", ""));
        evt.put("sessionId", msg.getStringParam("sessionId", ""));
        evt.put("rootSessionId", msg.getStringParam("rootSessionId", ""));
        evt.put("userId", userId);
        evt.put("toolCallId", msg.getStringParam("toolCallId", ""));
        evt.put("toolName", msg.getStringParam("toolName", ""));
        evt.put("toolDisplayName", msg.getStringParam("toolDisplayName", ""));
        evt.put("moduleName", msg.getStringParam("moduleName", ""));
        evt.put("index", msg.getIntParam("index", 0));
        evt.put("total", msg.getIntParam("total", 0));
        evt.put("status", msg.getStringParam("status", ""));
        evt.put("durationMs", msg.getLongParam("durationMs", 0L));
        evt.put("message", msg.getStringParam("message", ""));
        String json = GSON.toJson(evt);
        try {
            toolProgressWriter.execute(() -> writeToEventChannels(userId, json));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return null;
        }
        return createMsg().setParam(RESULT, true);
    }

    /**
     * 工作流节点进度：只入队到有界 writer，慢 SSE 不阻塞引擎线程。
     * sessionId 可能是节点的合成会话；前端用 rootSessionId 兜底找父会话视图。
     */
    private TLMsg onWorkflowProgress(TLMsg msg) {
        if (!subscribeWorkflowProgress) return null;
        String userId = msg.getStringParam("userId", "");
        if (userId.isEmpty()) return null;
        java.util.concurrent.CopyOnWriteArrayList<TLWebChannel> list = eventChannels.get(userId);
        if (list == null || list.isEmpty()) return null;

        Map<String, Object> evt = new LinkedHashMap<>();
        evt.put("type", WORKFLOW_PROGRESS_TOPIC);
        evt.put("source", msg.getStringParam("source", "workflow"));
        evt.put("groupName", msg.getStringParam("groupName", ""));
        evt.put("groupDisplayName", msg.getStringParam("groupDisplayName", ""));
        evt.put("groupFamilyName", msg.getStringParam("groupFamilyName", ""));
        evt.put("attempt", msg.getIntParam("attempt", 1));
        evt.put("workflowName", msg.getStringParam("workflowName", ""));
        evt.put("workflowDisplayName", msg.getStringParam("workflowDisplayName", ""));
        evt.put("workflowFamilyName", msg.getStringParam("workflowFamilyName", ""));
        evt.put("runId", msg.getStringParam("runId", ""));
        evt.put("nodeId", msg.getStringParam("nodeId", ""));
        evt.put("nodeDisplayName", msg.getStringParam("nodeDisplayName", ""));
        evt.put("nodeType", msg.getStringParam("nodeType", ""));
        evt.put("status", msg.getStringParam("status", ""));
        evt.put("durationMs", msg.getLongParam("durationMs", 0L));
        evt.put("detail", msg.getStringParam("detail", ""));
        evt.put("totalNodes", msg.getIntParam("totalNodes", 0));
        evt.put("sessionId", msg.getStringParam("sessionId", ""));
        evt.put("userId", userId);
        evt.put("rootSessionId", msg.getStringParam("rootSessionId", ""));
        evt.put("roundId", msg.getStringParam("roundId", ""));
        // —— dynamic_agent 层级计划/分工进度元数据（仅 dynamic 计划触发的工作流才有 planId）——
        for (String k : new String[]{"planId", "parentPlanId", "parentTaskId", "taskId",
                "groupId", "groupTitle", "groupPath", "parentId", "agentLabel", "nodeSessionId"}) {
            if (msg.containsParam(k)) evt.put(k, msg.getStringParam(k, ""));
        }
        for (String k : new String[]{"planRevision", "planDepth", "groupTotal", "depth"}) {
            if (msg.containsParam(k)) evt.put(k, msg.getIntParam(k, 0));
        }
        String json = GSON.toJson(evt);
        try {
            workflowProgressWriter.execute(() -> writeToEventChannels(userId, json));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return null;
        }
        return createMsg().setParam(RESULT, true);
    }

    private void writeToEventChannels(String userId, String json) {
        broadcastToUser(userId, json);
    }

    /**
     * 任务生命周期事件（msgBus 回调：taskStarted/taskProgress/taskResult）：
     * 按 userId 推给其全部 SSE 连接（多标签/多端共享）；前端按 sessionId 决定渲染到哪个会话。
     *
     * @return 是否真的推给了至少一条打开的连接（供调用方决定要不要返回 ack）
     */
    private boolean onTaskLifecycleEvent(TLMsg msg) {
        String userId = msg.getStringParam("userId", "");
        Map<String, Object> evt = new LinkedHashMap<>();
        evt.put("type", msg.getAction());            // taskStarted | taskProgress | taskResult
        evt.put("taskId", msg.getStringParam("taskId", ""));
        evt.put("name", msg.getStringParam("name", ""));
        evt.put("kind", msg.getStringParam("kind", ""));
        evt.put("status", msg.getStringParam("status", ""));
        evt.put("sessionId", msg.getStringParam("sessionId", ""));           // 渲染目标（发起会话）
        evt.put("parentSessionId", msg.getStringParam("parentSessionId", ""));
        evt.put("parentRootSessionId", msg.getStringParam("parentRootSessionId", ""));
        evt.put("creationSessionId", msg.getStringParam("creationSessionId", ""));
        if (msg.containsParam("progressKind")) evt.put("progressKind", msg.getStringParam("progressKind", ""));
        if (msg.containsParam("toolName")) evt.put("toolName", msg.getStringParam("toolName", ""));
        if (msg.containsParam("text")) evt.put("text", msg.getStringParam("text", ""));
        String json = GSON.toJson(evt);
        return broadcastToUser(userId, json);
    }

    /**
     * 会话标题事件（msgBus 回调：agent 首轮自动起名后发布）：
     * 按 userId 推给其全部 SSE 连接，前端据此刷新侧栏标题。
     *
     * @return 是否真的推给了至少一条打开的连接（供调用方决定要不要返回 ack）
     */
    private boolean onSessionTitleEvent(TLMsg msg) {
        String userId = msg.getStringParam("userId", "");
        Map<String, Object> evt = new LinkedHashMap<>();
        evt.put("type", "sessionTitle");
        evt.put("sessionId", msg.getStringParam("sessionId", ""));
        evt.put("title", msg.getStringParam("title", ""));
        String json = GSON.toJson(evt);
        return broadcastToUser(userId, json);
    }

    /**
     * 任务清单事件（msgBus 回调：TLTodoSkill 每次 write 发布）：
     * 按事件自带的 userId 推给其全部 SSE 连接（与 sessionTitle/taskStarted 同口径；userId 缺失时
     * 回退用 sessionOwner 定位属主）；同时留档到 {@link #lastTodoBySession} 供断线重连重放。
     * 路由用 userId 而非 streamWriters 的 streamKey：事件通道（/api/events）按 userId 建、与流式通道无关。
     *
     * @return 是否真的推给了至少一条打开的连接（无人打开页面时事件静默丢弃，靠重放兜底）
     */
    private boolean onTodoEvent(TLMsg msg) {
        String sid = msg.getStringParam("sessionId", "");
        String userId = msg.getStringParam("userId", "");
        if (userId.isEmpty() && !sid.isEmpty()) userId = sessionOwner.getOrDefault(sid, "");
        Map<String, Object> evt = new LinkedHashMap<>();
        evt.put("type", "todo");
        evt.put("sessionId", sid);
        evt.put("rootSessionId", msg.getStringParam("rootSessionId", ""));
        evt.put("userId", userId);
        evt.put("text", msg.getStringParam("text", ""));
        evt.put("pendingCount", msg.getIntParam("pendingCount", 0));
        evt.put("inProgressCount", msg.getIntParam("inProgressCount", 0));
        evt.put("completedCount", msg.getIntParam("completedCount", 0));
        evt.put("failedCount", msg.getIntParam("failedCount", 0));
        // dynamic_agent 结构化计划树（层级/分组/agentLabel）+ 嵌套计划关联（无 plan 的旧 todo 事件不变）
        for (String k : new String[]{"planId", "parentPlanId", "parentTaskId"}) {
            if (msg.containsParam(k)) evt.put(k, msg.getStringParam(k, ""));
        }
        if (msg.containsParam("planRevision")) evt.put("planRevision", msg.getIntParam("planRevision", 0));
        if (msg.containsParam("planDepth")) evt.put("planDepth", msg.getIntParam("planDepth", 0));
        Object planObj = msg.getParam("plan");
        if (planObj instanceof Map) evt.put("plan", planObj);
        if (!sid.isEmpty()) lastTodoBySession.put(sid, evt);   // 先留档再推送：推送失败（无通道）也得能重放
        return broadcastToUser(userId, GSON.toJson(evt));
    }

    /** 前端上报当前打开的会话（页面加载/切会话/开新会话时调用；只记内存，不落盘） */
    private TLMsg onSetCurrentSession(TLMsg msg) {
        String userId = msg.getStringParam("userId", "");
        String sid = msg.getStringParam("sessionId", "");
        if (userId.isEmpty() || sid.isEmpty()) return createMsg().setParam(RESULT, true);
        // M-U4：sessionId 必须属于该用户（webchat_ 前缀/内存属主/持久属主）；他人会话不得设为当前会话
        if (sid.startsWith("webchat_") && !sid.startsWith("webchat_" + userId + "_"))
            return createMsg().setParam(RESULT, false).setParam("error", "无权设置该会话");
        String deny = denyForeignSession(sid, userId);
        if (deny != null)
            return createMsg().setParam(RESULT, false).setParam("error", deny);
        currentSessionByUser.put(userId, sid);
        currentSessionAt.put(userId, System.currentTimeMillis());
        return createMsg().setParam(RESULT, true);
    }

    /** 查询用户当前活动会话（定时任务执行期解析目标会话用）；未知/过期返回空串 */
    private TLMsg onGetCurrentSession(TLMsg msg) {
        String userId = msg.getStringParam("userId", "");
        return createMsg().setParam(RESULT, true)
                .setParam("sessionId", activeSessionOf(userId));
    }

    /** M-U5：当前会话带 TTL（防永久不失效） */
    private String activeSessionOf(String userId) {
        String sid = currentSessionByUser.getOrDefault(userId, "");
        if (sid.isEmpty()) return "";
        Long at = currentSessionAt.get(userId);
        if (at != null && System.currentTimeMillis() - at > currentSessionTtlMs) {
            currentSessionByUser.remove(userId);
            currentSessionAt.remove(userId);
            return "";
        }
        return sid;
    }

    // ======================== 离线消息箱 ========================

    /**
     * 用户在线状态（定时任务投递前查询）：online = 有前端上报的当前会话；
     * currentSession 供在线时把结果写回该会话。
     */
    private TLMsg onGetUserStatus(TLMsg msg) {
        String userId = msg.getStringParam("userId", "");
        String sid = activeSessionOf(userId);
        // M-U5：在线必须同时满足"当前会话未过期 + 存在打开的事件通道"（关页面/断网 SSE finally 会注销
        // 通道，旧实现只看永不失效的 currentSessionByUser → 任务结果投给已不在的会话而非离线消息箱）
        boolean online = !sid.isEmpty() && hasOpenEventChannel(userId);
        return createMsg().setParam(RESULT, true)
                .setParam("online", online)
                .setParam("sessionId", online ? sid : "");
    }

    /**
     * 离线投递：写入消息箱 + 推 inbox 事件（在线端实时更新未读 badge）。
     * 调用方：定时任务技能（用户离线时）；未来其他离线通知可复用。
     */
    private TLMsg onInboxAdd(TLMsg msg) {
        String userId = msg.getStringParam("userId", "");
        String text = msg.getStringParam("text", "");
        String source = msg.getStringParam("source", "task");
        String taskId = msg.getStringParam("taskId", "");
        if (userId.isEmpty() || text.isEmpty()) return createMsg().setParam(RESULT, false);
        inboxStore.add(userId, source, taskId, text);
        // 推事件：在线端（另一标签页）立即更新未读计数
        pushInboxEvent(userId, inboxStore.unreadCount(userId));
        return createMsg().setParam(RESULT, true);
    }

    /** 消息箱列表（含未读数 + 各类别计数）；category 为空/all = 全部，task/approval/system 按类别筛选 */
    private TLMsg onInboxList(TLMsg msg) {
        String userId = msg.getStringParam("userId", "");
        String category = msg.getStringParam("category", "all");
        Map<String, Map<String, Object>> counts = inboxStore.categoryCounts(userId);
        int total = 0;
        for (Map<String, Object> c : counts.values()) total += num(c.get("total"));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("unread", inboxStore.unreadCount(userId));
        data.put("category", category);
        data.put("total", total);
        data.put("counts", counts);
        data.put("list", inboxStore.list(userId, category, 50));
        return createMsg().setParam(RESULT, true).setParam("data", data);
    }

    /** 标记已读：id 为空 = 全部标记已读；返回剩余未读数 */
    private TLMsg onInboxRead(TLMsg msg) {
        String userId = msg.getStringParam("userId", "");
        Object id = msg.getParam("id");
        inboxStore.markRead(userId, id);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("unread", inboxStore.unreadCount(userId));
        return createMsg().setParam(RESULT, true).setParam("data", data);
    }

    /** 删除消息：id 非空 = 删单条；scope=read = 删全部已读；scope=all = 清空（必须显式指定，防误删） */
    private TLMsg onInboxDelete(TLMsg msg) {
        String userId = msg.getStringParam("userId", "");
        Object id = msg.getParam("id");
        String scope = msg.getStringParam("scope", "");
        boolean ok = inboxStore.delete(userId, id, scope);
        if (ok) pushInboxEvent(userId, inboxStore.unreadCount(userId));   // 删未读时角标立即回落
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("unread", inboxStore.unreadCount(userId));
        return createMsg().setParam(RESULT, ok)
                .setParam("message", ok ? "ok" : "缺少 id 或 scope")
                .setParam("data", data);
    }

    private static int num(Object o) { return o instanceof Number ? ((Number) o).intValue() : 0; }

    /** 推 inbox 事件给该用户全部 SSE 连接（复用 eventChannels，与 taskResult 同路） */
    private void pushInboxEvent(String userId, int unread) {
        try {
            Map<String, Object> evt = new LinkedHashMap<>();
            evt.put("type", "inbox");
            evt.put("unread", unread);
            String json = GSON.toJson(evt);
            broadcastToUser(userId, json);
        } catch (Exception e) {
            putLog("推送 inbox 事件失败: " + e, LogLevel.DEBUG);
        }
    }

    /**
     * 消息箱存储：复用框架 DB 模块（TLDatabase.getTable），表声明见 database_config.xml 的 aiInbox。
     * 惰性取表 + 失败降级（DB 未配置时静默空结果，不影响其它功能）。
     */
    private static class InboxStore {
        private final TLWebChatModule owner;
        private TLBaseModule table;

        InboxStore(TLWebChatModule owner) { this.owner = owner; }

        private TLBaseModule tbl() {
            if (table == null) {
                try { table = cn.tianlong.tlobject.db.TLDatabase.getTable("aiInbox", owner); }
                catch (Exception e) { owner.putLog("inbox 取表失败: " + e, LogLevel.DEBUG); }
            }
            return table;
        }

        void add(String userId, String source, String taskId, String text) {
            TLBaseModule t = tbl();
            if (t == null) return;
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("user_id", userId);
            p.put("source", source);
            p.put("task_id", taskId);
            p.put("text", text);
            p.put("is_read", 0);
            p.put("created_at", System.currentTimeMillis());
            owner.putMsg(t, owner.createMsg().setAction(cn.tianlong.tlobject.base.TLParamString.DB_INSERT)
                    .setParam(cn.tianlong.tlobject.base.TLParamString.DB_P_SQL,
                            "insert into [table] (user_id,source,task_id,text,is_read,created_at) values (?,?,?,?,?,?)")
                    .setParam(cn.tianlong.tlobject.base.TLParamString.DB_P_PARAMS, p));
        }

        int countAll(String userId) {
            TLBaseModule t = tbl();
            if (t == null || userId == null || userId.isEmpty()) return 0;
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("__uid", userId);
            TLMsg r = owner.putMsg(t, owner.createMsg()
                    .setAction(cn.tianlong.tlobject.base.TLParamString.DB_QUERY)
                    .setParam(cn.tianlong.tlobject.base.TLParamString.DB_P_SQL,
                            "select count(*) as cnt from [table] where user_id=?")
                    .setParam(cn.tianlong.tlobject.base.TLParamString.DB_P_PARAMS, p));
            Object row = firstRow(r);
            if (row instanceof Map) {
                Object c = ((Map<?, ?>) row).get("cnt");
                if (c instanceof Number) return ((Number) c).intValue();
            }
            return 0;
        }

        /** 彻底删除用户：清空该用户消息箱；表不可用时视为无消息（返回 true）。
         *  fail-closed：无响应或未明确 RESULT=true 均视为失败（否则删除用户后残留个人信息）。 */
        boolean deleteAll(String userId) {
            TLBaseModule t = tbl();
            // fail-closed：表不可用（未初始化/取表失败）不再当"无消息"返回 true——否则彻底删除
            // 用户时消息箱可能静默残留个人信息，与注释契约矛盾（2026-12-29 审计）
            if (t == null) return false;
            if (userId == null || userId.isEmpty()) return false;
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("__uid", userId);
            TLMsg r = owner.putMsg(t, owner.createMsg()
                    .setAction(cn.tianlong.tlobject.base.TLParamString.DB_DELETE)
                    .setParam(cn.tianlong.tlobject.base.TLParamString.DB_P_SQL,
                            "delete from [table] where user_id=?")
                    .setParam(cn.tianlong.tlobject.base.TLParamString.DB_P_PARAMS, p));
            return r != null
                    && r.parseBoolean(cn.tianlong.tlobject.base.TLParamString.RESULT, false);
        }

        int unreadCount(String userId) {
            TLBaseModule t = tbl();
            if (t == null || userId == null || userId.isEmpty()) return 0;
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("__uid", userId);
            TLMsg r = owner.putMsg(t, owner.createMsg()
                    .setAction(cn.tianlong.tlobject.base.TLParamString.DB_QUERY)
                    .setParam(cn.tianlong.tlobject.base.TLParamString.DB_P_SQL,
                            "select count(*) as cnt from [table] where user_id=? and is_read=0")
                    .setParam(cn.tianlong.tlobject.base.TLParamString.DB_P_PARAMS, p));
            Object row = firstRow(r);
            if (row instanceof Map) {
                Object c = ((Map<?, ?>) row).get("cnt");
                if (c instanceof Number) return ((Number) c).intValue();
            }
            return 0;
        }

        java.util.List<Map<String, Object>> list(String userId, String category, int limit) {
            java.util.List<Map<String, Object>> out = new java.util.ArrayList<>();
            TLBaseModule t = tbl();
            if (t == null || userId == null || userId.isEmpty()) return out;
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("__uid", userId);
            String where = categoryWhere(category, p);
            TLMsg r = owner.putMsg(t, owner.createMsg()
                    .setAction(cn.tianlong.tlobject.base.TLParamString.DB_QUERY)
                    .setParam(cn.tianlong.tlobject.base.TLParamString.DB_P_SQL,
                            "select `id`, `source`, `task_id`, `text`, `is_read`, `created_at` from [table] "
                                    + "where user_id=?" + where + " order by created_at desc limit " + Math.max(1, limit))
                    .setParam(cn.tianlong.tlobject.base.TLParamString.DB_P_PARAMS, p));
            if (r != null && r.getParam(cn.tianlong.tlobject.base.TLParamString.DB_R_RESULT) instanceof java.util.List) {
                for (Object o : (java.util.List<?>) r.getParam(cn.tianlong.tlobject.base.TLParamString.DB_R_RESULT)) {
                    if (o instanceof Map) out.add((Map<String, Object>) o);
                }
            }
            return out;
        }

        /** 类别 → SQL 片段。类别是固定枚举，不拼接用户输入（unknown 一律当全部）。 */
        private static String categoryWhere(String category, LinkedHashMap<String, Object> p) {
            if ("task".equals(category) || "approval".equals(category)) {
                p.put("__cat", category);
                return " and source=?";
            }
            if ("system".equals(category)) return " and (source is null or source not in ('task','approval'))";
            return "";
        }

        /**
         * 各类别消息数：source → 类别（task/approval，其余归 system）。
         * 返回 {task:{total,unread}, approval:{...}, system:{...}}，三类恒存在（前端无需兜底）。
         */
        Map<String, Map<String, Object>> categoryCounts(String userId) {
            Map<String, Map<String, Object>> out = new LinkedHashMap<>();
            for (String c : new String[]{"task", "approval", "system"}) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("total", 0);
                m.put("unread", 0);
                out.put(c, m);
            }
            TLBaseModule t = tbl();
            if (t == null || userId == null || userId.isEmpty()) return out;
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("__uid", userId);
            TLMsg r = owner.putMsg(t, owner.createMsg()
                    .setAction(cn.tianlong.tlobject.base.TLParamString.DB_QUERY)
                    .setParam(cn.tianlong.tlobject.base.TLParamString.DB_P_SQL,
                            "select source, count(*) as cnt, sum(case when is_read=0 then 1 else 0 end) as unread "
                                    + "from [table] where user_id=? group by source")
                    .setParam(cn.tianlong.tlobject.base.TLParamString.DB_P_PARAMS, p));
            if (r != null && r.getParam(cn.tianlong.tlobject.base.TLParamString.DB_R_RESULT) instanceof java.util.List) {
                for (Object o : (java.util.List<?>) r.getParam(cn.tianlong.tlobject.base.TLParamString.DB_R_RESULT)) {
                    if (!(o instanceof Map)) continue;
                    Map<?, ?> row = (Map<?, ?>) o;
                    String cat = categoryOf(row.get("source"));
                    Map<String, Object> m = out.get(cat);
                    m.put("total", num(m.get("total")) + num(row.get("cnt")));
                    m.put("unread", num(m.get("unread")) + num(row.get("unread")));
                }
            }
            return out;
        }

        private static String categoryOf(Object source) {
            String s = source == null ? "" : String.valueOf(source);
            return "task".equals(s) || "approval".equals(s) ? s : "system";
        }

        /** 删除：单条 / 已读 / 全部。返回是否已发起删除（id 与 scope 都缺省 = 不删，防误清空）。 */
        boolean delete(String userId, Object id, String scope) {
            TLBaseModule t = tbl();
            if (t == null || userId == null || userId.isEmpty()) return false;
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("__uid", userId);
            String sql;
            if (id != null && !String.valueOf(id).isEmpty()) {
                p.put("__id", id);
                sql = "delete from [table] where user_id=? and id=?";
            } else if ("read".equals(scope)) {
                sql = "delete from [table] where user_id=? and is_read=1";
            } else if ("all".equals(scope)) {
                sql = "delete from [table] where user_id=?";
            } else {
                return false;
            }
            owner.putMsg(t, owner.createMsg()
                    .setAction(cn.tianlong.tlobject.base.TLParamString.DB_DELETE)
                    .setParam(cn.tianlong.tlobject.base.TLParamString.DB_P_SQL, sql)
                    .setParam(cn.tianlong.tlobject.base.TLParamString.DB_P_PARAMS, p));
            return true;
        }

        void markRead(String userId, Object id) {
            TLBaseModule t = tbl();
            if (t == null || userId == null || userId.isEmpty()) return;
            LinkedHashMap<String, Object> p = new LinkedHashMap<>();
            p.put("__uid", userId);
            String sql;
            if (id != null && !String.valueOf(id).isEmpty()) {
                p.put("__id", id);
                sql = "update [table] set is_read=1 where user_id=? and id=?";
            } else {
                sql = "update [table] set is_read=1 where user_id=?";
            }
            owner.putMsg(t, owner.createMsg().setAction(cn.tianlong.tlobject.base.TLParamString.DB_UPDATE)
                    .setParam(cn.tianlong.tlobject.base.TLParamString.DB_P_SQL, sql)
                    .setParam(cn.tianlong.tlobject.base.TLParamString.DB_P_PARAMS, p));
        }

        @SuppressWarnings("unchecked")
        private Object firstRow(TLMsg r) {
            if (r == null) return null;
            Object res = r.getParam(cn.tianlong.tlobject.base.TLParamString.DB_R_RESULT);
            if (res instanceof java.util.List && !((java.util.List<?>) res).isEmpty())
                return ((java.util.List<?>) res).get(0);
            return null;
        }
    }

    private void subscribeToolProgressBus() {
        if (!subscribeToolProgress) return;
        try {
            TLMsg reg = putMsg("msgBus", createMsg().setAction("registBus")
                    .setParam("destination", TOOL_PROGRESS_TOPIC).setParam("object", this));
            if (reg == null || !Boolean.TRUE.equals(reg.getParam(RESULT)))
                putLog("webui 订阅工具进度事件被拒绝", LogLevel.WARN);
            else
                putLog("webui 已订阅工具进度事件（msgBus toolProgress）", LogLevel.INFO);
        } catch (Exception e) {
            putLog("webui 订阅工具进度事件失败: " + e, LogLevel.WARN);
        }
    }

    private void subscribeWorkflowProgressBus() {
        if (!subscribeWorkflowProgress) return;
        try {
            TLMsg reg = putMsg("msgBus", createMsg().setAction("registBus")
                    .setParam("destination", WORKFLOW_PROGRESS_TOPIC).setParam("object", this));
            if (reg == null || !Boolean.TRUE.equals(reg.getParam(RESULT)))
                putLog("webui 订阅工作流节点进度事件被拒绝", LogLevel.WARN);
            else
                putLog("webui 已订阅工作流节点进度事件（msgBus workflowProgress）", LogLevel.INFO);
        } catch (Exception e) {
            putLog("webui 订阅工作流节点进度事件失败: " + e, LogLevel.WARN);
        }
    }

    /**
     * 图级 HITL 审批事件：暂停时推给该用户全部 SSE 连接（WebUI 弹批准/放弃浮层）。
     * 与 workflowProgress 共用订阅开关/有界 writer；队列满时退化为同步写（审批不能丢）。
     */
    private TLMsg onWorkflowApproval(TLMsg msg) {
        if (!subscribeWorkflowProgress) return null;
        String userId = msg.getStringParam("userId", "");
        if (userId.isEmpty()) return null;
        java.util.concurrent.CopyOnWriteArrayList<TLWebChannel> list = eventChannels.get(userId);
        if (list == null || list.isEmpty()) return null;

        Map<String, Object> evt = new LinkedHashMap<>();
        evt.put("type", WORKFLOW_APPROVAL_TOPIC);
        evt.put("source", msg.getStringParam("source", "workflow"));
        evt.put("workflowName", msg.getStringParam("workflowName", ""));
        evt.put("workflowDisplayName", msg.getStringParam("workflowDisplayName", ""));
        evt.put("workflowFamilyName", msg.getStringParam("workflowFamilyName", ""));
        evt.put("threadId", msg.getStringParam("threadId", ""));
        evt.put("nodeId", msg.getStringParam("nodeId", ""));
        evt.put("nodeDisplayName", msg.getStringParam("nodeDisplayName", ""));
        evt.put("pauseReason", msg.getStringParam("pauseReason", ""));
        evt.put("approvalMessage", msg.getStringParam("approvalMessage", ""));
        Object approvalContext = msg.getParam("approvalContext");
        if (approvalContext != null) evt.put("approvalContext", approvalContext);
        evt.put("waiting", msg.parseBoolean("waiting", false));
        evt.put("sessionId", msg.getStringParam("sessionId", ""));
        evt.put("rootSessionId", msg.getStringParam("rootSessionId", ""));
        evt.put("roundId", msg.getStringParam("roundId", ""));
        evt.put("userId", userId);
        String json = GSON.toJson(evt);
        // M-U3：无打开通道不 ack（旧实现无条件 true，发布方误判已送达）；有通道时异步入有界
        // writer（保持引擎线程不被慢 SSE 阻塞——进度/审批都很频繁），ack 表示已接收投递
        if (!hasOpenEventChannel(userId)) return null;
        try {
            workflowProgressWriter.execute(() -> writeToEventChannels(userId, json));
            return createMsg().setParam(RESULT, true);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            boolean sent = broadcastToUser(userId, json);
            return sent ? createMsg().setParam(RESULT, true) : null;
        }
    }

    private void subscribeWorkflowApprovalBus() {
        if (!subscribeWorkflowProgress) return;
        try {
            TLMsg reg = putMsg("msgBus", createMsg().setAction("registBus")
                    .setParam("destination", WORKFLOW_APPROVAL_TOPIC).setParam("object", this));
            if (reg == null || !Boolean.TRUE.equals(reg.getParam(RESULT)))
                putLog("webui 订阅工作流审批事件被拒绝", LogLevel.WARN);
            else
                putLog("webui 已订阅工作流审批事件（msgBus workflowApproval）", LogLevel.INFO);
        } catch (Exception e) {
            putLog("webui 订阅工作流审批事件失败: " + e, LogLevel.WARN);
        }
    }

    private void subscribeApprovalEvents() {
        try {
            TLMsg regMsg = putMsg("msgBus", createMsg().setAction("registBus")
                    .setParam("destination", "approvalEvent").setParam("object", this));
            if (regMsg == null || !Boolean.TRUE.equals(regMsg.getParam(RESULT)))
                putLog("webui 订阅审批事件被拒绝", LogLevel.WARN);
            else
                putLog("webui 已订阅审批事件（msgBus approvalEvent）", LogLevel.INFO);
            // 定时任务结果事件（TLScheduleTaskSkill 到点执行后发布）
            TLMsg taskRegMsg = putMsg("msgBus", createMsg().setAction("registBus")
                    .setParam("destination", "taskResult").setParam("object", this));
            if (taskRegMsg == null || !Boolean.TRUE.equals(taskRegMsg.getParam(RESULT)))
                putLog("webui 订阅定时任务结果事件被拒绝", LogLevel.WARN);
            else
                putLog("webui 已订阅定时任务结果事件（msgBus taskResult）", LogLevel.INFO);
            // 任务生命周期事件·启动（TLScheduleTaskSkill 任务开跑时发布）
            TLMsg taskStartRegMsg = putMsg("msgBus", createMsg().setAction("registBus")
                    .setParam("destination", "taskStarted").setParam("object", this));
            if (taskStartRegMsg == null || !Boolean.TRUE.equals(taskStartRegMsg.getParam(RESULT)))
                putLog("webui 订阅任务启动事件被拒绝", LogLevel.WARN);
            else
                putLog("webui 已订阅任务启动事件（msgBus taskStarted）", LogLevel.INFO);
            // 任务生命周期事件·进度（流式 chunk / 工具事件）
            TLMsg taskProgRegMsg = putMsg("msgBus", createMsg().setAction("registBus")
                    .setParam("destination", "taskProgress").setParam("object", this));
            if (taskProgRegMsg == null || !Boolean.TRUE.equals(taskProgRegMsg.getParam(RESULT)))
                putLog("webui 订阅任务进度事件被拒绝", LogLevel.WARN);
            else
                putLog("webui 已订阅任务进度事件（msgBus taskProgress）", LogLevel.INFO);
            // 会话标题事件（agent 首轮自动起名 / 改名后发布）
            TLMsg titleRegMsg = putMsg("msgBus", createMsg().setAction("registBus")
                    .setParam("destination", "sessionTitle").setParam("object", this));
            if (titleRegMsg == null || !Boolean.TRUE.equals(titleRegMsg.getParam(RESULT)))
                putLog("webui 订阅会话标题事件被拒绝", LogLevel.WARN);
            else
                putLog("webui 已订阅会话标题事件（msgBus sessionTitle）", LogLevel.INFO);
            // 任务清单变更事件（TLTodoSkill 每次 write 发布）
            TLMsg todoRegMsg = putMsg("msgBus", createMsg().setAction("registBus")
                    .setParam("destination", "todoEvent").setParam("object", this));
            if (todoRegMsg == null || !Boolean.TRUE.equals(todoRegMsg.getParam(RESULT)))
                putLog("webui 订阅任务清单事件被拒绝", LogLevel.WARN);
            else
                putLog("webui 已订阅任务清单事件（msgBus todoEvent）", LogLevel.INFO);
            // 审批结束事件（approvalGate 决策/超时后发布：弹框自愈关闭）
            TLMsg resolvedRegMsg = putMsg("msgBus", createMsg().setAction("registBus")
                    .setParam("destination", "approvalResolved").setParam("object", this));
            if (resolvedRegMsg == null || !Boolean.TRUE.equals(resolvedRegMsg.getParam(RESULT)))
                putLog("webui 订阅审批结束事件被拒绝", LogLevel.WARN);
            else
                putLog("webui 已订阅审批结束事件（msgBus approvalResolved）", LogLevel.INFO);
        } catch (Exception e) {
            putLog("msgBus 订阅事件失败: " + e, LogLevel.WARN);
        }
    }

    /** 查询会话累计 tokens（agentMonitor 未注册时返回 0，静默降级） */
    private long querySessionTokenTotal(String sessionId) {
        try {
            TLMsg m = createMsg().setAction(MONITOR_GETSESSIONTOKENUSAGE)
                    .setParam(AI_P_SESSIONID, sessionId);
            m.setSystemParam(IGNOREMODULEISNULL, true);
            TLMsg r = putMsg(M_AGENTMONITOR, m);
            return (r != null && r.parseBoolean("found", false)) ? r.getLongParam(AI_P_TOTALTOKENS, 0L) : 0L;
        } catch (Exception e) { return 0L; }
    }

    /** 查询进程级 token 总累计 */
    private long queryProcessTokenTotal() {
        try {
            TLMsg m = createMsg().setAction(MONITOR_GETPROCESSTOKENUSAGE);
            m.setSystemParam(IGNOREMODULEISNULL, true);
            TLMsg r = putMsg(M_AGENTMONITOR, m);
            return r != null ? r.getLongParam(AI_P_TOTALTOKENS_PROCESS, 0L) : 0L;
        } catch (Exception e) { return 0L; }
    }

    /** 框架对象 → JSON 友好结构（TLConversationHistory 特殊处理，其余 toString） */
    private Object toJsonable(Object o) {
        if (o == null) return null;
        if (o instanceof String || o instanceof Number || o instanceof Boolean) return o;
        if (o instanceof TLConversationHistory) {
            TLConversationHistory ch = (TLConversationHistory) o;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("role", String.valueOf(ch.getRole()).toLowerCase());
            m.put("content", ch.getContent());
            // 工具名：历史回放的卡片标题与“view_image 输入图不进下载框”都依赖它
            if (ch.getName() != null && !ch.getName().isEmpty()) m.put("name", ch.getName());
            if (ch.hasAttachments()) m.put("attachments", toJsonable(ch.getAttachments()));
            if (ch.hasImages()) m.put("images", toJsonable(ch.getImages()));
            // 结构化文件报告（后端判定，随终答 metadata 持久化）：历史回放直接消费
            Map<String, Object> meta = ch.getMetadata();
            if (meta != null) {
                if (meta.containsKey("files"))
                    m.put("files", toJsonable(meta.get("files")));
                if (meta.containsKey("deletedFiles"))
                    m.put("deletedFiles", toJsonable(meta.get("deletedFiles")));
                if (meta.containsKey("toolDisplayName"))
                    m.put("displayName", toJsonable(meta.get("toolDisplayName")));
            }
            if (ch.isAssistantWithToolCalls()) {
                // 工具轮中间说明：前端渲染为过程旁白，不参与终答/下载框路径归集。
                // 老会话无额外标注，content 空时按 toolCalls 现场合成，无需数据迁移。
                m.put("toolRound", true);
                String narration = TLProcessNarration.historyNarration(ch);
                if (!narration.isEmpty()) m.put("narration", narration);
            }
            return m;
        }
        // ⚠ 必须在通用 Map/List 兜底之前：否则会被 String.valueOf 拍成 cn.tianlong...@1a2b
        if (o instanceof TLAttachmentRef) {
            TLAttachmentRef r = (TLAttachmentRef) o;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", String.valueOf(r.getKind()));
            m.put("name", r.getName());
            m.put("mime", r.getMime());
            if (r.getPath() != null) {
                String q = r.getPath();
                try { q = java.net.URLEncoder.encode(q, "UTF-8"); } catch (Exception ignored) {}
                m.put("url", "/api/image?path=" + q);
            } else if (r.getUrl() != null) {
                m.put("url", r.getUrl());
            }
            m.put("size", r.getSize());
            m.put("meta", r.getMeta());
            return m;
        }
        if (o instanceof TLAgentMonitor.StageRecord) {
            TLAgentMonitor.StageRecord rec = (TLAgentMonitor.StageRecord) o;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ts", rec.ts);
            m.put("agentName", rec.agentName);
            m.put("sessionId", rec.sessionId);
            m.put("roundId", rec.roundId);
            m.put("stage", rec.stage);
            m.put("detail", rec.detail);
            m.put("durationMs", rec.durationMs);
            m.put("payload", rec.payload);
            return m;
        }
        if (o instanceof Map) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) {
                m.put(String.valueOf(e.getKey()), toJsonable(e.getValue()));
            }
            return m;
        }
        if (o instanceof List) {
            List<Object> l = new ArrayList<>();
            for (Object i : (List<?>) o) l.add(toJsonable(i));
            return l;
        }
        return String.valueOf(o);
    }

    private Map<String, Object> okMap(String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("message", message);
        return out;
    }

    private Map<String, Object> failMap(String error) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", false);
        out.put("error", error);
        return out;
    }

    /** continue 响应富化：running + attachMode（replay/live），供前端决定是否跳过历史尾部半轮。 */
    static void enrichContinueData(Map<String, Object> data, TLWebStreamHub hub) {
        enrichContinueData(data, hub, true);   // 兼容旧调用：无 loginId 信息时按可发送
    }

    /** 带发送权富化：canSend=false 时前端 busy 态显示只读、不提供可用「插话」。 */
    static void enrichContinueData(Map<String, Object> data, TLWebStreamHub hub, boolean canSend) {
        if (data == null || hub == null || hub.isClosed()) return;
        data.put("running", true);
        data.put("attachMode", hub.attachMode());
        data.put("canSend", canSend);
    }

    /** 当前登录是否有该会话的发送权（null/空 loginId 兼容旧前端，与 chat 校验一致）。 */
    static boolean canSend(String ownerLoginId, String loginId) {
        return ownerLoginId == null || loginId == null || loginId.isEmpty()
                || ownerLoginId.equals(loginId);
    }
}
