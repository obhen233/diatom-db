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
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.StorageEngineFactory;
import com.github.obhen233.engine.row.AofLog;
import com.github.obhen233.engine.row.RowCodec;
import com.github.obhen233.storage.wal.WalEntry;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * col_disk 引擎：磁盘列式存储引擎（对齐 db.md §4-§10），Base Block + Delta + Compaction +
 * Delete Bitmap + Manifest。
 * <p>
 * 存储布局（于 dbPath）：
 * <ul>
 *   <li>{@code col-disk-catalog.bin}：Manifest/目录（schema + 活动块清单 + 已删除主键集 +
 *       checkpoint LSN），原子重写；</li>
 *   <li>{@code blocks/<blockId>.blk}：不可变 Base Block（列压缩 + 主键 Zone Map）；</li>
 *   <li>{@code col-disk.wal}：追加 WAL（{@link AofLog}），崩溃恢复重放 checkpoint 之后记录。</li>
 * </ul>
 * 写入经 Delta MemTable 立即可见；查询 MergeReader 合并 Base + Delta（同 pk 以 PkIndex
 * 最新版本为准）。UPDATE 写新版本块，DELETE 记 Delete Bitmap；checkpoint 刷 delta 成块、
 * 重写 Manifest；Compaction 把存活行合并进更少块并清理旧版本。
 */
public final class ColumnDiskEngine implements StorageEngine {

    /** 引擎名（db.md 约定 "col_disk"）。 */
    public static final String ENGINE_NAME = "col_disk";
    /** WAL 文件名。 */
    public static final String WAL_FILE = "col-disk.wal";
    /** Base Block 最大行数配置键（默认 1024）。 */
    public static final String KEY_BLOCK_MAX_ROWS = "col.block.max.rows";
    /** 触发自动 Compaction 的块数阈值配置键（默认 4）。 */
    public static final String KEY_COMPACT_BLOCKS = "col.compact.blocks";
    /** 自动 checkpoint 突变阈值配置键（默认 0 = 关闭）。 */
    public static final String KEY_CHECKPOINT_MUTATIONS = "checkpoint.mutations";
    /** #28 D5 快吞：自动提交 DML 批 fsync 阈值配置键（每 N 条 DML 才 force 一次 WAL+binlog；1=逐条 force）。 */
    public static final String KEY_INGEST_FSYNC_COUNT = "ingest.fsync.count";

    private static final Logger LOG = Log.get(ColumnDiskEngine.class);

    private final ConcurrentHashMap<String, ColumnDiskTable> tables = new ConcurrentHashMap<>();
    private final AtomicLong lsn = new AtomicLong();

    private EngineContext ctx;
    private Path dbPath;
    private AofLog aof;
    private long nextBlockId;
    private long checkpointLsn;
    private int blockMaxRows = 1024;
    private int compactBlocks = 4;
    private long checkpointMutations;
    private long mutationsSinceCheckpoint;

    // ---- #28 D5 快吞：自动提交 DML 批量 fsync（ingest.fsync.count） ----
    /** 已追加未 force 的自动提交 DML 计数；达阈值或 flush/checkpoint/close 时清零并 force。 */
    private int ingestFsyncCount = 1;
    private int pendingForces;

    // ---- P20 binlog（提交后变更流） ----
    private BinlogManager binlog;
    /** binlog 是否本引擎自建（ctx 未提供共享实例时 true；mix 由协调器提供并关闭）。 */
    private boolean binlogOwned;

    ColumnDiskEngine() {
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
                return new ColumnDiskEngine();
            }
        };
    }

    // ==================== 元数据 ====================

    @Override
    public String engineName() {
        return ENGINE_NAME;
    }

    /** 数据目录（P26 事件持久化）：本引擎 catalog/blocks 所在 dbPath。 */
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
        return "CREATE TABLE t (...) ENGINE=col_disk /* disk column store: Base+Delta+Compaction, column compression + Zone Map */";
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
        this.blockMaxRows = (int) config.getLong(KEY_BLOCK_MAX_ROWS, blockMaxRows);
        this.compactBlocks = (int) config.getLong(KEY_COMPACT_BLOCKS, compactBlocks);
        this.checkpointMutations = config.getLong(KEY_CHECKPOINT_MUTATIONS, 0L);
        this.ingestFsyncCount = Math.max(1, config.getInt(KEY_INGEST_FSYNC_COUNT, 1));
        this.pendingForces = 0;
        FileUtil.ensureDir(dbPath);
        FileUtil.ensureDir(ColumnCatalog.blocksDir(dbPath)); // 块文件目录（dbPath/blocks）
        // P20 binlog：ctx 未提供共享实例（mix 场景）则本引擎自建于 dbPath/binlog/
        this.binlog = ctx.binlogManager();
        this.binlogOwned = binlog == null;
        if (binlog == null) {
            binlog = new BinlogManager(dbPath, ctx.scheduler(), ctx.config());
        }
        restore();
    }

    @Override
    public synchronized void restore() throws IOException {
        long maxLsn = 0;
        ColumnCatalog.Data data = ColumnCatalog.load(dbPath);
        if (data != null) {
            this.checkpointLsn = data.checkpointLsn;
            this.nextBlockId = data.nextBlockId;
            for (ColumnCatalog.TableMeta m : data.tables.values()) {
                ColumnDiskTable t = new ColumnDiskTable(m.schema);
                for (ColumnCatalog.BlockMeta bm : m.blocks) {
                    Path file = ColumnCatalog.blockFile(dbPath, bm.blockId);
                    if (!java.nio.file.Files.exists(file)) {
                        throw new IOException("missing column block file: " + file);
                    }
                    t.blocks.add(BaseBlock.readFile(file, m.schema));
                }
                t.deletedPks.addAll(m.deletedPks);
                tables.put(normalize(m.schema.tableName()), t);
            }
            rebuildIndexesFromCatalog();
            LOG.info("col_disk restore from catalog: {} tables, checkpointLsn={}", tables.size(), checkpointLsn);
        }

        List<WalEntry> entries = AofLog.readAll(dbPath.resolve(WAL_FILE), 0);
        for (WalEntry e : entries) {
            maxLsn = Math.max(maxLsn, e.lsn());
            if (e.lsn() > checkpointLsn) {
                applyWal(e);
            }
        }
        // #28 P6：checkpoint 会截断 AOF → 截断后新记录 lsn 从 1 重编号，重启若 maxLsn<checkpointLsn
        // 会把新记录误判为已检查点而跳过（数据丢失）。必须把水位提到 checkpointLsn 之上再继续编号。
        lsn.set(Math.max(checkpointLsn, maxLsn));
        aof = new AofLog(dbPath.resolve(WAL_FILE), true);
        LOG.info("col_disk restore done: {} tables, {} wal records (tail applied), lsn={}",
                tables.size(), entries.size(), lsn.get());
    }

    /** 从目录重建 PkIndex（最新块优先）+ 应用已删除主键。 */
    private void rebuildIndexesFromCatalog() {
        for (ColumnDiskTable t : tables.values()) {
            t.pkIndex.clear();
            for (int bi = t.blocks.size() - 1; bi >= 0; bi--) {
                BaseBlock b = t.blocks.get(bi);
                for (int o = 0; o < b.rowCount; o++) {
                    byte[] pkBytes = b.pkAt(o);
                    if (pkBytes == null) {
                        continue;
                    }
                    PK pk = new PK(pkBytes);
                    if (t.pkIndex.get(pk) == null) {
                        t.pkIndex.put(pk, bi, o);
                    }
                }
            }
            for (PK pk : new ArrayList<>(t.deletedPks)) {
                t.pkIndex.remove(pk);
            }
        }
    }

    @Override
    public synchronized void flush() throws IOException {
        if (aof == null) {
            throw new IllegalStateException("engine not open");
        }
        forceNow(); // #28 D5 快吞：强制 WAL+binlog 落盘并清零批计数
    }

    @Override
    public synchronized void checkpoint() throws IOException {
        if (aof == null) {
            throw new IllegalStateException("engine not open");
        }
        forceNow();                // 1. WAL+binlog 全量落盘（含待批记录）并清零批计数
        List<BaseBlock> stale = new ArrayList<>();
        for (ColumnDiskTable t : tables.values()) {
            flushDelta(t);        // 2. delta → 新块
        }
        if (compactBlocks > 0 && anyTableOverflow()) {
            for (ColumnDiskTable t : tables.values()) {
                if (t.blocks.size() > compactBlocks) {
                    stale.addAll(compactTable(t));
                }
            }
        }
        checkpointLsn = lsn.get(); // 3. 记录检查点 LSN（此前状态全部捕获于块+Delete Bitmap）
        writeCatalog();            // 4. 原子重写 Manifest（新水位先持久化）
        aof.truncate();            // 5. #28 P6：目录已记录新水位，安全截断 WAL（restore 按 lsn>checkpointLsn 剪枝）
        deleteBlocks(stale);       // 6. catalog 已指向新块，安全删除旧块
        mutationsSinceCheckpoint = 0;
        LOG.info("col_disk checkpoint: checkpointLsn={}, tables={}", checkpointLsn, tables.size());
    }

    private boolean anyTableOverflow() {
        for (ColumnDiskTable t : tables.values()) {
            if (t.blocks.size() > compactBlocks) {
                return true;
            }
        }
        return false;
    }

    private void writeCatalog() throws IOException {
        Map<String, ColumnCatalog.TableMeta> metas = new java.util.LinkedHashMap<>();
        for (ColumnDiskTable t : tables.values()) {
            ColumnCatalog.TableMeta m = new ColumnCatalog.TableMeta(t.schema);
            for (BaseBlock b : t.blocks) {
                m.blocks.add(new ColumnCatalog.BlockMeta(b.blockId, b.rowCount, b.pkMin, b.pkMax));
            }
            m.deletedPks.addAll(t.deletedPks);
            metas.put(normalize(t.schema.tableName()), m);
        }
        ColumnCatalog.save(dbPath, metas, checkpointLsn, nextBlockId);
    }

    @Override
    public synchronized void close() throws IOException {
        if (aof != null) {
            forceNow(); // #28 D5 快吞：强制 WAL+binlog 落盘并清零批计数
            aof.close();
            aof = null;
        }
        // 自建的 binlog 随引擎关闭；mix 共享实例由协调器统一关闭
        if (binlogOwned && binlog != null) {
            binlog.close();
            binlog = null;
        }
    }

    // ==================== DDL ====================

    @Override
    public synchronized void createTable(Schema schema) {
        ensureOpen();
        rejectPartitioned(schema); // P26：MVP 仅 row_mem 支持分区表
        if (!schema.hasPrimaryKey()) {
            throw new IllegalArgumentException("col_disk requires a primary key: " + schema.tableName());
        }
        String name = normalize(schema.tableName());
        ColumnDiskTable prev = tables.putIfAbsent(name, new ColumnDiskTable(schema));
        if (prev != null) {
            throw new IllegalStateException("table already exists: " + schema.tableName());
        }
        appendQuietly(WalEntry.createTable(nextLsn(), name, RowCodec.encodeSchema(schema)));
        binlogLog(BinlogEntry.Type.CREATE_TABLE, name, null,
                BinlogEntry.encodeCreateTablePayload(RowCodec.encodeSchema(schema), engineName()), null);
        maybeAutoCheckpoint();
    }

    @Override
    public synchronized void dropTable(String table) {
        ensureOpen();
        String name = normalize(table);
        ColumnDiskTable t = tables.remove(name);
        if (t == null) {
            throw new IllegalStateException("no such table: " + table);
        }
        // 1. 目录原子移除该表，restore 不再引用其块（避免"missing column block file"打不开）
        try {
            writeCatalog();
        } catch (IOException e) {
            throw new RuntimeException("catalog write failed on drop", e);
        }
        // 2. 再删块文件（catalog 已不引用，孤儿文件无害）
        for (BaseBlock b : t.blocks) {
            try {
                FileUtil.deleteIfExists(ColumnCatalog.blockFile(dbPath, b.blockId));
            } catch (IOException ex) {
                throw new RuntimeException("delete block file failed", ex);
            }
        }
        appendQuietly(WalEntry.dropTable(nextLsn(), name));
        binlogLog(BinlogEntry.Type.DROP_TABLE, name, null, null, null);
        maybeAutoCheckpoint();
    }

    @Override
    public Schema schema(String table) {
        ColumnDiskTable t = tables.get(normalize(table));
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
        ColumnDiskTable t = requireTable(table);
        validateRow(t, row);
        PK pk = row.pk();
        if (t.delta.contains(pk) || t.pkIndex.contains(pk)) {
            throw new IllegalArgumentException("duplicate primary key: " + pk);
        }
        t.delta.put(pk, row);
        t.deletedPks.remove(pk); // 重插：撤销此前删除标记
        append(WalEntry.insert(nextLsn(), t.schema.tableName(), pk.bytes(), RowCodec.encodeRow(row)));
        if (binlog != null) {
            binlog.log(BinlogEntry.Type.INSERT, t.schema.tableName(), pk.bytes(), RowCodec.encodeRow(row), null);
        }
        maybeForcePending(); // #28 D5 快吞：达 ingest.fsync.count 阈值才 force WAL+binlog
        maybeAutoCheckpoint();
    }

    @Override
    public synchronized void update(String table, PK pk, Row row) throws IOException {
        ensureOpen();
        ColumnDiskTable t = requireTable(table);
        validateRow(t, row);
        if (!t.delta.contains(pk) && !t.pkIndex.contains(pk)) {
            throw new IllegalArgumentException("no such primary key: " + pk);
        }
        Row oldRow = get(table, pk); // 提交前镜像（binlog undo / 闪回用）
        t.delta.put(pk, row);
        t.deletedPks.remove(pk);
        append(WalEntry.update(nextLsn(), t.schema.tableName(), pk.bytes(), RowCodec.encodeRow(row)));
        if (binlog != null) {
            binlog.log(BinlogEntry.Type.UPDATE, t.schema.tableName(), pk.bytes(),
                    RowCodec.encodeRow(row), RowCodec.encodeRow(oldRow));
        }
        maybeForcePending(); // #28 D5 快吞：达 ingest.fsync.count 阈值才 force WAL+binlog
        maybeAutoCheckpoint();
    }

    @Override
    public synchronized void delete(String table, PK pk) throws IOException {
        ensureOpen();
        ColumnDiskTable t = requireTable(table);
        Row oldRow = get(table, pk); // 提交前镜像（binlog undo / 闪回用）
        boolean inDelta = t.delta.remove(pk) != null;
        PkIndex.PkLoc loc = t.pkIndex.remove(pk);
        if (!inDelta && loc == null && !t.deletedPks.contains(pk)) {
            throw new IllegalArgumentException("no such primary key: " + pk);
        }
        if (loc != null) {
            t.deletedPks.add(pk); // 基行删除 → 记 Delete Bitmap（持久化）
        }
        append(WalEntry.delete(nextLsn(), t.schema.tableName(), pk.bytes()));
        if (binlog != null && oldRow != null) {
            binlog.log(BinlogEntry.Type.DELETE, t.schema.tableName(), pk.bytes(), null, RowCodec.encodeRow(oldRow));
        }
        maybeForcePending(); // #28 D5 快吞：达 ingest.fsync.count 阈值才 force WAL+binlog
        maybeAutoCheckpoint();
    }

    @Override
    public synchronized Row get(String table, PK pk) {
        ColumnDiskTable t = tables.get(normalize(table));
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
        PkIndex.PkLoc loc = t.pkIndex.get(pk);
        if (loc == null) {
            return null;
        }
        return t.blocks.get(loc.blockIdx).rowAt(t.schema, loc.ordinal);
    }

    @Override
    public synchronized Cursor scan(String table, Filter filter) {
        return scan(table, null, filter);
    }

    @Override
    public synchronized Cursor scan(String table, List<String> columns, Filter filter) {
        ColumnDiskTable t = tables.get(normalize(table));
        if (t == null) {
            return Cursor.empty();
        }
        List<Row> rows = t.materializeRows();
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
        switch (e.type()) {
            case CREATE_TABLE:
                if (!tables.containsKey(normalize(e.table()))) {
                    Schema schema = RowCodec.decodeSchema(e.value());
                    tables.put(normalize(e.table()), new ColumnDiskTable(schema));
                }
                break;
            case DROP_TABLE:
                tables.remove(normalize(e.table()));
                break;
            case INSERT:
            case UPDATE:
                ColumnDiskTable ts = tables.get(normalize(e.table()));
                if (ts != null) {
                    Row r = RowCodec.decodeRow(e.value());
                    ts.delta.put(r.pk(), r);
                    ts.deletedPks.remove(r.pk());
                }
                break;
            case DELETE:
                ColumnDiskTable td = tables.get(normalize(e.table()));
                if (td != null) {
                    PK pk = new PK(e.key());
                    td.delta.remove(pk);
                    PkIndex.PkLoc loc = td.pkIndex.remove(pk);
                    if (loc != null) {
                        td.deletedPks.add(pk);
                    }
                }
                break;
            default: // BEGIN/COMMIT/ABORT/索引：col_disk 单语句即原子，忽略
                break;
        }
    }

    // ==================== 统计信息 ====================

    @Override
    public synchronized long rowCount(String table) {
        ColumnDiskTable t = tables.get(normalize(table));
        return t == null ? 0 : t.rowCount();
    }

    @Override
    public synchronized long dataSize(String table) {
        ColumnDiskTable t = tables.get(normalize(table));
        if (t == null) {
            return 0;
        }
        long total = 0;
        for (BaseBlock b : t.blocks) {
            for (byte[][] col : b.columns) {
                for (byte[] v : col) {
                    if (v != null) {
                        total += v.length;
                    }
                }
            }
        }
        for (Row r : t.delta.values()) {
            total += RowCodec.encodeRow(r).length;
        }
        return total;
    }

    /** 测试钩子：指定表状态（同包测试检查块/索引）。 */
    ColumnDiskTable tableState(String table) {
        return tables.get(normalize(table));
    }

    // ==================== Compaction ====================

    /** 手动合并：把表全部存活行重写为更少块（旧版本被清理）。 */
    public synchronized void compact(String table) {
        ColumnDiskTable t = requireTable(table);
        List<BaseBlock> stale = compactTable(t);
        try {
            writeCatalog(); // 目录先指向新块
        } catch (IOException e) {
            throw new RuntimeException("catalog write failed after compact", e);
        }
        deleteBlocks(stale); // 再删旧块（catalog 已不引用，孤儿文件无害）
    }

    /**
     * 把表全部存活行重写为新块。返回旧块列表（由调用方在 catalog 更新后删除），
     * 避免「旧块已删、catalog 仍引用」的恢复失败窗口。
     */
    private List<BaseBlock> compactTable(ColumnDiskTable t) {
        List<Row> live = t.collectLiveRows();
        List<BaseBlock> oldBlocks = new ArrayList<>(t.blocks);
        t.blocks.clear();
        t.pkIndex.clear();
        t.deletedPks.clear();
        writeBlocks(t, live);
        LOG.info("col_disk compact: table={} liveRows={} newBlocks={}",
                t.schema.tableName(), live.size(), t.blocks.size());
        return oldBlocks;
    }

    private void deleteBlocks(List<BaseBlock> blocks) {
        for (BaseBlock b : blocks) {
            try {
                FileUtil.deleteIfExists(ColumnCatalog.blockFile(dbPath, b.blockId));
            } catch (IOException e) {
                throw new RuntimeException("delete block file failed", e);
            }
        }
    }

    // ==================== 内部工具 ====================

    /** 把 delta 刷成新 Base Block，并更新 PkIndex。 */
    private void flushDelta(ColumnDiskTable t) {
        if (t.delta.size() == 0) {
            return;
        }
        List<Row> rows = t.delta.snapshotRows();
        writeBlocks(t, rows); // 全部落盘成功后才更新内存态
        t.delta.clear();      // 成功后才清 delta，避免写盘失败丢数据
    }

    /**
     * 把行列表写入块（按 blockMaxRows 分块）。全部块文件落盘成功后才提交到
     * {@code t.blocks}/{@code t.pkIndex}；中途失败时内存态保持不变（已写文件为孤儿，无害）。
     */
    private void writeBlocks(ColumnDiskTable t, List<Row> rows) {
        int n = t.schema.columnCount();
        int idx = 0;
        List<BaseBlock> newBlocks = new ArrayList<>();
        List<Row[]> rowsPerBlock = new ArrayList<>();
        while (idx < rows.size()) {
            int chunk = Math.min(blockMaxRows, rows.size() - idx);
            byte[][][] cols = new byte[n][chunk][];
            for (int i = 0; i < n; i++) {
                for (int j = 0; j < chunk; j++) {
                    cols[i][j] = rows.get(idx + j).get(i);
                }
            }
            byte[] pkMin = null;
            byte[] pkMax = null;
            byte[][] pkCol = cols[t.schema.primaryKeyIndex()];
            // Zone Map：数值主键（INT/BIGINT，小端编码）按数值序求 min/max；
            // 其它主键按无符号字节序（字符串等）。
            DataType pkType = t.schema.column(t.schema.primaryKeyIndex()).type();
            for (byte[] v : pkCol) {
                if (v == null) {
                    continue;
                }
                if (pkType == DataType.INT || pkType == DataType.BIGINT) {
                    long num = pkType == DataType.INT ? ByteUtil.bytesToInt(v) : ByteUtil.bytesToLong(v);
                    if (pkMin == null || num < (pkType == DataType.INT ? ByteUtil.bytesToInt(pkMin) : ByteUtil.bytesToLong(pkMin))) {
                        pkMin = v;
                    }
                    if (pkMax == null || num > (pkType == DataType.INT ? ByteUtil.bytesToInt(pkMax) : ByteUtil.bytesToLong(pkMax))) {
                        pkMax = v;
                    }
                } else {
                    if (pkMin == null || BaseBlock.compareUnsigned(v, pkMin) < 0) {
                        pkMin = v;
                    }
                    if (pkMax == null || BaseBlock.compareUnsigned(v, pkMax) > 0) {
                        pkMax = v;
                    }
                }
            }
            long id = nextBlockId++;
            BaseBlock b = new BaseBlock(id, cols, pkMin, pkMax);
            try {
                BaseBlock.writeFile(ColumnCatalog.blockFile(dbPath, id), b, t.schema);
            } catch (IOException e) {
                throw new RuntimeException("write block file failed", e);
            }
            newBlocks.add(b);
            rowsPerBlock.add(rows.subList(idx, idx + chunk).toArray(new Row[0]));
            idx += chunk;
        }
        // 全部落盘成功 → 提交到内存态
        for (int k = 0; k < newBlocks.size(); k++) {
            t.blocks.add(newBlocks.get(k));
            int blockIdx = t.blocks.size() - 1;
            Row[] chunkRows = rowsPerBlock.get(k);
            for (int j = 0; j < chunkRows.length; j++) {
                t.pkIndex.put(chunkRows[j].pk(), blockIdx, j);
            }
        }
    }

    private long nextLsn() {
        return lsn.incrementAndGet();
    }

    private void ensureOpen() {
        if (aof == null) {
            throw new IllegalStateException("engine not open");
        }
    }

    private void append(WalEntry e) throws IOException {
        aof.append(e);
    }

    private void appendQuietly(WalEntry e) {
        try {
            aof.append(e);
        } catch (IOException ex) {
            throw new RuntimeException("WAL append failed", ex);
        }
    }

    /**
     * #28 D5 快吞：自动提交 DML 批 fsync。累积计数，达 {@code ingest.fsync.count} 阈值才
     * force WAL + binlog（WAL 先于 binlog），清零计数。批内崩溃时 WAL/binlog 一致丢失
     * （未落盘的记录不会出现在任一文件），无 gap/phantom。
     */
    private void maybeForcePending() throws IOException {
        if (++pendingForces >= ingestFsyncCount) {
            pendingForces = 0;
            aof.force();
            if (binlog != null) {
                binlog.force();
            }
        }
    }

    /** #28 D5 快吞：强制 WAL+binlog 落盘并清零批计数（flush/checkpoint/close 等提交点）。 */
    private void forceNow() throws IOException {
        pendingForces = 0;
        aof.force();
        if (binlog != null) {
            binlog.force();
        }
    }

    /** binlog 落一条记录并 force（DDL void 方法用；失败包 RuntimeException 对齐 appendQuietly）。 */
    private void binlogLog(BinlogEntry.Type type, String table, byte[] key, byte[] value, byte[] undo) {
        if (binlog == null) {
            return;
        }
        try {
            aof.force(); // WAL 先落盘，binlog 才确认（WAL-first）
            binlog.log(type, table, key, value, undo);
            binlog.force();
            pendingForces = 0; // 已强制含待批记录，清零批计数
        } catch (IOException e) {
            throw new RuntimeException("binlog append failed", e);
        }
    }

    private void maybeAutoCheckpoint() {
        if (checkpointMutations > 0 && ++mutationsSinceCheckpoint >= checkpointMutations) {
            try {
                checkpoint();
            } catch (IOException e) {
                LOG.warn("auto checkpoint failed", e);
            }
        }
    }

    private static String normalize(String table) {
        return table == null ? null : table.toLowerCase(Locale.ROOT);
    }

    private ColumnDiskTable requireTable(String table) {
        ColumnDiskTable t = tables.get(normalize(table));
        if (t == null) {
            throw new IllegalArgumentException("no such table: " + table);
        }
        return t;
    }

    private static void validateRow(ColumnDiskTable t, Row row) {
        if (row.size() != t.schema.columnCount()) {
            throw new IllegalArgumentException("row column count " + row.size()
                    + " != schema " + t.schema.columnCount() + " for table " + t.schema.tableName());
        }
    }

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
