package com.github.obhen233.exec;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.column.ColumnDiskEngine;
import com.github.obhen233.engine.column.ColumnMemoryEngine;
import com.github.obhen233.engine.row.RowDiskEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;
import com.github.obhen233.engine.row.RowMvccEngine;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import com.github.obhen233.type.constraint.PartitionDef;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P26 分区测试：分区路由函数（PartitionDef.partitionOf）、row_mem 分区表 SQL 透明读写 +
 * 重启持久化、分区键须为主键列校验、其余引擎拒收分区表。
 */
public class PartitionTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    // ==================== 分区路由函数 ====================

    @Test
    public void testPartitionOfHash() {
        PartitionDef p = new PartitionDef(PartitionDef.Type.HASH, "id", 4);
        for (int i = 0; i < 1000; i++) {
            int id = p.partitionOf(i);
            if (id < 0 || id >= 4) {
                fail("partition out of range: " + id);
            }
            assertEquals("deterministic for id " + i, id, p.partitionOf(i));
        }
        assertEquals(0, p.partitionOf(null)); // NULL → 分区 0
    }

    @Test
    public void testPartitionOfKeyEqualsHash() {
        PartitionDef key = new PartitionDef(PartitionDef.Type.KEY, "id", 3);
        PartitionDef hash = new PartitionDef(PartitionDef.Type.HASH, "id", 3);
        for (int i = 0; i < 500; i++) {
            assertEquals(key.partitionOf(i), hash.partitionOf(i));
        }
    }

    @Test
    public void testPartitionOfRangeClamp() {
        PartitionDef p = new PartitionDef(PartitionDef.Type.RANGE, "id", 4);
        assertEquals(0, p.partitionOf(-5));   // 负数 → 0
        assertEquals(0, p.partitionOf(0));
        assertEquals(1, p.partitionOf(1));
        assertEquals(3, p.partitionOf(999));  // 超上界夹到 n-1
        assertEquals(0, p.partitionOf(null));
    }

    @Test
    public void testPartitionOfSingle() {
        PartitionDef p = new PartitionDef(PartitionDef.Type.HASH, "id", 1);
        assertEquals(0, p.partitionOf(42));
        assertEquals(0, p.partitionOf(null));
    }

    // ==================== row_mem SQL 行为 ====================

    @Test
    public void testPartitionedTableCrudTransparent() throws Exception {
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        Executor ex = new Executor(e);
        ex.execute("CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR) PARTITION BY HASH(id) PARTITIONS 4");
        for (int i = 0; i < 40; i++) {
            ex.execute("INSERT INTO t VALUES (" + i + ", 'v" + i + "')");
        }
        assertEquals(40L, ((Long) single(ex, "SELECT COUNT(*) FROM t", 0)).longValue());
        assertEquals("v7", single(ex, "SELECT v FROM t WHERE id = 7", 0)); // 点查路由
        assertEquals(7L, single(ex, "SELECT id FROM t WHERE id = 7", 0));
        ex.close();
        e.close();
    }

    @Test
    public void testPartitionedTableRestartPersists() throws Exception {
        Path dir = temp.newFolder().toPath();
        StorageEngine e1 = RowMemoryEngine.factory().create();
        e1.open(EngineContext.of(dir));
        Executor ex1 = new Executor(e1);
        ex1.execute("CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR) PARTITION BY HASH(id) PARTITIONS 4");
        for (int i = 0; i < 25; i++) {
            ex1.execute("INSERT INTO t VALUES (" + i + ", 'v" + i + "')");
        }
        ex1.close();
        e1.close();

        StorageEngine e2 = RowMemoryEngine.factory().create();
        e2.open(EngineContext.of(dir));
        Executor ex2 = new Executor(e2);
        assertEquals(25L, ((Long) single(ex2, "SELECT COUNT(*) FROM t", 0)).longValue());
        assertEquals("v19", single(ex2, "SELECT v FROM t WHERE id = 19", 0));
        ex2.close();
        e2.close();
    }

    @Test
    public void testPartitionColumnMustBePrimaryKey() throws Exception {
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR) PARTITION BY HASH(v) PARTITIONS 4");
            fail("expected partition column must be primary key column");
        } catch (IllegalArgumentException ex2) {
            assertTrue("message should mention partition column must be primary key: "
                    + ex2.getMessage(),
                    ex2.getMessage().contains("partition column must be the primary key column"));
        }
        ex.close();
        e.close();
    }

    @Test
    public void testRangePartitionedCrud() throws Exception {
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        Executor ex = new Executor(e);
        ex.execute("CREATE TABLE t (id BIGINT PRIMARY KEY) PARTITION BY RANGE(id) PARTITIONS 8");
        ex.execute("INSERT INTO t VALUES (0), (1), (7), (8), (100), (-3)");
        assertEquals(6L, ((Long) single(ex, "SELECT COUNT(*) FROM t", 0)).longValue());
        assertEquals(8L, single(ex, "SELECT id FROM t WHERE id = 8", 0));
        ex.close();
        e.close();
    }

    // ==================== 其余引擎拒收 ====================

    @Test
    public void testOtherEnginesRejectPartitioned() throws Exception {
        for (StorageEngine engine : Arrays.asList(
                RowDiskEngine.factory().create(),
                RowMvccEngine.factory().create(),
                ColumnMemoryEngine.factory().create(),
                ColumnDiskEngine.factory().create())) {
            try {
                engine.open(EngineContext.of(temp.newFolder().toPath()));
                Schema partitioned = new Schema("pt", Collections.singletonList(
                        new Schema.Column("id", DataType.BIGINT)), 0, null, null,
                        new PartitionDef(PartitionDef.Type.HASH, "id", 4));
                try {
                    engine.createTable(partitioned);
                    fail("expected partitioned table rejection from " + engine.engineName());
                } catch (UnsupportedOperationException e) {
                    if (!e.getMessage().contains("partitioned tables not supported")) {
                        fail("wrong rejection message from " + engine.engineName() + ": " + e.getMessage());
                    }
                }
            } finally {
                engine.close();
            }
        }
    }

    private static Object single(Executor ex, String sql, int col) {
        QueryResult r = ex.execute(sql);
        assertEquals("expected exactly one row", 1, r.rowCount());
        return r.value(0, col);
    }
}
