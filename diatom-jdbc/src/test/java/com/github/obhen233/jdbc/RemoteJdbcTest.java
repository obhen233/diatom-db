package com.github.obhen233.jdbc;

import com.github.obhen233.engine.row.RowMvccEngine;
import com.github.obhen233.net.DatabaseServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.Properties;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P11 远程 JDBC 测试：jdbc:diatom://host:port 经 Netty 服务端全链路，与嵌入式语义一致。
 * <p>
 * 覆盖：CRUD、PreparedStatement（注入防护）、autoCommit=false 事务（回滚/提交/跨连接隔离）、
 * 表清单元数据（LIST_TABLES）、错误传播、隔离级别不可改、isValid。
 */
public class RemoteJdbcTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private DatabaseServer server;
    private int port;
    private Connection conn;

    @Before
    public void setUp() throws Exception {
        Class.forName("com.github.obhen233.jdbc.DiatomDriver");
        server = new DatabaseServer("127.0.0.1", 0, temp.newFolder("db").toPath(), RowMvccEngine.ENGINE_NAME);
        server.start();
        port = server.port();
        conn = DriverManager.getConnection("jdbc:diatom://127.0.0.1:" + port);
    }

    @After
    public void tearDown() throws Exception {
        if (conn != null && !conn.isClosed()) {
            conn.close();
        }
        if (server != null) {
            server.close();
        }
    }

    @Test
    public void testCharacterSetGbk() throws Exception {
        // P14 连接级字符集：character_set=GBK → 握手 → 服务端按 GBK 编解码，GBK 列数据往返正确
        Properties props = new Properties();
        props.setProperty("character_set", "GBK");
        try (Connection gbkConn = DriverManager.getConnection("jdbc:diatom://127.0.0.1:" + port, props);
             Statement st = gbkConn.createStatement()) {
            assertEquals(0, st.executeUpdate(
                    "CREATE TABLE g (id BIGINT NOT NULL, name VARCHAR(100) CHARACTER SET gbk, PRIMARY KEY (id))"));
            assertEquals(1, st.executeUpdate("INSERT INTO g VALUES (1, '\u4E2D\u6587')"));
            try (ResultSet rs = st.executeQuery("SELECT name FROM g")) {
                assertTrue(rs.next());
                assertEquals("\u4E2D\u6587", rs.getString(1));
            }
        }
    }

    @Test
    public void testDriverInfo() throws Exception {
        DatabaseMetaData md = conn.getMetaData();
        assertEquals("DiatomDB", md.getDatabaseProductName());
        assertEquals("jdbc:diatom://127.0.0.1:" + port, md.getURL());
        assertTrue(conn.isValid(1));
    }

    @Test
    public void testCrudOverNetwork() throws Exception {
        try (Statement st = conn.createStatement()) {
            assertEquals(0, st.executeUpdate(
                    "CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR NOT NULL, PRIMARY KEY (id))"));
            assertEquals(2, st.executeUpdate("INSERT INTO t VALUES (1, 'a'), (2, 'b')"));
            try (ResultSet rs = st.executeQuery("SELECT id, name FROM t ORDER BY id")) {
                assertTrue(rs.next());
                assertEquals(1L, rs.getLong(1));
                assertEquals("a", rs.getString(2));
                assertTrue(rs.next());
                assertEquals("b", rs.getString(2));
                assertFalse(rs.next());
            }
            assertEquals(1, st.executeUpdate("DELETE FROM t WHERE id = 2"));
        }
    }

    @Test
    public void testPreparedStatementInjectionSafeOverNetwork() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, note VARCHAR NOT NULL, PRIMARY KEY (id))");
        }
        String evil = "x'; DROP TABLE t; --";
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO t (id, note) VALUES (?, ?)")) {
            ps.setLong(1, 1);
            ps.setString(2, evil);
            ps.executeUpdate();
        }
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT note FROM t WHERE id = 1")) {
            assertTrue(rs.next());
            assertEquals(evil, rs.getString(1));
        }
    }

    @Test
    public void testTransactionRollbackOverNetwork() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))");
        }
        conn.setAutoCommit(false);
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("INSERT INTO t VALUES (1)");
        }
        conn.rollback();
        conn.setAutoCommit(true);
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t")) {
            assertTrue(rs.next());
            assertEquals(0L, rs.getLong(1));
        }
    }

    @Test
    public void testTransactionCommitOverNetwork() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))");
        }
        conn.setAutoCommit(false);
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("INSERT INTO t VALUES (1)");
        }
        conn.commit();
        conn.setAutoCommit(true);
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t")) {
            assertTrue(rs.next());
            assertEquals(1L, rs.getLong(1));
        }
    }

    @Test
    public void testListTablesOverNetwork() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE alpha (id BIGINT NOT NULL, PRIMARY KEY (id))");
            st.executeUpdate("CREATE TABLE beta (id BIGINT NOT NULL, PRIMARY KEY (id))");
        }
        try (ResultSet tables = conn.getMetaData().getTables(null, null, "%", null)) {
            boolean alpha = false;
            boolean beta = false;
            while (tables.next()) {
                String n = tables.getString("TABLE_NAME");
                if ("alpha".equals(n)) {
                    alpha = true;
                }
                if ("beta".equals(n)) {
                    beta = true;
                }
            }
            assertTrue("should list alpha", alpha);
            assertTrue("should list beta", beta);
        }
    }

    @Test
    public void testErrorPropagatesOverNetwork() throws Exception {
        try (Statement st = conn.createStatement()) {
            try {
                st.executeQuery("SELECT * FROM no_such_table");
                fail("should throw over the wire");
            } catch (SQLException e) {
                assertTrue(e.getMessage().contains("no such table"));
            }
        }
    }

    @Test
    public void testIsolationNotConfigurableRemotely() throws Exception {
        assertEquals(Connection.TRANSACTION_REPEATABLE_READ, conn.getTransactionIsolation());
        try {
            conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            fail("remote isolation should not be configurable");
        } catch (SQLFeatureNotSupportedException expected) {
            // expected
        }
    }

    @Test
    public void testConnectionClosedState() throws Exception {
        conn.close();
        assertTrue(conn.isClosed());
        try (Statement st = conn.createStatement()) {
            fail("closed connection should throw");
        } catch (SQLException e) {
            // expected
        }
    }

    // ==================== B13/B14 批次修复 ====================

    /** B13：远程 setNetworkTimeout/getNetworkTimeout 经 SO_TIMEOUT 往返；isValid(timeout) 校验有效。 */
    @Test
    public void testNetworkTimeoutRoundTrip() throws Exception {
        int old = conn.getNetworkTimeout();
        conn.setNetworkTimeout(null, 5000);
        assertEquals(5000, conn.getNetworkTimeout());
        conn.setNetworkTimeout(null, old);
        assertTrue(conn.isValid(1));
    }

    /** B14：远程服务端固定 RR（快照隔离）——显式设 RR 为 no-op 成功，其它级别拒绝。 */
    @Test
    public void testSetIsolationRRNoopRemotely() throws Exception {
        conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ); // 应成功 no-op
        assertEquals(Connection.TRANSACTION_REPEATABLE_READ, conn.getTransactionIsolation());
    }
}
