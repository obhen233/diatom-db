package com.github.obhen233.engine.row;

import com.github.obhen233.common.Config;
import com.github.obhen233.engine.Cursor;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.Filter;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.SessionScopedEngine;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.StorageEngineFactory;
import com.github.obhen233.engine.TransactionalEngine;
import com.github.obhen233.storage.wal.WalEntry;
import com.github.obhen233.txn.CommitConflictException;
import com.github.obhen233.txn.IsolationLevel;
import com.github.obhen233.txn.LockManager;
import com.github.obhen233.txn.Transaction;
import com.github.obhen233.txn.TransactionContext;
import com.github.obhen233.txn.TransactionManager;
import com.github.obhen233.txn.Version;
import com.github.obhen233.type.Schema;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;

/**
 * row_mvcc 引擎（P9）：内存 MVCC 行式引擎——多版本并发控制 + 行锁。
 * <p>
 * 可见性模型：每个主键一条版本链（{@link RowVersionStore}），版本对事务可见 ⇔ 自己创建或
 * 创建者已提交且提交序号 ≤ 事务快照。REPEATABLE_READ = begin 时快照固定（快照隔离）；
 * READ_COMMITTED = 每条语句读取时刷新快照。读不阻塞写、写不阻塞读（MVCC 无读锁）。
 * <p>
 * 写路径：事务外 DML 自动包一层隐式事务；写前先取表级读锁（#39 D4，DDL 写锁须等全部持读锁
 * 事务结束），再对目标主键加行锁（{@link LockManager}，持有到 commit/rollback），冲突/重复键
 * 校验后压新版本到链头；提交时 first-committer-wins 冲突检测——快照之后他人已提交同键 →
 * {@link CommitConflictException}（防脏写/lost update）。TRUNCATE/DROP/RENAME 取表级写锁
 * （与行写读锁互斥），防「TRUNCATE 清链后 COMMIT 丢行」「DROP 后 COMMIT 静默丢变更」数据丢失竞态。
 * <p>
 * 持久化：内存引擎，{@code restore/flush/checkpoint/applyWal} 均为 no-op；「已提交数据持久」
 * 指提交后数据在引擎内持续可见（回滚不撤销）。方法不 synchronized，靠行锁 + 并发容器保证并发安全。
 */
public final class RowMvccEngine implements StorageEngine, TransactionalEngine,
        SessionScopedEngine<TransactionContext> {

    /** 引擎名（db.md 约定 "row_mvcc"）。 */
    public static final String ENGINE_NAME = "row_mvcc";
    /** 隔离级别配置键（默认 REPEATABLE_READ）。 */
    public static final String KEY_ISOLATION = "isolation.level";
    /** 行锁超时配置键（毫秒，默认 1000）。 */
    public static final String KEY_LOCK_TIMEOUT = "lock.timeout.ms";

    private final ConcurrentHashMap<String, TableState> tables = new ConcurrentHashMap<>();
    private final TransactionManager tm = new TransactionManager();
    private final LockManager locks = new LockManager();
    /**
     * #40 D7 提交回调：{@link TransactionContext.CommitHandler#conflictCheck}（只读
     * first-committer-wins 冲突检测）与 {@link TransactionContext.CommitHandler#applyCommit}
     * （committedRows 应用）分两步，由 TransactionContext.commit() 在登记提交序号前后各调一次。
     * 须在 {@link #ctx} 之前初始化（字段初始化按声明序）。
     */
    private final TransactionContext.CommitHandler commitHandler = new TransactionContext.CommitHandler() {
        @Override
        public void conflictCheck(Transaction txn) {
            conflictCheckCommit(txn);
        }

        @Override
        public void applyCommit(Transaction txn) {
            applyCommitEffect(txn);
        }

        @Override
        public void onConflict(Transaction txn) {
            removeTxnVersions(txn); // #49：冲突失败路径物理移除本事务已压版本（链头，同 rollback 保证）
        }
    };
    private final TransactionContext ctx = new TransactionContext(tm, locks, commitHandler);

    /** #25 B3 语句级回滚：事务号 → 本语句已压入的版本（beginStatement 重置，失败时撤销）。 */
    private final ConcurrentHashMap<Long, List<StmtUndo>> statementUndo = new ConcurrentHashMap<>();

    /**
     * #30 D2：事务号 → 链上存活版本数（跨表合计）。putVersion 加一；语句回滚/版本裁剪/TRUNCATE
     * 减一；归零且已提交 → {@link TransactionManager#removeCommitOf} 裁剪 commitOfTxn（无版本引用
     * 则任何读者都不再需要该提交序号）。只读/全回滚事务提交时计数为 0，由 {@link #commit()} 清理。
     */
    private final ConcurrentHashMap<Long, Long> liveVersions = new ConcurrentHashMap<>();

    /**
     * 会话级事务上下文（P10 网络层）：当前线程生效的 {@link TransactionContext}。
     * 每个网络会话持有一个 {@link #newTransactionContext()} 实例；执行 SQL 时经
     * {@link #runInSession(TransactionContext, Callable)} 临时绑定到当前线程，
     * 使同一连接的事务槽与其它连接天然隔离（不同连接即使共享 EventLoop 线程也不互相污染）。
     * {@code activeCtx.get()==null} 时回退到默认 {@link #ctx}（引擎直用语义不变）。
     */
    private final ThreadLocal<TransactionContext> activeCtx = new ThreadLocal<>();

    private volatile IsolationLevel isolation = IsolationLevel.REPEATABLE_READ;
    private volatile long lockTimeoutMs = 1000L;
    private volatile boolean open;

    /** 单表状态：表结构（RENAME 时可换）+ 该表的 MVCC 版本存储 + 表级锁（#39 D4）。 */
    private static final class TableState {
        Schema schema; // 非 final：RENAME TABLE 原地换表名，保留版本链
        /** 当前（最新代）版本存储：全部写入的目标（TRUNCATE 时替换为新空存储）。volatile 安全发布。 */
        volatile RowVersionStore versions;
        /**
         * #10 正确性：MVCC 代链（TRUNCATE 不物理清空）。每次 TRUNCATE 在 {@code from=截断水位}
         * 处压一层新代；读者按快照选代——快照 ≥ from 用新空存储、快照 < from 回退旧代。
         * volatile 原子发布：读不持表锁，与 TRUNCATE 下写锁并发时看到旧链或新链都完整正确。
         */
        volatile Generation generations;
        /** #39 D4 表级读写锁：DML 行写持读锁、DDL（TRUNCATE/DROP/RENAME）持写锁——锁顺序恒为「表 → 行」，无死锁。 */
        final ReentrantReadWriteLock tableLock = new ReentrantReadWriteLock();

        TableState(Schema schema) {
            this.schema = schema;
            this.versions = new RowVersionStore();
            this.generations = new Generation(versions, 0, null);
        }

        /** #10：按快照选择本表的版本存储（沿代链回退到快照归属的代）。 */
        RowVersionStore select(long snapshot) {
            Generation g = generations;
            while (g.older != null && snapshot < g.from) {
                g = g.older;
            }
            return g.store;
        }
    }

    /**
     * #10 MVCC 代：TRUNCATE 后旧数据被「冻结」为该代，仍可被旧快照读者读取。
     * {@code from} = 本代生效的提交水位（快照 ≥ from 使用本代）；{@code older} = 更早的代
     * （快照 < from 回退）。覆盖区间 [from, 链中上一代 from) 连续覆盖 [0, ∞)。不可变。
     */
    private static final class Generation {
        final RowVersionStore store;
        final long from;
        final Generation older;

        Generation(RowVersionStore store, long from, Generation older) {
            this.store = store;
            this.from = from;
            this.older = older;
        }
    }

    /** 语句级撤销条目：某表某主键本语句压入的版本（含表名供写集剔除）。 */
    private static final class StmtUndo {
        final String table;
        final TableState ts;
        final PK pk;
        final Version v;

        StmtUndo(String table, TableState ts, PK pk, Version v) {
            this.table = table;
            this.ts = ts;
            this.pk = pk;
            this.v = v;
        }
    }

    /** 写入回调：在给定表的写锁保护下执行变更。 */
    private interface WriteOp {
        void run(TableState ts, Transaction t) throws IOException;
    }

    RowMvccEngine() {
    }

    /** 引擎工厂（供 EngineRegistry 注册）。 */
    public static StorageEngineFactory factory() {
        return new StorageEngineFactory() {
            @Override
            public String engineName() {
                return ENGINE_NAME;
            }

            @Override
            public StorageEngine create() {
                return new RowMvccEngine();
            }
        };
    }

    // ==================== 会话上下文（P10 网络层） ====================

    /** 当前线程生效的事务上下文：会话级优先，否则默认 {@link #ctx}（引擎直用语义）。 */
    private TransactionContext activeContext() {
        TransactionContext s = activeCtx.get();
        return s != null ? s : ctx;
    }

    /**
     * 创建独立的会话事务上下文（P10 网络层）：共享同一 {@link TransactionManager}/
     * {@link LockManager}/提交回调，但事务槽（ThreadLocal）彼此独立——每连接一个实例，
     * 同 EventLoop 线程上不同连接的 BEGIN/COMMIT/ROLLBACK 互不干扰。
     */
    public TransactionContext newTransactionContext() {
        return new TransactionContext(tm, locks, commitHandler);
    }

    /**
     * 在指定的会话事务上下文内执行任务（P10 网络层）：保存当前线程绑定 → 设置会话上下文 →
     * 执行 → finally 恢复原绑定。多连接共享 EventLoop 线程时，因为设置/执行/恢复是同步的，
     * 不同会话的通道事件不会交错，事务槽保持隔离。
     *
     * @param session 会话事务上下文（{@link #newTransactionContext()} 产物）
     * @param task    需在会话上下文中执行的逻辑（调用 executor.execute(sql) 等）
     */
    public <T> T runInSession(TransactionContext session, Callable<T> task) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(task, "task");
        TransactionContext prev = activeCtx.get();
        activeCtx.set(session);
        try {
            return task.call();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("session task failed", e);
        } finally {
            if (prev == null) {
                activeCtx.remove();
            } else {
                activeCtx.set(prev);
            }
        }
    }

    @Override
    public boolean inTransaction(TransactionContext ctx) {
        return ctx.inTransaction();
    }

    /** 连接断开：回滚指定会话未提交事务（best-effort）。 */
    @Override
    public void rollbackSession(TransactionContext ctx) {
        Transaction t = ctx.current();
        if (t != null) {
            try {
                ctx.rollback();
            } catch (RuntimeException ignore) {
                // best-effort：连接关闭时无需报告
            } finally {
                releaseTableReadLocks(t); // #39 D4：会话回滚同样释放表级读锁
            }
        }
    }

    // ==================== 元数据 ====================

    @Override
    public String engineName() {
        return ENGINE_NAME;
    }

    @Override
    public String ddl() {
        return "CREATE TABLE t (...) ENGINE=row_mvcc /* in-memory MVCC: snapshot isolation + row locks + concurrency safety */";
    }

    // ==================== 生命周期 ====================

    @Override
    public void open(EngineContext engineCtx) throws IOException {
        if (open) {
            throw new IllegalStateException("engine already open");
        }
        Config config = engineCtx.config();
        String iso = config.getString(KEY_ISOLATION, "REPEATABLE_READ");
        this.isolation = IsolationLevel.valueOf(iso.trim().toUpperCase(Locale.ROOT));
        this.lockTimeoutMs = config.getLong(KEY_LOCK_TIMEOUT, 1000L);
        this.open = true;
    }

    @Override
    public void close() throws IOException {
        open = false;
    }

    /** 内存引擎：无刷盘语义。 */
    @Override
    public void flush() throws IOException {
        ensureOpen();
    }

    /** 内存引擎：无检查点语义。 */
    @Override
    public void checkpoint() throws IOException {
        ensureOpen();
    }

    /** 内存引擎：无可恢复持久状态。 */
    @Override
    public void restore() throws IOException {
    }

    /** 当前隔离级别（测试/诊断）。 */
    public IsolationLevel isolationLevel() {
        return isolation;
    }

    /** 设置后续 BEGIN 事务使用的隔离级别（P11 JDBC setTransactionIsolation）。 */
    public void setIsolation(IsolationLevel level) {
        if (level == null) {
            throw new IllegalArgumentException("isolation level must be non-null");
        }
        this.isolation = level;
    }

    // ==================== DDL ====================

    @Override
    public void createTable(Schema schema) {
        ensureOpen();
        rejectPartitioned(schema); // P26：MVP 仅 row_mem 支持分区表
        if (!schema.hasPrimaryKey()) {
            throw new IllegalArgumentException("row_mvcc requires a primary key: " + schema.tableName());
        }
        String name = normalize(schema.tableName());
        TableState prev = tables.putIfAbsent(name, new TableState(schema));
        if (prev != null) {
            throw new IllegalStateException("table already exists: " + schema.tableName());
        }
    }

    @Override
    public void dropTable(String table) {
        ensureOpen();
        String name = normalize(table);
        TableState ts = tables.get(name);
        if (ts == null) {
            throw new IllegalStateException("no such table: " + table);
        }
        // #39 D4：写锁——须等全部持该表读锁的 DML 事务提交/回滚，防 DROP 后 COMMIT 静默丢变更
        ts.tableLock.writeLock().lock();
        try {
            tables.remove(name);
            clearTableVersions(ts); // #8：DROP 清全部代版本 → 存活计数归零，防 commitOfTxn 泄漏
        } finally {
            ts.tableLock.writeLock().unlock();
        }
    }

    /**
     * TRUNCATE TABLE：清空全部版本链与已提交行（保留表结构）。
     * <p>
     * #10 正确性：不物理清空当前存储，而是在 MVCC 代链 {@code from=bumpWatermark()}
     * 处压一层新空存储。读者按快照选代：快照 ≥ 截断水位 → 新空存储（表为空）；快照 < 截断
     * 水位 → 旧代（截断前的历史数据仍按 MVCC 可见性读取）。{@code from} 必须取「原子推进后
     * 的水位」而非截断瞬间的 watermark()——否则快照恰等于截断水位的旧读者会被划入新代读到
     * 空表，破坏快照隔离；新读者也会因水位未推进而读到旧代（截断失效）。旧代在无读者需要
     * （minActiveSnapshot 越过其上界）时由 {@link #compactGenerations} 丢弃，内存有界。
     */
    @Override
    public void truncate(String table) {
        ensureOpen();
        TableState ts = requireTable(table);
        // #39 D4：写锁——须等持读锁的未提交 DML 结束，防 TRUNCATE 清链后 COMMIT 丢行
        ts.tableLock.writeLock().lock();
        try {
            long lsn = tm.bumpWatermark(); // 原子推进水位：截断对快照 ≥ lsn 的读者可见
            RowVersionStore fresh = new RowVersionStore();
            Generation old = ts.generations;
            ts.versions = fresh;
            ts.generations = new Generation(fresh, lsn, old);
            compactGenerations(ts); // 丢弃已无读者需要的旧代（含存活计数归零）
        } finally {
            ts.tableLock.writeLock().unlock();
        }
    }

    /** RENAME TABLE a TO b：原地换表名（版本链保留），b 须不存在。 */
    @Override
    public void renameTable(String oldName, String newName) {
        ensureOpen();
        String old = normalize(oldName);
        String neu = normalize(newName);
        TableState ts = requireTable(old);
        ts.tableLock.writeLock().lock();
        try {
            if (tables.containsKey(neu)) {
                throw new IllegalArgumentException("table already exists: " + newName);
            }
            ts.schema = new Schema(neu, ts.schema.columns(), ts.schema.primaryKeyIndex());
            tables.put(neu, ts);
            tables.remove(old);
        } finally {
            ts.tableLock.writeLock().unlock();
        }
    }

    @Override
    public Schema schema(String table) {
        TableState ts = tables.get(normalize(table));
        return ts == null ? null : ts.schema;
    }

    @Override
    public List<String> tableNames() {
        List<String> names = new ArrayList<>(tables.keySet());
        java.util.Collections.sort(names);
        return names;
    }

    // ==================== DML ====================

    @Override
    public void insert(String table, Row row) throws IOException {
        write(table, (ts, t) -> {
            validateRow(ts, row);
            PK pk = row.pk();
            String tn = normalize(ts.schema.tableName());
            acquireLock(tn, pk, t);
            // 重复键校验：已提交行（未被本事务删除），或本事务自身已写入的活动行
            // （同一事务内重复 INSERT / INSERT 后再 UPDATE 都算冲突）。本事务 DELETE
            // 后的墓碑不算（允许删后重插）。
            boolean myTombstone = ts.versions.myLatestTombstone(pk, t.txnId());
            if ((ts.versions.hasCommitted(pk) && !myTombstone)
                    || ts.versions.myLatestRow(pk, t.txnId()) != null) {
                throw new IllegalArgumentException("duplicate primary key: " + pk);
            }
            Version v = new Version(t.txnId(), row);
            afterPutVersion(ts, pk, v);
            recordStatementWrite(tn, ts, pk, v, t);
            recordWrite(tn, pk, t);
        });
    }

    @Override
    public void update(String table, PK pk, Row row) throws IOException {
        write(table, (ts, t) -> {
            validateRow(ts, row);
            if (!pk.equals(row.pk())) {
                throw new IllegalArgumentException("update pk mismatch");
            }
            String tn = normalize(ts.schema.tableName());
            acquireLock(tn, pk, t);
            if (!ts.versions.hasCommitted(pk) && ts.versions.myLatestRow(pk, t.txnId()) == null) {
                throw new IllegalArgumentException("no such primary key: " + pk);
            }
            Version v = new Version(t.txnId(), row);
            afterPutVersion(ts, pk, v);
            recordStatementWrite(tn, ts, pk, v, t);
            recordWrite(tn, pk, t);
        });
    }

    @Override
    public void delete(String table, PK pk) throws IOException {
        write(table, (ts, t) -> {
            String tn = normalize(ts.schema.tableName());
            acquireLock(tn, pk, t);
            if (!ts.versions.hasCommitted(pk) && ts.versions.myLatestRow(pk, t.txnId()) == null) {
                throw new IllegalArgumentException("no such primary key: " + pk);
            }
            Version v = new Version(t.txnId(), null); // 墓碑
            afterPutVersion(ts, pk, v);
            recordStatementWrite(tn, ts, pk, v, t);
            recordWrite(tn, pk, t);
        });
    }

    @Override
    public Row get(String table, PK pk) {
        TableState ts = tables.get(normalize(table));
        if (ts == null) {
            return null;
        }
        Transaction t = activeContext().current();
        if (t != null) {
            // #23：快照在语句开始（beginStatement）刷新一次，get 不再逐调用刷新（语句级一致性）。
            // #10 read-your-writes：本事务写入恒在最新代（写目标），快照可能早于截断水位，
            // 故先查最新代自己的写（含墓碑），再按快照选代读历史。
            Row mine = ts.versions.myLatestRow(pk, t.txnId());
            if (mine != null) {
                return mine;
            }
            if (ts.versions.myLatestTombstone(pk, t.txnId())) {
                return null;
            }
            long snapshot = t.snapshot();
            return ts.select(snapshot).visibleRow(pk, t.txnId(), snapshot, tm::commitOf);
        }
        // #9 正确性：自动提交读注册低水位快照（先取低水位注册，再取实际快照）——防止
        // 版本裁剪/代压缩在「快照已定、链未读」窗口内按更高水位丢弃本读仍需要的版本。
        long reg = tm.watermark();
        long reader = readerKey();
        tm.registerActive(reader, reg);
        try {
            long snapshot = tm.watermark(); // >= reg：实际读快照
            return ts.select(snapshot).visibleRow(pk, -1, snapshot, tm::commitOf);
        } finally {
            tm.unregisterActive(reader);
        }
    }

    @Override
    public Cursor scan(String table, Filter filter) {
        return scan(table, null, filter);
    }

    @Override
    public Cursor scan(String table, List<String> columns, Filter filter) {
        TableState ts = tables.get(normalize(table));
        if (ts == null) {
            return Cursor.empty();
        }
        Transaction t = activeContext().current();
        int[] projection = mapColumns(ts.schema, columns);
        if (t != null) {
            // #23：快照在语句开始（beginStatement）刷新一次，scan 不再逐调用刷新（语句级一致性）
            long snapshot = t.snapshot();
            RowVersionStore store = ts.select(snapshot);
            return new MvccScanCursor(keySnapshot(ts, store, t.txnId()), store, ts.versions,
                    t.txnId(), snapshot, filter, projection, null, tm);
        }
        // #9：自动提交扫描注册低水位（与 get 同窗口保护）；注册持续到游标 close——流式惰性解析
        // 期间版本裁剪水位不得高于本扫描快照，否则可能裁掉尚未读取的可见版本。
        long reg = tm.watermark();
        long reader = -SCAN_READER_SEQ.incrementAndGet(); // 每游标唯一键：同线程嵌套扫描互不覆盖
        tm.registerActive(reader, reg);
        long snapshot = tm.watermark(); // >= reg：实际读快照
        RowVersionStore store = ts.select(snapshot);
        return new MvccScanCursor(keySnapshot(ts, store, -1), store, ts.versions,
                -1, snapshot, filter, projection, reader, tm);
    }

    /** #23 B2：键枚举快照（流式解析期间键源不随并发写入漂移）。事务内读的键源 =
     * 所选代链 ∪ 最新代链（本事务写入恒在最新代，其主键可能不存在于旧代链中）。 */
    private static Iterator<PK> keySnapshot(TableState ts, RowVersionStore store, long myTxn) {
        if (myTxn != -1 && store != ts.versions) {
            Set<PK> keys = new HashSet<>(store.chainKeys());
            keys.addAll(ts.versions.chainKeys());
            return new ArrayList<>(keys).iterator();
        }
        return new ArrayList<>(store.chainKeys()).iterator();
    }

    /**
     * #23 B2：row_mvcc 流式扫描游标——按主键惰性解析可见版本，避免 scan 一次性物化全部行
     * （大表扫描内存 = 当前 1 行 + 键集快照，替代全量行物化）。
     * <p>
     * 每键可见行在 {@link #next()} 时按快照可见性解析；read-your-writes 跨代逻辑与物化版
     * collectVisible 完全一致：最新代链上本事务自己的版本优先（含墓碑），否则回所选代按快照
     * 可见性取链上首个已提交版本。非事务扫描在游标生命周期内保持 reader 活动登记（close 注销）。
     */
    private static final class MvccScanCursor implements Cursor {
        private final Iterator<PK> keys;
        private final RowVersionStore store;   // 所选代存储（快照可见性解析）
        private final RowVersionStore latest;  // 最新代存储（read-your-writes 键源）
        private final long myTxn;              // -1 = 非事务读
        private final long snapshot;
        private final TransactionManager tm;
        private final Filter filter;
        private final int[] projection;
        private final Long reader;             // 非事务扫描登记的活动键；null = 事务内
        private Row current;

        MvccScanCursor(Iterator<PK> keys, RowVersionStore store, RowVersionStore latest,
                       long myTxn, long snapshot, Filter filter, int[] projection, Long reader,
                       TransactionManager tm) {
            this.keys = keys;
            this.store = store;
            this.latest = latest;
            this.myTxn = myTxn;
            this.snapshot = snapshot;
            this.tm = tm;
            this.filter = filter == null ? Filter.all() : filter;
            this.projection = projection == null ? null : projection.clone();
            this.reader = reader;
        }

        @Override
        public boolean next() {
            while (keys.hasNext()) {
                PK pk = keys.next();
                Row r = visible(pk);
                if (r != null && filter.matches(r)) {
                    current = project(r);
                    return true;
                }
            }
            current = null;
            return false;
        }

        /** 该主键对当前快照的可见行（与 collectVisible 逐键逻辑一致）。 */
        private Row visible(PK pk) {
            if (myTxn != -1 && store != latest) {
                Row mine = latest.myLatestRow(pk, myTxn);
                if (mine != null) {
                    return mine;
                }
                if (latest.myLatestTombstone(pk, myTxn)) {
                    return null;
                }
            }
            return store.visibleRow(pk, myTxn, snapshot, tm::commitOf);
        }

        @Override
        public Row row() {
            return current;
        }

        @Override
        public void close() {
            if (reader != null) {
                tm.unregisterActive(reader);
            }
        }

        /** 应用投影；无投影返回原行。 */
        private Row project(Row r) {
            if (projection == null) {
                return r;
            }
            byte[][] vals = new byte[projection.length][];
            for (int i = 0; i < projection.length; i++) {
                vals[i] = r.get(projection[i]);
            }
            return new Row(r.pk(), vals);
        }
    }

    // ==================== 事务 ====================

    @Override
    public long begin() {
        ensureOpen();
        return activeContext().begin(isolation).txnId();
    }

    /**
     * #23 B2 + #25 B3：语句开始——RC 下刷新一次快照（语句内 get/scan 共享同一快照），
     * 并重置本事务的语句撤销日志（新语句的写撤销起点）。
     */
    @Override
    public void beginStatement() {
        TransactionContext c = activeContext();
        c.beginStatement();
        Transaction t = c.current();
        if (t != null) {
            statementUndo.put(t.txnId(), new ArrayList<StmtUndo>());
        }
    }

    /** #25 B3：语句级回滚——撤销本语句压入的版本，事务保持活动（对齐 MySQL 语句级原子性）。 */
    @Override
    public void rollbackStatement() {
        TransactionContext c = activeContext();
        Transaction t = c.current();
        if (t == null) {
            return;
        }
        List<StmtUndo> undo = statementUndo.remove(t.txnId());
        if (undo == null) {
            return;
        }
        for (int i = undo.size() - 1; i >= 0; i--) {
            StmtUndo u = undo.get(i);
            if (u.ts.versions.removeVersion(u.pk, u.v)) {
                trackVersionRemoved(u.v.creatorTxn); // #30 D2：存活计数 -1
            }
            // 该键若无本事务更早版本残留（语句前状态才是权威）→ 从写集剔除，
            // 否则 commit 的 commitApplied(myLatestRow=null) 会误删已提交行。
            if (u.ts.versions.myLatestRow(u.pk, t.txnId()) == null) {
                t.forgetWrite(u.table, u.pk); // #5：同步清理写时刻快照登记
            }
        }
    }

    @Override
    public void commit() {
        ensureOpen();
        TransactionContext c = activeContext();
        Transaction t = c.current();
        long id = t != null ? t.txnId() : -1;
        try {
            c.commit(); // 冲突检测失败抛 CommitConflictException（ctx 已清理 = 中止）
        } finally {
            if (t != null) {
                releaseTableReadLocks(t); // #39 D4：提交后释放表级读锁（DDL 写锁才可继续）
            }
            if (id >= 0) {
                statementUndo.remove(id);
                // #30 D2：只读/全回滚事务提交后无存活版本 → 无读者需要其提交序号，清理 commitOfTxn
                if (tm.commitOf(id) != null && liveVersions.get(id) == null) {
                    tm.removeCommitOf(id);
                }
            }
        }
    }

    @Override
    public void rollback() {
        ensureOpen();
        TransactionContext c = activeContext();
        Transaction t = c.current();
        long id = t != null ? t.txnId() : -1;
        try {
            if (t != null) {
                removeTxnVersions(t); // #7：物理移除本事务版本（防回滚后版本链无限增长）
            }
            c.rollback();
        } finally {
            if (t != null) {
                releaseTableReadLocks(t); // #39 D4：回滚后释放表级读锁
            }
            if (id >= 0) {
                statementUndo.remove(id);
            }
        }
    }

    @Override
    public boolean inTransaction() {
        return activeContext().inTransaction();
    }

    // ==================== 版本 / 统计 ====================

    @Override
    public long currentVersion() {
        return tm.watermark();
    }

    @Override
    public long rowCount(String table) {
        TableState ts = tables.get(normalize(table));
        return ts == null ? 0 : ts.versions.committedCount();
    }

    @Override
    public long dataSize(String table) {
        TableState ts = tables.get(normalize(table));
        if (ts == null) {
            return 0;
        }
        long total = 0;
        for (Row r : ts.versions.committedRows().values()) {
            total += RowCodec.encodeRow(r).length;
        }
        return total;
    }

    /** 内存引擎：WAL 重放无意义。 */
    @Override
    public void applyWal(WalEntry entry) {
    }

    // ==================== 提交效果（冲突检测 + committedRows 应用，#40 D7 拆两法） ====================

    /**
     * first-committer-wins 冲突检测（只读、无副作用）：写集内每个键扫链，存在「非本事务创建、
     * 且提交序号 > 本事务写该键时的快照」的已提交版本 → 抛 {@link CommitConflictException}。
     * 由 {@link TransactionContext#commit()} 在登记提交序号之前调用。
     * <p>
     * #5 正确性：必须用「写时刻快照」（{@link Transaction#writeSnapshot}）而非提交时
     * {@link Transaction#snapshot()}——READ_COMMITTED 下快照逐语句刷新，提交时可能已被
     * 后续语句推高，从而漏掉「写锁阻塞窗口内他人提交」的 lost update（行锁阻塞期间本事务
     * 快照未变，他人提交序号却已超过它）。
     */
    private void conflictCheckCommit(Transaction txn) {
        for (Transaction.WrittenKey wk : txn.writtenKeys()) {
            TableState ts = tables.get(wk.table);
            if (ts == null) {
                continue;
            }
            long writeSnap = txn.writeSnapshot(wk);
            Long conflict = ts.versions.conflictingCommit(wk.pk, txn.txnId(), writeSnap, tm::commitOf);
            if (conflict != null) {
                throw new CommitConflictException("write conflict on " + wk.table + " pk=" + wk.pk
                        + " (committed by txn " + conflict + " after snapshot " + writeSnap + ')');
            }
        }
    }

    /**
     * 提交后应用：按写集应用 committedRows（墓碑 → 移除，行 → 置入）。由
     * {@link TransactionContext#commit()} 在登记提交序号之后调用——此时本事务的变更已对
     * 快照 ≥ 其序号的读者可见，committedRows 更新与版本链可见性一致。
     */
    private void applyCommitEffect(Transaction txn) {
        for (Transaction.WrittenKey wk : txn.writtenKeys()) {
            TableState ts = tables.get(wk.table);
            if (ts == null) {
                continue;
            }
            Row myRow = ts.versions.myLatestRow(wk.pk, txn.txnId());
            ts.versions.commitApplied(wk.pk, myRow);
        }
    }

    // ==================== 内部工具 ====================

    /** 写操作入口：隐式事务（无当前事务时自动 begin/commit）或显式事务内执行。 */
    private void write(String table, WriteOp op) throws IOException {
        ensureOpen();
        String name = normalize(table);
        TableState ts = tables.get(name);
        if (ts == null) {
            throw new IllegalArgumentException("no such table: " + table);
        }
        TransactionContext c = activeContext();
        Transaction t = c.current();
        boolean implicit = t == null;
        if (implicit) {
            t = c.begin(isolation);
        }
        // #39 D4：表级读锁——DDL（TRUNCATE/DROP/RENAME 写锁）须等本事务结束；同事务每表只取一次
        //（Set 判重，可重入）；提交/回滚时统一释放。锁顺序恒为「表 → 行」，与 DDL 写锁无死锁。
        if (t.tableLocks().add(ts.tableLock)) {
            ts.tableLock.readLock().lock();
        }
        // 显式事务：快照已在语句开始（beginStatement）刷新，写不再逐调用刷新（#23 语句级一致性）
        try {
            // 读锁获取后再验表仍存在：获取前可能已被 DDL 写锁删除
            if (tables.get(name) != ts) {
                throw new IllegalArgumentException("no such table: " + table);
            }
            op.run(ts, t);
        } catch (java.io.IOException e) {
            if (implicit) {
                c.rollback(); // 释放锁 + 清理；异常重新抛出
                releaseTableReadLocks(t);
            }
            throw e;
        } catch (RuntimeException e) {
            if (implicit) {
                c.rollback();
                releaseTableReadLocks(t);
            }
            throw e;
        }
        if (implicit) {
            try {
                c.commit(); // 隐式事务提交：冲突检测 + committedRows 应用 + 释放锁
            } finally {
                releaseTableReadLocks(t);
            }
        }
    }

    /** #39 D4：释放事务持有的全部表级读锁（提交/回滚后；按锁对象释放，重命名/删表不影响）。 */
    private void releaseTableReadLocks(Transaction t) {
        for (ReentrantReadWriteLock lock : t.tableLocks()) {
            lock.readLock().unlock();
        }
        t.tableLocks().clear();
    }

    /** 获取行锁（本事务已持有则跳过，避免 ReentrantLock 重入计数与 Set 释放不匹配）。 */
    private void acquireLock(String table, PK pk, Transaction t) {
        String key = LockManager.keyOf(table, pk.bytes());
        if (t.locks().contains(key)) {
            return;
        }
        locks.lock(key, lockTimeoutMs);
        t.locks().add(key);
    }

    /** 记录写集（锁键已含于 t.locks，无需重复登记，仅记 writtenKeys 供冲突检测）。 */
    private void recordWrite(String table, PK pk, Transaction t) {
        t.recordWrite(table, pk, null);
    }

    /**
     * #9 自动提交读者在活动快照注册表中的键：取当前线程 id 的负数——事务号恒为正，不冲突。
     * 用于 {@link #get(String, PK)} 等同步读（单次注册即可，读毕即注销）。
     */
    private static long readerKey() {
        return -Math.abs(Thread.currentThread().getId()) - 1L;
    }

    /**
     * #23 B2：流式扫描 reader 唯一键序列。与 {@link #readerKey()}（线程派生）不同——
     * 流式扫描游标生命周期可跨多次读回调，同一线程可能同时持有多个非事务扫描游标
     * （如嵌套引擎级 scan），每游标唯一键避免注册互相覆盖。
     */
    private static final AtomicLong SCAN_READER_SEQ = new AtomicLong();

    /** #7：回滚时物理移除本事务在各表链上的版本（其位置在链头，行锁串行化保证）。 */
    private void removeTxnVersions(Transaction t) {
        for (Transaction.WrittenKey wk : t.writtenKeys()) {
            TableState ts = tables.get(wk.table);
            if (ts == null) {
                continue;
            }
            int n = ts.versions.removeTxnVersions(wk.pk, t.txnId());
            for (int i = 0; i < n; i++) {
                trackVersionRemoved(t.txnId());
            }
        }
    }

    /** #8：清空表全部代（含截断保留的旧代）的版本与已提交行，逐版本维护存活计数。 */
    private void clearTableVersions(TableState ts) {
        Generation g = ts.generations;
        while (g != null) {
            g.store.clearAll(this::trackVersionRemoved);
            g = g.older;
        }
    }

    /**
     * #10 代压缩：丢弃覆盖区间完全在 minActiveSnapshot 之下的旧代（其版本已无任何读者可达），
     * 并逐版本回调存活计数归零。保留链从最新向下到「最后一个上界 > min」的代。
     */
    private void compactGenerations(TableState ts) {
        Generation head = ts.generations;
        if (head == null) {
            return;
        }
        Generation c = compactChain(head, tm.minActiveSnapshot(), this::trackVersionRemoved);
        if (c != head) {
            ts.generations = c;
        }
    }

    /**
     * #10 重建代链：保留「上界 &gt; minSnapshot」的最新前缀。上界 = 链中上一代的 from
     * （最新代 = MAX）。被丢弃旧代的版本逐个回调 {@code dropped}；前缀重建为不可变新链。
     */
    private static Generation compactChain(Generation head, long minSnapshot,
                                           java.util.function.LongConsumer dropped) {
        Generation kept = head;
        Generation cur = head;
        Generation prev = null;
        while (cur != null) {
            long to = prev == null ? Long.MAX_VALUE : prev.from;
            if (to <= minSnapshot) {
                break; // cur 及其下方全部丢弃
            }
            kept = cur;
            prev = cur;
            cur = cur.older;
        }
        if (cur != null) {
            Generation d = cur;
            while (d != null) {
                d.store.forEachVersion(dropped);
                d = d.older;
            }
        }
        List<Generation> keep = new ArrayList<>();
        cur = head;
        while (cur != null) {
            keep.add(cur);
            if (cur == kept) {
                break;
            }
            cur = cur.older;
        }
        Generation result = null;
        for (int i = keep.size() - 1; i >= 0; i--) {
            Generation g = keep.get(i);
            result = new Generation(g.store, g.from, result);
        }
        return result;
    }

    // ==================== #30 D2 存活版本计数 + 链裁剪 ====================

    /** 压入版本后：存活计数 +1，并裁剪该键版本链（以当前活动事务最小快照为水位）。 */
    private void afterPutVersion(TableState ts, PK pk, Version v) {
        ts.versions.putVersion(pk, v);
        liveVersions.merge(v.creatorTxn, 1L, Long::sum);
        ts.versions.pruneVersions(pk, tm.minActiveSnapshot(), tm::commitOf, this::trackVersionRemoved);
    }

    /**
     * 版本被移除（语句回滚/链裁剪/TRUNCATE）：存活计数 -1；归零且已提交 → 清理 commitOfTxn。
     * 事务未提交时 commitOf 尚为空，无需清理；待其提交时由 {@link #commit()} 兜底检查。
     */
    private void trackVersionRemoved(long txnId) {
        liveVersions.compute(txnId, (k, n) -> {
            if (n == null || n <= 1) {
                if (tm.commitOf(txnId) != null) {
                    tm.removeCommitOf(txnId);
                }
                return null;
            }
            return n - 1;
        });
    }

    // ==================== #30 D2 测试钩子 ====================

    /** 指定主键链上版本数（验证裁剪有界）。 */
    int chainDepth(String table, PK pk) {
        TableState ts = tables.get(normalize(table));
        return ts == null ? 0 : ts.versions.chainDepth(pk);
    }

    /** 事务的提交序号；未登记返回 -1（验证 commitOfTxn 裁剪）。 */
    long commitOf(long txnId) {
        Long c = tm.commitOf(txnId);
        return c == null ? -1 : c;
    }

    /** 事务的存活版本数；无登记返回 0（验证存活计数归零后清理 commitOf）。 */
    long liveVersionCount(long txnId) {
        Long n = liveVersions.get(txnId);
        return n == null ? 0 : n;
    }

    /** 记录语句级撤销条目（#25 B3）：无活动语句（引擎直用、未走 beginStatement）时 no-op。 */
    private void recordStatementWrite(String table, TableState ts, PK pk, Version v, Transaction t) {
        List<StmtUndo> undo = statementUndo.get(t.txnId());
        if (undo != null) {
            undo.add(new StmtUndo(table, ts, pk, v));
        }
    }

    private void ensureOpen() {
        if (!open) {
            throw new IllegalStateException("engine not open");
        }
    }

    private TableState requireTable(String table) {
        TableState ts = tables.get(normalize(table));
        if (ts == null) {
            throw new IllegalArgumentException("no such table: " + table);
        }
        return ts;
    }

    private static String normalize(String table) {
        return table == null ? null : table.toLowerCase(Locale.ROOT);
    }

    private static void validateRow(TableState ts, Row row) {
        if (row.size() != ts.schema.columnCount()) {
            throw new IllegalArgumentException("row column count " + row.size()
                    + " != schema " + ts.schema.columnCount() + " for table " + ts.schema.tableName());
        }
    }

    /** 列名 → 索引 投影数组；columns 为 null 返回 null（全列）。 */
    private static int[] mapColumns(Schema schema, List<String> columns) {
        if (columns == null) {
            return null;
        }
        int[] projection = new int[columns.size()];
        for (int i = 0; i < columns.size(); i++) {
            int idx = schema.indexOf(columns.get(i));
            if (idx < 0) {
                throw new IllegalArgumentException("no such column: " + columns.get(i) + " in " + schema.tableName());
            }
            projection[i] = idx;
        }
        return projection;
    }
}
