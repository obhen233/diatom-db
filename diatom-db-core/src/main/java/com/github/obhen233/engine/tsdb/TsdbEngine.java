package com.github.obhen233.engine.tsdb;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.common.Log;
import com.github.obhen233.engine.Cursor;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.Filter;
import com.github.obhen233.engine.ListCursor;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.AofLog;
import com.github.obhen233.engine.row.RowCodec;
import com.github.obhen233.storage.wal.WalEntry;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import org.slf4j.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 时序引擎 {@code tsdb}（P34 时序任务，SPI 第一个外部示例引擎）。
 * <p>
 * 面向时间序列场景：主键 = 时间戳（INT/BIGINT 列），内存按时间有序索引（{@link TreeMap}），
 * 追加写落在热尾部（追加优化），支持按表保留策略（{@code RETENTION n}）与降采样
 * （{@code DOWNSAMPLE m}）。经 {@code META-INF/services/...EngineProvider} SPI 自动注册，
 * {@code CREATE TABLE ... ENGINE=tsdb [RETENTION n] [DOWNSAMPLE m]} 即插即用。
 * <ul>
 *   <li><b>追加写优化（时间序索引）</b>：{@link TableState#rows} 按解码后的时间戳升序（时间序）；
 *       单调递增的写入命中热尾部为「追加」（O(1) 摊销），乱序写也支持但记为 out-of-order；
 *       全表扫描天然按时间序返回（流式读取无需排序）。</li>
 *   <li><b>保留策略</b>：{@code RETENTION n} = 只保留最近 {@code n} 个时间单位（{@code ts >= 最新ts - n}）；
 *       写入时惰性清理过期行（{@code headMap.clear}）。</li>
 *   <li><b>降采样</b>：{@code DOWNSAMPLE m} = 已完结时间桶 {@code floor(ts/m)} 每桶只保留最大
 *       ts 的样本（latest-per-bucket，模拟冷区压缩）；当前（最新）桶保持全分辨率。</li>
 * </ul>
 * 持久化 = 追加式 AOF（{@code dbPath/tsdb.aof}，{@link AofLog}/{@link RowCodec}，崩溃容忍 torn tail）；
 * 表选项目录（{@code dbPath/tsdb-options.bin}，原子重写）存每表 RETENTION/DOWNSAMPLE，供重启恢复。
 * 引擎为内存型（无事务/MVCC/二级索引），写方法粗粒度同步保证 AOF 顺序与内存一致。
 */
public final class TsdbEngine implements StorageEngine {

    /** 引擎名（SPI Provider 与 SQL ENGINE= 使用）。 */
    public static final String ENGINE_NAME = "tsdb";

    private static final Logger LOG = Log.get(TsdbEngine.class);

    private static final String AOF_FILE = "tsdb.aof";
    private static final String OPTIONS_FILE = "tsdb-options.bin";
    private static final String OPTIONS_TMP = "tsdb-options.bin.tmp";
    private static final int OPTIONS_MAGIC = 0x5444424F; // "TDBO"
    private static final int OPTIONS_VERSION = 1;

    /** 表状态：schema + 时间序行表（键 = 解码后的时间戳）+ 保留/降采样配置 + 追加统计。 */
    private static final class TableState {
        /** 可能为 null（AOF 重放 CREATE_TABLE 前由 options 目录预建）。 */
        Schema schema;
        final long retention;
        final long downsample;
        /** 时间序索引：ts（升序）→ 行。 */
        final NavigableMap<Long, Row> rows = new TreeMap<>();
        /** 追加写次数（ts ≥ 当前最大 ts）。 */
        long appendCount;
        /** 乱序写次数（ts < 当前最大 ts）。 */
        long oooCount;
        /** 已降采样到的最高桶下界（Long.MIN_VALUE = 尚未降采样）。 */
        long lastSealedFloor = Long.MIN_VALUE;

        TableState(Schema schema, long retention, long downsample) {
            this.schema = schema;
            this.retention = retention;
            this.downsample = downsample;
        }
    }

    private final Map<String, TableState> tables = new HashMap<>();
    private final AtomicLong lsn = new AtomicLong();
    private Path dbPath;
    private AofLog aof;

    // ==================== 元数据 ====================

    @Override
    public String engineName() {
        return ENGINE_NAME;
    }

    @Override
    public String ddl() {
        return "tsdb: append-optimized time-series engine (time-ordered index, retention, downsampling)";
    }

    @Override
    public Path dataDirectory() {
        return dbPath;
    }

    // ==================== 生命周期 ====================

    @Override
    public void open(EngineContext ctx) throws IOException {
        this.dbPath = ctx.dbPath();
        if (dbPath == null) {
            throw new IllegalArgumentException("tsdb requires a dbPath");
        }
        Files.createDirectories(dbPath);
        restore();
        LOG.info("tsdb engine opened at {}", dbPath);
    }

    @Override
    public synchronized void close() throws IOException {
        if (aof != null) {
            aof.force();
            aof.close();
            aof = null;
        }
        tables.clear();
    }

    @Override
    public synchronized void flush() throws IOException {
        if (aof != null) {
            aof.force();
        }
    }

    /** 检查点 = 强制 AOF 落盘（AOF 为唯一持久源，无快照）。 */
    @Override
    public synchronized void checkpoint() throws IOException {
        if (aof != null) {
            aof.force();
        }
    }

    /** 恢复：表选项目录 + 全量 AOF 重放 + 重做保留/降采样维护。 */
    @Override
    public synchronized void restore() throws IOException {
        tables.clear();
        loadOptions();
        Path log = dbPath.resolve(AOF_FILE);
        long maxLsn = 0;
        if (Files.exists(log)) {
            for (WalEntry e : AofLog.readAll(log, 0)) {
                applyWal(e);
                maxLsn = Math.max(maxLsn, e.lsn());
            }
        }
        lsn.set(maxLsn);
        // 清理 options 目录里 AOF 未重建的表（崩溃窗口：options 已写、AOF CREATE_TABLE 未落盘）
        tables.values().removeIf(s -> s.schema == null);
        // 重放把被保留策略删除的行又插回来，须重做维护收敛到最新保留/降采样状态
        for (TableState s : tables.values()) {
            if (!s.rows.isEmpty()) {
                maintain(s, s.rows.lastKey());
            }
        }
        this.aof = new AofLog(log, true);
    }

    // ==================== DDL ====================

    @Override
    public void createTable(Schema schema) {
        createTable(schema, (Map<String, String>) null);
    }

    /** P34：带通用表选项建表（RETENTION/DOWNSAMPLE；其它引擎走默认忽略）。 */
    @Override
    public void createTable(Schema schema, String engineName, Map<String, String> options) {
        validateEngineName(engineName);
        createTable(schema, options);
    }

    /** 建表：校验时间戳主键 → 登记状态 → WAL 追加 CREATE_TABLE → 持久化选项目录。 */
    public void createTable(Schema schema, Map<String, String> options) {
        rejectPartitioned(schema);
        if (!schema.hasPrimaryKey()) {
            throw new IllegalArgumentException("tsdb requires a primary key (the time column)");
        }
        Schema.Column pk = schema.column(schema.primaryKeyIndex());
        if (pk.type() != DataType.BIGINT && pk.type() != DataType.INT) {
            throw new IllegalArgumentException(
                    "tsdb requires an INT or BIGINT primary key, got " + pk.type());
        }
        if (schema.hasConstraints()) {
            throw new IllegalArgumentException(
                    "tsdb does not support constraints (unique/foreign key/partition)");
        }
        String name = normalize(schema.tableName());
        long retention = parseLongOption(options, "retention");
        long downsample = parseLongOption(options, "downsample");
        if (tables.putIfAbsent(name, new TableState(schema, retention, downsample)) != null) {
            throw new IllegalArgumentException("table already exists: " + name);
        }
        try {
            aof.append(WalEntry.createTable(lsn.incrementAndGet(), name, RowCodec.encodeSchema(schema)));
            saveOptions();
        } catch (IOException e) {
            throw new UncheckedIOException("tsdb createTable failed", e);
        }
    }

    @Override
    public synchronized void dropTable(String table) {
        String name = normalize(table);
        if (tables.remove(name) == null) {
            throw new IllegalArgumentException("no such table: " + table);
        }
        try {
            aof.append(WalEntry.dropTable(lsn.incrementAndGet(), name));
            saveOptions();
        } catch (IOException e) {
            throw new UncheckedIOException("tsdb dropTable failed", e);
        }
    }

    @Override
    public synchronized void truncate(String table) {
        String name = normalize(table);
        TableState s = require(name);
        try {
            aof.append(WalEntry.truncate(lsn.incrementAndGet(), name));
        } catch (IOException e) {
            throw new UncheckedIOException("tsdb truncate failed", e);
        }
        s.rows.clear();
        s.appendCount = 0;
        s.oooCount = 0;
        s.lastSealedFloor = Long.MIN_VALUE;
    }

    @Override
    public Schema schema(String table) {
        TableState s = tables.get(normalize(table));
        return s == null ? null : s.schema;
    }

    @Override
    public List<String> tableNames() {
        List<String> names = new ArrayList<>();
        for (Map.Entry<String, TableState> e : tables.entrySet()) {
            if (e.getValue().schema != null) {
                names.add(e.getKey());
            }
        }
        Collections.sort(names);
        return names;
    }

    // ==================== DML ====================

    @Override
    public synchronized void insert(String table, Row row) throws IOException {
        TableState s = require(normalize(table));
        long ts = tsOf(row.pk(), pkType(s));
        if (s.rows.containsKey(ts)) {
            throw new IllegalArgumentException("duplicate primary key: " + row.pk());
        }
        // WAL-first：先追加（缓冲，flush 落盘），再改内存 —— 崩溃后 AOF 重放幂等
        aof.append(WalEntry.insert(lsn.incrementAndGet(), normalize(table), row.pk().bytes(), RowCodec.encodeRow(row)));
        if (s.rows.isEmpty()) {
            s.appendCount++;
        } else if (ts >= s.rows.lastKey()) {
            s.appendCount++;
        } else {
            s.oooCount++;
        }
        s.rows.put(ts, row);
        if (s.downsample > 0 && !s.rows.isEmpty()) {
            long newestFloor = bucketFloor(s.downsample, s.rows.lastKey());
            // 乱序写入已完结（冷）桶：立即重坍缩该桶，保「每桶最大 ts」不变式
            if (bucketFloor(s.downsample, ts) < newestFloor) {
                reCollapseBucket(s, bucketFloor(s.downsample, ts));
            }
        }
        maintain(s, s.rows.lastKey());
    }

    @Override
    public synchronized void update(String table, PK pk, Row row) throws IOException {
        TableState s = require(normalize(table));
        long ts = tsOf(row.pk(), pkType(s));
        if (!s.rows.containsKey(ts)) {
            throw new IllegalArgumentException("no such primary key: " + pk);
        }
        aof.append(WalEntry.update(lsn.incrementAndGet(), normalize(table), row.pk().bytes(), RowCodec.encodeRow(row)));
        s.rows.put(ts, row);
    }

    @Override
    public synchronized void delete(String table, PK pk) throws IOException {
        TableState s = require(normalize(table));
        long ts = tsOf(pk, pkType(s));
        if (!s.rows.containsKey(ts)) {
            throw new IllegalArgumentException("no such primary key: " + pk);
        }
        aof.append(WalEntry.delete(lsn.incrementAndGet(), normalize(table), pk.bytes()));
        s.rows.remove(ts);
    }

    @Override
    public synchronized Row get(String table, PK pk) {
        TableState s = tables.get(normalize(table));
        if (s == null || s.schema == null) {
            return null;
        }
        return s.rows.get(tsOf(pk, pkType(s)));
    }

    @Override
    public synchronized Cursor scan(String table, Filter filter) {
        return new ListCursor(snapshot(normalize(table)), filter);
    }

    @Override
    public synchronized Cursor scan(String table, List<String> columns, Filter filter) {
        Schema schema = require(normalize(table)).schema;
        return new ListCursor(snapshot(normalize(table)), filter, projection(schema, columns));
    }

    // ==================== 事务/版本 ====================

    @Override
    public long currentVersion() {
        return lsn.get();
    }

    @Override
    public void applyWal(WalEntry entry) {
        String name = normalize(entry.table());
        switch (entry.type()) {
            case CREATE_TABLE: {
                TableState s = tables.get(name);
                Schema schema = RowCodec.decodeSchema(entry.value());
                if (s == null) {
                    tables.put(name, new TableState(schema, 0, 0));
                } else {
                    s.schema = schema; // options 目录已预建状态，补齐 schema
                }
                break;
            }
            case DROP_TABLE:
                tables.remove(name);
                break;
            case TRUNCATE: {
                TableState tt = tables.get(name);
                if (tt != null) {
                    tt.rows.clear();
                    tt.lastSealedFloor = Long.MIN_VALUE;
                }
                break;
            }
            case INSERT:
            case UPDATE: {
                TableState ts = tables.get(name);
                if (ts != null && ts.schema != null && entry.value() != null) {
                    Row row = RowCodec.decodeRow(entry.value());
                    ts.rows.put(tsOf(row.pk(), pkType(ts)), row);
                }
                break;
            }
            case DELETE: {
                TableState td = tables.get(name);
                if (td != null && td.schema != null && entry.key() != null) {
                    td.rows.remove(tsOf(new PK(entry.key()), pkType(td)));
                }
                break;
            }
            default:
                // tsdb 不产生事务边界/索引/ALTER 等记录
        }
    }

    // ==================== 统计 ====================

    @Override
    public long rowCount(String table) {
        TableState s = tables.get(normalize(table));
        return s == null ? 0 : s.rows.size();
    }

    @Override
    public long dataSize(String table) {
        TableState s = tables.get(normalize(table));
        if (s == null) {
            return 0;
        }
        long bytes = 0;
        for (Row r : s.rows.values()) {
            bytes += 64;
            for (int i = 0; i < r.size(); i++) {
                byte[] v = r.get(i);
                bytes += v == null ? 1 : v.length;
            }
        }
        return bytes;
    }

    // ==================== 时序特性（引擎特定，测试/工具可见） ====================

    /** 追加写次数（时间序尾部命中）。 */
    public long appendCount(String table) {
        TableState s = tables.get(normalize(table));
        return s == null ? 0 : s.appendCount;
    }

    /** 乱序写次数（ts 小于当前最大 ts）。 */
    public long outOfOrderCount(String table) {
        TableState s = tables.get(normalize(table));
        return s == null ? 0 : s.oooCount;
    }

    /** 表保留窗口（时间单位；0 = 不清理）。 */
    public long retention(String table) {
        TableState s = tables.get(normalize(table));
        return s == null ? 0 : s.retention;
    }

    /** 表降采样桶大小（时间单位；0 = 不降采样）。 */
    public long downsample(String table) {
        TableState s = tables.get(normalize(table));
        return s == null ? 0 : s.downsample;
    }

    // ==================== 维护 ====================

    /** 写入后维护：保留策略清过期 + 降采样收冷桶。 */
    private void maintain(TableState s, long newestTs) {
        if (s.retention > 0 && !s.rows.isEmpty()) {
            long watermark = newestTs - s.retention;
            s.rows.headMap(watermark, false).clear(); // 删除 ts < watermark 的行
        }
        if (s.downsample > 0 && !s.rows.isEmpty()) {
            long newestFloor = bucketFloor(s.downsample, s.rows.lastKey());
            if (newestFloor > s.lastSealedFloor) {
                downsampleCold(s, newestFloor);
                s.lastSealedFloor = newestFloor;
            }
        }
    }

    /** 冷区降采样：所有已完结桶（floor < newestFloor）→ 每桶保留最大 ts 的样本。 */
    private void downsampleCold(TableState s, long newestFloor) {
        List<Long> cold = new ArrayList<>(s.rows.headMap(newestFloor, false).keySet());
        if (cold.isEmpty()) {
            return;
        }
        Map<Long, Row> keep = new HashMap<>(); // floor -> 该桶最大 ts 的行
        for (Long t : cold) {
            // cold 升序迭代，后者（更大 ts）覆盖 → 每桶最终保留最大 ts
            keep.put(bucketFloor(s.downsample, t), s.rows.get(t));
        }
        for (Long t : cold) {
            s.rows.remove(t);
        }
        for (Row r : keep.values()) {
            s.rows.put(tsOf(r.pk(), pkType(s)), r);
        }
    }

    /** 重坍缩单个已完结桶：只保留该桶最大 ts 的样本（乱序写回冷桶时保不变式）。 */
    private void reCollapseBucket(TableState s, long floor) {
        NavigableMap<Long, Row> bucket = s.rows.subMap(floor, true, floor + s.downsample, false);
        if (bucket.isEmpty()) {
            return;
        }
        List<Long> keys = new ArrayList<>(bucket.keySet());
        long maxTs = keys.get(keys.size() - 1);
        for (Long t : keys) {
            if (t != maxTs) {
                s.rows.remove(t);
            }
        }
    }

    // ==================== 选项目录 / AOF 工具 ====================

    /** 读取表选项目录：预建空状态（schema 由 AOF CREATE_TABLE 补齐）。 */
    private void loadOptions() throws IOException {
        Path f = dbPath.resolve(OPTIONS_FILE);
        if (!Files.exists(f)) {
            return;
        }
        byte[] data = Files.readAllBytes(f);
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteUtil.DEFAULT_ORDER);
        if (buf.remaining() < 12 || buf.getInt() != OPTIONS_MAGIC || buf.getInt() != OPTIONS_VERSION) {
            throw new IllegalStateException("corrupt tsdb options file: " + f);
        }
        int count = buf.getInt();
        for (int i = 0; i < count; i++) {
            String table = getString(buf);
            long retention = buf.getLong();
            long downsample = buf.getLong();
            tables.put(table, new TableState(null, retention, downsample));
        }
    }

    /** 原子重写表选项目录（临时文件 + fsync + rename，同 SequenceFile）。 */
    private void saveOptions() throws IOException {
        Files.createDirectories(dbPath);
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        putInt(out, OPTIONS_MAGIC);
        putInt(out, OPTIONS_VERSION);
        putInt(out, tables.size());
        List<String> names = new ArrayList<>(tables.keySet());
        Collections.sort(names);
        for (String t : names) {
            TableState s = tables.get(t);
            putString(out, t);
            putLong(out, s.retention);
            putLong(out, s.downsample);
        }
        Path tmp = dbPath.resolve(OPTIONS_TMP);
        try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            ch.write(ByteBuffer.wrap(out.toByteArray()));
            ch.force(true);
        }
        Files.move(tmp, dbPath.resolve(OPTIONS_FILE),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    // ==================== 内部 ====================

    private static String normalize(String table) {
        return table == null ? null : table.toLowerCase(Locale.ROOT);
    }

    private TableState require(String name) {
        TableState s = tables.get(name);
        if (s == null) {
            throw new IllegalArgumentException("no such table: " + name);
        }
        return s;
    }

    /** 主键解码为时间戳（INT/BIGINT 小端字节）。 */
    private static long tsOf(PK pk, DataType pkType) {
        byte[] b = pk.bytes();
        switch (pkType) {
            case BIGINT:
                return ByteUtil.bytesToLong(b, 0);
            case INT:
                return ByteUtil.bytesToInt(b, 0);
            default:
                throw new IllegalArgumentException("tsdb requires an INT/BIGINT primary key");
        }
    }

    private static DataType pkType(TableState s) {
        return s.schema.column(s.schema.primaryKeyIndex()).type();
    }

    /** 时间桶下界（负数 ts 经 floorDiv 也正确）。 */
    private static long bucketFloor(long bucket, long ts) {
        return Math.floorDiv(ts, bucket) * bucket;
    }

    private static long parseLongOption(Map<String, String> options, String key) {
        if (options == null) {
            return 0;
        }
        String v = options.get(key);
        if (v == null) {
            return 0;
        }
        long x = Long.parseLong(v);
        if (x < 0) {
            throw new IllegalArgumentException("tsdb " + key + " must be >= 0");
        }
        return x;
    }

    /** 行快照（时间序升序；游标构造后不受后续写入影响）。 */
    private List<Row> snapshot(String table) {
        return new ArrayList<>(require(table).rows.values());
    }

    /** 投影列索引；columns null = 全列。 */
    private static int[] projection(Schema schema, List<String> columns) {
        if (columns == null) {
            return null;
        }
        int[] out = new int[columns.size()];
        for (int i = 0; i < columns.size(); i++) {
            int idx = schema.indexOf(columns.get(i));
            if (idx < 0) {
                throw new IllegalArgumentException("no such column: " + columns.get(i));
            }
            out[i] = idx;
        }
        return out;
    }

    private static String getString(ByteBuffer buf) {
        int len = buf.getInt();
        if (len < 0 || buf.remaining() < len) {
            throw new IllegalStateException("corrupt tsdb options file");
        }
        byte[] b = new byte[len];
        buf.get(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    private static void putInt(ByteArrayOutputStream out, int v) {
        byte[] b = ByteUtil.intToBytes(v);
        out.write(b, 0, b.length);
    }

    private static void putLong(ByteArrayOutputStream out, long v) {
        byte[] b = ByteUtil.longToBytes(v);
        out.write(b, 0, b.length);
    }

    private static void putString(ByteArrayOutputStream out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        putInt(out, b.length);
        out.write(b, 0, b.length);
    }
}
