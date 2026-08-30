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
 * P30 M2 增量同步：row_disk binlog → H2。
 * OLTP upsert 去重 / BI append 幂等 / 重启水位续传 / 重推幂等 / 多目标隔离 / fan-in。
 */
public class SyncEngineTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static final AtomicInteger SEQ = new AtomicInteger();

    private static String h2Url() {
        return "jdbc:h2:mem:se" + SEQ.incrementAndGet() + ";MODE=MySQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1";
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

    private static PK pk(long id) {
        return new PK(ByteUtil.longToBytes(id));
    }

    private static RowDiskEngine rowDisk(Path dir) throws IOException {
        RowDiskEngine e = (RowDiskEngine) RowDiskEngine.factory().create();
        e.open(EngineContext.of(dir));
        return e;
    }

    /** 目标行数；目标无此表返回 0（尚未同步）。 */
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

    /** OLTP：INSERT/UPDATE/DELETE 同步最终状态，主键去重。 */
    @Test
    public void testOltpUpsertDedup() throws Exception {
        Path dir = temp.newFolder("se").toPath();
        RowDiskEngine e = rowDisk(dir);
        String url = h2Url();
        SyncTarget target = SyncTarget.builder()
                .targetUrl(url).targetId("se1").mode(SyncTarget.Mode.OLTP).build();
        try {
            e.createTable(users());
            e.insert("users", user(1, "alice", 30));
            e.insert("users", user(2, "bob", 40));
            try (SyncEngine s = new SyncEngine(e, target, dir)) {
                SyncEngine.SyncStats st = s.syncOnce();
                assertTrue("含 CREATE_TABLE + 2 INSERT", st.entriesRead >= 3);
                assertEquals(2, count(url, "users"));

                // update + delete → 目标收敛到最终状态
                e.update("users", pk(1), user(1, "alice", 31));
                e.delete("users", pk(2));
                s.syncOnce();
            }
            assertEquals(1, count(url, "users"));
            List<Object[]> rows = query(url, "SELECT id, name, age FROM users");
            assertEquals(1L, rows.get(0)[0]);
            assertEquals("alice", rows.get(0)[1]);
            assertEquals(31, rows.get(0)[2]);
        } finally {
            e.close();
        }
    }

    /** 重启水位续传：无新变更 no-op；新变更续推。 */
    @Test
    public void testRestartResume() throws Exception {
        Path dir = temp.newFolder("se").toPath();
        RowDiskEngine e = rowDisk(dir);
        String url = h2Url();
        SyncTarget target = SyncTarget.builder()
                .targetUrl(url).targetId("se2").mode(SyncTarget.Mode.OLTP).build();
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 20));
            e.insert("users", user(2, "b", 30));
            try (SyncEngine s1 = new SyncEngine(e, target, dir)) {
                s1.syncOnce();
            }
            assertEquals(2, count(url, "users"));

            // 重启：水位续传
            try (SyncEngine s2 = new SyncEngine(e, target, dir)) {
                assertEquals("水位 = 已落盘位点", e.binlogManager().durablePosition(), s2.watermark());
                assertEquals("无新变更 no-op", 0, s2.syncOnce().entriesRead);

                // 续推新变更
                e.insert("users", user(3, "c", 50));
                SyncEngine.SyncStats st = s2.syncOnce();
                assertTrue(st.entriesRead >= 1);
            }
            assertEquals(3, count(url, "users"));
        } finally {
            e.close();
        }
    }

    /** 重推幂等：重复推送不脏（at-least-once 收敛）。 */
    @Test
    public void testRePushIdempotent() throws Exception {
        Path dir = temp.newFolder("se").toPath();
        RowDiskEngine e = rowDisk(dir);
        String url = h2Url();
        SyncTarget target = SyncTarget.builder()
                .targetUrl(url).targetId("se3").mode(SyncTarget.Mode.OLTP).build();
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 20));
            try (SyncEngine s1 = new SyncEngine(e, target, dir)) {
                s1.syncOnce();
            }
            // 新实例重推（同一目标、同一水位）→ 无新记录
            try (SyncEngine s2 = new SyncEngine(e, target, dir)) {
                assertEquals(0, s2.syncOnce().entriesRead);
            }
            assertEquals("无重复", 1, count(url, "users"));
        } finally {
            e.close();
        }
    }

    /** BI：UPDATE 按 INSERT 追加、DELETE 跳过（append-only），INSERT IGNORE 主键幂等。 */
    @Test
    public void testBiAppendIdempotent() throws Exception {
        Path dir = temp.newFolder("se").toPath();
        RowDiskEngine e = rowDisk(dir);
        String url = h2Url();
        SyncTarget target = SyncTarget.builder()
                .targetUrl(url).targetId("se4").mode(SyncTarget.Mode.BI).build();
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 20));
            e.update("users", pk(1), user(1, "a", 21)); // BI：按 INSERT 追加（同 PK 被 IGNORE）
            e.delete("users", pk(1));                   // BI：DELETE 跳过
            try (SyncEngine s = new SyncEngine(e, target, dir)) {
                s.syncOnce();
            }
            assertEquals("同 PK INSERT IGNORE 收敛为 1 行", 1, count(url, "users"));
            assertEquals("保留首条 INSERT 值", 20, query(url, "SELECT age FROM users").get(0)[0]);
        } finally {
            e.close();
        }
    }

    /** 多目标隔离：各目标独立水位/独立消费。 */
    @Test
    public void testMultiTargetIsolation() throws Exception {
        Path dir = temp.newFolder("se").toPath();
        RowDiskEngine e = rowDisk(dir);
        String urlA = h2Url();
        String urlB = h2Url();
        SyncTarget tA = SyncTarget.builder()
                .targetUrl(urlA).targetId("mA").mode(SyncTarget.Mode.OLTP).build();
        SyncTarget tB = SyncTarget.builder()
                .targetUrl(urlB).targetId("mB").mode(SyncTarget.Mode.OLTP).build();
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 20));
            try (SyncEngine sA = new SyncEngine(e, tA, dir)) {
                sA.syncOnce();
            }
            assertEquals("目标 A 已同步", 1, count(urlA, "users"));
            assertEquals("目标 B 尚未同步", 0, count(urlB, "users"));
            try (SyncEngine sB = new SyncEngine(e, tB, dir)) {
                sB.syncOnce();
            }
            assertEquals(1, count(urlB, "users"));
            // A 的重启 no-op（水位独立）
            try (SyncEngine sA2 = new SyncEngine(e, tA, dir)) {
                assertEquals(0, sA2.syncOnce().entriesRead);
            }
        } finally {
            e.close();
        }
    }

    /** fan-in：同表两终端各自 source_id，复合主键不冲突。 */
    @Test
    public void testFanInSourceId() throws Exception {
        Path dir = temp.newFolder("se").toPath();
        RowDiskEngine e = rowDisk(dir);
        String url = h2Url();
        SyncTarget tA = SyncTarget.builder()
                .targetUrl(url).targetId("tA").sourceId("source_id").mode(SyncTarget.Mode.OLTP).build();
        SyncTarget tB = SyncTarget.builder()
                .targetUrl(url).targetId("tB").sourceId("source_id").mode(SyncTarget.Mode.OLTP).build();
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 20));
            try (SyncEngine sA = new SyncEngine(e, tA, dir)) {
                sA.syncOnce();
            }
            try (SyncEngine sB = new SyncEngine(e, tB, dir)) {
                sB.syncOnce();
            }
            assertEquals("同 PK 不同 source_id 各存一行", 2, count(url, "users"));
            List<Object[]> rows = query(url, "SELECT source_id, id FROM users ORDER BY source_id");
            assertEquals(2, rows.size());
            assertEquals("tA", rows.get(0)[0]);
            assertEquals("tB", rows.get(1)[0]);
        } finally {
            e.close();
        }
    }
}
