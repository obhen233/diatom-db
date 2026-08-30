package com.github.obhen233.engine;

import com.github.obhen233.storage.wal.WalEntry;
import com.github.obhen233.type.Schema;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 存储引擎接口 —— 所有引擎必须实现（类比 MySQL 的 handler 接口）。
 * <p>
 * 生命周期：{@link #open(EngineContext)} → 若干 DML/DDL → {@link #flush()} /
 * {@link #checkpoint()} → {@link #close()}；重启后 {@link #restore()} 恢复数据。
 * 事务/版本：{@link #currentVersion()} 返回单调版本号；{@link #applyWal(WalEntry)} 用于
 * AOF/WAL 重放（不写日志，只应用到内存状态）。
 */
public interface StorageEngine {

    // ========== 元数据 ==========

    /** 引擎名，如 "row_mem"、"col_disk"。 */
    String engineName();

    /** 建表 DDL（引擎特定参数/语法说明）。 */
    String ddl();

    // ========== 生命周期 ==========

    /** 引擎初始化（读取配置、恢复数据）。 */
    void open(EngineContext ctx) throws IOException;

    /** 引擎关闭（刷盘、释放资源）。 */
    void close() throws IOException;

    /** 刷盘（仅持久化引擎有意义；row_mem = force AOF）。 */
    void flush() throws IOException;

    /** 创建检查点（row_mem = 全量快照 + 截断 AOF）。 */
    void checkpoint() throws IOException;

    /** 重启恢复（从快照 + AOF 重建内存状态）。 */
    void restore() throws IOException;

    // ========== DDL（表管理；Catalog 建立前先由引擎自管） ==========

    /** 建表（schema 须含主键，引擎实现校验）。 */
    void createTable(Schema schema);

    /**
     * 拒收分区表（P26 默认）：MVP 仅 row_mem 支持 {@code PARTITION BY}，其余引擎调用。
     * row_mem 覆写不调用（自行校验分区键列 == 主键列）。
     */
    default void rejectPartitioned(Schema schema) {
        if (schema.partition() != null) {
            throw new UnsupportedOperationException(
                    "partitioned tables not supported by " + engineName());
        }
    }

    /**
     * 数据目录（P26 事件持久化用）：返回引擎数据存放的 {@code dbPath}；无持久化目录
     * （如纯内存引擎）返回 null（事件定义不落盘，重启即失）。持久化引擎覆写为返回 dbPath。
     */
    default Path dataDirectory() {
        return null;
    }

    /**
     * 建表（P24）：可指定目标引擎名。单引擎默认实现校验 {@code ENGINE=} 与自身一致后委托
     * {@link #createTable(Schema)}；mix 引擎覆写为按表路由到子引擎。
     */
    default void createTable(Schema schema, String engineName) {
        validateEngineName(engineName);
        createTable(schema);
    }

    /**
     * 建表（P34 时序引擎）：携带通用表选项（如 {@code RETENTION} / {@code DOWNSAMPLE}）。
     * 默认实现忽略选项、委托 {@link #createTable(Schema, String)} —— 其它引擎零改动；
     * 需要引擎特定选项的引擎（如 tsdb）覆写本方法自行解释 {@code options}。
     */
    default void createTable(Schema schema, String engineName, Map<String, String> options) {
        createTable(schema, engineName);
    }

    /**
     * 校验 {@code ENGINE=} 子句（P24）：非 null 且与当前引擎不一致时报错（单引擎库拒绝
     * 混用其它引擎）；mix 引擎覆写为接受四个子引擎名。
     */
    default void validateEngineName(String engineName) {
        if (engineName != null && !engineName.equalsIgnoreCase(engineName())) {
            throw new IllegalArgumentException(
                    "engine '" + engineName + "' not available in " + engineName() + " mode");
        }
    }

    /**
     * 建分片表（P18-B）：{@code SHARD BY <col> SHARDS <n>}。默认引擎不支持分片，抛
     * UnsupportedOperationException；{@link com.github.obhen233.shard.ShardedEngine} 覆写为
     * 全分片建表并登记分片目录（{@code dbPath/shard-catalog.bin}）。
     *
     * @param shardKey 分片键列名（须为主键列）
     * @param count    分片数（≥2）
     */
    default void createShardedTable(Schema schema, String shardKey, int count) {
        throw new UnsupportedOperationException("sharded tables not supported by " + engineName());
    }

    /** 删表。 */
    void dropTable(String table);

    /** TRUNCATE TABLE（P22）：清空表数据，保留表结构。引擎不支持抛 UnsupportedOperationException。 */
    default void truncate(String table) {
        throw new UnsupportedOperationException("truncate not supported by " + engineName());
    }

    /** RENAME TABLE（P22）：a → b（b 须不存在）。引擎不支持抛 UnsupportedOperationException。 */
    default void renameTable(String oldName, String newName) {
        throw new UnsupportedOperationException("renameTable not supported by " + engineName());
    }

    /** ALTER TABLE（P22）：应用列操作序列（ADD/DROP/MODIFY/RENAME COLUMN）。引擎不支持抛 UnsupportedOperationException。 */
    default void alterTable(String table, List<AlterOp> ops) {
        throw new UnsupportedOperationException("alterTable not supported by " + engineName());
    }

    /**
     * 是否支持 ALTER TABLE（元数据诚实化 #18）：默认 false，覆写 {@link #alterTable} 的引擎
     * （row_mem/row_disk/mix/multi-db/shard）须同时覆写为 true。JDBC {@code DatabaseMetaData}
     * 的 {@code supportsAlterTableWithAddColumn/DropColumn} 据此报告真实能力。
     */
    default boolean supportsAlterTable() {
        return false;
    }

    /** CREATE INDEX（P22）：建单列二级索引（row_disk 特定；其余引擎抛 UnsupportedOperationException）。 */
    default void createIndex(String table, String indexName, String column) throws IOException {
        throw new UnsupportedOperationException("createIndex not supported by " + engineName());
    }

    /** DROP INDEX（P22）。 */
    default void dropIndex(String table, String indexName) throws IOException {
        throw new UnsupportedOperationException("dropIndex not supported by " + engineName());
    }

    /** 查询表结构；表不存在返回 null。执行器（P8）据此解析列引用与构建行。 */
    default Schema schema(String table) {
        return null;
    }

    /** 枚举全部表名（已规范化小写）；默认空列表，引擎按需覆写。JDBC 元数据（P11）使用。 */
    default java.util.List<String> tableNames() {
        return java.util.Collections.emptyList();
    }

    /**
     * binlog 管理器（P20）：引擎的**已提交变更流**（备份/增量/PITR/闪回的数据源）。
     * 默认返回 null（未启用）；启用 binlog 的引擎（row_disk/col_disk）在 {@link #open} 时自建
     * 于 {@code dbPath/binlog/}，mix 协调器覆写返回共享实例。
     */
    default com.github.obhen233.backup.BinlogManager binlogManager() {
        return null;
    }

    // ========== DML ==========

    void insert(String table, Row row) throws IOException;

    void update(String table, PK pk, Row row) throws IOException;

    void delete(String table, PK pk) throws IOException;

    /** 点查；不存在返回 null。 */
    Row get(String table, PK pk);

    /** 全表扫描（可带过滤）。 */
    Cursor scan(String table, Filter filter);

    /** 投影扫描：只返回指定列。 */
    Cursor scan(String table, List<String> columns, Filter filter);

    // ========== 事务/版本 ==========

    /** 当前版本号（LSN 水位）。 */
    long currentVersion();

    /** AOF/WAL 重放：把日志记录应用到内存状态（不追加日志）。 */
    void applyWal(WalEntry entry);

    // ========== 统计信息 ==========

    long rowCount(String table);

    long dataSize(String table);
}
