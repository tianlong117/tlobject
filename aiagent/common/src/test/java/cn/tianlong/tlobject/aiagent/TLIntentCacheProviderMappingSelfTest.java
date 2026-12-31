package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLMsg;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 意图缓存数字槽位映射自测（runnable main，无 JUnit——仓库惯例）。
 *
 * <p>背景（2026-11-02）：学习时按"模板参数出现顺序"记录槽位，回填时也按该顺序取新消息数字。
 * 若 LLM 生成的参数顺序与消息数字顺序不同（例如参数 {a:3,b:2} 对应用户消息里的 2、3），
 * 命中缓存后会把 a/b 的数字交换。修复：学习时记录每个槽位对应的消息数字下标，回填按该下标取值；
 * 同一数字重复出现且无法确定下标时整条不缓存，避免部分替换。
 */
public class TLIntentCacheProviderMappingSelfTest implements TLAiAgentParamString {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        TLIntentCacheProvider p = new TLIntentCacheProvider("intentMappingSelfTest");

        // LLM 把消息里的 2、3 反序映射到 a、b：回填必须保持"a 来自第 2 个数字"的关系
        Map<String, Object> swapArgs = new LinkedHashMap<>();
        swapArgs.put("a", 3);
        swapArgs.put("b", 2);
        Object entry = makeTemplate(p, "swap", swapArgs, List.of("2", "3"));
        check("槽位记录原数字下标", List.of(1, 0).equals(field(entry, "slotNumIndexes")));

        List<TLToolCall> filled = fill(entry, List.of("4", "5"));
        Map<String, Object> fa = filled.get(0).getArguments();
        check("a 回填第 2 个新数字", ((Number) fa.get("a")).longValue() == 5);
        check("b 回填第 1 个新数字", ((Number) fa.get("b")).longValue() == 4);

        // 正常顺序不受影响
        Map<String, Object> ordered = new LinkedHashMap<>();
        ordered.put("a", 2);
        ordered.put("b", 3);
        Object entry2 = makeTemplate(p, "ordered", ordered, List.of("2", "3"));
        Map<String, Object> fo = fill(entry2, List.of("4", "5")).get(0).getArguments();
        check("顺序一致时保持原映射",
                ((Number) fo.get("a")).longValue() == 4 && ((Number) fo.get("b")).longValue() == 5);

        // 同一数字重复出现、下标耗尽：无法映射 → 整条不缓存，宁可不命中也不能填错
        Map<String, Object> dup = new LinkedHashMap<>();
        dup.put("count", 2);
        dup.put("note", "写2首");
        Object entry3 = makeTemplate(p, "dup", dup, List.of("2"));
        check("重复数字无法映射时不缓存", !((Boolean) field(entry3, "cacheable")));

        // 无参工具调用：arguments 为 null（部分 OpenAI 兼容网关省略 arguments 字段、Claude input 缺失）
        // 不得 NPE，按空参数模板处理
        Object entry4 = makeTemplate(p, "noargs", null, List.of());
        List<?> tpl = (List<?>) field(entry4, "template");
        check("空参数模板不 NPE 且可缓存",
                Boolean.TRUE.equals(field(entry4, "cacheable"))
                        && ((TLToolCall) tpl.get(0)).getArguments().isEmpty());
        check("空参数模板回填正常", fill(entry4, List.of()).size() == 1);

        // ---- 2026-12-31 审计1231-4 IC1：负数保留符号（"-90" ≠ "90"） ----
        Method extract = TLIntentCacheProvider.class.getDeclaredMethod("extractNumbers", String.class);
        extract.setAccessible(true);
        List<?> negNums = (List<?>) extract.invoke(null, "温度从-90调到90，3-5 号");
        check("IC1 负数提取保留符号、区间/连字符不误当负数",
                negNums.equals(List.of("-90", "90", "3", "5")));
        Map<String, Object> negArgs = new LinkedHashMap<>();
        negArgs.put("temp", -90);
        negArgs.put("target", "90");
        Object negEntry = makeTemplate(p, "neg", negArgs, List.of("-90", "90"));
        List<TLToolCall> negFilled = fill(negEntry, List.of("-45", "45"));
        Map<String, Object> nf = negFilled.get(0).getArguments();
        check("IC1 负数参数成槽位并按新消息回填（不保留旧字面量 -90）",
                ((Number) nf.get("temp")).longValue() == -45 && "45".equals(nf.get("target")));
        Map<String, Object> negStrArgs = new LinkedHashMap<>();
        negStrArgs.put("delta", "-90");
        Object negStrEntry = makeTemplate(p, "negStr", negStrArgs, List.of("-90"));
        Map<String, Object> nsf = fill(negStrEntry, List.of("-45")).get(0).getArguments();
        check("IC1 字符串负数参数回填为 -45", "-45".equals(nsf.get("delta")));

        // ---- IC3：参数含字面 {num} → 整条不缓存（避免槽位错位） ----
        Map<String, Object> literalSlot = new LinkedHashMap<>();
        literalSlot.put("text", "前缀{num}后缀");
        literalSlot.put("count", 2);
        Object lsEntry = makeTemplate(p, "lit", literalSlot, List.of("2"));
        check("IC3 参数含字面 {num} 时整条不缓存", !((Boolean) field(lsEntry, "cacheable")));

        testInFlightKeyScopedToSessionAndRound();

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    /** 2026-12-31 审计1231-4 IC2：inFlight 只按归一化消息键登记 → 跨会话同键的 phaseTwo 误合成 */
    static void testInFlightKeyScopedToSessionAndRound() throws Exception {
        TLIntentCacheProvider tp = new TLIntentCacheProvider("intentInFlightSelfTest");
        Method fk = TLIntentCacheProvider.class.getDeclaredMethod("flightKey", TLMsg.class, String.class);
        fk.setAccessible(true);
        TLMsg mA = new TLMsg().setParam(AI_P_SESSIONID, "sA").setParam(AI_P_ROUNDID, "rA");
        TLMsg mB = new TLMsg().setParam(AI_P_SESSIONID, "sB").setParam(AI_P_ROUNDID, "rB");
        String kA = (String) fk.invoke(null, mA, "写{num}首");
        String kB = (String) fk.invoke(null, mB, "写{num}首");
        check("IC2 在途键含会话/轮次（不同会话同键不同）",
                !kA.equals(kB) && kA.endsWith("写{num}首"));

        CannedProvider delegate = new CannedProvider("delegate");
        Field df = TLIntentCacheProvider.class.getDeclaredField("delegateProvider");
        df.setAccessible(true);
        df.set(tp, delegate);
        Map<String, Object> tplArgs = new LinkedHashMap<>();
        tplArgs.put("count", 2);
        Object entry = makeTemplate(tp, "tpl", tplArgs, List.of("2"));
        Method put = TLIntentCacheProvider.class.getDeclaredMethod("cachePut", String.class, entry.getClass());
        put.setAccessible(true);
        put.invoke(tp, "写{num}首", entry);
        List<TLFunctionDefinition> defs = new ArrayList<>();
        defs.add(new TLFunctionDefinition("fn_tpl", "d", null));

        TLMsg msgA = new TLMsg().setAction(LLM_COMPLETION)
                .setParam(AI_P_SESSIONID, "sA").setParam(AI_P_ROUNDID, "rA")
                .setParam(AI_P_FUNCTIONDEFS, defs)
                .setParam(AI_P_MESSAGEHISTORY, List.of(new TLConversationHistory(
                        TLConversationHistory.Role.user, "写4首")));
        TLMsg hit = tp.completion(null, msgA);
        check("IC2 会话 A 命中缓存（不调 LLM、登记在途）",
                hit != null && hit.parseBoolean("hasToolCalls", false) && delegate.calls == 0);

        // 会话 B / 轮次 B 同消息的 phaseTwo：不得消费 A 的在途登记 → 走正常 LLM
        delegate.reply = new TLMsg().setParam(RESULT, true).setParam("hasToolCalls", false)
                .setParam(AI_P_RESPONSE, "LLM-FINAL-B");
        TLMsg msgB = new TLMsg().setAction(LLM_COMPLETION)
                .setParam(AI_P_SESSIONID, "sB").setParam(AI_P_ROUNDID, "rB")
                .setParam(AI_P_FUNCTIONDEFS, defs)
                .setParam(AI_P_MESSAGEHISTORY, List.of(
                        new TLConversationHistory(TLConversationHistory.Role.user, "写4首"),
                        new TLConversationHistory("call_b", "fn_tpl", "TOOL-RESULT-B")));
        TLMsg bRet = tp.completion(null, msgB);
        check("IC2 他会话 phaseTwo 不误合成工具原文（走 LLM 终答）",
                bRet != null && "LLM-FINAL-B".equals(bRet.getStringParam(AI_P_RESPONSE, ""))
                        && delegate.calls == 1);

        // 同会话同轮次 phaseTwo 仍正常合成（不调 LLM）
        int callsBefore = delegate.calls;
        TLMsg msgA2 = new TLMsg().setAction(LLM_COMPLETION)
                .setParam(AI_P_SESSIONID, "sA").setParam(AI_P_ROUNDID, "rA")
                .setParam(AI_P_FUNCTIONDEFS, defs)
                .setParam(AI_P_MESSAGEHISTORY, List.of(
                        new TLConversationHistory(TLConversationHistory.Role.user, "写4首"),
                        new TLConversationHistory("call_a", "fn_tpl", "TOOL-RESULT-A")));
        TLMsg a2Ret = tp.completion(null, msgA2);
        check("IC2 同会话同轮 phaseTwo 正常合成（不调 LLM）",
                a2Ret != null && a2Ret.getStringParam(AI_P_RESPONSE, "").contains("TOOL-RESULT-A")
                        && delegate.calls == callsBefore);
    }

    /** 只返回预置结果的假 Provider（IC2 在途键隔离测试用） */
    static class CannedProvider extends TLLlmProvider {
        TLMsg reply;
        int calls = 0;
        CannedProvider(String name) { super(name); }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            calls++;
            return reply != null ? reply : createMsg().setParam(RESULT, true);
        }
        @Override protected TLMsg completion(Object fromWho, TLMsg msg) { return getMsg(fromWho, msg); }
        @Override protected TLMsg completionStream(Object fromWho, TLMsg msg) { return null; }
        @Override protected TLMsg listModels(Object fromWho, TLMsg msg) { return createMsg(); }
        @Override protected okhttp3.Callback createStreamCallback(String resultFor, String resultAction,
                                                                   String sessionId, TLMsg msg) { return null; }
        @Override public String buildRequestBody(TLMsg msg, List<TLConversationHistory> messages,
                                                 List<TLFunctionDefinition> tools, boolean stream) { return ""; }
        @Override public TLMsg parseResponse(String responseBody, TLMsg originalMsg) { return createMsg(); }
        @Override protected String getCompletionsPath() { return ""; }
    }

    private static Object makeTemplate(TLIntentCacheProvider p, String id,
                                       Map<String, Object> args, List<String> nums) throws Exception {
        List<TLToolCall> calls = new ArrayList<>();
        calls.add(new TLToolCall(id, "fn_" + id, args));
        Method m = TLIntentCacheProvider.class.getDeclaredMethod("makeTemplate", List.class, List.class);
        m.setAccessible(true);
        return m.invoke(p, calls, nums);
    }

    @SuppressWarnings("unchecked")
    private static List<TLToolCall> fill(Object entry, List<String> newNums) throws Exception {
        Method m = TLIntentCacheProvider.class.getDeclaredMethod("fillArgsSlots",
                List.class, List.class, List.class, List.class);
        m.setAccessible(true);
        return (List<TLToolCall>) m.invoke(null, field(entry, "template"), newNums,
                field(entry, "numericSlots"), field(entry, "slotNumIndexes"));
    }

    private static Object field(Object o, String name) throws Exception {
        Field f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(o);
    }

    private static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("[PASS] " + name); }
        else { failed++; System.out.println("[FAIL] " + name); }
    }
}
