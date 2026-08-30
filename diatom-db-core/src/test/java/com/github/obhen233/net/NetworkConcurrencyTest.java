package com.github.obhen233.net;

import com.github.obhen233.engine.row.RowMvccEngine;
import com.github.obhen233.net.client.NetClient;
import com.github.obhen233.net.protocol.ResultPacket;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * P10 网络并发测试：多连接高并发写入、同键竞争、会话事务保持、端口释放。
 * <p>
 * 覆盖：并发写不同 PK（最终 rowCount 正确）、并发写同一 PK（无死锁、至少一次成功）、
 * 单连接跨多轮 BEGIN/INSERT/COMMIT 隔离保持、服务器 close 后端口可复用。
 */
public class NetworkConcurrencyTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private DatabaseServer startServer() throws Exception {
        DatabaseServer s = new DatabaseServer("127.0.0.1", 0, temp.newFolder("db").toPath(), RowMvccEngine.ENGINE_NAME);
        s.start();
        return s;
    }

    /** 并发写不同 PK：50 client × 20 行 = 1000 行，最终 rowCount=1000 且每行可查回。 */
    @Test
    public void testConcurrentWritesDifferentPks() throws Exception {
        try (DatabaseServer server = startServer()) {
            int port = server.port();
            try (NetClient setup = NetClient.connect("127.0.0.1", port)) {
                setup.execute("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))");
            }

            int clients = 50;
            int perClient = 20;
            int total = clients * perClient;

            ExecutorService pool = Executors.newFixedThreadPool(clients);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();
            for (int c = 0; c < clients; c++) {
                final int base = c * perClient;
                futures.add(pool.submit(() -> {
                    try (NetClient nc = NetClient.connect("127.0.0.1", port)) {
                        start.await();
                        for (int i = 0; i < perClient; i++) {
                            long id = base + i;
                            ResultPacket r = nc.execute("INSERT INTO t VALUES (" + id + ", 'v" + id + "')");
                            assertEquals("insert " + id + " should be OK: " + r.errorMessage(),
                                    ResultPacket.Kind.OK, r.kind());
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(ie);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
            pool.shutdown();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));

            try (NetClient check = NetClient.connect("127.0.0.1", port)) {
                ResultPacket cnt = check.execute("SELECT COUNT(*) FROM t");
                assertEquals(ResultPacket.Kind.QUERY, cnt.kind());
                assertEquals(total, ((Long) cnt.rows().get(0)[0]).longValue());

                ResultPacket spot = check.execute("SELECT v FROM t WHERE id = " + (total / 2));
                assertEquals(1, spot.rows().size());
                assertEquals("v" + (total / 2), spot.rows().get(0)[0]);
            }
        }
    }

    /** 并发写同一 PK：无死锁、无挂起，全部成功或冲突报错，至少一次提交成功。 */
    @Test
    public void testConcurrentWritesSamePk() throws Exception {
        try (DatabaseServer server = startServer()) {
            int port = server.port();
            try (NetClient setup = NetClient.connect("127.0.0.1", port)) {
                setup.execute("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))");
                setup.execute("INSERT INTO t VALUES (1, 'seed')");
            }

            int clients = 8;
            ExecutorService pool = Executors.newFixedThreadPool(clients);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();
            AtomicInteger ok = new AtomicInteger();
            AtomicInteger errors = new AtomicInteger();
            for (int c = 0; c < clients; c++) {
                final long val = 100 + c;
                futures.add(pool.submit(() -> {
                    try (NetClient nc = NetClient.connect("127.0.0.1", port)) {
                        start.await();
                        ResultPacket r = nc.execute("UPDATE t SET v = 'w" + val + "' WHERE id = 1");
                        if (r.kind() == ResultPacket.Kind.OK) {
                            ok.incrementAndGet();
                        } else {
                            // CommitConflictException/LockTimeoutException → ERROR 包
                            errors.incrementAndGet();
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(ie);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(60, TimeUnit.SECONDS); // 无死锁：全部线程完成
            }
            pool.shutdown();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));

            assertTrue("至少一次提交成功，ok=" + ok.get(), ok.get() >= 1);
            assertEquals("全部响应为 OK 或 ERROR", clients, ok.get() + errors.get());

            // 最终值应为某成功提交者的值
            try (NetClient check = NetClient.connect("127.0.0.1", port)) {
                ResultPacket sel = check.execute("SELECT v FROM t WHERE id = 1");
                assertEquals(1, sel.rows().size());
                String v = (String) sel.rows().get(0)[0];
                assertTrue("最终值应来自某提交者: " + v, v.startsWith("w"));
            }
        }
    }

    /** 单连接跨多轮 BEGIN/INSERT/COMMIT：事务隔离在多次 round-trip 间保持。 */
    @Test
    public void testSessionPersistenceAcrossRoundTrips() throws Exception {
        try (DatabaseServer server = startServer()) {
            int port = server.port();
            try (NetClient c = NetClient.connect("127.0.0.1", port)) {
                c.execute("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))");

                // 第一笔事务：提交
                c.execute("BEGIN");
                c.execute("INSERT INTO t VALUES (1, 'one')");
                assertEquals(1L, c.execute("SELECT COUNT(*) FROM t").rows().get(0)[0]); // read-your-writes
                c.execute("COMMIT");

                // 第二笔事务：插入后回滚
                c.execute("BEGIN");
                c.execute("INSERT INTO t VALUES (2, 'two')");
                c.execute("ROLLBACK");

                // 第三笔事务：插入并提交
                c.execute("BEGIN");
                c.execute("INSERT INTO t VALUES (3, 'three')");
                c.execute("COMMIT");

                // 最终：1 和 3 在，2 被回滚
                ResultPacket sel = c.execute("SELECT id FROM t ORDER BY id");
                assertEquals(2, sel.rows().size());
                assertEquals(1L, sel.rows().get(0)[0]);
                assertEquals(3L, sel.rows().get(1)[0]);
            }
        }
    }

    /** 服务器 close 后端口释放，可用同一端口起新实例。 */
    @Test
    public void testServerCloseReleasesPort() throws Exception {
        DatabaseServer s1 = new DatabaseServer("127.0.0.1", 0, temp.newFolder("s1").toPath(), RowMvccEngine.ENGINE_NAME);
        s1.start();
        int port = s1.port();
        try (NetClient c = NetClient.connect("127.0.0.1", port)) {
            assertEquals(ResultPacket.Kind.OK, c.execute("CREATE TABLE ping (id BIGINT NOT NULL, PRIMARY KEY (id))").kind());
            assertEquals(ResultPacket.Kind.OK, c.execute("INSERT INTO ping VALUES (1)").kind());
        }
        s1.close();

        // 同一端口可重新绑定
        DatabaseServer s2 = new DatabaseServer("127.0.0.1", port, temp.newFolder("s2").toPath(), RowMvccEngine.ENGINE_NAME);
        s2.start();
        try {
            assertEquals(port, s2.port());
            try (NetClient c = NetClient.connect("127.0.0.1", port)) {
                assertEquals(ResultPacket.Kind.OK, c.execute("CREATE TABLE ping2 (id BIGINT NOT NULL, PRIMARY KEY (id))").kind());
                assertEquals(ResultPacket.Kind.OK, c.execute("INSERT INTO ping2 VALUES (1)").kind());
                ResultPacket sel = c.execute("SELECT COUNT(*) FROM ping2");
                assertEquals(1L, sel.rows().get(0)[0]);
            }
        } finally {
            s2.close();
        }
    }
}
