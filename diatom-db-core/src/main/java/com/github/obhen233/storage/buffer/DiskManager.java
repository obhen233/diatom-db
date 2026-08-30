package com.github.obhen233.storage.buffer;

import com.github.obhen233.storage.page.Page;
import com.github.obhen233.storage.page.PageManager;

import java.io.IOException;

/**
 * 磁盘管理器：包装 {@link PageManager}，向缓冲池暴露「缓冲区 ↔ 磁盘」的低层读写原语。
 * <p>
 * 读含魔数与校验和校验、写自动计算并写入校验和（复用 {@link PageManager} 语义）。
 * 为避免缓冲池在帧内预分配的 {@code byte[]} 与 {@link Page} 之间反复拷贝，
 * 本类以「目标缓冲区」为接口：读入指定 {@code byte[]}、从指定 {@code byte[]} 写出。
 */
final class DiskManager implements AutoCloseable {

    private final PageManager pm;

    DiskManager(PageManager pm) {
        this.pm = pm;
    }

    int pageSize() {
        return pm.pageSize();
    }

    long totalPages() {
        return pm.totalPages();
    }

    /** 分配一个新页，返回页号（磁盘已扩展，页内容待写）。 */
    long allocate() throws IOException {
        return pm.allocatePage().pageId();
    }

    /** 读页到目标缓冲（含魔数/校验和校验）。 */
    void read(long pageId, byte[] buf) throws IOException {
        Page p = pm.readPage(pageId);
        System.arraycopy(p.data(), 0, buf, 0, buf.length);
    }

    /** 将缓冲写回磁盘（计算并写入校验和）。 */
    void write(long pageId, byte[] buf) throws IOException {
        Page p = new Page(pageId, buf.length);
        System.arraycopy(buf, 0, p.data(), 0, buf.length);
        pm.writePage(p);
    }

    /** 释放页到空闲链表。 */
    void free(long pageId) throws IOException {
        pm.freePage(pageId);
    }

    void flush() throws IOException {
        pm.flush();
    }

    @Override
    public void close() throws IOException {
        pm.close();
    }
}
