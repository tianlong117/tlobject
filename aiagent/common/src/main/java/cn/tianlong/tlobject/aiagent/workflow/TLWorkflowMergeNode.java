package cn.tianlong.tlobject.aiagent.workflow;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工作流合并节点（控制节点模块）。
 *
 * <p>它让配置里每个表达式 id 都有具体模块定义：合并点在 {@code <modules>} 中声明为
 * {@code <module name="mergedPoems" sameClassAs="mergeNode" mergeFields="..."/>}。
 * 宿主在节点初始化前按本类/别名把同名节点标为 JOIN；引擎执行到 JOIN 时经
 * {@code runControlNode} 调用本模块的 {@code merge} 动作，由本类解析 {@code mergeFields}
 * 并真正执行字段合并（上游产出以 {@code upstream} 列表传入）。
 *
 * <p>模块不执行 Agent/不调 LLM；若被误当普通 Agent 调用，返回结构化错误。
 */
public class TLWorkflowMergeNode extends TLBaseModule {

    /** mergeFields="字段:策略,..." 解析后的字段级策略 */
    private final Map<String, TLStateReducer> fieldReducers = new LinkedHashMap<>();

    public TLWorkflowMergeNode() { super(); }

    public TLWorkflowMergeNode(String name) { super(name); }

    public TLWorkflowMergeNode(String name, TLObjectFactory factory) { super(name, factory); }

    @Override
    protected TLBaseModule init() { return this; }

    @Override
    protected void setModuleParams() {
        fieldReducers.clear();
        String spec = getParamNonEmpty("mergeFields");
        if (spec == null) return;
        for (String pair : spec.split(",")) {
            int colon = pair.indexOf(':');
            if (colon <= 0) {
                if (!pair.trim().isEmpty()) {
                    putLog("mergeNode [" + name + "] mergeFields 格式应为"
                            + " <字段>:<策略>，忽略: " + pair.trim(), LogLevel.WARN);
                }
                continue;
            }
            String field = pair.substring(0, colon).trim();
            String strategy = pair.substring(colon + 1).trim();
            if (field.isEmpty() || strategy.isEmpty()
                    || "aiResponse".equals(field)
                    || TLWorkflowEngine.RESERVED_MERGE_FIELDS.contains(field)) {
                putLog("mergeNode [" + name + "] 字段/策略非法或保留: " + pair.trim(),
                        LogLevel.WARN);
                continue;
            }
            TLStateReducer reducer = resolveReducer(strategy);
            if (reducer == null) {
                putLog("mergeNode [" + name + "] 未知策略 '" + strategy + "'，已忽略；可用内置: "
                        + TLReducers.knownNames() + "，或自定义类的全限定名", LogLevel.WARN);
                continue;
            }
            if (fieldReducers.put(field, reducer) != null) {
                putLog("mergeNode [" + name + "] field=" + field + " 重复，后者覆盖",
                        LogLevel.WARN);
            }
        }
    }

    private TLStateReducer resolveReducer(String strategy) {
        TLStateReducer builtin = TLReducers.byName(strategy);
        if (builtin != null) return builtin;
        if (strategy.indexOf('.') <= 0) return null;
        try {
            Class<?> cls = Class.forName(strategy, false, getClass().getClassLoader());   // H-8：先类型检查再实例化
            if (!TLStateReducer.class.isAssignableFrom(cls)) return null;
            return (TLStateReducer) cls.getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException | LinkageError e) {
            return null;
        }
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        if ("merge".equals(msg.getAction())) {
            return doMerge(msg);
        }
        return createMsg().setParam(RESULT, false)
                .setParam("error", "merge node is a workflow control node, not an agent");
    }

    /**
     * 执行合并：输入 {@code upstream} = List<Map{nodeId, output:TLMsg}>。
     * 按 fieldReducers/默认 adaptive 合并 args，收拢 upstreamResponses，返回合并产物。
     */
    private TLMsg doMerge(TLMsg msg) {
        TLMsg merged = new TLMsg();
        List<String> responses = new ArrayList<>();
        boolean allOk = true;
        Object upsObj = msg.getParam("upstream");
        if (upsObj instanceof List) {
            for (Object o : (List<?>) upsObj) {
                if (!(o instanceof Map)) continue;
                Map<?, ?> item = (Map<?, ?>) o;
                String nodeId = String.valueOf(item.get("nodeId"));
                Object outObj = item.get("output");
                if (!(outObj instanceof TLMsg)) continue;
                TLMsg output = (TLMsg) outObj;
                // 合并节点的 RESULT = 各上游 RESULT 的"与"：|| 回退的路由读合流 RESULT，
                // 上游有失败时必须为 false（此前无条件写 true，导致回退分支永不执行）。
                if (!output.parseBoolean(RESULT, true)) allOk = false;
                mergeArgs(merged, output.getArgs());
                Object collected = output.getParam("upstreamResponses");
                if (collected instanceof List) {
                    for (Object r : (List<?>) collected) {
                        if (r != null) responses.add(r.toString());
                    }
                } else {
                    String resp = output.getStringParam("aiResponse", "");
                    if (!resp.isEmpty()) responses.add("【" + nodeId + "】\n" + resp);
                }
            }
        }
        finalizeFields(merged);
        if (!responses.isEmpty()) merged.setParam("upstreamResponses", responses);
        return merged.setParam(RESULT, allOk);
    }

    private void mergeArgs(TLMsg merged, Map<String, ?> incoming) {
        if (incoming == null || incoming.isEmpty()) return;
        for (Map.Entry<String, ?> entry : incoming.entrySet()) {
            String field = entry.getKey();
            if (TLWorkflowEngine.RESERVED_MERGE_FIELDS.contains(field)) continue;
            TLStateReducer reducer = fieldReducers.getOrDefault(field, TLReducers.ADAPTIVE);
            Object value = reducer.reduce(merged.getParam(field), entry.getValue());
            if (value == null) merged.removeParam(field);
            else merged.setParam(field, value);
        }
    }

    private void finalizeFields(TLMsg merged) {
        for (Map.Entry<String, TLStateReducer> e : fieldReducers.entrySet()) {
            if (!merged.containsParam(e.getKey())) continue;
            Object value = e.getValue().finalizeValue(merged.getParam(e.getKey()));
            if (value == null) merged.removeParam(e.getKey());
            else merged.setParam(e.getKey(), value);
        }
    }

    Map<String, TLStateReducer> fieldReducersView() {
        return fieldReducers;
    }
}
