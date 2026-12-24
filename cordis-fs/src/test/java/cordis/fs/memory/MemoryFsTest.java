package cordis.fs.memory;

import cordis.core.Component;
import cordis.core.Context;
import cordis.core.Fiber;
import cordis.fs.Entry;
import cordis.fs.Fs;
import cordis.fs.FsConformance;
import cordis.fs.FsError;
import cordis.fs.FsProvider;
import cordis.fs.Url;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.DynamicContainer.dynamicContainer;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * 移植 {@code cordis/packages/fs/memory/tests/index.spec.ts}。
 */
class MemoryFsTest {
    /** 所有测试共用的工作目录。 */
    static final String BASE = "memory://conformance/";

    /** 由 {@code new} 创建、不经过 fiber 的 provider，与 TS 中直接实例化的子类对应。 */
    static MemoryFs plain(Context ctx) {
        return new MemoryFs(ctx, "memory:", Collections.emptyMap()) {
            @Override
            public FsProvider.Capabilities capabilities() {
                return new FsProvider.Capabilities(null, false, true, true, false, false);
            }
        };
    }

    static MemoryFs readWriteVersioned(Context ctx) {
        return new MemoryFs(ctx, "memory:", Collections.emptyMap()) {
            @Override
            public FsProvider.Capabilities capabilities() {
                return new FsProvider.Capabilities("signed", false, true, false, true, true);
            }
        };
    }

    @TestFactory
    Stream<DynamicNode> conformance() {
        List<DynamicNode> nodes = new ArrayList<>();
        FsConformance.Options full = new FsConformance.Options() {
            Fiber<MemoryFs> fiber;

            @Override
            public Url setup(Context ctx) {
                fiber = ctx.use(Component.of(MemoryFs.class));
                fiber.await().join();
                return Url.parse(BASE);
            }

            @Override
            public void teardown() {
                fiber.dispose().join();
            }

            @Override
            public FsConformance.Capabilities capabilities() {
                return new FsConformance.Capabilities(true, true, true, true, true, true);
            }
        };
        FsConformance.Options plainOptions = new FsConformance.Options() {
            @Override
            public Url setup(Context ctx) {
                plain(ctx);
                return Url.parse(BASE);
            }

            @Override
            public FsConformance.Capabilities capabilities() {
                FsConformance.Capabilities caps = new FsConformance.Capabilities();
                caps.exclusive = true;
                caps.conditionalStat = true;
                return caps;
            }
        };
        FsConformance.Options versioned = new FsConformance.Options() {
            @Override
            public Url setup(Context ctx) {
                readWriteVersioned(ctx);
                return Url.parse(BASE);
            }

            @Override
            public FsConformance.Capabilities capabilities() {
                FsConformance.Capabilities caps = new FsConformance.Capabilities();
                caps.exclusive = true;
                caps.conditionalRead = true;
                caps.conditionalWrite = true;
                return caps;
            }

            @Override
            public String version(Context ctx, Url url) {
                Entry.ReadResult result = ((Fs) ctx.get("std:fs")).mountOf(url).provider.read(url, new Entry.ReadOptions()).join();
                try {
                    result.stream.close();
                } catch (java.io.IOException ignored) {
                    // 关闭内存流不会失败
                }
                return result.version;
            }
        };
        nodes.addAll(FsConformance.conformance("MemoryFs", full).collect(Collectors.toList()));
        nodes.addAll(FsConformance.conformance("MemoryFs with composed operations", plainOptions).collect(Collectors.toList()));
        nodes.addAll(FsConformance.conformance("MemoryFs with conditional reads and writes alone", versioned).collect(Collectors.toList()));
        return nodes.stream();
    }

    @TestFactory
    Stream<DynamicNode> specific() {
        List<DynamicNode> nodes = new ArrayList<>();
        List<DynamicTest> tests = new ArrayList<>();
        tests.add(DynamicTest.dynamicTest("checks exclusive atomic creation when the write commits", MemoryFsSpecific::exclusiveAtomicCreation));
        tests.add(DynamicTest.dynamicTest("lets one of two writers of the same version commit", MemoryFsSpecific::oneOfTwoWriters));
        tests.add(DynamicTest.dynamicTest("mounts at `memory:` by default, or at `config.mount`", MemoryFsSpecific::mountsAtSchemeOrUrl));
        tests.add(DynamicTest.dynamicTest("takes absolute keys for a mount at a scheme whose URLs require a host", MemoryFsSpecific::absoluteKeysOfSchemeWithHost));
        tests.add(DynamicTest.dynamicTest("takes absolute keys of any scheme for a mount at the empty string", MemoryFsSpecific::absoluteKeysOfEmptyMount));
        String[][] invalid = {
            {"memory://data/sub/", "../a.txt"}, {"memory://data/", "memory://other/a.txt"}, {"other:", "memory:///a.txt"},
            {"ftp:", "a.txt"}, {"", "a.txt"},
        };
        for (String[] entry : invalid) {
            tests.add(DynamicTest.dynamicTest("fails to start at the mount " +(entry[0]) + " with the key " + (entry[1]),
                () -> MemoryFsSpecific.failsToStart(entry[0], entry[1])));
        }
        nodes.add(dynamicContainer("mount", tests));
        nodes.add(dynamicContainer("files", Stream.of(
            DynamicTest.dynamicTest("creates the initial entries and their parent directories", MemoryFsSpecific::createsInitialEntries),
            DynamicTest.dynamicTest("rejects a file below another file", MemoryFsSpecific::rejectsFileBelowFile))));
        nodes.add(dynamicContainer("read", Stream.of(
            DynamicTest.dynamicTest("reads the content of the file when the stream is created", MemoryFsSpecific::readsContentOfCreation),
            DynamicTest.dynamicTest("keeps the content apart from the initial data and from the chunks read", MemoryFsSpecific::keepsContentApart))));
        nodes.add(dynamicContainer("write", Stream.of(
            DynamicTest.dynamicTest("rejects with the error of the stream and keeps the previous content", MemoryFsSpecific::rejectsWithStreamError),
            DynamicTest.dynamicTest("keeps each chunk of the body when the producer reuses its memory", MemoryFsSpecific::keepsReusedChunks),
            DynamicTest.dynamicTest("fails when the parent directory is removed while the body is consumed", MemoryFsSpecific::failsWhenParentRemoved))));
        nodes.add(dynamicContainer("stat", Stream.of(
            DynamicTest.dynamicTest("reports the time of the last write of a file, and of the last change of the entries of a directory", MemoryFsSpecific::reportsMtimes))));
        nodes.add(dynamicContainer("copy", Stream.of(
            DynamicTest.dynamicTest("creates the file once for two concurrent copies with `exclusive: true`", MemoryFsSpecific::concurrentExclusiveCopies),
            DynamicTest.dynamicTest("copies between two mounts through their content", MemoryFsSpecific::copiesBetweenMounts))));
        nodes.add(dynamicContainer("location", Stream.of(
            DynamicTest.dynamicTest("keeps the entries of each root apart", MemoryFsSpecific::keepsRootsApart),
            DynamicTest.dynamicTest("names an entry by its decoded path", MemoryFsSpecific::namesByDecodedPath),
            DynamicTest.dynamicTest("rejects a location without a hierarchical path", MemoryFsSpecific::rejectsOpaqueUrl))));
        nodes.add(dynamicContainer("watch", Stream.of(
            DynamicTest.dynamicTest("reports each write to a watched file when it completes", MemoryFsSpecific::watchesFileWrites),
            DynamicTest.dynamicTest("reports a file created or replaced through a rename at a watched location", MemoryFsSpecific::watchesRename),
            DynamicTest.dynamicTest("reports the files below a watched directory, also those moved into it", MemoryFsSpecific::watchesDirectory),
            DynamicTest.dynamicTest("reports the location of a file whose name the URL parser would change", MemoryFsSpecific::watchesEncodedNames),
            DynamicTest.dynamicTest("applies `filter` to the entries below a watched directory and their ancestors", MemoryFsSpecific::watchesWithPredicate),
            DynamicTest.dynamicTest("selects the files by glob patterns", MemoryFsSpecific::watchesWithGlobs),
            DynamicTest.dynamicTest("does not apply `filter` to a watched file", MemoryFsSpecific::doesNotFilterWatchedFile),
            DynamicTest.dynamicTest("reports `ready`, and nothing once disposed", MemoryFsSpecific::reportsReadyUntilDisposed))));
        nodes.add(dynamicContainer("fiber", Stream.of(
            DynamicTest.dynamicTest("fails the fiber with a conflicting mount", MemoryFsSpecific::failsWithConflictingMount))));
        return nodes.stream();
    }

    static void assertText(String expected, Fs fs, String path) {
        assertEquals(expected, fs.file(path).text().join());
    }

    static FsError assertFsError(Object code, java.util.concurrent.CompletableFuture<?> promise) {
        Throwable error = FsConformance.failureOf(promise);
        FsError fsError = assertInstanceOf(FsError.class, error);
        assertEquals(code, fsError.code);
        return fsError;
    }
}
