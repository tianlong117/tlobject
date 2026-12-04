package cn.tianlong.tlobject.aiagent.webui;

import cn.tianlong.tlobject.modules.LogLevel;

import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * WebUI 会话跨用户接管/停止自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P1-30/32）：stopChat 只带 sessionId、claimSession 不校验归属；
 * 知道他人 sessionId 即可停止其对话或抢占发送权。现按 sessionOwner（运行中）+
 * sessionManager 持久属主（空闲）校验，同账号多浏览器不受影响。
 *
 * <p>失败退出码 1。
 */
public class TLWebChatModuleOwnershipSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        TLWebChatModule mod = new TLWebChatModule("webuiOwnershipTest") {
            @Override public void putLog(String content, LogLevel logLevel) { }
            @Override public void putLog(String content, LogLevel logLevel, String tag) { }
            @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
        };
        Field f = TLWebChatModule.class.getDeclaredField("sessionOwner");
        f.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, String> owners = (Map<String, String>) f.get(mod);
        owners.put("s-bob", "bob");
        owners.put("s-alice", "alice");

        Map<String, Object> claimOther = new LinkedHashMap<>();
        claimOther.put("sessionId", "s-bob");
        claimOther.put("loginId", "loginA");
        claimOther.put("force", true);
        Map<String, Object> denied = mod.handleCommand("alice", "claimSession", claimOther);
        check("跨用户接管被拒",
                Boolean.FALSE.equals(denied.get("success"))
                        && String.valueOf(denied.get("error")).contains("无权接管"));

        Map<String, Object> claimOwn = new LinkedHashMap<>();
        claimOwn.put("sessionId", "s-alice");
        claimOwn.put("loginId", "loginA");
        Map<String, Object> ok = mod.handleCommand("alice", "claimSession", claimOwn);
        check("同用户接管正常", Boolean.TRUE.equals(ok.get("success")));

        Map<String, Object> stopOther = mod.stopChat("alice", "s-bob");
        check("跨用户停止被拒",
                Boolean.FALSE.equals(stopOther.get("success"))
                        && String.valueOf(stopOther.get("error")).contains("无权停止"));

        Map<String, Object> internal = mod.handleCommand("alice", "sessionOwner",
                new LinkedHashMap<>(Map.of("sessionId", "s-bob")));
        check("sessionOwner 不对外暴露",
                Boolean.FALSE.equals(internal.get("success"))
                        && "不支持的命令".equals(internal.get("error")));

        System.out.println("[TLWebChatModuleOwnershipSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
