package com.github.obhen233.net;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.engine.row.RowMvccEngine;
import com.github.obhen233.net.client.NetClient;
import com.github.obhen233.net.protocol.ResultPacket;
import com.github.obhen233.net.protocol.WireCodec;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.EOFException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P14 连接级字符集协商测试：非 UTF-8 客户端发握手（{@link WireCodec#handshakeRequest}）后，
 * SQL 输入与结果输出均按该字符集编解码；不支持字符集被拒绝。
 */
public class NetworkCharsetTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private DatabaseServer server;
    private int port;

    @Before
    public void setUp() throws Exception {
        server = new DatabaseServer("127.0.0.1", 0, temp.newFolder("db").toPath(), RowMvccEngine.ENGINE_NAME);
        server.start();
        port = server.port();
    }

    @After
    public void tearDown() {
        server.close();
    }

    private static final Charset GBK = Charset.forName("GBK");
    private static final String ZH = "\u4E2D\u6587";   // 中文
    private static final String HELLO = "Hello " + ZH; // 含中文与 ASCII
    private static final String EMOJI = "\uD83D\uDE00"; // 😀（GBK 无法表示，UTF-8 可）

    @Test
    public void testGbkConnectionRoundTrip() throws Exception {
        // 非 UTF-8 连接：NetClient 发握手，服务端按 GBK 编解码
        try (NetClient c = new NetClient("127.0.0.1", port, GBK)) {
            ResultPacket cr = c.execute(
                    "CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR(100) CHARACTER SET gbk, PRIMARY KEY (id))");
            assertEquals(ResultPacket.Kind.OK, cr.kind());

            ResultPacket ins = c.execute("INSERT INTO t VALUES (1, '" + ZH + "')");
            assertEquals(ResultPacket.Kind.OK, ins.kind());
            assertEquals(1, ins.affectedRows());

            ResultPacket sel = c.execute("SELECT name FROM t");
            assertEquals(ResultPacket.Kind.QUERY, sel.kind());
            assertEquals(ZH, sel.rows().get(0)[0]);
        }
    }

    @Test
    public void testMixedContentOverGbk() throws Exception {
        try (NetClient c = new NetClient("127.0.0.1", port, GBK)) {
            c.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR(100) CHARACTER SET gbk, PRIMARY KEY (id))");
            c.execute("INSERT INTO t VALUES (1, '" + HELLO + "')");
            ResultPacket sel = c.execute("SELECT name FROM t WHERE id = 1");
            assertEquals(HELLO, sel.rows().get(0)[0]);
        }
    }

    @Test
    public void testUtf8ClientReadsGbkColumn() throws Exception {
        // GBK 连接写入，UTF-8 连接读出：服务端按列字符集解码后再按连接字符集编码
        try (NetClient gbk = new NetClient("127.0.0.1", port, GBK)) {
            gbk.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR(100) CHARACTER SET gbk, PRIMARY KEY (id))");
            gbk.execute("INSERT INTO t VALUES (1, '" + ZH + "')");
        }
        try (NetClient utf8 = NetClient.connect("127.0.0.1", port)) {
            ResultPacket sel = utf8.execute("SELECT name FROM t");
            assertEquals(ResultPacket.Kind.QUERY, sel.kind());
            assertEquals(ZH, sel.rows().get(0)[0]);
        }
    }

    /** #54：客户端连接字符集无法表示 SQL 中的字符 → 编码如实上抛，绝不静默替换为 '?'。 */
    @Test
    public void testUnencodableClientQueryRejected() throws Exception {
        try (NetClient c = new NetClient("127.0.0.1", port, GBK)) {
            c.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR(100) CHARACTER SET gbk, PRIMARY KEY (id))");
            try {
                c.execute("INSERT INTO t VALUES (1, '" + EMOJI + "')");
                fail("GBK 连接发送 emoji 应报错，而非静默写成 '?'");
            } catch (IllegalArgumentException e) {
                assertTrue(e.getMessage().contains("cannot be encoded"));
            }
        }
    }

    /** #54：服务端写回列值（连接字符集不可映射）→ 如实返回 ERROR 包，而非 '?'。 */
    @Test
    public void testUnencodableServerResultRejected() throws Exception {
        // UTF-8 连接存入 emoji（utf8 列可表示）
        try (NetClient utf8 = NetClient.connect("127.0.0.1", port)) {
            utf8.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR(100) CHARACTER SET utf8, PRIMARY KEY (id))");
            utf8.execute("INSERT INTO t VALUES (1, '" + EMOJI + "')");
        }
        // GBK 连接读回：服务端写回值（emoji 无法用 GBK 表示）→ ERROR 而非 '?'
        try (NetClient gbk = new NetClient("127.0.0.1", port, GBK)) {
            ResultPacket sel = gbk.execute("SELECT name FROM t");
            assertEquals(ResultPacket.Kind.ERROR, sel.kind());
            assertTrue(sel.errorMessage().contains("cannot be encoded"));
        }
    }

    @Test
    public void testUnsupportedCharsetRejected() throws Exception {
        // 直接发不支持字符集的握手帧 → 服务端回 ERROR 包
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setTcpNoDelay(true);
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            byte[] hs = WireCodec.handshakeRequest("no_such_charset");
            out.write(ByteUtil.intToBytes(hs.length));
            out.write(hs);
            out.flush();

            byte[] lenB = readFully(in, 4);
            byte[] payload = readFully(in, ByteUtil.bytesToInt(lenB));
            ResultPacket r = WireCodec.decodeResult(payload, StandardCharsets.UTF_8);
            assertEquals(ResultPacket.Kind.ERROR, r.kind());
            assertTrue(r.errorMessage().contains("unsupported charset"));
        }
    }

    private static byte[] readFully(InputStream in, int n) throws Exception {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) {
                throw new EOFException("connection closed by server");
            }
            off += r;
        }
        return b;
    }
}
