package cn.tianlong.tlobject.aiagent.workflow;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 工作流图的 JSON 编解码与指纹（checkpoint 用）。
 *
 * <p>编码保证**规范化**：节点按 id 排序、params/reducer 按字段名排序、边按
 * (from,to,condition) 排序、JSON 键序固定——因此同构图的哈希稳定（与 Map 插入顺序无关），
 * 任一节点/边字段变化都会改变哈希。
 *
 * <p>恢复语义：resume 以 {@code graphSnapshot} 为权威重建图（动态图场景没有"当前配置图"
 * 可比），{@code graphHash} 只做**完整性校验**（防 DB 篡改/截断）。未知 reducer 名
 * 拒绝解码（fail-closed，不静默降级）。
 *
 * @author tianlong
 * @since 2026/12/5
 */
public final class TLWorkflowGraphCodec {

    /** 与 gson 版本无关的稳定输出（关闭 HTML 转义，避免跨版本哈希漂移）。 */
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    /** 规范化策略名（byName 的规范名，用于实例 → 名字的反查） */
    private static final String[] REDUCER_NAMES = {
            "lastWriteWins", "append", "min", "max", "sum", "or", "and",
            "mapMerge", "setUnion", "vote", "bestOf", "adaptive"
    };

    /** 图 JSON 格式版本（M-W2：缺省 v 视为旧版兼容读取）。 */
    public static final int FORMAT_VERSION = 1;

    private TLWorkflowGraphCodec() {}

    /** 解码结果：图定义 */
    public static final class Graph {
        public final Map<String, TLWorkflowNode> nodes;
        public final List<TLWorkflowEdge> edges;

        public Graph(Map<String, TLWorkflowNode> nodes, List<TLWorkflowEdge> edges) {
            this.nodes = nodes;
            this.edges = edges;
        }
    }

    // ==================== encode ====================

    /** 规范化编码节点与边（节点/边/字段全部排序）。 */
    public static String encode(Map<String, TLWorkflowNode> nodes, List<TLWorkflowEdge> edges) {
        JsonObject root = new JsonObject();
        root.addProperty("v", FORMAT_VERSION);   // M-W2：图 JSON 格式版本

        JsonArray ns = new JsonArray();
        List<String> ids = new ArrayList<>(nodes.keySet());
        Collections.sort(ids);
        for (String id : ids) {
            ns.add(encodeNode(nodes.get(id)));
        }
        root.add("nodes", ns);

        JsonArray es = new JsonArray();
        List<TLWorkflowEdge> sorted = new ArrayList<>(edges);
        sorted.sort(Comparator
                .comparing((TLWorkflowEdge e) -> e.getFrom(), Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(e -> e.getTo(), Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(e -> e.getCondition(), Comparator.nullsFirst(Comparator.naturalOrder())));
        for (TLWorkflowEdge e : sorted) {
            JsonObject o = new JsonObject();
            if (e.getFrom() != null) o.addProperty("from", e.getFrom());
            if (e.getTo() != null) o.addProperty("to", e.getTo());
            if (e.getCondition() != null) o.addProperty("condition", e.getCondition());
            es.add(o);
        }
        root.add("edges", es);
        return GSON.toJson(root);
    }

    private static JsonObject encodeNode(TLWorkflowNode n) {
        JsonObject o = new JsonObject();
        setIfNotNull(o, "id", n.getId());
        setIfNotNull(o, "type", n.getType() != null ? n.getType().name() : null);
        setIfNotNull(o, "module", n.getModule());
        setIfNotNull(o, "sameClassAs", n.getSameClassAs());
        setIfNotNull(o, "classfile", n.getClassfile());
        setIfNotNull(o, "action", n.getAction());

        JsonObject params = new JsonObject();
        for (Map.Entry<String, String> e : new TreeMap<>(n.getParams()).entrySet()) {
            if (e.getValue() != null) params.addProperty(e.getKey(), e.getValue());
        }
        o.add("params", params);

        JsonObject reducers = new JsonObject();
        for (Map.Entry<String, TLStateReducer> e : new TreeMap<>(n.getFieldReducers()).entrySet()) {
            reducers.addProperty(e.getKey(), reducerName(e.getValue()));
        }
        o.add("fieldReducers", reducers);

        o.addProperty("timeout", n.getTimeout());
        setIfNotNull(o, "onFailure", n.getOnFailure());
        o.addProperty("maxRetries", n.getMaxRetries());
        setIfNotNull(o, "onTimeout", n.getOnTimeout());
        setIfNotNull(o, "fallbackNodeId", n.getFallbackNodeId());
        return o;
    }

    private static void setIfNotNull(JsonObject o, String key, String value) {
        if (value != null) o.addProperty(key, value);
    }

    private static String reducerName(TLStateReducer reducer) {
        for (String name : REDUCER_NAMES) {
            if (TLReducers.byName(name) == reducer) return name;
        }
        // 自定义 Reducer（配置里的类全限定名）：编码为类名，解码时反射实例化。
        // 不能像旧实现那样直接抛异常——checkpointEnabled 时每次运行前都要编码整张图，
        // 抛异常会让"自定义合并策略 + 断点"组合直接起不来。
        return reducer.getClass().getName();
    }

    // ==================== decode ====================

    /** 解码图；结构/策略非法时抛 IllegalArgumentException（resume 拒绝恢复）。 */
    public static Graph decode(String json) {
        if (json == null || json.trim().isEmpty()) {
            throw new IllegalArgumentException("graphSnapshot 为空");
        }
        JsonObject root;
        try {
            root = JsonParser.parseString(json).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("graphSnapshot 非法 JSON: " + e.getMessage(), e);
        }

        if (root.has("v") && !root.get("v").isJsonNull()) {
            int v;
            try { v = root.get("v").getAsInt(); }
            catch (RuntimeException e) { throw new IllegalArgumentException("graphSnapshot 版本号非法", e); }
            if (v != FORMAT_VERSION)
                throw new IllegalArgumentException("不支持的 graphSnapshot 格式版本: " + v
                        + "（当前支持 " + FORMAT_VERSION + "）");
        }
        try {
            Map<String, TLWorkflowNode> nodes = new LinkedHashMap<>();
            if (root.has("nodes") && root.get("nodes").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("nodes")) {
                    TLWorkflowNode node = decodeNode(el.getAsJsonObject());
                    nodes.put(node.getId(), node);
                }
            }

            List<TLWorkflowEdge> edges = new ArrayList<>();
            if (root.has("edges") && root.get("edges").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("edges")) {
                    JsonObject o = el.getAsJsonObject();
                    edges.add(new TLWorkflowEdge(str(o, "from"), str(o, "to"), str(o, "condition")));
                }
            }
            return new Graph(nodes, edges);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            // M-W5：codec 契约声明抛 IllegalArgumentException——把 NumberFormat/Unsupported 等统一归一
            throw new IllegalArgumentException("graphSnapshot 解码失败: " + e.getMessage(), e);
        }
    }

    private static TLWorkflowNode decodeNode(JsonObject o) {
        TLWorkflowNode node = new TLWorkflowNode();
        node.setId(str(o, "id"));
        if (node.getId() == null) throw new IllegalArgumentException("graphSnapshot 节点缺少 id");
        String type = str(o, "type");
        if (type != null) {
            try {
                node.setType(TLWorkflowNodeType.valueOf(type));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("未知节点类型 '" + type + "'（节点 " + node.getId() + "）");
            }
        }
        node.setModule(str(o, "module"));
        node.setSameClassAs(str(o, "sameClassAs"));
        node.setClassfile(str(o, "classfile"));
        if (o.has("action")) node.setAction(str(o, "action"));

        if (o.has("params") && o.get("params").isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : o.getAsJsonObject("params").entrySet()) {
                JsonElement v = e.getValue();
                if (v != null && !v.isJsonNull()) node.getParams().put(e.getKey(), v.getAsString());
            }
        }

        if (o.has("fieldReducers") && o.get("fieldReducers").isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : o.getAsJsonObject("fieldReducers").entrySet()) {
                String name = e.getValue().isJsonNull() ? null : e.getValue().getAsString();
                TLStateReducer reducer = TLReducers.byName(name);
                if (reducer == null) reducer = loadCustomReducer(name);
                if (reducer == null) {
                    throw new IllegalArgumentException(
                            "未知 reducer '" + name + "'（节点 " + node.getId() + " 字段 " + e.getKey() + "）");
                }
                node.getFieldReducers().put(e.getKey(), reducer);
            }
        }

        if (o.has("timeout") && !o.get("timeout").isJsonNull()) {
            node.setTimeout(o.get("timeout").getAsLong());
        }
        if (o.has("onFailure") && !o.get("onFailure").isJsonNull()) {
            node.setOnFailure(o.get("onFailure").getAsString());
        }
        if (o.has("maxRetries") && !o.get("maxRetries").isJsonNull()) {
            node.setMaxRetries(o.get("maxRetries").getAsInt());
        }
        if (o.has("onTimeout") && !o.get("onTimeout").isJsonNull()) {
            node.setOnTimeout(o.get("onTimeout").getAsString());
        }
        if (o.has("fallbackNodeId") && !o.get("fallbackNodeId").isJsonNull()) {
            node.setFallbackNodeId(o.get("fallbackNodeId").getAsString());
        }
        return node;
    }

    /**
     * 按类全限定名还原自定义 Reducer（与 TLAgentWorkflow.loadCustomReducer 同口径：
     * 须实现 TLStateReducer、public 且有无参构造、无状态）。加载失败返回 null（decode 报错）。
     */
    private static TLStateReducer loadCustomReducer(String className) {
        if (className == null || className.indexOf('.') <= 0) return null;
        try {
            // H-46：initialize=false——先确认类型再实例化（旧实现对任意类名直接 Class.forName(true)
            // 触发静态初始化）；静态初始化/构造中的任何异常一律按加载失败处理（decode 报错）
            Class<?> cls = Class.forName(className, false, TLWorkflowGraphCodec.class.getClassLoader());
            if (!TLStateReducer.class.isAssignableFrom(cls)) return null;
            return (TLStateReducer) cls.getDeclaredConstructor().newInstance();
        } catch (Throwable e) {
            return null;
        }
    }

    private static String str(JsonObject o, String key) {
        JsonElement v = o.get(key);
        return v == null || v.isJsonNull() ? null : v.getAsString();
    }

    // ==================== hash ====================

    /** 规范化编码后取 SHA-256（hex）。 */
    public static String hash(Map<String, TLWorkflowNode> nodes, List<TLWorkflowEdge> edges) {
        return hashJson(encode(nodes, edges));
    }

    /** 对已编码的图 JSON 取 SHA-256（hex）。 */
    public static String hashJson(String canonicalJson) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(canonicalJson.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
