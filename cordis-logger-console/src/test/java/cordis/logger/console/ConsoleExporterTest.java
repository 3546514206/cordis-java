package cordis.logger.console;

import cordis.core.Context;
import cordis.core.Errors;
import cordis.core.Fiber;
import cordis.logger.Formatter;
import cordis.logger.Logger;
import cordis.logger.LoggerService;
import cordis.logger.LoggerApi;
import cordis.logger.Message;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 对应 packages/logger-console/tests/index.spec.ts。 */
public class ConsoleExporterTest {
    Context ctx;
    ConsoleExporter exporter;
    StringBuilder data;

    static <T> T get(java.util.concurrent.CompletableFuture<T> future) {
        try {
            return future.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @BeforeEach
    void setUp() throws Throwable {
        ctx = new Context();
        get(ctx.use(cordis.core.Component.of(LoggerService.class)).settle());
        data = new StringBuilder();
        exporter = new CapturingExporter(ctx, map("colors", 0, "showDiff", true, "showTime", ""));
    }

    @AfterEach
    void tearDown() {
        get(ctx.dispose());
        ctx.loop.shutdown();
    }

    /** 把输出收集到 {@link #data} 而不是打印到控制台的导出端。 */
    class CapturingExporter extends ConsoleExporter {
        CapturingExporter(Context ctx, Object config) throws Throwable {
            super(ctx, config);
        }

        @Override
        public Object export(Message message) {
            data.append(render(message)).append('\n');
            return null;
        }
    }

    static Map<String, Object> map(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) out.put((String) pairs[i], pairs[i + 1]);
        return out;
    }

    @Test
    void formatError() throws Throwable {
        RuntimeException inner = new RuntimeException("message", null, false, false) {};
        Errors.AggregateError outer = new Errors.AggregateError(Collections.singletonList(inner), "outer");
        ((LoggerApi) ctx.get("std:logger")).call("test").error(outer);
        assertEquals("[E] test message +0ms\n", data.toString().replaceAll("\\+\\d+ms", "+0ms"));
    }

    @Test
    void formatObject() throws Throwable {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("foo", "bar");
        Message message = new Message(0, exporter.timestamp + 2, "test", "info", 3, Collections.singletonList(value));
        exporter.export(message);
        assertEquals("[I] test { foo: 'bar' } +2ms\n", data.toString());
    }

    @Test
    void customFormatter() throws Throwable {
        exporter.formatters().put('x', (value, target, message) -> "custom");
        exporter.export(new Message(0, exporter.timestamp + 1, "test", "info", 3, Collections.singletonList("%x%%x")));
        assertEquals("[I] test custom%x +1ms\n", data.toString());
    }

    @Test
    void logLevels() throws Throwable {
        Logger logger = ((LoggerApi) ctx.get("std:logger")).call("test");
        logger.debug("%C", "foo bar");
        assertEquals("", data.toString());

        logger.level = 3;
        logger.debug("%C", "foo bar");
        assertNotEquals("", data.toString());
    }

    @Test
    void labelStyle() throws Throwable {
        ConsoleExporter.LabelStyle style = new ConsoleExporter.LabelStyle();
        style.align = "right";
        style.width = 10;
        style.margin = 2;
        exporter.setLabel(style);
        ((LoggerApi) ctx.get("std:logger")).call("test").info("message\nmessage");
        assertEquals("      test  [I]  message\n" + "                 message +0ms\n", data.toString().replaceAll("\\+\\d+ms", "+0ms"));
    }

    // ---- 渲染细节 ----

    @Test
    void rendersTimestampPrefixAndIndentsContinuationLines() throws Throwable {
        exporter = new CapturingExporter(ctx, map("colors", 0, "showDiff", false, "showTime", "yyyy-MM-dd hh:mm:ss "));
        exporter.export(new Message(0, 0L, "app", "warn", 3, Collections.singletonList("a\nb")));
        // 1970-01-01 在 Asia/Shanghai 是 08:00
        String indent = ConsoleExporter.repeat(' ', 3 + 1 + "yyyy-MM-dd hh:mm:ss ".length());
        assertEquals("1970-01-01 08:00:00 [W] app a\n" + indent + "b\n", data.toString());
    }

    @Test
    void padsLoggerNamesToTheConfiguredWidth() throws Throwable {
        ConsoleExporter.LabelStyle style = new ConsoleExporter.LabelStyle();
        style.width = 6;
        exporter.setLabel(style);
        exporter.export(new Message(0, exporter.timestamp, "app", "info", 3, Collections.singletonList("x")));
        assertEquals("[I] app    x +0ms\n", data.toString());
    }

    @Test
    void appliesColorsWhenEnabled() throws Throwable {
        exporter = new CapturingExporter(ctx, map("colors", 3, "showDiff", false, "showTime", ""));
        exporter.export(new Message(0, exporter.timestamp, "test", "error", 3, Collections.singletonList("x")));
        int code = Logger.code("test", 3);
        assertEquals("[E] \u001b[3" + (code < 8 ? code : "8;5;" + code) + ";1m" + "test" + "\u001b[0m x\n", data.toString());
    }

    @Test
    void detectsColorsFromTheEnvironment() {
        int level = ConsoleExporter.detectColors();
        assertTrue(level == 0 || level == 1 || level == 3, "level=" + level);
    }

    @Test
    void registersItselfAsAComponentWithLoggerInjection() throws Throwable {
        Map<String, Object> config = map("colors", 0, "showTime", "", "showDiff", false);
        Fiber<ConsoleExporter> fiber = ctx.use(cordis.core.Component.of(ConsoleExporter.class), config);
        get(fiber.settle());
        ConsoleExporter instance = fiber.instance();
        assertNotNull(instance);
        assertEquals("logger-console", ConsoleExporter.name);

        java.io.PrintStream stdout = System.out;
        java.io.ByteArrayOutputStream captured = new java.io.ByteArrayOutputStream();
        System.setOut(new java.io.PrintStream(captured, true, "UTF-8"));
        try {
            ((LoggerApi) ctx.get("std:logger")).call("test").info("via component");
            sleep();
            assertEquals("[I] test via component\n", captured.toString("UTF-8"));
            // 撤销组件后它不再接收日志
            get(fiber.dispose());
            ((LoggerApi) ctx.get("std:logger")).call("test").info("after dispose");
            sleep();
            assertEquals("[I] test via component\n", captured.toString("UTF-8"));
        } finally {
            System.setOut(stdout);
        }
    }

    static void sleep() {
        try {
            Thread.sleep(20);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void validatesConfiguration() throws Throwable {
        Errors.ValidationError error = assertThrows(Errors.ValidationError.class,
                () -> ConsoleExporter.Options.of(map("label", map("align", "center"))));
        assertEquals("label.align", error.issues.get(0).path.get(0) + "." + error.issues.get(0).path.get(1));
        assertThrows(Errors.ValidationError.class, () -> ConsoleExporter.Options.of(map("maxLength", "10")));
        ConsoleExporter.Options parsed = ConsoleExporter.Options.of(map("colors", false, "levels", map("default", 2)));
        assertEquals(0, parsed.colors.intValue());
        assertEquals(2, parsed.levels.get("default").intValue());
        assertEquals("yyyy-MM-dd hh:mm:ss ", parsed.showTime);
    }

    @Test
    void inspectsJavaValuesLikeNode() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("n", 1.5);
        value.put("list", Arrays.asList("a", 1, true));
        value.put("self", value);
        value.put("nil", null);
        assertEquals("{ n: 1.5, list: [ 'a', 1, true ], self: [Circular], nil: null }", Inspect.inspect(value, false));
        assertEquals("[ 'it\\'s', '\\n' ]", Inspect.inspect(Arrays.asList("it's", "\n"), false));
        assertEquals("java.lang.IllegalStateException: boom", Inspect.inspect(new IllegalStateException("boom"), false).split("\n")[0]);
    }
}
