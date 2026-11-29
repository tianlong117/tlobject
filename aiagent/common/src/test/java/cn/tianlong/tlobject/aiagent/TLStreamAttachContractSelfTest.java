package cn.tianlong.tlobject.aiagent;

import java.util.ArrayList;
import java.util.List;

/** StreamAttach 契约自测（runnable main，无 JUnit）：continue 的 openRoundCount 规则。 */
public class TLStreamAttachContractSelfTest {

    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        List<Object> block = new ArrayList<>();
        block.add("u");
        block.add("a");
        check("1 checkpoint 轮取状态轮消息数",
                TLAgentService.computeOpenRoundCount("checkpoint", block) == 2);
        check("2 pending_approval 轮同样取数",
                TLAgentService.computeOpenRoundCount("pending_approval", block) == 2);
        check("3 completed 轮不跳过",
                TLAgentService.computeOpenRoundCount("completed", block) == 0);
        check("4 未知状态不跳过",
                TLAgentService.computeOpenRoundCount("", block) == 0);
        check("5 非法载荷按 0",
                TLAgentService.computeOpenRoundCount("checkpoint", null) == 0);
        System.out.println("[TLStreamAttachContractSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
