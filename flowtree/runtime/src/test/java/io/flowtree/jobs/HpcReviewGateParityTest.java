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

import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.Assert.assertTrue;

/**
 * Tests that the in-job HPC design review flags the same classes as the CI merge gate
 * ({@code tools/ci/hpc_review_gate.py}).
 *
 * <p>The cases live in {@code src/test/resources/io/flowtree/jobs/hpc-gate-parity}: unified diffs
 * and a table of the signals each must fire. {@code tools/ci/test_hpc_review_gate.py} reads the same
 * files and runs them through the gate's own flagging, so a difference between the two
 * implementations fails one side or the other. Among the cases is an added source line beginning
 * with {@code ++}, which the diff shows as {@code +++} and which the review once discarded as a file
 * header. The remaining tests run the review's git inspection against a real repository, for the
 * two inputs a canned diff cannot show: a class the agent never staged, and a non-ASCII path.</p>
 */
public class HpcReviewGateParityTest extends TestSuiteBase {

	/** The directory of the shared cases, relative to this class's package. */
	private static final String CASES = "hpc-gate-parity/";

	/** One shared case: a diff, the path it changes, whether the class is new, and the expected signals. */
	private record ParityCase(String diffFile, String path, boolean newClass, String signals) {

		/**
		 * Reads the table of shared cases.
		 *
		 * @return the cases, in table order
		 * @throws IOException if the table cannot be read
		 */
		static List<ParityCase> table() throws IOException {
			List<ParityCase> cases = new ArrayList<>();
			for (String line : resource("expected.tsv").split("\n")) {
				if (line.isBlank() || line.startsWith("#")) continue;
				String[] columns = line.split("\t");
				cases.add(new ParityCase(columns[0], columns[1], "new".equals(columns[2]), columns[3]));
			}
			return cases;
		}

		/**
		 * Returns this case's diff.
		 *
		 * @return the diff text
		 * @throws IOException if it cannot be read
		 */
		String diff() throws IOException {
			return resource(diffFile);
		}

		/**
		 * Returns whether this case's path is a test source.
		 *
		 * @return whether the gate checks it only for skips
		 */
		boolean testSource() {
			return ChangedClassReviewRule.isTestClass(path);
		}
	}

	/** A review whose git inspection returns one canned diff, as the gate's would at the same head. */
	private static final class CannedDiffRule extends HpcDesignReviewRule {
		/** The diff every inspection sees. */
		private final String diff;
		/** Whether the class exists on the base branch. */
		private final boolean existsAtBase;

		/**
		 * Creates the rule.
		 *
		 * @param diff         the diff of the class against the base
		 * @param existsAtBase whether the class exists on the base
		 */
		CannedDiffRule(String diff, boolean existsAtBase) {
			this.diff = diff;
			this.existsAtBase = existsAtBase;
		}

		@Override
		String blobId(CodingAgentJob job, String path) { return "blob"; }

		@Override
		boolean existsAtBase(CodingAgentJob job, String path, String base) { return existsAtBase; }

		@Override
		String diff(CodingAgentJob job, String path, String base) { return diff; }

		@Override
		String readContent(CodingAgentJob job, String path) { return null; }
	}

	/**
	 * Reads a shared case file.
	 *
	 * @param name the file's name in the cases directory
	 * @return its content
	 * @throws IOException if it cannot be read
	 */
	private static String resource(String name) throws IOException {
		try (InputStream in = HpcReviewGateParityTest.class.getResourceAsStream(CASES + name)) {
			Assert.assertNotNull("missing shared case " + name, in);
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	/**
	 * Formats signals as the table writes them.
	 *
	 * @param signals the signals, in declaration order
	 * @return their names joined by commas, or {@code -} when there are none
	 */
	private static String format(EnumSet<HpcRiskGate.Signal> signals) {
		if (signals.isEmpty()) return "-";
		return signals.stream().map(Enum::name).collect(Collectors.joining(","));
	}

	/**
	 * Every shared case flags exactly the signals the table lists, through the review's own
	 * inspection: the same table the CI gate's tests read.
	 *
	 * @throws IOException if a case cannot be read
	 */
	@Test(timeout = 30000)
	public void sharedCasesFlagWhatTheGateFlags() throws IOException {
		List<ParityCase> cases = ParityCase.table();
		assertTrue("the shared table holds cases", cases.size() >= 5);
		CodingAgentJob job = new CodingAgentJob("parity", "parity");
		for (ParityCase parity : cases) {
			HpcDesignReviewRule rule = new CannedDiffRule(parity.diff(), !parity.newClass());
			HpcDesignReviewRule.Candidate candidate = rule.inspect(job, parity.path(), "master", parity.testSource());
			Assert.assertEquals(parity.diffFile(), parity.signals(), format(candidate.signals()));
		}
	}

	/** A file header is skipped by position, and an added line that begins with {@code ++} is kept. */
	@Test(timeout = 30000)
	public void addedLinesReadsOnlyHunks() {
		String header = "diff --git a/X.java b/X.java\nindex 1111111..2222222 100644\n--- a/X.java\n+++ b/X.java\n";
		Assert.assertEquals(List.of("b"), ChangedClassReviewRule.addedLines(header + "@@ -1,2 +1,3 @@\n a\n+b\n c\n"));
		Assert.assertEquals(List.of("++i; out = x.evaluate();", "+ +j;"),
				ChangedClassReviewRule.addedLines(header + "@@ -1 +1,2 @@\n a\n+++i; out = x.evaluate();\n++ +j;\n"));
		Assert.assertEquals(List.of(), ChangedClassReviewRule.addedLines(
				header + "@@ -1,3 +1,2 @@\n-gone\n---x;\n kept\n\\ No newline at end of file\n"));
		Assert.assertEquals(List.of("b", "c"), ChangedClassReviewRule.addedLines(header + "@@ -1 +1,2 @@\n a\n+b\n"
				+ header.replace("X.java", "Y.java") + "@@ -0,0 +1 @@\n+c\n"));
		Assert.assertEquals(List.of(), ChangedClassReviewRule.addedLines(""));
	}

	/**
	 * A test class the agent created and never staged is diffed from {@code /dev/null}, so a skip it
	 * adds is flagged in the job as the gate flags it once committed; and a tracked class whose added
	 * line begins with {@code ++} is flagged from the real diff.
	 *
	 * @throws Exception if the repository cannot be built
	 */
	@Test(timeout = 60000)
	public void workingTreeIsInspectedAsTheGateReadsTheCommit() throws Exception {
		String tracked = "engine/ml/src/main/java/org/example/Counter.java";
		String untracked = "engine/ml/src/test/java/org/example/CounterTest.java";
		try (GitTestRepository repo = GitTestRepository.create("hpc-parity", false)) {
			repo.write(tracked, "package org.example;\n\npublic class Counter {\n    int count;\n}\n");
			repo.commitAll("base");
			repo.git("update-ref", "refs/remotes/origin/master", "HEAD");
			repo.write(tracked, "package org.example;\n\npublic class Counter {\n    int count;\n"
					+ "    void step(Producer p) {\n++count; p.evaluate();\n    }\n}\n");
			repo.write(untracked, "package org.example;\n\npublic class CounterTest {\n    @Test\n"
					+ "    public void counts() {\n        Assume.assumeTrue(gpu());\n    }\n}\n");

			CodingAgentJob job = new CodingAgentJob("parity", "parity");
			job.setWorkingDirectory(repo.dir().toString());
			HpcDesignReviewRule rule = new HpcDesignReviewRule();
			Assert.assertEquals(List.of(untracked), rule.getChangedTestClasses(job));
			Assert.assertEquals("TEST_SKIP", format(rule.inspect(job, untracked, "master", true).signals()));
			Assert.assertEquals("EVALUATION", format(rule.inspect(job, tracked, "master", false).signals()));
		}
	}

	/**
	 * A class with a non-ASCII path is listed as itself, not as git's quoted escape of it, so the
	 * review treats it as a class just as the gate does.
	 *
	 * @throws Exception if the repository cannot be built
	 */
	@Test(timeout = 60000)
	public void nonAsciiPathIsAChangedClass() throws Exception {
		String modified = "engine/ml/src/main/java/org/example/Café.java";
		String added = "engine/ml/src/main/java/org/example/Naïve.java";
		try (GitTestRepository repo = GitTestRepository.create("hpc-parity", false)) {
			repo.write(modified, "public class Café {\n}\n");
			repo.commitAll("base");
			repo.git("update-ref", "refs/remotes/origin/master", "HEAD");
			repo.write(modified, "public class Café {\n    Object o = Process.isolated(x);\n}\n");
			repo.write(added, "public class Naïve {\n}\n");

			CodingAgentJob job = new CodingAgentJob("parity", "parity");
			job.setWorkingDirectory(repo.dir().toString());
			HpcDesignReviewRule rule = new HpcDesignReviewRule();
			Assert.assertEquals(List.of(added, modified), rule.getChangedClasses(job));
			Assert.assertEquals("MANUAL_ISOLATION", format(rule.inspect(job, modified, "master", false).signals()));
			Assert.assertEquals("PARALLEL_TYPE", format(rule.inspect(job, added, "master", false).signals()));
		}
	}
}
