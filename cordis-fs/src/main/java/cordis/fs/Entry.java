package cordis.fs;

import java.io.InputStream;
import java.util.Date;

/** 条目类型与各操作使用的选项、结果类型，移植自 entry.ts 与 ref.ts。 */
public final class Entry {
    private Entry() {}

    /** 条目的类型。 */
    public enum Type {
        file, directory, symlink, other
    }

    /** 访问模式：目前只有写入。 */
    public enum AccessMode {
        write
    }

    /** 条目的元数据。 */
    public static final class Stats {
        public final Entry.Type type;
        /** 文件的字节数，目录为 0。 */
        public final long size;
        public final Date mtime;
        /** 权限位，provider 没有时为 {@code null}。 */
        public final Integer mode;
        public final Long ino;
        public final Long dev;
        /** 文件的版本，provider 没有报告时为 {@code null}。 */
        public final String version;

        public Stats(Entry.Type type, long size, Date mtime, Integer mode, Long ino, Long dev, String version) {
            this.type = type;
            this.size = size;
            this.mtime = mtime;
            this.mode = mode;
            this.ino = ino;
            this.dev = dev;
            this.version = version;
        }

        /** 只有类型、大小与修改时间。 */
        public static Stats of(Entry.Type type, long size, Date mtime) {
            return new Stats(type, size, mtime, null, null, null, null);
        }

        /** 带上版本。 */
        public Stats withVersion(String value) {
            return new Stats(type, size, mtime, mode, ino, dev, value);
        }

        @Override
        public String toString() {
            return "Stats{type=" + type + ", size=" + size + ", mtime=" + mtime + (mode != null ? ", mode=" + Integer.toOctalString(mode) : "")
                + (version != null ? ", version=" + version : "") + "}";
        }
    }

    /** 目录中一个条目的名字与类型。 */
    public static final class DirEntry {
        public final String name;
        public final Entry.Type type;

        public DirEntry(String name, Entry.Type type) {
            this.name = name;
            this.type = type;
        }

        @Override
        public String toString() {
            return "DirEntry{" + name + ", " + type + "}";
        }
    }

    /** 读取的范围与条件。 */
    public static final class ReadOptions {
        /** 起始偏移，负数从末尾算起；{@code null} 为 0。 */
        public Long start;
        /** 结束偏移（不含），负数从末尾算起；{@code null} 到末尾。 */
        public Long end;
        /** 只读取该版本的文件。 */
        public String ifMatch;

        public ReadOptions() {}

        public ReadOptions(Long start, Long end, String ifMatch) {
            this.start = start;
            this.end = end;
            this.ifMatch = ifMatch;
        }

        public ReadOptions copy() {
            return new ReadOptions(start, end, ifMatch);
        }

        @Override
        public String toString() {
            return "ReadOptions{start=" + start + ", end=" + end + ", ifMatch=" + ifMatch + "}";
        }
    }

    /** 读取结果：内容流，以及它所交付的内容的版本（如果有）。 */
    public static final class ReadResult {
        public final InputStream stream;
        public final String version;

        public ReadResult(InputStream stream, String version) {
            this.stream = stream;
            this.version = version;
        }
    }

    /** 写入的选项。 */
    public static final class WriteOptions {
        /** 只在位置不存在时创建。 */
        public Boolean exclusive;
        /** 文件的权限位。 */
        public Integer mode;
        /** 一次替换整个文件。 */
        public Boolean atomic;
        /** 只替换该版本的文件。 */
        public String ifMatch;

        public WriteOptions() {}

        public WriteOptions(Boolean exclusive, Boolean atomic) {
            this.exclusive = exclusive;
            this.atomic = atomic;
        }

        public WriteOptions(Boolean exclusive, Integer mode, Boolean atomic, String ifMatch) {
            this.exclusive = exclusive;
            this.mode = mode;
            this.atomic = atomic;
            this.ifMatch = ifMatch;
        }

        public WriteOptions copy() {
            WriteOptions out = new WriteOptions();
            out.exclusive = exclusive;
            out.mode = mode;
            out.atomic = atomic;
            out.ifMatch = ifMatch;
            return out;
        }

        @Override
        public String toString() {
            return "WriteOptions{exclusive=" + exclusive + ", mode=" + (mode == null ? null : Integer.toOctalString(mode))
                + ", atomic=" + atomic + ", ifMatch=" + ifMatch + "}";
        }
    }

    /** 写入结果。 */
    public static final class WriteResult {
        public final String version;

        public WriteResult(String version) {
            this.version = version;
        }

        public static final WriteResult EMPTY = new WriteResult(null);
    }

    /** {@code stat()} 的选项。 */
    public static final class StatOptions {
        /** 是否跟随符号链接，默认为 {@code true}。 */
        public Boolean follow;

        public StatOptions() {}

        public StatOptions(Boolean follow) {
            this.follow = follow;
        }
    }

    /** {@code mkdir()} 的选项。 */
    public static final class MkdirOptions {
        /** 是否创建缺失的父目录。 */
        public Boolean recursive;

        public MkdirOptions() {}

        public MkdirOptions(Boolean recursive) {
            this.recursive = recursive;
        }
    }

    /** {@code remove()} 的选项。 */
    public static final class RemoveOptions {
        /** 是否删除目录下的全部条目。 */
        public Boolean recursive;
        /** 位置缺失时不报错。 */
        public Boolean force;

        public RemoveOptions() {}

        public RemoveOptions(Boolean recursive, Boolean force) {
            this.recursive = recursive;
            this.force = force;
        }
    }

    /** {@code copy()} 的选项。 */
    public static final class CopyOptions {
        public Boolean recursive;
        public Boolean exclusive;
        public Boolean dereference;
        public Boolean atomic;

        public CopyOptions() {}

        public CopyOptions(Boolean recursive, Boolean exclusive, Boolean dereference, Boolean atomic) {
            this.recursive = recursive;
            this.exclusive = exclusive;
            this.dereference = dereference;
            this.atomic = atomic;
        }

        public CopyOptions copy() {
            return new CopyOptions(recursive, exclusive, dereference, atomic);
        }
    }

    /** {@code watch()} 的选项。 */
    public static final class WatchOptions {
        /** 过滤相对路径的 glob 规则或函数。 */
        public Object filter;

        public WatchOptions() {}

        public WatchOptions(Object filter) {
            this.filter = filter;
        }
    }

    /** {@code readlink()} 的结果。 */
    public static final class ReadlinkResult {
        public final String target;

        public ReadlinkResult(String target) {
            this.target = target;
        }
    }

    /** {@code realpath()} 的结果。 */
    public static final class RealpathResult {
        public final Url url;

        public RealpathResult(Url url) {
            this.url = url;
        }
    }
}
