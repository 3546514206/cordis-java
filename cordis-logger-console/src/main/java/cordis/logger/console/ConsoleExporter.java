package cordis.logger.console;

import cordis.core.Context;
import cordis.core.Errors;
import cordis.core.Schema;
import cordis.core.Time;
import cordis.logger.Exporter;
import cordis.logger.Formatter;
import cordis.logger.Logger;
import cordis.logger.LoggerApi;
import cordis.logger.Message;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把 Cordis 日志格式化后打印到控制台的导出端
 * （{@code packages/logger-console/src/shared.ts} 的 {@code ConsoleExporter}，
 * 并带上 Node 版 {@code index.ts} 里基于 {@code node:util} 检查的 {@code o} / {@code O} 格式化器）。
 *
 * <p>既是 {@link Exporter}，也是组件：构造时通过 {@code ctx.get("std:logger").exporter(this)} 注册自己。</p>
 */
public class ConsoleExporter implements Exporter {
    /** 组件名。 */
    public static final String name = "logger-console";
    /** 组件所需服务。 */
    public static final List<String> inject = Arrays.asList("std:logger");
    /** 组件配置校验器（{@code ConsoleExporter.Config} 的 schemastery 定义）。 */
    public static final Schema Config = value -> Options.of(value);

    static Errors.ValidationError issue(String message, Object... path) {
        return new Errors.ValidationError(Collections.singletonList(new Schema.Issue(message, path)));
    }

    /**
     * 组件配置（TS 的 {@code ConsoleExporter.Config}，这里叫 {@code Options} 以免与同名字段冲突）。接受同形状的 {@link Map}
     * （缺省字段取 TS 定义的默认值：{@code showDiff=false}、{@code showTime="yyyy-MM-dd hh:mm:ss "}）。
     */
    public static class Options {
        /** 颜色深度：{@code false} 或 {@code 0} 关闭，{@code 1} 为 16 色，{@code 2} / {@code 3} 为 256 色；{@code null} 表示按终端探测。 */
        public Integer colors;
        /** 每行最大长度，默认 10240。 */
        public Integer maxLength;
        /** 各 logger 的级别阈值，{@code default} 为兜底键。 */
        public Map<String, Integer> levels;
        /** 是否追加与上一条的间隔。 */
        public boolean showDiff = false;
        /** 时间戳模板；空串表示不带时间戳。 */
        public String showTime = "yyyy-MM-dd hh:mm:ss ";
        /** 名称标签布局。 */
        public LabelStyle label;

        /** 从 {@link Map} 或 {@link Options} 解析配置并做类型校验。 */
        public static Options of(Object value) throws Throwable {
            if (value instanceof Options) return (Options) value;
            Map<?, ?> map = asObject(value, "value");
            Options config = new Options();
            Object colors = map.get("colors");
            if (colors instanceof Boolean) colors = Boolean.FALSE.equals(colors) ? 0 : 3;
            if (colors != null) {
                if (!(colors instanceof Number) || ((Number) colors).intValue() < 0) throw issue("expected false or a non-negative number", "colors");
                config.colors = ((Number) colors).intValue();
            }
            Object maxLength = map.get("maxLength");
            if (maxLength != null) {
                if (!(maxLength instanceof Number)) throw issue("expected a number", "maxLength");
                config.maxLength = ((Number) maxLength).intValue();
            }
            Object levels = map.get("levels");
            if (levels != null) {
                Map<?, ?> raw = asObject(levels, "levels");
                config.levels = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : raw.entrySet()) {
                    if (!(entry.getValue() instanceof Number)) throw issue("expected a number", "levels", entry.getKey());
                    config.levels.put(String.valueOf(entry.getKey()), ((Number) entry.getValue()).intValue());
                }
            }
            Object showDiff = map.get("showDiff");
            if (showDiff != null) {
                if (!(showDiff instanceof Boolean)) throw issue("expected a boolean", "showDiff");
                config.showDiff = (Boolean) showDiff;
            }
            Object showTime = map.get("showTime");
            if (showTime != null) {
                if (!(showTime instanceof String)) throw issue("expected a string", "showTime");
                config.showTime = (String) showTime;
            }
            Object label = map.get("label");
            if (label != null) {
                Map<?, ?> raw = asObject(label, "label");
                LabelStyle style = new LabelStyle();
                Object width = raw.get("width");
                if (width != null) {
                    if (!(width instanceof Number)) throw issue("expected a number", "label", "width");
                    style.width = ((Number) width).intValue();
                }
                Object margin = raw.get("margin");
                if (margin != null) {
                    if (!(margin instanceof Number)) throw issue("expected a number", "label", "margin");
                    style.margin = ((Number) margin).intValue();
                }
                Object align = raw.get("align");
                if (align != null) {
                    if (!"left".equals(align) && !"right".equals(align)) throw issue("expected 'left' or 'right'", "label", "align");
                    style.align = align.toString();
                }
                config.label = style;
            }
            return config;
        }

        static Map<?, ?> asObject(Object value, Object path) throws Errors.ValidationError {
            if (value == null) return Collections.emptyMap();
            if (!(value instanceof Map)) throw issue("expected an object", path);
            return (Map<?, ?>) value;
        }
    }

    /** 名称标签布局（{@code LabelStyle}）。 */
    public static class LabelStyle {
        /** 名称的最小补齐宽度。 */
        public int width;
        /** 类型前缀、名称、正文之间的空格数，默认 1。 */
        public int margin = 1;
        /** 名称在 {@code width} 内的对齐。 */
        public String align = "left";
    }

    /** 颜色深度；{@code 0} 关闭。 */
    protected int colors;
    /** 每行最大长度；{@code 0} 表示未指定（用默认 10240）。 */
    protected int maxLength;
    /** 各 logger 的级别阈值。 */
    protected Map<String, Integer> levels;
    /** 是否追加与上一条的间隔。 */
    protected boolean showDiff;
    /** 时间戳模板；空串表示不带时间戳。 */
    protected String showTime;
    /** 名称标签布局；{@code null} 表示默认。 */
    protected LabelStyle label;
    /** 上一条消息的时间戳。 */
    protected long timestamp;

    private final Map<Character, Formatter> formatters = new HashMap<>();

    public ConsoleExporter(Context ctx, Object config) throws Throwable {
        this(getDefaults(), config);
        ((LoggerApi) ctx.get("std:logger")).exporter(this);
    }

    private ConsoleExporter(Map<String, Object> defaults, Object config) throws Throwable {
        Options typed = Options.of(config);
        this.colors = typed.colors != null ? typed.colors : integer(defaults.get("colors"), 0);
        this.maxLength = typed.maxLength != null ? typed.maxLength : 0;
        this.levels = typed.levels;
        this.showDiff = typed.showDiff;
        this.showTime = typed.showTime;
        this.label = typed.label;
        this.timestamp = System.currentTimeMillis();
        this.formatters.put('o', InspectFormatter.INSTANCE);
        this.formatters.put('O', InspectFormatter.INSTANCE);
    }

    /** 默认选项：按终端环境探测颜色，时间戳模板 {@code yyyy-MM-dd hh:mm:ss }，不带间隔。 */
    protected static Map<String, Object> getDefaults() {
        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put("colors", detectColors());
        defaults.put("showTime", "yyyy-MM-dd hh:mm:ss ");
        defaults.put("showDiff", false);
        return defaults;
    }

    /**
     * 探测标准输出支持的颜色深度：设置了 {@code NO_COLOR} 或 {@code TERM=dumb} 时为 0；
     * {@code TERM} 含 {@code 256color} 或 {@code COLORTERM} 非空时为 3；交互式终端为 1；否则 0。
     */
    protected static int detectColors() {
        if (System.getenv("NO_COLOR") != null) return 0;
        String term = System.getenv("TERM");
        if (term == null || "dumb".equals(term)) return System.console() != null ? 1 : 0;
        if (term.contains("256color") || System.getenv("COLORTERM") != null) return 3;
        return 1;
    }

    private static int integer(Object value, int fallback) {
        return value instanceof Number ? ((Number) value).intValue() : fallback;
    }

    /** 基于对象检查的 {@code o} / {@code O} 格式化器（{@code node:util} 的 {@code inspect}）。 */
    public static class InspectFormatter implements Formatter {
        static final InspectFormatter INSTANCE = new InspectFormatter();

        @Override
        public Object format(Object value, Exporter exporter, Message message) {
            return Inspect.inspect(value, exporter.colors() != null && exporter.colors() != 0);
        }
    }

    // ---- Exporter ----

    @Override
    public Integer colors() {
        return colors;
    }

    @Override
    public Integer maxLength() {
        return maxLength == 0 ? null : maxLength;
    }

    @Override
    public Map<String, Integer> levels() {
        return levels;
    }

    @Override
    public Map<Character, Formatter> formatters() {
        return formatters;
    }

    /** 设置名称标签布局；{@code null} 恢复默认。 */
    public void setLabel(LabelStyle label) {
        this.label = label;
    }

    /** 当前名称标签布局。 */
    public LabelStyle label() {
        return label;
    }

    @Override
    public Object export(Message message) {
        System.out.println(render(message));
        return null;
    }

    /** 把一条日志格式化成单行（多行正文按前缀宽度缩进）的输出字符串。 */
    public String render(Message message) {
        String prefix = "[" + Character.toUpperCase(message.type.charAt(0)) + "]";
        String space = repeat(' ', label != null ? label.margin : 1);
        int indent = 3 + space.length();
        StringBuilder output = new StringBuilder();
        if (showTime != null && !showTime.isEmpty()) {
            indent += showTime.length();
            output.append(Logger.color(this, 8, Time.template(showTime, new java.util.Date(message.ts))));
        }
        int code = Logger.code(message.name, colors);
        String colored = Logger.color(this, code, message.name, ";1");
        int padLength = (label != null ? label.width : 0) + colored.length() - message.name.length();
        if (label != null && "right".equals(label.align)) {
            output.append(padStart(colored, padLength)).append(space).append(prefix).append(space);
            indent += label.width + space.length();
        } else {
            output.append(prefix).append(space).append(padEnd(colored, padLength)).append(space);
        }
        output.append(Logger.format(this, message).replace("\n", "\n" + repeat(' ', indent)));
        if (showDiff && timestamp != 0) {
            long diff = message.ts - timestamp;
            output.append(Logger.color(this, code, " +" + Time.format(diff)));
        }
        timestamp = message.ts;
        return output.toString();
    }

    static String repeat(char ch, int count) {
        char[] out = new char[Math.max(0, count)];
        java.util.Arrays.fill(out, ch);
        return new String(out);
    }

    static String padStart(String text, int length) {
        return text.length() >= length ? text : repeat(' ', length - text.length()) + text;
    }

    static String padEnd(String text, int length) {
        return text.length() >= length ? text : text + repeat(' ', length - text.length());
    }

}
