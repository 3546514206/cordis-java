package cordis.spec;

import cordis.core.Component;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * 以声明中 {@code name} 导入组件，移植自 import.ts。
 *
 * <p>Node 版通过动态 {@code import()} 解析模块；这里默认把 {@code name} 当作
 * 类名加载，并要求该类实现 {@link Component} 或带有名为 {@code default}
 * 的静态字段（对应 ES 模块的默认导出）。宿主可用 {@link #setImporter} 替换这一行为。</p>
 */
public final class Import {
    private Import() {}

    /** 按声明导入一个模块。 */
    @FunctionalInterface
    public interface Importer {
        /**
         * @param specifier 声明中的 {@code name}
         * @param baseUrl   解析相对名称的基准位置，没有 {@code std:fs} 时为 {@code null}
         */
        CompletableFuture<Object> apply(String specifier, String baseUrl) throws Throwable;
    }

    /** 找不到 {@code name} 对应的模块。 */
    public static final class ModuleNotFoundError extends RuntimeException {
        public final String specifier;

        public ModuleNotFoundError(String specifier, String message) {
            super(message);
            this.specifier = specifier;
        }

        @Override
        public String toString() {
            return "ModuleNotFoundError: " + getMessage();
        }
    }

    private static Importer importer;

    /** 当前的导入器；为 {@code null} 时按类名加载。 */
    public static Importer getImporter() {
        return importer;
    }

    /** 替换导入器，返回之前的导入器。 */
    public static Importer setImporter(Importer value) {
        Importer previous = importer;
        importer = value;
        return previous;
    }

    /** 取模块命名空间对象导出的组件：优先 {@code default}，其次对象本身。 */
    public static Object unwrapExports(Object exports) {
        if (exports == null) return null;
        if (exports instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) exports;
            Object def = map.get("default");
            if (def instanceof Map && ((Map<?, ?>) def).get("default") != null && Boolean.TRUE.equals(((Map<?, ?>) def).get("__esModule"))) {
                return ((Map<?, ?>) def).get("default");
            }
            return def != null ? def : exports;
        }
        return exports;
    }

    /**
     * 导入 {@code name} 指定的模块。
     *
     * @throws ModuleNotFoundError 模块不存在
     */
    public static CompletableFuture<Object> importModule(String name, String baseUrl) {
        Importer current = importer;
        if (current != null) {
            try {
                return current.apply(name, baseUrl);
            } catch (Throwable e) {
                return failed(e);
            }
        }
        CompletableFuture<Object> future = new CompletableFuture<>();
        try {
            Class<?> clazz = Class.forName(name);
            Object component = toComponent(clazz);
            future.complete(component);
        } catch (ClassNotFoundException e) {
            future.completeExceptionally(new ModuleNotFoundError(name, "Cannot find module '" + name + "'"));
        } catch (Throwable e) {
            future.completeExceptionally(e);
        }
        return future;
    }

    /** 把一个类转成组件：实现 {@link Component} 的实例，或静态字段 {@code default}。 */
    static Object toComponent(Class<?> clazz) throws Throwable {
        try {
            java.lang.reflect.Field field = clazz.getField("default");
            Object value = field.get(null);
            if (value != null) return value;
        } catch (NoSuchFieldException ignored) {}
        if (Component.class.isAssignableFrom(clazz)) {
            return clazz.getDeclaredConstructor().newInstance();
        }
        return clazz;
    }

    static CompletableFuture<Void> failedFuture(Throwable error) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        future.completeExceptionally(error);
        return future;
    }

    static <T> CompletableFuture<T> failed(Throwable error) {
        CompletableFuture<T> future = new CompletableFuture<>();
        future.completeExceptionally(error);
        return future;
    }

    static Throwable unwrap(Throwable error) {
        if (error instanceof CompletionException && error.getCause() != null) return error.getCause();
        if (error instanceof java.util.concurrent.ExecutionException && error.getCause() != null) return error.getCause();
        return error;
    }
}
