package com.github.obhen233.sync;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.row.RowDiskEngine;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * P30 M1 全量迁移：row_disk → H2，分批 + 断点续传 + 迁移结束写水位。
 */
public class FullMigratorTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static final AtomicInteger SEQ = new AtomicInteger();

    private static String h2Url() {
        return "jdbc:h2:mem:fm" + SEQ.incrementAndGet() + ";MODE=MySQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1";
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

    private static RowDiskEngine rowDisk(Path dir) throws IOException {
        RowDiskEngine e = (RowDiskEngine) RowDiskEngine.factory().create();
        e.open(EngineContext.of(dir));
        return e;
    }

    private static List<Object[]> query(String url, String sql) throws SQLException {
        List<Object[]> rows = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(url);
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                Object[] r = new Object[n];
                for (int i = 1; i <= n; i++) {
                    r[i - 1] = rs.getObject(i);
                }
                rows.add(r);
            }
        }
        return rows;
    }

    private static long count(String url, String table) {
        try (Connection c = DriverManager.getConnection(url);
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rs.next();
            return rs.getLong(1);
        } catch (SQLException e) {
            return 0;
        }
    }

    @Test
    public void testFullMigrationToH2() throws Exception {
        Path dir = temp.newFolder("fm").toPath();
        RowDiskEngine e = rowDisk(dir);
        String url = h2Url();
        SyncTarget target = SyncTarget.builder().targetUrl(url).targetId("fm1").build();
        try {
            e.createTable(users());
            e.insert("users", user(1, "alice", 30));
            e.insert("users", user(2, "bob", 40));
            try (FullMigrator m = new FullMigrator(e, target, dir)) {
                FullMigrator.FullStats s = m.migrateAll();
                assertEquals(2, s.rowsCopied);
                assertEquals(1, s.tablesDone);
                assertTrue("迁移结束写水位", s.watermark > 0);
            }
            List<Object[]> rows = query(url, "SELECT id, name, age FROM users ORDER BY id");
            assertEquals(2, rows.size());
            assertEquals(1L, rows.get(0)[0]);
            assertEquals("alice", rows.get(0)[1]);
            assertEquals(30, rows.get(0)[2]);
            assertEquals(2L, rows.get(1)[0]);
        } finally {
            e.close();
        }
    }

    @Test
    public void testMultiTableMigration() throws Exception {
        Path dir = temp.newFolder("fm2").toPath();
        RowDiskEngine e = rowDisk(dir);
        String url = h2Url();
        SyncTarget target = SyncTarget.builder().targetUrl(url).targetId("fm2").build();
        try {
            e.createTable(users());
            e.createTable(new Schema("orders", Arrays.asList(
                    new Schema.Column("oid", DataType.BIGINT, false),
                    new Schema.Column("amount", DataType.DOUBLE, false)), 0));
            e.insert("users", user(1, "a", 20));
            Row o = new Row(new PK(ByteUtil.longToBytes(1)), 2);
            o.set(0, ByteUtil.longToBytes(1));
            o.set(1, java.nio.ByteBuffer.allocate(8).order(ByteUtil.DEFAULT_ORDER)
                    .putDouble(0.99).array());
            e.insert("orders", o);
            try (FullMigrator m = new FullMigrator(e, target, dir)) {
                FullMigrator.FullStats s = m.migrateAll();
                assertEquals(2, s.tablesDone);
                assertEquals(2, s.rowsCopied);
            }
            assertEquals(1L, count(url, "users"));
            assertEquals(1L, count(url, "orders"));
        } finally {
            e.close();
        }
    }

    @Test
    public void testResumeSkipsCompletedTables() throws Exception {
        Path dir = temp.newFolder("fm3").toPath();
        RowDiskEngine e = rowDisk(dir);
        String url = h2Url();
        SyncTarget target = SyncTarget.builder().targetUrl(url).targetId("fm3").build();
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 20));
            e.insert("users", user(2, "b", 30));
            try (FullMigrator m = new FullMigrator(e, target, dir)) {
                m.migrateAll();
            }
            // 重启续跑：已完成表跳过，重推幂等
            try (FullMigrator m = new FullMigrator(e, target, dir)) {
                FullMigrator.FullStats s = m.migrateAll();
                assertEquals(1, s.skippedTables);
                assertEquals(0, s.rowsCopied);
            }
            assertEquals(2L, count(url, "users"));
        } finally {
            e.close();
        }
    }

    @Test
    public void testWatermarkWrittenAtEnd() throws Exception {
        Path dir = temp.newFolder("fm4").toPath();
        RowDiskEngine e = rowDisk(dir);
        String url = h2Url();
        SyncTarget target = SyncTarget.builder().targetUrl(url).targetId("fm4").build();
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 20));
            try (FullMigrator m = new FullMigrator(e, target, dir)) {
                m.migrateAll();
            }
            long wm = new SyncWatermark(dir, "fm4.wm").read();
            assertEquals("迁移结束水位 = binlog.position()", e.binlogManager().position(), wm);
            assertTrue("进度文件存在", Files.exists(dir.resolve("sync").resolve("fm4.progress")));
        } finally {
            e.close();
        }
    }
}
