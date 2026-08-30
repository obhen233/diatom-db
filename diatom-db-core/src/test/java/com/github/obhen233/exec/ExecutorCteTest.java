package com.github.obhen233.exec;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowDiskEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P31 递归查询（WITH [RECURSIVE] CTE）执行测试：双引擎跑同一套用例。
 * <p>
 * 覆盖：非递归 CTE 复用、递归数到不动点（UNION ALL）、UNION 去重、递归 CTE 引用锚点外表、
 * 多 CTE 依序依赖、递归树遍历、无限递归防护上限。
 */
public class ExecutorCteTest {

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

    private static void seedUsers(Executor ex) {
        ex.execute("CREATE TABLE users (id BIGINT NOT NULL, name VARCHAR NOT NULL, age INT, PRIMARY KEY (id))");
        ex.execute("INSERT INTO users VALUES (1, 'Alice', 30), (2, 'Bob', 25), (3, 'Carol', 35), (4, 'Dave', 25)");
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

    @Test
    public void testNonRecursiveCte() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("WITH big AS (SELECT id, age FROM users WHERE age >= 30) "
                    + "SELECT id FROM big ORDER BY id");
            assertEquals(Arrays.asList(1L, 3L), col(r, 0));
        });
    }

    @Test
    public void testMultipleCtesDependency() throws Exception {
        both(ex -> {
            QueryResult r = ex.execute("WITH a AS (SELECT 1 AS x), "
                    + "b AS (SELECT x + 1 AS y FROM a) SELECT y FROM b");
            assertEquals(1, r.rowCount());
            assertEquals(2L, r.value(0, 0));
        });
    }

    @Test
    public void testRecursiveCountUpUnionAll() throws Exception {
        both(ex -> {
            QueryResult r = ex.execute("WITH RECURSIVE t(n) AS (SELECT 1 AS n "
                    + "UNION ALL SELECT n + 1 FROM t WHERE n < 5) SELECT n FROM t ORDER BY n");
            assertEquals(Arrays.asList(1L, 2L, 3L, 4L, 5L), col(r, 0));
        });
    }

    @Test
    public void testRecursiveUnionDedup() throws Exception {
        both(ex -> {
            // UNION 去重：递归项每轮产出当前工作集重复行，被去重后下一轮工作集为空 → 仅锚点 1 行
            QueryResult r = ex.execute("WITH RECURSIVE t(n) AS (SELECT 1 AS n "
                    + "UNION SELECT n FROM t WHERE n <= 5) SELECT COUNT(*) AS c FROM t");
            assertEquals(1L, r.value(0, 0));
        });
    }

    @Test
    public void testRecursiveTreeTraversal() throws Exception {
        both(ex -> {
            QueryResult r = ex.execute("WITH RECURSIVE t(id, pid, name) AS ("
                    + "SELECT 1 AS id, 0 AS pid, 'root' AS name "
                    + "UNION ALL SELECT id + 1, id, 'node' FROM t WHERE id < 4) "
                    + "SELECT id, pid, name FROM t ORDER BY id");
            assertEquals(Arrays.asList(1L, 2L, 3L, 4L), col(r, 0));
            assertEquals(Arrays.asList(0L, 1L, 2L, 3L), col(r, 1));
            assertEquals(Arrays.asList("root", "node", "node", "node"), col(r, 2));
        });
    }

    @Test
    public void testRecursiveAnchorReadsOuterTable() throws Exception {
        both(ex -> {
            seedUsers(ex);
            // 锚点从基表读取 MAX(id)=4，递归逐次减 1 → 1..4
            QueryResult r = ex.execute("WITH RECURSIVE t(n) AS (SELECT MAX(id) AS n FROM users "
                    + "UNION ALL SELECT n - 1 FROM t WHERE n > 1) SELECT n FROM t ORDER BY n");
            assertEquals(Arrays.asList(1L, 2L, 3L, 4L), col(r, 0));
        });
    }

    @Test
    public void testRecursiveCountStarWithCte() throws Exception {
        both(ex -> {
            QueryResult r = ex.execute("WITH RECURSIVE t(n) AS (SELECT 1 AS n "
                    + "UNION ALL SELECT n + 1 FROM t WHERE n < 3) SELECT COUNT(*) AS c FROM t");
            assertEquals(3L, r.value(0, 0));
        });
    }

    @Test
    public void testRecursiveIterationGuard() throws Exception {
        both(ex -> {
            // UNION ALL 且递归项不缩小 → 无限递归，触发 MAX_ITERATIONS 防护
            expectSqlError(ex, "WITH RECURSIVE t(n) AS (SELECT 1 AS n "
                    + "UNION ALL SELECT n FROM t) SELECT COUNT(*) FROM t",
                    "recursive CTE exceeded maximum iterations");
        });
    }
}
