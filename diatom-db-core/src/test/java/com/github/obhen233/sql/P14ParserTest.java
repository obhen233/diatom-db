package com.github.obhen233.sql;

import com.github.obhen233.sql.ast.CastExpr;
import com.github.obhen233.sql.ast.ColumnRefExpr;
import com.github.obhen233.sql.ast.ConvertExpr;
import com.github.obhen233.sql.ast.CreateTableStmt;
import com.github.obhen233.sql.ast.Expression;
import com.github.obhen233.sql.ast.LikeExpr;
import com.github.obhen233.sql.ast.SelectStmt;
import com.github.obhen233.sql.ast.Statement;
import com.github.obhen233.type.DataType;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * P14 解析器测试：列级/表级 CHARACTER SET/COLLATE、反引号转义保留字作列名、
 * LIKE/NOT LIKE、CONVERT(... USING ...)、CAST(... AS ... [CHARACTER SET cs])。
 */
public class P14ParserTest {

    private static Statement parse(String sql) {
        return Parser.parse(sql);
    }

    // ==================== CHARACTER SET / COLLATE ====================

    @Test
    public void testColumnCharacterSet() {
        CreateTableStmt stmt = (CreateTableStmt) parse(
                "CREATE TABLE t (name VARCHAR CHARACTER SET gbk)");
        CreateTableStmt.ColumnDef c = stmt.columns().get(0);
        assertEquals("gbk", c.charset());
        assertNull(c.collation());
        assertEquals(DataType.VARCHAR, c.type());
        assertNull(c.length());
    }

    @Test
    public void testColumnCollateOnly() {
        CreateTableStmt stmt = (CreateTableStmt) parse(
                "CREATE TABLE t (name VARCHAR COLLATE gbk_chinese_ci)");
        CreateTableStmt.ColumnDef c = stmt.columns().get(0);
        assertNull(c.charset());
        assertEquals("gbk_chinese_ci", c.collation());
    }

    @Test
    public void testColumnCharsetAndCollateFull() {
        CreateTableStmt stmt = (CreateTableStmt) parse(
                "CREATE TABLE t (name VARCHAR(100) CHARACTER SET gbk COLLATE gbk_chinese_ci NOT NULL PRIMARY KEY)");
        CreateTableStmt.ColumnDef c = stmt.columns().get(0);
        assertEquals("gbk", c.charset());
        assertEquals("gbk_chinese_ci", c.collation());
        assertEquals(Integer.valueOf(100), c.length());
        assertTrue(c.notNull());
        assertTrue(c.primaryKey());
        assertEquals("name", stmt.primaryKeyColumn());
    }

    @Test
    public void testCharsetAlias() {
        CreateTableStmt stmt = (CreateTableStmt) parse(
                "CREATE TABLE t (name VARCHAR CHARSET utf8)");
        assertEquals("utf8", stmt.columns().get(0).charset());
    }

    @Test
    public void testTableLevelDefaultCharsetCollate() {
        CreateTableStmt stmt = (CreateTableStmt) parse(
                "CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR NOT NULL, PRIMARY KEY (id))"
                        + " DEFAULT CHARSET=gbk COLLATE=gbk_chinese_ci");
        assertEquals("gbk", stmt.defaultCharset());
        assertEquals("gbk_chinese_ci", stmt.defaultCollation());
        assertEquals("id", stmt.primaryKeyColumn());
    }

    @Test
    public void testTableLevelDefaultWithoutEquals() {
        CreateTableStmt stmt = (CreateTableStmt) parse(
                "CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id)) DEFAULT CHARSET utf8 COLLATE utf8_ci");
        assertEquals("utf8", stmt.defaultCharset());
        assertEquals("utf8_ci", stmt.defaultCollation());
    }

    @Test
    public void testBacktickLikeColumnName() {
        CreateTableStmt stmt = (CreateTableStmt) parse(
                "CREATE TABLE t (`like` VARCHAR NOT NULL, PRIMARY KEY (`like`))");
        assertEquals("like", stmt.columns().get(0).name());
        assertEquals("like", stmt.primaryKeyColumn());
    }

    // ==================== LIKE / NOT LIKE ====================

    @Test
    public void testLikeExpr() {
        SelectStmt stmt = (SelectStmt) parse("SELECT * FROM t WHERE name LIKE 'a%'");
        Expression where = stmt.where();
        assertTrue(where instanceof LikeExpr);
        LikeExpr like = (LikeExpr) where;
        assertFalse(like.negated());
        assertEquals("name", ((ColumnRefExpr) like.left()).column());
        assertEquals("a%", ((com.github.obhen233.sql.ast.LiteralExpr) like.right()).stringValue());
    }

    @Test
    public void testNotLikeExpr() {
        SelectStmt stmt = (SelectStmt) parse("SELECT * FROM t WHERE name NOT LIKE 'a%'");
        Expression where = stmt.where();
        assertTrue(where instanceof LikeExpr);
        assertTrue(((LikeExpr) where).negated());
    }

    @Test
    public void testLikeAsProjection() {
        SelectStmt stmt = (SelectStmt) parse("SELECT name LIKE 'x%' AS m FROM t");
        assertTrue(stmt.items().get(0).expr() instanceof LikeExpr);
    }

    // ==================== CONVERT / CAST ====================

    @Test
    public void testConvertUsing() {
        SelectStmt stmt = (SelectStmt) parse("SELECT CONVERT(name USING gbk) FROM t");
        Expression e = stmt.items().get(0).expr();
        assertTrue(e instanceof ConvertExpr);
        ConvertExpr conv = (ConvertExpr) e;
        assertEquals("gbk", conv.charset());
        assertEquals("name", ((ColumnRefExpr) conv.source()).column());
    }

    @Test
    public void testCastVarcharWithCharset() {
        SelectStmt stmt = (SelectStmt) parse("SELECT CAST(name AS VARCHAR(20) CHARACTER SET gbk) FROM t");
        Expression e = stmt.items().get(0).expr();
        assertTrue(e instanceof CastExpr);
        CastExpr cast = (CastExpr) e;
        assertEquals(DataType.VARCHAR, cast.type());
        assertEquals(Integer.valueOf(20), cast.length());
        assertEquals("gbk", cast.charset());
    }

    @Test
    public void testCastNumeric() {
        SelectStmt stmt = (SelectStmt) parse("SELECT CAST(age AS BIGINT) FROM t");
        CastExpr cast = (CastExpr) stmt.items().get(0).expr();
        assertEquals(DataType.BIGINT, cast.type());
        assertNull(cast.length());
        assertNull(cast.charset());
    }

    @Test
    public void testCastVarBinary() {
        SelectStmt stmt = (SelectStmt) parse("SELECT CAST(name AS VARBINARY CHARACTER SET gbk) FROM t");
        CastExpr cast = (CastExpr) stmt.items().get(0).expr();
        assertEquals(DataType.VARBINARY, cast.type());
        assertNull(cast.length());
        assertEquals("gbk", cast.charset());
    }
}
