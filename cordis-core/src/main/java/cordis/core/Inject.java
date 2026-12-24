package cordis.core;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 必需服务的声明（component.ts 的 {@code Inject}）：要么是名字列表，
 * 要么是服务名到拦截元数据的映射（无元数据则为 {@code null}）。
 */
public final class Inject {
    private Inject() {}

    /** 不带拦截元数据的名字。 */
    public static Map<String, Object> of(String... names) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String name : names) result.put(name, null);
        return result;
    }

    /** 名字到拦截元数据的映射；{@code null} 值保留为“无元数据”。 */
    public static Map<String, Object> of(Map<String, Object> inject) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (inject != null) result.putAll(inject);
        return result;
    }

    /** 把数组、映射或 {@code null} 声明规范化为普通映射。 */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> resolve(Object inject) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (inject == null) return result;
        if (inject instanceof List) {
            for (Object name : (List<?>) inject) result.put(String.valueOf(name), null);
        } else if (inject instanceof Map) {
            result.putAll((Map<String, Object>) inject);
        } else if (inject instanceof String) {
            result.put((String) inject, null);
        } else {
            throw new IllegalArgumentException("invalid inject declaration: " + inject);
        }
        return result;
    }

    /** @return 不可变的空声明。 */
    public static Map<String, Object> none() {
        return Collections.emptyMap();
    }
}
