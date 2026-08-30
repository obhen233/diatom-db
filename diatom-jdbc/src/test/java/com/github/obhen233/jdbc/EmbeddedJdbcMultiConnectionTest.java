package com.github.obhen233.jdbc;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * P38 嵌入式多连接共享引擎回归测试：同一数据目录的多个 JDBC 连接（上层连接池）共享同一引擎。
 * <p>
 * 修复前：每连接自建引擎实例 → row_mvcc 数据完全分叉（连接 2 看不到连接 1 建的表/插的行）、
 * 磁盘引擎多个实例写同一目录的 AOF/WAL/catalog → 文件竞争损坏。
 * 修复后：按 (dbPath, engineName) 经 {@link EmbeddedBackendManager} 共享引擎 + Executor
 * （引用计数），每连接持独立会话事务上下文与会话状态（与网络层一引擎多会话同模型）。
 */
public class EmbeddedJdbcMultiConnectionTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private String embeddedUrl(String folder) throws Exception {
        return "jdbc:diatom:" + temp.newFolder(folder).toPath().toAbsolutePath();
    }

    /** 两连接指向同一目录：连接 1 建表插行（自动提交），连接 2 立即可见。 */
    @Test
    public void testTwoConnectionsShareData() throws Exception {
        Class.forName("com.github.obhen233.jdbc.DiatomDriver");
        String url = embeddedUrl("db");
        try (Connection c1 = DriverManager.getConnection(url);
             Connection c2 = DriverManager.getConnection(url)) {
            try (Statement st = c1.createStatement()) {
                st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))");
                st.executeUpdate("INSERT INTO t VALUES (1, 'shared')");
            }
            try (Statement st = c2.createStatement();
                 ResultSet rs = st.executeQuery("SELECT v FROM t WHERE id = 1")) {
                assertTrue("connection 2 must see connection 1's committed data", rs.next());
                assertEquals("shared", rs.getString(1));
            }
        }
    }

    /** 跨连接事务隔离：连接 1 未提交 → 连接 2 不可见；提交后可见。 */
    @Test
    public void testCrossConnectionTransactionIsolation() throws Exception {
        Class.forName("com.github.obhen233.jdbc.DiatomDriver");
        String url = embeddedUrl("db");
        try (Connection c1 = DriverManager.getConnection(url);
             Connection c2 = DriverManager.getConnection(url)) {
            try (Statement st = c1.createStatement()) {
                st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))");
            }
            c1.setAutoCommit(false);
            try (Statement st = c1.createStatement()) {
                st.executeUpdate("INSERT INTO t VALUES (1)");
            }
            try (Statement st = c2.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t")) {
                assertTrue(rs.next());
                assertEquals("uncommitted row must be invisible to connection 2", 0L, rs.getLong(1));
            }
            c1.commit();
            try (Statement st = c2.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t")) {
                assertTrue(rs.next());
                assertEquals("committed row must be visible to connection 2", 1L, rs.getLong(1));
            }
        }
    }

    /** 池式并发：多线程各自开连接建表/插行/查回，全部成功且互不干扰。 */
    @Test
    public void testPoolLikeConcurrentConnections() throws Exception {
        Class.forName("com.github.obhen233.jdbc.DiatomDriver");
        String url = embeddedUrl("db");
        int n = 10;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            final int idx = i;
            futures.add(pool.submit(() -> {
                try (Connection c = DriverManager.getConnection(url);
                     Statement st = c.createStatement()) {
                    start.await();
                    String tbl = "t" + idx;
                    st.executeUpdate("CREATE TABLE " + tbl
                            + " (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))");
                    for (int k = 0; k < 5; k++) {
                        st.executeUpdate("INSERT INTO " + tbl + " VALUES (" + k + ", 'r" + k + "')");
                    }
                    try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + tbl)) {
                        assertTrue(rs.next());
                        assertEquals(5L, rs.getLong(1));
                    }
                    return null;
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(ie);
                }
            }));
        }
        start.countDown();
        for (Future<?> f : futures) {
            f.get(30, TimeUnit.SECONDS);
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
    }

    /** 引用计数 + 持久化：row_mem 下连接逐个关闭，末连接关闭才关引擎并落盘；重开数据仍在。 */
    @Test
    public void testLastClosePersistsForRowMem() throws Exception {
        Class.forName("com.github.obhen233.jdbc.DiatomDriver");
        Properties props = new Properties();
        props.setProperty("engine", "row_mem");
        String url = embeddedUrl("db");

        Connection c1 = DriverManager.getConnection(url, props);
        Connection c2 = DriverManager.getConnection(url, props);
        try (Statement st = c1.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))");
            st.executeUpdate("INSERT INTO t VALUES (1, 'persisted')");
        }
        // 关闭 c2：引擎仍被 c1 持有，c1 照常工作
        c2.close();
        try (Statement st = c1.createStatement();
             ResultSet rs = st.executeQuery("SELECT v FROM t")) {
            assertTrue(rs.next());
            assertEquals("persisted", rs.getString(1));
        }
        // 关闭 c1：末连接，关引擎并落盘
        c1.close();

        // 重开（同目录）：row_mem 持久化，数据仍在
        try (Connection c = DriverManager.getConnection(url, props);
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT v FROM t WHERE id = 1")) {
            assertTrue("row_mem data must survive full close/reopen", rs.next());
            assertEquals("persisted", rs.getString(1));
        }
    }
}
