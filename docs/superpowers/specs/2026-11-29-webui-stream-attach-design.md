# WebUI 流式接管（StreamHub + streamAttach）设计

日期：2026-11-29
状态：已确认（待实现）

## 背景与问题

A 电脑登录 WebUI 并运行多任务会话；B 在另一浏览器（同账号）登录，点「接管」或直接打开该会话后，能看到任务清单在跑（todo/工具进度/工作流节点事件），但**看不到模型正文与工具输出的实时流**。

根因（2026-11-28 已定位，代码级）：

- 任务清单/工具进度/工作流节点/会话标题走 `/api/events`，按 **userId** 聚合广播，所以 B 能看到"清单在执行"。
- 模型正文/工具输出走 `TLWebChatModule.onStreamChunk`（`TLWebChatModule.java:2020`），只写 `streamWriters.get("userId:sessionId")` **单条通道**；该通道由 A 的 `/api/chatStream` 请求线程在 `doChatStream`（`:1616`）注册并 `awaitClosed()` 持有；`onRegisterSseChannel`（`:1840`）拒绝同 key 第二条流通道。
- `claimSession`（`:447`）只转移 `sessionLogin`（发消息权限）并踢掉 A，**不碰运行中的流，也没有接入接口**。
- B 的 `continue` 只能拿到落盘 checkpoint 历史（迭代边界才写盘），是静态快照；本轮后续输出继续只进 A 的通道。

## 目标 / 非目标

**目标**

1. 同账号在任何 PC/浏览器登录后，打开正在执行的会话即可看到：本轮已输出内容（重放）+ 后续实时流，**不需要接管**。
2. 接管只影响发送权（现状语义），不中断流；被踢的 A 仍可只读观看，刷新后可重新接入。
3. 刷新/切回会话可自动恢复实时流。
4. 内存有界：hub 只存在于「正在跑的那一轮」，结束即释放；历史仍由 sessionManager 唯一提供。

**非目标**

- 不收紧「审批决定」权限（用户明确本期不做；在线审批接口不校验登录占用，保持现状）。
- 不做 attach 自动重连/断线续传（刷新即重新 attach）。
- 不做跨账号观看（hub key 含 userId，天然隔离）。
- 不把 hub 做成历史缓存；不缓存已完成会话的流。
- 不改后台任务 `task_*` 执行会话的内部流（发起会话仍只有进度/结果事件，现状不变）。
- 不改审批事件通道（`/api/events` 按 userId 推送，同账号多浏览器本来就能看到审批提示）。

## 权限模型

| 能力 | 不接管 | 接管后 |
|---|---|---|
| 看历史 + 看实时流 | ✅ 本期新增 | ✅ |
| 看审批提示 | ✅ 现状 | ✅ |
| 在线审批决定 | ✅ 现状（不拦） | ✅ |
| 断点批准后自动续跑 / 断点恢复 | ❌（resume 走 chatStream，被 sessionLogin 占用校验拦） | ✅ |

- attach 要求登录用户是会话所属 userId（鉴权来自 HttpSession；hub 查找 key = `userId:sessionId`，跨用户无入口）。
- 发送权仍由 `sessionLogin`（claimSession）控制，本期不动。
- 被踢登录的 `kicked` 事件语义不变（禁输入），但不影响其只读流。

## 总体架构

把 `TLWebChatModule.streamWriters`（单通道）重构为 `streamHubs: Map<"userId:sessionId", TLWebStreamHub>`：

- `TLWebStreamHub` 独立类（同包 `cn.tianlong.tlobject.aiagent.webui`，便于单元自测，不依赖框架路由）。
- hub 持有：primary 通道、attaches 列表、有界全帧缓冲、当前气泡正文快照、本轮 userMessage/attachments、resume 标记。
- 状态只有一份：`onStreamChunk` 统一走 `hub.publish(evt)`，由 hub 负责分发与缓冲；不再保留并行的 `streamWriters`。

备选（已否决）：保留 `streamWriters` 另加 hub 表（两套状态易漂移）；msgBus 每会话主题广播（无天然缓冲，改动面大）。

## 服务端设计

### 1. TLWebStreamHub

字段：

- `key/userId/sessionId/loginId`
- `resume`（本轮是否断点恢复）与 `userMessage` + `attachments`（归一化后的 Map/List，用于 replay 首帧渲染提问气泡）
- `primary: TLWebChannel`（可能死掉，不拖累轮次）
- `attaches: CopyOnWriteArrayList<TLWebChannel>`（上限 `streamAttachMaxClients`，默认 5）
- 缓冲：`ArrayDeque<String> frames`（已序列化 JSON 帧）+ `bufferedBytes`；`maxBytes` = `streamReplayMaxBytes`（默认 1MB）
- `truncated`：缓冲超限后置 true、清空缓冲、停止再缓冲
- `currentBody: StringBuilder`：当前气泡正文快照（chunk 追加 / replace 覆盖 / narration 封印后新气泡从空开始）
- `closed` 标记 + 移除回调（`Runnable onClosed`，由模块从 map 摘除）

行为：

- `publish(Map<String,Object> evt)`（synchronized on hub lock）：
  1. 先更新快照（chunk/replace/narration/done 语义与前端一致）；
  2. `done/error` 帧：广播给 primary+全部 attaches，关闭全部通道，`closed=true`，触发 `onClosed`（模块摘除 hub + 清 sessionOwner）；
  3. 非结束帧：未 `truncated` 时序列化一次并追加缓冲（超限 → `truncated=true`、`frames.clear()`）；写 primary（写失败/已关闭只摘引用）；写 attaches（失败/已关闭即删）。
- `attach(TLWebChannel ch)`（同一把锁，保证重放与实时无缝隙/无重复）：
  - 计算 mode：`resume || truncated` → `live`，否则 `replay`；
  - 写首帧 `{attach:true, mode, sessionId, userMessage, attachments}`（`userMessage` 仅 replay 模式携带；live 模式前端已渲染完整历史）；
  - replay：把缓冲帧按序重放（缓冲在锁内，与发布互斥）；
  - 加入 attaches；返回是否成功（超上限返回 false，调用方关闭通道并回错误）。
- `closeAll(String reason)`：写结束帧 `{done:true, stopped:true, reason}`（能写则写）→ 关闭全部并摘除。
- 缓冲溢出后不再缓冲：live 模式只依赖 `currentBody` 快照 + 之后的实时帧。

内存口径：每活动轮 ≤ `streamReplayMaxBytes`（默认 1MB）缓冲 + 一份当前气泡文本（agent 侧本已持有同类数据）；hub 数 = 此刻流式中的轮数，结束即释放；空闲/历史会话零占用。

### 2. 会话流入口改造

- `doChatStream`（`:1616`）：
  - 以 `putIfAbsent` 创建 hub（同 key 已有未关闭 hub → 拒绝"该会话已有进行中的对话，请先停止"）；
  - 注册 primary 通道后挂到 hub；提交 agent 失败/异常 → 关闭并摘除 hub；
  - 请求线程仍 `awaitClosed()`（done 帧关闭通道后释放）。
- `beginChatStream`（`:610`，当前无调用方，一并迁移到 hub 路径）。
- `onStreamChunk`（`:2020`）：构建 evt 的逻辑保留，末尾改为 `hub = streamHubs.get(key); hub.publish(evt)`；无 hub（旧路径/其他发送方）直接丢弃（现状同样丢弃）。
- `onRegisterSseChannel`（`:1840`）：`sseType="stream"` 改为挂 hub primary（同 key 已开 primary 拒绝）；新增 `sseType="attach"`：不注册 map，仅把 channel 返回给调用方。
- `stopChat`（`:648`）：发 stop 给 agent + `hub.closeAll("stopped")` 并从 map 摘除。
- `destroy`（`:1874`）：关闭所有 hub（primary+attaches）。
- `sessionOwner` 语义保持：流开始写入、hub 结束/停止时移除（审批路由在运行期仍需要）。

### 3. streamAttach 接口

- 路由：urlMap 新增
  ```xml
  <url value="/streamAttach">
      <msg action="streamAttach" destination="webui" clientType="sseClient" clientVars="*"/>
  </url>
  ```
- `TLWebChatModule` 新增 action `streamAttach`（加入 `REQUIRES_ACTIVE_USER`；只读，**不进** `CSRF_PROTECTED_ACTIONS`）。
- 流程：
  1. `userId = currentUserId()`，缺 → 401（notLogin）；
  2. `hub = streamHubs.get(userId + ":" + sessionId)`；无 hub → 返回 JSON
     `{success:false, errorCode:"no_running_round", error:"本轮已结束或未在运行"}`（前端回退完整历史）；
  3. `openSseChannel(getName(), key + "#attach" + seq, "attach")` → 得到 channel；失败 → JSON 错误；
  4. `hub.attach(channel)`；超上限 → 关闭通道并返回 `{success:false, errorCode:"attach_limit"}`；
  5. 请求线程 `awaitClosed()`；退出时从 attaches 摘除。
- 首帧协议（SSE data）：
  ```json
  {"attach":true,"mode":"replay|live","sessionId":"...","userMessage":"...","attachments":[...]}
  ```
  之后复用现有流式帧（chunk/replace/toolEvent/narration/reasoning/done/error）。

### 4. continue 契约扩展

- `TLBaseSessionManager.doContinueSession`（`:649`）：把 `assembleSession` 已产出的 `state` 与 `stateRoundMessages` 透传到结果（当前实现只回 sessionId/count/history，两字段被丢弃）。
- `TLAgentService.doContinueSession`（`:1121`）：data 增加：
  - `state`：checkpoint / pending_approval / completed；
  - `openRoundCount`：`state ∈ {checkpoint, pending_approval}` 时 = `stateRoundMessages.size()`（本轮半成品消息条数），否则 0。
- `TLWebChatModule.handleCommand` 对 `action=continue` 的返回补：
  - `running`：该 userId:sessionId 存在未关闭 hub；
  - `attachMode`：hub.resume 或 hub.truncated → `live`，否则 `replay`。
- **新一轮启动推送**：`doChatStream`/`beginChatStream` 提交成功后按 `userId` 广播
  `{type:"streamStarted", sessionId, loginId, attachMode}`；已停留在该会话、本地不忙且未接入的页面
  收到后自动 `attachStream`（发起方本地 `busy=true` 忽略）。覆盖「B 先打开会话、A 后开始新一轮」；
  事件通道未建立/断线的页面靠刷新（重新 continue）接入。
- 前端用 `running + attachMode + openRoundCount` 决定渲染策略。

## 前端设计（app.js，chat/mobile 共用）

1. **抽出共用帧处理**：把 `streamChat`（app.js:1408）reader 内的 replace/chunk/toolEvent/narration/reasoning/done 分支提取为 `applyStreamEvt(holder, evt, streamState)`；chatStream 与 attach 共用（`reasoningBuf` 等放 streamState）。
2. **历史渲染函数化**：把 `continueSession`（:2823）内联渲染提取为 `renderHistory(box, history, {skipOpen})`；`running && attachMode==='replay' && openRoundCount>0` 时跳过尾部 `openRoundCount` 条（这些内容由 replay 重建；提问气泡由 attach 首帧 `userMessage/attachments` 渲染）；`live` 全量渲染。
3. **attachStream(sid)**：
   - fetch POST `/api/streamAttach`，JSON body `{sessionId}`（带 `X-CSRF-Token`），读 `text/event-stream`；
   - 首帧 `attach`：replay → 渲染 user 气泡（含附件缩略图）+ `startAssistantMsg()`；live → 直接 `startAssistantMsg()`（快照随后的 `replace` 帧应用）；
   - 后续帧交 `applyStreamEvt`；done → `finishAssistantMsg`（下载框/操作条既有逻辑生效）、`setBusy(false, sid)`；
   - `setBusy(true, sid)`；`view.attach = AbortController`，切会话继续后台收流（与 chatStream 一致）；停止按钮 abort + stopChat；
   - 已 attach 中不重复接入。
4. **失败回退**：`no_running_round` / 网络错误 → 用 continue 拿到的 history **全量**重渲染（去掉 skipOpen）+ toast；不递归重试 attach。
5. **触发时机**：登录自动接续、会话切换补载、「接管」菜单、页面刷新都走 `continueSession` → 自动 attach；已打开页面由 `/api/events` 的 `streamStarted` 事件触发自动 attach（非当前会话只打 `view.dirty` 标记）；切回会话时若盒子为空或 `dirty`，走 silent `continue` 刷新历史并按 `running` 接入。不新增按钮。mobile 复用同一 app.js，零改动。
6. **输入/忙碌态**：attach 期间本地 busy（禁发送）；发送权仍由服务端 sessionLogin 决定。接管操作不影响已建立的 attach。

## 帧协议汇总

- attach 首帧：`{attach:true, mode, sessionId, userMessage?, attachments?}`
- 重放/实时帧：与现有 `/api/chatStream` 帧一致（`chunk/replace/toolEvent/narration/reasoning/done/error`）
- 停止：`{done:true, stopped:true, reason}`
- 失败（非 SSE 的 JSON）：`{success:false, errorCode:"no_running_round|attach_limit|...", error}`

## 边界与已知限制

- 主通道死亡（A 关页/断网）：hub 与轮次继续，B 可接入；A 刷新后重新 attach。
- 缓冲溢出（单轮 > `streamReplayMaxBytes`）或 resume 轮：晚接入者拿「当前气泡快照 + 之后实时」，接入前本轮的过程气泡（旁白/工具卡片）不重放，下载框可能缺接入前产生的文件（仅这两类情形）。
- 极小竞态：`continue` 判为 replay 后、attach 建立前的瞬间缓冲恰好溢出，attach 会以 live 模式接入；前端已按 replay 跳过了历史尾部半轮 → 该段过程气泡缺失，刷新（重新 continue）即恢复完整历史。
- live 模式下历史尾部半轮与快照的下载框可能分属两个气泡（已知，接受）。
- 待批断点（pending_approval）无 hub，走现有断点流程；进程重启后 attach 返回 `no_running_round`，前端回退完整历史。
- 后台任务 `task_*` 的内部流不进发起会话 hub（只有进度/结果事件，现状不变）。
- 慢 attach 客户端在重放期间持锁写 1MB 上限的缓冲，可能短暂拖慢 agent 线程（有界，接受；后续如需可改为 per-attach 队列）。

## 配置

- `aiagent/urlMap_config.xml`：新增 `/streamAttach` 条目（仅 `conf/demo/aiagent` 一处启用 webui）。
- `webui` 模块参数：
  - `streamReplayMaxBytes`：单轮重放缓冲上限，默认 `1048576`（1MB），0=不缓冲（等价 live 快照模式）；
  - `streamAttachMaxClients`：单轮 attach 上限，默认 `5`，<=0 按 1 处理。

## 测试

- `TLWebStreamHubSelfTest`（纯类，fake channel）：
  - publish 分发 primary+attaches；primary 死亡 hub 存活；
  - 晚接入 replay 完整重放；缓冲溢出 → truncated → live 模式首帧；
  - resume 轮 → live；attach 上限；done/stop 关闭全部并触发摘除回调；快照累加（chunk/replace/narration 封印）。
- `TLWebChatModule` 自测补充：continue 契约（state/openRoundCount/running/attachMode）；跨用户 attach 找不到 hub。
- `smoke/webui_attach_check.py`（stub /api 端点）：
  - replay：跳过尾部 openRoundCount、首帧 user 气泡、帧渲染、done 收尾；
  - live：全量历史 + 快照 + 实时；
  - `no_running_round` 回退全量渲染；下载框收集；mobile 页面同测。
- 回归：现有 smoke 全量 + `mvn process-resources -pl demo/tlobject`。
- 双推（dev ↔ publish）按项目惯例。

## 实施分批

1. **批次 1（服务端）**：`TLWebStreamHub` + 入口改造（doChatStream/beginChatStream/onStreamChunk/onRegisterSseChannel/stopChat/destroy）+ `streamAttach` 接口 + continue 契约 + urlMap/参数 + 自测。
2. **批次 2（前端）**：帧处理/历史渲染重构 + 自动 attach + 失败回退 + smoke + CLAUDE.md 条目。

## 验收标准

1. A 跑任务；B（同账号，另一浏览器）打开该会话 → 不接管即可看到本轮已输出内容 + 后续实时流。
2. B 刷新/切走再回来 → 自动重接，内容连续（重放）。
3. B 接管 → A 收到 kicked 禁输入但流不断；A 刷新可只读重接。
4. 空闲/历史会话无 hub；一轮结束（done/stop）后 map 无残留、SSE 全部关闭。
5. 单轮输出超过 1MB → 内存不增长，晚接入转 live 模式，A 端不受影响。
6. 跨账号 attach 不可达（无 hub / 鉴权拒绝）。
7. 现有 smoke 与 chatStream 单通道回归全部通过。
