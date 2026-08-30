package com.github.obhen233.type.constraint;

/**
 * 外键级联动作（P26）：父表行删除/更新时对子表的处理方式。
 * <ul>
 *   <li>{@code CASCADE} —— 级联删除/更新子表对应行；</li>
 *   <li>{@code SET NULL} —— 子表外键列置 NULL（子表列须可空，建表时校验）；</li>
 *   <li>{@code RESTRICT} —— 拒绝父表操作（存在引用时抛错）。</li>
 * </ul>
 */
public enum FkAction {
    CASCADE, SET_NULL, RESTRICT
}
