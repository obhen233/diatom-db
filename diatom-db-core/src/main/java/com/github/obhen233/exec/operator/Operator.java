package com.github.obhen233.exec.operator;

import com.github.obhen233.exec.Tuple;
import com.github.obhen233.exec.TupleSchema;

/**
 * 拉取式（Volcano 模型）算子接口：{@code open → (next)* → close}。
 * <p>
 * {@link #next()} 无更多行返回 null；每个算子暴露输出元组模式 {@link #schema()}，
 * 供上层（星号展开 / 列解析）使用。
 */
public interface Operator {

    /** 打开算子（分配游标 / 预计算）。可重入（再次 open 重置状态）。 */
    void open();

    /** 取下一行；无更多行返回 null。 */
    Tuple next();

    /** 关闭并释放资源（游标等）。 */
    void close();

    /** 输出元组模式。 */
    TupleSchema schema();
}
