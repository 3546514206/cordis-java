package cordis.fs;

/** 条件操作对版本的检查，移植自 version.ts 与 index.ts 的 {@code fileSize()}。 */
public final class Versions {
    private Versions() {}

    /** 检查 {@code ifMatch} 是一个字符串或省略。 */
    public static void checkVersion(Object value) {
        if (value != null && !(value instanceof String)) {
            throw new TypeError("expected `ifMatch` as a string, got " + (value == null ? "null" : typeName(value)));
        }
    }

    public static String typeName(Object value) {
        if (value instanceof String) return "string";
        if (value instanceof Boolean) return "boolean";
        if (value instanceof Number) return "number";
        if (value == null) return "undefined";
        return "object";
    }

    /** 类似于 JS 的 {@code TypeError}。 */
    public static final class TypeError extends RuntimeException {
        public TypeError(String message) {
            super(message);
        }
    }

    /** {@code url} 处的条目是否为版本 {@code ifMatch} 的文件，否则失败。 */
    public static void matchVersion(Url url, Entry.Stats stats, String ifMatch, String prefix) {
        if (stats == null) {
            throw new FsError(FsError.Code.VersionMismatch, url, "expected a file of version " + quote(ifMatch) + " at " + url.href() + ", found no entry");
        }
        if (stats.type != Entry.Type.file) {
            throw new FsError(FsError.Code.VersionMismatch, url, "expected a file of version " + quote(ifMatch) + " at " + url.href() + ", found a " + stats.type);
        }
        if (stats.version == null) {
            throw new FsError(FsError.Code.Unknown, url, "the provider mounted at " + prefix + " reports no version of the file at " + url.href());
        }
        if (!stats.version.equals(ifMatch)) {
            throw new FsError(FsError.Code.VersionMismatch, url, "expected a file of version " + quote(ifMatch) + " at " + url.href() + ", found version " + quote(stats.version));
        }
    }

    /** 相当于 {@code JSON.stringify} 一个字符串。 */
    public static String quote(String value) {
        return Paths.json(value);
    }

    /** 文件的字节数，不是文件或不是安全的非负整数时为 {@code null}。 */
    public static Long fileSize(Entry.Stats stats) {
        if (stats.type != Entry.Type.file || stats.size < 0 || stats.size > Slice.MAX_SAFE) return null;
        return stats.size;
    }

    /** provider 的 {@code stat()} 是否报告版本。 */
    public static boolean hasVersionedStat(FsProvider provider) {
        FsProvider.Capabilities capabilities = provider.capabilities();
        return capabilities != null && Boolean.TRUE.equals(capabilities.conditional.stat) && FsProvider.supports(provider, "stat");
    }
}
