package cordis.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 核心的生命周期与服务语义，用例对应 fiber.spec.ts / service.spec.ts。 */
class FiberTest {
    Context root = new Context();

    @AfterEach
    void tearDown() {
        get(root.dispose());
        root.loop.shutdown();
    }

    static <T> T get(CompletableFuture<T> future) {
        try {
            return future.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    List<Throwable> captureErrors() {
        List<Throwable> errors = new ArrayList<>();
        root.components().on(root, "error", args -> {
            errors.add((Throwable) args[1]);
            return null;
        });
        return errors;
    }

    @Test
    void lifecycleStates() {
        AtomicInteger disposed = new AtomicInteger();
        Fiber<Void> fiber = root.use(ctx -> {
            ctx.effect(() -> Disposable.of(disposed::incrementAndGet));
            return null;
        });
        assertEquals(Fiber.State.LOADING, fiber.state());
        get(fiber.settle());
        assertEquals(Fiber.State.ACTIVE, fiber.state());
        assertTrue(fiber.isLive());
        assertTrue(fiber.isReady());
        get(fiber.dispose());
        assertEquals(Fiber.State.DISPOSED, fiber.state());
        assertEquals(1, disposed.get());
        assertFalse(fiber.isLive());
    }

    @Test
    void pendingUntilDependencyAvailable() {
        List<String> missing = new ArrayList<>();
        Fiber<Void> fiber = root.use(new Component() {
            @Override
            public Object apply(Context ctx, Object config) {
                return null;
            }

            @Override
            public Map<String, Object> inject() {
                return Inject.of("foo");
            }
        }.named("consumer"));
        get(fiber.settle());
        assertEquals(Fiber.State.PENDING, fiber.state());
        assertEquals(Collections.singletonList("foo"), fiber.snapshot().missing);
        assertFalse(fiber.isReady());
        assertFalse(fiber.isLive());

        AsyncDisposable foo = root.provide("foo", "value");
        get(foo.settled());
        get(foo.settled());
        get(fiber.settle());
        assertEquals(Fiber.State.ACTIVE, fiber.state());

        get(foo.disposeAsync());
        get(fiber.settle());
        assertEquals(Fiber.State.PENDING, fiber.state());
    }

    @Test
    void accessRequiresInject() {
        Fiber<Void> provider = root.use(ctx -> {
            ctx.provide("foo", "value");
            return null;
        });
        get(provider.settle());
        Fiber<Void> outsider = root.use(ctx -> null);
        get(outsider.settle());
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> outsider.ctx.getStrict("foo"));
        assertTrue(error.getMessage().contains("without inject"), error.getMessage());

        // 没有 fiber 的根上下文保留不检查的访问
        Object direct = root.services().get(root, "foo");
        assertEquals("value", direct);
        assertEquals("value", root.services().get(root, "foo"));
    }

    @Test
    void injectGrantsAccess() {
        root.provide("bar", 1);
        Object[] seen = new Object[1];
        Fiber<Void> fiber = root.inject(Inject.of("bar"), ctx -> {
            seen[0] = ctx.get("bar");
            return null;
        });
        get(fiber.settle());
        assertEquals(Fiber.State.ACTIVE, fiber.state());
        assertEquals(1, seen[0]);
    }

    @Test
    void inactiveProviderRejectsAccess() {
        Object[] failed = new Object[1];
        Fiber<Void> provider = root.use(ctx -> {
            ctx.provide("foo", "v");
            throw new RuntimeException("boom");
        });
        get(provider.settle());
        assertEquals(Fiber.State.FAILED, provider.state());

        Fiber<Void> consumer = root.inject(Inject.of("foo"), ctx -> {
            try {
                ctx.get("foo");
            } catch (IllegalStateException e) {
                failed[0] = e;
            }
            return null;
        });
        get(consumer.settle());
        assertNull(failed[0]);
    }

    @Test
    void componentFailureRevertsEffects() {
        List<Throwable> errors = captureErrors();
        AtomicInteger disposed = new AtomicInteger();
        Component apply = new Component() {
            @Override
            public Object apply(Context ctx, Object config) {
                ctx.effect(() -> Disposable.of(disposed::incrementAndGet));
                if (!Boolean.TRUE.equals(((Map<?, ?>) config).get("ok"))) throw new RuntimeException("component error");
                return null;
            }
        };
        Fiber<Void> bad = root.use(apply, Collections.singletonMap("ok", false));
        Fiber<Void> good = root.use(apply, Collections.singletonMap("ok", true));
        get(bad.settle());
        get(good.settle());
        assertEquals(Fiber.State.FAILED, bad.state());
        assertEquals(Fiber.State.ACTIVE, good.state());
        assertEquals(1, errors.size());
        assertEquals("component error", errors.get(0).getMessage());
        assertEquals(1, disposed.get());
    }

    @Test
    void disposalOfPendingFiber() {
        Fiber<Void> fiber = root.inject(Inject.of("missing"), ctx -> null);
        get(fiber.settle());
        assertEquals(Fiber.State.PENDING, fiber.state());
        get(fiber.dispose());
        assertEquals(Fiber.State.DISPOSED, fiber.state());
    }

    @Test
    void restartReloadsActiveFiber() {
        AtomicInteger runs = new AtomicInteger();
        AtomicInteger disposed = new AtomicInteger();
        Fiber<Void> fiber = root.use(ctx -> {
            runs.incrementAndGet();
            ctx.effect(() -> Disposable.of(disposed::incrementAndGet));
            return null;
        });
        get(fiber.settle());
        fiber.restart();
        get(fiber.settle());
        assertEquals(2, runs.get());
        assertEquals(1, disposed.get());
        assertEquals(Fiber.State.ACTIVE, fiber.state());
    }

    @Test
    void updateRevalidatesConfig() {
        List<Object> configs = new ArrayList<>();
        Component component = new Component() {
            @Override
            public Object apply(Context ctx, Object config) {
                configs.add(config);
                return null;
            }

            @Override
            public Schema schema() {
                return value -> {
                    if (value instanceof Number) return value;
                    throw new Errors.ValidationError(Collections.<Schema.Issue>emptyList(), "expect number");
                };
            }
        };
        Fiber<Void> fiber = root.use(component, 1);
        get(fiber.settle());
        assertEquals(Fiber.State.ACTIVE, fiber.state());
        get(fiber.update(2));
        get(fiber.settle());
        assertEquals(Arrays.asList(1, 2), configs);
        AssertionError rejected = assertThrows(AssertionError.class, () -> get(fiber.update("x")));
        assertTrue(rejected.getCause().getCause() instanceof Errors.ValidationError);
        // 被拒绝的更新保留当前的活动执行
        assertEquals(Fiber.State.ACTIVE, fiber.state());
        assertEquals(Arrays.asList(1, 2), configs);
    }

    @Test
    void effectOutsideLiveStateRejected() {
        Fiber<Void> fiber = root.use(ctx -> null);
        get(fiber.settle());
        get(fiber.dispose());
        AtomicInteger disposed = new AtomicInteger();
        assertThrows(Errors.FiberError.class, () -> fiber.effect(() -> Disposable.of(disposed::incrementAndGet)));
        assertEquals(0, disposed.get());
    }

    @Test
    void eventsDispatch() {
        List<Object> seen = new ArrayList<>();
        Fiber<Void> a = root.use(ctx -> {
            ctx.on("ping", args -> {
                seen.add("a");
                return null;
            });
            ctx.once("ping", args -> {
                seen.add("once");
                return null;
            });
            ctx.on("bail", args -> null);
            ctx.on("bail", args -> "hit");
            ctx.on("cascade", args -> ((java.util.function.Supplier<Object>) args[0]).get() + "!");
            return null;
        });
        get(a.settle());
        root.emit("ping");
        root.emit("ping");
        assertEquals(Arrays.asList("a", "once", "a"), seen);
        assertEquals("hit", root.bail("bail"));
        assertEquals("base!", root.cascade("cascade", (java.util.function.Supplier<Object>) () -> "base"));
        assertEquals("ok", get(root.emitAsync("bail").thenApply(v -> "ok")));

        get(a.dispose());
        assertNull(root.bail("bail"));
    }

    @Test
    void eventFilterByContext() {
        List<String> seen = new ArrayList<>();
        Fiber<Void> a = root.use(ctx -> {
            ctx.on("app", args -> {
                seen.add("listener");
                return null;
            });
            return null;
        });
        get(a.settle());
        Context session = root.extend();
        session.filter = target -> true;
        root.emit("app", session);
        assertEquals(Collections.singletonList("listener"), seen);
        session.filter = target -> false;
        root.emit("app", session);
        assertEquals(1, seen.size());
    }

    @Test
    void serviceClassRegistration() {
        class Counter extends Service {
            Counter(Context ctx) {
                super(ctx, "counter");
            }
        }
        Counter counter = new Counter(root.extendWithFiber(root.fiber()));
        // 根上下文没有 runtime；通过注册表访问
        assertSame(counter, root.services().get(root, "counter"));
        assertSame(counter, root.get(Counter.class));
    }

    @Test
    void serviceDisposeOrder() {
        List<String> order = new ArrayList<>();
        Fiber<Void> provider = root.use(ctx -> {
            ctx.provide("foo", "v");
            ctx.effect(() -> Disposable.of(() -> order.add("provider")));
            return null;
        });
        Fiber<Void> consumer = root.inject(Inject.of("foo"), ctx -> {
            ctx.effect(() -> Disposable.of(() -> order.add("consumer")));
            return null;
        });
        get(provider.settle());
        get(consumer.settle());
        assertEquals(Fiber.State.ACTIVE, consumer.state());
        get(provider.dispose());
        // 依赖方先于 provider 自己的副作用被销毁
        assertEquals(Arrays.asList("consumer", "provider"), order);
        assertEquals(Fiber.State.PENDING, consumer.state());
    }

    @Test
    void serviceSetRequiresSameFiber() {
        Fiber<Void> provider = root.use(ctx -> {
            ctx.provide("foo", 1);
            return null;
        });
        get(provider.settle());
        Fiber<Void> outsider = root.use(ctx -> null);
        get(outsider.settle());
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> outsider.ctx.set("foo", 2));
        assertTrue(error.getMessage().contains("multiple fibers"), error.getMessage());
        // 没有 fiber 的根上下文保留不检查的赋值
        assertTrue(root.set("foo", 3));

    }

    @Test
    void isolationRealms() {
        Fiber<Void> provider = root.use(ctx -> {
            ctx.provide("foo", "root");
            return null;
        });
        Context isolated = root.isolate("foo");
        get(provider.settle());
        assertNotSame(root.isolate().get("foo"), isolated.isolate().get("foo"));
        assertEquals("root", root.services().get(root, "foo"));
        assertNull(isolated.services().get(isolated, "foo"));
    }

    @Test
    void interceptMetadataMergesAlongChain() {
        Context base = root.intercept("foo", Collections.singletonMap("a", 1));
        Context derived = base.intercept("foo", Collections.singletonMap("b", 2));
        assertEquals(2, ((Map<?, ?>) derived.intercept().getOwn("foo")).get("b"));
        assertEquals(1, ((Map<?, ?>) base.intercept().getOwn("foo")).get("a"));
        assertTrue(base.intercept().contains("foo"));
    }

    @Test
    void replaceComponent() {
        AtomicInteger runs = new AtomicInteger();
        Component old = new Component() {
            @Override
            public Object apply(Context ctx, Object config) {
                runs.incrementAndGet();
                return null;
            }
        };
        Component replacement = new Component() {
            @Override
            public Object apply(Context ctx, Object config) {
                runs.addAndGet(10);
                return null;
            }

        };
        Fiber<Void> fiber = root.use(old);
        get(fiber.settle());
        assertEquals(1, runs.get());
        List<Fiber<?>> fibers = root.components().replace(old, replacement);
        assertEquals(1, fibers.size());
        get(fibers.get(0).settle());
        assertEquals(11, runs.get());
    }

    @Test
    void tasksDelayDisposal() {
        CompletableFuture<Object> gate = new CompletableFuture<>();
        List<Throwable> errors = new ArrayList<>();
        Object[] callback = new Object[1];
        Fiber<Void> fiber = root.use(ctx -> {
            callback[0] = (Runnable) () -> {
                try {
                    ctx.task(() -> null);
                } catch (Throwable error) {
                    errors.add(error);
                }
            };
            return null;
        });
        get(fiber.settle());
        fiber.task(() -> gate);
        CompletableFuture<Void> disposing = fiber.dispose();
        // 卸载等待任务期间，异步入口仍可能被触达
        ((Runnable) callback[0]).run();
        assertEquals(1, errors.size());
        assertEquals(Errors.FiberError.Code.NOT_LIVE, ((Errors.FiberError) errors.get(0)).code);
        assertTrue(fiber.signal().isAborted());
        gate.complete(null);
        get(disposing);
        assertEquals(Fiber.State.DISPOSED, fiber.state());
    }

    @Test
    void namespaceExposesPrefixedServices() {
        root.provide("std:timer", "t");
        assertEquals("t", root.namespace("std").get("timer"));
        assertTrue(root.namespace("std").has("timer"));
        assertFalse(root.namespace("std").has("none"));
    }

    @Test
    void disposedFiberRejectsEffects() {
        Fiber<Void> fiber = root.use(ctx -> null);
        get(fiber.settle());
        get(fiber.dispose());
        assertThrows(Errors.FiberError.class, () -> fiber.task(() -> null));
    }

    @Test
    void classComponentInstanceAndInit() {
        Fiber<Plugin> fiber = root.use(Component.of(Plugin.class));
        Plugin plugin = get(fiber.await());
        assertNotNull(plugin);
        assertEquals(Fiber.State.ACTIVE, fiber.state());
        get(fiber.dispose());
        assertEquals(1, plugin.disposed.get());
    }

    public static class Plugin implements Initializable {
        final Context ctx;
        final AtomicInteger disposed = new AtomicInteger();

        public Plugin(Context ctx, Object config) {
            this.ctx = ctx;
        }

        @Override
        public Object init() {
            return Disposable.of(disposed::incrementAndGet);
        }
    }

    static class AsyncGenerator implements AsyncEffectIterator {
        int step = 0;
        final List<String> log;

        AsyncGenerator(List<String> log) {
            this.log = log;
        }

        @Override
        public CompletableFuture<Result> next() {
            switch (step++) {
                case 0:
                    log.add("start");
                    return CompletableFuture.completedFuture(Result.of(Disposable.of(() -> log.add("cleanup"))));
                case 1:
                    log.add("end");
                    return CompletableFuture.completedFuture(Result.done());
                default:
                    return CompletableFuture.completedFuture(Result.done());
            }
        }

        @Override
        public CompletableFuture<Void> return_() {
            log.add("return");
            return F.VOID;
        }
    }

    @Test
    void asyncGeneratorEffectIsCollectedAndClosed() {
        List<String> log = new ArrayList<>();
        Fiber<Void> fiber = root.use(ctx -> {
            ctx.effect(() -> new AsyncGenerator(log));
            return null;
        });
        get(fiber.settle());
        assertEquals(Arrays.asList("start", "end"), log);
        get(fiber.dispose());
        assertEquals(Arrays.asList("start", "end", "cleanup"), log);
    }
}
