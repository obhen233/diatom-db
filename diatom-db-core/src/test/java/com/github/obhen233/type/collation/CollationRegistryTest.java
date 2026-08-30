package com.github.obhen233.type.collation;

import com.github.obhen233.storage.btree.KeyComparator;
import com.github.obhen233.type.CharsetCodec;
import org.junit.Test;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P14 排序规则注册表测试：名称解析（binary / _ci / MySQL 别名 / locale_*）、
 * binary 绑定列字符集、未知名称拒绝、_ci 与 locale 的 compare/equals/hashCode/charEquals。
 */
public class CollationRegistryTest {

    private static final Charset GBK = Charset.forName("GBK");

    // ==================== 解析 ====================

    @Test
    public void testResolveDefaultIsBinary() {
        Collation c = CollationRegistry.resolve(null);
        assertTrue(c.isBinary());
        assertEquals(CharsetCodec.DEFAULT_CHARSET, c.charset());
        assertEquals("binary", c.name());
    }

    @Test
    public void testResolveBinaryBindsColumnCharset() {
        Collation c = CollationRegistry.resolve("binary", GBK);
        assertTrue(c.isBinary());
        assertEquals(GBK, c.charset());
    }

    @Test
    public void testResolveCiAliases() {
        assertEquals("utf8_general_ci", CollationRegistry.resolve("utf8_general_ci").name());
        assertEquals("gbk_chinese_ci", CollationRegistry.resolve("gbk_chinese_ci").name());
        assertEquals("gb2312_chinese_ci", CollationRegistry.resolve("gb2312_chinese_ci").name());
        Collation gbk = CollationRegistry.resolve("gbk_chinese_ci");
        assertFalse(gbk.isBinary());
        assertEquals(GBK, gbk.charset());
    }

    @Test
    public void testResolveGenericCi() {
        Collation c = CollationRegistry.resolve("ascii_ci");
        assertFalse(c.isBinary());
        assertEquals("ascii_ci", c.name());
        assertEquals(StandardCharsets.US_ASCII, c.charset());
    }

    @Test
    public void testResolveLocale() {
        Collation c = CollationRegistry.resolve("locale_zh-CN");
        assertFalse(c.isBinary());
        assertEquals("locale_zh-CN", c.name());
        assertEquals(StandardCharsets.UTF_8, c.charset());
    }

    @Test
    public void testUnknownRejected() {
        try {
            CollationRegistry.resolve("nonsense_ci");
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // ok
        }
        assertFalse(CollationRegistry.isSupported("nonsense_ci"));
        assertFalse(CollationRegistry.isSupported("no_such_locale"));
        assertTrue(CollationRegistry.isSupported("binary"));
        assertTrue(CollationRegistry.isSupported("gbk_chinese_ci"));
        assertTrue(CollationRegistry.isSupported("utf8_ci"));
    }

    // ==================== binary（GBK）与字节序一致 ====================

    @Test
    public void testBinaryGbkMatchesByteOrder() {
        Collation c = CollationRegistry.resolve("binary", GBK);
        assertEquals(0, c.compare("中文", "中文"));
        assertTrue(c.charEquals('中', '中'));
        String s1 = "a中文";
        String s2 = "b中文";
        byte[] b1 = CharsetCodec.encode(s1, GBK);
        byte[] b2 = CharsetCodec.encode(s2, GBK);
        assertEquals(Integer.signum(KeyComparator.bytes().compare(b1, b2)),
                Integer.signum(c.compare(s1, s2)));
    }

    // ==================== _ci ====================

    @Test
    public void testCiCompareEqualsHashCharEquals() {
        Collation c = CollationRegistry.resolve("utf8_general_ci");
        assertEquals(0, c.compare("Alice", "alice"));
        assertTrue(c.compare("alice", "bob") < 0);
        assertTrue(c.equals("Alice", "alice"));
        assertFalse(c.equals("Alice", "Bob"));
        assertEquals(c.hashCode("Alice"), c.hashCode("alice"));
        assertTrue(c.charEquals('A', 'a'));
        assertTrue(c.charEquals('中', '中'));
        assertFalse(c.charEquals('a', 'b'));
    }

    // ==================== locale：equals ⇒ 同哈希 ====================

    @Test
    public void testLocaleHashConsistentWithEquals() {
        Collation c = Collations.locale(Locale.ROOT, StandardCharsets.UTF_8);
        for (String[] pair : new String[][]{{"abc", "abc"}, {"中文", "中文"}}) {
            assertTrue(c.equals(pair[0], pair[1]));
            assertEquals(c.hashCode(pair[0]), c.hashCode(pair[1]));
        }
        // 默认 tertiary 强度：大小写不同视为不等（哈希无须相等）
        assertFalse(c.equals("a", "A"));
        assertEquals(0, c.compare("a", "a"));
    }
}
