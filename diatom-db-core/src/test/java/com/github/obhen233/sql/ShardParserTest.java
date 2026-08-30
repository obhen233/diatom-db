package com.github.obhen233.sql;

import com.github.obhen233.sql.ast.CreateTableStmt;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P18-B 分片语法解析测试：SHARD BY &lt;col&gt; SHARDS &lt;n&gt; 解析、缺 SHARDS / SHARDS 0 报错、
 * SHARD/SHARDS 作普通标识符不冲突、与 ENGINE/DEFAULT CHARSET 组合。
 */
public class ShardParserTest {

    private static CreateTableStmt create(String sql) {
        return (CreateTableStmt) Parser.parse(sql);
    }

    /** SHARD BY 解析出分片键/分片数（键小写归一）。 */
    @Test
    public void testShardByParses() {
        CreateTableStmt stmt = create("CREATE TABLE users (id BIGINT NOT NULL, name VARCHAR, PRIMARY KEY (id)) "
                + "SHARD BY id SHARDS 4");
        assertTrue(stmt.sharded());
        assertEquals("id", stmt.shardBy());
        assertEquals(4, stmt.shardCount());
        assertEquals("id", stmt.primaryKeyColumn());
        assertTrue(stmt.toString().contains("SHARD BY id SHARDS 4"));
    }

    /** 大小写不敏感 + 与 ENGINE/DEFAULT CHARSET 表选项组合。 */
    @Test
    public void testShardByCombinesWithOtherOptions() {
        CreateTableStmt stmt = create("CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR) "
                + "ENGINE=ROW_DISK DEFAULT CHARSET=utf8 SHARD BY ID SHARDS 8");
        assertTrue(stmt.sharded());
        assertEquals("id", stmt.shardBy()); // 大写 ID 归一为小写
        assertEquals(8, stmt.shardCount());
        assertEquals("ROW_DISK", stmt.engine()); // ENGINE 名原样保留（P24 约定）
        assertEquals("utf8", stmt.defaultCharset());
    }

    /** 缺 SHARDS 报解析错误。 */
    @Test
    public void testMissingShardsErrors() {
        expectError("CREATE TABLE t (id INT PRIMARY KEY) SHARD BY id");
    }

    /** SHARDS 0 报错（分片数须 ≥2，解析层 min=1）。 */
    @Test
    public void testShardsZeroErrors() {
        expectError("CREATE TABLE t (id INT PRIMARY KEY) SHARD BY id SHARDS 0");
    }

    /** SHARD/SHARDS 作列名/表名不冲突（仅表选项位置被识别为分片语法）。 */
    @Test
    public void testShardAsIdentifierNoConflict() {
        CreateTableStmt stmt = create("CREATE TABLE SHARDS (shard INT PRIMARY KEY, shards VARCHAR)");
        assertFalse(stmt.sharded());
        assertNull(stmt.shardBy());
        assertEquals("SHARDS", stmt.table());
        assertNotNull(stmt.columns().get(1));
        // SHARD 关键字作为列名须能建非分片表
        CreateTableStmt c2 = create("CREATE TABLE t (SHARD INT PRIMARY KEY)");
        assertFalse(c2.sharded());
    }

    private static void expectError(String sql) {
        try {
            Parser.parse(sql);
            fail("expected SqlParseException for: " + sql);
        } catch (SqlParseException e) {
            assertNotNull(e.getMessage());
        }
    }
}
