package cordis.spec;

import cordis.core.Component;
import cordis.core.Context;
import cordis.core.Errors;
import cordis.core.Fiber;
import cordis.core.InterceptTable;
import cordis.logger.LoggerApi;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 声明的运行时：在求值上下文 {@code ctx} 上导入 {@code name} 指定的组件并维护其 fiber，移植自 runtime.ts。
 *
 * <p>有 {@code inject} 时它由外部 fiber 的 {@code apply} 构造，没有时直接在 spec 的上下文上构造。</p>
 */
public final class SpecRuntime {
    /** 被 {@link #_stop()} 分离的 fiber，卸载时不再回写 {@code disabled}。 */
    static final Set<Fiber<?>> DETACHED = Collections.newSetFromMap(new ConcurrentHashMap<>());

    /** 内部 fiber 的生命周期步骤类型。 */
    public static final String APPLY = "apply", RELOAD = "reload", UNLOAD = "unload";

    public final Spec spec;
    public final Context ctx;
    Spec.SpecConfig config;

    private Boolean _disabled;
    private Map<String, Object> _intercept;
    private CompletableFuture<Void> _importTask;
    private Throwable _failure;
    private Object _latestConfig;
    private final Set<Object> _pendingConfigs = Collections.newSetFromMap(new ConcurrentHashMap<>());

    public SpecRuntime(Context ctx) {
        this.ctx = ctx;
        this.spec = (Spec) ctx.property(Spec.key);
        this.config = spec.config;
        spec.setRuntime(this);
        update(this.config);
    }

    /** 当前失败原因。 */
    public Throwable failure() {
        return _failure;
    }

    /** 进行中的导入任务。 */
    public CompletableFuture<Void> importTask() {
        return _importTask;
    }

    public void update(Spec.SpecConfig next) {
        Spec.SpecConfig prev = this.config;
        this.config = next;
        this._failure = null;

        // step 1: 求值 disabled 与 intercept
        if (!Expression.deepEqual(next.disabled(), prev.disabled()) || _disabled == null) {
            _resolveDisabled(next.disabled());
        }
        if (_disabled != false) {
            _intercept = null;
            _stop();
            return;
        }
        if (!Expression.deepEqual(next.intercept(), prev.intercept()) || _intercept == null) {
            _resolveIntercept(next.intercept());
        }
        if (_intercept == null) {
            _stop();
            return;
        }

        // step 2: 导入组件
        Fiber<?> fiber = _getFiber();
        if (!java.util.Objects.equals(next.name(), prev.name()) || !(_importTask != null || fiber != null)) {
            _stop();
            _import(next.name());
            return;
        }
        if (_importTask != null) return;

        // step 3: 更新内部 fiber
        if (Expression.deepEqual(next.config(), prev.config())) return;
        _report(RELOAD, fiber);
        Object config = _latestConfig = cloneConfig(next.config());
        _pendingConfigs.add(config);
        fiber.update(config).whenComplete((v, error) -> {
            _pendingConfigs.remove(config);
            error = Import.unwrap(error);
            if (error != null && !(error instanceof Errors.UpdateSupersededError) && !(error instanceof Errors.FiberError)) {
                logError(error);
            }
        });
    }

    public CompletableFuture<Void> dispose() {
        if (spec.runtime() == this) {
            _stop();
            spec.setRuntime(null);
        }
        Fiber<?> fiber = spec.innerFiber();
        if (fiber == null || !fiber.isDisposed() || fiber.parent.fiber() != ctx.fiber()) return CompletableFuture.completedFuture(null);
        return fiber.settle().thenApply(v -> null);
    }

    Fiber<?> _getFiber() {
        Fiber<?> fiber = spec.innerFiber();
        return fiber != null && !fiber.isDisposed() ? fiber : null;
    }

    private Errors.ValidationError _traceValidation(Errors.ValidationError error) {
        if (spec.locate == null) return error;
        StringBuilder sb = new StringBuilder("invalid config:");
        for (cordis.core.Schema.Issue issue : error.issues) {
            List<Object> path = new java.util.ArrayList<>();
            path.add("config");
            path.addAll(issue.path);
            sb.append('\n').append(Expression.formatIssue(issue.message, spec.locate.locate(spec, path, null), Expression.formatPath(path)));
        }
        return new Errors.ValidationError(error.issues, sb.toString());
    }

    private Import.ModuleNotFoundError _traceImport(Import.ModuleNotFoundError error) {
        if (spec.locate == null) return error;
        Expression.SourceLocation location = spec.locate.locate(spec, Collections.singletonList("name"), null);
        if (location == null) return error;
        String[] lines = error.getMessage().split("\n", -1);
        StringBuilder sb = new StringBuilder(lines[0]).append(" (at name, ").append(Expression.formatLocation(location)).append(')');
        for (int i = 1; i < lines.length; i++) sb.append('\n').append(lines[i]);
        return new Import.ModuleNotFoundError(error.specifier, sb.toString());
    }

    private void _report(String type, Fiber<?> fiber) {
        callHost(spec.host, () -> spec.host.report(type, fiber, spec));
    }

    /** 把组件写回的变更固化到声明与 spec fiber。 */
    private Object _commit(Map<String, Object> patch) {
        config = config.with(patch);
        _latestConfig = config.config();
        Fiber<?> fiber = spec.ctx.fiber();
        if (!canUpdate(fiber)) return null;
        spec.config.value.putAll(patch);
        Object raw = fiber.config();
        Map<String, Object> next = isObject(raw) ? Expression.map() : Expression.map();
        if (isObject(raw)) next.putAll((Map<String, Object>) raw);
        else next.putAll(spec.config.value);
        next.putAll(patch);
        fiber.setConfig(next);
        callHost(spec.host, () -> spec.host.commit(spec, patch));
        if (fiber.options.commit != null) fiber.options.commit.accept(next);
        return null;
    }

    CompletableFuture<?> _pending() {
        if (_importTask != null) return _importTask;
        Fiber<?> fiber = _getFiber();
        return fiber == null ? null : fiber.inertia();
    }

    private void _fail(Throwable error) {
        report(spec.host, error);
        _failure = error;
    }

    /** 向宿主的 {@code std:logger} 报告错误。 */
    public static void report(SpecHost host, Throwable error) {
        if (host == null) return;
        Context ctx = host.ctx();
        Object logger = ctx.services().get(ctx, "std:logger");
        if (logger instanceof LoggerApi) log((LoggerApi) logger, error, true);
    }

    /** 警告宿主：某个服务本应由 fiber 提供。 */
    public static void warn(SpecHost host, Throwable error) {
        if (host == null) return;
        Context ctx = host.ctx();
        Object logger = ctx.services().get(ctx, "std:logger");
        if (logger instanceof LoggerApi) log((LoggerApi) logger, error, false);
    }

    private void _resolveDisabled(Object disabled) {
        try {
            _disabled = Boolean.TRUE.equals(Expression.interpolate(ctx, disabled, Collections.singletonList("disabled"), spec::locatePath));
        } catch (RuntimeException e) {
            _fail(e);
            _disabled = null;
        }
    }

    private void _resolveIntercept(Object intercept) {
        try {
            Object value = Expression.interpolate(ctx, intercept, Collections.singletonList("intercept"), spec::locatePath);
            if (value != null && !isObject(value)) {
                throw new TypeError("intercept must evaluate to an object");
            }
            Map<String, Object> target = flatten(ctx.intercept());
            if (value instanceof Map) target.putAll((Map<String, Object>) value);
            _intercept = target;
        } catch (RuntimeException e) {
            _fail(e);
            _intercept = null;
        }
    }

    /** 把拦截表沿父链摊平成有序映射，子项覆盖父项。 */
    static Map<String, Object> flatten(InterceptTable table) {
        Map<String, Object> result = table.parent == null ? new LinkedHashMap<>() : flatten(table.parent);
        result.putAll(table.own());
        return result;
    }

    private void _stop() {
        if (_importTask != null) {
            _importTask.complete(null);
            _importTask = null;
        }
        Fiber<?> fiber = _getFiber();
        if (fiber == null) return;
        DETACHED.add(fiber);
        fiber.dispose();
    }

    private void _import(String name) {
        CompletableFuture<Void> task = new CompletableFuture<>();
        _importTask = task;
        CompletableFuture<Object> loading = Import.importModule(name, spec.baseUrl());
        Fiber<?> previous = spec.innerFiber();
        CompletableFuture<?> settled = previous == null ? CompletableFuture.completedFuture(null) : previous.settle();
        loading.handle((exports, error) -> {
            settled.whenComplete((v, e) -> {
                try {
                    if (cancelled(task)) return;
                    if (error != null) {
                        Throwable cause = Import.unwrap(error);
                        if (cause instanceof Import.ModuleNotFoundError) cause = _traceImport((Import.ModuleNotFoundError) cause);
                        throw cause;
                    }
                    _start(toComponent(Import.unwrapExports(exports)));
                } catch (Throwable err) {
                    if (!cancelled(task)) _fail(err);
                } finally {
                    if (_importTask == task) _importTask = null;
                    task.complete(null);
                }
            });
            return null;
        });
    }

    private boolean cancelled(CompletableFuture<Void> task) {
        return _importTask != task || !canUpdate(spec.ctx.fiber()) || !canUpdate(ctx.fiber());
    }

    /** 把导出转成组件；{@link Component} 之外的值视为无导出。 */
    static Component toComponent(Object value) {
        if (value instanceof Component) return (Component) value;
        if (value instanceof Class && Component.class.isAssignableFrom((Class<?>) value)) {
            try {
                return Component.of((Class<?>) value);
            } catch (RuntimeException e) {
                throw new TypeError("cannot use component " + value + ": " + e);
            }
        }
        throw new TypeError("module does not export a component: " + value);
    }

    private void _start(Component component) {
        SpecRuntime self = this;
        Context evalCtx = this.ctx;
        Context innerCtx = evalCtx.extend();
        for (Map.Entry<String, Object> entry : _intercept.entrySet()) {
            innerCtx = innerCtx.intercept(entry.getKey(), entry.getValue());
        }
        _latestConfig = config.config();
        Fiber.Options options = new Fiber.Options();
        options.config = (cfg, validate) -> {
            boolean isDeclared = cfg == self._latestConfig;
            try {
                Object value = validate.validate(Expression.interpolate(evalCtx, cfg, Collections.singletonList("config"), isDeclared ? spec::locatePath : null));
                return value;
            } catch (Throwable error) {
                Throwable cause = Import.unwrap(error);
                if (isDeclared && cfg == self._latestConfig && cause instanceof Errors.ValidationError) cause = self._traceValidation((Errors.ValidationError) cause);
                if (cause instanceof RuntimeException) throw (RuntimeException) cause;
                if (cause instanceof Error) throw (Error) cause;
                throw new RuntimeException(cause);
            }
        };
        options.commit = cfg -> {
            if (_pendingConfigs.remove(cfg)) return;
            Fiber<?> fiber = spec.innerFiber();
            if (fiber == null || fiber.isDisposed() || !canUpdate(fiber.parent.fiber())) return;
            self._commit(Expression.map("config", cfg));
        };
        options.dispose = () -> {
            Fiber<?> fiber = spec.innerFiber();
            if (fiber == null) return;
            self._report(UNLOAD, fiber);
            fiber.settle().thenRun(() -> {
                if (spec.innerFiber() == fiber) spec.setInnerFiber(null);
            });
            if (DETACHED.remove(fiber)) return;
            if (!canUpdate(fiber.parent.fiber())) return;
            self._disabled = true;
            self._intercept = null;
            self._commit(Expression.map("disabled", true));
        };
        Fiber<?> fiber = innerCtx.use(component, _latestConfig, options);
        spec.setInnerFiber(fiber);
        _report(APPLY, fiber);
    }

    /** JS 对象语义下的“对象”：非 {@code null} 的映射，且不是列表。 */
    static boolean isObject(Object value) {
        return value instanceof Map;
    }

    /** 给每次提交独立的身份，而不复制嵌套的字面量值。 */
    static Object cloneConfig(Object value) {
        if (value instanceof List) return new java.util.ArrayList<>((List<?>) value);
        if (isObject(value)) return new LinkedHashMap<>((Map<String, Object>) value);
        return Expression.map("__rawValue", value);
    }

    /** 已销毁的 fiber 可能仍在运行，但它的声明不再接受变更。 */
    /** 把更新失败记录到本上下文的 {@code std:logger}。 */
    /** 调用导出端；导出端自身的异常只打印，不再向上传播。 */
    private static void log(LoggerApi logger, Throwable error, boolean isError) {
        try {
            if (isError) logger.error(error); else logger.warn(error);
        } catch (Throwable e) {
            e.printStackTrace();
        }
    }

    private void logError(Throwable error) {
        Object logger = ctx.services().get(ctx, "std:logger");
        if (logger instanceof LoggerApi) log((LoggerApi) logger, error, true);
    }

    static boolean canUpdate(Fiber<?> fiber) {
        return fiber.isLive() && !fiber.isDisposed();
    }

    /** 调用宿主方法，同步异常报告到宿主的 {@code std:logger}。 */
    static void callHost(SpecHost host, Runnable method) {
        try {
            method.run();
        } catch (RuntimeException | Error e) {
            report(host, e);
        }
    }

    public static final class TypeError extends RuntimeException {
        public TypeError(String message) {
            super(message);
        }
    }

}
