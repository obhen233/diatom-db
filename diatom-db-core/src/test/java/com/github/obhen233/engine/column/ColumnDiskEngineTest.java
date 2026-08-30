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
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * col_disk 引擎集成测试：CRUD、Delta 立即可见 + 合并查询、Delete Bitmap、Compaction、
 * 崩溃恢复（Manifest + WAL）、Zone Map、压缩率、块文件生命周期。
 */
public class ColumnDiskEngineTest {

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
                new Schema.Column("region", DataType.VARCHAR, true),
                new Schema.Column("amount", DataType.BIGINT, false)), 0);
    }

    private static Row user(long id, String name, int age) {
        Row r = new Row(new PK(ByteUtil.longToBytes(id)), 3);
        r.set(0, ByteUtil.longToBytes(id));
        r.set(1, name.getBytes(StandardCharsets.UTF_8));
        r.set(2, ByteUtil.intToBytes(age));
        return r;
    }

    private static Row sale(long id, String region, long amount) {
        Row r = new Row(new PK(ByteUtil.longToBytes(id)), 3);
        r.set(0, ByteUtil.longToBytes(id));
        r.set(1, region == null ? null : region.getBytes(StandardCharsets.UTF_8));
        r.set(2, ByteUtil.longToBytes(amount));
        return r;
    }

    private static StorageEngine open(Path dir) throws IOException {
        StorageEngine e = ColumnDiskEngine.factory().create();
        e.open(EngineContext.of(dir));
        return e;
    }

    private static StorageEngine open(Path dir, Config cfg) throws IOException {
        StorageEngine e = ColumnDiskEngine.factory().create();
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
    public void testDuplicateAndMissing() throws IOException {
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
            try {
                e.update("users", new PK(ByteUtil.longToBytes(9)), user(9, "x", 1));
                fail("update missing should throw");
            } catch (IllegalArgumentException expected) {
            }
            try {
                e.delete("users", new PK(ByteUtil.longToBytes(9)));
                fail("delete missing should throw");
            } catch (IllegalArgumentException expected) {
            }
        } finally {
            e.close();
        }
    }

    // ==================== Delta + 合并 ====================

    @Test
    public void testDeltaImmediatelyVisibleAndMerged() throws IOException {
        Path dir = temp.newFolder("deltavisible").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
            e.checkpoint(); // 1-5 进块
            e.insert("users", user(6, "u6", 6));       // delta
            e.update("users", new PK(ByteUtil.longToBytes(2)), user(2, "u2-new", 22)); // delta 覆盖基
            e.delete("users", new PK(ByteUtil.longToBytes(3)));                        // delta 删除基

            // 点查：delta 覆盖可见
            assertUser(e, 2, "u2-new", 22);
            assertUser(e, 6, "u6", 6);
            assertNull(e.get("users", new PK(ByteUtil.longToBytes(3))));

            // 合并扫描：{1,2,4,5,6}
            Set<Long> ids = new HashSet<>();
            try (Cursor c = e.scan("users", null)) {
                while (c.next()) {
                    ids.add(ByteUtil.bytesToLong(c.row().pk().bytes()));
                }
            }
            assertEquals(new HashSet<>(Arrays.asList(1L, 2L, 4L, 5L, 6L)), ids);
            assertEquals(5, e.rowCount("users"));
        } finally {
            e.close();
        }
    }

    @Test
    public void testUpdateWritesNewVersionAfterCheckpoint() throws IOException {
        Path dir = temp.newFolder("newversion").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 3);
            e.checkpoint(); // 块 A：1,2,3
            e.update("users", new PK(ByteUtil.longToBytes(2)), user(2, "updated", 99));
            e.checkpoint(); // flush → 块 B：2-updated；块 A 中 2 变陈旧

            ColumnDiskTable t = ((ColumnDiskEngine) e).tableState("users");
            assertEquals("应有 2 个块（旧 + 新版本）", 2, t.blocks.size());

            assertUser(e, 2, "updated", 99); // 点查返回最新
            // 合并扫描：只返回 3 行，且 2 是新值
            List<Row> rows = new ArrayList<>();
            try (Cursor c = e.scan("users", null)) {
                while (c.next()) {
                    rows.add(c.row());
                }
            }
            assertEquals(3, rows.size());
            for (Row r : rows) {
                if (ByteUtil.bytesToLong(r.pk().bytes()) == 2) {
                    assertArrayEquals("updated".getBytes(StandardCharsets.UTF_8), r.get(1));
                }
            }
        } finally {
            e.close();
        }
    }

    @Test
    public void testDeleteBitmapAfterCheckpoint() throws IOException {
        Path dir = temp.newFolder("delbitmap").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 10);
            e.checkpoint();
            e.delete("users", new PK(ByteUtil.longToBytes(4)));
            e.delete("users", new PK(ByteUtil.longToBytes(7)));
            ColumnDiskTable t = ((ColumnDiskEngine) e).tableState("users");
            assertTrue("Delete Bitmap 应记录删除", t.deletedPks.contains(new PK(ByteUtil.longToBytes(4))));
            assertEquals(8, e.rowCount("users"));
            assertNull(e.get("users", new PK(ByteUtil.longToBytes(4))));
        } finally {
            e.close();
        }
    }

    // ==================== Compaction ====================

    @Test
    public void testCompactionRemovesOldVersions() throws IOException {
        Path dir = temp.newFolder("compact").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 50);
            e.checkpoint();
            // 大量更新 + 删除，产生多版本块
            for (long i = 1; i <= 50; i++) {
                e.update("users", new PK(ByteUtil.longToBytes(i)), user(i, "v2-" + i, (int) (i * 2)));
            }
            e.checkpoint();
            for (long i = 1; i <= 10; i++) {
                e.delete("users", new PK(ByteUtil.longToBytes(i)));
            }
            e.checkpoint();

            ColumnDiskTable before = ((ColumnDiskEngine) e).tableState("users");
            assertTrue("更新应产生多个块", before.blocks.size() >= 2);

            // 合并后 40 行正确
            assertEquals(40, e.rowCount("users"));
            assertUser(e, 11, "v2-11", 22);
            assertNull(e.get("users", new PK(ByteUtil.longToBytes(1))));

            // 手动 compact
            ((ColumnDiskEngine) e).compact("users");
            ColumnDiskTable after = ((ColumnDiskEngine) e).tableState("users");
            assertEquals("compact 后应只剩 1 个块", 1, after.blocks.size());
            assertTrue("compact 后删除位图应清空", after.deletedPks.isEmpty());
            assertEquals(40, e.rowCount("users"));
            assertUser(e, 11, "v2-11", 22);
            assertUser(e, 50, "v2-50", 100);
            assertNull(e.get("users", new PK(ByteUtil.longToBytes(10))));
            assertEquals(40, countRows(e, "users"));
        } finally {
            e.close();
        }
    }

    private static int countRows(StorageEngine e, String table) {
        int c = 0;
        try (Cursor cur = e.scan(table, null)) {
            while (cur.next()) {
                c++;
            }
        }
        return c;
    }

    @Test
    public void testCompactionAfterRestore() throws IOException {
        Path dir = temp.newFolder("compactrestore").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 30);
            e.checkpoint();
            for (long i = 1; i <= 30; i++) {
                e.update("users", new PK(ByteUtil.longToBytes(i)), user(i, "c-" + i, (int) i));
            }
            e.checkpoint();
            ((ColumnDiskEngine) e).compact("users");
        } finally {
            e.close();
        }
        StorageEngine e2 = open(dir);
        try {
            assertEquals(30, e2.rowCount("users"));
            assertUser(e2, 15, "c-15", 15);
            ColumnDiskTable t = ((ColumnDiskEngine) e2).tableState("users");
            assertEquals(1, t.blocks.size());
        } finally {
            e2.close();
        }
    }

    // ==================== 崩溃恢复 ====================

    @Test
    public void testRecoveryFromWalOnly() throws IOException {
        Path dir = temp.newFolder("walonly").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 20);
            e.update("users", new PK(ByteUtil.longToBytes(5)), user(5, "five", 55));
            e.delete("users", new PK(ByteUtil.longToBytes(10)));
        } finally {
            e.close();
        }
        assertFalse("无 checkpoint 不应有目录", Files.exists(ColumnCatalog.catalogFile(dir)));

        StorageEngine e2 = open(dir);
        try {
            assertEquals(19, e2.rowCount("users"));
            assertUser(e2, 5, "five", 55);
            assertNull(e2.get("users", new PK(ByteUtil.longToBytes(10))));
        } finally {
            e2.close();
        }
    }

    @Test
    public void testRecoveryFromManifestAndWalTail() throws IOException {
        Path dir = temp.newFolder("manifest").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 100);
            e.checkpoint();           // Manifest：100 行
            insertUsers(e, 101, 120); // WAL tail：20 行
            e.update("users", new PK(ByteUtil.longToBytes(50)), user(50, "fifty", 50));
            e.delete("users", new PK(ByteUtil.longToBytes(3)));
        } finally {
            e.close();
        }
        assertTrue(Files.exists(ColumnCatalog.catalogFile(dir)));

        StorageEngine e2 = open(dir);
        try {
            assertEquals(119, e2.rowCount("users")); // 120 行 - 删除的 3
            assertUser(e2, 1, "u1", 1);      // 来自 Manifest 块
            assertUser(e2, 100, "u100", 0);  // 来自 Manifest 块
            assertUser(e2, 101, "u101", 1);  // 来自 WAL tail
            assertUser(e2, 50, "fifty", 50); // tail 覆盖
            assertNull(e2.get("users", new PK(ByteUtil.longToBytes(3)))); // tail 删除
        } finally {
            e2.close();
        }
    }

    @Test
    public void testRecoveryAcrossMultipleCheckpoints() throws IOException {
        Path dir = temp.newFolder("multickpt").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 10);
            e.checkpoint();
            for (long i = 1; i <= 10; i++) {
                e.update("users", new PK(ByteUtil.longToBytes(i)), user(i, "m-" + i, (int) (i + 100)));
            }
            e.checkpoint();
            e.delete("users", new PK(ByteUtil.longToBytes(2)));
            e.insert("users", user(11, "eleven", 11));
        } finally {
            e.close();
        }
        StorageEngine e2 = open(dir);
        try {
            assertEquals(10, e2.rowCount("users")); // 1..10（2 删）+ 11 = 10
            assertUser(e2, 1, "m-1", 101);
            assertUser(e2, 10, "m-10", 110);
            assertUser(e2, 11, "eleven", 11);
            assertNull(e2.get("users", new PK(ByteUtil.longToBytes(2))));
        } finally {
            e2.close();
        }
    }

    // ==================== Zone Map / 压缩 ====================

    @Test
    public void testZoneMapAndCompression() throws IOException {
        Path dir = temp.newFolder("zonemap").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(sales());
            // 低基数列 region 重复 + 数值相近 amount → DICT/RLE/Delta 压缩
            for (long i = 1; i <= 500; i++) {
                e.insert("sales", sale(i, i % 2 == 0 ? "east" : "west", i + 1000));
            }
            e.checkpoint();
            ColumnDiskTable t = ((ColumnDiskEngine) e).tableState("sales");
            assertEquals(1, t.blocks.size());
            BaseBlock b = t.blocks.get(0);
            assertNotNull("Zone Map pkMin 不应为 null", b.pkMin);
            assertNotNull("Zone Map pkMax 不应为 null", b.pkMax);
            assertEquals(1L, ByteUtil.bytesToLong(b.pkMin));
            assertEquals(500L, ByteUtil.bytesToLong(b.pkMax));

            // 压缩率：块文件应远小于原始行字节和
            Path blockFile = ColumnCatalog.blockFile(dir, b.blockId);
            long fileSize = Files.size(blockFile);
            long rawSize = 0;
            try (Cursor c = e.scan("sales", null)) {
                while (c.next()) {
                    Row r = c.row();
                    rawSize += r.pk().bytes().length + r.get(1).length + r.get(2).length;
                }
            }
            assertTrue("压缩块应显著小于原始数据: file=" + fileSize + " raw=" + rawSize,
                    fileSize * 2 < rawSize);

            // 分析扫描正确
            long sum = 0;
            int count = 0;
            try (Cursor c = e.scan("sales", null)) {
                while (c.next()) {
                    sum += ByteUtil.bytesToLong(c.row().get(2));
                    count++;
                }
            }
            assertEquals(500, count);
            long expect = 0;
            for (long i = 1; i <= 500; i++) {
                expect += i + 1000;
            }
            assertEquals(expect, sum);
        } finally {
            e.close();
        }
    }

    // ==================== 其它 ====================

    @Test
    public void testAutoCheckpointByMutationThreshold() throws IOException {
        Path dir = temp.newFolder("auto").toPath();
        Config cfg = new Config();
        cfg.set(ColumnDiskEngine.KEY_CHECKPOINT_MUTATIONS, 3L);
        StorageEngine e = open(dir, cfg);
        try {
            e.createTable(users());            // 突变 1
            e.insert("users", user(1, "a", 1)); // 突变 2
            e.insert("users", user(2, "b", 2)); // 突变 3 → 触发 checkpoint
            assertTrue("突变达阈值应触发 checkpoint（目录已写）",
                    Files.exists(ColumnCatalog.catalogFile(dir)));
            e.insert("users", user(3, "c", 3)); // 突变 4
        } finally {
            e.close();
        }
        StorageEngine e2 = open(dir);
        try {
            assertEquals(3, e2.rowCount("users"));
            assertUser(e2, 3, "c", 3);
        } finally {
            e2.close();
        }
    }

    @Test
    public void testDropTableRemovesBlockFiles() throws IOException {
        Path dir = temp.newFolder("drop").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 10);
            e.checkpoint();
            ColumnDiskTable t = ((ColumnDiskEngine) e).tableState("users");
            long blockId = t.blocks.get(0).blockId;
            Path blockFile = ColumnCatalog.blockFile(dir, blockId);
            assertTrue(Files.exists(blockFile));
            e.dropTable("users");
            assertFalse("drop 后块文件应删除", Files.exists(blockFile));
        } finally {
            e.close();
        }
    }

    @Test
    public void testRegistryRegistration() throws IOException {
        assertTrue(com.github.obhen233.engine.EngineRegistry.isRegistered(ColumnDiskEngine.ENGINE_NAME));
        Path dir = temp.newFolder("registry").toPath();
        StorageEngine e = com.github.obhen233.engine.EngineRegistry.create(ColumnDiskEngine.ENGINE_NAME,
                EngineContext.of(dir));
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1));
            assertUser(e, 1, "a", 1);
        } finally {
            e.close();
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
            assertTrue(e.currentVersion() > v0);
            assertTrue(e.currentVersion() - v0 >= 4);
        } finally {
            e.close();
        }
    }

    // ==================== #28 D5+P6：批量 fsync + checkpoint 后 WAL 截断 ====================

    @Test
    public void testBatchFsyncDurability() throws IOException {
        Path dir = temp.newFolder("batchfsync").toPath();
        Config cfg = new Config();
        cfg.set(ColumnDiskEngine.KEY_INGEST_FSYNC_COUNT, 5); // 每 5 条 DML 才 force WAL+binlog
        StorageEngine e = open(dir, cfg);
        try {
            e.createTable(users());
            insertUsers(e, 1, 50); // 批内不逐条 fsync，close 时 forceNow 强制待批记录
        } finally {
            e.close();
        }
        StorageEngine e2 = open(dir);
        try {
            assertEquals(50, e2.rowCount("users"));
            assertUser(e2, 1, "u1", 1);
            assertUser(e2, 50, "u50", 0);
        } finally {
            e2.close();
        }
    }

    @Test
    public void testCheckpointTruncatesWal() throws IOException {
        Path dir = temp.newFolder("waltruncate").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 100);
            e.checkpoint(); // 100 行进块 + 目录记新水位 → WAL 截断
            long walSize = Files.size(dir.resolve(ColumnDiskEngine.WAL_FILE));
            assertTrue("checkpoint 后 WAL 应被截断: size=" + walSize, walSize < 200);
            // 截断后继续写：新记录 lsn 须 > checkpointLsn，重启才能恢复（LSN 延续修复）
            insertUsers(e, 101, 110);
        } finally {
            e.close();
        }
        StorageEngine e2 = open(dir);
        try {
            assertEquals(110, e2.rowCount("users"));
            assertUser(e2, 100, "u100", 0); // 来自 checkpoint 块
            assertUser(e2, 101, "u101", 1); // 来自截断后的 WAL tail
            assertUser(e2, 110, "u110", 10);
        } finally {
            e2.close();
        }
    }

    @Test
    public void testWalTruncateThenReopenThenWrite() throws IOException {
        Path dir = temp.newFolder("walthenwrite").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
            e.checkpoint(); // WAL 截断为空，checkpointLsn 持久化在目录
        } finally {
            e.close();
        }
        // 重开：AOF 空、checkpointLsn 非 0 —— lsn 必须延续到 checkpointLsn 之上，
        // 否则新记录 lsn=1 被「lsn > checkpointLsn」误判跳过 → 数据丢失
        StorageEngine e2 = open(dir);
        try {
            assertEquals(5, e2.rowCount("users"));
            e2.insert("users", user(6, "u6", 6));
        } finally {
            e2.close();
        }
        StorageEngine e3 = open(dir);
        try {
            assertEquals(6, e3.rowCount("users"));
            assertUser(e3, 6, "u6", 6);
        } finally {
            e3.close();
        }
    }
}
