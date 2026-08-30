package com.github.obhen233.engine.row;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Snapshot 单测：保存/加载 round-trip、snapshotLsn 水位记录、临时文件清理、无快照返回 null。
 */
public class SnapshotTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static Schema schema(String table) {
        return new Schema(table, Arrays.asList(
                new Schema.Column("id", DataType.BIGINT, false),
                new Schema.Column("name", DataType.VARCHAR, true)), 0);
    }

    private static Row row(long id, String name) {
        Row r = new Row(new PK(ByteUtil.longToBytes(id)), 2);
        r.set(0, ByteUtil.longToBytes(id));
        r.set(1, name == null ? null : name.getBytes());
        return r;
    }

    @Test
    public void testSaveAndLoadRoundTrip() throws IOException {
        Path dir = temp.newFolder("db").toPath();
        Map<String, TableState> tables = new HashMap<>();
        TableState users = new TableState(schema("users"));
        users.rows.put(new PK(ByteUtil.longToBytes(1L)), row(1L, "alice"));
        users.rows.put(new PK(ByteUtil.longToBytes(2L)), row(2L, null));
        tables.put("users", users);

        Snapshot.save(dir, tables, 12345L);

        // 快照存在、临时文件已清理
        assertTrue(Files.exists(Snapshot.snapshotFile(dir)));
        assertTrue(Files.exists(Snapshot.snapshotFile(dir, "users")));
        assertFalse(Files.exists(Snapshot.tmpFile(dir, "users")));

        Snapshot.Data data = Snapshot.load(dir);
        assertEquals(12345L, data.snapshotLsn); // P22：第三参数语义改为 LSN 水位
        assertEquals(0L, data.aofOffset);       // aofOffset 为 P4 遗留，恒 0
        assertEquals(1, data.tables.size());
        TableState loaded = data.tables.get("users");
        assertEquals("users", loaded.schema.tableName());
        assertEquals(2, loaded.rows.size());
        assertArrayEquals("alice".getBytes(), loaded.rows.get(new PK(ByteUtil.longToBytes(1L))).get(1));
        assertNull(loaded.rows.get(new PK(ByteUtil.longToBytes(2L))).get(1));
    }

    @Test
    public void testMultipleTables() throws IOException {
        Path dir = temp.newFolder("db").toPath();
        Map<String, TableState> tables = new HashMap<>();
        tables.put("a", new TableState(schema("a")));
        tables.put("b", new TableState(schema("b")));
        TableState b = tables.get("b");
        b.rows.put(new PK(ByteUtil.longToBytes(5L)), row(5L, "x"));

        Snapshot.save(dir, tables, 0);
        Snapshot.Data data = Snapshot.load(dir);
        assertEquals(2, data.tables.size());
        assertEquals(1, data.tables.get("b").rows.size());
    }

    @Test
    public void testNoSnapshotReturnsNull() throws IOException {
        Path dir = temp.newFolder("empty").toPath();
        assertNull(Snapshot.load(dir));
    }

    @Test
    public void testInvalidMagicReturnsNull() throws IOException {
        Path dir = temp.newFolder("bad").toPath();
        Files.createDirectories(Snapshot.snapshotDir(dir));
        Files.write(Snapshot.snapshotFile(dir, "users"), new byte[]{1, 2, 3, 4});
        assertNull(Snapshot.load(dir));
    }
}
