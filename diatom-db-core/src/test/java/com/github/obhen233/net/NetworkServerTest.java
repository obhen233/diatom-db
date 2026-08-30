package com.github.obhen233.net;

import com.github.obhen233.common.Config;
import com.github.obhen233.engine.row.RowMvccEngine;
import com.github.obhen233.net.client.NetClient;
import com.github.obhen233.net.protocol.ResultPacket;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P10 端到端测试：DatabaseServer + NetClient 全链路。
 * <p>
 * 覆盖：CRUD 往返、DML affectedRows、坏 SQL 行列号、缺表错误、~100KB 大 SQL 往返、
 * 会话事务（ROLLBACK/COMMIT 隔离）、无 BEGIN 时 COMMIT 报错、跨连接隔离
 * （未提交对其它连接不可见、提交后可见）、并发多连接。
 */
public class NetworkServerTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private DatabaseServer server;
    private int port;

    @Before
    public void setUp() throws Exception {
        server = new DatabaseServer("127.0.0.1", 0, temp.newFolder("db").toPath(), RowMvccEngine.ENGINE_NAME);
        server.start();
        port = server.port();
    }

    @After
    public void tearDown() {
        server.close();
    }

    // ==================== CRUD ====================

    @Test
    public void testCreateInsertSelect() throws Exception {
        try (NetClient c = NetClient.connect("127.0.0.1", port)) {
            ResultPacket cr = c.execute("CREATE TABLE users (id BIGINT NOT NULL, name VARCHAR NOT NULL, age INT, PRIMARY KEY (id))");
            assertEquals(ResultPacket.Kind.OK, cr.kind());
            assertEquals(0, cr.affectedRows());
            assertTrue(cr.message().contains("CREATE TABLE"));

            ResultPacket ins = c.execute("INSERT INTO users VALUES (1, 'Alice', 30), (2, 'Bob', 25)");
            assertEquals(ResultPacket.Kind.OK, ins.kind());
            assertEquals(2, ins.affectedRows());

            ResultPacket sel = c.execute("SELECT id, name FROM users ORDER BY id");
            assertEquals(ResultPacket.Kind.QUERY, sel.kind());
            assertEquals(2, sel.rows().size());
            assertEquals("id", sel.columns().get(0));
            assertEquals("name", sel.columns().get(1));
            assertEquals(1L, sel.rows().get(0)[0]);
            assertEquals("Alice", sel.rows().get(0)[1]);
            assertEquals(2L, sel.rows().get(1)[0]);
        }
    }

    @Test
    public void testDmlAffectedRows() throws Exception {
        try (NetClient c = NetClient.connect("127.0.0.1", port)) {
            c.execute("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))");
            c.execute("INSERT INTO t VALUES (1, 'a'), (2, 'b'), (3, 'c')");

            ResultPacket upd = c.execute("UPDATE t SET v = 'x' WHERE id <= 2");
            assertEquals(ResultPacket.Kind.OK, upd.kind());
            assertEquals(2, upd.affectedRows());

            ResultPacket del = c.execute("DELETE FROM t WHERE id = 3");
            assertEquals(ResultPacket.Kind.OK, del.kind());
            assertEquals(1, del.affectedRows());

            ResultPacket sel = c.execute("SELECT COUNT(*) FROM t");
            assertEquals(2L, sel.rows().get(0)[0]);
        }
    }

    @Test
    public void testQueryMessageAndEmptySet() throws Exception {
        try (NetClient c = NetClient.connect("127.0.0.1", port)) {
            c.execute("CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))");
            ResultPacket sel = c.execute("SELECT id FROM t WHERE id > 100");
            assertEquals(ResultPacket.Kind.QUERY, sel.kind());
            assertEquals(0, sel.rows().size());
        }
    }

    @Test
    public void testListTables() throws Exception {
        try (NetClient c = NetClient.connect("127.0.0.1", port)) {
            // 空库 → 空表清单
            ResultPacket r0 = c.listTables();
            assertEquals(ResultPacket.Kind.QUERY, r0.kind());
            assertEquals(1, r0.columns().size());
            assertEquals("TABLE_NAME", r0.columns().get(0));
            assertEquals(0, r0.rows().size());

            c.execute("CREATE TABLE zeta (id BIGINT NOT NULL, PRIMARY KEY (id))");
            c.execute("CREATE TABLE alpha (id BIGINT NOT NULL, PRIMARY KEY (id))");

            // 表清单：字母序
            ResultPacket r = c.listTables();
            assertEquals(ResultPacket.Kind.QUERY, r.kind());
            assertEquals(2, r.rows().size());
            assertEquals("alpha", r.rows().get(0)[0]);
            assertEquals("zeta", r.rows().get(1)[0]);
        }
    }

    // ==================== 错误 ====================

    @Test
    public void testBadSqlErrorWithLineCol() throws Exception {
        try (NetClient c = NetClient.connect("127.0.0.1", port)) {
            ResultPacket r = c.execute("SELECT FROM nope");
            assertEquals(ResultPacket.Kind.ERROR, r.kind());
            assertTrue("解析错误应带行列号: line=" + r.errorLine() + " col=" + r.errorCol(),
                    r.errorLine() >= 1 && r.errorCol() >= 1);
            assertTrue(r.errorMessage().contains("line"));
        }
    }

    @Test
    public void testMissingTableError() throws Exception {
        try (NetClient c = NetClient.connect("127.0.0.1", port)) {
            ResultPacket r = c.execute("SELECT * FROM no_such_table");
            assertEquals(ResultPacket.Kind.ERROR, r.kind());
            assertTrue(r.errorMessage().contains("no such table"));
        }
    }

    /** P29 错误码：重复主键 INSERT 应报告 DUPLICATE_KEY(2005) 而非 INTERNAL_ERROR。 */
    @Test
    public void testDuplicateKeyErrorCode() throws Exception {
        try (NetClient c = NetClient.connect("127.0.0.1", port)) {
            c.execute("CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))");
            assertEquals(ResultPacket.Kind.OK, c.execute("INSERT INTO t VALUES (1)").kind());
            ResultPacket r = c.execute("INSERT INTO t VALUES (1)");
            assertEquals(ResultPacket.Kind.ERROR, r.kind());
            assertEquals(com.github.obhen233.type.errorcode.ErrorCode.DUPLICATE_KEY.code(), r.errorCode());
            assertTrue("msg should mention duplicate: " + r.errorMessage(),
                    r.errorMessage().toLowerCase(java.util.Locale.ROOT).contains("duplicate"));
        }
    }

    // ==================== 大 payload ====================

    @Test
    public void testLargeSqlRoundtrip() throws Exception {
        try (NetClient c = NetClient.connect("127.0.0.1", port)) {
            c.execute("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 100_000; i++) {
                sb.append((char) ('a' + (i % 26)));
            }
            String big = sb.toString(); // ~100KB
            ResultPacket ins = c.execute("INSERT INTO t VALUES (1, '" + big + "')");
            assertEquals(ResultPacket.Kind.OK, ins.kind());

            ResultPacket sel = c.execute("SELECT v FROM t WHERE id = 1");
            assertEquals(ResultPacket.Kind.QUERY, sel.kind());
            assertEquals(big, sel.rows().get(0)[0]);
        }
    }

    // ==================== 会话事务 ====================

    @Test
    public void testSessionTransactionRollback() throws Exception {
        try (NetClient c = NetClient.connect("127.0.0.1", port)) {
            c.execute("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))");
            assertEquals(ResultPacket.Kind.OK, c.execute("BEGIN").kind());

            ResultPacket ins = c.execute("INSERT INTO t VALUES (1, 'in-txn')");
            assertEquals(ResultPacket.Kind.OK, ins.kind());

            // 同一连接内可见（read-your-writes）
            ResultPacket sel = c.execute("SELECT v FROM t WHERE id = 1");
            assertEquals("in-txn", sel.rows().get(0)[0]);

            assertEquals(ResultPacket.Kind.OK, c.execute("ROLLBACK").kind());

            // 回滚后消失
            ResultPacket after = c.execute("SELECT v FROM t WHERE id = 1");
            assertEquals(0, after.rows().size());
        }
    }

    @Test
    public void testSessionTransactionCommit() throws Exception {
        try (NetClient c = NetClient.connect("127.0.0.1", port)) {
            c.execute("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))");
            c.execute("BEGIN");
            c.execute("INSERT INTO t VALUES (1, 'committed')");
            c.execute("COMMIT");

            ResultPacket sel = c.execute("SELECT v FROM t WHERE id = 1");
            assertEquals(1, sel.rows().size());
            assertEquals("committed", sel.rows().get(0)[0]);
        }
    }

    @Test
    public void testCommitWithoutBeginError() throws Exception {
        try (NetClient c = NetClient.connect("127.0.0.1", port)) {
            c.execute("CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))");
            ResultPacket r = c.execute("COMMIT");
            assertEquals(ResultPacket.Kind.ERROR, r.kind());
            assertTrue("应报 no active transaction: " + r.errorMessage(),
                    r.errorMessage().contains("no active transaction"));
        }
    }

    /** 跨连接隔离：A 未提交 → B 不可见；A 提交 → B 可见。 */
    @Test
    public void testCrossConnectionIsolation() throws Exception {
        try (NetClient a = NetClient.connect("127.0.0.1", port);
             NetClient b = NetClient.connect("127.0.0.1", port)) {
            a.execute("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))");
            a.execute("BEGIN");
            a.execute("INSERT INTO t VALUES (1, 'uncommitted')");

            // B 看不到 A 的未提交行
            ResultPacket rb = b.execute("SELECT COUNT(*) FROM t");
            assertEquals(0L, rb.rows().get(0)[0]);

            a.execute("COMMIT");

            // A 提交后 B 可见
            rb = b.execute("SELECT COUNT(*) FROM t");
            assertEquals(1L, rb.rows().get(0)[0]);
        }
    }

    // ==================== 并发多连接 ====================

    /** 20 个线程各连独立 client，建表/插行/查回，全部成功且 rowCount 正确。 */
    @Test
    public void testConcurrentConnections() throws Exception {
        int n = 20;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            final int idx = i;
            futures.add(pool.submit(() -> {
                try (NetClient c = NetClient.connect("127.0.0.1", port)) {
                    start.await();
                    String tbl = "t" + idx;
                    ResultPacket cr = c.execute("CREATE TABLE " + tbl + " (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))");
                    assertEquals(ResultPacket.Kind.OK, cr.kind());
                    for (int k = 0; k < 5; k++) {
                        ResultPacket ins = c.execute("INSERT INTO " + tbl + " VALUES (" + k + ", 'r" + k + "')");
                        assertEquals(ResultPacket.Kind.OK, ins.kind());
                    }
                    ResultPacket sel = c.execute("SELECT COUNT(*) FROM " + tbl);
                    assertEquals(ResultPacket.Kind.QUERY, sel.kind());
                    assertEquals(5L, sel.rows().get(0)[0]);
                    return null;
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(ie);
                }
            }));
        }
        start.countDown();
        for (Future<?> f : futures) {
            f.get(30, TimeUnit.SECONDS);
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
    }

    // ==================== #28 连接上限 + 空闲超时 ====================

    /** 连接上限：第 max+1 个连接被拒（ERROR 包或连接关闭）。 */
    @Test
    public void testMaxConnectionsRejected() throws Exception {
        server.close();
        Config cfg = new Config();
        cfg.set(DatabaseServer.KEY_MAX_CONNECTIONS, 2);
        server = new DatabaseServer("127.0.0.1", 0, temp.newFolder("db-max").toPath(),
                RowMvccEngine.ENGINE_NAME, null, cfg);
        server.start();
        port = server.port();

        try (NetClient a = NetClient.connect("127.0.0.1", port);
             NetClient b = NetClient.connect("127.0.0.1", port)) {
            // 前两个连接正常工作（round-trip 确保服务端已计数）
            assertEquals(ResultPacket.Kind.QUERY, a.listTables().kind());
            assertEquals(ResultPacket.Kind.QUERY, b.listTables().kind());

            // 第 3 个连接：要么收到 "too many connections" ERROR 包，要么被服务端直接关闭
            try (NetClient c = NetClient.connect("127.0.0.1", port)) {
                ResultPacket r = c.listTables();
                assertEquals(ResultPacket.Kind.ERROR, r.kind());
                assertTrue(r.errorMessage().contains("too many connections"));
            } catch (IOException e) {
                // 服务端在写 ERROR 前关闭了连接：EOF/重置，同样视为被拒
            }
        }
    }

    /** 空闲读超时：超时后连接被服务端关闭（后续读抛 IOException）。 */
    @Test
    public void testIdleTimeoutClosesConnection() throws Exception {
        server.close();
        Config cfg = new Config();
        cfg.set(DatabaseServer.KEY_IDLE_TIMEOUT_SECONDS, 1);
        server = new DatabaseServer("127.0.0.1", 0, temp.newFolder("db-idle").toPath(),
                RowMvccEngine.ENGINE_NAME, null, cfg);
        server.start();
        port = server.port();

        try (NetClient c = NetClient.connect("127.0.0.1", port)) {
            assertEquals(ResultPacket.Kind.QUERY, c.listTables().kind());
            // 空闲 > 1s：IdleStateHandler 触发 → 服务端关连接
            Thread.sleep(2500);
            try {
                c.listTables();
                fail("expected connection closed by idle timeout");
            } catch (IOException e) {
                // 期望：EOF / connection closed
            }
        }
    }
}
