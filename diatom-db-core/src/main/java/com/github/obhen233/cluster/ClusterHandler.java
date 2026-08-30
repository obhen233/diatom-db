package com.github.obhen233.cluster;

import com.github.obhen233.net.protocol.ResultPacket;
import com.github.obhen233.net.protocol.WireCodec;
import com.github.obhen233.type.CharsetCodec;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;

/**
 * 集群客户端 SQL 通道处理器（P19 集群）：位于帧解码器之后，每连接一个 {@link ClusterSession}，
 * 在 EventLoop 线程内联执行/转发 SQL（与 {@link com.github.obhen233.net.handler.SqlHandler}
 * 同构，但会话按读写分离路由）。
 */
public final class ClusterHandler extends ChannelInboundHandlerAdapter {

    private final java.util.function.Supplier<ClusterSession> sessionFactory;
    private ClusterSession session;
    private boolean firstFrame = true;

    public ClusterHandler(java.util.function.Supplier<ClusterSession> sessionFactory) {
        if (sessionFactory == null) {
            throw new IllegalArgumentException("sessionFactory must be non-null");
        }
        this.sessionFactory = sessionFactory;
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        session = sessionFactory.get();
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
            ctx.writeAndFlush(out);
        } finally {
            buf.release();
        }
    }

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

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        String msg = cause.getMessage() == null ? cause.toString() : cause.getMessage();
        byte[] err = WireCodec.encodeResult(ResultPacket.error(0, 0, "cluster server error: " + msg,
                        com.github.obhen233.type.errorcode.ErrorCode.COMMUNICATION_ERROR.code()),
                session == null ? java.nio.charset.StandardCharsets.UTF_8 : session.charset());
        ctx.writeAndFlush(err).addListener(ChannelFutureListener.CLOSE);
    }
}
