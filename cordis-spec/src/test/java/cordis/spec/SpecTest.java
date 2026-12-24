package cordis.spec;

import cordis.core.Component;
import cordis.core.Context;
import cordis.core.Errors;
import cordis.core.Fiber;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class SpecTest {
    /** 记录当前 config 的类组件，实例即 fiber 的值。 */
    public static final class Counter implements Component {
        public final Map<String, Object> state = new HashMap<>();

        public Counter(Context ctx, Object config) {
            state.put("value", config);
            ctx.fiber().on("update", args -> {
                state.put("value", args[1]);
                return null;
            });
        }

        @Override
        public Object apply(Context ctx, Object config) {
            return (cordis.core.Disposable) () -> null;
        }
    }

    /** 最小宿主：记录报告与提交。 */
    static final class Recorder implements SpecHost {
        final Context ctx = new Context();
        final List<String> reports = new ArrayList<>();
        final List<Map<String, Object>> commits = new ArrayList<>();

        @Override
        public Context ctx() {
            return ctx;
        }

        @Override
        public void report(String type, Fiber<?> fiber, Spec spec) {
            reports.add(type);
        }

        @Override
        public void commit(Spec spec, Map<String, Object> patch) {
            commits.add(patch);
        }
    }

    static Context hostContext(Recorder host) {
        return host.ctx.extend(Collections.singletonMap(Spec.hostKey, host));
    }

    static Fiber<Spec> create(Context ctx, Map<String, Object> config) {
        Component component = new Component() {
            @Override
            public boolean isConstructor() {
                return true;
            }

            @Override
            public Object create(Context c, Object cfg) {
                return new Spec(c, (Spec.SpecConfig) cfg);
            }

            @Override
            public Object apply(Context c, Object cfg) {
                return null;
            }
        };
        return ctx.use(component, new HashMap<>(config), Spec.options());
    }

    static Spec spec(Fiber<?> fiber) throws Exception {
        Fiber.Snapshot snapshot = fiber.settle().get(5, TimeUnit.SECONDS);
        assertEquals(Fiber.State.ACTIVE, snapshot.state, () -> String.valueOf(snapshot.reason));
        return (Spec) fiber.ctx.property(Spec.key);
    }

    static void assertState(Fiber.State expected, Fiber.Snapshot snapshot) {
        assertEquals(expected, snapshot.state, () -> "reason=" + String.valueOf(snapshot.reason));
    }

    static void await(CompletableFuture<?> future) {
        try {
            future.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    static Map<String, Object> config(Object... kv) {
        return Expression.map(kv);
    }

    @Test
    void resolvesComponentThroughImporter() throws Exception {
        Recorder host = new Recorder();
        Import.setImporter((name, baseUrl) -> CompletableFuture.completedFuture(Counter.class));
        Context ctx = hostContext(host);
        Fiber<Spec> fiber = create(ctx, config("name", "./counter", "config", 1));
        Spec spec = spec(fiber);
        assertEquals("./counter", spec.config.name());
        Fiber.Snapshot snapshot = spec.settle().get(5, TimeUnit.SECONDS);
        assertState(Fiber.State.ACTIVE, snapshot);
        assertEquals(1, ((Counter) snapshot.value).state.get("value"));
        assertEquals(Arrays.asList("apply"), host.reports);

        // 更新声明：config 变化通过 spec fiber 转发给内部 fiber
        await(spec.update(spec.config.with(config("config", 2))));
        snapshot = spec.settle().get(5, TimeUnit.SECONDS);
        assertState(Fiber.State.ACTIVE, snapshot);
        assertEquals(2, ((Counter) snapshot.value).state.get("value"));
        // 由声明驱动的更新不经过宿主 commit
        assertTrue(host.commits.isEmpty());
        assertTrue(host.reports.contains("reload"));

        // 字面量 disabled 停止内部 fiber
        await(spec.update(spec.config.with(config("disabled", true))));
        // 没有内部 fiber 且无进行中的工作时快照为 null
        assertNull(spec.settle().get(5, TimeUnit.SECONDS));
        assertNull(spec.state());
        assertTrue(host.reports.contains("unload"));

        fiber.dispose();
        await(fiber.settle().thenApply(v -> null));
        assertThrows(Errors.FiberError.class, () -> spec.evaluate("1"));
    }

    @Test
    void reportsMissingModule() throws Exception {
        Recorder host = new Recorder();
        Import.setImporter((name, baseUrl) -> {
            CompletableFuture<Object> failed = new CompletableFuture<>();
            failed.completeExceptionally(new Import.ModuleNotFoundError(name, "Cannot find module '" + name + "'"));
            return failed;
        });
        Fiber<Spec> fiber = create(hostContext(host), config("name", "./missing"));
        Fiber.Snapshot snapshot = spec(fiber).settle().get(5, TimeUnit.SECONDS);
        assertState(Fiber.State.FAILED, snapshot);
        assertTrue(snapshot.reason instanceof Import.ModuleNotFoundError);
        assertTrue(snapshot.reason.getMessage().contains("./missing"));
    }

    @Test
    void waitsForInjectedServices() throws Exception {
        Recorder host = new Recorder();
        Import.setImporter((name, baseUrl) -> CompletableFuture.completedFuture(Counter.class));
        Map<String, Object> inject = new HashMap<>();
        inject.put("svc:number", true);
        Fiber<Spec> fiber = create(hostContext(host), config("name", "./counter", "inject", inject));
        Fiber.Snapshot snapshot = spec(fiber).settle().get(5, TimeUnit.SECONDS);
        assertState(Fiber.State.PENDING, snapshot);
        assertEquals(Collections.singletonList("svc:number"), snapshot.missing);

        host.ctx.provide("svc:number", 7);
        snapshot = spec(fiber).settle().get(5, TimeUnit.SECONDS);
        assertState(Fiber.State.ACTIVE, snapshot);
        assertEquals(7, host.ctx.get("svc:number"));
    }

    @Test
    void rejectsInvalidSpec() throws Exception {
        Recorder host = new Recorder();
        Context ctx = hostContext(host);
        for (Map<String, Object> invalid : Arrays.asList(config("name", 1), config("inject", Arrays.asList(1)))) {
            Fiber.Snapshot snapshot = create(ctx, invalid).settle().get(5, TimeUnit.SECONDS);
            assertState(Fiber.State.FAILED, snapshot);
            assertTrue(snapshot.reason instanceof Errors.ValidationError, String.valueOf(snapshot.reason));
        }
    }

    @Test
    void evaluatesExpressionsInContext() {
        Context ctx = new Context().extend(Collections.<String, Object>singletonMap("n", 2));
        assertEquals(3, ((Number) Expression.evaluate(ctx, "n + 1")).intValue());
        RuntimeException error = assertThrows(RuntimeException.class, () -> Expression.evaluate(ctx, "doesNotExist"));
        assertTrue(error.getMessage().contains("doesNotExist"), error.getMessage());
        assertEquals(2, ((Number) Expression.evaluate(ctx, "n")).intValue());

        List<Object> rawList = new ArrayList<>();
        Map<String, Object> source = config(
                "computed", new Expression.JsExpr("n + 1"),
                "items", Arrays.asList(new Expression.JsExpr("n * 2"), new Expression.RawValue(rawList)));
        Map<?, ?> result = (Map<?, ?>) Expression.interpolate(ctx, source, new ArrayList<>(), null);
        assertEquals(3, ((Number) result.get("computed")).intValue());
        assertEquals(4, ((Number) ((List<?>) result.get("items")).get(0)).intValue());
        assertSame(rawList, ((List<?>) result.get("items")).get(1));
        assertTrue(Expression.isJsExpr(new Expression.JsExpr("1")));
        assertTrue(Expression.isRawValue(new Expression.RawValue(rawList)));
    }
}
