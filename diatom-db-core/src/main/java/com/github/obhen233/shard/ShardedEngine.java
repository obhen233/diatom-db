package com.github.obhen233.shard;

import com.github.obhen233.backup.BinlogEntry;
import com.github.obhen233.backup.BinlogManager;
import com.github.obhen233.common.Config;
import com.github.obhen233.engine.AlterOp;
import com.github.obhen233.engine.Cursor;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.EngineRegistry;
import com.github.obhen233.engine.Filter;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.SchemaMigration;
import com.github.obhen233.engine.SequenceData;
import com.github.obhen233.engine.SequenceFile;
import com.github.obhen233.engine.SequenceStore;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.StorageEngineFactory;
import com.github.obhen233.engine.row.RowCodec;
import com.github.obhen233.storage.wal.WalEntry;
import com.github.obhen233.type.Schema;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * SQL 透明分片引擎（P18-B）：{@code CREATE TABLE ... SHARD BY <col> SHARDS <n>} 把表按主键
 * 哈希路由到 N 个物理分片（子引擎），单表 SQL 透明（Executor 跑在本引擎上即透明跨分片）。
 * <p>
 * 布局（dbPath）：
 * <ul>
 *   <li>{@code shard<k>/} —— 第 k 个分片子引擎（{@link EngineRegistry#create}，默认 row_disk；
 *       **不注入共享 binlog**——每个逻辑变更只写一条统一 binlog，避免 N 份 DDL 破坏重放；
 *       子引擎各自 per-shard binlog 被忽略，仅作子引擎自身恢复用）；</li>
 *   <li>{@code binlog/} —— 统一 binlog（每个逻辑 DML/DDL 恰好一条，供 CDC/复制消费）；</li>
 *   <li>{@code shard-catalog.bin} —— {@link ShardCatalog} 分片表注册表；</li>
 *   <li>{@code sequences.bin} —— {@link SequenceFile}（SequenceStore，仿 MixStorageEngine）。</li>
 * </ul>
 * 路由：分片表 {@code insert/update/delete/get} 按 {@code ShardRouter.shardOf(pk)} 落到分片；
 * 全表扫描用 {@link ConcatCursor} 拼接全部分片 → 跨分片查询/JOIN/聚合/ORDER BY 经 Executor 算子
 * 透明工作。非分片表（普通 {@code CREATE TABLE}）路由到分片 0。
 */
public final class ShardedEngine implements StorageEngine, SequenceStore {

    /** 引擎名。 */
    public static final String ENGINE_NAME = "sharded";

    /** 分片子引擎名配置键（默认 row_disk）。 */
    public static final String KEY_DEFAULT_SUB_ENGINE = "db.shard.engine";

    /** 物理分片数配置键（默认 4；{@code SHARDS <n>} 须与之相等）。 */
    public static final String KEY_DEFAULT_SHARD_COUNT = "db.shard.count";

    private static final String SHARD_PREFIX = "shard";

    private Path dbPath;
    private Config config;
    private String subEngineName;
    private int shardCount;
    private List<StorageEngine> shards = new ArrayList<>();
    private ShardCatalog catalog;
    private BinlogManager binlog;
    private SequenceFile sequences;
    private boolean open;

    private ShardedEngine() {
    }

    /** 工厂（EngineRegistry 注册用）。 */
    public static StorageEngineFactory factory() {
        return new StorageEngineFactory() {
            @Override
            public String engineName() {
                return ENGINE_NAME;
            }

            @Override
            public StorageEngine create() {
                return new ShardedEngine();
            }
        };
    }

    // ==================== 生命周期 ====================

    @Override
    public void open(EngineContext ctx) throws IOException {
        if (ctx.dbPath() == null) {
            throw new IllegalArgumentException("sharded engine requires a dbPath");
        }
        this.dbPath = ctx.dbPath();
        this.config = ctx.config() != null ? ctx.config() : new Config();
        this.subEngineName = config.getString(KEY_DEFAULT_SUB_ENGINE, "row_disk");
        this.shardCount = config.getInt(KEY_DEFAULT_SHARD_COUNT, 4);
        if (shardCount < 2) {
            throw new IllegalArgumentException("db.shard.count must be >= 2: " + shardCount);
        }
        this.catalog = ShardCatalog.load(dbPath);
        this.binlog = new BinlogManager(dbPath, ctx.scheduler(), this.config); // #33 D6 保留策略
        this.sequences = new SequenceFile(dbPath);
        this.shards = new ArrayList<>(shardCount);
        for (int i = 0; i < shardCount; i++) {
            Path sub = dbPath.resolve(SHARD_PREFIX + i);
            Files.createDirectories(sub);
            // 不注入共享 binlog：子引擎各自 WAL + per-shard binlog 自恢复；统一 binlog 由本引擎维护
            EngineContext subCtx = new EngineContext.Builder().dbPath(sub).config(config).build();
            this.shards.add(EngineRegistry.create(subEngineName, subCtx));
        }
        this.open = true;
    }

    @Override
    public void close() throws IOException {
        IOException first = null;
        // 先关统一 binlog（复制/CDC 消费者停在前），再关分片
        if (binlog != null) {
            try {
                binlog.force();
                binlog.close();
            } catch (IOException e) {
                first = e;
            }
            binlog = null;
        }
        for (StorageEngine e : shards) {
            try {
                e.close();
            } catch (IOException ex) {
                if (first == null) {
                    first = ex;
                }
            }
        }
        shards.clear();
        open = false;
        if (first != null) {
            throw first;
        }
    }

    @Override
    public void flush() throws IOException {
        for (StorageEngine e : shards) {
            e.flush();
        }
        if (binlog != null) {
            binlog.force();
        }
    }

    @Override
    public void checkpoint() throws IOException {
        for (StorageEngine e : shards) {
            e.checkpoint();
        }
        if (binlog != null) {
            binlog.force();
        }
    }

    @Override
    public void restore() throws IOException {
        // 子引擎在 open 时已自恢复（各自 WAL）；此处仅重载分片目录（信任子引擎）
        if (dbPath != null) {
            this.catalog = ShardCatalog.load(dbPath);
        }
    }

    // ==================== 元数据 ====================

    @Override
    public String engineName() {
        return ENGINE_NAME;
    }

    /** 数据目录（Executor 会据此包 MultiDbEngine，分片建表经其委派到根引擎）。 */
    @Override
    public Path dataDirectory() {
        return dbPath;
    }

    @Override
    public String ddl() {
        return "sharded: per-table SHARD BY <pk> SHARDS <n> (" + shardCount + " physical shards)";
    }

    /** 统一 binlog（每个逻辑变更恰好一条）。 */
    @Override
    public BinlogManager binlogManager() {
        return binlog;
    }

    /** 物理分片数（测试/调试）。 */
    public int shardCount() {
        return shardCount;
    }

    /** 分片子引擎名（测试/调试）。 */
    public String subEngineName() {
        return subEngineName;
    }

    /** 分片子引擎（测试/调试）。 */
    public List<StorageEngine> shards() {
        return new ArrayList<>(shards);
    }

    /** 分片目录（测试/调试）。 */
    public ShardCatalog catalog() {
        return catalog;
    }

    // ==================== DDL ====================

    @Override
    public synchronized void createTable(Schema schema) {
        ensureOpen();
        String name = schema.tableName();
        for (StorageEngine e : shards) {
            e.createTable(schema);
        }
        catalog.remove(name); // 确保此前分片登记移除
        logDdl(BinlogEntry.Type.CREATE_TABLE, name,
                BinlogEntry.encodeCreateTablePayload(RowCodec.encodeSchema(schema), null));
    }

    @Override
    public synchronized void createShardedTable(Schema schema, String shardKey, int count) {
        ensureOpen();
        String table = schema.tableName();
        if (count != shardCount) {
            throw new IllegalArgumentException(
                    "SHARDS <n> must equal the engine shard count " + shardCount + ", got " + count);
        }
        String pk = schema.primaryKeyIndex() >= 0 ? schema.column(schema.primaryKeyIndex()).name() : null;
        if (pk == null || !shardKey.equalsIgnoreCase(pk)) {
            throw new IllegalArgumentException(
                    "SHARD BY column must be the primary key, got '" + shardKey + "' (pk=" + pk + ")");
        }
        rejectPartitioned(schema);
        for (StorageEngine e : shards) {
            e.createTable(schema);
        }
        catalog.put(table, shardKey, count);
        logDdl(BinlogEntry.Type.CREATE_TABLE, table,
                BinlogEntry.encodeCreateTablePayload(RowCodec.encodeSchema(schema), null));
    }

    @Override
    public synchronized void dropTable(String table) {
        ensureOpen();
        for (StorageEngine e : shards) {
            e.dropTable(table);
        }
        catalog.remove(table);
        logDdl(BinlogEntry.Type.DROP_TABLE, table, null);
    }

    @Override
    public synchronized void truncate(String table) {
        ensureOpen();
        for (StorageEngine e : shards) {
            e.truncate(table);
        }
        logDdl(BinlogEntry.Type.TRUNCATE, table, null);
    }

    @Override
    public synchronized void renameTable(String oldName, String newName) {
        ensureOpen();
        for (StorageEngine e : shards) {
            e.renameTable(oldName, newName);
        }
        ShardTableDef def = catalog.get(oldName);
        if (def != null) {
            catalog.remove(oldName);
            catalog.put(newName, def.shardKey(), def.count());
        }
        logDdl(BinlogEntry.Type.RENAME_TABLE, oldName, newName.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public boolean supportsAlterTable() {
        return true; // 委托所有分片；子引擎不支持时运行期抛 UnsupportedOperationException
    }

    @Override
    public synchronized void alterTable(String table, List<AlterOp> ops) {
        ensureOpen();
        Schema oldSchema = shards.get(0).schema(table);
        for (StorageEngine e : shards) {
            e.alterTable(table, ops);
        }
        Schema newSchema = SchemaMigration.applyOps(oldSchema, ops);
        try {
            binlog.log(BinlogEntry.Type.ALTER_TABLE, table,
                    RowCodec.encodeAlterOps(ops),
                    RowCodec.encodeSchema(newSchema), RowCodec.encodeSchema(oldSchema));
            binlog.force();
        } catch (IOException e) {
            throw new UncheckedIOException("binlog ALTER_TABLE failed", e);
        }
    }

    @Override
    public synchronized void createIndex(String table, String indexName, String column) throws IOException {
        ensureOpen();
        for (StorageEngine e : shards) {
            e.createIndex(table, indexName, column);
        }
        binlog.log(BinlogEntry.Type.CREATE_INDEX, table, null,
                RowCodec.encodeIndexDef(indexName, column), null);
        binlog.force();
    }

    @Override
    public synchronized void dropIndex(String table, String indexName) throws IOException {
        ensureOpen();
        for (StorageEngine e : shards) {
            e.dropIndex(table, indexName);
        }
        binlog.log(BinlogEntry.Type.DROP_INDEX, table, null,
                indexName.getBytes(StandardCharsets.UTF_8), null);
        binlog.force();
    }

    @Override
    public Schema schema(String table) {
        return shards.get(0).schema(table);
    }

    @Override
    public List<String> tableNames() {
        return shards.get(0).tableNames();
    }

    // ==================== DML（分片表按主键哈希路由，非分片表 → 分片 0） ====================

    @Override
    public void insert(String table, Row row) throws IOException {
        ensureOpen();
        int shard = targetShard(table, row.pk());
        shards.get(shard).insert(table, row);
        binlog.log(BinlogEntry.Type.INSERT, table, row.pk().bytes(),
                RowCodec.encodeRow(row), null);
        binlog.force();
    }

    @Override
    public void update(String table, PK pk, Row row) throws IOException {
        ensureOpen();
        int shard = targetShard(table, pk);
        StorageEngine e = shards.get(shard);
        Row old = e.get(table, pk);
        e.update(table, pk, row);
        if (old != null) {
            binlog.log(BinlogEntry.Type.UPDATE, table, pk.bytes(),
                    RowCodec.encodeRow(row), RowCodec.encodeRow(old));
            binlog.force();
        }
    }

    @Override
    public void delete(String table, PK pk) throws IOException {
        ensureOpen();
        int shard = targetShard(table, pk);
        StorageEngine e = shards.get(shard);
        Row old = e.get(table, pk);
        e.delete(table, pk);
        if (old != null) {
            binlog.log(BinlogEntry.Type.DELETE, table, pk.bytes(),
                    null, RowCodec.encodeRow(old));
            binlog.force();
        }
    }

    @Override
    public Row get(String table, PK pk) {
        return shards.get(targetShard(table, pk)).get(table, pk);
    }

    @Override
    public Cursor scan(String table, Filter filter) {
        if (catalog.isSharded(table)) {
            List<Cursor> cursors = new ArrayList<>(shardCount);
            for (StorageEngine e : shards) {
                cursors.add(e.scan(table, filter));
            }
            return new ConcatCursor(cursors);
        }
        return shards.get(0).scan(table, filter);
    }

    @Override
    public Cursor scan(String table, List<String> columns, Filter filter) {
        if (catalog.isSharded(table)) {
            List<Cursor> cursors = new ArrayList<>(shardCount);
            for (StorageEngine e : shards) {
                cursors.add(e.scan(table, columns, filter));
            }
            return new ConcatCursor(cursors);
        }
        return shards.get(0).scan(table, columns, filter);
    }

    // ==================== 事务/版本 ====================

    @Override
    public long currentVersion() {
        return binlog == null ? 0 : binlog.position();
    }

    @Override
    public void applyWal(WalEntry entry) {
        // 无统一 WAL；分片子引擎各自在 open/restore 时自恢复
    }

    // ==================== 统计 ====================

    @Override
    public long rowCount(String table) {
        if (catalog.isSharded(table)) {
            long sum = 0;
            for (StorageEngine e : shards) {
                sum += e.rowCount(table);
            }
            return sum;
        }
        return shards.get(0).rowCount(table);
    }

    @Override
    public long dataSize(String table) {
        if (catalog.isSharded(table)) {
            long sum = 0;
            for (StorageEngine e : shards) {
                sum += e.dataSize(table);
            }
            return sum;
        }
        return shards.get(0).dataSize(table);
    }

    // ==================== 序列（SequenceStore，独立 sequences.bin） ====================

    @Override
    public Map<String, SequenceData> loadSequences() {
        return sequences.loadSequences();
    }

    @Override
    public void persistSequence(SequenceData data) {
        sequences.persistSequence(data);
    }

    @Override
    public void removeSequence(String name) {
        sequences.removeSequence(name);
    }

    // ==================== 内部 ====================

    private int targetShard(String table, PK pk) {
        ShardTableDef def = catalog.get(table);
        return def == null ? 0 : ShardRouter.shardOf(pk.bytes(), def.count());
    }

    private void logDdl(BinlogEntry.Type type, String table, byte[] value) {
        try {
            binlog.log(type, table, null, value, null);
            binlog.force();
        } catch (IOException e) {
            throw new UncheckedIOException("binlog DDL " + type + " failed", e);
        }
    }

    private void ensureOpen() {
        if (!open) {
            throw new IllegalStateException("sharded engine not open");
        }
    }

    /** 便捷工厂：构造 + open（供 Shell / DatabaseServer / 测试使用）。 */
    public static ShardedEngine create(EngineContext ctx) throws IOException {
        ShardedEngine e = new ShardedEngine();
        e.open(ctx);
        return e;
    }
}
