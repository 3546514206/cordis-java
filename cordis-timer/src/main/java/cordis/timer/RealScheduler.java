package cordis.timer;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/** 基于 {@link ScheduledExecutorService} 的真实时钟。 */
public class RealScheduler implements Scheduler {
    private static final ScheduledExecutorService EXECUTOR = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread thread = new Thread(r, "cordis-timer");
            thread.setDaemon(true);
            return thread;
        }
    });

    private static final RealScheduler SHARED = new RealScheduler(EXECUTOR);

    /** 全局共享的实例；线程为守护线程，不阻止进程退出。 */
    public static RealScheduler shared() {
        return SHARED;
    }

    private final ScheduledExecutorService executor;

    public RealScheduler(ScheduledExecutorService executor) {
        this.executor = executor;
    }

    @Override
    public Object setTimeout(Runnable callback, long delay) {
        return executor.schedule(callback, Math.max(0, delay), TimeUnit.MILLISECONDS);
    }

    @Override
    public Object setInterval(Runnable callback, long delay) {
        return executor.scheduleAtFixedRate(callback, Math.max(0, delay), Math.max(1, delay), TimeUnit.MILLISECONDS);
    }

    @Override
    public void clearTimeout(Object handle) {
        if (handle instanceof ScheduledFuture) ((ScheduledFuture<?>) handle).cancel(false);
    }

    @Override
    public void clearInterval(Object handle) {
        clearTimeout(handle);
    }

    @Override
    public long now() {
        return System.nanoTime() / 1_000_000;
    }
}
