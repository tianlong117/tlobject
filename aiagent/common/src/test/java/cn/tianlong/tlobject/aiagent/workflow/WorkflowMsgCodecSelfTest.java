package cn.tianlong.tlobject.aiagent.workflow;

import cn.tianlong.tlobject.base.TLMsg;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TLMsgCodec 类型保真自测（runnable main，无 JUnit——与仓库自测惯例一致）。
 *
 * <p>守护目标：checkpoint 的节点产出必须经类型保真编解码往返后**类型与值均不变**，
 * 否则 gson 的 ObjectTypeAdapter 会把 Integer 全变 Double（见 AttachmentPipeline:157 注释），
 * 导致 resume 后 reducer 的 instanceof 判断失效、prompt 里 60 变 60.0。
 *
 * <p>契约：
 * <ul>
 *   <li>只持久化 action / args / systemArgs 三字段；source/destination/previous/
 *       nowObject/msgId/nextMsg/waitFlag/description 等路由字段绝不进入 payload
 *       （nextMsg 是链引用，gson 会递归/遇环栈溢出）；</li>
 *   <li>未知类型字段跳过 + 记入 degraded，绝不静默丢弃；</li>
 *   <li>深度超限的字段同样跳过 + degraded。</li>
 * </ul>
 */
public class WorkflowMsgCodecSelfTest {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        roundTripPreservesScalarTypes();
        roundTripPreservesNestedContainers();
        roundTripPreservesByteArray();
        routingFieldsExcluded();
        unsupportedValueDegrades();
        nullAndEmptyRoundTrip();
        depthLimitDegrades();

        System.out.println("\n结果: 通过=" + passed + ", 失败=" + failed);
        if (failed > 0) System.exit(1);
    }

    // ======================== 1. 标量类型保真 ========================

    private static void roundTripPreservesScalarTypes() {
        TLMsg msg = new TLMsg().setAction("chat");
        msg.setParam("int", 60);
        msg.setParam("long", 6_000_000_000L);
        msg.setParam("double", 3.14d);
        msg.setParam("float", 1.5f);
        msg.setParam("bool", true);
        msg.setParam("str", "你好 world");
        msg.setParam("empty", "");
        msg.setParam("nullv", null);
        msg.setSystemParam("sessionId", "sid-1");
        msg.setSystemParam("round", 7);

        TLMsg back = TLMsgCodec.decode(TLMsgCodec.encode(msg, null));

        check("action 保留", "chat".equals(back.getAction()));
        check("Integer 类型与值不变", Integer.valueOf(60).equals(back.getParam("int"))
                && back.getParam("int") instanceof Integer);
        check("Long 类型与值不变", Long.valueOf(6_000_000_000L).equals(back.getParam("long"))
                && back.getParam("long") instanceof Long);
        check("Double 类型与值不变", Double.valueOf(3.14d).equals(back.getParam("double")));
        check("Float 类型与值不变", Float.valueOf(1.5f).equals(back.getParam("float"))
                && back.getParam("float") instanceof Float);
        check("Boolean 类型与值不变", Boolean.TRUE.equals(back.getParam("bool")));
        check("String 类型与值不变", "你好 world".equals(back.getParam("str")));
        check("空串保留", "".equals(back.getParam("empty")));
        check("null 值保留为键存在且值为 null",
                back.getArgs().containsKey("nullv") && back.getParam("nullv") == null);
        check("systemArgs String 保留", "sid-1".equals(back.getSystemParam("sessionId", "")));
        check("systemArgs Integer 保留", back.getSystemParam("round", null) instanceof Integer
                && Integer.valueOf(7).equals(back.getSystemParam("round", null)));
    }

    // ======================== 2. 嵌套容器保真 ========================

    @SuppressWarnings("unchecked")
    private static void roundTripPreservesNestedContainers() {
        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("x", 2.5d);
        inner.put("y", Arrays.asList(true, 2L));
        List<Object> list = new ArrayList<>();
        list.add(1);
        list.add("a");
        list.add(inner);

        Map<String, Object> outer = new LinkedHashMap<>();
        outer.put("list", Arrays.asList(inner, "tail"));
        outer.put("count", 3);

        TLMsg msg = new TLMsg().setAction("chat");
        msg.setParam("list", list);
        msg.setParam("map", outer);

        TLMsg back = TLMsgCodec.decode(TLMsgCodec.encode(msg, null));

        Object lb = back.getParam("list");
        check("List 类型保留", lb instanceof List);
        List<Object> l = (List<Object>) lb;
        check("List 元素 1 为 Integer", l.size() == 3
                && Integer.valueOf(1).equals(l.get(0)) && l.get(0) instanceof Integer);
        check("List 元素 2 为 String", "a".equals(l.get(1)));
        Object m0 = l.get(2);
        check("嵌套 Map 类型保留", m0 instanceof Map);
        Map<String, Object> mm = (Map<String, Object>) m0;
        check("嵌套 Map Double 保留", Double.valueOf(2.5d).equals(mm.get("x")));
        Object y = mm.get("y");
        check("嵌套 List<Boolean,Long> 保留", y instanceof List
                && Boolean.TRUE.equals(((List<Object>) y).get(0))
                && Long.valueOf(2L).equals(((List<Object>) y).get(1))
                && ((List<Object>) y).get(1) instanceof Long);

        Object ob = back.getParam("map");
        check("Map 类型保留", ob instanceof Map);
        Map<String, Object> o = (Map<String, Object>) ob;
        check("Map 内嵌 list 保留", o.get("list") instanceof List
                && "tail".equals(((List<Object>) o.get("list")).get(1)));
        check("Map 内 Integer 保留", Integer.valueOf(3).equals(o.get("count"))
                && o.get("count") instanceof Integer);
    }

    // ======================== 3. byte[] 保真 ========================

    private static void roundTripPreservesByteArray() {
        byte[] data = new byte[]{0, 1, 2, (byte) 0xFF};
        TLMsg msg = new TLMsg().setAction("chat");
        msg.setParam("bytes", data);

        TLMsg back = TLMsgCodec.decode(TLMsgCodec.encode(msg, null));
        Object b = back.getParam("bytes");
        check("byte[] 类型保留", b instanceof byte[]);
        check("byte[] 内容保留", b instanceof byte[] && Arrays.equals(data, (byte[]) b));
    }

    // ======================== 4. 路由字段不进 payload ========================

    private static void routingFieldsExcluded() {
        TLMsg msg = new TLMsg().setAction("chat")
                .setSource("src-module")
                .setDestination("dst-module")
                .setPrevious("prev")
                .setNowObject("now")
                .setMsgId("m-1")
                .setNextMsg(new TLMsg().setParam("chain", "should-not-leak"));
        msg.setParam("k", "v");

        JsonObject json = TLMsgCodec.encode(msg, null);
        check("payload 只含 action/args/systemArgs（实际 " + json.keySet() + "）",
                json.keySet().equals(new java.util.HashSet<>(Arrays.asList("action", "args", "systemArgs"))));
        check("payload 不含 nextMsg 链", !json.toString().contains("should-not-leak"));

        TLMsg back = TLMsgCodec.decode(json);
        check("业务字段往返", "v".equals(back.getParam("k")));
        check("action 往返", "chat".equals(back.getAction()));
    }

    // ======================== 5. 不支持类型降级 ========================

    private static void unsupportedValueDegrades() {
        List<String> degraded = new ArrayList<>();
        TLMsg msg = new TLMsg().setAction("chat");
        msg.setParam("good", "ok");
        msg.setParam("bad", new Object());
        Map<String, Object> mixed = new LinkedHashMap<>();
        mixed.put("ok", 1);
        mixed.put("bad", new Object());
        msg.setParam("nestedBad", mixed);

        JsonObject json = TLMsgCodec.encode(msg, degraded);

        check("degraded 记录了两条", degraded.size() == 2);
        check("degraded 指名字段 bad",
                degraded.stream().anyMatch(s -> s.contains("bad")));
        TLMsg back = TLMsgCodec.decode(json);
        check("好字段不受影响", "ok".equals(back.getParam("good")));
        check("坏字段被跳过（键不存在）", !back.getArgs().containsKey("bad"));
        check("含坏元素的嵌套字段整体跳过", !back.getArgs().containsKey("nestedBad"));
        check("原 msg 未被修改", msg.getArgs().containsKey("bad"));
    }

    // ======================== 6. null/空消息 ========================

    private static void nullAndEmptyRoundTrip() {
        TLMsg empty = new TLMsg();
        TLMsg back = TLMsgCodec.decode(TLMsgCodec.encode(empty, null));
        check("空消息往返不崩且无业务字段", back.getArgs() == null
                || !back.getArgs().containsKey("anything"));
        check("空消息 action 为 null", back.getAction() == null);

        TLMsg onlyAction = new TLMsg().setAction("chat");
        check("仅 action 往返", "chat".equals(
                TLMsgCodec.decode(TLMsgCodec.encode(onlyAction, null)).getAction()));
    }

    // ======================== 7. 深度上限 ========================

    private static void depthLimitDegrades() {
        Object deep = "leaf";
        for (int i = 0; i < 100; i++) {
            List<Object> l = new ArrayList<>();
            l.add(deep);
            deep = l;
        }
        List<String> degraded = new ArrayList<>();
        TLMsg msg = new TLMsg().setAction("chat");
        msg.setParam("shallow", 1);
        msg.setParam("deep", deep);

        TLMsg back = TLMsgCodec.decode(TLMsgCodec.encode(msg, degraded));
        check("超深字段被跳过", !back.getArgs().containsKey("deep"));
        check("超深字段记 degraded", degraded.stream().anyMatch(s -> s.contains("deep")));
        check("浅字段不受影响", Integer.valueOf(1).equals(back.getParam("shallow")));
    }

    // ======================== 辅助 ========================

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("  ✓ " + name);
        } else {
            failed++;
            System.out.println("  ✗ " + name);
        }
    }
}
