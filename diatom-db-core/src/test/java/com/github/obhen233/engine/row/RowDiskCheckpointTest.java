package com.github.obhen233.engine.row;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.engine.AlterOp;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.SchemaMigration;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.storage.wal.Checkpoint;
import com.github.obhen233.storage.wal.WalEntry;
import com.github.obhen233.storage.wal.WalManager;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import com.github.obhen233.type.collation.Collations;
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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * #31 D1 row_disk 快照 checkpoint + WAL 截断：验证 checkpoint 截断 WAL、重启走「信任树 +
 * 增量重放」路径、以及 ALTER/RENAME 崩溃窗口的幂等收敛。
 */
public class RowDiskCheckpointTest {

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

    private static Schema t3() {
        return new Schema("t", Arrays.asList(
                new Schema.Column("id", DataType.BIGINT, false),
                new Schema.Column("a", DataType.BIGINT, true),
                new Schema.Column("b", DataType.VARCHAR, true)), 0);
    }

    private static Row t3Row(long id, Long a, String b) {
        Row r = new Row(new PK(ByteUtil.longToBytes(id)), 3);
        r.set(0, ByteUtil.longToBytes(id));
        r.set(1, a == null ? null : ByteUtil.longToBytes(a));
        r.set(2, b == null ? null : b.getBytes(StandardCharsets.UTF_8));
        return r;
    }

    private static StorageEngine open(Path dir) throws IOException {
        StorageEngine e = RowDiskEngine.factory().create();
        e.open(EngineContext.of(dir));
        return e;
    }

    private static void assertUser(StorageEngine e, long id, String name, int age) {
        Row got = e.get("users", new PK(ByteUtil.longToBytes(id)));
        assertNotNull("row " + id + " should exist", got);
        assertArrayEquals(name.getBytes(StandardCharsets.UTF_8), got.get(1));
        assertArrayEquals(ByteUtil.intToBytes(age), got.get(2));
    }

    private static void insertUsers(StorageEngine e, long from, long to) throws IOException {
        for (long i = from; i <= to; i++) {
            e.insert("users", user(i, "u" + i, (int) (i % 50)));
        }
    }

    // ==================== checkpoint 截断 ====================

    @Test
    public void testCheckpointTruncatesWal() throws IOException {
        Path dir = temp.newFolder("ckptTrunc").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 10);
            assertTrue(Files.size(dir.resolve(RowDiskEngine.WAL_FILE)) > 0);
            e.checkpoint();
            // checkpoint 后 WAL 截断为空
            assertEquals(0, Files.size(dir.resolve(RowDiskEngine.WAL_FILE)));
            assertTrue(Checkpoint.load(dir) >= 0);
            // 截断后可继续写入
            e.insert("users", user(99, "u99", 9));
        } finally {
            e.close();
        }
        // 重开：checkpoint 前数据在树、截断后数据在 WAL tail，均恢复
        StorageEngine e2 = open(dir);
        try {
            assertEquals(11, e2.rowCount("users"));
            assertUser(e2, 10, "u10", 10);
            assertUser(e2, 99, "u99", 9);
        } finally {
            e2.close();
        }
    }

    /**
     * #1 正确性：checkpoint 在未提交事务内被拒绝——deferred-write 下未提交变更尚未进树，
     * 截断 WAL 会丢失该事务的 redo 记录（提交后若崩溃在树落盘前，恢复无记录可重放 → 数据丢失）。
     * 拒绝后事务不受影响，可正常提交。
     */
    @Test
    public void testCheckpointRejectedInsideTransaction() throws IOException {
        Path dir = temp.newFolder("ckptTxnGuard").toPath();
        RowDiskEngine e = (RowDiskEngine) open(dir);
        try {
            e.createTable(users());
            e.begin();
            e.insert("users", user(1, "u1", 1));
            try {
                e.checkpoint();
                fail("checkpoint inside a transaction must be rejected");
            } catch (IllegalStateException expected) {
                assertTrue(expected.getMessage().contains("checkpoint is not allowed"));
            }
            // 拒绝后事务仍完好，可正常提交，数据完整
            e.commit();
            assertNotNull(e.get("users", new PK(ByteUtil.longToBytes(1))));
            assertEquals(1, e.rowCount("users"));
        } finally {
            e.close();
        }
        // 重开：事务内数据（提交前 checkpoint 被拒、WAL 未截断）完整恢复
        RowDiskEngine e2 = (RowDiskEngine) open(dir);
        try {
            assertEquals(1, e2.rowCount("users"));
            assertUser(e2, 1, "u1", 1);
        } finally {
            e2.close();
        }
    }

    // ==================== 信任路径 + 二级索引 ====================

    @Test
    public void testTrustPathRestartWithIndex() throws IOException {
        Path dir = temp.newFolder("ckptIdx").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 100);
            e.checkpoint(); // 快照 1-100
            insertUsers(e, 101, 120); // WAL tail：101-120
        } finally {
            e.close();
        }
        StorageEngine e2 = open(dir);
        try {
            assertEquals(120, e2.rowCount("users"));
            assertUser(e2, 1, "u1", 1);
            assertUser(e2, 100, "u100", 0);
            assertUser(e2, 120, "u120", 20);
        } finally {
            e2.close();
        }
    }

    @Test
    public void testTrustPathWithSecondaryIndex() throws IOException {
        Path dir = temp.newFolder("ckptIdx2").toPath();
        RowDiskEngine e = (RowDiskEngine) open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 50);
            e.createIndex("users", "idx_age", "age");
            e.checkpoint();
            e.insert("users", user(60, "x", 42));
        } finally {
            e.close();
        }
        RowDiskEngine e2 = (RowDiskEngine) open(dir);
        try {
            assertEquals(51, e2.rowCount("users"));
            // 二级索引在信任路径重建后仍可用
            List<Row> hits = e2.lookupByIndex("users", "idx_age", ByteUtil.intToBytes(42));
            assertEquals(2, hits.size()); // id=42 (42%50) 与 id=60
            hits = e2.lookupByIndex("users", "idx_age", ByteUtil.intToBytes(0));
            assertEquals(1, hits.size()); // 只有 id=50 (50%50=0)
            assertArrayEquals(ByteUtil.longToBytes(50), hits.get(0).get(0));
        } finally {
            e2.close();
        }
    }

    // ==================== 崩溃窗口：save 与 truncate 之间 ====================

    /** 手动写 checkpoint（水位=当前 lsn）但 WAL 未截断：模拟崩溃于 save 与 truncate 之间 → 信任路径按水位剪枝，不重复应用。 */
    @Test
    public void testCrashBeforeTruncateConverges() throws IOException {
        Path dir = temp.newFolder("crashTrunc").toPath();
        StorageEngine e = open(dir);
        long lsn;
        try {
            e.createTable(users());
            insertUsers(e, 1, 30);
            lsn = e.currentVersion();
        } finally {
            e.close();
        }
        Checkpoint.save(dir, lsn); // 模拟崩溃前 checkpoint 已落盘但 WAL 未截断
        StorageEngine e2 = open(dir);
        try {
            assertEquals(30, e2.rowCount("users"));
            assertUser(e2, 1, "u1", 1);
            assertUser(e2, 30, "u30", 30);
        } finally {
            e2.close();
        }
    }

    // ==================== ALTER 幂等（已迁移 / 未迁移两窗口） ====================

    /** 正常 ALTER（换树 + updateCatalog）后 checkpoint → 重开：信任路径重放 ALTER 记录须幂等（树已迁移，不二次迁移）。 */
    @Test
    public void testAlterAfterCheckpointRestartIdempotent() throws IOException {
        Path dir = temp.newFolder("altIdem").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(t3());
            e.insert("t", t3Row(1, 10L, "b1"));
            e.insert("t", t3Row(2, 20L, "b2"));
            e.checkpoint();
            e.alterTable("t", Arrays.asList(AlterOp.addColumn(new Schema.Column("c", DataType.BIGINT, true))));
            Row r = new Row(new PK(ByteUtil.longToBytes(3)), 4);
            r.set(0, ByteUtil.longToBytes(3));
            r.set(1, ByteUtil.longToBytes(30));
            r.set(2, "b3".getBytes(StandardCharsets.UTF_8));
            r.set(3, ByteUtil.longToBytes(300));
            e.insert("t", r);
        } finally {
            e.close();
        }
        StorageEngine e2 = open(dir);
        try {
            Schema s = e2.schema("t");
            assertEquals(4, s.columnCount());
            assertEquals(3, e2.rowCount("t"));
            Row r1 = e2.get("t", new PK(ByteUtil.longToBytes(1)));
            assertNull("旧行新增列应为 NULL", r1.get(3));
            Row r3 = e2.get("t", new PK(ByteUtil.longToBytes(3)));
            assertArrayEquals(ByteUtil.longToBytes(300), r3.get(3));
        } finally {
            e2.close();
        }
    }

    /** 崩溃于「WAL 记录后、换树前」：checkpoint 后手工追加 ALTER 记录（树仍是旧 schema）→ 重开重放须迁移。 */
    @Test
    public void testCrashBeforeAlterSwapMigratesOnRedo() throws IOException {
        Path dir = temp.newFolder("altCrash").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(t3());
            e.insert("t", t3Row(1, 10L, "b1"));
            e.insert("t", t3Row(2, 20L, "b2"));
            e.checkpoint(); // 树 tag=旧 schema（3 列）
        } finally {
            e.close();
        }
        // 模拟崩溃窗口：ALTER 记录已落盘但树未换（树仍是 3 列旧 schema）
        long ckpt = Checkpoint.load(dir);
        List<AlterOp> ops = Arrays.asList(AlterOp.addColumn(new Schema.Column("c", DataType.BIGINT, true)));
        Schema oldSchema = t3();
        Schema newSchema = SchemaMigration.applyOps(oldSchema, ops);
        try (WalManager w = new WalManager(dir.resolve(RowDiskEngine.WAL_FILE), true, ckpt)) {
            w.append(WalEntry.alterTable(0, "t",
                    RowCodec.encodeAlterOps(ops), RowCodec.encodeSchema(newSchema), RowCodec.encodeSchema(oldSchema)));
            w.force();
        }
        StorageEngine e2 = open(dir);
        try {
            assertEquals(4, e2.schema("t").columnCount());
            assertEquals(2, e2.rowCount("t"));
            Row r1 = e2.get("t", new PK(ByteUtil.longToBytes(1)));
            assertNull(r1.get(3));
            Row r2 = e2.get("t", new PK(ByteUtil.longToBytes(2)));
            assertArrayEquals(ByteUtil.longToBytes(20), r2.get(1));
        } finally {
            e2.close();
        }
    }

    // ==================== RENAME / TRUNCATE 信任路径 ====================

    @Test
    public void testRenameAfterCheckpoint() throws IOException {
        Path dir = temp.newFolder("renCkpt").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(t3());
            e.insert("t", t3Row(1, 10L, "b1"));
            e.checkpoint();
            e.renameTable("t", "u");
        } finally {
            e.close();
        }
        assertTrue(Files.exists(dir.resolve("u.tree")));
        StorageEngine e2 = open(dir);
        try {
            assertNull(e2.schema("t"));
            assertNotNull(e2.schema("u"));
            Row r = e2.get("u", new PK(ByteUtil.longToBytes(1)));
            assertArrayEquals(ByteUtil.longToBytes(10), r.get(1));
        } finally {
            e2.close();
        }
    }

    /** 崩溃于「live 移文件后、updateCatalog 前」：新名文件已含数据、catalog 仍旧名 → 信任路径采用新名文件。 */
    @Test
    public void testCrashBeforeRenameCatalogUpdate() throws IOException {
        Path dir = temp.newFolder("renCrash").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(t3());
            e.insert("t", t3Row(1, 10L, "b1"));
            e.insert("t", t3Row(2, 20L, "b2"));
            e.checkpoint();
        } finally {
            e.close();
        }
        // 模拟 live rename 已移文件 + WAL 记录已落盘，但 updateCatalog 未跑
        Files.move(dir.resolve("t.tree"), dir.resolve("u.tree"));
        long ckpt = Checkpoint.load(dir);
        try (WalManager w = new WalManager(dir.resolve(RowDiskEngine.WAL_FILE), true, ckpt)) {
            w.append(WalEntry.renameTable(0, "t", "u".getBytes(StandardCharsets.UTF_8)));
            w.force();
        }
        StorageEngine e2 = open(dir);
        try {
            assertNull(e2.schema("t"));
            assertNotNull(e2.schema("u"));
            assertEquals(2, e2.rowCount("u"));
            assertArrayEquals(ByteUtil.longToBytes(20), e2.get("u", new PK(ByteUtil.longToBytes(2))).get(1));
        } finally {
            e2.close();
        }
    }

    @Test
    public void testTruncateAfterCheckpoint() throws IOException {
        Path dir = temp.newFolder("truncCkpt").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(t3());
            e.insert("t", t3Row(1, 10L, "b1"));
            e.checkpoint();
            e.truncate("t");
            e.insert("t", t3Row(5, 50L, "b5"));
        } finally {
            e.close();
        }
        StorageEngine e2 = open(dir);
        try {
            assertEquals(1, e2.rowCount("t"));
            assertNotNull(e2.schema("t"));
            assertEquals(3, e2.schema("t").columnCount());
            assertNull(e2.get("t", new PK(ByteUtil.longToBytes(1))));
            assertArrayEquals(ByteUtil.longToBytes(50), e2.get("t", new PK(ByteUtil.longToBytes(5))).get(1));
        } finally {
            e2.close();
        }
    }

    // ==================== collation PK 信任路径 ====================

    /** VARCHAR PK + 非二进制 collation：openTrustedTable 须按 tag schema 的比较器重开，读对数据。 */
    @Test
    public void testCollationPkTrustPath() throws IOException {
        Path dir = temp.newFolder("collPk").toPath();
        Schema s = new Schema("c", Arrays.asList(
                new Schema.Column("k", DataType.VARCHAR, false, StandardCharsets.UTF_8,
                        Collations.caseInsensitive(StandardCharsets.UTF_8)),
                new Schema.Column("v", DataType.BIGINT, true)), 0);
        StorageEngine e = open(dir);
        try {
            e.createTable(s);
            e.insert("c", collRow("Alice", 1L));
            e.insert("c", collRow("bob", 2L));
            e.checkpoint();
        } finally {
            e.close();
        }
        StorageEngine e2 = open(dir);
        try {
            assertEquals(2, e2.rowCount("c"));
            Row r = e2.get("c", new PK("ALICE".getBytes(StandardCharsets.UTF_8))); // _ci 折叠命中
            assertNotNull(r);
            assertArrayEquals(ByteUtil.longToBytes(1), r.get(1));
        } finally {
            e2.close();
        }
    }

    private static Row collRow(String k, Long v) {
        Row r = new Row(new PK(k.getBytes(StandardCharsets.UTF_8)), 2);
        r.set(0, k.getBytes(StandardCharsets.UTF_8));
        r.set(1, v == null ? null : ByteUtil.longToBytes(v));
        return r;
    }

    // ==================== 多次 checkpoint ====================

    @Test
    public void testMultipleCheckpointsTruncateEachTime() throws IOException {
        Path dir = temp.newFolder("multiCkpt").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 20);
            e.checkpoint(); // 截断 #1
            insertUsers(e, 21, 40);
            e.checkpoint(); // 截断 #2（tail 21-40 也入树）
            insertUsers(e, 41, 50);
        } finally {
            e.close();
        }
        StorageEngine e2 = open(dir);
        try {
            assertEquals(50, e2.rowCount("users"));
            assertUser(e2, 1, "u1", 1);
            assertUser(e2, 40, "u40", 40);
            assertUser(e2, 50, "u50", 0);
        } finally {
            e2.close();
        }
    }
}
