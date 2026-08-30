package com.github.obhen233.jdbc;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.math.BigDecimal;
import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.sql.Types;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P11 嵌入式 JDBC 测试：jdbc:diatom:/path 进程内引擎全链路。
 * <p>
 * 覆盖：Driver 注册与 URL 解析、CRUD（Statement/PreparedStatement）、全部值类型读取、
 * 受影响行数、autoCommit=false 事务（回滚/提交/read-your-writes）、隔离级别设置、
 * 元数据（getTables/getColumns/getPrimaryKeys）、滚动结果集、批处理、错误处理、
 * 预处理注入防护、不支持能力（setBytes）。
 */
public class EmbeddedJdbcTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private String url;
    private Connection conn;

    @Before
    public void setUp() throws Exception {
        Class.forName("com.github.obhen233.jdbc.DiatomDriver");
        url = "jdbc:diatom:" + temp.newFolder("db").toPath().toAbsolutePath();
        conn = DriverManager.getConnection(url);
    }

    @After
    public void tearDown() throws Exception {
        if (conn != null && !conn.isClosed()) {
            conn.close();
        }
    }

    // ==================== 驱动 ====================

    @Test
    public void testDriverRegisteredAndAcceptsUrl() throws Exception {
        DatabaseMetaData md = conn.getMetaData();
        assertEquals("DiatomDB", md.getDatabaseProductName());
        assertTrue(md.getURL().startsWith("jdbc:diatom:"));
        assertTrue(conn.isValid(1));
        assertEquals(Connection.TRANSACTION_REPEATABLE_READ, conn.getTransactionIsolation());
    }

    @Test(expected = SQLException.class)
    public void testBadUrlRejected() throws Exception {
        DriverManager.getConnection("jdbc:unknown:xyz");
    }

    // ==================== CRUD ====================

    @Test
    public void testCrudViaStatement() throws Exception {
        try (Statement st = conn.createStatement()) {
            assertEquals(0, st.executeUpdate(
                    "CREATE TABLE users (id BIGINT NOT NULL, name VARCHAR NOT NULL, age INT, PRIMARY KEY (id))"));

            assertEquals(2, st.executeUpdate("INSERT INTO users VALUES (1, 'Alice', 30), (2, 'Bob', 25)"));
            assertEquals(2, st.getUpdateCount());

            assertEquals(1, st.executeUpdate("UPDATE users SET age = 31 WHERE id = 1"));

            try (ResultSet rs = st.executeQuery("SELECT id, name, age FROM users ORDER BY id")) {
                assertTrue(rs.next());
                assertEquals(1L, rs.getLong("id"));
                assertEquals("Alice", rs.getString("name"));
                assertEquals(31, rs.getInt("age"));
                assertTrue(rs.next());
                assertEquals("Bob", rs.getString(2));
                assertEquals(25, rs.getInt(3));
                assertFalse(rs.next());
            }

            // getUpdateCount 在 ResultSet 生效时为 -1
            assertEquals(-1, st.getUpdateCount());

            assertEquals(1, st.executeUpdate("DELETE FROM users WHERE id = 1"));
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM users")) {
                assertTrue(rs.next());
                assertEquals(1L, rs.getLong(1));
            }
        }
    }

    @Test
    public void testValueTypes() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, i INT, b BIGINT, f FLOAT, d DOUBLE, "
                    + "s VARCHAR, flag INT, PRIMARY KEY (id))");
            st.executeUpdate("INSERT INTO t VALUES (1, 42, 9000000000, 1.5, 2.75, 'hello', 1)");
            try (ResultSet rs = st.executeQuery("SELECT id, i, b, f, d, s, flag FROM t")) {
                assertTrue(rs.next());
                assertEquals(1L, rs.getLong("id"));
                assertEquals(42, rs.getInt("i"));
                assertEquals(9000000000L, rs.getLong("b"));
                assertEquals(1.5, rs.getDouble("f"), 1e-9);
                assertEquals(2.75, rs.getDouble("d"), 1e-9);
                assertEquals("hello", rs.getString("s"));
                assertTrue(rs.getBoolean("flag"));
                assertEquals("hello", rs.getObject("s"));
                assertEquals(42L, rs.getObject("i"));
                assertEquals(BigDecimal.valueOf(2.75), rs.getBigDecimal("d"));
            }
        }
    }

    @Test
    public void testNullHandling() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, s VARCHAR, PRIMARY KEY (id))");
            st.executeUpdate("INSERT INTO t VALUES (1, NULL)");
            try (ResultSet rs = st.executeQuery("SELECT s FROM t")) {
                assertTrue(rs.next());
                assertNull(rs.getString("s"));
                assertTrue(rs.wasNull());
                assertEquals(0, rs.getInt("s"));
            }
        }
    }

    @Test
    public void testEmptyResultSet() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))");
            try (ResultSet rs = st.executeQuery("SELECT id FROM t WHERE id > 100")) {
                assertFalse(rs.isBeforeFirst());
                assertFalse(rs.next());
            }
        }
    }

    @Test
    public void testExecute() throws Exception {
        try (Statement st = conn.createStatement()) {
            assertFalse(st.execute("CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))"));
            assertEquals(0, st.getUpdateCount());

            st.executeUpdate("INSERT INTO t VALUES (7)");

            assertTrue(st.execute("SELECT id FROM t"));
            ResultSet rs = st.getResultSet();
            assertTrue(rs.next());
            assertEquals(7L, rs.getLong(1));
        }
    }

    // ==================== PreparedStatement ====================

    @Test
    public void testPreparedStatementBasic() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR NOT NULL, PRIMARY KEY (id))");
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO t (id, name) VALUES (?, ?)")) {
            ps.setLong(1, 1);
            ps.setString(2, "foo");
            assertEquals(1, ps.executeUpdate());

            ps.setLong(1, 2);
            ps.setString(2, "bar");
            ps.executeUpdate();
        }
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT id, name FROM t ORDER BY id")) {
            assertTrue(rs.next());
            assertEquals(1L, rs.getLong(1));
            assertEquals("foo", rs.getString(2));
            assertTrue(rs.next());
            assertEquals("bar", rs.getString(2));
        }
    }

    /** 注入防护：参数含引号/分号/注释 → 按字面量存储，绝不执行。 */
    @Test
    public void testPreparedStatementInjectionSafe() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, note VARCHAR NOT NULL, PRIMARY KEY (id))");
        }
        String evil = "x'; DROP TABLE t; --";
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO t (id, note) VALUES (?, ?)")) {
            ps.setLong(1, 1);
            ps.setString(2, evil);
            ps.executeUpdate();
        }
        // 表仍存在、值按字面量存储
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT note FROM t WHERE id = 1")) {
            assertTrue(rs.next());
            assertEquals(evil, rs.getString(1));
        }
        // 注入式 WHERE 不命中
        try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM t WHERE note = ?")) {
            ps.setString(1, "x' OR '1'='1");
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(0L, rs.getLong(1));
            }
        }
    }

    @Test
    public void testPreparedStatementTooFewParams() throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO t (id) VALUES (?)")) {
            ps.setLong(1, 1);
            // 第二个占位符没设 —— 用两个占位符的 SQL 测试
        }
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO t (id, name) VALUES (?, ?)")) {
            ps.setLong(1, 1);
            try {
                ps.executeUpdate();
                fail("should throw: too few parameters");
            } catch (SQLException e) {
                assertTrue(e.getMessage().contains("too few parameters"));
            }
        }
    }

    @Test
    public void testSetBytesUnsupported() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, b VARBINARY, PRIMARY KEY (id))");
        }
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO t (id, b) VALUES (?, ?)")) {
            ps.setLong(1, 1);
            try {
                ps.setBytes(2, new byte[]{1, 2, 3});
                fail("setBytes should throw SQLFeatureNotSupportedException");
            } catch (SQLFeatureNotSupportedException expected) {
                // expected
            }
        }
    }

    // ==================== 事务 ====================

    @Test
    public void testTransactionRollback() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))");
        }
        conn.setAutoCommit(false);
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("INSERT INTO t VALUES (1, 'in-txn')");
            // read-your-writes：同连接可见
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t")) {
                assertTrue(rs.next());
                assertEquals(1L, rs.getLong(1));
            }
        }
        conn.rollback();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t")) {
            assertTrue(rs.next());
            assertEquals(0L, rs.getLong(1));
        }
        conn.setAutoCommit(true);
    }

    @Test
    public void testTransactionCommit() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))");
        }
        conn.setAutoCommit(false);
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("INSERT INTO t VALUES (1, 'committed')");
        }
        conn.commit();
        conn.setAutoCommit(true);
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT v FROM t")) {
            assertTrue(rs.next());
            assertEquals("committed", rs.getString(1));
        }
    }

    /** #33：SQL 显式 COMMIT 后 inTx 同步——后续语句开新事务，rollback 只回滚新事务部分。 */
    @Test
    public void testExplicitSqlCommitSyncsInTx() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))");
        }
        conn.setAutoCommit(false);
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("INSERT INTO t VALUES (1, 'committed-by-sql')"); // 惰性 BEGIN
            st.execute("COMMIT"); // 显式 SQL COMMIT（非 conn.commit()）
            st.executeUpdate("INSERT INTO t VALUES (2, 'second-txn')");      // 应开新事务
        }
        conn.rollback(); // 只回滚第二个事务；若 inTx 失步，INSERT 2 已自动提交、rollback 无对象
        conn.setAutoCommit(true);
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t")) {
            assertTrue(rs.next());
            assertEquals("INSERT 1 已提交、INSERT 2 被回滚", 1L, rs.getLong(1));
        }
    }

    /** #33：SQL 显式 ROLLBACK 后 inTx 同步——后续语句开新事务可正常提交。 */
    @Test
    public void testExplicitSqlRollbackSyncsInTx() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))");
        }
        conn.setAutoCommit(false);
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("INSERT INTO t VALUES (1, 'rolled-back-by-sql')"); // 惰性 BEGIN
            st.execute("ROLLBACK"); // 显式 SQL ROLLBACK
            st.executeUpdate("INSERT INTO t VALUES (2, 'kept')"); // 应开新事务
        }
        conn.commit();
        conn.setAutoCommit(true);
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT v FROM t ORDER BY id")) {
            assertTrue(rs.next());
            assertEquals("kept", rs.getString(1));
            assertFalse("INSERT 1 已被 SQL ROLLBACK 撤销", rs.next());
        }
    }

    @Test
    public void testAutoCommitSwitchCommitsPending() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))");
        }
        conn.setAutoCommit(false);
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("INSERT INTO t VALUES (1)");
        }
        // 切回自动提交：未决事务隐式提交
        conn.setAutoCommit(true);
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t")) {
            assertTrue(rs.next());
            assertEquals(1L, rs.getLong(1));
        }
    }

    @Test
    public void testSetIsolationLevel() throws Exception {
        conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        assertEquals(Connection.TRANSACTION_READ_COMMITTED, conn.getTransactionIsolation());
        conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        assertEquals(Connection.TRANSACTION_REPEATABLE_READ, conn.getTransactionIsolation());
        try {
            conn.setTransactionIsolation(Connection.TRANSACTION_READ_UNCOMMITTED);
            fail("READ_UNCOMMITTED should be unsupported");
        } catch (SQLFeatureNotSupportedException expected) {
            // expected
        }
    }

    // ==================== 元数据 ====================

    @Test
    public void testMetadataTablesAndColumns() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE emp (emp_id BIGINT NOT NULL, name VARCHAR NOT NULL, salary DOUBLE, PRIMARY KEY (emp_id))");
        }
        DatabaseMetaData md = conn.getMetaData();

        try (ResultSet tables = md.getTables(null, null, "%", null)) {
            assertTrue("should find emp table", containsTable(tables, "emp"));
        }

        try (ResultSet cols = md.getColumns(null, null, "emp", "%")) {
            assertTrue(cols.next());
            assertEquals("emp", cols.getString("TABLE_NAME"));
            assertEquals("emp_id", cols.getString("COLUMN_NAME"));
            assertEquals(Types.BIGINT, cols.getInt("DATA_TYPE"));
            assertEquals("BIGINT", cols.getString("TYPE_NAME"));
            assertTrue(cols.next());
            assertEquals("name", cols.getString("COLUMN_NAME"));
            assertEquals(Types.VARCHAR, cols.getInt("DATA_TYPE"));
            assertTrue(cols.next());
            assertEquals("salary", cols.getString("COLUMN_NAME"));
            assertEquals(Types.DOUBLE, cols.getInt("DATA_TYPE"));
            assertFalse(cols.next());
        }

        try (ResultSet pk = md.getPrimaryKeys(null, null, "emp")) {
            assertTrue(pk.next());
            assertEquals("emp_id", pk.getString("COLUMN_NAME"));
            assertFalse(pk.next());
        }
    }

    /** #51：KEY_SEQ 按表重置——两表各一主键，getPrimaryKeys(table=null) 枚举全表且每表 KEY_SEQ 均从 1 起。 */
    @Test
    public void testPrimaryKeySeqResetsPerTable() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE a1 (id BIGINT NOT NULL, PRIMARY KEY (id))");
            st.executeUpdate("CREATE TABLE a2 (id BIGINT NOT NULL, PRIMARY KEY (id))");
        }
        DatabaseMetaData md = conn.getMetaData();
        boolean sawA1 = false;
        boolean sawA2 = false;
        try (ResultSet pk = md.getPrimaryKeys(null, null, null)) {
            while (pk.next()) {
                String tn = pk.getString("TABLE_NAME");
                assertEquals("KEY_SEQ must start at 1 per table", 1, pk.getInt("KEY_SEQ"));
                if ("a1".equals(tn)) {
                    sawA1 = true;
                } else if ("a2".equals(tn)) {
                    sawA2 = true;
                }
            }
        }
        assertTrue("should see a1 primary key", sawA1);
        assertTrue("should see a2 primary key", sawA2);
    }

    /** #52：autoCommit=false 下元数据调用不触发惰性 BEGIN——否则 inTx=true 会拒绝 setTransactionIsolation。 */
    @Test
    public void testMetaDataNoImplicitTransaction() throws Exception {
        conn.setAutoCommit(false);
        DatabaseMetaData md = conn.getMetaData();
        try (ResultSet rs = md.getTables(null, null, "%", null)) {
            // 消费元数据结果集（嵌入式为真实 SQL 查询）
        }
        md.getCatalogs().close();
        // 若元数据隐式开了事务，此处会抛 "cannot change isolation level inside an active transaction"
        conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        assertEquals(Connection.TRANSACTION_READ_COMMITTED, conn.getTransactionIsolation());
        conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        conn.setAutoCommit(true);
    }

    private static boolean containsTable(ResultSet rs, String name) throws SQLException {
        while (rs.next()) {
            if (name.equals(rs.getString("TABLE_NAME"))) {
                return true;
            }
        }
        return false;
    }

    @Test
    public void testResultSetMetaData() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR NOT NULL, PRIMARY KEY (id))");
            try (ResultSet rs = st.executeQuery("SELECT id, name FROM t")) {
                ResultSetMetaData rsmd = rs.getMetaData();
                assertEquals(2, rsmd.getColumnCount());
                assertEquals("id", rsmd.getColumnName(1));
                assertEquals("id", rsmd.getColumnLabel(1));
                assertEquals(Types.BIGINT, rsmd.getColumnType(1));
                assertEquals("name", rsmd.getColumnName(2));
                assertEquals(Types.VARCHAR, rsmd.getColumnType(2));
            }
        }
    }

    // ==================== 滚动结果集 ====================

    @Test
    public void testScrollResultSet() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))");
            st.executeUpdate("INSERT INTO t VALUES (1), (2), (3)");
            try (ResultSet rs = st.executeQuery("SELECT id FROM t ORDER BY id")) {
                assertEquals(ResultSet.TYPE_SCROLL_INSENSITIVE, rs.getType());

                assertTrue(rs.last());
                assertEquals(3, rs.getRow());
                assertEquals(3L, rs.getLong(1));

                assertTrue(rs.first());
                assertEquals(1, rs.getRow());
                assertEquals(1L, rs.getLong(1));

                assertTrue(rs.absolute(2));
                assertEquals(2, rs.getRow());
                assertEquals(2L, rs.getLong(1));

                assertTrue(rs.relative(-1));
                assertEquals(1, rs.getRow());
                assertEquals(1L, rs.getLong(1));

                rs.afterLast();
                assertFalse(rs.next());
                rs.beforeFirst();
                assertTrue(rs.next());
                assertEquals(1L, rs.getLong(1));
            }
        }
    }

    // ==================== 批处理 ====================

    @Test
    public void testBatch() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR NOT NULL, PRIMARY KEY (id))");
        }
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO t (id, name) VALUES (?, ?)")) {
            for (int i = 1; i <= 3; i++) {
                ps.setLong(1, i);
                ps.setString(2, "r" + i);
                ps.addBatch();
            }
            int[] counts = ps.executeBatch();
            assertEquals(3, counts.length);
            for (int c : counts) {
                assertEquals(1, c);
            }
        }
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t")) {
            assertTrue(rs.next());
            assertEquals(3L, rs.getLong(1));
        }
    }

    // ==================== 错误处理 ====================

    @Test
    public void testErrorHandling() throws Exception {
        try (Statement st = conn.createStatement()) {
            try {
                st.executeUpdate("SELEC 1");
                fail("bad SQL should throw");
            } catch (SQLException e) {
                assertTrue(e.getMessage().contains("line") || e.getMessage().length() > 0);
            }
            try {
                st.executeQuery("SELECT * FROM no_such_table");
                fail("missing table should throw");
            } catch (SQLException e) {
                assertTrue(e.getMessage().contains("no such table"));
            }
            // 语句关闭后再用 → 报错
            st.close();
            try {
                st.executeQuery("SELECT 1");
                fail("closed statement should throw");
            } catch (SQLException e) {
                // expected
            }
        }
    }

    @Test
    public void testClosedConnectionRejectsUse() throws Exception {
        conn.close();
        assertTrue(conn.isClosed());
        try (Statement st = conn.createStatement()) {
            fail("closed connection should throw");
        } catch (SQLException e) {
            // expected
        }
    }

    // ==================== B9-B17 批次修复 ====================

    /** B11：getBigDecimal 精确构造长整型（旧代码统一走 toDouble 丢失 >2^53 精度）。 */
    @Test
    public void testGetBigDecimalLongPrecision() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))");
            st.executeUpdate("INSERT INTO t VALUES (9007199254740993)"); // 2^53 + 1
            try (ResultSet rs = st.executeQuery("SELECT id FROM t")) {
                assertTrue(rs.next());
                // double 表示 9007199254740993 → 9007199254740992（丢 1）；BigDecimal 须保留原值
                assertEquals(new BigDecimal("9007199254740993"), rs.getBigDecimal(1));
                assertEquals(9007199254740993L, rs.getLong(1));
            }
        }
    }

    /** B12：executeBatch 中途失败抛 BatchUpdateException，updateCounts 含成功项/失败项/未执行项。 */
    @Test
    public void testBatchFailureThrowsBatchUpdateException() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))");
        }
        try (Statement st = conn.createStatement()) {
            st.addBatch("INSERT INTO t VALUES (1)");
            st.addBatch("INSERT INTO t VALUES (1)"); // 重复主键 → 失败
            st.addBatch("INSERT INTO t VALUES (2)"); // 未执行
            try {
                st.executeBatch();
                fail("expected BatchUpdateException");
            } catch (BatchUpdateException e) {
                int[] counts = e.getUpdateCounts();
                assertEquals(3, counts.length);
                assertEquals(1, counts[0]);
                assertEquals(Statement.EXECUTE_FAILED, counts[1]);
                assertEquals(0, counts[2]);
            }
        }
        // 批已清空，第 1 条（自动提交）已落库
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t")) {
            assertTrue(rs.next());
            assertEquals(1L, rs.getLong(1));
        }
    }

    /** B17：重复列名 findColumn 取首列（putIfAbsent 保留先出现映射）。 */
    @Test
    public void testFindColumnFirstMatchOnDuplicateLabels() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))");
            st.executeUpdate("INSERT INTO t VALUES (1, 'x')");
            try (ResultSet rs = st.executeQuery("SELECT a.id, b.id FROM t a, t b")) {
                assertTrue(rs.next());
                assertEquals(1, rs.findColumn("id"));
                assertEquals(1L, rs.getLong(1));
            }
        }
    }

    /** B17：越界截断改报错（getInt 超出 INT 范围；正常值仍可读）。 */
    @Test
    public void testNumericRangeErrors() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE t (id BIGINT NOT NULL, d DOUBLE, PRIMARY KEY (id))");
            st.executeUpdate("INSERT INTO t VALUES (2147483648, 1.5)"); // > Integer.MAX_VALUE
            try (ResultSet rs = st.executeQuery("SELECT id, d FROM t")) {
                assertTrue(rs.next());
                try {
                    rs.getInt("id");
                    fail("getInt on out-of-range BIGINT should throw");
                } catch (SQLException e) {
                    assertTrue(e.getMessage().contains("INT range"));
                }
                try {
                    rs.getObject("id", Integer.class);
                    fail("getObject(Integer) on out-of-range should throw");
                } catch (SQLException e) {
                    assertTrue(e.getMessage().contains("INT range"));
                }
                assertEquals(2147483648L, rs.getLong("id"));
                assertEquals(1.5, rs.getDouble("d"), 1e-9);
            }
        }
    }

    /** B13：嵌入式无网络通道——setNetworkTimeout 抛 SQLFeatureNotSupportedException，get 返回 0。 */
    @Test
    public void testNetworkTimeoutUnsupportedEmbedded() throws Exception {
        try {
            conn.setNetworkTimeout(null, 5000);
            fail("embedded setNetworkTimeout should throw SQLFeatureNotSupportedException");
        } catch (SQLFeatureNotSupportedException expected) {
            // expected
        }
        assertEquals(0, conn.getNetworkTimeout());
        assertTrue(conn.isValid(5)); // 嵌入式 isValid(timeout) 直接校验，不设超时
    }
}
