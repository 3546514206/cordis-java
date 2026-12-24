package cordis.fs.memory;

import cordis.core.Context;
import cordis.fs.Entry;
import cordis.fs.Filter;
import cordis.fs.Fs;
import cordis.fs.FsError;
import cordis.fs.FsProvider;
import cordis.fs.Paths;
import cordis.fs.Url;
import cordis.fs.Versions;
import cordis.fs.Watcher;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 内存中的文件系统，挂载在 {@code config.mount}。每个 URL 的根（如 {@code memory://app} 或 {@code memory://}）
 * 是一个总是存在的目录。
 *
 * <p>读取在调用时返回文件的内容；写入在消费完 body 之后一次替换文件内容。watch 在每次写入、复制、重命名时同步报告
 * 位于其位置或之下的文件的 {@code change}。文件的修改时间是给它内容的写入或复制的时间，目录的修改时间是最后一次增删条目的时间。
 * 没有符号链接。文件的版本是修订号，每次给它内容的写入或复制都分配新的，重命名随文件移动；它精确标识内容。
 * 子类可以重写操作，例如在测试中注入失败。</p>
 */
public class MemoryFs implements FsProvider {
    /** 组件名。 */
    public static final String name = "memory-fs";
    /** 所需服务。 */
    public static final List<String> inject = Arrays.asList("std:fs");

    /** 一个文件。 */
    public static class File {
        public final byte[] content;
        public Date mtime;
        /** 内容的修订号，在文件系统内唯一。 */
        public String version;

        File(byte[] content, Date mtime, String version) {
            this.content = content;
            this.mtime = mtime;
            this.version = version;
        }
    }

    /** 一个目录。 */
    public static class Directory {
        public final Map<String, Object> children = new LinkedHashMap<>();
        public Date mtime;

        Directory(Date mtime) {
            this.mtime = mtime;
        }
    }

    /** 一个位置：URL 的根与其下已解码的名字。 */
    static final class Location {
        final Url url;
        /** 没有路径的 URL，如 {@code memory://app}；每个根是自己的目录 */
        final String root;
        final List<String> names;
        /** URL 是否以分隔符结尾，即指明一个目录 */
        final boolean directory;

        Location(Url url, String root, List<String> names, boolean directory) {
            this.url = url;
            this.root = root;
            this.names = names;
            this.directory = directory;
        }
    }

    /** 一次查找的结果：位置上的条目（若存在）及其父目录。 */
    static final class Lookup {
        Directory parent;
        String name;
        Object entry;
    }

    static final class Subscription {
        final Watcher watcher;
        final Location location;
        final Filter.Predicate2 keep;

        Subscription(Watcher watcher, Location location, Filter.Predicate2 keep) {
            this.watcher = watcher;
            this.location = location;
            this.keep = keep;
        }
    }

    private static final FsProvider.Capabilities CAPABILITIES = new FsProvider.Capabilities("signed", true, true, true, true, true);

    final Map<String, Directory> roots = new LinkedHashMap<>();
    long revision;
    final List<Subscription> subscriptions = new ArrayList<>();

    private final Context ctx;
    private final Fs fs;
    private final FsProvider.Capabilities capabilities;

    public MemoryFs(Context ctx, Object config) {
        this.ctx = ctx;
        Map<?, ?> map = config instanceof Map ? (Map<?, ?>) config : new LinkedHashMap<>();
        this.fs = (Fs) ctx.get("std:fs");
        String mount = map.get("mount") == null ? "memory:" : (String) map.get("mount");
        Scope scope = toScope(mount);
        this.capabilities = CAPABILITIES;
        populate(map.get("files") == null ? new LinkedHashMap<>() : (Map<?, ?>) map.get("files"), scope, scope.base);
        fs.mount(mount, this);
    }

    public MemoryFs(Context ctx) {
        this(ctx, new LinkedHashMap<>());
    }

    /** 创建带指定能力的实例（子类通过重写 {@link #capabilities()} 声明其他能力）。 */
    protected MemoryFs(Context ctx, String mount, Map<?, ?> files) {
        this.ctx = ctx;
        this.fs = (Fs) ctx.get("std:fs");
        this.capabilities = CAPABILITIES;
        Scope scope = toScope(mount);
        populate(files == null ? new LinkedHashMap<>() : files, scope, scope.base);
        fs.mount(mount, this);
    }

    @Override
    public FsProvider.Capabilities capabilities() {
        return capabilities;
    }

    // 一个位置的名字，{@code @cordisjs/fs} 已检查它们可以解码
    static Location locate(Url url) {
        String href = url.href();
        String pathname = url.pathname();
        // 不透明路径的 URL，如 {@code memory:a.txt}，不指明层级
        if (!pathname.startsWith("/") && !href.startsWith(url.protocol + "//")) {
            throw new FsError(FsError.Code.InvalidPath, url, "expected a URL with a hierarchical path, got " + Paths.json(href));
        }
        List<String> names = new ArrayList<>();
        for (String segment : pathname.split("/")) {
            if (!segment.isEmpty()) names.add(Paths.decode(segment));
        }
        return new Location(url, href.substring(0, href.length() - pathname.length()), names, pathname.endsWith("/"));
    }

    static Directory createDirectory() {
        return new Directory(new Date());
    }

    // 增加或替换条目。文件替换文件不改变 {@code parent} 的修改时间
    static void place(Directory parent, String name, Object entry) {
        Object previous = parent.children.get(name);
        parent.children.put(name, entry);
        if (!(previous instanceof File) || !(entry instanceof File)) parent.mtime = new Date();
    }

    static void unlink(Directory parent, String name) {
        parent.children.remove(name);
        parent.mtime = new Date();
    }

    /** 一个挂载服务的位置，与 {@code ctx.std.fs.mount()} 的路由一致。 */
    static final class Scope {
        /** 顶层 {@code files} 键的基：挂载本身，或 scheme 挂载的 {@code <scheme>:///}。 */
        final Url base;
        final java.util.function.Predicate<Url> contains;

        Scope(Url base, java.util.function.Predicate<Url> contains) {
            this.base = base;
            this.contains = contains;
        }
    }

    static Scope toScope(String mount) {
        if (mount.isEmpty()) return new Scope(null, url -> true);
        if (mount.matches("^[a-zA-Z][a-zA-Z\\d+.-]*:$")) {
            String protocol = mount.toLowerCase();
            java.util.function.Predicate<Url> contains = url -> url.protocol.equals(protocol);
            try {
                return new Scope(Url.parse(protocol + "///"), contains);
            } catch (RuntimeException e) {
                return new Scope(null, contains);
            }
        }
        try {
            String href = Url.parse(mount).href();
            String prefix = href.endsWith("/") ? href : href + "/";
            return new Scope(Url.parse(prefix), url -> url.href().startsWith(prefix) || (url.href() + "/").equals(prefix));
        } catch (RuntimeException error) {
            throw new Versions.TypeError("expected a scheme or a URL as the mount, got " + Paths.json(mount));
        }
    }

    // {@code names} 是否在 {@code base} 之下或就是 {@code base}
    static boolean startsWith(List<String> names, List<String> base) {
        if (base.size() > names.size()) return false;
        for (int i = 0; i < base.size(); i++) {
            if (!names.get(i).equals(base.get(i))) return false;
        }
        return true;
    }

    static byte[] toBytes(Object content) {
        if (content instanceof String) return ((String) content).getBytes(StandardCharsets.UTF_8);
        if (content instanceof byte[]) return ((byte[]) content).clone();
        throw new Versions.TypeError("expected the content of a file as a string or bytes, got " + Versions.typeName(content));
    }

    static byte[] collect(InputStream body) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = body.read(buffer)) >= 0) out.write(buffer, 0, n);
        return out.toByteArray();
    }

    @SuppressWarnings("unchecked")
    void populate(Map<?, ?> tree, Scope scope, Url base) {
        for (Map.Entry<?, ?> entry : tree.entrySet()) {
            String key = (String) entry.getKey();
            Object value = entry.getValue();
            Url url;
            try {
                // 没有 base 的路径没有可解析的依据
                url = fs.resolve(key, base == null ? Url.parse("about:blank") : base);
            } catch (RuntimeException error) {
                String message = base != null ? "invalid key " + Paths.json(key)
                        : "expected an absolute URL as a key of the top level, as the mount has no base URL, got " + Paths.json(key);
                throw new Versions.TypeError(message);
            }
            if (!scope.contains.test(url)) {
                throw new Versions.TypeError("expected a location of the mount, got " + Paths.json(key) + " at " + url.href());
            }
            if (value instanceof String || value instanceof byte[]) {
                Location location = locate(url);
                Lookup lookup = lookup(location, true);
                if (location.directory || lookup.parent == null || lookup.entry instanceof Directory) {
                    throw new FsError(FsError.Code.IsADirectory, url, "expected a file at " + url.href());
                }
                lookup.parent.children.put(lookup.name, createFile(toBytes(value)));
            } else {
                if (!url.pathname().endsWith("/")) url = url.withPathname(url.pathname() + "/");
                Location location = locate(url);
                Lookup lookup = lookup(location, true);
                if (lookup.entry instanceof File) throw new FsError(FsError.Code.NotADirectory, url, "expected a directory at " + url.href());
                if (lookup.entry == null) lookup.parent.children.put(lookup.name, createDirectory());
                populate((Map<?, ?>) value, scope, url);
            }
        }
    }

    File createFile(byte[] content) {
        return new File(content, new Date(), String.valueOf(++revision));
    }

    /**
     * 找到 {@code location} 处的条目。缺失的父目录以 {@code NotFound} 失败，除非设置 {@code create}；
     * 是文件的父目录以 {@code NotADirectory} 失败。
     */
    Lookup lookup(Location location) {
        return lookup(location, false);
    }

    Lookup lookup(Location location, boolean create) {
        Directory root = roots.get(location.root);
        if (root == null) {
            root = createDirectory();
            roots.put(location.root, root);
        }
        Directory directory = root;
        List<String> names = location.names;
        Url url = location.url;
        if (names.isEmpty()) {
            Lookup out = new Lookup();
            out.entry = directory;
            return out;
        }
        for (String name : names.subList(0, names.size() - 1)) {
            Object entry = directory.children.get(name);
            if (entry == null && create) {
                entry = createDirectory();
                place(directory, name, entry);
            }
            if (entry == null) throw new FsError(FsError.Code.NotFound, url, "no such file or directory: " + url.href());
            if (entry instanceof File) throw new FsError(FsError.Code.NotADirectory, url, "not a directory: " + url.href());
            directory = (Directory) entry;
        }
        String name = names.get(names.size() - 1);
        Lookup out = new Lookup();
        out.parent = directory;
        out.name = name;
        out.entry = directory.children.get(name);
        return out;
    }

    // {@code location} 处已有的条目；位置指明目录时它须是目录
    Lookup find(Location location) {
        Lookup lookup = lookup(location);
        Url url = location.url;
        if (lookup.entry == null) throw new FsError(FsError.Code.NotFound, url, "no such file or directory: " + url.href());
        if (location.directory && !(lookup.entry instanceof Directory)) {
            throw new FsError(FsError.Code.NotADirectory, url, "not a directory: " + url.href());
        }
        return lookup;
    }

    // 要在 {@code location} 写入的文件的父目录与名字
    Lookup target(Location location, boolean exclusive) {
        Url url = location.url;
        Lookup lookup = lookup(location);
        if (lookup.parent == null || lookup.entry instanceof Directory) {
            throw new FsError(FsError.Code.IsADirectory, url, "is a directory: " + url.href());
        }
        if (exclusive && lookup.entry != null) throw new FsError(FsError.Code.AlreadyExists, url, "file already exists: " + url.href());
        return lookup;
    }

    // 除非 {@code location} 处是版本 {@code ifMatch} 的文件，否则失败
    void match(Location location, Object entry, String ifMatch) {
        Url url = location.url;
        if (!(entry instanceof File) || !((File) entry).version.equals(ifMatch)) {
            String found = entry == null ? "no entry" : entry instanceof File ? "version " + Paths.json(((File) entry).version) : "a " + (entry instanceof Directory ? "directory" : "symlink");
            throw new FsError(FsError.Code.VersionMismatch, url, "expected a file of version " + Paths.json(ifMatch) + " at " + url.href() + ", found " + found);
        }
    }

    // 流在方法调用时创建，因此含有调用时的内容
    @Override
    public CompletableFuture<Entry.ReadResult> read(Url url, Entry.ReadOptions options) {
        try {
            Location location = locate(url);
            if (location.directory) throw new FsError(FsError.Code.IsADirectory, url, "is a directory: " + url.href());
            Object found = find(location).entry;
            if (options.ifMatch != null) match(location, found, options.ifMatch);
            if (!(found instanceof File)) throw new FsError(FsError.Code.IsADirectory, url, "is a directory: " + url.href());
            File entry = (File) found;
            byte[] bytes = slice(entry.content, options.start, options.end);
            return CompletableFuture.completedFuture(new Entry.ReadResult(new ByteArrayInputStream(bytes),
                    capabilities.conditional != null && capabilities.conditional.read ? entry.version : null));
        } catch (Throwable error) {
            return FsProvider.failed(error);
        }
    }

    // 相当于 typed array 的 {@code slice(start, end)}
    static byte[] slice(byte[] content, Long start, Long end) {
        int from = start == null ? 0 : (int) clamp(start, content.length);
        int to = (int) clamp(end, content.length);
        if (to < from) to = from;
        return Arrays.copyOfRange(content, from, to);
    }

    static long clamp(Long index, int size) {
        if (index == null) return size;
        return index < 0 ? Math.max(index + size, 0) : Math.min(index, size);
    }

    @Override
    public CompletableFuture<Entry.WriteResult> write(Url url, InputStream body, Entry.WriteOptions options) {
        try {
            Location location = locate(url);
            if (location.directory) throw new FsError(FsError.Code.IsADirectory, url, "is a directory: " + url.href());
            boolean exclusive = Boolean.TRUE.equals(options.exclusive);
            String ifMatch = options.ifMatch;
            // 在消费 body 前后各检查一次，因为条目可能在此期间改变
            java.util.function.Supplier<Lookup> target = () -> {
                if (ifMatch != null) {
                    Object entry = null;
                    try {
                        entry = lookup(location).entry;
                    } catch (FsError error) {
                        // 缺失的父目录使文件缺失
                        if (error.code != FsError.Code.NotFound) throw error;
                    }
                    match(location, entry, ifMatch);
                }
                return target(location, exclusive);
            };
            target.get();
            // body 的错误原样保留，文件不变
            byte[] content;
            try {
                content = collect(body);
            } catch (IOException error) {
                return FsProvider.failed(error);
            }
            Lookup dest = target.get();
            File file = createFile(content);
            place(dest.parent, dest.name, file);
            notify(location.root, location.names, false);
            return CompletableFuture.completedFuture(new Entry.WriteResult(file.version));
        } catch (Throwable error) {
            return FsProvider.failed(error);
        }
    }

    @Override
    public CompletableFuture<Void> access(Url url, Entry.AccessMode mode) {
        try {
            find(locate(url));
            return FsProvider.done();
        } catch (Throwable error) {
            return FsProvider.failed(error);
        }
    }

    @Override
    public CompletableFuture<Void> rename(Url src, Url dest) {
        try {
            Location from = locate(src);
            Location to = locate(dest);
            Lookup source = find(from);
            if (source.parent == null) throw new FsError(FsError.Code.PermissionDenied, src, "cannot rename the root " + src.href());
            Lookup target = lookup(to);
            if (target.parent == null) throw new FsError(FsError.Code.PermissionDenied, dest, "cannot replace the root " + dest.href());
            if (to.directory && !(source.entry instanceof Directory)) {
                throw new FsError(FsError.Code.NotADirectory, dest, "not a directory: " + dest.href());
            }
            if (source.entry == target.entry) return FsProvider.done();
            if (from.root.equals(to.root) && startsWith(to.names, from.names)) {
                throw new FsError(FsError.Code.InvalidPath, dest, "cannot move " + src.href() + " into itself");
            }
            if (target.entry != null) {
                if (source.entry instanceof File && target.entry instanceof Directory) {
                    throw new FsError(FsError.Code.IsADirectory, dest, "is a directory: " + dest.href());
                }
                if (source.entry instanceof Directory && target.entry instanceof File) {
                    throw new FsError(FsError.Code.NotADirectory, dest, "not a directory: " + dest.href());
                }
                if (target.entry instanceof Directory && !((Directory) target.entry).children.isEmpty()) {
                    throw new FsError(FsError.Code.DirectoryNotEmpty, dest, "directory not empty: " + dest.href());
                }
            }
            unlink(source.parent, source.name);
            // 与写入不同，替换文件的 rename 改变目标目录的条目
            target.parent.children.put(target.name, source.entry);
            target.parent.mtime = new Date();
            notifyTree(to.root, to.names, source.entry);
            return FsProvider.done();
        } catch (Throwable error) {
            return FsProvider.failed(error);
        }
    }

    @Override
    public CompletableFuture<Void> remove(Url url, Entry.RemoveOptions options) {
        try {
            Location location = locate(url);
            Lookup lookup = find(location);
            if (lookup.parent == null) throw new FsError(FsError.Code.PermissionDenied, url, "cannot remove the root " + url.href());
            if (lookup.entry instanceof Directory && !((Directory) lookup.entry).children.isEmpty() && !Boolean.TRUE.equals(options.recursive)) {
                throw new FsError(FsError.Code.DirectoryNotEmpty, url, "directory not empty: " + url.href());
            }
            unlink(lookup.parent, lookup.name);
            return FsProvider.done();
        } catch (Throwable error) {
            return FsProvider.failed(error);
        }
    }

    @Override
    public CompletableFuture<Entry.Stats> stat(Url url, Entry.StatOptions options) {
        try {
            Location location = locate(url);
            Object entry = find(location).entry;
            Entry.Stats stats;
            if (entry instanceof File) {
                File file = (File) entry;
                stats = new Entry.Stats(Entry.Type.file, file.content.length, new Date(file.mtime.getTime()), null, null, null,
                        // 子类可以声明其他能力
                        Boolean.TRUE.equals(capabilities.conditional.stat) ? file.version : null);
            } else {
                stats = new Entry.Stats(Entry.Type.directory, 0, new Date(((Directory) entry).mtime.getTime()), null, null, null, null);
            }
            return CompletableFuture.completedFuture(stats);
        } catch (Throwable error) {
            return FsProvider.failed(error);
        }
    }

    @Override
    public Iterable<Entry.DirEntry> readdir(Url url) {
        Location location = locate(url);
        Object entry = find(location).entry;
        if (!(entry instanceof Directory)) throw new FsError(FsError.Code.NotADirectory, url, "not a directory: " + url.href());
        // 迭代开始时的条目
        List<Entry.DirEntry> entries = new ArrayList<>();
        for (Map.Entry<String, Object> child : ((Directory) entry).children.entrySet()) {
            entries.add(new Entry.DirEntry(child.getKey(), child.getValue() instanceof File ? Entry.Type.file : Entry.Type.directory));
        }
        return entries;
    }

    @Override
    public CompletableFuture<Void> mkdir(Url url, Entry.MkdirOptions options) {
        try {
            Location location = locate(url);
            if (!Boolean.TRUE.equals(options.recursive)) {
                Lookup lookup = lookup(location);
                if (lookup.entry != null) throw new FsError(FsError.Code.AlreadyExists, url, "file already exists: " + url.href());
                place(lookup.parent, lookup.name, createDirectory());
                return FsProvider.done();
            }
            // {@code lookup()} 创建缺失的父目录
            Lookup lookup = lookup(location, true);
            if (lookup.entry instanceof File) throw new FsError(FsError.Code.AlreadyExists, url, "file already exists: " + url.href());
            if (lookup.entry == null) place(lookup.parent, lookup.name, createDirectory());
            return FsProvider.done();
        } catch (Throwable error) {
            return FsProvider.failed(error);
        }
    }

    @Override
    public CompletableFuture<Void> copy(Url src, Url dest, Entry.WriteOptions options) {
        try {
            Location from = locate(src);
            Location to = locate(dest);
            if (from.directory) throw new FsError(FsError.Code.IsADirectory, src, "is a directory: " + src.href());
            if (to.directory) throw new FsError(FsError.Code.IsADirectory, dest, "is a directory: " + dest.href());
            File entry = (File) find(from).entry;
            Lookup target = target(to, Boolean.TRUE.equals(options.exclusive));
            // 内容从不被修改，因此共享
            place(target.parent, target.name, createFile(entry.content));
            notify(to.root, to.names, false);
            return FsProvider.done();
        } catch (Throwable error) {
            return FsProvider.failed(error);
        }
    }

    @Override
    public Watcher.Disposable2 watch(Watcher watcher) {
        Object filter = watcher.options == null ? null : watcher.options.filter;
        Subscription subscription = new Subscription(watcher, locate(watcher.url), filter == null ? null : Filter.create(filter));
        subscriptions.add(subscription);
        watcher.emit("ready");
        return () -> {
            subscriptions.remove(subscription);
            return null;
        };
    }

    // 报告放在 {@code names} 处的 {@code entry} 的每个文件的改变
    void notifyTree(String root, List<String> names, Object entry) {
        if (entry instanceof File) {
            notify(root, names, false);
            return;
        }
        for (Map.Entry<String, Object> child : ((Directory) entry).children.entrySet()) {
            List<String> below = new ArrayList<>(names);
            below.add(child.getKey());
            notifyTree(root, below, child.getValue());
        }
    }

    void notify(String root, List<String> names, boolean isDirectory) {
        Url url = null;
        for (Subscription subscription : new ArrayList<>(subscriptions)) {
            Watcher watcher = subscription.watcher;
            if (!subscription.location.root.equals(root) || !startsWith(names, subscription.location.names)) continue;
            if (subscription.keep != null) {
                try {
                    // 被 filter 排除的目录排除其下的条目
                    int base = subscription.location.names.size();
                    boolean kept = true;
                    for (int end = base + 1; kept && end <= names.size(); end++) {
                        kept = subscription.keep.test(String.join("/", names.subList(base, end)), end < names.size() || isDirectory);
                    }
                    if (!kept) continue;
                } catch (Throwable error) {
                    watcher.emit("error", error);
                    continue;
                }
            }
            if (url == null) url = fs.resolve(names, Url.parse(root + "/"));
            watcher.emit("change", url);
        }
    }

    /** 配置：{@code mount} 为 scheme、URL 或空串；{@code files} 为初始条目。 */
    public static final class Config {
        public String mount = "memory:";
        public Map<String, Object> files;

        public Config() {}

        public Config(String mount, Map<String, Object> files) {
            this.mount = mount;
            this.files = files;
        }
    }
}
