package cordis.timer;

import cordis.core.AsyncDisposable;

import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * {@code std:timer} 服务面向使用方的接口。通过 {@code ctx.get(Timer.class)}
 * 取得的是 traced 视图：方法内部注册的副作用属于调用方的 fiber，
 * 调用方卸载时定时器自动清理。
 */
public interface Timer {
    /** 一次异步迭代的结果：{@code done} 为真时迭代结束，{@code value} 为返回值。 */
    final class Step {
        public static final Step VALUE = new Step(false, null);

        public final boolean done;
        public final Object value;

        public Step(boolean done, Object value) {
            this.done = done;
            this.value = value;
        }

        static Step of(boolean done, Object value) {
            return done ? new Step(true, value) : VALUE;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Step)) return false;
            Step step = (Step) o;
            return done == step.done && (value == null ? step.value == null : value.equals(step.value));
        }

        @Override
        public int hashCode() {
            return 31 * (done ? 1231 : 1237) + (value == null ? 0 : value.hashCode());
        }

        @Override
        public String toString() {
            return done ? "{ done: true, value: " + value + " }" : "{ done: false }";
        }
    }

    /** {@link #interval(long)} 返回的异步迭代器，对应 JS 的 {@code AsyncIterableIterator<void>}。 */
    interface Iterator {
        /** 等待下一次触发；调用方被销毁后以 {@code Context has been disposed} 失败。 */
        CompletableFuture<Step> next();

        /** 提前结束迭代，挂起的读取以 {@code done: true, value} 完成。 */
        CompletableFuture<Step> ret(Object value);

        /** 以 {@code reason} 结束迭代，挂起的读取以同一原因失败。 */
        CompletableFuture<Step> thr(Throwable reason);
    }

    /** 节流 / 防抖包装后的函数，附带取消器。 */
    interface Scheduled {
        /** 调用包装后的函数。 */
        void invoke(Object... args);

        /** 取消尚未触发的调用；之后 {@link #invoke} 不再有任何效果。 */
        void dispose();

        /** 便捷写法。 */
        default void run(Object... args) {
            invoke(args);
        }
    }

    /** @deprecated 请改用 {@link #timeout(Runnable, long)}。 */
    @Deprecated
    AsyncDisposable setTimeout(Runnable callback, long delay);

    /** @deprecated 请改用 {@link #interval(Runnable, long)}。 */
    @Deprecated
    AsyncDisposable setInterval(Runnable callback, long delay);

    /** 在 {@code delay} 毫秒后调用 {@code callback} 一次，返回取消该定时器的清理器。 */
    AsyncDisposable timeout(Runnable callback, long delay);

    /** 在 {@code delay} 毫秒后完成；若调用方的 fiber 先被销毁则以 {@code Context has been disposed} 失败。 */
    CompletableFuture<Void> timeout(long delay);

    /** 每 {@code delay} 毫秒调用 {@code callback}，返回停止该间隔的清理器。 */
    AsyncDisposable interval(Runnable callback, long delay);

    /** 每 {@code delay} 毫秒产生一次的异步迭代器；调用方销毁后挂起的读取失败。 */
    Iterator interval(long delay);

    /** 包装 {@code callback}，使它每 {@code delay} 毫秒最多执行一次；除非 {@code noTrailing} 为真，否则追加一次尾部调用。 */
    Scheduled throttle(Consumer<Object[]> callback, long delay, boolean noTrailing);

    /** 包装 {@code callback}，使它在最近一次调用 {@code delay} 毫秒后执行。 */
    Scheduled debounce(Consumer<Object[]> callback, long delay);

    /** 不带尾部调用的节流。 */
    default Scheduled throttle(Consumer<Object[]> callback, long delay) {
        return throttle(callback, delay, false);
    }
}
