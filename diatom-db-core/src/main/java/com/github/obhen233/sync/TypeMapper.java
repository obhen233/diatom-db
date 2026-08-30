package com.github.obhen233.sync;

import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;

import java.util.ArrayList;
import java.util.List;

/**
 * 类型映射 + 目标建表 DDL 生成（P30 慢吐）：把 diatom-db 的 {@link DataType} 映射为
 * MySQL/PostgreSQL 列类型，并按目标方言生成 {@code CREATE TABLE IF NOT EXISTS}。
 * <p>
 * fan-in：{@code sourceId} 非 null 时目标表追加 {@code source_id VARCHAR(255) NOT NULL}
 * 列并纳入复合主键（{@code (source_id, 源主键)}），多终端数据互不冲突。
 */
public final class TypeMapper {

    private TypeMapper() {
    }

    /** 方言是否为 PostgreSQL。 */
    public static boolean isPostgres(String dialect) {
        return "postgres".equalsIgnoreCase(dialect);
    }

    /** 标识符引用：MySQL 反引号 / PostgreSQL 双引号。 */
    public static String quote(String name, String dialect) {
        return isPostgres(dialect) ? '"' + name + '"' : '`' + name + '`';
    }

    /** 列类型映射：INT→INT/INTEGER、BIGINT→BIGINT、FLOAT→FLOAT/REAL、DOUBLE→DOUBLE/DOUBLE PRECISION、
     *  VARCHAR→VARCHAR(255)/TEXT、VARBINARY→BLOB/BYTEA。 */
    public static String columnType(DataType type, String dialect) {
        boolean pg = isPostgres(dialect);
        switch (type) {
            case INT:
                return pg ? "INTEGER" : "INT";
            case BIGINT:
                return "BIGINT";
            case FLOAT:
                return pg ? "REAL" : "FLOAT";
            case DOUBLE:
                return pg ? "DOUBLE PRECISION" : "DOUBLE";
            case VARCHAR:
                return pg ? "TEXT" : "VARCHAR(255)";
            case VARBINARY:
                return pg ? "BYTEA" : "BLOB";
            default:
                throw new IllegalArgumentException("unsupported column type: " + type);
        }
    }

    /**
     * 生成目标建表 DDL：{@code CREATE TABLE IF NOT EXISTS} + 全部列 + 主键（复合含 source_id）。
     * 无主键的表不生成 PRIMARY KEY 子句（后续 upsert 会因缺主键拒绝）。
     */
    public static String createTable(Schema schema, String dialect, String targetTable, String sourceId) {
        List<String> cols = new ArrayList<>();
        List<String> pkCols = new ArrayList<>();
        if (sourceId != null) {
            cols.add(quote(sourceId, dialect) + " VARCHAR(255) NOT NULL");
            pkCols.add(quote(sourceId, dialect));
        }
        for (int i = 0; i < schema.columnCount(); i++) {
            Schema.Column c = schema.column(i);
            StringBuilder sb = new StringBuilder(quote(c.name(), dialect)).append(' ')
                    .append(columnType(c.type(), dialect));
            if (!c.nullable()) {
                sb.append(" NOT NULL");
            }
            cols.add(sb.toString());
            if (i == schema.primaryKeyIndex()) {
                pkCols.add(quote(c.name(), dialect));
            }
        }
        if (!pkCols.isEmpty()) {
            cols.add("PRIMARY KEY (" + String.join(", ", pkCols) + ")");
        }
        return "CREATE TABLE IF NOT EXISTS " + quote(targetTable, dialect)
                + " (" + String.join(", ", cols) + ")";
    }
}
