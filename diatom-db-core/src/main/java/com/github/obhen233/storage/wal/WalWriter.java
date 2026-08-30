package com.github.obhen233.storage.wal;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.common.FileUtil;
import com.github.obhen233.engine.row.RowCodec;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.CRC32;

/**
 * WAL 追加写器：{@link FileChannel} 顺序追加，写后由调用方 {@link #force()} 落盘（fsync）。
 * <p>
 * 帧格式：{@code [int payloadLen][int crc32][payload]}，payload = {@link RowCodec#encodeWalEntry(WalEntry)}。
 * {@link #truncate()} 供检查点后日志重写。与 {@link WalReader} 配对。
 */
public final class WalWriter implements AutoCloseable {

    private final FileChannel channel;
    private long size;

    /** #24/#39 测试钩子：force 调用次数（WAL 落盘计数）。 */
    public static final AtomicLong forceCalls = new AtomicLong();

    public WalWriter(Path file, boolean append) throws IOException {
        FileUtil.ensureParent(file);
        this.channel = FileChannel.open(file,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        if (append) {
            size = Files.size(file);
            channel.position(size);
        } else {
            channel.truncate(0);
            size = 0;
        }
    }

    /** 追加一条记录（缓冲；随后 {@link #force()} 落盘）。 */
    public synchronized void append(WalEntry e) throws IOException {
        byte[] payload = RowCodec.encodeWalEntry(e);
        byte[] frame = new byte[8 + payload.length];
        ByteUtil.writeInt(frame, 0, payload.length);
        CRC32 crc = new CRC32();
        crc.update(payload);
        ByteUtil.writeInt(frame, 4, (int) crc.getValue());
        System.arraycopy(payload, 0, frame, 8, payload.length);
        writeFully(ByteBuffer.wrap(frame));
        size += 8 + payload.length;
    }

    /** 强制落盘（flush + fsync）。 */
    public synchronized void force() throws IOException {
        forceCalls.incrementAndGet();
        channel.force(true);
    }

    /** 截断日志（检查点后重写；channel 复用，位置回到 0）。 */
    public synchronized void truncate() throws IOException {
        channel.truncate(0);
        channel.position(0);
        size = 0;
        channel.force(true);
    }

    /** 已写字节数（下条记录起始偏移）。 */
    public long size() {
        return size;
    }

    @Override
    public synchronized void close() throws IOException {
        channel.close();
    }

    private void writeFully(ByteBuffer buf) throws IOException {
        while (buf.hasRemaining()) {
            channel.write(buf);
        }
    }
}
