package com.github.obhen233.jdbc;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P13 JDBC 入口认证测试：user/password 属性首语句自动 LOGIN；匿名在有用户后报
 * "authentication required"；授权用户可读、无权限写被拒；错误密码首语句被拒。
 * <p>
 * 使用 row_disk 引擎使 auth.bin 落盘 → 多个连接共享同一权限目录（row_mvcc 的认证目录在
 * 内存、按 Executor 隔离，跨连接不可见）。
 */
public class JdbcAuthTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private String url() throws Exception {
        return "jdbc:diatom:embedded:" + temp.getRoot().toPath().resolve("db").toAbsolutePath();
    }

    private Connection connect(String user, String password, String engine) throws Exception {
        Properties props = new Properties();
        props.setProperty("engine", engine == null ? "row_disk" : engine);
        if (user != null) {
            props.setProperty("user", user);
        }
        if (password != null) {
            props.setProperty("password", password);
        }
        return DriverManager.getConnection(url(), props);
    }

    private static void exec(Connection c, String sql) throws Exception {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    /** 引导：匿名建表插行 + 建 root/角色/授权/建 alice，root 全局 ALL。 */
    private static void bootstrap(String dbPath) throws Exception {
        Properties props = new Properties();
        props.setProperty("engine", "row_disk");
        try (Connection c = DriverManager.getConnection("jdbc:diatom:embedded:" + dbPath, props)) {
            exec(c, "CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id))");
            exec(c, "INSERT INTO t VALUES (1, 'a'), (2, 'b')");
            exec(c, "CREATE USER 'root' PASSWORD 'secret'");
            exec(c, "LOGIN 'root' PASSWORD 'secret'");
            exec(c, "CREATE ROLE 'admin'");
            exec(c, "GRANT ALL ON * TO 'admin'");
            exec(c, "GRANT 'admin' TO 'root'");
            exec(c, "CREATE USER 'alice' PASSWORD 'apass'");
            exec(c, "CREATE ROLE 'reader'");
            exec(c, "GRANT SELECT ON t TO 'reader'");
            exec(c, "GRANT 'reader' TO 'alice'");
            exec(c, "LOGOUT");
        }
    }

    private static void expectSqlError(Statement s, String sql, String msgPart) {
        try {
            s.execute(sql);
            fail("expected SQLException for: " + sql);
        } catch (SQLException e) {
            if (msgPart != null) {
                assertTrue("message should contain '" + msgPart + "': " + e.getMessage(),
                        e.getMessage().contains(msgPart));
            }
        }
    }

    @Test
    public void testAnonymousRejectedAfterUsersExist() throws Exception {
        bootstrap(temp.getRoot().toPath().resolve("db").toAbsolutePath().toString());
        try (Connection c = connect(null, null, "row_disk");
             Statement s = c.createStatement()) {
            expectSqlError(s, "SELECT id FROM t", "authentication required");
        }
    }

    @Test
    public void testAuthorizedUserCanReadCannotWrite() throws Exception {
        bootstrap(temp.getRoot().toPath().resolve("db").toAbsolutePath().toString());
        try (Connection c = connect("alice", "apass", "row_disk");
             Statement s = c.createStatement()) {
            // 首语句触发自动 LOGIN 'alice'
            ResultSet rs = s.executeQuery("SELECT id, v FROM t ORDER BY id");
            assertTrue(rs.next());
            assertEquals(1L, rs.getLong(1));
            assertTrue(rs.next());
            assertEquals(2L, rs.getLong(1));
            assertTrue(!rs.next());
            // 无 INSERT 权限被拒
            expectSqlError(s, "INSERT INTO t VALUES (3, 'c')", "permission denied");
        }
    }

    @Test
    public void testWrongPasswordFailsOnFirstStatement() throws Exception {
        bootstrap(temp.getRoot().toPath().resolve("db").toAbsolutePath().toString());
        try (Connection c = connect("alice", "wrongpass", "row_disk");
             Statement s = c.createStatement()) {
            expectSqlError(s, "SELECT id FROM t", "invalid user or password");
        }
    }

    @Test
    public void testAutoLoginSentOnlyOnce() throws Exception {
        bootstrap(temp.getRoot().toPath().resolve("db").toAbsolutePath().toString());
        try (Connection c = connect("alice", "apass", "row_disk");
             Statement s = c.createStatement()) {
            s.executeQuery("SELECT id FROM t").close();
            // 第二次查询不再重复 LOGIN（重复 LOGIN 幂等不报错，这里验证可继续执行）
            try (ResultSet rs = s.executeQuery("SELECT v FROM t WHERE id = 1")) {
                assertTrue(rs.next());
                assertEquals("a", rs.getString(1));
            }
        }
    }
}
