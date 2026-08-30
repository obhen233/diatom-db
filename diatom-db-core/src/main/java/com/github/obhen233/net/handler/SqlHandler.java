package com.github.obhen233.net.handler;

import com.github.obhen233.net.Session;
import com.github.obhen233.net.protocol.ResultPacket;
import com.github.obhen233.net.protocol.WireCodec;
import com.github.obhen233.type.CharsetCodec;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;

/**
 * SQL 通道处理器（P10 网络层）：位于 pipeline 的帧解码器之后，收到的是完整 payload
 * （长度前缀已被 {@link com.github.obhen233.net.protocol.FrameCodec#inboundDecoder} 剥离）。
 * <p>
 * 生命周期：channelActive 建 {@link Session}（每连接一个，事务绑定）；channelRead 在
 * EventLoop 线程内联执行 SQL（Netty 保证同连接 channelRead 串行、始终同一线程，
 * 满足 P9 事务的线程亲和）；channelInactive 关闭会话（回滚未提交事务）；
 * exceptionCaught 发送 ERROR 包后关闭连接。
 * <p>
 * P14 连接级字符集：首帧判定握手（魔数开头）→ 校验字符集白名单（{@link CharsetCodec#isSupported}）
 * → {@code session.setCharset} → 回 ACK；否则按既有语义（空 payload = 表清单 / 查询）。
 * SQL 解码与结果编码均按 {@code session.charset()} 走 {@link WireCodec} 字符集重载。
 * {@code firstFrame} 为每连接状态（每连接一个 handler 实例）。
 */
public final class SqlHandler extends ChannelInboundHandlerAdapter {

    private final Session.Factory sessionFactory;
    private Session session;
    private boolean firstFrame = true;

    public SqlHandler(Session.Factory sessionFactory) {
        if (sessionFactory == null) {
            throw new IllegalArgumentException("sessionFactory must be non-null");
        }
        this.sessionFactory = sessionFactory;
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        session = sessionFactory.create();
        session.setHost(peerHost(ctx)); // P28：绑定对端主机供 'user'@'host' 认证匹配
    }

    /** P28 对端主机：{@code InetSocketAddress.getHostString()}；无远程地址（EmbeddedChannel）回退 localhost。 */
    private static String peerHost(ChannelHandlerContext ctx) {
        java.net.SocketAddress ra = ctx.channel().remoteAddress();
        if (ra instanceof java.net.InetSocketAddress) {
            String h = ((java.net.InetSocketAddress) ra).getHostString();
            return (h == null || h.isEmpty()) ? "localhost" : h;
        }
        return "localhost";
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        ByteBuf buf = (ByteBuf) msg;
        try {
            byte[] payload = new byte[buf.readableBytes()];
            buf.readBytes(payload);
            ResultPacket result;
            if (firstFrame) {
                firstFrame = false;
                if (WireCodec.isHandshake(payload)) {
                    result = handleHandshake(payload);
                } else {
                    // 旧客户端（未握手）：空 payload = 表清单请求；否则查询（默认 UTF-8）
                    result = WireCodec.isListTablesRequest(payload)
                            ? session.listTables()
                            : session.execute(WireCodec.decodeQuery(payload, session.charset()));
                }
            } else {
                result = WireCodec.isListTablesRequest(payload)
                        ? session.listTables()
                        : session.execute(WireCodec.decodeQuery(payload, session.charset()));
            }
            byte[] out = WireCodec.encodeResult(result, session.charset());
            // 出站长度前缀由 FrameCodec.outboundEncoder 负责
            ctx.writeAndFlush(out);
        } finally {
            buf.release();
        }
    }

    /** 握手帧：校验字符集白名单 → 切换会话字符集 → 回 ACK（OK）；非法字符集回 ERROR（不切换）。 */
    private ResultPacket handleHandshake(byte[] payload) {
        String name = WireCodec.parseHandshakeCharset(payload);
        if (CharsetCodec.isSupported(name)) {
            session.setCharset(CharsetCodec.resolve(name));
            return ResultPacket.ok(0, "handshake ok");
        }
        return ResultPacket.error(0, 0, "unsupported charset: " + name,
                com.github.obhen233.type.errorcode.ErrorCode.PROTOCOL_ERROR.code());
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        if (session != null) {
            session.close();
            session = null;
        }
    }

    /** #28：空闲读超时（DatabaseServer 管道 IdleStateHandler）→ 关连接；channelInactive 回滚未提交事务。 */
    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof IdleStateEvent) {
            IdleStateEvent e = (IdleStateEvent) evt;
            if (e.state() == IdleState.READER_IDLE) {
                ctx.close();
                return;
            }
        }
        super.userEventTriggered(ctx, evt);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        String msg = cause.getMessage() == null ? cause.toString() : cause.getMessage();
        byte[] err = WireCodec.encodeResult(ResultPacket.error(0, 0, "server error: " + msg,
                        com.github.obhen233.type.errorcode.ErrorCode.COMMUNICATION_ERROR.code()),
                session == null ? java.nio.charset.StandardCharsets.UTF_8 : session.charset());
        ctx.writeAndFlush(err).addListener(ChannelFutureListener.CLOSE);
    }
}
