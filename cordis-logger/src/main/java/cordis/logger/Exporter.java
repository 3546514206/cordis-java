package cordis.logger;

import java.util.Collections;
import java.util.Map;

/**
 * 日志输出端。TS 里 {@code colors} / {@code maxLength} / {@code levels} / {@code formatters}
 * 是普通属性（也可以是会抛错的 getter），这里统一用可覆写的访问器表示；
 * 返回 {@code null} 表示未指定。
 */
public interface Exporter {
    /** 颜色深度：{@code 0} 或 {@code null} 关闭，{@code 1} 为 16 色，{@code 2} 及以上为 256 色与装饰。 */
    default Integer colors() {
        return null;
    }

    /** 每行格式化后的最大字符数，超过则截断（默认 {@code 10240}）。 */
    default Integer maxLength() {
        return null;
    }

    /** 各 logger 的严重级别阈值，{@code default} 为兜底键。 */
    default Map<String, Integer> levels() {
        return null;
    }

    /** 按说明符字符覆盖内建格式化器的自定义格式化器。 */
    default Map<Character, Formatter> formatters() {
        return null;
    }

    /** 接收一条结构化日志；返回 {@link java.util.concurrent.CompletableFuture} 表示异步导出。 */
    Object export(Message message);
}
