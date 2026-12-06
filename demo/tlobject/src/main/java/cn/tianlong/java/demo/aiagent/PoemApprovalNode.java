package cn.tianlong.java.demo.aiagent;

import cn.tianlong.tlobject.aiagent.workflow.TLWorkflowApprovalNode;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 诗歌工作流的自定义审批节点：继承 {@link TLWorkflowApprovalNode}，
 * 把合并后的诗人稿件整理成便于审批的“分行/字数 + 正文”视图。
 *
 * <p>配置示例（poemWorkflow_config.xml 的 &lt;modules&gt;）：
 * <pre>
 * &lt;module name="confirmSummary"
 *         classfile="cn.tianlong.java.demo.aiagent.PoemApprovalNode"
 *         message="确认生成总结？"/&gt;
 * </pre>
 *
 * <p>审批依据来自引擎传入的 {@code upstreamInput}（合并节点产物的
 * {@code upstreamResponses}：每个诗人一段）或原始 {@code upstream} 列表。
 */
public class PoemApprovalNode extends TLWorkflowApprovalNode {

    public PoemApprovalNode() { super(); }

    public PoemApprovalNode(String name) { super(name); }

    public PoemApprovalNode(String name, TLObjectFactory factory) { super(name, factory); }

    @Override
    protected List<String> buildApprovalContext(TLMsg input) {
        List<String> poems = new ArrayList<>();
        if (input != null) {
            Object ui = input.getParam("upstreamInput");
            if (ui instanceof TLMsg) {
                Object responses = ((TLMsg) ui).getParam("upstreamResponses");
                if (responses instanceof List) {
                    for (Object o : (List<?>) responses) {
                        if (o != null && !String.valueOf(o).trim().isEmpty()) {
                            poems.add(String.valueOf(o));
                        }
                    }
                }
            }
            if (poems.isEmpty()) {
                Object ups = input.getParam("upstream");
                if (ups instanceof List) {
                    for (Object o : (List<?>) ups) {
                        if (!(o instanceof Map)) continue;
                        Map<?, ?> item = (Map<?, ?>) o;
                        Object out = item.get("output");
                        if (!(out instanceof TLMsg)) continue;
                        String resp = ((TLMsg) out).getStringParam("aiResponse", "");
                        if (!resp.isEmpty()) {
                            poems.add("【" + item.get("nodeId") + "】\n" + resp);
                        }
                    }
                }
            }
        }

        List<String> sections = new ArrayList<>();
        if (poems.isEmpty()) return sections;
        sections.add("共收到 " + poems.size() + " 份诗稿，请确认是否进入总结评测。");
        int budget = 8000 - sections.get(0).length();
        int count = 0;
        for (String raw : poems) {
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
            String header = label.isEmpty() ? "诗稿" : label;
            String section = header + "（约 " + lines + " 行 / " + text.length() + " 字）\n" + text;
            if (section.length() > 2000) section = truncate(section, 2000);
            if (budget <= 0 || count >= 10) break;
            if (section.length() > budget) section = truncate(section, budget);
            sections.add(section);
            budget -= section.length();
            count++;
        }
        return sections;
    }
}
