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
import static org.junit.Assert.assertTrue;

/**
 * P34 Web 管理控制台对象/DDL 测试：视图/触发器/事件经 /api/query 创建后可从
 * information_schema 列出；ALTER TABLE 增删改列经 /api/query 生效（row_mem 持久引擎）。
 */
public class WebServerManagementTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private WebServer server;

    private void startServer() throws Exception {
        java.nio.file.Path db = temp.newFolder("webmgmt").toPath();
        Files.createDirectories(db);
        server = new WebServer("127.0.0.1", 0, db, "row_mem");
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

    private static List<String> rowsOf(Map<String, Object> m, int col) {
        List<List<Object>> rows = (List<List<Object>>) m.get("rows");
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        for (List<Object> row : rows) {
            Object v = row.get(col);
            out.add(v == null ? null : String.valueOf(v));
        }
        return out;
    }

    @Test
    public void testObjectsListedViaInfoSchema() throws Exception {
        startServer();
        try {
            assertEquals(Boolean.TRUE, query("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR, "
                    + "PRIMARY KEY (id))").get("ok"));
            assertEquals(Boolean.TRUE, query("CREATE VIEW v1 AS SELECT id FROM t").get("ok"));
            assertEquals(Boolean.TRUE, query("CREATE TRIGGER tr1 BEFORE INSERT ON t FOR EACH ROW "
                    + "SET NEW.name = 'X'").get("ok"));
            assertEquals(Boolean.TRUE, query("CREATE EVENT ev1 ON SCHEDULE EVERY 1 HOUR DO "
                    + "INSERT INTO t VALUES (1, 'x')").get("ok"));

            // 视图
            Map<String, Object> views = query("SELECT view_name FROM information_schema.views");
            assertEquals(Boolean.TRUE, views.get("ok"));
            assertTrue(rowsOf(views, 0).contains("v1"));

            // 触发器
            Map<String, Object> triggers = query("SELECT trigger_name, event_object_table, action_timing "
                    + "FROM information_schema.triggers WHERE trigger_name='tr1'");
            assertEquals(Boolean.TRUE, triggers.get("ok"));
            assertEquals(1, ((List<?>) triggers.get("rows")).size());
            List<Object> row = ((List<List<Object>>) triggers.get("rows")).get(0);
            assertEquals("tr1", String.valueOf(row.get(0)));
            assertEquals("t", String.valueOf(row.get(1)));
            assertEquals("BEFORE", String.valueOf(row.get(2)));

            // 事件
            Map<String, Object> events = query("SELECT event_name FROM information_schema.events WHERE event_name='ev1'");
            assertEquals(Boolean.TRUE, events.get("ok"));
            assertEquals(1, ((List<?>) events.get("rows")).size());

            // 序列（P23）
            assertEquals(Boolean.TRUE, query("CREATE SEQUENCE seq1 START WITH 1 INCREMENT BY 1").get("ok"));
            Map<String, Object> seqs = query("SELECT sequence_name FROM information_schema.sequences WHERE sequence_name='seq1'");
            assertEquals(Boolean.TRUE, seqs.get("ok"));
            assertEquals(1, ((List<?>) seqs.get("rows")).size());
        } finally {
            stopServer();
        }
    }

    @Test
    public void testAlterTableViaQuery() throws Exception {
        startServer();
        try {
            assertEquals(Boolean.TRUE, query("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR, "
                    + "PRIMARY KEY (id))").get("ok"));
            // ADD COLUMN
            assertEquals(Boolean.TRUE, query("ALTER TABLE t ADD COLUMN extra VARCHAR").get("ok"));
            // MODIFY COLUMN
            assertEquals(Boolean.TRUE, query("ALTER TABLE t MODIFY COLUMN name VARCHAR(64)").get("ok"));
            // 新列可插入/查询
            assertEquals(Boolean.TRUE, query("INSERT INTO t VALUES (1, 'a', 'z')").get("ok"));
            Map<String, Object> sel = query("SELECT extra FROM t WHERE id = 1");
            assertEquals(Boolean.TRUE, sel.get("ok"));
            assertEquals("z", String.valueOf(((List<List<Object>>) sel.get("rows")).get(0).get(0)));
            // RENAME COLUMN
            assertEquals(Boolean.TRUE, query("ALTER TABLE t RENAME COLUMN extra TO note").get("ok"));
            Map<String, Object> renamed = query("SELECT note FROM t WHERE id = 1");
            assertEquals(Boolean.TRUE, renamed.get("ok"));
            // DROP COLUMN
            assertEquals(Boolean.TRUE, query("ALTER TABLE t DROP COLUMN note").get("ok"));
            Map<String, Object> cols = query("SELECT column_name FROM information_schema.columns "
                    + "WHERE table_name='t'");
            assertEquals(Boolean.TRUE, cols.get("ok"));
            assertTrue(rowsOf(cols, 0).contains("id"));
            assertTrue(rowsOf(cols, 0).contains("name"));
            assertTrue(!rowsOf(cols, 0).contains("note"));
        } finally {
            stopServer();
        }
    }
}
