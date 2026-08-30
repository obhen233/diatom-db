package com.github.obhen233.storage.wal;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 重启恢复：**提交集过滤**（no-steal），只前向重放（redo）已提交事务与非事务记录。
 * <p>
 * 由于数据层遵循 no-steal（提交前不把未提交变更落盘），恢复时**无需 undo**：
 * 未提交/中止事务的记录通过「排除」即等效于回滚 —— 其变更本就不该出现在持久层。
 * <p>
 * 算法：
 * <ol>
 *   <li>第一遍扫描日志（{@link WalReader} 已容忍 torn write，只给出完整记录），
 *       由 BEGIN/COMMIT/ABORT 边界记录构造「已提交事务集」与「已中止事务集」；</li>
 *   <li>第二遍按 LSN 顺序回调 {@link WalRecoverable#redo}：跳过边界记录、跳过
 *       {@code lsn <= checkpointLsn} 的记录（检查点已落盘，幂等重放无副作用，但可剪枝），
 *       以及未提交/中止事务的变更记录。</li>
 * </ol>
 * 崩溃一致性关键：WAL 顺序追加，若某 COMMIT 完整落盘，则其前所有变更记录必已完整落盘
 * （不可能出现「变更在 COMMIT 之后才写全」的乱序）；反之若事务未 COMMIT，整组变更被跳过。
 */
public final class Recovery {

    private Recovery() {
    }

    /** 从日志头开始完整恢复。 */
    public static Result recover(Path logFile, WalRecoverable target) throws IOException {
        return recover(logFile, target, -1);
    }

    /**
     * 增量恢复：跳过 {@code lsn <= checkpointLsn} 的已落盘记录（缩短恢复时间）。
     * 检查点由 {@link Checkpoint} 维护。
     */
    public static Result recover(Path logFile, WalRecoverable target, long checkpointLsn) throws IOException {
        return recover(WalReader.readAll(logFile, 0), target, checkpointLsn);
    }

    /**
     * #21 D1 从已读入的记录列表执行恢复——单遍读 WAL（读入一次，两遍扫描都在内存完成）。
     * <p>
     * 供 row_disk 恢复复用「构造水位扫描」的结果：调用方先 {@link WalReader#readAll} 一次，
     * 把同一份记录列表传给本方法与水位构造，省去第二遍磁盘读。
     */
    public static Result recover(List<WalEntry> entries, WalRecoverable target, long checkpointLsn) {
        Set<Long> committed = new HashSet<>();
        Set<Long> aborted = new HashSet<>();
        long maxLsn = 0;
        long maxTxId = 0;

        // 第一遍：收集事务边界，构造提交/中止集。
        for (WalEntry e : entries) {
            maxLsn = Math.max(maxLsn, e.lsn());
            maxTxId = Math.max(maxTxId, e.txId());
            if (e.isCommit()) {
                committed.add(e.txId());
            } else if (e.isAbort()) {
                aborted.add(e.txId());
            }
        }

        // 第二遍：按 LSN 顺序重放已提交事务与非事务记录。
        int applied = 0;
        for (WalEntry e : entries) {
            if (e.lsn() <= checkpointLsn) {
                continue; // 检查点之前已落盘（幂等重放可跳过）
            }
            if (e.isBegin() || e.isCommit() || e.isAbort()) {
                continue; // 边界记录只用于事务集判定，不回调
            }
            if (e.isTransactional() && !committed.contains(e.txId())) {
                continue; // 未提交/中止事务：排除即回滚
            }
            target.redo(e);
            applied++;
        }
        return new Result(entries.size(), applied, committed, aborted, maxLsn, maxTxId);
    }

    /** 恢复统计信息（供测试/诊断断言）。 */
    public static final class Result {
        private final int recordsScanned;
        private final int applied;
        private final Set<Long> committedTx;
        private final Set<Long> abortedTx;
        private final long maxLsn;
        private final long maxTxId;

        Result(int recordsScanned, int applied, Set<Long> committedTx, Set<Long> abortedTx, long maxLsn, long maxTxId) {
            this.recordsScanned = recordsScanned;
            this.applied = applied;
            this.committedTx = committedTx;
            this.abortedTx = abortedTx;
            this.maxLsn = maxLsn;
            this.maxTxId = maxTxId;
        }

        public int recordsScanned() {
            return recordsScanned;
        }

        public int applied() {
            return applied;
        }

        /** 恢复发现的已提交事务号集合。 */
        public Set<Long> committedTx() {
            return committedTx;
        }

        /** 恢复发现的已中止事务号集合。 */
        public Set<Long> abortedTx() {
            return abortedTx;
        }

        /** 日志中最大 LSN。 */
        public long maxLsn() {
            return maxLsn;
        }

        /** 日志中最大事务号（水位构造用，配合单遍读 WAL）。 */
        public long maxTxId() {
            return maxTxId;
        }
    }
}
