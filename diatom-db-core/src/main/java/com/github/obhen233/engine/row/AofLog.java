package com.github.obhen233.engine.row;

import com.github.obhen233.storage.wal.WalEntry;
import com.github.obhen233.storage.wal.WalReader;
import com.github.obhen233.storage.wal.WalWriter;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * 追加式日志（AOF）：row_mem 的崩溃安全持久化（参考 Redis）。
 * <p>
 * 自 P5 起为 {@link WalWriter}/{@link WalReader} 的薄委托：帧格式、torn write 容忍、
 * 字节偏移重放等底层逻辑统一收敛到 storage/wal；本类保留 row_mem 既有公开 API
 * （{@link #append}/{@link #force}/{@link #truncate}/{@link #size}/{@link #close}/{@link #readAll}）。
 */
public final class AofLog implements AutoCloseable {

    private final WalWriter writer;

    public AofLog(Path file, boolean append) throws IOException {
        this.writer = new WalWriter(file, append);
    }

    /** 追加一条记录（同步 + 缓冲；随后 {@link #force()} 落盘）。 */
    public void append(WalEntry e) throws IOException {
        writer.append(e);
    }

    /** 强制落盘（flush + fsync）。 */
    public void force() throws IOException {
        writer.force();
    }

    /** 截断日志（检查点后重写）。 */
    public void truncate() throws IOException {
        writer.truncate();
    }

    /** 当前日志已写字节数。 */
    public long size() {
        return writer.size();
    }

    @Override
    public void close() throws IOException {
        writer.close();
    }

    /** 顺序解析日志，返回起始偏移 {@code >= fromOffset} 的记录（容忍 torn write）。 */
    public static List<WalEntry> readAll(Path file, long fromOffset) throws IOException {
        return WalReader.readAll(file, fromOffset);
    }
}
