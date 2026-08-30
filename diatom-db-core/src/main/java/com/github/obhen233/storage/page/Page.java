package com.github.obhen233.storage.page;

/**
 * 页：数据库最小 I/O 单元。
 * <p>
 * 内存表示 = {@code pageId} + 固定大小字节数组（含页头）+ 脏标记 + pin 计数。
 */
public final class Page {

    private final long pageId;
    private final byte[] data;
    private volatile boolean dirty;
    private final java.util.concurrent.atomic.AtomicInteger pinCount = new java.util.concurrent.atomic.AtomicInteger();

    public Page(long pageId, int pageSize) {
        this.pageId = pageId;
        this.data = new byte[pageSize];
    }

    public long pageId() {
        return pageId;
    }

    public int pageSize() {
        return data.length;
    }

    /** 页字节数据（含页头），直接读写。 */
    public byte[] data() {
        return data;
    }

    public boolean isDirty() {
        return dirty;
    }

    public void setDirty(boolean dirty) {
        this.dirty = dirty;
    }

    public void markDirty() {
        this.dirty = true;
    }

    /** 原子 pin：读锁快路径下多个读者并发递增不丢计数。 */
    public void pin() {
        pinCount.incrementAndGet();
    }

    /** 原子 unpin，返回新 pin 计数（CAS 循环；已是 0 则保持并返回 0）。 */
    public int unpin() {
        int cur = pinCount.get();
        while (cur > 0) {
            if (pinCount.compareAndSet(cur, cur - 1)) {
                return cur - 1;
            }
            cur = pinCount.get();
        }
        return 0;
    }

    public int pinCount() {
        return pinCount.get();
    }

    /** 页头只读视图（不拷贝数据）。 */
    public PageHeaderView header() {
        return new PageHeaderView();
    }

    @Override
    public String toString() {
        return "Page{id=" + pageId + ", size=" + data.length + ", dirty=" + dirty + ", pin=" + pinCount + "}";
    }

    /** 页头视图：通过静态方法访问本页字节数组中的页头字段。 */
    public final class PageHeaderView {
        public byte type() {
            return PageHeader.readPageType(data);
        }

        public int freeSpaceOffset() {
            return PageHeader.readFreeSpaceOffset(data);
        }

        public boolean checksumValid() {
            return PageHeader.verifyChecksum(data);
        }
    }
}
