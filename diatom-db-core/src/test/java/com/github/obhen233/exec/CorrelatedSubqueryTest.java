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
 * #47 多层相关子查询 + 过程变量在子查询内解析（旧实现：内层引用最外层列抛 "unknown column"，
 * 过程变量帧在子查询内不可见；新实现：{@link ExprEvaluator} 外层元组栈支持逐层解析）。
 * <p>
 * 验证：
 * <ul>
 *   <li>双层相关 IN/EXISTS：S2 引用最外层 S0 列往返正确；</li>
 *   <li>相关子查询不缓存（{@link ExprEvaluator#subqueryExecutions} 逐行执行）；</li>
 *   <li>过程变量在子查询内解析（旧实现抛 unknown column），且因标记外层引用而逐行求值不缓存。</li>
 * </ul>
 */
public class CorrelatedSubqueryTest {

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

    private static long count(Executor ex, String table) {
        QueryResult r = ex.execute("SELECT COUNT(*) FROM " + table);
        assertEquals("expected exactly one row", 1, r.rowCount());
        return (Long) r.value(0, 0);
    }

    private static void resetExecutions() {
        ExprEvaluator.subqueryExecutions.set(0);
    }

    // ==================== 双层相关：内层引用最外层列 ====================

    /**
     * S2（最内）引用最外层 S0 的列 e.id（跨过中间 S1 的 d 行）。
     * 旧实现：单层 outer 元组为 d 行，e.id 无法解析 → "unknown column: e.id"。
     * 新实现：外层栈 [e, d] 自顶向下解析到 e。
     */
    @Test
    public void testMultiLevelCorrelatedIn() throws Exception {
        both(ex -> {
            seed(ex);
            resetExecutions();
            QueryResult r = ex.execute(
                    "SELECT e.name FROM emp e WHERE e.dept_id IN "
                            + "(SELECT d.id FROM dept d WHERE d.id IN "
                            + "(SELECT e2.dept_id FROM emp e2 WHERE e2.id = e.id)) "
                            + "ORDER BY e.id");
            assertEquals("known dept rows: 1,2,3,5", 4, r.rowCount());
            assertEquals("a", r.value(0, 0));
            assertEquals("b", r.value(1, 0));
            assertEquals("c", r.value(2, 0));
            assertEquals("e", r.value(3, 0));
            // 相关 → 不缓存：S1/S2 均逐行执行
            assertTrue("multi-level correlated subqueries must not be cached",
                    ExprEvaluator.subqueryExecutions.get() > 1);
        });
    }

    /**
     * 双层相关 EXISTS：最内层引用最外层 e.id。
     */
    @Test
    public void testMultiLevelCorrelatedExists() throws Exception {
        both(ex -> {
            seed(ex);
            resetExecutions();
            QueryResult r = ex.execute(
                    "SELECT e.name FROM emp e WHERE EXISTS "
                            + "(SELECT 1 FROM dept d WHERE d.id = e.dept_id AND EXISTS "
                            + "(SELECT 1 FROM emp e2 WHERE e2.id = e.id)) "
                            + "ORDER BY e.id");
            assertEquals("known dept rows: 1,2,3,5", 4, r.rowCount());
            assertEquals("a", r.value(0, 0));
            assertEquals("b", r.value(1, 0));
            assertEquals("c", r.value(2, 0));
            assertEquals("e", r.value(3, 0));
            assertTrue("multi-level correlated EXISTS must not be cached",
                    ExprEvaluator.subqueryExecutions.get() > 1);
        });
    }

    // ==================== 过程变量在子查询内解析 ====================

    /**
     * 过程参数作为子查询内联引用：旧实现 runDelegated 挂变量帧但子查询求值覆盖为外层行，
     * 子查询内引用变量抛 "unknown column: deptName"。新实现变量帧在栈底，子查询自顶向下
     * 解析到栈底命中，且因标记外层引用（USED_OUTER）逐行求值不缓存。
     */
    @Test
    public void testProcVariableInSubqueryNotCached() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE PROCEDURE cleanup(IN deptName VARCHAR) BEGIN "
                    + "DELETE FROM emp WHERE dept_id IN "
                    + "(SELECT id FROM dept WHERE dept_name = deptName); END");
            resetExecutions();
            ex.execute("CALL cleanup('eng')"); // dept 1 → emp rows 1,2
            // 变量引用标记外层 → 逐行求值（5 行 emp）不缓存
            assertTrue("proc-variable subquery must evaluate per outer row (not cached)",
                    ExprEvaluator.subqueryExecutions.get() > 1);
            assertEquals(3L, count(ex, "emp"));
            assertEquals(0L, count(ex, "emp WHERE id IN (1, 2)"));
            // 第二次调用：变量帧正确重建，仍按新参数过滤
            resetExecutions();
            ex.execute("CALL cleanup('hr')"); // dept 3 → emp row 5
            assertEquals(2L, count(ex, "emp"));
            assertEquals(0L, count(ex, "emp WHERE id IN (5)"));
        });
    }
}
