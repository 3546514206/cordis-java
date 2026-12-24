package cordis.fs;

import java.security.SecureRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Predicate;

/** 写入时对目标与临时文件的处理，移植自 write.ts。 */
public final class Writes {
    private Writes() {}

    /** 临时文件的名字模式，watcher 据此识别它的写入事件。 */
    static final java.util.regex.Pattern TEMPORARY = java.util.regex.Pattern.compile("^\\.cordis-[0-9a-f]{12}\\.tmp$", java.util.regex.Pattern.CASE_INSENSITIVE);

    /** {@code name} 是否是一个临时文件的名字。 */
    public static boolean isTemporaryFile(String name) {
        return TEMPORARY.matcher(name).matches();
    }

    /** 由 {@code create} 独占创建的临时文件。 */
    @FunctionalInterface
    public interface Create {
        CompletableFuture<?> create(Url url) throws Throwable;
    }

    /** 一次操作创建临时文件的尝试次数状态，被占用的名字只重试一次。 */
    static final class Attempts {
        boolean retried;
    }

    // 在 {@code url} 旁的一个随机名字，不同于 {@code occupied} 与 {@code url} 自己的名字
    private static Url temporaryUrl(Url url, Url occupied) {
        String pathname = url.pathname();
        String leaf = Paths.decode(pathname.substring(pathname.lastIndexOf('/') + 1)).replaceAll("[. ]+$", "").toLowerCase();
        byte[] bytes = new byte[6];
        RANDOM.nextBytes(bytes);
        long id = 0;
        for (byte b : bytes) id = id * 256 + (b & 0xff);
        for (;;) {
            String name = String.format(".cordis-%012x.tmp", id);
            Url candidate = Url.resolve(name, url);
            if (!name.equals(leaf) && (occupied == null || !candidate.href().equals(occupied.href()))) return candidate;
            id = (id + 1) % (1L << 48);
        }
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * 由 {@code create} 在 {@code dest} 旁创建一个临时文件，{@code create} 以独占方式在给定位置创建文件，
     * 返回它的位置。该位置的 {@code AlreadyExists} 在另一个名字下重试，每次操作只重试一次。
     */
    public static CompletableFuture<Url> createTemporary(Url dest, Predicate<Url> owns, Create create) {
        return createTemporary(dest, owns, create, new Attempts());
    }

    static CompletableFuture<Url> createTemporary(Url dest, Predicate<Url> owns, Create create, Attempts attempts) {
        CompletableFuture<Url> out = new CompletableFuture<>();
        attempt(dest, owns, create, attempts, temporaryUrl(dest, null), out);
        return out;
    }

    private static void attempt(Url dest, Predicate<Url> owns, Create create, Attempts attempts, Url url, CompletableFuture<Url> out) {
        if (!owns.test(url)) {
            out.completeExceptionally(new FsError(FsError.Code.NotSupported, dest, "cannot stage a file in the mount of " + dest.href()));
            return;
        }
        CompletableFuture<?> result;
        try {
            result = create.create(url);
        } catch (Throwable error) {
            out.completeExceptionally(error);
            return;
        }
        result.whenComplete((v, error) -> {
            if (error == null) {
                out.complete(url);
                return;
            }
            error = FsError.unwrap(error);
            if (attempts.retried || !(error instanceof FsError) || ((FsError) error).code != FsError.Code.AlreadyExists
                    || ((FsError) error).url == null || !((FsError) error).url.href().equals(url.href())) {
                out.completeExceptionally(error);
                return;
            }
            attempts.retried = true;
            attempt(dest, owns, create, attempts, temporaryUrl(dest, url), out);
        });
    }

    /** 预留的临时文件，与要给内容的权限位。 */
    public static final class Reservation {
        /** 临时文件的位置。 */
        public final Url url;
        /** 要给内容的权限位；{@code null} 表示没有。 */
        public final Integer mode;

        Reservation(Url url, Integer mode) {
            this.url = url;
            this.mode = mode;
        }
    }

    /** 空内容的流。 */
    static java.io.InputStream empty() {
        return new java.io.ByteArrayInputStream(new byte[0]);
    }

    /**
     * 在 {@code dest} 旁创建一个空的临时文件，之后把无法再读一次的内容传进去，返回它与要给内容的权限位。
     * 已知权限位由传输给出，因此空文件是私有的。
     */
    public static CompletableFuture<Reservation> reserveFile(Url dest, FsProvider provider, Predicate<Url> owns, Integer mode) {
        Attempts attempts = new Attempts();
        return createTemporary(dest, owns, url -> provider.write(url, empty(), privateFile(mode != null)), attempts).thenCompose(url -> {
            if (mode != null || !FsProvider.supports(provider, "stat")) return CompletableFuture.completedFuture(new Reservation(url, mode));
            return provider.stat(url, new Entry.StatOptions(false)).handle((stats, error) -> error == null ? stats : null).thenCompose(stats -> {
                if (stats == null || stats.mode == null || (stats.mode & 0200) != 0) return CompletableFuture.completedFuture(new Reservation(url, mode));
                // 0444 这样的缺省权限位允许创建，但不允许再次打开来传输
                return provider.remove(url, new Entry.RemoveOptions(false, false)).handle((v, error) -> error).thenCompose(error -> {
                    if (error == null) return reserveAgain(dest, provider, owns, attempts, stats);
                    error = FsError.unwrap(error);
                    if (error instanceof FsError && ((FsError) error).code == FsError.Code.NotFound) return FsProvider.failed(error);
                    // 模糊的失败可能在删除之后到达：有身份信息时检查条目身份，否则只在明确拒绝后重试清理
                    final Throwable cause = error;
                    boolean retained = error instanceof FsError && (((FsError) error).code == FsError.Code.Busy || ((FsError) error).code == FsError.Code.PermissionDenied);
                    CompletableFuture<Boolean> check = CompletableFuture.completedFuture(retained);
                    if (stats.ino != null) {
                        check = provider.stat(url, new Entry.StatOptions(false)).handle((entry, e) -> entry != null
                                && stats.ino.equals(entry.ino) && stats.dev != null && stats.dev.equals(entry.dev));
                    }
                    return check.thenCompose(retainedNow -> {
                        if (!retainedNow) return CompletableFuture.completedFuture(null);
                        return provider.remove(url, new Entry.RemoveOptions(false, false)).handle((v, e) -> null);
                    }).thenCompose(v -> FsProvider.<Reservation>failed(cause));
                });
            });
        });
    }

    private static CompletableFuture<Reservation> reserveAgain(Url dest, FsProvider provider, Predicate<Url> owns, Attempts attempts, Entry.Stats stats) {
        return createTemporary(dest, owns, url -> provider.write(url, empty(), privateFile(true)), attempts)
                .thenApply(url -> new Reservation(url, stats.mode));
    }

    private static Entry.WriteOptions privateFile(boolean privateFile) {
        return new Entry.WriteOptions(true, privateFile ? 0600 : null, false, null);
    }

    /** {@code url} 处条目本身的元数据，缺失时为 {@code null}。 */
    static CompletableFuture<Entry.Stats> lstat(Url url, FsProvider provider) {
        if (!FsProvider.supports(provider, "stat")) {
            CompletableFuture<Entry.Stats> out = new CompletableFuture<>();
            out.complete(null);
            return out;
        }
        return provider.stat(url, new Entry.StatOptions(false)).exceptionally(error -> {
            error = FsError.unwrap(error);
            if (error instanceof FsError && ((FsError) error).code == FsError.Code.NotFound) return null;
            throw new CompletionException(error);
        });
    }

    /** 文件目标及其元数据（存在时）。 */
    public static final class Target {
        /** 目标位置。 */
        public final Url url;
        /** 目标的元数据；{@code null} 表示不存在。 */
        public final Entry.Stats stats;

        Target(Url url, Entry.Stats stats) {
            this.url = url;
            this.stats = stats;
        }
    }

    /**
     * 找到对 {@code url} 的写入给内容的文件，及其存在时的元数据。以 {@code "/" } 结尾的位置是目录，不带元数据返回；
     * 没有 {@code realpath()} 时 provider 不解析链接；有则解析链接，末段的悬空链接也解析，解析结果须属于同一挂载，
     * 否则 {@code CrossesDevices}。要暂存的文件须位于有层级路径的位置。
     */
    public static CompletableFuture<Target> fileTarget(Url url, String prefix, FsProvider provider, Predicate<Url> owns, boolean staged) {
        java.util.function.Consumer<Url> assertStageable = dest -> {
            if (staged && !dest.isHierarchical()) {
                throw new FsError(FsError.Code.NotSupported, url, "cannot stage a file beside " + dest.href());
            }
        };
        if (url.isHierarchical() && url.pathname().endsWith("/")) return CompletableFuture.completedFuture(new Target(url, null));
        if (!FsProvider.supports(provider, "realpath")) {
            assertStageable.accept(url);
            return lstat(url, provider).thenApply(stats -> new Target(url, stats));
        }
        boolean atPath = !prefix.isEmpty() && !prefix.endsWith(":");
        String boundary = url.isHierarchical() ? (atPath ? prefix : Url.resolve("/", url).href()) : null;
        boolean parents = boundary != null && url.href().substring(boundary.length()).contains("/");
        CompletableFuture<Target> result;
        if (!(parents && !prefix.isEmpty()) && FsProvider.supports(provider, "stat")) {
            result = lstat(url, provider).thenCompose(stats -> {
                if (stats == null || stats.type != Entry.Type.symlink) {
                    assertStageable.accept(url);
                    return CompletableFuture.completedFuture(new Target(url, stats));
                }
                return resolve(url, prefix, provider, owns, atPath, assertStageable);
            });
        } else {
            result = resolve(url, prefix, provider, owns, atPath, assertStageable);
        }
        return result;
    }

    private static CompletableFuture<Target> resolve(Url url, String prefix, FsProvider provider, Predicate<Url> owns, boolean atPath, java.util.function.Consumer<Url> assertStageable) {
        return provider.realpath(url).thenCompose(real -> {
            Url dest = real.url;
            CompletableFuture<Url> resolved = CompletableFuture.completedFuture(dest);
            if (!owns.test(dest) && atPath && !Url.parse(prefix).pathname().equals("/")) {
                resolved = provider.realpath(Url.parse(prefix)).thenApply(base -> {
                    String baseHref = base.url.href().replaceAll("/+$", "");
                    if (dest.href().equals(baseHref)) return Url.parse(prefix);
                    if (dest.href().startsWith(baseHref + "/")) return Url.parse(prefix + dest.href().substring(baseHref.length() + 1));
                    return dest;
                });
            }
            return resolved.thenCompose(finalDest -> {
                if (!owns.test(finalDest)) {
                    throw new FsError(FsError.Code.CrossesDevices, url, "cannot write through " + url.href() + " into another mount at " + finalDest.href());
                }
                if (finalDest.isHierarchical() && finalDest.pathname().endsWith("/")) return CompletableFuture.completedFuture(new Target(finalDest, null));
                assertStageable.accept(finalDest);
                return lstat(finalDest, provider).thenApply(stats -> new Target(finalDest, stats));
            });
        });
    }
}
