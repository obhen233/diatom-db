package com.github.obhen233.exec;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowDiskEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * B1-2：AND/OR 短路求值。
 * <p>
 * 可观测信号：右表达式引用不存在列——短路生效则不求值右（不报错），未短路则抛
 * {@code unknown column}。注意：WHERE 顶层 AND 会被优化器拆成独立 FilterOp（逐合取过滤，
 * 结果等价短路但走的是另一条路径），因此 AND 短路断言走投影路径（表达式不被拆分）；
 * OR 不被拆分，WHERE 路径直接锻炼短路。同时验证三值逻辑 NULL 组合与真值表。
 */
public class ExprShortCircuitTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private interface SqlCase {
        void run(Executor ex) throws Exception;
    }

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
        ex.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR NOT NULL, age INT, PRIMARY KEY (id))");
        ex.execute("INSERT INTO t VALUES (1, 'a', 10), (2, 'b', 20), (3, 'c', 30)");
    }

    private static void seedNull(Executor ex) {
        ex.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR NOT NULL, age INT, PRIMARY KEY (id))");
        ex.execute("INSERT INTO t VALUES (1, 'a', NULL), (2, 'b', 20), (3, 'c', 30)");
    }

    private static void expectSqlError(Executor ex, String sql, String msgPart) {
        try {
            ex.execute(sql);
            fail("expected SqlExecException for: " + sql);
        } catch (SqlExecException e) {
            if (msgPart != null) {
                assertTrue("message should contain '" + msgPart + "': " + e.getMessage(),
                        e.getMessage().contains(msgPart));
            }
        }
    }

    // ==================== AND 短路（投影路径，表达式不被拆分） ====================

    @Test
    public void testProjectionAndFalseLeftShortCircuits() throws Exception {
        both(ex -> {
            seed(ex);
            // 左 FALSE → 短路，右列不存在不求值 → 不报错，每行 x=FALSE
            QueryResult r = ex.execute("SELECT (1 = 2 AND nosuch = 1) AS x FROM t ORDER BY id");
            assertEquals(3, r.rowCount());
            for (int i = 0; i < 3; i++) {
                assertEquals(Boolean.FALSE, r.value(i, 0));
            }
        });
    }

    @Test
    public void testProjectionAndTrueLeftEvaluatesRight() throws Exception {
        both(ex -> {
            seed(ex);
            // 左 TRUE（AND 需看右）→ 右必须求值 → 列不存在报错
            expectSqlError(ex, "SELECT (1 = 1 AND nosuch = 1) AS x FROM t", "unknown column");
        });
    }

    @Test
    public void testProjectionAndNullLeftEvaluatesRight() throws Exception {
        both(ex -> {
            seedNull(ex);
            // age=999 → NULL；AND 左为 NULL 非决定性 → 右必须求值 → 列不存在报错
            expectSqlError(ex, "SELECT (age = 999 AND nosuch = 1) AS x FROM t", "unknown column");
        });
    }

    // ==================== OR 短路（WHERE 路径，OR 不被拆分） ====================

    @Test
    public void testWhereOrTrueLeftShortCircuits() throws Exception {
        both(ex -> {
            seed(ex);
            QueryResult r = ex.execute("SELECT COUNT(*) FROM t WHERE 1 = 1 OR nosuch = 1");
            assertEquals(3L, r.value(0, 0));
        });
    }

    @Test
    public void testWhereOrFalseLeftEvaluatesRight() throws Exception {
        both(ex -> {
            seed(ex);
            expectSqlError(ex, "SELECT COUNT(*) FROM t WHERE 1 = 2 OR nosuch = 1", "unknown column");
        });
    }

    @Test
    public void testProjectionOrNullLeftEvaluatesRight() throws Exception {
        both(ex -> {
            seedNull(ex);
            // age=999 → NULL；OR 左为 NULL 非决定性 → 右必须求值 → 列不存在报错
            expectSqlError(ex, "SELECT (age = 999 OR nosuch = 1) AS x FROM t", "unknown column");
        });
    }

    @Test
    public void testProjectionOrTrueLeftShortCircuits() throws Exception {
        both(ex -> {
            seed(ex);
            // 左 TRUE → 短路，右不求值 → 不报错，每行 x=TRUE
            QueryResult r = ex.execute("SELECT (1 = 1 OR nosuch = 1) AS x FROM t ORDER BY id");
            assertEquals(3, r.rowCount());
            for (int i = 0; i < 3; i++) {
                assertEquals(Boolean.TRUE, r.value(i, 0));
            }
        });
    }

    // ==================== WHERE 顶层 AND：被优化器拆合取，结果语义等价 ====================

    @Test
    public void testWhereAndFalseConjunctDropsAll() throws Exception {
        both(ex -> {
            seed(ex);
            // 拆成独立 FilterOp：1=2 过滤掉全部 → nosuch 合取无行可求值 → 不报错、0 行
            QueryResult r = ex.execute("SELECT COUNT(*) FROM t WHERE 1 = 2 AND nosuch = 1");
            assertEquals(0L, r.value(0, 0));
        });
    }

    @Test
    public void testWhereAndTrueConjunctEvaluatesRest() throws Exception {
        both(ex -> {
            seed(ex);
            // 1=1 保留全行 → nosuch 合取被求值 → 列不存在报错
            expectSqlError(ex, "SELECT COUNT(*) FROM t WHERE 1 = 1 AND nosuch = 1", "unknown column");
        });
    }

    // ==================== 三值逻辑（NULL 组合）与真值表 ====================

    @Test
    public void testFalseAndNullIsFalse() throws Exception {
        both(ex -> {
            seedNull(ex);
            QueryResult r = ex.execute("SELECT COUNT(*) FROM t WHERE 1 = 2 AND age = NULL");
            assertEquals(0L, r.value(0, 0));
        });
    }

    @Test
    public void testTrueAndNullIsNull() throws Exception {
        both(ex -> {
            seedNull(ex);
            QueryResult r = ex.execute("SELECT COUNT(*) FROM t WHERE 1 = 1 AND age = NULL");
            assertEquals(0L, r.value(0, 0));
        });
    }

    @Test
    public void testNullOrTrueIsTrue() throws Exception {
        both(ex -> {
            seedNull(ex);
            QueryResult r = ex.execute("SELECT COUNT(*) FROM t WHERE age = 999 OR 1 = 1");
            assertEquals(3L, r.value(0, 0));
        });
    }

    @Test
    public void testTrueOrNullIsTrue() throws Exception {
        both(ex -> {
            seedNull(ex);
            QueryResult r = ex.execute("SELECT COUNT(*) FROM t WHERE 1 = 1 OR age = NULL");
            assertEquals(3L, r.value(0, 0));
        });
    }

    @Test
    public void testNullOrTrueProjection() throws Exception {
        both(ex -> {
            seedNull(ex);
            // NULL OR TRUE → TRUE（右求值返回 TRUE）
            QueryResult r = ex.execute("SELECT (age = 999 OR 1 = 1) AS x FROM t ORDER BY id");
            assertEquals(3, r.rowCount());
            for (int i = 0; i < 3; i++) {
                assertEquals(Boolean.TRUE, r.value(i, 0));
            }
        });
    }

    @Test
    public void testAndOrTruthTable() throws Exception {
        both(ex -> {
            seed(ex);
            assertEquals(3L, ex.execute("SELECT COUNT(*) FROM t WHERE 1=1 AND 1=1").value(0, 0));
            assertEquals(0L, ex.execute("SELECT COUNT(*) FROM t WHERE 1=2 AND 1=1").value(0, 0));
            assertEquals(0L, ex.execute("SELECT COUNT(*) FROM t WHERE 1=1 AND 1=2").value(0, 0));
            assertEquals(3L, ex.execute("SELECT COUNT(*) FROM t WHERE 1=1 OR 1=2").value(0, 0));
            assertEquals(3L, ex.execute("SELECT COUNT(*) FROM t WHERE 1=2 OR 1=1").value(0, 0));
            assertEquals(0L, ex.execute("SELECT COUNT(*) FROM t WHERE 1=2 OR 1=2").value(0, 0));
        });
    }
}
