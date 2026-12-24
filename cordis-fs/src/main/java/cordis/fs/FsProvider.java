package cordis.fs;

import java.io.InputStream;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 一个挂载之下位置的 provider，移植自 index.ts 的 {@code FsProvider}。操作以 {@link FsError}
 * 失败；缺失的方法由 {@link Fs} 以 {@code NotSupported} 报告（见 {@link #supports}）。
 */
public interface FsProvider {
    /** provider 自己实现的行为，对挂载的每个位置都成立。 */
    final class Capabilities {
        /** {@code "unsigned"} 接受省略或非负的边界，{@code "signed"} 接受所有边界；{@code null} 不支持范围。 */
        public String range;
        /** {@code write()} 与 {@code copy()} 一次替换整个文件，并接收 {@code atomic}。 */
        public Boolean atomic;
        /** {@code write()} 与 {@code copy()} 独占地创建文件，并接收 {@code exclusive}。 */
        public Boolean exclusive;
        /** 文件的版本。 */
        public Conditional conditional = new Conditional();

        /** 文件的版本；缺省的键为 {@code false}。 */
        public static final class Conditional {
            /** {@code stat()} 被实现，并为每个文件报告 {@code version}。 */
            public Boolean stat;
            /** {@code read()} 接收并检查 {@code ifMatch}。 */
            public Boolean read;
            /** {@code write()} 接收并检查 {@code ifMatch}。 */
            public Boolean write;
        }

        public Capabilities() {}

        public Capabilities(String range, Boolean atomic, Boolean exclusive, Boolean stat, Boolean read, Boolean write) {
            this.range = range;
            this.atomic = atomic;
            this.exclusive = exclusive;
            this.conditional.stat = stat;
            this.conditional.read = read;
            this.conditional.write = write;
        }

        public static Capabilities none() {
            return null;
        }
    }

    /** provider 声明的行为；{@code null} 表示没有声明。 */
    default Capabilities capabilities() {
        return null;
    }

    /** 打开文件内容；打开失败（含文件缺失）使结果失败，之后失败则使流出错。 */
    default CompletableFuture<Entry.ReadResult> read(Url url, Entry.ReadOptions options) {
        throw new UnsupportedOperationException();
    }

    /** 用 {@code body} 的数据替换文件内容，创建文件但不创建父目录。{@code body} 的错误使写入失败。 */
    default CompletableFuture<Entry.WriteResult> write(Url url, InputStream body, Entry.WriteOptions options) {
        throw new UnsupportedOperationException();
    }

    /** 当 {@code mode} 的操作已知会被拒绝时失败。 */
    default CompletableFuture<Void> access(Url url, Entry.AccessMode mode) {
        throw new UnsupportedOperationException();
    }

    /** 在挂载内重命名，原子地替换已存在的目标文件。 */
    default CompletableFuture<Void> rename(Url src, Url dest) {
        throw new UnsupportedOperationException();
    }

    /** 删除文件、空目录，或 {@code recursive} 时删除目录及其下全部条目；缺失时 {@code NotFound}。 */
    default CompletableFuture<Void> remove(Url url, Entry.RemoveOptions options) {
        throw new UnsupportedOperationException();
    }

    /** 报告条目的元数据，语义同 {@code Fs.stat()}。 */
    default CompletableFuture<Entry.Stats> stat(Url url, Entry.StatOptions options) {
        throw new UnsupportedOperationException();
    }

    /** 列出目录中条目的名字与类型。失败从迭代中抛出。 */
    default Iterable<Entry.DirEntry> readdir(Url url) {
        throw new UnsupportedOperationException();
    }

    /** 创建目录，语义同 {@code Fs.mkdir()}。 */
    default CompletableFuture<Void> mkdir(Url url, Entry.MkdirOptions options) {
        throw new UnsupportedOperationException();
    }

    /** 把文件复制到同一挂载内的位置，语义同文件情形的 {@code Fs.copy()}。 */
    default CompletableFuture<Void> copy(Url src, Url dest, Entry.WriteOptions options) {
        throw new UnsupportedOperationException();
    }

    /** 在 {@code url} 创建存储 {@code target} 的符号链接。 */
    default CompletableFuture<Void> symlink(String target, Url url) {
        throw new UnsupportedOperationException();
    }

    /** 返回符号链接存储的目标；其他条目以 {@code NotALink} 失败。 */
    default CompletableFuture<Entry.ReadlinkResult> readlink(Url url) {
        throw new UnsupportedOperationException();
    }

    /** 返回 {@code url} 在按存储规则解析每个符号链接之后指明的位置。 */
    default CompletableFuture<Entry.RealpathResult> realpath(Url url) {
        throw new UnsupportedOperationException();
    }

    /** 开始为 {@code watcher} 服务，返回撤销它的函数；之后不再报告任何事件。 */
    default Watcher.Disposable2 watch(Watcher watcher) {
        throw new UnsupportedOperationException();
    }

    /** provider 是否实现了 {@code name} 对应的操作（重写了接口方法）。 */
    static boolean supports(FsProvider provider, String name) {
        Set<String> set = SUPPORTED.computeIfAbsent(provider.getClass(), cls -> {
            Set<String> out = ConcurrentHashMap.newKeySet();
            for (java.lang.reflect.Method method : FsProvider.class.getMethods()) {
                try {
                    java.lang.reflect.Method own = cls.getMethod(method.getName(), method.getParameterTypes());
                    if (own.getDeclaringClass() != FsProvider.class) out.add(method.getName());
                } catch (NoSuchMethodException ignored) {
                    // 抽象类没有实现该方法
                }
            }
            return out;
        });
        return set.contains(name);
    }

    java.util.Map<Class<?>, Set<String>> SUPPORTED = new ConcurrentHashMap<>();

    /** 便捷：已完成的 {@code void} 结果。 */
    static CompletableFuture<Void> done() {
        return CompletableFuture.completedFuture(null);
    }

    /** 便捷：失败的结果。 */
    static <T> CompletableFuture<T> failed(Throwable error) {
        CompletableFuture<T> out = new CompletableFuture<>();
        out.completeExceptionally(error);
        return out;
    }
}
