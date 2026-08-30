package com.github.obhen233.storage.buffer;

/**
 * Clock（二次机会）替换器：环形数组 + 引用位（reference bit）。
 * <p>
 * 只追踪可逐出帧。{@code unpin} 置引用位并加入，{@code pin} 移出；
 * {@link #victim()} 从指针位置扫描，遇到引用位为 1 的帧清 0 后放行（给第二次机会），
 * 遇到引用位为 0 的帧直接逐出。
 * <p>
 * 数组容量 = 缓冲池帧数。由调用方保证：同一帧至多一个槽位，unpin 时必有一个空槽
 * （刚被 unpin 的帧此前处于 pin 状态、不在数组中，故数组占用 ≤ 容量 - 1）。
 */
final class ClockReplacer implements Replacer {

    private final int[] frames;   // 槽内帧号，-1 = 空
    private final boolean[] ref;  // 引用位
    private final int capacity;
    private int hand;             // 时钟指针
    private int size;

    ClockReplacer(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive: " + capacity);
        }
        this.capacity = capacity;
        this.frames = new int[capacity];
        this.ref = new boolean[capacity];
        for (int i = 0; i < capacity; i++) {
            frames[i] = -1;
        }
    }

    @Override
    public synchronized void pin(int frameId) {
        for (int i = 0; i < capacity; i++) {
            if (frames[i] == frameId) {
                frames[i] = -1;
                ref[i] = false;
                size--;
                return;
            }
        }
    }

    @Override
    public synchronized void unpin(int frameId) {
        for (int i = 0; i < capacity; i++) {
            if (frames[i] == frameId) {
                ref[i] = true; // 已存在：刷新引用位
                return;
            }
        }
        int slot = findEmptySlot();
        if (slot < 0) {
            throw new IllegalStateException("clock replacer full, frameId=" + frameId);
        }
        frames[slot] = frameId;
        ref[slot] = true;
        size++;
    }

    @Override
    public synchronized int victim() {
        if (size == 0) {
            return -1;
        }
        // 至多两轮：第一轮把引用位全清 0，第二轮必然命中引用位为 0 的占用槽。
        for (int i = 0; i < capacity * 2; i++) {
            int slot = hand;
            hand = (hand + 1) % capacity;
            int id = frames[slot];
            if (id < 0) {
                continue;
            }
            if (ref[slot]) {
                ref[slot] = false; // 第二次机会
                continue;
            }
            frames[slot] = -1;
            size--;
            return id;
        }
        return -1; // 不可达（size > 0）
    }

    @Override
    public synchronized int size() {
        return size;
    }

    private int findEmptySlot() {
        for (int i = 0; i < capacity; i++) {
            int slot = (hand + i) % capacity;
            if (frames[slot] < 0) {
                return slot;
            }
        }
        return -1;
    }
}
