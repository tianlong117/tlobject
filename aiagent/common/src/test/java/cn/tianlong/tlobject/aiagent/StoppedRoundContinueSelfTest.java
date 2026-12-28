package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLMsg;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用户主动停止 → stopped 断点 → 下一轮"继续"的会话侧自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-12）：「继续」应是对话语义——停止的一轮由会话记录为 stopped（区别与
 * 意外中断的 checkpoint），下一轮开始时 Agent 读取断点状态注入发送视图、随后消费。
 * 本测覆盖：
 * <ul>
 *   <li>chatStopped → findStoppedRound 可查；findIncomplete **不返回** stopped（登录不弹崩溃框）；</li>
 *   <li>consume 后不再可查；第二次停止自动关闭旧的（每会话只留最近一个）；</li>
 *   <li>chatFinished 兜底清理遗留 stopped；stopped 不影响正常的 checkpoint 断点探测；</li>
 *   <li>断点状态 system 段格式（含 roundId / resumeStoppedRound / 清单未完成项 / 新任务豁免）。</li>
 * </ul>
 *
 * <p>失败退出码 1。
 */
public class StoppedRoundContinueSelfTest implements TLAiAgentParamString {

    static int passed = 0, failed = 0;

    public static void main(String[] args) {
        FakeSessionManager sm = new FakeSessionManager();

        // 1) 停止落 stopped；findStoppedRound 可查；findIncomplete 不返回
        sm.stopped("s1", "u1", "r1", 1, "写一首关于秋天的诗");
        TLMsg found = sm.findStopped("s1", "u1");
        check("chatStopped 后 findStoppedRound 返回 roundId",
                found.parseBoolean(RESULT, false)
                        && "r1".equals(found.getStringParam("roundId", "")));
        check("findStoppedRound 带出 userMessage",
                "写一首关于秋天的诗".equals(found.getStringParam("userMessage", "")));
        check("stopped 不是未完成断点（findIncomplete 不返回）",
                !sm.findIncomplete("u1", "s1").parseBoolean(RESULT, true));

        // 2) 消费后不再可查
        TLMsg consume = sm.consume("s1", "u1", "r1");
        check("consumeStoppedRound 成功", consume.parseBoolean(RESULT, false)
                && consume.parseBoolean("consumed", false));
        check("消费后 findStoppedRound 不再返回",
                !sm.findStopped("s1", "u1").parseBoolean(RESULT, true));

        // 3) 第二次停止：旧的 stopped 自动关闭，只留最近一个
        sm.stopped("s1", "u1", "r2", 2, "第二次");
        sm.stopped("s1", "u1", "r3", 3, "第三次");
        TLMsg latest = sm.findStopped("s1", "u1");
        check("第二次停止后只返回最新的 stopped 轮",
                "r3".equals(latest.getStringParam("roundId", "")));
        check("旧的 stopped 轮已被关闭",
                SESSION_STATE_COMPLETED.equals(state(sm, "s1", "r2")));

        // 4) chatFinished 兜底清理遗留 stopped
        sm.finished("s1", "u1", "r4", 4, "新任务");
        check("chatFinished 兜底关闭遗留 stopped",
                !sm.findStopped("s1", "u1").parseBoolean(RESULT, true));
        check("新轮正常 completed",
                SESSION_STATE_COMPLETED.equals(state(sm, "s1", "r4")));

        // 5) stopped 不影响正常 checkpoint 断点的探测
        sm.stopped("s2", "u1", "r1", 1, "停止的轮");
        sm.add("s2", "u2x", 2, SESSION_STATE_CHECKPOINT, "意外中断");
        TLMsg inc = sm.findIncomplete("u1", "s2");
        check("有 stopped 时 findIncomplete 仍能返回 checkpoint 断点",
                inc.parseBoolean(RESULT, false)
                        && SESSION_STATE_CHECKPOINT.equals(inc.getStringParam("state", "")));

        // 6) 断点状态 system 段格式
        String block = TLAiAgent.buildStoppedResumeBlock("r9", "- [ ] 写 Word 文档");
        check("断点状态含 resumeStoppedRound=roundId",
                block.contains("resumeStoppedRound=\"r9\""));
        check("断点状态含清单未完成项", block.contains("写 Word 文档"));
        check("断点状态要求不重做已完成部分", block.contains("不要重做已完成的部分"));
        check("断点状态含 Agent 组继续提示", block.contains("Agent 组")
                && block.contains("已完成成员不重跑"));
        check("断点状态允许新任务忽略提示", block.contains("若用户开始的是新任务"));

        checkContinueIntent();
        checkRemoveToolExchange();

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    private static void checkContinueIntent() {
        check("继续 → 续跑意图", TLAiAgent.isContinueIntent("继续"));
        check("继续吧 → 续跑意图", TLAiAgent.isContinueIntent("继续吧"));
        check("请继续刚才... → 续跑意图",
                TLAiAgent.isContinueIntent("请继续刚才 priceTeam 的询价任务"));
        check("接着来 → 续跑意图", TLAiAgent.isContinueIntent("接着来"));
        check("continue → 续跑意图", TLAiAgent.isContinueIntent("continue"));
        check("重新发起 → 非续跑", !TLAiAgent.isContinueIntent("重新发起询价组核对价格"));
        check("新任务 → 非续跑", !TLAiAgent.isContinueIntent("开始新任务：写一首诗"));
        check("不要继续 → 非续跑", !TLAiAgent.isContinueIntent("不要继续了"));
        check("换成别的 → 非续跑", !TLAiAgent.isContinueIntent("换成另一个任务继续"));
    }

    private static void checkRemoveToolExchange() {
        List<TLConversationHistory> h = new ArrayList<>();
        TLToolCall tc = new TLToolCall("tc-1", "priceTeam", new LinkedHashMap<>());
        List<TLToolCall> calls = new ArrayList<>();
        calls.add(tc);
        h.add(new TLConversationHistory(TLConversationHistory.Role.assistant, calls));
        h.add(new TLConversationHistory("tc-1", "priceTeam", "⏹ 组已被停止"));
        h.add(new TLConversationHistory(TLConversationHistory.Role.assistant, "⏹ 已中断"));
        TLAiAgent.removeToolExchange(h, "tc-1");
        check("旧 tool 调用/结果被移除、aborted 文本保留", h.size() == 1
                && "⏹ 已中断".equals(h.get(0).getContent()));

        List<TLConversationHistory> multi = new ArrayList<>();
        TLToolCall a = new TLToolCall("tc-a", "g", new LinkedHashMap<>());
        TLToolCall b = new TLToolCall("tc-b", "g", new LinkedHashMap<>());
        List<TLToolCall> two = new ArrayList<>();
        two.add(a);
        two.add(b);
        multi.add(new TLConversationHistory(TLConversationHistory.Role.assistant, two));
        multi.add(new TLConversationHistory("tc-a", "g", "a-result"));
        multi.add(new TLConversationHistory("tc-b", "g", "b-result"));
        TLAiAgent.removeToolExchange(multi, "tc-a");
        check("多调用批量只删目标调用/结果", multi.size() == 2
                && multi.get(0).getToolCalls().size() == 1
                && "tc-b".equals(multi.get(0).getToolCalls().get(0).getId())
                && "tc-b".equals(multi.get(1).getToolCallId()));
    }

    static String state(FakeSessionManager sm, String sid, String rid) {
        Map<String, Object> r = sm.latest(sid, rid);
        return r == null ? "" : String.valueOf(r.get("state"));
    }

    static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("  ✓ " + name); }
        else { failed++; System.out.println("  ✗ " + name); }
    }

    /** 内存版会话管理器：追加写 + last-wins；roundSeq 由 storeRound 按新 roundId 分配。 */
    static class FakeSessionManager extends TLBaseSessionManager {
        private final List<Map<String, Object>> rounds = new ArrayList<>();
        private final Map<String, Integer> seqByRound = new LinkedHashMap<>();
        private int seqCounter;

        FakeSessionManager() {
            super("stoppedSelfTest");
            enableCheckpoint = true;
        }

        void add(String sid, String rid, int seq, String st, String userMessage) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("sessionId", sid);
            r.put("userId", "u1");
            r.put("roundId", rid);
            r.put("roundSeq", seq);
            r.put("state", st);
            r.put("userMessage", userMessage);
            r.put("messages", new ArrayList<>());
            rounds.add(r);
            seqByRound.putIfAbsent(rid, seq);
            seqCounter = Math.max(seqCounter, seq);
        }

        void stopped(String sid, String uid, String rid, int seq, String userMessage) {
            checkMsgAction(null, createMsg().setAction("chatStopped")
                    .setParam("sessionId", sid).setParam("userId", uid)
                    .setParam("roundId", rid).setParam("roundSeq", seq)
                    .setParam("userMessage", userMessage));
        }

        void finished(String sid, String uid, String rid, int seq, String userMessage) {
            checkMsgAction(null, createMsg().setAction("chatFinished")
                    .setParam("sessionId", sid).setParam("userId", uid)
                    .setParam("roundId", rid).setParam("roundSeq", seq)
                    .setParam("userMessage", userMessage));
        }

        TLMsg findStopped(String sid, String uid) {
            return checkMsgAction(null, createMsg().setAction("findStoppedRound")
                    .setParam("sessionId", sid).setParam("userId", uid));
        }

        TLMsg consume(String sid, String uid, String rid) {
            return checkMsgAction(null, createMsg().setAction("consumeStoppedRound")
                    .setParam("sessionId", sid).setParam("userId", uid)
                    .setParam("roundId", rid));
        }

        TLMsg findIncomplete(String uid, String sid) {
            return checkMsgAction(null, createMsg().setAction("findIncomplete")
                    .setParam("userId", uid).setParam("sessionId", sid));
        }

        Map<String, Object> latest(String sid, String rid) {
            Map<String, Object> found = null;
            for (Map<String, Object> r : rounds) {
                if (!sid.equals(String.valueOf(r.get("sessionId")))) continue;
                if (rid.equals(String.valueOf(r.get("roundId")))) found = r;
            }
            return found == null ? null : new LinkedHashMap<>(found);
        }

        @Override
        protected void storeRound(Map<String, Object> roundData) {
            String rid = String.valueOf(roundData.getOrDefault("roundId", ""));
            Integer seq = seqByRound.get(rid);
            if (seq == null) {
                seq = ++seqCounter;
                seqByRound.put(rid, seq);
            }
            Map<String, Object> copy = new LinkedHashMap<>(roundData);
            copy.put("roundSeq", seq);
            rounds.add(copy);
        }

        @Override
        protected List<Map<String, Object>> loadRoundData(String sessionId, String userId) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> r : rounds) {
                if (!sessionId.equals(String.valueOf(r.get("sessionId")))) continue;
                out.add(new LinkedHashMap<>(r));
            }
            return out;
        }

        @Override protected Map<String, Object> findLatestMeta(String userId) { return null; }

        @Override
        protected Map<String, Object> findIncompleteMeta(String userId, String sessionId) {
            // 与真实后端同口径：只认 checkpoint / pending_approval，stopped 不算断点
            Map<String, Object> best = null;
            int bestSeq = Integer.MIN_VALUE;
            for (Map<String, Object> r : rounds) {
                if (sessionId != null && !sessionId.isEmpty()
                        && !sessionId.equals(String.valueOf(r.get("sessionId")))) continue;
                String st = String.valueOf(r.get("state"));
                if (!SESSION_STATE_CHECKPOINT.equals(st)
                        && !SESSION_STATE_PENDING_APPROVAL.equals(st)) continue;
                int seq = ((Number) r.getOrDefault("roundSeq", 0)).intValue();
                if (best == null || seq >= bestSeq) { best = r; bestSeq = seq; }
            }
            if (best == null) return null;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sessionId", best.get("sessionId"));
            m.put("state", best.get("state"));
            m.put("agentName", "a");
            m.put("userMessage", best.get("userMessage"));
            m.put("savedAt", System.currentTimeMillis());
            m.put("roundSeq", best.get("roundSeq"));
            return m;
        }

        @Override protected boolean deleteSessionData(String sessionId, String userId) { return true; }

        @Override protected List<Map<String, Object>> listSessionsMeta(String userId) {
            return new ArrayList<>();
        }

        @Override protected boolean setSessionTitle(String sessionId, String userId,
                                                    String title, boolean onlyIfEmpty) {
            return false;
        }

        @Override protected boolean setSessionPinned(String sessionId, String userId,
                                                     boolean pinned) {
            return false;
        }
    }
}
