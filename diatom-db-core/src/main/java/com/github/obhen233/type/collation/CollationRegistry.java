package com.github.obhen233.type.collation;

import com.github.obhen233.type.CharsetCodec;

import java.nio.charset.Charset;
import java.util.Locale;

/**
 * 排序规则命名解析：把 SQL 层使用的 collation 名称解析为 {@link Collation} 实例。
 * <p>
 * 支持名称（大小写不敏感）：
 * <ul>
 *   <li>{@code binary}（默认，{@link #defaultName()}）：二进制排序，绑定列字符集
 *       （{@link #resolve(String, Charset)} 的 {@code columnCharset} 参数）；</li>
 *   <li>{@code &lt;cs&gt;_ci}：大小写不敏感（{@code utf8_ci} / {@code gbk_ci} / {@code ascii_ci}…），
 *       字符集从名称前缀解析；</li>
 *   <li>{@code utf8_general_ci} / {@code gbk_chinese_ci} / {@code gb2312_chinese_ci}：MySQL 兼容别名；</li>
 *   <li>{@code locale_&lt;tag&gt;}：区域排序（{@code Locale.forLanguageTag(tag)}）。</li>
 * </ul>
 * 未知名称抛 {@link IllegalArgumentException}；{@link #isSupported} 可先行探测。
 */
public final class CollationRegistry {

    private CollationRegistry() {
    }

    /** 默认排序规则名称（binary）。 */
    public static String defaultName() {
        return "binary";
    }

    /** 解析名称（null → 默认 binary，绑定默认字符集 UTF-8）。 */
    public static Collation resolve(String name) {
        return resolve(name, CharsetCodec.DEFAULT_CHARSET);
    }

    /** 解析名称；名称缺失或 {@code binary} 时绑定列字符集 {@code columnCharset}。 */
    public static Collation resolve(String name, Charset columnCharset) {
        if (name == null || name.trim().isEmpty()) {
            return Collations.binary(columnCharset);
        }
        String n = name.trim().toLowerCase(Locale.ROOT);
        if ("binary".equals(n)) {
            return Collations.binary(columnCharset);
        }
        if ("utf8_general_ci".equals(n)) {
            return Collations.caseInsensitive(CharsetCodec.DEFAULT_CHARSET);
        }
        if ("gbk_chinese_ci".equals(n)) {
            return Collations.caseInsensitive(CharsetCodec.resolve("GBK"));
        }
        if ("gb2312_chinese_ci".equals(n)) {
            return Collations.caseInsensitive(CharsetCodec.resolve("GB2312"));
        }
        if (n.startsWith("locale_")) {
            String tag = n.substring("locale_".length());
            return Collations.locale(Locale.forLanguageTag(tag), columnCharset);
        }
        if (n.endsWith("_ci")) {
            String csName = n.substring(0, n.length() - 3);
            if (CharsetCodec.isSupported(csName)) {
                return Collations.caseInsensitive(CharsetCodec.resolve(csName));
            }
        }
        throw new IllegalArgumentException("unknown collation: " + name);
    }

    /** 名称是否可解析（未知名称返回 false）。 */
    public static boolean isSupported(String name) {
        try {
            resolve(name);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
