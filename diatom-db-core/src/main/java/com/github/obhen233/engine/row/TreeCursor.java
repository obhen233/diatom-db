package com.github.obhen233.engine.row;

import com.github.obhen233.engine.Cursor;
import com.github.obhen233.engine.Filter;
import com.github.obhen233.engine.Row;
import com.github.obhen233.storage.btree.VarBTree;
import com.github.obhen233.storage.btree.VarBTreeCursor;

/**
 * 基于聚簇 B+ 树的范围扫描游标：沿叶子链表流式返回行（不物化全表），逐行过 {@link Filter} + 列投影。
 * <p>
 * 值 = {@code RowCodec.encodeRow}，{@link #next()} 延迟解码；游标只持有树节点的脱钩副本
 * （{@link VarBTreeCursor} 已在读取时立即释放 pin），扫描期间写入本表不保证一致性。
 */
final class TreeCursor implements Cursor {

    private final VarBTreeCursor iter;
    private final Filter filter;
    private final int[] projection;
    private Row current;

    TreeCursor(VarBTree tree, Filter filter, int[] projection) throws java.io.IOException {
        this.iter = tree.scanAll();
        this.filter = filter == null ? Filter.all() : filter;
        this.projection = projection;
    }

    @Override
    public boolean next() {
        while (iter.hasNext()) {
            Row r = RowCodec.decodeRow(iter.next().value());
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
