package cordis.core;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * fiber 当前执行的取消信号，fiber 一开始卸载即 abort
 * （即 fiber.ts 的 {@code AbortSignal}；JDK 要到 Java 9+ 才提供）。
 */
public final class AbortSignal {
    private boolean aborted;
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    /** @return 一个已经 abort 的信号。 */
    public static AbortSignal aborted() {
        AbortSignal signal = new AbortSignal();
        signal.aborted = true;
        return signal;
    }

    public boolean isAborted() {
        return aborted;
    }

    /** 注册信号 abort 时至多运行一次的监听器；已经 abort 则不做任何事。 */
    public Disposable onAbort(Runnable listener) {
        if (aborted) return Disposable.of(() -> {});
        listeners.add(listener);
        return Disposable.of(() -> listeners.remove(listener));
    }

    void abort() {
        if (aborted) return;
        aborted = true;
        for (Runnable listener : listeners) {
            listener.run();
        }
        listeners.clear();
    }
}
