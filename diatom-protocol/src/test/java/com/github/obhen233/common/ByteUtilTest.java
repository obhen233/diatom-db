package com.github.obhen233.common;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ByteUtilTest {

    @Test
    public void testIntRoundTrip() {
        int[] values = { 0, 1, -1, Integer.MAX_VALUE, Integer.MIN_VALUE, 0x12345678 };
        for (int v : values) {
            byte[] b = ByteUtil.intToBytes(v);
            assertEquals(4, b.length);
            assertEquals(v, ByteUtil.bytesToInt(b, 0));
            assertEquals(v, ByteUtil.bytesToInt(b));
        }
    }

    @Test
    public void testLongRoundTrip() {
        long[] values = { 0L, 1L, -1L, Long.MAX_VALUE, Long.MIN_VALUE, 0x0123456789ABCDEFL };
        for (long v : values) {
            byte[] b = ByteUtil.longToBytes(v);
            assertEquals(8, b.length);
            assertEquals(v, ByteUtil.bytesToLong(b, 0));
            assertEquals(v, ByteUtil.bytesToLong(b));
        }
    }

    @Test
    public void testShortRoundTrip() {
        short[] values = { 0, 1, -1, Short.MAX_VALUE, Short.MIN_VALUE, (short) 0xBEEF };
        for (short v : values) {
            byte[] b = new byte[2];
            ByteUtil.writeShort(b, 0, v);
            assertEquals(v, ByteUtil.bytesToShort(b, 0));
        }
    }

    @Test
    public void testBooleanRoundTrip() {
        byte[] b = new byte[1];
        ByteUtil.writeBoolean(b, 0, true);
        assertTrue(ByteUtil.bytesToBoolean(b, 0));
        ByteUtil.writeBoolean(b, 0, false);
        assertFalse(ByteUtil.bytesToBoolean(b, 0));
    }

    @Test
    public void testLittleEndianLayout() {
        // 小端：int 0x01020304 -> [04, 03, 02, 01]
        byte[] b = ByteUtil.intToBytes(0x01020304);
        assertArrayEquals(new byte[] { 4, 3, 2, 1 }, b);
    }

    @Test
    public void testIntAtOffset() {
        byte[] buf = new byte[16];
        ByteUtil.writeInt(buf, 4, 42);
        ByteUtil.writeInt(buf, 12, -7);
        assertEquals(42, ByteUtil.bytesToInt(buf, 4));
        assertEquals(-7, ByteUtil.bytesToInt(buf, 12));
    }
}
