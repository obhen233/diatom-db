package com.github.obhen233.common;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

public class BufferHelperTest {

    @Test
    public void testBytesRoundTrip() {
        ByteBuffer buf = ByteBuffer.allocate(64);
        byte[] data = "hello diatom".getBytes(StandardCharsets.UTF_8);
        BufferHelper.putBytes(buf, data);
        buf.flip();
        assertArrayEquals(data, BufferHelper.getBytes(buf));
    }

    @Test
    public void testStringRoundTrip() {
        ByteBuffer buf = ByteBuffer.allocate(128);
        String s = "硅藻数据库 DiatomDB";
        BufferHelper.putString(buf, s);
        buf.flip();
        assertEquals(s, BufferHelper.getString(buf));
    }

    @Test
    public void testEmptyBytes() {
        ByteBuffer buf = ByteBuffer.allocate(8);
        BufferHelper.putBytes(buf, new byte[0]);
        buf.flip();
        assertArrayEquals(new byte[0], BufferHelper.getBytes(buf));
    }

    @Test
    public void testMixedSequence() {
        ByteBuffer buf = ByteBuffer.allocate(256);
        BufferHelper.putString(buf, "table");
        buf.putInt(123456);
        BufferHelper.putBytes(buf, new byte[] { 1, 2, 3 });
        buf.flip();

        assertEquals("table", BufferHelper.getString(buf));
        assertEquals(123456, buf.getInt());
        assertArrayEquals(new byte[] { 1, 2, 3 }, BufferHelper.getBytes(buf));
    }
}
