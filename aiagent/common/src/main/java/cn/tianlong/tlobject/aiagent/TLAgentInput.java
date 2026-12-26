package cn.tianlong.tlobject.aiagent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent 标准输入信封（与 {@link TLAgentResult} 对称）：task（指令）+ content/data/artifacts
 * （上游载荷，原样传递）+ meta。
 *
 * <p>人 → 对话 Agent：入口层把用户文本、上传附件、会话信息确定性归一化为本结构；
 * Agent → Agent：框架把工具入参/上游结果载荷包成本结构，不经过上层 LLM 重抄。
 * 字段语义对齐 A2A Message（text/data/file parts + messageId/contextId/metadata），
 * 提供 {@link #toA2aMessageMap}/{@link #fromA2aMessageMap} 纯函数映射。</p>
 */
public final class TLAgentInput implements TLAiAgentParamString {

    private TLAgentInput() {}

    public static final String SCHEMA_VERSION = "1";

    public static final String F_SCHEMA_VERSION = "schemaVersion";
    public static final String F_TASK = "task";
    public static final String F_CONTENT = "content";
    public static final String F_DATA = "data";
    public static final String F_ARTIFACTS = "artifacts";
    public static final String F_META = "meta";

    public static final String M_FROM = "from";
    public static final String M_FROM_AGENT = "fromAgent";
    public static final String M_USERID = "userId";
    public static final String M_SESSIONID = "sessionId";
    public static final String M_ROUNDID = "roundId";
    public static final String M_TASKID = "taskId";

    public static final String FROM_USER = "user";
    public static final String FROM_AGENT = "agent";

    /** 输入附件默认 op（区别于结果产物的 created/deleted）。 */
    public static final String OP_INPUT = "input";

    public static Map<String, Object> build(String task, String content, Object data,
                                            List<Map<String, Object>> artifacts,
                                            Map<String, Object> meta) {
        Map<String, Object> in = new LinkedHashMap<>();
        in.put(F_SCHEMA_VERSION, SCHEMA_VERSION);
        in.put(F_TASK, task == null ? "" : task);
        if (content != null && !content.isEmpty()) in.put(F_CONTENT, content);
        if (data instanceof Map) in.put(F_DATA, data);
        in.put(F_ARTIFACTS, artifacts == null ? new ArrayList<>() : new ArrayList<>(artifacts));
        in.put(F_META, meta == null ? new LinkedHashMap<>() : new LinkedHashMap<>(meta));
        return in;
    }

    /** 人输入归一化：用户文本 → task；附件路径列表 → artifacts；会话上下文 → meta。 */
    public static Map<String, Object> fromUser(String task, List<String> artifactPaths,
                                               String userId, String sessionId, String roundId) {
        List<Map<String, Object>> arts = new ArrayList<>();
        if (artifactPaths != null) {
            for (String p : artifactPaths) {
                if (p == null || p.isEmpty()) continue;
                Map<String, Object> a = TLAgentResult.artifact(p, OP_INPUT);
                a.put(TLAgentResult.A_OP, OP_INPUT);
                arts.add(a);
            }
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put(M_FROM, FROM_USER);
        if (userId != null && !userId.isEmpty()) meta.put(M_USERID, userId);
        if (sessionId != null && !sessionId.isEmpty()) meta.put(M_SESSIONID, sessionId);
        if (roundId != null && !roundId.isEmpty()) meta.put(M_ROUNDID, roundId);
        return build(task, null, null, arts, meta);
    }

    /** 旧 userMessage 自动归一化（兼容旧调用方：不改变模型看到的文本）。 */
    public static Map<String, Object> fromLegacy(String userMessage, String userId,
                                                 String sessionId, String roundId) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put(M_FROM, FROM_USER);
        if (userId != null && !userId.isEmpty()) meta.put(M_USERID, userId);
        if (sessionId != null && !sessionId.isEmpty()) meta.put(M_SESSIONID, sessionId);
        if (roundId != null && !roundId.isEmpty()) meta.put(M_ROUNDID, roundId);
        return build(userMessage, null, null, null, meta);
    }

    /** 校验；errors 非空时收集原因。 */
    public static boolean validate(Map<String, Object> env, List<String> errors) {
        if (env == null) {
            addError(errors, "agentInput is null");
            return false;
        }
        boolean ok = true;
        Object sv = env.get(F_SCHEMA_VERSION);
        if (sv != null && !(sv instanceof String)) {
            ok = false;
            addError(errors, "invalid schemaVersion");
        }
        Object task = env.get(F_TASK);
        if (!(task instanceof String) || ((String) task).trim().isEmpty()) {
            ok = false;
            addError(errors, "missing/invalid task (non-empty string required)");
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
        if (env.containsKey(F_ARTIFACTS) && env.get(F_ARTIFACTS) != null
                && !(env.get(F_ARTIFACTS) instanceof List)) {
            ok = false;
            addError(errors, "invalid artifacts (must be array)");
        } else if (env.get(F_ARTIFACTS) instanceof List) {
            for (Object o : (List<?>) env.get(F_ARTIFACTS)) {
                if (!(o instanceof Map)) {
                    ok = false;
                    addError(errors, "invalid artifacts item (must be object)");
                    break;
                }
            }
        }
        if (env.containsKey(F_META) && env.get(F_META) != null
                && !(env.get(F_META) instanceof Map)) {
            ok = false;
            addError(errors, "invalid meta (must be object)");
        }
        return ok;
    }

    /** 规范化副本：补齐 schemaVersion / artifacts / meta，不改入参；校验错误写入 errors。 */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> normalize(Map<String, Object> raw, List<String> errors) {
        if (raw == null) {
            addError(errors, "agentInput is null");
            return null;
        }
        Map<String, Object> env = new LinkedHashMap<>(raw);
        if (!env.containsKey(F_SCHEMA_VERSION) || env.get(F_SCHEMA_VERSION) == null)
            env.put(F_SCHEMA_VERSION, SCHEMA_VERSION);
        if (env.get(F_ARTIFACTS) == null) env.put(F_ARTIFACTS, new ArrayList<>());
        if (env.get(F_META) == null) env.put(F_META, new LinkedHashMap<>());
        if (!validate(env, errors)) return null;
        // artifacts 规范化：保证每项有 name/path/kind/op（缺省从 path 派生）
        List<Map<String, Object>> normArts = new ArrayList<>();
        for (Object o : (List<?>) env.get(F_ARTIFACTS)) {
            Map<String, Object> a = new LinkedHashMap<>((Map<String, Object>) o);
            String path = a.get(TLAgentResult.A_PATH) == null ? "" : String.valueOf(a.get(TLAgentResult.A_PATH));
            if (!a.containsKey(TLAgentResult.A_NAME))
                a.put(TLAgentResult.A_NAME, TLAgentResult.artifact(path, OP_INPUT).get(TLAgentResult.A_NAME));
            if (!a.containsKey(TLAgentResult.A_PATH)) a.put(TLAgentResult.A_PATH, path);
            if (!a.containsKey(TLAgentResult.A_KIND)) a.put(TLAgentResult.A_KIND, "file");
            if (!a.containsKey(TLAgentResult.A_OP)) a.put(TLAgentResult.A_OP, OP_INPUT);
            normArts.add(a);
        }
        env.put(F_ARTIFACTS, normArts);
        return env;
    }

    /**
     * 渲染给 LLM 的确定性文本：task 作为指令；content/data/artifacts 分区呈现。
     * 仅用于「有结构化输入信封」的路径；旧 userMessage 路径不改文本保持兼容。
     */
    public static String renderForPrompt(Map<String, Object> env) {
        if (env == null) return "";
        String task = TLAgentResult.str(env.get(F_TASK));
        StringBuilder sb = new StringBuilder(task);
        String content = TLAgentResult.strOrNull(env.get(F_CONTENT));
        if (content != null) {
            sb.append("\n\n【输入内容】\n").append(content);
        }
        Map<String, Object> data = TLAgentResult.asMap(env.get(F_DATA));
        if (data != null && !data.isEmpty()) {
            sb.append("\n\n【结构化输入】\n").append(TLAgentResult.toJson(data));
        }
        List<?> arts = TLAgentResult.asList(env.get(F_ARTIFACTS));
        if (arts != null && !arts.isEmpty()) {
            sb.append("\n\n【输入文件】");
            for (Object o : arts) {
                Map<String, Object> a = TLAgentResult.asMap(o);
                if (a == null) continue;
                sb.append("\n- ").append(TLAgentResult.str(a.get(TLAgentResult.A_NAME)));
                String path = TLAgentResult.str(a.get(TLAgentResult.A_PATH));
                if (!path.isEmpty()) sb.append("（").append(path).append("）");
            }
        }
        return sb.toString();
    }

    // ======================== A2A Message 映射 ========================

    @SuppressWarnings("unchecked")
    public static Map<String, Object> toA2aMessageMap(Map<String, Object> env) {
        if (env == null) return null;
        Map<String, Object> meta = TLAgentResult.asMap(env.get(F_META));
        if (meta == null) meta = new LinkedHashMap<>();
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("role", "user");
        msg.put("messageId", TLAgentResult.str(meta.get(M_TASKID)));
        msg.put("contextId", TLAgentResult.str(meta.get(M_SESSIONID)));
        List<Map<String, Object>> parts = new ArrayList<>();
        Map<String, Object> tp = new LinkedHashMap<>();
        tp.put("kind", "text");
        tp.put("text", TLAgentResult.str(env.get(F_TASK)));
        parts.add(tp);
        String content = TLAgentResult.strOrNull(env.get(F_CONTENT));
        if (content != null) {
            Map<String, Object> cp = new LinkedHashMap<>();
            cp.put("kind", "text");
            cp.put("text", content);
            parts.add(cp);
        }
        if (env.get(F_DATA) instanceof Map) {
            Map<String, Object> dp = new LinkedHashMap<>();
            dp.put("kind", "data");
            dp.put("data", env.get(F_DATA));
            parts.add(dp);
        }
        if (env.get(F_ARTIFACTS) instanceof List) {
            for (Object o : (List<?>) env.get(F_ARTIFACTS)) {
                Map<String, Object> am = TLAgentResult.asMap(o);
                if (am == null) continue;
                Map<String, Object> file = new LinkedHashMap<>();
                file.put("name", TLAgentResult.str(am.get(TLAgentResult.A_NAME)));
                file.put("uri", TLAgentResult.str(am.get(TLAgentResult.A_PATH)));
                if (am.get(TLAgentResult.A_MIMETYPE) != null)
                    file.put("mimeType", am.get(TLAgentResult.A_MIMETYPE));
                Map<String, Object> fp = new LinkedHashMap<>();
                fp.put("kind", "file");
                fp.put("file", file);
                parts.add(fp);
            }
        }
        msg.put("parts", parts);
        msg.put("metadata", new LinkedHashMap<>(meta));
        return msg;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> fromA2aMessageMap(Map<String, Object> msg) {
        if (msg == null) return null;
        String task = null;
        StringBuilder content = new StringBuilder();
        Object data = null;
        List<Map<String, Object>> artifacts = new ArrayList<>();
        if (msg.get("parts") instanceof List) {
            for (Object po : (List<?>) msg.get("parts")) {
                Map<String, Object> part = TLAgentResult.asMap(po);
                if (part == null) continue;
                String kind = TLAgentResult.str(part.get("kind"));
                if ("text".equals(kind)) {
                    String text = TLAgentResult.str(part.get("text"));
                    if (task == null) task = text;
                    else {
                        if (content.length() > 0) content.append("\n");
                        content.append(text);
                    }
                } else if ("data".equals(kind)) {
                    data = part.get("data");
                } else if ("file".equals(kind)) {
                    Map<String, Object> file = TLAgentResult.asMap(part.get("file"));
                    if (file != null) {
                        String uri = TLAgentResult.str(file.get("uri"));
                        Map<String, Object> a = TLAgentResult.artifact(uri, OP_INPUT);
                        if (file.get("name") != null) a.put(TLAgentResult.A_NAME, file.get("name"));
                        if (file.get("mimeType") != null) a.put(TLAgentResult.A_MIMETYPE, file.get("mimeType"));
                        artifacts.add(a);
                    }
                }
            }
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        Map<String, Object> mmeta = TLAgentResult.asMap(msg.get("metadata"));
        if (mmeta != null) meta.putAll(mmeta);
        if (!meta.containsKey(M_TASKID) && msg.get("messageId") != null)
            meta.put(M_TASKID, msg.get("messageId"));
        if (!meta.containsKey(M_SESSIONID) && msg.get("contextId") != null)
            meta.put(M_SESSIONID, msg.get("contextId"));
        if (!meta.containsKey(M_FROM)) meta.put(M_FROM, FROM_USER);
        return build(task == null ? "" : task,
                content.length() > 0 ? content.toString() : null,
                data, artifacts, meta);
    }

    private static void addError(List<String> errors, String msg) {
        if (errors != null) errors.add(msg);
    }
}
