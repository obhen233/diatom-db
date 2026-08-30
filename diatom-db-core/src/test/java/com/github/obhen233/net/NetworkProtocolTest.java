package com.github.obhen233.net;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.net.client.NetClient;
import com.github.obhen233.net.protocol.FrameCodec;
import com.github.obhen233.net.protocol.ResultPacket;
import com.github.obhen233.net.protocol.WireCodec;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P10 线协议测试：WireCodec 编解码往返 + FrameCodec 拆包粘包。
 * <p>
 * 覆盖：查询（中英文）、OK/QUERY/ERROR 往返、全部值类型（null/Long/Double/String/
 * byte[]/Boolean）、空结果集、~1MB 大 payload（string 与含 0x00 的 varbinary）、
 * 帧解码分片喂入（半帧不提前出、完整帧拼接）。
 */
public class NetworkProtocolTest {

    // ==================== 查询 ====================

    @Test
    public void testQueryRoundtrip() {
        assertEquals("SELECT 1", WireCodec.decodeQuery(WireCodec.encodeQuery("SELECT 1")));
        String cn = "SELECT name FROM 用户 WHERE 备注 = '中文测试'";
        assertEquals(cn, WireCodec.decodeQuery(WireCodec.encodeQuery(cn)));
        // 空 SQL 也可往返
        assertEquals("", WireCodec.decodeQuery(WireCodec.encodeQuery("")));
    }

    @Test
    public void testQueryBytesLayout() {
        byte[] q = WireCodec.encodeQuery("AB");
        assertEquals("长度前缀=payload 长度(不含 4B 前缀)", 2, ByteUtil.bytesToInt(q, 0));
        assertEquals(6, q.length);
        assertEquals('A', q[4]);
        assertEquals('B', q[5]);
    }

    // ==================== 结果：OK ====================

    @Test
    public void testOkRoundtrip() {
        ResultPacket p = WireCodec.decodeResult(WireCodec.encodeResult(ResultPacket.ok(3, "INSERT INTO t: 3 row(s) affected")));
        assertEquals(ResultPacket.Kind.OK, p.kind());
        assertEquals(3, p.affectedRows());
        assertEquals("INSERT INTO t: 3 row(s) affected", p.message());
    }

    @Test
    public void testOkEmptyMessageRoundtrip() {
        ResultPacket p = WireCodec.decodeResult(WireCodec.encodeResult(ResultPacket.ok(0, "")));
        assertEquals(ResultPacket.Kind.OK, p.kind());
        assertEquals(0, p.affectedRows());
        assertEquals("", p.message());
    }

    // ==================== 结果：QUERY ====================

    @Test
    public void testQueryAllValueTypesRoundtrip() {
        List<String> columns = Arrays.asList("c1", "c2", "c3", "c4", "c5", "c6");
        List<String> types = Arrays.asList("BIGINT", "DOUBLE", "VARCHAR", "VARBINARY", "BOOLEAN", "");
        List<Object[]> rows = new ArrayList<>();
        rows.add(new Object[]{null, 1.5, "hello", new byte[]{0x00, 0x01, (byte) 0xFF}, true, "x"});
        rows.add(new Object[]{42L, -0.25, "世界", new byte[]{}, false, null});
        rows.add(new Object[]{Long.MAX_VALUE, Double.NaN, "", new byte[]{0x00}, true, "y"});

        ResultPacket p = WireCodec.decodeResult(WireCodec.encodeResult(ResultPacket.query(columns, types, rows)));
        assertEquals(ResultPacket.Kind.QUERY, p.kind());
        assertEquals(columns, p.columns());
        assertEquals(types, p.types());
        assertEquals(3, p.rows().size());

        Object[] r0 = p.rows().get(0);
        assertNull(r0[0]);
        assertEquals(1.5, r0[1]);
        assertEquals("hello", r0[2]);
        assertArrayEquals(new byte[]{0x00, 0x01, (byte) 0xFF}, (byte[]) r0[3]);
        assertEquals(true, r0[4]);
        assertEquals("x", r0[5]);

        Object[] r1 = p.rows().get(1);
        assertEquals(42L, r1[0]);
        assertEquals(-0.25, r1[1]);
        assertEquals("世界", r1[2]);
        assertArrayEquals(new byte[]{}, (byte[]) r1[3]);
        assertEquals(false, r1[4]);
        assertNull(r1[5]);

        Object[] r2 = p.rows().get(2);
        assertEquals(Long.MAX_VALUE, r2[0]);
        assertEquals(Double.NaN, r2[1]);
        assertEquals("", r2[2]);
        assertEquals(true, r2[4]);
    }

    @Test
    public void testQueryMultiRowMultiColumn() {
        List<String> columns = Arrays.asList("id", "name");
        List<String> types = Arrays.asList("BIGINT", "VARCHAR");
        List<Object[]> rows = new ArrayList<>();
        rows.add(new Object[]{1L, "Alice"});
        rows.add(new Object[]{2L, "Bob"});

        ResultPacket p = WireCodec.decodeResult(WireCodec.encodeResult(ResultPacket.query(columns, types, rows)));
        assertEquals(2, p.rows().size());
        assertArrayEquals(new Object[]{1L, "Alice"}, p.rows().get(0));
        assertArrayEquals(new Object[]{2L, "Bob"}, p.rows().get(1));
    }

    @Test
    public void testEmptyResultSet() {
        ResultPacket p = WireCodec.decodeResult(WireCodec.encodeResult(
                ResultPacket.query(Collections.singletonList("id"), Collections.singletonList("BIGINT"),
                        Collections.<Object[]>emptyList())));
        assertEquals(ResultPacket.Kind.QUERY, p.kind());
        assertEquals(1, p.columns().size());
        assertEquals(0, p.rows().size());
    }

    // ==================== 结果：ERROR ====================

    @Test
    public void testErrorRoundtrip() {
        ResultPacket p = WireCodec.decodeResult(WireCodec.encodeResult(ResultPacket.error(2, 7, "SQL error at line 2, col 7: unexpected token")));
        assertEquals(ResultPacket.Kind.ERROR, p.kind());
        assertEquals(2, p.errorLine());
        assertEquals(7, p.errorCol());
        assertEquals("SQL error at line 2, col 7: unexpected token", p.errorMessage());
    }

    // ==================== 大 payload ====================

    @Test
    public void testLargePayloadRoundtrip() {
        // ~1MB string（多字节 UTF-8 与 ASCII 混合）
        StringBuilder sb = new StringBuilder();
        Random rnd = new Random(42);
        for (int i = 0; i < 400_000; i++) {
            sb.append((char) ('a' + rnd.nextInt(26)));
        }
        String big = sb.toString();
        ResultPacket p = WireCodec.decodeResult(WireCodec.encodeResult(ResultPacket.query(
                Collections.singletonList("v"), Collections.singletonList("VARCHAR"),
                Collections.singletonList(new Object[]{big}))));
        assertEquals(big, p.rows().get(0)[0]);

        // ~1MB varbinary 含 0x00
        byte[] blob = new byte[1_000_000];
        for (int i = 0; i < blob.length; i++) {
            blob[i] = (byte) (i & 0xFF);
        }
        ResultPacket pb = WireCodec.decodeResult(WireCodec.encodeResult(ResultPacket.query(
                Collections.singletonList("b"), Collections.singletonList("VARBINARY"),
                Collections.singletonList(new Object[]{blob}))));
        assertArrayEquals(blob, (byte[]) pb.rows().get(0)[0]);
    }

    // ==================== 帧解码（拆包粘包） ====================

    /** 分片喂入帧字节：半帧不提前输出，完整帧才出。 */
    @Test
    public void testFrameDecodeSplitting() {
        byte[] query = WireCodec.encodeQuery("SELECT 'hello'");
        byte[] frame = new byte[4 + query.length];
        ByteUtil.writeInt(frame, 0, query.length);
        System.arraycopy(query, 0, frame, 4, query.length);

        EmbeddedChannel ch = new EmbeddedChannel(FrameCodec.inboundDecoder());
        // 逐字节喂入前半帧 → 不应输出任何完整帧
        for (int i = 0; i < frame.length / 2; i++) {
            ch.writeInbound(Unpooled.wrappedBuffer(new byte[]{frame[i]}));
        }
        assertNull("半帧不应提前输出", ch.readInbound());

        // 喂入剩余半帧 → 输出一个完整 payload
        for (int i = frame.length / 2; i < frame.length; i++) {
            ch.writeInbound(Unpooled.wrappedBuffer(new byte[]{frame[i]}));
        }
        ByteBuf out = ch.readInbound();
        assertNotNull("完整帧应输出", out);
        byte[] payload = new byte[out.readableBytes()];
        out.readBytes(payload);
        out.release();
        assertArrayEquals(query, payload);
        assertNull("不应有多余帧", ch.readInbound());
        ch.finish();
    }

    /** 一帧拆成两段 + 两帧粘在一起，都应正确切分。 */
    @Test
    public void testFrameDecodeCoalescingAndSplitting() {
        byte[] q1 = WireCodec.encodeQuery("SELECT 1");
        byte[] q2 = WireCodec.encodeQuery("SELECT 2");
        byte[] f1 = frame(q1);
        byte[] f2 = frame(q2);

        // 粘包：f1 后半 + f2 前半同批喂入
        byte[] combined = concat(f1, f2);
        int split = f1.length + 2; // f1 全部 + f2 前 2 字节
        EmbeddedChannel ch = new EmbeddedChannel(FrameCodec.inboundDecoder());
        byte[] first = Arrays.copyOfRange(combined, 0, split);
        byte[] second = Arrays.copyOfRange(combined, split, combined.length);
        ch.writeInbound(Unpooled.wrappedBuffer(first));
        ch.writeInbound(Unpooled.wrappedBuffer(second));

        byte[] out1 = readOutbound(ch);
        byte[] out2 = readOutbound(ch);
        assertArrayEquals("第一帧 payload", q1, out1);
        assertArrayEquals("第二帧 payload", q2, out2);
        assertNull(ch.readInbound());
        ch.finish();
    }

    /** 出站编码器：byte[] → [int len LE][payload]。 */
    @Test
    public void testOutboundEncoderAddsLengthPrefix() {
        byte[] payload = WireCodec.encodeQuery("SELECT 1");
        EmbeddedChannel ch = new EmbeddedChannel(FrameCodec.outboundEncoder());
        assertTrue(ch.writeOutbound(payload));
        ByteBuf out = ch.readOutbound();
        assertNotNull(out);
        assertEquals("长度前缀为 payload 长度", payload.length, out.readIntLE());
        byte[] body = new byte[out.readableBytes()];
        out.readBytes(body);
        out.release();
        assertArrayEquals(payload, body);
        ch.finish();
    }

    // ==================== 长度字段边界校验（P17） ====================

    @Test
    public void testDecodeQueryRejectsTruncated() {
        try {
            WireCodec.decodeQuery(new byte[3]); // 不足 4B 长度字段
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("too short"));
        }
    }

    @Test
    public void testDecodeQueryRejectsLengthBeyondPayload() {
        byte[] payload = new byte[6];
        ByteUtil.writeInt(payload, 0, 100); // 声明 100 字节，实际只有 2 字节
        try {
            WireCodec.decodeQuery(payload);
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("exceeds payload"));
        }
    }

    @Test
    public void testDecodeQueryRejectsNegativeLength() {
        byte[] payload = new byte[4];
        ByteUtil.writeInt(payload, 0, -1);
        try {
            WireCodec.decodeQuery(payload);
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("exceeds payload"));
        }
    }

    @Test
    public void testParseHandshakeRejectsBadLength() {
        byte[] payload = new byte[8];
        ByteUtil.writeInt(payload, 0, WireCodec.HANDSHAKE_MAGIC);
        ByteUtil.writeInt(payload, 4, -5); // 负数长度
        try {
            WireCodec.parseHandshakeCharset(payload);
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("exceeds payload"));
        }

        try {
            WireCodec.parseHandshakeCharset(new byte[4]); // 不足 8 字节（魔数后无长度字段）
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("too short"));
        }
    }

    @Test
    public void testDecodeResultRejectsTruncatedPayload() {
        // OK 包：kind 字节后缺 affectedRows（8B）
        try {
            WireCodec.decodeResult(new byte[]{0});
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("truncated"));
        }
    }

    @Test
    public void testDecodeResultRejectsNegativeStringLength() {
        // QUERY 包：kind + colCount=1 + 列名字段长度 = -1
        byte[] payload = new byte[9];
        payload[0] = 1;
        ByteUtil.writeInt(payload, 1, 1);
        ByteUtil.writeInt(payload, 5, -1);
        try {
            WireCodec.decodeResult(payload);
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("truncated"));
        }
    }

    /** 客户端收到恶意/损坏的响应长度前缀（负数）须抛 IOException，而非 NegativeArraySizeException。 */
    @Test
    public void testClientRejectsInvalidLengthField() throws Exception {
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Thread t = new Thread(() -> {
                try (Socket s = ss.accept()) {
                    // 先读完整客户端请求（4B 长度 + payload）：保证客户端已成功写入，
                    // 否则 Windows 上服务端立即关闭会让客户端写请求即抛 "socket write error"，
                    // 到不了读长度字段的分支（#37 附带修复测试竞态）。
                    byte[] lenB = new byte[4];
                    int off = 0;
                    while (off < 4) {
                        int r = s.getInputStream().read(lenB, off, 4 - off);
                        if (r < 0) {
                            return;
                        }
                        off += r;
                    }
                    int reqLen = ByteUtil.bytesToInt(lenB);
                    byte[] payload = new byte[reqLen];
                    int po = 0;
                    while (po < reqLen) {
                        int r = s.getInputStream().read(payload, po, reqLen - po);
                        if (r < 0) {
                            return;
                        }
                        po += r;
                    }
                    s.getOutputStream().write(ByteUtil.intToBytes(-1)); // 恶意负数长度前缀
                    s.getOutputStream().flush();
                } catch (IOException ignore) {
                    // 连接被测试线程关闭时的竞态可忽略
                }
            });
            t.start();
            try (NetClient c = new NetClient("127.0.0.1", ss.getLocalPort())) {
                try {
                    c.execute("SELECT 1");
                    fail("expected IOException");
                } catch (IOException e) {
                    assertTrue("msg: " + e.getMessage(), e.getMessage().contains("invalid response length"));
                }
            }
            t.join(5000);
        }
    }

    // ==================== 工具 ====================

    private static byte[] frame(byte[] payload) {
        byte[] f = new byte[4 + payload.length];
        ByteUtil.writeInt(f, 0, payload.length);
        System.arraycopy(payload, 0, f, 4, payload.length);
        return f;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static byte[] readOutbound(EmbeddedChannel ch) {
        ByteBuf buf = ch.readInbound();
        assertNotNull(buf);
        byte[] b = new byte[buf.readableBytes()];
        buf.readBytes(b);
        buf.release();
        return b;
    }
}
