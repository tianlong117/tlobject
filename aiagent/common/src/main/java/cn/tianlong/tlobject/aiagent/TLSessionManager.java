package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.*;

/**
 * 文件版会话管理器——JSONL 文件存储。
 *
 * @author tianlong
 * @date 2026/8/2
 */
public class TLSessionManager extends TLBaseSessionManager {

    /** 存储根路径 */
    protected String sessionStorePath = "./data/";

    public TLSessionManager() { super(); }
    public TLSessionManager(String name) { super(name); }
    public TLSessionManager(String name, TLObjectFactory modulefactory) { super(name, modulefactory); }

    @Override
    protected void setModuleParams() {
        super.setModuleParams();
        if (params != null) {
            if (params.get("enableCheckpoint") != null)
                enableCheckpoint = Boolean.parseBoolean(params.get("enableCheckpoint"));
            if (params.get("sessionStorePath") != null) {
                sessionStorePath = params.get("sessionStorePath");
                if (!sessionStorePath.endsWith("/")) sessionStorePath += "/";
            }
        }
    }

    // ======================== 实现抽象方法 ========================

    /** 2026-12-31 审计 M5：文件版会话是否存在按会话文件判定（写回已删会话防复活用） */
    @Override
    protected Boolean sessionExistsOf(String sessionId, String userId) {
        if (sessionId == null || sessionId.isEmpty()) return false;
        return !findSessionFiles(getSessionStorePath(userId), sessionId).isEmpty();
    }

    /**
     * 每个会话文件当前已写入的行数。文件版是只追加不覆盖的，
     * 原来每次都 {@code Files.lines(file).count()} 全文件扫描来算 roundSeq，
     * 而一轮对话会发 8 次左右 sessionUpdated —— n 轮就是 O(n²) 次行读取，
     * 且那个 Stream 没有关闭，等于每次调用泄漏一个文件句柄。
     */
    private final java.util.concurrent.ConcurrentHashMap<String, Integer> roundSeqCounters =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 文件 → (roundId → 该轮已有的 roundSeq)（2026-12-31 审计1231-4 S1）：同一 roundId 的
     * last-wins 重写必须沿用原序号（resume/断点收尾不能把旧轮挪到末尾），与 DB 版
     * resolveRoundSeq 同契约。首次见到文件时随行数扫描一起构建，之后随写入维护。
     */
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.Map<String, Integer>> roundSeqByRoundId =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 会话文件级锁：roundSeq 读-改-写 + 追加落盘必须串行，否则并发会写出重复 roundSeq */
    private final java.util.concurrent.ConcurrentHashMap<String, Object> fileLocks =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 锁/计数缓存 key 的规范路径（H-35；异常回退绝对路径） */
    private static String canonicalKey(java.io.File f) {
        try { return f.getCanonicalPath(); } catch (Exception e) { return f.getAbsolutePath(); }
    }

    private Object lockOf(String key) {
        return fileLocks.computeIfAbsent(key, k -> new Object());
    }

    @Override
    protected void storeRound(Map<String, Object> roundData) {
        storeRoundChecked(roundData);
    }

    /** H-30：返回真实写入结果（异常返回 false），供 doSessionUpdated/chatFinished 等失败作答 */
    @Override
    protected boolean storeRoundChecked(Map<String, Object> roundData) {
        if (!enableCheckpoint) return true;
        try {
            String sessionId = (String) roundData.getOrDefault("sessionId", "");
            String userId = (String) roundData.getOrDefault("userId", "");
            String agentName = (String) roundData.getOrDefault("agentName", "");
            java.io.File dir = new java.io.File(getSessionStorePath(userId));
            if (!dir.exists()) dir.mkdirs();

            // 同 sessionId 只保留一个会话文件：换 Agent 继续同一会话时追加到已有文件，
            // 不再按 agentName 拆出第二个文件（历史多文件由 load/delete 合并处理）
            java.util.List<java.io.File> existingFiles = findSessionFiles(dir.getPath(), sessionId);
            java.io.File file = existingFiles.isEmpty()
                    ? new java.io.File(dir, sessionFileName(agentName, sessionId))
                    : existingFiles.get(existingFiles.size() - 1);
            // H-35：锁/计数缓存 key 用规范路径（同文件的不同写法/相对路径不会生成两把锁）
            String counterKey = canonicalKey(file);
            // 首次见到该文件时才扫一次（进程重启后重新计数），之后走内存计数。
            // 读计数→写计数→追加落盘必须在同一把文件锁内：并发时两个线程会读到同一个
            // lineCount，都写 lineCount+1，产生重复 roundSeq（恢复时消息顺序错乱）。
            synchronized (lockOf(counterKey)) {
                Integer lineCount = roundSeqCounters.get(counterKey);
                java.util.Map<String, Integer> seqByRound = roundSeqByRoundId.get(counterKey);
                if (lineCount == null) {
                    // 文件扫描放 computeIfAbsent 外：CHM 的 mapping 函数在 bin 锁内执行，
                    // 首次全文件读会阻塞同桶其他 key（历史文件大时写会话抖动）
                    int n = 0;
                    java.util.Map<String, Integer> scanned = new java.util.HashMap<>();
                    if (file.exists()) {
                        try (java.util.stream.Stream<String> lines = java.nio.file.Files.lines(file.toPath())) {
                            java.util.Iterator<String> it = lines.iterator();
                            while (it.hasNext()) {
                                String ln = it.next();
                                if (ln.trim().isEmpty()) continue;
                                n++;
                                // 顺带建 roundId→roundSeq 表（失败行忽略）：重写旧轮时要沿用原序号
                                try {
                                    com.google.gson.JsonObject obj =
                                            gson.fromJson(ln, com.google.gson.JsonObject.class);
                                    if (obj == null) continue;
                                    String rid = getStr(obj, "roundId");
                                    if (rid != null && !rid.isEmpty() && obj.has("roundSeq")
                                            && !obj.get("roundSeq").isJsonNull()) {
                                        scanned.put(rid, getInt(obj, "roundSeq"));
                                    }
                                } catch (Exception ignored) { }
                            }
                        } catch (Exception ignored) {
                        }
                    }
                    Integer prev = roundSeqCounters.putIfAbsent(counterKey, n);
                    lineCount = prev != null ? prev : n;
                    roundSeqByRoundId.putIfAbsent(counterKey, scanned);
                    seqByRound = roundSeqByRoundId.get(counterKey);
                }
                String rid = roundData.get("roundId") != null ? String.valueOf(roundData.get("roundId")) : "";
                // 显式带 roundSeq 的调用（discardPendingRound 重存已有轮）必须保留原值；不带时
                // 2026-12-31 审计1231-4 S1：同一 roundId 的 last-wins 重写沿用该轮原序号（旧实现
                // 用 lineCount+1 分配新最大序号 → resume/断点收尾把旧轮挪到末尾，历史顺序错乱），
                // 只有新 roundId 才分配 lineCount+1。
                if (!roundData.containsKey("roundSeq")) {
                    Integer existing = !rid.isEmpty() && seqByRound != null ? seqByRound.get(rid) : null;
                    roundData.put("roundSeq", existing != null ? existing : lineCount + 1);
                }
                if (!rid.isEmpty() && seqByRound != null && roundData.get("roundSeq") instanceof Number) {
                    seqByRound.put(rid, ((Number) roundData.get("roundSeq")).intValue());
                }
                roundSeqCounters.put(counterKey, lineCount + 1);
                roundData.put("timestamp", System.currentTimeMillis());

                String json = gson.toJson(roundData);
                java.nio.file.Files.write(file.toPath(), (json + "\n").getBytes("UTF-8"),
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            }
            return true;
        } catch (Exception e) {
            putLog("storeRound failed: " + e.toString(), cn.tianlong.tlobject.modules.LogLevel.WARN);
            return false;
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    protected java.util.List<java.util.Map<String, Object>> loadRoundData(String sessionId, String userId) {
        java.util.List<java.util.Map<String, Object>> rounds = new java.util.ArrayList<>();
        try {
            // 同 sessionId 若有多个 Agent 前缀文件（历史数据），按修改时间从旧到新合并读取，
            // 保证同 roundId last-wins 取最新文件里的行，也不丢另一 Agent 写入的轮次
            java.util.List<java.io.File> files = findSessionFiles(getSessionStorePath(userId), sessionId);
            if (files.isEmpty()) return rounds;
            for (java.io.File file : files) {
                if (!file.exists()) continue;
                java.util.List<String> lines = java.nio.file.Files.readAllLines(file.toPath(), java.nio.charset.StandardCharsets.UTF_8);
                for (String line : lines) {
                if (line.trim().isEmpty()) continue;
                com.google.gson.JsonObject obj = gson.fromJson(line, com.google.gson.JsonObject.class);
                java.util.Map<String, Object> map = new java.util.LinkedHashMap<>();
                for (String key : obj.keySet()) {
                    com.google.gson.JsonElement el = obj.get(key);
                    if (el.isJsonPrimitive()) {
                        com.google.gson.JsonPrimitive p = el.getAsJsonPrimitive();
                        if (p.isString()) map.put(key, p.getAsString());
                        else if (p.isNumber()) map.put(key, p.getAsDouble());
                        else if (p.isBoolean()) map.put(key, p.getAsBoolean());
                    } else if (el.isJsonArray() && "messages".equals(key)) {
                        // 反序列化 messages
                        List<TLConversationHistory> msgs = new ArrayList<>();
                        for (com.google.gson.JsonElement me : el.getAsJsonArray()) {
                            msgs.add(gson.fromJson(me, TLConversationHistory.class));
                        }
                        map.put(key, msgs);
                    } else if (el.isJsonObject()) {
                        if ("pendingToolCall".equals(key)) {
                            map.put(key, gson.fromJson(el, TLToolCall.class));
                        } else {
                            map.put(key, gson.fromJson(el, Map.class));
                        }
                    }
                }
                // 确保 roundSeq 是 Integer
                if (map.containsKey("roundSeq") && map.get("roundSeq") instanceof Double) {
                    map.put("roundSeq", ((Double) map.get("roundSeq")).intValue());
                }
                rounds.add(map);
                }
            }
        } catch (Exception e) {
            putLog("loadRoundData failed: " + e.toString(), cn.tianlong.tlobject.modules.LogLevel.WARN);
        }
        return rounds;
    }

    @Override
    @SuppressWarnings("unchecked")
    protected java.util.Map<String, Object> findLatestMeta(String userId) {
        try {
            java.io.File dir = new java.io.File(getSessionStorePath(userId));
            if (!dir.exists() || !dir.isDirectory()) return null;
            java.io.File[] files = dir.listFiles((d, n) -> n.endsWith(".json"));
            if (files == null || files.length == 0) return null;

            java.io.File latest = files[0];
            for (java.io.File f : files) {
                if (f.lastModified() > latest.lastModified()) latest = f;
            }

            TLMsg meta = readLastLineMeta(latest);
            if (meta == null) return null;
            java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
            String sid = meta.getStringParam("sessionId", "");
            result.put("sessionId", sid);
            result.put("state", meta.getStringParam("state", ""));
            result.put("agentName", meta.getStringParam("agentName", ""));
            result.put("userMessage", meta.getStringParam("userMessage", ""));
            result.put("title", loadTitles(userId).getOrDefault(sid, ""));
            result.put("roundSeq", meta.getIntParam("roundSeq", 0));
            result.put("savedAt", latest.lastModified());
            result.put("count", meta.getIntParam("count", 0));
            return result;
        } catch (Exception e) { return null; }
    }

    @Override
    @SuppressWarnings("unchecked")
    protected java.util.Map<String, Object> findIncompleteMeta(String userId, String sessionId) {
        return findIncompleteMeta(userId, sessionId, null);
    }

    /**
     * 带排除集合的未完成断点查找（全局探测：跳过正在本进程运行的会话——运行中轮次的
     * checkpoint 快照不是意外中断断点）。显式 sessionId 查询不受 exclude 影响。
     */
    @Override
    @SuppressWarnings("unchecked")
    protected java.util.Map<String, Object> findIncompleteMeta(String userId, String sessionId,
                                                               java.util.Set<String> excludeSessionIds) {
        try {
            java.io.File dir = new java.io.File(getSessionStorePath(userId));
            if (!dir.exists() || !dir.isDirectory()) return null;
            java.io.File[] files = dir.listFiles((d, n) -> n.endsWith(".json"));
            if (files == null || files.length == 0) return null;

            // 可选按会话限定（断点弹框的"放弃该操作"路径按 sessionId 精确定位）：
            // 匹配该 sessionId 的全部 Agent 前缀文件（历史可能有多文件），而不是任意取一个
            String sidFilter = (sessionId != null && !sessionId.isEmpty())
                    ? sanitizePathSegment(sessionId) : null;
            boolean applyExclude = sidFilter == null && excludeSessionIds != null && !excludeSessionIds.isEmpty();

            // 两类候选同时扫描：
            //  a) 开态待批轮（pending_approval 黏住语义）：文件内按 roundId last-wins 后仍为 pending_approval 的最大 roundSeq——
            //     待批是开态，直到被 resume 收尾；其后任何新轮次写入（后台任务注入/其他写入）都不得把断点藏起来
            //  b) 末行 checkpoint/pending_approval（意外中断断点）兜底
            // 两类各取"最近活跃文件"（断点会话不一定是最新会话——断点后用户可能又聊过其他会话）
            java.io.File bestPendingFile = null;
            java.util.Map<String, Object> bestPendingRound = null;
            java.io.File best = null;
            TLMsg bestMeta = null;
            for (java.io.File f : files) {
                // G-04：后缀匹配有歧义——显式按 sessionId 查时用 isSessionFileFor 精确核对
                if (sidFilter != null && !isSessionFileFor(f, sessionId)) continue;
                TLMsg meta = readLastLineMeta(f);
                String metaSid = meta == null ? "" : meta.getStringParam("sessionId", "");
                // 全局断点探测（未指定 sessionId）忽略内部派生业务会话（biz:*，如 dialogAgent 的子 Agent
                // aiagent_master）：子 Agent 的失败/待批由其父轮消费并收口，不是用户可恢复的断点；
                // 不过滤会在根会话正常完成后仍弹出隐藏子会话的假断点（显式按 sessionId 查不受限）。
                boolean skipInternal = sidFilter == null
                        && TLAiAgentParamString.isInternalSessionId(metaSid);
                java.util.Map<String, Object> pr = skipInternal ? null : findOpenPendingRound(f);
                if (pr != null && sidFilter == null
                        && TLAiAgentParamString.isInternalSessionId(
                                String.valueOf(pr.getOrDefault("sessionId", "")))) {
                    pr = null;
                }
                // 全局探测排除正在运行的会话（调用方确认 running 后传入；显式查询不受限）
                if (pr != null && applyExclude
                        && excludeSessionIds.contains(String.valueOf(pr.getOrDefault("sessionId", "")))) {
                    pr = null;
                }
                if (pr != null && (bestPendingFile == null || f.lastModified() > bestPendingFile.lastModified())) {
                    bestPendingFile = f;
                    bestPendingRound = pr;
                }
                if (meta == null || skipInternal) continue;
                String st = meta.getStringParam("state", "");
                boolean excluded = applyExclude && excludeSessionIds.contains(metaSid);
                if (!excluded && (SESSION_STATE_CHECKPOINT.equals(st) || SESSION_STATE_PENDING_APPROVAL.equals(st))) {
                    if (best == null || f.lastModified() > best.lastModified()) {
                        best = f;
                        bestMeta = meta;
                    }
                }
            }

            if (bestPendingRound != null) {
                java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
                String sid = String.valueOf(bestPendingRound.getOrDefault("sessionId", sessionId != null ? sessionId : ""));
                result.put("sessionId", sid);
                result.put("state", SESSION_STATE_PENDING_APPROVAL);
                result.put("agentName", bestPendingRound.getOrDefault("agentName", ""));
                result.put("userMessage", bestPendingRound.getOrDefault("userMessage", ""));
                result.put("title", loadTitles(userId).getOrDefault(sid, ""));
                result.put("roundSeq", bestPendingRound.getOrDefault("roundSeq", 0));
                result.put("savedAt", bestPendingFile.lastModified());
                Object aid = bestPendingRound.get(AI_P_APPROVAL_ID);
                if (aid != null && !String.valueOf(aid).isEmpty()) result.put(AI_P_APPROVAL_ID, String.valueOf(aid));
                return result;
            }
            if (best == null) return null;

            java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
            String sid = bestMeta.getStringParam("sessionId", "");
            result.put("sessionId", sid);
            result.put("state", bestMeta.getStringParam("state", ""));
            result.put("agentName", bestMeta.getStringParam("agentName", ""));
            result.put("userMessage", bestMeta.getStringParam("userMessage", ""));
            result.put("title", loadTitles(userId).getOrDefault(sid, ""));
            result.put("roundSeq", bestMeta.getIntParam("roundSeq", 0));
            result.put("savedAt", best.lastModified());
            result.put("count", bestMeta.getIntParam("count", 0));
            return result;
        } catch (Exception e) { return null; }
    }

    /** 文件里"开态待批轮"：按 roundId last-wins 后状态仍为 pending_approval，取 roundSeq 最大者；无则 null */
    private java.util.Map<String, Object> findOpenPendingRound(java.io.File f) {
        try {
            java.util.LinkedHashMap<String, java.util.Map<String, Object>> byRound = new java.util.LinkedHashMap<>();
            for (String line : java.nio.file.Files.readAllLines(f.toPath(), java.nio.charset.StandardCharsets.UTF_8)) {
                if (line.trim().isEmpty()) continue;
                com.google.gson.JsonObject obj = gson.fromJson(line, com.google.gson.JsonObject.class);
                if (obj == null) continue;
                java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
                for (String key : obj.keySet()) {
                    com.google.gson.JsonElement el = obj.get(key);
                    if (el != null && el.isJsonPrimitive()) m.put(key, el.getAsString());
                }
                byRound.put(String.valueOf(m.getOrDefault("roundId", "")), m);
            }
            java.util.Map<String, Object> best = null;
            int bestSeq = -1;
            for (java.util.Map<String, Object> r : byRound.values()) {
                if (!SESSION_STATE_PENDING_APPROVAL.equals(String.valueOf(r.get("state")))) continue;
                int seq = 0;
                try { seq = (int) Double.parseDouble(String.valueOf(r.getOrDefault("roundSeq", "0"))); } catch (Exception ignored) {}
                // 并列取迭代顺序更靠后的一条（文件物理序即写入序）
                if (seq >= bestSeq) { bestSeq = seq; best = r; }
            }
            if (best != null) best.put("roundSeq", bestSeq);   // 还原为 int，与旧路径 roundSeq 类型一致
            return best;
        } catch (Exception e) { return null; }
    }

    @Override
    protected boolean deleteSessionData(String sessionId, String userId) {
        boolean ok = true;
        try {
            // 删除该 sessionId 的全部 Agent 前缀文件（历史多文件不残留）；
            // 人类会话删除时级联删除内部派生业务会话 biz:<sid>
            java.util.List<String> targets = new java.util.ArrayList<>();
            targets.add(sessionId);
            if (sessionId != null && !sessionId.isEmpty() && !TLAiAgentParamString.isInternalSessionId(sessionId))
                targets.add(INTERNAL_SESSION_PREFIX + sessionId);
            for (String target : targets) {
                java.util.List<java.io.File> files =
                        findSessionFiles(getSessionStorePath(userId), target);
                for (java.io.File file : files) {
                    if (file != null && file.exists()) {
                        if (!file.delete()) {
                            ok = false;   // 删除失败不得让上层报"已删除"
                            putLog("会话文件删除失败: " + file.getAbsolutePath(),
                                    cn.tianlong.tlobject.modules.LogLevel.WARN);
                        }
                        // 同 sessionId 重建会话时不能沿用旧行数：计数残留会让 roundSeq 跳号，
                        // 且 map 永久持有已删文件路径（慢性泄漏）。fileLocks 不删——删除锁对象
                        // 会让正在持锁的线程失去互斥。
                        roundSeqCounters.remove(canonicalKey(file));
                        roundSeqByRoundId.remove(canonicalKey(file));
                    }
                }
            }
        } catch (Exception ignored) { ok = false; }
        // 顺带删标题/置顶：防 sidecar 留陈旧条目（会话 id 复用时会误显示旧标题/置顶）
        try {
            java.util.Map<String, String> titles = loadTitles(userId);
            if (titles.remove(sessionId) != null) saveTitles(userId, titles);
        } catch (Exception ignored) { ok = false; }
        try {
            java.util.Set<String> pins = loadPins(userId);
            if (pins.remove(sessionId)) savePins(userId, pins);
        } catch (Exception ignored) { ok = false; }
        return ok;
    }

    // ======================== 用户级清理（彻底删除用户） ========================

    @Override
    protected TLMsg doListUserSessionIds(TLMsg msg) {
        String userId = msg.getStringParam("userId", "");
        java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
        java.io.File dir = new java.io.File(getSessionStorePath(userId));
        java.io.File[] files = dir.listFiles((d, n) -> n.endsWith(".json"));
        if (files != null) {
            for (java.io.File f : files) {
                TLMsg meta = readLastLineMeta(f);
                String sid = meta == null ? "" : meta.getStringParam("sessionId", "");
                if (!sid.isEmpty()) ids.add(sid);
            }
        }
        return createMsg().setParam(RESULT, true)
                .setParam("sessionIds", new java.util.ArrayList<>(ids));
    }

    @Override
    protected synchronized TLMsg doPurgeUserSessions(TLMsg msg) {
        String userId = msg.getStringParam("userId", "");
        String dirPath = getSessionStorePath(userId);
        java.io.File dir = new java.io.File(dirPath);
        int sessions = 0;
        boolean ok = true;
        java.io.File[] files = dir.listFiles();
        if (files != null) {
            for (java.io.File f : files) {
                if (!f.isFile()) continue;
                String name = f.getName();
                boolean sessionFile = name.endsWith(".json");
                // M3-39：只删已知会话文件与 sidecar（.idx），不误删目录下其它运维/临时文件；
                // 残留的未知文件使目录删不掉 → ok=false 如实反映
                boolean sidecar = name.equals("_session_titles.idx") || name.equals("_session_pins.idx");
                if (!sessionFile && !sidecar) continue;
                if (sessionFile) sessions++;
                if (!f.delete()) {
                    ok = false;
                    putLog("会话文件删除失败: " + f.getAbsolutePath(), LogLevel.WARN, "purge");
                }
            }
        }
        try {
            if (dir.exists() && !dir.delete()) ok = false;   // 仅空目录；有子目录/残留文件会失败并在失败里体现
        } catch (Exception e) {
            ok = false;
        }
        // M3-38：清理缓存 key 用与写入同口径的规范路径（canonical），避免漏清
        String abs = canonicalKey(dir);
        roundSeqCounters.keySet().removeIf(k -> k.startsWith(abs));
        roundSeqByRoundId.keySet().removeIf(k -> k.startsWith(abs));
        fileLocks.keySet().removeIf(k -> k.startsWith(abs));
        return createMsg().setParam(RESULT, ok)
                .setParam("sessionsDeleted", sessions)
                .setParam("roundsDeleted", 0);
    }

    @Override
    @SuppressWarnings("unchecked")
    protected java.util.List<java.util.Map<String, Object>> listSessionsMeta(String userId) {
        java.util.List<java.util.Map<String, Object>> sessions = new java.util.ArrayList<>();
        try {
            java.io.File dir = new java.io.File(getSessionStorePath(userId));
            if (!dir.exists() || !dir.isDirectory()) return sessions;
            java.io.File[] files = dir.listFiles((d, n) -> n.endsWith(".json"));
            if (files == null) return sessions;

            java.util.Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            java.util.Map<String, String> titles = loadTitles(userId);   // 一次性读标题 sidecar
            java.util.Set<String> pins = loadPins(userId);               // 一次性读置顶 sidecar
            java.util.Set<String> seenSids = new java.util.HashSet<>();

            for (java.io.File f : files) {
                TLMsg meta = readLastLineMeta(f);
                if (meta == null) continue;
                String sid = meta.getStringParam("sessionId", "");
                // 内部派生业务会话不出现在用户会话列表
                if (TLAiAgentParamString.isInternalSessionId(sid)) continue;
                // 同 sessionId 多 Agent 前缀文件（历史数据）只列最新一个（files 已按 mtime 倒序）
                if (!sid.isEmpty() && !seenSids.add(sid)) continue;
                java.util.LinkedHashMap<String, Object> info = new java.util.LinkedHashMap<>();
                info.put("sessionId", sid);
                info.put("state", meta.getStringParam("state", ""));
                info.put("agentName", meta.getStringParam("agentName", ""));
                info.put("userMessage", meta.getStringParam("userMessage", ""));
                info.put("title", titles.getOrDefault(sid, ""));
                info.put("pinned", pins.contains(sid));
                info.put("savedAt", f.lastModified());
                info.put("count", meta.getIntParam("count", 0));
                sessions.add(info);
            }
        } catch (Exception e) { /* ignore */ }
        return sessions;
    }

    // ======================== 会话标题（sidecar 索引） ========================

    /**
     * 标题 sidecar：<user>/session_store/_session_titles.idx
     * 后缀必须不是 .json——会话扫描（findLatestMeta/findIncompleteMeta/listSessionsMeta）
     * 用 {@code n.endsWith(".json")} 过滤文件，.idx 不会被当成会话文件；
     * 临时文件 .idx.tmp 同理落不进列表。
     */
    private java.io.File titlesFile(String userId) {
        return new java.io.File(getSessionStorePath(userId), "_session_titles.idx");
    }

    /** 读该用户的 sid→title 表；文件不存在/损坏 → 空表（老会话自然无标题，无需迁移） */
    private java.util.Map<String, String> loadTitles(String userId) {
        java.util.Map<String, String> titles = new java.util.LinkedHashMap<>();
        try {
            java.io.File f = titlesFile(userId);
            if (!f.exists()) return titles;
            String json = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
            java.util.Map<String, String> m = gson.fromJson(json,
                    new com.google.gson.reflect.TypeToken<java.util.Map<String, String>>() {}.getType());
            if (m != null) titles.putAll(m);
        } catch (Exception e) {
            putLog("loadTitles failed: " + e, cn.tianlong.tlobject.modules.LogLevel.WARN);
        }
        return titles;
    }

    /** 原子写（tmp + ATOMIC_MOVE，不支持时退化为普通替换）；成功 true */
    private synchronized boolean saveTitles(String userId, java.util.Map<String, String> titles) {
        java.io.File f = titlesFile(userId);
        java.io.File dir = f.getParentFile();
        try {
            if (dir != null && !dir.exists()) dir.mkdirs();
            java.io.File tmp = new java.io.File(dir, f.getName() + ".tmp");
            java.nio.file.Files.write(tmp.toPath(),
                    gson.toJson(titles).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            try {
                java.nio.file.Files.move(tmp.toPath(), f.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception atomicFail) {
                java.nio.file.Files.move(tmp.toPath(), f.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (Exception e) {
            putLog("saveTitles failed: " + e, cn.tianlong.tlobject.modules.LogLevel.WARN);
            return false;
        }
    }

    /** 读-改-写整体加锁（与 saveTitles 同锁，可重入），防并行改名丢写 */
    @Override
    protected synchronized boolean setSessionTitle(String sessionId, String userId, String title, boolean onlyIfEmpty) {
        if (sessionId == null || sessionId.isEmpty()) return false;
        // 会话不存在不写（与 DB 版契约一致：不存在→updated=false；防 sidecar 留脏条目）
        if (findSessionFiles(getSessionStorePath(userId), sessionId).isEmpty()) return false;
        java.util.Map<String, String> titles = loadTitles(userId);
        String cur = titles.get(sessionId);
        if (onlyIfEmpty && cur != null && !cur.isEmpty()) return false;
        titles.put(sessionId, title != null ? title : "");
        return saveTitles(userId, titles);
    }

    // ======================== 会话置顶（sidecar 索引） ========================

    /** 置顶 sidecar：{user}/session_store/_session_pins.idx（JSON 字符串数组；.idx 不会被会话扫描当成会话文件）。 */
    private java.io.File pinsFile(String userId) {
        return new java.io.File(getSessionStorePath(userId), "_session_pins.idx");
    }

    private java.util.Set<String> loadPins(String userId) {
        java.util.Set<String> pins = new java.util.LinkedHashSet<>();
        try {
            java.io.File f = pinsFile(userId);
            if (!f.exists()) return pins;
            String json = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
            java.util.List<String> list = gson.fromJson(json,
                    new com.google.gson.reflect.TypeToken<java.util.List<String>>() {}.getType());
            if (list != null)
                for (String s : list)
                    if (s != null && !s.trim().isEmpty()) pins.add(s);
        } catch (Exception e) {
            putLog("loadPins failed: " + e, cn.tianlong.tlobject.modules.LogLevel.WARN);
        }
        return pins;
    }

    private synchronized boolean savePins(String userId, java.util.Set<String> pins) {
        java.io.File f = pinsFile(userId);
        java.io.File dir = f.getParentFile();
        try {
            if (dir != null && !dir.exists()) dir.mkdirs();
            java.io.File tmp = new java.io.File(dir, f.getName() + ".tmp");
            java.nio.file.Files.write(tmp.toPath(),
                    gson.toJson(pins).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            try {
                java.nio.file.Files.move(tmp.toPath(), f.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception atomicFail) {
                java.nio.file.Files.move(tmp.toPath(), f.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (Exception e) {
            putLog("savePins failed: " + e, cn.tianlong.tlobject.modules.LogLevel.WARN);
            return false;
        }
    }

    @Override
    protected synchronized boolean setSessionPinned(String sessionId, String userId, boolean pinned) {
        if (sessionId == null || sessionId.isEmpty()) return false;
        if (findSessionFiles(getSessionStorePath(userId), sessionId).isEmpty()) return false;
        java.util.Set<String> pins = loadPins(userId);
        boolean changed = pinned ? pins.add(sessionId) : pins.remove(sessionId);
        if (!changed) return true;
        return savePins(userId, pins);
    }

    // ======================== 文件特有工具方法 ========================

    private String getSessionStorePath(String userId) {
        String uid = (userId != null && !userId.isEmpty()) ? sanitizePathSegment(userId) : "default";
        return sessionStorePath + uid + "/session_store/";
    }

    private static String sanitizePathSegment(String name) {
        // userId 会作为 session_store 的目录段：统一走 TLPathSafety（"." / ".." 不能上跳）
        return TLPathSafety.safeSegment(name, "default");
    }

    private static String sessionFileName(String agentName, String sessionId) {
        String agent = (agentName != null && !agentName.isEmpty()) ? sanitizePathSegment(agentName) : "agent";
        String sid = sanitizePathSegment(sessionId != null ? sessionId : "unknown");
        return agent + "_" + sid + ".json";
    }

    /** 同 sessionId 的全部会话文件：Agent 前缀匹配 + 旧版无前缀文件；按修改时间从旧到新排序 */
    private java.util.List<java.io.File> findSessionFiles(String dir, String sessionId) {
        java.util.List<java.io.File> out = new java.util.ArrayList<>();
        java.io.File d = new java.io.File(dir);
        if (!d.exists() || !d.isDirectory()) return out;
        String sid = sanitizePathSegment(sessionId != null ? sessionId : "unknown");
        java.io.File[] files = d.listFiles((dn, n) -> n.endsWith("_" + sid + ".json"));
        if (files != null) {
            java.util.Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            for (java.io.File f : files) {
                // G-04：后缀匹配有歧义（agent_A_B.json 同时匹配 sid=A_B 与 sid=B）——
                // 必须再核对文件内 meta.sessionId 精确相等才认领
                if (isSessionFileFor(f, sessionId)) out.add(f);
            }
        }
        java.io.File legacy = new java.io.File(d, sid + ".json");
        if (legacy.exists() && !out.contains(legacy)) out.add(legacy);
        return out;
    }

    /** 文件是否属于指定 sessionId（G-04）：文件名后缀候选 + 文件内 meta.sessionId 精确相等 */
    private boolean isSessionFileFor(java.io.File f, String rawSessionId) {
        if (f == null) return false;
        String sid = sanitizePathSegment(rawSessionId != null ? rawSessionId : "unknown");
        String fn = f.getName();
        boolean nameMatch = fn.equals(sid + ".json") || fn.endsWith("_" + sid + ".json");
        if (!nameMatch) return false;
        TLMsg meta = readLastLineMeta(f);
        if (meta == null) return false;   // 空文件/损坏：无法确认归属，不认领
        String metaSid = meta.getStringParam("sessionId", "");
        if (metaSid == null || metaSid.isEmpty()) return true;   // 旧格式缺 sessionId：按文件名认
        return metaSid.equals(rawSessionId);
    }

    private TLMsg readLastLineMeta(java.io.File file) {
        if (file == null || !file.exists()) return null;
        try {
            String lastLine = null;
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(file), "UTF-8"))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.trim().isEmpty()) lastLine = line;
                }
            }
            if (lastLine == null) return null;
            com.google.gson.JsonObject obj = gson.fromJson(lastLine, com.google.gson.JsonObject.class);
            if (obj == null) return null;
            TLMsg result = new TLMsg();
            // 旧格式/半截写入可能缺字段：直接 get(...).getAsString() 会 NPE，
            // 被 catch 吞掉后该会话会在列表/断点查找里静默消失。
            result.setParam("sessionId", getStr(obj, "sessionId"));
            result.setParam("state", getStr(obj, "state"));
            result.setParam("agentName", getStr(obj, "agentName"));
            result.setParam("userMessage", getStr(obj, "userMessage"));
            result.setParam("roundSeq", getInt(obj, "roundSeq"));
            if (obj.has("messages") && obj.get("messages").isJsonArray())
                result.setParam("count", obj.getAsJsonArray("messages").size());
            return result;
        } catch (Exception e) { return null; }
    }

    private static String getStr(com.google.gson.JsonObject obj, String key) {
        if (obj == null || !obj.has(key)) return "";
        com.google.gson.JsonElement el = obj.get(key);
        return (el == null || el.isJsonNull()) ? "" : el.getAsString();
    }

    private static int getInt(com.google.gson.JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return 0;
        try { return obj.get(key).getAsInt(); } catch (Exception e) { return 0; }
    }
}
