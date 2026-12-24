package cordis.core;

import java.util.concurrent.CompletableFuture;

/**
 * {@link Fiber#effect} 返回的句柄：一个同时可以被等待的清理器。
 * 对应 fiber.ts 的 {@code AsyncDisposable}。
 */
public interface AsyncDisposable extends Disposable {
    /** 等待副作用的 setup 稳定（不执行拆除）。 */
    CompletableFuture<Void> settled();
}
