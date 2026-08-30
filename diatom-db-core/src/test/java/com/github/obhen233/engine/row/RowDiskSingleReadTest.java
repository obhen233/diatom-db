package com.github.obhen233.engine.row;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.storage.wal.WalReader;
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

/**
 * #21 D1：row_disk 恢复**单遍读 WAL**——水位构造与恢复重放共用同一次 {@link WalReader#readAll}，
 * 不再读两遍磁盘。通过 {@link WalReader#readAllCalls} 计数验证：恢复（含全量/检查点两路径）只触发一次扫描。
 */
public class RowDiskSingleReadTest {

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

    private static RowDiskEngine open(Path dir) throws IOException {
        RowDiskEngine e = (RowDiskEngine) RowDiskEngine.factory().create();
        e.open(EngineContext.of(dir));
        return e;
    }

    private static void seed(RowDiskEngine e) throws IOException {
        e.createTable(users());
        for (long i = 1; i <= 50; i++) {
            e.insert("users", user(i, "u" + i, (int) i));
        }
    }

    /** 全量恢复（无检查点）：WAL 只读一遍。 */
    @Test
    public void testScratchRecoverySingleRead() throws IOException {
        Path dir = temp.newFolder("scratch").toPath();
        RowDiskEngine e = open(dir);
        try {
            seed(e);
        } finally {
            e.close();
        }
        WalReader.readAllCalls.set(0);
        RowDiskEngine e2 = open(dir);
        try {
            assertEquals("全量恢复必须只读一遍 WAL", 1, WalReader.readAllCalls.get());
            assertEquals(50, e2.rowCount("users"));
        } finally {
            e2.close();
        }
    }

    /** 检查点信任路径（截断后 WAL）：tail 增量恢复也只读一遍。 */
    @Test
    public void testCheckpointRecoverySingleRead() throws IOException {
        Path dir = temp.newFolder("ckpt").toPath();
        RowDiskEngine e = open(dir);
        try {
            seed(e);
            e.checkpoint(); // 截断 WAL，写入 checkpoint
        } finally {
            e.close();
        }
        WalReader.readAllCalls.set(0);
        RowDiskEngine e2 = open(dir);
        try {
            assertEquals("检查点恢复必须只读一遍 WAL", 1, WalReader.readAllCalls.get());
            assertEquals(50, e2.rowCount("users"));
        } finally {
            e2.close();
        }
    }
}
