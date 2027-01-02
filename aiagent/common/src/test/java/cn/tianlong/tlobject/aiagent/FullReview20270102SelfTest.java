package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.aiagent.workflow.TLMsgCodec;
import cn.tianlong.tlobject.aiagent.workflow.TLReducers;
import cn.tianlong.tlobject.aiagent.workflow.TLWorkflowExprParser;
import cn.tianlong.tlobject.aiagent.workflow.TLWorkflowGraphCodec;
import cn.tianlong.tlobject.aiagent.workflow.TLWorkflowNode;
import cn.tianlong.tlobject.aiagent.workflow.TLWorkflowNodeType;
import cn.tianlong.tlobject.aiagent.workflow.TLWorkflowSnapshot;
import cn.tianlong.tlobject.base.TLMsg;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * CODE_REVIEW_2027-01-02_FULL 核实修复守护（2027-01-02）：
 * H-2 AND_BOOL 单位元 / M-W4 MAP_MERGE 非 Map / M-W3 表达式长度与深度上限 /
 * M-W2 快照与图 JSON 版本号 / M-W5 解码异常归一。runnable main，无 JUnit。
 */
public class FullReview20270102SelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        // H-2：AND_BOOL 首次合并（existing=null）取 incoming，不再恒 false
        check("H-2 AND_BOOL(null,true)=true", Boolean.TRUE.equals(TLReducers.AND_BOOL.reduce(null, true)));
        check("H-2 AND_BOOL(true,true)=true", Boolean.TRUE.equals(TLReducers.AND_BOOL.reduce(true, true)));
        check("H-2 AND_BOOL(true,false)=false", Boolean.FALSE.equals(TLReducers.AND_BOOL.reduce(true, false)));
        check("H-2 AND_BOOL(false,true)=false", Boolean.FALSE.equals(TLReducers.AND_BOOL.reduce(false, true)));

        // M-W4：MAP_MERGE 非 Map 输入不丢数据
        check("M-W4 MAP_MERGE(null,scalar)=scalar", "x".equals(TLReducers.MAP_MERGE.reduce(null, "x")));
        check("M-W4 MAP_MERGE(scalar,scalar)=incoming", "y".equals(TLReducers.MAP_MERGE.reduce("x", "y")));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("a", 1);
        Object kept = TLReducers.MAP_MERGE.reduce(m, "scalar");
        check("M-W4 MAP_MERGE(Map,scalar) 保留 Map", kept instanceof Map && ((Map<?, ?>) kept).containsKey("a"));

        // M-W3：表达式长度/嵌套深度上限
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 80; i++) deep.append('(');
        deep.append('A');
        for (int i = 0; i < 80; i++) deep.append(')');
        boolean deepRejected = false;
        try { TLWorkflowExprParser.compile(deep.toString()); } catch (TLWorkflowExprParser.ExprParseException e) { deepRejected = true; }
        check("M-W3 深层括号被拒（ExprParseException）", deepRejected);
        StringBuilder longExpr = new StringBuilder("A");
        while (longExpr.length() < 5000) longExpr.append("->A");
        boolean longRejected = false;
        try { TLWorkflowExprParser.compile(longExpr.toString()); } catch (TLWorkflowExprParser.ExprParseException e) { longRejected = true; }
        check("M-W3 超长表达式被拒", longRejected);

        // M-W2：快照/图 JSON 版本号
        TLWorkflowSnapshot s = new TLWorkflowSnapshot();
        s.seq = 1;
        s.reason = "TEST";
        String sj = s.toJson(new ArrayList<>());
        check("M-W2 快照 JSON 带 v=1", sj.contains("\"v\":1"));
        check("M-W2 快照往返", TLWorkflowSnapshot.fromJson(sj).seq == 1);
        boolean badVer = false;
        try { TLWorkflowSnapshot.fromJson("{\"v\":99,\"seq\":1}"); } catch (IllegalArgumentException e) { badVer = true; }
        check("M-W2 未知快照版本被拒", badVer);
        Map<String, TLWorkflowNode> nodes = new LinkedHashMap<>();
        nodes.put("a", new TLWorkflowNode("a", TLWorkflowNodeType.AGENT));
        String gj = TLWorkflowGraphCodec.encode(nodes, new ArrayList<>());
        check("M-W2 图 JSON 带 v=1", gj.contains("\"v\":1"));
        check("M-W2 图往返", TLWorkflowGraphCodec.decode(gj).nodes.containsKey("a"));
        boolean badG = false;
        try { TLWorkflowGraphCodec.decode("{\"v\":99,\"nodes\":[],\"edges\":[]}"); } catch (IllegalArgumentException e) { badG = true; }
        check("M-W2 未知图版本被拒", badG);
        // M-W5：畸形类型解码归一到 IllegalArgumentException（不裸抛 NumberFormatException）
        boolean normalized = false;
        try {
            TLWorkflowGraphCodec.decode("{\"v\":1,\"nodes\":[{\"id\":\"a\",\"timeout\":\"not-a-number\"}],\"edges\":[]}");
        } catch (IllegalArgumentException e) { normalized = true; } catch (RuntimeException e) { normalized = false; }
        check("M-W5 图解码运行时异常归一为 IllegalArgumentException", normalized);

        // TLMsgCodec 往返仍正常
        TLMsg msg = new TLMsg().setAction("x").setParam("n", 60).setParam("s", "v");
        TLMsg back = TLMsgCodec.decode(TLMsgCodec.encode(msg, null));
        check("TLMsgCodec 类型保真往返", "x".equals(back.getAction())
                && Integer.valueOf(60).equals(back.getParam("n")));

        System.out.println("[FullReview20270102SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
