package cordis.core;

import java.util.ArrayList;
import java.util.List;

import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/** cordis.core 的错误类型，均移植自 utils.ts / fiber.ts。 */
public final class Errors {
    private Errors() {}

    /** 值未通过 {@link Schema} 校验时抛出（utils.ts {@code ValidationError}）。 */
    public static class ValidationError extends RuntimeException {
        public final List<Schema.Issue> issues;

        public ValidationError(List<Schema.Issue> issues, String message) {
            super(format(message, issues));
            this.issues = issues;
        }

        public ValidationError(List<Schema.Issue> issues) {
            this(issues, "invalid config");
        }

        public static String format(String message, List<Schema.Issue> issues) {
            StringBuilder sb = new StringBuilder(message).append(":\n");
            for (int i = 0; i < issues.size(); i++) {
                Schema.Issue issue = issues.get(i);
                sb.append("  - ").append(issue.message);
                if (!issue.path.isEmpty()) {
                    StringBuilder path = new StringBuilder();
                    for (Object segment : issue.path) path.append('.').append(segment);
                    sb.append(" (at ").append(path.substring(1)).append(')');
                }
                if (i < issues.size() - 1) sb.append('\n');
            }
            return sb.toString();
        }
    }

    /** 操作在 fiber 当前生命周期状态下无法完成（fiber.ts {@code FiberError}）。 */
    public static class FiberError extends RuntimeException {
        public enum Code {
            NOT_LIVE("fiber is not live"), DISPOSED("fiber has been disposed"), PENDING("fiber is pending");

            public final String message;

            Code(String message) {
                this.message = message;
            }
        }

        public final Code code;

        public FiberError(Code code) {
            this(code, null);
        }

        public FiberError(Code code, List<String> missing) {
            super(missing == null ? code.message : code.message + ": missing " + String.join(", ", missing));
            this.code = code;
        }
    }

    /** 一次配置更新被更新的合法更新取代（fiber.ts）。 */
    public static class UpdateSupersededError extends RuntimeException {
        public UpdateSupersededError() {
            super("update superseded before it was accepted");
        }
    }

    /** 多个错误一起抛出（events.ts {@code AggregateError}）。 */
    public static class AggregateError extends RuntimeException {
        public List<Throwable> errors;

        public AggregateError(List<Throwable> errors, String message) {
            super(message);
            this.errors = errors;
        }
    }

    /**
     * 销毁过程中发生、并压下了更早一个错误的错误（utils.ts {@code SuppressedError}）。
     * {@code error} 是后发生的错误，{@code suppressed} 是先发生的。
     */
    public static class SuppressedError extends RuntimeException {
        public Throwable error;
        public Throwable suppressed;

        public SuppressedError(Throwable error, Throwable suppressed, String message) {
            super(message, error);
            this.error = error;
            this.suppressed = suppressed;
        }
    }

    /** 剥掉 CompletableFuture 加上的 CompletionException / ExecutionException 包装。 */
    public static Throwable unwrap(Throwable t) {
        while ((t instanceof CompletionException || t instanceof ExecutionException) && t.getCause() != null) {
            t = t.getCause();
        }
        return t;
    }

    /** 不声明地抛出受检异常。 */
    public static RuntimeException sneakyThrow(Throwable t) {
        if (t instanceof RuntimeException) throw (RuntimeException) t;
        if (t instanceof Error) throw (Error) t;
        throw new UndeclaredThrowable(t);
    }

    /** 经由 sneaky throw 逃出来的受检异常。 */
    public static class UndeclaredThrowable extends RuntimeException {
        public UndeclaredThrowable(Throwable cause) {
            super(cause);
        }
    }

    /** 形态不对的参数（fiber.ts 的 {@code TypeError}）。 */
    public static class TypeError extends RuntimeException {
        public TypeError(String message) {
            super(message);
        }
    }
}
