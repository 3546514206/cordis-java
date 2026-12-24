package cordis.include;

import cordis.spec.Expression;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 尚未写回文件的声明变更，移植自 journal.ts。 */
public final class Journal {
    /** 条目作为组时所用的组件名。 */
    public static final String GROUP_NAME = "@cordisjs/group";

    /** 表示 TS 的 {@code undefined}：变更中删除该键，或记录尚未指定父级。 */
    public static final Object UNDEFINED = new Object() {
        @Override
        public String toString() {
            return "undefined";
        }
    };

    private Journal() {}

    /** 声明对象；对应 TS 的 {@code SpecConfig}。 */
    public static Map<String, Object> options(Object value) {
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) value;
        return map;
    }

    /** 组条目的成员列表；其他条目返回 {@code null}。 */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> members(Map<String, Object> options) {
        if (options == null || !GROUP_NAME.equals(options.get("name"))) return null;
        Object config = options.get("config");
        if (Expression.isRawValue(config) && Expression.rawValue(config) instanceof List) {
            return (List<Map<String, Object>>) Expression.rawValue(config);
        }
        return null;
    }

    /** 声明变更的基类。 */
    public static abstract class JournalRecord {
        public final String kind;

        JournalRecord(String kind) {
            this.kind = kind;
        }
    }

    /** 删除条目。 */
    public static final class Remove extends JournalRecord {
        public static final Remove INSTANCE = new Remove();

        private Remove() {
            super("remove");
        }

        @Override
        public String toString() {
            return "{kind: remove}";
        }
    }

    /** 新建或修改条目。 */
    public static final class Upsert extends JournalRecord {
        /** 条目在运行时创建，文件里还没有。 */
        public boolean created;
        /** 条目所在的组（{@code null} 为根列表），或 {@link #UNDEFINED} 表示留在原处。 */
        public Object parent = UNDEFINED;
        /** 在 {@code parent} 内的下标，创建与转移时使用。 */
        public double position;
        /** 改动的键；值为 {@link #UNDEFINED} 的键被删除。 */
        public Map<String, Object> changes = new LinkedHashMap<>();

        public Upsert() {
            super("upsert");
        }

        public Upsert(boolean created, Object parent, double position, Map<String, Object> changes) {
            super("upsert");
            this.created = created;
            this.parent = parent;
            this.position = position;
            this.changes = changes;
        }

        @Override
        public String toString() {
            return "{kind: upsert, created: " + created + ", parent: " + parent + ", position: " + position + ", changes: " + changes + "}";
        }
    }

    /** {@code options} 相对 {@code legacy} 改动的键，不含 {@code id}。 */
    public static Map<String, Object> diffOptions(Map<String, Object> legacy, Map<String, Object> options) {
        Map<String, Object> changes = new LinkedHashMap<>();
        Set<String> keys = new LinkedHashSet<>(legacy.keySet());
        keys.addAll(options.keySet());
        for (String key : keys) {
            if (key.equals("id")) continue;
            if (Expression.deepEqual(legacy.get(key), options.get(key))) continue;
            changes.put(key, options.get(key));
        }
        return changes;
    }

    /** 把同一成员的较新记录折叠进较早的记录。 */
    public static JournalRecord mergeRecords(JournalRecord older, JournalRecord newer) {
        if (older == null) return newer;
        if (newer instanceof Remove) {
            // 创建后尚未写回就被删除的条目不留痕迹
            return older instanceof Upsert && ((Upsert) older).created ? null : newer;
        }
        Upsert next = (Upsert) newer;
        if (older instanceof Remove) {
            return new Upsert(false, next.parent, next.position, next.changes);
        }
        Upsert prev = (Upsert) older;
        boolean relocated = next.parent != UNDEFINED;
        Map<String, Object> changes = new LinkedHashMap<>(prev.changes);
        changes.putAll(next.changes);
        return new Upsert(prev.created, relocated ? next.parent : prev.parent, relocated ? next.position : prev.position, changes);
    }

    public static void merge(Map<String, JournalRecord> journal, String id, JournalRecord record) {
        JournalRecord merged = mergeRecords(journal.get(id), record);
        if (merged != null) {
            journal.put(id, merged);
        } else {
            journal.remove(id);
        }
    }

    /** 按索引展平后的一个条目。 */
    public static final class FlatEntry {
        /** 父组的 id，根列表为 {@code null}。 */
        public final String parent;
        public final int position;
        public final Map<String, Object> options;
        /** 持有该条目的列表。 */
        public final List<Map<String, Object>> list;

        FlatEntry(String parent, int position, Map<String, Object> options, List<Map<String, Object>> list) {
            this.parent = parent;
            this.position = position;
            this.options = options;
            this.list = list;
        }

        @Override
        public String toString() {
            return "{parent: " + parent + ", position: " + position + ", options: " + options + "}";
        }
    }

    /** 以 id 索引每个条目，成员包含在内。 */
    public static Map<String, FlatEntry> flatten(List<Map<String, Object>> data) {
        return flatten(data, null, new LinkedHashMap<>());
    }

    public static Map<String, FlatEntry> flatten(List<Map<String, Object>> data, String parent, Map<String, FlatEntry> result) {
        for (int position = 0; position < data.size(); position++) {
            Map<String, Object> options = data.get(position);
            String id = idOf(options);
            if (id != null) result.put(id, new FlatEntry(parent, position, options, data));
            List<Map<String, Object>> list = members(options);
            if (list != null) flatten(list, id != null ? id : null, result);
        }
        return result;
    }

    /** 条目的非空字符串 {@code id}。 */
    public static String idOf(Map<String, Object> options) {
        if (options == null) return null;
        Object id = options.get("id");
        return id instanceof String && !((String) id).isEmpty() ? (String) id : null;
    }

    /** 条目在其列表中的索引路径，只进入组条目。 */
    public static List<Object> findEntry(List<Map<String, Object>> list, String id) {
        for (int index = 0; index < list.size(); index++) {
            Map<String, Object> options = list.get(index);
            if (options != null && id.equals(options.get("id"))) {
                List<Object> path = new ArrayList<>();
                path.add(index);
                return path;
            }
            List<Map<String, Object>> children = members(options);
            if (children == null) continue;
            List<Object> path = findEntry(children, id);
            if (path != null) {
                List<Object> result = new ArrayList<>();
                result.add(index);
                result.add("config");
                result.addAll(path);
                return result;
            }
        }
        return null;
    }

    public static void applyChanges(Map<String, Object> options, Map<String, Object> changes) {
        applyChanges(options, changes, null);
    }

    public static void applyChanges(Map<String, Object> options, Map<String, Object> changes, java.util.function.Predicate<String> filter) {
        for (Map.Entry<String, Object> entry : changes.entrySet()) {
            String key = entry.getKey();
            if (filter != null && !filter.test(key)) continue;
            if (entry.getValue() == UNDEFINED) {
                options.remove(key);
            } else {
                // 日志保存自己的副本，独立于它应用到的每一棵树
                options.put(key, clone(entry.getValue()));
            }
        }
    }

    public static Map<String, Object> detach(List<Map<String, Object>> data, String id) {
        FlatEntry flat = flatten(data).get(id);
        if (flat == null) return null;
        flat.list.remove(flat.options);
        return flat.options;
    }

    /**
     * 把 {@code options} 放到 {@code parent}（组 id，或 {@code null} 表示根列表）的
     * {@code position} 处，下标超出长度时取末尾。{@code parent} 不存在或不是组时返回 {@code false}。
     */
    public static boolean place(List<Map<String, Object>> data, Map<String, Object> options, String parent, double position) {
        List<Map<String, Object>> list = data;
        if (parent != null) {
            FlatEntry group = flatten(data).get(parent);
            list = group != null ? members(group.options) : null;
            if (list == null) return false;
        }
        list.add((int) Math.min(position, list.size()), options);
        return true;
    }

    /** 警告回调：{@code format} 中的 {@code %C} 为条目 id，{@code %s} 为原因。 */
    @FunctionalInterface
    public interface Warn {
        void warn(String format, Object... args);
    }

    /**
     * 把日志覆盖到 {@code data} 上（原地修改）。{@code filter(id, key)} 限定应用的变更；
     * {@code key} 为 {@code null} 表示针对整个条目（创建、删除、转移）。
     */
    public static List<Map<String, Object>> applyJournal(
        List<Map<String, Object>> data,
        Map<String, JournalRecord> journal
    ) {
        return applyJournal(data, journal, (id, key) -> true, (format, args) -> {});
    }

    public static List<Map<String, Object>> applyJournal(
        List<Map<String, Object>> data,
        Map<String, JournalRecord> journal,
        java.util.function.BiPredicate<String, String> filter,
        Warn warn
    ) {
        for (Map.Entry<String, JournalRecord> entry : journal.entrySet()) {
            String id = entry.getKey();
            JournalRecord record = entry.getValue();
            if (!filter.test(id, null)) continue;
            if (record instanceof Remove) {
                detach(data, id);
                continue;
            }
            Upsert upsert = (Upsert) record;
            FlatEntry flat = flatten(data).get(id);
            if (flat == null) {
                Map<String, Object> options = new LinkedHashMap<>();
                options.put("id", id);
                applyChanges(options, upsert.changes, key -> filter.test(id, key));
                String parent = upsert.parent == UNDEFINED ? null : (String) upsert.parent;
                if (!place(data, options, parent, upsert.position)) {
                    warn.warn("cannot place entry %C: group %C not found", id, parent);
                }
                continue;
            }
            applyChanges(flat.options, upsert.changes, key -> filter.test(id, key));
            if (upsert.parent != UNDEFINED && !java.util.Objects.equals(flat.parent, upsert.parent)) {
                detach(data, id);
                if (!place(data, flat.options, (String) upsert.parent, upsert.position)) {
                    warn.warn("cannot transfer entry %C: group %C not found", id, upsert.parent);
                    place(data, flat.options, flat.parent, flat.position);
                }
            }
        }
        return data;
    }

    /** 与文件的冲突；文件总是获胜。 */
    public static final class Conflict {
        public final String id;
        public final String reason;

        Conflict(String id, String reason) {
            this.id = id;
            this.reason = reason;
        }

        @Override
        public String toString() {
            return "{id: " + id + ", reason: " + reason + "}";
        }
    }

    /**
     * 以三方比对把日志对齐到新的文件状态。文件赢得每个冲突：冲突的键从日志中丢弃，
     * 使树跟随文件，并逐一报告。
     *
     * <p>{@code fileOwned(id, key)} 把检查限定在文件能表达的范围内（补丁拥有的键和
     * 补丁插入的条目在别处）。</p>
     */
    public static List<Conflict> reconcile(
        Map<String, JournalRecord> journal,
        Map<String, FlatEntry> base,
        Map<String, FlatEntry> theirs,
        java.util.function.BiPredicate<String, String> fileOwned
    ) {
        List<Conflict> conflicts = new ArrayList<>();
        Iterator<String> it = journal.keySet().iterator();
        while (it.hasNext()) {
            String id = it.next();
            JournalRecord record = journal.get(id);
            if (!fileOwned.test(id, null)) continue;
            FlatEntry b = base.get(id);
            FlatEntry t = theirs.get(id);
            if (record instanceof Remove) {
                if (t == null) {
                    it.remove();
                } else if (b == null || !Expression.deepEqual(t.options, b.options)) {
                    conflicts.add(new Conflict(id, b != null ? "modified in file, removed at runtime" : "added in file, removed at runtime"));
                    it.remove();
                }
                continue;
            }
            Upsert upsert = (Upsert) record;
            if (t == null) {
                if (b != null) {
                    conflicts.add(new Conflict(id, "removed in file, modified at runtime"));
                    it.remove();
                }
                // 否则：运行时创建，文件里没有可冲突的内容
                continue;
            }
            if (upsert.created) upsert.created = false;
            for (String key : new ArrayList<>(upsert.changes.keySet())) {
                if (!fileOwned.test(id, key)) continue;
                Object bv = b != null ? b.options.get(key) : null;
                Object tv = t.options.get(key);
                if (Expression.deepEqual(bv, tv) || Expression.deepEqual(tv, upsert.changes.get(key))) continue;
                conflicts.add(new Conflict(id, "key \"" + key + "\" modified both in file and at runtime"));
                upsert.changes.remove(key);
            }
            if (upsert.parent != UNDEFINED && b != null && !java.util.Objects.equals(t.parent, b.parent) && !java.util.Objects.equals(t.parent, upsert.parent)) {
                conflicts.add(new Conflict(id, "transferred both in file and at runtime"));
                upsert.parent = UNDEFINED;
            }
            boolean transferred = upsert.parent != UNDEFINED && !java.util.Objects.equals(upsert.parent, t.parent);
            if (upsert.changes.isEmpty() && !transferred) {
                it.remove();
            }
        }
        return conflicts;
    }

    /** 把值当作列表。 */
    @SuppressWarnings("unchecked")
    public static <T> List<T> listCast(Object value) {
        return (List<T>) value;
    }

    /** 深拷贝：Map、List 与 {@code RawValue} 包装递归复制，其余值原样返回。 */
    @SuppressWarnings("unchecked")
    public static <T> T clone(Object value) {
        if (value instanceof Expression.RawValue) {
            return (T) new Expression.RawValue(clone(((Expression.RawValue) value).value));
        }
        if (value instanceof Map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                copy.put(String.valueOf(entry.getKey()), clone(entry.getValue()));
            }
            return (T) copy;
        }
        if (value instanceof List) {
            List<Object> copy = new ArrayList<>();
            for (Object item : (List<?>) value) copy.add(clone(item));
            return (T) copy;
        }
        return (T) value;
    }
}
