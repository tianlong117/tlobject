# aiagent 改进方案（2026-12-28）

> 输入：`agent对比1228.txt`（主流 Agent 框架横向对比与建议）+ 本轮 `agent分析1228.txt` 19 条高危核实修复结果。
> 聚焦四个必要改进项（**一、守卫集中化；二、自测 runner + CI；三、副作用幂等键 + run 状态 CAS；四、可观测 OTel 导出**）。
> 原报告建议的第 6 条（生态定位/协议对齐中的 A2A 传输、插件标准）与多实例分布式编排**以后考虑**，见文末第五节。

---

## 0. 背景与已落地项

本轮审计修复（`5b2ff446..55e4a000`）已关闭原报告「先补 P0」里的绝大部分：

| 原 P0 项 | 状态 |
|---|---|
| 工作流暂停排空超时终态被覆写（终态不可逆反例） | 已修（`pausedAt=null`，终态保持 `WORKFLOW_TIMEOUT`） |
| 审批滞留（审查人异常/空响应永久 PENDING 占满 500） | 已修（收口 `unavailable` + 移入 decidedApprovals） |
| 保留名绕过路径守卫 | 已修（`validateUserId` 拒绝保留目录名） |
| 长期记忆淘汰丢盘 | 已修（淘汰不进 deletedKeys、compact 以磁盘为基准、retrieve 回落磁盘） |
| 删除 fail-open | 已修（会话删除/收件箱/用户工具删除全部 fail-closed） |
| 跨用户串号 | 已修（WebChat 去前缀推断改持久属主、会话删/清属主前置、schedule 全用户查重） |
| 审批越权 | 部分修（服务层/持久属主校验已接；`approvalGate` 模块级管理动作的 actor 校验留待后续） |

**仍存在的结构性问题**（本方案要解决的）：
1. 安全守卫靠"约定 + 配置"覆盖，不集中、不默认：`PATH_ARGS` 只登记 2 个工具（`install_skill` 曾漏）、SSRF 判断三处各写一份；
2. 无自动化测试入口/CI，170+ 个 `main()` 自测全靠手工跑；
3. 耐久性缺两块：节点重跑/恢复的**副作用幂等**、run 状态迁移的**跨进程 CAS**（单进程 synchronized 已覆盖）；
4. trace 是自研文件/审计，外部可观测工具接不进。

---

## 一、守卫集中化 + 默认收紧（原报告建议 3）

### 1.1 现状与问题

- 路径守卫：`TLToolExecutor.doToolExec()` 内联调用 `TLUserWorkspace.evaluate()`，工具→路径参数表是 `TLUserWorkspace.PATH_ARGS` 静态 Map（仅 `file_operation`、`word`）。改名技能（skillName 与目录名不同）或新工具未登记即不受守卫约束（本轮 `install_skill` 就是因此要单独补路径校验）。
- 网络 SSRF：`TLHttpRequestSkill.isAlwaysBlockedAddress/isDisallowedAddress`、`SseMcpTransport.isSsrfAlwaysBlocked/isSsrfPrivateAddress`、`TLUserToolService.validateRemoteUrl` 三份独立判定；`servletutils` 的 URL 缓存又有一套主机校验。
- 工具授权：`appAuthModule.authForBatch` 通过 `toolExecutor_config.xml` 的 `beforeMsgTable` 钩子接入（XML 接线，不是代码内强约束；漏配即无鉴权）。
- 审批：`TLToolExecutor` 里按 `task.requiresApproval` / `approvalRules` 走 `approvalModule`；`path_access` 走单独的强制审批分支。
- 结论：**没有"唯一的策略判定层"**；每个新工具都可能漏掉某个维度（路径/网络/风险级别）。

### 1.2 目标模型

新增**声明式工具策略 + 执行器统一出口**：

```
TLToolManager（构建工具定义时汇总 policy）
      │  ToolTask.policy = ToolPolicySpec
      ▼
TLToolExecutor.doToolExec()
      ├─ guardChain.preExecute(task, args, msg) ──┬─ PathGuard（复用 TLUserWorkspace.evaluate）
      │                                             ├─ NetworkGuard（统一 TLSsrfPolicy）
      │                                             ├─ AuthGuard（TLAppAuthModule）
      │                                             └─ ApprovalGuard（approvalGate；含强制审批/规则）
      ├─ 执行工具
      └─ guardChain.postExecute（保持现有 OutputValidator / 文件归集 / 结果契约）
```

每个 Guard 返回 `Decision`：`ALLOW` / `DENY(reason)` / `NEED_APPROVAL(ruleId, operation, description)`；由 `guardChain` 统一排序、短路、审计日志（一条 `guard` 记录而不是四套日志），审批仍复用现有 `approvalGate` 与 `path_access` 断点恢复链路（不新造审批状态机）。

**策略声明来源（按优先级合并）**：
1. **Java 默认**：`TLBaseSkill` 新增 `public ToolPolicySpec getToolPolicy()`（默认 `null` → 由框架按类型推导：脚本/代码执行类 = `risk=exec`；MCP = `risk=byToolName`；agent 工具 = `kind=agent`）；
2. **配置覆盖**：`<skill ... pathArgs="path,output" networkArgs="url" risk="write" requiresApproval="false"/>` —— 非结构化属性会自然进 `params`，在 `TLToolManager` 解析 `FunctionEntry` 时读取并写入 `FunctionEntry.policy`；
3. **公共注册中心/个人资产**（`TLPublicToolRegistry` / `TLPersonalAsset.definition`）：同上字段透传。

`ToolPolicySpec`（新，`aiagent/common/.../policy/`）字段：
- `List<String> pathArgs`（哪些参数是路径；空=不涉及路径）
- `List<String> networkArgs`（哪些参数是 URL/主机）
- `String risk`（`read` / `write` / `delete` / `exec` / `agent`）
- `String domain`（可选：`file` / `net` / `office` / `memory` / `meta`）
- `boolean requiresApproval`（可选强制）
- `boolean classified`（是否已显式声明；用于默认收紧判定）

### 1.3 统一 SSRF 判定

新建 `TLSsrfPolicy`（common）：合并现有两份地址分类（`isAlwaysBlocked`：链路本地/任意本地/组播/文档段/阿里云 `100.100.100.200`/AWS IPv6 `fd00:ec2::254`；`isPrivateOrLoopback`：回环/RFC1918/CGNAT/ULA/基准段），提供：
- `Decision checkUrl(String url, boolean allowPrivate, Set<String> allowedHosts)`（含 scheme 白名单、host 检查）
- `boolean isBlockedAddress(...)` / `isPrivateAddress(...)`
- 旧入口 `TLHttpRequestSkill.isAlwaysBlockedAddress/isDisallowedAddress`、`SseMcpTransport.isSsrfAlwaysBlocked/isSsrfPrivateAddress` 改为**委托**（保留签名，不破坏既有自测）。

`NetworkGuard` 在 `TLToolExecutor` 按 `ToolPolicySpec.networkArgs` 取参数值调用 `TLSsrfPolicy.checkUrl`；MCP 远程 URL 在保存时（`TLUserToolService.validateRemoteUrl`）与连接时（`SseMcpTransport` Dns 守卫）也改用同一分类器——**一份规则，三处复用**。

### 1.4 默认收紧（`toolPolicy` 模式）

`tool_executor_config.xml` 新增参数 `toolPolicyMode = off | warn | enforce`（默认先 `warn`，稳定后切 `enforce`）：

- `warn`：未声明策略的工具不拦截，但记录 `policy_missing` 告警一次（工具名 + 可疑参数键），汇总到 `/audit`；
- `enforce`：
  - `policy.classified=true` → 按声明执行；
  - 未声明但参数键出现敏感名（`path/file/dir/script_path/url/endpoint/cmd/command` 等）→ 默认 `NEED_APPROVAL`（`ruleId=policy_unclassified:<function>`，比直接 DENY 温和，经审批可视放行）；
  - 无敏感参数的工具（todo/plan/board/session_history 等纯内存操作）→ `ALLOW`；
  - 风险类型为 `exec`（scriptExecutionSkill/codeExecutionSkill）→ 保持现状"每次强制审批"。

迁移**必须补齐的登记清单**（本轮修复前的实际缺口）：
`install_skill`（`script_path`）、`view_image`/`image_for_model`（`path`，现有自有守卫迁到声明）、`file_operation`/`word`（从 `PATH_ARGS` 迁出，保留旧表读取做兼容）、`http_request`（`url` → network）、`browser`（`url` → network，engine 内已有 scheme 校验后置为双保险）、`MCP`（`userWorkspaceScoped` + `url`）、个人 Skill/MCP（`workspace` 限定）。`TLUserWorkspace.PATH_ARGS` 保留为"旧配置兼容表"，新工具不再往它加。

### 1.5 改动清单

| 位置 | 改动 |
|---|---|
| `aiagent/common/.../policy/ToolPolicySpec.java`（新） | 策略描述对象 + 解析（从 params/definition map） |
| `aiagent/common/.../policy/TLSsrfPolicy.java`（新） | 统一地址/URL 判定（迁入现有两套规则） |
| `aiagent/common/.../policy/ToolGuardChain.java`（新） | Guard 注册、排序、Decision 汇总、审计 |
| `TLToolExecutor.java` | 把内联 pathGuard / approval 分支拆成 Guard；新增 `ToolTask.policy` 字段；统一 `policy_missing` 告警 |
| `TLBaseSkill.java` / `TLFunctionDefinition.java` / `TLFunctionEntry`（ToolManager 内部） | 策略获取与传递（**策略元数据绝不进 LLM 的 function definitions JSON**，避免浪费 token/泄露实现） |
| `TLToolManager.java` | 构建 `FunctionEntry` / `ToolTask` 时汇总 policy |
| `TLHttpRequestSkill.java` / `SseMcpTransport.java` / `TLUserToolService.java` | 地址分类委托 `TLSsrfPolicy` |
| `TLBaseSkill` 子类：`TLSkillInstallerSkill`、`TLFileOperationSkill`、`TLWordJavaSkill`、`TLHttpRequestSkill`、`TLViewImageSkill`、`TLBrowserJavaSkill`、`TLScriptExecutionSkill`、`TLCodeExecutionSkill`、`TLMcpAgent` | `getToolPolicy()` 声明 |
| `demo/.../toolExecutor_config.xml` | `toolPolicyMode` 参数说明与默认值 |

### 1.6 阶段与验收

- **阶段 A1（先立骨架，不切行为）**：`TLSsrfPolicy` 落地并让三处旧实现委托；`ToolPolicySpec` + 声明补齐（含 `install_skill` 已在构造器校验，这里登记便于统一未来）；`toolPolicyMode=warn` 只告警。
  - 验收：既有 `HttpSkillSsrfSelfTest`(24)、`AiAgentAudit1228SelfTest`(12)、`TLToolExecutorPathGuardSelfTest`(35)、`TLUserWorkspaceSelfTest`(51) 不修改断言通过；新增 `TlsSrfPolicySelfTest`；新增 `ToolPolicyWarnSelfTest`（未声明工具告警一次）。
- **阶段 A2（enforce）**：`TLToolExecutor` 切 `toolPolicyMode=enforce`，把 path/approval 内联分支全部经 GuardChain；新增 `ToolGuardChainSelfTest`（ALLOW/DENY/NEED_APPROVAL 短路顺序、未声明+敏感参数走审批、agent/MCP/脚本类缺省策略）。
  - 验收：全部 aiagent 自测回归绿；`/audit` 能看到告警清零（所有内置工具已声明）。
- 风险：策略键与现有工具参数名不一致（如 `word` 的 `output`）→ 逐工具声明并加参数契约测试；策略字段**不得**改变 LLM 看到的 schema。

---

## 二、自测 runner + CI（原报告建议 5）

### 2.1 现状

- 无 JUnit（仓库明确惯例），自测是 `main()` + 失败退出码 1；当前仅 aiagent 各模块就有 160+ 套（common 118、skill-builtin 24、webui 11、user-java 2、memory-store 6、word-java 4、desktop-java 2、browser-java 2 等），加上 core/database/network/servletutils 等共 300+。
- 没有统一入口，没有 CI（`.github/workflows` 不存在），靠每轮改动手工拼 classpath 逐个跑。
- 部分自测有运行前提：`BrowserClickSemanticsSelfTest` 需本机 Playwright 浏览器；`ScriptSkillSelfTest` 需 python；个别用例写当前目录（`SkillInstallerSelfTest` 临时建 `./skills` 后清理）；Windows/Linux 差异。

### 2.2 方案

**A. 统一 runner（脚本 + 轻量 Java 驱动，不引测试框架）**

- `tools/selftest/run-selftests.sh`（+ `run-selftests.bat`）：
  1. 输入：`--module <name>`（可多次）、`--tag fast|full`、`--filter <regex>`、`--timeout 120`；
  2. 发现：扫描 `<module>/src/test/java/**/*SelfTest.java` 得到 FQCN 列表；**分类不靠猜**——在 `tools/selftest/categories.txt` 按 FQCN/包前缀维护标签（`fast` 默认；`needs-browser`、`needs-python`、`needs-network`、`slow` 排除出 `fast`）；
  3. classpath：每模块 `mvn -q -o -pl <module> dependency:build-classpath -Dmdep.outputFile=target/selftest-cp.txt`（缓存；变更 pom 时重算），前置 `target/classes;target/test-classes;core/target/classes;...`（保持现有手工口径）；
  4. 执行：每个 FQCN 起一个子进程 `java -Dfile.encoding=UTF-8 -cp ... <FQCN>`，超时 kill；捕获退出码与末行摘要；
  5. 输出：`target/selftest-report.txt`（逐项 PASS/FAIL/超时/耗时 + 失败堆栈尾 20 行）+ 控制台摘要；任何失败/超时 → 退出码 1。
- 先跑通 `--tag fast`（预期 aiagent 全模块 + core/database/network 既有套件，目标 < 3 分钟）。
- 说明：Python 冒烟脚本（`smoke/*.py`）不进 runner（需真实服务/Playwright），单列文档；`BrowserClickSemanticsSelfTest` 归 `needs-browser`。

**B. CI**

- publish 仓库（GitHub）新增 `.github/workflows/selftest.yml`：
  - 触发：`push`（master）、`pull_request`、`workflow_dispatch`；
  - `ubuntu-latest` + `actions/setup-java@v4`（temurin 17）+ `actions/cache`（`~/.m2`）；
  - 步骤：`mvn -B -q -DskipTests install`（或 `test-compile` + 依赖）→ `bash tools/selftest/run-selftests.sh --tag fast`（先在 `--module` 白名单内：core、database、network、aiagent/common、aiagent/user-java、aiagent/memory-store、aiagent/skill-builtin、aiagent/webui、aiagent/desktop-java、aiagent/word-java；随后扩到全模块）；
  - 上传统计/报告 artifact。
- dev 仓库（Gitee）：同样保留 runner；如启用 Gitee Go 可复用同一脚本；不启用也至少本地一条命令可跑。
- **发布库差异注意**：publish 无 `CLAUDE.md`/`smoke/`、`database_config.xml` 凭据脱敏；自测不得断言那些内容；CI 首次接入时要跑一遍找出 Linux/Ubuntu 下不兼容的测试（路径分隔符、`cmd` 相关、python 调用）并打标排除。

**C. 并发/边界测试补强（原报告建议 5 的另一半）**

- 约定：每修一个审计条目**必须**新增至少一条失败先行的回归（本轮已按此执行：4 套新自测 + 多套扩展）。
- 新增 3 类"可重复的时序测试"helper（`aiagent/common/src/test/.../TestConcurrency.java`）：`runWithBarrier(n, task)`、`awaitUntil(cond, ms)`、可注入阻塞点的假通道/假存储，把本轮手工写的 StreamHub 回放、审批 waiter、session 锁用例固化为可复用模式。
- 不追求全量压力测试；只对**已知竞态类**（流式 hub、审批 waiter、会话锁、记忆 compact、checkpoint 双写）各留一条时序回归。

### 2.3 阶段与验收

- 阶段 B1：runner + categories + 报告（约 0.5–1 天）；本地 `--tag fast` 全绿；
- 阶段 B2：publish 仓接 GitHub Actions（0.5 天）；首次 CI 跑通后把 coverage 模块清单写进 README/CLAUDE.md；
- 验收：一次 push 触发 CI 全绿；故意弄坏一条断言能看见失败报告且非零退出码。

---

## 三、副作用幂等键 + run 状态 CAS（原报告建议 2 的缺口）

> 原报告"学 LangGraph 耐久状态模型"的四要素：节点幂等、状态版本、终态单向不可逆、检查点与副作用解耦。
> 现有已强：全量快照 checkpoint、恢复以快照为权威、终态单向（本轮修了反例）、组级 checkpoint、fork、审批暂停。
> 真正缺两块：**节点/工具重跑的副作用幂等**、**跨进程状态迁移 CAS**。本方案只补这两块，不重写状态模型。

### 3.1 C1：工具副作用幂等键

**问题场景**：工作流节点标 `UNCERTAIN` 恢复重跑、组 checkpoint 成员重跑、停止后"继续"重跑、LLM 重试同一工具调用、审批批准后重执行——`文件写/脚本执行/MCP 写/外部 HTTP 写` 等副作用可能重复。
（`toolCallId` 是 LLM 每次生成的新 id，恢复重跑时模型会生成新 id，不能直接当幂等键。）

**设计**：
- 新接口 `TLToolIdempotencyStore`（common）：`begin(key, tool, ttlMs) -> { NEW | REPLAY(result) | IN_PROGRESS }`、`complete(key, result)`、`fail(key)`；实现：
  - 内存 LRU（默认，单实例，容量/CRUD 有界）；
  - DB 表 `ai_tool_idempotency(idem_key PRIMARY KEY, function_name, status, result_json, created_at, updated_at)`（SQLite/MySQL DDL 加进 `database_config.xml`；启动幂等建表）。
- 幂等键构造（由**框架**注入，LLM 不可控）：`systemArgs[AI_P_IDEMPOTENCY_SCOPE]`（编排作用域，如 `wf:<threadId>:<nodeId>` / `grp:<runId>:<member>`；普通聊天轮不注入 → 不启用）+ 本批工具调用的 `functionName` + `sha256(canonical(args))` + 调用序号（同节点同参多次合法调用需区分时）。
- 接受范围：`ToolPolicySpec.risk in {write, delete, exec}` 或配置 `idempotentTools` 白名单（先覆盖 file_operation 写 / word 写 / 脚本与代码执行 / MCP 写工具 / http_request 非 GET）；只读类（read/list/get/search）不启用（天然幂等，避免无谓存储）。
- 语义（写清楚，避免误解）：
  - `complete` 成功落库后重放返回缓存结果（`ToolResult` 标记 `idempotentReplay=true`，trace 带 `idem=hit`）；
  - 执行中第二请求（同 scope 同调用）→ `IN_PROGRESS` 返回明确错误/等待（可配 `waitMs`）；
  - 执行失败/异常/被中断：`fail(key)` 删除占位（**允许重试**，不做"恰好一次"承诺——失败也可能是副作用已发生，属已知边界，文档化）；审批拒绝不记缓存。
  - 存储不可用 → fail-open 到正常执行并 WARN（幂等是增强不是门禁）。
- 接入点：
  - `TLAgentWorkflow.runAgentNode` / `TLAgentGroup` 派发任务时在 `nodeInput` systemArgs 注入 `AI_P_IDEMPOTENCY_SCOPE`；`TLAiAgent` 透传进 `TLToolExecutor` 的 execMsg；`ToolTask` 增加 `idempotencyKey`（由 executor 算）；
  - 配置开关 `idempotency.enabled`（默认 `false`，灰度验证后对带 checkpoint 的 workflow/group 默认开）；per-agent 参数可覆盖。
- 风险：同 `scope+args` 的合法重复调用（例如模型真想把同一段文本再写一次到不同位置——args 不同则 key 不同，没问题；同参重复写同文件语义上等价幂等，可以接受）；不启用时零行为变化。

### 3.2 C2：run 状态迁移 CAS（乐观锁）

**问题**：`ai_workflow_runs` / `ai_group_runs` 的状态更新是 `update ... set status=? where thread_id=?`（无前置状态条件、无版本列）；`resumingThreadIds` 仅进程内；`sweepStaleRuns` 在另一实例启动时可能把正在跑的 RUNNING 改成 INTERRUPTED 引发冲突；多实例部署下会双恢复（两种引擎并发写同一 `seq` 快照表）。

**设计**：
- DDL 增列（SQLite/MySQL 双份 + 启动幂等 `alter table` 迁移，仿 `ai_sessions.pinned` 的迁移方式）：
  `ai_workflow_runs.version INTEGER NOT NULL DEFAULT 0`、`ai_group_runs.version INTEGER NOT NULL DEFAULT 0`；
- 所有状态迁移改为**条件更新**并检查影响行数（`DB_R_UNRESULT`/`dbResultOf`）：
  - `beginRun`：保持 PK 冲突即拒绝（已唯一）；
  - `resume`（运行状态 `INTERRUPTED`→`RUNNING`）：`update ... set status='RUNNING', version=version+1 where thread_id=? and status='INTERRUPTED' and version=?` → 0 行返回 `conflict`（另一实例已抢到）；
  - `finishRun`：`where thread_id=? and status='RUNNING' and version=?`（防超时/暂停收口与收尾互相覆盖，与引擎侧修复互为正反卫）；
  - `abort`：仅当 `status not in ('RUNNING',终态)`；`sweepStaleRuns`：按 `updated_at < now-ttl` 且 `status='RUNNING'` 才收口（加心跳：运行中每 K 次转移 `updated_at` 刷新已由 appendSnapshot update 完成）；
  - `appendSnapshot`：`run` 行不存在/已终态则拒绝（防止被 sweep 后仍写快照）。
- `TLWorkflowCheckpointer`/`TLGroupCheckpointer` 实现签名追加 `boolean casStatus(...)` / 在现有方法内实现；自测用内存 store 同步实现（`WorkflowCheckpointStore` 接口相应扩展）。
- 保留 `resumingThreadIds`（同进程快速失败、省 DB 往返）；DB CAS 作为跨进程兜底。
- 文档更新 `WORKFLOW_CHECKPOINT_DESIGN.md` / `GROUP_CHECKPOINT_DESIGN.md`："单实例" 假设改为"多实例可部署但节点执行仍不保证互斥，CAS 防双恢复/状态覆写"。

### 3.3 阶段与验收

- 阶段 C1（幂等）约 2–3 天：store + executor 接入 + workflow/group 注入 + 开关 + `ToolIdempotencySelfTest`（同 key 第二次命中缓存且 fake 副作用计数=1；失败可重试；IN_PROGRESS 冲突；只读工具不记录）。
- 阶段 C2（CAS）约 2 天：DDL/迁移 + 迁移 SQL + `WorkflowRunCasSelfTest`（两线程并发 resume 恰一成功；finish 在非 RUNNING 时 0 行拒绝；旧库无 version 列自迁移）。
- 回归：工作流 11 套 + 组 5 套 + 审批断点恢复相关全绿；publish 同步时 `database_config.xml` 按既有差异（无翻译表/dbpass 占位）手工插入新表/列。

---

## 四、可观测性：OTel GenAI 语义约定导出适配器（原报告建议 4 前半）

### 4.1 现状

- 自研事件：`TLLlmProvider` 按会话写 `.trace` 文件（`data/traces/<provider>_<sid>.trace`，20MB 轮转）；`TLAiAgent.traceStage` 通过 observer 记阶段（roundStart / llm / tool / approval 等）；msgBus 有 `toolProgress`/`workflowProgress` 事件供 UI；`/audit` 是管理审计。
- 无外部可观测接入：Langfuse/Jaeger/OpenTelemetry 都读不到，排障只能看本地文件/UI。

### 4.2 方案（不做重依赖）

- 新增可选模块 `aiagent/otel-export`（或 common 内 `traceexport` 包；倾向**独立模块**，不污染 core/common 依赖，由配置按需启用）：
  - `TLTraceEvent`（结构化事件：`type`(turn/llm/tool/workflow/approval/memory)、`traceId`(rootSessionId 或 roundId 哈希)、`spanId`、`parentSpanId`、`name`、`startTs/endTs`、`status`、`attributes`、`usage`）；
  - `TLTraceExporter` SPI：`FileJsonlExporter`（默认实现/本地验证）、`OtlpHttpExporter`（OTLP/HTTP JSON，POST `<endpoint>/v1/traces`；用 JDK `HttpClient` 或已有 okhttp，**不引 opentelemetry-java**）；
  - 异步有界队列（daemon，默认 2048，满则丢弃并计数）——**导出失败/慢绝不阻塞对话**；
  - 配置：agent/provider 级 `traceExporter=otlp|jsonl|off`（默认 off）、`otlpEndpoint`、`otlpHeaders`、`serviceName`。
- 映射（按 OTel GenAI 语义约定 v1.x 字段名，集中在一个 `GenAiSpanMapper` 单测覆盖）：
  - turn 轮次 → span `invoke_agent`（`gen_ai.agent.name` / `gen_ai.operation.name=invoke_agent`）；
  - LLM 请求 → span `chat`（`gen_ai.system`（provider 类型）、`gen_ai.request.model`、`gen_ai.usage.input_tokens`/`output_tokens`、`gen_ai.response.finish_reasons`、`gen_ai.response.id`）；
  - 工具执行 → span `execute_tool`（`gen_ai.tool.name`、`gen_ai.tool.call.id`、result status、duration）；
  - 工作流节点 / 审批 → span `workflow.node` / `approval`（`tlobject.*` 自定义属性：threadId/nodeId/pausedReason）；
  - 错误 → `status.code=ERROR` + `error.type`。
- 事件来源：在 `TLAiAgent.traceStage`、`TLLlmProvider` 的请求/响应统计点、`TLToolExecutor` 完成点、`TLAgentWorkflow` 进度埋点处各加一个 `exporter.emit(...)`（由接口注入，off 时 null 无开销）；**不替换现有 `.trace` 文件**（兼容旧排障与测试）。
- 阶段：
  - D1：event model + FileJsonlExporter + LLM/工具/turn 三类映射 + `TraceExporterMappingSelfTest`；
  - D2：OtlpHttpExporter + 配置接线 + 默认关闭；本地文档给出一条 docker run otel-collector 的验证命令（可选，不纳入 CI）；
- 验收：单测断言 GenAI 字段名/usage 映射/失败不影响主流程；开启 jsonl 导出跑一轮对话能产出合法事件；关闭时 0 额外依赖、0 线程。

---

## 五、以后考虑（明确不做/延后）

| 项 | 为什么以后 |
|---|---|
| A2A 传输层（`toA2aTaskMap/fromA2aMessageMap` 已有纯函数映射） | 目前无跨厂商 Agent 互操作的真实需求；等有调用方再做 adapter，避免为"对齐标准"空转 |
| 插件市场 / 第三方插件生态 | 私有化平台定位下没有分发与治理场景；接口先稳定 |
| 多实例分布式调度/节点互斥 | C2 先解决"防双恢复/状态覆写"；真正的跨实例节点调度/队列化（如 DB 租约队列）等有多实例部署需求再上 |
| RAG/向量检索体系 | 项目不是知识库产品；现有 embedding 钩子够用 |
| 重写为 LangGraph 式状态图/状态版本模型 | 现有 snapshot 模型已覆盖核心语义，重写成本高、收益低；只补幂等 + CAS 两个缺口 |
| 引入 Python 运行时/生态 | 私有化零 Python 依赖是差异点，不做 |

---

## 六、排序与工作量建议

| 序 | 改进项 | 预估 | 风险 | 说明 |
|---|---|---|---|---|
| 1 | 二、自测 runner + CI | 1–1.5 天 | 低 | **先做**：保护后续三项的回归，且能立刻发现 Linux/CI 不兼容测试 |
| 2 | 一、守卫集中化 + 默认收紧 | 3–4 天 | 中（A2 enforce 改动执行器主链路，需全量工具回归） | A1 骨架/委托/告警 → A2 enforce；策略元数据不进 LLM schema |
| 3 | 三、幂等键 + run CAS | 4–5 天 | 中（DB DDL 迁移、接口扩展） | C1 开关默认关灰度、C2 DDL 幂等迁移；同步两库 DDL 差异 |
| 4 | 四、OTel 导出适配器 | 2–3 天 | 低（默认关闭、失败不影响主流程） | 独立模块；先 JSONL 后 OTLP |

**验收总标准**：每项合入时带自测、全量 `--tag fast` 绿、CLAUDE.md 记条目并按惯例双推 dev ↔ publish（注意 publish 侧 `database_config.xml` 差异、`memory/` 忽略规则、CLAUDE.md 不进发布库）。

---

## 实施记录（2026-12-28）

| 项 | 状态 | 落地内容 | 守护自测 |
|---|---|---|---|
| 二、自测 runner + CI | 已实现 | `tools/selftest/run-selftests.sh`（+ `.bat`、`categories.txt`）、`.github/workflows/selftest.yml`（publish 仓库 GitHub Actions，JDK17，`--tag fast`） | 全量 `--tag fast` 跑通 |
| 一、守卫集中化 | 已实现（A1 + enforce 能力；demo 先 `warn`） | `policy/TLSsrfPolicy`（三处 SSRF 判定统一，旧静态方法委托）、`policy/ToolPolicySpec`（声明式策略 + 配置覆盖）、`TLBaseSkill.getToolPolicy()` + 9 个内置技能声明（file_operation/word/install_skill/http_request/view_image/browser/scriptExecution/codeExecution/desktop）；`TLToolManager` 汇总到 `ToolTask.policy`；`TLToolExecutor` `toolPolicyMode=off\|warn\|enforce`（enforce 下已声明路径守卫无需 legacy pathGuard、networkArgs 字面量兜底、未声明+敏感参数走 `policy_unclassified` 审批）；demo `toolExecutor_config.xml` 设 `warn` | `ToolPolicyGuardSelfTest`(23)、`ToolIdempotencySelfTest`(19)；既有 PathGuard 35 回归 |
| 三、幂等键 + run CAS | 已实现（幂等默认关；CAS 默认生效） | `policy/TLToolIdempotencyStore` + `TLMemoryIdempotencyStore`（LRU/TTL）；`TLToolExecutor` 按 `scope\|function\|sha256(args)` 对写类工具 REPLAY/IN_PROGRESS/失败可重试；`ChatTurn`/`TLAiAgent`(resume、executeAsTool)/`TLAgentWorkflow`(run scope+node)/`TLAgentGroup`(runId+member) 注入并透传 `idempotencyScope`；`WorkflowCheckpointStore`/`GroupCheckpointStore` 新增 `casStatus(...,fromStatuses)` 默认退化 + `TLWorkflowCheckpointer`/`TLGroupCheckpointer` 条件 UPDATE + `version` 列（DDL 已加 demo `database_config.xml` SQLite/MySQL + 启动幂等 alter 迁移）+ `appendSnapshot` 仅 RUNNING 推进游标；`TLAgentWorkflow`/`TLAgentGroup` 的 resume 抢占/终态收口/TTL/abort 全部 CAS | `WorkflowRunCasSelfTest`(12)；工作流/组自测套件回归 |
| 四、OTel 导出适配器 | 已实现（默认 off） | `trace/TLTraceEvent`、`GenAiSpanMapper`（GenAI 语义约定映射 + OTLP JSON）、`TLTraceExporter`、`FileJsonlTraceExporter`、`OtlpHttpTraceExporter`（JDK HttpClient，POST /v1/traces，fail-open）、`TLTraceExporterHub`（有界队列+daemon+flush）；`TLAgentMonitor` 在 `recordStage` 统一喂事件（`traceExporter=off\|jsonl\|otlp`，destroy 关闭）；demo `agentMonitor_config.xml` 注释示例 | `TraceExportMappingSelfTest`(19) |
