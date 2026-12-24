package cordis.timer;

/**
 * 定时器后端，对应浏览器 / Node 的 {@code setTimeout / setInterval} 与
 * {@code performance.now()}。生产环境用 {@link RealScheduler}，
 * 测试里可以换成可手动推进的假时钟。
 */
public interface Scheduler {
    /** 安排 {@code callback} 在 {@code delay} 毫秒后执行一次，返回可传给 {@link #clearTimeout} 的句柄。 */
    Object setTimeout(Runnable callback, long delay);

    /** 安排 {@code callback} 每 {@code delay} 毫秒执行一次，返回可传给 {@link #clearInterval} 的句柄。 */
    Object setInterval(Runnable callback, long delay);

    /** 取消一个尚未触发的超时。 */
    void clearTimeout(Object handle);

    /** 停止一个间隔。 */
    void clearInterval(Object handle);

    /** 单调时钟，单位毫秒；节流用它计算剩余时间。 */
    long now();
}
