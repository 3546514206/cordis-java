package cordis.spec;

import cordis.core.Context;

import javax.script.Bindings;
import javax.script.Invocable;
import javax.script.ScriptContext;
import javax.script.ScriptEngine;
import javax.script.ScriptEngineManager;
import javax.script.ScriptException;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.HashMap;
import java.util.Set;
import java.util.HashMap;
import java.util.function.BiFunction;

/**
 * 声明式配置里的表达式求值与插值，移植自 expression.ts。
 *
 * <p>表达式在 JavaScript 中书写，这里由 JDK 自带的 Nashorn 引擎以
 * {@code with (ctx) { return eval(expr) }} 的形式求值；上下文包装成
 * {@link javax.script.ScriptObjectMirror} 可识别的 {@code JSObject}，
 * 自由变量先查上下文属性，再查当前隔离域内的服务。</p>
 */
public final class Expression {
    private Expression() {}

    /** 一个待求值的 JavaScript 表达式。 */
    public static final class JsExpr {
        public final String value;

        public JsExpr(String value) {
            this.value = value;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof JsExpr && ((JsExpr) o).value.equals(value);
        }

        @Override
        public int hashCode() {
            return value.hashCode();
        }

        @Override
        public String toString() {
            return "${" + value + "}";
        }
    }

    /** 一个不再插值的字面量值。 */
    public static final class RawValue {
        public final Object value;

        public RawValue(Object value) {
            this.value = value;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof RawValue && deepEqual(((RawValue) o).value, value);
        }

        @Override
        public int hashCode() {
            return value == null ? 0 : value.hashCode();
        }
    }

    /** 源码位置。 */
    public static final class SourceLocation {
        public final String filename;
        public final int line;
        public final int column;

        public SourceLocation(String filename, int line, int column) {
            this.filename = filename;
            this.line = line;
            this.column = column;
        }

        @Override
        public String toString() {
            return formatLocation(this);
        }
    }

    /** 插值过程的追踪信息：出错的路径与源码定位。 */
    public interface Trace {
        /** 以点号连接的路径，作为出错时的标签。 */
        String label();

        /** 定位表达式内 {@code offset} 处；无法定位时为 {@code null}。 */
        SourceLocation locate(int offset);
    }

    public static boolean isJsExpr(Object value) {
        return value instanceof JsExpr || (value instanceof Map && ((Map<?, ?>) value).get("__jsExpr") instanceof String);
    }

    public static boolean isRawValue(Object value) {
        return value instanceof RawValue || (value instanceof Map && ((Map<?, ?>) value).containsKey("__rawValue"));
    }

    /** {@code JsExpr} 包装的表达式文本。 */
    public static String jsExpr(Object value) {
        return value instanceof JsExpr ? ((JsExpr) value).value : (String) ((Map<?, ?>) value).get("__jsExpr");
    }

    /** {@code RawValue} 包装的字面值。 */
    public static Object rawValue(Object value) {
        return value instanceof RawValue ? ((RawValue) value).value : ((Map<?, ?>) value).get("__rawValue");
    }

    /** JS 对象语义下的“对象”：非 {@code null} 且非原始值的 Java 对象（排除 {@link JsExpr} 与 {@link RawValue} 由调用方处理）。 */
    public static boolean isObject(Object value) {
        return value instanceof Map || value instanceof List || value instanceof JsExpr || value instanceof RawValue;
    }

    private static final ScriptEngine ENGINE = new ScriptEngineManager().getEngineByName("nashorn");
    private static final Object WRAPPER;

    static {
        try {
            WRAPPER = ENGINE.eval("(function (ctx, keys, expr) {\n"
                    + "  var scope = {}\n"
                    + "  var get = ctx.$get\n"
                    + "  for (var i = 0; i < keys.length; i++) {\n"
                    + "    var key = keys[i]\n"
                    + "    Object.defineProperty(scope, key, { get: function () { return get(key) } })\n"
                    + "  }\n"
                    + "  with (scope) { return eval(expr) }\n"
                    + "})");
        } catch (ScriptException e) {
            throw new IllegalStateException("nashorn is not available", e);
        }
    }

    /** Java 数组在脚本中的只读视图。 */
    @SuppressWarnings("deprecation")
    static final class ArrayView implements jdk.nashorn.api.scripting.JSObject {
        private final Object[] items;
        ArrayView(Object[] items) { this.items = items; }
        @Override public boolean isArray() { return true; }
        @Override public boolean isFunction() { return false; }
        @Override public boolean isStrictFunction() { return false; }
        @Override public double toNumber() { return Double.NaN; }
        @Override public Object getSlot(int index) { return index >= 0 && index < items.length ? items[index] : null; }
        @Override public boolean hasSlot(int index) { return index >= 0 && index < items.length; }
        @Override public Object getMember(String name) { return "length".equals(name) ? (Object) Double.valueOf(items.length) : null; }
        @Override public boolean hasMember(String name) { return "length".equals(name); }
        @Override public void setMember(String name, Object value) { throw new UnsupportedOperationException(); }
        @Override public void setSlot(int index, Object value) { throw new UnsupportedOperationException(); }
        @Override public void removeMember(String name) { throw new UnsupportedOperationException(); }
        @Override public Set<String> keySet() { return java.util.Collections.singleton("length"); }
        @Override public java.util.Collection<Object> values() { return java.util.Arrays.asList(items); }
        @Override public boolean isInstance(Object instance) { return false; }
        @Override public boolean isInstanceOf(Object clazz) { return false; }
        @Override public String getClassName() { return "Array"; }
        @Override public Object call(Object self, Object... args) { throw new UnsupportedOperationException(); }
        @Override public Object newObject(Object... args) { throw new UnsupportedOperationException(); }
        @Override public Object eval(String script) { throw new UnsupportedOperationException(); }
    }

    /** 上下文在脚本中的视图：属性优先，其次是服务。 */
    @SuppressWarnings("deprecation")
    static final class ContextView implements jdk.nashorn.api.scripting.JSObject {
        @Override public double toNumber() { return Double.NaN; }
        @Override public boolean isStrictFunction() { return false; }
        @Override public boolean isInstance(Object instance) { return false; }
        @Override public boolean isInstanceOf(Object clazz) { return false; }
        @Override public String getClassName() { return "Object"; }
        @Override public Object getSlot(int index) { return null; }
        @Override public boolean hasSlot(int index) { return false; }
        @Override public void removeMember(String name) { throw new UnsupportedOperationException(); }
        @Override public void setMember(String name, Object value) { throw new UnsupportedOperationException(); }
        @Override public void setSlot(int index, Object value) { throw new UnsupportedOperationException(); }
        @Override public java.util.Collection<Object> values() {
            java.util.List<Object> result = new java.util.ArrayList<>();
            for (String key : keySet()) result.add(getMember(key));
            return result;
        }
        @Override public Object call(Object self, Object... args) { throw new UnsupportedOperationException(); }
        @Override public Object newObject(Object... args) { throw new UnsupportedOperationException(); }
        @Override public Object eval(String script) { throw new UnsupportedOperationException(); }
        private final Context ctx;
        /** 脚本里按名字取值的函数：{@code ctx.$get(key)}。 */
        private final jdk.nashorn.api.scripting.JSObject GETTER = new jdk.nashorn.api.scripting.JSObject() {
            @Override public boolean isFunction() { return true; }
            @Override public boolean isStrictFunction() { return false; }
            @Override public double toNumber() { return Double.NaN; }
            @Override public Object call(Object self, Object... args) {
                return args.length == 0 ? null : ContextView.this.getMember(String.valueOf(args[0]));
            }
            @Override public Object newObject(Object... args) { throw new UnsupportedOperationException(); }
            @Override public Object eval(String script) { throw new UnsupportedOperationException(); }
            @Override public Object getMember(String name) { return null; }
            @Override public boolean hasMember(String name) { return false; }
            @Override public Object getSlot(int index) { return null; }
            @Override public boolean hasSlot(int index) { return false; }
            @Override public void removeMember(String name) { throw new UnsupportedOperationException(); }
            @Override public void setMember(String name, Object value) { throw new UnsupportedOperationException(); }
            @Override public void setSlot(int index, Object value) { throw new UnsupportedOperationException(); }
            @Override public Set<String> keySet() { return java.util.Collections.emptySet(); }
            @Override public java.util.Collection<Object> values() { return java.util.Collections.emptyList(); }
            @Override public boolean isInstance(Object instance) { return false; }
            @Override public boolean isInstanceOf(Object clazz) { return false; }
            @Override public String getClassName() { return "Function"; }
            @Override public boolean isArray() { return false; }
        };

        ContextView(Context ctx) {
            this.ctx = ctx;
        }

        @Override
        public Object getMember(String name) {
            if ("$get".equals(name)) return GETTER;
            Object prop = ctx.property(name);
            if (prop != null) return prop;
            return ctx.services().get(ctx, name);
        }

        @Override
        public boolean hasMember(String name) {
            return "$get".equals(name) || ctx.property(name) != null || ctx.services().getImpl(ctx, name, false) != null;
        }

        @Override
        public boolean isArray() {
            return false;
        }

        @Override
        public boolean isFunction() {
            return false;
        }

        @Override
        public Set<String> keySet() {
            Set<String> keys = ctx.propertyNames();
            // 隔离表里的名称即服务名
            for (cordis.core.IsolateTable t = ctx.isolate(); t != null; t = t.parent) keys.addAll(t.own().keySet());
            return keys;
        }
    }

    /** 在 {@code ctx} 中求值 {@code expr}。 */
    public static Object evaluate(Context ctx, String expr) {
        ContextView view = new ContextView(ctx);
        try {
            return ((Invocable) ENGINE).invokeMethod(WRAPPER, "call", null, view, new ArrayView(view.keySet().toArray()), expr);
        } catch (Throwable e) {
            Throwable cause = e instanceof ScriptException ? e.getCause() : null;
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw new EvalException(expr, e);
        }
    }

    /** 表达式无法求值时抛出的异常。 */
    public static final class EvalException extends RuntimeException {
        public EvalException(String expr, Throwable cause) {
            super("failed to evaluate `" + expr + "`: " + cause, cause);
        }
    }

    /**
     * 递归插值：{@link RawValue} 取其字面量，{@link JsExpr} 求值，数组与对象逐项处理，其余原样返回。
     *
     * @param locate 可选，按路径定位源码；出错时把位置补进异常消息
     */
    public static Object interpolate(Context ctx, Object value, List<Object> path, BiFunction<List<Object>, Integer, SourceLocation> locate) {
        if (isRawValue(value)) return rawValue(value);
        if (isJsExpr(value)) {
            try {
                return evaluate(ctx, jsExpr(value));
            } catch (RuntimeException e) {
                SourceLocation location = locate == null ? null : locate.apply(path, 0);
                if (location == null) throw e;
                throw new LocatedException(path, location, e);
            }
        }
        if (!(value instanceof Map) && !(value instanceof List)) return value;
        if (value instanceof List) {
            List<Object> result = new ArrayList<>();
            List<?> list = (List<?>) value;
            for (int i = 0; i < list.size(); i++) {
                List<Object> next = append(path, i);
                result.add(interpolate(ctx, list.get(i), next, locate));
            }
            return result;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
            List<Object> next = append(path, entry.getKey());
            result.put(String.valueOf(entry.getKey()), interpolate(ctx, entry.getValue(), next, locate));
        }
        return result;
    }

    private static List<Object> append(List<Object> path, Object segment) {
        List<Object> next = new ArrayList<>(path);
        next.add(segment);
        return next;
    }

    /** 插值出错，附带路径与源码位置。 */
    public static final class LocatedException extends RuntimeException {
        public final List<Object> path;
        public final SourceLocation location;

        LocatedException(List<Object> path, SourceLocation location, Throwable cause) {
            super(cause.getMessage() + " (at " + formatPath(path) + ", " + formatLocation(location) + ")", cause);
            this.path = path;
            this.location = location;
        }
    }

    /** 原地替换 {@code target} 的自有键为 {@code source} 的键。 */
    public static void swap(Map<String, Object> target, Map<String, Object> source) {
        target.clear();
        if (source != null) target.putAll(source);
    }

    public static String formatLocation(SourceLocation location) {
        return location.filename + ":" + location.line + ":" + location.column;
    }

    public static String formatPath(List<Object> path) {
        StringBuilder sb = new StringBuilder();
        for (Object segment : path) sb.append(sb.length() == 0 ? "" : ".").append(segment);
        return sb.toString();
    }

    public static String formatIssue(String message, SourceLocation location, String path) {
        String where = path;
        if (location != null) where = where == null ? formatLocation(location) : where + ", " + formatLocation(location);
        return where == null ? "  - " + message : "  - " + message + " (at " + where + ")";
    }

    /** cosmokit 风格的结构相等比较。 */
    public static boolean deepEqual(Object a, Object b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (a instanceof Map && b instanceof Map) {
            Map<?, ?> ma = (Map<?, ?>) a, mb = (Map<?, ?>) b;
            if (ma.size() != mb.size()) return false;
            for (Map.Entry<?, ?> entry : ma.entrySet()) {
                if (!mb.containsKey(entry.getKey())) return false;
                if (!deepEqual(entry.getValue(), mb.get(entry.getKey()))) return false;
            }
            return true;
        }
        if (a instanceof List && b instanceof List) {
            List<?> la = (List<?>) a, lb = (List<?>) b;
            if (la.size() != lb.size()) return false;
            for (int i = 0; i < la.size(); i++) {
                if (!deepEqual(la.get(i), lb.get(i))) return false;
            }
            return true;
        }
        if (a instanceof Number && b instanceof Number) return ((Number) a).doubleValue() == ((Number) b).doubleValue();
        return a.equals(b);
    }

    /** 不可变的单键映射。 */
    public static Map<String, Object> mapOf(String key, Object value) {
        return Collections.singletonMap(key, value);
    }

    /** 可变的有序映射。 */
    public static Map<String, Object> map(Object... kv) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) result.put((String) kv[i], kv[i + 1]);
        return result;
    }

    static Map<String, Object> copy(Map<String, Object> source) {
        return new HashMap<>(source);
    }
}
