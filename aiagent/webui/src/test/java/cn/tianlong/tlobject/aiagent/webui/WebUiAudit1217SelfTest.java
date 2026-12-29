package cn.tianlong.tlobject.aiagent.webui;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * kimi 对 agent 的分析1217 核实修复自测（webui，runnable main，无 JUnit）。
 * 覆盖：chat 入口自定义 sessionId 属主校验；流式 hub 注册原子替换（无并发覆盖双赢）。
 */
public class WebUiAudit1217SelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    static class TestWeb extends TLWebChatModule {
        String ownerFound = null;
        boolean queryError = false;

        TestWeb() { super("webuiAudit1217"); }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }

        @Override
        public TLMsg putMsg(String moduleName, TLMsg msg) {
            if ("agentService".equals(moduleName) && "sessionOwner".equals(msg.getAction())) {
                if (queryError) {
                    return createMsg().setParam(RESULT, true).setParam("found", false)
                            .setParam("supported", true).setParam("owner", "")
                            .setParam("error", true);
                }
                boolean found = ownerFound != null;
                return createMsg().setParam(RESULT, true).setParam("found", found)
                        .setParam("supported", true).setParam("owner", found ? ownerFound : "")
                        .setParam("error", false);
            }
            return createMsg().setParam(IGNOREMODULEISNULL, false);
        }
    }

    public static void main(String[] args) throws Exception {
        String deny = checkOwnership();
        check("1 chat 入口属主校验（他人/本人/新会话/查询失败/内存属主）", "ok".equals(deny));
        testHubRegistrationRace();
        testPurgeGhostSessionLogin();
        System.out.println("[WebUiAudit1217SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    @SuppressWarnings("unchecked")
    static String checkOwnership() throws Exception {
        TestWeb web = new TestWeb();
        Method deny = TLWebChatModule.class.getDeclaredMethod(
                "denyForeignSession", String.class, String.class);
        deny.setAccessible(true);

        web.ownerFound = "bob";
        String a = (String) deny.invoke(web, "s-bob", "alice");
        String b = (String) deny.invoke(web, "s-bob", "bob");

        web.ownerFound = null;
        String c = (String) deny.invoke(web, "s-new", "alice");

        web.queryError = true;
        String d = (String) deny.invoke(web, "s-x", "alice");
        web.queryError = false;

        Field sf = TLWebChatModule.class.getDeclaredField("sessionOwner");
        sf.setAccessible(true);
        Map<String, String> owners = (Map<String, String>) sf.get(web);
        owners.put("s-mem", "bob");
        String e = (String) deny.invoke(web, "s-mem", "alice");

        boolean ok = a != null && a.contains("无权访问")
                && b == null && c == null
                && d != null && d.contains("归属校验失败")
                && e != null && e.contains("无权访问");
        return ok ? "ok" : "a=" + a + " b=" + b + " c=" + c + " d=" + d + " e=" + e;
    }

    /** 2026-12-29：彻底删除用户时 sessionLogin 幽灵占用（流已结束、sessionOwner 已摘）必须清掉 */
    @SuppressWarnings("unchecked")
    static void testPurgeGhostSessionLogin() throws Exception {
        TestWeb web = new TestWeb();
        Field lf = TLWebChatModule.class.getDeclaredField("sessionLogin");
        lf.setAccessible(true);
        Field of = TLWebChatModule.class.getDeclaredField("sessionLoginOwner");
        of.setAccessible(true);
        Map<String, String> login = (Map<String, String>) lf.get(web);
        Map<String, String> owner = (Map<String, String>) of.get(web);
        login.put("s-ghost", "loginA");
        owner.put("s-ghost", "alice");
        login.put("s-other", "loginB");
        owner.put("s-other", "bob");
        Method purge = TLWebChatModule.class.getDeclaredMethod("doPurgeUserLocal", TLMsg.class);
        purge.setAccessible(true);
        TLMsg resp = (TLMsg) purge.invoke(web, new TLMsg()
                .setSystemParam("_internalPurge", true)
                .setParam("phase", "begin").setParam("userId", "alice"));
        check("2 删除用户清幽灵 sessionLogin 占用（他人保留）",
                resp != null && resp.parseBoolean("result", false)
                        && !login.containsKey("s-ghost") && !owner.containsKey("s-ghost")
                        && login.containsKey("s-other") && owner.containsKey("s-other"));
    }

    static TLWebStreamHub newHub(String user, String sid) {
        return new TLWebStreamHub(user, sid, "", false, "hello",
                new ArrayList<>(), 1024L, 2, h -> { });
    }

    @SuppressWarnings("unchecked")
    static void testHubRegistrationRace() throws Exception {
        TestWeb web = new TestWeb();
        Field hf = TLWebChatModule.class.getDeclaredField("streamHubs");
        hf.setAccessible(true);
        Map<String, TLWebStreamHub> hubs = (Map<String, TLWebStreamHub>) hf.get(web);
        Method reg = TLWebChatModule.class.getDeclaredMethod(
                "registerStreamHub", String.class, TLWebStreamHub.class);
        reg.setAccessible(true);

        int threads = 6, rounds = 30;
        boolean allOk = true;
        for (int r = 0; r < rounds && allOk; r++) {
            hubs.clear();
            TLWebStreamHub closed = newHub("u", "s");
            closed.closeAll("old");
            final String key = "u:s";
            hubs.put(key, closed);
            final CountDownLatch start = new CountDownLatch(1);
            final CountDownLatch done = new CountDownLatch(threads);
            final AtomicInteger winners = new AtomicInteger();
            final TLWebStreamHub[] winnerHub = new TLWebStreamHub[1];
            for (int t = 0; t < threads; t++) {
                final TLWebStreamHub mine = newHub("u", "s");
                new Thread(() -> {
                    try {
                        start.await();
                        TLWebStreamHub existing = (TLWebStreamHub) reg.invoke(web, key, mine);
                        if (existing == null) {
                            winners.incrementAndGet();
                            winnerHub[0] = mine;
                        } else if (existing.isClosed()) {
                            winners.addAndGet(100);   // 返回了已关闭 hub 视为异常
                        }
                    } catch (Exception ignored) {
                        winners.addAndGet(100);
                    } finally {
                        done.countDown();
                    }
                }).start();
            }
            start.countDown();
            done.await(5, java.util.concurrent.TimeUnit.SECONDS);
            if (winners.get() != 1 || hubs.get(key) != winnerHub[0]) allOk = false;
        }
        check("2 并发注册流式 hub：已关闭旧 hub 原子替换，恰一个请求胜出",
                allOk && hubs.get("u:s") != null);

        // 活跃 hub 存在 → 返回既有，不覆盖
        TLWebStreamHub active = hubs.get("u:s");
        TLWebStreamHub other = newHub("u", "s");
        TLWebStreamHub existing = (TLWebStreamHub) reg.invoke(web, "u:s", other);
        check("3 活跃 hub 存在时返回既有且不覆盖", existing == active && hubs.get("u:s") == active);
    }

    static void check(String name, boolean ok) {
        if (ok) {
            pass++;
            System.out.println("[PASS] " + name);
        } else {
            fail++;
            System.out.println("[FAIL] " + name);
        }
    }
}
