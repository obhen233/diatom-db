package com.github.obhen233.sql.ast;

import com.github.obhen233.type.DataType;
import com.github.obhen233.type.constraint.ForeignKeyDef;
import com.github.obhen233.type.constraint.PartitionDef;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * CREATE TABLE 语句：{@code CREATE TABLE name (coldef [, coldef ...] [, PRIMARY KEY (col)]
 * [, UNIQUE (col...)] [, FOREIGN KEY (...) REFERENCES ...]) [PARTITION BY ...]}。
 * <p>
 * 列定义：{@code name TYPE [VARCHAR(n)] [NOT NULL] [PRIMARY KEY] [UNIQUE]}；主键可声明在列上，
 * 也可用表级 {@code PRIMARY KEY (col)}（表级优先解析 {@link #primaryKeyColumn()}）。
 * <p>
 * P26 约束：列级 {@code UNIQUE}（{@code ColumnDef#unique()}）、表级 {@code UNIQUE (col...)}
 * （{@link #uniqueKeys()}）、外键（{@link #foreignKeys()}）、分区（{@link #partition()}）。
 */
public final class CreateTableStmt extends Statement {

    private final String table;
    private final List<ColumnDef> columns;
    private final String tablePrimaryKey; // 表级 PRIMARY KEY (col)，可为 null
    private final String defaultCharset;  // 表级 DEFAULT CHARSET=cs，可为 null
    private final String defaultCollation; // 表级 COLLATE=col，可为 null
    private final String engine;          // 表级 ENGINE=name（P24 mix 模式），可为 null=库默认
    /** P26 表级 UNIQUE (col...) 约束列表（每项一列集合）。 */
    private final List<List<String>> uniqueKeys;
    /** P26 外键定义列表（可为 null = 无）。 */
    private final List<ForeignKeyDef> foreignKeys;
    /** P26 分区定义（可为 null = 非分区表）。 */
    private final PartitionDef partition;
    /** P18 分片键列名（{@code SHARD BY <col>}；可为 null = 非分片表）。 */
    private final String shardBy;
    /** P18 分片数（{@code SHARDS <n>}；{@code sharded()} 时 ≥2）。 */
    private final int shardCount;
    /** P34 通用表选项（如 {@code RETENTION n} / {@code DOWNSAMPLE n}；可为 null = 无）。 */
    private final Map<String, String> options;

    public CreateTableStmt(String table, List<ColumnDef> columns, String tablePrimaryKey) {
        this(table, columns, tablePrimaryKey, null, null);
    }

    /** P14 全参构造：携带表级默认字符集/排序规则（未显式指定的列可继承）。 */
    public CreateTableStmt(String table, List<ColumnDef> columns, String tablePrimaryKey,
                           String defaultCharset, String defaultCollation) {
        this(table, columns, tablePrimaryKey, defaultCharset, defaultCollation, null);
    }

    /** P24 全参构造：增表级 ENGINE= 引擎名（mix 模式按表路由；null = 库默认引擎）。 */
    public CreateTableStmt(String table, List<ColumnDef> columns, String tablePrimaryKey,
                           String defaultCharset, String defaultCollation, String engine) {
        this(table, columns, tablePrimaryKey, defaultCharset, defaultCollation, engine,
                null, null, null);
    }

    /** P26 全参构造：增表级 UNIQUE/外键/分区。 */
    public CreateTableStmt(String table, List<ColumnDef> columns, String tablePrimaryKey,
                           String defaultCharset, String defaultCollation, String engine,
                           List<List<String>> uniqueKeys, List<ForeignKeyDef> foreignKeys,
                           PartitionDef partition) {
        this(table, columns, tablePrimaryKey, defaultCharset, defaultCollation, engine,
                uniqueKeys, foreignKeys, partition, null, 0);
    }

    /** P18 全参构造：增 SHARD BY 分片键/分片数（{@code shardBy} null = 非分片表）。 */
    public CreateTableStmt(String table, List<ColumnDef> columns, String tablePrimaryKey,
                           String defaultCharset, String defaultCollation, String engine,
                           List<List<String>> uniqueKeys, List<ForeignKeyDef> foreignKeys,
                           PartitionDef partition, String shardBy, int shardCount) {
        this(table, columns, tablePrimaryKey, defaultCharset, defaultCollation, engine,
                uniqueKeys, foreignKeys, partition, shardBy, shardCount, null);
    }

    /** P33 全参构造：增通用表选项（{@code RETENTION}/{@code DOWNSAMPLE}，可为 null = 无）。 */
    public CreateTableStmt(String table, List<ColumnDef> columns, String tablePrimaryKey,
                           String defaultCharset, String defaultCollation, String engine,
                           List<List<String>> uniqueKeys, List<ForeignKeyDef> foreignKeys,
                           PartitionDef partition, String shardBy, int shardCount,
                           Map<String, String> options) {
        if (table == null || columns == null || columns.isEmpty()) {
            throw new IllegalArgumentException("table and columns must be non-null/non-empty");
        }
        this.table = table;
        this.columns = new ArrayList<>(columns);
        this.tablePrimaryKey = tablePrimaryKey;
        this.defaultCharset = defaultCharset;
        this.defaultCollation = defaultCollation;
        this.engine = engine;
        this.uniqueKeys = uniqueKeys == null ? null : Collections.unmodifiableList(uniqueKeys);
        this.foreignKeys = foreignKeys == null ? null : Collections.unmodifiableList(new ArrayList<>(foreignKeys));
        this.partition = partition;
        this.shardBy = shardBy == null ? null : shardBy.toLowerCase(java.util.Locale.ROOT);
        this.shardCount = shardCount;
        this.options = options == null || options.isEmpty()
                ? null : Collections.unmodifiableMap(new LinkedHashMap<>(options));
    }

    public String table() {
        return table;
    }

    public List<ColumnDef> columns() {
        return columns;
    }

    /** 表级主键列名；无表级约束返回 null。 */
    public String tablePrimaryKey() {
        return tablePrimaryKey;
    }

    /** 表级默认字符集名（P14，可为 null）。 */
    public String defaultCharset() {
        return defaultCharset;
    }

    /** 表级默认排序规则名（P14，可为 null）。 */
    public String defaultCollation() {
        return defaultCollation;
    }

    /** 表级 ENGINE= 引擎名（P24，可为 null = 库默认引擎）。 */
    public String engine() {
        return engine;
    }

    /** 表级 UNIQUE (col...) 约束（P26，可为 null = 无）。 */
    public List<List<String>> uniqueKeys() {
        return uniqueKeys;
    }

    /** 外键定义（P26，可为 null = 无）。 */
    public List<ForeignKeyDef> foreignKeys() {
        return foreignKeys;
    }

    /** 分区定义（P26，可为 null = 非分区表）。 */
    public PartitionDef partition() {
        return partition;
    }

    /** 分片键列名（P18，{@code SHARD BY <col>}；null = 非分片表）。 */
    public String shardBy() {
        return shardBy;
    }

    /** 分片数（P18，{@code SHARDS <n>}；{@code sharded()} 时 ≥2）。 */
    public int shardCount() {
        return shardCount;
    }

    /** 通用表选项（P34，{@code RETENTION}/{@code DOWNSAMPLE}；可为 null = 无）。 */
    public Map<String, String> options() {
        return options;
    }

    /** 是否分片表（P18：声明了 SHARD BY）。 */
    public boolean sharded() {
        return shardBy != null;
    }

    /** 主键列：表级约束优先，其次列级 PRIMARY KEY 标记；无主键返回 null。 */
    public String primaryKeyColumn() {
        if (tablePrimaryKey != null) {
            return tablePrimaryKey;
        }
        for (ColumnDef c : columns) {
            if (c.primaryKey()) {
                return c.name();
            }
        }
        return null;
    }

    /** 列定义。 */
    public static final class ColumnDef extends AstNode {
        private final String name;
        private final DataType type;
        private final Integer length; // VARCHAR(n) 的 n，可为 null
        private final boolean notNull;
        private final boolean primaryKey;
        private final String charset;  // CHARACTER SET/CHARSET 名，可为 null（默认）
        private final String collation; // COLLATE 名，可为 null（默认二进制）
        private final boolean autoIncrement; // AUTO_INCREMENT 列（P23：表隐式序列）
        private final boolean unique; // UNIQUE 列约束（P26：单列唯一）

        public ColumnDef(String name, DataType type, Integer length, boolean notNull, boolean primaryKey) {
            this(name, type, length, notNull, primaryKey, null, null, false, false);
        }

        /** P14 全参构造：携带字符集/排序规则名。 */
        public ColumnDef(String name, DataType type, Integer length, boolean notNull, boolean primaryKey,
                         String charset, String collation) {
            this(name, type, length, notNull, primaryKey, charset, collation, false, false);
        }

        /** P23 全参构造：增 AUTO_INCREMENT 标记。 */
        public ColumnDef(String name, DataType type, Integer length, boolean notNull, boolean primaryKey,
                         String charset, String collation, boolean autoIncrement) {
            this(name, type, length, notNull, primaryKey, charset, collation, autoIncrement, false);
        }

        /** P26 全参构造：增 UNIQUE 列约束标记。 */
        public ColumnDef(String name, DataType type, Integer length, boolean notNull, boolean primaryKey,
                         String charset, String collation, boolean autoIncrement, boolean unique) {
            if (name == null || type == null) {
                throw new IllegalArgumentException("name/type must be non-null");
            }
            this.name = name;
            this.type = type;
            this.length = length;
            this.notNull = notNull;
            this.primaryKey = primaryKey;
            this.charset = charset;
            this.collation = collation;
            this.autoIncrement = autoIncrement;
            this.unique = unique;
        }

        public String name() {
            return name;
        }

        public DataType type() {
            return type;
        }

        /** 变长类型的长度参数（如 VARCHAR(64) 的 64）；无返回 null。 */
        public Integer length() {
            return length;
        }

        public boolean notNull() {
            return notNull;
        }

        public boolean primaryKey() {
            return primaryKey;
        }

        /** 列字符集名（P14，可为 null）。 */
        public String charset() {
            return charset;
        }

        /** 列排序规则名（P14，可为 null）。 */
        public String collation() {
            return collation;
        }

        /** 是否 AUTO_INCREMENT 列（P23，表隐式序列）。 */
        public boolean autoIncrement() {
            return autoIncrement;
        }

        /** 是否 UNIQUE 列约束（P26，单列唯一）。 */
        public boolean unique() {
            return unique;
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder(name).append(' ').append(type);
            if (length != null) {
                sb.append('(').append(length).append(')');
            }
            if (charset != null) {
                sb.append(" CHARACTER SET ").append(charset);
            }
            if (collation != null) {
                sb.append(" COLLATE ").append(collation);
            }
            if (notNull) {
                sb.append(" NOT NULL");
            }
            if (primaryKey) {
                sb.append(" PRIMARY KEY");
            }
            if (autoIncrement) {
                sb.append(" AUTO_INCREMENT");
            }
            if (unique) {
                sb.append(" UNIQUE");
            }
            return sb.toString();
        }

        @Override
        protected void appendTree(StringBuilder sb, int depth) {
            pad(sb, depth);
            sb.append("ColumnDef ").append(toString()).append('\n');
        }
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("CREATE TABLE ").append(table).append(" (");
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(columns.get(i));
        }
        if (tablePrimaryKey != null) {
            sb.append(", PRIMARY KEY (").append(tablePrimaryKey).append(')');
        }
        if (uniqueKeys != null) {
            for (List<String> cols : uniqueKeys) {
                sb.append(", UNIQUE (").append(String.join(", ", cols)).append(')');
            }
        }
        if (foreignKeys != null) {
            for (ForeignKeyDef fk : foreignKeys) {
                sb.append(", ").append(fk);
            }
        }
        sb.append(')');
        if (partition != null) {
            sb.append(' ').append(partition);
        }
        if (defaultCharset != null) {
            sb.append(" DEFAULT CHARSET=").append(defaultCharset);
        }
        if (defaultCollation != null) {
            sb.append(" COLLATE=").append(defaultCollation);
        }
        if (engine != null) {
            sb.append(" ENGINE=").append(engine);
        }
        if (shardBy != null) {
            sb.append(" SHARD BY ").append(shardBy).append(" SHARDS ").append(shardCount);
        }
        if (options != null) {
            for (Map.Entry<String, String> e : options.entrySet()) {
                sb.append(' ').append(e.getKey().toUpperCase(java.util.Locale.ROOT)).append(' ').append(e.getValue());
            }
        }
        return sb.toString();
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("CreateTableStmt[table=").append(table)
                .append(tablePrimaryKey == null ? "" : ", pk=" + tablePrimaryKey)
                .append(defaultCharset == null ? "" : ", charset=" + defaultCharset)
                .append(defaultCollation == null ? "" : ", collate=" + defaultCollation)
                .append(engine == null ? "" : ", engine=" + engine)
                .append(partition == null ? "" : ", partition=" + partition)
                .append(shardBy == null ? "" : ", shardBy=" + shardBy + ", shards=" + shardCount)
                .append(options == null ? "" : ", options=" + options)
                .append("]\n");
        appendTreeList(sb, depth, columns);
        if (uniqueKeys != null) {
            for (List<String> cols : uniqueKeys) {
                pad(sb, depth);
                sb.append("UniqueKey ").append(cols).append('\n');
            }
        }
        if (foreignKeys != null) {
            for (ForeignKeyDef fk : foreignKeys) {
                pad(sb, depth);
                sb.append(fk).append('\n');
            }
        }
    }
}
