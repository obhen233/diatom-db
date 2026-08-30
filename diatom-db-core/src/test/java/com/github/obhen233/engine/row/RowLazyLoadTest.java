package com.github.obhen233.engine.row;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.common.Config;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.PersistenceMode;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * P25.2 表级懒加载测试（row_mem）：启动只读表目录（catalog），行数据首次访问时才从
 * per-table 快照 + 该表 AOF 加载。验证：schema/表清单不触发加载、首次访问加载正确、
 * 多表互不干扰、checkpoint 只快照脏表并截断各自 AOF。
 */
public class RowLazyLoadTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static Schema users() {
        return new Schema("users", Arrays.asList(
                new Schema.Column("id", DataType.BIGINT, false),
                new Schema.Column("name", DataType.VARCHAR, false),
                new Schema.Column("age", DataType.INT, true)), 0);
    }

    private static Row user(long id, String name, int age) {
        Row r = new Row(new PK(ByteUtil.longToBytes(id)), 3);
        r.set(0, ByteUtil.longToBytes(id));
        r.set(1, name.getBytes(StandardCharsets.UTF_8));
        r.set(2, ByteUtil.intToBytes(age));
        return r;
    }

    private static StorageEngine open(Path dir, String mode) throws IOException {
        Config cfg = new Config();
        cfg.set(PersistenceMode.KEY, mode);
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(new EngineContext.Builder().dbPath(dir).config(cfg).build());
        return e;
    }

    private static void insertUsers(StorageEngine e, long from, long to) throws IOException {
        for (long i = from; i <= to; i++) {
            e.insert("users", user(i, "u" + i, (int) (i % 50)));
        }
    }

    private static void assertUser(StorageEngine e, long id, String name, int age) {
        Row got = e.get("users", new PK(ByteUtil.longToBytes(id)));
        assertNotNull("row " + id + " should exist", got);
        assertArrayEquals(name.getBytes(StandardCharsets.UTF_8), got.get(1));
        assertArrayEquals(ByteUtil.intToBytes(age), got.get(2));
    }

    /** 启动不加载行数据：schema/表清单就绪，首次访问才触发加载。 */
    @Test
    public void testStartupDoesNotLoadRowData() throws IOException {
        Path dir = temp.newFolder().toPath();
        StorageEngine e = open(dir, "both");
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
        } finally {
            e.close();
        }
        assertTrue("AOF 文件存在", Files.exists(RowMemoryEngine.aofFile(dir, "users")));
        assertFalse("未 checkpoint 不应有快照", Files.exists(Snapshot.snapshotFile(dir)));

        StorageEngine e2 = open(dir, "both");
        try {
            RowMemoryEngine rm = (RowMemoryEngine) e2;
            // schema / 表清单来自 catalog，不触发行数据加载
            assertEquals("users", e2.schema("users").tableName());
            assertTrue(e2.tableNames().contains("users"));
            assertFalse("schema 查询不应触发加载", rm.isLoaded("users"));
            // 首次访问触发加载
            assertEquals(5, e2.rowCount("users"));
            assertTrue("rowCount 后应已加载", rm.isLoaded("users"));
            assertUser(e2, 3, "u3", 3);
        } finally {
            e2.close();
        }
    }

    /** AOF-only 模式懒加载：无快照，首次访问全量重放该表 AOF。 */
    @Test
    public void testLazyLoadFromAofOnly() throws IOException {
        Path dir = temp.newFolder().toPath();
        StorageEngine e = open(dir, "aof");
        try {
            e.createTable(users());
            insertUsers(e, 1, 10);
        } finally {
            e.close();
        }
        assertFalse("aof 模式不应有快照", Files.exists(Snapshot.snapshotFile(dir)));

        StorageEngine e2 = open(dir, "aof");
        try {
            RowMemoryEngine rm = (RowMemoryEngine) e2;
            assertFalse("重开后未加载", rm.isLoaded("users"));
            assertEquals(10, e2.rowCount("users"));
            assertTrue("首次访问后已加载", rm.isLoaded("users"));
            assertUser(e2, 10, "u10", 10);
        } finally {
            e2.close();
        }
    }

    /** BOTH 模式懒加载：快照为基 + 该表 AOF tail（水位剪枝）。 */
    @Test
    public void testLazyLoadSnapshotPlusAofTail() throws IOException {
        Path dir = temp.newFolder().toPath();
        StorageEngine e = open(dir, "both");
        try {
            e.createTable(users());
            insertUsers(e, 1, 100);
            e.checkpoint();            // 快照 100 行 + 截断 AOF
            insertUsers(e, 101, 150);  // AOF tail 50 行
        } finally {
            e.close();
        }
        assertTrue(Files.exists(Snapshot.snapshotFile(dir, "users")));

        StorageEngine e2 = open(dir, "both");
        try {
            RowMemoryEngine rm = (RowMemoryEngine) e2;
            assertFalse("重开后未加载", rm.isLoaded("users"));
            assertEquals(150, e2.rowCount("users"));
            assertUser(e2, 1, "u1", 1);     // 来自快照
            assertUser(e2, 150, "u150", 0); // 来自 AOF tail
        } finally {
            e2.close();
        }
    }

    /** 多表：只访问 t1 时 t2 保持未加载，互不干扰。 */
    @Test
    public void testMultipleTablesLoadIndependently() throws IOException {
        Path dir = temp.newFolder().toPath();
        StorageEngine e = open(dir, "both");
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
            e.createTable(new Schema("orders", Arrays.asList(
                    new Schema.Column("id", DataType.BIGINT, false)), 0));
            Row order = new Row(new PK(ByteUtil.longToBytes(1L)), 1);
            order.set(0, ByteUtil.longToBytes(1L));
            e.insert("orders", order);
        } finally {
            e.close();
        }

        StorageEngine e2 = open(dir, "both");
        try {
            RowMemoryEngine rm = (RowMemoryEngine) e2;
            assertEquals(2, e2.tableNames().size());
            assertFalse(rm.isLoaded("users"));
            assertFalse(rm.isLoaded("orders"));
            assertEquals(5, e2.rowCount("users")); // 只加载 users
            assertTrue(rm.isLoaded("users"));
            assertFalse("orders 应仍保持未加载", rm.isLoaded("orders"));
            assertEquals(1, e2.rowCount("orders")); // 访问 orders 才加载
            assertTrue(rm.isLoaded("orders"));
        } finally {
            e2.close();
        }
    }

    /** checkpoint 只快照脏表并截断该表 AOF（未改动表不动）。 */
    @Test
    public void testCheckpointOnlyDirtyTables() throws IOException {
        Path dir = temp.newFolder().toPath();
        StorageEngine e = open(dir, "both");
        try {
            e.createTable(users());
            insertUsers(e, 1, 20);
            e.checkpoint();
            assertTrue(Files.exists(Snapshot.snapshotFile(dir, "users")));
            assertFalse("快照后 AOF 已截断", Files.exists(RowMemoryEngine.aofFile(dir, "users"))
                    && Files.size(RowMemoryEngine.aofFile(dir, "users")) > 0);
        } finally {
            e.close();
        }
    }

    /** snapshot 模式懒加载忽略 AOF：aof 写出的数据在 snapshot 重开下不可见。 */
    @Test
    public void testSnapshotModeLazyLoadIgnoresAof() throws IOException {
        Path dir = temp.newFolder().toPath();
        StorageEngine e = open(dir, "aof");
        try {
            e.createTable(users());
            insertUsers(e, 1, 3);
        } finally {
            e.close();
        }
        // 同目录用 snapshot 模式重开：schema 来自 catalog，但行数据只读 .snap（无）→ 0 行
        StorageEngine e2 = open(dir, "snapshot");
        try {
            assertEquals("users", e2.schema("users").tableName());
            assertEquals("snapshot 重开忽略 AOF-only 数据", 0, e2.rowCount("users"));
        } finally {
            e2.close();
        }
    }

    /** 懒加载后数据可继续写入，且重开一致（加载态表与新建表等价）。 */
    @Test
    public void testWriteAfterLazyLoad() throws IOException {
        Path dir = temp.newFolder().toPath();
        StorageEngine e = open(dir, "both");
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
        } finally {
            e.close();
        }

        StorageEngine e2 = open(dir, "both");
        try {
            assertEquals(5, e2.rowCount("users")); // 触发加载
            insertUsers(e2, 6, 8);
            e2.checkpoint();
        } finally {
            e2.close();
        }

        StorageEngine e3 = open(dir, "both");
        try {
            assertEquals(8, e3.rowCount("users"));
            assertUser(e3, 8, "u8", 8);
            List<String> names = e3.tableNames();
            assertTrue(names.contains("users"));
        } finally {
            e3.close();
        }
    }
}
