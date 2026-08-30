package com.github.obhen233.exec;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowDiskEngine;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P28 多库集成测试：CREATE/DROP DATABASE、USE 当前库、db.table 跨库路由、
 * SHOW DATABASES/TABLES/ENGINES/VARIABLES、DATABASE() 函数、库模式约束、目录持久化。
 * <p>
 * 根引擎用 row_disk（持久化 → 包装为 {@link MultiDbEngine} 路由引擎）。
 */
public class ExecutorMultiDbTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private Executor newEx() throws Exception {
        StorageEngine e = RowDiskEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        return new Executor(e);
    }

    private static List<String> col(QueryResult r, int c) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < r.rowCount(); i++) {
            Object v = r.value(i, c);
            out.add(v == null ? null : String.valueOf(v));
        }
        return out;
    }

    private static void expectError(Executor ex, String sql, String msg) {
        try {
            ex.execute(sql);
            fail("expected error for: " + sql);
        } catch (RuntimeException e) {
            // SqlExecException 与引擎 DDL 校验的 IllegalArgumentException 均覆盖
            assertTrue("expected '" + msg + "' in: " + e.getMessage(),
                    e.getMessage() != null && e.getMessage().contains(msg));
        }
    }

    @Test
    public void testCreateDropDatabaseAndShow() throws Exception {
        Executor ex = newEx();
        try {
            QueryResult r = ex.execute("SHOW DATABASES");
            assertTrue("no information_schema: " + r.rows(), col(r, 0).contains("information_schema"));

            ex.execute("CREATE DATABASE app");
            r = ex.execute("SHOW DATABASES");
            Set<String> dbs = new HashSet<>(col(r, 0));
            assertTrue(dbs.contains("app"));
            assertTrue(dbs.contains("information_schema"));

            // 重复建库：IF NOT EXISTS 静默，否则报错
            ex.execute("CREATE DATABASE IF NOT EXISTS app");
            expectError(ex, "CREATE DATABASE app", "already exists");

            ex.execute("DROP DATABASE app");
            r = ex.execute("SHOW DATABASES");
            assertTrue(!col(r, 0).contains("app"));
            ex.execute("DROP DATABASE IF EXISTS app");
            expectError(ex, "DROP DATABASE app", "unknown database");
        } finally {
            ex.engine().close();
        }
    }

    @Test
    public void testUseCurrentDatabaseBareNames() throws Exception {
        Executor ex = newEx();
        try {
            ex.execute("CREATE DATABASE db1");
            ex.execute("CREATE DATABASE db2");

            ex.execute("USE db1");
            assertEquals("db1", ex.execute("SELECT DATABASE()").value(0, 0));
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, a BIGINT, PRIMARY KEY (id))");
            ex.execute("INSERT INTO t VALUES (1, 10), (2, 20)");
            QueryResult r = ex.execute("SELECT id, a FROM t ORDER BY id");
            assertEquals(2, r.rowCount());
            assertEquals(1L, r.value(0, 0));
            assertEquals(2L, r.value(1, 0));

            // 显式 db.table 跨库：db2 独立于当前库 db1
            ex.execute("CREATE TABLE db2.t (id BIGINT NOT NULL, a BIGINT, PRIMARY KEY (id))");
            ex.execute("INSERT INTO db2.t VALUES (7, 70)");
            r = ex.execute("SELECT a FROM db2.t");
            assertEquals(1, r.rowCount());
            assertEquals(70L, r.value(0, 0));

            // 切库后裸表名解析到新库
            ex.execute("USE db2");
            assertEquals("db2", ex.execute("SELECT DATABASE()").value(0, 0));
            r = ex.execute("SELECT id FROM t");
            assertEquals(1, r.rowCount());
            assertEquals(7L, r.value(0, 0));
            // 切库后显式 db.table 仍能访问其他库已建的表
            r = ex.execute("SELECT a FROM db1.t WHERE id = 1");
            assertEquals(1, r.rowCount());
            assertEquals(10L, r.value(0, 0));
            expectError(ex, "SELECT * FROM db1.nope WHERE id = 1", "no such table"); // db1 未建 nope
        } finally {
            ex.engine().close();
        }
    }

    @Test
    public void testUseInformationSchemaAndMissing() throws Exception {
        Executor ex = newEx();
        try {
            ex.execute("USE information_schema");
            assertEquals("information_schema", ex.execute("SELECT DATABASE()").value(0, 0));
            expectError(ex, "USE nope", "unknown database");
        } finally {
            ex.engine().close();
        }
    }

    @Test
    public void testShowTablesColumnsEnginesVariables() throws Exception {
        Executor ex = newEx();
        try {
            ex.execute("CREATE TABLE t1 (id BIGINT NOT NULL, a BIGINT, PRIMARY KEY (id))");
            ex.execute("CREATE DATABASE app");
            ex.execute("CREATE TABLE app.t1 (id BIGINT NOT NULL, b VARCHAR, PRIMARY KEY (id))");

            QueryResult r = ex.execute("SHOW TABLES");
            assertEquals("root table listed", Arrays.asList("t1"), col(r, 0));
            r = ex.execute("SHOW TABLES FROM app");
            assertEquals(Arrays.asList("t1"), col(r, 0));

            r = ex.execute("SHOW COLUMNS FROM app.t1");
            assertEquals(Arrays.asList("id", "b"), col(r, 0));

            r = ex.execute("SHOW ENGINES");
            assertTrue(col(r, 0).contains("row_disk"));

            r = ex.execute("SHOW VARIABLES");
            assertEquals(0, r.rowCount()); // 空配置

            r = ex.execute("SHOW DATABASES");
            assertTrue(col(r, 0).contains("app"));
        } finally {
            ex.engine().close();
        }
    }

    @Test
    public void testDropDatabaseResetsSession() throws Exception {
        Executor ex = newEx();
        try {
            ex.execute("CREATE DATABASE app");
            ex.execute("USE app");
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))");
            ex.execute("DROP DATABASE app");
            // 会话当前库回落默认根库：裸表名解析到根库（根库无 t → 报错）
            expectError(ex, "SELECT * FROM t", "no such table");
        } finally {
            ex.engine().close();
        }
    }

    /** #57：MultiDbEngine.schema() 对不存在的库探询返回 null（对齐 StorageEngine 契约）——
     * 缺库 SELECT 报 no such table（而非 DATABASE_NOT_FOUND 破坏探询语义）。 */
    @Test
    public void testMissingDatabaseSchemaProbeReturnsNull() throws Exception {
        Executor ex = newEx();
        try {
            ex.execute("CREATE DATABASE app");
            ex.execute("CREATE TABLE app.t (id BIGINT NOT NULL, a BIGINT, PRIMARY KEY (id))");
            expectError(ex, "SELECT a FROM app.nope", "no such table");   // 已存在库缺表
            expectError(ex, "SELECT a FROM nope.nope", "no such table");  // 不存在的库：schema 探询返回 null
        } finally {
            ex.engine().close();
        }
    }

    @Test
    public void testDbModeConstraint() throws Exception {
        Executor ex = newEx();
        try {
            // 根引擎 row_disk → 默认 ROW 模式：col_mem 表被拒（ROW 默认子引擎 row_mem）
            ex.execute("CREATE DATABASE rowa");
            expectError(ex, "CREATE TABLE rowa.t (id BIGINT NOT NULL, PRIMARY KEY (id)) ENGINE=col_mem",
                    "not available in row_mem mode");
            // 显式 MIX 模式库允许列式引擎
            ex.execute("CREATE DATABASE mixa DB_MODE mix");
            ex.execute("CREATE TABLE mixa.c (id BIGINT NOT NULL, PRIMARY KEY (id)) ENGINE=col_mem");
        } finally {
            ex.engine().close();
        }
    }

    @Test
    public void testCatalogPersistsAcrossReopen() throws Exception {
        Path dir = temp.newFolder().toPath();
        StorageEngine e1 = RowDiskEngine.factory().create();
        e1.open(EngineContext.of(dir));
        Executor ex1 = new Executor(e1);
        ex1.execute("CREATE DATABASE app");
        ex1.execute("CREATE TABLE app.t (id BIGINT NOT NULL, a BIGINT, PRIMARY KEY (id))");
        ex1.execute("INSERT INTO app.t VALUES (5, 50)");
        e1.close();

        StorageEngine e2 = RowDiskEngine.factory().create();
        e2.open(EngineContext.of(dir));
        Executor ex2 = new Executor(e2);
        try {
            QueryResult r = ex2.execute("SELECT a FROM app.t");
            assertEquals(1, r.rowCount());
            assertEquals(50L, r.value(0, 0));
            QueryResult dbs = ex2.execute("SHOW DATABASES");
            assertTrue(col(dbs, 0).contains("app"));
        } finally {
            e2.close();
        }
    }
}
