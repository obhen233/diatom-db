package com.github.obhen233.engine.column;

import com.github.obhen233.backup.BinlogEntry;
import com.github.obhen233.backup.BinlogManager;
import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.common.Config;
import com.github.obhen233.common.FileUtil;
import com.github.obhen233.common.Log;
import com.github.obhen233.engine.Cursor;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.Filter;
import com.github.obhen233.engine.ListCursor;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.PersistenceMode;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.StorageEngineFactory;
import com.github.obhen233.engine.TableCatalog;
import com.github.obhen233.engine.hotcold.ColdRegion;
import com.github.obhen233.engine.hotcold.HotRegion;
import com.github.obhen233.engine.hotcold.TieredConfig;
import com.github.obhen233.engine.hotcold.TieredWriteback;
import com.github.obhen233.engine.row.AofLog;
import com.github.obhen233.engine.row.RowCodec;
import com.github.obhen233.storage.wal.WalEntry;
import com.github.obhen233.storage.btree.VarBTree;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import org.slf4j.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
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
 * col_mem 引擎：内存列式存储引擎（对齐 db.md §16.4），列数组 + Delta 行缓冲。
 * <p>
 * 存储布局：每表一个 {@link ColumnTable} —— 基数组（每列一个 {@code byte[][]} 连续数组，
 * 列优先，扫描聚合缓存友好）+ Delta 行缓冲（{@code ConcurrentHashMap<PK, Row>}，高频写入
 * 先落 delta，查询实时合并）。主键索引 {@code pkIndex}（pk → 基行号）提供点查。
 * <p>
 * 持久化（P25 模式开关 {@code persistence.mode}，对齐 Redis RDB/AOF，同 row_mem；P25.2 起表级懒加载）：
 * <ul>
 *   <li>{@code both}（默认）：AOF 追加（先写日志后改内存）+ 全量快照。checkpoint = 快照脏表
 *       （delta 并入基数组后落盘）+ 截断各自 AOF。</li>
 *   <li>{@code snapshot}：仅快照（RDB 式），不写 AOF。</li>
 *   <li>{@code aof}：仅 AOF；checkpoint 只 force 不写快照不截断。</li>
 *   <li>{@code none}：纯内存，不落盘不恢复。</li>
 * </ul>
 * <p>
 * 表级懒加载：启动只读 {@link TableCatalog}（表清单 + schema + maxLsn），行数据首次访问时从
 * 该表 per-table 列存快照（{@code snapshots/&lt;table&gt;.csnap}）+ 该表 AOF 重放（delta 后并入基数组）。
 * <p>
 * 并发：写入串行化（synchronized 保 AOF 顺序与 delta 变更一致），读取无锁
 * （delta/pkIndex 为 ConcurrentHashMap，基数组在合并间不可变）。
 */
public final class ColumnMemoryEngine implements StorageEngine {

    /** 引擎名（db.md 约定 "col_mem"）。 */
    public static final String ENGINE_NAME = "col_mem";
    /** 自动快照阈值配置键（默认 0 = 关闭）。 */
    public static final String KEY_SNAPSHOT_MUTATIONS = "snapshot.mutations";
    /** 定时快照间隔配置键（秒，默认 0 = 关闭）。 */
    public static final String KEY_SNAPSHOT_INTERVAL = "snapshot.interval.seconds";

    private static final Logger LOG = Log.get(ColumnMemoryEngine.class);

    private final ConcurrentHashMap<String, ColumnTable> tables = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AofLog> aofs = new ConcurrentHashMap<>(); // 每表 AOF
    private final Set<String> dirtyTables = new HashSet<>(); // SNAPSHOT/BOTH：本会话待快照表
    private final AtomicLong lsn = new AtomicLong();

    private EngineContext ctx;
    private Path dbPath;
    private PersistenceMode persistence = PersistenceMode.BOTH; // P25 持久化模式
    private long snapshotMutations;
    private long mutationsSinceSnapshot;
    private ScheduledFuture<?> snapshotTask;

    // #33 B8：binlog 管理器（提交后变更流；mix 下复用共享实例，独立引擎自建于 dbPath/binlog/）
    private BinlogManager binlog;
    private boolean binlogOwned; // 自建=true（close 时 force+close）；mix 共享=false（mix 负责关闭）

    // P27 热冷分离（hot.enabled=true）：null = 关闭（行为与旧版逐字节一致）
    private TieredConfig tiered;
    private ScheduledFuture<?> writebackTask;                 // 后台降级扫描（块缓存逐出）
    private Map<String, byte[]> catalogTierMetas = Collections.emptyMap(); // restore 缓存
    private volatile boolean crashSimulated;                  // 测试钩子：simulateCrash 后 close 跳过 checkpoint

    ColumnMemoryEngine() {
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
                return new ColumnMemoryEngine();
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

    @Override
    public String ddl() {
        return "CREATE TABLE t (...) ENGINE=col_mem /* in-memory column store: column-first analytic scans, AOF+Snapshot persistence, per-table lazy load */";
    }

    /** #33 B8：binlog 管理器（NONE 纯内存返回 null；mix 下返回共享实例）。 */
    @Override
    public BinlogManager binlogManager() {
        return binlog;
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
        // #33 B8：binlog —— mix 提供共享实例则复用（binlogOwned=false，不负责关闭）；
        // 否则非 NONE 持久化模式自建（快吞/慢吐：flush/checkpoint/close 统一 force）。
        this.binlog = ctx.binlogManager();
        this.binlogOwned = binlog == null;
        if (binlog == null) {
            this.binlog = persistence == PersistenceMode.NONE ? null
                    : new BinlogManager(dbPath, ctx.scheduler(), ctx.config());
        }
        if (persistence != PersistenceMode.NONE) {
            restore();
        }
        if (snapshotAuto() && ctx.scheduler() != null && intervalSeconds > 0) {
            snapshotTask = ctx.scheduler().scheduleAtFixedRate(this::checkpointQuietly,
                    intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
            LOG.info("col_mem periodic snapshot every {}s", intervalSeconds);
        }
        if (tiered.enabled && ctx.scheduler() != null && tiered.intervalSeconds > 0) {
            writebackTask = ctx.scheduler().scheduleAtFixedRate(
                    new TieredWriteback(this::writebackQuietly), tiered.intervalSeconds,
                    tiered.intervalSeconds, TimeUnit.SECONDS);
            LOG.info("col_mem hot/cold tiering: {} (writeback every {}s)", tiered, tiered.intervalSeconds);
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
            tables.put(e.getKey(), new ColumnTable(e.getValue())); // loaded=false：行数据按需加载
        }
        lsn.set(catalog.maxLsn);
        if (tiered.enabled) {
            cleanupOrphanColdFiles(catalog.schemas.keySet());
        }
        LOG.info("col_mem restore catalog: {} tables (lazy), maxLsn={}", tables.size(), lsn.get());
    }

    @Override
    public synchronized void flush() throws IOException {
        forceAllAofs(); // NONE/SNAPSHOT 无 AOF，空操作
        if (tiered.enabled) {
            for (ColumnTable t : tables.values()) {
                if (t.cold != null) {
                    t.cold.flush();
                }
            }
        }
        forceBinlog(); // #33 B8：AOF 落盘后 binlog 水位前移（SyncEngine 同步上限）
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
                // RDB 式：只写本会话改动过的表（delta 并入基数组），不截 AOF
                for (String name : new ArrayList<>(dirtyTables)) {
                    ColumnTable t = tables.get(name);
                    if (t != null) {
                        if (!t.loaded) {
                            loadTable(name);
                            t = tables.get(name);
                        }
                        t.mergeDelta();
                        ColumnSnapshot.save(dbPath, name, t, lsn.get());
                        dirtyTables.remove(name);
                    }
                }
                saveCatalog(); // 同步 maxLsn 水位
                forceBinlog(); // #33 B8：快照落盘后 binlog 水位前移
                LOG.info("col_mem snapshot checkpoint (snapshotLsn={}), tables={}", lsn.get(), tables.size());
                return;
            case AOF:
                // 纯 AOF：只强制落盘，不写快照不截断（AOF 是唯一数据源）
                forceAllAofs();
                forceBinlog(); // #33 B8：AOF 落盘后 binlog 水位前移
                return;
            default: // BOTH
                forceAllAofs(); // 1. 落盘全部未强制日志
                forceBinlog();  // #33 B8：binlog 先于快照落盘（快照后截 AOF）
                saveCatalog();  // 2. maxLsn 水位前移（≥ 即将写的快照水位）
                // 3. 快照「本会话改动过 或 AOF 有待重放记录」的表，随后截断各自 AOF
                for (String name : new ArrayList<>(tables.keySet())) {
                    if (dirtyTables.contains(name) || tableAofHasRecords(name)) {
                        ColumnTable t = tables.get(name);
                        if (t != null && !t.loaded) {
                            loadTable(name);
                            t = tables.get(name);
                        }
                        if (t != null) {
                            t.mergeDelta();
                            ColumnSnapshot.save(dbPath, name, t, lsn.get());
                            truncateTableAof(name);
                            dirtyTables.remove(name);
                        }
                    }
                }
                LOG.info("col_mem checkpoint: per-table column snapshots written (snapshotLsn={}), tables={}",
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
        // P27 热冷：close = 隐式 hot-checkpoint（全量物化写块 + 推进水位 + 截断 AOF），再关 AOF/冷区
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
            for (ColumnTable t : tables.values()) {
                if (t.cold != null) {
                    try {
                        t.cold.flush();
                        t.cold.close();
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
        // #33 B8：自建 binlog 收尾（force + close）；mix 共享实例由 mix 负责关闭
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

    // ==================== DDL ====================

    @Override
    public synchronized void createTable(Schema schema) {
        ensureOpen();
        rejectPartitioned(schema); // P26：MVP 仅 row_mem 支持分区表
        if (tiered.enabled) {
            hotCreateTable(schema);
            return;
        }
        if (!schema.hasPrimaryKey()) {
            throw new IllegalArgumentException("col_mem requires a primary key: " + schema.tableName());
        }
        String name = normalize(schema.tableName());
        ColumnTable t = new ColumnTable(schema);
        t.loaded = true; // 新建表：内存已含全部数据
        ColumnTable prev = tables.putIfAbsent(name, t);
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
        ensureOpen();
        if (tiered.enabled) {
            hotDropTable(table);
            return;
        }
        String name = normalize(table);
        if (tables.remove(name) == null) {
            throw new IllegalStateException("no such table: " + table);
        }
        saveCatalogQuietly(); // 1. 目录原子移除该表（重启后表消失）
        dirtyTables.remove(name);
        closeAndDeleteAof(name); // 2. 清理 per-table AOF
        try {
            Files.deleteIfExists(ColumnSnapshot.snapshotFile(dbPath, name)); // 3. 清理 per-table 快照
        } catch (IOException e) {
            throw new RuntimeException("delete snapshot failed for " + table, e);
        }
        logBinlog(BinlogEntry.Type.DROP_TABLE, name, null, null, null);
        maybeAutoCheckpoint();
    }

    @Override
    public Schema schema(String table) {
        ColumnTable t = tables.get(normalize(table));
        return t == null ? null : t.schema;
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
        ColumnTable t = requireTable(table);
        validateRow(t, row);
        PK pk = row.pk();
        if (t.delta.containsKey(pk) || t.pkIndex.containsKey(pk)) {
            throw new IllegalArgumentException("duplicate primary key: " + pk);
        }
        byte[] rowBytes = RowCodec.encodeRow(row);
        t.delta.put(pk, row);
        dirtyTables.add(normalize(table));
        append(WalEntry.insert(nextLsn(), t.schema.tableName(), pk.bytes(), rowBytes));
        logBinlog(BinlogEntry.Type.INSERT, t.schema.tableName(), pk.bytes(), rowBytes, null);
        maybeAutoCheckpoint();
    }

    @Override
    public synchronized void update(String table, PK pk, Row row) throws IOException {
        ensureOpen();
        if (tiered.enabled) {
            hotUpdate(table, pk, row);
            return;
        }
        ColumnTable t = requireTable(table);
        validateRow(t, row);
        if (!t.delta.containsKey(pk) && !t.pkIndex.containsKey(pk)) {
            throw new IllegalArgumentException("no such primary key: " + pk);
        }
        Row oldRow = currentRow(t, pk); // 前像（闪回/CDC undo）
        byte[] rowBytes = RowCodec.encodeRow(row);
        t.delta.put(pk, row);
        dirtyTables.add(normalize(table));
        append(WalEntry.update(nextLsn(), t.schema.tableName(), pk.bytes(), rowBytes));
        logBinlog(BinlogEntry.Type.UPDATE, t.schema.tableName(), pk.bytes(), rowBytes,
                oldRow == null ? null : RowCodec.encodeRow(oldRow));
        maybeAutoCheckpoint();
    }

    @Override
    public synchronized void delete(String table, PK pk) throws IOException {
        ensureOpen();
        if (tiered.enabled) {
            hotDelete(table, pk);
            return;
        }
        ColumnTable t = requireTable(table);
        Row oldRow = currentRow(t, pk); // 前像（闪回重插 undo）
        boolean removedFromDelta = t.delta.remove(pk) != null;
        Integer rid = t.pkIndex.remove(pk);
        if (!removedFromDelta && rid == null) {
            throw new IllegalArgumentException("no such primary key: " + pk);
        }
        if (rid != null) {
            t.markDead(rid);
        }
        dirtyTables.add(normalize(table));
        append(WalEntry.delete(nextLsn(), t.schema.tableName(), pk.bytes()));
        logBinlog(BinlogEntry.Type.DELETE, t.schema.tableName(), pk.bytes(), null,
                oldRow == null ? null : RowCodec.encodeRow(oldRow));
        maybeAutoCheckpoint();
    }

    @Override
    public Row get(String table, PK pk) {
        if (tiered.enabled) {
            return hotGet(table, pk);
        }
        ColumnTable t = maybeLoaded(table);
        if (t == null) {
            return null;
        }
        Row deltaRow = t.delta.get(pk);
        if (deltaRow != null) {
            return deltaRow;
        }
        Integer rid = t.pkIndex.get(pk);
        if (rid == null) {
            return null;
        }
        return t.buildRow(rid);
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
        ColumnTable t = maybeLoaded(table);
        if (t == null) {
            return Cursor.empty();
        }
        List<Row> rows = t.materializeRows(); // 基存活 + delta 合并快照
        int[] projection = mapColumns(t.schema, columns);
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
                    tables.put(normalize(e.table()), new ColumnTable(schema));
                }
                break;
            case DROP_TABLE:
                tables.remove(normalize(e.table()));
                break;
            case INSERT:
            case UPDATE:
                ColumnTable ts = tables.get(normalize(e.table()));
                if (ts != null) {
                    Row r = RowCodec.decodeRow(e.value());
                    ts.delta.put(r.pk(), r);
                }
                break;
            case DELETE:
                ColumnTable td = tables.get(normalize(e.table()));
                if (td != null) {
                    PK pk = new PK(e.key());
                    td.delta.remove(pk);
                    Integer rid = td.pkIndex.remove(pk);
                    if (rid != null) {
                        td.markDead(rid);
                    }
                }
                break;
            default: // BEGIN/COMMIT/ABORT/索引/ALTER：col_mem 单语句即原子，忽略
                break;
        }
    }

    // ==================== 统计信息 ====================

    @Override
    public long rowCount(String table) {
        if (tiered.enabled) {
            return hotRowCount(table);
        }
        ColumnTable t = maybeLoaded(table);
        // 基存活 + delta 新增，扣掉 delta 覆盖基行的重叠键（避免 update 后双计数）
        return t == null ? 0 : t.aliveCount() + t.delta.size() - t.deltaBaseOverlap();
    }

    @Override
    public long dataSize(String table) {
        if (tiered.enabled) {
            return hotDataSize(table);
        }
        ColumnTable t = maybeLoaded(table);
        if (t == null) {
            return 0;
        }
        long total = 0;
        for (ColumnArray col : t.columns) {
            for (int i = 0; i < col.size(); i++) {
                byte[] v = col.get(i);
                if (v != null) {
                    total += v.length;
                }
            }
        }
        for (Row r : t.delta.values()) {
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

    private void forceAllAofs() throws IOException {
        for (AofLog aof : aofs.values()) {
            aof.force();
        }
    }

    /**
     * #33 B8：提交后变更写 binlog（不逐条 force，flush/checkpoint/close 统一 force，保持快吞吞吐；
     * SyncEngine 只同步到 durablePosition）。值=RowCodec.encodeRow，对齐 row_mem/col_disk。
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

    /** #33 B8：force binlog 到已落盘水位（须在 forceAllAofs 之后调用，保持 AOF 先于 binlog 持久）。 */
    private void forceBinlog() throws IOException {
        if (binlog != null) {
            binlog.force();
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
        for (ColumnTable t : tables.values()) {
            String name = normalize(t.schema.tableName());
            schemas.put(name, t.schema);
            if (tierMetas != null) {
                // 未初始化热冷的表沿用目录旧 tierMeta（水位保持，避免 AOF 截断后误判 0 全量重放）
                byte[] old = catalogTierMetas.get(name);
                if (t.cold != null && t.tierInit) {
                    tierMetas.put(name, encodeTierMeta(t.coldWatermark, t.blockCount, t.baseRowCount,
                            t.deletedPks, t.blockMetas));
                } else if (old != null) {
                    tierMetas.put(name, old);
                }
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
    private ColumnTable maybeLoaded(String table) {
        String name = normalize(table);
        ColumnTable t = tables.get(name);
        if (t == null) {
            return null;
        }
        loadIfNeeded(name);
        return tables.get(name);
    }

    private ColumnTable requireTable(String table) {
        String name = normalize(table);
        ColumnTable t = tables.get(name);
        if (t == null) {
            throw new IllegalArgumentException("no such table: " + table);
        }
        loadIfNeeded(name);
        return tables.get(name);
    }

    private void loadIfNeeded(String name) {
        ColumnTable t = tables.get(name);
        if (t != null && !t.loaded) {
            loadTable(name);
        }
    }

    /** 测试钩子：某表行数据是否已懒加载（loaded=false = 尚未从磁盘读取行数据）。 */
    boolean isLoaded(String table) {
        ColumnTable t = tables.get(normalize(table));
        return t != null && t.loaded;
    }

    /** 懒加载：读取该表 per-table 列存快照 + 按 LSN 水位重放该表 AOF，delta 并入基数组。 */
    private synchronized void loadTable(String name) {
        ColumnTable t = tables.get(name);
        if (t == null || t.loaded) {
            return;
        }
        try {
            if (persistence == PersistenceMode.SNAPSHOT) {
                // RDB 式：仅恢复快照，忽略 AOF
                ColumnSnapshot.TableData td = ColumnSnapshot.loadTable(dbPath, name);
                if (td != null) {
                    tables.put(name, td.table);
                }
            } else {
                // AOF / BOTH：快照为基 + 该表 AOF 重放（col_mem 重放幂等）
                long watermark = 0;
                ColumnSnapshot.TableData td = ColumnSnapshot.loadTable(dbPath, name);
                if (td != null) {
                    t = td.table;
                    tables.put(name, t); // 整体替换（columns 为 final，不可原地赋值）
                    t.rebuildPkIndex();
                    watermark = td.snapshotLsn;
                }
                Path aofPath = aofFile(dbPath, name);
                long maxAofLsn = 0;
                if (Files.exists(aofPath)) {
                    for (WalEntry e : AofLog.readAll(aofPath, 0)) {
                        maxAofLsn = Math.max(maxAofLsn, e.lsn());
                        if (e.lsn() > watermark) {
                            applyWal(e);
                        }
                    }
                }
                // 推进全局 LSN：该表 AOF 可能含高于 catalog.maxLsn 的记录，保持全局单调
                if (maxAofLsn > lsn.get()) {
                    lsn.set(maxAofLsn);
                }
                t.mergeDelta(); // 重放进 delta 的记录并入基数组，加载后 delta 为空、基为权威
            }
            ColumnTable cur = tables.get(name);
            if (cur != null) {
                cur.loaded = true;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("failed to lazy-load table: " + name, e);
        }
    }

    private static void validateRow(ColumnTable t, Row row) {
        if (row.size() != t.schema.columnCount()) {
            throw new IllegalArgumentException("row column count " + row.size()
                    + " != schema " + t.schema.columnCount() + " for table " + t.schema.tableName());
        }
    }

    /** 当前行镜像（#33 B8 binlog 前像）：delta 命中优先，否则基行。 */
    private static Row currentRow(ColumnTable t, PK pk) {
        Row deltaRow = t.delta.get(pk);
        if (deltaRow != null) {
            return deltaRow;
        }
        Integer rid = t.pkIndex.get(pk);
        return rid == null ? null : t.buildRow(rid);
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

    // ==================== P27 热冷分离（col_mem 块级） ====================

    /** hot 建表：AOF 先落 CREATE；预建空冷区树 + 块缓存（tierInit=true，冷区即权威空底）。 */
    private synchronized void hotCreateTable(Schema schema) {
        ensureOpen();
        if (!schema.hasPrimaryKey()) {
            throw new IllegalArgumentException("col_mem requires a primary key: " + schema.tableName());
        }
        String name = normalize(schema.tableName());
        ColumnTable t = new ColumnTable(schema);
        t.loaded = true;
        ColumnTable prev = tables.putIfAbsent(name, t);
        if (prev != null) {
            throw new IllegalStateException("table already exists: " + schema.tableName());
        }
        appendQuietly(WalEntry.createTable(nextLsn(), name, RowCodec.encodeSchema(schema)));
        logBinlog(BinlogEntry.Type.CREATE_TABLE, name, null,
                BinlogEntry.encodeCreateTablePayload(RowCodec.encodeSchema(schema), engineName()), null);
        try {
            ColdRegion cold = new ColdRegion(coldFile(dbPath, name));
            cold.openOrCreate();
            t.cold = cold;
            t.blockCache = new HotRegion<>(tiered.blockCapacity(), tiered.ttlNanos);
            t.deletedPks = new HashSet<>();
            t.deltaOverBase = new HashSet<>();
            t.blockMetas = new ArrayList<>();
            t.blockCount = 0;
            t.baseRowCount = 0;
            t.tierInit = true;
        } catch (IOException e) {
            throw new UncheckedIOException("cold create failed for " + name, e);
        }
        dirtyTables.add(name);
        saveCatalogQuietly();
        maybeAutoCheckpoint();
    }

    /** hot 删表：目录原子移除（提交点）→ 删 AOF → 关 + 删冷区。 */
    private synchronized void hotDropTable(String table) {
        ensureOpen();
        String name = normalize(table);
        ColumnTable t = tables.remove(name);
        if (t == null) {
            throw new IllegalStateException("no such table: " + table);
        }
        saveCatalogQuietly(); // 1. 目录原子移除该表（重启后表消失）
        dirtyTables.remove(name);
        closeAndDeleteAof(name); // 2. 清理 per-table AOF
        try {
            if (t.cold != null) {
                t.cold.close();
            }
            Files.deleteIfExists(coldFile(dbPath, name)); // 3. 清理冷区
        } catch (IOException e) {
            throw new RuntimeException("delete cold failed for " + table, e);
        }
        logBinlog(BinlogEntry.Type.DROP_TABLE, name, null, null, null);
        maybeAutoCheckpoint();
    }

    /**
     * hot 写入（INSERT）：重复键判定（delta 含键 或 基物理存在且未墓碑）→ AOF 先落 → delta 写 + 维护 deltaOverBase。
     */
    private synchronized void hotInsert(String table, Row row) throws IOException {
        String name = normalize(table);
        ColumnTable t = requireTieredTable(name);
        validateRow(t, row);
        PK pk = row.pk();
        boolean exists = t.delta.containsKey(pk)
                || (baseContains(t, pk) && !t.deletedPks.contains(pk));
        if (exists) {
            throw new IllegalArgumentException("duplicate primary key: " + pk);
        }
        byte[] rowBytes = RowCodec.encodeRow(row);
        append(WalEntry.insert(nextLsn(), t.schema.tableName(), pk.bytes(), rowBytes));
        logBinlog(BinlogEntry.Type.INSERT, t.schema.tableName(), pk.bytes(), rowBytes, null);
        hotUpsertRow(t, pk, row); // AOF 先落，再改内存（WAL-first）
        dirtyTables.add(name);
        maybeAutoCheckpoint();
    }

    /** hot 写入（UPDATE）：目标须逻辑存在；AOF 先落再写 delta。 */
    private synchronized void hotUpdate(String table, PK pk, Row row) throws IOException {
        String name = normalize(table);
        ColumnTable t = requireTieredTable(name);
        validateRow(t, row);
        boolean exists = t.delta.containsKey(pk)
                || (baseContains(t, pk) && !t.deletedPks.contains(pk));
        if (!exists) {
            throw new IllegalArgumentException("no such primary key: " + pk);
        }
        byte[] rowBytes = RowCodec.encodeRow(row);
        append(WalEntry.update(nextLsn(), t.schema.tableName(), pk.bytes(), rowBytes));
        logBinlog(BinlogEntry.Type.UPDATE, t.schema.tableName(), pk.bytes(), rowBytes, null);
        hotUpsertRow(t, pk, row);
        dirtyTables.add(name);
        maybeAutoCheckpoint();
    }

    /**
     * hot 删除：AOF 先落；delta 移除；基行物理存在 → 墓碑（块不可变，冷区不做行级删除）。
     */
    private synchronized void hotDelete(String table, PK pk) throws IOException {
        String name = normalize(table);
        ColumnTable t = requireTieredTable(name);
        boolean exists = t.delta.containsKey(pk)
                || (baseContains(t, pk) && !t.deletedPks.contains(pk));
        if (!exists) {
            throw new IllegalArgumentException("no such primary key: " + pk);
        }
        append(WalEntry.delete(nextLsn(), t.schema.tableName(), pk.bytes()));
        logBinlog(BinlogEntry.Type.DELETE, t.schema.tableName(), pk.bytes(), null, null);
        hotDeleteRow(t, pk);
        dirtyTables.add(name);
        maybeAutoCheckpoint();
    }

    /**
     * hot 点查：delta 命中返回；墓碑 → null；否则 Zone Map 剪枝 → 候选块加载 → 块内 pk 查找。
     */
    private synchronized Row hotGet(String table, PK pk) {
        ColumnTable t = maybeTiered(normalize(table));
        if (t == null) {
            return null;
        }
        Row deltaRow = t.delta.get(pk);
        if (deltaRow != null) {
            return deltaRow;
        }
        if (t.deletedPks.contains(pk)) {
            return null;
        }
        try {
            BaseBlock blk = candidateBlock(t, pk.bytes());
            if (blk == null) {
                return null;
            }
            int ord = pkOrdinalInBlock(blk, t.schema.primaryKeyIndex(), pk.bytes());
            return ord < 0 ? null : blk.rowAt(t.schema, ord);
        } catch (IOException e) {
            throw new UncheckedIOException("cold read failed for " + table, e);
        }
    }

    /**
     * hot 全表扫描：逐块加载（cache 命中 | 冷区读+解码+缓存）→ 逐行过滤 delta 覆盖键/墓碑 → 再追加 delta。
     * VarBTreeCursor 非 AutoCloseable，用 for-each（禁止 try-with-resources）。
     */
    private synchronized Cursor hotScan(String table, List<String> columns, Filter filter) {
        ColumnTable t = maybeTiered(normalize(table));
        if (t == null) {
            return Cursor.empty();
        }
        List<Row> rows = new ArrayList<>();
        int pkIdx = t.schema.primaryKeyIndex();
        try {
            for (ColumnTable.BlockMeta meta : t.blockMetas) {
                BaseBlock blk = loadBlock(t, meta.blockId);
                if (blk == null) {
                    continue;
                }
                for (int o = 0; o < blk.rowCount; o++) {
                    PK pk = new PK(blk.columns[pkIdx][o]);
                    if (t.delta.containsKey(pk) || t.deletedPks.contains(pk)) {
                        continue; // delta 覆盖 / 基行已删
                    }
                    rows.add(blk.rowAt(t.schema, o));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cold scan failed for " + table, e);
        }
        rows.addAll(t.delta.values());
        int[] projection = mapColumns(t.schema, columns);
        return new ListCursor(rows, filter, projection);
    }

    /** hot 行数：baseRowCount - |deletedPks| - |deltaOverBase| + |delta|（纯内存计数，无盘读）。 */
    private synchronized long hotRowCount(String table) {
        ColumnTable t = maybeTiered(normalize(table));
        if (t == null) {
            return 0;
        }
        return t.baseRowCount - t.deletedPks.size() - t.deltaOverBase.size() + t.delta.size();
    }

    /** hot 数据尺寸：冷区近似字节 + delta 行编码长度。 */
    private synchronized long hotDataSize(String table) {
        ColumnTable t = maybeTiered(normalize(table));
        if (t == null) {
            return 0;
        }
        long total = t.cold.approxBytes();
        for (Row r : t.delta.values()) {
            total += RowCodec.encodeRow(r).length;
        }
        return total;
    }

    // ---- hot 内部工具 ----

    /** 查询表状态（DML）：缺失抛错，存在则触发 initTier（懒加载守卫：tierInit 双检 + synchronized）。 */
    private ColumnTable requireTieredTable(String name) {
        ColumnTable t = tables.get(name);
        if (t == null) {
            throw new IllegalArgumentException("no such table: " + name);
        }
        initTier(name);
        return tables.get(name);
    }

    /** 查询表状态（读路径）：缺失返回 null（对齐 false 路径 maybeLoaded 宽松语义）。 */
    private ColumnTable maybeTiered(String name) {
        ColumnTable t = tables.get(name);
        if (t == null) {
            return null;
        }
        initTier(name);
        return tables.get(name);
    }

    /**
     * 表级热冷初始化：openOrCreate 冷区 → 读目录 tierMeta（冷区缺失则 0 全量重放）→
     * 自愈校验（块数与元信息不符 → 从冷区重建 + 全量重放）→ 重放 AOF tail（lsn &gt; watermark）。
     * 不加载任何块（块级懒加载）。
     */
    private synchronized void initTier(String name) {
        ColumnTable t = tables.get(name);
        if (t == null || t.tierInit) {
            return;
        }
        try {
            Path coldPath = coldFile(dbPath, name);
            boolean coldExists = Files.exists(coldPath);
            byte[] meta = catalogTierMetas.get(name);
            long watermark = 0;
            if (coldExists && meta != null) {
                decodeTierMeta(meta, t); // 填 coldWatermark/blockCount/baseRowCount/deletedPks/blockMetas
                watermark = t.coldWatermark;
            } else {
                t.coldWatermark = 0;
                t.blockCount = 0;
                t.baseRowCount = 0;
                t.deletedPks = new HashSet<>();
                t.blockMetas = new ArrayList<>();
            }
            // restore 建表（仅构造器）的热冷集合兜底：AOF 重放前必须就绪
            if (t.deletedPks == null) {
                t.deletedPks = new HashSet<>();
            }
            if (t.deltaOverBase == null) {
                t.deltaOverBase = new HashSet<>();
            }
            if (t.blockMetas == null) {
                t.blockMetas = new ArrayList<>();
            }
            ColdRegion cold = new ColdRegion(coldPath);
            cold.openOrCreate();
            t.cold = cold;
            t.blockCache = new HotRegion<>(tiered.blockCapacity(), tiered.ttlNanos);
            // 自愈：块数与元信息不符（checkpoint 崩溃于冷区替换与目录提交之间）→ 重建元信息 + 0 全量重放
            if (cold.size() != t.blockCount) {
                rebuildBlockMetaFromCold(t);
                watermark = 0;
                t.coldWatermark = 0;
            }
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
            t.tierInit = true;
            t.loaded = true;
        } catch (IOException e) {
            throw new UncheckedIOException("failed to init hot/cold table: " + name, e);
        }
    }

    /** applyWal 的热冷路由：与在线写同路由（delta/deletedPks/deltaOverBase 维护）。 */
    private void applyWalHot(WalEntry e) {
        switch (e.type()) {
            case CREATE_TABLE: {
                String name = normalize(e.table());
                if (!tables.containsKey(name)) {
                    Schema schema = RowCodec.decodeSchema(e.value());
                    ColumnTable t = new ColumnTable(schema);
                    t.loaded = true;
                    try {
                        ColdRegion cold = new ColdRegion(coldFile(dbPath, name));
                        cold.openOrCreate();
                        t.cold = cold;
                        t.blockCache = new HotRegion<>(tiered.blockCapacity(), tiered.ttlNanos);
                        t.deletedPks = new HashSet<>();
                        t.deltaOverBase = new HashSet<>();
                        t.blockMetas = new ArrayList<>();
                        t.blockCount = 0;
                        t.baseRowCount = 0;
                        t.tierInit = true;
                    } catch (IOException ex) {
                        throw new UncheckedIOException(ex);
                    }
                    tables.put(name, t);
                }
                break;
            }
            case DROP_TABLE:
                tables.remove(normalize(e.table()));
                break;
            case INSERT:
            case UPDATE: {
                String name = normalize(e.table());
                ColumnTable t = tables.get(name);
                if (t != null && t.cold != null) {
                    Row r = RowCodec.decodeRow(e.value());
                    hotUpsertRow(t, r.pk(), r);
                }
                break;
            }
            case DELETE: {
                String name = normalize(e.table());
                ColumnTable t = tables.get(name);
                if (t != null && t.cold != null) {
                    hotDeleteRow(t, new PK(e.key()));
                }
                break;
            }
            case TRUNCATE: {
                String name = normalize(e.table());
                ColumnTable t = tables.get(name);
                if (t != null && t.cold != null) {
                    t.delta.clear();
                    t.deletedPks.clear();
                    t.deltaOverBase.clear();
                    t.blockCache.clear();
                    t.blockMetas.clear();
                    t.blockCount = 0;
                    t.baseRowCount = 0;
                    try {
                        t.cold.resetEmpty();
                    } catch (IOException ex) {
                        throw new UncheckedIOException(ex);
                    }
                }
                break;
            }
            default: // ALTER（本阶段不支持）/BEGIN/COMMIT/ABORT/索引/RENAME：col_mem 单语句即原子，忽略
                break;
        }
    }

    /** delta 上行（INSERT/UPDATE/重放共用）：维护 deltaOverBase（基物理存在）与墓碑清理。 */
    private void hotUpsertRow(ColumnTable t, PK pk, Row row) {
        if (baseContains(t, pk)) {
            t.deltaOverBase.add(pk);
            t.deletedPks.remove(pk); // 墓碑后重插：清墓碑，基行仍物理存在 → over base
        } else {
            t.deltaOverBase.remove(pk);
        }
        t.delta.put(pk, row);
    }

    /** delta 下行（DELETE/重放共用）：delta 移除；基物理存在 → 墓碑。 */
    private void hotDeleteRow(ColumnTable t, PK pk) {
        boolean removedFromDelta = t.delta.remove(pk) != null;
        if (removedFromDelta) {
            if (baseContains(t, pk)) {
                t.deltaOverBase.remove(pk);
                t.deletedPks.add(pk);
            }
        } else if (baseContains(t, pk)) {
            t.deletedPks.add(pk);
        }
    }

    /** 基行物理存在判定：Zone Map 剪枝 → 候选块 → 块内 pk 查找。 */
    private boolean baseContains(ColumnTable t, PK pk) {
        try {
            return candidateBlock(t, pk.bytes()) != null;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Zone Map 剪枝：逐块判断 pk ∈ [pkMin, pkMax]（pkCompare 与 checkpoint 排序一致），
     * 命中则加载该块并做块内查找；未命中返回 null。
     */
    private BaseBlock candidateBlock(ColumnTable t, byte[] pk) throws IOException {
        Schema schema = t.schema;
        Comparator<byte[]> cmp = pkBytesComparator(schema);
        for (ColumnTable.BlockMeta meta : t.blockMetas) {
            if (cmp.compare(meta.pkMin, pk) <= 0 && cmp.compare(pk, meta.pkMax) <= 0) {
                BaseBlock blk = loadBlock(t, meta.blockId);
                if (blk != null && pkOrdinalInBlock(blk, schema.primaryKeyIndex(), pk) >= 0) {
                    return blk;
                }
            }
        }
        return null;
    }

    /** 加载块：cache 命中 | 冷区读 + 解码 + 缓存（dirty=false，冷区权威）。 */
    private BaseBlock loadBlock(ColumnTable t, long blockId) throws IOException {
        long now = System.nanoTime();
        BaseBlock cached = t.blockCache.get(blockId, now);
        if (cached != null) {
            return cached;
        }
        byte[] raw = t.cold.get(blockIdKey(blockId));
        if (raw == null) {
            return null;
        }
        BaseBlock blk = BaseBlock.deserialize(raw, t.schema);
        t.blockCache.put(blockId, blk, false, now);
        t.blockLoads++;
        maybeEvictBlocks(t, now);
        return blk;
    }

    /** 块缓存 LRU 有界：超过容量即逐出（块恒 clean，无需写回冷区）。 */
    private void maybeEvictBlocks(ColumnTable t, long now) {
        if (t.blockCache.size() > tiered.blockCapacity()) {
            t.blockCache.evict(tiered.blockCapacity(), now, null);
        }
    }

    /** 块内 pk 行序查找（线性，块 ≤ blockRows 行）。 */
    private static int pkOrdinalInBlock(BaseBlock blk, int pkIdx, byte[] pk) {
        for (int i = 0; i < blk.rowCount; i++) {
            if (Arrays.equals(blk.columns[pkIdx][i], pk)) {
                return i;
            }
        }
        return -1;
    }

    /** 块键：4B LE blockId。 */
    private static byte[] blockIdKey(long blockId) {
        return ByteUtil.intToBytes((int) blockId);
    }

    /** 主键字节比较器（与 checkpoint 排序一致）：INT/BIGINT 数值，其余无符号字节序。 */
    private static Comparator<byte[]> pkBytesComparator(Schema schema) {
        DataType type = schema.column(schema.primaryKeyIndex()).type();
        if (type == DataType.INT) {
            return (a, b) -> Integer.compare(ByteUtil.bytesToInt(a), ByteUtil.bytesToInt(b));
        } else if (type == DataType.BIGINT) {
            return (a, b) -> Long.compare(ByteUtil.bytesToLong(a), ByteUtil.bytesToLong(b));
        }
        return BaseBlock::compareUnsigned;
    }

    /**
     * checkpoint 全量重写：物化（冷区全块 - 墓碑 + delta 合并）→ 排序 → 写临时冷区树 →
     * 原子替换（关旧树 → atomicMove）→ 更新元信息 / 清 delta。AOF 截断在 hotCheckpoint 提交点。
     */
    private void materializeAndWriteBlocks(ColumnTable t) throws IOException {
        Schema schema = t.schema;
        Map<PK, Row> all = new LinkedHashMap<>();
        if (t.cold.size() > 0) {
            for (VarBTree.Entry e : t.cold.scanAll()) {
                BaseBlock blk = BaseBlock.deserialize(e.value(), schema);
                for (int o = 0; o < blk.rowCount; o++) {
                    PK pk = new PK(blk.columns[schema.primaryKeyIndex()][o]);
                    if (t.deletedPks.contains(pk)) {
                        continue; // 墓碑：基行已删
                    }
                    all.put(pk, blk.rowAt(schema, o));
                }
            }
        }
        for (Row r : t.delta.values()) {
            all.put(r.pk(), r); // delta 覆盖/新增
        }
        List<Row> rows = new ArrayList<>(all.values());
        Comparator<byte[]> cmp = pkBytesComparator(schema);
        rows.sort((r1, r2) -> cmp.compare(r1.pk().bytes(), r2.pk().bytes()));
        int blockRows = tiered.blockRows;
        int blockCount = (rows.size() + blockRows - 1) / blockRows;
        String name = normalize(t.schema.tableName());
        Path target = coldFile(dbPath, name);
        Path tmp = target.resolveSibling(name + ".cold.tmp");
        Files.deleteIfExists(tmp);
        ColdRegion tmpCold = new ColdRegion(tmp);
        tmpCold.openOrCreate();
        int pkIdx = schema.primaryKeyIndex();
        for (int b = 0; b < blockCount; b++) {
            int from = b * blockRows;
            int to = Math.min(from + blockRows, rows.size());
            int len = to - from;
            byte[][][] cols = new byte[schema.columnCount()][][];
            for (int c = 0; c < cols.length; c++) {
                cols[c] = new byte[len][];
            }
            byte[] pkMin = null;
            byte[] pkMax = null;
            for (int j = 0; j < len; j++) {
                Row r = rows.get(from + j);
                for (int c = 0; c < cols.length; c++) {
                    cols[c][j] = r.get(c);
                }
                byte[] pk = r.get(pkIdx);
                if (j == 0) {
                    pkMin = pk;
                }
                pkMax = pk;
            }
            BaseBlock blk = new BaseBlock(b, cols, pkMin, pkMax);
            tmpCold.put(blockIdKey(b), BaseBlock.serialize(blk, schema));
        }
        tmpCold.flush();
        tmpCold.close();
        // 原子替换（Windows：先关旧树释放句柄）
        t.cold.close();
        FileUtil.atomicMove(tmp, target);
        ColdRegion rebuilt = new ColdRegion(target);
        rebuilt.openOrCreate();
        t.cold = rebuilt;
        // 更新元信息 + 清 delta
        t.blockCount = blockCount;
        t.baseRowCount = rows.size();
        List<ColumnTable.BlockMeta> metas = new ArrayList<>(blockCount);
        for (int b = 0; b < blockCount; b++) {
            int from = b * blockRows;
            int to = Math.min(from + blockRows, rows.size());
            metas.add(new ColumnTable.BlockMeta(b, rows.get(from).pk().bytes(), rows.get(to - 1).pk().bytes()));
        }
        t.blockMetas = metas;
        t.deletedPks.clear();
        t.delta.clear();
        t.deltaOverBase.clear();
        t.blockCache.clear(); // 块 id 复用，内容已变，失效
    }

    /**
     * hot checkpoint（P22 顺序铁律）：
     * <ol>
     *   <li>WAL 全量落盘（AOF/BOTH；SNAPSHOT 无 AOF）；</li>
     *   <li>各热表全量重写冷区（有变更时：物化 + 排序 + 原子替换）；</li>
     *   <li>推进水位（coldWatermark = 当前 LSN）并 saveCatalog（带 tierMeta）；</li>
     *   <li>BOTH：截断 AOF = 提交点（必须晚于冷区覆盖 + 水位推进）。</li>
     * </ol>
     * checkpoint 后不清空热区（块缓存是缓存）。SNAPSHOT 只写回 + 水位 + 目录；AOF 不截断。
     */
    private void hotCheckpoint() throws IOException {
        if (aofEnabled()) {
            forceAllAofs(); // 1. WAL 先落
        }
        forceBinlog(); // #33 B8：WAL 落盘后 binlog 水位前移
        for (ColumnTable t : tables.values()) { // 2. 全量重写冷区（无变更表跳过）
            if (t.cold == null || !t.tierInit) {
                continue;
            }
            if (t.delta.isEmpty() && t.deletedPks.isEmpty() && t.deltaOverBase.isEmpty()) {
                continue; // 自上次 checkpoint 无变更：冷区不变，仅推进水位
            }
            materializeAndWriteBlocks(t);
        }
        for (ColumnTable t : tables.values()) { // 3. 水位推进
            if (t.cold != null && t.tierInit) {
                t.coldWatermark = lsn.get();
            }
        }
        saveCatalog(); // 带 tierMeta 水位
        if (persistence == PersistenceMode.BOTH) { // 4. 截断 = 提交点（晚于冷区覆盖 + 水位推进）
            for (ColumnTable t : tables.values()) {
                if (t.cold != null && t.tierInit) {
                    truncateTableAof(normalize(t.schema.tableName()));
                }
            }
            dirtyTables.clear();
        } else if (persistence == PersistenceMode.SNAPSHOT) {
            dirtyTables.clear();
        }
        LOG.info("col_mem hot checkpoint (watermark={}), tables={}", lsn.get(), tables.size());
    }

    /** 全部热表块缓存逐出（测试钩子 / scheduler 目标）：块恒 clean，无需写回冷区。 */
    synchronized void runTieredWriteback() {
        for (ColumnTable t : tables.values()) {
            if (t.blockCache != null) {
                t.blockCache.evict(tiered.blockCapacity(), System.nanoTime(), null);
            }
        }
    }

    /** scheduler 周期入口（静默包错误）。 */
    private void writebackQuietly() {
        runTieredWriteback();
    }

    // ---- hot 工具 ----

    /** 该表冷区文件路径（per-table VarBTree，与 AOF 同目录）。 */
    private static Path coldFile(Path dbPath, String table) {
        return dbPath.resolve(normalize(table) + ".cold");
    }

    /** 编码目录 tierMeta：watermark/blockCount/baseRowCount/deletedPks/每块 blockId+pkMin+pkMax。 */
    private static byte[] encodeTierMeta(long watermark, long blockCount, long baseRowCount,
                                         Set<PK> deletedPks, List<ColumnTable.BlockMeta> blockMetas) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        putLong(out, watermark);
        putLong(out, blockCount);
        putLong(out, baseRowCount);
        putInt(out, deletedPks.size());
        for (PK pk : deletedPks) {
            putField(out, pk.bytes());
        }
        putInt(out, blockMetas.size());
        for (ColumnTable.BlockMeta m : blockMetas) {
            putInt(out, m.blockId);
            putField(out, m.pkMin);
            putField(out, m.pkMax);
        }
        return out.toByteArray();
    }

    /** 解码目录 tierMeta 到表（字段就地赋值）；数据损坏抛 IOException。 */
    private static void decodeTierMeta(byte[] data, ColumnTable t) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteUtil.DEFAULT_ORDER);
        t.coldWatermark = buf.getLong();
        t.blockCount = buf.getLong();
        t.baseRowCount = buf.getLong();
        int deletedCount = buf.getInt();
        Set<PK> deleted = new HashSet<>();
        for (int i = 0; i < deletedCount; i++) {
            deleted.add(new PK(getField(buf)));
        }
        t.deletedPks = deleted;
        int metaCount = buf.getInt();
        List<ColumnTable.BlockMeta> metas = new ArrayList<>(metaCount);
        for (int i = 0; i < metaCount; i++) {
            int blockId = buf.getInt();
            metas.add(new ColumnTable.BlockMeta(blockId, getField(buf), getField(buf)));
        }
        t.blockMetas = metas;
    }

    /** 从冷区重建块元信息（checkpoint 崩溃自愈）：blockCount/baseRowCount/blockMetas 与树一致。 */
    private static void rebuildBlockMetaFromCold(ColumnTable t) throws IOException {
        Schema schema = t.schema;
        List<ColumnTable.BlockMeta> metas = new ArrayList<>();
        long rows = 0;
        for (VarBTree.Entry e : t.cold.scanAll()) {
            BaseBlock blk = BaseBlock.deserialize(e.value(), schema);
            int blockId = blk.blockId < Integer.MAX_VALUE ? (int) blk.blockId : metas.size();
            metas.add(new ColumnTable.BlockMeta(blockId, blk.pkMin, blk.pkMax));
            rows += blk.rowCount;
        }
        t.blockMetas = metas;
        t.blockCount = metas.size();
        t.baseRowCount = rows;
    }

    /** 清理孤儿冷区 + checkpoint 残留临时文件（catalog 无对应表则删）。 */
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
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dbPath, "*.cold.tmp")) {
            for (Path p : ds) {
                Files.deleteIfExists(p); // checkpoint 崩溃残留
            }
        } catch (IOException e) {
            LOG.warn("cold tmp cleanup failed", e);
        }
    }

    // ---- hot 测试钩子 ----

    /** 测试钩子：某表块磁盘读计数；表未初始化返回 -1。 */
    synchronized long blockLoadCount(String table) {
        ColumnTable t = tables.get(normalize(table));
        return (t == null || t.blockCache == null) ? -1 : t.blockLoads;
    }

    /** 测试钩子：某表块缓存条目数；表未初始化返回 -1。 */
    synchronized int hotSize(String table) {
        ColumnTable t = tables.get(normalize(table));
        return (t == null || t.blockCache == null) ? -1 : t.blockCache.size();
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
        for (ColumnTable t : tables.values()) {
            if (t.cold != null) {
                try {
                    t.cold.flush();
                    t.cold.close();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }
        crashSimulated = true;
    }

    // ---- hot 编码工具 ----

    private static void putInt(ByteArrayOutputStream out, int v) {
        out.write(ByteUtil.intToBytes(v), 0, 4);
    }

    private static void putLong(ByteArrayOutputStream out, long v) {
        out.write(ByteUtil.longToBytes(v), 0, 8);
    }

    private static void putField(ByteArrayOutputStream out, byte[] data) {
        if (data == null) {
            putInt(out, -1);
            return;
        }
        putInt(out, data.length);
        out.write(data, 0, data.length);
    }

    private static byte[] getField(ByteBuffer buf) throws IOException {
        if (buf.remaining() < 4) {
            throw new IOException("corrupt tier meta");
        }
        int len = buf.getInt();
        if (len < 0) {
            return null;
        }
        if (len > buf.remaining()) {
            throw new IOException("corrupt tier meta");
        }
        byte[] v = new byte[len];
        buf.get(v);
        return v;
    }
}
