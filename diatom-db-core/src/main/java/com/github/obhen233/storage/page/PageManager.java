package com.github.obhen233.storage.page;

import java.io.IOException;
import java.nio.file.Path;

/**
 * 页管理器：负责页的分配、读取、写入与释放（封装 {@link DatabaseFile}，并做校验）。
 */
public final class PageManager implements AutoCloseable {

    public static final int DEFAULT_PAGE_SIZE = 8192;

    private final DatabaseFile file;

    public PageManager(DatabaseFile file) {
        this.file = file;
    }

    public static PageManager create(Path path) throws IOException {
        return create(path, DEFAULT_PAGE_SIZE);
    }

    public static PageManager create(Path path, int pageSize) throws IOException {
        return new PageManager(DatabaseFile.create(path, pageSize));
    }

    public static PageManager open(Path path) throws IOException {
        return open(path, DEFAULT_PAGE_SIZE);
    }

    public static PageManager open(Path path, int pageSize) throws IOException {
        return new PageManager(DatabaseFile.open(path, pageSize));
    }

    public int pageSize() {
        return file.pageSize();
    }

    public long totalPages() {
        return file.totalPages();
    }

    public long freePageHead() {
        return file.freePageHead();
    }

    /** 分配一个新页，初始化为 DATA 类型。 */
    public synchronized Page allocatePage() throws IOException {
        long pageId = file.allocatePage();
        Page page = new Page(pageId, file.pageSize());
        PageHeader.init(page.data(), PageHeader.PAGE_TYPE_DATA);
        return page;
    }

    /** 读取页并校验魔数与校验和。 */
    public synchronized Page readPage(long pageId) throws IOException {
        Page page = new Page(pageId, file.pageSize());
        file.readPage(pageId, page.data());
        if (!PageHeader.isValid(page.data())) {
            throw new IOException("Corrupted page header, pageId=" + pageId);
        }
        if (!PageHeader.verifyChecksum(page.data())) {
            throw new IOException("Checksum mismatch, pageId=" + pageId);
        }
        return page;
    }

    /** 写页：计算并写入校验和后落盘。 */
    public synchronized void writePage(Page page) throws IOException {
        PageHeader.computeAndWriteChecksum(page.data());
        file.writePage(page.pageId(), page.data());
        page.setDirty(false);
    }

    /** 释放页到空闲链表。 */
    public synchronized void freePage(long pageId) throws IOException {
        file.freePage(pageId);
    }

    public void flush() throws IOException {
        file.flush();
    }

    public void close() throws IOException {
        file.close();
    }
}
