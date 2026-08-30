package com.github.obhen233.net.client;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.net.protocol.ResultPacket;
import com.github.obhen233.net.protocol.WireCodec;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * 可复用阻塞 Socket 客户端（P10 网络层）：一个连接发多条 SQL，逐条同步等待响应。
 * <p>
 * 协议与 {@link WireCodec} 一致：请求写 {@code [int len LE][encodeQuery(sql)]}；响应先读
 * 4B 小端长度再读 payload → {@link WireCodec#decodeResult}。供交互式 CLI 与测试共用。
 * <p>
 * P14 连接级字符集：{@code execute/listTables} 按构造时指定的 {@link Charset} 编解码。
 * 3 参构造 {@code (host, port, charset)} 在非 UTF-8 时先发握手帧（{@link WireCodec#handshakeRequest}）
 * 并读 ACK（OK 包），使服务端按该字符集编解码本连接；2 参构造默认 UTF-8 且不发握手
 * （与 P10 旧客户端线流量零变化，向后兼容）。
 */
public final class NetClient implements AutoCloseable {

    private final Socket socket;
    private final OutputStream out;
    private final InputStream in;
    private final Charset charset;

    /** 默认 UTF-8、不发握手（P10 旧客户端兼容）。 */
    public NetClient(String host, int port) throws IOException {
        this(host, port, StandardCharsets.UTF_8, 0);
    }

    /** 指定连接字符集：非 UTF-8 时发送握手并等待 ACK（P14）。 */
    public NetClient(String host, int port, Charset charset) throws IOException {
        this(host, port, charset, 0);
    }

    /**
     * 指定连接字符集 + 读超时（#20）：{@code readTimeoutMillis} &gt; 0 时设 {@code SO_TIMEOUT}，
     * 阻塞读超过该时长抛 {@link java.net.SocketTimeoutException}（防服务端挂起时客户端无限等待）；
     * 0 = 无限（默认，向后兼容）。
     */
    public NetClient(String host, int port, Charset charset, int readTimeoutMillis) throws IOException {
        this.charset = charset != null ? charset : StandardCharsets.UTF_8;
        this.socket = new Socket(host, port);
        this.socket.setTcpNoDelay(true);
        if (readTimeoutMillis > 0) {
            this.socket.setSoTimeout(readTimeoutMillis);
        }
        this.out = this.socket.getOutputStream();
        this.in = this.socket.getInputStream();
        if (!StandardCharsets.UTF_8.equals(this.charset)) {
            sendHandshake(this.charset);
        }
    }

    /** 运行时调整读超时（SO_TIMEOUT；0 = 无限）。 */
    public void setSoTimeout(int millis) throws IOException {
        socket.setSoTimeout(millis);
    }

    /** 当前读超时（毫秒；0 = 无限）。 */
    public int getSoTimeout() throws IOException {
        return socket.getSoTimeout();
    }

    public static NetClient connect(String host, int port) throws IOException {
        return new NetClient(host, port);
    }

    /** 发送握手帧并读取 ACK（OK 包）；服务端拒绝（如字符集不在白名单）抛 IOException。 */
    private void sendHandshake(Charset cs) throws IOException {
        byte[] hs = WireCodec.handshakeRequest(cs.name());
        out.write(ByteUtil.intToBytes(hs.length));
        out.write(hs);
        out.flush();
        ResultPacket ack = WireCodec.decodeResult(readFramePayload(), cs);
        if (ack.kind() != ResultPacket.Kind.OK) {
            throw new IOException("handshake rejected: " + ack.errorMessage());
        }
    }

    /** 发送一条 SQL 并等待结果包（按连接字符集编码查询、解码结果）。 */
    public ResultPacket execute(String sql) throws IOException {
        byte[] q = WireCodec.encodeQuery(sql, charset);
        out.write(ByteUtil.intToBytes(q.length));
        out.write(q);
        out.flush();
        return WireCodec.decodeResult(readFramePayload(), charset);
    }

    /** 请求表清单：发空 payload 帧（LIST_TABLES 约定），返回 QUERY 包 {@code [TABLE_NAME] VARCHAR}。 */
    public ResultPacket listTables() throws IOException {
        out.write(ByteUtil.intToBytes(0));
        out.flush();
        return WireCodec.decodeResult(readFramePayload(), charset);
    }

    /** 读一帧响应 payload：先读 4B 小端长度（P17 校验边界：负数/超上限拒绝，防大分配/越界读）再读完整 payload。 */
    private byte[] readFramePayload() throws IOException {
        byte[] lenB = readFully(4);
        int len = ByteUtil.bytesToInt(lenB);
        if (len < 0 || len > WireCodec.MAX_PAYLOAD_LENGTH) {
            throw new IOException("invalid response length: " + len);
        }
        return readFully(len);
    }

    private byte[] readFully(int n) throws IOException {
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

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
