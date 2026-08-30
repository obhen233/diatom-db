package com.github.obhen233.sql.opt;

import com.github.obhen233.sql.NameUtil;
import com.github.obhen233.sql.TokenType;
import com.github.obhen233.sql.ast.BetweenExpr;
import com.github.obhen233.sql.ast.BinaryExpr;
import com.github.obhen233.sql.ast.CaseExpr;
import com.github.obhen233.sql.ast.ColumnRefExpr;
import com.github.obhen233.sql.ast.Expression;
import com.github.obhen233.sql.ast.FuncCallExpr;
import com.github.obhen233.sql.ast.InExpr;
import com.github.obhen233.sql.ast.IsExpr;
import com.github.obhen233.sql.ast.UnaryExpr;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 优化规则工具（P17）：合取子句拆分、谓词表引用分析、等值连接识别。
 * <p>
 * 谓词分类依据：子句引用的表限定名集合 —— 单表 → 下推；双表等值（col=col）→ 连接边；
 * 含无限定列或跨表非等值 → 残留（连接后过滤，语义等价于内连接情形）。
 */
public final class Rule {

    private Rule() {
    }

    /** 把表达式按 AND 拆分为合取子句（顶层 AND 树扁平化）。 */
    public static List<Expression> splitConjuncts(Expression e) {
        if (e == null) {
            return Collections.emptyList();
        }
        List<Expression> out = new ArrayList<>();
        collect(e, out);
        return out;
    }

    private static void collect(Expression e, List<Expression> out) {
        if (e instanceof BinaryExpr && ((BinaryExpr) e).op() == TokenType.AND) {
            collect(((BinaryExpr) e).left(), out);
            collect(((BinaryExpr) e).right(), out);
        } else {
            out.add(e);
        }
    }

    /**
     * 表达式引用的表限定名集合（{@link ColumnRefExpr#table()}）。
     * <p>
     * 出现无限定列引用时返回含空串占位 {@code ""}（表示「无法静态判定表归属」，调用方
     * 应把该谓词视为残留，交由连接后 FilterOp 以完整 schema 求值）。
     */
    public static Set<String> tableRefs(Expression e) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        walk(e, set);
        return set;
    }

    private static void walk(Expression e, Set<String> set) {
        if (e instanceof ColumnRefExpr) {
            String t = ((ColumnRefExpr) e).table();
            set.add(t == null ? "" : t);
        } else if (e instanceof BinaryExpr) {
            walk(((BinaryExpr) e).left(), set);
            walk(((BinaryExpr) e).right(), set);
        } else if (e instanceof UnaryExpr) {
            walk(((UnaryExpr) e).operand(), set);
        } else if (e instanceof FuncCallExpr) {
            for (Expression a : ((FuncCallExpr) e).args()) {
                walk(a, set);
            }
        } else if (e instanceof BetweenExpr) {
            BetweenExpr b = (BetweenExpr) e;
            walk(b.value(), set);
            walk(b.low(), set);
            walk(b.high(), set);
        } else if (e instanceof IsExpr) {
            walk(((IsExpr) e).operand(), set);
        } else if (e instanceof InExpr) {
            InExpr in = (InExpr) e;
            walk(in.value(), set);
            for (Expression item : in.list()) {
                walk(item, set);
            }
            // IN 子查询列引用属其自身作用域，不降入（EXISTS 同理）
        } else if (e instanceof CaseExpr) {
            CaseExpr c = (CaseExpr) e;
            if (c.base() != null) {
                walk(c.base(), set);
            }
            for (CaseExpr.When w : c.whens()) {
                walk(w.when(), set);
                walk(w.then(), set);
            }
            if (c.elseExpr() != null) {
                walk(c.elseExpr(), set);
            }
        }
        // LiteralExpr / StarExpr 无列引用
    }

    /** 子句是否「恰好引用单个表」（无限定列或零列引用均不算）。 */
    public static boolean referencesSingleTable(Expression e) {
        Set<String> refs = tableRefs(e);
        return refs.size() == 1 && !refs.contains("");
    }

    /**
     * 等值连接谓词：EQ 且两侧都是列引用、各带限定表、且两表不同。
     * <p>
     * 两侧须限定表名（无限定列无法在重排序前静态判定归属，不作连接边，归残留）。
     * #59：表名按 {@link NameUtil#localName} 归一化（db 限定列引用 {@code db.t.col} 与
     * {@code t.alias} 本地表名比较），限定引用同样能落到连接边。
     */
    public static boolean isEquiJoin(Expression e) {
        if (!(e instanceof BinaryExpr)) {
            return false;
        }
        BinaryExpr b = (BinaryExpr) e;
        if (b.op() != TokenType.EQ) {
            return false;
        }
        if (!(b.left() instanceof ColumnRefExpr) || !(b.right() instanceof ColumnRefExpr)) {
            return false;
        }
        ColumnRefExpr l = (ColumnRefExpr) b.left();
        ColumnRefExpr r = (ColumnRefExpr) b.right();
        return l.table() != null && r.table() != null
                && !NameUtil.localName(l.table()).equalsIgnoreCase(NameUtil.localName(r.table()));
    }

    /**
     * 「列 = 常量」谓词的列引用：EQ 且一侧为限定列、另一侧非列引用。列表名匹配 alias
     * （null 表名视为匹配）；不符合返回 null。供点查探测 / 列统计 NDV 提取共用。
     */
    public static ColumnRefExpr eqConstColumn(Expression e, String alias) {
        if (!(e instanceof BinaryExpr)) {
            return null;
        }
        BinaryExpr b = (BinaryExpr) e;
        if (b.op() != TokenType.EQ) {
            return null;
        }
        ColumnRefExpr col = null;
        if (b.left() instanceof ColumnRefExpr && !(b.right() instanceof ColumnRefExpr)) {
            col = (ColumnRefExpr) b.left();
        } else if (b.right() instanceof ColumnRefExpr && !(b.left() instanceof ColumnRefExpr)) {
            col = (ColumnRefExpr) b.right();
        }
        if (col == null) {
            return null;
        }
        if (col.table() != null && !col.table().equalsIgnoreCase(alias)) {
            return null;
        }
        return col;
    }

    /** 取谓词中属于指定表的列引用；无匹配返回 null。 #59：表名按 localName 归一化（db 限定列引用也能命中探针列）。 */
    public static ColumnRefExpr columnRefFor(Expression e, String alias) {
        if (!(e instanceof BinaryExpr)) {
            return null;
        }
        BinaryExpr b = (BinaryExpr) e;
        if (!(b.left() instanceof ColumnRefExpr) || !(b.right() instanceof ColumnRefExpr)) {
            return null;
        }
        ColumnRefExpr l = (ColumnRefExpr) b.left();
        ColumnRefExpr r = (ColumnRefExpr) b.right();
        if (l.table() != null && NameUtil.localName(l.table()).equalsIgnoreCase(alias)) {
            return l;
        }
        if (r.table() != null && NameUtil.localName(r.table()).equalsIgnoreCase(alias)) {
            return r;
        }
        return null;
    }
}
