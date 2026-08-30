package com.github.obhen233.sql.ast;

/**
 * 表达式树基类：字面量 / 列引用 / 二元运算 / 一元运算 / 函数调用 / 星号。
 * <p>
 * P7 只负责解析与表示；求值（在 Tuple 上计算）留待 P8 {@code ExprEvaluator}。
 */
public abstract class Expression extends AstNode {
}
