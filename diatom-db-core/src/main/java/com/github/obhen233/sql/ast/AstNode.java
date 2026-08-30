package com.github.obhen233.sql.ast;

import java.util.List;

/**
 * AST 节点基类：{@link #toString} 单行紧凑表示（子节点括号嵌套），
 * {@link #toStringTree} 缩进树形表示（便于调试）。
 */
public abstract class AstNode {

    /** 单行紧凑表示（如 {@code (id = 1)}）。 */
    @Override
    public abstract String toString();

    /** 缩进树形表示：一行一个节点，子节点缩进。 */
    public final String toStringTree() {
        StringBuilder sb = new StringBuilder();
        appendTree(sb, 0);
        return sb.toString();
    }

    /** 树形输出（子类实现：先输出本节点，再缩进输出子节点）。 */
    protected abstract void appendTree(StringBuilder sb, int depth);

    protected static void pad(StringBuilder sb, int depth) {
        for (int i = 0; i < depth; i++) {
            sb.append("  ");
        }
    }

    protected static void appendTreeList(StringBuilder sb, int depth, List<? extends AstNode> nodes) {
        for (AstNode n : nodes) {
            n.appendTree(sb, depth + 1);
        }
    }

    protected static String join(List<? extends AstNode> nodes, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < nodes.size(); i++) {
            if (i > 0) {
                sb.append(sep);
            }
            sb.append(nodes.get(i));
        }
        return sb.toString();
    }
}
