package com.github.obhen233.type.collation;

import java.nio.charset.Charset;

/**
 * 排序规则（collation）：决定字符串比较 / 排序 / 相等语义的一组规则。
 * <p>
 * P14 三种实现：
 * <ul>
 *   <li>{@link BinaryCollation}（默认，名称 {@code binary}）：按列字符集编码后的无符号字节序比较，
 *       与 B+ 树默认键序（{@link com.github.obhen233.storage.btree.KeyComparator#bytes()}）一致；</li>
 *   <li>{@link CaseInsensitiveCollation}（{@code &lt;cs&gt;_ci} / {@code utf8_general_ci} /
 *       {@code gbk_chinese_ci}）：折叠大小写后比较 / 哈希 / 单字符相等；</li>
 *   <li>{@link LocaleCollation}（{@code locale_&lt;tag&gt;}）：按 {@link java.text.Collator} 的语言规则排序。</li>
 * </ul>
 * <p>
 * collation 绑定列字符集（{@link #charset()}）：binary 比较依赖字符集编码；{@code _ci} 与
 * locale 的比较本身与字符集无关，但保留绑定便于 {@link com.github.obhen233.type.collation.CollationKeys}
 * 把「字符串 collation」落到「字节键比较器」（解码字节所需）。
 * <p>
 * 相等语义约定：{@link #equals} 与 {@link #hashCode(String)} 一致（相等字符串哈希必相同），
 * 供 DISTINCT / 哈希连接 / 点查等以 collation 判定相等；{@link #compare} 为全序（ORDER BY / 树序）。
 */
public interface Collation {

    /** 规范名称（持久化到表 schema，可被 {@link CollationRegistry#resolve} 解析回同语义实例）。 */
    String name();

    /** 绑定的列字符集（对非 binary collation 主要用于字节解码与文档一致性）。 */
    Charset charset();

    /** 字符串比较（SQL 语义全序）；null 操作数由调用方先行处理。 */
    int compare(String a, String b);

    /** 字符串相等（collation 语义）。 */
    boolean equals(String a, String b);

    /** 字符串哈希（与 {@link #equals} 一致）。 */
    int hashCode(String s);

    /** 单字符相等（LIKE 字面字符匹配用）。 */
    boolean charEquals(char a, char b);

    /** 是否二进制排序规则（false = 存在折叠/语言规则，须经 compare/equals 判断）。 */
    boolean isBinary();
}
