package com.github.obhen233.sql;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P7 词法分析器单测：关键字大小写、标识符（含反引号引用）、数字（整数/小数/指数）、
 * 字符串（'' 转义）、双字符运算符、注释跳过、行列号定位、异常。
 */
public class LexerTest {

    private static List<Token> tokens(String sql) {
        return new Lexer(sql).tokenize();
    }

    private static Token first(String sql) {
        return tokens(sql).get(0);
    }

    // ==================== 关键字 ====================

    @Test
    public void testKeywordsCaseInsensitive() {
        assertEquals(TokenType.SELECT, first("select").type());
        assertEquals(TokenType.SELECT, first("SELECT").type());
        assertEquals(TokenType.SELECT, first("SeLeCt").type());
        assertEquals(TokenType.FROM, first("from").type());
        assertEquals(TokenType.WHERE, first("where").type());
        assertEquals(TokenType.AND, first("and").type());
        assertEquals(TokenType.OR, first("or").type());
        assertEquals(TokenType.NOT, first("not").type());
        assertEquals(TokenType.INSERT, first("insert").type());
        assertEquals(TokenType.INTO, first("into").type());
        assertEquals(TokenType.VALUES, first("values").type());
        assertEquals(TokenType.UPDATE, first("update").type());
        assertEquals(TokenType.SET, first("set").type());
        assertEquals(TokenType.DELETE, first("delete").type());
        assertEquals(TokenType.CREATE, first("create").type());
        assertEquals(TokenType.TABLE, first("table").type());
        assertEquals(TokenType.PRIMARY, first("primary").type());
        assertEquals(TokenType.KEY, first("key").type());
        assertEquals(TokenType.DISTINCT, first("distinct").type());
        assertEquals(TokenType.AS, first("as").type());
        assertEquals(TokenType.ORDER, first("order").type());
        assertEquals(TokenType.BY, first("by").type());
        assertEquals(TokenType.ASC, first("asc").type());
        assertEquals(TokenType.DESC, first("desc").type());
        assertEquals(TokenType.PAGE, first("page").type());
        assertEquals(TokenType.SIZE, first("size").type());
        assertEquals(TokenType.TRUE, first("true").type());
        assertEquals(TokenType.FALSE, first("false").type());
        assertEquals(TokenType.NULL, first("null").type());
        assertEquals(TokenType.INT, first("int").type());
        assertEquals(TokenType.BIGINT, first("bigint").type());
        assertEquals(TokenType.FLOAT, first("float").type());
        assertEquals(TokenType.DOUBLE, first("double").type());
        assertEquals(TokenType.VARCHAR, first("varchar").type());
        assertEquals(TokenType.VARBINARY, first("varbinary").type());
    }

    @Test
    public void testKeywordTextPreservesSpelling() {
        Token t = first("SeLeCt");
        assertEquals(TokenType.SELECT, t.type());
        assertEquals("SeLeCt", t.text());
    }

    // ==================== 标识符 ====================

    @Test
    public void testIdentifiers() {
        List<Token> ts = tokens("a _x foo9");
        assertEquals(TokenType.IDENTIFIER, ts.get(0).type());
        assertEquals("a", ts.get(0).text());
        assertEquals(TokenType.IDENTIFIER, ts.get(1).type());
        assertEquals("_x", ts.get(1).text());
        assertEquals(TokenType.IDENTIFIER, ts.get(2).type());
        assertEquals("foo9", ts.get(2).text());
        assertEquals(TokenType.EOF, ts.get(3).type());
    }

    @Test
    public void testBacktickQuotedReservedWord() {
        Token t = first("`order`");
        assertEquals(TokenType.IDENTIFIER, t.type());
        assertEquals("order", t.text());
    }

    @Test
    public void testBacktickEscapedTick() {
        Token t = first("`a``b`");
        assertEquals(TokenType.IDENTIFIER, t.type());
        assertEquals("a`b", t.text());
    }

    // ==================== 数字 ====================

    @Test
    public void testNumbers() {
        List<Token> ts = tokens("123 1.5 .5 2e3 1.5E-2");
        String[] expected = {"123", "1.5", ".5", "2e3", "1.5E-2"};
        for (int i = 0; i < expected.length; i++) {
            assertEquals(TokenType.NUMBER, ts.get(i).type());
            assertEquals(expected[i], ts.get(i).text());
        }
    }

    // ==================== 字符串 ====================

    @Test
    public void testStrings() {
        List<Token> ts = tokens("'hello' 'it''s' ''");
        assertEquals(TokenType.STRING, ts.get(0).type());
        assertEquals("hello", ts.get(0).text());
        assertEquals("it's", ts.get(1).text());
        assertEquals("", ts.get(2).text());
    }

    // ==================== 运算符 / 标点 ====================

    @Test
    public void testTwoCharOperators() {
        assertEquals(TokenType.NEQ, first("<>").type());
        assertEquals("<>", first("<>").text());
        assertEquals(TokenType.NEQ, first("!=").type());
        assertEquals("!=", first("!=").text());
        assertEquals(TokenType.LE, first("<=").type());
        assertEquals("<=", first("<=").text());
        assertEquals(TokenType.GE, first(">=").type());
        assertEquals(">=", first(">=").text());
    }

    @Test
    public void testSingleCharTokens() {
        List<Token> ts = tokens("( ) , ; . * + - / < > =");
        TokenType[] expected = {
                TokenType.LPAREN, TokenType.RPAREN, TokenType.COMMA, TokenType.SEMICOLON,
                TokenType.DOT, TokenType.STAR, TokenType.PLUS, TokenType.MINUS, TokenType.SLASH,
                TokenType.LT, TokenType.GT, TokenType.EQ
        };
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], ts.get(i).type());
        }
        assertEquals(TokenType.EOF, ts.get(expected.length).type());
    }

    @Test
    public void testLtVsLe() {
        // 第二个 token 才是运算符
        assertEquals(TokenType.LT, tokens("a < b").get(1).type());
        // "<=" 双字符应整体识别，而不是拆成 '<' 与 '='
        List<Token> le = tokens("a <= b");
        assertEquals(4, le.size()); // a, LE, b, EOF
        assertEquals(TokenType.LE, le.get(1).type());
        assertEquals("<=", le.get(1).text());
    }

    // ==================== 注释 ====================

    @Test
    public void testLineAndBlockComments() {
        List<Token> ts = tokens("-- hi\nSELECT 1 /* x */\nFROM t");
        TokenType[] types = {TokenType.SELECT, TokenType.NUMBER, TokenType.FROM, TokenType.IDENTIFIER, TokenType.EOF};
        for (int i = 0; i < types.length; i++) {
            assertEquals("token " + i, types[i], ts.get(i).type());
        }
        // 位置：注释被正确跳过
        assertEquals(2, ts.get(0).line());
        assertEquals(1, ts.get(0).col());
        assertEquals(3, ts.get(2).line());
        assertEquals(1, ts.get(2).col());
        assertEquals(3, ts.get(3).line());
        assertEquals(6, ts.get(3).col());
    }

    @Test
    public void testDashDashRequiresFollowingWhitespace() {
        // #42：`--` 后随非空白不是注释（SQL 标准），`5--2` 拆成两个 MINUS
        List<Token> noSpace = tokens("SELECT 5--2");
        TokenType[] expected = {TokenType.SELECT, TokenType.NUMBER, TokenType.MINUS,
                TokenType.MINUS, TokenType.NUMBER, TokenType.EOF};
        for (int i = 0; i < expected.length; i++) {
            assertEquals("token " + i, expected[i], noSpace.get(i).type());
        }
        // `--` 后随空白/行尾仍为注释
        List<Token> withSpace = tokens("SELECT 1 -- hi\nFROM t");
        assertEquals(TokenType.SELECT, withSpace.get(0).type());
        assertEquals(TokenType.NUMBER, withSpace.get(1).type());
        assertEquals(TokenType.FROM, withSpace.get(2).type());
        // `--` 直达行尾（后随 EOF 的 '\0'）仍为注释
        List<Token> atEof = tokens("SELECT 1 --");
        assertEquals(3, atEof.size()); // SELECT, NUMBER, EOF
    }

    // ==================== 位置 ====================

    @Test
    public void testNewlinePositionTracking() {
        List<Token> ts = tokens("SELECT\n  id\nFROM t");
        assertEquals(1, ts.get(0).line());
        assertEquals(1, ts.get(0).col());
        assertEquals(2, ts.get(1).line());
        assertEquals(3, ts.get(1).col());
        assertEquals(3, ts.get(2).line());
        assertEquals(1, ts.get(2).col());
        assertEquals(3, ts.get(3).line());
        assertEquals(6, ts.get(3).col());
    }

    @Test
    public void testEofPosition() {
        List<Token> ts = tokens("abc");
        assertEquals(TokenType.IDENTIFIER, ts.get(0).type());
        assertEquals(TokenType.EOF, ts.get(1).type());
        assertEquals(1, ts.get(1).line());
        assertEquals(4, ts.get(1).col());
    }

    @Test
    public void testEmptyAndNullInput() {
        assertEquals(TokenType.EOF, tokens("").get(0).type());
        assertEquals(TokenType.EOF, tokens(null).get(0).type());
    }

    // ==================== 异常 ====================

    @Test
    public void testUnterminatedBlockComment() {
        try {
            tokens("SELECT 1 /* abc");
            fail("expected SqlParseException for unterminated block comment");
        } catch (SqlParseException e) {
            assertEquals(1, e.line());
            assertEquals(10, e.col());
            assertTrue(e.getMessage().contains("unterminated block comment"));
        }
        // 跨行未闭合：行号仍指向注释起始行
        try {
            tokens("/* line1\n line2");
            fail("expected SqlParseException for unterminated block comment");
        } catch (SqlParseException e) {
            assertEquals(1, e.line());
            assertEquals(1, e.col());
        }
    }

    @Test
    public void testUnterminatedString() {
        try {
            tokens("'abc");
            fail("expected SqlParseException");
        } catch (SqlParseException e) {
            assertEquals(1, e.line());
            assertEquals(1, e.col());
            assertTrue(e.getMessage().contains("unterminated string"));
        }
    }

    @Test
    public void testUnterminatedQuotedIdentifier() {
        try {
            tokens("`abc");
            fail("expected SqlParseException");
        } catch (SqlParseException e) {
            assertEquals(1, e.line());
            assertEquals(1, e.col());
        }
    }

    @Test
    public void testUnexpectedCharacter() {
        // P28 起 '@' 是合法 token（'user'@'host'）；改用一个仍非法的字符
        try {
            tokens("SELECT $x");
            fail("expected SqlParseException");
        } catch (SqlParseException e) {
            assertEquals(1, e.line());
            assertEquals(8, e.col());
            assertTrue(e.getMessage().contains("unexpected character '$'"));
        }
    }
}
