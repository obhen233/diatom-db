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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/**
 * P18-A CDC 行存→列存实时同步：初始同步 / 增量 / 水位续传 / 新表 / 空段 no-op /
 * 统计计数 / 双作业隔离。
 */
public class CdcSyncTest {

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

    private static Object ageOf(ColumnDiskEngine e, long id) {
        try (Cursor c = e.scan("users", null)) {
            while (c.next()) {
                Row r = c.row();
                if (r.pk().equals(new PK(ByteUtil.longToBytes(id)))) {
                    return ByteUtil.bytesToInt(r.get(2));
                }
            }
        }
        return null;
    }

    /** 初始同步：源已建表 + 有数据，首次 syncOnce 全部追平。 */
    @Test
    public void testInitialSyncCatchUp() throws Exception {
        Path src = temp.newFolder("src").toPath();
        Path tgt = temp.newFolder("tgt").toPath();
        RowDiskEngine source = rowDisk(src);
        ColumnDiskEngine target = colDisk(tgt);
        try {
            source.createTable(users());
            source.insert("users", user(1, "alice", 30));
            source.insert("users", user(2, "bob", 40));
            try (CdcSync sync = new CdcSync(source, target, src)) {
                CdcSync.CdcStats st = sync.syncOnce();
                assertEquals("初始含 CREATE_TABLE + 2 INSERT", 3, st.entriesRead);
                assertEquals(1, st.ddlApplied);
                assertEquals(2, st.dmlApplied);
            }
            assertEquals(2, count(target, "users"));
            assertEquals(30, ageOf(target, 1));
            assertEquals(40, ageOf(target, 2));
        } finally {
            source.close();
            target.close();
        }
    }

    /** 增量：初始同步后 insert/update/delete 续推，目标收敛最终状态。 */
    @Test
    public void testIncremental() throws Exception {
        Path src = temp.newFolder("src").toPath();
        Path tgt = temp.newFolder("tgt").toPath();
        RowDiskEngine source = rowDisk(src);
        ColumnDiskEngine target = colDisk(tgt);
        try {
            source.createTable(users());
            source.insert("users", user(1, "a", 20));
            try (CdcSync sync = new CdcSync(source, target, src)) {
                sync.syncOnce();

                source.insert("users", user(2, "b", 30));
                source.update("users", new PK(ByteUtil.longToBytes(1L)), user(1, "a", 21));
                source.delete("users", new PK(ByteUtil.longToBytes(2L)));
                CdcSync.CdcStats st = sync.syncOnce();
                assertEquals(3, st.entriesRead);
                assertEquals(3, st.dmlApplied);
            }
            assertEquals(1, count(target, "users"));
            assertEquals(21, ageOf(target, 1));
        } finally {
            source.close();
            target.close();
        }
    }

    /** 水位续传：同 dbPath 重开新 CdcSync，水位 = 已落盘位点，无新变更 no-op。 */
    @Test
    public void testWatermarkResume() throws Exception {
        Path src = temp.newFolder("src").toPath();
        Path tgt = temp.newFolder("tgt").toPath();
        RowDiskEngine source = rowDisk(src);
        ColumnDiskEngine target = colDisk(tgt);
        try {
            source.createTable(users());
            source.insert("users", user(1, "a", 20));
            try (CdcSync s1 = new CdcSync(source, target, src)) {
                s1.syncOnce();
            }
            assertEquals(1, count(target, "users"));

            // 重开：水位续传，无新变更 no-op
            try (CdcSync s2 = new CdcSync(source, target, src)) {
                assertEquals("水位 = 已落盘位点", source.binlogManager().durablePosition(), s2.watermark());
                assertEquals(0, s2.syncOnce().entriesRead);

                // 续推新变更
                source.insert("users", user(3, "c", 50));
                assertNotNull(s2.syncOnce());
            }
            assertEquals(2, count(target, "users"));
        } finally {
            source.close();
            target.close();
        }
    }

    /** 新表：初始同步后建新表 + 插入，续推后目标也有新表。 */
    @Test
    public void testNewTable() throws Exception {
        Path src = temp.newFolder("src").toPath();
        Path tgt = temp.newFolder("tgt").toPath();
        RowDiskEngine source = rowDisk(src);
        ColumnDiskEngine target = colDisk(tgt);
        try {
            source.createTable(users());
            source.insert("users", user(1, "a", 20));
            try (CdcSync sync = new CdcSync(source, target, src)) {
                sync.syncOnce();

                Schema orders = new Schema("orders", Arrays.asList(
                        new Schema.Column("oid", DataType.BIGINT, false),
                        new Schema.Column("uid", DataType.BIGINT, false)), 0);
                source.createTable(orders);
                Row o = new Row(new PK(ByteUtil.longToBytes(100L)), 2);
                o.set(0, ByteUtil.longToBytes(100L));
                o.set(1, ByteUtil.longToBytes(1L));
                source.insert("orders", o);

                sync.syncOnce();
            }
            assertEquals("users 表仍同步", 1, count(target, "users"));
            assertEquals("新表 orders 已同步", 1, count(target, "orders"));
        } finally {
            source.close();
            target.close();
        }
    }

    /** 空段 no-op：无新变更返回空统计（entriesRead=0、不推进 flush）。 */
    @Test
    public void testEmptyNoOp() throws Exception {
        Path src = temp.newFolder("src").toPath();
        Path tgt = temp.newFolder("tgt").toPath();
        RowDiskEngine source = rowDisk(src);
        ColumnDiskEngine target = colDisk(tgt);
        try {
            source.createTable(users());
            try (CdcSync sync = new CdcSync(source, target, src)) {
                sync.syncOnce();
                CdcSync.CdcStats st = sync.syncOnce();
                assertEquals(0, st.entriesRead);
                assertEquals(0, st.dmlApplied);
                assertEquals(0, st.ddlApplied);
            }
            assertEquals(0, count(target, "users"));
        } finally {
            source.close();
            target.close();
        }
    }

    /** 统计计数：ddl/dml/lastLsn 与批量读取一致。 */
    @Test
    public void testStats() throws Exception {
        Path src = temp.newFolder("src").toPath();
        Path tgt = temp.newFolder("tgt").toPath();
        RowDiskEngine source = rowDisk(src);
        ColumnDiskEngine target = colDisk(tgt);
        try {
            source.createTable(users());
            source.insert("users", user(1, "a", 20));
            source.insert("users", user(2, "b", 30));
            source.createTable(new Schema("t2", Arrays.asList(
                    new Schema.Column("k", DataType.INT, false)), 0));
            try (CdcSync sync = new CdcSync(source, target, src)) {
                CdcSync.CdcStats st = sync.syncOnce();
                assertEquals(2, st.ddlApplied);
                assertEquals(2, st.dmlApplied);
                assertEquals(source.binlogManager().durablePosition(), st.lastLsn);
            }
        } finally {
            source.close();
            target.close();
        }
    }

    /** 双作业隔离：同源两个独立水位（不同作业名），各推各的目标。 */
    @Test
    public void testJobIsolation() throws Exception {
        Path src = temp.newFolder("src").toPath();
        Path tgtA = temp.newFolder("tgtA").toPath();
        Path tgtB = temp.newFolder("tgtB").toPath();
        RowDiskEngine source = rowDisk(src);
        ColumnDiskEngine targetA = colDisk(tgtA);
        ColumnDiskEngine targetB = colDisk(tgtB);
        try {
            source.createTable(users());
            source.insert("users", user(1, "a", 20));
            try (CdcSync syncA = new CdcSync(source, targetA, src, "jobA")) {
                syncA.syncOnce();
            }
            // 作业 B 独立水位：尚未同步
            assertEquals(0, count(targetB, "users"));
            try (CdcSync syncB = new CdcSync(source, targetB, src, "jobB")) {
                assertEquals(0, syncB.watermark());
                syncB.syncOnce();
            }
            assertEquals(1, count(targetA, "users"));
            assertEquals(1, count(targetB, "users"));
            // A 重开 no-op（水位独立）
            try (CdcSync syncA2 = new CdcSync(source, targetA, src, "jobA")) {
                assertEquals(0, syncA2.syncOnce().entriesRead);
            }
        } finally {
            source.close();
            targetA.close();
            targetB.close();
        }
    }

    /** DROP TABLE 复制：源删表后目标表也被删。 */
    @Test
    public void testDropTableReplicated() throws Exception {
        Path src = temp.newFolder("src").toPath();
        Path tgt = temp.newFolder("tgt").toPath();
        RowDiskEngine source = rowDisk(src);
        ColumnDiskEngine target = colDisk(tgt);
        try {
            source.createTable(users());
            source.insert("users", user(1, "a", 20));
            try (CdcSync sync = new CdcSync(source, target, src)) {
                sync.syncOnce();
                source.dropTable("users");
                sync.syncOnce();
            }
            assertNull("目标表已删", target.schema("users"));
        } finally {
            source.close();
            target.close();
        }
    }
}
