package com.github.obhen233.exec;

import com.github.obhen233.sql.NameUtil;
import com.github.obhen233.sql.ast.ColumnRefExpr;
import com.github.obhen233.type.CharsetCodec;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.collation.Collation;
import com.github.obhen233.type.collation.Collations;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 元组模式：声明 Tuple 各列所属来源表（别名）、列名与类型。
 * <p>
 * 列解析规则：{@code table.column} 限定列查 {@link #indexOf(String, String)}；
 * 未限定列 {@link #indexOfColumn(String)} 在列名唯一时可用，重名（多表 Join 场景）返回
 * {@link #AMBIGUOUS}（调用方抛「ambiguous column」）。
 */
public final class TupleSchema {

    /** indexOfColumn 返回 -2 表示列名重名（歧义）。 */
    public static final int AMBIGUOUS = -2;

    /** 列元信息。 */
    public static final class Col {
        /** 来源表别名（未限定/计算列可为 null）。 */
        public final String table;
        /** 列名。 */
        public final String column;
        /** 列类型（计算列可为 null）。 */
        public final DataType type;
        /** 列字符集（P14；默认 UTF-8）。 */
        public final Charset charset;
        /** 列排序规则（P14；默认二进制）。 */
        public final Collation collation;

        public Col(String table, String column, DataType type) {
            this(table, column, type, CharsetCodec.DEFAULT_CHARSET,
                    Collations.binary(CharsetCodec.DEFAULT_CHARSET));
        }

        /** 全参构造（P14）：字符集 + 排序规则（collation null → 二进制，绑定 charset）。 */
        public Col(String table, String column, DataType type, Charset charset, Collation collation) {
            this.table = table;
            this.column = column;
            this.type = type;
            this.charset = charset != null ? charset : CharsetCodec.DEFAULT_CHARSET;
            this.collation = collation != null ? collation
                    : Collations.binary(this.charset);
        }

        @Override
        public String toString() {
            return (table == null ? "" : table + ".") + column;
        }
    }

    private final List<Col> cols;
    /** 限定名（小写 "table.column"）→ 索引。 */
    private final Map<String, Integer> byQualified = new HashMap<>();
    /** 列名（小写）→ 索引；重名则不收录（indexOfColumn 据此判定歧义）。 */
    private final Map<String, Integer> byName = new HashMap<>();

    public TupleSchema(List<Col> cols) {
        this.cols = Collections.unmodifiableList(new ArrayList<>(cols));
        Map<String, Integer> seen = new HashMap<>();
        for (int i = 0; i < this.cols.size(); i++) {
            Col c = this.cols.get(i);
            if (c.table != null && c.column != null) {
                byQualified.put(key(c.table, c.column), i);
            }
            if (c.column != null) {
                String k = c.column.toLowerCase(Locale.ROOT);
                if (seen.containsKey(k)) {
                    byName.remove(k); // 重名：从唯一索引移除 → 歧义
                } else {
                    seen.put(k, i);
                    byName.put(k, i);
                }
            }
        }
    }

    public int size() {
        return cols.size();
    }

    public Col col(int i) {
        return cols.get(i);
    }

    public List<Col> cols() {
        return cols;
    }

    /** 限定列解析：{@code table.column} 忽略大小写；无匹配返回 -1。 */
    public int indexOf(String table, String column) {
        Integer idx = byQualified.get(key(table, column));
        if (idx == null && table != null && table.indexOf('.') >= 0) {
            // #59：db 限定列引用（db.t.col）→ 本地表名（t）回退——元组模式列以「别名」登记
            // （ScanOp 用 sourceAlias 本地名），连接键/谓词/投影的 db 限定引用按本地表名命中。
            idx = byQualified.get(key(NameUtil.localName(table), column));
        }
        return idx == null ? -1 : idx;
    }

    /**
     * 未限定列解析：列名唯一返回索引，重名返回 {@link #AMBIGUOUS}，不存在返回 -1。
     */
    public int indexOfColumn(String column) {
        Integer idx = byName.get(column == null ? null : column.toLowerCase(Locale.ROOT));
        return idx == null ? -1 : idx;
    }

    /** 列引用解析（Join 算子连接键用）：限定列查 {@link #indexOf}；未限定列 {@link #indexOfColumn}，
     *  歧义（{@link #AMBIGUOUS}）视作不可解析返回 -1——Join 算子取「可用键」时不猜歧义列。 */
    public int indexOfRef(ColumnRefExpr ref) {
        if (ref.table() != null) {
            return indexOf(ref.table(), ref.column());
        }
        int idx = indexOfColumn(ref.column());
        return idx == AMBIGUOUS ? -1 : idx;
    }

    /** 连接两个模式（左列在前）。 */
    public static TupleSchema concat(TupleSchema left, TupleSchema right) {
        List<Col> all = new ArrayList<>(left.size() + right.size());
        all.addAll(left.cols);
        all.addAll(right.cols);
        return new TupleSchema(all);
    }

    private static String key(String table, String column) {
        return table.toLowerCase(Locale.ROOT) + "." + column.toLowerCase(Locale.ROOT);
    }

    /** 空模式（无列；INSERT 表达式求值用）。 */
    public static TupleSchema empty() {
        return new TupleSchema(Collections.<Col>emptyList());
    }
}
