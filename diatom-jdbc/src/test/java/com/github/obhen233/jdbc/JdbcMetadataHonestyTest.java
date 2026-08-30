package com.github.obhen233.jdbc;

import com.github.obhen233.engine.row.RowDiskEngine;
import com.github.obhen233.net.DatabaseServer;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * JDBC 元数据诚实化（#18）：{@link DatabaseMetaData} 能力标志须与驱动/引擎实际行为一致。
 * <p>
 * 覆盖：ALTER 能力按引擎（默认 row_mvcc 不支持 → false + 实际 ALTER 抛错；row_disk 支持 →
 * true + 实际生效；远程无引擎自省保守 false）、NULL 升序最低、标识符统一小写且大小写不敏感、
 * DDL 隐式提交（事务内 DDL 后 commit 为 no-op，之前 DML 已持久）、匿名/凭据 getUserName、
 * catalog 限定名、存储过程与多结果集能力。
 */
public class JdbcMetadataHonestyTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private Connection conn;
    private DatabaseServer server;

    @After
    public void tearDown() throws Exception {
        if (conn != null && !conn.isClosed()) {
            conn.close();
        }
        if (server != null) {
            server.close();
        }
    }

    /** 嵌入式连接：engine=null 时默认 row_mvcc。 */
    private Connection connect(Properties props) throws Exception {
        Class.forName("com.github.obhen233.jdbc.DiatomDriver");
        return DriverManager.getConnection(
                "jdbc:diatom:" + temp.newFolder().toPath().toAbsolutePath(), props);
    }

    private static Properties props(String engine) {
        Properties p = new Properties();
        if (engine != null) {
            p.setProperty("engine", engine);
        }
        return p;
    }

    // ==================== ALTER 能力按引擎 ====================

    @Test
    public void testDefaultEngineDoesNotSupportAlter() throws Exception {
        conn = connect(props(null)); // row_mvcc
        DatabaseMetaData md = conn.getMetaData();
        assertFalse("row_mvcc 无 ALTER", md.supportsAlterTableWithAddColumn());
        assertFalse(md.supportsAlterTableWithDropColumn());

        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, v INT, PRIMARY KEY (id))");
            try {
                st.executeUpdate("ALTER TABLE t ADD COLUMN extra VARCHAR");
                fail("expected SQLException: row_mvcc has no ALTER");
            } catch (SQLException e) {
                assertTrue("msg: " + e.getMessage(), e.getMessage().contains("alterTable not supported"));
            }
        }
    }

    @Test
    public void testRowDiskSupportsAlter() throws Exception {
        conn = connect(props(RowDiskEngine.ENGINE_NAME));
        DatabaseMetaData md = conn.getMetaData();
        assertTrue(md.supportsAlterTableWithAddColumn());
        assertTrue(md.supportsAlterTableWithDropColumn());

        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, v INT, PRIMARY KEY (id))");
            st.executeUpdate("INSERT INTO t VALUES (1, 10)");
            st.executeUpdate("ALTER TABLE t ADD COLUMN extra VARCHAR");
            st.executeUpdate("UPDATE t SET extra = 'x' WHERE id = 1");
            try (ResultSet rs = st.executeQuery("SELECT extra FROM t WHERE id = 1")) {
                assertTrue(rs.next());
                assertEquals("x", rs.getString(1));
            }
            st.executeUpdate("ALTER TABLE t DROP COLUMN extra");
            try (ResultSet rs = st.executeQuery("SELECT * FROM t WHERE id = 1")) {
                assertTrue(rs.next());
                assertEquals(1L, rs.getLong("id"));
                assertEquals(10L, rs.getLong("v"));
            }
        }
    }

    @Test
    public void testRemoteReportsNoAlter() throws Exception {
        // 服务端即便用 row_disk，远程协议无引擎自省 → 保守 false
        server = new DatabaseServer("127.0.0.1", 0, temp.newFolder().toPath(),
                RowDiskEngine.ENGINE_NAME);
        server.start();
        Class.forName("com.github.obhen233.jdbc.DiatomDriver");
        conn = DriverManager.getConnection("jdbc:diatom://127.0.0.1:" + server.port());
        assertFalse("远程保守 false", conn.getMetaData().supportsAlterTableWithAddColumn());
        assertFalse(conn.getMetaData().supportsAlterTableWithDropColumn());
    }

    // ==================== NULL 排序 ====================

    @Test
    public void testNullSortsLow() throws Exception {
        conn = connect(props(null));
        DatabaseMetaData md = conn.getMetaData();
        assertTrue(md.nullsAreSortedLow());
        assertFalse(md.nullsAreSortedHigh());

        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE nt (id BIGINT NOT NULL, v INT, PRIMARY KEY (id))");
            st.executeUpdate("INSERT INTO nt VALUES (1, 5), (2, NULL), (3, 1)");
            try (ResultSet rs = st.executeQuery("SELECT v FROM nt ORDER BY v ASC")) {
                assertTrue(rs.next());
                assertNull("NULL 升序排最前", rs.getObject(1));
                assertTrue(rs.next());
                assertEquals(1L, rs.getLong(1));
                assertTrue(rs.next());
                assertEquals(5L, rs.getLong(1));
                assertFalse(rs.next());
            }
        }
    }

    // ==================== 标识符大小写 ====================

    @Test
    public void testIdentifiersLowercaseCaseInsensitive() throws Exception {
        conn = connect(props(null));
        DatabaseMetaData md = conn.getMetaData();
        assertFalse(md.supportsMixedCaseIdentifiers());
        assertFalse(md.supportsMixedCaseQuotedIdentifiers());
        assertTrue(md.storesLowerCaseIdentifiers());
        assertTrue(md.storesLowerCaseQuotedIdentifiers());

        try (Statement st = conn.createStatement()) {
            // 反引号转义的表/列名同样归一化为小写
            st.executeUpdate("CREATE TABLE `MyTable` (`Id` BIGINT NOT NULL, `Name` VARCHAR, PRIMARY KEY (`Id`))");
            st.executeUpdate("INSERT INTO mytable (id, name) VALUES (1, 'x')");
            try (ResultSet rs = st.executeQuery("SELECT ID, NAME FROM MYTABLE")) {
                assertTrue(rs.next());
                assertEquals(1L, rs.getLong(1));
                assertEquals("x", rs.getString(2));
            }
            // getTables 报告小写表名
            try (ResultSet rs = md.getTables(null, null, "%", null)) {
                boolean found = false;
                while (rs.next()) {
                    if ("mytable".equals(rs.getString("TABLE_NAME"))) {
                        found = true;
                    }
                }
                assertTrue("getTables 报告小写表名", found);
            }
        }
    }

    // ==================== DDL 隐式提交 ====================

    @Test
    public void testDdlImplicitlyCommitsAndCommitIsNoop() throws Exception {
        conn = connect(props(null));
        DatabaseMetaData md = conn.getMetaData();
        assertTrue(md.dataDefinitionCausesTransactionCommit());

        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))");
            conn.setAutoCommit(false);
            st.executeUpdate("INSERT INTO t VALUES (1)");
            // 事务内 DDL → 隐式提交之前的 INSERT（MySQL 语义）
            st.executeUpdate("CREATE TABLE other (id BIGINT NOT NULL, PRIMARY KEY (id))");
            conn.commit(); // 服务端事务已结束 → JDBC 层 no-op，不抛 "no active transaction"
            conn.setAutoCommit(true);
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t")) {
                assertTrue(rs.next());
                assertEquals("INSERT 未被回滚", 1L, rs.getLong(1));
            }
        }
    }

    // ==================== getUserName ====================

    @Test
    public void testGetUserNameAnonymousAndCredentialed() throws Exception {
        conn = connect(props(null));
        assertEquals("匿名返回空串", "", conn.getMetaData().getUserName());

        conn.close();
        Properties p = props(null);
        p.setProperty("user", "alice");
        conn = connect(p);
        assertEquals("配置 user 反映凭据", "alice", conn.getMetaData().getUserName());
    }

    // ==================== 其它能力标志 ====================

    @Test
    public void testStoredProceduresAndResultSetCapabilities() throws Exception {
        conn = connect(props(null));
        DatabaseMetaData md = conn.getMetaData();
        // P21 CALL 经 Statement 可用；无 CallableStatement 多结果集
        assertTrue(md.supportsStoredProcedures());
        assertFalse(md.supportsMultipleOpenResults());
    }

    @Test
    public void testCatalogsInDataManipulation() throws Exception {
        // 多库需持久化引擎（row_disk）
        conn = connect(props(RowDiskEngine.ENGINE_NAME));
        DatabaseMetaData md = conn.getMetaData();
        assertTrue("P28 db.table 可在 DML 中使用", md.supportsCatalogsInDataManipulation());

        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE DATABASE app");
            st.executeUpdate("CREATE TABLE app.t (id BIGINT NOT NULL, PRIMARY KEY (id))");
            st.executeUpdate("INSERT INTO app.t VALUES (7)");
            try (ResultSet rs = st.executeQuery("SELECT id FROM app.t")) {
                assertTrue(rs.next());
                assertEquals(7L, rs.getLong(1));
            }
        }
    }
}
