package com.github.obhen233.engine.column;

import com.github.obhen233.engine.PK;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 主键索引：pk → {block_idx, row_ordinal}（col_disk 点查路径）。
 * <p>
 * 语义：仅指向「最新版本」所在块/行（{@link ColumnDiskEngine} 维护：flush 覆盖、
 * delete 移除）。扫描时以此判定基行是否当前版本（陈旧/已删行被跳过）。
 */
final class PkIndex {

    private final ConcurrentHashMap<PK, PkLoc> map = new ConcurrentHashMap<>();

    void put(PK pk, int blockIdx, int ordinal) {
        map.put(pk, new PkLoc(blockIdx, ordinal));
    }

    /** 最新位置；不存在返回 null。 */
    PkLoc get(PK pk) {
        return map.get(pk);
    }

    PkLoc remove(PK pk) {
        return map.remove(pk);
    }

    boolean contains(PK pk) {
        return map.containsKey(pk);
    }

    int size() {
        return map.size();
    }

    void clear() {
        map.clear();
    }

    /** 主键在基中的位置。 */
    static final class PkLoc {
        final int blockIdx;
        final int ordinal;

        PkLoc(int blockIdx, int ordinal) {
            this.blockIdx = blockIdx;
            this.ordinal = ordinal;
        }
    }
}
