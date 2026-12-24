package cordis.spec;

import cordis.core.AsyncDisposable;
import cordis.core.Context;
import cordis.core.Errors;
import cordis.core.Fiber;
import cordis.core.Inject;
import cordis.core.InterceptTable;
import cordis.core.IsolateTable;
import cordis.core.Schema;
import cordis.core.ServiceRegistry;
import cordis.logger.LoggerApi;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

/**
 * 在 spec fiber 的生命周期内实现一条组件声明，暴露 {@link #update(SpecConfig)} 来协调它、{@link #then()} 来等待它稳定，
 * 移植自 index.ts 的 {@code Spec}。
 */
public final class Spec {
    /** 绑定 {@link Spec} 实例到其 fiber 上下文的上下文属性键。 */
    public static final String key = "cordis.spec";
    /** 向后代 spec 提供 {@link SpecHost} 的上下文属性键。 */
    public static final String hostKey = "cordis.spec.host";

    /** 当前声明配置；每次更新都换成新的对象。 */
    public SpecConfig config;
    /** 在构造时从 {@code ctx[hostKey]} 读到的宿主。 */
    public final SpecHost host;
    /** 声明的上下文，即隔离边界：它拥有声明的隔离表，其 {@code fiber} 为 spec fiber。 */
    public final Context ctx;
    private final String baseUrl;
    /** 局部隔离域：以 {@code true} 隔离的每个服务对应的标签。 */
    private final Map<String, Object> realm = new HashMap<>();
    /** 本 spec 把自己作为 {@code spec} 服务提供的隔离域。 */
    private final Object specRealm;
    /** 解析后的 {@code inject}。 */
    private Map<String, Object> inject;
    private SpecRuntime runtime;
    /** 声明 {@code inject} 中服务的 fiber，{@code inject} 非空时存在。 */
    private Fiber<?> outerFiber;
    /** 声明的内部 fiber。 */
    private Fiber<?> innerFiber;
    private Throwable failure;
    /** 宿主的定位方法；没有时为 {@code null}。 */
    final Locate locate;
    /** 以 {@code path} 与 {@code offset} 定位声明源码。 */
    @FunctionalInterface
    public interface Locate {
        Expression.SourceLocation locate(Spec spec, List<Object> path, Integer offset);
    }

    /** 以 {@link Spec} 为组件实例的类组件；配置经 {@link #options()} 校验为 {@link SpecConfig}。 */
    public static cordis.core.Component component() {
        return new cordis.core.Component() {
            @Override
            public boolean isConstructor() {
                return true;
            }

            @Override
            public Object create(Context ctx, Object config) {
                return new Spec(ctx, (SpecConfig) config);
            }

            @Override
            public Object apply(Context ctx, Object config) {
                return null;
            }
        };
    }

    /** 自定义 fiber 选项，由宿主在 {@code use(Spec, config, options)} 时传入。 */
    public static Fiber.Options options() {
        Fiber.Options options = new Fiber.Options();
        options.config = (value, validate) -> {
            List<Schema.Issue> issues = validateSpecConfig(value);
            if (!issues.isEmpty()) throw new Errors.ValidationError(issues);
            return value instanceof SpecConfig ? (SpecConfig) value : SpecConfig.of(new LinkedHashMap<>((Map<String, Object>) value));
        };
        return options;
    }

    public Spec(Context ctx, SpecConfig config) {
        SpecHost host = (SpecHost) ctx.property(hostKey);
        if (host == null) throw new TypeError("spec host is not available on the context");
        this.host = host;
        Object fs = host.ctx().services().get(host.ctx(), "std:fs");
        this.baseUrl = fs instanceof BaseUrlProvider ? ((BaseUrlProvider) fs).baseUrl() : null;
        this.locate = (spec, path, offset) -> host.locate(spec, path, offset);
        this.config = config;

        this.specRealm = new Realm("spec");
        this.ctx = ctx.isolate("spec", specRealm);

        Spec self = this;
        // 副作用迭代器的拆除按逆序串行进行，所以 `spec` 服务在内部 fiber 卸载之后才撤回。
        AsyncDisposable[] provided = new AsyncDisposable[1];
        List<cordis.core.Disposable> disposers = new ArrayList<>();
        ctx.effect(() -> {
            provided[0] = self.ctx.provide("spec", self);
            disposers.add(() -> provided[0].dispose());
            // 写在 spec fiber 的上下文上，使 `fiber.ctx[Spec.key]` 能读到它
            ctx.setProperty(key, self);
            // 在首次求值之前，其错误可由宿主定位
            SpecRuntime.callHost(host, () -> host.attach(self));
            disposers.add(() -> {
                if (ctx.property(key) == self) ctx.setProperty(key, null);
                self.failure = null;
                self._stop();
                Fiber<?> inner = self.innerFiber;
                CompletableFuture<Void> task = inner == null ? CompletableFuture.completedFuture(null) : inner.settle().thenApply(v -> null);
                SpecRuntime.callHost(host, () -> host.detach(self, task));
                return task;
            });
            return disposers;
        }, "spec");

        ctx.fiber().on("update", args -> {
            this._update((SpecConfig) args[1]);
            return null;
        });

        this._updateIsolate();
        this._update(config);
    }

    /** 可选的 {@code std:fs} 视图：解析相对 {@code name} 的基准位置。 */
    public interface BaseUrlProvider {
        String baseUrl();
    }

    /** 本声明的 {@code id}，没有时为 {@code null}。 */
    public String id() {
        return config.id();
    }

    /**
     * 从最外层的 spec 到本 spec，经由包含各自宿主的 spec 串联起来。
     * 返回的各 spec 的 {@code id} 在第一个 spec 的宿主之下定位本 spec；
     * 遇到没有 {@code id} 的 spec 即停止；本 spec 没有 {@code id} 时返回 {@code null}。
     */
    public List<Spec> path() {
        if (id() == null) return null;
        Spec outer = (Spec) host.ctx().get("spec");
        List<Spec> result = outer == null ? new ArrayList<>() : outer.path();
        if (result == null) result = new ArrayList<>();
        result.add(this);
        return result;
    }

    /** 本 spec 的内部 fiber，运行 {@code name} 指定的组件。 */
    public Fiber<?> fiber() {
        return innerFiber;
    }

    /** 本 spec 的生命周期状态，即 {@code snapshot().state}。 */
    public Fiber.State state() {
        Fiber.Snapshot snapshot = snapshot();
        return snapshot == null ? null : snapshot.state;
    }

    /** 当前运行时，有外部 fiber 时由其 {@code apply} 构造，否则由 {@code _start()} 在 {@code ctx} 上构造。 */
    SpecRuntime runtime() {
        return runtime;
    }

    void setRuntime(SpecRuntime value) {
        runtime = value;
    }

    Fiber<?> innerFiber() {
        return innerFiber;
    }

    void setInnerFiber(Fiber<?> value) {
        innerFiber = value;
    }

    /** 当前失败原因，没有时为 {@code null}。 */
    public Throwable failure() {
        return failure;
    }

    String baseUrl() {
        return baseUrl;
    }

    /** 按 {@code path} 定位声明源码；宿主没有 {@code locate} 时为 {@code null}。 */
    Expression.SourceLocation locatePath(List<Object> path, Integer offset) {
        return locate.locate(this, path, offset);
    }

    /**
     * 声明的生命周期快照，按顺序取第一个成立的项：
     * spec fiber 不为 {@code ACTIVE} 时取其快照；已开始卸载但未结束的内部 fiber；
     * {@code inject} 求值失败为 {@code FAILED}；声明 {@code inject} 中服务的 fiber 不为 {@code ACTIVE}；
     * 其他字段求值失败或组件导入失败为 {@code FAILED}；导入中为 {@code LOADING}；
     * 尚未开始卸载的内部 fiber；否则为 {@code null}。
     */
    public Fiber.Snapshot snapshot() {
        Fiber<?> specFiber = ctx.fiber();
        if (specFiber.state() != Fiber.State.ACTIVE) return specFiber.snapshot();
        Fiber<?> inner = innerFiber;
        if (inner != null && inner.isDisposed() && inner.state() != Fiber.State.DISPOSED) return inner.snapshot();
        if (failure != null) return new Fiber.Snapshot(Fiber.State.FAILED, Collections.emptyList(), null, failure, null);
        Fiber<?> outer = outerFiber;
        if (outer != null && outer.state() != Fiber.State.ACTIVE) return outer.snapshot();
        if (runtime != null) {
            if (runtime.failure() != null) return new Fiber.Snapshot(Fiber.State.FAILED, Collections.emptyList(), null, runtime.failure(), null);
            if (runtime.importTask() != null) return new Fiber.Snapshot(Fiber.State.LOADING, Collections.emptyList(), null, null, runtime.importTask());
        }
        if (inner != null && !inner.isDisposed()) return inner.snapshot();
        return null;
    }

    /**
     * 在本 spec 求值 {@code disabled}、{@code intercept} 与 {@code config} 的上下文中求值一个 JavaScript 表达式。
     *
     * @throws Errors.FiberError 本 spec 已销毁（{@code DISPOSED}），或 {@code inject} 的服务不可用（{@code NOT_LIVE}）
     */
    public Object evaluate(String expr) {
        if (ctx.property(key) != this) throw new Errors.FiberError(Errors.FiberError.Code.DISPOSED);
        Context target = outerFiber != null ? (runtime == null ? null : runtime.ctx) : ctx;
        if (target == null) throw new Errors.FiberError(Errors.FiberError.Code.NOT_LIVE, Collections.singletonList("the services of inject are unavailable"));
        return Expression.evaluate(target, expr);
    }

    /** 通过 spec fiber 更新声明。 */
    public CompletableFuture<Void> update(SpecConfig options) {
        if (ctx.property(key) != this) {
            CompletableFuture<Void> failed = new CompletableFuture<>();
            failed.completeExceptionally(new Errors.FiberError(Errors.FiberError.Code.DISPOSED));
            return failed;
        }
        return ctx.fiber().update(options);
    }

    private void _update(SpecConfig next) {
        SpecConfig prev = this.config;
        this.config = next;
        this.failure = null;

        // step 1: 隔离，先于任何求值或创建 fiber 的步骤；构造时应用初始隔离
        if (!Expression.deepEqual(next.isolate(), prev.isolate())) this._updateIsolate();

        // step 2: 字面量 `disabled: true` 不需要任何服务
        if (Boolean.TRUE.equals(next.disabled())) {
            this._stop();
            this.inject = null;
            return;
        }

        // step 3: 只有空与非空声明之间的切换才改变上下文
        Fiber<?> outer = this.outerFiber;
        if (this.inject == null || !Expression.deepEqual(next.inject(), prev.inject())) {
            boolean initialized = this.inject != null;
            this._resolveInject(next.inject());
            boolean nowEmpty = this.inject == null || this.inject.isEmpty();
            if (!initialized || this.inject == null || nowEmpty != (outer == null)) {
                this._stop();
                if (this.inject != null) this._start();
                return;
            }
            if (outer != null) {
                boolean loading = outer.state() == Fiber.State.LOADING;
                outer.setInject(this.inject);
                // 进行中的外部加载可能用旧绑定求值新声明；重启可能重复导入，但该加载尚未创建内部 fiber。
                if (loading) {
                    outer.restart();
                    return;
                }
            }
        }

        // step 4: 声明的其余部分；没有 SpecRuntime 时，外部 fiber 稍后构造的那个读取 this.config
        if (outer != null && (outer.isDisposed() || !outer.isLive())) return;
        if (runtime != null) runtime.update(next);
    }

    /** 把 {@code inject} 求值到 {@link #inject}，失败时为 {@code null}。 */
    private void _resolveInject(Object inject) {
        try {
            Object value = Expression.interpolate(this.ctx, inject, Collections.singletonList("inject"), this::locatePath);
            if (value != null && !(value instanceof Map) && !(value instanceof List)) {
                throw new SpecRuntime.TypeError("inject must evaluate to an array or an object");
            }
            this.inject = Inject.resolve(value);
        } catch (RuntimeException | Error error) {
            SpecRuntime.report(host, error);
            this.failure = error;
            this.inject = null;
        }
    }

    private void _start() {
        if (inject.isEmpty()) {
            new SpecRuntime(this.ctx);
            return;
        }
        Spec self = this;
        cordis.core.Component component = new cordis.core.Component() {
            @Override
            public Object apply(Context ctx, Object config) {
                SpecRuntime runtime = new SpecRuntime(ctx);
                return (cordis.core.Disposable) () -> {
                    runtime.dispose();
                    return null;
                };
            }

            @Override
            public Map<String, Object> inject() {
                return inject;
            }
        };
        this.outerFiber = this.ctx.use(component, null, new Fiber.Options());
    }

    private void _stop() {
        // 内部 fiber 在外部 fiber 等待它之前被分离
        if (runtime != null) runtime.dispose();
        Fiber<?> fiber = this.outerFiber;
        this.outerFiber = null;
        if (fiber != null) fiber.dispose();
    }

    /** 不透明的隔离标签；代替 TS 的 {@code Symbol(description)}。 */
    static final class Realm {
        final String description;
        static int counter;

        Realm(String description) {
            this.description = description + "#" + ++counter;
        }

        @Override
        public String toString() {
            return description;
        }
    }

    /** 全局域中服务的标签，所有以同一标签隔离同一服务的声明共享。 */
    static Object accessGlobal(String key, String label) {
        return "cordis.isolate." + quote(key) + "@" + quote(label);
    }

    static String quote(String value) {
        return value.matches("\\w*") ? value : JSON.quote(value);
    }

    /**
     * {@code table} 是否经由 {@code boundary} 解析 {@code name}，即 {@code boundary} 在 {@code table}
     * 的原型链上，且二者之间没有表映射 {@code name}。
     */
    static boolean within(IsolateTable table, IsolateTable boundary, String name) {
        for (IsolateTable t = table; t != null; t = t.parent) {
            if (t == boundary) return true;
            if (t.hasOwn(name)) return false;
        }
        return false;
    }

    /** 一次转移：旧标签、新标签，以及提供者是否经由边界解析该名称。 */
    static final class Diff {
        final Object from;
        final Object to;
        final boolean inside;

        Diff(Object from, Object to, boolean inside) {
            this.from = from;
            this.to = to;
            this.inside = inside;
        }
    }

    /**
     * 把 {@code isolate} 应用到隔离边界：交换其隔离表、转移随边界的实现，并通知受影响的 fiber。
     * 变更同步完成，使之后的隔离变更从一致的注册表计算差异。
     */
    private void _updateIsolate() {
        IsolateTable table = ctx.isolate();
        IsolateTable parent = ctx.fiber().parent.isolate();
        ServiceRegistry services = ctx.services();
        SpecHost host = this.host;

        // step 1: 生成新的隔离映射
        Map<String, Object> newMap = new LinkedHashMap<>();
        Object isolate = config.isolate();
        if (isolate instanceof Map) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) isolate).entrySet()) {
                String name = String.valueOf(entry.getKey());
                Object label = entry.getValue();
                newMap.put(name, Boolean.TRUE.equals(label)
                        ? realm.computeIfAbsent(name, k -> new Realm(name + "#" + (config.id() != null ? config.id() : config.name())))
                        : accessGlobal(name, String.valueOf(label)));
            }
        }
        // `spec` 服务的域是固定的，所以从不参与差异
        newMap.put("spec", specRealm);

        // step 2: 生成服务差异；inside：提供者是否经由边界解析该名称
        Map<String, Diff> diff = new LinkedHashMap<>();
        Set<String> names = new java.util.LinkedHashSet<>();
        collect(names, table);
        names.addAll(newMap.keySet());
        for (String name : names) {
            Object oldKey = table.get(name), newKey = newMap.get(name);
            if (newKey == oldKey || (newKey != null && newKey.equals(oldKey))) continue;
            boolean inside = false;
            for (Object symbol : new Object[] {oldKey, newKey}) {
                if (symbol == null) continue;
                ServiceRegistry.Impl impl = services.store.get(symbol);
                if (impl == null) continue;
                if (!hasFiber(impl.ctx)) {
                    SpecRuntime.warn(host, new IllegalStateException("expected service " + name + " to be implemented"));
                    continue;
                }
                // 提供者的上下文，它可能把该名称与它的 fiber 隔离开
                inside = within(impl.ctx.isolate(), table, name);
                diff.put(name, new Diff(oldKey, newKey, inside));
                if (!inside) break;
            }
        }

        // step 3: 为转移的上下文设置原型，并原地交换自有键
        for (Map.Entry<String, Object> entry : newMap.entrySet()) {
            table.put(entry.getKey(), entry.getValue());
        }

        // step 4: 替换服务实现
        for (Diff d : diff.values()) {
            ServiceRegistry.Impl impl = services.store.get(d.from);
            if (d.inside && impl != null && !services.store.containsKey(d.to)) {
                services.store.put(d.to, impl);
                services.store.remove(d.from);
                impl.isolate = d.to;
            }
        }

        // step 5: 反射通知
        for (int side = 0; side < 2; side++) {
            Context notifier = ctx;
            for (Map.Entry<String, Diff> entry : diff.entrySet()) {
                Object symbol = side == 0 ? entry.getValue().from : entry.getValue().to;
                if (symbol != null) notifier = notifier.isolate(entry.getKey(), symbol);
            }
            final int current = side;
            notifier.services().notify(new ArrayList<>(diff.keySet()), (target, name) -> {
                Diff d = diff.get(name);
                Object symbol = current == 0 ? d.from : d.to;
                return symbol != null && target.isolate().get(name) == symbol && within(target.isolate(), table, name) != d.inside;
            });
        }
    }

    /** 沿原型链收集 {@code for...in} 会枚举到的名称。 */
    private static void collect(Set<String> names, IsolateTable table) {
        for (IsolateTable t = table; t != null; t = t.parent) names.addAll(t.own().keySet());
    }

    static boolean hasFiber(Context ctx) {
        return ctx.hasFiber();
    }

    /** 进行中的工作，空闲时为 {@code null}。 */
    public CompletableFuture<?> inertia() {
        Fiber<?> inner = this.innerFiber;
        CompletableFuture<?> result = ctx.fiber().inertia();
        if (result != null) return result;
        if (outerFiber != null && outerFiber.inertia() != null) return outerFiber.inertia();
        // 被分离的内部 fiber 在稳定后还会停留几个微任务
        if (inner != null && inner.isDisposed() && inner.state() != Fiber.State.DISPOSED) return inner.settle();
        return runtime == null ? null : runtime._pending();
    }

    private CompletableFuture<Fiber.Snapshot> _settle() {
        CompletableFuture<Fiber.Snapshot> result = new CompletableFuture<>();
        step(result);
        return result;
    }

    private void step(CompletableFuture<Fiber.Snapshot> result) {
        CompletableFuture<?> pending;
        try {
            pending = inertia();
        } catch (RuntimeException | Error e) {
            result.completeExceptionally(e);
            return;
        }
        if (pending == null) {
            result.complete(snapshot());
        } else {
            loopFlat(pending).whenComplete((v, e) -> {
                if (e != null) {
                    result.completeExceptionally(e);
                } else {
                    step(result);
                }
            });
        }
    }

    private static CompletableFuture<Void> loopFlat(CompletableFuture<?> pending) {
        return pending.thenApply(v -> null);
    }

    /** 等待本 spec 稳定下来后的快照。 */
    public CompletableFuture<Fiber.Snapshot> settle() {
        return _settle();
    }

    /**
     * 等待本 spec 稳定，然后：
     * 状态为 {@code FAILED} 时以失败原因拒绝；为 {@code ACTIVE} 时以组件实例兑现；否则以 {@code null} 兑现。
     */
    public <T> CompletableFuture<T> then(java.util.function.Function<Object, T> onFulfilled, java.util.function.Function<Throwable, T> onRejected) {
        return _settle().thenCompose(snapshot -> {
            if (snapshot != null && snapshot.state == Fiber.State.FAILED) {
                Throwable reason = snapshot.reason;
                if (onRejected == null) {
                    CompletableFuture<T> failed = new CompletableFuture<>();
                    failed.completeExceptionally(reason);
                    return failed;
                }
                return CompletableFuture.completedFuture(onRejected.apply(reason));
            }
            Object value = snapshot != null && snapshot.state == Fiber.State.ACTIVE ? snapshot.value : null;
            return CompletableFuture.completedFuture(onFulfilled == null ? (T) value : onFulfilled.apply(value));
        });
    }

    /** 等待本 spec 稳定：{@code FAILED} 时抛出原因，否则返回组件实例或 {@code null}。 */
    public CompletableFuture<Object> settleValue() {
        return then(java.util.function.Function.identity(), null);
    }

    /** TS 里最小化的 JSON 字符串引用。 */
    static final class JSON {
        static String quote(String value) {
            StringBuilder sb = new StringBuilder("\"");
            for (char c : value.toCharArray()) {
                if (c == '"' || c == '\\') sb.append('\\').append(c);
                else if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                else sb.append(c);
            }
            return sb.append('"').toString();
        }
    }

    /** 声明的配置，对应 TS 的 {@code SpecConfig}。 */
    public static final class SpecConfig {
        public final Map<String, Object> value;

        SpecConfig(Map<String, Object> value) {
            this.value = value;
        }

        /** 包装一个已校验的声明对象。 */
        public static SpecConfig of(Map<String, Object> value) {
            return new SpecConfig(value);
        }

        /** 校验 {@code value} 是否符合声明结构，失败时抛出 {@link Errors.ValidationError}。 */
        public static SpecConfig from(Object value) {
            List<Schema.Issue> issues = validateSpecConfig(value);
            if (!issues.isEmpty()) throw new Errors.ValidationError(issues);
            return value instanceof SpecConfig ? (SpecConfig) value : SpecConfig.of(new LinkedHashMap<>((Map<String, Object>) value));
        }

        public String id() {
            Object id = value.get("id");
            return id == null ? null : String.valueOf(id);
        }

        public String name() {
            Object name = value.get("name");
            return name == null ? null : String.valueOf(name);
        }

        public Object config() {
            return value.get("config");
        }

        public Object disabled() {
            return value.get("disabled");
        }

        public Object intercept() {
            return value.get("intercept");
        }

        public Object inject() {
            return value.get("inject");
        }

        public Object isolate() {
            return value.get("isolate");
        }

        /** 合并 {@code patch} 后的副本。 */
        public SpecConfig with(Map<String, Object> patch) {
            Map<String, Object> next = new LinkedHashMap<>(value);
            next.putAll(patch);
            return new SpecConfig(next);
        }

        /** 用 {@code next} 的内容覆盖本配置（写回时不替换对象身份）。 */
        static void replace(SpecConfig target, SpecConfig next) {
            target.value.clear();
            target.value.putAll(next.value);
        }

        @Override
        public String toString() {
            return value.toString();
        }
    }

    /** TS 的 {@code TypeError}：声明结构或求值结果不合法。 */
    public static final class TypeError extends RuntimeException {
        public TypeError(String message) {
            super(message);
        }
    }

    /** 把 {@code value} 校验为声明配置；返回问题列表，空列表表示合法。 */
    public static List<Schema.Issue> validateSpecConfig(Object raw) {
        Object value = raw instanceof SpecConfig ? ((SpecConfig) raw).value : raw;
        List<Schema.Issue> issues = new ArrayList<>();
        if (!(value instanceof Map)) {
            issues.add(new Schema.Issue("spec must be an object"));
            return issues;
        }
        Map<?, ?> map = (Map<?, ?>) value;
        check(issues, map, "id", "a non-empty string", val -> val instanceof String && !((String) val).isEmpty(), false);
        check(issues, map, "name", "a string", val -> val instanceof String, true);
        check(issues, map, "disabled", "a boolean", val -> val instanceof Boolean || Expression.isJsExpr(val), false);
        check(issues, map, "intercept", "an object", Expression::isObject, false);
        check(issues, map, "inject", "an array or an object", val -> val instanceof List || Expression.isObject(val), false);
        if (map.get("inject") instanceof List) {
            List<?> list = (List<?>) map.get("inject");
            for (int index = 0; index < list.size(); index++) {
                if (list.get(index) instanceof String) continue;
                issues.add(new Schema.Issue("inject." + index + " must be a string", "inject", index));
            }
        }
        Object isolate = map.get("isolate");
        if (isolate != null && !(isPlainObject(isolate))) {
            issues.add(new Schema.Issue("isolate must be an object", "isolate"));
        } else if (isPlainObject(isolate)) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) isolate).entrySet()) {
                Object label = entry.getValue();
                if (Boolean.TRUE.equals(label) || label instanceof String) continue;
                issues.add(new Schema.Issue("isolate." + entry.getKey() + " must be true or a string", "isolate", entry.getKey()));
            }
        }
        return issues;
    }

    static boolean isPlainObject(Object value) {
        return value instanceof Map;
    }

    static void check(List<Schema.Issue> issues, Map<?, ?> value, String key, String expected, java.util.function.Predicate<Object> valid, boolean required) {
        Object field = value.get(key);
        if (field == null) {
            if (required) issues.add(new Schema.Issue(key + " is required", key));
        } else if (!valid.test(field)) {
            issues.add(new Schema.Issue(key + " must be " + expected, key));
        }
    }

}
