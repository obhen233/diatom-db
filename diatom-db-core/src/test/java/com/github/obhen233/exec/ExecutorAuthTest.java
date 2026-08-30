package com.github.obhen233.exec;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.row.RowMvccEngine;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P13 认证 / 授权 / RLS / 脱敏 端到端测试（SQL 级，row_mvcc 引擎）：
 * 登录/错误密码/认证必需、GRANT SELECT 生效与拒绝、列级权限裁剪与报错、RLS 行过滤
 * （含 UPDATE 扫描）、列脱敏不改底层存储、登出清会话。
 */
public class ExecutorAuthTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static RowMvccEngine openMvcc(Path dir) throws Exception {
        RowMvccEngine e = (RowMvccEngine) RowMvccEngine.factory().create();
        e.open(EngineContext.of(dir));
        return e;
    }

    private static void seedUsers(Executor ex) {
        ex.execute("CREATE TABLE users (id BIGINT NOT NULL, name VARCHAR NOT NULL, "
                + "dept VARCHAR, phone VARCHAR, PRIMARY KEY (id))");
        ex.execute("INSERT INTO users VALUES (1, 'Alice', 'sales', '13812348000'), "
                + "(2, 'Bob', 'eng', '13900001111'), "
                + "(3, 'Carol', 'sales', '13700002222')");
    }

    private static void seedOrders(Executor ex) {
        ex.execute("CREATE TABLE orders (id BIGINT NOT NULL, amount BIGINT NOT NULL, PRIMARY KEY (id))");
        ex.execute("INSERT INTO orders VALUES (1, 50), (2, 150), (3, 300)");
    }

    /** 引导：匿名建首个用户（无用户时放行）→ 登录 root → 建角色/用户/授权。 */
    private static void bootstrap(Executor ex) {
        ex.execute("CREATE USER 'root' PASSWORD 'rootpass'");
        ex.execute("LOGIN 'root' PASSWORD 'rootpass'");
        ex.execute("CREATE ROLE 'reader'");
        ex.execute("GRANT SELECT ON users TO 'reader'");
        ex.execute("CREATE USER 'alice' PASSWORD 'apass'");
        ex.execute("GRANT 'reader' TO 'alice'");
        ex.execute("LOGOUT");
    }

    private static void login(Executor ex, String user, String pass) {
        ex.execute("LOGIN '" + user + "' PASSWORD '" + pass + "'");
    }

    private static void expectSqlError(Executor ex, String sql, String msgPart) {
        try {
            ex.execute(sql);
            fail("expected SqlExecException for: " + sql);
        } catch (SqlExecException e) {
            if (msgPart != null) {
                assertTrue("message should contain '" + msgPart + "': " + e.getMessage(),
                        e.getMessage().contains(msgPart));
            }
        }
    }

    // ==================== 认证 ====================

    @Test
    public void testWrongPasswordRejected() throws Exception {
        RowMvccEngine e = openMvcc(temp.newFolder("badpass").toPath());
        try {
            Executor ex = new Executor(e);
            ex.execute("CREATE USER 'root' PASSWORD 'secret'");
            expectSqlError(ex, "LOGIN 'root' PASSWORD 'wrong'", "invalid user or password");
            expectSqlError(ex, "LOGIN 'ghost' PASSWORD 'x'", "invalid user or password");
        } finally {
            e.close();
        }
    }

    @Test
    public void testAuthenticationRequiredAfterUsersExist() throws Exception {
        RowMvccEngine e = openMvcc(temp.newFolder("authreq").toPath());
        try {
            Executor ex = new Executor(e);
            seedUsers(ex);
            ex.execute("CREATE USER 'root' PASSWORD 'secret'");
            // 已有用户 → 匿名数据语句被拒
            expectSqlError(ex, "SELECT id FROM users", "authentication required");
            expectSqlError(ex, "INSERT INTO users VALUES (4, 'Dave', 'x', 'y')", "authentication required");
        } finally {
            e.close();
        }
    }

    /** #4 安全：已有用户后匿名 DDL/备份被拒（修复前 DDL 分派无认证检查）。 */
    @Test
    public void testAnonymousDdlRejectedAfterUsersExist() throws Exception {
        RowMvccEngine e = openMvcc(temp.newFolder("ddlauth").toPath());
        try {
            Executor ex = new Executor(e);
            seedUsers(ex);
            ex.execute("CREATE USER 'root' PASSWORD 'secret'");
            expectSqlError(ex, "CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))",
                    "authentication required");
            expectSqlError(ex, "DROP TABLE users", "authentication required");
        } finally {
            e.close();
        }
    }

    @Test
    public void testLoginLogoutClearsSession() throws Exception {
        RowMvccEngine e = openMvcc(temp.newFolder("logout").toPath());
        try {
            Executor ex = new Executor(e);
            seedUsers(ex);
            ex.execute("CREATE USER 'root' PASSWORD 'secret'");
            ex.execute("LOGIN 'root' PASSWORD 'secret'");
            ex.execute("CREATE ROLE 'admin'");
            ex.execute("GRANT ALL ON users TO 'admin'");
            ex.execute("GRANT 'admin' TO 'root'");
            assertEquals(3, ex.execute("SELECT id FROM users").rowCount());
            ex.execute("LOGOUT");
            expectSqlError(ex, "SELECT id FROM users", "authentication required");
        } finally {
            e.close();
        }
    }

    @Test
    public void testSessionTimeoutNotApplicableToSqlLogin() throws Exception {
        // SQL 登录无过期（会话随连接生命周期）；此处验证重复登录幂等（同会话覆盖）
        RowMvccEngine e = openMvcc(temp.newFolder("relogin").toPath());
        try {
            Executor ex = new Executor(e);
            ex.execute("CREATE USER 'root' PASSWORD 'secret'");
            ex.execute("LOGIN 'root' PASSWORD 'secret'");
            ex.execute("CREATE ROLE 'admin'");
            ex.execute("GRANT ALL ON users TO 'admin'");
            ex.execute("GRANT 'admin' TO 'root'");
            ex.execute("LOGIN 'root' PASSWORD 'secret'"); // 再次登录覆盖，不报错
            assertEquals("login ok: root", ex.execute("LOGIN 'root' PASSWORD 'secret'").message());
        } finally {
            e.close();
        }
    }

    // ==================== 授权 ====================

    @Test
    public void testGrantSelectEnforced() throws Exception {
        RowMvccEngine e = openMvcc(temp.newFolder("grant").toPath());
        try {
            Executor ex = new Executor(e);
            seedUsers(ex);
            seedOrders(ex);
            bootstrap(ex);
            // 匿名被拒
            expectSqlError(ex, "SELECT id FROM users", "authentication required");
            // alice 有 SELECT on users
            login(ex, "alice", "apass");
            QueryResult r = ex.execute("SELECT id, name FROM users ORDER BY id");
            assertEquals(3, r.rowCount());
            // alice 无 INSERT 权限
            expectSqlError(ex, "INSERT INTO users VALUES (4, 'Dave', 'x', 'y')",
                    "permission denied for INSERT on table 'users'");
            // alice 无 orders 读权限
            expectSqlError(ex, "SELECT id FROM orders",
                    "permission denied for SELECT on table 'orders'");
        } finally {
            e.close();
        }
    }

    @Test
    public void testRevokeRemovesAccess() throws Exception {
        RowMvccEngine e = openMvcc(temp.newFolder("revoke").toPath());
        try {
            Executor ex = new Executor(e);
            seedUsers(ex);
            bootstrap(ex);
            ex.execute("LOGIN 'root' PASSWORD 'rootpass'");
            ex.execute("REVOKE SELECT ON users FROM 'reader'");
            ex.execute("LOGOUT");
            login(ex, "alice", "apass");
            expectSqlError(ex, "SELECT id FROM users",
                    "permission denied for SELECT on table 'users'");
        } finally {
            e.close();
        }
    }

    @Test
    public void testDropUserInvalidatesLogin() throws Exception {
        RowMvccEngine e = openMvcc(temp.newFolder("dropuser").toPath());
        try {
            Executor ex = new Executor(e);
            ex.execute("CREATE USER 'root' PASSWORD 'secret'");
            ex.execute("LOGIN 'root' PASSWORD 'secret'");
            ex.execute("CREATE USER 'temp' PASSWORD 't'");
            ex.execute("DROP USER 'temp'");
            expectSqlError(ex, "LOGIN 'temp' PASSWORD 't'", "invalid user or password");
        } finally {
            e.close();
        }
    }

    // ==================== 列级权限 ====================

    @Test
    public void testColumnLevelSelectPruningAndReject() throws Exception {
        RowMvccEngine e = openMvcc(temp.newFolder("cols").toPath());
        try {
            Executor ex = new Executor(e);
            seedUsers(ex);
            ex.execute("CREATE USER 'root' PASSWORD 'secret'");
            ex.execute("LOGIN 'root' PASSWORD 'secret'");
            ex.execute("CREATE ROLE 'limited'");
            ex.execute("GRANT SELECT(name) ON users TO 'limited'");
            ex.execute("CREATE USER 'alice' PASSWORD 'a'");
            ex.execute("GRANT 'limited' TO 'alice'");
            ex.execute("LOGOUT");

            login(ex, "alice", "a");
            // SELECT * 裁剪到仅 name
            QueryResult star = ex.execute("SELECT * FROM users ORDER BY id");
            assertEquals(1, star.columns().size());
            assertEquals("name", star.columns().get(0));
            assertEquals("Alice", star.value(0, 0));
            // 显式无权列报错（含聚合参数）
            expectSqlError(ex, "SELECT id FROM users", "permission denied for column 'id'");
            expectSqlError(ex, "SELECT COUNT(phone) FROM users", "permission denied for column 'phone'");
            // 有权列正常
            QueryResult ok = ex.execute("SELECT name FROM users WHERE id = 1");
            assertEquals("Alice", ok.value(0, 0));
        } finally {
            e.close();
        }
    }

    // ==================== RLS ====================

    @Test
    public void testRlsFiltersRowsByRole() throws Exception {
        RowMvccEngine e = openMvcc(temp.newFolder("rls").toPath());
        try {
            Executor ex = new Executor(e);
            seedOrders(ex);
            ex.execute("CREATE USER 'root' PASSWORD 'secret'");
            ex.execute("LOGIN 'root' PASSWORD 'secret'");
            ex.execute("CREATE ROLE 'sales'");
            ex.execute("CREATE ROLE 'audit'");
            ex.execute("GRANT SELECT ON orders TO 'sales'");
            ex.execute("GRANT SELECT ON orders TO 'audit'");
            ex.execute("CREATE POLICY ON orders FOR 'sales' USING (amount > 100)");
            ex.execute("CREATE USER 'alice' PASSWORD 'a'");
            ex.execute("CREATE USER 'bob' PASSWORD 'b'");
            ex.execute("GRANT 'sales' TO 'alice'");
            ex.execute("GRANT 'audit' TO 'bob'");
            ex.execute("LOGOUT");

            // alice 只看到 amount > 100 的两行
            login(ex, "alice", "a");
            QueryResult r = ex.execute("SELECT id FROM orders ORDER BY id");
            assertEquals(2, r.rowCount());
            assertEquals(2L, r.value(0, 0));
            assertEquals(3L, r.value(1, 0));

            // bob 无策略适用 → 看到全部
            ex.execute("LOGOUT");
            login(ex, "bob", "b");
            assertEquals(3, ex.execute("SELECT id FROM orders").rowCount());
        } finally {
            e.close();
        }
    }

    @Test
    public void testRlsAppliesToUpdateScan() throws Exception {
        RowMvccEngine e = openMvcc(temp.newFolder("rlsupd").toPath());
        try {
            Executor ex = new Executor(e);
            seedOrders(ex);
            ex.execute("CREATE USER 'root' PASSWORD 'secret'");
            ex.execute("LOGIN 'root' PASSWORD 'secret'");
            ex.execute("CREATE ROLE 'sales'");
            ex.execute("GRANT SELECT ON orders TO 'sales'");
            ex.execute("GRANT UPDATE ON orders TO 'sales'");
            ex.execute("GRANT DELETE ON orders TO 'sales'");
            ex.execute("CREATE POLICY ON orders FOR 'sales' USING (amount > 100)");
            ex.execute("CREATE USER 'alice' PASSWORD 'a'");
            ex.execute("GRANT 'sales' TO 'alice'");
            ex.execute("LOGOUT");

            login(ex, "alice", "a");
            // 只能看到 amount>100 的行（id 2,3）；id 1 被 RLS 过滤，UPDATE 影响 0 行
            assertEquals(0L, ex.execute("UPDATE orders SET amount = 0 WHERE id = 1").affectedRows());
            assertEquals(1L, ex.execute("UPDATE orders SET amount = 0 WHERE id = 2").affectedRows());
            // 更新后 id=2 金额为 0，不再满足 RLS amount>100 → DELETE 同样被过滤，影响 0 行
            assertEquals(0L, ex.execute("DELETE FROM orders WHERE amount = 0").affectedRows());
            // RLS 一致可见：仅 id=3（amount=300）
            QueryResult r = ex.execute("SELECT id FROM orders ORDER BY id");
            assertEquals(1, r.rowCount());
            assertEquals(3L, r.value(0, 0));
        } finally {
            e.close();
        }
    }

    // ==================== 列脱敏 ====================

    @Test
    public void testMaskingReplacesReturnedValueNotStorage() throws Exception {
        RowMvccEngine e = openMvcc(temp.newFolder("mask").toPath());
        try {
            Executor ex = new Executor(e);
            seedUsers(ex);
            ex.execute("CREATE USER 'root' PASSWORD 'secret'");
            ex.execute("LOGIN 'root' PASSWORD 'secret'");
            ex.execute("CREATE ROLE 'admin'");
            ex.execute("GRANT ALL ON users TO 'admin'");
            ex.execute("GRANT 'admin' TO 'root'");
            ex.execute("CREATE MASK ON users(phone) AS PARTIAL");
            ex.execute("LOGOUT");

            login(ex, "root", "secret");
            QueryResult r = ex.execute("SELECT phone FROM users WHERE id = 1");
            assertEquals("138****8000", r.value(0, 0));

            // 底层存储不变：全新 Executor 无掩码目录 → 读到原始值（row_mvcc 认证目录在内存、按 Executor 隔离）
            Executor raw = new Executor(e);
            assertEquals("13812348000", raw.execute("SELECT phone FROM users WHERE id = 1").value(0, 0));
        } finally {
            e.close();
        }
    }

    @Test
    public void testMaskFullAndHash() throws Exception {
        RowMvccEngine e = openMvcc(temp.newFolder("mask2").toPath());
        try {
            Executor ex = new Executor(e);
            seedUsers(ex);
            ex.execute("CREATE USER 'root' PASSWORD 'secret'");
            ex.execute("LOGIN 'root' PASSWORD 'secret'");
            ex.execute("CREATE ROLE 'admin'");
            ex.execute("GRANT ALL ON users TO 'admin'");
            ex.execute("GRANT 'admin' TO 'root'");
            ex.execute("CREATE MASK ON users(phone) AS FULL");
            QueryResult full = ex.execute("SELECT phone FROM users WHERE id = 1");
            assertEquals("***", full.value(0, 0));

            ex.execute("CREATE MASK ON users(phone) AS HASH");
            QueryResult hash = ex.execute("SELECT phone FROM users WHERE id = 1");
            String masked = String.valueOf(hash.value(0, 0));
            assertTrue("HASH mask should be 64 hex chars: " + masked,
                    masked.matches("[0-9a-f]{64}"));
            assertFalse("HASH should differ from raw", masked.contains("13812348000"));

            // DROP MASK 恢复原始值
            ex.execute("DROP MASK ON users(phone)");
            assertEquals("13812348000", ex.execute("SELECT phone FROM users WHERE id = 1").value(0, 0));
        } finally {
            e.close();
        }
    }
}
