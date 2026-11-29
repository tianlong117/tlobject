package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.lang.reflect.Method;
import java.util.List;

/** TLAiAgent 轮内插话队列自测（runnable main，无 JUnit）。 */
public class TLAiAgentSteerChatSelfTest implements TLAiAgentParamString {

    static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        // 不启动工厂：日志全部丢弃（与 TLAiAgentVarSelfTest 同款）
        TLAiAgent agent = new TLAiAgent("steerSelftest") {
            @Override public void putLog(String content, LogLevel logLevel) { }
            @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        };

        TLMsg idle = agent.steerChat(agent, steerMsg("s1", "改第8项"));
        check("空闲拒绝 not_running", idle.parseBoolean(RESULT, true)
                && !idle.parseBoolean("accepted", true)
                && "not_running".equals(idle.getStringParam("errorCode", "")));

        // 模拟轮次开始（runCount=1）
        Method begin = TLAiAgent.class.getDeclaredMethod("sessionRoundBegin", String.class);
        begin.setAccessible(true);
        begin.invoke(agent, "s1");

        TLMsg ok = agent.steerChat(agent, steerMsg("s1", "改第8项"));
        check("运行中接受", ok.parseBoolean(RESULT, false)
                && ok.parseBoolean("accepted", false)
                && !ok.getStringParam("steerId", "").isEmpty());

        List<SteerMessage> drained = agent.drainSteering("s1");
        check("drain 取到插话", drained.size() == 1 && "改第8项".equals(drained.get(0).text));
        check("drain 后清空", agent.drainSteering("s1").isEmpty());

        for (int i = 0; i < 21; i++)
            agent.steerChat(agent, steerMsg("s1", "t" + i));
        List<SteerMessage> capped = agent.drainSteering("s1");
        check("队列上限 20", capped.size() == 20);
        check("超限丢最旧", "t1".equals(capped.get(0).text)
                && "t20".equals(capped.get(19).text));

        TLMsg empty = agent.steerChat(agent, steerMsg("s1", "   "));
        check("空文本拒绝", "empty_message".equals(empty.getStringParam("errorCode", "")));

        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 8001; i++) big.append('x');
        TLMsg tooLong = agent.steerChat(agent, steerMsg("s1", big.toString()));
        check("超长拒绝", "too_long".equals(tooLong.getStringParam("errorCode", "")));

        Method end = TLAiAgent.class.getDeclaredMethod("sessionRoundEnd", String.class);
        end.setAccessible(true);
        end.invoke(agent, "s1");
        TLMsg afterEnd = agent.steerChat(agent, steerMsg("s1", "轮末"));
        check("轮末后拒绝", "not_running".equals(afterEnd.getStringParam("errorCode", "")));

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    static TLMsg steerMsg(String sid, String text) {
        return new TLMsg().setParam(AI_P_SESSIONID, sid).setParam("steerText", text);
    }

    static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("  ✓ " + name); }
        else { failed++; System.out.println("  ✗ " + name); }
    }
}
