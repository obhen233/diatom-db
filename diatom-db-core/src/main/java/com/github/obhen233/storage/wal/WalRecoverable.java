package com.github.obhen233.storage.wal;

/**
 * WAL 恢复目标：提供前向重放（redo）能力。
 * <p>
 * 恢复采用**提交集过滤**（no-steal）：只重放已提交事务与非事务记录，未提交/中止事务
 * 通过排除实现「回滚」。实现方只需把变更应用到数据层即可；BEGIN/COMMIT/ABORT 边界记录
 * 由 {@link Recovery} 过滤，不会回调。
 */
@FunctionalInterface
public interface WalRecoverable {

    /** 前向重放一条数据记录（INSERT/UPDATE/DELETE/CREATE_TABLE/DROP_TABLE）。 */
    void redo(WalEntry entry);
}
