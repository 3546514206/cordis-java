package cordis.fs;

/**
 * 文件系统操作失败，移植自 error.ts。错误码集合会增长，调用方应保留默认分支。
 */
public class FsError extends RuntimeException {
    /** 错误码。 */
    public enum Code {
        /** 没有为该位置挂载 provider。 */
        NoProvider,
        /** provider 没有实现该操作，或存储不支持它。 */
        NotSupported,
        /** 位置或它的某个父目录不存在。 */
        NotFound,
        /** 操作要求位置不存在，而它存在。 */
        AlreadyExists,
        /** 路径的某一段不是目录，或对非目录执行目录操作。 */
        NotADirectory,
        /** 对目录执行文件操作。 */
        IsADirectory,
        /** 对非符号链接执行链接操作。 */
        NotALink,
        /** 操作要求目录为空，而它非空。 */
        DirectoryNotEmpty,
        /** 存储拒绝该操作。 */
        PermissionDenied,
        /** 条目正在使用；操作稍后可能成功。 */
        Busy,
        /** 两个位置不在同一个 provider 或设备上，无法作为一个操作完成。 */
        CrossesDevices,
        /** 条目不是条件操作要求的版本的文件，或缺失。 */
        VersionMismatch,
        /** 输入不是一个有效的位置。 */
        InvalidPath,
        /** 存储报告了没有其他类别可归的失败。 */
        Unknown
    }

    /** 错误码。 */
    public final Code code;
    /** 失败操作涉及的位置，没有时为 {@code null}。 */
    public final Url url;

    public FsError(Code code, Url url, String message) {
        super(message);
        this.code = code;
        this.url = url;
    }

    public FsError(Code code, Url url, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
        this.url = url;
    }

    /** 错误是否为给定码的 {@link FsError}。 */
    public static boolean is(Throwable error, Code code) {
        return error instanceof FsError && ((FsError) error).code == code;
    }

    /** 把异步链里的包装拆开。 */
    public static Throwable unwrap(Throwable error) {
        while ((error instanceof java.util.concurrent.CompletionException || error instanceof java.util.concurrent.ExecutionException)
            && error.getCause() != null) {
            error = error.getCause();
        }
        return error;
    }

    @Override
    public String toString() {
        return "FsError: " + getMessage();
    }
}
