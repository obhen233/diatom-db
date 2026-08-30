package com.github.obhen233.storage.buffer;

import java.util.Iterator;
import java.util.LinkedHashMap;

/**
 * LRU（最近最少使用）替换器：{@link LinkedHashMap} 按访问序维护可逐出帧。
 * <p>
 * 只追踪可逐出帧。{@code unpin} 加入（或移动到表尾 = 最近使用），{@code pin} 移出；
 * {@link #victim()} 返回表头（最久未使用）帧。
 */
final class LRUReplacer implements Replacer {

    private final LinkedHashMap<Integer, Boolean> map;

    LRUReplacer(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive: " + capacity);
        }
        // accessOrder=true：迭代序 = 访问序，表头最久、表尾最近
        this.map = new LinkedHashMap<>(capacity, 0.75f, true);
    }

    @Override
    public synchronized void pin(int frameId) {
        map.remove(frameId);
    }

    @Override
    public synchronized void unpin(int frameId) {
        map.put(frameId, Boolean.TRUE);
    }

    @Override
    public synchronized int victim() {
        Iterator<Integer> it = map.keySet().iterator();
        if (!it.hasNext()) {
            return -1;
        }
        int frameId = it.next();
        it.remove();
        return frameId;
    }

    @Override
    public synchronized int size() {
        return map.size();
    }
}
