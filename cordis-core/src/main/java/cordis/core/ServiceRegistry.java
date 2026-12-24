package cordis.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

/**
 * 安装在根上下文上的服务注册表，管理服务的注册、解析
 * 与通知。移植自 reflect.ts（{@code ServiceRegistry} 以及 {@code Context}
 * 的属性处理器）。
 *
 * <p>没有属性代理，TS 处理器改为 {@link Context} 上的显式方法
 * （{@code get / set / provide}），每个方法都把发起访问的上下文作为 {@code owner} 传入。</p>
 */
public final class ServiceRegistry {
    /** {@link #props} 中普通服务属性的标记。 */
    static final Object SERVICE = new Object() {
        @Override
        public String toString() {
            return "service";
        }
    };

    /** 由 {@code get} 与可选 {@code set} 钩子支撑的计算型上下文属性（reflect.ts {@code Property.Accessor}）。 */
    public interface Accessor {
        Object get(Context ctx, Object receiver, Throwable error);
        default boolean set(Context ctx, Object value, Object receiver, Throwable error) {
            return false;
        }
    }

    /** 活动服务实现记录（reflect.ts {@code Impl}）。 */
    public static final class Impl {
        public final String name;
        public final Context ctx;
        /** 当前执行持有该实现的 fiber。 */
        public final Set<Fiber<?>> dependents = new LinkedHashSet<>();
        Runnable release;
        Object value;
        final Predicate<Object> check;
        /** 实际的隔离标签；被阻塞的转移发生后可能与提供者上下文不同。 */
        public Object isolate;

        Impl(String name, Context ctx, Object value, Predicate<Object> check, Object isolate) {
            this.name = name;
            this.ctx = ctx;
            this.value = value;
            this.check = check;
            this.isolate = isolate;
        }
    }

    /** {@link #locate} 的结果。 */
    public static final class Located {
        public final Fiber<?> fiber;
        public final Impl impl;

        Located(Fiber<?> fiber, Impl impl) {
            this.fiber = fiber;
            this.impl = impl;
        }
    }

    /**
     * 从定义处 {@code ctx} 出发，沿其 fiber 向上解析对服务 {@code name} 的一次访问。
     *
     * @return 同一隔离域内有 fiber 提供该服务时返回 {@code impl}，某个
     *         fiber 声明了它时返回 {@code fiber}，无人声明或向上走到
     *         再次隔离 {@code name} 的上下文时返回 {@code null}。
     */
    static Located locate(Context ctx, String name) {
        Object key = ctx.isolate().get(name);
        IsolateTable table = ctx.isolate();
        Fiber<?> fiber = ctx.fiber();
        while (true) {
            Impl impl = null;
            for (Impl provision : fiber.provisions) {
                if (provision.name.equals(name) && provision.ctx.isolate().get(name) == key) impl = provision;
            }
            if (impl != null) return new Located(null, impl);
            while (table != fiber.ctx.isolate()) {
                if (table == null || table.hasOwn(name)) return null;
                table = table.parent;
            }
            Map<String, Impl> committed = fiber.committed;
            boolean declared = committed != null ? committed.containsKey(name) : fiber.inject().containsKey(name);
            if (declared) return new Located(fiber, committed == null ? null : committed.get(name));
            if (fiber.runtime == null) return null;
            fiber = fiber.parent.fiber();
        }
    }

    /** 隔离标签到活动实现记录的映射。 */
    public final Map<Object, Impl> store = new HashMap<>();
    final Map<String, Object> props = new LinkedHashMap<>();
    private final Map<String, Set<Fiber<?>>> dependents = new HashMap<>();
    private final Context ctx;
    final EventEmitter events;

    ServiceRegistry(Context ctx) {
        this.ctx = ctx;
        this.events = new EventEmitter(ctx, "ctx[Context.services]", null);
    }

    /** 上下文是否声明了 {@code name}（服务或访问器属性）。 */
    public boolean isDeclared(String name) {
        return props.containsKey(name);
    }

    /** 为 {@code name} 声明的访问器；不是访问器属性时为 {@code null}。 */
    ServiceRegistry.Accessor getAccessor(String name) {
        Object def = props.get(name);
        return def instanceof Accessor ? (Accessor) def : null;
    }

    /** 在当前隔离域中查找 {@code name} 的 {@link Impl}。 */
    Impl getImpl(String name, boolean strict) {
        return getImpl(ctx, name, strict);
    }

    /** 在 {@code owner} 的隔离域中解析 {@code name}。 */
    public Impl getImpl(Context owner, String name, boolean strict) {
        Object key = owner.isolate().get(name);
        Impl impl = key == null ? null : store.get(key);
        if (impl == null) return null;
        if (strict && !impl.ctx.fiber().isReady()) return null;
        return impl;
    }

    /**
     * 不要求 {@code inject} 地读取服务值。
     *
     * @return 当前隔离域内没有 fiber 提供该服务，或者提供它的 fiber
     *         尚未就绪且调用方既不提供也未声明它时，为 {@code null}。
     */
    public Object get(Context owner, String name) {
        return owner.loop.call(() -> {
            Impl impl = getImpl(owner, name, false);
            if (impl == null) return null;
            Context defSite = owner.defSite();
            if (!impl.ctx.fiber().isReady()) {
                Located located = locate(defSite, name);
                if (located == null || located.impl != impl) return null;
            }
            return Trace.trace(impl.value, owner);
        });
    }

    /** 替换当前 fiber 提供的服务的值。 */
    public boolean set(Context owner, String name, Object value) {
        Object key = owner.isolate().get(name);
        Impl impl = key == null ? null : store.get(key);
        if (impl == null) throw new IllegalStateException("cannot set property \"" + name + "\" without provide");
        if (impl.ctx.fiber() != owner.fiber()) {
            throw new IllegalStateException("cannot set property \"" + name + "\" in multiple fibers");
        }
        impl.value = value;
        return true;
    }

    /**
     * 注册一个服务实现，卸载时自动移除。
     *
     * @param check 可选的可用性断言，以 traced 后的服务值求值
     * @return 清理器：注销该服务并等待其依赖方卸载
     */
    public AsyncDisposable provide(Context owner, String name, Object value, Predicate<Object> check) {
        return owner.fiber().effect(() -> {
            Object def = props.get(name);
            if (def == null) {
                props.put(name, SERVICE);
            } else if (def instanceof Accessor) {
                throw new IllegalStateException("property \"" + name + "\" is already declared as accessor");
            }
            ctx.isolate().bindIfAbsent(name, new Realm(name));
            Object key = owner.isolate().get(name);
            Impl impl = new Impl(name, owner, value, check, key);
            if (store.containsKey(key)) {
                throw new IllegalStateException("service \"" + name + "\" has been registered at <" + store.get(key).ctx.fiber().name() + ">");
            }
            store.put(key, impl);
            owner.fiber().provisions.add(impl);
            if (owner.fiber().isReady()) notify(Collections.singletonList(name));
            return (Disposable) () -> {
                CompletableFuture<Void> released = new CompletableFuture<>();
                if (store.get(impl.isolate) == impl) store.remove(impl.isolate);
                owner.isolate(name, impl.isolate).services().notify(Collections.singletonList(name));
                impl.release = () -> released.complete(null);
                if (impl.dependents.isEmpty()) released.complete(null);
                // 已退役的绑定不会再获得新依赖方，只需等待它们清理完毕
                return owner.loop.flat(released, (v, e) -> {
                    impl.release = null;
                    // 在依赖清理之前保证自身可访问
                    owner.fiber().provisions.remove(impl);
                    return null;
                });
            };
        }, "ctx.provide(\"" + name + "\")");
    }

    /** 不透明的隔离标签；代替 TS 中隔离域的 {@code Symbol(name)}。 */
    static final class Realm {
        private final String name;
        private static int counter;

        Realm(String name) {
            this.name = name + "#" + ++counter;
        }

        @Override
        public String toString() {
            return name;
        }
    }

    /** 在注册表自身的隔离域内，重新评估依赖 {@code names} 的 fiber。 */
    public void notify(List<String> names) {
        notify(names, (target, name) -> target.isolate().get(name) == ctx.isolate().get(name));
    }

    public void notify(List<String> names, BiPredicate<Context, String> filter) {
        // 在任何刷新之前收集，循环期间依赖方的变化不会影响它
        Set<Fiber<?>> fibers = new LinkedHashSet<>();
        for (String name : names) {
            Set<Fiber<?>> set = dependents.get(name);
            if (set != null) fibers.addAll(set);
        }
        for (Fiber<?> fiber : fibers) fiber.notifyDependents(names, filter);
        for (String name : names) {
            Context self = ctx.extend();
            self.filter = target -> filter.test(target, name);
            try {
                Impl impl = getImpl(name, false);
                events.emitTo(self, "service", name, impl == null ? null : impl.value);
            } catch (Throwable error) {
                ctx.components().reportError(ctx.fiber(), error);
            }
        }
    }

    void track(Fiber<?> fiber, String name) {
        dependents.computeIfAbsent(name, k -> new LinkedHashSet<>()).add(fiber);
    }

    void untrack(Fiber<?> fiber, String name) {
        Set<Fiber<?>> set = dependents.get(name);
        if (set != null && set.remove(fiber) && set.isEmpty()) dependents.remove(name);
    }

    /** 定义一个由 {@code accessor} 支撑的计算型上下文属性。 */
    public AsyncDisposable accessor(Context owner, String name, Accessor accessor) {
        return owner.fiber().effect(() -> {
            Object def = props.get(name);
            if (def != null) {
                throw new IllegalStateException("property \"" + name + "\" is already declared as " + def);
            }
            props.put(name, accessor);
            return (Disposable) () -> props.remove(name);
        }, "ctx.accessor(\"" + name + "\")");
    }

    /** 把 {@code name:key} 服务作为 {@code name} 的 {@link Context#namespace} 暴露出来。 */
    public AsyncDisposable namespace(String name) {
        return accessor(ctx, name, new Accessor() {
            @Override
            public Object get(Context c, Object receiver, Throwable error) {
                return new Namespace(c, name);
            }

            @Override
            public boolean set(Context c, Object value, Object receiver, Throwable error) {
                return false;
            }
        });
    }

    /** 经由 owner 的上下文追踪监听器的每个服务参数（reflect.ts {@code _bind}）。 */
    EventEmitter.Listener bind(Context owner, EventEmitter.Listener listener) {
        return args -> {
            for (int i = 0; i < args.length; i++) {
                if (args[i] instanceof Service) args[i] = Trace.trace(args[i], owner);
            }
            return listener.invoke(args);
        };
    }

    /** 注册表 {@code service / get / set} 事件的监听器。 */
    public Disposable on(Context owner, String name, EventEmitter.Listener listener) {
        return events.on(owner, name, listener);
    }
}
