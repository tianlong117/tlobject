package cn.tianlong.tlobject.aiagent;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Agent 标准结果信封（统一结果契约）：schemaVersion / status / summary / content / data /
 * artifacts / error / meta / children。
 *
 * <p>所有 Agent 边界（主控、子 Agent、Agent 组、工作流）返回的结果都用这个结构；
 * 字段语义对齐 A2A 的 Task/Artifact（status.state ↔ status、text/data/file parts ↔
 * content/data/artifacts、metadata ↔ meta），并提供 {@link #toA2aTaskMap}/{@link #fromA2aTaskMap}
 * 纯函数映射，为以后 A2A 远端直连留适配层（本期不实现传输）。</p>
 *
 * <p>Status 词表对齐 A2A TaskState：completed / input-required / rejected / canceled /
 * failed，另扩展 partial / pending-approval / timeout / skipped。</p>
 *
 * <p>本类只做无副作用的组装、校验、序列化与聚合（{@link #aggregate}），不依赖
 * TLAiAgent 实例状态。</p>
 */
public final class TLAgentResult implements TLAiAgentParamString {

    private TLAgentResult() {}

    // ======================== 字段名 ========================
    public static final String SCHEMA_VERSION = "1";
    public static final String F_SCHEMA_VERSION = "schemaVersion";
    public static final String F_STATUS = "status";
    public static final String F_SUMMARY = "summary";
    public static final String F_CONTENT = "content";
    public static final String F_DATA = "data";
    public static final String F_ARTIFACTS = "artifacts";
    public static final String F_ERROR = "error";
    public static final String F_META = "meta";
    public static final String F_CHILDREN = "children";

    // artifact 字段
    public static final String A_NAME = "name";
    public static final String A_PATH = "path";
    public static final String A_KIND = "kind";
    public static final String A_OP = "op";
    public static final String A_MIMETYPE = "mimeType";
    public static final String A_SIZE = "size";
    public static final String OP_CREATED = "created";
    public static final String OP_DELETED = "deleted";

    // error 字段
    public static final String E_CODE = "code";
    public static final String E_MESSAGE = "message";
    public static final String E_RETRYABLE = "retryable";

    // ======================== status 词表 ========================
    public static final String STATUS_COMPLETED = "completed";
    public static final String STATUS_PARTIAL = "partial";
    public static final String STATUS_INPUT_REQUIRED = "input-required";
    public static final String STATUS_PENDING_APPROVAL = "pending-approval";
    public static final String STATUS_REJECTED = "rejected";
    public static final String STATUS_CANCELED = "canceled";
    public static final String STATUS_TIMEOUT = "timeout";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_SKIPPED = "skipped";

    public static final Set<String> STATUSES = Collections.unmodifiableSet(
            new LinkedHashSet<>(Arrays.asList(STATUS_COMPLETED, STATUS_PARTIAL,
                    STATUS_INPUT_REQUIRED, STATUS_PENDING_APPROVAL, STATUS_REJECTED,
                    STATUS_CANCELED, STATUS_TIMEOUT, STATUS_FAILED, STATUS_SKIPPED)));

    // ======================== 通用错误码 ========================
    public static final String ERR_PARTIAL_FAILURE = "partial_failure";
    public static final String ERR_ALL_FAILED = "all_failed";
    public static final String ERR_TIMEOUT = "timeout";
    public static final String ERR_MAX_ITERATIONS = "max_iterations";
    public static final String ERR_NO_PROGRESS = "no_progress";
    public static final String ERR_REJECTED = "rejected";
    public static final String ERR_PENDING_APPROVAL = "pending_approval";
    public static final String ERR_ABORTED = "aborted";
    public static final String ERR_SUBMIT_RESULT_MISSING = ERRORCODE_SUBMIT_RESULT_MISSING;
    public static final String ERR_SUBMIT_RESULT_INVALID = ERRORCODE_SUBMIT_RESULT_INVALID;
    public static final String ERR_INVALID_AGENT_RESULT = ERRORCODE_INVALID_AGENT_RESULT;
    public static final String ERR_INVALID_AGENT_INPUT = ERRORCODE_INVALID_AGENT_INPUT;

    // 大小上限（超出截断，避免信封膨胀拖垮上下文）
    public static final int MAX_SUMMARY_CHARS = 2000;
    public static final int MAX_CONTENT_CHARS = 20000;

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Type MAP_TYPE = new TypeToken<LinkedHashMap<String, Object>>() {}.getType();

    // ======================== 组装 ========================

    /**
     * 组装标准信封。status 不在词表内按 failed 处理；summary 超长截断；
     * 可选字段（content/data/error/children）为空时不写入。
     */
    public static Map<String, Object> build(String status, String summary, String content, Object data,
                                            List<Map<String, Object>> artifacts,
                                            Map<String, Object> error,
                                            Map<String, Object> meta,
                                            List<Map<String, Object>> children) {
        Map<String, Object> env = new LinkedHashMap<>();
        env.put(F_SCHEMA_VERSION, SCHEMA_VERSION);
        String st = status != null && STATUSES.contains(status) ? status : STATUS_FAILED;
        env.put(F_STATUS, st);
        String sum = summary != null ? summary : "";
        if (sum.isEmpty() && content != null) sum = content;
        env.put(F_SUMMARY, truncate(sum, MAX_SUMMARY_CHARS));
        if (content != null && !content.isEmpty()) {
            env.put(F_CONTENT, truncate(content, MAX_CONTENT_CHARS));
        }
        if (data instanceof Map) env.put(F_DATA, data);
        env.put(F_ARTIFACTS, artifacts == null ? new ArrayList<>() : new ArrayList<>(artifacts));
        if (error != null && !error.isEmpty()) env.put(F_ERROR, error);
        env.put(F_META, meta == null ? new LinkedHashMap<>() : new LinkedHashMap<>(meta));
        if (children != null && !children.isEmpty()) env.put(F_CHILDREN, new ArrayList<>(children));
        return env;
    }

    public static Map<String, Object> error(String code, String message, boolean retryable) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put(E_CODE, code == null ? "" : code);
        e.put(E_MESSAGE, message == null ? "" : message);
        e.put(E_RETRYABLE, retryable);
        return e;
    }

    public static Map<String, Object> artifact(String path, String op) {
        Map<String, Object> a = new LinkedHashMap<>();
        String p = path == null ? "" : path;
        a.put(A_NAME, baseName(p));
        a.put(A_PATH, p);
        a.put(A_KIND, "file");
        a.put(A_OP, op == null || op.isEmpty() ? OP_CREATED : op);
        return a;
    }

    public static List<Map<String, Object>> artifactsFromFiles(List<String> files,
                                                               List<String> deletedFiles) {
        // 按路径去重；同一路径同时出现在 files 与 deletedFiles 时 deleted 覆盖（最终状态）
        LinkedHashMap<String, Map<String, Object>> byPath = new LinkedHashMap<>();
        if (files != null) {
            for (String f : files) {
                if (f == null || f.isEmpty()) continue;
                byPath.putIfAbsent(f, artifact(f, OP_CREATED));
            }
        }
        if (deletedFiles != null) {
            for (String f : deletedFiles) {
                if (f == null || f.isEmpty()) continue;
                byPath.put(f, artifact(f, OP_DELETED));
            }
        }
        return new ArrayList<>(byPath.values());
    }

    // ======================== TurnOutcome 映射 ========================

    public static String statusOfOutcome(TurnOutcome outcome) {
        if (outcome instanceof TurnOutcome.Completed || outcome instanceof TurnOutcome.DirectAnswer)
            return STATUS_COMPLETED;
        if (outcome instanceof TurnOutcome.Clarified) return STATUS_INPUT_REQUIRED;
        if (outcome instanceof TurnOutcome.PendingApproval) return STATUS_PENDING_APPROVAL;
        if (outcome instanceof TurnOutcome.Rejected) return STATUS_REJECTED;
        if (outcome instanceof TurnOutcome.Aborted) return STATUS_CANCELED;
        if (outcome instanceof TurnOutcome.Timeout) return STATUS_TIMEOUT;
        if (outcome instanceof TurnOutcome.Failed) return STATUS_FAILED;
        if (outcome instanceof TurnOutcome.Truncated || outcome instanceof TurnOutcome.NoProgress)
            return STATUS_PARTIAL;
        if (outcome instanceof TurnOutcome.EarlyReturn e)
            return e.asFinal() ? STATUS_COMPLETED : STATUS_FAILED;
        // M3-77：未知/未来新增的 outcome 兜底按失败（旧实现兜底 completed——失败方向不安全）
        return STATUS_FAILED;
    }

    public static String errorCodeOfOutcome(TurnOutcome outcome) {
        if (outcome instanceof TurnOutcome.Failed f)
            return nonEmpty(f.errorCode(), ERRORCODE_AGENT);
        if (outcome instanceof TurnOutcome.Aborted a)
            return nonEmpty(a.reason(), ERR_ABORTED);
        if (outcome instanceof TurnOutcome.Timeout) return ERR_TIMEOUT;
        if (outcome instanceof TurnOutcome.Truncated) return ERR_MAX_ITERATIONS;
        if (outcome instanceof TurnOutcome.NoProgress) return ERR_NO_PROGRESS;
        if (outcome instanceof TurnOutcome.Rejected) return ERR_REJECTED;
        if (outcome instanceof TurnOutcome.PendingApproval) return ERR_PENDING_APPROVAL;
        if (outcome instanceof TurnOutcome.EarlyReturn e)
            return e.asFinal() ? "" : "early_return";
        return "";
    }

    private static Map<String, Object> errorOfOutcome(TurnOutcome outcome, String response) {
        String code = errorCodeOfOutcome(outcome);
        if (code.isEmpty()) return null;
        String msg;
        if (outcome instanceof TurnOutcome.Failed f) msg = f.error();
        else if (outcome instanceof TurnOutcome.Rejected r)
            msg = nonEmpty(r.reason(), response);
        else if (outcome instanceof TurnOutcome.Aborted a)
            msg = nonEmpty(response, a.reason());
        else msg = response != null && !response.isEmpty() ? response : code;
        boolean retryable = outcome instanceof TurnOutcome.Timeout;
        return error(code, msg, retryable);
    }

    /**
     * 由一轮终态 + 提交载荷（submit_result，可为 null）+ 文件报告组装信封。
     * 业务 Agent 的 summary/content/data 优先取 submit 载荷；无载荷（optional/reply 模式
     * 或失败/中止轮）由响应文本回退。
     */
    public static Map<String, Object> buildForTurn(TurnOutcome outcome, String response,
                                                   Map<String, Object> submitPayload,
                                                   List<String> files, List<String> deletedFiles,
                                                   Map<String, Object> meta) {
        String status = statusOfOutcome(outcome);
        Map<String, Object> error = errorOfOutcome(outcome, response);
        String summary;
        String content = null;
        Object data = null;
        boolean failedish = STATUS_FAILED.equals(status) || STATUS_CANCELED.equals(status)
                || STATUS_TIMEOUT.equals(status) || STATUS_REJECTED.equals(status)
                || STATUS_PENDING_APPROVAL.equals(status);
        if (submitPayload != null) {
            summary = str(submitPayload.get("summary"));
            content = strOrNull(submitPayload.get("content"));
            data = submitPayload.get("data");
        } else {
            summary = response == null ? "" : response;
            content = failedish ? null : response;
        }
        if ((summary == null || summary.isEmpty()) && content != null) summary = content;
        if ((summary == null || summary.isEmpty()) && response != null) summary = response;
        List<Map<String, Object>> artifacts = artifactsFromFiles(files, deletedFiles);
        return build(status, summary, content, data, artifacts, error, meta, null);
    }

    /** 复制信封并挂 children（多子结果聚合）。 */
    public static Map<String, Object> withChildren(Map<String, Object> env,
                                                   List<Map<String, Object>> children) {
        Map<String, Object> out = env == null ? build(STATUS_COMPLETED, "", null, null,
                null, null, null, null) : new LinkedHashMap<>(env);
        if (children != null && !children.isEmpty()) out.put(F_CHILDREN, new ArrayList<>(children));
        return out;
    }

    // ======================== 校验 ========================

    public static boolean validate(Map<String, Object> env) {
        return validate(env, null);
    }

    /** 校验标准信封；errors 非空时收集原因。 */
    public static boolean validate(Map<String, Object> env, List<String> errors) {
        if (env == null) {
            addError(errors, "envelope is null");
            return false;
        }
        boolean ok = true;
        Object sv = env.get(F_SCHEMA_VERSION);
        if (!(sv instanceof String) || ((String) sv).isEmpty()) {
            ok = false;
            addError(errors, "missing/invalid schemaVersion");
        }
        Object st = env.get(F_STATUS);
        if (!(st instanceof String) || !STATUSES.contains(st)) {
            ok = false;
            addError(errors, "missing/invalid status: " + st);
        }
        Object su = env.get(F_SUMMARY);
        if (!(su instanceof String)) {
            ok = false;
            addError(errors, "missing/invalid summary");
        }
        if (env.containsKey(F_CONTENT) && env.get(F_CONTENT) != null
                && !(env.get(F_CONTENT) instanceof String)) {
            ok = false;
            addError(errors, "invalid content (must be string)");
        }
        if (env.containsKey(F_DATA) && env.get(F_DATA) != null
                && !(env.get(F_DATA) instanceof Map)) {
            ok = false;
            addError(errors, "invalid data (must be object)");
        }
        if (!(env.get(F_ARTIFACTS) instanceof List)) {
            ok = false;
            addError(errors, "missing/invalid artifacts (must be array)");
        }
        if (env.containsKey(F_ERROR) && env.get(F_ERROR) != null
                && !(env.get(F_ERROR) instanceof Map)) {
            ok = false;
            addError(errors, "invalid error (must be object)");
        }
        if (!(env.get(F_META) instanceof Map)) {
            ok = false;
            addError(errors, "missing/invalid meta (must be object)");
        }
        if (env.containsKey(F_CHILDREN) && env.get(F_CHILDREN) != null
                && !(env.get(F_CHILDREN) instanceof List)) {
            ok = false;
            addError(errors, "invalid children (must be array)");
        }
        return ok;
    }

    // ======================== LLM 视图 / 序列化 ========================

    /** 给上层 LLM 的工具结果视图：去掉 meta 里的耗时/token 等噪音，保留结果语义字段。 */
    public static Map<String, Object> toLlmView(Map<String, Object> env) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (env == null) return out;
        String[] keep = {F_SCHEMA_VERSION, F_STATUS, F_SUMMARY, F_CONTENT, F_DATA,
                F_ARTIFACTS, F_ERROR, F_CHILDREN};
        for (String k : keep) {
            if (env.containsKey(k) && env.get(k) != null) out.put(k, env.get(k));
        }
        return out;
    }

    public static String toJson(Object obj) {
        return GSON.toJson(obj);
    }

    /** 解析 JSON 对象为 Map；非对象/解析失败返回 null。 */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseJsonMap(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        try {
            Object o = GSON.fromJson(json, MAP_TYPE);
            return o instanceof Map ? (Map<String, Object>) o : null;
        } catch (Exception e) {
            return null;
        }
    }

    // ======================== 多子结果聚合 ========================

    /**
     * 多个子 Agent 信封 → 一个标准聚合信封。
     *
     * <p>每个 child entry：{callId, tool, result: 子信封}。status 按确定性规则聚合：
     * 任一 pending-approval → pending-approval；任一 input-required → input-required；
     * 全 skipped → skipped；全 completed → completed；至少一个成功（completed/partial）
     * 且存在失败类 → partial；全 canceled/rejected/timeout → 对应状态；其余 → failed。
     * summary 由框架确定性生成（不经过 LLM）；children 原文保留。</p>
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> aggregate(List<Map<String, Object>> childEntries) {
        List<Map<String, Object>> children = new ArrayList<>();
        List<String> statuses = new ArrayList<>();
        List<Map<String, Object>> artifacts = new ArrayList<>();
        Set<String> artifactKeys = new LinkedHashSet<>();
        Map<String, Integer> counts = new LinkedHashMap<>();
        StringBuilder lines = new StringBuilder();
        long durationSum = 0;
        boolean hasDuration = false;
        long tokensTotal = 0;
        boolean hasTokens = false;

        if (childEntries != null) {
            for (Map<String, Object> raw : childEntries) {
                if (raw == null) continue;
                Map<String, Object> entry = new LinkedHashMap<>();
                Map<String, Object> result = asMap(raw.get("result"));
                if (result == null && raw.containsKey(F_STATUS)) {
                    // 容忍直接传子信封
                    result = raw;
                    entry.put("callId", str(raw.get("callId")));
                    entry.put("tool", toolOfEnvelope(raw));
                } else {
                    entry.put("callId", str(raw.get("callId")));
                    entry.put("tool", str(raw.get("tool")));
                }
                entry.put("result", result);
                children.add(entry);
                String st = result == null ? STATUS_FAILED : str(result.get(F_STATUS));
                if (!STATUSES.contains(st)) st = STATUS_FAILED;
                statuses.add(st);
                counts.merge(st, 1, Integer::sum);
                String tool = str(entry.get("tool"));
                String sum = result == null ? "" : str(result.get(F_SUMMARY));
                lines.append("\n- ").append(tool.isEmpty() ? "child" : tool)
                        .append(" [").append(st).append("]: ")
                        .append(truncate(sum.replace("\n", " "), 200));
                if (result != null) {
                    Object arts = result.get(F_ARTIFACTS);
                    if (arts instanceof List) {
                        for (Object ao : (List<?>) arts) {
                            if (!(ao instanceof Map)) continue;
                            Map<String, Object> am = (Map<String, Object>) ao;
                            String key = str(am.get(A_PATH)) + "|" + str(am.get(A_OP));
                            if (artifactKeys.add(key)) artifacts.add(am);
                        }
                    }
                    Map<String, Object> cm = asMap(result.get(F_META));
                    if (cm != null) {
                        Object d = cm.get("durationMs");
                        if (d instanceof Number) {
                            durationSum += ((Number) d).longValue();
                            hasDuration = true;
                        }
                        Map<String, Object> tk = asMap(cm.get("tokens"));
                        if (tk != null && tk.get("total") instanceof Number) {
                            tokensTotal += ((Number) tk.get("total")).longValue();
                            hasTokens = true;
                        }
                    }
                }
            }
        }

        String status = aggregateStatus(statuses);
        StringBuilder countsText = new StringBuilder();
        int countIdx = 0;
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            if (countIdx++ > 0) countsText.append(", ");
            countsText.append(e.getKey()).append(" ").append(e.getValue());
        }
        String summary = "子任务 " + statuses.size() + " 个"
                + (countsText.length() > 0 ? "（" + countsText + "）" : "")
                + (lines.length() > 0 ? lines.toString() : "");

        Map<String, Object> error = null;
        String msg = summary;
        if (STATUS_PARTIAL.equals(status)) error = error(ERR_PARTIAL_FAILURE, msg, false);
        else if (STATUS_FAILED.equals(status)) error = error(ERR_ALL_FAILED, msg, false);
        else if (STATUS_TIMEOUT.equals(status)) error = error(ERR_TIMEOUT, msg, true);
        else if (STATUS_REJECTED.equals(status)) error = error(ERR_REJECTED, msg, false);
        else if (STATUS_CANCELED.equals(status)) error = error(ERR_ABORTED, msg, false);

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("aggregated", true);
        meta.put("childCount", statuses.size());
        if (hasDuration) meta.put("durationMs", durationSum);
        if (hasTokens) {
            Map<String, Object> tk = new LinkedHashMap<>();
            tk.put("total", tokensTotal);
            meta.put("tokens", tk);
        }
        return build(status, summary, null, null, artifacts, error, meta, children);
    }

    private static String aggregateStatus(List<String> statuses) {
        if (statuses.isEmpty()) return STATUS_COMPLETED;
        boolean allSkipped = true, allCompleted = true, anySuccess = false;
        boolean allCanceled = true, allRejected = true, allTimeout = true;
        for (String s : statuses) {
            if (!STATUS_SKIPPED.equals(s)) allSkipped = false;
            if (!STATUS_COMPLETED.equals(s)) allCompleted = false;
            if (STATUS_COMPLETED.equals(s) || STATUS_PARTIAL.equals(s)) anySuccess = true;
            if (!STATUS_CANCELED.equals(s)) allCanceled = false;
            if (!STATUS_REJECTED.equals(s)) allRejected = false;
            if (!STATUS_TIMEOUT.equals(s)) allTimeout = false;
        }
        if (statuses.contains(STATUS_PENDING_APPROVAL)) return STATUS_PENDING_APPROVAL;
        if (statuses.contains(STATUS_INPUT_REQUIRED)) return STATUS_INPUT_REQUIRED;
        if (allSkipped) return STATUS_SKIPPED;
        if (allCompleted) return STATUS_COMPLETED;
        if (anySuccess) return STATUS_PARTIAL;
        if (allCanceled) return STATUS_CANCELED;
        if (allRejected) return STATUS_REJECTED;
        if (allTimeout) return STATUS_TIMEOUT;
        return STATUS_FAILED;
    }

    private static String toolOfEnvelope(Map<String, Object> env) {
        Map<String, Object> meta = asMap(env.get(F_META));
        return meta == null ? "" : str(meta.get("agent"));
    }

    // ======================== A2A Task 映射（预留适配层） ========================

    /**
     * 信封 → A2A Task 形状（Map，纯函数）：taskId=roundId、contextId=sessionId、
     * status.state=status、status.message=summary、artifacts=summary/content/data/file parts、
     * metadata=meta（error/children/schemaVersion 放 metadata.envelopeExtension 以保往返）。
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> toA2aTaskMap(Map<String, Object> env) {
        if (env == null) return null;
        Map<String, Object> meta = asMap(env.get(F_META));
        if (meta == null) meta = new LinkedHashMap<>();
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("id", str(meta.get("roundId")));
        task.put("contextId", str(meta.get("sessionId")));
        String summary = str(env.get(F_SUMMARY));

        Map<String, Object> status = new LinkedHashMap<>();
        status.put("state", str(env.get(F_STATUS)));
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "agent");
        List<Map<String, Object>> msgParts = new ArrayList<>();
        msgParts.add(textPart(summary));
        message.put("parts", msgParts);
        status.put("message", message);
        task.put("status", status);

        List<Map<String, Object>> artifacts = new ArrayList<>();
        artifacts.add(a2aArtifact("summary", "summary", textPart(summary), null));
        String content = strOrNull(env.get(F_CONTENT));
        if (content != null && !content.isEmpty()) {
            artifacts.add(a2aArtifact("content", "content", textPart(content), null));
        }
        if (env.get(F_DATA) instanceof Map) {
            Map<String, Object> dp = new LinkedHashMap<>();
            dp.put("kind", "data");
            dp.put("data", env.get(F_DATA));
            artifacts.add(a2aArtifact("data", "data", dp, null));
        }
        Object arts = env.get(F_ARTIFACTS);
        if (arts instanceof List) {
            int i = 0;
            for (Object o : (List<?>) arts) {
                if (!(o instanceof Map)) continue;
                Map<String, Object> am = (Map<String, Object>) o;
                Map<String, Object> file = new LinkedHashMap<>();
                file.put("name", str(am.get(A_NAME)));
                file.put("uri", str(am.get(A_PATH)));
                if (am.get(A_MIMETYPE) != null) file.put("mimeType", am.get(A_MIMETYPE));
                Map<String, Object> fp = new LinkedHashMap<>();
                fp.put("kind", "file");
                fp.put("file", file);
                Map<String, Object> ameta = new LinkedHashMap<>();
                ameta.put(A_OP, nonEmpty(str(am.get(A_OP)), OP_CREATED));
                artifacts.add(a2aArtifact("file-" + (i++), str(am.get(A_NAME)), fp, ameta));
            }
        }
        task.put("artifacts", artifacts);

        Map<String, Object> tmeta = new LinkedHashMap<>(meta);
        Map<String, Object> ext = new LinkedHashMap<>();
        ext.put(F_SCHEMA_VERSION, env.get(F_SCHEMA_VERSION));
        if (env.get(F_ERROR) != null) ext.put(F_ERROR, env.get(F_ERROR));
        if (env.get(F_CHILDREN) != null) ext.put(F_CHILDREN, env.get(F_CHILDREN));
        tmeta.put("envelopeExtension", ext);
        task.put("metadata", tmeta);
        return task;
    }

    /** A2A Task 形状（Map）→ 标准信封。 */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> fromA2aTaskMap(Map<String, Object> task) {
        if (task == null) return null;
        Map<String, Object> statusObj = asMap(task.get("status"));
        String status = statusObj == null ? STATUS_FAILED : str(statusObj.get("state"));
        String summary = "";
        Map<String, Object> msg = statusObj == null ? null : asMap(statusObj.get("message"));
        if (msg != null && msg.get("parts") instanceof List) {
            for (Object po : (List<?>) msg.get("parts")) {
                Map<String, Object> part = asMap(po);
                if (part != null && "text".equals(part.get("kind"))) {
                    summary = str(part.get("text"));
                    break;
                }
            }
        }
        String content = null;
        Object data = null;
        List<Map<String, Object>> artifacts = new ArrayList<>();
        if (task.get("artifacts") instanceof List) {
            for (Object ao : (List<?>) task.get("artifacts")) {
                Map<String, Object> art = asMap(ao);
                if (art == null || !(art.get("parts") instanceof List)) continue;
                String artId = str(art.get("artifactId"));
                Map<String, Object> ameta = asMap(art.get("metadata"));
                Object first = ((List<?>) art.get("parts")).isEmpty()
                        ? null : ((List<?>) art.get("parts")).get(0);
                Map<String, Object> part = asMap(first);
                if (part == null) continue;
                String kind = str(part.get("kind"));
                if ("text".equals(kind)) {
                    if ("content".equals(artId)) content = str(part.get("text"));
                    else if ("summary".equals(artId) && summary.isEmpty())
                        summary = str(part.get("text"));
                } else if ("data".equals(kind)) {
                    data = part.get("data");
                } else if ("file".equals(kind)) {
                    Map<String, Object> file = asMap(part.get("file"));
                    if (file != null) {
                        Map<String, Object> a = new LinkedHashMap<>();
                        a.put(A_NAME, nonEmpty(str(file.get("name")), str(art.get("name"))));
                        a.put(A_PATH, str(file.get("uri")));
                        a.put(A_KIND, "file");
                        a.put(A_OP, ameta == null ? OP_CREATED
                                : nonEmpty(str(ameta.get(A_OP)), OP_CREATED));
                        if (file.get("mimeType") != null) a.put(A_MIMETYPE, file.get("mimeType"));
                        artifacts.add(a);
                    }
                }
            }
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        Map<String, Object> tmeta = asMap(task.get("metadata"));
        Map<String, Object> ext = null;
        if (tmeta != null) {
            meta.putAll(tmeta);
            ext = asMap(meta.remove("envelopeExtension"));
        }
        String schemaVersion = ext == null ? SCHEMA_VERSION : str(ext.get(F_SCHEMA_VERSION));
        Map<String, Object> error = ext == null ? null : asMap(ext.get(F_ERROR));
        List<Map<String, Object>> children = null;
        if (ext != null && ext.get(F_CHILDREN) instanceof List)
            children = (List<Map<String, Object>>) ext.get(F_CHILDREN);
        Map<String, Object> env = build(status, summary, content, data, artifacts, error, meta, children);
        if (schemaVersion != null && !schemaVersion.isEmpty())
            env.put(F_SCHEMA_VERSION, schemaVersion);
        return env;
    }

    private static Map<String, Object> a2aArtifact(String id, String name,
                                                   Map<String, Object> part,
                                                   Map<String, Object> metadata) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("artifactId", id);
        a.put("name", name == null ? "" : name);
        List<Map<String, Object>> parts = new ArrayList<>();
        parts.add(part);
        a.put("parts", parts);
        if (metadata != null && !metadata.isEmpty()) a.put("metadata", metadata);
        return a;
    }

    private static Map<String, Object> textPart(String text) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("kind", "text");
        p.put("text", text == null ? "" : text);
        return p;
    }

    // ======================== 小工具 ========================

    private static void addError(List<String> errors, String msg) {
        if (errors != null) errors.add(msg);
    }

    private static String baseName(String path) {
        if (path == null) return "";
        String p = path.replace('\\', '/');
        int i = p.lastIndexOf('/');
        return i >= 0 && i + 1 < p.length() ? p.substring(i + 1) : p;
    }

    public static String truncate(String s, int max) {
        if (s == null) return "";
        if (max <= 0 || s.length() <= max) return s;
        return s.substring(0, max) + "…（已截断）";
    }

    public static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    public static String strOrNull(Object o) {
        if (o == null) return null;
        String s = String.valueOf(o);
        return s.isEmpty() ? null : s;
    }

    public static String nonEmpty(String v, String def) {
        return v == null || v.isEmpty() ? def : v;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    public static List<?> asList(Object o) {
        return o instanceof List ? (List<?>) o : null;
    }
}
