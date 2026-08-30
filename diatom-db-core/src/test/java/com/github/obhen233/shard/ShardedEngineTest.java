package com.github.obhen233.shard;

import com.github.obhen233.backup.BinlogEntry;
import com.github.obhen233.common.Config;
import com.github.obhen233.engine.Cursor;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.SequenceData;
import com.github.obhen233.engine.SequenceStore;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * P18-B 分片引擎测试：createShardedTable、按主键哈希路由（get/scan/rowCount）、非分片表→分片 0、
 * drop/truncate、重开持久化、catalog 重载、SequenceStore、统一 binlog（每逻辑变更一条）。
 */
public class ShardedEngineTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static final int SHARDS = 4;

    private static Schema orders() {
        return new Schema("orders", Arrays.asList(
                new Schema.Column("id", DataType.BIGINT, false),
                new Schema.Column("name", DataType.VARCHAR, true)), 0);
    }

    private static Row order(long id, String name) {
        Row r = new Row(new PK(com.github.obhen233.common.ByteUtil.longToBytes(id)), 2);
        r.set(0, com.github.obhen233.common.ByteUtil.longToBytes(id));
        r.set(1, name == null ? null : name.getBytes(StandardCharsets.UTF_8));
        return r;
    }

    private static PK pk(long id) {
        return new PK(com.github.obhen233.common.ByteUtil.longToBytes(id));
    }

    private static ShardedEngine open(Path dir) throws IOException {
        Config cfg = new Config();
        cfg.set(ShardedEngine.KEY_DEFAULT_SHARD_COUNT, SHARDS);
        return ShardedEngine.create(new EngineContext.Builder().dbPath(dir).config(cfg).build());
    }

    /** 分片表建表：全分片 schema 可见、catalog 登记、统一 binlog 恰一条 CREATE_TABLE。 */
    @Test
    public void testCreateShardedTable() throws IOException {
        Path dir = temp.newFolder("create").toPath();
        ShardedEngine e = open(dir);
        try {
            e.createShardedTable(orders(), "id", SHARDS);
            assertEquals(SHARDS, e.shardCount());
            assertEquals(4, e.shardCount());
            assertNotNull(e.schema("orders"));
            assertTrue(e.catalog().isSharded("orders"));
            ShardTableDef def = e.catalog().get("orders");
            assertNotNull(def);
            assertEquals("id", def.shardKey());
            assertEquals(SHARDS, def.count());
            // 统一 binlog：1 条 CREATE_TABLE
            assertEquals(1, e.binlogManager().readAll().size());
            assertEquals(BinlogEntry.Type.CREATE_TABLE, e.binlogManager().readAll().get(0).type());
        } finally {
            e.close();
        }
    }

    /** 按主键哈希路由：行落在预期分片，get/scan/rowCount 跨分片透明。 */
    @Test
    public void testRoutingGetScanRowCount() throws IOException {
        Path dir = temp.newFolder("route").toPath();
        ShardedEngine e = open(dir);
        try {
            e.createShardedTable(orders(), "id", SHARDS);
            List<Long> ids = Arrays.asList(1L, 2L, 3L, 4L, 10L, 20L, 100L, 200L);
            for (long id : ids) {
                e.insert("orders", order(id, "o" + id));
            }
            // 路由精确性：行恰在 ShardRouter 计算的分片
            for (long id : ids) {
                int s = ShardRouter.shardOf(pk(id).bytes(), SHARDS);
                assertNotNull("id=" + id + " should be on shard " + s, e.shards().get(s).get("orders", pk(id)));
                for (int k = 0; k < SHARDS; k++) {
                    if (k != s) {
                        assertNull("id=" + id + " should NOT be on shard " + k, e.shards().get(k).get("orders", pk(id)));
                    }
                }
            }
            // 跨分片读
            for (long id : ids) {
                assertNotNull(e.get("orders", pk(id)));
            }
            assertEquals(8, e.rowCount("orders"));
            // scan 全部
            int scanned = 0;
            try (Cursor c = e.scan("orders", null)) {
                while (c.next()) {
                    scanned++;
                }
            }
            assertEquals(8, scanned);
        } finally {
            e.close();
        }
    }

    /** 非分片表（普通 CREATE TABLE）路由到分片 0。 */
    @Test
    public void testNonShardedTableGoesToShard0() throws IOException {
        Path dir = temp.newFolder("plain").toPath();
        ShardedEngine e = open(dir);
        try {
            e.createTable(orders());
            assertFalse(e.catalog().isSharded("orders"));
            e.insert("orders", order(7, "plain"));
            assertNotNull(e.get("orders", pk(7)));
            assertEquals(1, e.rowCount("orders"));
            // 数据在分片 0
            assertNotNull(e.shards().get(0).get("orders", pk(7)));
            assertEquals(0, e.shards().get(1).rowCount("orders"));
        } finally {
            e.close();
        }
    }

    /** drop/truncate 全分片生效 + 统一 binlog 各一条。 */
    @Test
    public void testDropAndTruncate() throws IOException {
        Path dir = temp.newFolder("drop").toPath();
        ShardedEngine e = open(dir);
        try {
            e.createShardedTable(orders(), "id", SHARDS);
            e.insert("orders", order(1, "a"));
            e.insert("orders", order(2, "b"));

            e.truncate("orders");
            assertEquals(0, e.rowCount("orders"));
            assertNull(e.get("orders", pk(1)));
            for (StorageEngine s : e.shards()) {
                assertEquals(0, s.rowCount("orders"));
            }

            e.insert("orders", order(3, "c"));
            e.dropTable("orders");
            assertNull(e.schema("orders"));
            assertFalse(e.catalog().isSharded("orders"));
            assertEquals(0, e.rowCount("orders"));
            for (StorageEngine s : e.shards()) {
                assertNull(s.schema("orders"));
            }
        } finally {
            e.close();
        }
    }

    /** 重开持久化：分片表 + 数据 + catalog 全部恢复。 */
    @Test
    public void testReopenPersistsShardedData() throws IOException {
        Path dir = temp.newFolder("reopen").toPath();
        ShardedEngine e = open(dir);
        e.createShardedTable(orders(), "id", SHARDS);
        for (long id = 1; id <= 20; id++) {
            e.insert("orders", order(id, "o" + id));
        }
        e.close();

        ShardedEngine e2 = open(dir);
        try {
            assertTrue(e2.catalog().isSharded("orders"));
            assertEquals(SHARDS, e2.catalog().get("orders").count());
            assertEquals(20, e2.rowCount("orders"));
            for (long id = 1; id <= 20; id++) {
                Row r = e2.get("orders", pk(id));
                assertNotNull("id=" + id + " should survive reopen", r);
            }
        } finally {
            e2.close();
        }
    }

    /** catalog 重载：重新 load 后定义完整。 */
    @Test
    public void testCatalogReload() throws IOException {
        Path dir = temp.newFolder("cat").toPath();
        ShardedEngine e = open(dir);
        e.createShardedTable(orders(), "id", SHARDS);
        e.close();

        ShardCatalog c = ShardCatalog.load(dir);
        assertTrue(c.isSharded("orders"));
        ShardTableDef def = c.get("orders");
        assertEquals("id", def.shardKey());
        assertEquals(SHARDS, def.count());
        assertEquals(1, c.all().size());
    }

    /** SequenceStore：load/persist/remove 经独立 sequences.bin 往返。 */
    @Test
    public void testSequenceStore() throws IOException {
        Path dir = temp.newFolder("seq").toPath();
        ShardedEngine e = open(dir);
        try {
            SequenceStore store = e;
            assertTrue(store.loadSequences().isEmpty());
            SequenceData d = new SequenceData("seq_orders", 1, 1, 1, Long.MAX_VALUE, false, 101, false, null);
            store.persistSequence(d);
            Map<String, SequenceData> loaded = store.loadSequences();
            assertEquals(1, loaded.size());
            assertEquals(101, loaded.get("seq_orders").current());
            store.removeSequence("seq_orders");
            assertTrue(store.loadSequences().isEmpty());
        } finally {
            e.close();
        }
    }

    /** 统一 binlog：每个逻辑 DML/DDL 恰好一条（无 N 份 DDL 破坏重放）。 */
    @Test
    public void testUnifiedBinlogOneEntryPerLogicalChange() throws IOException {
        Path dir = temp.newFolder("binlog").toPath();
        ShardedEngine e = open(dir);
        try {
            e.createShardedTable(orders(), "id", SHARDS);            // 1
            e.insert("orders", order(1, "a"));                       // 2
            e.insert("orders", order(2, "b"));                       // 3
            e.update("orders", pk(1), order(1, "a2"));               // 4
            e.delete("orders", pk(2));                               // 5
            List<BinlogEntry> all = e.binlogManager().readAll();
            assertEquals(5, all.size());
            assertEquals(BinlogEntry.Type.CREATE_TABLE, all.get(0).type());
            assertEquals(BinlogEntry.Type.INSERT, all.get(1).type());
            assertEquals(BinlogEntry.Type.INSERT, all.get(2).type());
            assertEquals(BinlogEntry.Type.UPDATE, all.get(3).type());
            assertEquals(BinlogEntry.Type.DELETE, all.get(4).type());
        } finally {
            e.close();
        }
    }

    /** 分片子引擎布局：dbPath/shard<k>/ 物理分片目录存在。 */
    @Test
    public void testShardDirectoryLayout() throws IOException {
        Path dir = temp.newFolder("layout").toPath();
        ShardedEngine e = open(dir);
        try {
            assertEquals(4, e.shards().size());
            for (int i = 0; i < SHARDS; i++) {
                assertTrue("shard dir shard" + i + " missing",
                        java.nio.file.Files.isDirectory(dir.resolve("shard" + i)));
            }
        } finally {
            e.close();
        }
    }
}
