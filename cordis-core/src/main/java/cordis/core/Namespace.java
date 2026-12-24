package cordis.core;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * 以 {@code ctx.name} 暴露的 {@code name:key} 服务的视图。移植自
 * reflect.ts 的 {@code NamespaceHandler} 代理。
 *
 * <p>{@code ctx.namespace("std").get("timer")} 读取上下文的服务 {@code "std:timer"}；
 * {@link #get(Class)} 返回接口类型的视图，其方法按名字映射到服务
 * （{@code foo()} / {@code getFoo()} 对应 {@code prefix + ":foo"}）。</p>
 */
public final class Namespace {
    private final Context ctx;
    private final String prefix;

    Namespace(Context ctx, String name) {
        this.ctx = ctx;
        this.prefix = name + ":";
    }

    /** 命名空间名。 */
    public String name() {
        return prefix.substring(0, prefix.length() - 1);
    }

    /** 在上下文中读取服务 {@code name:key}。 */
    public Object get(String key) {
        return ctx.get(prefix + key);
    }

    /** 上下文是否声明了服务 {@code name:key}。 */
    public boolean has(String key) {
        return ctx.services().isDeclared(prefix + key);
    }

    /** 替换当前 fiber 提供的服务 {@code name:key}。 */
    public boolean set(String key, Object value) {
        return ctx.set(prefix + key, value);
    }

    /** 接口类型的视图：每个方法读取服务 {@code prefix + methodName}。 */
    @SuppressWarnings("unchecked")
    public <T> T get(Class<T> type) {
        return (T) Proxy.newProxyInstance(Namespace.class.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            String name = method.getName();
            if (method.getDeclaringClass() == Object.class) {
                switch (name) {
                    case "toString": return "namespace " + name();
                    case "hashCode": return System.identityHashCode(proxy);
                    default: return proxy == args[0];
                }
            }
            if (name.startsWith("get") && name.length() > 3) {
                name = Character.toLowerCase(name.charAt(3)) + name.substring(4);
            }
            Object value = get(name);
            Class<?> returnType = method.getReturnType();
            if (value == null || returnType.isInstance(value)) return value;
            if (returnType.isInterface()) return new Namespace(ctx, prefix + name).get(returnType);
            throw new IllegalStateException("service \"" + prefix + name + "\" is not a " + returnType.getName());
        });
    }

    @Override
    public String toString() {
        return "namespace " + name();
    }
}
