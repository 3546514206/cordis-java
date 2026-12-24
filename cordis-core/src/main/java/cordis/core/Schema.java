package cordis.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 激活或更新前应用到组件配置上的校验器。
 * component.ts 所用 Standard Schema V1 接口的 Java 替身。
 *
 * <p>{@link #validate} 返回解析后的值，异步校验时返回它的
 * {@link java.util.concurrent.CompletableFuture}。校验失败通过抛出
 * {@link ValidationError} 报告。</p>
 */
@FunctionalInterface
public interface Schema {
    Object validate(Object value) throws Throwable;

    /** 一条校验问题；对应 {@code StandardSchemaV1.Issue}。 */
    final class Issue {
        public final String message;
        public final List<Object> path;

        public Issue(String message, Object... path) {
            this.message = message;
            this.path = new ArrayList<>(Arrays.asList(path));
        }

        @Override
        public String toString() {
            return message;
        }
    }
}
