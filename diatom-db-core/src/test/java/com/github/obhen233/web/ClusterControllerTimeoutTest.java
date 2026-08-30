package com.github.obhen233.web;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * #29：集群控制器远程 fetch 有限读超时——挂死节点（accept 后不响应）在超时内返回错误 JSON，
 * 不无限阻塞；不可达节点快速失败。
 */
public class ClusterControllerTimeoutTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    /** 静默节点：accept 连接后不读不写（挂死），触发客户端读超时。 */
    private static ServerSocket silentServer() throws IOException {
        ServerSocket ss = new ServerSocket(0);
        Thread t = new Thread(() -> {
            try {
                while (!ss.isClosed()) {
                    Socket s = ss.accept();
                    s.setSoTimeout(0);
                    // 保持打开但不读写 → 客户端读超时
                }
            } catch (IOException ignored) {
                // 测试结束 ss.close() 抛 SocketException，正常退出
            }
        }, "silent-server");
        t.setDaemon(true);
        t.start();
        return ss;
    }

    private static ClusterQueryRequest req(String nodeId, String sql) {
        ClusterQueryRequest r = new ClusterQueryRequest();
        r.setNodeId(nodeId);
        r.setSql(sql);
        return r;
    }

    @Test
    public void testHungNodeReturnsErrorWithinTimeout() throws Exception {
        ServerSocket silent = silentServer();
        try {
            ClusterManager mgr = new ClusterManager(temp.newFolder("nodes").toPath());
            ClusterController ctl = new ClusterController(mgr, 300);
            String id = mgr.register("127.0.0.1", silent.getLocalPort(), "hung");

            long start = System.nanoTime();
            Map<String, Object> out = ctl.query(req(id, "SELECT 1"));
            long elapsed = (System.nanoTime() - start) / 1_000_000L;

            assertEquals(Boolean.FALSE, out.get("ok"));
            assertNotNull("error should be present", out.get("error"));
            assertTrue("must return within ~2s (read timeout 300ms), got " + elapsed + "ms", elapsed < 2000);
        } finally {
            silent.close();
        }
    }

    @Test
    public void testUnreachableNodeReturnsError() throws Exception {
        // 找一个立即释放的空闲端口（无监听）→ ConnectException 快速失败
        int closedPort;
        try (ServerSocket ss = new ServerSocket(0)) {
            closedPort = ss.getLocalPort();
        }
        ClusterManager mgr = new ClusterManager(temp.newFolder("nodes2").toPath());
        ClusterController ctl = new ClusterController(mgr, 300);
        String id = mgr.register("127.0.0.1", closedPort, "dead");

        Map<String, Object> out = ctl.query(req(id, "SELECT 1"));
        assertEquals(Boolean.FALSE, out.get("ok"));
        assertNotNull("error should be present", out.get("error"));
    }
}
