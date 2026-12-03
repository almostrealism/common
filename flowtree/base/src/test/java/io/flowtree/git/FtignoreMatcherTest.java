/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.flowtree.git;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Tests for {@link FtignoreMatcher}, driven by the shared fixtures in
 * {@code tools/ci/testdata/ftignore-cases.json} so that this matcher and the
 * Python one in {@code tools/ci/ftignore.py} (tested by
 * {@code tools/ci/test_ftignore.py}) cannot drift apart.
 */
public class FtignoreMatcherTest extends TestSuiteBase {

    /**
     * Returns the parsed shared fixture cases, locating the fixtures file by
     * walking up from the working directory so the test runs from any module.
     *
     * @return the fixture case nodes
     * @throws Exception when the fixtures cannot be found or read
     */
    private static JsonNode loadCases() throws Exception {
        File dir = new File(".").getAbsoluteFile();
        while (dir != null) {
            File candidate = new File(dir, "tools/ci/testdata/ftignore-cases.json");
            if (candidate.isFile()) {
                return new ObjectMapper().readTree(candidate).get("cases");
            }
            dir = dir.getParentFile();
        }
        throw new IllegalStateException("tools/ci/testdata/ftignore-cases.json not found");
    }

    /**
     * Returns the marker directory set declared by a fixture case.
     *
     * @param markers the case's {@code markers} array node
     * @return the marker directories as a set
     */
    private static Set<String> markerSet(JsonNode markers) {
        Set<String> set = new HashSet<>();
        for (JsonNode marker : markers) {
            set.add(marker.asText());
        }
        return set;
    }

    /**
     * Checks the pure, filesystem-free form of the rule against every fixture.
     *
     * @throws Exception when the fixtures cannot be read
     */
    @Test(timeout = 10000)
    public void pureFormMatchesFixtures() throws Exception {
        for (JsonNode testCase : loadCases()) {
            String name = testCase.get("name").asText();
            boolean expected = testCase.get("ignored").asBoolean();
            boolean actual = FtignoreMatcher.isIgnored(
                    markerSet(testCase.get("markers")), testCase.get("path").asText());
            Assert.assertEquals("pure form: " + name, expected, actual);
        }
    }

    /**
     * Checks the disk-reading form against every fixture by materialising the
     * case's marker files in a temporary working tree.
     *
     * @throws Exception when the fixtures cannot be read or the tree written
     */
    @Test(timeout = 20000)
    public void diskFormMatchesFixtures() throws Exception {
        for (JsonNode testCase : loadCases()) {
            String name = testCase.get("name").asText();
            boolean expected = testCase.get("ignored").asBoolean();
            Path root = Files.createTempDirectory("ftignore-case");
            try {
                for (JsonNode marker : testCase.get("markers")) {
                    String directory = marker.asText();
                    File markerDir = directory.isEmpty()
                            ? root.toFile() : new File(root.toFile(), directory);
                    Assert.assertTrue(markerDir.mkdirs() || markerDir.isDirectory());
                    Files.writeString(
                            new File(markerDir, FtignoreMatcher.MARKER_FILE_NAME).toPath(), "");
                }
                boolean actual = FtignoreMatcher.isIgnored(
                        root.toFile(), testCase.get("path").asText());
                Assert.assertEquals("disk form: " + name, expected, actual);
            } finally {
                delete(root);
            }
        }
    }

    /**
     * Verifies that {@link FtignoreMatcher#allIgnored(File, java.util.Collection)}
     * requires at least one path and that every path be ignored.
     *
     * @throws Exception when the temporary tree cannot be written
     */
    @Test(timeout = 10000)
    public void allIgnoredRequiresEveryPathIgnoredAndNonEmpty() throws Exception {
        Path root = Files.createTempDirectory("ftignore-all");
        try {
            File marked = new File(root.toFile(), "docs/internals/vendor-promotion-log");
            Assert.assertTrue(marked.mkdirs());
            Files.writeString(new File(marked, FtignoreMatcher.MARKER_FILE_NAME).toPath(), "");

            List<String> allIgnored = Arrays.asList(
                    "docs/internals/vendor-promotion-log/a.md",
                    "docs/internals/vendor-promotion-log/sub/b.md");
            List<String> mixed = Arrays.asList(
                    "docs/internals/vendor-promotion-log/a.md",
                    "engine/ml/src/main/java/Foo.java");

            Assert.assertTrue(FtignoreMatcher.allIgnored(root.toFile(), allIgnored));
            Assert.assertFalse(FtignoreMatcher.allIgnored(root.toFile(), mixed));
            Assert.assertFalse(FtignoreMatcher.allIgnored(root.toFile(), new ArrayList<>()));
        } finally {
            delete(root);
        }
    }

    /**
     * Verifies that {@link FtignoreMatcher#markerDirectories(java.util.Collection)}
     * extracts the parent directory of every {@value FtignoreMatcher#MARKER_FILE_NAME}
     * marker (and the root for a top-level one) and ignores non-marker files.
     */
    @Test(timeout = 10000)
    public void markerDirectoriesExtractsParentDirectories() {
        Set<String> markers = FtignoreMatcher.markerDirectories(Arrays.asList(
                ".ftignore", "docs/log/.ftignore", "src/.ftignore",
                "src/Main.java", "docs/log/entry.md", "weird.ftignore"));
        Assert.assertEquals(new HashSet<>(Arrays.asList("", "docs/log", "src")), markers);
    }

    /**
     * Verifies that {@link FtignoreMatcher#isMarkerFile(String)} matches by
     * basename alone, so a marker change is always a reviewable change.
     */
    @Test(timeout = 10000)
    public void isMarkerFileMatchesBasenameOnly() {
        Assert.assertTrue(FtignoreMatcher.isMarkerFile(".ftignore"));
        Assert.assertTrue(FtignoreMatcher.isMarkerFile("a/b/.ftignore"));
        Assert.assertTrue(FtignoreMatcher.isMarkerFile("a\\b\\.ftignore"));
        Assert.assertFalse(FtignoreMatcher.isMarkerFile("a/b/foo.ftignore"));
        Assert.assertFalse(FtignoreMatcher.isMarkerFile("a/b/c.md"));
        Assert.assertFalse(FtignoreMatcher.isMarkerFile(null));
    }

    /**
     * Verifies the trust-aware {@link FtignoreMatcher#allIgnored(Set, java.util.Collection)}:
     * a marker present only in the change set (not in the trusted marker
     * directories) does not exempt files changed in the same diff, and a marker
     * file is itself never exempt.
     */
    @Test(timeout = 10000)
    public void trustAwareAllIgnoredRejectsNewlyAddedMarkers() {
        Set<String> trusted = new HashSet<>(Arrays.asList("docs/log"));

        Assert.assertFalse(FtignoreMatcher.allIgnored(trusted,
                Arrays.asList("src/.ftignore", "src/Changed.java")));
        Assert.assertFalse(FtignoreMatcher.allIgnored(trusted,
                Arrays.asList("docs/log/.ftignore")));
        Assert.assertTrue(FtignoreMatcher.allIgnored(trusted,
                Arrays.asList("docs/log/entry.md", "docs/log/sub/deeper.md")));
        Assert.assertFalse(FtignoreMatcher.allIgnored(trusted, new ArrayList<>()));
    }

    /**
     * Recursively deletes a temporary directory tree, deepest paths first.
     *
     * @param root the directory to remove
     * @throws IOException when the tree cannot be walked
     */
    private static void delete(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(root)) {
            List<Path> ordered = new ArrayList<>();
            paths.sorted(Comparator.reverseOrder()).forEach(ordered::add);
            for (Path path : ordered) {
                Files.deleteIfExists(path);
            }
        }
    }
}
