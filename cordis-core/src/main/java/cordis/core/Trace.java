package cordis.core;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * utils.ts 中可追踪代理的 Java 对应物。
 *
 * <p>TS 把经由上下文拿到的每个服务都包进 {@code Proxy}，使服务方法内部的
 * {@code this.ctx} 是调用方的上下文：方法注册的副作用属于调用方的 fiber，
 * 它拿到的服务则从服务自身的上下文解析。Java 没有属性代理，
 * 所以改用服务接口之上的 JDK 动态代理得到同样的结果：
 * 每次调用期间把调用方记录在目标对象上，
 * 由 {@link Service#ctx()} 读回。按类而不是按接口访问的服务不做
 * 追踪；它们的 {@code ctx()} 仍是自己的。</p>
 */
final class Trace {
    private Trace() {}

    private static final Map<Object, Context> callers = new IdentityHashMap<>();

    /** 创建该 traced 视图时的调用方；{@code value} 未被追踪时为 {@code null}。 */
    static Context callerOf(Object traced) {
        return callers.get(traced);
    }

    /** 使用方可以在 {@code ctx.get(type)} 中写出的每个类型：{@link Service} 以下的类层次与全部接口。 */
    static Class<?>[] bindings(Class<?> type) {
        Set<Class<?>> result = new LinkedHashSet<>();
        for (Class<?> c = type; c != null && c != Service.class; c = c.getSuperclass()) {
            result.add(c);
            for (Class<?> i : c.getInterfaces()) {
                if (i != Initializable.class) result.add(i);
            }
        }
        return result.toArray(new Class[0]);
    }

    static Class<?>[] interfaces(Class<?> type) {
        Set<Class<?>> result = new LinkedHashSet<>();
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (Class<?> i : c.getInterfaces()) {
                if (i == Initializable.class) continue;
                result.add(i);
            }
        }
        return result.toArray(new Class[0]);
    }

    /** @return 面向 {@code caller} 的 {@code value} traced 视图；不可追踪时返回值本身。 */
    @SuppressWarnings("unchecked")
    static <T> T trace(Object value, Context caller) {
        if (!(value instanceof Service)) return (T) value;
        Service service = (Service) value;
        Class<?>[] interfaces = interfaces(service.getClass());
        if (interfaces.length == 0) return (T) value;
        Context useSite = caller;
        T traced = (T) Proxy.newProxyInstance(service.getClass().getClassLoader(), interfaces, (proxy, method, args) -> {
            service.push(useSite);
            try {
                Object result = method.invoke(service, args);
                return result instanceof Service ? trace(result, useSite) : result;
            } catch (InvocationTargetException e) {
                throw e.getCause();
            } finally {
                service.pop();
            }
        });
        callers.put(traced, caller);
        return traced;
    }
}
