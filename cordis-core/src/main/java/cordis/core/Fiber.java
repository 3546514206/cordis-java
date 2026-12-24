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
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * 表示组件的一次实例化，管理其生命周期、副作用、配置
 * 更新与活动任务。移植自 fiber.ts。
 *
 * @param <T> 类组件处于活动状态时暴露的类实例
 * @see <a href="https://cordis.dev/guide/cordis/advanced/fiber">Fiber</a>
 */
public final class Fiber<T> {
    /** {@link Fiber} 的生命周期状态。 */
    public enum State {
        /** 等待 {@code inject} 中声明的必需服务就绪。 */
        PENDING,
        /** 加载前等待异步配置校验。 */
        VALIDATING,
        /** 正在执行组件及其初始化副作用。 */
        LOADING,
        /** 已加载并对外提供服务。 */
        ACTIVE,
        /** 校验或应用配置更新，期间继续提供服务。 */
        UPDATING,
        /** 等待依赖方 fiber 与活动任务结束，然后回滚已注册的副作用。 */
        UNLOADING,
        /** 在配置校验、加载或更新过程中失败。 */
        FAILED,
        /** 已永久销毁。 */
        DISPOSED,
    }

    /** fiber 的生命周期钩子（{@code Fiber.Options}）。 */
    public static final class Options {
        /** 包在默认校验步骤之外的自定义配置校验器。 */
        public BiFunction<Object, Validator, Object> config;
        /** 校验通过的更新被接受时同步调用。 */
        public Consumer<Object> commit;
        /** fiber 销毁过程中同步调用。 */
        public Runnable dispose;
    }

    /** fiber 的快照：其 {@link State} 以及与该状态关联的数据。 */
    public static final class Snapshot {
        public final State state;
        /** 当前不可用的必需服务（{@code PENDING}）。 */
        public final List<String> missing;
        /** 当前执行的实例（{@code ACTIVE} / {@code UPDATING}）。 */
        public final Object value;
        /** 失败原因（{@code FAILED}）。 */
        public final Throwable reason;
        /** 当前惯性阶段，已稳定时为 {@code null}。 */
        public final CompletableFuture<Void> inertia;

        public Snapshot(State state, List<String> missing, Object value, Throwable reason, CompletableFuture<Void> inertia) {
            this.state = state;
            this.missing = missing;
            this.value = value;
            this.reason = reason;
            this.inertia = inertia;
        }

        @Override
        public String toString() {
            return "Fiber.Snapshot{" + state + "}";
        }
    }

    /** 副作用的诊断标签树（{@code EffectMetadata}）。 */
    public static final class EffectMetadata {
        public final String label;
        public final List<EffectMetadata> children;

        EffectMetadata(String label, List<EffectMetadata> children) {
            this.label = label;
            this.children = children;
        }

        @Override
        public String toString() {
            return label == null ? "effect" : label;
        }
    }

    static final class Validation {
        static final int PENDING = 0, FULFILLED = 1, REJECTED = 2;
        int status;
        Object raw;
        Object value;
        Throwable reason;

        static Validation pending(Object raw) {
            Validation v = new Validation();
            v.status = PENDING;
            v.raw = raw;
            return v;
        }

        static Validation fulfilled(Object raw, Object value) {
            Validation v = new Validation();
            v.status = FULFILLED;
            v.raw = raw;
            v.value = value;
            return v;
        }

        static Validation rejected(Object raw, Throwable reason) {
            Validation v = new Validation();
            v.status = REJECTED;
            v.raw = raw;
            v.reason = reason;
            return v;
        }
    }

    static final class Update {
        final CompletableFuture<Void> promise = new CompletableFuture<>();
        Validation validation;

        Update(Object raw) {
            validation = Validation.pending(raw);
        }
    }

    static final class EffectNode {
        final String label;
        final Disposable dispose;
        final List<Disposable> children;

        EffectNode(String label, Disposable dispose, List<Disposable> children) {
            this.label = label;
            this.dispose = dispose;
            this.children = children;
        }
    }

    private interface Collector {
        void collect(Disposable dispose) throws Throwable;
    }

    // 标识与注册
    /** 在组件注册表内唯一，重启与销毁后仍保留。 */
    public final int id;
    /** 为本 fiber 的组件创建的上下文。 */
    public final Context ctx;
    /** 实例化该组件时所在的父上下文。 */
    public final Context parent;
    /** 共享的组件运行时，根 fiber 为 {@code null}。 */
    public ComponentRegistry.Runtime runtime;
    public final Fiber.Options options;
    final Loop loop;
    private final EventEmitter _events;
    private final AsyncDisposable _handle;

    // 生命周期
    private boolean _disposed = false;
    private State _state = State.PENDING;
    private CompletableFuture<Void> _inertia;
    private Consumer<Object> _interrupt;
    private Throwable _failure;
    private int _epoch = 0;
    private Object _instance;

    // 配置
    private Validation _validation;
    private final List<Update> _pendingUpdates = new ArrayList<>();

    // 注入的服务
    private Map<String, Object> _inject = new LinkedHashMap<>();
    private Map<String, Object> _declared = new LinkedHashMap<>();
    /** 已声明服务的可用实现，首次变更前与 {@code committed} 共享同一张表。 */
    private Map<String, ServiceRegistry.Impl> _staged = new LinkedHashMap<>();
    /** 本次执行持有的实现，直到下一次提交或卸载。 */
    Map<String, ServiceRegistry.Impl> committed;

    // 提供的服务
    final Set<ServiceRegistry.Impl> provisions = new LinkedHashSet<>();
    private Consumer<Object> _release;

    // 副作用与任务
    private final Set<Disposable> _disposables = new LinkedHashSet<>();
    private final Map<Disposable, EffectNode> _effects = new java.util.IdentityHashMap<>();
    private AbortSignal _controller;
    private Set<CompletableFuture<?>> _tasks;

    Fiber(Context parent, Object config, Map<String, Object> inject, ComponentRegistry.Runtime runtime, Fiber.Options options) {
        this.parent = parent;
        this.loop = parent.loop;
        this.runtime = runtime;
        this.options = options == null ? new Options() : options;
        this._declared = inject == null ? new LinkedHashMap<>() : new LinkedHashMap<>(inject);

        if (runtime != null) {
            this._validation = Validation.pending(config);
            this.id = parent.components().allocateId();
            this.ctx = parent.extendWithFiber(this);
            this._events = new EventEmitter(this.ctx, "ctx.fiber", null);
            this._handle = parent.fiber().effect(() -> {
                runtime.fibers.add(this);
                _setInject(this._declared);
                _callback(() -> parent.components().events.emit("fiber", this));
                validateConfig();
                _advanceInactive();
                return (Disposable) () -> _dispose();
            }, "ctx.use()");
        } else {
            this._validation = Validation.fulfilled(config, config);
            this.id = 0;
            this.ctx = parent;
            this._state = State.ACTIVE;
            this.committed = this._staged;
            AsyncDisposable rootHandle = new AsyncDisposable() {
                @Override
                public Object dispose() {
                    restart();
                    return settle().thenApply(s -> null);
                }

                @Override
                public CompletableFuture<Void> settled() {
                    return CompletableFuture.completedFuture(null);
                }
            };
            this._handle = rootHandle;
            this._events = new EventEmitter(this.ctx, "ctx.fiber", null);
        }
    }

    /** 继承自最近一个有名字的祖先 fiber 的显示名，否则为 {@code "root"}。 */
    public String name() {
        Fiber<?> fiber = this;
        do {
            if (fiber.runtime != null && fiber.runtime.name != null) return fiber.runtime.name;
            fiber = fiber.parent.fiber();
        } while (fiber != fiber.parent.fiber());
        return "root";
    }

    /** 规范化后的依赖表：必需服务名到其拦截元数据。 */
    public Map<String, Object> inject() {
        return Collections.unmodifiableMap(_inject);
    }

    /** 本 fiber 当前的生命周期状态。 */
    public State state() {
        return _state;
    }

    /** 本 fiber 当前生命周期状态及其关联数据的快照。 */
    public Snapshot snapshot() {
        switch (_state) {
            case PENDING: {
                List<String> missing = new ArrayList<>();
                for (String name : _inject.keySet()) if (!_staged.containsKey(name)) missing.add(name);
                return new Snapshot(_state, missing, null, null, null);
            }
            case VALIDATING:
            case LOADING:
            case UNLOADING:
                return new Snapshot(_state, null, null, null, _inertia);
            case ACTIVE:
                return new Snapshot(_state, null, _instance, null, null);
            case UPDATING:
                return new Snapshot(_state, null, _instance, null, _inertia);
            case FAILED:
                return new Snapshot(_state, null, null, failure(), null);
            default:
                return new Snapshot(_state, null, null, null, null);
        }
    }

    /** 当前惯性阶段的 Promise，已稳定时为 {@code null}。 */
    public CompletableFuture<Void> inertia() {
        return _inertia;
    }

    /** 本 fiber 是否接受新的副作用与任务。 */
    public boolean isLive() {
        return _state == State.LOADING || _state == State.ACTIVE || _state == State.UPDATING;
    }

    /** 本 fiber 是否正在提供服务。 */
    public boolean isReady() {
        return _state == State.ACTIVE || _state == State.UPDATING;
    }

    /** 本 fiber 是否已被销毁（销毁一开始即置位）。 */
    public boolean isDisposed() {
        return _disposed;
    }

    /** 组件为类时，当前执行的实例。 */
    @SuppressWarnings("unchecked")
    public T instance() {
        return (T) _instance;
    }

    /** 为 fiber 保留的原始配置；赋值不会校验或应用更新。 */
    public Object config() {
        return _validation.raw;
    }

    public void setConfig(Object value) {
        _validation.raw = value;
    }

    /** 若本 fiber 不处于活动状态，抛出代码为 {@code NOT_LIVE} 的 {@link Errors.FiberError}。 */
    public void assertLive() {
        if (isLive()) return;
        throw new Errors.FiberError(Errors.FiberError.Code.NOT_LIVE);
    }

    /** 等待所有惯性阶段结束，返回稳定后的快照。 */
    public CompletableFuture<Snapshot> settle() {
        // 在锁下读取 `_inertia`：从其他线程无同步地读可能看到未完整发布的 future。
        return loop.call(() -> loop.flatMap(waitInertia(), (v, e) -> loop.idle())).thenApply(v -> snapshot());
    }

    private CompletableFuture<Void> waitInertia() {
        final CompletableFuture<Void> inertia = _inertia;
        if (inertia == null) return F.VOID;
        return loop.flat(inertia, (v, e) -> waitInertia());
    }

    /**
     * 等待 fiber 稳定：活动时以类实例（或 {@code null}）完成；
     * 失败时以原始原因拒绝，挂起时以 {@code PENDING} 拒绝，
     * 已销毁时以 {@code DISPOSED} 拒绝。
     */
    public CompletableFuture<T> await() {
        return settle().thenCompose(settled -> {
            switch (settled.state) {
                case ACTIVE:
                    @SuppressWarnings("unchecked") T value = (T) settled.value;
                    return CompletableFuture.completedFuture(value);
                case FAILED:
                    return F.<T>failed(settled.reason);
                case PENDING:
                    return F.<T>failed(new Errors.FiberError(Errors.FiberError.Code.PENDING, settled.missing));
                default:
                    return F.<T>failed(new Errors.FiberError(Errors.FiberError.Code.DISPOSED));
            }
        });
    }

    /** 以当前配置安排本 fiber 重新加载。 */
    public void restart() {
        Fiber<?> fiber = ctx.fiber();
        loop.run(() -> {
            if (fiber._disposed) throw new Errors.FiberError(Errors.FiberError.Code.DISPOSED);
            fiber._failure = null;
            fiber.bump();
        });
    }

    /**
     * 为本 fiber 提交一次配置更新。
     *
     * <p>多个请求并发校验；最后一个合法的更新会取代之前挂起的
     * 更新，被取代者以 {@link Errors.UpdateSupersededError} 拒绝。若 fiber 在被接受前
     * 已销毁则以 {@code DISPOSED} 拒绝，校验出错则以该错误拒绝。</p>
     */
    public CompletableFuture<Void> update(Object config) {
        return loop.call(() -> {
            Fiber<?> fiber = ctx.fiber();
            Update update = new Update(config);
            if (fiber._disposed) {
                update.promise.completeExceptionally(new Errors.FiberError(Errors.FiberError.Code.DISPOSED));
                return update.promise;
            }
            fiber._pendingUpdates.add(update);
            fiber._validateUpdate(update);
            fiber.advance(null);
            return update.promise;
        });
    }

    /**
     * 替换本 fiber 的依赖声明：若每个必需服务仍解析到当前持有的实现，
     * 则保留当前执行，否则先卸载再重新加载。
     */
    public void setInject(Object inject) {
        loop.run(() -> {
            if (_disposed) throw new Errors.FiberError(Errors.FiberError.Code.DISPOSED);
            _setInject(Inject.resolve(inject));
            advance(null);
        });
    }

    void replace(ComponentRegistry.Runtime target, Map<String, Object> inject) {
        if (target != runtime) {
            runtime.fibers.remove(this);
            target.fibers.add(this);
            runtime = target;
        }
        _setInject(inject);
        _callback(() -> parent.components().events.emit("replace", this));
        _validation = Validation.pending(config());
        validateConfig();
        // 同步发生的拒绝会把该更新移出队列。
        for (Update update : new ArrayList<>(_pendingUpdates)) {
            update.validation = Validation.pending(update.validation.raw);
            _validateUpdate(update);
        }
        _failure = null;
        bump();
    }

    /** 使当前执行失效并推进生命周期。 */
    private void bump() {
        int oldEpoch = _epoch++;
        advance(oldEpoch);
    }

    /** 只有校验可以在当前阶段完成前被打断。 */
    private void advance(Integer epoch) {
        if (_inertia != null && _interrupt == null) return;
        if (committed != null) _advanceActive(epoch == null ? _epoch : epoch);
        else _advanceInactive();
    }

    /** fiber 等待配置决定期间保持同一阶段。 */
    private void enterValidating(State state) {
        // UPDATING 也可能正在收尾一条不可打断的更新链
        if (_interrupt != null) return;
        updateState(() -> {
            CompletableFuture<Void> promise = new CompletableFuture<>();
            _interrupt = v -> promise.complete(null);
            _inertia = promise;
            return state;
        });
    }

    private void settleState() {
        updateState(() -> {
            _inertia = null;
            return null;
        });
    }

    /** 在已有执行的前提下推进生命周期。 */
    private void _advanceActive(int epoch) {
        if (_epoch != epoch || _failure != null || !committable()) {
            updateState(() -> {
                _inertia = unload();
                return State.UNLOADING;
            });
            return;
        }

        commit(_staged);
        if (acceptUpdate()) update0();
        else if (!_pendingUpdates.isEmpty()) enterValidating(State.UPDATING);
        else settleState();
    }

    /** 在没有执行的前提下推进生命周期。 */
    private void _advanceInactive() {
        if (acceptUpdate()) _failure = null;

        Validation validation = _validation;
        if (_disposed || !committable()) {
            settleState();
        } else if (!_pendingUpdates.isEmpty() || validation.status == Validation.PENDING) {
            enterValidating(State.VALIDATING);
        } else if (_failure != null || validation.status == Validation.REJECTED) {
            settleState();
        } else {
            commit(_staged);
            updateState(() -> {
                _inertia = load(validation.value);
                return State.LOADING;
            });
        }
    }

    private void updateState(Supplier<State> callback) {
        State oldState = _state;
        boolean wasReady = isReady();
        Consumer<Object> interrupt = _interrupt;
        _interrupt = null;
        State next = callback.get();
        _state = next != null ? next : getState();
        if (interrupt != null) interrupt.accept(null);
        if (oldState == _state) return;
        // 监听器无法打断已经发布该状态的那次转换
        _callback(() -> parent.components().events.emit("status", this, oldState));

        if (wasReady == isReady()) return;
        for (ServiceRegistry.Impl impl : provisions) {
            if (parent.services().store.get(impl.isolate) != impl) continue;
            parent.isolate(impl.name, impl.isolate).services().notify(Collections.singletonList(impl.name));
        }
    }

    private Throwable failure() {
        if (_failure != null) return _failure;
        if (_validation.status == Validation.REJECTED) return _validation.reason;
        return null;
    }

    private State getState() {
        if (_disposed) return State.DISPOSED;
        if (failure() != null) return State.FAILED;
        if (committed != null) return State.ACTIVE;
        return State.PENDING;
    }

    private CompletableFuture<Void> load(Object config) {
        final int oldEpoch = _epoch;
        CompletableFuture<Void> body = loop.flat(loop.yield(), (v, e) -> {
            if (_epoch != oldEpoch || runtime == null) return null;
            List<Disposable>[] node = new List[1];
            EffectNode[] registered = new EffectNode[1];
            return attempt(() -> execute(() -> {
                if (runtime.isConstructor) _instance = runtime.component.create(ctx, config);
                return runtime.component.apply(ctx, config);
            }, () -> _epoch == oldEpoch, dispose -> {
                if (registered[0] == null) {
                    node[0] = new ArrayList<>();
                    registered[0] = registerEffect(() -> Drain.drain(loop, node[0]), node[0], "apply");
                }
                collect(node[0], dispose);
            }));
        });
        return loop.flat(body, (v, err) -> {
            if (err != null) {
                Throwable reason = Errors.unwrap(err);
                reportError(reason);
                // 被取代的加载仍需清理，但不能让新的目标失败
                if (_epoch == oldEpoch) _failure = reason;
            }
            _advanceActive(oldEpoch);
            return null;
        });
    }

    private CompletableFuture<Void> unload() {
        _instance = null;
        // 触发本次卸载的副作用 setup 必须在拍快照之前
        // 注册好它的清理器或待回滚项。
        @SuppressWarnings("unchecked") final Set<CompletableFuture<?>>[] tasks = new Set[]{null};
        CompletableFuture<Void> step = loop.flat(loop.yield(), (v, e) -> {
            AbortSignal controller = _controller;
            tasks[0] = _tasks;
            _controller = null;
            _tasks = null;
            // 在转换完成之后才 abort，这样 abort 监听器仍可改变状态
            if (controller != null) controller.abort();
            return waitForDependents();
        });
        // 任务仍可能使用本 fiber 的副作用与必需服务。
        // fiber 开始卸载后不再登记任务，所以该集合只会缩小。
        step = loop.flat(step, (v, e) -> tasks[0] != null ? F.allOf(tasks[0]) : null);
        return loop.flat(step, (v, e) -> drainDisposables());
    }

    /**
     * 本 fiber 离开 ACTIVE 时会通知依赖方，但依赖方在自己拆除期间
     * 仍可能访问其服务，所以本 fiber 的副作用要等所有依赖方
     * 都卸载完才清理。
     */
    private CompletableFuture<Void> waitForDependents() {
        boolean blocked = false;
        for (ServiceRegistry.Impl impl : provisions) {
            if (!impl.dependents.isEmpty()) blocked = true;
        }
        if (!blocked) return null;
        CompletableFuture<Void> released = new CompletableFuture<>();
        _release = v -> released.complete(null);
        return loop.flat(released, (v, e) -> {
            _release = null;
            return waitForDependents();
        });
    }

    /**
     * 清理器按注册的逆序启动、并发执行；
     * 顺序只决定启动先后，不会让一个拆除等待另一个。
     */
    private CompletableFuture<Void> drainDisposables() {
        List<Disposable> disposables = new ArrayList<>(_disposables);
        Collections.reverse(disposables);
        _disposables.clear();
        List<CompletableFuture<?>> running = new ArrayList<>(disposables.size());
        for (Disposable dispose : disposables) {
            CompletableFuture<Void> attempt = loop.flat(loop.yield(), (v, e) -> attempt(dispose::dispose));
            running.add(loop.flat(attempt, (v, e) -> {
                if (e != null) reportError(Errors.unwrap(e));
                return null;
            }));
        }
        CompletableFuture<Void> done = loop.flat(F.allOf(running), (v, e) -> {
            commit(null);
            _advanceInactive();
            return null;
        });
        return done;
    }

    /** 把被接受的更新派发给当前执行。 */
    private void update0() {
        Validation result = _validation;
        final int epoch = _epoch;
        CompletableFuture<Void> phase = new CompletableFuture<>();
        updateState(() -> {
            _inertia = phase;
            return State.UPDATING;
        });
        CompletableFuture<?> task;
        try {
            // 默认的尾部会重启执行，重启后的执行在链结束之后被卸载
            Object r = _events.cascade("update", this, result.value, (Supplier<Object>) () -> {
                if (_epoch == epoch) bump();
                return null;
            });
            task = F.of(r);
        } catch (Throwable error) {
            task = F.failed(error);
        }
        CompletableFuture<Void> advanced = loop.flat(task, (v, err) -> {
            if (err != null) {
                Throwable reason = Errors.unwrap(err);
                reportError(reason);
                // 执行被取代之后发生的失败不能让新的目标失败
                if (_epoch == epoch) _failure = reason;
            }
            _advanceActive(epoch);
            return null;
        });
        loop.flat(advanced, (v, err) -> {
            // 避免 `_inertia` 被拒绝
            if (err != null) reportError(err);
            phase.complete(null);
            return null;
        });
    }

    /** 只有最后一个请求能胜出。在此之前，更早的成功结果仍然可用。 */
    private boolean acceptUpdate() {
        List<Update> queue = _pendingUpdates;
        if (queue.isEmpty()) return false;
        Update update = queue.get(queue.size() - 1);
        if (update.validation.status != Validation.FULFILLED) return false;
        queue.remove(queue.size() - 1);
        for (Update earlier : queue) earlier.promise.completeExceptionally(new Errors.UpdateSupersededError());
        queue.clear();
        _validation = update.validation;
        if (options.commit != null) _callback(() -> options.commit.accept(config()));
        update.promise.complete(null);
        return true;
    }

    private void validateConfig() {
        Validation validation = _validation;
        validate(validation, result -> {
            if (_validation != validation) return false;
            _validation = result;
            if (result.status == Validation.REJECTED) reportError(result.reason);
            return true;
        });
    }

    private void _validateUpdate(Update update) {
        Validation validation = update.validation;
        validate(validation, result -> {
            if (update.validation != validation) return false;
            List<Update> queue = _pendingUpdates;
            int index = queue.indexOf(update);
            if (index < 0) return false;
            if (result.status == Validation.REJECTED) {
                queue.remove(index);
                update.promise.completeExceptionally(result.reason);
            } else {
                update.validation = result;
            }
            return true;
        });
    }

    private CompletableFuture<Void> validate(Validation validation, java.util.function.Predicate<Validation> callback) {
        final Object raw = validation.raw;
        Object task;
        try {
            task = validateValue(raw);
        } catch (Throwable reason) {
            task = Validation.rejected(raw, reason);
        }
        if (task instanceof CompletableFuture) {
            return loop.flat((CompletableFuture<?>) task, (value, err) -> {
                Validation result = err != null ? Validation.rejected(raw, Errors.unwrap(err)) : Validation.fulfilled(raw, value);
                // 调用方会在启动全部校验之后推进生命周期。
                // 只有异步结果才需要再推进一次。
                if (!_disposed && callback.test(result)) advance(null);
                return null;
            });
        }
        Validation result = task instanceof Validation ? (Validation) task : Validation.fulfilled(raw, task);
        if (!_disposed) callback.test(result);
        return null;
    }

    /** 自定义 {@link Options#config} 所包裹的默认校验步骤；可以抛出，也可以返回 future。 */
    @FunctionalInterface
    public interface Validator {
        Object validate(Object config) throws Throwable;
    }

    private Object validateValue(Object raw) throws Throwable {
        if (runtime == null) return raw;
        // 自定义校验器可能在组件已被替换之后才调用 validate()。
        Schema schema = runtime.config;
        Validator validate = config -> schema == null ? config : schema.validate(config);
        return options.config != null ? options.config.apply(raw, validate) : validate.validate(raw);
    }

    private void _setInject(Map<String, Object> inject) {
        Map<String, Object> prevInject = _inject;
        _inject = new LinkedHashMap<>(inject);
        ServiceRegistry services = parent.services();
        for (String name : prevInject.keySet()) {
            if (!inject.containsKey(name)) services.untrack(this, name);
        }
        _staged = new LinkedHashMap<>();
        for (String name : inject.keySet()) {
            if (!prevInject.containsKey(name)) services.track(this, name);
            stage(name);
        }
    }

    void notifyDependents(List<String> names, java.util.function.BiPredicate<Context, String> filter) {
        if (_disposed) return;
        boolean changed = false;
        for (String name : names) {
            if (!_inject.containsKey(name) || !filter.test(ctx, name)) continue;
            if (stage(name)) changed = true;
        }
        if (changed) advance(null);
    }

    private boolean stage(String name) {
        ServiceRegistry.Impl impl = resolveImpl(name);
        if (impl == _staged.get(name)) return false;
        if (_staged == committed) _staged = new LinkedHashMap<>(_staged);
        if (impl != null) _staged.put(name, impl);
        else _staged.remove(name);
        return true;
    }

    private ServiceRegistry.Impl resolveImpl(String name) {
        ServiceRegistry.Impl impl = parent.services().getImpl(name, true);
        if (impl == null) return null;
        try {
            if (impl.check != null && !impl.check.test(Trace.trace(impl.value, ctx))) return null;
        } catch (Throwable error) {
            parent.components().reportError(impl.ctx.fiber(), error);
            return null;
        }
        return impl;
    }

    /** 已有执行只能提交其当前绑定的一个子集。 */
    private boolean committable() {
        if (_staged == committed) return true;
        for (String name : _inject.keySet()) {
            ServiceRegistry.Impl impl = _staged.get(name);
            if (impl == null || (committed != null && committed.get(name) != impl)) return false;
        }
        return true;
    }

    private void commit(Map<String, ServiceRegistry.Impl> next) {
        Map<String, ServiceRegistry.Impl> prev = committed;
        if (prev == next) return;
        committed = next;
        if (prev != null) {
            for (String name : prev.keySet()) {
                ServiceRegistry.Impl impl = prev.get(name);
                if (next != null && next.get(name) == impl) continue;
                if (!impl.dependents.remove(this) || !impl.dependents.isEmpty()) continue;
                if (impl.release != null) impl.release.run();
                Consumer<Object> release = impl.ctx.fiber()._release;
                if (release != null) release.accept(null);
            }
        }
        // 只有新的执行才能获取实现。
        if (prev != null) return;
        for (String name : next.keySet()) {
            ServiceRegistry.Impl impl = next.get(name);
            if (impl.ctx.fiber() != this) impl.dependents.add(this);
        }
    }

    /**
     * 在本 fiber 上注册一个可回滚的副作用。
     *
     * @param label 标识该副作用的诊断标签
     * @return 回滚该副作用的句柄；若 setup 是异步的，还可以等待它
     *         直到 setup 稳定
     */
    public AsyncDisposable effect(EffectSetup setup, String label) {
        assertLive();

        List<Disposable> disposables = new ArrayList<>();
        Disposable dispose = () -> Drain.drain(loop, disposables);
        boolean[] epoch = {true};

        // setup 同步完成时为 null，此时拆除也必须同步开始（TS 里 task 为 undefined）。
        CompletableFuture<Void> task;
        try {
            Object raw = execute(setup::run, () -> epoch[0], d -> collect(disposables, d));
            task = raw == null ? null : toFuture(raw);
        } catch (Throwable reason) {
            if (!disposables.isEmpty()) {
                CompletableFuture<Void> rollback = new CompletableFuture<>();
                Disposable wait = () -> rollback;
                _disposables.add(wait);
                loop.flat(toFuture(attempt(dispose::dispose)), (v, e) -> {
                    if (e != null) reportError(Errors.unwrap(e));
                    return null;
                }).handle((v, e) -> {
                    _disposables.remove(wait);
                    rollback.complete(null);
                    return null;
                });
            }
            throw Errors.sneakyThrow(reason);
        }

        // 所有调用方共用同一次拆除。保留默认注册直到它
        // 稳定，这样卸载 fiber 时也会等待手动拆除。
        CompletableFuture<Void>[] teardown = new CompletableFuture[1];
        Disposable[] wrapper = new Disposable[1];

        Runnable finalize = () -> _disposables.remove(wrapper[0]);

        java.util.function.Function<CompletableFuture<Void>, CompletableFuture<Void>> run = (prev) -> {
            try {
                Object result = dispose.dispose();
                if (result != null) {
                    return loop.flat(toFuture(result), (v, e) -> null).whenComplete((v, e) -> finalize.run());
                }
                finalize.run();
                return F.VOID;
            } catch (Throwable reason) {
                finalize.run();
                throw Errors.sneakyThrow(reason);
            }
        };

        java.util.function.Supplier<CompletableFuture<Void>> settle = () -> {
            if (!epoch[0]) return teardown[0];
            epoch[0] = false;
            final CompletableFuture<Void> source = task;
            // setup 已同步完成：拆除立即开始，调用方在 dispose() 返回前就能观察到状态变化。
            return teardown[0] = source == null ? run.apply(null) : loop.flat(source, (v, e) -> run.apply(null));
        };

        // 若异步 setup 在销毁开始前失败，把已收集的
        // 清理器作为该副作用的拆除进行回滚。
        loop.flat(task != null ? task : F.VOID, (v, e) -> e != null && epoch[0] ? settle.get() : null)
                .handle((v, e) -> {
                    if (e != null) reportError(Errors.unwrap(e));
                    return null;
                });

        wrapper[0] = new AsyncDisposable() {
            @Override
            public Object dispose() {
                return settle.get();
            }

            @Override
            public CompletableFuture<Void> settled() {
                return task != null ? task : F.VOID;
            }
        };
        AsyncDisposable handle = (AsyncDisposable) wrapper[0];
        registerEffect(handle, disposables, label);
        return handle;
    }

    public AsyncDisposable effect(EffectSetup setup) {
        return effect(setup, null);
    }

    /** 把一个副作用清理器从本 fiber 的自动销毁中剥离，由调用方负责。 */
    public void leak(Disposable dispose) {
        EffectNode node = _effects.get(dispose);
        if (node != null) _disposables.remove(node.dispose);
    }

    /** 当前注册在本 fiber 上的全部副作用的 {@link EffectMetadata} 诊断树。 */
    public List<EffectMetadata> getEffects() {
        return collectEffects(_disposables);
    }

    private List<EffectMetadata> collectEffects(Iterable<Disposable> disposables) {
        List<EffectMetadata> result = new ArrayList<>();
        for (Disposable dispose : disposables) {
            EffectNode node = _effects.get(dispose);
            if (node == null) continue;
            result.add(new EffectMetadata(node.label, collectEffects(node.children)));
        }
        return result;
    }

    private static CompletableFuture<Void> toFuture(Object result) {
        if (result == null) return F.VOID;
        return F.flattenVoid(result);
    }

    /** 组件或副作用的主体；与它所包裹的 TS 函数一样，可以抛出受检异常。 */
    @FunctionalInterface
    interface Body {
        Object get() throws Throwable;
    }

    private Object execute(Body body, BooleanSupplier current, Collector collect) throws Throwable {
        Object effect = body.get();
        if (effect instanceof Disposable) {
            collect.collect((Disposable) effect);
            return null;
        } else if (effect == null) {
            return null;
        } else if (effect instanceof CompletableFuture) {
            return loop.map((CompletableFuture<Object>) effect, (value, err) -> {
                if (err != null) throw Errors.sneakyThrow(Errors.unwrap(err));
                try {
                    safeCollect(value, collect);
                } catch (Throwable error) {
                    return F.failed(error);
                }
                return null;
            });
        } else if (effect instanceof Iterable) {
            for (Object value : (Iterable<?>) effect) safeCollect(value, collect);
            return null;
        } else if (effect instanceof AsyncEffectIterator) {
            return pull((AsyncEffectIterator) effect, current, collect);
        } else {
            throw new Errors.TypeError("Invalid effect");
        }
    }

    private void safeCollect(Object dispose, Collector collect) throws Throwable {
        if (dispose instanceof Disposable) collect.collect((Disposable) dispose);
        else if (dispose != null) throw new Errors.TypeError("Invalid effect");
    }

    private CompletableFuture<Void> pull(AsyncEffectIterator iterator, BooleanSupplier current, Collector collect) {
        if (!current.getAsBoolean()) return close(iterator, null);
        final CompletableFuture<AsyncEffectIterator.Result> next;
        try {
            next = iterator.next();
        } catch (Throwable error) {
            return close(iterator, error);
        }
        return loop.flatMap(next, (result, err) -> {
            if (err != null) return close(iterator, Errors.unwrap(err));
            boolean done = result.done;
            try {
                safeCollect(result.value, collect);
            } catch (Throwable error) {
                return close(iterator, error);
            }
            return done ? null : pull(iterator, current, collect);
        });
    }

    /** 关闭迭代器，使其 finally 块得以执行。 */
    private CompletableFuture<Void> close(AsyncEffectIterator iterator, Throwable cause) {
        return loop.flat(closeResult(iterator), (v, e) -> {
            if (cause != null) throw Errors.sneakyThrow(cause);
            if (e != null) throw Errors.sneakyThrow(Errors.unwrap(e));
            return null;
        });
    }

    private static CompletableFuture<Void> closeResult(AsyncEffectIterator iterator) {
        try {
            Object r = iterator.return_();
            return r == null ? F.VOID : F.flattenVoid(r);
        } catch (Throwable error) {
            return F.failed(error);
        }
    }

    /** 执行 {@code body}，把同步抛出转成被拒绝的 future。 */
    private static Object attempt(Body body) {
        try {
            return body.get();
        } catch (Throwable error) {
            return F.failed(error);
        }
    }

    private EffectNode registerEffect(Disposable dispose, List<Disposable> children, String label) {
        _disposables.add(dispose);
        EffectNode node = new EffectNode(label, dispose, children);
        _effects.put(dispose, node);
        return node;
    }

    private void collect(List<Disposable> disposables, Disposable dispose) {
        leak(dispose);
        disposables.add(dispose);
    }

    /** 本 fiber 当前执行的 abort 信号，fiber 一开始卸载即触发 abort。 */
    public AbortSignal signal() {
        if (!isLive()) return AbortSignal.aborted();
        if (_controller == null) _controller = new AbortSignal();
        return _controller;
    }

    /** 把 {@code callback} 作为一个活动任务运行，卸载期间推迟副作用清理直到它结束。 */
    public <R> CompletableFuture<R> task(Supplier<Object> callback) {
        assertLive();
        final Set<CompletableFuture<?>> tasks = _tasks != null ? _tasks : (_tasks = new LinkedHashSet<>());
        final CompletableFuture<Object> promise = toFuture0(callback);
        tasks.add(promise);
        promise.handle((v, e) -> {
            tasks.remove(promise);
            return null;
        });
        @SuppressWarnings("unchecked") CompletableFuture<R> typed = (CompletableFuture<R>) promise;
        return typed;
    }

    @SuppressWarnings("unchecked")
    private static CompletableFuture<Object> toFuture0(Supplier<Object> callback) {
        try {
            return F.of(callback.get());
        } catch (Throwable error) {
            return F.failed(error);
        }
    }

    /** 调用一个失败只需上报的回调。 */
    private void _callback(Runnable callback) {
        try {
            callback.run();
        } catch (Throwable error) {
            reportError(error);
        }
    }

    private CompletableFuture<Void> _dispose() {
        _disposed = true;
        // 后续更新会被 `update()` 拒绝，所以栈保持为空
        for (Update update : new ArrayList<>(_pendingUpdates)) {
            update.promise.completeExceptionally(new Errors.FiberError(Errors.FiberError.Code.DISPOSED));
        }
        _pendingUpdates.clear();
        runtime.fibers.remove(this);
        for (String name : _inject.keySet()) parent.services().untrack(this, name);
        if (runtime.fibers.isEmpty()) parent.components().unregister(runtime);
        _callback(() -> parent.components().events.emit("fiber", this));
        bump();
        if (options.dispose != null) _callback(options.dispose);
        // `_load`、`_update` 与 `_unload` 自行记录工作错误，而不是拒绝 `_inertia`
        return loop.flat(waitInertia(), (v, e) -> {
            _failure = null;
            return loop.idle();
        });
    }

    private void reportError(Throwable error) {
        parent.components().reportError(this, error);
    }

    /** fiber {@code update} 事件的监听器。 */
    public Disposable on(String name, EventEmitter.Listener listener) {
        return _events.on(ctx, name, listener);
    }

    /** 供根 fiber 的 {@link Context#dispose()} 使用的内部访问器。 */
    AsyncDisposable handle() {
        return _handle;
    }

    /** 丢弃迄今注册的全部副作用（根上下文启动时使用）。 */
    void clearDisposables() {
        _disposables.clear();
        _effects.clear();
    }

    public CompletableFuture<Void> dispose() {
        // 销毁同步推进状态，必须与循环线程互斥。
        return loop.call(() -> F.flattenVoid(attempt(_handle::dispose)));
    }
}
