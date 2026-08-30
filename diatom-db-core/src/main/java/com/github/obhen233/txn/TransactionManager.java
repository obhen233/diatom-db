package com.github.obhen233.txn;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 事务管理器（P9）：分配单调递增事务号与提交序号（commit watermark）。
 * <p>
 * - {@link #begin(IsolationLevel)}：{@code txnIdSeq.getAndIncrement()} 分配事务号；
 * - {@link #commit(long)}：{@code commitSeq.incrementAndGet()} 分配提交序号并登记
 *   {@code commitOfTxn[txnId] = commitSeq}——版本对读者可见 ⇔
 *   {@code commitOf(creator) != null && commitOf(creator) <= 读者快照}；
 * - {@link #abort(long)}：不登记提交序号，该事务产生的版本永久不可见（链上被忽略）。
 * <p>
 * 字段全部 {@code final}/{@code volatile} 安全发布；并发调用线程安全。
 */
public final class TransactionManager {

    private final AtomicLong txnIdSeq = new AtomicLong();
    private final AtomicLong commitSeq = new AtomicLong();
    private final ConcurrentHashMap<Long, Long> commitOfTxn = new ConcurrentHashMap<>();

    /** #30 D2：活动事务 → 其快照；供版本链裁剪水位（minActiveSnapshot）与 commitOfTxn 清理。 */
    private final ConcurrentHashMap<Long, Long> activeSnapshots = new ConcurrentHashMap<>();

    /**
     * #17 B2：minActiveSnapshot 缓存。变更（register/update/unregister）置脏，读取时若脏才重扫——
     * 无活动事务变更的窗口内读取为 O(1)。与变更同监视器 synchronized 消除读取竞态
     * （读脏/写序交错返回高于真实最小值的陈旧值会过度裁剪版本，破坏读者可见性）。
     */
    private long cachedMinActive = Long.MAX_VALUE;
    private boolean activeMinDirty = false;

    /** 分配新事务号（从 1 起单调递增）。 */
    public long begin(IsolationLevel isolation) {
        return txnIdSeq.incrementAndGet();
    }

    /**
     * 提交：分配提交序号并登记 commitOfTxn，返回提交序号（单调递增）。
     * <p>
     * #40 D7：与 {@link #watermark()} 同一监视器上 synchronized——读者读到水位 N 时，
     * 与本次提交存在 happens-before 边，保证全部 {@code commitOfTxn ≤ N} 条目已发布
     * （关闭「incrementAndGet 已可见但 put 未完成」→ 快照 = N 的读者查 commitOf 为 null
     * 而短暂不可见的窗口）。
     */
    public synchronized long commit(long txnId) {
        long seq = commitSeq.incrementAndGet();
        commitOfTxn.put(txnId, seq);
        return seq;
    }

    /** 中止：不登记提交序号，该事务版本对所有其它读者不可见。 */
    public void abort(long txnId) {
        // 无提交序号即不可见；版本留在链上由可见性逻辑忽略
    }

    /**
     * 当前提交水位（commit watermark）：已提交事务的提交序号最大值。
     * <p>
     * #40 D7：与 {@link #commit(long)} 同一监视器上 synchronized——水位读数与
     * commitOfTxn 登记原子一致，读者快照 = 返回值时所有 ≤ 该值的提交均可见。
     */
    public synchronized long watermark() {
        return commitSeq.get();
    }

    /** 事务的提交序号；未提交/中止/未知事务返回 null。 */
    public Long commitOf(long txnId) {
        return commitOfTxn.get(txnId);
    }

    /** #30 D2：移除已无版本引用的已提交事务登记（版本链裁剪时调用）。 */
    public void removeCommitOf(long txnId) {
        commitOfTxn.remove(txnId);
    }

    /**
     * #10 正确性：分配一个「截断水位」——原子推进提交水位（commitSeq），供 TRUNCATE 建立
     * MVCC 代边界。TRUNCATE 不是事务，但须让「截断后开始读取」的读者拿到 ≥ 新代 from 的快照
     * （读到空表），同时旧快照读者（begin 在截断前）拿到 < from 的快照（读到截断前数据）。
     * 与 {@link #commit(long)}/{@link #watermark()} 同一监视器上 synchronized，保证并发提交
     * 与截断水位分配不交错。
     */
    public synchronized long bumpWatermark() {
        return commitSeq.incrementAndGet();
    }

    // ==================== #30 D2 活动事务快照注册表 ====================

    /** 登记活动事务及其快照（begin 时）。 */
    public synchronized void registerActive(long txnId, long snapshot) {
        activeSnapshots.put(txnId, snapshot);
        activeMinDirty = true;
    }

    /** 更新活动事务快照（RC 语句级刷新后）；未登记则忽略。 */
    public synchronized void updateActiveSnapshot(long txnId, long snapshot) {
        activeSnapshots.computeIfPresent(txnId, (k, v) -> snapshot);
        activeMinDirty = true;
    }

    /** 移除活动事务登记（commit/rollback 时）。 */
    public synchronized void unregisterActive(long txnId) {
        activeSnapshots.remove(txnId);
        activeMinDirty = true;
    }

    /**
     * #30 D2 版本链裁剪水位：活动事务的最小快照；无活动事务返回当前提交水位。
     * 任何在途读者的快照都 {@code >=} 返回值（RR 固定于 begin、RC/非事务读取当下水位），
     * 故裁剪「对该水位不可达」的旧版本安全。
     * <p>
     * #17 B2：O(1) 缓存——变更置脏，仅脏时重扫（重扫 = 活动事务数，事务生命周期变更
     * 远少于逐键裁剪调用）。与变更同监视器 synchronized：无变更的读窗口返回精确缓存值，
     * 竞态读取不可能返回高于真实最小值的陈旧值（否则过度裁剪破坏读者可见性）。
     */
    public synchronized long minActiveSnapshot() {
        if (activeMinDirty) {
            long min = Long.MAX_VALUE;
            for (long s : activeSnapshots.values()) {
                if (s < min) {
                    min = s;
                }
            }
            cachedMinActive = min;
            activeMinDirty = false;
        }
        return cachedMinActive == Long.MAX_VALUE ? watermark() : cachedMinActive;
    }
}
