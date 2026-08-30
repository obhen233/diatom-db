package com.github.obhen233.storage.buffer;

import com.github.obhen233.storage.page.Page;

/**
 * 缓冲池一帧：帧号 + 当前持有的页（可能为 null = 空帧）。
 * <p>
 * pin 计数与脏标记由 {@link Page} 承载（{@link Page#pin()}/{@link Page#unpin()}/{@link Page#isDirty()}）。
 * 一帧同一时刻至多缓存一页；页被逐出后 {@code page} 置 null、帧归还空闲池。
 */
final class BufferFrame {

    final int index;
    Page page;

    BufferFrame(int index) {
        this.index = index;
    }
}
