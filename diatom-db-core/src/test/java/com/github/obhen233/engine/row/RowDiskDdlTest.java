package com.github.obhen233.engine.row;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.engine.AlterOp;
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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * RowDiskDdlTest（P22）：row_disk 引擎级完整 DDL —— TRUNCATE / RENAME / ALTER（ADD/DROP/
 * MODIFY/RENAME COLUMN）+ CREATE/DROP INDEX 及其与二级索引、崩溃恢复（WAL 权威重建）的交互。
 * <p>
 * 恢复验证统一用「关闭 → 重开」：restore() 本身删除全部树文件并从 WAL 权威重建，任何重开
 * 都是一次完整恢复演练。
 */
public class RowDiskDdlTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    // ==================== 工具 ====================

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

    private static void insertT3(StorageEngine e) throws IOException {
        for (long i = 1; i <= 5; i++) {
            e.insert("t", t3Row(i, i * 10, "b" + i));
        }
    }

    private static void assertRow(StorageEngine e, String table, long id, Long a, String b) {
        Row r = e.get(table, new PK(ByteUtil.longToBytes(id)));
        assertNotNull("row " + id + " should exist", r);
        if (a == null) {
            assertNull(r.get(1));
        } else {
            assertArrayEquals(ByteUtil.longToBytes(a), r.get(1));
        }
        if (b == null) {
            assertNull(r.get(2));
        } else {
            assertArrayEquals(b.getBytes(StandardCharsets.UTF_8), r.get(2));
        }
    }

    // ==================== TRUNCATE ====================

    @Test
    public void testTruncateClearsDataKeepsSchema() throws IOException {
        Path dir = temp.newFolder("trunc").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(t3());
            insertT3(e);
            assertEquals(5, e.rowCount("t"));

            e.truncate("t");
            assertEquals(0, e.rowCount("t"));
            assertNotNull("表结构保留", e.schema("t"));
            assertEquals(3, e.schema("t").columnCount());
            assertNull(e.get("t", new PK(ByteUtil.longToBytes(1))));

            // 截断后可继续插入
            e.insert("t", t3Row(9, 99L, "b9"));
            assertEquals(1, e.rowCount("t"));
        } finally {
            e.close();
        }

        // 重开：截断已持久化
        StorageEngine e2 = open(dir);
        try {
            assertEquals(1, e2.rowCount("t"));
            assertRow(e2, "t", 9, 99L, "b9");
        } finally {
            e2.close();
        }
    }

    @Test
    public void testTruncateWithIndex() throws IOException {
        Path dir = temp.newFolder("truncIdx").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(t3());
            insertT3(e);
            RowDiskEngine re = (RowDiskEngine) e;
            re.createIndex("t", "ix_a", "a");
            e.truncate("t");
            assertEquals(0, e.rowCount("t"));
            // 索引保留且为空
            List<Row> hits = re.lookupByIndex("t", "ix_a", ByteUtil.longToBytes(10L));
            assertEquals(0, hits.size());
        } finally {
            e.close();
        }
        StorageEngine e2 = open(dir);
        try {
            assertEquals(0, e2.rowCount("t"));
            assertNotNull(e2.schema("t"));
        } finally {
            e2.close();
        }
    }

    // ==================== RENAME ====================

    @Test
    public void testRenameTableMovesDataAndFiles() throws IOException {
        Path dir = temp.newFolder("ren").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(t3());
            insertT3(e);
            assertTrue(Files.exists(dir.resolve("t.tree")));

            e.renameTable("t", "u");
            assertEquals(5, e.rowCount("u"));
            assertNull(e.schema("t"));
            assertNotNull(e.schema("u"));
            assertTrue("旧树文件应已移动", Files.exists(dir.resolve("u.tree")));
            assertTrue("旧树文件不应残留", !Files.exists(dir.resolve("t.tree")));

            e.insert("u", t3Row(6, 60L, "b6"));
            assertEquals(6, e.rowCount("u"));
        } finally {
            e.close();
        }

        StorageEngine e2 = open(dir);
        try {
            assertEquals(6, e2.rowCount("u"));
            assertRow(e2, "u", 6, 60L, "b6");
            assertRow(e2, "u", 1, 10L, "b1");
        } finally {
            e2.close();
        }
    }

    @Test
    public void testRenameTableWithIndex() throws IOException {
        Path dir = temp.newFolder("renIdx").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(t3());
            insertT3(e);
            RowDiskEngine re = (RowDiskEngine) e;
            re.createIndex("t", "ix_a", "a");
            e.renameTable("t", "u");
            assertTrue(Files.exists(dir.resolve("u.ix_a.idx")));

            List<Row> hits = re.lookupByIndex("u", "ix_a", ByteUtil.longToBytes(30L));
            assertEquals(1, hits.size());
            assertArrayEquals(ByteUtil.longToBytes(3L), hits.get(0).get(0));
        } finally {
            e.close();
        }

        // 重开：索引定义随表名迁移（recoveryIndexDefs 键迁移）
        StorageEngine e2 = open(dir);
        try {
            RowDiskEngine re2 = (RowDiskEngine) e2;
            List<Row> hits = re2.lookupByIndex("u", "ix_a", ByteUtil.longToBytes(40L));
            assertEquals(1, hits.size());
            assertArrayEquals(ByteUtil.longToBytes(4L), hits.get(0).get(0));
        } finally {
            e2.close();
        }
    }

    @Test
    public void testRenameTableConflict() throws IOException {
        Path dir = temp.newFolder("renConflict").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(t3());
            Schema u = new Schema("u", Arrays.asList(
                    new Schema.Column("id", DataType.BIGINT, false),
                    new Schema.Column("a", DataType.BIGINT, true),
                    new Schema.Column("b", DataType.VARCHAR, true)), 0);
            e.createTable(u);
            try {
                e.renameTable("t", "u");
                fail("应拒绝重命名为已存在的表");
            } catch (IllegalArgumentException expected) {
                // ok
            }
            assertNotNull(e.schema("t"));
            assertNotNull(e.schema("u"));
        } finally {
            e.close();
        }
    }

    // ==================== ALTER ====================

    @Test
    public void testAlterAddColumn() throws IOException {
        Path dir = temp.newFolder("altAdd").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(t3());
            insertT3(e);
            e.alterTable("t", Arrays.asList(AlterOp.addColumn(
                    new Schema.Column("c", DataType.BIGINT, true))));
            Schema s = e.schema("t");
            assertEquals(4, s.columnCount());
            assertEquals(3, s.indexOf("c"));
            Row r = e.get("t", new PK(ByteUtil.longToBytes(1)));
            assertNull("新增列应为 NULL", r.get(3));

            e.insert("t", row4(7, 70L, "b7", 700L));
            Row r7 = e.get("t", new PK(ByteUtil.longToBytes(7)));
            assertArrayEquals(ByteUtil.longToBytes(700L), r7.get(3));
        } finally {
            e.close();
        }
        StorageEngine e2 = open(dir);
        try {
            Schema s = e2.schema("t");
            assertEquals(4, s.columnCount());
            Row r = e2.get("t", new PK(ByteUtil.longToBytes(1)));
            assertNull(r.get(3));
            assertArrayEquals(ByteUtil.longToBytes(700L), e2.get("t", new PK(ByteUtil.longToBytes(7))).get(3));
        } finally {
            e2.close();
        }
    }

    private static Row row4(long id, Long a, String b, Long c) {
        Row r = new Row(new PK(ByteUtil.longToBytes(id)), 4);
        r.set(0, ByteUtil.longToBytes(id));
        r.set(1, a == null ? null : ByteUtil.longToBytes(a));
        r.set(2, b == null ? null : b.getBytes(StandardCharsets.UTF_8));
        r.set(3, c == null ? null : ByteUtil.longToBytes(c));
        return r;
    }

    @Test
    public void testAlterDropColumn() throws IOException {
        Path dir = temp.newFolder("altDrop").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(t3());
            insertT3(e);
            e.alterTable("t", Arrays.asList(AlterOp.dropColumn("a")));
            Schema s = e.schema("t");
            assertEquals(2, s.columnCount());
            assertEquals(0, s.indexOf("id"));
            assertEquals(1, s.indexOf("b"));
            Row r = e.get("t", new PK(ByteUtil.longToBytes(2)));
            assertArrayEquals("b2".getBytes(StandardCharsets.UTF_8), r.get(1));
        } finally {
            e.close();
        }
        StorageEngine e2 = open(dir);
        try {
            assertEquals(2, e2.schema("t").columnCount());
            Row r = e2.get("t", new PK(ByteUtil.longToBytes(3)));
            assertArrayEquals("b3".getBytes(StandardCharsets.UTF_8), r.get(1));
        } finally {
            e2.close();
        }
    }

    @Test
    public void testAlterModifyColumnType() throws IOException {
        Path dir = temp.newFolder("altMod").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(t3());
            insertT3(e);
            // a 从 BIGINT 改为 INT（值都在范围内）
            e.alterTable("t", Arrays.asList(AlterOp.modifyColumn(
                    new Schema.Column("a", DataType.INT, true))));
            Schema s = e.schema("t");
            assertEquals(DataType.INT, s.column(s.indexOf("a")).type());
            Row r = e.get("t", new PK(ByteUtil.longToBytes(3)));
            assertArrayEquals(ByteUtil.intToBytes(30), r.get(1));
        } finally {
            e.close();
        }
        StorageEngine e2 = open(dir);
        try {
            assertEquals(DataType.INT, e2.schema("t").column(e2.schema("t").indexOf("a")).type());
            assertArrayEquals(ByteUtil.intToBytes(50), e2.get("t", new PK(ByteUtil.longToBytes(5))).get(1));
        } finally {
            e2.close();
        }
    }

    @Test
    public void testAlterRenameColumn() throws IOException {
        Path dir = temp.newFolder("altRen").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(t3());
            insertT3(e);
            e.alterTable("t", Arrays.asList(AlterOp.renameColumn("a", "aa")));
            Schema s = e.schema("t");
            assertEquals(3, s.columnCount());
            assertEquals(1, s.indexOf("aa"));
            assertEquals(-1, s.indexOf("a"));
            Row r = e.get("t", new PK(ByteUtil.longToBytes(1)));
            assertArrayEquals(ByteUtil.longToBytes(10L), r.get(1));
        } finally {
            e.close();
        }
        StorageEngine e2 = open(dir);
        try {
            assertEquals(1, e2.schema("t").indexOf("aa"));
            Row r = e2.get("t", new PK(ByteUtil.longToBytes(2)));
            assertArrayEquals(ByteUtil.longToBytes(20L), r.get(1));
        } finally {
            e2.close();
        }
    }

    @Test
    public void testAlterRevertSchemaAcrossRestart() throws IOException {
        Path dir = temp.newFolder("altRev").toPath();
        Schema.Column cBig = new Schema.Column("c", DataType.BIGINT, true);
        StorageEngine e = open(dir);
        try {
            e.createTable(t3());
            insertT3(e);
            e.alterTable("t", Arrays.asList(AlterOp.addColumn(cBig))); // A→B
            e.alterTable("t", Arrays.asList(AlterOp.dropColumn("c"))); // B→A 回退
            assertEquals("回退后结构还原", 3, e.schema("t").columnCount());
            assertEquals(-1, e.schema("t").indexOf("c"));
        } finally {
            e.close();
        }

        // 全量 WAL 重放 A→B→A 应收敛回 A
        StorageEngine e2 = open(dir);
        try {
            assertEquals(3, e2.schema("t").columnCount());
            assertEquals(-1, e2.schema("t").indexOf("c"));
            assertRow(e2, "t", 1, 10L, "b1");
            assertEquals(5, e2.rowCount("t"));
        } finally {
            e2.close();
        }
    }

    @Test
    public void testAlterValidation() throws IOException {
        Path dir = temp.newFolder("altVal").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(t3());
            insertT3(e);

            // 删主键列
            try {
                e.alterTable("t", Arrays.asList(AlterOp.dropColumn("id")));
                fail("不应允许删除主键列");
            } catch (IllegalArgumentException expected) {
            }
            // 重复列名
            try {
                e.alterTable("t", Arrays.asList(AlterOp.addColumn(
                        new Schema.Column("a", DataType.BIGINT, true))));
                fail("不应允许重复列名");
            } catch (IllegalArgumentException expected) {
            }
            // 不存在列
            try {
                e.alterTable("t", Arrays.asList(AlterOp.dropColumn("zzz")));
                fail("不应允许删除不存在的列");
            } catch (IllegalArgumentException expected) {
            }
            // 新增 NOT NULL 列到有数据的表 → 现有行取 NULL 违反约束
            try {
                e.alterTable("t", Arrays.asList(AlterOp.addColumn(
                        new Schema.Column("nn", DataType.BIGINT, false))));
                fail("向有数据的表加 NOT NULL 列应失败");
            } catch (IllegalArgumentException expected) {
            }
            // 校验失败不得留下任何持久变更：重开后结构仍是 3 列
            assertEquals(3, e.schema("t").columnCount());
            assertEquals(5, e.rowCount("t"));
        } finally {
            e.close();
        }
        StorageEngine e2 = open(dir);
        try {
            assertEquals(3, e2.schema("t").columnCount());
            assertEquals(5, e2.rowCount("t"));
        } finally {
            e2.close();
        }
    }

    @Test
    public void testAlterWithIndexFollowsRenameDrop() throws IOException {
        Path dir = temp.newFolder("altIdx").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(t3());
            insertT3(e);
            RowDiskEngine re = (RowDiskEngine) e;
            re.createIndex("t", "ix_a", "a");
            re.createIndex("t", "ix_b", "b");

            // RENAME COLUMN a → aa：索引 ix_a 应跟随新列名
            e.alterTable("t", Arrays.asList(AlterOp.renameColumn("a", "aa")));
            List<Row> hits = re.lookupByIndex("t", "ix_a", ByteUtil.longToBytes(40L));
            assertEquals("重命名后索引仍可点查", 1, hits.size());
            assertArrayEquals(ByteUtil.longToBytes(4L), hits.get(0).get(0));

            // DROP COLUMN aa：索引 ix_a 应被丢弃，ix_b 保留
            e.alterTable("t", Arrays.asList(AlterOp.dropColumn("aa")));
            try {
                re.lookupByIndex("t", "ix_a", ByteUtil.longToBytes(10L));
                fail("被删列的索引不应存在");
            } catch (IllegalArgumentException expected) {
            }
            List<Row> hitsB = re.lookupByIndex("t", "ix_b", "b3".getBytes(StandardCharsets.UTF_8));
            assertEquals(1, hitsB.size());
        } finally {
            e.close();
        }

        // 恢复：WAL 重放后索引定义应正确收敛（RENAME 跟随、DROP 移除）
        StorageEngine e2 = open(dir);
        try {
            RowDiskEngine re2 = (RowDiskEngine) e2;
            try {
                re2.lookupByIndex("t", "ix_a", ByteUtil.longToBytes(10L));
                fail("被删列的索引不应在恢复后存在");
            } catch (IllegalArgumentException expected) {
            }
            List<Row> hitsB = re2.lookupByIndex("t", "ix_b", "b4".getBytes(StandardCharsets.UTF_8));
            assertEquals(1, hitsB.size());
            assertArrayEquals(ByteUtil.longToBytes(4L), hitsB.get(0).get(0));
        } finally {
            e2.close();
        }
    }

    // ==================== CREATE / DROP INDEX ====================

    @Test
    public void testDropIndexThenRecover() throws IOException {
        Path dir = temp.newFolder("dropIdx").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(t3());
            insertT3(e);
            RowDiskEngine re = (RowDiskEngine) e;
            re.createIndex("t", "ix_a", "a");
            re.createIndex("t", "ix_b", "b");
            re.dropIndex("t", "ix_a");
            assertTrue("索引文件应删除", !Files.exists(dir.resolve("t.ix_a.idx")));
            assertTrue("保留索引文件", Files.exists(dir.resolve("t.ix_b.idx")));
            List<Row> hits = re.lookupByIndex("t", "ix_b", "b2".getBytes(StandardCharsets.UTF_8));
            assertEquals(1, hits.size());
        } finally {
            e.close();
        }
        StorageEngine e2 = open(dir);
        try {
            RowDiskEngine re2 = (RowDiskEngine) e2;
            try {
                re2.lookupByIndex("t", "ix_a", ByteUtil.longToBytes(10L));
                fail("已删索引不应在恢复后存在");
            } catch (IllegalArgumentException expected) {
            }
            List<Row> hits = re2.lookupByIndex("t", "ix_b", "b5".getBytes(StandardCharsets.UTF_8));
            assertEquals(1, hits.size());
        } finally {
            e2.close();
        }
    }

    @Test
    public void testCreateIndexBackfillsExistingRows() throws IOException {
        Path dir = temp.newFolder("backfill").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(t3());
            insertT3(e);
            RowDiskEngine re = (RowDiskEngine) e;
            re.createIndex("t", "ix_a", "a");
            List<Row> hits = re.lookupByIndex("t", "ix_a", ByteUtil.longToBytes(30L));
            assertEquals("既有行应回填索引", 1, hits.size());
            assertArrayEquals(ByteUtil.longToBytes(3L), hits.get(0).get(0));
        } finally {
            e.close();
        }
    }

    @Test
    public void testAlterThenCrashReconstructsFromWal() throws IOException {
        Path dir = temp.newFolder("altCrash").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(t3());
            insertT3(e);
            e.alterTable("t", Arrays.asList(
                    AlterOp.addColumn(new Schema.Column("c", DataType.BIGINT, true)),
                    AlterOp.renameColumn("a", "aa")));
            assertEquals(4, e.schema("t").columnCount());
        } finally {
            e.close();
        }
        // 模拟树文件损坏丢失：restore 会全量重建
        Files.delete(dir.resolve("t.tree"));

        StorageEngine e2 = open(dir);
        try {
            Schema s = e2.schema("t");
            assertEquals(4, s.columnCount());
            assertEquals(3, s.indexOf("c"));
            assertEquals(1, s.indexOf("aa"));
            assertEquals(5, e2.rowCount("t"));
            Row r = e2.get("t", new PK(ByteUtil.longToBytes(4)));
            assertArrayEquals(ByteUtil.longToBytes(40L), r.get(1));
            assertNull(r.get(3));
        } finally {
            e2.close();
        }
    }

    /** ALTER 迁移大量行 + 二级索引重建后恢复。 */
    @Test
    public void testAlterManyRowsThenRecover() throws IOException {
        Path dir = temp.newFolder("altMany").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(t3());
            for (long i = 1; i <= 100; i++) {
                e.insert("t", t3Row(i, i * 10, "b" + i));
            }
            RowDiskEngine re = (RowDiskEngine) e;
            re.createIndex("t", "ix_a", "a");
            e.alterTable("t", Arrays.asList(AlterOp.dropColumn("b")));
            assertEquals(2, e.schema("t").columnCount());
            // 索引仍指向列 a
            List<Row> hits = re.lookupByIndex("t", "ix_a", ByteUtil.longToBytes(500L));
            assertEquals(1, hits.size());
            assertArrayEquals(ByteUtil.longToBytes(50L), hits.get(0).get(0));
        } finally {
            e.close();
        }
        StorageEngine e2 = open(dir);
        try {
            RowDiskEngine re2 = (RowDiskEngine) e2;
            assertEquals(100, e2.rowCount("t"));
            assertEquals(2, e2.schema("t").columnCount());
            List<Row> hits = re2.lookupByIndex("t", "ix_a", ByteUtil.longToBytes(900L));
            assertEquals(1, hits.size());
            assertArrayEquals(ByteUtil.longToBytes(90L), hits.get(0).get(0));
        } finally {
            e2.close();
        }
    }
}
