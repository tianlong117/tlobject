package cn.tianlong.tlobject.aiagent.policy;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 工具副作用幂等存储（进程内实现，单实例部署适用；2026-12-28）。
 * 有界 LRU（按访问序）+ TTL；所有方法 synchronized（工具执行并发调用）。
 */
public class TLMemoryIdempotencyStore implements TLToolIdempotencyStore {

    private static final class Entry {
        String status;      // RUNNING | DONE
        String output;
        String toolName;
        long expireAt;
    }

    private final LinkedHashMap<String, Entry> entries;
    private final int maxEntries;

    public TLMemoryIdempotencyStore() {
        this(2000);
    }

    public TLMemoryIdempotencyStore(int maxEntries) {
        this.maxEntries = Math.max(16, maxEntries);
        this.entries = new LinkedHashMap<String, Entry>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Entry> eldest) {
                return size() > (TLMemoryIdempotencyStore.this.maxEntries);
            }
        };
    }

    @Override
    public synchronized BeginResult begin(String key, String toolName, long ttlMs) {
        purgeExpired();
        if (key == null || key.isEmpty())
            return new BeginResult(BeginStatus.NEW, null);
        Entry e = entries.get(key);
        if (e != null) {
            if ("DONE".equals(e.status)) {
                return new BeginResult(BeginStatus.REPLAY, e.output);
            }
            if ("RUNNING".equals(e.status)) {
                return new BeginResult(BeginStatus.IN_PROGRESS, null);
            }
        }
        Entry n = new Entry();
        n.status = "RUNNING";
        n.toolName = toolName == null ? "" : toolName;
        n.expireAt = System.currentTimeMillis() + Math.max(1000L, ttlMs);
        entries.put(key, n);
        return new BeginResult(BeginStatus.NEW, null);
    }

    @Override
    public synchronized void complete(String key, String output) {
        if (key == null || key.isEmpty()) return;
        Entry e = entries.get(key);
        if (e == null) return;
        e.status = "DONE";
        e.output = output == null ? "" : output;
    }

    @Override
    public synchronized void fail(String key) {
        if (key == null || key.isEmpty()) return;
        entries.remove(key);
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
            if (e.getValue().expireAt > 0 && e.getValue().expireAt < now) it.remove();
        }
    }
}
