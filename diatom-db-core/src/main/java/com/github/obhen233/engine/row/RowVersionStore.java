package com.github.obhen233.engine.row;

import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.txn.Version;

import java.util.Deque;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.function.Function;

/**
 * MVCC 版本存储（P9 核心）：每个主键一条版本链（新版本在链头）+ 已提交行快照表。
 * <p>
 * 可见性：版本对读者 T 可见 ⇔ {@code creator == T.txnId}（自己的未提交写）或
 * {@code commitOf(creator) != null && commitOf(creator) <= T.snapshot}。
 * 链头→尾取第一个可见版本即为该主键的当前视图；可见版本为墓碑（{@code row == null}）⇔ 已删除。
 * <p>
 * {@code committedRows} 为提交后快照：供重复键校验 / rowCount / 键枚举；MVCC 读不走它，
 * 走版本链。并发安全：{@code ConcurrentHashMap} + {@code ConcurrentLinkedDeque}；同键写由
 * 引擎行锁串行化。
 */
public final class RowVersionStore {

    private final ConcurrentHashMap<PK, Deque<Version>> chains = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<PK, Row> committedRows = new ConcurrentHashMap<>();

    /** 压入新版本到链头。 */
    public void putVersion(PK pk, Version v) {
        chains.compute(pk, (k, dq) -> {
            if (dq == null) {
                dq = new ConcurrentLinkedDeque<>();
            }
            dq.addFirst(v);
            return dq;
        });
    }

    /**
     * 从链上移除指定版本（#25 B3 语句级回滚）：Version 未覆写 equals → 引用相等，
     * 移除的正是 {@link #putVersion} 压入的那个对象。链空则删除该键。
     *
     * @return 是否实际移除了版本（已不在链上时为 false，调用方据此避免重复计数）
     */
    public boolean removeVersion(PK pk, Version v) {
        boolean[] removed = {false};
        chains.computeIfPresent(pk, (k, dq) -> {
            removed[0] = dq.remove(v);
            return dq.isEmpty() ? null : dq;
        });
        return removed[0];
    }

    /**
     * #30 D2 版本链裁剪：去掉链尾（最旧）对 {@code minSnapshot} 读者不可达的版本。
     * <p>
     * 同键版本按行锁串行写入、提交序号单调递增（新版本提交晚于旧版本），故链上
     * 未提交版本只可能出现在链头。规则：保留从链头到「第一个 committed 且
     * {@code commitOf <= minSnapshot}」的版本（含），删除其更旧的全部——更旧版本
     * 对任何 {@code snapshot >= minSnapshot} 的读者都「被更新可见版本遮蔽」，永不被返回。
     *
     * @param dropped 每个被裁剪版本创建事务号的回调（引擎用于维护存活版本计数）
     */
    public void pruneVersions(PK pk, long minSnapshot, Function<Long, Long> commitOf,
                              java.util.function.LongConsumer dropped) {
        Deque<Version> chain = chains.get(pk);
        if (chain == null) {
            return;
        }
        int keep = chain.size();
        int idx = 0;
        for (Version v : chain) {
            Long c = commitOf.apply(v.creatorTxn);
            if (c != null && c <= minSnapshot) {
                keep = idx + 1;
                break;
            }
            idx++;
        }
        int drop = chain.size() - keep;
        for (int i = 0; i < drop; i++) {
            Version t = chain.removeLast();
            if (t != null && dropped != null) {
                dropped.accept(t.creatorTxn);
            }
        }
    }

    /**
     * 取该主键对读者可见的版本（返回其行；墓碑返回 null，链上无可见版本也返回 null）。
     *
     * @param myTxn    读者事务号；非事务读传 -1（永不匹配任一 creator）
     * @param snapshot 读者快照（提交水位）
     * @param commitOf 事务号 → 提交序号 映射（TransactionManager::commitOf）
     */
    public Row visibleRow(PK pk, long myTxn, long snapshot, Function<Long, Long> commitOf) {
        Deque<Version> chain = chains.get(pk);
        if (chain == null) {
            return null;
        }
        for (Version v : chain) {
            if (v.creatorTxn == myTxn) {
                return v.row; // 自己的未提交写（含墓碑）
            }
            Long c = commitOf.apply(v.creatorTxn);
            if (c != null && c <= snapshot) {
                return v.row; // 快照内已提交版本（含墓碑）
            }
        }
        return null;
    }

    /** 链上是否存在本事务自己的版本（含墓碑）；用于 update/delete 的存在性校验。 */
    public Row myLatestRow(PK pk, long myTxn) {
        Deque<Version> chain = chains.get(pk);
        if (chain == null) {
            return null;
        }
        for (Version v : chain) {
            if (v.creatorTxn == myTxn) {
                return v.row;
            }
        }
        return null;
    }

    /** 链上本事务最新版本是否为墓碑（本事务 DELETE 过该主键）；供删后重插判重用。 */
    public boolean myLatestTombstone(PK pk, long myTxn) {
        Deque<Version> chain = chains.get(pk);
        if (chain == null) {
            return false;
        }
        for (Version v : chain) {
            if (v.creatorTxn == myTxn) {
                return v.row == null;
            }
        }
        return false;
    }

    /**
     * first-committer-wins 冲突检测：链上是否存在「非本事务创建、且在其快照之后已提交」的
     * 版本。有则返回冲突事务号；否则返回 null。
     */
    public Long conflictingCommit(PK pk, long myTxn, long snapshot, Function<Long, Long> commitOf) {
        Deque<Version> chain = chains.get(pk);
        if (chain == null) {
            return null;
        }
        for (Version v : chain) {
            if (v.creatorTxn == myTxn) {
                continue;
            }
            Long c = commitOf.apply(v.creatorTxn);
            if (c != null && c > snapshot) {
                return v.creatorTxn;
            }
        }
        return null;
    }

    /** 提交应用：以本事务链头版本更新 committedRows（墓碑 → 移除）。 */
    public void commitApplied(PK pk, Row row) {
        if (row == null) {
            committedRows.remove(pk);
        } else {
            committedRows.put(pk, row);
        }
    }

    /** 是否已有已提交行（重复键校验用）。 */
    public boolean hasCommitted(PK pk) {
        return committedRows.containsKey(pk);
    }

    /** 已提交行（MVCC 读不走此表；供 dataSize 统计等）。 */
    public Row committedRow(PK pk) {
        return committedRows.get(pk);
    }

    /** 已提交行表（只读视图约定）。 */
    public Map<PK, Row> committedRows() {
        return committedRows;
    }

    /** 全部版本链主键（含已删除）；扫描以此为枚举源。 */
    public Set<PK> chainKeys() {
        return chains.keySet();
    }

    /** 该主键链上版本数（#30 D2 测试/诊断：验证裁剪后链有界）。 */
    public int chainDepth(PK pk) {
        Deque<Version> chain = chains.get(pk);
        return chain == null ? 0 : chain.size();
    }

    /** 已提交行数（rowCount）。 */
    public long committedCount() {
        return committedRows.size();
    }

    /** 清空全部版本链与已提交行（TRUNCATE TABLE 用）。 */
    public void clearAll() {
        clearAll(null);
    }

    /** 同 {@link #clearAll()}，被清版本创建事务号逐个回调 {@code removed}（引擎维护存活计数）。 */
    public void clearAll(java.util.function.LongConsumer removed) {
        forEachVersion(removed);
        chains.clear();
        committedRows.clear();
    }

    /**
     * #7 回滚清理：从链头移除指定事务创建的全部版本（返回移除数）。事务写同一键时持行锁，
     * 其版本必在链头连续一段；其它事务无法在锁释放前写入该键，故从链头逐出即安全。
     */
    public int removeTxnVersions(PK pk, long txnId) {
        int[] removed = {0};
        chains.computeIfPresent(pk, (k, dq) -> {
            while (!dq.isEmpty() && dq.peekFirst().creatorTxn == txnId) {
                dq.removeFirst();
                removed[0]++;
            }
            return dq.isEmpty() ? null : dq;
        });
        return removed[0];
    }

    /** #10 代压缩：遍历全部链上版本，对每个版本的创建事务号调用 {@code consumer}。 */
    public void forEachVersion(java.util.function.LongConsumer consumer) {
        if (consumer == null) {
            return;
        }
        for (Deque<Version> chain : chains.values()) {
            for (Version v : chain) {
                consumer.accept(v.creatorTxn);
            }
        }
    }
}
