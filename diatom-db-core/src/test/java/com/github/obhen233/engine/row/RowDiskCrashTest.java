package com.github.obhen233.engine.row;

import com.github.obhen233.common.ByteUtil;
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
import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/**
 * RowDiskCrashTest：引擎级崩溃恢复（WAL 即持久性来源）。
 * <p>
 * 通过「删除聚簇树文件」模拟树未持久化/丢失，重启后数据必须由 WAL 全量重建：
 * <ul>
 *   <li>已提交数据不丢：WAL 中完整落盘的记录全部重放；</li>
 *   <li>未提交/中止事务被回滚：其记录即使已落盘也被提交集过滤排除；</li>
 *   <li>torn WAL 残尾被容忍，恢复不抛异常。</li>
 * </ul>
 */
public class RowDiskCrashTest {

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

    private static StorageEngine open(Path dir) throws IOException {
        StorageEngine e = RowDiskEngine.factory().create();
        e.open(EngineContext.of(dir));
        return e;
    }

    private static void assertUser(StorageEngine e, long id, String name, int age) {
        Row got = e.get("users", new PK(ByteUtil.longToBytes(id)));
        assertNotNull("row " + id + " should exist", got);
        assertEquals(age, ByteUtil.bytesToInt(got.get(2)));
    }

    /** 树文件丢失 → WAL 全量重建，已提交数据不丢。 */
    @Test
    public void testWALReconstructsAfterTreeLost() throws IOException {
        Path dir = temp.newFolder("lost").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            for (long i = 1; i <= 10; i++) {
                e.insert("users", user(i, "u" + i, (int) i));
            }
        } finally {
            e.close();
        }
        Files.delete(dir.resolve("users.tree"));

        StorageEngine e2 = open(dir);
        try {
            assertEquals(10, e2.rowCount("users"));
            assertUser(e2, 1, "u1", 1);
            assertUser(e2, 10, "u10", 10);
        } finally {
            e2.close();
        }
    }

    /** 未提交事务：BEGIN + INSERT 已落盘，但无 COMMIT → 恢复时整组排除（回滚）。 */
    @Test
    public void testUncommittedTransactionRolledBack() throws IOException {
        Path dir = temp.newFolder("uncommitted").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1));
            TransactionalEngine tx = (TransactionalEngine) e;
            tx.begin();
            e.insert("users", user(2, "b", 2)); // 未提交
        } finally {
            e.close(); // force WAL：BEGIN + INSERT 均落盘，但无 COMMIT
        }
        Files.delete(dir.resolve("users.tree"));

        StorageEngine e2 = open(dir);
        try {
            assertEquals("未提交事务应被回滚", 1, e2.rowCount("users"));
            assertUser(e2, 1, "a", 1);
            assertNull("未提交行不得恢复", e2.get("users", new PK(ByteUtil.longToBytes(2))));
        } finally {
            e2.close();
        }
    }

    /** 已中止事务：BEGIN + INSERT + ABORT → 恢复时排除。 */
    @Test
    public void testAbortedTransactionRolledBack() throws IOException {
        Path dir = temp.newFolder("aborted").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1));
            TransactionalEngine tx = (TransactionalEngine) e;
            tx.begin();
            e.insert("users", user(2, "b", 2));
            tx.rollback();
        } finally {
            e.close();
        }
        Files.delete(dir.resolve("users.tree"));

        StorageEngine e2 = open(dir);
        try {
            assertEquals(1, e2.rowCount("users"));
            assertNull(e2.get("users", new PK(ByteUtil.longToBytes(2))));
        } finally {
            e2.close();
        }
    }

    /**
     * #53：drop 的崩溃窗口一致性。修复后 DROP_TABLE 先 force 落盘再删树文件；即使崩溃留下
     * 残留树文件（删除未完成），恢复也必须：表不存在 + 残留文件被清理（deleteAllTableFiles），
     * 绝不把 CREATE_TABLE+INSERT 重放成"复活"。
     */
    @Test
    public void testDropCrashWindowNoTableNoResidue() throws IOException {
        Path dir = temp.newFolder("drop-crash").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            for (long i = 1; i <= 3; i++) {
                e.insert("users", user(i, "u" + i, (int) i));
            }
            e.dropTable("users");
        } finally {
            e.close();
        }
        // 模拟崩溃窗口残留：DROP_TABLE 已落盘但树文件未删净
        Files.write(dir.resolve("users.tree"), new byte[]{'x'});

        StorageEngine e2 = open(dir);
        try {
            assertNull("表必须不存在", e2.schema("users"));
            assertEquals("无残留表", 0, e2.tableNames().size());
        } finally {
            e2.close();
        }
        assertFalse("恢复应清理残留树文件", Files.exists(dir.resolve("users.tree")));
    }

    /** torn WAL 残尾：恢复不抛异常，残尾前的完整记录全部恢复。 */
    @Test
    public void testTornWalTailTolerated() throws IOException {
        Path dir = temp.newFolder("torn").toPath();
        StorageEngine e = open(dir);
        try {
            e.createTable(users());
            for (long i = 1; i <= 5; i++) {
                e.insert("users", user(i, "u" + i, (int) i));
            }
        } finally {
            e.close();
        }
        // 追加残缺帧：帧头声称 1MB 载荷但只有 8 字节
        Files.write(dir.resolve(RowDiskEngine.WAL_FILE),
                java.nio.ByteBuffer.allocate(8).putInt(1_000_000).putInt(0).array(),
                java.nio.file.StandardOpenOption.APPEND);
        Files.delete(dir.resolve("users.tree"));

        StorageEngine e2 = open(dir);
        try {
            assertEquals("torn 残尾应被丢弃，前 5 条仍恢复", 5, e2.rowCount("users"));
            assertUser(e2, 5, "u5", 5);
        } finally {
            e2.close();
        }
    }
}
