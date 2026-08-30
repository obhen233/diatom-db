package com.github.obhen233.engine.row;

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
 * RowMemoryEngine 集成测试：CRUD、扫描/过滤/投影、重启恢复（AOF-only / 快照+AOF tail）、
 * torn write 容忍、自动快照阈值、主键约束、版本号。
 */
public class RowMemoryEngineTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    // ==================== 工具 ====================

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

    private static StorageEngine open(Path dir) throws IOException {
        StorageEngine e = RowMemoryEngine.factory().create();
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

    // ==================== CRUD ====================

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
    public void testScanFilterProjection() throws IOException {
        Path dir = temp.newFolder("scan").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 10));
            e.insert("users", user(2, "b", 40));
            e.insert("users", user(3, "c", 50));
            e.insert("users", user(4, "d", 20));
            e.insert("users", user(5, "e", 60));

            // 过滤 age >= 40（应命中 2/3/5 三行）
            List<Row> filtered = new ArrayList<>();
            try (Cursor c = e.scan("users", row -> ByteUtil.bytesToInt(row.get(2)) >= 40)) {
                while (c.next()) {
                    filtered.add(c.row());
                }
            }
            assertFalse(filtered.isEmpty());
            for (Row r : filtered) {
                assertTrue(ByteUtil.bytesToInt(r.get(2)) >= 40);
            }

            // 投影只取 name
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
                // ok
            }
            assertUser(e, 1, "a", 1); // 原值未被覆盖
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

    @Test
    public void testNoTableErrors() throws IOException {
        Path dir = temp.newFolder("notable").toPath();
        StorageEngine e = open(dir);
        try {
            try {
                e.insert("nope", user(1, "x", 1));
                fail("should throw");
            } catch (IllegalArgumentException expected) {
            }
            assertNull(e.get("nope", new PK(ByteUtil.longToBytes(1))));
            assertEquals(0, e.rowCount("nope"));
        } finally {
            e.close();
        }
    }

    @Test
    public void testCreateTableRequiresPrimaryKey() throws IOException {
        Path dir = temp.newFolder("nopk").toPath();
        StorageEngine e = open(dir);
        try {
            Schema noPk = new Schema("t", Arrays.asList(
                    new Schema.Column("a", DataType.INT, true)), -1);
            try {
                e.createTable(noPk);
                fail("should require primary key");
            } catch (IllegalArgumentException expected) {
            }
        } finally {
            e.close();
        }
    }

    @Test
    public void testDropTable() throws IOException {
        Path dir = temp.newFolder("drop").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1));
            e.dropTable("users");
            assertEquals(0, e.rowCount("users"));
            assertNull(e.get("users", new PK(ByteUtil.longToBytes(1))));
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
        assertFalse("无 checkpoint 时不应有快照", Files.exists(Snapshot.snapshotFile(dir)));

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
            assertTrue(Files.exists(Snapshot.snapshotFile(dir)));
        } finally {
            e.close();
        }

        StorageEngine e2 = open(dir);
        try {
            assertEquals(150, e2.rowCount("users"));
            assertUser(e2, 1, "u1", 1);     // 来自快照
            assertUser(e2, 100, "u100", 0); // 来自快照
            assertUser(e2, 101, "u101", 1); // 来自 AOF tail
            assertUser(e2, 150, "u150", 0); // 来自 AOF tail
        } finally {
            e2.close();
        }
    }

    @Test
    public void testCheckpointTruncatesAof() throws IOException {
        Path dir = temp.newFolder("trunc").toPath();
        StorageEngine e = open(dir);
        long before, after;
        Path aof = RowMemoryEngine.aofFile(dir, "users");
        try {
            e.createTable(users());
            insertUsers(e, 1, 50);
            before = Files.size(aof);
            e.checkpoint();
            after = Files.size(aof);
        } finally {
            e.close();
        }
        assertTrue("checkpoint 后 AOF 应截断变小", after < before);
        // 截断后继续写入再重开，数据仍一致
        StorageEngine e2 = open(dir);
        try {
            assertEquals(50, e2.rowCount("users"));
        } finally {
            e2.close();
        }
    }

    @Test
    public void testTornAofTailRecovery() throws IOException {
        Path dir = temp.newFolder("torn").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
        } finally {
            e.close();
        }
        // 在 AOF 尾部追加一条「残缺帧」（帧头声称 1MB 但无载荷）
        Path aof = RowMemoryEngine.aofFile(dir, "users");
        long size = Files.size(aof);
        Files.write(aof, java.nio.ByteBuffer.allocate(8)
                .putInt(1_000_000).putInt(0).array(),
                java.nio.file.StandardOpenOption.APPEND);

        StorageEngine e2 = open(dir);
        try {
            assertEquals("torn tail 应被丢弃，前 5 条仍恢复", 5, e2.rowCount("users"));
            assertUser(e2, 5, "u5", 5);
            // 截断后的新日志从 0 起，恢复偏移正确
            assertEquals("恢复后 LSN 取自重放记录", 6, e2.currentVersion());
        } finally {
            e2.close();
        }
    }

    @Test
    public void testAutoSnapshotByMutationThreshold() throws IOException {
        Path dir = temp.newFolder("auto").toPath();
        Config cfg = new Config();
        cfg.set(RowMemoryEngine.KEY_SNAPSHOT_MUTATIONS, 3L);
        EngineContext ctx = new EngineContext.Builder().dbPath(dir).config(cfg).build();
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(ctx);
        try {
            e.createTable(users()); // 突变 1
            e.insert("users", user(1, "a", 1)); // 突变 2
            e.insert("users", user(2, "b", 2)); // 突变 3 → 触发快照
            assertTrue("突变达阈值应触发自动快照", Files.exists(Snapshot.snapshotFile(dir)));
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
            e.createTable(users());      // +1
            e.insert("users", user(1, "a", 1)); // +1
            e.update("users", new PK(ByteUtil.longToBytes(1)), user(1, "b", 2)); // +1
            e.delete("users", new PK(ByteUtil.longToBytes(1))); // +1
            long v1 = e.currentVersion();
            assertTrue(v1 > v0);
            assertTrue(v1 - v0 >= 4);
        } finally {
            e.close();
        }
    }

    /**
     * #6 正确性：WAL 先写——AOF append 失败时内存不变（修复前先改内存后 append，
     * 失败会留下磁盘没有的内存行 → 重启幽灵行）。用只读 AOF 注入 append 失败。
     */
    @Test
    public void testAofAppendFailureLeavesMemoryUnchanged() throws Exception {
        Path dir = temp.newFolder("aofFail").toPath();
        RowMemoryEngine e = (RowMemoryEngine) open(dir);
        try {
            e.createTable(users());
            e.insert("users", user(1, "u1", 1));
        } finally {
            e.close();
        }
        // 把 users.aof 置为只读 → 重开后再 append（FileChannel WRITE）会抛 IOException
        Path aof = RowMemoryEngine.aofFile(dir, "users");
        assertTrue(aof.toFile().exists());
        assertTrue("set read-only", aof.toFile().setWritable(false));
        RowMemoryEngine e2 = (RowMemoryEngine) open(dir);
        try {
            // 首条 insert 触发的 loadTable 走 readAll（只读）不受影响；append 时才失败
            try {
                e2.insert("users", user(2, "u2", 2));
                fail("insert must fail when AOF is read-only");
            } catch (IOException expected) {
                // ok：append 失败
            }
            assertNull("append 失败后内存不得出现该行（无幽灵行）",
                    e2.get("users", new PK(ByteUtil.longToBytes(2))));
            assertEquals("append 失败后 rowCount 不变", 1, e2.rowCount("users"));
        } finally {
            e2.close();
        }
    }
}
