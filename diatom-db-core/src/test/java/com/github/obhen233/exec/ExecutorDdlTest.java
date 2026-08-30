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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P22 执行器 DDL 集成测试：DROP / TRUNCATE / RENAME / ALTER（ADD/DROP/MODIFY/RENAME COLUMN）/
 * CREATE / DROP INDEX 的完整 SQL 语法端到端验证。
 * <p>
 * 默认对 row_mem 与 row_disk 两引擎各跑一遍同一套 SQL；索引语句仅 row_disk 支持（row_mem
 * 报 SqlExecException）；事务内 DDL 隐式提交用 row_disk（TransactionalEngine）验证。
 */
public class ExecutorDdlTest {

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
        ex.execute("CREATE TABLE t (id BIGINT NOT NULL, a BIGINT, b VARCHAR, PRIMARY KEY (id))");
        ex.execute("INSERT INTO t VALUES (1, 10, 'x1'), (2, 20, 'x2'), (3, 30, 'x3')");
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
        } catch (RuntimeException e) { // SqlExecException 或引擎级校验异常（IllegalArgument/IllegalState）
            if (msgPart != null) {
                assertTrue("message should contain '" + msgPart + "': " + e.getMessage(),
                        e.getMessage() != null && e.getMessage().contains(msgPart));
            }
        }
    }

    // ==================== DROP / TRUNCATE / RENAME ====================

    @Test
    public void testDropTable() throws Exception {
        both(ex -> {
            seed(ex);
            QueryResult d = ex.execute("DROP TABLE t");
            assertEquals(0, d.affectedRows());
            expectSqlError(ex, "SELECT * FROM t", "no such table");
            expectSqlError(ex, "DROP TABLE t", "no such table");
        });
    }

    @Test
    public void testTruncateKeepsSchema() throws Exception {
        both(ex -> {
            seed(ex);
            assertEquals(3L, ex.execute("SELECT COUNT(*) FROM t").value(0, 0));
            ex.execute("TRUNCATE TABLE t");
            assertEquals(0L, ex.execute("SELECT COUNT(*) FROM t").value(0, 0));
            // 表结构保留，可继续插入
            ex.execute("INSERT INTO t VALUES (9, 90, 'x9')");
            QueryResult r = ex.execute("SELECT id, a, b FROM t");
            assertEquals(1, r.rowCount());
            assertEquals(9L, r.value(0, 0));
        });
    }

    @Test
    public void testRenameTable() throws Exception {
        both(ex -> {
            seed(ex);
            QueryResult d = ex.execute("RENAME TABLE t TO u");
            assertEquals(0, d.affectedRows());
            expectSqlError(ex, "SELECT * FROM t", "no such table");
            QueryResult r = ex.execute("SELECT id FROM u ORDER BY id");
            assertEquals(Arrays.asList(1L, 2L, 3L), col(r, 0));
        });
    }

    @Test
    public void testAlterTableRenameToVariant() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("ALTER TABLE t RENAME TO v");
            expectSqlError(ex, "SELECT * FROM t", "no such table");
            assertEquals(3L, ex.execute("SELECT COUNT(*) FROM v").value(0, 0));
        });
    }

    @Test
    public void testRenameTableConflict() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("CREATE TABLE u (id BIGINT NOT NULL, PRIMARY KEY (id))");
            expectSqlError(ex, "RENAME TABLE t TO u", "already exists");
            // 两表均未受影响
            assertEquals(3L, ex.execute("SELECT COUNT(*) FROM t").value(0, 0));
            assertEquals(0L, ex.execute("SELECT COUNT(*) FROM u").value(0, 0));
        });
    }

    // ==================== ALTER COLUMN ====================

    @Test
    public void testAlterAddColumn() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("ALTER TABLE t ADD COLUMN c INT");
            QueryResult r = ex.execute("SELECT id, c FROM t ORDER BY id");
            assertEquals(3, r.rowCount());
            assertEquals(Arrays.asList(1L, 2L, 3L), col(r, 0));
            assertTrue("新增列应为 NULL", r.value(0, 1) == null);

            ex.execute("INSERT INTO t VALUES (4, 40, 'x4', 400)");
            QueryResult r2 = ex.execute("SELECT c FROM t WHERE id = 4");
            assertEquals(400L, r2.value(0, 0));
        });
    }

    @Test
    public void testAlterDropColumn() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("ALTER TABLE t DROP COLUMN a");
            QueryResult r = ex.execute("SELECT id, b FROM t ORDER BY id");
            assertEquals(3, r.rowCount());
            assertEquals("x2", r.value(1, 1));
            expectSqlError(ex, "SELECT a FROM t", "unknown column");
        });
    }

    @Test
    public void testAlterModifyColumnType() throws Exception {
        both(ex -> {
            seed(ex);
            // a 从 BIGINT 改为 INT（值在范围内）
            ex.execute("ALTER TABLE t MODIFY COLUMN a INT");
            QueryResult r = ex.execute("SELECT a FROM t WHERE id = 2");
            assertEquals(20L, r.value(0, 0));
        });
    }

    @Test
    public void testAlterRenameColumn() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("ALTER TABLE t RENAME COLUMN a TO aa");
            expectSqlError(ex, "SELECT a FROM t", "unknown column");
            QueryResult r = ex.execute("SELECT aa FROM t WHERE id = 3");
            assertEquals(30L, r.value(0, 0));
        });
    }

    @Test
    public void testAlterMultipleActions() throws Exception {
        both(ex -> {
            seed(ex);
            ex.execute("ALTER TABLE t ADD COLUMN c INT, RENAME COLUMN a TO aa");
            QueryResult r = ex.execute("SELECT aa, c FROM t WHERE id = 1");
            assertEquals(1, r.rowCount());
            assertEquals(10L, r.value(0, 0));
            assertNull(r.value(0, 1));
        });
    }

    @Test
    public void testAlterValidation() throws Exception {
        both(ex -> {
            seed(ex);
            expectSqlError(ex, "ALTER TABLE t DROP COLUMN id", "primary key");
            expectSqlError(ex, "ALTER TABLE t ADD COLUMN a INT", "already exists");
            expectSqlError(ex, "ALTER TABLE t DROP COLUMN zzz", "no such column");
            expectSqlError(ex, "ALTER TABLE t ADD COLUMN nn INT NOT NULL", "cannot be null");
            // 校验失败无副作用
            assertEquals(3L, ex.execute("SELECT COUNT(*) FROM t").value(0, 0));
        });
    }

    // ==================== CREATE / DROP INDEX（仅 row_disk） ====================

    @Test
    public void testCreateIndexDisk() throws Exception {
        StorageEngine e = RowDiskEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        try {
            Executor ex = new Executor(e);
            seed(ex);
            ex.execute("CREATE INDEX ix_a ON t (a)");
            // 建索引不影响查询结果
            QueryResult r = ex.execute("SELECT id FROM t ORDER BY id");
            assertEquals(Arrays.asList(1L, 2L, 3L), col(r, 0));
        } finally {
            e.close();
        }
    }

    @Test
    public void testDropIndexDisk() throws Exception {
        StorageEngine e = RowDiskEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        try {
            Executor ex = new Executor(e);
            seed(ex);
            ex.execute("CREATE INDEX ix_a ON t (a)");
            ex.execute("DROP INDEX ix_a ON t");
            expectSqlError(ex, "DROP INDEX ix_a ON t", "no such index");
        } finally {
            e.close();
        }
    }

    @Test
    public void testIndexNotSupportedOnRowMem() throws Exception {
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        try {
            Executor ex = new Executor(e);
            seed(ex);
            expectSqlError(ex, "CREATE INDEX ix_a ON t (a)", "createIndex not supported");
            expectSqlError(ex, "DROP INDEX ix_a ON t", "dropIndex not supported");
        } finally {
            e.close();
        }
    }

    // ==================== 事务内 DDL 隐式提交 ====================

    @Test
    public void testDdlImplicitlyCommitsTransaction() throws Exception {
        StorageEngine e = RowDiskEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        try {
            Executor ex = new Executor(e);
            seed(ex);
            ex.execute("BEGIN");
            ex.execute("INSERT INTO t VALUES (5, 50, 'x5')");
            // TRUNCATE 隐式提交未决事务 → 插入被提交、随后清空
            ex.execute("TRUNCATE TABLE t");
            assertEquals(0L, ex.execute("SELECT COUNT(*) FROM t").value(0, 0));
            // 事务已隐式提交 → 直接 COMMIT 报错（无活动事务）
            expectSqlError(ex, "COMMIT", "no active transaction");
        } finally {
            e.close();
        }
    }

    @Test
    public void testRenameImplicitlyCommits() throws Exception {
        StorageEngine e = RowDiskEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        try {
            Executor ex = new Executor(e);
            seed(ex);
            ex.execute("BEGIN");
            ex.execute("INSERT INTO t VALUES (5, 50, 'x5')");
            // RENAME 隐式提交未决事务 → 插入的数据随表迁移到 u
            ex.execute("RENAME TABLE t TO u");
            QueryResult r = ex.execute("SELECT COUNT(*) FROM u");
            assertEquals(4L, r.value(0, 0));
        } finally {
            e.close();
        }
    }

    // ==================== row_mvcc 引擎 ====================

    @Test
    public void testTruncateAndRenameOnRowMvcc() throws Exception {
        StorageEngine e = RowMvccEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        try {
            Executor ex = new Executor(e);
            seed(ex);
            ex.execute("TRUNCATE TABLE t");
            assertEquals(0L, ex.execute("SELECT COUNT(*) FROM t").value(0, 0));
            ex.execute("INSERT INTO t VALUES (7, 70, 'x7')");
            ex.execute("RENAME TABLE t TO u");
            QueryResult r = ex.execute("SELECT id FROM u");
            assertEquals(7L, r.value(0, 0));
            // row_mvcc 不支持 ALTER/索引
            expectSqlError(ex, "ALTER TABLE u ADD COLUMN c INT", "alterTable not supported");
            expectSqlError(ex, "CREATE INDEX ix_a ON u (a)", "createIndex not supported");
        } finally {
            e.close();
        }
    }
}
