package cordis.core;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * 上下文的隔离映射（context.ts 的 {@code ctx[Context.isolate]}）。
 *
 * <p>TS 把它保存为用 {@code Object.create} 创建的普通对象的原型链。
 * 这里的每个节点就是其中一环：一张可变的自有绑定映射加上父节点，
 * 所以 reflect.ts 里 {@code locate()} 的同一性比较可以原样沿用。</p>
 */
public final class IsolateTable {
    static final IsolateTable EMPTY = new IsolateTable(null, Collections.emptyMap());

    public final IsolateTable parent;
    private final Map<String, Object> own;

    private IsolateTable(IsolateTable parent, Map<String, Object> own) {
        this.parent = parent;
        this.own = own;
    }

    static IsolateTable root() {
        return new IsolateTable(null, new HashMap<>());
    }

    /** 在一个继承自本节点的副本上执行 {@code shadow[name] = label}。 */
    IsolateTable set(String name, Object label) {
        Map<String, Object> map = new HashMap<>();
        map.put(name, label);
        return new IsolateTable(this, map);
    }

    /** 原地执行 {@code this[name] ??= label}（只对根节点有意义）。 */
    void bindIfAbsent(String name, Object label) {
        if (!own.containsKey(name)) own.put(name, label);
    }

    /** 原地写入或移除（{@code label} 为 {@code null} 时）一条自有隔离标签。 */
    public void put(String name, Object label) {
        if (label == null) own.remove(name); else own.put(name, label);
    }

    /** 本节点自有映射的只读视图。 */
    public Map<String, Object> own() {
        return java.util.Collections.unmodifiableMap(own);
    }

    public boolean hasOwn(String name) {
        return own.containsKey(name);
    }

    /** 沿链查找；没有节点绑定 {@code name} 时为 {@code null}。 */
    public Object get(String name) {
        for (IsolateTable node = this; node != null; node = node.parent) {
            if (node.own.containsKey(name)) return node.own.get(name);
        }
        return null;
    }
}
