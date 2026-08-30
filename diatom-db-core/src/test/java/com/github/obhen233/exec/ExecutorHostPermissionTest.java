package com.github.obhen233.exec;

import com.github.obhen233.auth.system.User;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;
import com.github.obhen233.engine.row.RowMvccEngine;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P28 host 级网络权限（{@code 'user'@'host'}）测试：精确 / 前缀{@code 192.168.%} / CIDR
 * {@code 10.0.0.0/8} / 缺省{@code %} 匹配、CURRENT_USER() 返回 {@code user@host}、
 * information_schema.user_hosts / network_permissions 反映真实 host 规则、auth.bin 重启持久化。
 */
public class ExecutorHostPermissionTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static QueryResult run(Executor ex, SessionState s, String sql) {
        return ex.runInSession(s, () -> ex.execute(sql));
    }

    private static List<String> col(QueryResult r, int c) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < r.rowCount(); i++) {
            Object v = r.value(i, c);
            out.add(v == null ? null : String.valueOf(v));
        }
        return out;
    }

    private static void expectSqlError(Executor ex, SessionState s, String sql, String msgPart) {
        try {
            run(ex, s, sql);
            fail("expected SqlExecException for: " + sql);
        } catch (SqlExecException e) {
            if (msgPart != null) {
                assertTrue("message should contain '" + msgPart + "': " + e.getMessage(),
                        e.getMessage().contains(msgPart));
            }
        }
    }

    @Test
    public void testHostMatchingRules() throws Exception {
        RowMvccEngine e = (RowMvccEngine) RowMvccEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder("hosts").toPath()));
        try {
            Executor ex = new Executor(e);
            // 统一经 admin 会话引导（匿名建首用户 → 登录 root → 全局读权限）
            SessionState admin = new SessionState(); // 默认 host=localhost
            run(ex, admin, "CREATE USER 'root' PASSWORD 'rootpass'");
            run(ex, admin, "LOGIN 'root' PASSWORD 'rootpass'");
            run(ex, admin, "CREATE ROLE 'admin'");
            run(ex, admin, "GRANT ALL ON * TO 'admin'");
            run(ex, admin, "GRANT 'admin' TO 'root'");

            run(ex, admin, "CREATE USER 'alice'@'localhost' PASSWORD 'a'");
            run(ex, admin, "CREATE USER 'bob'@'192.168.%' PASSWORD 'b'");
            run(ex, admin, "CREATE USER 'carol'@'10.0.0.0/8' PASSWORD 'c'");
            run(ex, admin, "CREATE USER 'dave' PASSWORD 'd'"); // 缺省 %

            // 精确匹配：localhost 可登录，其它主机被拒
            SessionState loc = new SessionState();
            assertEquals("login ok: alice", run(ex, loc, "LOGIN 'alice' PASSWORD 'a'").message());
            SessionState remote = new SessionState();
            remote.setHost("10.0.0.9");
            expectSqlError(ex, remote, "LOGIN 'alice' PASSWORD 'a'", "invalid user or password");

            // 前缀匹配：192.168.x.x 可登录
            SessionState lan = new SessionState();
            lan.setHost("192.168.1.5");
            assertEquals("login ok: bob", run(ex, lan, "LOGIN 'bob' PASSWORD 'b'").message());
            expectSqlError(ex, remote, "LOGIN 'bob' PASSWORD 'b'", "invalid user or password");

            // CIDR：10.0.0.0/8 内可登录
            SessionState cidrOk = new SessionState();
            cidrOk.setHost("10.1.2.3");
            assertEquals("login ok: carol", run(ex, cidrOk, "LOGIN 'carol' PASSWORD 'c'").message());
            expectSqlError(ex, lan, "LOGIN 'carol' PASSWORD 'c'", "invalid user or password");

            // 缺省 %：任意主机可登录
            assertEquals("login ok: dave", run(ex, remote, "LOGIN 'dave' PASSWORD 'd'").message());
        } finally {
            e.close();
        }
    }

    @Test
    public void testCurrentUserAndInfoSchemaHostReflection() throws Exception {
        RowMvccEngine e = (RowMvccEngine) RowMvccEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder("infohost").toPath()));
        try {
            Executor ex = new Executor(e);
            SessionState admin = new SessionState();
            run(ex, admin, "CREATE USER 'root' PASSWORD 'rootpass'");
            run(ex, admin, "LOGIN 'root' PASSWORD 'rootpass'");
            run(ex, admin, "CREATE ROLE 'admin'");
            run(ex, admin, "GRANT ALL ON * TO 'admin'");
            run(ex, admin, "GRANT 'admin' TO 'root'");
            run(ex, admin, "CREATE USER 'alice'@'127.0.0.1' PASSWORD 'a'");
            run(ex, admin, "CREATE USER 'bob'@'192.168.%' PASSWORD 'b'");
            run(ex, admin, "CREATE USER 'carol'@'10.0.0.0/8' PASSWORD 'c'");

            // CURRENT_USER() 返回 'user'@'host'（账号允许模式）
            SessionState loc = new SessionState();
            loc.setHost("127.0.0.1");
            run(ex, loc, "LOGIN 'alice' PASSWORD 'a'");
            assertEquals("alice@127.0.0.1", run(ex, loc, "SELECT CURRENT_USER()").value(0, 0));

            // user_hosts / network_permissions 反映 host 规则
            QueryResult uh = run(ex, admin,
                    "SELECT user_name, host FROM information_schema.user_hosts WHERE user_name='alice'");
            assertEquals(Arrays.asList("127.0.0.1"), col(uh, 1));
            QueryResult np = run(ex, admin,
                    "SELECT user_name, host FROM information_schema.network_permissions WHERE user_name='carol'");
            assertEquals(Arrays.asList("10.0.0.0/8"), col(np, 1));
            QueryResult us = run(ex, admin,
                    "SELECT host FROM information_schema.users WHERE user_name='bob'");
            assertEquals(Arrays.asList("192.168.%"), col(us, 0));
        } finally {
            e.close();
        }
    }

    @Test
    public void testHostPersistedAcrossRestart() throws Exception {
        Path dir = temp.newFolder("hostpersist").toPath();
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(dir));
        try {
            Executor ex = new Executor(e);
            SessionState admin = new SessionState();
            run(ex, admin, "CREATE USER 'root' PASSWORD 'p'");
            run(ex, admin, "LOGIN 'root' PASSWORD 'p'");
            run(ex, admin, "CREATE USER 'alice'@'127.0.0.1' PASSWORD 'a'");
        } finally {
            e.close();
        }

        // 重开：auth.bin 保留 host 规则
        e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(dir));
        try {
            Executor ex = new Executor(e);
            SessionState match = new SessionState();
            match.setHost("127.0.0.1");
            assertEquals("login ok: alice", run(ex, match, "LOGIN 'alice' PASSWORD 'a'").message());
            SessionState bad = new SessionState();
            bad.setHost("10.0.0.9");
            expectSqlError(ex, bad, "LOGIN 'alice' PASSWORD 'a'", "invalid user or password");
            // User.host 返回持久化模式
            User u = ex.accessController().users().user("alice");
            assertEquals("127.0.0.1", u.host());
        } finally {
            e.close();
        }
    }
}
