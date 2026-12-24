package cordis.include;

import cordis.core.Component;
import cordis.core.Context;
import cordis.core.Errors;
import cordis.core.Fiber;
import cordis.core.Schema;
import cordis.fs.Entry;
import cordis.fs.Fs;
import cordis.fs.FsError;
import cordis.fs.Url;
import cordis.group.Group;
import cordis.logger.Logger;
import cordis.logger.LoggerApi;
import cordis.spec.Expression;
import cordis.spec.Expression.JsExpr;
import cordis.spec.Expression.RawValue;
import cordis.spec.Expression.SourceLocation;
import cordis.spec.Spec;
import cordis.spec.SpecHost;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 把配置文件的声明实现为一个根分组，并把运行时的改动写回文件；它是这些声明的 spec 宿主。
 * 移植自 cordis/packages/include/src/index.ts。
 */
public class Include implements SpecHost {

    static final Map<String, String> TYPES = new LinkedHashMap<>();

    static {
        TYPES.put(".json", "application/json");
        TYPES.put(".yaml", "application/yaml");
        TYPES.put(".yml", "application/yaml");
    }

    /** 读取配置文件失败的流水线阶段。 */
    public enum Stage {
        read, parse, validate
    }

    /** 一次读到的文件：文本、解析出的条目与语法树。 */
    static final class Snapshot {
        final String content;
        final List<Map<String, Object>> data;
        Yaml.Syntax syntax;

        Snapshot(String content, List<Map<String, Object>> data, Yaml.Syntax syntax) {
            this.content = content;
            this.data = data;
            this.syntax = syntax;
        }
    }

    /** {@link ConfigFileError} 报告的结构化问题。 */
    public static final class ConfigIssue {
        public final String message;
        /** 无法定位时为 {@code null}，例如没有外层声明的补丁。 */
        public final SourceLocation location;

        public ConfigIssue(String message, SourceLocation location) {
            this.message = message;
            this.location = location;
        }

        @Override
        public String toString() {
            return location == null ? message : message + " (at " + location.filename + ":" + location.line + ":" + location.column + ")";
        }
    }

    /** 读取、解析或校验被包含的配置文件失败时抛出。 */
    public static class ConfigFileError extends RuntimeException {
        /** 失败发生的阶段。 */
        public final Stage stage;
        /** 与失败关联的结构化问题，带可选的源位置。 */
        public final List<ConfigIssue> issues;

        public ConfigFileError(Stage stage, String path, Throwable cause, List<ConfigIssue> issues) {
            super(format(stage, path, issues), cause);
            this.stage = stage;
            this.issues = issues;
        }

        public ConfigFileError(Stage stage, String path, Throwable cause) {
            this(stage, path, cause, Collections.<ConfigIssue>emptyList());
        }

        static String format(Stage stage, String path, List<ConfigIssue> issues) {
            StringBuilder sb = new StringBuilder("failed to ").append(stage).append(" config file ").append(path);
            for (ConfigIssue issue : issues) sb.append("\n  - ").append(issue.toString());
            return sb.toString();
        }
    }

    /** 文件在前置检查与重命名之间被改动或消失。 */
    static final class StaleWriteError extends RuntimeException {
        static final StaleWriteError INSTANCE = new StaleWriteError();
    }

    static boolean isNotFound(Throwable error) {
        return FsError.is(error, FsError.Code.NotFound);
    }

    static final int RENAME_RETRIES = 10;
    static final long RENAME_BACKOFF = 20;

    /**
     * 在 Windows 上，重命名覆盖另一个进程打开的文件（通常是杀毒软件在扫描刚写的内容）会报告为忙；
     * 锁通常在几毫秒内释放。有界重试在任何平台上都足够便宜。
     */
    static boolean isTransientRenameError(Throwable error) {
        return FsError.is(error, FsError.Code.Busy);
    }

    // ---------------------------------------------------------------- 校验

    static final class Issue {
        final String message;
        final List<Object> path;
        /** 问题报告为重复的 id。 */
        final String duplicate;

        Issue(String message, List<Object> path, String duplicate) {
            this.message = message;
            this.path = path;
            this.duplicate = duplicate;
        }

        Issue(String message, List<Object> path) {
            this(message, path, null);
        }
    }

    /** {@code value} 是否为可读取条目或补丁的对象。 */
    static boolean isObject(Object value) {
        return value instanceof Map;
    }

    static List<Object> concat(List<Object> prefix, Object... more) {
        List<Object> out = new ArrayList<>(prefix);
        Collections.addAll(out, more);
        out.removeAll(Collections.singleton(null));
        return out;
    }

    /** 条目（成员包含在内）中不是对象的路径。 */
    @SuppressWarnings("unchecked")
    static List<List<Object>> findInvalidEntries(List<?> entries, List<Object> prefix) {
        List<List<Object>> out = new ArrayList<>();
        for (int index = 0; index < entries.size(); index++) {
            Object options = entries.get(index);
            if (!isObject(options)) {
                out.add(concat(prefix, index));
                continue;
            }
            List<Map<String, Object>> list = Journal.members((Map<String, Object>) options);
            if (list != null) out.addAll(findInvalidEntries(list, concat(prefix, index, "config")));
        }
        return out;
    }

    /** 校验一组条目（成员包含在内）；{@code seen} 为在它之前出现过的 id。 */
    static List<Issue> validateTree(List<?> tree, List<Object> prefix, Set<String> seen) {
        List<Issue> issues = new ArrayList<>();
        for (int index = 0; index < tree.size(); index++) {
            Object item = tree.get(index);
            List<Object> path = concat(prefix, index);
            for (Schema.Issue issue : Spec.validateSpecConfig(item)) {
                if (!issue.path.isEmpty() && "id".equals(issue.path.get(0))) continue;
                issues.add(new Issue(issue.message, concat(path, issue.path.toArray())));
            }
            if (!isObject(item)) continue;
            Map<String, Object> options = asMap(item);
            Object id = options.get("id");
            if (!(id instanceof String) || ((String) id).isEmpty()) {
                issues.add(new Issue("id is required", concat(path, "id")));
            } else if (seen.contains(id)) {
                issues.add(new Issue("duplicate id \"" + id + "\"", concat(path, "id"), (String) id));
            } else {
                seen.add((String) id);
            }
            if (!Journal.GROUP_NAME.equals(options.get("name"))) continue;
            List<Map<String, Object>> children = Journal.members(options);
            if (children == null) {
                issues.add(new Issue("config of a group must be a !!raw array", concat(path, "config")));
            } else {
                issues.addAll(validateTree(children, concat(path, "config"), seen));
            }
        }
        return issues;
    }

    static List<Issue> validateTree(List<?> tree) {
        return validateTree(tree, new ArrayList<>(), new HashSet<>());
    }

    /** 校验 {@code patches} 的条目列表（作为一个来源）；路径相对于 {@code patches}。 */
    static List<Issue> validatePatches(Object patches) {
        if (!(patches instanceof List)) return Collections.singletonList(new Issue("patches must be an array", new ArrayList<>()));
        List<Issue> issues = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        List<?> list = (List<?>) patches;
        for (int index = 0; index < list.size(); index++) {
            Object patch = list.get(index);
            if (!isObject(patch)) {
                issues.add(new Issue("patch must be an object", Collections.singletonList((Object) index)));
                continue;
            }
            Object insert = asMap(patch).get("insert");
            if (insert == null) continue;
            if (!(insert instanceof List)) {
                issues.add(new Issue("insert must be an array", concat(new ArrayList<>(), index, "insert")));
                continue;
            }
            issues.addAll(validateTree((List<?>) insert, concat(new ArrayList<>(), index, "insert"), seen));
        }
        return issues;
    }

    /** {@code path} 上的条目，从最外层开始，附带每层之后 {@code path} 的下标。 */
    static final class Chain {
        final Map<String, Object> options;
        final int end;

        Chain(Map<String, Object> options, int end) {
            this.options = options;
            this.end = end;
        }
    }

    static List<Chain> entriesOn(List<?> tree, List<Object> path) {
        List<Chain> chain = new ArrayList<>();
        List<?> list = tree;
        for (int i = 0; list != null && i + 1 < path.size() && path.get(i) instanceof Integer; i += 2) {
            int index = (Integer) path.get(i);
            if (index >= list.size() || !isObject(list.get(index))) break;
            Map<String, Object> options = asMap(list.get(index));
            chain.add(new Chain(options, i + 1));
            if (!"config".equals(path.get(i + 1))) break;
            list = Journal.members(options);
        }
        return chain;
    }

    /**
     * 让每个分组条目拥有自己的成员列表。YAML 的别名在各处共享同一个列表，
     * 而每个出现处是分别编辑的。
     */
    static void separateMembers(List<Map<String, Object>> list, Set<List<?>> seen) {
        for (Map<String, Object> options : list) {
            List<Map<String, Object>> children = Journal.members(options);
            if (children == null) continue;
            if (seen.contains(children)) {
                children = Journal.listCast(Journal.clone(children));
                options.put("config", new RawValue(children));
            }
            seen.add(children);
            separateMembers(children, seen);
        }
    }

    static void separateMembers(List<Map<String, Object>> list) {
        separateMembers(list, Collections.newSetFromMap(new IdentityHashMap<List<?>, Boolean>()));
    }

    /** {@code path} 处的值，进入 {@code RawValue} 包装。 */
    static Object valueAt(Object data, List<Object> path) {
        Object node = data;
        for (Object key : path) {
            if (Expression.isRawValue(node) && !"__rawValue".equals(key)) node = Expression.rawValue(node);
            node = node instanceof Map ? ((Map<?, ?>) node).get(key) : null;
        }
        return node;
    }

    static Map<String, Object> mergeOptions(Map<String, Object> options, Map<String, Object> patch) {
        Map<String, Object> result = new LinkedHashMap<>(options);
        for (Map.Entry<String, Object> entry : patch.entrySet()) {
            if (entry.getValue() == null) {
                result.remove(entry.getKey());
            } else {
                result.put(entry.getKey(), entry.getValue());
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> asEntries(Object value) {
        return (List<Map<String, Object>>) value;
    }

    static <T> CompletableFuture<T> failed(Throwable error) {
        CompletableFuture<T> future = new CompletableFuture<>();
        future.completeExceptionally(error);
        return future;
    }

    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "cordis-include-timer");
        thread.setDaemon(true);
        return thread;
    });

    static CompletableFuture<Void> sleep(long millis) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        TIMER.schedule(() -> future.complete(null), millis, TimeUnit.MILLISECONDS);
        return future;
    }

    /** 本文件中的一个位置，或外层文件中本 include 的声明里的位置。 */
    static final class Route {
        final boolean outer;
        final List<Object> path;

        Route(boolean outer, List<Object> path) {
            this.outer = outer;
            this.path = path;
        }
    }

    // ---------------------------------------------------------------- 配置

    /** 配置。 */
    public static final class Config {
        /** YAML 或 JSON 配置文件的路径，相对 {@code ctx.std.fs.baseUrl} 解析。 */
        public String path;
        /** 配置文件不存在时写到磁盘的初始声明。 */
        public List<Map<String, Object>> initial;
        /** 叠加在文件声明之上、不修改文件本身的补丁。 */
        public List<Map<String, Object>> patches;
        /** 记录组件的生命周期转换（{@code apply}、{@code reload}、{@code unload}）。 */
        public Boolean logger;
        /** 监视配置文件的外部改动并自动协调。 */
        public Boolean watch;

        @SuppressWarnings("unchecked")
        public static Config from(Object value) {
            if (value instanceof Config) return (Config) value;
            Map<String, Object> map = asMap(value);
            Config config = new Config();
            config.path = (String) map.get("path");
            config.initial = map.get("initial") == null ? null : Journal.listCast(map.get("initial"));
            config.patches = map.get("patches") == null ? null : Journal.listCast(map.get("patches"));
            config.logger = (Boolean) map.get("logger");
            config.watch = (Boolean) map.get("watch");
            return config;
        }
    }

    public static Component component() {
        return new Component() {
            Include instance;

            @Override
            public boolean isConstructor() {
                return true;
            }

            @Override
            public Object create(Context ctx, Object config) {
                instance = new Include(ctx, Config.from(config));
                // 停止时在写入待处理的改动之后卸载根分组
                ctx.effect(() -> (cordis.core.Disposable) () -> instance.stop(), "include");
                return instance;
            }

            /** 对应 {@code [Service.init]()}：初始读取完成之前 fiber 不会就绪。 */
            @Override
            public Object apply(Context ctx, Object config) {
                return instance.start();
            }

            @Override
            public String name() {
                return "include";
            }
        };
    }

    // ---------------------------------------------------------------- 状态

    /** 宿主上下文，其 {@code std:fs} 相对配置文件的目录解析。 */
    public final Context ctx;
    /** 被包含的配置文件解析后的位置。 */
    public final Url url;
    private final String filename;
    private final String type;

    /** 最后一次读到或写下的文件状态。 */
    private Snapshot cache;
    /** 尚未到达文件的改动。 */
    private Map<String, Journal.JournalRecord> journal = new LinkedHashMap<String, Journal.JournalRecord>();
    /** 正在写入的改动；成功时并入 {@code cache}，失败时退回 {@code journal}。 */
    private Map<String, Journal.JournalRecord> _writing;
    /** 最后一次接受的有效树，及其所有者索引与构建它的补丁。 */
    private Applied _applied;

    private static final class Applied {
        final List<Map<String, Object>> tree;
        final Patch.PatchIndex index;
        final List<Map<String, Object>> patches;

        Applied(List<Map<String, Object>> tree, Patch.PatchIndex index, List<Map<String, Object>> patches) {
            this.tree = tree;
            this.index = index;
            this.patches = patches;
        }
    }

    private boolean dirtyRead = false;
    private boolean dirtyWrite = false;
    private CompletableFuture<Void> _draining;
    private int _seq = 0;
    /** {@code stop()} 已开始，根分组不再被协调。 */
    private boolean _disposed = false;

    private Fiber<?> _rootFiber;
    /** 根分组的每次更新都会递增。 */
    private int _revision = 0;
    /** 活着的声明：id → 该 id 当前的 {@link Spec}。 */
    private final Map<String, Spec> _specs = new LinkedHashMap<>();
    /** 正在卸载的声明的任务，结束后移除。 */
    private final Set<CompletableFuture<Void>> _dying = Collections.newSetFromMap(new IdentityHashMap<CompletableFuture<Void>, Boolean>());

    protected Config config;

    // ---------------------------------------------------------------- 构造

    public Include(Context ctx, Config config) {
        this.config = config;
        Fs fs = (Fs) ctx.get("std:fs");
        this.url = fs.resolve(config.path);
        this.filename = "file:".equals(url.protocol) ? filePath(url) : url.href();
        String ext = extname(url.pathname());
        if (!TYPES.containsKey(ext)) throw new IllegalArgumentException("extension \"" + ext + "\" not supported");
        this.type = TYPES.get(ext);
        // 放在 fiber 的上下文上，使 `fiber.ctx[Spec.hostKey]` 读到它
        ctx.setProperty(Spec.hostKey, this);
        Map<String, Object> intercept = new LinkedHashMap<>();
        intercept.put("baseUrl", Url.resolve(".", url).href());
        this.ctx = ctx.intercept("std:fs", intercept);

        ctx.fiber().on("update", args -> {
            Config next = Config.from(args[1]);
            if (!Objects.equals(next.path, this.config.path) || !Objects.equals(next.watch, this.config.watch)) {
                return ((Supplier<?>) args[2]).get();
            }
            this.config = next;
            List<Map<String, Object>> patches = next.patches == null ? new ArrayList<>() : next.patches;
            if (!Expression.deepEqual(patches, _applied == null ? new ArrayList<>() : _applied.patches)) _scheduleApply(patches);
            return null;
        });

        if (Boolean.TRUE.equals(config.watch)) {
            fsOf(this.ctx).watch(url).onChange(u -> {
                refresh();
            });
        }
    }

    static String filePath(Url url) {
        try {
            return new java.net.URI(url.href()).getPath();
        } catch (java.net.URISyntaxException e) {
            return url.pathname();
        }
    }

    static String extname(String pathname) {
        String name = pathname.substring(pathname.lastIndexOf('/') + 1);
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot);
    }

    static Fs fsOf(Context ctx) {
        return (Fs) ctx.get("std:fs");
    }

    private Logger serviceLogger() {
        Object logger = ctx.get("std:logger");
        if (logger instanceof LoggerApi) {
            try {
                return ((LoggerApi) logger).get("include");
            } catch (Throwable error) {
                return null;
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- 生命周期

    /** 启动：校验补丁、读取文件、建立根分组。对应 TS 的 `[Service.init]`。 */
    public CompletableFuture<Void> start() {
        List<ConfigIssue> issues = _checkPatches(config.patches == null ? new ArrayList<>() : config.patches);
        if (!issues.isEmpty()) return failed(new ConfigFileError(Stage.validate, filename, null, issues));
        return _readInitial().thenCompose(v -> {
            // 初始读取期间文件被改动
            if (dirtyRead) _drain();
            Fiber<?> fiber = this.ctx.use(Group.component(), new ArrayList<>());
            this.ctx.fiber().leak(() -> fiber.dispose());
            _rootFiber = fiber;
            _scheduleApply(null);
            return CompletableFuture.<Void>completedFuture(null);
        });
    }

    public CompletableFuture<Void> stop() {
        _disposed = true;
        // 为失败的写入留在日志里的改动做最后一次尝试
        if (!journal.isEmpty()) {
            dirtyWrite = true;
            _drain();
        }
        return flush().thenCompose(v -> _rootFiber == null ? CompletableFuture.<Void>completedFuture(null) : _rootFiber.dispose());
    }

    /** 等待运行中的读写循环结束。读取失败后循环停止，待写入的改动留给下一次触发。 */
    protected CompletableFuture<Void> flush() {
        CompletableFuture<Void> result = CompletableFuture.completedFuture(null);
        while (_draining != null) {
            final CompletableFuture<Void> current = _draining;
            result = result.thenCompose(v -> current);
            if (_draining == current) break;
        }
        final CompletableFuture<Void> chained = result;
        return chained.thenCompose(v -> _draining == null ? CompletableFuture.<Void>completedFuture(null) : flush());
    }

    /** 重新读取文件，协调树，并等待读写循环结束。 */
    public CompletableFuture<Void> refresh() {
        dirtyRead = true;
        // 初始读取完成前，读取留给 `start()`
        if (cache != null) _drain();
        return flush();
    }

    // ---------------------------------------------------------------- SpecHost

    @Override
    public Context ctx() {
        return ctx;
    }

    @Override
    public SourceLocation locate(Spec spec, List<Object> path, Integer offset) {
        String id = spec.config.id();
        if (id == null || _specs.get(id) != spec || cache == null || _applied == null) return null;
        // 运行时改动的值尚未写到任何地方
        for (Map<String, Journal.JournalRecord> j : new Map[] {_writing, journal}) {
            if (j == null) continue;
            Journal.JournalRecord record = j.get(id);
            if (record instanceof Journal.Remove) return null;
            if (!path.isEmpty() && record instanceof Journal.Upsert && ((Journal.Upsert) record).changes.containsKey(String.valueOf(path.get(0)))) return null;
        }
        Route route = _route(id, path, cache.data, _applied.patches, _applied.index);
        return route == null ? null : _at(route, cache, offset);
    }

    @Override
    public void report(String type, Fiber<?> fiber, Spec spec) {
        if (!Boolean.TRUE.equals(config.logger) || Journal.GROUP_NAME.equals(spec.config.name())) return;
        Logger logger = serviceLogger();
        if (logger != null) logger.info("%s component %C", type, spec.config.name());
    }

    @Override
    public void commit(Spec spec, Map<String, Object> patch) {
        String id = spec.config.id();
        if (id == null || _specs.get(id) != spec) return;
        Journal.FlatEntry flat = _flatten().get(id);
        if (flat == null) return;
        Journal.Upsert upsert = new Journal.Upsert();
        upsert.created = false;
        upsert.changes.putAll(patch);
        Journal.merge(journal, id, upsert);
        _commit();
    }

    @Override
    public void attach(Spec spec) {
        String id = spec.config.id();
        if (id != null && _owns(spec)) _specs.put(id, spec);
    }

    @Override
    public void detach(Spec spec, CompletableFuture<Void> task) {
        String id = spec.config.id();
        if (id != null && _specs.get(id) == spec) _specs.remove(id);
        synchronized (_dying) {
            _dying.add(task);
        }
        task.whenComplete((v, e) -> {
            synchronized (_dying) {
                _dying.remove(task);
            }
        });
    }


    /**
     * 等待读写循环结束、根分组没有待处理的更新、正在卸载的声明卸载完毕，
     * 并且每个当前声明在树不再变化的最后一轮里稳定下来。以当前声明的失败拒绝。
     */
    @Override
    public CompletableFuture<Void> settle() {
        return settleOnce().thenCompose(ok -> ok ? CompletableFuture.<Void>completedFuture(null) : settle());
    }

    /** 一轮检查；返回是否已稳定（{@code false} 时应再来一轮）。 */
    private CompletableFuture<Boolean> settleOnce() {
        return flush().thenCompose(v -> {
            final Fiber<?> root = _rootFiber;
            if (root != null && root.inertia() != null) return root.inertia().handle((r, e) -> Boolean.FALSE);
            CompletableFuture<?>[] dying;
            synchronized (_dying) {
                dying = _dying.toArray(new CompletableFuture[0]);
            }
            if (dying.length > 0) return CompletableFuture.allOf(dying).handle((r, e) -> Boolean.FALSE);
            final int revision = _revision;
            final List<Spec> specs = new ArrayList<>(_specs.values());
            List<CompletableFuture<Fiber.Snapshot>> futures = new ArrayList<>();
            for (Spec spec : specs) futures.add(spec.settle());
            final CompletableFuture<Void> all = CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
            return all.handle((r, e) -> null).thenCompose(v2 -> {
                boolean dyingNow;
                synchronized (_dying) {
                    dyingNow = !_dying.isEmpty();
                }
                if (_draining != null || (root != null && root.inertia() != null) || dyingNow || _revision != revision) {
                    return CompletableFuture.completedFuture(Boolean.FALSE);
                }
                List<Spec> current = new ArrayList<>(_specs.values());
                if (current.size() != specs.size()) return CompletableFuture.completedFuture(Boolean.FALSE);
                for (Spec spec : current) {
                    if (!specs.contains(spec) || spec.inertia() != null) return CompletableFuture.completedFuture(Boolean.FALSE);
                }
                List<Throwable> errors = new ArrayList<>();
                for (CompletableFuture<Fiber.Snapshot> future : futures) {
                    Fiber.Snapshot snapshot = future.getNow(null);
                    if (snapshot != null && snapshot.state == Fiber.State.FAILED && snapshot.reason != null) errors.add(snapshot.reason);
                }
                if (!errors.isEmpty()) {
                    RuntimeException error = new RuntimeException(errors.size() + " of " + specs.size() + " specs failed");
                    for (Throwable reason : errors) error.addSuppressed(reason);
                    if (errors.size() == 1) error.initCause(errors.get(0));
                    return failed(error).thenApply(r -> Boolean.FALSE);
                }
                return CompletableFuture.completedFuture(Boolean.TRUE);
            });
        });
    }

    // ---------------------------------------------------------------- 编辑

    /** 按 id 返回活着的 {@link Spec}，不存在时为 {@code null}。 */
    public Spec resolve(String id) {
        return _specs.get(id);
    }

    /** 向配置里添加一个新声明，协调运行时树并安排文件写入，返回分配的 id。 */
    public String create(Map<String, Object> config, String parent, double position) {
        Object id = config.get("id");
        String assigned = id instanceof String && !((String) id).isEmpty() ? (String) id : _generateId();
        Map<String, Object> options = new LinkedHashMap<>(config);
        options.put("id", assigned);
        _validate(options, parent, true);
        Journal.Upsert upsert = new Journal.Upsert();
        upsert.created = true;
        upsert.parent = parent;
        upsert.position = position;
        for (Map.Entry<String, Object> entry : options.entrySet()) {
            if (!"id".equals(entry.getKey())) upsert.changes.put(entry.getKey(), entry.getValue());
        }
        Journal.merge(journal, assigned, upsert);
        _commit();
        return assigned;
    }

    public String create(Map<String, Object> config) {
        return create(config, null, Double.POSITIVE_INFINITY);
    }

    public String create(Map<String, Object> config, String parent) {
        return create(config, parent, Double.POSITIVE_INFINITY);
    }

    /** 按 id 修补已有的声明（可移动到 {@code parent} 的 {@code position}），协调运行时树并安排文件写入。 */
    public void update(String id, Map<String, Object> patch, Object parent, double position) {
        Journal.FlatEntry flat = _flatten().get(id);
        if (flat == null) throw new IllegalArgumentException("cannot resolve declaration " + id);
        Map<String, Object> options = mergeOptions(flat.options, patch);
        _validate(options, parent == UNDEFINED ? flat.parent : (String) parent, false);
        Journal.Upsert upsert = new Journal.Upsert();
        upsert.created = false;
        upsert.parent = parent == UNDEFINED ? Journal.UNDEFINED : parent;
        upsert.position = parent == UNDEFINED ? flat.position : position;
        upsert.changes.putAll(Journal.diffOptions(flat.options, options));
        Journal.merge(journal, id, upsert);
        _commit();
    }

    public void update(String id, Map<String, Object> patch) {
        update(id, patch, UNDEFINED, Double.POSITIVE_INFINITY);
    }

    /** 删除给定 id 的声明，协调运行时树并安排文件写入。 */
    public void remove(String id) {
        if (!_flatten().containsKey(id)) throw new IllegalArgumentException("cannot resolve declaration " + id);
        Journal.merge(journal, id, Journal.Remove.INSTANCE);
        _commit();
    }

    // ---------------------------------------------------------------- 内部：协调

    private static final Object UNDEFINED = Journal.UNDEFINED;

    private void _commit() {
        _scheduleApply(null);
        dirtyWrite = true;
        _drain();
    }

    private Map<String, Journal.FlatEntry> _flatten() {
        return Journal.flatten(_applied == null ? new ArrayList<Map<String, Object>>() : _applied.tree);
    }

    private String _generateId() {
        Map<String, Journal.FlatEntry> flat = _flatten();
        while (true) {
            String id = String.format("%08x", (long) (Math.random() * 4294967296L) & 0xffffffffL);
            if (!flat.containsKey(id) && !journal.containsKey(id)) return id;
        }
    }

    private void _validate(Map<String, Object> options, String parent, boolean created) {
        Map<String, Journal.FlatEntry> flat = _flatten();
        List<Issue> issues = new ArrayList<>();
        for (Issue issue : validateTree(Collections.singletonList(options))) {
            issues.add(new Issue(issue.message, issue.path.subList(1, issue.path.size())));
        }
        String id = (String) options.get("id");
        if (issues.isEmpty()) {
            for (String each : Journal.flatten(Collections.singletonList(options)).keySet()) {
                Journal.FlatEntry existing = flat.get(each);
                if (existing == null) continue;
                // 条目自身，以及留在它里面的成员
                if (!created && (each.equals(id) || _isWithin(flat, each, id))) continue;
                List<Object> prefix = Journal.findEntry(Collections.singletonList(options), each);
                issues.add(new Issue("duplicate id \"" + each + "\"", concat(prefix.subList(1, prefix.size()), "id")));
            }
        }
        if (!issues.isEmpty()) {
            List<Schema.Issue> schema = new ArrayList<>();
            for (Issue issue : issues) schema.add(new Schema.Issue(issue.message, issue.path.toArray()));
            throw new Errors.ValidationError(schema);
        }
        if (parent == null) return;
        Journal.FlatEntry group = flat.get(parent);
        if (group == null || Journal.members(group.options) == null) throw new IllegalArgumentException("cannot resolve group " + parent);
        if (!created && (parent.equals(id) || _isWithin(flat, parent, id))) {
            throw new IllegalArgumentException("cannot transfer " + id + " into itself");
        }
    }

    /** 条目 {@code id} 是否为 {@code ancestor} 的成员，直接或间接。 */
    private boolean _isWithin(Map<String, Journal.FlatEntry> flat, String id, String ancestor) {
        Journal.FlatEntry entry = flat.get(id);
        for (String parent = entry == null ? null : entry.parent; parent != null; parent = flat.get(parent) == null ? null : flat.get(parent).parent) {
            if (parent.equals(ancestor)) return true;
        }
        return false;
    }

    /** {@code spec} 是由根分组，或已注册的分组条目的分组创建的。 */
    private boolean _owns(Spec spec) {
        Fiber<?> parent = spec.ctx.fiber().parent.fiber();
        if (parent == _rootFiber) return true;
        Spec group = (Spec) parent.ctx.property(Spec.key);
        return group != null && Journal.GROUP_NAME.equals(group.config.name()) && _specs.get(group.config.id()) == group;
    }

    /**
     * 用接受的输入协调根分组。给定 {@code patches} 时先试着用它替换已接受的补丁，
     * 被拒绝时保留已接受的输入。返回根分组是否被更新。
     */
    private boolean _scheduleApply(List<Map<String, Object>> patches) {
        if (_disposed || cache == null || _rootFiber == null) return false;
        if (patches != null && _logIssues(_checkPatches(patches))) return false;
        List<Map<String, Object>> input = patches != null ? patches
                : _applied != null ? _applied.patches
                : config.patches != null ? config.patches : new ArrayList<Map<String, Object>>();
        Patch.PatchResult result = Patch.applyPatches(cache.data, input);
        List<Map<String, Object>> data = result.data;
        Patch.PatchIndex index = result.index;
        if (_writing != null) Journal.applyJournal(data, _writing, (i, k) -> true, this::warn);
        List<Map<String, Object>> tree = Journal.listCast(Journal.clone(data));
        Journal.applyJournal(tree, journal, (i, k) -> true, this::warn);
        if (patches != null && _logIssues(_checkTree(tree, index, "patches", cache, input))) return false;
        _applied = new Applied(tree, index, input);
        _revision += 1;
        _rootFiber.update(tree);
        return true;
    }

    private void warn(String message, Object... args) {
        Logger logger = serviceLogger();
        if (logger != null) logger.warn(message, args);
    }

    /** 校验 {@code patches} 的条目列表（3.8 第 1 步）。 */
    private List<ConfigIssue> _checkPatches(List<Map<String, Object>> patches) {
        List<ConfigIssue> out = new ArrayList<>();
        for (Issue issue : validatePatches(patches)) {
            out.add(new ConfigIssue(issue.message, _at(new Route(true, issue.path), cache, null)));
        }
        return out;
    }

    /** 校验一棵各来源自身有效的有效树（3.8 第 2 步）。 */
    private List<ConfigIssue> _checkTree(List<Map<String, Object>> tree, Patch.PatchIndex index, String newcomer, Snapshot snapshot,
            List<Map<String, Object>> patches) {
        List<ConfigIssue> out = new ArrayList<>();
        for (Issue issue : validateTree(tree)) {
            Route route = null;
            if (issue.duplicate != null) {
                // 定位到被检查输入中出现的位置
                if ("file".equals(newcomer)) {
                    List<Object> prefix = Journal.findEntry(snapshot.data, issue.duplicate);
                    if (prefix != null) route = new Route(false, concat(prefix, "id"));
                } else {
                    // 最后挂载的出现处，即补丁里写的那一个
                    Patch.EntryOwner owner = index.entry(issue.duplicate);
                    if (owner instanceof Patch.EntryOwner.Embedded) {
                        Patch.EntryOwner.Embedded embedded = (Patch.EntryOwner.Embedded) owner;
                        List<Map<String, Object>> list = Patch.embeddedList(patches, embedded);
                        List<Object> prefix = list == null ? null : Journal.findEntry(list, issue.duplicate);
                        if (prefix != null) route = new Route(true, concat(concat(new ArrayList<Object>(), embedded.index, embedded.key), prefix.toArray()));
                    }
                }
            } else {
                // 最近的带 id 的条目，以及其内的路径
                Chain anchor = null;
                for (Chain chain : entriesOn(tree, issue.path)) {
                    Object id = chain.options.get("id");
                    if (id instanceof String && !((String) id).isEmpty()) anchor = chain;
                }
                if (anchor != null) {
                    String id = (String) anchor.options.get("id");
                    route = _route(id, issue.path.subList(anchor.end, issue.path.size()), snapshot.data, patches, index);
                }
            }
            out.add(new ConfigIssue(issue.message, route == null ? null : _at(route, snapshot, null)));
        }
        return out;
    }

    /** 记录 {@code issues} 并返回 {@code true}，没有问题时返回 {@code false}。 */
    private boolean _logIssues(List<ConfigIssue> issues) {
        if (issues.isEmpty()) return false;
        Logger logger = serviceLogger();
        if (logger != null) logger.error(new ConfigFileError(Stage.validate, filename, null, issues));
        return true;
    }

    /** 条目 {@code id} 在 {@code path} 处的值写在哪里。 */
    private Route _route(String id, List<Object> path, List<Map<String, Object>> data, List<Map<String, Object>> patches, Patch.PatchIndex index) {
        Patch.EntryOwner owner = path.isEmpty() ? index.entry(id) : index.key(id, String.valueOf(path.get(0)));
        if (owner instanceof Patch.EntryOwner.PatchOwner) {
            return new Route(true, concat(concat(new ArrayList<Object>(), ((Patch.EntryOwner.PatchOwner) owner).index), path.toArray()));
        }
        if (owner instanceof Patch.EntryOwner.Embedded) {
            Patch.EntryOwner.Embedded embedded = (Patch.EntryOwner.Embedded) owner;
            List<Map<String, Object>> list = Patch.embeddedList(patches, embedded);
            List<Object> prefix = list == null ? null : Journal.findEntry(list, id);
            if (prefix == null) return null;
            List<Object> out = concat(concat(new ArrayList<Object>(), embedded.index, embedded.key), prefix.toArray());
            out.addAll(path);
            return new Route(true, out);
        }
        List<Object> prefix = Journal.findEntry(data, id);
        return prefix == null ? null : new Route(false, concat(prefix, path.toArray()));
    }

    /** 一个路由的位置；进入外层声明的路由由外层宿主定位。 */
    private SourceLocation _at(Route route, Snapshot snapshot, Integer offset) {
        if (route.outer) {
            Spec outer = (Spec) ctx.property(Spec.key);
            if (outer == null || outer.host == null) return null;
            List<Object> path = concat(concat(new ArrayList<Object>(), "config", "patches"), route.path.toArray());
            return outer.host.locate(outer, path, offset);
        }
        if (snapshot == null) return null;
        Yaml.Syntax syntax = syntaxOf(snapshot);
        if (offset == null) {
            Integer range = Yaml.seek(syntax, route.path);
            return range == null ? null : _locate(syntax, range);
        }
        Object expr = valueAt(snapshot.data, route.path);
        if (!Expression.isJsExpr(expr)) return null;
        Integer position = Yaml.seekExpr(syntax, route.path, Expression.jsExpr(expr), offset);
        return position == null ? null : _locate(syntax, position);
    }

    private static Yaml.Syntax syntaxOf(Snapshot snapshot) {
        if (snapshot.syntax == null) snapshot.syntax = Yaml.parse(snapshot.content);
        return snapshot.syntax;
    }

    private SourceLocation _locate(Yaml.Syntax syntax, int offset) {
        int[] pos = Yaml.linePos(syntax.content, offset);
        return new SourceLocation(filename, pos[0], pos[1]);
    }

    // ---------------------------------------------------------------- 内部：读写

    private CompletableFuture<Void> _readInitial() {
        return _read().handle((v, error) -> error).thenCompose(error -> {
            Throwable failure = error == null ? null : Errors.unwrap(error);
            // 读取失败的包装错误以文件系统的错误为原因
            Throwable cause = failure instanceof ConfigFileError && ((ConfigFileError) failure).stage == Stage.read ? failure.getCause() : null;
            if (failure != null && !isNotFound(cause)) return failed(failure);
            if (failure == null) return CompletableFuture.<Void>completedFuture(null);
            // 仅缺失的文件回退到 `initial`
            if (config.initial == null) return failed(new IllegalArgumentException("config file not found: " + filename));
            return _writeText(dump(Journal.clone(config.initial)), null).thenCompose(w -> _read());
        });
    }

    private void _drain() {
        if (_draining != null) return;
        // 先占位再启动：循环可能同步跑完，之后的改动会开始新的循环
        final CompletableFuture<Void> handle = new CompletableFuture<>();
        _draining = handle;
        CompletableFuture.completedFuture(null).thenCompose(v -> step()).whenComplete((r, e) -> {
            if (e != null) warn0(Errors.unwrap(e));
            _draining = null;
            handle.complete(null);
        });
    }

    private CompletableFuture<Void> step() {
        if (dirtyRead) {
            dirtyRead = false;
            return _read().handle((v, error) -> error).thenCompose(error -> {
                if (error == null) return step();
                // 用户编辑时半写的文件是常态，因此只警告。文件状态未知时没有可以安全写入的内容：
                // 除非另有读取待做，否则在此停止，并保留 `dirtyWrite` 给下一次触发。
                warn0(Errors.unwrap(error));
                if (dirtyRead) return step();
                return CompletableFuture.<Void>completedFuture(null);
            });
        }
        if (dirtyWrite) {
            dirtyWrite = false;
            return _write().handle((v, error) -> error).thenCompose(error -> {
                if (error != null) {
                    Logger logger = serviceLogger();
                    if (logger != null) logger.error(Errors.unwrap(error));
                }
                return step();
            });
        }
        return CompletableFuture.completedFuture(null);
    }

    private void warn0(Throwable error) {
        Logger logger = serviceLogger();
        if (logger != null) logger.warn(error);
    }

    private CompletableFuture<Void> _read() {
        Fs fs = fsOf(ctx);
        return fs.file(url).text().thenCompose(content -> {
            if (cache != null && content.equals(cache.content)) return CompletableFuture.<Void>completedFuture(null);
            final Snapshot snapshot;
            try {
                snapshot = parse(content);
            } catch (ConfigFileError error) {
                return failed(error);
            }
            return _accept(snapshot);
        }).exceptionally(e -> {
            Throwable error = Errors.unwrap(e);
            if (error instanceof ConfigFileError) throw new CompletionException(error);
            throw new CompletionException(new ConfigFileError(Stage.read, filename, error));
        });
    }

    /** 把文本解析为条目；失败以 {@link ConfigFileError} 报告。 */
    private Snapshot parse(String content) {
        Object data;
        Yaml.Syntax syntax;
        if ("application/yaml".equals(type)) {
            try {
                syntax = Yaml.parse(content);
            } catch (Yaml.Error error) {
                List<ConfigIssue> issues = new ArrayList<>();
                for (Yaml.Issue issue : error.issues) issues.add(new ConfigIssue(issue.message, _locate(content, issue.position)));
                throw new ConfigFileError(Stage.parse, filename, null, issues);
            }
            data = Yaml.toJS(syntax.document);
        } else {
            try {
                data = Json.parse(content);
            } catch (Json.Error error) {
                String message = error.getMessage();
                int at = message.indexOf(" in JSON at position ");
                if (at > 0) message = message.substring(0, at);
                int position = error.position < 0 ? content.length() : error.position;
                throw new ConfigFileError(Stage.parse, filename, null,
                        Collections.singletonList(new ConfigIssue(message, _locate(content, position))));
            }
            syntax = null;
        }
        if (!(data instanceof List)) {
            // 空文件、`null` 或被截断的文件（编辑中途的常态）解析为非数组，
            // 因此每种非数组的形状都在这里作为一个“文件无效”的信号被拒绝。
            String message = "config file must be a top-level array";
            Integer range = dataRange(content);
            if (range == null) throw new ConfigFileError(Stage.validate, filename, new IllegalArgumentException(message));
            throw new ConfigFileError(Stage.validate, filename, null,
                    Collections.singletonList(new ConfigIssue(message, _locate(content, range))));
        }
        return new Snapshot(content, asEntries(data), syntax);
    }

    /** 非数组文档在文本中的范围起点；无法解析时为 {@code null}。 */
    private static Integer dataRange(String content) {
        try {
            Yaml.Syntax parsed = Yaml.parse(content);
            return Yaml.seek(parsed, new ArrayList<Object>());
        } catch (Yaml.Error error) {
            return null;
        }
    }

    private SourceLocation _locate(String content, int offset) {
        int[] pos = Yaml.linePos(content, offset);
        return new SourceLocation(filename, pos[0], pos[1]);
    }

    /** 文本已解析：校验、与日志协调，并接受为当前快照。 */
    private CompletableFuture<Void> _accept(Snapshot snapshot) {
        final List<Map<String, Object>> data = snapshot.data;
        List<List<Object>> invalid = findInvalidEntries(data, new ArrayList<Object>());
        if (!invalid.isEmpty()) {
            List<ConfigIssue> issues = new ArrayList<>();
            for (List<Object> path : invalid) {
                issues.add(new ConfigIssue("entry must be an object", _at(new Route(false, path), snapshot, null)));
            }
            return failed(new ConfigFileError(Stage.validate, filename, null, issues));
        }
        separateMembers(data);
        // 第 1 步：文件自身
        List<Issue> fileIssues = validateTree(data);
        if (!fileIssues.isEmpty()) {
            List<ConfigIssue> issues = new ArrayList<>();
            for (Issue issue : fileIssues) {
                issues.add(new ConfigIssue(issue.message, _at(new Route(false, issue.path), snapshot, null)));
            }
            return failed(new ConfigFileError(Stage.validate, filename, null, issues));
        }
        // 第 2 步：补丁之后的树
        List<Map<String, Object>> patches = _applied != null ? _applied.patches : config.patches != null ? config.patches : new ArrayList<Map<String, Object>>();
        Patch.PatchResult result = Patch.applyPatches(data, patches);
        List<Map<String, Object>> tree = result.data;
        List<ConfigIssue> treeIssues = _checkTree(tree, result.index, "file", snapshot, patches);
        if (!treeIssues.isEmpty()) return failed(new ConfigFileError(Stage.validate, filename, null, treeIssues));
        if (cache != null) {
            // 第 3 步：与在它之前到达的改动协调，文件胜出
            final Patch.PatchIndex index = result.index;
            List<Journal.Conflict> conflicts = Journal.reconcile(journal, Journal.flatten(cache.data), Journal.flatten(data), (id, key) -> index.fileOwned(id, key));
            for (Journal.Conflict conflict : conflicts) {
                warn("config conflict in %C: entry %C %s; file wins", filename, conflict.id, conflict.reason);
            }
        }
        cache = snapshot;
        _scheduleApply(null);
        if (!journal.isEmpty()) dirtyWrite = true;
        return CompletableFuture.completedFuture(null);
    }

    /** 文件的当前文本；不存在时为 {@code null}。 */
    private CompletableFuture<String> _readText() {
        return fsOf(ctx).file(url).text().exceptionally(e -> {
            if (isNotFound(Errors.unwrap(e))) return null;
            throw new CompletionException(Errors.unwrap(e));
        });
    }

    private CompletableFuture<Void> _write() {
        if (cache == null || journal.isEmpty()) return CompletableFuture.completedFuture(null);
        final Snapshot before = cache;
        return _readText().thenCompose(current -> {
            if (current == null) {
                warn("config file %C is missing, %d pending change(s) kept in memory", filename, journal.size());
                return CompletableFuture.<Void>completedFuture(null);
            }
            if (!current.equals(cache.content)) {
                // 其他人写了文件：先合并，再回来
                dirtyRead = true;
                dirtyWrite = true;
                return CompletableFuture.<Void>completedFuture(null);
            }
            final Map<String, Journal.JournalRecord> batch = _writing = journal;
            journal = new LinkedHashMap<String, Journal.JournalRecord>();
            Runnable restore = () -> {
                for (Map.Entry<String, Journal.JournalRecord> entry : journal.entrySet()) Journal.merge(batch, entry.getKey(), entry.getValue());
                journal = batch;
                _writing = null;
            };
            // 本次写入之前的文件，路由从它开始
            final List<Map<String, Object>> data = Journal.listCast(Journal.clone(before.data));
            final List<Map<String, Object>> base = _applied != null ? _applied.patches : config.patches != null ? config.patches : new ArrayList<Map<String, Object>>();
            List<Map<String, Object>> patches = Journal.listCast(Journal.clone(base));
            final boolean patched = Patch.routeJournal(batch, data, patches, this::warn);
            // 文件数据与补丁一起被接受，在批次到达两者之后
            final List<Map<String, Object>> routedPatches = patches;
            Supplier<CompletableFuture<Void>> accept = () -> {
                _writing = null;
                if (!patched) {
                    // 写入的数据可能让一个跳过了先前数据的补丁得以应用
                    _scheduleApply(null);
                    return CompletableFuture.completedFuture(null);
                }
                // 写入期间被接受的补丁更新：把批次从同一文件向它们重新路由。
                // 新补丁留下的、未写入文件的改动，批次会再写一次。
                List<Map<String, Object>> accepted = _applied != null ? _applied.patches : base;
                List<Map<String, Object>> appliedPatches = routedPatches;
                if (accepted != base) {
                    appliedPatches = Journal.listCast(Journal.clone(accepted));
                    List<Map<String, Object>> rerouted = Journal.listCast(Journal.clone(before.data));
                    Patch.routeJournal(batch, rerouted, appliedPatches, this::warn);
                    if (!Expression.deepEqual(rerouted, cache.data)) {
                        Map<String, Journal.JournalRecord> later = journal;
                        journal = new LinkedHashMap<>(batch);
                        for (Map.Entry<String, Journal.JournalRecord> entry : later.entrySet()) Journal.merge(journal, entry.getKey(), entry.getValue());
                        dirtyWrite = true;
                    }
                }
                if (_scheduleApply(appliedPatches)) _persistPatches(appliedPatches);
                return CompletableFuture.completedFuture(null);
            };
            // 文件自身没有改动
            if (Expression.deepEqual(data, cache.data)) return accept.get();
            final String text = dump(data);
            Fs fs = fsOf(ctx);
            return fs.access(url, Entry.AccessMode.write).<Throwable>handle((v, e) -> e).thenCompose(error -> {
                if (error != null) {
                    restore.run();
                    warn("config file %C is read-only, %d pending change(s) kept in memory", filename, journal.size());
                    return CompletableFuture.<Void>completedFuture(null);
                }
                return _writeText(text, cache.content).<Throwable>handle((v, e) -> e).thenCompose(writeError -> {
                    if (writeError != null) {
                        restore.run();
                        Throwable cause = Errors.unwrap(writeError);
                        if (cause instanceof StaleWriteError) {
                            dirtyRead = true;
                            dirtyWrite = true;
                            return CompletableFuture.<Void>completedFuture(null);
                        }
                        warn("failed to write config file %C, %d pending change(s) kept in memory", filename, journal.size());
                        return failed(cause);
                    }
                    cache = new Snapshot(text, data, null);
                    return accept.get();
                });
            });
        });
    }

    /** 经外层声明持久化补丁，保留 {@code patches} 的 {@code RawValue} 包装。 */
    private void _persistPatches(List<Map<String, Object>> patches) {
        Fiber<?> fiber = ctx.fiber();
        Object raw = fiber.config();
        Map<String, Object> current = raw instanceof Map ? asMap(raw) : new LinkedHashMap<>();
        Map<String, Object> next = new LinkedHashMap<>(current);
        next.put("patches", Expression.isRawValue(current.get("patches")) ? new RawValue(patches) : patches);
        fiber.update(next);
    }

    /**
     * 经临时文件与重命名写入，使读者不会看到被截断的文件。给定 {@code expected} 时，
     * 重命名（以及它的每次重试）只会在文件仍持有该内容时进行。
     */
    private CompletableFuture<Void> _writeText(String text, String expected) {
        String name = fsOf(ctx).file(url).name();
        Url tmp = Url.resolve("." + encodeComponent(name) + "." + PID + "." + (_seq++) + ".tmp", url);
        Fs fs = fsOf(ctx);
        return fs.file(tmp).write(text).thenCompose(w -> rename(tmp, expected, 0)).handle((v, e) -> e).thenCompose(error -> {
            if (error == null) return CompletableFuture.<Void>completedFuture(null);
            final Throwable cause = Errors.unwrap(error);
            return fs.remove(tmp, new Entry.RemoveOptions(false, true)).<Void>handle((r, e) -> null).thenCompose(v -> failed(cause));
        });
    }

    private CompletableFuture<Void> rename(Url tmp, String expected, int attempt) {
        CompletableFuture<Boolean> check = expected == null ? CompletableFuture.completedFuture(Boolean.FALSE)
                : _readText().thenCompose(current -> {
                    if (current != null && current.equals(expected)) return CompletableFuture.completedFuture(Boolean.FALSE);
                    return failed(new StaleWriteError());
                }).handle((ok, e) -> e != null || !Boolean.FALSE.equals(ok));
        return check.thenCompose(stale -> {
            if (stale) return failed(new StaleWriteError());
            return fsOf(ctx).rename(tmp, url).<Throwable>handle((v, e) -> e).thenCompose(error -> {
                if (error == null) return CompletableFuture.<Void>completedFuture(null);
                Throwable cause = Errors.unwrap(error);
                if (attempt >= RENAME_RETRIES || !isTransientRenameError(cause)) return failed(cause);
                return sleep(RENAME_BACKOFF * (attempt + 1)).thenCompose(v -> rename(tmp, expected, attempt + 1));
            });
        });
    }

    private static final long PID = pid();

    static long pid() {
        try {
            return Long.parseLong(java.lang.management.ManagementFactory.getRuntimeMXBean().getName().split("@")[0]);
        } catch (Exception e) {
            return 0;
        }
    }

    /** 对应 {@code encodeURIComponent}：保留 {@code A-Za-z0-9 - _ . ! ~ * ' ( )}。 */
    static String encodeComponent(String value) {
        StringBuilder out = new StringBuilder();
        byte[] bytes = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        for (byte b : bytes) {
            int c = b & 0xff;
            if (c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-' || c == '_' || c == '.' || c == '!' || c == '~'
                    || c == '*' || c == '\'' || c == '(' || c == ')') {
                out.append((char) c);
            } else {
                out.append('%').append(String.format("%02X", c));
            }
        }
        return out.toString();
    }

    /** 以 YAML 或 JSON 输出。 */
    String dump(Object data) {
        return "application/yaml".equals(type) ? Yaml.dump(data) : Json.stringify(data);
    }
}
