package cn.tianlong.tlobject.aiagent.webui;

import cn.tianlong.tlobject.servletutils.clientinterface.TLWebChannel;
import com.google.gson.Gson;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * 单轮流式分发中心：primary 通道 + 晚接入 attaches + 有界全帧缓冲 + 当前气泡快照。
 *
 * <p>生命周期 = 一轮：提交 chatStream 时创建，done/error/stop/purge 时 closeAll 并回调摘除。
 * 不缓存历史会话——历史由 sessionManager 唯一提供。</p>
 *
 * <p>2026-12-29 并发加固：publish/closeAll 不再持 hub 锁做网络写——每个通道有独立的
 * 有界发送队列 + 守护写线程（{@link Sink}），hub 锁内只做快照/入队；慢客户端不会阻塞
 * 整轮流式输出、停止与清理。正文本地溢出（队列满）时丢弃已排队的正文增量并用整段
 * replace 快照补投；控制帧/终态帧（done/stopped/error/审批/工具事件等）永不丢弃。</p>
 */
class TLWebStreamHub {

    static final String MODE_REPLAY = "replay";
    static final String MODE_LIVE = "live";

    private static final Gson GSON = new Gson();
    /** 单通道待发队列上限（帧）：超过后正文增量合并为 replace 快照 */
    private static final int SINK_MAX_QUEUE = 2048;
    /** attach 回放期间每通道 backlog 的正文档上限（超过后降级为 replace 快照；控制帧始终保留） */
    private static final int REPLAY_MAX_BODY_FRAMES = 5000;

    private final String userId;
    private final String sessionId;
    private final String loginId;
    private final boolean resume;
    private final String userMessage;
    private final List<Object> attachments;
    private final long maxBytes;
    private final int maxClients;
    private final Consumer<TLWebStreamHub> onClosed;

    private final Object lock = new Object();
    private final ArrayDeque<String> frames = new ArrayDeque<>();
    private final List<TLWebChannel> attaches = new CopyOnWriteArrayList<>();
    /** attach 回放进行中的通道：publish 先入 backlog，回放完再按序补发（不持锁写 replay） */
    private final java.util.Set<TLWebChannel> replaying =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    /** 回放期间积压的帧（区分正文增量/控制帧：溢出不丢控制帧） */
    private final Map<TLWebChannel, List<Frame>> replayBacklog = new java.util.IdentityHashMap<>();
    /** backlog 正文档超上限的通道：回放排空后改用整段 replace 快照，避免正文静默残缺 */
    private final java.util.Set<TLWebChannel> backlogOverflow =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    /** 各通道独立发送队列（primary / 已过回放期的 attach） */
    private final Map<TLWebChannel, Sink> sinks = new java.util.IdentityHashMap<>();
    private final StringBuilder currentBody = new StringBuilder();

    private TLWebChannel primary;
    private long bufferedBytes;
    private boolean truncated;
    private boolean bodySealed;
    private volatile boolean closed;

    /** 回放 backlog 帧：body=正文增量（溢出可丢，用快照替代）；false=控制帧（永不丢） */
    private static final class Frame {
        final String json;
        final boolean body;
        Frame(String json, boolean body) { this.json = json; this.body = body; }
    }

    TLWebStreamHub(String userId, String sessionId, String loginId, boolean resume,
                   String userMessage, List<Object> attachments,
                   long maxBytes, int maxClients, Consumer<TLWebStreamHub> onClosed) {
        this.userId = userId;
        this.sessionId = sessionId;
        this.loginId = loginId != null ? loginId : "";
        this.resume = resume;
        this.userMessage = userMessage != null ? userMessage : "";
        this.attachments = attachments != null ? new ArrayList<>(attachments) : new ArrayList<>();
        this.maxBytes = Math.max(0L, maxBytes);
        this.maxClients = maxClients > 0 ? maxClients : 1;
        this.onClosed = onClosed;
    }

    String getUserId() { return userId; }
    String getSessionId() { return sessionId; }
    String getLoginId() { return loginId; }
    boolean isResume() { return resume; }
    boolean isClosed() { return closed; }

    /** replay=缓冲完整且非 resume 轮；live=resume 轮或缓冲已截断（只能给快照） */
    String attachMode() {
        synchronized (lock) {
            return (resume || truncated) ? MODE_LIVE : MODE_REPLAY;
        }
    }

    /** 挂 primary；已有存活 primary / 已关闭时返回 false */
    boolean setPrimary(TLWebChannel channel) {
        synchronized (lock) {
            if (closed) return false;
            if (primary != null && primary.isOpen()) return false;
            primary = channel;
            if (channel != null && !sinks.containsKey(channel)) sinks.put(channel, new Sink(channel));
            return true;
        }
    }

    /** 事件是否属于"正文增量/快照"类（可在溢出时用整段 replace 替代；控制帧/终态帧不是） */
    static boolean isBodyEvent(Map<String, Object> evt) {
        if (evt == null) return false;
        if (Boolean.TRUE.equals(evt.get("done"))) return false;
        return evt.containsKey("chunk") || evt.containsKey("narration") || evt.containsKey("replace");
    }

    /** agent 线程回调：更新快照 → 缓冲 → 分发（仅入队，网络写由各通道写线程执行）；结束帧广播后收尾 */
    void publish(Map<String, Object> evt) {
        String json = GSON.toJson(evt);
        boolean done = Boolean.TRUE.equals(evt.get("done"));
        boolean body = isBodyEvent(evt);
        List<TLWebChannel> fallbackClose = null;
        synchronized (lock) {
            if (closed) return;
            if (!done) {
                updateSnapshot(evt);
                buffer(json);
                deliverLocked(primary, json, body);
                for (TLWebChannel ch : attaches) {
                    if (replaying.contains(ch)) {
                        appendReplayBacklogLocked(ch, json, body);
                        continue;
                    }
                    deliverLocked(ch, json, body);
                }
            } else {
                // 终态帧只经 finishChannelLocked（或回放入 backlog）投递一次。
                // 2026-12-30 审计：旧实现先走普通 deliver 再走 finishChannelLocked，
                // 每个通道会收到两次 done（回放中的 attach 在 backlog 里也是两份）。
                fallbackClose = new ArrayList<>();
                finishChannelLocked(primary, json, fallbackClose);
                // 正在回放的 attach：终态帧进 replayBacklog，由回放线程按序写完后再自行
                // 摘除/关闭——这里直接 close 会让回放中途被截断、队列里的终态帧丢失
                for (TLWebChannel ch : attaches) {
                    if (replaying.contains(ch)) {
                        appendReplayBacklogLocked(ch, json, false);
                    } else {
                        finishChannelLocked(ch, json, fallbackClose);
                    }
                }
                primary = null;
                attaches.removeIf(ch -> !replaying.contains(ch));
                frames.clear();
                closed = true;
            }
        }
        if (done) {
            closeQuietly(fallbackClose);
            if (onClosed != null) onClosed.accept(this);
        }
    }

    /** 接入前预检（用于在创建 SSE 通道前拒绝，避免已提交 SSE 响应后再写 JSON） */
    boolean canAttach() {
        synchronized (lock) {
            return !closed && attaches.size() < maxClients;
        }
    }

    /** 只读接入；返回 null=成功，否则错误码（attach_limit / attach_write_failed / no_running_round）
     *  回放数据在锁内快照、锁外写出；期间 publish 的实时帧进 backlog，回放完按序补发。 */
    String attach(TLWebChannel channel) {
        List<String> replay = new ArrayList<>();
        synchronized (lock) {
            if (closed) return "no_running_round";
            if (attaches.size() >= maxClients) return "attach_limit";
            String mode = (resume || truncated) ? MODE_LIVE : MODE_REPLAY;
            Map<String, Object> first = new LinkedHashMap<>();
            first.put("attach", true);
            first.put("mode", mode);
            first.put("sessionId", sessionId);
            if (MODE_REPLAY.equals(mode)) {
                first.put("userMessage", userMessage);
                if (!attachments.isEmpty()) first.put("attachments", attachments);
            }
            replay.add(GSON.toJson(first));
            if (MODE_REPLAY.equals(mode)) {
                replay.addAll(frames);
            } else if (currentBody.length() > 0) {
                Map<String, Object> snap = new LinkedHashMap<>();
                snap.put("replace", currentBody.toString());
                replay.add(GSON.toJson(snap));
            }
            attaches.add(channel);
            replaying.add(channel);   // 回放期间 publish 只入 backlog
        }
        try {
            for (String f : replay) channel.write(f);
            // 排空回放期间积压的实时帧；仍标记 replaying，publish 继续入队，避免交错。
            // 若流在回放期间结束（publish(done)/closeAll 已把终态帧排进 backlog）：
            // 先把队列写完，再由本线程摘除并关闭通道（不再丢终态帧/半途截断）。
            boolean closedDuringReplay = false;
            while (true) {
                List<Frame> queued;
                boolean isClosed;
                boolean overflow;
                String snapshot = null;
                synchronized (lock) {
                    queued = replayBacklog.remove(channel);
                    overflow = backlogOverflow.remove(channel);
                    isClosed = closed;
                    if ((queued == null || queued.isEmpty()) && !overflow) {
                        // 同一把锁内摘掉 replaying 并接上独立发送队列：之后 publish 直接入队，
                        // 此前帧都已按序写完（回放线程不再直接写通道）
                        replaying.remove(channel);
                        boolean stillAttached = attaches.contains(channel);
                        if (isClosed || !stillAttached) {
                            // 流结束或通道已被 detach（客户端断开）：不再挂发送队列，直接收尾
                            attaches.remove(channel);
                            closedDuringReplay = true;
                        } else if (!sinks.containsKey(channel)) {
                            sinks.put(channel, new Sink(channel));
                        }
                        break;
                    }
                    if (overflow) {
                        // 正文档超限：丢弃已排队的正文增量（控制帧保留在序），同一把锁内取权威正文
                        // 快照；随后先发快照再按序补发控制帧（终态/审批/工具事件永不丢）
                        snapshot = currentBody.toString();
                    }
                }
                if (overflow) {
                    Map<String, Object> snap = new LinkedHashMap<>();
                    snap.put("replace", snapshot);
                    channel.write(GSON.toJson(snap));
                    if (queued != null) {
                        for (Frame f : queued) if (!f.body) channel.write(f.json);
                    }
                } else {
                    for (Frame f : queued) channel.write(f.json);
                }
            }
            if (closedDuringReplay) {
                // 回放 + 终态帧已按序写完：关闭连接，由调用方正常收尾（不报错）
                closeQuietly(List.of(channel));
                return null;
            }
            synchronized (lock) {
                if (closed) {
                    attaches.remove(channel);
                    replaying.remove(channel);
                    replayBacklog.remove(channel);
                    backlogOverflow.remove(channel);
                    sinks.remove(channel);
                    return "no_running_round";
                }
            }
            return null;
        } catch (Exception e) {
            synchronized (lock) {
                attaches.remove(channel);
                replaying.remove(channel);
                replayBacklog.remove(channel);
                backlogOverflow.remove(channel);
                sinks.remove(channel);
            }
            closeQuietly(List.of(channel));
            return "attach_write_failed";
        }
    }

    void detach(TLWebChannel channel) {
        synchronized (lock) {
            attaches.remove(channel);
            replaying.remove(channel);
            replayBacklog.remove(channel);
            backlogOverflow.remove(channel);
            Sink s = sinks.remove(channel);
            if (s != null) s.abort();
        }
    }

    /** 停止/关闭：写 stopped 收尾帧（能写则写）→ 关闭全部通道 → 回调摘除。
     *  正在回放的 attach 不直接写（会与回放线程交错）也不立即关闭：收尾帧排进其 backlog，
     *  由回放线程按序写完（不丢帧）后自行关闭。 */
    void closeAll(String reason) {
        List<TLWebChannel> fallbackClose = null;
        synchronized (lock) {
            if (closed) return;
            closed = true;
            Map<String, Object> end = new LinkedHashMap<>();
            end.put("done", true);
            end.put("stopped", true);
            end.put("reason", reason);
            String json = GSON.toJson(end);
            fallbackClose = new ArrayList<>();
            finishChannelLocked(primary, json, fallbackClose);
            for (TLWebChannel ch : attaches) {
                if (replaying.contains(ch)) {
                    appendReplayBacklogLocked(ch, json, false);
                    continue;
                }
                finishChannelLocked(ch, json, fallbackClose);
            }
            primary = null;
            attaches.removeIf(ch -> !replaying.contains(ch));
            frames.clear();
            // 注意：不清 replaying/replayBacklog/backlogOverflow——回放线程还要消费终态帧
        }
        closeQuietly(fallbackClose);
        if (onClosed != null) onClosed.accept(this);
    }

    /**
     * 等待所有通道发送队列排空（含已 close 通道的终态帧写完并关闭）；测试/诊断用。
     */
    boolean awaitIdle(long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
        while (System.currentTimeMillis() < deadline) {
            boolean idle = true;
            synchronized (lock) {
                for (Sink s : sinks.values()) {
                    if (!s.isIdle()) { idle = false; break; }
                }
            }
            if (idle) return true;
            try { Thread.sleep(5); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
        return false;
    }

    // ======================== 内部：分发/通道写线程 ========================

    /** 锁内调用：投递一帧到通道发送队列；正文溢出时用当前正文快照替代 */
    private void deliverLocked(TLWebChannel ch, String json, boolean body) {
        if (ch == null) return;
        Sink s = sinks.get(ch);
        if (s == null) {
            if (ch == primary) {
                s = new Sink(ch);
                sinks.put(ch, s);
            } else {
                return;
            }
        }
        if (s.enqueue(json, body)) {
            Map<String, Object> snap = new LinkedHashMap<>();
            snap.put("replace", currentBody.toString());
            s.enqueueReplace(GSON.toJson(snap));
        }
    }

    /** 锁内调用：投递终态帧并标记写完后关闭；无发送队列（历史异常态）退回同步关闭列表 */
    private void finishChannelLocked(TLWebChannel ch, String json, List<TLWebChannel> fallbackClose) {
        if (ch == null) return;
        Sink s = sinks.get(ch);
        if (s == null) {
            fallbackClose.add(ch);
            return;
        }
        s.enqueueControl(json);
        s.finish();
    }

    /** 锁内调用：回放期间积压帧。控制帧永不丢；正文档超上限标 overflow 并停止入队 */
    private void appendReplayBacklogLocked(TLWebChannel ch, String json, boolean body) {
        List<Frame> q = replayBacklog.computeIfAbsent(ch, k -> new ArrayList<>());
        if (body) {
            if (q.size() >= REPLAY_MAX_BODY_FRAMES) {
                backlogOverflow.add(ch);
                return;
            }
            q.add(new Frame(json, true));
        } else {
            q.add(new Frame(json, false));   // 控制帧（含 done/stopped/审批/工具事件）始终保留
        }
    }

    /** 通道独立发送队列 + 单写线程（保序；锁外网络写；控制帧永不丢弃；正文溢出合并快照） */
    private final class Sink {
        final TLWebChannel channel;
        private final ArrayDeque<Frame> queue = new ArrayDeque<>();
        private Thread writer;
        private boolean finishing;
        private boolean dead;
        private boolean writing;
        private boolean loopDone;

        Sink(TLWebChannel channel) { this.channel = channel; }

        private void start() {
            if (writer != null || dead) return;
            writer = new Thread(this::loop, "tl-stream-sink");
            writer.setDaemon(true);
            writer.start();
        }

        /** @return true=正文本地溢出（调用方应补投 replace 快照帧） */
        synchronized boolean enqueue(String json, boolean body) {
            if (dead) return false;
            if (body && queue.size() >= SINK_MAX_QUEUE) {
                queue.removeIf(q -> q.body);
                start();
                return true;
            }
            queue.addLast(new Frame(json, body));
            start();
            return false;
        }

        synchronized void enqueueReplace(String json) {
            if (dead) return;
            queue.addLast(new Frame(json, false));
            start();
        }

        synchronized void enqueueControl(String json) {
            if (dead) return;
            queue.addLast(new Frame(json, false));
            start();
        }

        synchronized void finish() {
            finishing = true;
            start();
        }

        synchronized void abort() {
            dead = true;
            queue.clear();
            notifyAll();
        }

        synchronized boolean isIdle() {
            if (dead) return true;
            return queue.isEmpty() && !writing && (!finishing || loopDone);
        }

        private void loop() {
            try {
                while (true) {
                    Frame f;
                    synchronized (this) {
                        while (queue.isEmpty() && !finishing && !dead) {
                            try { wait(200); } catch (InterruptedException e) { return; }
                        }
                        if (dead) break;
                        if (queue.isEmpty() && finishing) break;
                        f = queue.pollFirst();
                        writing = true;
                    }
                    try {
                        if (!channel.isOpen()) break;
                        channel.write(f.json);
                    } catch (Exception e) {
                        break;
                    } finally {
                        synchronized (this) { writing = false; }
                    }
                }
            } finally {
                synchronized (this) {
                    dead = true;
                    queue.clear();
                    loopDone = true;
                    notifyAll();
                }
                closeQuietly(List.of(channel));
                synchronized (lock) {
                    sinks.remove(channel);
                    if (primary == channel) primary = null;
                    attaches.remove(channel);
                    replaying.remove(channel);
                    replayBacklog.remove(channel);
                    backlogOverflow.remove(channel);
                }
            }
        }
    }

    /**
     * 当前气泡正文快照（live 模式接入时下发）：
     * replace 覆盖；narrationStreamed 封印当前气泡；封印后的首个 chunk 开新气泡。
     */
    private void updateSnapshot(Map<String, Object> evt) {
        Object replace = evt.get("replace");
        if (replace != null) {
            currentBody.setLength(0);
            currentBody.append(replace);
            bodySealed = false;
            return;
        }
        Object narration = evt.get("narration");
        if (narration != null) {
            if (Boolean.TRUE.equals(evt.get("narrationStreamed"))) {
                currentBody.setLength(0);
                currentBody.append(narration);
                bodySealed = true;
            }
            return;
        }
        Object chunk = evt.get("chunk");
        if (chunk != null) {
            if (bodySealed) {
                currentBody.setLength(0);
                bodySealed = false;
            }
            currentBody.append(chunk);
        }
    }

    /** 有界全帧缓冲：超限（含单帧超限）→ truncated、清空并停止缓冲 */
    private void buffer(String json) {
        if (truncated) return;
        if (maxBytes <= 0) {
            truncated = true;
            return;
        }
        int bytes = json.getBytes(StandardCharsets.UTF_8).length;
        if (bufferedBytes + bytes > maxBytes) {
            truncated = true;
            frames.clear();
            bufferedBytes = 0;
            return;
        }
        frames.addLast(json);
        bufferedBytes += bytes;
    }

    private static void closeQuietly(List<TLWebChannel> channels) {
        if (channels == null) return;
        for (TLWebChannel ch : channels) {
            if (ch == null) continue;
            try { ch.close(); } catch (Exception ignored) { }
        }
    }
}
