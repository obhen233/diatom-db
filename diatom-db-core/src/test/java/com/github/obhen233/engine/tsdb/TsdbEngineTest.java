package com.github.obhen233.engine.tsdb;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.EngineRegistry;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.spi.EngineCapability;
import com.github.obhen233.engine.spi.EngineProvider;
import com.github.obhen233.exec.Executor;
import com.github.obhen233.exec.QueryResult;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 时序引擎 tsdb（P34 时序任务，SPI 第一个外部示例）：
 * 经 {@code META-INF/services/...EngineProvider} 自动发现；{@code CREATE TABLE ... ENGINE=tsdb}
 * 即插即用；验证追加写优化（时间序索引）、保留策略（RETENTION）、降采样（DOWNSAMPLE）、
 * AOF 持久化重启恢复。
 */
public class TsdbEngineTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static List<String> col(QueryResult r, int c) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < r.rowCount(); i++) {
            Object v = r.value(i, c);
            out.add(v == null ? null : String.valueOf(v));
        }
        return out;
    }

    /** META-INF/services 自动发现：tsdb 已注册，能力声明含预留的追加写/保留策略位。 */
    @Test
    public void testRegisteredViaServiceLoader() {
        assertTrue("tsdb should be auto-discovered", EngineRegistry.isRegistered("tsdb"));
        EngineProvider p = EngineRegistry.provider("tsdb");
        assertNotNull(p);
        assertEquals("tsdb", p.engineName());
        EngineCapability cap = p.capability();
        assertTrue(cap.supports(EngineCapability.Capability.ROW_STORED));
        assertTrue(cap.supports(EngineCapability.Capability.MEMORY));
        assertTrue(cap.supports(EngineCapability.Capability.PERSISTENCE));
        assertTrue(cap.supports(EngineCapability.Capability.APPEND_ONLY));
        assertTrue(cap.supports(EngineCapability.Capability.RETENTION_POLICY));
        assertFalse(cap.supports(EngineCapability.Capability.TRANSACTIONS));
    }

    /** SQL 端到端 CRUD：建表（时序主键）+ 多行插入 + 时间序点查/更新/删除/计数。 */
    @Test
    public void testSqlCrud() throws Exception {
        Executor ex = new Executor(
                EngineRegistry.create("tsdb", EngineContext.of(temp.newFolder().toPath())));
        try {
            ex.execute("CREATE TABLE m (ts BIGINT NOT NULL, v DOUBLE, tag VARCHAR, PRIMARY KEY (ts)) ENGINE=tsdb");
            ex.execute("INSERT INTO m VALUES (3, 3.5, 'c'), (1, 1.5, 'a'), (2, 2.5, 'b')");
            QueryResult r = ex.execute("SELECT ts, tag FROM m ORDER BY ts");
            assertEquals(3, r.rowCount());
            assertEquals("1", String.valueOf(r.value(0, 0)));
            assertEquals("a", r.value(0, 1));
            assertEquals("2", String.valueOf(r.value(1, 0)));
            assertEquals("b", r.value(1, 1));
            assertEquals("3", String.valueOf(r.value(2, 0)));
            assertEquals("c", r.value(2, 1));
            // 主键点查（时间戳）
            assertEquals("b", ex.execute("SELECT tag FROM m WHERE ts = 2").value(0, 0));
            // UPDATE / DELETE
            ex.execute("UPDATE m SET tag = 'bb' WHERE ts = 2");
            assertEquals("bb", ex.execute("SELECT tag FROM m WHERE ts = 2").value(0, 0));
            ex.execute("DELETE FROM m WHERE ts = 1");
            assertEquals(2L, ex.execute("SELECT COUNT(*) FROM m").value(0, 0));
            // 重复时间戳拒绝
            boolean dup = false;
            try {
                ex.execute("INSERT INTO m VALUES (2, 9.9, 'x')");
            } catch (RuntimeException e) {
                dup = e.getMessage() != null && e.getMessage().contains("duplicate");
            }
            assertTrue("duplicate ts rejected", dup);
        } finally {
            ex.engine().close();
        }
    }

    /** 追加写优化：时间序索引（TreeMap）扫回 ts 升序，统计追加/乱序命中。 */
    @Test
    public void testAppendOptimizationAndTimeOrderedScan() throws Exception {
        StorageEngine engine = EngineRegistry.create("tsdb", EngineContext.of(temp.newFolder().toPath()));
        Executor ex = new Executor(engine);
        try {
            ex.execute("CREATE TABLE m (ts BIGINT NOT NULL, v DOUBLE, PRIMARY KEY (ts)) ENGINE=tsdb");
            StringBuilder sql = new StringBuilder("INSERT INTO m VALUES ");
            for (int i = 1; i <= 100; i++) {
                if (i > 1) {
                    sql.append(", ");
                }
                sql.append('(').append(i).append(", ").append(i).append(".5)");
            }
            ex.execute(sql.toString());
            // 全部单调递增 → 全为追加写，零乱序
            TsdbEngine t = (TsdbEngine) engine;
            assertEquals(100L, t.appendCount("m"));
            assertEquals(0L, t.outOfOrderCount("m"));
            // 乱序写（时间戳回到过去但为新键）
            ex.execute("INSERT INTO m VALUES (150, 150.5)");
            ex.execute("INSERT INTO m VALUES (0, 0.5)");
            assertEquals(101L, t.appendCount("m"));
            assertEquals(1L, t.outOfOrderCount("m"));
            // 全表扫描按时间序返回（无需 ORDER BY 也可断言升序）
            QueryResult r = ex.execute("SELECT ts FROM m");
            assertEquals(102, r.rowCount());
            long prev = -1;
            for (int i = 0; i < r.rowCount(); i++) {
                long ts = Long.parseLong(String.valueOf(r.value(i, 0)));
                assertTrue("scan must be time-ascending", ts > prev);
                prev = ts;
            }
        } finally {
            engine.close();
        }
    }

    /** 保留策略：RETENTION n = 只保留 ts >= 最新ts - n。 */
    @Test
    public void testRetention() throws Exception {
        StorageEngine engine = EngineRegistry.create("tsdb", EngineContext.of(temp.newFolder().toPath()));
        Executor ex = new Executor(engine);
        try {
            ex.execute("CREATE TABLE m (ts BIGINT NOT NULL, v DOUBLE, PRIMARY KEY (ts)) ENGINE=tsdb RETENTION 50");
            assertEquals(50L, ((TsdbEngine) engine).retention("m"));
            StringBuilder sql = new StringBuilder("INSERT INTO m VALUES ");
            for (int i = 1; i <= 100; i++) {
                if (i > 1) {
                    sql.append(", ");
                }
                sql.append('(').append(i).append(", ").append(i).append(".5)");
            }
            ex.execute(sql.toString());
            // 最新 ts=100，窗口=50 → 保留 50..100 共 51 行；1..49 已过期清除
            assertEquals(51L, ex.execute("SELECT COUNT(*) FROM m").value(0, 0));
            assertEquals(0, ex.execute("SELECT v FROM m WHERE ts = 49").rowCount());
            assertEquals("50.5", String.valueOf(ex.execute("SELECT v FROM m WHERE ts = 50").value(0, 0)));
            assertEquals("100.5", String.valueOf(ex.execute("SELECT v FROM m WHERE ts = 100").value(0, 0)));
        } finally {
            engine.close();
        }
    }

    /** 降采样：DOWNSAMPLE m = 已完结桶每桶保留最大 ts，当前桶全分辨率。 */
    @Test
    public void testDownsample() throws Exception {
        StorageEngine engine = EngineRegistry.create("tsdb", EngineContext.of(temp.newFolder().toPath()));
        Executor ex = new Executor(engine);
        try {
            ex.execute("CREATE TABLE m (ts BIGINT NOT NULL, v DOUBLE, PRIMARY KEY (ts)) ENGINE=tsdb DOWNSAMPLE 10");
            assertEquals(10L, ((TsdbEngine) engine).downsample("m"));
            StringBuilder sql = new StringBuilder("INSERT INTO m VALUES ");
            for (int i = 1; i <= 25; i++) {
                if (i > 1) {
                    sql.append(", ");
                }
                sql.append('(').append(i).append(", ").append(i).append(".5)");
            }
            ex.execute(sql.toString());
            // 桶 [0,10)→9、[10,20)→19；当前桶 [20,30) 全保留 20..25
            assertEquals(8L, ex.execute("SELECT COUNT(*) FROM m").value(0, 0));
            assertEquals("9.5", String.valueOf(ex.execute("SELECT v FROM m WHERE ts = 9").value(0, 0)));
            assertEquals("19.5", String.valueOf(ex.execute("SELECT v FROM m WHERE ts = 19").value(0, 0)));
            // 桶内被降采样掉的点消失
            assertEquals(0, ex.execute("SELECT v FROM m WHERE ts = 10").rowCount());
            assertEquals(0, ex.execute("SELECT v FROM m WHERE ts = 5").rowCount());
            assertEquals("25.5", String.valueOf(ex.execute("SELECT v FROM m WHERE ts = 25").value(0, 0)));
        } finally {
            engine.close();
        }
    }

    /** 保留策略 + 降采样组合。 */
    @Test
    public void testRetentionAndDownsample() throws Exception {
        Executor ex = new Executor(
                EngineRegistry.create("tsdb", EngineContext.of(temp.newFolder().toPath())));
        try {
            ex.execute("CREATE TABLE m (ts BIGINT NOT NULL, v DOUBLE, PRIMARY KEY (ts)) ENGINE=tsdb RETENTION 30 DOWNSAMPLE 10");
            StringBuilder sql = new StringBuilder("INSERT INTO m VALUES ");
            for (int i = 1; i <= 60; i++) {
                if (i > 1) {
                    sql.append(", ");
                }
                sql.append('(').append(i).append(", ").append(i).append(".5)");
            }
            ex.execute(sql.toString());
            // 保留窗口 30：ts >= 30（30..60）。降采样桶 10：已完结桶（floor < 60）每桶取最大 ts
            // → {39, 49, 59} + 当前桶 [60,70) 的 60 = 4 行
            assertEquals(4L, ex.execute("SELECT COUNT(*) FROM m").value(0, 0));
        } finally {
            ex.engine().close();
        }
    }

    /** AOF 持久化 + 选项目录：重启后数据与 RETENTION/DOWNSAMPLE 配置均恢复。 */
    @Test
    public void testPersistenceAcrossReopen() throws Exception {
        Path dir = temp.newFolder().toPath();
        StorageEngine e1 = EngineRegistry.create("tsdb", EngineContext.of(dir));
        Executor ex1 = new Executor(e1);
        ex1.execute("CREATE TABLE m (ts BIGINT NOT NULL, v DOUBLE, tag VARCHAR, PRIMARY KEY (ts)) ENGINE=tsdb RETENTION 40 DOWNSAMPLE 0");
        ex1.execute("INSERT INTO m VALUES (1, 1.5, 'a'), (2, 2.5, 'b'), (3, 3.5, 'c')");
        ex1.execute("INSERT INTO m VALUES (10, 10.5, 'x'), (11, 11.5, 'y'), (12, 12.5, 'z')");
        assertEquals(6L, ex1.execute("SELECT COUNT(*) FROM m").value(0, 0));
        e1.close();

        StorageEngine e2 = EngineRegistry.create("tsdb", EngineContext.of(dir));
        Executor ex2 = new Executor(e2);
        try {
            assertEquals(6L, ex2.execute("SELECT COUNT(*) FROM m").value(0, 0));
            assertEquals("y", ex2.execute("SELECT tag FROM m WHERE ts = 11").value(0, 0));
            TsdbEngine t = (TsdbEngine) e2;
            assertEquals(40L, t.retention("m"));
            assertEquals(0L, t.downsample("m"));
            // 重开后的新写继续生效（追加）
            ex2.execute("INSERT INTO m VALUES (13, 13.5, 'w')");
            assertEquals(7L, ex2.execute("SELECT COUNT(*) FROM m").value(0, 0));
        } finally {
            e2.close();
        }
    }

    /** tsdb 出现在 SHOW ENGINES 与 information_schema.engines（含能力列）。 */
    @Test
    public void testAppearsInShowEnginesAndInfoSchema() throws Exception {
        Executor ex = new Executor(
                EngineRegistry.create("tsdb", EngineContext.of(temp.newFolder().toPath())));
        try {
            QueryResult r = ex.execute("SHOW ENGINES");
            assertTrue(col(r, 0).contains("tsdb"));
            r = ex.execute("SELECT features FROM information_schema.engines WHERE engine='tsdb'");
            assertEquals(1, r.rowCount());
            assertEquals("append_only,memory,persistence,retention_policy,row_stored", r.value(0, 0));
        } finally {
            ex.engine().close();
        }
    }

    /** 非数值（非 INT/BIGINT）主键拒绝：时间序列主键必须是时间戳数值。 */
    @Test
    public void testRejectsNonNumericPk() throws Exception {
        Executor ex = new Executor(
                EngineRegistry.create("tsdb", EngineContext.of(temp.newFolder().toPath())));
        try {
            boolean rejected = false;
            try {
                ex.execute("CREATE TABLE bad (ts VARCHAR NOT NULL, v DOUBLE, PRIMARY KEY (ts)) ENGINE=tsdb");
            } catch (RuntimeException e) {
                rejected = e.getMessage() != null && e.getMessage().contains("INT or BIGINT");
            }
            assertTrue("non-numeric pk rejected", rejected);
        } finally {
            ex.engine().close();
        }
    }

    /** 负数选项拒绝（RETENTION/-DOWNSAMPLE 必须 >= 0）。 */
    @Test
    public void testRejectsNegativeOptions() throws Exception {
        Executor ex = new Executor(
                EngineRegistry.create("tsdb", EngineContext.of(temp.newFolder().toPath())));
        try {
            try {
                ex.execute("CREATE TABLE m (ts BIGINT NOT NULL, v DOUBLE, PRIMARY KEY (ts)) ENGINE=tsdb RETENTION -5");
                fail("negative retention should be rejected");
            } catch (RuntimeException expected) {
                // 预期拒绝
            }
        } finally {
            ex.engine().close();
        }
    }
}
