package com.github.obhen233.engine;

import com.github.obhen233.backup.BinlogManager;
import com.github.obhen233.common.Config;
import com.github.obhen233.storage.wal.WalEntry;
import com.github.obhen233.type.Schema;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 混合模式引擎（P24）：行式表 + 列式表共存一库，表级 {@code ENGINE=} 四选一
 * （row_mem / row_disk / col_mem / col_disk）。
 * <p>
 * 本类不是真实存储引擎，而是**路由协调器**：{@link #open} 时在 dbPath 下按引擎名分子目录
 * （{@code dbPath/<engine>/}）各 open 一个子引擎实例，之后按「表 → 引擎名」路由全部
 * {@link StorageEngine} 操作。表→引擎映射在 {@link #createTable(Schema, String)} 建立；
 * 重启时对每个子引擎的 {@link StorageEngine#tableNames()} 求并集重建路由（磁盘引擎自带
 * catalog 恢复各自表，内存引擎默认 AOF+Snapshot 持久化（P25 {@code persistence.mode}），
 * 故路由天然恢复）。P25 约束：mix 下内存子引擎必须开启持久化，拒绝 {@code persistence.mode=none}。
 * <p>
 * 序列（P23）由本协调器持有独立 {@link SequenceFile}（{@code dbPath/sequences.bin}），
 * 显式序列与表隐式序列统一管理，跨子引擎共享。
 * <p>
 * 非 mix 库（ROW / COLUMN 模式）沿用单引擎 {@link EngineRegistry#create}，与本类无关。
 */
public final class MixStorageEngine implements StorageEngine, SequenceStore {

    /** 引擎名（协调器本身）。 */
    public static final String ENGINE_NAME = "mix";

    /** mix 库允许的四种子引擎（行/列 × mem/disk）。 */
    public static final String[] SUB_ENGINES = {"row_mem", "row_disk", "col_mem", "col_disk"};

    /** 默认子引擎名（未带 ENGINE= 的表路由目标；供 RESTORE 重建同构 mix）。 */
    public String defaultEngine() {
        return defaultEngine;
    }

    /** 库默认子引擎配置键（建库/启动参数决定；未指定时默认 row_mem）。 */
    public static final String KEY_DEFAULT_ENGINE = "db.mode.default.engine";

    // P33：SPI 路径（MixProvider.spiCreate）构造时未绑定目录/配置，这些字段在 open() 懒解析
    private String defaultEngine;
    private Path dbPath;
    private Config config;
    private final Map<String, StorageEngine> engines = new ConcurrentHashMap<>(); // 引擎名 → 实例
    private final Map<String, String> tableEngine = new ConcurrentHashMap<>();    // 表 → 引擎名
    private SequenceFile sequenceFile;

    /** P20 共享 binlog：mix 下各磁盘子引擎（row_disk/col_disk）写入同一变更流（dbPath/binlog/）。 */
    private BinlogManager binlog;

    /** 新建 mix 协调器（尚未 open）。 */
    public MixStorageEngine(String defaultEngine, Path dbPath, Config config) {
        if (dbPath == null) {
            throw new IllegalArgumentException("dbPath must be non-null");
        }
        String def = defaultEngine != null ? defaultEngine
                : (config != null ? config.getString(KEY_DEFAULT_ENGINE, "row_mem") : "row_mem");
        def = def.toLowerCase(Locale.ROOT);
        if (!isSubEngine(def)) {
            throw new IllegalArgumentException("unknown default engine for mix mode: " + defaultEngine);
        }
        this.defaultEngine = def;
        this.dbPath = dbPath;
        this.config = config != null ? config : new Config();
        this.sequenceFile = new SequenceFile(dbPath);
    }

    /** 便捷工厂：构造 + open（供 Shell / WebServer / DatabaseServer / JDBC 使用）。 */
    public static MixStorageEngine create(String defaultEngine, EngineContext ctx) throws IOException {
        MixStorageEngine mix = new MixStorageEngine(defaultEngine, ctx.dbPath(), ctx.config());
        mix.open(ctx);
        return mix;
    }

    /** SPI 工厂（P33）：{@link com.github.obhen233.engine.spi.EngineProvider#create()} 构造
     * 未绑定目录的协调器；dbPath/config/defaultEngine/sequenceFile 在 {@link #open} 时从 ctx 懒解析。 */
    public static MixStorageEngine spiCreate() {
        return new MixStorageEngine();
    }

    private MixStorageEngine() {
    }

    private static boolean isSubEngine(String name) {
        for (String s : SUB_ENGINES) {
            if (s.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    // ==================== 生命周期 ====================

    @Override
    public void open(EngineContext ctx) throws IOException {
        // P33：SPI 构造未绑定目录 → 从 ctx 懒解析（与 3 参构造等价）
        if (dbPath == null) {
            Path path = ctx.dbPath();
            if (path == null) {
                throw new IllegalArgumentException("dbPath must be non-null");
            }
            this.dbPath = path;
            this.config = ctx.config() != null ? ctx.config() : new Config();
            String def = config.getString(KEY_DEFAULT_ENGINE, "row_mem");
            def = def.toLowerCase(Locale.ROOT);
            if (!isSubEngine(def)) {
                throw new IllegalArgumentException("unknown default engine for mix mode: " + def);
            }
            this.defaultEngine = def;
            this.sequenceFile = new SequenceFile(path);
        }
        // P25：mix 下内存子引擎必须持久化（拒绝 persistence.mode=none）
        PersistenceMode p = PersistenceMode.fromName(
                config.getString(PersistenceMode.KEY, PersistenceMode.BOTH.name()));
        if (p == PersistenceMode.NONE) {
            throw new IllegalArgumentException(
                    "mix mode requires memory-engine persistence (persistence.mode=none is not allowed)");
        }
        // P20/P33：mix 共享一个 binlog（dbPath/binlog/），下发给磁盘/列存子引擎统一记录提交后变更流
        this.binlog = new BinlogManager(dbPath, ctx.scheduler(), ctx.config());
        for (String name : SUB_ENGINES) {
            StorageEngine e = openEngine(name);
            for (String t : e.tableNames()) {
                tableEngine.put(t, name);
            }
        }
    }

    private StorageEngine openEngine(String name) {
        return engines.computeIfAbsent(name, n -> {
            try {
                Path sub = dbPath.resolve(n);
                Files.createDirectories(sub);
                // P25：把 mix 的 config 传给子引擎（persistence.mode / snapshot.mutations 生效）；
                // P20/P33：row_disk/col_disk/col_mem 子引擎复用共享 binlog（统一位点；col_mem 自 #33 B8 起
                // 记录提交后变更流，修复 mix 增量备份/闪回/CDC 对 col_mem 表静默缺失）
                EngineContext.Builder b = new EngineContext.Builder().dbPath(sub).config(config);
                if ("row_disk".equals(n) || "col_disk".equals(n) || "col_mem".equals(n)) {
                    b.binlogManager(binlog);
                }
                return EngineRegistry.create(n, b.build());
            } catch (IOException e) {
                throw new UncheckedIOException("cannot open sub-engine " + n, e);
            }
        });
    }

    /** mix 共享 binlog 管理器（P20）。 */
    @Override
    public BinlogManager binlogManager() {
        return binlog;
    }

    @Override
    public void close() throws IOException {
        IOException first = null;
        for (StorageEngine e : engines.values()) {
            try {
                e.close();
            } catch (IOException ex) {
                if (first == null) {
                    first = ex;
                }
            }
        }
        engines.clear();
        tableEngine.clear();
        if (binlog != null) {
            try {
                binlog.close();
            } catch (IOException ex) {
                if (first == null) {
                    first = ex;
                }
            }
            binlog = null;
        }
        if (first != null) {
            throw first;
        }
    }

    @Override
    public void flush() throws IOException {
        for (StorageEngine e : engines.values()) {
            e.flush();
        }
    }

    @Override
    public void checkpoint() throws IOException {
        for (StorageEngine e : engines.values()) {
            e.checkpoint();
        }
    }

    @Override
    public void restore() throws IOException {
        // 子引擎各自在 open 时已 restore；此处重新求并集刷新路由
        tableEngine.clear();
        for (StorageEngine e : engines.values()) {
            for (String t : e.tableNames()) {
                tableEngine.put(t, e.engineName());
            }
        }
    }

    // ==================== 元数据 ====================

    @Override
    public String engineName() {
        return ENGINE_NAME;
    }

    /** 数据目录（P26 事件持久化）：mix 事件定义存于根 dbPath（与 sequences.bin 同处）。 */
    @Override
    public Path dataDirectory() {
        return dbPath;
    }

    @Override
    public String ddl() {
        return "mix mode: per-table ENGINE=row_mem | row_disk | col_mem | col_disk";
    }

    @Override
    public Schema schema(String table) {
        String name = tableEngine.get(table);
        if (name == null) {
            return null;
        }
        return engines.get(name).schema(table);
    }

    @Override
    public List<String> tableNames() {
        Set<String> all = new LinkedHashSet<>();
        for (StorageEngine e : engines.values()) {
            all.addAll(e.tableNames());
        }
        return new ArrayList<>(all);
    }

    // ==================== DDL ====================

    @Override
    public synchronized void createTable(Schema schema) {
        createTable(schema, defaultEngine);
    }

    @Override
    public synchronized void createTable(Schema schema, String engineName) {
        String target = engineName != null ? engineName : defaultEngine;
        target = target.toLowerCase(Locale.ROOT);
        if (!isSubEngine(target) || !EngineRegistry.isRegistered(target)) {
            throw new IllegalArgumentException(
                    "unknown or unsupported engine in mix mode: " + engineName
                            + " (expected one of row_mem/row_disk/col_mem/col_disk)");
        }
        StorageEngine e = openEngine(target);
        e.createTable(schema);
        tableEngine.put(schema.tableName(), target);
    }

    /** P34：通用表选项（RETENTION/DOWNSAMPLE）转发到目标子引擎，避免默认实现丢弃。 */
    @Override
    public synchronized void createTable(Schema schema, String engineName, Map<String, String> options) {
        String target = engineName != null ? engineName : defaultEngine;
        target = target.toLowerCase(Locale.ROOT);
        if (!isSubEngine(target) || !EngineRegistry.isRegistered(target)) {
            throw new IllegalArgumentException(
                    "unknown or unsupported engine in mix mode: " + engineName
                            + " (expected one of row_mem/row_disk/col_mem/col_disk)");
        }
        StorageEngine e = openEngine(target);
        e.createTable(schema, target, options);
        tableEngine.put(schema.tableName(), target);
    }

    @Override
    public synchronized void dropTable(String table) {
        String name = tableEngine.get(table);
        if (name == null) {
            throw new IllegalArgumentException("no such table: " + table);
        }
        engines.get(name).dropTable(table);
        tableEngine.remove(table);
    }

    @Override
    public synchronized void truncate(String table) {
        eng(table).truncate(table);
    }

    @Override
    public synchronized void renameTable(String oldName, String newName) {
        String name = tableEngine.get(oldName);
        if (name == null) {
            throw new IllegalArgumentException("no such table: " + oldName);
        }
        engines.get(name).renameTable(oldName, newName);
        tableEngine.remove(oldName);
        tableEngine.put(newName, name);
    }

    @Override
    public synchronized void alterTable(String table, List<AlterOp> ops) {
        eng(table).alterTable(table, ops);
    }

    @Override
    public boolean supportsAlterTable() {
        return true; // 子引擎路由；row_mem/row_disk 表支持 ALTER（col 表运行期抛不支持）
    }

    @Override
    public synchronized void createIndex(String table, String indexName, String column) throws IOException {
        eng(table).createIndex(table, indexName, column);
    }

    @Override
    public synchronized void dropIndex(String table, String indexName) throws IOException {
        eng(table).dropIndex(table, indexName);
    }

    // ==================== DML ====================

    @Override
    public synchronized void insert(String table, Row row) throws IOException {
        eng(table).insert(table, row);
    }

    @Override
    public synchronized void update(String table, PK pk, Row row) throws IOException {
        eng(table).update(table, pk, row);
    }

    @Override
    public synchronized void delete(String table, PK pk) throws IOException {
        eng(table).delete(table, pk);
    }

    @Override
    public Row get(String table, PK pk) {
        String name = tableEngine.get(table);
        return name == null ? null : engines.get(name).get(table, pk);
    }

    @Override
    public Cursor scan(String table, Filter filter) {
        return eng(table).scan(table, filter);
    }

    @Override
    public Cursor scan(String table, List<String> columns, Filter filter) {
        return eng(table).scan(table, columns, filter);
    }

    // ==================== 事务/版本 ====================

    @Override
    public long currentVersion() {
        long max = 0;
        for (StorageEngine e : engines.values()) {
            max = Math.max(max, e.currentVersion());
        }
        return max;
    }

    @Override
    public void applyWal(WalEntry entry) {
        // mix 无统一 WAL；各子引擎在 open/restore 时自行重放（row_disk/col_disk 各自 WAL）。
    }

    // ==================== 统计 ====================

    @Override
    public long rowCount(String table) {
        return eng(table).rowCount(table);
    }

    @Override
    public long dataSize(String table) {
        return eng(table).dataSize(table);
    }

    // ==================== 序列（P23，跨引擎统一） ====================

    @Override
    public Map<String, SequenceData> loadSequences() {
        return sequenceFile.loadSequences();
    }

    @Override
    public void persistSequence(SequenceData data) {
        sequenceFile.persistSequence(data);
    }

    @Override
    public void removeSequence(String name) {
        sequenceFile.removeSequence(name);
    }

    // ==================== 内部 ====================

    /** 表 → 引擎路由；表不存在抛 {@link IllegalArgumentException}。 */
    private StorageEngine eng(String table) {
        String name = tableEngine.get(table);
        if (name == null) {
            throw new IllegalArgumentException("no such table: " + table);
        }
        StorageEngine e = engines.get(name);
        if (e == null) {
            throw new IllegalStateException("sub-engine not opened: " + name);
        }
        return e;
    }
}
