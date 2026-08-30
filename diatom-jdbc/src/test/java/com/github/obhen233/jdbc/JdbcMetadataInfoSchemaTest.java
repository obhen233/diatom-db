package com.github.obhen233.jdbc;

import com.github.obhen233.engine.row.RowDiskEngine;
import com.github.obhen233.net.DatabaseServer;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * P28 JDBC 元数据走信息模式 + 库清单（#12）：{@link DatabaseMetaData#getTables} /
 * {@code getColumns}/{@code getCatalogs}/{@code getSchemas}/{@code getIndexInfo}/{@code getPrimaryKeys}
 * 经 information_schema 虚拟表解析，嵌入式与远程双后端结果一致；多库下
 * {@code TABLE_CAT}/{@code TABLE_SCHEM} 如实反映库清单（含根库 {@code ""} 与命名库）。
 */
public class JdbcMetadataInfoSchemaTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private DatabaseServer server;
    private int port;
    private Connection conn;

    // ==================== 嵌入式 ====================

    @Test
    public void testEmbeddedCatalogsSchemasTables() throws Exception {
        setUpEmbedded();
        try {
            try (Statement st = conn.createStatement()) {
                st.executeUpdate("CREATE DATABASE app");
                st.executeUpdate("CREATE TABLE app.t1 (id BIGINT NOT NULL, name VARCHAR, PRIMARY KEY (id))");
                st.executeUpdate("CREATE TABLE t0 (id BIGINT NOT NULL, PRIMARY KEY (id))");
            }
            DatabaseMetaData md = conn.getMetaData();

            // 库清单：命名库 + 系统库 information_schema
            assertTrue("catalog app", contains(md.getCatalogs(), "TABLE_CAT", "app"));
            assertTrue("catalog information_schema",
                    contains(md.getCatalogs(), "TABLE_CAT", "information_schema"));
            assertTrue("schema app", contains(md.getSchemas(), "TABLE_SCHEM", "app"));

            // 全库表清单：根库 t0（TABLE_CAT=""）+ 命名库 t1（TABLE_CAT="app"）
            try (ResultSet rs = md.getTables(null, null, "%", null)) {
                List<Object[]> rows = collect(rs);
                assertEquals("", tableCat(rows, rs, "t0"));
                assertEquals("app", tableCat(rows, rs, "t1"));
            }

            // catalog=app 过滤：只返回 app 库的表
            try (ResultSet rs = md.getTables("app", null, "%", null)) {
                List<Object[]> rows = collect(rs);
                assertTrue("t1 present", containsRow(rows, rs, "TABLE_NAME", "t1"));
                assertFalse("t0 absent", containsRow(rows, rs, "TABLE_NAME", "t0"));
            }
        } finally {
            conn.close();
        }
    }

    @Test
    public void testEmbeddedColumnsIndexesPrimaryKeys() throws Exception {
        setUpEmbedded();
        try {
            try (Statement st = conn.createStatement()) {
                st.executeUpdate("CREATE DATABASE app");
                st.executeUpdate("CREATE TABLE app.t1 (id BIGINT NOT NULL, name VARCHAR, PRIMARY KEY (id))");
                st.executeUpdate("INSERT INTO app.t1 VALUES (1, 'x')");
            }
            DatabaseMetaData md = conn.getMetaData();

            // getColumns 走信息模式：TABLE_CAT=app，序位/类型正确
            try (ResultSet cols = md.getColumns("app", null, "t1", "%")) {
                assertTrue(cols.next());
                assertEquals("app", cols.getString("TABLE_CAT"));
                assertEquals("t1", cols.getString("TABLE_NAME"));
                assertEquals("id", cols.getString("COLUMN_NAME"));
                assertEquals(Types.BIGINT, cols.getInt("DATA_TYPE"));
                assertEquals("BIGINT", cols.getString("TYPE_NAME"));
                assertEquals(1, cols.getInt("ORDINAL_POSITION"));
                assertEquals("NO", cols.getString("IS_NULLABLE"));
                assertTrue(cols.next());
                assertEquals("name", cols.getString("COLUMN_NAME"));
                assertEquals(Types.VARCHAR, cols.getInt("DATA_TYPE"));
                assertEquals(2, cols.getInt("ORDINAL_POSITION"));
                assertEquals("YES", cols.getString("IS_NULLABLE"));
                assertFalse(cols.next());
            }

            // getIndexInfo：PRIMARY 唯一索引，NON_UNIQUE=false
            try (ResultSet idx = md.getIndexInfo("app", null, "t1", false, false)) {
                assertTrue(idx.next());
                assertEquals("app", idx.getString("TABLE_CAT"));
                assertEquals("t1", idx.getString("TABLE_NAME"));
                assertEquals("PRIMARY", idx.getString("INDEX_NAME"));
                assertFalse(idx.getBoolean("NON_UNIQUE"));
                assertEquals("id", idx.getString("COLUMN_NAME"));
                assertFalse(idx.next());
            }

            // getPrimaryKeys：PRIMARY 列
            try (ResultSet pk = md.getPrimaryKeys("app", null, "t1")) {
                assertTrue(pk.next());
                assertEquals("id", pk.getString("COLUMN_NAME"));
                assertEquals("PRIMARY", pk.getString("PK_NAME"));
                assertFalse(pk.next());
            }
        } finally {
            conn.close();
        }
    }

    /** B10：getColumns 的 COLUMN_SIZE 反映声明长度 VARCHAR(n)；未声明回退默认显示宽度。 */
    @Test
    public void testColumnsColumnSizeFromDeclaredLength() throws Exception {
        setUpEmbedded();
        try {
            try (Statement st = conn.createStatement()) {
                st.executeUpdate("CREATE TABLE t1 (id BIGINT NOT NULL, name VARCHAR(50), PRIMARY KEY (id))");
            }
            try (ResultSet cols = conn.getMetaData().getColumns(null, null, "t1", "%")) {
                assertTrue(cols.next()); // id（BIGINT 定长，回退默认显示宽度）
                assertEquals("id", cols.getString("COLUMN_NAME"));
                assertTrue(cols.next()); // name（声明 50）
                assertEquals("name", cols.getString("COLUMN_NAME"));
                assertEquals(50, cols.getInt("COLUMN_SIZE"));
                assertFalse(cols.next());
            }
        } finally {
            conn.close();
        }
    }

    // ==================== 远程 ====================

    @Test
    public void testRemoteCatalogsTablesColumns() throws Exception {
        setUpRemote();
        try {
            try (Statement st = conn.createStatement()) {
                st.executeUpdate("CREATE DATABASE app");
                st.executeUpdate("CREATE TABLE app.rt1 (id BIGINT NOT NULL, PRIMARY KEY (id))");
                st.executeUpdate("CREATE TABLE rt0 (id BIGINT NOT NULL, PRIMARY KEY (id))");
            }
            DatabaseMetaData md = conn.getMetaData();

            assertTrue("catalog app", contains(md.getCatalogs(), "TABLE_CAT", "app"));
            assertTrue("schema app", contains(md.getSchemas(), "TABLE_SCHEM", "app"));

            try (ResultSet rs = md.getTables(null, null, "%", null)) {
                List<Object[]> rows = collect(rs);
                assertEquals("", tableCat(rows, rs, "rt0"));
                assertEquals("app", tableCat(rows, rs, "rt1"));
            }

            try (ResultSet cols = md.getColumns(null, null, "rt1", "%")) {
                assertTrue(cols.next());
                assertEquals("app", cols.getString("TABLE_CAT"));
                assertEquals("rt1", cols.getString("TABLE_NAME"));
                assertEquals("id", cols.getString("COLUMN_NAME"));
                assertEquals(Types.BIGINT, cols.getInt("DATA_TYPE"));
            }
        } finally {
            conn.close();
        }
    }

    // ==================== 工具 ====================

    private void setUpEmbedded() throws Exception {
        Class.forName("com.github.obhen233.jdbc.DiatomDriver");
        // 多库需持久化引擎（row_mem/row_disk 有 dataDirectory → MultiDbEngine 包装）
        Properties props = new Properties();
        props.setProperty("engine", RowDiskEngine.ENGINE_NAME);
        conn = DriverManager.getConnection(
                "jdbc:diatom:" + temp.newFolder("emb").toPath().toAbsolutePath(), props);
    }

    private void setUpRemote() throws Exception {
        Class.forName("com.github.obhen233.jdbc.DiatomDriver");
        server = new DatabaseServer("127.0.0.1", 0, temp.newFolder("rmt").toPath(),
                RowDiskEngine.ENGINE_NAME);
        server.start();
        port = server.port();
        conn = DriverManager.getConnection("jdbc:diatom://127.0.0.1:" + port);
    }

    @After
    public void tearDown() throws Exception {
        if (conn != null && !conn.isClosed()) {
            conn.close();
        }
        if (server != null) {
            server.close();
        }
    }

    /** 行集合是否含指定列=值（rs 可已消费，findColumn 只读列名）。 */
    private static boolean contains(ResultSet rs, String col, String value) throws Exception {
        return containsRow(collect(rs), rs, col, value);
    }

    private static boolean containsRow(List<Object[]> rows, ResultSet rs, String col, String value)
            throws Exception {
        int idx = colIndex(rs, col);
        for (Object[] r : rows) {
            if (value.equals(String.valueOf(r[idx]))) {
                return true;
            }
        }
        return false;
    }

    /** 在已收集行中查找 table 名行，返回其 TABLE_CAT；未找到返回 null。 */
    private static String tableCat(List<Object[]> rows, ResultSet rs, String table) throws Exception {
        int catIdx = colIndex(rs, "TABLE_CAT");
        int nameIdx = colIndex(rs, "TABLE_NAME");
        for (Object[] r : rows) {
            if (table.equals(String.valueOf(r[nameIdx]))) {
                return r[catIdx] == null ? null : String.valueOf(r[catIdx]);
            }
        }
        return null;
    }

    private static int colIndex(ResultSet rs, String col) throws Exception {
        return rs.findColumn(col) - 1;
    }

    private static List<Object[]> collect(ResultSet rs) throws Exception {
        List<Object[]> out = new ArrayList<>();
        while (rs.next()) {
            int n = rs.getMetaData().getColumnCount();
            Object[] r = new Object[n];
            for (int i = 1; i <= n; i++) {
                r[i - 1] = rs.getObject(i);
            }
            out.add(r);
        }
        return out;
    }
}
