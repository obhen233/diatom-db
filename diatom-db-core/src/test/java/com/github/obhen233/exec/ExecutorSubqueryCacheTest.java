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

/**
 * B1-3：非相关 IN/EXISTS 子查询每语句只执行一次（缓存）；相关/含易变函数的子查询逐行执行。
 * <p>
 * 用 {@link ExprEvaluator#subqueryExecutions} 计数钩子断言执行次数：非相关 = 1，相关/易变 = 外行数。
 */
public class ExecutorSubqueryCacheTest {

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
        ex.execute("CREATE TABLE emp (id BIGINT NOT NULL, name VARCHAR NOT NULL, dept_id BIGINT, PRIMARY KEY (id))");
        ex.execute("CREATE TABLE dept (id BIGINT NOT NULL, dept_name VARCHAR NOT NULL, PRIMARY KEY (id))");
        ex.execute("INSERT INTO dept VALUES (1, 'eng'), (2, 'sales'), (3, 'hr')");
        ex.execute("INSERT INTO emp VALUES (1, 'a', 1), (2, 'b', 1), (3, 'c', 2), (4, 'd', 9), (5, 'e', 3)");
    }

    private static long resetExecutions() {
        long cur = ExprEvaluator.subqueryExecutions.get();
        ExprEvaluator.subqueryExecutions.set(0);
        return cur;
    }

    @Test
    public void testNonCorrelatedInCached() throws Exception {
        both(ex -> {
            seed(ex);
            resetExecutions();
            QueryResult r = ex.execute("SELECT COUNT(*) FROM emp WHERE dept_id IN (SELECT id FROM dept)");
            assertEquals("emps with known dept: 1,2,3,5", 4L, r.value(0, 0));
            assertEquals("non-correlated IN must execute once", 1, ExprEvaluator.subqueryExecutions.get());
        });
    }

    @Test
    public void testNonCorrelatedExistsCached() throws Exception {
        both(ex -> {
            seed(ex);
            resetExecutions();
            QueryResult r = ex.execute("SELECT COUNT(*) FROM emp WHERE EXISTS (SELECT 1 FROM dept WHERE 1 = 1)");
            assertEquals(5L, r.value(0, 0));
            assertEquals("non-correlated EXISTS must execute once", 1, ExprEvaluator.subqueryExecutions.get());
        });
    }

    @Test
    public void testCorrelatedInExecutesPerRow() throws Exception {
        both(ex -> {
            seed(ex);
            resetExecutions();
            // 相关子查询：内层 d.id = e.dept_id 引用外层 e
            QueryResult r = ex.execute("SELECT COUNT(*) FROM emp e WHERE e.dept_id IN "
                    + "(SELECT d.id FROM dept d WHERE d.id = e.dept_id)");
            assertEquals("emps with known dept: 1,2,3,5", 4L, r.value(0, 0));
            assertEquals("correlated IN must execute per outer row", 5, ExprEvaluator.subqueryExecutions.get());
        });
    }

    @Test
    public void testCorrelatedExistsExecutesPerRow() throws Exception {
        both(ex -> {
            seed(ex);
            resetExecutions();
            QueryResult r = ex.execute("SELECT COUNT(*) FROM emp e "
                    + "WHERE EXISTS (SELECT 1 FROM dept d WHERE d.id = e.dept_id)");
            assertEquals("emps with matching dept: 1,2,3,5", 4L, r.value(0, 0));
            assertEquals("correlated EXISTS must execute per outer row", 5, ExprEvaluator.subqueryExecutions.get());
        });
    }

    @Test
    public void testVolatileSubqueryNotCached() throws Exception {
        both(ex -> {
            seed(ex);
            resetExecutions();
            // RAND() 易变 → 不缓存 → 逐行执行（结果非确定，仅断言执行次数）
            QueryResult r = ex.execute("SELECT COUNT(*) FROM emp WHERE dept_id IN "
                    + "(SELECT id FROM dept ORDER BY RAND() LIMIT 1)");
            assertTrue(r.value(0, 0) instanceof Long);
            assertEquals("volatile subquery must not be cached", 5, ExprEvaluator.subqueryExecutions.get());
        });
    }

    @Test
    public void testCacheClearedBetweenStatements() throws Exception {
        both(ex -> {
            seed(ex);
            resetExecutions();
            ex.execute("SELECT COUNT(*) FROM emp WHERE dept_id IN (SELECT id FROM dept)");
            assertEquals(1, ExprEvaluator.subqueryExecutions.get());
            // 新语句 + 数据变更：缓存必须清空，重新执行并看到新数据
            ex.execute("INSERT INTO dept VALUES (9, 'new')");
            resetExecutions();
            QueryResult r = ex.execute("SELECT COUNT(*) FROM emp WHERE dept_id IN (SELECT id FROM dept)");
            assertEquals("dept 9 now exists → emp id=4 matches", 5L, r.value(0, 0));
            assertEquals("new statement must re-execute subquery", 1, ExprEvaluator.subqueryExecutions.get());
        });
    }

    @Test
    public void testNonCorrelatedInCorrectnessAcrossRows() throws Exception {
        both(ex -> {
            seed(ex);
            // 非相关 IN 与外行无关，结果稳定且正确
            QueryResult r = ex.execute("SELECT name FROM emp WHERE dept_id IN (SELECT id FROM dept) ORDER BY id");
            assertEquals(4, r.rowCount());
            assertEquals("a", r.value(0, 0));
            assertEquals("b", r.value(1, 0));
            assertEquals("c", r.value(2, 0));
            assertEquals("e", r.value(3, 0));
        });
    }
}
