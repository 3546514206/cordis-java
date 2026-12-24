package cordis.logger;

/** 占位符格式化器：把一个参数渲染为文本片段。 */
@FunctionalInterface
public interface Formatter {
    Object format(Object value, Exporter exporter, Message message);
}
