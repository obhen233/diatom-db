package com.github.obhen233.engine.row;

import com.github.obhen233.backup.BinlogEntry;
import com.github.obhen233.backup.BinlogManager;
import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.common.Config;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.PersistenceMode;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * P30 快吞/慢吐闭环：row_mem 启用 binlog（AOF/BOTH 持久化），DML/DDL 记录 + durablePosition。
 */
public class RowMemoryBinlogTest {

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

    private static StorageEngine openMem(Path dir) throws IOException {
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(dir)); // 默认 both → 建 binlog
        return e;
    }

    @Test
    public void testDmlDdlLogged() throws IOException {
        Path dir = temp.newFolder("rmb").toPath();
        StorageEngine e = openMem(dir);
        try {
            BinlogManager b = e.binlogManager();
            assertNotNull("row_mem 应启用 binlog", b);
            long p0 = b.position();
            e.createTable(users());
            e.insert("users", user(1, "a", 1));
            e.update("users", new PK(ByteUtil.longToBytes(1)), user(1, "a", 2));
            e.delete("users", new PK(ByteUtil.longToBytes(1)));

            List<BinlogEntry> all = b.readFrom(p0);
            assertEquals(4, all.size());
            assertEquals(BinlogEntry.Type.CREATE_TABLE, all.get(0).type());
            assertEquals(BinlogEntry.Type.INSERT, all.get(1).type());
            assertEquals(BinlogEntry.Type.UPDATE, all.get(2).type());
            assertEquals(BinlogEntry.Type.DELETE, all.get(3).type());
            // UPDATE 含前像、DELETE 含被删行（对齐 row_disk）
            assertNotNull("UPDATE undo 前像", all.get(2).undoValue());
            assertNotNull("DELETE undo 被删行", all.get(3).undoValue());
        } finally {
            e.close();
        }
    }

    @Test
    public void testDurablePositionOnFlush() throws IOException {
        Path dir = temp.newFolder("rmb2").toPath();
        StorageEngine e = openMem(dir);
        try {
            BinlogManager b = e.binlogManager();
            long p0 = b.position();
            e.createTable(users());
            e.insert("users", user(1, "a", 1));
            // 快吞：不逐条 force → durable < position
            assertTrue("未 force 前 durablePosition 不推进", b.durablePosition() < b.position());
            e.flush();
            assertEquals("flush 后 durablePosition 追平", b.position(), b.durablePosition());
        } finally {
            e.close();
        }
    }

    @Test
    public void testDurablePositionAfterCloseReopen() throws IOException {
        Path dir = temp.newFolder("rmb3").toPath();
        StorageEngine e = openMem(dir);
        e.createTable(users());
        e.insert("users", user(1, "a", 1));
        e.close();

        StorageEngine e2 = openMem(dir);
        try {
            BinlogManager b = e2.binlogManager();
            assertEquals("重开即文件内记录可读视为已落盘", b.position(), b.durablePosition());
        } finally {
            e2.close();
        }
    }

    @Test
    public void testNoneNoBinlog() throws IOException {
        Path dir = temp.newFolder("rmb4").toPath();
        Config cfg = new Config();
        cfg.set(PersistenceMode.KEY, "none");
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(new EngineContext.Builder().dbPath(dir).config(cfg).build());
        try {
            assertNull("NONE 纯内存不建 binlog（无磁盘工件）", e.binlogManager());
        } finally {
            e.close();
        }
    }
}
