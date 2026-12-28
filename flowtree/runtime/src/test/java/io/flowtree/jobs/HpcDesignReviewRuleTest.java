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
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.flowtree.jobs.HpcRiskGate.Signal;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Tests of {@link HpcDesignReviewRule}: nothing runs when the gate flags nothing; a flagged branch
 * gets a brainstorm session and then a fresh hunt session that receives the parsed hypotheses and
 * never the brainstorm's transcript; a class is settled in the ledger only when every hypothesis
 * about it was fixed or refuted with a citation; and the per-job switch is on by default and travels
 * over the wire.
 */
public class HpcDesignReviewRuleTest extends TestSuiteBase {

	/** The flagged production class every scenario uses. */
	private static final String FLAGGED = "engine/ml/src/main/java/org/example/StateDictionary.java";

	/** The diff the gate flagged it at. */
	private static final String DIFF = "+\tpublic void moveToKernelMemory() {\n"
			+ "+\t\tMemoryProvider kernel = Hardware.getLocalHardware().getDataContext().getKernelMemoryProvider();\n";

	/** The job prompt, the branch's stated intent. */
	private static final String INTENT = "Caption audio and lay out experts for faster decoding";

	/** The temporary working tree. */
	private Path root;

	/**
	 * Creates a working tree holding the flagged class.
	 *
	 * @throws IOException if the tree cannot be written
	 */
	@Before
	public void createTree() throws IOException {
		root = Files.createTempDirectory("hpc-rule");
		Files.createDirectories(root.resolve(FLAGGED).getParent());
		Files.writeString(root.resolve(FLAGGED), "class StateDictionary {}");
	}

	/**
	 * Deletes the working tree.
	 *
	 * @throws IOException if the tree cannot be deleted
	 */
	@After
	public void deleteTree() throws IOException {
		try (Stream<Path> paths = Files.walk(root)) {
			for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
		}
	}

	/** A job over the temporary tree whose changed files and status posts are in memory. */
	private final class ReviewedJob extends CodingAgentJob {
		/** The JSON bodies of every status message the job posted. */
		private final List<String> statuses = new ArrayList<>();
		/** A reporter that records instead of reaching a controller. */
		private final HarnessStatusReporter recorder =
				new HarnessStatusReporter("http://controller/api/workstreams/ws-hpc", (url, body) -> statuses.add(body));

		/** Creates the job with {@link #INTENT} as its prompt and {@link #FLAGGED} as its only change. */
		ReviewedJob() {
			super("hpc-1", INTENT);
			setWorkingDirectory(root.toString());
		}

		@Override
		List<String> extractChangedFilePaths() { return List.of(FLAGGED); }

		@Override
		HarnessStatusReporter harnessStatus() { return recorder; }

		@Override
		public String getOutput() { return "TRANSCRIPT: I reasoned privately that BRAINSTORM-REASONING applies"; }

		/**
		 * Returns whether any posted status contains the text.
		 *
		 * @param text the text
		 * @return whether it was posted
		 */
		boolean reported(String text) { return statuses.stream().anyMatch(s -> s.contains(text)); }
	}

	/** A rule whose git inspection and ledger are canned, so its stages run without a repository. */
	private static final class CannedRule extends HpcDesignReviewRule {
		/** The signals each path's inspection reports. */
		private final Map<String, EnumSet<Signal>> signals = new HashMap<>();
		/** The ledger every lookup and record uses. */
		private final ObjectOrientedReviewLedger ledger;

		/**
		 * Creates the rule over a ledger file.
		 *
		 * @param ledgerFile the ledger's backing file
		 */
		CannedRule(Path ledgerFile) {
			this.ledger = new ObjectOrientedReviewLedger(ledgerFile);
		}

		/**
		 * Declares the signals a path's inspection reports.
		 *
		 * @param path  the path
		 * @param fired the signals
		 * @return this rule
		 */
		CannedRule flags(String path, Signal... fired) {
			EnumSet<Signal> set = EnumSet.noneOf(Signal.class);
			for (Signal signal : fired) set.add(signal);
			signals.put(path, set);
			return this;
		}

		@Override
		String blobId(CodingAgentJob job, String path) { return "blob-1"; }

		@Override
		Candidate inspect(CodingAgentJob job, String path, String base, boolean testSource) {
			return new Candidate(path, blobId(job, path),
					signals.getOrDefault(path, EnumSet.noneOf(Signal.class)), DIFF);
		}

		@Override
		ObjectOrientedReviewLedger ledger(CodingAgentJob job) { return ledger; }
	}

	/**
	 * Writes a scratch file at the root of the working tree.
	 *
	 * @param relative the repository-relative path
	 * @param lines    its lines
	 * @throws IOException if it cannot be written
	 */
	private void write(String relative, String... lines) throws IOException {
		Path file = root.resolve(relative);
		Files.createDirectories(file.getParent());
		Files.writeString(file, String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
	}

	/**
	 * Writes two hypotheses about the flagged class, surrounded by brainstorm prose that must not travel.
	 *
	 * @throws IOException if the scratch cannot be written
	 */
	private void writeHypotheses() throws IOException {
		write(HpcDesignReviewRule.HYPOTHESES_PATH,
				"My thinking: BRAINSTORM-REASONING suggests the author hid the device choice.",
				"### HYPOTHESIS 1",
				"rule: no-device-choice",
				"file: " + FLAGGED,
				"symbol: StateDictionary.moveToKernelMemory",
				"claim: the method picks the kernel memory provider itself",
				"  and reallocates every weight onto it",
				"confirm: a call to reallocate with a provider from Hardware",
				"refute: placement left to the consuming operation's data context",
				"notes: BRAINSTORM-SIDE-NOTE that is not a field",
				"",
				"HYPOTHESIS",
				"rule: fix-the-defect",
				"file: StateDictionary.java",
				"symbol: StateDictionary",
				"claim: the move works around slow first-step copies instead of fixing them",
				"",
				"HYPOTHESIS",
				"rule: no-device-choice",
				"symbol: a block without a file or claim is dropped");
	}

	/** A branch whose changed classes fire no signal gets no session at all. */
	@Test(timeout = 30000)
	public void unflaggedChangesCostNoSession() {
		ReviewedJob job = new ReviewedJob();
		CannedRule rule = new CannedRule(root.resolve("ledger.tsv"));
		assertFalse(rule.isViolated(job));
	}

	/**
	 * A flagged class gets a brainstorm session whose prompt carries the diff, the rules its signals
	 * touch with the owner's words, and the job's prompt as intent, and no rule its signals do not
	 * touch.
	 */
	@Test(timeout = 30000)
	public void brainstormReceivesDiffRulesAndIntent() {
		ReviewedJob job = new ReviewedJob();
		CannedRule rule = new CannedRule(root.resolve("ledger.tsv")).flags(FLAGGED, Signal.DEVICE_CHOICE);
		assertTrue(rule.isViolated(job));
		String prompt = rule.buildCorrectionPrompt(job);
		assertTrue(prompt.contains("STAGE 1 OF 2: BRAINSTORM"));
		assertTrue(prompt.contains(FLAGGED));
		assertTrue(prompt.contains("getKernelMemoryProvider"));
		assertTrue(prompt.contains(INTENT));
		assertTrue(prompt.contains("## no-device-choice:"));
		assertTrue(prompt.contains("## fix-the-defect:"));
		assertTrue("the owner's words must be in the prompt",
				prompt.contains("moving assets to the right device at the right time"));
		assertFalse("rules the signals do not touch stay out", prompt.contains("## no-harness-scratch:"));
		assertTrue(prompt.contains(HpcDesignReviewRule.HYPOTHESES_PATH));
	}

	/**
	 * The hunt prompt is built from the parsed hypotheses alone: their fields reach it, while the
	 * brainstorm's prose, its non-field notes, its session output and the brainstorm prompt do not.
	 *
	 * @throws IOException if the scratch cannot be written
	 */
	@Test(timeout = 30000)
	public void huntNeverReceivesTheBrainstormTranscript() throws IOException {
		ReviewedJob job = new ReviewedJob();
		CannedRule rule = new CannedRule(root.resolve("ledger.tsv")).flags(FLAGGED, Signal.DEVICE_CHOICE);
		String brainstorm = rule.buildCorrectionPrompt(job);
		writeHypotheses();
		rule.onCorrectionAttempted(job);

		assertEquals(2, rule.getHypotheses().size());
		assertFalse("the hypotheses scratch is discarded once read",
				Files.exists(root.resolve(HpcDesignReviewRule.HYPOTHESES_PATH)));
		assertTrue(rule.isViolated(job));

		String hunt = rule.buildCorrectionPrompt(job);
		assertTrue(hunt.contains("STAGE 2 OF 2: HUNT"));
		assertTrue(hunt.contains("the method picks the kernel memory provider itself and reallocates every weight onto it"));
		assertTrue(hunt.contains("the move works around slow first-step copies instead of fixing them"));
		assertFalse("brainstorm prose must not reach the hunt", hunt.contains("BRAINSTORM-REASONING"));
		assertFalse("non-field notes must not reach the hunt", hunt.contains("BRAINSTORM-SIDE-NOTE"));
		assertFalse("the session transcript must not reach the hunt", hunt.contains("TRANSCRIPT"));
		assertFalse("the brainstorm prompt must not reach the hunt", hunt.contains("STAGE 1 OF 2"));
		assertFalse("the brainstorm's intent framing must not reach the hunt", hunt.contains(INTENT));
		assertFalse(brainstorm.equals(hunt));
	}

	/**
	 * A hunt that fixes one hypothesis and refutes the other with a citation settles the class in the
	 * ledger, so a later job over the same content runs no session.
	 *
	 * @throws IOException if the scratch cannot be written
	 */
	@Test(timeout = 30000)
	public void clearedHypothesesSettleTheClassForLaterJobs() throws IOException {
		ReviewedJob job = new ReviewedJob();
		CannedRule rule = new CannedRule(root.resolve("ledger.tsv")).flags(FLAGGED, Signal.DEVICE_CHOICE);
		rule.buildCorrectionPrompt(job);
		writeHypotheses();
		rule.onCorrectionAttempted(job);
		rule.buildCorrectionPrompt(job);
		write(HpcDesignReviewRule.VERDICT_PATH,
				"- H1: FIXED - removed moveToKernelMemory; placement is left to the consuming operation",
				"- `H2`: REFUTED - concat is used unchanged at " + FLAGGED + ":42",
				"- " + FLAGGED + ": FIXED - removed the device choice");
		rule.onCorrectionAttempted(job);

		assertFalse(rule.isViolated(job));
		assertEquals(List.of(FLAGGED), new ArrayList<>(rule.getSettled()));
		assertFalse(Files.exists(root.resolve(HpcDesignReviewRule.VERDICT_PATH)));

		CannedRule later = new CannedRule(root.resolve("ledger.tsv")).flags(FLAGGED, Signal.DEVICE_CHOICE);
		assertFalse("a settled class is not reviewed again", later.isViolated(new ReviewedJob()));
	}

	/**
	 * Status lines whose id is emphasised or labelled, or whose status word is emphasised, are still
	 * read: both hypotheses clear and the class settles.
	 *
	 * @throws IOException if the scratch cannot be written
	 */
	@Test(timeout = 30000)
	public void decoratedStatusLinesClearTheirHypotheses() throws IOException {
		ReviewedJob job = new ReviewedJob();
		CannedRule rule = new CannedRule(root.resolve("ledger.tsv")).flags(FLAGGED, Signal.DEVICE_CHOICE);
		rule.buildCorrectionPrompt(job);
		writeHypotheses();
		rule.onCorrectionAttempted(job);
		rule.buildCorrectionPrompt(job);
		write(HpcDesignReviewRule.VERDICT_PATH,
				"- **H1**: **FIXED** - removed moveToKernelMemory",
				"H2 (no-device-choice): REFUTED - concat is used unchanged at " + FLAGGED + ":42",
				FLAGGED + ": CLEAN");
		rule.onCorrectionAttempted(job);

		assertEquals("removed moveToKernelMemory",
				rule.getHypotheses().get(0).outcome().replaceFirst("^FIXED - ", ""));
		assertTrue(rule.getHypotheses().get(1).outcome().startsWith("REFUTED - concat"));
		assertEquals(List.of(FLAGGED), new ArrayList<>(rule.getSettled()));
		assertFalse(job.reported("left hypothesis"));
	}

	/**
	 * A status line with no status word after the id, or a file verdict line, is never read as a
	 * hypothesis status, so the hypotheses it does not answer stay open and the class is not settled.
	 *
	 * @throws IOException if the scratch cannot be written
	 */
	@Test(timeout = 30000)
	public void malformedStatusLinesLeaveHypothesesOpen() throws IOException {
		ReviewedJob job = new ReviewedJob();
		CannedRule rule = new CannedRule(root.resolve("ledger.tsv")).flags(FLAGGED, Signal.DEVICE_CHOICE);
		rule.buildCorrectionPrompt(job);
		writeHypotheses();
		rule.onCorrectionAttempted(job);
		rule.buildCorrectionPrompt(job);
		write(HpcDesignReviewRule.VERDICT_PATH,
				"H1: - removed moveToKernelMemory",
				"H9: FIXED - an id the brainstorm never produced",
				FLAGGED + ": FIXED - removed the device choice");
		rule.onCorrectionAttempted(job);

		assertEquals("no status recorded", rule.getHypotheses().get(0).outcome());
		assertEquals("no status recorded", rule.getHypotheses().get(1).outcome());
		assertTrue(rule.getSettled().isEmpty());
		assertTrue(job.reported("left hypothesis H1 open"));
		assertTrue(job.reported("with hypotheses still open"));
	}

	/**
	 * A status line whose id is too large to be a hypothesis number is ignored rather than failing the
	 * review: the lines around it are still read and the class still settles.
	 *
	 * @throws IOException if the scratch cannot be written
	 */
	@Test(timeout = 30000)
	public void oversizedHypothesisIdIsIgnored() throws IOException {
		ReviewedJob job = new ReviewedJob();
		CannedRule rule = new CannedRule(root.resolve("ledger.tsv")).flags(FLAGGED, Signal.DEVICE_CHOICE);
		rule.buildCorrectionPrompt(job);
		writeHypotheses();
		rule.onCorrectionAttempted(job);
		rule.buildCorrectionPrompt(job);
		write(HpcDesignReviewRule.VERDICT_PATH,
				"H99999999999: FIXED - an id past the range of an int",
				"H1: FIXED - removed moveToKernelMemory",
				"H2: REFUTED - concat is used unchanged at " + FLAGGED + ":42",
				FLAGGED + ": FIXED - removed the device choice");
		rule.onCorrectionAttempted(job);

		assertTrue(rule.getHypotheses().get(0).isCleared());
		assertTrue(rule.getHypotheses().get(1).isCleared());
		assertEquals(List.of(FLAGGED), new ArrayList<>(rule.getSettled()));
		assertFalse(rule.isViolated(job));
	}

	/**
	 * A refutation without a {@code file:line} citation does not clear its hypothesis, so the class
	 * stays unsettled even though its own verdict says CLEAN, and the open hypothesis is reported.
	 *
	 * @throws IOException if the scratch cannot be written
	 */
	@Test(timeout = 30000)
	public void refutationWithoutCitationLeavesTheClassOpen() throws IOException {
		ReviewedJob job = new ReviewedJob();
		CannedRule rule = new CannedRule(root.resolve("ledger.tsv")).flags(FLAGGED, Signal.DEVICE_CHOICE);
		rule.buildCorrectionPrompt(job);
		writeHypotheses();
		rule.onCorrectionAttempted(job);
		rule.buildCorrectionPrompt(job);
		write(HpcDesignReviewRule.VERDICT_PATH,
				"H1: REFUTED - I did not see a device choice",
				"H2: REFUTED - see " + FLAGGED + ":10",
				FLAGGED + ": CLEAN");
		rule.onCorrectionAttempted(job);

		assertFalse(rule.isViolated(job));
		assertTrue(rule.getSettled().isEmpty());
		assertTrue(job.reported("REFUTED without a file:line citation"));
		assertTrue(job.reported("did not settle"));
		CannedRule later = new CannedRule(root.resolve("ledger.tsv")).flags(FLAGGED, Signal.DEVICE_CHOICE);
		assertTrue("an unsettled class is reviewed again by the next job", later.isViolated(new ReviewedJob()));
	}

	/**
	 * A class whose verdict is UNRESOLVED is not settled even when every hypothesis about it cleared,
	 * and a class the hunt recorded no verdict for is reported as such; neither enters the ledger.
	 *
	 * @throws IOException if the scratch cannot be written
	 */
	@Test(timeout = 30000)
	public void unresolvedOrMissingVerdictIsNeverSettled() throws IOException {
		ReviewedJob job = new ReviewedJob();
		CannedRule rule = new CannedRule(root.resolve("ledger.tsv")).flags(FLAGGED, Signal.DEVICE_CHOICE);
		rule.buildCorrectionPrompt(job);
		writeHypotheses();
		rule.onCorrectionAttempted(job);
		rule.buildCorrectionPrompt(job);
		write(HpcDesignReviewRule.VERDICT_PATH,
				"H1: FIXED - removed moveToKernelMemory",
				"H2: REFUTED - concat is used unchanged at " + FLAGGED + ":42",
				FLAGGED + ": UNRESOLVED - the first-step copy is still slow");
		rule.onCorrectionAttempted(job);

		assertTrue(rule.getHypotheses().get(0).isCleared());
		assertTrue(rule.getHypotheses().get(1).isCleared());
		assertTrue(rule.getSettled().isEmpty());
		assertTrue(job.reported("did not settle " + FLAGGED + ": UNRESOLVED"));
		assertFalse(job.reported("with hypotheses still open"));

		ReviewedJob silent = new ReviewedJob();
		CannedRule next = new CannedRule(root.resolve("ledger.tsv")).flags(FLAGGED, Signal.DEVICE_CHOICE);
		assertTrue("an UNRESOLVED class is reviewed again by the next job", next.isViolated(silent));
		next.buildCorrectionPrompt(silent);
		writeHypotheses();
		next.onCorrectionAttempted(silent);
		next.buildCorrectionPrompt(silent);
		write(HpcDesignReviewRule.VERDICT_PATH,
				"H1: FIXED - removed moveToKernelMemory",
				"H2: REFUTED - concat is used unchanged at " + FLAGGED + ":42");
		next.onCorrectionAttempted(silent);

		assertTrue(next.getSettled().isEmpty());
		assertTrue(silent.reported("did not settle " + FLAGGED + ": no verdict recorded"));
	}

	/**
	 * A brainstorm that writes no usable hypothesis still leads to a hunt, told to search the flagged
	 * files itself, and the empty brainstorm is reported.
	 */
	@Test(timeout = 30000)
	public void emptyBrainstormStillLeadsToAFreeHunt() {
		ReviewedJob job = new ReviewedJob();
		CannedRule rule = new CannedRule(root.resolve("ledger.tsv")).flags(FLAGGED, Signal.EVALUATION);
		rule.buildCorrectionPrompt(job);
		rule.onCorrectionAttempted(job);
		assertTrue(job.reported("produced no hypotheses"));
		String hunt = rule.buildCorrectionPrompt(job);
		assertTrue(hunt.contains("(none were produced)"));
		assertTrue(hunt.contains("## no-evaluation-below-top:"));
	}

	/** The hunt is mandated to fix confirmed violations, never by exemption, flag or warning. */
	@Test(timeout = 30000)
	public void huntIsMandatedToFixNotExempt() {
		ReviewedJob job = new ReviewedJob();
		CannedRule rule = new CannedRule(root.resolve("ledger.tsv")).flags(FLAGGED, Signal.DEVICE_CHOICE);
		rule.buildCorrectionPrompt(job);
		rule.onCorrectionAttempted(job);
		String hunt = rule.buildCorrectionPrompt(job);
		assertTrue(hunt.contains("move computation into the Producer"));
		assertTrue(hunt.contains("NEVER resolve a finding by adding an exemption"));
		assertTrue(hunt.contains("\"I did not see "));
		assertTrue(hunt.contains(HpcDesignReviewRule.VERDICT_PATH));
	}

	/** The rule's identity, scratch paths and pass ceiling. */
	@Test(timeout = 30000)
	public void nameAndProgressPaths() {
		HpcDesignReviewRule rule = new HpcDesignReviewRule();
		assertEquals("hpc-design", rule.getName());
		assertTrue(rule.getProgressPaths().contains(HpcDesignReviewRule.HYPOTHESES_PATH));
		assertTrue(rule.getProgressPaths().contains(HpcDesignReviewRule.VERDICT_PATH));
		assertEquals(CodingAgentJob.DEFAULT_MAX_RULE_ENTRIES, rule.getMaxRetries());
		assertFalse(rule.isViolated(new CodingAgentJob("t1", "p")));
	}

	/**
	 * Returns the index of the first rule of the given type among a job's active rules.
	 *
	 * @param rules the active rules
	 * @param type  the rule type
	 * @return its index, or -1
	 */
	private static int indexOf(List<EnforcementRule> rules, Class<?> type) {
		for (int i = 0; i < rules.size(); i++) {
			if (type.isInstance(rules.get(i))) return i;
		}
		return -1;
	}

	/** By default, with review enabled, the rule runs after the object-oriented review and before staging. */
	@Test(timeout = 30000)
	public void onByDefaultAndOrderedAfterTheDesignReview() {
		CodingAgentJob job = new CodingAgentJob("t1", "p");
		job.setTargetBranch("feature/test");
		assertTrue(job.isHpcDesignReviewEnabled());
		List<EnforcementRule> rules = new EnforcementRunner(job).buildActiveRules();
		int oop = indexOf(rules, ObjectOrientedDesignRule.class);
		int hpc = indexOf(rules, HpcDesignReviewRule.class);
		int staging = indexOf(rules, StagingSkipRule.class);
		assertTrue("expected HpcDesignReviewRule in " + rules, hpc >= 0);
		assertTrue(oop >= 0 && oop < hpc);
		assertTrue(hpc < staging);
	}

	/** Switching the flag off, or switching review off, removes the rule. */
	@Test(timeout = 30000)
	public void absentWhenSwitchedOffOrReviewDisabled() {
		CodingAgentJob off = new CodingAgentJob("t1", "p");
		off.setHpcDesignReviewEnabled(false);
		assertEquals(-1, indexOf(new EnforcementRunner(off).buildActiveRules(), HpcDesignReviewRule.class));
		assertTrue("switching it off leaves the object-oriented review alone", off.isObjectOrientedReviewEnabled());

		CodingAgentJob noReview = new CodingAgentJob("t2", "p");
		noReview.setReviewEnabled(false);
		assertEquals(-1, indexOf(new EnforcementRunner(noReview).buildActiveRules(), HpcDesignReviewRule.class));
	}

	/** The job codec omits the key at its on-by-default value and carries an explicit off over the wire. */
	@Test(timeout = 30000)
	public void jobCodecRoundTripsTheSwitch() {
		CodingAgentJob job = new CodingAgentJob("t1", "p");
		assertFalse(job.encode().contains("hpcDesignReviewEnabled"));
		assertTrue(GitManagedJobSerializationTest.roundTrip(job).isHpcDesignReviewEnabled());

		job.setHpcDesignReviewEnabled(false);
		assertTrue(job.encode().contains("::hpcDesignReviewEnabled:=false"));
		CodingAgentJob decoded = GitManagedJobSerializationTest.roundTrip(job);
		assertFalse(decoded.isHpcDesignReviewEnabled());
		assertTrue(decoded.isObjectOrientedReviewEnabled());
	}

	/** A factory decoded without the field leaves the review on; one that switched it off hands that to its jobs. */
	@Test(timeout = 30000)
	public void factoryRoundTripsAndPropagatesTheSwitch() {
		CodingAgentJobFactory plain = GitManagedJobSerializationTest.roundTripFactory(new CodingAgentJobFactory("prompt"));
		assertTrue(plain.isHpcDesignReviewEnabled());
		assertTrue(((CodingAgentJob) plain.nextJob()).isHpcDesignReviewEnabled());

		CodingAgentJobFactory factory = new CodingAgentJobFactory("prompt");
		factory.setHpcDesignReviewEnabled(false);
		factory.setMaxReviewPasses(3);
		CodingAgentJobFactory decoded = GitManagedJobSerializationTest.roundTripFactory(factory);
		assertFalse(decoded.isHpcDesignReviewEnabled());
		assertTrue(decoded.isObjectOrientedReviewEnabled());
		CodingAgentJob job = (CodingAgentJob) decoded.nextJob();
		assertFalse(job.isHpcDesignReviewEnabled());
		assertEquals(3, job.getMaxReviewPasses());
	}
}
