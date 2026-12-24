package cordis.core;

/**
 * 可选的实例方法，在类组件构造之后运行；其返回值
 * 被收集为副作用。对应 fiber.ts 的 {@code Service.init} /
 * 类组件的 {@code [Service.init]()} 钩子。
 */
@FunctionalInterface
public interface Initializable {
    Object init() throws Throwable;
}
