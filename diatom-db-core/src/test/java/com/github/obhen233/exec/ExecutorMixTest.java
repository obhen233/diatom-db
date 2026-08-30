package com.github.obhen233.exec;

import com.github.obhen233.config.DbManager;
import com.github.obhen233.config.DbMode;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.MixStorageEngine;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowDiskEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P24 混合模式 mix：行式表 + 列式表共存一库，表级 ENGINE= 四选一（row_mem/row_disk/col_mem/col_disk）。
 * <p>
 * 验证：四引擎各自建表 + CRUD 正确、无 ENGINE= 走库默认引擎、单引擎拒绝混用 ENGINE=、
 * 未知引擎报错、同库并存互不影响、重启后磁盘引擎表仍路由正确、DbManager 按模式分派。
 */
public class ExecutorMixTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    /** 引擎 + 执行器绑定：供 finally 关引擎。 */
    private static final class Holder {
        final StorageEngine engine;
        final Executor ex;

        Holder(StorageEngine engine) {
            this.engine = engine;
            this.ex = new Executor(engine);
        }
    }

    private static Holder mix(String defaultEngine, Path dir) throws Exception {
        return new Holder(MixStorageEngine.create(defaultEngine, EngineContext.of(dir)));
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

    /** 四个子引擎各建一张表，CRUD 各自正确。 */
    @Test
    public void testFourEnginesCoexist() throws Exception {
        Holder h = mix("row_mem", temp.newFolder().toPath());
        Executor ex = h.ex;
        try {
            for (String eng : new String[]{"row_mem", "row_disk", "col_mem", "col_disk"}) {
                ex.execute("CREATE TABLE t_" + eng + " (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id)) ENGINE=" + eng);
            }
            for (String t : new String[]{"t_row_mem", "t_row_disk", "t_col_mem", "t_col_disk"}) {
                ex.execute("INSERT INTO " + t + " VALUES (1, 'a'), (2, 'b')");
                assertEquals(2L, ex.execute("SELECT COUNT(*) FROM " + t).value(0, 0));
                assertEquals("a", ex.execute("SELECT v FROM " + t + " WHERE id = 1").value(0, 0));
                ex.execute("UPDATE " + t + " SET v = 'z' WHERE id = 2");
                assertEquals("z", ex.execute("SELECT v FROM " + t + " WHERE id = 2").value(0, 0));
                ex.execute("DELETE FROM " + t + " WHERE id = 1");
                assertEquals(1L, ex.execute("SELECT COUNT(*) FROM " + t).value(0, 0));
            }
        } finally {
            h.engine.close();
        }
    }

    /** 无 ENGINE= 子句 → 走库默认引擎（defaultEngine）。 */
    @Test
    public void testDefaultEngine() throws Exception {
        Holder h = mix("row_disk", temp.newFolder().toPath());
        try {
            h.ex.execute("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id))");
            h.ex.execute("INSERT INTO t VALUES (1, 'a')");
            assertEquals(1L, h.ex.execute("SELECT COUNT(*) FROM t").value(0, 0));
        } finally {
            h.engine.close();
        }
    }

    /** 未知引擎名报错。 */
    @Test
    public void testUnknownEngineRejected() throws Exception {
        Holder h = mix("row_mem", temp.newFolder().toPath());
        try {
            expectError(h.ex, "CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id)) ENGINE=memory",
                    "unknown or unsupported engine");
        } finally {
            h.engine.close();
        }
    }

    /** 单引擎库：ENGINE= 与库默认不一致报错（对齐 MySQL 语义）。 */
    @Test
    public void testEngineMismatchInSingleEngine() throws Exception {
        Path dir = temp.newFolder().toPath();
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(dir));
        try {
            expectError(new Executor(e), "CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id)) ENGINE=col_disk",
                    "not available");
        } finally {
            e.close();
        }
    }

    /** 同库并存互不影响：行式表与列式表各自独立。 */
    @Test
    public void testCrossEngineIndependence() throws Exception {
        Holder h = mix("row_mem", temp.newFolder().toPath());
        try {
            h.ex.execute("CREATE TABLE r (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id)) ENGINE=row_disk");
            h.ex.execute("CREATE TABLE c (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id)) ENGINE=col_mem");
            h.ex.execute("INSERT INTO r VALUES (1, 'row')");
            h.ex.execute("INSERT INTO c VALUES (1, 'col')");
            // 各自查询互不串扰
            assertEquals("row", h.ex.execute("SELECT v FROM r WHERE id = 1").value(0, 0));
            assertEquals("col", h.ex.execute("SELECT v FROM c WHERE id = 1").value(0, 0));
            // 缺表报错
            expectError(h.ex, "SELECT * FROM nope", "no such table");
            expectError(h.ex, "INSERT INTO r2 VALUES (1, 'x')", "no such table");
        } finally {
            h.engine.close();
        }
    }

    /** 重启后四类引擎表仍路由正确（磁盘走 catalog/WAL，内存走 AOF）。 */
    @Test
    public void testRoutingPersistsAcrossRestart() throws Exception {
        Path dir = temp.newFolder().toPath();
        Holder h1 = mix("row_mem", dir);
        try {
            h1.ex.execute("CREATE TABLE rd (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id)) ENGINE=row_disk");
            h1.ex.execute("CREATE TABLE cd (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id)) ENGINE=col_disk");
            h1.ex.execute("INSERT INTO rd VALUES (1, 'x'), (2, 'y')");
            h1.ex.execute("INSERT INTO cd VALUES (1, 'p'), (2, 'q')");
            h1.ex.execute("CREATE TABLE rm (id BIGINT NOT NULL, PRIMARY KEY (id)) ENGINE=row_mem");
            h1.ex.execute("INSERT INTO rm VALUES (1)");
        } finally {
            h1.engine.close();
        }

        Holder h2 = mix("row_mem", dir);
        try {
            // 磁盘表恢复且路由正确
            assertEquals(2L, h2.ex.execute("SELECT COUNT(*) FROM rd").value(0, 0));
            assertEquals("y", h2.ex.execute("SELECT v FROM rd WHERE id = 2").value(0, 0));
            assertEquals(2L, h2.ex.execute("SELECT COUNT(*) FROM cd").value(0, 0));
            assertEquals("q", h2.ex.execute("SELECT v FROM cd WHERE id = 2").value(0, 0));
            // 内存引擎同样经 AOF 持久化（P4），重启后恢复且路由正确
            assertEquals(1L, h2.ex.execute("SELECT COUNT(*) FROM rm").value(0, 0));
        } finally {
            h2.engine.close();
        }
    }

    /** AUTO_INCREMENT 在 mix 内任意引擎表上可用（隐式序列走 mix 统一 SequenceFile）。 */
    @Test
    public void testAutoIncrementInMix() throws Exception {
        Holder h = mix("row_mem", temp.newFolder().toPath());
        try {
            h.ex.execute("CREATE TABLE t (id BIGINT NOT NULL AUTO_INCREMENT, name VARCHAR, PRIMARY KEY (id)) ENGINE=row_disk");
            h.ex.execute("INSERT INTO t (name) VALUES ('a'), ('b'), ('c')");
            assertEquals(3L, h.ex.execute("SELECT COUNT(*) FROM t").value(0, 0));
            assertEquals(1L, h.ex.execute("SELECT MIN(id) FROM t").value(0, 0));
            assertEquals(3L, h.ex.execute("SELECT MAX(id) FROM t").value(0, 0));
        } finally {
            h.engine.close();
        }
    }

    /** DbManager 按模式分派：MIX → MixStorageEngine；ROW 拒绝 col_*；COLUMN 拒绝 row_*。 */
    @Test
    public void testDbManagerModeDispatch() throws Exception {
        StorageEngine mix = DbManager.create(DbMode.MIX, null, EngineContext.of(temp.newFolder().toPath()));
        assertEquals("mix", mix.engineName());
        mix.close();

        Path rowDir = temp.newFolder().toPath();
        try {
            DbManager.create(DbMode.ROW, "col_mem", EngineContext.of(rowDir));
            fail("row mode should reject col engine");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("row mode requires"));
        }
        StorageEngine row = DbManager.create(DbMode.ROW, RowDiskEngine.ENGINE_NAME, EngineContext.of(rowDir));
        assertEquals("row_disk", row.engineName());
        row.close();

        Path colDir = temp.newFolder().toPath();
        try {
            DbManager.create(DbMode.COLUMN, "row_mem", EngineContext.of(colDir));
            fail("column mode should reject row engine");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("column mode requires"));
        }
    }

    /** 引擎名大小写不敏感。 */
    @Test
    public void testEngineNameCaseInsensitive() throws Exception {
        Holder h = mix("row_mem", temp.newFolder().toPath());
        try {
            h.ex.execute("CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id)) ENGINE=ROW_DISK");
            h.ex.execute("INSERT INTO t VALUES (1)");
            assertEquals(1L, h.ex.execute("SELECT COUNT(*) FROM t").value(0, 0));
        } finally {
            h.engine.close();
        }
    }
}
