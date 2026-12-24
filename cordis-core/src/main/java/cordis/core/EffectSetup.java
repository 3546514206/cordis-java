package cordis.core;

import java.util.concurrent.CompletableFuture;

/**
 * 副作用的 setup 主体。返回值决定副作用的形态
 * （对应 fiber.ts 的 {@code Effect}）：
 *
 * <ul>
 *   <li>{@code null} —— 没有需要回滚的东西；</li>
 *   <li>{@link Disposable} —— 单个清理器；</li>
 *   <li>{@link Iterable} of {@link Disposable} —— 同步生成清理器的生成器；</li>
 *   <li>{@link CompletableFuture}，落定为上述之一 —— 异步 setup；</li>
 *   <li>{@link AsyncEffectIterator} —— 异步生成清理器的生成器。</li>
 * </ul>
 */
@FunctionalInterface
public interface EffectSetup {
    Object run() throws Throwable;
}
