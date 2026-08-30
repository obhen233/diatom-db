package com.github.obhen233.storage.buffer;

import com.github.obhen233.storage.page.Page;
import com.github.obhen233.storage.page.PageManager;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 缓冲池：将热点数据页缓存在内存帧数组，极大减少磁盘 I/O —— 存储引擎的性能核心。
 * <p>
 * 结构：
 * <ul>
 *   <li>帧数组 {@code frames[capacity]}，一帧 {@link BufferFrame} 持有一页；空闲帧入 {@code freeFrames} 队列。</li>
 *   <li>页表 {@code pageId -> frameIndex}（{@link HashMap}）。</li>
 *   <li>替换器 {@link Replacer}（默认 Clock，可选 LRU）只追踪可逐出（pin=0）帧。</li>
 *   <li>并发：{@link ReentrantReadWriteLock} —— {@link #fetch} 命中走读锁快路径，未命中升级写锁做加载/淘汰。</li>
 * </ul>
 * 语义约定：
 * <ul>
 *   <li>{@link #fetch} 返回的页 pin=1，调用方用完须 {@link #unpin}（pin 归零后可逐出）；</li>
 *   <li>{@link #writePage} = 标记脏 + unpin（写后即释放）；</li>
 *   <li>{@link #allocatePage} 返回 **pin=0 的脏页且暂不入替换器**：语义为「预留帧」，防止分裂等
 *       中间 I/O 把它逐出；调用方写完（{@link #writePage}/{@link #unpin}）后即变为可逐出。</li>
 *   <li>逐出脏页时写回磁盘（{@link DiskManager#write} 计算校验和）。</li>
 * </ul>
 * 命中/未命中计数（{@link #hits}/{@link #misses}）供性能验收，不测墙钟时间。
 */
public final class BufferPool implements AutoCloseable {

    /** 默认帧数（对应 P3 验收「128 帧」）。 */
    public static final int DEFAULT_CAPACITY = 128;
    /** 默认替换策略。 */
    public static final String DEFAULT_POLICY = "clock";

    private final DiskManager disk;
    private final int pageSize;
    private final int capacity;
    private final String policy;
    private final BufferFrame[] frames;
    private final Map<Long, Integer> pageTable;
    private final Deque<Integer> freeFrames;
    private final Replacer replacer;
    private final ReentrantReadWriteLock rwlock = new ReentrantReadWriteLock();
    private final ReentrantReadWriteLock.ReadLock readLock = rwlock.readLock();
    private final ReentrantReadWriteLock.WriteLock writeLock = rwlock.writeLock();
    private long hits;
    private long misses;
    private boolean closed;

    private BufferPool(DiskManager disk, int capacity, Replacer replacer, String policy) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive: " + capacity);
        }
        this.disk = disk;
        this.pageSize = disk.pageSize();
        this.capacity = capacity;
        this.policy = policy;
        this.frames = new BufferFrame[capacity];
        for (int i = 0; i < capacity; i++) {
            frames[i] = new BufferFrame(i);
        }
        this.pageTable = new HashMap<>();
        this.freeFrames = new ArrayDeque<>();
        for (int i = capacity - 1; i >= 0; i--) {
            freeFrames.add(i);
        }
        this.replacer = replacer;
    }

    // ==================== 工厂 ====================

    /** 新建缓冲池（新建数据文件）。 */
    public static BufferPool create(Path path, int pageSize, int capacity) throws IOException {
        return create(path, pageSize, capacity, DEFAULT_POLICY);
    }

    /** 新建缓冲池，指定替换策略（"clock" / "lru"）。策略非法时在打开文件前抛出。 */
    public static BufferPool create(Path path, int pageSize, int capacity, String policy) throws IOException {
        Replacer replacer = newReplacer(policy, capacity);
        DiskManager disk = new DiskManager(PageManager.create(path, pageSize));
        return new BufferPool(disk, capacity, replacer, policy);
    }

    /** 打开既有数据文件，默认帧数。 */
    public static BufferPool open(Path path) throws IOException {
        return open(path, DEFAULT_CAPACITY);
    }

    /** 打开既有数据文件，指定帧数。 */
    public static BufferPool open(Path path, int capacity) throws IOException {
        return open(path, capacity, DEFAULT_POLICY);
    }

    /** 打开既有数据文件，指定帧数与替换策略。策略非法时在打开文件前抛出。 */
    public static BufferPool open(Path path, int capacity, String policy) throws IOException {
        Replacer replacer = newReplacer(policy, capacity);
        DiskManager disk = new DiskManager(PageManager.open(path));
        return new BufferPool(disk, capacity, replacer, policy);
    }

    // ==================== 访问 ====================

    /**
     * 获取页并 pin（pin 计数 +1）。未命中则从磁盘加载到一帧（必要时逐出可逐出帧）。
     * 调用方用完须 {@link #unpin(long)}。
     */
    public Page fetch(long pageId) throws IOException {
        if (closed) {
            throw new IllegalStateException("buffer pool closed");
        }
        // 快路径：读锁 + 页表命中
        readLock.lock();
        try {
            Integer idx = pageTable.get(pageId);
            if (idx != null) {
                BufferFrame f = frames[idx];
                pinFrame(f, idx);
                hits++;
                return f.page;
            }
        } finally {
            readLock.unlock();
        }
        // 慢路径：升级写锁，重新查表后加载
        writeLock.lock();
        try {
            Integer idx = pageTable.get(pageId);
            if (idx != null) {
                BufferFrame f = frames[idx];
                pinFrame(f, idx);
                hits++;
                return f.page;
            }
            BufferFrame f = evictOrAllocate();
            f.page = new Page(pageId, pageSize);
            try {
                disk.read(pageId, f.page.data());
            } catch (IOException | RuntimeException e) {
                f.page = null; // 加载失败：归还帧，避免孤儿帧
                freeFrames.add(f.index);
                throw e;
            }
            f.page.pin();
            pageTable.put(pageId, f.index);
            misses++;
            return f.page;
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * 释放页的 pin；归零后该帧可被替换器逐出。
     * <p>
     * #32 B3：读锁（原写锁）——unpin 是轻量元数据操作，读锁让并发 fetch 快路径不被串行化。
     * 计数→替换器转移在 {@link #unpinFrame} 中于 replacer 监视器上原子完成，保证
     * 「帧在替换器 ⟺ pin=0」不变量（与读锁下并发的 {@link #pinFrame} 互斥）。
     */
    public void unpin(long pageId) {
        readLock.lock();
        try {
            if (closed) {
                return;
            }
            Integer idx = pageTable.get(pageId);
            if (idx == null) {
                return; // 已被逐出/释放，忽略
            }
            unpinFrame(frames[idx], idx);
        } finally {
            readLock.unlock();
        }
    }

    /** 将页标记为脏并释放（写后即释放）。调用方须持有该页（fetch/allocate 所得）。 */
    public void writePage(Page page) {
        writeLock.lock();
        try {
            Integer idx = pageTable.get(page.pageId());
            if (idx == null) {
                throw new IllegalStateException("writePage for page not in pool: " + page.pageId());
            }
            BufferFrame f = frames[idx];
            if (f.page != page) {
                // 防御：调用方传入的是另一个 Page 对象，把字节同步进帧缓存
                System.arraycopy(page.data(), 0, f.page.data(), 0, pageSize);
            }
            f.page.markDirty();
            unpinFrame(f, idx);
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * 分配新页并缓存。返回的页 **pin=0 且暂不可逐出**（预留帧语义，见类注释），
     * 脏标记已置位（逐出时写回磁盘保证页存在）。写完调用 {@link #writePage(Page)} 或 {@link #unpin} 后变为可逐出。
     */
    public Page allocatePage() throws IOException {
        writeLock.lock();
        try {
            // 先确保有帧可用（可逐出帧/空闲帧），再分配磁盘页：若所有帧都被 pin，
            // 直接抛错而不泄漏已分配的磁盘页。
            BufferFrame f = evictOrAllocate();
            long pageId;
            try {
                pageId = disk.allocate();
            } catch (IOException | RuntimeException e) {
                freeFrames.add(f.index); // 帧被征用但磁盘分配失败：归还空闲池
                throw e;
            }
            f.page = new Page(pageId, pageSize);
            f.page.markDirty();
            pageTable.put(pageId, f.index);
            return f.page;
        } finally {
            writeLock.unlock();
        }
    }

    /** 释放页：从缓存移除（帧归还空闲池）并释放磁盘页。 */
    public void freePage(long pageId) throws IOException {
        writeLock.lock();
        try {
            Integer idx = pageTable.remove(pageId);
            if (idx != null) {
                BufferFrame f = frames[idx];
                replacer.pin(idx); // 从可逐出集合移出（若有）
                f.page = null;
                freeFrames.add(idx);
            }
            disk.free(pageId);
        } finally {
            writeLock.unlock();
        }
    }

    // ==================== 刷盘 / 关闭 ====================

    /** 写回全部脏页并强制落盘。 */
    public void flush() throws IOException {
        writeLock.lock();
        try {
            for (int i = 0; i < capacity; i++) {
                BufferFrame f = frames[i];
                if (f.page != null && f.page.isDirty()) {
                    disk.write(f.page.pageId(), f.page.data());
                    f.page.setDirty(false);
                }
            }
            disk.flush();
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public void close() throws IOException {
        writeLock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
        } finally {
            writeLock.unlock();
        }
        try {
            flush();
        } finally {
            disk.close();
        }
    }

    // ==================== 元信息 / 统计 ====================

    public int pageSize() {
        return pageSize;
    }

    public int capacity() {
        return capacity;
    }

    public String policy() {
        return policy;
    }

    public long totalPages() {
        return disk.totalPages();
    }

    public long hits() {
        return hits;
    }

    public long misses() {
        return misses;
    }

    public long accessCount() {
        return hits + misses;
    }

    /** 未命中率 [0,1]；无访问返回 0。 */
    public double missRate() {
        long total = hits + misses;
        return total == 0 ? 0.0 : (double) misses / total;
    }

    // ==================== 内部工具 ====================

    /**
     * #32 B3：原子 pin 转移——计数 0→1 时从可逐出集移除，再递增计数。
     * 在 replacer 监视器上串行化，与读锁下并发的 {@link #unpinFrame} 互斥，保证
     * 「帧在替换器 ⟺ pin=0」不变量：不存在「已 pin 却仍可逐出」或「pin=0 却不可逐出」的帧。
     */
    private void pinFrame(BufferFrame f, int idx) {
        synchronized (replacer) {
            if (f.page.pinCount() == 0) {
                replacer.pin(idx);
            }
            f.page.pin();
        }
    }

    /**
     * #32 B3：原子 unpin 转移——递减计数，归零时加入可逐出集。与 {@link #pinFrame} 同一监视器。
     * 依赖 {@link Page#unpin()} 返回新计数，避免「读回计数」与「并入替换器」之间的 TOCTOU 窗口。
     */
    private void unpinFrame(BufferFrame f, int idx) {
        synchronized (replacer) {
            if (f.page.unpin() == 0) {
                replacer.unpin(idx);
            }
        }
    }

    /** 取一帧：优先空闲帧，否则逐出可逐出帧（脏页写回）。调用方须持写锁。 */
    private BufferFrame evictOrAllocate() throws IOException {
        Integer free = freeFrames.poll();
        if (free != null) {
            BufferFrame f = frames[free];
            if (f.page != null) { // 防御：空闲帧不应有页
                pageTable.remove(f.page.pageId());
                f.page = null;
            }
            return f;
        }
        int victim = replacer.victim();
        if (victim < 0) {
            throw new IOException("buffer pool full and no evictable frame (all pinned), capacity=" + capacity);
        }
        BufferFrame vf = frames[victim];
        if (vf.page != null) {
            if (vf.page.isDirty()) {
                disk.write(vf.page.pageId(), vf.page.data());
            }
            pageTable.remove(vf.page.pageId());
            vf.page = null;
        }
        return vf;
    }

    private static Replacer newReplacer(String policy, int capacity) {
        if ("lru".equalsIgnoreCase(policy)) {
            return new LRUReplacer(capacity);
        }
        if (!"clock".equalsIgnoreCase(policy)) {
            throw new IllegalArgumentException("unknown replacer policy: " + policy);
        }
        return new ClockReplacer(capacity);
    }
}
