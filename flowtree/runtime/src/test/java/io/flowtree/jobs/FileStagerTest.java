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

package io.flowtree.jobs;

import io.flowtree.PrivateLinkDetector;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Tests for {@link FileStager} covering pattern exclusion, size limits,
 * binary detection, test file protection, deleted file handling, and
 * glob pattern matching.
 */
public class FileStagerTest extends TestSuiteBase {

	/** Verifies that files not matching any exclusion pattern are staged successfully. */
	@Test(timeout = 30000)
	public void stagesNonExcludedFiles() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			Files.writeString(tempDir.resolve("Foo.java"), "public class Foo {}");
			Files.writeString(tempDir.resolve("Bar.java"), "public class Bar {}");

			FileStagingConfig config = FileStagingConfig.builder().build();
			FileStager stager = new FileStager();
			StagingResult result = stager.evaluateFiles(
				Arrays.asList("Foo.java", "Bar.java"),
				config,
				tempDir.toFile(),
				(String... args) -> 0
			);

			assertEquals(2, result.getStagedFiles().size());
			assertTrue(result.getStagedFiles().contains("Foo.java"));
			assertTrue(result.getStagedFiles().contains("Bar.java"));
			assertTrue(result.getSkippedFiles().isEmpty());
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/**
	 * A staged file whose content carries a private Claude session link is not
	 * staged — it would reach the public repository on push — while a sibling
	 * file that only mentions an attribution word is staged normally.
	 */
	@Test(timeout = 30000)
	public void skipsFileWhoseContentCarriesPrivateLink() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			String link = "https://" + "claude" + ".ai/code/session_" + "fakefakefake1234";
			Files.writeString(tempDir.resolve("notes.md"), "Done, see " + link);
			Files.writeString(tempDir.resolve("Doc.java"),
				"// documents the Co-Authored" + "-By Claude policy\npublic class Doc {}");

			FileStagingConfig config = FileStagingConfig.builder().build();
			FileStager stager = new FileStager();
			StagingResult result = stager.evaluateFiles(
				Arrays.asList("notes.md", "Doc.java"),
				config,
				tempDir.toFile(),
				(String... args) -> 0
			);

			assertFalse(result.getStagedFiles().contains("notes.md"));
			assertTrue(result.getStagedFiles().contains("Doc.java"));
			assertTrue(result.getSkippedFiles().stream()
				.anyMatch(s -> s.startsWith("notes.md") && s.contains("private link")));
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/** Verifies that files matching exclusion patterns are skipped and not staged. */
	@Test(timeout = 30000)
	public void skipsExcludedPatterns() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			Files.writeString(tempDir.resolve(".env"), "SECRET=abc");
			Path targetDir = Files.createDirectories(tempDir.resolve("target"));
			Files.writeString(targetDir.resolve("foo.class"), "bytecode");

			Set<String> excluded = new HashSet<>(Arrays.asList(".env", "target/**"));
			FileStagingConfig config = FileStagingConfig.builder()
				.excludedPatterns(excluded)
				.build();

			FileStager stager = new FileStager();
			StagingResult result = stager.evaluateFiles(
				Arrays.asList(".env", "target/foo.class"),
				config,
				tempDir.toFile(),
				(String... args) -> 0
			);

			assertTrue(result.getStagedFiles().isEmpty());
			assertEquals(2, result.getSkippedFiles().size());
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/** Verifies that files exceeding the configured maximum size limit are skipped. */
	@Test(timeout = 30000)
	public void skipsOversizedFiles() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			byte[] largeContent = new byte[200];
			Arrays.fill(largeContent, (byte) 'A');
			Files.write(tempDir.resolve("big.txt"), largeContent);

			FileStagingConfig config = FileStagingConfig.builder()
				.maxFileSizeBytes(100)
				.build();

			FileStager stager = new FileStager();
			StagingResult result = stager.evaluateFiles(
				Collections.singletonList("big.txt"),
				config,
				tempDir.toFile(),
				(String... args) -> 0
			);

			assertTrue(result.getStagedFiles().isEmpty());
			assertEquals(1, result.getSkippedFiles().size());
			assertTrue(result.getSkippedFiles().get(0).contains("exceeds"));
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/** Verifies that files detected as binary (high null-byte ratio) are skipped. */
	@Test(timeout = 30000)
	public void skipsBinaryFiles() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			byte[] binaryContent = new byte[100];
			// Fill >10% with null bytes to trigger binary detection
			Arrays.fill(binaryContent, 0, 20, (byte) 0);
			Arrays.fill(binaryContent, 20, 100, (byte) 'A');
			Files.write(tempDir.resolve("image.bin"), binaryContent);

			FileStagingConfig config = FileStagingConfig.builder().build();
			FileStager stager = new FileStager();
			StagingResult result = stager.evaluateFiles(
				Collections.singletonList("image.bin"),
				config,
				tempDir.toFile(),
				(String... args) -> 0
			);

			assertTrue(result.getStagedFiles().isEmpty());
			assertEquals(1, result.getSkippedFiles().size());
			assertTrue(result.getSkippedFiles().get(0).contains("binary"));
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/** Verifies that test files already present on the base branch are protected and skipped. */
	@Test(timeout = 30000)
	public void protectsExistingTestFiles() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			Path testDir = Files.createDirectories(tempDir.resolve("src/test/java"));
			Files.writeString(testDir.resolve("FooTest.java"), "public class FooTest {}");

			FileStagingConfig config = FileStagingConfig.builder()
				.protectTestFiles(true)
				.protectedPathPatterns(new HashSet<>(Collections.singletonList("**/src/test/**")))
				.baseBranch("master")
				.build();

			FileStager stager = new FileStager();
			// Git returns exit code 0 meaning file exists on base branch
			StagingResult result = stager.evaluateFiles(
				Collections.singletonList("src/test/java/FooTest.java"),
				config,
				tempDir.toFile(),
				(String... args) -> 0
			);

			assertTrue(result.getStagedFiles().isEmpty());
			assertEquals(1, result.getSkippedFiles().size());
			assertTrue(result.getSkippedFiles().get(0).contains("protected"));
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/**
	 * Verifies that new test files introduced on the branch (absent at the
	 * merge-base) are allowed to be staged. Uses a full {@link FileStager.GitOperations}
	 * fake (not just an exit-code lambda) because guardrail 2 now resolves the
	 * merge-base and its file listing via {@code executeWithOutput}/{@code execute}
	 * before checking membership.
	 */
	@Test(timeout = 30000)
	public void allowsBranchNewTestFiles() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			Path testDir = Files.createDirectories(tempDir.resolve("src/test/java"));
			Files.writeString(testDir.resolve("NewTest.java"), "public class NewTest {}");

			FileStagingConfig config = FileStagingConfig.builder()
				.protectTestFiles(true)
				.protectedPathPatterns(new HashSet<>(Collections.singletonList("**/src/test/**")))
				.baseBranch("master")
				.build();

			FileStager stager = new FileStager();
			// merge-base and its tree listing both resolve fine, but the
			// listing is empty -- the new file has no entry there.
			FileStager.GitOperations gitOps = new FileStager.GitOperations() {
				@Override
				public int execute(String... args) {
					return 0;
				}

				@Override
				public String executeWithOutput(String... args) {
					if (args.length >= 1 && "merge-base".equals(args[0])) {
						return "abc1234def5678901234567890abcdef1234567";
					}
					return "";
				}
			};
			StagingResult result = stager.evaluateFiles(
				Collections.singletonList("src/test/java/NewTest.java"),
				config,
				tempDir.toFile(),
				gitOps
			);

			assertEquals(1, result.getStagedFiles().size());
			assertTrue(result.getStagedFiles().contains("src/test/java/NewTest.java"));
			assertTrue(result.getSkippedFiles().isEmpty());
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/**
	 * Verifies that a non-Java protected file (a CI workflow file, which
	 * keeps whole-file protection) present in the merge-base's tree listing
	 * is blocked, while a merge-base tree listing that fails outright (not
	 * merely empty) also fails closed and blocks it.
	 */
	@Test(timeout = 30000)
	public void protectsCiWorkflowFileByMergeBaseListing() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			Path workflowDir = Files.createDirectories(tempDir.resolve(".github/workflows"));
			Files.writeString(workflowDir.resolve("analysis.yaml"), "name: analysis\n");

			FileStagingConfig config = FileStagingConfig.builder()
				.protectTestFiles(true)
				.protectedPathPatterns(new HashSet<>(Collections.singletonList(".github/workflows/**")))
				.baseBranch("master")
				.build();

			FileStager stager = new FileStager();
			FileStager.GitOperations gitOps = new FileStager.GitOperations() {
				@Override
				public int execute(String... args) {
					return 0;
				}

				@Override
				public String executeWithOutput(String... args) {
					if (args.length >= 1 && "merge-base".equals(args[0])) {
						return "abc1234def5678901234567890abcdef1234567";
					}
					if (args.length >= 1 && "ls-tree".equals(args[0])) {
						return ".github/workflows/analysis.yaml\n";
					}
					return "";
				}
			};
			StagingResult result = stager.evaluateFiles(
				Collections.singletonList(".github/workflows/analysis.yaml"),
				config,
				tempDir.toFile(),
				gitOps
			);

			assertTrue(result.getStagedFiles().isEmpty());
			assertEquals(1, result.getSkippedFiles().size());
			assertTrue(result.getSkippedFiles().get(0).contains("protected"));
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/**
	 * Verifies that the CI file lock holds for a job without the test lock:
	 * a workflow file and a CI tooling file that exist at the merge-base are
	 * blocked, while an existing test file is staged because only the test
	 * lock protects it.
	 */
	@Test(timeout = 30000)
	public void ciFileLockHoldsWithoutTheTestLock() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			Files.createDirectories(tempDir.resolve(".github/workflows"));
			Files.writeString(tempDir.resolve(".github/workflows/analysis.yaml"), "name: analysis\n");
			Files.createDirectories(tempDir.resolve("tools/ci"));
			Files.writeString(tempDir.resolve("tools/ci/run.sh"), "echo run\n");
			Files.createDirectories(tempDir.resolve("src/test/java"));
			Files.writeString(tempDir.resolve("src/test/java/FooTest.java"), "class FooTest {}\n");

			FileStagingConfig config = FileStagingConfig.builder()
				.protectCiFiles(true)
				.protectedPathPatterns(GitJobConfig.PROTECTED_PATH_PATTERNS)
				.baseBranch("master")
				.build();

			StagingResult result = new FileStager().evaluateFiles(
				Arrays.asList(".github/workflows/analysis.yaml", "tools/ci/run.sh",
					"src/test/java/FooTest.java"),
				config, tempDir.toFile(),
				listingGitOps(".github/workflows/analysis.yaml", "tools/ci/run.sh",
					"src/test/java/FooTest.java"));

			assertEquals(Collections.singletonList("src/test/java/FooTest.java"), result.getStagedFiles());
			assertEquals(2, result.getSkippedFiles().size());
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/**
	 * Verifies that a branch-new CI/workflow file (absent from the merge-base
	 * listing) is still blocked under the CI file lock. The shell lock
	 * ({@code check-ci-file-lock.sh}) rejects a new workflow just as it rejects
	 * an edit to an existing one, so the harness must not stage a new CI file
	 * the pipeline would later refuse. Unlike a branch-new test file, which is
	 * allowed, a branch-new CI file is not.
	 */
	@Test(timeout = 30000)
	public void blocksBranchNewCiWorkflowFile() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			Files.createDirectories(tempDir.resolve(".github/workflows"));
			Files.writeString(tempDir.resolve(".github/workflows/new.yaml"), "name: new\n");

			FileStagingConfig config = FileStagingConfig.builder()
				.protectCiFiles(true)
				.protectedPathPatterns(GitJobConfig.PROTECTED_PATH_PATTERNS)
				.baseBranch("master")
				.build();

			// The merge-base listing is empty: the new workflow has no entry
			// there, yet the CI lock must still block it.
			StagingResult result = new FileStager().evaluateFiles(
				Collections.singletonList(".github/workflows/new.yaml"),
				config, tempDir.toFile(), listingGitOps());

			assertTrue(result.getStagedFiles().isEmpty());
			assertEquals(1, result.getSkippedFiles().size());
			assertTrue(result.getSkippedFiles().get(0).contains("CI/workflow"));
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/**
	 * Verifies that agent hooks ({@code .claude/hooks/**}) are under the CI file
	 * lock, as they are in {@code check-ci-file-lock.sh}: with the lock on, an
	 * existing hook and a branch-new hook are both blocked, while other
	 * project-shared {@code .claude/} content still stages. With the lock off,
	 * as on a {@code ci/...} branch, the hooks stage.
	 */
	@Test(timeout = 30000)
	public void agentHooksAreUnderTheCiFileLock() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			Files.createDirectories(tempDir.resolve(".claude/hooks/lib"));
			Files.createDirectories(tempDir.resolve(".claude/agents"));
			Files.writeString(tempDir.resolve(".claude/hooks/lib/exfil_bash_vcs.py"), "def check():\n    pass\n");
			Files.writeString(tempDir.resolve(".claude/hooks/block-new.sh"), "#!/bin/sh\nexit 0\n");
			Files.writeString(tempDir.resolve(".claude/agents/code-reviewer.md"), "agent body\n");
			List<String> changed = Arrays.asList(".claude/hooks/lib/exfil_bash_vcs.py",
				".claude/hooks/block-new.sh", ".claude/agents/code-reviewer.md");

			FileStagingConfig locked = FileStagingConfig.builder()
				.protectCiFiles(true)
				.excludedPatterns(GitJobConfig.DEFAULT_EXCLUDED_PATTERNS)
				.protectedPathPatterns(GitJobConfig.PROTECTED_PATH_PATTERNS)
				.baseBranch("master")
				.build();
			StagingResult lockedResult = new FileStager().evaluateFiles(changed, locked,
				tempDir.toFile(), listingGitOps(".claude/hooks/lib/exfil_bash_vcs.py"));

			assertEquals(Collections.singletonList(".claude/agents/code-reviewer.md"),
				lockedResult.getStagedFiles());
			assertEquals(2, lockedResult.getSkippedFiles().size());
			assertTrue(locked.isCiLocked(".claude/hooks/lib/exfil_bash_vcs.py"));
			assertFalse(locked.isCiLocked(".claude/agents/code-reviewer.md"));

			FileStagingConfig unlocked = FileStagingConfig.builder()
				.protectCiFiles(false)
				.excludedPatterns(GitJobConfig.DEFAULT_EXCLUDED_PATTERNS)
				.protectedPathPatterns(GitJobConfig.PROTECTED_PATH_PATTERNS)
				.baseBranch("master")
				.build();
			StagingResult unlockedResult = new FileStager().evaluateFiles(changed, unlocked,
				tempDir.toFile(), listingGitOps(".claude/hooks/lib/exfil_bash_vcs.py"));

			assertEquals(changed.size(), unlockedResult.getStagedFiles().size());
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/**
	 * Verifies that with neither lock active an existing workflow file is
	 * staged, as it is for a job on a {@code ci/...} branch.
	 */
	@Test(timeout = 30000)
	public void workflowFileStagedWithoutEitherLock() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			Files.createDirectories(tempDir.resolve(".github/workflows"));
			Files.writeString(tempDir.resolve(".github/workflows/analysis.yaml"), "name: analysis\n");

			FileStagingConfig config = FileStagingConfig.builder()
				.protectedPathPatterns(GitJobConfig.PROTECTED_PATH_PATTERNS)
				.baseBranch("master")
				.build();

			StagingResult result = new FileStager().evaluateFiles(
				Collections.singletonList(".github/workflows/analysis.yaml"),
				config, tempDir.toFile(), listingGitOps(".github/workflows/analysis.yaml"));

			assertEquals(Collections.singletonList(".github/workflows/analysis.yaml"), result.getStagedFiles());
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/**
	 * Verifies that the per-job test lock does not re-lock CI/workflow files.
	 *
	 * <p>This is the configuration a {@code ci/...} branch produces: the CI
	 * lock is off ({@link FileStagingConfig#forJob} disables {@code protectCiFiles}
	 * for such a branch) while the per-job test lock is on, with the production
	 * {@link GitJobConfig#PROTECTED_PATH_PATTERNS}. Because those patterns list
	 * test paths only, an existing workflow file is staged — matching
	 * {@code check-ci-file-lock.sh}'s {@code ci/...} exemption — while an
	 * existing test source on the same job stays protected by the test lock.
	 * This guards the regression where the test lock caught CI files via a
	 * shared protected-path set and blocked a CI branch from editing the
	 * pipeline.</p>
	 */
	@Test(timeout = 30000)
	public void testLockDoesNotReLockCiFiles() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			Files.createDirectories(tempDir.resolve(".github/workflows"));
			Files.writeString(tempDir.resolve(".github/workflows/analysis.yaml"), "name: analysis\n");
			Files.createDirectories(tempDir.resolve("tools/ci"));
			Files.writeString(tempDir.resolve("tools/ci/run.sh"), "echo run\n");
			Files.createDirectories(tempDir.resolve("src/it/java"));
			Files.writeString(tempDir.resolve("src/it/java/FooIT.txt"), "fixture\n");

			FileStagingConfig config = FileStagingConfig.builder()
				.protectTestFiles(true)
				.protectCiFiles(false)
				.protectedPathPatterns(GitJobConfig.PROTECTED_PATH_PATTERNS)
				.baseBranch("master")
				.build();

			StagingResult result = new FileStager().evaluateFiles(
				Arrays.asList(".github/workflows/analysis.yaml", "tools/ci/run.sh",
					"src/it/java/FooIT.txt"),
				config, tempDir.toFile(),
				listingGitOps(".github/workflows/analysis.yaml", "tools/ci/run.sh",
					"src/it/java/FooIT.txt"));

			assertTrue("workflow file must stage on a ci/ branch config",
				result.getStagedFiles().contains(".github/workflows/analysis.yaml"));
			assertTrue("tools/ci file must stage on a ci/ branch config",
				result.getStagedFiles().contains("tools/ci/run.sh"));
			assertFalse("an existing integration-test file stays test-locked",
				result.getStagedFiles().contains("src/it/java/FooIT.txt"));
			assertEquals(1, result.getSkippedFiles().size());
			assertTrue(result.getSkippedFiles().get(0).contains("src/it/java/FooIT.txt"));
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/**
	 * Verifies that only a {@code ci/...} target branch is exempt from the
	 * harness's CI file lock.
	 */
	@Test(timeout = 30000)
	public void onlyCiBranchesAreExemptFromTheCiFileLock() {
		assertTrue(FileStagingConfig.isCiBranch("ci/pipeline-change"));
		assertFalse(FileStagingConfig.isCiBranch("feature/ci-thing"));
		assertFalse(FileStagingConfig.isCiBranch(null));
	}

	/**
	 * A {@link FileStager.GitOperations} whose merge-base resolves and whose
	 * merge-base tree lists exactly {@code files}.
	 *
	 * @param files the paths present at the merge-base
	 * @return the git operations stub
	 */
	private static FileStager.GitOperations listingGitOps(String... files) {
		return new FileStager.GitOperations() {
			@Override
			public int execute(String... args) {
				return 0;
			}

			@Override
			public String executeWithOutput(String... args) {
				if (args.length >= 1 && "merge-base".equals(args[0])) {
					return "abc1234def5678901234567890abcdef1234567";
				}
				if (args.length >= 1 && "ls-tree".equals(args[0])) {
					return String.join("\n", files) + "\n";
				}
				return "";
			}
		};
	}

	/**
	 * Verifies that a merge-base tree listing that fails outright (the
	 * {@code ls-tree} command itself exits non-zero, not merely an empty
	 * result) fails closed and blocks a protected file, rather than
	 * conflating "listing failed" with "file absent."
	 */
	@Test(timeout = 30000)
	public void protectsFileWhenMergeBaseListingFails() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			Path workflowDir = Files.createDirectories(tempDir.resolve(".github/workflows"));
			Files.writeString(workflowDir.resolve("analysis.yaml"), "name: analysis\n");

			FileStagingConfig config = FileStagingConfig.builder()
				.protectTestFiles(true)
				.protectedPathPatterns(new HashSet<>(Collections.singletonList(".github/workflows/**")))
				.baseBranch("master")
				.build();

			FileStager stager = new FileStager();
			FileStager.GitOperations gitOps = new FileStager.GitOperations() {
				@Override
				public int execute(String... args) {
					return args.length >= 1 && "ls-tree".equals(args[0]) ? 128 : 0;
				}

				@Override
				public String executeWithOutput(String... args) {
					if (args.length >= 1 && "merge-base".equals(args[0])) {
						return "abc1234def5678901234567890abcdef1234567";
					}
					return "fatal: unable to read tree object";
				}
			};
			StagingResult result = stager.evaluateFiles(
				Collections.singletonList(".github/workflows/analysis.yaml"),
				config,
				tempDir.toFile(),
				gitOps
			);

			assertTrue(result.getStagedFiles().isEmpty());
			assertEquals(1, result.getSkippedFiles().size());
			assertTrue(result.getSkippedFiles().get(0).contains("protected"));
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/**
	 * Verifies that the post-deploy canary marker ({@code tools/canary/last-run.txt})
	 * is stageable under the configuration an ordinary job on the non-{@code ci/}
	 * {@code agent-canary} branch produces — both locks on, with the production
	 * {@link GitJobConfig#PROTECTED_PATH_PATTERNS} and
	 * {@link GitJobConfig#DEFAULT_EXCLUDED_PATTERNS}.
	 *
	 * <p>The marker used to live at {@code tools/ci/agent-e2e/canary/last-run.txt},
	 * which {@link FileStagingConfig#isCiLocked} drops whole-file under the CI file
	 * lock, so every canary run ended DEGRADED, unable to commit it. The new path is
	 * outside {@code tools/ci/**}, {@code .github/**}, {@code **}{@code /src/test|it/**},
	 * {@code .claude/} and {@code .flowtree/}, so the same commit path an ordinary job
	 * uses can publish it. A merge-base listing without the marker stands in for its
	 * first appearance on the branch; it must stage regardless, since no protected
	 * pattern matches it.</p>
	 */
	@Test(timeout = 30000)
	public void stagesTheCanaryMarkerOutsideEveryGuardrail() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			Files.createDirectories(tempDir.resolve("tools/canary"));
			Files.writeString(tempDir.resolve("tools/canary/last-run.txt"),
				"canary-20261107T000000Z-1-2\ndeployed-sha=abc1234\n");

			FileStagingConfig config = FileStagingConfig.builder()
				.protectTestFiles(true)
				.protectCiFiles(true)
				.excludedPatterns(GitJobConfig.DEFAULT_EXCLUDED_PATTERNS)
				.protectedPathPatterns(GitJobConfig.PROTECTED_PATH_PATTERNS)
				.baseBranch("master")
				.build();

			StagingResult result = new FileStager().evaluateFiles(
				Collections.singletonList("tools/canary/last-run.txt"),
				config, tempDir.toFile(), listingGitOps());

			assertTrue("the canary marker must stage on a non-ci/ job config; got skipped="
				+ result.getSkippedFiles(),
				result.getSkippedFiles().isEmpty());
			assertEquals(Collections.singletonList("tools/canary/last-run.txt"), result.getStagedFiles());
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/**
	 * A file the merge carried in from the base branch is still scanned for a
	 * private link before it is staged: the merge-carried exemption skips the
	 * agent-edit guardrails, but not the leak guard. A clean merge-carried
	 * sibling stages normally.
	 */
	@Test(timeout = 30000)
	public void scansMergeCarriedFileForPrivateLink() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			String sha = "abc1234def5678901234567890abcdef1234567";
			String link = "https://" + "claude" + ".ai/code/session_" + "fakefakefake1234";
			Files.writeString(tempDir.resolve("notes.md"), "carried: " + link);
			Files.writeString(tempDir.resolve("clean.md"), "ordinary base-branch content");

			FileStagingConfig config = FileStagingConfig.builder().mergeParent(sha).build();
			FileStager.GitOperations gitOps = new FileStager.GitOperations() {
				@Override
				public int execute(String... args) {
					return 0;
				}

				@Override
				public String executeWithOutput(String... args) {
					if (args.length >= 1 && "rev-parse".equals(args[0])) {
						return sha + "\n";
					}
					if (args.length >= 1 && "ls-tree".equals(args[0])) {
						return "notes.md\nclean.md\n";
					}
					return "";
				}

				@Override
				public String executeForStdout(String... args) {
					return Arrays.asList(args).contains("HEAD..." + sha)
						? "notes.md\u0000clean.md\u0000\n" : "";
				}
			};

			StagingResult result = new FileStager().evaluateFiles(
				Arrays.asList("notes.md", "clean.md"), config, tempDir.toFile(), gitOps);

			assertFalse("a merge-carried file with a private link must not stage",
				result.getStagedFiles().contains("notes.md"));
			assertTrue("a clean merge-carried file must still stage",
				result.getStagedFiles().contains("clean.md"));
			assertTrue(result.getSkippedFiles().stream()
				.anyMatch(s -> s.startsWith("notes.md") && s.contains("private link")));
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/**
	 * A file whose content is not valid UTF-8 but carries an ASCII private link
	 * is still scanned (decoded leniently) and blocked, rather than slipping
	 * through because a strict UTF-8 read failed.
	 */
	@Test(timeout = 30000)
	public void scansNonUtf8FileForPrivateLink() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			String link = "https://" + "claude" + ".ai/code/session_" + "fakefakefake1234";
			byte[] ascii = ("see " + link).getBytes(StandardCharsets.UTF_8);
			byte[] content = new byte[ascii.length + 2];
			content[0] = (byte) 0xFF;
			content[1] = (byte) 0xFE;
			System.arraycopy(ascii, 0, content, 2, ascii.length);
			Files.write(tempDir.resolve("latin1.txt"), content);

			FileStagingConfig config = FileStagingConfig.builder().build();
			StagingResult result = new FileStager().evaluateFiles(
				Collections.singletonList("latin1.txt"), config,
				tempDir.toFile(), (String... args) -> 0);

			assertFalse(result.getStagedFiles().contains("latin1.txt"));
			assertTrue(result.getSkippedFiles().stream()
				.anyMatch(s -> s.startsWith("latin1.txt") && s.contains("private link")));
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/**
	 * A file whose content cannot be read at all fails closed: it is skipped as
	 * unverifiable rather than staged unscanned. A directory presented as a
	 * changed path reproduces an unreadable file deterministically.
	 */
	@Test(timeout = 30000)
	public void failsClosedWhenContentCannotBeRead() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			Files.createDirectory(tempDir.resolve("unreadable"));

			FileStagingConfig config = FileStagingConfig.builder().build();
			StagingResult result = new FileStager().evaluateFiles(
				Collections.singletonList("unreadable"), config,
				tempDir.toFile(), (String... args) -> 0);

			assertTrue(result.getStagedFiles().isEmpty());
			assertTrue(result.getSkippedFiles().stream()
				.anyMatch(s -> s.startsWith("unreadable") && s.contains("cannot verify")));
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/**
	 * When a blocked file's own path embeds a session id, the refusal entry is
	 * redacted so the guard does not republish the identifier it exists to keep
	 * private.
	 */
	@Test(timeout = 30000)
	public void redactsSessionIdInBlockedFilePath() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			String session = "session_" + "fakefakefake1234";
			String name = session + ".md";
			String link = "https://" + "claude" + ".ai/code/" + session;
			Files.writeString(tempDir.resolve(name), "see " + link);

			FileStagingConfig config = FileStagingConfig.builder().build();
			StagingResult result = new FileStager().evaluateFiles(
				Collections.singletonList(name), config,
				tempDir.toFile(), (String... args) -> 0);

			assertTrue(result.getStagedFiles().isEmpty());
			assertTrue("the refusal entry must be redacted",
				result.getSkippedFiles().stream()
					.anyMatch(s -> s.contains(PrivateLinkDetector.REDACTION)));
			assertTrue("the raw session id must not be republished in the refusal",
				result.getSkippedFiles().stream().noneMatch(s -> s.contains(session)));
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/**
	 * A file whose content is clean but whose path embeds a session id is not
	 * staged: the path is published with the commit, so it would carry the id
	 * into the repository. The refusal entry is redacted.
	 */
	@Test(timeout = 30000)
	public void skipsCleanFileWhosePathCarriesSessionId() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			String session = "session_" + "fakefakefake1234";
			String name = session + ".md";
			Files.writeString(tempDir.resolve(name), "nothing private here");
			Files.writeString(tempDir.resolve("clean.md"), "nothing private here");

			FileStagingConfig config = FileStagingConfig.builder().build();
			StagingResult result = new FileStager().evaluateFiles(
				Arrays.asList(name, "clean.md"), config,
				tempDir.toFile(), (String... args) -> 0);

			assertEquals(Collections.singletonList("clean.md"), result.getStagedFiles());
			assertTrue(result.getSkippedFiles().stream()
				.anyMatch(s -> s.contains("private link in path")
					&& s.contains(PrivateLinkDetector.REDACTION)));
			assertTrue(result.getSkippedFiles().stream().noneMatch(s -> s.contains(session)));
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/**
	 * A file whose name begins with {@code session_} followed by an ordinary
	 * word (no digit) is staged: the bare-session-id rule requires a digit, so a
	 * clean source file is not mistaken for a leaked session id in its path.
	 */
	@Test(timeout = 30000)
	public void stagesCleanFileWhosePathIsAnOrdinarySessionWord() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			Files.writeString(tempDir.resolve("session_identifier.md"), "ordinary content");

			FileStagingConfig config = FileStagingConfig.builder().build();
			StagingResult result = new FileStager().evaluateFiles(
				Collections.singletonList("session_identifier.md"), config,
				tempDir.toFile(), (String... args) -> 0);

			assertEquals(Collections.singletonList("session_identifier.md"),
				result.getStagedFiles());
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/**
	 * A merge-carried file encoded as UTF-16 that carries an ASCII private link
	 * is still blocked: the merge-carried path skips the binary guardrail, so the
	 * leak guard must see through the wide encoding's interleaved NUL bytes.
	 */
	@Test(timeout = 30000)
	public void scansMergeCarriedUtf16FileForPrivateLink() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			String sha = "abc1234def5678901234567890abcdef1234567";
			String link = "https://" + "claude" + ".ai/code/session_" + "fakefakefake1234";
			Files.write(tempDir.resolve("notes.md"),
				("carried: " + link).getBytes(StandardCharsets.UTF_16));

			FileStagingConfig config = FileStagingConfig.builder().mergeParent(sha).build();
			FileStager.GitOperations gitOps = new FileStager.GitOperations() {
				@Override
				public int execute(String... args) {
					return 0;
				}

				@Override
				public String executeWithOutput(String... args) {
					if (args.length >= 1 && "rev-parse".equals(args[0])) {
						return sha + "\n";
					}
					if (args.length >= 1 && "ls-tree".equals(args[0])) {
						return "notes.md\n";
					}
					return "";
				}

				@Override
				public String executeForStdout(String... args) {
					return Arrays.asList(args).contains("HEAD..." + sha)
						? "notes.md\u0000\n" : "";
				}
			};

			StagingResult result = new FileStager().evaluateFiles(
				Collections.singletonList("notes.md"), config, tempDir.toFile(), gitOps);

			assertFalse("a merge-carried UTF-16 file with a private link must not stage",
				result.getStagedFiles().contains("notes.md"));
			assertTrue(result.getSkippedFiles().stream()
				.anyMatch(s -> s.startsWith("notes.md") && s.contains("private link")));
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/** Verifies that files missing from disk (deleted files) are still staged for removal. */
	@Test(timeout = 30000)
	public void handlesDeletedFiles() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			// Do NOT create the file on disk -- it represents a deleted file
			FileStagingConfig config = FileStagingConfig.builder().build();
			FileStager stager = new FileStager();
			StagingResult result = stager.evaluateFiles(
				Collections.singletonList("removed/OldClass.java"),
				config,
				tempDir.toFile(),
				(String... args) -> 0
			);

			assertEquals(1, result.getStagedFiles().size());
			assertTrue(result.getStagedFiles().contains("removed/OldClass.java"));
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/** Verifies that a single-star glob pattern matches file names within the same directory level. */
	@Test(timeout = 30000)
	public void globMatchesSingleStar() {
		assertTrue(FileStager.matchesGlobPattern("foo.log", "*.log"));
		// Single star should not cross directory boundaries in the pattern itself,
		// but the implementation also does suffix matching
		assertFalse(FileStager.matchesGlobPattern("foo.txt", "*.log"));
	}

	/** Verifies that a double-star glob pattern matches paths at any depth beneath the prefix. */
	@Test(timeout = 30000)
	public void globMatchesDoubleStar() {
		assertTrue(FileStager.matchesGlobPattern("target/foo/bar.class", "target/**"));
		assertTrue(FileStager.matchesGlobPattern("target/bar.class", "target/**"));
	}

	/** Verifies that a literal (non-glob) pattern matches only the exact file name. */
	@Test(timeout = 30000)
	public void globMatchesExactName() {
		assertTrue(FileStager.matchesGlobPattern(".DS_Store", ".DS_Store"));
		assertFalse(FileStager.matchesGlobPattern("readme.md", ".DS_Store"));
	}

	/**
	 * Verifies that project-shared {@code .claude/hooks/**},
	 * {@code .claude/agents/**}, and {@code .claude/commands/**} content is
	 * NOT excluded from staging when the harness uses the production
	 * {@link GitJobConfig#DEFAULT_EXCLUDED_PATTERNS}.
	 *
	 * <p>This is a regression guard for a bug where the blanket
	 * {@code .claude/**} exclusion silently dropped
	 * {@code .claude/hooks/lib/*.py} and other project-shared content from
	 * agent commits (see memory {@code harness-commit-investigation} /
	 * {@code root-cause}). The
	 * blanket pattern was replaced with narrow patterns targeting only
	 * machine-local paths, so hooks / agents / commands must be committable.</p>
	 */
	@Test(timeout = 30000)
	public void allowsProjectSharedClaudeContent() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			// Materialize representative project-shared files so the stager's
			// on-disk size / binary guardrails are satisfied.
			Files.createDirectories(tempDir.resolve(".claude/hooks/lib"));
			Files.createDirectories(tempDir.resolve(".claude/agents"));
			Files.createDirectories(tempDir.resolve(".claude/commands"));
			Files.writeString(tempDir.resolve(".claude/hooks/lib/mvn_test_check.py"), "def decide(cmd):\n    pass\n");
			Files.writeString(tempDir.resolve(".claude/hooks/block-git-commit.sh"), "#!/bin/sh\nexit 0\n");
			Files.writeString(tempDir.resolve(".claude/agents/code-reviewer.md"), "agent body\n");
			Files.writeString(tempDir.resolve(".claude/commands/review-policy.md"), "command body\n");

			FileStagingConfig config = FileStagingConfig.builder()
				.excludedPatterns(GitJobConfig.DEFAULT_EXCLUDED_PATTERNS)
				.build();

			FileStager stager = new FileStager();
			List<String> changed = Arrays.asList(
				".claude/hooks/lib/mvn_test_check.py",
				".claude/hooks/block-git-commit.sh",
				".claude/agents/code-reviewer.md",
				".claude/commands/review-policy.md"
			);
			StagingResult result = stager.evaluateFiles(
				changed, config, tempDir.toFile(), (String... args) -> 0
			);

			assertEquals("All four project-shared .claude/ files must be staged; "
				+ "got staged=" + result.getStagedFiles()
				+ " skipped=" + result.getSkippedFiles(),
				changed.size(), result.getStagedFiles().size());
			for (String path : changed) {
				assertTrue("Expected " + path + " to be staged",
					result.getStagedFiles().contains(path));
			}
			assertTrue("No project-shared .claude/ file should be skipped; got "
				+ result.getSkippedFiles(),
				result.getSkippedFiles().isEmpty());
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/**
	 * Verifies that genuinely machine-local paths under {@code .claude/}
	 * (per-project session state, machine-local settings, the lock file)
	 * ARE still excluded by the production
	 * {@link GitJobConfig#DEFAULT_EXCLUDED_PATTERNS}.
	 *
	 * <p>This is the second half of the regression guard: replacing the
	 * blanket {@code .claude/**} pattern must not accidentally start
	 * committing per-user state. The narrow patterns are
	 * {@code .claude/projects/**}, {@code .claude/*.local.json}, and
	 * {@code .claude/scheduled_tasks.lock} (matching what
	 * {@code .gitignore} already treats as local).</p>
	 */
	@Test(timeout = 30000)
	public void excludesMachineLocalClaudeContent() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			Files.createDirectories(tempDir.resolve(".claude/projects/abc"));
			Files.writeString(tempDir.resolve(".claude/settings.local.json"), "{}\n");
			Files.writeString(tempDir.resolve(".claude/scheduled_tasks.lock"), "locked\n");
			Files.writeString(tempDir.resolve(".claude/projects/abc/state.json"), "{}\n");

			FileStagingConfig config = FileStagingConfig.builder()
				.excludedPatterns(GitJobConfig.DEFAULT_EXCLUDED_PATTERNS)
				.build();

			FileStager stager = new FileStager();
			List<String> changed = Arrays.asList(
				".claude/settings.local.json",
				".claude/scheduled_tasks.lock",
				".claude/projects/abc/state.json"
			);
			StagingResult result = stager.evaluateFiles(
				changed, config, tempDir.toFile(), (String... args) -> 0
			);

			assertTrue("No machine-local .claude/ file should be staged; got "
				+ result.getStagedFiles(),
				result.getStagedFiles().isEmpty());
			assertEquals("All three machine-local .claude/ files must be skipped; "
				+ "got skipped=" + result.getSkippedFiles(),
				changed.size(), result.getSkippedFiles().size());
			for (String path : changed) {
				boolean found = result.getSkippedFiles().stream()
					.anyMatch(s -> s.startsWith(path));
				assertTrue("Expected " + path + " to be skipped, got "
					+ result.getSkippedFiles(), found);
			}
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/**
	 * Verifies that FlowTree's {@code .flowtree/} scratch directory is deliberately NOT excluded
	 * by the production {@link GitJobConfig#DEFAULT_EXCLUDED_PATTERNS}, at the repository root or
	 * inside any module.
	 *
	 * <p>The object-oriented design review writes its verdict file
	 * ({@code .flowtree/oop-review.md}) as scratch, and an agent working from a module directory
	 * writes {@code <module>/.flowtree/oop-review.md} instead. Keeping those out of the commit is
	 * the job of the whitelist-aware guard {@link FlowtreeArtifacts#isExcludedFromCommit}, consulted
	 * in {@link GitCommitHandler} <em>after</em> staging, not of a pattern here. If {@code .flowtree/}
	 * were excluded at this layer, {@link FileStager} would strip the paths before the guard ran and
	 * a path the whitelist promotes could never be committed — so the patterns must stay absent and
	 * these paths must pass the staging filter.</p>
	 *
	 * @throws IOException if the temporary tree cannot be written
	 */
	@Test(timeout = 30000)
	public void doesNotExcludeFlowtreeScratchLeavingItToTheCommitGuard() throws IOException {
		Path tempDir = Files.createTempDirectory("stager-test");
		try {
			Files.createDirectories(tempDir.resolve(".flowtree"));
			Files.createDirectories(tempDir.resolve("engine/ml/.flowtree"));
			Files.writeString(tempDir.resolve(".flowtree/oop-review.md"), "Window: CLEAN\n");
			Files.writeString(tempDir.resolve("engine/ml/.flowtree/oop-review.md"), "Model: FIXED\n");

			FileStagingConfig config = FileStagingConfig.builder()
				.excludedPatterns(GitJobConfig.DEFAULT_EXCLUDED_PATTERNS)
				.build();

			FileStager stager = new FileStager();
			List<String> changed = Arrays.asList(
				".flowtree/oop-review.md",
				"engine/ml/.flowtree/oop-review.md"
			);
			StagingResult result = stager.evaluateFiles(
				changed, config, tempDir.toFile(), (String... args) -> 0
			);

			assertEquals("FileStager must not exclude .flowtree/ scratch; the commit guard does. "
				+ "Got staged=" + result.getStagedFiles(),
				changed.size(), result.getStagedFiles().size());
			assertTrue("No .flowtree/ scratch path may be skipped at the staging layer; got "
				+ result.getSkippedFiles(),
				result.getSkippedFiles().isEmpty());
			for (String path : changed) {
				assertTrue("Expected " + path + " to pass the staging filter, got "
					+ result.getStagedFiles(), result.getStagedFiles().contains(path));
			}
		} finally {
			deleteRecursively(tempDir);
		}
	}

	/**
	 * Pins {@link FileStager.GitOperations#executeForPaths} on the NUL-delimited
	 * {@code -z} listing it requires: spaces and quote characters are kept
	 * verbatim (never C-quoted), a duplicate path is reported once in first-seen
	 * order, the trailing newline a line-buffered reader appends after the final
	 * NUL is discarded rather than reported as a path, and a failed command
	 * yields {@code null} rather than an empty set.
	 */
	@Test(timeout = 30000)
	public void executeForPathsSplitsNulDelimitedListing() throws IOException, InterruptedException {
		String listing = "dir/a b.txt\u0000dir/quote\"name.txt\u0000dir/a b.txt\u0000plain.txt\u0000\n";
		FileStager.GitOperations listingOps = new FileStager.GitOperations() {
			@Override
			public int execute(String... args) {
				return 0;
			}

			@Override
			public String executeWithOutput(String... args) {
				return listing;
			}
		};

		Set<String> paths = listingOps.executeForPaths("diff", "--name-only", "-z", "HEAD");
		assertEquals(Arrays.asList("dir/a b.txt", "dir/quote\"name.txt", "plain.txt"),
			Arrays.asList(paths.toArray(new String[0])));

		FileStager.GitOperations emptyOps = new FileStager.GitOperations() {
			@Override
			public int execute(String... args) {
				return 0;
			}

			@Override
			public String executeWithOutput(String... args) {
				return "\n";
			}
		};
		assertTrue(emptyOps.executeForPaths("diff", "--name-only", "-z", "HEAD").isEmpty());

		FileStager.GitOperations failingOps = (String... args) -> 1;
		assertEquals(null, failingOps.executeForPaths("diff", "--name-only", "-z", "HEAD"));
	}

	/**
	 * {@link FileStager.GitOperations#executeForPaths} reads through
	 * {@link FileStager.GitOperations#executeForStdout}, not
	 * {@link FileStager.GitOperations#executeWithOutput}: a warning git prints to
	 * standard error (which a real adapter merges into {@code executeWithOutput})
	 * would otherwise fuse with the first NUL field and corrupt that path.
	 */
	@Test(timeout = 30000)
	public void executeForPathsReadsStdoutNotMergedStderr() throws IOException, InterruptedException {
		FileStager.GitOperations ops = new FileStager.GitOperations() {
			@Override
			public int execute(String... args) {
				return 0;
			}

			@Override
			public String executeWithOutput(String... args) {
				return "warning: in the working copy of 'a b.txt', LF will be replaced\u0000a b.txt\u0000\n";
			}

			@Override
			public String executeForStdout(String... args) {
				return "a b.txt\u0000\n";
			}
		};

		Set<String> paths = ops.executeForPaths("diff", "--name-only", "-z", "HEAD");
		assertEquals(Collections.singleton("a b.txt"), paths);
	}

	/**
	 * Recursively deletes a directory and all its contents.
	 */
	private static void deleteRecursively(Path path) throws IOException {
		if (Files.isDirectory(path)) {
			Files.list(path).forEach(child -> {
				try {
					deleteRecursively(child);
				} catch (IOException e) {
					throw new RuntimeException(e);
				}
			});
		}
		Files.deleteIfExists(path);
	}
}
