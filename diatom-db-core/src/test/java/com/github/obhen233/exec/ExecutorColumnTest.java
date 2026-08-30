package com.github.obhen233.exec;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.column.ColumnMemoryEngine;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * P15 SQL 集成：对 col_mem 列存引擎运行 SQL 用例（CRUD / 分析聚合 / 投影 / 分页 / 排序）。
 * <p>
 * 验证执行器与列存引擎的对接：写走 Delta、扫描合并基 + Delta、分析查询正确。
 */
public class ExecutorColumnTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static final class WithEngine {
        final StorageEngine engine;
        final Executor ex;

        WithEngine(StorageEngine engine) {
            this.engine = engine;
            this.ex = new Executor(engine);
        }
    }

    private static WithEngine newExecutor(Path dir) throws Exception {
        StorageEngine e = ColumnMemoryEngine.factory().create();
        e.open(EngineContext.of(dir));
        return new WithEngine(e);
    }

    private static List<Object> col(QueryResult r, int c) {
        List<Object> out = new ArrayList<>();
        for (int i = 0; i < r.rowCount(); i++) {
            out.add(r.value(i, c));
        }
        return out;
    }

    @Test
    public void testCreateInsertSelectAggregate() throws Exception {
        Path dir = temp.newFolder().toPath();
        WithEngine we = newExecutor(dir);
        Executor ex = we.ex;
        try {
            ex.execute("CREATE TABLE sales (id BIGINT NOT NULL, amount DOUBLE NOT NULL, region VARCHAR, PRIMARY KEY (id))");
            ex.execute("INSERT INTO sales VALUES (1, 10.5, 'east'), (2, 20.0, 'west'), (3, 15.5, 'east'), (4, 30.0, 'north')");

            QueryResult all = ex.execute("SELECT id, amount FROM sales ORDER BY id");
            assertEquals(Arrays.asList(1L, 2L, 3L, 4L), col(all, 0));

            // 分析聚合：SUM(amount)
            QueryResult sum = ex.execute("SELECT SUM(amount) FROM sales");
            assertEquals(76.0, sum.value(0, 0));

            // WHERE + 过滤后聚合
            QueryResult eastSum = ex.execute("SELECT SUM(amount) FROM sales WHERE region = 'east'");
            assertEquals(26.0, eastSum.value(0, 0));

            // 点查（PK Index 路径）
            QueryResult pt2 = ex.execute("SELECT region FROM sales WHERE id = 3");
            assertEquals("east", pt2.value(0, 0));

            // 投影 + 分页
            QueryResult page = ex.execute("SELECT id FROM sales ORDER BY id PAGE 1 SIZE 2");
            assertEquals(Arrays.asList(3L, 4L), col(page, 0));

            // COUNT(*)
            QueryResult cnt = ex.execute("SELECT COUNT(*) FROM sales");
            assertEquals(4L, cnt.value(0, 0));
        } finally {
            we.engine.close();
        }
    }

    @Test
    public void testUpdateDeleteReinsertSql() throws Exception {
        Path dir = temp.newFolder().toPath();
        WithEngine we = newExecutor(dir);
        Executor ex = we.ex;
        try {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, v INT, PRIMARY KEY (id))");
            ex.execute("INSERT INTO t VALUES (1, 100), (2, 200)");
            assertEquals(1, ex.execute("UPDATE t SET v = 150 WHERE id = 1").affectedRows());
            QueryResult q = ex.execute("SELECT v FROM t WHERE id = 1");
            assertEquals(150L, q.value(0, 0));

            assertEquals(1, ex.execute("DELETE FROM t WHERE id = 2").affectedRows());
            QueryResult cnt = ex.execute("SELECT COUNT(*) FROM t");
            assertEquals(1L, cnt.value(0, 0));

            ex.execute("INSERT INTO t VALUES (2, 999)");
            QueryResult q2 = ex.execute("SELECT v FROM t WHERE id = 2");
            assertEquals(999L, q2.value(0, 0));
            assertEquals(2L, ex.execute("SELECT COUNT(*) FROM t").value(0, 0));
        } finally {
            we.engine.close();
        }
    }

    @Test
    public void testLargeBatchAnalytical() throws Exception {
        Path dir = temp.newFolder().toPath();
        WithEngine we = newExecutor(dir);
        Executor ex = we.ex;
        try {
            ex.execute("CREATE TABLE n (id BIGINT NOT NULL, v BIGINT, PRIMARY KEY (id))");
            int n = 5000;
            for (int i = 1; i <= n; i++) {
                ex.execute("INSERT INTO n VALUES (" + i + ", " + i + ")");
            }
            QueryResult sum = ex.execute("SELECT SUM(v) FROM n");
            long expect = (long) n * (n + 1) / 2;
            assertEquals(expect, sum.value(0, 0));
            QueryResult max = ex.execute("SELECT MAX(v) FROM n");
            assertEquals((long) n, max.value(0, 0));
            assertTrue("scan 聚合应完成", sum.rowCount() == 1);
        } finally {
            we.engine.close();
        }
    }
}
