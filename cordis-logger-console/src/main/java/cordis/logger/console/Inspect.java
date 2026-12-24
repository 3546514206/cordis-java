package cordis.logger.console;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code node:util} 的 {@code inspect(value, { depth: Infinity, compact: true, breakLength: Infinity })}
 * 的 Java 替身：始终单行、紧凑格式。
 *
 * <ul>
 *   <li>{@code Map} 渲染成 {@code { key: 'v' }}，{@link Iterable} 与数组渲染成 {@code [ 1, 2 ]}；</li>
 *   <li>字符串用单引号；数字、布尔、{@code null} 原样；</li>
 *   <li>其他对象按公开字段渲染成 {@code { field: value }}，循环引用标为 {@code [Circular]}；</li>
 *   <li>不能渲染的值标为 {@code [unformattable]}。</li>
 * </ul>
 */
final class Inspect {
    private Inspect() {}

    static String inspect(Object value, boolean colors) {
        try {
            return render(value, new IdentityHashMap<Object, Boolean>());
        } catch (Throwable error) {
            return "[unformattable]";
        }
    }

    private static String render(Object value, IdentityHashMap<Object, Boolean> ancestors) throws IllegalAccessException {
        if (value == null) return "null";
        if (value instanceof String) return quote((String) value);
        if (value instanceof Character) return quote(value.toString());
        if (value instanceof Boolean || value instanceof Integer || value instanceof Long || value instanceof Short
                || value instanceof Byte || value instanceof java.math.BigInteger) return value.toString();
        if (value instanceof Double || value instanceof Float) return cordis.logger.Logger.jsNumber(((Number) value).doubleValue());
        if (value instanceof Throwable) return cordis.logger.Logger.stackOf((Throwable) value);
        if (value instanceof Map || value instanceof Iterable || value.getClass().isArray() || value instanceof Collection) {
            if (ancestors.put(value, Boolean.TRUE) != null) return "[Circular]";
            List<String> parts = new ArrayList<>();
            boolean entries = value instanceof Map;
            if (entries) {
                for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                    parts.add(key(entry.getKey()) + ": " + render(entry.getValue(), ancestors));
                }
            } else {
                for (Object item : asList(value)) parts.add(render(item, ancestors));
            }
            ancestors.remove(value);
            String body = String.join(", ", parts);
            return entries ? "{ " + body + " }" : "[ " + body + " ]";
        }
        if (value instanceof Enum) return value.toString();
        // 普通对象：按声明顺序的公开字段
        if (ancestors.put(value, Boolean.TRUE) != null) return "[Circular]";
        List<String> parts = new ArrayList<>();
        for (Class<?> c = value.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || !Modifier.isPublic(field.getModifiers())) continue;
                parts.add(field.getName() + ": " + render(field.get(value), ancestors));
            }
        }
        ancestors.remove(value);
        return "{ " + String.join(", ", parts) + " }";
    }

    private static List<Object> asList(Object value) {
        List<Object> out = new ArrayList<>();
        if (value instanceof Iterable) {
            for (Object item : (Iterable<?>) value) out.add(item);
            return out;
        }
        int length = java.lang.reflect.Array.getLength(value);
        for (int i = 0; i < length; i++) out.add(java.lang.reflect.Array.get(value, i));
        return out;
    }

    private static String key(Object key) {
        return key instanceof String && ((String) key).matches("[A-Za-z_$][A-Za-z0-9_$]*") ? (String) key : render0(key);
    }

    private static String render0(Object key) {
        try {
            return render(key, new IdentityHashMap<Object, Boolean>());
        } catch (IllegalAccessException e) {
            return String.valueOf(key);
        }
    }

    /** 单引号字符串，转义反斜杠、单引号与换行。 */
    static String quote(String text) {
        StringBuilder out = new StringBuilder("'");
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            switch (ch) {
                case '\\': out.append("\\\\"); break;
                case '\'': out.append("\\'"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                default: out.append(ch);
            }
        }
        return out.append('\'').toString();
    }
}
