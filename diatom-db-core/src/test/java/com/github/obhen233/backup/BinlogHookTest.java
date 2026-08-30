package com.github.obhen233.backup;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.common.Config;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.PersistenceMode;
import com.github.obhen233.engine.MixStorageEngine;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.TransactionalEngine;
import com.github.obhen233.engine.column.ColumnDiskEngine;
import com.github.obhen233.engine.column.ColumnMemoryEngine;
import com.github.obhen233.engine.row.RowCodec;
import com.github.obhen233.engine.row.RowDiskEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;
import com.github.obhen233.exec.Executor;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * P20 binlog 挂钩测试：row_disk / col_disk 写入路径把已提交变更记入 binlog；
 * mix 下磁盘子引擎共享同一 binlog（统一位点）；事务提交成批记入（共享 commitTs）；
 * 回滚不产生 binlog；内存引擎（row_mem）不记 binlog。
 */
public class BinlogHookTest {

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

    private static RowDiskEngine rowDisk(Path dir) throws IOException {
        RowDiskEngine e = (RowDiskEngine) RowDiskEngine.factory().create();
        e.open(EngineContext.of(dir));
        return e;
    }

    private static ColumnDiskEngine colDisk(Path dir) throws IOException {
        ColumnDiskEngine e = (ColumnDiskEngine) ColumnDiskEngine.factory().create();
        e.open(EngineContext.of(dir));
        return e;
    }

    /** row_disk 自动提交 DML：CREATE/INSERT/UPDATE/DELETE 全部入 binlog，含前像。 */
    @Test
    public void testRowDiskDmlLogged() throws IOException {
        Path dir = temp.newFolder("rd").toPath();
        RowDiskEngine e = rowDisk(dir);
        try {
            e.createTable(users());
            BinlogManager b = e.binlogManager();
            assertNotNull("row_disk 应启用 binlog", b);
            long p0 = b.position();
            e.insert("users", user(1, "alice", 30));
            e.update("users", new PK(ByteUtil.longToBytes(1)), user(1, "alice", 31));
            e.delete("users", new PK(ByteUtil.longToBytes(1)));

            List<BinlogEntry> all = b.readFrom(p0);
            assertEquals(3, all.size());
            assertEquals(BinlogEntry.Type.INSERT, all.get(0).type());
            assertEquals("users", all.get(0).table());
            assertArrayEquals(ByteUtil.longToBytes(1), all.get(0).key());
            assertNull(all.get(0).undoValue());
            assertNotNull(all.get(0).value());

            assertEquals(BinlogEntry.Type.UPDATE, all.get(1).type());
            assertNotNull(all.get(1).undoValue()); // 前像 alice@30
            Row old1 = RowCodec.decodeRow(all.get(1).undoValue());
            assertArrayEquals(ByteUtil.intToBytes(30), old1.get(2));
            Row new1 = RowCodec.decodeRow(all.get(1).value());
            assertArrayEquals(ByteUtil.intToBytes(31), new1.get(2));

            assertEquals(BinlogEntry.Type.DELETE, all.get(2).type());
            assertNull(all.get(2).value());
            assertNotNull(all.get(2).undoValue()); // 被删行 alice@31
            Row old2 = RowCodec.decodeRow(all.get(2).undoValue());
            assertArrayEquals(ByteUtil.intToBytes(31), old2.get(2));

            assertEquals(4, b.position());
        } finally {
            e.close();
        }
    }

    /** row_disk 事务提交：整批 overlay 记入 binlog，共享 commitTs，LSN 连续。 */
    @Test
    public void testRowDiskTransactionBatch() throws IOException {
        Path dir = temp.newFolder("rxtx").toPath();
        RowDiskEngine e = rowDisk(dir);
        try {
            e.createTable(users());
            BinlogManager b = e.binlogManager();
            long p0 = b.position();

            TransactionalEngine tx = (TransactionalEngine) e;
            tx.begin();
            e.insert("users", user(1, "a", 1));
            e.insert("users", user(2, "b", 2));
            e.update("users", new PK(ByteUtil.longToBytes(1)), user(1, "a", 11));
            tx.commit();

            List<BinlogEntry> all = b.readFrom(p0);
            // 净效应：pk=1 事务内 INSERT+UPDATE → 一条 INSERT（最终值 age=11）；pk=2 → INSERT
            assertEquals(2, all.size());
            assertEquals(BinlogEntry.Type.INSERT, all.get(0).type());
            assertEquals(BinlogEntry.Type.INSERT, all.get(1).type());
            Set<Integer> ages = new HashSet<>();
            for (BinlogEntry en : all) {
                assertNull("净 INSERT undo 为 null", en.undoValue());
                ages.add(ByteUtil.bytesToInt(RowCodec.decodeRow(en.value()).get(2)));
            }
            assertTrue("pk=1 最终值 age=11", ages.contains(11));
            assertTrue("pk=2 age=2", ages.contains(2));
            // 同一事务共享 commitTs + LSN 连续
            assertEquals(all.get(0).commitTs(), all.get(1).commitTs());
            assertEquals(all.get(0).lsn() + 1, all.get(1).lsn());
        } finally {
            e.close();
        }
    }

    /** row_disk 回滚：树从未写入，binlog 也无记录。 */
    @Test
    public void testRowDiskRollbackNoBinlog() throws IOException {
        Path dir = temp.newFolder("rxrb").toPath();
        RowDiskEngine e = rowDisk(dir);
        try {
            e.createTable(users());
            BinlogManager b = e.binlogManager();
            long p0 = b.position();

            TransactionalEngine tx = (TransactionalEngine) e;
            tx.begin();
            e.insert("users", user(1, "a", 1));
            tx.rollback();

            assertEquals("回滚不产生 binlog 记录", 0, b.readFrom(p0).size());
        } finally {
            e.close();
        }
    }

    /** col_disk 自动提交 DML：INSERT/UPDATE/DELETE 入 binlog，含前像。 */
    @Test
    public void testColDiskDmlLogged() throws IOException {
        Path dir = temp.newFolder("cd").toPath();
        ColumnDiskEngine e = colDisk(dir);
        try {
            e.createTable(users());
            BinlogManager b = e.binlogManager();
            assertNotNull("col_disk 应启用 binlog", b);
            long p0 = b.position();
            e.insert("users", user(1, "alice", 30));
            e.update("users", new PK(ByteUtil.longToBytes(1)), user(1, "alice", 31));
            e.delete("users", new PK(ByteUtil.longToBytes(1)));

            List<BinlogEntry> all = b.readFrom(p0);
            assertEquals(3, all.size());
            assertEquals(BinlogEntry.Type.INSERT, all.get(0).type());
            assertNull(all.get(0).undoValue());
            assertEquals(BinlogEntry.Type.UPDATE, all.get(1).type());
            assertNotNull(all.get(1).undoValue());
            Row old1 = RowCodec.decodeRow(all.get(1).undoValue());
            assertArrayEquals(ByteUtil.intToBytes(30), old1.get(2));
            assertEquals(BinlogEntry.Type.DELETE, all.get(2).type());
            assertNotNull(all.get(2).undoValue());
        } finally {
            e.close();
        }
    }

    /** mix：row_disk + col_disk 子引擎写同一共享 binlog（统一位点）；row_mem 不记。 */
    @Test
    public void testMixSharedBinlog() throws Exception {
        Path dir = temp.newFolder("mix").toPath();
        MixStorageEngine mix = MixStorageEngine.create("row_mem", EngineContext.of(dir));
        Executor ex = new Executor(mix);
        try {
            BinlogManager b = mix.binlogManager();
            assertNotNull("mix 应提供共享 binlog", b);
            ex.execute("CREATE TABLE r (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id)) ENGINE=row_disk");
            ex.execute("CREATE TABLE c (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id)) ENGINE=col_disk");
            ex.execute("CREATE TABLE m (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id)) ENGINE=row_mem");
            ex.execute("INSERT INTO r VALUES (1, 'a')");
            ex.execute("INSERT INTO c VALUES (1, 'a')");
            ex.execute("INSERT INTO m VALUES (1, 'a')"); // 内存表不记 binlog

            List<BinlogEntry> all = b.readAll();
            // CREATE r(1) + CREATE c(2) + INSERT r(3) + INSERT c(4)，row_mem 无记录
            assertEquals(4, all.size());
            assertEquals(BinlogEntry.Type.CREATE_TABLE, all.get(0).type());
            assertEquals("r", all.get(0).table());
            assertEquals(BinlogEntry.Type.CREATE_TABLE, all.get(1).type());
            assertEquals("c", all.get(1).table());
            assertEquals(BinlogEntry.Type.INSERT, all.get(2).type());
            assertEquals("r", all.get(2).table());
            assertEquals(BinlogEntry.Type.INSERT, all.get(3).type());
            assertEquals("c", all.get(3).table());
            // 统一位点连续
            for (int i = 0; i < 4; i++) {
                assertEquals(i + 1, all.get(i).lsn());
            }
        } finally {
            mix.close();
        }
    }

    /** 内存引擎（row_mem）自 P30 起启用 binlog（快吞/慢吐）：DML/DDL 记入，flush 时 force。 */
    @Test
    public void testRowMemBinlogEnabled() throws IOException {
        Path dir = temp.newFolder("rm").toPath();
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(dir));
        try {
            BinlogManager b = e.binlogManager();
            assertNotNull("row_mem 应启用 binlog（P30 快吞/慢吐）", b);
            long p0 = b.position();
            e.createTable(users());
            e.insert("users", user(1, "a", 1));
            e.update("users", new PK(ByteUtil.longToBytes(1)), user(1, "a", 2));
            e.delete("users", new PK(ByteUtil.longToBytes(1)));
            assertTrue(e.rowCount("users") == 0);

            List<BinlogEntry> all = b.readFrom(p0);
            assertEquals(4, all.size());
            assertEquals(BinlogEntry.Type.CREATE_TABLE, all.get(0).type());
            assertEquals(BinlogEntry.Type.INSERT, all.get(1).type());
            assertEquals(BinlogEntry.Type.UPDATE, all.get(2).type());
            assertEquals(BinlogEntry.Type.DELETE, all.get(3).type());
            // 不逐条 force：durablePosition < position，直到 flush/close 才推进
            assertTrue("未 force 前 durablePosition 不推进",
                    b.durablePosition() < b.position());
            e.flush();
            assertEquals("flush 后 durablePosition 追平 position", b.position(), b.durablePosition());
        } finally {
            e.close();
        }
    }

    /** row_mem NONE 纯内存：不建 binlog（无磁盘工件）。 */
    @Test
    public void testRowMemNoneNoBinlog() throws IOException {
        Path dir = temp.newFolder("rmn").toPath();
        Config cfg = new Config();
        cfg.set(PersistenceMode.KEY, "none");
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(new EngineContext.Builder().dbPath(dir).config(cfg).build());
        try {
            assertNull("row_mem NONE 纯内存不建 binlog", e.binlogManager());
        } finally {
            e.close();
        }
    }

    // ==================== #33 B8 col_mem binlog ====================

    /** col_mem 自动提交 DML：CREATE/INSERT/UPDATE/DELETE 全部入 binlog，含前像（#33 B8）。 */
    @Test
    public void testColMemBinlogEnabled() throws IOException {
        Path dir = temp.newFolder("cm").toPath();
        ColumnMemoryEngine e = (ColumnMemoryEngine) ColumnMemoryEngine.factory().create();
        e.open(EngineContext.of(dir));
        try {
            BinlogManager b = e.binlogManager();
            assertNotNull("col_mem 应启用 binlog（#33 B8）", b);
            long p0 = b.position();
            e.createTable(users());
            e.insert("users", user(1, "a", 1));
            e.update("users", new PK(ByteUtil.longToBytes(1)), user(1, "a", 2));
            e.delete("users", new PK(ByteUtil.longToBytes(1)));

            List<BinlogEntry> all = b.readFrom(p0);
            assertEquals(4, all.size());
            assertEquals(BinlogEntry.Type.CREATE_TABLE, all.get(0).type());
            assertEquals(BinlogEntry.Type.INSERT, all.get(1).type());
            assertNull(all.get(1).undoValue());
            assertEquals(BinlogEntry.Type.UPDATE, all.get(2).type());
            assertNotNull(all.get(2).undoValue());
            Row old = RowCodec.decodeRow(all.get(2).undoValue());
            assertArrayEquals(ByteUtil.intToBytes(1), old.get(2)); // 前像 age=1
            assertEquals(BinlogEntry.Type.DELETE, all.get(3).type());
            assertNotNull(all.get(3).undoValue());
            Row del = RowCodec.decodeRow(all.get(3).undoValue());
            assertArrayEquals(ByteUtil.intToBytes(2), del.get(2)); // 被删行 age=2
            // 不逐条 force：durablePosition < position，直到 flush/close 才推进
            assertTrue("未 force 前 durablePosition 不推进", b.durablePosition() < b.position());
            e.flush();
            assertEquals("flush 后 durablePosition 追平 position", b.position(), b.durablePosition());
        } finally {
            e.close();
        }
    }

    /** col_mem NONE 纯内存：不建 binlog（无磁盘工件）（#33 B8）。 */
    @Test
    public void testColMemNoneNoBinlog() throws IOException {
        Path dir = temp.newFolder("cmn").toPath();
        Config cfg = new Config();
        cfg.set(PersistenceMode.KEY, "none");
        ColumnMemoryEngine e = (ColumnMemoryEngine) ColumnMemoryEngine.factory().create();
        e.open(new EngineContext.Builder().dbPath(dir).config(cfg).build());
        try {
            assertNull("col_mem NONE 纯内存不建 binlog", e.binlogManager());
        } finally {
            e.close();
        }
    }

    /** mix：col_mem 子引擎写共享 binlog（统一位点）；row_mem 仍自建隔离 binlog 不共享（#33 B8）。 */
    @Test
    public void testMixColMemSharedBinlog() throws Exception {
        Path dir = temp.newFolder("mixcm").toPath();
        MixStorageEngine mix = MixStorageEngine.create("row_mem", EngineContext.of(dir));
        Executor ex = new Executor(mix);
        try {
            BinlogManager b = mix.binlogManager();
            long p0 = b.position();
            ex.execute("CREATE TABLE cm (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id)) ENGINE=col_mem");
            ex.execute("INSERT INTO cm VALUES (1, 'a')");
            ex.execute("UPDATE cm SET v = 'b' WHERE id = 1");
            ex.execute("DELETE FROM cm WHERE id = 1");

            List<BinlogEntry> all = b.readFrom(p0);
            assertEquals(4, all.size());
            assertEquals(BinlogEntry.Type.CREATE_TABLE, all.get(0).type());
            assertEquals("cm", all.get(0).table());
            assertEquals(BinlogEntry.Type.INSERT, all.get(1).type());
            assertEquals(BinlogEntry.Type.UPDATE, all.get(2).type());
            assertNotNull("UPDATE 含前像（闪回补偿）", all.get(2).undoValue());
            Row old = RowCodec.decodeRow(all.get(2).undoValue());
            assertArrayEquals("a".getBytes(StandardCharsets.UTF_8), old.get(1));
            assertEquals(BinlogEntry.Type.DELETE, all.get(3).type());
            assertNotNull(all.get(3).undoValue());
        } finally {
            mix.close();
        }
    }
}
