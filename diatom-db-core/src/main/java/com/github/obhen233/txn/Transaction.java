package com.github.obhen233.txn;

import com.github.obhen233.engine.PK;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 事务对象（P9）：事务号 + 隔离级别 + 快照 + 写集 + 持有锁。
 * <p>
 * 由 {@link TransactionContext} 绑定到执行线程（ThreadLocal）；写操作记录
 * {@link #writtenKeys()}（提交时冲突检测用）与 {@link #locks()}（提交/回滚时释放）。
 * 快照：REPEATABLE_READ 固定于 begin；READ_COMMITTED 由 {@link #refreshSnapshot(long)}
 * 在每条语句读取前刷新。
 */
public final class Transaction {

    /** 事务生命周期状态。 */
    public enum Status {
        ACTIVE, COMMITTED, ABORTED
    }

    /** 写集条目：某表某主键的一次写入（提交冲突检测/committedRows 更新定位用）。 */
    public static final class WrittenKey {
        public final String table;
        public final PK pk;

        public WrittenKey(String table, PK pk) {
            if (table == null || pk == null) {
                throw new IllegalArgumentException("table and pk must be non-null");
            }
            this.table = table;
            this.pk = pk;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof WrittenKey)) {
                return false;
            }
            WrittenKey that = (WrittenKey) o;
            return table.equals(that.table) && pk.equals(that.pk);
        }

        @Override
        public int hashCode() {
            return 31 * table.hashCode() + pk.hashCode();
        }

        @Override
        public String toString() {
            return table + ":" + pk;
        }
    }

    private final long txnId;
    private final IsolationLevel isolation;
    private volatile long snapshot;
    private final Set<WrittenKey> writtenKeys = ConcurrentHashMap.newKeySet();
    /**
     * #5 正确性：写集键 → 写时刻快照（取各次写的最小/最早）。READ_COMMITTED 下快照逐语句
     * 刷新，提交时 {@link #snapshot()} 已是最后一条语句的快照——若用它做 first-committer-wins
     * 冲突检测，会漏掉「写后他人提交、随后又执行其它语句把快照推高」的 lost update。
     * 冲突检测须用「写该键那条语句的快照」（最早一次写），REPEATABLE_READ 下恒等于 snapshot()。
     */
    private final ConcurrentHashMap<WrittenKey, Long> writeSnapshots = new ConcurrentHashMap<>();
    private final Set<String> locks = ConcurrentHashMap.newKeySet();
    /** #39 D4：本事务持的表级读锁（按锁对象判重，重命名/删表后仍能正确释放）。 */
    private final Set<ReentrantReadWriteLock> tableLocks = ConcurrentHashMap.newKeySet();
    private volatile Status status = Status.ACTIVE;

    public Transaction(long txnId, IsolationLevel isolation, long snapshot) {
        this.txnId = txnId;
        this.isolation = isolation == null ? IsolationLevel.REPEATABLE_READ : isolation;
        this.snapshot = snapshot;
    }

    public long txnId() {
        return txnId;
    }

    public IsolationLevel isolation() {
        return isolation;
    }

    public long snapshot() {
        return snapshot;
    }

    /** READ_COMMITTED 下把快照刷新到当前提交水位；REPEATABLE_READ 不动。 */
    public void refreshSnapshot(long watermark) {
        if (isolation == IsolationLevel.READ_COMMITTED) {
            this.snapshot = watermark;
        }
    }

    /** 记录一次写入（表 + 主键），供提交时冲突检测与 committedRows 应用。 */
    public void recordWrite(String table, PK pk, String lockKey) {
        WrittenKey wk = new WrittenKey(table, pk);
        writtenKeys.add(wk);
        writeSnapshots.merge(wk, snapshot, Math::min); // #5：记最早写时刻快照
        if (lockKey != null) {
            locks.add(lockKey);
        }
    }

    /** #5：某写集键的写时刻快照（最早一次写）；无登记回退当前快照（不应发生，防御）。 */
    public long writeSnapshot(WrittenKey wk) {
        Long s = writeSnapshots.get(wk);
        return s == null ? snapshot : s;
    }

    /** #5：语句级回滚使某键不再被本事务写入时，同时清理写时刻快照登记。 */
    public void forgetWrite(String table, PK pk) {
        WrittenKey wk = new WrittenKey(table, pk);
        if (writtenKeys.remove(wk)) {
            writeSnapshots.remove(wk);
        }
    }

    /** 本事务写过的（表, 主键）集合（ConcurrentHashMap.newKeySet）。 */
    public Set<WrittenKey> writtenKeys() {
        return writtenKeys;
    }

    /** 本事务持有的行锁键集合（释放锁用）。 */
    public Set<String> locks() {
        return locks;
    }

    /** #39 D4：本事务持有的表级读锁集合（提交/回滚时统一释放）。 */
    public Set<ReentrantReadWriteLock> tableLocks() {
        return tableLocks;
    }

    public Status status() {
        return status;
    }

    public void markCommitted() {
        status = Status.COMMITTED;
    }

    public void markAborted() {
        status = Status.ABORTED;
    }

    @Override
    public String toString() {
        return "Txn(" + txnId + ", " + isolation + ", snapshot=" + snapshot + ", " + status + ")";
    }
}
