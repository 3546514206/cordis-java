package cordis.include;

import cordis.include.Journal.FlatEntry;
import cordis.include.Journal.JournalRecord;
import cordis.include.Journal.Upsert;
import cordis.include.Journal.Warn;
import cordis.spec.Expression;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** 叠在文件声明之上的补丁，移植自 patch.ts。 */
public final class Patch {
    private Patch() {}

    /** 补丁：{@code id} 为目标条目，{@code insert} 为追加的条目，其余键覆盖目标的键。 */
    public static Map<String, Object> patch(Object... kv) {
        return Expression.map(kv);
    }

    /**
     * 补丁树里一个条目或其中一个键的来源：文件、覆盖该键的补丁，或写入该条目的补丁。
     */
    public static abstract class EntryOwner {
        public final String type;

        private EntryOwner(String type) {
            this.type = type;
        }

        /** 来自文件。 */
        public static final class File extends EntryOwner {
            public File() {
                super("file");
            }

            @Override
            public String toString() {
                return "{type: file}";
            }
        }

        /** 键被第 {@code index} 个补丁覆盖。 */
        public static final class PatchOwner extends EntryOwner {
            /** 补丁列表中的下标。 */
            public final int index;

            public PatchOwner(int index) {
                super("patch");
                this.index = index;
            }

            @Override
            public String toString() {
                return "{type: patch, index: " + index + "}";
            }
        }

        /** 条目写在 {@code patches[index][key]} 里。 */
        public static final class Embedded extends EntryOwner {
            /** 补丁列表中的下标。 */
            public final int index;
            /** {@code insert} 或 {@code config}。 */
            public final String key;

            public Embedded(int index, String key) {
                super("embedded");
                this.index = index;
                this.key = key;
            }

            @Override
            public String toString() {
                return "{type: embedded, index: " + index + ", key: " + key + "}";
            }
        }
    }

    static final EntryOwner.File FILE = new EntryOwner.File();

    /** 写在 {@code patches[index][key]} 里的条目。 */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> embeddedList(List<Map<String, Object>> patches, EntryOwner.Embedded owner) {
        Map<String, Object> source = owner.index < patches.size() ? patches.get(owner.index) : null;
        Object value = source == null ? null : source.get(owner.key);
        Object list = owner.key.equals("config") ? (Expression.isRawValue(value) ? Expression.rawValue(value) : null) : value;
        return list instanceof List ? (List<Map<String, Object>>) list : null;
    }

    /** 补丁树里每个条目和键的来源。 */
    public static final class PatchIndex {
        private final Map<String, EntryOwner> owners;
        private final Map<String, Map<String, Integer>> keys;

        PatchIndex(Map<String, EntryOwner> owners, Map<String, Map<String, Integer>> keys) {
            this.owners = owners;
            this.keys = keys;
        }

        /** 整个条目的来源。 */
        public EntryOwner entry(String id) {
            if (id == null) return FILE;
            EntryOwner owner = owners.get(id);
            return owner != null ? owner : FILE;
        }

        /** 条目中一个键的来源。 */
        public EntryOwner key(String id, String key) {
            Map<String, Integer> overridden = keys.get(id);
            Integer index = overridden != null ? overridden.get(key) : null;
            return index == null ? entry(id) : new EntryOwner.PatchOwner(index);
        }

        public boolean fileOwned(String id, String key) {
            return (key == null ? entry(id) : key(id, key)).type.equals("file");
        }
    }

    public static final class PatchResult {
        public final List<Map<String, Object>> data;
        public final PatchIndex index;

        PatchResult(List<Map<String, Object>> data, PatchIndex index) {
            this.data = data;
            this.index = index;
        }
    }

    /**
     * 把 {@code patches} 叠到 {@code data} 的新副本上。补丁里的条目列表也会克隆，
     * 因此树拥有它挂载的每个条目。索引在同一遍里建立，未生效的补丁不拥有任何东西。
     */
    @SuppressWarnings("unchecked")
    public static PatchResult applyPatches(List<Map<String, Object>> data, List<Map<String, Object>> patches) {
        return applyPatches(data, patches, (format, args) -> {});
    }

    @SuppressWarnings("unchecked")
    public static PatchResult applyPatches(List<Map<String, Object>> data, List<Map<String, Object>> patches, Warn warn) {
        List<Map<String, Object>> tree = Journal.clone(data);
        Map<String, Map<String, Object>> entries = new HashMap<>();
        Map<String, EntryOwner> owners = new HashMap<>();
        Map<String, Map<String, Integer>> keys = new HashMap<>();

        for (Map<String, Object> options : tree) {
            if (options == null) continue;
            String id = Journal.idOf(options);
            if (id != null) {
                entries.put(id, options);
                owners.put(id, FILE);
                // 早先的覆盖针对的是被本条目替换掉的那个
                keys.remove(id);
            }
            List<Map<String, Object>> children = Journal.members(options);
            if (children != null) mount(children, FILE, entries, owners, keys);
        }

        for (int index = 0; index < patches.size(); index++) {
            Map<String, Object> source = patches.get(index);
            if (source == null) continue;
            Map<String, Object> patch = new LinkedHashMap<>(source);
            String id = (String) patch.remove("id");
            Object insert = patch.remove("insert");
            Object name = patch.remove("name");
            Map<String, Object> overrides = patch;
            Map<String, Object> target = id != null ? entries.get(id) : null;

            if (insert != null) {
                if (id != null && target == null) {
                    warn.warn("patch insert: entry %C not found", id);
                    continue;
                }
                List<Map<String, Object>> list = target != null ? Journal.members(target) : tree;
                if (list == null) {
                    warn.warn("patch insert: entry %C is not a group", id);
                    continue;
                }
                List<Map<String, Object>> clone = Journal.clone(insert);
                list.addAll(clone);
                mount(clone, new EntryOwner.Embedded(index, "insert"), entries, owners, keys);
                continue;
            }

            if (id == null) {
                warn.warn("patch: id is required for non-insert patches");
                continue;
            }
            if (target == null) {
                warn.warn("patch: entry %C not found", id);
                continue;
            }
            if (name != null && !name.equals(target.get("name"))) {
                warn.warn("patch: name mismatch for %C (expected %C, got %C), skipping", id, target.get("name"), name);
                continue;
            }

            // 被替换的组配置，其成员随之消失
            if (overrides.containsKey("config")) {
                List<Map<String, Object>> replaced = Journal.members(target);
                if (replaced != null) unmount(replaced, entries, owners, keys);
            }

            Map<String, Integer> overridden = keys.get(id);
            if (overridden == null) {
                overridden = new LinkedHashMap<>();
                keys.put(id, overridden);
            }
            for (Map.Entry<String, Object> entry : overrides.entrySet()) {
                target.put(entry.getKey(), entry.getValue());
                overridden.put(entry.getKey(), index);
            }

            // 补丁提供的组成员又可以被后续补丁修改
            if (overrides.containsKey("config")) {
                List<Map<String, Object>> supplied = Journal.members(target);
                if (supplied != null) {
                    List<Map<String, Object>> clone = Journal.clone(supplied);
                    target.put("config", Expression.map("__rawValue", clone));
                    mount(clone, new EntryOwner.Embedded(index, "config"), entries, owners, keys);
                }
            }
        }

        return new PatchResult(tree, new PatchIndex(owners, keys));
    }

    static void mount(
        List<Map<String, Object>> list,
        EntryOwner owner,
        Map<String, Map<String, Object>> entries,
        Map<String, EntryOwner> owners,
        Map<String, Map<String, Integer>> keys
    ) {
        for (Map<String, Object> options : list) {
            if (options == null) continue;
            String id = Journal.idOf(options);
            if (id != null) {
                entries.put(id, options);
                owners.put(id, owner);
                keys.remove(id);
            }
            List<Map<String, Object>> children = Journal.members(options);
            if (children != null) mount(children, owner, entries, owners, keys);
        }
    }

    static void unmount(
        List<Map<String, Object>> list,
        Map<String, Map<String, Object>> entries,
        Map<String, EntryOwner> owners,
        Map<String, Map<String, Integer>> keys
    ) {
        for (Map<String, Object> options : list) {
            if (options == null) continue;
            String id = Journal.idOf(options);
            if (id != null) {
                entries.remove(id);
                owners.remove(id);
                keys.remove(id);
            }
            List<Map<String, Object>> children = Journal.members(options);
            if (children != null) unmount(children, entries, owners, keys);
        }
    }

    private static final class ListRef {
        final List<Map<String, Object>> list;
        final String parent;

        ListRef(List<Map<String, Object>> list, String parent) {
            this.list = list;
            this.parent = parent;
        }
    }

    private static final class Target {
        final List<Map<String, Object>> list;
        final boolean embedded;

        Target(List<Map<String, Object>> list, boolean embedded) {
            this.list = list;
            this.embedded = embedded;
        }
    }

    /**
     * 把日志路由到它的来源：文件拥有的变更应用到 {@code data}，补丁拥有的应用到
     * {@code patches}。两者都是原地修改，因此传入副本。返回是否有补丁被改动。
     */
    public static boolean routeJournal(
        Map<String, JournalRecord> journal,
        List<Map<String, Object>> data,
        List<Map<String, Object>> patches,
        Warn warn
    ) {
        PatchResult[] current = {applyPatches(data, patches)};
        boolean[] patched = {false};

        // 条目的转移、创建和删除会改变后续记录的来源
        Runnable reindex = () -> current[0] = applyPatches(data, patches);

        // 条目所在的列表，及其顶层所属的组
        java.util.function.Function<EntryOwner, ListRef> container = owner -> {
            if (owner instanceof EntryOwner.File) return new ListRef(data, null);
            Object id = patches.get(((EntryOwner.Embedded) owner).index).get("id");
            List<Map<String, Object>> list = embeddedList(patches, (EntryOwner.Embedded) owner);
            return new ListRef(list != null ? list : new ArrayList<>(), id != null ? (String) id : null);
        };

        // 组的成员所在的列表，当成员由补丁提供时
        java.util.function.Function<String, List<Map<String, Object>>> children = parent -> {
            EntryOwner owner = current[0].index.key(parent, "config");
            if (owner instanceof EntryOwner.PatchOwner) {
                Object config = patches.get(((EntryOwner.PatchOwner) owner).index).get("config");
                Object raw = Expression.isRawValue(config) ? Expression.rawValue(config) : null;
                return raw instanceof List ? Journal.<Map<String, Object>>listCast(raw) : null;
            }
            if (owner instanceof EntryOwner.Embedded) {
                FlatEntry found = Journal.flatten(container.apply(owner).list).get(parent);
                return found != null ? Journal.members(found.options) : null;
            }
            return null;
        };

        // 在 {@code parent} 下放置条目的列表，以及它是否属于补丁
        java.util.function.Function<String, Target> destination = parent -> {
            if (parent == null) return new Target(data, false);
            // 与 `applyJournal()` 相同，父级是补丁树中的组
            FlatEntry inTree = Journal.flatten(current[0].data).get(parent);
            if (inTree == null || Journal.members(inTree.options) == null) return null;
            List<Map<String, Object>> list = children.apply(parent);
            if (list != null) return new Target(list, true);
            FlatEntry found = Journal.flatten(data).get(parent);
            List<Map<String, Object>> own = found != null ? Journal.members(found.options) : null;
            return own != null ? new Target(own, false) : null;
        };

        for (Map.Entry<String, JournalRecord> entry : new ArrayList<>(journal.entrySet())) {
            String id = entry.getKey();
            JournalRecord record = entry.getValue();
            EntryOwner owner = current[0].index.entry(id);
            ListRef ref = container.apply(owner);
            List<Map<String, Object>> list = ref.list;
            String base = ref.parent;
            boolean embedded = owner instanceof EntryOwner.Embedded;

            if (record instanceof Journal.Remove) {
                Journal.detach(list, id);
                patched[0] |= embedded;
                reindex.run();
                continue;
            }
            Upsert upsert = (Upsert) record;

            FlatEntry currentEntry = Journal.flatten(list).get(id);
            if (currentEntry == null) {
                Map<String, Object> options = new LinkedHashMap<>();
                options.put("id", id);
                Journal.applyChanges(options, upsert.changes);
                String parent = upsert.parent == Journal.UNDEFINED ? null : (String) upsert.parent;
                Target target = destination.apply(parent);
                if (target != null) {
                    target.list.add((int) Math.min(upsert.position, target.list.size()), options);
                    patched[0] |= target.embedded;
                } else {
                    warn.warn("cannot place entry %C: group %C not found", id, parent);
                }
                reindex.run();
                continue;
            }

            patched[0] |= applyRecord(currentEntry.options, id, upsert.changes, current[0].index, patches) | embedded;

            // 补丁列表顶层的条目属于该补丁目标的组
            String currentParent = currentEntry.parent != null ? currentEntry.parent : base;
            if (upsert.parent != Journal.UNDEFINED && !java.util.Objects.equals(currentParent, upsert.parent)) {
                Target target = destination.apply((String) upsert.parent);
                if (target == null) {
                    // 与 `applyJournal()` 相同，条目留在原处
                    warn.warn("cannot transfer entry %C: group %C not found", id, upsert.parent);
                    continue;
                }
                Journal.detach(list, id);
                target.list.add((int) Math.min(upsert.position, target.list.size()), currentEntry.options);
                patched[0] |= target.embedded;
                reindex.run();
            }
        }
        return patched[0];
    }

    /** 把记录的变更应用到条目，以及拥有其键的补丁；返回是否有补丁被改动。 */
    private static boolean applyRecord(
        Map<String, Object> options,
        String id,
        Map<String, Object> changes,
        PatchIndex index,
        List<Map<String, Object>> patches
    ) {
        Map<Integer, Map<String, Object>> patchChanges = new TreeMap<>();
        Journal.applyChanges(options, changes, key -> {
            EntryOwner keyOwner = index.key(id, key);
            if (!(keyOwner instanceof EntryOwner.PatchOwner)) return true;
            patchChanges.computeIfAbsent(((EntryOwner.PatchOwner) keyOwner).index, k -> new LinkedHashMap<>()).put(key, changes.get(key));
            return false;
        });
        for (Map.Entry<Integer, Map<String, Object>> e : patchChanges.entrySet()) {
            Journal.applyChanges(patches.get(e.getKey()), e.getValue());
        }
        return !patchChanges.isEmpty();
    }

    /** 日志类型别名。 */
    public static Map<String, JournalRecord> journal() {
        return new LinkedHashMap<>();
    }
}
