package cn.tianlong.tlobject.aiagent.webui;

import cn.tianlong.tlobject.servletutils.clientinterface.TLWebChannel;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** WebUI 轮内插话契约自测（runnable main，无 JUnit）。 */
public class TLWebChatModuleSteerContractSelfTest {

    static int passed = 0, failed = 0;

    public static void main(String[] args) {
        // 1) 发送权判定
        check("owner 可发", TLWebChatModule.canSend("loginA", "loginA"));
        check("空闲可发", TLWebChatModule.canSend(null, "loginA"));
        check("旧前端空 loginId 兼容", TLWebChatModule.canSend("loginA", ""));
        check("他人不可发", !TLWebChatModule.canSend("loginA", "loginB"));

        // 2) continue 富化：running/attachMode/canSend；旧 2 参调用按可发
        TLWebStreamHub hub = new TLWebStreamHub("u1", "s1", "loginA", false,
                "本轮提问", null, 1024 * 1024, 5, h -> { });
        Map<String, Object> d1 = new LinkedHashMap<>();
        TLWebChatModule.enrichContinueData(d1, hub, false);
        check("富化 running", Boolean.TRUE.equals(d1.get("running")));
        check("富化 attachMode", "replay".equals(d1.get("attachMode")));
        check("富化 canSend=false", Boolean.FALSE.equals(d1.get("canSend")));
        Map<String, Object> d2 = new LinkedHashMap<>();
        TLWebChatModule.enrichContinueData(d2, hub);
        check("旧调用默认可发", Boolean.TRUE.equals(d2.get("canSend")));

        // 3) userSteer 帧：primary 实时收到；晚 attach 的 replay 缓冲也包含
        FakeChannel primary = new FakeChannel();
        check("挂 primary", hub.setPrimary(primary));
        Map<String, Object> steer = new LinkedHashMap<>();
        steer.put("userSteer", true);
        steer.put("steerId", "steer_1");
        steer.put("message", "第8项改成Word");
        hub.publish(steer);
        hub.awaitIdle(2000);   // hub 异步写通道（2026-12-29 起）
        check("primary 收到插话帧", primary.frames.size() == 1
                && primary.frames.get(0).contains("\"userSteer\":true")
                && primary.frames.get(0).contains("steer_1"));
        FakeChannel attach = new FakeChannel();
        check("晚 attach 成功", hub.attach(attach) == null);
        check("replay 含插话帧", attach.frames.stream().anyMatch(f -> f.contains("steer_1")));

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("  ✓ " + name); }
        else { failed++; System.out.println("  ✗ " + name); }
    }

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
}
