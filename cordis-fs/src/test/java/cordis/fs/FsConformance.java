package cordis.fs;

import cordis.core.Component;
import cordis.core.Context;
import cordis.core.Fiber;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.function.ThrowingConsumer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 所有 provider 共有的语义的测试，移植自 {@code @cordisjs/fs-conformance}。每个测试在新的上下文中运行，
 * {@link Options#setup} 在其中挂载被测 provider。
 */
public final class FsConformance {
    /** 测试的配置。 */
    public static final class Capabilities {
        public boolean symlink;
        public boolean exclusive;
        public boolean atomic;
        public boolean conditionalStat;
        public boolean conditionalRead;
        public boolean conditionalWrite;
        public boolean conditionalAtomicWrite;

        public Capabilities() {}

        public Capabilities(boolean exclusive, boolean atomic, boolean stat, boolean read, boolean write, boolean atomicWrite) {
            this.exclusive = exclusive;
            this.atomic = atomic;
            this.conditionalStat = stat;
            this.conditionalRead = read;
            this.conditionalWrite = write;
            this.conditionalAtomicWrite = atomicWrite;
        }
    }

    public interface Options {
        /** 挂载被测 provider，返回工作用的空目录的 URL。 */
        Url setup(Context ctx) throws Throwable;

        /** 每个测试之后的清理。 */
        default void teardown() throws Throwable {}

        /** provider 是否使用 Windows 的原生文件系统。 */
        default boolean windows() {
            return false;
        }

        default Capabilities capabilities() {
            return new Capabilities();
        }

        /** 返回 {@code url} 处文件的当前版本；缺省为 {@code Stats.version}。 */
        default String version(Context ctx, Url url) throws Throwable {
            return null;
        }
    }

    private FsConformance() {}

    /** 定义名称为 {@code name} 的一致性测试。 */
    public static Stream<DynamicNode> conformance(String name, Options options) {
        Capabilities caps = options.capabilities();
        boolean symlinks = caps.symlink;
        boolean exclusive = caps.exclusive;
        boolean atomic = caps.atomic;
        boolean conditionalAny = caps.conditionalStat || caps.conditionalRead || caps.conditionalWrite || caps.conditionalAtomicWrite;
        boolean windows = options.windows();
        FsError.Code[] belowFile = windows
                ? new FsError.Code[] { FsError.Code.NotADirectory, FsError.Code.NotFound }
                : new FsError.Code[] { FsError.Code.NotADirectory };
        List<Entry.WriteOptions> writes = new ArrayList<>();
        if (caps.conditionalWrite) writes.add(new Entry.WriteOptions());
        if (caps.conditionalAtomicWrite) writes.add(new Entry.WriteOptions(null, null, true, null));

        Suite suite = new Suite();
        State[] state = new State[1];

        suite.describe(name, () -> {
            suite.it("reads the current content", () -> {
                State s = state[0];
                s.write("a.txt", "foo");
                assertEquals("foo", s.text("a.txt"));
                s.write("a.txt", "bar");
                assertEquals("bar", s.text("a.txt"));
            });
            suite.it("reads and writes a content of several chunks", () -> {
                State s = state[0];
                byte[] content = new byte[200 * 1024];
                for (int i = 0; i < content.length; i++) content[i] = (byte) (i % 251);
                s.write("a.bin", content);
                assertArrayEquals(content, s.file("a.bin").bytes().join());
                try (java.io.InputStream in = s.file("a.bin").stream()) { s.file("b.bin").write(in).join(); }
                assertArrayEquals(content, s.file("b.bin").bytes().join());
            });
            suite.it("allows one exclusive creator across write and copy", exclusive, () -> {
                State s = state[0];
                s.write("src", "copy");
                FileRef dest = s.file("dest");
                List<Throwable> errors = new ArrayList<>();
                CompletableFuture<Entry.WriteResult> a = dest.write("write", new Entry.WriteOptions(true, false));
                CompletableFuture<Void> b = s.fs.copy(s.url("src"), dest.url, new Entry.CopyOptions(false, true, false, false));
                int winner = -1;
                try { a.join(); winner = 0; } catch (Throwable error) { errors.add(error); }
                try { b.join(); if (winner < 0) winner = 1; } catch (Throwable error) { errors.add(error); if (winner < 0) winner = 0; }
                assertTrue(winner == 0 || winner == 1, "one creator wins");
                assertEquals(1, errors.size());
                assertEquals(FsError.Code.AlreadyExists, ((FsError) Suite.unwrap(errors.get(0))).code);
                assertEquals(winner == 0 ? "write" : "copy", dest.text().join());
            });
            suite.it("does not create the parent directory", () -> {
                State s = state[0];
                s.rejects(s.file("missing/a.txt").write("foo"), FsError.Code.NotFound);
                assertFalse(s.fs.exists(s.url("missing")).join());
            });
            suite.it("rejects a write with the error of the stream", () -> {
                State s = state[0];
                IOException error = new IOException("aborted");
                // 先交付 "foo"，再出错
                InputStream failing = new InputStream() {
                    boolean delivered;

                    @Override
                    public int read() throws IOException {
                        byte[] one = new byte[1];
                        int n = read(one, 0, 1);
                        return n < 0 ? -1 : one[0] & 0xff;
                    }

                    @Override
                    public int read(byte[] b, int off, int len) throws IOException {
                        if (!delivered) {
                            delivered = true;
                            byte[] data = "foo".getBytes(StandardCharsets.UTF_8);
                            System.arraycopy(data, 0, b, off, data.length);
                            return data.length;
                        }
                        throw error;
                    }
                };
                Throwable result = failureOf(s.file("a.txt").write(failing));
                assertSame(error, result);
            });
            suite.it("fails to read a missing file with the location", () -> {
                State s = state[0];
                FileRef file = s.file("missing.txt");
                FsError error = s.rejects(file.text(), FsError.Code.NotFound);
                assertEquals(file.url.href(), error.url.href());
            });
            suite.it("fails to read or write a directory", () -> {
                State s = state[0];
                s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions()).join();
                s.rejects(s.file("dir").text(), FsError.Code.IsADirectory);
                s.rejects(s.file("dir").write("foo"), FsError.Code.IsADirectory);
            });
            suite.it("fails to read or write a location named with a trailing separator", () -> {
                State s = state[0];
                s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions()).join();
                s.rejects(s.file("dir/").text(), FsError.Code.IsADirectory);
                s.rejects(s.file("missing/").write("foo"), FsError.Code.IsADirectory);
                assertFalse(s.fs.exists(s.url("missing")).join());
            });
            suite.it("fails to read below a file", () -> {
                State s = state[0];
                s.write("a.txt", "");
                s.rejects(s.file("a.txt/b.txt").text(), belowFile);
            });

            suite.describe("atomic write", atomic, () -> {
                suite.it("replaces the content of a file, and creates a missing one", () -> {
                    State s = state[0];
                    s.write("a.txt", "foo");
                    s.atomic("a.txt", "bar");
                    s.atomic("b.txt", "baz");
                    assertEquals("bar", s.text("a.txt"));
                    assertEquals("baz", s.text("b.txt"));
                    assertEquals(names("a.txt", "file", "b.txt", "file"), s.names(""));
                });
                suite.it("keeps the previous content readable until the stream ends", () -> {
                    State s = state[0];
                    s.write("a", "old");
                    java.util.concurrent.CountDownLatch consumed = new java.util.concurrent.CountDownLatch(1);
                    java.util.concurrent.CountDownLatch finish = new java.util.concurrent.CountDownLatch(1);
                    InputStream body = new InputStream() {
                        int stage = 0;

                        @Override
                        public int read() throws IOException {
                            byte[] one = new byte[1];
                            int n = read(one, 0, 1);
                            return n < 0 ? -1 : one[0] & 0xff;
                        }

                        @Override
                        public int read(byte[] b, int off, int len) throws IOException {
                            if (stage == 0) {
                                stage = 1;
                                b[off] = 65;
                                return 1;
                            }
                            if (stage == 1) {
                                stage = 2;
                                consumed.countDown();
                                try {
                                    finish.await();
                                } catch (InterruptedException e) {
                                    throw new IOException(e);
                                }
                                b[off] = 66;
                                return 1;
                            }
                            return -1;
                        }
                    };
                    CompletableFuture<Entry.WriteResult> pending = CompletableFuture.supplyAsync(() -> s.atomic("a", body)).thenCompose(f -> f);
                    try {
                        assertTrue(consumed.await(10, java.util.concurrent.TimeUnit.SECONDS));
                        assertEquals("old", s.text("a"));
                    } finally {
                        finish.countDown();
                        pending.join();
                    }
                    assertEquals("AB", s.text("a"));
                });
                suite.it("keeps the previous content and no temporary file when the stream errors", () -> {
                    State s = state[0];
                    s.write("a.txt", "foo");
                    IOException error = new IOException("aborted");
                    InputStream body = new InputStream() {
                        boolean delivered;

                        @Override
                        public int read() throws IOException {
                            byte[] one = new byte[1];
                            int n = read(one, 0, 1);
                            return n < 0 ? -1 : one[0] & 0xff;
                        }

                        @Override
                        public int read(byte[] b, int off, int len) throws IOException {
                            if (!delivered) {
                                delivered = true;
                                byte[] data = "bar".getBytes(StandardCharsets.UTF_8);
                                System.arraycopy(data, 0, b, off, data.length);
                                return data.length;
                            }
                            throw error;
                        }
                    };
                    assertSame(error, failureOf(s.atomic("a.txt", body)));
                    assertEquals("foo", s.text("a.txt"));
                    assertEquals(names("a.txt", "file"), s.names(""));
                });
                suite.it("atomically copies a file and rejects a directory before changing the destination", () -> {
                    State s = state[0];
                    s.write("src/a", "new");
                    s.write("dest/a", "old");
                    s.rejects(s.fs.copy(s.url("src"), s.url("dest"), new Entry.CopyOptions(true, false, false, true)), FsError.Code.NotSupported);
                    assertEquals("old", s.text("dest/a"));
                    s.fs.copy(s.url("src/a"), s.url("dest/a"), new Entry.CopyOptions(false, false, false, true)).join();
                    assertEquals("new", s.text("dest/a"));
                });
                suite.it("atomically copies the file a link points to only when dereferencing", symlinks && !windows, () -> {
                    State s = state[0];
                    s.write("a", "data");
                    s.fs.symlink("a", s.url("link")).join();
                    s.rejects(s.fs.copy(s.url("link"), s.url("b"), new Entry.CopyOptions(false, false, false, true)), FsError.Code.NotSupported);
                    assertFalse(s.fs.exists(s.url("b")).join());
                    s.fs.copy(s.url("link"), s.url("b"), new Entry.CopyOptions(false, false, true, true)).join();
                    assertEquals("data", s.file("b").text());
                });
                suite.it("does not create the parent directory", () -> {
                    State s = state[0];
                    s.rejects(s.atomic("missing/a.txt", "foo"), FsError.Code.NotFound);
                    assertFalse(s.fs.exists(s.url("missing")).join());
                });
                suite.it("fails to write a directory or a location named with a trailing separator", () -> {
                    State s = state[0];
                    s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions()).join();
                    s.rejects(s.atomic("dir", "foo"), FsError.Code.IsADirectory);
                    s.rejects(s.atomic("missing/", "foo"), FsError.Code.IsADirectory);
                    assertEquals(names("dir", "directory"), s.names(""));
                });
                suite.it("writes through symbolic links in the last component, also a dangling one", symlinks, () -> {
                    State s = state[0];
                    s.write("dir/a.txt", "foo");
                    s.fs.symlink("dir/a.txt", s.url("link.txt")).join();
                    s.fs.symlink("link.txt", s.url("chain.txt")).join();
                    s.fs.symlink("dir/new.txt", s.url("dangling.txt")).join();
                    s.atomic("chain.txt", "bar");
                    s.atomic("dangling.txt", "baz");
                    assertEquals("bar", s.text("dir/a.txt"));
                    assertEquals("baz", s.text("dir/new.txt"));
                    assertEquals(Entry.Type.symlink, s.fs.stat(s.url("link.txt"), new Entry.StatOptions(false)).join().type);
                    assertEquals(names("a.txt", "file", "new.txt", "file"), s.names("dir"));
                });
            });

            suite.describe("conditional", conditionalAny, () -> {
                suite.it("reports the version of a file, which changes with its content", caps.conditionalStat, () -> {
                    State s = state[0];
                    s.write("a.txt", "foo");
                    String before = s.fs.stat(s.url("a.txt")).join().version;
                    assertNotNull(before);
                    assertEquals(before, s.fs.stat(s.url("a.txt")).join().version);
                    s.write("a.txt", "foobar");
                    assertNotEquals(before, s.fs.stat(s.url("a.txt")).join().version);
                });
                suite.it("reads a file, also a slice, of the version", caps.conditionalRead, () -> {
                    State s = state[0];
                    s.write("a.txt", "0123456789");
                    FileRef file = s.file("a.txt");
                    String current = s.version("a.txt");
                    assertEquals("0123456789", file.text(current).join());
                    assertEquals("234567", file.slice(2, 8).text(current).join());
                    assertEquals("789", file.slice(-3, null).text(current).join());
                    assertEquals("67", file.slice(2, 8).slice(-2, null).text(current).join());
                });
                suite.it("fails to read another version before any byte, also of a slice", caps.conditionalRead, () -> {
                    State s = state[0];
                    s.write("a.txt", "foo");
                    String previous = s.version("a.txt");
                    s.write("a.txt", "foobar");
                    FileRef file = s.file("a.txt");
                    for (FileRef ref : new FileRef[] { file, file.slice(1, 2), file.slice(-2, null), file.slice(0, 0) }) {
                        s.rejects(ref.text(previous), FsError.Code.VersionMismatch);
                    }
                });
                suite.it("fails to read a directory or a missing file with a version", caps.conditionalRead, () -> {
                    State s = state[0];
                    s.write("a.txt", "foo");
                    String current = s.version("a.txt");
                    s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions()).join();
                    s.rejects(s.file("dir").text(current), FsError.Code.VersionMismatch);
                    s.rejects(s.file("missing.txt").text(current), FsError.Code.NotFound, FsError.Code.VersionMismatch);
                });
                suite.it("replaces a file of the version", !writes.isEmpty(), () -> {
                    State s = state[0];
                    for (Entry.WriteOptions write : writes) {
                        s.write("a.txt", "foo");
                        Entry.WriteOptions actual = write.copy();
                        actual.ifMatch = s.version("a.txt");
                        Entry.WriteResult result = s.file("a.txt").write("foobar", actual).join();
                        assertEquals("foobar", s.text("a.txt"));
                        // 结果的版本与其他版本标识相同的内容
                        if (result.version != null) assertEquals(result.version, s.version("a.txt"));
                    }
                });
                suite.it("keeps a file of another version", !writes.isEmpty(), () -> {
                    State s = state[0];
                    for (Entry.WriteOptions write : writes) {
                        s.write("a.txt", "foo");
                        String previous = s.version("a.txt");
                        s.write("a.txt", "foobar");
                        Entry.WriteOptions actual = write.copy();
                        actual.ifMatch = previous;
                        s.rejects(s.file("a.txt").write("baz", actual), FsError.Code.VersionMismatch);
                        assertEquals("foobar", s.text("a.txt"));
                        assertEquals(names("a.txt", "file"), s.names(""));
                    }
                });
                suite.it("does not create a missing file, also one removed with its parent since the version", !writes.isEmpty(), () -> {
                    State s = state[0];
                    for (Entry.WriteOptions write : writes) {
                        s.write("dir/a.txt", "foo");
                        String previous = s.version("dir/a.txt");
                        Entry.WriteOptions actual = write.copy();
                        actual.ifMatch = previous;
                        s.rejects(s.file("dir/b.txt").write("bar", actual), FsError.Code.VersionMismatch);
                        s.fs.remove(s.url("dir/a.txt"), new Entry.RemoveOptions()).join();
                        s.rejects(s.file("dir/a.txt").write("bar", actual), FsError.Code.VersionMismatch);
                        s.fs.remove(s.url("dir"), new Entry.RemoveOptions()).join();
                        s.rejects(s.file("dir/a.txt").write("bar", actual), FsError.Code.VersionMismatch);
                        assertEquals(names(), s.names(""));
                    }
                });
                suite.it("does not replace a directory", () -> {
                    State s = state[0];
                    s.write("a.txt", "foo");
                    String current = s.version("a.txt");
                    s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions()).join();
                    for (Entry.WriteOptions write : writes) {
                        Entry.WriteOptions actual = write.copy();
                        actual.ifMatch = current;
                        s.rejects(s.file("dir").write("bar", actual), FsError.Code.VersionMismatch);
                        assertEquals(Entry.Type.directory, s.fs.stat(s.url("dir")).join().type);
                    }
                });
                suite.it("does not match the version of a file replaced by a rename", () -> {
                    State s = state[0];
                    s.write("a.txt", "foo");
                    String previous = s.version("a.txt");
                    s.write("b.txt", "foobar");
                    s.fs.rename(s.url("b.txt"), s.url("a.txt")).join();
                    assertNotEquals(previous, s.version("a.txt"));
                    if (caps.conditionalRead) s.rejects(s.file("a.txt").text(previous), FsError.Code.VersionMismatch);
                    for (Entry.WriteOptions write : writes) {
                        Entry.WriteOptions actual = write.copy();
                        actual.ifMatch = previous;
                        s.rejects(s.file("a.txt").write("baz", actual), FsError.Code.VersionMismatch);
                    }
                    assertEquals("foobar", s.text("a.txt"));
                });
            });

            suite.describe("access", () -> {
                suite.it("resolves for an existing entry", () -> {
                    State s = state[0];
                    s.write("a.txt", "");
                    s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions()).join();
                    s.fs.access(s.url("a.txt"), Entry.AccessMode.write).join();
                    s.fs.access(s.url("dir"), Entry.AccessMode.write).join();
                    s.fs.access(s.url("dir/"), Entry.AccessMode.write).join();
                });
                suite.it("rejects a missing entry", () -> {
                    State s = state[0];
                    s.rejects(s.fs.access(s.url("missing.txt"), Entry.AccessMode.write), FsError.Code.NotFound);
                });
            });

            suite.describe("stat", () -> {
                suite.it("reports a file with the length of its content", () -> {
                    State s = state[0];
                    s.write("a.txt", "foo");
                    Entry.Stats stats = s.fs.stat(s.url("a.txt")).join();
                    assertEquals(Entry.Type.file, stats.type);
                    assertEquals(3, stats.size);
                    assertNotNull(stats.mtime);
                    assertFalse(Double.isNaN(stats.mtime.getTime()));
                });
                suite.it("reports a directory", () -> {
                    State s = state[0];
                    s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions()).join();
                    assertEquals(Entry.Type.directory, s.fs.stat(s.url("dir")).join().type);
                    assertEquals(Entry.Type.directory, s.fs.stat(s.url("dir/")).join().type);
                    assertEquals(Entry.Type.directory, s.fs.stat(s.base).join().type);
                });
                suite.it("fails on a missing location", () -> {
                    State s = state[0];
                    s.rejects(s.fs.stat(s.url("missing.txt")), FsError.Code.NotFound);
                    s.rejects(s.fs.stat(s.url("missing/a.txt")), FsError.Code.NotFound);
                });
                suite.it("requires a directory before a trailing separator or a child name", () -> {
                    State s = state[0];
                    s.write("a.txt", "");
                    s.rejects(s.fs.stat(s.url("a.txt/")), FsError.Code.NotADirectory);
                    s.rejects(s.fs.stat(s.url("a.txt/b.txt")), belowFile);
                });
            });

            suite.describe("exists", () -> {
                suite.it("resolves to whether an entry exists", () -> {
                    State s = state[0];
                    s.write("a.txt", "");
                    s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions()).join();
                    assertTrue(s.fs.exists(s.url("a.txt")).join());
                    assertTrue(s.fs.exists(s.url("dir")).join());
                    assertTrue(s.fs.exists(s.url("dir/")).join());
                    assertFalse(s.fs.exists(s.url("missing.txt")).join());
                    assertFalse(s.fs.exists(s.url("missing/a.txt")).join());
                });
                suite.it("resolves to `false` for a location below a file", () -> {
                    State s = state[0];
                    s.write("a.txt", "");
                    assertFalse(s.fs.exists(s.url("a.txt/")).join());
                    assertFalse(s.fs.exists(s.url("a.txt/b.txt")).join());
                });
            });

            suite.describe("list", () -> {
                suite.it("lists the names, the types and the locations of the entries", () -> {
                    State s = state[0];
                    s.write("dir/a.txt", "");
                    s.fs.mkdir(s.url("dir/sub"), new Entry.MkdirOptions()).join();
                    assertEquals(names("a.txt", "file", "sub", "directory"), s.names("dir"));
                    List<String> hrefs = new ArrayList<>();
                    for (EntryRef entry : s.list("dir/")) hrefs.add(entry.url.href());
                    hrefs.sort(String::compareTo);
                    List<String> expected = new ArrayList<>(Arrays.asList(s.url("dir/a.txt").href(), s.url("dir/sub/").href()));
                    expected.sort(String::compareTo);
                    assertEquals(expected, hrefs);
                });
                suite.it("lists the entries of a listed directory", () -> {
                    State s = state[0];
                    s.write("dir/a.txt", "foo");
                    s.write("dir/sub/b.txt", "bar");
                    Map<String, String> contents = new LinkedHashMap<>();
                    walk(s, s.fs.dir(s.url("dir")), "", contents);
                    assertEquals(new LinkedHashMap<String, String>() {{
                        put("a.txt", "foo");
                        put("sub/b.txt", "bar");
                    }}, contents);
                });
                suite.it("lists an empty directory", () -> {
                    State s = state[0];
                    s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions()).join();
                    assertEquals(names(), s.names("dir"));
                });
                suite.it("gives the location of an entry whose name contains characters of a URL", () -> {
                    State s = state[0];
                    String fileName = "a #%b.txt";
                    s.write("dir/" + java.net.URLEncoder.encode(fileName, "UTF-8").replace("+", "%20"), "foo");
                    List<EntryRef> entries = s.list("dir");
                    assertEquals(1, entries.size());
                    assertEquals(fileName, entries.get(0).name());
                    assertEquals("foo", s.fs.file(entries.get(0).url).text().join());
                });
                suite.it("fails from the iteration on a file or a missing location", () -> {
                    State s = state[0];
                    s.write("a.txt", "");
                    Throwable error = failureOf(() -> {
                        for (EntryRef ignored : s.fs.dir(s.url("a.txt")).list()) {
                            // 迭代本身失败
                        }
                        return null;
                    });
                    assertTrue(error instanceof FsError && ((FsError) error).code == FsError.Code.NotADirectory, String.valueOf(error));
                    error = failureOf(() -> s.list("missing"));
                    assertTrue(error instanceof FsError && ((FsError) error).code == FsError.Code.NotFound, String.valueOf(error));
                });
            });

            suite.describe("mkdir", () -> {
                suite.it("creates a directory", () -> {
                    State s = state[0];
                    s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions()).join();
                    s.fs.mkdir(s.url("dir/sub/"), new Entry.MkdirOptions()).join();
                    assertEquals(Entry.Type.directory, s.fs.stat(s.url("dir/sub")).join().type);
                });
                suite.it("fails on an existing entry", () -> {
                    State s = state[0];
                    s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions()).join();
                    s.write("a.txt", "foo");
                    s.rejects(s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions()), FsError.Code.AlreadyExists);
                    s.rejects(s.fs.mkdir(s.url("a.txt"), new Entry.MkdirOptions()), FsError.Code.AlreadyExists);
                    assertEquals("foo", s.text("a.txt"));
                });
                suite.it("fails on a missing parent", () -> {
                    State s = state[0];
                    s.rejects(s.fs.mkdir(s.url("missing/dir"), new Entry.MkdirOptions()), FsError.Code.NotFound);
                    assertFalse(s.fs.exists(s.url("missing")).join());
                });
                suite.it("creates the missing parents with `recursive`", () -> {
                    State s = state[0];
                    s.fs.mkdir(s.url("a/b/c"), new Entry.MkdirOptions(true)).join();
                    assertEquals(Entry.Type.directory, s.fs.stat(s.url("a/b/c")).join().type);
                });
                suite.it("accepts an existing directory with `recursive`", () -> {
                    State s = state[0];
                    s.write("dir/a.txt", "foo");
                    s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions(true)).join();
                    s.fs.mkdir(s.base, new Entry.MkdirOptions(true)).join();
                    assertEquals("foo", s.text("dir/a.txt"));
                });
                suite.it("fails on an existing non-directory with `recursive`", () -> {
                    State s = state[0];
                    s.write("a.txt", "foo");
                    s.rejects(s.fs.mkdir(s.url("a.txt"), new Entry.MkdirOptions(true)), FsError.Code.AlreadyExists);
                    s.rejects(s.fs.mkdir(s.url("a.txt/dir"), new Entry.MkdirOptions(true)), FsError.Code.NotADirectory);
                    assertEquals("foo", s.text("a.txt"));
                });
            });

            suite.describe("rename", () -> {
                suite.it("replaces an existing file", () -> {
                    State s = state[0];
                    s.write("a.txt", "foo");
                    s.write("b.txt", "bar");
                    s.fs.rename(s.url("a.txt"), s.url("b.txt")).join();
                    assertFalse(s.fs.exists(s.url("a.txt")).join());
                    assertEquals("foo", s.text("b.txt"));
                });
                suite.it("moves a directory with its entries", () -> {
                    State s = state[0];
                    s.write("src/a.txt", "foo");
                    s.fs.rename(s.url("src"), s.url("dest/")).join();
                    assertEquals("foo", s.text("dest/a.txt"));
                    assertFalse(s.fs.exists(s.url("src")).join());
                });
                suite.it("replaces an empty directory", !windows, () -> {
                    State s = state[0];
                    s.write("src/a.txt", "foo");
                    s.fs.mkdir(s.url("dest"), new Entry.MkdirOptions()).join();
                    s.fs.rename(s.url("src"), s.url("dest/")).join();
                    assertEquals("foo", s.text("dest/a.txt"));
                    assertFalse(s.fs.exists(s.url("src")).join());
                });
                suite.it("fails on a non-empty directory", !windows, () -> {
                    State s = state[0];
                    s.fs.mkdir(s.url("a"), new Entry.MkdirOptions()).join();
                    s.write("b/c.txt", "");
                    s.rejects(s.fs.rename(s.url("a"), s.url("b")), FsError.Code.DirectoryNotEmpty);
                    assertTrue(s.fs.exists(s.url("b/c.txt")).join());
                });
                suite.it("fails between a file and a directory", !windows, () -> {
                    State s = state[0];
                    s.write("a.txt", "foo");
                    s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions()).join();
                    s.rejects(s.fs.rename(s.url("a.txt"), s.url("dir")), FsError.Code.IsADirectory);
                    s.rejects(s.fs.rename(s.url("dir"), s.url("a.txt")), FsError.Code.NotADirectory);
                    assertEquals("foo", s.text("a.txt"));
                });
                suite.it("requires a directory for a trailing separator of the destination", () -> {
                    State s = state[0];
                    s.write("a.txt", "foo");
                    s.rejects(s.fs.rename(s.url("a.txt"), s.url("b/")), FsError.Code.NotADirectory);
                    assertEquals("foo", s.text("a.txt"));
                    s.fs.mkdir(s.url("src"), new Entry.MkdirOptions()).join();
                    s.fs.rename(s.url("src"), s.url("b/")).join();
                    assertEquals(Entry.Type.directory, s.fs.stat(s.url("b")).join().type);
                });
                suite.it("does not move a directory into itself", () -> {
                    State s = state[0];
                    s.write("dir/a.txt", "foo");
                    Throwable error = failureOf(() -> s.fs.rename(s.url("dir"), s.url("dir/sub")));
                    assertTrue(error instanceof FsError, String.valueOf(error));
                    assertEquals("foo", s.text("dir/a.txt"));
                });
                suite.it("fails on a missing source or a missing parent of the destination", () -> {
                    State s = state[0];
                    s.write("a.txt", "foo");
                    s.rejects(s.fs.rename(s.url("missing.txt"), s.url("b.txt")), FsError.Code.NotFound);
                    s.rejects(s.fs.rename(s.url("a.txt"), s.url("missing/b.txt")), FsError.Code.NotFound);
                    assertEquals("foo", s.text("a.txt"));
                });
            });

            suite.describe("remove", () -> {
                suite.it("removes a file or an empty directory", () -> {
                    State s = state[0];
                    s.write("a.txt", "");
                    s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions()).join();
                    s.fs.remove(s.url("a.txt"), new Entry.RemoveOptions()).join();
                    s.fs.remove(s.url("dir"), new Entry.RemoveOptions()).join();
                    assertFalse(s.fs.exists(s.url("a.txt")).join());
                    assertFalse(s.fs.exists(s.url("dir")).join());
                });
                suite.it("fails on a non-empty directory", () -> {
                    State s = state[0];
                    s.write("dir/a.txt", "");
                    s.rejects(s.fs.remove(s.url("dir"), new Entry.RemoveOptions()), FsError.Code.DirectoryNotEmpty);
                    assertTrue(s.fs.exists(s.url("dir/a.txt")).join());
                });
                suite.it("removes a directory with its entries with `recursive`", () -> {
                    State s = state[0];
                    s.write("dir/a.txt", "");
                    s.write("dir/sub/b.txt", "");
                    s.write("c.txt", "");
                    s.fs.remove(s.url("dir"), new Entry.RemoveOptions(true, false)).join();
                    assertFalse(s.fs.exists(s.url("dir")).join());
                    assertEquals(names("c.txt", "file"), s.names("."));
                });
                suite.it("removes a file with `recursive`", () -> {
                    State s = state[0];
                    s.write("a.txt", "");
                    s.fs.remove(s.url("a.txt"), new Entry.RemoveOptions(true, false)).join();
                    assertFalse(s.fs.exists(s.url("a.txt")).join());
                });
                suite.it("requires a directory for a trailing separator", () -> {
                    State s = state[0];
                    s.write("a.txt", "");
                    s.rejects(s.fs.remove(s.url("a.txt/"), new Entry.RemoveOptions()), FsError.Code.NotADirectory);
                    s.rejects(s.fs.remove(s.url("a.txt/"), new Entry.RemoveOptions(true, false)), FsError.Code.NotADirectory);
                    assertTrue(s.fs.exists(s.url("a.txt")).join());
                });
                suite.it("fails on a missing location unless forced", () -> {
                    State s = state[0];
                    s.rejects(s.fs.remove(s.url("missing.txt"), new Entry.RemoveOptions()), FsError.Code.NotFound);
                    s.rejects(s.fs.remove(s.url("missing"), new Entry.RemoveOptions(true, false)), FsError.Code.NotFound);
                    s.fs.remove(s.url("missing.txt"), new Entry.RemoveOptions(false, true)).join();
                    s.fs.remove(s.url("missing"), new Entry.RemoveOptions(true, true)).join();
                });
            });

            suite.describe("copy", () -> {
                suite.it("copies a file, and replaces an existing one", () -> {
                    State s = state[0];
                    s.write("a.txt", "foo");
                    s.fs.copy(s.url("a.txt"), s.url("b.txt")).join();
                    assertEquals("foo", s.text("b.txt"));
                    s.write("a.txt", "bar");
                    s.fs.copy(s.url("a.txt"), s.url("b.txt")).join();
                    assertEquals("bar", s.text("b.txt"));
                    assertEquals("bar", s.text("a.txt"));
                });
                suite.it("keeps an existing file with `exclusive: true`", exclusive, () -> {
                    State s = state[0];
                    s.write("a.txt", "foo");
                    s.write("b.txt", "bar");
                    s.rejects(s.fs.copy(s.url("a.txt"), s.url("b.txt"), new Entry.CopyOptions(false, true, false, false)), FsError.Code.AlreadyExists);
                    assertEquals("bar", s.text("b.txt"));
                    s.fs.copy(s.url("a.txt"), s.url("c.txt"), new Entry.CopyOptions(false, true, false, false)).join();
                    assertEquals("foo", s.text("c.txt"));
                });
                suite.it("copies a directory with its entries with `recursive`", () -> {
                    State s = state[0];
                    s.write("src/a.txt", "foo");
                    s.write("src/sub/b.txt", "bar");
                    s.fs.mkdir(s.url("src/empty"), new Entry.MkdirOptions()).join();
                    s.rejects(s.fs.copy(s.url("src"), s.url("dest")), FsError.Code.IsADirectory);
                    assertFalse(s.fs.exists(s.url("dest")).join());
                    s.fs.copy(s.url("src"), s.url("dest"), new Entry.CopyOptions(true, false, false, false)).join();
                    assertEquals(names("a.txt", "file", "empty", "directory", "sub", "directory"), s.names("dest"));
                    assertEquals("foo", s.text("dest/a.txt"));
                    assertEquals("bar", s.text("dest/sub/b.txt"));
                    assertEquals("foo", s.text("src/a.txt"));
                });
                suite.it("merges a directory into an existing one", () -> {
                    State s = state[0];
                    s.write("src/a.txt", "foo");
                    s.write("src/sub/b.txt", "bar");
                    s.write("dest/a.txt", "old");
                    s.write("dest/sub/c.txt", "baz");
                    s.fs.copy(s.url("src"), s.url("dest"), new Entry.CopyOptions(true, false, false, false)).join();
                    assertEquals("foo", s.text("dest/a.txt"));
                    assertEquals("bar", s.text("dest/sub/b.txt"));
                    assertEquals("baz", s.text("dest/sub/c.txt"));
                });
                suite.it("keeps the existing files of a merge with `exclusive: true`", exclusive, () -> {
                    State s = state[0];
                    s.write("src/a.txt", "foo");
                    s.write("dest/a.txt", "old");
                    s.rejects(s.fs.copy(s.url("src"), s.url("dest"), new Entry.CopyOptions(true, true, false, false)), FsError.Code.AlreadyExists);
                    assertEquals("old", s.text("dest/a.txt"));
                });
                suite.it("fails between a file and a directory", () -> {
                    State s = state[0];
                    s.write("a.txt", "foo");
                    s.write("dir/b.txt", "bar");
                    s.rejects(s.fs.copy(s.url("a.txt"), s.url("dir")), FsError.Code.IsADirectory);
                    s.rejects(s.fs.copy(s.url("dir"), s.url("a.txt"), new Entry.CopyOptions(true, false, false, false)), FsError.Code.NotADirectory);
                    assertEquals("foo", s.text("a.txt"));
                    assertEquals(names("b.txt", "file"), s.names("dir"));
                });
                suite.it("fails on a destination at or below the source without changes", () -> {
                    State s = state[0];
                    s.write("dir/a.txt", "foo");
                    s.rejects(s.fs.copy(s.url("dir"), s.url("dir/sub"), new Entry.CopyOptions(true, false, false, false)), FsError.Code.InvalidPath);
                    s.rejects(s.fs.copy(s.url("dir/"), s.url("dir"), new Entry.CopyOptions(true, false, false, false)), FsError.Code.InvalidPath);
                    s.rejects(s.fs.copy(s.url("dir/a.txt"), s.url("dir/a.txt")), FsError.Code.InvalidPath);
                    assertEquals(names("a.txt", "file"), s.names("dir"));
                    assertEquals("foo", s.text("dir/a.txt"));
                });
                suite.it("does not create the parent of the destination", () -> {
                    State s = state[0];
                    s.write("a.txt", "foo");
                    s.write("dir/b.txt", "bar");
                    s.rejects(s.fs.copy(s.url("a.txt"), s.url("missing/a.txt")), FsError.Code.NotFound);
                    s.rejects(s.fs.copy(s.url("dir"), s.url("missing/dir"), new Entry.CopyOptions(true, false, false, false)), FsError.Code.NotFound);
                    assertFalse(s.fs.exists(s.url("missing")).join());
                });
                suite.it("fails on a missing source", () -> {
                    State s = state[0];
                    s.rejects(s.fs.copy(s.url("missing.txt"), s.url("b.txt")), FsError.Code.NotFound);
                    assertFalse(s.fs.exists(s.url("b.txt")).join());
                });
            });

            Runnable defineSymlink = () -> {
                suite.it("stores the target as given, relative to the directory of the link", !windows, () -> {
                    State s = state[0];
                    s.write("dir/a.txt", "foo");
                    s.fs.symlink("a.txt", s.url("dir/link")).join();
                    assertEquals("a.txt", s.fs.readlink(s.url("dir/link")).join());
                    assertEquals("foo", s.text("dir/link"));
                });
                suite.it("creates a link to a directory", () -> {
                    State s = state[0];
                    s.write("dir/a.txt", "foo");
                    s.fs.symlink("dir", s.url("link")).join();
                    assertEquals("foo", s.text("link/a.txt"));
                });
                suite.it("fails on an existing entry", () -> {
                    State s = state[0];
                    s.write("a.txt", "foo");
                    s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions()).join();
                    s.rejects(s.fs.symlink("dir", s.url("a.txt")), FsError.Code.AlreadyExists);
                    s.rejects(s.fs.symlink("a.txt", s.url("dir")), FsError.Code.AlreadyExists);
                    assertEquals("foo", s.text("a.txt"));
                    assertEquals(Entry.Type.directory, s.fs.stat(s.url("dir"), new Entry.StatOptions(false)).join().type);
                });
                suite.it("fails to read a location that is not a link", () -> {
                    State s = state[0];
                    s.write("a.txt", "");
                    s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions()).join();
                    s.rejects(s.fs.readlink(s.url("a.txt")), FsError.Code.NotALink);
                    s.rejects(s.fs.readlink(s.url("dir")), FsError.Code.NotALink);
                    s.rejects(s.fs.readlink(s.url("missing")), FsError.Code.NotFound);
                });
                suite.it("reports a link itself with `follow: false`", () -> {
                    State s = state[0];
                    s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions()).join();
                    s.fs.symlink("dir", s.url("link")).join();
                    assertEquals(Entry.Type.directory, s.fs.stat(s.url("link")).join().type);
                    assertEquals(Entry.Type.symlink, s.fs.stat(s.url("link"), new Entry.StatOptions(false)).join().type);
                    assertEquals(Entry.Type.directory, s.fs.stat(s.url("link/"), new Entry.StatOptions(false)).join().type);
                });
                suite.it("reports a dangling link only with `follow: false`", !windows, () -> {
                    State s = state[0];
                    s.fs.symlink("missing", s.url("link")).join();
                    s.rejects(s.fs.stat(s.url("link")), FsError.Code.NotFound);
                    assertEquals(Entry.Type.symlink, s.fs.stat(s.url("link"), new Entry.StatOptions(false)).join().type);
                    assertFalse(s.fs.exists(s.url("link")).join());
                });
                suite.it("lists a link with its own type", () -> {
                    State s = state[0];
                    s.fs.mkdir(s.url("dir/target"), new Entry.MkdirOptions(true)).join();
                    s.fs.symlink("target", s.url("dir/link")).join();
                    assertEquals(names("link", "symlink", "target", "directory"), s.names("dir"));
                });
                suite.it("accepts an existing directory through a link with `recursive`", () -> {
                    State s = state[0];
                    s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions()).join();
                    s.fs.symlink("dir", s.url("link")).join();
                    s.fs.mkdir(s.url("link"), new Entry.MkdirOptions(true)).join();
                    s.rejects(s.fs.mkdir(s.url("link"), new Entry.MkdirOptions()), FsError.Code.AlreadyExists);
                });
                suite.it("removes a link without its target", () -> {
                    State s = state[0];
                    s.write("dir/a.txt", "");
                    s.fs.symlink("dir", s.url("link")).join();
                    s.fs.remove(s.url("link"), new Entry.RemoveOptions()).join();
                    assertFalse(s.fs.exists(s.url("link")).join());
                    assertTrue(s.fs.exists(s.url("dir/a.txt")).join());
                });
                suite.it("removes a link without its target with `recursive`, also named with a trailing separator", () -> {
                    State s = state[0];
                    s.write("dir/a.txt", "");
                    s.fs.symlink("dir", s.url("link")).join();
                    s.fs.symlink("dir", s.url("other")).join();
                    s.fs.remove(s.url("link"), new Entry.RemoveOptions(true, false)).join();
                    s.fs.remove(s.url("other/"), new Entry.RemoveOptions(true, false)).join();
                    assertEquals(names("dir", "directory"), s.names("."));
                    assertTrue(s.fs.exists(s.url("dir/a.txt")).join());
                });
                suite.it("removes the links below a directory without their targets with `recursive`", () -> {
                    State s = state[0];
                    s.write("target/a.txt", "");
                    s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions()).join();
                    s.fs.symlink("../target", s.url("dir/link")).join();
                    s.fs.remove(s.url("dir"), new Entry.RemoveOptions(true, false)).join();
                    assertFalse(s.fs.exists(s.url("dir")).join());
                    assertTrue(s.fs.exists(s.url("target/a.txt")).join());
                });
                suite.it("removes a link named with a trailing separator without its target", () -> {
                    State s = state[0];
                    s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions()).join();
                    s.fs.symlink("dir", s.url("link")).join();
                    s.fs.remove(s.url("link/"), new Entry.RemoveOptions()).join();
                    assertFalse(s.fs.exists(s.url("link")).join());
                    assertTrue(s.fs.exists(s.url("dir")).join());
                });
                suite.it("keeps a link to a file named with a trailing separator", !windows, () -> {
                    State s = state[0];
                    s.write("a.txt", "");
                    s.fs.symlink("a.txt", s.url("link")).join();
                    s.rejects(s.fs.remove(s.url("link/"), new Entry.RemoveOptions()), FsError.Code.NotADirectory);
                    assertEquals(Entry.Type.symlink, s.fs.stat(s.url("link"), new Entry.StatOptions(false)).join().type);
                    assertTrue(s.fs.exists(s.url("a.txt")).join());
                });
                suite.it("renames a link named with a trailing separator without its target", () -> {
                    State s = state[0];
                    s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions()).join();
                    s.fs.symlink("dir", s.url("link")).join();
                    s.fs.rename(s.url("link/"), s.url("moved")).join();
                    assertEquals(Entry.Type.symlink, s.fs.stat(s.url("moved"), new Entry.StatOptions(false)).join().type);
                    assertFalse(s.fs.exists(s.url("link")).join());
                    assertTrue(s.fs.exists(s.url("dir")).join());
                });
                suite.it("does not replace the target of a link named with a trailing separator", () -> {
                    State s = state[0];
                    s.write("src/a.txt", "");
                    s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions()).join();
                    s.fs.symlink("dir", s.url("link")).join();
                    try {
                        s.fs.rename(s.url("src"), s.url("link/")).join();
                    } catch (Throwable ignored) {
                        // 链接可能被替换，或重命名失败
                    }
                    assertFalse(s.fs.exists(s.url("dir/a.txt")).join());
                });
                suite.it("copies a link as a link", !windows, () -> {
                    State s = state[0];
                    s.write("dir/a.txt", "foo");
                    s.fs.symlink("a.txt", s.url("dir/link")).join();
                    s.fs.copy(s.url("dir"), s.url("copied"), new Entry.CopyOptions(true, false, false, false)).join();
                    assertEquals("a.txt", s.fs.readlink(s.url("copied/link")).join());
                    s.fs.copy(s.url("dir/link"), s.url("link")).join();
                    assertEquals("a.txt", s.fs.readlink(s.url("link")).join());
                    s.rejects(s.fs.copy(s.url("dir/link"), s.url("link"), new Entry.CopyOptions(false, true, false, false)), FsError.Code.AlreadyExists);
                });
                suite.it("exclusively creates the file named by a dangling destination link", exclusive && !windows, () -> {
                    State s = state[0];
                    s.fs.symlink("missing", s.url("link")).join();
                    FileRef entry = s.file("link");
                    entry.write("first", new Entry.WriteOptions(true, false)).join();
                    s.rejects(entry.write("second", new Entry.WriteOptions(true, false)), FsError.Code.AlreadyExists);
                    assertEquals("first", s.text("missing"));
                    assertEquals("missing", s.fs.readlink(s.url("link")).join());
                });
                suite.it("copies a file through a dangling link, also with `exclusive: true`", exclusive && !windows, () -> {
                    State s = state[0];
                    s.write("a.txt", "foo");
                    s.fs.symlink("target.txt", s.url("link")).join();
                    s.fs.copy(s.url("a.txt"), s.url("link"), new Entry.CopyOptions(false, true, false, false)).join();
                    assertEquals("foo", s.text("target.txt"));
                    assertEquals(Entry.Type.symlink, s.fs.stat(s.url("link"), new Entry.StatOptions(false)).join().type);
                    s.rejects(s.fs.copy(s.url("a.txt"), s.url("link"), new Entry.CopyOptions(false, true, false, false)), FsError.Code.AlreadyExists);
                });
                suite.it("copies what a link points to with `dereference`", !windows, () -> {
                    State s = state[0];
                    s.write("dir/a.txt", "foo");
                    s.fs.symlink("a.txt", s.url("dir/link")).join();
                    s.fs.symlink("dir", s.url("outer")).join();
                    s.fs.copy(s.url("outer"), s.url("copied"), new Entry.CopyOptions(true, false, true, false)).join();
                    assertEquals(Entry.Type.directory, s.fs.stat(s.url("copied"), new Entry.StatOptions(false)).join().type);
                    assertEquals(Entry.Type.file, s.fs.stat(s.url("copied/link"), new Entry.StatOptions(false)).join().type);
                    assertEquals("foo", s.text("copied/link"));
                });
            };
            suite.describe("symlink", symlinks, defineSymlink);
            suite.describe("symlink", !symlinks, () -> {
                suite.it("fails to create or read a link with `NotSupported`", () -> {
                    State s = state[0];
                    s.write("a.txt", "");
                    s.rejects(s.fs.symlink("a.txt", s.url("link")), FsError.Code.NotSupported);
                    s.rejects(s.fs.readlink(s.url("a.txt")), FsError.Code.NotSupported);
                });
            });

            suite.describe("slice", () -> {
                suite.it("reads a range with the semantics of `Blob.slice()`", () -> {
                    State s = state[0];
                    String content = "0123456789";
                    s.write("a.txt", content);
                    FileRef file = s.file("a.txt");
                    Long[][] ranges = { {}, { 2L }, { 2L, 5L }, { -3L }, { -5L, -2L }, { 3L, -2L }, { -20L, 2L }, { 8L, -5L }, { 5L, 2L }, { 20L }, { 0L, 20L }, { 10L },
                            { 1L << 53 }, { 0L, 1L << 60 }, { -(1L << 60) } };
                    for (Long[] range : ranges) {
                        Long start = range.length > 0 ? range[0] : null;
                        Long end = range.length > 1 ? range[1] : null;
                        assertEquals(blobSlice(content, start, end), file.slice(start, end).text().join(), "slice(" + start + ", " + end + ")");
                    }
                });
                suite.it("reads a slice of a slice relative to the slice", () -> {
                    State s = state[0];
                    String content = "0123456789";
                    s.write("a.txt", content);
                    FileRef file = s.file("a.txt");
                    Long[][][] chains = { { { 2L, 8L }, { 1L, 3L } }, { { -6L }, { -3L, -1L } }, { { 2L }, { -3L } }, { { 1L, -1L }, { 2L, 100L } },
                            { { 5L, 2L }, { 0L, 1L } }, { { 1L }, { 1L }, { 1L, 3L } }, { { 9007199254740991L }, { 1L } } };
                    for (Long[][] chain : chains) {
                        FileRef slice = file;
                        String expected = content;
                        for (Long[] range : chain) {
                            Long start = range.length > 0 ? range[0] : null;
                            Long end = range.length > 1 ? range[1] : null;
                            slice = slice.slice(start, end);
                            expected = blobSlice(expected, start, end);
                        }
                        assertEquals(expected, slice.text().join(), Arrays.deepToString(chain));
                    }
                });
                suite.it("reads a range of a content of several chunks", () -> {
                    State s = state[0];
                    byte[] bytes = new byte[200 * 1024];
                    for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) (i % 251);
                    s.write("a.bin", bytes);
                    FileRef file = s.file("a.bin");
                    assertArrayEquals(Arrays.copyOfRange(bytes, 70000, 140000), file.slice(70000, 140000).bytes().join());
                    assertArrayEquals(Arrays.copyOfRange(bytes, bytes.length - 70000, bytes.length), file.slice(-70000, null).bytes().join());
                });
                suite.it("fails to read a slice of a missing file or of a directory, also if it is empty", () -> {
                    State s = state[0];
                    s.fs.mkdir(s.url("dir"), new Entry.MkdirOptions()).join();
                    Long[][] ranges = { { 1L, 2L }, { 0L, 0L }, { -2L } };
                    for (Long[] range : ranges) {
                        Long start = range.length > 0 ? range[0] : null;
                        Long end = range.length > 1 ? range[1] : null;
                        s.rejects(s.file("missing.txt").slice(start, end).text(), FsError.Code.NotFound);
                        s.rejects(s.file("dir").slice(start, end).text(), FsError.Code.IsADirectory);
                    }
                });
                suite.it("rejects a write to a slice with a `TypeError`", () -> {
                    State s = state[0];
                    s.write("a.txt", "0123456789");
                    Throwable error = failureOf(() -> s.file("a.txt").slice(1, null).write("foo"));
                    assertTrue(error instanceof Versions.TypeError, String.valueOf(error));
                    assertEquals("0123456789", s.text("a.txt"));
                });
            });

            suite.describe("location", () -> {
                suite.it("does not apply an operation on a directory location to a file", () -> {
                    State s = state[0];
                    s.write("a.txt", "foo");
                    Url dir = s.url("a.txt/");
                    s.rejects(s.fs.file(dir).text(), FsError.Code.IsADirectory);
                    s.rejects(s.fs.file(dir).write("bar"), FsError.Code.IsADirectory);
                    List<java.util.function.Supplier<CompletableFuture<?>>> operations = Arrays.asList(
                            () -> s.fs.access(dir, Entry.AccessMode.write),
                            () -> s.fs.stat(dir),
                            () -> CompletableFuture.supplyAsync(() -> s.list("a.txt/")),
                            () -> s.fs.rename(dir, s.url("b.txt")),
                            () -> s.fs.copy(dir, s.url("b.txt")),
                            () -> s.fs.remove(dir, new Entry.RemoveOptions()));
                    for (java.util.function.Supplier<CompletableFuture<?>> operation : operations) {
                        s.rejects(operation.get(), FsError.Code.NotADirectory);
                    }
                    assertEquals("foo", s.text("a.txt"));
                });
            });
        });

        // 每个测试在新的上下文中运行
        return wrap(suite.toDynamic(), options, state);
    }

    /** 把每个叶子测试包进新的上下文：挂载 {@code std:fs} 与 provider，结束后释放。 */
    private static Stream<DynamicNode> wrap(Stream<DynamicNode> nodes, Options options, State[] state) {
        return nodes.map(node -> {
            if (node instanceof org.junit.jupiter.api.DynamicContainer) {
                org.junit.jupiter.api.DynamicContainer container = (org.junit.jupiter.api.DynamicContainer) node;
                return (DynamicNode) org.junit.jupiter.api.DynamicContainer.dynamicContainer(container.getDisplayName(),
                        wrap((Stream<DynamicNode>) (Stream<?>) container.getChildren(), options, state));
            }
            org.junit.jupiter.api.DynamicTest test = (org.junit.jupiter.api.DynamicTest) node;
            return org.junit.jupiter.api.DynamicTest.dynamicTest(test.getDisplayName(), () -> {
                Context ctx = new Context();
                Fiber<?> fiber = ctx.use(Component.of(Fs.class));
                fiber.await().join();
                state[0] = new State(ctx, options.setup(ctx), options);
                try {
                    test.getExecutable().execute();
                } finally {
                    state[0] = null;
                    fiber.dispose().join();
                    options.teardown();
                }
            });
        });
    }

    /** {@code Blob.slice()} 的文本语义：偏移按长度截断，负数从末尾算起。 */
    public static String blobSlice(String content, Long start, Long end) {
        long length = content.length();
        long from = start == null ? 0 : start < 0 ? Math.max(length + start, 0) : Math.min(start, length);
        long to = end == null ? length : end < 0 ? Math.max(length + end, 0) : Math.min(end, length);
        if (to < from) to = from;
        return content.substring((int) from, (int) to);
    }

    public static void walk(State s, DirRef dir, String prefix, Map<String, String> contents) {
        for (EntryRef entry : dir.list()) {
            if (entry.type == Entry.Type.directory) {
                walk(s, (DirRef) entry, prefix + entry.name() + "/", contents);
            } else if (entry.type == Entry.Type.file) {
                contents.put(prefix + entry.name(), ((FileRef) entry).text().join());
            }
        }
    }

    public static List<Object> names(Object... pairs) {
        List<Object> out = new ArrayList<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.add(Arrays.asList(pairs[i], pairs[i + 1]));
        }
        return out;
    }

    /** 一个失败结果的提取：同步抛出或 future 失败。 */
    @FunctionalInterface
    public interface ThrowingSupplier<T> {
        T get() throws Throwable;
    }

    public static Throwable failureOf(CompletableFuture<?> promise) {
        return failureOf(() -> promise);
    }

    public static Throwable failureOf(ThrowingSupplier<?> body) {
        try {
            Object result = body.get();
            if (result instanceof CompletableFuture) {
                try {
                    ((CompletableFuture<?>) result).join();
                } catch (Throwable error) {
                    return Suite.unwrap(error);
                }
            }
        } catch (Throwable error) {
            return Suite.unwrap(error);
        }
        return null;
    }

    /** 每个测试的状态：上下文、{@code std:fs}、基 URL 与配置。 */
    static final class State {
        final Context ctx;
        final Fs fs;
        final Url base;
        private final Options options;

        State(Context ctx, Url base, Options options) {
            this.ctx = ctx;
            this.fs = (Fs) ctx.get("std:fs");
            this.base = base;
            this.options = options;
        }

        Url url(String path) {
            return Url.resolve(path, base);
        }

        void write(String path, String content) {
            write(path, content.getBytes(StandardCharsets.UTF_8));
        }

        void write(String path, byte[] content) {
            Url location = url(path);
            fs.mkdir(location.withPathname(location.pathname().substring(0, location.pathname().lastIndexOf('/') + 1)), new Entry.MkdirOptions(true)).join();
            file(path).write(content).join();
        }

        String text(String path) {
            return file(path).text().join();
        }

        List<EntryRef> list(String path) {
            List<EntryRef> entries = new ArrayList<>();
            for (EntryRef entry : fs.dir(url(path)).list()) entries.add(entry);
            return entries;
        }

        List<Object> names(String path) {
            List<Object> out = new ArrayList<>();
            for (EntryRef entry : list(path)) out.add(Arrays.asList(entry.name(), entry.type.name()));
            out.sort(Comparator.comparing(pair -> (String) ((List<?>) pair).get(0)));
            return out;
        }

        FileRef file(String path) {
            return fs.file(url(path));
        }

        CompletableFuture<Entry.WriteResult> atomic(String path, Object data) {
            return file(path).write(data, new Entry.WriteOptions(null, null, true, null));
        }

        String version(String path) throws Throwable {
            String custom = options.version(ctx, url(path));
            if (custom != null) return custom;
            String version = fs.stat(url(path)).join().version;
            assertNotNull(version);
            return version;
        }

        FsError rejects(CompletableFuture<?> promise, FsError.Code... codes) {
            Throwable error = failureOf(() -> promise);
            assertTrue(error instanceof FsError, "expected FsError, got " + error);
            FsError fsError = (FsError) error;
            List<FsError.Code> allowed = Arrays.asList(codes);
            assertTrue(allowed.contains(fsError.code), "expected " + allowed + ", got " + fsError.code + " (" + fsError.getMessage() + ")");
            return fsError;
        }

        FsError rejects(ThrowingSupplier<CompletableFuture<?>> body, FsError.Code... codes) {
            Throwable error = failureOf(body);
            assertTrue(error instanceof FsError, "expected FsError, got " + error);
            FsError fsError = (FsError) error;
            List<FsError.Code> allowed = Arrays.asList(codes);
            assertTrue(allowed.contains(fsError.code), "expected " + allowed + ", got " + fsError.code + " (" + fsError.getMessage() + ")");
            return fsError;
        }
    }
}
