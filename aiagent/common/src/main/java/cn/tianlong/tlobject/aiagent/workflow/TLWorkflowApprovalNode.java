package cn.tianlong.tlobject.aiagent.workflow;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工作流审批节点（控制节点模块）。
 *
 * <p>配置里每个表达式 id 都有具体模块定义：
 * {@code <module name="confirmSummary" sameClassAs="approvalNode" message="确认生成总结？"/>}。
 * 宿主在节点初始化前按本类/别名把同名节点标为 APPROVAL；引擎执行到审批点时经
 * {@code runControlNode} 调用本模块的 {@code evaluate} 动作：
 * 未批准返回 pause/pauseReason/message，已批准返回 approvalDecision=approved。
 * 图级暂停/快照/恢复由引擎负责（控制流语义），审批提示与判定由本模块负责。
 *
 * <p>模块不执行 Agent/不调 LLM；若被误当普通 Agent 调用，返回结构化错误。
 */
public class TLWorkflowApprovalNode extends TLBaseModule {

    /** 审批弹框文案（配置 message） */
    private String approvalMessage;

    public TLWorkflowApprovalNode() { super(); }

    public TLWorkflowApprovalNode(String name) { super(name); }

    public TLWorkflowApprovalNode(String name, TLObjectFactory factory) { super(name, factory); }

    @Override
    protected TLBaseModule init() { return this; }

    @Override
    protected void setModuleParams() {
        approvalMessage = getParamNonEmpty("message", "确认继续执行？");
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        if ("evaluate".equals(msg.getAction())) {
            boolean approved = msg.parseBoolean("approvalApproved", false);
            TLMsg ret = createMsg().setParam(RESULT, true)
                    .setParam("approvalMessage", approvalMessage);
            if (approved) {
                ret.setParam("approvalDecision", "approved");
            } else {
                ret.setParam("pause", true).setParam("pauseReason", "APPROVAL_REQUIRED");
                List<String> context = buildApprovalContext(msg);
                if (context != null && !context.isEmpty()) {
                    ret.setParam("approvalContext", context);
                }
            }
            return ret;
        }
        return createMsg().setParam(RESULT, false)
                .setParam("error", "approval node is a workflow control node, not an agent");
    }

    /**
     * 生成审批依据（模板方法）：先把引擎传入的标准参数统一提取成
     * {@link ApprovalContext}（上游正文 + 合并字段 + 原始上游 + 合并产物），再交
     * {@link #renderApprovalContext(ApprovalContext)} 渲染，最后由基类统一做总量裁剪
     * （单条 2000 字 / 总 8000 字 / 最多 10 节）。
     *
     * <p>个性化审批视图请覆盖 {@link #renderApprovalContext(ApprovalContext)}：拿到的是
     * 已提取好的"上一环结果"，不必每个子类重复解析 {@code upstreamInput}/{@code upstream}/
     * {@code mergeFieldNames}。旧子类直接覆盖本方法仍兼容（完全接管提取与渲染）。</p>
     *
     * <p>入参约定（引擎 runControlNode 传入）：
     * upstreamInput=引擎合并后的上游输入（含 upstreamResponses/合并字段）；
     * upstream=直接上游原始列表（nodeId/output）；mergeFieldNames=上游 merge 节点声明的业务字段名。</p>
     */
    protected List<String> buildApprovalContext(TLMsg input) {
        return capApprovalSections(renderApprovalContext(extractApprovalContext(input)));
    }

    /**
     * 标准提取：上游正文（合并产物 {@code upstreamResponses} 优先，缺失时回退直接上游的
     * {@code aiResponse} 并以【节点名】分段）+ 白名单合并字段 + 原始直接上游 + 合并产物。
     * 返回的集合均为只读视图。
     */
    @SuppressWarnings("unchecked")
    protected ApprovalContext extractApprovalContext(TLMsg input) {
        if (input == null)
            return new ApprovalContext(List.of(), Map.of(), List.of(), null);

        Object ui = input.getParam("upstreamInput");
        TLMsg merged = ui instanceof TLMsg ? (TLMsg) ui : null;

        // 直接上游原始列表（nodeId/output）：自定义视图需要追溯单节点细节时用
        List<Map<String, Object>> upstream = new ArrayList<>();
        Object ups = input.getParam("upstream");
        if (ups instanceof List) {
            for (Object o : (List<?>) ups) {
                if (o instanceof Map) upstream.add((Map<String, Object>) o);
            }
        }

        // 上游正文：合并产物优先（汇聚点已收拢多段），缺失回退原始上游
        List<String> responses = new ArrayList<>();
        if (merged != null) {
            Object collected = merged.getParam("upstreamResponses");
            if (collected instanceof List) {
                for (Object o : (List<?>) collected) {
                    if (o == null) continue;
                    String text = String.valueOf(o);
                    if (!text.trim().isEmpty()) responses.add(text);
                }
            }
        }
        if (responses.isEmpty()) {
            for (Map<String, Object> item : upstream) {
                Object out = item.get("output");
                if (!(out instanceof TLMsg)) continue;
                String resp = ((TLMsg) out).getStringParam("aiResponse", "");
                if (!resp.trim().isEmpty()) {
                    responses.add("【" + item.get("nodeId") + "】\n" + resp);
                }
            }
        }

        // 上游 merge 节点声明过的业务字段（白名单，避免内部 args 泄露）
        Map<String, Object> fields = new LinkedHashMap<>();
        if (merged != null) {
            Object names = input.getParam("mergeFieldNames");
            if (names instanceof List) {
                for (Object n : (List<?>) names) {
                    if (n == null) continue;
                    String field = String.valueOf(n);
                    if (merged.containsParam(field)) fields.put(field, merged.getParam(field));
                }
            }
        }

        return new ApprovalContext(
                Collections.unmodifiableList(responses),
                Collections.unmodifiableMap(fields),
                Collections.unmodifiableList(upstream),
                merged);
    }

    /**
     * 个性化钩子：默认实现 = 上游正文逐段 + 一行【合并字段】。
     * 子类覆盖它即可定制审批视图，无需再解析上游入参；返回的段落由基类统一裁剪。
     */
    protected List<String> renderApprovalContext(ApprovalContext ctx) {
        List<String> sections = new ArrayList<>();
        if (ctx == null) return sections;
        sections.addAll(ctx.upstreamResponses());
        if (!ctx.mergeFields().isEmpty()) {
            StringBuilder fields = new StringBuilder("【合并字段】");
            for (Map.Entry<String, Object> e : ctx.mergeFields().entrySet()) {
                if (fields.length() > "【合并字段】".length()) fields.append(", ");
                fields.append(e.getKey()).append('=').append(e.getValue());
            }
            sections.add(fields.toString());
        }
        return sections;
    }

    /** 总量裁剪（对默认渲染与自定义渲染一视同仁）：单条 2000 字、总 8000 字、最多 10 节。 */
    protected static List<String> capApprovalSections(List<String> sections) {
        List<String> out = new ArrayList<>();
        if (sections == null) return out;
        int budget = 8000;
        for (String raw : sections) {
            if (raw == null) continue;
            String s = raw.length() > 2000 ? truncate(raw, 2000) : raw;
            if (budget <= 0) break;
            if (s.length() > budget) s = truncate(s, budget);
            out.add(s);
            budget -= s.length();
            if (out.size() >= 10) break;
        }
        return out;
    }

    /**
     * 标准提取结果（只读视图）。个性化渲染只依赖它：
     * upstreamResponses=上游正文分段（可能带【节点名】前缀）；
     * mergeFields=按 mergeFieldNames 白名单过滤后的合并字段；
     * upstream=直接上游原始列表（nodeId/output）；merged=引擎合并产物（可为 null）。
     */
    public record ApprovalContext(List<String> upstreamResponses,
                                  Map<String, Object> mergeFields,
                                  List<Map<String, Object>> upstream,
                                  TLMsg merged) {
    }

    private static final String TRUNCATE_MARKER = "\n……（已截断，完整内容见工作流快照）……\n";

    protected static String truncate(String value, int max) {
        if (value == null || value.length() <= max || max <= 0) return value;
        // 按标记实际长度扣预算：旧实现硬编码 -20（标记实际 22 字），max 41~76 时 tail 为负直接
        // StringIndexOutOfBoundsException；max>=81 时结果又超 max 2 字。预算不足放标记则直接截断。
        int budget = max - TRUNCATE_MARKER.length();
        if (budget <= 2) return value.substring(0, max);
        int head = budget * 3 / 4;
        int tail = budget - head;
        return value.substring(0, head)
                + TRUNCATE_MARKER
                + value.substring(value.length() - tail);
    }

    String approvalMessageView() { return approvalMessage; }
}
