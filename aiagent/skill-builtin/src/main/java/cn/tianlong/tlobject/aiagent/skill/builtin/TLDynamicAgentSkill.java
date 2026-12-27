package cn.tianlong.tlobject.aiagent.skill.builtin;

import cn.tianlong.tlobject.aiagent.TLAgentResult;
import cn.tianlong.tlobject.aiagent.TLBaseSkill;
import cn.tianlong.tlobject.aiagent.TLConversationHistory;
import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOError;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 动态任务编排技能（函数名由配置 {@code skillName="dynamic_agent"} 生效）。
 *
 * <p>把「复杂任务 → LLM 动态拆解 → 落盘计划 → 按依赖并行调度执行 → 回写进度/结果 → 可续跑」
 * 这条链路做成一个对主控暴露的工具，现有 Agent 代码零改动：</p>
 * <ul>
 *   <li><b>分解</b>：调 LLM（借 providerAgent 的 provider，经消息 LLM_COMPLETION）把 task 拆成
 *       带 id/instruction/deps/agent 的子任务；输出 JSON，校验 id/依赖/环/数量，不合法重试一次。</li>
 *   <li><b>状态（todo+plan 结合）</b>：结构化计划 JSON 落盘
 *       {@code {dataDir}/{userId}/tasks/{sessionId}.json}（plan 的 id/deps/status/result 语义），
 *       同时渲染成 todo 同款 markdown 写 {@code {sessionId}.md} 并推 msgBus todoEvent
 *       （WebUI 任务清单条零改动复用）。计划按 user+人类会话归属（biz: 派生会话归 rootSessionId）。</li>
 *   <li><b>执行</b>：把待执行子任务转成工作流动态节点/边（子任务 id → 节点 id = planId_taskId，
 *       deps → edges），经 {@code doWorkflow} 消息交给一个工厂级 TLAgentWorkflow 实例执行——
 *       依赖调度/并行/超时/每节点独立会话 id/节点进度都由工作流引擎提供，节点用
 *       sameClassAs + configfile 指向现有 Agent 配置（默认通用 worker，可选 fileAgent/codeAgent）。</li>
 *   <li><b>记录/续跑</b>：工作流返回的 nodeStatus/nodeOutputs 回写每个任务 status/result/error，
 *       节点产出的 files/deletedFiles 汇总透传给父轮（下载框归集）。中断/超时未完成的任务保留
 *       pending，下次 {@code resume=true}（或同会话 task 为空）只重跑未完成任务，已完成不重跑；
 *       上次停在 running 的任务恢复为 pending 重跑。</li>
 * </ul>
 *
 * <h3>消息接口（SKILL_EXECUTE）</h3>
 * <pre>{@code
 *   {task: "复杂任务描述（自包含目标/上下文/完成判据）"}   → 新建计划并执行
 *   {resume: true}                                          → 续跑当前会话未完成的计划
 * }</pre>
 * 会话/用户标识经 systemArgs 传入（执行器已接线）：sessionId / rootSessionId / userId / roundId。
 *
 * <p>身份/路径净化复用 {@link TLTodoSkill#sanitizeId}；落盘路径在 data 目录下（彻底删除用户数据
 * 会自动清理）。写盘用同目录临时文件 + 原子替换。</p>
 */
public class TLDynamicAgentSkill extends TLBaseSkill {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final String WORKER_DEFAULT_CATALOG =
            "worker|aiagent|dynamicWorker_config.xml|通用执行助手（默认）：可读写文件、访问网页、委托公共 Agent 等，适合分析/整理/写作类子任务";

    private String providerAgent = "aiagent_master";
    private String providerModule = "";
    private String workflowModule = "dynamicWorkflow";
    private String dataDir = "data";
    private int maxTasks = 8;
    private int nodeTimeoutMs = 600000;
    private int decomposeMaxTokens = 2048;
    private String decomposeModel = "";
    private String agentCatalog = "";
    private int maxResultChars = 3000;
    private int maxTotalChars = 16000;
    private int decomposeMaxAttempts = 2;

    public TLDynamicAgentSkill() {
        super();
    }

    public TLDynamicAgentSkill(String name) {
        super(name);
    }

    public TLDynamicAgentSkill(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }

    @Override
    protected void setModuleParams() {
        super.setModuleParams();
        if (params != null) {
            if (params.get("providerAgent") != null) providerAgent = params.get("providerAgent").trim();
            if (params.get("providerModule") != null) providerModule = params.get("providerModule").trim();
            if (params.get("workflowModule") != null) workflowModule = params.get("workflowModule").trim();
            if (params.get("dataDir") != null && !params.get("dataDir").trim().isEmpty())
                dataDir = params.get("dataDir").trim();
            maxTasks = intParam(params.get("maxTasks"), maxTasks);
            if (maxTasks < 1) maxTasks = 1;
            if (maxTasks > 16) maxTasks = 16;
            nodeTimeoutMs = intParam(params.get("nodeTimeoutMs"), nodeTimeoutMs);
            if (nodeTimeoutMs < 0) nodeTimeoutMs = 0;
            decomposeMaxTokens = intParam(params.get("decomposeMaxTokens"), decomposeMaxTokens);
            if (decomposeMaxTokens < 256) decomposeMaxTokens = 256;
            if (params.get("decomposeModel") != null) decomposeModel = params.get("decomposeModel").trim();
            if (params.get("agentCatalog") != null) agentCatalog = params.get("agentCatalog");
            maxResultChars = intParam(params.get("maxResultChars"), maxResultChars);
            if (maxResultChars < 200) maxResultChars = 200;
            maxTotalChars = intParam(params.get("maxTotalChars"), maxTotalChars);
            if (maxTotalChars < 1000) maxTotalChars = 1000;
            decomposeMaxAttempts = intParam(params.get("decomposeMaxAttempts"), decomposeMaxAttempts);
            if (decomposeMaxAttempts < 1) decomposeMaxAttempts = 1;
            if (decomposeMaxAttempts > 3) decomposeMaxAttempts = 3;
        }
        if (skillDescription == null || skillDescription.isEmpty()) {
            skillDescription = "把复杂任务动态拆解为带依赖的子任务，并调度子 Agent 按依赖并行执行；"
                    + "任务分解与执行进度落盘（WebUI 任务清单同步显示），可续跑。"
                    + "适用且必须使用的场景：用户要求对多个对象分别/各自处理（多组文件各自合并/整理/翻译、多份材料分别分析再汇总、多个主题分别说明再比较）；"
                    + "需要 2 个及以上可并行或带先后依赖的子任务（如先分别生成两个文件再合并）；需要多个 Agent/工具配合或拆解不确定的复杂任务（综合调研、检查代码并汇总报告）。"
                    + "这类任务不要自己用 todo + fileAgent/file_operation 逐步硬做，应调用本工具统一拆解并并行执行。"
                    + "task=完整任务描述（写清目标、上下文/文件路径、完成判据）；"
                    + "resume=true=继续当前会话未完成的计划（不用带 task）。";
        }
        if (parameterSchema == null || parameterSchema.isEmpty()) {
            parameterSchema = new LinkedHashMap<>();
            Map<String, Object> taskProp = new LinkedHashMap<>();
            taskProp.put("type", "string");
            taskProp.put("description", "完整的复杂任务描述（自包含：目标、上下文/文件路径、完成判据）；resume=true 时可不填");
            parameterSchema.put("task", taskProp);

            Map<String, Object> resumeProp = new LinkedHashMap<>();
            resumeProp.put("type", "boolean");
            resumeProp.put("description", "true=继续当前会话未完成的动态任务计划（无需带 task）");
            parameterSchema.put("resume", resumeProp);
        }
    }

    // ======================== 执行入口 ========================

    @Override
    @SuppressWarnings("unchecked")
    protected TLMsg execute(Object fromWho, TLMsg msg) {
        try {
            Map<String, Object> input = (Map<String, Object>) msg.getMapParam(
                    AI_P_SKILLINPUT, new LinkedHashMap<>());
            if (input.isEmpty()) {
                // 旧式调用兼容：参数平铺在消息上
                input = new LinkedHashMap<>();
                if (msg.containsParam("task")) input.put("task", msg.getParam("task"));
                if (msg.containsParam("resume")) input.put("resume", msg.getParam("resume"));
            }
            String task = asStr(input.get("task"), "").trim();
            boolean resume = parseBool(input.get("resume"), false);

            Ctx ctx = buildCtx(msg);
            Map<String, AgentType> catalog = parseCatalog();
            String defaultAlias = defaultAlias(catalog);

            Path jsonFile = Paths.get(dataDir).resolve(ctx.userId).resolve("tasks").resolve(ctx.sessionId + ".json");
            Path mdFile = Paths.get(dataDir).resolve(ctx.userId).resolve("tasks").resolve(ctx.sessionId + ".md");

            PlanState plan;
            boolean resumed;
            if (resume) {
                plan = loadPlan(jsonFile);
                if (plan == null)
                    return fail("没有可继续的计划：当前会话没有已落盘的动态任务计划（请传 task 新建）");
                String loadErr = validateLoadedPlan(plan);
                if (loadErr != null)
                    return fail("计划文件不可用（" + loadErr + "），无法续跑");
                resumed = true;
            } else if (task.isEmpty()) {
                PlanState existing = loadPlan(jsonFile);
                if (existing != null && validateLoadedPlan(existing) == null && hasUnfinished(existing)) {
                    plan = existing;
                    resumed = true;
                } else {
                    return fail("task 必填：请提供完整的复杂任务描述（继续未完成任务请传 resume=true）");
                }
            } else {
                DecomposeOutcome d = decompose(task, catalog, defaultAlias, ctx);
                if (d.tasks == null) return fail(d.error);
                plan = new PlanState();
                plan.planId = newPlanId();
                plan.goal = task;
                plan.status = "active";
                plan.revision = 1;
                plan.createdAt = System.currentTimeMillis();
                plan.updatedAt = plan.createdAt;
                plan.sessionId = ctx.sessionId;
                plan.rootSessionId = ctx.rootSessionId;
                plan.userId = ctx.userId;
                plan.tasks = d.tasks;
                resumed = false;
                // 先落一份计划（run 前的状态快照）
                savePlan(plan, jsonFile, mdFile, ctx);
            }

            if (resumed) {
                resetInterrupted(plan);
                if (!hasPending(plan)) {
                    plan.status = derivePlanStatus(plan);
                    savePlan(plan, jsonFile, mdFile, ctx);
                    return ok("当前会话的计划没有待执行的任务（状态：" + statusLabel(plan.status) + "）。\n"
                            + buildOutputText(plan));
                }
            }
            return executePlan(plan, ctx, catalog, defaultAlias, jsonFile, mdFile);
        } catch (Exception | IOError e) {
            putLog("DynamicAgentSkill error: " + e, LogLevel.ERROR);
            return fail("执行异常: " + msgOf(e));
        }
    }

    // ======================== 计划执行（工作流调度） ========================

    private TLMsg executePlan(PlanState plan, Ctx ctx, Map<String, AgentType> catalog,
                              String defaultAlias, Path jsonFile, Path mdFile) throws IOException {
        // 依赖的上游已失败/跳过的 pending 任务直接标 skipped（续跑场景）
        propagateDependencyFailures(plan);
        List<TaskState> runnable = new ArrayList<>();
        for (TaskState t : plan.tasks)
            if ("pending".equals(t.status)) runnable.add(t);

        if (runnable.isEmpty()) {
            plan.revision++;
            plan.status = derivePlanStatus(plan);
            savePlan(plan, jsonFile, mdFile, ctx);
            return buildPlanResult(plan, null, null);
        }

        Set<String> runnableIds = new HashSet<>();
        for (TaskState t : runnable) runnableIds.add(t.id);

        Map<String, Map<String, String>> nodes = new LinkedHashMap<>();
        Map<String, String> nodeToTask = new LinkedHashMap<>();
        for (TaskState t : runnable) {
            String nid = plan.planId + "_" + t.id;
            AgentType at = catalog.get(t.agent);
            if (at == null) at = catalog.get(defaultAlias);
            Map<String, String> attrs = new LinkedHashMap<>();
            if (at.sameClassAs != null && !at.sameClassAs.isEmpty())
                attrs.put("sameClassAs", at.sameClassAs);
            if (at.configFile != null && !at.configFile.isEmpty())
                attrs.put("configfile", at.configFile);
            attrs.put("task", effectiveInstruction(plan, t, runnableIds));
            attrs.put("displayName", displayTitle(t));
            // 每个节点独立会话（workflow 派生 {wf}_{node}:{sid}）；noHistory 防同一节点跨运行累积历史
            attrs.put("noHistory", "true");
            if (nodeTimeoutMs > 0) attrs.put("timeout", String.valueOf(nodeTimeoutMs));
            nodes.put(nid, attrs);
            nodeToTask.put(nid, t.id);
        }
        List<Map<String, String>> edges = new ArrayList<>();
        for (TaskState t : runnable) {
            String to = plan.planId + "_" + t.id;
            for (String d : t.deps) {
                if (!runnableIds.contains(d)) continue;
                Map<String, String> e = new LinkedHashMap<>();
                e.put("from", plan.planId + "_" + d);
                e.put("to", to);
                edges.add(e);
            }
        }

        long now = System.currentTimeMillis();
        for (TaskState t : runnable) {
            t.status = "running";
            t.startedAt = now;
            t.finishedAt = 0L;
            t.result = "";
            t.error = "";
        }
        plan.revision++;
        plan.status = derivePlanStatus(plan);
        savePlan(plan, jsonFile, mdFile, ctx);

        TLMsg wfMsg = createMsg().setAction(WORKFLOW_EXECUTE)
                .setParam("userMessage", plan.goal == null ? "" : plan.goal)
                .setParam("nodes", nodes)
                .setParam("edges", edges);
        String wfSid = !ctx.sysSid.isEmpty() ? ctx.sysSid : ctx.sessionId;
        wfMsg.setSystemParam(AI_P_SESSIONID, wfSid);
        String wfRoot = !ctx.sysRoot.isEmpty() ? ctx.sysRoot
                : (!ctx.rootSessionId.isEmpty() ? ctx.rootSessionId : ctx.sessionId);
        wfMsg.setSystemParam("rootSessionId", wfRoot);
        if (!ctx.sysUserId.isEmpty()) wfMsg.setSystemParam("userId", ctx.sysUserId);
        if (!ctx.sysRoundId.isEmpty()) wfMsg.setSystemParam(AI_P_ROUNDID, ctx.sysRoundId);
        if (!ctx.sysAgentName.isEmpty()) wfMsg.setSystemParam(AI_P_AGENTNAME, ctx.sysAgentName);

        TLMsg wfRet;
        try {
            wfRet = invokeWorkflow(wfMsg);
        } catch (Exception e) {
            putLog("dynamic workflow invoke failed: " + e, LogLevel.WARN);
            wfRet = null;
        }
        if (wfRet == null) {
            resetRunningToPending(plan, runnable);
            plan.revision++;
            plan.status = derivePlanStatus(plan);
            savePlan(plan, jsonFile, mdFile, ctx);
            return fail("工作流模块无响应（" + workflowModule + "），本轮未执行子任务。\n"
                    + buildOutputText(plan));
        }

        Map<String, String> nodeStatus = toStringMap(wfRet.getParam("nodeStatus"));
        Map<String, TLMsg> nodeOutputs = toNodeOutputMap(wfRet.getParam("nodeOutputs"));
        if (nodeOutputs == null) nodeOutputs = toNodeOutputMap(wfRet.getParam(WORKFLOW_OUTPUT));

        if ((nodeStatus == null || nodeStatus.isEmpty()) && !wfRet.parseBoolean(RESULT, false)) {
            String err = wfRet.getStringParam("error", wfRet.getStringParam(AI_P_RESPONSE, "工作流执行失败"));
            resetRunningToPending(plan, runnable);
            plan.revision++;
            plan.status = derivePlanStatus(plan);
            savePlan(plan, jsonFile, mdFile, ctx);
            return fail("工作流执行失败：" + err + "\n" + buildOutputText(plan));
        }

        Set<String> files = new LinkedHashSet<>();
        Set<String> deletedFiles = new LinkedHashSet<>();
        long endTs = System.currentTimeMillis();
        for (Map.Entry<String, String> en : nodeToTask.entrySet()) {
            String nid = en.getKey();
            TaskState t = plan.findTask(en.getValue());
            if (t == null) continue;
            String st = nodeStatus != null ? nodeStatus.get(nid) : null;
            TLMsg out = nodeOutputs != null ? nodeOutputs.get(nid) : null;
            if (out != null) {
                addStrings(out.getParam(AI_P_TURN_FILES), files);
                addStrings(out.getParam(AI_P_TURN_DELETED_FILES), deletedFiles);
            }
            if ("DONE".equals(st)) {
                String envIssue = nodeEnvelopeIssue(out);
                if (envIssue != null) {
                    // 节点 Agent 信封非 completed（迭代上限截断/请求澄清/失败等）：
                    // 工作流只看 RESULT 会把它当 DONE，编排层按失败处理，避免下游误以为已完成
                    t.status = "failed";
                    t.error = truncate(envIssue, 2000);
                    t.result = truncate(extractNodeOutput(out), 4000);
                    t.finishedAt = endTs;
                } else {
                    t.status = "done";
                    t.result = truncate(extractNodeOutput(out), 4000);
                    t.error = "";
                    t.finishedAt = endTs;
                }
            } else if (st != null && st.startsWith("FAILED")) {
                t.status = "failed";
                String detail = extractNodeOutput(out);
                t.error = !detail.isEmpty() ? truncate(detail, 2000) : ("节点执行失败（" + st + "）");
                t.result = "";
                t.finishedAt = endTs;
            } else if ("SKIPPED".equals(st)) {
                t.status = "skipped";
                t.error = "未执行（上游任务失败或条件跳过）";
                t.result = "";
                t.finishedAt = endTs;
            } else {
                // 未完成（工作流超时/被中断/无状态）→ 保留 pending，下次 resume 重跑
                t.status = "pending";
                t.startedAt = 0L;
                t.error = "";
            }
        }
        propagateDependencyFailures(plan);
        plan.revision++;
        plan.status = derivePlanStatus(plan);
        savePlan(plan, jsonFile, mdFile, ctx);
        return buildPlanResult(plan, files, deletedFiles);
    }

    // ======================== 分解（LLM） ========================

    private DecomposeOutcome decompose(String task, Map<String, AgentType> catalog,
                                       String defaultAlias, Ctx ctx) {
        Object provider = resolveProviderModule();
        if (!(provider instanceof IObject))
            return DecomposeOutcome.error("LLM Provider 未就绪（providerAgent=" + providerAgent + "）");
        String systemPrompt = buildDecomposeSystemPrompt(catalog, defaultAlias);
        String baseUserPrompt = "原始任务：\n" + task + "\n\n请把上面的任务拆解为子任务，只输出 JSON 对象（{\"tasks\":[...]}），不要其他文字。";
        String lastErr = null;
        int attempts = Math.max(1, decomposeMaxAttempts);
        for (int i = 0; i < attempts; i++) {
            String userPrompt = baseUserPrompt;
            if (lastErr != null) {
                userPrompt += "\n\n注意：你上一次的输出不合法（" + lastErr + "）。请重新只输出合法 JSON，不要解释。";
            }
            LlmOutcome o = callLlm(provider, systemPrompt, userPrompt, ctx);
            if (!o.ok) return DecomposeOutcome.error("任务分解失败：" + o.error);
            ParseOutcome po = parseTasks(o.text, catalog, defaultAlias);
            if (po.tasks != null) return DecomposeOutcome.ok(po.tasks);
            lastErr = po.error;
            putLog("dynamic agent decomposition invalid (attempt " + (i + 1) + "): " + lastErr, LogLevel.WARN);
        }
        return DecomposeOutcome.error("任务分解输出不合法：" + lastErr);
    }

    private LlmOutcome callLlm(Object provider, String systemPrompt, String userPrompt, Ctx ctx) {
        List<TLConversationHistory> input = new ArrayList<>();
        input.add(new TLConversationHistory(TLConversationHistory.Role.system, systemPrompt));
        input.add(new TLConversationHistory(TLConversationHistory.Role.user, userPrompt));
        TLMsg llmMsg = createMsg().setAction(LLM_COMPLETION)
                .setParam(AI_P_MESSAGEHISTORY, input)
                .setParam(AI_P_REASONING_MODE, AI_P_REASONING_MODE_DISABLED)
                .setParam(AI_P_MAXTOKENS, decomposeMaxTokens);
        String traceSid = !ctx.eventSid.isEmpty() ? ctx.eventSid : ctx.sessionId;
        if (!traceSid.isEmpty()) llmMsg.setParam(AI_P_SESSIONID, traceSid);
        if (!ctx.sysRoundId.isEmpty()) llmMsg.setParam(AI_P_ROUNDID, ctx.sysRoundId);
        if (!ctx.sysUserId.isEmpty()) llmMsg.setParam("userId", ctx.sysUserId);
        if (decomposeModel != null && !decomposeModel.isEmpty()) llmMsg.setParam(AI_P_MODEL, decomposeModel);
        try {
            TLMsg result = putMsg((IObject) provider, llmMsg);
            if (result == null) return LlmOutcome.error("LLM 无响应");
            if (!result.parseBoolean(RESULT, false)) {
                String err = result.getStringParam("error", null);
                if (err == null || err.isEmpty()) err = result.getStringParam(AI_P_RESPONSE, "LLM 调用失败");
                return LlmOutcome.error(err);
            }
            String text = result.getStringParam(AI_P_RESPONSE, "");
            if (text == null || text.trim().isEmpty()) return LlmOutcome.error("LLM 返回空内容");
            return LlmOutcome.ok(text);
        } catch (Exception e) {
            return LlmOutcome.error("LLM 调用异常: " + e);
        }
    }

    private String buildDecomposeSystemPrompt(Map<String, AgentType> catalog, String defaultAlias) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是动态任务编排器的【任务分解器】。用户会给出一个复杂任务，你要把它拆成若干个子任务，交给执行代理按依赖关系调度执行。\n\n");
        sb.append("输出要求：只输出一个 JSON 对象，不要 markdown 代码块、不要任何解释或多余文字。格式示例：\n");
        sb.append("{\"tasks\":[{\"id\":\"t1\",\"title\":\"简短标题\",\"instruction\":\"给执行代理的完整任务说明\",\"deps\":[],\"agent\":\"worker\"}]}\n\n");
        sb.append("规则：\n");
        sb.append("1. 子任务数量 1~").append(maxTasks).append(" 个；id 只能由字母/数字/下划线/连字符组成且以字母开头（如 t1、t2），不可重复。\n");
        sb.append("2. 没有依赖的子任务会并行执行；只有真正需要另一个子任务的结果时才在 deps 中写它（如 [\"t1\"]），依赖不能成环。\n");
        sb.append("3. 重要：没有依赖的源子任务会看到「原始任务全文 + instruction」；有依赖的子任务只会看到「上游任务输出 + instruction」，看不到原始任务全文——所以有依赖任务的 instruction 必须自包含所需背景、输入、要做的动作和完成判据，并说明如何使用上游结果。\n");
        sb.append("4. instruction 要具体、可独立执行：写清输入（文件路径/信息）、要做的步骤、完成判据（产出什么、写到哪）；需要产出文件时写明文件名/路径要求。\n");
        sb.append("5. agent 必须从以下可用执行代理中选择一个（不填默认 ").append(defaultAlias).append("）：\n");
        for (AgentType at : catalog.values()) {
            sb.append("   - ").append(at.alias).append("：").append(at.description).append('\n');
        }
        sb.append("6. 合理粒度：通常 2~4 个子任务，能并行的尽量并行；同一类操作按对象分组即可（如 groupA 一个任务、groupB 一个任务、必要时再加一个简短汇总/校验任务），不要再额外拆出「清点目录/生成中间清单/写校验报告」等步骤，除非用户明确要求验收报告。\n");
        sb.append("7. 每个子任务必须有明确产出（分析结论/文件/报告/数据），最终能汇总回答用户。\n");
        sb.append("8. 子任务指令要简短、可直接执行：直接写明要处理的文件/目录（精确路径）与输出文件；下游任务需要数据时可直接读取源文件，不要要求先生成中间清单文件再让下游读取；不要要求做字节级/二进制/编码行尾探测或写临时探测脚本（执行代理没有通用代码执行能力）。\n");
        sb.append("9. 只允许操作任务中明确给出的目录/文件或用户工作区内的相关路径；不要在指令里要求搜索上级目录或整个工作区（越界会触发人工路径审批而阻塞）。\n");
        List<String> hints = new ArrayList<>();
        if (catalog.containsKey("file")) hints.add("文件创建/读取/修改/合并/整理/Word/流程图类子任务必须用 file（不要用 worker 做文件读写）");
        if (catalog.containsKey("code")) hints.add("需要写并运行代码计算/验证的用 code");
        if (catalog.containsKey("worker")) hints.add("分析、写作、综合、知识整理类用 worker");
        if (!hints.isEmpty())
            sb.append("10. 代理选择：").append(String.join("；", hints)).append("（仅限上面可用列表）。\n");
        sb.append("11. 不要自行加码：用户没要求的编码/BOM/字节级/备份改名/校验报告等额外约束不要写进 instruction；按用户要求产出文件或结论即可，保持任务简单。\n");
        return sb.toString();
    }

    private ParseOutcome parseTasks(String raw, Map<String, AgentType> catalog, String defaultAlias) {
        String json = extractJsonObject(raw);
        if (json == null) return ParseOutcome.error("未找到 JSON 对象");
        JsonObject root;
        try {
            JsonElement el = JsonParser.parseString(json);
            if (el == null || !el.isJsonObject()) return ParseOutcome.error("顶层不是 JSON 对象");
            root = el.getAsJsonObject();
        } catch (Exception e) {
            return ParseOutcome.error("JSON 解析失败: " + e.getMessage());
        }
        JsonElement tasksEl = root.get("tasks");
        if (tasksEl == null || !tasksEl.isJsonArray()) return ParseOutcome.error("缺少 tasks 数组");
        JsonArray arr = tasksEl.getAsJsonArray();
        if (arr.size() == 0) return ParseOutcome.error("tasks 为空");
        if (arr.size() > maxTasks) return ParseOutcome.error("子任务数量 " + arr.size() + " 超过上限 " + maxTasks);
        List<TaskState> tasks = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < arr.size(); i++) {
            JsonElement el = arr.get(i);
            if (el == null || !el.isJsonObject()) return ParseOutcome.error("tasks[" + i + "] 不是对象");
            JsonObject o = el.getAsJsonObject();
            String id = jsonString(o.get("id")).trim();
            if (id.isEmpty()) return ParseOutcome.error("tasks[" + i + "] 缺少 id");
            if (!id.matches("[A-Za-z][A-Za-z0-9_-]{0,31}"))
                return ParseOutcome.error("任务 id 不合法: " + id + "（只能字母/数字/下划线/连字符，以字母开头，最长32）");
            if (!ids.add(id)) return ParseOutcome.error("任务 id 重复: " + id);
            String instruction = jsonString(o.get("instruction")).trim();
            if (instruction.isEmpty()) return ParseOutcome.error("任务 " + id + " 缺少 instruction");
            if (instruction.length() > 4000) instruction = instruction.substring(0, 4000);
            String title = jsonString(o.get("title")).replaceAll("\\s+", " ").trim();
            if (title.isEmpty()) title = id;
            if (title.length() > 60) title = title.substring(0, 60);
            String agent = jsonString(o.get("agent")).trim();
            if (agent.isEmpty()) agent = defaultAlias;
            if (!catalog.containsKey(agent))
                return ParseOutcome.error("任务 " + id + " 的 agent 不在可用列表: " + agent
                        + "（可用: " + catalog.keySet() + "）");
            TaskState t = new TaskState();
            t.id = id;
            t.title = title;
            t.instruction = instruction;
            t.agent = agent;
            JsonElement depsEl = o.get("deps");
            if (depsEl != null && !depsEl.isJsonNull()) {
                if (depsEl.isJsonArray()) {
                    for (JsonElement d : depsEl.getAsJsonArray()) {
                        String ds = jsonString(d).trim();
                        if (!ds.isEmpty() && !t.deps.contains(ds)) t.deps.add(ds);
                    }
                } else if (depsEl.isJsonPrimitive()) {
                    for (String ds : jsonString(depsEl).split(",")) {
                        ds = ds.trim();
                        if (!ds.isEmpty() && !t.deps.contains(ds)) t.deps.add(ds);
                    }
                } else {
                    return ParseOutcome.error("任务 " + id + " 的 deps 不是数组");
                }
            }
            tasks.add(t);
        }
        String depErr = validateDependencyGraph(tasks);
        if (depErr != null) return ParseOutcome.error(depErr);
        return ParseOutcome.ok(tasks);
    }

    private static String extractJsonObject(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.startsWith("```")) {
            int nl = s.indexOf('\n');
            if (nl >= 0) s = s.substring(nl + 1);
            int end = s.lastIndexOf("```");
            if (end >= 0) s = s.substring(0, end);
            s = s.trim();
        }
        int a = s.indexOf('{');
        int b = s.lastIndexOf('}');
        if (a < 0 || b <= a) return null;
        return s.substring(a, b + 1);
    }

    private static String jsonString(JsonElement el) {
        if (el == null || el.isJsonNull()) return "";
        if (el.isJsonPrimitive()) return el.getAsString();
        return "";
    }

    private static String validateDependencyGraph(List<TaskState> tasks) {
        Map<String, TaskState> byId = new LinkedHashMap<>();
        for (TaskState t : tasks) byId.put(t.id, t);
        for (TaskState t : tasks) {
            for (String d : t.deps) {
                if (d.equals(t.id)) return "任务 " + t.id + " 不能依赖自己";
                if (!byId.containsKey(d)) return "任务 " + t.id + " 的依赖不存在: " + d;
            }
        }
        Map<String, Integer> color = new HashMap<>();
        for (TaskState t : tasks) {
            String cycle = dfsCycle(t.id, byId, color);
            if (cycle != null) return "任务依赖存在环: " + cycle;
        }
        return null;
    }

    private static String dfsCycle(String id, Map<String, TaskState> byId, Map<String, Integer> color) {
        Integer c = color.getOrDefault(id, 0);
        if (c == 1) return id;
        if (c == 2) return null;
        color.put(id, 1);
        TaskState t = byId.get(id);
        if (t != null) {
            for (String d : t.deps) {
                String cyc = dfsCycle(d, byId, color);
                if (cyc != null) return id + "→" + cyc;
            }
        }
        color.put(id, 2);
        return null;
    }

    // ======================== 计划落盘 / 视图 ========================

    private Ctx buildCtx(TLMsg msg) {
        Ctx c = new Ctx();
        c.sysSid = asStr(msg.getSystemParam(AI_P_SESSIONID, ""), "");
        c.sysRoot = asStr(msg.getSystemParam("rootSessionId", ""), "");
        c.sysUserId = asStr(msg.getSystemParam("userId", ""), "");
        c.sysRoundId = asStr(msg.getSystemParam(AI_P_ROUNDID, ""), "");
        c.sysAgentName = asStr(msg.getSystemParam(AI_P_AGENTNAME, ""), "");
        String sidForFile = c.sysSid.isEmpty() ? "default" : c.sysSid;
        if (sidForFile.startsWith(INTERNAL_SESSION_PREFIX) && !c.sysRoot.isEmpty()) {
            c.eventSid = c.sysRoot;   // 派生业务会话（biz:<sid>）的清单归到人类根会话
            sidForFile = c.sysRoot;
        } else {
            c.eventSid = c.sysSid;
        }
        c.eventRoot = c.sysRoot;
        c.eventUserId = c.sysUserId;
        c.sessionId = TLTodoSkill.sanitizeId(sidForFile, "default");
        c.rootSessionId = c.sysRoot.isEmpty() ? "" : TLTodoSkill.sanitizeId(c.sysRoot, "default");
        String uid = c.sysUserId.isEmpty() ? "default" : c.sysUserId;
        c.userId = TLTodoSkill.sanitizeId(uid, "default");
        if (c.eventSid.isEmpty()) c.eventSid = c.sessionId;
        if (c.eventUserId.isEmpty()) c.eventUserId = c.userId;
        return c;
    }

    private void savePlan(PlanState plan, Path jsonFile, Path mdFile, Ctx ctx) throws IOException {
        plan.updatedAt = System.currentTimeMillis();
        atomicWrite(jsonFile, GSON.toJson(plan));
        String rendered = renderPlanText(plan);
        String md = "# 任务清单（sessionId=" + ctx.sessionId + ", userId=" + ctx.userId + "）\n\n" + rendered;
        atomicWrite(mdFile, md);
        publishTodoEvent(rendered, plan, ctx);
    }

    private PlanState loadPlan(Path file) {
        try {
            if (!Files.exists(file)) return null;
            String content = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            PlanState p = new Gson().fromJson(content, PlanState.class);
            return (p != null && p.tasks != null) ? p : null;
        } catch (Exception e) {
            putLog("dynamic plan load failed: " + file + " err=" + e, LogLevel.WARN);
            return null;
        }
    }

    private static String validateLoadedPlan(PlanState plan) {
        if (plan == null || plan.tasks == null) return "计划为空";
        if (plan.planId == null || plan.planId.isEmpty()) return "缺少 planId";
        Set<String> ids = new HashSet<>();
        for (TaskState t : plan.tasks) {
            if (t == null || t.id == null || t.id.isEmpty()) return "存在缺少 id 的任务";
            if (!ids.add(t.id)) return "任务 id 重复: " + t.id;
            if (t.status == null) t.status = "pending";
            if (t.deps == null) t.deps = new ArrayList<>();
            if (t.agent == null || t.agent.isEmpty()) t.agent = "worker";
            if (t.instruction == null) t.instruction = "";
            if (t.title == null) t.title = t.id;
            if (t.result == null) t.result = "";
            if (t.error == null) t.error = "";
        }
        if (plan.goal == null) plan.goal = "";
        return null;
    }

    private static boolean hasPending(PlanState plan) {
        for (TaskState t : plan.tasks) if ("pending".equals(t.status)) return true;
        return false;
    }

    private static boolean hasUnfinished(PlanState plan) {
        for (TaskState t : plan.tasks)
            if ("pending".equals(t.status) || "running".equals(t.status)) return true;
        return false;
    }

    private static void resetInterrupted(PlanState plan) {
        boolean changed = false;
        for (TaskState t : plan.tasks) {
            if ("running".equals(t.status)) {
                t.status = "pending";
                t.startedAt = 0L;
                t.error = "";
                changed = true;
            }
        }
        if (changed) plan.revision++;
    }

    private static void propagateDependencyFailures(PlanState plan) {
        boolean changed = true;
        while (changed) {
            changed = false;
            for (TaskState t : plan.tasks) {
                if (!"pending".equals(t.status)) continue;
                for (String d : t.deps) {
                    TaskState dep = plan.findTask(d);
                    if (dep == null) continue;
                    if ("failed".equals(dep.status) || "skipped".equals(dep.status)) {
                        t.status = "skipped";
                        t.error = "上游任务 " + dep.id + " 未成功，未执行";
                        changed = true;
                        break;
                    }
                }
            }
        }
    }

    private static void resetRunningToPending(PlanState plan, List<TaskState> runnable) {
        if (runnable == null) return;
        for (TaskState t : runnable) {
            if ("running".equals(t.status)) {
                t.status = "pending";
                t.startedAt = 0L;
                t.error = "";
            }
        }
    }

    private static String derivePlanStatus(PlanState plan) {
        int pending = 0, failed = 0, done = 0;
        for (TaskState t : plan.tasks) {
            if ("pending".equals(t.status) || "running".equals(t.status)) pending++;
            else if ("failed".equals(t.status) || "skipped".equals(t.status)) failed++;
            else if ("done".equals(t.status)) done++;
        }
        if (pending > 0) return "active";
        if (failed > 0) return done > 0 ? "partial" : "failed";
        return "done";
    }

    private String effectiveInstruction(PlanState plan, TaskState t, Set<String> runnableIds) {
        StringBuilder sb = new StringBuilder(t.instruction == null ? "" : t.instruction);
        for (String depId : t.deps) {
            if (runnableIds != null && runnableIds.contains(depId)) continue;   // 上游在本次图里，结果经工作流传入
            TaskState dep = plan.findTask(depId);
            if (dep == null || !"done".equals(dep.status)) continue;
            String r = dep.result == null ? "" : dep.result;
            if (r.isEmpty()) continue;
            sb.append("\n\n【上游任务 ").append(dep.id).append(" 的结果】\n").append(shorten(r, 2000));
        }
        return sb.toString().trim();
    }

    /** 计划 → 供 todo 显示的 md 文本（与 TLTodoSkill 同款格式/标记）。 */
    static String renderPlanText(PlanState plan) {
        int[] c = countStatuses(plan);   // {pending, running, done, failed+skipped}
        List<String> counts = new ArrayList<>();
        if (c[1] > 0) counts.add(c[1] + " 进行中");
        if (c[2] > 0) counts.add(c[2] + " 完成");
        if (c[0] > 0) counts.add(c[0] + " 待执行");
        if (c[3] > 0) counts.add(c[3] + " 失败");
        StringBuilder sb = new StringBuilder();
        sb.append("任务清单（").append(plan.tasks == null ? 0 : plan.tasks.size()).append(" 项");
        if (!counts.isEmpty()) sb.append("：").append(String.join(" / ", counts));
        sb.append("）：\n");
        if (plan.tasks != null) {
            for (TaskState t : plan.tasks) {
                sb.append("- [").append(marker(t.status)).append("] ").append(displayTitle(t)).append('\n');
            }
        }
        return sb.toString();
    }

    static int[] countStatuses(PlanState plan) {
        int[] c = new int[4];
        if (plan != null && plan.tasks != null) {
            for (TaskState t : plan.tasks) {
                if ("running".equals(t.status)) c[1]++;
                else if ("done".equals(t.status)) c[2]++;
                else if ("failed".equals(t.status) || "skipped".equals(t.status)) c[3]++;
                else c[0]++;
            }
        }
        return c;
    }

    private static String marker(String status) {
        if ("running".equals(status)) return "~";
        if ("done".equals(status)) return "x";
        if ("failed".equals(status) || "skipped".equals(status)) return "✗";
        return " ";
    }

    private static String displayTitle(TaskState t) {
        if (t == null) return "";
        String title = t.title == null ? "" : t.title.trim();
        return title.isEmpty() ? t.id : title;
    }

    private void publishTodoEvent(String text, PlanState plan, Ctx ctx) {
        try {
            Object bus = getModuleInFactory("msgBus");
            if (!(bus instanceof IObject)) return;
            int[] c = countStatuses(plan);
            TLMsg evt = createMsg().setAction("todoEvent")
                    .setParam("text", text)
                    .setParam("sessionId", ctx.eventSid)
                    .setParam("rootSessionId", ctx.eventRoot == null ? "" : ctx.eventRoot)
                    .setParam("userId", ctx.eventUserId)
                    .setParam("pendingCount", c[0])
                    .setParam("inProgressCount", c[1])
                    .setParam("completedCount", c[2])
                    .setParam("failedCount", c[3]);
            evt.setDestination("todoEvent");
            putMsg((IObject) bus, evt);
        } catch (Throwable t) {
            try {
                putLog("dynamic agent todo event publish failed: " + t, LogLevel.DEBUG);
            } catch (Throwable ignored) { }
        }
    }

    // ======================== 结果汇总 ========================

    private TLMsg buildPlanResult(PlanState plan, Set<String> files, Set<String> deletedFiles) {
        int done = 0, pending = 0, running = 0;
        for (TaskState t : plan.tasks) {
            if ("done".equals(t.status)) done++;
            else if ("pending".equals(t.status)) pending++;
            else if ("running".equals(t.status)) running++;
        }
        String text = buildOutputText(plan);
        TLMsg ret = createMsg().setParam(AI_P_SKILLOUTPUT, text);
        boolean okResult = done > 0 || plan.tasks.isEmpty();
        ret.setParam(RESULT, okResult);
        if (!okResult) {
            ret.setParam(AI_P_ERRORCODE, pending + running > 0 ? "dynamic_task_incomplete" : "dynamic_task_failed");
        }
        if (files != null && !files.isEmpty()) ret.setParam(AI_P_TURN_FILES, new ArrayList<>(files));
        if (deletedFiles != null && !deletedFiles.isEmpty())
            ret.setParam(AI_P_TURN_DELETED_FILES, new ArrayList<>(deletedFiles));
        return ret;
    }

    private String buildOutputText(PlanState plan) {
        int done = 0, failed = 0, skipped = 0, pending = 0, running = 0;
        for (TaskState t : plan.tasks) {
            if ("done".equals(t.status)) done++;
            else if ("failed".equals(t.status)) failed++;
            else if ("skipped".equals(t.status)) skipped++;
            else if ("running".equals(t.status)) running++;
            else pending++;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("动态任务计划 ").append(plan.planId).append("（")
                .append(statusLabel(plan.status)).append("）：共 ").append(plan.tasks.size())
                .append(" 项，完成 ").append(done).append("，失败 ").append(failed);
        if (skipped > 0) sb.append("，跳过 ").append(skipped);
        if (pending + running > 0) sb.append("，未完成 ").append(pending + running);
        if (plan.goal != null && !plan.goal.isEmpty())
            sb.append("\n目标：").append(shorten(plan.goal, 200));
        for (TaskState t : plan.tasks) {
            sb.append("\n- [").append(marker(t.status)).append("] ").append(t.id).append(" ").append(displayTitle(t));
            if ("done".equals(t.status)) {
                if (t.result != null && !t.result.isEmpty())
                    sb.append("\n  结果：").append(shorten(t.result, maxResultChars));
            } else if ("failed".equals(t.status)) {
                sb.append("\n  错误：").append(shorten(t.error == null || t.error.isEmpty() ? "任务执行失败" : t.error, 600));
            } else if ("skipped".equals(t.status)) {
                sb.append("（").append(t.error == null || t.error.isEmpty() ? "未执行" : shorten(t.error, 200)).append("）");
            }
        }
        int unfinished = pending + running;
        if (unfinished > 0) {
            sb.append("\n还有 ").append(unfinished).append(" 项任务未完成，可调用 dynamic_agent(resume=true) 继续执行。");
        }
        return truncate(sb.toString(), maxTotalChars);
    }

    private static String statusLabel(String status) {
        if ("done".equals(status)) return "已完成";
        if ("partial".equals(status)) return "部分完成";
        if ("failed".equals(status)) return "失败";
        return "未完成";
    }

    /**
     * 工作流节点 DONE 但节点 Agent 的标准信封为「非 completed」（如达迭代上限 truncated→partial、
     * 请求澄清→input-required、失败/中止/待批等）时返回错误文案；正常（无信封或 completed）返回 null。
     * 工作流引擎只看节点 RESULT（这些终态多为 true），会把截断/请确认当成完成，编排层需兜住。
     */
    private static String nodeEnvelopeIssue(TLMsg out) {
        if (out == null) return null;
        Object envObj = out.getParam(AI_P_AGENTRESULT);
        if (!(envObj instanceof Map)) return null;
        Map<?, ?> env = (Map<?, ?>) envObj;
        Object stObj = env.get("status");
        String status = stObj == null ? "" : String.valueOf(stObj);
        if (status.isEmpty() || TLAgentResult.STATUS_COMPLETED.equals(status)) return null;
        String code = "";
        String msg = "";
        Object errObj = env.get("error");
        if (errObj instanceof Map) {
            Object c = ((Map<?, ?>) errObj).get("code");
            Object m = ((Map<?, ?>) errObj).get("message");
            if (c != null) code = String.valueOf(c);
            if (m != null) msg = String.valueOf(m);
        }
        if (msg.isEmpty()) msg = extractNodeOutput(out);
        String prefix;
        if (TLAgentResult.STATUS_INPUT_REQUIRED.equals(status)) {
            prefix = "子任务请求确认/缺少信息";
        } else if (TLAgentResult.STATUS_PARTIAL.equals(status)) {
            prefix = "子任务未完整完成" + (code.isEmpty() ? "（partial）" : "（" + code + "）");
        } else if (TLAgentResult.STATUS_PENDING_APPROVAL.equals(status)) {
            prefix = "子任务等待人工批准";
        } else {
            prefix = "子任务未成功（" + status + (code.isEmpty() ? "" : "/" + code) + "）";
        }
        return msg.isEmpty() ? prefix : prefix + "：" + msg;
    }

    /** 从节点返回消息取正文：aiResponse → 标准信封 content/summary → skillOutput。 */
    private static String extractNodeOutput(TLMsg out) {
        if (out == null) return "";
        String resp = out.getStringParam(AI_P_RESPONSE, "");
        if (resp != null && !resp.trim().isEmpty()) return resp.trim();
        Object env = out.getParam(AI_P_AGENTRESULT);
        if (env instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) env;
            Object content = m.get(TLAgentResult.F_CONTENT);
            if (content != null && !String.valueOf(content).trim().isEmpty())
                return String.valueOf(content).trim();
            Object summary = m.get(TLAgentResult.F_SUMMARY);
            if (summary != null && !String.valueOf(summary).trim().isEmpty())
                return String.valueOf(summary).trim();
        }
        resp = out.getStringParam(AI_P_SKILLOUTPUT, "");
        return resp == null ? "" : resp.trim();
    }

    // ======================== 依赖解析（可覆写，供自测注入） ========================

    protected Object resolveProviderModule() {
        try {
            if (providerModule != null && !providerModule.isEmpty() && moduleFactory != null) {
                Object m = moduleFactory.getModule(providerModule);
                if (m instanceof IObject) return m;
            }
            if (providerAgent != null && !providerAgent.isEmpty()) {
                TLMsg ref = putMsg(providerAgent, createMsg().setAction("getLlmProvider")
                        .setParam("provName", "").setSystemParam(IGNOREMODULEISNULL, true));
                Object p = ref != null ? ref.getParam("provider") : null;
                if (p instanceof IObject) return p;
            }
        } catch (Exception e) {
            putLog("dynamic agent resolve provider failed: " + e, LogLevel.WARN);
        }
        return null;
    }

    protected Object resolveWorkflowModule() {
        if (moduleFactory == null || workflowModule == null || workflowModule.isEmpty()) return null;
        try {
            Object m = moduleFactory.getModule(workflowModule);
            return m instanceof IObject ? m : null;
        } catch (Exception e) {
            putLog("dynamic agent resolve workflow module failed: " + workflowModule + " err=" + e, LogLevel.WARN);
            return null;
        }
    }

    protected TLMsg invokeWorkflow(TLMsg wfMsg) {
        Object wf = resolveWorkflowModule();
        if (!(wf instanceof IObject)) return null;
        return putMsg((IObject) wf, wfMsg);
    }

    // ======================== 参数解析 / 工具 ========================

    private Map<String, AgentType> parseCatalog() {
        Map<String, AgentType> out = new LinkedHashMap<>();
        String raw = agentCatalog == null ? "" : agentCatalog.trim();
        if (raw.isEmpty()) raw = WORKER_DEFAULT_CATALOG;
        for (String part : raw.split(";")) {
            String s = part.trim();
            if (s.isEmpty()) continue;
            String[] f = s.split("\\|", 4);
            String alias = f[0].trim();
            if (alias.isEmpty()) continue;
            AgentType at = new AgentType();
            at.alias = alias;
            at.sameClassAs = f.length > 1 && !f[1].trim().isEmpty() ? f[1].trim() : "aiagent";
            at.configFile = f.length > 2 ? f[2].trim() : "";
            at.description = f.length > 3 && !f[3].trim().isEmpty()
                    ? f[3].trim() : ("执行代理 " + alias);
            out.put(alias, at);
        }
        if (out.isEmpty()) {
            AgentType at = new AgentType();
            at.alias = "worker";
            at.sameClassAs = "aiagent";
            at.configFile = "dynamicWorker_config.xml";
            at.description = "通用执行助手（默认）：可读写文件、访问网页、委托公共 Agent 等";
            out.put("worker", at);
        }
        return out;
    }

    private static String defaultAlias(Map<String, AgentType> catalog) {
        if (catalog.containsKey("worker")) return "worker";
        return catalog.keySet().iterator().next();
    }

    private static String newPlanId() {
        long now = System.currentTimeMillis();
        int r = (int) (Math.random() * 1296);
        String b = Integer.toString(r, 36);
        if (b.length() < 2) b = "0" + b;
        return "dp" + Long.toString(now, 36) + b;
    }

    private static Map<String, String> toStringMap(Object raw) {
        if (!(raw instanceof Map)) return null;
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : ((Map<?, ?>) raw).entrySet()) {
            if (e.getKey() instanceof String)
                out.put((String) e.getKey(), e.getValue() == null ? "" : String.valueOf(e.getValue()));
        }
        return out;
    }

    private static Map<String, TLMsg> toNodeOutputMap(Object raw) {
        if (!(raw instanceof Map)) return null;
        Map<String, TLMsg> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : ((Map<?, ?>) raw).entrySet()) {
            if (e.getKey() instanceof String && e.getValue() instanceof TLMsg)
                out.put((String) e.getKey(), (TLMsg) e.getValue());
        }
        return out;
    }

    private static void addStrings(Object raw, Set<String> out) {
        if (!(raw instanceof List)) return;
        for (Object o : (List<?>) raw) {
            if (o == null) continue;
            String s = String.valueOf(o);
            if (!s.isEmpty()) out.add(s);
        }
    }

    private static void atomicWrite(Path target, String content) throws IOException {
        Path dir = target.toAbsolutePath().getParent();
        if (dir != null) Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, ".dynplan", ".tmp");
        try {
            Files.write(tmp, content.getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) { }
        }
    }

    private TLMsg ok(String s) {
        return createMsg().setParam(RESULT, true).setParam(AI_P_SKILLOUTPUT, truncate(s, maxTotalChars));
    }

    private TLMsg fail(String message) {
        return createMsg().setParam(RESULT, false).setParam(AI_P_ERRORCODE, "dynamic_task_error")
                .setParam(AI_P_SKILLOUTPUT, "动态任务编排失败：" + message);
    }

    private String truncate(String text, int max) {
        if (text == null) return "";
        if (max <= 0 || text.length() <= max) return text;
        return text.substring(0, max) + "\n...[已截断]";
    }

    private static String shorten(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static String msgOf(Throwable e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    private static String asStr(Object raw, String def) {
        if (raw == null) return def;
        if (raw instanceof String) return (String) raw;
        return String.valueOf(raw);
    }

    private static boolean parseBool(Object raw, boolean def) {
        if (raw == null) return def;
        if (raw instanceof Boolean) return (Boolean) raw;
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) return def;
        return "true".equalsIgnoreCase(s) || "1".equals(s) || "yes".equalsIgnoreCase(s);
    }

    private static int intParam(String raw, int def) {
        if (raw == null) return def;
        try { return Integer.parseInt(raw.trim()); }
        catch (NumberFormatException e) { return def; }
    }

    // ======================== 数据结构 ========================

    private static final class Ctx {
        String sysSid = "", sysRoot = "", sysUserId = "", sysRoundId = "", sysAgentName = "";
        String eventSid = "", eventRoot = "", eventUserId = "";
        String sessionId = "", rootSessionId = "", userId = "";
    }

    private static final class AgentType {
        String alias, sameClassAs, configFile, description;
    }

    static final class PlanState {
        int schemaVersion = 1;
        String planId;
        String goal;
        String status = "active";
        int revision = 1;
        long createdAt;
        long updatedAt;
        String sessionId;
        String rootSessionId;
        String userId;
        List<TaskState> tasks = new ArrayList<>();

        TaskState findTask(String id) {
            if (id == null || tasks == null) return null;
            for (TaskState t : tasks) if (id.equals(t.id)) return t;
            return null;
        }
    }

    static final class TaskState {
        String id;
        String title;
        String instruction;
        List<String> deps = new ArrayList<>();
        String agent = "worker";
        String status = "pending";
        String result = "";
        String error = "";
        long startedAt;
        long finishedAt;
    }

    private static final class DecomposeOutcome {
        List<TaskState> tasks;
        String error;

        static DecomposeOutcome ok(List<TaskState> t) {
            DecomposeOutcome o = new DecomposeOutcome();
            o.tasks = t;
            return o;
        }

        static DecomposeOutcome error(String err) {
            DecomposeOutcome o = new DecomposeOutcome();
            o.error = err;
            return o;
        }
    }

    private static final class ParseOutcome {
        List<TaskState> tasks;
        String error;

        static ParseOutcome ok(List<TaskState> t) {
            ParseOutcome o = new ParseOutcome();
            o.tasks = t;
            return o;
        }

        static ParseOutcome error(String err) {
            ParseOutcome o = new ParseOutcome();
            o.error = err;
            return o;
        }
    }

    private static final class LlmOutcome {
        boolean ok;
        String text;
        String error;

        static LlmOutcome ok(String text) {
            LlmOutcome o = new LlmOutcome();
            o.ok = true;
            o.text = text;
            return o;
        }

        static LlmOutcome error(String err) {
            LlmOutcome o = new LlmOutcome();
            o.error = err;
            return o;
        }
    }
}
