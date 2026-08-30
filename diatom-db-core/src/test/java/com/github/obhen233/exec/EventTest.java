package com.github.obhen233.exec;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;
import com.github.obhen233.engine.row.RowMvccEngine;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P26 事件调度器测试：CREATE/DROP/ALTER EVENT、fire 立即执行钩子、定时调度自动触发、
 * DISABLE 停止调度 / ENABLE 恢复、事件体失败不杀调度线程、events.bin 重启恢复、
 * 无持久化目录引擎（row_mvcc）纯内存事件。
 */
public class EventTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static Object single(Executor ex, String sql, int col) {
        QueryResult r = ex.execute(sql);
        assertEquals("expected exactly one row", 1, r.rowCount());
        return r.value(0, col);
    }

    private static long count(Executor ex, String table) {
        return (Long) single(ex, "SELECT COUNT(*) FROM " + table, 0);
    }

    /** 轮询等待条件（每 100ms 检查一次，超时 fail）。 */
    private static void awaitTrue(BooleanSupplier cond, long timeoutMillis) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("interrupted while awaiting condition");
            }
        }
        fail("condition not met within " + timeoutMillis + "ms");
    }

    // ==================== 基础：创建 + 立即执行 ====================

    @Test
    public void testCreateAndFire() throws Exception {
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE t (id INT PRIMARY KEY)");
            ex.execute("CREATE EVENT evt ON SCHEDULE EVERY 1 HOUR DO INSERT INTO t VALUES (1)");
            assertEquals(Arrays.asList("evt"), ex.eventScheduler.names());
            assertTrue(ex.eventScheduler.fire("evt"));
            assertEquals(1L, count(ex, "t"));
            assertEquals(1L, ex.eventScheduler.runCount("evt"));
            assertTrue("lastRunMillis should be > 0", ex.eventScheduler.lastRunMillis("evt") > 0);
        } finally {
            ex.close();
            e.close();
        }
    }

    @Test
    public void testNamesSorted() throws Exception {
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE t (id INT PRIMARY KEY)");
            ex.execute("CREATE EVENT evt_z ON SCHEDULE EVERY 1 HOUR DO INSERT INTO t VALUES (1)");
            ex.execute("CREATE EVENT evt_a ON SCHEDULE EVERY 1 HOUR DO INSERT INTO t VALUES (2)");
            assertEquals(Arrays.asList("evt_a", "evt_z"), ex.eventScheduler.names());
        } finally {
            ex.close();
            e.close();
        }
    }

    @Test
    public void testFireUnknownEventReturnsFalse() throws Exception {
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        Executor ex = new Executor(e);
        try {
            assertFalse(ex.eventScheduler.fire("nonexistent"));
            assertEquals(0L, ex.eventScheduler.runCount("nonexistent"));
        } finally {
            ex.close();
            e.close();
        }
    }

    // ==================== 定时调度 ====================

    @Test
    public void testScheduledFiresAutomatically() throws Exception {
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE t (id INT PRIMARY KEY)");
            ex.execute("CREATE EVENT evt ON SCHEDULE EVERY 1 SECOND DO INSERT INTO t VALUES (1)");
            awaitTrue(() -> count(ex, "t") >= 1, 4000);
            assertTrue("runCount should be >= 1", ex.eventScheduler.runCount("evt") >= 1);
        } finally {
            ex.close();
            e.close();
        }
    }

    @Test
    public void testAlterDisableStopsScheduleEnableResumes() throws Exception {
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE t (id INT PRIMARY KEY)");
            ex.execute("CREATE EVENT evt ON SCHEDULE EVERY 1 SECOND DO INSERT INTO t VALUES (1)");
            awaitTrue(() -> ex.eventScheduler.runCount("evt") >= 1, 4000);
            long before = ex.eventScheduler.runCount("evt");

            ex.execute("ALTER EVENT evt DISABLE");
            try {
                Thread.sleep(200); // 让禁用前已开始的执行收尾
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            long afterDisable = ex.eventScheduler.runCount("evt");
            try {
                Thread.sleep(1500);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            assertEquals("disabled event should not fire", afterDisable, ex.eventScheduler.runCount("evt"));

            ex.execute("ALTER EVENT evt ENABLE");
            awaitTrue(() -> ex.eventScheduler.runCount("evt") > afterDisable, 4000);
            assertTrue("runCount should resume past disabled baseline", ex.eventScheduler.runCount("evt") > before);
        } finally {
            ex.close();
            e.close();
        }
    }

    @Test
    public void testBodyFailureDoesNotKillSchedule() throws Exception {
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE t (id INT PRIMARY KEY)");
            ex.execute("CREATE EVENT evt ON SCHEDULE EVERY 1 SECOND DO INSERT INTO t VALUES (1)");
            awaitTrue(() -> ex.eventScheduler.runCount("evt") >= 1, 4000);

            ex.execute("DROP TABLE t"); // 事件体现在每周期执行失败（表不存在）
            try {
                Thread.sleep(1500);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            long baseline = ex.eventScheduler.runCount("evt");
            assertTrue("schedule should keep ticking despite body failures", baseline >= 1);

            ex.execute("CREATE TABLE t (id INT PRIMARY KEY)"); // 重建表：后续周期应成功
            awaitTrue(() -> count(ex, "t") >= 1, 4000);
        } finally {
            ex.close();
            e.close();
        }
    }

    // ==================== DROP / 持久化 ====================

    @Test
    public void testDropEvent() throws Exception {
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE t (id INT PRIMARY KEY)");
            ex.execute("CREATE EVENT evt ON SCHEDULE EVERY 1 HOUR DO INSERT INTO t VALUES (1)");
            ex.execute("DROP EVENT evt");
            assertTrue(ex.eventScheduler.names().isEmpty());
            assertFalse(ex.eventScheduler.fire("evt"));
            assertEquals(0L, count(ex, "t"));
        } finally {
            ex.close();
            e.close();
        }
    }

    @Test
    public void testPersistenceRestartReloadsEvents() throws Exception {
        Path dir = temp.newFolder().toPath();
        StorageEngine e1 = RowMemoryEngine.factory().create();
        e1.open(EngineContext.of(dir));
        Executor ex1 = new Executor(e1);
        ex1.execute("CREATE TABLE t (id INT PRIMARY KEY)");
        ex1.execute("CREATE EVENT evt ON SCHEDULE EVERY 1 HOUR DO INSERT INTO t VALUES (1)");
        ex1.close(); // Executor.close 关调度线程；引擎 close 落盘表数据
        e1.close();

        StorageEngine e2 = RowMemoryEngine.factory().create();
        e2.open(EngineContext.of(dir));
        Executor ex2 = new Executor(e2);
        try {
            assertTrue("event should reload from events.bin",
                    ex2.eventScheduler.names().contains("evt"));
            assertTrue(ex2.eventScheduler.fire("evt"));
            assertEquals(1L, count(ex2, "t"));
        } finally {
            ex2.close();
            e2.close();
        }
    }

    @Test
    public void testDropEventPersisted() throws Exception {
        Path dir = temp.newFolder().toPath();
        StorageEngine e1 = RowMemoryEngine.factory().create();
        e1.open(EngineContext.of(dir));
        Executor ex1 = new Executor(e1);
        ex1.execute("CREATE TABLE t (id INT PRIMARY KEY)");
        ex1.execute("CREATE EVENT evt ON SCHEDULE EVERY 1 HOUR DO INSERT INTO t VALUES (1)");
        ex1.execute("DROP EVENT evt");
        ex1.close();
        e1.close();

        StorageEngine e2 = RowMemoryEngine.factory().create();
        e2.open(EngineContext.of(dir));
        Executor ex2 = new Executor(e2);
        try {
            assertTrue(ex2.eventScheduler.names().isEmpty());
        } finally {
            ex2.close();
            e2.close();
        }
    }

    // ==================== 无持久化目录引擎 ====================

    @Test
    public void testMemoryOnlyEngineNoEventsFile() throws Exception {
        Path dir = temp.newFolder().toPath();
        StorageEngine e = RowMvccEngine.factory().create();
        e.open(EngineContext.of(dir));
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE t (id INT PRIMARY KEY)");
            ex.execute("INSERT INTO t VALUES (1)");
            ex.execute("CREATE EVENT evt ON SCHEDULE EVERY 1 HOUR DO INSERT INTO t VALUES (2)");
            assertTrue(ex.eventScheduler.names().contains("evt"));
            assertTrue(ex.eventScheduler.fire("evt"));
            assertEquals(2L, count(ex, "t"));
            // row_mvcc 无数据目录：不写 events.bin
            assertFalse(Files.exists(dir.resolve("events.bin")));
        } finally {
            ex.close();
            e.close();
        }
    }

    @Test
    public void testEventBodyInvalidRejectedAtCreate() throws Exception {
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        Executor ex = new Executor(e);
        try {
            ex.execute("CREATE TABLE t (id INT PRIMARY KEY)");
            try {
                ex.execute("CREATE EVENT bad ON SCHEDULE EVERY 1 HOUR DO NOT A VALID STATEMENT");
                fail("expected SqlParseException for invalid event body");
            } catch (com.github.obhen233.sql.SqlParseException expected) {
                // 注册时校验事件体语法
            }
            assertTrue(ex.eventScheduler.names().isEmpty());
        } finally {
            ex.close();
            e.close();
        }
    }
}
