package com.github.obhen233.sync;

import com.github.obhen233.backup.BinlogEntry;
import com.github.obhen233.backup.BinlogManager;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowCodec;
import com.github.obhen233.type.Schema;

import java.io.IOException;
import java.util.List;

/**
 * 源端变更读取（P30 慢吐）：从引擎 binlog 读已提交变更，解码行/表结构。
 * <p>
 * 位点语义：{@link #read(long, long)} = {@code binlog.readRange(fromLsn, toLsn, 0, 0)}，
 * 即 {@code (fromLsn, toLsn]} 左开右闭。SyncEngine 只同步到 {@link #durablePosition()}
 * （已 fsync 水位），保证批内崩溃丢失的未落盘记录不被同步（无 phantom）。
 */
public final class ChangeReader {

    private final StorageEngine source;
    private final BinlogManager binlog;

    /** 要求源引擎启用 binlog（{@link StorageEngine#binlogManager()} 非 null）。 */
    public ChangeReader(StorageEngine source) {
        this.source = source;
        this.binlog = source.binlogManager();
        if (binlog == null) {
            throw new IllegalArgumentException(
                    "source engine " + source.engineName() + " has no binlog (binlogManager() == null)");
        }
    }

    /** 读取 {@code (fromLsn, toLsn]} 的已提交变更。 */
    public List<BinlogEntry> read(long fromLsn, long toLsn) throws IOException {
        return binlog.readRange(fromLsn, toLsn, 0, 0);
    }

    /** 解码记录变更后行镜像（DELETE 的 value 为 null → 返回 null）。 */
    public Row decodeRow(BinlogEntry e) {
        return e.value() == null ? null : RowCodec.decodeRow(e.value());
    }

    /** 源表当前表结构。 */
    public Schema schema(String table) {
        return source.schema(table);
    }

    /** 源引擎 binlog 管理器。 */
    public BinlogManager binlog() {
        return binlog;
    }

    /** 已落盘水位（SyncEngine 同步上限，防 phantom）。 */
    public long durablePosition() {
        return binlog.durablePosition();
    }

    /** 当前最大已写位点（全量迁移结束写此水位供增量续传）。 */
    public long position() {
        return binlog.position();
    }
}
