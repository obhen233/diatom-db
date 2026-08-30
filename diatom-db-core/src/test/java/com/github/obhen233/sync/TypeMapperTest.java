package com.github.obhen233.sync;

import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * P30 类型映射 + 目标建表 DDL 生成（mysql/postgres 双方言）。
 */
public class TypeMapperTest {

    private static Schema users() {
        return new Schema("users", Arrays.asList(
                new Schema.Column("id", DataType.BIGINT, false),
                new Schema.Column("name", DataType.VARCHAR, false),
                new Schema.Column("score", DataType.FLOAT, true)), 0);
    }

    @Test
    public void testColumnTypeMysql() {
        assertEquals("INT", TypeMapper.columnType(DataType.INT, "mysql"));
        assertEquals("BIGINT", TypeMapper.columnType(DataType.BIGINT, "mysql"));
        assertEquals("FLOAT", TypeMapper.columnType(DataType.FLOAT, "mysql"));
        assertEquals("DOUBLE", TypeMapper.columnType(DataType.DOUBLE, "mysql"));
        assertEquals("VARCHAR(255)", TypeMapper.columnType(DataType.VARCHAR, "mysql"));
        assertEquals("BLOB", TypeMapper.columnType(DataType.VARBINARY, "mysql"));
    }

    @Test
    public void testColumnTypePostgres() {
        assertEquals("INTEGER", TypeMapper.columnType(DataType.INT, "postgres"));
        assertEquals("BIGINT", TypeMapper.columnType(DataType.BIGINT, "postgres"));
        assertEquals("REAL", TypeMapper.columnType(DataType.FLOAT, "postgres"));
        assertEquals("DOUBLE PRECISION", TypeMapper.columnType(DataType.DOUBLE, "postgres"));
        assertEquals("TEXT", TypeMapper.columnType(DataType.VARCHAR, "postgres"));
        assertEquals("BYTEA", TypeMapper.columnType(DataType.VARBINARY, "postgres"));
    }

    @Test
    public void testCreateTableMysql() {
        String ddl = TypeMapper.createTable(users(), "mysql", "users", null);
        assertTrue(ddl.startsWith("CREATE TABLE IF NOT EXISTS `users` ("));
        assertTrue(ddl.contains("`id` BIGINT NOT NULL"));
        assertTrue(ddl.contains("`name` VARCHAR(255) NOT NULL"));
        assertTrue(ddl.contains("`score` FLOAT"));
        assertTrue(ddl.endsWith("PRIMARY KEY (`id`))"));
    }

    @Test
    public void testCreateTablePostgres() {
        String ddl = TypeMapper.createTable(users(), "postgres", "users", null);
        assertTrue(ddl.startsWith("CREATE TABLE IF NOT EXISTS \"users\" ("));
        assertTrue(ddl.contains("\"name\" TEXT NOT NULL"));
        assertTrue(ddl.contains("\"score\" REAL"));
        assertTrue(ddl.endsWith("PRIMARY KEY (\"id\"))"));
    }

    @Test
    public void testCreateTableWithSourceIdCompositePk() {
        String ddl = TypeMapper.createTable(users(), "mysql", "users", "source_id");
        assertTrue(ddl.contains("`source_id` VARCHAR(255) NOT NULL"));
        // 复合主键：source_id 在前、源主键在后
        assertTrue(ddl.contains("PRIMARY KEY (`source_id`, `id`)"));
    }

    @Test
    public void testQuote() {
        assertEquals("`x`", TypeMapper.quote("x", "mysql"));
        assertEquals("\"x\"", TypeMapper.quote("x", "postgres"));
    }
}
