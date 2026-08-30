package com.github.obhen233.type.collation;

import com.github.obhen233.type.CharsetCodec;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link Collation} 静态工厂 + 缓存：同（种类, 字符集）复用同一实例，避免重复建对象。
 * <p>
 * 入口：
 * <ul>
 *   <li>{@link #binary(Charset)}：二进制排序（默认，null 字符集 → UTF-8）；</li>
 *   <li>{@link #caseInsensitive(Charset)}：大小写不敏感（名称取规范别名，见 {@link #ciName}）；</li>
 *   <li>{@link #locale(Locale, Charset)}：区域排序。</li>
 * </ul>
 */
public final class Collations {

    private static final ConcurrentHashMap<String, Collation> CACHE = new ConcurrentHashMap<>();

    private Collations() {
    }

    /** 二进制排序规则，绑定列字符集（null → UTF-8）。 */
    public static Collation binary(Charset charset) {
        Charset cs = charset == null ? CharsetCodec.DEFAULT_CHARSET : charset;
        return CACHE.computeIfAbsent("b/" + cs.name(), k -> new BinaryCollation(cs));
    }

    /** 大小写不敏感排序规则（{@code &lt;cs&gt;_ci}），绑定列字符集（null → UTF-8）。 */
    public static Collation caseInsensitive(Charset charset) {
        Charset cs = charset == null ? CharsetCodec.DEFAULT_CHARSET : charset;
        return CACHE.computeIfAbsent("ci/" + cs.name(), k -> new CaseInsensitiveCollation(cs, ciName(cs)));
    }

    /** 区域排序规则（{@code locale_&lt;tag&gt;}），绑定列字符集（null → UTF-8）。 */
    public static Collation locale(Locale locale, Charset charset) {
        Locale loc = locale == null ? Locale.ROOT : locale;
        Charset cs = charset == null ? CharsetCodec.DEFAULT_CHARSET : charset;
        return CACHE.computeIfAbsent("l/" + loc.toLanguageTag() + "/" + cs.name(),
                k -> new LocaleCollation(loc, cs));
    }

    /**
     * 大小写不敏感排序规则规范名：UTF-8 → {@code utf8_general_ci}、GBK → {@code gbk_chinese_ci}、
     * GB2312 → {@code gb2312_chinese_ci}，其余 → {@code <规范名小写>_ci}。
     * 名称须能被 {@link CollationRegistry#resolve} 解析回同语义实例。
     */
    static String ciName(Charset cs) {
        String n = cs.name();
        if (StandardCharsets.UTF_8.name().equals(n)) {
            return "utf8_general_ci";
        }
        if (StandardCharsets.US_ASCII.name().equals(n)) {
            // JDK 规范名为 US-ASCII，SQL 名用 ascii（与 _ci 后缀组成 ascii_ci）
            return "ascii_ci";
        }
        if (Charset.forName("GBK").name().equals(n)) {
            return "gbk_chinese_ci";
        }
        if (Charset.forName("GB2312").name().equals(n)) {
            return "gb2312_chinese_ci";
        }
        return n.toLowerCase(Locale.ROOT) + "_ci";
    }
}
