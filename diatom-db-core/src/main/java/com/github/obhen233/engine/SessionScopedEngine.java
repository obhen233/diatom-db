package com.github.obhen233.engine;

import java.util.concurrent.Callable;

/**
 * 支持连接级（会话级）事务隔离的引擎（P10 row_mvcc；B7 row_disk 扩展）。
 * <p>
 * 实现引擎为每个网络/JDBC 会话持有一个**独立**的事务状态
 * （{@link #newTransactionContext()}）；执行 SQL 时经 {@link #runInSession} 临时
 * 绑定到当前线程，使同线程上不同连接的 BEGIN/COMMIT/ROLLBACK 互不干扰；连接断开时
 * {@link #rollbackSession} 回滚该会话未提交事务。
 * <p>
 * 与 {@link TransactionalEngine}（对当前绑定会话生效的 begin/commit/rollback）配合：
 * 引擎直用（无会话绑定）时退化为默认共享上下文，语义不变。
 *
 * @param <T> 会话事务状态类型
 */
public interface SessionScopedEngine<T> {

    /** 创建独立的会话事务状态（每连接一个实例）。 */
    T newTransactionContext();

    /**
     * 在指定的会话事务状态内执行任务：保存当前线程绑定 → 设置会话状态 → 执行 →
     * finally 恢复原绑定。多连接共享线程时，因设置/执行/恢复是同步的，不同会话的
     * 事件不会交错，事务槽保持隔离。
     *
     * @param ctx  会话事务状态（{@link #newTransactionContext()} 产物）
     * @param task 需在会话上下文中执行的逻辑（如调用 executor.execute(sql)）
     */
    <R> R runInSession(T ctx, Callable<R> task);

    /** 会话事务状态是否存在未提交事务。 */
    boolean inTransaction(T ctx);

    /** 回滚指定会话的未提交事务（连接断开时调用；best-effort，不抛异常）。 */
    void rollbackSession(T ctx);
}
