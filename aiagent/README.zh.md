# AI Agent 智能体框架

基于 **TLObject 统一消息对象编程模型** 构建的 AI 大模型智能体（Agent）子框架。遵循消息驱动架构，所有模块通过 TLMsg 消息进行通信，由 TLObjectFactory 统一管理生命周期。

[English](README.md) | **中文**

---

## 目录

0. [特色与优势](#特色与优势)
   - [一、消息架构血统带来的结构性优势](#一消息架构血统带来的结构性优势)
   - [二、对话智能](#二对话智能)
   - [三、工具（Skill）能力](#三工具skill能力)
   - [四、三层记忆体系](#四三层记忆体系)
   - [五、多 Agent 编排](#五多-agent-编排)
   - [六、工程化与安全](#六工程化与安全)
1. [架构概览](#架构概览)
   - [设计原则](#设计原则)
2. [模块结构](#模块结构)
   - [Maven依赖](#maven依赖)
3. [核心类说明](#核心类说明)
   - [TLAiAgentParamString — 常量接口](#tlaiagentparamstring--常量接口)
   - [TLAiAgent — 主控编排器 ★](#tlaiagent--主控编排器-)
   - [TLAiContext — 上下文管理](#tlaicontext--上下文管理)
   - [TLLlmProvider — 抽象LLM Provider](#tlllmprovider--抽象llm-provider)
   - [TLOpenAiProvider — OpenAI兼容Provider](#tlopenaiprovider--openai兼容provider)
   - [TLClaudeProvider — Claude API Provider](#tlclaudeprovider--claude-api-provider)
   - [TLBaseSkill — 抽象Skill基类](#tlbaseskill--抽象skill基类)
   - [内置Skill实现](#内置skill实现)
   - [TLBaseMemory — 抽象记忆基类](#tlbasememory--抽象记忆基类)
   - [记忆实现](#记忆实现)
4. [数据POJO](#数据pojo)
   - [TLConversationHistory — 对话历史条目](#tlconversationhistory--对话历史条目)
   - [TLToolCall — 工具调用](#tltoolcall--工具调用)
   - [TLFunctionDefinition — 函数定义](#tlfunctiondefinition--函数定义)
   - [TLMemoryEntry — 记忆条目](#tlmemoryentry--记忆条目)
5. [消息流](#消息流)
   - [完整Chat流程](#完整chat流程)
   - [流式Chat流程](#流式chat流程)
   - [Skill注册流程](#skill注册流程)
   - [Provider切换流程](#provider切换流程)
6. [XML配置](#xml配置)
   - [aiagent_config.xml](#aiagent_configxml)
   - [moduleFactory_config.xml 中的注册](#modulefactory_configxml-中的注册)
7. [使用示例](#使用示例)
   - [示例1: 基本Chat调用](#示例1-基本chat调用)
   - [示例2: 多轮对话（带上下文）](#示例2-多轮对话带上下文)
   - [示例3: Tool Call自动触发](#示例3-tool-call自动触发)
   - [示例4: 流式Chat](#示例4-流式chat)
   - [示例5: 运行时注册自定义Skill](#示例5-运行时注册自定义skill)
   - [示例6: 管理上下文和记忆](#示例6-管理上下文和记忆)
   - [示例7: 运行时切换Provider](#示例7-运行时切换provider)
   - [示例8: 异步调用](#示例8-异步调用)
8. [扩展开发](#扩展开发)
   - [添加自定义LLM Provider](#添加自定义llm-provider)
   - [添加自定义Skill](#添加自定义skill)
   - [添加自定义Memory Store](#添加自定义memory-store)
9. [构建与运行](#构建与运行)
10. [Demo：一个可直接运行的多 Agent 应用](#demo一个可直接运行的多-agent-应用)
    - [一、跑起来](#一跑起来)
    - [二、命令行界面](#二命令行界面)
    - [三、Web 界面](#三web-界面)
    - [四、Demo 里的 Agent 与工具](#四demo-里的-agent-与工具)
    - [五、配置怎么组织](#五配置怎么组织)
    - [六、建议的上手顺序](#六建议的上手顺序)
11. [类关系总览](#类关系总览)
12. [新功能模块](#新功能模块)
    - [MCP 市场与工具集成](#mcp-市场与工具集成)
    - [Evals 评测体系](#evals-评测体系)
    - [单元测试 /test](#单元测试-test)
    - [HITL 人工审批](#hitl-人工审批)
    - [会话管理与断点恢复](#会话管理与断点恢复)
    - [Web 交互窗口（aiagent/webui）](#web-交互窗口aiagentwebui)
    - [后台任务与多会话并行](#后台任务与多会话并行)
    - [工作流编排与字段级合并（TLAgentWorkflow）](#工作流编排与字段级合并tlagentworkflow)

---

## 特色与优势

Agent 世界继承父框架的哲学：**每个组件都是独立、自由、平等的对象**——由统一工厂创建、经消息互相交流。因此这里没有"胶水代码"，Agent 的每一个环节（思考、工具、记忆、编排）都是可被观察、拦截、替换的消息。

### 一、消息架构血统带来的结构性优势

- **全链路可观测、可插桩**：LLM 调用、工具执行、记忆存取全部走消息，`beforeMsgTable` / `afterMsgTable` 可在任意环节注入横切逻辑（记忆召回、审批、审计、统计）；`roundId` 贯穿全链，`/trace` 可对每一轮做定点重放分析
- **零特例组件**：Provider / Skill / Memory / 子 Agent / Agent 组 / 工作流，全部是 `TLBaseModule`——生命周期、热加载、配置方式与框架其它模块完全一致，学一套会全部
- **声明式装配**：System Prompt、工具清单、记忆策略、子 Agent 拓扑全部写在 XML 里；换模型（DeepSeek ⇄ OpenAI ⇄ Claude）、换记忆存储（文件 ⇄ 数据库）只改配置不改代码

### 二、对话智能

- **流式/非流式一套代码**：`chat()` 统一入口，SSE 流式输出（DeepSeek / OpenAI / Claude 兼容 Provider 即插即用）
- **模型路由 + 意图缓存**：简单问答自动走轻量模型省 Token，复杂任务自动升级强模型；高频意图学习后缓存命中秒回
- **推理链（ReAct）四模式**：`off / prompt / native / auto`——原生解析 DeepSeek `reasoning_content` 与 Claude Extended Thinking
- **上下文自动管理**：多轮裁剪、会话历史自动保存，长对话不失控

### 三、工具（Skill）能力

- **四类工具一体化**：内置 Skill（HTTP / 文件 / 代码执行 / 浏览器 / 桌面 GUI）+ 自定义 Skill + MCP 工具市场（一条命令安装）+ msgTool 消息工具（让 LLM 直接调用框架内任意消息路由）
- **并行工具执行**：LLM 一次返回多个 tool_calls 时并发执行、结果按序归位
- **热插拔**：Skill / 子 Agent 运行期注册、注销、热加载（`/install` `/reload`）
- **工具即 Agent**：子 Agent、Agent 组在工作流里与普通工具地位平等，master 零特判

### 四、三层记忆体系

| 层 | 载体 | 用途 |
|----|------|------|
| 会话上下文 | `TLAiContext` | 当轮对话连续性，自动裁剪 |
| 短期记忆 | 进程内 TTL 缓存 | 给外部 Skill 使用的临时状态 |
| 长期记忆 | 文件 JSONL / 数据库 | 跨会话知识碎片，摘要分层（碎片→摘要）+ 可选向量召回 |

记忆注入走 **AOP 消息钩子**：聊天前自动召回 → 注入 System 上下文 → 聊完后自动沉淀——业务代码零侵入，且天然跟随会话/用户隔离。

### 五、多 Agent 编排

- **子 Agent 委托**：描述路由自动分派，主控 Agent 不写任何类型特判
- **Agent 组**：串行链 / 并行合并 / 监理（supervisor）审核汇总；可选组级 checkpoint（崩溃恢复 + stop 后「继续」，已完成成员不重跑）
- **工作流 DAG + 表达式 DSL**：`&&` 并行、`\|\|` 回退、`->` 顺序、`if` 值分支——把编排写成一行表达式
- **断点续跑 / 直出**：中途可停可续（`/resume`），子 Agent 结果可绕过 LLM 加工直接返回（directOutput）

### 六、工程化与安全

- **HITL 审批门禁**：危险工具（文件删除、代码执行）按函数名审批，会话级拒绝记忆（同一操作不再重复打扰），审批框与 UI 完全解耦（事件总线推送）
- **确定性自测**：Mock Provider 驱动的 12 个测试场景，无网络、无 Key、结果可复现——改代码不怕回归
- **Evals 评测体系**：JSON 用例 + 三类 Judge（精确 / LLM / 约束），可批量回归
- **会话体系**：多用户数据隔离、断点续传、Token 统计、`/trace` 全链追踪
- **Web 交互界面（webui）**：浏览器聊天 + 截图可视化 + 会话管理 + 移动端页面/深浅主题，与框架同源零额外依赖

> 从"调用一次 LLM"到"企业级多 Agent 编排"，是同一条渐进的路：Mock 先跑通 → 换真实 Key 上线 → 按需加工具 → 再上编排与审批。每一步都不推翻前一步。

---

## 架构概览

```
┌──────────────────────────────────────────────────────────────────┐
│                      TLAiAgent (主控编排器)                       │
│  chat() 循环:                                                    │
│  用户输入 → 获取上下文 → 收集Skill定义 → 发送LLM                  │
│  → 解析响应:                                                      │
│     有 tool_calls → 执行对应Skill → 结果送回LLM (循环)            │
│     纯文本      → 返回给用户                                      │
│  → beforeMsgTable注入记忆 → afterMsgTable持久化记忆               │
└──────┬──────────┬───────────┬───────────┬────────────────────────┘
       │          │           │           │
       ▼          ▼           ▼           ▼
┌──────────┐ ┌────────┐ ┌──────────┐ ┌──────────────┐
│TLAiContext│ │TLLlmProvider│ │TLBaseSkill│ │TLBaseMemory  │
│(会话历史) │ │(抽象基类) │ │(抽象基类) │ │(抽象基类)    │
└──────────┘ └───┬──┬──┘ └───┬──┬───┘ └───┬──┬───────┘
                 │  │         │  │         │  │
          ┌──────┘  └──────┐  │  │    ┌────┘  └──────┐
          ▼                ▼  ▼  ▼    ▼               ▼
   ┌────────────┐ ┌────────────┐ ┌──────────┐ ┌──────────────┐
   │OpenAI      │ │Claude      │ │HTTP请求   │ │短期记忆      │
   │Provider    │ │Provider    │ │文件操作   │ │长期记忆      │
   │(OkHttp+SSE)│ │(OkHttp+SSE)│ │代码执行   │ │(文件持久化)  │
   └────────────┘ └────────────┘ └──────────┘ └──────────────┘
```

### 设计原则

- **一切皆消息**：模块间通信统一通过 `TLMsg` 消息传递，无直接方法调用
- **一切皆模块**：所有组件继承 `TLBaseModule`，享有完整的生命周期管理
- **XML驱动配置**：模块定义、路由表、拦截器全部声明式配置
- **反射动作分发**：`checkMsgAction()` → `invokeAction()` 将消息动作映射到Java方法
- **AOP拦截**：`beforeMsgTable` / `afterMsgTable` 实现横切关注点（如记忆注入）
- **Provider模式**：LLM Provider可插拔切换，支持多家厂商API

---

## 模块结构

```
aiagent/
├── pom.xml                                     # 聚合POM
├── common/                                      # tlobject-aiagent-common
│   └── src/main/java/cn/tianlong/tlobject/aiagent/
│       ├── TLAiAgentParamString.java            # 常量接口
│       ├── TLAiAgent.java                       # 主控编排器 ★
│       ├── TLAiContext.java                     # 上下文管理
│       ├── TLLlmProvider.java                   # 抽象LLM Provider
│       ├── TLBaseSkill.java                     # 抽象Skill基类
│       ├── TLBaseMemory.java                    # 抽象记忆基类
│       ├── TLConversationHistory.java           # 对话历史POJO
│       ├── TLToolCall.java                      # 工具调用POJO
│       ├── TLFunctionDefinition.java            # 函数定义POJO
│       └── TLMemoryEntry.java                   # 记忆条目POJO
├── provider-openai/                             # tlobject-aiagent-provider-openai
│   └── src/.../provider/openai/
│       └── TLOpenAiProvider.java                # OpenAI兼容Provider
├── provider-claude/                             # tlobject-aiagent-provider-claude
│   └── src/.../provider/claude/
│       └── TLClaudeProvider.java                # Claude Provider
├── skill-builtin/                               # tlobject-aiagent-skill-builtin
│   └── src/.../skill/builtin/
│       ├── TLHttpRequestSkill.java              # HTTP请求
│       ├── TLFileOperationSkill.java            # 文件操作
│       └── TLCodeExecutionSkill.java            # 代码执行
└── memory-store/                                # tlobject-aiagent-memory-store
    └── src/.../aiagent/memory/
        ├── TLShortTermMemoryModule.java         # 短期记忆
        └── TLLongTermMemoryModule.java          # 长期记忆
```

### Maven依赖

| 模块 | artifactId | 依赖 |
|------|-----------|------|
| common | `tlobject-aiagent-common` | `tlobject-core`, `gson` 2.10.1, `okhttp` 4.12.0 |
| provider-openai | `tlobject-aiagent-provider-openai` | `tlobject-aiagent-common` |
| provider-claude | `tlobject-aiagent-provider-claude` | `tlobject-aiagent-common` |
| skill-builtin | `tlobject-aiagent-skill-builtin` | `tlobject-aiagent-common` |
| memory-store | `tlobject-aiagent-memory-store` | `tlobject-aiagent-common` |

---

## 核心类说明

### TLAiAgentParamString — 常量接口

**继承**: `TLParamString`
**包**: `cn.tianlong.tlobject.aiagent`

定义AI Agent框架所有消息动作名、参数键、模块名的字符串常量。所有AI模块通过 `implements TLAiAgentParamString` 自动继承核心框架常量 + AI特定常量，避免魔法字符串。

#### 模块名常量

| 常量 | 值 | 说明 |
|------|-----|------|
| `M_AIAGENT` | `"aiagent"` | Agent主控模块名 |
| `M_AICONTEXT` | `"aiContext"` | 上下文模块名 |
| `M_LLMPROVIDER_OPENAI` | `"openAiProvider"` | OpenAI Provider名 |
| `M_LLMPROVIDER_CLAUDE` | `"claudeProvider"` | Claude Provider名 |
| `M_SHORTTERMMEMORY` | `"shortTermMemory"` | 短期记忆模块名 |
| `M_LONGTERMMEMORY` | `"longTermMemory"` | 长期记忆模块名 |

#### Agent动作常量

| 常量 | 值 | 说明 |
|------|-----|------|
| `AGENT_CHAT` | `"chat"` | 完整chat循环（含tool-call迭代） |
| `AGENT_CHATSTREAM` | `"chatStream"` | 流式chat |
| `AGENT_REGISTERSKILL` | `"registerSkill"` | 注册Skill |
| `AGENT_UNREGISTERSKILL` | `"unregisterSkill"` | 注销Skill |
| `AGENT_LISTSKILLS` | `"listSkills"` | 列出所有Skill |
| `AGENT_GETCONTEXT` | `"getAgentContext"` | 获取会话上下文 |
| `AGENT_CLEARCONTEXT` | `"clearAgentContext"` | 清除会话上下文 |
| `AGENT_SAVEMEMORY` | `"saveAgentMemory"` | 保存记忆 |
| `AGENT_RECALLMEMORY` | `"recallAgentMemory"` | 召回记忆 |
| `AGENT_SETSYSTEMMSG` | `"setSystemMsg"` | 设置系统提示词 |
| `AGENT_SETPROVIDER` | `"setLlmProvider"` | 切换LLM Provider |

#### LLM Provider动作常量

| 常量 | 值 | 说明 |
|------|-----|------|
| `LLM_COMPLETION` | `"completion"` | 非流式completion请求 |
| `LLM_COMPLETIONSTREAM` | `"completionStream"` | 流式completion请求 |
| `LLM_LISTMODELS` | `"listModels"` | 列出可用模型 |
| `LLM_CANCEL` | `"cancelLlm"` | 取消进行中的请求 |

#### Context动作常量

| 常量 | 值 | 说明 |
|------|-----|------|
| `CONTEXT_ADDMESSAGE` | `"addMessage"` | 追加消息到历史 |
| `CONTEXT_GETMESSAGES` | `"getMessages"` | 获取消息历史 |
| `CONTEXT_CLEAR` | `"clearContext"` | 清除会话 |
| `CONTEXT_GETTURNCOUNT` | `"getTurnCount"` | 获取轮次计数 |
| `CONTEXT_SETSYSTEM` | `"setSystem"` | 设置系统消息 |

#### Skill动作常量

| 常量 | 值 | 说明 |
|------|-----|------|
| `SKILL_GETINFO` | `"getSkillInfo"` | 获取Skill元信息 |
| `SKILL_EXECUTE` | `"skillExecute"` | 执行Skill |
| `SKILL_VALIDATE` | `"skillValidate"` | 校验输入参数 |

#### Memory动作常量

| 常量 | 值 | 说明 |
|------|-----|------|
| `MEMORY_STORE` | `"store"` | 存储记忆 |
| `MEMORY_RETRIEVE` | `"retrieve"` | 按键检索 |
| `MEMORY_SEARCH` | `"search"` | 文本搜索记忆 |
| `MEMORY_DELETE` | `"delete"` | 按键删除 |
| `MEMORY_CLEARALL` | `"clearAll"` | 清除所有记忆 |

#### 参数键常量（主要）

| 常量 | 键名 | 类型 | 说明 |
|------|------|------|------|
| `AI_P_SESSIONID` | `"sessionId"` | String | 会话ID，贯穿整个对话 |
| `AI_P_USERMESSAGE` | `"userMessage"` | String | 用户输入文本 |
| `AI_P_SYSTEMMESSAGE` | `"systemMessage"` | String | 系统提示词 |
| `AI_P_RESPONSE` | `"aiResponse"` | String | LLM返回的文本 |
| `AI_P_MESSAGEHISTORY` | `"messageHistory"` | List | 对话历史列表 |
| `AI_P_TOOLCALLS` | `"toolCalls"` | List | LLM返回的工具调用列表 |
| `AI_P_TOOLRESULTS` | `"toolResults"` | List | 工具执行结果列表 |
| `AI_P_FUNCTIONDEFS` | `"functionDefinitions"` | List | 传递给LLM的函数定义 |
| `AI_P_MODEL` | `"model"` | String | 模型名称 |
| `AI_P_TEMPERATURE` | `"temperature"` | double | 采样温度 |
| `AI_P_MAXTOKENS` | `"maxTokens"` | int | 最大输出token数 |
| `AI_P_SKILLNAME` | `"skillName"` | String | Skill的名称标识 |
| `AI_P_SKILLINPUT` | `"skillInput"` | Map | Skill执行的输入参数 |
| `AI_P_SKILLOUTPUT` | `"skillOutput"` | String | Skill执行的输出结果 |
| `AI_P_MEMORYKEY` | `"memoryKey"` | String | 记忆键 |
| `AI_P_MEMORYVALUE` | `"memoryValue"` | Object | 记忆值 |
| `AI_P_MEMORYQUERY` | `"memoryQuery"` | String | 记忆搜索查询 |
| `AI_P_CHUNK` | `"chunk"` | String | 流式响应的单个文本块 |
| `AI_P_STREAMDONE` | `"streamDone"` | boolean | 流式响应完成标志 |
| `AI_P_STREAMERROR` | `"streamError"` | String | 流式错误信息 |

---

### TLAiAgent — 主控编排器 ★

**继承**: `TLBaseModule`
**实现**: `TLAiAgentParamString`
**模块名**: `"aiagent"`
**类比**: `TLDatabase` (数据库模块的入口)

Agent框架的核心模块。接收用户输入，编排LLM、Skill、Context、Memory之间的消息交互，实现完整的 **用户输入 → LLM分析 → Skill调用 → 结果返回** 闭环。

#### 关键字段

| 字段 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `defaultLlmProvider` | String | 配置值 | 默认LLM Provider模块名 |
| `llmProvider` | TLLlmProvider | null | 当前活跃的Provider实例 |
| `skills` | Map<String, TLBaseSkill> | ConcurrentHashMap | 已注册的Skill映射 |
| `memoryStores` | Map<String, TLBaseMemory> | ConcurrentHashMap | 已注册的记忆存储 |
| `maxToolCallIterations` | int | 10 | tool-call最大迭代次数 |
| `defaultModel` | String | `"gpt-4o"` | 默认模型 |
| `defaultTemperature` | double | 0.7 | 默认采样温度 |
| `defaultMaxTokens` | int | 4096 | 默认最大token |
| `contextTokenLimit` | long | 1048576 | 发送给 LLM 的上下文 token 预算（0=关闭）。历史按条数裁剪不按体量，超大单条内容会超模型上下文 400；框架按预算自动丢最旧消息/截断超长单条后再发送（仅影响当轮发送，不删历史） |

#### 动作方法

| 方法 | 对应动作 | 说明 |
|------|----------|------|
| `chat(fromWho, msg)` | `AGENT_CHAT` | **核心方法**。完整chat循环，含tool-call多轮迭代 |
| `chatStream(fromWho, msg)` | `AGENT_CHATSTREAM` | 流式chat，通过回调发送文本块 |
| `registerSkill(fromWho, msg)` | `AGENT_REGISTERSKILL` | 注册Skill（支持实例或类名） |
| `unregisterSkill(fromWho, msg)` | `AGENT_UNREGISTERSKILL` | 注销Skill |
| `listSkills(fromWho, msg)` | `AGENT_LISTSKILLS` | 列出所有已注册Skill |
| `getAgentContext(fromWho, msg)` | `AGENT_GETCONTEXT` | 获取session对话历史 |
| `clearAgentContext(fromWho, msg)` | `AGENT_CLEARCONTEXT` | 清除session对话历史 |
| `saveAgentMemory(fromWho, msg)` | `AGENT_SAVEMEMORY` | 保存记忆到Memory Store |
| `recallAgentMemory(fromWho, msg)` | `AGENT_RECALLMEMORY` | 从Memory Store召回记忆 |
| `setSystemMsg(fromWho, msg)` | `AGENT_SETSYSTEMMSG` | 设置session系统提示词 |
| `setLlmProvider(fromWho, msg)` | `AGENT_SETPROVIDER` | 运行时切换LLM Provider |

#### chat() 核心算法

```
输入: TLMsg { action:"chat", sessionId, userMessage, [model], [temperature], [maxTokens] }

1. 通过TLAiContext获取历史消息列表
2. 添加新的用户消息 (Role.user)
3. 收集所有已注册Skill的FunctionDefinition
4. 循环 (最多 maxToolCallIterations 次):
   a. 发送消息列表 + 函数定义到 LLM Provider
   b. 解析LLM响应:
      - 纯文本 → 添加assistant消息，返回finalResponse，退出循环
      - 含tool_calls → 添加assistant消息(含tool_calls)
        → 逐一执行Skill获取结果
        → 添加tool结果消息
        → 回到步骤a继续
5. 保存完整历史到TLAiContext
6. afterMsgTable自动触发 → 持久化记忆

输出: TLMsg { result:true, aiResponse, sessionId, iterations }
```

#### 内部类 myConfig

解析XML自定义段：

```xml
<providers>    →  HashMap<String, HashMap<String, String>> providers
<skills>       →  HashMap<String, HashMap<String, String>> skills
<memoryStores> →  HashMap<String, HashMap<String, String>> memoryStores
```

遵循 `TLDatabase.myConfig` 的 `getHashMap(xpp, tag, subtag)` 模式。

---

### TLAiContext — 上下文管理

**继承**: `TLBaseModule`
**实现**: `TLAiAgentParamString`
**模块名**: `"aiContext"`

管理每个会话（sessionId）的对话历史记录。支持多会话并发访问和自动历史裁剪。

#### 关键字段

| 字段 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `sessions` | Map<String, List> | ConcurrentHashMap | sessionId → 消息历史列表 |
| `maxHistoryTurns` | int | 50 | 最大保留轮次，超出自动裁剪 |
| `toolResultCharLimit` | int | 20000 | tool 结果入史最大字符数（0=不限）。源头截断：browser 整页抓取/大文件读取等巨量输出写历史前限长，防上下文超限 400 与历史膨胀 |
| `defaultSystemMessage` | String | null | 新会话的默认系统提示词 |

#### 动作方法

| 方法 | 对应动作 | 参数 | 返回值 |
|------|----------|------|--------|
| `addMessage(msg)` | `CONTEXT_ADDMESSAGE` | sessionId, entry (TLConversationHistory) 或 role+content | result:true, turnCount |
| `getMessages(msg)` | `CONTEXT_GETMESSAGES` | sessionId | messageHistory (List) |
| `clear(msg)` | `CONTEXT_CLEAR` | sessionId | result:true |
| `getTurnCount(msg)` | `CONTEXT_GETTURNCOUNT` | sessionId | turnCount (int) |
| `setSystem(msg)` | `CONTEXT_SETSYSTEM` | sessionId, systemMessage | result:true |

#### 历史裁剪策略

当 `session.size() > maxHistoryTurns` 时，保留所有system消息，从最早的非system消息开始移除，直到总轮次 ≤ maxHistoryTurns。

---

### TLLlmProvider — 抽象LLM Provider

**继承**: `TLBaseModule`
**实现**: `TLAiAgentParamString`
**类比**: `TLDBServer`（连接抽象）+ `TLHttpClient`（HTTP模式）

封装与大语言模型API的HTTP通信。提供OkHttp请求模板、认证头构建、超时配置。具体Provider（OpenAI、Claude等）实现请求构建和响应解析。

#### 关键字段

| 字段 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `apiKey` | String | 配置值 | API密钥 |
| `apiBaseUrl` | String | 配置值 | API基础URL |
| `defaultModel` | String | 配置值 | 默认模型 |
| `connTimeOut` | Long | 30秒 | 连接超时 |
| `readTimeOut` | Long | 120秒 | 读取超时（LLM响应慢） |
| `writeTimeOut` | Long | 30秒 | 写入超时 |
| `okHttpClient` | OkHttpClient | 自动创建 | HTTP客户端实例 |
| `gson` | Gson | 自动创建 | JSON序列化工具 |

#### 抽象方法（子类必须实现）

| 方法 | 说明 |
|------|------|
| `completion(fromWho, msg)` | 非流式completion请求 |
| `completionStream(fromWho, msg)` | 流式completion（异步回调） |
| `listModels(fromWho, msg)` | 列出可用模型 |
| `cancel(fromWho, msg)` | 取消进行中请求 |
| `buildRequestBody(msg, messages, tools, stream)` | 构建Provider特定的请求体JSON |
| `parseResponse(responseBody, msg)` | 解析Provider特定的响应JSON |
| `getCompletionsPath()` | API端点路径 |

#### 模板方法（共享实现）

| 方法 | 说明 |
|------|------|
| `buildHttpRequest(path, jsonBody, headers)` | 构建OkHttp Request |
| `buildHeaders()` | 构建认证和通用HTTP头 |
| `executeHttpRequest(request, fromWho, msg)` | 同步执行HTTP请求 |
| `executeHttpRequestAsync(request, callback)` | 异步执行HTTP请求 |
| `getEffectiveModel(msg)` | 从msg提取模型名（覆盖默认值） |
| `getEffectiveTemperature(msg)` | 从msg提取temperature |
| `getEffectiveMaxTokens(msg)` | 从msg提取maxTokens |

---

### TLOpenAiProvider — OpenAI兼容Provider

**继承**: `TLLlmProvider`
**模块名**: `"openAiProvider"`
**API端点**: `/v1/chat/completions`

兼容所有OpenAI Chat Completions API的服务：OpenAI、DeepSeek、Qwen、GLM等。

#### 特性

- **请求格式**: OpenAI标准 `{model, messages, tools, temperature, max_tokens, stream}`
- **响应解析**: `choices[0].message.content` + `choices[0].message.tool_calls`
- **流式支持**: SSE `data: [DONE]` 检测，逐块解析 `delta.content` 和 `delta.tool_calls`
- **认证头**: `Authorization: Bearer {apiKey}`

#### 配置参数

| 参数 | 说明 |
|------|------|
| `apiKey` | API密钥 |
| `apiBaseUrl` | API地址，如 `https://api.openai.com` |
| `defaultModel` | 默认模型，如 `gpt-4o` |
| `connTimeOut` | 连接超时秒数 |
| `readTimeOut` | 读取超时秒数 |

---

### TLClaudeProvider — Claude API Provider

**继承**: `TLLlmProvider`
**模块名**: `"claudeProvider"`
**API端点**: `/v1/messages`

实现Anthropic Messages API格式。支持Claude 3/4系列模型的 `tool_use` 功能。

#### 特性

- **请求格式**: Anthropic `{model, max_tokens, messages, tools, system, stream}`
- **响应解析**: `content[]` 数组，区分 `text` 和 `tool_use` 块
- **流式支持**: Anthropic SSE事件格式，处理 `content_block_start/delta/stop` 和 `message_stop`
- **认证头**: `x-api-key: {apiKey}` + `anthropic-version: 2023-06-01`
- **分离System**: system消息通过独立的 `system` 字段发送，不放在messages中

#### 配置参数

| 参数 | 说明 |
|------|------|
| `apiKey` | API密钥（格式: `sk-ant-xxx`） |
| `apiBaseUrl` | API地址，如 `https://api.anthropic.com` |
| `defaultModel` | 默认模型，如 `claude-sonnet-4-6` |
| `connTimeOut` | 连接超时秒数 |
| `readTimeOut` | 读取超时秒数 |

---

### TLBaseSkill — 抽象Skill基类

**继承**: `TLBaseModule`
**实现**: `TLAiAgentParamString`
**类比**: `TLBaseCache`（抽象基类 + 具体实现注册）

每个Skill是一个可被LLM调用的功能单元，拥有名称、自然语言描述和JSON Schema参数定义。

#### 关键字段

| 字段 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `skillName` | String | 模块名 | LLM可见的函数名（如 `"http_request"`） |
| `skillDescription` | String | 模块名+"skill" | NL描述，LLM据此决定何时调用 |
| `parameterSchema` | Map | `{}` | JSON Schema格式的参数定义 |
| `enabled` | boolean | true | 是否启用 |

#### 动作方法

| 方法 | 对应动作 | 说明 |
|------|----------|------|
| `getSkillInfo(msg)` | `SKILL_GETINFO` | 返回 name, description, parameterSchema |
| `execute(msg)` | `SKILL_EXECUTE` | **抽象方法**，子类实现核心逻辑 |
| `validate(msg)` | `SKILL_VALIDATE` | 校验输入参数是否匹配schema |

#### 辅助方法

| 方法 | 返回值 | 说明 |
|------|--------|------|
| `buildFunctionDefinition()` | TLFunctionDefinition | 将Skill转换为LLM function定义 |

#### 参数Schema格式

```java
parameterSchema = {
    "paramName": {
        "type": "string",        // 参数类型
        "description": "...",    // 参数描述
        "required": true,        // 是否必填
        "enum": ["a", "b"]       // 可选：枚举值
    },
    ...
}
```

---

### 内置Skill实现

#### TLHttpRequestSkill — HTTP请求

**函数名**: `http_request`
**模块名**: `"httpRequestSkill"`

允许LLM发起HTTP GET/POST请求获取外部数据。

| 输入参数 | 类型 | 必填 | 说明 |
|----------|------|------|------|
| `url` | string | 是 | 请求URL |
| `method` | string | 否 | GET或POST，默认GET |
| `headers` | object | 否 | 请求头键值对 |
| `body` | string | 否 | POST请求体 |

**输出**: JSON格式 `{status, body, headers}`

#### TLFileOperationSkill — 文件操作

**函数名**: `file_operation`
**模块名**: `"fileOperationSkill"`

允许LLM读写本地文件系统。

| 输入参数 | 类型 | 必填 | 说明 |
|----------|------|------|------|
| `operation` | string | 是 | read/write/list/exists/delete |
| `path` | string | 是 | 文件或目录路径 |
| `content` | string | 否 | 写入内容（write时必填） |

**安全限制**:
- `allowedRootPath`: 允许操作的根目录（默认当前目录）
- `maxReadSize`: 最大读取大小（默认1MB）
- 超出根目录的路径操作被拒绝

#### TLCodeExecutionSkill — 代码执行

**函数名**: `code_execution`
**模块名**: `"codeExecutionSkill"`

在沙箱环境中执行代码片段。

| 输入参数 | 类型 | 必填 | 说明 |
|----------|------|------|------|
| `language` | string | 是 | python 或 javascript |
| `code` | string | 是 | 要执行的代码 |

**限制**:
- `maxExecutionTime`: 最大执行时间（默认30秒）
- `maxOutputSize`: 最大输出大小（默认100KB）
- Python: 需要系统安装 `python3`
- JavaScript: 使用 Java ScriptEngine（Nashorn/GraalJS）

---

### TLBaseMemory — 抽象记忆基类

**继承**: `TLBaseModule`
**实现**: `TLAiAgentParamString`

管理AI Agent的记忆存储和检索。支持短期（内存）和长期（文件持久化）两种模式。

#### 关键字段

| 字段 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `memoryType` | String | `"shortTerm"` | 记忆类型标识 |
| `defaultExptime` | int | 0 | 默认过期时间（分钟），0=永不过期 |

#### 抽象动作方法

| 方法 | 对应动作 | 说明 |
|------|----------|------|
| `store(msg)` | `MEMORY_STORE` | 存储记忆条目 |
| `retrieve(msg)` | `MEMORY_RETRIEVE` | 按键检索 |
| `search(msg)` | `MEMORY_SEARCH` | 按文本搜索（模糊匹配） |
| `delete(msg)` | `MEMORY_DELETE` | 按键删除 |
| `clearAll(msg)` | `MEMORY_CLEARALL` | 清除（全部或指定session） |

#### 工具方法

| 方法 | 说明 |
|------|------|
| `calculateExpiresAt(exptimeMinutes)` | 计算过期时间戳 |

---

### 记忆实现

#### TLShortTermMemoryModule — 短期记忆

**模块名**: `"shortTermMemory"`
**存储方式**: ConcurrentHashMap（内存）
**特性**: TTL自动过期，LRU容量淘汰，进程重启丢失

| 配置参数 | 默认值 | 说明 |
|----------|--------|------|
| `maxEntries` | 1000 | 最大条目数 |
| `cleanupInterval` | 60秒 | 过期清理间隔 |
| `defaultExptime` | 0（永不过期） | 默认过期时间（分钟） |

**Key格式**: `{sessionId}:{key}` — session级别的命名空间隔离

#### TLLongTermMemoryModule — 长期记忆

**模块名**: `"longTermMemory"`
**存储方式**: JSON文件 + 内存缓存
**特性**: 跨会话持久化，进程重启保留

| 配置参数 | 默认值 | 说明 |
|----------|--------|------|
| `storagePath` | `./data/longterm_memory` | 存储目录 |
| `maxCacheEntries` | 10000 | 内存缓存最大条目 |
| `defaultExptime` | 0（永不过期） | 默认过期时间（分钟） |

**文件**: `{storagePath}/memory_store.json`
**Key格式**: `{sessionId}:{tag}:{key}` — session+tag级别命名空间

---

## 数据POJO

### TLConversationHistory — 对话历史条目

表示一次对话中的一条消息（对应OpenAI role: system/user/assistant/tool）。

| 字段 | 类型 | 说明 |
|------|------|------|
| `role` | Role枚举 | system / user / assistant / tool |
| `content` | String | 文本内容（可null） |
| `toolCalls` | List\<TLToolCall\> | assistant的tool calls（可null） |
| `toolCallId` | String | tool结果对应的call ID |
| `name` | String | 函数名（tool消息） |
| `timestamp` | long | 创建时间戳（epoch millis） |
| `metadata` | Map | 扩展元数据 |

**快捷构造器**:
```java
new TLConversationHistory(Role.user, "你好")
new TLConversationHistory(Role.assistant, "你好！有什么可以帮助你的？")
new TLConversationHistory(Role.assistant, toolCallsList)
new TLConversationHistory("call_123", "http_request", "{\"status\":200}")
```

### TLToolCall — 工具调用

LLM返回的function/tool call数据结构。

| 字段 | 类型 | 说明 |
|------|------|------|
| `id` | String | 唯一调用ID |
| `type` | String | 类型，默认"function" |
| `functionName` | String | 函数名（映射到Skill的skillName） |
| `arguments` | Map\<String, Object\> | 函数参数 |

### TLFunctionDefinition — 函数定义

Skill转换为LLM可理解的函数schema。

| 字段 | 类型 | 说明 |
|------|------|------|
| `name` | String | 函数名 |
| `description` | String | NL描述 |
| `parameters` | Map | JSON Schema格式参数 |

**工厂方法**:
```java
TLFunctionDefinition.fromSkill(skillName, skillDescription, parameterSchema)
```

### TLMemoryEntry — 记忆条目

记忆存储的基本单元。

| 字段 | 类型 | 说明 |
|------|------|------|
| `key` | String | 唯一键 |
| `value` | Object | 存储的值 |
| `type` | String | "shortTerm" 或 "longTerm" |
| `tag` | String | 分类标签 |
| `createdAt` | long | 创建时间 |
| `expiresAt` | long | 过期时间（0=永不过期） |
| `metadata` | Map | 扩展元数据 |
| `isExpired()` | boolean | 判断是否过期 |

---

## 消息流

### 完整Chat流程

```
外部调用者
  │
  │ putMsg("aiagent", {action:"chat", sessionId:"s1", userMessage:"北京天气怎么样?"})
  ▼
┌──────────────────────────────────────────────────────────────┐
│ TLAiAgent.chat()                                             │
│                                                              │
│ ① beforeMsgTable触发 →                                      │
│    putMsg("shortTermMemory", {action:MEMORY_SEARCH,          │
│          sessionId:"s1", memoryQuery:"北京天气"})             │
│    ← 返回相关记忆                                             │
│                                                              │
│ ② 获取上下文:                                                 │
│    putMsg("aiContext", {action:CONTEXT_GETMESSAGES,          │
│          sessionId:"s1"})                                    │
│    ← [History: systemMsg, user:"你好", assistant:"你好!"]    │
│    + 新消息: user:"北京天气怎么样?"                           │
│                                                              │
│ ③ 收集Skill定义:                                              │
│    for each skill in skills:                                 │
│      putMsg(skill, {action:SKILL_GETINFO})                   │
│      → buildFunctionDefinition()                             │
│    → [{name:"http_request", description:"...", params:{}}]   │
│                                                              │
│ ④ 发送LLM:                                                    │
│    putMsg("openAiProvider", {action:LLM_COMPLETION,          │
│          messageHistory:[...],                                │
│          functionDefinitions:[http_request],                  │
│          model:"gpt-4o"})                                    │
│                                                              │
│ ⑤ Provider HTTP请求:                                          │
│    POST https://api.openai.com/v1/chat/completions           │
│    ← 响应: {tool_calls:[{name:"http_request",                │
│              args:{url:"https://api.weather.com/beijing"}}]} │
│                                                              │
│ ⑥ 执行Tool Call:                                              │
│    skill = skills.get("http_request")                        │
│    putMsg(skill, {action:SKILL_EXECUTE,                      │
│          skillInput:{url:"...", method:"GET"}})              │
│    ← {result:true, skillOutput:"{\"status\":200,...}"}      │
│                                                              │
│ ⑦ 第二次LLM请求（带tool结果）:                                 │
│    发送: messages + tool result                              │
│    ← {content:"北京今天晴，25°C..."} (无tool_calls)           │
│                                                              │
│ ⑧ 保存上下文:                                                 │
│    putMsg("aiContext", {action:CONTEXT_ADDMESSAGE, ...})     │
│                                                              │
│ ⑨ afterMsgTable触发 →                                       │
│    putMsg("longTermMemory", {action:MEMORY_STORE,            │
│          memoryValue:"用户查询过北京天气"})                    │
│                                                              │
│ ⑩ 返回结果:                                                   │
└──────────────────────────────────────────────────────────────┘
  │
  ▼
TLMsg {result:true, aiResponse:"北京今天晴，25°C...", sessionId:"s1", iterations:2}
```

### 流式Chat流程

```
外部调用者
  │ putMsg("aiagent", {action:"chatStream", sessionId, userMessage,
  │                    resultFor:"callerModule", resultAction:"onChunk"})
  ▼
TLAiAgent.chatStream()
  → 构建context + function defs
  → putMsg(provider, {action:LLM_COMPLETIONSTREAM, ...,
            resultFor:"aiagent", resultAction:"onStreamResult"})

Provider: OK HTTP异步 + SSE解析
  → 每收到一个chunk:
    putMsg("aiagent", {action:"onStreamResult",
          chunk:"今天", sessionId})

TLAiAgent.onStreamResult()
  → 转发chunk到原始调用者:
    putMsg("callerModule", {action:"onChunk", chunk:"今天"})

  → 收到streamDone:
    putMsg("callerModule", {action:"onChunk", streamDone:true,
          aiResponse:"完整文本..."})
```

### Skill注册流程

```
外部模块
  │ putMsg("aiagent", {action:"registerSkill",
  │        moduleName:"mySkill", classfile:"com.example.MySkill",
  │        params:{skillName:"my_function", skillDescription:"..."}})
  ▼
TLAiAgent.registerSkill()
  → 通过工厂创建Skill实例
  → skills.put("my_function", skillInstance)
  → modules.put("mySkill", skillInstance)
  → 返回 {result:true, skillName:"my_function"}
```

### Provider切换流程

```
外部模块
  │ putMsg("aiagent", {action:"setLlmProvider", llmProvider:"claudeProvider"})
  ▼
TLAiAgent.setLlmProvider()
  → llmProvider = getModule("claudeProvider")
  → defaultLlmProvider = "claudeProvider"
  → 返回 {result:true}
  → 后续chat自动使用新provider
```

---

## XML配置

### aiagent_config.xml

```xml
<?xml version="1.0" encoding="UTF-8" ?>
<moduleConfig>
    <!-- ===== 基础参数 ===== -->
    <params>
        <!-- 默认LLM Provider模块名 -->
        <defaultLlmProvider value="openAiProvider"/>
        <!-- tool-call最大迭代次数 -->
        <maxToolCallIterations value="10"/>
        <!-- 上下文最大历史轮次 -->
        <maxHistoryTurns value="50"/>
        <!-- Skill包名前缀（用于类路径简写） -->
        <defaultSkillPackageName value="cn.tianlong.tlobject.aiagent.skill.builtin"/>
        <!-- Memory包名前缀 -->
        <defaultMemoryPackageName value="cn.tianlong.tlobject.aiagent.memory"/>
        <!-- 默认模型 -->
        <defaultModel value="gpt-4o"/>
        <!-- 默认temperature -->
        <defaultTemperature value="0.7"/>
        <!-- 默认maxTokens -->
        <defaultMaxTokens value="4096"/>
    </params>

    <!-- ===== LLM Providers ===== -->
    <providers>
        <!-- OpenAI / 兼容Provider -->
        <provider name="openAiProvider"
                  classfile="cn.tianlong.tlobject.aiagent.provider.openai.TLOpenAiProvider"
                  statup="true"
                  apiKey="sk-your-api-key"
                  apiBaseUrl="https://api.openai.com"
                  defaultModel="gpt-4o"
                  connTimeOut="30"
                  readTimeOut="120"/>

        <!-- Claude Provider -->
        <provider name="claudeProvider"
                  classfile="cn.tianlong.tlobject.aiagent.provider.claude.TLClaudeProvider"
                  statup="false"
                  apiKey="sk-ant-your-api-key"
                  apiBaseUrl="https://api.anthropic.com"
                  defaultModel="claude-sonnet-4-6"
                  connTimeOut="30"
                  readTimeOut="120"/>
    </providers>

    <!-- ===== Skills ===== -->
    <skills>
        <skill name="httpRequestSkill"
               classfile="cn.tianlong.tlobject.aiagent.skill.builtin.TLHttpRequestSkill"
               statup="true"
               skillName="http_request"
               skillDescription="Send HTTP requests to fetch web content or call APIs. Supports GET and POST methods."/>

        <skill name="fileOperationSkill"
               classfile="cn.tianlong.tlobject.aiagent.skill.builtin.TLFileOperationSkill"
               statup="true"
               skillName="file_operation"
               skillDescription="Read and write files on the local filesystem. Operations: read, write, list, exists, delete."/>
    </skills>

    <!-- ===== Memory Stores ===== -->
    <memoryStores>
        <memoryStore name="shortTermMemory"
                     classfile="cn.tianlong.tlobject.aiagent.memory.TLShortTermMemoryModule"
                     statup="true"
                     memoryType="shortTerm"
                     defaultExptime="60"
                     maxEntries="1000"/>

        <memoryStore name="longTermMemory"
                     classfile="cn.tianlong.tlobject.aiagent.memory.TLLongTermMemoryModule"
                     statup="true"
                     memoryType="longTerm"
                     defaultExptime="0"
                     storagePath="./data/longterm_memory"/>
    </memoryStores>

    <!-- ===== AOP拦截: 记忆注入 ===== -->
    <beforeMsgTable>
        <!-- chat前自动召回短期记忆 -->
        <action name="chat">
            <msg action="recallAgentMemory" destination="aiagent"
                 paramsFromMsg="sessionId" systemArgs="usePreReturnMsg:true"/>
        </action>
    </beforeMsgTable>

    <afterMsgTable>
        <!-- chat后自动保存长期记忆 -->
        <action name="chat">
            <msg action="saveAgentMemory" destination="aiagent"
                 paramsFromMsg="sessionId;aiResponse" systemArgs="useActionReturn:true"/>
        </action>
    </afterMsgTable>

    <!-- ===== 启动初始化 ===== -->
    <initMsg>
        <msg action="listSkills" destination="aiagent"/>
    </initMsg>
</moduleConfig>
```

### moduleFactory_config.xml 中的注册

```xml
<modules>
    <!-- AI Agent核心模块 -->
    <module name="aiagent"
            classfile="cn.tianlong.tlobject.aiagent.TLAiAgent"
            configfile="conf/aiagent/aiagent_config.xml"/>

    <module name="aiContext"
            classfile="cn.tianlong.tlobject.aiagent.TLAiContext"/>

    <module name="openAiProvider"
            classfile="cn.tianlong.tlobject.aiagent.provider.openai.TLOpenAiProvider"/>

    <module name="claudeProvider"
            classfile="cn.tianlong.tlobject.aiagent.provider.claude.TLClaudeProvider"/>

    <module name="httpRequestSkill"
            classfile="cn.tianlong.tlobject.aiagent.skill.builtin.TLHttpRequestSkill"/>

    <module name="fileOperationSkill"
            classfile="cn.tianlong.tlobject.aiagent.skill.builtin.TLFileOperationSkill"/>

    <module name="shortTermMemory"
            classfile="cn.tianlong.tlobject.aiagent.memory.TLShortTermMemoryModule"/>

    <module name="longTermMemory"
            classfile="cn.tianlong.tlobject.aiagent.memory.TLLongTermMemoryModule"/>
</modules>
```

---

## 使用示例

### 示例1: 基本Chat调用

```java
// 启动工厂
TLObjectFactory factory = TLObjectFactory.getInstance("conf/aiagent", "moduleFactory_config.xml");
factory.startFactory(null, null);
factory.boot();

// 获取agent模块
TLAiAgent agent = (TLAiAgent) factory.getModule("aiagent");

// 发送chat消息
TLMsg chatMsg = new TLMsg(AGENT_CHAT)
    .setParam(AI_P_SESSIONID, "user123")
    .setParam(AI_P_USERMESSAGE, "用中文解释一下量子计算的基本原理");

TLMsg response = agent.putMsg(agent, chatMsg);

if (response.parseBoolean(RESULT, false)) {
    System.out.println("AI回复: " + response.getStringParam(AI_P_RESPONSE, ""));
    System.out.println("迭代次数: " + response.getIntParam("iterations", 0));
} else {
    System.out.println("错误: " + response.getStringParam(AI_P_RESPONSE, ""));
}
```

### 示例2: 多轮对话（带上下文）

```java
// 第一轮
TLMsg msg1 = new TLMsg(AGENT_CHAT)
    .setParam(AI_P_SESSIONID, "session_001")
    .setParam(AI_P_USERMESSAGE, "我叫张三，是一名Java开发者");
TLMsg resp1 = agent.putMsg(agent, msg1);
System.out.println(resp1.getStringParam(AI_P_RESPONSE, ""));

// 第二轮（同一个sessionId，自动携带上下文）
TLMsg msg2 = new TLMsg(AGENT_CHAT)
    .setParam(AI_P_SESSIONID, "session_001")
    .setParam(AI_P_USERMESSAGE, "我刚才说我叫什么名字？");
TLMsg resp2 = agent.putMsg(agent, msg2);
System.out.println(resp2.getStringParam(AI_P_RESPONSE, ""));
// AI会回答: "你叫张三"
```

### 示例3: Tool Call自动触发

```java
// Agent配置了httpRequestSkill后，LLM会自动调用
TLMsg msg = new TLMsg(AGENT_CHAT)
    .setParam(AI_P_SESSIONID, "demo")
    .setParam(AI_P_USERMESSAGE, "帮我获取 https://api.github.com/users/torvalds 的信息");

TLMsg response = agent.putMsg(agent, msg);
// LLM分析需要http_request → Agent自动调用TLHttpRequestSkill
// → 结果送回LLM → LLM总结响应
// 返回结构化的用户信息总结
System.out.println(response.getStringParam(AI_P_RESPONSE, ""));
```

### 示例4: 流式Chat

```java
// 创建接收流式chunks的模块...
// 流式调用
TLMsg streamMsg = new TLMsg(AGENT_CHATSTREAM)
    .setParam(AI_P_SESSIONID, "stream_demo")
    .setParam(AI_P_USERMESSAGE, "写一首关于春天的五言绝句")
    .setParam(RESULTFOR, "myModule")       // 回调目标模块
    .setParam(RESULTACTION, "onTextChunk"); // 回调动作

agent.putMsg(agent, streamMsg);

// 在myModule的checkMsgAction中处理:
// case "onTextChunk":
//   if (msg.containsParam(AI_P_CHUNK))
//       逐个输出字符: msg.getStringParam(AI_P_CHUNK, "")
//   if (msg.parseBoolean(AI_P_STREAMDONE, false))
//       获取完整文本: msg.getStringParam(AI_P_RESPONSE, "")
```

### 示例5: 运行时注册自定义Skill

```java
// 方式1: 通过类名注册
TLMsg registerMsg = new TLMsg(AGENT_REGISTERSKILL)
    .setParam(MODULENAME, "myCustomSkill")
    .setParam(MODULE_CLASSFILE, "com.example.MyCustomSkill")
    .setParam(MODULE_PARAMS, Map.of("skillName", "my_function",
                                     "skillDescription", "My custom function"));
agent.putMsg(agent, registerMsg);

// 方式2: 直接传入实例
MyCustomSkill skillInstance = new MyCustomSkill("myCustomSkill");
skillInstance.setSkillName("my_function");
skillInstance.setSkillDescription("My custom function");

TLMsg registerMsg2 = new TLMsg(AGENT_REGISTERSKILL)
    .setParam(INSTANCE, skillInstance);
agent.putMsg(agent, registerMsg2);
```

### 示例6: 管理上下文和记忆

```java
// 查看上下文
TLMsg ctxMsg = new TLMsg(AGENT_GETCONTEXT)
    .setParam(AI_P_SESSIONID, "session_001");
TLMsg ctxResp = agent.putMsg(agent, ctxMsg);
List<TLConversationHistory> history =
    (List<TLConversationHistory>) ctxResp.getListParam(AI_P_MESSAGEHISTORY, List.of());
System.out.println("历史消息数: " + history.size());

// 清除上下文
agent.putMsg(agent, new TLMsg(AGENT_CLEARCONTEXT)
    .setParam(AI_P_SESSIONID, "session_001"));

// 手动保存记忆
agent.putMsg(agent, new TLMsg(AGENT_SAVEMEMORY)
    .setParam(AI_P_SESSIONID, "user123")
    .setParam(AI_P_MEMORYKEY, "user_name")
    .setParam(AI_P_MEMORYVALUE, "张三")
    .setParam(AI_P_MEMORYTAG, "user_fact"));

// 召回记忆
agent.putMsg(agent, new TLMsg(AGENT_RECALLMEMORY)
    .setParam(AI_P_SESSIONID, "user123")
    .setParam(AI_P_MEMORYQUERY, "名字"));
```

### 示例7: 运行时切换Provider

```java
// 从OpenAI切换到Claude
agent.putMsg(agent, new TLMsg(AGENT_SETPROVIDER)
    .setParam(AI_P_PROVIDER, "claudeProvider"));

// 后续chat自动使用Claude
```

### 示例8: 异步调用

```java
// 使用框架的异步消息机制
TLMsg asyncMsg = new TLMsg(AGENT_CHAT)
    .setParam(AI_P_SESSIONID, "async_demo")
    .setParam(AI_P_USERMESSAGE, "帮我总结一下今天的新闻")
    .setWaitFlag(false);  // 异步

agent.putMsg(agent, asyncMsg);
// 立即返回，不等待LLM响应
// 可通过msgTable或beforeMsgTable配置回调处理
```

---

## 扩展开发

### 添加自定义LLM Provider

1. 继承 `TLLlmProvider`
2. 实现抽象方法：`completion()`, `completionStream()`, `listModels()`, `cancel()`, `buildRequestBody()`, `parseResponse()`, `getCompletionsPath()`
3. 在XML配置中注册

```java
public class MyCustomProvider extends TLLlmProvider {
    @Override
    protected String getCompletionsPath() { return "/v1/chat"; }

    @Override
    public String buildRequestBody(TLMsg msg, List<TLConversationHistory> messages,
                                    List<TLFunctionDefinition> tools, boolean stream) {
        // 构建自定义API的JSON请求体
    }

    @Override
    public TLMsg parseResponse(String responseBody, TLMsg originalMsg) {
        // 解析自定义API的JSON响应
    }

    @Override
    protected TLMsg completion(Object fromWho, TLMsg msg) { /* 实现 */ }
    @Override
    protected TLMsg completionStream(Object fromWho, TLMsg msg) { /* 实现 */ }
    @Override
    protected TLMsg listModels(Object fromWho, TLMsg msg) { /* 实现 */ }
    @Override
    protected TLMsg cancel(Object fromWho, TLMsg msg) { /* 实现 */ }
}
```

### 添加自定义Skill

1. 继承 `TLBaseSkill`
2. 设置 `skillName`, `skillDescription`, `parameterSchema`
3. 实现 `execute(fromWho, msg)` 方法
4. 在XML `<skills>` 中注册 或 运行时通过 `registerSkill` 注册

```java
public class MyDatabaseQuerySkill extends TLBaseSkill {
    @Override
    protected void setModuleParams() {
        super.setModuleParams();
        skillName = "database_query";
        skillDescription = "Query the database with SQL";

        parameterSchema = Map.of(
            "sql", Map.of("type", "string", "description", "SQL query", "required", true)
        );
    }

    @Override
    @SuppressWarnings("unchecked")
    protected TLMsg execute(Object fromWho, TLMsg msg) {
        Map<String, Object> input = (Map<String, Object>) msg.getMapParam(AI_P_SKILLINPUT, Map.of());
        String sql = (String) input.get("sql");

        // 执行数据库查询...
        // 可以通过消息调用database模块
        TLMsg dbMsg = createMsg().setAction("query")
            .setParam("sql", sql);
        TLMsg dbResult = putMsg("database", dbMsg);

        return createMsg()
            .setParam(RESULT, true)
            .setParam(AI_P_SKILLOUTPUT, dbResult.toString());
    }
}
```

### 添加自定义Memory Store

1. 继承 `TLBaseMemory`
2. 实现 `store()`, `retrieve()`, `search()`, `delete()`, `clearAll()`
3. 在XML `<memoryStores>` 中注册

```java
public class MyRedisMemoryModule extends TLBaseMemory {
    // 基于Redis的分布式记忆存储
    @Override protected TLMsg store(Object fromWho, TLMsg msg) { /* Redis SET */ }
    @Override protected TLMsg retrieve(Object fromWho, TLMsg msg) { /* Redis GET */ }
    @Override protected TLMsg search(Object fromWho, TLMsg msg) { /* Redis SCAN */ }
    @Override protected TLMsg delete(Object fromWho, TLMsg msg) { /* Redis DEL */ }
    @Override protected TLMsg clearAll(Object fromWho, TLMsg msg) { /* Redis FLUSHDB */ }
}
```

---

## 构建与运行
## Demo：一个可直接运行的多 Agent 应用

`demo/tlobject` 是一个**完整可运行的 AI Agent 应用**，也是理解本框架最好的入口。

它演示的不是"如何调用一次 LLM"，而是**一个应用如何组装**：一个主控 Agent 挂若干专业子 Agent
与工具，子 Agent 各自有独立的 LLM、Skill 与记忆，主控通过"描述路由"把用户请求分派下去——
**主控里没有任何类型特判代码**，加一个子 Agent 只要写一份配置。

### 一、跑起来

```bash
# 1. 首次：构建（Java 17）
mvn clean install -DskipTests

# 2. 填真实 Key（DeepSeek / OpenAI / Claude 任选）
#    编辑 conf/demo/aiagent/aiagent_master_config.xml 里的 apiKey

# 3a. 命令行交互式对话
aistart.bat

# 3b. 或者：控制台 + Web 窗口同时启动
aistart-web.bat
```

### 二、命令行界面

`aistart.bat` 启动交互式控制台，直接说话即可（请求由主控 Agent 自动分派给子 Agent）：

```
你(console_user) > 帮我写一首关于春天的诗
你(console_user) > 用 Python 算一下 1 到 100 的和
你(console_user) > 汉堡多少钱一个
```

**启动参数**：

| 参数 | 作用 |
|------|------|
| `-u <userId>` | 用指定用户身份登录（默认 `console_user`）。身份影响数据隔离目录 `data/{userId}/` 与授权角色——用户与角色存数据库 `ai_users`（`dbUserModule`）；用户不存在/禁用时不退出应用，进入「未登录」提示符，用 `/login` 重登或 `/shutdown` 停应用 |
| `-web` | 同时启动 Web 窗口（等同于 `aistart-web.bat`） |

`/quit`（`/exit`）只离开对话控制台，进程与 Web / Agent / 定时任务继续运行；`/shutdown` 停止整个应用
（两种启动方式一致）；stdin 关闭（EOF）：控制台模式等同 `/shutdown`，Web 模式只退出控制台、Web 继续运行。

**控制台命令**（输入 `/` 开头的命令，支持 Tab 补全）：

| 命令 | 作用 |
|------|------|
| `/test` | 跑 Mock Provider 驱动的确定性单元测试（无需 Key、无需网络，结果可复现） |
| `/eval` | 跑 JSON 用例评测（三类评判器 + 级联） |
| `/trace` | 查看当前会话最新一轮的**完整环节链**（用户输入 → LLM → 工具 → 最终输出） |
| `/trace llm` | 同上，附每个环节的完整 payload |
| `/trace replay <N>` | 从第 N 个环节**断点重放**后半段（结果作为新一轮）——排查"哪一步开始跑偏"的利器 |
| `/stats` | Token 统计（进程级 / 会话级 / 逐次调用明细） |
| `/sessions`、`/continue`、`/resume` | 历史会话列表 / 继续某会话 / 恢复未完成的断点 |
| `/mcp` | MCP 工具市场：搜索、安装、查看、卸载 |
| `/install`、`/uninstall`、`/reload` | Skill / 子 Agent / baseSkill 的运行时热插拔 |
| `/approve` | 审批队列交互（HITL） |
| `/param` | 查看 Agent 的实际生效参数 |
| `/stream`、`/thinking`、`/clear` | 流式开关 / 推理模式切换 / 清屏 |
| `/quit`、`/exit` | 只退出对话控制台（Web / Agent / 定时任务继续运行），回到「未登录」提示符 |
| `/login <用户ID>` | 重新登录控制台（同一用户保留当前会话；换用户开新会话并清空断点/附件） |
| `/shutdown` | 停止整个应用（Web / Agent / 定时任务），对话运行中也可强制停止 |

（运行中输入 `/help` 或 `/?` 可随时查看全部命令）

### 三、Web 界面

`aistart-web.bat` 在同一进程里再起一个 Jetty（默认 58080），浏览器打开：

```
http://localhost:58080/webui/chat.html
```

手机浏览器打开 `http://<主机>:58080/` 会自动进入移动版（`/webui/mobile.html`）；顶栏 ☀/🌙
切换深色/浅色，选择按设备记在浏览器，默认深色。

默认账号 `admin` / `tianlong`（密码都是 `123456`），存数据库表 `ai_users`（`dbUserModule`）；
Web 端口在 `moduleFactory_chat_web_config.xml` 的 `port` 属性。

| 界面能力 | 说明 |
|---------|------|
| 聊天 | SSE 流式输出、推理过程可折叠、结束行显示 Token 统计、Markdown 渲染 |
| 工具可视化 | 工具调用逐条展示；browser 的截图直接渲染成图片（双击放大） |
| 命令面板 | 上面那张命令表全部图形化（会话 / Agent / Skill / MCP / 评测 / 测试 / 追踪） |
| 审批弹框 | 危险工具触发审批时浏览器弹出对话框，**可编辑参数后再批准**，或拒绝 |
| 会话管理 | 多会话切换、继续、删除；多用户数据隔离、占用检测与定向踢下线 |
| 文件上传 | 聊天框可传文件（默认上限 50MB） |
| 断点续跑 | 会话列表里恢复未完成的 mid-loop 断点 |
| 移动端 | 手机自动进入 `/webui/mobile.html`：会话栏改左抽屉、低频功能收进「更多」、设置面板全屏、适配软键盘 |
| 深/浅主题 | 顶栏与登录页 ☀/🌙 切换，默认深色、按设备记忆；管理工作台 `manage.html` 保持深色 |

控制台与 Web 界面**共用同一个 agentService**，只是两个 UI 壳——所有命令走同一批 action。

### 四、Demo 里的 Agent 与工具

**主控 Agent**：`aiagent_master`——自己不写业务，只按 description 路由；下面这些都是它的工具。

| 子 Agent | 能力 | 用到的工具 |
|-----------|------|-----------|
| `fileAgent` | 文件读写、目录操作 | MCP filesystem + `fileOperationSkill` |
| `codeAgent` | 写代码、执行脚本、算数 | `codeExecutionSkill` + `scriptExecutionSkill`（Python/JS） |
| `priceTeam` | 询价小组：汉堡 Agent + 披萨 Agent **并行**，监理 Agent 审核汇总 | `calculate_price` 自定义 Skill |
| `poemWorkflow` | 诗歌工作流：两个不同风格的诗人**并行**创作 → 诗人评判（DAG 工作流） | 工作流节点复用 agent |
| `planTask` | 把复杂需求拆成 3-7 步可执行清单 | — |
| `dbAgent` | 数据库查询与操作 | 数据库模块 |

**主控直属 Skill**：

| Skill | 能力 |
|-------|------|
| `browser` | 浏览器自动化：打开网页、点击、填表、截图。三种形态：ephemeral / 持久化（默认） / 接管真实浏览器 |
| `desktop` | 桌面 GUI 自动化：鼠标、键盘、截屏。两版实现：Java（默认，纯 JDK Robot，零依赖）/ Python（备选，pyautogui） |
| `skillInstallerSkill` | **让 LLM 自己装 Skill**：一句话把脚本注册成新 Skill |
| `skillmd_test` | 演示：只靠一个 md 文件即成为可用 Skill |

**浏览器三种形态（browser skill）**

| 形态 | 配置 | 行为 |
|------|------|------|
| ephemeral | `userDataDir=""` | 每次回收/重启都是全新空白浏览器 |
| persistent（默认） | `userDataDir="data/browser_profile"` | Playwright 自带 Chromium，cookie/登录态落盘，回收重启不丢 |
| 接管真实浏览器 | `cdpEndpoint="http://127.0.0.1:9222"` + `cdpAutoLaunch="true"` | CDP 连系统 Chrome/Edge（专用 profile），回收只断连接、不关浏览器与标签页 |

| 参数 | 默认 | 说明 |
|------|------|------|
| `headless` | `true` | `"false"` 有头（仅 ephemeral/persistent 生效） |
| `userDataDir` | `data/browser_profile` | 持久化 profile；`""` 关闭 |
| `cdpEndpoint` | 空 | 非空即进入接管模式，如 `http://127.0.0.1:9222` |
| `cdpAutoLaunch` | `false` | 端点不通时自动拉起系统浏览器（只对专用 profile） |
| `cdpProfileDir` | `data/browser_agent_profile` | 专用 profile（自动拉起/手动启动共用此路径） |
| `browserExe` | 空=自动探测 | 系统浏览器路径（Chrome → Edge），仅自动拉起时生效 |
| `maxTextChars` | `30000` | 单次返回的页面正文上限（0=不限），超限截断并注明 |

**人工登录工作流（推荐姿势）**

1. 配置 `cdpEndpoint="http://127.0.0.1:9222"` + `cdpAutoLaunch="true"` 后**重启应用**——
   浏览器没开时 agent 会在首次调用时自动拉起（专用 profile）。也可以手动先起浏览器：
   ```bat
   "C:\Program Files\Google\Chrome\Application\chrome.exe" ^
     --remote-debugging-port=9222 --user-data-dir=data/browser_agent_profile
   ```
   （把 Chrome 路径换成你机器上的实际路径；Edge 同理。）
2. 让 agent 打开目标站点——页面出现在你的浏览器窗口里，**你在窗口里完成登录**（可以先让 agent 的回合结束，登录完说"好了"再继续）
3. 之后 agent 一直用同一个浏览器干活；浏览器关掉会被自动拉起，登录态在 profile 里

> 注意：**不要指向你的日常 profile**——Chrome/Edge 136+ 对默认 profile 路径直接禁用
> `--remote-debugging-port`（进程正常起、端口永不开）。要"零登录成本"就在**专用 profile** 里
> 人工登录一次，登录态会持久保存。

**前置条件**：①② 需要 `pip install playwright` + `playwright install chromium`；③ 仍需 playwright 包（不需要自带 Chromium）。

**两个 profile 不是一回事**：`data/browser_profile`（形态②，Playwright 自带 Chromium）与 `data/browser_agent_profile`（形态③，系统 Chrome/Edge）——在形态③窗口里登录**不会**让形态②登录。

**注意**：
- 同一 profile 目录不能被两个进程同时使用（Chrome 单实例）。**并发跑两台 `aistart*.bat`（或 web 实例）共用同一 `data/browser_profile` 会直接启动失败**——多实例场景给每个实例配不同 `userDataDir`。`/reload` 会新建 skill 实例但不杀旧常驻进程（旧进程最多存活 `idleTimeoutSeconds`），窗口期内同样会撞 profile。
- **形态参数只在进程（重）启动时生效**：改了 `cdpEndpoint`/`userDataDir` 后必须**重启应用**——空闲回收只杀进程，**不会重读 XML**。
- **相对路径的锚点**：`data/...` 按 **JVM 启动目录**解析——请从仓库根启动应用；手动起浏览器时 `--user-data-dir` 也要指向同一个 profile，否则会分裂成两个 profile（标签页认领失效、自动拉起另开一个）。
- **端口与 profile 是耦合的**：你手动起的浏览器的调试端口与 profile 路径必须与 agent 配置里的 `cdpEndpoint`/`cdpProfileDir` 对得上，否则 agent 会在"另一个 profile"上再自动拉起一个浏览器。
- ② 有头模式下若人在登录，`idleTimeoutSeconds`（默认 300s）空闲回收会关掉窗口——人工登录请走第三种形态，或把 `idleTimeoutSeconds` 设为 `0`。
- **空闲回收语义（两种形态不同）**：② 回收=关浏览器进程（页面状态丢，登录态在 profile 里不丢）；③ 回收=**只断开 python 连接，你的浏览器和标签页原样保留**（登录态同样不丢）。默认 300s 无调用即回收，回收后下次调用自动重启（②）或重连并认领标签页（③）。
- **自愈**：浏览器被关/你的标签页被关，下一次调用会自动重连、重开或重新拉起（③，含你手动关掉 agent 标签页的情况——同一调用内就会重试一次）；agent **永远不会**关闭你的浏览器和其它标签页。
- **多个 browser 调用是串行的**（单线程 serve + 单浏览器）：一轮里并发发起两个 browser 工具调用时，后一个会排队等待。
- 想看当前生效形态：把 loglevel 调到 debug，**第一次 browser 调用时**（懒启动，非应用启动时）会打出形态日志一行（含生效的绝对路径）——Python 版是 `Browser mode=...`，Java 版是 `Browser(java) mode=...`。

**安全提示**：profile 目录（`data/browser_profile` / `data/browser_agent_profile`）存着已登录的 cookie/session，属敏感数据；调试端口（9222）无鉴权，本机任意进程都能连上驱动这个已登录的浏览器——不用时请关闭 agent 浏览器，**绝不要把这个端口暴露到 localhost 之外**。profile 是**按应用实例**而非按用户隔离的：web 端多会话共用同一个已登录浏览器，多租户部署不要直接启用。

**实现两版（Python / Java），一行切换**

| | Python（默认） | Java |
|--|--|--|
| 引擎 | `browser_agent.py` 子进程 + 本地 HTTP（Playwright Python） | `TLBrowserJavaSkill` 进程内（Playwright Java） |
| 前置 | `pip install playwright` + `playwright install chromium` | Maven 依赖（构建期拉 ~194MB driver-bundle）；首次运行自动下载浏览器 |
| 切换 | `sameClassAs="browserSkill"` ↔ `"browserJavaSkill"`，参数同名共用，改一行即可来回切 | 同左 |

Java 版注意事项：
- 首次运行 `Playwright.create()` 会安装**全部浏览器**（chromium + firefox + webkit，约 500MB），驱动内置 **10 分钟下载硬超时**；国内慢网建议先手动预装（`PLAYWRIGHT_DOWNLOAD_HOST=https://cdn.npmmirror.com/binaries/playwright` 配驱动 CLI `install`）——否则可能在下载中途失败。运行机器需要能写入 `%USERPROFILE%\AppData\Local\ms-playwright`。
- 只想装 chromium、不想下满 ~500MB：设 `PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1`（驱动认这个环境变量），再自行 `playwright install chromium`（或经驱动 CLI 预装）。Java/Node 驱动同样生效。
- 命令行启动（bat）需把 **Playwright 的 5 个 jar**（playwright / driver / driver-bundle / jspecify / opentest4j）**和模块自身的 `aiagent/browser-java/target/classes`** 都加进 classpath——两者缺一不可（只加 jar 缺模块目录，`TLBrowserJavaSkill` 类都找不到；只加模块目录缺 jar，引擎构造抛 `NoClassDefFoundError`，工具会回报 `ok:false` 并提示检查 classpath）。本仓库 `aistart*.bat` 两者都已加。
- **形态与 profile 参数是首次调用时的快照**：改参数后 `/reload` 会新建 skill 实例（新引擎）；旧引擎的空闲回收与 Python 版一致——浏览器与 driver 一起释放，被 `/reload` 换掉的旧引擎最迟一个 `idleTimeoutSeconds` 后自愈回收。
- 每个 agent 各自实例化 skill（两个引擎）；都用默认 profile 时会撞 Chrome 单实例锁（与②同款约束）。
- Java 版忽略 Python 专属参数 `interpreter` / `scriptsDir` / `port`。
- **已知跨版本差异**（语义等价，不改变模型行为）：
  - 长页面截断说明文案不同：Java 引擎版为 `…[页面正文超过 N 字符已截断；如需完整内容请分段提取]`；Python 壳版为 `…[页面正文过长，已截断保留前 N 字符；如需完整内容请用 extract 指定局部范围]`。

**桌面自动化两版（desktop skill），一行切换**

| | Java（默认） | Python（备选） |
|--|--|--|
| 引擎 | `TLDesktopJavaSkill` 进程内（纯 JDK `java.awt.Robot`，零外部依赖，无子进程） | `desktop_agent.py` 子进程（pyautogui + mss） |
| 前置 | 无（JDK 自带；不需要 pip、JNA 或任何额外 jar） | `pip install pyautogui mss` |
| 切换 | `sameClassAs="desktopJavaSkill"`（当前 demo 配置） | 回退 Python 版：`sameClassAs="scriptExecutionSkill"` + `interpreter="python"` + `allowedScriptDir="skills/desktop/scripts"` |

**动作集**（前 6 个与 Python 版对齐，后 6 个为 Java 版补足）：

| 动作 | 说明 |
|------|------|
| `screenshot` | 截屏（可带区域 `x`/`y`/`width`/`height`），返回 base64 PNG 与屏幕尺寸 |
| `click` | 单击（可指定 `button`：left / right / middle） |
| `type` | 键盘输入——**仅 ASCII** |
| `move` | 移动鼠标 |
| `scroll` | 滚轮（正=上滚，负=下滚） |
| `get_screen_size` | 屏幕尺寸（截图与点按共用的坐标体系） |
| `double_click` | 双击 |
| `drag` | 拖拽 `x1,y1` → `x2,y2`（可选 `duration` 毫秒） |
| `key` | 组合键：`enter` / `ctrl+c` / `alt+tab` |
| `wait` | 等待 `ms` 毫秒 |
| `get_mouse_position` | 当前鼠标位置 |
| `paste` | 剪贴板粘贴（Ctrl+V）——**中文/非 ASCII 输入的正解** |

**配置参数**：`maxShotHeight`（默认 1080；截图超高按比例缩小，控制 base64 体量，0=不限）。

Java 版注意事项：
- **中文输入用 `paste`**：`type` 受 Robot 键码映射所限只能打 ASCII，含中文/非 ASCII 的文本会被拒绝并提示改用 `paste`（写系统剪贴板后按 Ctrl+V），任意 Unicode 可用。
- **DPI 处理（明确报错，不误导）**：启动时双信号检测（AWT 变换缩放 + 截图尺寸交叉验证）——系统缩放 >100% 且 JVM 非 DPI 感知时，点按/输入类动作（`move` / `click` / `double_click` / `drag` / `scroll` / `type` / `key` / `paste`）会被**拒绝**并提示修复（避免拿错位坐标误操作桌面）；`screenshot` / `get_screen_size` / `get_mouse_position` 仍可用。修复=把系统显示缩放调为 100%。
- **零依赖**：模块 pom 只依赖 `tlobject-aiagent-common`（截图/键鼠全部走 JDK 自带 `Robot`，对比 Python 版需 `pip install pyautogui mss`）；手工 classpath 只需加 `aiagent/desktop-java/target/classes` 一个目录（无额外 jar）。
- **用法**：先 `screenshot` 看屏，再按截图上的**像素坐标** `click` / `drag`；首次调用时懒启动，日志打出 `Desktop(java) engine started: …`。

内置 Skill（`http_request` / `file_operation` / `code_execution`）各子 Agent 按需挂载；
demo 自己写的 Skill 在 `demo/tlobject/.../skills/` 下（`calculate_price`、`demo_echo` 等）。

### 五、配置怎么组织

```
conf/demo/aiagent/
├── moduleFactory_chat_config.xml     # 工厂：include 框架基础配置 + 声明应用级模块
│                                     #   agentService / chatConsole / 认证 / 输出过滤…
├── aiagent_master_config.xml         # 主 Agent：<agents> 子 Agent 名单 + <skills> 工具清单
│                                     #   + providers（模型与 Key）+ msgTools（消息工具）
├── aiagent_config.xml                # Agent 模块的类级默认参数
├── fileAgent_config.xml              # 每个子 Agent 一份：自己的 providers / skills / agents
├── codeAgent_config.xml
├── priceTeam_config.xml              # 组：<agents> 名单（支持 role="supervisor" 监理）
├── poemWorkflow_config.xml           # 工作流：表达式 DSL 定义 DAG
├── auth_config.xml                   # 授权：策略（guest/member/admin）+ 模块级规则
├── approvalGate_config.xml           # HITL 审批：按工具函数名配规则
├── sessionManager_config.xml         # 会话存储（文件版 / 数据库版二选一）
├── md/                               # Agent 的人设与职责（frontmatter + 正文即 systemPrompt）
└── skills/                           # 带脚本的 Skill（browser / desktop）
```

要点：

- **一个 Agent 一个 `{name}_config.xml`**，自成一体（自己的 LLM、工具、会话策略），互不干扰
- **Agent 的人设写在 md 里**（`md/fileAgent.md` 等），框架自动加载；md 正文即 system prompt，
  显式写在配置里的 `systemMessage` 优先
- **加一个子 Agent = 写一份配置 + 在主控的 `<agents>` 里加一行**，不需要改任何 Java 代码

### 六、建议的上手顺序

1. `mvn clean install -DskipTests` → `aistart.bat` → 随便聊两句，感受"描述路由"
2. 控制台敲 `/test`——先用 Mock 把框架跑通（不花钱、不需要 Key，结果确定）
3. 打开 `aiagent_master_config.xml`，把 `fileAgent` 的 description 改一下再重启，看路由怎么变
4. 复制一份 `fileAgent_config.xml` 改成自己的 Agent，在主控 `<agents>` 里加一行
5. `/trace` 看一轮请求走了哪些环节，`/trace replay` 从中间某环节重放
6. `aistart-web.bat` 用 Web 界面跑一遍，体验工具可视化与审批弹框

---



```bash
# 构建整个AI Agent模块
mvn clean install -pl aiagent -am -DskipTests

# 仅构建common模块
mvn clean install -pl aiagent/common -am -DskipTests

# 运行Demo（需先创建demo配置）
mvn exec:java -pl demo/tlobject \
  -Dexec.mainClass="cn.tianlong.java.demo.aiagent.AiAgentDemo"
```

---

## 类关系总览

```
TLParamString (核心常量接口)
  └── TLAiAgentParamString (AI常量接口)
        ├── TLAiAgent (主控编排器)     extends TLBaseModule
        │     └── myConfig (XML解析)   extends TLModuleConfig
        ├── TLAiContext (上下文管理)   extends TLBaseModule
        ├── TLLlmProvider (抽象Provider) extends TLBaseModule
        │     ├── TLOpenAiProvider     extends TLLlmProvider
        │     │     └── StreamCallback (SSE解析)
        │     └── TLClaudeProvider     extends TLLlmProvider
        │           └── ClaudeStreamCallback (SSE解析)
        ├── TLBaseSkill (抽象Skill)    extends TLBaseModule
        │     ├── TLHttpRequestSkill   extends TLBaseSkill
        │     ├── TLFileOperationSkill extends TLBaseSkill
        │     └── TLCodeExecutionSkill extends TLBaseSkill
        └── TLBaseMemory (抽象记忆)    extends TLBaseModule
              ├── TLShortTermMemoryModule extends TLBaseMemory
              └── TLLongTermMemoryModule  extends TLBaseMemory

数据POJO (implements Serializable):
  TLConversationHistory, TLToolCall, TLFunctionDefinition, TLMemoryEntry
```

---

## 新功能模块

以下模块在核心框架之上扩展，均为消息驱动、控制台有对应命令。

### MCP 市场与工具集成

**包**: `cn.tianlong.tlobject.aiagent.mcp` — `TLMcpRegistry`、`TLMcpAgent`、MCP 客户端

MCP（Model Context Protocol）工具包市场：将外部 MCP 服务器安装为子 Agent，LLM 通过 `delegate_to_*` 委托调用。

**控制台命令**:

| 命令 | 说明 |
|------|------|
| `/mcp search [keyword]` | 搜索 MCP 服务器（空参数列出全部精选，精选索引 + npm 在线搜索） |
| `/mcp info <package>` | 查看包详情（功能、工具列表、主页） |
| `/mcp install <package> [name] [--args ...]` | 安装为子 Agent（自动命名，运行时检测） |
| `/mcp list` | 列出已安装的 MCP Agent 及状态 |
| `/mcp remove <name>` | 卸载 MCP Agent |

**组件**:
- `TLMcpRegistry` — 精选索引（内置）+ npm 在线搜索，数据查询层
- `TLMcpAgent` — MCP 桥接 Agent（无 LLM）：连接 MCP 服务器，自动发现 tools → 展开为 N 个 function defs，供 master 委托

### Evals 评测体系

**包**: `cn.tianlong.tlobject.aiagent.evals` — `TLEvalsModule`

框架级自动化评测：JSON 用例 + 报告，三类 Judge（精确匹配 / LLM 裁判 / 约束检查）。

**控制台命令**:

| 命令 | 说明 |
|------|------|
| `/eval suite` | 运行全部评测用例 |
| `/eval list` | 列出可用用例 |
| `/eval quick` | 快速自检 |
| `/eval run <id>` | 运行指定用例 |
| `/eval cascade [agent]` | 级联评测（多目标多调用模式） |

`TLAgentService.doEval` 只做路由 + 结果汇总格式化，评测逻辑全部在 evals 模块内。

**报告**：每次运行产出两份——`eval_report_*.json`（机器读，供基线对比）与同名 `.md`（人读：结论 + 结果表 + 回归/改善 + 失败详情）。控制台打摘要，webui 直接渲染正文。

**基线对比（回归检测）**：每次运行与上一次报告按 `caseId` 对比，直接报出**回归**（上次过、这次挂）与**改善**——回答"这条是这次改挂的，还是上次就挂着"。找不到基准、或基准的目标 Agent 不一致时显式标 `baselineFound=false`，**不当成"无回归"**（"没得比"和"比过了没回归"是两回事）。

**门禁（gate）**：可选的机器判定，回答"这次能不能上"。在 `evals_config.xml` 里配：

```xml
<gatePassRate value="0.9"/>        <!-- 通过率阈值；0 = 不启用 -->
<gateMaxRegressions value="0"/>    <!-- 允许的回归数上限；<0 = 不检查 -->
```

判定 = 通过率达标 **且** 回归数未超限；`metadata.stability != "stable"` 的用例不计入任何一边（一条时好时坏的用例会让门禁随机变红，久了就没人看它了）。结果以 `gatePassed` / `gateEnabled` / `gateFailures` 返回，控制台多打一行门禁结论，**不改 `RESULT` 语义**。

> 门禁是**判定信号，不是运行时闸门**——它不拦任何 agent 调用，只给人和脚本一个明确的"通过/不通过"。真正扣扳机的是使用它的人（或在脚本里判断退出码）。

**无控制台入口**：`demo` 模块的 `EvalGateCli` —— 先跑测试层（mock、免费），过了再跑评测层，用退出码表达结果（`0`=通过 / `1`=门禁不通过 / `2`=启动或执行出错），便于写进脚本或挂计划任务。

> 详见 `aiagent/common/src/main/java/cn/tianlong/tlobject/aiagent/evals/README.md`（含用例格式、判据写法、常见坑）。

### 单元测试 /test

**包**: `cn.tianlong.tlobject.aiagent.test` — `TLAgentTestModule`、`TLMockProvider`、`TLEchoSkill`、`TLSleepSkill`

确定性单元测试（Mock Provider 驱动，零网络、结果可重复）。覆盖 doChat 主循环、多轮对话、单/并行 Tool、超时、流式、取消、批次超时、会话恢复、流式异常、意图缓存 **11 个场景**。

**控制台命令**（chat 应用配置好测试模块后可用）:

| 命令 | 说明 |
|------|------|
| `/test` | 运行全部测试（11 内置场景 + 自定义用例） |
| `/test list` | 列出可用测试用例 |
| `/test <用例名>` | 运行单个场景（如 `/test basicChat`） |

**测试报告**：运行结束产出 `test_report_*.{json,md}` 到 `data/aitest/reports/`，格式与评测报告同源，并同样与上一份按用例对比出回归/改善。失败时上层报的是"`11/12 通过（1 个未通过：11-意图缓存）`"而不是一句"未知错误"。

**chat 应用接入要点**（`conf/demo/aiagent/`）:
- 测试目标为**独立 `aiagent` 实例**（`aiagent_config.xml`），与主控 `aiagent_master` 完全隔离：测试切 mockProvider 不影响真实对话，会话走文件版 sessionManager，不污染 `/sessions`
- `agentTestModule_config.xml` 的 `caseFile` 指向 `agentTest_cases.xml`（XML 配置驱动的自定义用例）
- 两 demo 配置目录（`conf/demo/aiagent/` 与 `conf/demo/aitest/`）互相独立，仅共享 `conf/tlobject/` 公共层

### HITL 人工审批

**包**: `cn.tianlong.tlobject.aiagent.approval` — `TLApprovalModule`（approvalGate）、`TLApprovalRequest`、`ConsoleReviewer`、`IApprovalReviewer`

高风险工具操作需人工批准后才执行。

**规则配置**（`approvalGate_config.xml`，全局单例）:
```xml
<!-- 键是 LLM 函数名（如 file_operation），不是模块名（fileOperationSkill）！
     tool:op → 该工具的指定操作需审批；tool → 全部操作需审批 -->
<approvalRules value="file_operation:delete, file_operation:write"/>
```

**启用方式**: 各 Agent 在自身 config 中设 `<approvalModule value="approvalGate"/>`（fileAgent/codeAgent 已启用；master 不启用——审批下沉到执行敏感操作的子 Agent）。

**控制台交互**: 审批框经 `msgBus` 发布（topic `approvalEvent`），控制台启动时 `registBus` 订阅并自行渲染，审批模块与控制台零直接依赖。命令：

```
/approve approve:ID        批准（仅本次）
/approve round:ID          批准，且本轮内同"规则+操作"免审
/approve session:ID        批准，且本会话内同"规则+操作"免审
/approve reject:ID:原因     拒绝
/auto on|off               自动运行：本会话内所有工具调用免审批（= 通配授权；不带参数查看状态）
/permissions               查看本会话授权列表
/permissions -a            查看全部会话的授权列表
/permissions revoke <规则>[:操作] [-s 会话]   撤销授权（缺省操作 = 该规则全部操作）
/permissions grant <规则>[:操作]    预授权：不弹框直接写入本会话授权表
/permissions clear         清空本会话全部授权
```

- 授权粒度 = **规则 + 操作**：按 `session:ID` 批准 `file_operation:write` 后，同会话同类写入不再弹框，但同规则的 `delete` 仍需审批
- `round`/`session` 档位不支持在批准时修改参数（授权只记规则+操作），只批准本次可用 `approve:ID[:jsonArgs]`
- 开启「自动运行」（本会话存在通配授权）时提示符显示 `[自动]` 前缀；`revoke`/`grant`/`clear` 等变更操作会复位该标记（服务端为唯一事实源，`/permissions` 或 `/auto` 可重新查看）

**拒绝语义（重要）**:
- 拒绝是**结构化标志**沿委托链逐级传播（`doChat` 返回 `rejected`/`rejectReason` 参数 → `ToolExecutor` 识别子模块拒绝 → 父 agent 回滚并停止循环），不依赖 LLM 读懂文案
- **会话级拒绝记忆**：同会话内（工具+参数）被拒绝后再次请求直接返回拒绝，不再重复弹框；换会话或换参数正常审批

### 会话管理与断点恢复

- `TLSessionManager` — 文件版（JSONL 增量存储，`data/{userId}/` 隔离）
- `TLDatabaseSessionManager` — 数据库版（ai_sessions + ai_session_rounds 双表）
- **断点续传**: Agent 侧 `enableCheckpoint=true` 通知 + SessionManager 落盘；mid-loop 中断后控制台 `⚠ 提示 /resume`

**控制台命令**:

| 命令 | 说明 |
|------|------|
| `/sessions` | 列出所有历史会话 |
| `/continue [id]` | 继续历史会话（不带 id 恢复最近） |
| `/resume` | 恢复未完成的 mid-loop 断点会话 |

### 数据库用户模块（aiagent/user-java）

- `TLUserModule`（工厂名 `dbUserModule`，`singleton="true"`，实例直接写 `classfile` + `necessary="yes"`）
- 表 `ai_users`，由 `database_config.xml` 声明（SQLite 活动 / MySQL 备选）
- 空表种子：`admin/123456`、`tianlong/123456`、`console_user`（无密码）、`dongq`/`xiaoming`（控制台身份）
- Web：登录/注册/个人资料/头像；管理页「用户管理」（admin 角色）
- PBKDF2 密码、多角色 + group、状态/最后登录、管理员保护、审计日志
- CSRF：同源 `Origin`/`Referer` + 会话 `X-CSRF-Token`（脚本需从 `/api/login` 或 `/api/session` 取 token）；会话 Cookie `HttpOnly; SameSite=Lax`
- 控制台 `-u`：免密但校验用户存在/启用（失败退出码 1）；`-web` 模式下无效控制台用户仅跳过控制台
- 自测：`TLUserModuleSelfTest`（80 项）

### Web 交互窗口（aiagent/webui）

`AIStart -web`（或 `aistart-web.bat`）同进程同时启动控制台与 Web 窗口：
浏览器打开 `http://localhost:58080/webui/chat.html`（端口在 `moduleFactory_chat_web_config.xml` 的 jettyServer 参数修改）。

- 登录：数据库用户表 `ai_users`（`dbUserModule`）；demo 默认 admin/tianlong（密码 123456），`console_user` 无密码不能网页登录
- 聊天：流式（fetch-SSE）/非流式，推理过程可折叠，结束行显示 token 统计
- 命令面板（图形化，全部经 agentService 现有 action）：
  - 会话：列表/继续/切换/清除/断点恢复
  - Agent/Skill：列表、/param 参数查看、安装（skill/agent/baseSkill）、卸载、重载
  - MCP 市场：search/info/install/list/remove
  - 评测：suite/list/quick/run/cascade；测试：list/全部/单用例
  - 追踪：/trace、/stats、/stats all、/stats agent
- 审批：审批请求经 SSE 推送到浏览器弹框——「批准」/「✓ 本轮不再问」/「✓ 本会话不再问」三档，可编辑参数后批准；顶栏 🔒 自动运行开关（本会话全部免审批）+ 🛡 授权面板（查看/撤销/清空本会话授权）
- 用户隔离：登录身份透传 agentService，data/{uid}/ 会话与记忆按用户隔离
- 移动端：`mobile.html` + `mobile.css` + `mobile.js`，与 `chat.html` 同构 DOM 并复用同一份 `app.js`；
  会话栏改左抽屉、低频顶栏按钮收进「更多」底部弹层、设置/调试面板全屏，`visualViewport` 适配软键盘。
  手机访问 `/webui/chat.html` 时按 UA 自动跳 `/webui/mobile.html`（保留 query/hash）；
  `localStorage.tlweb_view='desktop'` 可强制电脑版（左上角出现「手机版」返回入口），移动版「更多」
  与登录页也有「电脑版」入口。不带 `Mobile` 标记的 Android 平板与 iPad 留在电脑版。
- 深浅主题：`style.css` 全色板 CSS 变量化（暗色值不变），`html[data-theme="light"]` 覆盖；`theme.js`
  在 head 同步读 `localStorage.tlweb_theme` 防首帧闪烁；顶栏与登录页 ☀/🌙 切换，默认深色、按设备记忆；
  `manage.html` 保持深色。
- 静态文件：`mobile.html`/`mobile.css`/`mobile.js`/`theme.js` 与 `chat.html`/`style.css` 同目录
  `{configDir}/webui/`；新增弹框/元素时 `chat.html` 与 `mobile.html` 的 DOM/ID 要同步
  （`smoke/webui_mobile_check.py` 有结构漂移断言）。冒烟：`python smoke/webui_theme_check.py`（37）/
  `python smoke/webui_mobile_check.py`（32）
- 实现：TLWebChatModule（业务，API 经 TLServletDispatch + urlMap 路由）+ servletutils 的通用 `TLStaticFileServlet`
  （仅 `/` 重定向与 `/webui/*` 静态资源，TLJettyServer extraServlets 挂载；`extraServlets` 支持 `path=类名?k=v&k2=v2` 传 init 参数）
- 静态页属于应用：放各 app 自己的配置目录 `{configDir}/webui/`。demo 源目录是
  `demo/tlobject/src/main/resources/conf/demo/aiagent/webui/`，运行期实际读
  `demo/tlobject/target/classes/conf/demo/aiagent/webui/`（改源文件需 `process-resources`/`compile`；
  改 target 副本因每请求实时读盘 + no-cache，刷新即生效）

### 后台任务与多会话并行

**后台任务**（`kind=background`）让长任务不阻塞对话：创建即异步执行，主会话可继续聊天，
完成后结果自动回到发起会话。与定时任务共用同一套记录与执行引擎（`schedule_task` 技能，
持久化 `data/<userId>/scheduled_tasks/<ownerAgent>.json`）。
（应用重启时，上次退出仍在跑的 background 任务会被标记为"已中断"并通知，不会残留显示"运行中"。）

- **LLM 用法**：直接说"后台分析一下XX"（"这个太久了，放后台跑"），LLM 会调用
  `schedule_task` 并带 `kind=background` 参数；任务在独立执行会话 `task_*` 中运行，
  不占用当前对话轮次。
- **UI 用法**：
  - 输入框旁"后台执行"开关：打开后发送的消息直接作为后台任务执行，输入框立即释放
  - 任务卡片：点开可看实时过程（流式输出/工具调用），可随时停止
  - 左侧会话栏：● = 运行中（本地忙或有服务端 running 计数），○ = 有未读；切换会话不打断后台流
- **结果去向**：发起会话空闲 → 直接注入对话流；发起会话忙（有轮次在跑）→ 轮末自动补一条
  结果消息；浏览器已关闭 / 用户离线 → 进消息箱（下次登录提示）。运行中可用控制台 `/tasks`
  查看与停止（web 端也有任务浮层）。
- **上限配置**：每用户同时运行的后台任务数由技能参数 `maxConcurrentTasks` 控制（默认 3），
  超限创建返回结构化拒绝；`taskStaleMinutes`（默认 30）为运行超时看门狗，超时强制收尾。

### 工作流编排与字段级合并（TLAgentWorkflow）

**工作流**用 DAG 描述多 Agent 流水线：每个节点都有 `<modules>` 里的具体模块声明
（Agent / 合并 `mergeNode` / 审批 `approvalNode`），边声明依赖，引擎自动推导执行顺序。
节点/边来源优先级从高到低：

```
msg.expression > msg.nodes/edges > workflow <expression> > workflow <nodes>/<edges>
```

表达式是最常用的入口，比手写 nodes/edges 简洁；图定义放在顶层 `<workflow>` 块：

```xml
<modules>
    <module name="poetA" sameClassAs="aiagent" .../>
    <module name="poetB" sameClassAs="aiagent" .../>
    <module name="poetc" sameClassAs="aiagent" .../>
    <module name="mergedPoems" sameClassAs="mergeNode"/>   <!-- 合并点 -->
</modules>

<workflow>
    <expression value="(poetA &amp;&amp; poetB) as mergedPoems -> poetc"/>
</workflow>
```

> `mergeNode` / `approvalNode` 是具体的内置控制节点模块类（已注册别名），但不执行 Agent/不调 LLM：宿主在初始化前按模块类型把同名节点标成 JOIN/APPROVAL；引擎执行到控制节点时调用模块的 `merge`/`evaluate` 动作（合并与审批判定在模块里实现），暂停/快照等图语义仍由引擎负责。
> 表达式里每个 id 都应有 `<modules>` 声明，与普通节点保持一致。

| 语法 | 含义 |
|------|------|
| `A && B` | 并行：A、B 都跑，全部完成后继续（自动生成汇聚节点） |
| `A \|\| B` | 回退：A 失败才跑 B |
| `A -> B` | 顺序：B 等 A 完成，且 A 的产出正文并入 B 的提示词 |
| `if (A.score > 0.5) B else C` | 值分支 |
| `(A && B) as mergedPoems` | 给汇聚点命名；在 `<modules>` 用 `sameClassAs="mergeNode"` 声明策略（见下） |

> **没有循环**：引擎是纯无环 DAG（拓扑排序 + 入度计数都建立在无环前提上，回边会让
> "节点只执行一次"的完成集合、活入边计数、累积式状态合并全部失效）。迭代需求由
> **其他层**承担：agent 内部的 ReAct 循环（工具调用反复进行直到不再需要）、
> 组的 supervisor 打回重跑、节点的 `onFailure="retry"`。节点 `type` 写错（如 `loop`）
> 会告警并跳过该节点，不会静默退化成普通 agent 节点。

#### 一个节点的结果分三条通道

理解这点才能理解 merge 能改什么、不能改什么：

| 通道 | 内容 | 谁在管 | 何时跑 |
|------|------|--------|--------|
| ① args 字段合并 | `issues` / `score` 等**逐字段** | **可配的 Reducer** | 每次进节点 |
| ② `upstreamResponses` | `【节点名】\n正文` 列表 | 框架固定逻辑 | 每次进节点 |
| ③ 最终汇总 `AI_P_RESPONSE` | 重新扫全部节点产出拼接 | 框架固定逻辑 | 工作流收尾一次 |

**m1 之类的汇聚点每次都会跑 ②**——两个上游的正文都收进 `upstreamResponses`，带 `【节点名】`
前缀区分来源，下游节点把它们拼成 `userMessage`。这是框架硬编码的，与是否配置 Reducer 无关。
poetA/poetB 这类**普通 agent 只产出 `aiResponse`**，所以它们的结果实际走的是 ② 这条通道。

#### 字段级合并（mergeFields）：改的是通道 ①

多个上游产出**同名参数**时（如两个检查节点各自返回 `issues`），通道 ① 默认是覆盖——
后面的把前面的盖掉。合并点声明为 mergeNode 控制模块并配 `mergeFields` 即可累加：

```xml
<modules>
    <module name="mergedPoems" sameClassAs="mergeNode"
            mergeFields="issues:append, score:min"/>
</modules>
<workflow>
    <expression value="(poetA &amp;&amp; poetB) as mergedPoems -> poetc"/>
</workflow>
```

格式 `mergeFields="字段:策略(, 字段:策略)*"`；合并点即 `as` 起的名字，或静态 join 节点 id。
两种模式都必须有对应的 `<module sameClassAs="mergeNode" .../>` 声明：

| 模式 | 合并点怎么来 | 怎么指认 |
|------|-------------|---------|
| 表达式 | `&&` / `\|\|` / `if` 自动生成 | `(A && B) as mergedPoems` → 声明 `mergedPoems` 的 mergeNode 模块 |
| 静态节点 | 手写 `<node id="merge" type="join"/>` | 声明 `merge` 的 mergeNode 模块（id 即名字） |

静态节点模式不需要 `as`；不声明 mergeNode 模块时走默认合并，不存在"起了名却没配"的告警。

| 策略 | 行为 |
|------|------|
| `lastWriteWins` / `last` / `overwrite` | 后写赢（默认） |
| `append` | 列表追加（单值作为元素加入） |
| `min` / `max` / `sum` | 数值归并，**兼容字符串数字**，脏值忽略不抛异常 |
| `or` / `and` | 布尔归并 |
| `mapMerge` | Map 浅合并 |
| `setUnion` | 去重并集 |
| `adaptive` | 类型自适应（默认）：List/Set 追加，其余覆盖 |

> `append` **一定产出 List**（单值会被包成单元素列表）——它只在上游≥2 个时被调用，
> 所以不会出现"本来单上游却被包成列表"的情况。

**自定义策略**：内置的十个不够用时，实现 `TLStateReducer` 接口，写全限定类名即可
（须 public、有无参构造、无状态）：

```java
public class LongestReducer implements TLStateReducer {
    @Override
    public Object reduce(Object existing, Object incoming) {
        String a = existing != null ? existing.toString() : "";
        String b = incoming != null ? incoming.toString() : "";
        return a.length() >= b.length() ? a : b;      // 取更长的那个
    }
}
```

```xml
<module name="mergedPoems" sameClassAs="mergeNode"
        mergeFields="issues:cn.your.pkg.LongestReducer"/>
```

判定规则：含 `.` 的配置值当类名加载，不含的按内置策略名解析——所以把 `append`
拼成 `appendd` 仍会提示可用内置名，不会被误当成类名。

**未声明的字段走默认（adaptive）**：列表类追加不丢数据，标量仍覆盖（与改造前一致）。

#### 审批节点（approvalNode）

审批点同样是 `<modules>` 里的具体控制模块（`approvalNode`），`message` 显示在审批弹框：

```xml
<modules>
    <module name="confirmSummary" sameClassAs="approvalNode"
            message="确认生成总结？"/>
</modules>
<workflow>
    <expression value="(poetA &amp;&amp; poetB) as mergedPoems -> confirmSummary -> poetc"/>
</workflow>
```

引擎在提交该节点前暂停（`INTERRUPTED` / `APPROVAL_REQUIRED`，节点保持 READY）；
工具调用路径会当场等待人工 approve/reject：批准后继续跑完、结果回到原会话，
拒绝则停在前一节点完成态、可稍后再次批准。含审批节点的工作流必须 `checkpointEnabled=true`。 审批弹窗的「审批内容」由 approvalNode 的 `buildApprovalContext` 生成（默认展示上游/合并正文与 merge 字段），可继承 `TLWorkflowApprovalNode` 自定义（demo 的 `PoemApprovalNode` 示例：每份诗稿行数/字数+正文）；内容不进快照。

#### 上游类型契约

**同一个字段名，各上游节点应返回同类型的值**——集合对集合、标量对标量。
`adaptive` 正是建立在这个前提上：同类型集合追加、同类型标量覆盖。

类型不一致（如一个上游返回 `"timeout"`、另一个返回 `["a","b"]`）时，合并结果由
**先到的那个值的类型**决定——同一对类型换个到达顺序结果就不同（标量→列表是覆盖、
列表→标量是追加）。这属于**上游违反了契约**，引擎会在工作流结束后打 WARN
（含字段名与两种类型），但**不改变合并行为**：契约应当去上游节点修，
不要指望靠合并策略兜——那只会把上游的问题掩盖起来。

#### 哪些字段能合并

字段名 = **上游节点产出消息里的参数名**（`TLMsg` 的 args 键）。普通 LLM agent 只返回
`aiResponse` 一条正文，所以要按字段合并，上游得是「除 `aiResponse` 外还带业务参数」的节点——
比如 skill 节点（结果进 `AI_P_SKILLOUTPUT`），或自定义节点（`TLMsg.setParam` 写什么就有什么）。

保留字段（配了会 WARN 并忽略）：

| 字段 | 原因 |
|------|------|
| `aiResponse` / `upstreamResponses` | 框架正文通道（②），归框架独占 |
| 最终汇总 | 收尾重扫节点产出（③），不经合并 |

#### 三个容易踩的点

1. **`as` 命名了却没有 mergeNode 模块** —— 命名本身表达「我要配它」，但没有
   `<module name="<名字>" sameClassAs="mergeNode" mergeFields="..."/>` 时启动 WARN，
   按默认合并执行；不需要定制就别写 `as`。
2. **`as` 只能命名汇聚点** —— 后面必须解析到一个 `JOIN`（`&&`/`||`/`if` 生成的），
   命名单个节点或条件节点会编译报错。
3. **表达式模式和静态节点模式通用** —— `as` 给生成节点命名；静态模式直接用
   `<node id="...">` 的 id 作为合并点名。两种模式都需对应的 mergeNode 模块声明策略。

配置错误都在**加载期**报错或告警（未知策略名 / 保留字段 / 找不到同名合并点 / 白命名），
不会等到运行期才以「字段被悄悄覆盖」的形式暴露。
