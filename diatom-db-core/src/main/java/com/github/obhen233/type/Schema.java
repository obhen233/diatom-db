package com.github.obhen233.type;

import com.github.obhen233.type.constraint.ForeignKeyDef;
import com.github.obhen233.type.constraint.PartitionDef;
import com.github.obhen233.type.constraint.UniqueConstraint;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 表结构：列名 + 类型 + 可空性 + 字符集 + 主键标记 + P26 约束（UNIQUE/外键/分区）。
 */
public final class Schema {

    private final String tableName;
    private final List<Column> columns;
    private final int primaryKeyIndex;
    /** UNIQUE 唯一约束（P26，可为 null = 无）。 */
    private final List<UniqueConstraint> uniques;
    /** FOREIGN KEY 外键（P26，可为 null = 无）。 */
    private final List<ForeignKeyDef> foreignKeys;
    /** PARTITION BY 分区定义（P26，可为 null = 非分区表）。 */
    private final PartitionDef partition;

    public Schema(String tableName, List<Column> columns, int primaryKeyIndex) {
        this(tableName, columns, primaryKeyIndex, null, null, null);
    }

    /** P26 全参构造：携带 UNIQUE / 外键 / 分区约束（均可为 null = 无）。 */
    public Schema(String tableName, List<Column> columns, int primaryKeyIndex,
                  List<UniqueConstraint> uniques, List<ForeignKeyDef> foreignKeys,
                  PartitionDef partition) {
        if (columns == null || columns.isEmpty()) {
            throw new IllegalArgumentException("Schema must have at least one column");
        }
        if (primaryKeyIndex < -1 || primaryKeyIndex >= columns.size()) {
            throw new IllegalArgumentException("Invalid primary key index: " + primaryKeyIndex);
        }
        this.tableName = tableName;
        this.columns = Collections.unmodifiableList(new ArrayList<>(columns));
        this.primaryKeyIndex = primaryKeyIndex;
        this.uniques = uniques == null ? null : Collections.unmodifiableList(new ArrayList<>(uniques));
        this.foreignKeys = foreignKeys == null ? null : Collections.unmodifiableList(new ArrayList<>(foreignKeys));
        this.partition = partition;
    }

    public String tableName() {
        return tableName;
    }

    public List<Column> columns() {
        return columns;
    }

    public int columnCount() {
        return columns.size();
    }

    public Column column(int i) {
        return columns.get(i);
    }

    /** UNIQUE 唯一约束列表（可为 null = 无）。 */
    public List<UniqueConstraint> uniques() {
        return uniques;
    }

    /** 外键定义列表（可为 null = 无）。 */
    public List<ForeignKeyDef> foreignKeys() {
        return foreignKeys;
    }

    /** 分区定义（可为 null = 非分区表）。 */
    public PartitionDef partition() {
        return partition;
    }

    /** 是否存在 P26 约束（UNIQUE/外键/分区任一）。 */
    public boolean hasConstraints() {
        return partition != null || (uniques != null && !uniques.isEmpty())
                || (foreignKeys != null && !foreignKeys.isEmpty());
    }

    /** 按列名查找索引（忽略大小写）；不存在返回 -1。 */
    public int indexOf(String columnName) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).name().equalsIgnoreCase(columnName)) {
                return i;
            }
        }
        return -1;
    }

    public boolean hasPrimaryKey() {
        return primaryKeyIndex >= 0;
    }

    public int primaryKeyIndex() {
        return primaryKeyIndex;
    }

    /** 列定义。 */
    public static final class Column {
        private final String name;
        private final DataType type;
        private final boolean nullable;
        /** 列字符集；仅 VARCHAR 编解码使用，默认 UTF-8（{@link CharsetCodec#DEFAULT_CHARSET}）。 */
        private final Charset charset;
        /** 列排序规则（P14）；默认二进制（{@link com.github.obhen233.type.collation.Collations#binary}），
         *  绑定本列字符集。 */
        private final com.github.obhen233.type.collation.Collation collation;
        /** 声明长度（B10：如 VARCHAR(n) 的 n）；null = 未指定（定长类型/旧数据）。 */
        private final Integer length;

        public Column(String name, DataType type) {
            this(name, type, true);
        }

        public Column(String name, DataType type, boolean nullable) {
            this(name, type, nullable, CharsetCodec.DEFAULT_CHARSET);
        }

        public Column(String name, DataType type, boolean nullable, Charset charset) {
            this(name, type, nullable, charset,
                    com.github.obhen233.type.collation.Collations.binary(charset));
        }

        /** 全参构造（P14）：字符集 + 排序规则（collation null → 二进制，绑定 charset）。 */
        public Column(String name, DataType type, boolean nullable, Charset charset,
                      com.github.obhen233.type.collation.Collation collation) {
            this(name, type, nullable, charset, collation, null);
        }

        /** B10 全参构造：额外携带声明长度（VARCHAR(n) 的 n；null = 未指定）。 */
        public Column(String name, DataType type, boolean nullable, Charset charset,
                      com.github.obhen233.type.collation.Collation collation, Integer length) {
            this.name = name;
            this.type = type;
            this.nullable = nullable;
            this.charset = charset != null ? charset : CharsetCodec.DEFAULT_CHARSET;
            this.collation = collation != null ? collation
                    : com.github.obhen233.type.collation.Collations.binary(this.charset);
            this.length = length;
        }

        public String name() {
            return name;
        }

        public DataType type() {
            return type;
        }

        public boolean nullable() {
            return nullable;
        }

        public Charset charset() {
            return charset;
        }

        /** 列排序规则（P14；永不 null，默认二进制）。 */
        public com.github.obhen233.type.collation.Collation collation() {
            return collation;
        }

        /** 声明长度（B10：VARCHAR(n) 的 n）；null = 未指定。 */
        public Integer length() {
            return length;
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder(name).append(':').append(type);
            if (length != null) {
                sb.append('(').append(length).append(')');
            }
            sb.append(nullable ? "" : " NOT NULL");
            if (!CharsetCodec.DEFAULT_CHARSET.equals(charset)) {
                sb.append(" CHARSET ").append(charset.name());
            }
            if (!com.github.obhen233.type.collation.CollationRegistry.defaultName().equals(collation.name())) {
                sb.append(" COLLATE ").append(collation.name());
            }
            return sb.toString();
        }
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder(tableName).append('(');
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(columns.get(i));
        }
        sb.append(')');
        if (hasPrimaryKey()) {
            sb.append(" PK=").append(columns.get(primaryKeyIndex).name());
        }
        return sb.toString();
    }
}
