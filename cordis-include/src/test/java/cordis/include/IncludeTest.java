package cordis.include;

import cordis.core.Component;
import cordis.core.Context;
import cordis.core.Errors;
import cordis.core.Fiber;
import cordis.fs.Fs;
import cordis.fs.Json;
import cordis.fs.memory.MemoryFs;
import cordis.fs.Url;
import cordis.group.Group;
import cordis.logger.Exporter;
import cordis.logger.LoggerService;
import cordis.logger.Message;
import cordis.spec.Expression;
import cordis.spec.Import;
import cordis.spec.Spec;
import cordis.spec.Spec.SpecConfig;
import cordis.spec.SpecHost;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** 移植自 packages/include/tests/api.spec.ts。 */
class IncludeTest {
    static final String RAW = "__rawValue";

    static <T> T get(CompletableFuture<T> future) {
        try {
            return future.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    static void await(CompletableFuture<?> future) {
        get(future);
    }

    static Map<String, Object> map(Object... kv) {
        return Expression.map(kv);
    }

    static Map<String, Object> component(String id, Object value) {
        return map("id", id, "name", "config-component", "config", map("tag", id, "value", value));
    }

    static Map<String, Object> group(String id, List<Map<String, Object>> config) {
        return map("id", id, "name", Journal.GROUP_NAME, "config", map(RAW, config));
    }

    /** 共享的应用状态：各组件写入的配置。 */
    static class App {
        final Context ctx = new Context();
        final Map<String, Object> configs = new LinkedHashMap<>();
        final Map<String, Spec> specs = new LinkedHashMap<>();
        final List<Message> messages = new ArrayList<>();
        final List<Throwable> errors = new ArrayList<>();
        Fiber<Include> fiber;
        Include include;
        String filename;

        Include include() {
            return fiber.instance();
        }

        Object config(String tag) {
            return configs.get(tag);
        }

        String text() {
            return get(((Fs) ctx.get("std:fs")).file(include.url).text());
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> read() {
            return (List<Map<String, Object>>) Yaml.toJS(Yaml.parse(text()).document);
        }

        void write(String text) {
            await(((Fs) ctx.get("std:fs")).file(include.url).write(text));
        }

        List<String> logs(String type) {
            List<String> out = new ArrayList<>();
            for (Message message : messages) {
                if (message.type.equals(type)) out.add(String.valueOf(message.args.get(0)));
            }
            return out;
        }

        void update(String id, Map<String, Object> patch) {
            include().update(id, patch);
        }

        void settle() {
            await(include().refresh());
            await(include().settle());
        }
    }

    static App setup(String name, String source, Map<String, Object> config, Map<String, String> files) {
        App app = new App();
        Fiber<LoggerService> logger = app.ctx.use(Component.of(LoggerService.class));
        await(logger.settle());
        LoggerService service = logger.instance();
        service.exporter(new Exporter() {
            @Override public Map<String, Integer> levels() { return Collections.singletonMap("default", 3); }
            @Override public Object export(Message message) { app.messages.add(message); return null; }
        });
        app.ctx.use(Component.of(Fs.class)).await().join();
        Map<String, Object> mount = new LinkedHashMap<>();
        mount.put("mount", "memory:/");
        Map<String, Object> all = new LinkedHashMap<>();
        if (files != null) all.putAll(files);
        all.put(name, source);
        mount.put("files", all);
        app.ctx.use(Component.of(MemoryFs.class), mount).await().join();
        Import.setImporter((moduleName, baseUrl) -> {
            Object module = modules().get(moduleName);
            if (module == null) return failed(new Import.ModuleNotFoundError(moduleName, moduleName));
            return CompletableFuture.completedFuture(module);
        });
        Map<String, Object> options = config == null ? map() : new LinkedHashMap<>(config);
        options.put("path", "memory:/" + name);
        app.filename = "memory:/" + name;
        app.fiber = app.ctx.use(Include.component(), options);
        CURRENT = app;
        get(app.fiber.settle());
        app.include = app.fiber.instance();
        return app;
    }

    static App setup(String name, List<Map<String, Object>> data) {
        return setup(name, data, null, null);
    }

    static App setup(String name, List<Map<String, Object>> data, Map<String, Object> config) {
        return setup(name, data, config, null);
    }

    static App setup(String name, List<Map<String, Object>> data, Map<String, Object> config, Map<String, String> files) {
        return setup(name, Yaml.dump(data), config, files);
    }

    static Map<String, Object> modules() {
        Map<String, Object> modules = new LinkedHashMap<>();
        modules.put(Journal.GROUP_NAME, Group.component());
        modules.put("programmatic", (Component) (ctx, config) -> {
            ctx.use(Spec.component(), map("id", "p", "name", "config-component", "config", map("tag", "p", "value", 1)), Spec.options());
            return null;
        });
        modules.put("config-component", (Component) (ctx, config) -> {
            App app = CURRENT;
            Map<String, Object> options = (Map<String, Object>) config;
            app.configs.put((String) options.get("tag"), options);
            Spec spec = (Spec) ctx.property(Spec.key);
            if (spec != null && spec.config.id() != null) app.specs.put(spec.config.id(), spec);
            return (cordis.core.Disposable) () -> null;
        });
        return modules;
    }

    static App CURRENT;

    static <T> CompletableFuture<T> failed(Throwable error) {
        CompletableFuture<T> future = new CompletableFuture<>();
        future.completeExceptionally(error);
        return future;
    }

    @AfterEach
    void tearDown() {
        if (CURRENT != null) await(CURRENT.ctx.fiber().dispose());
        Import.setImporter((name, baseUrl) -> failed(new Import.ModuleNotFoundError(name, name)));
    }

    // ------------------------------------------------------------ 基本

    @Test
    void isTheSpecHostOnTheContextOfItsFiber() {
        App app = setup("host.yml", Arrays.asList(component("a", 1)));
        Object host = app.fiber.ctx.property(Spec.hostKey);
        assertTrue(host instanceof Include);
        assertSame(host, app.include().resolve("a").host);
    }

    @Test
    void createsADeclarationWithAGeneratedId() {
        App app = setup("create.yml", Arrays.asList(group("g", new ArrayList<Map<String, Object>>())));
        String id = app.include().create(map("name", "config-component", "config", map("tag", "c", "value", 1)), "g");
        app.settle();
        assertEquals(1, ((Map<?, ?>) app.config("c")).get("value"));
        assertEquals(group("g", Arrays.asList(map("id", id, "name", "config-component", "config", map("tag", "c", "value", 1)))), app.read().get(0));
    }

    @Test
    void rejectsAnInvalidDeclarationWithoutRecordingIt() {
        App app = setup("invalid.yml", Arrays.asList(component("a", 1), group("g", Arrays.asList(component("b", 1)))));
        Include include = app.include();
        String text = app.text();
        assertThrows(Errors.ValidationError.class, () -> include.create(map("name", 1)));
        assertTrue(assertThrows(RuntimeException.class, () -> include.create(component("b", 2))).getMessage().contains("duplicate id \"b\""));
        assertTrue(assertThrows(RuntimeException.class, () -> include.create(group("h", Arrays.asList(component("a", 2))))).getMessage().contains("duplicate id \"a\""));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> include.create(component("c", 1), "a")).getMessage().contains("cannot resolve group a"));
        assertThrows(Errors.ValidationError.class, () -> include.update("a", map("disabled", "yes")));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> include.update("x", map())).getMessage().contains("cannot resolve declaration x"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> include.remove("x")).getMessage().contains("cannot resolve declaration x"));
        app.settle();
        assertEquals(text, app.text());
        assertEquals(1, ((Map<?, ?>) app.config("a")).get("value"));
    }

    @Test
    void rejectsATransferOfAGroupIntoItselfOrItsMembers() {
        App app = setup("cycle.yml", Arrays.asList(group("g", Arrays.asList(group("h", new ArrayList<Map<String, Object>>())))));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> app.include().update("g", map(), "g", Double.POSITIVE_INFINITY)).getMessage().contains("into itself"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> app.include().update("g", map(), "h", Double.POSITIVE_INFINITY)).getMessage().contains("into itself"));
    }

    @Test
    void keepsTheMembersOfAGroupThatIsUpdatedAsAWhole() {
        App app = setup("members.yml", Arrays.asList(group("g", Arrays.asList(component("a", 1)))));
        app.update("g", map("config", map(RAW, Arrays.asList(component("a", 2), component("b", 1)))));
        app.settle();
        assertEquals(2, ((Map<?, ?>) app.config("a")).get("value"));
        assertEquals(1, ((Map<?, ?>) app.config("b")).get("value"));
    }

    @Test
    void leavesAnEntryInPlaceWhenTheGroupItIsTransferredIntoIsGone() {
        App app = setup("transfer-gone.yml", Arrays.asList(component("a", 1), group("g", new ArrayList<Map<String, Object>>())));
        await(((Fs) app.ctx.get("std:fs")).file(app.include.url).write(Yaml.dump(Arrays.asList(component("a", 1)))));
        app.include.update("a", map(), "g", Double.POSITIVE_INFINITY);
        app.settle();
        assertEquals(Arrays.asList(component("a", 1)), app.read());
        assertEquals(1, ((Map<?, ?>) app.config("a")).get("value"));
    }

    @Test
    void appliesAPatchToAnEntryOnceTheEntryIsWritten() {
        App app = setup("late-patch.yml", new ArrayList<Map<String, Object>>(),
                map("patches", Arrays.asList(map("id", "x", "config", map("tag", "x", "value", 2)))));
        app.include().create(component("x", 1));
        app.settle();
        assertEquals(2, ((Map<?, ?>) app.config("x")).get("value"));
    }

    // ------------------------------------------------------------ 回写

    @Test
    void recordsAWriteBackByTheIdOfItsDeclaration() {
        App app = setup("commit.yml", Arrays.asList(component("a", 1), map("id", "b", "name", "config-component", "config", map("tag", "b", "value", 1))));
        app.update("a", map("config", map("tag", "a", "value", 2)));
        app.include.commit(app.include.resolve("b"), map("config", map("tag", "b", "value", 5)));
        app.settle();
        assertEquals(2, ((Map<?, ?>) app.config("a")).get("value"));
        assertEquals(5, ((Map<?, ?>) app.config("b")).get("value"));
        List<Object> values = new ArrayList<>();
        for (Map<String, Object> entry : app.read()) values.add(((Map<?, ?>) entry.get("config")).get("value"));
        assertEquals(Arrays.<Object>asList(2, 5), values);
    }

    @Test
    void persistsAWriteBackOfAGroupMemberIntoTheGroup() {
        App app = setup("commit-group.yml", Arrays.asList(group("g", Arrays.asList(map("id", "b", "name", "config-component", "config", map("tag", "b", "value", 1))))));
        app.include.commit(app.include.resolve("b"), map("config", map("tag", "b", "value", 5)));
        app.settle();
        assertEquals(5, ((Map<?, ?>) app.config("b")).get("value"));
        assertEquals(group("g", Arrays.asList(map("id", "b", "name", "config-component", "config", map("tag", "b", "value", 5)))), app.read().get(0));
        assertTrue(app.text().contains("config: !!raw"));
    }

    // ------------------------------------------------------------ 校验

    @Test
    void rejectsAGroupWhoseConfigIsNotARawValue() {
        App app = setup("group-config.yml", "- id: g\n  name: '@cordisjs/group'\n  config:\n    - id: a\n      name: config-component\n      config:\n        tag: a\n        value: 1\n", null, null);
        assertEquals(1, app.logs("error").size());
        assertTrue(app.logs("error").get(0).contains("config of a group must be a !!raw array"));
        assertNull(app.config("a"));
    }

    @Test
    void keepsTheRawValueOfAnAliasedGroupConfig() {
        String source = "- id: g\n  name: '@cordisjs/group'\n  config: &members !!raw []\n- id: h\n  name: '@cordisjs/group'\n  config: *members\n\n";
        App app = setup("alias.yml", source, null, null);
        assertEquals(Arrays.asList(), app.logs("warn"));
        assertNotNull(app.include().resolve("h"));
        app.include().create(component("x", 1), "g");
        app.settle();
        assertEquals(Arrays.asList(group("g", Arrays.asList(component("x", 1))), group("h", new ArrayList<Map<String, Object>>())), app.read());
    }

    @Test
    void rejectsPatchesWithMembersThatAreNotObjects() {
        App app = setup("patch-null.yml", Arrays.asList(group("g", new ArrayList<Map<String, Object>>()), component("a", 1)),
                map("patches", Arrays.asList(map("id", "g", "config", map(RAW, Arrays.asList((Object) null))))));
        assertEquals(1, app.logs("error").size());
        assertTrue(app.logs("error").get(0).contains("spec must be an object"));
        assertNull(app.config("a"));
    }

    @Test
    void rejectsADuplicateInsertionBesideARawConfigOfAComponent() {
        App app = setup("patch-raw.yml", Arrays.asList(component("a", 1)),
                map("patches", Arrays.asList(map("id", "a", "config", map(RAW, Arrays.asList((Object) null))), map("insert", Arrays.asList(component("a", 2))))));
        assertEquals(1, app.logs("error").size());
        assertTrue(app.logs("error").get(0).contains("duplicate id \"a\""));
    }

    @Test
    void rejectsAFileThatConflictsWithTheAcceptedPatches() {
        App app = setup("conflict-file.yml", Arrays.asList(component("a", 1)), map("patches", Arrays.asList(map("insert", Arrays.asList(component("x", 1))))));
        assertEquals(1, ((Map<?, ?>) app.config("x")).get("value"));
        String text = Yaml.dump(Arrays.asList(component("a", 1), component("x", 2)));
        app.write(text);
        app.settle();
        int line = Arrays.asList(text.split("\n")).indexOf("- id: x") + 1;
        assertEquals(1, app.logs("warn").size());
        assertTrue(app.logs("warn").get(0).contains("duplicate id \"x\" (at " + app.filename + ":" + line + ":7)"));
        assertEquals(1, ((Map<?, ?>) app.config("x")).get("value"));
    }

    @Test
    void failsToLoadAFileThatConflictsWithThePatches() {
        App app = setup("conflict-load.yml", Arrays.asList(component("a", 1)), map("patches", Arrays.asList(map("insert", Arrays.asList(component("a", 2))))));
        assertEquals(1, app.logs("error").size());
        assertTrue(app.logs("error").get(0).contains("duplicate id \"a\" (at " + app.filename + ":1:7)"));
        assertNull(app.config("a"));
    }

    @Test
    void rejectsPatchesThatConflictWithTheFileAndKeepsTheAcceptedOnes() {
        App app = setup("conflict-patch.yml", Arrays.asList(component("a", 1)),
                map("patches", Arrays.asList(map("id", "a", "config", map("tag", "a", "value", 5)))));
        assertEquals(5, ((Map<?, ?>) app.config("a")).get("value"));
        app.fiber.update(map("path", "memory:/conflict-patch.yml", "patches", Arrays.asList(map("insert", Arrays.asList(component("a", 2))))));
        app.settle();
        assertEquals(1, app.logs("error").size());
        assertTrue(app.logs("error").get(0).contains("duplicate id \"a\""));
        assertEquals(5, ((Map<?, ?>) app.config("a")).get("value"));
        app.update("a", map("config", map("tag", "a", "value", 6)));
        app.settle();
        assertEquals(6, ((Map<?, ?>) app.config("a")).get("value"));
        assertEquals(1, ((Map<?, ?>) app.read().get(0).get("config")).get("value"));
        assertEquals(Arrays.asList(map("id", "a", "config", map("tag", "a", "value", 6))), ((Map<?, ?>) app.fiber.config()).get("patches"));
    }

    // ------------------------------------------------------------ settle

    @Test
    void waitsForTheMembersOfNestedGroups() {
        App app = setup("settle-group.yml", new ArrayList<Map<String, Object>>());
        app.include().create(group("g", Arrays.asList(group("h", Arrays.asList(component("m", 1))))));
        await(app.include().settle());
        assertEquals(1, ((Map<?, ?>) app.config("m")).get("value"));
    }

    @Test
    void doesNotRegisterDeclarationsThatComponentsCreateOnTheirOwn() {
        App app = setup("programmatic.yml", Arrays.asList(map("id", "a", "name", "programmatic")));
        app.settle();
        assertNull(app.include().resolve("p"));
        String text = app.text();
        app.settle();
        assertEquals(text, app.text());
    }

    // ------------------------------------------------------------ 日志

    @Test
    void logsTheLifecycleOfComponentsWhenEnabled() {
        App app = setup("logger.yml", Arrays.asList(group("g", Arrays.asList(map("id", "a", "name", "config-component")))), map("logger", true));
        List<List<Object>> infos = new ArrayList<>();
        for (Message message : app.messages) {
            if (message.type.equals("info")) infos.add(message.args);
        }
        assertEquals(Arrays.asList(Arrays.<Object>asList("%s component %C", "apply", "config-component")), infos);
    }

    @Test
    void doesNotLogByDefault() {
        App app = setup("logger-off.yml", Arrays.asList(map("id", "a", "name", "config-component")));
        assertEquals(Arrays.asList(), app.logs("info"));
    }

    @TestFactory
    Stream<DynamicTest> placeholders() {
        return Stream.of();
    }
}
