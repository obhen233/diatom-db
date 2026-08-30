package com.github.obhen233.net.protocol;

import com.github.obhen233.common.ByteUtil;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 线协议编解码（P10 网络层）：请求/响应包 <-> {@code byte[]}，单一事实源，
 * 服务端、客户端、测试共用。全部多字节字段用 {@link ByteUtil} 小端字节序。
 * <p>
 * 帧封装（在 {@link FrameCodec}，本类不关心）：{@code [int len LE][payload]}，
 * {@code len} = payload 长度（不含 4B 长度前缀）。
 * <p>
 * 查询 payload：{@code [int sqlLen][sql]}。
 * <p>
 * 结果 payload：{@code [byte kind]} + kind 专有布局——kind 0=OK
 * {@code [long affectedRows][int msgLen][msg]}；kind 1=QUERY
 * {@code [int colCount][每列 int nameLen+name + int typeLen+type][int rowCount][每行 int valCount + 每值]}；
 * kind 2=ERROR {@code [int line][int col][int msgLen][msg]}。
 * <p>
 * 值编码：{@code [byte tag]}，tag 0=NULL / 1=LONG 8B / 2=DOUBLE 8B /
 * 3=STRING int len+bytes / 4=BYTES int len+bytes / 5=BOOLEAN 1B。
 * <p>
 * P14 连接级字符集：文本（SQL 输入 / 列名 / STRING 值 / 消息）默认 UTF-8，全部编解码方法
 * 提供带 {@link Charset} 的重载（旧方法委托 UTF-8，线流量零变化）；结果 STRING 序列化用
 * 连接字符集。#54 STRICT：编解码失败（unmappable/畸形）抛 {@link IllegalArgumentException}，
 * 绝不静默替换为 {@code '?'}/U+FFFD 造成数据静默损坏。握手帧（P14）：首帧 payload 以魔数
 * {@value #HANDSHAKE_MAGIC}（小端 "DIA1"）开头，后跟 {@code [int len][charset UTF-8]}。
 */
public final class WireCodec {

    private static final byte KIND_OK = 0;
    private static final byte KIND_QUERY = 1;
    private static final byte KIND_ERROR = 2;

    /** 握手帧魔数（小端字节序 "DIA1"；与 SQL 长度前缀不可能冲突——需 >1.1GB 的 SQL）。 */
    public static final int HANDSHAKE_MAGIC = 0x44494131;

    /** 单帧 payload 长度上限（P17 边界校验）：与服务端帧上限对齐，防恶意长度字段触发超大分配。 */
    public static final int MAX_PAYLOAD_LENGTH = 64 * 1024 * 1024;

    private static final byte TAG_NULL = 0;
    private static final byte TAG_LONG = 1;
    private static final byte TAG_DOUBLE = 2;
    private static final byte TAG_STRING = 3;
    private static final byte TAG_BYTES = 4;
    private static final byte TAG_BOOLEAN = 5;

    private WireCodec() {
    }

    /**
     * #54 STRICT 编码：不可映射字符（unmappable）抛 {@link IllegalArgumentException}，
     * 绝不静默替换为 {@code '?'}——连接字符集无法表示的字符（如 GBK 连接发 emoji）如实上抛。
     * 消息不含原串（原串本身不可映射，会二次破坏服务端 ERROR 包的编码）。
     */
    private static byte[] strictEncode(String s, Charset charset) {
        try {
            ByteBuffer bb = charset.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(s));
            byte[] out = new byte[bb.remaining()];
            bb.get(out);
            return out;
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("string cannot be encoded as " + charset.name(), e);
        }
    }

    /** #54 STRICT 解码：畸形/不可映射字节抛 {@link IllegalArgumentException}，绝不静默替换为 U+FFFD。 */
    private static String strictDecode(byte[] b, int off, int len, Charset charset) {
        try {
            CharBuffer cb = charset.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(b, off, len));
            return cb.toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("bytes cannot be decoded as " + charset.name(), e);
        }
    }

    // ==================== 请求 ====================

    /** 编码查询请求：{@code [int sqlLen][UTF-8 sql]}。 */
    public static byte[] encodeQuery(String sql) {
        return encodeQuery(sql, StandardCharsets.UTF_8);
    }

    /** 编码查询请求：按连接字符集编码 SQL（P14；#54 STRICT——不可映射字符抛错而非替换为 '?'）。 */
    public static byte[] encodeQuery(String sql, Charset charset) {
        byte[] s = strictEncode(sql, charset);
        byte[] out = new byte[4 + s.length];
        ByteUtil.writeInt(out, 0, s.length);
        System.arraycopy(s, 0, out, 4, s.length);
        return out;
    }

    /** 解码查询请求 payload → SQL 文本（UTF-8）。 */
    public static String decodeQuery(byte[] payload) {
        return decodeQuery(payload, StandardCharsets.UTF_8);
    }

    /** 解码查询请求 payload → SQL 文本（按连接字符集）。P17：校验长度字段边界，防越界读。 */
    public static String decodeQuery(byte[] payload, Charset charset) {
        if (payload.length < 4) {
            throw new IllegalArgumentException("malformed query payload: too short (" + payload.length + " bytes)");
        }
        int len = ByteUtil.bytesToInt(payload, 0);
        if (len < 0 || 4 + len > payload.length) {
            throw new IllegalArgumentException("malformed query payload: length field " + len
                    + " exceeds payload of " + payload.length + " bytes");
        }
        return strictDecode(payload, 4, len, charset);
    }

    /** 枚举表名请求 payload（P11 JDBC 元数据）：约定「空 payload = LIST_TABLES」。 */
    public static byte[] listTablesRequest() {
        return new byte[0];
    }

    /** 该帧 payload 是否为表名枚举请求。 */
    public static boolean isListTablesRequest(byte[] payload) {
        return payload.length == 0;
    }

    // ==================== 结果 ====================

    /** 编码结果包 payload（UTF-8）。 */
    public static byte[] encodeResult(ResultPacket p) {
        return encodeResult(p, StandardCharsets.UTF_8);
    }

    /** 编码结果包 payload（按连接字符集编码列名/STRING 值/消息，P14）。 */
    public static byte[] encodeResult(ResultPacket p, Charset charset) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        switch (p.kind()) {
            case OK:
                out.write(KIND_OK);
                writeLong(out, p.affectedRows());
                writeString(out, p.message() == null ? "" : p.message(), charset);
                break;
            case QUERY:
                out.write(KIND_QUERY);
                writeInt(out, p.columns().size());
                for (int i = 0; i < p.columns().size(); i++) {
                    writeString(out, p.columns().get(i), charset);
                    writeString(out, p.types() == null || p.types().size() <= i
                            ? "" : p.types().get(i) == null ? "" : p.types().get(i), charset);
                }
                writeInt(out, p.rows().size());
                for (Object[] row : p.rows()) {
                    writeInt(out, row.length);
                    for (Object v : row) {
                        writeValue(out, v, charset);
                    }
                }
                break;
            case ERROR:
                out.write(KIND_ERROR);
                writeInt(out, p.errorLine());
                writeInt(out, p.errorCol());
                writeString(out, p.errorMessage() == null ? "" : p.errorMessage(), charset);
                // P29：ERROR 包追加数值错误码（老客户端不读尾部即可，兼容）
                writeInt(out, p.errorCode());
                break;
            default:
                throw new IllegalStateException("unknown kind: " + p.kind());
        }
        return out.toByteArray();
    }

    /** 解码结果包 payload → {@link ResultPacket}（UTF-8）。 */
    public static ResultPacket decodeResult(byte[] payload) {
        return decodeResult(payload, StandardCharsets.UTF_8);
    }

    /** 解码结果包 payload → {@link ResultPacket}（按连接字符集）。 */
    public static ResultPacket decodeResult(byte[] payload, Charset charset) {
        Reader r = new Reader(payload, charset);
        byte kind = r.readByte();
        switch (kind) {
            case KIND_OK:
                return ResultPacket.ok(r.readLong(), r.readString());
            case KIND_QUERY: {
                int colCount = r.readInt();
                List<String> columns = new ArrayList<>(colCount);
                List<String> types = new ArrayList<>(colCount);
                for (int i = 0; i < colCount; i++) {
                    columns.add(r.readString());
                    types.add(r.readString());
                }
                int rowCount = r.readInt();
                List<Object[]> rows = new ArrayList<>(rowCount);
                for (int i = 0; i < rowCount; i++) {
                    int valCount = r.readInt();
                    Object[] row = new Object[valCount];
                    for (int k = 0; k < valCount; k++) {
                        row[k] = readValue(r);
                    }
                    rows.add(row);
                }
                return ResultPacket.query(columns, types, rows);
            }
            case KIND_ERROR: {
                int line = r.readInt();
                int col = r.readInt();
                String msg = r.readString();
                // P29：尾部错误码为可选项（旧服务端无该字段时按 0/通用码）
                int code = r.remaining() >= 4 ? r.readInt() : 0;
                return ResultPacket.error(line, col, msg, code);
            }
            default:
                throw new IllegalArgumentException("unknown result kind byte: " + kind);
        }
    }

    // ==================== 握手（P14 连接级字符集） ====================

    /** 编码握手请求 payload：{@code [int magic LE][int len][charset 名 UTF-8]}。 */
    public static byte[] handshakeRequest(String charsetName) {
        byte[] name = charsetName.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream(8 + name.length);
        writeInt(out, HANDSHAKE_MAGIC);
        writeInt(out, name.length);
        out.write(name, 0, name.length);
        return out.toByteArray();
    }

    /** 该帧 payload 是否为握手帧（以 {@value #HANDSHAKE_MAGIC} 魔数开头）。 */
    public static boolean isHandshake(byte[] payload) {
        return payload.length >= 4 && ByteUtil.bytesToInt(payload, 0) == HANDSHAKE_MAGIC;
    }

    /** 从握手 payload 解析客户端请求的字符集名（UTF-8 文本）。P17：校验长度字段边界，防越界读。 */
    public static String parseHandshakeCharset(byte[] payload) {
        if (payload.length < 8) {
            throw new IllegalArgumentException("malformed handshake payload: too short (" + payload.length + " bytes)");
        }
        int len = ByteUtil.bytesToInt(payload, 4);
        if (len < 0 || 8 + len > payload.length) {
            throw new IllegalArgumentException("malformed handshake payload: length field " + len
                    + " exceeds payload of " + payload.length + " bytes");
        }
        return new String(payload, 8, len, StandardCharsets.UTF_8);
    }

    // ==================== 值编码 ====================

    private static void writeValue(ByteArrayOutputStream out, Object v) {
        writeValue(out, v, StandardCharsets.UTF_8);
    }

    private static void writeValue(ByteArrayOutputStream out, Object v, Charset charset) {
        if (v == null) {
            out.write(TAG_NULL);
        } else if (v instanceof Long) {
            out.write(TAG_LONG);
            writeLong(out, (Long) v);
        } else if (v instanceof Integer) {
            out.write(TAG_LONG);
            writeLong(out, (Integer) v); // 兼容整型：按 Long 编码
        } else if (v instanceof Double) {
            out.write(TAG_DOUBLE);
            writeLong(out, Double.doubleToLongBits((Double) v));
        } else if (v instanceof Float) {
            out.write(TAG_DOUBLE);
            writeLong(out, Double.doubleToLongBits((Float) v));
        } else if (v instanceof String) {
            out.write(TAG_STRING);
            writeString(out, (String) v, charset);
        } else if (v instanceof byte[]) {
            out.write(TAG_BYTES);
            writeBytes(out, (byte[]) v);
        } else if (v instanceof Boolean) {
            out.write(TAG_BOOLEAN);
            out.write((Boolean) v ? 1 : 0);
        } else {
            // 兜底：任何其它类型按 String 编码（display 值），解码端得到 String
            out.write(TAG_STRING);
            writeString(out, String.valueOf(v), charset);
        }
    }

    private static Object readValue(Reader r) {
        byte tag = r.readByte();
        switch (tag) {
            case TAG_NULL:
                return null;
            case TAG_LONG:
                return r.readLong();
            case TAG_DOUBLE:
                return Double.longBitsToDouble(r.readLong());
            case TAG_STRING:
                return r.readString();
            case TAG_BYTES:
                return r.readBytes();
            case TAG_BOOLEAN:
                return r.readByte() != 0;
            default:
                throw new IllegalArgumentException("unknown value tag: " + tag);
        }
    }

    // ==================== 内部写入 ====================

    private static void writeInt(ByteArrayOutputStream out, int v) {
        out.write(ByteUtil.intToBytes(v), 0, 4);
    }

    private static void writeLong(ByteArrayOutputStream out, long v) {
        out.write(ByteUtil.longToBytes(v), 0, 8);
    }

    private static void writeBytes(ByteArrayOutputStream out, byte[] b) {
        writeInt(out, b.length);
        out.write(b, 0, b.length);
    }

    private static void writeString(ByteArrayOutputStream out, String s) {
        writeString(out, s, StandardCharsets.UTF_8);
    }

    private static void writeString(ByteArrayOutputStream out, String s, Charset charset) {
        writeBytes(out, strictEncode(s, charset));
    }

    /** 只读游标：小端读取 byte[]；字符串按连接字符集解码。所有读取做边界校验（P17）。 */
    private static final class Reader {
        private final byte[] buf;
        private final Charset charset;
        private int pos;

        Reader(byte[] buf, Charset charset) {
            this.buf = buf;
            this.charset = charset;
        }

        /** 剩余可读字节数（P29：用于兼容读取可选的尾部错误码）。 */
        int remaining() {
            return buf.length - pos;
        }

        /** 校验可读 n 字节；不足（含负数长度）抛协议异常——防 NegativeArraySizeException/OOM/越界读。 */
        private void require(int n) {
            if (n < 0 || pos + n > buf.length) {
                throw new IllegalArgumentException("protocol payload truncated: expected " + n
                        + " byte(s) at offset " + pos + ", remaining " + (buf.length - pos));
            }
        }

        byte readByte() {
            require(1);
            return buf[pos++];
        }

        int readInt() {
            require(4);
            int v = ByteUtil.bytesToInt(buf, pos);
            pos += 4;
            return v;
        }

        long readLong() {
            require(8);
            long v = ByteUtil.bytesToLong(buf, pos);
            pos += 8;
            return v;
        }

        byte[] readBytes() {
            int len = readInt();
            require(len);
            byte[] b = new byte[len];
            System.arraycopy(buf, pos, b, 0, len);
            pos += len;
            return b;
        }

        String readString() {
            byte[] b = readBytes();
            return strictDecode(b, 0, b.length, charset);
        }
    }
}
