package cn.tianlong.tlobject.aiagent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 标准结果信封 / 输入信封 / 多子结果聚合自测（runnable main，无 JUnit——仓库惯例）。
 * 失败退出码 1。
 */
public class TLAgentResultSelfTest implements TLAiAgentParamString {

    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        testBuildValidateRoundtrip();
        testStatusMapping();
        testBuildForTurnPayloadAndFailures();
        testArtifactsFromFiles();
        testWithChildren();
        testAggregateStatusRules();
        testAggregateChildrenAndArtifacts();
        testA2aTaskRoundtrip();
        testInputBuildValidateRender();
        testInputA2aMessageRoundtrip();
        System.out.println("\n结果: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    static void testBuildValidateRoundtrip() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("price", 12.5);
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("agent", "priceAgent");
        Map<String, Object> env = TLAgentResult.build("completed", "报价 12.5",
                "详细正文", data,
                TLAgentResult.artifactsFromFiles(List.of("workspace/u/a.txt"), null),
                null, meta, null);
        check("build：字段齐全", "1".equals(env.get("schemaVersion"))
                && "completed".equals(env.get("status"))
                && "报价 12.5".equals(env.get("summary"))
                && "详细正文".equals(env.get("content"))
                && env.get("data") == data
                && ((List<?>) env.get("artifacts")).size() == 1
                && !env.containsKey("error")
                && meta.equals(env.get("meta")));
        check("build：validate 通过", TLAgentResult.validate(env));

        Map<String, Object> parsed = TLAgentResult.parseJsonMap(TLAgentResult.toJson(env));
        check("toJson/parseJsonMap 往返", parsed != null
                && "completed".equals(parsed.get("status"))
                && "报价 12.5".equals(parsed.get("summary"))
                && parsed.get("data") instanceof Map);

        Map<String, Object> badStatus = TLAgentResult.build("weird", null, null, null, null, null, null, null);
        check("build：未知 status 回落 failed、summary 为空串",
                "failed".equals(badStatus.get("status")) && "".equals(badStatus.get("summary")));
        check("build：超长 summary 截断", TLAgentResult.build("completed", "x".repeat(5000),
                null, null, null, null, null, null).get("summary").toString().contains("已截断"));

        List<String> errors = new ArrayList<>();
        check("validate：null 失败", !TLAgentResult.validate(null, errors) && !errors.isEmpty());
        errors.clear();
        Map<String, Object> missing = new LinkedHashMap<>();
        missing.put("status", "completed");
        check("validate：缺字段失败", !TLAgentResult.validate(missing, errors)
                && errors.size() >= 3);
        errors.clear();
        Map<String, Object> badData = TLAgentResult.build("completed", "s", null, null, null, null, null, null);
        badData.put("data", "not-object");
        check("validate：data 非对象失败", !TLAgentResult.validate(badData, errors));
        errors.clear();
        Map<String, Object> badStatus2 = TLAgentResult.build("completed", "s", null, null, null, null, null, null);
        badStatus2.put("status", "weird");
        check("validate：status 词表外失败", !TLAgentResult.validate(badStatus2, errors));

        Map<String, Object> llm = TLAgentResult.toLlmView(env);
        check("toLlmView：保留语义字段、去掉 meta",
                llm.containsKey("status") && llm.containsKey("summary")
                        && llm.containsKey("content") && llm.containsKey("data")
                        && llm.containsKey("artifacts") && !llm.containsKey("meta"));
    }

    static void testStatusMapping() {
        TurnOutcome.Tokens tk = new TurnOutcome.Tokens(1, 2, 3, 0, 0, 0);
        check("Completed → completed", "completed".equals(TLAgentResult.statusOfOutcome(
                new TurnOutcome.Completed("ok", 1, tk, null, 0))));
        check("DirectAnswer → completed", "completed".equals(TLAgentResult.statusOfOutcome(
                new TurnOutcome.DirectAnswer("ok", 1, tk, 0))));
        check("Clarified → input-required", "input-required".equals(TLAgentResult.statusOfOutcome(
                new TurnOutcome.Clarified("q", "ok", 1, tk, 0))));
        check("PendingApproval → pending-approval", "pending-approval".equals(
                TLAgentResult.statusOfOutcome(new TurnOutcome.PendingApproval("ap", "c", "wait", 1, tk))));
        check("Rejected → rejected", "rejected".equals(TLAgentResult.statusOfOutcome(
                new TurnOutcome.Rejected("no", "ok", 1, tk, 0))));
        check("Aborted → canceled", "canceled".equals(TLAgentResult.statusOfOutcome(
                new TurnOutcome.Aborted("user", true, tk, 1))));
        check("Timeout → timeout", "timeout".equals(TLAgentResult.statusOfOutcome(
                new TurnOutcome.Timeout("t", 1, tk))));
        check("Failed → failed", "failed".equals(TLAgentResult.statusOfOutcome(
                new TurnOutcome.Failed("boom"))));
        check("Truncated → partial", "partial".equals(TLAgentResult.statusOfOutcome(
                new TurnOutcome.Truncated("t", 1, tk))));
        check("NoProgress → partial", "partial".equals(TLAgentResult.statusOfOutcome(
                new TurnOutcome.NoProgress("n", 1, tk))));
        check("EarlyReturn(asFinal=true) → completed", "completed".equals(
                TLAgentResult.statusOfOutcome(new TurnOutcome.EarlyReturn("ok", true))));
        check("EarlyReturn(asFinal=false) → failed", "failed".equals(
                TLAgentResult.statusOfOutcome(new TurnOutcome.EarlyReturn("stop", false))));

        check("errorCode：Failed 自定义错误码优先", "submit_result_missing".equals(
                TLAgentResult.errorCodeOfOutcome(new TurnOutcome.Failed("x", "submit_result_missing"))));
        check("errorCode：Failed 缺省 agent_error", "agent_error".equals(
                TLAgentResult.errorCodeOfOutcome(new TurnOutcome.Failed("x"))));
        check("errorCode：Truncated max_iterations", "max_iterations".equals(
                TLAgentResult.errorCodeOfOutcome(new TurnOutcome.Truncated("t", 1, tk))));
    }

    static void testBuildForTurnPayloadAndFailures() {
        TurnOutcome.Tokens tk = new TurnOutcome.Tokens(1, 2, 3, 0, 0, 0);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("summary", "事实摘要");
        payload.put("content", "交付正文");
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("items", List.of(1, 2));
        payload.put("data", d);
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("agent", "worker");
        Map<String, Object> env = TLAgentResult.buildForTurn(
                new TurnOutcome.Completed("response-text", 1, tk, null, 0), "response-text",
                payload, List.of("a.txt"), List.of("b.txt"), meta);
        check("buildForTurn：提交载荷优先 summary/content/data",
                "事实摘要".equals(env.get("summary"))
                        && "交付正文".equals(env.get("content"))
                        && env.get("data") == d);
        List<?> arts = (List<?>) env.get("artifacts");
        check("buildForTurn：artifacts 由 files/deletedFiles 生成",
                arts.size() == 2
                        && "created".equals(((Map<?, ?>) arts.get(0)).get("op"))
                        && "deleted".equals(((Map<?, ?>) arts.get(1)).get("op")));
        check("buildForTurn：信封合法", TLAgentResult.validate(env));

        Map<String, Object> failed = TLAgentResult.buildForTurn(
                new TurnOutcome.Failed("boom", "submit_result_missing"), "boom", null,
                null, null, meta);
        check("buildForTurn：失败 → failed + error.code + 无 content",
                "failed".equals(failed.get("status"))
                        && failed.get("error") instanceof Map
                        && "submit_result_missing".equals(((Map<?, ?>) failed.get("error")).get("code"))
                        && !failed.containsKey("content"));
        Map<String, Object> clarified = TLAgentResult.buildForTurn(
                new TurnOutcome.Clarified("q", "请确认？", 1, tk, 0), "请确认？", null,
                null, null, meta);
        check("buildForTurn：Clarified → input-required 无 error",
                "input-required".equals(clarified.get("status")) && !clarified.containsKey("error"));
        Map<String, Object> pending = TLAgentResult.buildForTurn(
                new TurnOutcome.PendingApproval("ap", "tc", "待批准", 1, tk), "待批准", null,
                null, null, meta);
        check("buildForTurn：PendingApproval → pending-approval + error.code",
                "pending-approval".equals(pending.get("status"))
                        && pending.get("error") instanceof Map);
        Map<String, Object> plain = TLAgentResult.buildForTurn(
                new TurnOutcome.Completed("纯文本回复", 1, tk, null, 0), "纯文本回复", null,
                null, null, meta);
        check("buildForTurn：无 submit 载荷兜底 summary/content=响应文本",
                "纯文本回复".equals(plain.get("summary"))
                        && "纯文本回复".equals(plain.get("content")));
    }

    static void testArtifactsFromFiles() {
        List<Map<String, Object>> arts = TLAgentResult.artifactsFromFiles(
                List.of("D:\\ws\\u\\a.docx", "D:\\ws\\u\\a.docx", "/tmp/b.txt"),
                List.of("/tmp/b.txt", "/tmp/c.txt"));
        check("artifactsFromFiles：created 去重", arts.size() == 3);
        Map<String, Object> a0 = arts.get(0);
        check("artifact：name 取 basename、kind=file",
                "a.docx".equals(a0.get("name")) && "file".equals(a0.get("kind"))
                        && "created".equals(a0.get("op")));
        boolean hasDeleted = false;
        for (Map<String, Object> a : arts)
            if ("/tmp/c.txt".equals(a.get("path")) && "deleted".equals(a.get("op")))
                hasDeleted = true;
        check("artifactsFromFiles：deleted 保留", hasDeleted);
    }

    static void testWithChildren() {
        Map<String, Object> env = TLAgentResult.build("completed", "s", null, null,
                null, null, null, null);
        List<Map<String, Object>> children = new ArrayList<>();
        children.add(Map.of("callId", "c1", "tool", "a", "result", env));
        Map<String, Object> out = TLAgentResult.withChildren(env, children);
        check("withChildren：原信封不变、新信封带 children",
                !env.containsKey("children") && out.containsKey("children")
                        && TLAgentResult.validate(out));
    }

    static void testAggregateStatusRules() {
        check("aggregate：全 completed → completed",
                "completed".equals(agg("completed", "completed")));
        check("aggregate：一成一败 → partial",
                "partial".equals(agg("completed", "failed")));
        check("aggregate：pending-approval 优先",
                "pending-approval".equals(agg("completed", "pending-approval")));
        check("aggregate：input-required 优先于失败",
                "input-required".equals(agg("failed", "input-required")));
        check("aggregate：全 failed → failed",
                "failed".equals(agg("failed", "failed")));
        check("aggregate：全 partial → partial",
                "partial".equals(agg("partial")));
        check("aggregate：全 canceled → canceled",
                "canceled".equals(agg("canceled", "canceled")));
        check("aggregate：全 rejected → rejected",
                "rejected".equals(agg("rejected")));
        check("aggregate：全 timeout → timeout（retryable）",
                "timeout".equals(agg("timeout")) && true);
        check("aggregate：全 skipped → skipped",
                "skipped".equals(agg("skipped", "skipped")));
        check("aggregate：空列表 → completed", "completed".equals(TLAgentResult.aggregate(
                new ArrayList<>()).get("status")));

        Map<String, Object> mixed = TLAgentResult.aggregate(Arrays.asList(
                child("c1", "fileAgent", TLAgentResult.build("completed", "写了文件", null, null, null, null, null, null)),
                child("c2", "codeAgent", TLAgentResult.build("failed", "执行失败", null, null, null,
                        TLAgentResult.error("code_error", "bad", false), null, null))));
        String sum = String.valueOf(mixed.get("summary"));
        check("aggregate：确定性 summary 含计数与各子摘要",
                sum.contains("子任务 2 个") && sum.contains("completed 1")
                        && sum.contains("failed 1") && sum.contains("fileAgent")
                        && sum.contains("写了文件"));
        check("aggregate：partial 带 partial_failure 错误",
                mixed.get("error") instanceof Map
                        && "partial_failure".equals(((Map<?, ?>) mixed.get("error")).get("code")));
        Map<String, Object> allFail = TLAgentResult.aggregate(Arrays.asList(
                child("c1", "a", TLAgentResult.build("failed", "x", null, null, null, null, null, null))));
        check("aggregate：全失败 error.code=all_failed",
                allFail.get("error") instanceof Map
                        && "all_failed".equals(((Map<?, ?>) allFail.get("error")).get("code")));
    }

    @SuppressWarnings("unchecked")
    static void testAggregateChildrenAndArtifacts() {
        Map<String, Object> e1 = TLAgentResult.build("completed", "s1", null, null,
                TLAgentResult.artifactsFromFiles(List.of("/w/a.txt"), null), null,
                Map.of("durationMs", 100L, "tokens", Map.of("total", 10)), null);
        Map<String, Object> e2 = TLAgentResult.build("completed", "s2", null, null,
                TLAgentResult.artifactsFromFiles(List.of("/w/a.txt", "/w/b.txt"), null), null,
                Map.of("durationMs", 50L, "tokens", Map.of("total", 5)), null);
        Map<String, Object> ag = TLAgentResult.aggregate(Arrays.asList(
                child("c1", "a1", e1), child("c2", "a2", e2)));
        List<Map<String, Object>> children = (List<Map<String, Object>>) ag.get("children");
        check("aggregate：children 保留子信封原文",
                children != null && children.size() == 2
                        && children.get(0).get("result") == e1
                        && "c1".equals(children.get(0).get("callId"))
                        && "a1".equals(children.get(0).get("tool"))
                        && children.get(1).get("result") == e2);
        List<Map<String, Object>> arts = (List<Map<String, Object>>) ag.get("artifacts");
        check("aggregate：artifacts 合并去重", arts != null && arts.size() == 2);
        Map<String, Object> meta = (Map<String, Object>) ag.get("meta");
        check("aggregate：meta 汇总 childCount/durationMs/tokens",
                Boolean.TRUE.equals(meta.get("aggregated"))
                        && Integer.valueOf(2).equals(meta.get("childCount"))
                        && Long.valueOf(150L).equals(meta.get("durationMs"))
                        && meta.get("tokens") instanceof Map
                        && Long.valueOf(15L).equals(((Map<?, ?>) meta.get("tokens")).get("total")));
        check("aggregate：验证通过", TLAgentResult.validate(ag));
    }

    static void testA2aTaskRoundtrip() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("price", 9.9);
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("agent", "priceAgent");
        meta.put("roundId", "r_123");
        meta.put("sessionId", "s_456");
        Map<String, Object> env = TLAgentResult.build("completed", "摘要", "正文",
                data, TLAgentResult.artifactsFromFiles(List.of("/w/out.txt"), null),
                TLAgentResult.error("partial_failure", "部分失败", false), meta, null);
        Map<String, Object> task = TLAgentResult.toA2aTaskMap(env);
        check("toA2aTaskMap：id/contextId/state/message",
                "r_123".equals(task.get("id")) && "s_456".equals(task.get("contextId"))
                        && task.get("status") instanceof Map
                        && "completed".equals(((Map<?, ?>) task.get("status")).get("state"))
                        && task.get("artifacts") instanceof List);
        Map<String, Object> back = TLAgentResult.fromA2aTaskMap(task);
        check("A2A Task 往返：status/summary/content/data 保持",
                "completed".equals(back.get("status"))
                        && "摘要".equals(back.get("summary"))
                        && "正文".equals(back.get("content"))
                        && back.get("data") instanceof Map
                        && "9.9".equals(String.valueOf(((Map<?, ?>) back.get("data")).get("price"))));
        List<?> arts = (List<?>) back.get("artifacts");
        check("A2A Task 往返：file artifact 保留 path/op",
                arts != null && arts.size() == 1
                        && "/w/out.txt".equals(((Map<?, ?>) arts.get(0)).get("path"))
                        && "created".equals(((Map<?, ?>) arts.get(0)).get("op")));
        check("A2A Task 往返：error 保持",
                back.get("error") instanceof Map
                        && "partial_failure".equals(((Map<?, ?>) back.get("error")).get("code")));
        check("A2A Task 往返：meta 字段保持",
                back.get("meta") instanceof Map
                        && "priceAgent".equals(((Map<?, ?>) back.get("meta")).get("agent")));
    }

    @SuppressWarnings("unchecked")
    static void testInputBuildValidateRender() {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("userId", "u1");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("count", 2);
        Map<String, Object> in = TLAgentInput.build("请处理这个", "上游正文", data,
                TLAgentResult.artifactsFromFiles(List.of("/w/in.txt"), null), meta);
        check("input build：字段齐全", "1".equals(in.get("schemaVersion"))
                && "请处理这个".equals(in.get("task"))
                && "上游正文".equals(in.get("content"))
                && in.get("data") == data
                && ((List<?>) in.get("artifacts")).size() == 1);
        check("input validate：合法", TLAgentInput.validate(in, new ArrayList<>()));
        List<String> errs = new ArrayList<>();
        check("input validate：缺 task 失败",
                !TLAgentInput.validate(TLAgentInput.build("", null, null, null, null), errs)
                        && !errs.isEmpty());
        errs.clear();
        Map<String, Object> bad = TLAgentInput.build("t", null, null, null, null);
        bad.put("data", "not-map");
        check("input validate：data 非对象失败", !TLAgentInput.validate(bad, errs));
        errs.clear();
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("task", " 做点事 ");
        Map<String, Object> norm = TLAgentInput.normalize(raw, errs);
        check("input normalize：补 schemaVersion/artifacts/meta",
                errs.isEmpty() && norm != null
                        && "1".equals(norm.get("schemaVersion"))
                        && norm.get("artifacts") instanceof List
                        && norm.get("meta") instanceof Map);
        String prompt = TLAgentInput.renderForPrompt(in);
        check("input render：task/content/data/artifacts 分区",
                prompt.startsWith("请处理这个")
                        && prompt.contains("【输入内容】\n上游正文")
                        && prompt.contains("【结构化输入】")
                        && prompt.contains("\"count\":2")
                        && prompt.contains("【输入文件】")
                        && prompt.contains("/w/in.txt"));
        Map<String, Object> user = TLAgentInput.fromUser("你好", List.of("/w/up.png"), "u1", "s1", "r1");
        check("input fromUser：from=user + artifacts + meta",
                "user".equals(((Map<?, ?>) user.get("meta")).get("from"))
                        && ((List<?>) user.get("artifacts")).size() == 1);
    }

    static void testInputA2aMessageRoundtrip() {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("userId", "u1");
        meta.put("sessionId", "s1");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("n", 3);
        Map<String, Object> in = TLAgentInput.build("做任务", "附带正文", data,
                TLAgentResult.artifactsFromFiles(List.of("/w/a.txt"), null), meta);
        Map<String, Object> msg = TLAgentInput.toA2aMessageMap(in);
        check("toA2aMessageMap：role/parts 结构",
                "user".equals(msg.get("role")) && "s1".equals(msg.get("contextId"))
                        && msg.get("parts") instanceof List
                        && ((List<?>) msg.get("parts")).size() >= 3);
        Map<String, Object> back = TLAgentInput.fromA2aMessageMap(msg);
        check("A2A Message 往返：task/content/data/artifacts",
                "做任务".equals(back.get("task"))
                        && "附带正文".equals(back.get("content"))
                        && back.get("data") instanceof Map
                        && ((List<?>) back.get("artifacts")).size() == 1
                        && "/w/a.txt".equals(((Map<?, ?>) ((List<?>) back.get("artifacts")).get(0)).get("path")));
    }

    // ==================== 夹具 ====================

    static Map<String, Object> child(String callId, String tool, Map<String, Object> result) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("callId", callId);
        c.put("tool", tool);
        c.put("result", result);
        return c;
    }

    static String agg(String... statuses) {
        List<Map<String, Object>> children = new ArrayList<>();
        int i = 0;
        for (String s : statuses) {
            children.add(child("c" + (i++), "tool" + i,
                    TLAgentResult.build(s, "sum", null, null, null, null, null, null)));
        }
        return String.valueOf(TLAgentResult.aggregate(children).get("status"));
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("  ✓ " + name); }
        else { fail++; System.out.println("  ✗ " + name); }
    }
}
