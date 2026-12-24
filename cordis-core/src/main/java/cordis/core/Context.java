package cordis.core;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

/**
 * 组件的执行环境。移植自 context.ts。
 *
 * <p>上下文是一条节点链：每个 {@link #extend()} 创建的子节点继承父节点的
 * 隔离表与拦截表，并用自有条目进行遮蔽。根上下文持有 {@link Loop}、{@link ServiceRegistry}、
 * {@link ComponentRegistry} 与全局 {@link EventEmitter}；
 * 其余上下文都经由父节点访问它们。</p>
 *
 * <p>TS 通过属性代理解析服务（{@code ctx.timer}）。Java 没有属性代理，
 * 所以同样的语义改为显式方法：读取用带 {@code inject} 检查的 {@link #get(String)} / {@link #get(Class)}，
 * 写入用 {@link #set(String, Object)} 与
 * {@link #provide(String, Object, Predicate)}。</p>
 */
public class Context {
    /** 共享的单线程执行器；本上下文的每个续体都在它上面运行。 */
    public final Loop loop;
    /** 根上下文（本上下文即根时就是它自己）。 */
    public final Context root;
    /** 链上的父节点，根上下文为 {@code null}。 */
    final Context proto;
    /** 派发接收者的事件过滤器（{@code ctx[Context.filter]}）；没有则为 {@code null}。 */
    Predicate<Context> filter;

    private final IsolateTable isolateTable;
    private final InterceptTable interceptTable;
    private Map<String, Object> meta;
    private final ServiceRegistry services;
    private final ComponentRegistry components;
    private final EventEmitter events;
    private Fiber<?> fiber;
    /** 仅 shadow 上下文非空：访问代码所在的位置；服务解析沿它，其余沿链上的使用处。 */
    private Context defSite;

    /** 创建根上下文。 */
    public Context() {
        this.loop = new Loop();
        this.root = this;
        this.proto = null;
        this.isolateTable = IsolateTable.root();
        this.interceptTable = InterceptTable.root();
        this.meta = Collections.emptyMap();
        this.services = new ServiceRegistry(this);
        this.components = new ComponentRegistry(this);
        this.events = new EventEmitter(this, "ctx[Context.events]", null);
        this.fiber = new Fiber<>(this, new HashMap<>(), new HashMap<>(), null, null);
        this.services.namespace("std");
        // 上面的注册属于根自身，而不属于某个副作用
        this.fiber.clearDisposables();
    }

    private Context(Context proto, IsolateTable isolate, InterceptTable intercept, Map<String, Object> meta) {
        this.loop = proto.loop;
        this.root = proto.root;
        this.proto = proto;
        this.isolateTable = isolate;
        this.interceptTable = intercept;
        this.meta = meta;
        this.services = proto.services;
        this.components = proto.components;
        this.events = proto.events;
    }

    /** 根 fiber 的上下文；本上下文即根时就是 {@code this}。 */
    public Context root() {
        return root;
    }

    /** 链上是否存在与本上下文关联的 fiber。 */
    public boolean hasFiber() {
        for (Context c = this; c != null; c = c.proto) {
            if (c.fiber != null) return true;
        }
        return false;
    }

    /** 与本上下文关联的 fiber（链上最近的一个）。 */
    @SuppressWarnings("unchecked")
    public <T> Fiber<T> fiber() {
        for (Context c = this; c != null; c = c.proto) {
            if (c.fiber != null) return (Fiber<T>) c.fiber;
        }
        throw new IllegalStateException("context without fiber");
    }

    /** 本上下文的定义处：访问代码所在的位置。 */
    public Context defSite() {
        return defSite != null ? defSite : this;
    }

    /** 本上下文的使用处：服务被消费的位置；shadow 上下文沿链上的父节点。 */
    public Context useSite() {
        return this;
    }

    /**
     * 以本上下文为使用处、{@code defSite} 为定义处的 shadow 上下文：
     * 服务解析沿 {@code defSite}，fiber、拦截、隔离与副作用沿本上下文。
     */
    public Context shadow(Context defSite) {
        if (this == defSite) return this;
        Context shadow = new Context(this, isolateTable, interceptTable, Collections.emptyMap());
        shadow.defSite = defSite;
        return shadow;
    }

    /** 本节点的自有属性（传给 {@link #extend(Map)} 的 {@code meta}）。 */
    public Map<String, Object> meta() {
        return Collections.unmodifiableMap(meta);
    }

    /** 沿原型链读取上下文属性（TS 中 {@code ctx[key]} 的普通属性）。 */
    public Object property(String name) {
        for (Context c = this; c != null; c = c.proto) {
            if (c.meta.containsKey(name)) return c.meta.get(name);
        }
        return null;
    }

    /** 沿原型链可读到的上下文属性名。 */
    public java.util.Set<String> propertyNames() {
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        for (Context c = this; c != null; c = c.proto) names.addAll(c.meta.keySet());
        return names;
    }

    /** 写入（{@code value} 为 {@code null} 时删除）本节点的上下文属性。 */
    public void setProperty(String name, Object value) {
        if (value == null) {
            if (!meta.containsKey(name)) return;
            Map<String, Object> own = new HashMap<>(meta);
            own.remove(name);
            meta = own;
        } else {
            setOwn(name, value);
        }
    }

    /** 创建继承自本上下文的子上下文。 */
    public Context extend() {
        return new Context(this, isolateTable, interceptTable, Collections.emptyMap());
    }

    /** 创建子上下文，其自有属性 {@code meta} 遮蔽继承来的属性。 */
    public Context extend(Map<String, Object> meta) {
        return new Context(this, isolateTable, interceptTable, new HashMap<>(meta));
    }

    Context extendWithFiber(Fiber<?> fiber) {
        Context child = new Context(this, isolateTable, interceptTable, Collections.emptyMap());
        child.fiber = fiber;
        return child;
    }

    /** 本上下文的隔离表。 */
    public IsolateTable isolate() {
        return isolateTable;
    }

    /** 本上下文的拦截表。 */
    public InterceptTable intercept() {
        return interceptTable;
    }

    /** 整个应用共享的服务注册表。 */
    public ServiceRegistry services() {
        return services;
    }

    /** 整个应用共享的组件注册表。 */
    public ComponentRegistry components() {
        return components;
    }

    /** 全局事件的发射器。 */
    public EventEmitter events() {
        return events;
    }

    /**
     * 为服务 {@code name} 创建带独立隔离域的子上下文：其下对 {@code name} 的读取、写入与
     * 提供都按 {@code label} 解析；省略时生成一个新的唯一标签。
     * 多次调用传同一个标签，则共享同一个隔离域。
     */
    public Context isolate(String name) {
        return new Context(this, isolateTable.set(name, new ServiceRegistry.Realm(name)), interceptTable, Collections.emptyMap());
    }

    public Context isolate(String name, Object label) {
        return new Context(this, isolateTable.set(name, label), interceptTable, Collections.emptyMap());
    }

    /** 创建子上下文，为服务 {@code name} 追加拦截元数据。 */
    public Context intercept(String name, Object config) {
        return new Context(this, isolateTable, interceptTable.set(name, config), Collections.emptyMap());
    }

    // ---- 服务访问（reflect.ts ServiceRegistry._handler） ----

    private IllegalStateException accessError(String message) {
        return new IllegalStateException(message);
    }

    /**
     * 读取服务 {@code name}（{@code reflect.ts ServiceRegistry.get}）：不要求声明 {@code inject}。
     *
     * @return 当前隔离域内没有 fiber 提供该服务，或者提供它的 fiber
     *         尚未就绪且 {@code this} 的定义处也拿不到它时，为 {@code null}
     */
    public Object get(String name) {
        return loop.call(() -> {
            // 命名空间等访问器式的条目
            ServiceRegistry.Accessor accessor = services.getAccessor(name);
            if (accessor != null) {
                try {
                    return accessor.get(this, null, null);
                } catch (IllegalStateException e) {
                    throw e;
                } catch (Throwable error) {
                    throw Errors.sneakyThrow(error);
                }
            }
            ServiceRegistry.Impl impl = services.getImpl(this, name, false);
            if (impl == null) return null;
            Context defSite = defSite();
            if (!impl.ctx.fiber().isReady()) {
                ServiceRegistry.Located located = ServiceRegistry.locate(defSite, name);
                if (located == null || located.impl != impl) return null;
            }
            // traced 值沿用属性读取时的定义处，服务方法通过 shadow 到达那里
            return Trace.trace(impl.value, this);
        });
    }

    /**
     * 属性式读取服务 {@code name}（{@code reflect.ts ServiceRegistry._handler.get}，即 TS 的 {@code ctx.foo}）：
     * 要求本上下文的定义处为 {@code name} 声明了 {@code inject}。
     *
     * @throws IllegalStateException 没有声明 {@code inject}、当前隔离域内没有 fiber 提供它、
     *         或者提供它的 fiber 处于非活动状态时抛出
     */
    public Object getStrict(String name) {
        return loop.call(() -> {
            ServiceRegistry.Accessor accessor = services.getAccessor(name);
            if (accessor != null) {
                try {
                    return accessor.get(this, null, null);
                } catch (IllegalStateException e) {
                    throw e;
                } catch (Throwable error) {
                    throw Errors.sneakyThrow(error);
                }
            }
            // 没有 fiber 的定义处根本无法声明 `inject`，所以保留根的不检查访问
            Context defSite = defSite();
            if (defSite.fiber().runtime == null) {
                ServiceRegistry.Impl impl = services.getImpl(name, false);
                return impl == null ? null : Trace.trace(impl.value, this);
            }
            IllegalStateException error = accessError("cannot get property \"" + name + "\" without inject");
            Object result = services.events.cascade("get", this, name, error, (java.util.function.Supplier<Object>) () -> {
                ServiceRegistry.Located located = ServiceRegistry.locate(defSite, name);
                if (located == null) throw Errors.sneakyThrow(error);
                if (located.impl != null) return Trace.trace(located.impl.value, this);
                throw Errors.sneakyThrow(accessError("cannot get required service \"" + name + "\" in inactive context"));
            });
            return result;
        });
    }

    /** 读取绑定到类型 {@code type} 的服务（见 {@link Service}）。 */
    public <T> T get(Class<T> type) {
        String name = Service.TYPES.get(type);
        if (name == null) {
            throw new IllegalArgumentException("no service is bound to " + type.getName());
        }
        // traced 视图是接口代理，所以类类型解析到原始实例
        Object value = type.isInterface() ? get(name) : services.getImpl(this, name, false).value;
        return type.cast(value);
    }

    /** 本上下文的命名空间 {@code name}：{@code ctx.namespace("std").get("timer")} 读取 {@code "std:timer"}。 */
    public Namespace namespace(String name) {
        return (Namespace) get(name);
    }

    /**
     * 替换当前 fiber 提供的服务 {@code name} 的值。
     *
     * @throws IllegalStateException 当前隔离域内没有提供 {@code name}，或者它
     *         由别的 fiber 提供时抛出
     */
    public boolean set(String name, Object value) {
        return loop.call(() -> set0(name, value));
    }

    private boolean set0(String name, Object value) {
        ServiceRegistry.Accessor accessor = services.getAccessor(name);
        if (accessor == null) {
            // 没有 fiber 的定义处根本无法声明 `inject`，所以保留根的不检查赋值
            if (fiber().runtime == null) return setOwn(name, value);
            IllegalStateException error = accessError("cannot set property \"" + name + "\" without provide");
            Object result = services.events.cascade("set", this, name, value, error, (java.util.function.Supplier<Object>) () -> services.set(this, name, value));
            return Boolean.TRUE.equals(result);
        }
        try {
            return accessor.set(this, value, null, null);
        } catch (Throwable error) {
            throw Errors.sneakyThrow(error);
        }
    }

    private boolean setOwn(String name, Object value) {
        Map<String, Object> own = new HashMap<>(meta);
        own.put(name, value);
        meta = own;
        return true;
    }

    /**
     * 注册一个服务实现，当前 fiber 卸载时自动移除。
     *
     * @param check 可选的可用性断言，以 traced 后的服务值求值
     * @return 清理器：注销该服务并等待其依赖方卸载
     */
    public AsyncDisposable provide(String name, Object value, Predicate<Object> check) {
        return loop.call(() -> services.provide(this, name, value, check));
    }

    public AsyncDisposable provide(String name, Object value) {
        return services.provide(this, name, value, null);
    }

    // ---- 组件注册表（component.ts） ----

    /** 把 {@code callback} 作为子组件运行，条件是 {@code deps} 中每个服务都可用。 */
    public <T> Fiber<T> inject(Object deps, Component callback) {
        return loop.call(() -> components.inject(this, deps, callback));
    }

    /** 在本上下文中以 {@code config} 实例化 {@code component} 并返回它的 fiber。 */
    public <T> Fiber<T> use(Component component, Object config, Fiber.Options options) {
        // fiber 的 setup 同步推进状态，必须与循环线程互斥（TS 里只有一条线程）。
        return loop.call(() -> components.use(this, component, config, options));
    }

    public <T> Fiber<T> use(Component component, Object config) {
        return use(component, config, null);
    }

    public <T> Fiber<T> use(Component component) {
        return use(component, null, null);
    }

    public <T> Fiber<T> use(Component.Body body, Object config) {
        return use(Component.of(body), config, null);
    }

    public <T> Fiber<T> use(Component.Body body) {
        return use(Component.of(body), null, null);
    }

    /** 把 {@code callback} 作为子组件运行，条件是 {@code deps} 可用。 */
    public <T> Fiber<T> inject(Object deps, Component.Body callback) {
        return inject(deps, Component.of(callback));
    }

    /** @deprecated 请改用 {@link #use} */
    @Deprecated
    public <T> Fiber<T> plugin(Component component, Object config, Fiber.Options options) {
        return use(component, config, options);
    }

    // ---- fiber（fiber.ts） ----

    /** 在本上下文的 fiber 上注册一个可回滚的副作用。 */
    public AsyncDisposable effect(EffectSetup setup, String label) {
        return loop.call(() -> fiber().effect(setup, label));
    }

    public AsyncDisposable effect(EffectSetup setup) {
        return fiber().effect(setup, null);
    }

    /** 把 {@code callback} 作为本上下文 fiber 的活动任务运行。 */
    public <R> CompletableFuture<R> task(java.util.function.Supplier<Object> callback) {
        return loop.call(() -> fiber().task(callback));
    }

    /** 当前执行的 abort 信号，fiber 一开始卸载即触发 abort。 */
    public AbortSignal signal() {
        return fiber().signal();
    }

    /** 卸载本上下文的 fiber，并以当前配置重新加载。 */
    public void restart() {
        fiber().restart();
    }

    /** 为本上下文的 fiber 提交一次配置更新。 */
    public CompletableFuture<Void> update(Object config) {
        return fiber().update(config);
    }

    /** 替换本上下文 fiber 的依赖声明。 */
    public void setInject(Object inject) {
        fiber().setInject(inject);
    }

    /** 销毁本上下文的 fiber。 */
    public CompletableFuture<Void> dispose() {
        Fiber<?> target = fiber();
        try {
            return target.dispose();
        } catch (Throwable error) {
            return F.failed(error);
        }
    }

    // ---- 全局事件（events.ts） ----

    /** 注册全局事件监听器，本上下文的 fiber 卸载时自动移除。 */
    public Disposable on(String name, EventEmitter.Listener listener) {
        return loop.call(() -> events.on(this, name, listener));
    }

    /** 注册一个首次调用后即自动注销的监听器。 */
    public Disposable once(String name, EventEmitter.Listener listener) {
        return loop.call(() -> events.once(this, name, listener));
    }

    /** 同步派发全局事件。 */
    public void emit(String name, Object... args) {
        loop.run(() -> events.emit(name, args));
    }

    /** 异步派发全局事件，所有匹配的监听器并发执行。 */
    public CompletableFuture<Void> emitAsync(String name, Object... args) {
        return events.emitAsync(name, args);
    }

    /** 同步按序派发全局事件，直到某个监听器返回非 null 值。 */
    public Object bail(String name, Object... args) {
        return loop.call(() -> events.bail(name, args));
    }

    /** 异步按序派发全局事件，直到某个监听器返回非 null 值。 */
    public CompletableFuture<Object> bailAsync(String name, Object... args) {
        return events.bailAsync(name, args);
    }

    /** 派发一个以 {@code next} 续体为末参数的全局事件。 */
    public Object cascade(String name, Object... args) {
        return loop.call(() -> events.cascade(name, args));
    }

    /** @deprecated 请改用 {@link #emitAsync} */
    @Deprecated
    public CompletableFuture<Void> parallel(String name, Object... args) {
        return emitAsync(name, args);
    }

    /** @deprecated 请改用 {@link #bailAsync} */
    @Deprecated
    public CompletableFuture<Object> serial(String name, Object... args) {
        return bailAsync(name, args);
    }

    /** @deprecated 请改用 {@link #cascade} */
    @Deprecated
    public Object waterfall(String name, Object... args) {
        return cascade(name, args);
    }

    @Override
    public String toString() {
        return "Context <" + fiber().name() + ">";
    }
}
