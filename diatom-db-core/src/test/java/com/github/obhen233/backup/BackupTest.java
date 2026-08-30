package com.github.obhen233.backup;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.MixStorageEngine;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowDiskEngine;
import com.github.obhen233.exec.Executor;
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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * P20 备份/恢复验收测试：全量备份 + RESTORE 恢复到备份点一致；增量备份只拷全量之后的
 * binlog 段；全量 + 增量重放后一致；PITR 按 LSN/时间恢复到误操作之前；mix 恢复按
 * CREATE_TABLE 记录中的引擎名路由子引擎。
 */
public class BackupTest {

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

    private static RowDiskEngine openRowDisk(Path dir) throws IOException {
        RowDiskEngine e = (RowDiskEngine) RowDiskEngine.factory().create();
        e.open(EngineContext.of(dir));
        return e;
    }

    private static Restore.EngineOpener rowDiskOpener() {
        return dbPath -> openRowDisk(dbPath);
    }

    private static int age(StorageEngine e, long id) {
        Row r = e.get("users", new PK(ByteUtil.longToBytes(id)));
        assertNotNull("row " + id, r);
        return ByteUtil.bytesToInt(r.get(2));
    }

    private static void closeQuietly(StorageEngine e) {
        if (e != null) {
            try {
                e.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** 全量备份 + 增量重放后恢复到最新：数据 = 全量 + 增量，且增量段只含全量之后记录。 */
    @Test
    public void testFullAndIncrementalRestore() throws IOException {
        Path db = temp.newFolder("db").toPath();
        Path backupDir = temp.newFolder("bk").toPath();
        RowDiskEngine e = openRowDisk(db);
        RowDiskEngine r = null;
        try {
            e.createTable(users());
            for (long id = 1; id <= 3; id++) {
                e.insert("users", user(id, "n" + id, (int) (20 + id)));
            }
            FullBackup.Result fb = FullBackup.backup(e, backupDir);
            long p = fb.position;
            assertEquals(4, p); // CREATE_TABLE + 3 INSERT

            // 增量段只含全量之后的记录
            e.insert("users", user(4, "four", 24));
            e.insert("users", user(5, "five", 25));
            IncrementalBackup.Result ib = IncrementalBackup.backup(e.binlogManager(), backupDir, p);
            assertEquals(6, ib.to);
            List<Path> segs = IncrementalBackup.incrementalSegments(backupDir);
            assertEquals(1, segs.size());
            List<BinlogEntry> recs = BinlogReader.readAll(segs.get(0));
            assertEquals(2, recs.size());
            assertTrue("增量只含全量之后位点", recs.get(0).lsn() > p);

            // 恢复到最新 = 全量 + 增量
            Path restored = temp.newFolder("restored").toPath();
            Restore.restore(restored, backupDir, rowDiskOpener(), 0, 0);
            r = openRowDisk(restored);
            assertEquals(5, r.rowCount("users"));
            assertEquals(24, age(r, 4));
            assertEquals(25, age(r, 5));
            assertEquals(21, age(r, 1));
        } finally {
            e.close();
            closeQuietly(r);
        }
    }

    /** 误操作（批量 UPDATE 改错值）后，RESTORE TO LSN 恢复到误操作之前。 */
    @Test
    public void testPitrByLsnBeforeAccident() throws IOException {
        Path db = temp.newFolder("db").toPath();
        Path backupDir = temp.newFolder("bk").toPath();
        RowDiskEngine e = openRowDisk(db);
        RowDiskEngine before = null;
        RowDiskEngine latest = null;
        try {
            e.createTable(users());
            for (long id = 1; id <= 3; id++) {
                e.insert("users", user(id, "n" + id, (int) (20 + id)));
            }
            FullBackup.Result fb = FullBackup.backup(e, backupDir);
            long p = fb.position;
            // 误操作：全部 age 改错为 999
            for (long id = 1; id <= 3; id++) {
                e.update("users", new PK(ByteUtil.longToBytes(id)), user(id, "n" + id, 999));
            }
            IncrementalBackup.backup(e.binlogManager(), backupDir, p);

            // 恢复到误操作之前（targetLsn = 全量位点，跳过全部增量）
            Path beforeDir = temp.newFolder("before").toPath();
            Restore.restore(beforeDir, backupDir, rowDiskOpener(), p, 0);
            before = openRowDisk(beforeDir);
            assertEquals(3, before.rowCount("users"));
            assertEquals(21, age(before, 1));
            assertEquals(23, age(before, 3));
            // 恢复到最新：误操作也被重放
            Path latestDir = temp.newFolder("latest").toPath();
            Restore.restore(latestDir, backupDir, rowDiskOpener(), 0, 0);
            latest = openRowDisk(latestDir);
            assertEquals(999, age(latest, 1));
            assertEquals(999, age(latest, 3));
        } finally {
            e.close();
            closeQuietly(before);
            closeQuietly(latest);
        }
    }

    /** PITR 按提交时间（TO TIME）：同事务记录共享 commitTs，按时间过滤保持事务原子性。 */
    @Test
    public void testPitrByTime() throws IOException {
        Path db = temp.newFolder("db").toPath();
        Path backupDir = temp.newFolder("bk").toPath();
        RowDiskEngine e = openRowDisk(db);
        RowDiskEngine before = null;
        RowDiskEngine atAccident = null;
        RowDiskEngine latest = null;
        try {
            BinlogManager b = e.binlogManager();
            long t0 = 1000L, t1 = 2000L, t2 = 3000L;
            b.setClock(() -> t0);
            e.createTable(users());
            for (long id = 1; id <= 3; id++) {
                e.insert("users", user(id, "n" + id, (int) (20 + id)));
            }
            FullBackup.Result fb = FullBackup.backup(e, backupDir);
            long p = fb.position;
            b.setClock(() -> t1); // 误操作时刻
            for (long id = 1; id <= 3; id++) {
                e.update("users", new PK(ByteUtil.longToBytes(id)), user(id, "n" + id, 999));
            }
            b.setClock(() -> t2); // 误操作之后
            e.insert("users", user(7, "seven", 77));
            e.insert("users", user(8, "eight", 88));
            IncrementalBackup.backup(b, backupDir, p);

            // TO TIME = 误操作前一刻：只含全量
            Path beforeDir = temp.newFolder("before").toPath();
            Restore.restore(beforeDir, backupDir, rowDiskOpener(), 0, t0);
            before = openRowDisk(beforeDir);
            assertEquals(3, before.rowCount("users"));
            assertEquals(21, age(before, 1));
            // TO TIME = 误操作时刻：全量 + 误操作（无 7/8）
            Path accidentDir = temp.newFolder("accident").toPath();
            Restore.restore(accidentDir, backupDir, rowDiskOpener(), 0, t1);
            atAccident = openRowDisk(accidentDir);
            assertEquals(3, atAccident.rowCount("users"));
            assertEquals(999, age(atAccident, 1));
            // TO TIME = 最新：全部
            Path latestDir = temp.newFolder("latest").toPath();
            Restore.restore(latestDir, backupDir, rowDiskOpener(), 0, t2);
            latest = openRowDisk(latestDir);
            assertEquals(5, latest.rowCount("users"));
            assertEquals(77, age(latest, 7));
            assertEquals(999, age(latest, 2));
        } finally {
            e.close();
            closeQuietly(before);
            closeQuietly(atAccident);
            closeQuietly(latest);
        }
    }

    /** mix：全量位点之后新建的表按 CREATE_TABLE 记录中的引擎名路由回原子引擎。 */
    @Test
    public void testMixRestoreRoutesByEngineName() throws Exception {
        Path db = temp.newFolder("db").toPath();
        Path backupDir = temp.newFolder("bk").toPath();
        MixStorageEngine mix = MixStorageEngine.create("row_mem", EngineContext.of(db));
        MixStorageEngine r = null;
        try {
            Executor ex = new Executor(mix);
            ex.execute("CREATE TABLE r (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id)) ENGINE=row_disk");
            ex.execute("INSERT INTO r VALUES (1, 'a')");
            FullBackup.Result fb = FullBackup.backup(mix, backupDir);
            long p = fb.position;

            // 全量位点之后：新建 col_disk 表并写入
            ex.execute("CREATE TABLE c (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id)) ENGINE=col_disk");
            ex.execute("INSERT INTO c VALUES (1, 'x')");
            IncrementalBackup.backup(mix.binlogManager(), backupDir, p);

            Path restored = temp.newFolder("restored").toPath();
            Restore.restore(restored, backupDir,
                    dbPath -> MixStorageEngine.create("row_mem", EngineContext.of(dbPath)), 0, 0);

            // 数据恢复正确
            r = MixStorageEngine.create("row_mem", EngineContext.of(restored));
            assertEquals(1L, r.rowCount("r"));
            assertEquals(1L, r.rowCount("c"));
            assertNotNull(r.schema("c"));
            // 路由证明：c 建在 col_disk 子引擎（col-disk-catalog.bin 含表名 c），而非默认 row_mem
            Path colCatalog = restored.resolve("col_disk").resolve("col-disk-catalog.bin");
            assertTrue("col_disk catalog exists", Files.exists(colCatalog));
            String content = new String(Files.readAllBytes(colCatalog), StandardCharsets.UTF_8);
            assertTrue("col_disk catalog contains table c: " + content, content.contains("c"));
        } finally {
            mix.close();
            closeQuietly(r);
        }
    }
}
