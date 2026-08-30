package com.github.obhen233.engine.row;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.common.Config;
import com.github.obhen233.engine.Cursor;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.TransactionalEngine;
import com.github.obhen233.txn.CommitConflictException;
import com.github.obhen233.txn.IsolationLevel;
import com.github.obhen233.txn.LockTimeoutException;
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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * RowMvccEngine 集成测试：自动提交 CRUD / 主键约束 / RR 快照隔离 / RC 语句级快照 /
 * read-your-writes / 回滚恢复 / first-committer-wins 冲突 / 行锁超时 / 并发读+写 1 万条。
 */
public class RowMvccEngineTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    // ==================== 工具 ====================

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

    private static RowMvccEngine open(Path dir, Config cfg) throws IOException {
        RowMvccEngine e = (RowMvccEngine) RowMvccEngine.factory().create();
        e.open(new EngineContext.Builder().dbPath(dir).config(cfg).build());
        return e;
    }

    private static Config cfg(long lockTimeoutMs) {
        Config c = new Config();
        c.set(RowMvccEngine.KEY_LOCK_TIMEOUT, lockTimeoutMs);
        return c;
    }

    // ==================== 自动提交 CRUD ====================

    @Test
    public void testBasicCrud() throws IOException {
        RowMvccEngine e = open(temp.newFolder("crud").toPath());
        try {
            e.createTable(users());
            e.insert("users", user(1, "alice", 30));
            e.insert("users", user(2, "bob", 25));
            assertEquals(2, e.rowCount("users"));
            assertEquals("alice", name(e.get("users", pk(1))));

            e.update("users", pk(1), user(1, "alice2", 31));
            assertEquals("alice2", name(e.get("users", pk(1))));
            assertEquals(2, e.rowCount("users"));

            e.delete("users", pk(2));
            assertNull(e.get("users", pk(2)));
            assertEquals(1, e.rowCount("users"));
        } finally {
            e.close();
        }
    }

    @Test
    public void testDuplicateKeyRejected() throws IOException {
        RowMvccEngine e = open(temp.newFolder("dup").toPath());
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1));
            try {
                e.insert("users", user(1, "b", 2));
                fail("duplicate key should be rejected");
            } catch (IllegalArgumentException expected) {
                // ok
            }
            assertEquals("a", name(e.get("users", pk(1))));
        } finally {
            e.close();
        }
    }

    @Test
    public void testCreateTableRequiresPrimaryKey() throws IOException {
        RowMvccEngine e = open(temp.newFolder("nopk").toPath());
        try {
            Schema noPk = new Schema("t", Arrays.asList(
                    new Schema.Column("a", DataType.INT, true)), -1);
            try {
                e.createTable(noPk);
                fail("should require primary key");
            } catch (IllegalArgumentException expected) {
            }
        } finally {
            e.close();
        }
    }

    @Test
    public void testUpdateDeleteMissingRejected() throws IOException {
        RowMvccEngine e = open(temp.newFolder("missing").toPath());
        try {
            e.createTable(users());
            try {
                e.update("users", pk(1), user(1, "x", 1));
                fail("update missing should throw");
            } catch (IllegalArgumentException expected) {
            }
            try {
                e.delete("users", pk(1));
                fail("delete missing should throw");
            } catch (IllegalArgumentException expected) {
            }
        } finally {
            e.close();
        }
    }

    @Test
    public void testNoTableErrors() throws IOException {
        RowMvccEngine e = open(temp.newFolder("notable").toPath());
        try {
            try {
                e.insert("nope", user(1, "x", 1));
                fail("should throw");
            } catch (IllegalArgumentException expected) {
            }
            assertNull(e.get("nope", pk(1)));
            assertEquals(0, e.rowCount("nope"));
        } finally {
            e.close();
        }
    }

    @Test
    public void testDropTable() throws IOException {
        RowMvccEngine e = open(temp.newFolder("drop").toPath());
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1));
            e.dropTable("users");
            assertEquals(0, e.rowCount("users"));
            assertNull(e.get("users", pk(1)));
        } finally {
            e.close();
        }
    }

    // ==================== #39 D4: DDL 表级锁 ====================

    /** #39 D4：TRUNCATE 等未提交 DML（表级写锁须等持读锁事务结束），防清链后 COMMIT 丢行。 */
    @Test
    public void testTruncateWaitsForUncommittedDml() throws Exception {
        RowMvccEngine e = open(temp.newFolder("truncrace").toPath(), cfg(5000L));
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1));

            CountDownLatch inserted = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicReference<Throwable> t1Error = new AtomicReference<>();
            AtomicBoolean truncDone = new AtomicBoolean();

            Thread t1 = new Thread(() -> {
                try {
                    e.begin();
                    e.insert("users", user(2, "b", 2)); // 未提交，持表级读锁
                    inserted.countDown();
                    release.await(); // 保持事务打开
                    e.commit();
                } catch (Throwable ex) {
                    t1Error.set(ex);
                }
            });
            Thread t2 = new Thread(() -> {
                try {
                    inserted.await();
                    e.truncate("users"); // 应阻塞至 t1 提交
                    truncDone.set(true);
                } catch (Throwable ex) {
                    t1Error.set(ex);
                }
            });

            t1.start();
            t2.start();
            assertTrue(inserted.await(5, TimeUnit.SECONDS));
            Thread.sleep(300); // t2 的 TRUNCATE 必须被读锁挡住
            assertFalse("TRUNCATE must wait for uncommitted DML", truncDone.get());
            release.countDown();
            t1.join(10000);
            t2.join(10000);
            assertFalse("t1 should finish", t1.isAlive());
            assertFalse("t2 should finish", t2.isAlive());
            assertNull("no error: " + t1Error.get(), t1Error.get());
            assertTrue("TRUNCATE completes after commit", truncDone.get());
            // 顺序确定：t1 先提交 → truncate 再清空（含 t1 的行），非「清链后 COMMIT 丢行」
            assertEquals(0, e.rowCount("users"));
            assertNull(e.get("users", pk(1)));
            assertNull(e.get("users", pk(2)));
        } finally {
            e.close();
        }
    }

    /** #39 D4：DROP 等未提交 DML，防 DROP 后 COMMIT 静默丢变更。 */
    @Test
    public void testDropWaitsForUncommittedDml() throws Exception {
        RowMvccEngine e = open(temp.newFolder("droprace").toPath(), cfg(5000L));
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1));

            CountDownLatch updated = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicReference<Throwable> t1Error = new AtomicReference<>();
            AtomicBoolean dropDone = new AtomicBoolean();

            Thread t1 = new Thread(() -> {
                try {
                    e.begin();
                    e.update("users", pk(1), user(1, "t1", 1)); // 未提交，持表级读锁
                    updated.countDown();
                    release.await();
                    e.commit();
                } catch (Throwable ex) {
                    t1Error.set(ex);
                }
            });
            Thread t2 = new Thread(() -> {
                try {
                    updated.await();
                    e.dropTable("users"); // 应阻塞至 t1 提交
                    dropDone.set(true);
                } catch (Throwable ex) {
                    t1Error.set(ex);
                }
            });

            t1.start();
            t2.start();
            assertTrue(updated.await(5, TimeUnit.SECONDS));
            Thread.sleep(300);
            assertFalse("DROP must wait for uncommitted DML", dropDone.get());
            release.countDown();
            t1.join(10000);
            t2.join(10000);
            assertFalse("t1 should finish", t1.isAlive());
            assertFalse("t2 should finish", t2.isAlive());
            assertNull("no error: " + t1Error.get(), t1Error.get());
            assertTrue("DROP completes after commit", dropDone.get());
            assertNull(e.schema("users"));
            assertEquals(0, e.rowCount("users"));
        } finally {
            e.close();
        }
    }

    /** #39 D4：并发 DML（自动提交）+ TRUNCATE 无死锁、无异常（表级锁顺序一致：表 → 行）。 */
    @Test
    public void testConcurrentDmlAndTruncateNoDeadlock() throws Exception {
        RowMvccEngine e = open(temp.newFolder("ddlconc").toPath(), cfg(5000L));
        try {
            e.createTable(users());
            int dmlThreads = 3;
            int ddlRounds = 20;
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(dmlThreads + 1);
            List<Future<?>> futures = new ArrayList<>();
            AtomicReference<Throwable> err = new AtomicReference<>();
            AtomicInteger ddlDone = new AtomicInteger();

            for (int w = 0; w < dmlThreads; w++) {
                final int base = 1000 + w * 200;
                futures.add(pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < 200; i++) {
                            e.insert("users", user(base + i, "w" + (base + i), i % 100));
                        }
                    } catch (Throwable ex) {
                        err.compareAndSet(null, ex);
                    }
                }));
            }
            futures.add(pool.submit(() -> {
                try {
                    start.await();
                    for (int r = 0; r < ddlRounds; r++) {
                        e.truncate("users");
                        ddlDone.incrementAndGet();
                    }
                } catch (Throwable ex) {
                    err.compareAndSet(null, ex);
                }
            }));

            start.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
            pool.shutdown();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
            assertNull("no exceptions/deadlock: " + err.get(), err.get());
            assertEquals(ddlRounds, ddlDone.get());
        } finally {
            e.close();
        }
    }

    // ==================== 隔离级别 ====================

    @Test
    public void testDefaultIsolationIsRR() throws IOException {
        RowMvccEngine e = open(temp.newFolder("defaultiso").toPath());
        try {
            assertEquals(IsolationLevel.REPEATABLE_READ, e.isolationLevel());
        } finally {
            e.close();
        }
    }

    /** RR：快照固定于 begin；并发提交对本事务不可见，直到本事务结束。 */
    @Test
    public void testRepeatableReadSnapshot() throws Exception {
        RowMvccEngine e = open(temp.newFolder("rr").toPath());
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1));

            TransactionalEngine tx = e;
            CountDownLatch t1Read = new CountDownLatch(1);
            CountDownLatch t2Done = new CountDownLatch(1);
            AtomicReference<Row> t1First = new AtomicReference<>();
            AtomicInteger t1ScanCount = new AtomicInteger(-1);

            Thread t1 = new Thread(() -> {
                try {
                    tx.begin();
                    t1First.set(e.get("users", pk(1)));
                    t1Read.countDown();
                    t2Done.await();
                    // RR：快照未变 → 仍看不到 t2 提交的 2 号行
                    assertNull("RR txn should not see concurrent commit", e.get("users", pk(2)));
                    try (Cursor c = e.scan("users", null)) {
                        int n = 0;
                        while (c.next()) {
                            n++;
                        }
                        t1ScanCount.set(n);
                    }
                    tx.commit();
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });
            Thread t2 = new Thread(() -> {
                try {
                    t1Read.await();
                    e.insert("users", user(2, "b", 2)); // 隐式提交
                    t2Done.countDown();
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });

            t1.start();
            t2.start();
            t1.join(10000);
            t2.join(10000);
            assertFalse("t1 should finish", t1.isAlive());
            assertFalse("t2 should finish", t2.isAlive());

            assertNotNull(t1First.get());
            assertEquals(1, t1ScanCount.get());
            // T1 提交后，新读取可见 2 号行
            assertNotNull(e.get("users", pk(2)));
            assertEquals(2, e.rowCount("users"));
        } finally {
            e.close();
        }
    }

    /** RC（#23）：语句开始刷新快照一次（beginStatement），并发提交在【下一条语句】可见。 */
    @Test
    public void testReadCommitted() throws Exception {
        Config c = new Config();
        c.set(RowMvccEngine.KEY_ISOLATION, "READ_COMMITTED");
        RowMvccEngine e = open(temp.newFolder("rc").toPath(), c);
        try {
            assertEquals(IsolationLevel.READ_COMMITTED, e.isolationLevel());
            e.createTable(users());
            e.insert("users", user(1, "a", 1));

            TransactionalEngine tx = e;
            CountDownLatch t1Read = new CountDownLatch(1);
            CountDownLatch t2Done = new CountDownLatch(1);
            AtomicBoolean t1SeesNew = new AtomicBoolean();

            Thread t1 = new Thread(() -> {
                try {
                    tx.begin();
                    e.get("users", pk(1)); // 语句 1 读取（快照在 t2 提交前）
                    t1Read.countDown();
                    t2Done.await();
                    e.beginStatement(); // 语句 2 开始：刷新 RC 快照
                    // RC：下一条语句读取看到 t2 已提交的 2 号行
                    t1SeesNew.set(e.get("users", pk(2)) != null);
                    tx.commit();
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });
            Thread t2 = new Thread(() -> {
                try {
                    t1Read.await();
                    e.insert("users", user(2, "b", 2)); // 隐式提交
                    t2Done.countDown();
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });

            t1.start();
            t2.start();
            t1.join(10000);
            t2.join(10000);
            assertFalse("t1 should finish", t1.isAlive());
            assertFalse("t2 should finish", t2.isAlive());

            assertTrue("RC txn should see concurrent commit on next statement", t1SeesNew.get());
        } finally {
            e.close();
        }
    }

    /** RC（#23 B2）：同一语句内 get/scan 不逐调用刷新——并发提交在语句中途不改变快照。 */
    @Test
    public void testReadCommittedStatementConsistency() throws Exception {
        Config c = new Config();
        c.set(RowMvccEngine.KEY_ISOLATION, "READ_COMMITTED");
        RowMvccEngine e = open(temp.newFolder("rc2").toPath(), c);
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1));

            TransactionalEngine tx = e;
            CountDownLatch t1Read = new CountDownLatch(1);
            CountDownLatch t2Done = new CountDownLatch(1);
            AtomicBoolean t1SeesMidCommit = new AtomicBoolean(true);

            Thread t1 = new Thread(() -> {
                try {
                    tx.begin();
                    e.beginStatement(); // 语句开始：快照 = S
                    e.get("users", pk(1));
                    t1Read.countDown();
                    t2Done.await();
                    // 同一语句内再次读取：仍用 S，看不到 t2 中途提交的 2 号行（旧代码逐调用刷新会看到）
                    t1SeesMidCommit.set(e.get("users", pk(2)) == null);
                    tx.commit();
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });
            Thread t2 = new Thread(() -> {
                try {
                    t1Read.await();
                    e.insert("users", user(2, "b", 2)); // 语句中途并发提交
                    t2Done.countDown();
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });

            t1.start();
            t2.start();
            t1.join(10000);
            t2.join(10000);
            assertFalse("t1 should finish", t1.isAlive());
            assertFalse("t2 should finish", t2.isAlive());

            assertTrue("same statement must not see mid-statement commit", t1SeesMidCommit.get());
        } finally {
            e.close();
        }
    }

    // ==================== 事务行为 ====================

    @Test
    public void testReadYourWrites() throws IOException {
        RowMvccEngine e = open(temp.newFolder("ryw").toPath());
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1));

            TransactionalEngine tx = e;
            tx.begin();
            e.insert("users", user(3, "c", 3));   // 未提交
            e.update("users", pk(1), user(1, "a2", 11)); // 未提交

            assertNotNull("自己的插入可见", e.get("users", pk(3)));
            assertEquals("a2", name(e.get("users", pk(1))));

            // scan 物化含未提交变更
            List<Row> rows = new ArrayList<>();
            try (Cursor cur = e.scan("users", null)) {
                while (cur.next()) {
                    rows.add(cur.row());
                }
            }
            boolean found3 = false;
            for (Row r : rows) {
                if (ByteUtil.bytesToLong(r.get(0)) == 3L) {
                    found3 = true;
                }
            }
            assertTrue("scan should include uncommitted insert", found3);

            tx.commit();
            assertNotNull(e.get("users", pk(3)));
            assertEquals("a2", name(e.get("users", pk(1))));
        } finally {
            e.close();
        }
    }

    @Test
    public void testRollbackRestoresAndCommittedPersists() throws IOException {
        RowMvccEngine e = open(temp.newFolder("rb").toPath());
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1)); // 已提交

            TransactionalEngine tx = e;
            tx.begin();
            e.insert("users", user(3, "c", 3));
            e.update("users", pk(1), user(1, "a2", 11));
            tx.rollback();

            assertNull("回滚后插入消失", e.get("users", pk(3)));
            assertEquals("回滚后更新撤销", "a", name(e.get("users", pk(1))));
            assertEquals("已提交数据保留", 1, e.rowCount("users"));
        } finally {
            e.close();
        }
    }

    @Test
    public void testTransactionErrors() throws IOException {
        RowMvccEngine e = open(temp.newFolder("txerr").toPath());
        try {
            e.createTable(users());
            TransactionalEngine tx = e;
            try {
                tx.commit();
                fail("commit without tx should throw");
            } catch (IllegalStateException expected) {
            }
            try {
                tx.rollback();
                fail("rollback without tx should throw");
            } catch (IllegalStateException expected) {
            }
            tx.begin();
            try {
                tx.begin();
                fail("nested begin should throw");
            } catch (IllegalStateException expected) {
            }
            tx.rollback();
        } finally {
            e.close();
        }
    }

    @Test
    public void testCommittedPersistsAcrossTransactions() throws IOException {
        RowMvccEngine e = open(temp.newFolder("persist").toPath());
        try {
            e.createTable(users());
            TransactionalEngine tx = e;
            tx.begin();
            e.insert("users", user(1, "a", 1));
            tx.commit();

            // 新事务可见已提交行；回滚不影响它
            tx.begin();
            assertNotNull(e.get("users", pk(1)));
            tx.rollback();
            assertNotNull(e.get("users", pk(1)));
            assertEquals(1, e.rowCount("users"));
        } finally {
            e.close();
        }
    }

    /** first-committer-wins：T1 快照后 T2 提交同键 → T1 提交冲突中止。 */
    @Test
    public void testFirstCommitterWinsConflict() throws Exception {
        RowMvccEngine e = open(temp.newFolder("fcw").toPath());
        try {
            e.createTable(users());
            e.insert("users", user(1, "seed", 0));

            TransactionalEngine tx = e;
            CountDownLatch t1Snapshot = new CountDownLatch(1);
            CountDownLatch t2Done = new CountDownLatch(1);
            AtomicBoolean t1Conflicted = new AtomicBoolean();
            AtomicBoolean t2Committed = new AtomicBoolean();

            Thread t1 = new Thread(() -> {
                try {
                    tx.begin();
                    e.get("users", pk(1)); // 建立快照
                    t1Snapshot.countDown();
                    t2Done.await();
                    e.update("users", pk(1), user(1, "t1", 1));
                    try {
                        tx.commit();
                    } catch (CommitConflictException expected) {
                        t1Conflicted.set(true);
                    }
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });
            Thread t2 = new Thread(() -> {
                try {
                    t1Snapshot.await();
                    tx.begin();
                    e.get("users", pk(1));
                    e.update("users", pk(1), user(1, "t2", 2));
                    tx.commit();
                    t2Committed.set(true);
                    t2Done.countDown();
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });

            t1.start();
            t2.start();
            t1.join(10000);
            t2.join(10000);
            assertFalse("t1 should finish", t1.isAlive());
            assertFalse("t2 should finish", t2.isAlive());

            assertTrue("T1 应在 T2 提交后冲突中止", t1Conflicted.get());
            assertTrue("T2 应成功提交", t2Committed.get());
            assertEquals("t2", name(e.get("users", pk(1))));
        } finally {
            e.close();
        }
    }

    /**
     * #49 提交冲突版本泄漏：冲突失败的事务须物理移除其已压版本（等价于中止的回滚清理）。
     * 旧代码冲突失败只清理事务状态，版本滞留链头 + liveVersions 计数残留 → 每轮冲突链深增长；
     * 修复后（{@code CommitHandler.onConflict}）版本在释放行锁前从链头移除，链回到
     * 「seed + 每轮 1 个已提交版本」基线。
     */
    @Test
    public void testConflictRemovesVersions() throws Exception {
        RowMvccEngine e = open(temp.newFolder("conflict-leak").toPath());
        try {
            e.createTable(users());
            e.insert("users", user(1, "seed", 0)); // txn 1, commitOf=1

            TransactionalEngine tx = e;
            for (int round = 0; round < 5; round++) {
                final int r = round; // lambda 捕获需 effectively final
                CountDownLatch t1Snapshot = new CountDownLatch(1);
                CountDownLatch t2Done = new CountDownLatch(1);
                AtomicLong conflictedTxn = new AtomicLong(-1);
                AtomicBoolean t1Conflicted = new AtomicBoolean();
                AtomicBoolean t2Committed = new AtomicBoolean();

                Thread t1 = new Thread(() -> {
                    try {
                        long id = tx.begin(); // 快照 = 当前水位（T2 提交前）
                        conflictedTxn.set(id);
                        e.get("users", pk(1));
                        t1Snapshot.countDown();
                        t2Done.await();
                        e.update("users", pk(1), user(1, "t1-r" + r, 1));
                        try {
                            tx.commit();
                        } catch (CommitConflictException expected) {
                            t1Conflicted.set(true);
                        }
                    } catch (Exception ex) {
                        throw new RuntimeException(ex);
                    }
                });
                Thread t2 = new Thread(() -> {
                    try {
                        t1Snapshot.await();
                        tx.begin();
                        e.get("users", pk(1));
                        e.update("users", pk(1), user(1, "t2-r" + r, 2));
                        tx.commit();
                        t2Committed.set(true);
                        t2Done.countDown();
                    } catch (Exception ex) {
                        throw new RuntimeException(ex);
                    }
                });

                t1.start();
                t2.start();
                t1.join(10000);
                t2.join(10000);
                assertFalse("t1 should finish", t1.isAlive());
                assertFalse("t2 should finish", t2.isAlive());
                assertTrue("T1 应在 T2 提交后冲突中止 (round " + round + ')', t1Conflicted.get());
                assertTrue("T2 应成功提交 (round " + round + ')', t2Committed.get());

                // #49：冲突事务版本从链头移除 → 存活计数归零；链回落到「本事务版本不滞留」的基线
                // （链 = 最近两轮已提交版本，深度恒 2；无修复时冲突版本滞留链头 → 深度 3）
                assertEquals("conflicted txn must have zero live versions (round " + round + ')',
                        0, e.liveVersionCount(conflictedTxn.get()));
                assertEquals("chain must not retain conflicted version (round " + round + ')',
                        2, e.chainDepth("users", pk(1)));
                assertEquals("conflicted write must not clobber committed value (round " + round + ')',
                        "t2-r" + r, name(e.get("users", pk(1))));
            }
        } finally {
            e.close();
        }
    }

    /** 行锁超时：他人持锁不释放，本事务写同键超时抛 LockTimeoutException。 */
    @Test
    public void testLockTimeout() throws Exception {
        RowMvccEngine e = open(temp.newFolder("lockto").toPath(), cfg(100L));
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1));

            TransactionalEngine tx = e;
            CountDownLatch t1Held = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicBoolean t2TimedOut = new AtomicBoolean();

            Thread t1 = new Thread(() -> {
                try {
                    tx.begin();
                    e.update("users", pk(1), user(1, "t1", 1)); // 持锁不提交
                    t1Held.countDown();
                    release.await();
                    tx.commit();
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });
            Thread t2 = new Thread(() -> {
                try {
                    t1Held.await();
                    try {
                        e.update("users", pk(1), user(1, "t2", 2)); // 阻塞 → 100ms 超时
                    } catch (LockTimeoutException expected) {
                        t2TimedOut.set(true);
                    }
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });

            t1.start();
            t2.start();
            assertTrue(t1Held.await(5, TimeUnit.SECONDS));
            t2.join(10000);
            assertFalse("t2 should finish", t2.isAlive());
            assertTrue("t2 should time out", t2TimedOut.get());

            release.countDown();
            t1.join(10000);
            assertFalse("t1 should finish", t1.isAlive());
            assertEquals("t1", name(e.get("users", pk(1))));
        } finally {
            e.close();
        }
    }

    // ==================== 并发读+写 ====================

    /** 4 写线程各写 2500 个不同主键 + 2 读线程并发扫描校验行完整性；全部提交无死锁。 */
    @Test
    public void testConcurrentWritesDifferentKeys() throws Exception {
        RowMvccEngine e = open(temp.newFolder("conc").toPath(), cfg(5000L));
        try {
            e.createTable(users());
            int writers = 4;
            int perWriter = 2500;
            int total = writers * perWriter;

            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(writers + 2);
            List<Future<?>> futures = new ArrayList<>();

            for (int w = 0; w < writers; w++) {
                final int base = w * perWriter;
                futures.add(pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < perWriter; i++) {
                            long id = base + i;
                            e.insert("users", user(id, "u" + id, (int) (id % 100)));
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    } catch (Exception ex) {
                        throw new RuntimeException(ex);
                    }
                }));
            }
            // 读线程：并发扫描，校验每行完整（name 与 pk 一致）
            for (int r = 0; r < 2; r++) {
                futures.add(pool.submit(() -> {
                    try {
                        start.await();
                        for (int k = 0; k < 500; k++) {
                            try (Cursor c = e.scan("users", null)) {
                                while (c.next()) {
                                    Row row = c.row();
                                    long id = ByteUtil.bytesToLong(row.get(0));
                                    String nm = new String(row.get(1), StandardCharsets.UTF_8);
                                    assertEquals("u" + id, nm);
                                }
                            }
                            Thread.yield();
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    } catch (Exception ex) {
                        throw new RuntimeException(ex);
                    }
                }));
            }

            start.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS); // 若读线程断言失败，此处抛出
            }
            pool.shutdown();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));

            assertEquals(total, e.rowCount("users"));
            for (long id = 0; id < total; id++) {
                assertNotNull("row " + id + " should exist", e.get("users", pk(id)));
            }
        } finally {
            e.close();
        }
    }

    /** 8 线程并发写同一主键：无死锁；至少 1 次提交成功；最终值 = 某提交值。 */
    @Test
    public void testConcurrentWritesSameKey() throws Exception {
        RowMvccEngine e = open(temp.newFolder("samekey").toPath(), cfg(5000L));
        try {
            e.createTable(users());
            e.insert("users", user(1, "seed", 0));

            int threads = 8;
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            List<Future<?>> futures = new ArrayList<>();
            Set<Long> committedValues = ConcurrentHashMap.newKeySet();
            AtomicInteger commits = new AtomicInteger();
            AtomicInteger aborts = new AtomicInteger();

            for (int i = 0; i < threads; i++) {
                final long val = 100 + i;
                futures.add(pool.submit(() -> {
                    try {
                        start.await();
                        try {
                            e.update("users", pk(1), user(1, "t" + val, (int) val));
                            committedValues.add(val);
                            commits.incrementAndGet();
                        } catch (CommitConflictException ce) {
                            aborts.incrementAndGet();
                        } catch (LockTimeoutException le) {
                            aborts.incrementAndGet();
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    } catch (Exception ex) {
                        throw new RuntimeException(ex);
                    }
                }));
            }

            start.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS); // 无死锁：全部线程完成
            }
            pool.shutdown();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));

            assertTrue("至少一次提交", commits.get() >= 1);
            assertEquals(threads, commits.get() + aborts.get());
            Row finalRow = e.get("users", pk(1));
            assertNotNull(finalRow);
            long finalVal = ByteUtil.bytesToInt(finalRow.get(2));
            assertTrue("最终值应来自某成功提交者，got " + finalVal + ", committed=" + committedValues,
                    committedValues.contains(finalVal));
        } finally {
            e.close();
        }
    }

    /** #40 D7：并发提交 + 并发读——无短暂不可见/无丢行（提交序号先登记、committedRows 后应用）。 */
    @Test
    public void testConcurrentCommitsAllVisible() throws Exception {
        RowMvccEngine e = open(temp.newFolder("concCommit").toPath(), cfg(5000L));
        try {
            e.createTable(users());
            int threads = 12;
            int perThread = 20;
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            List<Future<?>> futures = new ArrayList<>();
            AtomicReference<Throwable> err = new AtomicReference<>();
            for (int w = 0; w < threads; w++) {
                final int base = 1 + w * 1000;
                futures.add(pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < perThread; i++) {
                            e.begin();
                            e.insert("users", user(base + i, "w" + (base + i), i));
                            e.commit();
                        }
                    } catch (Throwable ex) {
                        err.compareAndSet(null, ex);
                    }
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
            pool.shutdown();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
            assertNull("no exceptions: " + err.get(), err.get());
            assertEquals(threads * perThread, e.rowCount("users"));
            int n = 0;
            try (Cursor c = e.scan("users", null)) {
                while (c.next()) {
                    n++;
                }
            }
            assertEquals("all committed rows visible to non-txn read", threads * perThread, n);
        } finally {
            e.close();
        }
    }

    /** #40 D7：并发插入同键——恰一成功，其余 duplicate key / 写冲突 / 锁超时，无误报、无死锁。 */
    @Test
    public void testConcurrentInsertSameKeyExactlyOneWins() throws Exception {
        RowMvccEngine e = open(temp.newFolder("concInsert").toPath(), cfg(5000L));
        try {
            e.createTable(users());
            int threads = 8;
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            List<Future<?>> futures = new ArrayList<>();
            AtomicReference<Throwable> err = new AtomicReference<>();
            AtomicInteger success = new AtomicInteger();
            AtomicInteger duplicate = new AtomicInteger();
            AtomicInteger conflict = new AtomicInteger();
            AtomicInteger timeout = new AtomicInteger();
            for (int w = 0; w < threads; w++) {
                final int val = w;
                futures.add(pool.submit(() -> {
                    try {
                        start.await();
                        e.insert("users", user(42, "t" + val, val)); // 同键 42
                        success.incrementAndGet();
                    } catch (IllegalArgumentException dup) {
                        duplicate.incrementAndGet(); // duplicate primary key
                    } catch (CommitConflictException cc) {
                        conflict.incrementAndGet(); // first-committer-wins 写冲突
                    } catch (LockTimeoutException le) {
                        timeout.incrementAndGet(); // 行锁超时（同键竞争）
                    } catch (Throwable ex) {
                        err.compareAndSet(null, ex);
                    }
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
            pool.shutdown();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
            assertNull("unexpected error: " + err.get(), err.get());
            assertEquals("exactly one insert wins", 1, success.get());
            assertEquals(threads - 1, duplicate.get() + conflict.get() + timeout.get());
            assertNotNull("winner's row committed", e.get("users", pk(42)));
            assertEquals(1, e.rowCount("users"));
        } finally {
            e.close();
        }
    }

    @Test
    public void testCurrentVersionTracksCommits() throws IOException {
        RowMvccEngine e = open(temp.newFolder("ver").toPath());
        try {
            long v0 = e.currentVersion();
            e.createTable(users());
            e.insert("users", user(1, "a", 1)); // +1
            e.update("users", pk(1), user(1, "b", 2)); // +1
            e.delete("users", pk(1)); // +1
            long v1 = e.currentVersion();
            assertTrue("version should increase with commits", v1 > v0);
            assertTrue(v1 - v0 >= 3);
        } finally {
            e.close();
        }
    }

    @Test
    public void testScanProjectionFilter() throws IOException {
        RowMvccEngine e = open(temp.newFolder("scan").toPath());
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 10));
            e.insert("users", user(2, "b", 40));
            e.insert("users", user(3, "c", 50));

            // 过滤 age >= 40
            List<Row> filtered = new ArrayList<>();
            try (Cursor c = e.scan("users", row -> ByteUtil.bytesToInt(row.get(2)) >= 40)) {
                while (c.next()) {
                    filtered.add(c.row());
                }
            }
            assertEquals(2, filtered.size());
            for (Row r : filtered) {
                assertTrue(ByteUtil.bytesToInt(r.get(2)) >= 40);
            }

            // 投影只取 name
            try (Cursor c = e.scan("users", Arrays.asList("name"), null)) {
                int n = 0;
                while (c.next()) {
                    assertEquals(1, c.row().size());
                    assertNotNull(c.row().get(0));
                    n++;
                }
                assertEquals(3, n);
            }
        } finally {
            e.close();
        }
    }

    // ==================== #30 D2 版本链裁剪 + commitOfTxn 清理 ====================

    /** #30 D2：同键多轮隐式 UPDATE 后版本链被裁剪（内存有界），读/计数正确。 */
    @Test
    public void testVersionChainPruned() throws IOException {
        RowMvccEngine e = open(temp.newFolder("prune").toPath());
        try {
            e.createTable(users());
            e.insert("users", user(1, "v0", 0));
            for (int i = 1; i <= 50; i++) {
                e.update("users", pk(1), user(1, "v" + i, i));
            }
            // 无活动读者时 minSnapshot=watermark → 每次写把链剪到 [未提交, 最新已提交]（≤2）
            int depth = e.chainDepth("users", pk(1));
            assertTrue("chain should be pruned, depth=" + depth, depth <= 2);
            assertEquals("v50", name(e.get("users", pk(1))));
            assertEquals(1, e.rowCount("users"));
        } finally {
            e.close();
        }
    }

    /** #30 D2：旧事务版本被裁剪后其 commitOfTxn 条目被清理（内存有界）。 */
    @Test
    public void testCommitOfTxnPruned() throws IOException {
        RowMvccEngine e = open(temp.newFolder("commitof").toPath());
        try {
            e.createTable(users());
            e.insert("users", user(1, "v0", 0)); // 隐式事务 = txn 1
            long seedTxn = 1;
            e.update("users", pk(1), user(1, "v1", 1)); // 隐式事务 = txn 2
            e.update("users", pk(1), user(1, "v2", 2)); // 隐式事务 = txn 3
            // 第二次更新把链剪到 [v2, v1]，v0 被裁剪 → seed 的 commitOf 与存活计数被清理
            assertEquals("seed commitOf pruned", -1, e.commitOf(seedTxn));
            assertEquals("seed live count zeroed", 0, e.liveVersionCount(seedTxn));
            // 链上仍被引用的版本（v1/txn2）→ commitOf 保留
            assertTrue("v1 txn commitOf kept", e.commitOf(2) > 0);
            assertEquals("v1 txn live count", 1, e.liveVersionCount(2));
            // 最新版本（v2/txn3）→ commitOf 保留
            assertTrue("v2 txn commitOf kept", e.commitOf(3) > 0);
            assertEquals("v2 txn live count", 1, e.liveVersionCount(3));
            assertEquals("v2", name(e.get("users", pk(1))));
            assertEquals(1, e.rowCount("users"));
        } finally {
            e.close();
        }
    }

    /** #30 D2：活动 RR 读者的旧快照不被裁剪破坏——链保留其可见版本，读者结束后裁剪恢复。 */
    @Test
    public void testPrunePreservesActiveReaderSnapshot() throws Exception {
        RowMvccEngine e = open(temp.newFolder("prune-rr").toPath());
        try {
            e.createTable(users());
            e.insert("users", user(1, "v0", 0)); // commitOf(seed)=1

            TransactionalEngine tx = e;
            CountDownLatch t1Ready = new CountDownLatch(1);
            CountDownLatch t1Done = new CountDownLatch(1);
            AtomicReference<String> t1Sees = new AtomicReference<>();
            Thread t1 = new Thread(() -> {
                try {
                    tx.begin(); // snapshot = 1
                    t1Sees.set(name(e.get("users", pk(1)))); // v0
                    t1Ready.countDown();
                    t1Done.await();
                    // 主线程两次更新提交后，旧快照仍应看到 v0（链上 v0 被保留）
                    t1Sees.set(name(e.get("users", pk(1))));
                    tx.commit();
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });
            t1.start();
            assertTrue(t1Ready.await(5, TimeUnit.SECONDS));

            // 主线程两次更新：每次写触发 pruneVersions，但活动读者 snapshot=1 使 v0 不可裁剪
            e.update("users", pk(1), user(1, "v1", 1));
            e.update("users", pk(1), user(1, "v2", 2));
            assertTrue("chain must retain v0 for active reader",
                    e.chainDepth("users", pk(1)) >= 3);

            t1Done.countDown();
            t1.join(10000);
            assertFalse(t1.isAlive());
            assertEquals("old snapshot must see v0", "v0", t1Sees.get());

            // 读者结束后下一次写触发裁剪：v0 被移除，链回到有界
            e.update("users", pk(1), user(1, "v3", 3));
            assertTrue("chain pruned after reader gone", e.chainDepth("users", pk(1)) <= 2);
            assertEquals("v3", name(e.get("users", pk(1))));
            assertEquals(1, e.rowCount("users"));
        } finally {
            e.close();
        }
    }

    // ==================== 第二轮正确性修复（#5/#7/#8/#9/#10） ====================

    /**
     * #5 正确性：READ_COMMITTED 冲突检测须用「写时刻快照」而非提交时快照。
     * <p>
     * 场景：T2（RC）在 T1 持行锁期间阻塞写 pk(1) → T1 提交 → T2 写完成；随后 T2 执行
     * 另一条语句（RC 快照刷新越过 T1 的提交序号）再 COMMIT。若用提交时快照检测，
     * T2 快照已 > T1 提交序号 → 漏报冲突（lost update）；须用写该键时（阻塞期间）的快照
     * → 检出冲突。修复前 T2 会成功提交覆盖 T1 的写入。
     */
    @Test
    public void testRcConflictUsesWriteTimeSnapshot() throws Exception {
        Config c = new Config();
        c.set(RowMvccEngine.KEY_ISOLATION, "READ_COMMITTED");
        RowMvccEngine e = open(temp.newFolder("rc-fcw").toPath(), c);
        try {
            e.createTable(users());
            e.insert("users", user(1, "seed", 0)); // txn 1, commitOf=1

            TransactionalEngine tx = e;
            CountDownLatch t1Locked = new CountDownLatch(1);
            CountDownLatch releaseT1 = new CountDownLatch(1);
            AtomicReference<Throwable> err = new AtomicReference<>();
            AtomicBoolean t2Conflicted = new AtomicBoolean();

            Thread t1 = new Thread(() -> {
                try {
                    e.begin(); // txn 2
                    e.update("users", pk(1), user(1, "t1", 1)); // 持行锁
                    t1Locked.countDown();
                    releaseT1.await();
                    e.commit(); // commitOf(2)=2
                } catch (Throwable ex) {
                    err.compareAndSet(null, ex);
                }
            });
            Thread t2 = new Thread(() -> {
                try {
                    t1Locked.await();
                    e.begin(); // txn 3
                    e.beginStatement(); // RC 快照 = 1（T1 提交前）
                    e.update("users", pk(1), user(1, "t2", 2)); // 阻塞至 T1 提交，写时刻快照=1
                    e.beginStatement(); // 快照刷新 = 2（越过 T1 提交）——提交时快照已不可信
                    e.get("users", pk(1));
                    try {
                        e.commit();
                    } catch (CommitConflictException expected) {
                        t2Conflicted.set(true);
                    }
                } catch (Throwable ex) {
                    err.compareAndSet(null, ex);
                }
            });

            t1.start();
            t2.start();
            assertTrue(t1Locked.await(5, TimeUnit.SECONDS));
            Thread.sleep(200); // T2 阻塞在行锁上（写尚未完成）
            releaseT1.countDown();
            t1.join(10000);
            t2.join(10000);
            assertFalse("t1 should finish", t1.isAlive());
            assertFalse("t2 should finish", t2.isAlive());
            assertNull("no unexpected error: " + err.get(), err.get());
            assertTrue("T2 写时刻快照被越过 → 提交须冲突", t2Conflicted.get());
            assertEquals("t1", name(e.get("users", pk(1)))); // T2 中止，T1 的写保留
        } finally {
            e.close();
        }
    }

    /**
     * #7 正确性：回滚须物理移除本事务的版本（防版本链无限增长）。
     * 旧代码只丢弃 committedRows/释放锁，链上残留被回滚事务的版本 → 多轮 写→回滚 后链深
     * 线性增长。修复后每轮回滚把本事务版本从链头移除，链回到基线。
     */
    @Test
    public void testRollbackRemovesVersions() throws IOException {
        RowMvccEngine e = open(temp.newFolder("rb-leak").toPath());
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1)); // txn 1

            TransactionalEngine tx = e;
            long rbTxn = -1;
            for (int i = 0; i < 10; i++) {
                long id = tx.begin(); // txn 2 + i
                rbTxn = id;
                e.update("users", pk(1), user(1, "x" + i, i));
                tx.rollback();
                assertEquals("rollback must physically remove version (round " + i + ')',
                        1, e.chainDepth("users", pk(1)));
            }
            assertEquals("rolled-back txn must have zero live versions", 0, e.liveVersionCount(rbTxn));
            assertEquals("a", name(e.get("users", pk(1))));
            assertEquals(1, e.rowCount("users"));
        } finally {
            e.close();
        }
    }

    /**
     * #8 正确性：DROP TABLE 须清空全部代版本 → 存活计数归零 → commitOfTxn 被裁剪。
     * 旧代码只移除表（版本链随表丢弃但 liveVersions 计数不清零），已提交事务的 commitOfTxn
     * 条目永久泄漏（内存无界）。修复后 clearTableVersions 逐版本回调存活计数归零。
     */
    @Test
    public void testDropTableCleansLiveVersions() throws IOException {
        RowMvccEngine e = open(temp.newFolder("drop-lv").toPath());
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1)); // txn 1
            e.insert("users", user(2, "b", 2)); // txn 2
            // 删除前：链上仍引用 → commitOf/存活计数保留
            assertTrue("txn1 commitOf kept while alive", e.commitOf(1) > 0);
            assertEquals("txn1 live", 1, e.liveVersionCount(1));
            assertTrue("txn2 commitOf kept while alive", e.commitOf(2) > 0);
            assertEquals("txn2 live", 1, e.liveVersionCount(2));

            e.dropTable("users");

            assertEquals("dropped table txn1 commitOf cleaned", -1, e.commitOf(1));
            assertEquals("dropped table txn1 live zeroed", 0, e.liveVersionCount(1));
            assertEquals("dropped table txn2 commitOf cleaned", -1, e.commitOf(2));
            assertEquals("dropped table txn2 live zeroed", 0, e.liveVersionCount(2));
            assertNull(e.schema("users"));
        } finally {
            e.close();
        }
    }

    /**
     * #9 正确性：自动提交读须在活动快照注册表登记低水位，防并发写+裁剪把在途读者仍需要的
     * 版本剪掉（读到 null）。场景：读者已定快照 W，并发写提交（W+1）后下一次写触发裁剪——
     * 旧代码读者未登记 → 裁剪水位取 watermark=W+1 → 剪掉 W 可见的旧版本 → 读者读空。
     * 修复后读者登记 reg=W（快照读取前）→ 裁剪水位 ≤ W → 该版本保留。压测验证修复后
     * 自动提交读永不观察到缺失的已提交行。
     * <p>
     * 注：同键并发自动提交写会触发 first-committer-wins 冲突（设计如此），故写线程用单写
     * 串行更新以隔离「裁剪 vs 读」这一竞争窗口。
     */
    @Test
    public void testAutoCommitReadNeverNullDuringConcurrentPrune() throws Exception {
        RowMvccEngine e = open(temp.newFolder("ac-prune").toPath(), cfg(5000L));
        try {
            e.createTable(users());
            e.insert("users", user(1, "v0", 0)); // 永不删除，get 恒应有可见版本

            int writers = 1;
            int readers = 4;
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(writers + readers);
            AtomicReference<Throwable> err = new AtomicReference<>();
            AtomicInteger nullReads = new AtomicInteger();

            for (int w = 0; w < writers; w++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < 2000; i++) {
                            e.update("users", pk(1), user(1, "v" + i, i)); // 每次写触发版本链裁剪
                        }
                    } catch (Throwable ex) {
                        err.compareAndSet(null, ex);
                    }
                });
            }
            for (int r = 0; r < readers; r++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < 1000; i++) {
                            if (e.get("users", pk(1)) == null) {
                                nullReads.incrementAndGet();
                            }
                        }
                    } catch (Throwable ex) {
                        err.compareAndSet(null, ex);
                    }
                });
            }

            start.countDown();
            pool.shutdown();
            assertTrue("concurrent prune test must finish", pool.awaitTermination(30, TimeUnit.SECONDS));
            assertNull("no exceptions: " + err.get(), err.get());
            assertEquals("auto-commit read must never observe missing committed row", 0, nullReads.get());
            assertNotNull(e.get("users", pk(1)));
            assertEquals(1, e.rowCount("users"));
        } finally {
            e.close();
        }
    }

    /**
     * #10 正确性：TRUNCATE 不破坏旧快照读者的快照隔离。
     * <p>
     * 场景：RR 事务 T1 在 TRUNCATE 前读取两行（快照=2）→ 主线程 TRUNCATE（from=水位+1）
     * → T1 再次扫描仍应看到截断前的两行（旧快照回退旧代）；新读者看到空表；截断后同主键
     * 重插成功（键空间重置）。修复前 TRUNCATE 物理清链 → T1 读到空表，破坏快照隔离。
     */
    @Test
    public void testTruncatePreservesSnapshotIsolation() throws Exception {
        RowMvccEngine e = open(temp.newFolder("trunc-rr").toPath(), cfg(5000L));
        try {
            e.createTable(users());
            e.insert("users", user(1, "a", 1));
            e.insert("users", user(2, "b", 2));

            TransactionalEngine tx = e;
            CountDownLatch t1Read = new CountDownLatch(1);
            CountDownLatch truncDone = new CountDownLatch(1);
            AtomicReference<List<String>> t1After = new AtomicReference<>();

            Thread t1 = new Thread(() -> {
                try {
                    tx.begin(); // 快照 = 2（两行已提交）
                    try (Cursor cur = e.scan("users", null)) {
                        while (cur.next()) { /* 建立快照视图 */ }
                    }
                    t1Read.countDown();
                    truncDone.await();
                    List<String> after = new ArrayList<>();
                    try (Cursor cur = e.scan("users", null)) {
                        while (cur.next()) {
                            after.add(name(cur.row()));
                        }
                    }
                    java.util.Collections.sort(after);
                    t1After.set(after);
                    tx.commit();
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });
            t1.start();
            assertTrue(t1Read.await(5, TimeUnit.SECONDS));

            // T1 只读不持表级读锁 → TRUNCATE 立即执行（不被 T1 阻塞）
            e.truncate("users");
            assertEquals("new reader sees empty table", 0, e.rowCount("users"));
            assertNull("new reader get returns null", e.get("users", pk(1)));

            truncDone.countDown();
            t1.join(10000);
            assertFalse("t1 should finish", t1.isAlive());
            assertEquals("old snapshot reader must still see pre-truncate rows",
                    Arrays.asList("a", "b"), t1After.get());

            // 键空间重置：截断后同主键重插成功
            e.insert("users", user(1, "c", 3));
            assertEquals("c", name(e.get("users", pk(1))));
            assertEquals(1, e.rowCount("users"));
        } finally {
            e.close();
        }
    }
}
