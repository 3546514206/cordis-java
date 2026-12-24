package cordis.logger;

import cordis.core.AsyncDisposable;
import cordis.core.Context;
import cordis.core.Disposable;
import cordis.core.Fiber;
import cordis.core.Service;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * 以 {@code std:logger} 提供的日志服务（{@code packages/logger/src/index.ts} 的 {@code LoggerService}）。
 *
 * <ul>
 *   <li>可调用：以给定名称（默认取拦截名或连字符化的 fiber 名）创建 {@link Logger}；</li>
 *   <li>直接暴露 {@code error} / {@code warn} / {@code info} / {@code debug}，名称取自调用方 fiber；</li>
 *   <li>记录组件注册表为同一隔离域内的 fiber 上报的错误。</li>
 * </ul>
 */
public class LoggerService extends Service implements LoggerApi {
    public static final String NAME = "std:logger";

    /** 拦截元数据：{@code name} 覆盖默认 logger 名，{@code level} 为默认阈值。 */
    public static final class Intercept {
        public String name;
        public Integer level;

        public Intercept() {}

        public Intercept(String name, Integer level) {
            this.name = name;
            this.level = level;
        }
    }

    /** 每个导出端的投递状态：最近一次成功投递与最近一次上报的序号。 */
    static final class State {
        int success;
        Integer reported;
    }

    private int bufferSize = 1000;
    private final List<Message> buffer = new ArrayList<>();

    int _snMessage = 0;
    private int _snExporter = 0;
    final Map<Exporter, State> _states = Collections.synchronizedMap(new WeakHashMap<>());
    final Map<Integer, Exporter> exporters = new HashMap<>();

    public LoggerService(Context ctx) {
        this(ctx, null);
    }

    /** 类组件构造器：{@code ctx.use(LoggerService.class)}。 */
    public LoggerService(Context ctx, Object config) {
        super(ctx, NAME);

        exporter(new Exporter() {
            @Override
            public Integer colors() {
                return 3;
            }

            @Override
            public Object export(Message message) {
                buffer.add(message);
                // for better performance
                int overflow = buffer.size() - bufferSize;
                if (overflow == 1) {
                    buffer.remove(0);
                } else if (overflow > 1) {
                    buffer.subList(0, overflow).clear();
                }
                return null;
            }
        });

        ctx.components().on(ctx, "error", args -> {
            Fiber<?> fiber = (Fiber<?>) args[0];
            Object error = args[1];
            if (!accepts(fiber.ctx)) return null;
            Object logger = fiber.ctx.get(NAME);
            if (logger instanceof LoggerApi) ((LoggerApi) logger).error(error);
            return null;
        });
    }

    /** 注册一个日志导出端，卸载时移除。@return 用于移除该导出端的清理器。 */
    public AsyncDisposable exporter(Exporter exporter) {
        return ctx().effect(() -> {
            final int id = ++_snExporter;
            exporters.put(id, exporter);
            return (Disposable) () -> {
                exporters.remove(id);
                return null;
            };
        }, "logger.exporter()");
    }

    /** 缓冲区容量（仅保存最近 {@code bufferSize} 条消息）。 */
    public int bufferSize() {
        return bufferSize;
    }

    public void setBufferSize(int bufferSize) {
        this.bufferSize = bufferSize;
    }

    /** 当前缓冲的消息快照。 */
    public List<Message> buffer() {
        return Collections.unmodifiableList(new ArrayList<>(buffer));
    }

    /** 创建一个 {@link Logger}：{@code name} 缺省时依次取拦截名、连字符化的调用方 fiber 名。 */
    @Override
    public Logger call(Object... args) throws Throwable {
        String name = args.length > 0 && args[0] != null ? (String) args[0] : null;
        Intercept config = resolve();
        Context caller = caller();
        Fiber<?> fiber = (caller != null ? caller : ctx()).fiber();
        if (name == null && config.name != null) name = config.name;
        if (name == null) name = hyphenate(fiber.name());
        Logger logger = new Logger(name, config.level, null, this);
        Map<String, Object> meta = new HashMap<>();
        meta.put("fiber", new WeakReference<>(fiber));
        logger.meta = meta;
        return logger;
    }

    /** 获取 {@code Logger}（非可调用场景下的显式入口）。 */
    public Logger get(String name) throws Throwable {
        return call(name);
    }

    /** 当前调用方生效的拦截配置。 */
    @SuppressWarnings("unchecked")
    Intercept resolve() {
        Object config = resolveIntercept();
        Intercept intercept = new Intercept();
        if (config instanceof Intercept) {
            Intercept other = (Intercept) config;
            intercept.name = other.name;
            intercept.level = other.level;
        } else if (config instanceof Map) {
            Map<String, Object> map = (Map<String, Object>) config;
            intercept.name = (String) map.get("name");
            Object level = map.get("level");
            intercept.level = level instanceof Number ? ((Number) level).intValue() : null;
        }
        return intercept;
    }

    /** cosmokit 的 {@code hyphenate}：把驼峰写法转成连字符小写。 */
    static String hyphenate(String text) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.isUpperCase(ch)) {
                if (i > 0 && isWord(text.charAt(i - 1))) out.append('-');
                out.append(Character.toLowerCase(ch));
            } else {
                out.append(Character.toLowerCase(ch));
            }
        }
        return out.toString();
    }

    private static boolean isWord(char ch) {
        return Character.isLetterOrDigit(ch) || ch == '_';
    }

    private Logger current() throws Throwable {
        return call();
    }

    public void error(Object... args) throws Throwable {
        current().error(args);
    }

    public void warn(Object... args) throws Throwable {
        current().warn(args);
    }

    public void info(Object... args) throws Throwable {
        current().info(args);
    }

    public void debug(Object... args) throws Throwable {
        current().debug(args);
    }
}
