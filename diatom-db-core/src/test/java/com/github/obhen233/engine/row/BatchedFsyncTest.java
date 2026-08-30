package com.github.obhen233.engine.row;

import com.github.obhen233.backup.BinlogManager;
import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.common.Config;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * P30 快吞：row_disk {@code ingest.fsync.count} 批 fsync —— 达阈值才 force WAL+binlog，
 * 默认 1（每 DML force，行为不变）。
 */
public class BatchedFsyncTest {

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

    private static RowDiskEngine openDisk(Path dir, int fsyncCount) throws IOException {
        Config cfg = new Config();
        cfg.set(RowDiskEngine.KEY_INGEST_FSYNC_COUNT, fsyncCount);
        RowDiskEngine e = (RowDiskEngine) RowDiskEngine.factory().create();
        e.open(new EngineContext.Builder().dbPath(dir).config(cfg).build());
        return e;
    }

    @Test
    public void testBatchForceAtThreshold() throws IOException {
        Path dir = temp.newFolder("bf").toPath();
        RowDiskEngine e = openDisk(dir, 3);
        try {
            e.createTable(users());
            BinlogManager b = e.binlogManager();
            long base = b.position();
            assertEquals("CREATE_TABLE 已 force", base, b.durablePosition());

            e.insert("users", user(1, "a", 1)); // pending 1
            assertTrue("未达阈值不 force", b.durablePosition() < b.position());
            e.insert("users", user(2, "b", 2)); // pending 2
            assertTrue("仍未达阈值", b.durablePosition() < b.position());
            e.insert("users", user(3, "c", 3)); // pending 3 → force
            assertEquals("达阈值 force WAL+binlog", b.position(), b.durablePosition());
        } finally {
            e.close();
        }
    }

    @Test
    public void testFlushForcesPending() throws IOException {
        Path dir = temp.newFolder("bf2").toPath();
        RowDiskEngine e = openDisk(dir, 5);
        try {
            e.createTable(users());
            BinlogManager b = e.binlogManager();
            e.insert("users", user(1, "a", 1));
            e.insert("users", user(2, "b", 2));
            assertTrue("未达阈值未 force", b.durablePosition() < b.position());
            e.flush();
            assertEquals("flush 强制落盘", b.position(), b.durablePosition());
        } finally {
            e.close();
        }
    }

    @Test
    public void testCloseForcesPending() throws IOException {
        Path dir = temp.newFolder("bf3").toPath();
        RowDiskEngine e = openDisk(dir, 5);
        e.createTable(users());
        e.insert("users", user(1, "a", 1));
        e.insert("users", user(2, "b", 2));
        e.close(); // close 强制落盘

        // 重开：WAL/binlog 均已落盘，数据完整
        RowDiskEngine e2 = (RowDiskEngine) RowDiskEngine.factory().create();
        e2.open(EngineContext.of(dir));
        try {
            assertEquals("重开后数据完整", 2, e2.rowCount("users"));
            BinlogManager b = e2.binlogManager();
            assertEquals("重开 durablePosition = position", b.position(), b.durablePosition());
        } finally {
            e2.close();
        }
    }

    @Test
    public void testDefaultFsyncCountOneForcesEachDml() throws IOException {
        Path dir = temp.newFolder("bf4").toPath();
        RowDiskEngine e = openDisk(dir, 1); // 默认 1
        try {
            e.createTable(users());
            BinlogManager b = e.binlogManager();
            long base = b.position();
            e.insert("users", user(1, "a", 1));
            assertEquals("默认每 DML force", b.position(), b.durablePosition());
            assertTrue("binlog 前移", b.position() > base);
        } finally {
            e.close();
        }
    }
}
