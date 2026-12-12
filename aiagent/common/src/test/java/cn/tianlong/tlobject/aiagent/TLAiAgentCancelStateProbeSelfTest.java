package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLMsg;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * getSessionRunState 的取消标志"值"自测（runnable main，无 JUnit）。
 *
 * <p>背景：doChat 每轮把 cancelFlags 的值复位为 false 但保留 map 条目；
 * 组父级 stop 探针若只看 hasCancelFlag（containsKey），会把正常新一轮误判成
 * "仍在停止"，导致组一启动就被取消（2026-12-12 真机：stop 后「继续」连续
 * 三次 priceTeam 都是 group_error/已中断）。必须看 cancelled 的值。</p>
 */
public class TLAiAgentCancelStateProbeSelfTest implements TLAiAgentParamString {

    private static int passed = 0, failed = 0;

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        TLAiAgent agent = new TLAiAgent("cancel-state-probe");
        Field f = TLAiAgent.class.getDeclaredField("cancelFlags");
        f.setAccessible(true);
        Map<String, AtomicBoolean> flags = (Map<String, AtomicBoolean>) f.get(agent);
        String sid = "sid";

        flags.put(sid, new AtomicBoolean(false));
        TLMsg off = agent.getSessionRunState(agent,
                new TLMsg().setParam(AI_P_SESSIONID, sid));
        check("key 存在但值为 false → hasCancelFlag=true",
                off.parseBoolean("hasCancelFlag", false));
        check("key 存在但值为 false → cancelled=false",
                !off.parseBoolean("cancelled", true));

        flags.get(sid).set(true);
        TLMsg on = agent.getSessionRunState(agent,
                new TLMsg().setParam(AI_P_SESSIONID, sid));
        check("值为 true → cancelled=true", on.parseBoolean("cancelled", false));

        flags.remove(sid);
        TLMsg absent = agent.getSessionRunState(agent,
                new TLMsg().setParam(AI_P_SESSIONID, sid));
        check("无 key → cancelled=false", !absent.parseBoolean("cancelled", true));

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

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
