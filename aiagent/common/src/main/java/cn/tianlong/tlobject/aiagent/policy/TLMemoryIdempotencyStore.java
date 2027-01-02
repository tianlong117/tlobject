package cn.tianlong.tlobject.aiagent.policy;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 工具副作用幂等存储（进程内实现，单实例部署适用；2026-12-28，2026-12-29 加固）。
 *
 * <p>有界近似 LRU（按访问序）+ TTL + 执行代次 token + 失败墓碑：</p>
 * <ul>
 *   <li>{@code begin} 对新执行生成唯一 token；{@code complete}/{@code fail} 只认当前 token，
 *       旧执行超时后新执行占位不会被旧执行迟到回调覆盖/删除；</li>
 *   <li>LRU 淘汰只淘汰非 RUNNING（DONE）条目——活动执行的占位不会被挤出，避免双执行；</li>
 *   <li>{@code fail} 不直接丢弃 key，而是记一条带 token 的失败墓碑：若同一执行的真实结果
 *       迟到成功（超时兜底先记失败），仍可在未开始新执行前恢复为 DONE；新 begin 会清墓碑。</li>
 * </ul>
 * 所有方法 synchronized（工具执行并发调用）。
 */
public class TLMemoryIdempotencyStore implements TLToolIdempotencyStore {

    private static final class Entry {
        String status;      // RUNNING | DONE
        String output;
        Object payload;
        String token;
        String toolName;
        long ttlMs;
        long expireAt;
    }

    private static final class Tombstone {
        String token;
        String toolName;
        long ttlMs;
        long expireAt;
    }

    private final LinkedHashMap<String, Entry> entries;
    private final Map<String, Tombstone> tombstones = new LinkedHashMap<>();
    private final int maxEntries;

    public TLMemoryIdempotencyStore() {
        this(2000);
    }

    public TLMemoryIdempotencyStore(int maxEntries) {
        this.maxEntries = Math.max(16, maxEntries);
        this.entries = new LinkedHashMap<>(64, 0.75f, true);
    }

    @Override
    public synchronized BeginResult begin(String key, String toolName, long ttlMs) {
        purgeExpired();
        if (key == null || key.isEmpty())
            return new BeginResult(BeginStatus.NEW, null);
        Entry e = entries.get(key);
        if (e != null) {
            if ("DONE".equals(e.status)) {
                return new BeginResult(BeginStatus.REPLAY, e.output, null, e.payload);
            }
            if ("RUNNING".equals(e.status)) {
                return new BeginResult(BeginStatus.IN_PROGRESS, null);
            }
        }
        long ttl = Math.max(1000L, ttlMs);
        Entry n = new Entry();
        n.status = "RUNNING";
        n.toolName = toolName == null ? "" : toolName;
        n.token = UUID.randomUUID().toString();
        n.ttlMs = ttl;
        n.expireAt = System.currentTimeMillis() + ttl;
        entries.put(key, n);
        tombstones.remove(key);   // 新执行开始：旧执行的墓碑作废
        evictIfNeeded();
        return new BeginResult(BeginStatus.NEW, null, n.token, null);
    }

    @Override
    public synchronized boolean complete(String key, String token, Object payload, String output) {
        if (key == null || key.isEmpty() || token == null) return false;
        long now = System.currentTimeMillis();
        Entry e = entries.get(key);
        if (e != null) {
            if (!token.equals(e.token)) return false;   // 旧代次：不得覆盖新执行
            if ("DONE".equals(e.status)) return false;  // 已收口：幂等 no-op
            e.status = "DONE";
            e.output = output == null ? "" : output;
            e.payload = payload;
            e.expireAt = now + e.ttlMs;
            tombstones.remove(key);
            return true;
        }
        Tombstone t = tombstones.get(key);
        if (t != null && token.equals(t.token) && t.expireAt > now) {
            Entry d = new Entry();
            d.status = "DONE";
            d.output = output == null ? "" : output;
            d.payload = payload;
            d.token = token;
            d.toolName = t.toolName;
            d.ttlMs = t.ttlMs;
            d.expireAt = now + t.ttlMs;
            entries.put(key, d);
            tombstones.remove(key);
            evictIfNeeded();
            return true;
        }
        return false;
    }

    @Override
    public synchronized boolean fail(String key, String token) {
        if (key == null || key.isEmpty() || token == null) return false;
        // 2026-12-31 审计 M10②：墓碑上限淘汰前先清过期墓碑（旧实现直接 FIFO 淘汰，
        // 可能先挤掉仍有效的墓碑，而早过期的还占着位置）；不动 entries（保持 RUNNING 代次语义）
        purgeExpiredTombstones();
        long now = System.currentTimeMillis();
        Entry e = entries.get(key);
        if (e != null) {
            if (!token.equals(e.token)) return false;   // 旧代次：不得删除新执行占位
            if (!"RUNNING".equals(e.status)) return false;
            entries.remove(key);
            Tombstone t = new Tombstone();
            t.token = token;
            t.toolName = e.toolName;
            t.ttlMs = e.ttlMs;
            t.expireAt = now + e.ttlMs;
            tombstones.put(key, t);
            // 墓碑同样有界（2026-12-30 审计：此前只靠 TTL，短窗口大量失败会无界增长）
            while (tombstones.size() > maxEntries) {
                Iterator<Map.Entry<String, Tombstone>> tit = tombstones.entrySet().iterator();
                if (!tit.hasNext()) break;
                Map.Entry<String, Tombstone> oldest = tit.next();
                if (oldest.getKey().equals(key)) break;
                tit.remove();
            }
            return true;
        }
        Tombstone t = tombstones.get(key);
        if (t != null && token.equals(t.token)) return true;   // 重复 fail：幂等
        return false;
    }

    @Override
    public synchronized int size() {
        purgeExpired();
        return entries.size();
    }

    private void purgeExpired() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Entry> e = it.next();
            Entry v = e.getValue();
            if (v == null || v.expireAt <= 0 || v.expireAt >= now) continue;
            if ("RUNNING".equals(v.status)) {
                // H-4：RUNNING（活动执行占位）不按 TTL 清——旧实现只按 expireAt 删，长任务占位被清后
                // 并发/重试 begin 判 NEW → 副作用重复执行（与 evictIfNeeded / DB SQL_PURGE 口径对齐）。
                // 僵死占位（远超 10 倍 TTL 仍 RUNNING）才清理，防永久泄漏。
                long hardLimit = Math.max(1000L, v.ttlMs) * 10L;
                if (now - v.expireAt > hardLimit) it.remove();
                continue;
            }
            it.remove();
        }
        purgeExpiredTombstones();
    }

    private void purgeExpiredTombstones() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, Tombstone>> tit = tombstones.entrySet().iterator();
        while (tit.hasNext()) {
            Map.Entry<String, Tombstone> e = tit.next();
            if (e.getValue().expireAt < now) tit.remove();
        }
    }

    /** 超上限时只淘汰最旧的 DONE 条目；RUNNING（活动执行占位）绝不淘汰 */
    private void evictIfNeeded() {
        if (entries.size() <= maxEntries) return;
        Iterator<Map.Entry<String, Entry>> it = entries.entrySet().iterator();
        while (entries.size() > maxEntries && it.hasNext()) {
            Map.Entry<String, Entry> e = it.next();
            if ("DONE".equals(e.getValue().status)) it.remove();
        }
    }
}
