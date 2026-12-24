package cordis.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * 带类型的事件订阅与派发，组件卸载时自动清理监听器。
 * 移植自 events.ts。
 *
 * <p>监听器以 {@code Object[]} 接收派发参数；若派发的第一个参数
 * 是 {@link Context}，则通过该上下文的过滤器筛选监听器，
 * 对应 TS 发射器的 {@code thisArg} 约定。</p>
 */
public class EventEmitter {
    /** 监听器；接收派发参数。 */
    @FunctionalInterface
    public interface Listener {
        Object invoke(Object[] args) throws Throwable;
    }

    /** 监听器的选项（events.ts {@code EventOptions}）。 */
    public static final class Options {
        public final boolean prepend;
        public final boolean global;

        public Options(boolean prepend, boolean global) {
            this.prepend = prepend;
            this.global = global;
        }

        public static Options of(boolean prepend) {
            return new Options(prepend, false);
        }

        public static final Options DEFAULT = new Options(false, false);
    }

    static final class Hook {
        final Context ctx;
        final Listener callback;
        final Options options;
        boolean removed;

        Hook(Context ctx, Listener callback, Options options) {
            this.ctx = ctx;
            this.callback = callback;
            this.options = options;
        }
    }

    /** 监听器注册的拦截器（events.ts {@code EventEmitter.Options.register}）。 */
    @FunctionalInterface
    public interface Register {
        Disposable register(String name, Listener listener, Options options,
                            BiFunction<Listener, Options, Disposable> next);
    }

    private final Map<String, List<Hook>> hooks = new HashMap<>();
    /** 通过本发射器注册的监听器的 owner 上下文（使用处）。 */
    final Context ctx;
    private final Loop loop;
    private final String label;
    private final Register register;

    EventEmitter(Context ctx, String label, Register register) {
        this.ctx = ctx.useSite();
        this.loop = ctx.loop;
        this.label = label;
        this.register = register;
    }

    List<Hook> resolve(Context thisArg, String name) {
        List<Hook> all = hooks.get(name);
        if (all == null) return new ArrayList<>();
        Predicate<Context> filter = thisArg == null ? null : thisArg.filter;
        List<Hook> result = new ArrayList<>(all.size());
        for (Hook hook : all) {
            if (hook.options.global || filter == null || filter.test(hook.ctx)) result.add(hook);
        }
        return result;
    }

    static void aggregate(String name, List<Throwable> errors) {
        if (errors.isEmpty()) return;
        throw new Errors.AggregateError(errors, "one or more listeners of event \"" + name + "\" failed");
    }

    /** 同步派发事件给所有匹配的监听器。 */
    public void emit(String name, Object... args) {
        emitTo(thisArg(args), name, args);
    }

    void emitTo(Context thisArg, String name, Object... args) {
        List<Hook> list = resolve(thisArg, name);
        List<Throwable> errors = new ArrayList<>();
        for (Hook hook : list) {
            if (hook.removed) continue;
            try {
                Object result = hook.callback.invoke(args);
                if (result instanceof CompletableFuture) {
                    ((CompletableFuture<?>) result).handle((v, error) -> {
                        if (error != null) hook.ctx.components().reportError(hook.ctx.fiber(), Errors.unwrap(error));
                        return null;
                    });
                }
            } catch (Throwable error) {
                errors.add(error);
            }
        }
        aggregate(name, errors);
    }

    /** 异步派发事件，所有匹配的监听器并发执行。 */
    public CompletableFuture<Void> emitAsync(String name, Object... args) {
        Context thisArg = thisArg(args);
        List<Hook> list = resolve(thisArg, name);
        List<CompletableFuture<?>> results = new ArrayList<>(list.size());
        for (Hook hook : list) {
            if (hook.removed) continue;
            results.add(F.of(invoke(hook, args)));
        }
        List<Throwable> errors = new ArrayList<>();
        for (CompletableFuture<?> result : results) {
            if (result.isCompletedExceptionally()) result.handle((v, error) -> errors.add(Errors.unwrap(error)));
        }
        // 每个监听器都已同步运行到第一个 await 之前，所以此刻已知道哪些结果已经落定
        CompletableFuture<Void> out = F.allOf(results);
        return out.thenApply(v -> {
            aggregate(name, errors);
            return null;
        });
    }

    private static Object invoke(Hook hook, Object[] args) {
        try {
            return hook.callback.invoke(args);
        } catch (Throwable error) {
            return F.failed(error);
        }
    }

    /** 同步按序派发事件，直到某个监听器返回非 null 值。 */
    public Object bail(String name, Object... args) {
        Context thisArg = thisArg(args);
        for (Hook hook : resolve(thisArg, name)) {
            if (hook.removed) continue;
            try {
                Object result = hook.callback.invoke(args);
                if (result != null) return result;
            } catch (Throwable error) {
                throw Errors.sneakyThrow(error);
            }
        }
        return null;
    }

    /** 异步按序派发事件，直到某个监听器返回非 null 值。 */
    public CompletableFuture<Object> bailAsync(String name, Object... args) {
        Context thisArg = thisArg(args);
        return bailStep(resolve(thisArg, name).iterator(), args);
    }

    private CompletableFuture<Object> bailStep(Iterator<Hook> hooks, Object[] args) {
        while (hooks.hasNext()) {
            Hook hook = hooks.next();
            if (hook.removed) continue;
            final CompletableFuture<Object> result;
            try {
                result = F.of(hook.callback.invoke(args));
            } catch (Throwable error) {
                return F.failed(error);
            }
            return loop.flat(result, (v, err) -> {
                if (err != null) throw Errors.sneakyThrow(Errors.unwrap(err));
                return null;
            }).thenCompose(ignored -> result.getNow(null) != null ? result : bailStep(hooks, args));
        }
        return CompletableFuture.completedFuture(null);
    }

    /**
     * 派发一个以 {@code next} 续体为末参数的事件。
     * 监听器由外到内依次包裹剩余的链；不调用 {@code next()} 即短路。
     */
    public Object cascade(String name, Object... args) {
        Context thisArg = thisArg(args);
        List<Hook> list = resolve(thisArg, name);
        Supplier<Object> inner = (Supplier<Object>) args[args.length - 1];
        Object[] innerArgs = new Object[args.length - 1];
        System.arraycopy(args, 0, innerArgs, 0, innerArgs.length);
        return dispatchCascade(list, 0, innerArgs, inner);
    }

    @SuppressWarnings("unchecked")
    private static Object dispatchCascade(List<Hook> hooks, int index, Object[] args, Supplier<Object> inner) {
        while (index < hooks.size() && hooks.get(index).removed) index++;
        if (index >= hooks.size()) return inner.get();
        Hook hook = hooks.get(index++);
        final int rest = index;
        boolean[] called = {false};
        Supplier<Object> next = () -> {
            if (called[0]) throw new IllegalStateException("next() called multiple times");
            called[0] = true;
            return dispatchCascade(hooks, rest, args, inner);
        };
        Object[] full = new Object[args.length + 1];
        System.arraycopy(args, 0, full, 0, args.length);
        full[args.length] = next;
        try {
            return hook.callback.invoke(full);
        } catch (Throwable error) {
            throw Errors.sneakyThrow(error);
        }
    }

    /** 第一个参数是上下文时返回它；它驱动监听器过滤。 */
    static Context thisArg(Object[] args) {
        return args.length > 0 && args[0] instanceof Context ? (Context) args[0] : null;
    }

    private Disposable register(Context owner, String label, String name, Listener callback, Options options) {
        return owner.fiber().effect(() -> {
            List<Hook> list = hooks.computeIfAbsent(name, k -> new ArrayList<>());
            Hook hook = new Hook(owner, callback, options);
            if (options.prepend) list.add(0, hook); else list.add(hook);
            return (Disposable) () -> {
                unregister(name, hook);
                return null;
            };
        }, label);
    }

    private boolean unregister(String name, Hook hook) {
        hook.removed = true;
        List<Hook> list = hooks.get(name);
        if (list == null) return false;
        boolean removed = list.remove(hook);
        if (list.isEmpty()) hooks.remove(name);
        return removed;
    }

    private String labelOf(String name) {
        return label + ".on(\"" + name + "\")";
    }

    /** 注册监听器，{@code owner} 的 fiber 卸载时自动移除。 */
    public Disposable on(Context owner, String name, Listener listener) {
        return on(owner, name, listener, Options.DEFAULT);
    }

    public Disposable on(Context owner, String name, Listener listener, Options options) {
        owner.fiber().assertLive();
        Listener bound = owner.services().bind(owner, listener);
        String label = labelOf(name);
        BiFunction<Listener, Options, Disposable> next = (callback, opts) ->
                register(owner, label, name, callback == null ? bound : callback, opts == null ? options : opts);
        if (register == null) return next.apply(null, null);
        return register.register(name, bound, options, next);
    }

    private static void disposeQuietly(Context owner, Disposable dispose) {
        try {
            dispose.dispose();
        } catch (Throwable error) {
            throw Errors.sneakyThrow(error);
        }
    }

    /** 注册一个首次调用后即自动注销的监听器。 */
    public Disposable once(Context owner, String name, Listener listener) {
        return once(owner, name, listener, Options.DEFAULT);
    }

    public Disposable once(Context owner, String name, Listener listener, Options options) {
        boolean[] called = {false};
        boolean[] registering = {true};
        Disposable[] dispose = new Disposable[1];
        dispose[0] = on(owner, name, args -> {
            if (called[0]) return null;
            called[0] = true;
            if (!registering[0]) disposeQuietly(owner, dispose[0]);
            return listener.invoke(args);
        }, options);
        registering[0] = false;
        if (called[0]) disposeQuietly(owner, dispose[0]);
        return dispose[0];
    }

    /** 便捷方法：注册只接收一个参数的监听器。 */
    public Disposable on(Context owner, String name, java.util.function.Function<Object, Object> listener) {
        return on(owner, name, (Listener) args -> listener.apply(args.length > 0 ? args[0] : null));
    }
}
