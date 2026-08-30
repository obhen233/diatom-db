package com.github.obhen233.web;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * P13 Web 入口认证测试：/api/login 签发 token、错误密码 401、Bearer 鉴权后 SQL 权限
 * 生效、无效 token 401、schema/explain 需登录。与 CLI/JDBC 同源 AccessController。
 */
public class WebServerAuthTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private WebServer server;

    private void startServer() throws Exception {
        java.nio.file.Path db = temp.newFolder("webauth").toPath();
        Files.createDirectories(db);
        server = new WebServer("127.0.0.1", 0, db, "row_mvcc");
        server.start();
    }

    private void stopServer() {
        if (server != null) {
            server.close();
            server = null;
        }
    }

    private static final class Response {
        final int status;
        final String body;

        Response(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    private Response http(String method, String path, String jsonBody, String bearer) throws Exception {
        URL url = new URL("http://127.0.0.1:" + server.port() + path);
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setRequestMethod(method);
        c.setRequestProperty("Accept-Charset", "UTF-8");
        if (bearer != null) {
            c.setRequestProperty("Authorization", "Bearer " + bearer);
        }
        if (jsonBody != null) {
            c.setRequestProperty("Content-Type", "application/json");
            c.setDoOutput(true);
            try (OutputStream os = c.getOutputStream()) {
                os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
            }
        }
        int status = c.getResponseCode();
        InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
        String body = "";
        if (in != null) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            in.close();
            body = new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
        c.disconnect();
        return new Response(status, body);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> json(String body) {
        return (Map<String, Object>) Json.fromBytes(body.getBytes(StandardCharsets.UTF_8), Map.class);
    }

    private String query(String sql, String bearer) throws Exception {
        return http("POST", "/api/query", "{\"sql\":\"" + sql + "\"}", bearer).body;
    }

    /**
     * 引导 root + 表：匿名（无用户放行）建表/插行/建首个用户 → /api/login 拿 root token →
     * 用 root token 建角色并授全局 ALL（Web 无状态：LOGIN 只存活于单请求，授权必须走 token 会话）。
     */
    private String bootstrapRoot() throws Exception {
        assertEquals(Boolean.TRUE, json(query(
                "CREATE TABLE users (id BIGINT NOT NULL, name VARCHAR NOT NULL, PRIMARY KEY (id))", null)).get("ok"));
        assertEquals(Boolean.TRUE, json(query(
                "INSERT INTO users VALUES (1, 'Alice'), (2, 'Bob')", null)).get("ok"));
        assertEquals(Boolean.TRUE, json(query(
                "CREATE USER 'root' PASSWORD 'secret'", null)).get("ok"));
        Map<String, Object> login = json(http("POST", "/api/login",
                "{\"user\":\"root\",\"password\":\"secret\"}", null).body);
        assertEquals(Boolean.TRUE, login.get("ok"));
        String token = String.valueOf(login.get("token"));
        assertEquals(Boolean.TRUE, json(query(
                "CREATE ROLE 'admin'", token)).get("ok"));
        assertEquals(Boolean.TRUE, json(query(
                "GRANT ALL ON * TO 'admin'", token)).get("ok"));
        assertEquals(Boolean.TRUE, json(query(
                "GRANT 'admin' TO 'root'", token)).get("ok"));
        return token;
    }

    @Test
    public void testLoginWrongPasswordRejected() throws Exception {
        startServer();
        try {
            // 无用户时仍先建 root
            assertEquals(Boolean.TRUE, json(query(
                    "CREATE USER 'root' PASSWORD 'secret'", null)).get("ok"));
            Response r = http("POST", "/api/login", "{\"user\":\"root\",\"password\":\"nope\"}", null);
            assertEquals(401, r.status);
            Map<String, Object> m = json(r.body);
            assertEquals(Boolean.FALSE, m.get("ok"));
            assertTrue(String.valueOf(m.get("error")).contains("invalid user or password"));
        } finally {
            stopServer();
        }
    }

    @Test
    public void testLoginUnknownUserRejected() throws Exception {
        startServer();
        try {
            Response r = http("POST", "/api/login", "{\"user\":\"ghost\",\"password\":\"x\"}", null);
            assertEquals(401, r.status);
        } finally {
            stopServer();
        }
    }

    @Test
    public void testQueryRequiresAuthAndTokenEnforcesPrivilege() throws Exception {
        startServer();
        try {
            String root = bootstrapRoot();
            // 有用户后匿名查询被拒
            Map<String, Object> anon = json(query( "SELECT id FROM users", null));
            assertEquals(Boolean.FALSE, anon.get("ok"));
            assertTrue(String.valueOf(anon.get("error")).contains("authentication required"));

            // root 建立角色/授权
            assertEquals(Boolean.TRUE, json(query( "CREATE ROLE 'reader'", root)).get("ok"));
            assertEquals(Boolean.TRUE, json(query( "GRANT SELECT ON users TO 'reader'", root)).get("ok"));
            assertEquals(Boolean.TRUE, json(query( "CREATE USER 'alice' PASSWORD 'apass'", root)).get("ok"));
            assertEquals(Boolean.TRUE, json(query( "GRANT 'reader' TO 'alice'", root)).get("ok"));

            // alice 登录拿 token
            Map<String, Object> aliceLogin = json(http("POST", "/api/login",
                    "{\"user\":\"alice\",\"password\":\"apass\"}", null).body);
            assertEquals(Boolean.TRUE, aliceLogin.get("ok"));
            String alice = String.valueOf(aliceLogin.get("token"));

            // alice 可读，不可写
            Map<String, Object> sel = json(query( "SELECT id FROM users", alice));
            assertEquals(Boolean.TRUE, sel.get("ok"));
            assertEquals(2, ((java.util.List<?>) sel.get("rows")).size());
            Map<String, Object> ins = json(query(
                    "INSERT INTO users VALUES (3, 'Carol')", alice));
            assertEquals(Boolean.FALSE, ins.get("ok"));
            assertTrue(String.valueOf(ins.get("error")).contains("permission denied"));

            // 无效 token → 401
            Response bad = http("POST", "/api/query", "{\"sql\":\"SELECT id FROM users\"}",
                    "not-a-real-token");
            assertEquals(401, bad.status);
        } finally {
            stopServer();
        }
    }

    /** #4 安全：启用认证后，匿名经 /api/query 执行 DDL 被 401 拒绝（修复前该端点绕过 requireAuth）。 */
    @Test
    public void testAnonymousDdlViaQueryRejected() throws Exception {
        startServer();
        try {
            String root = bootstrapRoot();
            Response anon = http("POST", "/api/query",
                    "{\"sql\":\"CREATE TABLE evil (id BIGINT NOT NULL, PRIMARY KEY (id))\"}", null);
            assertEquals(401, anon.status);
            // 有效 token 可正常 DDL
            Response ok = http("POST", "/api/query",
                    "{\"sql\":\"CREATE TABLE good (id BIGINT NOT NULL, PRIMARY KEY (id))\"}", root);
            assertEquals(200, ok.status);
            assertTrue(ok.body.contains("\"ok\":true"));
        } finally {
            stopServer();
        }
    }

    @Test
    public void testSchemaRequiresLogin() throws Exception {
        startServer();
        try {
            String root = bootstrapRoot();
            // 有用户后匿名访问 schema → 401
            Response anon = http("GET", "/api/schema", null, null);
            assertEquals(401, anon.status);
            // 有效 token → 200 且含表
            Response ok = http("GET", "/api/schema", null, root);
            assertEquals(200, ok.status);
            assertTrue(ok.body.contains("users"));
        } finally {
            stopServer();
        }
    }

    @Test
    public void testExplainRequiresLogin() throws Exception {
        startServer();
        try {
            bootstrapRoot();
            Response anon = http("POST", "/api/explain",
                    "{\"sql\":\"SELECT id FROM users\"}", null);
            assertEquals(401, anon.status);
        } finally {
            stopServer();
        }
    }

    /** 建 accounts 表（含 phone 列）+ 一行数据（row_mvcc 不支持 ALTER，直接建全列）。 */
    private void seedAccounts(String root) throws Exception {
        assertEquals(Boolean.TRUE, json(query(
                "CREATE TABLE accounts (id BIGINT NOT NULL, phone VARCHAR NOT NULL, PRIMARY KEY (id))", root)).get("ok"));
        assertEquals(Boolean.TRUE, json(query(
                "INSERT INTO accounts VALUES (1, '13812348000')", root)).get("ok"));
    }

    @Test
    public void testQueryWithTokenAndMasking() throws Exception {
        startServer();
        try {
            String root = bootstrapRoot();
            seedAccounts(root);
            assertEquals(Boolean.TRUE, json(query(
                    "CREATE MASK ON accounts(phone) AS PARTIAL", root)).get("ok"));
            // root token 查询 → 脱敏值
            Map<String, Object> sel = json(query(
                    "SELECT phone FROM accounts WHERE id = 1", root));
            assertEquals(Boolean.TRUE, sel.get("ok"));
            Object phone = ((java.util.List<java.util.List<Object>>) sel.get("rows")).get(0).get(0);
            assertEquals("138****8000", phone);
        } finally {
            stopServer();
        }
    }

    @Test
    public void testMaskDoesNotTouchStorage() throws Exception {
        startServer();
        try {
            String root = bootstrapRoot();
            seedAccounts(root);
            // 脱敏前查询原始值
            Map<String, Object> before = json(query(
                    "SELECT phone FROM accounts WHERE id = 1", root));
            assertEquals("13812348000",
                    ((java.util.List<java.util.List<Object>>) before.get("rows")).get(0).get(0));
            assertEquals(Boolean.TRUE, json(query(
                    "CREATE MASK ON accounts(phone) AS PARTIAL", root)).get("ok"));
            // 建掩码后同一查询 → 脱敏值
            Map<String, Object> after = json(query(
                    "SELECT phone FROM accounts WHERE id = 1", root));
            assertEquals("138****8000",
                    ((java.util.List<java.util.List<Object>>) after.get("rows")).get(0).get(0));
            assertNotNull(after.get("rows"));
        } finally {
            stopServer();
        }
    }
}
