package com.github.obhen233.sql;

import com.github.obhen233.sql.ast.Expression;
import com.github.obhen233.sql.ast.SelectStmt;
import com.github.obhen233.sql.ast.Statement;
import com.github.obhen233.sql.ast.WindowCallExpr;
import com.github.obhen233.sql.ast.WindowSpec;
import com.github.obhen233.sql.ast.WithStmt;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P31 窗口函数与递归查询解析测试：OVER 窗口规格、帧（ROWS/RANGE、BETWEEN 边界）、
 * WITH [RECURSIVE] CTE（列名表、UNION [ALL] 递归体、多 CTE 依序）。
 */
public class ParserWindowTest {

    private static Statement parse(String sql) {
        return Parser.parse(sql);
    }

    private static SelectStmt select(String sql) {
        return (SelectStmt) parse(sql);
    }

    private static WindowCallExpr firstWindow(SelectStmt s) {
        Expression e = s.items().get(0).expr();
        assertTrue(e instanceof WindowCallExpr);
        return (WindowCallExpr) e;
    }

    @Test
    public void testWindowSpecOrderBy() {
        SelectStmt s = select("SELECT ROW_NUMBER() OVER (ORDER BY id) AS rn FROM users");
        WindowCallExpr w = firstWindow(s);
        assertEquals("ROW_NUMBER", w.name());
        assertTrue(w.args().isEmpty());
        assertTrue(w.spec().partitionBy().isEmpty());
        assertEquals(1, w.spec().orderBy().size());
        assertFalse(w.spec().orderBy().get(0).desc());
        assertNull(w.spec().frame());
    }

    @Test
    public void testWindowSpecFull() {
        SelectStmt s = select("SELECT SUM(age) OVER (PARTITION BY dept ORDER BY salary DESC "
                + "ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) FROM t");
        WindowCallExpr w = firstWindow(s);
        assertEquals("SUM", w.name());
        assertEquals(1, w.spec().partitionBy().size());
        assertEquals(1, w.spec().orderBy().size());
        assertTrue(w.spec().orderBy().get(0).desc());
        WindowSpec.Frame f = w.spec().frame();
        assertNotNull(f);
        assertEquals(WindowSpec.Frame.Unit.ROWS, f.unit);
        assertEquals(WindowSpec.Frame.BoundType.N_PRECEDING, f.start.type);
        assertEquals(1L, f.start.n);
        assertEquals(WindowSpec.Frame.BoundType.CURRENT_ROW, f.end.type);
    }

    @Test
    public void testWindowRangeFrame() {
        SelectStmt s = select("SELECT ROW_NUMBER() OVER (ORDER BY id "
                + "RANGE BETWEEN UNBOUNDED PRECEDING AND UNBOUNDED FOLLOWING) FROM t");
        WindowCallExpr w = firstWindow(s);
        WindowSpec.Frame f = w.spec().frame();
        assertEquals(WindowSpec.Frame.Unit.RANGE, f.unit);
        assertEquals(WindowSpec.Frame.BoundType.UNBOUNDED_PRECEDING, f.start.type);
        assertEquals(WindowSpec.Frame.BoundType.UNBOUNDED_FOLLOWING, f.end.type);
    }

    @Test
    public void testWindowSingleBoundShorthand() {
        SelectStmt s = select("SELECT SUM(x) OVER (ORDER BY id ROWS 2 PRECEDING) FROM t");
        WindowCallExpr w = firstWindow(s);
        WindowSpec.Frame f = w.spec().frame();
        assertEquals(WindowSpec.Frame.BoundType.N_PRECEDING, f.start.type);
        assertEquals(2L, f.start.n);
        assertNull(f.end); // 简写：结束默认 CURRENT ROW（执行期归一化）
    }

    @Test
    public void testWindowEmptyOver() {
        SelectStmt s = select("SELECT ROW_NUMBER() OVER () FROM t");
        WindowCallExpr w = firstWindow(s);
        assertTrue(w.spec().partitionBy().isEmpty());
        assertTrue(w.spec().orderBy().isEmpty());
        assertNull(w.spec().frame());
    }

    @Test
    public void testMissingOverParen() {
        try {
            parse("SELECT ROW_NUMBER() OVER FROM t");
            fail("expected parse error");
        } catch (SqlParseException e) {
            // expected '(' after OVER
        }
    }

    @Test
    public void testWithRecursiveUnionAll() {
        WithStmt w = (WithStmt) parse("WITH RECURSIVE t(n) AS "
                + "(SELECT 1 AS n UNION ALL SELECT n + 1 FROM t WHERE n < 5) SELECT n FROM t");
        assertTrue(w.recursive());
        assertEquals(1, w.ctes().size());
        WithStmt.Cte cte = w.ctes().get(0);
        assertEquals("t", cte.name());
        assertEquals(java.util.Collections.singletonList("n"), cte.columns());
        assertNotNull(cte.anchor());
        assertNotNull(cte.recursiveTerm());
        assertTrue(cte.unionAll());
        assertTrue(cte.isRecursive());
    }

    @Test
    public void testWithRecursiveUnion() {
        WithStmt w = (WithStmt) parse("WITH RECURSIVE t(n) AS "
                + "(SELECT 1 AS n UNION SELECT n FROM t WHERE n < 3) SELECT n FROM t");
        WithStmt.Cte cte = w.ctes().get(0);
        assertFalse(cte.unionAll());
        assertTrue(cte.isRecursive());
    }

    @Test
    public void testWithNonRecursive() {
        WithStmt w = (WithStmt) parse("WITH big AS (SELECT id FROM users) SELECT id FROM big");
        assertFalse(w.recursive());
        WithStmt.Cte cte = w.ctes().get(0);
        assertEquals("big", cte.name());
        assertNull(cte.recursiveTerm());
        assertFalse(cte.isRecursive());
        assertEquals("big", ((SelectStmt) w.select()).tables().get(0).effectiveName());
    }

    @Test
    public void testWithMultipleCtes() {
        WithStmt w = (WithStmt) parse("WITH a AS (SELECT 1 AS x), "
                + "b AS (SELECT 2 AS y) SELECT x, y FROM a, b");
        assertEquals(2, w.ctes().size());
        assertEquals("a", w.ctes().get(0).name());
        assertEquals("b", w.ctes().get(1).name());
    }

    @Test
    public void testMissingCteBodyParen() {
        try {
            parse("WITH t AS (SELECT 1");
            fail("expected parse error");
        } catch (SqlParseException e) {
            // missing ')' after CTE body
        }
    }

    @Test
    public void testWindowSelectable() {
        // 窗口函数可出现在 ORDER BY（解析层放行，执行层改写）
        SelectStmt s = select("SELECT id FROM t ORDER BY ROW_NUMBER() OVER (ORDER BY id)");
        assertEquals(1, s.orderBy().size());
        assertTrue(s.orderBy().get(0).expr() instanceof WindowCallExpr);
    }

    @Test
    public void testWindowArgs() {
        SelectStmt s = select("SELECT LAG(name, 2, 'x') OVER (PARTITION BY dept ORDER BY id) FROM t");
        WindowCallExpr w = firstWindow(s);
        assertEquals(3, w.args().size());
        assertEquals(1, w.spec().partitionBy().size());
    }
}
