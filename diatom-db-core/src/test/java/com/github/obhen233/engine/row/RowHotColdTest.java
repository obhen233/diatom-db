package com.github.obhen233.engine.row;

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
 * P27 热冷分离测试（row_mem hot.enabled=true）：热区（LRU+TTL+dirty）+ 冷区（per-table VarBTree
 * {@code <table>.cold}）+ AOF（WAL-first）。验证：启动只读元信息、首次访问冷读+提升、热区命中、
 * TTL/LRU 降级数据不丢、DELETE 正确、checkpoint 顺序铁律、崩溃任意点收敛、rename/snapshot 语义。
 */
public class RowHotColdTest {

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

    private static RowMemoryEngine openHot(Path dir, String mode, Consumer<Config> tweak) throws IOException {
        Config cfg = new Config();
        cfg.set(PersistenceMode.KEY, mode);
        cfg.set(TieredConfig.KEY_ENABLED, "true");
        if (tweak != null) {
            tweak.accept(cfg);
        }
        RowMemoryEngine e = (RowMemoryEngine) RowMemoryEngine.factory().create();
        e.open(new EngineContext.Builder().dbPath(dir).config(cfg).build());
        return e;
    }

    private static void insertUsers(StorageEngine e, long from, long to) throws IOException {
        for (long i = from; i <= to; i++) {
            e.insert("users", user(i, "u" + i, (int) (i % 50)));
        }
    }

    private static void assertUser(RowMemoryEngine e, long id, String name, int age) {
        Row got = e.get("users", new PK(ByteUtil.longToBytes(id)));
        assertNotNull("row " + id + " should exist", got);
        assertArrayEquals(name.getBytes(StandardCharsets.UTF_8), got.get(1));
        assertArrayEquals(ByteUtil.intToBytes(age), got.get(2));
    }

    private static List<Row> scanAll(RowMemoryEngine e, String table) {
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
        Path f = RowMemoryEngine.aofFile(dir, table);
        return !Files.exists(f) || Files.size(f) == 0;
    }

    /** 1. 默认关（hot.enabled 未开）：无 .cold 文件，isLoaded 语义与旧一致。 */
    @Test
    public void testDisabledByDefault() throws IOException {
        Path dir = temp.newFolder().toPath();
        Config cfg = new Config();
        cfg.set(PersistenceMode.KEY, "both");
        RowMemoryEngine e = (RowMemoryEngine) RowMemoryEngine.factory().create();
        e.open(new EngineContext.Builder().dbPath(dir).config(cfg).build());
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
        } finally {
            e.close();
        }
        assertFalse("hot 关闭不产生 .cold 文件", Files.exists(coldFile(dir, "users")));

        RowMemoryEngine e2 = (RowMemoryEngine) RowMemoryEngine.factory().create();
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

    /** 2. 启动只读 schema + 冷区元信息：close 即 checkpoint → 冷区文件存在、热区 size==0、不加载块。 */
    @Test
    public void testStartupReadsColdMetadataOnly() throws IOException {
        Path dir = temp.newFolder().toPath();
        RowMemoryEngine e = openHot(dir, "both", null);
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
        } finally {
            e.close(); // 隐式 hot-checkpoint
        }
        assertTrue("冷区文件存在", Files.exists(coldFile(dir, "users")));

        RowMemoryEngine e2 = openHot(dir, "both", null);
        try {
            assertFalse("启动未初始化热冷", e2.isLoaded("users"));
            assertEquals(5, e2.rowCount("users")); // 触发 initTier，但无提升
            assertTrue(e2.isLoaded("users"));
            assertEquals("冷区数据不提升入热区", 0, e2.hotSize("users"));
        } finally {
            e2.close();
        }
    }

    /** 3. 首次访问从冷区读 + 提升：get 命中 → isLoaded true、冷读计数=1、热区=1。 */
    @Test
    public void testFirstAccessLoadsFromColdAndPromotes() throws IOException {
        Path dir = temp.newFolder().toPath();
        RowMemoryEngine e = openHot(dir, "both", null);
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
        } finally {
            e.close();
        }
        RowMemoryEngine e2 = openHot(dir, "both", null);
        try {
            assertEquals(0, e2.coldReadCount("users"));
            assertUser(e2, 3, "u3", 3);
            assertEquals("首次访问冷读 1 次", 1, e2.coldReadCount("users"));
            assertEquals("提升入热区", 1, e2.hotSize("users"));
            assertTrue(e2.isLoaded("users"));
        } finally {
            e2.close();
        }
    }

    /** 4. 重复访问命中热区：再 get 冷读计数不变。 */
    @Test
    public void testRepeatAccessHitsHotRegion() throws IOException {
        Path dir = temp.newFolder().toPath();
        RowMemoryEngine e = openHot(dir, "both", null);
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
        } finally {
            e.close();
        }
        RowMemoryEngine e2 = openHot(dir, "both", null);
        try {
            assertUser(e2, 3, "u3", 3);
            long reads = e2.coldReadCount("users");
            assertEquals(1, reads);
            assertUser(e2, 3, "u3", 3); // 第二次命中热区
            assertEquals("热区命中无冷读", reads, e2.coldReadCount("users"));
        } finally {
            e2.close();
        }
    }

    /** 5. TTL 降级数据仍在：过期脏写回冷区后，再 get 冷读+再提升；重启 rowCount 全量。 */
    @Test
    public void testTtlDemotionKeepsData() throws IOException, InterruptedException {
        Path dir = temp.newFolder().toPath();
        RowMemoryEngine e = openHot(dir, "both", cfg -> cfg.set(TieredConfig.KEY_TTL_SECONDS, "1"));
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
            assertUser(e, 3, "u3", 3); // 热区命中
            Thread.sleep(1200);        // 等 TTL 过期
            e.runTieredWriteback();    // 过期条目（dirty）写回冷区
            assertEquals("脏写回后热区已降级", 0, e.hotSize("users"));
            assertUser(e, 3, "u3", 3); // 冷读 + 再提升
            assertEquals("降级后冷读再次发生", 1, e.coldReadCount("users"));
        } finally {
            e.close();
        }
        RowMemoryEngine e2 = openHot(dir, "both", cfg -> cfg.set(TieredConfig.KEY_TTL_SECONDS, "1"));
        try {
            assertEquals("重启 rowCount 全量", 5, e2.rowCount("users"));
        } finally {
            e2.close();
        }
    }

    /** 6. LRU 淘汰脏写回：hot.max.rows=5 → 插 20 → 热区有界、重启 20 行全在。 */
    @Test
    public void testLruEvictionWritesBack() throws IOException {
        Path dir = temp.newFolder().toPath();
        RowMemoryEngine e = openHot(dir, "both", cfg -> cfg.set(TieredConfig.KEY_MAX_ROWS, "5"));
        try {
            e.createTable(users());
            insertUsers(e, 1, 20);
            assertTrue("热区有界", e.hotSize("users") <= 5);
        } finally {
            e.close();
        }
        RowMemoryEngine e2 = openHot(dir, "both", cfg -> cfg.set(TieredConfig.KEY_MAX_ROWS, "5"));
        try {
            assertEquals("重启 20 行全在", 20, e2.rowCount("users"));
        } finally {
            e2.close();
        }
    }

    /** 7. DELETE after checkpoint：行入冷区后删除 → 冷区同步 remove → 重启 get null。 */
    @Test
    public void testDeleteAfterCheckpoint() throws IOException {
        Path dir = temp.newFolder().toPath();
        RowMemoryEngine e = openHot(dir, "both", null);
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
            e.checkpoint(); // 行入冷区 + AOF 截断
            e.delete("users", new PK(ByteUtil.longToBytes(3)));
        } finally {
            e.close();
        }
        RowMemoryEngine e2 = openHot(dir, "both", null);
        try {
            assertNull("删除的行不可见", e2.get("users", new PK(ByteUtil.longToBytes(3))));
            assertEquals(4, e2.rowCount("users"));
        } finally {
            e2.close();
        }
    }

    /** 8. DELETE before checkpoint：未 checkpoint 即崩溃 → AOF 重放路由 hot.remove + cold.remove。 */
    @Test
    public void testDeleteBeforeCheckpointReplay() throws IOException {
        Path dir = temp.newFolder().toPath();
        RowMemoryEngine e = openHot(dir, "both", null);
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
            e.delete("users", new PK(ByteUtil.longToBytes(3)));
            e.simulateCrash(); // 不 checkpoint，AOF 保留
        } finally {
            e.close();
        }
        RowMemoryEngine e2 = openHot(dir, "both", null);
        try {
            assertNull(e2.get("users", new PK(ByteUtil.longToBytes(3))));
            assertEquals(4, e2.rowCount("users"));
        } finally {
            e2.close();
        }
    }

    /** 9. 写后重启一致：写→重启→update→重启→rowCount/get 正确。 */
    @Test
    public void testWriteRestartUpdateRestart() throws IOException {
        Path dir = temp.newFolder().toPath();
        RowMemoryEngine e = openHot(dir, "both", null);
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
        } finally {
            e.close();
        }
        RowMemoryEngine e2 = openHot(dir, "both", null);
        try {
            assertEquals(5, e2.rowCount("users"));
            e2.update("users", new PK(ByteUtil.longToBytes(3)), user(3, "u3x", 99));
        } finally {
            e2.close();
        }
        RowMemoryEngine e3 = openHot(dir, "both", null);
        try {
            assertEquals(5, e3.rowCount("users"));
            assertUser(e3, 3, "u3x", 99);
        } finally {
            e3.close();
        }
    }

    /** 10. 未 checkpoint 崩溃收敛：AOF 全量重放（watermark=0），50 行全在。 */
    @Test
    public void testCrashBeforeCheckpointConverges() throws IOException {
        Path dir = temp.newFolder().toPath();
        RowMemoryEngine e = openHot(dir, "both", null);
        try {
            e.createTable(users());
            insertUsers(e, 1, 50);
            e.simulateCrash();
        } finally {
            e.close();
        }
        RowMemoryEngine e2 = openHot(dir, "both", null);
        try {
            assertEquals(50, e2.rowCount("users"));
            assertUser(e2, 50, "u50", 0);
        } finally {
            e2.close();
        }
    }

    /** 11. checkpoint 基 + tail：checkpoint 后写 20 → 崩溃 → 重启全部行（水位剪枝）。 */
    @Test
    public void testCheckpointBasePlusTail() throws IOException {
        Path dir = temp.newFolder().toPath();
        RowMemoryEngine e = openHot(dir, "both", null);
        try {
            e.createTable(users());
            insertUsers(e, 1, 100);
            e.checkpoint();
            insertUsers(e, 101, 120);
            e.simulateCrash();
        } finally {
            e.close();
        }
        RowMemoryEngine e2 = openHot(dir, "both", null);
        try {
            assertEquals(120, e2.rowCount("users"));
            assertUser(e2, 1, "u1", 1);
            assertUser(e2, 120, "u120", 20);
        } finally {
            e2.close();
        }
    }

    /** 12. checkpoint 截断 AOF。 */
    @Test
    public void testCheckpointTruncatesAof() throws IOException {
        Path dir = temp.newFolder().toPath();
        RowMemoryEngine e = openHot(dir, "both", null);
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
            e.checkpoint();
            assertTrue("checkpoint 后 AOF 已截断", aofEmpty(dir, "users"));
        } finally {
            e.close();
        }
    }

    /** 13. close 即 checkpoint：写行不显式 checkpoint → close 后 AOF 截断、重启首访问行全在。 */
    @Test
    public void testCloseIsCheckpoint() throws IOException {
        Path dir = temp.newFolder().toPath();
        RowMemoryEngine e = openHot(dir, "both", null);
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
        } finally {
            e.close(); // 无显式 checkpoint
        }
        assertTrue("close 后 AOF 已截断", aofEmpty(dir, "users"));
        RowMemoryEngine e2 = openHot(dir, "both", null);
        try {
            assertEquals(5, e2.rowCount("users"));
            assertUser(e2, 5, "u5", 5);
        } finally {
            e2.close();
        }
    }

    /** 14. rename：大表 rename → 重启 → 新表名 rowCount 正确（冷区文件移动）。 */
    @Test
    public void testRenameMovesColdFile() throws IOException {
        Path dir = temp.newFolder().toPath();
        RowMemoryEngine e = openHot(dir, "both", null);
        try {
            e.createTable(users());
            insertUsers(e, 1, 100);
            e.renameTable("users", "users2");
            assertTrue("新表冷区文件存在", Files.exists(coldFile(dir, "users2")));
            assertFalse("旧表冷区文件已删", Files.exists(coldFile(dir, "users")));
        } finally {
            e.close();
        }
        RowMemoryEngine e2 = openHot(dir, "both", null);
        try {
            assertNotNull("新表 schema 存在", e2.schema("users2"));
            assertNull("旧表 schema 消失", e2.schema("users"));
            assertEquals("新表 rowCount 正确", 100, e2.rowCount("users2"));
        } finally {
            e2.close();
        }
    }

    /** 15. snapshot 模式忽略 AOF：未 checkpoint 的变更崩溃后丢失，只见 checkpoint 前数据。 */
    @Test
    public void testSnapshotModeIgnoresAof() throws IOException {
        Path dir = temp.newFolder().toPath();
        RowMemoryEngine e = openHot(dir, "snapshot", null);
        try {
            e.createTable(users());
            insertUsers(e, 1, 5);
            e.checkpoint(); // 冷区 5 行
            insertUsers(e, 6, 8); // 未 checkpoint 变更
            e.simulateCrash();
        } finally {
            e.close();
        }
        RowMemoryEngine e2 = openHot(dir, "snapshot", null);
        try {
            assertEquals("snapshot 崩溃只见 checkpoint 前数据", 5, e2.rowCount("users"));
        } finally {
            e2.close();
        }
    }
}
