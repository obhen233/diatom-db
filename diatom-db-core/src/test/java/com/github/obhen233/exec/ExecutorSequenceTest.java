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
 * P23 序列与自增主键执行器测试：CREATE/DROP SEQUENCE、NEXT VALUE FOR / NEXTVAL()/CURRVAL()、
 * AUTO_INCREMENT 列自动分配、LAST_INSERT_ID、序列值不随事务回滚、重启后从持久化水位继续。
 * <p>
 * 默认对 row_mem 与 row_disk 两引擎各跑一遍同一套 SQL（两引擎均实现 SequenceStore）；
 * 事务不回滚语义用 row_disk（TransactionalEngine）单独验证；重启持久化用同目录重开验证。
 */
public class ExecutorSequenceTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private interface SqlCase {
        void run(Executor ex) throws Exception;
    }

    /** 对 row_mem 与 row_disk 各跑一遍用例（每引擎独立临时目录）。 */
    private void both(SqlCase body) throws Exception {
        for (boolean disk : new boolean[]{false, true}) {
            StorageEngine e = engine(disk);
            e.open(EngineContext.of(temp.newFolder().toPath()));
            try {
                body.run(new Executor(e));
            } finally {
                e.close();
            }
        }
    }

    private static StorageEngine engine(boolean disk) {
        return disk ? RowDiskEngine.factory().create() : RowMemoryEngine.factory().create();
    }

    /** 单行虚拟表：SELECT NEXTVAL(...) 等需要 FROM 子句的表达式求值用。 */
    private static void seedDummy(Executor ex) {
        ex.execute("CREATE TABLE _dummy (id BIGINT NOT NULL, PRIMARY KEY (id))");
        ex.execute("INSERT INTO _dummy VALUES (1)");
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

    // ==================== 序列 ====================

    @Test
    public void testCreateDropSequence() throws Exception {
        both(ex -> {
            seedDummy(ex);
            ex.execute("CREATE SEQUENCE s");
            assertEquals(1L, ex.execute("SELECT NEXTVAL('s') FROM _dummy").value(0, 0));
            assertEquals(2L, ex.execute("SELECT NEXTVAL('s') FROM _dummy").value(0, 0));
            ex.execute("DROP SEQUENCE s");
            expectError(ex, "SELECT NEXTVAL('s') FROM _dummy", "no such sequence");
        });
    }

    @Test
    public void testSequenceStartIncrement() throws Exception {
        both(ex -> {
            seedDummy(ex);
            ex.execute("CREATE SEQUENCE s START WITH 10 INCREMENT BY 5");
            assertEquals(10L, ex.execute("SELECT NEXTVAL('s') FROM _dummy").value(0, 0));
            assertEquals(15L, ex.execute("SELECT NEXTVAL('s') FROM _dummy").value(0, 0));
            assertEquals(20L, ex.execute("SELECT NEXTVAL('s') FROM _dummy").value(0, 0));
        });
    }

    @Test
    public void testSequenceDecrement() throws Exception {
        both(ex -> {
            seedDummy(ex);
            ex.execute("CREATE SEQUENCE s START WITH 10 INCREMENT BY -1 MINVALUE 1");
            assertEquals(10L, ex.execute("SELECT NEXTVAL('s') FROM _dummy").value(0, 0));
            assertEquals(9L, ex.execute("SELECT NEXTVAL('s') FROM _dummy").value(0, 0));
            assertEquals(8L, ex.execute("SELECT NEXTVAL('s') FROM _dummy").value(0, 0));
        });
    }

    @Test
    public void testSequenceCycle() throws Exception {
        both(ex -> {
            seedDummy(ex);
            ex.execute("CREATE SEQUENCE s START WITH 1 MINVALUE 1 MAXVALUE 3 CYCLE");
            for (long v : new long[]{1, 2, 3, 1, 2, 3}) {
                assertEquals(v, ex.execute("SELECT NEXTVAL('s') FROM _dummy").value(0, 0));
            }
        });
    }

    @Test
    public void testSequenceExhausted() throws Exception {
        both(ex -> {
            seedDummy(ex);
            ex.execute("CREATE SEQUENCE s START WITH 1 MAXVALUE 3");
            ex.execute("SELECT NEXTVAL('s') FROM _dummy");
            ex.execute("SELECT NEXTVAL('s') FROM _dummy");
            ex.execute("SELECT NEXTVAL('s') FROM _dummy");
            expectError(ex, "SELECT NEXTVAL('s') FROM _dummy", "exceeded its MAXVALUE");
        });
    }

    @Test
    public void testDuplicateSequence() throws Exception {
        both(ex -> {
            ex.execute("CREATE SEQUENCE s");
            expectError(ex, "CREATE SEQUENCE s", "already exists");
        });
    }

    @Test
    public void testCurrval() throws Exception {
        both(ex -> {
            seedDummy(ex);
            ex.execute("CREATE SEQUENCE s");
            ex.execute("SELECT NEXTVAL('s') FROM _dummy");
            ex.execute("SELECT NEXTVAL('s') FROM _dummy");
            assertEquals(2L, ex.execute("SELECT CURRVAL('s') FROM _dummy").value(0, 0));
        });
    }

    @Test
    public void testCurrvalNotDefined() throws Exception {
        both(ex -> {
            seedDummy(ex);
            ex.execute("CREATE SEQUENCE s");
            expectError(ex, "SELECT CURRVAL('s') FROM _dummy", "not yet defined");
        });
    }

    @Test
    public void testNextValueForInInsert() throws Exception {
        both(ex -> {
            ex.execute("CREATE SEQUENCE s");
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))");
            ex.execute("INSERT INTO t VALUES (NEXT VALUE FOR s), (NEXT VALUE FOR s), (NEXT VALUE FOR s)");
            assertEquals(1L, ex.execute("SELECT MIN(id) FROM t").value(0, 0));
            assertEquals(3L, ex.execute("SELECT MAX(id) FROM t").value(0, 0));
            assertEquals(3L, ex.execute("SELECT COUNT(*) FROM t").value(0, 0));
        });
    }

    @Test
    public void testSequenceInvalidParams() throws Exception {
        both(ex -> {
            expectError(ex, "CREATE SEQUENCE s MINVALUE 5 MAXVALUE 3", "exceeds MAXVALUE");
            expectError(ex, "CREATE SEQUENCE s START WITH 10 MAXVALUE 5", "out of range");
        });
    }

    // ==================== AUTO_INCREMENT ====================

    @Test
    public void testAutoIncrementInsert() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL AUTO_INCREMENT, name VARCHAR, PRIMARY KEY (id))");
            ex.execute("INSERT INTO t (name) VALUES ('a'), ('b'), ('c')");
            assertEquals(3L, ex.execute("SELECT COUNT(*) FROM t").value(0, 0));
            assertEquals(1L, ex.execute("SELECT MIN(id) FROM t").value(0, 0));
            assertEquals(3L, ex.execute("SELECT MAX(id) FROM t").value(0, 0));
        });
    }

    @Test
    public void testAutoIncrementExplicitAndLastInsertId() throws Exception {
        both(ex -> {
            seedDummy(ex);
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL AUTO_INCREMENT, name VARCHAR, PRIMARY KEY (id))");
            ex.execute("INSERT INTO t (name) VALUES ('a'), ('b')");
            assertEquals(1L, ex.execute("SELECT LAST_INSERT_ID() FROM _dummy").value(0, 0));
            // 显式值抬升水位：后续自增从 11 继续
            ex.execute("INSERT INTO t VALUES (10, 'x')");
            ex.execute("INSERT INTO t (name) VALUES ('c')");
            assertEquals(11L, ex.execute("SELECT LAST_INSERT_ID() FROM _dummy").value(0, 0));
            QueryResult r = ex.execute("SELECT id FROM t ORDER BY id");
            assertEquals(4, r.rowCount());
            assertEquals(1L, r.value(0, 0));
            assertEquals(2L, r.value(1, 0));
            assertEquals(10L, r.value(2, 0));
            assertEquals(11L, r.value(3, 0));
        });
    }

    /** #55：显式值近 Long.MAX 抬水位不溢出；边界值可正常发出一次后序列耗尽，绝不回绕负数。 */
    @Test
    public void testExplicitValueNearMaxNoOverflow() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL AUTO_INCREMENT, name VARCHAR, PRIMARY KEY (id))");
            // 显式值 LONG_MAX-1：水位抬到 LONG_MAX（Math.addExact 不溢出），后续自增可正常发出 LONG_MAX
            ex.execute("INSERT INTO t VALUES (9223372036854775806, 'a')");
            ex.execute("INSERT INTO t (name) VALUES ('b')");
            assertEquals(9223372036854775807L, ex.execute("SELECT MAX(id) FROM t").value(0, 0));
            // 边界值已发出，序列耗尽：下一条自增报 MAXVALUE，绝不回绕成负数
            expectError(ex, "INSERT INTO t (name) VALUES ('c')", "exceeded its MAXVALUE");
            // 显式值推进溢出（LONG_MAX 之后 +1）：如实报错，不回绕负数
            expectError(ex, "INSERT INTO t VALUES (9223372036854775807, 'd')", "cannot advance");
        });
    }

    /** #55：边界水位（LONG_MAX）重启恢复后视为耗尽，绝不重发 MAX。 */
    @Test
    public void testBoundaryWatermarkExhaustedAfterRestart() throws Exception {
        for (boolean disk : new boolean[]{false, true}) {
            Path dir = temp.newFolder().toPath();
            StorageEngine e1 = engine(disk);
            e1.open(EngineContext.of(dir));
            Executor ex1 = new Executor(e1);
            ex1.execute("CREATE TABLE t (id BIGINT NOT NULL AUTO_INCREMENT, name VARCHAR, PRIMARY KEY (id))");
            ex1.execute("INSERT INTO t VALUES (9223372036854775806, 'a')"); // 水位抬到 LONG_MAX 并落盘
            e1.close();

            StorageEngine e2 = engine(disk);
            e2.open(EngineContext.of(dir));
            Executor ex2 = new Executor(e2);
            expectError(ex2, "INSERT INTO t (name) VALUES ('b')", "exceeded its MAXVALUE");
            e2.close();
        }
    }

    @Test
    public void testAutoIncrementMustBePk() throws Exception {
        both(ex -> {
            expectError(ex, "CREATE TABLE t (id BIGINT NOT NULL AUTO_INCREMENT, name VARCHAR, PRIMARY KEY (name))",
                    "must be the primary key");
        });
    }

    @Test
    public void testAutoIncrementMustBeInteger() throws Exception {
        both(ex -> {
            expectError(ex, "CREATE TABLE t (id VARCHAR AUTO_INCREMENT, name VARCHAR, PRIMARY KEY (id))",
                    "must be INT or BIGINT");
        });
    }

    @Test
    public void testDropTableCascadesImplicitSequence() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL AUTO_INCREMENT, name VARCHAR, PRIMARY KEY (id))");
            ex.execute("INSERT INTO t (name) VALUES ('a')");
            ex.execute("DROP TABLE t");
            // 重建同表：隐式序列已删除，id 从 1 重新开始
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL AUTO_INCREMENT, name VARCHAR, PRIMARY KEY (id))");
            ex.execute("INSERT INTO t (name) VALUES ('b')");
            assertEquals(1L, ex.execute("SELECT MAX(id) FROM t").value(0, 0));
        });
    }

    @Test
    public void testRenameTableCascadesImplicitSequence() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL AUTO_INCREMENT, name VARCHAR, PRIMARY KEY (id))");
            ex.execute("INSERT INTO t (name) VALUES ('a')");
            ex.execute("RENAME TABLE t TO u");
            ex.execute("INSERT INTO u (name) VALUES ('b')");
            assertEquals(2L, ex.execute("SELECT MAX(id) FROM u").value(0, 0));
        });
    }

    // ==================== 事务：序列值不回滚 ====================

    @Test
    public void testSequenceNotRolledBackWithTransaction() throws Exception {
        StorageEngine e = RowDiskEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        try {
            Executor ex = new Executor(e);
            ex.execute("CREATE SEQUENCE s");
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))");
            ex.execute("BEGIN");
            ex.execute("INSERT INTO t VALUES (NEXT VALUE FOR s)");
            ex.execute("ROLLBACK");
            assertEquals(0L, ex.execute("SELECT COUNT(*) FROM t").value(0, 0)); // 行已回滚
            // 序列值不回滚：下一条仍是 2
            ex.execute("INSERT INTO t VALUES (NEXT VALUE FOR s)");
            assertEquals(2L, ex.execute("SELECT MAX(id) FROM t").value(0, 0));
        } finally {
            e.close();
        }
    }

    // ==================== row_mvcc 冒烟（内存序列，不落盘） ====================

    @Test
    public void testAutoIncrementRowMvcc() throws Exception {
        StorageEngine e = RowMvccEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        try {
            Executor ex = new Executor(e);
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL AUTO_INCREMENT, name VARCHAR, PRIMARY KEY (id))");
            ex.execute("INSERT INTO t (name) VALUES ('a'), ('b'), ('c')");
            assertEquals(1L, ex.execute("SELECT MIN(id) FROM t").value(0, 0));
            assertEquals(3L, ex.execute("SELECT MAX(id) FROM t").value(0, 0));
        } finally {
            e.close();
        }
    }

    // ==================== 重启持久化（同目录重开） ====================

    @Test
    public void testSequencePersistsAcrossRestart() throws Exception {
        for (boolean disk : new boolean[]{false, true}) {
            Path dir = temp.newFolder().toPath();
            StorageEngine e1 = engine(disk);
            e1.open(EngineContext.of(dir));
            Executor ex1 = new Executor(e1);
            ex1.execute("CREATE SEQUENCE s");
            seedDummy(ex1);
            ex1.execute("SELECT NEXTVAL('s') FROM _dummy");
            ex1.execute("SELECT NEXTVAL('s') FROM _dummy");
            ex1.execute("SELECT NEXTVAL('s') FROM _dummy");
            e1.close();

            StorageEngine e2 = engine(disk);
            e2.open(EngineContext.of(dir));
            Executor ex2 = new Executor(e2);
            long v = ((Number) ex2.execute("SELECT NEXTVAL('s') FROM _dummy").value(0, 0)).longValue();
            assertTrue("restarted next value " + v + " must not duplicate served 1..3", v > 3);
            e2.close();
        }
    }

    @Test
    public void testAutoIncrementPersistsAcrossRestart() throws Exception {
        for (boolean disk : new boolean[]{false, true}) {
            Path dir = temp.newFolder().toPath();
            StorageEngine e1 = engine(disk);
            e1.open(EngineContext.of(dir));
            Executor ex1 = new Executor(e1);
            ex1.execute("CREATE TABLE t (id BIGINT NOT NULL AUTO_INCREMENT, name VARCHAR, PRIMARY KEY (id))");
            ex1.execute("INSERT INTO t (name) VALUES ('a'), ('b'), ('c')");
            e1.close();

            StorageEngine e2 = engine(disk);
            e2.open(EngineContext.of(dir));
            Executor ex2 = new Executor(e2);
            ex2.execute("INSERT INTO t (name) VALUES ('d')");
            assertEquals(4L, ex2.execute("SELECT COUNT(*) FROM t").value(0, 0));
            long maxId = ((Number) ex2.execute("SELECT MAX(id) FROM t").value(0, 0)).longValue();
            assertTrue("restarted auto id " + maxId + " must not duplicate 1..3", maxId > 3);
            e2.close();
        }
    }
}
