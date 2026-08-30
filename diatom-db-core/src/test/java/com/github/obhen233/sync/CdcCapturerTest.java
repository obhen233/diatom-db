package com.github.obhen233.sync;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.engine.Cursor;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.column.ColumnDiskEngine;
import com.github.obhen233.engine.row.RowDiskEngine;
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
 * P18-A CDC 守护线程：后台固定间隔自动把行存变更投递到列存目标（轮询收敛）。
 */
public class CdcCapturerTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static RowDiskEngine rowDisk(Path dir) throws IOException {
        RowDiskEngine e = (RowDiskEngine) RowDiskEngine.factory().create();
        e.open(EngineContext.of(dir));
        return e;
    }

    private static ColumnDiskEngine colDisk(Path dir) throws IOException {
        ColumnDiskEngine e = (ColumnDiskEngine) ColumnDiskEngine.factory().create();
        e.open(EngineContext.of(dir));
        return e;
    }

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

    private static long count(ColumnDiskEngine e, String table) {
        if (e.schema(table) == null) {
            return 0;
        }
        long n = 0;
        try (Cursor c = e.scan(table, null)) {
            while (c.next()) {
                n++;
            }
        }
        return n;
    }

    /** daemon 收敛目标表：写入源后轮询目标行数达到期望值。 */
    @Test
    public void testDaemonConverges() throws Exception {
        Path src = temp.newFolder("src").toPath();
        Path tgt = temp.newFolder("tgt").toPath();
        RowDiskEngine source = rowDisk(src);
        ColumnDiskEngine target = colDisk(tgt);
        CdcCapturer capturer = null;
        try {
            source.createTable(users());
            try (CdcSync sync = new CdcSync(source, target, src)) {
                capturer = new CdcCapturer(sync, 10);
                capturer.start();
                assertTrue(capturer.isRunning());

                source.insert("users", user(1, "alice", 30));
                source.insert("users", user(2, "bob", 40));

                // 轮询等待守护收敛（最多 5s）
                long deadline = System.currentTimeMillis() + 5000;
                while (count(target, "users") < 2 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20);
                }
                assertEquals("守护自动同步全部行", 2, count(target, "users"));

                // 继续写，守护继续收敛
                source.insert("users", user(3, "carol", 50));
                deadline = System.currentTimeMillis() + 5000;
                while (count(target, "users") < 3 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20);
                }
                assertEquals(3, count(target, "users"));
            } finally {
                if (capturer != null) {
                    capturer.stop();
                }
            }
        } finally {
            source.close();
            target.close();
        }
    }
}
