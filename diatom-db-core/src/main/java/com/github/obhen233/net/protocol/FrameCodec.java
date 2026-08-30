package com.github.obhen233.net.protocol;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.codec.MessageToByteEncoder;

import java.nio.ByteOrder;

/**
 * 帧编解码（P10 网络层）：{@code [int len LE][payload]}，{@code len} = payload 长度
 * （不含 4B 长度前缀）。
 * <p>
 * - 入站：{@link LengthFieldBasedFrameDecoder}（小端，长度字段 offset=0/len=4，
 *   帧总长 = len + 4，剥离 4B 前缀后把纯 payload 交给下游）——自动拆包粘包，
 *   半帧不触发下游、粘帧按长度切分；
 * - 出站：{@link MessageToByteEncoder}<byte[]>，为 payload 前加 4B 小端长度前缀。
 * <p>
 * 服务端 pipeline 与测试 {@link io.netty.channel.embedded.EmbeddedChannel} 复用同一对编解码器。
 */
public final class FrameCodec {

    /** 最大帧长（含 4B 长度前缀），超出抛 TooLongFrameException。 */
    public static final int MAX_FRAME_LENGTH = 64 * 1024 * 1024;

    private FrameCodec() {
    }

    /** 入站帧解码器：小端长度前缀 → 剥离前缀输出纯 payload。 */
    public static ByteToMessageDecoder inboundDecoder() {
        return new LengthFieldBasedFrameDecoder(
                ByteOrder.LITTLE_ENDIAN, MAX_FRAME_LENGTH, 0, 4, 0, 4, true);
    }

    /** 出站帧编码器：为 byte[] payload 加 4B 小端长度前缀。 */
    public static MessageToByteEncoder<byte[]> outboundEncoder() {
        return new MessageToByteEncoder<byte[]>() {
            @Override
            protected void encode(ChannelHandlerContext ctx, byte[] msg, ByteBuf out) {
                out.writeIntLE(msg.length);
                out.writeBytes(msg);
            }
        };
    }
}
