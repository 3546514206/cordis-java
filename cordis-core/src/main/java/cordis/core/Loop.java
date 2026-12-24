package cordis.core;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * 根 {@link Context} 背后的单线程执行模型。
 *
 * <p>JavaScript 在一个线程上运行所有 promise 回调，这正是 Cordis
 * 确定性顺序的来源。Java 移植保留这一模型：每次生命周期变更都在同一把
 * 锁下运行，每个续体都在一个守护线程上按先进先出排队，所以
 * “微任务”的相对顺序与 TS 实现一致。从其他线程调用的同步入口
 * 只是简单地获取这把锁。</p>
 */
public final class Loop {
    final ExecutorService executor;
    private final ReentrantLock lock = new ReentrantLock();
    private int pending = 0;
    private final java.util.List<CompletableFuture<Void>> idleWaiters = new java.util.ArrayList<>();

    /** 把一个任务排进队列，并跟踪在途任务数，用于 {@link #idle()}。 */
    private void post(Runnable task) {
        synchronized (idleWaiters) {
            pending++;
        }
        executor.execute(() -> {
            try {
                task.run();
            } finally {
                synchronized (idleWaiters) {
                    pending--;
                    if (pending == 0) {
                        for (CompletableFuture<Void> waiter : idleWaiters) waiter.complete(null);
                        idleWaiters.clear();
                    }
                }
            }
        });
    }

    /**
     * 在队列里已排队的任务全部跑完之后完成。TS 的测试续体本身就是一个微任务，
     * 与其他微任务严格有序；Java 里等待方在另一个线程上醒来，与循环线程竞争锁，
     * 顺序不确定，所以公开的等待入口都经由这里，保证醒来时循环已经空闲。
     */
    /** 等待循环线程排空所有在途任务（含由它们再提交的任务）。 */
    public CompletableFuture<Void> idle() {
        synchronized (idleWaiters) {
            if (pending == 0) return F.VOID;
            CompletableFuture<Void> waiter = new CompletableFuture<>();
            idleWaiters.add(waiter);
            return waiter;
        }
    }

    Loop() {
        executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "cordis-loop");
            t.setDaemon(true);
            return t;
        });
    }

    /** 在锁下执行一个同步代码块（同步入口）。 */
    void run(Runnable block) {
        lock.lock();
        try {
            block.run();
        } finally {
            lock.unlock();
        }
    }

    <T> T call(Supplier<T> block) {
        lock.lock();
        try {
            return block.get();
        } finally {
            lock.unlock();
        }
    }

    /** 排队一个微任务（{@code await Promise.resolve()}）。 */
    CompletableFuture<Void> yield() {
        CompletableFuture<Void> cf = new CompletableFuture<>();
        post(() -> {
            lock.lock();
            try {
                cf.complete(null);
            } finally {
                lock.unlock();
            }
        });
        return cf;
    }

    /** {@code cf.then(fn)}：{@code cf} 落定后在循环线程上持锁运行 {@code fn}。 */
    <T, U> CompletableFuture<U> map(CompletableFuture<T> cf, BiFunction<T, Throwable, U> fn) {
        CompletableFuture<U> out = new CompletableFuture<>();
        cf.whenComplete((v, e) -> post(() -> {
            lock.lock();
            try {
                out.complete(fn.apply(v, e));
            } catch (Throwable t) {
                out.completeExceptionally(t);
            } finally {
                lock.unlock();
            }
        }));
        return out;
    }

    /**
     * 与 {@link #map} 类似，但 {@code fn} 返回 {@code null}（void）或一个需要先等待的 future。
     * 这对应 TS 里 {@code async} 函数体的形态。
     */
    CompletableFuture<Void> flat(CompletableFuture<?> cf, BiFunction<Object, Throwable, Object> fn) {
        CompletableFuture<Void> out = new CompletableFuture<>();
        cf.whenComplete((v, e) -> post(() -> {
            CompletableFuture<?> next;
            lock.lock();
            try {
                next = F.flattenVoid(fn.apply(v, e));
            } catch (Throwable t) {
                out.completeExceptionally(t);
                return;
            } finally {
                lock.unlock();
            }
            next.whenComplete((v2, e2) -> post(() -> {
                lock.lock();
                try {
                    if (e2 != null) out.completeExceptionally(e2);
                    else out.complete(null);
                } finally {
                    lock.unlock();
                }
            }));
        }));
        return out;
    }

    /** 与 {@link #flat} 类似，但值带类型，续体可以读取它。 */
    @SuppressWarnings("unchecked")
    <T> CompletableFuture<Void> flatMap(CompletableFuture<T> cf, BiFunction<T, Throwable, Object> fn) {
        return flat(cf, (BiFunction<Object, Throwable, Object>) fn);
    }

    /** 停止循环线程；所有 Context 释放后调用。 */
    public void shutdown() {
        executor.shutdown();
    }
}
