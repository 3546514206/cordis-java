package cordis.fs;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** 对一个文件或其内容的一个范围的引用。创建它不进行 I/O。 */
public class FileRef extends EntryRef {
    // 不是由 {@code slice()} 创建的引用没有 {@code slices}
    private final List<Slice.Range> slices;

    public FileRef(Fs fs, Url url) {
        this(fs, url, (List<Slice.Range>) null);
    }

    FileRef(Fs fs, Url url, List<Slice.Range> slices) {
        this(fs, url, slices, null);
    }

    FileRef(Fs fs, Url url, Entry.Type type) {
        this(fs, url, null, type);
    }

    FileRef(Fs fs, Url url, List<Slice.Range> slices, Entry.Type type) {
        super(fs, url, type);
        this.slices = slices;
    }

    /** 是否是对内容某个范围的引用。 */
    public boolean isSlice() {
        return slices != null;
    }

    // 类似 {@code Blob.slice()} 的边界，按 {@code [Clamp] long long} 转换
    static Long toIndex(Object value, String name) {
        if (value == null) return null;
        if (!(value instanceof Number)) {
            throw new Versions.TypeError("expected `" + name + "` as a number, got " + Versions.typeName(value));
        }
        double d = ((Number) value).doubleValue();
        if (Double.isNaN(d)) return 0L;
        double x = Math.min(Math.max(d, -Slice.MAX_SAFE), Slice.MAX_SAFE);
        double rounded = Math.round(x);
        if (rounded - x == 0.5 && rounded % 2 != 0) rounded -= 1;
        return (long) rounded;
    }

    /**
     * 返回对内容一个范围的引用，语义同 {@code Blob.slice()}，相对于本引用。范围在每次读取时解析。
     * 对范围写入以 {@code TypeError} 失败。
     */
    public FileRef slice(Number start, Number end) {
        Long from = toIndex(start, "start");
        if (from == null) from = 0L;
        Long to = toIndex(end, "end");
        return new FileRef(fs, url, Slice.appendSlice(slices == null ? new ArrayList<>() : new ArrayList<>(slices), from, to));
    }

    /**
     * 返回当前内容的流。路由与能力失败（{@code NoProvider}、{@code NotSupported}）与非法的 {@code ifMatch}
     * （{@code TypeError}）同步抛出；provider 的 I/O 失败，包括文件缺失，使流出错。
     */
    public InputStream stream(String ifMatch) {
        Versions.checkVersion(ifMatch);
        return fs.read(url, slices == null ? new ArrayList<>() : slices, ifMatch);
    }

    /** 以缺省选项返回当前内容的流。 */
    public InputStream stream() {
        return stream(null);
    }

    /** 读取当前内容，选项同 {@link #stream(String)}。 */
    public CompletableFuture<byte[]> bytes(String ifMatch) {
        try (InputStream stream = stream(ifMatch); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = stream.read(buffer)) >= 0) out.write(buffer, 0, n);
            return CompletableFuture.completedFuture(out.toByteArray());
        } catch (IOException | RuntimeException e) {
            return FsProvider.failed(FsError.unwrap(e));
        }
    }

    /** 以缺省选项读取当前内容。 */
    public CompletableFuture<byte[]> bytes() {
        return bytes(null);
    }

    /** 以缺省选项以 UTF-8 文本读取当前内容。 */
    public CompletableFuture<String> text() {
        return text(null);
    }

    /** 以 UTF-8 文本读取当前内容，选项同 {@link #stream(String)}。字节序标记被移除。 */
    public CompletableFuture<String> text(String ifMatch) {
        return bytes(ifMatch).thenApply(bytes -> {
            int offset = bytes.length >= 3 && (bytes[0] & 0xff) == 0xef && (bytes[1] & 0xff) == 0xbb && (bytes[2] & 0xff) == 0xbf ? 3 : 0;
            return new String(bytes, offset, bytes.length - offset, StandardCharsets.UTF_8);
        });
    }

    /** 以 UTF-8 文本读取当前内容并解析为 JSON，选项同 {@link #stream(String)}。 */
    public CompletableFuture<Object> json(String ifMatch) {
        return text(ifMatch).thenApply(Json::parse);
    }

    /**
     * 替换内容，文件缺失时创建它，父目录不创建。数据为 {@code String}（UTF-8）、{@code byte[]} 或 {@link InputStream}；
     * 流由 provider 消费，流的错误使写入失败。
     */
    public CompletableFuture<Entry.WriteResult> write(Object data, Entry.WriteOptions options) {
        if (slices != null) {
            throw new Versions.TypeError("cannot write a slice of " + url.href());
        }
        return fs.write(url, toSource(data), options);
    }

    /** 以缺省选项写入。 */
    public CompletableFuture<Entry.WriteResult> write(Object data) {
        return write(data, new Entry.WriteOptions());
    }

    static InputStream toSource(Object data) {
        if (data instanceof InputStream) return (InputStream) data;
        if (data instanceof byte[]) return new java.io.ByteArrayInputStream((byte[]) data);
        if (data instanceof String) return new java.io.ByteArrayInputStream(((String) data).getBytes(StandardCharsets.UTF_8));
        throw new Versions.TypeError("expected data as a string, bytes or a stream, got " + Versions.typeName(data));
    }
}
