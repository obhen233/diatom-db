package com.github.obhen233.txn;

/**
 * 事务上下文（P9）：用 {@link ThreadLocal} 把当前事务绑定到执行线程。
 * <p>
 * - {@link #begin(IsolationLevel)}：已在事务中抛 {@link IllegalStateException}；创建
 *   {@link Transaction}（快照 = begin 时提交水位）并绑定；
 * - {@link #commit()}：严格按「冲突检测 → 登记提交序号 → 应用 committedRows」顺序
 *   （#40 D7）——冲突检测必须先于登记（否则中止事务的版本对快照 ≥ 其序号的读者可见），
 *   committedRows 应用必须后于登记（否则并发重复键校验会看到未登记提交的行）；finally 中
 *   释放全部行锁、清理 ThreadLocal（防线程池泄漏）；
 * - {@link #rollback()}：中止事务，finally 中释放锁 + 清理 ThreadLocal。
 * <p>
 * 并发安全：每线程独立 ThreadLocal，事务互不干扰；同一事务不会被两个线程同时操作。
 */
public final class TransactionContext {

    /**
     * 提交回调（引擎提供）：拆成冲突检测与 committedRows 应用两步（#40 D7），
     * 由 {@link #commit()} 按序调用，保证与提交序号登记的正确顺序。
     */
    public interface CommitHandler {
        /**
         * first-committer-wins 冲突检测：只读、无副作用；冲突抛
         * {@link CommitConflictException}。必须严格先于提交序号登记——否则冲突
         * 失败的事务若已登记序号，其中止版本会对快照 ≥ 其序号的读者可见。
         */
        void conflictCheck(Transaction txn);

        /**
         * 提交后应用：把本事务的已登记提交变更刷入 committedRows（墓碑 → 移除，行 → 置入）。
         * 调用时机保证该事务的提交序号已登记（{@link TransactionManager#commit}），
         * 故 committedRows 状态与版本链可见性一致，并发重复键校验无误报。
         */
        void applyCommit(Transaction txn);

        /**
         * #49 冲突失败清理：{@link #commit()} 中冲突检测抛 {@link CommitConflictException}
         * 时调用，且**早于**行锁释放（版本仍在链头，物理移除与 rollback 同保证）。引擎在此
         * 移除本事务已压版本（防不可见版本滞留版本链 + 存活计数残留）。默认空实现。
         */
        default void onConflict(Transaction txn) {
        }
    }

    private final TransactionManager tm;
    private final LockManager locks;
    private final CommitHandler commitHandler;
    private final ThreadLocal<Transaction> current = new ThreadLocal<>();

    public TransactionContext(TransactionManager tm, LockManager locks, CommitHandler commitHandler) {
        if (tm == null || locks == null || commitHandler == null) {
            throw new IllegalArgumentException("tm/locks/commitHandler must be non-null");
        }
        this.tm = tm;
        this.locks = locks;
        this.commitHandler = commitHandler;
    }

    /** 开启事务并绑定到当前线程；已在事务中抛 {@link IllegalStateException}。 */
    public Transaction begin(IsolationLevel isolation) {
        if (current.get() != null) {
            throw new IllegalStateException("transaction already active");
        }
        long id = tm.begin(isolation);
        Transaction t = new Transaction(id, isolation, tm.watermark());
        current.set(t);
        tm.registerActive(id, t.snapshot()); // #30 D2：登记活动事务快照（版本裁剪水位）
        return t;
    }

    /**
     * 提交当前事务：冲突检测 → 原子登记提交序号 → 应用 committedRows → 释放锁 + 清理。
     * <p>
     * #40 D7：顺序不可交换——①冲突检测只读且先于登记（失败的中止事务不登记序号，其版本
     * 永不可见）；②登记（{@link TransactionManager#commit}，与 watermark 原子）先于
     * committedRows 应用（并发读者/重复键校验见到的 committedRows 必对应已登记提交，
     * 无短暂不可见、无误报 duplicate key）。冲突抛 {@link CommitConflictException}
     * （此时事务已被清理，等价于中止）。
     */
    public long commit() {
        Transaction t = current.get();
        if (t == null) {
            throw new IllegalStateException("no active transaction");
        }
        try {
            commitHandler.conflictCheck(t); // 1. 冲突检测（只读，无副作用）
            tm.commit(t.txnId());           // 2. 原子登记提交序号（水位与 commitOf 一致发布）
            commitHandler.applyCommit(t);   // 3. committedRows 应用
            t.markCommitted();
            return t.txnId();
        } catch (CommitConflictException e) {
            // #49：冲突失败 = 中止。行锁仍未释放（finally 才释放），引擎在此物理移除
            // 本事务已压版本——版本仍在链头，移除保证与 rollback 一致；随后 finally
            // 释放锁、标记中止、清理当前绑定。
            commitHandler.onConflict(t);
            throw e;
        } finally {
            locks.releaseAll(t.locks());
            if (t.status() != Transaction.Status.COMMITTED) {
                t.markAborted();
            }
            tm.unregisterActive(t.txnId()); // #30 D2：退出活动快照注册
            current.remove();
        }
    }

    /** 回滚当前事务：中止 + 释放锁 + 清理（数据层从不写入未提交变更，无需补偿）。 */
    public long rollback() {
        Transaction t = current.get();
        if (t == null) {
            throw new IllegalStateException("no active transaction");
        }
        try {
            tm.abort(t.txnId());
            t.markAborted();
            return t.txnId();
        } finally {
            locks.releaseAll(t.locks());
            tm.unregisterActive(t.txnId()); // #30 D2：退出活动快照注册
            current.remove();
        }
    }

    /** 当前线程绑定的事务；无则返回 null。 */
    public Transaction current() {
        return current.get();
    }

    /**
     * 语句开始（#23 B2）：READ_COMMITTED 下把快照刷新到当前提交水位一次，使整条 SQL 语句内
     * 的所有读取（get/scan）共享同一快照（语句级一致性）。REPEATABLE_READ 不动（快照固定于
     * begin）。无活动事务时 no-op。
     */
    public void beginStatement() {
        Transaction t = current.get();
        if (t != null) {
            t.refreshSnapshot(tm.watermark());
            // #30 D2：RC 刷新后同步活动快照注册（RR 不变，computeIfPresent 幂等）
            tm.updateActiveSnapshot(t.txnId(), t.snapshot());
        }
    }

    /** 当前线程是否在事务中。 */
    public boolean inTransaction() {
        return current.get() != null;
    }
}
