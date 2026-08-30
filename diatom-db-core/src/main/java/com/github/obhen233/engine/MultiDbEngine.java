package com.github.obhen233.engine;

import com.github.obhen233.catalog.Database;
import com.github.obhen233.catalog.DatabaseCatalog;
import com.github.obhen233.config.DbManager;
import com.github.obhen233.config.DbMode;
import com.github.obhen233.exec.SqlExecException;
import com.github.obhen233.sql.NameUtil;
import com.github.obhen233.storage.wal.WalEntry;
import com.github.obhen233.type.Schema;
import com.github.obhen233.type.errorcode.ErrorCode;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 多库路由引擎（P28）：把 {@code db.table} 限定名路由到命名库子引擎，裸表名路由到默认库
 * （根引擎）。本身不是真实引擎——只是 {@link StorageEngine} 的协调器，按库懒打开子引擎
 * （{@code rootPath/<db>/} 子目录），库不存在抛 {@link ErrorCode#DATABASE_NOT_FOUND}。
 * <p>
 * 模式约束按库生效：子引擎经 {@link DbManager#create} 按其库 mode/defaultEngine 创建，
 * 单引擎库内建异模式表由其 {@code validateEngineName} 拒绝。
 * <p>
 * 会话当前库（{@code USE}）不在此层——Executor 按连接会话把裸名限定为 {@code db.} 前缀后
 * 再传入，本层只负责路由。
 */
public final class MultiDbEngine implements StorageEngine, SequenceStore, EngineCapability {

    private final StorageEngine root;
    private final SequenceStore rootStore; // 根引擎的序列存储（可为 null = 不落盘）
    private final DatabaseCatalog catalog;
    private final Map<String, StorageEngine> subEngines = new ConcurrentHashMap<>();

    public MultiDbEngine(StorageEngine root, Path rootPath) {
        if (root == null) {
            throw new IllegalArgumentException("root engine must be non-null");
        }
        this.root = root;
        this.rootStore = root instanceof SequenceStore ? (SequenceStore) root : null;
        this.catalog = DatabaseCatalog.load(rootPath);
    }

    /** 库目录（供 Executor 的 CREATE/DROP DATABASE / SHOW DATABASES / 信息模式使用）。 */
    public DatabaseCatalog catalog() {
        return catalog;
    }

    /** 默认库（根）引擎。 */
    public StorageEngine rootEngine() {
        return root;
    }

    /** 按库名取子引擎（懒打开）；未建库抛 {@link ErrorCode#DATABASE_NOT_FOUND}。 */
    public StorageEngine engineFor(String db) {
        if (db == null || db.isEmpty()) {
            return root;
        }
        StorageEngine e = subEngines.get(db);
        if (e == null) {
            synchronized (this) {
                e = subEngines.get(db);
                if (e == null) {
                    Database d = catalog.get(db);
                    if (d == null) {
                        throw new SqlExecException(ErrorCode.DATABASE_NOT_FOUND,
                                "unknown database: " + db);
                    }
                    e = openEngine(d);
                    subEngines.put(db, e);
                }
            }
        }
        return e;
    }

    /** 是否已打开某命名库引擎（供 DROP DATABASE 探测）。 */
    public boolean isOpen(String db) {
        return subEngines.containsKey(db);
    }

    /** 关闭并移除某命名库引擎（DROP DATABASE 前调用；库未打开时无操作）。 */
    public void closeDatabase(String db) {
        StorageEngine e = subEngines.remove(db);
        if (e != null) {
            try {
                e.close();
            } catch (IOException ioe) {
                throw new SqlExecException(ErrorCode.STORAGE_ERROR,
                        "failed to close database '" + db + "': " + ioe.getMessage());
            }
        }
    }

    /** 按库元数据创建并打开子引擎（{@code DbManager.create} 内部完成 open+restore）。 */
    private StorageEngine openEngine(Database d) {
        Path subPath = catalog.subPath(d.name());
        try {
            return DbManager.create(d.mode(), d.defaultEngine(), EngineContext.of(subPath));
        } catch (IOException ioe) {
            throw new SqlExecException(ErrorCode.STORAGE_ERROR,
                    "failed to open database '" + d.name() + "': " + ioe.getMessage());
        }
    }

    /** 解析表名 → 目标引擎 + 本地表名；未限定名 → 根引擎。 */
    private Object[] resolve(String table) {
        String db = NameUtil.dbOf(table);
        return new Object[]{engineFor(db), NameUtil.localName(table)};
    }

    // ==================== 元数据 ====================

    @Override
    public String engineName() {
        return root.engineName();
    }

    @Override
    public String ddl() {
        return root.ddl();
    }

    // ==================== 生命周期 ====================

    /** 根引擎已由调用方 open；此处仅加载库目录（构造时已加载），幂等。 */
    @Override
    public void open(EngineContext ctx) throws IOException {
        // no-op：catalog 已在构造时加载，根引擎已由 DbManager.create open
    }

    @Override
    public void close() throws IOException {
        IOException err = null;
        for (StorageEngine e : subEngines.values()) {
            try {
                e.close();
            } catch (IOException ioe) {
                err = ioe;
            }
        }
        subEngines.clear();
        if (err != null) {
            throw err;
        }
    }

    @Override
    public void flush() throws IOException {
        IOException err = null;
        for (StorageEngine e : subEngines.values()) {
            try {
                e.flush();
            } catch (IOException ioe) {
                err = ioe;
            }
        }
        if (err != null) {
            throw err;
        }
    }

    @Override
    public void checkpoint() throws IOException {
        IOException err = null;
        for (StorageEngine e : subEngines.values()) {
            try {
                e.checkpoint();
            } catch (IOException ioe) {
                err = ioe;
            }
        }
        if (err != null) {
            throw err;
        }
    }

    @Override
    public void restore() throws IOException {
        IOException err = null;
        for (StorageEngine e : subEngines.values()) {
            try {
                e.restore();
            } catch (IOException ioe) {
                err = ioe;
            }
        }
        if (err != null) {
            throw err;
        }
    }

    // ==================== DDL ====================

    @Override
    public void createTable(Schema schema) {
        createTable(schema, null);
    }

    @Override
    public void createTable(Schema schema, String engineName) {
        String db = NameUtil.dbOf(schema.tableName());
        StorageEngine e = engineFor(db);
        e.createTable(withName(schema, NameUtil.localName(schema.tableName())), engineName);
    }

    /** P34：通用表选项（RETENTION/DOWNSAMPLE）原样转发到目标子引擎，避免默认实现丢弃。 */
    @Override
    public void createTable(Schema schema, String engineName, Map<String, String> options) {
        String db = NameUtil.dbOf(schema.tableName());
        StorageEngine e = engineFor(db);
        e.createTable(withName(schema, NameUtil.localName(schema.tableName())), engineName, options);
    }

    @Override
    public void rejectPartitioned(Schema schema) {
        String db = NameUtil.dbOf(schema.tableName());
        engineFor(db).rejectPartitioned(withName(schema, NameUtil.localName(schema.tableName())));
    }

    /** P18：按库路由分片建表（根库/未限定 → 根引擎=ShardedEngine）。 */
    @Override
    public void createShardedTable(Schema schema, String shardKey, int count) {
        String db = NameUtil.dbOf(schema.tableName());
        StorageEngine e = engineFor(db);
        e.createShardedTable(withName(schema, NameUtil.localName(schema.tableName())), shardKey, count);
    }

    @Override
    public void dropTable(String table) {
        Object[] r = resolve(table);
        ((StorageEngine) r[0]).dropTable((String) r[1]);
    }

    @Override
    public void truncate(String table) {
        Object[] r = resolve(table);
        ((StorageEngine) r[0]).truncate((String) r[1]);
    }

    @Override
    public void renameTable(String oldName, String newName) {
        String db = NameUtil.dbOf(oldName);
        StorageEngine e = engineFor(db);
        e.renameTable(NameUtil.localName(oldName), NameUtil.localName(newName));
    }

    @Override
    public void alterTable(String table, List<AlterOp> ops) {
        Object[] r = resolve(table);
        ((StorageEngine) r[0]).alterTable((String) r[1], ops);
    }

    @Override
    public boolean supportsAlterTable() {
        return true; // 按库路由；目标引擎是否支持由子引擎 alterTable 运行期判定
    }

    @Override
    public void createIndex(String table, String indexName, String column) throws IOException {
        Object[] r = resolve(table);
        ((StorageEngine) r[0]).createIndex((String) r[1], indexName, column);
    }

    @Override
    public void dropIndex(String table, String indexName) throws IOException {
        Object[] r = resolve(table);
        ((StorageEngine) r[0]).dropIndex((String) r[1], indexName);
    }

    @Override
    public Schema schema(String table) {
        // #57：探询语义对齐 StorageEngine 默认（表不存在返回 null）。库不存在视同表不存在，
        // 不抛 DATABASE_NOT_FOUND——调用方（Planner.requireSchema 等）按 null → TABLE_NOT_FOUND。
        String db = NameUtil.dbOf(table);
        if (db != null && !db.isEmpty() && catalog.get(db) == null) {
            return null;
        }
        Object[] r = resolve(table);
        return ((StorageEngine) r[0]).schema((String) r[1]);
    }

    @Override
    public List<String> tableNames() {
        List<String> names = new ArrayList<>(root.tableNames());
        // 已打开的命名库表也暴露（限定名）；未打开的库不强制打开（懒加载语义）
        for (Map.Entry<String, StorageEngine> e : subEngines.entrySet()) {
            for (String t : e.getValue().tableNames()) {
                names.add(e.getKey() + "." + t);
            }
        }
        return names;
    }

    @Override
    public com.github.obhen233.backup.BinlogManager binlogManager() {
        return root.binlogManager();
    }

    @Override
    public Path dataDirectory() {
        return root.dataDirectory();
    }

    // ==================== DML ====================

    @Override
    public void insert(String table, Row row) throws IOException {
        Object[] r = resolve(table);
        ((StorageEngine) r[0]).insert((String) r[1], row);
    }

    @Override
    public void update(String table, PK pk, Row row) throws IOException {
        Object[] r = resolve(table);
        ((StorageEngine) r[0]).update((String) r[1], pk, row);
    }

    @Override
    public void delete(String table, PK pk) throws IOException {
        Object[] r = resolve(table);
        ((StorageEngine) r[0]).delete((String) r[1], pk);
    }

    @Override
    public Row get(String table, PK pk) {
        Object[] r = resolve(table);
        return ((StorageEngine) r[0]).get((String) r[1], pk);
    }

    @Override
    public Cursor scan(String table, Filter filter) {
        Object[] r = resolve(table);
        return ((StorageEngine) r[0]).scan((String) r[1], filter);
    }

    @Override
    public Cursor scan(String table, List<String> columns, Filter filter) {
        Object[] r = resolve(table);
        return ((StorageEngine) r[0]).scan((String) r[1], columns, filter);
    }

    // ==================== 事务/版本 ====================

    @Override
    public long currentVersion() {
        return root.currentVersion();
    }

    @Override
    public void applyWal(WalEntry entry) {
        root.applyWal(entry);
    }

    // ==================== 统计信息 ====================

    @Override
    public long rowCount(String table) {
        Object[] r = resolve(table);
        return ((StorageEngine) r[0]).rowCount((String) r[1]);
    }

    @Override
    public long dataSize(String table) {
        Object[] r = resolve(table);
        return ((StorageEngine) r[0]).dataSize((String) r[1]);
    }

    // ==================== EngineCapability（B5-1 #30：索引能力按表路由到目标子引擎） ====================

    /** 子引擎实现 {@link EngineCapability} 则直用，否则默认适配（主键索引 + rowCount 兜底）。 */
    private static EngineCapability capOf(StorageEngine sub) {
        return EngineCapability.of(sub);
    }

    @Override
    public boolean hasIndex(String table, String column) {
        Object[] r = resolve(table);
        return capOf((StorageEngine) r[0]).hasIndex((String) r[1], column);
    }

    @Override
    public String indexNameFor(String table, String column) {
        Object[] r = resolve(table);
        return capOf((StorageEngine) r[0]).indexNameFor((String) r[1], column);
    }

    @Override
    public List<Row> lookupByIndex(String table, String indexName, byte[] value) {
        Object[] r = resolve(table);
        return capOf((StorageEngine) r[0]).lookupByIndex((String) r[1], indexName, value);
    }

    @Override
    public long estimatedRowCount(String table) {
        Object[] r = resolve(table);
        return capOf((StorageEngine) r[0]).estimatedRowCount((String) r[1]);
    }

    @Override
    public long estimatedScanCost(String table) {
        Object[] r = resolve(table);
        return capOf((StorageEngine) r[0]).estimatedScanCost((String) r[1]);
    }

    /** B5-1 #20：列去重值数（NDV）按表路由到目标子引擎。 */
    @Override
    public long estimatedDistinctValues(String table, String column) {
        Object[] r = resolve(table);
        return capOf((StorageEngine) r[0]).estimatedDistinctValues((String) r[1], column);
    }

    // ==================== 序列（委托根引擎，序列名含 db. 前缀跨库唯一） ====================

    @Override
    public Map<String, SequenceData> loadSequences() {
        return rootStore == null ? new LinkedHashMap<>() : rootStore.loadSequences();
    }

    @Override
    public void persistSequence(SequenceData data) {
        if (rootStore != null) {
            rootStore.persistSequence(data);
        }
    }

    @Override
    public void removeSequence(String name) {
        if (rootStore != null) {
            rootStore.removeSequence(name);
        }
    }

    // ==================== 工具 ====================

    /** 派生根引擎的库模式（用于未显式指定 DB_MODE 的建库）。 */
    public static DbMode rootMode(StorageEngine root) {
        String n = root.engineName().toLowerCase(Locale.ROOT);
        if (n.equals("mix")) {
            return DbMode.MIX;
        }
        if (n.startsWith("col_")) {
            return DbMode.COLUMN;
        }
        return DbMode.ROW;
    }

    private static Schema withName(Schema s, String name) {
        return new Schema(name, s.columns(), s.primaryKeyIndex(), s.uniques(), s.foreignKeys(), s.partition());
    }
}
