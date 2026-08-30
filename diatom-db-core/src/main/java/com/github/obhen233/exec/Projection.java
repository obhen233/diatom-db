package com.github.obhen233.exec;

import com.github.obhen233.sql.ast.Expression;
import com.github.obhen233.type.CharsetCodec;
import com.github.obhen233.type.collation.Collation;
import com.github.obhen233.type.collation.Collations;

/**
 * 投影项：单个 SELECT 项展开后的（表达式, 输出列名, 输出类型名, 排序规则）。
 * <p>
 * 星号（{@code *}/{@code t.*}）在构建投影时按来源模式展开为逐列 {@link Expression}，
 * 故执行期只见具体的表达式。类型名为显示用（如 {@code "INT"}、{@code "VARCHAR"}），
 * 推导不出的计算列为空串。排序规则（P14）：DISTINCT 按列 collation 判等，非二进制 collation
 * 时经 {@link Values#equals(Object, Object, Collation)} 判定。
 */
public final class Projection {

    /** 单个投影项。 */
    public static final class Item {
        public final Expression expr;
        public final String name;
        public final String typeName; // 可为空串
        /** 列排序规则（P14；null → 默认二进制 UTF-8）。 */
        public final Collation collation;

        public Item(Expression expr, String name, String typeName) {
            this(expr, name, typeName, null);
        }

        public Item(Expression expr, String name, String typeName, Collation collation) {
            this.expr = expr;
            this.name = name;
            this.typeName = typeName == null ? "" : typeName;
            this.collation = collation != null ? collation
                    : Collations.binary(CharsetCodec.DEFAULT_CHARSET);
        }
    }

    private Projection() {
    }
}
