package cordis.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 安装在根上下文上的组件注册表，管理已注册的组件及
 * 其 fiber。移植自 component.ts（{@code ComponentRegistry}）。
 */
public final class ComponentRegistry {
    /** 共享的运行时记录，跟踪一个已注册组件的 fiber。 */
    public static final class Runtime {
        public final Object callback;
        Component component;
        /** 当前登记在该组件运行时下的 fiber。 */
        public final Set<Fiber<?>> fibers = new LinkedHashSet<>();
        String name;
        Schema config;
        boolean isConstructor;

        Runtime(Object callback, Component component) {
            this.callback = callback;
            reset(component);
        }

        void reset(Component component) {
            this.component = component;
            String name = component.name();
            this.name = name == null || name.equals("apply") ? null : name;
            this.config = component.schema();
            this.isConstructor = component.isConstructor();
        }

        /** 从注册的组件形态复制的显示名。 */
        public String name() {
            return name;
        }

        public Schema config() {
            return config;
        }
    }

    private int counter = 0;
    private final Map<Object, Runtime> internal = new IdentityHashMap<>();
    private final Map<Object, Component> aliases = new IdentityHashMap<>();
    final EventEmitter events;
    private final Context ctx;

    ComponentRegistry(Context ctx) {
        this.ctx = ctx;
        this.events = new EventEmitter(ctx, "ctx[Context.components]", null);
    }

    /** 派发 {@code error} 事件；其监听器的失败会被丢弃。 */
    void reportError(Fiber<?> fiber, Throwable error) {
        for (EventEmitter.Hook hook : events.resolve(null, "error")) {
            if (hook.removed) continue;
            try {
                Object result = hook.callback.invoke(new Object[]{fiber, error});
                if (result instanceof java.util.concurrent.CompletableFuture) {
                    ((java.util.concurrent.CompletableFuture<?>) result).handle((v, e) -> null);
                }
            } catch (Throwable ignored) {
                // 有意丢弃
            }
        }
    }

    int allocateId() {
        return ++counter;
    }

    /** @return {@code component} 的标识可执行体，无效时为 {@code null}。 */
    public Object resolve(Component component) {
        try {
            return component == null ? null : component.callback();
        } catch (Throwable e) {
            return null;
        }
    }

    private Object[] forward(Component component) {
        Object key = resolve(component);
        while (key != null) {
            Component next = aliases.get(key);
            if (next == null) return new Object[]{key, component};
            component = next;
            key = resolve(next);
        }
        return null;
    }

    private Runtime create(Object callback, Component component) {
        Runtime runtime = new Runtime(callback, component);
        internal.put(callback, runtime);
        return runtime;
    }

    /** @return {@code component} 的运行时记录（沿替换别名追到底），找不到为 {@code null}。 */
    public Runtime get(Component component) {
        Object[] forwarded = forward(component);
        return forwarded == null ? null : internal.get(forwarded[0]);
    }

    public boolean has(Component component) {
        Object[] forwarded = forward(component);
        return forwarded != null && internal.containsKey(forwarded[0]);
    }

    void unregister(Runtime runtime) {
        internal.remove(runtime.callback);
    }

    /**
     * 用 {@code newComponent} 替换 {@code oldComponent}：旧组件的每个已注册 fiber
     * 都被重新指派并重启，之后再使用旧组件会沿别名落到新组件。
     *
     * @return 被重新指派的 fiber
     */
    public List<Fiber<?>> replace(Component oldComponent, Component newComponent) {
        Object[] source = forward(oldComponent);
        if (source == null) {
            throw new IllegalArgumentException("invalid component, expect function or object with an \"apply\" method, received " + oldComponent);
        }
        Object key = resolve(newComponent);
        if (key == null) {
            throw new IllegalArgumentException("invalid component, expect function or object with an \"apply\" method, received " + newComponent);
        }

        // `next` 重新成为一个独立的实现
        aliases.remove(key);
        Object oldKey = source[0];
        Runtime runtime = internal.get(oldKey);
        Runtime target = internal.get(key);
        if (oldKey != key) {
            internal.remove(oldKey);
            aliases.put(oldKey, newComponent);
        }

        List<Fiber<?>> fibers = runtime == null ? new ArrayList<>() : new ArrayList<>(runtime.fibers);
        if (fibers.isEmpty()) return fibers;
        if (target == null) target = create(key, newComponent);

        for (Fiber<?> fiber : fibers) {
            fiber.replace(target, Inject.resolve(newComponent.inject()));
        }
        return fibers;
    }

    /** 已注册运行时的标识回调。 */
    public Set<Object> keys() {
        return internal.keySet();
    }

    public CollectionView values() {
        return new CollectionView(internal.values());
    }

    /** 对每个已注册运行时及其标识回调执行 {@code callback}。 */
    public void forEach(java.util.function.BiConsumer<Runtime, Object> callback) {
        for (Map.Entry<Object, Runtime> entry : internal.entrySet()) callback.accept(entry.getValue(), entry.getKey());
    }

    /** 只读视图，使调用方不依赖具体的集合类型。 */
    public static final class CollectionView extends java.util.AbstractCollection<Runtime> {
        private final java.util.Collection<Runtime> source;

        CollectionView(java.util.Collection<Runtime> source) {
            this.source = source;
        }

        @Override
        public java.util.Iterator<Runtime> iterator() {
            return source.iterator();
        }

        @Override
        public int size() {
            return source.size();
        }
    }

    /**
     * 把 {@code callback} 作为子组件运行，条件是 {@code deps} 中所有服务都可用，
     * 依赖变化时先卸载再重新运行。
     */
    public <T> Fiber<T> inject(Context owner, Object deps, Component callback) {
        return use(owner, callback.withInject(deps), null, null);
    }

    /** @deprecated 请改用 {@link Context#use} */
    @Deprecated
    public <T> Fiber<T> plugin(Context owner, Component component, Object config, Fiber.Options options) {
        return use(owner, component, config, options);
    }

    /** 在 {@code owner} 中实例化 {@code component} 并返回其 {@link Fiber}。 */
    @SuppressWarnings("unchecked")
    public <T> Fiber<T> use(Context owner, Component component, Object config, Fiber.Options options) {
        Object[] forwarded = forward(component);
        if (forwarded == null) {
            throw new IllegalArgumentException("invalid component, expect function or object with an \"apply\" method, received " + component);
        }
        owner.fiber().assertLive();

        Object callback = forwarded[0];
        Component target = (Component) forwarded[1];
        Runtime runtime = internal.get(callback);
        if (runtime == null) runtime = create(callback, target);
        return (Fiber<T>) new Fiber<>(owner, config, Inject.resolve(target.inject()), runtime, options);
    }

    /** {@code fiber / replace / status / error} 事件的监听器。 */
    public Disposable on(Context owner, String name, EventEmitter.Listener listener) {
        return events.on(owner, name, listener);
    }

    /** @return 已注册运行时的不可变列表。 */
    public List<Runtime> runtimes() {
        return Collections.list(Collections.enumeration(values()));
    }
}
