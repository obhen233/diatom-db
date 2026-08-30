package com.github.obhen233.engine.hotcold;

/**
 * 后台降级写回（P27 热冷分离）：极薄包装，{@link #runOnce()} 委托给引擎的
 * {@code runTieredWriteback()}（TTL/LRU 逐出脏写回冷区）。
 * <p>
 * 无 scheduler 时引擎在 get/put 机会性直接调用引擎方法（不经本类）。
 */
public final class TieredWriteback implements Runnable {

    private final Runnable action;

    public TieredWriteback(Runnable action) {
        this.action = action;
    }

    /** scheduler 周期调用入口。 */
    public void runOnce() {
        action.run();
    }

    @Override
    public void run() {
        runOnce();
    }
}
