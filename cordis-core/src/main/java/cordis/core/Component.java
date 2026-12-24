package cordis.core;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 传给 {@link Context#use} 的组件定义：TS 里是函数、类或带 {@code apply}
 * 方法的对象；这里是 lambda、{@linkplain #of(Class) 类}，或任何
 * 实现该接口的对象。移植自 component.ts。
 *
 * <pre>{@code
 * ctx.use((ctx, config) -> {
 *     ctx.on("ping", args -> "pong");
 *     return () -> log.remove();   // 卸载时回滚该副作用
 * });
 * }</pre>
 */
@FunctionalInterface
public interface Component {
    /** 执行组件；可以返回一个副作用（{@link Disposable}、由它们组成的 {@link Iterable}、future 等）。 */
    Object apply(Context ctx, Object config) throws Throwable;

    /** 忽略自身配置的组件主体。 */
    @FunctionalInterface
    interface Body {
        Object apply(Context ctx) throws Throwable;
    }

    /** 没有配置的组件（{@code ctx.use(ctx -> ...)}）。 */
    static Component of(Body body) {
        return new Component() {
            @Override public Object apply(Context ctx, Object config) throws Throwable { return body.apply(ctx); }
            @Override public Object callback() { return body; }
        };
    }

    /** 用于 fiber 诊断与默认 logger 名称的显示名。 */
    default String name() {
        return null;
    }

    /** 组件激活前必需的服务。 */
    default Map<String, Object> inject() {
        return Collections.emptyMap();
    }

    /** 激活或更新前对配置应用的校验器（{@code Config}）。 */
    default Schema schema() {
        return null;
    }

    /** 组件的标识可执行体，用作注册表的键。 */
    default Object callback() {
        return this;
    }

    /** 组件是否为类；若是，其实例通过 {@link Fiber#instance()} 暴露。 */
    default boolean isConstructor() {
        return false;
    }

    /** 类组件：构造实例。 */
    default Object create(Context ctx, Object config) throws Throwable {
        return null;
    }

    default Component named(String name) {
        Component source = this;
        return new Component() {
            @Override public Object apply(Context ctx, Object config) throws Throwable { return source.apply(ctx, config); }
            @Override public String name() { return name; }
            @Override public Map<String, Object> inject() { return source.inject(); }
            @Override public Schema schema() { return source.schema(); }
            @Override public Object callback() { return source.callback(); }
            @Override public boolean isConstructor() { return source.isConstructor(); }
            @Override public Object create(Context ctx, Object config) throws Throwable { return source.create(ctx, config); }
        };
    }

    default Component withInject(Object inject) {
        Map<String, Object> resolved = Inject.resolve(inject);
        Component source = this;
        return new Component() {
            @Override public Object apply(Context ctx, Object config) throws Throwable { return source.apply(ctx, config); }
            @Override public String name() { return source.name(); }
            @Override public Map<String, Object> inject() { return resolved; }
            @Override public Schema schema() { return source.schema(); }
            @Override public Object callback() { return source.callback(); }
            @Override public boolean isConstructor() { return source.isConstructor(); }
            @Override public Object create(Context ctx, Object config) throws Throwable { return source.create(ctx, config); }
        };
    }

    default Component withSchema(Schema schema) {
        Component source = this;
        return new Component() {
            @Override public Object apply(Context ctx, Object config) throws Throwable { return source.apply(ctx, config); }
            @Override public String name() { return source.name(); }
            @Override public Map<String, Object> inject() { return source.inject(); }
            @Override public Schema schema() { return schema; }
            @Override public Object callback() { return source.callback(); }
            @Override public boolean isConstructor() { return source.isConstructor(); }
            @Override public Object create(Context ctx, Object config) throws Throwable { return source.create(ctx, config); }
        };
    }

    /**
     * 把一个类包装为组件。该类需要有公开的 {@code (Context, Object)} 构造器。
     * 静态字段 {@code inject}（{@link Map} 或 {@link List}）与 {@code Config}（{@link Schema}）
     * 会被当作元数据读取，与 TS 类组件一致；实现了
     * {@link Initializable} 的实例，其 {@code init()} 会被收集为副作用。
     */
    public static Component of(Class<?> type) {
        final Constructor<?> constructor;
        try {
            constructor = type.getConstructor(Context.class, Object.class);
        } catch (NoSuchMethodException e) {
            throw new IllegalArgumentException("component class " + type.getName() + " needs a public (Context, Object) constructor", e);
        }
        final Object inject = staticField(type, "inject");
        final Schema schema = (Schema) staticField(type, "Config");
        Object nameField = staticField(type, "name");
        final String name = nameField instanceof String ? (String) nameField : type.getSimpleName();
        return new Component() {
            Object instance;

            @Override
            public Object create(Context ctx, Object config) throws Throwable {
                instance = constructor.newInstance(ctx, config);
                return instance;
            }

            @Override
            public Object apply(Context ctx, Object config) throws Throwable {
                return instance instanceof Initializable ? ((Initializable) instance).init() : null;
            }

            @Override
            public String name() {
                return name;
            }

            @Override
            public Map<String, Object> inject() {
                return Inject.resolve(inject);
            }

            @Override
            public Schema schema() {
                return schema;
            }

            @Override
            public Object callback() {
                return type;
            }

            @Override
            public boolean isConstructor() {
                return true;
            }
        };
    }

    static Object staticField(Class<?> type, String name) {
        try {
            Field field = type.getDeclaredField(name);
            if (!Modifier.isStatic(field.getModifiers())) return null;
            field.setAccessible(true);
            return field.get(null);
        } catch (NoSuchFieldException | IllegalAccessException e) {
            return null;
        }
    }
}
