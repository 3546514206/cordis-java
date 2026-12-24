package cordis.timer;

import java.util.Comparator;
import java.util.PriorityQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 可手动推进的假时钟，对应 vitest 的 {@code vi.useFakeTimers()} +
 * {@code advanceTimersByTimeAsync}：按到期顺序逐个触发，并把时钟拨到每个
 * 定时器的触发时刻；每跑完一个回调就等待循环线程排空，相当于 TS 里
 * 每个定时器之间让出微任务队列。
 */
class FakeScheduler implements Scheduler {
    static final class Task implements Comparable<Task> {
        long at;
        long period;
        int seq;
        Runnable run;
        boolean cancelled;

        Task(long at, long period, int seq, Runnable run) {
            this.at = at;
            this.period = period;
            this.seq = seq;
            this.run = run;
        }

        @Override
        public int compareTo(Task o) {
            int c = Long.compare(at, o.at);
            return c != 0 ? c : Integer.compare(seq, o.seq);
        }
    }

    final PriorityQueue<Task> queue = new PriorityQueue<>();
    long now;
    int seq;
    /** 每个回调之后执行，测试里用来等待循环线程排空。 */
    Consumer<Void> afterRun;
    /** vi.setSystemTime 只改系统时间，不影响 performance.now()。 */
    long systemTime;

    private Task add(Runnable callback, long delay, long period) {
        Task task = new Task(now + delay, period, seq++, callback);
        queue.add(task);
        return task;
    }

    @Override
    public Object setTimeout(Runnable callback, long delay) {
        return add(callback, delay, 0);
    }

    @Override
    public Object setInterval(Runnable callback, long delay) {
        return add(callback, delay, delay);
    }

    @Override
    public void clearTimeout(Object handle) {
        if (handle instanceof Task) ((Task) handle).cancelled = true;
    }

    @Override
    public void clearInterval(Object handle) {
        clearTimeout(handle);
    }

    @Override
    public long now() {
        return now;
    }

    /** 尚未取消的定时器个数。 */
    int pending() {
        int n = 0;
        for (Task task : queue) if (!task.cancelled) n++;
        return n;
    }

    void advance(long ms) {
        long target = now + ms;
        while (true) {
            Task task = queue.peek();
            if (task == null || task.at > target) break;
            queue.poll();
            if (task.cancelled) continue;
            now = task.at;
            if (task.period > 0) {
                task.at += task.period;
                queue.add(task);
            }
            task.run.run();
            if (afterRun != null) afterRun.accept(null);
        }
        now = target;
    }

    static void await(java.util.concurrent.CompletableFuture<?> future) {
        try {
            future.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
