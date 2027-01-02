package cn.tianlong.tlobject.aiagent.workflow;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLParamString;

import java.util.*;
import java.util.concurrent.*;

/**
 * DAG 工作流执行引擎。
 * 核心算法：拓扑排序验证 → 就绪节点并行调度 → 条件分支级联跳过。
 * 通过 NodeRunner 接口委托宿主模块执行 AGENT 节点（走框架线程池），
 * CONDITION/JOIN/FANOUT 引擎内联处理。
 *
 * @author tianlong
 * @since 2026/7/26
 */
public class TLWorkflowEngine implements TLParamString {

    /** 引擎委托宿主执行 AGENT 节点后返回的任务句柄 */
    public interface NodeTask {
        boolean isOver();
        TLMsg getResult();
        /**
         * 取消仍在执行的节点任务。超时/中断收尾必须调它——只清 running 表不会停掉底层
         * LLM 调用：线程会继续跑完、继续烧 token，结果却再没人取。
         */
        void cancel();
    }

    /** 宿主模块提供的节点执行能力 */
    public interface NodeRunner {
        /** @param node 节点定义
         *  @param nodeInput 引擎收集的节点输入（上游产出 + 工作流初始输入） */
        NodeTask runAgentNode(TLWorkflowNode node, TLMsg nodeInput);

        /**
         * 控制节点（mergeNode/approvalNode）委托给模块执行。
         * JOIN 传 {@code upstream} 列表；APPROVAL 传 {@code approvalApproved}
         * （false=请求暂停/文本，true=已批准放行）。返回 null 时引擎走内置回退。
         */
        default TLMsg runControlNode(TLWorkflowNode node, TLMsg nodeInput) {
            return null;
        }
    }

    /**
     * 节点状态变更监听器：宿主模块用它把节点进度发布到 UI。
     * 回调在引擎调度线程，异常会被吞掉——进度是旁路，不能影响工作流执行。
     */
    public interface NodeProgressListener {
        /**
         * @param nodeId     节点 id；"_workflow" 表示工作流整体
         * @param status     RUNNING/DONE/SKIPPED/FAILED:xxx/RETRY:n/m/TRUE/FALSE/FALLBACK_READY 等
         * @param durationMs 耗时（仅节点 DONE 有意义，其余为 0）
         * @param detail     附加说明（节点类型/取消原因等，可为空）
         */
        void onNodeStatus(String nodeId, String status, long durationMs, String detail);
    }

    /**
     * Checkpoint 回调：在每次**完整**的节点转移结束后（原子转移边界）回调一次
     * 全量状态快照。回调在调度线程同步执行；实现方负责序列化/落盘。
     * 异常由引擎吞掉并记 warning——checkpoint 是旁路，不能影响工作流执行。
     */
    public interface CheckpointSink {
        void onSnapshot(TLWorkflowSnapshot snapshot);
    }

    /** 条件表达式：路径 运算符 字面量（字面量保留原文——引号内连续空格不再被压缩） */
    private static final java.util.regex.Pattern CONDITION_PATTERN =
            java.util.regex.Pattern.compile("^(\\S+)\\s+(\\S+)\\s+(.*)$",
                    java.util.regex.Pattern.DOTALL);

    private final Map<String, TLWorkflowNode> nodes;
    private final Map<String, List<TLWorkflowEdge>> outEdges;
    private final Map<String, List<TLWorkflowEdge>> inEdges;
    private final Map<String, Integer> inDegree;
    private final TLWorkflowContext context;
    private final NodeRunner runner;

    private int maxParallel = 10;
    private long workflowTimeout;

    /** 节点进度监听器（可空；宿主模块按运行实例注入） */
    private volatile NodeProgressListener progressListener;

    private final Set<String> completed = ConcurrentHashMap.newKeySet();
    private final Set<String> skipped = ConcurrentHashMap.newKeySet();
    private final Set<String> failed = ConcurrentHashMap.newKeySet();
    private final Map<String, NodeTask> running = new ConcurrentHashMap<>();
    /** 运行中节点的提交时间戳（nodeDuration 要的是"耗时"，不能拿完成时刻当耗时） */
    private final Map<String, Long> runningStartTs = new ConcurrentHashMap<>();

    /** 节点重试计数（onFailure="retry" 时按节点累积） */
    private final Map<String, Integer> retryCounts = new ConcurrentHashMap<>();

    /** 运行期告警（如字段类型不一致），由宿主模块经 drainWarnings 取走输出（并发安全容器） */
    private final List<String> warnings = new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * 节点"活"入边激活计数（上游真实完成 / CONDITION 命中边）。
     * join-aware 跳过传播用：分辨"所有入边都已死（该跳过）"与"有活上游（该就绪）"。
     */
    private final Map<String, Integer> liveIncoming = new ConcurrentHashMap<>();

    /**
     * 已判定入边计数：每次边判定（活/死）对目标 +1。
     * cascadeSkip 的"全部入边已判定"判定用它而不是 {@code in.size()-inDegree}——
     * fallback 的 {@code inDegree.put(fb,0)} 强制置 0 不会污染它（D3 修复）。
     */
    private final Map<String, Integer> decidedIn = new ConcurrentHashMap<>();

    /** 边判定记录：key=from->to[condition]，value=LIVE/DEAD（审计/time travel） */
    private final Map<String, String> edgeDecisions = new ConcurrentHashMap<>();

    /**
     * 已被 fallback 激活的节点（粘性）：激活后到达的任何死边不得再把它跳过——
     * 否则结果依赖同一批就绪节点的处理顺序（D3 的另一种表现：单入边 fb 被死边
     * 重新跳过）。随快照持久化。
     */
    private final Set<String> fallbackActivated = ConcurrentHashMap.newKeySet();

    /**
     * 降级目标节点集合（被其他节点的 fallbackNodeId 引用的节点）：未激活前不参与就绪，
     * 否则无入边的降级节点会在开局和主节点一起执行，起不到降级作用。
     */
    private final Set<String> fallbackTargets = ConcurrentHashMap.newKeySet();

    /** checkpoint 回调（可空；未启用时引擎行为与改造前完全一致） */
    private volatile CheckpointSink checkpointSink;

    /** 恢复标记（restore 后置 true：execute 收尾时结果带 resumed/uncertainNodes） */
    private boolean restored;

    /** 恢复时推导出的 UNCERTAIN 节点（崩溃瞬间在跑、未落终态） */
    private List<String> uncertainAtRestore = java.util.Collections.emptyList();

    /** 审批节点：本次执行已显式批准的节点（workflowApprove 调用；restore 后由宿主重新注入） */
    private final Set<String> approvedNodes = ConcurrentHashMap.newKeySet();

    /** 命中的暂停点（非空 = 本次执行在 drain 完成后以 INTERRUPTED 收尾） */
    private String pausedAt;
    private String pauseReason;
    /** approvalNode 模块返回的提示文案（暂停结果透传给宿主/UI） */
    private String pausedMessage;
    /**
     * 模块自定义的暂停原因细节。快照/结果里的 pauseReason 固定为 APPROVAL_REQUIRED
     * （恢复/批准/工具等待只认这个语义标记）；自定义原因只作展示用。
     */
    private String pauseDetail;
    /** approvalNode 模块生成的审批依据（List<String>，由模块决定内容） */
    private Object pausedContext;

    public TLWorkflowEngine(Map<String, TLWorkflowNode> nodes,
                            List<TLWorkflowEdge> edges,
                            TLWorkflowContext context,
                            NodeRunner runner) {
        this.nodes = nodes;
        this.context = context;
        this.runner = runner;

        this.outEdges = new HashMap<>();
        this.inEdges = new HashMap<>();
        for (String nid : nodes.keySet()) {
            outEdges.put(nid, new ArrayList<>());
            inEdges.put(nid, new ArrayList<>());
        }
        for (TLWorkflowEdge edge : edges) {
            outEdges.computeIfAbsent(edge.getFrom(), k -> new ArrayList<>()).add(edge);
            inEdges.computeIfAbsent(edge.getTo(), k -> new ArrayList<>()).add(edge);
        }

        this.inDegree = new ConcurrentHashMap<>();
        for (String nid : nodes.keySet()) {
            inDegree.put(nid, inEdges.get(nid).size());
        }
        // 降级目标：被任意节点 fallbackNodeId 引用且图里存在的节点
        for (TLWorkflowNode n : nodes.values()) {
            String fb = n.getFallbackNodeId();
            if (fb != null && !fb.isEmpty() && nodes.containsKey(fb)) {
                fallbackTargets.add(fb);
            }
        }
    }

    public void setMaxParallel(int maxParallel) {
        // M-W8：<=0 会让 slots 恒 <=0 空转（配 workflowTimeout=0 时永久挂起）——钳到至少 1
        this.maxParallel = maxParallel > 0 ? maxParallel : 1;
    }
    public void setWorkflowTimeout(long timeout) { this.workflowTimeout = timeout; }
    public void setProgressListener(NodeProgressListener listener) { this.progressListener = listener; }

    /** 注入 checkpoint 回调；不注入（null）时不产生任何额外行为。 */
    public void setCheckpointSink(CheckpointSink sink) { this.checkpointSink = sink; }

    /**
     * 审批节点：显式批准并放行指定 approval 节点（仅 workflowApprove 调用）。
     * 首次执行/未经批准的恢复不会放行，引擎会在该节点前暂停为 APPROVAL_REQUIRED。
     */
    public void passApproval(String nodeId) {
        if (nodeId != null && !nodeId.isEmpty()) approvedNodes.add(nodeId);
    }

    /**
     * 用快照恢复引擎状态（在 execute 之前调用）。
     * {@code running}/{@code runningStartTs} 不恢复——跨进程句柄无意义，且旧时间戳会让
     * expireNodeTimeouts 把重跑的节点立即判超时。未落终态的节点由 collectReady 自动重跑。
     */
    public void restore(TLWorkflowSnapshot snapshot) {
        if (snapshot == null) throw new IllegalArgumentException("snapshot 不能为空");
        completed.clear();
        completed.addAll(snapshot.completed);
        skipped.clear();
        skipped.addAll(snapshot.skipped);
        failed.clear();
        failed.addAll(snapshot.failed);
        fallbackActivated.clear();
        fallbackActivated.addAll(snapshot.fallbackActivated);

        inDegree.clear();
        liveIncoming.clear();
        decidedIn.clear();
        retryCounts.clear();
        for (String nid : nodes.keySet()) {
            List<TLWorkflowEdge> ins = inEdges.get(nid);
            int size = ins != null ? ins.size() : 0;
            inDegree.put(nid, snapshot.inDegree.getOrDefault(nid, size));
            liveIncoming.put(nid, snapshot.liveIncoming.getOrDefault(nid, 0));
            decidedIn.put(nid, snapshot.decidedIn.getOrDefault(nid, 0));
        }
        for (Map.Entry<String, Integer> e : snapshot.retryCounts.entrySet()) {
            if (nodes.containsKey(e.getKey())) retryCounts.put(e.getKey(), e.getValue());
        }
        edgeDecisions.clear();
        edgeDecisions.putAll(snapshot.edgeDecisions);

        context.getNodeOutputs().clear();
        context.getNodeOutputs().putAll(snapshot.nodeOutputs);
        context.getNodeStatus().clear();
        context.getNodeStatus().putAll(snapshot.nodeStatus);
        context.getNodeDuration().clear();
        context.getNodeDuration().putAll(snapshot.nodeDuration);

        warnings.clear();
        warnings.addAll(snapshot.warnings);

        restored = true;
        uncertainAtRestore = snapshot.uncertainNodes();
    }

    /** 采集当前全量状态（纯内存，不落盘）。 */
    private TLWorkflowSnapshot captureState(String reason, String nodeId) {
        TLWorkflowSnapshot s = new TLWorkflowSnapshot();
        s.reason = reason;
        s.nodeId = nodeId;
        s.completed.addAll(completed);
        s.skipped.addAll(skipped);
        s.failed.addAll(failed);
        s.fallbackActivated.addAll(fallbackActivated);
        s.runningNodes.addAll(running.keySet());
        s.inDegree.putAll(inDegree);
        s.liveIncoming.putAll(liveIncoming);
        s.decidedIn.putAll(decidedIn);
        s.retryCounts.putAll(retryCounts);
        s.edgeDecisions.putAll(edgeDecisions);
        s.nodeStatus.putAll(context.getNodeStatus());
        s.nodeDuration.putAll(context.getNodeDuration());
        s.nodeOutputs.putAll(context.getNodeOutputs());
        s.warnings.addAll(warnings);
        return s;
    }

    /** 原子转移边界回调；sink 异常吞掉并记 warning（旁路，不影响执行）。 */
    private void checkpoint(String reason, String nodeId) {
        CheckpointSink sink = checkpointSink;
        if (sink == null) return;
        try {
            sink.onSnapshot(captureState(reason, nodeId));
        } catch (Throwable t) {
            addWarning("checkpoint 失败 [" + reason + "/" + nodeId + "]: " + t);
        }
    }

    /**
     * 告警去重 + 上限：restore 会装回旧告警、checkpoint 持续失败会在每次状态变化时
     * 追加同一条文案，重复告警不应无限增长（还会随每份快照落盘、恢复时反复打印）。
     * 同一文案只留一条，最多 200 条。
     */
    private void addWarning(String warning) {
        if (warning == null || warnings.contains(warning) || warnings.size() >= 200) return;
        warnings.add(warning);
    }

    /**
     * 执行工作流，阻塞直到所有节点完成、超时或死锁。
     */
    public TLMsg execute() {
        long startTime = System.currentTimeMillis();
        long deadline = workflowTimeout > 0 ? startTime + workflowTimeout : Long.MAX_VALUE;

        if (topologicalSort() == null) {
            setStatus("_workflow", "CYCLE_DETECTED", 0L, "");
            return buildResult(false, "cycle detected");
        }

        setStatus("_workflow", "RUNNING", 0L, "nodes=" + nodes.size());
        if (restored) {
            for (String nid : uncertainAtRestore) {
                addWarning("节点 '" + nid + "' 崩溃时正在执行，状态不确定，将重跑——其副作用可能重复");
            }
        }
        checkpoint("WORKFLOW_STARTED", "_workflow");

        try {
            while (completed.size() + skipped.size() + failed.size() < nodes.size()) {
                // 图级 HITL 暂停：不再提交新节点，等已进入执行的节点全部落定（策略 B）
                if (pausedAt != null) {
                    if (!running.isEmpty()) {
                        // 暂停排空同样受 workflowTimeout 约束：在跑节点卡死且无节点级 timeout 时
                        // 不能无限 poll（旧实现错过顶部的 deadline 检查）
                        if (System.currentTimeMillis() >= deadline) {
                            timeoutRemaining("WORKFLOW_TIMEOUT");
                            // 超时已是终态（_workflow=WORKFLOW_TIMEOUT）：清掉暂停标记，否则循环外
                            // if (pausedAt != null) 会把终态覆写成 INTERRUPTED 并返回 pausedNode，
                            // 宿主据此当成"可恢复暂停"（超时结果丢失）。
                            pausedAt = null;
                            break;
                        }
                        pollRunningTasks(100);
                        expireNodeTimeouts();
                        continue;
                    }
                    break;
                }
                if (System.currentTimeMillis() >= deadline) {
                    timeoutRemaining("WORKFLOW_TIMEOUT");
                    break;
                }

                expireNodeTimeouts();

                List<String> ready = collectReady();
                if (ready.isEmpty()) {
                    if (running.isEmpty()) {
                        // 2026-12-31 审计1231-3 A：正常收尾前把未激活的降级目标按 SKIPPED 收口并传播
                        // 死边——主路径成功时降级节点（及其独占下游）此前永远无终态 → allDone=false
                        // → RESULT=false/partial。传播后若"带活上游的合流下游"变为就绪则继续跑。
                        if (finalizeUnactivatedFallbacks()) continue;
                        break;
                    }
                    pollRunningTasks(100);
                    expireNodeTimeouts();
                    continue;
                }

                int slots = maxParallel - running.size();
                if (slots <= 0) {
                    pollRunningTasks(50);
                    expireNodeTimeouts();
                    continue;
                }
                if (ready.size() > slots) ready = ready.subList(0, slots);

                for (String nid : ready) {
                    // 防线：同一批就绪列表中，先处理的 CONDITION 可能已跳过列表后半的节点
                    if (skipped.contains(nid) || failed.contains(nid)) continue;
                    TLWorkflowNode node = nodes.get(nid);
                    // 审批节点：未显式批准 → 暂停（节点保持 READY：不提交、不写 NODE_STARTED）。
                    // 拒绝路径不执行引擎，run 保持 INTERRUPTED，之后可再次 approve。
                    if (node.getType() == TLWorkflowNodeType.APPROVAL
                            && !approvedNodes.contains(nid)) {
                        // 审批模块执行"请求批准"：把上游数据交给模块，由模块决定提示与审批依据
                        TLMsg probe = new TLMsg()
                                .setParam("approvalApproved", false)
                                .setParam("nodeId", nid);
                        TLMsg raw = collectRawUpstream(nid);
                        if (raw != null) probe.setParam("upstream", raw.getParam("upstream"));
                        TLMsg upInput = collectUpstreamInput(nid);
                        if (upInput != null) probe.setParam("upstreamInput", upInput);
                        probe.setParam("mergeFieldNames", mergeFieldNamesOf(nid));
                        TLMsg ar = runner != null ? runner.runControlNode(node, probe) : null;
                        String moduleReason = ar != null
                                ? ar.getStringParam("pauseReason", TLAgentWorkflow.PAUSE_APPROVAL_REQUIRED)
                                : TLAgentWorkflow.PAUSE_APPROVAL_REQUIRED;
                        // 快照/结果的 pauseReason 固定为语义标记：恢复/批准/拒绝/工具等待
                        // 全部只认 APPROVAL_REQUIRED。模块自定义的暂停原因放 pauseDetail，
                        // 仅作展示——否则自定义原因的审批节点永远无法批准（快照 reason 对不上）。
                        pauseReason = TLAgentWorkflow.PAUSE_APPROVAL_REQUIRED;
                        pauseDetail = moduleReason == null || moduleReason.isEmpty()
                                || TLAgentWorkflow.PAUSE_APPROVAL_REQUIRED.equals(moduleReason)
                                ? null : moduleReason;
                        pausedMessage = ar != null
                                ? ar.getStringParam("approvalMessage", null) : null;
                        pausedContext = ar != null ? ar.getParam("approvalContext") : null;
                        pausedAt = nid;
                        setStatus(nid, "READY", 0L, "type=APPROVAL");
                        break;
                    }
                    if (node.getType() == TLWorkflowNodeType.AGENT) {
                        TLMsg nodeInput = buildNodeInput(node);
                        NodeTask task = runner.runAgentNode(node, nodeInput);
                        if (task != null) {
                            runningStartTs.put(nid, System.currentTimeMillis());
                            running.put(nid, task);
                            setStatus(nid, "RUNNING", 0L, "type=" + node.getType());
                            checkpoint("NODE_STARTED", nid);
                        } else {
                            // 提交失败走统一失败处理：默认策略等价，且 onFailure="skip" 能放行下游（|| 回退的硬失败路径）
                            handleNodeFailure(nid, node);
                        }
                    } else {
                        processBuiltinNode(node);
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            setStatus("_workflow", "INTERRUPTED", 0L, "");
            // 先快照再取消：快照里 runningNodes 仍是在跑集合，resume 时可推导 UNCERTAIN
            checkpoint("INTERRUPTED", "_workflow");
            cancelRunning("INTERRUPTED");
        } catch (RuntimeException e) {
            // D1：异常路径必须收尾——取消在跑任务（否则底层 LLM 继续烧 token）、落终态快照、
            // 原样抛出以保持原有异常传播语义。
            setStatus("_workflow", "ERROR", 0L, String.valueOf(e));
            checkpoint("WORKFLOW_ERROR", "_workflow");
            cancelRunning("ERROR");
            addWarning("工作流异常中止: " + e);
            throw e;
        }

        // 图级 HITL：已排空在跑节点 → 落暂停快照并以 partial 返回（run 状态由宿主映射为 INTERRUPTED）
        if (pausedAt != null) {
            long pausedElapsed = System.currentTimeMillis() - startTime;
            setStatus("_workflow", "INTERRUPTED", 0L,
                    "pause:" + pauseReason + ":" + pausedAt);
            checkpoint(pauseReason, pausedAt);
            TLMsg result = buildResult(false, "partial");
            result.setParam("elapsed", pausedElapsed);
            result.setParam("pausedNode", pausedAt);
            result.setParam("pauseReason", pauseReason);
            if (pausedMessage != null && !pausedMessage.isEmpty()) {
                result.setParam("approvalMessage", pausedMessage);
            }
            if (pauseDetail != null && !pauseDetail.isEmpty()) {
                result.setParam("pauseDetail", pauseDetail);
            }
            if (pausedContext instanceof List && !((List<?>) pausedContext).isEmpty()) {
                result.setParam("approvalContext", pausedContext);
            }
            if (restored) {
                result.setParam("resumed", true);
                result.setParam("uncertainNodes", new ArrayList<>(uncertainAtRestore));
            }
            return result;
        }

        long elapsed = System.currentTimeMillis() - startTime;
        boolean allDone = completed.size() + skipped.size() == nodes.size();
        // 全部节点都收口（含 skip 策略的失败节点）不代表成功：出口节点（终端）的 RESULT
        // 仍须为真——否则 A || B 两支都失败时 skip 都计入 skipped 会误报 completed
        boolean success = allDone && terminalOutputsSucceeded();
        // 正常收尾才补工作流终态事件；超时/中断已在上面发过终态，不能覆盖
        if ("RUNNING".equals(context.getNodeStatus().get("_workflow"))) {
            String finalStatus = success ? "DONE" : "PARTIAL";
            emitProgress("_workflow", finalStatus, elapsed, "");
            // 事件已通过 emitProgress 发出，这里把终态回写进 context——否则结果与终态快照里
            // _workflow 永远显示 RUNNING（恢复时 trace/排障会误读）。只补 putStatus，
            // 不再走 setStatus，避免重复 emit 一次进度事件。
            context.putStatus("_workflow", finalStatus);
            checkpoint("WORKFLOW_TERMINAL", "_workflow");
        }
        TLMsg result = buildResult(success, success ? "completed" : "partial");
        result.setParam("elapsed", elapsed);
        if (restored) {
            result.setParam("resumed", true);
            result.setParam("uncertainNodes", new ArrayList<>(uncertainAtRestore));
        }
        return result;
    }

    private List<String> collectReady() {
        List<String> ready = new ArrayList<>();
        for (Map.Entry<String, Integer> e : inDegree.entrySet()) {
            String nid = e.getKey();
            if (!nodes.containsKey(nid)) continue;   // H-3：幻影条目（配置笔误的 fallback 目标等）不得当就绪节点
            if (e.getValue() == 0
                    && !completed.contains(nid) && !skipped.contains(nid)
                    && !failed.contains(nid) && !running.containsKey(nid)
                    // 降级目标未激活前不参与就绪：无入边的降级节点不能开局就和主节点一起跑
                    && (!fallbackTargets.contains(nid) || fallbackActivated.contains(nid))) {
                ready.add(nid);
            }
        }
        return ready;
    }

    /**
     * 2026-12-31 审计1231-3 A：正常收尾时（无就绪节点且在跑为空）把**未激活的降级目标**按 SKIPPED
     * 收口并传播死边。否则主路径成功、降级未触发时它们永远不在 completed/skipped/failed →
     * allDone=false → RESULT=false/partial，且其独占下游永久悬空。
     * cascadeSkip 后若某合流下游因活上游变为就绪，调用方 continue 让主循环继续执行它。
     * @return 是否收口了至少一个降级目标
     */
    private boolean finalizeUnactivatedFallbacks() {
        if (fallbackTargets.isEmpty()) return false;
        boolean changed = false;
        for (String fb : fallbackTargets) {
            if (fallbackActivated.contains(fb) || completed.contains(fb)
                    || failed.contains(fb) || skipped.contains(fb) || running.containsKey(fb)) continue;
            skipped.add(fb);
            setStatus(fb, "SKIPPED", 0L, "fallback not triggered");
            changed = true;
            for (TLWorkflowEdge out : outEdges.getOrDefault(fb, Collections.emptyList())) {
                cascadeSkip(fb, out);
            }
        }
        return changed;
    }

    private void pollRunningTasks(int sleepMs) throws InterruptedException {
        List<String> doneNow = new ArrayList<>();
        for (Map.Entry<String, NodeTask> e : running.entrySet()) {
            if (e.getValue().isOver()) doneNow.add(e.getKey());
        }
        if (doneNow.isEmpty()) {
            Thread.sleep(sleepMs);
            return;
        }
        for (String nid : doneNow) {
            NodeTask task = running.get(nid);
            if (task == null) continue;
            // 先取结果再摘出 running：getResult 抛异常时节点仍留在 running 集合，
            // D1 收尾的快照才能把它识别为 UNCERTAIN（崩溃瞬间在跑）。
            TLMsg output = task.getResult();
            running.remove(nid);
            onAgentNodeDone(nid, output);
        }
    }

    private void onAgentNodeDone(String nid, TLMsg output) {
        TLWorkflowNode node = nodes.get(nid);
        context.putOutput(nid, output);
        Long startTs = runningStartTs.remove(nid);
        long durationMs = startTs != null ? System.currentTimeMillis() - startTs : 0L;
        context.putDuration(nid, durationMs);

        if (output != null && output.parseBoolean(RESULT, true)) {
            completed.add(nid);
            setStatus(nid, "DONE", durationMs, "");
            onNodeDone(nid);
            // 原子转移：终态 + 全部出边传播完成后才落快照
            checkpoint("NODE_DONE", nid);
        } else {
            handleNodeFailure(nid, node);
        }
    }

    private void processBuiltinNode(TLWorkflowNode node) {
        String nid = node.getId();
        TLMsg upstream = collectUpstreamInput(nid);

        switch (node.getType()) {
            case CONDITION:
                boolean condResult = evalCondition(node, upstream);
                setStatus(nid, condResult ? "TRUE" : "FALSE", 0L, "type=CONDITION");
                context.putOutput(nid, new TLMsg().setParam(RESULT, condResult));
                completed.add(nid);
                for (TLWorkflowEdge edge : outEdges.getOrDefault(nid, Collections.emptyList())) {
                    if (edgeMatches(edge, condResult)) {
                        propagateEdge(nid, edge, true);   // 命中边是"活"激活
                    } else {
                        cascadeSkip(nid, edge);
                    }
                }
                break;

            case JOIN: {
                // mergeNode 模块执行合并（字段策略由模块自己的 mergeFields 解析）；
                // 无模块/模块无响应时回退引擎内置合并
                TLMsg control = runner != null
                        ? runner.runControlNode(node, collectRawUpstream(nid)) : null;
                TLMsg out = control != null ? control : (upstream != null ? upstream : new TLMsg());
                // 合流 RESULT = 各上游 RESULT 的"与"（模块合并结果也强制覆盖）：
                // || 回退的路由节点读的就是合流 RESULT——上游有失败时必须为 false，
                // 否则 (A && B) || C 的 C 永远不会执行（模块合并此前恒写 true）。
                out.setParam(RESULT, allUpstreamSucceeded(nid));
                context.putOutput(nid, out);
                setStatus(nid, "DONE", 0L, "type=JOIN");
                completed.add(nid);
                onNodeDone(nid);
                break;
            }

            case FANOUT:
                context.putOutput(nid, upstream != null ? upstream : new TLMsg());
                setStatus(nid, "DONE", 0L, "type=FANOUT");
                completed.add(nid);
                onNodeDone(nid);
                break;

            case APPROVAL: {
                // 只有 workflowApprove（passApproval）之后才会走到这里。
                // 先让 approvalNode 模块执行"已批准放行"（模块可记日志/扩展），
                // 引擎仍负责把上游输入透传给下游（图语义不能丢数据），再附带 approvalDecision。
                if (runner != null) {
                    runner.runControlNode(node, new TLMsg().setParam("approvalApproved", true));
                }
                TLMsg passed = upstream != null ? upstream : new TLMsg();
                passed.setParam(RESULT, true).setParam("approvalDecision", "approved");
                context.putOutput(nid, passed);
                setStatus(nid, "DONE", 0L, "type=APPROVAL");
                completed.add(nid);
                onNodeDone(nid);
                break;
            }

            default:
                completed.add(nid);
                setStatus(nid, "DONE", 0L, "type=" + node.getType());
                onNodeDone(nid);
        }
        // 原子转移：内置节点（含 CONDITION 的出边判定/级联跳过）全部完成后再落快照
        checkpoint("BUILTIN_DONE", nid);
    }

    private void onNodeDone(String nid) {
        for (TLWorkflowEdge edge : outEdges.getOrDefault(nid, Collections.emptyList())) {
            propagateEdge(nid, edge, true);   // 完成节点的出边是"活"激活
        }
    }

    /**
     * 统一的边判定入口：入度递减 + decidedIn 计数 + 活入边计数 + 判定留痕。
     * 所有边判定（onNodeDone 的活边、CONDITION 命中/未命中的边、失败级联的死边）
     * 必须走这里，保证 checkpoint 的快照里 inDegree/liveIncoming/decidedIn/edgeDecisions
     * 永远一致。
     */
    private void propagateEdge(String fromId, TLWorkflowEdge edge, boolean live) {
        String to = edge.getTo();
        decrementInDegree(to);
        decidedIn.merge(to, 1, Integer::sum);
        if (live) liveIncoming.merge(to, 1, Integer::sum);
        edgeDecisions.put(edgeKey(fromId, edge), live ? "LIVE" : "DEAD");
    }

    private static String edgeKey(String fromId, TLWorkflowEdge edge) {
        return fromId + "->" + edge.getTo() + "["
                + (edge.getCondition() == null ? "" : edge.getCondition()) + "]";
    }

    private void decrementInDegree(String targetId) {
        inDegree.computeIfPresent(targetId, (k, v) -> Math.max(0, v - 1));
    }

    /**
     * join-aware 跳过传播：本入边判定为"死"（decrement + decidedIn），
     * 仅当目标**全部**入边都已判定且无活上游时才真正跳过并继续传播；
     * 否则留待活分支到达后自然就绪——支持条件分支重建合流（菱形图）。
     *
     * <p>「全部入边已判定」用 decidedIn 计数而非 {@code in.size()-inDegree}：
     * fallback 路径的 {@code inDegree.put(fb,0)} 是强制激活而非边判定，不能让它
     * 把后续死边误判为「全部已判定」而把已激活的 fallback 节点重新跳过（D3）。
     */
    private void cascadeSkip(String fromId, TLWorkflowEdge edge) {
        String nodeId = edge.getTo();
        List<TLWorkflowEdge> in = inEdges.get(nodeId);
        if (in == null || in.isEmpty()) return;  // 防御：无入边源节点不被传播误杀
        // 先记录本边判定（edgeDecisions/decidedIn 审计完整），再决定是否跳过：
        // 目标已是终态或已在跑时这一步是幂等无害的（inDegree 递减有 0 下限）。
        propagateEdge(fromId, edge, false);
        if (skipped.contains(nodeId) || completed.contains(nodeId) || failed.contains(nodeId)
                || running.containsKey(nodeId)) return;
        if (fallbackActivated.contains(nodeId)) return;             // 粘性：fallback 激活后不再跳过
        if (decidedIn.getOrDefault(nodeId, 0) < in.size()) return;  // 还有入边未判定 → 留待活分支
        if (liveIncoming.getOrDefault(nodeId, 0) > 0) return;       // 有活上游 → 不该跳过
        skipped.add(nodeId);
        setStatus(nodeId, "SKIPPED", 0L, "");
        for (TLWorkflowEdge out : outEdges.getOrDefault(nodeId, Collections.emptyList())) {
            cascadeSkip(nodeId, out);
        }
    }

    /**
     * 合流节点全部上游是否成功（RESULT 缺省按成功，与 onAgentNodeDone 语义一致）。
     * 只聚合活入边：条件路由未命中的死边（如 A || B 中 route→sink 的 true 边）不参与判定，
     * 否则 route 的 RESULT=false（条件结果，不是失败）会污染合流结果；失败上游的死边
     * 仍计失败——join-aware 带失败占位执行时合流 RESULT 必须为 false（12-12 语义）。
     */
    private boolean allUpstreamSucceeded(String joinNid) {
        List<TLWorkflowEdge> incoming = inEdges.get(joinNid);
        if (incoming == null || incoming.isEmpty()) return true;
        for (TLWorkflowEdge edge : incoming) {
            // CONDITION 节点的 RESULT 是条件判定值（true/false），不是成功/失败——不参与聚合
            //（条件为 false 是正常的 false 分支，如 cond->join(condition=false) 的合流）
            TLWorkflowNode upNode = nodes.get(edge.getFrom());
            if (upNode != null && upNode.getType() == TLWorkflowNodeType.CONDITION) continue;
            TLMsg up = context.getOutput(edge.getFrom());
            if (up == null) continue;
            boolean live = "LIVE".equals(edgeDecisions.get(edgeKey(edge.getFrom(), edge)));
            if (!live && !failed.contains(edge.getFrom())) continue;
            if (!up.parseBoolean(RESULT, true)) return false;
        }
        return true;
    }

    /**
     * 终端节点（无出边）的产出是否都成功。skip 策略的失败节点不再计入 failed（改记 skipped），
     * 若它恰好是终端（或失败沿活边污染到终端合流），completed+skipped==nodes 仍成立——
     * 必须看终端的 RESULT 才能把"回退成功"与"全部失败"区分开。
     */
    private boolean terminalOutputsSucceeded() {
        for (TLWorkflowNode node : nodes.values()) {
            String nid = node.getId();
            List<TLWorkflowEdge> outs = outEdges.get(nid);
            if (outs != null && !outs.isEmpty()) continue;
            // CONDITION 的 RESULT 是分支判定（true/false），不是成功/失败
            if (node.getType() == TLWorkflowNodeType.CONDITION) continue;
            TLMsg out = context.getOutput(nid);
            if (out != null && !out.parseBoolean(RESULT, true)) return false;
        }
        return true;
    }

    /** 原始上游产出（nodeId + TLMsg），供 mergeNode 模块自己执行合并；不做引擎合并。 */
    private TLMsg collectRawUpstream(String nodeId) {
        List<TLWorkflowEdge> incoming = inEdges.get(nodeId);
        if (incoming == null || incoming.isEmpty()) return null;
        List<Map<String, Object>> list = new ArrayList<>();
        for (TLWorkflowEdge edge : incoming) {
            TLMsg up = context.getOutput(edge.getFrom());
            if (up == null) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("nodeId", edge.getFrom());
            item.put("output", up);
            list.add(item);
        }
        return new TLMsg().setParam("upstream", list);
    }

    private TLMsg collectUpstreamInput(String nodeId) {
        List<TLWorkflowEdge> incoming = inEdges.get(nodeId);
        if (incoming == null || incoming.isEmpty()) return null;
        TLMsg merged = new TLMsg();
        List<String> upstreamResponses = new ArrayList<>();
        Map<String, TLStateReducer> fieldReducers = fieldReducersOf(nodeId);
        for (TLWorkflowEdge edge : incoming) {
            TLMsg up = context.getOutput(edge.getFrom());
            if (up != null) {
                mergeUpstreamArgs(merged, up.getArgs(), fieldReducers);
                // 收集上游正文（args 里多个上游的 aiResponse 会互相覆盖丢失）。
                // 汇聚点产物自带 upstreamResponses，必须整段收纳而不是丢弃——否则链式汇聚
                // (A && B) as m1 -> (m1 && C) as m2 里 m1 收集的正文在下游就没了；
                // 也不能再叠加它自己的 aiResponse：那等于把已收录的某一段重复加一次
                //（菱形 A→m1、A→C 场景会出现两份 A）
                Object collected = up.getParam("upstreamResponses");
                if (collected instanceof List) {
                    for (Object o : (List<?>) collected) {
                        if (o != null) upstreamResponses.add(o.toString());
                    }
                } else {
                    String resp = up.getStringParam("aiResponse", "");
                    if (!resp.isEmpty()) {
                        upstreamResponses.add("【" + edge.getFrom() + "】\n" + resp);
                    }
                }
            }
        }
        finalizeFields(merged, fieldReducers);
        if (!upstreamResponses.isEmpty()) {
            merged.setParam("upstreamResponses", upstreamResponses);
        }
        return merged;
    }

    /**
     * 全部上游合并完成后，把配置了 reducer 的字段收敛为最终值。
     * 默认 finalize 恒等，因此既有策略行为不变；vote/bestOf 依赖此钩子。
     */
    private void finalizeFields(TLMsg merged, Map<String, TLStateReducer> fieldReducers) {
        if (fieldReducers == null || fieldReducers.isEmpty()) return;
        for (Map.Entry<String, TLStateReducer> e : fieldReducers.entrySet()) {
            String field = e.getKey();
            if (RESERVED_MERGE_FIELDS.contains(field)) continue;
            if (!merged.containsParam(field)) continue;
            try {
                Object value = e.getValue().finalizeValue(merged.getParam(field));
                if (value == null) merged.removeParam(field);
                else merged.setParam(field, value);
            } catch (Throwable t) {
                merged.removeParam(field);
                addWarning("字段 '" + field + "' finalize 失败: " + t);
            }
        }
    }

    /**
     * 框架独占字段：由 collectUpstreamInput 的正文收集逻辑在 reducer 之后无条件写入，
     * 声明合并策略没有任何效果（不影响运行，但会误导配置者）。见 TLAgentWorkflow 加载告警。
     */
    public static final Set<String> RESERVED_MERGE_FIELDS =
            // H-48：合并节点自身的协议字段不进业务合并（upstream/结果/错误由引擎/节点显式处理）
            Collections.unmodifiableSet(new java.util.LinkedHashSet<>(
                    java.util.Arrays.asList("upstreamResponses", "upstream", RESULT, "error")));

    /** 审批节点直接上游中，merge 节点声明过的业务字段名（供审批模块生成依据）。 */
    private List<String> mergeFieldNamesOf(String nodeId) {
        List<TLWorkflowEdge> incoming = inEdges.get(nodeId);
        if (incoming == null || incoming.isEmpty()) return Collections.emptyList();
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        for (TLWorkflowEdge edge : incoming) {
            Map<String, TLStateReducer> reducers = fieldReducersOf(edge.getFrom());
            if (reducers != null) names.addAll(reducers.keySet());
        }
        return new ArrayList<>(names);
    }

    /** 取节点的字段级合并策略（无声明返回 null，调用方走默认） */
    private Map<String, TLStateReducer> fieldReducersOf(String nodeId) {
        TLWorkflowNode node = nodes.get(nodeId);
        if (node == null) return null;
        Map<String, TLStateReducer> reducers = node.getFieldReducers();
        return reducers.isEmpty() ? null : reducers;
    }

    /**
     * 按字段合并上游 args。已声明策略的字段用它；其余交给 {@link TLReducers#ADAPTIVE}——
     * 列表类字段追加不丢数据，标量保持覆盖（与改造前行为一致）。
     *
     * <p>{@code upstreamResponses} 不在这里合并（它由本方法下方的正文收集逻辑写回），
     * 但多个汇聚点串联时会经上游 args 带过来，ADAPTIVE 会让它按列表追加而不是互相覆盖。
     */
    private void mergeUpstreamArgs(TLMsg merged, Map<String, ?> incoming, Map<String, TLStateReducer> fieldReducers) {
        if (incoming == null || incoming.isEmpty()) return;
        for (Map.Entry<String, ?> entry : incoming.entrySet()) {
            String field = entry.getKey();
            TLStateReducer reducer = fieldReducers != null ? fieldReducers.get(field) : null;
            Object existing = merged.getParam(field);
            if (reducer == null) {
                warnTypeMismatch(field, existing, entry.getValue());
                reducer = TLReducers.ADAPTIVE;
            }
            Object value = reducer.reduce(existing, entry.getValue());
            if (value == null) merged.removeParam(field);
            else merged.setParam(field, value);
        }
    }

    /**
     * 同名字段在各上游之间应保持同类型（契约，见 README「上游类型契约」）。
     * 现有值与新来值一边是集合、另一边不是时，说明某上游违反了契约——ADAPTIVE 按
     * 「谁的类型」决定的合并方式会让人困惑（标量→列表是覆盖、列表→标量是追加，
     * 同一对类型换个顺序结果就不同），所以这里记录下来，但不改变合并行为：
     * 契约该在上游修，框架不替上游做类型调和。
     *
     * <p>引擎不打日志（它是纯算法类，没有 putLog），告警收集起来由宿主模块输出——
     * 见 {@link #drainWarnings()}。</p>
     */
    private void warnTypeMismatch(String field, Object existing, Object incoming) {
        if (existing == null || incoming == null) return;
        if (typeBucket(existing).equals(typeBucket(incoming))) return;   // 同类型：正常，不打扰
        addWarning("字段 '" + field + "' 类型不一致：已有 " + existing.getClass().getSimpleName()
                + "，新来 " + incoming.getClass().getSimpleName()
                + "。同名字段应由上游节点保证同类型，请检查节点产出");
    }

    /**
     * 类型归类。Map 与 Collection 算不同类——两者都不是标量，但契约要求的是同类型，
     * Map 对 List 同样是不一致（ADAPTIVE 也会给出让人困惑的结果）。
     */
    private static String typeBucket(Object v) {
        if (v instanceof Map) return "map";
        if (v instanceof Collection) return "collection";
        return "scalar";
    }

    /** 取走本次执行收集到的告警（取后清空，由宿主模块负责输出） */
    public java.util.List<String> drainWarnings() {
        if (warnings.isEmpty()) return java.util.Collections.emptyList();
        java.util.List<String> out = new ArrayList<>(warnings);
        warnings.clear();
        return out;
    }

    /** 构建节点的完整输入：工作流初始输入 + 上游产出 */
    private TLMsg buildNodeInput(TLWorkflowNode node) {
        TLMsg input = new TLMsg();
        // 先拷贝工作流初始输入（含 userMessage）
        if (context.getInput() != null) {
            input.addArgs(context.getInput().getArgs());
            String um = context.getInput().getStringParam("userMessage", "");
            if (!um.isEmpty()) input.setParam("userMessage", um);
        }
        // 再合并上游产出
        TLMsg upstream = collectUpstreamInput(node.getId());
        if (upstream != null) input.addArgs(upstream.getArgs());
        // 会话上下文最后覆盖：上游 agent 的返回消息自带其 sessionId，
        // 合并后会把工作流级会话覆盖掉（sid 链污染）——此处恢复初始值
        if (context.getInput() != null) {
            TLMsg initial = context.getInput();
            if (initial.containsSystemParam("sessionId"))
                input.setSystemParam("sessionId", initial.getSystemParam("sessionId", ""));
            if (initial.containsSystemParam("rootSessionId"))
                input.setSystemParam("rootSessionId", initial.getSystemParam("rootSessionId", ""));
            if (initial.containsSystemParam("userId"))
                input.setSystemParam("userId", initial.getSystemParam("userId", ""));
            if (initial.containsSystemParam("roundId"))
                input.setSystemParam("roundId", initial.getSystemParam("roundId", ""));
            // 副作用幂等作用域（2026-12-28）：透传 run 级 scope 给节点（宿主在 runAgentNode 拼 nodeId）
            if (initial.containsSystemParam("idempotencyScope"))
                input.setSystemParam("idempotencyScope", initial.getSystemParam("idempotencyScope", ""));
            // 动态编排递归深度 + 计划/分组进度元数据（dynamic_agent 层级计划/嵌套计划）：透传给节点
            String[] extra = {TLAiAgentParamString.AI_P_DYNAMIC_DEPTH, TLAiAgentParamString.AI_P_PLAN_ID,
                    TLAiAgentParamString.AI_P_PLAN_REVISION, TLAiAgentParamString.AI_P_PLAN_DEPTH,
                    TLAiAgentParamString.AI_P_PARENT_PLAN_ID, TLAiAgentParamString.AI_P_PARENT_TASK_ID};
            for (String k : extra) {
                if (initial.containsSystemParam(k))
                    input.setSystemParam(k, initial.getSystemParam(k, ""));
            }
        }
        return input;
    }

    /**
     * 收尾仍在跑的节点：先落状态，再取消任务（{@link NodeTask#cancel()}）。
     * 取消失败不能挡住收尾——工作流已经超时/被中断，引擎必须能返回。
     */
    private void cancelRunning(String status) {
        for (Map.Entry<String, NodeTask> e : running.entrySet()) {
            setStatus(e.getKey(), status, 0L, "cancelled");
            try {
                e.getValue().cancel();
            } catch (Throwable t) {
                // 取消是尽力而为：异常留给宿主日志（引擎是纯算法类，不打日志）
                addWarning("取消节点 '" + e.getKey() + "' 失败: " + t);
            }
        }
        running.clear();
        runningStartTs.clear();
    }

    private void timeoutRemaining(String status) {
        // 先落工作流终态并快照（此刻 runningNodes 仍是在跑集合，resume 可推导 UNCERTAIN），
        // 再取消任务、给未跑节点补状态。
        setStatus("_workflow", status, 0L, "");
        checkpoint("WORKFLOW_TIMEOUT", "_workflow");
        cancelRunning(status);
        for (String nid : nodes.keySet()) {
            if (!completed.contains(nid) && !skipped.contains(nid) && !failed.contains(nid)
                    && !status.equals(context.getNodeStatus().get(nid))) {   // 运行中节点已由 cancelRunning 落状态
                setStatus(nid, status, 0L, "timeout");
            }
        }
    }

    /** 状态写入与进度通知的唯一入口：保证 context 与监听器不会漏掉任何一次状态变更。 */
    private void setStatus(String nodeId, String status, long durationMs, String detail) {
        context.putStatus(nodeId, status);
        emitProgress(nodeId, status, durationMs, detail);
    }

    /** 进度是旁路：监听器异常/慢回调不能影响工作流执行。 */
    private void emitProgress(String nodeId, String status, long durationMs, String detail) {
        NodeProgressListener l = progressListener;
        if (l == null) return;
        try {
            l.onNodeStatus(nodeId, status, durationMs, detail);
        } catch (Throwable ignored) {
            // 进度推送失败不影响工作流
        }
    }

    /**
     * 节点级超时检查：由调度线程执行，独立于工作流级 deadline。
     * 节点 timeout 单位为毫秒，0/负数 = 不限时。
     *
     * <p>必须先看 {@code isOver()}：任务可能恰好在判定窗口内完成，不能把已完成结果丢掉。
     * 取消是尽力而为——取消异常收集进 warnings，引擎仍须继续调度。</p>
     */
    private void expireNodeTimeouts() {
        if (running.isEmpty()) return;
        long now = System.currentTimeMillis();
        for (Map.Entry<String, NodeTask> e : new ArrayList<>(running.entrySet())) {
            String nid = e.getKey();
            TLWorkflowNode node = nodes.get(nid);
            if (node == null || node.getTimeout() <= 0) continue;
            Long startTs = runningStartTs.get(nid);
            if (startTs == null) continue;
            long elapsed = now - startTs;
            if (elapsed < node.getTimeout()) continue;

            NodeTask task = e.getValue();
            if (task.isOver()) continue;   // 已完成：交给 pollRunningTasks 正常收口

            running.remove(nid);
            runningStartTs.remove(nid);
            context.putDuration(nid, elapsed);
            try {
                task.cancel();
            } catch (Throwable t) {
                addWarning("取消超时节点 '" + nid + "' 失败: " + t);
            }
            // 失败事件带 detail=timeout；节点状态统一走 FAILED:timeout / RETRY:n/m
            handleNodeFailure(nid, node, "timeout");
        }
    }

    private void handleNodeFailure(String nid, TLWorkflowNode node) {
        handleNodeFailure(nid, node, null);
    }

    /**
     * @param reason null=普通失败；"timeout"=节点级超时（此时优先使用节点的 onTimeout 策略）
     */
    private void handleNodeFailure(String nid, TLWorkflowNode node, String reason) {
        boolean isTimeout = reason != null && !reason.isEmpty();
        // 失败节点也必须落一份 output：普通失败路径在 onAgentNodeDone 已写入任务结果；
        // 超时/提交失败没有结果，若不留占位，onTimeout=skip 放行后下游 collectUpstreamInput
        // 拿不到任何输入（不是"失败占位"，而是彻底缺失）。
        if (context.getOutput(nid) == null) {
            context.putOutput(nid, new TLMsg().setParam(RESULT, false)
                    .setParam("aiResponse", isTimeout
                            ? "（节点超时，未产出结果）" : "（节点失败，未产出结果）"));
        }
        String strategy = node.getOnFailure() != null ? node.getOnFailure() : "fail";
        if (isTimeout) {
            // onTimeout 只声明 fail|skip；retry 仍由 onFailure=retry 承担
            String timeoutStrategy = node.getOnTimeout();
            if (timeoutStrategy != null && !timeoutStrategy.isEmpty()) {
                if ("fail".equals(timeoutStrategy) || "skip".equals(timeoutStrategy)) {
                    strategy = timeoutStrategy;
                } else {
                    addWarning("节点 '" + nid + "' onTimeout 不支持策略 '" + timeoutStrategy
                            + "'（可用 fail|skip），按 fail 处理");
                    strategy = "fail";
                }
            }
        }
        if ("retry".equals(strategy)) {
            int used = retryCounts.merge(nid, 1, Integer::sum);
            int max = Math.max(0, node.getMaxRetries());
            if (used <= max) {
                // 不入 failed、不动 inDegree，主循环下一轮自然重排该节点
                setStatus(nid, "RETRY:" + used + "/" + max, 0L, isTimeout ? "timeout" : "");
                checkpoint("RETRY", nid);
                return;
            }
            strategy = isTimeout ? "retry(exhausted,timeout)" : "retry(exhausted)";
        } else if (isTimeout) {
            // fail → FAILED:timeout；skip → FAILED:timeout(skip)
            strategy = "fail".equals(strategy) ? "timeout" : "timeout(" + strategy + ")";
        }
        // skip / timeout(skip)：失败按策略被跳过放行下游，记 skipped（计入完成）而非 failed——
        // 否则 A || B 回退成功也永远 allDone=false → RESULT=false/partial；failedCount 只统计
        // 真正失败。节点状态仍如实标 FAILED:skip / FAILED:timeout(skip)。
        boolean skipStrategy = "skip".equals(strategy) || "timeout(skip)".equals(strategy);
        if (skipStrategy) skipped.add(nid);
        else failed.add(nid);
        setStatus(nid, "FAILED:" + strategy, 0L, isTimeout ? "timeout" : "");
        boolean fallbackFired = false;
        String fb = node.getFallbackNodeId();
        // H-3：降级目标必须真实存在于图中——配置笔误不得激活幻影节点（旧实现 inDegree.put(fb,0)
        // 凭空造出就绪条目，collectReady 取 nodes.get 得 null 后 NPE 炸掉整条工作流）
        boolean wantFallback = !"skip".equals(strategy) && !"timeout(skip)".equals(strategy)
                && fb != null && !fb.isEmpty() && !fb.equals(nid) && nodes.containsKey(fb);
        // 降级激活必须在死边传播**之前**：cascadeSkip 的 fallbackActivated 粘性守卫会拦住
        // 对 fb 及其下游的跳过。反过来的话 fb 先被进 skipped、下游也被级联跳过，激活只把
        // fb 自己移出 skipped —— fb 执行完下游仍永远不被选中。
        // 同时若 fb 已终态（多个失败节点指向同一 fb / fallbackNodeId 写错），不再改写状态。
        if (wantFallback && !completed.contains(fb) && !failed.contains(fb)) {
            // 2026-12-31 审计1231-3 D：fb 可能已被其他失败上游级联跳过（X→fb 先失败把 fb 与下游
            // 打 SKIPPED）——激活时撤销"因 fb 被跳过"打在其出边上的死边判定并把级联跳过的下游
            // 放回待执行，否则 fb 跑完下游仍永久 skipped。另：fb 正在跑时不覆盖 RUNNING 状态展示。
            boolean wasSkipped = skipped.remove(fb);
            fallbackActivated.add(fb);
            inDegree.put(fb, 0);
            if (!running.containsKey(fb)) setStatus(fb, "FALLBACK_READY", 0L, "");
            if (wasSkipped) reviveSkippedAlongDeadEdges(fb);
            fallbackFired = true;
        }
        if ("skip".equals(strategy) || "timeout(skip)".equals(strategy)) {
            onNodeDone(nid);
        } else {
            // 失败节点的出边按"死入边"传播给下游（fallback 场景同样要传播，激活已提前）。
            // join-aware：下游 join 若还有其他活上游 → 会带着失败占位继续执行；
            // 否则标 SKIPPED —— 不能让它悬空（既不执行、也无终态）。
            for (TLWorkflowEdge edge : outEdges.getOrDefault(nid, Collections.emptyList())) {
                cascadeSkip(nid, edge);
            }
        }
        // 原子转移：失败终态 + 出边死传播 + fallback 激活全部完成后才落快照
        checkpoint(fallbackFired ? "FALLBACK_ACTIVATED" : "NODE_FAILED", nid);
    }

    /**
     * 2026-12-31 审计1231-3 D：降级目标被提前级联跳过、随后又被另一失败节点激活时调用。
     * 撤销"因 fb 被跳过"打在其出边上的死边判定（edgeDecisions/decidedIn/inDegree 还原），
     * 并把沿该死边级联跳过的下游递归放回待执行——fb 真正完成时 onNodeDone 会重新按 LIVE
     * 传播，下游照常就绪（conditional 分支未命中则再由 cascadeSkip 正常跳过）。
     */
    private void reviveSkippedAlongDeadEdges(String nid) {
        for (TLWorkflowEdge out : outEdges.getOrDefault(nid, Collections.emptyList())) {
            String to = out.getTo();
            String key = edgeKey(nid, out);
            if (!"DEAD".equals(edgeDecisions.get(key))) continue;
            edgeDecisions.remove(key);
            decidedIn.computeIfPresent(to, (k, v) -> Math.max(0, v - 1));
            inDegree.computeIfPresent(to, (k, v) -> v + 1);
            if (skipped.remove(to)) {
                reviveSkippedAlongDeadEdges(to);
            }
        }
    }

    // ==================== 条件求值 ====================

    private boolean edgeMatches(TLWorkflowEdge edge, boolean condResult) {
        String c = edge.getCondition();
        if (c == null) return true;
        return condResult ? "true".equals(c) : "false".equals(c);
    }

    private boolean evalCondition(TLWorkflowNode node, TLMsg upstream) {
        Map<String, String> nodeParams = node.getParams();
        String expr = nodeParams != null ? nodeParams.get("expression") : null;
        if (expr == null || expr.isEmpty()) {
            // 无表达式：直接读上游合并结果的 RESULT（|| 路由节点依赖此语义）
            return upstream != null && upstream.parseBoolean(RESULT, false);
        }
        try {
            // path op literal：只切前两段，其余**原样**作为字面量——按 \s+ 全切再拼回会
            // 把引号内的连续空格压缩成一个（'a  b' 变 'a b'，比较永远不成立）。
            java.util.regex.Matcher m = CONDITION_PATTERN.matcher(expr.trim());
            if (!m.matches()) {
                addWarning("条件表达式格式不支持（应为 '路径 运算符 值'）[" + expr + "]，按 false 处理");
                return false;
            }
            String path = m.group(1), op = m.group(2), valStr = m.group(3).trim();
            Object actual = context.getValueByPath(path);
            if (actual == null) {
                addWarning("条件求值：路径 '" + path + "' 无值（节点未产出该字段？）["
                        + expr + "]，按 false 处理");
                return false;
            }

            // 字符串模式：引号字面量仅对 == / != 有意义
            boolean strMode = valStr.length() >= 2
                    && ((valStr.startsWith("'") && valStr.endsWith("'"))
                        || (valStr.startsWith("\"") && valStr.endsWith("\"")));
            if (strMode) {
                String b = valStr.substring(1, valStr.length() - 1);
                switch (op) {
                    case "==": return String.valueOf(actual).equals(b);
                    case "!=": return !String.valueOf(actual).equals(b);
                    default:
                        addWarning("条件表达式运算符 '" + op + "' 不支持字符串比较（可用 == / !=）["
                                + expr + "]，按 false 处理");
                        return false;
                }
            }

            double a = toDouble(actual), b = Double.parseDouble(valStr);
            switch (op) {
                case ">":  return a > b;
                case ">=": return a >= b;
                case "<":  return a < b;
                case "<=": return a <= b;
                // 浮点精确比较 0.1+0.2 == 0.3 恒 false；数值比较用容差
                case "==": return Math.abs(a - b) < 1e-9;
                case "!=": return Math.abs(a - b) >= 1e-9;
                default:
                    addWarning("条件表达式运算符 '" + op + "' 不支持 [" + expr + "]，按 false 处理");
                    return false;
            }
        } catch (Exception e) {
            // 表达式写错/值不能转数字时不能静默当"假"——下游会拿到错误分支且无人知晓。
            // 收集到 warnings，由宿主 drainWarnings 统一 WARN 输出。
            addWarning("条件求值失败 [" + expr + "]: " + e.getMessage());
            return false;
        }
    }

    private double toDouble(Object v) {
        if (v instanceof Number) return ((Number) v).doubleValue();
        // 不能吞异常返回 0：会让 "n.score > 60" 遇到 score="abc" 时静默走 false 分支，
        // 并绕过 evalCondition 的 warnings 通道。抛出去由调用方 catch 收集告警。
        String s = v == null ? "" : v.toString().trim();
        if (s.isEmpty()) throw new NumberFormatException("空值无法参与数值比较");
        return Double.parseDouble(s);
    }

    // ==================== 拓扑排序 ====================

    private List<String> topologicalSort() {
        Map<String, Integer> indeg = new HashMap<>();
        for (String nid : nodes.keySet())
            indeg.put(nid, inEdges.get(nid).size());

        Queue<String> queue = new LinkedList<>();
        for (Map.Entry<String, Integer> e : indeg.entrySet())
            if (e.getValue() == 0) queue.offer(e.getKey());

        List<String> order = new ArrayList<>();
        while (!queue.isEmpty()) {
            String nid = queue.poll();
            order.add(nid);
            for (TLWorkflowEdge edge : outEdges.getOrDefault(nid, Collections.emptyList())) {
                int v = indeg.merge(edge.getTo(), -1, Integer::sum);
                if (v == 0) queue.offer(edge.getTo());
            }
        }
        return order.size() == nodes.size() ? order : null;
    }

    // ==================== 结果构建 ====================

    private TLMsg buildResult(boolean success, String message) {
        TLMsg result = new TLMsg();
        result.setParam(RESULT, success);
        result.setParam("message", message);
        result.setParam("totalNodes", nodes.size());
        result.setParam("completedCount", completed.size());
        result.setParam("skippedCount", skipped.size());
        result.setParam("failedCount", failed.size());

        List<String> completedIds = new ArrayList<>(completed);
        List<String> uncompletedIds = new ArrayList<>();
        for (String nid : nodes.keySet()) {
            if (!completed.contains(nid) && !skipped.contains(nid))
                uncompletedIds.add(nid);
        }
        result.setParam(COMPLETEDMSGLIST, completedIds);
        result.setParam(UNCOMPLETEDMSGLIST, uncompletedIds);
        result.setParam("nodeOutputs", new HashMap<>(context.getNodeOutputs()));
        result.setParam("nodeStatus", new HashMap<>(context.getNodeStatus()));
        result.setParam("nodeDuration", new HashMap<>(context.getNodeDuration()));
        return result;
    }
}
