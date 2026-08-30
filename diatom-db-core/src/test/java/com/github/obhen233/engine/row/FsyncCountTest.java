package com.github.obhen233.engine.row;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.storage.page.DatabaseFile;
import com.github.obhen233.storage.wal.WalWriter;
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
 * #24/#39：fsync 计数验证——自动提交 DML 的 WAL 落盘 + 页文件落盘分布。
 * <p>
 * 目标（#39 修复后）：批量插入的分裂页分配不再逐页 fsync 页文件头（延迟到 flush/checkpoint），
 * 每批插入的 fsync 仅剩 WAL commit 落盘；页文件 fsync 只在 flush/checkpoint/close 出现。
 */
public class FsyncCountTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static Schema users() {
        return new Schema("users", Arrays.asList(
                new Schema.Column("id", DataType.BIGINT, false),
                new Schema.Column("name", DataType.VARCHAR, false),
                new Schema.Column("age", DataType.INT, true)), 0);
    }

    private static Row user(long id) {
        Row r = new Row(new PK(ByteUtil.longToBytes(id)), 3);
        r.set(0, ByteUtil.longToBytes(id));
        r.set(1, ("user" + id).getBytes(StandardCharsets.UTF_8));
        r.set(2, ByteUtil.intToBytes((int) id));
        return r;
    }

    private static RowDiskEngine open(Path dir) throws IOException {
        RowDiskEngine e = (RowDiskEngine) RowDiskEngine.factory().create();
        e.open(EngineContext.of(dir));
        return e;
    }

    /** 批量插入（每行独立事务，等价 SQL 自动提交）只触发 WAL fsync，页文件 fsync 不随插入增长。 */
    @Test
    public void testBulkInsertFsyncsAreWalOnly() throws IOException {
        Path dir = temp.newFolder("fsync").toPath();
        RowDiskEngine e = open(dir);
        long pages;
        try {
            e.createTable(users());
            // 预热：文件已增长、树结构就绪后，批量插入触发大量分裂（页分配）
            WalWriter.forceCalls.set(0);
            DatabaseFile.fsyncCalls.set(0);
            int n = 200;
            for (long i = 1; i <= n; i++) {
                e.begin();
                e.insert("users", user(i));
                e.commit();
            }
            long wal = WalWriter.forceCalls.get();
            pages = DatabaseFile.fsyncCalls.get();
            System.out.println("WAL fsyncs=" + wal + ", page-file fsyncs=" + pages
                    + " over " + n + " auto-commit inserts");
            assertEquals("每行事务仅一次 WAL commit 落盘", n, wal);
            // #39：页文件 fsync 不随批量插入的分裂逐页出现（延迟到 flush/checkpoint）
            assertEquals("page-file fsync must not grow per split", 0, pages);
        } finally {
            e.close();
        }
        assertTrue("clean close must flush page file at least once (durability)",
                DatabaseFile.fsyncCalls.get() - pages >= 1);
    }
}
