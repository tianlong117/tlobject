package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话归属校验自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查补充项）：DB 版 loadRoundData 只按 session_id 查；
 * /api/command 的 continue/loadSession/loadRound/discard 等显式 sessionId 操作
 * 若不校验属主，任何登录用户知道他人 sessionId 即可读取/续写/丢弃其会话。
 *
 * <p>失败退出码 1。
 */
public class TLSessionOwnershipSelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        FakeSessionManager sm = new FakeSessionManager("ownerTest");
        sm.owners.put("bob-session", "bob");
        sm.owners.put("owned-empty", "");

        checkDenied(sm, "loadSession", "loadSession 拒绝他人会话");
        checkDenied(sm, "continueSession", "continueSession 拒绝他人会话");
        checkDenied(sm, "loadRound", "loadRound 拒绝他人会话");
        checkDenied(sm, "discardPendingRound", "discardPendingRound 拒绝他人会话");
        // 只读历史检索/读取同样受归属守卫
        TLMsg searchDenied = sm.checkMsgAction(null, new TLMsg().setAction("searchHistory")
                .setParam("sessionId", "bob-session").setParam("query", "x")
                .setParam("userId", "alice"));
        check("searchHistory 拒绝他人会话", searchDenied != null
                && !searchDenied.parseBoolean(RESULT, true)
                && String.valueOf(searchDenied.getParam("error")).contains("无权访问该会话"));
        TLMsg readDenied = sm.checkMsgAction(null, new TLMsg().setAction("readHistoryRound")
                .setParam("sessionId", "bob-session").setParam("roundId", "r1")
                .setParam("userId", "alice"));
        check("readHistoryRound 拒绝他人会话", readDenied != null
                && !readDenied.parseBoolean(RESULT, true)
                && String.valueOf(readDenied.getParam("error")).contains("无权访问该会话"));

        // 无主会话（行存在但 user_id 为空，DB 实现返回 ""）→ fail-closed
        TLMsg ownerless = sm.checkMsgAction(null, msg("loadSession", "owned-empty", "alice"));
        check("无主会话被拒绝", ownerless != null
                && !ownerless.parseBoolean(RESULT, true)
                && String.valueOf(ownerless.getParam("error")).contains("无有效属主"));

        // 属主查询故障 → fail-closed（不能当无属主放行）
        sm.failLookup = true;
        TLMsg lookupErr = sm.checkMsgAction(null, msg("loadSession", "any", "alice"));
        sm.failLookup = false;
        check("属主查询失败 fail-closed", lookupErr != null
                && !lookupErr.parseBoolean(RESULT, true)
                && String.valueOf(lookupErr.getParam("error")).contains("查询失败"));

        // 自己的会话/无身份：不因归属被拒（可能因无数据返回其它错误）
        checkNotDenied(sm, "loadSession", "alice", "自己的会话不因归属被拒");
        checkNotDenied(sm, "continueSession", "alice", "自己的会话不因归属被拒");
        checkNotDenied(sm, "loadSession", null, "无 userId（内部调用）不因归属被拒");

        // sessionOwner 只读查询（webui claim/stop 内部校验用）
        TLMsg owner = sm.checkMsgAction(null, new TLMsg().setAction("sessionOwner")
                .setParam("sessionId", "bob-session"));
        check("sessionOwner 返回属主", owner != null && owner.parseBoolean(RESULT, false)
                && owner.parseBoolean("found", false)
                && "bob".equals(owner.getStringParam("owner", "")));
        TLMsg unknown = sm.checkMsgAction(null, new TLMsg().setAction("sessionOwner")
                .setParam("sessionId", "no-such-session"));
        check("sessionOwner 未知会话 found=false", unknown != null
                && unknown.parseBoolean(RESULT, false)
                && !unknown.parseBoolean("found", true));

        // 写路径（sessionUpdated/chatFinished/chatStopped/chatAborted）同样受归属守卫：
        // 知道他人 sessionId 不能往对方会话写轮次/覆盖汇总
        for (String act : new String[]{"sessionUpdated", "chatFinished", "chatStopped", "chatAborted"}) {
            TLMsg wr = sm.checkMsgAction(null, new TLMsg().setAction(act)
                    .setParam("sessionId", "bob-session").setParam("userId", "alice")
                    .setParam("roundId", "r-w"));
            check(act + " 写路径拒绝他人会话", wr != null
                    && !wr.parseBoolean(RESULT, true)
                    && String.valueOf(wr.getParam("error")).contains("无权访问该会话"));
        }
        TLMsg ownW = sm.checkMsgAction(null, new TLMsg().setAction("sessionUpdated")
                .setParam("sessionId", "alice-session").setParam("userId", "alice"));
        check("本人 sessionUpdated 写路径放行", ownW != null && ownW.parseBoolean(RESULT, false));
        // 写路径属主查询故障 fail-closed
        sm.failLookup = true;
        TLMsg wrErr = sm.checkMsgAction(null, new TLMsg().setAction("chatFinished")
                .setParam("sessionId", "alice-session").setParam("userId", "alice"));
        sm.failLookup = false;
        check("写路径属主查询失败 fail-closed", wrErr != null
                && !wrErr.parseBoolean(RESULT, true)
                && String.valueOf(wrErr.getParam("error")).contains("查询失败"));
        // 无 userId（内部调用）不因归属被拒
        TLMsg wrNoUser = sm.checkMsgAction(null, new TLMsg().setAction("sessionUpdated")
                .setParam("sessionId", "bob-session"));
        check("写路径无 userId 内部调用不因归属被拒",
                wrNoUser != null && wrNoUser.parseBoolean(RESULT, false));

        System.out.println("[TLSessionOwnershipSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void checkDenied(FakeSessionManager sm, String action, String name) {
        TLMsg r = sm.checkMsgAction(null, msg(action, "bob-session", "alice"));
        boolean denied = r != null && !r.parseBoolean(RESULT, true)
                && String.valueOf(r.getParam("error")).contains("无权访问该会话");
        check(name, denied);
    }

    static void checkNotDenied(FakeSessionManager sm, String action, String userId, String name) {
        TLMsg r = sm.checkMsgAction(null, msg(action, "alice-session", userId));
        String err = r != null ? String.valueOf(r.getParam("error")) : "";
        check(name, r != null && !err.contains("无权访问该会话"));
    }

    static TLMsg msg(String action, String sid, String uid) {
        TLMsg m = new TLMsg().setAction(action)
                .setParam("sessionId", sid)
                .setParam("roundId", "r1");
        if (uid != null) m.setParam("userId", uid);
        return m;
    }

    static class FakeSessionManager extends TLBaseSessionManager {
        final Map<String, String> owners = new HashMap<>();
        boolean failLookup = false;
        boolean lookupError = false;

        FakeSessionManager(String name) {
            super(name);
            enableCheckpoint = true;   // 否则 discard 在守卫前就 no-op 返回
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
        @Override protected void clearSessionOwnerLookupError() { lookupError = false; }
        @Override protected boolean sessionOwnerLookupError() { return lookupError; }
        @Override protected String sessionOwnerOf(String sessionId) {
            if (failLookup) {
                lookupError = true;
                return null;
            }
            return owners.get(sessionId);
        }
        @Override protected void storeRound(Map<String, Object> roundData) { }
        @Override protected List<Map<String, Object>> loadRoundData(String sessionId, String userId) {
            return new ArrayList<>();
        }
        @Override protected Map<String, Object> findLatestMeta(String userId) { return null; }
        @Override protected Map<String, Object> findIncompleteMeta(String userId, String sessionId) {
            return null;
        }
        @Override protected boolean deleteSessionData(String sessionId, String userId) { return true; }
        @Override protected List<Map<String, Object>> listSessionsMeta(String userId) {
            return new ArrayList<>();
        }
        @Override protected boolean setSessionTitle(String sessionId, String userId,
                                                    String title, boolean onlyIfEmpty) {
            return false;
        }
        @Override protected boolean setSessionPinned(String sessionId, String userId, boolean pinned) {
            return false;
        }
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
