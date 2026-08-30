package com.github.obhen233.engine.row;

import com.github.obhen233.backup.BinlogEntry;
import com.github.obhen233.backup.BinlogManager;
import com.github.obhen233.common.FileUtil;
import com.github.obhen233.common.Log;
import com.github.obhen233.engine.AlterOp;
import com.github.obhen233.engine.Cursor;
import com.github.obhen233.engine.EngineCapability;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.Filter;
import com.github.obhen233.engine.ListCursor;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.SchemaMigration;
import com.github.obhen233.engine.SequenceData;
import com.github.obhen233.engine.SequenceFile;
import com.github.obhen233.engine.SequenceStore;
import com.github.obhen233.engine.SessionScopedEngine;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.StorageEngineFactory;
import com.github.obhen233.engine.TransactionalEngine;
import com.github.obhen233.storage.btree.KeyComparator;
import com.github.obhen233.storage.btree.VarBTree;
import com.github.obhen233.storage.btree.VarBTreeCursor;
import com.github.obhen233.storage.wal.Checkpoint;
import com.github.obhen233.storage.wal.Recovery;
import com.github.obhen233.storage.wal.WalEntry;
import com.github.obhen233.storage.wal.WalManager;
import com.github.obhen233.storage.wal.WalReader;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import com.github.obhen233.type.collation.CollationKeys;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;

/**
 * row_disk 引擎：磁盘行式（对标 InnoDB）——组合 P2 变长 B+ 树（聚簇索引）+ P3 BufferPool + P5 WAL。
 * <p>
 * 存储布局（每表一组文件，位于 {@code dbPath}）：
 * <ul>
 *   <li>{@code catalog.bin}：表定义目录（schema + 二级索引定义，权威来源，DDL 即重写）；</li>
 *   <li>{@code wal.log}：共享 WAL（{@link WalManager}，LSN/事务号分配、提交 force）；</li>
 *   <li>{@code <table>.tree}：聚簇索引 —— key=主键、value={@code RowCodec.encodeRow} 整行；</li>
 *   <li>{@code <table>.<index>.idx}：二级索引 —— key={@link SecondaryIndex#encode 列值+主键}、value=主键。</li>
 * </ul>
 * <p>
 * 写入路径（WAL-first）：{@code 自动提交} = append 记录 + {@code force} 落盘 → 写树（脏页）；
 * 事务 = deferred-write（变更先入内存 overlay，{@link #commit} 时先 force COMMIT 再写树）。
 * <p>
 * 崩溃恢复（no-steal + 幂等重放）：{@link #restore} = 加载 catalog → 全量幂等重放 WAL
 * （插入/更新/删除按 put/remove，表定义 create-if-missing）→ **重建全部二级索引**
 * （从聚簇树扫描重填，保证索引与数据一致）。因 WAL 永不截断（P6 简化为正确性优先），
 * 任意崩溃点重放都收敛到一致状态；checkpoint 刷盘 + 记录水位为后续剪枝预留。
 * <p>
 * 事务（P6 简化：单活动事务，单线程模型）：事务内变更对其它读不可见（仅本事务 overlay），
 * 提交先落盘再写数据（no-steal 天然成立）。读路径 {@code get}/{@code scan} 在事务内合并 overlay
 * （read-your-writes）。二级索引等值点查 + 回表见 {@link #lookupByIndex}。
 */
public final class RowDiskEngine implements StorageEngine, TransactionalEngine, SequenceStore,
        SessionScopedEngine<RowDiskEngine.RowDiskTx>, EngineCapability {

    /** 引擎名（db.md 约定 "row_disk"）。 */
    public static final String ENGINE_NAME = "row_disk";
    /** 共享 WAL 文件名。 */
    public static final String WAL_FILE = "wal.log";
    /** 聚簇索引文件后缀。 */
    public static final String TREE_SUFFIX = ".tree";
    /** 二级索引文件后缀。 */
    public static final String INDEX_SUFFIX = ".idx";
    /** P30 快吞：自动提交 DML 的 fsync 批阈值（每 N 条 DML 才 force 一次 WAL+binlog；1=逐条 force）。 */
    public static final String KEY_INGEST_FSYNC_COUNT = "ingest.fsync.count";

    private static final Logger LOG = Log.get(RowDiskEngine.class);

    private final ConcurrentHashMap<String, DiskTableState> tables = new ConcurrentHashMap<>();

    private EngineContext ctx;
    private Path dbPath;
    private WalManager wal;
    private SequenceFile sequenceFile; // P23 序列持久化（sequences.bin），open 时创建

    // ---- P20 binlog（提交后变更流） ----
    private BinlogManager binlog;
    /** binlog 是否本引擎自建（ctx 未提供共享实例时 true；mix 由协调器提供并关闭）。 */
    private boolean binlogOwned;

    // ---- P30 快吞：自动提交 DML 批量 fsync（ingest.fsync.count） ----
    /** 已追加未 force 的自动提交 DML 计数；达阈值或 flush/checkpoint/close/commit 时清零并 force。 */
    private int ingestFsyncCount = 1;
    private int pendingForces;

    // ---- 会话级事务状态（B7：每连接一个 RowDiskTx，经 runInSession 绑定当前线程） ----
    private final ThreadLocal<RowDiskTx> activeTx = new ThreadLocal<>();
    private final RowDiskTx defaultTx = new RowDiskTx();

    /** WAL 权威恢复期间维护的二级索引定义：表名(规范化) → 索引名 → 定义（随 ALTER 重命名/删列联动）。 */
    private Map<String, Map<String, IndexDef>> recoveryIndexDefs;

    // ---- #26 B7 测试钩子：每次写二级索引前调用，可抛 IOException 模拟中途 I/O 失败 ----
    private IndexWriteHook indexWriteHook;

    /** #26 B7：applyRowToTreeAndIndexes 每写一个二级索引前调用（仅测试注入，正常为 null）。 */
    interface IndexWriteHook {
        void beforeWrite() throws IOException;
    }

    void setIndexWriteHook(IndexWriteHook hook) {
        this.indexWriteHook = hook;
    }

    private static final class TxOp {
        Row oldRow;
        Row newRow;

        TxOp(Row oldRow, Row newRow) {
            this.oldRow = oldRow;
            this.newRow = newRow;
        }
    }

    /** 单会话事务状态（B7 会话级隔离）：事务号 + deferred-write overlay。 */
    static final class RowDiskTx {
        long activeTxId = -1;
        /** 表名(规范化) → 主键 → 变更操作（oldRow=提交前旧值，newRow=当前值，null 表示删除）。 */
        Map<String, Map<PK, TxOp>> overlay;
        /** #25 B3 语句级回滚：本语句写入的条目及其语句前快照（beginStatement 重置）。 */
        List<StmtUndo> statementUndo;

        boolean inTransaction() {
            return activeTxId >= 0;
        }
    }

    /** 语句级撤销条目（#25 B3）：before=null 表示语句前该键不在 overlay（撤销=移除）；
     * before 非 null 为本语句改写前的旧条目快照（撤销=恢复，因 txUpdate/txDelete 会原地改 newRow）。 */
    static final class StmtUndo {
        final String table;
        final PK pk;
        final TxOp before;

        StmtUndo(String table, PK pk, TxOp before) {
            this.table = table;
            this.pk = pk;
            this.before = before;
        }
    }

    /** 当前线程生效的事务状态：会话绑定优先，否则默认 {@link #defaultTx}（引擎直用语义）。 */
    private RowDiskTx activeTx() {
        RowDiskTx t = activeTx.get();
        return t != null ? t : defaultTx;
    }

    // ==================== 会话上下文（B7 网络层，对齐 row_mvcc） ====================

    @Override
    public RowDiskTx newTransactionContext() {
        return new RowDiskTx();
    }

    /**
     * 在指定的会话事务状态内执行任务：保存当前线程绑定 → 设置会话状态 → 执行 →
     * finally 恢复原绑定。多连接共享 Netty EventLoop 线程时，因设置/执行/恢复是同步的，
     * 不同会话的通道事件不会交错，事务槽保持隔离。
     */
    @Override
    public <R> R runInSession(RowDiskTx session, Callable<R> task) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(task, "task");
        RowDiskTx prev = activeTx.get();
        activeTx.set(session);
        try {
            return task.call();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("session task failed", e);
        } finally {
            if (prev == null) {
                activeTx.remove();
            } else {
                activeTx.set(prev);
            }
        }
    }

    @Override
    public boolean inTransaction(RowDiskTx ctx) {
        return ctx.inTransaction();
    }

    /** 连接断开：回滚指定会话未提交事务（best-effort）。 */
    @Override
    public void rollbackSession(RowDiskTx ctx) {
        if (!ctx.inTransaction()) {
            return;
        }
        runInSession(ctx, () -> {
            try {
                rollback();
            } catch (IOException | IllegalStateException ignore) {
                // best-effort：连接关闭时无需报告
            }
            return null;
        });
    }

    RowDiskEngine() {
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
                return new RowDiskEngine();
            }
        };
    }

    // ==================== 元数据 ====================

    @Override
    public String engineName() {
        return ENGINE_NAME;
    }

    /** 数据目录（P26 事件持久化）：本引擎 catalog/tree 所在 dbPath。 */
    @Override
    public Path dataDirectory() {
        return dbPath;
    }

    /** binlog 管理器（P20）：引擎自建（dbPath/binlog/）或 mix 共享实例。 */
    @Override
    public BinlogManager binlogManager() {
        return binlog;
    }

    @Override
    public String ddl() {
        return "CREATE TABLE t (...) ENGINE=row_disk /* disk row store: clustered index + secondary index + WAL crash safety */";
    }

    // ==================== 生命周期 ====================

    @Override
    public synchronized void open(EngineContext ctx) throws IOException {
        if (this.ctx != null) {
            throw new IllegalStateException("engine already open");
        }
        this.ctx = ctx;
        this.dbPath = ctx.dbPath();
        FileUtil.ensureDir(dbPath);
        this.sequenceFile = new SequenceFile(dbPath);
        // P20 binlog：ctx 未提供共享实例（mix 场景）则本引擎自建于 dbPath/binlog/
        this.binlog = ctx.binlogManager();
        this.binlogOwned = binlog == null;
        if (binlog == null) {
            binlog = new BinlogManager(dbPath, ctx.scheduler(), ctx.config());
        }
        // P30 快吞：自动提交 DML 批 fsync 阈值（1=逐条 force，保持默认行为）
        this.ingestFsyncCount = Math.max(1, ctx.config().getInt(KEY_INGEST_FSYNC_COUNT, 1));
        this.pendingForces = 0;
        restore();
    }

    @Override
    public synchronized void restore() throws IOException {
        // 0. catalog → 兜底表定义（WAL 权威为主；catalog 仅用于 WAL 缺失表/索引定义）
        Map<String, Catalog.TableDef> defs = Catalog.load(dbPath);

        // 1. WAL（恢复 lsn/txId 水位；文件不存在则创建）
        if (wal != null) {
            wal.close();
        }

        // #31 D1 分派：有检查点 → 信任树 + 增量重放（截断后的新 WAL）；无 → 全量重放旧路径。
        long ckpt = Checkpoint.load(dbPath);
        if (ckpt >= 0) {
            restoreFromCheckpoint(defs, ckpt);
        } else {
            restoreFromScratch(defs);
        }
        defaultTx.activeTxId = -1;
        defaultTx.overlay = null;
        activeTx.remove(); // 当前线程若曾绑定会话上下文，一并清理
    }

    /** #31 D1 信任路径：直接打开 catalog 表的既有树（schema tag 识别实际 schema），只增量重放
     *  checkpoint 之后的 WAL 记录。树即快照（checkpoint 已刷盘），崩溃于 DDL 后 updateCatalog 前的
     *  tag 偏差由 redoWal 幂等性 + 末尾 updateCatalog 自愈。 */
    private void restoreFromCheckpoint(Map<String, Catalog.TableDef> defs, long ckpt) throws IOException {
        // #21 D1 单遍读 WAL：截断后 WAL 只读一次，水位构造与增量重放共用同一份记录列表。
        List<WalEntry> entries = WalReader.readAll(dbPath.resolve(WAL_FILE), 0);
        tables.clear();
        recoveryIndexDefs = new LinkedHashMap<>();
        // 打开 catalog 全部表（打开既有树/缺文件建空树），登记 catalog 索引定义为基（尾部 CREATE/DROP INDEX 续改）。
        // 二级索引文件不在此开——applyIndexDefs 登记占位、rebuildAllIndexes 重建，与全量路径一致。
        for (Catalog.TableDef def : defs.values()) {
            String name = normalize(def.schema.tableName());
            DiskTableState ts = openTrustedTable(def.schema);
            tables.put(name, ts);
            Map<String, IndexDef> sub = new LinkedHashMap<>();
            for (IndexDef ix : def.indexes) {
                sub.put(normalize(ix.name()), ix);
            }
            recoveryIndexDefs.put(name, sub);
        }
        // 增量重放 checkpoint 后记录（DDL 幂等：ALTER 按 tag 判已迁移、RENAME 文件已移则直接认新名）
        Recovery.Result r = Recovery.recover(entries, this::redoWal, ckpt);
        // 截断后 WAL 空：以 checkpoint LSN 为基水位（防 LSN 重编号误剪新记录，P22 坑）
        wal = new WalManager(dbPath.resolve(WAL_FILE), true, ckpt, r.maxLsn(), r.maxTxId());
        LOG.info("row_disk restore(checkpoint): ckpt={}, replayed tail, lsn={}", ckpt, wal.currentLsn());
        applyIndexDefs();
        rebuildAllIndexes();
        updateCatalog(); // self-heal：catalog 收敛到重放后的最终 schema/索引
    }

    /** 全量重放路径（无检查点 / 检查点非法）：删全部树文件 → 从空重放 WAL → catalog 兜底 → 重建索引。 */
    private void restoreFromScratch(Map<String, Catalog.TableDef> defs) throws IOException {
        // #21 D1 单遍读 WAL：读入一次，水位构造与全量重放共用同一份记录列表（免第二遍磁盘读）。
        List<WalEntry> entries = WalReader.readAll(dbPath.resolve(WAL_FILE), 0);
        // WAL 权威恢复：删全部聚簇树/索引树文件 → 从空全量重放（含 DDL 记录按序迁移）。
        //    因 WAL 永不截断且记录按序追加，任意崩溃点重放都收敛——DDL 变更（ALTER/TRUNCATE/
        //    RENAME/CREATE INDEX）在重放中按历史顺序作用，避免「把旧 schema 编码的行重放进已迁移树」的损坏。
        deleteAllTableFiles();
        tables.clear();
        recoveryIndexDefs = new LinkedHashMap<>();
        Recovery.Result r = Recovery.recover(entries, this::redoWal, -1);
        wal = new WalManager(dbPath.resolve(WAL_FILE), true, 0, r.maxLsn(), r.maxTxId());
        LOG.info("row_disk restore: WAL replayed, lsn={}", wal.currentLsn());
        // catalog 兜底：WAL 未重建的表（防御性），按 catalog 定义建空表并登记索引定义
        for (Catalog.TableDef def : defs.values()) {
            String name = normalize(def.schema.tableName());
            if (!tables.containsKey(name)) {
                createTableState(def.schema, new ArrayList<IndexDef>());
                Map<String, IndexDef> sub = recoveryIndexDefs.computeIfAbsent(name, k -> new LinkedHashMap<>());
                for (IndexDef ix : def.indexes) {
                    sub.put(normalize(ix.name()), ix);
                }
            }
        }
        applyIndexDefs();
        rebuildAllIndexes();
        updateCatalog();
    }

    @Override
    public synchronized void flush() throws IOException {
        ensureOpen();
        forceNow(); // P30 快吞：强制 WAL+binlog 落盘并清零批计数
        for (DiskTableState ts : tables.values()) {
            ts.tree().flush();
            for (SecondaryIndex ix : ts.indexes()) {
                ix.tree().flush();
            }
        }
    }

    /**
     * 检查点（#31 D1 快照 + WAL 截断）：force WAL → 刷全部树（脏页落盘，含 schema tag）→
     * 记录水位 → **截断 WAL**。此后恢复走「信任树 + 增量重放」路径（见 {@link #restore}）。
     * 崩溃于 save 与 truncate 之间：ckpt 已写但 WAL 未截断 → 信任路径按水位剪枝跳过全部旧记录，
     * 树已含全部数据，收敛；崩溃于 truncate 后：WAL 空，仅重放截断后新记录。两种窗口均一致。
     */
    @Override
    public synchronized void checkpoint() throws IOException {
        ensureOpen();
        // #1 事务守卫：deferred-write 下未提交变更尚未进树，此时截断 WAL 会丢失该事务的
        //     redo 记录——事务后续 commit 若崩溃在树落盘前，恢复时无记录可重放 → 数据丢失。
        if (inTransaction()) {
            throw new IllegalStateException("checkpoint is not allowed inside an open transaction; "
                    + "commit or rollback first");
        }
        forceNow(); // P30 快吞：强制 WAL+binlog 落盘并清零批计数
        for (DiskTableState ts : tables.values()) {
            ts.tree().flush();
            for (SecondaryIndex ix : ts.indexes()) {
                ix.tree().flush();
            }
        }
        Checkpoint.save(dbPath, wal.currentLsn());
        wal.truncate();
        LOG.info("row_disk checkpoint: lsn={}, wal truncated", wal.currentLsn());
    }

    @Override
    public synchronized void close() throws IOException {
        if (wal == null) {
            return;
        }
        IOException first = null;
        for (DiskTableState ts : tables.values()) {
            try {
                ts.tree().flush();
                ts.tree().close();
                for (SecondaryIndex ix : ts.indexes()) {
                    ix.tree().close();
                }
            } catch (IOException e) {
                if (first == null) {
                    first = e;
                }
            }
        }
        try {
            forceNow(); // P30 快吞：强制 WAL+binlog 落盘并清零批计数
            wal.close();
        } catch (IOException e) {
            if (first == null) {
                first = e;
            }
        }
        wal = null;
        // 自建的 binlog 随引擎关闭；mix 共享实例由协调器统一关闭
        if (binlogOwned && binlog != null) {
            try {
                binlog.force();
                binlog.close();
            } catch (IOException e) {
                if (first == null) {
                    first = e;
                }
            }
            binlog = null;
        }
        if (first != null) {
            throw first;
        }
    }

    // ==================== DDL（表） ====================

    @Override
    public synchronized void createTable(Schema schema) {
        ensureOpen();
        rejectPartitioned(schema); // P26：MVP 仅 row_mem 支持分区表
        if (!schema.hasPrimaryKey()) {
            throw new IllegalArgumentException("row_disk requires a primary key: " + schema.tableName());
        }
        String name = normalize(schema.tableName());
        if (tables.containsKey(name)) {
            throw new IllegalStateException("table already exists: " + schema.tableName());
        }
        try {
            VarBTree tree = VarBTree.create(treeFile(name), pkComparator(schema));
            tree.setTag(RowCodec.encodeSchema(schema)); // #31 D1：树带 schema tag，快照恢复识别
            tables.put(name, new DiskTableState(schema, tree));
            wal.append(WalEntry.createTable(0, name, RowCodec.encodeSchema(schema)));
            wal.force();
            if (binlog != null) {
                binlog.log(BinlogEntry.Type.CREATE_TABLE, name, null,
                        BinlogEntry.encodeCreateTablePayload(RowCodec.encodeSchema(schema), engineName()), null);
                binlog.force();
            }
            updateCatalog();
        } catch (IOException e) {
            throw new UncheckedIOException("createTable failed: " + schema.tableName(), e);
        }
    }

    @Override
    public synchronized void dropTable(String table) {
        ensureOpen();
        String name = normalize(table);
        DiskTableState ts = tables.remove(name);
        if (ts == null) {
            throw new IllegalStateException("no such table: " + table);
        }
        try {
            // #53：WAL-first——DROP_TABLE 先落盘再删树/索引文件。若先删文件后 force，崩溃窗口
            // （文件已删、DROP 未持久）重开会把 CREATE_TABLE+INSERT 全量重放 → 被删的表"复活"。
            wal.append(WalEntry.dropTable(0, name));
            wal.force();
            if (binlog != null) {
                binlog.log(BinlogEntry.Type.DROP_TABLE, name, null, null, null);
                binlog.force();
            }
            closeAndDeleteTable(name, ts);
            updateCatalog();
        } catch (IOException e) {
            throw new UncheckedIOException("dropTable failed: " + table, e);
        }
    }

    @Override
    public Schema schema(String table) {
        DiskTableState ts = tables.get(normalize(table));
        return ts == null ? null : ts.schema();
    }

    @Override
    public List<String> tableNames() {
        List<String> names = new ArrayList<>(tables.keySet());
        java.util.Collections.sort(names);
        return names;
    }

    // ==================== P22 完整 DDL（TRUNCATE / RENAME / ALTER） ====================

    /** TRUNCATE TABLE：清空聚簇树与全部二级索引树（保留表结构）。WAL-first。 */
    @Override
    public synchronized void truncate(String table) {
        ensureOpen();
        DiskTableState ts = requireTable(table);
        try {
            wal.append(WalEntry.truncate(0, ts.schema().tableName()));
            wal.force();
            if (binlog != null) {
                binlog.log(BinlogEntry.Type.TRUNCATE, ts.schema().tableName(), null, null, null);
                binlog.force();
            }
            rebuildEmptyState(ts);
            updateCatalog(); // schema/索引定义未变，重写目录保持一致
        } catch (IOException e) {
            throw new UncheckedIOException("truncate failed: " + table, e);
        }
    }

    /** RENAME TABLE a TO b：重命名聚簇树与索引树文件，schema 表名更新。WAL-first。 */
    @Override
    public synchronized void renameTable(String oldName, String newName) {
        ensureOpen();
        String old = normalize(oldName);
        String neu = normalize(newName);
        DiskTableState ts = requireTable(old);
        if (tables.containsKey(neu)) {
            throw new IllegalArgumentException("table already exists: " + newName);
        }
        try {
            wal.append(WalEntry.renameTable(0, ts.schema().tableName(), newName.getBytes(StandardCharsets.UTF_8)));
            wal.force();
            if (binlog != null) {
                binlog.log(BinlogEntry.Type.RENAME_TABLE, ts.schema().tableName(),
                        null, newName.getBytes(StandardCharsets.UTF_8), null);
                binlog.force();
            }
            Schema newSchema = withTableName(ts.schema(), neu);
            ts.tree().close();
            Files.move(treeFile(old), treeFile(neu));
            VarBTree tree = VarBTree.open(treeFile(neu), pkComparator(newSchema));
            tree.setTag(RowCodec.encodeSchema(newSchema)); // #31 D1：tag 随新表名更新
            List<SecondaryIndex> newIndexes = new ArrayList<>();
            for (SecondaryIndex ix : ts.indexes()) {
                Schema.Column c = newSchema.column(ix.columnIndex());
                ix.tree().close();
                Files.move(indexFile(old, ix.name()), indexFile(neu, ix.name()));
                VarBTree ixt = VarBTree.open(indexFile(neu, ix.name()),
                        CollationKeys.secondaryKeyComparator(c.charset(), c.collation()));
                ixt.setTag(RowCodec.encodeSchema(newSchema));
                newIndexes.add(new SecondaryIndex(ix.name(), ix.columnIndex(), ixt, c.charset(), c.collation()));
            }
            DiskTableState newTs = new DiskTableState(newSchema, tree);
            newTs.indexes().addAll(newIndexes);
            tables.remove(old);
            tables.put(neu, newTs);
            updateCatalog();
        } catch (IOException e) {
            throw new UncheckedIOException("renameTable failed: " + oldName + " -> " + newName, e);
        }
    }

    /**
     * ALTER TABLE：应用列操作序列（ADD/DROP/MODIFY/RENAME COLUMN）。
     * 流程：临时树全量迁移（校验失败则放弃，无 WAL 记录）→ WAL 记录 + force →
     * 换树（崩溃后由 WAL 权威恢复重建，磁盘中间态无影响）→ 重建二级索引 → 重写目录。
     */
    @Override
    public boolean supportsAlterTable() {
        return true;
    }

    @Override
    public synchronized void alterTable(String table, List<AlterOp> ops) {
        ensureOpen();
        DiskTableState ts = requireTable(table);
        Schema oldSchema = ts.schema();
        Schema newSchema = SchemaMigration.applyOps(oldSchema, ops); // 校验操作合法性
        try {
            // 1. 迁移到临时树（含 NOT NULL 校验；任一行失败 → 删除临时树并抛错，磁盘/WAL 未动）
            Path tmp = alterTreeFile(oldSchema.tableName());
            Files.deleteIfExists(tmp);
            VarBTree newTree = VarBTree.create(tmp, pkComparator(newSchema));
            try {
                migrateRows(ts.tree(), oldSchema, newSchema, ops, newTree);
            } catch (RuntimeException e) {
                newTree.close();
                Files.deleteIfExists(tmp);
                throw e;
            }
            newTree.close();

            // 2. WAL 记录（key=ops、value=新 schema、undo=旧 schema）+ force
            wal.append(WalEntry.alterTable(0, ts.schema().tableName(),
                    RowCodec.encodeAlterOps(ops), RowCodec.encodeSchema(newSchema), RowCodec.encodeSchema(oldSchema)));
            wal.force();
            if (binlog != null) {
                binlog.log(BinlogEntry.Type.ALTER_TABLE, ts.schema().tableName(),
                        RowCodec.encodeAlterOps(ops), RowCodec.encodeSchema(newSchema), RowCodec.encodeSchema(oldSchema));
                binlog.force();
            }

            // 3. 换树
            swapTree(ts, newTree, newSchema);

            // 4. 重建二级索引（按新 schema 重定位列名；列已删的索引丢弃）。
            //    必须以换树后的当前状态操作：swapTree 把新状态放入 tables map，其索引列表是独立副本，
            //    对旧 ts 的 rebuild 只改动旧列表，updateCatalog 读到的是 map 里新状态的陈旧索引。
            rebuildIndexesFor(tables.get(normalize(table)), oldSchema, ops);
            updateCatalog();
        } catch (IOException e) {
            throw new UncheckedIOException("alterTable failed: " + table, e);
        }
    }

    // ==================== 二级索引（引擎特定） ====================

    /** 建二级索引（单列）：从既有行回填，持久化定义到 catalog。 */
    public synchronized void createIndex(String table, String indexName, String column) throws IOException {
        ensureOpen();
        String name = normalize(table);
        DiskTableState ts = requireTable(name);
        String idxName = normalize(indexName);
        if (ts.index(idxName) != null) {
            throw new IllegalStateException("index already exists: " + indexName + " on " + table);
        }
        int colIdx = ts.schema().indexOf(column);
        if (colIdx < 0) {
            throw new IllegalArgumentException("no such column: " + column + " in " + table);
        }
        ts.indexes().add(buildIndex(ts, idxName, colIdx));
        ts.invalidNdv(); // B5-1 #20：索引集合变化，NDV 缓存作废
        wal.append(WalEntry.createIndex(0, name,
                RowCodec.encodeIndexDef(idxName, ts.schema().column(colIdx).name())));
        wal.force();
        if (binlog != null) {
            binlog.log(BinlogEntry.Type.CREATE_INDEX, name, null,
                    RowCodec.encodeIndexDef(idxName, ts.schema().column(colIdx).name()), null);
            binlog.force();
        }
        updateCatalog();
    }

    /** 删二级索引：关闭并删除索引树文件，定义从 catalog 移除。 */
    public synchronized void dropIndex(String table, String indexName) throws IOException {
        ensureOpen();
        String name = normalize(table);
        DiskTableState ts = requireTable(name);
        String idxName = normalize(indexName);
        SecondaryIndex ix = ts.index(idxName);
        if (ix == null) {
            throw new IllegalStateException("no such index: " + indexName + " on " + table);
        }
        ts.indexes().remove(ix);
        ts.invalidNdv(); // B5-1 #20：索引集合变化，NDV 缓存作废
        ix.tree().close();
        Files.deleteIfExists(indexFile(name, idxName));
        wal.append(WalEntry.dropIndex(0, name, idxName.getBytes(StandardCharsets.UTF_8)));
        wal.force();
        if (binlog != null) {
            binlog.log(BinlogEntry.Type.DROP_INDEX, name, null, idxName.getBytes(StandardCharsets.UTF_8), null);
            binlog.force();
        }
        updateCatalog();
    }

    /**
     * 二级索引等值点查：返回索引列值 == value 的全部行（同值多行；NULL 不入索引）。
     * 流程：索引树定位 → 主键列表 → 回表聚簇索引取整行。
     * <p>
     * B5-1 #30：实现 {@link EngineCapability#lookupByIndex}（接口不抛受检异常，I/O 包 UncheckedIOException）。
     */
    @Override
    public synchronized List<Row> lookupByIndex(String table, String indexName, byte[] value) {
        DiskTableState ts = requireTable(normalize(table));
        SecondaryIndex ix = ts.index(normalize(indexName));
        if (ix == null) {
            throw new IllegalArgumentException("no such index: " + indexName + " on " + table);
        }
        try {
            List<PK> pks = ix.lookup(value);
            List<Row> out = new ArrayList<>(pks.size());
            for (PK pk : pks) {
                Row r = get(table, pk);
                if (r != null) {
                    out.add(r);
                }
            }
            return out;
        } catch (IOException e) {
            throw new UncheckedIOException("lookupByIndex failed: " + table, e);
        }
    }

    // ==================== EngineCapability（优化器索引能力，B5-1 #30） ====================

    @Override
    public boolean hasIndex(String table, String column) {
        if (column == null) {
            return false;
        }
        DiskTableState ts = tables.get(normalize(table));
        if (ts == null) {
            return false;
        }
        int colIdx = ts.schema().indexOf(column);
        if (colIdx < 0) {
            return false;
        }
        if (ts.schema().hasPrimaryKey() && ts.schema().primaryKeyIndex() == colIdx) {
            return true;
        }
        return indexFor(ts, colIdx) != null;
    }

    @Override
    public String indexNameFor(String table, String column) {
        if (column == null) {
            return null;
        }
        DiskTableState ts = tables.get(normalize(table));
        if (ts == null) {
            return null;
        }
        int colIdx = ts.schema().indexOf(column);
        if (colIdx < 0) {
            return null;
        }
        SecondaryIndex ix = indexFor(ts, colIdx);
        return ix == null ? null : ix.name();
    }

    /** 表状态上指定列的二级索引；无索引列返回 null。 */
    private static SecondaryIndex indexFor(DiskTableState ts, int colIdx) {
        for (SecondaryIndex ix : ts.indexes()) {
            if (ix.columnIndex() == colIdx) {
                return ix;
            }
        }
        return null;
    }

    @Override
    public long estimatedRowCount(String table) {
        return rowCount(table);
    }

    @Override
    public long estimatedScanCost(String table) {
        return Math.max(1L, rowCount(table));
    }

    /**
     * B5-1 #20：列去重值数（NDV）估计——主键列 = 行数（唯一）；二级索引列 = 全扫索引键去重计数
     * （一次统计，缓存于 {@link DiskTableState}，DML 后陈旧可接受）；其余列返回 -1（不扫聚簇树）。
     * synchronized：与 DML/DDL 同步，防并发全扫索引树与 ndvCache HashMap 竞争（引擎读方法均同步）。
     */
    @Override
    public synchronized long estimatedDistinctValues(String table, String column) {
        if (column == null) {
            return -1L;
        }
        DiskTableState ts = tables.get(normalize(table));
        if (ts == null) {
            return -1L;
        }
        int colIdx = ts.schema().indexOf(column);
        if (colIdx < 0) {
            return -1L;
        }
        if (ts.schema().hasPrimaryKey() && ts.schema().primaryKeyIndex() == colIdx) {
            return Math.max(1L, rowCount(table));
        }
        SecondaryIndex ix = indexFor(ts, colIdx);
        if (ix == null) {
            return -1L;
        }
        try {
            Long cached = ts.ndv(ix.name());
            if (cached != null) {
                return cached;
            }
            long ndv = ix.distinctValueCount();
            // 空索引 NDV=0 不缓存：表后续被填充后首查重新统计（缓存 0 会永久冻结估计）
            if (ndv > 0) {
                ts.cacheNdv(ix.name(), ndv);
            }
            return ndv;
        } catch (IOException e) {
            return -1L; // 统计失败回退未知
        }
    }

    // ==================== DML ====================

    /**
     * P30 快吞：自动提交 DML 批 fsync。累积计数，达 {@code ingest.fsync.count} 阈值才 force
     * WAL + binlog（WAL 先于 binlog），清零计数。批内崩溃时 WAL/binlog 一致丢失
     * （未落盘的记录不会出现在任一文件），无 gap/phantom。
     */
    private void maybeForcePending() throws IOException {
        if (++pendingForces >= ingestFsyncCount) {
            pendingForces = 0;
            wal.force();
            if (binlog != null) {
                binlog.force();
            }
        }
    }

    /** P30 快吞：强制 WAL+binlog 落盘并清零批计数（flush/checkpoint/close 等提交点）。 */
    private void forceNow() throws IOException {
        pendingForces = 0;
        wal.force();
        if (binlog != null) {
            binlog.force();
        }
    }

    @Override
    public synchronized void insert(String table, Row row) throws IOException {
        ensureOpen();
        DiskTableState ts = requireTable(table);
        validateRow(ts, row);
        PK pk = row.pk();
        byte[] rowBytes = RowCodec.encodeRow(row);
        if (inTransaction()) {
            txInsert(ts, pk, row, rowBytes);
            return;
        }
        if (ts.tree().containsKey(pk.bytes())) {
            throw new IllegalArgumentException("duplicate primary key: " + pk);
        }
        wal.append(WalEntry.insert(0, ts.schema().tableName(), pk.bytes(), rowBytes));
        if (binlog != null) {
            binlog.log(BinlogEntry.Type.INSERT, ts.schema().tableName(), pk.bytes(), rowBytes, null);
        }
        maybeForcePending(); // P30 快吞：达 ingest.fsync.count 阈值才 force WAL+binlog
        applyRowToTreeAndIndexes(ts, null, pk, row);
    }

    @Override
    public synchronized void update(String table, PK pk, Row row) throws IOException {
        ensureOpen();
        DiskTableState ts = requireTable(table);
        validateRow(ts, row);
        byte[] rowBytes = RowCodec.encodeRow(row);
        if (inTransaction()) {
            txUpdate(ts, pk, row, rowBytes);
            return;
        }
        byte[] oldBytes = ts.tree().get(pk.bytes());
        if (oldBytes == null) {
            throw new IllegalArgumentException("no such primary key: " + pk);
        }
        wal.append(WalEntry.update(0, ts.schema().tableName(), pk.bytes(), rowBytes));
        if (binlog != null) {
            binlog.log(BinlogEntry.Type.UPDATE, ts.schema().tableName(), pk.bytes(), rowBytes, oldBytes);
        }
        maybeForcePending(); // P30 快吞：达 ingest.fsync.count 阈值才 force WAL+binlog
        applyRowToTreeAndIndexes(ts, RowCodec.decodeRow(oldBytes), pk, row);
    }

    @Override
    public synchronized void delete(String table, PK pk) throws IOException {
        ensureOpen();
        DiskTableState ts = requireTable(table);
        if (inTransaction()) {
            txDelete(ts, pk);
            return;
        }
        byte[] oldBytes = ts.tree().get(pk.bytes());
        if (oldBytes == null) {
            throw new IllegalArgumentException("no such primary key: " + pk);
        }
        wal.append(WalEntry.delete(0, ts.schema().tableName(), pk.bytes()));
        if (binlog != null) {
            binlog.log(BinlogEntry.Type.DELETE, ts.schema().tableName(), pk.bytes(), null, oldBytes);
        }
        maybeForcePending(); // P30 快吞：达 ingest.fsync.count 阈值才 force WAL+binlog
        applyRowToTreeAndIndexes(ts, RowCodec.decodeRow(oldBytes), pk, null);
    }

    @Override
    public synchronized Row get(String table, PK pk) {
        DiskTableState ts = tables.get(normalize(table));
        if (ts == null) {
            return null;
        }
        if (inTransaction()) {
            TxOp op = overlayOp(ts.schema().tableName(), pk);
            if (op != null) {
                return op.newRow; // 事务视图：已删除 → null
            }
        }
        try {
            byte[] row = ts.tree().get(pk.bytes());
            return row == null ? null : RowCodec.decodeRow(row);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public synchronized Cursor scan(String table, Filter filter) {
        return scan(table, null, filter);
    }

    @Override
    public synchronized Cursor scan(String table, List<String> columns, Filter filter) {
        DiskTableState ts = tables.get(normalize(table));
        if (ts == null) {
            return Cursor.empty();
        }
        int[] projection = mapColumns(ts.schema(), columns);
        if (inTransaction()) {
            return scanWithOverlay(ts, projection, filter);
        }
        try {
            return new TreeCursor(ts.tree(), filter, projection);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // ==================== 事务 ====================

    @Override
    public synchronized long begin() throws IOException {
        ensureOpen();
        RowDiskTx tx = activeTx();
        if (tx.inTransaction()) {
            throw new IllegalStateException("transaction already active");
        }
        tx.activeTxId = wal.beginTx();
        tx.overlay = new HashMap<>();
        return tx.activeTxId;
    }

    @Override
    public synchronized void commit() throws IOException {
        ensureOpen();
        RowDiskTx tx = activeTx();
        if (!tx.inTransaction()) {
            throw new IllegalStateException("no active transaction");
        }
        wal.commit(tx.activeTxId); // 追加 COMMIT + force：提交先落盘
        pendingForces = 0;         // commit 已 force 全部待批记录，清零计数
        applyOverlayToTrees(tx);   // WAL 已持久化后才写数据（deferred-write，no-steal）
        if (binlog != null) {
            logOverlayAsBinlog(tx);
        }
        tx.overlay = null;
        tx.activeTxId = -1;
    }

    @Override
    public synchronized void rollback() throws IOException {
        ensureOpen();
        RowDiskTx tx = activeTx();
        if (!tx.inTransaction()) {
            throw new IllegalStateException("no active transaction");
        }
        wal.abort(tx.activeTxId); // 追加 ABORT + force；树从未写入该事务变更，无需补偿
        pendingForces = 0;        // abort 已 force 全部待批记录，清零计数
        tx.overlay = null;
        tx.activeTxId = -1;
    }

    @Override
    public boolean inTransaction() {
        return activeTx().inTransaction();
    }

    /** #25 B3：语句开始——重置语句撤销日志（新语句的写撤销起点）。非事务语句 no-op。 */
    @Override
    public synchronized void beginStatement() {
        RowDiskTx tx = activeTx();
        if (tx.inTransaction()) {
            tx.statementUndo = new ArrayList<>();
        }
    }

    /** #25 B3：语句级回滚——恢复本语句改写的 overlay 条目，事务保持活动（对齐 MySQL 语句级原子性）。 */
    @Override
    public synchronized void rollbackStatement() {
        RowDiskTx tx = activeTx();
        if (!tx.inTransaction()) {
            return;
        }
        List<StmtUndo> undo = tx.statementUndo;
        tx.statementUndo = null;
        if (undo == null) {
            return;
        }
        for (int i = undo.size() - 1; i >= 0; i--) {
            StmtUndo u = undo.get(i);
            Map<PK, TxOp> sub = tx.overlay.get(u.table);
            if (sub == null) {
                continue;
            }
            if (u.before == null) {
                sub.remove(u.pk);   // 语句新写：移除恢复语句前状态
            } else {
                sub.put(u.pk, u.before); // 语句改写既有条目：恢复语句前快照
            }
        }
    }

    /** 记录语句级撤销条目（#25 B3）：无活动语句（引擎直用、未走 beginStatement）时 no-op。 */
    private void recordStatementUndo(RowDiskTx tx, String table, PK pk, TxOp before) {
        if (tx.statementUndo != null) {
            tx.statementUndo.add(new StmtUndo(table, pk, before));
        }
    }

    // ==================== P23 序列持久化（SequenceStore） ====================

    @Override
    public Map<String, SequenceData> loadSequences() {
        return sequenceFile == null ? java.util.Collections.emptyMap() : sequenceFile.loadSequences();
    }

    @Override
    public void persistSequence(SequenceData data) {
        if (sequenceFile != null) {
            sequenceFile.persistSequence(data);
        }
    }

    @Override
    public void removeSequence(String name) {
        if (sequenceFile != null) {
            sequenceFile.removeSequence(name);
        }
    }

    // ==================== 版本 / 统计 ====================

    @Override
    public long currentVersion() {
        return wal == null ? 0 : wal.currentLsn();
    }

    @Override
    public synchronized long rowCount(String table) {
        DiskTableState ts = tables.get(normalize(table));
        return ts == null ? 0 : ts.tree().size();
    }

    @Override
    public synchronized long dataSize(String table) {
        DiskTableState ts = tables.get(normalize(table));
        if (ts == null) {
            return 0;
        }
        long total = 0;
        try {
            VarBTreeCursor cur = ts.tree().scanAll();
            while (cur.hasNext()) {
                total += cur.next().value().length;
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return total;
    }

    // ==================== WAL 重放 ====================

    /** {@link StorageEngine#applyWal} 钩子：与恢复重放共用同一目标。 */
    @Override
    public void applyWal(WalEntry entry) {
        redoWal(entry);
    }

    /**
     * 恢复重放目标（幂等）：DDL 幂等 no-op / 建表；数据记录直接作用于聚簇树
     * （索引在重放后统一重建）。
     */
    private void redoWal(WalEntry e) {
        try {
            switch (e.type()) {
                case CREATE_TABLE:
                    if (!tables.containsKey(normalize(e.table()))) {
                        Schema schema = RowCodec.decodeSchema(e.value());
                        createTableState(schema, new ArrayList<IndexDef>());
                    }
                    break;
                case DROP_TABLE:
                    dropTableState(e.table());
                    recoveryIndexDefs.remove(normalize(e.table()));
                    break;
                case TRUNCATE: {
                    DiskTableState ts = tables.get(normalize(e.table()));
                    if (ts != null) {
                        rebuildEmptyState(ts);
                    }
                    break;
                }
                case ALTER_TABLE: {
                    DiskTableState ts = tables.get(normalize(e.table()));
                    if (ts != null) {
                        Schema oldSchema = RowCodec.decodeSchema(e.undoValue());
                        Schema newSchema = RowCodec.decodeSchema(e.value());
                        List<AlterOp> ops = RowCodec.decodeAlterOps(e.key());
                        // #31 D1 幂等：信任路径崩溃于「换树后、updateCatalog 前」，树已迁移（tag=newSchema），
                        // 只按新 schema 换状态、不再迁移——否则二次迁移把 newSchema 行当 oldSchema 解 → 损坏。
                        if (treeTagMatches(ts.tree(), newSchema)) {
                            DiskTableState newTs = new DiskTableState(newSchema, ts.tree());
                            newTs.indexes().addAll(ts.indexes());
                            tables.put(normalize(e.table()), newTs);
                        } else {
                            VarBTree newTree = migrateRowsToTree(ts.tree(), oldSchema, newSchema, ops);
                            swapTree(ts, newTree, newSchema);
                        }
                        applyIndexRenames(normalize(e.table()), ops); // 索引定义随列重命名/删除联动
                    }
                    break;
                }
                case RENAME_TABLE: {
                    String oldName = normalize(e.table());
                    DiskTableState ts = tables.get(oldName);
                    if (ts != null) {
                        String neu = normalize(new String(e.value(), StandardCharsets.UTF_8));
                        Schema newSchema = withTableName(ts.schema(), neu);
                        // 交换表状态键：聚簇树/索引树文件已按新名（live 重命名已移文件；此处重建状态即可）
                        swapTableKey(oldName, neu, newSchema);
                        // 索引定义键随表名迁移，否则 applyIndexDefs 按新表名查不到索引定义 → 索引丢失
                        Map<String, IndexDef> movedDefs = recoveryIndexDefs.remove(oldName);
                        if (movedDefs != null) {
                            recoveryIndexDefs.put(neu, movedDefs);
                        }
                    }
                    break;
                }
                case INSERT:
                case UPDATE: {
                    DiskTableState ts = tables.get(normalize(e.table()));
                    if (ts != null) {
                        ts.tree().put(e.key(), e.value());
                    }
                    break;
                }
                case DELETE: {
                    DiskTableState ts = tables.get(normalize(e.table()));
                    if (ts != null) {
                        ts.tree().remove(e.key());
                    }
                    break;
                }
                case CREATE_INDEX: {
                    String[] def = RowCodec.decodeIndexDef(e.value());
                    recoveryIndexDefs.computeIfAbsent(normalize(e.table()), k -> new LinkedHashMap<>())
                            .put(normalize(def[0]), new IndexDef(def[0], def[1]));
                    break;
                }
                case DROP_INDEX: {
                    Map<String, IndexDef> sub = recoveryIndexDefs.get(normalize(e.table()));
                    if (sub != null) {
                        sub.remove(normalize(new String(e.value(), StandardCharsets.UTF_8)));
                    }
                    break;
                }
                default: // BEGIN/COMMIT/ABORT：边界，忽略
                    break;
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("WAL redo failed at lsn=" + e.lsn(), ex);
        }
    }

    // ==================== 内部工具 ====================

    /** 事务内 INSERT：检查树/overlay 无该键，记录变更 + 追加 tx 记录（不 force）。 */
    private void txInsert(DiskTableState ts, PK pk, Row row, byte[] rowBytes) throws IOException {
        String tn = ts.schema().tableName();
        if (overlayOp(tn, pk) != null || ts.tree().containsKey(pk.bytes())) {
            throw new IllegalArgumentException("duplicate primary key: " + pk);
        }
        recordStatementUndo(activeTx(), tn, pk, null); // 语句前无条目：撤销=移除
        overlayMap(tn).put(pk, new TxOp(null, row));
        wal.append(WalEntry.txInsert(activeTx().activeTxId, 0, tn, pk.bytes(), rowBytes));
    }

    /** 事务内 UPDATE：oldRow 为事务首次 touch 该键时树中的旧值（索引维护用）。 */
    private void txUpdate(DiskTableState ts, PK pk, Row row, byte[] rowBytes) throws IOException {
        String tn = ts.schema().tableName();
        TxOp op = overlayOp(tn, pk);
        TxOp before;
        byte[] oldBytes;
        if (op != null) {
            if (op.newRow == null) {
                throw new IllegalArgumentException("no such primary key: " + pk); // 本事务已删除
            }
            before = new TxOp(op.oldRow, op.newRow); // 语句前快照（newRow 随后被原地改）
            oldBytes = RowCodec.encodeRow(op.oldRow == null ? op.newRow : op.oldRow);
            op.newRow = row;
        } else {
            oldBytes = ts.tree().get(pk.bytes());
            if (oldBytes == null) {
                throw new IllegalArgumentException("no such primary key: " + pk);
            }
            before = null; // 语句前不在 overlay：撤销=移除
            overlayMap(tn).put(pk, new TxOp(RowCodec.decodeRow(oldBytes), row));
        }
        recordStatementUndo(activeTx(), tn, pk, before);
        wal.append(WalEntry.txUpdate(activeTx().activeTxId, 0, tn, pk.bytes(), rowBytes, oldBytes));
    }

    /** 事务内 DELETE：记录 tombstone（newRow=null），不写树。 */
    private void txDelete(DiskTableState ts, PK pk) throws IOException {
        String tn = ts.schema().tableName();
        TxOp op = overlayOp(tn, pk);
        TxOp before;
        byte[] oldBytes;
        if (op != null) {
            if (op.newRow == null) {
                throw new IllegalArgumentException("no such primary key: " + pk);
            }
            before = new TxOp(op.oldRow, op.newRow); // 语句前快照（newRow 随后被原地改 null）
            oldBytes = RowCodec.encodeRow(op.oldRow == null ? op.newRow : op.oldRow);
            op.newRow = null;
        } else {
            oldBytes = ts.tree().get(pk.bytes());
            if (oldBytes == null) {
                throw new IllegalArgumentException("no such primary key: " + pk);
            }
            before = null; // 语句前不在 overlay：撤销=移除
            overlayMap(tn).put(pk, new TxOp(RowCodec.decodeRow(oldBytes), null));
        }
        recordStatementUndo(activeTx(), tn, pk, before);
        wal.append(WalEntry.txDelete(activeTx().activeTxId, 0, tn, pk.bytes(), oldBytes));
    }

    /** 提交后把 overlay 应用到聚簇树 + 二级索引。 */
    private void applyOverlayToTrees(RowDiskTx tx) throws IOException {
        for (Map.Entry<String, Map<PK, TxOp>> te : tx.overlay.entrySet()) {
            DiskTableState ts = tables.get(te.getKey());
            if (ts == null) {
                continue;
            }
            for (Map.Entry<PK, TxOp> pe : te.getValue().entrySet()) {
                TxOp op = pe.getValue();
                applyRowToTreeAndIndexes(ts, op.oldRow, pe.getKey(), op.newRow);
            }
        }
    }

    /** 提交后把整批 overlay 记成 binlog 批量变更（同一 commitTs = 事务原子性）。 */
    private void logOverlayAsBinlog(RowDiskTx tx) throws IOException {
        List<BinlogManager.Change> changes = new ArrayList<>();
        for (Map.Entry<String, Map<PK, TxOp>> te : tx.overlay.entrySet()) {
            String tn = te.getKey();
            for (Map.Entry<PK, TxOp> pe : te.getValue().entrySet()) {
                TxOp op = pe.getValue();
                byte[] key = pe.getKey().bytes();
                byte[] oldRow = op.oldRow == null ? null : RowCodec.encodeRow(op.oldRow);
                byte[] newRow = op.newRow == null ? null : RowCodec.encodeRow(op.newRow);
                if (oldRow == null && newRow != null) {
                    changes.add(new BinlogManager.Change(BinlogEntry.Type.INSERT, tn, key, newRow, null));
                } else if (oldRow != null && newRow != null) {
                    changes.add(new BinlogManager.Change(BinlogEntry.Type.UPDATE, tn, key, newRow, oldRow));
                } else if (oldRow != null) { // newRow == null → DELETE
                    changes.add(new BinlogManager.Change(BinlogEntry.Type.DELETE, tn, key, null, oldRow));
                }
            }
        }
        if (!changes.isEmpty()) {
            binlog.logBatch(changes);
            binlog.force();
        }
    }

    /**
     * 把一行变更（oldRow → newRow，任一可为 null）落到聚簇树 + 全部二级索引。
     * <p>#26 B7：中途 I/O 失败（如某二级索引写失败）时，内存态可能只改了一半（树已写、部分索引未写）。
     * 捕获后以「逆操作」回滚到操作前状态——把 oldRow/newRow 对调再执行一遍即收敛：
     * 树 put 覆盖、remove 对缺失键安全 no-op，故逆操作对已写条目幂等、对未写条目无害。
     */
    private void applyRowToTreeAndIndexes(DiskTableState ts, Row oldRow, PK pk, Row newRow) throws IOException {
        try {
            applyRowToTreeAndIndexesInner(ts, oldRow, pk, newRow);
        } catch (IOException e) {
            try {
                applyRowToTreeAndIndexesInner(ts, newRow, pk, oldRow);
            } catch (IOException rollbackEx) {
                e.addSuppressed(rollbackEx);
            }
            throw e;
        }
    }

    private void applyRowToTreeAndIndexesInner(DiskTableState ts, Row oldRow, PK pk, Row newRow) throws IOException {
        if (newRow != null) {
            ts.tree().put(pk.bytes(), RowCodec.encodeRow(newRow));
        } else {
            ts.tree().remove(pk.bytes());
        }
        for (SecondaryIndex ix : ts.indexes()) {
            if (indexWriteHook != null) {
                indexWriteHook.beforeWrite();
            }
            if (oldRow != null) {
                byte[] oc = oldRow.get(ix.columnIndex());
                if (oc != null) {
                    ix.tree().remove(SecondaryIndex.encode(oc, pk.bytes()));
                }
            }
            if (newRow != null) {
                byte[] nc = newRow.get(ix.columnIndex());
                if (nc != null) {
                    ix.tree().put(SecondaryIndex.encode(nc, pk.bytes()), pk.bytes());
                }
            }
        }
    }

    /** 事务内读 overlay：返回 null 表示该键不在本事务视图（走树）。 */
    private TxOp overlayOp(String tableName, PK pk) {
        Map<String, Map<PK, TxOp>> ov = activeTx().overlay;
        if (ov == null) {
            return null;
        }
        Map<PK, TxOp> sub = ov.get(tableName);
        return sub == null ? null : sub.get(pk);
    }

    private Map<PK, TxOp> overlayMap(String tableName) {
        RowDiskTx tx = activeTx();
        if (tx.overlay == null) {
            tx.overlay = new HashMap<>();
        }
        Map<PK, TxOp> sub = tx.overlay.get(tableName);
        if (sub == null) {
            sub = new HashMap<>();
            tx.overlay.put(tableName, sub);
        }
        return sub;
    }

    /** 事务内 scan：物化聚簇树 + 合并 overlay（read-your-writes）。 */
    private Cursor scanWithOverlay(DiskTableState ts, int[] projection, Filter filter) {
        List<Row> rows = new ArrayList<>();
        try {
            VarBTreeCursor cur = ts.tree().scanAll();
            while (cur.hasNext()) {
                rows.add(RowCodec.decodeRow(cur.next().value()));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Map<PK, TxOp> sub = activeTx().overlay == null ? null : activeTx().overlay.get(ts.schema().tableName());
        if (sub != null) {
            for (Map.Entry<PK, TxOp> e : sub.entrySet()) {
                PK pk = e.getKey();
                TxOp op = e.getValue();
                // 移除树中旧行（pk 唯一 → 最多命中一条）
                for (int i = rows.size() - 1; i >= 0; i--) {
                    if (rows.get(i).pk().equals(pk)) {
                        rows.remove(i);
                        break;
                    }
                }
                if (op.newRow != null) {
                    rows.add(op.newRow);
                }
            }
        }
        return new ListCursor(rows, filter, projection);
    }

    // ==================== 目录 / 索引重建 ====================

    /** 依据表定义（schema + 索引列表）建立运行态：打开/创建聚簇树与索引树文件（P14 按列 collation 注入比较器）。
     *  #31 D1：树写入 schema tag（全量重放重建的树同样带 tag，后续 checkpoint→信任路径可识别）。 */
    private void createTableState(Schema schema, List<IndexDef> indexes) throws IOException {
        String name = normalize(schema.tableName());
        VarBTree tree = openOrCreateTree(treeFile(name), pkComparator(schema));
        tree.setTag(RowCodec.encodeSchema(schema));
        DiskTableState ts = new DiskTableState(schema, tree);
        for (IndexDef ix : indexes) {
            int colIdx = schema.indexOf(ix.column());
            if (colIdx < 0) {
                continue; // 防御：catalog 中列已不存在
            }
            Schema.Column c = schema.column(colIdx);
            VarBTree ixt = openOrCreateTree(indexFile(name, ix.name()),
                    CollationKeys.secondaryKeyComparator(c.charset(), c.collation()));
            ts.indexes().add(new SecondaryIndex(ix.name(), colIdx, ixt, c.charset(), c.collation()));
        }
        tables.put(name, ts);
    }

    /** 删除表运行态（重放路径用）：关闭并删除文件，不写 WAL/catalog。 */
    private void dropTableState(String table) throws IOException {
        String name = normalize(table);
        DiskTableState ts = tables.remove(name);
        if (ts == null) {
            return;
        }
        closeAndDeleteTable(name, ts);
    }

    private void closeAndDeleteTable(String name, DiskTableState ts) throws IOException {
        IOException first = null;
        try {
            ts.tree().close();
        } catch (IOException e) {
            first = e;
        }
        for (SecondaryIndex ix : ts.indexes()) {
            try {
                ix.tree().close();
            } catch (IOException e) {
                if (first == null) {
                    first = e;
                }
            }
        }
        try {
            Files.deleteIfExists(treeFile(name));
            for (SecondaryIndex ix : ts.indexes()) {
                Files.deleteIfExists(indexFile(name, ix.name()));
            }
        } catch (IOException e) {
            if (first == null) {
                first = e;
            }
        }
        if (first != null) {
            throw first;
        }
    }

    /** 重建全部二级索引（恢复后调用，保证索引与聚簇树一致）。 */
    private void rebuildAllIndexes() throws IOException {
        for (DiskTableState ts : tables.values()) {
            List<SecondaryIndex> rebuilt = new ArrayList<>();
            for (SecondaryIndex ix : ts.indexes()) {
                if (ix.tree() != null) {
                    ix.tree().close(); // 占位索引（applyIndexDefs 登记、树为 null）无须关闭
                }
                rebuilt.add(buildIndex(ts, ix.name(), ix.columnIndex()));
            }
            ts.indexes().clear();
            ts.indexes().addAll(rebuilt);
            ts.invalidNdv(); // B5-1 #20：索引重建，NDV 缓存作废
        }
    }

    /**
     * 构建二级索引树：删除旧文件（若存在）→ 新建 → 从聚簇树回填全部行。
     * 供建索引与恢复重建共用。
     */
    private SecondaryIndex buildIndex(DiskTableState ts, String idxName, int colIdx) throws IOException {
        Path file = indexFile(ts.schema().tableName(), idxName);
        Files.deleteIfExists(file);
        Schema.Column c = ts.schema().column(colIdx);
        VarBTree ixt = VarBTree.create(file,
                CollationKeys.secondaryKeyComparator(c.charset(), c.collation()));
        SecondaryIndex ix = new SecondaryIndex(idxName, colIdx, ixt, c.charset(), c.collation());
        VarBTreeCursor cur = ts.tree().scanAll();
        while (cur.hasNext()) {
            VarBTree.Entry en = cur.next();
            byte[] col = RowCodec.decodeRow(en.value()).get(colIdx);
            if (col != null) {
                ixt.put(SecondaryIndex.encode(col, en.key()), en.key());
            }
        }
        return ix;
    }

    /** 重写 catalog（当前所有表 schema + 索引定义）。 */
    private void updateCatalog() throws IOException {
        Map<String, Catalog.TableDef> defs = new LinkedHashMap<>();
        for (Map.Entry<String, DiskTableState> e : tables.entrySet()) {
            DiskTableState ts = e.getValue();
            List<IndexDef> indexes = new ArrayList<>();
            for (SecondaryIndex ix : ts.indexes()) {
                String column = ts.schema().column(ix.columnIndex()).name();
                indexes.add(new IndexDef(ix.name(), column));
            }
            defs.put(e.getKey(), new Catalog.TableDef(ts.schema(), indexes));
        }
        Catalog.save(dbPath, defs);
    }

    // ==================== P22 迁移 / 重建辅助 ====================

    /** 扫描源树，逐行迁移（含 NOT NULL 校验）写入目标树；校验失败抛 IllegalArgumentException。 */
    private void migrateRows(VarBTree srcTree, Schema oldSchema, Schema newSchema,
                             List<AlterOp> ops, VarBTree dstTree) throws IOException {
        VarBTreeCursor cur = srcTree.scanAll();
        while (cur.hasNext()) {
            VarBTree.Entry en = cur.next();
            Row oldRow = RowCodec.decodeRow(en.value());
            byte[][] newVals = SchemaMigration.migrateRow(oldRow, ops, oldSchema);
            SchemaMigration.validateAgainst(newSchema, newVals);
            byte[] newPk = newVals[newSchema.primaryKeyIndex()];
            if (newPk == null) {
                throw new IllegalArgumentException("primary key cannot be null after migration");
            }
            if (dstTree.get(newPk) != null) {
                throw new IllegalArgumentException("duplicate primary key after migration: " + new PK(newPk));
            }
            dstTree.put(newPk, RowCodec.encodeRow(new Row(new PK(newPk), newVals)));
        }
    }

    /** 迁移到临时树并返回（重放路径用）：创建临时树 → 迁移 → 关闭，供 {@link #swapTree} 换入。
     *  #31 D1：迁移前写 schema tag（首次 put 触发元数据写即持久化），崩溃后信任路径按 tag 识别已迁移。 */
    private VarBTree migrateRowsToTree(VarBTree srcTree, Schema oldSchema, Schema newSchema,
                                       List<AlterOp> ops) throws IOException {
        Path tmp = alterTreeFile(oldSchema.tableName());
        Files.deleteIfExists(tmp);
        VarBTree newTree = VarBTree.create(tmp, pkComparator(newSchema));
        newTree.setTag(RowCodec.encodeSchema(newSchema));
        try {
            migrateRows(srcTree, oldSchema, newSchema, ops, newTree);
        } catch (RuntimeException e) {
            newTree.close();
            Files.deleteIfExists(tmp);
            throw e;
        }
        newTree.close();
        return newTree;
    }

    /** 换树：关闭旧树 → 删除旧文件 → **原子替换**为临时树 → 重开 → 以新 schema 重建表状态（索引列表保留）。
     *  #31 D1 原子 move：临时树已带 tag（见 {@link #migrateRowsToTree}），替换后即时成为快照的一部分，
     *  无「real 文件缺失/无 tag」窗口。 */
    private void swapTree(DiskTableState ts, VarBTree newTree, Schema newSchema) throws IOException {
        String name = normalize(ts.schema().tableName());
        Path tmp = alterTreeFile(ts.schema().tableName());
        ts.tree().close();
        // #61：atomicMove 已 REPLACE_EXISTING（含 ATOMIC_MOVE 不支持的回退），deleteIfExists 冗余
        atomicMove(tmp, treeFile(name));
        VarBTree real = VarBTree.open(treeFile(name), pkComparator(newSchema));
        real.setTag(RowCodec.encodeSchema(newSchema)); // 防御：文件 tag 未落盘时内存保底（下次 flush/close 持久化）
        DiskTableState newTs = new DiskTableState(newSchema, real);
        newTs.indexes().addAll(ts.indexes());
        tables.put(name, newTs);
    }

    /** 清空表数据：重建空聚簇树 + 全部空索引树（TRUNCATE 重放/执行共用）。
     *  #31 D1：重建树写入 schema tag，快照恢复时按 tag 识别 schema。 */
    private void rebuildEmptyState(DiskTableState ts) throws IOException {
        String name = normalize(ts.schema().tableName());
        ts.tree().close();
        VarBTree tree = makeEmptyTree(treeFile(name), pkComparator(ts.schema()));
        tree.setTag(RowCodec.encodeSchema(ts.schema()));
        List<SecondaryIndex> emptyIndexes = new ArrayList<>();
        for (SecondaryIndex ix : ts.indexes()) {
            Schema.Column c = ts.schema().column(ix.columnIndex());
            ix.tree().close();
            VarBTree ixt = makeEmptyTree(indexFile(name, ix.name()),
                    CollationKeys.secondaryKeyComparator(c.charset(), c.collation()));
            ixt.setTag(RowCodec.encodeSchema(ts.schema()));
            emptyIndexes.add(new SecondaryIndex(ix.name(), ix.columnIndex(), ixt, c.charset(), c.collation()));
        }
        DiskTableState newTs = new DiskTableState(ts.schema(), tree);
        newTs.indexes().addAll(emptyIndexes);
        tables.put(name, newTs);
    }

    /** RENAME TABLE 重放：关闭旧树 → 移动聚簇树与索引树文件 → 以新名新 schema 重开。
     *  #31 D1 健壮性：信任路径崩溃于「live 移文件后、updateCatalog 前」，新名文件已含数据而 catalog 仍旧名
     *  （openTrustedTable 误建了空旧名树）——此时优先采用已存在的新名文件、丢弃空旧名树。 */
    private void swapTableKey(String oldName, String newName, Schema newSchema) throws IOException {
        DiskTableState ts = tables.remove(oldName);
        if (ts == null) {
            return;
        }
        ts.tree().close();
        VarBTree tree;
        if (Files.exists(treeFile(newName))) {
            Files.deleteIfExists(treeFile(oldName)); // 空占位旧名树（信任路径误建）或已无文件
            tree = VarBTree.open(treeFile(newName), pkComparator(newSchema));
        } else {
            Files.move(treeFile(oldName), treeFile(newName));
            tree = VarBTree.open(treeFile(newName), pkComparator(newSchema));
        }
        tree.setTag(RowCodec.encodeSchema(newSchema));
        List<SecondaryIndex> newIndexes = new ArrayList<>();
        for (SecondaryIndex ix : ts.indexes()) {
            Schema.Column c = newSchema.column(ix.columnIndex());
            if (ix.tree() != null) {
                ix.tree().close();
            }
            // 重放期间索引列表为空（占位由 applyIndexDefs 后置），live 路径不走本方法；防御保留
            if (Files.exists(indexFile(newName, ix.name()))) {
                Files.deleteIfExists(indexFile(oldName, ix.name()));
                VarBTree ixt = VarBTree.open(indexFile(newName, ix.name()),
                        CollationKeys.secondaryKeyComparator(c.charset(), c.collation()));
                newIndexes.add(new SecondaryIndex(ix.name(), ix.columnIndex(), ixt, c.charset(), c.collation()));
            } else if (Files.exists(indexFile(oldName, ix.name()))) {
                Files.move(indexFile(oldName, ix.name()), indexFile(newName, ix.name()));
                VarBTree ixt = VarBTree.open(indexFile(newName, ix.name()),
                        CollationKeys.secondaryKeyComparator(c.charset(), c.collation()));
                newIndexes.add(new SecondaryIndex(ix.name(), ix.columnIndex(), ixt, c.charset(), c.collation()));
            } else {
                newIndexes.add(new SecondaryIndex(ix.name(), ix.columnIndex(), null, c.charset(), c.collation()));
            }
        }
        DiskTableState newTs = new DiskTableState(newSchema, tree);
        newTs.indexes().addAll(newIndexes);
        tables.put(newName, newTs);
    }

    /** 删除全部聚簇树/索引树文件（WAL 权威恢复起始）。 */
    private void deleteAllTableFiles() throws IOException {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dbPath, "*.tree")) {
            for (Path p : ds) {
                Files.deleteIfExists(p);
            }
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dbPath, "*.idx")) {
            for (Path p : ds) {
                Files.deleteIfExists(p);
            }
        }
        // ALTER 迁移的临时树（<table>.tree.alter）：以独立 glob 清理
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dbPath, "*.tree.alter")) {
            for (Path p : ds) {
                Files.deleteIfExists(p);
            }
        }
    }

    /** 按最终索引定义登记到各表状态（恢复末尾、rebuildAllIndexes 前调用）。 */
    private void applyIndexDefs() throws IOException {
        for (Map.Entry<String, Map<String, IndexDef>> te : recoveryIndexDefs.entrySet()) {
            DiskTableState ts = tables.get(te.getKey());
            if (ts == null) {
                continue;
            }
            for (IndexDef ix : te.getValue().values()) {
                int colIdx = ts.schema().indexOf(ix.column());
                if (colIdx < 0) {
                    continue; // 索引列已不存在（DROP COLUMN），丢弃
                }
                Schema.Column c = ts.schema().column(colIdx);
                // 占位索引（树为 null）；rebuildAllIndexes 会重建，故此处不开文件
                ts.indexes().add(new SecondaryIndex(ix.name(), colIdx, null, c.charset(), c.collation()));
            }
        }
    }

    /** ALTER 重放后联动索引定义：列重命名 → 索引列名跟随；删列 → 移除相关索引。 */
    private void applyIndexRenames(String table, List<AlterOp> ops) {
        Map<String, IndexDef> defs = recoveryIndexDefs.get(table);
        if (defs == null) {
            return;
        }
        Map<String, String> renames = columnRenameMap(ops);
        List<String> drops = new ArrayList<>();
        for (AlterOp op : ops) {
            if (op.type() == AlterOp.Type.DROP_COLUMN) {
                drops.add(op.column().toLowerCase(Locale.ROOT));
            }
        }
        Iterator<Map.Entry<String, IndexDef>> it = defs.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, IndexDef> en = it.next();
            String col = en.getValue().column().toLowerCase(Locale.ROOT);
            if (drops.contains(col)) {
                it.remove();
                continue;
            }
            String nn = renames.get(col);
            if (nn != null) {
                en.setValue(new IndexDef(en.getValue().name(), nn));
            }
        }
    }

    /** 重建表全部二级索引：按新 schema 重定位列名（含重命名映射），列已删则删除索引文件。 */
    private void rebuildIndexesFor(DiskTableState ts, Schema oldSchema, List<AlterOp> ops) throws IOException {
        Map<String, String> renames = columnRenameMap(ops);
        List<SecondaryIndex> rebuilt = new ArrayList<>();
        for (SecondaryIndex ix : ts.indexes()) {
            String colName = oldSchema.column(ix.columnIndex()).name();
            String mapped = renames.get(colName.toLowerCase(Locale.ROOT));
            int newIdx = ts.schema().indexOf(mapped == null ? colName : mapped);
            if (newIdx < 0) {
                ix.tree().close();
                Files.deleteIfExists(indexFile(ts.schema().tableName(), ix.name()));
                continue; // 索引列已删除：丢弃
            }
            ix.tree().close(); // Windows 文件锁：buildIndex 删除旧文件前必须关闭旧树
            rebuilt.add(buildIndex(ts, ix.name(), newIdx));
        }
        ts.indexes().clear();
        ts.indexes().addAll(rebuilt);
    }

    /** 列重命名映射（旧名小写 → 新名），供索引列重定位。 */
    private static Map<String, String> columnRenameMap(List<AlterOp> ops) {
        Map<String, String> map = new HashMap<>();
        for (AlterOp op : ops) {
            if (op.type() == AlterOp.Type.RENAME_COLUMN) {
                map.put(op.column().toLowerCase(Locale.ROOT), op.newName());
            }
        }
        return map;
    }

    private static Schema withTableName(Schema s, String name) {
        return new Schema(name, s.columns(), s.primaryKeyIndex());
    }

    /** 在空文件处创建并重开空树（TRUNCATE 用）。 */
    private VarBTree makeEmptyTree(Path file, Comparator<byte[]> cmp) throws IOException {
        Files.deleteIfExists(file);
        VarBTree t = VarBTree.create(file, cmp);
        t.close();
        return VarBTree.open(file, cmp);
    }

    /** ALTER 迁移临时树路径。 */
    private Path alterTreeFile(String table) {
        return dbPath.resolve(normalize(table) + ".tree.alter");
    }

    /** #31 D1 原子替换 move：尽力 ATOMIC_MOVE；文件系统不支持时回退普通 move（同目录重命名仍原子）。 */
    private static void atomicMove(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    // ==================== 文件 / 基础工具 ====================

    private Path treeFile(String table) {
        return dbPath.resolve(table + TREE_SUFFIX);
    }

    private Path indexFile(String table, String indexName) {
        return dbPath.resolve(table + "." + indexName + INDEX_SUFFIX);
    }

    private VarBTree openOrCreateTree(Path file, Comparator<byte[]> cmp) throws IOException {
        try {
            return VarBTree.open(file, cmp);
        } catch (IOException e) {
            return VarBTree.create(file, cmp);
        }
    }

    /**
     * #31 D1 信任路径打开表：打开既有聚簇树（缺文件建空树），按树 meta 里的 schema tag 识别
     * 实际数据 schema——tag 权威，catalog 可能滞后（崩溃于 DDL 后 updateCatalog 前）。
     * 返回的 DiskTableState 携带实际 schema，且树按该 schema 的比较器重开（collation PK）。
     * 二级索引不在此开：applyIndexDefs 登记占位、rebuildAllIndexes 重建。
     */
    private DiskTableState openTrustedTable(Schema schema) throws IOException {
        String name = normalize(schema.tableName());
        if (!Files.exists(treeFile(name))) {
            return new DiskTableState(schema, VarBTree.create(treeFile(name), pkComparator(schema)));
        }
        // 先以默认二进制比较器打开读 meta/tag（读 meta 不需正确比较器）
        VarBTree probe = VarBTree.open(treeFile(name));
        Schema effective = schema;
        byte[] tag = probe.tag();
        if (tag != null) {
            effective = RowCodec.decodeSchema(tag);
        }
        if (binaryPk(effective)) {
            // 二进制 PK 比较器 == 默认比较器：probe 可直接复用
            return new DiskTableState(effective, probe);
        }
        probe.close();
        return new DiskTableState(effective, VarBTree.open(treeFile(name), pkComparator(effective)));
    }

    /** PK 是否为二进制比较（VARCHAR 且非 binary collation 才是非二进制）。 */
    private static boolean binaryPk(Schema s) {
        if (!s.hasPrimaryKey()) {
            return true;
        }
        Schema.Column pk = s.column(s.primaryKeyIndex());
        return !(pk.type() == DataType.VARCHAR && !pk.collation().isBinary());
    }

    /** 树 meta 的 schema tag 是否等于给定 schema（redoWal ALTER 幂等判定用）。 */
    private static boolean treeTagMatches(VarBTree tree, Schema schema) {
        byte[] tag = tree.tag();
        return tag != null && java.util.Arrays.equals(tag, RowCodec.encodeSchema(schema));
    }

    /**
     * 聚簇索引键比较器（P14）：PK 列为 VARCHAR 且非二进制 collation → 按列 collation 比较
     * （{@link CollationKeys#wholeKeyComparator}，与 WHERE/ORDER BY 一致）；
     * 否则默认无符号字节序（与既有 .tree 文件兼容，可直接重开）。
     */
    private static Comparator<byte[]> pkComparator(Schema schema) {
        if (schema.hasPrimaryKey()) {
            Schema.Column pk = schema.column(schema.primaryKeyIndex());
            if (pk.type() == DataType.VARCHAR && !pk.collation().isBinary()) {
                return CollationKeys.wholeKeyComparator(pk.charset(), pk.collation());
            }
        }
        return KeyComparator.bytes();
    }

    private void ensureOpen() {
        if (wal == null) {
            throw new IllegalStateException("engine not open");
        }
    }

    private DiskTableState requireTable(String table) {
        DiskTableState ts = tables.get(normalize(table));
        if (ts == null) {
            throw new IllegalArgumentException("no such table: " + table);
        }
        return ts;
    }

    private static String normalize(String table) {
        return table == null ? null : table.toLowerCase(Locale.ROOT);
    }

    private static void validateRow(DiskTableState ts, Row row) {
        if (row.size() != ts.schema().columnCount()) {
            throw new IllegalArgumentException("row column count " + row.size()
                    + " != schema " + ts.schema().columnCount() + " for table " + ts.schema().tableName());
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
