package com.github.obhen233.shard;

import com.github.obhen233.common.Log;
import com.github.obhen233.engine.Cursor;
import com.github.obhen233.engine.Row;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;

/**
 * 顺序拼接游标（P18-B）：把多个分片扫描游标按序串成逻辑单游标——跨分片查询/JOIN/聚合/
 * ORDER BY 经 Executor 算子透明工作。
 * <p>
 * 资源安全：{@link #next()} 耗尽当前子游标即关闭它（防消费方提前停止时磁盘游标泄漏）；
 * {@link #close()} 关闭全部子游标（已关闭的幂等）。
 */
public final class ConcatCursor implements Cursor {

    private static final Logger LOG = Log.get(ConcatCursor.class);

    private final List<Cursor> cursors;
    private int index;
    private Cursor current;

    public ConcatCursor(List<Cursor> cursors) {
        this.cursors = new ArrayList<>(cursors);
        this.current = this.cursors.isEmpty() ? null : this.cursors.get(0);
    }

    @Override
    public boolean next() {
        while (current != null) {
            if (current.next()) {
                return true;
            }
            closeAt(index);
            index++;
            current = index < cursors.size() ? cursors.get(index) : null;
        }
        return false;
    }

    @Override
    public Row row() {
        return current == null ? null : current.row();
    }

    /** 关闭全部子游标（幂等；已耗尽关闭的重复 close 无害）。 */
    @Override
    public void close() {
        for (int i = 0; i < cursors.size(); i++) {
            closeAt(i);
        }
    }

    private void closeAt(int i) {
        Cursor c = cursors.get(i);
        if (c != null) {
            try {
                c.close();
            } catch (RuntimeException e) {
                LOG.warn("concat cursor: close sub-cursor #{} failed: {}", i, e.toString());
            }
        }
    }
}
