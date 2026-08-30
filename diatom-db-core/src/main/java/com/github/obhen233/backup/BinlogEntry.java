package com.github.obhen233.backup;

import com.github.obhen233.common.ByteUtil;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * binlog 记录 —— 一条**已提交变更**（提交后变更流，P20）。
 * <p>
 * 与崩溃恢复 WAL 的区别：WAL 记录所有变更（含未提交事务，先写日志后写数据）；
 * binlog 只记已提交变更（面向备份/复制/闪回）。一条 binlog 记录携带：
 * <ul>
 *   <li>{@code lsn}：**binlog 自持单调位点**（由 {@link BinlogManager} 分配，与引擎 WAL/AOF
 *       LSN 独立——mix 下多引擎共享同一 binlog，必须统一位点空间）；</li>
 *   <li>{@code commitTs}：提交 wall-clock 时间戳（毫秒）。同一事务的所有变更共享同一
 *       commitTs（PITR/闪回按时间过滤时事务原子性成立）；</li>
 *   <li>{@code type/table/key/value}：表 + 主键 + **变更后行镜像**（DELETE 的 value 为 null；
 *       DDL 记录 value 携带载荷如编码 schema/索引定义）；</li>
 *   <li>{@code undoValue}：**变更前行镜像**（INSERT 为 null）——WAL 风格前像，供闪回
 *       （FLASHBACK TABLE）反向补偿 UPDATE/DELETE。</li>
 * </ul>
 * 编码采用手写字节格式（小端，对齐 {@link ByteUtil}）：{@code [byte type][long lsn][long commitTs]
 * [field table][field key][field value][field undoValue]}，field = {@code [int len][data]}，
 * {@code len=-1} 表示 null。禁用 Java 原生序列化。
 */
public final class BinlogEntry {

    /** 已提交变更类型。 */
    public enum Type {
        INSERT, UPDATE, DELETE,
        /** DDL（自动提交；value 载荷见各工厂注释）。 */
        CREATE_TABLE, DROP_TABLE, TRUNCATE, ALTER_TABLE, RENAME_TABLE, CREATE_INDEX, DROP_INDEX
    }

    private final Type type;
    private final long lsn;
    private final long commitTs;
    private final String table;
    private final byte[] key;
    private final byte[] value;
    private final byte[] undoValue;

    private BinlogEntry(Type type, long lsn, long commitTs, String table, byte[] key, byte[] value, byte[] undoValue) {
        this.type = type;
        this.lsn = lsn;
        this.commitTs = commitTs;
        this.table = table;
        this.key = key;
        this.value = value;
        this.undoValue = undoValue;
    }

    /** 通用工厂。 */
    public static BinlogEntry of(Type type, long lsn, long commitTs, String table,
                                 byte[] key, byte[] value, byte[] undoValue) {
        return new BinlogEntry(type, lsn, commitTs, table, key, value, undoValue);
    }

    /** INSERT：value = 变更后整行（{@code RowCodec.encodeRow}）。 */
    public static BinlogEntry insert(long lsn, long commitTs, String table, byte[] key, byte[] value) {
        return new BinlogEntry(Type.INSERT, lsn, commitTs, table, key, value, null);
    }

    /** UPDATE：value = 新行、undoValue = 旧行（闪回用）。 */
    public static BinlogEntry update(long lsn, long commitTs, String table, byte[] key, byte[] value, byte[] undoValue) {
        return new BinlogEntry(Type.UPDATE, lsn, commitTs, table, key, value, undoValue);
    }

    /** DELETE：value=null、undoValue = 被删旧行（闪回重插用）。 */
    public static BinlogEntry delete(long lsn, long commitTs, String table, byte[] key, byte[] undoValue) {
        return new BinlogEntry(Type.DELETE, lsn, commitTs, table, key, null, undoValue);
    }

    // ---- DDL 工厂（value 载荷对齐 WAL 记录） ----

    /**
     * CREATE_TABLE：value = {@link #encodeCreateTablePayload(byte[], String)}（schema + 目标引擎名）。
     * 引擎名供 mix 恢复时把表路由回原子引擎；非 mix 引擎可为 null。
     */
    public static BinlogEntry createTable(long lsn, long commitTs, String table, byte[] schemaBytes, String engineName) {
        return new BinlogEntry(Type.CREATE_TABLE, lsn, commitTs, table, null,
                encodeCreateTablePayload(schemaBytes, engineName), null);
    }

    /** CREATE_TABLE value 编码：{@code [field schemaBytes][field engineName]}。 */
    public static byte[] encodeCreateTablePayload(byte[] schemaBytes, String engineName) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        putField(out, schemaBytes);
        putField(out, engineName == null ? null : engineName.getBytes(UTF8));
        return out.toByteArray();
    }

    /** 从 CREATE_TABLE value 解码 schema 编码字节。 */
    public static byte[] decodeSchemaFromCreateTable(byte[] value) {
        ByteBuffer buf = ByteBuffer.wrap(value).order(ByteUtil.DEFAULT_ORDER);
        return getField(buf);
    }

    /** 从 CREATE_TABLE value 解码目标引擎名（记录无引擎名时为 null）。 */
    public static String decodeEngineNameFromCreateTable(byte[] value) {
        ByteBuffer buf = ByteBuffer.wrap(value).order(ByteUtil.DEFAULT_ORDER);
        getField(buf); // 跳过 schema
        byte[] nameBytes = getField(buf);
        return nameBytes == null ? null : new String(nameBytes, UTF8);
    }

    public static BinlogEntry dropTable(long lsn, long commitTs, String table) {
        return new BinlogEntry(Type.DROP_TABLE, lsn, commitTs, table, null, null, null);
    }

    public static BinlogEntry truncate(long lsn, long commitTs, String table) {
        return new BinlogEntry(Type.TRUNCATE, lsn, commitTs, table, null, null, null);
    }

    /** ALTER_TABLE：key=ops、value=新 schema、undoValue=旧 schema（对齐 WalEntry.alterTable）。 */
    public static BinlogEntry alterTable(long lsn, long commitTs, String table, byte[] ops, byte[] newSchema, byte[] oldSchema) {
        return new BinlogEntry(Type.ALTER_TABLE, lsn, commitTs, table, ops, newSchema, oldSchema);
    }

    /** RENAME_TABLE：table=旧名、value=新名 UTF-8。 */
    public static BinlogEntry renameTable(long lsn, long commitTs, String oldName, byte[] newName) {
        return new BinlogEntry(Type.RENAME_TABLE, lsn, commitTs, oldName, null, newName, null);
    }

    /** CREATE_INDEX：value = {@code RowCodec.encodeIndexDef}。 */
    public static BinlogEntry createIndex(long lsn, long commitTs, String table, byte[] indexDef) {
        return new BinlogEntry(Type.CREATE_INDEX, lsn, commitTs, table, null, indexDef, null);
    }

    /** DROP_INDEX：value = 索引名 UTF-8。 */
    public static BinlogEntry dropIndex(long lsn, long commitTs, String table, byte[] indexName) {
        return new BinlogEntry(Type.DROP_INDEX, lsn, commitTs, table, null, indexName, null);
    }

    // ==================== 访问器 ====================

    public Type type() {
        return type;
    }

    /** binlog 单调位点。 */
    public long lsn() {
        return lsn;
    }

    /** 提交 wall-clock 时间戳（毫秒）。 */
    public long commitTs() {
        return commitTs;
    }

    public String table() {
        return table;
    }

    public byte[] key() {
        return key;
    }

    /** 变更后行镜像（DELETE 为 null）。 */
    public byte[] value() {
        return value;
    }

    /** 变更前行镜像（INSERT 为 null；闪回补偿用）。 */
    public byte[] undoValue() {
        return undoValue;
    }

    @Override
    public String toString() {
        return "BinlogEntry{" + type + ", lsn=" + lsn + ", commitTs=" + commitTs + ", table=" + table + '}';
    }

    // ==================== 编解码 ====================

    /**
     * 编码载荷：{@code [byte type][long lsn][long commitTs][field table][field key][field value][field undoValue]}。
     * 帧头（长度/CRC）由 {@link BinlogWriter} 负责。
     */
    public byte[] encode() {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        out.write(type.ordinal());
        putLong(out, lsn);
        putLong(out, commitTs);
        putField(out, table == null ? null : table.getBytes(UTF8));
        putField(out, key);
        putField(out, value);
        putField(out, undoValue);
        return out.toByteArray();
    }

    /** 解码载荷（恰好一条记录）。 */
    public static BinlogEntry decode(byte[] payload) {
        ByteBuffer buf = ByteBuffer.wrap(payload).order(ByteUtil.DEFAULT_ORDER);
        Type type = Type.values()[buf.get()];
        long lsn = buf.getLong();
        long commitTs = buf.getLong();
        byte[] tableBytes = getField(buf);
        String table = tableBytes == null ? null : new String(tableBytes, UTF8);
        byte[] key = getField(buf);
        byte[] value = getField(buf);
        byte[] undoValue = getField(buf);
        return new BinlogEntry(type, lsn, commitTs, table, key, value, undoValue);
    }

    private static final java.nio.charset.Charset UTF8 = java.nio.charset.StandardCharsets.UTF_8;

    private static void putField(ByteArrayOutputStream out, byte[] data) {
        if (data == null) {
            putInt(out, -1);
            return;
        }
        putInt(out, data.length);
        out.write(data, 0, data.length);
    }

    private static void putInt(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    private static void putLong(ByteArrayOutputStream out, long v) {
        for (int i = 0; i < 8; i++) {
            out.write((int) ((v >>> (8 * i)) & 0xFF));
        }
    }

    private static byte[] getField(ByteBuffer buf) {
        int len = buf.getInt();
        if (len < 0) {
            return null;
        }
        byte[] data = new byte[len];
        buf.get(data);
        return data;
    }
}
