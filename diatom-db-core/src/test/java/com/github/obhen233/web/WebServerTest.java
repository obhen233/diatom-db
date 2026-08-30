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
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * P12 Web SQL 工具端到端测试：启动真实 Netty HTTP 服务，用 JDK HttpURLConnection 发
 * HTTP 请求验证静态资源、/api/query、/api/schema、/api/explain、404、错误回滚清理等。
 */
public class WebServerTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private WebServer server;

    private void startServer() throws Exception {
        java.nio.file.Path db = temp.newFolder("web").toPath();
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

    private Response http(String method, String path, String jsonBody) throws Exception {
        URL url = new URL("http://127.0.0.1:" + server.port() + path);
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setRequestMethod(method);
        c.setRequestProperty("Accept-Charset", "UTF-8");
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

    private static void expectOk(Map<String, Object> m) {
        assertEquals("ok should be true: " + m, Boolean.TRUE, m.get("ok"));
    }

    // ==================== 静态资源 ====================

    @Test
    public void testIndexServed() throws Exception {
        startServer();
        try {
            Response r = http("GET", "/", null);
            assertEquals(200, r.status);
            assertTrue("index should contain DiatomDB", r.body.contains("DiatomDB"));
        } finally {
            stopServer();
        }
    }

    @Test
    public void testStaticJsAndCssServed() throws Exception {
        startServer();
        try {
            Response js = http("GET", "/app.js", null);
            assertEquals(200, js.status);
            assertTrue(js.body.contains("runQuery"));
            Response css = http("GET", "/style.css", null);
            assertEquals(200, css.status);
            assertTrue(css.body.contains("table.grid"));
        } finally {
            stopServer();
        }
    }

    @Test
    public void testNotFound() throws Exception {
        startServer();
        try {
            Response r = http("GET", "/no-such-path", null);
            assertEquals(404, r.status);
        } finally {
            stopServer();
        }
    }

    // ==================== /api/query ====================

    @Test
    public void testQueryCrud() throws Exception {
        startServer();
        try {
            Map<String, Object> create = json(http("POST", "/api/query",
                    "{\"sql\":\"CREATE TABLE users (id BIGINT NOT NULL, name VARCHAR NOT NULL, PRIMARY KEY (id))\"}").body);
            expectOk(create);
            assertEquals(Boolean.FALSE, create.get("isQuery"));

            Map<String, Object> insert = json(http("POST", "/api/query",
                    "{\"sql\":\"INSERT INTO users VALUES (1, 'Alice')\"}").body);
            expectOk(insert);
            assertEquals(1L, ((Number) insert.get("affectedRows")).longValue());

            Map<String, Object> sel = json(http("POST", "/api/query",
                    "{\"sql\":\"SELECT id, name FROM users\"}").body);
            expectOk(sel);
            assertEquals(Boolean.TRUE, sel.get("isQuery"));
            assertEquals("id", ((List<String>) sel.get("columns")).get(0));
            assertEquals("name", ((List<String>) sel.get("columns")).get(1));
            List<List<Object>> rows = (List<List<Object>>) sel.get("rows");
            assertEquals(1, rows.size());
            assertEquals(1L, ((Number) rows.get(0).get(0)).longValue());
            assertEquals("Alice", rows.get(0).get(1));
        } finally {
            stopServer();
        }
    }

    @Test
    public void testQueryUpdateAffectedRows() throws Exception {
        startServer();
        try {
            http("POST", "/api/query", "{\"sql\":\"CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR, PRIMARY KEY (id))\"}");
            http("POST", "/api/query", "{\"sql\":\"INSERT INTO t VALUES (1, 'a'), (2, 'b')\"}");
            Map<String, Object> upd = json(http("POST", "/api/query",
                    "{\"sql\":\"UPDATE t SET v = 'x' WHERE id = 1\"}").body);
            expectOk(upd);
            assertEquals(1L, ((Number) upd.get("affectedRows")).longValue());
        } finally {
            stopServer();
        }
    }

    @Test
    public void testQueryBadSqlReturnsError() throws Exception {
        startServer();
        try {
            Map<String, Object> m = json(http("POST", "/api/query", "{\"sql\":\"SELEC 1\"}").body);
            assertEquals(Boolean.FALSE, m.get("ok"));
            assertNotNull("error message expected", m.get("error"));
        } finally {
            stopServer();
        }
    }

    @Test
    public void testQueryNoSuchTableReturnsError() throws Exception {
        startServer();
        try {
            Map<String, Object> m = json(http("POST", "/api/query", "{\"sql\":\"SELECT * FROM nope\"}").body);
            assertEquals(Boolean.FALSE, m.get("ok"));
            assertTrue(String.valueOf(m.get("error")).contains("no such table"));
        } finally {
            stopServer();
        }
    }

    @Test
    public void testQueryMaxRowsTruncates() throws Exception {
        startServer();
        try {
            http("POST", "/api/query", "{\"sql\":\"CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))\"}");
            http("POST", "/api/query", "{\"sql\":\"INSERT INTO t VALUES (1), (2), (3), (4), (5)\"}");
            Map<String, Object> m = json(http("POST", "/api/query",
                    "{\"sql\":\"SELECT id FROM t\",\"maxRows\":2}").body);
            expectOk(m);
            assertEquals(Boolean.TRUE, m.get("truncated"));
            assertEquals(2, ((List<?>) m.get("rows")).size());
        } finally {
            stopServer();
        }
    }

    /** 无状态请求：BEGIN 遗留事务在请求结束后被回滚，后续请求不受污染（可再次 BEGIN）。 */
    @Test
    public void testLeftoverTransactionRolledBack() throws Exception {
        startServer();
        try {
            Map<String, Object> begin = json(http("POST", "/api/query", "{\"sql\":\"BEGIN\"}").body);
            expectOk(begin);
            // 若上次 BEGIN 遗留未回滚，再次 BEGIN 会报 "already in transaction"
            Map<String, Object> begin2 = json(http("POST", "/api/query", "{\"sql\":\"BEGIN\"}").body);
            expectOk(begin2);
        } finally {
            stopServer();
        }
    }

    // ==================== /api/schema ====================

    @Test
    public void testSchemaListing() throws Exception {
        startServer();
        try {
            http("POST", "/api/query", "{\"sql\":\"CREATE TABLE users (id BIGINT NOT NULL, name VARCHAR NOT NULL, PRIMARY KEY (id))\"}");
            http("POST", "/api/query", "{\"sql\":\"INSERT INTO users VALUES (1, 'Alice'), (2, 'Bob')\"}");
            List<Map<String, Object>> tables = (List<Map<String, Object>>)
                    Json.fromBytes(http("GET", "/api/schema", null).body.getBytes(StandardCharsets.UTF_8), List.class);
            assertEquals(1, tables.size());
            Map<String, Object> t = tables.get(0);
            assertEquals("users", t.get("name"));
            assertEquals(2L, ((Number) t.get("rowCount")).longValue());
            List<Map<String, Object>> cols = (List<Map<String, Object>>) t.get("columns");
            assertEquals(2, cols.size());
            assertEquals("id", cols.get(0).get("name"));
            assertEquals(Boolean.TRUE, cols.get(0).get("primaryKey"));
            assertEquals("BIGINT", cols.get(0).get("type"));
        } finally {
            stopServer();
        }
    }

    // ==================== /api/explain ====================

    @Test
    public void testExplainReturnsAstTree() throws Exception {
        startServer();
        try {
            Map<String, Object> m = json(http("POST", "/api/explain",
                    "{\"sql\":\"SELECT id FROM users WHERE id = 1\"}").body);
            assertEquals(Boolean.TRUE, m.get("ok"));
            assertTrue("tree should contain SelectStmt: " + m,
                    String.valueOf(m.get("tree")).contains("SelectStmt"));
        } finally {
            stopServer();
        }
    }

    @Test
    public void testExplainBadSqlReturnsError() throws Exception {
        startServer();
        try {
            Map<String, Object> m = json(http("POST", "/api/explain", "{\"sql\":\"SELEC\"}").body);
            assertEquals(Boolean.FALSE, m.get("ok"));
            assertNotNull(m.get("error"));
        } finally {
            stopServer();
        }
    }
}
