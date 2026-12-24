package cordis.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 注册到 {@link Context} 上的服务的基类。移植自 service.ts。
 *
 * <p>服务以字符串名标识（如 {@code "std:timer"}）。实现类本身（{@link Service} 以下的类层次）
 * 及其声明的每个接口都绑定到该名字，所以使用方可以写
 * {@code ctx.get(Timer.class)}；接口类型返回的是 traced 视图（见 {@link Trace}），类类型返回原始实例。</p>
 */
public abstract class Service {
    /** 服务类型到服务名的映射，构造实现时填充。 */
    static final Map<Class<?>, String> TYPES = new ConcurrentHashMap<>();

    private final Deque<Context> callers = new ArrayDeque<>();
    private Context ctx;
    private String name;

    /** 在 {@code ctx} 上把本实例注册为服务 {@code name}。 */
    protected Service(Context ctx, String name) {
        this.ctx = ctx;
        this.name = name;
        for (Class<?> type : Trace.bindings(getClass())) TYPES.putIfAbsent(type, name);
        ctx.services().provide(ctx, name, this, self -> {
            Context caller = Trace.callerOf(self);
            return caller == null ? check() : withCaller(caller, this::check);
        });
    }

    /** 本实例注册时使用的服务名。 */
    public final String name() {
        return name;
    }

    /**
     * traced 方法执行期间为当前调用方的上下文，其余时候是创建该服务的
     * 上下文。对应 TS 实现里的 {@code this.ctx}。
     */
    protected Context ctx() {
        Context caller = callers.peek();
        if (caller == null) return ctx;
        return caller.useSite().shadow(ctx);
    }

    /**
     * 当前调用方的定义处（TS 的 {@code this[symbols.caller]}）： traced 方法执行期间为
     * 访问服务的代码所在的位置，其余时候为 {@code null}。
     */
    protected final Context caller() {
        Context caller = callers.peek();
        return caller == null ? null : caller.defSite();
    }

    /** 服务自身创建时所在的上下文，与调用方无关。 */
    protected final Context ownContext() {
        return ctx;
    }

    /**
     * 可选的可用性断言，在接纳依赖方之前于依赖方的上下文中求值
     * （{@code Service.check}）。其中 {@link #ctx()} 是依赖方的上下文。
     */
    protected boolean check() {
        return true;
    }

    /** 默认的事件过滤器：对本服务处于同一隔离域的上下文。 */
    public boolean accepts(Context target) {
        return target.isolate().get(name) == ctx.isolate().get(name);
    }

    /** 可调用服务的主体（{@code Service.invoke}）；重写它可使 {@code ctx.get(X)} 可调用。 */
    public Object call(Object... args) throws Throwable {
        throw new UnsupportedOperationException("service " + name + " is not callable");
    }

    /** 按优先级从低到高合并拦截元数据的值（浅合并）。 */
    public Object mergeIntercept(List<Object> values) {
        if (values.isEmpty()) return null;
        Map<Object, Object> result = new HashMap<>();
        for (Object value : values) {
            if (value instanceof Map) result.putAll((Map<?, ?>) value);
            else result.put(null, value);
        }
        if (result.size() == 1 && result.containsKey(null)) return result.get(null);
        return result;
    }

    /**
     * 解析对当前调用方生效的拦截元数据：先是祖先的
     * {@link Context#intercept} 条目，然后是接纳方 fiber 的 {@code inject} 元数据。
     */
    public Object resolveIntercept() {
        List<Object> values = new ArrayList<>();
        InterceptTable intercept = ctx().intercept();
        while (intercept != null && intercept.contains(name)) {
            if (intercept.hasOwn(name)) values.add(0, intercept.getOwn(name));
            intercept = intercept.parent;
        }
        Context defSite = callers.peek() != null ? callers.peek().defSite() : ctx;
        ServiceRegistry.Located located = ServiceRegistry.locate(defSite, name);
        if (located != null && located.fiber != null) {
            Object value = located.fiber.inject().get(name);
            if (value != null) values.add(0, value);
        }
        return mergeIntercept(values);
    }

    /** 嵌套的 traced 调用会压栈；最内层的调用方胜出。 */
    void push(Context caller) {
        callers.push(caller);
    }

    void pop() {
        callers.poll();
    }

    <T> T withCaller(Context caller, Supplier<T> body) {
        callers.push(caller);
        try {
            return body.get();
        } finally {
            callers.poll();
        }
    }

    @Override
    public String toString() {
        return getClass().getSimpleName() + "<" + name + ">";
    }
}
