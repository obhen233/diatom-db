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
 * P21 视图集成测试：普通视图（查询内联/别名列/嵌套/JOIN）、物化视图（快照/REFRESH/重启
 * 持久化）、可更新视图（INSERT/UPDATE/DELETE 重写 + 视图 WHERE 限定）、不可更新视图拒绝。
 * <p>
 * 默认对 row_mem 与 row_disk 两引擎各跑一遍同一套 SQL；持久化用 row_disk 同目录重开验证。
 */
public class ExecutorViewTest {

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

    private static Object single(Executor ex, String sql, int col) {
        QueryResult r = ex.execute(sql);
        assertEquals("expected exactly one row", 1, r.rowCount());
        return r.value(0, col);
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
            fail("expected exception for: " + sql);
        } catch (RuntimeException e) {
            if (msgPart != null) {
                assertTrue("message should contain '" + msgPart + "': " + e.getMessage(),
                        e.getMessage() != null && e.getMessage().contains(msgPart));
            }
        }
    }

    // ==================== 普通视图 ====================

    @Test
    public void testCreateAndQueryView() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE VIEW v AS SELECT id, name FROM t WHERE id >= 2");
            QueryResult r = ex.execute("SELECT * FROM v ORDER BY id");
            assertEquals(2, r.rowCount());
            assertEquals(2L, r.value(0, 0));
            assertEquals("b", r.value(0, 1));
            assertEquals(3L, r.value(1, 0));
            // 视图上再过滤 / 投影 / 聚合
            assertEquals(2L, single(ex, "SELECT COUNT(*) FROM v", 0));
            assertEquals("c", single(ex, "SELECT name FROM v WHERE id = 3", 0));
            assertEquals(3L, single(ex, "SELECT id FROM v ORDER BY id DESC PAGE 0 SIZE 1", 0));
        });
    }

    @Test
    public void testViewWithAliases() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE VIEW v AS SELECT id AS k, name AS n FROM t");
            assertEquals("a", single(ex, "SELECT n FROM v WHERE k = 1", 0));
            assertEquals(3L, single(ex, "SELECT COUNT(*) FROM v", 0));
        });
    }

    @Test
    public void testNestedView() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE VIEW v1 AS SELECT id, name FROM t WHERE id >= 2");
            ex.execute("CREATE VIEW v2 AS SELECT id, name FROM v1 WHERE id <= 2");
            QueryResult r = ex.execute("SELECT * FROM v2");
            assertEquals(1, r.rowCount());
            assertEquals(2L, r.value(0, 0));
        });
    }

    @Test
    public void testViewInJoin() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE TABLE u (id BIGINT NOT NULL, tag VARCHAR, PRIMARY KEY (id))");
            ex.execute("INSERT INTO u VALUES (1, 'x'), (3, 'y')");
            ex.execute("CREATE VIEW v AS SELECT id, name FROM t");
            QueryResult r = ex.execute(
                    "SELECT t.name, u.tag FROM t JOIN u ON t.id = u.id JOIN v ON v.id = u.id ORDER BY t.id");
            assertEquals(2, r.rowCount());
            assertEquals("a", r.value(0, 0));
            assertEquals("x", r.value(0, 1));
            assertEquals("c", r.value(1, 0));
            assertEquals("y", r.value(1, 1));
        });
    }

    @Test
    public void testCreateOrReplaceView() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE VIEW v AS SELECT id FROM t WHERE id = 1");
            assertEquals(1L, single(ex, "SELECT COUNT(*) FROM v", 0));
            ex.execute("CREATE OR REPLACE VIEW v AS SELECT id, name FROM t");
            assertEquals(3L, single(ex, "SELECT COUNT(*) FROM v", 0));
        });
    }

    @Test
    public void testDuplicateViewRejected() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE VIEW v AS SELECT id FROM t");
            expectSqlError(ex, "CREATE VIEW v AS SELECT name FROM t", "already exists");
        });
    }

    @Test
    public void testDropView() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE VIEW v AS SELECT id FROM t");
            assertEquals(3L, single(ex, "SELECT COUNT(*) FROM v", 0));
            ex.execute("DROP VIEW v");
            expectSqlError(ex, "SELECT * FROM v", "no such table");
            expectSqlError(ex, "DROP VIEW v", "no such view");
        });
    }

    @Test
    public void testViewNameConflictsWithTable() throws Exception {
        both(ex -> {
            seed(ex);
            expectSqlError(ex, "CREATE VIEW t AS SELECT id FROM t", "already exists");
        });
    }

    @Test
    public void testViewManagerNames() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE VIEW v1 AS SELECT id FROM t");
            ex.execute("CREATE VIEW v2 AS SELECT id FROM t");
            assertEquals(Arrays.asList("v1", "v2"), new ArrayList<>(ex.viewManager.names()));
        });
    }

    // ==================== 物化视图 ====================

    @Test
    public void testMaterializedViewSnapshotAndRefresh() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE MATERIALIZED VIEW mv AS SELECT id, name FROM t WHERE id >= 2");
            // 快照：改基表不影响已物化结果
            ex.execute("INSERT INTO t VALUES (4, 'd')");
            ex.execute("UPDATE t SET name = 'B' WHERE id = 2");
            assertEquals(2L, single(ex, "SELECT COUNT(*) FROM mv", 0));
            assertEquals("b", single(ex, "SELECT name FROM mv WHERE id = 2", 0));
            // REFRESH 重执行定义 → 反映最新数据
            ex.execute("REFRESH MATERIALIZED VIEW mv");
            assertEquals(3L, single(ex, "SELECT COUNT(*) FROM mv", 0));
            assertEquals("B", single(ex, "SELECT name FROM mv WHERE id = 2", 0));
        });
    }

    @Test
    public void testMaterializedViewPersistsAcrossRestart() throws Exception {
        Path dir = temp.newFolder().toPath();
        StorageEngine e1 = RowDiskEngine.factory().create();
        e1.open(EngineContext.of(dir));
        Executor ex1 = new Executor(e1);
        ex1.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR, PRIMARY KEY (id))");
        ex1.execute("INSERT INTO t VALUES (1, 'a'), (2, 'b')");
        ex1.execute("CREATE MATERIALIZED VIEW mv AS SELECT id, name FROM t");
        ex1.close();
        e1.close();

        StorageEngine e2 = RowDiskEngine.factory().create();
        e2.open(EngineContext.of(dir));
        Executor ex2 = new Executor(e2);
        try {
            // 重启后物化视图定义与存储行集均恢复
            assertEquals(2L, single(ex2, "SELECT COUNT(*) FROM mv", 0));
            assertEquals("a", single(ex2, "SELECT name FROM mv WHERE id = 1", 0));
            ex2.execute("REFRESH MATERIALIZED VIEW mv");
            assertEquals(2L, single(ex2, "SELECT COUNT(*) FROM mv", 0));
        } finally {
            ex2.close();
            e2.close();
        }
    }

    @Test
    public void testRefreshNonMaterializedRejected() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE VIEW v AS SELECT id FROM t");
            expectSqlError(ex, "REFRESH MATERIALIZED VIEW v", "non-materialized");
        });
    }

    // ==================== 可更新视图 ====================

    @Test
    public void testInsertThroughView() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE VIEW v AS SELECT id, name FROM t");
            ex.execute("INSERT INTO v VALUES (4, 'd')");
            assertEquals("d", single(ex, "SELECT name FROM t WHERE id = 4", 0));
            // 显式列名子集（缺主键列 → 报错）
            ex.execute("CREATE VIEW vsub AS SELECT name FROM t");
            expectSqlError(ex, "INSERT INTO vsub VALUES ('e')", "cannot be null");
        });
    }

    @Test
    public void testUpdateThroughView() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE VIEW v AS SELECT id, name FROM t");
            ex.execute("UPDATE v SET name = 'X' WHERE id = 1");
            assertEquals("X", single(ex, "SELECT name FROM t WHERE id = 1", 0));
            // SET 值引用另一视图列
            ex.execute("UPDATE v SET name = id WHERE id = 2");
            assertEquals("2", single(ex, "SELECT name FROM t WHERE id = 2", 0));
        });
    }

    @Test
    public void testDeleteThroughView() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE VIEW v AS SELECT id, name FROM t");
            ex.execute("DELETE FROM v WHERE id = 1");
            assertEquals(2L, single(ex, "SELECT COUNT(*) FROM t", 0));
        });
    }

    @Test
    public void testDeleteConstrainedByViewWhere() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE VIEW big AS SELECT * FROM t WHERE id >= 2");
            // DELETE 仅作用于视图内可见行（id >= 2）
            ex.execute("DELETE FROM big");
            assertEquals(1L, single(ex, "SELECT COUNT(*) FROM t", 0));
            assertEquals(1L, single(ex, "SELECT COUNT(*) FROM t WHERE id = 1", 0));
        });
    }

    @Test
    public void testUpdateConstrainedByViewWhere() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE VIEW big AS SELECT * FROM t WHERE id >= 2");
            // UPDATE 仅作用于视图内可见行（id >= 2）
            ex.execute("UPDATE big SET name = 'X'");
            assertEquals(2L, single(ex, "SELECT COUNT(*) FROM t WHERE name = 'X'", 0));
            assertEquals("a", single(ex, "SELECT name FROM t WHERE id = 1", 0));
        });
    }

    @Test
    public void testNonUpdatableViewRejected() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE VIEW agg AS SELECT id, COUNT(*) AS n FROM t");
            expectSqlError(ex, "INSERT INTO agg VALUES (1, 2)", "not updatable");
            expectSqlError(ex, "UPDATE agg SET n = 3", "not updatable");
            expectSqlError(ex, "DELETE FROM agg", "not updatable");
        });
    }

    @Test
    public void testUnknownColumnInViewDml() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE VIEW v AS SELECT id, name FROM t");
            expectSqlError(ex, "UPDATE v SET nope = 1 WHERE id = 1", "unknown column");
            expectSqlError(ex, "DELETE FROM v WHERE nope = 1", "unknown column");
        });
    }
}
