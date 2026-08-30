package com.github.obhen233.storage.page;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 数据文件：文件头 + 固定大小页序列，基于 {@link FileChannel} 随机读写。
 * <p>
 * 文件头布局（24 字节）：
 * <pre>
 *   offset 0:  magic        (4 字节)  魔数，标识 diatom-db 数据文件
 *   offset 4:  version      (2 字节)  格式版本
 *   offset 6:  pageSize     (2 字节)  页大小（字节）
 *   offset 8:  totalPages   (8 字节)  已分配页总数（含空闲页）
 *   offset 16: freePageHead (8 字节)  空闲页链表头，-1 表示空
 * </pre>
 * 页偏移：{@link #FILE_HEADER_SIZE} + pageId * pageSize。
 */
public final class DatabaseFile implements Closeable {

    public static final int FILE_HEADER_SIZE = 24;
    public static final int MAGIC = 0x44494E46; // "DINF"
    public static final int VERSION = 1;

    /** #39 测试钩子：页文件 fsync 调用次数（#39 后仅 flush() 触发 channel.force）。 */
    public static final AtomicLong fsyncCalls = new AtomicLong();

    private final Path path;
    private final int pageSize;
    private final FileChannel channel;
    private long totalPages;
    private long freePageHead;

    private DatabaseFile(Path path, int pageSize, FileChannel channel, long totalPages, long freePageHead) {
        this.path = path;
        this.pageSize = pageSize;
        this.channel = channel;
        this.totalPages = totalPages;
        this.freePageHead = freePageHead;
    }

    /** 打开已存在的数据库文件。 */
    public static DatabaseFile open(Path path, int pageSize) throws IOException {
        FileChannel ch = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE);
        try {
            ByteBuffer hdr = ByteBuffer.allocate(FILE_HEADER_SIZE);
            readFully(ch, 0, hdr);
            hdr.flip();
            int magic = hdr.getInt();
            int version = hdr.getShort();
            int filePageSize = hdr.getShort();
            long total = hdr.getLong();
            long freeHead = hdr.getLong();
            if (magic != MAGIC) {
                throw new IOException("Not a diatom-db data file: " + path);
            }
            if (version != VERSION) {
                throw new IOException("Unsupported file version: " + version + " (" + path + ")");
            }
            if (filePageSize != pageSize) {
                throw new IOException("Page size mismatch: file=" + filePageSize + ", expected=" + pageSize + " (" + path + ")");
            }
            return new DatabaseFile(path, pageSize, ch, total, freeHead);
        } catch (IOException | RuntimeException e) {
            ch.close();
            throw e;
        }
    }

    /** 创建（或截断重建）数据库文件。 */
    public static DatabaseFile create(Path path, int pageSize) throws IOException {
        if (pageSize < PageHeader.HEADER_SIZE + 1) {
            throw new IllegalArgumentException("Page size too small: " + pageSize);
        }
        FileChannel ch = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.READ, StandardOpenOption.WRITE);
        DatabaseFile f = new DatabaseFile(path, pageSize, ch, 0, -1L);
        f.writeFileHeader();
        return f;
    }

    public Path path() {
        return path;
    }

    public int pageSize() {
        return pageSize;
    }

    public long totalPages() {
        return totalPages;
    }

    public long freePageHead() {
        return freePageHead;
    }

    /** 写文件头。{@link #39} 后不再在此 fsync —— 页头/页分配随写延迟到 flush/checkpoint/close
     *  统一落盘（WAL 是持久性权威，恢复重放会修复陈旧树文件）。 */
    private void writeFileHeader() throws IOException {
        ByteBuffer hdr = ByteBuffer.allocate(FILE_HEADER_SIZE);
        hdr.putInt(MAGIC);
        hdr.putShort((short) VERSION);
        hdr.putShort((short) pageSize);
        hdr.putLong(totalPages);
        hdr.putLong(freePageHead);
        hdr.flip();
        writeFully(channel, 0, hdr);
    }

    /** 分配一个新页：优先复用空闲链表，否则追加页。 */
    public synchronized long allocatePage() throws IOException {
        long pageId;
        if (freePageHead >= 0) {
            pageId = freePageHead;
            byte[] buf = new byte[pageSize];
            readPageRaw(pageId, buf);
            freePageHead = PageHeader.readNextFreePageId(buf);
        } else {
            pageId = totalPages;
            ensureCapacity(pageId + 1);
        }
        if (pageId + 1 > totalPages) {
            totalPages = pageId + 1;
        }
        writeFileHeader();
        return pageId;
    }

    /** 释放页到空闲链表（页内容被初始化为 FREE）。 */
    public synchronized void freePage(long pageId) throws IOException {
        checkBounds(pageId);
        byte[] buf = new byte[pageSize];
        readPageRaw(pageId, buf);
        PageHeader.init(buf, PageHeader.PAGE_TYPE_FREE);
        PageHeader.writeNextFreePageId(buf, freePageHead);
        freePageHead = pageId;
        writePageRaw(pageId, buf);
        writeFileHeader();
    }

    public void readPage(long pageId, byte[] buf) throws IOException {
        checkBounds(pageId);
        checkBuffer(buf);
        readPageRaw(pageId, buf);
    }

    public void writePage(long pageId, byte[] buf) throws IOException {
        checkBounds(pageId);
        checkBuffer(buf);
        writePageRaw(pageId, buf);
    }

    /** 强制刷盘。 */
    public void flush() throws IOException {
        fsyncCalls.incrementAndGet();
        channel.force(false);
    }

    private void checkBuffer(byte[] buf) {
        if (buf.length < pageSize) {
            throw new IllegalArgumentException("Buffer too small: " + buf.length + " < " + pageSize);
        }
    }

    private void checkBounds(long pageId) throws IOException {
        if (pageId < 0 || pageId >= totalPages) {
            throw new IOException("Page out of range: " + pageId + " (totalPages=" + totalPages + ")");
        }
    }

    private void readPageRaw(long pageId, byte[] buf) throws IOException {
        readFully(channel, offsetOf(pageId), ByteBuffer.wrap(buf));
    }

    private void writePageRaw(long pageId, byte[] buf) throws IOException {
        writeFully(channel, offsetOf(pageId), ByteBuffer.wrap(buf));
    }

    private long offsetOf(long pageId) {
        return FILE_HEADER_SIZE + pageId * pageSize;
    }

    private void ensureCapacity(long pages) throws IOException {
        long required = FILE_HEADER_SIZE + pages * pageSize;
        long current = channel.size();
        if (required > current) {
            // #39：文件扩容不再逐次 fsync，延迟到 flush/checkpoint/close
            writeFully(channel, required - 1, ByteBuffer.wrap(new byte[] { 0 }));
        }
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }

    private static void readFully(FileChannel ch, long pos, ByteBuffer buf) throws IOException {
        int read = 0;
        while (buf.hasRemaining()) {
            int n = ch.read(buf, pos + read);
            if (n < 0) {
                throw new IOException("Unexpected EOF at position " + (pos + read));
            }
            read += n;
        }
    }

    private static void writeFully(FileChannel ch, long pos, ByteBuffer buf) throws IOException {
        int written = 0;
        while (buf.hasRemaining()) {
            int n = ch.write(buf, pos + written);
            if (n < 0) {
                throw new IOException("Write failed at position " + (pos + written));
            }
            written += n;
        }
    }
}
