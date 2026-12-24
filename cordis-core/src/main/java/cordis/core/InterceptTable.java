package cordis.core;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * 上下文的拦截映射（context.ts 的 {@code ctx[Context.intercept]}）：
 * 服务名到拦截元数据，沿节点链继承。
 */
public final class InterceptTable {
    static final InterceptTable EMPTY = new InterceptTable(null, Collections.emptyMap());

    public final InterceptTable parent;
    private final Map<String, Object> own;

    private InterceptTable(InterceptTable parent, Map<String, Object> own) {
        this.parent = parent;
        this.own = own;
    }

    static InterceptTable root() {
        return new InterceptTable(null, new HashMap<>());
    }

    InterceptTable set(String name, Object config) {
        Map<String, Object> map = new HashMap<>();
        map.put(name, config);
        return new InterceptTable(this, map);
    }

    /** 本节点自有的拦截配置。 */
    public Map<String, Object> own() {
        return Collections.unmodifiableMap(own);
    }

    public boolean hasOwn(String name) {
        return own.containsKey(name);
    }

    /** {@code name in intercept}：在本节点或某个祖先节点上有绑定。 */
    public boolean contains(String name) {
        for (InterceptTable node = this; node != null; node = node.parent) {
            if (node.own.containsKey(name)) return true;
        }
        return false;
    }

    public Object getOwn(String name) {
        return own.get(name);
    }
}
