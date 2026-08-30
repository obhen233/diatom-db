package com.github.obhen233.exec;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

/**
 * P26 约束强制测试（Executor 层 ConstraintManager，row_mem 引擎）：
 * UNIQUE（INSERT/UPDATE 重复、NULL 跳过、ALTER ADD/DROP）、FOREIGN KEY（子行父行存在性、
 * 父行 CASCADE / SET NULL / RESTRICT、引用列未变不触发、级联深度上限）。
 */
public class ExecutorConstraintTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private Executor newExecutor() throws Exception {
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        return new Executor(e);
    }

    private static void expectSqlError(Executor ex, String sql, String msgPart) {
        try {
            ex.execute(sql);
            fail("expected SqlExecException for: " + sql);
        } catch (SqlExecException e) {
            if (msgPart != null) {
                if (!e.getMessage().contains(msgPart)) {
                    fail("message should contain '" + msgPart + "' but was: " + e.getMessage());
                }
            }
        }
    }

    private static Object single(Executor ex, String sql, int col) {
        QueryResult r = ex.execute(sql);
        assertEquals("expected exactly one row", 1, r.rowCount());
        return r.value(0, col);
    }

    private static long count(Executor ex, String table) {
        return (Long) single(ex, "SELECT COUNT(*) FROM " + table, 0);
    }

    // ==================== UNIQUE ====================

    @Test
    public void testUniqueInsertDuplicate() throws Exception {
        Executor ex = newExecutor();
        ex.execute("CREATE TABLE t (id INT PRIMARY KEY, email VARCHAR UNIQUE)");
        ex.execute("INSERT INTO t VALUES (1, 'a@x')");
        ex.execute("INSERT INTO t VALUES (2, 'b@x')");
        expectSqlError(ex, "INSERT INTO t VALUES (3, 'a@x')",
                "Duplicate entry for UNIQUE constraint on (email)");
        assertEquals(2L, count(ex, "t"));
    }

    @Test
    public void testTableLevelCompositeUnique() throws Exception {
        Executor ex = newExecutor();
        ex.execute("CREATE TABLE t (id INT PRIMARY KEY, a VARCHAR, b VARCHAR, UNIQUE (a, b))");
        ex.execute("INSERT INTO t VALUES (1, 'x', 'y')");
        expectSqlError(ex, "INSERT INTO t VALUES (2, 'x', 'y')",
                "Duplicate entry for UNIQUE constraint on (a, b)");
        ex.execute("INSERT INTO t VALUES (2, 'x', 'z')"); // 单列重复但组合不同：允许
        assertEquals(2L, count(ex, "t"));
    }

    @Test
    public void testUniqueUpdateDuplicate() throws Exception {
        Executor ex = newExecutor();
        ex.execute("CREATE TABLE t (id INT PRIMARY KEY, email VARCHAR UNIQUE)");
        ex.execute("INSERT INTO t VALUES (1, 'a@x'), (2, 'b@x')");
        expectSqlError(ex, "UPDATE t SET email = 'a@x' WHERE id = 2",
                "Duplicate entry for UNIQUE constraint on (email)");
        // 失败语句已回滚：email 未变
        assertEquals("b@x", single(ex, "SELECT email FROM t WHERE id = 2", 0));
    }

    @Test
    public void testUniqueUpdateSelfKeepsOwnValue() throws Exception {
        Executor ex = newExecutor();
        ex.execute("CREATE TABLE t (id INT PRIMARY KEY, email VARCHAR UNIQUE)");
        ex.execute("INSERT INTO t VALUES (1, 'a@x')");
        // UPDATE 排除自身：把 email 设为自己的值不冲突
        ex.execute("UPDATE t SET email = 'a@x' WHERE id = 1");
        assertEquals(1L, count(ex, "t"));
    }

    @Test
    public void testUniqueNullsAllowed() throws Exception {
        Executor ex = newExecutor();
        ex.execute("CREATE TABLE t (id INT PRIMARY KEY, email VARCHAR UNIQUE)");
        ex.execute("INSERT INTO t VALUES (1, NULL)");
        ex.execute("INSERT INTO t VALUES (2, NULL)"); // MySQL：唯一列多个 NULL 允许
        assertEquals(2L, count(ex, "t"));
    }

    @Test
    public void testAlterAddUniqueThenEnforce() throws Exception {
        Executor ex = newExecutor();
        ex.execute("CREATE TABLE t (id INT PRIMARY KEY, email VARCHAR)");
        ex.execute("INSERT INTO t VALUES (1, 'a@x')");
        ex.execute("ALTER TABLE t ADD UNIQUE (email)");
        expectSqlError(ex, "INSERT INTO t VALUES (2, 'a@x')",
                "Duplicate entry for UNIQUE constraint on (email)");
        ex.execute("INSERT INTO t VALUES (2, 'b@x')");
        assertEquals(2L, count(ex, "t"));
    }

    @Test
    public void testAlterAddUniqueOnExistingDuplicateFails() throws Exception {
        Executor ex = newExecutor();
        ex.execute("CREATE TABLE t (id INT PRIMARY KEY, email VARCHAR)");
        ex.execute("INSERT INTO t VALUES (1, 'a@x'), (2, 'a@x')");
        expectSqlError(ex, "ALTER TABLE t ADD UNIQUE (email)",
                "Duplicate entry for UNIQUE constraint on (email)");
    }

    @Test
    public void testAlterDropUnique() throws Exception {
        Executor ex = newExecutor();
        ex.execute("CREATE TABLE t (id INT PRIMARY KEY, email VARCHAR UNIQUE)");
        ex.execute("ALTER TABLE t DROP UNIQUE (email)");
        ex.execute("INSERT INTO t VALUES (1, 'a@x'), (2, 'a@x')"); // 约束已删，重复允许
        assertEquals(2L, count(ex, "t"));
    }

    // ==================== 外键：子行写路径 ====================

    @Test
    public void testFkCreateMissingRefTableFails() throws Exception {
        Executor ex = newExecutor();
        expectSqlError(ex, "CREATE TABLE child (id INT PRIMARY KEY, pid INT, "
                + "FOREIGN KEY (pid) REFERENCES nosuch(id))", "no such table");
    }

    @Test
    public void testFkTypeMismatchFails() throws Exception {
        Executor ex = newExecutor();
        ex.execute("CREATE TABLE parent (id BIGINT PRIMARY KEY)");
        expectSqlError(ex, "CREATE TABLE child (id INT PRIMARY KEY, pid INT, "
                + "FOREIGN KEY (pid) REFERENCES parent(id))", "type mismatch");
    }

    @Test
    public void testFkChildInsertMissingParentFails() throws Exception {
        Executor ex = newExecutor();
        ex.execute("CREATE TABLE parent (id INT PRIMARY KEY)");
        ex.execute("CREATE TABLE child (id INT PRIMARY KEY, pid INT, "
                + "FOREIGN KEY (pid) REFERENCES parent(id))");
        ex.execute("INSERT INTO parent VALUES (1)");
        expectSqlError(ex, "INSERT INTO child VALUES (10, 99)",
                "Cannot add or update a child row");
    }

    @Test
    public void testFkChildInsertValid() throws Exception {
        Executor ex = newExecutor();
        ex.execute("CREATE TABLE parent (id INT PRIMARY KEY)");
        ex.execute("CREATE TABLE child (id INT PRIMARY KEY, pid INT, "
                + "FOREIGN KEY (pid) REFERENCES parent(id))");
        ex.execute("INSERT INTO parent VALUES (1)");
        ex.execute("INSERT INTO child VALUES (10, 1)");
        assertEquals(1L, count(ex, "child"));
    }

    @Test
    public void testFkNullSkipsCheck() throws Exception {
        Executor ex = newExecutor();
        ex.execute("CREATE TABLE parent (id INT PRIMARY KEY)");
        ex.execute("CREATE TABLE child (id INT PRIMARY KEY, pid INT, "
                + "FOREIGN KEY (pid) REFERENCES parent(id))");
        ex.execute("INSERT INTO child VALUES (10, NULL)"); // NULL 外键不校验
        assertEquals(1L, count(ex, "child"));
    }

    @Test
    public void testFkNonPkRefColumn() throws Exception {
        Executor ex = newExecutor();
        ex.execute("CREATE TABLE parent (id INT PRIMARY KEY, code VARCHAR UNIQUE)");
        ex.execute("CREATE TABLE child (id INT PRIMARY KEY, code VARCHAR, "
                + "FOREIGN KEY (code) REFERENCES parent(code))");
        ex.execute("INSERT INTO parent VALUES (1, 'P1')");
        ex.execute("INSERT INTO child VALUES (10, 'P1')");
        expectSqlError(ex, "INSERT INTO child VALUES (11, 'MISSING')",
                "Cannot add or update a child row");
    }

    // ==================== 外键：父行 DELETE ====================

    @Test
    public void testFkRestrictDelete() throws Exception {
        Executor ex = newExecutor();
        ex.execute("CREATE TABLE parent (id INT PRIMARY KEY)");
        ex.execute("CREATE TABLE child (id INT PRIMARY KEY, pid INT, "
                + "FOREIGN KEY (pid) REFERENCES parent(id))");
        ex.execute("INSERT INTO parent VALUES (1)");
        ex.execute("INSERT INTO child VALUES (10, 1)");
        expectSqlError(ex, "DELETE FROM parent WHERE id = 1",
                "Cannot delete or update a parent row");
        assertEquals(1L, count(ex, "parent"));
    }

    @Test
    public void testFkCascadeDelete() throws Exception {
        Executor ex = newExecutor();
        ex.execute("CREATE TABLE parent (id INT PRIMARY KEY)");
        ex.execute("CREATE TABLE child (id INT PRIMARY KEY, pid INT, "
                + "FOREIGN KEY (pid) REFERENCES parent(id) ON DELETE CASCADE)");
        ex.execute("INSERT INTO parent VALUES (1), (2)");
        ex.execute("INSERT INTO child VALUES (10, 1), (20, 1), (30, 2)");
        ex.execute("DELETE FROM parent WHERE id = 1");
        assertEquals(1L, count(ex, "child")); // 子行 10/20 级联删除，仅 30 保留
        assertEquals(1L, single(ex, "SELECT COUNT(*) FROM child WHERE id = 30", 0));
    }

    @Test
    public void testFkSetNullDelete() throws Exception {
        Executor ex = newExecutor();
        ex.execute("CREATE TABLE parent (id INT PRIMARY KEY)");
        ex.execute("CREATE TABLE child (id INT PRIMARY KEY, pid INT, "
                + "FOREIGN KEY (pid) REFERENCES parent(id) ON DELETE SET NULL)");
        ex.execute("INSERT INTO parent VALUES (1)");
        ex.execute("INSERT INTO child VALUES (10, 1)");
        ex.execute("DELETE FROM parent WHERE id = 1");
        assertNull(single(ex, "SELECT pid FROM child WHERE id = 10", 0));
    }

    @Test
    public void testFkSetNullOnNotNullableFails() throws Exception {
        Executor ex = newExecutor();
        ex.execute("CREATE TABLE parent (id INT PRIMARY KEY)");
        ex.execute("CREATE TABLE child (id INT PRIMARY KEY, pid INT NOT NULL, "
                + "FOREIGN KEY (pid) REFERENCES parent(id) ON DELETE SET NULL)");
        ex.execute("INSERT INTO parent VALUES (1)");
        ex.execute("INSERT INTO child VALUES (10, 1)");
        expectSqlError(ex, "DELETE FROM parent WHERE id = 1",
                "Cannot set null on non-nullable foreign key column 'pid'");
    }

    // ==================== 外键：父行 UPDATE ====================

    @Test
    public void testFkRestrictUpdate() throws Exception {
        Executor ex = newExecutor();
        ex.execute("CREATE TABLE parent (id INT PRIMARY KEY)");
        ex.execute("CREATE TABLE child (id INT PRIMARY KEY, pid INT, "
                + "FOREIGN KEY (pid) REFERENCES parent(id))");
        ex.execute("INSERT INTO parent VALUES (1)");
        ex.execute("INSERT INTO child VALUES (10, 1)");
        expectSqlError(ex, "UPDATE parent SET id = 100 WHERE id = 1",
                "Cannot delete or update a parent row");
        assertEquals(1L, count(ex, "parent"));
    }

    @Test
    public void testFkCascadeUpdate() throws Exception {
        Executor ex = newExecutor();
        ex.execute("CREATE TABLE parent (id INT PRIMARY KEY)");
        ex.execute("CREATE TABLE child (id INT PRIMARY KEY, pid INT, "
                + "FOREIGN KEY (pid) REFERENCES parent(id) ON UPDATE CASCADE)");
        ex.execute("INSERT INTO parent VALUES (1)");
        ex.execute("INSERT INTO child VALUES (10, 1)");
        ex.execute("UPDATE parent SET id = 100 WHERE id = 1");
        assertEquals(100L, single(ex, "SELECT pid FROM child WHERE id = 10", 0));
    }

    @Test
    public void testFkSetNullUpdate() throws Exception {
        Executor ex = newExecutor();
        ex.execute("CREATE TABLE parent (id INT PRIMARY KEY)");
        ex.execute("CREATE TABLE child (id INT PRIMARY KEY, pid INT, "
                + "FOREIGN KEY (pid) REFERENCES parent(id) ON UPDATE SET NULL)");
        ex.execute("INSERT INTO parent VALUES (1)");
        ex.execute("INSERT INTO child VALUES (10, 1)");
        ex.execute("UPDATE parent SET id = 100 WHERE id = 1");
        assertNull(single(ex, "SELECT pid FROM child WHERE id = 10", 0));
    }

    @Test
    public void testFkUpdateNoRefChangeDoesNotCascade() throws Exception {
        Executor ex = newExecutor();
        ex.execute("CREATE TABLE parent (id INT PRIMARY KEY, name VARCHAR)");
        ex.execute("CREATE TABLE child (id INT PRIMARY KEY, pid INT, "
                + "FOREIGN KEY (pid) REFERENCES parent(id) ON UPDATE CASCADE)");
        ex.execute("INSERT INTO parent VALUES (1, 'old')");
        ex.execute("INSERT INTO child VALUES (10, 1)");
        ex.execute("UPDATE parent SET name = 'new' WHERE id = 1"); // 引用列未变：不触发级联
        assertEquals(1L, single(ex, "SELECT pid FROM child WHERE id = 10", 0));
        assertEquals("new", single(ex, "SELECT name FROM parent WHERE id = 1", 0));
    }

    // ==================== 级联深度上限 ====================

    @Test
    public void testCascadeDepthCap() throws Exception {
        Executor ex = newExecutor();
        ex.execute("CREATE TABLE t (id INT PRIMARY KEY, pid INT, "
                + "FOREIGN KEY (pid) REFERENCES t(id) ON DELETE CASCADE)");
        ex.execute("INSERT INTO t VALUES (1, NULL)");
        for (int i = 2; i <= 40; i++) {
            ex.execute("INSERT INTO t VALUES (" + i + ", " + (i - 1) + ")");
        }
        expectSqlError(ex, "DELETE FROM t WHERE id = 1", "exceeds max depth");
    }
}
