package cordis.core;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * 按后进先出的顺序执行一组清理器，并收集错误
 * （fiber.ts 的 {@code drain()} 工具）。
 *
 * <p>错误以 {@link Errors.SuppressedError} 串起来：抛出的是最后一个发生的错误，
 * 更早的每个错误都作为 {@code suppressed} 嵌在其中。</p>
 */
final class Drain {
    private Drain() {}

    /**
     * @return 所有清理器都同步完成时为 {@code null}，否则为一个 future。
     *         同步错误在每个清理器都运行完之后才抛出。
     */
    static Object drain(Loop loop, List<Disposable> disposables) {
        return step(loop, disposables, new Throwable[1]);
    }

    private static Object step(Loop loop, List<Disposable> disposables, Throwable[] error) {
        while (!disposables.isEmpty()) {
            Disposable dispose = disposables.remove(disposables.size() - 1);
            try {
                Object result = dispose.dispose();
                if (result != null) {
                    final CompletableFuture<?> first = F.flattenVoid(result);
                    return loop.flat(first, (v, err) -> {
                        if (err != null) record(error, Errors.unwrap(err));
                        return step(loop, disposables, error);
                    });
                }
            } catch (Throwable reason) {
                record(error, reason);
            }
        }
        if (error[0] != null) throw Errors.sneakyThrow(error[0]);
        return null;
    }

    private static void record(Throwable[] error, Throwable reason) {
        if (error[0] != null) {
            error[0] = new Errors.SuppressedError(reason, error[0], "An error was suppressed during disposal");
        } else {
            error[0] = reason;
        }
    }
}
