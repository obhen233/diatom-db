package com.github.obhen233.exec;

import com.github.obhen233.backup.BinlogManager;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.row.RowDiskEngine;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.Date;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P20 SQL 级备份/恢复/闪回/binlog 清理验收：BACKUP DATABASE / RESTORE DATABASE /
 * FLASHBACK TABLE / PURGE BINLOG 四类语句经 Executor 端到端。
 */
public class ExecutorBackupTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    /** row_disk 引擎 + 执行器绑定（binlog 随引擎）。 */
    private static final class Holder {
        final RowDiskEngine engine;
        final Executor ex;

        Holder(RowDiskEngine engine) {
            this.engine = engine;
            this.ex = new Executor(engine);
        }
    }

    private static Holder openRowDisk(Path dir) throws Exception {
        RowDiskEngine e = (RowDiskEngine) RowDiskEngine.factory().create();
        e.open(EngineContext.of(dir));
        return new Holder(e);
    }

    private static void expectError(Executor ex, String sql, String msgPart) {
        try {
            ex.execute(sql);
            fail("expected exception for: " + sql);
        } catch (RuntimeException e) {
            if (msgPart != null) {
                assertTrue("message should contain '" + msgPart + "': " + e.getMessage(),
                        e.getMessage() != null && e.getMessage().contains(msgPart));
            }
        }
    }

    /** 与 Parser 同一 SimpleDateFormat（默认时区）格式化，保证 TO TIME 字符串往返精确。 */
    private static String timeStr(long ts) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(ts));
    }

    private static void closeQuietly(Holder h) {
        if (h != null) {
            try {
                h.engine.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** BACKUP DATABASE 全量 + INCREMENTAL 增量，RESTORE DATABASE 恢复到最新 = 全量 + 增量。 */
    @Test
    public void testFullAndIncrementalBackupRestoreSql() throws Exception {
        Path db = temp.newFolder("db").toPath();
        Path bk = temp.newFolder("bk").toPath();
        Holder h = openRowDisk(db);
        Holder r = null;
        try {
            h.ex.execute("CREATE TABLE users (id BIGINT NOT NULL, name VARCHAR, age INT, PRIMARY KEY (id))");
            h.ex.execute("INSERT INTO users VALUES (1, 'a', 20), (2, 'b', 21), (3, 'c', 22)");

            QueryResult full = h.ex.execute("BACKUP DATABASE TO '" + bk + "'");
            assertTrue(full.message(), full.message().startsWith("full backup done"));

            // 全量之后继续写入 → 增量备份
            h.ex.execute("INSERT INTO users VALUES (4, 'd', 24), (5, 'e', 25)");
            QueryResult incr = h.ex.execute("BACKUP DATABASE INCREMENTAL TO '" + bk + "'");
            assertTrue(incr.message(), incr.message().startsWith("incremental backup done"));

            // 恢复到最新 = 全量 + 增量
            Path restored = temp.newFolder("restored").toPath();
            h.ex.execute("RESTORE DATABASE FROM '" + bk + "' INTO '" + restored + "'");
            r = openRowDisk(restored);
            assertEquals(5L, r.ex.execute("SELECT COUNT(*) FROM users").value(0, 0));
            assertEquals("d", r.ex.execute("SELECT name FROM users WHERE id = 4").value(0, 0));
            assertEquals(25L, r.ex.execute("SELECT age FROM users WHERE id = 5").value(0, 0));
            assertEquals(20L, r.ex.execute("SELECT age FROM users WHERE id = 1").value(0, 0));
        } finally {
            h.engine.close();
            closeQuietly(r);
        }
    }

    /** RESTORE DATABASE ... TO LSN n：误操作（批量改错值）后恢复到误操作之前。 */
    @Test
    public void testRestorePitrByLsnSql() throws Exception {
        Path db = temp.newFolder("db").toPath();
        Path bk = temp.newFolder("bk").toPath();
        Holder h = openRowDisk(db);
        Holder before = null;
        Holder latest = null;
        try {
            h.ex.execute("CREATE TABLE users (id BIGINT NOT NULL, name VARCHAR, age INT, PRIMARY KEY (id))");
            h.ex.execute("INSERT INTO users VALUES (1, 'a', 20), (2, 'b', 21), (3, 'c', 22)");
            // 全量位点 = CREATE_TABLE(1) + 3 INSERT(2,3,4) = 4
            h.ex.execute("BACKUP DATABASE TO '" + bk + "'");

            // 误操作：全部 age 改错为 999（lsn 5,6,7）
            h.ex.execute("UPDATE users SET age = 999");
            h.ex.execute("BACKUP DATABASE INCREMENTAL TO '" + bk + "'");

            // TO LSN 4：跳过全部增量 → 误操作之前
            Path beforeDir = temp.newFolder("before").toPath();
            h.ex.execute("RESTORE DATABASE FROM '" + bk + "' INTO '" + beforeDir + "' TO LSN 4");
            before = openRowDisk(beforeDir);
            assertEquals(3L, before.ex.execute("SELECT COUNT(*) FROM users").value(0, 0));
            assertEquals(20L, before.ex.execute("SELECT age FROM users WHERE id = 1").value(0, 0));
            assertEquals(22L, before.ex.execute("SELECT age FROM users WHERE id = 3").value(0, 0));

            // 恢复到最新：误操作也被重放
            Path latestDir = temp.newFolder("latest").toPath();
            h.ex.execute("RESTORE DATABASE FROM '" + bk + "' INTO '" + latestDir + "'");
            latest = openRowDisk(latestDir);
            assertEquals(999L, latest.ex.execute("SELECT age FROM users WHERE id = 1").value(0, 0));
            assertEquals(999L, latest.ex.execute("SELECT age FROM users WHERE id = 3").value(0, 0));
        } finally {
            h.engine.close();
            closeQuietly(before);
            closeQuietly(latest);
        }
    }

    /** RESTORE DATABASE ... TO TIME 'ts'：同事务共享 commitTs，按时间过滤保持事务原子性。 */
    @Test
    public void testRestorePitrByTimeSql() throws Exception {
        Path db = temp.newFolder("db").toPath();
        Path bk = temp.newFolder("bk").toPath();
        Holder h = openRowDisk(db);
        Holder before = null;
        Holder atAccident = null;
        Holder latest = null;
        try {
            BinlogManager b = h.engine.binlogManager();
            long t0 = 1000L, t1 = 2000L, t2 = 3000L;
            b.setClock(() -> t0);
            h.ex.execute("CREATE TABLE users (id BIGINT NOT NULL, name VARCHAR, age INT, PRIMARY KEY (id))");
            h.ex.execute("INSERT INTO users VALUES (1, 'a', 20), (2, 'b', 21), (3, 'c', 22)");
            h.ex.execute("BACKUP DATABASE TO '" + bk + "'");

            b.setClock(() -> t1); // 误操作时刻
            h.ex.execute("UPDATE users SET age = 999");
            b.setClock(() -> t2); // 误操作之后
            h.ex.execute("INSERT INTO users VALUES (7, 'g', 77), (8, 'h', 88)");
            h.ex.execute("BACKUP DATABASE INCREMENTAL TO '" + bk + "'");

            // TO TIME 误操作前一刻：只含全量
            Path beforeDir = temp.newFolder("before").toPath();
            h.ex.execute("RESTORE DATABASE FROM '" + bk + "' INTO '" + beforeDir
                    + "' TO TIME '" + timeStr(t0) + "'");
            before = openRowDisk(beforeDir);
            assertEquals(3L, before.ex.execute("SELECT COUNT(*) FROM users").value(0, 0));
            assertEquals(20L, before.ex.execute("SELECT age FROM users WHERE id = 1").value(0, 0));

            // TO TIME 误操作时刻：全量 + 误操作（无 7/8）
            Path accidentDir = temp.newFolder("accident").toPath();
            h.ex.execute("RESTORE DATABASE FROM '" + bk + "' INTO '" + accidentDir
                    + "' TO TIME '" + timeStr(t1) + "'");
            atAccident = openRowDisk(accidentDir);
            assertEquals(3L, atAccident.ex.execute("SELECT COUNT(*) FROM users").value(0, 0));
            assertEquals(999L, atAccident.ex.execute("SELECT age FROM users WHERE id = 2").value(0, 0));

            // TO TIME 最新：全部
            Path latestDir = temp.newFolder("latest").toPath();
            h.ex.execute("RESTORE DATABASE FROM '" + bk + "' INTO '" + latestDir
                    + "' TO TIME '" + timeStr(t2) + "'");
            latest = openRowDisk(latestDir);
            assertEquals(5L, latest.ex.execute("SELECT COUNT(*) FROM users").value(0, 0));
            assertEquals(77L, latest.ex.execute("SELECT age FROM users WHERE id = 7").value(0, 0));
            assertEquals(999L, latest.ex.execute("SELECT age FROM users WHERE id = 2").value(0, 0));
        } finally {
            h.engine.close();
            closeQuietly(before);
            closeQuietly(atAccident);
            closeQuietly(latest);
        }
    }

    /** FLASHBACK TABLE t TO BEFORE LSN n：撤销边界点（含）之后该表 DML，恢复到边界点之前。 */
    @Test
    public void testFlashbackTableSql() throws Exception {
        Path db = temp.newFolder("db").toPath();
        Holder h = openRowDisk(db);
        try {
            // lsn 1..4：CREATE + 3 INSERT；lsn 5：把 id=3 的 age 改错为 999
            h.ex.execute("CREATE TABLE users (id BIGINT NOT NULL, name VARCHAR, age INT, PRIMARY KEY (id))");
            h.ex.execute("INSERT INTO users VALUES (1, 'a', 20), (2, 'b', 21), (3, 'c', 22)");
            h.ex.execute("UPDATE users SET age = 999 WHERE id = 3");
            assertEquals(999L, h.ex.execute("SELECT age FROM users WHERE id = 3").value(0, 0));

            // 撤销 lsn >= 5 的记录（误更新）→ id=3 恢复前像 age=22
            QueryResult fb = h.ex.execute("FLASHBACK TABLE users TO BEFORE LSN 5");
            assertTrue(fb.message(), fb.message().contains("compensated 1 record(s)"));
            assertEquals(3L, h.ex.execute("SELECT COUNT(*) FROM users").value(0, 0));
            assertEquals(22L, h.ex.execute("SELECT age FROM users WHERE id = 3").value(0, 0));
            assertEquals(21L, h.ex.execute("SELECT age FROM users WHERE id = 2").value(0, 0));
        } finally {
            h.engine.close();
        }
    }

    /** FLASHBACK TABLE ... TO BEFORE TIME 'ts'：按提交时间撤销边界点之后的 DML。 */
    @Test
    public void testFlashbackByTimeSql() throws Exception {
        Path db = temp.newFolder("db").toPath();
        Holder h = openRowDisk(db);
        try {
            BinlogManager b = h.engine.binlogManager();
            long t0 = 1000L, t1 = 2000L;
            b.setClock(() -> t0);
            h.ex.execute("CREATE TABLE users (id BIGINT NOT NULL, name VARCHAR, age INT, PRIMARY KEY (id))");
            h.ex.execute("INSERT INTO users VALUES (1, 'a', 20), (2, 'b', 21)");
            b.setClock(() -> t1); // 误操作时刻
            h.ex.execute("DELETE FROM users WHERE id = 1");
            h.ex.execute("UPDATE users SET age = 99 WHERE id = 2");

            // 撤销 commitTs >= t1 的记录：重插 id=1、回写 id=2 前像 age=21
            QueryResult fb = h.ex.execute("FLASHBACK TABLE users TO BEFORE TIME '" + timeStr(t1) + "'");
            assertTrue(fb.message(), fb.message().contains("compensated 2 record(s)"));
            assertEquals(2L, h.ex.execute("SELECT COUNT(*) FROM users").value(0, 0));
            assertEquals(20L, h.ex.execute("SELECT age FROM users WHERE id = 1").value(0, 0));
            assertEquals(21L, h.ex.execute("SELECT age FROM users WHERE id = 2").value(0, 0));
        } finally {
            h.engine.close();
        }
    }

    /** PURGE BINLOG TO LSN n / BEFORE TIME 'ts'：SQL 可执行，不破坏后续备份。 */
    @Test
    public void testPurgeBinlogSql() throws Exception {
        Path db = temp.newFolder("db").toPath();
        Path bk = temp.newFolder("bk").toPath();
        Holder h = openRowDisk(db);
        try {
            h.ex.execute("CREATE TABLE users (id BIGINT NOT NULL, name VARCHAR, age INT, PRIMARY KEY (id))");
            h.ex.execute("INSERT INTO users VALUES (1, 'a', 20), (2, 'b', 21), (3, 'c', 22)");

            // 单段时至少保留 1 段，不删
            QueryResult p1 = h.ex.execute("PURGE BINLOG TO LSN 2");
            assertTrue(p1.message(), p1.message().startsWith("purged"));
            // 时间窗口清理
            QueryResult p2 = h.ex.execute("PURGE BINLOG BEFORE TIME '2030-01-01 00:00:00'");
            assertTrue(p2.message(), p2.message().startsWith("purged"));

            // 清理后备份接续仍可用
            h.ex.execute("BACKUP DATABASE TO '" + bk + "'");
            h.ex.execute("INSERT INTO users VALUES (4, 'd', 24)");
            QueryResult incr = h.ex.execute("BACKUP DATABASE INCREMENTAL TO '" + bk + "'");
            assertTrue(incr.message(), incr.message().startsWith("incremental backup done"));
        } finally {
            h.engine.close();
        }
    }

    /** 无 binlog 的引擎（row_mvcc；P30 起 row_mem 已启用 binlog）执行备份/闪回 → 明确报错。 */
    @Test
    public void testNoBinlogEngineErrors() throws Exception {
        Path dir = temp.newFolder("db").toPath();
        com.github.obhen233.engine.row.RowMvccEngine e =
                (com.github.obhen233.engine.row.RowMvccEngine)
                        com.github.obhen233.engine.row.RowMvccEngine.factory().create();
        e.open(EngineContext.of(dir));
        try {
            Executor ex = new Executor(e);
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))");
            ex.execute("INSERT INTO t VALUES (1)");
            expectError(ex, "BACKUP DATABASE TO 'x'", "has no binlog");
            expectError(ex, "BACKUP DATABASE INCREMENTAL TO 'x'", "has no binlog");
            expectError(ex, "FLASHBACK TABLE t TO BEFORE LSN 1", "has no binlog");
            expectError(ex, "PURGE BINLOG TO LSN 1", "has no binlog");
        } finally {
            e.close();
        }
    }
}
