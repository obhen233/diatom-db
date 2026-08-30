package com.github.obhen233.storage.wal;

/**
 * 日志记录（WAL/AOF 共用）。P4 作为 row_mem 的 AOF 记录；P5 扩展为完整事务 WAL 记录。
 * <p>
 * 字段：{@link Type 类型} + LSN + 事务号（{@code txId}，非事务记录为 -1）+ 表名 + 键 + 新值 + 旧值。
 * 值语义随类型而定：
 * <ul>
 *   <li>INSERT/UPDATE：{@code value} 为完整新数据（如 {@code RowCodec.encodeRow}），DELETE 的 value 为 null；</li>
 *   <li>undoValue（前像）：UPDATE 为旧值、DELETE 为被删旧值、INSERT 为 null —— 供事务回滚（反向补偿）使用；</li>
 *   <li>BEGIN/COMMIT/ABORT：仅携带 txId 与 lsn（事务边界）。</li>
 * </ul>
 * 编码采用手写字节格式（见 {@code RowCodec.encodeWalEntry}），禁用 Java 原生序列化。
 * <p>
 * 事务语义（no-steal）：数据层在提交前不落盘未提交变更；恢复时只重放**已提交**事务的变更
 * （{@link Recovery} 提交集过滤），未提交/中止事务被排除即等效于回滚。undoValue 用于运行期
 * ABORT 的反向补偿（撤销内存中的未提交变更）。
 */
public final class WalEntry {

    /** 记录类型。 */
    public enum Type {
        INSERT, UPDATE, DELETE,
        /** 表结构变更（AOF 重建表结构用）；CREATE 的 value = 编码后的 Schema。 */
        CREATE_TABLE, DROP_TABLE,
        /** 事务边界。 */
        BEGIN, COMMIT, ABORT,
        /** 索引变更（P6 二级索引；P22 起 value 携带索引定义，供 WAL 权威恢复重建）。 */
        CREATE_INDEX, DROP_INDEX,
        /** P22 完整 DDL：TRUNCATE（清数据保结构）/ ALTER_TABLE（key=ops、value=新 schema、undo=旧 schema）/
         *  RENAME_TABLE（table=旧名、value=新名）。 */
        TRUNCATE, ALTER_TABLE, RENAME_TABLE
    }

    private final Type type;
    private final long lsn;
    private final long txId;
    private final String table;
    private final byte[] key;
    private final byte[] value;
    private final byte[] undoValue;

    private WalEntry(Type type, long txId, long lsn, String table, byte[] key, byte[] value, byte[] undoValue) {
        this.type = type;
        this.txId = txId;
        this.lsn = lsn;
        this.table = table;
        this.key = key;
        this.value = value;
        this.undoValue = undoValue;
    }

    // ==================== 工厂 ====================

    /** 通用工厂（含 txId 与 undo 前像）。 */
    public static WalEntry of(Type type, long txId, long lsn, String table, byte[] key, byte[] value, byte[] undoValue) {
        return new WalEntry(type, txId, lsn, table, key, value, undoValue);
    }

    // ---- 非事务记录（txId = -1，P4 AOF 风格） ----

    public static WalEntry of(Type type, long lsn, String table, byte[] key, byte[] value) {
        return new WalEntry(type, -1, lsn, table, key, value, null);
    }

    public static WalEntry insert(long lsn, String table, byte[] key, byte[] value) {
        return new WalEntry(Type.INSERT, -1, lsn, table, key, value, null);
    }

    public static WalEntry update(long lsn, String table, byte[] key, byte[] value) {
        return new WalEntry(Type.UPDATE, -1, lsn, table, key, value, null);
    }

    public static WalEntry delete(long lsn, String table, byte[] key) {
        return new WalEntry(Type.DELETE, -1, lsn, table, key, null, null);
    }

    public static WalEntry createTable(long lsn, String table, byte[] schemaBytes) {
        return new WalEntry(Type.CREATE_TABLE, -1, lsn, table, null, schemaBytes, null);
    }

    public static WalEntry dropTable(long lsn, String table) {
        return new WalEntry(Type.DROP_TABLE, -1, lsn, table, null, null, null);
    }

    /** 建二级索引（P22 起）：value = {@code RowCodec.encodeIndexDef(indexName, column)}，供 WAL 权威恢复重建。 */
    public static WalEntry createIndex(long lsn, String table, byte[] indexDef) {
        return new WalEntry(Type.CREATE_INDEX, -1, lsn, table, null, indexDef, null);
    }

    /** 删二级索引（P22 起）：value = 索引名 UTF-8。 */
    public static WalEntry dropIndex(long lsn, String table, byte[] indexName) {
        return new WalEntry(Type.DROP_INDEX, -1, lsn, table, null, indexName, null);
    }

    // ---- P22 完整 DDL ----

    /** TRUNCATE TABLE：清空表数据，保留结构（无载荷）。 */
    public static WalEntry truncate(long lsn, String table) {
        return new WalEntry(Type.TRUNCATE, -1, lsn, table, null, null, null);
    }

    /** ALTER TABLE：key=ops 编码、value=新 schema 编码、undoValue=旧 schema 编码（重放时幂等判定）。 */
    public static WalEntry alterTable(long lsn, String table, byte[] ops, byte[] newSchema, byte[] oldSchema) {
        return new WalEntry(Type.ALTER_TABLE, -1, lsn, table, ops, newSchema, oldSchema);
    }

    /** RENAME TABLE：table=旧名（规范化）、value=新名 UTF-8 字节。 */
    public static WalEntry renameTable(long lsn, String oldName, byte[] newName) {
        return new WalEntry(Type.RENAME_TABLE, -1, lsn, oldName, null, newName, null);
    }

    // ---- 事务记录 ----

    public static WalEntry begin(long txId, long lsn) {
        return new WalEntry(Type.BEGIN, txId, lsn, null, null, null, null);
    }

    public static WalEntry commit(long txId, long lsn) {
        return new WalEntry(Type.COMMIT, txId, lsn, null, null, null, null);
    }

    public static WalEntry abort(long txId, long lsn) {
        return new WalEntry(Type.ABORT, txId, lsn, null, null, null, null);
    }

    /** 事务内 INSERT：undo = 删除该键（undoValue 为 null）。 */
    public static WalEntry txInsert(long txId, long lsn, String table, byte[] key, byte[] value) {
        return new WalEntry(Type.INSERT, txId, lsn, table, key, value, null);
    }

    /** 事务内 UPDATE：undoValue = 变更前旧值。 */
    public static WalEntry txUpdate(long txId, long lsn, String table, byte[] key, byte[] value, byte[] undoValue) {
        return new WalEntry(Type.UPDATE, txId, lsn, table, key, value, undoValue);
    }

    /** 事务内 DELETE：undoValue = 被删旧值（回滚时重新插入）。 */
    public static WalEntry txDelete(long txId, long lsn, String table, byte[] key, byte[] undoValue) {
        return new WalEntry(Type.DELETE, txId, lsn, table, key, null, undoValue);
    }

    // ==================== 访问器 ====================

    public Type type() {
        return type;
    }

    public long lsn() {
        return lsn;
    }

    /** 事务号；非事务记录为 -1。 */
    public long txId() {
        return txId;
    }

    public boolean isTransactional() {
        return txId >= 0;
    }

    public boolean isBegin() {
        return type == Type.BEGIN;
    }

    public boolean isCommit() {
        return type == Type.COMMIT;
    }

    public boolean isAbort() {
        return type == Type.ABORT;
    }

    public String table() {
        return table;
    }

    public byte[] key() {
        return key;
    }

    /** 新值（redo 数据）。 */
    public byte[] value() {
        return value;
    }

    /** 旧值（undo 前像；INSERT 为 null）。 */
    public byte[] undoValue() {
        return undoValue;
    }

    @Override
    public String toString() {
        return "WalEntry{" + type + ", txId=" + txId + ", lsn=" + lsn + ", table=" + table + '}';
    }
}
