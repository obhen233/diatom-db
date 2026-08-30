package com.github.obhen233.backup;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.common.FileUtil;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.zip.CRC32;

/**
 * binlog 追加写器：{@link FileChannel} 顺序追加，写后由调用方 {@link #force()} 落盘（fsync）。
 * <p>
 * 帧格式：{@code [int payloadLen][int crc32][payload]}，payload = {@link BinlogEntry#encode()}。
 * 与 {@link BinlogWriter} 配对的读器为 {@link BinlogReader}。此帧格式与 WAL 相同
 * （小端长度前缀 + CRC），但载荷编码是 binlog 专用（含提交时间戳）。
 */
public final class BinlogWriter implements AutoCloseable {

    private final FileChannel channel;
    private long size;

    public BinlogWriter(Path file, boolean append) throws IOException {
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
    public synchronized void append(BinlogEntry e) throws IOException {
        byte[] payload = e.encode();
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
