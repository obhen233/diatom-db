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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * P34 Web 管理控制台多库测试：row_disk 启动（持久化 → {@code MultiDbEngine} 路由包装）：
 * /api/info 能力矩阵、CREATE DATABASE + 库内建表、/api/databases、/api/schema?db= 路由、
 * 根库不混入、EXPLAIN 物理计划、/api/query 带 database 路由。
 */
public class WebServerMultidbTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private WebServer server;

    private void startServer() throws Exception {
        java.nio.file.Path db = temp.newFolder("webmultidb").toPath();
        Files.createDirectories(db);
        server = new WebServer("127.0.0.1", 0, db, "row_disk");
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

    private Map<String, Object> query(String sql) throws Exception {
        return json(http("POST", "/api/query", "{\"sql\":\"" + sql + "\"}").body);
    }

    private Map<String, Object> queryIn(String db, String sql) throws Exception {
        String body = "{\"sql\":\"" + sql + "\",\"database\":\"" + db + "\"}";
        return json(http("POST", "/api/query", body).body);
    }

    @Test
    public void testInfoReportsMultiDb() throws Exception {
        startServer();
        try {
            Map<String, Object> info = json(http("GET", "/api/info", null).body);
            assertEquals(Boolean.TRUE, info.get("multiDb"));
            assertEquals("row_disk", info.get("engine"));
            Map<String, Object> caps = (Map<String, Object>) info.get("capabilities");
            assertEquals(Boolean.TRUE, caps.get("supportsAlter"));
            assertEquals(Boolean.TRUE, caps.get("supportsIndex"));
            assertEquals(Boolean.TRUE, caps.get("supportsMultiDb"));
        } finally {
            stopServer();
        }
    }

    @Test
    public void testCreateDatabaseAndRouteSchema() throws Exception {
        startServer();
        try {
            // 建库（DEFAULT ENGINE=row_disk 使子引擎与根一致）+ 库内建表（带字符集/排序规则）
            assertEquals(Boolean.TRUE, query("CREATE DATABASE db1 DEFAULT ENGINE=row_disk").get("ok"));
            assertEquals(Boolean.TRUE, query("CREATE TABLE db1.users (id BIGINT NOT NULL, name VARCHAR, "
                    + "PRIMARY KEY (id)) CHARSET gbk COLLATE gbk_chinese_ci").get("ok"));

            // /api/databases 含 db1
            Map<String, Object> dbs = json(http("GET", "/api/databases", null).body);
            assertEquals(Boolean.TRUE, dbs.get("ok"));
            assertEquals(Boolean.TRUE, dbs.get("multiDb"));
            assertTrue(((List<String>) dbs.get("databases")).contains("db1"));

            // /api/schema?db=db1 → users + 引擎 + 列字符集/排序规则
            List<Map<String, Object>> db1Tables = (List<Map<String, Object>>)
                    Json.fromBytes(http("GET", "/api/schema?db=db1", null).body.getBytes(StandardCharsets.UTF_8), List.class);
            assertEquals(1, db1Tables.size());
            Map<String, Object> t = db1Tables.get(0);
            assertEquals("users", t.get("name"));
            assertEquals("row_disk", t.get("engine"));
            List<Map<String, Object>> cols = (List<Map<String, Object>>) t.get("columns");
            assertEquals(2, cols.size());
            Map<String, Object> nameCol = cols.get(1);
            assertNotNull("charset should be present", nameCol.get("charset"));
            assertNotNull("collation should be present", nameCol.get("collation"));
            assertEquals("VARCHAR", nameCol.get("type"));

            // 根库 /api/schema 不混入库内表
            List<Map<String, Object>> rootTables = (List<Map<String, Object>>)
                    Json.fromBytes(http("GET", "/api/schema", null).body.getBytes(StandardCharsets.UTF_8), List.class);
            for (Map<String, Object> rt : rootTables) {
                assertTrue(!"users".equals(rt.get("name")));
            }
        } finally {
            stopServer();
        }
    }

    @Test
    public void testQueryWithDatabaseRoutesToSubEngine() throws Exception {
        startServer();
        try {
            assertEquals(Boolean.TRUE, query("CREATE DATABASE db1").get("ok"));
            assertEquals(Boolean.TRUE, query("CREATE TABLE db1.users (id BIGINT NOT NULL, name VARCHAR, "
                    + "PRIMARY KEY (id))").get("ok"));
            // 带 database=db1 的查询路由到 db1 子引擎
            assertEquals(Boolean.TRUE, queryIn("db1", "INSERT INTO users VALUES (1, 'Alice')").get("ok"));
            Map<String, Object> sel = queryIn("db1", "SELECT id, name FROM users");
            assertEquals(Boolean.TRUE, sel.get("ok"));
            List<List<Object>> rows = (List<List<Object>>) sel.get("rows");
            assertEquals(1, rows.size());
            assertEquals(1L, ((Number) rows.get(0).get(0)).longValue());
            assertEquals("Alice", rows.get(0).get(1));

            // 根库（无 database）查同名表 → 根库没有 users → 报错（证明路由生效）
            Map<String, Object> root = query("SELECT * FROM users");
            assertEquals(Boolean.FALSE, root.get("ok"));
            assertTrue(String.valueOf(root.get("error")).contains("no such table"));
        } finally {
            stopServer();
        }
    }

    @Test
    public void testExplainReturnsPlanForSelect() throws Exception {
        startServer();
        try {
            assertEquals(Boolean.TRUE, query("CREATE TABLE rt (id BIGINT NOT NULL, v VARCHAR, "
                    + "PRIMARY KEY (id))").get("ok"));
            Map<String, Object> m = json(http("POST", "/api/explain",
                    "{\"sql\":\"SELECT id FROM rt WHERE id = 1\"}").body);
            assertEquals(Boolean.TRUE, m.get("ok"));
            assertTrue("tree should contain SelectStmt: " + m,
                    String.valueOf(m.get("tree")).contains("SelectStmt"));
            assertNotNull("plan should be present for SELECT: " + m, m.get("plan"));
            assertTrue(String.valueOf(m.get("plan")).length() > 0);
        } finally {
            stopServer();
        }
    }
}
