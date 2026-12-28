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
 */
class TLWebStreamHub {

    static final String MODE_REPLAY = "replay";
    static final String MODE_LIVE = "live";

    private static final Gson GSON = new Gson();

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
    private final Map<TLWebChannel, List<String>> replayBacklog = new java.util.IdentityHashMap<>();
    /** backlog 超上限的通道：回放排空后改用整段 replace 快照，避免正文静默残缺 */
    private final java.util.Set<TLWebChannel> backlogOverflow =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private final StringBuilder currentBody = new StringBuilder();

    private TLWebChannel primary;
    private long bufferedBytes;
    private boolean truncated;
    private boolean bodySealed;
    private volatile boolean closed;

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
            return true;
        }
    }

    /** agent 线程回调：更新快照 → 缓冲 → 分发；结束帧广播后关闭全部通道并回调摘除 */
    void publish(Map<String, Object> evt) {
        String json = GSON.toJson(evt);
        boolean done = Boolean.TRUE.equals(evt.get("done"));
        List<TLWebChannel> toClose = null;
        synchronized (lock) {
            if (closed) return;
            if (!done) {
                updateSnapshot(evt);
                buffer(json);
            }
            write(primary, json, false);
            for (TLWebChannel ch : attaches) {
                if (replaying.contains(ch)) {
                    List<String> q = replayBacklog.computeIfAbsent(ch, k -> new ArrayList<>());
                    if (q.size() < 5000) q.add(json);
                    else backlogOverflow.add(ch);   // 标记一次，回放排空后降级为整段快照
                    continue;
                }
                write(ch, json, true);
            }
            if (done) {
                toClose = new ArrayList<>();
                if (primary != null) toClose.add(primary);
                // 正在回放的 attach：终态帧已进 replayBacklog，由回放线程按序写完后再自行
                // 摘除/关闭——这里直接 close 会让回放中途被截断、队列里的终态帧丢失
                for (TLWebChannel ch : attaches) {
                    if (!replaying.contains(ch)) toClose.add(ch);
                }
                primary = null;
                attaches.removeIf(ch -> !replaying.contains(ch));
                frames.clear();
                closed = true;
            }
        }
        if (done) {
            closeQuietly(toClose);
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
                List<String> queued;
                boolean isClosed;
                boolean overflow;
                String snapshot = null;
                synchronized (lock) {
                    queued = replayBacklog.remove(channel);
                    overflow = backlogOverflow.remove(channel);
                    isClosed = closed;
                    if ((queued == null || queued.isEmpty()) && !overflow) {
                        // 同一把锁内摘掉 replaying：之后 publish 直接写通道，此前帧都已进快照/队列
                        replaying.remove(channel);
                        if (isClosed) {
                            attaches.remove(channel);
                            closedDuringReplay = true;
                        }
                        break;
                    }
                    if (overflow) {
                        // 超限帧已丢弃：同一把锁内取权威正文，保证快照包含此前全部已发布内容；
                        // 快照期间新到的帧会进下一轮 backlog，再按快照/增量补发（不重复、不丢）
                        snapshot = currentBody.toString();
                    }
                }
                if (overflow) {
                    Map<String, Object> snap = new LinkedHashMap<>();
                    snap.put("replace", snapshot);
                    channel.write(GSON.toJson(snap));
                } else {
                    for (String f : queued) channel.write(f);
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
        }
    }

    /** 停止/关闭：写 stopped 收尾帧（能写则写）→ 关闭全部通道 → 回调摘除。
     *  正在回放的 attach 不直接写（会与回放线程交错）也不立即关闭：收尾帧排进其 backlog，
     *  由回放线程按序写完（不丢帧）后自行关闭。 */
    void closeAll(String reason) {
        List<TLWebChannel> toClose;
        synchronized (lock) {
            if (closed) return;
            closed = true;
            Map<String, Object> end = new LinkedHashMap<>();
            end.put("done", true);
            end.put("stopped", true);
            end.put("reason", reason);
            String json = GSON.toJson(end);
            toClose = new ArrayList<>();
            if (primary != null) {
                toClose.add(primary);
                write(primary, json, false);
            }
            for (TLWebChannel ch : attaches) {
                if (replaying.contains(ch)) {
                    List<String> q = replayBacklog.computeIfAbsent(ch, k -> new ArrayList<>());
                    if (q.size() < 5000) q.add(json);
                    else backlogOverflow.add(ch);
                    continue;
                }
                toClose.add(ch);
                write(ch, json, true);
            }
            primary = null;
            attaches.removeIf(ch -> !replaying.contains(ch));
            frames.clear();
            // 注意：不清 replaying/replayBacklog/backlogOverflow——回放线程还要消费终态帧
        }
        closeQuietly(toClose);
        if (onClosed != null) onClosed.accept(this);
    }

    /** 写失败/通道已关只摘引用，不影响其他客户端 */
    private void write(TLWebChannel ch, String json, boolean attach) {
        if (ch == null) return;
        try {
            if (ch.isOpen()) {
                ch.write(json);
                return;
            }
        } catch (Exception ignored) {
        }
        if (attach) attaches.remove(ch);
        else if (primary == ch) primary = null;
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
