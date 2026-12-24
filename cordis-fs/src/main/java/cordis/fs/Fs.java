package cordis.fs;

import cordis.core.AsyncDisposable;
import cordis.core.Context;
import cordis.core.Service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * 文件系统服务（{@code std:fs}），移植自 index.ts。位置在每次操作时按挂载路由到 provider。
 */
public class Fs extends Service {
    /** 所需服务：无。 */
    public static final List<String> inject = new ArrayList<>();

    static final int RENAME_RETRIES = 10;
    static final long RENAME_BACKOFF = 20;

    /** 一个挂载：{@code prefix} 之下的位置由 {@code provider} 服务。 */
    public static final class Mount {
        public final String prefix;
        public final FsProvider provider;

        Mount(String prefix, FsProvider provider) {
            this.prefix = prefix;
            this.provider = provider;
        }
    }

    /** 服务的配置。 */
    public static final class Config {
        /** 解析路径所依据的目录，路径或绝对 URL 的字符串；缺省为工作目录。 */
        public String baseUrl;

        public Config() {}

        public Config(String baseUrl) {
            this.baseUrl = baseUrl;
        }
    }

    private static final class Connection {
        final Mount mount;
        final Watcher.Disposable2 dispose;

        Connection(Mount mount, Watcher.Disposable2 dispose) {
            this.mount = mount;
            this.dispose = dispose;
        }
    }

    private static final ScheduledExecutorService SCHEDULER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "cordis-fs");
        thread.setDaemon(true);
        return thread;
    });

    /** 挂载，以规范化的前缀为键。 */
    final Map<String, Mount> mounts = new HashMap<>();
    /** 每个观察当前的连接；值为 {@code null} 表示正在断开。 */
    final Map<Watcher, Connection> watchers = new HashMap<>();
    /** 正在断开的观察。 */
    private final Set<Watcher> disconnecting = new HashSet<>();
    /** 规范化之后的配置。 */
    public final Config config;

    public Fs(Context ctx, Config config) {
        super(ctx, "std:fs");
        String base = config == null || config.baseUrl == null ? null : config.baseUrl;
        Url cwd = Paths.cwd();
        String value = base == null ? (cwd == null ? null : cwd.href()) : base;
        this.config = new Config(value == null ? null : toBaseUrl(value, cwd));
    }

    public Fs(Context ctx) {
        this(ctx, null);
    }

    /** 以 {@code Map{baseUrl}} 形式的配置创建（组件加载器使用）。 */
    public Fs(Context ctx, Object config) {
        this(ctx, toConfig(config));
    }

    static Config toConfig(Object config) {
        if (!(config instanceof Map)) return null;
        Object baseUrl = ((Map<?, ?>) config).get("baseUrl");
        return baseUrl == null ? null : new Config(baseUrl.toString());
    }

    // 一个挂载前缀：空串、一个小写的 scheme 加冒号，或一个以 "/" 结尾的 URL
    static String normalizePrefix(String prefix) {
        if (prefix.isEmpty()) return "";
        if (prefix.matches("^[a-zA-Z][a-zA-Z\\d+.-]*:$")) return prefix.toLowerCase();
        Url url = Url.parse(prefix);
        Paths.assertLocation(url);
        String href = url.href();
        return href.endsWith("/") ? href : href + "/";
    }

    // {@code url} 是否位于 {@code prefix} 的挂载之内
    static boolean serves(String prefix, Url url) {
        if (prefix.isEmpty()) return true;
        if (prefix.endsWith(":")) return url.protocol.equals(prefix);
        return url.href().startsWith(prefix) || (url.href() + "/").equals(prefix);
    }

    // 两个挂载是否有共同的位置
    static boolean overlaps(String a, String b) {
        if (a.isEmpty() || b.isEmpty()) return true;
        if (a.endsWith(":") && b.endsWith(":")) return a.equals(b);
        if (a.endsWith(":")) return Url.parse(b).protocol.equals(a);
        if (b.endsWith(":")) return Url.parse(a).protocol.equals(b);
        return a.startsWith(b) || b.startsWith(a);
    }

    /** 去掉查询与片段的 href。 */
    static String toKey(Url url) {
        return url.withoutQueryAndFragment().href();
    }

    // {@code url} 是否为 {@code base} 或位于其下
    static boolean contains(Url base, Url url) {
        if (!base.isHierarchical()) return base.href().equals(url.href());
        String prefix = toKey(base).replaceAll("/+$", "");
        String key = toKey(url).replaceAll("/+$", "");
        return key.equals(prefix) || key.startsWith(prefix + "/");
    }

    // 路径或 URL 的字符串 → 以 "/" 结尾、没有查询与片段的基 URL
    static String toBaseUrl(Object input, Url base) {
        try {
            Url url = Paths.resolvePath(input, base);
            Url dir = Url.resolve(".", url);
            String pathname = dir.pathname();
            Url result = dir.withPathname(pathname.endsWith("/") ? pathname : pathname + "/").withoutQueryAndFragment();
            Paths.assertLocation(result);
            return result.href();
        } catch (RuntimeException error) {
            throw new Versions.TypeError("invalid base URL " + Paths.json(input));
        }
    }

    /** 当前解析路径所依据的基 URL；{@code null} 表示只有绝对 URL 是位置。 */
    public Url baseUrl() {
        Object intercept = resolveIntercept();
        String value = interceptValue(intercept, "baseUrl");
        if (value != null) return Url.parse(toBaseUrl(value, null));
        return config.baseUrl == null ? null : Url.parse(config.baseUrl);
    }

    @Override
    public Object mergeIntercept(List<Object> values) {
        Map<String, Object> out = new HashMap<>();
        String baseUrl = config.baseUrl;
        for (Object value : values) {
            if (value instanceof Map) out.putAll((Map<String, Object>) value);
            String other = interceptValue(value, "baseUrl");
            if (other == null) continue;
            baseUrl = toBaseUrl(other, baseUrl == null ? null : Url.parse(baseUrl));
        }
        out.put("baseUrl", baseUrl);
        return out;
    }

    private static String interceptValue(Object intercept, String key) {
        if (!(intercept instanceof Map)) return null;
        Object value = ((Map<?, ?>) intercept).get(key);
        return value == null ? null : (String) value;
    }

    /** 把 {@code provider} 挂载到 {@code prefix}，随调用方 fiber 的结束而撤销。 */
    public AsyncDisposable mount(String prefix, FsProvider provider) {
        String key = normalizePrefix(prefix);
        return ctx().effect(() -> {
            for (Mount other : mounts.values()) {
                if (overlaps(key, other.prefix)) {
                    throw new IllegalStateException("cannot mount at " + key + ", which overlaps the mount at " + other.prefix);
                }
            }
            mounts.put(key, new Mount(key, provider));
            reroute();
            return (cordis.core.Disposable) () -> {
                mounts.remove(key);
                return reroute();
            };
        }, "ctx.std.fs.mount()");
    }

    /** 把 {@code path} 解析为位置。相对路径按 {@code base}（缺省为基 URL）解析。 */
    public Url resolve(Object path, Url base) {
        Url url = Paths.resolvePath(path, base == null ? baseUrl() : base);
        Paths.assertLocation(url);
        return url;
    }

    public Url resolve(Object path) {
        return resolve(path, baseUrl());
    }

    Mount match(Url url) {
        for (Mount mount : mounts.values()) {
            if (serves(mount.prefix, url)) return mount;
        }
        return null;
    }

    Mount route(Url url) {
        Mount mount = match(url);
        if (mount == null) {
            throw new FsError(FsError.Code.NoProvider, url, "no provider is mounted for " + url.href());
        }
        return mount;
    }

    FsProvider provider(Url url, String operation, Mount mount) {
        FsProvider provider = mount.provider;
        if (!FsProvider.supports(provider, operation)) {
            throw new FsError(FsError.Code.NotSupported, url, "the provider mounted at " + mount.prefix + " does not support " + operation + "()");
        }
        return provider;
    }

    FsProvider provider(Url url, String operation) {
        return provider(url, operation, route(url));
    }

    private void connect(Watcher watcher, Mount mount) {
        if (!FsProvider.supports(mount.provider, "watch")) {
            throw new FsError(FsError.Code.NotSupported, watcher.url, "the provider mounted at " + mount.prefix + " does not support watch()");
        }
        Watcher.Disposable2 dispose = mount.provider.watch(watcher);
        watchers.put(watcher, new Connection(mount, dispose));
    }

    // provider 的观察立刻被撤销，不再报告事件
    private CompletableFuture<Void> disconnect(Watcher watcher) {
        Connection connection = watchers.get(watcher);
        if (connection == null || disconnecting.contains(watcher)) return CompletableFuture.completedFuture(null);
        disconnecting.add(watcher);
        watchers.put(watcher, null);
        CompletableFuture<Void> out = new CompletableFuture<>();
        try {
            Object result = connection.dispose.dispose();
            if (result instanceof CompletableFuture) {
                ((CompletableFuture<?>) result).whenComplete((v, e) -> {
                    disconnecting.remove(watcher);
                    if (e != null) out.completeExceptionally(e);
                    else out.complete(null);
                });
            } else {
                disconnecting.remove(watcher);
                out.complete(null);
            }
        } catch (Throwable error) {
            disconnecting.remove(watcher);
            out.completeExceptionally(error);
        }
        return out;
    }

    CompletableFuture<Void> reroute() {
        List<CompletableFuture<?>> stops = new ArrayList<>();
        for (Map.Entry<Watcher, Connection> entry : new ArrayList<>(watchers.entrySet())) {
            Watcher watcher = entry.getKey();
            Connection connection = entry.getValue();
            Mount mount = match(watcher.url);
            if (mount != null && connection != null && mount == connection.mount) continue;
            if (connection == null && !disconnecting.contains(watcher) && !watchers.containsKey(watcher)) continue;
            stops.add(disconnect(watcher).exceptionally(error -> {
                watcher.emit("error", FsError.unwrap(error));
                return null;
            }));
            if (mount == null) {
                Object logger = ctx().get("std:logger");
                if (logger instanceof cordis.logger.LoggerApi) {
                    try {
                        ((cordis.logger.LoggerApi) logger).debug("watch of %s is suspended without a provider", watcher.url.href());
                    } catch (Throwable ignored) {
                        // 日志失败不影响路由
                    }
                }
                continue;
            }
            try {
                connect(watcher, mount);
            } catch (Throwable error) {
                watcher.emit("error", error);
            }
        }
        return CompletableFuture.allOf(stops.toArray(new CompletableFuture[0])).thenApply(v -> null);
    }

    /** 创建对文件的引用。位置现在解析，每次操作时路由。 */
    public FileRef file(Object path) {
        return new FileRef(this, resolve(path));
    }

    /** 创建对目录的引用。位置现在解析并带结尾 {@code /}，每次操作时路由。不透明路径以 {@code InvalidPath} 失败。 */
    public DirRef dir(Object path) {
        return new DirRef(this, resolve(path));
    }

    /** 打开一个位置的内容（{@code _read}）。路由与能力的失败同步抛出；I/O 失败使流出错。 */
    InputStream read(Url url, List<Slice.Range> slices, String ifMatch) {
        Mount mount = route(url);
        FsProvider provider = provider(url, "read", mount);
        FsProvider.Capabilities caps = capabilities(provider);
        String range = caps.range;
        boolean versioned = Versions.hasVersionedStat(provider);
        boolean nativeConditional = ifMatch != null && caps.conditional.read;
        if (ifMatch != null && !nativeConditional && !versioned) {
            throw new FsError(FsError.Code.NotSupported, url, "the provider mounted at " + mount.prefix + " cannot read " + url.href() + " conditionally");
        }
        boolean precheck = ifMatch != null && !nativeConditional;
        // 读取时版本由 stat() 检查，因为 read 不检查它
        java.util.function.Supplier<CompletableFuture<Entry.Stats>> stat = () -> provider.stat(url, new Entry.StatOptions(true)).thenApply(stats -> {
            if (ifMatch != null) Versions.matchVersion(url, stats, ifMatch, mount.prefix);
            return stats;
        });
        java.util.function.BiFunction<Entry.ReadOptions, List<Slice.Range>, InputStream> doRead = (options, rest) -> {
            Entry.ReadOptions actual = options;
            if (nativeConditional) {
                actual = new Entry.ReadOptions(options.start, options.end, ifMatch);
            }
            InputStream stream = provider.read(url, actual).join().stream;
            try {
                return rest.isEmpty() ? stream : Slice.apply(stream, rest);
            } catch (IOException error) {
                throw new CompletionException(error);
            }
        };
        if (range == null || slices.isEmpty()) {
            return lazy(precheck ? stat.get() : CompletableFuture.completedFuture(null), ignored -> doRead.apply(new Entry.ReadOptions(null, null, null), slices));
        }
        Slice.Range first = slices.get(0);
        List<Slice.Range> rest = slices.subList(1, slices.size());
        boolean canReadFirst = range.equals("signed") || (first.start == null || first.start >= 0) && (first.end == null || first.end >= 0);
        if (canReadFirst && rest.isEmpty()) {
            return lazy(precheck ? stat.get() : CompletableFuture.completedFuture(null), ignored -> doRead.apply(new Entry.ReadOptions(first.start, first.end, null), new ArrayList<>()));
        }
        CompletableFuture<Long> size;
        if (ifMatch != null) {
            // 检查的错误就是读取的错误
            size = versioned ? stat.get().thenApply(Versions::fileSize) : CompletableFuture.completedFuture(null);
        } else if (FsProvider.supports(provider, "stat")) {
            // 没有元数据时读取仍可进行
            size = stat.get().thenApply(Versions::fileSize).exceptionally(error -> null);
        } else {
            size = CompletableFuture.completedFuture(null);
        }
        return lazy(size, state -> {
            Long resolvedSize = (Long) state[0];
            if (resolvedSize != null) return doRead.apply(optionsOf(Slice.resolveSlices(slices, resolvedSize)), new ArrayList<>());
            return canReadFirst ? doRead.apply(new Entry.ReadOptions(first.start, first.end, null), rest)
                    : doRead.apply(new Entry.ReadOptions(null, null, null), slices);
        });
    }

    private static Entry.ReadOptions optionsOf(Slice.Range range) {
        return new Entry.ReadOptions(range.start, range.end, null);
    }

    static FsProvider.Capabilities capabilities(FsProvider provider) {
        FsProvider.Capabilities caps = provider.capabilities();
        return caps == null ? new FsProvider.Capabilities() : caps;
    }

    /** 惰性打开的流：第一次读取时才执行 {@code open}；之前关闭则不进行 I/O。 */
    private interface Open {
        InputStream open(Object[] state) throws Throwable;
    }

    // {@code prepare} 完成后把结果放进 state[0]，再打开；与 TS 的 {@code ReadableStream} 的 {@code start} 一样在创建时执行
    private static InputStream lazy(CompletableFuture<?> prepare, java.util.function.Function<Object[], InputStream> open) {
        return new LazyStream(prepare, open);
    }

    private static final class LazyStream extends InputStream {
        private final CompletableFuture<?> prepare;
        private final java.util.function.Function<Object[], InputStream> open;
        private InputStream source;
        private Throwable failure;
        private boolean opened;
        private final byte[] single = new byte[1];

        LazyStream(CompletableFuture<?> prepare, java.util.function.Function<Object[], InputStream> open) {
            this.prepare = prepare;
            this.open = open;
            try {
                ensure();
            } catch (IOException ignored) {
                // 错误在读取时报告
            }
        }

        private void ensure() throws IOException {
            if (opened) {
                if (failure != null) throw new IOException(failure);
                return;
            }
            opened = true;
            try {
                Object[] state = new Object[] { prepare.join() };
                source = open.apply(state);
            } catch (Throwable error) {
                failure = FsError.unwrap(error);
                throw new IOException(failure);
            }
        }

        @Override
        public int read() throws IOException {
            return read(single, 0, 1) < 0 ? -1 : single[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            ensure();
            if (failure != null) throw new IOException(failure);
            return source.read(b, off, len);
        }

        @Override
        public void close() throws IOException {
            if (source != null) source.close();
        }
    }

    /** 写入数据（{@code _write}）。数据为 {@code String}、{@code byte[]} 或 {@link InputStream}。 */
    public CompletableFuture<Entry.WriteResult> write(Url url, Object data, Entry.WriteOptions options) {
        try {
            Versions.checkVersion(options.ifMatch);
            if (Boolean.TRUE.equals(options.exclusive) && options.ifMatch != null) {
                throw new Versions.TypeError("cannot combine `exclusive` with `ifMatch`");
            }
            // 在解析目标之前检查
            provider(url, "write");
            boolean retryable = !(data instanceof InputStream);
            return writeFile(url, options, retryable, (mount, dest, writeOptions) -> {
                InputStream body = FileRef.toSource(data);
                FsProvider target = provider(dest, "write", mount);
                try {
                    return target.write(dest, body, writeOptions);
                } catch (Throwable error) {
                    try {
                        body.close();
                    } catch (IOException ignored) {
                        // 取消失败无需处理
                    }
                    throw error;
                }
            });
        } catch (Throwable error) {
            return FsProvider.failed(error);
        }
    }

    /** 一次写入或在挂载内的一次文件复制。 */
    @FunctionalInterface
    public interface Transfer {
        CompletableFuture<Entry.WriteResult> transfer(Mount mount, Url dest, Entry.WriteOptions options) throws Throwable;
    }

    // 见 index.ts 的 `_writeFile` 注释
    CompletableFuture<Entry.WriteResult> writeFile(Url url, Entry.WriteOptions options, boolean retryable, Transfer transfer) {
        try {
            Mount mount = route(url);
            FsProvider provider = mount.provider;
            FsProvider.Capabilities caps = capabilities(provider);
            boolean exclusive = Boolean.TRUE.equals(options.exclusive);
            boolean atomic = Boolean.TRUE.equals(options.atomic);
            Integer mode = options.mode;
            String ifMatch = options.ifMatch;
            if (exclusive && !Boolean.TRUE.equals(caps.exclusive)) {
                throw new FsError(FsError.Code.NotSupported, url, "the provider mounted at " + mount.prefix + " does not create a file exclusively");
            }
            boolean staged = atomic && !Boolean.TRUE.equals(caps.atomic);
            if (staged && (exclusive || !Boolean.TRUE.equals(caps.exclusive) || !FsProvider.supports(provider, "rename") || !FsProvider.supports(provider, "remove"))) {
                throw new FsError(FsError.Code.NotSupported, url, "cannot atomically " + (exclusive ? "create" : "replace") + " a file at " + url.href());
            }
            boolean nativeConditional = ifMatch != null && !staged && Boolean.TRUE.equals(caps.conditional.write);
            if (ifMatch != null && !nativeConditional && !Versions.hasVersionedStat(provider)) {
                throw new FsError(FsError.Code.NotSupported, url, "the provider mounted at " + mount.prefix + " cannot write " + url.href() + " conditionally");
            }
            // 检查目标的版本，缺失时为 `NotFound`
            java.util.function.BiFunction<Url, Boolean, CompletableFuture<Void>> check = (dest, follow) -> provider.stat(dest, new Entry.StatOptions(follow))
                    .handle((stats, error) -> error == null ? stats : null)
                    .thenApply((Entry.Stats stats) -> {
                        Versions.matchVersion(dest, stats, ifMatch, mount.prefix);
                        return (Void) null;
                    })
                    .exceptionally((Throwable error) -> {
                        Throwable cause = FsError.unwrap(error);
                        if (cause instanceof FsError && ((FsError) cause).code == FsError.Code.NotFound) return null;
                        throw new CompletionException(cause);
                    });
            Entry.WriteOptions forwarded = new Entry.WriteOptions(exclusive, null, atomic && !staged, nativeConditional ? ifMatch : null);
            if (mode != null) forwarded.mode = mode;
            if (!staged && !(exclusive && FsProvider.supports(provider, "realpath"))) {
                CompletableFuture<Void> ready = CompletableFuture.completedFuture(null);
                if (ifMatch != null && !nativeConditional) {
                    if (url.isHierarchical() && url.pathname().endsWith("/")) {
                        throw new FsError(FsError.Code.IsADirectory, url, "expected a file at " + url.href());
                    }
                    ready = check.apply(url, true);
                }
                return ready.thenCompose(v -> {
                    CompletableFuture<Entry.WriteResult> result;
                    try {
                        result = transfer.transfer(mount, url, forwarded);
                    } catch (Throwable error) {
                        return FsProvider.failed(error);
                    }
                    return result == null ? CompletableFuture.completedFuture(Entry.WriteResult.EMPTY) : result;
                });
            }
            Predicate<Url> owns = location -> match(location) == mount;
            return Writes.fileTarget(url, mount.prefix, provider, owns, staged).handle((target, error) -> {
                if (error != null) {
                    Throwable cause = FsError.unwrap(error);
                    if (ifMatch != null && cause instanceof FsError && ((FsError) cause).code == FsError.Code.NotFound) {
                        Versions.matchVersion(url, null, ifMatch, mount.prefix);
                    }
                    throw new CompletionException(cause);
                }
                return target;
            }).thenCompose(target -> stagedWrite(url, mount, provider, options, retryable, staged, transfer, exclusive, ifMatch, forwarded, target, check));
        } catch (Throwable error) {
            return FsProvider.failed(error);
        }
    }

    private CompletableFuture<Entry.WriteResult> stagedWrite(Url url, Mount mount, FsProvider provider, Entry.WriteOptions options, boolean retryable,
            boolean staged, Transfer transfer, boolean exclusive, String ifMatch, Entry.WriteOptions forwarded, Writes.Target target,
            java.util.function.BiFunction<Url, Boolean, CompletableFuture<Void>> check) {
        Url dest = target.url;
        Entry.Stats stats = target.stats;
        if (dest.isHierarchical() && dest.pathname().endsWith("/")) {
            throw new FsError(FsError.Code.IsADirectory, url, "expected a file at " + dest.href());
        }
        // `stats` 缺失只在 `stat()` 以 `NotFound` 失败时发生
        if (ifMatch != null) Versions.matchVersion(dest, stats, ifMatch, mount.prefix);
        if (stats != null && stats.type == Entry.Type.directory) throw new FsError(FsError.Code.IsADirectory, url, "expected a file at " + dest.href());
        if (exclusive && stats != null) throw new FsError(FsError.Code.AlreadyExists, dest, "file already exists: " + dest.href());
        try {
            if (!staged) {
                CompletableFuture<Entry.WriteResult> result = transfer.transfer(mount, dest, forwarded);
                return result == null ? CompletableFuture.completedFuture(Entry.WriteResult.EMPTY) : result;
            }
            if (stats != null && stats.type != Entry.Type.file) throw new FsError(FsError.Code.NotSupported, url, "cannot replace a " + stats.type + " at " + dest.href());
            CompletableFuture<Void> access = stats != null && FsProvider.supports(provider, "access")
                    ? provider.access(dest, Entry.AccessMode.write) : CompletableFuture.completedFuture(null);
            Integer finalMode = options.mode != null ? options.mode : stats == null ? null : stats.mode;
            Predicate<Url> owns = location -> match(location) == mount;
            return access.thenCompose(v -> {
                CompletableFuture<Url> temporary;
                if (retryable) {
                    temporary = Writes.createTemporary(dest, owns, location -> transfer.transfer(mount, location, withMode(new Entry.WriteOptions(true, null, false, null), finalMode)).thenApply(r -> null));
                } else {
                    temporary = Writes.reserveFile(dest, provider(dest, "write", mount), owns, finalMode).thenApply(reservation -> {
                        if (reservation.mode != null) forwarded.mode = reservation.mode;
                        return reservation.url;
                    });
                }
                return temporary.thenCompose(temp -> {
                    CompletableFuture<Void> written;
                    if (retryable) {
                        written = CompletableFuture.completedFuture(null);
                    } else {
                        try {
                            written = transfer.transfer(mount, temp, forwarded).thenApply(r -> null);
                        } catch (Throwable error) {
                            written = FsProvider.failed(error);
                        }
                    }
                    return written.thenCompose(v2 -> renameLoop(provider, dest, temp, ifMatch, check, 0)).handle((result, error) -> {
                        if (error == null) return CompletableFuture.completedFuture(result);
                        Throwable cause = FsError.unwrap(error);
                        // 失败时删除临时文件
                        return provider.remove(temp, new Entry.RemoveOptions(false, false)).handle((v3, e) -> null).thenCompose(v4 -> FsProvider.<Entry.WriteResult>failed(cause));
                    }).thenCompose(r -> r);
                });
            });
        } catch (Throwable error) {
            return FsProvider.failed(error);
        }
    }

    private static Entry.WriteOptions withMode(Entry.WriteOptions options, Integer mode) {
        if (mode != null) options.mode = mode;
        return options;
    }

    private CompletableFuture<Entry.WriteResult> renameLoop(FsProvider provider, Url dest, Url temporary, String ifMatch,
            java.util.function.BiFunction<Url, Boolean, CompletableFuture<Void>> check, int retries) {
        CompletableFuture<Void> ready = ifMatch != null ? check.apply(dest, false) : CompletableFuture.completedFuture(null);
        return ready.thenCompose(v -> provider.rename(temporary, dest).<Entry.WriteResult>thenApply(r -> Entry.WriteResult.EMPTY).handle((result, error) -> {
            if (error == null) return CompletableFuture.completedFuture(result);
            Throwable cause = FsError.unwrap(error);
            if (retries >= RENAME_RETRIES || !(cause instanceof FsError) || ((FsError) cause).code != FsError.Code.Busy) {
                CompletableFuture<Entry.WriteResult> failed = new CompletableFuture<>();
                failed.completeExceptionally(cause);
                return failed;
            }
            CompletableFuture<Void> backoff = new CompletableFuture<>();
            SCHEDULER.schedule(() -> backoff.complete(null), RENAME_BACKOFF * (retries + 1), TimeUnit.MILLISECONDS);
            return backoff.thenCompose(v2 -> renameLoop(provider, dest, temporary, ifMatch, check, retries + 1));
        }).thenCompose(r -> r));
    }

    /**
     * 除非操作已知会被拒绝否则解析：位置缺失以 {@code NotFound} 拒绝，存储的拒绝为 {@code PermissionDenied}，
     * 未声明的 {@code mode} 抛 {@code TypeError}，没有 {@code access()} 的 provider 以 {@code NotSupported} 拒绝。
     */
    public CompletableFuture<Void> access(Object path, Entry.AccessMode mode) {
        try {
            if (mode == null) {
                throw new Versions.TypeError("expected an access mode of \"write\", got undefined");
            }
            Url url = resolve(path);
            return provider(url, "access").access(url, mode);
        } catch (Throwable error) {
            return FsProvider.failed(error);
        }
    }

    /** 重命名条目。{@code dest} 处已有的文件被原子替换；非空目录以 {@code DirectoryNotEmpty} 失败；两个挂载以 {@code CrossesDevices} 失败。 */
    public CompletableFuture<Void> rename(Object src, Object dest) {
        try {
            Url from = resolve(src);
            Url to = resolve(dest);
            Mount mount = route(from);
            if (match(to) != mount) {
                throw new FsError(FsError.Code.CrossesDevices, from, "cannot rename " + from.href() + " to " + to.href() + " of another mount");
            }
            return provider(from, "rename", mount).rename(from, to);
        } catch (Throwable error) {
            return FsProvider.failed(error);
        }
    }

    /** 删除文件或空目录，{@code recursive} 时删除目录及其下全部条目。{@code force} 时缺失不是错误。 */
    public CompletableFuture<Void> remove(Object path, Entry.RemoveOptions options) {
        try {
            Url url = resolve(path);
            Entry.RemoveOptions actual = options == null ? new Entry.RemoveOptions() : options;
            return provider(url, "remove").remove(url, new Entry.RemoveOptions(actual.recursive, null)).exceptionally(error -> {
                Throwable cause = FsError.unwrap(error);
                if (Boolean.TRUE.equals(actual.force) && cause instanceof FsError && ((FsError) cause).code == FsError.Code.NotFound) return null;
                throw new CompletionException(cause);
            });
        } catch (Throwable error) {
            return FsProvider.failed(error);
        }
    }

    /** 报告条目的元数据。除非 {@code follow} 为 {@code false}，符号链接被跟随。 */
    public CompletableFuture<Entry.Stats> stat(Object path, Entry.StatOptions options) {
        try {
            Url url = resolve(path);
            boolean follow = options == null || options.follow == null || options.follow;
            return provider(url, "stat").stat(url, new Entry.StatOptions(follow));
        } catch (Throwable error) {
            return FsProvider.failed(error);
        }
    }

    public CompletableFuture<Entry.Stats> stat(Object path) {
        return stat(path, null);
    }

    /** {@code stat()} 以 {@code NotFound} 或 {@code NotADirectory} 失败时为 {@code false}，成功时为 {@code true}。 */
    public CompletableFuture<Boolean> exists(Object path) {
        return stat(path).thenApply(stats -> true).exceptionally(error -> {
            Throwable cause = FsError.unwrap(error);
            if (cause instanceof FsError && (((FsError) cause).code == FsError.Code.NotFound || ((FsError) cause).code == FsError.Code.NotADirectory)) return false;
            throw new CompletionException(cause);
        });
    }

    /** 列出目录的条目，同 {@code dir(path).list()}。 */
    public Iterable<EntryRef> readdir(Object path) {
        return dir(path).list();
    }

    Iterable<EntryRef> list(Url url) {
        // 副本，使引用的改变不影响迭代
        Url location = Url.parse(url.href());
        return () -> new Iterator<EntryRef>() {
            final Iterator<Entry.DirEntry> entries = provider(location, "readdir").readdir(location).iterator();

            @Override
            public boolean hasNext() {
                return entries.hasNext();
            }

            @Override
            public EntryRef next() {
                if (!entries.hasNext()) throw new NoSuchElementException();
                Entry.DirEntry entry = entries.next();
                Url child = Paths.resolvePath(java.util.Collections.singletonList(entry.name), location);
                return entryOf(entry.type, child);
            }
        };
    }

    private EntryRef entryOf(Entry.Type type, Url location) {
        if (type == Entry.Type.file) return new FileRef(this, location, type);
        if (type == Entry.Type.directory) return new DirRef(this, location, type);
        return new EntryRef(this, location, type);
    }

    /** 创建父目录存在的目录。 */
    public CompletableFuture<Void> mkdir(Object path, Entry.MkdirOptions options) {
        try {
            Url url = resolve(path);
            boolean recursive = options != null && Boolean.TRUE.equals(options.recursive);
            return provider(url, "mkdir").mkdir(url, new Entry.MkdirOptions(recursive));
        } catch (Throwable error) {
            return FsProvider.failed(error);
        }
    }

    /** 创建存储 {@code target} 的符号链接。 */
    public CompletableFuture<Void> symlink(Object target, Object path) {
        try {
            if (!(target instanceof String)) {
                throw new Versions.TypeError("expected the target of a link as a string, got " + (target == null ? "undefined" : Versions.typeName(target)));
            }
            Url url = resolve(path);
            return provider(url, "symlink").symlink((String) target, url);
        } catch (Throwable error) {
            return FsProvider.failed(error);
        }
    }

    /** 返回符号链接存储的目标。其他类型的条目以 {@code NotALink} 失败。 */
    public CompletableFuture<String> readlink(Object path) {
        try {
            Url url = resolve(path);
            return provider(url, "readlink").readlink(url).thenApply(result -> result.target);
        } catch (Throwable error) {
            return FsProvider.failed(error);
        }
    }

    /**
     * 复制文件，或 {@code recursive} 时复制目录及其下全部条目，也可以跨两个挂载。{@code dest} 的父目录不创建。
     * 文件的权限位在两个 provider 都有它们时被复制；时间与其他元数据不复制。失败停止复制，保留已复制的部分。
     */
    public CompletableFuture<Void> copy(Object src, Object dest, Entry.CopyOptions options) {
        try {
            Entry.CopyOptions o = options == null ? new Entry.CopyOptions() : options;
            Url from = resolve(src);
            Url to = resolve(dest);
            if (contains(from, to)) {
                throw new FsError(FsError.Code.InvalidPath, to, "cannot copy " + from.href() + " to " + to.href() + " at or below itself");
            }
            boolean dereference = Boolean.TRUE.equals(o.dereference);
            return stat(from, new Entry.StatOptions(dereference)).thenCompose(stats -> copyEntry(from, to, stats.type, o, stats));
        } catch (Throwable error) {
            return FsProvider.failed(error);
        }
    }

    public CompletableFuture<Void> copy(Object src, Object dest) {
        return copy(src, dest, null);
    }

    // {@code stats} 为已获得的源的元数据
    private CompletableFuture<Void> copyEntry(Url from, Url to, Entry.Type type, Entry.CopyOptions options, Entry.Stats stats) {
        boolean atomic = Boolean.TRUE.equals(options.atomic);
        boolean exclusive = Boolean.TRUE.equals(options.exclusive);
        boolean dereference = Boolean.TRUE.equals(options.dereference);
        if (atomic && type != Entry.Type.file) {
            throw new FsError(FsError.Code.NotSupported, from, "cannot atomically copy a " + type + " at " + from.href());
        }
        if (type == Entry.Type.symlink) return copyLink(from, to, options);
        if (type == Entry.Type.directory) return copyDirectory(from, to, options);
        if (type != Entry.Type.file) {
            throw new FsError(FsError.Code.NotSupported, from, "cannot copy " + from.href() + ", which is neither a file, a directory nor a link");
        }
        Mount source = route(from);
        // provider 的复制在每次尝试时重新读源
        boolean retryable = match(to) == source && FsProvider.supports(source.provider, "copy");
        if (!retryable) {
            // 在目标改变之前检查
            provider(from, "read", source);
            provider(to, "write");
        }
        Entry.WriteOptions writeOptions = new Entry.WriteOptions(exclusive, stats == null ? null : stats.mode, atomic, null);
        return writeFile(to, writeOptions, retryable, (mount, dest, transfer) -> {
            Entry.WriteOptions forwarded = new Entry.WriteOptions(transfer.exclusive, null, transfer.atomic, null);
            Integer destinationMode = transfer.mode;
            if (mount == source && FsProvider.supports(mount.provider, "copy")) {
                return mount.provider.copy(from, dest, forwarded).thenApply(r -> null);
            }
            FsProvider target = provider(dest, "write", mount);
            Integer mode = stats != null && stats.mode != null ? stats.mode : destinationMode;
            return provider(from, "read", source).read(from, new Entry.ReadOptions(null, null, null)).thenCompose(result -> {
                if (mode != null) forwarded.mode = mode;
                return target.write(dest, result.stream, forwarded);
            });
        }).thenApply(r -> null);
    }

    private CompletableFuture<Void> copyDirectory(Url from, Url to, Entry.CopyOptions options) {
        if (!Boolean.TRUE.equals(options.recursive)) {
            throw new FsError(FsError.Code.IsADirectory, from, "cannot copy the directory " + from.href() + " without `recursive`");
        }
        // 在创建目标之前列出
        List<EntryRef> entries = new ArrayList<>();
        for (EntryRef entry : list(from)) entries.add(entry);
        return statIfExists(to, true).thenCompose(existing -> {
            CompletableFuture<Void> ready = existing == null ? mkdir(to, null)
                    : existing.type != Entry.Type.directory ? FsProvider.failed(new FsError(FsError.Code.NotADirectory, to, "cannot copy the directory " + from.href() + " onto the non-directory " + to.href()))
                            : CompletableFuture.completedFuture(null);
            return ready.thenCompose(v -> {
                CompletableFuture<Void> out = CompletableFuture.completedFuture(null);
                for (EntryRef entry : entries) {
                    out = out.thenCompose(ignored -> {
                        Url child = Paths.resolvePath(java.util.Collections.singletonList(entry.name()), to);
                        if (entry.type == Entry.Type.symlink && Boolean.TRUE.equals(options.dereference)) {
                            return stat(entry.url, null).thenCompose(stats -> copyEntry(entry.url, child, stats.type, options, stats));
                        }
                        return copyEntry(entry.url, child, entry.type, options, null);
                    });
                }
                return out;
            });
        });
    }

    private CompletableFuture<Void> copyLink(Url from, Url to, Entry.CopyOptions options) {
        // 在目标改变之前检查
        FsProvider provider = provider(to, "symlink");
        return readlink(from).thenCompose(target -> statIfExists(to, false).thenCompose(existing -> {
            if (existing != null && existing.type == Entry.Type.directory) {
                throw new FsError(FsError.Code.IsADirectory, to, "cannot copy the link " + from.href() + " onto the directory " + to.href());
            }
            CompletableFuture<Void> ready = CompletableFuture.completedFuture(null);
            if (existing != null) {
                if (Boolean.TRUE.equals(options.exclusive)) {
                    throw new FsError(FsError.Code.AlreadyExists, to, "cannot copy " + from.href() + " onto the existing " + to.href());
                }
                ready = remove(to, null);
            }
            return ready.thenCompose(v -> provider.symlink(target, to));
        }));
    }

    // {@code url} 的元数据，位置缺失时为 {@code null}
    private CompletableFuture<Entry.Stats> statIfExists(Url url, boolean follow) {
        return stat(url, new Entry.StatOptions(follow)).exceptionally(error -> {
            Throwable cause = FsError.unwrap(error);
            if (cause instanceof FsError && ((FsError) cause).code == FsError.Code.NotFound) return null;
            throw new CompletionException(cause);
        });
    }

    /** 观察文件或目录。{@code path} 没有挂载的 provider 抛 {@code NoProvider}，provider 不实现 {@code watch()} 抛 {@code NotSupported}。 */
    public Watcher watch(Object path, Entry.WatchOptions options) {
        Url url = resolve(path);
        Mount mount = route(url);
        return new Watcher(ctx(), url, options == null ? new Entry.WatchOptions() : options, watcher -> {
            connect(watcher, mount);
            return () -> {
                Connection connection = watchers.get(watcher);
                watchers.remove(watcher);
                if (connection == null) return null;
                return connection.dispose.dispose();
            };
        });
    }

    public Watcher watch(Object path) {
        return watch(path, null);
    }

    /** 被观察的位置所属的挂载是否仍存在。 */
    public Mount mountOf(Url url) {
        return match(url);
    }
}
