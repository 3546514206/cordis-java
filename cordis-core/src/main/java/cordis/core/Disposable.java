package cordis.core;

/**
 * 由 {@link Fiber#effect} 收集的可回滚注册。
 * 对应 fiber.ts 的 {@code Disposable<T> = () => T}。
 *
 * <p>返回值大致沿用 TS 的形态：{@code null} 表示拆除已同步完成；
 * 返回 {@link java.util.concurrent.CompletableFuture} 表示调用方必须等待它。</p>
 */
@FunctionalInterface
public interface Disposable {
    Object dispose() throws Throwable;

    /** 执行拆除，返回在其完成时落定的 future。 */
    default java.util.concurrent.CompletableFuture<Void> disposeAsync() {
        try {
            Object result = dispose();
            return result == null ? java.util.concurrent.CompletableFuture.completedFuture(null) : F.flattenVoid(result);
        } catch (Throwable error) {
            return F.failed(error);
        }
    }

    /** 包装一个普通 runnable。 */
    static Disposable of(Runnable runnable) {
        return () -> {
            runnable.run();
            return null;
        };
    }
}
