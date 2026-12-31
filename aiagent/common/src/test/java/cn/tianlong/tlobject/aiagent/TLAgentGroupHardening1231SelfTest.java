package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.concurrent.atomic.AtomicReference;

/**
 * 2026-12-31 审计1231-4：TLAgentGroup 并行成员 null 结果分类（G1）与同会话并发守卫（G2）自测。
 *
 * <p>G1：线程任务已结束但结果为 null 的成员旧实现不处理，一路等到 waitTime 截止被误判 TIMEOUT；
 * 现按"无响应"失败立即收口。G2：同会话并发调用本组旧实现直接并发跑（成员派生会话碰撞 /
 * activeRuns 互相覆盖）；现进程内按 baseSession 占位，并发请求明确拒绝、结束后释放。</p>
 */
public class TLAgentGroupHardening1231SelfTest implements TLAiAgentParamString {
    static int passed = 0, failed = 0;

    /** 假成员：线程任务跑完但返回 null（模拟"无响应"） */
    static final class NullResultThreadMember extends TLBaseModule {
        NullResultThreadMember() { super("nullMember"); }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            ThreadTask t = new ThreadTask(this, new IObject() {
                @Override public String getName() { return "nullTarget"; }
                @Override public TLMsg putMsg(IObject toWho, TLMsg m) { return null; }
                @Override public TLMsg getMsg(Object from, TLMsg m) { return null; }
            }, msg, this);
            t.start();
            try { t.join(2000); } catch (InterruptedException ignored) { }
            return createMsg().setParam(THREADPOOL_TASK, t);
        }
    }

    static final class TestGroup extends TLAgentGroup {
        final NullResultThreadMember nullMember = new NullResultThreadMember();
        volatile long blockMs = 0;

        TestGroup() { super("hardening1231-g"); }
        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
        @Override protected Object getModule(String moduleName) { return null; }
        @Override protected Object getModuleInFactory(String moduleName) { return null; }
        @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
            return createMsg().setParam(RESULT, true);
        }
        @Override public TLMsg putMsg(TLMsg msg) {
            String dest = msg.getDestination();
            if ("nullMember".equals(dest)) return nullMember.getMsg(this, msg);
            if (blockMs > 0 && "a".equals(dest)) {
                try { Thread.sleep(blockMs); } catch (InterruptedException ignored) { }
            }
            return createMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, "ok-" + dest);
        }
        TLMsg runChat(String sid, String task) {
            return chat(this, createMsg().setAction(AGENT_CHAT)
                    .setParam(AI_P_USERMESSAGE, task)
                    .setSystemParam(AI_P_SESSIONID, sid)
                    .setSystemParam("rootSessionId", sid)
                    .setSystemParam(AI_P_USERID, "u1")
                    .setSystemParam(AI_P_ROUNDID, "r1"));
        }
    }

    public static void main(String[] args) throws Exception {
        parallelNullResultIsFailureNotTimeout();
        sameSessionConcurrentChatRejected();
        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    /** 2026-12-31 审计1231-4 G1：并行成员线程结果为 null → 立即按"无响应"失败，不能等超时误标 timeout */
    static void parallelNullResultIsFailureNotTimeout() {
        TestGroup g = new TestGroup();
        g.progressToBus = false;
        g.memberNames = new String[]{"nullMember"};
        g.mode = "parallel";
        g.waitTime = 3000;
        long t0 = System.currentTimeMillis();
        TLMsg r = g.runChat("sidG1", "task");
        long elapsed = System.currentTimeMillis() - t0;
        String resp = r == null ? "" : r.getStringParam(AI_P_RESPONSE, "");
        check("G1 并行成员 null 结果立即按失败收口（" + elapsed + "ms，非等待 " + g.waitTime + "ms 超时）",
                elapsed < 1500 && resp.contains("无响应") && !resp.contains("timeout"));
    }

    /** 2026-12-31 审计1231-4 G2：同会话并发调用被拒；结束后占位释放可再次调用 */
    static void sameSessionConcurrentChatRejected() throws Exception {
        final TestGroup g = new TestGroup();
        g.progressToBus = false;
        g.memberNames = new String[]{"a"};
        g.mode = "parallel";
        g.waitTime = 5000;
        g.blockMs = 600;
        final AtomicReference<TLMsg> first = new AtomicReference<>();
        Thread t1 = new Thread(() -> first.set(g.runChat("sidG2", "task1")));
        t1.start();
        Thread.sleep(150);
        TLMsg second = g.runChat("sidG2", "task2");
        t1.join(5000);
        check("G2 同会话并发 chat 被明确拒绝",
                second != null && !second.parseBoolean(RESULT, true)
                        && second.getStringParam(AI_P_RESPONSE, "").contains("会话正在运行中"));
        check("G2 首个运行正常完成（互不影响）",
                !t1.isAlive() && first.get() != null && first.get().parseBoolean(RESULT, false));
        g.blockMs = 0;
        TLMsg third = g.runChat("sidG2", "task3");
        check("G2 运行结束后占位释放（后续调用正常）",
                third != null && third.parseBoolean(RESULT, false));
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) passed++; else failed++;
    }
}
