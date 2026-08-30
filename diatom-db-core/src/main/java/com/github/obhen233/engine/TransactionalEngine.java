package com.github.obhen233.engine;

import java.io.IOException;

/**
 * 事务性存储引擎的可选接口（P6 row_disk 实现；P9 将形式化为完整事务/MVCC）。
 * <p>
 * 事务语义（P6 简化版，单活动事务）：
 * <ul>
 *   <li>{@link #begin()} 开启事务；事务内的 DML（走 {@link StorageEngine} 的同名方法，
 *       由引擎根据是否在事务中自动路由）对其它连接不可见；</li>
 *   <li>{@link #commit()} 提交：先强制 COMMIT 日志落盘，再把变更应用到数据层
 *       （deferred-write，保证未提交变更永不落盘 = no-steal）；</li>
 *   <li>{@link #rollback()} 回滚：丢弃事务内变更（数据层从未写入，无需补偿）。</li>
 * </ul>
 */
public interface TransactionalEngine {

    /** 开启事务，返回事务号。已在事务中抛 {@link IllegalStateException}。 */
    long begin() throws IOException;

    /** 提交当前事务。无活动事务抛 {@link IllegalStateException}。 */
    void commit() throws IOException;

    /** 回滚当前事务。无活动事务抛 {@link IllegalStateException}。 */
    void rollback() throws IOException;

    /** 是否存在活动事务。 */
    boolean inTransaction();

    /**
     * 语句开始（#23 B2）：READ_COMMITTED 下每条 SQL 语句开始时刷新一次快照，使语句内所有读取
     * 共享同一快照（语句级一致性）。默认 no-op（row_disk 无 MVCC 快照）；row_mvcc 覆写为
     * 刷新当前事务快照。
     */
    default void beginStatement() {
    }

    /**
     * 语句级回滚（#25 B3）：撤销当前语句内已写入的变更，事务保持活动——对齐 MySQL 语句级原子性
     * （显式事务内多行 DML 任一行失败，仅回滚该语句自己的改动）。默认 no-op；row_mvcc 覆写为
     * 移除本语句压入的 MVCC 版本，row_disk 覆写为恢复本语句前的 overlay。
     */
    default void rollbackStatement() {
    }
}
