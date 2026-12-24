package cordis.fs;

/** 一个条目的引用。创建它不进行 I/O。 */
public class EntryRef {
    /** 所属的文件系统服务。 */
    protected final Fs fs;
    /** 被引用条目的已解析 URL。 */
    public final Url url;
    /** 列表中条目的类型；非列表条目为 {@code null}。 */
    public final Entry.Type type;

    public EntryRef(Fs fs, Url url) {
        this(fs, url, null);
    }

    protected EntryRef(Fs fs, Url url, Entry.Type type) {
        this.fs = fs;
        this.url = url;
        this.type = type;
    }

    /** 位置的最后一段名字，已解码。 */
    public String name() {
        String path = url.pathname().replaceAll("/+$", "");
        return Paths.decode(path.substring(path.lastIndexOf('/') + 1));
    }

    /** {@link #toJSON()} 的结果。 */
    public static final class JSON {
        public final Url url;
        public final String name;
        public final Entry.Type type;

        JSON(Url url, String name, Entry.Type type) {
            this.url = url;
            this.name = name;
            this.type = type;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof JSON)) return false;
            JSON j = (JSON) other;
            return url.equals(j.url) && name.equals(j.name) && type == j.type;
        }

        @Override
        public int hashCode() {
            return url.hashCode() * 31 + name.hashCode();
        }

        @Override
        public String toString() {
            return "{\"url\":" + Paths.json(url.href()) + ",\"name\":" + Paths.json(name)
                    + (type == null ? "" : ",\"type\":" + Paths.json(type.name())) + "}";
        }
    }

    /** 返回位置与名字，以及列表条目的类型。 */
    public JSON toJSON() {
        return new JSON(url, name(), type);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof EntryRef && getClass() == other.getClass() && url.equals(((EntryRef) other).url);
    }

    @Override
    public int hashCode() {
        return url.hashCode();
    }
}
