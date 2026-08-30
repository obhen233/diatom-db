package com.github.obhen233.net;

import com.github.obhen233.engine.row.RowDiskEngine;
import com.github.obhen233.net.client.NetClient;
import com.github.obhen233.net.protocol.ResultPacket;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;

/**
 * B7 回归测试：row_disk 会话级事务隔离（对齐 row_mvcc）。
 * <p>
 * 修复前：引擎级单一 overlay/activeTxId，会话 A 的 BEGIN 会让会话 B 的自动提交 DML
 * 被吸收进 A 的事务 overlay（数据串扰），B 的 BEGIN 抛 "transaction already active"。
 * 修复后：每连接独立 {@code RowDiskTx}（经 {@code runInSession} 绑定），互不干扰。
 * <p>
 * 覆盖：自动提交不被其它会话事务吸收 / 两会话可同时持有事务 / 断开回滚只作用本会话。
 */
public class NetworkRowDiskSessionTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private DatabaseServer startServer() throws Exception {
        DatabaseServer s = new DatabaseServer("127.0.0.1", 0, temp.newFolder("db").toPath(), RowDiskEngine.ENGINE_NAME);
        s.start();
        return s;
    }

    /** 会话 A 持事务期间，会话 B 的自动提交 INSERT 独立落盘；A 回滚不影响 B 的行。 */
    @Test
    public void testAutocommitNotAbsorbedIntoOtherSessionTx() throws Exception {
        try (DatabaseServer server = startServer()) {
            int port = server.port();
            try (NetClient a = NetClient.connect("127.0.0.1", port);
                 NetClient b = NetClient.connect("127.0.0.1", port)) {
                assertEquals(ResultPacket.Kind.OK,
                        a.execute("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))").kind());

                assertEquals(ResultPacket.Kind.OK, a.execute("BEGIN").kind());
                assertEquals(ResultPacket.Kind.OK, a.execute("INSERT INTO t VALUES (1, 'a1')").kind());

                // 修复前：B 的自动提交 INSERT 被吸入 A 的 overlay（WAL 记 A 的事务号）
                ResultPacket bInsert = b.execute("INSERT INTO t VALUES (2, 'b2')");
                assertEquals("session B autocommit must be OK: " + bInsert.errorMessage(),
                        ResultPacket.Kind.OK, bInsert.kind());

                assertEquals(ResultPacket.Kind.OK, a.execute("ROLLBACK").kind());

                // B 的行已独立提交 → 仍在；A 的事务行被回滚 → 不在
                ResultPacket sel = b.execute("SELECT id FROM t ORDER BY id");
                assertEquals(1, sel.rows().size());
                assertEquals(2L, sel.rows().get(0)[0]);
            }
        }
    }

    /** 两个会话可同时各自持有事务并分别提交。 */
    @Test
    public void testConcurrentTransactionsIndependent() throws Exception {
        try (DatabaseServer server = startServer()) {
            int port = server.port();
            try (NetClient a = NetClient.connect("127.0.0.1", port);
                 NetClient b = NetClient.connect("127.0.0.1", port)) {
                assertEquals(ResultPacket.Kind.OK,
                        a.execute("CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))").kind());

                ResultPacket aBegin = a.execute("BEGIN");
                assertEquals("session A BEGIN: " + aBegin.errorMessage(), ResultPacket.Kind.OK, aBegin.kind());
                assertEquals(ResultPacket.Kind.OK, a.execute("INSERT INTO t VALUES (1)").kind());

                // 修复前：B 的 BEGIN 抛 "transaction already active"
                ResultPacket bBegin = b.execute("BEGIN");
                assertEquals("session B BEGIN must not see session A's tx: " + bBegin.errorMessage(),
                        ResultPacket.Kind.OK, bBegin.kind());
                assertEquals(ResultPacket.Kind.OK, b.execute("INSERT INTO t VALUES (2)").kind());

                assertEquals(ResultPacket.Kind.OK, a.execute("COMMIT").kind());
                assertEquals(ResultPacket.Kind.OK, b.execute("COMMIT").kind());

                ResultPacket sel = b.execute("SELECT id FROM t ORDER BY id");
                assertEquals(2, sel.rows().size());
                assertEquals(1L, sel.rows().get(0)[0]);
                assertEquals(2L, sel.rows().get(1)[0]);
            }
        }
    }

    /** 会话 A 断开（未提交事务）只回滚 A 自己的行，B 的后续事务与自动提交不受影响。 */
    @Test
    public void testDisconnectRollbackScopedToSession() throws Exception {
        DatabaseServer server = startServer();
        try {
            int port = server.port();
            try (NetClient setup = NetClient.connect("127.0.0.1", port)) {
                assertEquals(ResultPacket.Kind.OK,
                        setup.execute("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))").kind());
            }

            // A 开启事务插入后直接断开（close 触发 rollbackSession）
            NetClient a = NetClient.connect("127.0.0.1", port);
            assertEquals(ResultPacket.Kind.OK, a.execute("BEGIN").kind());
            assertEquals(ResultPacket.Kind.OK, a.execute("INSERT INTO t VALUES (1, 'a1')").kind());
            a.close();

            // B 的自动提交与事务均正常，且看不到 A 的回滚残留
            try (NetClient b = NetClient.connect("127.0.0.1", port)) {
                assertEquals(ResultPacket.Kind.OK, b.execute("INSERT INTO t VALUES (2, 'b2')").kind());
                assertEquals(ResultPacket.Kind.OK, b.execute("BEGIN").kind());
                assertEquals(ResultPacket.Kind.OK, b.execute("INSERT INTO t VALUES (3, 'b3')").kind());
                assertEquals(ResultPacket.Kind.OK, b.execute("COMMIT").kind());

                ResultPacket sel = b.execute("SELECT id FROM t ORDER BY id");
                assertEquals(2, sel.rows().size());
                assertEquals(2L, sel.rows().get(0)[0]);
                assertEquals(3L, sel.rows().get(1)[0]);
            }
        } finally {
            server.close();
        }
    }
}
