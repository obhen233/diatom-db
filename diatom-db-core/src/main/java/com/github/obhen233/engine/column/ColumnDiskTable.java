package com.github.obhen233.engine.column;

import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.type.Schema;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * col_disk 单表状态：Base Blocks（不可变列块）+ Delta MemTable + PkIndex + DeleteBitmap。
 * <p>
 * 版本语义：块不可变；UPDATE 在 delta 记录新版本，flush 时写新块并让 {@link PkIndex}
 * 指向新位置（旧块版本变陈旧）；DELETE 移除 PkIndex 并记入 {@code deletedPks}
 * （稀疏 Delete Bitmap，checkpoint 持久化）。扫描以 PkIndex 为「当前版本」判据，
 * 陈旧/已删行自然跳过。
 */
final class ColumnDiskTable {

    final Schema schema;
    /** 不可变列块（按下标序；blockIdx = list index）。 */
    final List<BaseBlock> blocks = new ArrayList<>();
    /** pk → 最新版本位置。 */
    final PkIndex pkIndex = new PkIndex();
    /** 稀疏删除位图（已删除主键集；checkpoint 持久化）。 */
    final Set<PK> deletedPks = new HashSet<>();
    /** Delta 写入层（MemTable）。 */
    final DeltaMemTable delta = new DeltaMemTable();

    ColumnDiskTable(Schema schema) {
        this.schema = schema;
    }

    /**
     * 物化当前可见全量行（MergeReader）：基块当前版本（按块/行序）+ delta 覆盖/新增。
     * 跳过：delta 已覆盖、已删除（PkIndex 无条目）、陈旧版本（PkIndex 指向别处）。
     */
    List<Row> materializeRows() {
        List<Row> rows = new ArrayList<>(estimatedRows());
        for (int bi = 0; bi < blocks.size(); bi++) {
            BaseBlock b = blocks.get(bi);
            for (int o = 0; o < b.rowCount; o++) {
                byte[] pkBytes = b.pkAt(o);
                if (pkBytes == null) {
                    continue;
                }
                PK pk = new PK(pkBytes);
                if (delta.contains(pk)) {
                    continue; // 被 delta 覆盖
                }
                PkIndex.PkLoc loc = pkIndex.get(pk);
                if (loc == null) {
                    continue; // 已删除
                }
                if (loc.blockIdx != bi || loc.ordinal != o) {
                    continue; // 陈旧版本（更新后旧块里的旧行）
                }
                rows.add(b.rowAt(schema, o));
            }
        }
        for (Row r : delta.values()) {
            rows.add(r);
        }
        return rows;
    }

    /** 当前行数 = 基存活（PkIndex）+ delta 新增键。 */
    int rowCount() {
        int count = pkIndex.size();
        for (PK pk : delta.keySet()) {
            if (!pkIndex.contains(pk)) {
                count++;
            }
        }
        return count;
    }

    /** 扫描用容量估计。 */
    private int estimatedRows() {
        int base = 0;
        for (BaseBlock b : blocks) {
            base += b.rowCount;
        }
        return base + delta.size();
    }

    /** 收集全部存活行（compaction 用）：基当前版本 + delta，序与扫描一致。 */
    List<Row> collectLiveRows() {
        return materializeRows();
    }
}
