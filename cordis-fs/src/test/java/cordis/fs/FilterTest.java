package cordis.fs;

import cordis.fs.Filter.Predicate2;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.TestFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import cordis.fs.Suite;
import static org.junit.jupiter.api.Assertions.*;

/** 移植自 {@code fs/core/tests/filter.spec.ts}。 */
public class FilterTest {
    // `entries` 中被保留的路径，以 `/` 结尾的是目录
    private static List<String> kept(List<String> filter, String... entries) {
        Predicate2 keep = Filter.create(filter);
        List<String> out = new ArrayList<>();
        for (String entry : entries) {
            boolean isDirectory = entry.endsWith("/");
            if (keep.test(isDirectory ? entry.substring(0, entry.length() - 1) : entry, isDirectory)) out.add(entry);
        }
        return out;
    }

    @TestFactory
    Stream<DynamicNode> createFilter() {
        Suite suite = new Suite();
        suite.describe("createFilter", () -> {
            suite.it("returns a predicate as it is", () -> {
                Predicate2 predicate = (path, directory) -> path.equals("a");
                assertSame(predicate, Filter.create(predicate));
            });
            suite.it("selects the entries by glob patterns relative to the watched directory", () -> {
                assertEquals(Arrays.asList("lib/file.txt", "src/index.ts", "src/deep/index.ts", "src/log1.ts", "packages/a/deep/file.js"),
                        kept(Arrays.asList("lib", "src/**/*.ts", "packages/*", "!**/.*", "!src/log[!0-9].ts"), "lib/file.txt", "src/index.ts", "src/deep/index.ts",
                                "src/log1.ts", "packages/a/deep/file.js", "lib/.hidden.txt", "src/index.js", "src/logx.ts", "other.txt"));
            });
            suite.it("keeps a directory that an including pattern may lead below", () -> {
                assertEquals(Arrays.asList("src/", "src/deep/", "packages/", "packages/a/"),
                        kept(Arrays.asList("src/**/*.ts", "packages/*/lib"), "src/", "src/deep/", "packages/", "packages/a/", "other/"));
            });
            suite.it("decides an entry by the last pattern that matches it or one of its ancestors", () -> {
                assertEquals(Arrays.asList("src/index.ts", "src/gen/keep.ts", "src/gen/"),
                        kept(Arrays.asList("src", "!src/gen", "src/gen/keep.ts"), "src/index.ts", "src/gen/keep.ts", "src/gen/other.ts", "src/gen/"));
            });
            suite.it("matches a name that a pattern escapes", () -> {
                assertEquals(Arrays.asList("pkg[one]/", "pkg[one]/file.ts"), kept(Arrays.asList("pkg\\[one\\]/*.ts"), "pkg[one]/", "pkg[one]/file.ts", "pkgo/file.ts"));
            });
            suite.it("normalizes the patterns", () -> {
                assertEquals(Arrays.asList("src/b.ts"), kept(Arrays.asList("./src//a/../*.ts"), "src/b.ts", "src/a/b.ts"));
            });
            suite.it("keeps every entry with `.`", () -> {
                assertEquals(Arrays.asList("a.txt", "dir/", "dir/b.txt"), kept(Arrays.asList(".", "!**/.*"), "a.txt", "dir/", "dir/b.txt", ".hidden"));
            });
            suite.it("keeps no entry without patterns", () -> {
                assertEquals(Arrays.asList(), kept(Arrays.asList(), "a.txt", "dir/"));
            });
            suite.it("rejects an entry leading outside the watched directory", () -> {
                for (String entry : new String[] { "../outside", "!../outside", "a/../../outside", "/absolute" }) {
                    assertThrows(Versions.TypeError.class, () -> Filter.create(Arrays.asList(entry)), entry);
                }
            });
        });
        return suite.toDynamic();
    }
}
