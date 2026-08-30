package com.github.obhen233.engine.row;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.engine.Cursor;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.TransactionalEngine;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * #23 B2：row_mvcc 流式扫描游标（MvccScanCursor）——惰性逐键解析可见版本替代全量物化。
 * <p>
 * 验证流式路径行为与物化版一致：read-your-writes（含跨代）、快照隔离在惰性解析期间保持
 * 稳定、filter/投影正确；并验证非事务扫描的 reader 注册持续到游标 close（防流式解析期间
 * 链裁剪破坏可见性）。
 */
public class RowMvccStreamCursorTest {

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

    private static PK pk(long id) {
        return new PK(ByteUtil.longToBytes(id));
    }

    private static String name(Row r) {
        return r == null ? null : new String(r.get(1), StandardCharsets.UTF_8);
    }

    private static RowMvccEngine open(Path dir) throws IOException {
        RowMvccEngine e = (RowMvccEngine) RowMvccEngine.factory().create();
        e.open(EngineContext.of(dir));
        return e;
    }

    private static List<String> scanNames(RowMvccEngine e, String table) {
        List<String> out = new ArrayList<>();
        try (Cursor cur = e.scan(table, null)) {
            while (cur.next()) {
                out.add(name(cur.row()));
            }
        }
        return out;
    }

    @Test
    public void testStreamingBaseline() throws IOException {
        RowMvccEngine e = open(temp.newFolder("baseline").toPath());
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1));
            e.insert("users", user(2, "b", 2));
            List<String> names = scanNames(e, "users");
            assertEquals(2, names.size());
            assertTrue(names.contains("a"));
            assertTrue(names.contains("b"));
        } finally {
            e.close();
        }
    }

    @Test
    public void testStreamingFilterAndProjection() throws IOException {
        RowMvccEngine e = open(temp.newFolder("filter-proj").toPath());
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 10));
            e.insert("users", user(2, "b", 40));
            e.insert("users", user(3, "c", 20));
            // 过滤 age >= 20，投影仅 name 列
            List<String> out = new ArrayList<>();
            try (Cursor cur = e.scan("users", row -> ByteUtil.bytesToInt(row.get(2)) >= 20)) {
                while (cur.next()) {
                    out.add(name(cur.row()));
                }
            }
            assertEquals(2, out.size());
            assertTrue(out.contains("b"));
            assertTrue(out.contains("c"));
            // 投影到单列 name
            try (Cursor cur = e.scan("users", Arrays.asList("name"), null)) {
                while (cur.next()) {
                    assertEquals("projected row must have 1 column", 1, cur.row().size());
                }
            }
        } finally {
            e.close();
        }
    }

    @Test
    public void testStreamingReadYourWrites() throws IOException {
        RowMvccEngine e = open(temp.newFolder("ryw").toPath());
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1));
            TransactionalEngine tx = e;
            tx.begin();
            e.insert("users", user(3, "c", 3));       // 未提交
            e.update("users", pk(1), user(1, "a2", 11)); // 未提交
            List<String> names = scanNames(e, "users");
            assertTrue("uncommitted insert visible", names.contains("c"));
            assertTrue("uncommitted update visible", names.contains("a2"));
            assertFalse("old version not visible", names.contains("a"));
            tx.commit();
        } finally {
            e.close();
        }
    }

    /** 跨代 read-your-writes（union 键源路径 store != latest）：截断后自己的写 + 旧代历史并存。 */
    @Test
    public void testStreamingCrossGenerationReadYourWrites() throws Exception {
        RowMvccEngine e = open(temp.newFolder("cross-gen").toPath());
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1));
            TransactionalEngine tx = e;
            tx.begin(); // snapshot = 1（截断前水位）
            e.truncate("users"); // 新代 from = 2
            e.insert("users", user(2, "b", 2)); // 本事务写入最新代
            List<String> names = scanNames(e, "users");
            java.util.Collections.sort(names);
            assertEquals("old-gen history + own write", Arrays.asList("a", "b"), names);
            tx.commit();
        } finally {
            e.close();
        }
    }

    /**
     * 快照隔离在惰性解析期间保持稳定：读者首行已取、其余行未解析时，另一事务把全部行更新为
     * 新版本（提交序号超过读者快照）——流式游标逐键解析仍只见快照前的旧版本。
     */
    @Test
    public void testStreamingSnapshotStableDuringLazyScan() throws Exception {
        RowMvccEngine e = open(temp.newFolder("snap-stable").toPath());
        try {
            e.createTable(users());
            for (long id = 1; id <= 5; id++) {
                e.insert("users", user(id, "v0", (int) id));
            }
            CountDownLatch firstRow = new CountDownLatch(1);
            CountDownLatch updated = new CountDownLatch(1);
            AtomicReference<List<String>> readerSees = new AtomicReference<>();
            Thread reader = new Thread(() -> {
                try {
                    TransactionalEngine tx = e;
                    tx.begin(); // snapshot = 5
                    List<String> names = new ArrayList<>();
                    try (Cursor cur = e.scan("users", null)) {
                        assertTrue("first row", cur.next());
                        names.add(name(cur.row()));
                        firstRow.countDown();
                        updated.await();
                        while (cur.next()) {
                            names.add(name(cur.row()));
                        }
                    }
                    readerSees.set(names);
                    tx.commit();
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });
            reader.start();
            assertTrue(firstRow.await(5, TimeUnit.SECONDS));
            // 读者首行已取但其余未解析：全部更新为新版本（commitOf > 5）
            for (long id = 1; id <= 5; id++) {
                e.update("users", pk(id), user(id, "v1", (int) id));
            }
            updated.countDown();
            reader.join(10000);
            assertFalse(reader.isAlive());
            assertEquals("lazy scan must not see post-snapshot versions", 5, readerSees.get().size());
            for (String n : readerSees.get()) {
                assertEquals("v0", n);
            }
        } finally {
            e.close();
        }
    }

    /**
     * 非事务流式扫描的 reader 注册持续到游标 close：游标打开期间，其低水位快照参与
     * minActiveSnapshot，链裁剪不得移除该扫描仍可能读取的版本；close 注销后裁剪恢复正常。
     */
    @Test
    public void testNonTxnCursorRegistersReaderUntilClose() throws Exception {
        RowMvccEngine e = open(temp.newFolder("reader-lifetime").toPath());
        try {
            e.createTable(users());
            e.insert("users", user(1, "v0", 0)); // commitOf = 1

            // 非事务扫描（无活动事务 → 走 reader 注册路径），游标保持打开但不消费
            Cursor cur = e.scan("users", null);
            // 两次更新各自触发链裁剪；打开的游标使 minActiveSnapshot = 1 → v0 必须保留
            e.update("users", pk(1), user(1, "v1", 1));
            e.update("users", pk(1), user(1, "v2", 2));
            assertTrue("open streaming cursor must retain v0",
                    e.chainDepth("users", pk(1)) >= 3);
            // 关闭游标 → 注销 reader → 下一次写以当前水位裁剪
            cur.close();
            e.update("users", pk(1), user(1, "v3", 3));
            assertTrue("chain pruned after cursor closed", e.chainDepth("users", pk(1)) <= 2);
            assertEquals("v3", name(e.get("users", pk(1))));
            assertEquals(1, e.rowCount("users"));
        } finally {
            e.close();
        }
    }

    /** 提前关闭（未消费完）同样注销 reader：后续写按当前水位裁剪。 */
    @Test
    public void testEarlyCloseReleasesReader() throws Exception {
        RowMvccEngine e = open(temp.newFolder("early-close").toPath());
        try {
            e.createTable(users());
            for (long id = 1; id <= 3; id++) {
                e.insert("users", user(id, "v0", (int) id));
            }
            Cursor cur = e.scan("users", null);
            assertTrue("consume one row then close", cur.next());
            cur.close();
            // 关闭后写另一键：不再受已关闭游标保护 → 链有界
            e.update("users", pk(2), user(2, "v1", 2));
            e.update("users", pk(2), user(2, "v2", 2));
            assertTrue("chain pruned after early close", e.chainDepth("users", pk(2)) <= 2);
        } finally {
            e.close();
        }
    }

    /** 同一线程先后两个流式游标（前一个未关闭时开启下一个）：唯一 reader 键互不覆盖。 */
    @Test
    public void testNestedCursorsUseDistinctReaderKeys() throws Exception {
        RowMvccEngine e = open(temp.newFolder("nested").toPath());
        try {
            e.createTable(users());
            for (long id = 1; id <= 4; id++) {
                e.insert("users", user(id, "v0", (int) id));
            }
            // 外层游标保持打开（不消费），内层游标完整消费——两者都非事务、同线程
            Cursor outer = e.scan("users", null);
            List<String> inner = scanNames(e, "users");
            assertEquals(4, inner.size());
            // 外层仍注册（未 close）→ 更新保留旧版本
            e.update("users", pk(1), user(1, "v1", 1));
            e.update("users", pk(1), user(1, "v2", 1));
            assertTrue("outer cursor still protects chain",
                    e.chainDepth("users", pk(1)) >= 3);
            outer.close();
            e.update("users", pk(1), user(1, "v3", 1));
            assertTrue("pruned after outer close", e.chainDepth("users", pk(1)) <= 2);
        } finally {
            e.close();
        }
    }
}
