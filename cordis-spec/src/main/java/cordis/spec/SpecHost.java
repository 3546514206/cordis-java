package cordis.spec;

import cordis.core.Context;
import cordis.core.Fiber;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * 容器通过 {@code ctx[Spec.hostKey]} 提供给其中声明的能力，移植自 index.ts 的 {@code SpecHost}。
 *
 * <p>除 {@link #ctx} 外的方法均可为 {@code null}。宿主把本接口的实例放进上下文属性
 * {@link Spec#hostKey}，子上下文沿原型链继承。</p>
 */
public interface SpecHost {
    /** 宿主的上下文：其 {@code std:fs} 解析相对的 {@code name}，其 {@code std:logger} 报告错误。 */
    Context ctx();

    /** 定位 {@code spec} 声明源码中 {@code path} 处（或其中 JS 表达式的 {@code offset} 处）的值。 */
    default Expression.SourceLocation locate(Spec spec, List<Object> path, Integer offset) {
        return null;
    }

    /** 报告 {@code spec} 内部 fiber 的一个生命周期步骤。 */
    default void report(String type, Fiber<?> fiber, Spec spec) {}

    /**
     * 固化 {@code spec} 组件写回的变更：
     * {@code config} 为自更新，{@code disabled: true} 为自行停用。
     */
    default void commit(Spec spec, java.util.Map<String, Object> patch) {}

    /** 登记 {@code spec}，在它构造时调用。 */
    default void attach(Spec spec) {}

    /** 通知 {@code spec} 正在卸载，{@code task} 在卸载完成后结束。 */
    default void detach(Spec spec, CompletableFuture<Void> task) {}

    /** 等待宿主的每个声明都稳定下来。 */
    default CompletableFuture<Void> settle() {
        return CompletableFuture.completedFuture(null);
    }
}
