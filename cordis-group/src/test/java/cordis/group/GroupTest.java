package cordis.group;

import cordis.core.Component;
import cordis.core.Context;
import cordis.core.Disposable;
import cordis.core.Errors;
import cordis.core.Fiber;
import cordis.spec.Expression;
import cordis.spec.Import;
import cordis.spec.Spec;
import cordis.spec.Spec.SpecConfig;
import cordis.spec.SpecHost;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/** 移植自 packages/group/tests/index.spec.ts。 */
class GroupTest {
    static final class Event {
        final String type;
        final String name;
        final Object config;

        Event(String type, String name, Object config) {
            this.type = type;
            this.name = name;
            this.config = config;
        }

        @Override
        public String toString() {
            return type + ":" + name + ":" + config;
        }
    }

    static final class Host implements SpecHost {
        final Context ctx = new Context();
        final Map<String, Fiber<?>> inner = new LinkedHashMap<>();
        final List<Object[]> commits = new ArrayList<>();

        @Override
        public Context ctx() {
            return ctx;
        }

        @Override
        public void report(String type, Fiber<?> fiber, Spec spec) {
            String id = spec.config.id() != null ? spec.config.id() : spec.config.name();
            if (type.equals("apply")) inner.put(id, fiber);
            if (type.equals("unload") && inner.get(id) == fiber) inner.remove(id);
        }

        @Override
        public void commit(Spec spec, Map<String, Object> patch) {
            commits.add(new Object[] { spec.config.id(), patch });
        }
    }

    Context root;
    Context hosted;
    Host host;
    final Map<String, Object> modules = new HashMap<>();
    final Map<String, CompletableFuture<Void>> blocked = new HashMap<>();
    final List<Event> events = new ArrayList<>();

    Component record(String name) {
        return (ctx, config) -> {
            events.add(new Event("apply", name, config));
            return (Disposable) () -> events.add(new Event("dispose", name, null));
        };
    }

    List<Object> applied(String name) {
        List<Object> result = new ArrayList<>();
        for (Event event : events) {
            if (event.type.equals("apply") && event.name.equals(name)) result.add(event.config);
        }
        return result;
    }

    int disposed(String name) {
        int count = 0;
        for (Event event : events) {
            if (event.type.equals("dispose") && event.name.equals(name)) count++;
        }
        return count;
    }

    @BeforeEach
    void setUp() {
        root = new Context();
        host = new Host();
        host.inner.clear();
        host.commits.clear();
        events.clear();
        modules.clear();
        blocked.clear();
        Import.setImporter((name, baseUrl) -> {
            CompletableFuture<Void> gate = blocked.get(name);
            Supplier<Object> load = () -> {
                if (modules.containsKey(name)) return modules.get(name);
                throw new Import.ModuleNotFoundError(name, "Cannot find module '" + name + "'");
            };
            if (gate == null) {
                try {
                    return CompletableFuture.completedFuture(load.get());
                } catch (RuntimeException error) {
                    return failed(error);
                }
            }
            return gate.thenApply(v -> load.get());
        });
        modules.put("group", Group.component());
        for (String name : Arrays.asList("a", "b", "c")) modules.put(name, record(name));
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put(Spec.hostKey, host);
        hosted = root.extend(meta);
    }

    @AfterEach
    void tearDown() {
        Import.setImporter((name, baseUrl) -> failed(new Import.ModuleNotFoundError(name, name)));
        await(root.fiber().dispose());
    }

    static <T> CompletableFuture<T> failed(Throwable error) {
        CompletableFuture<T> future = new CompletableFuture<>();
        future.completeExceptionally(error);
        return future;
    }

    static Map<String, Object> map(Object... kv) {
        return Expression.map(kv);
    }

    static Map<String, Object> decl(String id, String name, Object config) {
        Map<String, Object> decl = map("id", id, "name", name);
        if (config != null) decl.put("config", config);
        return decl;
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> list(Object... items) {
        return (List<Map<String, Object>>) (List<?>) Arrays.asList(items);
    }

    static Fiber<?> group(Context ctx, List<?> config) {
        return ctx.use(Group.component(), new ArrayList<>(config));
    }

    static Fiber<?> spec(Context ctx, Map<String, Object> config) {
        return ctx.use(Spec.component(), new HashMap<>(config), Spec.options());
    }

    static void await(CompletableFuture<?> future) {
        try {
            future.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    static Throwable failure(CompletableFuture<?> future) {
        try {
            future.get(5, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            return Group.unwrap(e.getCause());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        return null;
    }

    /** 是否已完成；完成本身通过等待观察。 */
    static boolean pending(CompletableFuture<?> future) {
        return !future.isDone();
    }

    static void tick() throws Exception {
        Thread.sleep(5);
    }

    @Test
    void rejectsInvalidChildrenAndKeepsRunning() throws Exception {
        Fiber<?> fiber = group(hosted, list(decl("a", "a", map("v", 1))));
        await(fiber.settle());
        assertEquals(Collections.singletonList(map("v", 1)), applied("a"));

        assertTrue(failure(fiber.update(map())) instanceof Errors.ValidationError);
        assertTrue(failure(fiber.update(list(map("name", "a")))) instanceof Errors.ValidationError);
        assertTrue(failure(fiber.update(list(decl("", "a", null)))) instanceof Errors.ValidationError);
        assertTrue(failure(fiber.update(list(decl("a", "a", map("v", 2)), map("id", "b", "name", 123)))) instanceof Errors.ValidationError);
        await(fiber.settle());
        assertEquals(Collections.singletonList(map("v", 1)), applied("a"));
        assertEquals(0, disposed("a"));
        assertFalse(host.inner.containsKey("b"));
    }

    @Test
    void reportsEveryDuplicateId() {
        Fiber<?> fiber = group(hosted, list());
        await(fiber.settle());
        Throwable error = failure(fiber.update(list(decl("a", "a", null), decl("b", "b", null), decl("a", "c", null))));
        assertTrue(error instanceof Errors.ValidationError, String.valueOf(error));
        List<Object> paths = new ArrayList<>();
        for (Object issue : ((Errors.ValidationError) error).issues) paths.add(((cordis.core.Schema.Issue) issue).path);
        assertEquals(2, paths.size());
        assertTrue(paths.contains(Arrays.asList(0, "id")));
        assertTrue(paths.contains(Arrays.asList(2, "id")));
    }

    @Test
    void failsWithoutHost() throws Exception {
        Fiber.Snapshot snapshot = root.use(Group.component(), new ArrayList<>()).settle().get(5, TimeUnit.SECONDS);
        assertEquals(Fiber.State.FAILED, snapshot.state);
        assertTrue(snapshot.reason instanceof Spec.TypeError, String.valueOf(snapshot.reason));
    }

    @Test
    void runsWhenGroupIsolatesFs() {
        Fiber<?> fiber = spec(hosted, map("id", "g", "name", "group", "isolate", map("std:fs", true), "config", list(decl("a", "a", map("v", 1)))));
        await(fiber.settle());
        assertEquals(Fiber.State.ACTIVE, fiberOf("g").state());
        assertEquals(Collections.singletonList(map("v", 1)), applied("a"));
    }

    Fiber<?> fiberOf(String id) {
        return host.inner.get(id);
    }

    @Test
    void reconcilesOnlyAffectedChildren() throws Exception {
        Fiber<?> fiber = group(hosted, list(decl("a", "a", map("v", 1)), decl("b", "b", map("v", 1))));
        await(fiber.settle());
        assertEquals(Collections.singletonList(map("v", 1)), applied("a"));
        assertEquals(Collections.singletonList(map("v", 1)), applied("b"));

        await(fiber.update(list(decl("a", "a", map("v", 2)), decl("b", "b", map("v", 1)), decl("c", "c", null))));
        await(fiber.settle());
        assertEquals(map("v", 2), applied("a").get(applied("a").size() - 1));
        assertEquals(Collections.singletonList(map("v", 1)), applied("b"));
        assertEquals(Collections.singletonList(null), applied("c"));

        await(fiber.update(list(decl("c", "c", null), decl("b", "b", map("v", 1)))));
        await(fiber.settle());
        assertFalse(host.inner.containsKey("a"));
        assertEquals(Collections.singletonList(map("v", 1)), applied("b"));
        assertEquals(Collections.singletonList(null), applied("c"));
        assertEquals(0, disposed("b") + disposed("c"));
    }

    @Test
    void doesNotWaitForChildrenToLoad() throws Exception {
        blocked.put("c", new CompletableFuture<>());
        Fiber<?> fiber = group(hosted, list(decl("c", "c", null)));
        await(fiber.settle());
        Group group = (Group) fiber.instance();
        await(fiber.update(list(decl("c", "c", null), decl("b", "b", null))));
        await(fiber.settle());
        assertEquals(Collections.emptyList(), applied("c"));
        await(fiber.settle());
        assertEquals(Collections.singletonList(null), applied("b"));

        blocked.get("c").complete(null);
        await(fiberOf("c").settle());
        assertEquals(Collections.singletonList(null), applied("c"));
    }

    @Test
    void writesBackSelfUpdatesButNotTopDown() throws Exception {
        Fiber<?> fiber = group(hosted, list(decl("a", "a", map("v", 1)), decl("h", "group", list(decl("c", "c", map("v", 1))))));
        await(fiber.settle());

        await(fiberOf("a").update(map("v", 2)));
        assertEquals(1, host.commits.size());
        assertEquals("a", host.commits.get(0)[0]);
        assertEquals(map("config", map("v", 2)), host.commits.get(0)[1]);

        await(fiberOf("c").update(map("v", 2)));
        assertEquals("c", host.commits.get(1)[0]);
        assertEquals(map("config", map("v", 2)), host.commits.get(1)[1]);

        await(fiberOf("a").dispose());
        assertEquals("a", host.commits.get(2)[0]);
        assertEquals(map("disabled", true), host.commits.get(2)[1]);

        await(fiber.update(list(decl("a", "a", map("v", 3)))));
        await(fiber.settle());
        assertEquals(3, host.commits.size());
        assertEquals(map("v", 3), applied("a").get(applied("a").size() - 1));
    }

    @Test
    void restartsRawArrayWithWrittenBackChildren() throws Exception {
        List<Map<String, Object>> members = list(decl("a", "a", map("v", 1)));
        Fiber<?> fiber = group(hosted, members);
        await(fiber.settle());
        await(fiberOf("a").update(map("v", 2)));
        await(fiberOf("a").settle());
        assertEquals(map("v", 1), members.get(0).get("config"));
        int count = applied("a").size();
        fiber.restart();
        await(fiber.settle());
        await(((Group) fiber.instance()).settle());
        assertEquals(Collections.singletonList(map("v", 2)), applied("a").subList(count, applied("a").size()));
    }

    @Test
    void releasesAndRecreatesChildrenOfDisabledGroup() throws Exception {
        Map<String, Object> decl = map("id", "g", "name", "group", "config", list(decl("a", "a", null), decl("h", "group", list(decl("c", "c", null)))));
        Fiber<?> fiber = spec(hosted, decl);
        await(fiber.settle());
        Spec spec = (Spec) fiber.instance();

        Map<String, Object> disabled = new LinkedHashMap<>(decl);
        disabled.put("disabled", true);
        await(spec.update(Spec.SpecConfig.of(disabled)));
        await(spec.settle());
        assertEquals(1, disposed("a"));
        assertEquals(1, disposed("c"));

        await(spec.update(Spec.SpecConfig.of(decl)));
        await(spec.settle());
        await(((Group) fiberOf("g").instance()).settle());
        assertEquals(2, applied("a").size());
        assertEquals(2, applied("c").size());
    }

    @Test
    void releasesChildMovedToAnotherGroup() throws Exception {
        Fiber<?> fiber = group(hosted, list(decl("g1", "group", list(decl("a", "a", null))), decl("g2", "group", list())));
        await(fiber.settle());
        await(((Group) fiberOf("g1").instance()).settle());
        await(fiber.update(list(decl("g1", "group", list()), decl("g2", "group", list(decl("a", "a", null))))));
        await(((Group) fiberOf("g2").instance()).settle());
        assertEquals(1, disposed("a"));
        assertEquals(2, applied("a").size());
    }

    @Test
    void waitsForChildrenIncludingThoseAddedMeanwhile() throws Exception {
        CompletableFuture<Void> releaseA = new CompletableFuture<>();
        CompletableFuture<Void> releaseC = new CompletableFuture<>();
        blocked.put("a", releaseA);
        blocked.put("c", releaseC);
        Fiber<?> fiber = group(hosted, list(decl("a", "a", null)));
        await(fiber.settle());
        Group group = (Group) fiber.instance();
        CompletableFuture<Void> settled = group.settle();

        await(fiber.update(list(decl("a", "a", null), decl("c", "c", null))));
        await(fiber.settle());
        releaseA.complete(null);
        await(fiberOf("a").settle());
        assertTrue(pending(settled));

        releaseC.complete(null);
        await(settled);
        assertEquals(1, applied("a").size());
        assertEquals(1, applied("c").size());
    }

    @Test
    void rejectsAggregateOfPresentChildren() throws Exception {
        modules.put("x", (Component) (ctx, config) -> { throw new RuntimeException("x"); });
        modules.put("y", (Component) (ctx, config) -> { throw new RuntimeException("y"); });
        blocked.put("c", new CompletableFuture<>());
        Fiber<?> fiber = group(hosted, list(decl("a", "a", null), decl("x", "x", null), decl("y", "y", null)));
        await(fiber.settle());
        Group group = (Group) fiber.instance();
        Throwable error = failure(group.settle());
        assertTrue(error instanceof Errors.AggregateError, String.valueOf(error));
        assertEquals(Arrays.asList("x", "y"), messages((Errors.AggregateError) error));

        await(fiber.update(list(decl("x", "x", null), decl("y", "y", null), decl("c", "c", null))));
        CompletableFuture<Void> settled = group.settle();
        await(fiber.update(list(decl("y", "y", null), decl("c", "c", null))));
        blocked.get("c").complete(null);
        assertEquals(Collections.singletonList("y"), messages((Errors.AggregateError) failure(settled)));

        await(fiber.update(list(decl("c", "c", null))));
        await(group.settle());
    }

    static List<String> messages(Errors.AggregateError error) {
        List<String> result = new ArrayList<>();
        for (Throwable cause : error.errors) result.add(cause.getMessage());
        Collections.sort(result);
        return result;
    }

    @Test
    void waitsForRemovedChildrenOnDisposal() throws Exception {
        CompletableFuture<Void> unload = new CompletableFuture<>();
        modules.put("a", (Component) (ctx, config) -> (Disposable) () -> { await(unload); return null; });
        Fiber<?> fiber = group(hosted, list(decl("a", "a", null)));
        await(fiber.settle());

        await(fiber.update(list()));
        CompletableFuture<Void> disposed = fiber.dispose();
        assertTrue(pending(disposed));

        unload.complete(null);
        await(disposed);
    }

    @Test
    void groupKeyAndSetters() throws Exception {
        Fiber<?> fiber = group(hosted, list());
        await(fiber.settle());
        assertInstanceOf(Group.class, fiber.instance());
        assertSame(fiber.instance(), fiber.ctx.property(Group.key));
    }

    static void assertInstanceOf(Class<?> type, Object value) {
        assertTrue(type.isInstance(value), String.valueOf(value));
    }
}
