package com.github.obhen233.exec.proc;

import com.github.obhen233.sql.ast.ProcedureStmt;
import com.github.obhen233.sql.ast.Statement;
import com.github.obhen233.type.DataType;

import java.util.List;

/**
 * 存储过程 / 存储函数定义（P21）：从 {@code ProcedureStmt}（CREATE）提取的可执行定义。
 * <p>
 * 过程体为 {@code BlockStmt}（BEGIN...END），函数体为 {@code ReturnStmt} 或含 RETURN 的块；
 * 参数含方向（IN/OUT/INOUT）与类型。持久化于 {@code procedures.bin}（以 CREATE 语句文本
 * 存储，重启重解析重建）。
 */
public final class Procedure {

    private final ProcedureStmt.Kind kind;
    private final String name;
    private final List<ProcedureStmt.Param> params;
    private final DataType returnType; // FUNCTION 的 RETURNS type；PROCEDURE null
    private final Statement body;

    public Procedure(ProcedureStmt stmt) {
        this.kind = stmt.kind();
        this.name = stmt.name();
        this.params = stmt.params();
        this.returnType = stmt.returnType();
        this.body = stmt.body();
    }

    public ProcedureStmt.Kind kind() {
        return kind;
    }

    public String name() {
        return name;
    }

    public List<ProcedureStmt.Param> params() {
        return params;
    }

    public DataType returnType() {
        return returnType;
    }

    public Statement body() {
        return body;
    }

    /** 是否为存储函数（可作 UDF 注册）。 */
    public boolean isFunction() {
        return kind == ProcedureStmt.Kind.FUNCTION;
    }

    /**
     * 重建可再解析的 CREATE 语句文本（供 {@code procedures.bin} 持久化，重启后
     * {@code Parser.parse(createSql)} 重建定义）。体为块/单语句，经各 AST {@code toString}
     * 渲染，与解析器（parseBlock/parseIf/parseWhile/...）互为逆。
     */
    public String toCreateSql() {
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
}
