package com.github.obhen233.engine.row;

import com.github.obhen233.backup.BinlogEntry;
import com.github.obhen233.backup.BinlogManager;
import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.common.Config;
import com.github.obhen233.common.FileUtil;
import com.github.obhen233.common.Log;
import com.github.obhen233.engine.AlterOp;
import com.github.obhen233.engine.Cursor;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.Filter;
import com.github.obhen233.engine.ListCursor;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.PersistenceMode;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.SchemaMigration;
import com.github.obhen233.engine.SequenceData;
import com.github.obhen233.engine.SequenceFile;
import com.github.obhen233.engine.SequenceStore;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.StorageEngineFactory;
import com.github.obhen233.engine.TableCatalog;
import com.github.obhen233.engine.hotcold.ColdRegion;
import com.github.obhen233.engine.hotcold.HotRegion;
import com.github.obhen233.engine.hotcold.TieredConfig;
import com.github.obhen233.engine.hotcold.TieredWriteback;
import com.github.obhen233.storage.btree.VarBTree;
import com.github.obhen233.storage.btree.VarBTreeCursor;
import com.github.obhen233.storage.wal.WalEntry;
import com.github.obhen233.type.Schema;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * row_mem 引擎：行式内存引擎（对齐 db.md §17.4-④），主表 {@code ConcurrentHashMap<PK, Row>}。
 * <p>
 * 持久化（P25 模式开关 {@code persistence.mode}，对齐 Redis RDB/AOF；P25.2 起表级懒加载）：
 * <ul>
 *   <li>{@code both}（默认）：AOF 追加（先写日志后改内存）+ 全量快照。checkpoint = 快照脏表
 *       （本会话改动过或 AOF 有待重放记录的表）+ 截断各自 AOF。</li>
 *   <li>{@code snapshot}：仅快照（RDB 式），不写 AOF。</li>
 *   <li>{@code aof}：仅 AOF；checkpoint 只 force 不写快照不截断。</li>
 *   <li>{@code none}：纯内存，不落盘不恢复。</li>
 * </ul>
 * <p>
 * 表级懒加载：启动只读 {@link TableCatalog}（表清单 + 最新 schema + LSN 高水位），不加载行数据。
 * 某表首次被访问时才从该表的 per-table 快照（{@code snapshots/&lt;table&gt;.snap}）+ 该表 AOF
 * （{@code &lt;table&gt;.aof}，按 LSN 水位剪枝）重放；{@link TableState#loaded} 守卫防止重复加载。
 * 快照/AOF 均按表分文件，天然支持「大表多表」下启动秒级、只碰用到的表。
 * <p>
 * 并发：写入串行化（synchronized 保住 AOF 追加顺序与内存变更顺序），读取走
 * ConcurrentHashMap 无锁；{@link #scan} 基于行列表快照。
 */
public final class RowMemoryEngine implements StorageEngine, SequenceStore {

    /** 引擎名（db.md 约定 "row_mem"）。 */
    public static final String ENGINE_NAME = "row_mem";
    /** 自动快照阈值配置键（默认 0 = 关闭）。 */
    public static final String KEY_SNAPSHOT_MUTATIONS = "snapshot.mutations";
    /** 定时快照间隔配置键（秒，默认 0 = 关闭）。 */
    public static final String KEY_SNAPSHOT_INTERVAL = "snapshot.interval.seconds";

    private static final Logger LOG = Log.get(RowMemoryEngine.class);

    private final ConcurrentHashMap<String, TableState> tables = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AofLog> aofs = new ConcurrentHashMap<>(); // 每表 AOF

    private final Set<String> dirtyTables = new HashSet<>(); // SNAPSHOT/BOTH：本会话待快照表
    private final AtomicLong lsn = new AtomicLong();

    private EngineContext ctx;
    private Path dbPath;
    private PersistenceMode persistence = PersistenceMode.BOTH; // P25 持久化模式
    private SequenceFile sequenceFile; // P23 序列持久化（sequences.bin），open 时创建
    /** P30 快吞/慢吐：binlog 管理器（持久化模式非 NONE 时自建于 dbPath/binlog/），DML/DDL 提交后变更流。 */
    private BinlogManager binlog;
    private long snapshotMutations;
    private long mutationsSinceSnapshot;
    private ScheduledFuture<?> snapshotTask;

    // P27 热冷分离（hot.enabled=true）：null = 关闭（行为与旧版逐字节一致）
    private TieredConfig tiered;
    private ScheduledFuture<?> writebackTask;                 // 后台降级写回
    private Map<String, byte[]> catalogTierMetas = Collections.emptyMap(); // restore 缓存
    private volatile boolean crashSimulated;                  // 测试钩子：simulateCrash 后 close 跳过 checkpoint

    RowMemoryEngine() {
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
                return new RowMemoryEngine();
            }
        };
    }

    /** 某表的 AOF 文件路径（per-table 分段）。 */
    public static Path aofFile(Path dbPath, String table) {
        return dbPath.resolve(normalize(table) + ".aof");
    }

    // ==================== 元数据 ====================

    @Override
    public String engineName() {
        return ENGINE_NAME;
    }

    /** 数据目录（P26 事件持久化）：本引擎 AOF/快照/目录所在 dbPath。 */
    @Override
    public Path dataDirectory() {
        return dbPath;
    }

    /** P30 快吞/慢吐：binlog 管理器（NONE 纯内存返回 null）。 */
    @Override
    public BinlogManager binlogManager() {
        return binlog;
    }

    @Override
    public String ddl() {
        return "CREATE TABLE t (...) ENGINE=row_mem /* in-memory row store: point lookup O(1), AOF+Snapshot persistence, per-table lazy load */";
    }

    // ==================== 生命周期 ====================

    @Override
    public synchronized void open(EngineContext ctx) throws IOException {
        if (this.ctx != null) {
            throw new IllegalStateException("engine already open");
        }
        this.ctx = ctx;
        this.dbPath = ctx.dbPath();
        Config config = ctx.config();
        this.persistence = PersistenceMode.fromName(config.getString(PersistenceMode.KEY, PersistenceMode.BOTH.name()));
        this.snapshotMutations = config.getLong(KEY_SNAPSHOT_MUTATIONS, 0L);
        long intervalSeconds = config.getLong(KEY_SNAPSHOT_INTERVAL, 0L);
        this.tiered = TieredConfig.from(config);
        if (tiered.enabled && persistence == PersistenceMode.NONE) {
            throw new IllegalArgumentException(
                    "hot/cold tiering requires a disk-backed persistence mode (persistence.mode=none is not allowed)");
        }
        FileUtil.ensureDir(dbPath);
        // P25：NONE 纯内存，不建 SequenceFile、不恢复磁盘数据
        this.sequenceFile = persistence == PersistenceMode.NONE ? null : new SequenceFile(dbPath);
        // P30 快吞/慢吐：非 NONE 持久化模式自建 binlog（提交后变更流，供 SyncEngine 增量推送）；
        // NONE 纯内存不产生任何磁盘工件，binlogManager() 返回 null。
        this.binlog = persistence == PersistenceMode.NONE ? null
                : new BinlogManager(dbPath, ctx.scheduler(), ctx.config());
        if (persistence != PersistenceMode.NONE) {
            restore();
        }
        if (snapshotAuto() && ctx.scheduler() != null && intervalSeconds > 0) {
            snapshotTask = ctx.scheduler().scheduleAtFixedRate(this::checkpointQuietly,
                    intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
            LOG.info("row_mem periodic snapshot every {}s", intervalSeconds);
        }
        if (tiered.enabled && ctx.scheduler() != null && tiered.intervalSeconds > 0) {
            writebackTask = ctx.scheduler().scheduleAtFixedRate(
                    new TieredWriteback(this::writebackQuietly), tiered.intervalSeconds,
                    tiered.intervalSeconds, TimeUnit.SECONDS);
            LOG.info("row_mem hot/cold tiering: {} (writeback every {}s)", tiered, tiered.intervalSeconds);
        }
    }

    /** 表级懒加载：只读表目录（表清单 + schema + maxLsn），不加载任何行数据。 */
    @Override
    public synchronized void restore() throws IOException {
        if (persistence == PersistenceMode.NONE) {
            return; // 纯内存：不落盘也不恢复
        }
        TableCatalog.Data catalog = TableCatalog.load(dbPath);
        catalogTierMetas = catalog.tierMetas;
        for (Map.Entry<String, Schema> e : catalog.schemas.entrySet()) {
            tables.put(e.getKey(), new TableState(e.getValue())); // loaded=false：行数据按需加载
        }
        lsn.set(catalog.maxLsn);
        if (tiered.enabled) {
            cleanupOrphanColdFiles(catalog.schemas.keySet());
        }
        LOG.info("row_mem restore catalog: {} tables (lazy), maxLsn={}", tables.size(), lsn.get());
    }

    @Override
    public synchronized void flush() throws IOException {
        forceAllAofs(); // NONE/SNAPSHOT 无 AOF，空操作
        if (tiered.enabled) {
            for (TableState ts : tables.values()) {
                if (ts.cold != null) {
                    ts.cold.flush();
                }
            }
        }
        forceBinlog(); // P30：AOF 落盘后 binlog 水位前移（SyncEngine 同步上限）
    }

    @Override
    public synchronized void checkpoint() throws IOException {
        if (tiered.enabled) {
            hotCheckpoint();
            return;
        }
        switch (persistence) {
            case NONE:
                return; // 纯内存：不写快照
            case SNAPSHOT:
                // RDB 式：只写本会话改动过的表，不截 AOF（本模式无 AOF）
                for (String name : new ArrayList<>(dirtyTables)) {
                    TableState ts = tables.get(name);
                    if (ts != null) {
                        Snapshot.save(dbPath, name, ts, lsn.get());
                        dirtyTables.remove(name);
                    }
                }
                saveCatalog(); // 同步 maxLsn 水位
                forceBinlog(); // P30：快照落盘后 binlog 水位前移
                LOG.info("row_mem snapshot checkpoint (snapshotLsn={}), tables={}", lsn.get(), tables.size());
                return;
            case AOF:
                // 纯 AOF：只强制落盘，不写快照不截断（AOF 是唯一数据源，截断会丢数据）
                forceAllAofs();
                forceBinlog(); // P30：AOF 落盘后 binlog 水位前移
                return;
            default: // BOTH
                forceAllAofs(); // 1. 落盘全部未强制日志
                forceBinlog(); // P30：AOF 落盘后 binlog 水位前移（SyncEngine 同步上限）
                // 2. maxLsn 水位前移（≥ 即将写的快照水位），崩溃窗口内目录已含高水位，新记录不误剪
                saveCatalog();
                // 3. 快照「本会话改动过 或 AOF 有待重放记录」的表，随后截断各自 AOF
                for (String name : new ArrayList<>(tables.keySet())) {
                    if (dirtyTables.contains(name) || tableAofHasRecords(name)) {
                        TableState ts = tables.get(name);
                        if (ts != null && !ts.loaded) {
                            loadTable(name); // 强制加载待重放表，使快照含全部数据
                            ts = tables.get(name);
                        }
                        if (ts != null) {
                            Snapshot.save(dbPath, name, ts, lsn.get());
                            truncateTableAof(name);
                            dirtyTables.remove(name);
                        }
                    }
                }
                LOG.info("row_mem checkpoint: per-table snapshots written (snapshotLsn={}), tables={}",
                        lsn.get(), tables.size());
        }
    }

    @Override
    public synchronized void close() throws IOException {
        if (snapshotTask != null) {
            snapshotTask.cancel(false);
            snapshotTask = null;
        }
        if (writebackTask != null) {
            writebackTask.cancel(false);
            writebackTask = null;
        }
        if (crashSimulated) {
            return; // 崩溃模拟：句柄已由 simulateCrash 释放，跳过 checkpoint/关句柄/catalog
        }
        IOException first = null;
        // P27 热冷：close = 隐式 hot-checkpoint（写回冷区 + 推进水位 + 截断 AOF），再关 AOF/冷区
        if (tiered.enabled && persistence != PersistenceMode.NONE) {
            try {
                hotCheckpoint();
            } catch (IOException e) {
                if (first == null) {
                    first = e;
                }
            }
        }
        for (AofLog aof : aofs.values()) {
            try {
                aof.force();
                aof.close();
            } catch (IOException e) {
                if (first == null) {
                    first = e;
                }
            }
        }
        aofs.clear();
        if (tiered.enabled) {
            for (TableState ts : tables.values()) {
                if (ts.cold != null) {
                    try {
                        ts.cold.flush();
                        ts.cold.close();
                    } catch (IOException e) {
                        if (first == null) {
                            first = e;
                        }
                    }
                }
            }
        }
        if (persistence != PersistenceMode.NONE) {
            try {
                saveCatalog(); // 收尾：把当前 LSN 水位固化为 maxLsn
            } catch (IOException e) {
                if (first == null) {
                    first = e;
                }
            }
        }
        // P30：关闭前 force + 关闭 binlog（先 AOF 落盘，再 binlog 水位前移）
        if (binlog != null) {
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

    // ==================== DDL ====================

    @Override
    public synchronized void createTable(Schema schema) {
        ensureOpen();
        // P26 分区：分区键列须为主键列（单列主键 ⇒ 分区键 == 主键，路由可由 PK 字节直算）
        if (schema.partition() != null) {
            String pkCol = schema.column(schema.primaryKeyIndex()).name();
            if (!schema.partition().column().equalsIgnoreCase(pkCol)) {
                throw new IllegalArgumentException("partition column must be the primary key column: "
                        + schema.partition().column() + " != " + pkCol);
            }
        }
        if (tiered.enabled) {
            hotCreateTable(schema);
            return;
        }
        if (!schema.hasPrimaryKey()) {
            throw new IllegalArgumentException("row_mem requires a primary key: " + schema.tableName());
        }
        String name = normalize(schema.tableName());
        TableState ts = new TableState(schema);
        ts.loaded = true; // 新建表：内存已含全部数据
        TableState prev = tables.putIfAbsent(name, ts);
        if (prev != null) {
            throw new IllegalStateException("table already exists: " + schema.tableName());
        }
        appendQuietly(WalEntry.createTable(nextLsn(), name, RowCodec.encodeSchema(schema)));
        logBinlog(BinlogEntry.Type.CREATE_TABLE, name, null,
                BinlogEntry.encodeCreateTablePayload(RowCodec.encodeSchema(schema), engineName()), null);
        dirtyTables.add(name);
        saveCatalogQuietly();
        maybeAutoCheckpoint();
    }

    @Override
    public synchronized void dropTable(String table) {
        if (tiered.enabled) {
            hotDropTable(table);
            return;
        }
        ensureOpen();
        String name = normalize(table);
        if (tables.remove(name) == null) {
            throw new IllegalStateException("no such table: " + table);
        }
        saveCatalogQuietly(); // 1. 目录原子移除该表（重启后表消失）
        dirtyTables.remove(name);
        closeAndDeleteAof(name); // 2. 清理 per-table AOF
        try {
            Files.deleteIfExists(Snapshot.snapshotFile(dbPath, name)); // 3. 清理 per-table 快照
        } catch (IOException e) {
            throw new RuntimeException("delete snapshot failed for " + table, e);
        }
        logBinlog(BinlogEntry.Type.DROP_TABLE, name, null, null, null);
        maybeAutoCheckpoint();
    }

    /** TRUNCATE TABLE：清空行，保留表结构。 */
    @Override
    public synchronized void truncate(String table) {
        if (tiered.enabled) {
            hotTruncate(table);
            return;
        }
        ensureOpen();
        TableState ts = requireTable(table);
        ts.clearRows();
        dirtyTables.add(normalize(table));
        appendQuietly(WalEntry.truncate(nextLsn(), ts.schema.tableName()));
        logBinlog(BinlogEntry.Type.TRUNCATE, ts.schema.tableName(), null, null, null);
        maybeAutoCheckpoint();
    }

    /**
     * RENAME TABLE a TO b：重建表状态（新表名 + 全量行拷贝），b 须不存在。为确保懒加载下
     * 改名后新表数据正确（旧 AOF 记录表名均为 a），改名时直接把完整数据写一张新表快照。
     */
    @Override
    public synchronized void renameTable(String oldName, String newName) {
        if (tiered.enabled) {
            hotRenameTable(oldName, newName);
            return;
        }
        ensureOpen();
        String old = normalize(oldName);
        String neu = normalize(newName);
        TableState ts = requireTable(old);
        if (tables.containsKey(neu)) {
            throw new IllegalArgumentException("table already exists: " + newName);
        }
        // P26：改名保留约束（UNIQUE/外键/分区），行按分区路由
        Schema neuSchema = new Schema(neu, ts.schema.columns(), ts.schema.primaryKeyIndex(),
                ts.schema.uniques(), ts.schema.foreignKeys(), ts.schema.partition());
        TableState newTs = new TableState(neuSchema);
        newTs.loaded = true;
        for (Row r : ts.allRows()) {
            newTs.putRow(r.pk(), r);
        }
        tables.put(neu, newTs);
        tables.remove(old);
        dirtyTables.remove(old);
        saveCatalogQuietly(); // 1. 目录原子改名
        try {
            Snapshot.save(dbPath, neu, newTs, lsn.get()); // 2. 写新表快照（含全部数据）
        } catch (IOException e) {
            throw new RuntimeException("rename snapshot failed for " + oldName, e);
        }
        closeAndDeleteAof(old); // 3. 清理旧表 AOF
        try {
            Files.deleteIfExists(Snapshot.snapshotFile(dbPath, old)); // 4. 清理旧表快照
        } catch (IOException e) {
            throw new RuntimeException("delete snapshot failed for " + oldName, e);
        }
        logBinlog(BinlogEntry.Type.RENAME_TABLE, ts.schema.tableName(),
                null, newName.getBytes(StandardCharsets.UTF_8), null);
        maybeAutoCheckpoint();
    }

    @Override
    public boolean supportsAlterTable() {
        return true;
    }

    /** ALTER TABLE：应用列操作序列，逐行迁移（含 NOT NULL/重复主键校验）；失败不写 AOF。 */
    @Override
    public synchronized void alterTable(String table, List<AlterOp> ops) {
        if (tiered.enabled) {
            hotAlterTable(table, ops);
            return;
        }
        ensureOpen();
        TableState ts = requireTable(table);
        Schema oldSchema = ts.schema;
        Schema newSchema = SchemaMigration.applyOps(oldSchema, ops); // 校验操作合法性
        ConcurrentHashMap<PK, Row> migrated = new ConcurrentHashMap<>();
        for (Row r : ts.allRows()) {
            byte[][] newVals = SchemaMigration.migrateRow(r, ops, oldSchema);
            SchemaMigration.validateAgainst(newSchema, newVals);
            byte[] newPk = newVals[newSchema.primaryKeyIndex()];
            if (newPk == null) {
                throw new IllegalArgumentException("primary key cannot be null after migration");
            }
            PK pk = new PK(newPk);
            if (migrated.putIfAbsent(pk, new Row(pk, newVals)) != null) {
                throw new IllegalArgumentException("duplicate primary key after migration: " + pk);
            }
        }
        TableState newTs = new TableState(newSchema);
        newTs.loaded = true;
        // P26 分区：按新主键路由入分区 map
        for (Row r : migrated.values()) {
            newTs.putRow(r.pk(), r);
        }
        tables.put(normalize(table), newTs);
        dirtyTables.add(normalize(table));
        appendQuietly(WalEntry.alterTable(nextLsn(), ts.schema.tableName(),
                RowCodec.encodeAlterOps(ops), RowCodec.encodeSchema(newSchema), RowCodec.encodeSchema(oldSchema)));
        logBinlog(BinlogEntry.Type.ALTER_TABLE, ts.schema.tableName(), RowCodec.encodeAlterOps(ops),
                RowCodec.encodeSchema(newSchema), RowCodec.encodeSchema(oldSchema));
        saveCatalogQuietly(); // schema 变更入目录
        maybeAutoCheckpoint();
    }

    @Override
    public Schema schema(String table) {
        TableState ts = tables.get(normalize(table));
        return ts == null ? null : ts.schema;
    }

    @Override
    public List<String> tableNames() {
        List<String> names = new ArrayList<>(tables.keySet());
        Collections.sort(names);
        return names;
    }

    // ==================== DML ====================

    @Override
    public synchronized void insert(String table, Row row) throws IOException {
        ensureOpen();
        if (tiered.enabled) {
            hotInsert(table, row);
            return;
        }
        TableState ts = requireTable(table);
        validateRow(ts, row);
        PK pk = row.pk();
        // #6 正确性：WAL 先写（对齐 hotInsert）——重复键只读判定不改内存，append 失败时
        //     内存不变（修复前先改内存后 append，append 失败留下磁盘没有的内存行 → 重启幽灵行）。
        if (ts.getRow(pk) != null) {
            throw new IllegalArgumentException("duplicate primary key: " + pk);
        }
        dirtyTables.add(normalize(table));
        byte[] rowBytes = RowCodec.encodeRow(row);
        append(WalEntry.insert(nextLsn(), ts.schema.tableName(), pk.bytes(), rowBytes));
        logBinlog(BinlogEntry.Type.INSERT, ts.schema.tableName(), pk.bytes(), rowBytes, null);
        ts.putRow(pk, row);
        maybeAutoCheckpoint();
    }

    @Override
    public synchronized void update(String table, PK pk, Row row) throws IOException {
        ensureOpen();
        if (tiered.enabled) {
            hotUpdate(table, pk, row);
            return;
        }
        TableState ts = requireTable(table);
        validateRow(ts, row);
        Row oldRow = ts.getRow(pk);
        if (oldRow == null) {
            throw new IllegalArgumentException("no such primary key: " + pk);
        }
        dirtyTables.add(normalize(table));
        byte[] rowBytes = RowCodec.encodeRow(row);
        append(WalEntry.update(nextLsn(), ts.schema.tableName(), pk.bytes(), rowBytes));
        logBinlog(BinlogEntry.Type.UPDATE, ts.schema.tableName(), pk.bytes(), rowBytes, RowCodec.encodeRow(oldRow));
        ts.putRow(pk, row);
        maybeAutoCheckpoint();
    }

    @Override
    public synchronized void delete(String table, PK pk) throws IOException {
        ensureOpen();
        if (tiered.enabled) {
            hotDelete(table, pk);
            return;
        }
        TableState ts = requireTable(table);
        Row oldRow = ts.getRow(pk);
        if (oldRow == null) {
            throw new IllegalArgumentException("no such primary key: " + pk);
        }
        dirtyTables.add(normalize(table));
        append(WalEntry.delete(nextLsn(), ts.schema.tableName(), pk.bytes()));
        logBinlog(BinlogEntry.Type.DELETE, ts.schema.tableName(), pk.bytes(), null, RowCodec.encodeRow(oldRow));
        ts.removeRow(pk);
        maybeAutoCheckpoint();
    }

    @Override
    public Row get(String table, PK pk) {
        if (tiered.enabled) {
            return hotGet(table, pk);
        }
        TableState ts = maybeLoaded(table);
        return ts == null ? null : ts.getRow(pk);
    }

    @Override
    public Cursor scan(String table, Filter filter) {
        return scan(table, null, filter);
    }

    @Override
    public Cursor scan(String table, List<String> columns, Filter filter) {
        if (tiered.enabled) {
            return hotScan(table, columns, filter);
        }
        TableState ts = maybeLoaded(table);
        if (ts == null) {
            return Cursor.empty();
        }
        List<Row> rows = ts.allRows(); // 快照（跨分区收集），避免游标生命周期内受写入影响
        int[] projection = mapColumns(ts.schema, columns);
        return new ListCursor(rows, filter, projection);
    }

    // ==================== 事务/版本 ====================

    @Override
    public long currentVersion() {
        return lsn.get();
    }

    @Override
    public void applyWal(WalEntry e) {
        if (tiered.enabled) {
            applyWalHot(e);
            return;
        }
        switch (e.type()) {
            case CREATE_TABLE:
                if (!tables.containsKey(normalize(e.table()))) {
                    Schema schema = RowCodec.decodeSchema(e.value());
                    tables.put(normalize(e.table()), new TableState(schema));
                }
                break;
            case DROP_TABLE:
                tables.remove(normalize(e.table()));
                break;
            case INSERT:
            case UPDATE:
                TableState ts = tables.get(normalize(e.table()));
                if (ts != null) {
                    ts.putRow(new PK(e.key()), RowCodec.decodeRow(e.value()));
                }
                break;
            case DELETE:
                TableState td = tables.get(normalize(e.table()));
                if (td != null) {
                    td.removeRow(new PK(e.key()));
                }
                break;
            case TRUNCATE:
                TableState tt = tables.get(normalize(e.table()));
                if (tt != null) {
                    tt.clearRows();
                }
                break;
            case ALTER_TABLE: {
                Schema oldSchema = RowCodec.decodeSchema(e.undoValue());
                Schema newSchema = RowCodec.decodeSchema(e.value());
                List<AlterOp> ops = RowCodec.decodeAlterOps(e.key());
                String name = normalize(e.table());
                TableState cur = tables.get(name);
                if (cur != null) {
                    // 重放顺序保证当前行数据为 oldSchema 形状（快照为基 + 按 LSN 水位重放）
                    ConcurrentHashMap<PK, Row> migrated = new ConcurrentHashMap<>();
                    for (Row r : cur.allRows()) {
                        byte[][] newVals = SchemaMigration.migrateRow(r, ops, oldSchema);
                        SchemaMigration.validateAgainst(newSchema, newVals);
                        byte[] newPk = newVals[newSchema.primaryKeyIndex()];
                        migrated.put(new PK(newPk), new Row(new PK(newPk), newVals));
                    }
                    TableState newTs = new TableState(newSchema);
                    // P26 分区：按新主键路由入分区 map
                    for (Row r : migrated.values()) {
                        newTs.putRow(r.pk(), r);
                    }
                    newTs.loaded = cur.loaded; // 懒加载重放途中保持 loaded 状态
                    tables.put(name, newTs);
                }
                break;
            }
            case RENAME_TABLE: {
                String oldName = normalize(e.table());
                String neu = normalize(new String(e.value(), StandardCharsets.UTF_8));
                TableState cur = tables.remove(oldName);
                if (cur != null) {
                    // P26：改名保留约束（UNIQUE/外键/分区），行按分区路由
                    Schema neuSchema = new Schema(neu, cur.schema.columns(), cur.schema.primaryKeyIndex(),
                            cur.schema.uniques(), cur.schema.foreignKeys(), cur.schema.partition());
                    TableState newTs = new TableState(neuSchema);
                    for (Row r : cur.allRows()) {
                        newTs.putRow(r.pk(), r);
                    }
                    newTs.loaded = cur.loaded;
                    tables.put(neu, newTs);
                }
                break;
            }
            default: // BEGIN/COMMIT/ABORT：row_mem 单语句即原子，忽略
                break;
        }
    }

    // ==================== P23 序列持久化（SequenceStore） ====================

    @Override
    public Map<String, SequenceData> loadSequences() {
        return sequenceFile == null ? Collections.emptyMap() : sequenceFile.loadSequences();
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

    // ==================== 统计信息 ====================

    @Override
    public long rowCount(String table) {
        if (tiered.enabled) {
            return hotRowCount(table);
        }
        TableState ts = maybeLoaded(table);
        return ts == null ? 0 : ts.rowCount();
    }

    @Override
    public long dataSize(String table) {
        if (tiered.enabled) {
            return hotDataSize(table);
        }
        TableState ts = maybeLoaded(table);
        if (ts == null) {
            return 0;
        }
        long total = 0;
        for (Row r : ts.allRows()) {
            total += RowCodec.encodeRow(r).length;
        }
        return total;
    }

    // ==================== 内部工具 ====================

    private long nextLsn() {
        return lsn.incrementAndGet();
    }

    private void ensureOpen() {
        if (ctx == null) {
            throw new IllegalStateException("engine not open");
        }
    }

    /** AOF 追加是否启用（AOF / BOTH；NONE / SNAPSHOT 不写日志）。 */
    private boolean aofEnabled() {
        return persistence == PersistenceMode.AOF || persistence == PersistenceMode.BOTH;
    }

    /** 自动快照是否启用（SNAPSHOT / BOTH；AOF 纯日志模式无快照）。 */
    private boolean snapshotAuto() {
        return persistence == PersistenceMode.SNAPSHOT || persistence == PersistenceMode.BOTH;
    }

    /** 路由到该表的 AOF（per-table 分段，懒创建）。 */
    private AofLog aofFor(String name) throws IOException {
        AofLog aof = aofs.get(name);
        if (aof == null) {
            aof = new AofLog(aofFile(dbPath, name), true);
            aofs.put(name, aof);
        }
        return aof;
    }

    private void append(WalEntry e) throws IOException {
        if (aofEnabled()) {
            aofFor(normalize(e.table())).append(e);
        }
    }

    /** 表级变更（DDL）的 AOF 追加：open 前调用不到；若 I/O 失败则抛错。 */
    private void appendQuietly(WalEntry e) {
        if (!aofEnabled()) {
            return;
        }
        try {
            append(e);
        } catch (IOException ex) {
            throw new RuntimeException("AOF append failed", ex);
        }
    }

    /**
     * P30 快吞/慢吐：提交后变更写入 binlog（不逐条 force，flush/checkpoint/close 统一 force，
     * 保持快吞吞吐；SyncEngine 只同步到 durablePosition）。值=RowCodec.encodeRow，对齐 row_disk。
     */
    private void logBinlog(BinlogEntry.Type type, String table, byte[] key, byte[] value, byte[] undoValue) {
        if (binlog == null) {
            return;
        }
        try {
            binlog.log(type, table, key, value, undoValue);
        } catch (IOException e) {
            throw new UncheckedIOException("binlog append failed", e);
        }
    }

    /** P30：force binlog 到已落盘水位（须在 forceAllAofs 之后调用，保持 AOF 先于 binlog 持久）。 */
    private void forceBinlog() throws IOException {
        if (binlog != null) {
            binlog.force();
        }
    }

    private void forceAllAofs() throws IOException {
        for (AofLog aof : aofs.values()) {
            aof.force();
        }
    }

    /** 该表 AOF 是否含有未截断记录（BOTH 模式下视为「待快照」）。 */
    private boolean tableAofHasRecords(String name) throws IOException {
        Path f = aofFile(dbPath, name);
        return Files.exists(f) && Files.size(f) > 0;
    }

    /** 截断该表 AOF（未打开的旧日志直接删文件）。 */
    private void truncateTableAof(String name) throws IOException {
        AofLog aof = aofs.get(name);
        if (aof != null) {
            aof.truncate();
        } else {
            Files.deleteIfExists(aofFile(dbPath, name));
        }
    }

    private void closeAndDeleteAof(String name) {
        AofLog aof = aofs.remove(name);
        try {
            if (aof != null) {
                aof.close();
            }
            Files.deleteIfExists(aofFile(dbPath, name));
        } catch (IOException e) {
            throw new RuntimeException("close aof failed for " + name, e);
        }
    }

    private void saveCatalog() throws IOException {
        if (persistence == PersistenceMode.NONE) {
            return;
        }
        Map<String, Schema> schemas = new LinkedHashMap<>();
        Map<String, byte[]> tierMetas = tiered.enabled ? new LinkedHashMap<>() : null;
        for (TableState ts : tables.values()) {
            String name = normalize(ts.schema.tableName());
            schemas.put(name, ts.schema);
            if (tierMetas != null) {
                // 未懒加载的表（cold==null）沿用目录旧水位，避免 AOF 截断后误判 0 全量重放
                long wm = ts.cold != null ? ts.coldWatermark
                        : decodeTierWatermark(catalogTierMetas.get(name));
                tierMetas.put(name, encodeTierMeta(wm));
            }
        }
        TableCatalog.save(dbPath, schemas, tierMetas, lsn.get());
    }

    private void saveCatalogQuietly() {
        try {
            saveCatalog();
        } catch (IOException e) {
            throw new UncheckedIOException("catalog write failed", e);
        }
    }

    private void maybeAutoCheckpoint() {
        if (snapshotAuto() && snapshotMutations > 0 && ++mutationsSinceSnapshot >= snapshotMutations) {
            try {
                checkpoint();
                mutationsSinceSnapshot = 0; // 复位，避免此后每次 DML 都触发全量 checkpoint
            } catch (IOException e) {
                LOG.warn("auto checkpoint failed", e);
            }
        }
    }

    private void checkpointQuietly() {
        try {
            checkpoint();
            mutationsSinceSnapshot = 0;
        } catch (IOException e) {
            LOG.warn("periodic checkpoint failed", e);
        }
    }

    private static String normalize(String table) {
        return table == null ? null : table.toLowerCase(Locale.ROOT);
    }

    /** 查询表状态：缺失返回 null，存在则确保行数据已懒加载。 */
    private TableState maybeLoaded(String table) {
        String name = normalize(table);
        TableState ts = tables.get(name);
        if (ts == null) {
            return null;
        }
        loadIfNeeded(name);
        return tables.get(name);
    }

    private TableState requireTable(String table) {
        String name = normalize(table);
        TableState ts = tables.get(name);
        if (ts == null) {
            throw new IllegalArgumentException("no such table: " + table);
        }
        loadIfNeeded(name);
        return tables.get(name);
    }

    private void loadIfNeeded(String name) {
        TableState ts = tables.get(name);
        if (ts != null && !ts.loaded) {
            loadTable(name);
        }
    }

    /** 测试钩子：某表行数据是否已懒加载（loaded=false = 尚未从磁盘读取行数据）。 */
    boolean isLoaded(String table) {
        TableState ts = tables.get(normalize(table));
        return ts != null && ts.loaded;
    }

    /** 懒加载：读取该表 per-table 快照 + 按 LSN 水位重放该表 AOF（调用方持引擎锁）。 */
    private synchronized void loadTable(String name) {
        TableState ts = tables.get(name);
        if (ts == null || ts.loaded) {
            return;
        }
        try {
            if (persistence == PersistenceMode.SNAPSHOT) {
                // RDB 式：仅恢复快照，忽略 AOF（AOF 模式下写出的残留 AOF 视为过期日志）
                Snapshot.TableData td = Snapshot.loadTable(dbPath, name);
                if (td != null) {
                    for (Row r : td.rows.values()) {
                        ts.putRow(r.pk(), r); // P26 分区路由
                    }
                }
            } else {
                // AOF / BOTH：快照为基（AOF 模式从不写快照，此处多为 null）+ 该表 AOF 重放。
                long watermark = 0;
                Snapshot.TableData td = Snapshot.loadTable(dbPath, name);
                if (td != null) {
                    for (Row r : td.rows.values()) {
                        ts.putRow(r.pk(), r); // P26 分区路由
                    }
                    watermark = td.snapshotLsn;
                }
                Path aofPath = aofFile(dbPath, name);
                long maxAofLsn = 0;
                if (Files.exists(aofPath)) {
                    for (WalEntry e : AofLog.readAll(aofPath, 0)) {
                        maxAofLsn = Math.max(maxAofLsn, e.lsn());
                        // 水位剪枝：跳过已含于快照的记录（lsn <= watermark），非幂等 ALTER 不二次应用
                        if (e.lsn() > watermark) {
                            applyWal(e);
                        }
                    }
                }
                // 推进全局 LSN：该表 AOF 可能含高于 catalog.maxLsn 的记录（表未快照、目录未前移），
                // 不推进会让新记录 LSN 与既有记录重叠，破坏全局单调性
                if (maxAofLsn > lsn.get()) {
                    lsn.set(maxAofLsn);
                }
            }
            TableState cur = tables.get(name);
            if (cur != null) {
                cur.loaded = true;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("failed to lazy-load table: " + name, e);
        }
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

    // ==================== P27 热冷分离（hot.enabled=true） ====================

    /**
     * hot 写入（INSERT）：重复键判定（热区 containsKey 或冷区存在）→ AOF 先落 → 热区写脏 → 机会性降级。
     * 全部 cold 访问在引擎 monitor 下（调用方持锁）。
     */
    private synchronized void hotInsert(String table, Row row) throws IOException {
        String name = normalize(table);
        TableState ts = requireTieredTable(name);
        validateRow(ts, row);
        PK pk = row.pk();
        long now = System.nanoTime();
        if (ts.hot.containsKey(pk, now) || ts.cold.containsKey(pk.bytes())) {
            throw new IllegalArgumentException("duplicate primary key: " + pk);
        }
        byte[] rowBytes = RowCodec.encodeRow(row);
        append(WalEntry.insert(nextLsn(), ts.schema.tableName(), pk.bytes(), rowBytes));
        logBinlog(BinlogEntry.Type.INSERT, ts.schema.tableName(), pk.bytes(), rowBytes, null);
        ts.hot.put(pk, row, true, now); // AOF 先落，再改内存（WAL-first）
        dirtyTables.add(name);
        maybeDemote(ts); // 热区溢出机会性降级写回（不推进水位）
        maybeAutoCheckpoint();
    }

    /** hot 写入（UPDATE）：目标须存在于热区或冷区；AOF 先落再写热区。 */
    private synchronized void hotUpdate(String table, PK pk, Row row) throws IOException {
        String name = normalize(table);
        TableState ts = requireTieredTable(name);
        validateRow(ts, row);
        long now = System.nanoTime();
        boolean exists = ts.hot.containsKey(pk, now) || ts.cold.containsKey(pk.bytes());
        if (!exists) {
            throw new IllegalArgumentException("no such primary key: " + pk);
        }
        byte[] rowBytes = RowCodec.encodeRow(row);
        append(WalEntry.update(nextLsn(), ts.schema.tableName(), pk.bytes(), rowBytes));
        logBinlog(BinlogEntry.Type.UPDATE, ts.schema.tableName(), pk.bytes(), rowBytes, null);
        ts.hot.put(pk, row, true, now);
        dirtyTables.add(name);
        maybeDemote(ts);
        maybeAutoCheckpoint();
    }

    /** hot 写入（DELETE）：AOF 先落；热区移除 + 冷区同步删除（防重放 DELETE 后冷区仍返回已删行）。 */
    private synchronized void hotDelete(String table, PK pk) throws IOException {
        String name = normalize(table);
        TableState ts = requireTieredTable(name);
        long now = System.nanoTime();
        boolean exists = ts.hot.containsKey(pk, now) || ts.cold.containsKey(pk.bytes());
        if (!exists) {
            throw new IllegalArgumentException("no such primary key: " + pk);
        }
        append(WalEntry.delete(nextLsn(), ts.schema.tableName(), pk.bytes()));
        logBinlog(BinlogEntry.Type.DELETE, ts.schema.tableName(), pk.bytes(), null, null);
        ts.hot.remove(pk);
        ts.cold.remove(pk.bytes());
        dirtyTables.add(name);
        maybeAutoCheckpoint();
    }

    /** hot 点查：热区命中返回（无盘读）；miss → 冷区读 + 解码 + 提升入热区（dirty=false）。 */
    private synchronized Row hotGet(String table, PK pk) {
        TableState ts = maybeTiered(normalize(table));
        if (ts == null) {
            return null;
        }
        long now = System.nanoTime();
        Row hit = ts.hot.get(pk, now);
        if (hit != null) {
            return hit;
        }
        try {
            byte[] raw = ts.cold.get(pk.bytes());
            if (raw == null) {
                return null;
            }
            Row row = RowCodec.decodeRow(raw);
            ts.hot.put(pk, row, false, now); // 提升入热区
            ts.coldReads++;
            return row;
        } catch (IOException e) {
            throw new UncheckedIOException("cold read failed for " + table, e);
        }
    }

    /**
     * hot 全表扫描：冷区全扫 → 热区 containsKey 跳过被覆盖键 → 解码加入；再追加热区存活条目。
     * VarBTreeCursor 非 AutoCloseable，用 for-each（禁止 try-with-resources）。
     */
    private synchronized Cursor hotScan(String table, List<String> columns, Filter filter) {
        TableState ts = maybeTiered(normalize(table));
        if (ts == null) {
            return Cursor.empty();
        }
        List<Row> rows = new ArrayList<>();
        long now = System.nanoTime();
        try {
            if (ts.cold.size() > 0) {
                for (VarBTree.Entry e : ts.cold.scanAll()) {
                    PK pk = new PK(e.key());
                    if (ts.hot.containsKey(pk, now)) {
                        continue; // 热区覆盖（含脏过期）
                    }
                    rows.add(RowCodec.decodeRow(e.value()));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cold scan failed for " + table, e);
        }
        for (Map.Entry<PK, HotRegion.Entry<Row>> me : ts.hot.snapshotLive(now)) {
            rows.add(me.getValue().value());
        }
        int[] projection = mapColumns(ts.schema, columns);
        return new ListCursor(rows, filter, projection);
    }

    /** hot 行数：冷区 size + 热区存活数 - 重叠（热区存活键在冷区存在数）。 */
    private synchronized long hotRowCount(String table) {
        TableState ts = maybeTiered(normalize(table));
        if (ts == null) {
            return 0;
        }
        long now = System.nanoTime();
        List<Map.Entry<PK, HotRegion.Entry<Row>>> live = ts.hot.snapshotLive(now);
        long overlap = 0;
        try {
            for (Map.Entry<PK, HotRegion.Entry<Row>> me : live) {
                if (ts.cold.containsKey(me.getKey().bytes())) {
                    overlap++;
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return ts.cold.size() + live.size() - overlap;
    }

    /** hot 数据尺寸：冷区近似字节 + 热区存活行编码长度。 */
    private synchronized long hotDataSize(String table) {
        TableState ts = maybeTiered(normalize(table));
        if (ts == null) {
            return 0;
        }
        long total = ts.cold.approxBytes();
        long now = System.nanoTime();
        for (Map.Entry<PK, HotRegion.Entry<Row>> me : ts.hot.snapshotLive(now)) {
            total += RowCodec.encodeRow(me.getValue().value()).length;
        }
        return total;
    }

    // ---- hot DDL ----

    /** 建表：AOF 先落 CREATE；预建空热区 + 冷区树（tierInit=true，冷区即权威空底）。 */
    private synchronized void hotCreateTable(Schema schema) {
        ensureOpen();
        if (!schema.hasPrimaryKey()) {
            throw new IllegalArgumentException("row_mem requires a primary key: " + schema.tableName());
        }
        String name = normalize(schema.tableName());
        TableState ts = new TableState(schema);
        ts.loaded = true;
        TableState prev = tables.putIfAbsent(name, ts);
        if (prev != null) {
            throw new IllegalStateException("table already exists: " + schema.tableName());
        }
        appendQuietly(WalEntry.createTable(nextLsn(), name, RowCodec.encodeSchema(schema)));
        logBinlog(BinlogEntry.Type.CREATE_TABLE, name, null,
                BinlogEntry.encodeCreateTablePayload(RowCodec.encodeSchema(schema), engineName()), null);
        try {
            ColdRegion cold = new ColdRegion(coldFile(dbPath, name));
            cold.openOrCreate();
            ts.hot = new HotRegion<>(tiered.maxRows, tiered.ttlNanos);
            ts.cold = cold;
            ts.tierInit = true;
        } catch (IOException e) {
            throw new UncheckedIOException("cold create failed for " + name, e);
        }
        dirtyTables.add(name);
        saveCatalogQuietly();
        maybeAutoCheckpoint();
    }

    /** 删表：目录原子移除（提交点）→ 删 AOF → 关 + 删冷区。 */
    private synchronized void hotDropTable(String table) {
        ensureOpen();
        String name = normalize(table);
        TableState ts = tables.get(name);
        if (ts == null) {
            throw new IllegalStateException("no such table: " + table);
        }
        tables.remove(name);
        saveCatalogQuietly();
        dirtyTables.remove(name);
        closeAndDeleteAof(name);
        try {
            if (ts.cold != null) {
                ts.cold.close();
            }
            Files.deleteIfExists(coldFile(dbPath, name));
        } catch (IOException e) {
            throw new RuntimeException("delete cold failed for " + table, e);
        }
        logBinlog(BinlogEntry.Type.DROP_TABLE, name, null, null, null);
        maybeAutoCheckpoint();
    }

    /** TRUNCATE：AOF 先落；热区清空 + 冷区树重置。 */
    private synchronized void hotTruncate(String table) {
        ensureOpen();
        TableState ts = requireTieredTable(normalize(table));
        appendQuietly(WalEntry.truncate(nextLsn(), ts.schema.tableName()));
        logBinlog(BinlogEntry.Type.TRUNCATE, ts.schema.tableName(), null, null, null);
        ts.hot.clear();
        try {
            ts.cold.resetEmpty();
        } catch (IOException e) {
            throw new UncheckedIOException("cold truncate failed for " + table, e);
        }
        dirtyTables.add(normalize(table));
        maybeAutoCheckpoint();
    }

    /**
     * 重命名：物化旧表（冷区+热区）全量写入新冷区树（临时文件 + 原子 rename，崩溃安全），
     * 目录原子改名（提交点）后清理旧冷区/AOF。不依赖 AOF RENAME 记录。
     */
    private synchronized void hotRenameTable(String oldName, String newName) {
        ensureOpen();
        String old = normalize(oldName);
        String neu = normalize(newName);
        TableState ts = requireTieredTable(old);
        if (tables.containsKey(neu)) {
            throw new IllegalArgumentException("table already exists: " + newName);
        }
        try {
            List<Row> all = materializeRows(ts);
            Schema newSchema = new Schema(neu, ts.schema.columns(), ts.schema.primaryKeyIndex());
            Path tmp = coldFile(dbPath, neu).resolveSibling(neu + ".cold.tmp");
            Files.deleteIfExists(tmp);
            ColdRegion newCold = new ColdRegion(tmp);
            newCold.openOrCreate(); // 新临时树
            for (Row r : all) {
                newCold.put(r.pk().bytes(), RowCodec.encodeRow(r));
            }
            newCold.flush();
            newCold.close();
            FileUtil.atomicMove(tmp, coldFile(dbPath, neu));
            TableState newTs = new TableState(newSchema);
            newTs.loaded = true;
            newTs.tierInit = true;
            newTs.coldWatermark = ts.coldWatermark;
            newTs.cold = new ColdRegion(coldFile(dbPath, neu));
            newTs.cold.openOrCreate();
            newTs.hot = new HotRegion<>(tiered.maxRows, tiered.ttlNanos);
            tables.put(neu, newTs);
            tables.remove(old);
            dirtyTables.remove(old);
            saveCatalogQuietly(); // 提交点：目录原子改名
            if (ts.cold != null) {
                ts.cold.close();
            }
            Files.deleteIfExists(coldFile(dbPath, old));
            closeAndDeleteAof(old);
            logBinlog(BinlogEntry.Type.RENAME_TABLE, ts.schema.tableName(),
                    null, newName.getBytes(StandardCharsets.UTF_8), null);
        } catch (IOException e) {
            throw new UncheckedIOException("rename failed for " + oldName, e);
        }
        maybeAutoCheckpoint();
    }

    /** ALTER：物化 → 逐行迁移/校验 → 写临时冷区树 → 原子替换 → 热区清空重建。 */
    private synchronized void hotAlterTable(String table, List<AlterOp> ops) {
        ensureOpen();
        String name = normalize(table);
        TableState ts = requireTieredTable(name);
        Schema oldSchema = ts.schema;
        Schema newSchema = SchemaMigration.applyOps(oldSchema, ops); // 校验操作合法性
        try {
            migrateTieredTable(name, oldSchema, newSchema, ops);
        } catch (IOException e) {
            throw new UncheckedIOException("alter failed for " + table, e);
        }
        appendQuietly(WalEntry.alterTable(nextLsn(), oldSchema.tableName(),
                RowCodec.encodeAlterOps(ops), RowCodec.encodeSchema(newSchema), RowCodec.encodeSchema(oldSchema)));
        logBinlog(BinlogEntry.Type.ALTER_TABLE, oldSchema.tableName(), RowCodec.encodeAlterOps(ops),
                RowCodec.encodeSchema(newSchema), RowCodec.encodeSchema(oldSchema));
        dirtyTables.add(name);
        saveCatalogQuietly(); // schema 变更入目录
        maybeAutoCheckpoint();
    }

    // ---- hot 内部工具 ----

    /** 查询表状态（DML）：缺失抛错，存在则触发 initTier（懒加载守卫：tierInit 双检 + synchronized）。 */
    private TableState requireTieredTable(String name) {
        TableState ts = tables.get(name);
        if (ts == null) {
            throw new IllegalArgumentException("no such table: " + name);
        }
        initTier(name);
        return tables.get(name);
    }

    /** 查询表状态（读路径）：缺失返回 null（对齐 false 路径 maybeLoaded 宽松语义）。 */
    private TableState maybeTiered(String name) {
        TableState ts = tables.get(name);
        if (ts == null) {
            return null;
        }
        initTier(name);
        return tables.get(name);
    }

    /**
     * 表级热冷初始化：openOrCreate 冷区 → 读目录水位（冷区缺失则 0 全量重放）→
     * 重放 AOF tail（lsn &gt; watermark）到热区/冷区 → 修 LSN 水位。不读 .snap 快照（冷区树替代）。
     */
    private synchronized void initTier(String name) {
        TableState ts = tables.get(name);
        if (ts == null || ts.tierInit) {
            return;
        }
        try {
            Path coldPath = coldFile(dbPath, name);
            boolean coldExists = Files.exists(coldPath);
            long watermark = coldExists ? decodeTierWatermark(catalogTierMetas.get(name)) : 0;
            ColdRegion cold = new ColdRegion(coldPath);
            cold.openOrCreate();
            ts.hot = new HotRegion<>(tiered.maxRows, tiered.ttlNanos);
            ts.cold = cold;
            Path aofPath = aofFile(dbPath, name);
            if (Files.exists(aofPath)) {
                for (WalEntry e : AofLog.readAll(aofPath, 0)) {
                    if (e.lsn() > watermark) {
                        applyWalHot(e);
                        if (e.lsn() > lsn.get()) {
                            lsn.set(e.lsn());
                        }
                    }
                }
            }
            ts.coldWatermark = watermark;
            ts.tierInit = true;
            ts.loaded = true;
        } catch (IOException e) {
            throw new UncheckedIOException("failed to init hot/cold table: " + name, e);
        }
    }

    /** applyWal 的热冷路由：与在线写同路由（INSERT/UPDATE→hot 脏写、DELETE→hot+cold 删、TRUNCATE→resetEmpty）。 */
    private void applyWalHot(WalEntry e) {
        switch (e.type()) {
            case CREATE_TABLE: {
                String name = normalize(e.table());
                if (!tables.containsKey(name)) {
                    Schema schema = RowCodec.decodeSchema(e.value());
                    TableState ts = new TableState(schema);
                    ts.loaded = true;
                    try {
                        ColdRegion cold = new ColdRegion(coldFile(dbPath, name));
                        cold.openOrCreate();
                        ts.hot = new HotRegion<>(tiered.maxRows, tiered.ttlNanos);
                        ts.cold = cold;
                        ts.tierInit = true;
                    } catch (IOException ex) {
                        throw new UncheckedIOException(ex);
                    }
                    tables.put(name, ts);
                }
                break;
            }
            case DROP_TABLE:
                tables.remove(normalize(e.table()));
                break;
            case INSERT:
            case UPDATE: {
                String name = normalize(e.table());
                TableState ts = tables.get(name);
                if (ts != null && ts.hot != null) {
                    ts.hot.put(new PK(e.key()), RowCodec.decodeRow(e.value()), true, System.nanoTime());
                }
                break;
            }
            case DELETE: {
                String name = normalize(e.table());
                TableState ts = tables.get(name);
                if (ts != null && ts.hot != null) {
                    ts.hot.remove(new PK(e.key()));
                    try {
                        ts.cold.remove(e.key());
                    } catch (IOException ex) {
                        throw new UncheckedIOException(ex);
                    }
                }
                break;
            }
            case TRUNCATE: {
                String name = normalize(e.table());
                TableState ts = tables.get(name);
                if (ts != null && ts.hot != null) {
                    ts.hot.clear();
                    try {
                        ts.cold.resetEmpty();
                    } catch (IOException ex) {
                        throw new UncheckedIOException(ex);
                    }
                }
                break;
            }
            case ALTER_TABLE: {
                String name = normalize(e.table());
                TableState ts = tables.get(name);
                if (ts != null && ts.hot != null) {
                    Schema oldSchema = RowCodec.decodeSchema(e.undoValue());
                    Schema newSchema = RowCodec.decodeSchema(e.value());
                    List<AlterOp> ops = RowCodec.decodeAlterOps(e.key());
                    try {
                        migrateTieredTable(name, oldSchema, newSchema, ops);
                    } catch (IOException ex) {
                        throw new UncheckedIOException(ex);
                    }
                }
                break;
            }
            case RENAME_TABLE: {
                // row_mem 在线 rename 不写 RENAME 记录（写全量新冷区）；此处兼容遗留 AOF 防御性 re-key
                String oldName = normalize(e.table());
                String neu = normalize(new String(e.value(), StandardCharsets.UTF_8));
                TableState cur = tables.remove(oldName);
                if (cur != null) {
                    Schema newSchema = new Schema(neu, cur.schema.columns(), cur.schema.primaryKeyIndex());
                    TableState newTs = new TableState(newSchema);
                    newTs.loaded = true;
                    newTs.tierInit = true;
                    newTs.coldWatermark = cur.coldWatermark;
                    newTs.hot = cur.hot;
                    newTs.cold = cur.cold;
                    // 若新名冷区文件已存在（在线 rename 产物），以其为准重建冷区/热区
                    if (Files.exists(coldFile(dbPath, neu))) {
                        try {
                            ColdRegion nc = new ColdRegion(coldFile(dbPath, neu));
                            nc.openOrCreate();
                            newTs.cold = nc;
                            newTs.hot = new HotRegion<>(tiered.maxRows, tiered.ttlNanos);
                        } catch (IOException ex) {
                            throw new UncheckedIOException(ex);
                        }
                    }
                    tables.put(neu, newTs);
                }
                break;
            }
            default: // BEGIN/COMMIT/ABORT：row_mem 单语句即原子，忽略
                break;
        }
    }

    /**
     * 物化整表（ALTER/RENAME/检查点用）：冷区全扫 + 热区存活快照合并（热区覆盖冷区），返回行列表。
     * 过期且干净的热区条目已写回冷区，故经冷区扫到，不重复。
     */
    private List<Row> materializeRows(TableState ts) throws IOException {
        Map<PK, Row> all = new LinkedHashMap<>();
        if (ts.cold != null && ts.cold.size() > 0) {
            for (VarBTree.Entry e : ts.cold.scanAll()) {
                all.put(new PK(e.key()), RowCodec.decodeRow(e.value()));
            }
        }
        if (ts.hot != null) {
            long now = System.nanoTime();
            for (Map.Entry<PK, HotRegion.Entry<Row>> me : ts.hot.snapshotLive(now)) {
                all.put(me.getKey(), me.getValue().value());
            }
        }
        return new ArrayList<>(all.values());
    }

    /**
     * 迁移整表（ALTER 重放/在线）：物化 → 逐行 migrateRow + validateAgainst + 重复主键拒绝 →
     * 写临时冷区树 tmp.cold → 原子替换 → 热区清空重建（新 schema TableState）。
     */
    private void migrateTieredTable(String name, Schema oldSchema, Schema newSchema, List<AlterOp> ops)
            throws IOException {
        TableState ts = tables.get(name);
        if (ts == null || ts.hot == null || ts.cold == null) {
            return;
        }
        List<Row> all = materializeRows(ts);
        List<Row> migrated = new ArrayList<>(all.size());
        for (Row r : all) {
            byte[][] newVals = SchemaMigration.migrateRow(r, ops, oldSchema);
            SchemaMigration.validateAgainst(newSchema, newVals);
            byte[] newPk = newVals[newSchema.primaryKeyIndex()];
            if (newPk == null) {
                throw new IllegalArgumentException("primary key cannot be null after migration");
            }
            migrated.add(new Row(new PK(newPk), newVals));
        }
        Path target = coldFile(dbPath, name);
        Path tmp = target.resolveSibling(target.getFileName() + ".alter");
        Files.deleteIfExists(tmp);
        ColdRegion newCold = new ColdRegion(tmp);
        newCold.openOrCreate();
        for (Row r : migrated) {
            byte[] pkBytes = r.pk().bytes();
            if (newCold.get(pkBytes) != null) {
                newCold.close();
                Files.deleteIfExists(tmp);
                throw new IllegalArgumentException("duplicate primary key after migration: " + new PK(pkBytes));
            }
            newCold.put(pkBytes, RowCodec.encodeRow(r));
        }
        newCold.flush();
        newCold.close();
        ts.cold.close(); // Windows 句柄：原子替换前先关旧树
        FileUtil.atomicMove(tmp, target);
        ColdRegion rebuilt = new ColdRegion(target);
        rebuilt.openOrCreate();
        ts.hot.clear();
        TableState newTs = new TableState(newSchema);
        newTs.hot = ts.hot;
        newTs.cold = rebuilt;
        newTs.tierInit = true;
        newTs.loaded = true;
        newTs.coldWatermark = ts.coldWatermark;
        tables.put(name, newTs);
    }

    /** 单表降级写回：逐出过期 + LRU 溢出条目，脏条目写回冷区（不推进水位）。 */
    private void writebackHotTable(TableState ts) throws IOException {
        if (ts == null || ts.hot == null || ts.cold == null) {
            return;
        }
        ts.hot.evict(tiered.maxRows, System.nanoTime(), (pk, entry) -> {
            if (entry.dirty()) {
                try {
                    ts.cold.put(pk.bytes(), RowCodec.encodeRow(entry.value()));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        });
    }

    /** 机会性降级：热区溢出时写回冷区（无 scheduler 场景由 get/put 触发）。 */
    private void maybeDemote(TableState ts) {
        if (ts == null || ts.hot == null || ts.hot.size() <= tiered.maxRows) {
            return;
        }
        try {
            writebackHotTable(ts);
        } catch (IOException e) {
            LOG.warn("demote writeback failed", e);
        }
    }

    /** 全部热表执行降级写回（测试钩子 / scheduler 目标）。 */
    synchronized void runTieredWriteback() {
        for (TableState ts : tables.values()) {
            if (ts.hot != null) {
                try {
                    writebackHotTable(ts);
                } catch (IOException e) {
                    LOG.warn("tiered writeback failed", e);
                }
            }
        }
    }

    /** scheduler 周期入口（静默包错误）。 */
    private void writebackQuietly() {
        runTieredWriteback();
    }

    /**
     * hot checkpoint（P22 顺序铁律）：
     * <ol>
     *   <li>WAL 全量落盘（AOF/BOTH；SNAPSHOT 无 AOF）；</li>
     *   <li>各热表：脏条目写回冷区 + 冷区 flush（只写 dirty，干净行已在冷区）；</li>
     *   <li>推进水位（coldWatermark = 当前 LSN）并 saveCatalog（带 tierMeta）；</li>
     *   <li>BOTH：截断 AOF = 提交点（必须晚于冷区覆盖 + 水位推进）。</li>
     * </ol>
     * checkpoint 后不清空热区（热区是缓存）。SNAPSHOT 只写回 + 水位 + 目录；AOF 不截断。
     */
    private void hotCheckpoint() throws IOException {
        if (aofEnabled()) {
            forceAllAofs(); // 1. WAL 先落
        }
        for (TableState ts : tables.values()) { // 2. 脏写回冷区
            if (ts.hot == null) {
                continue;
            }
            long now = System.nanoTime();
            for (Map.Entry<PK, HotRegion.Entry<Row>> me : ts.hot.snapshot()) {
                HotRegion.Entry<Row> entry = me.getValue();
                if (entry.dirty()) {
                    ts.cold.put(me.getKey().bytes(), RowCodec.encodeRow(entry.value()));
                    entry.clearDirty();
                }
            }
            ts.cold.flush();
        }
        for (TableState ts : tables.values()) { // 3. 水位推进
            if (ts.hot != null) {
                ts.coldWatermark = lsn.get();
            }
        }
        saveCatalog(); // 带 tierMeta 水位
        if (persistence == PersistenceMode.BOTH) { // 4. 截断 = 提交点（晚于冷区覆盖 + 水位推进）
            for (TableState ts : tables.values()) {
                if (ts.hot != null) {
                    truncateTableAof(normalize(ts.schema.tableName()));
                }
            }
            dirtyTables.clear();
        } else if (persistence == PersistenceMode.SNAPSHOT) {
            dirtyTables.clear();
        }
        forceBinlog(); // P30：AOF 落盘后 binlog 水位前移
        LOG.info("row_mem hot checkpoint (watermark={}), tables={}", lsn.get(), tables.size());
    }

    // ---- hot 工具 ----

    /** 该表冷区文件路径（per-table VarBTree，与 AOF 同目录）。 */
    private static Path coldFile(Path dbPath, String table) {
        return dbPath.resolve(normalize(table) + ".cold");
    }

    /** 编码目录 tierMeta：[long coldWatermark]。 */
    private static byte[] encodeTierMeta(long coldWatermark) {
        return ByteUtil.longToBytes(coldWatermark);
    }

    /** 解码目录 tierMeta 水位；null/长度不符回退 0。 */
    private static long decodeTierWatermark(byte[] tierMeta) {
        if (tierMeta == null || tierMeta.length < 8) {
            return 0;
        }
        return ByteUtil.bytesToLong(tierMeta);
    }

    /** 清理孤儿冷区文件（catalog 无对应表则删；DROP 前崩溃残留）。 */
    private void cleanupOrphanColdFiles(Set<String> known) {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dbPath, "*.cold")) {
            for (Path p : ds) {
                String fileName = p.getFileName().toString();
                String table = fileName.substring(0, fileName.length() - ".cold".length());
                if (!known.contains(table)) {
                    Files.deleteIfExists(p);
                }
            }
        } catch (IOException e) {
            LOG.warn("orphan cold cleanup failed", e);
        }
    }

    // ---- hot 测试钩子 ----

    /** 测试钩子：某表热区条目数；表未初始化返回 -1。 */
    synchronized int hotSize(String table) {
        TableState ts = tables.get(normalize(table));
        return (ts == null || ts.hot == null) ? -1 : ts.hot.size();
    }

    /** 测试钩子：某表冷读计数。 */
    synchronized long coldReadCount(String table) {
        TableState ts = tables.get(normalize(table));
        return ts == null ? 0 : ts.coldReads;
    }

    /** 测试钩子：模拟崩溃——force WAL + 关 AOF/冷区句柄，不做 checkpoint（不截断 AOF）。 */
    synchronized void simulateCrash() {
        try {
            forceAllAofs();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        for (AofLog aof : aofs.values()) {
            try {
                aof.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        aofs.clear();
        for (TableState ts : tables.values()) {
            if (ts.cold != null) {
                try {
                    ts.cold.flush();
                    ts.cold.close();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }
        crashSimulated = true;
    }
}
