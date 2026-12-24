package cordis.core;

import java.util.concurrent.CompletableFuture;

/**
 * 拉取式异步清理器生成器，是 fiber.ts 中
 * {@code AsyncIterable<Disposable>} 副作用形态在 Java 8 下的替身。
 *
 * <p>执行仍为当前执行期间，fiber 持续拉取 {@link #next()}；每个产出的清理器
 * 都会被收集。执行被取代时 fiber 调用 {@link #return_()}，
 * 让生成器执行自己的清理。</p>
 */
public interface AsyncEffectIterator {
    /** 一次拉取的结果：一个清理器（或 {@code null}）以及生成器是否已结束。 */
    final class Result {
        public final Disposable value;
        public final boolean done;

        public Result(Disposable value, boolean done) {
            this.value = value;
            this.done = done;
        }

        public static Result of(Disposable value) {
            return new Result(value, false);
        }

        public static Result done() {
            return new Result(null, true);
        }
    }

    CompletableFuture<Result> next() throws Throwable;

    /** 提前关闭生成器；可能返回 {@code null}。 */
    CompletableFuture<Void> return_() throws Throwable;
}
