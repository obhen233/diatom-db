package com.github.obhen233.exec;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowDiskEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;
import com.github.obhen233.engine.row.RowMvccEngine;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P21 触发器集成测试：BEFORE/AFTER × INSERT/UPDATE/DELETE、NEW./OLD. 引用与回写、
 * 只读校验（OLD/AFTER 不可改）、链式多触发器、SIGNAL 中止、递归保护、triggers.bin
 * 重启持久化、视图 DML 触底表触发器。
 * <p>
 * 默认对 row_mem 与 row_disk 两引擎各跑一遍同一套 SQL；持久化用 row_disk 同目录重开验证。
 */
public class ExecutorTriggerTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private interface SqlCase {
        void run(Executor ex) throws Exception;
    }

    /** 对 row_mem 与 row_disk 各跑一遍用例（每引擎独立临时目录）。 */
    private void both(SqlCase body) throws Exception {
        for (boolean disk : new boolean[]{false, true}) {
            StorageEngine e = disk ? RowDiskEngine.factory().create() : RowMemoryEngine.factory().create();
            e.open(EngineContext.of(temp.newFolder().toPath()));
            try {
                body.run(new Executor(e));
            } finally {
                e.close();
            }
        }
    }

    private static void seed(Executor ex) {
        ex.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR, PRIMARY KEY (id))");
        ex.execute("INSERT INTO t VALUES (1, 'a'), (2, 'b'), (3, 'c')");
    }

    private static void seedLog(Executor ex) {
        ex.execute("CREATE TABLE log (id BIGINT NOT NULL, msg VARCHAR, PRIMARY KEY (id))");
    }

    private static Object single(Executor ex, String sql, int col) {
        QueryResult r = ex.execute(sql);
        assertEquals("expected exactly one row", 1, r.rowCount());
        return r.value(0, col);
    }

    private static void expectSqlError(Executor ex, String sql, String msgPart) {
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

    // ==================== BEFORE 触发器 ====================

    @Test
    public void testBeforeInsertModifiesNew() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE TRIGGER bi BEFORE INSERT ON t FOR EACH ROW SET NEW.name = 'X'");
            ex.execute("INSERT INTO t VALUES (4, 'd')");
            assertEquals("X", single(ex, "SELECT name FROM t WHERE id = 4", 0));
        });
    }

    @Test
    public void testBeforeInsertNewRef() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE TRIGGER bi BEFORE INSERT ON t FOR EACH ROW SET NEW.name = NEW.id");
            ex.execute("INSERT INTO t VALUES (5, 'ignored')");
            assertEquals("5", single(ex, "SELECT name FROM t WHERE id = 5", 0));
        });
    }

    @Test
    public void testBeforeInsertChangesPk() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE TRIGGER bi BEFORE INSERT ON t FOR EACH ROW SET NEW.id = NEW.id * 100");
            ex.execute("INSERT INTO t VALUES (4, 'four')");
            // 触发器把主键从 4 改到 400：行以 400 插入，原 3 行不受影响
            assertEquals("four", single(ex, "SELECT name FROM t WHERE id = 400", 0));
            assertEquals(0L, single(ex, "SELECT COUNT(*) FROM t WHERE id = 4", 0));
            assertEquals(4L, single(ex, "SELECT COUNT(*) FROM t", 0));
        });
    }

    @Test
    public void testBeforeUpdateModifiesNewFromOld() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE TRIGGER bu BEFORE UPDATE ON t FOR EACH ROW SET NEW.name = CONCAT(OLD.name, '>', NEW.name)");
            ex.execute("UPDATE t SET name = 'x' WHERE id = 1");
            assertEquals("a>x", single(ex, "SELECT name FROM t WHERE id = 1", 0));
        });
    }

    @Test
    public void testBeforeUpdateChangesPk() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE TRIGGER bu BEFORE UPDATE ON t FOR EACH ROW SET NEW.id = OLD.id + 100");
            ex.execute("UPDATE t SET name = 'moved' WHERE id = 1");
            assertEquals(0L, single(ex, "SELECT COUNT(*) FROM t WHERE id = 1", 0));
            assertEquals("moved", single(ex, "SELECT name FROM t WHERE id = 101", 0));
        });
    }

    // ==================== AFTER 触发器 ====================

    @Test
    public void testAfterInsertLogs() throws Exception {
        both(ex -> {
            seed(ex);
            seedLog(ex);
            ex.execute("CREATE TRIGGER ai AFTER INSERT ON t FOR EACH ROW INSERT INTO log VALUES (NEW.id, NEW.name)");
            ex.execute("INSERT INTO t VALUES (4, 'd')");
            assertEquals("d", single(ex, "SELECT msg FROM log WHERE id = 4", 0));
        });
    }

    @Test
    public void testAfterInsertSeesBeforeModifiedNew() throws Exception {
        both(ex -> {
            seed(ex);
            seedLog(ex);
            ex.execute("CREATE TRIGGER bi BEFORE INSERT ON t FOR EACH ROW SET NEW.name = 'B'");
            ex.execute("CREATE TRIGGER ai AFTER INSERT ON t FOR EACH ROW INSERT INTO log VALUES (NEW.id, NEW.name)");
            ex.execute("INSERT INTO t VALUES (4, 'original')");
            assertEquals("B", single(ex, "SELECT msg FROM log WHERE id = 4", 0));
        });
    }

    @Test
    public void testAfterUpdateLogs() throws Exception {
        both(ex -> {
            seed(ex);
            seedLog(ex);
            ex.execute("CREATE TRIGGER au AFTER UPDATE ON t FOR EACH ROW "
                    + "INSERT INTO log VALUES (NEW.id, CONCAT(OLD.name, '->', NEW.name))");
            ex.execute("UPDATE t SET name = 'B' WHERE id = 2");
            assertEquals("b->B", single(ex, "SELECT msg FROM log WHERE id = 2", 0));
        });
    }

    // ==================== DELETE 触发器 ====================

    @Test
    public void testBeforeDeleteLogs() throws Exception {
        both(ex -> {
            seed(ex);
            seedLog(ex);
            ex.execute("CREATE TRIGGER bd BEFORE DELETE ON t FOR EACH ROW INSERT INTO log VALUES (OLD.id, 'deleting')");
            ex.execute("DELETE FROM t WHERE id = 1");
            assertEquals("deleting", single(ex, "SELECT msg FROM log WHERE id = 1", 0));
            assertEquals(2L, single(ex, "SELECT COUNT(*) FROM t", 0));
        });
    }

    @Test
    public void testAfterDeleteLogs() throws Exception {
        both(ex -> {
            seed(ex);
            seedLog(ex);
            ex.execute("CREATE TRIGGER ad AFTER DELETE ON t FOR EACH ROW INSERT INTO log VALUES (OLD.id, 'deleted')");
            ex.execute("DELETE FROM t WHERE id = 1");
            assertEquals("deleted", single(ex, "SELECT msg FROM log WHERE id = 1", 0));
        });
    }

    @Test
    public void testNoNewOnDelete() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE TRIGGER bd BEFORE DELETE ON t FOR EACH ROW SET NEW.name = 'x'");
            expectSqlError(ex, "DELETE FROM t WHERE id = 1", "no row binding");
        });
    }

    // ==================== 只读校验（OLD / AFTER） ====================

    @Test
    public void testOldReadonly() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE TRIGGER bu BEFORE UPDATE ON t FOR EACH ROW SET OLD.name = 'x'");
            expectSqlError(ex, "UPDATE t SET name = 'y' WHERE id = 1", "read-only");
        });
    }

    @Test
    public void testAfterNewReadonly() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE TRIGGER ai AFTER INSERT ON t FOR EACH ROW SET NEW.name = 'x'");
            expectSqlError(ex, "INSERT INTO t VALUES (4, 'd')", "read-only");
        });
    }

    @Test
    public void testAfterDeleteOldReadonly() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE TRIGGER ad AFTER DELETE ON t FOR EACH ROW SET OLD.name = 'x'");
            expectSqlError(ex, "DELETE FROM t WHERE id = 1", "read-only");
        });
    }

    // ==================== 定义管理 ====================

    @Test
    public void testDuplicateAndDropTrigger() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE TRIGGER bi BEFORE INSERT ON t FOR EACH ROW SET NEW.name = 'X'");
            expectSqlError(ex, "CREATE TRIGGER bi BEFORE INSERT ON t FOR EACH ROW SET NEW.name = 'Y'", "already exists");
            ex.execute("INSERT INTO t VALUES (4, 'd')");
            assertEquals("X", single(ex, "SELECT name FROM t WHERE id = 4", 0));
            ex.execute("DROP TRIGGER bi");
            ex.execute("INSERT INTO t VALUES (5, 'e')");
            assertEquals("e", single(ex, "SELECT name FROM t WHERE id = 5", 0));
            expectSqlError(ex, "DROP TRIGGER bi", "no such trigger");
        });
    }

    @Test
    public void testTriggerOnMissingTableRejected() throws Exception {
        both(ex -> {
            expectSqlError(ex,
                    "CREATE TRIGGER bt BEFORE INSERT ON nope FOR EACH ROW SET NEW.name = 'x'", "no such table");
        });
    }

    // ==================== 链式 / 多语句 / 语句级 ====================

    @Test
    public void testMultipleBeforeTriggersChain() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE TRIGGER trg_a BEFORE INSERT ON t FOR EACH ROW SET NEW.name = 'A'");
            ex.execute("CREATE TRIGGER trg_b BEFORE INSERT ON t FOR EACH ROW SET NEW.name = CONCAT(NEW.name, '+B')");
            ex.execute("INSERT INTO t VALUES (5, 'x')");
            assertEquals("A+B", single(ex, "SELECT name FROM t WHERE id = 5", 0));
        });
    }

    @Test
    public void testBlockBodyWithDeclare() throws Exception {
        both(ex -> {
            seed(ex);
            seedLog(ex);
            ex.execute("CREATE TRIGGER ai AFTER INSERT ON t FOR EACH ROW BEGIN "
                    + "DECLARE v VARCHAR DEFAULT 'via-var'; "
                    + "INSERT INTO log VALUES (NEW.id, v); END");
            ex.execute("INSERT INTO t VALUES (4, 'd')");
            assertEquals("via-var", single(ex, "SELECT msg FROM log WHERE id = 4", 0));
        });
    }

    @Test
    public void testFiresPerRowForMultiRowInsert() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE TRIGGER bi BEFORE INSERT ON t FOR EACH ROW SET NEW.name = 'X'");
            ex.execute("INSERT INTO t VALUES (4, 'a'), (5, 'b'), (6, 'c')");
            assertEquals(3L, single(ex, "SELECT COUNT(*) FROM t WHERE name = 'X'", 0));
        });
    }

    @Test
    public void testTriggerFiresThroughView() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE TRIGGER bi BEFORE INSERT ON t FOR EACH ROW SET NEW.name = 'X'");
            ex.execute("CREATE VIEW v AS SELECT id, name FROM t");
            ex.execute("INSERT INTO v VALUES (4, 'd')");
            assertEquals("X", single(ex, "SELECT name FROM t WHERE id = 4", 0));
        });
    }

    // ==================== SIGNAL / 递归 ====================

    @Test
    public void testTriggerSignalRollsBack() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE TRIGGER bi BEFORE INSERT ON t FOR EACH ROW "
                    + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'blocked'");
            expectSqlError(ex, "INSERT INTO t VALUES (4, 'd')", "blocked");
            assertEquals(3L, single(ex, "SELECT COUNT(*) FROM t", 0)); // 回滚，无新行
        });
    }

    @Test
    public void testRecursionGuard() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE TRIGGER ri BEFORE INSERT ON t FOR EACH ROW "
                    + "INSERT INTO t VALUES (NEW.id, NEW.name)");
            expectSqlError(ex, "INSERT INTO t VALUES (9, 'x')", "trigger recursion depth exceeded");
            assertEquals(3L, single(ex, "SELECT COUNT(*) FROM t", 0));
        });
    }

    // ==================== 语句级撤销（#48） ====================

    /**
     * #48：显式事务内，AFTER 触发器内嵌 DML 成功后外层语句报错 → 语句级撤销须同时覆盖
     * 内嵌写入与外层已写入行。旧实现嵌套 beginStatement 覆写撤销日志，行写入的撤销记录丢失。
     * row_mvcc 专属（row_mem/row_disk 无语句级撤销）；触发器按名升序触发，故嵌套写触发器
     * 名排序靠前（aa_log 先于 zz_block 的 SIGNAL）。
     */
    @Test
    public void testAfterTriggerNestedWriteUndoOnError() throws Exception {
        RowMvccEngine e = (RowMvccEngine) RowMvccEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        try {
            Executor ex = new Executor(e);
            seed(ex);
            seedLog(ex);
            ex.execute("CREATE TRIGGER aa_log AFTER INSERT ON t FOR EACH ROW INSERT INTO log VALUES (NEW.id, 'logged')");
            ex.execute("CREATE TRIGGER zz_block AFTER INSERT ON t FOR EACH ROW "
                    + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'blocked'");
            ex.execute("BEGIN");
            expectSqlError(ex, "INSERT INTO t VALUES (9, 'x')", "blocked");
            // 语句级回滚：外层行 9 与触发器内嵌 log 写入均撤销；事务仍活动
            assertEquals(0L, single(ex, "SELECT COUNT(*) FROM t WHERE id = 9", 0));
            assertEquals(0L, single(ex, "SELECT COUNT(*) FROM log", 0));
            // 事务内继续写（log 无触发器）正常提交
            ex.execute("INSERT INTO log VALUES (100, 'survivor')");
            ex.execute("COMMIT");
            assertEquals(3L, single(ex, "SELECT COUNT(*) FROM t", 0));
            assertEquals(1L, single(ex, "SELECT COUNT(*) FROM log", 0));
        } finally {
            e.close();
        }
    }

    // ==================== 持久化 ====================

    @Test
    public void testTriggerPersistsAcrossRestart() throws Exception {
        Path dir = temp.newFolder().toPath();
        StorageEngine e1 = RowDiskEngine.factory().create();
        e1.open(EngineContext.of(dir));
        Executor ex1 = new Executor(e1);
        ex1.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR, PRIMARY KEY (id))");
        ex1.execute("CREATE TRIGGER bi BEFORE INSERT ON t FOR EACH ROW SET NEW.name = 'X'");
        ex1.close();
        e1.close();

        StorageEngine e2 = RowDiskEngine.factory().create();
        e2.open(EngineContext.of(dir));
        Executor ex2 = new Executor(e2);
        try {
            ex2.execute("INSERT INTO t VALUES (1, 'a')");
            assertEquals("X", single(ex2, "SELECT name FROM t WHERE id = 1", 0));
        } finally {
            ex2.close();
            e2.close();
        }
    }
}
