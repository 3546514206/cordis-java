package cordis.timer;

import cordis.core.AsyncDisposable;
import cordis.core.Component;
import cordis.core.Context;
import cordis.core.Fiber;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** 对应 packages/timer/tests/index.spec.ts。 */
class TimerTest {
    interface Body {
        void run(Context ctx) throws Throwable;
    }

    static <T> T get(CompletableFuture<T> future) {
        try {
            return future.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    FakeScheduler clock;

    void withContext(Body body) {
        Context root = new Context();
        clock = new FakeScheduler();
        clock.afterRun = v -> get(root.loop.idle());
        get(root.use(TimerService.component(clock)).settle());
        Context[] holder = new Context[1];
        Fiber<?> fiber = root.use(Component.of(ctx -> {
            holder[0] = ctx;
            return null;
        }).withInject("std:timer"));
        get(fiber.settle());
        try {
            body.run(holder[0]);
        } catch (Throwable error) {
            throw new AssertionError(error);
        } finally {
            get(root.dispose());
            root.loop.shutdown();
        }
    }

    /** 对应 {@code for await (const _ of iterator) callback()}。 */
    static CompletableFuture<Void> iterate(Timer.Iterator iterator, Consumer<Integer> body) {
        return next(iterator, body, new int[1]);
    }

    private static CompletableFuture<Void> next(Timer.Iterator iterator, Consumer<Integer> body, int[] index) {
        return iterator.next().thenCompose(step -> {
            if (step.done) return CompletableFuture.completedFuture(null);
            index[0]++;
            body.accept(index[0]);
            return next(iterator, body, index);
        });
    }

    static AtomicInteger counter() {
        return new AtomicInteger();
    }

    /** 等待 {@code future} 失败并返回最内层的原因。 */
    static Throwable failureOf(CompletableFuture<?> future) {
        try {
            future.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            Throwable cause = e;
            while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
            return cause;
        }
        throw new AssertionError("expected rejection");
    }

    static void assertRejected(CompletableFuture<?> future, String message) {
            Throwable failure = failureOf(future);
            assertEquals(message, failure.getMessage(), failure.toString());
    }

    // ---- ctx.timeout() ----

    @Test
    void timeoutBasic() {
        withContext(ctx -> {
            AtomicInteger callback = counter();
            Timer timer = ctx.get(Timer.class);
            timer.timeout(callback::incrementAndGet, 1000);
            assertEquals(0, callback.get());
            clock.advance(1000);
            assertEquals(1, callback.get());
            clock.advance(1000);
            assertEquals(1, callback.get());
        });
    }

    @Test
    void timeoutDispose() {
        withContext(ctx -> {
            AtomicInteger callback = counter();
            Timer timer = ctx.get(Timer.class);
            AsyncDisposable dispose = timer.timeout(callback::incrementAndGet, 1000);
            assertEquals(0, callback.get());
            dispose.disposeAsync();
            clock.advance(2000);
            assertEquals(0, callback.get());
        });
    }

    @Test
    void timeoutPromise() {
        withContext(ctx -> {
            AtomicInteger resolve = counter();
            AtomicInteger reject = counter();
            Fiber<?> fiber = ctx.use(Component.of(c -> {
                c.get(Timer.class).timeout(1000).whenComplete((v, e) -> {
                    if (e == null) resolve.incrementAndGet();
                    else reject.incrementAndGet();
                });
                return null;
            }).withInject("std:timer"));
            get(fiber.settle());
            clock.advance(500);
            assertEquals(0, resolve.get());
            assertEquals(0, reject.get());
            clock.advance(500);
            assertEquals(1, resolve.get());
            assertEquals(0, reject.get());
            get(fiber.dispose());
            clock.advance(2000);
            assertEquals(1, resolve.get());
            assertEquals(0, reject.get());
        });
    }

    // ---- ctx.interval() ----

    @Test
    void intervalBasic() {
        withContext(ctx -> {
            AtomicInteger callback = counter();
            Timer timer = ctx.get(Timer.class);
            AsyncDisposable dispose = timer.interval(callback::incrementAndGet, 1000);
            assertEquals(0, callback.get());
            clock.advance(1000);
            assertEquals(1, callback.get());
            clock.advance(1000);
            assertEquals(2, callback.get());
            dispose.disposeAsync();
            clock.advance(2000);
            assertEquals(2, callback.get());
        });
    }

    @Test
    void intervalIteratorManualReturn() {
        withContext(ctx -> {
            AtomicInteger callback = counter();
            Timer.Iterator iterator = ctx.get(Timer.class).interval(1000);
            AtomicInteger resolve = counter();
            AtomicInteger reject = counter();
            iterate(iterator, i -> callback.incrementAndGet()).whenComplete((v, e) -> {
                if (e == null) resolve.incrementAndGet();
                else reject.incrementAndGet();
            });
            assertEquals(0, callback.get());
            clock.advance(1000);
            assertEquals(1, callback.get());
            clock.advance(1000);
            assertEquals(2, callback.get());
            get(iterator.ret(null));
            clock.advance(1000);
            assertEquals(2, callback.get());
            assertEquals(1, resolve.get());
            assertEquals(0, reject.get());
        });
    }

    @Test
    void intervalIteratorConcurrentReads() {
        withContext(ctx -> {
            Timer.Iterator iterator = ctx.get(Timer.class).interval(1000);
            CompletableFuture<Timer.Step> first = iterator.next();
            CompletableFuture<Timer.Step> second = iterator.next();
            AtomicInteger firstResolve = counter();
            AtomicInteger secondResolve = counter();
            first.whenComplete((v, e) -> firstResolve.incrementAndGet());
            second.whenComplete((v, e) -> secondResolve.incrementAndGet());

            clock.advance(1000);
            assertEquals(1, firstResolve.get());
            assertEquals(0, secondResolve.get());

            clock.advance(1000);
            assertEquals(1, firstResolve.get());
            assertEquals(1, secondResolve.get());
            assertEquals(new Timer.Step(false, null), get(first));
            assertEquals(new Timer.Step(false, null), get(second));
        });
    }

    @Test
    void intervalIteratorReturnWithConcurrentReads() {
        withContext(ctx -> {
            Timer.Iterator iterator = ctx.get(Timer.class).interval(1000);
            CompletableFuture<Timer.Step>[] reads = Arrays.asList(iterator.next(), iterator.next(), iterator.next())
                    .toArray(new CompletableFuture[0]);

            assertEquals(new Timer.Step(true, 42), get(iterator.ret(42)));
            for (CompletableFuture<Timer.Step> read : reads) {
                assertEquals(new Timer.Step(true, 42), get(read));
            }
            assertEquals(new Timer.Step(true, 42), get(iterator.next()));
        });
    }

    @Test
    void intervalIteratorThrowWithConcurrentReads() {
        withContext(ctx -> {
            Timer.Iterator iterator = ctx.get(Timer.class).interval(1000);
            CompletableFuture<Timer.Step>[] reads = Arrays.asList(iterator.next(), iterator.next(), iterator.next())
                    .toArray(new CompletableFuture[0]);
            Exception reason = new Exception("test");

            assertEquals(new Timer.Step(true, null), get(iterator.thr(reason)));
            for (CompletableFuture<Timer.Step> read : reads) {
                assertSame(reason, failureOf(read));
            }
            assertSame(reason, failureOf(iterator.next()));
        });
    }

    @Test
    void intervalIteratorManualThrow() {
        withContext(ctx -> {
            AtomicInteger callback = counter();
            Timer.Iterator iterator = ctx.get(Timer.class).interval(1000);
            AtomicInteger resolve = counter();
            AtomicInteger reject = counter();
            iterate(iterator, i -> callback.incrementAndGet()).whenComplete((v, e) -> {
                if (e == null) resolve.incrementAndGet();
                else reject.incrementAndGet();
            });
            assertEquals(0, callback.get());
            clock.advance(1000);
            assertEquals(1, callback.get());
            clock.advance(1000);
            assertEquals(2, callback.get());
            get(iterator.thr(new Exception("undefined")));
            clock.advance(1000);
            assertEquals(2, callback.get());
            assertEquals(0, resolve.get());
            assertEquals(1, reject.get());
        });
    }

    @Test
    void intervalIteratorBreakReturn() {
        withContext(ctx -> {
            AtomicInteger callback = counter();
            Timer.Iterator iterator = ctx.get(Timer.class).interval(1000);
            AtomicInteger resolve = counter();
            AtomicInteger reject = counter();
            iterate(iterator, i -> {
                if (i > 2) {
                    get(iterator.ret(null));
                    // 结束迭代：下一次 next() 返回 done
                    return;
                }
                callback.incrementAndGet();
            }).whenComplete((v, e) -> {
                if (e == null) resolve.incrementAndGet();
                else reject.incrementAndGet();
            });
            assertEquals(0, callback.get());
            clock.advance(1000);
            assertEquals(1, callback.get());
            clock.advance(1000);
            assertEquals(2, callback.get());
            clock.advance(1000);
            assertEquals(2, callback.get());
            assertEquals(1, resolve.get());
            assertEquals(0, reject.get());
        });
    }

    @Test
    void intervalIteratorBreakThrow() {
        withContext(ctx -> {
            AtomicInteger callback = counter();
            Timer.Iterator iterator = ctx.get(Timer.class).interval(1000);
            AtomicInteger resolve = counter();
            AtomicInteger reject = counter();
            CompletableFuture<Void> iterate = iterateWithThrow(iterator, callback, new int[1]);
            iterate.whenComplete((v, e) -> {
                if (e == null) resolve.incrementAndGet();
                else reject.incrementAndGet();
            });
            assertEquals(0, callback.get());
            clock.advance(1000);
            assertEquals(1, callback.get());
            clock.advance(1000);
            assertEquals(2, callback.get());
            clock.advance(1000);
            assertEquals(2, callback.get());
            assertEquals(0, resolve.get());
            assertEquals(1, reject.get());
        });
    }

    private static CompletableFuture<Void> iterateWithThrow(Timer.Iterator iterator, AtomicInteger callback, int[] index) {
        return iterator.next().thenCompose(step -> {
            if (step.done) return CompletableFuture.completedFuture(null);
            if (++index[0] > 2) {
                iterator.ret(null);
                CompletableFuture<Void> failed = new CompletableFuture<>();
                failed.completeExceptionally(new Exception("test"));
                return failed;
            }
            callback.incrementAndGet();
            return iterateWithThrow(iterator, callback, index);
        });
    }

    @Test
    void intervalIteratorContextDispose() {
        withContext(ctx -> {
            AtomicInteger callback = counter();
            Timer.Iterator[] holder = new Timer.Iterator[1];
            Fiber<?> fiber = ctx.use(Component.of(c -> {
                holder[0] = c.get(Timer.class).interval(1000);
                return null;
            }).withInject("std:timer"));
            get(fiber.settle());
            AtomicInteger resolve = counter();
            AtomicInteger reject = counter();
            iterate(holder[0], i -> callback.incrementAndGet()).whenComplete((v, e) -> {
                if (e == null) resolve.incrementAndGet();
                else reject.incrementAndGet();
            });
            assertEquals(0, callback.get());
            clock.advance(1000);
            assertEquals(1, callback.get());
            clock.advance(1000);
            assertEquals(2, callback.get());
            get(fiber.dispose());
            clock.advance(1000);
            assertEquals(2, callback.get());
            assertEquals(0, resolve.get());
            assertEquals(1, reject.get());
        });
    }

    @Test
    void intervalIteratorContextDisposeWithConcurrentReads() {
        withContext(ctx -> {
            Timer.Iterator[] holder = new Timer.Iterator[1];
            Fiber<?> fiber = ctx.use(Component.of(c -> {
                holder[0] = c.get(Timer.class).interval(1000);
                return null;
            }).withInject("std:timer"));
            get(fiber.settle());
            CompletableFuture<Timer.Step>[] reads = Arrays.asList(holder[0].next(), holder[0].next(), holder[0].next())
                    .toArray(new CompletableFuture[0]);
            get(fiber.dispose());
            for (CompletableFuture<Timer.Step> read : reads) {
                assertRejected(read, "Context has been disposed");
            }
        });
    }

    // ---- ctx.throttle() ----

    @Test
    void throttleBasic() {
        withContext(ctx -> {
            AtomicInteger callback = counter();
            Timer.Scheduled throttled = ctx.get(Timer.class).throttle(args -> callback.incrementAndGet(), 1000);
            throttled.invoke();
            assertEquals(1, callback.get());
            clock.advance(600);
            throttled.invoke();
            assertEquals(1, callback.get());
            clock.advance(600);
            throttled.invoke();
            assertEquals(2, callback.get());
            clock.advance(2000);
            assertEquals(3, callback.get());
        });
    }

    @Test
    void throttleTrailing() {
        withContext(ctx -> {
            AtomicInteger callback = counter();
            Timer.Scheduled throttled = ctx.get(Timer.class).throttle(args -> callback.incrementAndGet(), 1000);
            throttled.invoke();
            assertEquals(1, callback.get());
            clock.advance(500);
            throttled.invoke();
            assertEquals(1, callback.get());
            clock.advance(500);
            assertEquals(2, callback.get());
            clock.advance(2000);
            assertEquals(2, callback.get());
        });
    }

    @Test
    void throttleNoTrailing() {
        withContext(ctx -> {
            AtomicInteger callback = counter();
            Timer.Scheduled throttled = ctx.get(Timer.class).throttle(args -> callback.incrementAndGet(), 1000, true);
            throttled.invoke();
            assertEquals(1, callback.get());
            clock.advance(500);
            throttled.invoke();
            assertEquals(1, callback.get());
            clock.advance(2000);
            assertEquals(1, callback.get());
            throttled.invoke();
            assertEquals(2, callback.get());
        });
    }

    @Test
    void throttleUsesElapsedTimeWhenWallClockMovesBackwards() {
        withContext(ctx -> {
            AtomicInteger callback = counter();
            Timer.Scheduled throttled = ctx.get(Timer.class).throttle(args -> callback.incrementAndGet(), 1000);
            throttled.invoke();
            clock.advance(400);
            clock.systemTime = 0;
            throttled.invoke();
            clock.advance(600);
            assertEquals(2, callback.get());
        });
    }

    @Test
    void throttleDoesNotReleaseEarlyWhenWallClockMovesForwards() {
        withContext(ctx -> {
            AtomicInteger callback = counter();
            Timer.Scheduled throttled = ctx.get(Timer.class).throttle(args -> callback.incrementAndGet(), 1000);
            throttled.invoke();
            clock.advance(400);
            clock.systemTime = Long.MAX_VALUE / 2;
            throttled.invoke();
            assertEquals(1, callback.get());
            clock.advance(600);
            assertEquals(2, callback.get());
        });
    }

    @Test
    void throttleContextDispose() {
        withContext(ctx -> {
            AtomicInteger callback = counter();
            Timer.Scheduled[] holder = new Timer.Scheduled[1];
            Fiber<?> fiber = ctx.use(Component.of(c -> {
                holder[0] = c.get(Timer.class).throttle(args -> callback.incrementAndGet(), 1000);
                return null;
            }).withInject("std:timer"));
            get(fiber.settle());
            holder[0].invoke();
            assertEquals(1, callback.get());
            clock.advance(500);
            holder[0].invoke();
            get(fiber.dispose());
            clock.advance(2000);
            assertEquals(1, callback.get());
            holder[0].invoke();
            assertEquals(1, callback.get());
        });
    }

    @Test
    void throttleDisposed() {
        withContext(ctx -> {
            AtomicInteger callback = counter();
            Timer.Scheduled throttled = ctx.get(Timer.class).throttle(args -> callback.incrementAndGet(), 1000);
            throttled.dispose();
            throttled.invoke();
            assertEquals(0, callback.get());
            clock.advance(500);
            throttled.invoke();
            clock.advance(2000);
            assertEquals(0, callback.get());
        });
    }

    @Test
    void throttleDisposedWithNoTrailing() {
        withContext(ctx -> {
            AtomicInteger callback = counter();
            Timer.Scheduled throttled = ctx.get(Timer.class).throttle(args -> callback.incrementAndGet(), 1000, true);
            throttled.dispose();
            throttled.invoke();
            assertEquals(0, callback.get());
            clock.advance(2000);
            throttled.invoke();
            assertEquals(0, callback.get());
        });
    }

    @Test
    void throttleContextDisposeWithReentrantCallback() {
        withContext(ctx -> {
            AtomicInteger callback = counter();
            Timer.Scheduled[] holder = new Timer.Scheduled[1];
            Fiber<?> fiber = ctx.use(Component.of(c -> {
                holder[0] = c.get(Timer.class).throttle(args -> {
                    callback.incrementAndGet();
                    holder[0].invoke();
                }, 1000);
                return null;
            }).withInject("std:timer"));
            get(fiber.settle());
            holder[0].invoke();
            assertEquals(1, callback.get());
            get(fiber.dispose());
            clock.advance(2000);
            assertEquals(1, callback.get());
        });
    }

    // ---- ctx.debounce() ----

    @Test
    void debounceBasic() {
        withContext(ctx -> {
            AtomicInteger callback = counter();
            Timer.Scheduled debounced = ctx.get(Timer.class).debounce(args -> callback.incrementAndGet(), 1000);
            debounced.invoke();
            assertEquals(0, callback.get());
            clock.advance(400);
            debounced.invoke();
            assertEquals(0, callback.get());
            clock.advance(400);
            debounced.invoke();
            assertEquals(0, callback.get());
            clock.advance(1000);
            assertEquals(1, callback.get());
        });
    }

    @Test
    void debounceDisposed() {
        withContext(ctx -> {
            AtomicInteger callback = counter();
            Timer.Scheduled debounced = ctx.get(Timer.class).debounce(args -> callback.incrementAndGet(), 1000);
            debounced.dispose();
            debounced.invoke();
            assertEquals(0, callback.get());
            clock.advance(2000);
            assertEquals(0, callback.get());
        });
    }

    @Test
    void debounceContextDispose() {
        withContext(ctx -> {
            AtomicInteger callback = counter();
            Timer.Scheduled[] holder = new Timer.Scheduled[1];
            Fiber<?> fiber = ctx.use(Component.of(c -> {
                holder[0] = c.get(Timer.class).debounce(args -> callback.incrementAndGet(), 1000);
                return null;
            }).withInject("std:timer"));
            get(fiber.settle());
            holder[0].invoke();
            get(fiber.dispose());
            clock.advance(2000);
            assertEquals(0, callback.get());
            holder[0].invoke();
            clock.advance(2000);
            assertEquals(0, callback.get());
        });
    }
}
