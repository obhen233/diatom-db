package com.github.obhen233.engine;

import java.util.Iterator;
import java.util.List;

/**
 * 基于 {@link List} 快照的扫描游标：逐行过 {@link Filter}，支持列投影。
 * <p>
 * 构造时传入的行列表在构造瞬间即被固定为快照（引擎内部使用 {@code new ArrayList<>(map.values())}），
 * 游标生命周期内不受后续写入影响。
 */
public final class ListCursor implements Cursor {

    private final Iterator<Row> iterator;
    private final Filter filter;
    /** 投影列索引数组；null 表示全列。 */
    private final int[] projection;
    private Row current;

    public ListCursor(List<Row> rows, Filter filter) {
        this(rows, filter, null);
    }

    public ListCursor(List<Row> rows, Filter filter, int[] projection) {
        this.iterator = rows.iterator();
        this.filter = filter == null ? Filter.all() : filter;
        this.projection = projection == null ? null : projection.clone();
    }

    @Override
    public boolean next() {
        while (iterator.hasNext()) {
            Row r = iterator.next();
            if (filter.matches(r)) {
                current = project(r);
                return true;
            }
        }
        current = null;
        return false;
    }

    @Override
    public Row row() {
        return current;
    }

    @Override
    public void close() {
    }

    /** 应用投影；无投影返回原行。 */
    private Row project(Row r) {
        if (projection == null) {
            return r;
        }
        byte[][] vals = new byte[projection.length][];
        for (int i = 0; i < projection.length; i++) {
            vals[i] = r.get(projection[i]);
        }
        return new Row(r.pk(), vals);
    }
}
