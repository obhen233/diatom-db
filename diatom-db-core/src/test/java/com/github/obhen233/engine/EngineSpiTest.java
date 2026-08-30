package com.github.obhen233.engine;

import com.github.obhen233.engine.row.RowMemoryEngine;
import com.github.obhen233.engine.spi.EngineCapability;
import com.github.obhen233.engine.spi.EngineCapability.Capability;
import com.github.obhen233.engine.spi.EngineProvider;
import com.github.obhen233.exec.Executor;
import com.github.obhen233.exec.QueryResult;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P33 核心引擎 SPI：六大内置引擎 + 分片引擎全部经 {@link EngineProvider} 注册，
 * {@link EngineRegistry} 为 SPI 注册中心；能力声明矩阵供 SHOW ENGINES / information_schema.engines /
 * DDL 校验；CREATE TABLE ENGINE= 与 CREATE DATABASE DEFAULT ENGINE= 走 SPI 校验。
 */
public class EngineSpiTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private Executor newEx() throws Exception {
        StorageEngine e = RowMemoryEngine.factory().create();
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

    /** 七大内置引擎全部经 SPI Provider 注册。 */
    @Test
    public void testProvidersRegistered() {
        for (String n : new String[]{"row_mem", "row_disk", "row_mvcc", "col_mem", "col_disk", "mix", "sharded"}) {
            EngineProvider p = EngineRegistry.provider(n);
            assertNotNull("provider missing: " + n, p);
            assertEquals(n, p.engineName());
            assertTrue("capability missing: " + n, p.capability().size() > 0);
            assertTrue(EngineRegistry.isRegistered(n));
        }
    }

    /** 能力声明语义：行式/列式、内存/磁盘、事务/MVCC、binlog、索引、分片。 */
    @Test
    public void testCapabilitySemantics() {
        EngineCapability rowDisk = EngineRegistry.capability("row_disk");
        assertTrue(rowDisk.supports(Capability.ROW_STORED));
        assertTrue(rowDisk.supports(Capability.DISK));
        assertTrue(rowDisk.supports(Capability.TRANSACTIONS));
        assertTrue(rowDisk.supports(Capability.BINLOG));
        assertTrue(rowDisk.supports(Capability.INDEX));
        assertTrue(rowDisk.supports(Capability.CONSTRAINT));
        assertTrue(rowDisk.supports(Capability.PERSISTENCE));
        assertFalse(rowDisk.supports(Capability.MVCC));
        assertFalse(rowDisk.supports(Capability.MEMORY));
        // features 逗号连接字典序
        assertEquals("binlog,constraint,disk,index,persistence,row_stored,transactions",
                rowDisk.features());

        EngineCapability rowMvcc = EngineRegistry.capability("row_mvcc");
        assertTrue(rowMvcc.supports(Capability.MVCC));
        assertTrue(rowMvcc.supports(Capability.TRANSACTIONS));
        assertTrue(rowMvcc.supports(Capability.MEMORY));
        assertFalse(rowMvcc.supports(Capability.BINLOG));

        EngineCapability colMem = EngineRegistry.capability("col_mem");
        assertTrue(colMem.supports(Capability.COLUMN_STORED));
        assertFalse(colMem.supports(Capability.ROW_STORED));

        EngineCapability sharded = EngineRegistry.capability("sharded");
        assertTrue(sharded.supports(Capability.SHARDING));
        assertTrue(sharded.supports(Capability.BINLOG));

        EngineCapability mix = EngineRegistry.capability("mix");
        assertTrue(mix.supports(Capability.ROW_STORED));
        assertTrue(mix.supports(Capability.COLUMN_STORED));
        assertTrue(mix.supports(Capability.TRANSACTIONS));
    }

    /** mix 经 SPI 可注册创建（MixProvider.spiCreate + open 懒解析路径）。 */
    @Test
    public void testMixEngineCreateViaRegistry() throws Exception {
        StorageEngine e = EngineRegistry.create("mix", EngineContext.of(temp.newFolder().toPath()));
        assertEquals("mix", e.engineName());
        e.close();
    }

    /** CREATE TABLE ENGINE= 未注册引擎报 "unknown or unsupported engine"。 */
    @Test
    public void testCreateTableUnknownEngineRejected() throws Exception {
        Executor ex = newEx();
        try {
            expectError(ex, "CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id)) ENGINE=nope",
                    "unknown or unsupported engine");
        } finally {
            ex.engine().close();
        }
    }

    /** CREATE DATABASE DEFAULT ENGINE= 未注册引擎报错。 */
    @Test
    public void testCreateDatabaseUnknownDefaultEngineRejected() throws Exception {
        Executor ex = newEx();
        try {
            expectError(ex, "CREATE DATABASE d DEFAULT ENGINE=nope", "unknown or unsupported engine");
        } finally {
            ex.engine().close();
        }
    }

    /** CREATE DATABASE d DEFAULT ENGINE=row_disk → USE d 后无 ENGINE= 建表走库默认引擎。 */
    @Test
    public void testCreateDatabaseDefaultEngineApplies() throws Exception {
        Executor ex = newEx();
        try {
            ex.execute("CREATE DATABASE d DEFAULT ENGINE=row_disk");
            ex.execute("USE d");
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id))");
            QueryResult r = ex.execute(
                    "SELECT engine FROM information_schema.tables WHERE table_schema='d' AND table_name='t'");
            assertEquals(Arrays.asList("row_disk"), col(r, 0));
            // 库默认引擎可写可读
            ex.execute("INSERT INTO t VALUES (1, 'a')");
            assertEquals("a", ex.execute("SELECT v FROM t WHERE id = 1").value(0, 0));
        } finally {
            ex.engine().close();
        }
    }

    /** SHOW ENGINES 输出能力矩阵（Engine 为第 0 列，含 Transactions/Features）。 */
    @Test
    public void testShowEnginesMatrix() throws Exception {
        Executor ex = newEx();
        try {
            QueryResult r = ex.execute("SHOW ENGINES");
            assertEquals(Arrays.asList("Engine", "Support", "Comment", "Transactions", "Features"),
                    r.columns());
            List<String> names = col(r, 0);
            assertTrue(names.contains("row_mem"));
            assertTrue(names.contains("mix"));
            assertTrue(names.contains("sharded"));
            // row_disk 行：Transactions=YES、Features=能力列表
            int idx = -1;
            for (int i = 0; i < r.rowCount(); i++) {
                if ("row_disk".equals(r.value(i, 0))) {
                    idx = i;
                }
            }
            assertTrue("row_disk present", idx >= 0);
            assertEquals("YES", r.value(idx, 3));
            assertEquals("binlog,constraint,disk,index,persistence,row_stored,transactions",
                    r.value(idx, 4));
        } finally {
            ex.engine().close();
        }
    }

    /** information_schema.engines 扩展列：support/comment/transactions/features。 */
    @Test
    public void testInfoSchemaEnginesColumns() throws Exception {
        Executor ex = newEx();
        try {
            QueryResult r = ex.execute(
                    "SELECT engine, support, transactions, features FROM information_schema.engines "
                            + "WHERE engine='row_disk' OR engine='row_mem' OR engine='row_mvcc' ORDER BY engine");
            assertEquals(3, r.rowCount());
            assertEquals(Arrays.asList("row_disk", "row_mem", "row_mvcc"), col(r, 0));
            // 事务引擎 YES / 非事务 NO
            assertEquals("YES", r.value(0, 2)); // row_disk
            assertEquals("NO", r.value(1, 2));  // row_mem
            assertEquals("YES", r.value(2, 2)); // row_mvcc
        } finally {
            ex.engine().close();
        }
    }
}
