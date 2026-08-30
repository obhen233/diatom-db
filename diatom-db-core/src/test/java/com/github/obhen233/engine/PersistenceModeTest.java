package com.github.obhen233.engine;

import com.github.obhen233.common.Config;
import com.github.obhen233.engine.column.ColumnMemoryEngine;
import com.github.obhen233.engine.column.ColumnSnapshot;
import com.github.obhen233.engine.row.RowMemoryEngine;
import com.github.obhen233.engine.row.Snapshot;
import com.github.obhen233.exec.Executor;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P25 内存引擎磁盘持久化模式（persistence.mode = none|snapshot|aof|both）。
 * <p>
 * 验证：row_mem / col_mem 同一套四种模式各自生效——none 纯内存不落盘不恢复、
 * snapshot 仅快照（checkpoint 恢复、未 checkpoint 变更崩溃即失）、aof 仅追加日志
 * （checkpoint 不写快照不截断、重启全量重放）、both 快照+AOF（默认，checkpoint 截断 AOF）。
 * 另验证 mix 模式拒绝 persistence.mode=none、且把配置传给内存子引擎（snapshot 重开
 * 看不到 aof-only 数据 = 配置确实下发）。
 */
public class PersistenceModeTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    /** 携带指定 persistence.mode 的引擎上下文。 */
    private static EngineContext ctx(Path dir, String mode) {
        Config cfg = new Config();
        cfg.set(PersistenceMode.KEY, mode);
        return new EngineContext.Builder().dbPath(dir).config(cfg).build();
    }

    private static Executor ex(StorageEngine e) {
        return new Executor(e);
    }

    private static void expectError(Executor e, String sql, String msgPart) {
        try {
            e.execute(sql);
            fail("expected exception for: " + sql);
        } catch (RuntimeException ex) {
            if (msgPart != null) {
                assertTrue("message should contain '" + msgPart + "': " + ex.getMessage(),
                        ex.getMessage() != null && ex.getMessage().contains(msgPart));
            }
        }
    }

    // ==================== row_mem ====================

    /** none：不写任何持久化文件，重启即失。 */
    @Test
    public void testRowMemNone() throws Exception {
        Path dir = temp.newFolder().toPath();
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(ctx(dir, "none"));
        try {
            ex(e).execute("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id))");
            ex(e).execute("INSERT INTO t VALUES (1, 'a')");
        } finally {
            e.close();
        }
        assertFalse("aof should not exist", Files.exists(RowMemoryEngine.aofFile(dir, "t")));
        assertFalse("snapshot should not exist", Files.exists(Snapshot.snapshotFile(dir)));

        StorageEngine e2 = RowMemoryEngine.factory().create();
        e2.open(ctx(dir, "none"));
        try {
            assertNull("table should not survive restart in none mode", e2.schema("t"));
        } finally {
            e2.close();
        }
    }

    /** snapshot：手动 checkpoint 落盘，重启恢复；checkpoint 之后的变更崩溃即失。 */
    @Test
    public void testRowMemSnapshot() throws Exception {
        Path dir = temp.newFolder().toPath();
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(ctx(dir, "snapshot"));
        try {
            ex(e).execute("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id))");
            ex(e).execute("INSERT INTO t VALUES (1, 'a')");
            ex(e).execute("INSERT INTO t VALUES (2, 'b')");
            e.checkpoint(); // 快照当前状态
            ex(e).execute("INSERT INTO t VALUES (3, 'c')"); // 快照后的变更
        } finally {
            e.close();
        }

        StorageEngine e2 = RowMemoryEngine.factory().create();
        e2.open(ctx(dir, "snapshot"));
        try {
            assertEquals(2L, ex(e2).execute("SELECT COUNT(*) FROM t").value(0, 0)); // 3 丢失（距上次快照变更）
            assertEquals("b", ex(e2).execute("SELECT v FROM t WHERE id = 2").value(0, 0));
        } finally {
            e2.close();
        }
    }

    /** aof：逐写追加，checkpoint 只 force（不写快照不截断），重启全量重放。 */
    @Test
    public void testRowMemAof() throws Exception {
        Path dir = temp.newFolder().toPath();
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(ctx(dir, "aof"));
        try {
            ex(e).execute("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id))");
            ex(e).execute("INSERT INTO t VALUES (1, 'a')");
            e.checkpoint(); // 纯 AOF：不写快照
            ex(e).execute("INSERT INTO t VALUES (2, 'b')");
        } finally {
            e.close();
        }
        assertFalse("snapshot should not be written in aof mode", Files.exists(Snapshot.snapshotFile(dir)));

        StorageEngine e2 = RowMemoryEngine.factory().create();
        e2.open(ctx(dir, "aof"));
        try {
            assertEquals(2L, ex(e2).execute("SELECT COUNT(*) FROM t").value(0, 0));
            assertEquals("b", ex(e2).execute("SELECT v FROM t WHERE id = 2").value(0, 0));
        } finally {
            e2.close();
        }
    }

    /** both（默认）：快照 + AOF 截断，checkpoint 后重启恢复完整。 */
    @Test
    public void testRowMemBothDefault() throws Exception {
        Path dir = temp.newFolder().toPath();
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(dir)); // 空配置 → 默认 both
        try {
            ex(e).execute("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id))");
            ex(e).execute("INSERT INTO t VALUES (1, 'a')");
            e.checkpoint();
            ex(e).execute("INSERT INTO t VALUES (2, 'b')");
        } finally {
            e.close();
        }

        StorageEngine e2 = RowMemoryEngine.factory().create();
        e2.open(EngineContext.of(dir));
        try {
            assertEquals(2L, ex(e2).execute("SELECT COUNT(*) FROM t").value(0, 0));
        } finally {
            e2.close();
        }
    }

    // ==================== col_mem ====================

    /** none：重启即失。 */
    @Test
    public void testColMemNone() throws Exception {
        Path dir = temp.newFolder().toPath();
        StorageEngine e = ColumnMemoryEngine.factory().create();
        e.open(ctx(dir, "none"));
        try {
            ex(e).execute("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id))");
            ex(e).execute("INSERT INTO t VALUES (1, 'a')");
        } finally {
            e.close();
        }
        assertFalse("aof should not exist", Files.exists(ColumnMemoryEngine.aofFile(dir, "t")));
        assertFalse("snapshot should not exist", Files.exists(ColumnSnapshot.snapshotFile(dir)));

        StorageEngine e2 = ColumnMemoryEngine.factory().create();
        e2.open(ctx(dir, "none"));
        try {
            assertNull("table should not survive restart in none mode", e2.schema("t"));
        } finally {
            e2.close();
        }
    }

    /** snapshot：checkpoint 落盘，重启恢复；之后变更崩溃即失。 */
    @Test
    public void testColMemSnapshot() throws Exception {
        Path dir = temp.newFolder().toPath();
        StorageEngine e = ColumnMemoryEngine.factory().create();
        e.open(ctx(dir, "snapshot"));
        try {
            ex(e).execute("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id))");
            ex(e).execute("INSERT INTO t VALUES (1, 'a')");
            ex(e).execute("INSERT INTO t VALUES (2, 'b')");
            e.checkpoint();
        } finally {
            e.close();
        }

        StorageEngine e2 = ColumnMemoryEngine.factory().create();
        e2.open(ctx(dir, "snapshot"));
        try {
            assertEquals(2L, ex(e2).execute("SELECT COUNT(*) FROM t").value(0, 0));
            assertEquals("b", ex(e2).execute("SELECT v FROM t WHERE id = 2").value(0, 0));
        } finally {
            e2.close();
        }
    }

    /** aof：重启全量重放，checkpoint 不写快照。 */
    @Test
    public void testColMemAof() throws Exception {
        Path dir = temp.newFolder().toPath();
        StorageEngine e = ColumnMemoryEngine.factory().create();
        e.open(ctx(dir, "aof"));
        try {
            ex(e).execute("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id))");
            ex(e).execute("INSERT INTO t VALUES (1, 'a')");
            e.checkpoint();
            ex(e).execute("INSERT INTO t VALUES (2, 'b')");
        } finally {
            e.close();
        }
        assertFalse("snapshot should not be written in aof mode", Files.exists(ColumnSnapshot.snapshotFile(dir)));

        StorageEngine e2 = ColumnMemoryEngine.factory().create();
        e2.open(ctx(dir, "aof"));
        try {
            assertEquals(2L, ex(e2).execute("SELECT COUNT(*) FROM t").value(0, 0));
        } finally {
            e2.close();
        }
    }

    // ==================== mix 约束与配置下发 ====================

    /** mix 拒绝 persistence.mode=none。 */
    @Test
    public void testMixRejectsNone() throws Exception {
        Path dir = temp.newFolder().toPath();
        try {
            MixStorageEngine.create("row_mem", ctx(dir, "none"));
            fail("mix should reject persistence.mode=none");
        } catch (IllegalArgumentException e) {
            assertTrue("message should mention persistence: " + e.getMessage(),
                    e.getMessage().contains("persistence.mode=none is not allowed"));
        }
    }

    /**
     * 配置下发到内存子引擎：aof-only 写出的数据，用 snapshot 模式重开看不到（子引擎确实
     * 处于 snapshot 模式而非默认 both），再用 aof 模式重开可见。
     */
    @Test
    public void testMixConfigPropagatesToSubEngines() throws Exception {
        Path dir = temp.newFolder().toPath();

        // M1：aof 模式，仅 AOF 数据
        StorageEngine m1 = MixStorageEngine.create("row_mem", ctx(dir, "aof"));
        try {
            ex(m1).execute("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id)) ENGINE=row_mem");
            ex(m1).execute("INSERT INTO t VALUES (1, 'a')");
        } finally {
            m1.close();
        }

        // M2：snapshot 模式重开 —— 子引擎走 snapshot：schema 经目录保留，但行数据不可见
        //（快照模式下懒加载只读 .snap，忽略 AOF；子引擎确实处于 snapshot 模式而非默认 both）
        StorageEngine m2 = MixStorageEngine.create("row_mem", ctx(dir, "snapshot"));
        try {
            assertEquals("schema survives via table-catalog.bin", "t", m2.schema("t").tableName());
            assertEquals("aof-only data must be invisible under snapshot-mode reopen",
                    0L, ex(m2).execute("SELECT COUNT(*) FROM t").value(0, 0));
        } finally {
            m2.close();
        }

        // M3：aof 模式重开 —— 表从 AOF 恢复
        StorageEngine m3 = MixStorageEngine.create("row_mem", ctx(dir, "aof"));
        try {
            assertEquals(1L, ex(m3).execute("SELECT COUNT(*) FROM t").value(0, 0));
            assertEquals("a", ex(m3).execute("SELECT v FROM t WHERE id = 1").value(0, 0));
        } finally {
            m3.close();
        }
    }
}
