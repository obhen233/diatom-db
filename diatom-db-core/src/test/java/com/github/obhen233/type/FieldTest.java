package com.github.obhen233.type;

import org.junit.Test;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class FieldTest {

    @Test
    public void testIntEncodeDecode() {
        Field f = Field.of(DataType.INT, 42);
        assertEquals(42, f.intValue());
        Field d = Field.decode(DataType.INT, f.encode());
        assertEquals(42, d.intValue());
    }

    @Test
    public void testLongEncodeDecode() {
        Field f = Field.of(DataType.BIGINT, Long.MAX_VALUE);
        Field d = Field.decode(DataType.BIGINT, f.encode());
        assertEquals(Long.MAX_VALUE, d.longValue());
    }

    @Test
    public void testFloatEncodeDecode() {
        Field f = Field.of(DataType.FLOAT, 3.5f);
        Field d = Field.decode(DataType.FLOAT, f.encode());
        assertEquals(3.5f, d.floatValue(), 1e-6f);
    }

    @Test
    public void testDoubleEncodeDecode() {
        Field f = Field.of(DataType.DOUBLE, 3.141592653589793);
        Field d = Field.decode(DataType.DOUBLE, f.encode());
        assertEquals(3.141592653589793, d.doubleValue(), 1e-12);
    }

    @Test
    public void testVarcharEncodeDecode() {
        Field f = Field.of(DataType.VARCHAR, "硅藻数据库 DiatomDB");
        Field d = Field.decode(DataType.VARCHAR, f.encode());
        assertEquals("硅藻数据库 DiatomDB", d.stringValue());
    }

    @Test
    public void testVarbinaryEncodeDecode() {
        byte[] raw = { 0, 1, -1, 100, 42 };
        Field f = Field.of(DataType.VARBINARY, raw);
        Field d = Field.decode(DataType.VARBINARY, f.encode());
        assertArrayEquals(raw, (byte[]) d.value());
    }

    @Test(expected = IllegalArgumentException.class)
    public void testTypeMismatchRejected() {
        Field.of(DataType.INT, "not an int");
    }

    @Test
    public void testFixedSizeMetadata() {
        assertTrue(DataType.INT.isVariableLength() == false);
        assertTrue(DataType.VARCHAR.isVariableLength());
        assertEquals(4, DataType.INT.fixedSize);
        assertEquals(8, DataType.BIGINT.fixedSize);
    }

    @Test
    public void testVarcharUtf8Bytes() {
        Field f = Field.of(DataType.VARCHAR, "中文");
        assertEquals(6, f.encode().length); // 每个汉字 3 字节 UTF-8
    }

    @Test
    public void testVarcharGbkRoundTrip() {
        Field f = Field.of(DataType.VARCHAR, "中文");
        byte[] gbk = f.encode(Charset.forName("GBK"));
        assertEquals(4, gbk.length); // 每个汉字 2 字节 GBK
        Field d = Field.decode(DataType.VARCHAR, gbk, Charset.forName("GBK"));
        assertEquals("中文", d.stringValue());
    }

    @Test
    public void testVarcharUtf16RoundTrip() {
        Field f = Field.of(DataType.VARCHAR, "硅藻 Diatom");
        byte[] utf16 = f.encode(StandardCharsets.UTF_16);
        Field d = Field.decode(DataType.VARCHAR, utf16, StandardCharsets.UTF_16);
        assertEquals("硅藻 Diatom", d.stringValue());
    }

    @Test(expected = IllegalArgumentException.class)
    public void testVarcharUnmappableRejected() {
        // ASCII 无法表示汉字：严格编码应抛异常，而不是静默替换为 '?'
        Field.of(DataType.VARCHAR, "中文").encode(StandardCharsets.US_ASCII);
    }

    @Test(expected = IllegalArgumentException.class)
    public void testVarcharMalformedBytesRejected() {
        // 非法的 UTF-8 字节序列：严格解码应抛异常
        Field.decode(DataType.VARCHAR, new byte[] { (byte) 0xFF, (byte) 0xFE, 0x00 }, StandardCharsets.UTF_8);
    }
}
