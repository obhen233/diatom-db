package com.github.obhen233.sql;

/**
 * 词法单元：类型 + 词法文本 + 位置（1 起始行/列）。
 * <p>
 * 文本语义随类型而定：IDENTIFIER/STRING 为规整后的内容（反引号/引号已去除），
 * NUMBER 为原始数字文本（如 "123"、"1.5"、"2e3"），关键字为原始拼写（可混合大小写）。
 */
public final class Token {

    private final TokenType type;
    private final String text;
    private final int line;
    private final int col;

    public Token(TokenType type, String text, int line, int col) {
        if (type == null) {
            throw new IllegalArgumentException("type must be non-null");
        }
        this.type = type;
        this.text = text == null ? "" : text;
        this.line = line;
        this.col = col;
    }

    public TokenType type() {
        return type;
    }

    public String text() {
        return text;
    }

    /** 1 起始行号。 */
    public int line() {
        return line;
    }

    /** 1 起始列号。 */
    public int col() {
        return col;
    }

    @Override
    public String toString() {
        return type + "(" + text + ")@" + line + ":" + col;
    }
}
