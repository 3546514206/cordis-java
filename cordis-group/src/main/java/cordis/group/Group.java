package cordis.group;

import cordis.core.Context;
import cordis.core.Errors;
import cordis.core.Fiber;
import cordis.core.Schema;
import cordis.spec.Expression;
import cordis.spec.Spec;
import cordis.spec.Spec.SpecConfig;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * 在上下文提供的 spec 宿主之下，用各自以 {@code id} 标识的子 spec 实现一组声明，
 * 移植自 index.ts 的 {@code Group}。
 */
public class Group {
    /** 绑定 {@link Group} 实例到其 fiber 上下文的上下文属性键。 */
    public static final String key = "cordis.group";

    /** 与本组 fiber 关联的上下文。 */
    protected final Context ctx;
    /** 本组管理的当前子声明。 */
    protected List<SpecConfig> config;

    /** 每个子项的 spec fiber，按 {@code id} 索引。 */
    private final Map<String, Fiber<?>> children = new LinkedHashMap<>();
    /** 已移除子项的 spec fiber 的卸载任务。 */
    private final Set<CompletableFuture<?>> dying = new HashSet<>();
    /** 每次协调与写回时递增。 */
    private long revision = 0;

    public Group(Context ctx, List<SpecConfig> config) {
        if (ctx.property(Spec.hostKey) == null) throw new Spec.TypeError("spec host is not available on the context");
        this.ctx = ctx;
        // 写在组 fiber 的上下文上，使 `fiber.ctx[Group.key]` 能读到它
        ctx.setProperty(key, this);
        // 被移除子项的 fiber 不再属于组 fiber，由组 fiber 在此等待它
        ctx.effect(() -> {
            List<cordis.core.Disposable> disposers = new ArrayList<>();
            disposers.add(() -> {
                if (ctx.property(key) == Group.this) ctx.setProperty(key, null);
                return allSettled(dying);
            });
            return disposers;
        }, "group");
        this.config = new ArrayList<>();
        ctx.fiber().on("update", args -> {
            this._update(castConfig(args[1]));
            return null;
        });
        this._update(config);
    }

    /** 校验一组声明，返回问题列表；空列表表示合法。 */
    public static List<Schema.Issue> validateGroupConfig(Object value) {
        List<Schema.Issue> issues = new ArrayList<>();
        if (!(value instanceof List)) {
            issues.add(new Schema.Issue("group config must be an array"));
            return issues;
        }
        List<?> list = (List<?>) value;
        Map<Object, Integer> counts = new HashMap<>();
        for (Object decl : list) {
            Object id = decl instanceof Map ? ((Map<?, ?>) decl).get("id") : null;
            counts.merge(id, 1, Integer::sum);
        }
        // 按下标遍历，使稀疏数组的空洞也会被报告
        for (int index = 0; index < list.size(); index++) {
            Object decl = list.get(index);
            for (Schema.Issue issue : Spec.validateSpecConfig(decl)) {
                List<Object> path = new ArrayList<>();
                path.add(index);
                path.addAll(issue.path);
                issues.add(new Schema.Issue(issue.message, path.toArray()));
            }
            if (!(decl instanceof Map)) continue;
            Object id = ((Map<?, ?>) decl).get("id");
            if (id == null) {
                issues.add(new Schema.Issue("id is required", index, "id"));
            } else if (id instanceof String && counts.get(id) > 1) {
                issues.add(new Schema.Issue("duplicate id " + id, index, "id"));
            }
        }
        return issues;
    }

    /** 把声明列表校验并转换为 {@link SpecConfig} 列表；写回替换成员，但不改动输入数组。 */
    public static List<SpecConfig> parseConfig(Object value) {
        List<Schema.Issue> issues = validateGroupConfig(value);
        if (!issues.isEmpty()) throw new Errors.ValidationError(issues);
        List<SpecConfig> result = new ArrayList<>();
        for (Object decl : (List<?>) value) {
            result.add(decl instanceof SpecConfig ? (SpecConfig) decl : Spec.SpecConfig.of(copy((Map<?, ?>) decl)));
        }
        return result;
    }

    /** 以 {@link Group} 为实例的类组件；配置经 {@link #validateGroupConfig} 校验。 */
    public static cordis.core.Component component() {
        return new cordis.core.Component() {
            @Override
            public boolean isConstructor() {
                return true;
            }

            @Override
            public Object create(Context ctx, Object config) {
                // 配置已由 schema() 解析；保留同一列表，使写回能被 fiber 的下一次加载看到
                return new Group(ctx, isParsed(config) ? cast(config) : parseConfig(config));
            }

            @Override
            public Object apply(Context ctx, Object config) {
                return null;
            }

            @Override
            public Schema schema() {
                return Group::parseConfig;
            }
        };
    }

    static boolean isParsed(Object config) {
        if (!(config instanceof List)) return false;
        for (Object item : (List<?>) config) {
            if (!(item instanceof SpecConfig)) return false;
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    static List<SpecConfig> cast(Object config) {
        return (List<SpecConfig>) config;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> copy(Map<?, ?> map) {
        return new LinkedHashMap<>((Map<String, Object>) map);
    }

    @SuppressWarnings("unchecked")
    private static List<SpecConfig> castConfig(Object value) {
        return (List<SpecConfig>) value;
    }

    private void _update(List<SpecConfig> next) {
        Map<String, SpecConfig> prev = new HashMap<>();
        for (SpecConfig decl : config) prev.put(decl.id(), decl);
        this.config = next;
        revision++;
        Set<String> ids = new HashSet<>();
        for (SpecConfig decl : next) {
            String id = decl.id();
            ids.add(id);
            Fiber<?> fiber = children.get(id);
            if (fiber == null) {
                children.put(id, _create(decl));
            } else if (!Expression.deepEqual(prev.get(id), decl)) {
                awaitQuietly(fiber.update(decl));
            }
        }
        for (Map.Entry<String, Fiber<?>> entry : new ArrayList<>(children.entrySet())) {
            if (ids.contains(entry.getKey())) continue;
            children.remove(entry.getKey());
            Fiber<?> fiber = entry.getValue();
            // 重复的 `dispose()` 什么也不返回，而 `settle()` 两种情况下都会等待卸载
            CompletableFuture<Fiber.Snapshot> settled = fiber.settle();
            fiber.dispose();
            CompletableFuture<Void> task = settled.thenApply(snapshot -> {
                if (snapshot != null && snapshot.state == Fiber.State.FAILED) throw new CompletionException(snapshot.reason);
                return (Void) null;
            });
            dying.add(task);
            task.whenComplete((v, e) -> dying.remove(task));
        }
    }

    private Fiber<?> _create(SpecConfig decl) {
        Group group = this;
        String id = decl.id();
        Fiber<?>[] holder = new Fiber<?>[1];
        Fiber.Options options = Spec.options();
        options.commit = next -> {
            // 已被移除或替换的子项不写回
            if (children.get(id) != holder[0]) return;
            // 由 `_update()` 应用的声明
            int index = -1;
            for (int i = 0; i < group.config.size(); i++) {
                if (id.equals(group.config.get(i).id())) {
                    index = i;
                    break;
                }
            }
            if (index < 0 || group.config.get(index) == next) return;
            SpecConfig written = next instanceof SpecConfig ? (SpecConfig) next : SpecConfig.of(new LinkedHashMap<>((Map<String, Object>) next));
            group.config.set(index, written);
            group.revision++;
            Fiber<?> fiber = group.ctx.fiber();
            Object raw = fiber.config();
            // 插值保持数组位置；保留其他成员未求值的表达式
            if (raw instanceof List) {
                List<Object> list = new ArrayList<>((List<?>) raw);
                list.set(index, written.value);
                fiber.setConfig(list);
            } else if (Expression.isRawValue(raw)) {
                List<Map<String, Object>> copy = new ArrayList<>();
                for (SpecConfig item : group.config) copy.add(new LinkedHashMap<>(item.value));
                fiber.setConfig(Expression.map("__rawValue", copy));
            } else {
                List<Map<String, Object>> copy = new ArrayList<>();
                for (SpecConfig item : group.config) copy.add(new LinkedHashMap<>(item.value));
                fiber.setConfig(copy);
            }
        };
        Fiber<?> fiber = group.ctx.use(Spec.component(), new LinkedHashMap<>(decl.value), options);
        holder[0] = fiber;
        return fiber;
    }

    private static void awaitQuietly(CompletableFuture<?> future) {
        future.exceptionally(error -> {
            if (!(error instanceof Errors.FiberError)) throw new CompletionException(error);
            return null;
        });
    }

    private static CompletableFuture<Void> allSettled(Set<CompletableFuture<?>> tasks) {
        if (tasks.isEmpty()) return CompletableFuture.completedFuture(null);
        CompletableFuture<?>[] array = tasks.toArray(new CompletableFuture<?>[0]);
        return CompletableFuture.allOf(array).thenApply(v -> {
            for (CompletableFuture<?> task : array) task.exceptionally(error -> null);
            return (Void) null;
        }).exceptionally(error -> null);
    }

    /**
     * 等待本组实现完当前声明且每个子项都已稳定；子项失败时以 {@link Errors.AggregateError} 拒绝。
     */
    public CompletableFuture<Void> settle() {
        return settleStep();
    }

    private CompletableFuture<Void> settleStep() {
        Fiber<?> fiber = ctx.fiber();
        CompletableFuture<Void> inertia = fiber.inertia();
        if (inertia != null) return inertia.thenCompose(v -> settleStep());
        if (!dying.isEmpty()) return allSettled(new HashSet<>(dying)).thenCompose(v -> settleStep());
        long current = revision;
        List<Fiber<?>> snapshot = new ArrayList<>(children.values());
        List<CompletableFuture<?>> tasks = new ArrayList<>();
        List<Throwable> errors = new ArrayList<>();
        for (Fiber<?> child : snapshot) {
            // TS 中 Promise 解析 fiber 得到 Spec 实例，而 Spec 自身也是 thenable：子项的失败与惯性都由它的快照决定
            CompletableFuture<Void> task = child.await().thenCompose(value -> {
                if (value instanceof Spec) return ((Spec) value).settleValue();
                return CompletableFuture.completedFuture(null);
            }).thenApply(state -> (Void) null);
            // 收集错误后的 future 永远正常完成，`allOf` 才能等到所有子项
            tasks.add(task.exceptionally(error -> {
                synchronized (errors) {
                    errors.add(unwrap(error));
                }
                return null;
            }));
        }
        return CompletableFuture.allOf(tasks.toArray(new CompletableFuture<?>[0])).thenCompose(v -> {
            // 等待期间组发生了变化
            if (fiber.inertia() != null || revision != current) return settleStep();
            if (!errors.isEmpty()) {
                CompletableFuture<Void> failed = new CompletableFuture<>();
                failed.completeExceptionally(new Errors.AggregateError(new ArrayList<>(errors), errors.size() + " of " + snapshot.size() + " specs failed"));
                return failed;
            }
            return CompletableFuture.completedFuture(null);
        });
    }

    /** 解开异步链路包上的异常。 */
    static Throwable unwrap(Throwable error) {
        Throwable result = error;
        while ((result instanceof CompletionException || result instanceof java.util.concurrent.ExecutionException) && result.getCause() != null) {
            result = result.getCause();
        }
        return result;
    }

}
