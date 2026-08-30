package com.github.obhen233.txn;

import com.github.obhen233.engine.Row;

/**
 * 行版本：某事务对某主键的一次写入（P9 MVCC 版本链元素）。
 * <p>
 * 不可变对象：{@code creatorTxn} 与 {@code row} 均为 final。{@code row == null} 表示墓碑
 * （DELETE）：该版本对应的行已被删除。可见性由 {@link RowVersionStore} 依
 * {@code creatorTxn} 的提交状态与读者快照判定，本类不参与判定。
 */
public final class Version {

    /** 创建该版本的事务号。 */
    public final long creatorTxn;

    /** 行数据；{@code null} = DELETE 墓碑。 */
    public final Row row;

    public Version(long creatorTxn, Row row) {
        this.creatorTxn = creatorTxn;
        this.row = row;
    }

    @Override
    public String toString() {
        return "Version(creator=" + creatorTxn + ", " + (row == null ? "<tombstone>" : row) + ')';
    }
}
