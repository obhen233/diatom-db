package com.github.obhen233.type.collation;

import java.nio.charset.Charset;
import java.util.Locale;

/**
 * 大小写不敏感排序规则（{@code &lt;cs&gt;_ci} / {@code utf8_general_ci} / {@code gbk_chinese_ci}）：
 * 把字符串折叠为统一大小写（{@link Locale#ROOT} 大写折叠）后比较 / 哈希。
 * <p>
 * LIKE 单字符匹配（{@link #charEquals}）按折叠后的单字符相等判定（大小写不敏感通配匹配）。
 */
public final class CaseInsensitiveCollation implements Collation {

    private final Charset charset;
    private final String name;

    CaseInsensitiveCollation(Charset charset, String name) {
        this.charset = charset;
        this.name = name;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public Charset charset() {
        return charset;
    }

    @Override
    public int compare(String a, String b) {
        return fold(a).compareTo(fold(b));
    }

    @Override
    public boolean equals(String a, String b) {
        return fold(a).equals(fold(b));
    }

    @Override
    public int hashCode(String s) {
        return fold(s).hashCode();
    }

    @Override
    public boolean charEquals(char a, char b) {
        return foldChar(a) == foldChar(b);
    }

    @Override
    public boolean isBinary() {
        return false;
    }

    /** 折叠：大写（Locale.ROOT）后字典序比较。 */
    private static String fold(String s) {
        return s.toUpperCase(Locale.ROOT);
    }

    private static char foldChar(char c) {
        return Character.toUpperCase(c);
    }

    @Override
    public String toString() {
        return name;
    }
}
