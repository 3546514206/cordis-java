package cordis.core;

import java.util.Collection;
import java.util.concurrent.CompletableFuture;

/** 围绕 CompletableFuture 的几个小工具。 */
final class F {
    static final CompletableFuture<Void> VOID = CompletableFuture.completedFuture(null);

    private F() {}

    /** @return 值为 {@code null} 的已完成 future；若 {@code value} 本身已是 future 则原样返回。 */
    @SuppressWarnings("unchecked")
    static CompletableFuture<Object> of(Object value) {
        if (value instanceof CompletableFuture) return (CompletableFuture<Object>) value;
        return CompletableFuture.completedFuture(value);
    }

    /** 规范化清理器的返回值：{@code null} 或 void 的 future。 */
    @SuppressWarnings("unchecked")
    static CompletableFuture<Void> flattenVoid(Object result) {
        if (result == null) return VOID;
        if (result instanceof CompletableFuture) return (CompletableFuture<Void>) result;
        throw new IllegalStateException("a disposer must return null or a CompletableFuture, received " + result);
    }

    static <R> CompletableFuture<R> failed(Throwable reason) {
        CompletableFuture<R> cf = new CompletableFuture<>();
        cf.completeExceptionally(reason);
        return cf;
    }

    /** 等待每个 future，永不失败（fiber.ts 的 {@code Promise.allSettled}）。 */
    static CompletableFuture<Void> allOf(Collection<? extends CompletableFuture<?>> futures) {
        for (CompletableFuture<?> f : futures) f.handle((v, e) -> null);
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
    }
}
