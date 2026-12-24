package cordis.logger;

import cordis.core.AsyncDisposable;
import cordis.core.Component;
import cordis.core.Context;
import cordis.core.Errors;
import cordis.core.Fiber;
import cordis.core.Initializable;
import cordis.core.Service;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/** 对应 packages/logger/tests/index.spec.ts。 */
public class LoggerTest {
    interface Body {
        void run(Context ctx) throws Throwable;
    }

    static <T> T get(CompletableFuture<T> future) {
        try {
            return future.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    static void sleep() {
        try {
            Thread.sleep(20);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    /** 捕获器：{@code captured} 收集所有消息。 */
    static class Capture {
        final Context ctx;
        final LoggerService service;
        final List<Message> captured = new ArrayList<>();

        Capture(Context root, boolean captureAll) {
            this.ctx = root;
            Fiber<LoggerService> fiber = root.use(Component.of(LoggerService.class));
            get(fiber.settle());
            this.service = fiber.instance();
            if (captureAll) {
                service.exporter(new Exporter() {
                    @Override public Map<String, Integer> levels() { return Capture.levels(3); }
                    @Override public Object export(Message message) { captured.add(message); return null; }
                });
            }
        }

        LoggerApi logger() {
            return (LoggerApi) ctx.get("std:logger");
        }

        List<String> names() {
            List<String> names = new ArrayList<>();
            for (Message m : captured) names.add(m.name);
            return names;
        }

        static Map<String, Integer> levels(int level) {
            Map<String, Integer> levels = new HashMap<>();
            levels.put("default", level);
            return levels;
        }
    }

    interface Harness {
        void run(Capture capture) throws Throwable;
    }

    static void withCapture(boolean captureAll, Harness body) {
        Context root = new Context();
        try {
            body.run(new Capture(root, captureAll));
        } catch (Throwable error) {
            throw new AssertionError(error);
        } finally {
            get(root.dispose());
            root.loop.shutdown();
        }
    }

    static void setup(Harness body) {
        withCapture(true, body);
    }

    // ---- 基础 ----

    @Test
    void keepsTheBoundedBufferInPlaceAndChronological() {
        withCapture(false, c -> {
            c.service.setBufferSize(2);
            List<Message> buffer = c.service.buffer();
            c.logger().info("one");
            c.logger().info("two");
            c.logger().info("three");
            assertEquals(Arrays.asList("two", "three"), firsts(c.service.buffer()));

            c.service.setBufferSize(1);
            c.logger().info("four");
            assertEquals(Collections.singletonList("four"), firsts(c.service.buffer()));

            c.service.setBufferSize(0);
            c.logger().info("five");
            assertEquals(Collections.emptyList(), c.service.buffer());
            assertNotNull(buffer);
        });
    }

    static List<Object> firsts(List<Message> messages) {
        List<Object> out = new ArrayList<>();
        for (Message m : messages) out.add(m.args.get(0));
        return out;
    }

    @Test
    void disposesTheExporterThatRegisteredTheDisposer() {
        withCapture(false, c -> {
            c.service.exporters.clear();
            List<Message> first = new ArrayList<>();
            List<Message> second = new ArrayList<>();
            AsyncDisposable disposeFirst = c.service.exporter(message -> {
                first.add(message);
                return null;
            });
            AsyncDisposable disposeSecond = c.service.exporter(message -> {
                second.add(message);
                return null;
            });

            get(disposeFirst.disposeAsync());
            c.logger().info("test");
            assertEquals(Collections.emptyList(), first);
            assertEquals(1, second.size());

            get(disposeSecond.disposeAsync());
            c.logger().info("test");
            assertEquals(1, second.size());
        });
    }

    @Test
    void usesFiberNameWhenCalledFromOutsideAnyService() {
        setup(c -> {
            c.logger().debug("hello");
            assertEquals(Collections.singletonList("root"), c.names());
        });
    }

    @Test
    void honoursExplicitNameArgument() {
        setup(c -> {
            c.logger().get("custom").debug("hello");
            assertEquals(Collections.singletonList("custom"), c.names());
        });
    }

    @Test
    void honoursInterceptName() {
        setup(c -> {
            Context intercepted = c.ctx.intercept("std:logger", nameConfig("intercepted"));
            ((LoggerApi) intercepted.get("std:logger")).debug("hello");
            assertEquals(Collections.singletonList("intercepted"), c.names());
        });
    }

    static Map<String, Object> nameConfig(String name) {
        Map<String, Object> config = new HashMap<>();
        config.put("name", name);
        return config;
    }

    // ---- 从服务方法内调用 ----

    public interface Foo {
        void action() throws Throwable;
    }

    public interface Bar {
        void action() throws Throwable;
    }

    public static class FooService extends Service implements Foo {
        public static String name = "foo:driver";

        public FooService(Context ctx, Object config) {
            super(ctx, "foo");
        }

        @Override
        public void action() throws Throwable {
            ((LoggerApi) ctx().get("std:logger")).debug("from action");
        }
    }

    @Test
    void usesServiceNameWhenCalledFromInsideAServiceMethod() {
        setup(c -> {
            get(c.ctx.use(Component.of(FooService.class)).settle());
            ((Foo) c.ctx.get("foo")).action();
            sleep();
            assertTrue(c.names().contains("foo:driver"), c.names().toString());
            assertFalse(c.names().contains("root"), c.names().toString());
        });
    }

    @Test
    void stillLetsOuterCallerInterceptOverrideTheServiceDerivedName() {
        setup(c -> {
            get(c.ctx.use(Component.of(FooService.class)).settle());
            Context intercepted = c.ctx.intercept("std:logger", nameConfig("caller-override"));
            ((Foo) intercepted.get("foo")).action();
            sleep();
            assertTrue(c.names().contains("caller-override"), c.names().toString());
            assertFalse(c.names().contains("foo:driver"), c.names().toString());
        });
    }

    public static class BarService extends Service implements Bar {
        public static String name = "bar:driver";

        public BarService(Context ctx, Object config) {
            super(ctx, "bar");
        }

        @Override
        public void action() throws Throwable {
            ((LoggerApi) ctx().get("std:logger")).debug("from bar");
        }
    }

    public static class NestedFooService extends Service implements Foo {
        public static String name = "foo:driver";
        public static List<String> inject = Collections.singletonList("bar");

        public NestedFooService(Context ctx, Object config) {
            super(ctx, "foo");
        }

        @Override
        public void action() throws Throwable {
            ((Bar) ctx().get("bar")).action();
            ((LoggerApi) ctx().get("std:logger")).debug("from foo");
        }
    }

    @Test
    void usesTheInnermostServiceNameAndRestoresTheOuterService() {
        setup(c -> {
            get(c.ctx.use(Component.of(BarService.class)).settle());
            get(c.ctx.use(Component.of(NestedFooService.class)).settle());
            get(c.ctx.inject(Collections.singletonList("foo"), ctx -> {
                ((Foo) ctx.get("foo")).action();
                return null;
            }).settle());

            List<List<Object>> actual = new ArrayList<>();
            for (Message m : c.captured) actual.add(Arrays.asList(m.name, m.args.get(0)));
            List<List<Object>> expected = new ArrayList<>();
            expected.add(Arrays.asList("bar:driver", "from bar"));
            expected.add(Arrays.asList("foo:driver", "from foo"));
            assertEquals(expected, actual);
        });
    }

    public static class InitFooService extends Service implements Initializable {
        public static String name = "foo:driver";
        final Context own;

        public InitFooService(Context ctx, Object config) {
            super(ctx, "foo");
            this.own = ctx;
        }

        @Override
        public Object init() throws Throwable {
            ((LoggerApi) own.get("std:logger")).debug("from init");
            return null;
        }
    }

    @Test
    void usesServiceNameWhenCalledFromInsideServiceInit() {
        setup(c -> {
            get(c.ctx.use(Component.of(InitFooService.class)).settle());
            assertTrue(c.names().contains("foo:driver"), c.names().toString());
        });
    }

    @Test
    void logsTheErrorsThatTheComponentRegistryReportsInItsIsolationRealm() {
        setup(c -> {
            Context isolated = c.ctx.isolate("std:logger");
            Fiber<LoggerService> isolatedFiber = isolated.use(Component.of(LoggerService.class));
            get(isolatedFiber.settle());
            List<Message> others = new ArrayList<>();
            isolatedFiber.instance().exporter(new Exporter() {
                @Override public Map<String, Integer> levels() { return Capture.levels(3); }
                @Override public Object export(Message message) { others.add(message); return null; }
            });

            RuntimeException error = new RuntimeException("cleanup");
            Fiber<?> fiber = c.ctx.use(Component.of(ctx -> {
                ctx.effect(() -> (cordis.core.Disposable) () -> {
                    throw error;
                });
                return null;
            }).named("fooBar"));
            get(fiber.settle());
            get(fiber.dispose());
            List<Message> messages = new ArrayList<>();
            for (Message m : c.captured) if ("error".equals(m.type)) messages.add(m);
            assertEquals(1, messages.size(), c.captured.toString());
            assertEquals("foo-bar", messages.get(0).name);
            assertSame(error, messages.get(0).args.get(0));
            assertSame(fiber, messages.get(0).fiber.get());
            for (Message m : others) assertNotEquals("error", m.type);
        });
    }

    // ---- 错误展开 ----

    static List<Object> args0(List<Message> messages) {
        List<Object> out = new ArrayList<>();
        for (Message m : messages) out.add(m.args.get(0));
        return out;
    }

    @Test
    void ignoresAnAggregateErrorWhoseErrorsArrayIsEmpty() {
        setup(c -> {
            c.logger().warn(new Errors.AggregateError(Collections.emptyList(), "empty aggregate"));
            assertEquals(0, c.captured.size());
        });
    }

    @Test
    void flattensAnAggregateErrorIntoItsMembers() {
        setup(c -> {
            RuntimeException inner = new RuntimeException("inner");
            Errors.AggregateError outer = new Errors.AggregateError(Collections.singletonList(inner), "outer");
            c.logger().warn(outer);
            assertEquals(1, c.captured.size());
            assertSame(inner, c.captured.get(0).args.get(0));
        });
    }

    @Test
    void doesNotFlattenAPlainErrorCarryingErrorsOrSuppressedFields() {
        setup(c -> {
            // Java 里普通异常没有 errors / suppressed 字段，等价于带同名普通字段的异常
            RuntimeException withErrors = new RuntimeException("plain1");
            RuntimeException withSuppressed = new RuntimeException("plain2");
            c.logger().warn(withErrors);
            c.logger().warn(withSuppressed);
            assertEquals(Arrays.asList(withErrors, withSuppressed), args0(c.captured));
        });
    }

    @Test
    void flattensASuppressedErrorChainInOccurrenceOrder() {
        setup(c -> {
            RuntimeException e1 = new RuntimeException("first");
            RuntimeException e2 = new RuntimeException("second");
            RuntimeException e3 = new RuntimeException("third");
            c.logger().warn(new Errors.SuppressedError(e3, new Errors.SuppressedError(e2, e1, null), null));
            assertEquals(Arrays.asList(e1, e2, e3), args0(c.captured));
        });
    }

    @Test
    void logsEveryErrorOfACyclicSuppressedErrorOnce() {
        setup(c -> {
            RuntimeException a = new RuntimeException("a");
            Errors.SuppressedError err = new Errors.SuppressedError(a, null, null);
            err.suppressed = err;
            c.logger().warn(err);
            assertEquals(Collections.singletonList(a), args0(c.captured));
        });
    }

    static class BrokenCauseError extends RuntimeException {
        BrokenCauseError(String message) {
            super(message);
        }

        @Override
        public synchronized Throwable getCause() {
            throw new RuntimeException("broken cause");
        }
    }

    @Test
    void logsEveryErrorOfACyclicCauseChainOnce() {
        setup(c -> {
            RuntimeException a = new RuntimeException("a");
            RuntimeException b = new RuntimeException("b", a);
            a.initCause(b);
            c.logger().warn(a);
            assertEquals(Arrays.asList(b, a), args0(c.captured));
        });
    }

    @Test
    void expandsTheOtherErrorsWhenOneCannotBeInspected() {
        setup(c -> {
            BrokenCauseError broken = new BrokenCauseError("broken");
            RuntimeException outer = new RuntimeException("outer", broken);
            RuntimeException sibling = new RuntimeException("sibling");
            c.logger().warn(new Errors.AggregateError(Arrays.asList(outer, sibling), null));
            // 无法检查的错误按原样记录，其余照常展开
            assertEquals(Arrays.asList(broken, outer, sibling), args0(c.captured));
        });
    }

    static class Opaque {
        @Override
        public String toString() {
            return "opaque";
        }
    }

    @Test
    void logsASingleValueThatCannotBeInspectedAsItself() {
        setup(c -> {
            Opaque proxy = new Opaque();
            c.logger().error(proxy);
            assertEquals(Collections.singletonList(proxy), args0(c.captured));
        });
    }

    @Test
    void logsACauseSharedByAggregatedErrorsOnce() {
        setup(c -> {
            RuntimeException cause = new RuntimeException("cause");
            RuntimeException x = new RuntimeException("x", cause);
            RuntimeException y = new RuntimeException("y", cause);
            c.logger().warn(new Errors.AggregateError(Arrays.asList(x, y), null));
            assertEquals(Arrays.asList(cause, x, y), args0(c.captured));
        });
    }

    // ---- 导出失败 ----

    static boolean isReport(Message message) {
        return "logger".equals(message.name);
    }

    static List<Message> failing(Capture c, Predicate<Message> shouldFail) {
        List<Message> received = new ArrayList<>();
        c.service.exporter(new Exporter() {
            @Override public Map<String, Integer> levels() { return Capture.levels(3); }
            @Override public Object export(Message message) {
                if (shouldFail.test(message)) throw new RuntimeException("cannot export " + message.args.get(0));
                received.add(message);
                return null;
            }
        });
        return received;
    }

    @Test
    void reportsAFailureToEveryExporterAfterTheMessage() {
        withCapture(false, c -> {
            List<Message> received = failing(c, message -> "bad".equals(message.args.get(0)));
            List<Message> captured = new ArrayList<>();
            c.service.exporter(new Exporter() {
                @Override public Map<String, Integer> levels() { return Capture.levels(3); }
                @Override public Object export(Message message) { captured.add(message); return null; }
            });

            c.logger().info("bad");
            List<List<String>> actual = new ArrayList<>();
            for (Message m : captured) actual.add(Arrays.asList(m.name, m.type, String.valueOf(m.args.get(0))));
            List<List<String>> expected = new ArrayList<>();
            expected.add(Arrays.asList("root", "info", "bad"));
            expected.add(Arrays.asList("logger", "error", "java.lang.RuntimeException: cannot export bad"));
            assertEquals(expected, actual);
            assertEquals(Collections.singletonList("java.lang.RuntimeException: cannot export bad"),
                    strings(received));
        });
    }

    static List<String> strings(List<Message> messages) {
        List<String> out = new ArrayList<>();
        for (Message m : messages) out.add(String.valueOf(m.args.get(0)));
        return out;
    }

    @Test
    void reportsAPersistentFailureOnceUntilTheExporterDeliversAMessage() {
        withCapture(false, c -> {
            boolean[] broken = {true};
            // 该导出端无法投递普通消息，但能投递上报
            failing(c, message -> broken[0] && !isReport(message));
            List<Message> captured = new ArrayList<>();
            c.service.exporter(new Exporter() {
                @Override public Map<String, Integer> levels() { return Capture.levels(3); }
                @Override public Object export(Message message) { captured.add(message); return null; }
            });

            c.logger().info("one");
            c.logger().info("two");
            assertEquals(1, reports(captured));

            broken[0] = false;
            c.logger().info("three");
            broken[0] = true;
            c.logger().info("four");
            assertEquals(2, reports(captured));
        });
    }

    static int reports(List<Message> messages) {
        int count = 0;
        for (Message m : messages) if (isReport(m)) count++;
        return count;
    }

    @Test
    void ordersFailuresByMessageRatherThanBySettlement() {
        withCapture(false, c -> {
            // 投递成功的导出异步结算，失败的导出同步抛出
            c.service.exporter(new Exporter() {
                @Override public Map<String, Integer> levels() { return Capture.levels(3); }
                @Override public Object export(Message message) {
                    if (!"good".equals(message.args.get(0))) throw new RuntimeException("cannot export " + message.args.get(0));
                    return CompletableFuture.completedFuture(null);
                }
            });
            List<Message> captured = new ArrayList<>();
            c.service.exporter(new Exporter() {
                @Override public Map<String, Integer> levels() { return Capture.levels(3); }
                @Override public Object export(Message message) { captured.add(message); return null; }
            });

            c.logger().info("good");
            c.logger().info("bad");
            sleep();
            c.logger().info("worse");
            List<String> actual = new ArrayList<>();
            for (Message m : captured) if (isReport(m)) actual.add(String.valueOf(m.args.get(0)));
            assertEquals(Collections.singletonList("java.lang.RuntimeException: cannot export bad"), actual);
        });
    }

    @Test
    void reportsFailuresThatSettleAfterALaterDeliveryOnce() {
        withCapture(false, c -> {
            List<CompletableFuture<Object>> pending = new ArrayList<>();
            c.service.exporter(new Exporter() {
                @Override public Map<String, Integer> levels() { return Capture.levels(3); }
                @Override public Object export(Message message) {
                    if ("delivered".equals(message.args.get(0))) return null;
                    CompletableFuture<Object> task = new CompletableFuture<>();
                    pending.add(task);
                    return task;
                }
            });
            List<Message> captured = new ArrayList<>();
            c.service.exporter(new Exporter() {
                @Override public Map<String, Integer> levels() { return Capture.levels(3); }
                @Override public Object export(Message message) { captured.add(message); return null; }
            });

            for (int i = 0; i < 10; i++) c.logger().info("pending");
            c.logger().info("delivered");
            for (CompletableFuture<Object> task : new ArrayList<>(pending)) task.completeExceptionally(new RuntimeException("late"));
            sleep();
            assertEquals(1, reports(captured));
        });
    }

    @Test
    void reportsEachRunOfFailuresOnceWhenTheySettleOutOfOrder() {
        withCapture(false, c -> {
            Map<String, CompletableFuture<Object>> pending = new HashMap<>();
            c.service.exporter(new Exporter() {
                @Override public Map<String, Integer> levels() { return Capture.levels(3); }
                @Override public Object export(Message message) {
                    String label = (String) message.args.get(0);
                    if ("s".equals(label)) return null;
                    CompletableFuture<Object> task = new CompletableFuture<>();
                    pending.put(label, task);
                    return task;
                }
            });
            List<Message> captured = new ArrayList<>();
            c.service.exporter(new Exporter() {
                @Override public Map<String, Integer> levels() { return Capture.levels(3); }
                @Override public Object export(Message message) { captured.add(message); return null; }
            });

            // 两段失败 a-b 与 c-d，中间隔了一次成功投递
            for (String label : Arrays.asList("a", "b", "s", "c", "d")) c.logger().info(label);
            for (String label : Arrays.asList("a", "c", "b", "d")) pending.get(label).completeExceptionally(new RuntimeException(label));
            sleep();
            assertEquals(2, reports(captured));
        });
    }

    @Test
    void reportsAnAsynchronousFailure() {
        withCapture(false, c -> {
            c.service.exporter(new Exporter() {
                @Override public Map<String, Integer> levels() { return Capture.levels(3); }
                @Override public Object export(Message message) {
                    return CompletableFuture.supplyAsync(() -> {
                        throw new RuntimeException("cannot export " + message.args.get(0));
                    });
                }
            });
            List<Message> captured = new ArrayList<>();
            c.service.exporter(new Exporter() {
                @Override public Map<String, Integer> levels() { return Capture.levels(3); }
                @Override public Object export(Message message) { captured.add(message); return null; }
            });

            c.logger().info("one");
            c.logger().info("two");
            sleep();
            List<String> actual = new ArrayList<>();
            for (Message m : captured) if (isReport(m)) actual.add(String.valueOf(m.args.get(0)));
            assertEquals(Collections.singletonList("java.lang.RuntimeException: cannot export one"), actual);
        });
    }

    @Test
    void isolatesAnExporterWhoseLevelsCannotBeRead() {
        withCapture(false, c -> {
            c.service.exporter(new Exporter() {
                @Override public Map<String, Integer> levels() { throw new RuntimeException("broken levels"); }
                @Override public Object export(Message message) { return null; }
            });
            List<Message> captured = new ArrayList<>();
            c.service.exporter(new Exporter() {
                @Override public Map<String, Integer> levels() { return Capture.levels(3); }
                @Override public Object export(Message message) { captured.add(message); return null; }
            });

            c.logger().info("message");
            assertEquals(Arrays.asList("message", "java.lang.RuntimeException: broken levels"), strings(captured));
        });
    }

    // ---- 格式化 ----

    static final Exporter PLAIN = message -> null;

    static String format(Object... args) {
        return Logger.format(PLAIN, Message.of(args));
    }

    static String format(Exporter exporter, Object... args) {
        return Logger.format(exporter, Message.of(args));
    }

    @Test
    void serializesCircularReferencesAndBigints() {
        Map<String, Object> value = new java.util.LinkedHashMap<>();
        Map<String, Object> shared = new java.util.LinkedHashMap<>();
        shared.put("a", 1);
        value.put("id", 9007199254740993L);
        value.put("shared", shared);
        value.put("self", value);
        value.put("other", shared);
        assertEquals("{\"id\":\"9007199254740993n\",\"shared\":{\"a\":1},\"self\":\"[Circular]\",\"other\":{\"a\":1}}", format("%o", value));
    }

    @Test
    void doesNotThrowOnUnformattableValues() {
        Object broken = new Object() {
            @Override
            public String toString() {
                throw new RuntimeException("broken");
            }
        };
        // Java 的字符串化即 toString；toString 抛错的对象既不能序列化也不能转字符串
        assertEquals("{}", format("%o", broken));
        Map<String, Object> brokenMap = new HashMap<String, Object>() {
            @Override
            public java.util.Set<Map.Entry<String, Object>> entrySet() {
                throw new RuntimeException("broken");
            }

            @Override
            public String toString() {
                throw new RuntimeException("broken");
            }
        };
        assertEquals("[unformattable]", format("%o", brokenMap));
        Object plain = new Object();
        assertEquals("value {} {}", format("value", broken, plain));
    }

    @Test
    void doesNotRevealAValueWhoseCustomFormatterThrows() {
        Formatter broken = (value, exporter, message) -> {
            throw new RuntimeException("broken");
        };
        Map<Character, Formatter> formatters = new HashMap<>();
        formatters.put('x', broken);
        formatters.put('o', broken);
        Exporter exporter = new Exporter() {
            @Override public Map<Character, Formatter> formatters() { return formatters; }
            @Override public Object export(Message message) { return null; }
        };
        assertEquals("secret=[unformattable]", format(exporter, "secret=%x", "value"));
        assertEquals("secret [unformattable]", format(exporter, "secret", Collections.singletonMap("value", 1)));
    }
}
