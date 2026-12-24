package cordis.fs;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiPredicate;

/** 把 {@code WatchOptions.filter} 转成对被观察目录之下相对路径的断言，移植自 filter.ts。 */
public final class Filter {
    private Filter() {}

    /** 一个过滤函数：参数为相对路径（以 {@code /} 分隔）与是否为目录。 */
    @FunctionalInterface
    public interface Predicate2 extends BiPredicate<String, Boolean> {
        @Override
        default boolean test(String path, Boolean isDirectory) {
            return matches(path, isDirectory);
        }

        boolean matches(String path, boolean isDirectory);
    }

    private static final class Rule {
        final boolean negated;
        final java.util.function.Predicate<String> match;
        /** 第一个 glob 段之前的目录，被观察目录本身为空串 */
        final String base;
        boolean upward = true;

        Rule(boolean negated, java.util.function.Predicate<String> match, String base) {
            this.negated = negated;
            this.match = match;
            this.base = base;
        }
    }

    // {@code path} 是否为 {@code base} 或位于其下
    static boolean contains(String base, String path) {
        return base.isEmpty() || path.equals(base) || path.startsWith(base + "/");
    }

    // {@code match} 是否匹配 {@code path} 或它的某个祖先
    static boolean matchesUpward(java.util.function.Predicate<String> match, String path) {
        for (int end = path.length(); end > 0; end = path.lastIndexOf('/', end - 1)) {
            if (match.test(path.substring(0, end))) return true;
            if (end <= 0) break;
        }
        return false;
    }

    // 相对模式的 POSIX 归一化；越出被观察目录的模式返回 {@code null}
    static String normalize(String pattern) {
        if (pattern.startsWith("/")) return null;
        List<String> segments = new ArrayList<>();
        for (String segment : pattern.split("/")) {
            if (segment.isEmpty() || segment.equals(".")) continue;
            if (!segment.equals("..")) {
                segments.add(segment);
            } else if (segments.isEmpty()) {
                return null;
            } else {
                segments.remove(segments.size() - 1);
            }
        }
        return segments.isEmpty() ? "." : String.join("/", segments);
    }

    /** 把 {@code filter}（字符串数组或 {@link Predicate2}）转换为断言；越出的条目抛 {@code TypeError}。 */
    @SuppressWarnings("unchecked")
    public static Predicate2 create(Object filter) {
        if (filter instanceof Predicate2) return (Predicate2) filter;
        if (!(filter instanceof List) && !filter.getClass().isArray()) {
            throw new Versions.TypeError("expected a filter as an array or a function, got " + Paths.json(filter));
        }
        List<?> entries = filter instanceof List ? (List<?>) filter : java.util.Arrays.asList((Object[]) filter);
        List<Rule> rules = new ArrayList<>();
        for (Object item : entries) {
            String entry = (String) item;
            boolean negated = entry.startsWith("!");
            String pattern = normalize(negated ? entry.substring(1) : entry);
            if (pattern == null) {
                throw new Versions.TypeError("filter entry " + Paths.json(entry) + " leads outside the watched directory");
            }
            // 与真实路径比较，因此去掉转义
            String base = Glob.scanBase(pattern);
            rules.add(new Rule(negated, pattern.equals(".") ? path -> true : Glob.compile(pattern), base.equals(".") ? "" : base));
        }
        // 在一个被排除且之后没有包含模式的条目之下，没有条目会被到达，因此不必测试祖先
        for (int index = rules.size() - 1; index >= 0 && rules.get(index).negated; index--) {
            rules.get(index).upward = false;
        }
        return (path, isDirectory) -> {
            // 最后一个匹配条目或其祖先的模式决定
            int index = rules.size() - 1;
            for (; index >= 0; index--) {
                Rule rule = rules.get(index);
                if (rule.upward ? matchesUpward(rule.match, path) : rule.match.test(path)) break;
            }
            if (index >= 0 && !rules.get(index).negated) return true;
            // 目录在之后有包含模式可能到达其下时被保留
            if (!isDirectory) return false;
            for (int i = index + 1; i < rules.size(); i++) {
                Rule rule = rules.get(i);
                if (!rule.negated && (contains(rule.base, path) || contains(path, rule.base))) return true;
            }
            return false;
        };
    }
}
