# Agent 组级 Checkpoint 设计方案

> 版本：v1.1
> 日期：2026-12-12
> 目标模块：`aiagent/common/src/main/java/cn/tianlong/tlobject/aiagent/`（`TLAgentGroup` + 新增 `group/` 子包）
> 前置阅读：`WORKFLOW_CHECKPOINT_DESIGN.md`（工作流图级 checkpoint，本方案对齐其语义）
>
> **实现状态：已实现（2026-12-12）。** 自测与真机验证见 §9；v1.1 按用户要求把
> `checkpointEnabled` 默认值由 false 改为 **true**（显式 false 可关闭；数据库表不可用时
> WARN 降级为不启用，不阻断业务）。

---

## 1. 目标与非目标

### 1.1 目标

| 编号 | 目标 | 验收标准 |
|---|---|---|
| G1 | **崩溃可恢复** | 进程在组成员执行中崩溃，重启后父会话断点恢复可找回该组 run，从最后一份成员边界快照续跑，已完成成员不重跑 |
| G2 | **stop 后可继续** | 用户停止后下一轮说「继续」，模型带 `resumeStoppedRound=<roundId>` 重新调用组，从同一 run 续跑 |
| G3 | **不重复烧 Token** | 已 `DONE` 的成员在 resume 时不再调用 LLM |
| G4 | **向后兼容** | 显式 `checkpointEnabled=false` 时组行为与现状完全一致（零回归）；默认值为 true（v1.1），表不可用时自动降级 |
| G5 | **数据生命周期** | 归属校验 fail-closed、TTL 过期、启动清扫、彻底删用户清理 |

### 1.2 非目标（本期不做）

- **不做组运行管理面板**：控制台/WebUI 的 list/resume/abort/trace 放到后续版本。
- **不做 Fork / Time Travel**。
- **不做组节点内部续跑**：组作为工作流节点时，只享受工作流节点级 checkpoint（节点完成则跳过；节点中断则整个组重跑）。组级 checkpoint 只覆盖经工具执行器调用（有 toolId）的路径。
- **不做 exactly-once**：中断时在跑的成员重跑，副作用可能重复（at-least-once，输出显式标注 UNCERTAIN）。
- **不做分布式**：单实例部署前提，与工作流 checkpoint / 用户数据清除一致。

---

## 2. 现状与运行期状态清单

`TLAgentGroup` 是同步编排器，无持久化。一次 `chat()` 的运行期状态全部在内存：

- 原始任务 `task`、`baseSession`、`rootSessionId`、`roundId`、`userId`；
- 成员名单 `memberNames`（启动时快照；运行期 register/unregister 会变，但一次运行内固定）；
- 各成员结果 `results`（成员名→响应文本）与失败集合 `failedMembers`；
- sequential 的当前输入链（前一步输出→下一步输入）；
- parallel 的在线任务（`putMsgGroupByThread` 的 ThreadTask）与 `waitTime`；
- supervisor 的审核轮次、最近一次 retry 指令（成员→反馈）、是否已终态；
- vote 的候选集合与胜出者；
- 进度发布器与运行计时。

这些状态在进程崩溃/用户 stop 后全部丢失。成员自己的会话历史可能保留（同一个 `group_member:baseSession` 派生 sid），但那只是成员上下文，不是组级续跑。

**工作流已有的对照物**：`ai_workflow_runs` + `ai_workflow_checkpoints`、原子转移全量快照、`workflowResume/workflowOutcome`、`TLWorkflowResumeInjector` 崩溃注入、`resumeStoppedRound` stop-继续。本方案按同一套语义为组实现。

---

## 3. 核心设计决策

### 决策 1：独立 DB 表，镜像工作流 checkpointer

新建 `ai_group_runs`（运行主表）+ `ai_group_checkpoints`（全量快照序列），使用标准表模块（`TLDatabase` + `[table]` 占位），SQLite/MySQL 双声明。不改造/复用工作流表（字段与语义不同，混用会污染查询与迁移）。

无 DB / 表不可用时**软失败**：WARN 后本次 run 降级为不记录（`degraded=true`），组照常执行；resume 明确报“checkpoint 不可用”。

### 决策 2：原子边界全量快照（不做事件重放）

与工作流 v1.1 同一理由：增量事件存在“成员终态已落、下一步输入/反馈未落”的崩溃悬挂窗口。组状态规模很小（成员数 × 输出文本 + 一个 review 轮次），每次全量写可接受。恢复只读最新一份快照。

### 决策 3：只对工具调用路径记录，启用开关默认关闭

组经 `SKILL_EXECUTE` 调用时，`TLToolExecutor` 会注入 `toolId`/`toolName`/`callerAgent`。只有这类 run 能参与父会话的 `assistant(tool_calls)+tool` 配对注入，也才支持 `resumeStoppedRound`。直接 `AGENT_CHAT`（含工作流节点）第一期不记录，避免产生无法配对注入的 run。

### 决策 4：并行批次改为逐成员完成 + 逐成员快照

现有 `runParallel` 用 `putMsgGroupByThread` 等整批返回后才标成员终态；崩溃会丢掉已完成的成员结果。改为逐成员异步派发 + 轮询 `ThreadTask.isOver()`，每完成一个成员就更新状态、发进度、写快照。

**必须保留的原语义**：

- `waitTime` 到期未完成的成员记 `[错误] timeout`（正常终态，不触发续跑）；
- 成员不存在（`IGNOREMODULEISNULL`）的错误文本与判定；
- 结果按成员名单顺序合并；`markMemberDone/Failed` 的进度事件；
- 同步路径（`putMsg` 直接返回真实结果，无 ThreadTask）照常处理。

### 决策 5：stop 检测与取消语义修正

成员的 Aborted 结果带 `cancelled=true`（`TLAiAgent` 的 Aborted 路径返回 `RESULT=true + cancelled=true + "⏹ 已中断"`）。现有组会把它当成功，sequential 继续把“已中断”作为输入传给下一个成员。本方案修正为：

- 成员结果为 `cancelled=true` → 标 `CANCELLED`（不确定态，恢复时重跑），触发组 run `INTERRUPTED`，不再继续派发；
- 并行轮询中检测到取消 → 取消剩余在线任务，标 CANCELLED，run `INTERRUPTED`；
- `TLAgentGroup.stopChat` 给当前 `RunContext` 置 `stopRequested`（按 baseSession 找活跃 run），orchestration 在成员边界检查它和线程中断；
- 该修正在 checkpoint 关闭时也生效（现有停止语义本身有缺陷），但需要回归测试固定。

**停止窗口补充（2026-12-12 真机）**：

- **监理/评审取消**：`supervise` 收到 `RESULT=true + cancelled=true` 的监理结果时不能当终审输出（此前会把 `⏹ 已中断` 存成 `supervisorTerminalOutput`，下次「继续」直接 COMPLETED）；`judgeBest` 同样识别。
- **旧快照兜底**：恢复时若 `supervisorTerminalOutput` 恰为 `⏹ 已中断`，清空并重跑监理。
- **stop 早于组启动**：`stopChat` 先写 `pendingStops`（5s 窗口），`chat` 建立 RunContext 后消费。
- **stop 早于工具派发**：组启动时向父 Agent 查 `getSessionRunState` 的 **`cancelled` 值**（不是 `hasCancelFlag` 的 containsKey——doChat 每轮把值复位为 false 但保留 map 条目），命中则创建 run 后立即 `INTERRUPTED`，保证「继续」能找到同一 run。
- **父级自动续跑（2026-12-12 真机）**：用户下一轮明确说「继续/接着/断点/上一轮/刚才/未完成」（`isContinueIntent`，排除重新/重做/新任务/换成）时，`TLAiAgent.appendStoppedResumeContext` **不再依赖模型传 `resumeStoppedRound`**，而是自动找回该停止轮（`roundId`）的组/工作流 run：先 `removeToolExchange` 删掉停止时的旧 tool 交换（其结果是「已中断」，不删会被 plan 当"结果已记录"跳过），再 `groupResume`/`workflowResume`，把 assistant(tool_calls)+tool 注入本轮发送视图并附「已自动从断点继续」note；不新建 run。含糊表述或新任务仍走原模型判断的停止块。

### 决策 6：父级接入走组专用路径

镜像 `TLWorkflowRunSupport` + `TLWorkflowResumeInjector`，新增 `TLGroupRunSupport` + `TLGroupResumeInjector`，在 `TLAiAgent.prepareHistory` 的 checkpoint 分支与工作流注入并列调用。不改动现有已稳定的工作流恢复路径。

---

## 4. 数据模型

### 4.1 `ai_group_runs`

| 列 | 类型（SQLite / MySQL） | 说明 |
|---|---|---|
| `thread_id` | TEXT PK / varchar(128) PK | 运行 id：`grp_<groupName>_<userId>_<millis>` |
| `group_name` | TEXT / varchar(128) | 组实例名（解析用；父级按 name/familyName 匹配） |
| `owner_user_id` | TEXT / varchar(64) | 归属用户，所有 resume 校验 |
| `session_id` | TEXT / varchar(128) | 父会话 id（组成员 sid 的 baseSession） |
| `root_session_id` | TEXT / varchar(128) | 根会话（级联停止） |
| `round_id` | TEXT / varchar(64) | 父 agent 的轮次 id（崩溃/继续的查找键） |
| `tool_id` | TEXT / varchar(128) | 原始 tool_call id（注入配对，精确匹配） |
| `tool_name` | TEXT / varchar(128) | LLM 看到的函数名 |
| `caller_agent` | TEXT / varchar(128) | 发起调用的 agent 名（caller 校验） |
| `mode` | TEXT / varchar(32) | sequential / parallel / vote |
| `member_names` | TEXT / Text | 启动时成员名单快照（分号分隔） |
| `input_json` | TEXT / mediumtext | 原始 tool 参数（含 task），Gson |
| `status` | TEXT / varchar(24) | RUNNING / COMPLETED / FAILED / INTERRUPTED / EXPIRED |
| `last_seq` | INTEGER / int | 最新快照 seq |
| `degraded` | INTEGER / int | 快照写入失败标记 |
| `final_output` | TEXT / mediumtext | 终答（COMPLETED 崩溃窗口 outcome 用） |
| `created_at` / `updated_at` | INTEGER / bigint | 毫秒 |

索引（MySQL）：`(owner_user_id, round_id)`、`(status, updated_at)`、`(owner_user_id, updated_at)`。

### 4.2 `ai_group_checkpoints`

`thread_id`、`seq`、`reason`、`member_id`、`payload`、`created_at`，主键 `(thread_id, seq)`。

### 4.3 快照 payload

```json
{
  "status": "RUNNING",
  "reason": "MEMBER_DONE",
  "phase": "EXECUTING",
  "task": "原始任务",
  "mode": "parallel",
  "memberNames": ["a", "b"],
  "memberStates": {
    "a": {"status": "DONE", "output": "...", "durationMs": 1234, "attempt": 1, "error": ""},
    "b": {"status": "RUNNING", "output": "", "durationMs": 0, "attempt": 1, "error": ""}
  },
  "sequentialIndex": 0,
  "supervisorRound": 1,
  "pendingRetry": {"a": "反馈文本"},
  "supervisorTerminalOutput": "",
  "voteWinner": "",
  "uncertainMembers": [],
  "warnings": []
}
```

成员状态枚举：`PENDING / RUNNING / DONE / FAILED / CANCELLED / TIMEOUT`。

- `DONE`：成功产出，resume 复用；
- `FAILED`：业务失败（RESULT=false），resume 保持失败、不自动重试；
- `CANCELLED`：用户停止/中断，resume 重跑；
- `TIMEOUT`：parallel `waitTime` 到期，正常终态，resume 不重跑；
- `RUNNING`：崩溃瞬间在跑，resume 标 UNCERTAIN 并重跑。

---

## 5. 快照写入点

| 时机 | reason | 说明 |
|---|---|---|
| run 开始 | `RUN` | 成员名单/原始输入已定 |
| sequential 每个成员终态 | `MEMBER_DONE/MEMBER_FAILED/MEMBER_CANCELLED` | 含 currentInput 推进 |
| parallel 每个成员完成（轮询到 isOver） | 同上 | 逐成员，不等整批 |
| parallel 超时收尾 | `PARALLEL_TIMEOUT` | 未完成成员记 TIMEOUT |
| supervisor 审核返回、执行 retry 前 | `SUPERVISOR_DECISION` | pendingRetry 落盘 |
| retry 成员终态 | `MEMBER_DONE/...` | attempt 递增 |
| 终审输出产生 | `SUPERVISOR_OUTPUT` | supervisorTerminalOutput 落盘 |
| 正常收尾 | `TERMINAL` | 快照 + `finishRun(COMPLETED/FAILED, final_output)` |
| 中断/异常 | `INTERRUPTED` | 快照 + `finishRun(INTERRUPTED)` |

**顺序**：先写快照，再更新 run 行 `last_seq/updated_at`；`finishRun` 写终态与 `final_output`。快照写失败 → `degraded=1`，run 继续执行（旁路不能拖垮业务）。

---

## 6. 恢复流程

### 6.1 崩溃重启（父会话断点恢复）

在 `TLAiAgent.prepareHistory` 的 L2 checkpoint 分支：

1. 先 `recoverInterruptedWorkflows`（现有），再 `recoverInterruptedGroups`；两份注入消息合并后统一计算 `msgStartIdx`。
2. `TLGroupRunSupport.findRuns(caller, controlCenter, userId, roundId)`：枚举控制中心注册表里的 `TLAgentGroup` 实例，找一个 `checkpointEnabled=true` 的实例执行 `groupFindRuns`（查共享表，按 owner+round 过滤）。
3. `TLGroupResumeInjector.plan`：
   - 无 `tool_id` → SKIP（非工具调用，第一期不记录）；
   - caller 不符 → SKIP；
   - 历史里已有该 toolId 的 tool 结果 → SKIP（幂等）；
   - 否则决定 `PAIR`（补 assistant(tool_calls)+tool）或 `TOOL_ONLY`（只缺 tool）。
4. 对每个 run：
   - `COMPLETED` → `groupOutcome` 返回 `final_output`，不重跑；
   - `INTERRUPTED` / 无活跃 `RUNNING` → `groupResume`；
   - `RUNNING` 且本进程活跃 → blocking error（“该轮有一个 Agent 组正在运行/恢复中”）；
   - `EXPIRED` → 注入说明性 tool 结果（不 block）；
   - `degraded`/缺快照 → 注入“无法恢复”结果。
5. 注入文案（`TLGroupResumeInjector.buildContent`）：
   ```
   [Agent 组断点恢复 threadId=... status=...]
   结果: 完成/未完成
   恢复说明: 已完成成员不重跑；中断时在跑的成员已重跑（副作用可能重复）: [...]
   <final_output，头 3/4 + 尾 1/4 截断到 8000>
   以上是中断前该组调用的执行结果，已执行完毕；请基于以上结果继续完成用户请求，不要重复调用该组。
   ```

### 6.2 stop 后「继续」

1. 用户 stop → 父 agent 存 stopped 轮（现有）。
2. 下一轮 `appendStoppedResumeContext` 注入断点块；`buildStoppedResumeBlock` 增加组的继续说明（仅提示；是否继续由模型判断）。
3. 模型重新调用组工具，参数带 `resumeStoppedRound=<roundId>`。
4. `TLAgentGroup.executeAsTool` 拦截：
   - 按 `(userId, sessionId, roundId, group)` 查可续 run（`INTERRUPTED`，或 `RUNNING` 但本进程无活跃上下文）；
   - 找不到 → `RESULT=false` + 明确错误（“该轮没有本组的可续运行；如需重做请不要带此参数重新调用”）；
   - 找到 → 从快照续跑，原始 task 以 run 快照为准（新 task 参数忽略），结果作为本轮工具结果返回。
5. `TLToolManager.buildAgentParamSchema`：仅对 `TLAgentGroup` 且 `checkpointEnabled=true` 暴露 `resumeStoppedRound`。

### 6.3 按模式的恢复语义

| 模式 | 恢复行为 |
|---|---|
| sequential | 从 `sequentialIndex` 继续；DONE 跳过；FAILED 保持失败并按原语义中止；CANCELLED/RUNNING 重跑。输入链取上一个 DONE 成员的输出，没有则用原始 task |
| parallel | 复用 DONE 输出；只重发非 DONE 成员；FAILED/TIMEOUT 原样保留；CANCELLED/RUNNING 重跑 |
| vote | 候选复用；评审未选则用保存的候选重跑评审；已选则直接收尾 |
| supervisor | `pendingRetry` 先执行；评审在途则重跑评审；终审输出已存则直接收尾 |

恢复结果带 `resumed=true`、`uncertainMembers`、`threadId`，并在正文标注 at-least-once。进度按恢复状态重放（DONE 成员标 DONE，当前成员标 RUNNING）。

### 6.4 并发 / TTL / 清扫

- 进程内 `resumingThreadIds` 防并发恢复；恢复开始置 `RUNNING`，异常写 `INTERRUPTED`/`FAILED`。
- `activeRuns`（按 baseSession）是“本进程是否真的在跑”的权威判据；DB 的 `RUNNING` 只作展示。
- `checkpointTtlMs`（默认 24h，<=0 不限）：resume/继续时惰性判 `EXPIRED`（不改行，只在响应中体现）。
- 启动清扫：`sweepStaleRuns()` 把 `updated_at < 进程启动时刻` 的 `RUNNING` 收口为 `INTERRUPTED`（单实例前提）。
- `IUserDataPurgeable`（phase=runtime）：按 `owner_user_id` 删两张表。

---

## 7. 安全与校验

所有 resume/outcome/findRuns 动作：

- `owner_user_id` 必须等于调用方 `systemArgs.userId`（fail-closed）；owner 为空时按会话绑定（run.session_id 非空且与调用方一致才放行）；
- run.session_id 非空时，调用方 sessionId 必须一致；
- 组名必须匹配（实例 name 或 familyName），错模块拒绝；
- `resumeStoppedRound` 额外校验 roundId；
- 所有校验失败返回结构化错误，不泄露其他用户的 run 内容。

---

## 8. 配置与降级

```xml
<params>
    <checkpointEnabled value="true"/>    <!-- 默认 true；显式 false 关闭 -->
    <checkpointTtlMs value="86400000"/>  <!-- 默认 24h，<=0 不限 -->
</params>
```

- `checkpointEnabled=true`（默认）：组经工具调用（有 toolId）时记录运行态；显式 `false` 则不建 store、不写快照、不暴露 `resumeStoppedRound`，行为与现状一致。
- 表不可用/写入失败：WARN + `degraded`，组照常执行；resume 报“checkpoint 不可用”。
- demo：`database_config.xml` 增加 `aiGroupRuns`/`aiGroupCheckpoints`（SQLite + MySQL 变体）；`priceTeam_config.xml` 显式开启（默认已开，保留作示例）。

---

## 9. 测试计划

| 测试 | 覆盖 |
|---|---|
| `GroupRunStateCodecSelfTest` | 快照编解码：Unicode、大文本、各成员状态、supervisor 字段 |
| `TLGroupCheckpointerSelfTest` | begin/append/finish/sweep/listRunsForRound/TTL/degraded（内存表实现） |
| `TLGroupResumeSelfTest` | sequential 部分完成、parallel 部分完成、vote 评审在途、supervisor retry 在途、COMPLETED outcome、FAILED 不重试、UNCERTAIN 提示 |
| `TLGroupStopContinueSelfTest` | 取消成员 → INTERRUPTED；stop 早于组启动 / 父 Agent 已 stop → INTERRUPTED；监理 cancelled 不落终审；`resumeStoppedRound` 命中同一 run；已完成成员不重跑；未找到/未启用/过期报错 |
| `TLGroupResumeSelfTest` | supervisor pendingRetry/终审输出/旧 aborted 终审重跑、vote 胜出者、TTL、缺快照 |
| `TLAiAgentCancelStateProbeSelfTest` | `getSessionRunState` 的 `cancelled` 值 vs `hasCancelFlag`（key 存在但值为 false 不能误判） |
| `TLAgentGroupCheckpointHostSelfTest` | 父级注入 assistant(tool_calls)+tool、toolId 配对、owner/session fail-closed、活跃 RUNNING blocking、注入幂等 |
| 回归 | `TLAgentGroupVoteSelfTest`、组进度/停止测试、workflow checkpoint 全套、会话断点恢复、`TLAgentGroupSessionIdSelfTest` |

**真机验收**：

1. `priceTeam` 跑到一半 kill 进程 → 重启登录 → 断点恢复提示 → 恢复后已完成成员不重跑（日志/进度验证）；
2. 跑到一半 stop → 输入「继续」→ 模型带 `resumeStoppedRound` 调用 → 同一 run 续跑；
3. 关闭 `checkpointEnabled` → 行为与现状一致，stop 不再出现组继续提示。

---

## 10. 风险与缓解

| 风险 | 缓解 |
|---|---|
| `runParallel` 改造破坏现有语义（超时/成员不存在/合并顺序/进度） | 保留原分支逻辑，逐成员处理只改变“何时标终态”；现有 vote/progress 测试 + 新测试 |
| 停止语义修正（CANCELLED 不再当成功）改变行为 | 单测固定；正文明确“组已停止”；checkpoint 关闭时也修（现有缺陷） |
| 快照体积（成员长文本） | 与工作流一致不截断；MySQL 用 mediumtext；观察 `last_seq` 增长 |
| 硬崩溃遗留 RUNNING | 启动清扫 + activeRuns 判活 |
| 多实例部署 | 不承诺（与工作流/用户数据清除一致） |
| 组作为工作流节点不覆盖 | 文档明确；工作流节点级 checkpoint 兜底 |

---

## 11. 分阶段落地

1. **存储与模型**：`GroupRunState`/`TLGroupSnapshot` + codec + `GroupCheckpointStore` + `TLGroupCheckpointer` + DB 表 + 自测。
2. **组内埋点**：`TLAgentGroup` run 生命周期、逐成员快照、并行批次改造、stop 检测与 CANCELLED 识别、自测。
3. **恢复动作**：`groupResume`/`groupFindRuns`/`groupOutcome`、`resumeStoppedRound`、owner/session 校验、TTL/清扫/purge、自测。
4. **父级接入**：`TLAiAgent.recoverInterruptedGroups` + `TLGroupRunSupport` + `TLGroupResumeInjector` + `TLToolManager` schema + stopped 块文案、注入自测。
5. **配置与收尾**：demo DB 表/配置、README/CLAUDE 摘要、全量回归、真机验证。

---

## 12. 附录：关键代码位置

- `TLAgentGroup.chat/runSequential/runParallel/supervise/vote/stopChat/executeAsTool` — 埋点与恢复入口
- `TLAiAgent.prepareHistory/recoverInterruptedWorkflows/appendStoppedResumeContext/buildStoppedResumeBlock` — 父级接入
- `TLToolManager.buildAgentParamSchema` — `resumeStoppedRound` schema
- `TLWorkflowCheckpointer` / `TLWorkflowRunSupport` / `TLWorkflowResumeInjector` — 镜像模板
- `TLToolExecutor.doToolExec` — 注入 `toolId/toolName/callerAgent` 的来源
