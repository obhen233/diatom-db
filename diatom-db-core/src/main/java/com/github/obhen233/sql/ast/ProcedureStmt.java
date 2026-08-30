package com.github.obhen233.sql.ast;

import com.github.obhen233.type.DataType;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 存储过程 / 存储函数语句（P21）：{@code CREATE [PROCEDURE|FUNCTION] name(params)
 * [RETURNS type] body} / {@code DROP [PROCEDURE|FUNCTION] name}。
 * <p>
 * 参数方向 IN/OUT/INOUT（函数默认 IN）；{@code FUNCTION} 须 {@code RETURNS type}，体为
 * {@code RETURN expr} 单语句或 {@code BEGIN...END} 复合块；{@code PROCEDURE} 体为复合块。
 * 函数体（RETURN 表达式）经 {@code FunctionRegistry.register} 注册为可调用标量函数（UDF），
 * 过程体经解释器经 {@code CALL} 执行。
 */
public final class ProcedureStmt extends Statement {

    /** 对象种类。 */
    public enum Kind { PROCEDURE, FUNCTION }

    /** 操作。 */
    public enum Action { CREATE, DROP }

    /** 参数方向。 */
    public enum Direction { IN, OUT, INOUT }

    /** 参数：名称 + 方向 + 类型。 */
    public static final class Param {
        private final String name;
        private final Direction direction;
        private final DataType type;

        public Param(String name, Direction direction, DataType type) {
            if (name == null || type == null) {
                throw new IllegalArgumentException("param name/type must be non-null");
            }
            this.name = name.toLowerCase(Locale.ROOT);
            this.direction = direction == null ? Direction.IN : direction;
            this.type = type;
        }

        public String name() {
            return name;
        }

        public Direction direction() {
            return direction;
        }

        public DataType type() {
            return type;
        }

        @Override
        public String toString() {
            return direction + " " + name + " " + type;
        }
    }

    private final Action action;
    private final Kind kind;
    private final String name;
    private final List<Param> params;
    private final DataType returnType; // FUNCTION 的 RETURNS type；PROCEDURE null
    private final Statement body;      // CREATE 的体（BlockStmt / ReturnStmt）；DROP null

    /** CREATE：kind + name + params + (function) returnType + body。 */
    public ProcedureStmt(Kind kind, String name, List<Param> params, DataType returnType, Statement body) {
        this(Action.CREATE, kind, name, params, returnType, body);
    }

    /** DROP：kind + name。 */
    public ProcedureStmt(Action action, Kind kind, String name) {
        this(action, kind, name, Collections.<Param>emptyList(), null, null);
    }

    private ProcedureStmt(Action action, Kind kind, String name, List<Param> params,
                          DataType returnType, Statement body) {
        if (action == null || kind == null || name == null) {
            throw new IllegalArgumentException("action/kind/name must be non-null");
        }
        this.action = action;
        this.kind = kind;
        this.name = name.toLowerCase(Locale.ROOT);
        this.params = params == null ? Collections.<Param>emptyList()
                : Collections.unmodifiableList(new ArrayList<>(params));
        this.returnType = returnType;
        this.body = body;
    }

    public Action action() {
        return action;
    }

    public Kind kind() {
        return kind;
    }

    /** 对象名（规范化小写）。 */
    public String name() {
        return name;
    }

    public List<Param> params() {
        return params;
    }

    /** FUNCTION 的返回类型；PROCEDURE null。 */
    public DataType returnType() {
        return returnType;
    }

    /** 体（BlockStmt 或 ReturnStmt）；DROP null。 */
    public Statement body() {
        return body;
    }

    @Override
    public String toString() {
        if (action == Action.DROP) {
            return "DROP " + kind + " " + name;
        }
        StringBuilder sb = new StringBuilder("CREATE ").append(kind).append(' ').append(name).append('(');
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(params.get(i));
        }
        sb.append(')');
        if (returnType != null) {
            sb.append(" RETURNS ").append(returnType);
        }
        sb.append(' ').append(body);
        return sb.toString();
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("ProcedureStmt[action=").append(action).append(", kind=").append(kind)
                .append(", name=").append(name)
                .append(returnType == null ? "" : ", returns=" + returnType)
                .append("]\n");
        for (Param p : params) {
            pad(sb, depth + 1);
            sb.append("Param ").append(p).append('\n');
        }
        if (body != null) {
            body.appendTree(sb, depth + 1);
        }
    }
}
