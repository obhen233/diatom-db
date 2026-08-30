package com.github.obhen233.engine.hotcold;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * 热区缓存（P27 热冷分离）：{@link LinkedHashMap#LinkedHashMap(int, float, boolean) accessOrder=true}
 * 提供 LRU 保鲜序，叠加 TTL 过期与 {@code dirty} 标记。
 * <p>
 * 语义要点：
 * <ul>
 *   <li>{@link #get} 命中刷新访问时间；**脏条目**（{@code dirty=true}，尚未写回冷区）即使过期仍返回
 *       —— 它的权威数据只存在于内存，冷区是旧值，不可按 miss 处理（否则丢数据）；干净条目过期按
 *       miss 返回 null（条目留给 {@link #evict} 摘除）。</li>
 *   <li>{@link #containsKey} 与 {@link #get} 同口径（脏条目过期仍算存在，干净条目过期算不存在），
 *       供重复键判定与扫描去重。</li>
 *   <li>{@link #evict} 先摘除过期条目（脏条目经 {@code onEvict} 回调写回冷区 = 降级非删除），再按
 *       LRU 表头摘到 {@code size <= maxEntries}（脏条目同样回调写回）。</li>
 * </ul>
 * 全部方法 synchronized（引擎 monitor 之外再加一层，防误用；成本低）。
 */
public final class HotRegion<K, V> {

    /** 热区条目。 */
    public static final class Entry<V> {
        public final V value;
        volatile long lastAccessNanos;
        volatile boolean dirty;

        Entry(V value, long now, boolean dirty) {
            this.value = value;
            this.lastAccessNanos = now;
            this.dirty = dirty;
        }

        public V value() {
            return value;
        }

        public boolean dirty() {
            return dirty;
        }

        /** 写回冷区后清脏（checkpoint / 逐出回调使用）。 */
        public void clearDirty() {
            dirty = false;
        }
    }

    private final LinkedHashMap<K, Entry<V>> map; // accessOrder=true：get/put 自动保鲜序
    private final long ttlNanos;                  // 0 = 无 TTL
    private final int maxEntries;

    public HotRegion(int maxEntries, long ttlNanos) {
        this.maxEntries = Math.max(1, maxEntries);
        this.ttlNanos = ttlNanos;
        this.map = new LinkedHashMap<>(16, 0.75f, true);
    }

    /** 命中刷新访问时间；脏条目过期仍返回，干净条目过期按 miss 返回 null。 */
    public synchronized V get(K key, long now) {
        Entry<V> e = map.get(key);
        if (e == null) {
            return null;
        }
        if (expired(e, now) && !e.dirty) {
            return null; // 干净过期条目：留给 evict 摘除，数据在冷区
        }
        e.lastAccessNanos = now;
        return e.value;
    }

    /** 与 {@link #get} 同口径的存在判定（脏条目过期仍算存在）。 */
    public synchronized boolean containsKey(K key, long now) {
        Entry<V> e = map.get(key);
        return e != null && (!expired(e, now) || e.dirty);
    }

    /** 插入/覆盖：存在则替换值 + dirty + 保鲜。 */
    public synchronized void put(K key, V value, boolean dirty, long now) {
        map.remove(key); // 重放访问序（LinkedHashMap 已有该语义，但换 Entry 对象须先移除）
        map.put(key, new Entry<>(value, now, dirty));
    }

    /** 移除并返回旧值；不存在返回 null。 */
    public synchronized V remove(K key) {
        Entry<V> e = map.remove(key);
        return e == null ? null : e.value;
    }

    public synchronized void clear() {
        map.clear();
    }

    public synchronized int size() {
        return map.size();
    }

    /** 全部条目快照（checkpoint 迭代用；含过期条目）。 */
    public synchronized List<Map.Entry<K, Entry<V>>> snapshot() {
        return new ArrayList<>(map.entrySet());
    }

    /** 存活条目快照（扫描用）：排除「过期且干净」的条目。 */
    public synchronized List<Map.Entry<K, Entry<V>>> snapshotLive(long now) {
        List<Map.Entry<K, Entry<V>>> out = new ArrayList<>(map.size());
        for (Map.Entry<K, Entry<V>> me : map.entrySet()) {
            Entry<V> e = me.getValue();
            if (!expired(e, now) || e.dirty) {
                out.add(me);
            }
        }
        return out;
    }

    /**
     * 摘除过期条目 + LRU 溢出条目，各回调 {@code onEvict}（脏条目回调写回冷区）。
     *
     * @return 摘除条目数
     */
    public synchronized int evict(int maxEntries, long now, BiConsumer<K, Entry<V>> onEvict) {
        int cap = Math.max(1, maxEntries);
        int evicted = 0;
        Iterator<Map.Entry<K, Entry<V>>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<K, Entry<V>> me = it.next();
            if (expired(me.getValue(), now)) {
                it.remove();
                if (onEvict != null) {
                    onEvict.accept(me.getKey(), me.getValue());
                }
                evicted++;
            }
        }
        while (map.size() > cap) {
            Iterator<Map.Entry<K, Entry<V>>> lit = map.entrySet().iterator();
            Map.Entry<K, Entry<V>> first = lit.next();
            lit.remove();
            if (onEvict != null) {
                onEvict.accept(first.getKey(), first.getValue());
            }
            evicted++;
        }
        return evicted;
    }

    private boolean expired(Entry<V> e, long now) {
        return ttlNanos > 0 && (now - e.lastAccessNanos) >= ttlNanos;
    }
}
