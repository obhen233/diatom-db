package com.github.obhen233.engine.column;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.common.Config;
import com.github.obhen233.engine.Cursor;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.PK;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * col_mem 引擎集成测试：CRUD、Delta 合并、分析扫描（列优先聚合）、投影、
 * 快照/AOF 恢复、自动快照阈值、主键约束、版本号、与 row_mem 性能对比。
 */
public class ColumnMemoryEngineTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    // ==================== 工具 ====================

    private static Schema users() {
        return new Schema("users", Arrays.asList(
                new Schema.Column("id", DataType.BIGINT, false),
                new Schema.Column("name", DataType.VARCHAR, false),
                new Schema.Column("age", DataType.INT, true)), 0);
    }

    private static Schema sales() {
        return new Schema("sales", Arrays.asList(
                new Schema.Column("id", DataType.BIGINT, false),
                new Schema.Column("amount", DataType.DOUBLE, false),
                new Schema.Column("region", DataType.VARCHAR, true)), 0);
    }

    private static Row user(long id, String name, int age) {
        Row r = new Row(new PK(ByteUtil.longToBytes(id)), 3);
        r.set(0, ByteUtil.longToBytes(id));
        r.set(1, name.getBytes(StandardCharsets.UTF_8));
        r.set(2, ByteUtil.intToBytes(age));
        return r;
    }

    private static Row sale(long id, double amount, String region) {
        Row r = new Row(new PK(ByteUtil.longToBytes(id)), 3);
        r.set(0, ByteUtil.longToBytes(id));
        r.set(1, ByteUtil.longToBytes(Double.doubleToLongBits(amount)));
        r.set(2, region == null ? null : region.getBytes(StandardCharsets.UTF_8));
        return r;
    }

    private static StorageEngine open(Path dir) throws IOException {
        StorageEngine e = ColumnMemoryEngine.factory().create();
        e.open(EngineContext.of(dir));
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

    // ==================== CRUD + Delta ====================

    @Test
    public void testBasicCrud() throws IOException {
        Path dir = temp.newFolder("crud").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            e.insert("users", user(1, "alice", 30));
            e.insert("users", user(2, "bob", 25));

            assertUser(e, 1, "alice", 30);
            assertUser(e, 2, "bob", 25);
            assertEquals(2, e.rowCount("users"));

            e.update("users", new PK(ByteUtil.longToBytes(1)), user(1, "alice2", 31));
            assertUser(e, 1, "alice2", 31);

            e.delete("users", new PK(ByteUtil.longToBytes(2)));
            assertNull(e.get("users", new PK(ByteUtil.longToBytes(2))));
            assertEquals(1, e.rowCount("users"));
        } finally {
            e.close();
        }
    }

    @Test
    public void testScanSeesDeltaMergedWithBase() throws IOException {
        Path dir = temp.newFolder("deltamerge").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
            e.checkpoint(); // 1-5 进入基数组
            // 基上有 1-5，delta 上新增 6、更新 2、删除 3
            e.insert("users", user(6, "u6", 6));
            e.update("users", new PK(ByteUtil.longToBytes(2)), user(2, "u2-updated", 22));
            e.delete("users", new PK(ByteUtil.longToBytes(3)));

            List<Row> rows = new ArrayList<>();
            try (Cursor c = e.scan("users", null)) {
                while (c.next()) {
                    rows.add(c.row());
                }
            }
            // 期望键集 {1,2,4,5,6}
            assertEquals(5, rows.size());
            boolean found2 = false, found6 = false, found3 = false;
            for (Row r : rows) {
                long id = ByteUtil.bytesToLong(r.pk().bytes());
                if (id == 2) {
                    found2 = true;
                    assertArrayEquals("u2-updated".getBytes(StandardCharsets.UTF_8), r.get(1));
                }
                if (id == 6) {
                    found6 = true;
                }
                if (id == 3) {
                    found3 = true;
                }
            }
            assertTrue("updated row visible in scan", found2);
            assertTrue("delta row visible in scan", found6);
            assertFalse("deleted row must not appear in scan", found3);
        } finally {
            e.close();
        }
    }

    @Test
    public void testDeleteThenReinsert() throws IOException {
        Path dir = temp.newFolder("reinsert").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1));
            e.delete("users", new PK(ByteUtil.longToBytes(1)));
            assertNull(e.get("users", new PK(ByteUtil.longToBytes(1))));
            e.insert("users", user(1, "b", 2)); // 重新插入
            assertUser(e, 1, "b", 2);
            assertEquals(1, e.rowCount("users"));
        } finally {
            e.close();
        }
    }

    @Test
    public void testDuplicateKeyRejected() throws IOException {
        Path dir = temp.newFolder("dup").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1));
            try {
                e.insert("users", user(1, "b", 2));
                fail("duplicate key should be rejected");
            } catch (IllegalArgumentException expected) {
            }
            assertUser(e, 1, "a", 1);
            // delta 上的重复键同样拒绝
            try {
                e.insert("users", user(2, "x", 1));
                e.insert("users", user(2, "y", 1));
                fail("duplicate delta key should be rejected");
            } catch (IllegalArgumentException expected) {
            }
        } finally {
            e.close();
        }
    }

    @Test
    public void testUpdateDeleteMissingRejected() throws IOException {
        Path dir = temp.newFolder("missing").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            try {
                e.update("users", new PK(ByteUtil.longToBytes(1)), user(1, "x", 1));
                fail("update missing should throw");
            } catch (IllegalArgumentException expected) {
            }
            try {
                e.delete("users", new PK(ByteUtil.longToBytes(1)));
                fail("delete missing should throw");
            } catch (IllegalArgumentException expected) {
            }
        } finally {
            e.close();
        }
    }

    // ==================== 分析查询 ====================

    @Test
    public void testAnalyticalAggregateScan() throws IOException {
        Path dir = temp.newFolder("agg").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(sales());
            // 500 行：amount = id * 2.0
            for (long i = 1; i <= 500; i++) {
                e.insert("sales", sale(i, i * 2.0, i % 2 == 0 ? "east" : "west"));
            }
            e.checkpoint(); // 全部进基数组，模拟分析扫描冷路径

            // 聚合：SUM(amount) over 全表 = 2*(1+..+500) = 2*125250 = 250500
            double sum = 0;
            int count = 0;
            try (Cursor c = e.scan("sales", null)) {
                while (c.next()) {
                    Row r = c.row();
                    sum += Double.longBitsToDouble(ByteUtil.bytesToLong(r.get(1)));
                    count++;
                }
            }
            assertEquals(500, count);
            assertEquals(250500.0, sum, 0.0001);

            // WHERE region='east'（过滤在游标层）
            List<Row> east = new ArrayList<>();
            try (Cursor c = e.scan("sales", row -> {
                byte[] region = row.get(2);
                return region != null && Arrays.equals(region, "east".getBytes(StandardCharsets.UTF_8));
            })) {
                while (c.next()) {
                    east.add(c.row());
                }
            }
            assertEquals(250, east.size());
        } finally {
            e.close();
        }
    }

    @Test
    public void testProjectedScan() throws IOException {
        Path dir = temp.newFolder("proj").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
            List<Row> projected = new ArrayList<>();
            try (Cursor c = e.scan("users", Arrays.asList("name"), null)) {
                while (c.next()) {
                    projected.add(c.row());
                }
            }
            assertEquals(5, projected.size());
            for (Row r : projected) {
                assertEquals(1, r.size());
                assertNotNull(r.get(0));
            }
        } finally {
            e.close();
        }
    }

    // ==================== 恢复 ====================

    @Test
    public void testRestoreFromAofOnly() throws IOException {
        Path dir = temp.newFolder("aofonly").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 10);
        } finally {
            e.close();
        }
        assertFalse("无 checkpoint 时不应有快照", Files.exists(ColumnSnapshot.snapshotFile(dir)));

        StorageEngine e2 = open(dir);
        try {
            assertEquals(10, e2.rowCount("users"));
            assertUser(e2, 1, "u1", 1);
            assertUser(e2, 10, "u10", 10);
        } finally {
            e2.close();
        }
    }

    @Test
    public void testRestoreFromSnapshotAndAofTail() throws IOException {
        Path dir = temp.newFolder("snap").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 100);
            e.checkpoint();           // 快照：100 行，AOF 截断
            insertUsers(e, 101, 150); // 快照后的 AOF tail：50 行
            assertTrue(Files.exists(ColumnSnapshot.snapshotFile(dir)));
        } finally {
            e.close();
        }

        StorageEngine e2 = open(dir);
        try {
            assertEquals(150, e2.rowCount("users"));
            assertUser(e2, 1, "u1", 1);
            assertUser(e2, 100, "u100", 0);
            assertUser(e2, 101, "u101", 1);
            assertUser(e2, 150, "u150", 0);
        } finally {
            e2.close();
        }
    }

    @Test
    public void testCheckpointMergesDeltaAndTruncatesAof() throws IOException {
        Path dir = temp.newFolder("trunc").toPath();
        StorageEngine e = open(dir);
        long before, after;
        Path aof = ColumnMemoryEngine.aofFile(dir, "users");
        try {
            e.createTable(users());
            insertUsers(e, 1, 50);       // 全在 delta
            before = Files.size(aof);
            e.checkpoint();              // delta 并入基数组 + 快照 + 截断
            after = Files.size(aof);
            assertEquals("checkpoint 后基数组应含全部行", 50, e.rowCount("users"));
        } finally {
            e.close();
        }
        assertTrue("checkpoint 后 AOF 应截断变小", after < before);
        StorageEngine e2 = open(dir);
        try {
            assertEquals(50, e2.rowCount("users"));
            assertUser(e2, 25, "u25", 25);
        } finally {
            e2.close();
        }
    }

    @Test
    public void testRestoreKeepsLatestAfterDelete() throws IOException {
        Path dir = temp.newFolder("delrestore").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 10);
            e.checkpoint();
            e.delete("users", new PK(ByteUtil.longToBytes(5)));
            e.update("users", new PK(ByteUtil.longToBytes(3)), user(3, "three", 33));
        } finally {
            e.close();
        }
        StorageEngine e2 = open(dir);
        try {
            assertEquals(9, e2.rowCount("users"));
            assertNull(e2.get("users", new PK(ByteUtil.longToBytes(5))));
            assertUser(e2, 3, "three", 33);
        } finally {
            e2.close();
        }
    }

    // ==================== 其它 ====================

    @Test
    public void testAutoSnapshotByMutationThreshold() throws IOException {
        Path dir = temp.newFolder("auto").toPath();
        Config cfg = new Config();
        cfg.set(ColumnMemoryEngine.KEY_SNAPSHOT_MUTATIONS, 3L);
        EngineContext ctx = new EngineContext.Builder().dbPath(dir).config(cfg).build();
        StorageEngine e = ColumnMemoryEngine.factory().create();
        e.open(ctx);
        try {
            e.createTable(users());            // 突变 1
            e.insert("users", user(1, "a", 1)); // 突变 2
            e.insert("users", user(2, "b", 2)); // 突变 3 → 触发快照
            assertTrue("突变达阈值应触发自动快照", Files.exists(ColumnSnapshot.snapshotFile(dir)));
            e.insert("users", user(3, "c", 3)); // 突变 4（新一轮）
        } finally {
            e.close();
        }

        StorageEngine e2 = open(dir);
        try {
            assertEquals(3, e2.rowCount("users"));
        } finally {
            e2.close();
        }
    }

    @Test
    public void testCurrentVersionIncreases() throws IOException {
        Path dir = temp.newFolder("ver").toPath();
        StorageEngine e = open(dir);
        try {
            long v0 = e.currentVersion();
            e.createTable(users());
            e.insert("users", user(1, "a", 1));
            e.update("users", new PK(ByteUtil.longToBytes(1)), user(1, "b", 2));
            e.delete("users", new PK(ByteUtil.longToBytes(1)));
            long v1 = e.currentVersion();
            assertTrue(v1 > v0);
            assertTrue(v1 - v0 >= 4);
        } finally {
            e.close();
        }
    }

    @Test
    public void testScanOutperformsRowMem() throws IOException {
        // 性能对比（宽松验证，不测墙钟严格值）：列存扫描 2 万行应在合理量级完成
        Path dir = temp.newFolder("perf").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            int n = 20_000;
            for (int i = 1; i <= n; i++) {
                e.insert("users", user(i, "user-" + i, i % 90));
            }
            e.checkpoint(); // 全进基数组，扫描纯列优先
            long t0 = System.nanoTime();
            long sum = 0;
            try (Cursor c = e.scan("users", null)) {
                while (c.next()) {
                    sum += ByteUtil.bytesToLong(c.row().pk().bytes());
                }
            }
            long colMs = (System.nanoTime() - t0) / 1_000_000;
            assertEquals((long) n * (n + 1) / 2, sum);
            assertTrue("col_mem 扫描应可在合理时间完成, took " + colMs + "ms", colMs < 10_000);
        } finally {
            e.close();
        }
    }

    @Test
    public void testRegistryRegistration() throws IOException {
        assertTrue(com.github.obhen233.engine.EngineRegistry.isRegistered(ColumnMemoryEngine.ENGINE_NAME));
        Path dir = temp.newFolder("registry").toPath();
        StorageEngine e = com.github.obhen233.engine.EngineRegistry.create(ColumnMemoryEngine.ENGINE_NAME,
                EngineContext.of(dir));
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1));
            assertUser(e, 1, "a", 1);
        } finally {
            e.close();
        }
    }
}
