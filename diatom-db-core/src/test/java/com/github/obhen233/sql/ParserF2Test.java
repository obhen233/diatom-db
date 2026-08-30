package com.github.obhen233.sql;

import com.github.obhen233.sql.ast.BetweenExpr;
import com.github.obhen233.sql.ast.BinaryExpr;
import com.github.obhen233.sql.ast.CaseExpr;
import com.github.obhen233.sql.ast.ColumnRefExpr;
import com.github.obhen233.sql.ast.ExistsExpr;
import com.github.obhen233.sql.ast.Expression;
import com.github.obhen233.sql.ast.InExpr;
import com.github.obhen233.sql.ast.IsExpr;
import com.github.obhen233.sql.ast.LiteralExpr;
import com.github.obhen233.sql.ast.SelectStmt;
import com.github.obhen233.sql.ast.Statement;
import com.github.obhen233.sql.ast.UnionStmt;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * F2 解析测试：BETWEEN/IN/IS [NOT] NULL|TRUE|FALSE、CASE WHEN、EXISTS、
 * 派生表（FROM/JOIN）、顶层 UNION/UNION ALL。
 */
public class ParserF2Test {

    private static Statement parse(String sql) {
        return Parser.parse(sql);
    }

    // ==================== BETWEEN ====================

    @Test
    public void testBetween() {
        SelectStmt stmt = (SelectStmt) parse("SELECT id FROM t WHERE age BETWEEN 25 AND 30");
        BetweenExpr b = (BetweenExpr) stmt.where();
        assertEquals("age", ((ColumnRefExpr) b.value()).column());
        assertEquals(25L, ((LiteralExpr) b.low()).longValue());
        assertEquals(30L, ((LiteralExpr) b.high()).longValue());
        assertFalse(b.negated());
    }

    @Test
    public void testNotBetween() {
        SelectStmt stmt = (SelectStmt) parse("SELECT id FROM t WHERE age NOT BETWEEN 25 AND 30");
        BetweenExpr b = (BetweenExpr) stmt.where();
        assertTrue(b.negated());
    }

    @Test
    public void testBetweenLowerBoundArithmetic() {
        // BETWEEN 边界在加减层解析：25 * 2 整体作为下界
        SelectStmt stmt = (SelectStmt) parse("SELECT id FROM t WHERE age BETWEEN 25 * 2 AND 30 + 1");
        BetweenExpr b = (BetweenExpr) stmt.where();
        assertTrue(b.low() instanceof BinaryExpr);
    }

    // ==================== IN ====================

    @Test
    public void testInList() {
        SelectStmt stmt = (SelectStmt) parse("SELECT id FROM t WHERE id IN (1, 2, 3)");
        InExpr in = (InExpr) stmt.where();
        assertFalse(in.isSubquery());
        assertEquals(3, in.list().size());
        assertFalse(in.negated());
    }

    @Test
    public void testNotInList() {
        SelectStmt stmt = (SelectStmt) parse("SELECT id FROM t WHERE id NOT IN (1, 2)");
        InExpr in = (InExpr) stmt.where();
        assertTrue(in.negated());
        assertFalse(in.isSubquery());
        assertEquals(2, in.list().size());
    }

    @Test
    public void testInSubquery() {
        SelectStmt stmt = (SelectStmt) parse("SELECT id FROM t WHERE id IN (SELECT uid FROM u)");
        InExpr in = (InExpr) stmt.where();
        assertTrue(in.isSubquery());
        assertNotNull(in.subquery());
        assertEquals("uid", in.subquery().items().get(0).expr().toString());
    }

    // ==================== IS NULL / TRUE / FALSE ====================

    @Test
    public void testIsNull() {
        SelectStmt stmt = (SelectStmt) parse("SELECT id FROM t WHERE note IS NULL");
        IsExpr is = (IsExpr) stmt.where();
        assertEquals(IsExpr.Kind.NULL, is.kind());
        assertFalse(is.negated());
    }

    @Test
    public void testIsNotNull() {
        SelectStmt stmt = (SelectStmt) parse("SELECT id FROM t WHERE note IS NOT NULL");
        IsExpr is = (IsExpr) stmt.where();
        assertEquals(IsExpr.Kind.NULL, is.kind());
        assertTrue(is.negated());
    }

    @Test
    public void testIsTrueFalse() {
        SelectStmt stmt = (SelectStmt) parse("SELECT id FROM t WHERE flag IS TRUE");
        IsExpr is = (IsExpr) stmt.where();
        assertEquals(IsExpr.Kind.TRUE, is.kind());
        SelectStmt stmt2 = (SelectStmt) parse("SELECT id FROM t WHERE flag IS FALSE");
        assertEquals(IsExpr.Kind.FALSE, ((IsExpr) stmt2.where()).kind());
    }

    // ==================== CASE ====================

    @Test
    public void testSearchedCase() {
        SelectStmt stmt = (SelectStmt) parse(
                "SELECT CASE WHEN age >= 30 THEN 'senior' ELSE 'junior' END FROM t");
        CaseExpr c = (CaseExpr) stmt.items().get(0).expr();
        assertNull(c.base());
        assertEquals(1, c.whens().size());
        assertNotNull(c.elseExpr());
    }

    @Test
    public void testSimpleCase() {
        SelectStmt stmt = (SelectStmt) parse(
                "SELECT CASE id WHEN 1 THEN 'one' WHEN 2 THEN 'two' END FROM t");
        CaseExpr c = (CaseExpr) stmt.items().get(0).expr();
        assertNotNull(c.base());
        assertEquals("id", ((ColumnRefExpr) c.base()).column());
        assertEquals(2, c.whens().size());
        assertNull(c.elseExpr());
    }

    @Test
    public void testCaseNoWhenError() {
        try {
            parse("SELECT CASE END FROM t");
            fail("expected parse error for CASE without WHEN");
        } catch (SqlParseException e) {
            // expected
        }
    }

    // ==================== EXISTS ====================

    @Test
    public void testExists() {
        SelectStmt stmt = (SelectStmt) parse(
                "SELECT id FROM t WHERE EXISTS (SELECT id FROM u WHERE u.uid = t.id)");
        ExistsExpr e = (ExistsExpr) stmt.where();
        assertNotNull(e.subquery());
    }

    // ==================== 派生表 ====================

    @Test
    public void testDerivedTableFrom() {
        SelectStmt stmt = (SelectStmt) parse("SELECT d.id FROM (SELECT id FROM t) d");
        SelectStmt.TableSource src = stmt.tables().get(0);
        assertTrue(src.isSubquery());
        assertNotNull(src.subquery());
        assertEquals("d", src.alias());
        assertEquals("d", src.table());
    }

    @Test
    public void testDerivedTableJoin() {
        SelectStmt stmt = (SelectStmt) parse(
                "SELECT t.id FROM t JOIN (SELECT uid FROM u) j ON t.id = j.uid");
        assertEquals(1, stmt.tables().size());
        assertEquals("t", stmt.tables().get(0).table());
        assertEquals(1, stmt.joins().size());
        SelectStmt.Join j = stmt.joins().get(0);
        assertTrue(j.isSubquery());
        assertEquals("j", j.alias());
        assertNotNull(j.on());
    }

    @Test
    public void testDerivedTableRequiresAlias() {
        try {
            parse("SELECT * FROM (SELECT id FROM t)");
            fail("expected parse error for derived table without alias");
        } catch (SqlParseException e) {
            assertTrue(e.getMessage().contains("alias"));
        }
    }

    // ==================== UNION ====================

    @Test
    public void testUnionAll() {
        Statement s = parse("SELECT id FROM t WHERE id < 2 UNION ALL SELECT id FROM t WHERE id >= 2");
        assertTrue(s instanceof UnionStmt);
        UnionStmt u = (UnionStmt) s;
        assertTrue(u.all());
        assertTrue(u.left() instanceof SelectStmt);
        assertTrue(u.right() instanceof SelectStmt);
    }

    @Test
    public void testUnionDedup() {
        Statement s = parse("SELECT 1 AS x UNION SELECT 2 AS x");
        assertTrue(s instanceof UnionStmt);
        assertFalse(((UnionStmt) s).all());
    }

    @Test
    public void testUnionLeftDeepChain() {
        Statement s = parse("SELECT 1 AS x UNION ALL SELECT 2 AS x UNION ALL SELECT 3 AS x");
        assertTrue(s instanceof UnionStmt);
        UnionStmt u = (UnionStmt) s;
        assertTrue(u.left() instanceof UnionStmt);
        assertTrue(u.right() instanceof SelectStmt);
        assertEquals("SELECT 1 AS x UNION ALL SELECT 2 AS x UNION ALL SELECT 3 AS x",
                s.toString());
    }

    // ==================== 复合表达式 ====================

    @Test
    public void testCombinedPredicate() {
        // AND 优先级低于 OR；BETWEEN 与 IN 可混合
        SelectStmt stmt = (SelectStmt) parse(
                "SELECT id FROM t WHERE age BETWEEN 20 AND 40 AND id IN (1, 2)");
        BinaryExpr and = (BinaryExpr) stmt.where();
        assertEquals(TokenType.AND, and.op());
        assertTrue(and.left() instanceof BetweenExpr);
        assertTrue(and.right() instanceof InExpr);
    }

    @Test
    public void testInMissingParenError() {
        try {
            parse("SELECT id FROM t WHERE id IN 1, 2");
            fail("expected parse error for IN without parens");
        } catch (SqlParseException e) {
            assertTrue(e.getMessage().contains("after IN"));
        }
    }

    @Test
    public void testIsMissingOperandError() {
        try {
            parse("SELECT id FROM t WHERE id IS");
            fail("expected parse error for IS without operand");
        } catch (SqlParseException e) {
            assertTrue(e.getMessage().contains("expected NULL, TRUE or FALSE after IS"));
        }
    }
}
