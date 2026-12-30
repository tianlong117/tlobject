package cn.tianlong.tlobject.aiagent.webui;

import cn.tianlong.tlobject.servletutils.clientinterface.TLWebChannel;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** TLWebStreamHub 自测（runnable main，无 JUnit）。守护：单轮流式分发的缓冲/重放/快照/清理。 */
public class TLWebStreamHubSelfTest {

    static int pass = 0, fail = 0;

    static class FakeChannel implements TLWebChannel {
        final List<String> frames = new CopyOnWriteArrayList<>();
        volatile boolean open = true;
        @Override public void write(String data) {
            if (!open) throw new IllegalStateException("closed");
            frames.add(data);
        }
        @Override public boolean isOpen() { return open; }
        @Override public void close() { open = false; }
        @Override public void awaitClosed() { }
    }

    static TLWebStreamHub hub(boolean resume, long maxBytes, int maxClients,
                              AtomicInteger closedCounter) {
        return new TLWebStreamHub("u1", "s1", "login1", resume, "本轮提问", null,
                maxBytes, maxClients, h -> closedCounter.incrementAndGet());
    }

    static Map<String, Object> chunk(String text) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("chunk", text);
        return m;
    }

    static Map<String, Object> done() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("done", true);
        return m;
    }

    public static void main(String[] args) {
        // 1) 晚接入 replay：首帧 attach + userMessage，随后按序重放缓冲帧
        AtomicInteger closed = new AtomicInteger();
        TLWebStreamHub h1 = hub(false, 1024 * 1024, 5, closed);
        FakeChannel primary = new FakeChannel();
        h1.setPrimary(primary);
        h1.publish(chunk("你"));
        h1.publish(chunk("好"));
        FakeChannel a1 = new FakeChannel();
        check("1a replay 接入成功", h1.attach(a1) == null);
        check("1b 首帧 attach+mode+userMessage", a1.frames.size() == 3
                && a1.frames.get(0).contains("\"attach\":true")
                && a1.frames.get(0).contains("\"mode\":\"replay\"")
                && a1.frames.get(0).contains("本轮提问"));
        check("1c 缓冲按序重放", a1.frames.get(1).contains("你") && a1.frames.get(2).contains("好"));
        h1.awaitIdle(3000);   // 通道写线程异步发送（2026-12-29 起）
        check("1d primary 同步收到", primary.frames.size() == 2);

        // 2) primary 死亡：hub 存活，attach 仍能收到后续帧
        primary.close();
        h1.publish(chunk("续"));
        h1.awaitIdle(3000);
        check("2a primary 死后 attach 仍收帧", a1.frames.get(3).contains("续"));

        // 3) 缓冲溢出 → truncated → live 模式：首帧不再带 userMessage，快照以 replace 下发
        AtomicInteger closed2 = new AtomicInteger();
        TLWebStreamHub h2 = hub(false, 8, 5, closed2);
        h2.publish(chunk("一二三四"));
        h2.publish(chunk("五六七八"));
        FakeChannel a2 = new FakeChannel();
        check("3a 截断后 live 接入", h2.attach(a2) == null);
        check("3b live 首帧", a2.frames.get(0).contains("\"mode\":\"live\"")
                && !a2.frames.get(0).contains("\"userMessage\""));
        check("3c live 快照 replace", a2.frames.get(1).contains("\"replace\":\"一二三四五六七八\""));

        // 4) resume 轮恒 live
        AtomicInteger closed3 = new AtomicInteger();
        TLWebStreamHub h3 = hub(true, 1024 * 1024, 5, closed3);
        h3.publish(chunk("恢复中"));
        FakeChannel a3 = new FakeChannel();
        h3.attach(a3);
        check("4 resume 轮 live 模式", a3.frames.get(0).contains("\"mode\":\"live\"")
                && a3.frames.get(1).contains("\"replace\":\"恢复中\""));

        // 5) narrationStreamed 封印当前气泡：快照从新气泡重新累计
        AtomicInteger closed4 = new AtomicInteger();
        TLWebStreamHub h4 = hub(false, 0, 5, closed4);   // maxBytes=0 → 不缓冲，恒 live
        h4.publish(chunk("旁白正文"));
        Map<String, Object> nar = new LinkedHashMap<>();
        nar.put("narration", "旁白正文");
        nar.put("narrationStreamed", true);
        h4.publish(nar);
        h4.publish(chunk("终答"));
        FakeChannel a4 = new FakeChannel();
        h4.attach(a4);
        check("5 封印后快照只含新气泡", a4.frames.size() == 2
                && a4.frames.get(1).contains("\"replace\":\"终答\""));

        // 6) attach 上限
        AtomicInteger closed5 = new AtomicInteger();
        TLWebStreamHub h5 = hub(false, 1024 * 1024, 1, closed5);
        check("6a 首个 attach 成功", h5.attach(new FakeChannel()) == null);
        check("6b 超上限拒绝", "attach_limit".equals(h5.attach(new FakeChannel())));
        check("6c canAttach 预检同步拒绝", !h5.canAttach());

        // 7) done：广播收尾帧 → 关闭 primary/attaches → onClosed 恰好一次
        AtomicInteger closed6 = new AtomicInteger();
        TLWebStreamHub h6 = hub(false, 1024 * 1024, 5, closed6);
        FakeChannel p6 = new FakeChannel();
        FakeChannel a6 = new FakeChannel();
        h6.setPrimary(p6);
        h6.attach(a6);
        h6.publish(done());
        h6.awaitIdle(3000);   // 终态帧写入并关闭通道由写线程完成
        check("7a done 广播到 primary", p6.frames.get(p6.frames.size() - 1).contains("\"done\":true"));
        check("7b done 广播到 attach", a6.frames.get(a6.frames.size() - 1).contains("\"done\":true"));
        // 2026-12-30 审计 H2：终态帧只能投递一次（旧实现普通 deliver + finishChannelLocked 双写）
        check("7ab 终态 done 帧每通道恰好一次",
                countFrames(p6.frames, "\"done\":true") == 1
                        && countFrames(a6.frames, "\"done\":true") == 1,
                "primary=" + countFrames(p6.frames, "\"done\":true")
                        + " attach=" + countFrames(a6.frames, "\"done\":true"));
        check("7c 通道全部关闭", !p6.isOpen() && !a6.isOpen());
        check("7d onClosed 一次", closed6.get() == 1);
        h6.publish(chunk("迟到帧"));
        check("7e 关闭后 publish 无副作用", closed6.get() == 1 && !a6.isOpen());

        // 8) stop：closeAll 写 stopped 帧并关闭
        AtomicInteger closed7 = new AtomicInteger();
        TLWebStreamHub h7 = hub(false, 1024 * 1024, 5, closed7);
        FakeChannel a7 = new FakeChannel();
        h7.attach(a7);
        h7.closeAll("stopped");
        h7.awaitIdle(3000);
        check("8a stop 帧", a7.frames.get(a7.frames.size() - 1).contains("\"stopped\":true"));
        check("8b stop 关闭", !a7.isOpen() && closed7.get() == 1);

        // 9) continue 富化契约（webui 静态方法）：running + attachMode，已关闭 hub 不富化
        Map<String, Object> d1 = new LinkedHashMap<>();
        TLWebChatModule.enrichContinueData(d1, h1);
        check("9a replay 富化", Boolean.TRUE.equals(d1.get("running"))
                && "replay".equals(d1.get("attachMode")));
        Map<String, Object> d2 = new LinkedHashMap<>();
        TLWebChatModule.enrichContinueData(d2, h3);
        check("9b resume 轮 live 富化", "live".equals(d2.get("attachMode")));
        Map<String, Object> d3 = new LinkedHashMap<>();
        h5.closeAll("test");
        TLWebChatModule.enrichContinueData(d3, h5);
        check("9c 已关闭 hub 不富化", d3.isEmpty());

        // 10) onRegisterSseChannel 契约：stream 回调挂 primary（doChatStream 不再二次挂载）、第二次拒绝、
        //     attach 回调直接放行不占 primary
        try {
            TLWebChatModule mod = new TLWebChatModule("hubSelftest");
            java.lang.reflect.Field f = TLWebChatModule.class.getDeclaredField("streamHubs");
            f.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<String, TLWebStreamHub> hubs = (Map<String, TLWebStreamHub>) f.get(mod);
            AtomicInteger closed10 = new AtomicInteger();
            TLWebStreamHub h8 = hub(false, 1024 * 1024, 5, closed10);
            hubs.put("u1:s1", h8);
            java.lang.reflect.Method reg = TLWebChatModule.class
                    .getDeclaredMethod("onRegisterSseChannel", cn.tianlong.tlobject.base.TLMsg.class);
            reg.setAccessible(true);
            FakeChannel p1 = new FakeChannel();
            cn.tianlong.tlobject.base.TLMsg r1 = (cn.tianlong.tlobject.base.TLMsg) reg.invoke(mod,
                    new cn.tianlong.tlobject.base.TLMsg().setParam("sseKey", "u1:s1")
                            .setParam("sseType", "stream").setParam("channel", p1));
            check("10a stream 回调挂 primary", r1 != null && r1.parseBoolean("result", false));
            FakeChannel p2 = new FakeChannel();
            cn.tianlong.tlobject.base.TLMsg r2 = (cn.tianlong.tlobject.base.TLMsg) reg.invoke(mod,
                    new cn.tianlong.tlobject.base.TLMsg().setParam("sseKey", "u1:s1")
                            .setParam("sseType", "stream").setParam("channel", p2));
            check("10b 第二个 primary 被拒", r2 != null && !r2.parseBoolean("result", false));
            cn.tianlong.tlobject.base.TLMsg r3 = (cn.tianlong.tlobject.base.TLMsg) reg.invoke(mod,
                    new cn.tianlong.tlobject.base.TLMsg().setParam("sseKey", "u1:s1#attach1")
                            .setParam("sseType", "attach").setParam("channel", new FakeChannel()));
            check("10c attach 回调不占 primary", r3 != null && r3.parseBoolean("result", false));
            h8.publish(chunk("x"));
            h8.awaitIdle(3000);
            check("10d primary 收到帧", p1.frames.size() == 1);
        } catch (Exception e) {
            check("10 反射自测异常", false);
            e.printStackTrace();
        }

        // 11) pushStreamStarted：按 userId 的事件通道收到 streamStarted（含 sessionId/attachMode）
        try {
            TLWebChatModule mod2 = new TLWebChatModule("hubSelftest2");
            java.lang.reflect.Field ef = TLWebChatModule.class.getDeclaredField("eventChannels");
            ef.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<String, java.util.concurrent.CopyOnWriteArrayList<TLWebChannel>> evts =
                    (Map<String, java.util.concurrent.CopyOnWriteArrayList<TLWebChannel>>) ef.get(mod2);
            FakeChannel ec = new FakeChannel();
            java.util.concurrent.CopyOnWriteArrayList<TLWebChannel> list =
                    new java.util.concurrent.CopyOnWriteArrayList<>();
            list.add(ec);
            evts.put("u1", list);
            java.lang.reflect.Method push = TLWebChatModule.class
                    .getDeclaredMethod("pushStreamStarted", String.class, String.class,
                            String.class, TLWebStreamHub.class);
            push.setAccessible(true);
            AtomicInteger closed11 = new AtomicInteger();
            TLWebStreamHub h11 = hub(false, 1024 * 1024, 5, closed11);
            push.invoke(mod2, "u1", "s1", "login1", h11);
            check("11 streamStarted 事件广播", ec.frames.size() == 1
                    && ec.frames.get(0).contains("\"type\":\"streamStarted\"")
                    && ec.frames.get(0).contains("\"sessionId\":\"s1\"")
                    && ec.frames.get(0).contains("\"attachMode\":\"replay\""));
        } catch (Exception e) {
            check("11 广播反射自测异常", false);
            e.printStackTrace();
        }

        try {
            slowAttachDoesNotBlockPublish();
        } catch (Exception e) {
            check("慢 attach 用例异常: " + e, false);
        }
        try {
            backlogOverflowUsesSnapshot();
        } catch (Exception e) {
            check("backlog 溢出用例异常: " + e, false);
        }
        try {
            doneDuringReplayDeliversAllFrames();
        } catch (Exception e) {
            check("回放中 done 用例异常: " + e, false);
        }
        try {
            closeAllDuringReplayDeliversStoppedFrame();
        } catch (Exception e) {
            check("回放中 closeAll 用例异常: " + e, false);
        }
        try {
            slowPrimaryDoesNotBlockCloseAll();
        } catch (Exception e) {
            check("慢 primary 用例异常: " + e, false);
        }
        try {
            sinkOverflowKeepsControlFrames();
        } catch (Exception e) {
            check("sink 溢出用例异常: " + e, false);
        }
        try {
            replayBacklogOverflowKeepsDoneFrame();
        } catch (Exception e) {
            check("回放 backlog 溢出终态用例异常: " + e, false);
        }

        System.out.println("[TLWebStreamHubSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    /** 2026-12-29 审计 P1：primary 写阻塞（慢客户端）时 publish/closeAll 不得被卡住 */
    static void slowPrimaryDoesNotBlockCloseAll() throws Exception {
        AtomicInteger closed = new AtomicInteger();
        TLWebStreamHub h = hub(false, 1024 * 1024, 5, closed);
        BlockingChannel slow = new BlockingChannel();
        h.setPrimary(slow);
        h.publish(chunk("first"));
        check("慢 primary：首帧写已阻塞", slow.firstWriteStarted.await(2, TimeUnit.SECONDS));
        long t0 = System.currentTimeMillis();
        h.publish(chunk("second"));
        h.closeAll("stopped");
        long elapsed = System.currentTimeMillis() - t0;
        check("慢 primary：publish/closeAll 不被阻塞（" + elapsed + "ms）", elapsed < 500);
        slow.allowFirstWrite.countDown();
        check("慢 primary：队列排空并关闭通道", h.awaitIdle(5000) && !slow.open);
        check("慢 primary：终态 stopped 帧不丢", hasFrame(slow, "\"stopped\":true"));
    }

    /** 2026-12-29 审计 P1：回放 backlog 正文溢出时终态 done 帧（控制帧）不得丢 */
    static void replayBacklogOverflowKeepsDoneFrame() throws Exception {
        AtomicInteger closed = new AtomicInteger();
        TLWebStreamHub h = hub(false, 4 * 1024 * 1024, 5, closed);
        h.publish(chunk("pre"));
        BlockingChannel slow = new BlockingChannel();
        final java.util.concurrent.atomic.AtomicReference<String> attachRet =
                new java.util.concurrent.atomic.AtomicReference<>("unset");
        Thread t = new Thread(() -> attachRet.set(h.attach(slow)), "overflow-done-attach");
        t.start();
        check("回放溢出+done：慢 attach 已开始", slow.firstWriteStarted.await(2, TimeUnit.SECONDS));
        for (int i = 0; i < 5010; i++) h.publish(chunk("x" + i));
        h.publish(done());
        slow.allowFirstWrite.countDown();
        t.join(6000);
        check("回放溢出+done：回放线程正常结束并关闭通道",
                !t.isAlive() && attachRet.get() == null && !slow.open);
        check("回放溢出+done：正文因溢出降级为 replace 快照", hasFrame(slow, "\"replace\""));
        check("回放溢出+done：终态 done 帧仍送达", hasFrame(slow, "\"done\":true"));
        check("回放溢出+done：终态 done 帧恰好一次",
                countFrames(slow.frames, "\"done\":true") == 1,
                "count=" + countFrames(slow.frames, "\"done\":true"));
    }

    /** 2026-12-29 审计 P1：发送队列正文本地溢出用 replace 快照替代，控制帧/终态帧不得丢 */
    static void sinkOverflowKeepsControlFrames() throws Exception {
        AtomicInteger closed = new AtomicInteger();
        TLWebStreamHub h = hub(false, 1024 * 1024, 5, closed);
        BlockingChannel slow = new BlockingChannel();
        h.setPrimary(slow);
        h.publish(chunk("0"));
        check("sink 溢出：首帧写已阻塞", slow.firstWriteStarted.await(2, TimeUnit.SECONDS));
        for (int i = 1; i <= 2100; i++) h.publish(chunk("x" + i));
        h.publish(done());
        slow.allowFirstWrite.countDown();
        check("sink 溢出：排空并关闭通道", h.awaitIdle(8000) && !slow.open);
        check("sink 溢出：正文合并为 replace 快照", hasFrame(slow, "\"replace\""));
        check("sink 溢出：终态 done 帧不丢", hasFrame(slow, "\"done\":true"));
    }

    /** P2：attach 回放 1MB 时不能持 hub 锁把 agent 的 publish 一起阻塞。 */
    static void slowAttachDoesNotBlockPublish() throws Exception {
        AtomicInteger closed = new AtomicInteger();
        TLWebStreamHub h = hub(false, 1024 * 1024, 5, closed);
        h.publish(chunk("pre"));
        BlockingChannel slow = new BlockingChannel();
        Thread t = new Thread(() -> h.attach(slow), "slow-attach");
        t.start();
        check("慢 attach 已开始写首帧", slow.firstWriteStarted.await(2, TimeUnit.SECONDS));

        long t0 = System.currentTimeMillis();
        h.publish(chunk("live"));
        long elapsed = System.currentTimeMillis() - t0;
        check("慢 attach 期间 publish 不被阻塞（耗时 " + elapsed + "ms）", elapsed < 500);

        slow.allowFirstWrite.countDown();
        t.join(3000);
        check("attach 线程已结束", !t.isAlive());
        int preIdx = -1, liveIdx = -1;
        for (int i = 0; i < slow.frames.size(); i++) {
            String f = slow.frames.get(i);
            if (preIdx < 0 && f.contains("pre")) preIdx = i;
            if (f.contains("live")) liveIdx = i;
        }
        check("回放完补发实时帧", liveIdx >= 0);
        check("回放帧在实时帧之前", preIdx >= 0 && liveIdx > preIdx);
    }

    /** N6：attach 回放期间实时帧超 5000 时，降级为整段 replace 快照，不能静默丢帧。 */
    static void backlogOverflowUsesSnapshot() throws Exception {
        AtomicInteger closed = new AtomicInteger();
        TLWebStreamHub h = hub(false, 4 * 1024 * 1024, 5, closed);
        h.publish(chunk("pre"));
        BlockingChannel slow = new BlockingChannel();
        Thread t = new Thread(() -> h.attach(slow), "overflow-attach");
        t.start();
        check("溢出用例：慢 attach 已开始", slow.firstWriteStarted.await(2, TimeUnit.SECONDS));

        for (int i = 0; i < 5005; i++) h.publish(chunk("x" + i));
        slow.allowFirstWrite.countDown();
        t.join(5000);

        boolean hasReplace = false;
        for (String f : slow.frames) {
            if (f.contains("\"replace\"") && f.contains("pre") && f.contains("x5004")) {
                hasReplace = true;
                break;
            }
        }
        check("backlog 溢出后改用整段 replace 快照（不静默丢帧）", hasReplace);
    }

    /**
     * 2026-12-28 审计：回放进行中流结束（publish(done)）。
     * 旧实现直接把 attaches 全部 clear/close，回放线程丢帧或被截断；现终态帧入 backlog，
     * 回放线程按序写完（attach→缓冲→实时→done）后自行关闭通道。
     */
    static void doneDuringReplayDeliversAllFrames() throws Exception {
        AtomicInteger closed = new AtomicInteger();
        TLWebStreamHub h = hub(false, 1024 * 1024, 5, closed);
        h.publish(chunk("a"));
        h.publish(chunk("b"));
        BlockingChannel slow = new BlockingChannel();
        final java.util.concurrent.atomic.AtomicReference<String> attachRet =
                new java.util.concurrent.atomic.AtomicReference<>("unset");
        Thread t = new Thread(() -> attachRet.set(h.attach(slow)), "done-during-replay");
        t.start();
        check("回放中 done：慢 attach 已开始", slow.firstWriteStarted.await(2, TimeUnit.SECONDS));
        h.publish(chunk("c"));
        h.publish(done());
        slow.allowFirstWrite.countDown();
        t.join(5000);
        check("回放中 done：回放线程结束", !t.isAlive());
        check("回放中 done：attach 正常返回（不报错）", attachRet.get() == null);
        check("回放中 done：回放通道收到终态帧且被关闭",
                !slow.open && hasFrame(slow, "\"done\":true"));
        check("回放中 done：终态帧恰好一次（不因普通投递+finish 双写）",
                countFrames(slow.frames, "\"done\":true") == 1,
                "count=" + countFrames(slow.frames, "\"done\":true"));
        int ia = indexOfFrame(slow, "\"chunk\":\"a\"");
        int ib = indexOfFrame(slow, "\"chunk\":\"b\"");
        int ic = indexOfFrame(slow, "\"chunk\":\"c\"");
        int id = indexOfFrame(slow, "\"done\":true");
        check("回放中 done：帧按序且终态帧在最后（a<b<c<done）",
                ia >= 0 && ib > ia && ic > ib && id > ic);
    }

    /** 2026-12-28 审计：回放进行中 closeAll（停止/清理）——stopped 帧同样排队不丢。 */
    static void closeAllDuringReplayDeliversStoppedFrame() throws Exception {
        AtomicInteger closed = new AtomicInteger();
        TLWebStreamHub h = hub(false, 1024 * 1024, 5, closed);
        h.publish(chunk("a"));
        BlockingChannel slow = new BlockingChannel();
        final java.util.concurrent.atomic.AtomicReference<String> attachRet =
                new java.util.concurrent.atomic.AtomicReference<>("unset");
        Thread t = new Thread(() -> attachRet.set(h.attach(slow)), "closeall-during-replay");
        t.start();
        check("回放中 closeAll：慢 attach 已开始", slow.firstWriteStarted.await(2, TimeUnit.SECONDS));
        h.closeAll("stopped");
        slow.allowFirstWrite.countDown();
        t.join(5000);
        check("回放中 closeAll：回放线程结束", !t.isAlive());
        check("回放中 closeAll：stopped 帧送达且通道被关闭",
                attachRet.get() == null && !slow.open && hasFrame(slow, "\"stopped\":true"));
    }

    static boolean hasFrame(BlockingChannel ch, String needle) {
        return indexOfFrame(ch, needle) >= 0;
    }

    static int countFrames(List<String> frames, String needle) {
        int n = 0;
        if (frames == null) return 0;
        for (String f : frames) if (f != null && f.contains(needle)) n++;
        return n;
    }

    static void check(String name, boolean ok, String detail) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name + " — " + detail); }
    }

    static int indexOfFrame(BlockingChannel ch, String needle) {
        for (int i = 0; i < ch.frames.size(); i++) {
            if (ch.frames.get(i).contains(needle)) return i;
        }
        return -1;
    }

    /** 第一次 write 阻塞（模拟慢客户端），其余正常。 */
    static class BlockingChannel implements TLWebChannel {
        final List<String> frames = new CopyOnWriteArrayList<>();
        final CountDownLatch firstWriteStarted = new CountDownLatch(1);
        final CountDownLatch allowFirstWrite = new CountDownLatch(1);
        final AtomicBoolean first = new AtomicBoolean(true);
        volatile boolean open = true;
        @Override public void write(String data) {
            if (!open) throw new IllegalStateException("closed");
            if (first.compareAndSet(true, false)) {
                firstWriteStarted.countDown();
                try { allowFirstWrite.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            frames.add(data);
        }
        @Override public boolean isOpen() { return open; }
        @Override public void close() { open = false; }
        @Override public void awaitClosed() { }
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
