package com.github.obhen233.engine.column;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.common.Config;
import com.github.obhen233.engine.Cursor;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.Filter;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.PersistenceMode;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.hotcold.TieredConfig;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * P27 热冷分离测试（col_mem hot.enabled=true，块级）：冷区 per-table VarBTree
 * {@code <table>.cold}（key=4B LE blockId、value=BaseBlock）+ 块缓存热区（LRU+TTL，块恒 clean）+
 * AOF（WAL-first）。验证：启动只读元信息、首扫懒加载块、块缓存 LRU 有界、TTL 逐出重载、delta 写+重启合并、
 * 删基行持久、checkpoint 截断 AOF、Zone Map 点查只加载候选块、分析扫描正确、崩溃任意点收敛。
 */
public class ColumnHotColdTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static Schema users() {
        return new Schema("users", Arrays.asList(
                new Schema.Column("id", DataType.BIGINT, false),
                new Schema.Column("name", DataType.VARCHAR, false),
                new Schema.Column("age", DataType.INT, true)), 0);
    }

    private static Row user(long id, String name, int age) {
        Row r = new Row(new PK(ByteUtil.longToBytes(id)), 3);
        r.set(0, ByteUtil.longToBytes(id));
        r.set(1, name.getBytes(StandardCharsets.UTF_8));
        r.set(2, ByteUtil.intToBytes(age));
        return r;
    }

    private static ColumnMemoryEngine openHot(Path dir, String mode, Consumer<Config> tweak) throws IOException {
        Config cfg = new Config();
        cfg.set(PersistenceMode.KEY, mode);
        cfg.set(TieredConfig.KEY_ENABLED, "true");
        if (tweak != null) {
            tweak.accept(cfg);
        }
        ColumnMemoryEngine e = (ColumnMemoryEngine) ColumnMemoryEngine.factory().create();
        e.open(new EngineContext.Builder().dbPath(dir).config(cfg).build());
        return e;
    }

    private static void insertUsers(StorageEngine e, long from, long to) throws IOException {
        for (long i = from; i <= to; i++) {
            e.insert("users", user(i, "u" + i, (int) (i % 50)));
        }
    }

    private static void assertUser(StorageEngine e, long id, String name, int age) {
        Row got = e.get("users", new PK(ByteUtil.longToBytes(id)));
        assertNotNull("row " + id + " should exist", got);
        assertArrayEquals(name.getBytes(StandardCharsets.UTF_8), got.get(1));
        assertArrayEquals(ByteUtil.intToBytes(age), got.get(2));
    }

    private static List<Row> scanAll(StorageEngine e, String table) {
        List<Row> rows = new ArrayList<>();
        try (Cursor c = e.scan(table, (Filter) null)) {
            while (c.next()) {
                rows.add(c.row());
            }
        }
        return rows;
    }

    private static Path coldFile(Path dir, String table) {
        return dir.resolve(table + ".cold");
    }

    private static boolean aofEmpty(Path dir, String table) throws IOException {
        Path f = ColumnMemoryEngine.aofFile(dir, table);
        return !Files.exists(f) || Files.size(f) == 0;
    }

    /** 1. 默认关（hot.enabled 未开）：无 .cold 文件，isLoaded 语义与旧一致。 */
    @Test
    public void testDisabledByDefault() throws IOException {
        Path dir = temp.newFolder().toPath();
        Config cfg = new Config();
        cfg.set(PersistenceMode.KEY, "both");
        ColumnMemoryEngine e = (ColumnMemoryEngine) ColumnMemoryEngine.factory().create();
        e.open(new EngineContext.Builder().dbPath(dir).config(cfg).build());
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
        } finally {
            e.close();
        }
        assertFalse("hot 关闭不产生 .cold 文件", Files.exists(coldFile(dir, "users")));

        ColumnMemoryEngine e2 = (ColumnMemoryEngine) ColumnMemoryEngine.factory().create();
        e2.open(new EngineContext.Builder().dbPath(dir).config(cfg).build());
        try {
            assertEquals("users", e2.schema("users").tableName());
            assertFalse("schema 查询不触发加载", e2.isLoaded("users"));
            assertEquals(5, e2.rowCount("users"));
            assertTrue("rowCount 后已加载", e2.isLoaded("users"));
            assertUser(e2, 3, "u3", 3);
        } finally {
            e2.close();
        }
    }

    /** 2. 启动只读 schema + 冷区元信息：close 即 checkpoint → 冷区存在、不加载任何块。 */
    @Test
    public void testStartupReadsColdMetadataOnly() throws IOException {
        Path dir = temp.newFolder().toPath();
        ColumnMemoryEngine e = openHot(dir, "both", null);
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
        } finally {
            e.close(); // 隐式 hot-checkpoint
        }
        assertTrue("冷区文件存在", Files.exists(coldFile(dir, "users")));

        ColumnMemoryEngine e2 = openHot(dir, "both", null);
        try {
            assertFalse("启动未初始化热冷", e2.isLoaded("users"));
            assertEquals(5, e2.rowCount("users")); // 触发 initTier（纯元信息，无块读）
            assertTrue(e2.isLoaded("users"));
            assertEquals("rowCount 不加载任何块", 0, e2.blockLoadCount("users"));
            assertEquals("块缓存为空", 0, e2.hotSize("users"));
        } finally {
            e2.close();
        }
    }

    /** 3. 首扫懒加载全部块：scan → 块读计数 = 块数；再扫命中缓存计数不变。 */
    @Test
    public void testFirstScanLazilyLoadsBlocks() throws IOException {
        Path dir = temp.newFolder().toPath();
        ColumnMemoryEngine e = openHot(dir, "both", cfg -> cfg.set(TieredConfig.KEY_BLOCK_ROWS, "64"));
        try {
            e.createTable(users());
            insertUsers(e, 1, 200); // 200 行 / 64 = 4 块
        } finally {
            e.close();
        }
        ColumnMemoryEngine e2 = openHot(dir, "both", cfg -> cfg.set(TieredConfig.KEY_BLOCK_ROWS, "64"));
        try {
            assertEquals("启动未初始化块缓存（懒加载）", -1, e2.blockLoadCount("users"));
            List<Row> rows = scanAll(e2, "users");
            assertEquals(200, rows.size());
            assertEquals("首扫加载全部块", 4, e2.blockLoadCount("users"));
            rows = scanAll(e2, "users");
            assertEquals("二次扫描命中块缓存", 4, e2.blockLoadCount("users"));
        } finally {
            e2.close();
        }
    }

    /** 4. 块缓存 LRU 有界：hot.max.rows=64 → 块容量 1 → 扫 4 块缓存有界、数据不丢。 */
    @Test
    public void testBlockCacheLruBounded() throws IOException {
        Path dir = temp.newFolder().toPath();
        ColumnMemoryEngine e = openHot(dir, "both", cfg -> {
            cfg.set(TieredConfig.KEY_BLOCK_ROWS, "64");
            cfg.set(TieredConfig.KEY_MAX_ROWS, "64");
        });
        try {
            e.createTable(users());
            insertUsers(e, 1, 200);
        } finally {
            e.close();
        }
        ColumnMemoryEngine e2 = openHot(dir, "both", cfg -> {
            cfg.set(TieredConfig.KEY_BLOCK_ROWS, "64");
            cfg.set(TieredConfig.KEY_MAX_ROWS, "64");
        });
        try {
            assertEquals(200, e2.rowCount("users"));
            List<Row> rows = scanAll(e2, "users");
            assertEquals(200, rows.size());
            assertEquals(4, e2.blockLoadCount("users"));
            assertTrue("块缓存有界", e2.hotSize("users") <= 1);
            assertUser(e2, 100, "u100", 0);
        } finally {
            e2.close();
        }
    }

    /** 5. 块 TTL 逐出重载：ttl=1 → 扫块 → 过期逐出 → 重扫重载数据正确。 */
    @Test
    public void testBlockTtlEvictionReload() throws IOException, InterruptedException {
        Path dir = temp.newFolder().toPath();
        ColumnMemoryEngine e = openHot(dir, "both", cfg -> {
            cfg.set(TieredConfig.KEY_BLOCK_ROWS, "64");
            cfg.set(TieredConfig.KEY_TTL_SECONDS, "1");
        });
        try {
            e.createTable(users());
            insertUsers(e, 1, 200);
        } finally {
            e.close();
        }
        ColumnMemoryEngine e2 = openHot(dir, "both", cfg -> {
            cfg.set(TieredConfig.KEY_BLOCK_ROWS, "64");
            cfg.set(TieredConfig.KEY_TTL_SECONDS, "1");
        });
        try {
            assertEquals(200, e2.rowCount("users")); // 触发 initTier（纯元信息）
            List<Row> rows = scanAll(e2, "users");   // 加载全部块
            assertEquals(4, e2.blockLoadCount("users"));
            Thread.sleep(1200);            // 等 TTL 过期
            e2.runTieredWriteback();       // 逐出过期干净块
            assertEquals("过期块已逐出", 0, e2.hotSize("users"));
            rows = scanAll(e2, "users");
            assertEquals("重扫重载数据正确", 200, rows.size());
            assertEquals("重载触发块读", 8, e2.blockLoadCount("users"));
        } finally {
            e2.close();
        }
    }

    /** 6. delta 写 + 重启：checkpoint 后 insert/update → 重启 scan 合并正确。 */
    @Test
    public void testDeltaWriteRestartMerge() throws IOException {
        Path dir = temp.newFolder().toPath();
        ColumnMemoryEngine e = openHot(dir, "both", null);
        try {
            e.createTable(users());
            insertUsers(e, 1, 100);
            e.checkpoint();           // 100 行入块
            insertUsers(e, 101, 120); // 20 行在 delta
            e.update("users", new PK(ByteUtil.longToBytes(3)), user(3, "u3x", 99));
        } finally {
            e.close(); // 隐式 checkpoint：delta 折叠入块
        }
        ColumnMemoryEngine e2 = openHot(dir, "both", null);
        try {
            assertEquals(120, e2.rowCount("users"));
            assertEquals(120, scanAll(e2, "users").size());
            assertUser(e2, 3, "u3x", 99);   // update 生效
            assertUser(e2, 120, "u120", 20);
        } finally {
            e2.close();
        }
    }

    /** 7. 删基行持久：checkpoint 后 delete → 重启 scan/get 无此行。 */
    @Test
    public void testDeleteBaseRowPersists() throws IOException {
        Path dir = temp.newFolder().toPath();
        ColumnMemoryEngine e = openHot(dir, "both", null);
        try {
            e.createTable(users());
            insertUsers(e, 1, 100);
            e.checkpoint(); // 行入块
            e.delete("users", new PK(ByteUtil.longToBytes(3)));
        } finally {
            e.close(); // 墓碑折叠：3 从块中移除
        }
        ColumnMemoryEngine e2 = openHot(dir, "both", null);
        try {
            assertNull("删除的行不可见", e2.get("users", new PK(ByteUtil.longToBytes(3))));
            assertEquals(99, e2.rowCount("users"));
            assertEquals(99, scanAll(e2, "users").size());
            assertUser(e2, 4, "u4", 4);
        } finally {
            e2.close();
        }
    }

    /** 8. checkpoint 截断 AOF。 */
    @Test
    public void testCheckpointTruncatesAof() throws IOException {
        Path dir = temp.newFolder().toPath();
        ColumnMemoryEngine e = openHot(dir, "both", null);
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
            e.checkpoint();
            assertTrue("checkpoint 后 AOF 已截断", aofEmpty(dir, "users"));
        } finally {
            e.close();
        }
    }

    /** 9. close 即 checkpoint：写行不显式 checkpoint → close 后 AOF 截断、重启数据全在。 */
    @Test
    public void testCloseIsCheckpoint() throws IOException {
        Path dir = temp.newFolder().toPath();
        ColumnMemoryEngine e = openHot(dir, "both", null);
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
        } finally {
            e.close();
        }
        assertTrue("close 后 AOF 已截断", aofEmpty(dir, "users"));
        ColumnMemoryEngine e2 = openHot(dir, "both", null);
        try {
            assertEquals(5, e2.rowCount("users"));
            assertUser(e2, 5, "u5", 5);
        } finally {
            e2.close();
        }
    }

    /** 10. Zone Map 点查：300 行 → 重启 → get 命中且只加载候选块。 */
    @Test
    public void testZoneMapPointQuery() throws IOException {
        Path dir = temp.newFolder().toPath();
        ColumnMemoryEngine e = openHot(dir, "both", cfg -> cfg.set(TieredConfig.KEY_BLOCK_ROWS, "64"));
        try {
            e.createTable(users());
            insertUsers(e, 1, 300); // 5 块（64×4 + 44）
        } finally {
            e.close();
        }
        ColumnMemoryEngine e2 = openHot(dir, "both", cfg -> cfg.set(TieredConfig.KEY_BLOCK_ROWS, "64"));
        try {
            assertUser(e2, 100, "u100", 0); // pk=100 落在第 2 块
            assertEquals("Zone Map 只加载候选块", 1, e2.blockLoadCount("users"));
            assertUser(e2, 300, "u300", 0);
            assertEquals("尾部块已加载", 2, e2.blockLoadCount("users"));
        } finally {
            e2.close();
        }
    }

    /** 11. 分析扫描正确：100 行 → 重启 → scan + 聚合断言正确。 */
    @Test
    public void testAnalysisScanCorrect() throws IOException {
        Path dir = temp.newFolder().toPath();
        ColumnMemoryEngine e = openHot(dir, "both", null);
        try {
            e.createTable(users());
            insertUsers(e, 1, 100);
            e.checkpoint();
        } finally {
            e.close();
        }
        ColumnMemoryEngine e2 = openHot(dir, "both", null);
        try {
            List<Row> rows = scanAll(e2, "users");
            assertEquals(100, rows.size());
            long sumAge = 0;
            for (Row r : rows) {
                sumAge += ByteUtil.bytesToInt(r.get(2));
            }
            // i=1..100：i%50 是两整轮 0..49 → 2×sum(0..49) = 2450
            assertEquals("age 聚合正确", 2450L, sumAge);
        } finally {
            e2.close();
        }
    }

    /** 12. 崩溃收敛：checkpoint 基 + tail → simulateCrash → 重启 scan 一致。 */
    @Test
    public void testCrashConvergence() throws IOException {
        Path dir = temp.newFolder().toPath();
        ColumnMemoryEngine e = openHot(dir, "both", null);
        try {
            e.createTable(users());
            insertUsers(e, 1, 100);
            e.checkpoint();           // 100 行入块 + AOF 截断
            insertUsers(e, 101, 120); // tail 在 delta + AOF
            e.simulateCrash();        // 不 checkpoint，AOF 保留
        } finally {
            e.close();
        }
        ColumnMemoryEngine e2 = openHot(dir, "both", null);
        try {
            assertEquals(120, e2.rowCount("users"));
            List<Row> rows = scanAll(e2, "users");
            assertEquals(120, rows.size());
            assertUser(e2, 1, "u1", 1);
            assertUser(e2, 120, "u120", 20);
        } finally {
            e2.close();
        }
    }

    /** 13. 删除未 checkpoint 即崩溃：AOF 重放路由 delta/墓碑，重启删除正确。 */
    @Test
    public void testDeleteBeforeCheckpointReplay() throws IOException {
        Path dir = temp.newFolder().toPath();
        ColumnMemoryEngine e = openHot(dir, "both", null);
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
            e.delete("users", new PK(ByteUtil.longToBytes(3)));
            e.simulateCrash();
        } finally {
            e.close();
        }
        ColumnMemoryEngine e2 = openHot(dir, "both", null);
        try {
            assertNull(e2.get("users", new PK(ByteUtil.longToBytes(3))));
            assertEquals(4, e2.rowCount("users"));
            assertEquals(4, scanAll(e2, "users").size());
        } finally {
            e2.close();
        }
    }
}
