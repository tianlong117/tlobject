# WebUI 轮内插话（steering）设计

日期：2026-11-29
状态：已实现（2026-11-29）

## 背景与问题

场景：一轮对话内执行 10 项任务清单（`todo` 工具维护），执行到第 5 项时用户想修改第 8 项需求。当前行为：

- 前端 `sendMessage()` 在 `view.busy` 时直接 return（`app.js:1365`）；`setBusy(true)` 把「发送」换成「停止」（`app.js:1559-1567`），回车无反应。
- 后端同一会话同时只允许一个流轮：`TLWebChatModule.doChatStream` 的 `streamHubs.putIfAbsent` 命中未关闭 hub 返回「该会话已有进行中的对话，请先停止」（`TLWebChatModule.java:1683-1686`）。
- 用户只能「停止」：`ChatTurn` 在取消/迭代边界返回 `TurnOutcome.Aborted`，`commitTurn` 会把已完成的工具结果与 todo 状态落盘（`TLAiAgent.java:1887-1904`），但**在途的 LLM/工具调用被取消**，且不会自动继续剩余清单——用户需再发一句话继续，体感是"这轮白跑"。
- 结果：任务执行期间用户没有任何"改需求"的通道。

结论：缺少**轮内插话（steering）** 机制：消息不新开一轮，在安全点注入当前 `ChatTurn`，模型更新清单后继续。

## 目标 / 非目标

**目标**

1. 本轮运行中用户仍可发送消息；消息不新开一轮、不取消在途调用。
2. 在安全点把插话作为 `user` 消息注入当前 `ChatTurn`；模型更新清单后继续，已完成步骤不重做。
3. 消息不丢：轮末未消费的留在队列，下一轮第一次迭代生效；接口失败可回退普通发送。
4. 多端可见：同会话 primary（发送方）与 attach（只读观看者）都看到插话气泡；刷新/重登后历史包含该消息。
5. 发送权语义不变：只有会话 owner 登录能插话；只读观看者需先接管。

**非目标**

- 不打断在途 LLM/工具调用（不做"立即插话"；用户选择安全点语义）。
- 插话不带附件（文本 only）。
- 轮末未消费的插话不自动开新一轮。
- 不接控制台（`TLChatConsole` 同步模型，无 busy 窗口）。
- 不改审批/断点、后台任务、`sessionLogin` 接管语义。

## 术语与语义

- **插话**：当前轮运行中的用户补充/修改指令。
- **安全点**：
  1. 每次迭代顶部（上一次工具批次执行完、下一次 LLM 请求前）；
  2. 无 tool_calls 的终答收尾前；
  3. `directOutput` 直出收尾前。
- **生效延迟**：当前步骤剩余时间。若当前是长工具/子 agent 调用，插话等它返回后才生效。
- **本轮**：一次 `ChatTurn.run()` 的完整工具循环；插话追加到本轮 history，`roundId` 不变。

## 权限模型

| 能力 | owner 登录 | 同账号只读观看者 | 其他账号 |
|---|---|---|---|
| 看历史/实时流 | ✅ | ✅ | ❌ |
| 发普通消息 | ✅ | ❌（接管后 ✅） | ❌ |
| 插话 | ✅ | ❌（接管后 ✅） | ❌ |
| 停止 | ✅ | ✅（现状：只读也能停） | ❌ |

- 插话 = 发送权：webui 用 `sessionLogin` 校验（与 `doChat`/`doChatStream` 同规则）。
- 待批审批会话禁止插话（与普通发送一致，`hasPendingApproval`）。
- 接管（`claimSession force`）后 owner 转移，新 owner 可插话；旧 owner 收 `kicked` 禁输入。

## 总体架构

```
webui /api/steer
  → TLWebChatModule.doSteerChat   （登录/CSRF/归属/审批校验；成功后 hub 广播 userSteer 帧）
  → TLAgentService.doSteerChat    （薄转发，targetAgent 与 chat 一致）
  → TLAiAgent.steerChat           （会话级 pendingSteering 队列；runCount>0 才接受）
  → ChatTurn 安全点 drain          （TurnSteering 依赖 → 追加 user 消息 → checkpoint → 继续）
```

队列真相在 Agent（内存，单进程）；hub 只负责 UI 广播，不参与投递决策。

## 服务端设计

### 1. TLAiAgent：队列与动作

- 新增包级消息类 `SteerMessage`（`steerId`、`text`、`userId`、`loginId`、`ts`）。
- 新增字段：
  ```java
  private final Map<String, List<SteerMessage>> pendingSteering = new ConcurrentHashMap<>();
  ```
- `steerChat(fromWho, msg)`：
  - 取 `sessionId`（`AI_P_SESSIONID`，含 systemParam 兜底）、`steerText`；trim 后非空，上限 8000 字符；
  - 持 `sessionLock(sessionId)`：`getSessionRunCount(sessionId) == 0`
    → `{success:true, accepted:false, errorCode:"not_running"}`（不排队）；
  - 入队，`steerId = "steer_" + 毫秒 + "_" + 序号`；队列上限 20 条，超限丢最旧并 WARN（与 `pendingTaskInjections` 同思路）；
  - 返回 `{success:true, accepted:true, steerId}`。
- `drainSteering(sessionId)`（包级，供 `TurnRoles`）：持锁取出并清空列表。
- action 分发新增 `case "steerChat"`（与 `injectTaskResult` 同层，`TLAiAgent.java:1026` 附近）。
- 清理：`purgeSessionRuntime`（用户彻底删除/会话运行态清理）移除队列；**正常轮末不清理**（留给下一轮）。
- 队列只存内存：进程崩溃时未取走的插话丢失（已注入的随 checkpoint 落盘）。

### 2. ChatTurn：安全点注入

- 新增依赖接口（`aiagent` 包）：
  ```java
  interface TurnSteering { List<SteerMessage> drainSteering(String sessionId); }
  ```
  `TurnDeps` 增加字段；`TurnRoles`（`TLAiAgent.java:1777`）实现并委托给 Agent。
- 循环顶部（`ChatTurn.java:144` 之后、`deps.committer.checkpoint(record())` 之前）：
  ```java
  drainSteeringIntoHistory();
  deps.committer.checkpoint(record());
  ```
  每条插话以 `Role.user` 追加，`putLog` INFO。
- 无 tool_calls 分支（`ChatTurn.java:203`）收尾前：
  - 先 `drainSteeringIntoHistory()`；有待处理插话 → 不收尾：
    - 若 `finalAnswerStreamed`（首轮流式正文已进 UI），调 `seed.sink.onNarration(rawResponse, true, iteration)` 把旧气泡封印为过程气泡，避免终答拼在半截答案后面；
    - `continue` 进入下一迭代。
  - 插话拦截优先于 `todoReminder`/`fileReminder` 两套门禁。
- `directOutput` 直出分支（`execFinal`，`ChatTurn.java:449` 附近）：
  - 先 `appendToolResults(...)` 把直出结果回注 history，再 drain；有插话 → `checkpoint` + `continue`（与 todo 门禁同款）。
- 其他终态（`Rejected`/`PendingApproval`/`Clarified`/`Timeout`/`Truncated`）不 drain，队列留到下一轮。
- 插话消息包装（固定文案，`Role.user`）：
  ```
  【用户插话·当前任务执行中】
  <text>

  （这是用户在本轮执行过程中的补充/修改，不是新任务。不要重做已完成步骤；
  按新要求调整后续计划；如涉及任务清单，先调用 todo(operation=write)
  更新对应项（其余项状态保持不变），再继续执行。）
  ```
- 插话不修改 `msgStartIdx`、`maxIterations`、`todoGateRetries`；`unfinishedTodoReminder` 仍读最新 todo 回执。
- 持久化：插话在 `history` 中，轮末 `saveContextHistory` / `chatFinished.roundMessages` 自然包含，刷新可见。轮末未消费的在下一次迭代（下一轮 iteration 1）注入，顺序落在新提问之后（罕见，包装文案已区分）。

### 3. TLAgentService

- `ACTION_REGISTRY` 加 `"steerChat"`（`TLAgentService.java:48` 附近）。
- dispatch 加 `case "steerChat": return doSteerChat(fromWho, msg);`
- `doSteerChat`：`targetAgent(msg)` → `putSafe(agent, createMsg().setAction(AGENT_STEERCHAT)`
  `.setParam(AI_P_SESSIONID, …).setParam("steerText", …).setParam("userId", …).setParam("loginId", …))`，返回 agent 结果。
- `TLAiAgentParamString` 加 `String AGENT_STEERCHAT = "steerChat";`。

## WebUI 设计

### 1. 路由与权限

- `conf/demo/aiagent/urlMap_config.xml` 在 `/chatStream` 旁加：
  ```xml
  <url value="/steer">
      <msg action="steerChat" destination="webui" clientType="jsonClient"/>
  </url>
  ```
  同步运行期副本（`mvn process-resources -pl demo/tlobject`）。
- `TLWebChatModule`：
  - `REQUIRES_ACTIVE_USER` 加 `"steerChat"`；`CSRF_PROTECTED_ACTIONS` 加 `"steerChat"`。
  - `checkMsgAction` 加 `case "steerChat": return doSteerChat(msg);`。
  - `doSteerChat`：
    1. `currentUserId()`，未登录 401；
    2. 取 `message`/`sessionId`/`loginId`；空文本 → `{success:false, errorCode:"empty_message"}`；超长 → `"too_long"`；
    3. `ensureSessionOwner(sessionId, userId)`；
    4. `hasPendingApproval(userId, sessionId)` → `{success:false, errorCode:"pending_approval", error: PENDING_APPROVAL_BLOCK_MSG}`；
    5. `sessionLogin` owner 校验：被另一 login 占用 → `{success:false, errorCode:"occupied", error:"会话正被另一登录使用…"}`；空闲不登记（避免 `not_running` 时白占会话）；
    6. `putMsg(serviceModule, action="steerChat", …)`；`accepted=false` → 透传 `errorCode:"not_running"`；
    7. 接受后：`loginId` 非空则 `sessionLogin.put(sessionId, loginId)`；`hub = streamHubs.get(streamKey(userId, sessionId))` 存在且未关闭 → `hub.publish({userSteer:true, steerId, message})`（进 replay 缓冲，晚 attach 也能看到）；
    8. 返回 `{success:true, accepted:true, steerId}`。
- `handleCommand` 的 `continue` 富化（`TLWebChatModule.java:563-568`）：
  - 前端 `continue` 请求补 `loginId`；
  - `enrichContinueData` 增加 `canSend`：`owner = sessionLogin.get(sid); canSend = owner == null || owner.equals(loginId)`（owner 转移后以 `sessionLogin` 为准，不读 `hub.loginId`）。
- 只读观看者 `canSend=false`：前端 busy 时显示只读态，不显示可用的「插话」；接管成功（`claimSession force`）后置 true。

### 2. 前端（chat/mobile 共用 `app.js`）

- `sendMessage()`：
  ```js
  if (!msg) return;
  if (view.kicked) { toast(...); return; }
  if (view.busy) return steerMessage(msg);
  ```
- `steerMessage(msg)`：
  - POST `/api/steer` `{message, sessionId, loginId}`（带 `X-CSRF-Token`）；
  - 401 → `showLogin()`；`occupied` → 现有接管提示；`pending_approval` → 提示先处理审批；`not_running` → toast「本轮已结束，请重新发送」，保留输入，不自动重发（避免与 done 帧竞态造成重复提交）；
  - `accepted`：清空输入框；本地渲染用户气泡（`data-steer-id=steerId`），meta 行「已插话 · 当前步骤完成后生效」；不写 `TURN_FILES`/`TURN_INPUT_FILES`。
- `setBusy(b, sid)`：
  - busy 时 `#sendBtn` 保持可见、文案「插话」；`#stopBtn` 保持可见；
  - 非 busy 恢复「发送」并隐藏停止；
  - `kicked` 或 `canSend=false` 时发送按钮禁用，title「只读（接管后可插话）」。
- `applyStreamEvt`（`app.js:1222`）加：
  ```js
  if (evt.userSteer) { appendSteerBubble(holder.sid, evt.message, evt.steerId); keepAnswerLast(holder); }
  ```
  - 按 `steerId` 去重（发送方已本地渲染）；attach 端据此显示插话气泡；
  - `keepAnswerLast` 把进行中的助手气泡挪到插话气泡之后，保持时间顺序。
- 非流式 busy（`plainChat`）没有 hub：靠 `/api/steer` 响应本地渲染，同样去重。
- mobile：共用 `app.js`，无 HTML 改动；按钮文案运行时切换。

## 契约汇总

**POST `/api/steer`**

请求：`{message, sessionId, loginId}`

成功：`{success:true, accepted:true, steerId}`

失败：`{success:false, errorCode:"not_running"|"occupied"|"pending_approval"|"empty_message"|"too_long", error}`

**流帧**：`{"userSteer":true,"steerId":"...","message":"..."}`（经 `TLWebStreamHub.publish` 广播并进 replay 缓冲）

**continue 响应**：`data` 新增 `canSend`（boolean；无运行轮时不出现）

## 边界与已知限制

- 安全点生效：长工具/子 agent 调用期间插话等待其返回，不打断。
- 轮末未消费：留队列，下一轮 iteration 1 注入（顺序可能在新提问之后）；进程崩溃丢失未取走项。
- 达到 `maxToolCallIterations` 截断时队列留到下一轮。
- 插话文本 only；busy 时附件仍可上传但不会随插话发送（v1 不处理）。
- 同一会话并发流仍由 hub 拒绝；插话不改变 `sessionLogin` 接管语义。
- 控制台不接入。
- 队列上限 20 条/会话，超限丢最旧（WARN）。

## 配置

- 无新增用户配置项；常量：队列上限 20、单条文本上限 8000 字符。
- 路由配置：`conf/demo/aiagent/urlMap_config.xml` + 运行期副本。

## 测试

1. `ChatTurnSteeringSelfTest`（runnable main，无 JUnit）：
   - 循环顶部注入顺序、包装文案；
   - 无 tool_calls 终答前拦截（含流式封印）、directOutput 前拦截；
   - 其他终态不消费；队列为空不改变行为；
   - checkpoint 后 history 包含插话。
2. `TLAiAgentSteerChatSelfTest`：
   - runCount=0 → `not_running`；running → `accepted` + steerId；
   - 队列上限丢最旧；drain 清空；purge 清理。
3. `TLWebChatModuleSteerContractSelfTest`：
   - 未登录/空文本/非 owner/pending 审批拒绝；
   - accepted 后 hub 收到 `userSteer` 帧（primary + attach）；
   - `canSend` 计算（owner/非 owner/接管后）。
4. `smoke/webui_steer_check.py`（静态 + Playwright）：
   - busy 时按钮文案「插话」、停止并存；回车发插话；
   - accepted 后气泡带标记、输入清空；`not_running` 提示保留输入；
   - attach 端收到 `userSteer` 渲染气泡；只读端无可用插话按钮。
5. 回归：`TLWebStreamHubSelfTest`、`TLStreamAttachContractSelfTest`、webui smoke（复制/会话列表/上传/主题/移动/密码/旁白/下载框）全绿。

## 实施分批

1. Agent 核心：`SteerMessage` + 队列 + `steerChat` action + ChatTurn drain/包装 + 自测。
2. Service/WebUI：转发、`/steer` 路由、权限、hub 帧、`continue canSend` + 契约自测。
3. 前端：发送路径、按钮文案、气泡、attach 帧、smoke。
4. 配置同步 + 全量回归。

## 验收标准

- 10 项清单执行到第 5 项时发送「第 8 项改为…」：不停止本轮，当前步骤结束后模型收到插话，先更新 todo 再继续；第 8 项按新要求执行，1~4 项不重做。
- 插话在发送方与同账号另一浏览器只读观看端都显示为用户气泡；刷新/重登后历史包含该消息。
- 只读观看者不显示可用的「插话」；接管后可以插话。
- 待批审批时插话被拒并提示先处理审批。
- 现有测试全绿。
