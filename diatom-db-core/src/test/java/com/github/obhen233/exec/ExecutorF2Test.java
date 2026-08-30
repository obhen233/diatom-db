package com.github.obhen233.exec;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowDiskEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * F2 子查询/CASE/IN/EXISTS/IS NULL/BETWEEN 执行测试：双引擎跑同一套用例。
 * <p>
 * 覆盖：BETWEEN/NOT BETWEEN、IN/NOT IN（列表与子查询）、IS NULL/NOT NULL/TRUE/FALSE、
 * CASE（搜索/简单/无 ELSE）、相关 EXISTS/NOT EXISTS、IN 子查询、派生表（FROM/JOIN）、
 * UNION/UNION ALL（去重、列数不匹配错误）、NULL IN 三值逻辑。
 */
public class ExecutorF2Test {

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
        ex.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR NOT NULL, age INT, note VARCHAR, "
                + "PRIMARY KEY (id))");
        ex.execute("INSERT INTO t VALUES (1, 'Alice', 30, 'a'), (2, 'Bob', 25, NULL), "
                + "(3, 'Carol', 35, 'c'), (4, 'Dave', 25, NULL)");
        ex.execute("CREATE TABLE u (uid BIGINT NOT NULL, PRIMARY KEY (uid))");
        ex.execute("INSERT INTO u VALUES (1), (3), (5)");
    }

    private static List<Object> col(QueryResult r, int c) {
        List<Object> out = new ArrayList<>();
        for (int i = 0; i < r.rowCount(); i++) {
            out.add(r.value(i, c));
        }
        return out;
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

    // ==================== BETWEEN ====================

    @Test
    public void testBetweenFilter() throws Exception {
        both(ex -> {
            seed(ex);
            QueryResult r = ex.execute("SELECT id FROM t WHERE age BETWEEN 25 AND 30 ORDER BY id");
            assertEquals(Arrays.asList(1L, 2L, 4L), col(r, 0));
        });
    }

    @Test
    public void testNotBetweenFilter() throws Exception {
        both(ex -> {
            seed(ex);
            QueryResult r = ex.execute("SELECT id FROM t WHERE age NOT BETWEEN 25 AND 30 ORDER BY id");
            assertEquals(Arrays.asList(3L), col(r, 0));
        });
    }

    @Test
    public void testBetweenNullBoundExcludes() throws Exception {
        both(ex -> {
            seed(ex);
            // 上界为 NULL → BETWEEN 整体 NULL → 无行
            QueryResult r = ex.execute(
                    "SELECT id FROM t WHERE age BETWEEN 25 AND NULL ORDER BY id");
            assertEquals(0, r.rowCount());
        });
    }

    // ==================== IN 列表 ====================

    @Test
    public void testInList() throws Exception {
        both(ex -> {
            seed(ex);
            QueryResult r = ex.execute("SELECT id FROM t WHERE id IN (1, 3) ORDER BY id");
            assertEquals(Arrays.asList(1L, 3L), col(r, 0));
        });
    }

    @Test
    public void testNotInList() throws Exception {
        both(ex -> {
            seed(ex);
            QueryResult r = ex.execute("SELECT id FROM t WHERE id NOT IN (2, 4) ORDER BY id");
            assertEquals(Arrays.asList(1L, 3L), col(r, 0));
        });
    }

    @Test
    public void testInListStrings() throws Exception {
        both(ex -> {
            seed(ex);
            QueryResult r = ex.execute("SELECT id FROM t WHERE name IN ('Alice', 'Carol') ORDER BY id");
            assertEquals(Arrays.asList(1L, 3L), col(r, 0));
        });
    }

    @Test
    public void testNullInListSemantics() throws Exception {
        both(ex -> {
            seed(ex);
            // NULL IN (1,2) → NULL → 过滤为假，无行
            QueryResult r = ex.execute("SELECT id FROM t WHERE NULL IN (1, 2)");
            assertEquals(0, r.rowCount());
        });
    }

    // ==================== IS NULL / NOT NULL ====================

    @Test
    public void testIsNull() throws Exception {
        both(ex -> {
            seed(ex);
            QueryResult r = ex.execute("SELECT id FROM t WHERE note IS NULL ORDER BY id");
            assertEquals(Arrays.asList(2L, 4L), col(r, 0));
        });
    }

    @Test
    public void testIsNotNull() throws Exception {
        both(ex -> {
            seed(ex);
            QueryResult r = ex.execute("SELECT id FROM t WHERE note IS NOT NULL ORDER BY id");
            assertEquals(Arrays.asList(1L, 3L), col(r, 0));
        });
    }

    // ==================== CASE ====================

    @Test
    public void testSearchedCaseProjection() throws Exception {
        both(ex -> {
            seed(ex);
            QueryResult r = ex.execute(
                    "SELECT id, CASE WHEN age >= 30 THEN 'senior' ELSE 'junior' END "
                            + "FROM t ORDER BY id");
            assertEquals(Arrays.asList("senior", "junior", "senior", "junior"), col(r, 1));
        });
    }

    @Test
    public void testSimpleCaseProjection() throws Exception {
        both(ex -> {
            seed(ex);
            QueryResult r = ex.execute(
                    "SELECT CASE id WHEN 1 THEN 'one' WHEN 3 THEN 'three' ELSE 'other' END "
                            + "FROM t ORDER BY id");
            assertEquals(Arrays.asList("one", "other", "three", "other"), col(r, 0));
        });
    }

    @Test
    public void testCaseNoElseNull() throws Exception {
        both(ex -> {
            seed(ex);
            QueryResult r = ex.execute("SELECT CASE WHEN age > 100 THEN 'x' END FROM t ORDER BY id");
            assertEquals(4, r.rowCount());
            for (int i = 0; i < 4; i++) {
                assertNull(r.value(i, 0));
            }
        });
    }

    // ==================== EXISTS（相关子查询） ====================

    @Test
    public void testExistsCorrelated() throws Exception {
        both(ex -> {
            seed(ex);
            QueryResult r = ex.execute(
                    "SELECT id FROM t WHERE EXISTS (SELECT id FROM u WHERE u.uid = t.id) ORDER BY id");
            assertEquals(Arrays.asList(1L, 3L), col(r, 0));
        });
    }

    @Test
    public void testNotExistsCorrelated() throws Exception {
        both(ex -> {
            seed(ex);
            QueryResult r = ex.execute(
                    "SELECT id FROM t WHERE NOT EXISTS (SELECT id FROM u WHERE u.uid = t.id) "
                            + "ORDER BY id");
            assertEquals(Arrays.asList(2L, 4L), col(r, 0));
        });
    }

    // ==================== IN 子查询 ====================

    @Test
    public void testInSubquery() throws Exception {
        both(ex -> {
            seed(ex);
            QueryResult r = ex.execute("SELECT id FROM t WHERE id IN (SELECT uid FROM u) ORDER BY id");
            assertEquals(Arrays.asList(1L, 3L), col(r, 0));
        });
    }

    @Test
    public void testNotInSubquery() throws Exception {
        both(ex -> {
            seed(ex);
            QueryResult r = ex.execute("SELECT id FROM t WHERE id NOT IN (SELECT uid FROM u) "
                    + "ORDER BY id");
            assertEquals(Arrays.asList(2L, 4L), col(r, 0));
        });
    }

    @Test
    public void testInSubqueryNullItem() throws Exception {
        both(ex -> {
            seed(ex);
            // 子查询值含 NULL：无匹配但有 NULL → NULL → 无行
            QueryResult r = ex.execute("SELECT id FROM t WHERE id IN (SELECT NULL)");
            assertEquals(0, r.rowCount());
        });
    }

    // ==================== 派生表 ====================

    @Test
    public void testDerivedTableFrom() throws Exception {
        both(ex -> {
            seed(ex);
            QueryResult r = ex.execute(
                    "SELECT d.id FROM (SELECT id FROM t WHERE age >= 30) d ORDER BY d.id");
            assertEquals(Arrays.asList(1L, 3L), col(r, 0));
        });
    }

    @Test
    public void testDerivedTableJoin() throws Exception {
        both(ex -> {
            seed(ex);
            QueryResult r = ex.execute(
                    "SELECT t.id FROM t JOIN (SELECT uid FROM u) j ON t.id = j.uid ORDER BY t.id");
            assertEquals(Arrays.asList(1L, 3L), col(r, 0));
        });
    }

    // 派生表缺别名是解析错误（SqlParseException），已由 ParserF2Test 覆盖

    // ==================== UNION ====================

    @Test
    public void testUnionAll() throws Exception {
        both(ex -> {
            seed(ex);
            QueryResult r = ex.execute(
                    "SELECT id FROM t WHERE id < 2 UNION ALL SELECT id FROM t WHERE id >= 2 ORDER BY id");
            assertEquals(Arrays.asList(1L, 2L, 3L, 4L), col(r, 0));
        });
    }

    @Test
    public void testUnionDedup() throws Exception {
        both(ex -> {
            QueryResult r = ex.execute("SELECT 1 AS x UNION SELECT 1 AS x");
            assertEquals(1, r.rowCount());
            assertEquals(1L, r.value(0, 0));
        });
    }

    @Test
    public void testUnionAllKeepsDuplicates() throws Exception {
        both(ex -> {
            QueryResult r = ex.execute("SELECT 1 AS x UNION ALL SELECT 1 AS x");
            assertEquals(2, r.rowCount());
        });
    }

    @Test
    public void testUnionColumnMismatch() throws Exception {
        both(ex -> {
            seed(ex);
            expectSqlError(ex,
                    "SELECT id FROM t UNION SELECT id, name FROM t",
                    "different number of columns");
        });
    }

    // ==================== 复合 ====================

    @Test
    public void testMixedPredicates() throws Exception {
        both(ex -> {
            seed(ex);
            // BETWEEN + IN + IS NOT NULL 混合
            QueryResult r = ex.execute(
                    "SELECT id FROM t WHERE age BETWEEN 20 AND 40 AND id IN (1, 2, 3) "
                            + "AND note IS NOT NULL ORDER BY id");
            assertEquals(Arrays.asList(1L, 3L), col(r, 0));
        });
    }

    @Test
    public void testCaseInSelectListWithFilter() throws Exception {
        both(ex -> {
            seed(ex);
            QueryResult r = ex.execute(
                    "SELECT id, CASE WHEN age > 30 THEN 'x' ELSE 'y' END AS g "
                            + "FROM t WHERE id IN (SELECT uid FROM u) ORDER BY id");
            assertEquals(Arrays.asList(1L, 3L), col(r, 0));
            assertEquals(Arrays.asList("y", "x"), col(r, 1));
        });
    }
}
