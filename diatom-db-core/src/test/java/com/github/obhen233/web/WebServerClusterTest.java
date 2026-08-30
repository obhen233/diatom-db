package com.github.obhen233.web;

import com.github.obhen233.net.DatabaseServer;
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
 * P34 Web 管理控制台集群管控测试：注册远程节点（真实 {@link DatabaseServer}）→
 * 列表 / 健康探测 / 远程查询（建表+SELECT）/ 远程 Schema / 删除；有用户时集群与
 * schema/databases 端点返回 401。
 */
public class WebServerClusterTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private WebServer server;
    private DatabaseServer remote;

    private void startWeb() throws Exception {
        java.nio.file.Path db = temp.newFolder("webcluster").toPath();
        Files.createDirectories(db);
        server = new WebServer("127.0.0.1", 0, db, "row_mem");
        server.start();
    }

    private DatabaseServer startRemote() throws Exception {
        java.nio.file.Path db = temp.newFolder("clusternode").toPath();
        Files.createDirectories(db);
        DatabaseServer ds = new DatabaseServer("127.0.0.1", 0, db, "row_disk");
        ds.start();
        return ds;
    }

    private void stopAll() {
        if (server != null) {
            server.close();
            server = null;
        }
        if (remote != null) {
            remote.close();
            remote = null;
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

    private String registerNode(int port, String name) throws Exception {
        String body = "{\"host\":\"127.0.0.1\",\"port\":" + port + ",\"name\":\"" + name + "\"}";
        Map<String, Object> m = json(http("POST", "/api/cluster/nodes", body, null).body);
        assertEquals(Boolean.TRUE, m.get("ok"));
        return String.valueOf(m.get("id"));
    }

    @Test
    public void testClusterRegisterHealthQuerySchemaRemove() throws Exception {
        startWeb();
        try {
            remote = startRemote();
            int port = remote.port();
            assertTrue("remote node should bind a port", port > 0);

            // 注册
            String id = registerNode(port, "node1");
            assertTrue(id.startsWith("n"));

            // 列表含之
            Map<String, Object> list = json(http("GET", "/api/cluster/nodes", null, null).body);
            assertEquals(Boolean.TRUE, list.get("ok"));
            List<Map<String, Object>> nodes = (List<Map<String, Object>>) list.get("nodes");
            boolean found = false;
            for (Map<String, Object> n : nodes) {
                if (id.equals(n.get("id")) && Integer.valueOf(port).equals(n.get("port"))) {
                    found = true;
                }
            }
            assertTrue("node should be in list", found);

            // 健康：在线
            Map<String, Object> health = json(http("POST", "/api/cluster/health",
                    "{\"nodeId\":\"" + id + "\"}", null).body);
            assertEquals(Boolean.TRUE, health.get("online"));
            assertEquals(Boolean.TRUE, health.get("ok"));

            // 远程查询：建表 + INSERT + SELECT
            Map<String, Object> create = json(http("POST", "/api/cluster/query",
                    "{\"nodeId\":\"" + id + "\",\"sql\":\"CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))\"}", null).body);
            assertEquals(Boolean.TRUE, create.get("ok"));
            assertEquals(Boolean.FALSE, create.get("isQuery"));
            json(http("POST", "/api/cluster/query",
                    "{\"nodeId\":\"" + id + "\",\"sql\":\"INSERT INTO t VALUES (1), (2)\"}", null).body);
            Map<String, Object> sel = json(http("POST", "/api/cluster/query",
                    "{\"nodeId\":\"" + id + "\",\"sql\":\"SELECT id FROM t ORDER BY id\"}", null).body);
            assertEquals(Boolean.TRUE, sel.get("ok"));
            assertEquals(Boolean.TRUE, sel.get("isQuery"));
            assertEquals(2, ((List<?>) sel.get("rows")).size());

            // 远程 Schema：listTables 含 t
            Map<String, Object> schema = json(http("GET", "/api/cluster/schema?id=" + id, null, null).body);
            assertEquals(Boolean.TRUE, schema.get("ok"));
            assertTrue(((List<String>) schema.get("tables")).contains("t"));

            // 删除 → 列表空
            Map<String, Object> del = json(http("DELETE", "/api/cluster/nodes?id=" + id, null, null).body);
            assertEquals(Boolean.TRUE, del.get("ok"));
            Map<String, Object> list2 = json(http("GET", "/api/cluster/nodes", null, null).body);
            assertEquals(0, ((List<?>) list2.get("nodes")).size());
        } finally {
            stopAll();
        }
    }

    @Test
    public void testClusterUnknownNodeReturnsError() throws Exception {
        startWeb();
        try {
            Map<String, Object> health = json(http("POST", "/api/cluster/health",
                    "{\"nodeId\":\"nope\"}", null).body);
            assertEquals(Boolean.FALSE, health.get("ok"));
            assertTrue(String.valueOf(health.get("error")).contains("no such node"));
            Map<String, Object> q = json(http("POST", "/api/cluster/query",
                    "{\"nodeId\":\"nope\",\"sql\":\"SELECT 1\"}", null).body);
            assertEquals(Boolean.FALSE, q.get("ok"));
        } finally {
            stopAll();
        }
    }

    @Test
    public void testClusterEndpointsRequireAuthWhenUsersExist() throws Exception {
        startWeb();
        try {
            // 匿名引导首个用户（认证 opt-in 打开）
            Map<String, Object> createUser = json(http("POST", "/api/query",
                    "{\"sql\":\"CREATE USER 'root' PASSWORD 'secret'\"}", null).body);
            assertEquals(Boolean.TRUE, createUser.get("ok"));

            // 未登录访问集群/schema/databases → 401
            assertEquals(401, http("GET", "/api/cluster/nodes", null, null).status);
            assertEquals(401, http("POST", "/api/cluster/health", "{\"nodeId\":\"n1\"}", null).status);
            assertEquals(401, http("GET", "/api/cluster/schema?id=n1", null, null).status);
            assertEquals(401, http("GET", "/api/schema", null, null).status);
            assertEquals(401, http("GET", "/api/databases", null, null).status);

            // 登录后放行
            Map<String, Object> login = json(http("POST", "/api/login",
                    "{\"user\":\"root\",\"password\":\"secret\"}", null).body);
            assertEquals(Boolean.TRUE, login.get("ok"));
            String token = String.valueOf(login.get("token"));
            Map<String, Object> list = json(http("GET", "/api/cluster/nodes", null, token).body);
            assertEquals(Boolean.TRUE, list.get("ok"));
        } finally {
            stopAll();
        }
    }
}
