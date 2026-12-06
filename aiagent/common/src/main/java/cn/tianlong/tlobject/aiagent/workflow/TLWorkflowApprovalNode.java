package cn.tianlong.tlobject.aiagent.workflow;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import java.util.ArrayList;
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
     * 生成审批依据（子类可覆盖成业务视图）。输入：
     * upstreamInput=引擎合并后的上游输入（含 upstreamResponses/合并字段）；
     * upstream=直接上游原始列表（nodeId/output），便于子类自行追溯；
     * mergeFieldNames=上游 merge 节点声明的业务字段名。
     */
    protected List<String> buildApprovalContext(TLMsg input) {
        List<String> sections = new ArrayList<>();
        if (input == null) return sections;

        Object ui = input.getParam("upstreamInput");
        TLMsg merged = ui instanceof TLMsg ? (TLMsg) ui : null;
        boolean hasBody = false;
        if (merged != null) {
            Object responses = merged.getParam("upstreamResponses");
            if (responses instanceof List) {
                for (Object o : (List<?>) responses) {
                    if (o == null) continue;
                    sections.add(truncate(String.valueOf(o), 2000));
                    hasBody = true;
                    if (sections.size() >= 10) break;
                }
            }
        }
        if (!hasBody) {
            Object ups = input.getParam("upstream");
            if (ups instanceof List) {
                for (Object o : (List<?>) ups) {
                    if (!(o instanceof Map)) continue;
                    Map<?, ?> item = (Map<?, ?>) o;
                    Object out = item.get("output");
                    if (!(out instanceof TLMsg)) continue;
                    String resp = ((TLMsg) out).getStringParam("aiResponse", "");
                    if (!resp.isEmpty()) {
                        sections.add(truncate("【" + item.get("nodeId") + "】\n" + resp, 2000));
                        if (sections.size() >= 10) break;
                    }
                }
            }
        }

        // 上游 merge 节点声明过的业务字段（白名单，避免内部 args 泄露）
        StringBuilder fields = new StringBuilder();
        Object names = input.getParam("mergeFieldNames");
        if (merged != null && names instanceof List) {
            for (Object n : (List<?>) names) {
                if (n == null) continue;
                String field = String.valueOf(n);
                if (!merged.containsParam(field)) continue;
                if (fields.length() > 0) fields.append(", ");
                fields.append(field).append('=').append(merged.getParam(field));
            }
        }
        if (fields.length() > 0) sections.add("【合并字段】" + fields);

        // 总预算 8000 字；超长截断最后一节，最多 10 节
        List<String> out = new ArrayList<>();
        int budget = 8000;
        for (String s : sections) {
            if (budget <= 0) break;
            if (s.length() > budget) s = truncate(s, budget);
            out.add(s);
            budget -= s.length();
            if (out.size() >= 10) break;
        }
        return out;
    }

    protected static String truncate(String value, int max) {
        if (value == null || value.length() <= max || max <= 40) return value;
        int head = max * 3 / 4;
        int tail = max - head - 20;
        return value.substring(0, head)
                + "\n……（已截断，完整内容见工作流快照）……\n"
                + value.substring(value.length() - tail);
    }

    String approvalMessageView() { return approvalMessage; }
}
