package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.*;

/**
 * 工具授权桥接模块（框架级）—— 在 toolExecBatch 执行前检查每个工具的授权，
 * 拒绝的从 tasks 列表移除；执行后补回 denied 结果。
 *
 * <p>通过 before/afterMsgTable 挂钩到 TLToolExecutor.toolExecBatch：</p>
 * <pre>
 * &lt;beforeMsgTable&gt;
 *     &lt;action name="toolExecBatch"&gt;
 *         &lt;msg action="authForBatch" destination="appAuthModule" useInputMsg="true"/&gt;
 *     &lt;/action&gt;
 * &lt;/beforeMsgTable&gt;
 * &lt;afterMsgTable&gt;
 *     &lt;action name="toolExecBatch"&gt;
 *         &lt;msg action="fillDenied" destination="appAuthModule" useInputMsg="true"/&gt;
 *     &lt;/action&gt;
 * &lt;/afterMsgTable&gt;
 * </pre>
 *
 * <p>参数：</p>
 * <ul>
 *   <li>userModule — 用户信息模块名（契约：action=getUserInfo, 入参 userId, 出参 userid/role/group）</li>
 *   <li>authModule  — 授权模块名，默认 "auth"</li>
 *   <li>failClosedOnError — 默认 true（P2-5 安全默认：用户/授权模块不可用或异常时拒绝本批
 *       非内建工具）；确需旧 fail-open 语义时显式配置 false</li>
 * </ul>
 */
public class TLAppAuthModule extends TLBaseModule {

    private String userModule;
    private String authModule = "auth";
    /** 用户/授权模块不可用时是否 fail-closed（P2-5：默认 true；显式 false 可回退旧 fail-open 语义） */
    private boolean failClosedOnError = true;

    public TLAppAuthModule() { super(); }
    public TLAppAuthModule(String name) { super(name); }
    public TLAppAuthModule(String name, TLObjectFactory modulefactory) { super(name, modulefactory); }

    @Override
    protected void initProperty() {
        super.initProperty();
        if (params != null) {
            userModule = params.get("userModule");
            if (params.get("authModule") != null)
                authModule = params.get("authModule");
            failClosedOnError = "true".equalsIgnoreCase(params.get("failClosedOnError"));
        }
    }

    @Override
    protected TLBaseModule init() { return this; }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        switch (msg.getAction()) {
            case "authForBatch":
                return doAuthForBatch(fromWho, msg);
            case "fillDenied":
                return doFillDenied(fromWho, msg);
            default:
                return null;
        }
    }

    // ======================== before 钩子：过滤未授权工具 ========================

    @SuppressWarnings("unchecked")
    private TLMsg doAuthForBatch(Object fromWho, TLMsg msg) {
        TLMsg originalMsg = (TLMsg) msg.getSystemParam(DOWITHMSG);
        if (originalMsg == null) return null;
        List<TLToolExecutor.ToolTask> src = (List<TLToolExecutor.ToolTask>) originalMsg.getListParam("tasks", null);
        if (src == null || src.isEmpty())
            return null;
        // 拷贝再过滤：getListParam 返回调用方同一引用，外部驱动用 List.of/不可变列表时
        // iterator.remove() 会抛 UOE（经框架异常链可能关停应用）。过滤结果必须写回原消息，
        // 执行器 executeTools 会从 originalMsg 重新读取。
        List<TLToolExecutor.ToolTask> tasks = new ArrayList<>(src);
        originalMsg.setParam("tasks", tasks);

        List<Map<String, String>> deniedList = new ArrayList<>();

        // userId 从原消息（TODOOLEXECUTE）读——消息流里一直带会话/用户 id，一批任务同一用户，
        // 不必存放在 Task 上（executeTools 也从同一消息取 userId）
        String userId = String.valueOf(originalMsg.getSystemParam("userId", "default"));

        Iterator<TLToolExecutor.ToolTask> it = tasks.iterator();
        while (it.hasNext()) {
            TLToolExecutor.ToolTask task = it.next();
            // 内建工具（无目标模块）跳过授权
            if (task.module == null) continue;
            // 工具管理器已自行完成授权的任务跳过按模块名的通用授权（通用任务提示，无个性化语义）
            if (task.authExempt) {
                putLog("authForBatch: PASS authExempt task=" + task.functionName
                        + " module=" + task.moduleName + " userId=" + userId, LogLevel.DEBUG, "appAuth");
                continue;
            }
            // H-47：授权键以执行对象实际模块名为准——task.moduleName 为空而其 module 非空时旧实现
            // 直接跳过鉴权（绕过）；两者不一致时按实际执行模块鉴权并 WARN
            String authModuleName = task.moduleName;
            if (task.module instanceof TLBaseModule) {
                TLBaseModule bm = (TLBaseModule) task.module;
                String actualName = bm.getName();
                String fam = bm.getFamilyName();
                String resolved = (actualName != null && !actualName.isEmpty()) ? actualName
                        : (fam != null && !fam.isEmpty() ? fam : "");
                boolean matchesActual = authModuleName != null
                        && (authModuleName.equals(actualName) || authModuleName.equals(fam));
                if (!matchesActual) {
                    if (authModuleName != null && !authModuleName.isEmpty()) {
                        putLog("authForBatch: task.moduleName(" + authModuleName
                                + ") 与执行模块实际名(" + resolved + ") 不一致，按实际模块名鉴权",
                                LogLevel.WARN, "appAuth");
                    }
                    if (!resolved.isEmpty()) authModuleName = resolved;
                }
            }
            if (authModuleName == null || authModuleName.isEmpty()) {
                // 有执行模块却拿不到模块名：不能当内建跳过（fail-closed）
                putLog("authForBatch: DENIED task.module 非空但无法确定鉴权模块名: "
                        + task.functionName, LogLevel.WARN, "appAuth");
                deniedList.add(deniedEntry(task.toolCallId, "unknown_module", "无法确定鉴权模块名"));
                it.remove();
                continue;
            }

            // 1. 获取用户信息
            TLMsg userInfo = resolveUserInfo(userId);
            if (userInfo == null) {
                if (failClosedOnError) {
                    putLog("authForBatch: DENIED (fail-closed) cannot resolve user info for "
                            + userId + ", module=" + authModuleName, LogLevel.WARN, "appAuth");
                    deniedList.add(deniedEntry(task.toolCallId, "auth_unavailable", "无法解析用户信息"));
                    it.remove();
                } else {
                    putLog("authForBatch: cannot resolve user info for " + userId + ", skip auth",
                            LogLevel.WARN, "appAuth");
                }
                continue;
            }

            // 2. 调 TLAuthModule 做授权（去掉 _msgId_: 前缀）
            String checkAction = task.action;
            if (checkAction != null && checkAction.startsWith("_msgId_:"))
                checkAction = checkAction.substring("_msgId_:".length());
            TLMsg authMsg = createMsg()
                    .setAction("authForModule")
                    .setParam("checkModule", authModuleName)
                    .setParam("checkAction", checkAction)
                    .setParam("userid", userInfo.getParam("userid"))
                    .setParam("role", userInfo.getParam("role"))
                    .setParam("group", userInfo.getParam("group"));
            authMsg.setSystemParam(IGNOREMODULEISNULL, true);   // 授权模块缺失由下方按 failClosed 处理，不关停应用

            TLMsg authResult = null;
            boolean authCallFailed = false;
            try {
                authResult = putMsg(authModule, authMsg);
            } catch (Exception e) {
                authCallFailed = true;
                putLog("authForBatch: auth module call failed: " + e, LogLevel.WARN, "appAuth");
            }
            // 注意：TLAuthModule 放行时返回 null（约定 donextMsg!=false 即通过）；null 不是不可用。
            // 不可用证据：抛异常、框架 missing-module 标记 IGNOREMODULEISNULL=false、或非 null 返回
            // 且 donextMsg 既非明确 false 也非明确 true 的未知形态（H-47：不再默认当放行）。
            Object donext = authResult == null ? null : authResult.getSystemParam("donextMsg");
            boolean explicitDeny = authResult != null
                    && (Boolean.FALSE.equals(donext) || "false".equalsIgnoreCase(String.valueOf(donext)));
            boolean explicitAllow = donext != null && !explicitDeny
                    && (Boolean.TRUE.equals(donext) || "true".equalsIgnoreCase(String.valueOf(donext)));
            boolean unknownShape = authResult != null && !explicitDeny && !explicitAllow;
            boolean authUnavailable = authCallFailed
                    || (authResult != null && Boolean.FALSE.equals(authResult.getParam(IGNOREMODULEISNULL)))
                    || unknownShape;

            // 3. 拒绝 / 授权模块不可用 → 移除
            if (authUnavailable) {
                if (failClosedOnError) {
                    putLog("authForBatch: DENIED (fail-closed) auth module unavailable"
                            + (unknownShape ? " (unknown response shape)" : "")
                            + ": " + authModule + ", module=" + authModuleName, LogLevel.WARN, "appAuth");
                    deniedList.add(deniedEntry(task.toolCallId, "auth_unavailable", "授权模块不可用"));
                    it.remove();
                } else {
                    putLog("authForBatch: auth module unavailable (" + authModule
                            + "), skip auth (fail-open)", LogLevel.WARN, "appAuth");
                }
            } else if (explicitDeny) {
                putLog("authForBatch: DENIED module=" + authModuleName + " action=" + task.action
                        + " userId=" + userId
                        + " reason=" + authResult.getParam("denyType") + "/" + authResult.getParam("denyValue"),
                        LogLevel.WARN, "appAuth");
                deniedList.add(deniedEntry(task.toolCallId,
                        (String) authResult.getParam("denyType"),
                        (String) authResult.getParam("denyValue")));
                it.remove();
            } else {
                putLog("authForBatch: PASS module=" + authModuleName + " action=" + task.action
                        + " userId=" + userId, LogLevel.DEBUG, "appAuth");
            }
        }

        // 暂存到原始 msg 系统参数，供 after 钩子读取
        if (!deniedList.isEmpty()) {
            originalMsg.setSystemParam("_deniedTasks", deniedList);
            putLog("authForBatch: denied " + deniedList.size() + " tool(s)", LogLevel.INFO, "appAuth");
        }
        return null;
    }

    private static Map<String, String> deniedEntry(String toolCallId, String denyType, String denyValue) {
        Map<String, String> denied = new HashMap<>();
        denied.put("toolCallId", toolCallId);
        denied.put("denyType", denyType == null ? "auth_unavailable" : denyType);
        denied.put("denyValue", denyValue == null ? "" : denyValue);
        return denied;
    }

    /** 调 userModule 获取用户角色/分组 */
    private TLMsg resolveUserInfo(String userId) {
        if (userModule == null || userModule.isEmpty())
            return null;
        try {
            TLMsg q = createMsg().setAction("getUserInfo").setParam("userId", userId);
            q.setSystemParam(IGNOREMODULEISNULL, true);   // 用户模块缺失走 failClosedOnError 判定，不关停应用
            TLMsg result = putMsg(userModule, q);
            if (result == null) return null;
            if (Boolean.FALSE.equals(result.getParam(IGNOREMODULEISNULL))) return null;
            // 用户模块发生 StorageException 时返回降级身份（defaultRole + storageError=true）：
            // 这是"用户信息不可用"，不能当作正常身份送给授权模块（failClosedOnError 必须拒绝）
            Object storageErr = result.getParam("storageError");
            if (Boolean.TRUE.equals(storageErr)
                    || (storageErr != null && "true".equalsIgnoreCase(String.valueOf(storageErr)))) {
                putLog("resolveUserInfo: user storage error for " + userId + ", treat as unavailable",
                        LogLevel.WARN, "appAuth");
                return null;
            }
            // 确保有 userid 字段
            if (result.getParam("userid") == null)
                result.setParam("userid", userId);
            return result;
        } catch (Exception e) {
            // 用户模块抖动/未就绪只跳过本批授权（既有 fail-open 语义），不能把异常抛出去
            // 中断整批工具执行——putMsg 同步路径不吞异常
            putLog("resolveUserInfo failed for " + userId + ": " + e, LogLevel.WARN, "appAuth");
            return null;
        }
    }

    // ======================== after 钩子：补 denied 结果 ========================

    @SuppressWarnings("unchecked")
    private TLMsg doFillDenied(Object fromWho, TLMsg msg) {
        // executeTools 的返回值在 PRERESULT 里
        TLMsg execResult = (TLMsg) msg.getSystemParam(PRERESULT);
        if (execResult == null)
            return null;

        // 从原始 msg（DOWITHMSG）读取 before 钩子暂存的拒绝列表
        TLMsg originalMsg = (TLMsg) msg.getSystemParam(DOWITHMSG);
        List<Map<String, String>> deniedList = originalMsg != null
                ? (List<Map<String, String>>) originalMsg.getSystemParam("_deniedTasks") : null;
        if (deniedList == null || deniedList.isEmpty())
            return execResult;  // 无拒绝，返回原始结果

        // 追加 denied 结果（重建为可修改列表）
        List<TLToolExecutor.ToolResult> results = (List<TLToolExecutor.ToolResult>) execResult.getListParam("results", null);
        List<TLToolExecutor.ToolResult> mutableResults = results != null
                ? new ArrayList<>(results) : new ArrayList<>();
        execResult.setParam("results", mutableResults);

        for (Map<String, String> denied : deniedList) {
            TLToolExecutor.ToolResult tr = new TLToolExecutor.ToolResult(
                    denied.get("toolCallId"),
                    "Tool denied: " + denied.get("denyType") + " - " + denied.get("denyValue"));
            tr.state = "denied";
            tr.stateExtra = denied.get("denyType") + ": " + denied.get("denyValue");
            mutableResults.add(tr);
        }

        putLog("fillDenied: added " + deniedList.size() + " denied result(s), total=" + mutableResults.size(), LogLevel.INFO, "appAuth");
        return execResult;
    }
}
