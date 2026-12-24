package cordis.logger;

import cordis.core.Errors;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 具名日志门面，暴露 {@code error} / {@code warn} / {@code info} / {@code debug} 四个方法
 * （{@code packages/logger/src/index.ts} 的 {@code Logger}）。
 */
public class Logger {
    /** 日志级别方法名集合。 */
    public static final String[] TYPES = {"error", "info", "warn", "debug"};

    private static final Pattern PLACEHOLDER = Pattern.compile("%([a-zA-Z%])");

    private static boolean isObject(Object value) {
        // 对应 TS 的 `typeof value === 'object' || typeof value === 'function'`（且非 null）
        return value != null && !(value instanceof String) && !(value instanceof Number)
                && !(value instanceof Boolean) && !(value instanceof Character);
    }

    private static String stringify(Object value) {
        return Time.stringify(value);
    }

    /** 不抛错地格式化一个值；格式化器失败时仅当 {@code reveal} 为真才回退到 {@code String(value)}。 */
    private static String safeFormat(Object value, java.util.function.Supplier<Object> format, boolean reveal) {
        try {
            return String.valueOf(format.get());
        } catch (Throwable ignored) {}
        if (reveal) {
            try {
                return String.valueOf(value);
            } catch (Throwable ignored) {}
        }
        return "[unformattable]";
    }

    static double toNumber(Object value) {
        if (value instanceof Number) return ((Number) value).doubleValue();
        if (value == null) return 0;
        if (value instanceof Boolean) return (Boolean) value ? 1 : 0;
        if (value instanceof String) {
            String text = ((String) value).trim();
            if (text.isEmpty()) return 0;
            try {
                return Double.parseDouble(text);
            } catch (NumberFormatException e) {
                return Double.NaN;
            }
        }
        return Double.NaN;
    }

    /** 按 JS 的规则把数值转成字符串（整数不带小数点）。 */
    public static String jsNumber(double value) {
        if (Double.isNaN(value)) return "NaN";
        if (Double.isInfinite(value)) return value > 0 ? "Infinity" : "-Infinity";
        if (value == Math.rint(value) && Math.abs(value) < 1e15) {
            return String.valueOf((long) value);
        }
        return String.valueOf(value);
    }

    /** {@code Math.trunc(Number(value))}。 */
    private static Object trunc(Object value) {
        double number = toNumber(value);
        if (Double.isNaN(number) || Double.isInfinite(number)) return jsNumber(number);
        return jsNumber(number < 0 ? Math.ceil(number) : Math.floor(number));
    }

    /** {@code Number(value)}。 */
    private static Object number(Object value) {
        return jsNumber(toNumber(value));
    }

    /** 内建 printf 风格占位符格式化器。 */
    private static final Map<Character, Formatter> DEFAULT_FORMATTERS;

    static {
        Map<Character, Formatter> map = new java.util.HashMap<>();
        map.put('s', (value, exporter, message) -> String.valueOf(value));
        map.put('d', (value, exporter, message) -> trunc(value));
        map.put('i', (value, exporter, message) -> trunc(value));
        map.put('f', (value, exporter, message) -> number(value));
        map.put('o', (value, exporter, message) -> stringify(value));
        map.put('O', (value, exporter, message) -> stringify(value));
        map.put('c', (value, exporter, message) -> "");
        map.put('C', (value, exporter, message) -> {
            Integer colors = exporter.colors();
            return color(exporter, code(message.name, colors == null ? null : colors), value, "");
        });
        DEFAULT_FORMATTERS = Collections.unmodifiableMap(map);
    }

    /** logger 名称。 */
    public String name;
    /** 追加到每条 {@link Message} 的额外字段。 */
    public Map<String, Object> meta;
    /** 未指定导出端阈值时的默认严重级别。 */
    public Integer level;

    private final LoggerService service;

    public Logger(String name, Integer level, Map<String, Object> meta, LoggerService service) {
        this.name = name;
        this.level = level;
        this.meta = meta;
        this.service = service;
    }

    // ---- 静态格式化工具 ----

    /** 按 {@code exporter.colors} 给 {@code value} 包上 ANSI 颜色转义；关闭颜色时直接转成字符串。 */
    public static String color(Exporter exporter, int code, Object value, String decoration) {
        Integer colors = exporter.colors();
        if (colors == null || colors == 0) return "" + value;
        return "\u001b[3" + (code < 8 ? String.valueOf(code) : "8;5;" + code)
                + (colors >= 2 ? decoration : "") + "m" + value + "\u001b[0m";
    }

    public static String color(Exporter exporter, int code, Object value) {
        return color(exporter, code, value, "");
    }

    private static final int[] C16 = {6, 2, 3, 4, 5, 1};
    private static final int[] C256 = {
            20, 21, 26, 27, 32, 33, 38, 39, 40, 41, 42, 43, 44, 45, 56, 57, 62,
            63, 68, 69, 74, 75, 76, 77, 78, 79, 80, 81, 92, 93, 98, 99, 112, 113,
            129, 134, 135, 148, 149, 160, 161, 162, 163, 164, 165, 166, 167, 168,
            169, 170, 171, 172, 173, 178, 179, 184, 185, 196, 197, 198, 199, 200,
            201, 202, 203, 204, 205, 206, 207, 208, 209, 214, 215, 220, 221,
    };

    /** 按名称与颜色深度计算一个稳定的 ANSI 调色板索引。 */
    public static int code(String name, Integer level) {
        int hash = 0;
        for (int i = 0; i < name.length(); i++) {
            hash = ((hash << 3) - hash) + name.charAt(i) + 13;
        }
        int[] colors = level == null || level == 0 ? new int[0] : level >= 2 ? C256 : C16;
        if (colors.length == 0) return 0;
        return colors[(int) (Math.abs((long) hash) % colors.length)];
    }

    /** {@code error.stack || error.message}：有栈帧时输出 {@code 类名: 消息} 加各行 {@code "\n\tat ..."}，否则只输出消息。 */
    public static String stackOf(Throwable error) {
        StackTraceElement[] frames = error.getStackTrace();
        if (frames.length == 0) return String.valueOf(error.getMessage());
        StringBuilder out = new StringBuilder(error.toString());
        for (StackTraceElement frame : frames) out.append("\n\tat ").append(frame);
        return out.toString();
    }

    /** 用导出端的格式化器把 {@code message} 格式化成文本，并把每行截断到 {@code maxLength}（默认 10240）。 */
    public static String format(Exporter exporter, Message message) {
        List<Object> args = new ArrayList<>(message.args);
        if (!args.isEmpty() && args.get(0) instanceof Throwable) {
            args.set(0, stackOf((Throwable) args.get(0)));
            args.add(0, "%s");
        } else if (args.isEmpty() || !(args.get(0) instanceof String)) {
            args.add(0, "%o");
        }

        String format = String.valueOf(args.remove(0));
        Map<Character, Formatter> custom = exporter.formatters();
        StringBuffer buffer = new StringBuffer();
        Matcher matcher = PLACEHOLDER.matcher(format);
        while (matcher.find()) {
            String match = matcher.group();
            char spec = matcher.group(1).charAt(0);
            String replacement;
            if (spec == '%') {
                replacement = "%";
            } else {
                Formatter customFormatter = custom == null ? null : custom.get(spec);
                Formatter formatter = customFormatter != null ? customFormatter : DEFAULT_FORMATTERS.get(spec);
                if (formatter != null) {
                    Object value = args.isEmpty() ? null : args.remove(0);
                    replacement = safeFormat(value, () -> formatter.format(value, exporter, message), customFormatter == null);
                } else {
                    replacement = match;
                }
            }
            matcher.appendReplacement(buffer, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(buffer);
        format = buffer.toString();

        Formatter customO = custom == null ? null : custom.get('o');
        Formatter oFormatter = customO != null ? customO : DEFAULT_FORMATTERS.get('o');
        StringBuilder result = new StringBuilder(format);
        for (Object arg : args) {
            if (isObject(arg)) {
                result.append(' ').append(safeFormat(arg, () -> oFormatter.format(arg, exporter, message), customO == null));
            } else {
                result.append(' ').append(safeFormat(arg, () -> arg, true));
            }
        }

        Integer maxLength = exporter.maxLength();
        int limit = maxLength == null ? 10240 : maxLength;
        String[] lines = result.toString().split("\\r?\\n", -1);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) out.append('\n');
            String line = lines[i];
            if (line.length() > limit) out.append(line, 0, limit).append("...");
            else out.append(line);
        }
        return out.toString();
    }

    // ---- 日志方法 ----

    public void error(Object... args) {
        _method("error", LoggerLevel.ERROR, args);
    }

    public void warn(Object... args) {
        _method("warn", LoggerLevel.WARN, args);
    }

    public void info(Object... args) {
        _method("info", LoggerLevel.INFO, args);
    }

    public void debug(Object... args) {
        _method("debug", LoggerLevel.DEBUG, args);
    }

    private void _method(String type, int level, Object[] args) {
        // 是否为错误由 expandError() 判断，因为检查本身也可能抛错
        if (args.length == 1 && isObject(args[0])) {
            for (Object value : expandError(args[0])) {
                _dispatch(type, level, Collections.singletonList(value), false);
            }
        } else {
            _dispatch(type, level, toList(args), false);
        }
    }

    private static List<Object> toList(Object[] args) {
        List<Object> list = new ArrayList<>(args.length);
        Collections.addAll(list, args);
        return list;
    }

    /**
     * 把一条消息投递到所有导出端。某个导出端的失败不影响其他导出端，
     * 并且在消息投递完毕后才上报；上报本身的失败会被丢弃。
     */
    void _dispatch(String type, int level, List<Object> args, boolean report) {
        LoggerService service = this.service;
        Map<Exporter, LoggerService.State> states = service._states;
        int sn = ++service._snMessage;
        long ts = System.currentTimeMillis();
        List<Throwable> errors = new ArrayList<>();
        // 上报可能在其他线程上并发派发，所以按快照遍历
        for (Exporter exporter : new ArrayList<>(service.exporters.values())) {
            try {
                Map<String, Integer> levels = exporter.levels();
                Integer targetLevel = levels != null && levels.get(name) != null ? levels.get(name)
                        : levels != null && levels.get("default") != null ? levels.get("default")
                        : this.level != null ? this.level : LoggerLevel.INFO;
                if (targetLevel < level) continue;
                Message message = new Message(sn, ts, name, type, level, args);
                if (meta != null) {
                    for (Map.Entry<String, Object> entry : meta.entrySet()) {
                        try {
                            apply(message, entry.getKey(), entry.getValue());
                        } catch (RuntimeException ignored) {}
                    }
                }
                Object result = exporter.export(message);
                // 非期物也会异步结算，这无害，因为消息按 sn 排序
                if (isObject(result)) {
                    resolve(result).whenComplete((v, error) -> {
                        if (error instanceof CompletionException && error.getCause() != null) error = error.getCause();
                        if (error == null) {
                            resolve(states, exporter, report, sn);
                        } else {
                            if (reject(states, exporter, report, sn)) this._report(error);
                        }
                    });
                } else {
                    resolve(states, exporter, report, sn);
                }
            } catch (Throwable error) {
                if (reject(states, exporter, report, sn)) errors.add(error);
            }
        }
        for (Throwable error : errors) this._report(error);
    }

    @SuppressWarnings("unchecked")
    private static CompletableFuture<Object> resolve(Object value) {
        if (value instanceof CompletableFuture) return (CompletableFuture<Object>) value;
        return CompletableFuture.completedFuture(value);
    }

    private static void apply(Message message, String key, Object value) {
        switch (key) {
            case "sn": message.sn = (Integer) value; break;
            case "ts": message.ts = (Long) value; break;
            case "name": message.name = (String) value; break;
            case "type": message.type = (String) value; break;
            case "level": message.level = (Integer) value; break;
            case "args": message.args = (List<Object>) value; break;
            case "fiber": message.fiber = (java.lang.ref.WeakReference<cordis.core.Fiber<?>>) value; break;
            default: break;
        }
    }

    private static LoggerService.State getState(Map<Exporter, LoggerService.State> states, Exporter exporter) {
        LoggerService.State state = states.get(exporter);
        if (state == null) {
            state = new LoggerService.State();
            states.put(exporter, state);
        }
        return state;
    }

    private static void resolve(Map<Exporter, LoggerService.State> states, Exporter exporter, boolean report, int sn) {
        if (report) return;
        LoggerService.State state = getState(states, exporter);
        state.success = Math.max(state.success, sn);
    }

    /**
     * 一个导出端连续失败只上报一次：只有在它于已上报的那次失败之后成功投递过普通消息，才再次上报。
     * 消息按 {@code sn} 而不是按异步结算的先后排序，晚到的失败会并入已上报的那次。
     */
    private static boolean reject(Map<Exporter, LoggerService.State> states, Exporter exporter, boolean report, int sn) {
        if (report) return false;
        LoggerService.State state = getState(states, exporter);
        int success = state.success;
        Integer reported = state.reported;
        if (reported != null && !(reported < success && success < sn)) return false;
        state.reported = sn;
        return true;
    }

    void _report(Throwable error) {
        Logger logger = new Logger("logger", null, null, this.service);
        for (Object value : expandError(error)) {
            logger._dispatch("error", LoggerLevel.ERROR, Collections.singletonList(value), true);
        }
    }

    // ---- 错误展开 ----

    /**
     * 把一个错误链展开为按出现顺序排列的列表（cause 在前，aggregate 成员逐个展开）。
     * 每个错误只出现一次，这同时也终止了环状链。无法检查的错误按原样返回。
     */
    @SuppressWarnings("unchecked")
    public static List<Object> expandError(Object value) {
        List<Object> out = new ArrayList<>();
        collect(value, Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>()), out);
        return out;
    }

    private static void collect(Object value, java.util.Set<Throwable> visited, List<Object> out) {
        try {
            if (!(value instanceof Throwable)) {
                out.add(value);
                return;
            }
            Throwable error = (Throwable) value;
            // 每个错误只记录一次，这也终止了环状链
            if (visited.contains(error)) return;
            visited.add(error);
            if (error instanceof Errors.AggregateError && ((Errors.AggregateError) error).errors instanceof List) {
                for (Throwable member : ((Errors.AggregateError) error).errors) {
                    collect(member, visited, out);
                }
                return;
            }
            if (error instanceof Errors.SuppressedError) {
                Errors.SuppressedError suppressed = (Errors.SuppressedError) error;
                collect(suppressed.suppressed, visited, out);
                collect(suppressed.error, visited, out);
                return;
            }
            Throwable cause = error.getCause();
            if (cause != null) {
                collect(cause, visited, out);
                out.add(error);
                return;
            }
        } catch (Throwable ignored) {}
        out.add(value);
    }
}
