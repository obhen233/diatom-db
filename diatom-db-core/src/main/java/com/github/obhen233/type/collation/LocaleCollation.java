package com.github.obhen233.type.collation;

import java.nio.charset.Charset;
import java.text.CollationKey;
import java.text.Collator;
import java.util.Arrays;
import java.util.Locale;

/**
 * 区域排序规则（{@code locale_&lt;tag&gt;}）：按 {@link Collator} 的语言敏感规则比较 / 相等判定；
 * 哈希用 {@link CollationKey} 的字节哈希（保证 equals ⇒ 同哈希，供哈希连接 / DISTINCT 使用）。
 * <p>
 * 字符集仅作绑定保留（区域比较基于字符串，与编码无关）。
 */
public final class LocaleCollation implements Collation {

    private final Charset charset;
    private final String name;
    private final Collator collator;

    LocaleCollation(Locale locale, Charset charset) {
        this.charset = charset;
        this.name = "locale_" + locale.toLanguageTag();
        this.collator = Collator.getInstance(locale);
        this.collator.setDecomposition(Collator.NO_DECOMPOSITION);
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
        return collator.compare(a, b);
    }

    @Override
    public boolean equals(String a, String b) {
        return collator.compare(a, b) == 0;
    }

    @Override
    public int hashCode(String s) {
        CollationKey key = collator.getCollationKey(s);
        return Arrays.hashCode(key.toByteArray());
    }

    @Override
    public boolean charEquals(char a, char b) {
        return collator.compare(String.valueOf(a), String.valueOf(b)) == 0;
    }

    @Override
    public boolean isBinary() {
        return false;
    }

    @Override
    public String toString() {
        return name;
    }
}
