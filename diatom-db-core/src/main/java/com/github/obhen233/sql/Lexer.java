package com.github.obhen233.sql;

import com.github.obhen233.sql.dialect.Dialect;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 手写词法分析器：把 SQL 文本切成 {@link Token} 序列（含结尾 EOF）。
 * <p>
 * 设计（对齐 P7 计划）：
 * <ul>
 *   <li>全部 char[] 手工扫描，无正则；行号/列号随前进更新，供错误定位；</li>
 *   <li>标识符（含反引号引用保留字）与关键字用 {@link TokenType#keyword} 常量表识别；</li>
 *   <li>数字手写扫描（整数 / 小数 / 指数，如 "123"、"1.5"、".5"、"2e3"），交由
 *       {@code LiteralExpr.number} 决定 INT/DOUBLE 种类；</li>
 *   <li>字符串单引号 + {@code ''} 转义；注释支持 {@code --}（行）与 {@code /* *&#47;}（块）。</li>
 *   <li>P21 方言微调：postgres 方言下 {@code ||} 切为 CONCAT（字符串拼接）、{@code ::} 切为
 *       COLONCOLON（类型强转）；其他方言按单字符非法字符报错。</li>
 * </ul>
 */
public final class Lexer {

    private final String src;
    private final Dialect dialect; // P21 方言（|| / :: 词法微调）
    private int pos;
    private int line = 1;
    private int col = 1;

    public Lexer(String sql) {
        this(sql, Dialect.DIATOM);
    }

    public Lexer(String sql, Dialect dialect) {
        this.src = sql == null ? "" : sql;
        this.dialect = dialect == null ? Dialect.DIATOM : dialect;
    }

    /** 分词：返回全部 token（含结尾 EOF）。 */
    public List<Token> tokenize() {
        List<Token> out = new ArrayList<>();
        Token t;
        do {
            t = nextToken();
            out.add(t);
        } while (t.type() != TokenType.EOF);
        return out;
    }

    /** 流式取下一个 token（越界返回 EOF；非法字符抛 {@link SqlParseException}）。 */
    public Token nextToken() {
        skipWhitespaceAndComments();
        if (pos >= src.length()) {
            return new Token(TokenType.EOF, "", line, col);
        }
        int sl = line, sc = col;
        char c = peek();

        if (c == '`') {
            return quotedIdentifier(sl, sc);
        }
        if (isIdentStart(c)) {
            return identifier(sl, sc);
        }
        if (isDigit(c) || (c == '.' && isDigit(peek(1)))) {
            return number(sl, sc);
        }
        if (c == '\'') {
            return stringLiteral(sl, sc);
        }

        // 两字符运算符（先于单字符判断）
        if (pos + 1 < src.length()) {
            String two = src.substring(pos, pos + 2);
            switch (two) {
                case "<>":
                case "!=":
                    advance(2);
                    return new Token(TokenType.NEQ, two, sl, sc);
                case "<=":
                    advance(2);
                    return new Token(TokenType.LE, two, sl, sc);
                case ">=":
                    advance(2);
                    return new Token(TokenType.GE, two, sl, sc);
                case "||":
                    if (dialect == Dialect.POSTGRES) {
                        advance(2);
                        return new Token(TokenType.CONCAT, two, sl, sc);
                    }
                    break;
                case "::":
                    if (dialect == Dialect.POSTGRES) {
                        advance(2);
                        return new Token(TokenType.COLONCOLON, two, sl, sc);
                    }
                    break;
                default:
                    break;
            }
        }

        advance();
        switch (c) {
            case '(': return new Token(TokenType.LPAREN, "(", sl, sc);
            case ')': return new Token(TokenType.RPAREN, ")", sl, sc);
            case ',': return new Token(TokenType.COMMA, ",", sl, sc);
            case ';': return new Token(TokenType.SEMICOLON, ";", sl, sc);
            case '.': return new Token(TokenType.DOT, ".", sl, sc);
            case '*': return new Token(TokenType.STAR, "*", sl, sc);
            case '=': return new Token(TokenType.EQ, "=", sl, sc);
            case '<': return new Token(TokenType.LT, "<", sl, sc);
            case '>': return new Token(TokenType.GT, ">", sl, sc);
            case '+': return new Token(TokenType.PLUS, "+", sl, sc);
            case '-': return new Token(TokenType.MINUS, "-", sl, sc);
            case '/': return new Token(TokenType.SLASH, "/", sl, sc);
            case '@': return new Token(TokenType.AT, "@", sl, sc); // P28 'user'@'host'
            default:
                throw new SqlParseException("unexpected character '" + c + "'", sl, sc);
        }
    }

    // ==================== 扫描器 ====================

    /** 标识符 / 关键字：{@code [A-Za-z_][A-Za-z0-9_]*}，大写查关键字表。 */
    private Token identifier(int sl, int sc) {
        StringBuilder sb = new StringBuilder();
        while (pos < src.length() && isIdentPart(peek())) {
            sb.append(peek());
            advance();
        }
        String text = sb.toString();
        TokenType kw = TokenType.keyword(text.toUpperCase(Locale.ROOT));
        return new Token(kw == null ? TokenType.IDENTIFIER : kw, text, sl, sc);
    }

    /** 反引号标识符：{@code `name`}，{@code ``} 转义字面反引号。 */
    private Token quotedIdentifier(int sl, int sc) {
        advance(); // 开反引号
        StringBuilder sb = new StringBuilder();
        while (pos < src.length()) {
            char c = peek();
            if (c == '`') {
                advance();
                if (pos < src.length() && peek() == '`') { // `` → 字面反引号
                    sb.append('`');
                    advance();
                    continue;
                }
                return new Token(TokenType.IDENTIFIER, sb.toString(), sl, sc);
            }
            if (c == '\n') {
                throw new SqlParseException("unterminated quoted identifier", sl, sc);
            }
            sb.append(c);
            advance();
        }
        throw new SqlParseException("unterminated quoted identifier", sl, sc);
    }

    /** 数值：整数 / 小数（前导点、尾随点可选）/ 指数。 */
    private Token number(int sl, int sc) {
        StringBuilder sb = new StringBuilder();
        if (peek() == '.') {
            sb.append('.');
            advance();
        }
        while (pos < src.length() && isDigit(peek())) {
            sb.append(peek());
            advance();
        }
        if (pos < src.length() && peek() == '.') {
            sb.append('.');
            advance();
            while (pos < src.length() && isDigit(peek())) {
                sb.append(peek());
                advance();
            }
        }
        if (pos < src.length() && (peek() == 'e' || peek() == 'E')) {
            sb.append(peek());
            advance();
            if (pos < src.length() && (peek() == '+' || peek() == '-')) {
                sb.append(peek());
                advance();
            }
            while (pos < src.length() && isDigit(peek())) {
                sb.append(peek());
                advance();
            }
        }
        return new Token(TokenType.NUMBER, sb.toString(), sl, sc);
    }

    /** 字符串：单引号，{@code ''} 转义为字面单引号；禁止跨行。 */
    private Token stringLiteral(int sl, int sc) {
        advance(); // 开引号
        StringBuilder sb = new StringBuilder();
        while (pos < src.length()) {
            char c = peek();
            if (c == '\'') {
                advance();
                if (pos < src.length() && peek() == '\'') { // '' → 字面单引号
                    sb.append('\'');
                    advance();
                    continue;
                }
                return new Token(TokenType.STRING, sb.toString(), sl, sc);
            }
            if (c == '\n') {
                throw new SqlParseException("unterminated string literal", sl, sc);
            }
            sb.append(c);
            advance();
        }
        throw new SqlParseException("unterminated string literal", sl, sc);
    }

    /** 跳过空白与注释：{@code --}（行）、{@code /* ... *&#47;}（块）。 */
    private void skipWhitespaceAndComments() {
        while (pos < src.length()) {
            char c = peek();
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                advance();
            } else if (c == '-' && peek(1) == '-' && commentFollow(peek(2))) {
                while (pos < src.length() && peek() != '\n') {
                    advance();
                }
            } else if (c == '/' && peek(1) == '*') {
                int cl = line;
                int cc = col;
                advance(2);
                while (pos < src.length() && !(peek() == '*' && peek(1) == '/')) {
                    advance();
                }
                if (pos >= src.length()) {
                    // #24/#38：未闭合块注释扫到 EOF 是解析错误（旧代码静默吞掉），带注释起始行列号
                    throw new SqlParseException("unterminated block comment", cl, cc);
                }
                advance(2); // 闭合注释
            } else {
                break;
            }
        }
    }

    // ==================== 基础工具 ====================

    /** SQL 标准：{@code --} 后随空白/控制符（含 EOF 的 '\0'）才视为行注释（{@code SELECT 5--2} 是两个 MINUS）。 */
    private static boolean commentFollow(char c) {
        return c <= ' ';
    }

    private char peek() {
        return pos < src.length() ? src.charAt(pos) : '\0';
    }

    private char peek(int ahead) {
        return pos + ahead < src.length() ? src.charAt(pos + ahead) : '\0';
    }

    /** 前进 1 字符，维护行/列号。 */
    private void advance() {
        if (pos >= src.length()) {
            return;
        }
        if (src.charAt(pos) == '\n') {
            line++;
            col = 1;
        } else {
            col++;
        }
        pos++;
    }

    private void advance(int n) {
        for (int i = 0; i < n; i++) {
            advance();
        }
    }

    private static boolean isIdentStart(char c) {
        return c == '_' || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static boolean isIdentPart(char c) {
        return isIdentStart(c) || isDigit(c);
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }
}
