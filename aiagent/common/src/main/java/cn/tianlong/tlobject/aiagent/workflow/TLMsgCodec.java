package cn.tianlong.tlobject.aiagent.workflow;

import cn.tianlong.tlobject.base.TLMsg;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TLMsg 的类型保真 JSON 编解码（checkpoint 用）。
 *
 * <p>为什么不用 gson 直接序列化 TLMsg：① gson 的 ObjectTypeAdapter 把一切数字往返成
 * Double（见 {@code AttachmentPipeline:157} 的实证注释），resume 后 Integer 会变 Double，
 * reducer 的 instanceof 判断失效、prompt 里 60 变 60.0；② TLMsg 带 nextMsg 链与
 * source/destination 等路由字段，路由字段是运行时引用，不该进持久化 payload。
 *
 * <p>编码范围：只持久化 {@code action / args / systemArgs} 三字段。值用带类型标签的
 * JSON 表示：{@code {"t":"i","v":60}}。支持 null/String/Boolean/Integer/Long/Double/
 * Float/Short/Byte/byte[]/Collection/Map(String 键)。其余类型、非字符串 Map 键、
 * 嵌套深度超过 {@link #MAX_DEPTH}、总节点数超过 {@link #MAX_NODES} 时：
 * <b>跳过该顶层字段并写入 degraded</b>（宁可少字段，不可静默错）。
 *
 * @author tianlong
 * @since 2026/12/5
 */
public final class TLMsgCodec {

    /** 嵌套深度上限（防护恶意/异常的深层结构） */
    public static final int MAX_DEPTH = 64;
    /** 单条消息的 JSON 节点数上限 */
    public static final int MAX_NODES = 200_000;

    private TLMsgCodec() {}

    // ==================== encode ====================

    /**
     * 编码 TLMsg。
     *
     * @param msg      待编码消息（null 返回空对象）
     * @param degraded 可选；非 null 时把被跳过的字段写入（"字段 'args.x': 原因"）
     * @return 只含 action/args/systemArgs 的 JSON 对象
     */
    public static JsonObject encode(TLMsg msg, List<String> degraded) {
        JsonObject out = new JsonObject();
        if (msg == null) return out;
        if (msg.getAction() != null) out.addProperty("action", msg.getAction());
        int[] nodes = new int[]{0};
        out.add("args", encodeMap(msg.getArgs(), "args", degraded, nodes));
        out.add("systemArgs", encodeMap(msg.getSystemArgs(), "systemArgs", degraded, nodes));
        return out;
    }

    private static JsonObject encodeMap(Map<?, ?> map, String path, List<String> degraded, int[] nodes) {
        JsonObject obj = new JsonObject();
        if (map == null || map.isEmpty()) return obj;
        for (Map.Entry<?, ?> e : map.entrySet()) {
            String key = String.valueOf(e.getKey());
            String fieldPath = path + "." + key;
            try {
                obj.add(key, encodeValue(e.getValue(), 1, nodes));
            } catch (UnsupportedValue u) {
                if (degraded != null) degraded.add("字段 '" + fieldPath + "': " + u.getMessage());
            }
        }
        return obj;
    }

    private static JsonElement encodeValue(Object v, int depth, int[] nodes) {
        if (++nodes[0] > MAX_NODES) throw new UnsupportedValue("节点数超过上限 " + MAX_NODES);
        if (depth > MAX_DEPTH) throw new UnsupportedValue("嵌套深度超过上限 " + MAX_DEPTH);
        if (v == null) return JsonNull.INSTANCE;
        if (v instanceof String || v instanceof CharSequence) return typed("s", v.toString());
        if (v instanceof Boolean) {
            JsonObject o = new JsonObject();
            o.addProperty("t", "b");
            o.addProperty("v", (Boolean) v);
            return o;
        }
        if (v instanceof Integer || v instanceof Short || v instanceof Byte) {
            JsonObject o = new JsonObject();
            o.addProperty("t", "i");
            o.addProperty("v", ((Number) v).intValue());
            return o;
        }
        if (v instanceof Long) {
            JsonObject o = new JsonObject();
            o.addProperty("t", "l");
            o.addProperty("v", (Long) v);
            return o;
        }
        if (v instanceof Double) {
            JsonObject o = new JsonObject();
            o.addProperty("t", "d");
            o.addProperty("v", (Double) v);
            return o;
        }
        if (v instanceof Float) {
            JsonObject o = new JsonObject();
            o.addProperty("t", "f");
            o.addProperty("v", (Float) v);
            return o;
        }
        if (v instanceof byte[]) {
            JsonObject o = new JsonObject();
            o.addProperty("t", "bytes");
            o.addProperty("v", Base64.getEncoder().encodeToString((byte[]) v));
            return o;
        }
        if (v instanceof Collection) {
            JsonArray arr = new JsonArray();
            for (Object item : (Collection<?>) v) {
                arr.add(encodeValue(item, depth + 1, nodes));
            }
            JsonObject o = new JsonObject();
            o.addProperty("t", "list");
            o.add("v", arr);
            return o;
        }
        if (v instanceof Map) {
            JsonObject inner = new JsonObject();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                if (!(e.getKey() instanceof String)) {
                    throw new UnsupportedValue("Map 键不是 String: " + e.getKey());
                }
                inner.add((String) e.getKey(), encodeValue(e.getValue(), depth + 1, nodes));
            }
            JsonObject o = new JsonObject();
            o.addProperty("t", "map");
            o.add("v", inner);
            return o;
        }
        throw new UnsupportedValue("不支持的类型 " + v.getClass().getName());
    }

    private static JsonObject typed(String type, String value) {
        JsonObject o = new JsonObject();
        o.addProperty("t", type);
        o.addProperty("v", value);
        return o;
    }

    // ==================== decode ====================

    /** 解码；对结构损伤宽容（缺失/未知标签的元素按 null 处理，不抛异常）。 */
    public static TLMsg decode(JsonObject json) {
        TLMsg msg = new TLMsg();
        if (json == null) return msg;
        if (json.has("action") && !json.get("action").isJsonNull()) {
            msg.setAction(json.get("action").getAsString());
        }
        int[] nodes = new int[]{0};
        Map<String, Object> args = decodeMap(json.get("args"), 1, nodes);
        if (!args.isEmpty()) msg.addArgs(args);
        Map<String, Object> sys = decodeMap(json.get("systemArgs"), 1, nodes);
        if (!sys.isEmpty()) msg.addSystemArgs(sys);
        return msg;
    }

    private static Map<String, Object> decodeMap(JsonElement el, int depth, int[] nodes) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (el == null || el.isJsonNull() || !el.isJsonObject()) return out;
        if (depth > MAX_DEPTH) return out;
        for (Map.Entry<String, JsonElement> e : el.getAsJsonObject().entrySet()) {
            if (++nodes[0] > MAX_NODES) break;   // M-W5：decode 侧与 encode 同限（防恶意深/大 payload）
            out.put(e.getKey(), decodeValue(e.getValue(), depth + 1, nodes));
        }
        return out;
    }

    private static Object decodeValue(JsonElement el, int depth, int[] nodes) {
        if (el == null || el.isJsonNull()) return null;
        if (!el.isJsonObject()) return null;
        if (depth > MAX_DEPTH || ++nodes[0] > MAX_NODES) return null;
        JsonObject o = el.getAsJsonObject();
        JsonElement t = o.get("t");
        if (t == null || t.isJsonNull()) return null;
        String type = t.getAsString();
        switch (type) {
            case "s": return str(o);
            case "b": return o.has("v") && o.get("v").getAsBoolean();
            case "i": return o.has("v") ? o.get("v").getAsInt() : null;
            case "l": return o.has("v") ? o.get("v").getAsLong() : null;
            case "d": return o.has("v") ? o.get("v").getAsDouble() : null;
            case "f": return o.has("v") ? o.get("v").getAsFloat() : null;
            case "bytes": return o.has("v")
                    ? Base64.getDecoder().decode(o.get("v").getAsString()) : null;
            case "list": {
                List<Object> list = new ArrayList<>();
                JsonElement v = o.get("v");
                if (v != null && v.isJsonArray()) {
                    for (JsonElement item : v.getAsJsonArray()) {
                        if (++nodes[0] > MAX_NODES) break;
                        list.add(decodeValue(item, depth + 1, nodes));
                    }
                }
                return list;
            }
            case "map": return decodeMap(o.get("v"), depth + 1, nodes);
            default: return null;
        }
    }

    private static String str(JsonObject o) {
        JsonElement v = o.get("v");
        return v == null || v.isJsonNull() ? null : v.getAsString();
    }

    /** 内部：不可序列化字段，捕获后顶层跳过并 degraded。 */
    private static final class UnsupportedValue extends RuntimeException {
        UnsupportedValue(String message) { super(message); }
    }
}
