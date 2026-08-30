package com.github.obhen233.engine.spi.example;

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

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * P33 SPI 示例引擎（hash_mem）：经 {@code META-INF/services/...EngineProvider} 被 ServiceLoader
 * 自动发现并注册进 {@link EngineRegistry}，无需改任何内置代码即可用 SQL
 * {@code CREATE TABLE ... ENGINE=hash_mem} 建表 + CRUD —— 证明第三方引擎即插即用。
 */
public class SpiExampleTest {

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

    /** META-INF/services 自动发现：hash_mem 已注册且能力声明正确。 */
    @Test
    public void testHashMemRegisteredViaServiceLoader() {
        assertTrue("hash_mem should be auto-discovered", EngineRegistry.isRegistered("hash_mem"));
        EngineProvider p = EngineRegistry.provider("hash_mem");
        assertNotNull(p);
        assertEquals("hash_mem", p.engineName());
        EngineCapability cap = p.capability();
        assertTrue(cap.supports(EngineCapability.Capability.ROW_STORED));
        assertTrue(cap.supports(EngineCapability.Capability.MEMORY));
        assertFalse(cap.supports(EngineCapability.Capability.DISK));
        assertFalse(cap.supports(EngineCapability.Capability.TRANSACTIONS));
    }

    /** 经注册中心创建并 open。 */
    @Test
    public void testCreateViaRegistry() throws Exception {
        StorageEngine e = EngineRegistry.create("hash_mem", EngineContext.of(temp.newFolder().toPath()));
        try {
            assertEquals("hash_mem", e.engineName());
        } finally {
            e.close();
        }
    }

    /** SQL 端到端：CREATE TABLE ENGINE=hash_mem + INSERT/SELECT/UPDATE/DELETE/COUNT。 */
    @Test
    public void testSqlCrud() throws Exception {
        Executor ex = new Executor(
                EngineRegistry.create("hash_mem", EngineContext.of(temp.newFolder().toPath())));
        try {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id)) ENGINE=hash_mem");
            ex.execute("INSERT INTO t VALUES (1, 'a'), (2, 'b')");
            QueryResult r = ex.execute("SELECT id, v FROM t ORDER BY id");
            assertEquals(2, r.rowCount());
            assertEquals("1", String.valueOf(r.value(0, 0)));
            assertEquals("a", r.value(0, 1));
            assertEquals("2", String.valueOf(r.value(1, 0)));
            assertEquals("b", r.value(1, 1));
            // 主键点查
            assertEquals("b", ex.execute("SELECT v FROM t WHERE id = 2").value(0, 0));
            // UPDATE / DELETE
            ex.execute("UPDATE t SET v = 'bb' WHERE id = 2");
            assertEquals("bb", ex.execute("SELECT v FROM t WHERE id = 2").value(0, 0));
            ex.execute("DELETE FROM t WHERE id = 1");
            assertEquals(1L, ex.execute("SELECT COUNT(*) FROM t").value(0, 0));
            // 重复主键报错
            boolean dup = false;
            try {
                ex.execute("INSERT INTO t VALUES (2, 'x')");
            } catch (RuntimeException e) {
                dup = e.getMessage() != null && e.getMessage().contains("duplicate");
            }
            assertTrue("duplicate pk rejected", dup);
        } finally {
            ex.engine().close();
        }
    }

    /** hash_mem 出现在 SHOW ENGINES 与 information_schema.engines（含能力列）。 */
    @Test
    public void testAppearsInShowEnginesAndInfoSchema() throws Exception {
        Executor ex = new Executor(
                EngineRegistry.create("hash_mem", EngineContext.of(temp.newFolder().toPath())));
        try {
            QueryResult r = ex.execute("SHOW ENGINES");
            assertTrue(col(r, 0).contains("hash_mem"));
            r = ex.execute("SELECT features FROM information_schema.engines WHERE engine='hash_mem'");
            assertEquals(1, r.rowCount());
            assertEquals("constraint,memory,row_stored", r.value(0, 0));
        } finally {
            ex.engine().close();
        }
    }
}
