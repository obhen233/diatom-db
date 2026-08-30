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

import static org.junit.Assert.assertEquals;

/**
 * P30 同步崩溃：水位推进前崩溃（已推送未记水位）→ 重启重推幂等不脏。
 */
public class SyncCrashTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static String url = "jdbc:h2:mem:crash;MODE=MySQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1";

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

    private static List<Object[]> query(String sql) throws SQLException {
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

    private static long count() {
        try (Connection c = DriverManager.getConnection(url);
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM users")) {
            rs.next();
            return rs.getLong(1);
        } catch (SQLException e) {
            return 0;
        }
    }

    /** 删除水位文件模拟「已推送但水位未落盘」→ 重启从 0 重推 → 幂等收敛无脏行。 */
    @Test
    public void testCrashBeforeWatermarkRePushIdempotent() throws Exception {
        Path dir = temp.newFolder("crash").toPath();
        RowDiskEngine e = rowDisk(dir);
        SyncTarget target = SyncTarget.builder()
                .targetUrl(url).targetId("cr").mode(SyncTarget.Mode.OLTP).build();
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 20));
            e.insert("users", user(2, "b", 30));
            try (SyncEngine s = new SyncEngine(e, target, dir)) {
                s.syncOnce();
            }
            // 模拟崩溃：应用成功但水位未落盘
            Files.delete(dir.resolve("sync").resolve("cr.wm"));
            // 重启：从 0 重读全部 binlog → 重推
            try (SyncEngine s2 = new SyncEngine(e, target, dir)) {
                SyncEngine.SyncStats st = s2.syncOnce();
                assertEquals("重推全部记录", 3, st.entriesRead);
            }
            // 幂等收敛：无重复、无脏行
            assertEquals("无重复插入", 2, count());
            List<Object[]> rows = query("SELECT id, name, age FROM users ORDER BY id");
            assertEquals(2, rows.size());
            assertEquals(1L, rows.get(0)[0]);
            assertEquals("a", rows.get(0)[1]);
            assertEquals(2L, rows.get(1)[0]);
        } finally {
            e.close();
        }
    }
}
