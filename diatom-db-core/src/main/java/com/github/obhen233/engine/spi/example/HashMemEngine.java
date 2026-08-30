package com.github.obhen233.engine.spi.example;

import com.github.obhen233.engine.Cursor;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.Filter;
import com.github.obhen233.engine.ListCursor;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.StorageEngineFactory;
import com.github.obhen233.storage.wal.WalEntry;
import com.github.obhen233.type.Schema;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * P33 SPI 示例引擎 {@code hash_mem}：极简内存引擎，证明第三方引擎经
 * {@code META-INF/services/...EngineProvider} 即插即用。
 * <p>
 * 数据模型 = {@code ConcurrentHashMap<表, ConcurrentHashMap<PK, Row>>}（主键哈希表），
 * 无持久化（重启即失）、无事务/索引/binlog —— 能力声明仅
 * {@code row_stored,memory,constraint}。可经 SQL {@code CREATE TABLE ... ENGINE=hash_mem}
 * 建表并做 CRUD 点查/全表扫描。
 */
public final class HashMemEngine implements StorageEngine {

    /** 引擎名（SPI Provider 与 SQL ENGINE= 使用）。 */
    public static final String ENGINE_NAME = "hash_mem";

    /** 表状态：schema + 主键哈希行表。 */
    private static final class TableState {
        final Schema schema;
        final ConcurrentHashMap<PK, Row> rows = new ConcurrentHashMap<>();

        TableState(Schema schema) {
            this.schema = schema;
        }
    }

    private final Map<String, TableState> tables = new ConcurrentHashMap<>();
    private final AtomicLong lsn = new AtomicLong();

    /** 引擎工厂（供 EngineRegistry / SPI Provider 注册）。 */
    public static StorageEngineFactory factory() {
        return new StorageEngineFactory() {
            @Override
            public String engineName() {
                return ENGINE_NAME;
            }

            @Override
            public StorageEngine create() {
                return new HashMemEngine();
            }
        };
    }

    // ==================== 元数据 ====================

    @Override
    public String engineName() {
        return ENGINE_NAME;
    }

    @Override
    public String ddl() {
        return "hash_mem: pure in-memory hash tables (no persistence, no transactions)";
    }

    // ==================== 生命周期（无持久化，均为 no-op） ====================

    @Override
    public void open(EngineContext ctx) {
        tables.clear();
    }

    @Override
    public void close() {
        tables.clear();
    }

    @Override
    public void flush() {
    }

    @Override
    public void checkpoint() {
    }

    @Override
    public void restore() {
    }

    // ==================== DDL ====================

    @Override
    public void createTable(Schema schema) {
        rejectPartitioned(schema);
        if (!schema.hasPrimaryKey()) {
            throw new IllegalArgumentException("hash_mem requires a primary key");
        }
        if (tables.putIfAbsent(schema.tableName(), new TableState(schema)) != null) {
            throw new IllegalArgumentException("table already exists: " + schema.tableName());
        }
    }

    @Override
    public void dropTable(String table) {
        if (tables.remove(table) == null) {
            throw new IllegalArgumentException("no such table: " + table);
        }
    }

    @Override
    public void truncate(String table) {
        require(table).rows.clear();
    }

    @Override
    public Schema schema(String table) {
        TableState s = tables.get(table);
        return s == null ? null : s.schema;
    }

    @Override
    public List<String> tableNames() {
        List<String> names = new ArrayList<>(tables.keySet());
        Collections.sort(names);
        return names;
    }

    // ==================== DML ====================

    @Override
    public void insert(String table, Row row) {
        TableState s = require(table);
        if (s.rows.putIfAbsent(row.pk(), row) != null) {
            throw new IllegalArgumentException("duplicate primary key: " + row.pk());
        }
        lsn.incrementAndGet();
    }

    @Override
    public void update(String table, PK pk, Row row) {
        TableState s = require(table);
        if (!s.rows.containsKey(pk)) {
            throw new IllegalArgumentException("no such primary key: " + pk);
        }
        s.rows.put(pk, row);
        lsn.incrementAndGet();
    }

    @Override
    public void delete(String table, PK pk) {
        TableState s = require(table);
        if (s.rows.remove(pk) == null) {
            throw new IllegalArgumentException("no such primary key: " + pk);
        }
        lsn.incrementAndGet();
    }

    @Override
    public Row get(String table, PK pk) {
        TableState s = tables.get(table);
        return s == null ? null : s.rows.get(pk);
    }

    @Override
    public Cursor scan(String table, Filter filter) {
        return new ListCursor(snapshot(table), filter);
    }

    @Override
    public Cursor scan(String table, List<String> columns, Filter filter) {
        return new ListCursor(snapshot(table), filter, projection(require(table).schema, columns));
    }

    // ==================== 事务/版本 ====================

    @Override
    public long currentVersion() {
        return lsn.get();
    }

    @Override
    public void applyWal(WalEntry entry) {
        // 无 WAL：不重放
    }

    // ==================== 统计 ====================

    @Override
    public long rowCount(String table) {
        TableState s = tables.get(table);
        return s == null ? 0 : s.rows.size();
    }

    @Override
    public long dataSize(String table) {
        TableState s = tables.get(table);
        if (s == null) {
            return 0;
        }
        long bytes = 0;
        for (Row r : s.rows.values()) {
            bytes += 64;
            for (int i = 0; i < r.size(); i++) {
                byte[] v = r.get(i);
                bytes += v == null ? 1 : v.length;
            }
        }
        return bytes;
    }

    // ==================== 内部 ====================

    private TableState require(String table) {
        TableState s = tables.get(table);
        if (s == null) {
            throw new IllegalArgumentException("no such table: " + table);
        }
        return s;
    }

    /** 行快照（并发安全：游标不反映后续写入）。 */
    private List<Row> snapshot(String table) {
        TableState s = tables.get(table);
        if (s == null) {
            throw new IllegalArgumentException("no such table: " + table);
        }
        return new ArrayList<>(s.rows.values());
    }

    /** 投影列索引；columns null = 全列。 */
    private static int[] projection(Schema schema, List<String> columns) {
        if (columns == null) {
            return null;
        }
        int[] out = new int[columns.size()];
        for (int i = 0; i < columns.size(); i++) {
            int idx = schema.indexOf(columns.get(i));
            if (idx < 0) {
                throw new IllegalArgumentException("no such column: " + columns.get(i));
            }
            out[i] = idx;
        }
        return out;
    }
}
