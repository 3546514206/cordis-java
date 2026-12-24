package cordis.fs.memory;

import cordis.core.Component;
import cordis.core.Context;
import cordis.core.Fiber;
import cordis.fs.Entry;
import cordis.fs.Fs;
import cordis.fs.Filter;
import cordis.fs.FsError;
import cordis.fs.FsProvider;
import cordis.fs.Url;
import cordis.fs.Watcher;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static cordis.fs.memory.MemoryFsTest.assertFsError;
import static cordis.fs.memory.MemoryFsTest.assertText;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code describe('MemoryFs')} 下的用例，每个用例一个静态方法。 */
final class MemoryFsSpecific {
    private MemoryFsSpecific() {}

    /** 一组随用例结束而释放的 fiber，与 TS 的 {@code fibers} 对应。 */
    static final class Harness implements AutoCloseable {
        final List<Fiber<?>> fibers = new ArrayList<>();
        final Context ctx;
        final Fs fs;

        Harness() {
            ctx = new Context();
            fs = (Fs) settle(ctx.use(Component.of(Fs.class), config("baseUrl", "memory:///"))).instance();
        }

        /** 等待 fiber 启动，失败时抛出原因。 */
        <T> Fiber<T> settle(Fiber<T> fiber) {
            fibers.add(fiber);
            fiber.await().join();
            return fiber;
        }

        /** fiber 的最终状态，失败不抛出。 */
        Fiber.State start(Object memoryConfig) {
            Fiber<MemoryFs> fiber = ctx.use(Component.of(MemoryFs.class), memoryConfig);
            fibers.add(fiber);
            fiber.await().handle((value, error) -> null).join();
            return fiber.state();
        }

        MemoryFs use(Object memoryConfig) {
            return (MemoryFs) settle(ctx.use(Component.of(MemoryFs.class), memoryConfig)).instance();
        }

        /** 带初始文件的上下文。 */
        static Harness setup(Map<String, Object> files) {
            Harness out = new Harness();
            out.use(config("files", files));
            return out;
        }

        static Harness setup() {
            return setup(Collections.emptyMap());
        }

        @Override
        public void close() {
            for (Fiber<?> fiber : fibers) fiber.dispose().join();
            ctx.dispose().join();
        }
    }

    static Map<String, Object> config(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) out.put((String) pairs[i], pairs[i + 1]);
        return out;
    }

    /** 一个由测试逐块投递的 body，与 TS 的 {@code ReadableStream} + controller 对应。 */
    static final class Body extends InputStream {
        private final BlockingQueue<Object> chunks = new LinkedBlockingQueue<>();
        private byte[] current = new byte[0];
        private int offset = 0;

        void enqueue(byte[] data) {
            chunks.add(data);
        }

        void enqueue(String text) {
            enqueue(text.getBytes(StandardCharsets.UTF_8));
        }

        void error(Throwable error) {
            chunks.add(error);
        }

        @Override
        public void close() {
            chunks.add(Boolean.TRUE);
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            while (offset >= current.length) {
                Object next;
                try {
                    next = chunks.take();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IOException(error);
                }
                if (next instanceof IOException) throw (IOException) next;
                if (next instanceof Throwable) throw new IOException((Throwable) next);
                if (next == Boolean.TRUE) return -1;
                current = (byte[]) next;
                offset = 0;
            }
            int n = Math.min(len, current.length - offset);
            System.arraycopy(current, offset, b, off, n);
            offset += n;
            return n;
        }
    }

    static void dispose(Watcher watcher) {
        watcher.dispose.disposeAsync().join();
    }

    static List<String> watch(Fs fs, String path, Object filter) {
        List<String> seen = new ArrayList<>();
        Watcher watcher = filter == null ? fs.watch(path) : fs.watch(path, new Entry.WatchOptions(filter));
        watcher.onChange(url -> seen.add(url.href()));
        return seen;
    }

    // -- 顶层用例 --

    static void exclusiveAtomicCreation() throws Exception {
        try (Harness h = Harness.setup(config("src", "winner"))) {
            Fs fs = h.fs;
            Entry.WriteOptions options = new Entry.WriteOptions(true, true);
            Body body = new Body();
            CompletableFuture<Entry.WriteResult> pending = CompletableFuture.supplyAsync(() -> fs.file("memory:///dest").write(body, options))
                .thenCompose(f -> f);
            body.enqueue(new byte[] {1});
            assertEquals(false, fs.exists("memory:///dest").join());
            fs.copy("memory:///src", "memory:///dest", new Entry.CopyOptions(null, true, null, true)).join();
            body.close();
            assertFsError(FsError.Code.AlreadyExists, pending);
            assertText("winner", fs, "memory:///dest");
        }
    }

    static void oneOfTwoWriters() throws Exception {
        try (Harness h = Harness.setup(config("a.txt", "old"))) {
            Fs fs = h.fs;
            String version = fs.stat("memory:///a.txt").join().version;
            Body body = new Body();
            CompletableFuture<Entry.WriteResult> pending = CompletableFuture.supplyAsync(() -> fs.file("memory:///a.txt").write(body, new Entry.WriteOptions(null, null, true, version)))
                .thenCompose(f -> f);
            body.enqueue("first");
            Entry.WriteResult result = fs.file("memory:///a.txt").write("second", new Entry.WriteOptions(null, null, true, version)).join();
            body.close();
            assertFsError(FsError.Code.VersionMismatch, pending);
            assertEquals("second", fs.file("memory:///a.txt").text(result.version).join());
        }
    }

    // -- mount --

    static void mountsAtSchemeOrUrl() throws Exception {
        try (Harness h = Harness.setup(config("a.txt", "foo"))) {
            h.use(config("mount", "other:", "files", config("a.txt", "bar")));
            h.use(config("mount", "mem://data", "files", config("a.txt", "baz")));
            assertText("foo", h.fs, "memory:///a.txt");
            assertText("bar", h.fs, "other:///a.txt");
            assertText("baz", h.fs, "mem://data/a.txt");
        }
    }

    static void absoluteKeysOfSchemeWithHost() throws Exception {
        try (Harness h = Harness.setup()) {
            assertEquals(Fiber.State.ACTIVE, h.start(config("mount", "https:")));
            h.use(config("mount", "wss:", "files", config("wss://app/a.txt", "foo")));
            assertText("foo", h.fs, "wss://app/a.txt");
        }
    }

    static void absoluteKeysOfEmptyMount() throws Exception {
        try (Harness h = new Harness()) {
            h.use(config("mount", "", "files", config("https://app/a.txt", "foo", "file:///b.txt", "bar")));
            assertText("foo", h.fs, "https://app/a.txt");
            assertText("bar", h.fs, "file:///b.txt");
        }
    }

    static void failsToStart(String mount, String key) throws Exception {
        try (Harness h = new Harness()) {
            assertEquals(Fiber.State.FAILED, h.start(config("mount", mount, "files", config(key, ""))));
        }
    }

    // -- files --

    static void createsInitialEntries() throws Exception {
        try (Harness h = Harness.setup(config("a/b.txt", "foo", "dir", config(
            "c.txt", "bar", "nested/d.bin", new byte[] {1, 2, 3}, "empty", config())))) {
            Fs fs = h.fs;
            assertText("foo", fs, "a/b.txt");
            assertText("bar", fs, "dir/c.txt");
            assertArrayEquals(new byte[] {1, 2, 3}, fs.file("dir/nested/d.bin").bytes().join());
            fs.remove("dir/empty/", new Entry.RemoveOptions()).join();
        }
    }

    static void rejectsFileBelowFile() throws Exception {
        try (Harness h = new Harness()) {
            assertEquals(Fiber.State.FAILED, h.start(config("files", config("a", "foo", "a/b", "bar"))));
        }
    }

    // -- read --

    static void readsContentOfCreation() throws Exception {
        try (Harness h = Harness.setup(config("a.txt", "foo"))) {
            Fs fs = h.fs;
            InputStream stream = fs.file("a.txt").stream();
            fs.file("a.txt").write("bar").join();
            assertEquals("foo", new String(readAll(stream), StandardCharsets.UTF_8));
        }
    }

    static void keepsContentApart() throws Exception {
        byte[] data = "foo".getBytes(StandardCharsets.UTF_8);
        try (Harness h = Harness.setup(config("a.txt", data))) {
            Fs fs = h.fs;
            data[0] = 0;
            try (InputStream stream = fs.file("a.txt").stream()) {
                byte[] chunk = new byte[8];
                assertTrue(stream.read(chunk) > 0);
                Arrays.fill(chunk, (byte) 0);
            }
            assertText("foo", fs, "a.txt");
        }
    }

    // -- write --

    static void rejectsWithStreamError() throws Exception {
        try (Harness h = Harness.setup(config("a.txt", "foo"))) {
            Fs fs = h.fs;
            IOException error = new IOException("aborted");
            Body body = new Body();
            body.enqueue("bar");
            body.error(error);
            assertSame(error, FsError.unwrap(failure(fs.file("a.txt").write(body))));
            assertText("foo", fs, "a.txt");
        }
    }

    static void keepsReusedChunks() throws Exception {
        try (Harness h = Harness.setup()) {
            Fs fs = h.fs;
            byte[] chunk = new byte[1];
            String[] values = {"A", "B", "C"};
            InputStream body = new InputStream() {
                int index = 0;

                @Override
                public int read() {
                    if (index >= values.length) return -1;
                    chunk[0] = (byte) values[index++].charAt(0);
                    return chunk[0];
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    if (index >= values.length) return -1;
                    chunk[0] = (byte) values[index++].charAt(0);
                    System.arraycopy(chunk, 0, b, off, 1);
                    return 1;
                }
            };
            fs.file("a.txt").write(body).join();
            assertText("ABC", fs, "a.txt");
        }
    }

    static void failsWhenParentRemoved() throws Exception {
        try (Harness h = Harness.setup(config("dir/", config()))) {
            Fs fs = h.fs;
            CountDownLatch resume = new CountDownLatch(1);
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
                    if (delivered) return -1;
                    try {
                        resume.await();
                    } catch (InterruptedException error) {
                        throw new IOException(error);
                    }
                    delivered = true;
                    byte[] data = "foo".getBytes(StandardCharsets.UTF_8);
                    System.arraycopy(data, 0, b, off, data.length);
                    return data.length;
                }
            };
            CompletableFuture<Entry.WriteResult> write = CompletableFuture.supplyAsync(() -> fs.file("dir/a.txt").write(body)).thenCompose(f -> f);
            Thread.sleep(20);
            fs.remove("dir", new Entry.RemoveOptions()).join();
            resume.countDown();
            assertFsError(FsError.Code.NotFound, write);
        }
    }

    // -- stat --

    static void reportsMtimes() throws Exception {
        try (Harness h = Harness.setup(config("dir/a.txt", "foo"))) {
            Fs fs = h.fs;
            long before = fs.stat("dir").join().mtime.getTime();
            Thread.sleep(5);
            fs.file("dir/a.txt").write("bar").join();
            assertTrue(fs.stat("dir/a.txt").join().mtime.getTime() > before);
            assertEquals(before, fs.stat("dir").join().mtime.getTime());
            Thread.sleep(5);
            fs.file("dir/b.txt").write("").join();
            long created = fs.stat("dir").join().mtime.getTime();
            assertTrue(created > before);
            long fileTime = fs.stat("dir/a.txt").join().mtime.getTime();
            Thread.sleep(5);
            fs.remove("dir/b.txt", new Entry.RemoveOptions()).join();
            assertTrue(fs.stat("dir").join().mtime.getTime() > created);
            assertEquals(fileTime, fs.stat("dir/a.txt").join().mtime.getTime());
            Thread.sleep(5);
            fs.copy("dir/a.txt", "dir/c.txt").join();
            assertTrue(fs.stat("dir/c.txt").join().mtime.getTime() >= fs.stat("dir/a.txt").join().mtime.getTime());
            assertTrue(fs.stat("dir").join().mtime.getTime() > created);
        }
    }

    // -- copy --

    static void concurrentExclusiveCopies() throws Exception {
        try (Harness h = Harness.setup(config("a.txt", "foo", "b.txt", "bar"))) {
            Fs fs = h.fs;
            Entry.CopyOptions options = new Entry.CopyOptions(null, true, null, null);
            CompletableFuture<Void> first = fs.copy("a.txt", "c.txt", options);
            CompletableFuture<Void> second = fs.copy("b.txt", "c.txt", options);
            Throwable[] errors = {failure(first), failure(second)};
            int created = errors[0] == null ? 0 : 1;
            assertEquals(1, (errors[0] == null ? 1 : 0) + (errors[1] == null ? 1 : 0));
            assertInstanceOf(FsError.class, errors[1 - created]);
            assertEquals(FsError.Code.AlreadyExists, ((FsError) errors[1 - created]).code);
            assertText(new String[] {"foo", "bar"}[created], fs, "c.txt");
        }
    }

    static void copiesBetweenMounts() throws Exception {
        try (Harness h = new Harness()) {
            h.use(config("mount", "memory://one/", "files", config("src/a.txt", "foo", "src/sub/b.txt", "bar")));
            h.use(config("mount", "memory://two/"));
            h.fs.copy("memory://one/src", "memory://two/dest", new Entry.CopyOptions(true, null, null, null)).join();
            assertText("foo", h.fs, "memory://two/dest/a.txt");
            assertText("bar", h.fs, "memory://two/dest/sub/b.txt");
        }
    }

    // -- location --

    static void keepsRootsApart() throws Exception {
        try (Harness h = Harness.setup(config("a.txt", "app", "memory://other/a.txt", "other"))) {
            assertText("app", h.fs, "memory:///a.txt");
            assertText("other", h.fs, "memory://other/a.txt");
        }
    }

    static void namesByDecodedPath() throws Exception {
        try (Harness h = Harness.setup(config("a b/c#d.txt", "foo"))) {
            Fs fs = h.fs;
            assertText("foo", fs, "memory:///a%20b/c%23d.txt");
            assertText("foo", fs, "memory:///a%20b//c%23d.txt");
            fs.file("memory:///%41.txt").write("bar").join();
            assertText("bar", fs, "memory:///A.txt");
        }
    }

    static void rejectsOpaqueUrl() throws Exception {
        try (Harness h = Harness.setup(config("a/b", "foo"))) {
            Fs fs = h.fs;
            assertFsError(FsError.Code.InvalidPath, fs.file("memory:a").text());
            assertEquals(FsError.Code.InvalidPath, assertThrows(FsError.class, () -> fs.watch("memory:a")).code);
        }
    }

    // -- watch --

    static void watchesFileWrites() throws Exception {
        try (Harness h = Harness.setup(config("a.txt", ""))) {
            Fs fs = h.fs;
            List<String> seen = watch(fs, "a.txt", null);
            fs.file("a.txt").write("foo").join();
            fs.file("b.txt").write("foo").join();
            assertEquals(Collections.singletonList("memory:///a.txt"), seen);
        }
    }

    static void watchesRename() throws Exception {
        try (Harness h = Harness.setup()) {
            Fs fs = h.fs;
            List<String> seen = watch(fs, "a.txt", null);
            fs.file("a.txt.tmp").write("foo").join();
            fs.rename("a.txt.tmp", "a.txt").join();
            fs.file("a.txt.tmp").write("bar").join();
            fs.rename("a.txt.tmp", "a.txt").join();
            assertEquals(Arrays.asList("memory:///a.txt", "memory:///a.txt"), seen);
        }
    }

    static void watchesDirectory() throws Exception {
        try (Harness h = Harness.setup(config("dir/nested/", config(), "src/x/a.txt", ""))) {
            Fs fs = h.fs;
            List<String> seen = watch(fs, "dir/", null);
            fs.file("dir/nested/b.txt").write("foo").join();
            fs.rename("src", "dir/src").join();
            assertEquals(Arrays.asList("memory:///dir/nested/b.txt", "memory:///dir/src/x/a.txt"), seen);
        }
    }

    static void watchesEncodedNames() throws Exception {
        try (Harness h = Harness.setup()) {
            Fs fs = h.fs;
            List<String> seen = watch(fs, ".", null);
            String[] names = {"a#b?c%d.txt", "a ", " a", "a\tb", "a\nb", "a\\b"};
            String[] encoded = {"a%23b%3Fc%25d.txt", "a%20", "%20a", "a%09b", "a%0Ab", "a%5Cb"};
            for (String name : names) fs.file(Collections.singletonList(name)).write(name).join();
            List<String> expected = new ArrayList<>();
            for (String name : encoded) expected.add("memory:///" + name);
            assertEquals(expected, seen);
            for (int i = 0; i < seen.size(); i++) {
                assertEquals(names[i], fs.file(Url.parse(seen.get(i))).text().join());
            }
        }
    }

    static void watchesWithPredicate() throws Exception {
        try (Harness h = Harness.setup(config("dir/lib/", config(), "dir/src/", config()))) {
            Fs fs = h.fs;
            List<String> tested = new ArrayList<>();
            Filter.Predicate2 predicate = (path, isDirectory) -> {
                tested.add(path + ":" + isDirectory);
                return !"lib".equals(path);
            };
            List<String> seen = watch(fs, "dir", predicate);
            fs.file("dir/lib/a.txt").write("").join();
            fs.file("dir/src/a.txt").write("").join();
            assertEquals(Collections.singletonList("memory:///dir/src/a.txt"), seen);
            assertTrue(tested.contains("lib:true"), tested.toString());
            assertTrue(tested.contains("src:true"), tested.toString());
            assertTrue(tested.contains("src/a.txt:false"), tested.toString());
        }
    }

    static void watchesWithGlobs() throws Exception {
        try (Harness h = Harness.setup(config("dir/src/", config(), "dir/lib/", config()))) {
            Fs fs = h.fs;
            List<String> seen = watch(fs, "dir", Arrays.asList("src/**/*.ts", "!src/**/*.spec.ts"));
            for (String name : new String[] {"src/a.ts", "src/a.spec.ts", "lib/b.ts"}) {
                fs.file("dir/" + name).write("").join();
            }
            assertEquals(Collections.singletonList("memory:///dir/src/a.ts"), seen);
        }
    }

    static void doesNotFilterWatchedFile() throws Exception {
        try (Harness h = Harness.setup()) {
            Fs fs = h.fs;
            List<String> seen = watch(fs, "a.txt", (Filter.Predicate2) (path, isDirectory) -> false);
            fs.file("a.txt").write("").join();
            assertEquals(Collections.singletonList("memory:///a.txt"), seen);
        }
    }

    static void reportsReadyUntilDisposed() throws Exception {
        try (Harness h = Harness.setup()) {
            Fs fs = h.fs;
            Watcher watcher = fs.watch("a.txt");
            List<String> seen = new ArrayList<>();
            CountDownLatch ready = new CountDownLatch(1);
            watcher.onChange(url -> seen.add(url.href()));
            watcher.onReady(ready::countDown);
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            dispose(watcher);
            fs.file("a.txt").write("").join();
            assertEquals(Collections.emptyList(), seen);
        }
    }

    // -- fiber --

    static void failsWithConflictingMount() throws Exception {
        try (Harness h = new Harness()) {
            assertEquals(Fiber.State.ACTIVE, h.start(config("mount", "memory://a/")));
            assertEquals(Fiber.State.FAILED, h.start(config("mount", "memory://a/b/")));
        }
    }

    // -- 辅助 --

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) >= 0) out.write(buffer, 0, n);
        return out.toByteArray();
    }

    /** promise 的错误，成功时为 {@code null}。 */
    static Throwable failure(CompletableFuture<?> promise) {
        try {
            promise.join();
            return null;
        } catch (Exception error) {
            return FsError.unwrap(error);
        }
    }

}
