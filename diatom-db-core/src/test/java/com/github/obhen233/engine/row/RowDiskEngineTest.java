package com.github.obhen233.engine.row;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.engine.Cursor;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.TransactionalEngine;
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
 * RowDiskEngine 集成测试：CRUD、扫描/过滤/投影、主键约束、删表、重启恢复（树 + WAL）、
 * 事务（提交/回滚/read-your-writes）、检查点、二级索引（点查/回表/维护/重建）、版本号。
 */
public class RowDiskEngineTest {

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
        StorageEngine e = RowDiskEngine.factory().create();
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

            List<Row> filtered = new ArrayList<>();
            try (Cursor c = e.scan("users", row -> ByteUtil.bytesToInt(row.get(2)) >= 40)) {
                while (c.next()) {
                    filtered.add(c.row());
                }
            }
            assertEquals(3, filtered.size());
            for (Row r : filtered) {
                assertTrue(ByteUtil.bytesToInt(r.get(2)) >= 40);
            }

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
            assertTrue("聚簇树文件应存在", Files.exists(dir.resolve("users.tree")));
            e.dropTable("users");
            assertEquals(0, e.rowCount("users"));
            assertNull(e.get("users", new PK(ByteUtil.longToBytes(1))));
            assertFalse("删表后树文件应删除", Files.exists(dir.resolve("users.tree")));
        } finally {
            e.close();
        }
    }

    // ==================== 恢复 ====================

    @Test
    public void testRestoreAfterClose() throws IOException {
        Path dir = temp.newFolder("reopen").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 10);
        } finally {
            e.close();
        }

        StorageEngine e2 = open(dir);
        try {
            assertEquals(10, e2.rowCount("users"));
            assertUser(e2, 1, "u1", 1);
            assertUser(e2, 10, "u10", 10);
        } finally {
            e2.close();
        }

        // 二次重开幂等
        StorageEngine e3 = open(dir);
        try {
            assertEquals(10, e3.rowCount("users"));
        } finally {
            e3.close();
        }
    }

    /** WAL 即持久性来源：删掉聚簇树文件后，重放 WAL 全量重建数据。 */
    @Test
    public void testWALReconstructsAfterTreeLost() throws IOException {
        Path dir = temp.newFolder("treelost").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 10);
        } finally {
            e.close();
        }
        Files.delete(dir.resolve("users.tree")); // 模拟树文件未持久化 / 丢失

        StorageEngine e2 = open(dir);
        try {
            assertEquals(10, e2.rowCount("users"));
            assertUser(e2, 5, "u5", 5);
            assertUser(e2, 10, "u10", 10);
        } finally {
            e2.close();
        }
    }

    @Test
    public void testCheckpointThenRestore() throws IOException {
        Path dir = temp.newFolder("cp").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            insertUsers(e, 1, 100);
            e.checkpoint(); // 刷全部树 + 记录水位
            assertTrue("checkpoint.bin 应存在", Files.exists(dir.resolve("checkpoint.bin")));
            insertUsers(e, 101, 150); // checkpoint 后继续写
        } finally {
            e.close();
        }

        StorageEngine e2 = open(dir);
        try {
            assertEquals(150, e2.rowCount("users"));
            assertUser(e2, 1, "u1", 1);
            assertUser(e2, 150, "u150", 0);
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
            e.createTable(users()); // +1
            e.insert("users", user(1, "a", 1)); // +1
            e.update("users", new PK(ByteUtil.longToBytes(1)), user(1, "b", 2)); // +1
            e.delete("users", new PK(ByteUtil.longToBytes(1))); // +1
            assertTrue(e.currentVersion() - v0 >= 4);
        } finally {
            e.close();
        }
    }

    // ==================== 事务 ====================

    @Test
    public void testTransactionCommitReadYourWrites() throws IOException {
        Path dir = temp.newFolder("txcommit").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1));
            e.insert("users", user(2, "b", 2));

            TransactionalEngine tx = (TransactionalEngine) e;
            tx.begin();
            e.insert("users", user(3, "c", 3));     // 未提交
            e.update("users", new PK(ByteUtil.longToBytes(1)), user(1, "a2", 11)); // 未提交
            e.delete("users", new PK(ByteUtil.longToBytes(2))); // 未提交

            // 事务内读自己（read-your-writes）
            assertNotNull("插入的 3 号事务内可见", e.get("users", new PK(ByteUtil.longToBytes(3))));
            assertUser(e, 1, "a2", 11);
            assertNull("删除的 2 号事务内不可见", e.get("users", new PK(ByteUtil.longToBytes(2))));

            // 但已提交树尚未包含这些变更（deferred-write，no-steal）
            assertEquals("未提交行不应计入 rowCount", 2, e.rowCount("users"));

            tx.commit();

            assertUser(e, 1, "a2", 11);
            assertNull(e.get("users", new PK(ByteUtil.longToBytes(2))));
            assertNotNull(e.get("users", new PK(ByteUtil.longToBytes(3))));
            assertEquals(2, e.rowCount("users"));
        } finally {
            e.close();
        }
    }

    @Test
    public void testTransactionRollback() throws IOException {
        Path dir = temp.newFolder("txrb").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1));

            TransactionalEngine tx = (TransactionalEngine) e;
            tx.begin();
            e.insert("users", user(3, "c", 3));
            e.update("users", new PK(ByteUtil.longToBytes(1)), user(1, "a2", 11));
            tx.rollback();

            // 树从未写入该事务变更（no-steal），回滚后数据为提交前状态
            assertNull(e.get("users", new PK(ByteUtil.longToBytes(3))));
            assertUser(e, 1, "a", 1);
            assertEquals(1, e.rowCount("users"));
        } finally {
            e.close();
        }
    }

    @Test
    public void testTransactionErrors() throws IOException {
        Path dir = temp.newFolder("txerr").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            TransactionalEngine tx = (TransactionalEngine) e;
            try {
                tx.commit();
                fail("commit without tx should throw");
            } catch (IllegalStateException expected) {
            }
            tx.begin();
            try {
                tx.begin();
                fail("nested begin should throw");
            } catch (IllegalStateException expected) {
            }
            tx.rollback();
        } finally {
            e.close();
        }
    }

    // #25 B3：显式事务内语句级回滚——失败语句自己的 overlay 变更撤销，事务保持活动
    @Test
    public void testStatementRollback() throws IOException {
        Path dir = temp.newFolder("txstmt").toPath();
        RowDiskEngine e = (RowDiskEngine) open(dir);
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1));

            TransactionalEngine tx = e;
            tx.begin();
            tx.beginStatement();
            e.insert("users", user(3, "c", 3)); // 本语句将回滚
            try {
                e.insert("users", user(3, "dup", 3)); // 重复键 → 语句失败
                fail("duplicate should throw");
            } catch (IllegalArgumentException expected) {
            }
            tx.rollbackStatement();
            // 语句级回滚：3 号行不在 overlay（前两行撤销），事务仍活动
            assertNull("failed statement must roll back its own insert", e.get("users", new PK(ByteUtil.longToBytes(3))));
            assertNotNull("事务仍活动", e.get("users", new PK(ByteUtil.longToBytes(1))));
            assertEquals(1, e.rowCount("users"));
            // 事务继续：后续写入成功并提交
            tx.beginStatement();
            e.insert("users", user(4, "d", 4));
            tx.commit();
            assertNotNull(e.get("users", new PK(ByteUtil.longToBytes(4))));
            assertNull(e.get("users", new PK(ByteUtil.longToBytes(3))));
            assertEquals(2, e.rowCount("users"));
        } finally {
            e.close();
        }
    }

    // #25 B3：row_disk 语句级回滚撤销 UPDATE 原地改写、且不影响先前语句的写入
    @Test
    public void testStatementRollbackKeepsEarlierWrites() throws IOException {
        Path dir = temp.newFolder("txstmtkeep").toPath();
        RowDiskEngine e = (RowDiskEngine) open(dir);
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1));
            e.insert("users", user(2, "b", 2));

            TransactionalEngine tx = e;
            tx.begin();
            // 语句 1（成功）：更新 1 号行
            tx.beginStatement();
            e.update("users", new PK(ByteUtil.longToBytes(1)), user(1, "a2", 11));
            // 语句 2（失败）：先改 1 号行，再撞不存在主键 → 整体撤销
            tx.beginStatement();
            try {
                e.update("users", new PK(ByteUtil.longToBytes(1)), user(1, "a3", 12));
                e.update("users", new PK(ByteUtil.longToBytes(99)), user(99, "x", 9)); // 不存在 → 失败
                fail("update of missing key should throw");
            } catch (IllegalArgumentException expected) {
            }
            tx.rollbackStatement();
            // 语句 1 的写入保留（a2），语句 2 对同一键的改写被撤销
            assertUser(e, 1, "a2", 11);
            assertUser(e, 2, "b", 2);
            tx.commit();
            assertUser(e, 1, "a2", 11);
        } finally {
            e.close();
        }
    }

    // ==================== 二级索引 ====================

    private static Schema cityTable() {
        return new Schema("t", Arrays.asList(
                new Schema.Column("id", DataType.BIGINT, false),
                new Schema.Column("city", DataType.VARCHAR, true)), 0);
    }

    private static Row cityRow(long id, String city) {
        Row r = new Row(new PK(ByteUtil.longToBytes(id)), 2);
        r.set(0, ByteUtil.longToBytes(id));
        r.set(1, city == null ? null : city.getBytes(StandardCharsets.UTF_8));
        return r;
    }

    private static Set<Long> ids(List<Row> rows) {
        Set<Long> out = new HashSet<>();
        for (Row r : rows) {
            out.add(ByteUtil.bytesToLong(r.pk().bytes()));
        }
        return out;
    }

    @Test
    public void testSecondaryIndexLookup() throws IOException {
        Path dir = temp.newFolder("ix").toPath();
        RowDiskEngine e = (RowDiskEngine) open(dir);
        try {
            e.createTable(cityTable());
            e.insert("t", cityRow(1, "beijing"));
            e.insert("t", cityRow(2, "shanghai"));
            e.insert("t", cityRow(3, "beijing"));
            e.insert("t", cityRow(4, null)); // NULL 不入索引
            e.createIndex("t", "ix_city", "city");

            assertEquals(new HashSet<>(Arrays.asList(1L, 3L)),
                    ids(e.lookupByIndex("t", "ix_city", "beijing".getBytes(StandardCharsets.UTF_8))));
            assertEquals(new HashSet<>(Arrays.asList(2L)),
                    ids(e.lookupByIndex("t", "ix_city", "shanghai".getBytes(StandardCharsets.UTF_8))));
            assertTrue(e.lookupByIndex("t", "ix_city", "nowhere".getBytes(StandardCharsets.UTF_8)).isEmpty());
        } finally {
            e.close();
        }
    }

    @Test
    public void testSecondaryIndexMaintainedOnUpdateDelete() throws IOException {
        Path dir = temp.newFolder("ixmaint").toPath();
        RowDiskEngine e = (RowDiskEngine) open(dir);
        try {
            e.createTable(cityTable());
            e.insert("t", cityRow(1, "beijing"));
            e.insert("t", cityRow(2, "shanghai"));
            e.insert("t", cityRow(3, "beijing"));
            e.createIndex("t", "ix_city", "city");

            // UPDATE 迁移索引项
            e.update("t", new PK(ByteUtil.longToBytes(1)), cityRow(1, "shanghai"));
            assertEquals(new HashSet<>(Arrays.asList(3L)),
                    ids(e.lookupByIndex("t", "ix_city", "beijing".getBytes(StandardCharsets.UTF_8))));
            assertEquals(new HashSet<>(Arrays.asList(1L, 2L)),
                    ids(e.lookupByIndex("t", "ix_city", "shanghai".getBytes(StandardCharsets.UTF_8))));

            // DELETE 移除索引项
            e.delete("t", new PK(ByteUtil.longToBytes(2)));
            assertEquals(new HashSet<>(Arrays.asList(1L)),
                    ids(e.lookupByIndex("t", "ix_city", "shanghai".getBytes(StandardCharsets.UTF_8))));
        } finally {
            e.close();
        }
    }

    @Test
    public void testSecondaryIndexRebuildAfterRestore() throws IOException {
        Path dir = temp.newFolder("ixrebuild").toPath();
        RowDiskEngine e = (RowDiskEngine) open(dir);
        try {
            e.createTable(cityTable());
            e.insert("t", cityRow(1, "beijing"));
            e.createIndex("t", "ix_city", "city");
            e.insert("t", cityRow(2, "shanghai"));
            e.insert("t", cityRow(3, "beijing"));
        } finally {
            e.close();
        }
        // 聚簇树与索引树文件都丢失：catalog + WAL 重建树，索引从树回填重建
        Files.delete(dir.resolve("t.tree"));
        Files.delete(dir.resolve("t.ix_city.idx"));

        RowDiskEngine e2 = (RowDiskEngine) open(dir);
        try {
            assertEquals(3, e2.rowCount("t"));
            assertEquals(new HashSet<>(Arrays.asList(1L, 3L)),
                    ids(e2.lookupByIndex("t", "ix_city", "beijing".getBytes(StandardCharsets.UTF_8))));
            assertEquals(new HashSet<>(Arrays.asList(2L)),
                    ids(e2.lookupByIndex("t", "ix_city", "shanghai".getBytes(StandardCharsets.UTF_8))));
        } finally {
            e2.close();
        }
    }

    @Test
    public void testIndexErrors() throws IOException {
        Path dir = temp.newFolder("ixerr").toPath();
        RowDiskEngine e = (RowDiskEngine) open(dir);
        try {
            e.createTable(cityTable());
            e.createIndex("t", "ix_city", "city");
            try {
                e.createIndex("t", "ix_city", "city");
                fail("duplicate index should throw");
            } catch (IllegalStateException expected) {
            }
            try {
                e.createIndex("t", "ix_nope", "nope");
                fail("unknown column should throw");
            } catch (IllegalArgumentException expected) {
            }
            e.dropIndex("t", "ix_city");
            assertFalse("删索引后索引树文件应删除", Files.exists(dir.resolve("t.ix_city.idx")));
            try {
                e.lookupByIndex("t", "ix_city", "x".getBytes(StandardCharsets.UTF_8));
                fail("dropped index lookup should throw");
            } catch (IllegalArgumentException expected) {
            }
        } finally {
            e.close();
        }
    }

    // ==================== #26 B7：DML 中途 I/O 失败内存态回滚 ====================

    private static Schema twoColTable() {
        return new Schema("t", Arrays.asList(
                new Schema.Column("id", DataType.BIGINT, false),
                new Schema.Column("city", DataType.VARCHAR, true),
                new Schema.Column("country", DataType.VARCHAR, true)), 0);
    }

    private static Row twoColRow(long id, String city, String country) {
        Row r = new Row(new PK(ByteUtil.longToBytes(id)), 3);
        r.set(0, ByteUtil.longToBytes(id));
        r.set(1, city == null ? null : city.getBytes(StandardCharsets.UTF_8));
        r.set(2, country == null ? null : country.getBytes(StandardCharsets.UTF_8));
        return r;
    }

    @Test
    public void testInsertIndexFailureRollsBackMemoryState() throws IOException {
        Path dir = temp.newFolder("b7-insert").toPath();
        RowDiskEngine e = (RowDiskEngine) open(dir);
        try {
            e.createTable(twoColTable());
            e.createIndex("t", "ix_city", "city");
            e.createIndex("t", "ix_country", "country");
            // 钩子：第 2 个索引（ix_country）写失败 —— 树已写、ix_city 已写，需逆操作全部撤销
            final int[] calls = {0};
            e.setIndexWriteHook(() -> {
                if (++calls[0] == 2) {
                    throw new IOException("simulated index write failure");
                }
            });
            try {
                e.insert("t", twoColRow(1, "beijing", "cn"));
                fail("insert with failing index should throw");
            } catch (IOException expected) {
            }
            e.setIndexWriteHook(null);
            // 回滚后内存态一致：行不在聚簇树，两索引均无条目
            assertNull(e.get("t", new PK(ByteUtil.longToBytes(1))));
            assertEquals(0, e.rowCount("t"));
            assertTrue(e.lookupByIndex("t", "ix_city", "beijing".getBytes(StandardCharsets.UTF_8)).isEmpty());
            assertTrue(e.lookupByIndex("t", "ix_country", "cn".getBytes(StandardCharsets.UTF_8)).isEmpty());
            // 后续正常写不受影响
            e.insert("t", twoColRow(1, "beijing", "cn"));
            assertEquals(1, e.rowCount("t"));
            assertEquals(1, e.lookupByIndex("t", "ix_city", "beijing".getBytes(StandardCharsets.UTF_8)).size());
            assertEquals(1, e.lookupByIndex("t", "ix_country", "cn".getBytes(StandardCharsets.UTF_8)).size());
        } finally {
            e.close();
        }
    }

    @Test
    public void testUpdateIndexFailureRollsBackMemoryState() throws IOException {
        Path dir = temp.newFolder("b7-update").toPath();
        RowDiskEngine e = (RowDiskEngine) open(dir);
        try {
            e.createTable(twoColTable());
            e.createIndex("t", "ix_city", "city");
            e.createIndex("t", "ix_country", "country");
            e.insert("t", twoColRow(1, "beijing", "cn"));
            final int[] calls = {0};
            e.setIndexWriteHook(() -> {
                if (++calls[0] == 2) { // 第 2 个索引（ix_country）写失败
                    throw new IOException("simulated index write failure");
                }
            });
            try {
                e.update("t", new PK(ByteUtil.longToBytes(1)), twoColRow(1, "shanghai", "fr"));
                fail("update with failing index should throw");
            } catch (IOException expected) {
            }
            e.setIndexWriteHook(null);
            // 回滚后：整行恢复旧值，两索引均回到旧条目，新条目不可见
            Row got = e.get("t", new PK(ByteUtil.longToBytes(1)));
            assertNotNull(got);
            assertArrayEquals("beijing".getBytes(StandardCharsets.UTF_8), got.get(1));
            assertArrayEquals("cn".getBytes(StandardCharsets.UTF_8), got.get(2));
            assertEquals(new HashSet<>(Arrays.asList(1L)),
                    ids(e.lookupByIndex("t", "ix_city", "beijing".getBytes(StandardCharsets.UTF_8))));
            assertTrue(e.lookupByIndex("t", "ix_city", "shanghai".getBytes(StandardCharsets.UTF_8)).isEmpty());
            assertEquals(new HashSet<>(Arrays.asList(1L)),
                    ids(e.lookupByIndex("t", "ix_country", "cn".getBytes(StandardCharsets.UTF_8))));
            assertTrue(e.lookupByIndex("t", "ix_country", "fr".getBytes(StandardCharsets.UTF_8)).isEmpty());
        } finally {
            e.close();
        }
    }

    @Test
    public void testDeleteIndexFailureRollsBackMemoryState() throws IOException {
        Path dir = temp.newFolder("b7-delete").toPath();
        RowDiskEngine e = (RowDiskEngine) open(dir);
        try {
            e.createTable(twoColTable());
            e.createIndex("t", "ix_city", "city");
            e.createIndex("t", "ix_country", "country");
            e.insert("t", twoColRow(1, "beijing", "cn"));
            final int[] calls = {0};
            e.setIndexWriteHook(() -> {
                if (++calls[0] == 2) { // 第 2 个索引移除失败 —— 树已删、ix_city 已删
                    throw new IOException("simulated index write failure");
                }
            });
            try {
                e.delete("t", new PK(ByteUtil.longToBytes(1)));
                fail("delete with failing index should throw");
            } catch (IOException expected) {
            }
            e.setIndexWriteHook(null);
            // 回滚后：行完全恢复，两索引条目仍在
            assertNotNull(e.get("t", new PK(ByteUtil.longToBytes(1))));
            assertEquals(1, e.rowCount("t"));
            assertEquals(new HashSet<>(Arrays.asList(1L)),
                    ids(e.lookupByIndex("t", "ix_city", "beijing".getBytes(StandardCharsets.UTF_8))));
            assertEquals(new HashSet<>(Arrays.asList(1L)),
                    ids(e.lookupByIndex("t", "ix_country", "cn".getBytes(StandardCharsets.UTF_8))));
        } finally {
            e.close();
        }
    }

    @Test
    public void testRowCountAndDataSize() throws IOException {
        Path dir = temp.newFolder("stats").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            assertEquals(0, e.rowCount("users"));
            assertEquals(0, e.dataSize("users"));
            e.insert("users", user(1, "alice", 30));
            e.insert("users", user(2, "bob", 25));
            assertEquals(2, e.rowCount("users"));
            assertTrue(e.dataSize("users") > 0);
        } finally {
            e.close();
        }
    }
}
