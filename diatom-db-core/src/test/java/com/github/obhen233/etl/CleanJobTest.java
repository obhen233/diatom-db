package com.github.obhen233.etl;

import com.github.obhen233.backup.BinlogManager;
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
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/**
 * P30 M3 清洗作业：列映射投影（全量 + 行级增量）。
 * raw(id, name, age) → clean(id, name, age_group)，age_group = age 分段。
 */
public class CleanJobTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static Schema raw() {
        return new Schema("raw", Arrays.asList(
                new Schema.Column("id", DataType.BIGINT, false),
                new Schema.Column("name", DataType.VARCHAR, false),
                new Schema.Column("age", DataType.INT, true)), 0);
    }

    private static Schema clean() {
        return new Schema("clean", Arrays.asList(
                new Schema.Column("id", DataType.BIGINT, false),
                new Schema.Column("name", DataType.VARCHAR, false),
                new Schema.Column("age_group", DataType.VARCHAR, true)), 0);
    }

    private static Row rawRow(long id, String name, int age) {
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

    private static String ageGroup(Row cleanRow) {
        byte[] v = cleanRow.get(2);
        return v == null ? null : new String(v, StandardCharsets.UTF_8);
    }

    private static CleanJob job() {
        Map<String, String> columnMap = Collections.singletonMap("age_group", "age");
        Map<String, Function<Object[], Object>> transforms = Collections.singletonMap(
                "age_group", (Object[] vals) -> ((Long) vals[2]) >= 18 ? "adult" : "child");
        return new CleanJob("demo", "raw", "clean", columnMap, transforms, null);
    }

    /** 全量：扫描源表逐行投影/变换 → upsert 目标表。 */
    @Test
    public void testFullClean() throws Exception {
        Path dir = temp.newFolder("clean").toPath();
        RowDiskEngine e = rowDisk(dir);
        try {
            e.createTable(raw());
            e.createTable(clean());
            e.insert("raw", rawRow(1, "a", 10));
            e.insert("raw", rawRow(2, "b", 30));

            long n = job().run(e);
            assertEquals(2, n);

            Row r1 = e.get("clean", new PK(ByteUtil.longToBytes(1)));
            assertEquals("child", ageGroup(r1));
            Row r2 = e.get("clean", new PK(ByteUtil.longToBytes(2)));
            assertEquals("adult", ageGroup(r2));
            // 重跑幂等：已有则 update 不重复
            assertEquals(2, job().run(e));
            assertEquals(2, e.rowCount("clean"));
        } finally {
            e.close();
        }
    }

    /** 过滤：age<=0 的行不投影。 */
    @Test
    public void testFilter() throws Exception {
        Path dir = temp.newFolder("clean").toPath();
        RowDiskEngine e = rowDisk(dir);
        try {
            e.createTable(raw());
            e.createTable(clean());
            e.insert("raw", rawRow(1, "a", -5));
            e.insert("raw", rawRow(2, "b", 20));

            Predicate<Object[]> filter = (Object[] vals) -> (Long) vals[2] > 0;
            Map<String, String> columnMap = Collections.singletonMap("age_group", "age");
            Map<String, Function<Object[], Object>> transforms = Collections.singletonMap(
                    "age_group", (Object[] vals) -> ((Long) vals[2]) >= 18 ? "adult" : "child");
            CleanJob j = new CleanJob("demo", "raw", "clean", columnMap, transforms, filter);

            assertEquals(1, j.run(e));
            assertNull("age=-5 被过滤", e.get("clean", new PK(ByteUtil.longToBytes(1))));
            assertEquals("adult", ageGroup(e.get("clean", new PK(ByteUtil.longToBytes(2)))));
        } finally {
            e.close();
        }
    }

    /** 行级增量：binlog 段内受影响 PK 重算（更新 + 删除）。 */
    @Test
    public void testIncremental() throws Exception {
        Path dir = temp.newFolder("clean").toPath();
        RowDiskEngine e = rowDisk(dir);
        try {
            e.createTable(raw());
            e.createTable(clean());
            e.insert("raw", rawRow(1, "a", 10));
            e.insert("raw", rawRow(2, "b", 30));
            job().run(e);

            BinlogManager binlog = e.binlogManager();
            long wm = binlog.durablePosition(); // 全量之后的水位

            // 源表增量变更：更新 age(10→20) 变 adult、删除 2
            e.update("raw", new PK(ByteUtil.longToBytes(1)), rawRow(1, "a", 20));
            e.delete("raw", new PK(ByteUtil.longToBytes(2)));

            long n = job().runIncremental(e, binlog, wm, binlog.durablePosition());
            assertEquals("处理 2 个受影响主键", 2, n);

            assertEquals("adult", ageGroup(e.get("clean", new PK(ByteUtil.longToBytes(1)))));
            assertNull("已删源行目标行被删", e.get("clean", new PK(ByteUtil.longToBytes(2))));
        } finally {
            e.close();
        }
    }

    /** CleanScheduler：runOnce 全量 + runIncrementalOnce 增量触发（无变更 no-op）。 */
    @Test
    public void testScheduler() throws Exception {
        Path dir = temp.newFolder("clean").toPath();
        RowDiskEngine e = rowDisk(dir);
        try {
            e.createTable(raw());
            e.createTable(clean());
            e.insert("raw", rawRow(1, "a", 10));
            e.insert("raw", rawRow(2, "b", 30));

            CleanScheduler sched = new CleanScheduler(job(), e, dir);
            assertEquals(2, sched.runOnce());

            // 无新变更 → no-op
            assertEquals(0, sched.runIncrementalOnce());

            // 新变更 → 增量触发
            e.update("raw", new PK(ByteUtil.longToBytes(1)), rawRow(1, "a", 20));
            assertEquals(1, sched.runIncrementalOnce());
            assertEquals("adult", ageGroup(e.get("clean", new PK(ByteUtil.longToBytes(1)))));
        } finally {
            e.close();
        }
    }
}
