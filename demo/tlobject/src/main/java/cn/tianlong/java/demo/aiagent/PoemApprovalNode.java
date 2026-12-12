package cn.tianlong.java.demo.aiagent;

import cn.tianlong.tlobject.aiagent.workflow.TLWorkflowApprovalNode;
import cn.tianlong.tlobject.base.TLObjectFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * 诗歌工作流的自定义审批节点：继承 {@link TLWorkflowApprovalNode}，
 * 把合并后的上游产出（两位评委的评审记录：原诗 + 评审）整理成便于审批的
 * “分行/字数 + 正文”视图。
 *
 * <p>只覆盖 {@link #renderApprovalContext(ApprovalContext)}——上游正文/合并字段由基类
 * 统一提取（不必自己解析 upstreamInput/upstream），本类只做展示格式；单条 2000 字 /
 * 总 8000 字 / 最多 10 节的总量裁剪由基类兜底。</p>
 *
 * <p>配置示例（poemWorkflow_config.xml 的 &lt;modules&gt;）：
 * <pre>
 * &lt;module name="confirmSummary"
 *         classfile="cn.tianlong.java.demo.aiagent.PoemApprovalNode"
 *         message="确认两位评委的评审意见，进入最终评审？"/&gt;
 * </pre>
 */
public class PoemApprovalNode extends TLWorkflowApprovalNode {

    public PoemApprovalNode() { super(); }

    public PoemApprovalNode(String name) { super(name); }

    public PoemApprovalNode(String name, TLObjectFactory factory) { super(name, factory); }

    @Override
    protected List<String> renderApprovalContext(ApprovalContext ctx) {
        List<String> sections = new ArrayList<>();
        if (ctx == null || ctx.upstreamResponses().isEmpty()) return sections;
        sections.add("共收到 " + ctx.upstreamResponses().size()
                + " 份评审意见，请确认是否进入最终评审。");
        for (String raw : ctx.upstreamResponses()) {
            if (raw == null || raw.trim().isEmpty()) continue;
            String text = raw.trim();
            String label = "";
            int lineEnd = text.indexOf('\n');
            if (lineEnd > 0) {
                String first = text.substring(0, lineEnd).trim();
                if (first.startsWith("【") && first.endsWith("】")) {
                    label = first;
                    text = text.substring(lineEnd + 1).trim();
                }
            }
            int lines = 0;
            for (String line : text.split("\n", -1)) {
                if (!line.trim().isEmpty()) lines++;
            }
            String header = label.isEmpty() ? "评审意见" : label;
            sections.add(header + "（约 " + lines + " 行 / " + text.length() + " 字）\n" + text);
        }
        return sections;
    }
}
