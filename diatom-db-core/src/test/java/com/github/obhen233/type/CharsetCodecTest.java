package com.github.obhen233.type;

import org.junit.Test;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class CharsetCodecTest {

    @Test
    public void testResolveCanonicalAndAlias() {
        assertEquals(StandardCharsets.UTF_8, CharsetCodec.resolve("utf-8"));
        assertEquals(StandardCharsets.UTF_8, CharsetCodec.resolve("UTF8"));
        assertEquals(Charset.forName("GBK"), CharsetCodec.resolve("gbk"));
        assertEquals(StandardCharsets.ISO_8859_1, CharsetCodec.resolve("latin1"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void testResolveUnknownRejected() {
        CharsetCodec.resolve("no-such-charset");
    }

    @Test(expected = IllegalArgumentException.class)
    public void testResolveUnsupportedRejected() {
        // UTF-32 在 JDK 中存在，但不在白名单内，应被拒绝
        CharsetCodec.resolve("UTF-32");
    }

    @Test
    public void testIsSupported() {
        assertTrue(CharsetCodec.isSupported("GBK"));
        assertTrue(CharsetCodec.isSupported("UTF-16"));
        assertFalse(CharsetCodec.isSupported("UTF-32"));
        assertFalse(CharsetCodec.isSupported(""));
        assertFalse(CharsetCodec.isSupported("no-such-charset"));
    }

    @Test
    public void testUtf8RoundTrip() {
        String s = "硅藻数据库 DiatomDB 中文测试";
        assertEquals(s, CharsetCodec.decode(CharsetCodec.encode(s, StandardCharsets.UTF_8), StandardCharsets.UTF_8));
        assertEquals(6, CharsetCodec.encode("中文", StandardCharsets.UTF_8).length); // 每汉字 3 字节
    }

    @Test
    public void testGbkRoundTrip() {
        String s = "硅藻数据库";
        byte[] gbk = CharsetCodec.encode(s, Charset.forName("GBK"));
        assertEquals(5 * 2, gbk.length); // GBK 每汉字 2 字节
        assertEquals(s, CharsetCodec.decode(gbk, Charset.forName("GBK")));
    }

    @Test
    public void testUtf16RoundTrip() {
        String s = "Diatom 硅藻";
        Charset cs = StandardCharsets.UTF_16;
        assertEquals(s, CharsetCodec.decode(CharsetCodec.encode(s, cs), cs));
    }

    @Test(expected = IllegalArgumentException.class)
    public void testEncodeUnmappableRejected() {
        CharsetCodec.encode("中文", StandardCharsets.US_ASCII);
    }

    @Test(expected = IllegalArgumentException.class)
    public void testDecodeMalformedRejected() {
        CharsetCodec.decode(new byte[] { (byte) 0xFF }, StandardCharsets.UTF_8);
    }

    @Test
    public void testEncodeReplaceUnmappable() {
        // REPLACE 模式：ASCII 列写汉字 -> '?'，而非抛异常
        byte[] out = CharsetCodec.encode("中文", StandardCharsets.US_ASCII, CharsetCodec.Mode.REPLACE);
        assertEquals("??", new String(out, StandardCharsets.US_ASCII));
    }

    @Test
    public void testDecodeReplaceMalformed() {
        // REPLACE 模式：非法 UTF-8 字节 -> U+FFFD，而非抛异常
        String s = CharsetCodec.decode(new byte[] { (byte) 0xFF }, StandardCharsets.UTF_8, CharsetCodec.Mode.REPLACE);
        assertEquals("\uFFFD", s);
    }

    @Test
    public void testDefaultIsStrict() {
        // 无 Mode 参数的默认行为与 STRICT 一致
        try {
            CharsetCodec.encode("中文", StandardCharsets.US_ASCII);
            throw new AssertionError("expected strict rejection");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }
}
