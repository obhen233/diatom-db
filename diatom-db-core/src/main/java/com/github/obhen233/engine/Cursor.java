package com.github.obhen233.engine;

/**
 * 扫描游标：{@link #next()} 前进到下一行（有匹配返回 true），{@link #row()} 取当前行。
 * 调用方应保证最终 {@link #close()}（自动可关闭）。
 */
public interface Cursor extends AutoCloseable {

    /** 前进到下一行；返回 false 表示扫描结束。 */
    boolean next();

    /** 当前行；仅在 {@link #next()} 返回 true 后有效。 */
    Row row();

    /** 释放游标资源。 */
    @Override
    void close();

    /** 空游标（无行）。 */
    static Cursor empty() {
        return new Cursor() {
            @Override
            public boolean next() {
                return false;
            }

            @Override
            public Row row() {
                return null;
            }

            @Override
            public void close() {
            }
        };
    }
}
