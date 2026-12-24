package cordis.logger;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.IdentityHashMap;
import java.util.Map;

/** cosmokit {@code Time} 中与日志相关的两个格式化函数。 */
public final class Time {
    private Time() {}

    /** 把毫秒时长格式化为 {@code 3d / 2h / 5m / 1s / 120ms}。 */
    public static String format(long time) {
        long abs = Math.abs(time);
        if (abs >= 86400_000L) return (time / 86400_000L) + "d";
        if (abs >= 3600_000L) return (time / 3600_000L) + "h";
        if (abs >= 60_000L) return (time / 60_000L) + "m";
        if (abs >= 1000L) return (time / 1000L) + "s";
        return time + "ms";
    }

    /** 按 {@code yyyy-MM-dd hh:mm:ss} 一类的模板格式化当前时间。 */
    public static String template(String format) {
        return template(format, System.currentTimeMillis());
    }

    public static String template(String format, long time) {
        java.util.Date date = new java.util.Date(time);
        @SuppressWarnings("deprecation")
        int year = date.getYear() + 1900, month = date.getMonth() + 1, day = date.getDate();
        @SuppressWarnings("deprecation")
        int hour = date.getHours(), minute = date.getMinutes(), second = date.getSeconds();
        return format.replace("yyyy", String.valueOf(year))
                .replace("MM", pad(month)).replace("dd", pad(day))
                .replace("hh", pad(hour)).replace("mm", pad(minute)).replace("ss", pad(second));
    }

    private static String pad(int value) {
        return value < 10 ? "0" + value : String.valueOf(value);
    }

    // ---- 供格式化器共用的 JSON 序列化 ----

    /** 对应 {@code JSON.stringify} 加上循环引用与大整数的处理；无法序列化的值交给 {@code fallback}。 */
    public static String stringify(Object value) {
        StringBuilder out = new StringBuilder();
        writeJson(value, out, new IdentityHashMap<Object, Boolean>(), null);
        return out.toString();
    }

    private static void writeJson(Object value, StringBuilder out, IdentityHashMap<Object, Boolean> ancestors, Object holder) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof String || value instanceof Character) {
            quote(out, String.valueOf(value));
        } else if (value instanceof Boolean) {
            out.append(value);
        } else if (value instanceof Long && (((Long) value) > 9007199254740991L || ((Long) value) < -9007199254740991L)) {
            quote(out, value + "n");
        } else if (value instanceof Number) {
            out.append(value);
        } else if (value instanceof Map || value instanceof Iterable || value.getClass().isArray() || value instanceof Enum) {
            if (ancestors.containsKey(value)) {
                out.append("\"[Circular]\"");
                return;
            }
            ancestors.put(value, Boolean.TRUE);
            if (value instanceof Map) {
                out.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                    if (!first) out.append(',');
                    first = false;
                    quote(out, String.valueOf(entry.getKey()));
                    out.append(':');
                    writeJson(entry.getValue(), out, ancestors, value);
                }
                out.append('}');
            } else {
                out.append('[');
                boolean first = true;
                for (Object item : iterable(value)) {
                    if (!first) out.append(',');
                    first = false;
                    writeJson(item, out, ancestors, value);
                }
                out.append(']');
            }
            ancestors.remove(value);
        } else {
            // 普通对象：按字段序列化
            if (ancestors.containsKey(value)) {
                out.append("\"[Circular]\"");
                return;
            }
            ancestors.put(value, Boolean.TRUE);
            out.append('{');
            boolean first = true;
            for (Class<?> type = value.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
                for (Field field : type.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) continue;
                    Object item;
                    try {
                        field.setAccessible(true);
                        item = field.get(value);
                    } catch (Throwable error) {
                        continue;
                    }
                    if (!first) out.append(',');
                    first = false;
                    quote(out, field.getName());
                    out.append(':');
                    writeJson(item, out, ancestors, value);
                }
            }
            out.append('}');
            ancestors.remove(value);
        }
    }

    private static Iterable<?> iterable(Object value) {
        if (value instanceof Iterable) return (Iterable<?>) value;
        int length = java.lang.reflect.Array.getLength(value);
        java.util.List<Object> list = new java.util.ArrayList<>(length);
        for (int i = 0; i < length; i++) list.add(java.lang.reflect.Array.get(value, i));
        return list;
    }

    private static void quote(StringBuilder out, String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c == '\n') out.append("\\n");
            else if (c == '\r') out.append("\\r");
            else if (c == '\t') out.append("\\t");
            else if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
            else out.append(c);
        }
        out.append('"');
    }
}
