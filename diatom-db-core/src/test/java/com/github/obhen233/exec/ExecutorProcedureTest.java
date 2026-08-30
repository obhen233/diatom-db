package com.github.obhen233.exec;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P21 存储过程 / 存储函数测试：BEGIN/END 块、DECLARE/SET/IF/WHILE、CALL 嵌套与 OUT 回写、
 * SIGNAL、DROP、重复定义拒绝、函数体（RETURN/块）作 UDF、DML 内变量引用、procedures.bin
 * 重启恢复。
 */
public class ExecutorProcedureTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static Object single(Executor ex, String sql, int col) {
        QueryResult r = ex.execute(sql);
        assertEquals("expected exactly one row", 1, r.rowCount());
        return r.value(0, col);
    }

    private static long count(Executor ex, String table) {
        return (Long) single(ex, "SELECT COUNT(*) FROM " + table, 0);
    }

    private static void expectError(Executor ex, String sql, String fragment) {
        try {
            ex.execute(sql);
            fail("expected error containing '" + fragment + "' for: " + sql);
        } catch (RuntimeException e) {
            assertTrue("error should contain '" + fragment + "', got: " + e.getMessage(),
                    String.valueOf(e.getMessage()).contains(fragment));
        }
    }

    // ==================== 过程基础 ====================

    @Test
    public void testBasicProcedureBody() throws Exception {
        StorageEngine e = newEngine();
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE t (id INT PRIMARY KEY)");
            ex.execute("CREATE PROCEDURE p(IN v INT) BEGIN INSERT INTO t VALUES (v); END");
            ex.execute("CALL p(1)");
            assertEquals(1L, count(ex, "t"));
            ex.execute("CALL p(2)");
            assertEquals(2L, count(ex, "t"));
            assertEquals(1L, count(ex, "t WHERE id = 1"));
            assertEquals(1L, count(ex, "t WHERE id = 2"));
        } finally {
            ex.close();
            e.close();
        }
    }

    @Test
    public void testDeclareSetIfElse() throws Exception {
        StorageEngine e = newEngine();
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE log (id INT PRIMARY KEY, v INT)");
            ex.execute("CREATE PROCEDURE p(IN x INT) BEGIN "
                    + "DECLARE y INT DEFAULT 0; "
                    + "IF x > 5 THEN SET y = 1; ELSE SET y = 2; END IF; "
                    + "INSERT INTO log VALUES (x, y); END");
            ex.execute("CALL p(10)");
            ex.execute("CALL p(3)");
            ex.execute("CALL p(5)");
            assertEquals(3L, count(ex, "log"));
            assertEquals(1L, single(ex, "SELECT v FROM log WHERE id = 10", 0));
            assertEquals(2L, single(ex, "SELECT v FROM log WHERE id = 3", 0));
            assertEquals(2L, single(ex, "SELECT v FROM log WHERE id = 5", 0));
        } finally {
            ex.close();
            e.close();
        }
    }

    @Test
    public void testElseIfChain() throws Exception {
        StorageEngine e = newEngine();
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE log (id INT PRIMARY KEY, v INT)");
            ex.execute("CREATE PROCEDURE p(IN x INT) BEGIN "
                    + "DECLARE y INT DEFAULT 0; "
                    + "IF x < 0 THEN SET y = -1; "
                    + "ELSEIF x = 0 THEN SET y = 0; "
                    + "ELSEIF x < 10 THEN SET y = 1; "
                    + "ELSE SET y = 2; END IF; "
                    + "INSERT INTO log VALUES (x, y); END");
            ex.execute("CALL p(-5)");   // -1
            ex.execute("CALL p(0)");    // 0
            ex.execute("CALL p(7)");    // 1
            ex.execute("CALL p(99)");   // 2
            assertEquals(-1L, single(ex, "SELECT v FROM log WHERE id = -5", 0));
            assertEquals(0L, single(ex, "SELECT v FROM log WHERE id = 0", 0));
            assertEquals(1L, single(ex, "SELECT v FROM log WHERE id = 7", 0));
            assertEquals(2L, single(ex, "SELECT v FROM log WHERE id = 99", 0));
        } finally {
            ex.close();
            e.close();
        }
    }

    @Test
    public void testWhileLoopWithVariableInDml() throws Exception {
        StorageEngine e = newEngine();
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE t (id INT PRIMARY KEY)");
            ex.execute("CREATE PROCEDURE fill(IN n INT) BEGIN "
                    + "DECLARE i INT DEFAULT 1; "
                    + "WHILE i <= n DO "
                    + "INSERT INTO t VALUES (i); "
                    + "SET i = i + 1; "
                    + "END WHILE; END");
            ex.execute("CALL fill(5)");
            assertEquals(5L, count(ex, "t"));
            // 1..5 均在
            for (int i = 1; i <= 5; i++) {
                assertEquals(1L, count(ex, "t WHERE id = " + i));
            }
        } finally {
            ex.close();
            e.close();
        }
    }

    @Test
    public void testWhileZeroIterations() throws Exception {
        StorageEngine e = newEngine();
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE t (id INT PRIMARY KEY)");
            ex.execute("CREATE PROCEDURE p(IN n INT) BEGIN "
                    + "DECLARE i INT DEFAULT 1; "
                    + "WHILE i <= n DO INSERT INTO t VALUES (i); SET i = i + 1; END WHILE; END");
            ex.execute("CALL p(0)");
            assertEquals(0L, count(ex, "t"));
        } finally {
            ex.close();
            e.close();
        }
    }

    @Test
    public void testNestedCallWithOutWriteback() throws Exception {
        StorageEngine e = newEngine();
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE log (id INT PRIMARY KEY, v INT)");
            ex.execute("CREATE PROCEDURE inner_p(IN a INT, OUT b INT) BEGIN SET b = a * 2; END");
            ex.execute("CREATE PROCEDURE outer_p(IN x INT) BEGIN "
                    + "DECLARE z INT; "
                    + "CALL inner_p(x, z); "
                    + "INSERT INTO log VALUES (x, z); END");
            ex.execute("CALL outer_p(5)");
            ex.execute("CALL outer_p(21)");
            assertEquals(10L, single(ex, "SELECT v FROM log WHERE id = 5", 0));
            assertEquals(42L, single(ex, "SELECT v FROM log WHERE id = 21", 0));
        } finally {
            ex.close();
            e.close();
        }
    }

    @Test
    public void testSignal() throws Exception {
        StorageEngine e = newEngine();
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE t (id INT PRIMARY KEY)");
            ex.execute("CREATE PROCEDURE boom(IN x INT) BEGIN "
                    + "IF x < 0 THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'negative!'; END IF; "
                    + "INSERT INTO t VALUES (x); END");
            ex.execute("CALL boom(7)");
            assertEquals(1L, count(ex, "t"));
            expectError(ex, "CALL boom(-1)", "SQLSTATE 45000");
            expectError(ex, "CALL boom(-1)", "negative!");
            assertEquals("SIGNAL 后不插入", 1L, count(ex, "t"));
        } finally {
            ex.close();
            e.close();
        }
    }

    // ==================== DDL：重复 / DROP ====================

    @Test
    public void testDuplicateProcedureRejected() throws Exception {
        StorageEngine e = newEngine();
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE t (id INT PRIMARY KEY)");
            ex.execute("CREATE PROCEDURE p() BEGIN INSERT INTO t VALUES (1); END");
            expectError(ex, "CREATE PROCEDURE p() BEGIN INSERT INTO t VALUES (2); END", "already exists");
        } finally {
            ex.close();
            e.close();
        }
    }

    @Test
    public void testDropProcedure() throws Exception {
        StorageEngine e = newEngine();
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE t (id INT PRIMARY KEY)");
            ex.execute("CREATE PROCEDURE p() BEGIN INSERT INTO t VALUES (1); END");
            ex.execute("CALL p()");
            ex.execute("DROP PROCEDURE p");
            expectError(ex, "CALL p()", "no such procedure");
            expectError(ex, "DROP PROCEDURE p", "no such procedure");
            expectError(ex, "DROP PROCEDURE nope", "no such procedure");
        } finally {
            ex.close();
            e.close();
        }
    }

    // ==================== UDF（CREATE FUNCTION） ====================

    @Test
    public void testFunctionReturnExpression() throws Exception {
        StorageEngine e = newEngine();
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE t (id INT PRIMARY KEY, v INT)");
            ex.execute("INSERT INTO t VALUES (1, 41), (2, 100)");
            ex.execute("CREATE FUNCTION add1(x INT) RETURNS INT RETURN x + 1");
            QueryResult r = ex.execute("SELECT add1(v) FROM t ORDER BY id");
            assertEquals(2, r.rowCount());
            assertEquals(42L, r.value(0, 0));
            assertEquals(101L, r.value(1, 0));
        } finally {
            ex.close();
            e.close();
        }
    }

    @Test
    public void testFunctionBlockWithReturn() throws Exception {
        StorageEngine e = newEngine();
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE t (id INT PRIMARY KEY, v INT)");
            ex.execute("INSERT INTO t VALUES (1, 5), (2, -3), (3, 0)");
            ex.execute("CREATE FUNCTION classify(x INT) RETURNS VARCHAR BEGIN "
                    + "IF x > 0 THEN RETURN 'pos'; ELSE RETURN 'nonpos'; END IF; END");
            QueryResult r = ex.execute("SELECT classify(v) FROM t ORDER BY id");
            assertEquals("pos", r.value(0, 0));
            assertEquals("nonpos", r.value(1, 0));
            assertEquals("nonpos", r.value(2, 0));
        } finally {
            ex.close();
            e.close();
        }
    }

    @Test
    public void testFunctionCalledFromProcedure() throws Exception {
        StorageEngine e = newEngine();
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE log (id INT PRIMARY KEY, v INT)");
            ex.execute("CREATE FUNCTION double_it(x INT) RETURNS INT RETURN x * 2");
            ex.execute("CREATE PROCEDURE p(IN n INT) BEGIN "
                    + "INSERT INTO log VALUES (n, double_it(n)); END");
            ex.execute("CALL p(4)");
            assertEquals(8L, single(ex, "SELECT v FROM log WHERE id = 4", 0));
        } finally {
            ex.close();
            e.close();
        }
    }

    @Test
    public void testFunctionTooFewArgs() throws Exception {
        StorageEngine e = newEngine();
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE t (id INT PRIMARY KEY, v INT)");
            ex.execute("INSERT INTO t VALUES (1, 1)");
            ex.execute("CREATE FUNCTION add1(x INT) RETURNS INT RETURN x + 1");
            expectError(ex, "SELECT add1() FROM t", "expects 1");
            expectError(ex, "SELECT add1(v, v) FROM t", "expects 1");
        } finally {
            ex.close();
            e.close();
        }
    }

    @Test
    public void testDropFunctionUnregistersUdf() throws Exception {
        StorageEngine e = newEngine();
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE t (id INT PRIMARY KEY, v INT)");
            ex.execute("INSERT INTO t VALUES (1, 2)");
            ex.execute("CREATE FUNCTION double_it(x INT) RETURNS INT RETURN x * 2");
            assertEquals(4L, single(ex, "SELECT double_it(v) FROM t WHERE id = 1", 0));
            ex.execute("DROP FUNCTION double_it");
            expectError(ex, "SELECT double_it(v) FROM t", "unknown function");
        } finally {
            ex.close();
            e.close();
        }
    }

    // ==================== 持久化（procedures.bin） ====================

    @Test
    public void testProcedurePersistsAcrossRestart() throws Exception {
        Path dir = temp.newFolder().toPath();
        StorageEngine e1 = newEngine(dir);
        Executor ex1 = new Executor(e1);
        ex1.execute("CREATE TABLE t (id INT PRIMARY KEY)");
        ex1.execute("CREATE PROCEDURE p(IN n INT) BEGIN INSERT INTO t VALUES (n); END");
        ex1.execute("CALL p(10)");
        ex1.execute("CALL p(20)");
        ex1.close();
        e1.close();

        StorageEngine e2 = newEngine(dir);
        Executor ex2 = new Executor(e2);
        try {
            assertEquals(2L, count(ex2, "t"));
            // 重启后过程仍可调用（定义从 procedures.bin 重新解析）
            ex2.execute("CALL p(30)");
            assertEquals(3L, count(ex2, "t"));
            assertEquals(1L, count(ex2, "t WHERE id = 30"));
        } finally {
            ex2.close();
            e2.close();
        }
    }

    @Test
    public void testProcedureManagerNames() throws Exception {
        StorageEngine e = newEngine();
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE t (id INT PRIMARY KEY)");
            ex.execute("CREATE PROCEDURE p() BEGIN END");
            ex.execute("CREATE FUNCTION f() RETURNS INT RETURN 1");
            assertEquals(Arrays.asList("function:f", "procedure:p"),
                    new java.util.ArrayList<>(ex.procedureManager.names()));
        } finally {
            ex.close();
            e.close();
        }
    }

    // ==================== 工具 ====================

    private StorageEngine newEngine() throws Exception {
        return newEngine(temp.newFolder().toPath());
    }

    private StorageEngine newEngine(Path dir) throws Exception {
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(dir));
        return e;
    }
}
