package com.github.obhen233.type;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 字符集编解码器：按指定 {@link Charset} 对字符串编解码。
 * <p>
 * 默认与最常用字符集为 UTF-8（{@link #DEFAULT_CHARSET}）。受支持字符集通过白名单
 * {@link #SUPPORTED} 限定（UTF-8 / UTF-16 / UTF-16LE / UTF-16BE / GBK / GB2312 /
 * GB18030 / ASCII / ISO-8859-1），SQL 层可用 {@link #resolve(String)} 按名称查找。
 * <p>
 * 编解码支持两种模式（{@link Mode}）：
 * <ul>
 *   <li>{@link Mode#STRICT}（默认）：无法表示的字符或非法字节序列抛
 *       {@link IllegalArgumentException}，不静默损坏数据（数据库语义所要求的）；</li>
 *   <li>{@link Mode#REPLACE}：编码时不可表示字符替换为 {@code '?'}、解码时非法字节替换为
 *       U+FFFD，供需要宽容/降级的场景（如会话级开关）使用。</li>
 * </ul>
 */
public final class CharsetCodec {

    /** 默认字符集：UTF-8。 */
    public static final Charset DEFAULT_CHARSET = StandardCharsets.UTF_8;

    /** 受支持字符集白名单（以 {@link Charset#name()} 规范名为键）。 */
    public static final Set<String> SUPPORTED = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            StandardCharsets.UTF_8.name(),
            StandardCharsets.UTF_16.name(),
            StandardCharsets.UTF_16LE.name(),
            StandardCharsets.UTF_16BE.name(),
            Charset.forName("GBK").name(),
            Charset.forName("GB2312").name(),
            Charset.forName("GB18030").name(),
            StandardCharsets.US_ASCII.name(),
            StandardCharsets.ISO_8859_1.name()
    )));

    /** 编解码模式。 */
    public enum Mode {
        /** 严格：非法序列抛 {@link IllegalArgumentException}。 */
        STRICT,
        /** 替换：编码时不可表示字符替换为 '?'，解码时非法字节替换为 U+FFFD。 */
        REPLACE
    }

    /** 编解码器缓存键：Charset + 模式（STRICT/REPLACE 的 CodingErrorAction 配置不同，须分开缓存）。 */
    private static final class CodecKey {
        final Charset charset;
        final Mode mode;

        CodecKey(Charset charset, Mode mode) {
            this.charset = charset;
            this.mode = mode;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof CodecKey)) {
                return false;
            }
            CodecKey k = (CodecKey) o;
            return charset.equals(k.charset) && mode == k.mode;
        }

        @Override
        public int hashCode() {
            return charset.hashCode() * 31 + mode.hashCode();
        }
    }

    /** #56 编码器缓存（ThreadLocal）：{@link CharsetEncoder} 非线程安全（持有内部编码状态），
     * 单实例跨线程共享会互相污染；每线程按 (Charset, Mode) 复用一个实例，避免热路径每调用 newEncoder 的对象分配。 */
    private static final ThreadLocal<Map<CodecKey, CharsetEncoder>> ENCODERS =
            new ThreadLocal<Map<CodecKey, CharsetEncoder>>() {
                @Override
                protected Map<CodecKey, CharsetEncoder> initialValue() {
                    return new HashMap<>();
                }
            };

    /** #56 解码器缓存（ThreadLocal）：同 {@link #ENCODERS} 的线程安全理由。 */
    private static final ThreadLocal<Map<CodecKey, CharsetDecoder>> DECODERS =
            new ThreadLocal<Map<CodecKey, CharsetDecoder>>() {
                @Override
                protected Map<CodecKey, CharsetDecoder> initialValue() {
                    return new HashMap<>();
                }
            };

    private CharsetCodec() {
    }

    /** 按名称解析字符集（大小写不敏感，兼容别名）；未知或不在白名单内抛异常。 */
    public static Charset resolve(String name) {
        if (name == null || name.trim().isEmpty()) {
            throw new IllegalArgumentException("Charset name must not be empty");
        }
        Charset cs;
        try {
            cs = Charset.forName(name.trim());
        } catch (Exception e) {
            throw new IllegalArgumentException("Unknown charset: " + name, e);
        }
        if (!SUPPORTED.contains(cs.name())) {
            throw new IllegalArgumentException("Unsupported charset: " + name);
        }
        return cs;
    }

    /** 名称是否在受支持字符集白名单内（未知名称返回 false）。 */
    public static boolean isSupported(String name) {
        if (name == null || name.trim().isEmpty()) {
            return false;
        }
        try {
            return SUPPORTED.contains(Charset.forName(name.trim()).name());
        } catch (Exception e) {
            return false;
        }
    }

    /** 严格编码（{@link Mode#STRICT}）：无法用该字符集表示的字符抛异常。 */
    public static byte[] encode(String s, Charset charset) {
        return encode(s, charset, Mode.STRICT);
    }

    /**
     * 按模式编码。{@link Mode#STRICT} 抛异常；{@link Mode#REPLACE} 把不可表示字符替换为 '?'。
     */
    public static byte[] encode(String s, Charset charset, Mode mode) {
        CodecKey key = new CodecKey(charset, mode);
        CharsetEncoder encoder = ENCODERS.get().get(key);
        if (encoder == null) {
            encoder = charset.newEncoder()
                    .onMalformedInput(actionFor(mode))
                    .onUnmappableCharacter(actionFor(mode));
            ENCODERS.get().put(key, encoder);
        }
        try {
            ByteBuffer bb = encoder.encode(CharBuffer.wrap(s));
            byte[] out = new byte[bb.remaining()];
            bb.get(out);
            return out;
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("String cannot be encoded as " + charset.name(), e);
        }
    }

    /** 严格解码（{@link Mode#STRICT}）：字节序列非法时抛异常。 */
    public static String decode(byte[] data, Charset charset) {
        return decode(data, charset, Mode.STRICT);
    }

    /**
     * 按模式解码。{@link Mode#STRICT} 抛异常；{@link Mode#REPLACE} 把非法字节替换为 U+FFFD。
     */
    public static String decode(byte[] data, Charset charset, Mode mode) {
        CodecKey key = new CodecKey(charset, mode);
        CharsetDecoder decoder = DECODERS.get().get(key);
        if (decoder == null) {
            decoder = charset.newDecoder()
                    .onMalformedInput(actionFor(mode))
                    .onUnmappableCharacter(actionFor(mode));
            DECODERS.get().put(key, decoder);
        }
        try {
            return decoder.decode(ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("Bytes cannot be decoded as " + charset.name(), e);
        }
    }

    private static CodingErrorAction actionFor(Mode mode) {
        return mode == Mode.REPLACE ? CodingErrorAction.REPLACE : CodingErrorAction.REPORT;
    }
}
