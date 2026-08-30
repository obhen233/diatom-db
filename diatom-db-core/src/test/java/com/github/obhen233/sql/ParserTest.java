package com.github.obhen233.sql;

import com.github.obhen233.sql.ast.BinaryExpr;
import com.github.obhen233.sql.ast.BlockStmt;
import com.github.obhen233.sql.ast.CallStmt;
import com.github.obhen233.sql.ast.ColumnRefExpr;
import com.github.obhen233.sql.ast.CreateTableStmt;
import com.github.obhen233.sql.ast.DatabaseStmt;
import com.github.obhen233.sql.ast.DeclareStmt;
import com.github.obhen233.sql.ast.DeleteStmt;
import com.github.obhen233.sql.ast.ExplainStmt;
import com.github.obhen233.sql.ast.Expression;
import com.github.obhen233.sql.ast.FuncCallExpr;
import com.github.obhen233.sql.ast.IfStmt;
import com.github.obhen233.sql.ast.InsertStmt;
import com.github.obhen233.sql.ast.LiteralExpr;
import com.github.obhen233.sql.ast.NextValueForExpr;
import com.github.obhen233.sql.ast.ProcedureStmt;
import com.github.obhen233.sql.ast.ReturnStmt;
import com.github.obhen233.sql.ast.SelectStmt;
import com.github.obhen233.sql.ast.SequenceStmt;
import com.github.obhen233.sql.ast.SetStmt;
import com.github.obhen233.sql.ast.SignalStmt;
import com.github.obhen233.sql.ast.StarExpr;
import com.github.obhen233.sql.ast.Statement;
import com.github.obhen233.sql.ast.TransactionStmt;
import com.github.obhen233.sql.ast.TriggerStmt;
import com.github.obhen233.sql.ast.UnaryExpr;
import com.github.obhen233.sql.ast.UpdateStmt;
import com.github.obhen233.sql.ast.ViewStmt;
import com.github.obhen233.sql.ast.WhileStmt;
import com.github.obhen233.type.DataType;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P7 递归下降解析器单测：五类语句 AST、表达式优先级（算数/比较/逻辑/一元）、
 * 字面量、函数调用、限定列/通配符、别名、错误定位（行列号）。
 */
public class ParserTest {

    private static Statement parse(String sql) {
        return Parser.parse(sql);
    }

    // ==================== SELECT ====================

    @Test
    public void testSelectBasic() {
        SelectStmt stmt = (SelectStmt) parse("SELECT id, name FROM t WHERE id = 1 AND age > 18");
        assertFalse(stmt.distinct());
        assertEquals("t", stmt.table());

        List<SelectStmt.SelectItem> items = stmt.items();
        assertEquals(2, items.size());
        assertNull(items.get(0).alias());
        ColumnRefExpr c0 = (ColumnRefExpr) items.get(0).expr();
        assertEquals("id", c0.column());
        ColumnRefExpr c1 = (ColumnRefExpr) items.get(1).expr();
        assertEquals("name", c1.column());

        assertTrue(stmt.where() instanceof BinaryExpr);
        BinaryExpr and = (BinaryExpr) stmt.where();
        assertEquals(TokenType.AND, and.op());
        BinaryExpr eq = (BinaryExpr) and.left();
        assertEquals(TokenType.EQ, eq.op());
        assertEquals("id", ((ColumnRefExpr) eq.left()).column());
        assertEquals(1L, ((LiteralExpr) eq.right()).longValue());
        BinaryExpr gt = (BinaryExpr) and.right();
        assertEquals(TokenType.GT, gt.op());
        assertEquals("age", ((ColumnRefExpr) gt.left()).column());
        assertEquals(18L, ((LiteralExpr) gt.right()).longValue());

        assertTrue(stmt.orderBy().isEmpty());
        // 无分页子句：page 默认 0，size 为 null
        assertEquals(0, stmt.page());
        assertNull(stmt.size());
        assertFalse(stmt.paginated());
    }

    @Test
    public void testSelectStar() {
        SelectStmt stmt = (SelectStmt) parse("SELECT * FROM t");
        assertEquals(1, stmt.items().size());
        assertTrue(stmt.items().get(0).expr() instanceof StarExpr);
    }

    @Test
    public void testSelectDistinctAndPagination() {
        SelectStmt stmt = (SelectStmt) parse("SELECT DISTINCT * FROM t PAGE 2 SIZE 10");
        assertTrue(stmt.distinct());
        assertTrue(stmt.items().get(0).expr() instanceof StarExpr);
        assertTrue(stmt.paginated());
        assertEquals(2, stmt.page());
        assertEquals(Integer.valueOf(10), stmt.size());
    }

    @Test
    public void testSelectSizeOnlyPageDefaultsZero() {
        SelectStmt stmt = (SelectStmt) parse("SELECT * FROM t SIZE 5");
        assertTrue(stmt.paginated());
        assertEquals(0, stmt.page());
        assertEquals(Integer.valueOf(5), stmt.size());
    }

    @Test
    public void testSelectPaginationPageZero() {
        SelectStmt stmt = (SelectStmt) parse("SELECT * FROM t PAGE 0 SIZE 20");
        assertTrue(stmt.paginated());
        assertEquals(0, stmt.page());
        assertEquals(Integer.valueOf(20), stmt.size());
    }

    // #60：SIZE 0 / LIMIT 0 合法（执行层返回空结果），不再报 out of range
    @Test
    public void testSizeAndLimitZeroAllowed() {
        SelectStmt s = (SelectStmt) parse("SELECT * FROM t PAGE 0 SIZE 0");
        assertTrue(s.paginated());
        assertEquals(0, s.page());
        assertEquals(Integer.valueOf(0), s.size());
        assertNull(s.offset());
        s = (SelectStmt) parse("SELECT * FROM t SIZE 0");
        assertTrue(s.paginated());
        assertEquals(Integer.valueOf(0), s.size());
        s = (SelectStmt) parse("SELECT * FROM t LIMIT 0");
        assertTrue(s.paginated());
        assertEquals(Integer.valueOf(0), s.size());
        assertEquals(Integer.valueOf(0), s.offset());
        s = (SelectStmt) parse("SELECT * FROM t LIMIT 0, 5");
        assertEquals(Integer.valueOf(0), s.offset());
        assertEquals(Integer.valueOf(5), s.size());
    }

    @Test
    public void testSelectQualifiedColumnAndFunc() {
        SelectStmt stmt = (SelectStmt) parse("SELECT t.*, COUNT(*) AS cnt FROM t");
        StarExpr star = (StarExpr) stmt.items().get(0).expr();
        assertEquals("t", star.qualifier());
        FuncCallExpr func = (FuncCallExpr) stmt.items().get(1).expr();
        assertEquals("COUNT", func.name());
        assertEquals(1, func.args().size());
        assertTrue(func.args().get(0) instanceof StarExpr);
        assertEquals("cnt", stmt.items().get(1).alias());
    }

    @Test
    public void testSelectOrderBy() {
        SelectStmt stmt = (SelectStmt) parse("SELECT a FROM t ORDER BY a DESC, b");
        List<SelectStmt.OrderItem> orderBy = stmt.orderBy();
        assertEquals(2, orderBy.size());
        assertTrue(orderBy.get(0).desc());
        assertEquals("a", ((ColumnRefExpr) orderBy.get(0).expr()).column());
        assertFalse(orderBy.get(1).desc());
        assertEquals("b", ((ColumnRefExpr) orderBy.get(1).expr()).column());
    }

    @Test
    public void testSelectAlias() {
        SelectStmt stmt = (SelectStmt) parse("SELECT a AS x, b y FROM t");
        assertEquals("x", stmt.items().get(0).alias());
        assertEquals("y", stmt.items().get(1).alias());
    }

    @Test
    public void testSelectTrailingSemicolon() {
        SelectStmt stmt = (SelectStmt) parse("SELECT * FROM t;");
        assertEquals("t", stmt.table());
    }

    @Test
    public void testLiterals() {
        SelectStmt stmt = (SelectStmt) parse("SELECT 1, 1.5, 2e3, 'it''s', TRUE, FALSE, NULL FROM t");
        List<SelectStmt.SelectItem> items = stmt.items();
        assertEquals(7, items.size());

        LiteralExpr i0 = (LiteralExpr) items.get(0).expr();
        assertEquals(LiteralExpr.Kind.INT, i0.kind());
        assertEquals(1L, i0.longValue());

        LiteralExpr i1 = (LiteralExpr) items.get(1).expr();
        assertEquals(LiteralExpr.Kind.DOUBLE, i1.kind());
        assertEquals(1.5, i1.doubleValue(), 1e-9);

        LiteralExpr i2 = (LiteralExpr) items.get(2).expr();
        assertEquals(LiteralExpr.Kind.DOUBLE, i2.kind());
        assertEquals(2000.0, i2.doubleValue(), 1e-9);

        LiteralExpr i3 = (LiteralExpr) items.get(3).expr();
        assertEquals(LiteralExpr.Kind.STRING, i3.kind());
        assertEquals("it's", i3.stringValue());

        LiteralExpr i4 = (LiteralExpr) items.get(4).expr();
        assertEquals(LiteralExpr.Kind.BOOL, i4.kind());
        assertTrue(i4.boolValue());

        LiteralExpr i5 = (LiteralExpr) items.get(5).expr();
        assertEquals(LiteralExpr.Kind.BOOL, i5.kind());
        assertFalse(i5.boolValue());

        LiteralExpr i6 = (LiteralExpr) items.get(6).expr();
        assertTrue(i6.isNull());
    }

    // #24 B5：整数溢出归 PARSE_ERROR（旧代码裸抛 NumberFormatException），合法 Long.MAX_VALUE 可解析
    @Test
    public void testLiteralIntegerOverflow() {
        try {
            Parser.parse("SELECT 99999999999999999999 FROM t");
            fail("expected SqlParseException for integer overflow");
        } catch (SqlParseException e) {
            assertEquals(1, e.line());
            assertEquals(8, e.col());
            assertTrue(e.getMessage(), e.getMessage().contains("integer out of range"));
        }
        LiteralExpr ok = (LiteralExpr) ((SelectStmt) parse("SELECT 9223372036854775807 FROM t"))
                .items().get(0).expr();
        assertEquals(LiteralExpr.Kind.INT, ok.kind());
        assertEquals(9223372036854775807L, ok.longValue());
    }

    // #38：浮点溢出归 PARSE_ERROR（Double.parseDouble 越界返回 Infinity 而非抛异常），
    // 下溢收敛到 0.0 不是错误，合法边界不误伤。
    @Test
    public void testFloatingPointOverflow() {
        try {
            Parser.parse("SELECT 1e999 FROM t");
            fail("expected SqlParseException for floating-point overflow");
        } catch (SqlParseException e) {
            assertEquals(1, e.line());
            assertEquals(8, e.col());
            assertTrue(e.getMessage(), e.getMessage().contains("floating-point out of range"));
        }
        try {
            Parser.parse("SELECT 1e4000000000 FROM t");
            fail("expected SqlParseException for floating-point overflow");
        } catch (SqlParseException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("floating-point out of range"));
        }
        LiteralExpr under = (LiteralExpr) ((SelectStmt) parse("SELECT 1e-9999 FROM t"))
                .items().get(0).expr();
        assertEquals(LiteralExpr.Kind.DOUBLE, under.kind());
        assertEquals(0.0, under.doubleValue(), 0.0);
    }

    // #38：分页/长度/LIMIT 整数溢出归 PARSE_ERROR，不泄漏裸 NumberFormatException。
    @Test
    public void testBoundedIntOverflow() {
        try {
            Parser.parse("SELECT * FROM t PAGE 99999999999999999999 SIZE 10");
            fail("expected SqlParseException for page overflow");
        } catch (SqlParseException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("page out of range"));
        }
        try {
            Parser.parse("SELECT * FROM t LIMIT 99999999999999999999");
            fail("expected SqlParseException for limit overflow");
        } catch (SqlParseException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("limit out of range"));
        }
    }

    // ==================== 表达式优先级 ====================

    @Test
    public void testArithmeticPrecedence() {
        SelectStmt stmt = (SelectStmt) parse("SELECT a + b * c FROM t");
        BinaryExpr plus = (BinaryExpr) stmt.items().get(0).expr();
        assertEquals(TokenType.PLUS, plus.op());
        assertEquals("a", ((ColumnRefExpr) plus.left()).column());
        BinaryExpr mult = (BinaryExpr) plus.right();
        assertEquals(TokenType.STAR, mult.op());
        assertEquals("b", ((ColumnRefExpr) mult.left()).column());
        assertEquals("c", ((ColumnRefExpr) mult.right()).column());
    }

    @Test
    public void testParenthesizedExpr() {
        SelectStmt stmt = (SelectStmt) parse("SELECT (1 + 2) * 3 FROM t");
        BinaryExpr mult = (BinaryExpr) stmt.items().get(0).expr();
        assertEquals(TokenType.STAR, mult.op());
        BinaryExpr plus = (BinaryExpr) mult.left();
        assertEquals(TokenType.PLUS, plus.op());
        assertEquals(1L, ((LiteralExpr) plus.left()).longValue());
        assertEquals(2L, ((LiteralExpr) plus.right()).longValue());
        assertEquals(3L, ((LiteralExpr) mult.right()).longValue());
    }

    @Test
    public void testLogicalPrecedence() {
        SelectStmt stmt = (SelectStmt) parse("SELECT a FROM t WHERE a < b OR NOT c = 1");
        BinaryExpr or = (BinaryExpr) stmt.where();
        assertEquals(TokenType.OR, or.op());
        BinaryExpr lt = (BinaryExpr) or.left();
        assertEquals(TokenType.LT, lt.op());
        assertEquals("a", ((ColumnRefExpr) lt.left()).column());
        assertEquals("b", ((ColumnRefExpr) lt.right()).column());
        UnaryExpr not = (UnaryExpr) or.right();
        assertEquals(TokenType.NOT, not.op());
        BinaryExpr eq = (BinaryExpr) not.operand();
        assertEquals(TokenType.EQ, eq.op());
        assertEquals("c", ((ColumnRefExpr) eq.left()).column());
        assertEquals(1L, ((LiteralExpr) eq.right()).longValue());
    }

    @Test
    public void testUnaryMinus() {
        SelectStmt stmt = (SelectStmt) parse("SELECT -a FROM t");
        UnaryExpr minus = (UnaryExpr) stmt.items().get(0).expr();
        assertEquals(TokenType.MINUS, minus.op());
        assertEquals("a", ((ColumnRefExpr) minus.operand()).column());
    }

    // ==================== INSERT ====================

    @Test
    public void testInsert() {
        InsertStmt stmt = (InsertStmt) parse("INSERT INTO t (id, name) VALUES (1, 'a'), (2, 'b')");
        assertEquals("t", stmt.table());
        assertEquals(2, stmt.columns().size());
        assertEquals("id", stmt.columns().get(0));
        assertEquals("name", stmt.columns().get(1));
        assertEquals(2, stmt.rowCount());

        List<Expression> row0 = stmt.rows().get(0);
        assertEquals(1L, ((LiteralExpr) row0.get(0)).longValue());
        assertEquals("a", ((LiteralExpr) row0.get(1)).stringValue());

        List<Expression> row1 = stmt.rows().get(1);
        assertEquals(2L, ((LiteralExpr) row1.get(0)).longValue());
        assertEquals("b", ((LiteralExpr) row1.get(1)).stringValue());
    }

    @Test
    public void testInsertNoColumns() {
        InsertStmt stmt = (InsertStmt) parse("INSERT INTO t VALUES (1)");
        assertTrue(stmt.columns().isEmpty());
        assertEquals(1, stmt.rowCount());
    }

    @Test
    public void testInsertEmptyRow() {
        InsertStmt stmt = (InsertStmt) parse("INSERT INTO t VALUES ()");
        assertEquals(1, stmt.rowCount());
        assertTrue(stmt.rows().get(0).isEmpty());
    }

    // ==================== UPDATE ====================

    @Test
    public void testUpdate() {
        UpdateStmt stmt = (UpdateStmt) parse("UPDATE t SET name = 'x', age = age + 1 WHERE id = 1");
        assertEquals("t", stmt.table());
        List<UpdateStmt.Assignment> assignments = stmt.assignments();
        assertEquals(2, assignments.size());

        assertEquals("name", assignments.get(0).column());
        assertEquals("x", ((LiteralExpr) assignments.get(0).value()).stringValue());

        assertEquals("age", assignments.get(1).column());
        BinaryExpr plus = (BinaryExpr) assignments.get(1).value();
        assertEquals(TokenType.PLUS, plus.op());
        assertEquals("age", ((ColumnRefExpr) plus.left()).column());
        assertEquals(1L, ((LiteralExpr) plus.right()).longValue());

        assertNotNull(stmt.where());
    }

    // ==================== DELETE ====================

    @Test
    public void testDelete() {
        DeleteStmt stmt = (DeleteStmt) parse("DELETE FROM t WHERE id = 5");
        assertEquals("t", stmt.table());
        BinaryExpr eq = (BinaryExpr) stmt.where();
        assertEquals(TokenType.EQ, eq.op());
        assertEquals(5L, ((LiteralExpr) eq.right()).longValue());
    }

    @Test
    public void testDeleteNoWhere() {
        DeleteStmt stmt = (DeleteStmt) parse("DELETE FROM t");
        assertEquals("t", stmt.table());
        assertNull(stmt.where());
    }

    // ==================== CREATE TABLE ====================

    @Test
    public void testCreateTableColumnPk() {
        CreateTableStmt stmt = (CreateTableStmt) parse(
                "CREATE TABLE users (id BIGINT NOT NULL PRIMARY KEY, name VARCHAR(64))");
        assertEquals("users", stmt.table());
        assertEquals(2, stmt.columns().size());
        assertNull(stmt.tablePrimaryKey());

        CreateTableStmt.ColumnDef c0 = stmt.columns().get(0);
        assertEquals("id", c0.name());
        assertEquals(DataType.BIGINT, c0.type());
        assertNull(c0.length());
        assertTrue(c0.notNull());
        assertTrue(c0.primaryKey());

        CreateTableStmt.ColumnDef c1 = stmt.columns().get(1);
        assertEquals("name", c1.name());
        assertEquals(DataType.VARCHAR, c1.type());
        assertEquals(Integer.valueOf(64), c1.length());
        assertFalse(c1.notNull());
        assertFalse(c1.primaryKey());

        assertEquals("id", stmt.primaryKeyColumn());
    }

    @Test
    public void testCreateTableTableLevelPk() {
        CreateTableStmt stmt = (CreateTableStmt) parse("CREATE TABLE t (id INT, PRIMARY KEY (id))");
        assertEquals("id", stmt.tablePrimaryKey());
        assertEquals("id", stmt.primaryKeyColumn());
    }

    @Test
    public void testCreateTableAllTypes() {
        CreateTableStmt stmt = (CreateTableStmt) parse(
                "CREATE TABLE t (a INT, b BIGINT, c FLOAT, d DOUBLE, e VARCHAR(10), f VARBINARY(32))");
        DataType[] expected = {
                DataType.INT, DataType.BIGINT, DataType.FLOAT, DataType.DOUBLE,
                DataType.VARCHAR, DataType.VARBINARY
        };
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], stmt.columns().get(i).type());
        }
        assertEquals(Integer.valueOf(10), stmt.columns().get(4).length());
        assertEquals(Integer.valueOf(32), stmt.columns().get(5).length());
    }

    // ==================== toString / toStringTree ====================

    @Test
    public void testToStringAndTree() {
        Statement stmt = parse("SELECT id, name FROM t WHERE id = 1");
        String compact = stmt.toString();
        assertTrue(compact.contains("SELECT id, name FROM t WHERE"));
        String tree = stmt.toStringTree();
        assertTrue(tree.contains("SelectStmt"));
        assertTrue(tree.contains("ColumnRef id"));
    }

    // ==================== 错误定位 ====================

    private static void expectError(String sql, int line, int col) {
        try {
            Parser.parse(sql);
            fail("expected SqlParseException for: " + sql);
        } catch (SqlParseException e) {
            assertEquals("line for: " + sql, line, e.line());
            assertEquals("col for: " + sql, col, e.col());
            assertNotNull(e.getMessage());
        }
    }

    @Test
    public void testErrorMissingSelectExpr() {
        expectError("SELECT FROM t", 1, 8);
    }

    @Test
    public void testFromOptionalSinceP31() {
        // P31：FROM 可选（SELECT 1 无 FROM，递归 CTE 锚点/常量投影）；SELECT * WHERE t 语法合法
        SelectStmt stmt = (SelectStmt) parse("SELECT * WHERE t");
        assertTrue(stmt.tables().isEmpty());
        assertNotNull(stmt.where());
    }

    @Test
    public void testConstantProjection() {
        // P31：无 FROM 常量投影
        SelectStmt stmt = (SelectStmt) parse("SELECT 1 AS n");
        assertTrue(stmt.tables().isEmpty());
        assertEquals(1L, ((LiteralExpr) stmt.items().get(0).expr()).longValue());
    }

    @Test
    public void testBareIdentifierBecomesAlias() {
        // "a b" → a AS b；裸标识符被当作别名
        SelectStmt stmt = (SelectStmt) parse("SELECT a b FROM t");
        assertEquals("b", stmt.items().get(0).alias());
    }

    @Test
    public void testMissingFromAfterAliasConsumed() {
        // "a FORM t"：FORM 被当作裸别名消耗掉后 FROM 仍然缺失，报错定位在 t
        expectError("SELECT a FORM t", 1, 15);
    }

    @Test
    public void testErrorMissingValuesRow() {
        expectError("INSERT INTO t VALUES", 1, 21);
    }

    @Test
    public void testErrorUnclosedParen() {
        expectError("SELECT (1 + 2", 1, 14);
    }

    @Test
    public void testErrorUnknownColumnType() {
        expectError("CREATE TABLE t (x FOO)", 1, 19);
    }

    @Test
    public void testErrorMissingUpdateValue() {
        expectError("UPDATE t SET", 1, 13);
    }

    @Test
    public void testErrorWhereWithoutExpr() {
        expectError("SELECT a FROM t WHERE", 1, 22);
    }

    @Test
    public void testErrorPageWithoutSize() {
        // PAGE 必须搭配 SIZE：PAGE 2 后跟 EOF
        expectError("SELECT * FROM t PAGE 2", 1, 23);
    }

    @Test
    public void testErrorPageWithoutNumber() {
        // PAGE 后缺数字
        expectError("SELECT * FROM t PAGE", 1, 21);
    }

    @Test
    public void testErrorBackwardPaginationWithoutSize() {
        // PAGE -1 也必须搭配 SIZE
        expectError("SELECT * FROM t PAGE -1", 1, 24);
    }

    @Test
    public void testErrorPageMinusZero() {
        // -0 无意义，min=1 拒绝（定位在 0 处）
        expectError("SELECT * FROM t PAGE -0 SIZE 10", 1, 23);
    }

    @Test
    public void testErrorPageMinusWithoutNumber() {
        // PAGE - 后缺数字
        expectError("SELECT * FROM t PAGE -", 1, 23);
    }

    @Test
    public void testSelectPaginationToString() {
        SelectStmt stmt = (SelectStmt) parse("SELECT * FROM t PAGE 3 SIZE 4");
        assertEquals("SELECT * FROM t PAGE 3 SIZE 4", stmt.toString());
    }

    @Test
    public void testSelectBackwardPagination() {
        SelectStmt stmt = (SelectStmt) parse("SELECT * FROM t PAGE -1 SIZE 10");
        assertTrue(stmt.paginated());
        assertTrue(stmt.fromEnd());
        assertEquals(-1, stmt.page());
        assertEquals(Integer.valueOf(10), stmt.size());
        assertEquals("SELECT * FROM t PAGE -1 SIZE 10", stmt.toString());
    }

    @Test
    public void testSelectBackwardPaginationNth() {
        // PAGE -N = 倒数第 N 页
        SelectStmt stmt = (SelectStmt) parse("SELECT * FROM t PAGE -2 SIZE 10");
        assertTrue(stmt.fromEnd());
        assertEquals(-2, stmt.page());
        assertEquals(Integer.valueOf(10), stmt.size());
        assertEquals("SELECT * FROM t PAGE -2 SIZE 10", stmt.toString());

        SelectStmt stmt3 = (SelectStmt) parse("SELECT * FROM t PAGE -3 SIZE 5");
        assertTrue(stmt3.fromEnd());
        assertEquals(-3, stmt3.page());
        assertEquals(Integer.valueOf(5), stmt3.size());
    }

    /** #22：LIMIT/OFFSET 行偏移语义（offsetBased=true，非 PAGE/SIZE 页号分页）。 */
    @Test
    public void testSelectLimitOffset() {
        // LIMIT n：offset=0
        SelectStmt s1 = (SelectStmt) parse("SELECT * FROM t LIMIT 5");
        assertTrue(s1.offsetBased());
        assertEquals(Integer.valueOf(5), s1.size());
        assertEquals(Integer.valueOf(0), s1.offset());
        assertEquals("SELECT * FROM t LIMIT 5", s1.toString());

        // LIMIT n OFFSET m：m=行偏移
        SelectStmt s2 = (SelectStmt) parse("SELECT * FROM t LIMIT 5 OFFSET 10");
        assertTrue(s2.offsetBased());
        assertEquals(Integer.valueOf(5), s2.size());
        assertEquals(Integer.valueOf(10), s2.offset());
        assertEquals("SELECT * FROM t LIMIT 5 OFFSET 10", s2.toString());

        // MySQL LIMIT m, n：m=行偏移、n=页大小（toString 规范化为 LIMIT n OFFSET m）
        SelectStmt s3 = (SelectStmt) parse("SELECT * FROM t LIMIT 10, 5");
        assertTrue(s3.offsetBased());
        assertEquals(Integer.valueOf(5), s3.size());
        assertEquals(Integer.valueOf(10), s3.offset());
        assertEquals("SELECT * FROM t LIMIT 5 OFFSET 10", s3.toString());

        // OFFSET 0 省略不输出
        SelectStmt s4 = (SelectStmt) parse("SELECT * FROM t LIMIT 5 OFFSET 0");
        assertEquals("SELECT * FROM t LIMIT 5", s4.toString());
    }

    @Test
    public void testErrorTrailingGarbage() {
        // 注：FROM t garbage 是合法的表别名（garbage=别名）；真正的尾随垃圾须非标识符
        expectError("SELECT * FROM t 5", 1, 17);
    }

    // ==================== JOIN（P8） ====================

    @Test
    public void testSelectJoin() {
        SelectStmt stmt = (SelectStmt) parse("SELECT * FROM a JOIN b ON a.id = b.aid");
        assertEquals("a", stmt.table());
        assertEquals(1, stmt.tables().size());
        assertEquals(1, stmt.joins().size());
        SelectStmt.Join j = stmt.joins().get(0);
        assertEquals("b", j.table());
        assertNull(j.alias());
        assertTrue(j.on() instanceof BinaryExpr);
        BinaryExpr on = (BinaryExpr) j.on();
        assertEquals(TokenType.EQ, on.op());
        assertEquals("a", ((ColumnRefExpr) on.left()).table());
        assertEquals("id", ((ColumnRefExpr) on.left()).column());
        assertEquals("b", ((ColumnRefExpr) on.right()).table());
        assertEquals("aid", ((ColumnRefExpr) on.right()).column());
        assertTrue(stmt.isJoinQuery());
    }

    @Test
    public void testSelectInnerJoin() {
        SelectStmt stmt = (SelectStmt) parse("SELECT * FROM a INNER JOIN b ON a.id = b.id");
        assertEquals(1, stmt.joins().size());
        assertEquals("b", stmt.joins().get(0).table());
    }

    @Test
    public void testSelectCommaJoin() {
        SelectStmt stmt = (SelectStmt) parse("SELECT * FROM a, b");
        assertEquals(2, stmt.tables().size());
        assertEquals("a", stmt.tables().get(0).table());
        assertEquals("b", stmt.tables().get(1).table());
        assertTrue(stmt.joins().isEmpty());
        assertTrue(stmt.isJoinQuery());
    }

    @Test
    public void testSelectJoinAlias() {
        SelectStmt stmt = (SelectStmt) parse("SELECT * FROM a AS x JOIN b AS y ON x.id = y.id");
        assertEquals("x", stmt.tables().get(0).alias());
        assertEquals("y", stmt.joins().get(0).alias());
        BinaryExpr on = (BinaryExpr) stmt.joins().get(0).on();
        assertEquals("x", ((ColumnRefExpr) on.left()).table());
        assertEquals("y", ((ColumnRefExpr) on.right()).table());
    }

    @Test
    public void testSelectJoinOnToString() {
        SelectStmt stmt = (SelectStmt) parse("SELECT a.x FROM a JOIN b ON a.id = b.aid");
        assertEquals("SELECT a.x FROM a JOIN b ON (a.id = b.aid)", stmt.toString());
    }

    @Test
    public void testSelectJoinWhereAndOrder() {
        SelectStmt stmt = (SelectStmt) parse(
                "SELECT a.id FROM a JOIN b ON a.id = b.aid WHERE a.x > 1 ORDER BY a.id DESC");
        assertTrue(stmt.where() instanceof BinaryExpr);
        assertEquals(1, stmt.orderBy().size());
        assertTrue(stmt.orderBy().get(0).desc());
    }

    @Test
    public void testSelectCommaAliasToString() {
        SelectStmt stmt = (SelectStmt) parse("SELECT * FROM a AS x, b AS y");
        assertEquals("SELECT * FROM a AS x, b AS y", stmt.toString());
    }

    // ==================== 事务控制（P9） ====================

    @Test
    public void testTransactionStatements() {
        TransactionStmt b = (TransactionStmt) parse("BEGIN");
        assertEquals(TransactionStmt.Action.BEGIN, b.action());
        assertEquals("BEGIN", b.toString());

        TransactionStmt c = (TransactionStmt) parse("COMMIT");
        assertEquals(TransactionStmt.Action.COMMIT, c.action());
        assertEquals("COMMIT", c.toString());

        TransactionStmt r = (TransactionStmt) parse("ROLLBACK");
        assertEquals(TransactionStmt.Action.ROLLBACK, r.action());
        assertEquals("ROLLBACK", r.toString());

        // 小写与结尾分号
        assertEquals(TransactionStmt.Action.BEGIN, ((TransactionStmt) parse("begin;")).action());
        assertEquals(TransactionStmt.Action.COMMIT, ((TransactionStmt) parse("commit;")).action());
    }

    @Test
    public void testTransactionInvalid() {
        try {
            parse("BEGIN FOO");
            fail("BEGIN should not accept trailing tokens");
        } catch (SqlParseException expected) {
        }
    }

    // ==================== 序列（P23） ====================

    @Test
    public void testCreateSequence() {
        SequenceStmt stmt = (SequenceStmt) parse("CREATE SEQUENCE s");
        assertEquals(SequenceStmt.Action.CREATE, stmt.action());
        assertEquals("s", stmt.name());
        assertNull(stmt.start());
        assertNull(stmt.increment());
        assertNull(stmt.minValue());
        assertNull(stmt.maxValue());
        assertFalse(stmt.cycle());
    }

    @Test
    public void testCreateSequenceOptions() {
        SequenceStmt stmt = (SequenceStmt) parse(
                "CREATE SEQUENCE s START WITH 5 INCREMENT BY 2 MINVALUE 5 MAXVALUE 100 CYCLE");
        assertEquals(Long.valueOf(5), stmt.start());
        assertEquals(Long.valueOf(2), stmt.increment());
        assertEquals(Long.valueOf(5), stmt.minValue());
        assertEquals(Long.valueOf(100), stmt.maxValue());
        assertTrue(stmt.cycle());
    }

    @Test
    public void testDropSequence() {
        SequenceStmt stmt = (SequenceStmt) parse("DROP SEQUENCE s");
        assertEquals(SequenceStmt.Action.DROP, stmt.action());
        assertEquals("s", stmt.name());
        assertEquals("DROP SEQUENCE s", stmt.toString());
    }

    @Test
    public void testCreateSequenceToString() {
        SequenceStmt stmt = (SequenceStmt) parse(
                "CREATE SEQUENCE s START WITH 5 INCREMENT BY 2 MINVALUE 5 MAXVALUE 100 CYCLE");
        assertEquals("CREATE SEQUENCE s START WITH 5 INCREMENT BY 2 MINVALUE 5 MAXVALUE 100 CYCLE",
                stmt.toString());
    }

    @Test
    public void testNextValueForExpr() {
        SelectStmt stmt = (SelectStmt) parse("SELECT NEXT VALUE FOR s FROM t");
        NextValueForExpr nv = (NextValueForExpr) stmt.items().get(0).expr();
        assertEquals("s", nv.sequenceName());
        assertEquals("NEXT VALUE FOR s", nv.toString());
    }

    @Test
    public void testCreateTableAutoIncrement() {
        CreateTableStmt stmt = (CreateTableStmt) parse(
                "CREATE TABLE t (id BIGINT NOT NULL AUTO_INCREMENT, name VARCHAR(32), PRIMARY KEY (id))");
        assertTrue(stmt.columns().get(0).autoIncrement());
        assertFalse(stmt.columns().get(1).autoIncrement());
        assertEquals("CREATE TABLE t (id BIGINT NOT NULL AUTO_INCREMENT, name VARCHAR(32), PRIMARY KEY (id))",
                stmt.toString());
    }

    @Test
    public void testExplainStmt() {
        ExplainStmt stmt = (ExplainStmt) parse("EXPLAIN SELECT * FROM t WHERE id = 1");
        SelectStmt select = stmt.select();
        assertEquals("t", select.table());
        assertTrue(select.where() instanceof BinaryExpr);
        assertEquals("EXPLAIN SELECT * FROM t WHERE (id = 1)", stmt.toString());
    }

    // ==================== P21 存储过程 / 视图 / 触发器 ====================

    @Test
    public void testCreateProcedure() {
        ProcedureStmt stmt = (ProcedureStmt) parse(
                "CREATE PROCEDURE p(IN a INT, OUT b INT, INOUT c BIGINT) "
                        + "BEGIN DECLARE x INT DEFAULT 0; SET x = a + 1; END");
        assertEquals(ProcedureStmt.Kind.PROCEDURE, stmt.kind());
        assertEquals(ProcedureStmt.Action.CREATE, stmt.action());
        assertEquals("p", stmt.name());
        assertEquals(3, stmt.params().size());
        assertEquals(ProcedureStmt.Direction.IN, stmt.params().get(0).direction());
        assertEquals("a", stmt.params().get(0).name());
        assertEquals(DataType.INT, stmt.params().get(0).type());
        assertEquals(ProcedureStmt.Direction.OUT, stmt.params().get(1).direction());
        assertEquals(ProcedureStmt.Direction.INOUT, stmt.params().get(2).direction());
        assertNull(stmt.returnType());
        assertTrue(stmt.body() instanceof BlockStmt);
        BlockStmt block = (BlockStmt) stmt.body();
        assertEquals(2, block.statements().size());
        assertTrue(block.statements().get(0) instanceof DeclareStmt);
        assertTrue(block.statements().get(1) instanceof SetStmt);
    }

    @Test
    public void testCreateProcedureNoDirectionDefaultsIn() {
        ProcedureStmt stmt = (ProcedureStmt) parse("CREATE PROCEDURE p(x INT) BEGIN END");
        assertEquals(ProcedureStmt.Direction.IN, stmt.params().get(0).direction());
        assertTrue(stmt.body() instanceof BlockStmt);
    }

    @Test
    public void testCreateFunctionReturnExpr() {
        ProcedureStmt stmt = (ProcedureStmt) parse("CREATE FUNCTION f(x INT) RETURNS INT RETURN x + 1");
        assertEquals(ProcedureStmt.Kind.FUNCTION, stmt.kind());
        assertEquals(DataType.INT, stmt.returnType());
        assertTrue(stmt.body() instanceof ReturnStmt);
        assertEquals("CREATE FUNCTION f(IN x INT) RETURNS INT RETURN (x + 1)", stmt.toString());
    }

    @Test
    public void testCreateFunctionBlock() {
        ProcedureStmt stmt = (ProcedureStmt) parse(
                "CREATE FUNCTION f(x INT) RETURNS INT BEGIN "
                        + "IF x > 0 THEN RETURN 1; ELSE RETURN 0; END IF; END");
        assertTrue(stmt.body() instanceof BlockStmt);
        IfStmt ifStmt = (IfStmt) ((BlockStmt) stmt.body()).statements().get(0);
        assertEquals(1, ifStmt.branches().size());
        assertNotNull(ifStmt.elseBody());
        // 块内 RETURN 出现于 IF 分支体
        BlockStmt thenBody = (BlockStmt) ifStmt.branches().get(0).body();
        assertTrue(thenBody.statements().get(0) instanceof ReturnStmt);
    }

    @Test
    public void testDropProcedureFunction() {
        ProcedureStmt p = (ProcedureStmt) parse("DROP PROCEDURE p");
        assertEquals(ProcedureStmt.Action.DROP, p.action());
        assertEquals(ProcedureStmt.Kind.PROCEDURE, p.kind());
        assertEquals("DROP PROCEDURE p", p.toString());

        ProcedureStmt f = (ProcedureStmt) parse("DROP FUNCTION f");
        assertEquals(ProcedureStmt.Kind.FUNCTION, f.kind());
        assertEquals("DROP FUNCTION f", f.toString());
    }

    @Test
    public void testCallStmt() {
        CallStmt stmt = (CallStmt) parse("CALL p(1, x + 2)");
        assertEquals("p", stmt.name());
        assertEquals(2, stmt.args().size());
        assertEquals("CALL p(1, (x + 2))", stmt.toString());
    }

    @Test
    public void testIfElseifElse() {
        ProcedureStmt stmt = (ProcedureStmt) parse(
                "CREATE PROCEDURE p(IN x INT) BEGIN "
                        + "IF x < 0 THEN SET y = -1; "
                        + "ELSEIF x = 0 THEN SET y = 0; "
                        + "ELSE SET y = 1; END IF; END");
        BlockStmt block = (BlockStmt) stmt.body();
        IfStmt ifStmt = (IfStmt) block.statements().get(0);
        assertEquals(2, ifStmt.branches().size());
        assertNotNull(ifStmt.elseBody());
        // ELSEIF 分支与 ELSE 体各自是 BlockStmt
        assertTrue(ifStmt.branches().get(1).body() instanceof BlockStmt);
        assertTrue(ifStmt.elseBody() instanceof BlockStmt);
        // toString 重建后重新解析等价（持久化 round-trip）
        ProcedureStmt reparsed = (ProcedureStmt) parse(stmt.toString());
        assertEquals(2, ((IfStmt) ((BlockStmt) reparsed.body()).statements().get(0)).branches().size());
    }

    @Test
    public void testWhileStmt() {
        ProcedureStmt stmt = (ProcedureStmt) parse(
                "CREATE PROCEDURE p(IN n INT) BEGIN "
                        + "DECLARE i INT DEFAULT 0; "
                        + "WHILE i < n DO SET i = i + 1; END WHILE; END");
        BlockStmt block = (BlockStmt) stmt.body();
        WhileStmt whileStmt = (WhileStmt) block.statements().get(1);
        assertTrue(whileStmt.cond() instanceof BinaryExpr);
        assertTrue(whileStmt.body() instanceof BlockStmt);
    }

    @Test
    public void testSignalStmt() {
        ProcedureStmt stmt = (ProcedureStmt) parse(
                "CREATE PROCEDURE p() BEGIN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'err'; END");
        BlockStmt block = (BlockStmt) stmt.body();
        SignalStmt signal = (SignalStmt) block.statements().get(0);
        assertEquals("45000", signal.sqlstate());
        assertEquals("err", signal.message());
        assertEquals("SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'err'", signal.toString());
    }

    @Test
    public void testProcedureBodyNestedBlockAndDml() {
        ProcedureStmt stmt = (ProcedureStmt) parse(
                "CREATE PROCEDURE p() BEGIN BEGIN INSERT INTO t VALUES (1); END; UPDATE t SET a = 1; END");
        BlockStmt block = (BlockStmt) stmt.body();
        assertEquals(2, block.statements().size());
        assertTrue(block.statements().get(0) instanceof BlockStmt);
        assertTrue(block.statements().get(1) instanceof UpdateStmt);
        // 全量 round-trip：toString → 重解析，结构一致
        ProcedureStmt reparsed = (ProcedureStmt) parse(stmt.toString());
        assertEquals(2, ((BlockStmt) reparsed.body()).statements().size());
    }

    @Test
    public void testCreateView() {
        ViewStmt stmt = (ViewStmt) parse("CREATE VIEW v AS SELECT id FROM t WHERE id > 1");
        assertEquals(ViewStmt.Action.CREATE, stmt.action());
        assertEquals("v", stmt.name());
        assertFalse(stmt.materialized());
        assertNotNull(stmt.select());
    }

    @Test
    public void testCreateOrReplaceMaterializedView() {
        ViewStmt stmt = (ViewStmt) parse("CREATE OR REPLACE MATERIALIZED VIEW mv AS SELECT * FROM t");
        assertEquals(ViewStmt.Action.CREATE, stmt.action());
        assertTrue(stmt.replace());
        assertTrue(stmt.materialized());
    }

    @Test
    public void testDropRefreshView() {
        ViewStmt drop = (ViewStmt) parse("DROP VIEW v");
        assertEquals(ViewStmt.Action.DROP, drop.action());
        ViewStmt refresh = (ViewStmt) parse("REFRESH MATERIALIZED VIEW mv");
        assertEquals(ViewStmt.Action.REFRESH, refresh.action());
        assertEquals("mv", refresh.name());
    }

    @Test
    public void testCreateTrigger() {
        TriggerStmt stmt = (TriggerStmt) parse(
                "CREATE TRIGGER trg BEFORE INSERT ON t FOR EACH ROW BEGIN SET NEW.v = 1; END");
        assertEquals(TriggerStmt.Action.CREATE, stmt.action());
        assertEquals("trg", stmt.name());
        assertEquals(TriggerStmt.Timing.BEFORE, stmt.timing());
        assertEquals(TriggerStmt.Event.INSERT, stmt.event());
        assertEquals("t", stmt.table());
        assertTrue(stmt.body() instanceof BlockStmt);
    }

    @Test
    public void testCreateTriggerAfterDeleteSingleStatement() {
        TriggerStmt stmt = (TriggerStmt) parse(
                "CREATE TRIGGER trg AFTER DELETE ON t FOR EACH ROW INSERT INTO log VALUES (OLD.id)");
        assertEquals(TriggerStmt.Timing.AFTER, stmt.timing());
        assertEquals(TriggerStmt.Event.DELETE, stmt.event());
        assertTrue(stmt.body() instanceof InsertStmt);
    }

    @Test
    public void testDropTrigger() {
        TriggerStmt stmt = (TriggerStmt) parse("DROP TRIGGER trg");
        assertEquals(TriggerStmt.Action.DROP, stmt.action());
        assertEquals("trg", stmt.name());
        assertEquals("DROP TRIGGER trg", stmt.toString());
    }

    // ==================== CREATE/DROP DATABASE（P28 多库） ====================

    @Test
    public void testCreateDatabaseDefaultEngine() {
        // P33：DEFAULT 是关键字，DEFAULT ENGINE= 须正确解析（曾因 matchIdentifier 失败）
        DatabaseStmt stmt = (DatabaseStmt) parse("CREATE DATABASE d DEFAULT ENGINE=row_disk");
        assertEquals(DatabaseStmt.Action.CREATE, stmt.action());
        assertEquals("d", stmt.name());
        assertEquals("row_disk", stmt.defaultEngine());
        assertNull(stmt.mode());
        assertEquals("CREATE DATABASE d DEFAULT ENGINE=row_disk", stmt.toString());
    }

    @Test
    public void testCreateDatabaseEngineAndDbMode() {
        DatabaseStmt stmt = (DatabaseStmt) parse("CREATE DATABASE IF NOT EXISTS m ENGINE=row_mem DB_MODE mix");
        assertTrue(stmt.ifNotExists());
        assertEquals("m", stmt.name());
        assertEquals("row_mem", stmt.defaultEngine());
        assertEquals("mix", stmt.mode());
    }

    @Test
    public void testCreateDatabaseSchemaAliasAndDrop() {
        DatabaseStmt stmt = (DatabaseStmt) parse("CREATE SCHEMA s");
        assertEquals("s", stmt.name());
        assertNull(stmt.defaultEngine());
        stmt = (DatabaseStmt) parse("DROP DATABASE IF EXISTS s");
        assertEquals(DatabaseStmt.Action.DROP, stmt.action());
        assertTrue(stmt.ifExists());
    }

    // ==================== #37 F3: 表达式嵌套深度限制 ====================

    @Test
    public void testExpressionNestingDepthLimit() {
        // 大量嵌套括号：超限抛 SqlParseException 而非 StackOverflowError
        StringBuilder sb = new StringBuilder("SELECT ");
        for (int i = 0; i < 1000; i++) {
            sb.append('(');
        }
        sb.append('1');
        for (int i = 0; i < 1000; i++) {
            sb.append(')');
        }
        sb.append(" FROM t");
        try {
            Parser.parse(sb.toString());
            fail("expected SqlParseException for deeply nested parens");
        } catch (SqlParseException e) {
            assertTrue("expected nesting-too-deep message, got: " + e.getMessage(),
                    e.getMessage().contains("nesting too deep"));
        }
    }

    @Test
    public void testExpressionNestingDepthLimitStandalone() {
        // 独立表达式入口（RLS 策略谓词）同样受深度限制
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 1000; i++) {
            sb.append('(');
        }
        sb.append('1');
        for (int i = 0; i < 1000; i++) {
            sb.append(')');
        }
        try {
            Parser.parseExpression(sb.toString());
            fail("expected SqlParseException for deeply nested standalone parens");
        } catch (SqlParseException e) {
            assertTrue("expected nesting-too-deep message, got: " + e.getMessage(),
                    e.getMessage().contains("nesting too deep"));
        }
    }

    @Test
    public void testExpressionNestingDeepFunctionCalls() {
        // 深层嵌套函数调用同样受深度限制
        StringBuilder sb = new StringBuilder("SELECT ");
        for (int i = 0; i < 500; i++) {
            sb.append("ABS(");
        }
        sb.append('1');
        for (int i = 0; i < 500; i++) {
            sb.append(')');
        }
        sb.append(" FROM t");
        try {
            Parser.parse(sb.toString());
            fail("expected SqlParseException for deeply nested function calls");
        } catch (SqlParseException e) {
            assertTrue("expected nesting-too-deep message, got: " + e.getMessage(),
                    e.getMessage().contains("nesting too deep"));
        }
    }

    @Test
    public void testExpressionNestingWithinLimit() {
        // 正常深度不受影响（20 层嵌套括号 + 20 层函数调用）
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            sb.append('(');
        }
        sb.append('1');
        for (int i = 0; i < 20; i++) {
            sb.append(')');
        }
        SelectStmt stmt = (SelectStmt) parse("SELECT " + sb + " FROM t");
        assertEquals("t", stmt.table());
        assertNotNull(stmt.items().get(0).expr());
    }

    @Test
    public void testUnaryChainDepthGuard() {
        // #41：一元 +/- 链与 NOT 链自递归不经过 parseExpr，必须单独有深度守卫（防 StackOverflowError）
        StringBuilder minus = new StringBuilder("SELECT ");
        for (int i = 0; i < 300; i++) {
            minus.append('-');
        }
        minus.append("1 FROM t");
        try {
            Parser.parse(minus.toString());
            fail("expected SqlParseException for unary minus chain");
        } catch (SqlParseException e) {
            assertTrue("expected nesting-too-deep message, got: " + e.getMessage(),
                    e.getMessage().contains("nesting too deep"));
        }
        StringBuilder notChain = new StringBuilder("SELECT ");
        for (int i = 0; i < 300; i++) {
            notChain.append("NOT ");
        }
        notChain.append("TRUE FROM t");
        try {
            Parser.parse(notChain.toString());
            fail("expected SqlParseException for NOT chain");
        } catch (SqlParseException e) {
            assertTrue("expected nesting-too-deep message, got: " + e.getMessage(),
                    e.getMessage().contains("nesting too deep"));
        }
    }

    @Test
    public void testDashDashWithoutSpaceIsNotComment() {
        // #42：`--` 后随非空白不是注释，`SELECT 5--2` 解析为 `5 - (-2)`（非吞掉代码）
        SelectStmt stmt = (SelectStmt) parse("SELECT 5--2 FROM t");
        assertTrue(stmt.items().get(0).expr() instanceof BinaryExpr);
        BinaryExpr b = (BinaryExpr) stmt.items().get(0).expr();
        assertEquals(TokenType.MINUS, b.op());
    }
}
