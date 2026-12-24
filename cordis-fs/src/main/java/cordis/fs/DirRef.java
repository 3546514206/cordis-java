package cordis.fs;

import java.util.ArrayList;
import java.util.List;

/**
 * 对一个目录的引用。创建它不进行 I/O。它的 URL 以 {@code /} 结尾，作为传给 {@link #dir(Object)} 与
 * {@link #file(Object)} 的路径的基 URL。相对它解析的路径可以离开它，如 {@code ../x} 或 {@code /x}。
 */
public class DirRef extends EntryRef {
    /** 带结尾 {@code /} 的 {@code url} 副本。 */
    public DirRef(Fs fs, Url url) {
        super(fs, normalize(url));
    }

    DirRef(Fs fs, Url url, Entry.Type type) {
        super(fs, normalize(url), type);
    }

    private static Url normalize(Url url) {
        Url copy = Url.parse(url.href());
        Paths.assertLocation(copy);
        if (!copy.isHierarchical()) {
            throw new FsError(FsError.Code.InvalidPath, copy, "expected a location with a hierarchical path, got " + copy.href());
        }
        if (!copy.pathname().endsWith("/")) copy = copy.withPathname(copy.pathname() + "/");
        return copy;
    }

    /** 创建对目录的引用，{@code path} 相对本目录解析。 */
    public DirRef dir(Object path) {
        return new DirRef(fs, fs.resolve(path, url));
    }

    /** 创建对文件的引用，{@code path} 相对本目录解析。 */
    public FileRef file(Object path) {
        return new FileRef(fs, fs.resolve(path, url));
    }

    /**
     * 以未指定的顺序列出目录的条目。迭代开始时路由位置。迭代中增删的条目可能列出也可能不列出。
     * 失败，包括位置缺失或不是目录，从迭代中抛出。
     */
    public Iterable<EntryRef> list() {
        return fs.list(url);
    }

    /** 以列表列出条目。 */
    public List<EntryRef> entries() {
        List<EntryRef> out = new ArrayList<>();
        for (EntryRef entry : list()) out.add(entry);
        return out;
    }
}
