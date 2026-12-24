package cordis.timer;

import cordis.core.AsyncDisposable;
import cordis.core.Component;
import cordis.core.Context;
import cordis.core.Disposable;
import cordis.core.Errors;
import cordis.core.Service;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.Collections;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 管理上下文作用域定时器的服务，移植自 @cordisjs/timer 的 {@code TimerService}。
 * 所有定时器都注册为调用方 fiber 的副作用，调用方卸载时自动清理。
 */
public class TimerService extends Service implements Timer {
    /** 服务名。 */
    public static final String NAME = "std:timer";

    private final Scheduler scheduler;

    /** 使用共享的真实时钟创建服务。 */
    public TimerService(Context ctx) {
        this(ctx, RealScheduler.shared());
    }

    /** 类组件构造器（{@link Component#of(Class)}），{@code config} 忽略。 */
    public TimerService(Context ctx, Object config) {
        this(ctx);
    }

    /** 使用指定的时钟后端创建服务。 */
    public TimerService(Context ctx, Scheduler scheduler) {
        super(ctx, NAME);
        this.scheduler = scheduler;
    }

    /** 当前使用的时钟后端。 */
    public final Scheduler scheduler() {
        return scheduler;
    }

    /**
     * 把服务包装为可 {@code ctx.use} 的组件，使用 {@code scheduler} 作为时钟。
     * 对应 TS 里直接 {@code ctx.use(Timer)}。
     */
    public static Component component(Scheduler scheduler) {
        return new Component() {
            @Override
            public Object create(Context ctx, Object config) {
                return new TimerService(ctx, scheduler);
            }

            @Override
            public Object apply(Context ctx, Object config) {
                return null;
            }

            @Override
            public boolean isConstructor() {
                return true;
            }

            @Override
            public String name() {
                return "TimerService";
            }

            @Override
            public Map<String, Object> inject() {
                return Inject_none;
            }
        };
    }

    private static final Map<String, Object> Inject_none = Collections.emptyMap();

    /** 使用共享真实时钟的组件。 */
    public static Component component() {
        return component(RealScheduler.shared());
    }

    // ---- timeout ----

    /** @deprecated 请改用 {@link #timeout(Runnable, long)}。 */
    @Deprecated
    @Override
    public AsyncDisposable setTimeout(Runnable callback, long delay) {
        return timeout(callback, delay);
    }

    /** @deprecated 请改用 {@link #interval(Runnable, long)}。 */
    @Deprecated
    @Override
    public AsyncDisposable setInterval(Runnable callback, long delay) {
        return interval(callback, delay);
    }

    @Override
    public AsyncDisposable timeout(Runnable callback, long delay) {
        Context ctx = ctx();
        AsyncDisposable[] handle = new AsyncDisposable[1];
        handle[0] = ctx.effect(() -> {
            Object timer = scheduler.setTimeout(() -> {
                dispose(handle[0]);
                callback.run();
            }, delay);
            return (Disposable) () -> { scheduler.clearTimeout(timer); return null; };
        }, "ctx.timeout()");
        return handle[0];
    }

    @Override
    public CompletableFuture<Void> timeout(long delay) {
        Context ctx = ctx();
        CompletableFuture<Void> promise = new CompletableFuture<>();
        AsyncDisposable dispose = ctx.effect(() -> {
            Object timer = scheduler.setTimeout(() -> promise.complete(null), delay);
            return (Disposable) () -> {
                scheduler.clearTimeout(timer);
                promise.completeExceptionally(new Exception("Context has been disposed"));
                return null;
            };
        }, "ctx.timeout()");
        // promise.finally(dispose)
        return promise.whenComplete((v, e) -> dispose(dispose));
    }

    // ---- interval ----

    @Override
    public AsyncDisposable interval(Runnable callback, long delay) {
        Context ctx = ctx();
        return ctx.effect(() -> {
            Object timer = scheduler.setInterval(callback, delay);
            return (Disposable) () -> { scheduler.clearInterval(timer); return null; };
        }, "ctx.interval()");
    }

    @Override
    public Iterator interval(long delay) {
        Context ctx = ctx();
        return new IntervalIterator(ctx, delay);
    }

    /** {@link #interval(long)} 的实现。 */
    private final class IntervalIterator implements Iterator {
        private final Deque<CompletableFuture<Step>> nextTasks = new ArrayDeque<>();
        private final AsyncDisposable dispose;
        private boolean done;
        private boolean isReturn;
        private Object value;
        private Throwable reason;

        IntervalIterator(Context ctx, long delay) {
            dispose = ctx.effect(() -> {
                Object timer = scheduler.setInterval(() -> {
                    CompletableFuture<Step> task;
                    synchronized (IntervalIterator.this) {
                        task = nextTasks.poll();
                    }
                    if (task != null) task.complete(Step.VALUE);
                }, delay);
                return (Disposable) () -> {
                    scheduler.clearInterval(timer);
                    Deque<CompletableFuture<Step>> pending;
                    synchronized (IntervalIterator.this) {
                        if (done) return null;
                        done = true;
                        isReturn = false;
                        reason = new Exception("Context has been disposed");
                        pending = drainAll();
                    }
                    if (pending != null) {
                        for (CompletableFuture<Step> task : pending) task.completeExceptionally(reason);
                    }
                    return null;
                };
            }, "ctx.interval()");
        }

        @Override
        public CompletableFuture<Step> next() {
            CompletableFuture<Step> task = new CompletableFuture<>();
            boolean register;
            synchronized (this) {
                register = !done;
                if (register) nextTasks.add(task);
            }
            if (register) return task;
            if (isReturn) return CompletableFuture.completedFuture(Step.of(true, value));
            CompletableFuture<Step> failed = new CompletableFuture<>();
            failed.completeExceptionally(reason);
            return failed;
        }

        @Override
        public CompletableFuture<Step> ret(Object result) {
            finish(true, result, null);
            dispose(dispose);
            return CompletableFuture.completedFuture(Step.of(true, result));
        }

        @Override
        public CompletableFuture<Step> thr(Throwable cause) {
            finish(false, null, cause);
            dispose(dispose);
            return CompletableFuture.completedFuture(Step.of(true, null));
        }

        private void finish(boolean asReturn, Object result, Throwable cause) {
            Deque<CompletableFuture<Step>> pending = new ArrayDeque<>();
            synchronized (this) {
                if (!done) {
                    done = true;
                    isReturn = asReturn;
                    value = result;
                    reason = cause;
                }
                pending.addAll(drainAll());
            }
            for (CompletableFuture<Step> task : pending) {
                if (isReturn) task.complete(Step.of(true, value));
                else task.completeExceptionally(reason);
            }
        }

        private Deque<CompletableFuture<Step>> drainAll() {
            Deque<CompletableFuture<Step>> copy = new ArrayDeque<>(nextTasks);
            nextTasks.clear();
            return copy;
        }
    }

    private static void dispose(Disposable handle) {
        try {
            handle.dispose();
        } catch (Throwable error) {
            throw Errors.sneakyThrow(error);
        }
    }

    // ---- throttle / debounce ----

    @Override
    public Scheduled throttle(Consumer<Object[]> callback, long delay, boolean noTrailing) {
        // -Infinity：第一次调用总是立即执行
        long[] lastCall = {-1L};
        boolean[] first = {true};
        Consumer<Object[]> execute = args -> {
            first[0] = false;
            lastCall[0] = scheduler.now();
            callback.accept(args);
        };
        return schedule("ctx.throttle()", args -> {
            long remaining = first[0] ? 0 : delay - scheduler.now() + lastCall[0];
            if (remaining <= 0) {
                execute.accept(args);
                return null;
            }
            if (noTrailing) return null;
            return scheduler.setTimeout(() -> execute.accept(args), remaining);
        });
    }

    @Override
    public Scheduled debounce(Consumer<Object[]> callback, long delay) {
        return schedule("ctx.debounce()", args -> scheduler.setTimeout(() -> callback.accept(args), delay));
    }

    private Scheduled schedule(String label, Function<Object[], Object> trigger) {
        Context ctx = ctx();
        Object[] timer = {null};
        boolean[] disposed = {false};
        AsyncDisposable handle = ctx.effect(() -> (Disposable) () -> {
            disposed[0] = true;
            scheduler.clearTimeout(timer[0]);
            timer[0] = null;
            return null;
        }, label);
        return new Scheduled() {
            @Override
            public void invoke(Object... args) {
                if (disposed[0]) return;
                scheduler.clearTimeout(timer[0]);
                timer[0] = null;
                Object next = trigger.apply(args);
                // 回调重入时可能在 trigger 返回前就排好了尾部调用，保留它的句柄。
                if (next != null) timer[0] = next;
            }

            @Override
            public void dispose() {
                TimerService.dispose(handle);
            }
        };
    }
}
