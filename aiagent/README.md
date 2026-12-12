# TLAgent — AI Agent Framework on TLObject

**English** | [中文](README.zh.md)

An AI Agent sub-framework built on the **TLObject Unified Object Message Programming model**. Everything is message-driven: all modules communicate through `TLMsg`, and their lifecycles are managed by the unified `TLObjectFactory`.

---

## Table of Contents

0. [Highlights: Why This Agent Framework](#highlights-why-this-agent-framework)
   - [1. Structural Advantages of the Message Architecture](#1-structural-advantages-of-the-message-architecture)
   - [2. Conversational Intelligence](#2-conversational-intelligence)
   - [3. Tool (Skill) Capabilities](#3-tool-skill-capabilities)
   - [4. Three-Layer Memory System](#4-three-layer-memory-system)
   - [5. Multi-Agent Orchestration](#5-multi-agent-orchestration)
   - [6. Engineering and Security](#6-engineering-and-security)
1. [Architecture Overview](#architecture-overview)
   - [Design Principles](#design-principles)
2. [Module Layout](#module-layout)
   - [Maven Dependencies](#maven-dependencies)
3. [Core Classes](#core-classes)
   - [TLAiAgentParamString — Constants Interface](#tlaiagentparamstring--constants-interface)
   - [TLAiAgent — Master Orchestrator ★](#tlaiagent--master-orchestrator-)
   - [TLAiContext — Context Management](#tlaicontext--context-management)
   - [TLLlmProvider — Abstract LLM Provider](#tlllmprovider--abstract-llm-provider)
   - [TLOpenAiProvider — OpenAI-Compatible Provider](#tlopenaiprovider--openai-compatible-provider)
   - [TLClaudeProvider — Claude API Provider](#tlclaudeprovider--claude-api-provider)
   - [TLBaseSkill — Abstract Skill Base Class](#tlbaseskill--abstract-skill-base-class)
   - [Built-in Skills](#built-in-skills)
   - [TLBaseMemory — Abstract Memory Base Class](#tlbasememory--abstract-memory-base-class)
   - [Memory Implementations](#memory-implementations)
4. [Data POJOs](#data-pojos)
   - [TLConversationHistory — Conversation History Entry](#tlconversationhistory--conversation-history-entry)
   - [TLToolCall — Tool Call](#tltoolcall--tool-call)
   - [TLFunctionDefinition — Function Definition](#tlfunctiondefinition--function-definition)
   - [TLMemoryEntry — Memory Entry](#tlmemoryentry--memory-entry)
5. [Message Flow](#message-flow)
   - [Full Chat Flow](#full-chat-flow)
   - [Streaming Chat Flow](#streaming-chat-flow)
   - [Skill Registration Flow](#skill-registration-flow)
   - [Provider Switching Flow](#provider-switching-flow)
6. [XML Configuration](#xml-configuration)
   - [aiagent_config.xml](#aiagent_configxml)
   - [Registration in moduleFactory_config.xml](#registration-in-modulefactory_configxml)
7. [Usage Examples](#usage-examples)
   - [Example 1: Basic Chat Call](#example-1-basic-chat-call)
   - [Example 2: Multi-turn Conversation (with context)](#example-2-multi-turn-conversation-with-context)
   - [Example 3: Automatically Triggered Tool Call](#example-3-automatically-triggered-tool-call)
   - [Example 4: Streaming Chat](#example-4-streaming-chat)
   - [Example 5: Registering a Custom Skill at Runtime](#example-5-registering-a-custom-skill-at-runtime)
   - [Example 6: Managing Context and Memory](#example-6-managing-context-and-memory)
   - [Example 7: Switching Provider at Runtime](#example-7-switching-provider-at-runtime)
   - [Example 8: Async Call](#example-8-async-call)
8. [Extension Development](#extension-development)
   - [Adding a Custom LLM Provider](#adding-a-custom-llm-provider)
   - [Adding a Custom Skill](#adding-a-custom-skill)
   - [Adding a Custom Memory Store](#adding-a-custom-memory-store)
9. [Build and Run](#build-and-run)
10. [Demo: A Runnable Multi-Agent Application](#demo-a-runnable-multi-agent-application)
    - [1. Run It](#1-run-it)
    - [2. Console (CLI)](#2-console-cli)
    - [3. Web UI](#3-web-ui)
    - [4. Agents and Tools in the Demo](#4-agents-and-tools-in-the-demo)
    - [5. How the Configuration Is Organized](#5-how-the-configuration-is-organized)
    - [6. Suggested Learning Path](#6-suggested-learning-path)
11. [Class Relationship Overview](#class-relationship-overview)
12. [New Feature Modules](#new-feature-modules)
    - [MCP Marketplace and Tool Integration](#mcp-marketplace-and-tool-integration)
    - [Evals Evaluation System](#evals-evaluation-system)
    - [Unit Tests /test](#unit-tests-test)
    - [HITL Human Approval](#hitl-human-approval)
    - [Session Management and Checkpoint Resume](#session-management-and-checkpoint-resume)
    - [Web Interaction Window (aiagent/webui)](#web-interaction-window-aiagentwebui)
    - [Background Tasks and Parallel Sessions](#background-tasks-and-parallel-sessions)
    - [Workflow Orchestration and Field-level Merge (TLAgentWorkflow)](#workflow-orchestration-and-field-level-merge-tlagentworkflow)

---

## Highlights: Why This Agent Framework


### 1. Structural Advantages of the Message Architecture

- **Full-chain observability, instrumentable at will**: LLM calls, tool execution, and memory reads/writes all go through messages, so `beforeMsgTable` / `afterMsgTable` can inject cross-cutting logic (memory recall, approval, auditing, statistics) at any stage; `roundId` runs through the whole chain, and `/trace` can perform pinpoint replay analysis of every round
- **Zero special-case components**: Provider / Skill / Memory / sub-agent / Agent group / workflow — all are `TLBaseModule`, with lifecycles, hot-reload, and configuration identical to every other framework module: learn one, and you know them all
- **Declarative assembly**: System Prompt, tool list, memory strategy, and sub-agent topology are all written in XML; switching models (DeepSeek ⇄ OpenAI ⇄ Claude) or swapping memory stores (file ⇄ database) requires only config changes, not code changes


### 2. Conversational Intelligence

- **One codebase for streaming and non-streaming**: `chat()` is the unified entry point, with SSE streaming output (DeepSeek / OpenAI / Claude compatible Providers are plug-and-play)
- **Model routing + intent cache**: simple Q&A automatically goes to a lightweight model to save tokens, while complex tasks automatically escalate to a stronger model; high-frequency intents are learned and then answered instantly from cache
- **Chain-of-thought (ReAct), four modes**: `off / prompt / native / auto` — natively parsing DeepSeek `reasoning_content` and Claude Extended Thinking
- **Automatic context management**: multi-round trimming and automatic session history saving keep long conversations from getting out of hand


### 3. Tool (Skill) Capabilities

- **Four categories of tools, unified**: built-in Skills (HTTP / file / code execution / browser / desktop GUI) + custom Skills + MCP tool marketplace (install with a single command) + msgTool message tool (lets the LLM directly invoke any message route in the framework)
- **Parallel tool execution**: when the LLM returns multiple tool_calls at once, they execute concurrently and the results are put back in order
- **Hot-plug**: Skills / sub-agents can be registered, unregistered, and hot-reloaded at runtime (`/install` `/reload`)
- **Tools are agents**: inside a workflow, sub-agents and Agent groups stand on equal footing with ordinary tools, with zero special-casing in the master


### 4. Three-Layer Memory System

| Layer | Carrier | Purpose |
|----|------|------|
| Session context | `TLAiContext` | Continuity of the current round of dialogue, automatically trimmed |
| Short-term memory | In-process TTL cache | Temporary state for external Skills |
| Long-term memory | File JSONL / database | Cross-session knowledge fragments, layered summarization (fragment → summary) + optional vector recall |

Memory injection goes through **AOP message hooks**: automatic recall before chat → injected into the System context → automatically consolidated after chat — zero intrusion into business code, and it naturally follows session/user isolation.


### 5. Multi-Agent Orchestration

- **Sub-agent delegation**: description-based routing dispatches automatically, with no type special-casing whatsoever in the master agent
- **Agent group**: serial chain / parallel merge / vote-and-select (`mode=vote`: supervisor best-of-N or majority vote) / supervisor review-and-summarize; optional group-level checkpoint (resume after crash or stop without rerunning completed members)
- **Workflow DAG + expression DSL**: `&&` for parallel, `\|\|` for fallback, `->` for sequence, `if` for value branching — write orchestration as a one-line expression; per-node `timeout` + `onTimeout=fail|skip` are enforced by the engine
- **Shared board**: `TLSharedBoard` + `board` skill with `session` / `user` scopes, for cross-agent and cross-task intermediate state (opt-in)
- **Structured plan**: `plan` skill stores tasks/dependencies/status/replan history on the shared board, so a plan can be advanced and read back across rounds and sessions (opt-in)
- **Checkpoint resume / direct output**: stop and resume at any point (`/resume`), and sub-agent results can bypass LLM re-processing and be returned directly (directOutput)


### 6. Engineering and Security

- **HITL approval gate**: dangerous tools (file deletion, code execution) are approved by function name, with session-level rejection memory (the same operation no longer prompts repeatedly); the approval dialog is fully decoupled from the UI (pushed over the event bus)
- **Tool health / circuit breaker (optional)**: transport-level consecutive failures open a per-tool circuit for a cooldown period; business failures and approval rejections do not trip it; disabled by default
- **Deterministic self-testing**: 40 test scenarios driven by a Mock Provider, with no network and no Key, and reproducible results — change code without fear of regressions
- **Evals evaluation system**: JSON cases + three types of Judge (exact / LLM / constraint), supporting batch regression
- **Session system**: multi-user data isolation, checkpoint resume, token statistics, `/trace` full-chain tracing
- **Web UI (webui)**: browser chat + screenshot visualization + session management + mobile page and dark/light themes, same-origin with the framework and zero extra dependencies

> From "calling an LLM once" to "enterprise-grade multi-agent orchestration", it is one gradual path: get it running with Mock first → go live with a real Key → add tools as needed → then add orchestration and approval. No step overturns the previous one.

---


## Architecture Overview

```
+------------------------------------------------------------------+
|  TLAiAgent (Master Orchestrator)                                 |
|  chat() loop:                                                    |
|    user input -> gather context -> collect Skill defs -> send LLM|
|    -> parse response:                                            |
|        has tool_calls -> run Skill -> results back to LLM (loop) |
|        plain text     -> return to user                          |
|    -> beforeMsgTable injects memory -> afterMsgTable persists it |
          +               +               +               +         
          |               |               |               |         
          v               v               v               v         
  +-----------------+  +-----------------+  +-----------------+  +-----------------+
  |   TLAiContext   |  |  TLLlmProvider  |  |   TLBaseSkill   |  |   TLBaseMemory  |
  |(session history)|  | (abstract base) |  | (abstract base) |  | (abstract base) |
  +-----------------+  +-----------------+  +-----------------+  +-----------------+
         |                 |                 |                 |
         v                 v                 v                 v
  +--------------+  +--------------+  +--------------+  +--------------+
  |    OpenAI    |  |    Claude    |  |   HTTP req   |  |  short-term  |
  |   Provider   |  |   Provider   |  |   file ops   |  |  long-term   |
  | (OkHttp+SSE) |  | (OkHttp+SSE) |  |  code exec   |  |(file-persist)|
  +--------------+  +--------------+  +--------------+  +--------------+
```


### Design Principles

- **Everything is a message**: modules communicate only through `TLMsg` — no direct method calls
- **Everything is a module**: every component extends `TLBaseModule` and gets the full lifecycle management
- **XML-driven configuration**: module definitions, routing tables and interceptors are all declarative
- **Reflective action dispatch**: `checkMsgAction()` → `invokeAction()` maps a message action to a Java method
- **AOP interception**: `beforeMsgTable` / `afterMsgTable` implement cross-cutting concerns (e.g. memory injection)
- **Provider pattern**: LLM providers are pluggable — swap vendors by configuration

---


## Module Layout

```
aiagent/
├── pom.xml                                     # aggregator POM
├── common/                                      # tlobject-aiagent-common
│   └── src/main/java/cn/tianlong/tlobject/aiagent/
│       ├── TLAiAgentParamString.java            # constants interface
│       ├── TLAiAgent.java                       # master orchestrator ★
│       ├── TLAiContext.java                     # context management
│       ├── TLLlmProvider.java                   # abstract LLM provider
│       ├── TLBaseSkill.java                     # abstract Skill base class
│       ├── TLBaseMemory.java                    # abstract memory base class
│       ├── TLConversationHistory.java           # conversation history POJO
│       ├── TLToolCall.java                      # tool call POJO
│       ├── TLFunctionDefinition.java            # function definition POJO
│       └── TLMemoryEntry.java                   # memory entry POJO
├── provider-openai/                             # tlobject-aiagent-provider-openai
│   └── src/.../provider/openai/
│       └── TLOpenAiProvider.java                # OpenAI-compatible provider
├── provider-claude/                             # tlobject-aiagent-provider-claude
│   └── src/.../provider/claude/
│       └── TLClaudeProvider.java                # Claude provider
├── skill-builtin/                               # tlobject-aiagent-skill-builtin
│   └── src/.../skill/builtin/
│       ├── TLHttpRequestSkill.java              # HTTP request
│       ├── TLFileOperationSkill.java            # file operations
│       └── TLCodeExecutionSkill.java            # code execution
└── memory-store/                                # tlobject-aiagent-memory-store
    └── src/.../aiagent/memory/
        ├── TLShortTermMemoryModule.java         # short-term memory
        └── TLLongTermMemoryModule.java          # long-term memory
```


### Maven Dependencies

| Module | artifactId | Depends on |
|------|-----------|------|
| common | `tlobject-aiagent-common` | `tlobject-core`, `gson` 2.10.1, `okhttp` 4.12.0 |
| provider-openai | `tlobject-aiagent-provider-openai` | `tlobject-aiagent-common` |
| provider-claude | `tlobject-aiagent-provider-claude` | `tlobject-aiagent-common` |
| skill-builtin | `tlobject-aiagent-skill-builtin` | `tlobject-aiagent-common` |
| memory-store | `tlobject-aiagent-memory-store` | `tlobject-aiagent-common` |

---

## Core Classes


### TLAiAgentParamString — Constants Interface

**Inherits**: `TLParamString`
**Package**: `cn.tianlong.tlobject.aiagent`

Defines the string constants for all message action names, parameter keys, and module names in the AI Agent framework. Every AI module automatically inherits both the core framework constants and the AI-specific constants through `implements TLAiAgentParamString`, avoiding magic strings.

#### Module Name Constants

| Constant | Value | Description |
|------|-----|------|
| `M_AIAGENT` | `"aiagent"` | Agent master module name |
| `M_AICONTEXT` | `"aiContext"` | Context module name |
| `M_LLMPROVIDER_OPENAI` | `"openAiProvider"` | OpenAI Provider name |
| `M_LLMPROVIDER_CLAUDE` | `"claudeProvider"` | Claude Provider name |
| `M_SHORTTERMMEMORY` | `"shortTermMemory"` | Short-term memory module name |
| `M_LONGTERMMEMORY` | `"longTermMemory"` | Long-term memory module name |

#### Agent Action Constants

| Constant | Value | Description |
|------|-----|------|
| `AGENT_CHAT` | `"chat"` | Full chat loop (including tool-call iterations) |
| `AGENT_CHATSTREAM` | `"chatStream"` | Streaming chat |
| `AGENT_REGISTERSKILL` | `"registerSkill"` | Register a Skill |
| `AGENT_UNREGISTERSKILL` | `"unregisterSkill"` | Unregister a Skill |
| `AGENT_LISTSKILLS` | `"listSkills"` | List all Skills |
| `AGENT_GETCONTEXT` | `"getAgentContext"` | Get the session context |
| `AGENT_CLEARCONTEXT` | `"clearAgentContext"` | Clear the session context |
| `AGENT_SAVEMEMORY` | `"saveAgentMemory"` | Save memory |
| `AGENT_RECALLMEMORY` | `"recallAgentMemory"` | Recall memory |
| `AGENT_SETSYSTEMMSG` | `"setSystemMsg"` | Set the system prompt |
| `AGENT_SETPROVIDER` | `"setLlmProvider"` | Switch the LLM Provider |

#### LLM Provider Action Constants

| Constant | Value | Description |
|------|-----|------|
| `LLM_COMPLETION` | `"completion"` | Non-streaming completion request |
| `LLM_COMPLETIONSTREAM` | `"completionStream"` | Streaming completion request |
| `LLM_LISTMODELS` | `"listModels"` | List available models |
| `LLM_CANCEL` | `"cancelLlm"` | Cancel the in-flight request |

#### Context Action Constants

| Constant | Value | Description |
|------|-----|------|
| `CONTEXT_ADDMESSAGE` | `"addMessage"` | Append a message to the history |
| `CONTEXT_GETMESSAGES` | `"getMessages"` | Get the message history |
| `CONTEXT_CLEAR` | `"clearContext"` | Clear the session |
| `CONTEXT_GETTURNCOUNT` | `"getTurnCount"` | Get the round count |
| `CONTEXT_SETSYSTEM` | `"setSystem"` | Set the system message |

#### Skill Action Constants

| Constant | Value | Description |
|------|-----|------|
| `SKILL_GETINFO` | `"getSkillInfo"` | Get Skill metadata |
| `SKILL_EXECUTE` | `"skillExecute"` | Execute a Skill |
| `SKILL_VALIDATE` | `"skillValidate"` | Validate input parameters |

#### Memory Action Constants

| Constant | Value | Description |
|------|-----|------|
| `MEMORY_STORE` | `"store"` | Store memory |
| `MEMORY_RETRIEVE` | `"retrieve"` | Retrieve by key |
| `MEMORY_SEARCH` | `"search"` | Search memory by text |
| `MEMORY_DELETE` | `"delete"` | Delete by key |
| `MEMORY_CLEARALL` | `"clearAll"` | Clear all memory |

#### Parameter Key Constants (Main)

| Constant | Key Name | Type | Description |
|------|------|------|------|
| `AI_P_SESSIONID` | `"sessionId"` | String | Session ID, used throughout the entire conversation |
| `AI_P_USERMESSAGE` | `"userMessage"` | String | User input text |
| `AI_P_SYSTEMMESSAGE` | `"systemMessage"` | String | System prompt |
| `AI_P_RESPONSE` | `"aiResponse"` | String | Text returned by the LLM |
| `AI_P_MESSAGEHISTORY` | `"messageHistory"` | List | Conversation history list |
| `AI_P_TOOLCALLS` | `"toolCalls"` | List | List of tool calls returned by the LLM |
| `AI_P_TOOLRESULTS` | `"toolResults"` | List | List of tool execution results |
| `AI_P_FUNCTIONDEFS` | `"functionDefinitions"` | List | Function definitions passed to the LLM |
| `AI_P_MODEL` | `"model"` | String | Model name |
| `AI_P_TEMPERATURE` | `"temperature"` | double | Sampling temperature |
| `AI_P_MAXTOKENS` | `"maxTokens"` | int | Maximum number of output tokens |
| `AI_P_SKILLNAME` | `"skillName"` | String | Name identifier of the Skill |
| `AI_P_SKILLINPUT` | `"skillInput"` | Map | Input parameters for Skill execution |
| `AI_P_SKILLOUTPUT` | `"skillOutput"` | String | Output result of the Skill execution |
| `AI_P_MEMORYKEY` | `"memoryKey"` | String | Memory key |
| `AI_P_MEMORYVALUE` | `"memoryValue"` | Object | Memory value |
| `AI_P_MEMORYQUERY` | `"memoryQuery"` | String | Memory search query |
| `AI_P_CHUNK` | `"chunk"` | String | Single text chunk of a streaming response |
| `AI_P_STREAMDONE` | `"streamDone"` | boolean | Streaming response completion flag |
| `AI_P_STREAMERROR` | `"streamError"` | String | Streaming error message |

---


### TLAiAgent — Master Orchestrator ★

**Extends**: `TLBaseModule`
**Implements**: `TLAiAgentParamString`
**Module name**: `"aiagent"`
**Analogy**: `TLDatabase` (entry point of the database module)

The core module of the Agent framework. It receives user input and orchestrates the message interactions among the LLM, Skill, Context, and Memory, implementing the complete closed loop of **user input → LLM analysis → Skill invocation → result return**.

#### Key Fields

| Field | Type | Default | Description |
|------|------|--------|------|
| `defaultLlmProvider` | String | configured value | Default LLM Provider module name |
| `llmProvider` | TLLlmProvider | null | Currently active Provider instance |
| `skills` | Map<String, TLBaseSkill> | ConcurrentHashMap | Map of registered Skills |
| `memoryStores` | Map<String, TLBaseMemory> | ConcurrentHashMap | Registered memory stores |
| `maxToolCallIterations` | int | 10 | Maximum number of tool-call iterations |
| `defaultModel` | String | `"gpt-4o"` | Default model |
| `defaultTemperature` | double | 0.7 | Default sampling temperature |
| `defaultMaxTokens` | int | 4096 | Default maximum tokens |
| `contextTokenLimit` | long | 1048576 | Token budget for the context sent to the LLM (0 = disabled). History is trimmed by message count, not by size, so an oversized single message can exceed the model context and return a 400; the framework automatically drops the oldest messages / truncates overly long single messages to fit the budget before sending (affects only the send for the current round, does not delete history) |

#### Action Methods

| Method | Action | Description |
|------|----------|------|
| `chat(fromWho, msg)` | `AGENT_CHAT` | **Core method**. Complete chat loop, including multi-round tool-call iterations |
| `chatStream(fromWho, msg)` | `AGENT_CHATSTREAM` | Streaming chat, sends text chunks via callbacks |
| `registerSkill(fromWho, msg)` | `AGENT_REGISTERSKILL` | Registers a Skill (accepts an instance or a class name) |
| `unregisterSkill(fromWho, msg)` | `AGENT_UNREGISTERSKILL` | Unregisters a Skill |
| `listSkills(fromWho, msg)` | `AGENT_LISTSKILLS` | Lists all registered Skills |
| `getAgentContext(fromWho, msg)` | `AGENT_GETCONTEXT` | Gets the session conversation history |
| `clearAgentContext(fromWho, msg)` | `AGENT_CLEARCONTEXT` | Clears the session conversation history |
| `saveAgentMemory(fromWho, msg)` | `AGENT_SAVEMEMORY` | Saves memory to the Memory Store |
| `recallAgentMemory(fromWho, msg)` | `AGENT_RECALLMEMORY` | Recalls memory from the Memory Store |
| `setSystemMsg(fromWho, msg)` | `AGENT_SETSYSTEMMSG` | Sets the session system prompt |
| `setLlmProvider(fromWho, msg)` | `AGENT_SETPROVIDER` | Switches the LLM Provider at runtime |

#### chat() Core Algorithm

```
Input: TLMsg { action:"chat", sessionId, userMessage, [model], [temperature], [maxTokens] }

1. Retrieve the history message list via TLAiContext
2. Append the new user message (Role.user)
3. Collect the FunctionDefinitions of all registered Skills
4. Loop (at most maxToolCallIterations times):
   a. Send the message list + function definitions to the LLM Provider
   b. Parse the LLM response:
      - Plain text → append an assistant message, return finalResponse, exit the loop
      - Contains tool_calls → append an assistant message (with tool_calls)
        → execute the Skills one by one to get results
        → append the tool result messages
        → go back to step a and continue
5. Save the full history to TLAiContext
6. afterMsgTable fires automatically → persist memory

Output: TLMsg { result:true, aiResponse, sessionId, iterations }
```

#### Inner Class myConfig

Parses the custom XML section:

```xml
<providers>    →  HashMap<String, HashMap<String, String>> providers
<skills>       →  HashMap<String, HashMap<String, String>> skills
<memoryStores> →  HashMap<String, HashMap<String, String>> memoryStores
```

Follows the `getHashMap(xpp, tag, subtag)` pattern of `TLDatabase.myConfig`.

---


### TLAiContext — Context Management

**Extends**: `TLBaseModule`
**Implements**: `TLAiAgentParamString`
**Module name**: `"aiContext"`

Manages the conversation history of each session (sessionId). Supports concurrent access from multiple sessions and automatic history trimming.

#### Key Fields

| Field | Type | Default | Description |
|------|------|--------|------|
| `sessions` | Map<String, List> | ConcurrentHashMap | sessionId → message history list |
| `maxHistoryTurns` | int | 50 | Maximum number of rounds retained; older ones are trimmed automatically |
| `toolResultCharLimit` | int | 20000 | Maximum number of characters for a tool result written to history (0 = unlimited). Truncation at the source: massive outputs such as a full-page browser fetch or a large file read are length-capped before being written to history, preventing context-overflow 400 errors and history bloat |
| `defaultSystemMessage` | String | null | Default system prompt for new sessions |

#### Action Methods

| Method | Action | Parameters | Return Value |
|------|----------|------|--------|
| `addMessage(msg)` | `CONTEXT_ADDMESSAGE` | sessionId, entry (TLConversationHistory) or role+content | result:true, turnCount |
| `getMessages(msg)` | `CONTEXT_GETMESSAGES` | sessionId | messageHistory (List) |
| `clear(msg)` | `CONTEXT_CLEAR` | sessionId | result:true |
| `getTurnCount(msg)` | `CONTEXT_GETTURNCOUNT` | sessionId | turnCount (int) |
| `setSystem(msg)` | `CONTEXT_SETSYSTEM` | sessionId, systemMessage | result:true |

#### History Trimming Strategy

When `session.size() > maxHistoryTurns`, all system messages are retained and removal starts from the earliest non-system message until the total number of rounds is ≤ maxHistoryTurns.

---


### TLLlmProvider — Abstract LLM Provider

**Inherits**: `TLBaseModule`
**Implements**: `TLAiAgentParamString`
**Analogous to**: `TLDBServer` (connection abstraction) + `TLHttpClient` (HTTP pattern)

Encapsulates HTTP communication with large language model APIs. Provides the OkHttp request template, authentication header construction, and timeout configuration. Concrete Providers (OpenAI, Claude, etc.) implement request building and response parsing.

#### Key Fields

| Field | Type | Default | Description |
|------|------|--------|------|
| `apiKey` | String | configured value | API key |
| `apiBaseUrl` | String | configured value | API base URL |
| `defaultModel` | String | configured value | Default model |
| `connTimeOut` | Long | 30 seconds | Connection timeout |
| `readTimeOut` | Long | 120 seconds | Read timeout (LLM responses are slow) |
| `writeTimeOut` | Long | 30 seconds | Write timeout |
| `okHttpClient` | OkHttpClient | created automatically | HTTP client instance |
| `gson` | Gson | created automatically | JSON serialization utility |

#### Abstract Methods (subclasses must implement)

| Method | Description |
|------|------|
| `completion(fromWho, msg)` | Non-streaming completion request |
| `completionStream(fromWho, msg)` | Streaming completion (asynchronous callback) |
| `listModels(fromWho, msg)` | List available models |
| `cancel(fromWho, msg)` | Cancel an in-flight request |
| `buildRequestBody(msg, messages, tools, stream)` | Build the Provider-specific request body JSON |
| `parseResponse(responseBody, msg)` | Parse the Provider-specific response JSON |
| `getCompletionsPath()` | API endpoint path |

#### Template Methods (shared implementation)

| Method | Description |
|------|------|
| `buildHttpRequest(path, jsonBody, headers)` | Build the OkHttp Request |
| `buildHeaders()` | Build authentication and common HTTP headers |
| `executeHttpRequest(request, fromWho, msg)` | Execute the HTTP request synchronously |
| `executeHttpRequestAsync(request, callback)` | Execute the HTTP request asynchronously |
| `getEffectiveModel(msg)` | Extract the model name from msg (overrides the default) |
| `getEffectiveTemperature(msg)` | Extract temperature from msg |
| `getEffectiveMaxTokens(msg)` | Extract maxTokens from msg |

---


### TLOpenAiProvider — OpenAI-Compatible Provider

**Inherits**: `TLLlmProvider`
**Module name**: `"openAiProvider"`
**API endpoint**: `/v1/chat/completions`

Compatible with every service that implements the OpenAI Chat Completions API: OpenAI, DeepSeek, Qwen, GLM, and others.

#### Features

- **Request format**: the OpenAI standard `{model, messages, tools, temperature, max_tokens, stream}`
- **Response parsing**: `choices[0].message.content` + `choices[0].message.tool_calls`
- **Streaming support**: SSE `data: [DONE]` detection, parsing `delta.content` and `delta.tool_calls` chunk by chunk
- **Authentication header**: `Authorization: Bearer {apiKey}`

#### Configuration Parameters

| Parameter | Description |
|------|------|
| `apiKey` | API key |
| `apiBaseUrl` | API address, e.g. `https://api.openai.com` |
| `defaultModel` | Default model, e.g. `gpt-4o` |
| `connTimeOut` | Connection timeout in seconds |
| `readTimeOut` | Read timeout in seconds |

---


### TLClaudeProvider — Claude API Provider

**Inherits**: `TLLlmProvider`
**Module name**: `"claudeProvider"`
**API endpoint**: `/v1/messages`

Implements the Anthropic Messages API format. Supports the `tool_use` feature of the Claude 3/4 model series.

#### Features

- **Request format**: the Anthropic `{model, max_tokens, messages, tools, system, stream}`
- **Response parsing**: the `content[]` array, distinguishing `text` and `tool_use` blocks
- **Streaming support**: the Anthropic SSE event format, handling `content_block_start/delta/stop` and `message_stop`
- **Authentication headers**: `x-api-key: {apiKey}` + `anthropic-version: 2023-06-01`
- **Separated System**: the system message is sent through a standalone `system` field rather than being placed in messages

#### Configuration Parameters

| Parameter | Description |
|------|------|
| `apiKey` | API key (format: `sk-ant-xxx`) |
| `apiBaseUrl` | API address, e.g. `https://api.anthropic.com` |
| `defaultModel` | Default model, e.g. `claude-sonnet-4-6` |
| `connTimeOut` | Connection timeout in seconds |
| `readTimeOut` | Read timeout in seconds |

---


### TLBaseSkill — Abstract Skill Base Class

**Inherits**: `TLBaseModule`
**Implements**: `TLAiAgentParamString`
**Analogous to**: `TLBaseCache` (abstract base class + concrete implementation registration)

Each Skill is a functional unit that the LLM can invoke, possessing a name, a natural-language description, and a JSON Schema parameter definition.

#### Key Fields

| Field | Type | Default | Description |
|------|------|--------|------|
| `skillName` | String | module name | The function name visible to the LLM (e.g. `"http_request"`) |
| `skillDescription` | String | module name + "skill" | NL description; the LLM decides when to invoke based on it |
| `parameterSchema` | Map | `{}` | Parameter definition in JSON Schema format |
| `enabled` | boolean | true | Whether enabled |

#### Action Methods

| Method | Corresponding Action | Description |
|------|----------|------|
| `getSkillInfo(msg)` | `SKILL_GETINFO` | Returns name, description, parameterSchema |
| `execute(msg)` | `SKILL_EXECUTE` | **Abstract method**; subclasses implement the core logic |
| `validate(msg)` | `SKILL_VALIDATE` | Validates whether the input parameters match the schema |

#### Helper Methods

| Method | Return Value | Description |
|------|--------|------|
| `buildFunctionDefinition()` | TLFunctionDefinition | Converts the Skill into an LLM function definition |

#### Parameter Schema Format

```java
parameterSchema = {
    "paramName": {
        "type": "string",        // parameter type
        "description": "...",    // parameter description
        "required": true,        // whether required
        "enum": ["a", "b"]       // optional: enum values
    },
    ...
}
```

---


### Built-in Skills

#### TLHttpRequestSkill — HTTP Request

**Function name**: `http_request`
**Module name**: `"httpRequestSkill"`

Allows the LLM to issue HTTP GET/POST requests to fetch external data.

| Input Parameter | Type | Required | Description |
|----------|------|------|------|
| `url` | string | Yes | Request URL |
| `method` | string | No | GET or POST, defaults to GET |
| `headers` | object | No | Request header key-value pairs |
| `body` | string | No | POST request body |

**Output**: JSON format `{status, body, headers}`

#### TLFileOperationSkill — File Operations

**Function name**: `file_operation`
**Module name**: `"fileOperationSkill"`

Allows the LLM to read and write the local file system.

| Input Parameter | Type | Required | Description |
|----------|------|------|------|
| `operation` | string | Yes | read/write/list/exists/delete |
| `path` | string | Yes | File or directory path |
| `content` | string | No | Content to write (required for write) |

**Security Restrictions**:
- `allowedRootPath`: The root directory allowed for operations (defaults to the current directory)
- `maxReadSize`: Maximum read size (defaults to 1MB)
- Path operations outside the root directory are rejected
- `workspaceMode`: see "User Workspace and Path Approval" below

#### User Workspace and Path Approval (workspaceMode)

`file_operation` / `word` / `code_execution` / script skills (`TLScriptExecutionSkill`) support `workspaceMode` (default `false`; enabled in the demo configs).

- **Semantics**: relative paths and bare file names resolve to `workspace/{userId}`; absolute paths are used as-is, and out-of-workspace paths go through the executor `pathGuard` approval.
- **User workspace**: `workspace/{userId}` (`userId` sanitized by `TLPathSafety`); the base root can be overridden with the `tlobject.workspaceRoot` system property (tests / special deployments).
- **Path matrix**: own `workspace/{uid}`, `data/{uid}`, and `data/documents/{uid}` are allowed; other users' workspace/data are hard-denied without an approval prompt; everything else triggers `path_access` approval (once / round / session); `code_execution` and script skills require approval on every call.
- **Uploads**: web UI uploads and console `/img` imports live in `workspace/{uid}/uploads`; `data/{uid}/uploads` is the legacy location, migrated idempotently at startup by `TLUploadMigration` (triggered from `TLAiAgent.runStartMsg` — `attachmentStore` is lazy-loaded) and read-compatible by filename for old sessions. Uploads are never auto-cleaned.
- **Execution**: under `workspaceMode` the subprocess CWD is the user workspace; script skills switch CWD only when the script itself is inside the workspace (built-in skill scripts keep their original CWD).
- **MCP filesystem**: `userWorkspaceScoped=true` (default `false`) plus `pathRoot` (defaults to `tlobject.workspaceRoot`); relative paths are rewritten to `{uid}/...`, and cross-user or outside-`pathRoot` paths are rejected.


#### TLCodeExecutionSkill — Code Execution

**Function name**: `code_execution`
**Module name**: `"codeExecutionSkill"`

Executes code snippets in a sandbox environment.

| Input Parameter | Type | Required | Description |
|----------|------|------|------|
| `language` | string | Yes | python or javascript |
| `code` | string | Yes | The code to execute |

**Restrictions**:
- `maxExecutionTime`: Maximum execution time (defaults to 30 seconds)
- `maxOutputSize`: Maximum output size (defaults to 100KB)
- Python: requires `python3` installed on the system
- JavaScript: uses the Java ScriptEngine (Nashorn/GraalJS)

#### TLWordJavaSkill — Word Documents

**Function name**: `word`
**Module name**: `"wordJavaSkill"` (standalone module `aiagent/word-java`, POI 5.5.1)

Read/write/edit `.docx`: body text, heading levels, tables, template placeholders, run-level formatting. `.docx` only (`.doc` must be re-saved as `.docx`).

| Action | Description |
|------|------|
| `read` / `outline` / `tables` / `info` | Structured reading; `outline` returns headings only (use it first on long documents to get paragraph numbers) |
| `create` / `append` | content is Markdown (`#` headings, `-` lists, `\|a\|b\|` tables, `**bold**`, `---` page break); `layout=chinese` (default) centers level-1 headings and indents body paragraphs by 2 characters, `plain` adds no alignment/indent |
| `append` format sources | `headingFormatFrom` / `bodyFormatFrom` / `matchFormatFrom`: copy direct formatting from a source paragraph (paragraph numbers are 0-based and refer to the document **before** the operation); headings prefer heading→body→match, body/list paragraphs prefer body→match |
| `format` | Explicitly set `fontName` / `fontSize` / `bold` / `italic` / `alignment` / `lineSpacing` / `firstLineIndentChars` / `spaceBefore` / `spaceAfter`; only the fields you pass are changed |
| `copy_format` | `source` → `from..to`: copy the source paragraph's direct formatting (paragraph-level `jc`/`spacing`/`ind` plus the reference run's whole `rPr`) onto every run of the target paragraphs; does **not** copy `pStyle`, numbering or section properties, and never changes text |
| `set_page` | `marginTop` / `marginBottom` / `marginLeft` / `marginRight` (cm); omitted fields keep their current value |
| `replace` / `set_paragraph` / `insert_paragraph` / `delete_paragraph` / `set_table_cell` / `add_table_row` / `fill_template` | Text and table edits; text changes use minimal cross-run rebuilding to preserve formatting |

**Limits**: headers/footers, content controls, field codes, columns, complex table merges and arbitrary XML are out of scope (use codeAgent/python-docx); `copy_format` intentionally overrides per-run differences in the target range — use `format` when you need to keep them. New paragraphs and tables are inserted before the body-level `sectPr` to avoid Word section glitches. See "User Workspace and Path Approval" for `workspaceMode`.

---


### TLBaseMemory — Abstract Memory Base Class

**Inherits**: `TLBaseModule`
**Implements**: `TLAiAgentParamString`

Manages memory storage and retrieval for AI Agents. Supports two modes: short-term (in-memory) and long-term (file persistence).

#### Key Fields

| Field | Type | Default | Description |
|------|------|--------|------|
| `memoryType` | String | `"shortTerm"` | Memory type identifier |
| `defaultExptime` | int | 0 | Default expiration time (minutes), 0 = never expires |

#### Abstract Action Methods

| Method | Corresponding Action | Description |
|------|----------|------|
| `store(msg)` | `MEMORY_STORE` | Store a memory entry |
| `retrieve(msg)` | `MEMORY_RETRIEVE` | Retrieve by key |
| `search(msg)` | `MEMORY_SEARCH` | Search by text (fuzzy matching) |
| `delete(msg)` | `MEMORY_DELETE` | Delete by key |
| `clearAll(msg)` | `MEMORY_CLEARALL` | Clear (all, or a specified session) |

#### Utility Methods

| Method | Description |
|------|------|
| `calculateExpiresAt(exptimeMinutes)` | Compute the expiration timestamp |

---


### Memory Implementations

#### TLShortTermMemoryModule — Short-Term Memory

**Module name**: `"shortTermMemory"`
**Storage**: ConcurrentHashMap (in-memory)
**Features**: TTL auto-expiration, LRU capacity eviction, lost on process restart

| Config Parameter | Default | Description |
|----------|--------|------|
| `maxEntries` | 1000 | Maximum number of entries |
| `cleanupInterval` | 60 seconds | Interval for cleaning up expired entries |
| `defaultExptime` | 0 (never expires) | Default expiration time (minutes) |

**Key format**: `{sessionId}:{key}` — session-level namespace isolation

#### TLLongTermMemoryModule — Long-Term Memory

**Module name**: `"longTermMemory"`
**Storage**: JSON file + in-memory cache
**Features**: Cross-session persistence, retained across process restarts

| Config Parameter | Default | Description |
|----------|--------|------|
| `storagePath` | `./data/longterm_memory` | Storage directory |
| `maxCacheEntries` | 10000 | Maximum in-memory cache entries |
| `defaultExptime` | 0 (never expires) | Default expiration time (minutes) |

**File**: `{storagePath}/memory_store.json`
**Key format**: `{sessionId}:{tag}:{key}` — session+tag-level namespace

---

## Data POJOs


### TLConversationHistory — Conversation History Entry

Represents a single message in a conversation (corresponds to the OpenAI role: system/user/assistant/tool).

| Field | Type | Description |
|------|------|------|
| `role` | Role enum | system / user / assistant / tool |
| `content` | String | Text content (may be null) |
| `toolCalls` | List\<TLToolCall\> | assistant's tool calls (may be null) |
| `toolCallId` | String | Call ID corresponding to the tool result |
| `name` | String | Function name (tool message) |
| `timestamp` | long | Creation timestamp (epoch millis) |
| `metadata` | Map | Extended metadata |

**Convenience constructors**:
```java
new TLConversationHistory(Role.user, "Hello")
new TLConversationHistory(Role.assistant, "Hello! How can I help you?")
new TLConversationHistory(Role.assistant, toolCallsList)
new TLConversationHistory("call_123", "http_request", "{\"status\":200}")
```


### TLToolCall — Tool Call

The function/tool call data structure returned by the LLM.

| Field | Type | Description |
|------|------|------|
| `id` | String | Unique call ID |
| `type` | String | Type, defaults to "function" |
| `functionName` | String | Function name (mapped to the Skill's skillName) |
| `arguments` | Map\<String, Object\> | Function arguments |


### TLFunctionDefinition — Function Definition

A Skill converted into a function schema the LLM can understand.

| Field | Type | Description |
|------|------|------|
| `name` | String | Function name |
| `description` | String | Natural-language description |
| `parameters` | Map | Parameters in JSON Schema format |

**Factory method**:
```java
TLFunctionDefinition.fromSkill(skillName, skillDescription, parameterSchema)
```


### TLMemoryEntry — Memory Entry

The basic unit of memory storage.

| Field | Type | Description |
|------|------|------|
| `key` | String | Unique key |
| `value` | Object | Stored value |
| `type` | String | "shortTerm" or "longTerm" |
| `tag` | String | Category tag |
| `createdAt` | long | Creation time |
| `expiresAt` | long | Expiration time (0 = never expires) |
| `metadata` | Map | Extended metadata |
| `isExpired()` | boolean | Determines whether the entry has expired |

---

## Message Flow


### Full Chat Flow

```
External caller
  │
  │ putMsg("aiagent", {action:"chat", sessionId:"s1", userMessage:"What's the weather in Beijing?"})
  ▼
┌──────────────────────────────────────────────────────────────┐
│ TLAiAgent.chat()                                             │
│                                                              │
│ ① beforeMsgTable triggers →                                  │
│    putMsg("shortTermMemory", {action:MEMORY_SEARCH,          │
│          sessionId:"s1", memoryQuery:"Beijing weather"})     │
│    ← returns related memory                                  │
│                                                              │
│ ② Get context:                                               │
│    putMsg("aiContext", {action:CONTEXT_GETMESSAGES,          │
│          sessionId:"s1"})                                    │
│    ← [History: systemMsg, user:"Hello", assistant:"Hello!"]  │
│    + new message: user:"What's the weather in Beijing?"      │
│                                                              │
│ ③ Collect Skill definitions:                                 │
│    for each skill in skills:                                 │
│      putMsg(skill, {action:SKILL_GETINFO})                   │
│      → buildFunctionDefinition()                             │
│    → [{name:"http_request", description:"...", params:{}}]   │
│                                                              │
│ ④ Send to LLM:                                               │
│    putMsg("openAiProvider", {action:LLM_COMPLETION,          │
│          messageHistory:[...],                               │
│          functionDefinitions:[http_request],                 │
│          model:"gpt-4o"})                                    │
│                                                              │
│ ⑤ Provider HTTP request:                                     │
│    POST https://api.openai.com/v1/chat/completions           │
│    ← response: {tool_calls:[{name:"http_request",            │
│              args:{url:"https://api.weather.com/beijing"}}]} │
│                                                              │
│ ⑥ Execute Tool Call:                                         │
│    skill = skills.get("http_request")                        │
│    putMsg(skill, {action:SKILL_EXECUTE,                      │
│          skillInput:{url:"...", method:"GET"}})              │
│    ← {result:true, skillOutput:"{\"status\":200,...}"}       │
│                                                              │
│ ⑦ Second LLM request (with tool result):                     │
│    send: messages + tool result                              │
│    ← {content:"Sunny in Beijing, 25°C..."} (no tool_calls)   │
│                                                              │
│ ⑧ Save context:                                              │
│    putMsg("aiContext", {action:CONTEXT_ADDMESSAGE, ...})     │
│                                                              │
│ ⑨ afterMsgTable triggers →                                   │
│    putMsg("longTermMemory", {action:MEMORY_STORE,            │
│          memoryValue:"User asked about Beijing weather"})    │
│                                                              │
│ ⑩ Return result:                                             │
└──────────────────────────────────────────────────────────────┘
  │
  ▼
TLMsg {result:true, aiResponse:"Sunny in Beijing, 25°C...", sessionId:"s1", iterations:2}
```


### Streaming Chat Flow

```
External caller
  │ putMsg("aiagent", {action:"chatStream", sessionId, userMessage,
  │                    resultFor:"callerModule", resultAction:"onChunk"})
  ▼
TLAiAgent.chatStream()
  → build context + function defs
  → putMsg(provider, {action:LLM_COMPLETIONSTREAM, ...,
            resultFor:"aiagent", resultAction:"onStreamResult"})

Provider: OK HTTP async + SSE parsing
  → on each chunk received:
    putMsg("aiagent", {action:"onStreamResult",
          chunk:"Today", sessionId})

TLAiAgent.onStreamResult()
  → forward chunk to the original caller:
    putMsg("callerModule", {action:"onChunk", chunk:"Today"})

  → on streamDone received:
    putMsg("callerModule", {action:"onChunk", streamDone:true,
          aiResponse:"full text..."})
```


### Skill Registration Flow

```
External module
  │ putMsg("aiagent", {action:"registerSkill",
  │        moduleName:"mySkill", classfile:"com.example.MySkill",
  │        params:{skillName:"my_function", skillDescription:"..."}})
  ▼
TLAiAgent.registerSkill()
  → create the Skill instance through the factory
  → skills.put("my_function", skillInstance)
  → modules.put("mySkill", skillInstance)
  → return {result:true, skillName:"my_function"}
```


### Provider Switching Flow

```
External module
  │ putMsg("aiagent", {action:"setLlmProvider", llmProvider:"claudeProvider"})
  ▼
TLAiAgent.setLlmProvider()
  → llmProvider = getModule("claudeProvider")
  → defaultLlmProvider = "claudeProvider"
  → return {result:true}
  → subsequent chats automatically use the new provider
```

---

## XML Configuration


### aiagent_config.xml

```xml
<?xml version="1.0" encoding="UTF-8" ?>
<moduleConfig>
    <!-- ===== Basic parameters ===== -->
    <params>
        <!-- Default LLM Provider module name -->
        <defaultLlmProvider value="openAiProvider"/>
        <!-- Maximum number of tool-call iterations -->
        <maxToolCallIterations value="10"/>
        <!-- Maximum number of history rounds for the context -->
        <maxHistoryTurns value="50"/>
        <!-- Skill package name prefix (for classpath shorthand) -->
        <defaultSkillPackageName value="cn.tianlong.tlobject.aiagent.skill.builtin"/>
        <!-- Memory package name prefix -->
        <defaultMemoryPackageName value="cn.tianlong.tlobject.aiagent.memory"/>
        <!-- Default model -->
        <defaultModel value="gpt-4o"/>
        <!-- Default temperature -->
        <defaultTemperature value="0.7"/>
        <!-- Default maxTokens -->
        <defaultMaxTokens value="4096"/>
    </params>

    <!-- ===== LLM Providers ===== -->
    <providers>
        <!-- OpenAI / compatible Provider -->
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

    <!-- ===== AOP interception: memory injection ===== -->
    <beforeMsgTable>
        <!-- Automatically recall short-term memory before chat -->
        <action name="chat">
            <msg action="recallAgentMemory" destination="aiagent"
                 paramsFromMsg="sessionId" systemArgs="usePreReturnMsg:true"/>
        </action>
    </beforeMsgTable>

    <afterMsgTable>
        <!-- Automatically save long-term memory after chat -->
        <action name="chat">
            <msg action="saveAgentMemory" destination="aiagent"
                 paramsFromMsg="sessionId;aiResponse" systemArgs="useActionReturn:true"/>
        </action>
    </afterMsgTable>

    <!-- ===== Startup initialization ===== -->
    <initMsg>
        <msg action="listSkills" destination="aiagent"/>
    </initMsg>
</moduleConfig>
```


### Registration in moduleFactory_config.xml

```xml
<modules>
    <!-- AI Agent core modules -->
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

## Usage Examples


### Example 1: Basic Chat Call

```java
// Start the factory
TLObjectFactory factory = TLObjectFactory.getInstance("conf/aiagent", "moduleFactory_config.xml");
factory.startFactory(null, null);
factory.boot();

// Get the agent module
TLAiAgent agent = (TLAiAgent) factory.getModule("aiagent");

// Send the chat message
TLMsg chatMsg = new TLMsg(AGENT_CHAT)
    .setParam(AI_P_SESSIONID, "user123")
    .setParam(AI_P_USERMESSAGE, "Explain the basic principles of quantum computing");

TLMsg response = agent.putMsg(agent, chatMsg);

if (response.parseBoolean(RESULT, false)) {
    System.out.println("AI reply: " + response.getStringParam(AI_P_RESPONSE, ""));
    System.out.println("Iterations: " + response.getIntParam("iterations", 0));
} else {
    System.out.println("Error: " + response.getStringParam(AI_P_RESPONSE, ""));
}
```


### Example 2: Multi-turn Conversation (with context)

```java
// First round
TLMsg msg1 = new TLMsg(AGENT_CHAT)
    .setParam(AI_P_SESSIONID, "session_001")
    .setParam(AI_P_USERMESSAGE, "My name is Zhang San, I am a Java developer");
TLMsg resp1 = agent.putMsg(agent, msg1);
System.out.println(resp1.getStringParam(AI_P_RESPONSE, ""));

// Second round (same sessionId, context is carried automatically)
TLMsg msg2 = new TLMsg(AGENT_CHAT)
    .setParam(AI_P_SESSIONID, "session_001")
    .setParam(AI_P_USERMESSAGE, "What did I say my name was?");
TLMsg resp2 = agent.putMsg(agent, msg2);
System.out.println(resp2.getStringParam(AI_P_RESPONSE, ""));
// The AI will answer: "Your name is Zhang San"
```


### Example 3: Automatically Triggered Tool Call

```java
// Once httpRequestSkill is configured on the Agent, the LLM will call it automatically
TLMsg msg = new TLMsg(AGENT_CHAT)
    .setParam(AI_P_SESSIONID, "demo")
    .setParam(AI_P_USERMESSAGE, "Fetch the info for https://api.github.com/users/torvalds");

TLMsg response = agent.putMsg(agent, msg);
// The LLM determines it needs http_request → the Agent automatically calls TLHttpRequestSkill
// → the result is sent back to the LLM → the LLM summarizes the response
// Returns a structured summary of the user information
System.out.println(response.getStringParam(AI_P_RESPONSE, ""));
```


### Example 4: Streaming Chat

```java
// Create a module to receive the streaming chunks...
// Streaming call
TLMsg streamMsg = new TLMsg(AGENT_CHATSTREAM)
    .setParam(AI_P_SESSIONID, "stream_demo")
    .setParam(AI_P_USERMESSAGE, "Write a five-character quatrain about spring")
    .setParam(RESULTFOR, "myModule")       // Callback target module
    .setParam(RESULTACTION, "onTextChunk"); // Callback action

agent.putMsg(agent, streamMsg);

// Handle it in myModule's checkMsgAction:
// case "onTextChunk":
//   if (msg.containsParam(AI_P_CHUNK))
//       output characters one by one: msg.getStringParam(AI_P_CHUNK, "")
//   if (msg.parseBoolean(AI_P_STREAMDONE, false))
//       get the full text: msg.getStringParam(AI_P_RESPONSE, "")
```


### Example 5: Registering a Custom Skill at Runtime

```java
// Option 1: register by class name
TLMsg registerMsg = new TLMsg(AGENT_REGISTERSKILL)
    .setParam(MODULENAME, "myCustomSkill")
    .setParam(MODULE_CLASSFILE, "com.example.MyCustomSkill")
    .setParam(MODULE_PARAMS, Map.of("skillName", "my_function",
                                     "skillDescription", "My custom function"));
agent.putMsg(agent, registerMsg);

// Option 2: pass an instance directly
MyCustomSkill skillInstance = new MyCustomSkill("myCustomSkill");
skillInstance.setSkillName("my_function");
skillInstance.setSkillDescription("My custom function");

TLMsg registerMsg2 = new TLMsg(AGENT_REGISTERSKILL)
    .setParam(INSTANCE, skillInstance);
agent.putMsg(agent, registerMsg2);
```


### Example 6: Managing Context and Memory

```java
// View the context
TLMsg ctxMsg = new TLMsg(AGENT_GETCONTEXT)
    .setParam(AI_P_SESSIONID, "session_001");
TLMsg ctxResp = agent.putMsg(agent, ctxMsg);
List<TLConversationHistory> history =
    (List<TLConversationHistory>) ctxResp.getListParam(AI_P_MESSAGEHISTORY, List.of());
System.out.println("History size: " + history.size());

// Clear the context
agent.putMsg(agent, new TLMsg(AGENT_CLEARCONTEXT)
    .setParam(AI_P_SESSIONID, "session_001"));

// Manually save memory
agent.putMsg(agent, new TLMsg(AGENT_SAVEMEMORY)
    .setParam(AI_P_SESSIONID, "user123")
    .setParam(AI_P_MEMORYKEY, "user_name")
    .setParam(AI_P_MEMORYVALUE, "Zhang San")
    .setParam(AI_P_MEMORYTAG, "user_fact"));

// Recall memory
agent.putMsg(agent, new TLMsg(AGENT_RECALLMEMORY)
    .setParam(AI_P_SESSIONID, "user123")
    .setParam(AI_P_MEMORYQUERY, "name"));
```


### Example 7: Switching Provider at Runtime

```java
// Switch from OpenAI to Claude
agent.putMsg(agent, new TLMsg(AGENT_SETPROVIDER)
    .setParam(AI_P_PROVIDER, "claudeProvider"));

// Subsequent chats automatically use Claude
```


### Example 8: Async Call

```java
// Use the framework's async message mechanism
TLMsg asyncMsg = new TLMsg(AGENT_CHAT)
    .setParam(AI_P_SESSIONID, "async_demo")
    .setParam(AI_P_USERMESSAGE, "Summarize today's news for me")
    .setWaitFlag(false);  // async

agent.putMsg(agent, asyncMsg);
// Returns immediately, without waiting for the LLM response
// Callback handling can be configured via msgTable or beforeMsgTable
```

---

## Extension Development


### Adding a Custom LLM Provider

1. Extend `TLLlmProvider`
2. Implement the abstract methods: `completion()`, `completionStream()`, `listModels()`, `cancel()`, `buildRequestBody()`, `parseResponse()`, `getCompletionsPath()`
3. Register it in the XML configuration

```java
public class MyCustomProvider extends TLLlmProvider {
    @Override
    protected String getCompletionsPath() { return "/v1/chat"; }

    @Override
    public String buildRequestBody(TLMsg msg, List<TLConversationHistory> messages,
                                    List<TLFunctionDefinition> tools, boolean stream) {
        // Build the JSON request body for the custom API
    }

    @Override
    public TLMsg parseResponse(String responseBody, TLMsg originalMsg) {
        // Parse the JSON response from the custom API
    }

    @Override
    protected TLMsg completion(Object fromWho, TLMsg msg) { /* implementation */ }
    @Override
    protected TLMsg completionStream(Object fromWho, TLMsg msg) { /* implementation */ }
    @Override
    protected TLMsg listModels(Object fromWho, TLMsg msg) { /* implementation */ }
    @Override
    protected TLMsg cancel(Object fromWho, TLMsg msg) { /* implementation */ }
}
```


### Adding a Custom Skill

1. Extend `TLBaseSkill`
2. Set `skillName`, `skillDescription`, `parameterSchema`
3. Implement the `execute(fromWho, msg)` method
4. Register it in XML `<skills>`, or at runtime via `registerSkill`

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

        // Execute the database query...
        // The database module can be invoked via message
        TLMsg dbMsg = createMsg().setAction("query")
            .setParam("sql", sql);
        TLMsg dbResult = putMsg("database", dbMsg);

        return createMsg()
            .setParam(RESULT, true)
            .setParam(AI_P_SKILLOUTPUT, dbResult.toString());
    }
}
```


### Adding a Custom Memory Store

1. Extend `TLBaseMemory`
2. Implement `store()`, `retrieve()`, `search()`, `delete()`, `clearAll()`
3. Register it in XML `<memoryStores>`

```java
public class MyRedisMemoryModule extends TLBaseMemory {
    // Redis-based distributed memory storage
    @Override protected TLMsg store(Object fromWho, TLMsg msg) { /* Redis SET */ }
    @Override protected TLMsg retrieve(Object fromWho, TLMsg msg) { /* Redis GET */ }
    @Override protected TLMsg search(Object fromWho, TLMsg msg) { /* Redis SCAN */ }
    @Override protected TLMsg delete(Object fromWho, TLMsg msg) { /* Redis DEL */ }
    @Override protected TLMsg clearAll(Object fromWho, TLMsg msg) { /* Redis FLUSHDB */ }
}
```

---


## Build and Run
## Demo: A Runnable Multi-Agent Application

`demo/tlobject` is a **complete, runnable AI Agent application** — and the fastest way to understand the framework.

What it demonstrates is not "how to call an LLM once", but **how an application is assembled**: a master
agent carrying several specialist sub-agents and tools, each sub-agent with its own LLM, Skills and memory.
The master dispatches by *description routing* — and contains **no type-specific code at all**: adding a
sub-agent means writing one config file.

### 1. Run It

```bash
# 1. First time: build (Java 17)
mvn clean install -DskipTests

# 2. Fill in a real API key (DeepSeek / OpenAI / Claude)
#    edit apiKey in conf/demo/aiagent/aiagent_master_config.xml

# 3a. Interactive console
aistart.bat

# 3b. Or: console + web UI in one process
aistart-web.bat
```

### 2. Console (CLI)

`aistart.bat` starts an interactive console — just talk, the master agent routes your request automatically:

```
you(console_user) > write a poem about spring
you(console_user) > use Python to sum 1..100
you(console_user) > how much is a hamburger
```

**Startup arguments**:

| Argument | Meaning |
|------|------|
| `-u <userId>` | Log in as a specific user (default `console_user`). The identity drives data isolation (`data/{userId}/`) and authorization roles — users/roles live in the database table `ai_users` (`dbUserModule`); if the user is missing/disabled the app does not exit, it enters the unlogged-in prompt (`/login` to retry, `/shutdown` to stop) |
| `-web` | Also start the web UI (same as `aistart-web.bat`) |

`/quit` (`/exit`) leaves only the chat console; the process, Web UI, agents, scheduled/background tasks keep running.
`/shutdown` stops the whole app (both launch modes). stdin EOF: console-only behaves like `/shutdown`; in web mode it only
leaves the console and the Web server keeps running.

**Console commands** (prefix `/`, Tab completion supported):

| Command | Purpose |
|------|------|
| `/test` | Run the Mock-Provider deterministic unit suite (no key, no network, reproducible) |
| `/eval` | Run JSON Evals (three judge types + cascade) |
| `/trace` | Show the **full stage chain** of the latest round (user input → LLM → tools → final output) |
| `/trace llm` | Same, with the complete payload of every stage |
| `/trace replay <N>` | **Replay** the second half from stage N (result becomes a new round) — the tool for "which step went wrong" |
| `/stats` | Token statistics (process / session / per-call detail) |
| `/sessions`, `/continue`, `/resume` | List sessions / continue one / resume an unfinished checkpoint |
| `/mcp` | MCP marketplace: search, install, info, remove |
| `/install`, `/uninstall`, `/reload` | Runtime hot-plug of Skills / sub-agents / baseSkills |
| `/approve` | Interact with the approval queue (HITL) |
| `/param` | Show an agent's effective parameters |
| `/stream`, `/thinking`, `/clear` | Streaming toggle / reasoning mode / clear screen |
| `/quit`, `/exit` | Leave the chat console only (Web / agents / scheduled tasks keep running); returns to the unlogged-in prompt |
| `/login <userId>` | Log in again (same user keeps the current session; a different user gets a new session and cleared checkpoint/attachments) |
| `/shutdown` | Stop the whole app (Web / agents / scheduled tasks); works even while a turn is running |

(Type `/help` or `/?` at any time for the full list.)

> **Installing a script skill** (Web UI install panel or console): `/install -s <dir> <targetAgent>`, e.g.
> `/install -s mermaid-flowchart aiagent_master:fileAgent`. `targetAgent` accepts the full registry family name
> or a unique short name. The skill directory must contain at least one supported script under `scripts/`
> and a description source (`SKILL.md` / `<dir>.md` / `md/<dir>.md` frontmatter, or an explicit
> `skillDescription`); the interpreter is auto-detected. The LLM function name defaults to the directory
> name, and a duplicate function name on the same agent is rejected instead of silently overwritten.

### 3. Web UI

`aistart-web.bat` also starts Jetty (port 58080 by default) in the same process. Open:

```
http://localhost:58080/webui/chat.html
```

Phone browsers opening `http://<host>:58080/` are redirected to the mobile page
(`/webui/mobile.html`); the ☀/🌙 button at the top switches between dark and light themes
(per-device, default dark).

Default accounts `admin` / `tianlong` (password `123456` for both), stored in the database table
`ai_users` (`dbUserModule`); the Web port is the `port` attribute in `moduleFactory_chat_web_config.xml`.

| Capability | Description |
|---------|------|
| Chat | SSE streaming, collapsible reasoning, token stats on the finish line, Markdown rendering |
| Tool visualization | Every tool call is shown; browser screenshots render inline (double-click to zoom) |
| Command panel | The whole command table above, in GUI form (sessions / agents / skills / MCP / evals / tests / trace) |
| Approval dialog | When a dangerous tool needs approval the browser pops a dialog — **edit the arguments before approving**, or reject |
| Session management | Switch / continue / delete sessions; per-user isolation, occupation detection, targeted kick-off |
| File upload | Attach files from the chat box (50MB default limit) |
| Checkpoint resume | Resume an unfinished mid-loop checkpoint from the session list |
| Mobile | Phones get `/webui/mobile.html`: sessions move into a drawer, low-frequency actions go to a "More" sheet, the settings panel is full-screen, and the soft keyboard is handled |
| Dark / light theme | ☀/🌙 toggle in the header and on the login page; default dark, remembered per device; `manage.html` stays dark |

Console and web UI **share the same agentService** — two shells over one set of actions.

### 4. Agents and Tools in the Demo

**Master agent**: `aiagent_master` — writes no business logic itself, only routes by description.
Everything below is a tool to it.

| Sub-agent | Capability | Tools it uses |
|-----------|------|-----------|
| `fileAgent` | Read/write files, directory operations, Word .docx documents | MCP filesystem + `fileOperationSkill` + `word` (`aiagent/word-java`; .docx read/write/edit, formatting preserved on cross-run edits; `format`/`copy_format`/`set_page` for basic layout, and `append` can copy source-paragraph formatting to keep the original document style) |
| `codeAgent` | Write code, run scripts, do math | `codeExecutionSkill` + `scriptExecutionSkill` (Python/JS) |
| `priceTeam` | A pricing team: hamburger agent + pizza agent in **parallel**, a supervisor agent reviews and summarizes | the `calculate_price` custom Skill |
| `poemWorkflow` | Poetry workflow: two poets in different styles write **in parallel** → a critic reviews (DAG workflow) | workflow nodes reusing agents |
| `planTask` | Break a complex request into a 3-7 step executable list | — |
| `dbAgent` | Database queries and operations | the database module |

**Master-level Skills**:

| Skill | Capability |
|-------|------|
| `browser` | Browser automation: open pages, click, fill forms, screenshot. Three forms: ephemeral / persistent (default) / real-browser takeover |
| `desktop` | Desktop GUI automation: mouse, keyboard, screen capture. Two implementations: Java (default, plain JDK Robot, zero dependencies) / Python (fallback, pyautogui) |
| `skillInstallerSkill` | **Let the LLM install Skills itself** — turn a script into a new Skill by asking |
| `skillmd_test` | Demonstration: a Skill that is nothing but an md file |

Built-in Skills (`http_request` / `file_operation` / `code_execution`) are attached per sub-agent as needed;
demo-written Skills live under `demo/tlobject/.../skills/` (`calculate_price`, `demo_echo`, …).

**Three browser forms (`browser` skill)**

| Form | Config | Behavior |
|------|--------|----------|
| ephemeral | `userDataDir=""` | A fresh blank browser after every recycle/restart |
| persistent (default) | `userDataDir="data/browser_profile"` | Playwright's bundled Chromium; cookies and login state are written to disk and survive recycle/restart |
| Real-browser takeover | `cdpEndpoint="http://127.0.0.1:9222"` (+ `cdpAutoLaunch="true"`) | Attaches over CDP to your system Chrome/Edge (dedicated profile). A recycle only disconnects — your browser and your tabs are never closed |

| Parameter | Default | Description |
|-----------|---------|-------------|
| `headless` | `true` | `"false"` = headed window (ephemeral/persistent only) |
| `userDataDir` | `data/browser_profile` | Persistent profile; `""` disables it |
| `cdpEndpoint` | empty | Non-empty switches to takeover mode, e.g. `http://127.0.0.1:9222` |
| `cdpAutoLaunch` | `false` | Launch the system browser automatically when the endpoint is down (dedicated profile only) |
| `cdpProfileDir` | `data/browser_agent_profile` | Dedicated profile (shared by auto-launch and manual start) |
| `browserExe` | empty = auto-detect | System browser path (Chrome → Edge); used by auto-launch only |
| `maxTextChars` | `30000` | Maximum page text returned per call (0 = unlimited); truncated text carries a notice |

**Human-login workflow (the recommended way)**

1. Set `cdpEndpoint="http://127.0.0.1:9222"` + `cdpAutoLaunch="true"` and **restart the app** —
   if no browser is running, the agent auto-launches one (dedicated profile) on first use.
   You may also start the browser yourself first:
   ```bat
   "C:\Program Files\Google\Chrome\Application\chrome.exe" ^
     --remote-debugging-port=9222 --user-data-dir=data/browser_agent_profile
   ```
   (adjust the Chrome path to your machine; Edge works the same way.)
2. Ask the agent to open the target site — the page appears in your own browser window, and **you log in there yourself** (you may let the agent's turn end; say "done" once you are logged in)
3. From then on the agent keeps working in that same browser; if the browser is closed it is relaunched automatically and the login state is still in the profile

> Do **not** point at your everyday profile — Chrome/Edge 136+ ignore `--remote-debugging-port`
> on the default profile path (the process starts, the port never opens). Log in once inside the
> **dedicated profile** instead; the login state persists.

**Prerequisites**: forms ①② need `pip install playwright` + `playwright install chromium`; form ③ needs the playwright package but not the bundled Chromium.

**The two profiles are different**: `data/browser_profile` (form ②, Playwright Chromium) vs `data/browser_agent_profile` (form ③, your system Chrome/Edge) — logging in inside the form ③ window does **not** log in form ②.

**Notes**:

- One profile directory cannot be used by two processes at once (Chrome single-instance). Running two `aistart*.bat` / web instances that share `data/browser_profile` fails to start — give each instance its own `userDataDir`. `/reload` creates a new skill instance without killing the old resident process (which may live up to `idleTimeoutSeconds`), so the same collision applies within that window.
- **Form parameters take effect only when the browser process (re)starts**: after changing `cdpEndpoint`/`userDataDir` restart the app — idle recycling only kills the process, it never re-reads the XML.
- **Path anchor**: relative `data/...` paths are resolved against the **JVM startup directory** — start the app from the repository root; when starting the browser manually, its `--user-data-dir` must point at the same profile, or you end up with two different profiles (tab re-adoption fails, auto-launch opens a second profile).
- **Port and profile are coupled**: your manually started browser's debug port and profile path must match the agent's `cdpEndpoint`/`cdpProfileDir`, or the agent auto-launches another browser on a different profile.
- With form ② headed, an idle recycle (`idleTimeoutSeconds`, default 300s) closes the window mid-login — use form ③ for human login, or set `idleTimeoutSeconds="0"`.
- **Idle recycling**: form ② kills the browser process (page state is lost, login state is not); form ③ only disconnects — your browser and tabs stay exactly as they are. The next call restarts and re-adopts the tab (③) or opens a fresh page (②).
- **Self-healing**: if the browser is closed — or you close the agent's own tab — the next call reconnects, reopens or relaunches (③), retrying within the same call. The agent never closes your browser or your other tabs.
- **Browser calls are serialized** (single-threaded serve, one browser): parallel browser tool calls in one round queue up.
- Set the log level to debug to see the effective form at the first browser call: `Browser mode=…` (with resolved absolute paths).

**Security**: the profile directories hold logged-in cookies and sessions — treat them as sensitive. The debug port (9222) has no authentication, so any local process can drive the logged-in browser: close the agent browser when you are done and **never expose that port beyond localhost**. Profiles are per application instance, not per user — a multi-user web deployment would share one logged-in browser, so do not enable it as-is for multi-tenant setups.

**Two implementations (Python / Java) — switch with one line**

| | Python (default) | Java |
|--|--|--|
| Engine | `browser_agent.py` subprocess + local HTTP (Playwright Python) | `TLBrowserJavaSkill` in-process (Playwright Java) |
| Prerequisites | `pip install playwright` + `playwright install chromium` | Maven dependency (the build pulls a ~194MB driver-bundle); the first run downloads browsers automatically |
| Switch | `sameClassAs="browserSkill"` ↔ `"browserJavaSkill"` — same parameters, one attribute, either direction | same |

Java-side notes:

- The first run (`Playwright.create()`) installs **all** browsers (chromium + firefox + webkit, ~500MB) and the driver has a hard **10-minute download timeout**; on slow networks pre-install manually (`PLAYWRIGHT_DOWNLOAD_HOST=https://cdn.npmmirror.com/binaries/playwright` with the driver CLI `install`), or set `PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1` to skip and use whatever is already installed. The machine needs write access to `%USERPROFILE%\AppData\Local\ms-playwright`.
- Launchers that set the classpath by hand must include **both** the module's own classes (`aiagent/browser-java/target/classes`) and the 5 Playwright jars (playwright / driver / driver-bundle / jspecify / opentest4j). IDE/Maven runs get them automatically through `tlobject-all`.
- **Form and profile parameters are snapshotted at the first call**: after editing them, `/reload` builds a fresh skill instance (and engine), and the replaced engine is reclaimed at most one `idleTimeoutSeconds` later — idle recycling releases the browser **and** the driver together, exactly like the Python version.
- Each agent instantiates its own skill (two engines); both using the default profile hits Chrome's single-instance lock (same constraint as form ②).
- The Java version ignores the Python-only parameters `interpreter` / `scriptsDir` / `port`.
- Log line: Python prints `Browser mode=…`, Java prints `Browser(java) mode=…`.
- Known cross-version difference remaining: the truncation notice wording on over-long pages differs slightly (semantics equivalent).

**Desktop automation (`desktop` skill) — two implementations (Java / Python), switch with one line**

| | Java (default) | Python (fallback) |
|--|--|--|
| Engine | `TLDesktopJavaSkill` in-process (plain JDK `java.awt.Robot`, zero external dependencies, no subprocess) | `desktop_agent.py` subprocess (pyautogui + mss) |
| Prerequisites | none (JDK built-in; no pip, no JNA, no extra jars) | `pip install pyautogui mss` |
| Switch | `sameClassAs="desktopJavaSkill"` (current demo config) | fallback: `sameClassAs="scriptExecutionSkill"` + `interpreter="python"` + `allowedScriptDir="skills/desktop/scripts"` |

**Actions** (the first 6 match the Python version; the last 6 are Java-only additions):

| Action | Description |
|--------|-------------|
| `screenshot` | Capture the screen (optional region `x`/`y`/`width`/`height`); returns a base64 PNG plus the screen size |
| `click` | Single click (optional `button`: left / right / middle) |
| `type` | Keyboard input — **ASCII only** |
| `move` | Move the mouse |
| `scroll` | Mouse wheel (positive = up, negative = down) |
| `get_screen_size` | Screen size (the coordinate space shared by screenshots and clicking) |
| `double_click` | Double click |
| `drag` | Drag `x1,y1` → `x2,y2` (optional `duration` in ms) |
| `key` | Key combos: `enter` / `ctrl+c` / `alt+tab` |
| `wait` | Wait `ms` milliseconds |
| `get_mouse_position` | Current mouse position |
| `paste` | Clipboard paste (Ctrl+V) — **the way to enter Chinese / non-ASCII text** |

**Parameter**: `maxShotHeight` (default 1080; taller screenshots are scaled down to keep the base64 payload small; 0 = unlimited).

Java-side notes:

- **Chinese input goes through `paste`**: Robot's key-code map limits `type` to ASCII; non-ASCII text is rejected with a hint to use `paste` (writes the system clipboard, then sends Ctrl+V), which handles any Unicode.
- **DPI handling (fail loudly, never mislead)**: at startup two signals are checked (AWT transform scale + screenshot-size cross-check). If the system scaling is above 100% and the JVM is not DPI-aware, pointer/input actions (`move` / `click` / `double_click` / `drag` / `scroll` / `type` / `key` / `paste`) are **rejected** with a fix hint — otherwise the agent would click offset coordinates; `screenshot` / `get_screen_size` / `get_mouse_position` keep working. Fix: set the display scaling to 100%.
- **Zero dependencies**: the module's pom depends only on `tlobject-aiagent-common`; screen capture, mouse and keyboard all go through the JDK's `Robot` (vs pyautogui + mss for the Python version). A hand-written classpath only needs the module's own classes (`aiagent/desktop-java/target/classes`) — no extra jars.
- **Usage**: call `screenshot` first, then `click` / `drag` by the **pixel coordinates** read from the screenshot; the engine lazy-starts on the first call and logs `Desktop(java) engine started: …`.

### 5. How the Configuration Is Organized

```
conf/demo/aiagent/
├── moduleFactory_chat_config.xml     # Factory: includes framework configs + declares app modules
│                                     #   (agentService / chatConsole / auth / output guard …)
├── aiagent_master_config.xml         # Master agent: <agents> roster + <skills> inventory
│                                     #   + providers (models & keys) + msgTools (message tools)
├── aiagent_config.xml                # Class-level defaults for agent modules
├── fileAgent_config.xml              # One per sub-agent: its own providers / skills / agents
├── codeAgent_config.xml
├── priceTeam_config.xml              # Group: <agents> roster (supports role="supervisor")
├── poemWorkflow_config.xml           # Workflow: DAG defined by the expression DSL
├── auth_config.xml                   # Authorization: policies (guest/member/admin) + per-module rules
├── approvalGate_config.xml           # HITL approval: rules keyed by tool function name
├── sessionManager_config.xml         # Session store (file-based or database-based)
├── md/                               # Agent persona & job description (frontmatter + body = systemPrompt)
└── skills/                           # Skills with scripts (browser / desktop)
```

Key points:

- **One `{name}_config.xml` per agent**, self-contained (its own LLM, tools, session policy), no interference
- **Personas live in markdown** (`md/fileAgent.md`, …) and are loaded automatically; the body is the system
  prompt, and an explicit `systemMessage` in the config wins
- **Adding a sub-agent = one config file + one line in the master's `<agents>`** — no Java code changes

### 6. Suggested Learning Path

1. `mvn clean install -DskipTests` → `aistart.bat` → chat a bit, feel the description routing
2. Type `/test` — get the framework green with Mock first (no cost, no key, deterministic)
3. Open `aiagent_master_config.xml`, tweak `fileAgent`'s description, restart, watch the routing change
4. Copy `fileAgent_config.xml`, turn it into your own agent, add one line to the master's `<agents>`
5. `/trace` a round to see its stages; `/trace replay` to replay from the middle
6. `aistart-web.bat` and go through the web UI — tool visualization and the approval dialog

---



```bash
# Build the entire AI Agent module
mvn clean install -pl aiagent -am -DskipTests

# Build only the common module
mvn clean install -pl aiagent/common -am -DskipTests

# Run the demo (the demo config must be created first)
mvn exec:java -pl demo/tlobject \
  -Dexec.mainClass="cn.tianlong.java.demo.aiagent.AiAgentDemo"
```

---


## Class Relationship Overview

```
TLParamString (core constants interface)
  └── TLAiAgentParamString (AI constants interface)
        ├── TLAiAgent (master orchestrator)     extends TLBaseModule
        │     └── myConfig (XML parsing)   extends TLModuleConfig
        ├── TLAiContext (context management)   extends TLBaseModule
        ├── TLLlmProvider (abstract Provider) extends TLBaseModule
        │     ├── TLOpenAiProvider     extends TLLlmProvider
        │     │     └── StreamCallback (SSE parsing)
        │     └── TLClaudeProvider     extends TLLlmProvider
        │           └── ClaudeStreamCallback (SSE parsing)
        ├── TLBaseSkill (abstract Skill)    extends TLBaseModule
        │     ├── TLHttpRequestSkill   extends TLBaseSkill
        │     ├── TLFileOperationSkill extends TLBaseSkill
        │     └── TLCodeExecutionSkill extends TLBaseSkill
        └── TLBaseMemory (abstract memory)    extends TLBaseModule
              ├── TLShortTermMemoryModule extends TLBaseMemory
              └── TLLongTermMemoryModule  extends TLBaseMemory

Data POJO (implements Serializable):
  TLConversationHistory, TLToolCall, TLFunctionDefinition, TLMemoryEntry
```

---

## New Feature Modules


### MCP Marketplace and Tool Integration

**Package**: `cn.tianlong.tlobject.aiagent.mcp` — `TLMcpRegistry`, `TLMcpAgent`, MCP client

MCP (Model Context Protocol) tool package marketplace: install external MCP servers as sub-agents, and the LLM delegates calls to them via `delegate_to_*`.

**Console Commands**:

| Command | Description |
|------|------|
| `/mcp search [keyword]` | Search MCP servers (with no arguments, lists all curated entries; curated index + npm online search) |
| `/mcp info <package>` | Show package details (features, tool list, homepage) |
| `/mcp install <package> [name] [--args ...]` | Install as a sub-agent (auto-named, detected at runtime) |
| `/mcp list` | List installed MCP Agents and their status |
| `/mcp remove <name>` | Uninstall an MCP Agent |

**Components**:
- `TLMcpRegistry` — curated index (built-in) + npm online search, the data query layer
- `TLMcpAgent` — MCP bridge Agent (no LLM): connects to an MCP server, auto-discovers tools → expands them into N function defs for the master to delegate to


### Evals Evaluation System

**Package**: `cn.tianlong.tlobject.aiagent.evals` — `TLEvalsModule`

Framework-level automated evaluation: JSON cases + reports, three kinds of Judge (exact match / LLM judge / constraint check).

**Console Commands**:

| Command | Description |
|------|------|
| `/eval suite` | Run all evaluation cases |
| `/eval list` | List available cases |
| `/eval quick` | Quick self-check |
| `/eval run <id>` | Run the specified case |
| `/eval cascade [agent]` | Cascade evaluation (multi-target, multi-call mode) |

`TLAgentService.doEval` only does routing + result-summary formatting; all evaluation logic lives inside the evals module.

**Reports**: every run produces two files — `eval_report_*.json` (machine-readable, used for baseline comparison) and a same-named `.md` (human-readable: verdict + result table + regressions/improvements + failure details). The console prints a summary; the web UI renders the full report inline.

**Baseline comparison (regression detection)**: each run is compared case-by-case against the previous report, reporting **regressions** (passed before, fails now) and **improvements** — answering "did this break just now, or was it already broken?". When no baseline is available, or the baseline targets a different agent, the report marks `baselineFound=false` — "nothing to compare against" and "compared, no regressions" are different things, and conflating them would give you a false green.

**Gate**: an optional machine verdict answering "can this ship?". Configured in `evals_config.xml`:

```xml
<gatePassRate value="0.9"/>        <!-- pass-rate threshold; 0 = disabled -->
<gateMaxRegressions value="0"/>    <!-- allowed regressions; <0 = don't check -->
```

The gate passes when the pass rate meets the threshold **and** the regression count is within the limit. Cases with `metadata.stability != "stable"` are excluded from both sides — one flaky case would otherwise turn the gate red at random, and people would stop looking at it. The verdict is returned as `gatePassed` / `gateEnabled` / `gateFailures` and printed by the console, without changing the `RESULT` semantics.

> The gate is a **verdict signal, not a runtime barrier**: it blocks no agent calls. It gives you and your scripts a clear pass/fail. Whoever uses it pulls the trigger (or checks the exit code in a script).

**Headless entry point**: `EvalGateCli` in the `demo` module — runs the test layer first (mocked, free), then the evaluation layer if that passes, and reports via exit code (`0`=pass / `1`=gate failed / `2`=startup or execution error), so it can be wired into scripts or scheduled tasks.

> See `aiagent/common/src/main/java/cn/tianlong/tlobject/aiagent/evals/README.md` for the case format, judge options and common pitfalls.


### Unit Tests /test

**Package**: `cn.tianlong.tlobject.aiagent.test` — `TLAgentTestModule`, `TLMockProvider`, `TLEchoSkill`, `TLSleepSkill`

Deterministic unit tests (driven by the Mock Provider, zero network, reproducible results). Covers **40 scenarios**, including the doChat main loop, multi-round conversation, tool calls (single/parallel/timeout), streaming chat, cancellation, session recovery, checkpoints and approvals, group/workflow orchestration (including vote), and the shared board / structured plan tool chains.

**Console Commands** (available once the chat application has the test module configured):

| Command | Description |
|------|------|
| `/test` | Run all tests (11 built-in scenarios + custom cases) |
| `/test list` | List available test cases |
| `/test <caseName>` | Run a single scenario (e.g. `/test basicChat`) |

**Test reports**: each run writes `test_report_*.{json,md}` to `data/aitest/reports/`, sharing the same format as evaluation reports and compared against the previous one for regressions/improvements. On failure the caller reports `11/12 passed (1 failed: 11-intent cache)` rather than a bare "unknown error".

**Key Points for Wiring the Chat Application** (`conf/demo/aiagent/`):
- The test target is an **independent `aiagent` instance** (`aiagent_config.xml`), fully isolated from the master `aiagent_master`: switching tests to mockProvider does not affect real conversations, and sessions use the file-based sessionManager without polluting `/sessions`
- `caseFile` in `agentTestModule_config.xml` points to `agentTest_cases.xml` (custom cases driven by XML configuration)
- The two demo config directories (`conf/demo/aiagent/` and `conf/demo/aitest/`) are independent of each other and share only the common `conf/tlobject/` layer


### HITL Human Approval

**Package**: `cn.tianlong.tlobject.aiagent.approval` — `TLApprovalModule` (approvalGate), `TLApprovalRequest`, `ConsoleReviewer`, `IApprovalReviewer`

High-risk tool operations require human approval before they are executed.

**Rule Configuration** (`approvalGate_config.xml`, global singleton):
```xml
<!-- The key is the LLM function name (e.g. file_operation), not the module name (fileOperationSkill)!
     tool:op → the specified operation of that tool requires approval; tool → all operations require approval -->
<approvalRules value="file_operation:delete, file_operation:write"/>
```

**How to Enable**: each Agent sets `<approvalModule value="approvalGate"/>` in its own config (enabled for fileAgent/codeAgent; not enabled for master — approval is pushed down to the sub-agents that perform sensitive operations).

**Console Interaction**: approval dialogs are published via `msgBus` (topic `approvalEvent`); the console subscribes with `registBus` at startup and renders them itself, so the approval module and the console have zero direct dependency. Commands:

```
/approve approve:ID        approve
/approve reject:ID:reason     reject
```

**Rejection Semantics (Important)**:
- Rejection is a **structured flag** propagated level by level along the delegation chain (`doChat` returns the `rejected`/`rejectReason` parameters → `ToolExecutor` recognizes the sub-module rejection → the parent agent rolls back and stops the loop); it does not rely on the LLM understanding the wording
- **Session-level rejection memory**: within the same session, once a given (tool + parameters) combination has been rejected, later requests are rejected directly without showing the dialog again; a different session or different parameters goes through normal approval


### Session Management and Checkpoint Resume

- `TLSessionManager` — file-based (JSONL incremental storage, isolated under `data/{userId}/`)
- `TLDatabaseSessionManager` — database-based (two tables: ai_sessions + ai_session_rounds)
- **Checkpoint resume**: the Agent side sets `enableCheckpoint=true` and the SessionManager persists to disk; after a mid-loop interruption the console shows the `⚠ prompt /resume`

**Console Commands**:

| Command | Description |
|------|------|
| `/sessions` | List all historical sessions |
| `/continue [id]` | Continue a historical session (without an id, resumes the most recent one) |
| `/resume` | Resume an unfinished mid-loop checkpoint session |


### Database User Module (aiagent/user-java)

- `TLUserModule` (factory name `dbUserModule`, `singleton="true"`, direct `classfile` + `necessary="yes"`)
- Table `ai_users` declared in `database_config.xml` (SQLite active / MySQL standby)
- Seeds when the table is empty: `admin/123456`, `tianlong/123456`, `console_user` (no password), `dongq`/`xiaoming` (console-only)
- Web: login/register/profile/avatar; Manage page -> Users / Registration (admin role)
- Registration management (admin): enable/disable self-registration, require admin approval, and
  enable/disable the login/registration captcha. A pending account is `status=2` (approve → 1 /
  reject → 0; login returns `errorCode=pending_approval`). All three switches persist in
  `ai_settings` (read/write via `BeanTable.getAll/replace`; a missing table soft-fails and falls
  back to the `allowSelfRegister` / `registerNeedApproval` / `loginCaptcha` module params;
  DB rows override the config params per key). `/api/session` exposes the flags; when approval is
  required the registration UI shows a notice and does not auto-login.
- PBKDF2 passwords, multi-role + group, status/last login, admin protections, audit logs
- CSRF: same-origin `Origin`/`Referer` + session `X-CSRF-Token` (scripts must fetch it from `/api/login` or `/api/session`); session cookie `HttpOnly; SameSite=Lax`
- Purge user data (admin, `/api/usersPurge`, confirm by typing the login name): stops scheduled/background tasks and pending approvals, waits for running agents to finish, then deletes sessions (including `task_*`), memory, token stats, the inbox, and the `workspace`/`data`/`documents` trees — and **last** the account row. Shared directories and global traces are untouched; any critical failure keeps the account and returns per-step counts so the operation can be retried. The ordinary "Delete" button still removes only the account record.
- Console `-u`: passwordless but validates existence/enabled; an invalid user enters the unlogged-in prompt (no exit) — `/login <userId>` retries, `/shutdown` stops the app
- Self-test: `TLUserModuleSelfTest` (114 checks) + `TLUserDataFilePurgerSelfTest` (13 checks)

### Web Interaction Window (aiagent/webui)

`AIStart -web` (or `aistart-web.bat`) starts both the console and the Web window in the same process:
Open `http://localhost:58080/webui/chat.html` in a browser (change the port in the jettyServer parameter of `moduleFactory_chat_web_config.xml`).

- Login: database-backed users (`ai_users` via `dbUserModule`); demo accounts admin/tianlong (password 123456), `console_user` has no password and cannot log in via the Web UI.
  A 4-digit numeric image captcha (`/api/captcha`, JDK-drawn `TLCaptcha`, no third-party library) is
  required for both login and registration. The switch lives in **Manage page -> Registration ->
  "login/registration captcha"**, persisted in `ai_settings` and applied immediately (no restart);
  the default comes from `dbUserModule.loginCaptcha` (config fallback), and the webui module's
  `captchaTtlSeconds` controls the TTL. Captchas are session-based and invalidated on failure;
  after a successful registration a 60s one-shot pass lets the automatic login skip the captcha
- Chat: streaming (fetch-SSE) / non-streaming, the reasoning process can be collapsed, and the final line shows token statistics
- Command panel (graphical; everything goes through the existing agentService actions):
  - Session: list/continue/switch/clear/checkpoint resume
  - Agent/Skill: list, /param parameter view, install (skill/agent/baseSkill), uninstall, reload
  - MCP marketplace: search/info/install/list/remove
  - Evaluation: suite/list/quick/run/cascade; tests: list/all/single case
  - Tracing: /trace, /stats, /stats all, /stats agent
- Approval: approval requests are pushed to a browser dialog via SSE; you can edit the parameters before approving or rejecting
- User isolation: the login identity is passed through to agentService, and sessions and memory under data/{uid}/ are isolated per user
- Mobile: `mobile.html` + `mobile.css` + `mobile.js` share the same DOM as `chat.html` and reuse the same
  `app.js`. The session pane becomes a left drawer, low-frequency header actions move into a bottom
  "More" sheet, the settings/debug panel goes full-screen, and `visualViewport` handles the soft keyboard.
  Opening `/webui/chat.html` from a phone UA automatically redirects to `/webui/mobile.html`
  (query/hash preserved); `localStorage.tlweb_view='desktop'` forces the desktop page (a floating
  "Mobile" entry appears at the top-left), and the mobile "More" sheet / login page also link back to
  the desktop page. Android tablets and iPads without the `Mobile` token stay on the desktop page.
- Themes: `style.css` uses CSS variables for the whole palette (dark values unchanged) with
  `html[data-theme="light"]` overrides; `theme.js` reads `localStorage.tlweb_theme` synchronously in
  `<head>` to avoid a flash of the wrong theme. The header and login page have a ☀/🌙 toggle; the
  default is dark and the choice is remembered per device. `manage.html` stays dark.
- Static files: `mobile.html` / `mobile.css` / `mobile.js` / `theme.js` live next to `chat.html` /
  `style.css` under `{configDir}/webui/`. When adding dialogs/elements, keep the DOM/ID sets of
  `chat.html` and `mobile.html` in sync (`smoke/webui_mobile_check.py` asserts the drift). Smoke tests:
  `python smoke/webui_theme_check.py` (37) / `python smoke/webui_mobile_check.py` (32).
- Implementation: TLWebChatModule (business logic; API routed via TLServletDispatch + urlMap) + the generic servletutils `TLStaticFileServlet` (only `/` redirect and `/webui/*` static resources, mounted via TLJettyServer extraServlets with `?k=v` init parameters).
- Static pages are application assets: `{configDir}/webui/` (demo source `demo/tlobject/src/main/resources/conf/demo/aiagent/webui/`, runtime `demo/tlobject/target/classes/conf/demo/aiagent/webui/`). The servlet checks the filesystem first and falls back to classpath `/webui/`; 404 JSON includes `staticRoot` / `looked`. Parameters: `root`, `fallbackClasspath`, `indexRedirect`, `welcomeFile`, `cacheControl`.


### Background Tasks and Parallel Sessions

**Background tasks** (`kind=background`) keep long-running work from blocking a conversation: the task
starts asynchronously, the main session stays free, and the result is delivered back into the
originating session when it finishes. They share one record store and engine with scheduled tasks
(the `schedule_task` skill, persisted to `data/<userId>/scheduled_tasks/<ownerAgent>.json`).
(On application restart, background tasks that were still running are marked "interrupted" and the
user is notified — they never linger as "running".)

- **LLM usage**: just say "analyze X in the background" (or "this is slow, run it in the background");
  the LLM calls `schedule_task` with `kind=background`. The task runs in a dedicated execution
  session (`task_*`) and does not occupy the current conversation turn.
- **UI usage**:
  - The "run in background" toggle next to the input box executes the message as a background task
    and releases the input immediately
  - Task card: click to watch the live process (streamed output / tool calls) and stop it at any time
  - Left session bar: ● = running (locally busy or server-side running count), ○ = unread results;
    switching sessions does not interrupt background streams
- **Delivery**: idle originating session → injected directly into the transcript; busy session →
  appended at the end of the current round; browser closed / user offline → inbox (shown at next
  login). Console `/tasks` lists and stops tasks (the web UI has a task overlay too).
- **Limits**: `maxConcurrentTasks` (default 3) caps concurrently running background tasks per user —
  over-limit creations get a structured rejection; `taskStaleMinutes` (default 30) is a stale-run
  watchdog that force-finishes runaway tasks.

### Workflow Orchestration and Field-level Merge (TLAgentWorkflow)

A **workflow** describes a multi-agent pipeline as a DAG: every node has a concrete module declaration in `<modules>`
(Agent / merge `mergeNode` / approval `approvalNode`), edges declare dependencies, and the engine derives the execution order automatically. Nodes/edges have three sources (highest to lowest priority):

```
msg.expression > msg.nodes/edges > workflow <expression> > workflow <nodes>/<edges>
```

The expression form is the most common entry point and is more concise than hand-writing nodes/edges; the graph lives in a top-level `<workflow>` block:

```xml
<modules>
    <module name="poetA" sameClassAs="aiagent" .../>
    <module name="poetB" sameClassAs="aiagent" .../>
    <module name="poetc" sameClassAs="aiagent" .../>
    <module name="mergedPoems" sameClassAs="mergeNode"/>   <!-- merge point -->
</modules>

<workflow>
    <expression value="(poetA &amp;&amp; poetB) as mergedPoems -> poetc"/>
</workflow>
```

> `mergeNode` / `approvalNode` are concrete built-in control-node module classes (aliases registered), but they do not run as Agents or call the LLM:
> the host marks the same-named node as JOIN/APPROVAL before initialization, and the engine calls the module's `merge`/`evaluate` action
> when it reaches the control node (merging and approval decisions are implemented in the module); suspension/snapshot semantics remain in the engine.
> Every id in an expression should have a `<modules>` declaration, just like ordinary nodes.

| Syntax | Meaning |
|------|------|
| `A && B` | Parallel: both A and B run, and execution continues once both complete (a merge node is generated automatically) |
| `A \|\| B` | Fallback: B runs only if A fails |
| `A -> B` | Sequential: B waits for A to finish, and A's output body is merged into B's prompt |
| `if (A.score > 0.5) B else C` | Value branch |
| `(A && B) as mergedPoems` | Names the merge point; declare its strategy with `sameClassAs="mergeNode"` in `<modules>` (see below) |

> **There are no loops**: the engine is a pure acyclic DAG (topological sort and in-degree
> counting both rest on acyclicity; back edges would invalidate the "each node runs once"
> completion set, the live-incoming-edge counting, and the accumulating state merge).
> Iteration is handled at **other layers**: the ReAct loop inside an agent (tool calls repeat
> until none are needed), a group supervisor sending work back, and node-level
> `onFailure="retry"`. A mistyped node `type` (e.g. `loop`) warns and skips the node instead
> of silently degrading it to a plain agent node.

#### A Node's Result Travels Over Three Channels

This is essential to understanding what merge can and cannot change:

| Channel | Content | Managed by | When it runs |
|------|------|--------|--------|
| ① args field merge | `issues` / `score` etc., **field by field** | **Configurable Reducer** | On every node entry |
| ② `upstreamResponses` | list of `【nodeName】\nbody` | Framework fixed logic | On every node entry |
| ③ Final summary `AI_P_RESPONSE` | Re-scans all node outputs and concatenates them | Framework fixed logic | Once, at workflow wrap-up |

**A merge point such as mergedPoems always runs ② on every entry** — the bodies of both upstreams are collected into `upstreamResponses`, each carrying the `【nodeName】`
prefix to distinguish their sources, and downstream nodes concatenate them into the `userMessage`. This is hard-coded by the framework and is independent of whether a Reducer is configured.
**Ordinary agents such as poetA/poetB produce only `aiResponse`**, so their results actually travel over channel ②.

#### Field-level Merge (mergeFields): It Changes Channel ①

When multiple upstreams produce **parameters with the same name** (for example, two check nodes each returning `issues`), channel ① defaults to overwrite —
the later one wins over the earlier one. Declare the merge point as a mergeNode control module with `mergeFields` to accumulate them:

```xml
<modules>
    <module name="mergedPoems" sameClassAs="mergeNode"
            mergeFields="issues:append, score:min"/>
</modules>
<workflow>
    <expression value="(poetA &amp;&amp; poetB) as mergedPoems -> poetc"/>
</workflow>
```

Format: `mergeFields="<field>:<strategy>(, <field>:<strategy>)*"`; the merge point is the name in `as`, or a static join node id.
Both modes require a matching `<module sameClassAs="mergeNode" .../>` declaration:

| Mode | Where the merge point comes from | How to address it |
|------|-------------|---------|
| Expression | auto-generated by `&&` / `\|\|` / `if` | `(A && B) as mergedPoems` → declare the `mergedPoems` mergeNode module |
| Static nodes | a hand-written `<node id="merge" type="join"/>` | declare the `merge` mergeNode module (the id is the name) |

Static mode needs no `as`; without a mergeNode module it uses the default merge, and there is no "named but unconfigured" warning.

| Strategy | Behavior |
|------|------|
| `lastWriteWins` / `last` / `overwrite` | Last write wins (default) |
| `append` | Append to the list (a single value is added as one element) |
| `min` / `max` / `sum` | Numeric merge, **string numbers are accepted**, dirty values are ignored without throwing |
| `or` / `and` | Boolean merge |
| `mapMerge` | Shallow Map merge |
| `setUnion` | Deduplicated union |
| `adaptive` | Type-adaptive (default): List/Set are appended, everything else is overwritten |

> `append` **always produces a List** (a single value is wrapped as a one-element list). It is only
> invoked when there are 2+ upstreams, so a single upstream never gets wrapped.

**Custom strategies**: when the ten built-ins are not enough, implement `TLStateReducer` and write
the fully-qualified class name (must be public, have a no-arg constructor, and be stateless):

```java
public class LongestReducer implements TLStateReducer {
    @Override
    public Object reduce(Object existing, Object incoming) {
        String a = existing != null ? existing.toString() : "";
        String b = incoming != null ? incoming.toString() : "";
        return a.length() >= b.length() ? a : b;      // keep the longer one
    }
}
```

```xml
<module name="mergedPoems" sameClassAs="mergeNode"
        mergeFields="issues:cn.your.pkg.LongestReducer"/>
```

Rule: a value containing `.` is loaded as a class name; one without is resolved as a built-in
strategy name — so a typo like `appendd` still reports the available built-ins instead of being
mistaken for a class name.

**Fields that are not declared fall back to the default (adaptive)**: list-like values are appended without losing data, while scalars are still overwritten (unchanged from before the rework).

#### Approval Node (approvalNode)

An approval point is also a concrete control module in `<modules>`; `message` is shown in the approval dialog:

```xml
<modules>
    <module name="confirmSummary" sameClassAs="approvalNode"
            message="Confirm generating the summary?"/>
</modules>
<workflow>
    <expression value="(poetA &amp;&amp; poetB) as mergedPoems -> confirmSummary -> poetc"/>
</workflow>
```

The engine suspends before submitting the node (`INTERRUPTED` / `APPROVAL_REQUIRED`, node stays READY). The tool-call path waits for a human decision:
approve continues to completion and returns the result to the original conversation; reject stops at the previous node's completed state and can be approved again later.
Workflows with approval nodes require `checkpointEnabled=true`. The approval dialog's **Approval content** is generated by the approvalNode's
`buildApprovalContext` (default: upstream/merged body plus merge fields); subclass `TLWorkflowApprovalNode` to customize it
(the demo `PoemApprovalNode` shows per-poem line/character counts plus the body). Content is not stored in snapshots.

#### Upstream Type Contract

**For a given field name, every upstream node should return the same type** — collections with
collections, scalars with scalars. `adaptive` rests on exactly this premise: same-type collections
append, same-type scalars overwrite.

When types disagree (say one upstream returns `"timeout"` and another returns `["a","b"]`), the
merge result is decided by the type of **whichever value arrives first** — the same pair of types
yields different results depending on arrival order (scalar→list overwrites, list→scalar appends).
That is an **upstream contract violation**: the engine emits a WARN after the workflow finishes
(with the field name and both types) but **does not change the merge behavior**. Fix the upstream
node rather than relying on a merge strategy to paper over it — that would only hide the problem.

#### Which Fields Can Be Merged

The field name = **the parameter name in the message produced by the upstream node** (the args key of `TLMsg`). An ordinary LLM agent returns only
a single `aiResponse` body, so for field-level merge to be useful the upstream must be a node that carries business parameters in addition to `aiResponse` —
for example a skill node (its result goes into `AI_P_SKILLOUTPUT`), or a custom node (whatever `TLMsg.setParam` writes is what you get).

Reserved fields (configuring them produces a WARN and is ignored):

| Field | Reason |
|------|------|
| `aiResponse` / `upstreamResponses` | Framework body channel (②), exclusively owned by the framework |
| Final summary | Re-scanned from node outputs at wrap-up (③), does not go through merge |

#### Three Easy Pitfalls

1. **`as` names a merge point but no mergeNode module exists** — naming signals "I want to configure it"; without
   `<module name="<name>" sameClassAs="mergeNode" mergeFields="..."/>` a WARN is emitted at startup and the default merge is used.
   If you don't need customization, don't write `as`.
2. **`as` can only name a merge point** — what follows must resolve to a `JOIN` (generated by `&&`/`||`/`if`),
   and naming a single node or a condition node causes a compile error.
3. **It works the same in expression mode and static node mode** — `as` names a generated node; in static mode you simply use
   the id of `<node id="...">` as the merge point name. Both modes need a matching mergeNode module for strategies.

Configuration errors are all reported or warned about at **load time** (unknown strategy name / reserved field / no merge point with that name / wasted naming);
they never wait until runtime to surface as "a field was silently overwritten".
