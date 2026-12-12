# 工作流图级 Checkpoint 设计方案

> 版本：v1.1
> 日期：2026-12-05
> 目标模块：`common/src/main/java/cn/tianlong/tlobject/aiagent/workflow/`
> 前置阅读：`FRAMEWORK_COMPARISON_2026-12-04.md`（第四节「图状态持久化」差距项）
>
> **实现状态（2026-12-05）**：P0' + P1' 已落地。新增 `TLMsgCodec`（类型保真）、
> `TLWorkflowGraphCodec`（图编解码+哈希）、`TLWorkflowSnapshot`（全量快照+JSON）、
> `WorkflowCheckpointStore`（存储接口）/ `TLWorkflowCheckpointer`（DB 实现）；
> 引擎增加 CheckpointSink/captureState/restore/propagateEdge/decidedIn、转移边界快照、
> D1 异常收口与 D3 修复（fallbackActivated 粘性）；宿主支持 `workflowResume` /
> `workflowTrace` / `workflowListRuns` / `workflowAbort`、归属校验、TTL、启动清扫、
> `IUserDataPurgeable`（runtime 阶段）；`database_config.xml` 已声明
> `aiWorkflowRuns`/`aiWorkflowCheckpoints`（SQLite + MySQL 变体）；poemWorkflow 已启用
> `checkpointEnabled`。**WebUI（同日）**：顶栏「🧩 工作流」面板（`#wfBtn/#wfModal`，两页同构），
> 经 `/api/command {action:"workflow"}` 复用本方案 action（`handleCommand` 同时写 args/systemArgs
> userId）；list 带 `session_id/root_session_id`；恢复时关闭浮层、切到 run 所属会话（root 优先）、
> 以 `workflowResuming`（非 busy）放行节点进度并禁用发送；结果弹框带 `response` 正文与
> UNCERTAIN。RUNNING 不可恢复（后端拒绝 + 前端不提供按钮）；abort 拒绝 RUNNING/终态。
> 守护 SelfTest：`WorkflowMsgCodecSelfTest`(38)、`WorkflowGraphCodecSelfTest`(28)、
> `WorkflowSnapshotCodecSelfTest`(13)、`WorkflowSnapshotResumeSelfTest`(38)、
> `WorkflowCheckpointerSelfTest`(28)、`WorkflowCheckpointHostSelfTest`(31)、
> `TLAgentServiceWorkflowCommandSelfTest`(24)、`TLWebChatModuleWorkflowCommandSelfTest`(13)、
> `smoke/webui_workflow_check.py`(33) + 既有工作流 3 个（28/24/14）。
> **P2（图级 HITL）与 P3（fork/幂等键）未实现**（按方案缓行）。
>
> **v1.1 修订说明（相对 v1.0，按 2026-12-05 评审核实）**：
> 1. 决策 1 由「每次 setStatus 落一条增量事件」改为「**原子转移全量快照**」——v1.0 的事件粒度存在崩溃窗口：节点终态与其出边传播分属不同事件，崩溃在两者之间会让 resume 后「已完成节点不重跑、下游入度永不归零」→ 工作流永久悬挂；CONDITION 还存在 setStatus 先于 putOutput 的顺序问题（v1.0 若从 context 读 output 会持久化出「状态有、产出无」）→ 条件错分支。全量快照（状态仅几十节点）可整类消灭重放一致性 bug，恢复不依赖逐事件重放。
> 2. 决策 5 的 graphHash 校验在 v1.0 中是**恒真**的（用快照重建图再与快照哈希比对），已改为「快照权威 + 完整性校验 + 当前配置漂移 WARN」。
> 3. 埋点从 `setStatus`/`decrementInDegree`（拿不到 from/condition，不可实施）移到**转移边界**与统一的 `propagateEdge` 入口；同时修复 D3（decidedIn 计数替代 `in.size()-inDegree` 推导）。
> 4. 新增「安全与数据生命周期」章节：归属校验、用户数据彻底删除（purge）集成、启动清扫、TTL/状态枚举、threadId 重复语义。
> 5. §13 前置缺陷：D2 已于 2026-12-05 提交 e4cfafee（N5）修复，关闭；D1 保留并已实现；D3 保留并按 decidedIn 修复。
> 6. schema/codec 细节：MySQL 变体用 MEDIUMTEXT/utf8mb4；codec 只持久化 TLMsg 的 action/args/systemArgs（绝不碰 source/destination/previous/nextMsg 等路由字段），带深度/规模上限与 degraded 标记。

---

## 目录

1. [目标与非目标](#1-目标与非目标)
2. [现状分析：引擎到底有哪些运行期状态](#2-现状分析引擎到底有哪些运行期状态)
3. [五个核心设计决策](#3-五个核心设计决策)
4. [数据模型](#4-数据模型)
5. [Checkpoint 写入点设计](#5-checkpoint-写入点设计)
6. [恢复（Resume）流程](#6-恢复resume流程)
7. [图级 HITL（interrupt）设计](#7-图级-hitlinterrupt-设计)
8. [Time Travel 与 Fork](#8-time-travel-与-fork)
9. [安全与数据生命周期](#9-安全与数据生命周期)
10. [分阶段落地路线](#10-分阶段落地路线)
11. [风险清单与缓解](#11-风险清单与缓解)
12. [验收用例](#12-验收用例)
13. [与 LangGraph 的差异说明](#13-与-langgraph-的差异说明)
14. [附录：前置缺陷状态](#14-附录前置缺陷状态)

---

## 1. 目标与非目标

### 1.1 目标

| 编号 | 目标 | 验收标准 |
|---|---|---|
| G1 | **崩溃可恢复** | 进程在任意节点执行中崩溃，重启后可从最后一个 checkpoint 续跑，已完成节点不重跑 |
| G2 | **不重复烧 Token** | 已 `completed` 的 AGENT 节点在 resume 时绝不重新调用 LLM |
| G3 | **图级 HITL** | 审批是标准工作流节点（APPROVAL）：就绪即暂停等人工决定，approve 后继续、reject 停在前一节点完成态可再批，暂停态可跨进程存活 |
| G4 | **可观测** | 每次原子转移留痕，可查询某次运行的完整状态演进序列 |
| G5 | **向后兼容** | 不启用 checkpoint 时，工作流行为与现状**完全一致**（零回归） |

### 1.2 非目标（本期不做）

- **不做图级循环**。引擎是纯无环 DAG，`TLWorkflowNodeType` 已显式删除 `LOOP`（注释说明拓扑排序与 inDegree 计数依赖无环前提）。
- **不做分布式调度**。保持单调度线程 + 轮询模型；checkpoint 存储跟随单实例部署（与用户数据清除「不支持多实例」的现状一致）。
- **不做 exactly-once 副作用**。见 §3.4——不可能，只做 at-least-once + 显式 UNCERTAIN 告警。
- **不替换现有会话级 checkpoint**（`TurnCommitter.checkpoint`）。两者层次不同：会话级管对话轮次，图级管工作流节点。

---

## 2. 现状分析：引擎到底有哪些运行期状态

> 这一节是方案的地基。**没有完整的状态清单，checkpoint 一定会漏状态，而漏状态会导致 resume 后行为漂移。**

### 2.1 `TLWorkflowEngine` 的可变状态全清单

| 字段 | 类型 | 语义 | 是否必须持久化 | 备注 |
|---|---|---|---|---|
| `completed` | `Set<String>` | 已完成节点 | **必须** | 决定哪些节点不重跑 |
| `skipped` | `Set<String>` | 已跳过节点 | **必须** | join-aware 跳过传播的结果 |
| `failed` | `Set<String>` | 已失败节点 | **必须** | |
| `inDegree` | `Map<String,Integer>` | **剩余**入度（运行期递减） | **必须** | 会被 `decrementInDegree` / `cascadeSkip` / **fallback 强制置 0** 修改 |
| `liveIncoming` | `Map<String,Integer>` | 活入边计数 | **必须** | `cascadeSkip` 判「有活上游」的依据 |
| `decidedIn` | `Map<String,Integer>` | **已判定**入边计数（v1.1 新增） | **必须** | 替代 `in.size()-inDegree` 推导（D3 修复）：fallback 的 `inDegree.put(fb,0)` 不再让 cascadeSkip 误判「全部入边已判定」 |
| `edgeDecisions` | `Map<String,String>` | 边判定记录（LIVE/DEAD） | 建议 | 调试/time travel 用，键=`from->to[cond]` |
| `retryCounts` | `Map<String,Integer>` | 节点重试已用次数 | **必须** | 漏了会导致 resume 后无限重试 |
| `context.nodeOutputs` | `Map<String,TLMsg>` | 各节点产出 | **必须** | 下游输入重建的唯一数据源 |
| `context.nodeStatus` | `Map<String,String>` | 节点状态描述 | 必须 | 供 UI / 恢复后展示；也是 UNCERTAIN 推导依据（最后状态=RUNNING） |
| `context.nodeDuration` | `Map<String,Long>` | 节点耗时 | 建议 | 恢复后统计连续性 |
| `context.input` | `TLMsg` | 工作流初始输入 | **必须** | `buildNodeInput` 依赖它（存于 runs 表，不随每份快照重复） |
| `warnings` | `List<String>` | 运行期告警 | 可选 | 恢复后追加，不覆盖 |
| `running` | `Map<String,NodeTask>` | 运行中任务句柄 | **不可持久化** | 句柄跨进程无意义，见 §3.4 |
| `runningStartTs` | `Map<String,Long>` | 提交时间戳 | 不可持久化 | 恢复时重置为当前时间（§6.4） |
| `maxParallel` / `workflowTimeout` | 配置 | 调度参数 | 建议存于 runs 表 | 恢复使用存档值，保证语义一致 |

### 2.2 三个「非显而易见」的状态陷阱

**陷阱 1：`inDegree` / `liveIncoming` / `decidedIn` 无法从 `completed`/`skipped` 重放推导**

1. fallback 路径（`TLWorkflowEngine.java:593-597`）直接 `inDegree.put(fb, 0)` **覆盖**入度、并 `skipped.remove(fb)` **复活**已被跳过的节点——这是对图状态运行期的改写，重放推导无法还原「为什么 fb 的入度被清零」。
2. 「哪条边被判定为死」只体现在 CONDITION 的求值结果与 cascadeSkip 的调用序列里；仅知道 completed/skipped 集合，无法逐边重建 inDegree 与 liveIncoming。

（v1.0 此处曾写「同一入边可能被 cascadeSkip 与 onNodeDone 分别处理」，经核实与现码不符——每条入边恰好判定一次；结论不变，但依据以上两点。）

> **结论：这几个 Map 必须原样持久化，不要试图重算。** 重算方案必然产生行为漂移。

**陷阱 2：CONDITION 节点的边判定结果会丢失语义**

`processBuiltinNode` 的 CONDITION 分支（`:243-250`）对每条出边调 `edgeMatches`，命中则 `decrementInDegree` + `liveIncoming+1`，未命中则 `cascadeSkip`。若只存 `inDegree` 数字，resume 后无法回答「这条边为什么是死的」。

> **结论：`propagateEdge` 统一记录 `edgeDecisions`，随快照持久化。**

**陷阱 3：节点输入重建是纯函数（方案可行的关键支柱）**

`buildNodeInput`（`:431-456`）与 `collectUpstreamInput`（`:300-333`）的输入只有三样：图结构、`context.nodeOutputs`、`context.input`。且 `TLStateReducer` 的契约明确要求**纯函数、不得修改 existing/incoming、无外部状态**（`TLStateReducer.java:10-17`）。

> **结论：只要 `nodeOutputs` + `input` 完整持久化，resume 后任意下游节点的输入可精确重建，合并逻辑零改造。**

### 2.3 现状下崩溃会发生什么

```
execute() 阻塞 → 进程崩溃
  ↓
running 里的 NodeTask 全部消失（ThreadTask 随 JVM 一起死）
  ↓
context（nodeOutputs/status/duration）全部丢失 —— 纯内存
  ↓
重启后：工作流从 doWorkflow 重新开始，全部节点重跑
  ↓
已完成的 AGENT 节点重新调 LLM → Token 全额重烧
已完成的工具副作用（写文件、发 HTTP）重复执行
```

`TLAgentWorkflow.executeWorkflow` 每次都 `new TLWorkflowContext(input)` + `new TLWorkflowEngine(...)`（:587-588），无任何状态落盘。`runId` 是 `name + "_" + System.nanoTime()`（:594）——每次运行都新生成，崩溃后连"上次跑到哪"都无法定位。

---

## 3. 五个核心设计决策

### 决策 1：Checkpoint 边界 = **一次完整的节点转移（原子转移全量快照）**

**备选方案**：

| 方案 | 描述 | 评价 |
|---|---|---|
| A. super-step 边界 | 仿 LangGraph，每轮调度 tick 存一次 | 本引擎无明确并行批次边界（`ready` 列表动态）；强行定义 tick 会引入语义变更 |
| B. 每次 `setStatus` 落一条增量事件 | v1.0 原方案 | ❌ **否决**：一次节点转移含多个突变（终态、出边传播、fallback 激活），事件分写会留下崩溃窗口——节点已完成但出边未判定 → resume 下游入度永不归零、**永久悬挂**；CONDITION 还存在 status 先于 output 的顺序问题 → 条件错分支 |
| C. **原子转移全量快照** | 每次完整转移结束后写一份**全量状态快照** | ✅ **采用**。转移方法（onAgentNodeDone / processBuiltinNode / handleNodeFailure / 提交 / 超时 / 终止）都在调度线程同一调用栈内同步完成；快照 = 转移完成后的完整状态，崩溃落在转移中途则整段转移在 resume 时重做（幂等，因为状态里没有任何中途痕迹） |

**为什么全量而非增量**：状态规模是「几十节点 × 几个 Map」，单份快照几十 KB；增量事件溯源需要重放重建，重放与运行时不一致是一整类 bug（v1.0 的窗口即例），且 v1.0 的「每 N 事件压一次 SNAPSHOT」扩展点本身就承认了重放成本。全量快照：恢复 = 读最新一份，不做重放；time travel = 每行即一个完整版本；实现更简单、正确性可自证（每份快照独立可恢复）。

**写入时机（原子边界）**：见 §5.2。注意 `cascadeSkip` 的递归传播**不在中途**落盘——它的全部变更属于触发它的那次转移，快照在转移方法返回前写。

### 决策 2：持久化「推导状态」而非重算

如 §2.2 陷阱 1：`inDegree` / `liveIncoming` / `decidedIn` / `retryCounts` / `edgeDecisions` **原样持久化**。

代价：快照体积变大（节点数 × 几个 Map 条目），节点数十量级，可忽略。
收益：resume 语义与首次执行**逐位一致**，无推导歧义。

### 决策 3：存储用现有 DB 表模块模式，不引入新依赖

项目已有成熟的表模块抽象（`TLDatabaseSessionManager:50` `TLDatabase.getTable("aiSessionRounds", this)` + `DB_P_SQL` / `DB_P_PARAMS` 消息）。checkpoint 沿用同一模式，**不引入任何新依赖**（Gson 2.11 已在用）。

新增两张表：`ai_workflow_runs` + `ai_workflow_checkpoints`（DDL 见 §4）。

### 决策 4：副作用语义 = at-least-once + 显式 UNCERTAIN 标记

AGENT 节点 = LLM 调用 + 可能的工具副作用。崩溃瞬间 `running` 里的节点状态不可知，**不可能 exactly-once**。

设计：

```
恢复时：最后状态为 RUNNING 且不在 completed/skipped/failed 的节点 = UNCERTAIN
  ↓
该节点必须重跑（at-least-once）
  ↓
① warnings 里告警「节点 X 状态不确定，已重跑，其副作用可能重复」
② 返回结果带 uncertainNodes 列表，供上层提示用户
③ 节点侧幂等键为 P3 扩展点（本期不做）
```

> 注：UNCERTAIN 是**恢复时推导**的（不能崩溃时"标记"——进程已死）。推导依据是 `nodeStatus=RUNNING`（节点提交后落一次快照）；提交后、快照前的极窄窗口内崩溃，节点按未开始重跑（不标 UNCERTAIN），可接受。

### 决策 5：`graphHash` = 快照完整性校验；恢复以**快照**为权威

工作流节点/边可能来自四处：`msg.expression` > `msg.nodes/edges` > `<workflow><expression>` > `<workflow><nodes>/<edges>`（按来源整体选取）。**动态来源意味着两次运行的图可能不同**，且 `WORKFLOW_RESUME` 呼叫方不会重新提供原图——**恢复只能以运行时保存的 `graphSnapshot` 重建图**。

设计：

```
graphHash = SHA-256(节点按 id 排序的全部字段 + 边按 (from,to,condition) 排序)
```

- `ai_workflow_runs.graph_snapshot` 存首次运行的完整图 JSON；`graph_hash` 是其指纹。
- resume：`decode(graphSnapshot)` → 重算哈希与存储值比对——**一致性/损坏校验**（防 DB 篡改/截断），不一致=checkpoint 损坏，拒绝恢复。
- 若当前配置也存在静态图（XML），可对「当前配置图」另算哈希：与存档不同 → **WARN**（提示配置已变，但本次仍按快照执行）——不拒绝。
- v1.0 的「图变了 checkpoint 作废/拒绝恢复」在动态图场景不成立（无「当前图」可比），已删除该语义。

---

## 4. 数据模型

### 4.1 `ai_workflow_runs`（运行主表）

```sql
CREATE TABLE ai_workflow_runs (
    thread_id       VARCHAR(128) NOT NULL,   -- 业务幂等键（调用方指定，见 §4.3）
    workflow_name   VARCHAR(128) NOT NULL,
    owner_user_id   VARCHAR(64),             -- 归属（鉴权用，§9）
    session_id      VARCHAR(128),
    root_session_id VARCHAR(128),
    round_id        VARCHAR(64),
    graph_hash      VARCHAR(64)  NOT NULL,   -- 图快照指纹（完整性校验，决策 5）
    graph_snapshot  TEXT         NOT NULL,   -- 节点/边完整 JSON
    input_json      TEXT         NOT NULL,   -- 工作流初始输入（TLMsg 编码）
    status          VARCHAR(24)  NOT NULL,   -- RUNNING/INTERRUPTED/COMPLETED/FAILED/PARTIAL/TIMEOUT/ABORTED/EXPIRED
    max_parallel    INTEGER,
    workflow_timeout BIGINT,                 -- 恢复时沿用存档值（语义一致）
    last_seq        INTEGER      NOT NULL DEFAULT 0,
    degraded        INTEGER      NOT NULL DEFAULT 0,  -- codec 有跳过字段
    created_at      BIGINT       NOT NULL,
    updated_at      BIGINT       NOT NULL,
    PRIMARY KEY (thread_id)
);
CREATE INDEX idx_wf_runs_user   ON ai_workflow_runs(owner_user_id, updated_at DESC);
CREATE INDEX idx_wf_runs_status ON ai_workflow_runs(status, updated_at DESC);
```

MySQL 变体：状态/时间列同上，文本列用 `MEDIUMTEXT`（本仓 `ai_session_rounds.messages` 即 mediumtext——长 node output 会超 TEXT 64KB 上限）、`CHARSET=utf8mb4`（emoji）。

### 4.2 `ai_workflow_checkpoints`（全量快照表）

```sql
CREATE TABLE ai_workflow_checkpoints (
    thread_id    VARCHAR(128) NOT NULL,
    seq          INTEGER      NOT NULL,   -- 单调递增，从 1 开始
    reason       VARCHAR(32)  NOT NULL,   -- NODE_STARTED/NODE_DONE/NODE_FAILED/RETRY/
                                          -- SKIPPED(由转移覆盖)/BUILTIN_DONE/EDGE_DECIDED(合并入快照)/
                                          -- FALLBACK_ACTIVATED/WORKFLOW_STARTED/INTERRUPTED/
                                          -- WORKFLOW_TIMEOUT/WORKFLOW_ERROR/WORKFLOW_TERMINAL
    node_id      VARCHAR(128),            -- 触发转移的节点
    payload      TEXT         NOT NULL,   -- 全量状态快照 JSON（见 §4.4）
    created_at   BIGINT       NOT NULL,
    PRIMARY KEY (thread_id, seq)
);
```

MySQL 变体：`payload MEDIUMTEXT`、`CHARSET=utf8mb4`。

- 每份 payload 是**完整可恢复状态**（不依赖前序行），恢复只读 `last_seq` 一行。
- 行数 ≈ 2×节点数 + 终端事件；TTL 清理见 §9。

### 4.3 `threadId` 的约定

现状 `runId = name + "_" + System.nanoTime()` 不可恢复。引入持久化 `threadId`：

| 来源 | 优先级 | 说明 |
|---|---|---|
| `msg.getSystemParam("workflowThreadId")` | 1（最高） | 调用方显式指定，推荐用业务幂等键（订单号、审批单号），任意实例都能恢复 |
| `runId` 参数 | 2 | 兼容现有 `NodeProgressPublisher` 的 runId |
| 自动生成 `wf_<name>_<userId>_<epochMillis>` | 3（兜底） | 崩溃后只能靠 `workflowListRuns` 人工找回 |

**重复语义**：开启 checkpoint 时，`threadId` 已存在且属于本用户：
- 状态为 `RUNNING` → 拒绝（并发/未收口，先 resume 或 abort）；
- 状态为中断类（INTERRUPTED/PARTIAL/TIMEOUT/FAILED）→ 拒绝本次执行并提示用 `workflowResume`；
- 状态为终态（COMPLETED/ABORTED/EXPIRED）→ 拒绝，提示换新幂等键（同一逻辑运行不复用已完成键）。

### 4.4 payload 结构（全量状态快照）

```json
{
  "seq": 12,
  "reason": "NODE_DONE",
  "nodeId": "review",
  "createdAt": 1796444618626,
  "completed": ["collect", "review"],
  "skipped": [],
  "failed": [],
  "inDegree": {"judge": 1},
  "liveIncoming": {"judge": 1},
  "decidedIn": {"judge": 1},
  "retryCounts": {},
  "edgeDecisions": {"review->judge[true]": "LIVE", "review->fallback[false]": "DEAD"},
  "nodeStatus": {"collect": "DONE", "review": "DONE", "_workflow": "RUNNING"},
  "nodeDuration": {"collect": 8120, "review": 18320},
  "warnings": ["字段 'score' 类型不一致：已有 Integer，新来 String"],
  "nodeOutputs": {
    "collect": {
      "action": "chat",
      "args": {"aiResponse": {"t": "s", "v": "..."}, "score": {"t": "i", "v": 88}, "...": "..."},
      "systemArgs": {"sessionId": {"t": "s", "v": "webchat_tianlong_1"}}
    }
  }
}
```

- `nodeOutputs` 只持久化 `action/args/systemArgs` 三字段（路由字段 `source/destination/previous/nowObject/nextMsg/waitFlag` 绝不序列化——它们是运行时对象引用，gson 会递归模块对象/遇环栈溢出）。
- 恢复时 `input` 取自 runs 表 `input_json`，不随快照重复。

### 4.5 `TLMsgCodec`——类型保真序列化（最大技术风险点，必须独立攻克）

`AttachmentPipeline.java:157-158` 已实证 gson 往返后数字一律变 Double（`{"t":"i","v":60}` 的标签方案就是因为这个）。后果矩阵：

| 影响面 | 后果 |
|---|---|
| `evalCondition` 数值比较 | double 比较，语义不变 ✅ |
| `TLReducers.SUM/MIN/MAX` | 返回类型 Integer→Double，下游 `instanceof` 可能失效 ⚠ |
| 下游 agent 的 prompt 渲染 | `60` → `60.0`，**用户可见文本变化** ❌ |

**方案（唯一采用）：类型保真 JSON**：

```
null→JSON null；Boolean→{"t":"b"}；String→{"t":"s"}；
Integer→{"t":"i"}；Long→{"t":"l"}；Double→{"t":"d"}；Float→{"t":"f"}；
List→{"t":"list","v":[...]}；Map<String,Object>→{"t":"map","v":{k:typed}}；
byte[]→{"t":"bytes","v":"<base64>"}（float[] 同理转 byte[] 标签）
```

**不可序列化字段策略**（宁可少字段，不可静默错）：

```
ThreadTask / NodeTask / IObject / TLBaseModule 及其他未知类型
  → 跳过该字段 + 记 warning + run 行 degraded=1（resume 时明确告警）
```

**限界**：递归深度上限 64、单消息节点数上限 200k；Map 键必须是 String（否则跳过并 degraded）。

---

## 5. Checkpoint 写入点设计

### 5.1 引擎侧接口（保持引擎"纯算法类，无 IO"）

引擎只做两件事：**在转移边界构造全量快照**（纯内存，`captureState(reason,nodeId)`），**回调注入的 sink**。sink 实现（宿主侧）负责序列化与 DB 写入——与 `NodeProgressListener` 同一模式，异常吞掉 + 记 warning + `degraded`。

```java
// TLWorkflowEngine 内嵌接口
public interface CheckpointSink {
    void onSnapshot(TLWorkflowSnapshot snapshot);   // 由引擎在转移边界同步回调
}
```

sink 写入失败**不影响执行**（吞异常、记 warning、degraded）。写入为同步（单用户桌面/SQLite 量级可接受；异步会扩大崩溃丢失窗口）。

### 5.2 转移边界（原子台账）

快照在以下方法**完整返回前**调用一次（这些方法都在调度线程同一调用栈内同步完成）：

| 位置 | reason | 说明 |
|---|---|---|
| AGENT 节点提交后（`running.put` + `setStatus(RUNNING)` 之后） | `NODE_STARTED` | UNCERTAIN 推导依据（nodeStatus=RUNNING） |
| `onAgentNodeDone` 成功分支末尾 | `NODE_DONE` | 终态 + `onNodeDone` 出边传播全部完成后 |
| `handleNodeFailure` retry 分支 | `RETRY` | retryCounts 已合并 |
| `handleNodeFailure` 终失败/fallback 分支末尾 | `NODE_FAILED` / `FALLBACK_ACTIVATED` | cascadeSkip 出边 + fb 激活全部完成后 |
| `processBuiltinNode` 末尾（CONDITION/JOIN/FANOUT/default） | `BUILTIN_DONE` | 出边/级联跳过全部完成后 |
| `expireNodeTimeouts` 每节点收口后 | （由 handleNodeFailure 覆盖） | |
| `timeoutRemaining` 末尾 | `WORKFLOW_TIMEOUT` | |
| `cancelRunning`（中断）后 | `INTERRUPTED` | |
| `execute()` 入口（拓扑校验后） | `WORKFLOW_STARTED` | 初始空状态 |
| `execute()` 正常/中断/异常收尾 | `WORKFLOW_TERMINAL` / `WORKFLOW_ERROR` | 终态 |

**关键**：`cascadeSkip` 递归、CONDITION 出边循环**不在中途落盘**——它们属于触发转移的一部分；快照只在该转移方法返回前写一次。这样「已完成节点的全部出边必然已判定」在每份快照中恒成立（崩溃注入测试将断言此不变量）。

### 5.3 统一边传播入口 `propagateEdge`（同时修复 D3）

```java
private void propagateEdge(String from, TLWorkflowEdge edge, boolean live) {
    String to = edge.getTo();
    decrementInDegree(to);
    decidedIn.merge(to, 1, Integer::sum);      // D3 修复：decidedIn 计数
    if (live) liveIncoming.merge(to, 1, Integer::sum);
    edgeDecisions.put(edgeKey(from, edge), live ? "LIVE" : "DEAD");
}

// cascadeSkip 的 resolved 判定改用 decidedIn：
// if (decidedIn.getOrDefault(nodeId, 0) < in.size()) return;   // 还有入边未判定
```

- `cascadeSkip` 签名改为接收边（拿到 from/condition），死边也走 `propagateEdge(…, false)`（只 decrement + decidedIn + 记录，不 liveIncoming），保持现有语义。
- **D3 场景**：fallback `inDegree.put(fb,0)` 不清 decidedIn → 之后到达的死边看到 `decidedIn < in.size()` → 返回（不误判「全部已判定」）→ **不再误杀已激活的 fallback 节点**。

### 5.4 引擎侧最小改造清单

| 改动 | 位置 | 类型 |
|---|---|---|
| `CheckpointSink` 接口 + 字段 + setter | 类头附近 | 加字段 |
| `captureState(reason,nodeId)` 构造快照（纯内存） | 新增 | ~30 行 |
| `restore(TLWorkflowSnapshot)`（预填各 Map/Set/context） | 新增 | ~30 行 |
| 各 Map 的包级 getter（供快照构造） | 现有字段区 | 加方法 |
| `propagateEdge` 统一入口 + `decidedIn` + `edgeDecisions` | `decrementInDegree`/`onNodeDone`/CONDITION/cascadeSkip | ~40 行 |
| 转移边界快照回调（§5.2 十处） | 对应方法末尾 | 每处 1-3 行 |
| **D1 修复**：`catch (RuntimeException)` → cancelRunning + `_workflow=ERROR` + 终态快照 + 原样抛出 | `execute():172` | ~8 行 |

> **恢复后不重跑已完成节点无需改调度**——`collectReady()`（:189-200）已天然排除 `completed/skipped/failed/running`；只要把状态灌进集合，主循环下一轮自然只调度未完成的节点。

---

## 6. 恢复（Resume）流程

### 6.1 入口

`TLAgentWorkflow` 新增 action：

```
workflowResume   入参: threadId（systemParam 优先）
                 出参: 与 doWorkflow 同结构 + resumed=true + uncertainNodes=[...] + threadId
workflowTrace    入参: threadId, fromSeq, toSeq, full(bool)
workflowListRuns 入参: status(可选), limit
workflowAbort    入参: threadId
```

现有 `doWorkflow` / `doWorkflowAsTool` 行为不变；`checkpointEnabled=false`（显式关闭）时上述 action 返回明确错误（未启用）。**2026-12-12 起默认值为 true**（显式 false 可关闭；数据库表不可用时 WARN 降级为不启用，不阻断业务）。

入口：控制台 `/wf list|resume|trace|abort`；WebUI 顶栏「🧩 工作流」面板（agentService
`workflow` action 再包一层，含 `sub=modules` 供下拉）。WebUI 恢复流程的额外约束见 §6.5。

### 6.2 恢复算法

```java
TLMsg doWorkflowResume(TLMsg msg) {
    String threadId = msg.getSystemParam("workflowThreadId", msg.getSystemParam("threadId", ""));
    // 0. 启用校验 + 归属校验（§9）：run.owner_user_id 必须与调用者 userId 一致（fail-closed）
    RunRecord run = checkpointer.loadRun(threadId);
    if (run == null) return err("no checkpoint for threadId=" + threadId);
    if (run.workflowName != null && !run.workflowName.equals(name))
        return err("run belongs to workflow '" + run.workflowName + "'");   // 错模块 fail-closed
    if ("RUNNING".equals(run.status)) return err("run is running");        // 本进程正在执行
    if ("COMPLETED".equals(run.status) || "ABORTED".equals(...) || "EXPIRED".equals(...))
        return err("run is terminal: " + run.status);
    if (!resumingThreadIds.add(threadId)) return err("resume already in progress");
    try { /* 置 RUNNING → 执行 → 终态；finally 移除 guard */ } finally { resumingThreadIds.remove(threadId); }
    if (interrupted && now - run.updatedAt > ttl) { mark EXPIRED; return err("审批/暂停已过期"); }

    // 1. 图：以快照为准（决策 5）
    Graph g = TLWorkflowGraphCodec.decode(run.graphSnapshot);
    if (!TLWorkflowGraphCodec.hash(g).equals(run.graphHash))
        return err("checkpoint 损坏（graph hash 不一致），拒绝恢复");

    // 2. 最新全量快照（不重放）
    TLWorkflowSnapshot st = checkpointer.loadLatestSnapshot(threadId);
    if (st == null) return err("no snapshot");

    // 3. 重建 context（input 来自 runs 表）
    TLWorkflowContext ctx = st.toContext(decodeInput(run.inputJson));

    // 4. 引擎（存档的 maxParallel/workflowTimeout）
    TLWorkflowEngine engine = new TLWorkflowEngine(g.nodes, g.edges, ctx, this);
    engine.setMaxParallel(run.maxParallel); engine.setWorkflowTimeout(run.workflowTimeout);
    engine.restore(st);              // 灌入 completed/skipped/failed/inDegree/liveIncoming/
                                     // decidedIn/retryCounts/edgeDecisions/warnings/nodeStatus/nodeDuration
    engine.setProgressListener(...); engine.setCheckpointSink(...);

    // 5. UNCERTAIN = nodeStatus==RUNNING 且不在三集合
    for (String nid : st.uncertainNodes()) WARN(...);

    // 6. 跑（collectReady 天然跳过已完成节点）；快照 seq 从 run.lastSeq 续增
    TLMsg result = engine.execute();
    result.setParam("resumed", true);
    result.setParam("uncertainNodes", st.uncertainNodes());
    return result;
}
```

### 6.3 恢复时的 `running` 与超时

- 崩溃时在跑的节点：恢复后不在 completed/skipped/failed → `collectReady` 依 inDegree==0 自动重跑（uncertain）。
- **`runningStartTs` 不持久化**：恢复后首次提交时重新记当前时间戳；`expireNodeTimeouts` 不会用崩溃前时间戳误判超时。
- **工作流级 `workflowTimeout`**：沿用 runs 表存档值，并**从恢复时刻重新起算**（每次 resume 一份新预算）。多次 resume 可超过原预算——单实例桌面场景可接受，文档明确此语义；若需全局预算，可后续把 deadline 持久化（扩展点）。

### 6.4 恢复后 `warnings` 的处理

恢复时以快照中的 warnings 为基（按 seq 顺序拼接去重），新产生的追加。`drainWarnings()` 语义不变。

### 6.5 WebUI 恢复交互约束（2026-12-05）

- 复用 `/api/command {action:"workflow"}`；`handleCommand` 必须把登录 userId **同时**写入 args 与 systemArgs（工作流归属只信 systemArgs）。
- list 返回 `session_id/root_session_id`；恢复时按 **root 优先**切到 run 所属会话——但仅当该会话视图已在本页加载过，且**绝不调用 `continue`/`switchSession`**（会触发聊天断点续跑、重新调用工作流工具）。未加载时只显示结果摘要。
- 恢复前必须先关浮层（模态框遮挡聊天窗）；进度门禁为 `busy || workflowResuming`（`workflowResuming` 不显示停止按钮、禁用该会话发送）；恢复产出不写入聊天历史，结果弹框展示 `data.response` 与 uncertainNodes，成败以 `data.result` 为准。
- 请求中断（关页/断网）不视为失败：服务端继续执行并落快照；UI 以 list 的 RUNNING 状态决定是否保留 `workflowResuming`。

### 6.6 与会话断点恢复的联动（2026-12-05）

**问题**：崩溃发生在工作流工具执行中时，会话断点的最后一次写入在"本轮 LLM 返回之前"——持久化的 checkpoint 里没有这次 `assistant(tool_calls)`。点会话「断点恢复」时模型看不到调用，会重新发起工作流（新 threadId、从头跑），且工作流产出进不了会话。

**机制**（`TLAiAgent.prepareHistory` 的 checkpoint 分支，位于会话锁内）：
1. 按 `(userId, roundId)` 经 `workflowFindRuns` 找本轮 run（owner + round_id 查询，返回 `input_json` 解码后的**原始 toolId / skillInput / callerAgent**）。只有作为工具调用（有 toolId）且 callerAgent 匹配当前 agent 的 run 参与联动。
2. 按状态处理：`INTERRUPTED/TIMEOUT/PARTIAL/FAILED` → `workflowResume`（同 threadId）；`COMPLETED`（结果未入会话的崩溃窗口）→ `workflowOutcome` 从最新快照重建正文、不重跑；`RUNNING` 或并发恢复中的错误 → 本次恢复失败并提示稍后重试；`ABORTED/EXPIRED/损坏/无快照` → 注入说明性结果。
3. 产出补成 `assistant(tool_calls)+tool` 消息对（幂等：轮内已有同 toolId 的结果则跳过；仅有 assistant 则只补 tool），追加到 `loadedHistory` 末尾并令 `msgStartIdx` 指向注入起点——注入对进入本轮 delta，随首个 `sessionUpdated` 与最终 `roundMessages()` 自然落盘（**不做全量 sessionUpdated 重写**）。`seq` 递增到历史末尾之后，防止摘要 coverSeq 把注入消息当"更早"过滤掉。tool 正文超过 8000 字做头尾截断并注明"完整产出见工作流快照"。
4. 模型基于补回的工具结果给出最终答复，本轮正常 `chatFinished` 收口——会话不再停留在"断轮"。

**丢弃联动**：断点弹框「丢弃断点」时，`discardOpenRound` 带 `expectedRoundId` 锁定目标轮（不匹配拒绝），成功后把该轮非终态（可恢复）run 一并 `workflowAbort`；abort 失败仅放 `workflowAbortError` warning，不影响丢弃成功语义。

**边界**：手动「🧩 工作流」面板的 resume 保持不变（只弹结果、不写会话）；主动 stop 会把聊天轮直接收口（无开态断点），因此登录恢复不会自动续跑它；`directOutput` 工作流在联动恢复路径由主 Agent 答复（可能转述，非直出原文）。

---

## 7. 图级 HITL（审批节点）设计

> **实现状态（2026-12-05）**：审批是一等节点 `APPROVAL`（静态/动态 `type="approval"`；表达式模式在 `<modules>` 声明控制模块 `<module name="confirmSummary" sameClassAs="approvalNode" message="..."/>`，宿主在 `setModuleParams` 读 `modulesClass` 后于 `initExprNodeModules` 前把同名节点标成 APPROVAL）。合并点同理用 `<module sameClassAs="mergeNode" mergeFields="字段:策略,..."/>`；**审批依据由审批模块生成**：`approvalNode.evaluate` 收到上游 `upstream/upstreamInput/mergeFieldNames`，`buildApprovalContext` 默认输出正文+merge 字段（单条2000/总8000/10条），子类可覆盖；事件透传 `approvalContext`，WebUI 浮层「审批内容」区显示、控制台预览600字；内容不进快照；图定义集中在 `<workflow>`（expression 或 nodes/edges），旧 `<approvals>`/`<params><expression>`/`<merge.*>` 已删除。引擎提交前遇到未批准审批节点：不提交、不写 NODE_STARTED、节点保持 READY，落 `INTERRUPTED` 快照（reason=`APPROVAL_REQUIRED`、nodeId）并 partial 返回；`workflowApprove` 显式 `passApproval` 后才继续；`workflowReject` 不执行、不标失败、不改状态（停在前一节点完成态，可再次批准）；`workflowResume` 对审批暂停拒绝。**工具审批式等待**：工具路径暂停时先注册 waiter 再发 msgBus `workflowApproval`（带 `waiting`/`pauseReason`），有接收者（msgBus ack）才等 `approvalWaitMs`（0=一直等）；approve 由 action 线程同步续跑并把结果交回工具线程 → 工具调用拿到完整产出，主 Agent 在同一聊天轮继续，结果自然写入原会话/原轮；reject → 工具返回 `rejected`；无 ack/超时/中断 → partial（panel/manual 可再批）。**interrupt 机制已整体删除**。UI：WebUI 浮层对 APPROVAL_REQUIRED 调 approve/reject（工具等待只 toast，结果随聊天出现）；**manual approve（拒绝后再批/面板）完成时把产出写回会话**：新建 assistant-only completed 结果轮（`wfresult_<threadId>`，sessionUpdated+chatFinished，空 userMessage），前端即时 append/dirty，写回失败回退结果框；控制台 `/wf approve|reject`；会话断点恢复遇 APPROVAL_REQUIRED 不自动 resume，注入提示。**approvalGate 对接仍未做**。守护：`WorkflowConfigSelfTest`(21) + `WorkflowHitlSelfTest`(36) + `WorkflowGraphCodecSelfTest`(30) + `TLAgentServiceWorkflowCommandSelfTest`(38) + `TLChatConsoleWorkflowCommandSelfTest`(20) + `TLWebChatModuleProgressSelfTest`(19) + `ChatTurnWorkflowPauseSelfTest`(4) + `smoke/webui_workflow_check.py`(55)。

> **v1.2 定位：P2 已按"审批节点"落地；不复用 approvalGate 的"重执行 pendingToolCall"语义。**

### 7.2 语义定义

| 配置 | 语义 |
|---|---|
| `<node id="gate" type="approval"><param name="message" value="..."/></node>` | 静态审批节点 |
| 动态 `{"type":"APPROVAL","message":"..."}` | 编程式审批节点 |
| `<module name="confirmSummary" sameClassAs="approvalNode" message="..."/>` + 表达式引用它 | 表达式模式审批节点（控制模块声明，宿主标 APPROVAL） |
| `<module name="mergedPoems" sameClassAs="mergeNode" mergeFields="..."/>` + `as mergedPoems` | 表达式模式合并点（控制模块声明 + 字段策略） |
| `<workflow><expression value="..."/></workflow>` / `<nodes><edges>` | 图定义块（旧 params expression/顶层 nodes 已删除） |
| `approvalWaitMs` | 工具路径等待上限（毫秒，0=有接收者时一直等） |
| 节点内 `request_approval` 工具 | 动态审批（属于会话级审批，不在此列） |

暂停时：

```
引擎提交未批准的 APPROVAL 节点
  ↓ 不提交、不写 NODE_STARTED；节点保持 READY
不再提交新节点；继续 poll 直到 running 为空（策略 B）
  ↓
落快照 + runs.status=INTERRUPTED + reason=APPROVAL_REQUIRED + nodeId
  ↓
发 workflowApproval；工具路径按 ack 决定是否在工具调用内等待
  ↓
approve → passApproval + 续跑；reject → 不执行/不改状态（可再批）
  ↓
批准 → workflowResume(threadId)   拒绝 → workflowResume(threadId, rejectNode) → 该节点按 onFailure 处理
```

### 7.3 状态与 TTL

- 新增 `ABORTED`（用户主动放弃）与 `EXPIRED`（暂停超期）。
- 用户主动停止（chat 停止 → 引擎 interrupt → `INTERRUPTED`）与崩溃同态：**默认允许 resume，但由上层 UI 决定是否提示**；`workflowAbort` 显式放弃。
- TTL：`INTERRUPTED` 态超过 `workflowCheckpointTtlMs`（默认 24h）→ 首次访问时标记 `EXPIRED`，resume 返回明确错误。

---

## 8. Time Travel 与 Fork

> **实现状态（2026-12-05）**：`workflowFork {threadId, seq?, newThreadId?}` 已实现——把指定 seq 的全量快照复制为新 run 的 seq=1（reason=FORKED），新 run 以 `INTERRUPTED` 落、可 workflowResume 继续；原 run 不受影响。入口：控制台 `/wf fork <threadId> [seq] [模块]`、WebUI 面板「分叉」（RUNNING 行禁用）。Trace 摘要/full 已具备；时间轴 UI 与 SNAPSHOT 压缩未做。分叉沿用同一 input/会话 id，`noHistory=false` 节点历史会与原 run 交织。

- **Trace**：`workflowTrace(threadId, fromSeq, toSeq, full)` 返回快照序列摘要（seq/reason/nodeId/createdAt/计数）；`full=true` 附 payload。P0' 即具备。
- **Fork**（P3）：以 seq 时刻的全量快照为起点复制到新 threadId 继续。因为每份快照**独立完整**，fork 实现 = 复制 run 行 + 复制该快照为新 run 的 seq=1，无需事件复制/重放。

---

## 9. 安全与数据生命周期（v1.1 新增）

1. **归属校验（fail-closed）**：所有以 threadId 为入参的 action（resume/trace/abort）校验 `run.owner_user_id` 与调用者 `systemArgs.userId` 一致；owner 为空时仅允许调用者为空（控制台本地场景）；`workflowListRuns` 只返回本用户。
2. **用户数据彻底删除（purge）**：`ai_workflow_runs` / `ai_workflow_checkpoints` 含用户数据，必须接入现有 `TLUserDataPurger` 编排（`IUserDataPurgeable` 或既有 purge 动作扩展），按 userId 清除两表；purge 前该用户的运行应先中止。
3. **启动清扫**：checkpointer 首次初始化时 `UPDATE ai_workflow_runs SET status='INTERRUPTED' WHERE status='RUNNING' AND updated_at < <进程启动时刻>`——单实例下遗留 RUNNING 行收口，`listRuns` 语义准确。
4. **TTL 清理**：终态（COMPLETED/ABORTED/EXPIRED）与超期中断态按 `created_at/updated_at` 定期清理（可挂宿主定时任务或 lazy 清理）。
5. **数据卫生**：payload 可能含用户隐私内容，不写日志；trace 接口只返回元数据（摘要），`full` 需显式参数。
6. **checkpoint 失败不阻断执行**：sink 写失败 → warning + degraded；但 degraded 的 run 在 resume 时明确告警（可能丢字段）。

---

## 10. 分阶段落地路线

### P0'：可观测先行（不改执行语义，零回归风险）

| 任务 | 说明 |
|---|---|
| 建两张表（SQLite + MySQL 变体） | `ai_workflow_runs` + `ai_workflow_checkpoints` |
| `TLMsgCodec`（类型保真） | **先做，风险最高**；独立 SelfTest 覆盖全部基础类型 + 嵌套 + 拒绝/降级 |
| `TLWorkflowGraphCodec` | 图序列化 + `graphHash`（SHA-256 规范化 JSON） |
| `TLWorkflowSnapshot` + `captureState` + 转移边界快照 | 原子转移全量快照（只写不读） |
| `workflowTrace` action | 可查运行演进序列 |
| `threadId` 引入 | 兼容现有 runId，新增 `workflowThreadId` systemParam |

**验收**：跑一次工作流，checkpoints 表里有完整快照序列；最新一份快照可独立还原 5 个 Map（SelfTest 断言）；每份快照满足「completed 节点的全部出边已判定」不变量。

### P1'：崩溃恢复（核心）

| 任务 | 说明 |
|---|---|
| 引擎 `restore(snapshot)` | 预填集合/Map/context |
| `workflowResume` action | §6.2 完整流程（含归属校验） |
| UNCERTAIN 推导与告警 | 决策 4 |
| graphHash 完整性校验 | 决策 5 |
| 启动清扫 + TTL/EXPIRED | §9 |
| purge 集成 | §9 |
| D1 修复 | `execute()` 异常收口（**先于 checkpoint 生效**） |

**验收**：SelfTest 模拟「跑完 3 个节点后中断」，resume 后前 3 个节点不重跑（调用计数断言）、中断节点重跑、最终结果与不中断时一致；崩溃注入落在任意转移边界均不悬挂。

### P2：图级 HITL（审批节点）

`APPROVAL` 节点类型 + 暂停策略 B + 显式 `workflowApprove/workflowReject` + 工具调用内等待（msgBus ack 判定有人可批）+ TTL/ABORTED。

**验收**：审批节点暂停 → 进程重启 → 快照恢复后节点仍 READY、可再次审批；approve 后继续且暂停前节点不重跑；reject 不改变已完成集合。

### P3：Fork / 幂等键扩展点

`workflowFork`（全量快照复制实现）；节点侧 `idempotencyKey` 声明。

---

## 11. 风险清单与缓解

| 编号 | 风险 | 等级 | 缓解 |
|---|---|---|---|
| R1 | **TLMsg 类型漂移**（gson 往返 Integer→Double） | **高** | 类型保真 `TLMsgCodec`（§4.5）；SelfTest 覆盖全部基础类型 + 嵌套；resume 后对 reducer 输出做类型断言 |
| R2 | TLMsg 含不可序列化字段/路由引用 | 高 | 只持久化 action/args/systemArgs；白名单外的值跳过 + `degraded` + warning；**绝不静默丢字段** |
| R3 | 图快照损坏/截断 | 中 | `graphHash` 完整性校验，不一致拒绝恢复 |
| R4 | 恢复后行为漂移（状态漏存） | 高 | §2.1 全清单逐项对照；「不中断 vs 中断+恢复」双跑等价 SelfTest；**每份快照独立可恢复**（无重放） |
| R5 | 重复副作用 | 中 | at-least-once + `uncertainNodes` 告警；P3 幂等键 |
| R6 | checkpoint 写入拖慢执行（DB IO） | 中 | 同步写但 try/catch 降级；快照粒度=转移（非每 setStatus），行数≈2×节点；必要时改异步批量（注意扩大丢失窗口） |
| R7 | `execute()` 异常路径不收尾（D1） | 中 | **已实现**：catch RuntimeException → cancelRunning + 终态快照 + 原样抛出 |
| R8 | 并发同 threadId 重入 | 中 | 主键约束 + onRunStart 先查存在性（RUNNING/中断态/终态分别拒绝，§4.3） |
| R9 | 快照表增长 | 低 | 终态 TTL 清理；行数≈2×节点 |
| R10 | 恢复后时间戳误判超时 | 低 | runningStartTs 不持久化、恢复后重置（§6.3） |
| R11 | 工作流包回归网薄 | 中 | 沿用仓库 `*SelfTest` main() 样式（**无 JUnit**），补齐 §12 用例；不引入 JUnit/CI 作为本方案前置 |
| R12 | 跨用户越权 resume/trace | 高 | 归属校验 fail-closed（§9） |
| R13 | 用户数据残留 | 中 | purge 集成（§9） |

---

## 12. 验收用例

全部为 `common/src/test/.../workflow/` 下的 `*SelfTest`（main() 入口，沿用仓库惯例）：

| 用例 | 断言 |
|---|---|
| `WorkflowMsgCodecSelfTest` | Integer/Long/Double/Float/Boolean/String/null/List/Map/嵌套/byte[] 往返**类型与值均不变**；路由字段不序列化；未知类型 → degraded 跳过不静默 |
| `WorkflowGraphCodecSelfTest` | 同构图 hash 稳定；改任一字段（timeout/onFailure/params/边条件）hash 变化；decode 往返等价 |
| `WorkflowSnapshotRoundTripSelfTest` | 快照编码/解码后 5 个 Map 与运行时逐项相等 |
| `WorkflowSnapshotInvariantSelfTest` | 每份快照满足「completed 节点的全部出边已判定」「inDegree/liveIncoming/decidedIn 单调一致」 |
| `WorkflowResumeNoRerunSelfTest` | 中断前完成的节点**调用计数为 1**；中断节点重跑 |
| `WorkflowResumeEquivalenceSelfTest` | 「不中断」与「中断+恢复」两条路径的最终 nodeOutputs / 终答文本等价 |
| `WorkflowResumeGraphCorruptSelfTest` | graphSnapshot 篡改 → resume 返回明确错误，不静默降级 |
| `WorkflowResumeUncertainWarnSelfTest` | 崩溃时在跑的节点进 `uncertainNodes` 且有 WARN 日志 |
| `WorkflowResumeTimeoutResetSelfTest` | 恢复后节点不因崩溃前时间戳被立即判定超时 |
| `WorkflowFallbackStateSelfTest` | fallback 激活后 resume，`inDegree.put(fb,0)`/`skipped.remove(fb)` 效果被还原；**D3 回归**：fallback 激活后到达的死边不再误杀 fb（多节点 id 置换 + 重复执行断言） |
| `WorkflowNoCheckpointRegressionSelfTest` | 不启用 checkpoint 时行为与现状一致 |
| `WorkflowResumeAuthSelfTest` | 跨用户 resume/trace/list 被拒绝 |
| `WorkflowThreadIdDuplicateSelfTest` | 重复 threadId 按状态拒绝，语义符合 §4.3 |
| `WorkflowPurgeSelfTest` | purgeUser 清空两表该用户数据 |

---

## 13. 与 LangGraph 的差异说明

| 维度 | LangGraph | 本方案 | 说明 |
|---|---|---|---|
| Checkpoint 粒度 | super-step（并行批次） | **原子转移全量快照** | 本引擎无明确批次边界；全量快照无重放一致性问题 |
| 持久化内容 | 图状态 + pending tasks + pending writes | 全部运行期推导状态（含 decidedIn/edgeDecisions） | 不重算，语义逐位一致 |
| 已完成节点不重跑 | ✅ pending writes | ✅ 节点粒度 | 等价效果 |
| 崩溃瞬间在跑的节点 | 同 super-step 内已完成的保住 | 重跑 + UNCERTAIN 推导 | 本方案粒度更细，但需重跑在跑的那批 |
| HITL | `interrupt()` / `Command(resume=)` | `APPROVAL` 节点 + `workflowApprove/Reject`（P2，工具内等待） | 语义对齐，不复用 agent 工具审批 |
| Time travel | `getStateHistory()` + replay/fork | 快照序列 + fork（P3，快照复制） | 快照独立完整，fork 更简单 |
| 图变更处理 | checkpointer thread 语义隐式 | 快照权威 + 哈希完整性校验 + 配置漂移 WARN | 动态图场景唯一可行 |
| 副作用语义 | at-least-once | at-least-once + UNCERTAIN 告警 | 一致，且把不确定节点暴露给上层 |
| 循环支持 | ✅ | ❌（无环 DAG） | 本期不引入 |

---

## 14. 附录：前置缺陷状态

### D1【高】`execute()` 异常路径不收尾 → **保留，本期修复**

`execute():127-176` 只 `catch (InterruptedException)`；`runner.runAgentNode` / `processBuiltinNode` 抛 RuntimeException 时 task 不 cancel、无终态。修复：catch RuntimeException → `cancelRunning("ERROR")` + `_workflow=ERROR` + 终态快照 + 原样抛出（保持异常传播语义）。

### D2【中】`toDouble` 静默当 0 → **已关闭（2026-12-05 e4cfafee / N5）**

现码 `TLWorkflowEngine.java:657-664` 已改为抛 `NumberFormatException`，由 `evalCondition` 的 catch 收集 warnings。（v1.0 引用的是修复前代码。）

### D3【中】`cascadeSkip` 的 `resolved` 计算在 fallback 场景下失真 → **保留，按 decidedIn 修复**

现码 `:290` `resolved = in.size() - inDegree.getOrDefault(...)`；fallback `inDegree.put(fb,0)` 后，后续到达的死边会误判「全部入边已判定」→ 可能把已激活的 fallback 节点重新跳过（顺序依赖，同批 CONDITION 在失败节点之后处理时触发）。修复：`decidedIn` 计数（§5.3），fallback 的强制置 0 不影响 decidedIn。

---

## 附：改动文件清单（预估）

| 文件 | 改动性质 | 预估规模 |
|---|---|---|
| `workflow/TLMsgCodec.java` | **新增** | ~280 行（类型保真编解码 + 降级） |
| `workflow/TLWorkflowGraphCodec.java` | **新增** | ~220 行（图编解码 + hash） |
| `workflow/TLWorkflowSnapshot.java` | **新增**（状态载体 + 编解码） | ~260 行 |
| `workflow/TLWorkflowCheckpointer.java` | **新增**（接口 + Noop） | ~80 行 |
| `workflow/TLDatabaseWorkflowCheckpointer.java` | **新增**（runs/checkpoints 读写、trace/list/abort/purge/sweep） | ~450 行 |
| `workflow/TLWorkflowEngine.java` | 改造（sink/captureState/restore/propagateEdge/边界快照/D1/D3） | ~120 行 |
| `workflow/TLAgentWorkflow.java` | 改造（threadId/checkpointEnabled/resume/trace/list/abort/鉴权/purge 钩子） | ~300 行 |
| DB 表定义（database_config.xml） | 新增两表 ×（SQLite + MySQL 变体） | — |
| SelfTest × 14 | 新增 | ~1600 行 |

**总计**：新增约 2900 行，改造约 420 行。

## 结论

**可行性：可行。** 三个支撑点：

1. 节点输入重建是纯函数（§2.2 陷阱 3）——`nodeOutputs` + `input` 完整即可精确重建下游输入，合并逻辑零改造。
2. 调度循环零改动——`collectReady` 已排除 `completed/skipped/failed`，灌入状态即自动跳过已完成节点。
3. 原子转移全量快照——转移在调度线程同步完成，快照即转移后完整状态；无重放、无事件窗口。

**最大风险是 `TLMsg` 类型保真序列化**（R1/R2），P0' 独立攻克并配足 SelfTest。

**建议顺序**：先修 D1（已实现）→ P0'（表+Codec+图+快照只写）→ P1'（resume+权限+purge+清扫）→ P2（HITL）→ P3（fork）。
