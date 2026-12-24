package cordis.fs;

import cordis.core.AsyncDisposable;
import cordis.core.Context;
import cordis.core.Disposable;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;

/** 对一个文件或目录的观察，移植自 watcher.ts。 */
public final class Watcher {
    /** 监听函数：参数随事件而定。 */
    @FunctionalInterface
    public interface Listener {
        Object call(Object... args) throws Throwable;
    }

    /** {@code change} 事件的监听函数。 */
    @FunctionalInterface
    public interface ChangeListener {
        void change(Url url) throws Throwable;
    }

    /** {@code ready} 事件的监听函数。 */
    @FunctionalInterface
    public interface ReadyListener {
        void ready() throws Throwable;
    }

    /** {@code error} 事件的监听函数。 */
    @FunctionalInterface
    public interface ErrorListener {
        void error(Throwable error) throws Throwable;
    }

    /** provider 的 {@code watch()} 返回的撤销函数。 */
    @FunctionalInterface
    public interface Disposable2 {
        Object dispose() throws Throwable;
    }

    /** 建立连接，返回撤销它的函数。 */
    @FunctionalInterface
    public interface Connect {
        Disposable2 connect(Watcher watcher);
    }

    private static final class Hook {
        final Listener listener;
        boolean removed;

        Hook(Listener listener) {
            this.listener = listener;
        }
    }

    /** 被观察的位置。 */
    public final Url url;
    /** 观察的选项。 */
    public final Entry.WatchOptions options;
    /** 随调用方 fiber 结束观察的句柄。 */
    public final AsyncDisposable dispose;

    private final Context ctx;
    private final Set<Hook> changes = new LinkedHashSet<>();
    private final Set<Hook> readies = new LinkedHashSet<>();
    private final Set<Hook> errors = new LinkedHashSet<>();
    private boolean ready;
    private boolean closed;

    public Watcher(Context ctx, Url url, Entry.WatchOptions options, Connect connect) {
        this.ctx = ctx;
        this.url = url;
        this.options = options;
        this.dispose = ctx.effect(() -> {
            Disposable2 disconnect = connect.connect(this);
            return (Disposable) () -> {
                closed = true;
                Object result = disconnect.dispose();
                return result instanceof CompletableFuture ? result : null;
            };
        });
    }

    private Set<Hook> hooks(String name) {
        switch (name) {
            case "change": return changes;
            case "ready": return readies;
            case "error": return errors;
            default: throw new IllegalArgumentException("unknown event " + name);
        }
    }

    /** 监听一个事件，返回移除监听的函数。 */
    public Disposable on(String name, Listener listener) {
        Set<Hook> hooks = hooks(name);
        Hook hook = new Hook(listener);
        hooks.add(hook);
        if (name.equals("ready") && ready) {
            CompletableFuture.runAsync(() -> {
                if (!hook.removed && !closed) call(listener);
            }, ForkJoinPool.commonPool());
        }
        return () -> {
            hook.removed = true;
            hooks.remove(hook);
            return null;
        };
    }

    /** 监听 {@code change}。 */
    public Disposable onChange(ChangeListener listener) {
        return on("change", args -> {
            listener.change((Url) args[0]);
            return null;
        });
    }

    /** 监听 {@code ready}。 */
    public Disposable onReady(Runnable listener) {
        return on("ready", args -> {
            listener.run();
            return null;
        });
    }

    /** 监听 {@code error}。 */
    public Disposable onError(ErrorListener listener) {
        return on("error", args -> {
            listener.error((Throwable) args[0]);
            return null;
        });
    }

    /** 报告一个事件。 */
    public void emit(String name, Object... args) {
        if (closed) return;
        if (name.equals("error")) {
            error((Throwable) args[0]);
            return;
        }
        if (name.equals("change") && isTemporary((Url) args[0])) return;
        if (name.equals("ready")) {
            if (ready) return;
            ready = true;
        }
        dispatch(hooks(name), args);
    }

    // 临时文件不是用户可见的条目；被观察的位置本身例外
    private boolean isTemporary(Url url) {
        String path = url.pathname();
        String leaf = path.substring(path.lastIndexOf('/') + 1);
        return Writes.isTemporaryFile(leaf) && !url.href().equals(this.url.href());
    }

    private void dispatch(Set<Hook> hooks, Object[] args) {
        for (Hook hook : new ArrayList<>(hooks)) {
            if (!hook.removed) call(hook.listener, args);
        }
    }

    private void call(Listener listener, Object... args) {
        try {
            Object result = listener.call(args);
            if (result instanceof CompletableFuture) {
                ((CompletableFuture<?>) result).whenComplete((v, e) -> {
                    if (e != null) error(FsError.unwrap(e));
                });
            }
        } catch (Throwable e) {
            error(e);
        }
    }

    private void error(Throwable value) {
        if (closed) return;
        if (errors.isEmpty()) {
            Object logger = ctx.get("std:logger");
            warn(logger, value);
            return;
        }
        for (Hook hook : new ArrayList<>(errors)) {
            if (!hook.removed) {
                try {
                    hook.listener.call(value);
                } catch (Throwable e) {
                    Object logger = ctx.get("std:logger");
                    warn(logger, e);
                }
            }
        }
    }

    // 日志失败不影响观察
    private static void warn(Object logger, Object error) {
        if (!(logger instanceof cordis.logger.LoggerApi)) return;
        try {
            ((cordis.logger.LoggerApi) logger).warn(error);
        } catch (Throwable ignored) {
            // 忽略
        }
    }
}
