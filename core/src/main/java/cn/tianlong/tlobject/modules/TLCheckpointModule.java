package cn.tianlong.tlobject.modules;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.utils.TLMsgUtils;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static cn.tianlong.tlobject.base.TLParamString.*;

/**
 * 断点续传模块。利用 beforeMsgTable/afterMsgTable 机制，
 * 在消息处理前后自动保存/清除断点，实现框架级的 WAL（Write-Ahead Log）。
 *
 * <p>原理:
 * <pre>
 *   beforeMsgTable: saveCheckpoint(moduleName, msg)  → 写入断点文件
 *   action:         业务方法执行
 *   nextMsg:        nextMsg 链执行
 *   afterMsgTable:  clearAndForward(moduleName, msg) → 无 nextMsg 则清除，有则断点前移
 * </pre>
 *
 * <p>使用方式（模块 XML 配置，无需修改 Java 代码）:
 * <pre>
 * &lt;beforeMsgTable&gt;
 *     &lt;action value="*"&gt;
 *         &lt;msg action="saveCheckpoint" destination="checkpoint"/&gt;
 *     &lt;/action&gt;
 * &lt;/beforeMsgTable&gt;
 * &lt;afterMsgTable&gt;
 *     &lt;action value="*"&gt;
 *         &lt;msg action="clearAndForward" destination="checkpoint"/&gt;
 *     &lt;/action&gt;
 * &lt;/afterMsgTable&gt;
 * &lt;startMsg&gt;
 *     &lt;msg action="restoreCheckpoint" destination="checkpoint"/&gt;
 * &lt;/startMsg&gt;
 * </pre>
 *
 * <p>配置参数（&lt;params&gt; 段的条目以标签名为参数名，不是 &lt;param name="..."&gt; 写法）:
 * <pre>
 * &lt;checkpointDir value="data/checkpoint/"/&gt;
 * &lt;shutdownWaitMs value="30000"/&gt;  关闭时等待在途断点收尾的上限
 * </pre>
 *
 * @author tianlong
 */
public class TLCheckpointModule extends TLBaseModule {

    private String checkpointDir;
    /** 在途断点数（save 与 clear 的差值）。用计数而非 bool，避免多会话并发时 clear 提前放行关闭 */
    private final AtomicInteger pendingCheckpoints = new AtomicInteger();
    private long maxShutdownWaitMs = 30000L;
    private final ConcurrentHashMap<String, Object> moduleLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> seqCounters = new ConcurrentHashMap<>();
    /** 每模块在途断点数（诊断/关闭等待用） */
    private final ConcurrentHashMap<String, AtomicInteger> modulePending = new ConcurrentHashMap<>();
    /** 以（模块名 + 消息对象身份）记录已成功落盘的断点，避免 save 失败仍被 clear 扣减计数 */
    private final Map<CheckpointKey, CheckpointEntry> inFlight = Collections.synchronizedMap(new HashMap<>());
    /** 每条在途消息独立的断点文件序号：文件名按时间+序号排序，恢复时按序重放 */
    private final AtomicLong fileSeq = new AtomicLong();
    /** 恢复重放时告诉 saveCheckpoint 复用原断点文件（避免删除后重存窗口丢消息/重复文件） */
    private static final String CHECKPOINT_RESTORE_FILE = "__tlCheckpointRestoreFile";
    /** 在途断点键：模块名 + 消息对象身份（同一消息可能被多个模块处理，不能只按身份） */
    private static final class CheckpointKey {
        final String moduleName;
        final TLMsg msg;
        CheckpointKey(String moduleName, TLMsg msg) {
            this.moduleName = moduleName;
            this.msg = msg;
        }
        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof CheckpointKey)) return false;
            CheckpointKey k = (CheckpointKey) o;
            return msg == k.msg && java.util.Objects.equals(moduleName, k.moduleName);
        }
        @Override public int hashCode() {
            return System.identityHashCode(msg) * 31 + (moduleName == null ? 0 : moduleName.hashCode());
        }
    }
    /** 在途断点条目：一条消息对应一个独立文件 */
    private static final class CheckpointEntry {
        final String moduleName;
        final File file;
        /** 同一消息嵌套触发的 save 深度：深度归零时才删除断点文件 */
        int depth;
        CheckpointEntry(String moduleName, File file) {
            this.moduleName = moduleName;
            this.file = file;
            this.depth = 1;
        }
    }

    public TLCheckpointModule() {
        super();
    }

    public TLCheckpointModule(String name) {
        super(name);
    }

    public TLCheckpointModule(String name, TLObjectFactory moduleFactory) {
        super(name, moduleFactory);
    }

    @Override
    protected TLBaseModule init() {
        if (params != null && params.get(CHECKPOINT_P_DIR) != null) {
            checkpointDir = params.get(CHECKPOINT_P_DIR);
        } else {
            checkpointDir = "data/checkpoint/";
        }
        if (params != null && params.get("shutdownWaitMs") != null) {
            try {
                maxShutdownWaitMs = Long.parseLong(params.get("shutdownWaitMs").trim());
            } catch (NumberFormatException e) {
                putLog("shutdownWaitMs 配置非法，使用默认值 " + maxShutdownWaitMs, LogLevel.WARN, "init");
            }
        }
        File dir = new File(checkpointDir);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        // 扫描已有历史文件，恢复 seq 计数器
        initSeqCounters();
        return this;
    }

    /**
     * 关闭前等待在途断点收尾，但有上限。
     * <p>
     * 基类 destroy 会 {@code while(!shutdownable) sleep(1000)} 无限等待；若 after 钩子
     * 因 {@code MODULE_DONEXTMSG=false} / Error 级异常被跳过，标志会永久为 false，
     * 整个应用无法优雅关闭。超时后放行（断点文件保留，下次启动按断点恢复）。
     */
    @Override
    protected TLMsg destroy(Object fromWho, TLMsg msg) {
        long deadline = System.currentTimeMillis() + maxShutdownWaitMs;
        while (pendingCheckpoints.get() > 0 && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        int left = pendingCheckpoints.get();
        if (left > 0) {
            putLog("shutdown 时仍有 " + left + " 个未收尾断点，超过 " + maxShutdownWaitMs
                    + "ms，放行关闭（下次启动将按断点文件恢复）", LogLevel.WARN, "destroy");
        }
        shutdownable = true;
        return super.destroy(fromWho, msg);
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = null;
        switch (msg.getAction()) {
            case CHECKPOINT_SAVE:
                returnMsg = saveCheckpoint(fromWho, msg);
                break;
            case CHECKPOINT_CLEARANDFORWARD:
                returnMsg = clearAndForward(fromWho, msg);
                break;
            case CHECKPOINT_RESTORE:
                returnMsg = restoreCheckpoint(fromWho, msg);
                break;
            case CHECKPOINT_GETHISTORY:
                returnMsg = getHistory(fromWho, msg);
                break;
            case CHECKPOINT_GETGLOBALHISTORY:
                returnMsg = getGlobalHistory(fromWho, msg);
                break;
            default:
        }
        return returnMsg;
    }

    /**
     * beforeMsgTable 调用：保存断点（WAL）。
     * 将调用模块的当前 msg（含 nextMsg 链）序列化到文件。
     * <p>
     * 调用模块名从 {@code msg.getPrevious()} 获取（由 putMsg 自动设置）。
     * 原始 msg 从 {@code msg.getSystemParam(DOWITHMSG)} 获取（由 doMsgList 注入）。
     */
    public TLMsg saveCheckpoint(Object fromWho, TLMsg msg) {
        String moduleName = msg.getPrevious();
        if (moduleName == null) {
            return createMsg();
        }
        TLMsg originalMsg = (TLMsg) msg.getSystemParam(DOWITHMSG);
        if (originalMsg != null) {
            // 恢复重放的消息复用原断点文件（相对 checkpointDir 的路径，仅内部设置）
            Object reuseObj = originalMsg.getAndRemoveSystemParam(CHECKPOINT_RESTORE_FILE);
            File reuseFile = reuseObj instanceof String ? resolveCheckpointFile((String) reuseObj) : null;
            // 写盘 + 登记必须在同一把模块锁内原子完成：否则另一条消息的 clear 看不到本次登记，
            // 可能把刚写入的文件删掉/误判模块无在途断点
            synchronized (getLock(moduleName)) {
                CheckpointKey key = new CheckpointKey(moduleName, originalMsg);
                CheckpointEntry existing = inFlight.get(key);
                File target;
                if (existing != null) {
                    // 同一模块对同一条消息重复保存（嵌套钩子等再次触发 before 钩子）：
                    // 复用原断点文件覆盖写，不新建文件、不重复计数；否则旧文件会成为孤儿断点，
                    // 下次启动被重复恢复、pending 计数也永远收不回来
                    target = existing.file;
                } else if (reuseFile != null) {
                    target = reuseFile;
                } else {
                    File moduleDir = getModuleCheckpointDir(moduleName);
                    if (!moduleDir.isDirectory() && !moduleDir.mkdirs()) {
                        putLog("saveCheckpoint failed for " + moduleName + ": cannot create dir "
                                + moduleDir.getPath(), LogLevel.ERROR, "saveCheckpoint");
                        return checkpointWriteFailed(moduleName);
                    }
                    String fileName = String.format(Locale.ROOT, "%013d-%06d.json",
                            System.currentTimeMillis(), fileSeq.incrementAndGet());
                    target = new File(moduleDir, fileName);
                }
                String json;
                try {
                    json = TLMsgUtils.msgToJson(originalMsg);
                } catch (Throwable e) {
                    json = null;
                    putLog("saveCheckpoint serialize failed for " + moduleName + ": " + e,
                            LogLevel.ERROR, "saveCheckpoint");
                }
                if (json == null) {
                    return checkpointWriteFailed(moduleName);
                }
                if (!writeCheckpointFile(moduleName, target, json)) {
                    // 写盘失败必须阻断业务（WAL 未落盘不能继续执行），不能返回普通消息放行
                    return checkpointWriteFailed(moduleName);
                }
                if (existing == null) {
                    inFlight.put(key, new CheckpointEntry(moduleName, target));
                    modulePending.computeIfAbsent(moduleName, k -> new AtomicInteger()).incrementAndGet();
                    pendingCheckpoints.incrementAndGet();
                } else {
                    // 同一消息嵌套触发多次 save：复用同一文件，按深度计数，全部 clear 后才删除
                    existing.depth++;
                }
                // 如果配置了 ifHistory=true，追加历史记录
                if ("true".equals(msg.getStringParam(CHECKPOINT_P_IFHISTORY, "false"))) {
                    appendToHistory(moduleName, originalMsg);
                }
            }
        }
        return createMsg();
    }

    /** 断点写盘失败：阻断当前消息（MODULE_DONEXTMSG=false）并带失败结果 */
    private TLMsg checkpointWriteFailed(String moduleName) {
        return createMsg().setParam(RESULT, false)
                .setParam("error", "checkpoint save failed: " + moduleName)
                .setSystemParam(MODULE_DONEXTMSG, false);
    }

    /**
     * afterMsgTable 调用：清除当前断点。
     * <p>
     * 基类 getMsg 的执行顺序是 action → nextMsg 链 → afterMsgTable，因此 after 钩子运行时
     * nextMsg 已经执行完。旧实现把 originalMsg.getNextMsg() 再保存为下一跳断点，会让
     * 已完成的下一跳在恢复时被重复执行；这里始终删除断点（链已结束）。
     * <p>
     * 每条在途消息拥有独立断点文件：只删除本条消息自己的文件，同模块其它在途消息的断点保留。
     */
    public TLMsg clearAndForward(Object fromWho, TLMsg msg) {
        String moduleName = msg.getPrevious();
        if (moduleName == null) {
            return createMsg();
        }
        TLMsg originalMsg = (TLMsg) msg.getSystemParam(DOWITHMSG);
        if (originalMsg != null) {
            synchronized (getLock(moduleName)) {
                CheckpointKey key = new CheckpointKey(moduleName, originalMsg);
                CheckpointEntry entry = inFlight.get(key);
                if (entry != null) {
                    // 嵌套 save 深度扣减：仍有未收尾的嵌套保存时保留断点文件
                    if (entry.depth > 0) entry.depth--;
                    if (entry.depth > 0)
                        return createMsg();
                    inFlight.remove(key);
                    AtomicInteger active = modulePending.computeIfAbsent(moduleName, k -> new AtomicInteger());
                    if (active.get() > 0) active.decrementAndGet();
                    boolean deleted = deleteCheckpointFile(entry.file);
                    if (deleted) {
                        pendingCheckpoints.updateAndGet(v -> v > 0 ? v - 1 : 0);
                    } else {
                        // 删除失败：保留计数反映磁盘仍有未清理断点（关闭时 WARN 提示）
                        putLog("clearCheckpoint delete failed for " + moduleName + ": " + entry.file.getPath()
                                + ", pending kept", LogLevel.ERROR, "clearAndForward");
                    }
                } else {
                    // 未登记断点（兼容直接调用 clear/未保存成功场景）：只有该模块确实没有在途断点时
                    // 才清理遗留的旧版共享断点文件 {module}.json
                    AtomicInteger active0 = modulePending.get(moduleName);
                    if (active0 == null || active0.get() <= 0) {
                        File legacy = getCheckpointFile(moduleName);
                        if (legacy.isFile()) deleteCheckpointFile(legacy);
                    }
                }
            }
        }
        return createMsg();
    }

    /**
     * startMsg 调用：恢复断点。
     * <p>
     * 启动时检查该模块是否有未清除的断点文件。
     * 有则加载 msg 并通过 putMsg 重新触发完整处理流程
     * （before → action → nextMsg → after）。
     */
    public TLMsg restoreCheckpoint(Object fromWho, TLMsg msg) {
        String moduleName = msg.getPrevious();
        if (moduleName == null) {
            return createMsg();
        }
        // 检查 seq 参数：有 seq 则从历史定位，无 seq 则从断点文件恢复
        String seqStr = msg.getStringParam(CHECKPOINT_P_SEQ, null);
        if (seqStr != null && !seqStr.isEmpty()) {
            int seq;
            try {
                seq = Integer.parseInt(seqStr.trim());
            } catch (NumberFormatException e) {
                // 配置里 seq 写错（如占位符未替换、非数字）：明确告知并跳过历史重放，
                // 不能把 NumberFormatException 抛到 init/startMsg 阶段。
                putLog("restoreCheckpoint: invalid seq '" + seqStr + "', skip history replay",
                        LogLevel.WARN, "restoreCheckpoint");
                return createMsg();
            }
            TLMsg historyMsg = findBySeq(moduleName, seq);
            if (historyMsg != null) {
                putLog("replaying from history seq=" + seq + " for module: " + moduleName
                        + ", action: " + historyMsg.getAction(), LogLevel.INFO, "restoreCheckpoint");
                return putMsg(moduleName, historyMsg);
            }
            putLog("history seq=" + seq + " not found for module: " + moduleName,
                    LogLevel.WARN, "restoreCheckpoint");
            return createMsg();
        }
        // 检查断点文件：有则崩溃恢复（历史继续），无则正常启动（备份旧历史，新会话）
        List<File> files = collectCheckpointFiles(moduleName);
        if (files.isEmpty()) {
            rotateHistoryFile(moduleName);
            return createMsg();
        }
        // 按文件逐个恢复：每条在途消息都有独立断点文件，全部重放（先旧版共享文件，再按文件名序）
        TLMsg lastResult = null;
        for (File file : files) {
            TLMsg savedMsg = loadFromFile(file);
            if (savedMsg == null) {
                putLog("restoreCheckpoint: invalid checkpoint file skipped for module: " + moduleName
                        + ", file: " + file.getName(), LogLevel.WARN, "restoreCheckpoint");
                continue;
            }
            String rel = relativeCheckpointPath(file);
            if (rel != null)
                savedMsg.setSystemParam(CHECKPOINT_RESTORE_FILE, rel);
            putLog("restoring checkpoint for module: " + moduleName
                    + ", action: " + savedMsg.getAction() + ", file: " + file.getName(),
                    LogLevel.INFO, "restoreCheckpoint");
            lastResult = putMsg(moduleName, savedMsg);
        }
        return lastResult != null ? lastResult : createMsg();
    }

    // ==================== 历史记录 ====================

    /**
     * 正常启动时（断点文件不存在），将旧历史文件按时间戳备份，开始新会话。
     */
    private void rotateHistoryFile(String moduleName) {
        synchronized (getLock(moduleName)) {
            File historyFile = new File(checkpointDir, moduleName + ".history.jsonl");
            if (historyFile.exists()) {
                String timestamp = new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date());
                File backupFile = new File(checkpointDir, moduleName + "." + timestamp + ".history.jsonl");
                if (historyFile.renameTo(backupFile)) {
                    putLog("rotated history for module: " + moduleName
                            + " → " + backupFile.getName(), LogLevel.INFO, "restoreCheckpoint");
                }
            }
            // 新会话，seq 从 1 开始
            seqCounters.remove(moduleName);
        }
    }

    /**
     * 启动时扫描已有历史文件，恢复各模块的 seq 计数器。
     */
    /** 活跃历史文件（排除 rotateHistoryFile 生成的 module.yyyyMMdd-HHmmss.history.jsonl 备份） */
    private static boolean isActiveHistoryFile(String name) {
        return name != null && name.endsWith(".history.jsonl")
                && !name.matches(".*\\.\\d{8}-\\d{6}\\.history\\.jsonl$");
    }

    private void initSeqCounters() {
        File dir = new File(checkpointDir);
        File[] files = dir.listFiles((d, name) -> isActiveHistoryFile(name));
        if (files == null) return;
        for (File file : files) {
            String moduleName = file.getName().replace(".history.jsonl", "");
            int lastSeq = 0;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    // 行格式: {"seq":N,...} ，用简单的字符串匹配提取 seq
                    int idx = line.indexOf("\"seq\":");
                    if (idx >= 0) {
                        int start = idx + 6;
                        int end = line.indexOf(",", start);
                        if (end < 0) end = line.indexOf("}", start);
                        if (end > start) {
                            lastSeq = Integer.parseInt(line.substring(start, end).trim());
                        }
                    }
                }
            } catch (Exception ignored) {}
            if (lastSeq > 0) {
                seqCounters.put(moduleName, new AtomicInteger(lastSeq));
            }
        }
    }

    /**
     * 追加一行历史记录到 {module}.history.jsonl。
     */
    private void appendToHistory(String moduleName, TLMsg msg) {
        synchronized (getLock(moduleName)) {
            AtomicInteger counter = seqCounters.computeIfAbsent(moduleName,
                    k -> new AtomicInteger(0));
            int seq = counter.incrementAndGet();

            File file = new File(checkpointDir, moduleName + ".history.jsonl");
            // 显式 UTF-8：FileWriter 用平台默认编码，Windows 中文环境下与
            // TLMsgFlowAnalyzer 的 UTF-8 读取不一致 → 历史中文乱码
            try (BufferedWriter writer = Files.newBufferedWriter(file.toPath(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                String time = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS").format(new Date());
                String previous = msg.getPrevious() != null ? msg.getPrevious() : "";
                String msgJson = TLMsgUtils.msgToJson(msg);
                // 用 Gson 序列化整个记录：action/module/previous 里含引号或换行时不会破坏 JSONL
                // previous 表示谁把这条 msg 传过来的，与 module(处理者) 组成 previous→module 跳关系
                JsonObject record = new JsonObject();
                record.addProperty("seq", seq);
                record.addProperty("time", time);
                record.addProperty("module", moduleName);
                record.addProperty("previous", previous);
                record.addProperty("action", msg.getAction());
                if (msgJson != null && !msgJson.isEmpty())
                    record.add("msg", JsonParser.parseString(msgJson));
                else
                    record.add("msg", new JsonObject());
                writer.write(TLMsgUtils.getGson().toJson(record) + "\n");
            } catch (Throwable e) {
                // msgToJson 是 Gson 反射序列化：环引用会 SO、不可序列化值会抛 RuntimeException，
                // 都不是 IOException——断点记录失败不能打停业务线程
                putLog("appendHistory failed for " + moduleName + ": " + e,
                        LogLevel.ERROR, "saveCheckpoint");
            }
        }
    }

    /**
     * 从历史文件中查找指定 seq 的 msg。
     */
    private TLMsg findBySeq(String moduleName, int targetSeq) {
        synchronized (getLock(moduleName)) {
            File file = new File(checkpointDir, moduleName + ".history.jsonl");
            if (!file.exists()) return null;
            try (BufferedReader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty()) continue;
                    JsonObject record;
                    try {
                        record = JsonParser.parseString(line).getAsJsonObject();
                    } catch (RuntimeException e) {
                        continue;   // 单行损坏不影响整次恢复
                    }
                    if (record.has("seq") && !record.get("seq").isJsonNull()
                            && record.get("seq").getAsInt() == targetSeq) {
                        JsonElement msgEl = record.get("msg");
                        if (msgEl != null && msgEl.isJsonObject())
                            return TLMsgUtils.jsonToMsg(msgEl.toString());
                        return null;
                    }
                }
            } catch (IOException e) {
                putLog("findBySeq failed for " + moduleName + ": " + e.getMessage(),
                        LogLevel.ERROR, "restoreCheckpoint");
            }
        }
        return null;
    }

    /**
     * 返回某模块的消息历史列表（不含完整 msg，仅摘要信息）。
     */
    public TLMsg getHistory(Object fromWho, TLMsg msg) {
        String moduleName = (String) msg.getParam(CHECKPOINT_P_MODULE);
        if (moduleName == null) {
            moduleName = msg.getPrevious();
        }
        if (moduleName == null) {
            return createMsg().setParam(RESULT, new ArrayList<>());
        }
        List<Map<String, Object>> records = new ArrayList<>();
        synchronized (getLock(moduleName)) {
            File file = new File(checkpointDir, moduleName + ".history.jsonl");
            if (!file.exists()) {
                return createMsg().setParam(RESULT, records);
            }
            try (BufferedReader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty()) continue;
                    Map<String, Object> record = parseHistoryRecord(line);
                    if (record != null) records.add(record);
                }
            } catch (IOException e) {
                putLog("getHistory failed for " + moduleName + ": " + e.getMessage(),
                        LogLevel.ERROR, "getHistory");
            }
        }
        return createMsg().setParam(RESULT, records);
    }

    /**
     * 扫描所有 *.history.jsonl，按时间合并，返回全局消息流动轨迹。
     */
    public TLMsg getGlobalHistory(Object fromWho, TLMsg msg) {
        List<Map<String, Object>> allRecords = new ArrayList<>();
        File dir = new File(checkpointDir);
        File[] files = dir.listFiles((d, name) -> isActiveHistoryFile(name));
        if (files != null) {
            for (File file : files) {
                try (BufferedReader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        line = line.trim();
                        if (line.isEmpty()) continue;
                        Map<String, Object> record = parseHistoryRecord(line);
                        if (record != null) allRecords.add(record);
                    }
                } catch (IOException e) {
                    putLog("getGlobalHistory read failed: " + file.getName(), LogLevel.ERROR, "getGlobalHistory");
                }
            }
        }
        // 按时间排序：缺 time 字段的行 parseHistoryRecord 会放入 null 值，
        // getOrDefault 此时返回 null（key 存在）→ compareTo NPE，这里显式判空
        allRecords.sort((a, b) -> {
            Object taObj = a.get("time");
            Object tbObj = b.get("time");
            String ta = taObj == null ? "" : String.valueOf(taObj);
            String tb = tbObj == null ? "" : String.valueOf(tbObj);
            return ta.compareTo(tb);
        });
        return createMsg().setParam(RESULT, allRecords);
    }

    /** 解析一行历史记录；损坏行返回 null（跳过而不是中断整份历史） */
    private Map<String, Object> parseHistoryRecord(String line) {
        try {
            JsonObject rec = JsonParser.parseString(line).getAsJsonObject();
            Map<String, Object> record = new HashMap<>();
            JsonElement seqEl = rec.get("seq");
            record.put("seq", seqEl == null || seqEl.isJsonNull() ? 0 : seqEl.getAsInt());
            record.put("time", getJsonString(rec, "time"));
            record.put("module", getJsonString(rec, "module"));
            record.put("previous", getJsonString(rec, "previous"));
            record.put("action", getJsonString(rec, "action"));
            return record;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private String getJsonString(JsonObject rec, String key) {
        JsonElement el = rec.get(key);
        return el == null || el.isJsonNull() ? null : el.getAsString();
    }

    // ==================== 内部文件操作 ====================

    /** 旧版按模块共享的断点文件路径（仅用于兼容/清理遗留文件） */
    private File getCheckpointFile(String moduleName) {
        return new File(checkpointDir, moduleName + ".json");
    }

    /** 新版每条在途消息独立断点文件所在目录 */
    private File getModuleCheckpointDir(String moduleName) {
        return new File(checkpointDir, moduleName);
    }

    /** 收集某模块所有待恢复断点文件：旧版共享文件 + 独立文件目录（按文件名排序） */
    private List<File> collectCheckpointFiles(String moduleName) {
        List<File> files = new ArrayList<>();
        File legacy = getCheckpointFile(moduleName);
        if (legacy.isFile())
            files.add(legacy);
        File modDir = getModuleCheckpointDir(moduleName);
        File[] arr = modDir.isDirectory() ? modDir.listFiles((d, n) -> n.endsWith(".json")) : null;
        if (arr != null) {
            List<File> list = new ArrayList<>();
            for (File f : arr) {
                if (f.isFile()) list.add(f);
            }
            list.sort(Comparator.comparing(File::getName));
            files.addAll(list);
        }
        return files;
    }

    private String relativeCheckpointPath(File file) {
        if (file == null) return null;
        try {
            Path base = new File(checkpointDir).getAbsoluteFile().toPath().normalize();
            Path p = file.getAbsoluteFile().toPath().normalize();
            if (!p.startsWith(base) || p.equals(base)) return null;
            return base.relativize(p).toString().replace('\\', '/');
        } catch (Exception e) {
            return null;
        }
    }

    /** 把内部复用路径解析回 checkpointDir 内的文件；越界/非法返回 null */
    private File resolveCheckpointFile(String relativePath) {
        if (relativePath == null || relativePath.isEmpty()) return null;
        try {
            Path base = new File(checkpointDir).getAbsoluteFile().toPath().normalize();
            Path p = base.resolve(relativePath).normalize();
            if (!p.startsWith(base) || p.equals(base)) return null;
            return p.toFile();
        } catch (Exception e) {
            return null;
        }
    }

    private Object getLock(String moduleName) {
        return moduleLocks.computeIfAbsent(moduleName, k -> new Object());
    }

    /** 原子写断点文件：先写同目录临时文件再 ATOMIC_MOVE 替换（防崩溃/断电留下半截 JSON） */
    private boolean writeCheckpointFile(String moduleName, File file, String json) {
        Path tmp = null;
        try {
            File parent = file.getAbsoluteFile().getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                putLog("saveCheckpoint failed for " + moduleName + ": cannot create dir " + parent,
                        LogLevel.ERROR, "saveCheckpoint");
                return false;
            }
            Path target = file.toPath();
            tmp = Files.createTempFile(parent.toPath(), file.getName() + ".", ".tmp");
            Files.write(tmp, json.getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            tmp = null;
            return true;
        } catch (Throwable e) {
            // 同 appendToHistory：Gson 环引用 SO / 运行时错误也要收口在断点模块内
            putLog("saveCheckpoint failed for " + moduleName + ": " + e,
                    LogLevel.ERROR, "saveCheckpoint");
            return false;
        } finally {
            if (tmp != null) {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
            }
        }
    }

    private TLMsg loadFromFile(File file) {
        if (file == null || !file.isFile()) {
            return null;
        }
        try (BufferedReader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
            return TLMsgUtils.jsonToMsg(sb.toString());
        } catch (IOException e) {
            putLog("loadCheckpoint failed: " + file.getPath() + ": " + e.getMessage(),
                    LogLevel.ERROR, "restoreCheckpoint");
            return null;
        }
    }

    /** 删除单个断点文件；不存在视为成功 */
    private boolean deleteCheckpointFile(File file) {
        if (file == null || !file.exists())
            return true;
        boolean ok = file.delete();
        if (!ok) {
            putLog("deleteCheckpoint failed: " + file.getPath(), LogLevel.ERROR, "clearAndForward");
        }
        return ok;
    }
}
